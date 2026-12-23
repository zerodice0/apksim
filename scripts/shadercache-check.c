// Calls native/shadercache.c as ANGLE does (scripts/shadercache-check.sh builds it, with the libraries it is given).
//   shadercache-check LIBRARY MOVED REBUILT PLAIN PLAIN_MOVED PLAIN_CHANGED
// MOVED is LIBRARY's bytes at another path with another mtime, REBUILT another build; the PLAIN ones are not Mach-O files.
#include <dirent.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "shadercache.h"

static int failures;

static void check(int ok, const char *what) {
  if (!ok) {
    fprintf(stderr, "shadercache-check: FAILED: %s\n", what);
    failures++;
  }
}

static const unsigned char key[20] = {0xab, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 0xcd};
static unsigned char value[5000];

// Whether the value stored under `key` is served whole.
static int hit(void) {
  unsigned char got[sizeof value];
  return apksim_shader_cache_get(key, sizeof key, NULL, 0) == (long)sizeof value &&
         apksim_shader_cache_get(key, sizeof key, got, sizeof got) == (long)sizeof value && !memcmp(got, value, sizeof value);
}

static void store(void) { apksim_shader_cache_set(key, sizeof key, value, sizeof value); }

// What apksim_shader_cache_watch is told.
static int watched;
static char watched_file[1200];
static void watch(const char *path) {
  watched++;
  snprintf(watched_file, sizeof watched_file, "%s", path);
}

// The one folder the cache has made so far, and the one entry's path in it.
static void paths(char *folder, size_t folder_size, char *entry, size_t entry_size) {
  const char *base = getenv("APKSIM_SHADER_CACHE_DIR");
  DIR *d = opendir(base);
  folder[0] = entry[0] = 0;
  if (!d) return;
  for (struct dirent *e; (e = readdir(d));) {
    if (e->d_name[0] != '.') snprintf(folder, folder_size, "%s/%s", base, e->d_name);
  }
  closedir(d);
  char hex[sizeof key * 2 + 1];
  for (size_t i = 0; i < sizeof key; i++) snprintf(hex + i * 2, 3, "%02x", key[i]);
  snprintf(entry, entry_size, "%s/%s", folder, hex);
}

// Damages the stored entry, then: a miss, the file gone, and a new store served again.
static void damaged(const char *entry, const char *what, long truncate_to, long flip_at) {
  store();
  if (truncate_to >= 0) {
    check(!truncate(entry, truncate_to), what);
  } else {
    FILE *f = fopen(entry, "r+");
    if (!f) {
      check(0, what);
      return;
    }
    fseek(f, flip_at, flip_at < 0 ? SEEK_END : SEEK_SET);
    int c = fgetc(f);
    fseek(f, -1, SEEK_CUR);
    fputc(c ^ 0xff, f);
    fclose(f);
  }
  unsigned char got[sizeof value];
  check(apksim_shader_cache_get(key, sizeof key, got, sizeof got) == 0, what);
  check(access(entry, F_OK) != 0, what);
  store();
  check(hit(), what);
}

int main(int argc, char **argv) {
  if (argc != 7 || !getenv("APKSIM_SHADER_CACHE_DIR")) return 2;
  const char *library = argv[1], *moved = argv[2], *rebuilt = argv[3], *plain = argv[4], *plain_moved = argv[5], *plain_changed = argv[6];
  for (size_t i = 0; i < sizeof value; i++) value[i] = (unsigned char)(i * 7 + 3);

  check(apksim_shader_cache_open(library) == 1, "the cache opens for a library");
  char folder[1024], entry[1200];
  check(apksim_shader_cache_get(key, sizeof key, NULL, 0) == 0, "nothing stored is a miss");
  store();
  check(hit(), "a stored value is served");
  paths(folder, sizeof folder, entry, sizeof entry);
  check(access(entry, F_OK) == 0, "the entry is a file named after its key");

  unsigned char small[16];
  memset(small, 0x5a, sizeof small);
  check(apksim_shader_cache_get(key, sizeof key, small, sizeof small) == (long)sizeof value, "a small buffer is told the size");
  int untouched = 1;
  for (size_t i = 0; i < sizeof small; i++) untouched &= small[i] == 0x5a;
  check(untouched, "a small buffer is left alone");

  unsigned char other[20];
  memcpy(other, key, sizeof other);
  other[19] ^= 1;
  check(apksim_shader_cache_get(other, sizeof other, NULL, 0) == 0, "another key is a miss");
  check(hit(), "another key's miss leaves the entry");

  apksim_shader_cache_watch(watch);
  store();
  check(watched == 1 && !strcmp(watched_file, entry), "the watcher is told a stored entry's file");
  watched_file[0] = 0;
  check(hit() && watched > 1 && !strcmp(watched_file, entry), "and a served one's");
  watched = 0;
  check(apksim_shader_cache_get(other, sizeof other, NULL, 0) == 0 && !watched, "a miss tells it nothing");
  apksim_shader_cache_watch(NULL);

  damaged(entry, "a short file is removed", 100, 0);
  damaged(entry, "an empty file is removed", 0, 0);
  damaged(entry, "a changed value byte is removed", -1, -10);
  damaged(entry, "a changed header is removed", -1, 0);

  check(apksim_shader_cache_open(moved) == 1 && hit(), "the same library elsewhere, installed at another time, hits");
  check(apksim_shader_cache_open(rebuilt) == 1 && apksim_shader_cache_get(key, sizeof key, NULL, 0) == 0, "another build of the library misses");
  check(apksim_shader_cache_open(plain) == 1, "a file that is not Mach-O opens a folder");
  store();
  check(apksim_shader_cache_open(plain_moved) == 1 && hit(), "its bytes elsewhere hit");
  check(apksim_shader_cache_open(plain_changed) == 1 && apksim_shader_cache_get(key, sizeof key, NULL, 0) == 0, "other bytes miss");
  check(apksim_shader_cache_open("/nonexistent") == 0, "no library, no cache");

  // A folder that exists and cannot be opened, as a sandbox leaves it: no cache, so no callbacks.
  apksim_shader_cache_open(library);
  const char *base = getenv("APKSIM_SHADER_CACHE_DIR");
  DIR *d = opendir(base);
  char sub[1200];
  for (struct dirent *e; d && (e = readdir(d));) {
    if (e->d_name[0] == '.') continue;
    snprintf(sub, sizeof sub, "%s/%s", base, e->d_name);
    chmod(sub, 0);
  }
  if (d) closedir(d);
  check(apksim_shader_cache_open(library) == 0, "a folder that cannot be opened is no cache");
  check(apksim_shader_cache_get(key, sizeof key, NULL, 0) == 0, "no cache, no hit");

  unsetenv("APKSIM_SHADER_CACHE_DIR");
  check(apksim_shader_cache_open(library) == 0, "no folder named, no cache");

  if (failures) return 1;
  printf("shadercache-check: ok\n");
  return 0;
}
