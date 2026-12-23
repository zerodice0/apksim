// Linux's inotify for ELF code on macOS, over kqueue's EVFILT_VNODE. Dart's FileSystemEntity.watch (every Flutter
// engine imports inotify_init1, inotify_add_watch and inotify_rm_watch) and other file watchers use it. Linux's own
// image has glibc's.
//
// An instance is the read end of a socket pair, as an eventfd is (bionic_events.c): the events wait in a queue here,
// and the socket holds a byte per queued event, so poll, select, epoll (edge-triggered too) and ALooper see the fd
// readable exactly while events wait. read (through events_read) and FIONREAD (through s_ioctl) answer from the queue,
// whole events only, as Linux does. A thread per instance (apksim-inotify) waits on the instance's kqueue. The write
// end is O_NONBLOCK (a full AF_UNIX stream buffer blocks even a MSG_DONTWAIT send on macOS, which would hold the
// instance's lock) and SO_NOSIGPIPE (the app may close the read end while the watcher still sends).
//
// A watched folder is opened with O_EVTONLY and so is each regular file in it (for IN_MODIFY and IN_ATTRIB of the
// files, which a folder's knote does not report): a change to the folder's entries rescans it and compares the
// entries by name and inode, which gives IN_CREATE, IN_DELETE, and IN_MOVED_FROM/IN_MOVED_TO pairs with one cookie
// for a rename inside the folder; renames go out before what is new, so a rotated log reads as on Linux, and a new
// file already written since the last read of the folder is IN_CREATE then IN_MODIFY. macOS tags a file with an
// extended attribute of its own (com.apple.provenance) when a process makes it, or first writes one that lacks it, and
// notes that as an attribute change: not reported as IN_ATTRIB, as Linux has no such change. A watched file reports
// IN_MODIFY, IN_ATTRIB (a link count too), IN_MOVE_SELF and IN_DELETE_SELF (only once no link is left; a watched
// folder's removal always is one, as macOS leaves a deleted folder with a link count of 2). Files held open are a
// quarter of the process's descriptors at most, 4096. Not done: IN_ACCESS, IN_OPEN and IN_CLOSE_* (kqueue has no such
// notes), a rename between two folders (IN_DELETE in one, IN_CREATE in the other), IN_MODIFY of files past the
// descriptors' share, recv, readv or pread of an instance (they get the socket's bytes), and an instance dup'ed. The
// check is testapks/loader-fixture's `inotify`.
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/event.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>

void bionic_set_errno(int host);

// Linux's numbers (the NDK's <sys/inotify.h>).
#define IN_ACCESS 0x00000001
#define IN_MODIFY 0x00000002
#define IN_ATTRIB 0x00000004
#define IN_CLOSE_WRITE 0x00000008
#define IN_MOVED_FROM 0x00000040
#define IN_MOVED_TO 0x00000080
#define IN_CREATE 0x00000100
#define IN_DELETE 0x00000200
#define IN_DELETE_SELF 0x00000400
#define IN_MOVE_SELF 0x00000800
#define IN_ALL_EVENTS 0x00000fff
#define IN_Q_OVERFLOW 0x00004000
#define IN_IGNORED 0x00008000
#define IN_ONLYDIR 0x01000000
#define IN_DONT_FOLLOW 0x02000000
#define IN_EXCL_UNLINK 0x04000000
#define IN_MASK_CREATE 0x10000000
#define IN_MASK_ADD 0x20000000
#define IN_ISDIR 0x40000000
#define IN_ONESHOT 0x80000000
#define A_IN_NONBLOCK 04000
#define A_IN_CLOEXEC 02000000

typedef struct { int32_t wd; uint32_t mask, cookie, len; } AEvent;  // then len bytes of name, NUL-padded

#define MAX_QUEUED 16384  // Linux's default max_queued_events
#define INO_FDS 65536

