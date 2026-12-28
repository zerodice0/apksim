// The NDK's sensors (<android/sensor.h>) for loaded ELF code, on macOS and Linux alike: the device's sensors are
// dev.apksim.Sensors', the ones SensorManager lists, and an event queue gets what a SensorEventListener would
// (dev.apksim.NativeSensors). A queue is a datagram socket pair, one ASensorEvent a datagram, with its read end added
// to the queue's ALooper, as a device's queue is a socket added to it. A queue that is not read drops new events once
// its buffer is full. Without this the NDK's sensor manager could not be had, and Play services' orientation code threw
// "Device is not supported" on a background thread, which ended its process.
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include "elfloader.h"

// android/sensor.h
typedef struct {
  int32_t version;
  int32_t sensor;
  int32_t type;
  int32_t reserved0;
  int64_t timestamp;
  union {
    float data[16];
    uint64_t u64[8];
  };
  uint32_t flags;
  int32_t reserved1[3];
} Event;
_Static_assert(sizeof(Event) == 104, "ASensorEvent");

typedef struct {
  int handle, type, min_delay, mode, wake_up;
  float resolution;
  char name[96], vendor[64], string_type[64];
} Sensor;

#define SENSORS 64  // handles are 1..SENSORS-1 (Sensors.handleOf)

typedef struct {
  jobject java;  // dev.apksim.NativeSensors$Queue
  void *looper;
  int rd, wr;
} Queue;

typedef int (*Callback)(int fd, int events, void *data);

static JavaVM *vm;
static jclass helper;
static jmethodID m_list, m_open, m_enable, m_rate, m_disable, m_close;
static pthread_key_t attach_key;
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static Sensor sensors[SENSORS];
static const Sensor **list;  // what ASensorManager_getSensorList last handed out
static int list_size;
static int manager;  // there is one ASensorManager

static void detach(void *arg) {
  (void)arg;
  (*vm)->DetachCurrentThread(vm);
}

static JNIEnv *acquire_env(void) {
  if (!vm || !helper) return NULL;
  JNIEnv *env = NULL;
  jint r = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
  if (r == JNI_OK) return env;
  if (r != JNI_EDETACHED) return NULL;
  // No name of ours: it is the app's thread, and an exception nobody catches on it is the app's crash (Crashes).
  if ((*vm)->AttachCurrentThreadAsDaemon(vm, (void **)&env, NULL) != JNI_OK) return NULL;
  pthread_setspecific(attach_key, (void *)1);
  return env;
}

static bool threw(JNIEnv *env) {
  if (!(*env)->ExceptionCheck(env)) return false;
  (*env)->ExceptionDescribe(env);
  (*env)->ExceptionClear(env);
  return true;
}

// The next tab-separated field of a row, which is cut there.
static char *field(char **at) {
  char *f = strsep(at, "\t");
  return f ? f : "";
}

// The device's sensors now, in SensorManager's order (the pointers stay good for the process's life); the number, or -1.
static int refresh(const Sensor **out) {
  JNIEnv *env = acquire_env();
  if (!env) return -1;
  jstring js = (*env)->CallStaticObjectMethod(env, helper, m_list);
  if (threw(env) || !js) return -1;
  const char *utf = (*env)->GetStringUTFChars(env, js, NULL);
  char *rows = utf ? strdup(utf) : NULL;
  if (utf) (*env)->ReleaseStringUTFChars(env, js, utf);
  (*env)->DeleteLocalRef(env, js);
  if (!rows) return -1;
  int n = 0;
  pthread_mutex_lock(&mu);
  for (char *next = rows, *row; (row = strsep(&next, "\n")) && *row && n < SENSORS;) {
    int handle = atoi(field(&row));
    if (handle <= 0 || handle >= SENSORS) continue;
    Sensor *s = &sensors[handle];
    if (!s->handle) {  // a handle's sensor never changes
      s->type = atoi(field(&row));
      s->min_delay = atoi(field(&row));
      s->mode = atoi(field(&row));
      s->wake_up = atoi(field(&row));
      s->resolution = strtof(field(&row), NULL);
      snprintf(s->name, sizeof s->name, "%s", field(&row));
      snprintf(s->vendor, sizeof s->vendor, "%s", field(&row));
      snprintf(s->string_type, sizeof s->string_type, "%s", field(&row));
      s->handle = handle;
    }
    out[n++] = s;
  }
  pthread_mutex_unlock(&mu);
  free(rows);
  return n;
}

// ---------------------------------------------------------------- ASensorManager

static void *m_instance(void) { return helper ? &manager : NULL; }
static void *m_instance_for_package(const char *package) {
  (void)package;
  return m_instance();
}

