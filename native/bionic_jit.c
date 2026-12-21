// Read-write-execute memory for ELF code on macOS, as a JIT maps it on Linux (Dart's VM in a Flutter debug build maps
// its code pages with PROT_READ | PROT_WRITE | PROT_EXEC and writes and runs them at once). macOS never makes a page
// writable and executable at once (MAP_JIT pages are, per thread, but switching a thread that also runs HotSpot's
// code behind HotSpot's back breaks HotSpot's own switching). So such a page takes turns, for the whole process: it is
// mapped read-write, and an instruction fetch from it makes it read-execute; a write to it while it is read-execute
// makes it read-write again. Each turn is one fault, which a SIGSEGV/SIGBUS handler in front of HotSpot's takes (the
// exception syndrome register says fetch or write); every other fault goes on to HotSpot's. mmap and mprotect with
// both PROT_WRITE and PROT_EXEC put pages under this, munmap, mprotect without both and a MAP_FIXED mapping over them
// take them out. A write to a page the app made read-execute (or a fetch from a read-write one) still faults as on
// Linux. Pages are the host's 16 KB ones (the page size sysconf and getauxval report).
//
// Other threads run while a page changes hands, so the turns and the app's own mprotect and munmap calls are ordered
// against each other: a change of the table and the host call that goes with it happen under one lock, and so does
// the handler's decision to turn a page (it re-reads the table under the lock). A page is entered in the table before
// it is made read-write, so a thread that runs on it in between faults into the handler with the page already there.
// A fault on a page that is not (or no longer) in the table is let through to the instruction or store again, without
// reaching HotSpot's handler, when the table changed since the handler started, or once when the page's protection
// already allows it: another thread has turned, released or reprotected the page since it faulted. The same fault
// again with nothing changed is HotSpot's (a write past the end of a file cut shorter, SIGBUS).
//
// Also here: `mrs Xt, CTR_EL0`, which macOS refuses at EL0 (SIGILL). compiler-rt's __clear_cache reads it to find
// the cache line sizes, and every library has its own copy, hidden (elfloader.c redirects only an exported one): a
// SIGILL at such an instruction in ELF code sets Xt to a cache type an Apple CPU's lines satisfy, and goes on.
//
// The checks are testapks/loader-fixture's `jitRwx`.
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <mach/mach.h>
#include <mach/mach_vm.h>
#include <mach/thread_status.h>
#include <sys/ucontext.h>
#include <unistd.h>

#include "elfloader.h"

void bionic_set_errno(int host);

#define PAGE 16384u
#define CAP (1u << 17)  // pages of 16 KB: 2 GB of such memory at most
#define TOMB UINT64_MAX

// Open addressing by page number (+1, so 0 is empty). want: the app's PROT_* for the page. The fault handler looks a
// page up without a lock, only to learn whether it has to take the lock; every change, and the handler's decision to
// turn a page, hold `lock`.
static _Atomic uint64_t *keys;
static _Atomic uint8_t *want;
static atomic_flag lock = ATOMIC_FLAG_INIT;
static _Atomic int marked;  // pages in the table, so the common mprotect and munmap skip it
static _Atomic uint32_t gen;  // counts the changes of the table
static int tombs;  // TOMB keys in the table (under `lock`)
// Set in `want` of a page entered by a call that has not finished (it may still have to take its pages back).
#define PENDING 0x80u
static struct sigaction prev[3];  // SIGSEGV, SIGBUS, SIGILL: HotSpot's (or whoever was in front of it)
// Per thread: the page and table generation of the last fault let go again because the page's protection allowed the
// access (0: none). Darwin's pthread_getspecific and pthread_setspecific only read and write the thread's own slots.
static pthread_key_t retried;

static uint64_t slot_of(uint64_t key) { return (key * 0x9E3779B97F4A7C15ull) >> (64 - 17); }

static int find(uint64_t page) {
  if (!keys) return -1;
  uint64_t key = page + 1;
  for (uint64_t i = slot_of(key), n = 0; n < CAP; i = (i + 1) & (CAP - 1), n++) {
    uint64_t k = atomic_load_explicit(&keys[i], memory_order_acquire);
    if (k == key) return (int)i;
    if (!k) return -1;
  }
  return -1;
}

