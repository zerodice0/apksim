// APKSIM_QUERY_TRACE=1: what the APK's own native libraries ask of the device, one line each on stderr:
// "[apksim] query-trace LIB+0xOFF call(arguments) = answer". Files and folders opened or looked at (libc calls and the
// library's own system calls), system properties, environment variables, libraries and symbols loaded at run time,
// commands run, connections, and what it asks of Java through JNI (classes, members, strings both ways). For comparing
// apksim's answers with a device's (docs/internals/native.md "What an app asks"). Only calls from ELF code are
// reported, after they are answered as ever: without the variable nothing here is reached and bionic_lookup and the
// JNI table hand out the shim's functions as they are.
#include <errno.h>
#include <jni.h>
#include <jvmti.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <unistd.h>

#include "elfloader.h"

int native_trace_on(void) {
  static int on = -1;
  if (on < 0) {
    const char *v = getenv("APKSIM_QUERY_TRACE");
    on = v && v[0] && strcmp(v, "0");
  }
  return on;
}

// One line in one write, so threads' lines do not mix. errno is the caller's to read: left as it was.
static void trace(const void *caller, const char *fmt, ...) {
  Module *m = elf_module_for(caller);
  if (!m) return;
  int saved = errno;
  char line[1200];
  int n = snprintf(line, sizeof line, "[apksim] query-trace %s+0x%lx ", m->name, (unsigned long)((uintptr_t)caller - m->base));
  if (n < 0 || n > 200) n = 200;
  va_list ap;
  va_start(ap, fmt);
  int k = vsnprintf(line + n, sizeof line - (size_t)n - 1, fmt, ap);
  va_end(ap);
  n += k < 0 ? 0 : k;
  if (n > (int)sizeof line - 2) n = (int)sizeof line - 2;
  for (int i = 0; i < n; i++) {
    if (line[i] == '\n' || line[i] == '\r') line[i] = ' ';
  }
  line[n] = '\n';
  (void)!write(2, line, (size_t)n + 1);
  errno = saved;
}

// The failing call's errno, in Android's numbers.
static int android_errno(void) {
#ifdef __APPLE__
  int bionic_errno_to_android(int host);
  return bionic_errno_to_android(errno);
#else
  return errno;
#endif
}

#define CALLER __builtin_return_address(0)
#define S(p) ((p) ? (const char *)(p) : "(null)")

// An int that is -1 on failure.
#define TRACE_INT(r, fmt, ...)                                                   \
  do {                                                                           \
    if ((r) < 0) trace(CALLER, fmt " = -1 errno=%d", __VA_ARGS__, android_errno()); \
    else trace(CALLER, fmt " = %d", __VA_ARGS__, (int)(r));                      \
  } while (0)
// A pointer that is NULL on failure.
#define TRACE_PTR(r, fmt, ...)                                                    \
  do {                                                                            \
    if (!(r)) trace(CALLER, fmt " = NULL errno=%d", __VA_ARGS__, android_errno()); \
    else trace(CALLER, fmt " = %p", __VA_ARGS__, (void *)(r));                    \
  } while (0)

#define REAL(name) static void *real_##name
typedef long (*Fn)(long, long, long, long, long, long);

REAL(open); REAL(open64); REAL(open_2); REAL(openat); REAL(openat64); REAL(openat_2);
REAL(fopen); REAL(fopen64); REAL(freopen); REAL(opendir);
REAL(stat); REAL(stat64); REAL(lstat); REAL(lstat64); REAL(fstatat); REAL(fstatat64);
REAL(access); REAL(faccessat); REAL(readlink); REAL(readlinkat); REAL(readlink_chk); REAL(readlinkat_chk);
REAL(realpath); REAL(statfs); REAL(statvfs);
REAL(getenv); REAL(property_get); REAL(property_find); REAL(property_read); REAL(property_read_callback);
REAL(dlopen); REAL(dlsym); REAL(dladdr); REAL(dl_iterate_phdr);
REAL(statfs64); REAL(statvfs64); REAL(creat); REAL(freopen64); REAL(dlvsym);
REAL(execv); REAL(execve); REAL(execvp); REAL(popen); REAL(system); REAL(posix_spawn); REAL(posix_spawnp); REAL(fork); REAL(vfork);
REAL(ptrace); REAL(prctl); REAL(getauxval); REAL(uname); REAL(kill); REAL(tgkill); REAL(raise); REAL(exit); REAL(_exit);
REAL(abort); REAL(connect); REAL(getaddrinfo); REAL(inotify_add_watch);

