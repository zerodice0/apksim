// Part of libloaderfixture.so: bionic calls whose structs, constants or calling convention differ from the host C
// library's, so that finding the host's function by name is wrong. Every struct a call fills is followed by guard
// bytes: the host's is often larger than Android's (a statfs of 2168 bytes against 120 on macOS), and the rest of it
// landed on whatever the caller kept next to it. Also the variadic functions (Android passes their arguments in
// registers, macOS on the stack) and dlopen's failures. A device passes all of it. NativeLoaderTest runs it.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <android/log.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <poll.h>
#include <sys/epoll.h>
#include <sys/inotify.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/time.h>
#include <sys/un.h>
#include <sys/utsname.h>
#include <termios.h>
#include <uchar.h>
#include <unistd.h>
#include <wchar.h>
#include <zlib.h>

static char err[400];
#define FAIL(...) do { snprintf(err, sizeof err, __VA_ARGS__); return err; } while (0)

// The struct, filled with 0xA5 like the bytes after it.
#define GUARDED(T, name) struct { T v; unsigned char after[2600]; } name; memset(&name, 0xA5, sizeof name)
#define INTACT(name) intact(name.after, sizeof name.after)
static int intact(const unsigned char *p, size_t n) {
  for (size_t i = 0; i < n; i++) if (p[i] != 0xA5) return 0;
  return 1;
}

static const char *check_uname(void) {
  GUARDED(struct utsname, u);
  if (uname(&u.v)) FAIL("uname: errno %d", errno);
  if (!INTACT(u)) FAIL("uname wrote past struct utsname");
  if (strcmp(u.v.sysname, "Linux")) FAIL("uname's sysname is \"%.60s\"", u.v.sysname);
#if defined(__aarch64__)
  if (strcmp(u.v.machine, "aarch64")) FAIL("uname's machine is \"%.60s\"", u.v.machine);
#else
  if (strcmp(u.v.machine, "x86_64")) FAIL("uname's machine is \"%.60s\"", u.v.machine);
#endif
  int major = 0, minor = -1;
  if (sscanf(u.v.release, "%d.%d", &major, &minor) != 2 || major < 3) FAIL("uname's release is \"%.60s\"", u.v.release);
  return "ok";
}

static const char *check_statfs(const char *dir) {
  int fd = open(dir, O_RDONLY | O_DIRECTORY);
  if (fd < 0) FAIL("open(%s): errno %d", dir, errno);
#define SAME(what, call, T)                                                                                       \
  do {                                                                                                            \
    GUARDED(T, s);                                                                                                \
    if (call) FAIL(what ": errno %d", errno);                                                                     \
    if (!INTACT(s)) FAIL(what " wrote past its struct");                                                          \
    if (s.v.f_bsize < 512 || s.v.f_bsize > (1 << 24) || s.v.f_frsize < 512 || s.v.f_frsize > (1 << 24))           \
      FAIL(what ": f_bsize %lu, f_frsize %lu", (unsigned long)s.v.f_bsize, (unsigned long)s.v.f_frsize);           \
    if (s.v.f_blocks * s.v.f_frsize < (1u << 24) || s.v.f_bavail > s.v.f_blocks || s.v.f_bfree > s.v.f_blocks)     \
      FAIL(what ": %lu blocks, %lu free", (unsigned long)s.v.f_blocks, (unsigned long)s.v.f_bfree);                \
  } while (0)
  SAME("statfs", statfs(dir, &s.v), struct statfs);
  SAME("statfs64", statfs64(dir, &s.v), struct statfs64);
  SAME("fstatfs", fstatfs(fd, &s.v), struct statfs);
  SAME("fstatfs64", fstatfs64(fd, &s.v), struct statfs64);
  SAME("statvfs", statvfs(dir, &s.v), struct statvfs);
  SAME("statvfs64", statvfs64(dir, &s.v), struct statvfs64);
  SAME("fstatvfs", fstatvfs(fd, &s.v), struct statvfs);
  SAME("fstatvfs64", fstatvfs64(fd, &s.v), struct statvfs64);
  struct statvfs v;
  if (statvfs(dir, &v) || v.f_namemax != 255) FAIL("statvfs: f_namemax %lu", v.f_namemax);
  errno = 0;
  if (statfs("/no/such/folder", &(struct statfs){0}) != -1 || errno != ENOENT) FAIL("statfs of no folder: errno %d", errno);
  close(fd);
  return "ok";
}

static const char *check_times(void) {
  GUARDED(struct timeval, t);
  if (gettimeofday(&t.v, NULL)) FAIL("gettimeofday: errno %d", errno);
  if (!INTACT(t)) FAIL("gettimeofday wrote past struct timeval");
  if (t.v.tv_usec < 0 || t.v.tv_usec >= 1000000) FAIL("gettimeofday gave %ld microseconds", (long)t.v.tv_usec);
  if (t.v.tv_sec < 1600000000) FAIL("gettimeofday gave %ld seconds", (long)t.v.tv_sec);
  GUARDED(struct rusage, r);
  if (getrusage(RUSAGE_SELF, &r.v)) FAIL("getrusage: errno %d", errno);
  if (!INTACT(r)) FAIL("getrusage wrote past struct rusage");
  if (r.v.ru_utime.tv_usec < 0 || r.v.ru_utime.tv_usec >= 1000000) FAIL("getrusage: ru_utime %ld us", (long)r.v.ru_utime.tv_usec);
  // Kilobytes on Linux, bytes on macOS.
  if (r.v.ru_maxrss < 1024 || r.v.ru_maxrss > 64L << 20) FAIL("getrusage: ru_maxrss %ld kB", r.v.ru_maxrss);
  return "ok";
}

static const char *check_termios(void) {
  int p[2];
  if (pipe(p)) FAIL("pipe failed");
  GUARDED(struct termios, t);
  errno = 0;
  if (tcgetattr(p[0], &t.v) != -1 || errno != ENOTTY) FAIL("tcgetattr on a pipe: errno %d", errno);
  if (!INTACT(t)) FAIL("tcgetattr wrote past struct termios");
  tcgetattr(0, &t.v);  // a terminal here when apksim runs in one
  if (!INTACT(t)) FAIL("tcgetattr(0) wrote past struct termios");
  errno = 0;
  if (tcgetattr(-1, &t.v) != -1 || errno != EBADF) FAIL("tcgetattr(-1): errno %d", errno);
  close(p[0]);
  close(p[1]);
  return "ok";
}

static const char *check_sigaltstack(void) {
  GUARDED(stack_t, old);
  if (sigaltstack(NULL, &old.v)) FAIL("sigaltstack(NULL): errno %d", errno);
  if (!INTACT(old)) FAIL("sigaltstack wrote past stack_t");
  if (old.v.ss_flags & ~(SS_DISABLE | SS_ONSTACK)) FAIL("sigaltstack: ss_flags %#x", old.v.ss_flags);
  static char stack[65536];
  stack_t ss = {.ss_sp = stack, .ss_size = sizeof stack}, now;
  if (sigaltstack(&ss, NULL)) FAIL("sigaltstack(64 KB): errno %d", errno);
  if (sigaltstack(NULL, &now) || now.ss_sp != stack || now.ss_size != sizeof stack || now.ss_flags) FAIL("the stack set is not the one reported");
  errno = 0;
  ss.ss_size = 16;
  if (sigaltstack(&ss, NULL) != -1 || errno != ENOMEM) FAIL("a 16-byte stack: errno %d", errno);
  if (sigaltstack(&old.v, NULL)) FAIL("sigaltstack (restore): errno %d", errno);
  if (sigaltstack(NULL, &now) || (now.ss_flags & SS_DISABLE) != (old.v.ss_flags & SS_DISABLE)) FAIL("the old stack was not restored");
  return "ok";
}

static const char *check_rlimits(void) {
  GUARDED(struct rlimit, files);
  if (getrlimit(RLIMIT_NOFILE, &files.v)) FAIL("getrlimit(NOFILE): errno %d", errno);
  if (!INTACT(files)) FAIL("getrlimit wrote past struct rlimit");
  if (files.v.rlim_cur < 64 || files.v.rlim_cur != (rlim_t)sysconf(_SC_OPEN_MAX))
    FAIL("getrlimit(NOFILE) is %lu, sysconf(_SC_OPEN_MAX) %ld", (unsigned long)files.v.rlim_cur, sysconf(_SC_OPEN_MAX));
  struct rlimit same = files.v, again;
  if (setrlimit(RLIMIT_NOFILE, &same)) FAIL("setrlimit(NOFILE) to itself: errno %d", errno);
  if (prlimit(0, RLIMIT_NOFILE, NULL, &again)) FAIL("prlimit(NOFILE): errno %d", errno);
  if (again.rlim_cur != files.v.rlim_cur) FAIL("prlimit(NOFILE) is %lu", (unsigned long)again.rlim_cur);
  struct rlimit as;
  if (getrlimit(RLIMIT_AS, &as)) FAIL("getrlimit(AS): errno %d", errno);
  // No limit, unless the container or shell this runs in has one; macOS's own RLIM_INFINITY is another number.
  if (as.rlim_cur == 0x7fffffffffffffffUL) FAIL("getrlimit(AS) is macOS's RLIM_INFINITY");
  errno = 0;
  if (getrlimit(99, &as) != -1 || errno != EINVAL) FAIL("getrlimit(99): errno %d", errno);
  return "ok";
}