// The holder is never a thread that faults: under the lock there are only calls into the host and reads and writes of
// the table, so the handler, which takes the lock too, cannot wait for the thread it interrupted.
static void spin(void) {
  for (unsigned n = 0; atomic_flag_test_and_set_explicit(&lock, memory_order_acquire); n++) {
    if (n > 64) sched_yield();
  }
}
static void unspin(void) { atomic_flag_clear_explicit(&lock, memory_order_release); }

// Under the lock: enter the pages of [lo, hi) with `prot`, new ones as PENDING when asked. Returns how many pages were
// new, or -1, entering nothing, when the table has no room for them (it has room for a page exactly while fewer than
// CAP are in it).
static int mark_locked(uintptr_t lo, uintptr_t hi, int prot, unsigned pending) {
  uint64_t first = lo / PAGE, end = (hi + PAGE - 1) / PAGE, missing = 0;
  for (uint64_t p = first; p < end; p++) missing += find(p) < 0;
  if ((uint64_t)atomic_load(&marked) + missing > CAP) return -1;
  for (uint64_t p = first; p < end; p++) {
    int i = find(p);
    if (i >= 0) {
      atomic_store(&want[i], (uint8_t)prot);
      continue;
    }
    uint64_t key = p + 1, j = slot_of(key), k;
    while ((k = atomic_load(&keys[j])) && k != TOMB) j = (j + 1) & (CAP - 1);
    if (k == TOMB) tombs--;
    atomic_store(&want[j], (uint8_t)(prot | pending));
    atomic_store_explicit(&keys[j], key, memory_order_release);
    atomic_fetch_add(&marked, 1);
  }
  atomic_fetch_add(&gen, 1);
  return (int)missing;
}

// Under the lock: take the pages of [lo, hi) out of the table.
static void forget_locked(uintptr_t lo, uintptr_t hi) {
  int any = 0;
  for (uint64_t p = lo / PAGE; p < (hi + PAGE - 1) / PAGE; p++) {
    int i = find(p);
    if (i < 0) continue;
    atomic_store_explicit(&keys[i], TOMB, memory_order_release);
    atomic_fetch_sub(&marked, 1);
    tombs++;
    any = 1;
  }
  if (any) atomic_fetch_add(&gen, 1);
  // Nothing is in the table any more: make every key empty again, so that a lookup does not walk past the TOMBs
  // forever. A lookup already under way (the handler looks without the lock) at worst finds no page, which is the
  // answer for every page now; and one that starts later sees `marked` at 0 and does not look at all.
  if (tombs && !atomic_load(&marked)) {
    for (uint64_t i = 0; i < CAP; i++) atomic_store_explicit(&keys[i], 0, memory_order_relaxed);
    tombs = 0;
  }
}

// Under the lock: the pages of [lo, hi) that are PENDING are settled (`keep`), or are taken out of the table again.
static void settle_locked(uintptr_t lo, uintptr_t hi, int keep) {
  for (uint64_t p = lo / PAGE; p < (hi + PAGE - 1) / PAGE; p++) {
    int i = find(p);
    uint8_t w = i < 0 ? 0 : atomic_load(&want[i]);
    if (!(w & PENDING)) continue;
    if (keep) atomic_store(&want[i], (uint8_t)(w & ~PENDING));
    else forget_locked(p * PAGE, (p + 1) * PAGE);
  }
}

// Whether the page holding `addr` allows the access that faulted (fetch or write) by now.
static int allowed_now(uintptr_t addr, int fetch) {
  mach_vm_address_t start = addr & ~(uintptr_t)(PAGE - 1);
  mach_vm_address_t at = start;
  mach_vm_size_t size = 0;
  vm_region_basic_info_data_64_t info;
  mach_msg_type_number_t count = VM_REGION_BASIC_INFO_COUNT_64;
  mach_port_t object;
  if (mach_vm_region(mach_task_self(), &at, &size, VM_REGION_BASIC_INFO_64, (vm_region_info_t)&info, &count, &object)
      != KERN_SUCCESS || at > start)
    return 0;
  return (info.protection & (fetch ? VM_PROT_EXECUTE : VM_PROT_WRITE)) != 0;
}

// What an Apple CPU's caches satisfy: 64-byte instruction and data lines (theirs are 128: cleaning by 64 covers them),
// and IDC and DIC clear, so code cleans and invalidates as it must on any arm64.
#define CTR_EL0_VALUE 0x8444c004ull

