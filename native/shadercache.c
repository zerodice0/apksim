// The disk side of EGL_ANDROID_blob_cache (Mac only: Mesa keeps a shader cache of its own). Android's EGL sets these two
// callbacks for every app, so that a program it linked before is loaded rather than compiled; here they hold ANGLE's program
// binaries. That matters more than on a device: ANGLE's Metal translator writes a program's structs in another order in every
// process, so Metal's own shader cache never hits for a shader translated again, and a binary carries the Metal source it was
// first translated to. An app of a hundred shader programs (Flutter's Impeller) spent seconds in glLinkProgram each launch.
//
// $APKSIM_SHADER_CACHE_DIR (the launcher sets it, in the state folder's cache/) holds one folder per library, macOS build and
// Mac model, and there one file per program: a header with the sizes and a checksum, the key, the value. Every app of this
// apksim shares them: apps built with one engine have the same programs. Deleting the folder is always safe.
//
// The callbacks run inside ANGLE, under egl_angle.c's lock: one thread at a time in a process, and they make no GL calls.
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <mach-o/loader.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/sysctl.h>
#include <sys/time.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

#include "shadercache.h"

enum {
  FORMAT = 1,               // of an entry file
  KEY_MAX = 64,             // ANGLE's keys are 20 bytes
  VALUE_MAX = 4 << 20,
  ENTRIES_MAX = 4096,       // a folder with more is emptied: nothing tracks what was used last
  UNUSED_DAYS = 30,         // another library's or macOS build's folder, unopened this long, is removed
};

typedef struct {
  char magic[4];
  uint32_t format, key_size, value_size;
  uint64_t checksum;  // of the key and the value
} Header;

static const char magic[4] = {'A', 'P', 'K', 'S'};

static char folder[1000];  // empty: no cache
static void (*used)(const char *path);  // apksim_shader_cache_watch

void apksim_shader_cache_watch(void (*watcher)(const char *path)) { used = watcher; }

static uint64_t fnv(uint64_t h, const void *p, size_t n) {
  const unsigned char *b = p;
  for (size_t i = 0; i < n; i++) h = (h ^ b[i]) * 0x100000001b3ull;
  return h;
}
#define FNV_START 0xcbf29ce484222325ull

// Removes the files of a cache folder; returns 1 when the folder is then empty.
static int empty_folder(const char *path) {
  DIR *d = opendir(path);
  if (!d) return 0;
  int all = 1;
  for (struct dirent *e; (e = readdir(d));) {
    if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
    if (unlinkat(dirfd(d), e->d_name, 0)) all = 0;
  }
  closedir(d);
  return all;
}

// The folders of libraries and macOS builds no launch opened for UNUSED_DAYS (a launch touches its own). Only names this
// file makes (16 hex digits) are touched.
static void drop_unused(const char *base, const char *own) {
  DIR *d = opendir(base);
  if (!d) return;
  time_t old = time(NULL) - (time_t)UNUSED_DAYS * 24 * 3600;
  for (struct dirent *e; (e = readdir(d));) {
    if (strlen(e->d_name) != 16 || strspn(e->d_name, "0123456789abcdef") != 16 || !strcmp(e->d_name, own)) continue;
    char path[1100];
    struct stat st;
    snprintf(path, sizeof path, "%s/%s", base, e->d_name);
    if (!lstat(path, &st) && S_ISDIR(st.st_mode) && st.st_mtime < old && empty_folder(path)) rmdir(path);
  }
  closedir(d);
}

// The linker's LC_UUID of a thin 64-bit Mach-O file, NULL when it has none.
static const uint8_t *macho_uuid(const unsigned char *p, size_t n) {
  const struct mach_header_64 *header = (const void *)p;
  if (n < sizeof *header || header->magic != MH_MAGIC_64 || header->sizeofcmds > n - sizeof *header) return NULL;
  size_t at = sizeof *header, end = at + header->sizeofcmds;
  for (uint32_t i = 0; i < header->ncmds && end - at >= sizeof(struct load_command); i++) {
    const struct load_command *c = (const void *)(p + at);
    if (c->cmdsize < sizeof *c || c->cmdsize > end - at) return NULL;
    if (c->cmd == LC_UUID && c->cmdsize >= sizeof(struct uuid_command)) return ((const struct uuid_command *)c)->uuid;
    at += c->cmdsize;
  }
  return NULL;
}