// What a file held open for its notes was when its note was set, to tell macOS's own tag from the app's change.
typedef struct {
  mode_t mode;
  uid_t uid;
  gid_t gid;
  struct timespec ctime;
  ssize_t list;  // the size of its list of attributes once macOS tags it; 0 when no tag's note is to be looked for
  int tagged;  // it was tagged already
  struct timespec wrote;  // the modification time and size at the last write reported
  off_t size;
} Seen;
typedef struct {
  char *name;
  ino_t ino;
  int isdir, fd;  // fd: O_EVTONLY on a regular file, else -1
  Seen seen;
} Ent;
typedef struct Watch {
  int wd, fd, isdir;
  uint32_t mask;
  dev_t dev;
  ino_t ino;
  Seen seen;
  struct timespec scanned;  // when the folder's entries were last read
  Ent *ents;  // a folder's entries, by name
  int nents;
  struct Watch *next;
} Watch;
typedef struct Inotify {
  int rd, wr, kq, waiters, dead, next_wd;
  uint32_t cookie;
  unsigned char *q;  // queued events, from q + head to q + len
  size_t head, len, cap, tail;  // tail: where the last queued event starts
  int queued, overflowed;
  Watch *watches;
  pthread_mutex_t mu;
  pthread_cond_t cv;
  struct Inotify *next;
} Inotify;
static unsigned char ino_mark[INO_FDS];
static Inotify *instances;
static pthread_mutex_t ino_mu = PTHREAD_MUTEX_INITIALIZER;

// ---------------------------------------------------------------- the queue (under in->mu)

static void push_raw(Inotify *in, int wd, uint32_t mask, uint32_t cookie, const char *name) {
  size_t nl = name ? strlen(name) : 0, len = name ? (nl + 1 + sizeof(AEvent) - 1) / sizeof(AEvent) * sizeof(AEvent) : 0;
  size_t size = sizeof(AEvent) + len;
  // Linux drops an event identical to the last one still unread.
  if (in->len > in->head) {
    size_t at = in->tail;
    AEvent last;
    memcpy(&last, in->q + at, sizeof last);
    if (last.wd == wd && last.mask == mask && last.cookie == cookie && last.len == len
        && (!len || !strcmp((const char *)in->q + at + sizeof last, name)))
      return;
  }
  if (in->head == in->len) in->head = in->len = 0;
  if (in->len + size > in->cap) {
    if (in->head) {
      memmove(in->q, in->q + in->head, in->len - in->head);
      in->len -= in->head;
      in->tail -= in->head;
      in->head = 0;
    }
    size_t cap = in->cap ? in->cap : 4096;
    while (in->len + size > cap) cap *= 2;
    if (cap != in->cap) {
      unsigned char *q = realloc(in->q, cap);
      if (!q) return;
      in->q = q;
      in->cap = cap;
    }
  }
  AEvent e = {wd, mask, cookie, (uint32_t)len};
  memcpy(in->q + in->len, &e, sizeof e);
  memset(in->q + in->len + sizeof e, 0, len);
  if (nl) memcpy(in->q + in->len + sizeof e, name, nl);
  in->tail = in->len;
  in->len += size;
  in->queued++;
  ssize_t w = send(in->wr, "", 1, MSG_DONTWAIT);  // a full buffer is still readable
  (void)w;
  pthread_cond_broadcast(&in->cv);
}

static void push(Inotify *in, int wd, uint32_t mask, uint32_t cookie, const char *name) {
  if (in->overflowed) return;
  if (in->queued >= MAX_QUEUED - 1) {
    push_raw(in, -1, IN_Q_OVERFLOW, 0, NULL);
    in->overflowed = 1;
    return;
  }
  push_raw(in, wd, mask, cookie, name);
}

// ---------------------------------------------------------------- watches (under in->mu)

// Files of watched folders held open, in every instance together: at most a quarter of the process's descriptors
// (Linux's inotify holds none), so a large folder cannot leave the app's own files and sockets without one.
static _Atomic int child_fds;
static int child_fd_cap(void) {
  static int cap;
  if (!cap) {
    struct rlimit r;
    rlim_t n = getrlimit(RLIMIT_NOFILE, &r) || r.rlim_cur == RLIM_INFINITY ? 4096 : r.rlim_cur;
    cap = n / 4 > 4096 ? 4096 : n / 4 < 16 ? 16 : (int)(n / 4);
  }
  return cap;
}

static void ents_free(Ent *e, int n) {
  for (int i = 0; i < n; i++) {
    if (e[i].fd >= 0) close(e[i].fd), atomic_fetch_sub(&child_fds, 1);
    free(e[i].name);
  }
  free(e);
}

static void watch_unlink(Inotify *in, Watch *w) {
  for (Watch **p = &in->watches; *p; p = &(*p)->next)
    if (*p == w) {
      *p = w->next;
      break;
    }
  close(w->fd);  // takes its knote; the files' go with their fds in ents_free
  ents_free(w->ents, w->nents);
  free(w);
}