static void chain(int which, int sig, siginfo_t *info, void *context) {
  struct sigaction *old = &prev[which];
  if (old->sa_flags & SA_SIGINFO) old->sa_sigaction(sig, info, context);
  else if (old->sa_handler == SIG_DFL) signal(sig, SIG_DFL);  // faults again, and ends the process
  else if (old->sa_handler != SIG_IGN) old->sa_handler(sig);
}

static void on_fault(int sig, siginfo_t *info, void *context) {
  int saved = errno;
  ucontext_t *uc = context;
  if (sig == SIGILL) {
    uintptr_t pc = (uintptr_t)arm_thread_state64_get_pc(uc->uc_mcontext->__ss);
    if (pc >= elf_arena_lo && pc < elf_arena_hi && !(pc & 3)) {
      uint32_t insn = *(const uint32_t *)pc;
      if ((insn & ~31u) == 0xd53b0020u) {  // mrs Xt, CTR_EL0
        unsigned t = insn & 31;
        if (t < 29) uc->uc_mcontext->__ss.__x[t] = CTR_EL0_VALUE;
        else if (t == 29) arm_thread_state64_set_fp(uc->uc_mcontext->__ss, CTR_EL0_VALUE);
        else if (t == 30) arm_thread_state64_set_lr_fptr(uc->uc_mcontext->__ss, (void *)CTR_EL0_VALUE);
        arm_thread_state64_set_pc_fptr(uc->uc_mcontext->__ss, (void *)(pc + 4));
        errno = saved;
        return;
      }
    }
    chain(2, sig, info, context);
    errno = saved;
    return;
  }
  uint32_t esr = uc->uc_mcontext->__es.__esr, ec = esr >> 26;
  uintptr_t far = (uintptr_t)uc->uc_mcontext->__es.__far;
  // Translation and permission faults only (fault status 0b0001xx and 0b0011xx: macOS reports a write to a
  // read-execute page as the former, a fetch from a read-write one as the latter). An alignment fault and the like
  // are not a turn's to settle, and turning the page would only fault again; an unmapped page makes mprotect fail.
  int permission = (esr & 0x3c) == 0x04 || (esr & 0x3c) == 0x0c;
  int fetch = permission && ec == 0x20, store = permission && ec == 0x24 && (esr & (1u << 6));
  if (fetch || store) {
    uint32_t seen = atomic_load(&gen);
    if (atomic_load_explicit(&marked, memory_order_relaxed) && find(far / PAGE) >= 0) {
      // The page is in the table: turn it, but only if it still is once no other call is changing pages.
      int tried = 0, failed = 0;
      spin();
      int i = find(far / PAGE);
      if (i >= 0) {
        uint8_t w = atomic_load(&want[i]);
        if ((w & PROT_WRITE) && (w & PROT_EXEC)) {
          // Another thread may have turned the page already; mprotect to the same protection is harmless.
          tried = 1;
          failed = mprotect((void *)(far & ~(uintptr_t)(PAGE - 1)), PAGE,
                            fetch ? PROT_READ | PROT_EXEC : PROT_READ | PROT_WRITE) != 0;
        }
      }
      unspin();
      if (tried) {
        // When the host refuses, the fault is not this handler's to settle: HotSpot's gets it.
        if (failed) chain(sig == SIGBUS, sig, info, context);
        errno = saved;
        return;
      }
    }
    // Not in the table. Another thread may have changed the page between the fault and now: when the table changed
    // (it turned the page), the access goes again. When the page's protection allows the access (the app's mprotect
    // made it accessible), it goes again once: a fault the protection does not explain (a write past the end of a
    // file cut shorter, SIGBUS) comes back at the same page with the table unchanged, and is the app's or HotSpot's,
    // as is any fault nothing allows. The protection is read before the counter: a change made in between (the page
    // turned back and the table changed) then shows in the counter.
    int allowed = allowed_now(far, fetch);
    if (atomic_load(&gen) != seen) {
      pthread_setspecific(retried, NULL);
      errno = saved;
      return;
    }
    if (allowed) {
      uintptr_t mine = (uintptr_t)(far / PAGE) << 28 | (seen & 0xfffffffu);
      if ((uintptr_t)pthread_getspecific(retried) != mine) {
        pthread_setspecific(retried, (void *)mine);
        errno = saved;
        return;
      }
      pthread_setspecific(retried, NULL);
    }
  }
  chain(sig == SIGBUS, sig, info, context);
  errno = saved;
}