static int m_sensor_list(void *m, const Sensor *const **out) {
  const Sensor *now[SENSORS];
  int n = m ? refresh(now) : -1;
  if (n < 0) return -EINVAL;
  if (!out) return n;  // only the count was asked for
  pthread_mutex_lock(&mu);
  if (n != list_size || memcmp(list, now, n * sizeof *now)) {
    // A new array: a caller may still hold the old one, so it is never freed (the set changes by `sensor` commands).
    const Sensor **copy = malloc((n ? n : 1) * sizeof *copy);
    if (copy) {
      memcpy(copy, now, n * sizeof *now);
      list = copy;
      list_size = n;
    }
  }
  *out = list;
  n = list_size;
  pthread_mutex_unlock(&mu);
  return n;
}

static ssize_t m_dynamic_list(void *m, const Sensor *const **out) {
  if (!m) return -EINVAL;
  if (out) *out = NULL;
  return 0;
}

// wake_up is a bool: an int here, as AAPCS64 leaves the upper bits of one to the callee and Apple's does not.
static const Sensor *m_default_ex(void *m, int type, int wake_up) {
  wake_up &= 1;
  const Sensor *now[SENSORS];
  int n = m ? refresh(now) : -1;
  for (int i = 0; i < n; i++) {
    if (now[i]->type == type && now[i]->wake_up == wake_up) return now[i];
  }
  return NULL;
}

// SensorManager.getDefaultSensor's: the first of the type.
static const Sensor *m_default(void *m, int type) {
  const Sensor *now[SENSORS];
  int n = m ? refresh(now) : -1;
  for (int i = 0; i < n; i++) {
    if (now[i]->type == type) return now[i];
  }
  return NULL;
}

static void queue_free(JNIEnv *env, Queue *q) {
  if (q->java) (*env)->DeleteGlobalRef(env, q->java);
  if (q->rd >= 0) close(q->rd);
  if (q->wr >= 0) close(q->wr);
  free(q);
}

static int looper_add_fd(void *looper, int fd, int ident, Callback cb, void *data) {
  int (*add)(void *, int, int, int, Callback, void *) = alooper_lookup("ALooper_addFd");
  return add(looper, fd, ident, 1 /* ALOOPER_EVENT_INPUT */, cb, data);
}

static void *m_create_queue(void *m, void *looper, int ident, Callback cb, void *data) {
  JNIEnv *env = m && looper ? acquire_env() : NULL;
  Queue *q = env ? calloc(1, sizeof *q) : NULL;
  if (!q) return NULL;
  int fds[2];
  if (socketpair(AF_UNIX, SOCK_DGRAM, 0, fds)) {
    free(q);
    return NULL;
  }
  q->rd = fds[0];
  q->wr = fds[1];
  int room = 512 * sizeof(Event);  // a few hundred events (the OS counts its own overhead); the Mac starts with 4 KB
  for (int i = 0; i < 2; i++) {
    fcntl(fds[i], F_SETFD, FD_CLOEXEC);
    fcntl(fds[i], F_SETFL, O_NONBLOCK);
    setsockopt(fds[i], SOL_SOCKET, i ? SO_SNDBUF : SO_RCVBUF, &room, sizeof room);
  }
  jobject java = (*env)->CallStaticObjectMethod(env, helper, m_open, (jint)q->wr);
  if (threw(env) || !java) {
    queue_free(env, q);
    return NULL;
  }
  q->java = (*env)->NewGlobalRef(env, java);
  (*env)->DeleteLocalRef(env, java);
  // libandroid ignores what addFd answers: a Java thread's looper refuses an fd without a callback, and the queue is
  // still read with getEvents.
  looper_add_fd(looper, q->rd, ident, cb, data);
  q->looper = looper;
  ((void (*)(void *))alooper_lookup("ALooper_acquire"))(looper);
  return q;
}

static int m_destroy_queue(void *m, Queue *q) {
  JNIEnv *env = m && q ? acquire_env() : NULL;
  if (!env) return -EINVAL;
  // First the Java side, which no longer writes once this returns; then the descriptors can be closed.
  (*env)->CallStaticVoidMethod(env, helper, m_close, q->java);
  threw(env);
  ((int (*)(void *, int))alooper_lookup("ALooper_removeFd"))(q->looper, q->rd);
  ((void (*)(void *))alooper_lookup("ALooper_release"))(q->looper);
  queue_free(env, q);
  return 0;
}