static const char *check_multibyte(void) {
  // "a", e acute, the euro sign, an emoji outside the BMP.
  static const char text[] = "a\xc3\xa9\xe2\x82\xac\xf0\x9f\x98\x80";
  static const wchar_t wide[] = {'a', 0xe9, 0x20ac, 0x1f600, 0};
  GUARDED(mbstate_t, st);
  memset(&st.v, 0, sizeof st.v);
  const char *p = text;
  for (int i = 0; i < 4; i++) {
    wchar_t c = 0;
    size_t n = mbrtowc(&c, p, strlen(p), &st.v);
    if (n != (size_t)(i + 1) || c != wide[i]) FAIL("mbrtowc %d: %zd, U+%04x", i, n, c);
    p += n;
  }
  // A character a byte at a time: the state holds what came before.
  wchar_t c = 0;
  if (mbrtowc(&c, "\xe2", 1, &st.v) != (size_t)-2 || mbsinit(&st.v)) FAIL("mbrtowc of the first of three bytes");
  if (mbrtowc(&c, "\x82", 1, &st.v) != (size_t)-2) FAIL("mbrtowc of the second of three bytes");
  if (mbrtowc(&c, "\xac", 1, &st.v) != 1 || c != 0x20ac || !mbsinit(&st.v)) FAIL("mbrtowc of the third byte: U+%04x", c);
  errno = 0;
  if (mbrtowc(&c, "\xff", 1, &st.v) != (size_t)-1 || errno != EILSEQ) FAIL("mbrtowc of 0xff: errno %d", errno);
  memset(&st.v, 0, sizeof st.v);
  if (mbrtowc(&c, "\xc0\x80", 2, &st.v) != (size_t)-1) FAIL("mbrtowc took an overlong NUL");
  memset(&st.v, 0, sizeof st.v);
  if (mbrlen(text + 1, 8, &st.v) != 2) FAIL("mbrlen");
  if (mbrtowc(&c, "", 1, &st.v) != 0 || c != 0) FAIL("mbrtowc of NUL");
  wchar_t out[16];
  const char *src = text;
  if (mbsrtowcs(NULL, &src, 0, &st.v) != 4 || src != text) FAIL("mbsrtowcs(NULL) counts wrong");
  if (mbsrtowcs(out, &src, 16, &st.v) != 4 || src || wmemcmp(out, wide, 5)) FAIL("mbsrtowcs");
  src = text;
  if (mbsnrtowcs(out, &src, 4, 16, &st.v) != 2 || out[1] != 0xe9) FAIL("mbsnrtowcs of four bytes");
  memset(&st.v, 0, sizeof st.v);
  char mb[16];
  if (wcrtomb(mb, 0x20ac, &st.v) != 3 || memcmp(mb, "\xe2\x82\xac", 3)) FAIL("wcrtomb");
  errno = 0;
  if (wcrtomb(mb, 0x110000, &st.v) != (size_t)-1 || errno != EILSEQ) FAIL("wcrtomb past Unicode: errno %d", errno);
  const wchar_t *wsrc = wide;
  if (wcsrtombs(NULL, &wsrc, 0, &st.v) != 10) FAIL("wcsrtombs(NULL) counts wrong");
  if (wcsrtombs(mb, &wsrc, sizeof mb, &st.v) != 10 || wsrc || strcmp(mb, text)) FAIL("wcsrtombs");
  wsrc = wide;
  if (wcsrtombs(mb, &wsrc, 5, &st.v) != 3 || wsrc != wide + 2) FAIL("wcsrtombs into five bytes");
  wsrc = wide;
  if (wcsnrtombs(mb, &wsrc, 2, sizeof mb, &st.v) != 3) FAIL("wcsnrtombs of two");
  char16_t u16[2] = {0, 0};
  if (mbrtoc16(&u16[0], text + 6, 4, &st.v) != 4 || mbrtoc16(&u16[1], "x", 1, &st.v) != (size_t)-3 || u16[0] != 0xd83d || u16[1] != 0xde00)
    FAIL("mbrtoc16 gave %04x %04x", u16[0], u16[1]);
  size_t first = c16rtomb(mb, 0xd83d, &st.v);
  if (first != 0 || c16rtomb(mb, 0xde00, &st.v) != 4 || memcmp(mb, text + 6, 4)) FAIL("c16rtomb");
  // AAPCS64 lets a caller leave the upper bits of a 16-bit argument's register set; Apple's arm64 ABI does not.
  size_t (*volatile dirty)(char *, uint32_t, mbstate_t *) = (void *)c16rtomb;
  if (dirty(mb, 0xdead0041u, &st.v) != 1 || mb[0] != 'A') FAIL("c16rtomb with upper bits set");
  char32_t u32 = 0;
  if (mbrtoc32(&u32, text + 6, 4, &st.v) != 4 || u32 != 0x1f600) FAIL("mbrtoc32");
  if (c32rtomb(mb, 0xe9, &st.v) != 2) FAIL("c32rtomb");
  if (!INTACT(st)) FAIL("a multibyte function wrote past mbstate_t");
  if (mbstowcs(out, text, 16) != 4 || wcstombs(mb, wide, sizeof mb) != 10) FAIL("mbstowcs, wcstombs");
  if (mbtowc(&c, text + 3, 3) != 3 || c != 0x20ac || wctomb(mb, 0xe9) != 2) FAIL("mbtowc, wctomb");
  return "ok";
}

