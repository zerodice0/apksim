// The log lines native code writes through liblog (__android_log_print and the rest, bionic.c), on their way to the
// ring `adb logcat` reads (AdbLog.java), where a device's logd keeps them. Native threads (Dart's own pthreads, an
// engine's) log from anywhere, and none of them may be attached to the JVM for it: a line goes into a byte ring here,
// and one Java thread (NativeLog.java) takes the lines out through JNI. Nothing is kept until Java turns it on, so an
// instance nobody reads the log of pays one flag test per line. A writer never waits for the reader: a full ring drops
// the line. The stderr copy bionic.c writes stays as it was.
#include <jni.h>
#include <pthread.h>
#ifndef __APPLE__
#include <sys/syscall.h>
#include <unistd.h>
#endif
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define RING_BYTES (1u << 20)
#define MAX_MSG 4096  // logcat's own limit is 4068; the Java side cuts there

static volatile int log_on;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t wake = PTHREAD_COND_INITIALIZER;
static pthread_cond_t acked_cond = PTHREAD_COND_INITIALIZER;
static unsigned char *ring;  // [head, head + used) modulo RING_BYTES
static uint32_t head, used;
// Records put in the ring, records the reader took with its last drain, and records it has added to AdbLog.
static uint64_t emitted, taken, acked;

// A record: u32 length of what follows, u8 priority, u8 0, u16 tag length, u64 thread id, u64 epoch nanoseconds, the
// tag, then the message (no terminator). Little-endian on the hosts apksim runs on.
#define REC_HEADER 24

static void ring_put(const void *src, uint32_t n) {
  const unsigned char *p = src;
  uint32_t at = (head + used) % RING_BYTES, first = RING_BYTES - at < n ? RING_BYTES - at : n;
  memcpy(ring + at, p, first);
  memcpy(ring, p + first, n - first);
  used += n;
}

// Called by bionic.c for each log call (the message may hold several lines; Java splits them). The thread id is the
// one the shim's gettid gives the writing thread. The record goes into the ring piece by piece under the lock, so a
// log call adds no buffer of its own to the caller's stack (a handler on a small signal stack may log).
void native_log_emit(int prio, const char *tag, const char *msg) {
  if (!log_on) return;
#ifdef __APPLE__
  uint64_t tid;
  pthread_threadid_np(NULL, &tid);
#else
  uint64_t tid = (uint64_t)syscall(SYS_gettid);
#endif
  if (!tag) tag = "";
  if (!msg) msg = "";
  size_t tl = strnlen(tag, 255), ml = strnlen(msg, MAX_MSG);
  uint32_t body = (uint32_t)(REC_HEADER - 4 + tl + ml);
  struct timespec ts;
  clock_gettime(CLOCK_REALTIME, &ts);
  uint64_t nanos = (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
  unsigned char h[REC_HEADER];
  uint16_t tl16 = (uint16_t)tl;
  memcpy(h, &body, 4);
  h[4] = (unsigned char)prio;
  h[5] = 0;
  memcpy(h + 6, &tl16, 2);
  memcpy(h + 8, &tid, 8);
  memcpy(h + 16, &nanos, 8);
  pthread_mutex_lock(&lock);
  if (ring && RING_BYTES - used >= 4 + body) {
    ring_put(h, REC_HEADER);
    ring_put(tag, (uint32_t)tl);
    ring_put(msg, (uint32_t)ml);
    emitted++;
    pthread_cond_signal(&wake);
  }
  pthread_mutex_unlock(&lock);
}

// Waits (up to `ms`) until the reader has added every line written so far to the log: a process about to abort gives
// its last words time to reach it, and a test's failure bundle has its lines before it is written.
void native_log_flush(int ms) {
  if (!log_on) return;
  struct timespec until;
  clock_gettime(CLOCK_REALTIME, &until);
  until.tv_sec += ms / 1000;
  until.tv_nsec += (ms % 1000) * 1000000L;
  if (until.tv_nsec >= 1000000000L) {
    until.tv_sec++;
    until.tv_nsec -= 1000000000L;
  }
  pthread_mutex_lock(&lock);
  uint64_t target = emitted;
  while (acked < target && pthread_cond_timedwait(&acked_cond, &lock, &until) == 0) {}
  pthread_mutex_unlock(&lock);
}

JNIEXPORT void JNICALL Java_dev_apksim_NativeLog_nativeStart(JNIEnv *env, jclass c) {
  pthread_mutex_lock(&lock);
  if (!ring) ring = malloc(RING_BYTES);
  if (ring) log_on = 1;
  pthread_mutex_unlock(&lock);
}

// Every record there is now, waiting for one if the ring is empty (null only if memory ran out).
JNIEXPORT jbyteArray JNICALL Java_dev_apksim_NativeLog_nativeDrain(JNIEnv *env, jclass c) {
  pthread_mutex_lock(&lock);
  while (used == 0 && log_on) pthread_cond_wait(&wake, &lock);
  uint32_t n = used;
  unsigned char *copy = n ? malloc(n) : NULL;
  if (copy) {
    uint32_t first = RING_BYTES - head < n ? RING_BYTES - head : n;
    memcpy(copy, ring + head, first);
    memcpy(copy + first, ring, n - first);
    head = (head + n) % RING_BYTES;
    used = 0;
    taken = emitted;
  }
  pthread_mutex_unlock(&lock);
  if (!copy) return NULL;
  jbyteArray out = (*env)->NewByteArray(env, (jsize)n);
  if (out) (*env)->SetByteArrayRegion(env, out, 0, (jsize)n, (const jbyte *)copy);
  free(copy);
  return out;
}

// The records of the last drain are in AdbLog now.
JNIEXPORT void JNICALL Java_dev_apksim_NativeLog_nativeAck(JNIEnv *env, jclass c) {
  pthread_mutex_lock(&lock);
  acked = taken;
  pthread_cond_broadcast(&acked_cond);
  pthread_mutex_unlock(&lock);
}

JNIEXPORT void JNICALL Java_dev_apksim_NativeLog_nativeFlush(JNIEnv *env, jclass c, jint ms) { native_log_flush(ms); }