// No sensor here has a direct channel (ASensor_isDirectChannelTypeSupported is false).
static int m_no_channel_memory(void *m, int fd, size_t size) {
  (void)m, (void)fd, (void)size;
  return -EINVAL;
}
static int m_no_channel_buffer(void *m, const void *buffer, size_t size) {
  (void)m, (void)buffer, (void)size;
  return -EINVAL;
}
static void m_destroy_channel(void *m, int channel) { (void)m, (void)channel; }
static int m_no_direct_report(void *m, const Sensor *s, int channel, int rate) {
  (void)m, (void)s, (void)channel, (void)rate;
  return -EINVAL;
}

// ---------------------------------------------------------------- ASensorEventQueue

static int call_queue(Queue *q, const Sensor *s, jmethodID method, int us) {
  JNIEnv *env = q && s ? acquire_env() : NULL;
  if (!env) return -EINVAL;
  int r = (*env)->CallStaticIntMethod(env, helper, method, q->java, (jint)s->handle, (jint)us);
  return threw(env) ? -EINVAL : r;
}

// SENSOR_DELAY_NORMAL, whatever rate the sensor had before.
static int q_enable(Queue *q, const Sensor *s) { return call_queue(q, s, m_enable, 200000); }
static int q_register(Queue *q, const Sensor *s, int32_t period_us, int64_t latency_us) {
  // No batching: the latency is only checked.
  return period_us < 0 || latency_us < 0 ? -EINVAL : call_queue(q, s, m_enable, period_us);
}
static int q_rate(Queue *q, const Sensor *s, int32_t period_us) {
  return period_us < 0 ? -EINVAL : call_queue(q, s, m_rate, period_us);
}
static int q_disable(Queue *q, const Sensor *s) {
  JNIEnv *env = q && s ? acquire_env() : NULL;
  if (!env) return -EINVAL;
  int r = (*env)->CallStaticIntMethod(env, helper, m_disable, q->java, (jint)s->handle);
  return threw(env) ? -EINVAL : r;
}

static int q_has_events(Queue *q) {
  if (!q) return -EINVAL;
  struct pollfd p = {q->rd, POLLIN, 0};
  return poll(&p, 1, 0) > 0 ? 1 : -1;  // libandroid's: -1, not 0, with nothing to read
}

static ssize_t q_get_events(Queue *q, Event *out, size_t count) {
  if (!q || !out) return -EINVAL;
  size_t n = 0;
  while (n < count && recv(q->rd, &out[n], sizeof *out, MSG_DONTWAIT) == (ssize_t)sizeof *out) n++;
  return (ssize_t)n;
}

static int q_additional_info(Queue *q, bool enable) {
  (void)enable;  // no sensor here has additional information to report
  return q ? 0 : -EINVAL;
}

// ---------------------------------------------------------------- ASensor

// A NULL sensor (no such default sensor) gets libandroid's invalid value of each.
static const char *s_name(const Sensor *s) { return s ? s->name : NULL; }
static const char *s_vendor(const Sensor *s) { return s ? s->vendor : NULL; }
static const char *s_string_type(const Sensor *s) { return s ? s->string_type : NULL; }
static int s_type(const Sensor *s) { return s ? s->type : -1; }                // ASENSOR_TYPE_INVALID
static int s_handle(const Sensor *s) { return s ? s->handle : -1; }            // ASENSOR_INVALID
static float s_resolution(const Sensor *s) { return s ? s->resolution : NAN; }
static int s_min_delay(const Sensor *s) { return s ? s->min_delay : INT32_MIN; }  // ASENSOR_DELAY_INVALID
static int s_mode(const Sensor *s) { return s ? s->mode : -1; }                // AREPORTING_MODE_INVALID
static bool s_wake_up(const Sensor *s) { return s && s->wake_up; }
static int s_fifo(const Sensor *s) { return s ? 0 : -1; }                      // no FIFO; ASENSOR_FIFO_COUNT_INVALID
static bool s_direct_type(const Sensor *s, int channel_type) {
  (void)s, (void)channel_type;
  return false;
}
static int s_direct_rate(const Sensor *s) {
  (void)s;
  return 0;  // ASENSOR_DIRECT_RATE_STOP, also for NULL
}

// ---------------------------------------------------------------- events from Java

static void JNICALL send_event(JNIEnv *env, jclass c, jint fd, jint handle, jint type, jlong timestamp, jfloatArray values) {
  Event e = {.version = sizeof e, .sensor = handle, .type = type, .timestamp = timestamp};
  jsize n = (*env)->GetArrayLength(env, values);
  (*env)->GetFloatArrayRegion(env, values, 0, n < 16 ? n : 16, e.data);
  int8_t *bytes = (int8_t *)e.data;
  switch (type) {
    case 1: case 2: case 3: case 4: case 9: case 10:  // an ASensorVector: three axes, then its status
      bytes[12] = 3;  // ASENSOR_STATUS_ACCURACY_HIGH
      break;
    case 21:  // AHeartRateEvent: bpm, status
      bytes[4] = 3;
      break;
    case 19: {  // the step counter is a uint64_t
      float steps = e.data[0];
      e.u64[0] = (uint64_t)steps;
      break;
    }
  }
  send(fd, &e, sizeof e, MSG_DONTWAIT);  // full: the event is dropped, as a device's is
}