// The event for w, if its mask asks for it. IN_ONESHOT ends the watch after one: whether w is still there.
static int emit(Inotify *in, Watch *w, uint32_t mask, uint32_t cookie, const char *name) {
  if (!(w->mask & mask & IN_ALL_EVENTS)) return 1;
  push(in, w->wd, mask, cookie, name);
  if (!(w->mask & IN_ONESHOT)) return 1;
  push(in, w->wd, IN_IGNORED, 0, NULL);
  watch_unlink(in, w);
  return 0;
}

static int ino_cmp(const void *a, const void *b) {
  ino_t x = *(const ino_t *)a, y = *(const ino_t *)b;
  return x < y ? -1 : x > y;
}

static int ent_cmp(const void *a, const void *b) { return strcmp(((const Ent *)a)->name, ((const Ent *)b)->name); }

#define PROVENANCE "com.apple.provenance"

static Seen look(int fd) {
  Seen s = {0};
  struct stat st;
  char list[1024];
  ssize_t n = flistxattr(fd, list, sizeof list, 0);
  if (n < 0 || fstat(fd, &st)) return s;
  s.mode = st.st_mode, s.uid = st.st_uid, s.gid = st.st_gid, s.ctime = st.st_ctimespec;
  for (ssize_t i = 0; i < n && !s.tagged; i += (ssize_t)strlen(list + i) + 1) s.tagged = !strcmp(list + i, PROVENANCE);
  s.list = s.tagged ? n : n + (ssize_t)sizeof PROVENANCE;
  return s;
}

static int same_time(struct timespec a, struct timespec b) { return a.tv_sec == b.tv_sec && a.tv_nsec == b.tv_nsec; }

// Whether a NOTE_ATTRIB of fd tells only of macOS tagging it: at most once a file. macOS may note the tag after it can
// be read, so a file tagged when looked at counts too, while nothing but a write has touched it since.
static int tag_note(int fd, Seen *s) {
  if (!s->list) return 0;
  ssize_t n = flistxattr(fd, NULL, 0, 0), list = s->list;
  if (n < list) return 0;  // not tagged yet: another change
  s->list = 0;
  struct stat st;
  if (n != list || fstat(fd, &st) || st.st_mode != s->mode || st.st_uid != s->uid || st.st_gid != s->gid) return 0;
  // A write sets the change and modification times alike and leaves the access time; touch sets all three.
  return !s->tagged || same_time(st.st_ctimespec, s->ctime)
         || (same_time(st.st_ctimespec, st.st_mtimespec) && !same_time(st.st_atimespec, st.st_mtimespec));
}

// Whether fd is as it was at the last write reported (a new file's write can be reported by the folder's rescan and by
// its own note). Call before the event goes out, so a write it swallows is one the reader has yet to look at.
static int told(int fd, Seen *s) {
  struct stat st;
  if (fstat(fd, &st)) return 0;
  int same = st.st_size == s->size && same_time(st.st_mtimespec, s->wrote);
  s->wrote = st.st_mtimespec, s->size = st.st_size;
  return same;
}

// Opens a file of a watched folder for its own notes; its size, or -1 when it is not watched (not a regular file, the
// descriptors' share used up, or IN_MODIFY and IN_ATTRIB not asked for). The note is set before the size is read, so
// a write in between is not missed. A link count is not noted: Linux reports the removal of a file in
// a folder as IN_DELETE alone.
static off_t child_open(Inotify *in, Watch *w, Ent *e, struct timespec *mtime) {
  e->fd = -1;
  if (e->isdir || !(w->mask & (IN_MODIFY | IN_ATTRIB | IN_CLOSE_WRITE))) return -1;
  if (atomic_fetch_add(&child_fds, 1) >= child_fd_cap()) {
    atomic_fetch_sub(&child_fds, 1);
    return -1;
  }
  int fd = openat(w->fd, e->name, O_EVTONLY | O_NOFOLLOW | O_CLOEXEC);
  if (fd < 0) {
    atomic_fetch_sub(&child_fds, 1);
    return -1;
  }
  struct stat st;
  struct kevent k;
  e->seen = look(fd);
  EV_SET(&k, fd, EVFILT_VNODE, EV_ADD | EV_CLEAR, NOTE_WRITE | NOTE_EXTEND | NOTE_ATTRIB, 0, (void *)(intptr_t)w->wd);
  if (kevent(in->kq, &k, 1, NULL, 0, NULL) || fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_ino != e->ino) {
    close(fd);  // takes the note with it
    atomic_fetch_sub(&child_fds, 1);
    return -1;
  }
  e->fd = fd;
  if (mtime) *mtime = st.st_mtimespec;
  return st.st_size;
}