static const char *check_files(const char *dir) {
  char a[512], b[512];
  snprintf(a, sizeof a, "%s/libcfixture", dir);
  snprintf(b, sizeof b, "%s/libcfixture/file", dir);
  unlink(b);
  rmdir(a);
  int at = open(dir, O_RDONLY | O_DIRECTORY);
  if (at < 0) FAIL("open(%s): errno %d", dir, errno);
  if (mkdirat(at, "libcfixture", 0700)) FAIL("mkdirat: errno %d", errno);
  int fd = openat(at, "libcfixture/file", O_RDWR | O_CREAT, 0600);
  if (fd < 0) FAIL("openat: errno %d", errno);
  // Writes that msync(MS_SYNC) must keep: Linux's 4 is macOS's MS_KILLPAGES.
  size_t page = (size_t)sysconf(_SC_PAGESIZE);
  if (ftruncate(fd, (off_t)page)) FAIL("ftruncate: errno %d", errno);
  char *m = mmap(NULL, page, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if (m == MAP_FAILED) FAIL("mmap: errno %d", errno);
  memset(m, 'x', page);
  if (msync(m, page, MS_SYNC)) FAIL("msync(MS_SYNC): errno %d", errno);
  if (m[0] != 'x' || m[page - 1] != 'x') FAIL("msync(MS_SYNC) lost the mapping's writes");
  char back = 0;
  if (pread(fd, &back, 1, (off_t)page - 1) != 1 || back != 'x') FAIL("msync(MS_SYNC) did not reach the file");
  errno = 0;
  if (msync(m, page, MS_SYNC | MS_ASYNC) != -1 || errno != EINVAL) FAIL("msync(MS_SYNC|MS_ASYNC): errno %d", errno);
  munmap(m, page);
  // utimensat's UTIME_OMIT and UTIME_NOW have other values on macOS, as AT_FDCWD has.
  struct timespec set[2] = {{1000, 0}, {2000, 0}}, omit[2] = {{0, UTIME_OMIT}, {3000, 0}};
  struct stat s;
  if (utimensat(AT_FDCWD, b, set, 0) || utimensat(at, "libcfixture/file", omit, 0)) FAIL("utimensat: errno %d", errno);
  if (stat(b, &s) || s.st_mtim.tv_sec != 3000) FAIL("utimensat set mtime to %ld", (long)s.st_mtim.tv_sec);
  struct timespec now[2] = {{0, UTIME_OMIT}, {0, UTIME_NOW}};
  if (futimens(fd, now) || fstat(fd, &s) || s.st_mtim.tv_sec < 1600000000) FAIL("futimens(UTIME_NOW) set mtime to %ld", (long)s.st_mtim.tv_sec);
  close(fd);
  if (faccessat(at, "libcfixture/file", R_OK, 0)) FAIL("faccessat: errno %d", errno);
  // AT_FDCWD is -100 here and -2 on macOS: a relative path is where that shows.
  errno = 0;
  if (faccessat(AT_FDCWD, "no-such-file-here", F_OK, 0) != -1 || errno != ENOENT) FAIL("faccessat(AT_FDCWD): errno %d", errno);
  errno = 0;
  if (unlinkat(AT_FDCWD, "no-such-file-here", 0) != -1 || errno != ENOENT) FAIL("unlinkat(AT_FDCWD): errno %d", errno);
  errno = 0;
  if (unlinkat(at, "libcfixture", AT_REMOVEDIR) != -1 || (errno != ENOTEMPTY && errno != EEXIST)) FAIL("unlinkat of a full folder: errno %d", errno);
  if (unlinkat(at, "libcfixture/file", 0)) FAIL("unlinkat(file): errno %d", errno);
  if (unlinkat(at, "libcfixture", AT_REMOVEDIR)) FAIL("unlinkat(AT_REMOVEDIR): errno %d", errno);
  if (!access(a, F_OK)) FAIL("unlinkat(AT_REMOVEDIR) left the folder");
  close(at);
  return "ok";
}

static void on_signal(int sig) { (void)sig; }
static const char *check_signals(void) {
  if (kill(getpid(), 0)) FAIL("kill(self, 0): errno %d", errno);
  struct sigaction sa = {.sa_handler = on_signal}, old;
  if (sigaction(SIGUSR1, &sa, &old)) FAIL("sigaction: errno %d", errno);
  // SIGUSR1 is 10 here, which macOS calls SIGBUS.
  if (raise(SIGUSR1) || kill(getpid(), SIGUSR1) || pthread_kill(pthread_self(), SIGUSR1)) FAIL("raising SIGUSR1 failed: errno %d", errno);
  sigaction(SIGUSR1, &old, NULL);
  if (raise(SIGCHLD)) FAIL("raise(SIGCHLD) failed");  // 17, macOS's SIGSTOP; ignored by default
  if (tgkill(getpid(), gettid(), 0)) FAIL("tgkill(0): errno %d", errno);
  errno = 0;
  if (tgkill(getpid(), gettid(), 99) != -1 || errno != EINVAL) FAIL("tgkill(99): errno %d", errno);
  if (pthread_kill(pthread_self(), 99) != EINVAL) FAIL("pthread_kill(99) was not EINVAL");
  return "ok";
}

static int call_vswprintf(wchar_t *out, size_t n, const wchar_t *f, ...) {
  va_list v;
  va_start(v, f);
  int r = vswprintf(out, n, f, v);
  va_end(v);
  return r;
}
static int call_vdprintf(int fd, const char *f, ...) {
  va_list v;
  va_start(v, f);
  int r = vdprintf(fd, f, v);
  va_end(v);
  return r;
}

#pragma clang diagnostic ignored "-Wformat-truncation"
static const char *check_variadics(const char *dir) {
  wchar_t w[64];
  // More arguments than registers, integers and doubles mixed.
  int n = swprintf(w, 64, L"%d %s %ls %.2f %c %d %d %d %.1f", 7, "narrow", L"wide_", 1.5, 'z', 2, 3, 4, 9.25);
  if (n != 31 || wcscmp(w, L"7 narrow wide_ 1.50 z 2 3 4 9.2")) FAIL("swprintf gave %d characters", n);
  if (call_vswprintf(w, 64, L"%5d|%-4ls|%06.2f", 42, L"w", 3.14159) != 17 || wcscmp(w, L"   42|w   |003.14")) FAIL("vswprintf");
  if (swprintf(w, 4, L"%d", 12345) != -1) FAIL("swprintf into a short buffer was not -1");
  char s[700];
  char raw[4] = {'a', 'b', 'c', 'd'};  // no NUL: the precision bounds the read
  if (snprintf(s, sizeof s, "%.*s|%-6.3s|", 4, raw, raw) != 12 || strcmp(s, "abcd|abc   |")) FAIL("snprintf(%%.*s) gave \"%s\"", s);
  char *heap = NULL;
  if (asprintf(&heap, "%s-%d-%.3f", "asprintf", 5, 0.125) != 16 || !heap || strcmp(heap, "asprintf-5-0.125")) FAIL("asprintf gave \"%.60s\"", heap ? heap : "(null)");
  free(heap);
  int p[2];
  if (pipe(p)) FAIL("pipe failed");
  if (dprintf(p[1], "%s %d;", "dprintf", 11) != 11) FAIL("dprintf");
  if (call_vdprintf(p[1], "%s %.1f", "vdprintf", 2.5) != 12) FAIL("vdprintf");
  memset(s, 0, sizeof s);
  if (read(p[0], s, sizeof s) != 23 || strcmp(s, "dprintf 11;vdprintf 2.5")) FAIL("dprintf wrote \"%s\"", s);
  close(p[0]);
  close(p[1]);
  int a = 0, b = 0;
  wchar_t word[16];
  if (swscanf(L"12 euro 0x1f", L"%d %15ls %x", &a, word, &b) != 3 || a != 12 || b != 31 || wcscmp(word, L"euro")) FAIL("swscanf read %d and %d", a, b);
  char path[512];
  snprintf(path, sizeof path, "%s/libcfixture.txt", dir);
  FILE *f = fopen(path, "w+e");
  if (!f) FAIL("fopen: errno %d", errno);
  // Longer than any fixed buffer a formatter might use.
  static char big[9001];
  memset(big, 'b', 9000);
  if (fprintf(f, "%s", big) != 9000 || fflush(f) || ftell(f) != 9000) FAIL("fprintf of 9000 characters wrote %ld", ftell(f));
  fclose(f);
  f = fopen(path, "we");
  if (!f || fwprintf(f, L"%ls %d", L"w", 77) != 4) FAIL("fwprintf");
  fclose(f);
  memset(s, 0, sizeof s);
  f = fopen(path, "re");
  if (!f || !fgets(s, sizeof s, f) || strcmp(s, "w 77")) FAIL("fwprintf wrote \"%s\"", s);
  fclose(f);
  gzFile z = gzopen(path, "wb");
  if (!z || gzprintf(z, "%s:%d:%.1f", "gz", 3, 4.5) != 8) FAIL("gzprintf");
  gzclose(z);
  memset(s, 0, sizeof s);
  z = gzopen(path, "rb");
  if (!z || gzread(z, s, 64) != 8 || strcmp(s, "gz:3:4.5")) FAIL("gzprintf wrote \"%s\"", s);
  gzclose(z);
  unlink(path);
  errno = 0;
  if (execl("/no/such/program", "program", "one", "two", (char *)NULL) != -1 || errno != ENOENT) FAIL("execl: errno %d", errno);
  return "ok";
}

// Characters past ASCII through %ls and %lc: Android's locale is always UTF-8.
static const char *check_wide_text(void) {
  wchar_t w[16], word[16];
  char s[700];
  if (swprintf(w, 16, L"%4ls|%s", L"\u20ac", "\xc3\xa9") != 6 || wcscmp(w, L"   \u20ac|\u00e9")) FAIL("swprintf(%%ls, %%s)");
  if (snprintf(s, sizeof s, "%ls|%6.2ls|%lc", L"\u00e9\u20ac", L"abcd", (wint_t)0x20ac) != 5 + 1 + 6 + 1 + 3 ||
      strcmp(s, "\xc3\xa9\xe2\x82\xac|    ab|\xe2\x82\xac")) FAIL("snprintf(%%ls, %%lc) gave \"%s\"", s);
  static wchar_t lots[601];
  wmemset(lots, 'q', 600);
  if (snprintf(s, sizeof s, "%ls", lots) != 600 || strlen(s) != 600) FAIL("snprintf of 600 wide characters gave %zu", strlen(s));
  if (swscanf(L"\u20acuro", L"%15ls", word) != 1 || wcscmp(word, L"\u20acuro")) FAIL("swscanf(%%ls)");
  return "ok";
}

static const char *check_dlopen(const char *dir) {
  dlerror();
  void *self = dlopen(NULL, RTLD_NOW);
  if (!self || !dlsym(self, "getpid")) FAIL("dlopen(NULL) does not give the process's libraries");
  void *libc = dlopen("libc.so", RTLD_NOW);
  if (!libc || dlsym(libc, "getpid") != dlsym(RTLD_DEFAULT, "getpid")) FAIL("dlopen(libc.so)");
  // A system library's handle finds the library's own function, not one of that name an app's library defines: this one
  // defines getpagesize (loaderfixture.c, interposing it).
  Dl_info info;
  void *pagesize = dlsym(libc, "getpagesize");
  if (pagesize && dladdr(pagesize, &info) && info.dli_fname && strstr(info.dli_fname, "loaderfixture")) FAIL("dlsym(libc.so, getpagesize) is this library's own");
  static const char *system_libs[] = {"libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so", "libEGL.so", "libGLESv2.so"};
  for (size_t i = 0; i < sizeof system_libs / sizeof system_libs[0]; i++)
    if (!dlopen(system_libs[i], RTLD_NOW)) FAIL("dlopen(%s): %s", system_libs[i], dlerror());
  // The APK's own libraries, by name and through a folder that holds no such file.
  if (!dlopen("libloaderfixture.so", RTLD_NOW | RTLD_NOLOAD)) FAIL("dlopen(libloaderfixture.so, RTLD_NOLOAD): %s", dlerror());
  if (dlerror()) FAIL("dlerror after a dlopen that worked");
  static const char *absent[] = {"libdoesnotexist.so", "libOpenCL.so", "/vendor/lib64/libOpenCL.so", "/no/such/folder/libnope.so"};
  for (size_t i = 0; i < sizeof absent / sizeof absent[0]; i++) {
    if (dlopen(absent[i], RTLD_NOW)) {
      if (i == 0 || i == 3) FAIL("dlopen(%s) gave a handle", absent[i]);
      continue;  // a device may have OpenCL
    }
    const char *e = dlerror();
    if (!e || !strstr(e, strrchr(absent[i], '/') ? strrchr(absent[i], '/') + 1 : absent[i])) FAIL("dlerror after dlopen(%s): %s", absent[i], e ? e : "NULL");
    if (dlerror()) FAIL("dlerror did not clear the error");
  }
  if (dlopen("libdoesnotexist.so", RTLD_NOW | RTLD_NOLOAD)) FAIL("dlopen(RTLD_NOLOAD) of no library gave a handle");
  if (dlsym(RTLD_DEFAULT, "no_such_symbol_here")) FAIL("dlsym found a symbol nobody has");
  dlerror();
  // Functions of macOS, glibc and the JVM that Android has not.
  static const char *hosts[] = {"mach_absolute_time", "NSLog", "gnu_get_libc_version", "JNI_CreateJavaVM"};
  for (size_t i = 0; i < sizeof hosts / sizeof hosts[0]; i++) {
    if (dlsym(RTLD_DEFAULT, hosts[i])) FAIL("dlsym found %s", hosts[i]);
    const char *why = dlerror();
    if (!why || !strstr(why, hosts[i])) FAIL("dlerror after dlsym(%s): %s", hosts[i], why ? why : "NULL");
  }
  if (dlsym(RTLD_DEFAULT, "no_such_symbol_here")) FAIL("dlsym found a symbol nobody has");
  const char *e = dlerror();
  if (!e || !strstr(e, "no_such_symbol_here")) FAIL("dlerror after dlsym: %s", e ? e : "NULL");
  (void)dir;
  return "ok";
}

// inotify as Dart's FileSystemEntity.watch uses it (every Flutter engine imports it): a watched folder reports a file
// created, written, renamed (one cookie for both halves) and deleted, each with the file's name; read gives whole
// events only (EINVAL for a buffer too small for the next one); FIONREAD counts the queued bytes; epoll sees the fd
// readable; removing the watch queues IN_IGNORED.
static unsigned char ino_buf[4096];
static size_t ino_have, ino_at;
// The next event, waiting up to 2 s for one: NULL when none came.
static const struct inotify_event *ino_next(int fd) {
  if (ino_at >= ino_have) {
    ino_at = ino_have = 0;
    struct pollfd p = {fd, POLLIN, 0};
    if (poll(&p, 1, 2000) != 1) return NULL;
    ssize_t n = read(fd, ino_buf, sizeof ino_buf);
    if (n <= 0) return NULL;
    ino_have = (size_t)n;
  }
  const struct inotify_event *e = (const struct inotify_event *)(ino_buf + ino_at);
  ino_at += sizeof *e + e->len;
  return e;
}
#define EXPECT(fd, wd_, mask_, name_)                                                                             \
  do {                                                                                                          \
    const struct inotify_event *e = ino_next(fd);                                                               \
    if (!e) FAIL("no event where %s %s was expected", #mask_, name_ ? name_ : "");                              \
    if (e->wd != (wd_) || e->mask != (mask_) || (name_ ? !e->len || strcmp(e->name, name_ ? name_ : "")         \
                                                       : e->len != 0))                                          \
      FAIL("event wd %d mask %#x name \"%s\" where wd %d %s %s was expected", e->wd, e->mask, e->len ? e->name : "", \
           (int)(wd_), #mask_, name_ ? name_ : "");                                                             \
    if (e->len % sizeof(struct inotify_event)) FAIL("name length %u is not a multiple of the header's", e->len);    \
    last = e;                                                                                                   \
  } while (0)
static const char *check_inotify(const char *base) {
  char dir[512], a[600], b[600];  // a and b in dir; the rotation's a.1 is a's name plus ".1"
  snprintf(dir, sizeof dir, "%s/inotify-%d", base, getpid());
  snprintf(a, sizeof a, "%s/a", dir);
  snprintf(b, sizeof b, "%s/b", dir);
  unlink(a), unlink(b), rmdir(dir);
  if (mkdir(dir, 0700)) FAIL("mkdir: errno %d", errno);
  ino_have = ino_at = 0;
  const struct inotify_event *last = NULL;
  if (inotify_init1(0x1234) != -1 || errno != EINVAL) FAIL("inotify_init1(bad flags) was not EINVAL (errno %d)", errno);
  int fd = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
  if (fd < 0) FAIL("inotify_init1: errno %d", errno);
  if (!(fcntl(fd, F_GETFD) & FD_CLOEXEC)) FAIL("IN_CLOEXEC: no FD_CLOEXEC");
  int wd = inotify_add_watch(fd, dir, IN_CREATE | IN_DELETE | IN_MODIFY | IN_MOVED_FROM | IN_MOVED_TO | IN_DELETE_SELF);
  if (wd < 0) FAIL("inotify_add_watch: errno %d", errno);
  if (inotify_add_watch(fd, a, IN_MODIFY) != -1 || errno != ENOENT) FAIL("a watch of a missing file was not ENOENT (errno %d)", errno);
  char tiny[8];
  if (read(fd, tiny, sizeof tiny) != -1 || errno != EAGAIN) FAIL("read with nothing queued was not EAGAIN (errno %d)", errno);
  int ep = epoll_create1(EPOLL_CLOEXEC);
  struct epoll_event ev = {.events = EPOLLIN, .data.u64 = 7};
  if (ep < 0 || epoll_ctl(ep, EPOLL_CTL_ADD, fd, &ev)) FAIL("epoll_ctl of an inotify fd: errno %d", errno);
  int f = open(a, O_CREAT | O_WRONLY | O_CLOEXEC, 0600);
  if (f < 0) FAIL("open: errno %d", errno);
  struct epoll_event got;
  if (epoll_wait(ep, &got, 1, 2000) != 1 || got.data.u64 != 7 || !(got.events & EPOLLIN)) FAIL("epoll did not see the fd readable");
  int avail = 0;
  if (ioctl(fd, FIONREAD, &avail) || avail < (int)(sizeof(struct inotify_event) + 2)) FAIL("FIONREAD answered %d", avail);
  if (read(fd, tiny, sizeof tiny) != -1 || errno != EINVAL) FAIL("a read too small for the event was not EINVAL (errno %d)", errno);
  EXPECT(fd, wd, IN_CREATE, "a");
  if (write(f, "x", 1) != 1) FAIL("write: errno %d", errno);
  close(f);
  EXPECT(fd, wd, IN_MODIFY, "a");
  if (rename(a, b)) FAIL("rename: errno %d", errno);
  EXPECT(fd, wd, IN_MOVED_FROM, "a");
  uint32_t cookie = last->cookie;
  EXPECT(fd, wd, IN_MOVED_TO, "b");
  if (!cookie || last->cookie != cookie) FAIL("rename's cookies %u and %u", cookie, last->cookie);
  if (unlink(b)) FAIL("unlink: errno %d", errno);
  EXPECT(fd, wd, IN_DELETE, "b");
  // A log rotated: renamed, then made again and written at once. The rename comes first, then the new file and its
  // write, whatever the names' order.
  f = open(a, O_CREAT | O_WRONLY | O_CLOEXEC, 0600);
  if (f < 0) FAIL("open: errno %d", errno);
  close(f);
  EXPECT(fd, wd, IN_CREATE, "a");
  char a1[700];
  snprintf(a1, sizeof a1, "%s.1", a);
  if (rename(a, a1)) FAIL("rename to a.1: errno %d", errno);
  f = open(a, O_CREAT | O_WRONLY | O_CLOEXEC, 0600);
  if (f < 0 || write(f, "y", 1) != 1) FAIL("open and write: errno %d", errno);
  close(f);
  EXPECT(fd, wd, IN_MOVED_FROM, "a");
  EXPECT(fd, wd, IN_MOVED_TO, "a.1");
  EXPECT(fd, wd, IN_CREATE, "a");
  EXPECT(fd, wd, IN_MODIFY, "a");
  // A watched file that loses one of its two names is still there: its link count changed, it was not deleted.
  int wd2 = inotify_add_watch(fd, a1, IN_ATTRIB | IN_DELETE_SELF);
  if (wd2 < 0 || wd2 == wd) FAIL("inotify_add_watch of a file: %d, errno %d", wd2, errno);
  if (link(a1, b) || unlink(b)) FAIL("link and unlink: errno %d", errno);
  int attrib = 0;
  for (const struct inotify_event *e; (e = ino_next(fd)) && !(e->wd == wd && e->mask == IN_DELETE);) {
    if (e->wd == wd2 && e->mask == IN_ATTRIB) attrib = 1;
    else if (e->wd == wd2) FAIL("a file that kept a name had event %#x", e->mask);
  }
  if (!attrib) FAIL("no IN_ATTRIB for the watched file's link count");
  if (inotify_rm_watch(fd, wd2)) FAIL("inotify_rm_watch of the file's watch: errno %d", errno);
  for (const struct inotify_event *e; (e = ino_next(fd)) && !(e->wd == wd2 && e->mask == IN_IGNORED);)
    if (e->wd == wd2 && e->mask != IN_ATTRIB) FAIL("event %#x for the file's watch before its IN_IGNORED", e->mask);
  unlink(a1);
  EXPECT(fd, wd, IN_DELETE, "a.1");
  unlink(a);
  EXPECT(fd, wd, IN_DELETE, "a");
  if (inotify_rm_watch(fd, wd)) FAIL("inotify_rm_watch: errno %d", errno);
  EXPECT(fd, wd, IN_IGNORED, (const char *)NULL);
  if (inotify_rm_watch(fd, wd) != -1 || errno != EINVAL) FAIL("removing a removed watch was not EINVAL (errno %d)", errno);
  // A watched folder that is removed with its file: the file's IN_DELETE, then IN_DELETE_SELF (Linux adds IN_ISDIR
  // for a folder's own) and IN_IGNORED, whatever the files' link counts. Events of other watches are skipped.
  char sub[600], subf[700];
  snprintf(sub, sizeof sub, "%s/sub", dir);
  snprintf(subf, sizeof subf, "%s/f", sub);
  if (mkdir(sub, 0700)) FAIL("mkdir sub: errno %d", errno);
  f = open(subf, O_CREAT | O_WRONLY | O_CLOEXEC, 0600);
  if (f < 0) FAIL("open in sub: errno %d", errno);
  close(f);
  int wd3 = inotify_add_watch(fd, sub, IN_DELETE | IN_DELETE_SELF | IN_MODIFY);
  int wd4 = inotify_add_watch(fd, dir, IN_CREATE | IN_DELETE | IN_DELETE_SELF);
  if (wd3 < 0 || wd4 < 0) FAIL("inotify_add_watch of a folder in a folder: %d and %d, errno %d", wd3, wd4, errno);
  if (unlink(subf) || rmdir(sub)) FAIL("unlink and rmdir in sub: errno %d", errno);
  static const uint32_t order[3] = {IN_DELETE, IN_DELETE_SELF, IN_IGNORED};
  for (int i = 0; i < 3;) {
    const struct inotify_event *e = ino_next(fd);
    if (!e) FAIL("no event where %#x of the removed folder was expected", order[i]);
    if (e->wd == wd4) continue;
    if (e->wd != wd3 || (e->mask & ~IN_ISDIR) != order[i] || (i == 0 && (!e->len || strcmp(e->name, "f"))))
      FAIL("event wd %d mask %#x name \"%s\" where wd %d %#x was expected", e->wd, e->mask, e->len ? e->name : "", wd3, order[i]);
    i++;
  }
  if (inotify_rm_watch(fd, wd4)) FAIL("inotify_rm_watch of the outer folder's second watch: errno %d", errno);
  // A folder watched for IN_ATTRIB too: a file made and written at once is IN_CREATE then IN_MODIFY; a second name
  // linked to it is IN_CREATE alone (its link count is the file's own attribute, not the folder's); removing names is
  // IN_DELETE alone. Events of other watches are skipped.
  char at[600], atx[700], aty[700];
  snprintf(at, sizeof at, "%s/attr", dir);
  snprintf(atx, sizeof atx, "%s/x", at);
  snprintf(aty, sizeof aty, "%s/y", at);
  if (mkdir(at, 0700)) FAIL("mkdir attr: errno %d", errno);
  int wd5 = inotify_add_watch(fd, at, IN_CREATE | IN_DELETE | IN_ATTRIB | IN_MODIFY);
  if (wd5 < 0) FAIL("inotify_add_watch of attr: errno %d", errno);
  f = open(atx, O_CREAT | O_WRONLY | O_CLOEXEC, 0600);
  if (f < 0 || write(f, "z", 1) != 1) FAIL("open and write in attr: errno %d", errno);
  close(f);
  static const struct { uint32_t mask; const char *name; } attr_order[] = {
      {IN_CREATE, "x"}, {IN_MODIFY, "x"}, {IN_CREATE, "y"}, {IN_DELETE, "y"}, {IN_DELETE, "x"}, {IN_IGNORED, NULL}};
  for (int i = 0; i < 6;) {
    if (i == 2 && link(atx, aty)) FAIL("link in attr: errno %d", errno);
    if (i == 3 && unlink(aty)) FAIL("unlink y: errno %d", errno);
    if (i == 4 && unlink(atx)) FAIL("unlink x: errno %d", errno);
    if (i == 5 && inotify_rm_watch(fd, wd5)) FAIL("inotify_rm_watch of attr: errno %d", errno);
    const struct inotify_event *e;
    do e = ino_next(fd);
    while (e && e->wd != wd5);
    if (!e) FAIL("no event where %#x %s in attr was expected", attr_order[i].mask, attr_order[i].name ? attr_order[i].name : "");
    if (e->mask != attr_order[i].mask || (attr_order[i].name ? !e->len || strcmp(e->name, attr_order[i].name) : e->len != 0))
      FAIL("event mask %#x name \"%s\" in attr where %#x %s was expected", e->mask, e->len ? e->name : "", attr_order[i].mask,
           attr_order[i].name ? attr_order[i].name : "");
    i++;
  }
  rmdir(at);
  rmdir(dir);
  close(ep);
  close(fd);
  return "ok";
}

// prctl(PR_SET_NAME) names the calling thread and PR_GET_NAME reads it back, cut to 15 bytes (Cronet's jni_zero reads
// it; apksim answered EINVAL).
#include <sys/prctl.h>
#include <sys/auxv.h>
#ifdef __aarch64__
#include <asm/hwcap.h>
#include <sys/ifunc.h>
#endif
static const char *check_prctl_name(void) {
  char before[16] = {0}, got[16] = {0};
  if (prctl(PR_GET_NAME, before)) FAIL("prctl(PR_GET_NAME): errno %d", errno);
  if (prctl(PR_SET_NAME, "fixture-name-too-long")) FAIL("prctl(PR_SET_NAME): errno %d", errno);
  if (prctl(PR_GET_NAME, got)) FAIL("prctl(PR_GET_NAME) after PR_SET_NAME: errno %d", errno);
  prctl(PR_SET_NAME, before);
  if (strcmp(got, "fixture-name-to")) FAIL("PR_GET_NAME gave \"%s\", not the 15 bytes PR_SET_NAME set", got);
  return "ok";
}

// What every arm64 and x86_64 device answers: a page size, and on arm64 the CPU's FP and SIMD bits (libraries pick
// their NEON and crypto paths by AT_HWCAP), the same from getauxval as from /proc/self/auxv.
static const char *check_auxv(void) {
  if (getauxval(AT_PAGESZ) != (unsigned long)sysconf(_SC_PAGESIZE)) FAIL("AT_PAGESZ %lu", getauxval(AT_PAGESZ));
#ifdef __aarch64__
  unsigned long hwcap = getauxval(AT_HWCAP);
  if ((hwcap & 3) != 3) FAIL("AT_HWCAP %#lx lacks fp and asimd", hwcap);
  // RDM came in ARMv8.1, so a CPU with the dot product (ARMv8.2) has it.
  if ((hwcap & HWCAP_ASIMDDP) && !(hwcap & HWCAP_ASIMDRDM)) FAIL("AT_HWCAP %#lx has asimddp and no asimdrdm", hwcap);
#endif
  int fd = open("/proc/self/auxv", O_RDONLY);
  if (fd < 0) return "ok";  // a device may refuse an app its auxv
  unsigned long pair[2];
  const char *bad = "ok";
  while (read(fd, pair, sizeof pair) == sizeof pair && pair[0]) {
    if ((pair[0] == AT_HWCAP || pair[0] == AT_PAGESZ || pair[0] == AT_CLKTCK) && getauxval(pair[0]) != pair[1]) bad = "getauxval and /proc/self/auxv differ";
  }
  close(fd);
  return bad;
}

// /proc/cpuinfo (a block per CPU) and /proc/self/statm (seven counts of pages), which every device has and engines read.
static const char *check_proc_files(void) {
  FILE *f = fopen("/proc/cpuinfo", "r");
  if (!f) FAIL("fopen /proc/cpuinfo: errno %d", errno);
  char line[1024];
  long processors = 0, features = 0, dot = 0, rdm = 0;
  while (fgets(line, sizeof line, f)) {
    if (!strncmp(line, "processor\t:", 11)) processors++;
#ifdef __aarch64__
    if (!strncmp(line, "Features\t:", 10) && strstr(line, " asimd")) features++;
    if (!strncmp(line, "Features\t:", 10) && strstr(line, " asimddp")) dot++;
    if (!strncmp(line, "Features\t:", 10) && strstr(line, " asimdrdm")) rdm++;
#else
    if (!strncmp(line, "flags\t\t:", 8)) features++;
#endif
  }
  fclose(f);
  if (processors < 1 || processors > sysconf(_SC_NPROCESSORS_CONF) || features != processors)
    FAIL("/proc/cpuinfo: %ld processors, %ld with features", processors, features);
  if (rdm < dot) FAIL("/proc/cpuinfo: asimddp without asimdrdm");
  char path[64];
  snprintf(path, sizeof path, "/proc/%d/statm", getpid());
  const char *paths[] = {"/proc/self/statm", path};
  for (int i = 0; i < 2; i++) {
    long size = 0, resident = 0, shared = -1, text = -1, lib = -1, data = -1, dirty = -1;
    f = fopen(paths[i], "r");
    if (!f) FAIL("fopen %s: errno %d", paths[i], errno);
    int n = fscanf(f, "%ld %ld %ld %ld %ld %ld %ld", &size, &resident, &shared, &text, &lib, &data, &dirty);
    fclose(f);
    if (n != 7 || resident <= 0 || size < resident || shared < 0 || shared > resident)
      FAIL("%s: %d fields, size %ld resident %ld shared %ld", paths[i], n, size, resident, shared);
    // The counts are of the pages sysconf names: a few MB at the least, not more than the machine has.
    if (resident < (1 << 20) / sysconf(_SC_PAGESIZE) || resident > sysconf(_SC_PHYS_PAGES)) FAIL("%s: resident %ld pages", paths[i], resident);
  }
  return "ok";
}

static int ifunc_answer(void) { return 1; }
#ifdef __aarch64__
// An arm64 IFUNC resolver gets AT_HWCAP with _IFUNC_ARG_HWCAP set, and the same again in a struct with AT_HWCAP2:
// libraries pick their NEON and crypto routines there, at load.
static uint64_t ifunc_hwcap;
static __ifunc_arg_t ifunc_seen;
static void *ifunc_resolver(uint64_t hwcap, const __ifunc_arg_t *arg) {
  ifunc_hwcap = hwcap;
  if (hwcap & _IFUNC_ARG_HWCAP) ifunc_seen = *arg;
  return (void *)ifunc_answer;
}
#else
static void *ifunc_resolver(void) { return (void *)ifunc_answer; }
#endif
// Both ways a library calls one: its own (an IRELATIVE relocation) and an exported one (an IFUNC symbol).
__attribute__((visibility("hidden"))) int ifunc_own(void) __attribute__((ifunc("ifunc_resolver")));
int ifunc_exported(void) __attribute__((ifunc("ifunc_resolver")));

static const char *check_ifunc(void) {
  if (ifunc_own() != 1) FAIL("a library's own IFUNC did not call its function");
  if (ifunc_exported() != 1) FAIL("an exported IFUNC did not call its function");
  int (*found)(void) = (int (*)(void))dlsym(RTLD_DEFAULT, "ifunc_exported");
  if (!found || found() != 1) FAIL("dlsym of an IFUNC did not give its function");
#ifdef __aarch64__
  unsigned long hwcap = getauxval(AT_HWCAP);
  if (ifunc_hwcap != (hwcap | _IFUNC_ARG_HWCAP)) FAIL("the resolver got %#llx, AT_HWCAP is %#lx", (unsigned long long)ifunc_hwcap, hwcap);
  if (ifunc_seen._size != sizeof(__ifunc_arg_t) || ifunc_seen._hwcap != hwcap || ifunc_seen._hwcap2 != getauxval(AT_HWCAP2))
    FAIL("the resolver's struct: size %lu hwcap %#lx hwcap2 %#lx", ifunc_seen._size, ifunc_seen._hwcap, ifunc_seen._hwcap2);
#endif
  return "ok";
}

// /proc/self/exe is a link to the process's binary, which code reads for its own executable (Dart's
// Platform.resolvedExecutable): lstat says a link, readlink and readlinkat answer an absolute path of that length, and
// /proc/PID/exe of this process is the same. A Flutter release build's Dart VM crashed where lstat failed.
static const char *check_proc_exe(void) {
  struct stat st;
  if (lstat("/proc/self/exe", &st)) FAIL("lstat(/proc/self/exe): errno %d", errno);
  if (!S_ISLNK(st.st_mode)) FAIL("/proc/self/exe is not a link (mode %o)", (unsigned)st.st_mode);
  char a[4097], b[4097];
  ssize_t n = readlink("/proc/self/exe", a, sizeof a - 1);
  if (n <= 0 || a[0] != '/') FAIL("readlink(/proc/self/exe) gave %zd", n);
  a[n] = 0;
  if (n != (ssize_t)st.st_size && st.st_size) FAIL("readlink gave %zd bytes, lstat said %lld", n, (long long)st.st_size);
  ssize_t m = readlinkat(AT_FDCWD, "/proc/self/exe", b, sizeof b - 1);
  if (m != n || memcmp(a, b, (size_t)n)) FAIL("readlinkat(/proc/self/exe) gave %zd, not readlink's %s", m, a);
  char pid[64];
  snprintf(pid, sizeof pid, "/proc/%d/exe", (int)getpid());
  m = readlink(pid, b, sizeof b - 1);
  if (m != n || memcmp(a, b, (size_t)n)) FAIL("readlink(%s) gave %zd, not /proc/self/exe's %s", pid, m, a);
  m = readlink("/proc/thread-self/exe", b, sizeof b - 1);
  if (m != n || memcmp(a, b, (size_t)n)) FAIL("readlink(/proc/thread-self/exe) gave %zd, not /proc/self/exe's %s", m, a);
  if (fstatat(AT_FDCWD, "/proc/self/exe", &st, AT_SYMLINK_NOFOLLOW) || !S_ISLNK(st.st_mode)) FAIL("fstatat(/proc/self/exe, AT_SYMLINK_NOFOLLOW) is not a link (errno %d)", errno);
  return "ok";
}

// A copy of an epoll fd (F_DUPFD_CLOEXEC, as mio's Registry::try_clone takes when tokio's runtime starts, dup, dup2,
// dup3, F_DUPFD) is the same instance: what one registers, the other waits for, and it outlives the original's close. apksim refused
// epoll_ctl on the copy (EINVAL), and a Rust library's tokio runtime panicked.
static const char *check_epoll_dup(void) {
  int ep = epoll_create1(EPOLL_CLOEXEC), p[2];
  if (ep < 0 || pipe(p)) FAIL("epoll_create1 or pipe: errno %d", errno);
  int copy = fcntl(ep, F_DUPFD_CLOEXEC, 3), other = dup(ep);
  if (copy < 0 || other < 0) FAIL("F_DUPFD_CLOEXEC or dup of an epoll fd: errno %d", errno);
  struct epoll_event ev = {.events = EPOLLIN, .data.u64 = 7}, out;
  if (epoll_ctl(copy, EPOLL_CTL_ADD, p[0], &ev)) FAIL("epoll_ctl on F_DUPFD_CLOEXEC's copy: errno %d", errno);
  if (write(p[1], "x", 1) != 1) FAIL("write: errno %d", errno);
  if (epoll_wait(ep, &out, 1, 1000) != 1 || out.data.u64 != 7) FAIL("the original did not see what the copy registered");
  close(ep);
  if (epoll_ctl(other, EPOLL_CTL_ADD, p[0], &ev) != -1 || errno != EEXIST) FAIL("dup's copy after the original's close: ADD of a registered fd was not EEXIST (errno %d)", errno);
  if (epoll_wait(other, &out, 1, 1000) != 1 || out.data.u64 != 7) FAIL("dup's copy did not wait for the registered fd after the original's close");
  // dup2, dup3 and F_DUPFD copies are the same instance too, and a dup2 over another instance's fd closes that one first.
  int ep2 = epoll_create1(0);
  if (ep2 < 0) FAIL("epoll_create1: errno %d", errno);
  int high = fcntl(other, F_DUPFD, 100), three = dup3(other, high + 1, O_CLOEXEC);
  if (high < 100 || three != high + 1) FAIL("F_DUPFD or dup3 of an epoll fd: %d, %d (errno %d)", high, three, errno);
  if (dup2(other, ep2) != ep2) FAIL("dup2 over another epoll fd: errno %d", errno);
  int fds[] = {high, three, ep2};
  for (int i = 0; i < 3; i++) {
    if (epoll_ctl(fds[i], EPOLL_CTL_MOD, p[0], &ev)) FAIL("epoll_ctl MOD on copy %d: errno %d", i, errno);
    if (epoll_wait(fds[i], &out, 1, 1000) != 1 || out.data.u64 != 7) FAIL("copy %d did not wait for the registered fd", i);
  }
  close(copy);
  close(other);
  close(high);
  close(three);
  close(ep2);
  close(p[0]);
  close(p[1]);
  return "ok";
}

// A close, dup2 or dup3 of a number that can be no descriptor is EBADF and leaves the epoll instances as they were.
// Flutter's engine closes AT_FDCWD (-100). apksim indexed each instance's table with it and cleared a byte 796 bytes
// ahead of the table, in whatever the process had allocated there, and the JVM crashed later. With nothing registered
// there is no table yet, and INT_MIN lands 16 GB below one: both fault at once if the number is ever used as an index.
static const char *check_close_invalid(void) {
  int ep = epoll_create1(EPOLL_CLOEXEC), empty = epoll_create1(EPOLL_CLOEXEC), p[2];
  if (ep < 0 || empty < 0 || pipe(p)) FAIL("epoll_create1 or pipe: errno %d", errno);
  struct epoll_event ev = {.events = EPOLLIN, .data.u64 = 7}, out;
  const int bad[] = {-1, AT_FDCWD, INT_MIN};
  for (int registered = 0; registered < 2; registered++) {
    if (registered && epoll_ctl(ep, EPOLL_CTL_ADD, p[0], &ev)) FAIL("epoll_ctl ADD: errno %d", errno);
    for (int i = 0; i < 3; i++) {
      if (close(bad[i]) != -1 || errno != EBADF) FAIL("close(%d) was not EBADF (errno %d)", bad[i], errno);
      if (dup2(p[1], bad[i]) != -1 || errno != EBADF) FAIL("dup2 onto %d was not EBADF (errno %d)", bad[i], errno);
      if (dup3(p[1], bad[i], 0) != -1 || errno != EBADF) FAIL("dup3 onto %d was not EBADF (errno %d)", bad[i], errno);
    }
  }
  if (write(p[1], "x", 1) != 1) FAIL("write: errno %d", errno);
  if (epoll_wait(ep, &out, 1, 1000) != 1 || out.data.u64 != 7) FAIL("the registration did not outlive the calls");
  close(ep);
  close(empty);
  close(p[0]);
  close(p[1]);
  return "ok";
}

// The system's font list and its fonts, as an app's own text engine reads them (Flutter's, through Skia's Android
// font manager): /system/etc/fonts.xml, and the first font file it names, in /system/fonts, a TrueType or OpenType one.
static const char *check_system_fonts(void) {
  FILE *f = fopen("/system/etc/fonts.xml", "re");
  if (!f) FAIL("fopen /system/etc/fonts.xml: errno %d", errno);
  static char xml[1 << 16];
  size_t n = fread(xml, 1, sizeof xml - 1, f);
  fclose(f);
  xml[n] = 0;
  if (!strstr(xml, "<familyset")) FAIL("/system/etc/fonts.xml has no <familyset> in its first %zu bytes", n);
  const char *font = strstr(xml, "<font ");
  const char *start = font ? strchr(font, '>') : NULL, *end = start ? strchr(start, '<') : NULL;
  if (!end) FAIL("/system/etc/fonts.xml names no font");
  start++;
  while (start < end && (*start == ' ' || *start == '\n' || *start == '\t')) start++;
  while (end > start && (end[-1] == ' ' || end[-1] == '\n' || end[-1] == '\t')) end--;
  // Skia's Android font manager opens the fonts at $ANDROID_ROOT/fonts/NAME, so that is where this looks too: a device's
  // environment has ANDROID_ROOT=/system, and a process whose environment lacks it finds no font at all.
  const char *root = getenv("ANDROID_ROOT");
  if (!root || strcmp(root, "/system")) FAIL("ANDROID_ROOT is %s, not /system", root ? root : "unset");
  char path[300];
  snprintf(path, sizeof path, "%s/fonts/%.*s", root, (int)(end - start), start);
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) FAIL("open %s: errno %d", path, errno);
  unsigned char magic[4];
  ssize_t r = read(fd, magic, 4);
  close(fd);
  if (r != 4 || !(!memcmp(magic, "\0\1\0\0", 4) || !memcmp(magic, "OTTO", 4) || !memcmp(magic, "ttcf", 4) || !memcmp(magic, "true", 4)))
    FAIL("%s is not a TrueType or OpenType font", path);
  return "ok";
}

// The system's root certificates, as an app's native TLS reads them (Dart's dart:io in a Flutter app, through BoringSSL's
// hash-directory lookup): Android's folder of HASH.N PEM files, at /system/etc/security/cacerts and, from Android 14,
// /apex/com.android.conscrypt/cacerts too. The folder lists many certificates, and each file is a PEM certificate.
static const char *check_certs_in(const char *dir) {
  DIR *d = opendir(dir);
  if (!d) FAIL("opendir %s: errno %d", dir, errno);
  int count = 0;
  char first[300] = "";
  for (struct dirent *e; (e = readdir(d));) {
    size_t n = strlen(e->d_name);
    if (n < 10 || strcmp(e->d_name + n - 2, ".0") || strspn(e->d_name, "0123456789abcdef") != 8) continue;
    if (!count++) snprintf(first, sizeof first, "%s/%s", dir, e->d_name);
  }
  closedir(d);
  if (count < 50) FAIL("%s lists %d HASH.0 files, not at least 50", dir, count);
  FILE *f = fopen(first, "re");
  if (!f) FAIL("fopen %s: errno %d", first, errno);
  char line[64] = "";
  char *got = fgets(line, sizeof line, f);
  fclose(f);
  if (!got || strncmp(line, "-----BEGIN CERTIFICATE-----", 27)) FAIL("%s does not start as a PEM certificate", first);
  return "ok";
}

// A failing call's errno after the code itself assigned errno: BoringSSL clears it before its calls
// (ERR_clear_system_error), and what Dart's secure sockets did next, a nonblocking read that finds nothing, must still
// fail with EAGAIN (a read of errno that gave 0 ended the connection with "Read failed"). errno is read first, so the
// Android-side copy holds a value that the assignment then changes.
static const char *check_errno_after_clear(void) {
  int p[2], s[2];
  char c;
  if (pipe2(p, O_NONBLOCK | O_CLOEXEC)) FAIL("pipe2: errno %d", errno);
  if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK, 0, s)) FAIL("socketpair: errno %d", errno);
  for (int i = 0; i < 2; i++) {
    const char *what = i ? "recv" : "read";
    ssize_t got = i ? recv(s[0], &c, 1, 0) : read(p[0], &c, 1);
    if (got != -1 || errno != EAGAIN) FAIL("%s of nothing: %zd, errno %d, not EAGAIN", what, got, errno);
    errno = 0;
    got = i ? recv(s[0], &c, 1, 0) : read(p[0], &c, 1);
    if (got != -1 || errno != EAGAIN) FAIL("%s of nothing after errno = 0: %zd, errno %d, not EAGAIN", what, got, errno);
  }
  // The socket, poll and ioctl calls that fail for reasons of their own, each after errno = 0 as above.
  struct sockaddr_un un = {.sun_family = AF_UNIX};
  strcpy(un.sun_path, "/no-such-folder/socket");
  int ov = 0;
  socklen_t ol = sizeof ov;
  struct winsize { unsigned short row, col, x, y; } ws;
  struct pollfd pf = {.fd = p[0], .events = POLLIN};
  struct timespec bad = {0, -1};
  struct { const char *what; int expect; int r; int e; } cs[4];
  errno = 0; cs[0].what = "bind to a folder that is not there"; cs[0].expect = ENOENT; cs[0].r = bind(s[0], (struct sockaddr *)&un, sizeof un); cs[0].e = errno;
  errno = 0; cs[1].what = "getsockopt of an option no one has"; cs[1].expect = ENOPROTOOPT; cs[1].r = getsockopt(s[0], SOL_SOCKET, 9999, &ov, &ol); cs[1].e = errno;
  errno = 0; cs[2].what = "ioctl TIOCGWINSZ of a pipe"; cs[2].expect = ENOTTY; cs[2].r = ioctl(p[0], TIOCGWINSZ, &ws); cs[2].e = errno;
  errno = 0; cs[3].what = "ppoll with a negative timeout"; cs[3].expect = EINVAL; cs[3].r = ppoll(&pf, 1, &bad, NULL); cs[3].e = errno;
  for (int i = 0; i < 4; i++)
    if (cs[i].r != -1 || cs[i].e != cs[i].expect) FAIL("%s after errno = 0: %d, errno %d, not %d", cs[i].what, cs[i].r, cs[i].e, cs[i].expect);
  close(p[0]); close(p[1]); close(s[0]); close(s[1]);
  return "ok";
}