void nsensor_init(void *jenv) {
  JNIEnv *env = jenv;
  if (helper) return;
  if (pthread_key_create(&attach_key, detach)) return;
  (*env)->GetJavaVM(env, &vm);
  jclass c = (*env)->FindClass(env, "dev/apksim/NativeSensors");
  if (!c) {
    (*env)->ExceptionClear(env);
    fprintf(stderr, "[apksim] no dev.apksim.NativeSensors: native code gets no sensor manager\n");
    return;
  }
  m_list = (*env)->GetStaticMethodID(env, c, "list", "()Ljava/lang/String;");
  m_open = (*env)->GetStaticMethodID(env, c, "open", "(I)Ljava/lang/Object;");
  m_enable = (*env)->GetStaticMethodID(env, c, "enable", "(Ljava/lang/Object;II)I");
  m_rate = (*env)->GetStaticMethodID(env, c, "rate", "(Ljava/lang/Object;II)I");
  m_disable = (*env)->GetStaticMethodID(env, c, "disable", "(Ljava/lang/Object;I)I");
  m_close = (*env)->GetStaticMethodID(env, c, "close", "(Ljava/lang/Object;)V");
  JNINativeMethod natives[] = {{"send", "(IIIJ[F)V", (void *)send_event}};
  if ((*env)->ExceptionCheck(env) || (*env)->RegisterNatives(env, c, natives, 1)) {
    (*env)->ExceptionDescribe(env);
    (*env)->ExceptionClear(env);
    return;
  }
  helper = (*env)->NewGlobalRef(env, c);
}

void *nsensor_lookup(const char *name) {
  if (strncmp(name, "ASensor", 7)) return NULL;
  static const struct {
    const char *name;
    void *fn;
  } table[] = {
      {"ASensorManager_getInstance", (void *)m_instance},
      {"ASensorManager_getInstanceForPackage", (void *)m_instance_for_package},
      {"ASensorManager_getSensorList", (void *)m_sensor_list},
      {"ASensorManager_getDynamicSensorList", (void *)m_dynamic_list},
      {"ASensorManager_getDefaultSensor", (void *)m_default},
      {"ASensorManager_getDefaultSensorEx", (void *)m_default_ex},
      {"ASensorManager_createEventQueue", (void *)m_create_queue},
      {"ASensorManager_destroyEventQueue", (void *)m_destroy_queue},
      {"ASensorManager_createSharedMemoryDirectChannel", (void *)m_no_channel_memory},
      {"ASensorManager_createHardwareBufferDirectChannel", (void *)m_no_channel_buffer},
      {"ASensorManager_destroyDirectChannel", (void *)m_destroy_channel},
      {"ASensorManager_configureDirectReport", (void *)m_no_direct_report},
      {"ASensorEventQueue_registerSensor", (void *)q_register},
      {"ASensorEventQueue_enableSensor", (void *)q_enable},
      {"ASensorEventQueue_disableSensor", (void *)q_disable},
      {"ASensorEventQueue_setEventRate", (void *)q_rate},
      {"ASensorEventQueue_hasEvents", (void *)q_has_events},
      {"ASensorEventQueue_getEvents", (void *)q_get_events},
      {"ASensorEventQueue_requestAdditionalInfoEvents", (void *)q_additional_info},
      {"ASensor_getName", (void *)s_name},
      {"ASensor_getVendor", (void *)s_vendor},
      {"ASensor_getStringType", (void *)s_string_type},
      {"ASensor_getType", (void *)s_type},
      {"ASensor_getHandle", (void *)s_handle},
      {"ASensor_getResolution", (void *)s_resolution},
      {"ASensor_getMinDelay", (void *)s_min_delay},
      {"ASensor_getReportingMode", (void *)s_mode},
      {"ASensor_isWakeUpSensor", (void *)s_wake_up},
      {"ASensor_getFifoMaxEventCount", (void *)s_fifo},
      {"ASensor_getFifoReservedEventCount", (void *)s_fifo},
      {"ASensor_isDirectChannelTypeSupported", (void *)s_direct_type},
      {"ASensor_getHighestDirectReportRateLevel", (void *)s_direct_rate},
  };
  for (size_t i = 0; i < sizeof table / sizeof table[0]; i++) {
    if (!strcmp(name, table[i].name)) return table[i].fn;
  }
  return NULL;
}
