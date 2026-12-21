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
// Also here: `mrs Xt, CTR_EL0`, which macOS refuses at EL0 (SIGILL). compiler-rt's __clear_cache reads it to find
// the cache line sizes, and every library has its own copy, hidden (elfloader.c redirects only an exported one): a
// SIGILL at such an instruction in ELF code sets Xt to a cache type an Apple CPU's lines satisfy, and goes on.
//
// The checks are testapks/loader-fixture's `jitRwx`.
#include <errno.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <mach/thread_status.h>
#include <sys/ucontext.h>
#include <unistd.h>

#include "elfloader.h"

void bionic_set_errno(int host);

#define PAGE 16384u
#define CAP (1u << 17)  // pages of 16 KB: 2 GB of such memory at most
#define TOMB UINT64_MAX

// Open addressing by page number (+1, so 0 is empty). want: the app's PROT_* for the page. Readers (the fault
// handler) take no lock; writers hold `lock`.
static _Atomic uint64_t *keys;
static _Atomic uint8_t *want;
static atomic_flag lock = ATOMIC_FLAG_INIT;
static _Atomic int marked;  // pages in the table, so the common mprotect and munmap skip it
static struct sigaction prev[3];  // SIGSEGV, SIGBUS, SIGILL: HotSpot's (or whoever was in front of it)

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

static void spin(void) {
  while (atomic_flag_test_and_set_explicit(&lock, memory_order_acquire)) {
  }
}
static void unspin(void) { atomic_flag_clear_explicit(&lock, memory_order_release); }

static int mark(uintptr_t lo, uintptr_t hi, int prot) {
  spin();
  for (uint64_t p = lo / PAGE; p < (hi + PAGE - 1) / PAGE; p++) {
    int i = find(p);
    if (i >= 0) {
      atomic_store(&want[i], (uint8_t)prot);
      continue;
    }
    uint64_t key = p + 1, j = slot_of(key), n = 0;
    for (; n < CAP; j = (j + 1) & (CAP - 1), n++) {
      uint64_t k = atomic_load(&keys[j]);
      if (!k || k == TOMB) break;
    }
    if (n == CAP) {
      unspin();
      return -1;
    }
    atomic_store(&want[j], (uint8_t)prot);
    atomic_store_explicit(&keys[j], key, memory_order_release);
    atomic_fetch_add(&marked, 1);
  }
  unspin();
  return 0;
}

static void forget(uintptr_t lo, uintptr_t hi) {
  if (!atomic_load(&marked)) return;
  spin();
  for (uint64_t p = lo / PAGE; p < (hi + PAGE - 1) / PAGE; p++) {
    int i = find(p);
    if (i < 0) continue;
    atomic_store_explicit(&keys[i], TOMB, memory_order_release);
    atomic_fetch_sub(&marked, 1);
  }
  unspin();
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
  int fetch = ec == 0x20, store = ec == 0x24 && (esr & (1u << 6));
  int i = (fetch || store) && atomic_load_explicit(&marked, memory_order_relaxed) ? find(far / PAGE) : -1;
  if (i >= 0) {
    uint8_t w = atomic_load(&want[i]);
    if ((w & PROT_WRITE) && (w & PROT_EXEC)) {
      // Another thread may have turned the page already; mprotect to the same protection is harmless.
      mprotect((void *)(far & ~(uintptr_t)(PAGE - 1)), PAGE, fetch ? PROT_READ | PROT_EXEC : PROT_READ | PROT_WRITE);
      errno = saved;
      return;
    }
  }
  chain(sig == SIGBUS, sig, info, context);
  errno = saved;
}

static void install(void) {
  keys = mmap(NULL, CAP * sizeof *keys, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
  want = mmap(NULL, CAP * sizeof *want, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
  if (keys == MAP_FAILED || want == MAP_FAILED) {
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

// mmap's: [p, p + len) was just mapped read-write for a request with PROT_WRITE | PROT_EXEC. -1 when it cannot be.
int jit_mapped(void *p, size_t len, int prot) {
  if (!ready()) return -1;
  return mark((uintptr_t)p, (uintptr_t)p + len, prot);
}

// mmap with MAP_FIXED and munmap: whatever of [p, p + len) was under this is not any more.
void jit_unmapped(void *p, size_t len) { forget((uintptr_t)p, (uintptr_t)p + len); }

// mprotect of ELF code (Linux's PROT_* are the host's).
int jit_mprotect(void *p, size_t len, int prot) {
  if ((prot & PROT_WRITE) && (prot & PROT_EXEC)) {
    if (!ready() || mprotect(p, len, prot & ~PROT_EXEC)) {
      bionic_set_errno(keys ? errno : ENOMEM);
      return -1;
    }
    if (mark((uintptr_t)p, (uintptr_t)p + len, prot)) {
      bionic_set_errno(ENOMEM);
      return -1;
    }
    return 0;
  }
  forget((uintptr_t)p, (uintptr_t)p + len);
  if (mprotect(p, len, prot)) {
    bionic_set_errno(errno);
    return -1;
  }
  return 0;
}

int jit_munmap(void *p, size_t len) {
  forget((uintptr_t)p, (uintptr_t)p + len);
  if (munmap(p, len)) {
    bionic_set_errno(errno);
    return -1;
  }
  return 0;
}