static void install(void) {
  keys = mmap(NULL, CAP * sizeof *keys, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
  want = mmap(NULL, CAP * sizeof *want, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
  if (keys == MAP_FAILED || want == MAP_FAILED || pthread_key_create(&retried, NULL)) {
    keys = NULL;
    return;
  }
  static const int sigs[] = {SIGSEGV, SIGBUS, SIGILL};
  for (int i = 0; i < 3; i++) {
    if (sigaction(sigs[i], NULL, &prev[i])) continue;
    struct sigaction sa = prev[i];
    sa.sa_sigaction = on_fault;
    sa.sa_flags = (sa.sa_flags & ~SA_RESETHAND) | SA_SIGINFO | SA_ONSTACK;
    sigaction(sigs[i], &sa, NULL);
  }
}

static int ready(void) {
  static pthread_once_t once = PTHREAD_ONCE_INIT;
  pthread_once(&once, install);
  return keys != NULL;
}

// mmap's: [p, p + len) was just mapped read-write for a request with PROT_WRITE | PROT_EXEC. -1 when it cannot be
// (nothing of it is then in the table).
int jit_mapped(void *p, size_t len, int prot) {
  if (!ready()) return -1;
  spin();
  int r = mark_locked((uintptr_t)p, (uintptr_t)p + len, prot, 0);
  unspin();
  return r < 0 ? -1 : 0;
}

// mmap's with MAP_FIXED (and without PROT_WRITE | PROT_EXEC): whatever of [addr, addr + len) was in the table is not
// any more, in one step with the host call for the handler, as for munmap.
void *jit_map_fixed(void *addr, size_t len, int prot, int flags, int fd, off_t off) {
  if (!atomic_load(&marked)) return mmap(addr, len, prot, flags, fd, off);
  spin();
  void *p = mmap(addr, len, prot, flags, fd, off);
  int e = errno;
  if (p != MAP_FAILED) forget_locked((uintptr_t)p, (uintptr_t)p + len);
  unspin();
  errno = e;
  return p;
}

// mprotect of ELF code (Linux's PROT_* are the host's). When it fails, the table is as it was.
int jit_mprotect(void *p, size_t len, int prot) {
  uintptr_t lo = (uintptr_t)p, hi = lo + len;
  if (lo & (PAGE - 1)) {  // the host refuses it too; the table must not change first
    bionic_set_errno(EINVAL);
    return -1;
  }
  if ((prot & PROT_WRITE) && (prot & PROT_EXEC)) {
    if (!ready()) {
      bionic_set_errno(ENOMEM);
      return -1;
    }
    // Entered first: a thread running on the pages while they turn read-write faults into the handler, which has to
    // find them there.
    spin();
    int added = mark_locked(lo, hi, prot, PENDING);
    int e = added < 0 ? ENOMEM : 0;
    if (!e && mprotect(p, len, prot & ~PROT_EXEC)) {
      e = errno;
      if (added) settle_locked(lo, hi, 0);
    } else if (!e && added) {
      settle_locked(lo, hi, 1);
    }
    unspin();
    if (e) {
      bionic_set_errno(e);
      return -1;
    }
    return 0;
  }
  // The host call and the table change are one step for the handler (which takes the lock to turn a page): a turn
  // that began before cannot undo this call's protection afterwards.
  int e = 0;
  if (atomic_load(&marked)) {
    spin();
    if (mprotect(p, len, prot)) e = errno;
    else forget_locked(lo, hi);
    unspin();
  } else if (mprotect(p, len, prot)) {
    e = errno;
  }
  if (e) {
    bionic_set_errno(e);
    return -1;
  }
  return 0;
}

// munmap: the pages leave the table once they are gone, and in the same step, so that a mapping another thread makes
// there at once is not taken for them.
int jit_munmap(void *p, size_t len) {
  if ((uintptr_t)p & (PAGE - 1)) {
    bionic_set_errno(EINVAL);
    return -1;
  }
  int e = 0;
  if (atomic_load(&marked)) {
    spin();
    if (munmap(p, len)) e = errno;
    else forget_locked((uintptr_t)p, (uintptr_t)p + len);
    unspin();
  } else if (munmap(p, len)) {
    e = errno;
  }
  if (e) {
    bionic_set_errno(e);
    return -1;
  }
  return 0;
}