// Which build of the library this is, the same wherever and whenever it was installed (a new machine's copy finds a cache
// brought from another): its LC_UUID, or, without one (a universal file too), a hash of all its bytes.
static int add_library(uint64_t *h, const char *library) {
  int fd = open(library, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return 0;
  struct stat st;
  void *map = MAP_FAILED;
  if (!fstat(fd, &st) && st.st_size > 0) map = mmap(NULL, (size_t)st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
  close(fd);
  if (map == MAP_FAILED) return 0;
  const uint8_t *uuid = macho_uuid(map, (size_t)st.st_size);
  *h = uuid ? fnv(*h, uuid, 16) : fnv(*h, map, (size_t)st.st_size);
  munmap(map, (size_t)st.st_size);
  return 1;
}

// A binary is only good for the library that made it, and ANGLE's own check covers its commit alone: the folder's name
// covers the library's build, the macOS build (its Metal compiler and driver) and the Mac model (its GPU).
int apksim_shader_cache_open(const char *library) {
  folder[0] = 0;
  const char *base = getenv("APKSIM_SHADER_CACHE_DIR");
  uint64_t h = FNV_START;
  if (!base || !*base || !add_library(&h, library)) return 0;
  const char *facts[] = {"kern.osversion", "hw.model"};
  for (int i = 0; i < 2; i++) {
    char value[128] = "";
    size_t n = sizeof value;
    sysctlbyname(facts[i], value, &n, NULL, 0);
    h = fnv(h, value, strnlen(value, sizeof value));
  }
  char name[17];
  snprintf(name, sizeof name, "%016llx", (unsigned long long)h);
  char path[sizeof folder];
  if (snprintf(path, sizeof path, "%s/%s", base, name) >= (int)sizeof path) return 0;
  if (mkdir(base, 0700) && errno == ENOENT) {
    char parent[sizeof folder];
    snprintf(parent, sizeof parent, "%s", base);
    char *slash = strrchr(parent, '/');
    if (slash) {
      *slash = 0;
      mkdir(parent, 0700);
      mkdir(base, 0700);
    }
  }
  int made = !mkdir(path, 0700);
  if (!made && errno != EEXIST) return 0;
  // A sandbox that refuses the folder (a beamed instance's) still answers EEXIST above: with callbacks that always fail,
  // ANGLE would give up its in-memory cache too.
  int readable = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
  if (readable < 0) return 0;
  close(readable);
  utimes(path, NULL);
  if (made) drop_unused(base, name);
  memcpy(folder, path, strlen(path) + 1);
  return 1;
}

static int entry_path(char *out, size_t size, const void *key, long key_size) {
  if (!folder[0] || key_size <= 0 || key_size > KEY_MAX) return 0;
  char hex[KEY_MAX * 2 + 1];
  for (long i = 0; i < key_size; i++) snprintf(hex + i * 2, 3, "%02x", ((const unsigned char *)key)[i]);
  return snprintf(out, size, "%s/%s", folder, hex) < (int)size;
}

// The first program a process adds: a folder grown past ENTRIES_MAX (apps and engine versions come and go) starts over.
static void bound_folder(void) {
  static int counted;
  if (counted) return;
  counted = 1;
  DIR *d = opendir(folder);
  if (!d) return;
  int n = 0;
  while (readdir(d)) n++;
  closedir(d);
  if (n > ENTRIES_MAX) empty_folder(folder);
}

void apksim_shader_cache_set(const void *key, long key_size, const void *value, long value_size) {
  char path[1200], temp[1250];
  if (value_size <= 0 || value_size > VALUE_MAX || !entry_path(path, sizeof path, key, key_size)) return;
  bound_folder();
  snprintf(temp, sizeof temp, "%s.%d", path, (int)getpid());
  Header h = {.format = FORMAT, .key_size = (uint32_t)key_size, .value_size = (uint32_t)value_size,
              .checksum = fnv(fnv(FNV_START, key, (size_t)key_size), value, (size_t)value_size)};
  memcpy(h.magic, magic, sizeof magic);
  int fd = open(temp, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0600);
  if (fd < 0) return;
  struct iovec parts[] = {{&h, sizeof h}, {(void *)key, (size_t)key_size}, {(void *)value, (size_t)value_size}};
  ssize_t wrote = writev(fd, parts, 3);
  int failed = close(fd) || wrote != (ssize_t)(sizeof h + (size_t)key_size + (size_t)value_size);
  // Renamed into place: another process reads the old entry or the whole new one.
  if (failed || rename(temp, path)) unlink(temp);
  else if (used) used(path);
}

// EGL's contract: the value's size, its bytes copied only when the caller's buffer holds them; 0 for none. An entry that is
// cut short or altered is removed, and the program is compiled and stored again.
long apksim_shader_cache_get(const void *key, long key_size, void *value, long value_size) {
  char path[1200];
  if (!entry_path(path, sizeof path, key, key_size)) return 0;
  int fd = open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
  if (fd < 0) return 0;
  Header h;
  char stored_key[KEY_MAX];
  struct stat st;
  long size = 0;
  int bad = 1;
  if (!fstat(fd, &st) && read(fd, &h, sizeof h) == sizeof h && !memcmp(h.magic, magic, sizeof magic) && h.format == FORMAT &&
      h.key_size == (uint32_t)key_size && h.value_size > 0 && h.value_size <= VALUE_MAX &&
      st.st_size == (off_t)(sizeof h + h.key_size + h.value_size) && read(fd, stored_key, h.key_size) == (ssize_t)h.key_size &&
      !memcmp(stored_key, key, h.key_size)) {
    size = h.value_size;
    bad = 0;
    if (value && value_size >= size) {
      bad = read(fd, value, (size_t)size) != size || fnv(fnv(FNV_START, key, (size_t)key_size), value, (size_t)size) != h.checksum;
    }
  }
  close(fd);
  if (bad) {
    unlink(path);
    return 0;
  }
  if (used) used(path);
  return size;
}