// Whether a probe for a system library apksim has nothing of finds it (a device has these).
static const char *probe_unimplemented(void) {
  static const char *libs[] = {"libvulkan.so", "libaaudio.so", "libOpenSLES.so", "libneuralnetworks.so", "/system/lib64/libvulkan.so"};
  for (size_t i = 0; i < sizeof libs / sizeof libs[0]; i++)
    if (dlopen(libs[i], RTLD_NOW)) FAIL("dlopen(%s) gave a handle", libs[i]);
  return "none";
}

// Native log lines reach `logcat` (what `flutter attach` reads the Dart VM service address from): every liblog entry
// point, from this thread and from a thread of the library's own, a message of several lines as a line each. The
// nonce (nativeLog's second argument, in place of a folder) keeps this run's lines apart from others in a device's log.
static void log_vprint_helper(int prio, const char *tag, const char *fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  __android_log_vprint(prio, tag, fmt, ap);
  va_end(ap);
}
static void *log_thread(void *nonce) {
  __android_log_buf_print(LOG_ID_MAIN, ANDROID_LOG_ERROR, "loaderfixture", "thread %s buf_print %d", (const char *)nonce, 3);
  __android_log_buf_write(LOG_ID_MAIN, ANDROID_LOG_FATAL, "loaderfixture", "thread buf_write");
  return NULL;
}
static const char *check_native_log(const char *nonce) {
  __android_log_print(ANDROID_LOG_INFO, "loaderfixture", "marker %s print %d", nonce, 1);
  __android_log_write(ANDROID_LOG_WARN, "loaderfixture", "marker write");
  log_vprint_helper(ANDROID_LOG_VERBOSE, "loaderfixture", "marker %s vprint %.1f", nonce, 2.5);
  __android_log_print(ANDROID_LOG_DEBUG, "loaderfixture", "multi %s first\nmulti second\n", nonce);
  pthread_t t;
  if (pthread_create(&t, NULL, log_thread, (void *)nonce)) FAIL("pthread_create: errno %d", errno);
  pthread_join(t, NULL);
  return "ok";
}