static int t_open(const char *p, int flags, int mode) {
  int r = ((int (*)(const char *, int, int))real_open)(p, flags, mode);
  TRACE_INT(r, "open(\"%s\", %#x)", S(p), flags);
  return r;
}
static int t_open64(const char *p, int flags, int mode) {
  int r = ((int (*)(const char *, int, int))real_open64)(p, flags, mode);
  TRACE_INT(r, "open64(\"%s\", %#x)", S(p), flags);
  return r;
}
static int t_open_2(const char *p, int flags) {
  int r = ((int (*)(const char *, int))real_open_2)(p, flags);
  TRACE_INT(r, "__open_2(\"%s\", %#x)", S(p), flags);
  return r;
}
static int t_openat(int d, const char *p, int flags, int mode) {
  int r = ((int (*)(int, const char *, int, int))real_openat)(d, p, flags, mode);
  TRACE_INT(r, "openat(%d, \"%s\", %#x)", d, S(p), flags);
  return r;
}
static int t_openat64(int d, const char *p, int flags, int mode) {
  int r = ((int (*)(int, const char *, int, int))real_openat64)(d, p, flags, mode);
  TRACE_INT(r, "openat64(%d, \"%s\", %#x)", d, S(p), flags);
  return r;
}
static int t_openat_2(int d, const char *p, int flags) {
  int r = ((int (*)(int, const char *, int))real_openat_2)(d, p, flags);
  TRACE_INT(r, "__openat_2(%d, \"%s\", %#x)", d, S(p), flags);
  return r;
}
static void *t_fopen(const char *p, const char *mode) {
  void *r = ((void *(*)(const char *, const char *))real_fopen)(p, mode);
  TRACE_PTR(r, "fopen(\"%s\", \"%s\")", S(p), S(mode));
  return r;
}
static void *t_fopen64(const char *p, const char *mode) {
  void *r = ((void *(*)(const char *, const char *))real_fopen64)(p, mode);
  TRACE_PTR(r, "fopen64(\"%s\", \"%s\")", S(p), S(mode));
  return r;
}
static void *t_freopen(const char *p, const char *mode, void *stream) {
  void *r = ((void *(*)(const char *, const char *, void *))real_freopen)(p, mode, stream);
  TRACE_PTR(r, "freopen(\"%s\", \"%s\")", S(p), S(mode));
  return r;
}
static void *t_opendir(const char *p) {
  void *r = ((void *(*)(const char *))real_opendir)(p);
  TRACE_PTR(r, "opendir(\"%s\")", S(p));
  return r;
}
#define T_STAT(name)                                                       \
  static int t_##name(const char *p, void *buf) {                          \
    int r = ((int (*)(const char *, void *))real_##name)(p, buf);          \
    TRACE_INT(r, #name "(\"%s\")", S(p));                                  \
    return r;                                                              \
  }
T_STAT(stat) T_STAT(stat64) T_STAT(lstat) T_STAT(lstat64) T_STAT(statfs) T_STAT(statvfs) T_STAT(statfs64) T_STAT(statvfs64)
static int t_creat(const char *p, int mode) {
  int r = ((int (*)(const char *, int))real_creat)(p, mode);
  TRACE_INT(r, "creat(\"%s\", %#o)", S(p), mode);
  return r;
}
static void *t_freopen64(const char *p, const char *mode, void *stream) {
  void *r = ((void *(*)(const char *, const char *, void *))real_freopen64)(p, mode, stream);
  TRACE_PTR(r, "freopen64(\"%s\", \"%s\")", S(p), S(mode));
  return r;
}
static int t_fstatat(int d, const char *p, void *buf, int flags) {
  int r = ((int (*)(int, const char *, void *, int))real_fstatat)(d, p, buf, flags);
  TRACE_INT(r, "fstatat(%d, \"%s\", %#x)", d, S(p), flags);
  return r;
}
static int t_fstatat64(int d, const char *p, void *buf, int flags) {
  int r = ((int (*)(int, const char *, void *, int))real_fstatat64)(d, p, buf, flags);
  TRACE_INT(r, "fstatat64(%d, \"%s\", %#x)", d, S(p), flags);
  return r;
}
static int t_access(const char *p, int mode) {
  int r = ((int (*)(const char *, int))real_access)(p, mode);
  TRACE_INT(r, "access(\"%s\", %d)", S(p), mode);
  return r;
}
static int t_faccessat(int d, const char *p, int mode, int flags) {
  int r = ((int (*)(int, const char *, int, int))real_faccessat)(d, p, mode, flags);
  TRACE_INT(r, "faccessat(%d, \"%s\", %d)", d, S(p), mode);
  return r;
}
static void trace_link(const void *caller, const char *call, const char *p, const char *b, ssize_t r) {
  if (r < 0) trace(caller, "%s(\"%s\") = -1 errno=%d", call, S(p), android_errno());
  else trace(caller, "%s(\"%s\") = \"%.*s\"", call, S(p), (int)r, b);
}
static ssize_t t_readlink(const char *p, char *b, size_t n) {
  ssize_t r = ((ssize_t (*)(const char *, char *, size_t))real_readlink)(p, b, n);
  trace_link(CALLER, "readlink", p, b, r);
  return r;
}
static ssize_t t_readlinkat(int d, const char *p, char *b, size_t n) {
  ssize_t r = ((ssize_t (*)(int, const char *, char *, size_t))real_readlinkat)(d, p, b, n);
  trace_link(CALLER, "readlinkat", p, b, r);
  return r;
}
static ssize_t t_readlink_chk(const char *p, char *b, size_t n, size_t cap) {
  ssize_t r = ((ssize_t (*)(const char *, char *, size_t, size_t))real_readlink_chk)(p, b, n, cap);
  trace_link(CALLER, "readlink", p, b, r);
  return r;
}
static ssize_t t_readlinkat_chk(int d, const char *p, char *b, size_t n, size_t cap) {
  ssize_t r = ((ssize_t (*)(int, const char *, char *, size_t, size_t))real_readlinkat_chk)(d, p, b, n, cap);
  trace_link(CALLER, "readlinkat", p, b, r);
  return r;
}
static char *t_realpath(const char *p, char *out) {
  char *r = ((char *(*)(const char *, char *))real_realpath)(p, out);
  if (r) trace(CALLER, "realpath(\"%s\") = \"%s\"", S(p), r);
  else trace(CALLER, "realpath(\"%s\") = NULL errno=%d", S(p), android_errno());
  return r;
}
static char *t_getenv(const char *name) {
  char *r = ((char *(*)(const char *))real_getenv)(name);
  trace(CALLER, "getenv(\"%s\") = %s%s%s", S(name), r ? "\"" : "", r ? r : "NULL", r ? "\"" : "");
  return r;
}
static int t_property_get(const char *name, char *value) {
  int r = ((int (*)(const char *, char *))real_property_get)(name, value);
  trace(CALLER, "__system_property_get(\"%s\") = \"%s\"", S(name), value ? value : "");
  return r;
}
static const void *t_property_find(const char *name) {
  const void *r = ((const void *(*)(const char *))real_property_find)(name);
  trace(CALLER, "__system_property_find(\"%s\") = %s", S(name), r ? "found" : "NULL");
  return r;
}
static int t_property_read(const void *pi, char *name, char *value) {
  int r = ((int (*)(const void *, char *, char *))real_property_read)(pi, name, value);
  trace(CALLER, "__system_property_read(\"%s\") = \"%s\"", name ? name : "", value ? value : "");
  return r;
}
typedef void (*PropertyCallback)(void *, const char *, const char *, uint32_t);
typedef struct { PropertyCallback cb; void *cookie; const void *caller; } PropertyRead;
static void property_seen(void *cookie, const char *name, const char *value, uint32_t serial) {
  PropertyRead *r = cookie;
  trace(r->caller, "__system_property_read_callback(\"%s\") = \"%s\"", S(name), S(value));
  r->cb(r->cookie, name, value, serial);
}
static void t_property_read_callback(const void *pi, PropertyCallback cb, void *cookie) {
  PropertyRead r = {cb, cookie, CALLER};
  ((void (*)(const void *, PropertyCallback, void *))real_property_read_callback)(pi, property_seen, &r);
}
// dlopen and dlsym search from their caller, so the shim's are told the library's address, as without the trace.
static void *t_dlopen(const char *name, int flags) {
  const void *caller = CALLER;
  void *r = common_dlopen(name, flags, caller);
  trace(caller, "dlopen(\"%s\", %#x) = %p", S(name), flags, r);
  return r;
}
static void *t_dlsym(void *handle, const char *name) {
  const void *caller = CALLER;
  void *r = common_symbol(handle, name, caller);
  trace(caller, "dlsym(%p, \"%s\") = %s", handle, S(name), r ? "found" : "NULL");
  return r;
}
static void *t_dlvsym(void *handle, const char *name, const char *version) {
  const void *caller = CALLER;
  void *r = common_symbol(handle, name, caller);  // versions are not read (bionic_common.c)
  trace(caller, "dlvsym(%p, \"%s\", \"%s\") = %s", handle, S(name), S(version), r ? "found" : "NULL");
  return r;
}
static int t_dladdr(const void *a, void *info) {
  int r = ((int (*)(const void *, void *))real_dladdr)(a, info);
  trace(CALLER, "dladdr(%p) = %d", a, r);
  return r;
}
static int t_dl_iterate_phdr(void *cb, void *data) {
  trace(CALLER, "%s", "dl_iterate_phdr()");
  return ((int (*)(void *, void *))real_dl_iterate_phdr)(cb, data);
}
static int t_execv(const char *p, char *const argv[]) {
  trace(CALLER, "execv(\"%s\")", S(p));
  return ((int (*)(const char *, char *const *))real_execv)(p, argv);
}
static int t_execve(const char *p, char *const argv[], char *const envp[]) {
  trace(CALLER, "execve(\"%s\")", S(p));
  return ((int (*)(const char *, char *const *, char *const *))real_execve)(p, argv, envp);
}
static int t_execvp(const char *p, char *const argv[]) {
  trace(CALLER, "execvp(\"%s\")", S(p));
  return ((int (*)(const char *, char *const *))real_execvp)(p, argv);
}
static int t_posix_spawnp(void *pid, const char *file, void *actions, void *attr, char *const argv[], char *const envp[]) {
  trace(CALLER, "posix_spawnp(\"%s\")", S(file));
  return ((int (*)(void *, const char *, void *, void *, char *const *, char *const *))real_posix_spawnp)(pid, file, actions, attr, argv, envp);
}
static void *t_popen(const char *command, const char *mode) {
  void *r = ((void *(*)(const char *, const char *))real_popen)(command, mode);
  TRACE_PTR(r, "popen(\"%s\", \"%s\")", S(command), S(mode));
  return r;
}
static int t_system(const char *command) {
  int r = ((int (*)(const char *))real_system)(command);
  TRACE_INT(r, "system(\"%s\")", S(command));
  return r;
}
static int t_posix_spawn(void *pid, const char *p, void *actions, void *attr, char *const argv[], char *const envp[]) {
  trace(CALLER, "posix_spawn(\"%s\")", S(p));
  return ((int (*)(void *, const char *, void *, void *, char *const *, char *const *))real_posix_spawn)(pid, p, actions, attr, argv, envp);
}
static int t_fork(void) {
  int r = ((int (*)(void))real_fork)();
  if (r) TRACE_INT(r, "%s", "fork()");
  return r;
}
static int t_vfork(void) {  // not vfork itself, whose child would return through this frame and the parent's memory
  int r = fork();
  if (r) TRACE_INT(r, "%s", "vfork()");
  return r;
}
static long t_ptrace(long request, long pid, long addr, long data) {
  long r = ((long (*)(long, long, long, long))real_ptrace)(request, pid, addr, data);
  TRACE_INT(r, "ptrace(%ld, %ld)", request, pid);
  return r;
}
static int t_prctl(int option, long a, long b, long c, long d) {
  int r = ((int (*)(int, long, long, long, long))real_prctl)(option, a, b, c, d);
  TRACE_INT(r, "prctl(%d, %ld)", option, a);
  return r;
}
static unsigned long t_getauxval(unsigned long type) {
  unsigned long r = ((unsigned long (*)(unsigned long))real_getauxval)(type);
  trace(CALLER, "getauxval(%lu) = %#lx", type, r);
  return r;
}
static int t_uname(char *u) {
  int r = ((int (*)(char *))real_uname)(u);
  // Linux's struct utsname: six fields of 65 bytes.
  if (!r && u) trace(CALLER, "uname() = %s %s %s %s %s", u, u + 65, u + 130, u + 195, u + 260);
  return r;
}
static int t_kill(int pid, int sig) {
  trace(CALLER, "kill(%d, %d)", pid, sig);
  return ((int (*)(int, int))real_kill)(pid, sig);
}
static int t_tgkill(int pid, int tid, int sig) {
  trace(CALLER, "tgkill(%d, %d, %d)", pid, tid, sig);
  return ((int (*)(int, int, int))real_tgkill)(pid, tid, sig);
}
static int t_raise(int sig) {
  trace(CALLER, "raise(%d)", sig);
  return ((int (*)(int))real_raise)(sig);
}
static void t_exit(int status) {
  trace(CALLER, "exit(%d)", status);
  ((void (*)(int))real_exit)(status);
}
static void t__exit(int status) {
  trace(CALLER, "_exit(%d)", status);
  ((void (*)(int))real__exit)(status);
}
static void t_abort(void) {
  trace(CALLER, "%s", "abort()");
  ((void (*)(void))real_abort)();
}
static int t_connect(int fd, const unsigned char *address, unsigned length) {
  int r = ((int (*)(int, const void *, unsigned))real_connect)(fd, address, length);
  // Linux's sockaddr: a 16-bit family first; AF_UNIX 1, AF_INET 2, AF_INET6 10.
  char to[128] = "?";
  if (address && length >= 2) {
    int family = address[0] | address[1] << 8;
    unsigned port = length >= 4 ? (unsigned)address[2] << 8 | address[3] : 0;
    if (family == 1) snprintf(to, sizeof to, "unix:%.*s", (int)length - 2, address + 2);
    else if (family == 2 && length >= 8) snprintf(to, sizeof to, "%u.%u.%u.%u:%u", address[4], address[5], address[6], address[7], port);
    else if (family == 10 && length >= 24) {
      char ip[64] = "?";
      inet_ntop(AF_INET6, address + 8, ip, sizeof ip);
      snprintf(to, sizeof to, "[%s]:%u", ip, port);
    } else snprintf(to, sizeof to, "family %d", family);
  }
  TRACE_INT(r, "connect(%s)", to);
  return r;
}
static int t_getaddrinfo(const char *host, const char *service, const void *hints, void *out) {
  int r = ((int (*)(const char *, const char *, const void *, void *))real_getaddrinfo)(host, service, hints, out);
  trace(CALLER, "getaddrinfo(\"%s\", \"%s\") = %d", S(host), S(service), r);
  return r;
}
static int t_inotify_add_watch(int fd, const char *p, uint32_t mask) {
  int r = ((int (*)(int, const char *, uint32_t))real_inotify_add_watch)(fd, p, mask);
  TRACE_INT(r, "inotify_add_watch(\"%s\", %#x)", S(p), mask);
  return r;
}

#define T(symbol, id) {symbol, (void *)t_##id, &real_##id}
static const struct { const char *name; void *traced; void **real; } traced[] = {
    T("open", open), T("open64", open64), T("__open_2", open_2), T("openat", openat), T("openat64", openat64),
    T("__openat_2", openat_2), T("fopen", fopen), T("fopen64", fopen64), T("freopen", freopen), T("opendir", opendir),
    T("stat", stat), T("stat64", stat64), T("lstat", lstat), T("lstat64", lstat64), T("fstatat", fstatat),
    T("fstatat64", fstatat64), T("access", access), T("faccessat", faccessat), T("readlink", readlink),
    T("readlinkat", readlinkat), T("__readlink_chk", readlink_chk), T("__readlinkat_chk", readlinkat_chk),
    T("realpath", realpath), T("statfs", statfs), T("statvfs", statvfs), T("getenv", getenv),
    T("__system_property_get", property_get), T("__system_property_find", property_find),
    T("__system_property_read", property_read), T("__system_property_read_callback", property_read_callback),
    T("dlopen", dlopen), T("dlsym", dlsym), T("dladdr", dladdr), T("dl_iterate_phdr", dl_iterate_phdr),
    T("execv", execv), T("execve", execve), T("execvp", execvp), T("popen", popen), T("system", system),
    T("posix_spawn", posix_spawn), T("fork", fork), T("vfork", vfork), T("ptrace", ptrace), T("prctl", prctl),
    T("getauxval", getauxval), T("uname", uname), T("kill", kill), T("tgkill", tgkill), T("raise", raise),
    T("exit", exit), T("_exit", _exit), T("abort", abort), T("connect", connect), T("getaddrinfo", getaddrinfo),
    T("inotify_add_watch", inotify_add_watch), T("statfs64", statfs64), T("statvfs64", statvfs64), T("creat", creat),
    T("freopen64", freopen64), T("dlvsym", dlvsym), T("posix_spawnp", posix_spawnp),
};

void *native_trace_wrap(const char *name, void *fn) {
  if (!fn) return fn;
  for (size_t i = 0; i < sizeof traced / sizeof traced[0]; i++) {
    if (!strcmp(traced[i].name, name)) {
      *traced[i].real = fn;
      return traced[i].traced;
    }
  }
  return fn;
}

// A system call the library makes itself (rawsyscalls.c): arm64 Linux's number, the path for those that take one.
void native_trace_syscall(const void *caller, long n, long a, long b, long c, long result) {
  const char *path = n == 56 || n == 48 || n == 439 || n == 79 || n == 78 ? (const char *)b : n == 43 ? (const char *)a : NULL;
  if (path) trace(caller, "syscall %ld (\"%s\", %#lx) = %ld", n, path, c, result);
  else if (n != 57 && n != 63 && n != 64 && n != 98 && n != 101 && n != 113 && n != 115) {  // not closes, reads, writes, futexes, clocks, sleeps
    trace(caller, "syscall %ld (%#lx, %#lx, %#lx) = %ld", n, a, b, c, result);
  }
}

// ---------------------------------------------------------------- JNI: what native code asks of Java

static jvmtiEnv *jvmti;
static struct JNINativeInterface_ next;  // the table below this one: the JVM's, or the bridge's own entries

static void class_name(jclass c, char *out, size_t size) {
  char *signature = NULL;
  if (c && jvmti && (*jvmti)->GetClassSignature(jvmti, c, &signature, NULL) == JVMTI_ERROR_NONE && signature) {
    snprintf(out, size, "%s", signature);
    (*jvmti)->Deallocate(jvmti, (unsigned char *)signature);
  } else {
    snprintf(out, size, "?");
  }
}

static jclass JNICALL j_find_class(JNIEnv *env, const char *name) {
  jclass r = next.FindClass(env, name);
  trace(CALLER, "jni FindClass(\"%s\") = %s", S(name), r ? "found" : "NULL");
  return r;
}
#define J_MEMBER(fn, type, id)                                                       \
  static type JNICALL j_##id(JNIEnv *env, jclass c, const char *name, const char *sig) { \
    type r = next.fn(env, c, name, sig);                                             \
    if (elf_module_for(CALLER)) {                                                    \
      char cls[256];                                                                 \
      class_name(c, cls, sizeof cls);                                                \
      trace(CALLER, "jni " #fn "(%s %s %s) = %s", cls, S(name), S(sig), r ? "found" : "NULL"); \
    }                                                                                \
    return r;                                                                        \
  }
J_MEMBER(GetMethodID, jmethodID, get_method_id)
J_MEMBER(GetStaticMethodID, jmethodID, get_static_method_id)
J_MEMBER(GetFieldID, jfieldID, get_field_id)
J_MEMBER(GetStaticFieldID, jfieldID, get_static_field_id)
static jstring JNICALL j_new_string_utf(JNIEnv *env, const char *s) {
  trace(CALLER, "jni NewStringUTF(\"%.300s\")", S(s));
  return next.NewStringUTF(env, s);
}
static const char *JNICALL j_get_string_utf_chars(JNIEnv *env, jstring s, jboolean *copy) {
  const char *r = next.GetStringUTFChars(env, s, copy);
  trace(CALLER, "jni GetStringUTFChars() = \"%.300s\"", S(r));
  return r;
}

void native_trace_jni(void *ti, struct JNINativeInterface_ *table) {
  jvmti = ti;
  next = *table;
  table->FindClass = j_find_class;
  table->GetMethodID = j_get_method_id;
  table->GetStaticMethodID = j_get_static_method_id;
  table->GetFieldID = j_get_field_id;
  table->GetStaticFieldID = j_get_static_field_id;
  table->NewStringUTF = j_new_string_utf;
  table->GetStringUTFChars = j_get_string_utf_chars;
}