// A folder's entries now, sorted by name; -1 if it cannot be read.
static int scan(Watch *w, Ent **out) {
  int dfd = openat(w->fd, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
  if (dfd < 0) return -1;
  DIR *d = fdopendir(dfd);
  if (!d) {
    close(dfd);
    return -1;
  }
  int n = 0, cap = 16;
  Ent *e = malloc(cap * sizeof *e);
  struct dirent *de;
  while (e && (de = readdir(d))) {
    if (!strcmp(de->d_name, ".") || !strcmp(de->d_name, "..")) continue;
    if (n == cap) {
      Ent *g = realloc(e, (cap *= 2) * sizeof *e);
      if (!g) break;
      e = g;
    }
    e[n++] = (Ent){.name = strdup(de->d_name), .ino = de->d_ino, .isdir = de->d_type == DT_DIR, .fd = -1};
  }
  closedir(d);
  if (!e) return -1;
  qsort(e, n, sizeof *e, ent_cmp);
  *out = e;
  return n;
}

// The folder's entries changed: what was removed, added or renamed, as Linux reports it.
static void rescan(Inotify *in, Watch *w) {
  Ent *now;
  struct timespec before = w->scanned;
  clock_gettime(CLOCK_REALTIME, &w->scanned);
  int n = scan(w, &now);
  if (n < 0) return;
  Ent *was = w->ents;
  int m = w->nents;
  // Removed (in was only, or another inode under the name) and added (the other way round), by index.
  int *gone = malloc((m + 1) * sizeof *gone), *came = malloc((n + 1) * sizeof *came), *pair = malloc((n + 1) * sizeof *pair);
  int ng = 0, nc = 0;
  if (!gone || !came || !pair) {
    free(gone), free(came), free(pair);
    ents_free(now, n);
    return;
  }
  for (int i = 0, j = 0; i < m || j < n;) {
    int c = i == m ? 1 : j == n ? -1 : strcmp(was[i].name, now[j].name);
    if (c == 0 && was[i].ino == now[j].ino) {
      char *name = now[j].name;
      now[j] = was[i];  // the open file and what is known of it
      now[j].name = name;
      was[i].fd = -1;
      i++, j++;
    } else if (c == 0) {
      gone[ng++] = i++;
      came[nc++] = j++;
    } else if (c < 0) {
      gone[ng++] = i++;
    } else {
      came[nc++] = j++;
    }
  }
  // An inode that left one name and arrived under another was renamed.
  for (int k = 0; k < nc; k++) {
    pair[k] = -1;
    for (int g = 0; g < ng; g++) {
      if (gone[g] >= 0 && was[gone[g]].ino == now[came[k]].ino) {
        pair[k] = gone[g];
        gone[g] = -1 - gone[g];  // taken
        break;
      }
    }
  }
  int alive = 1;
  // Deletions first, so a name deleted and made again reads in that order; not a name another entry was renamed over.
  for (int g = 0; alive && g < ng; g++) {
    if (gone[g] < 0) continue;
    const Ent *e = &was[gone[g]];
    int replaced = 0;
    for (int k = 0; k < nc; k++)
      if (pair[k] >= 0 && !strcmp(now[came[k]].name, e->name)) replaced = 1;
    if (!replaced) alive = emit(in, w, IN_DELETE | (e->isdir ? IN_ISDIR : 0), 0, e->name);
  }
  // Then renames, then what is new: a log rotated (app.log renamed to app.log.1 and made again) reads as on Linux.
  for (int k = 0; alive && k < nc; k++) {
    if (pair[k] < 0) continue;
    Ent *e = &now[came[k]], *from = &was[pair[k]];
    e->fd = from->fd;
    e->seen = from->seen;
    from->fd = -1;
    uint32_t cookie = ++in->cookie ? in->cookie : ++in->cookie;
    uint32_t dir = e->isdir ? IN_ISDIR : 0;
    // Both halves of a rename go out, as Linux queues both, before IN_ONESHOT ends the watch.
    uint32_t one = w->mask & IN_ONESHOT;
    w->mask &= ~IN_ONESHOT;
    emit(in, w, IN_MOVED_FROM | dir, cookie, from->name);
    emit(in, w, IN_MOVED_TO | dir, cookie, e->name);
    w->mask |= one;
    if (one && (w->mask & (IN_MOVED_FROM | IN_MOVED_TO))) {
      push(in, w->wd, IN_IGNORED, 0, NULL);
      watch_unlink(in, w);
      alive = 0;
    }
  }
  // The inodes the folder had: a new name for one of them is a link, not a file just written.
  ino_t *had = m ? malloc(m * sizeof *had) : NULL;
  for (int i = 0; had && i < m; i++) had[i] = was[i].ino;
  if (had) qsort(had, m, sizeof *had, ino_cmp);
  for (int k = 0; alive && k < nc; k++) {
    if (pair[k] >= 0) continue;
    Ent *e = &now[came[k]];
    struct timespec mtime = {0, 0};
    off_t size = child_open(in, w, e, &mtime);
    alive = emit(in, w, IN_CREATE | (e->isdir ? IN_ISDIR : 0), 0, e->name);
    // Written before its own note could be set (made, written and closed at once): Linux reports that write too. Not
    // a link to a file the folder had, nor a file written before the last read of the folder (moved in from another).
    int linked = had && bsearch(&e->ino, had, m, sizeof *had, ino_cmp);
    int written = mtime.tv_sec > before.tv_sec || (mtime.tv_sec == before.tv_sec && mtime.tv_nsec >= before.tv_nsec);
    if (alive && size > 0 && !linked && written) {
      told(e->fd, &e->seen);  // the file's own note may tell of this write too
      alive = emit(in, w, IN_MODIFY, 0, e->name);
    }
  }
  free(had);
  free(gone), free(came), free(pair);
  if (!alive) {  // IN_ONESHOT ended the watch, and freed its old entries: the new ones hold the files moved over
    ents_free(now, n);
    return;
  }
  ents_free(was, m);
  w->ents = now;
  w->nents = n;
}

static Watch *watch_by_wd(Inotify *in, int wd) {
  for (Watch *w = in->watches; w; w = w->next)
    if (w->wd == wd) return w;
  return NULL;
}

static void on_note(Inotify *in, Watch *w, int fd, uint32_t notes) {
  // NOTE_EXTEND alone is from inside a write that grows the file, whose NOTE_WRITE follows: one write, one event.
  // (ftruncate, which has no NOTE_WRITE, comes with NOTE_ATTRIB.)
  if ((notes & (NOTE_WRITE | NOTE_EXTEND | NOTE_ATTRIB)) == NOTE_EXTEND) notes &= ~NOTE_EXTEND;
  if (fd != w->fd) {  // a file in a watched folder; its removal and renames come from the folder's rescan
    Ent *e = NULL;
    for (int i = 0; i < w->nents && !e; i++)
      if (w->ents[i].fd == fd) e = &w->ents[i];
    if (!e) return;
    if ((notes & NOTE_ATTRIB) && tag_note(fd, &e->seen)) notes &= ~NOTE_ATTRIB;
    if ((notes & (NOTE_WRITE | NOTE_EXTEND)) && !told(fd, &e->seen) && !emit(in, w, IN_MODIFY, 0, e->name)) return;
    if (notes & NOTE_ATTRIB) emit(in, w, IN_ATTRIB, 0, e->name);
    return;
  }
  if ((notes & NOTE_ATTRIB) && tag_note(fd, &w->seen)) notes &= ~NOTE_ATTRIB;
  int wd = w->wd;
  if (w->isdir && (notes & (NOTE_WRITE | NOTE_LINK))) rescan(in, w);
  if (!(w = watch_by_wd(in, wd))) return;
  int written = !w->isdir && (notes & (NOTE_WRITE | NOTE_EXTEND)) && !told(w->fd, &w->seen);
  if (written && !emit(in, w, IN_MODIFY, 0, NULL)) return;
  // macOS notes a deleted name even when the file keeps another link: Linux then reports only the link count. A
  // removed folder is always gone: macOS answers a link count of 2 for one that something still holds open.
  struct stat st;
  int gone = (notes & NOTE_REVOKE) || ((notes & NOTE_DELETE) && (w->isdir || fstat(w->fd, &st) || st.st_nlink == 0));
  uint32_t attrib = NOTE_ATTRIB | (w->isdir ? 0 : NOTE_LINK) | (gone ? 0 : NOTE_DELETE);
  if ((notes & attrib) && !emit(in, w, IN_ATTRIB | (w->isdir ? IN_ISDIR : 0), 0, NULL)) return;
  if ((notes & NOTE_RENAME) && !emit(in, w, IN_MOVE_SELF, 0, NULL)) return;
  if (gone) {
    if ((notes & NOTE_DELETE) && !emit(in, w, IN_DELETE_SELF, 0, NULL)) return;
    push(in, wd, IN_IGNORED, 0, NULL);
    watch_unlink(in, w);
  }
}

// ---------------------------------------------------------------- the instance

static void instance_free(Inotify *in) {
  while (in->watches) watch_unlink(in, in->watches);
  close(in->kq);
  close(in->wr);
  pthread_mutex_destroy(&in->mu);
  pthread_cond_destroy(&in->cv);
  free(in->q);
  free(in);
}

// The instance behind fd, locked and with its waiters count raised (put lowers it); NULL if fd is not one.
static Inotify *get(int fd) {
  if ((unsigned)fd >= INO_FDS || !ino_mark[fd]) return NULL;
  pthread_mutex_lock(&ino_mu);
  Inotify *in = instances;
  while (in && in->rd != fd) in = in->next;
  if (in) {
    pthread_mutex_lock(&in->mu);
    in->waiters++;
  }
  pthread_mutex_unlock(&ino_mu);
  return in;
}
static void put(Inotify *in) {
  int last = --in->waiters == 0 && in->dead;
  pthread_mutex_unlock(&in->mu);
  if (last) instance_free(in);
}

static void *watcher(void *arg) {
  Inotify *in = arg;
  pthread_setname_np("apksim-inotify");
  for (;;) {
    struct kevent ev[32];
    int n = kevent(in->kq, NULL, 0, ev, 32, NULL);
    pthread_mutex_lock(&in->mu);
    if (in->dead || (n < 0 && errno != EINTR)) break;
    for (int i = 0; i < n; i++) {
      if (ev[i].filter != EVFILT_VNODE) continue;
      Watch *w = watch_by_wd(in, (int)(intptr_t)ev[i].udata);
      if (w) on_note(in, w, (int)ev[i].ident, ev[i].fflags);
    }
    pthread_mutex_unlock(&in->mu);
  }
  put(in);
  return NULL;
}

static int s_inotify_init1(int flags) {
  if (flags & ~(A_IN_NONBLOCK | A_IN_CLOEXEC)) { bionic_set_errno(EINVAL); return -1; }
  int p[2];
  if (socketpair(AF_UNIX, SOCK_STREAM, 0, p)) { bionic_set_errno(errno); return -1; }
  int kq = kqueue();
  if (kq < 0 || p[0] >= INO_FDS) {
    int e = kq < 0 ? errno : EMFILE;
    if (kq >= 0) close(kq);
    close(p[0]);
    close(p[1]);
    bionic_set_errno(e);
    return -1;
  }
  fcntl(kq, F_SETFD, FD_CLOEXEC);
  fcntl(p[1], F_SETFD, FD_CLOEXEC);
  fcntl(p[1], F_SETFL, fcntl(p[1], F_GETFL) | O_NONBLOCK);
  setsockopt(p[1], SOL_SOCKET, SO_NOSIGPIPE, &(int){1}, sizeof(int));
  if (flags & A_IN_CLOEXEC) fcntl(p[0], F_SETFD, FD_CLOEXEC);
  if (flags & A_IN_NONBLOCK) fcntl(p[0], F_SETFL, fcntl(p[0], F_GETFL) | O_NONBLOCK);
  struct kevent wake;
  EV_SET(&wake, 0, EVFILT_USER, EV_ADD | EV_CLEAR, 0, 0, NULL);
  Inotify *in = calloc(1, sizeof *in);
  if (!in || kevent(kq, &wake, 1, NULL, 0, NULL)) {
    free(in);
    close(kq);
    close(p[0]);
    close(p[1]);
    bionic_set_errno(ENOMEM);
    return -1;
  }
  in->rd = p[0];
  in->wr = p[1];
  in->kq = kq;
  in->next_wd = 1;
  pthread_mutex_init(&in->mu, NULL);
  pthread_cond_init(&in->cv, NULL);
  in->waiters = 1;  // the watcher's, taken before it starts: a close before then must not free the instance under it
  pthread_t t;
  pthread_attr_t a;
  pthread_attr_init(&a);
  pthread_attr_setdetachstate(&a, PTHREAD_CREATE_DETACHED);
  int r = pthread_create(&t, &a, watcher, in);
  pthread_attr_destroy(&a);
  if (r) {
    pthread_mutex_destroy(&in->mu);
    pthread_cond_destroy(&in->cv);
    free(in);
    close(kq);
    close(p[0]);
    close(p[1]);
    bionic_set_errno(r);
    return -1;
  }
  pthread_mutex_lock(&ino_mu);
  in->next = instances;
  instances = in;
  ino_mark[in->rd] = 1;
  pthread_mutex_unlock(&ino_mu);
  return in->rd;
}
static int s_inotify_init(void) { return s_inotify_init1(0); }

static int s_inotify_add_watch(int fd, const char *path, uint32_t mask) {
  if (!path) { bionic_set_errno(EFAULT); return -1; }
  if (!(mask & IN_ALL_EVENTS) || (mask & IN_MASK_ADD && mask & IN_MASK_CREATE)) { bionic_set_errno(EINVAL); return -1; }
  struct stat st;
  if (fstat(fd, &st)) { bionic_set_errno(EBADF); return -1; }
  Inotify *in = get(fd);
  if (!in) { bionic_set_errno(EINVAL); return -1; }
  int wfd = open(path, O_EVTONLY | O_CLOEXEC | (mask & IN_DONT_FOLLOW ? O_SYMLINK : 0));
  if (wfd < 0 || fstat(wfd, &st)) {
    int e = errno;
    if (wfd >= 0) close(wfd);
    put(in);
    bionic_set_errno(e);
    return -1;
  }
  if ((mask & IN_ONLYDIR) && !S_ISDIR(st.st_mode)) {
    close(wfd);
    put(in);
    bionic_set_errno(ENOTDIR);
    return -1;
  }
  uint32_t keep = mask & (IN_ALL_EVENTS | IN_ONESHOT | IN_EXCL_UNLINK | IN_DONT_FOLLOW | IN_ONLYDIR);
  for (Watch *w = in->watches; w; w = w->next) {
    if (w->dev != st.st_dev || w->ino != st.st_ino) continue;
    close(wfd);
    if (mask & IN_MASK_CREATE) {
      put(in);
      bionic_set_errno(EEXIST);
      return -1;
    }
    uint32_t before = w->mask;
    w->mask = mask & IN_MASK_ADD ? w->mask | keep : keep;
    // Files in the folder are opened only while their events are asked for.
    if (w->isdir && !(before & (IN_MODIFY | IN_ATTRIB | IN_CLOSE_WRITE)))
      for (int i = 0; i < w->nents; i++)
        if (w->ents[i].fd < 0) child_open(in, w, &w->ents[i], NULL);
    int wd = w->wd;
    put(in);
    return wd;
  }
  Watch *w = calloc(1, sizeof *w);
  struct kevent k;
  EV_SET(&k, wfd, EVFILT_VNODE, EV_ADD | EV_CLEAR,
         NOTE_WRITE | NOTE_EXTEND | NOTE_ATTRIB | NOTE_LINK | NOTE_RENAME | NOTE_DELETE | NOTE_REVOKE, 0, NULL);
  if (!w) {
    close(wfd);
    put(in);
    bionic_set_errno(ENOMEM);
    return -1;
  }
  w->wd = in->next_wd++;
  w->fd = wfd;
  w->isdir = S_ISDIR(st.st_mode);
  w->mask = keep;
  w->dev = st.st_dev;
  w->ino = st.st_ino;
  k.udata = (void *)(intptr_t)w->wd;
  w->seen = look(wfd);
  if (w->isdir) {
    clock_gettime(CLOCK_REALTIME, &w->scanned);
    int n = scan(w, &w->ents);
    w->nents = n < 0 ? 0 : n;
    if (n < 0) w->ents = NULL;
    for (int i = 0; i < w->nents; i++) child_open(in, w, &w->ents[i], NULL);
  }
  if (kevent(in->kq, &k, 1, NULL, 0, NULL)) {
    int e = errno;
    ents_free(w->ents, w->nents);
    free(w);
    close(wfd);
    put(in);
    bionic_set_errno(e);
    return -1;
  }
  w->next = in->watches;
  in->watches = w;
  int wd = w->wd;
  put(in);
  return wd;
}

static int s_inotify_rm_watch(int fd, int wd) {
  struct stat st;
  if (fstat(fd, &st)) { bionic_set_errno(EBADF); return -1; }
  Inotify *in = get(fd);
  if (!in) { bionic_set_errno(EINVAL); return -1; }
  Watch *w = watch_by_wd(in, wd);
  if (!w) {
    put(in);
    bionic_set_errno(EINVAL);
    return -1;
  }
  watch_unlink(in, w);
  push(in, wd, IN_IGNORED, 0, NULL);
  put(in);
  return 0;
}

// ---------------------------------------------------------------- hooks of bionic_events.c and bionic.c

// read of an instance: whole events, as many as fit; -2 when fd is not an instance.
ssize_t inotify_read(int fd, void *buf, size_t n) {
  Inotify *in = get(fd);
  if (!in) return -2;
  while (in->head == in->len) {
    if (in->dead) { put(in); bionic_set_errno(EBADF); return -1; }
    if (fcntl(in->rd, F_GETFL) & O_NONBLOCK) { put(in); bionic_set_errno(EAGAIN); return -1; }
    pthread_cond_wait(&in->cv, &in->mu);
  }
  size_t got = 0;
  int events = 0;
  while (in->head < in->len) {
    AEvent e;
    memcpy(&e, in->q + in->head, sizeof e);
    size_t size = sizeof e + e.len;
    if (got + size > n) break;
    memcpy((char *)buf + got, in->q + in->head, size);
    got += size;
    in->head += size;
    events++;
  }
  if (!got) { put(in); bionic_set_errno(EINVAL); return -1; }  // the next event does not fit
  in->queued -= events;
  if (!in->queued) in->overflowed = 0;
  char drain[256];
  for (int left = events; left > 0;) {
    ssize_t r = recv(in->rd, drain, left < (int)sizeof drain ? (size_t)left : sizeof drain, MSG_DONTWAIT);
    if (r <= 0) break;
    left -= (int)r;
  }
  if (in->head == in->len) {  // bytes past the count (a send that raced a full buffer) go too
    while (recv(in->rd, drain, sizeof drain, MSG_DONTWAIT) > 0) {
    }
  } else {  // events past a full socket buffer had no byte: one keeps the fd readable while any wait
    int bytes = 0;
    if (!ioctl(in->rd, FIONREAD, &bytes) && !bytes) {
      ssize_t w = send(in->wr, "", 1, MSG_DONTWAIT);
      (void)w;
    }
  }
  put(in);
  return (ssize_t)got;
}

// FIONREAD of an instance: the bytes of its queued events; -1 when fd is not an instance.
int inotify_available(int fd) {
  Inotify *in = get(fd);
  if (!in) return -1;
  int n = (int)(in->len - in->head);
  put(in);
  return n;
}

void inotify_closing(int fd) {
  if ((unsigned)fd >= INO_FDS || !ino_mark[fd]) return;
  pthread_mutex_lock(&ino_mu);
  Inotify **p = &instances, *in = NULL;
  while (*p && (*p)->rd != fd) p = &(*p)->next;
  if (*p) {
    in = *p;
    *p = in->next;
    ino_mark[fd] = 0;
    pthread_mutex_lock(&in->mu);
    in->waiters++;
  }
  pthread_mutex_unlock(&ino_mu);
  if (!in) return;
  in->dead = 1;
  struct kevent wake;
  EV_SET(&wake, 0, EVFILT_USER, 0, NOTE_TRIGGER, 0, NULL);
  kevent(in->kq, &wake, 1, NULL, 0, NULL);
  pthread_cond_broadcast(&in->cv);
  put(in);
}

typedef struct { const char *name; void *fn; } Entry;
#define E(a, b) {a, (void *)b}
static const Entry table[] = {
    E("inotify_init", s_inotify_init), E("inotify_init1", s_inotify_init1),
    E("inotify_add_watch", s_inotify_add_watch), E("inotify_rm_watch", s_inotify_rm_watch),
};

void *inotify_lookup(const char *name) {
  for (size_t i = 0; i < sizeof table / sizeof table[0]; i++)
    if (!strcmp(table[i].name, name)) return table[i].fn;
  return NULL;
}