// Read-only data in the library's file, 128 KB of one pattern: several whole pages whatever the page size. A device's
// linker maps such a segment from the file, so pages given back with madvise(MADV_DONTNEED) read the file's bytes again;
// the Dart VM gives back its snapshot's pages that way and reads them later (a loader that copied the segment into
// anonymous memory gave it zeros there on Linux).
#define RODATA_WORDS 32768
static const uint32_t rodata_pages[RODATA_WORDS] = {[0 ... RODATA_WORDS - 1] = 0xa5c3e1f7u};
static const char *check_rodata_after_madvise(void) {
  long page = sysconf(_SC_PAGESIZE);
  uintptr_t start = ((uintptr_t)rodata_pages + (uintptr_t)page - 1) & ~((uintptr_t)page - 1);
  uintptr_t end = ((uintptr_t)(rodata_pages + RODATA_WORDS)) & ~((uintptr_t)page - 1);
  if (page <= 0 || end <= start) FAIL("no whole page in %zu bytes (page %ld)", sizeof rodata_pages, page);
  if (madvise((void *)start, end - start, MADV_DONTNEED)) FAIL("madvise: errno %d", errno);
  const volatile uint32_t *words = rodata_pages;
  for (size_t i = 0; i < RODATA_WORDS; i++) {
    if (words[i] != 0xa5c3e1f7u) FAIL("word %zu (offset %#zx) is %#x after madvise", i, i * 4, (unsigned)words[i]);
  }
  return "ok";
}

// hostfixture.c
const char *check_numbers(void);
const char *check_locale(void);
const char *check_glob(const char *dir);
const char *check_traceme(void);
const char *check_text(const char *dir);
const char *check_transfers(const char *dir);

JNIEXPORT jstring JNICALL Java_dev_apksim_composeapp_LoaderFixture_checkLibc(JNIEnv *env, jobject self, jstring jname, jstring jdir) {
  (void)self;
  const char *name = (*env)->GetStringUTFChars(env, jname, NULL), *dir = (*env)->GetStringUTFChars(env, jdir, NULL);
  const char *r = !strcmp(name, "uname")          ? check_uname()
                  : !strcmp(name, "statfs")       ? check_statfs(dir)
                  : !strcmp(name, "times")        ? check_times()
                  : !strcmp(name, "termios")      ? check_termios()
                  : !strcmp(name, "sigaltstack")  ? check_sigaltstack()
                  : !strcmp(name, "rlimits")      ? check_rlimits()
                  : !strcmp(name, "multibyte")    ? check_multibyte()
                  : !strcmp(name, "files")        ? check_files(dir)
                  : !strcmp(name, "signals")      ? check_signals()
                  : !strcmp(name, "variadics")    ? check_variadics(dir)
                  : !strcmp(name, "wideText")     ? check_wide_text()
                  : !strcmp(name, "numbers")      ? check_numbers()
                  : !strcmp(name, "locale")       ? check_locale()
                  : !strcmp(name, "glob")         ? check_glob(dir)
                  : !strcmp(name, "traceme")      ? check_traceme()
                  : !strcmp(name, "text")         ? check_text(dir)
                  : !strcmp(name, "transfers")    ? check_transfers(dir)
                  : !strcmp(name, "dlopen")       ? check_dlopen(dir)
                  : !strcmp(name, "inotify")      ? check_inotify(dir)
                  : !strcmp(name, "systemFonts")  ? check_system_fonts()
                  : !strcmp(name, "systemCerts")  ? check_certs_in("/system/etc/security/cacerts")
                  : !strcmp(name, "apexCerts")    ? check_certs_in("/apex/com.android.conscrypt/cacerts")
                  : !strcmp(name, "errnoAfterClear") ? check_errno_after_clear()
                  : !strcmp(name, "procExe")      ? check_proc_exe()
                  : !strcmp(name, "auxv")         ? check_auxv()
                  : !strcmp(name, "ifunc")        ? check_ifunc()
                  : !strcmp(name, "procFiles")    ? check_proc_files()
                  : !strcmp(name, "prctlName")    ? check_prctl_name()
                  : !strcmp(name, "epollDup")     ? check_epoll_dup()
                  : !strcmp(name, "closeInvalid") ? check_close_invalid()
                  : !strcmp(name, "nativeLog")    ? check_native_log(dir)
                  : !strcmp(name, "rodataMadvise") ? check_rodata_after_madvise()
                  : !strcmp(name, "unimplemented") ? probe_unimplemented()
                                                  : "no such check";
  (*env)->ReleaseStringUTFChars(env, jname, name);
  (*env)->ReleaseStringUTFChars(env, jdir, dir);
  return (*env)->NewStringUTF(env, r);
}
