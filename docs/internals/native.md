# Native code: the ELF loader, the bionic shim, the window

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes
- `ElfLoader`, `Natives`: load the APK's arm64 `.so` files through `native/`.
- `ApplicationInfo.nativeLibraryDir` (and `nativeLibraryRootDir`) is the folder the libraries are extracted to
  (`ShadowSimPackageParser` for the launch's own APK, `ElfLoader.libraryDir`), extracted when the package is parsed,
  before the Application exists. Robolectric left it null: SoLoader (React Native) makes a `File` of it in
  `Application.onCreate` and threw a NullPointerException. A device leaves it empty when the APK keeps its libraries
  uncompressed; a full folder only lets SoLoader find them by path, and its `System.load(path)` of one reaches `ElfLoader` by
  file name. The cache folder is named for the APK's contents (`ApkCache.key`), so `lib/.extracted`, written once every
  library is out, makes a later launch one stat (extracting cost the test app's cold launch 2-4 ms on the main thread);
  a library missing from a marked folder is extracted again, once a process. `System.mapLibraryName` in app code is
  `Natives.mapLibraryName`, `libNAME.so` as on Android (the JDK's gives `libNAME.dylib`; SoLoader looked for that).
- **Libraries of a loader the app made** (a `DexClassLoader`'s library path, "Code loaded at run time" in
  translator-and-caches.md): each such loader has a number (`ElfLoader.SPACES`, `Module.space`; 0 is the app's own), as
  Android's linker keeps a namespace for each. Its libraries are told apart by file and not by name, so a plugin may
  have a `libfoo.so` beside the app's; what one needs (`DT_NEEDED`, `dlopen` by name, imports) is its loader's first
  and then the app's, and nothing of a plugin's answers for the app (`elf_find_visible`, `needed_by`). Its classes'
  natives are bound in that loader, and `FindClass` in its `JNI_OnLoad` asks that loader (`s_find_class`, both JNI
  tables). A file one living loader has open is refused to another with ART's words, "Shared library … already opened by
  ClassLoader …". A library inside an archive (`plugin.apk!/lib/ABI/libfoo.so`) must be stored, as on a device, and is
  copied with its neighbours to the process's scratch folder. Nothing is unloaded. Checked by `DexLoadingTest` on
  `pluginfixture.c`.
- `System.load(path)` from the app's own code loads the file there when it is a library of this machine's and not one of
  the extracted ones; anything else is looked up in the APK by its file name, as all paths were before.
- `JNI_OnLoad` runs at a library's first `System.load`/`loadLibrary`, even when it is already in the process as another
  library's DT_NEEDED (`Module.jni_onload_done`), as ART keeps its own list of libraries loaded from Java. Before it
  ran only for a library not loaded yet: libfbjni, which React Native's libreactnative needs and `HybridData` then loads,
  never registered its natives (`UnsatisfiedLinkError: NativeRunnable.run()` on the JS thread). `onloadfixture.c` /
  `NativeLoaderTest.jniOnLoadRunsForALibraryFirstLoadedAsADependency`.
- `dlsym(RTLD_NEXT, name)` (bionic's handle -1) finds the next definition after the calling library, never its own
  (issue 875): `s_dlsym` takes the caller from its return address and `elf_find_next` searches the libraries loaded
  after it (ahead of it in the newest-first `modules` list; the nearest wins), then its local group past it (its
  DT_NEEDED libraries and theirs, breadth first, from `Module.dynamic`), then the shim and the host. Bionic does the
  same: the RTLD_GLOBAL libraries after the caller, then the caller's local group after it. A library that needs the
  caller (directly or not) is skipped in the first part: bionic creates a library ahead of its dependencies, so it is
  never "after" them, and a chain of interposers (A needs B needs C, each forwarding) would otherwise go from B back to
  A forever. The search holds `load_lock` (a module is published before it is relocated, and one that fails to load is
  freed), and a local group is cut at 256 libraries (a symbol only its tail defines goes to the shim). Before, RTLD_NEXT was
  RTLD_DEFAULT, so an interposer (a library defining `__cxa_throw` or `malloc` that forwards to the real one) got its
  own function back and recursed until the stack overflowed. What is not done: apksim has no RTLD_LOCAL, so a library
  loaded after the caller is searched even when it was not opened RTLD_GLOBAL (a device skips it); the local group
  starts at the caller, not at the library that was opened (a device also searches the caller's siblings after it);
  a library loaded before the caller that it does not need is skipped (as on a device, where it is RTLD_LOCAL).
  `onloadfixture.c` (the parent forwards to the child's definition, to the grandchild's, and to the first of two
  libraries it opens RTLD_GLOBAL afterwards, ahead of the child's; and a parent-child-grandchild chain of interposers,
  123, which looped before the parent was skipped) and `loaderfixture.c`'s `getpagesize` (forwards to
  the C library's) / `NativeLoaderTest.rtldNextSkipsTheCallersOwnDefinition`: the first answered -1 (its own
  definition) before, 107 after.
- On arm64 the loader gives the module a read-only page just after its image (after any moved data). Each
  `mrs xN, tpidr_el0` becomes an `adrp` of that page, with a process-wide random stack guard at +0x28. The Mac used
  Darwin's TPIDRRO_EL0, whose slot read zero here and belongs to the host. Like arm64 Linux, the Mac now returns
  TLSDESC offsets relative to the module page and saves all SIMD registers in the resolver. TLS variables themselves
  still use a pthread key per module. Other bionic slots and using the raw thread pointer as an identity are unsupported,
  but in a library that makes its own system calls (the section below).
  `NativeLoaderTest.stackGuardIsStableOnEveryThread` also checks for a zero guard. A failed check in an APK still
  aborts, with the calling library and offset on the Mac. `__memchr_chk` (both hosts, checked by `bionicExtras`)
  checks the buffer size before calling memchr. Issue 866: a local arm64 harness loading React Native 0.87.1, Hermes
  and Quick MD5 3.0.9 returned the right digest for `abc` before and after, with the missing import warnings gone
  after. The reported app's abort was not reproduced.
- Issue 848: writable LOADs are copied into anonymous pages even when the file offset is unaligned. A synthetic
  library with the three reported LOADs, RELATIVE relocations and a table at 0x785d8c0 passed 30,000 indexed
  reads and the .bss check locally. `NativeLoaderTest.relocatedStringsOnNativeThread` covers a smaller table after
  RELRO and a multi-page .bss. No segment mapping change. For a SIGBUS, compare the instruction and fault addresses
  in the launcher summary (host.md).
- `__fwrite_chk` (FORTIFY's fwrite, React Native's glog): `fwrite`, aborting as bionic does when the write would read
  past the caller's buffer. Was a stub returning 0.
- Exported `Java_*` functions are registered by `ElfLoader.bindJavaSymbols` (JNI's by-name lookup cannot see ELF
  symbols). An overload's long name (`Java_cls_method__SIG`) is matched by mangling each native method's argument
  descriptor as JNI does: `/` `_`, `_` `_1`, `;` `_2`, `[` `_3`, and every other character but ASCII letters and
  digits `_0xxxx` (lowercase hex). Before, only the first four were escaped, so an overload whose signature named a
  nested class (`Outer$Inner`, `_00024` in the symbol) or any other such character was never bound
  (UnsatisfiedLinkError at its first call; issue 813). `loaderfixture.c` `overloaded` /
  `NativeLoaderTest.overloadedNativesWithANestedClassInTheSignatureAreBound`. JNI's own table is HotSpot's apart from the
  varargs slots and RegisterNatives (`jnibridge.c`), so `IsAssignableFrom(clazz1, clazz2)` is HotSpot's, and right: "can
  clazz1 be cast to clazz2", as ART's `c2->IsAssignableFrom(c1)` (issue 812 read it the other way round);
  `loaderfixture.c` `assignable` / `NativeLoaderTest.isAssignableFromFollowsTheJniSpec` pins it.
- On the Mac every registered ELF method enters through `jnibridge.c`'s `jt_common`, including those with all
  arguments in registers (a direct call without a spill). This gives a tail branch to a JNI varargs slot a known
  return address, `jt_return`. Checking only for an address in the ELF arena missed these calls: clang had already
  restored HotSpot's return address, and HotSpot read the stack as a jobject instead of the argument register
  (issue 814, SIGBUS in VtableBlob). The 16,384 entry stubs are shared by target and stack layout across repeated
  registrations. As before, signatures with more than 48 stack arguments bypass adaptation. For the app loader's
  `ClassLoader.loadClass(String)`, ELF `CallObjectMethod` and its V form use `ElfLoader.loadFromNative` to accept
  slash-separated names and array descriptors without initializing the class. A custom loader is asked first with
  the name as given; when it does not know a slashed name or an array descriptor, the class is looked up by binary
  name from that loader (`Class.forName`), as ART's class table and loaders answer them: Cronet's jni_zero asks a
  custom loader for `internal/J/N` and `[B` in its JNI_OnLoad, and the JDK's IllegalName and ClassNotFoundException
  ended the owner's Flutter app. `prctl` PR_SET_NAME and PR_GET_NAME name the calling thread and read its name back (15
  bytes; jni_zero reads it; other options EINVAL), `libcfixture.c` `prctlName`.
  `jnibridge_linux.c` does the same with those two slots of HotSpot's JNI table (libwebrtc asks for `[I` before it calls
  any Java `VideoEncoder`, and aborts without it); the A form uses the JDK's naming rules. `NativeLoaderTest.tailCallFromNativeToClassLoader` (the arm64
  fixture ends in `br x4`) and `nativeEntryRebuildsStackArguments` cover both entry paths.
- Stack overflows in ELF code (issue 876; Mac only). ELF code called from Java runs on the calling thread's own stack,
  not one apksim maps: a Java thread's (2 MB, the launcher's `-Xss2m`, unless the app's `Thread` asked for another
  size; HotSpot keeps its lowest 48 KB unreadable as its red, yellow and reserved zones), or for a thread the library
  starts itself with `pthread_create`, the size it asks for (1 MB by default, as bionic's). Code that ran past the guard
  faulted with its stack pointer inside it, the kernel had no room for the signal frame of HotSpot's handler, and the
  process ended with SIGILL (132), no report and no `[apksim] exit` line (macOS's crash report: "Could not determine
  thread index for stack guard region"). Now `jt_common` gives a thread an alternate signal stack (256 KB with an
  unreadable page below, freed by a TSD destructor at the thread's exit) on its first call into ELF code (a check of a
  thread-local flag through Darwin's TLV getter, which keeps every register but x0, x16 and x17; no change measured in
  `bench.py --warm`), `nativeLoad` does so for the thread running initializers and `JNI_OnLoad`, and `bionic.c`'s
  `thread_start` for threads ELF code starts; HotSpot's SIGSEGV and SIGBUS handlers get `SA_ONSTACK` (a thread without
  an alternate stack still takes them on its own). HotSpot then does what it does for a JNI library anywhere: the
  yellow zone lets native code go on, the red zone is a fatal error (stdout: "An irrecoverable stack overflow has
  occurred") with its report, and `--crash-summary` (and `Crash.hsErrReason`) word it `native crash: stack overflow
  (SIGBUS) in lib/arm64-v8a/NAME.so+0xOFFSET` when the fault is within 64 KB of the report's `sp` and in the guard
  pages at the low end of its `Stack: [LOW,HIGH]` (below LOW + 128 KB, above LOW - 64 KB). `scripts/native-overflow-check.sh`
  (ci.yml's `mac-native`)
  runs `NativeLoaderTest.nativeStackOverflowIsReported` (`-e nativeStackOverflow java|native`, skipped otherwise:
  `loaderfixture.c` `overflowStack` recurses with 4 KB frames) on a Java thread and on a library thread; both ended 132
  before. Not covered: a thread apksim's own native code starts and runs ELF callbacks on (they take no alternate
  stack), and Linux (no trampolines there; not changed or checked).
- `ioctl` (Mac only; Linux has glibc's) translates Linux request numbers: FIONBIO, FIONREAD, FIOASYNC, and FIOCLEX/
  FIONCLEX as `fcntl(F_SETFD)` without reading the third argument, which those two do not take (libuv's `uv__cloexec`
  leaves a stale value there: issue 829, a SIGSEGV in `net_ioctl`, which copied an interface name from it before even
  looking at the request). `net_ioctl` handles only SIOCGIFFLAGS, SIOCGIFINDEX and SIOCGIFMTU and answers ENOTTY for
  anything else without touching the argument. `syscall(SYS_ioctl)` goes the same way. `loaderfixture.c` `ioctl` /
  `NativeLoaderTest.ioctlCloexecIgnoresItsThirdArgument`.
- Bionic-only names a large libuv-based library imports (issue 829; Mac and Linux): `__fgets_chk`, `__fread_chk`,
  `__memchr_chk`, `__pread_chk`, `__pwrite_chk`, `__readlink_chk` and `__strncpy_chk2`, which abort as bionic does
  when the call would go past the compiler's buffer size and otherwise make the call (glibc's own `__fgets_chk` and
  `__fread_chk` take their arguments in another order, so Linux must not find them by name); `__pread64_chk` and
  `__pwrite64_chk` (Flutter 3.50.0's debug engine imports the first) are the same checks with an `off64_t`, which is
  `off_t` on both hosts (Linux's glibc has its own `__pread64_chk` with bionic's arguments; `__readlinkat_chk` is
  with `readlinkat` below); `__assert2` (assert: logs bionic's `F/libc: file:line: function: assertion "x" failed`,
  then aborts); `__get_h_errno` (the host's h_errno:
  macOS's global, glibc's per-thread one); libandroid's `ATrace_beginSection`, `endSection`, `isEnabled` (false),
  `begin`/`endAsyncSection` and `setCounter` as no-ops. `loaderfixture.c` `bionicExtras` /
  `NativeLoaderTest.bionicFortifyHErrnoAndATraceWork`.
- `simwindow.m`: Cocoa window and IOSurface present, input queue, Cmd+V paste, `wshot` self-capture.
- `threadqos.c`: the main, drawing and VM threads' priority, with a window or headless (`ThreadQos`, launch.md
  "Launches on a busy machine").
- `elfloader.c`, `bionic*.c`, `jnibridge.c`: the Android ELF loader, bionic→libSystem shim, and a JNI table wrapper
  for the AAPCS-vs-Apple varargs difference (chosen by caller address).
- `bionic.c` also has `timerfd_create`/`timerfd_settime` (Mac only, Linux has glibc's: a pipe fed by a thread per
  timer, freed when ELF code calls `close` on it (`net_close`; not `dup2` over it); expirations are added up and written as one 8-byte count while the pipe
  is empty (asked again once the thread is not between taking the old count back and sending the sum: a read at the
  moment of an expiry said EAGAIN with ten counts pending, 5 of 75 runs of `NativeLoaderTest.timerfdCountsLikeLinux`
  before, none of 100 after; only for an fd marked as a timer, so other fds' EAGAINs take no lock), and `timerfd_settime` clears a count not yet read; no `timerfd_gettime`, no epoll) and a SIGABRT handler
  that logs `[apksim] exit 134: native abort: MESSAGE` (the message from `android_set_abort_message`, a C++ uncaught
  exception's text): before, a native abort ended the process with nothing after the library's own line (issue 477).
  Mac only (Linux has no such line yet). It replaces the JVM's own SIGABRT disposition, so a JVM-internal abort prints it too.
- **Clocks.** Android's `CLOCK_MONOTONIC` (also `_RAW` and `_COARSE`) is the Mac's `CLOCK_UPTIME_RAW`, and
  `CLOCK_BOOTTIME` and `CLOCK_BOOTTIME_ALARM` the Mac's `CLOCK_MONOTONIC` (`CLOCK_REALTIME_ALARM` is `CLOCK_REALTIME`),
  as on a device, where `System.nanoTime` and `clock_gettime(CLOCK_MONOTONIC)`
  are one clock that does not count sleep. The JVM's `System.nanoTime` is `CLOCK_UPTIME_RAW` here, so what native code
  reads and what the app reads now differ by nothing. Before, the shim read the Mac's `CLOCK_MONOTONIC`, which counts
  sleep and slew: it was 6.2 s behind `System.nanoTime` on a machine up for ten days (and changes with each sleep), so
  Flutter's engine, which takes its frame time as "now minus how long ago the Choreographer's frame was" (now on its
  clock, the delay on the app's), got a frame time that sat that far behind the Choreographer's; see flutter.md
  "Vsync" (the engine's frame time is now `Now()` minus a delay that `VsyncClock` puts on the Choreographer's clock). Timed waits, `timerfd` and absolute sleeps take the same mapping through `clock_a2d`. `SystemClock`'s uptime
  is not one of these clocks here: it is Host's simulated clock, from 0 at the start.
- Unnamed POSIX semaphores (issue 848): `sem_init`, `sem_destroy`, `sem_post`, `sem_wait`, `sem_trywait`,
  `sem_timedwait` (a CLOCK_REALTIME deadline), `sem_timedwait_monotonic_np`, `sem_clockwait` (realtime or monotonic)
  and `sem_getvalue`. Bionic's `sem_t` is 16 bytes and only int-aligned, so it holds a pointer (`shell_of`, as for
  mutexes) to state made by `sem_init`, or with a count of 0 at first use for one left all zeros, and freed by
  `sem_destroy`. On the Mac that state is an atomic count (minus the waiters when below zero) and a Mach semaphore
  that a post wakes a waiter through, with no lock, so `sem_post` stays async-signal-safe as POSIX requires (a
  mutex would deadlock a handler that posts while its thread holds it); a timed-out waiter gives back its advance
  count unless a post already claimed it. macOS's `sem_init` answers -1
  ENOSYS, and `bionic_lookup` fell through to it, so a library that takes `sem_init` as infallible (as it is on
  Android) had every `sem_wait` return at once. The reported app handed a pointer to a request on its stack to an
  event-loop thread and waited on a semaphore; the other thread read the request after the caller had returned and
  used a garbage id as an index (SIGSEGV). Timed waits are relative waits measured on the deadline's clock, an
  available count is taken even past the deadline, an invalid deadline is EINVAL only when the call would block, a
  post past bionic's SEM_VALUE_MAX (0x3fffffff) is EOVERFLOW, as bionic. No wait returns EINTR: bionic does when a
  signal handler interrupts one (apps targeting API 24 and up), so callers already retry; the shim retries a Mach
  wait a signal aborted.
  On Linux the state is a glibc `sem_t` (whose 64-bit atomic would fault at 4 mod 8 on arm64, as condition variables
  did); the shim checks bionic's SEM_VALUE_MAX before `sem_post` (glibc allows INT_MAX) and tries the count before a
  timed wait (glibc checks the deadline first). Named semaphores fail as bionic's: `sem_open` NULL with ENOSYS, `sem_close` EINVAL, `sem_unlink` ENOENT
  (macOS's and glibc's would hand back a `sem_t` the calls above cannot take). Not done: process-shared semaphores
  across processes (`pshared` is ignored; there is one process). `loaderfixture.c` `sem` /
  `NativeLoaderTest.semaphoresBlockUntilPostedAtFourModEight`, which fails before the fix with `sem_init failed: errno 38`.
- `setpriority` (Mac only) answers 0 and changes nothing: macOS refuses a Linux tid with ESRCH, and Flutter's engine logs a
  failure for each thread it sets a priority on. `loaderfixture.c` `priority` / `NativeLoaderTest.setpriorityOnOwnThreadsSucceeds`.
- `bionic_events.c` (Mac only; Linux has glibc's), what Dart's event handler (every Flutter app aborted at `pipe2`,
  `eventhandler_linux.cc: Pipe creation failed`) and Rust's mio need: `pipe2` (O_CLOEXEC, O_NONBLOCK; other flags
  EINVAL); `eventfd` (EFD_SEMAPHORE, EFD_NONBLOCK, EFD_CLOEXEC), a counter kept here behind one end of a socket pair
  that is sent a byte at every write adding to it (an edge for edge-triggered epoll each time, as on Linux: mio's
  waker writes without reading; past 8,192 writes nobody read, the socket is full, the byte is dropped and such a
  write makes no new edge) and drained when it goes back to zero, so poll, epoll and ALooper see it readable
  exactly while it is not, and always writable (a pipe's read end never polls writable); the byte end is non-blocking
  (macOS's `send` ignores MSG_DONTWAIT on a full AF_UNIX stream, 8 KB here: 8,192 writes nobody read left the writer
  waiting with the eventfd's lock held); ELF code's `read`, `write`, `__read_chk` and `__write_chk` check
  a byte per fd (`efd_mark`) and, for an eventfd, read or add to the counter (8 bytes or EINVAL, 2^64-1 EINVAL,
  overflow EAGAIN or a wait); `epoll_create`/`create1`/`ctl`/`wait`/`pwait` on a kqueue: EVFILT_READ for EPOLLIN or a
  socket's EPOLLRDHUP (EPOLLRDHUP alone: NOTE_LOWAT at INT32_MAX, so only end of stream fires; events no filter
  stands for, such as 0, are taken and report nothing), EVFILT_WRITE for
  EPOLLOUT, udata the caller's epoll_data; EPOLLET is EV_CLEAR, EPOLLONESHOT EV_DISPATCH (the fd's other knote is
  disabled once one fires, until EPOLL_CTL_MOD); the two filters' results for one fd merged into one event, at most
  `maxevents` knotes read per wait so no edge-triggered event is dropped; a pipe with no writer is EPOLLHUP, with no
  reader EPOLLERR, a socket's end of stream EPOLLIN | EPOLLRDHUP; EEXIST, ENOENT, EBADF, EINVAL (the epoll fd itself)
  and EPERM (regular files and folders) as Linux. `net_close` (every close of ELF code) frees an eventfd or epoll
  instance and forgets a closed fd in every instance, and so does `dup2` or `dup3` over one. A copy of an epoll fd
  (`dup`, `dup2`, `dup3`, `fcntl` F_DUPFD and F_DUPFD_CLOEXEC) is the same instance, which
  lives until its last fd is closed: mio's `Registry::try_clone` takes F_DUPFD_CLOEXEC of it as tokio's runtime starts,
  and `epoll_ctl` refused the copy (EINVAL), so a Flutter app's Rust library (flutter_rust_bridge's runtime, in the
  corpus's LocalSend) panicked. `libcfixture.c` `epollDup` / `NativeLoaderTest.aCopyOfAnEpollFdIsTheSameInstance`.
  Not done: an eventfd, timerfd or watched fd `dup`ed (the copy is a plain socket or kqueue fd, and epoll and
  read do not follow it), a copy made while another thread closes the original (it stays a plain kqueue fd), EPOLLPRI, EPOLLEXCLUSIVE and EPOLLWAKEUP (ignored), the signal mask of
  `epoll_pwait` (the JVM's), EPOLLHUP for an fd registered without EPOLLIN. `loaderfixture.c` `pipe2`,
  `eventfd`, `epoll` / `NativeLoaderTest.pipe2TakesLinuxFlags`, `eventfdCountsLikeLinux`, `epollLevelEdgeAndOneShot`.
- A close, `dup2` or `dup3` of a number that is no descriptor writes nothing (Mac). Flutter's engine closes `AT_FDCWD`
  (-100) as it attaches (`fml::UniqueFD::reset`), EBADF on Linux; the forgetting above checked only the upper bound of
  each epoll instance's table by fd, so it cleared one byte 796 bytes ahead of the table (4 bytes ahead for -1). That
  byte is the fifth of an 8-byte word: of a heap pointer on a Mac (0x7b12345678), the whole upper half. Whatever
  malloc had put there, the app's or HotSpot's, was damaged, and the JVM died later somewhere else (SIGSEGV in a
  collection, `ResolvedMethodTable`, `Dictionary::find_class`, or the app's library, always on a pointer cut to 32
  bits): about 1 launch in 100 of a Flutter release build. It was found with libgmalloc inserted
  (`MALLOC_PROTECT_BEFORE=1`, with `-XX:-UseCompressedOops -XX:-UseCompressedClassPointers`, which HotSpot needs under
  it): 30 of 30 launches faulted in `events_closing` before, none of 30 after. Its default mode, the guard page
  after each block, does not see a write before one. `libcfixture.c` `closeInvalid` /
  `NativeLoaderTest.closingANumberThatIsNoDescriptorLeavesMemoryAlone`.
- `/proc/self/exe` (and `/proc/PID/exe` of the process, `/proc/thread-self/exe`; Mac only, Linux has its own): `lstat`,
  `fstatat` with AT_SYMLINK_NOFOLLOW, `readlink`, `readlinkat`, `__readlink_chk` and `__readlinkat_chk` answer a link to `/system/bin/app_process64`, the
  zygote's binary a device's app process runs (`bionic_sys.c` `proc_exe`). Dart's `Platform.resolvedExecutable` reads it:
  where lstat failed, a Flutter release build's VM copied a length of -1 from the main thread's stack (`memmove` until
  the stack's end, SIGBUS; the corpus's LocalSend). `stat`, `open` and `realpath` of it still fail (macOS has no such binary), and so does a path relative to a
  directory fd (`proc/self/exe` from an fd of `/`).
  `libcfixture.c` `procExe` / `NativeLoaderTest.procSelfExeIsALink`.
- `bionic_inotify.c` (Mac only; Linux has glibc's): `inotify_init`/`init1` (IN_NONBLOCK, IN_CLOEXEC; other flags
  EINVAL), `inotify_add_watch`, `inotify_rm_watch` over kqueue's EVFILT_VNODE, for Dart's `FileSystemEntity.watch`
  (every Flutter engine imports them, and one missing import was one of the four the release fixture still lacked
  beside EGL, GLES and ANativeWindow). An instance is one end of a socket pair, as an eventfd is: events wait in a
  queue here, the socket holds a byte per queued event (edge-triggered epoll sees each; past a full socket buffer,
  8 KB here; the write end is O_NONBLOCK and SO_NOSIGPIPE, because a full AF_UNIX stream buffer blocks even a
  MSG_DONTWAIT `send` on macOS, which held the instance's lock and deadlocked read, FIONREAD, close and add_watch, and
  a send after the app closed its end must not raise SIGPIPE; a read that leaves events queued puts a byte back so
  the fd stays readable), and ELF code's `read` gives
  whole events only (EINVAL when the next does not fit), `ioctl(FIONREAD)` the queued bytes (Dart's watcher reads while
  it is not 0). A thread per instance (`apksim-inotify`) waits on its kqueue. A watched folder and each regular file in
  it are opened with O_EVTONLY (a folder's knote says nothing of its files' contents); a change to the folder's entries
  rescans it and compares names and inodes: IN_CREATE, IN_DELETE (IN_ISDIR for folders), and a rename inside it as
  IN_MOVED_FROM and IN_MOVED_TO with one cookie (a name renamed over is not also deleted). Deletions go out first,
  then renames, then what is new, so a log rotated between two rescans (`app.log` renamed to `app.log.1` and made
  again) reads as Linux's order; a new file the rescan finds already written since the folder's last read is IN_CREATE then IN_MODIFY (not a
  second name linked to a file the folder had; its own note
  is set only then; the note is set before the file's size is read, so a write in between is not missed). A file's
  own writes are IN_MODIFY and its attributes IN_ATTRIB (a file in a watched folder has no link-count note, so its
  removal is IN_DELETE alone, as on Linux); the watched path itself reports IN_ATTRIB for a link count, IN_MOVE_SELF,
  IN_DELETE_SELF then IN_IGNORED, but a watched file only once no name is left (macOS notes a deletion for each name
  removed), while a watched folder's removal always is one (macOS answers a link count of 2 for a removed folder
  something holds open, so `rm -rf` of a watched folder would otherwise get neither). Files held open for their notes
  are at most a quarter of the process's descriptors, 4,096, for every
  instance together (Linux's inotify holds none). IN_ONESHOT,
  IN_ONLYDIR, IN_DONT_FOLLOW, IN_MASK_ADD and IN_MASK_CREATE as Linux; the same path watched twice is one wd; an event
  identical to the last unread one is dropped, and past 16,384 queued events one IN_Q_OVERFLOW stands for the rest.
  Not done: IN_ACCESS, IN_OPEN and IN_CLOSE_* (kqueue has no such notes), a rename between two folders (IN_DELETE in
  one, IN_CREATE in the other; a file moved in from another folder that was written since the folder's last read reads IN_CREATE then IN_MODIFY),
  IN_MODIFY of files past the descriptors' share, `recv`, `readv` and `pread` of an
  instance (they read the socket's bytes), an instance `dup`ed, and the queue after IN_Q_OVERFLOW (events are dropped
  until it is empty; Linux takes them again as soon as there is room). The raw system calls 26 to 28 (Go's
  x/sys/unix) reach the same functions (`rawsyscalls.c`).
  `libcfixture.c` `inotify` / `NativeLoaderTest.inotifyReportsAFoldersChanges`.
- `nativelog.c` and `NativeLog.java` (Mac and Linux): the liblog functions (`__android_log_print`, `_write`, `_vprint`,
  `_buf_*`, `__android_log_assert`'s message) and `syslog` write their stderr line as before and also hand it to `adb
  logcat`'s ring (`AdbLog`), as a device's logd keeps what native code logs; a Flutter engine's `The Dart VM service is
  listening on ...` line is how `flutter attach` finds the VM without `--debug-url`. A native thread (Dart's own
  pthreads) may log, and none is attached to the JVM for it: a line goes into a 1 MB byte ring in `nativelog.c`,
  written there piece by piece under a mutex (no buffer on the caller's stack), and the Java daemon `apksim-native-log` takes the lines out through one JNI call that blocks
  until there are some and adds them to `AdbLog`, a line each for a message of several lines (the thread is the
  native one's `gettid`, a Mac thread id there and the kernel's on Linux, so a thread that logs from Java too shows two ids; the time is taken where
  the line is written; a message is cut at 4,096 bytes, and a UTF-8 character cut there reads U+FFFD). The ring takes nothing until both `AdbLog.install`
  and libelfloader's load have happened, in either order (`NativeLog`); before that a log call costs one flag test.
  A writer never waits for the reader: a full ring drops the line (stderr still has it). The reader acknowledges each
  drain once its lines are in `AdbLog`, and `native_log_flush` waits for that: `__android_log_assert` up to 100 ms
  before `abort`, a test's failure bundle (`Bundles`) and `Host.exit` up to 200 ms (`NativeLog.flush`). The mutex is
  not recursive, unlike stdio's lock the stderr line takes: a signal handler that logs while its thread is inside
  `native_log_emit`, or a child forked while another thread held it, would wait forever (neither was seen).
  The Linux image's shim does the same since track D (flutter.md "D"); its `__android_log_assert` now writes the
  message, or "Assertion failed: COND", as the Mac's does.
  `libcfixture.c` `nativeLog` / `NativeLoaderTest.nativeLogLinesReachLogcat` (every entry point, from the calling
  thread and a thread of the library's own, multi-line; passes on a device).
- `bionic_jit.c` (Mac only; glibc grants it): read-write-execute memory, as a JIT maps its code on Linux (Dart's VM in
  a Flutter debug build: `VirtualMemory::AllocateAligned` maps its code pages `PROT_READ | PROT_WRITE | PROT_EXEC` and
  the engine does not let an app ask for its write-protecting path). macOS never makes a page writable and executable
  at once, so such a page takes turns for the whole process: `mmap` or `mprotect` with both maps it read-write, an
  instruction fetch from it makes it read-execute, a write to it while read-execute makes it read-write again. Each
  turn is one fault taken by a SIGSEGV/SIGBUS handler in front of HotSpot's (only a translation or permission fault, as macOS reports these; the exception syndrome register tells a
  fetch from a write; any other fault goes on to HotSpot's); the pages are the host's 16 KB ones, in a table of 2 GB
  at most. `mprotect` without both, `munmap` and a `MAP_FIXED` mapping take pages out (once the host call has
  succeeded: a failing call leaves the table as it was), so a write to a page the app made read-execute still faults as
  on Linux. Other threads run while pages change hands (a harness with two threads running a page while a third
  switched it between read-execute and read-write-execute failed every time before this): a table change
  and its host `mprotect`/`munmap` are one step under a spinlock, a page enters the table before it is made read-write,
  the handler takes the same lock to re-read the table and turn the page (so a turn that began before an app
  `mprotect` cannot undo it), and a fault on a page that is not in the table goes again, without reaching HotSpot's
  handler, when a counter of table changes moved since the handler started, or once when `mach_vm_region` says the
  page allows the access by now (a per-thread key remembers the page and counter: a fault the protection does not
  explain, such as a write past the end of a file cut shorter, SIGBUS, comes back the same and then goes on, where it
  once went again forever at 100% CPU); otherwise (and when the host refuses the turn) it is HotSpot's. A `MAP_FIXED`
  mapping takes its pages out of the table under the same lock as its host call. A call that needs more table
  entries than are free fails (`ENOMEM`, or `EACCES` for an anonymous `mmap`, which makes libffi fall back; a
  `MAP_FIXED` one that already replaced a mapping is unmapped and fails with `ENOMEM`) before it changes anything.
  The table is only looked at while its page count is above 0, and when it drops to 0 every key is cleared (removed
  keys are tombstones that otherwise stay for good and lengthen each lookup); a lookup under way then finds nothing,
  which is right as nothing is in the table. Checked with a host harness (the file linked against two threads that
  call a page and one that switches it between read-execute and read-write-execute while writing it: one run of
  20,000 and four of 200,000 switches, none lost). MAP_JIT was tried first and is not used: a
  thread's write or execute state is per thread there, switching it back to execute inside a signal handler does not
  last past the handler (a standalone test faulted again at once), and switching a thread HotSpot also runs Java
  code on behind HotSpot's own switching would break it (the Dart VM starts on the main thread). Measured on the
  Flutter fixture's debug build: about 4,500 turns until `main()`, 10,000 to the first route, then about 2,000 a
  second while `/animation` runs at 120 frames a second. Also here: `mrs Xt, CTR_EL0`, which macOS refuses at EL0
  (SIGILL): compiler-rt's `__clear_cache` reads it, and each library has its own hidden copy (`elfloader.c` redirects
  only exported ones), so a SIGILL at that instruction in ELF code sets Xt to a cache type an Apple CPU satisfies
  (64-byte lines; IDC and DIC clear) and goes on; installed with the first such mapping. `loaderfixture.c` `jitRwx` /
  `NativeLoaderTest.readWriteExecuteMemoryRunsWhatIsWrittenThere` (written, run, rewritten on another thread,
  `mprotect` read-execute and back, then 20,000 times while another thread runs it). Not done: a page two threads
  keep writing and running at once turns at each access, a `mremap` of such memory (it fails, as every `mremap` does
  here), and the order of the handlers: the Go runtime's own SIGSEGV handler (`rawsyscalls.c`), when it is installed
  after this one, is in front of it, so a Go module that writes to a page of this memory (or runs on one) while
  it is read-execute (or read-write) reaches Go's handler first.
- `poll`'s family (Mac): `ppoll` and `ppoll64` (macOS has none: `poll` with the timeout in whole ms, rounded up, and
  the signal mask ignored as `epoll_pwait`'s), and FORTIFY's `__poll_chk` (Dart 3.11 and later import it),
  `__ppoll_chk` and `__ppoll64_chk`, which abort as bionic does when the pollfds would not fit in the caller's array.
  Linux's image has glibc's, except `ppoll64` and `__ppoll64_chk`. Still missing on the Mac of FORTIFY's:
  `__getcwd_chk`, `__mempcpy_chk`, `__memrchr_chk`, `__recvfrom_chk`, `__sendto_chk`, `__stpncpy_chk2`, `__umask_chk`
  (no app in the corpus imports them; `awk -F'\t' '$2=="c" && $3=="missing" && $1 ~ /_chk2?$/' scripts/native-census.tsv`).
- Also for Flutter (Mac only): `__system_property_find` answers NULL for every name, as `__system_property_get`
  answers "" (no property has a value; Linux's shim did so already), and `__system_property_read_callback`/`_read` take
  the NULL (before, the stub's -1 came back as a pointer); `sched_setaffinity` succeeds and changes nothing,
  `sched_getaffinity` gives every CPU, `__sched_cpucount` (CPU_COUNT) counts them, `pthread_getschedparam` gives
  SCHED_OTHER (Linux's 0) at 0; `__openat_2`, `lseek64`, `malloc_usable_size` (`malloc_size`), and `__gnu_strerror_r`
  (Mac and Linux, issue 801: translates Android errno with `a2d_errno` on macOS, unlike host `strerror` fallthrough,
  and falls back to `Unknown error N`).
  `loaderfixture.c` `properties`, `priority`, `libcNames`.
- **errno after the code's own assignment (Mac).** `s_errno` (`bionic.c`) gives Android code a per-thread copy of errno and
  syncs it with the host's when `__errno()` is called, the Android copy winning if the code changed it since the last sync.
  A shim that failed with only the host's errno set therefore lost to a stale Android copy when the code had assigned
  errno in between and not read it: BoringSSL does (`ERR_clear_system_error`, `errno = 0` before its calls), so after it
  a nonblocking `read` that found nothing came back as errno 0 instead of `EAGAIN`, and Dart's secure sockets failed with
  `SocketException: Read failed (OS Error: Undefined error: 0, errno = 0)` on the first handshake read (plain HTTP, which
  never runs BoringSSL, was fine). `events_read` (the timerfd re-read included), `events_write`, `__pread_chk`,
  `__pwrite_chk`, `readlinkat`, `ioctl` and the socket calls that can fail (`socket`, `socketpair`, `close`, `bind`,
  `connect`, `accept`, `accept4`, `getsockname`, `getpeername`, `send`, `sendto`, `sendmsg`, `recv`, `recvfrom`,
  `recvmsg`, `setsockopt`, `getsockopt`, `poll`, `ppoll` and their `_chk` forms: `KEEP_ERRNO` in `bionic_net.c`) set both
  copies on failure (`bionic_set_errno`); nothing is added to a success. Still setting only the host's errno: the calls
  that fall through to the host's libc (the census's `host-same` rows), and the shims that do not call
  `bionic_set_errno`, for example `open`/`openat`, `fcntl` (its `EINVAL` for an unknown command too), `stat`, `lstat`,
  `fstat`, `fstatat`, `lseek`, `readdir`, `mmap`'s ordinary failures, `mremap`, `madvise`, `mincore`, `fwrite`,
  `fputs`, `fputc`, `fflush`, `fgets`, `fread` (stdio reports errors through the stream), `clock_getres`, `mkostemp`,
  `mkostemps`, `newlocale` (`bionic.c`), `fopen`, `freopen`, `popen`, `fseek`, `pread64`, `pwrite64`, `ftruncate64`,
  `truncate64` (`bionic_libc.c`), `getifaddrs`, `inet_pton`, `inet_ntop` (`bionic_net.c`). Not a complete
  list: the candidates are the libc shims, `awk -F'\t' '$2=="c" && $3=="shim" {print $1}' scripts/native-census.tsv`
  (555), less those whose shim reaches `bionic_set_errno` (`grep -n 'bionic_set_errno\|KEEP_ERRNO' native/bionic*.c`).
  Add the same two lines to one of them when code is seen reading its errno after clearing it.
  `loaderfixture.c` `errnoAfterClear` / `NativeLoaderTest.errnoOfAFailedReadSurvivesTheCodesOwnAssignment` (read of an
  empty nonblocking pipe and `recv` of a socket pair after `errno = 0`: fails with `errno 0` before; then `bind` into a
  folder that is not there, `getsockopt` of an unknown option, `ioctl` on a pipe and `ppoll` with a negative timeout).
- `assets.c` (Mac and Linux): libandroid's asset calls, through the app's own Java AssetManager
  (`dev.apksim.NativeAssets`), so native code sees the assets the app's Java code sees: `AAssetManager_fromJava` (one
  pointer per Java AssetManager, held by a weak reference so native code does not keep it alive), `AAssetManager_open` (the asset read whole into memory of
  ours, whatever the mode: what a device does for a compressed asset with ACCESS_BUFFER; NULL for a missing asset or a
  folder), `AAsset_getBuffer`, `read`, `seek`/`seek64` (Android's `handleSeek`: before the start or past the end is -1),
  `getLength`/`64`, `getRemainingLength`/`64`, `isAllocated` (always 1), `close`; `AAsset_openFileDescriptor`/`64` a
  dup of the APK's descriptor with the stored asset's start and length (`AssetManager.openFd`), -1 for a compressed one
  as on a device; `AAssetManager_openDir` and `AAssetDir_getNextFileName`/`rewind`/`close` (files only, no subfolders;
  a missing folder is an empty one). Only open, openDir and openFileDescriptor call Java; a thread the JVM never saw is
  attached as a daemon at its first call and detached when it ends. Before, every Flutter app crashed in `libflutter.so` when
  `AAssetManager_open` gave the stub's -1 as a pointer (it reads `flutter_assets/FontManifest.json` and
  `NativeAssetsManifest.json` this way). Not done: nothing is mapped or streamed, whatever the mode: an open holds the
  asset in the Java heap (read whole) and then in native memory, so a very large one (a game's pack file) can fail to
  open where a device streams it; `AAssetManager_fromJava`'s small structs are never freed. `loaderfixture.c` `assets` (the test app's `loader-fixture/`
  assets, on the test's thread and a native one) / `NativeLoaderTest.assetsReadThroughLibandroid`.
- **The native census** (`scripts/native-census.tsv`, `scripts/native-census.py`): what an import or a `dlsym` gets when
  no library of the APK has the name. One row per symbol of the NDK's libc, libm, libdl, liblog, libz, libandroid, EGL,
  GLES and libjnigraphics, with a status for the Mac and for Linux (`ARM64/X86_64` where the two differ): `shim` (a table
  of `native/`), `host-same` (the host's function behaves as Android's: reviewed), `host-differs` (the host has the name
  with another struct, constant or meaning; the note says which) and `missing`. Libraries nothing here implements have
  one row each. Only `host-same` names are taken from the host (`native/native_census.h`, a sorted table made from the
  census, in `bionic_lookup`). Every other name without a shim is a missing import: its typed stub, the load line, the
  crash summary, and for `dlsym` NULL with a `dlerror` and no line on stderr. Before, `bionic_lookup` ended in
  `dlsym(RTLD_DEFAULT)`, so whatever macOS, the JVM or Robolectric's library exported was bound without a word: `sem_init`
  (issue 848), `glGetString` (811), `ANativeWindow_fromSurface` (899, a crash in libandroid_runtime; NULL until `nativewindow.c` made it a window of its own). On the
  Mac a `host-same` name comes from libSystem, libz, libc++ or libiconv by handle, since RTLD_DEFAULT answered from
  another library with a copy (`open_memstream` from CoreImage, `reallocarray` from libcrypto). On Linux it is
  RTLD_DEFAULT, where `libdevicepaths.so` is in front, then the image's libz and libstdc++.
  - *A row's status*: run `--compare mac`, and `--compare arm64|x86_64 --headers DIR` with an Ubuntu 24.04
    /usr/include (the packages `libc6-dev`, `linux-libc-dev`, `zlib1g-dev` of each architecture, unpacked). It compiles the
    NDK's headers and the host's (one that is not there or does not compile fails it) and writes what differs of the prototype, of the structs it
    reaches (size, offsets) and of the constants that belong to the function into `differs`. `host-same` needs either
    nothing there or a note on why it does not matter, and an empty column says nothing about behaviour: read the function,
    and ask what it does in another locale, as another user and with a NULL or a literal. `glob` was `host-same` on Linux,
    where its struct, flags and results are others: --compare left out every name beginning with `gl`, meant for GL's. In doubt it is
    `host-differs`; shim it when an app wants it (`scripts/corpus.py --imports-only`). `declared nowhere` is a symbol no
    header has (compiler and C++ runtime names).
  - *The check* (no arguments; CI quick check, needs no NDK) fails on an NDK symbol without a row (with the census's NDK
    installed; CI has none, and sees only a missing variadic one), a status or a note that is missing, a name in a shim's table that the
    census does not call `shim` and the reverse, a variadic or `va_list` function that is `host-same` on the Mac (macOS
    reads those from the stack), and a stale `native_census.h`. After a change to a shim's table: set the row's status,
    then `scripts/native-census.py --update`. After a new NDK: `gen-ndk-returns.py`, then `--update`, which adds the new
    symbols as `unclassified`.
  - *Off switch*, for one release: `--jvm -Dapksim.nativeFallthrough=true` (read at each load, warm launches too) binds
    what the census refuses to whatever the process has, as before (but no `gl*` on the Mac: issue 811). The load line
    names the imports it would change, and the switch. `native-stubs-check.py` and a run of `native-loader-check.sh` test
    it. Remove it (ElfLoader, `native_fallthrough`, the
    launcher's list) after that.
  - *Functions added with it* (`bionic_libc.c`, both hosts; `hostfixture.c`): `strerror` and `strerror_r` (error numbers;
    glibc's symbol is the GNU one), `strtold`, `strtold_l`, `wcstold` (Android's long double is an IEEE quad in a vector
    register, with a double's precision on the Mac), `ilogb`, `fegetround`/`fesetround`, `pathconf`, `localeconv`, `isatty` (never), regex, `fnmatch`,
    `basename`/`dirname` (Linux), `glob` (above; macOS's `gl_matchc` is an int), `nl_langinfo`
    (other item numbers; its stub's NULL crashed the usual `strcmp(nl_langinfo(CODESET), "UTF-8")`), `getpwuid`, `getgrgid`
    and their kin (the app's user and group, not the Mac's or the image's), `gethostname` (Mac: "localhost"), and every stdio function that
    takes a `FILE`, for code that has `stdin` as `&__sF[0]` (`fgets` read through it as a FILE). The Mac's
    `sendfile`, `accept4`, `getnameinfo`, `getifaddrs`, `mkostemp`, `lseek`'s SEEK_DATA and SEEK_HOLE, and a few names macOS lacks
    (`ftruncate64`, `pread64`, `memalign`, `getrandom`, `eventfd_read`). An app's `fclose` or `freopen` of a standard stream
    leaves the process's own open. `hsearch` (macOS's `hdestroy` frees the app's keys), `popen` and `fopen` with "e"
    (macOS refuses it, or ignores it), `get_crc_table` (64-bit entries there), `strchrnul` (macOS 15.4), `syslog` on Linux.
  - *Locale* (`bionic_wchar.c`, both hosts): the process's is the user's. In a UTF-8 one macOS's `isalpha(0xe9)` and
    `isspace(0xa0)` are true for a byte, in "C" its `towupper` and `wcwidth` know ASCII only; `strcoll`, `glob` and `strftime`
    sort and name days in the user's language. Byte classes are ASCII here, wide ones Unicode's, the order `strcmp`'s, the
    names English, and the `*_l` functions ignore their locale, as bionic's do (glibc's crash on `LC_GLOBAL_LOCALE`).
    `MB_CUR_MAX` is 4. Not done: `%ls` and `%s` of the wide formats on Linux.
  - *Static mutex initialisers on x86_64 Linux*: `PTHREAD_RECURSIVE_MUTEX_INITIALIZER_NP` has the type in glibc's lock
    word, so the first lock waited for ever. `host_mutex` (`bionic_linux.c`) moves it to where glibc has it.
  - *A stub's answer*: `sbrk` and `shmat` fail with `(void *)-1`, not NULL (`gen-ndk-returns.py`).
  - *Cost*: the binary search stands in for dlsym's walk of every loaded image for a name nobody has: all of libluanti's
    757 imports take 1.0 ms against 1.7, libmpv's 574 0.65 against 1.45, and libwebrtc's 238 the same as before (0.2).
  - *Corpus* (16 apps, December 2026): the names bound before and refused now are `ANativeWindow_*` (9 apps link it),
    `setitimer` (Luanti's Lua profiler: its signal would end the process, no handler being installed) and `__libc_init` (WireGuard's
    command-line programs). Each app's 12 s on the Mac ended as before.
  - *Not done*: `glob` with `GLOB_ALTDIRFUNC` on the Mac (the app's `readdir` gives Android's structs: it fails with ENOSYS); `%Lf` of an x86_64 app prints
    the x87's number on Linux; the rest of the long double functions on the Mac (`sqrtl`, `fmodl`, ...) and x86_64 Linux are refused.
- **Flutter, what is left** (`scripts/so-imports.py` on the four corpus apps, December 2026, less what the loader
  binds): `ANativeWindow_*` (flutter.md, track B). EGL and GLES are `egl_angle.c`'s and `gles_procs.c`'s (below), and
  `elf_load` no longer refuses `libflutter.so` (issue 845: it did while Impeller crashed on the EGL stubs' NULL config).
  Other missing imports include
  `inotify_init1`, `inotify_add_watch`, `inotify_rm_watch` (Dart's `FileSystemEntity.watch`);
  in some apps also `__poll_chk`, `sched_getcpu` and `libvulkan.so`'s
  `vk*` (tu-expense's llama.cpp libraries). Android's font files for Skia (`/system/etc/fonts.xml`) are C2.
- `elfloader.c` logs, once per library as it loads, the imports nothing implements (neither another loaded library,
  the shim nor a `host-same` row of the census): `[apksim] lib/arm64-v8a/NAME.so: N imports have no implementation: a, b, c` (names
  counted once each, the list cut at ~400 characters with `(list cut)`, weak imports left out), and after it those the
  host has but not as Android's, with the switch that binds them. Before (issue 523) the
  line named the symbol only, without its library, and every relocation of it. Of the test app's fixtures only
  `libmissingfixture.so` prints one.
- `bionic_common.c` (Mac and Linux) `missing_stub`: the stub each such import gets. A call logs `native code called
  unsupported function: NAME` (the first 20 of a name) and fails as that function does: 0 for one returning a pointer,
  a handle, an unsigned value, a bool or a GL or EGL value, 38 (ENOSYS) for `pthread_*`, `posix_*` and others that
  return an error number, 0.0 in d0 for all, else -1 with errno ENOSYS; a variable (`SL_IID_*`, `AMEDIAFORMAT_KEY_*`)
  reads as NULL. The kinds are `native/ndk_returns.h`, a sorted table `scripts/gen-ndk-returns.py` makes from the NDK's
  headers and stub libraries (rerun it for a new NDK; names whose failure is the default are not in it, and an
  undeclared `gl*`/`egl*` name is 0). Stubs also zero what callers read unasked: one value of `glGetIntegerv` and its kin, the
  names of `glGen*`, `eglInitialize`'s version, `eglChooseConfig`'s count (`outs`). `eglGetError` is EGL_NOT_INITIALIZED
  once after a failed EGL stub, then EGL_SUCCESS, so a loop until EGL_SUCCESS ends. One slot per name, 512 for the process; names past them
  share a stub per kind that still logs, without the name or the zeroing. Before, every stub returned -1 (a pointer an
  app read through: issue 897, `glGetStringi` then `strlen`; a `while (glGetError())` without end), each importing
  library took a slot of its own, and past 512 the import was NULL. Checks: `scripts/native-stubs-check.py` (the
  library loaded in Python; first in `native-loader-check.sh`), `missingfixture.c` / `NativeLoaderTest.missingImportsFailAsTheFunctionDoes`.
- `dlopen` (`bionic_common.c`) fails for a library that is not there: NULL, with bionic's message in `dlerror`. In
  order: a loaded library of that base name; the APK's own; a handle for the NDK's public libraries (`is_system_lib`; by
  name, or under /system or /apex), whose `dlsym` finds the shim's and host's functions ahead of an app library's of the
  same name. `RTLD_NOLOAD` (4) loads nothing. Libraries nothing here implements a function of
  (`elf_system_lib`: Vulkan, AAudio, OpenSL ES, OpenMAX AL, NNAPI, media, camera2, AMidi, binder, ICU, sync) are NULL to dlopen, with a line on stderr, since an app that probes for one has another path, and still
  load as a DT_NEEDED, with stubs (the APK's own copy first). Before, every name gave a handle. EGL and GLES keep
  theirs (`egl_angle.c`). `libcfixture.c` `dlopen`,
  `unimplemented`.
- Structs and numbers that differ on the Mac, reached by name before (`bionic_sys.c`, `bionic_wchar.c`; `libcfixture.c`
  has guard bytes after each struct): `uname` (1280 bytes there, 390 here: Luanti 5.18.1 of the corpus ended with "stack
  corruption detected"; it gets further now and stops at EGL) answers as `adb shell uname -a`; `statfs`/`statvfs` and
  the f and 64 forms (2168 against 120, from the host's statfs, so through `devicepaths.c`); `gettimeofday` and
  `getrusage` (macOS's tv_usec is an int, so the upper half of Android's was garbage; ru_maxrss in kB); `tcgetattr` and
  `tcsetattr` (ENOTTY, as for any descriptor of an app; Linux too); `getrlimit`, `setrlimit`, `prlimit` (resource
  numbers, RLIM_INFINITY); `msync` (MS_SYNC is macOS's MS_KILLPAGES); the `*at` calls (AT_FDCWD, AT_REMOVEDIR and the
  other flags, UTIME_NOW and UTIME_OMIT); `sysconf`'s `_SC_PAGE_SIZE`, `_SC_OPEN_MAX`, `_SC_CHILD_MAX`. The multibyte functions (`mbrtowc` and the rest, also `<uchar.h>`) are apksim's own
  on both hosts, always UTF-8: macOS's mbstate_t is 128 bytes against 8, and both hosts convert by the process's locale.
  `kill`, `raise` and `pthread_kill` translate signal numbers (SIGUSR1 was SIGBUS); one the app has a handler for is
  dropped, since handlers are never installed (but SIGSEGV's and SIGBUS's in a library like Go's, below), unless it is a fatal one. `tgkill` does the same on Linux; on the Mac,
  which has no thread for a Linux tid, it checks the number and sends nothing, so a library that ends the process this
  way runs on. `sigaltstack` keeps what the library sets and
  changes nothing: the thread's stack is the JVM's (issue 876). Not done: `sigwait` (refused: the census), and
  `android.system.Os.uname()` (null: no shadow).
- Variadic functions on the Mac: every one the NDK declares, and every one taking a `va_list`, has an entry in
  `bionic.c` (`dprintf`, `asprintf`, the wide printf and scanf families, `err.h`, `execl*`, zlib's `gzprintf`, the log
  buffers), else it would be libSystem's, which reads its arguments from the stack. `scripts/native-census.py`
  (CI quick check) fails when one that `scripts/ndk-variadics.tsv` names is `host-same` on the Mac; `clone`, `error` and
  `error_at_line` are `missing`, macOS has none. Wide formats go through UTF-8 (`a_format`'s `wide`), strings are formatted by apksim (`%ls` by the host's locale
  ended in a negative length, `%.*s` read up to the NUL), and `fprintf` has no 4 KB limit any more. `ptrace` is 0 for PTRACE_TRACEME (macOS's 0 is PT_TRACE_ME, which
  stops the process at signals) and EPERM otherwise; on Linux PTRACE_TRACEME is 0 too, in the app's process only (the
  launcher would be its tracer and the first signal would stop it), and the rest is the kernel's. `%ls` of other than ASCII on Linux is glibc's, by the process's locale.
- `alooper.c` (Mac and Linux): the NDK's `ALooper_*` (prepare, forThread, acquire, release, addFd, removeFd,
  pollOnce, pollAll, wake), which native SDKs run their event loops on (issue 477: Mapbox's common library ended the
  app at `ALooper_prepare`). Watched fds are polled with poll(2), level-triggered as epoll is, with Android's
  `Looper::pollOnce` results: idents for fds without a callback (`ALOOPER_PREPARE_ALLOW_NON_CALLBACKS`), callbacks
  unregistered when they return 0, `ALOOPER_POLL_WAKE` for `ALooper_wake`, and an fd added from another thread
  watched at once. A thread with a Java Looper (the main thread, a HandlerThread) gets one backed by it, found by
  `forThread` without `prepare`, as on a device: an `apksim-alooper` thread polls its fds and posts an asynchronous
  message to that Looper (`NativeLoopers`) that runs the ready callbacks there, then waits for it before polling
  again (a message a test reset dropped is posted again after a second; a looper that quit stops its watcher). An fd
  closed without `removeFd` is forgotten, as epoll forgets it. `ALooper_pollOnce` on a Java-backed looper's own
  thread also works, beside the watcher (unusual on a device). Not done: `ALooper_addFd` of an epoll fd,
  `AChoreographer`, `AInputQueue`. `NativeLoaderTest`'s looper tests check a native thread (timerfd, idents, wake),
  the main thread and a HandlerThread.
- JNA and libffi (PR 830; an app using JNA with Rust UniFFI and SQLCipher reaches its welcome screen): JNA picks its
  library from `System.getProperty`, so the translator sends app code's calls of it from `com.sun.jna.*` classes to
  `AppProperties` (`os.name` Linux, `os.arch` aarch64 or x86_64 for the APK's ABI, `java.vm.name` Dalvik, and others
  as a device reports them), and `Platform.isAndroid()` loads the APK's `libjnidispatch.so`; other app code
  (Objenesis, Mockito) keeps the host's values. `ElfLoader`'s demangling finds an overload's `__` separator from the
  right and skips `__0`/`__1`/`__2` (a method name starting with an escaped character:
  `Java_com_sun_jna_Native__1getPointer` is `Native._getPointer`). On the Mac, `bionic.c`'s `mmap` gives an RWX anonymous
  mapping as `bionic_jit.c` does (below; libffi then keeps its closures there, and falls back to dual-mapped ones only
  if that table is full, when the answer is EACCES as on Linux with SELinux), and gives libffi's dual mapping (an RX then an RW `MAP_SHARED` mapping of one unlinked temporary file,
  which macOS refuses RX) an anonymous RW region with an RX alias made by `mach_vm_remap`, handed out as the RW half
  when that mapping is asked for (at most 64 RX halves waiting for theirs). Checked with JNA 5.17's callbacks (native
  calling Java through a libffi closure): libc's `qsort` with a `Callback` comparator, interface-mapped and
  direct-mapped (`Native.register`), 1,000 ints sorted with 9,527 calls back, then 200 more sorts each with a closure of
  its own, on the Mac (a scratch app, not in the repo). `elfloader.c` redirects NDK compiler-rt's
  `__aarch64_sync_cache_range` and `__clear_cache` to `sys_icache_invalidate`: they read `CTR_EL0`, which macOS traps
  at EL0 (SIGILL after libffi writes a trampoline).
- `crashnotes.c` (Mac and Linux): what a native crash's summary says besides the signal: a library's unimplemented
  imports, the last of them called, and on macOS the line for a library's own system call (host.md "Fatal signals").
- `jnigraphics.c` (Mac and Linux): libjnigraphics' `AndroidBitmap_*` for ELF code, through `NativeBitmaps` (see "Video").
- `nativewindow.c` (Mac and Linux): libandroid's `ANativeWindow_*` for ELF code, over a queue of three buffers per
  Surface (the contract is `native/nativewindow.h`; flutter.md "Surfaces: phase 1", rendering.md "SurfaceViews'
  frames"). Asked first in `bionic_lookup` on both hosts; on Linux a window's buffers are memory (B, G, R, A) and are
  composed only into captures (there is no window). Its `AHardwareBuffer_*` (`allocate`, `acquire`, `release`,
  `describe`, `getId`, `isSupported`, `lock`, `lockAndGetInfo`, `lockPlanes`, `unlock`, `fromHardwareBuffer`,
  `toHardwareBuffer`) are `shim`, in `ahb_lookup`; the rest stay `missing`. A buffer's memory is what the app locks (its own format; the stride is a multiple of 16 pixels, as a device's rows are not the
  width), and unlock after a write converts it into an IOSurface of the same size. The Java `HardwareBuffer` of a buffer is tied to it by
  `mNativeObject` (Robolectric's HardwareBuffer has no memory of its own): `toHardwareBuffer` makes one with `HardwareBuffer.create`,
  `fromHardwareBuffer` makes a buffer for one it does not know, and each holds a reference until the Java object is closed
  (`ShadowSimHardwareBuffer`) or collected. `NativeWindows` calls (`openWindow`, `post`, ...) bind the class's methods for native code
  themselves, so that Java code asking for a window needs no ELF library loaded.
- `egl_angle.c` and `gles_procs.c` (Mac and Linux; `egl_lookup`): libEGL and libGLESv2/v3 for ELF code over ANGLE's
  Metal display (Mesa's on Linux), shared with `dev.apksim.gl`: one library, one display, one lock on the Mac. Window
  surfaces are pbuffers copied into the window's buffers at each swap. `gles_procs.c` is generated
  (`scripts/gen-gles-procs.py`, from an NDK's headers: rerun it for a new NDK); its `gles_ext_proc` (the `gl2ext.h`
  functions) is for `eglGetProcAddress` only and outside the census. rendering.md "GLES", flutter.md track A.
- `atrace.c` (Mac and Linux): libandroid's `<android/trace.h>` (`ATrace_isEnabled`, `ATrace_beginSection`, `ATrace_endSection`, `ATrace_beginAsyncSection`, `ATrace_endAsyncSection`, `ATrace_setCounter`), through `NativeTrace` into `PerfettoTracer`; `ATrace_isEnabled` is a single atomic load when tracing is off.
- `sensors.c` (Mac and Linux): libandroid's `<android/sensor.h>` (`ASensorManager_*`, `ASensorEventQueue_*`,
  `ASensor_*`), over the sensors `SensorManager` lists (control-commands.md `sensor`). Before, all were missing, and
  Play services' `libinertial-anchor-jni.so`, which gets the manager by `dlsym`, said it had no sensors: its Java caller
  threw "Device is not supported" on a background thread and Play services ended its process. A queue is a datagram
  socket pair, one 104-byte `ASensorEvent` a datagram, its read end added to the queue's ALooper (so `pollOnce` idents
  and callbacks work as for any fd, on a native thread's looper or a Java thread's; an fd a Java looper refuses, with no
  callback, still leaves a queue to poll with `getEvents`, as libandroid's), room for a few hundred events (how many is
  the OS's accounting), later ones dropped while unread. `dev.apksim.NativeSensors` is one `SensorEventListener` per
  queue on a thread of its own (`apksim-sensors`), so values, rates, permissions, `sensor` commands and `--sensor` are
  those of Java code. The 200 Hz limit is Java's too (`Sensors.cappedUs`): on the accelerometer, gyroscope and
  magnetometer, uncalibrated ones too, without `HIGH_SAMPLING_RATE_SENSORS` on target 31+, `-EPERM` for a debuggable
  app and 200 Hz for another. `enableSensor` is always 200 ms; `setEventRate` changes the period of the registration
  it has, so timestamps keep rising. As libandroid's: `hasEvents` answers -1, not 0, with nothing to read, and the
  `ASensor_*` readers answer their invalid values for a NULL sensor. Timestamps are those of Java's `SensorEvent`
  (`SystemClock.elapsedRealtimeNanos`, the simulated clock), so native code reading `CLOCK_BOOTTIME` sees another origin.
  Not done: direct channels (`isDirectChannelTypeSupported` is false, creating one fails), dynamic sensors (none),
  batching and FIFOs (the latency is only checked), additional-info events (none are sent), and no comparison with an
  emulator. Checked by `loaderfixture.c` `sensor*` / the `NativeLoaderTest` tests named for native sensors, and by Play
  services' library itself in a scratch app (not in the repo): it reports the device supported and computes poses.

## Libraries that make their own system calls

Go's runtime (WireGuard's `libwg-go.so`, gomobile's `libgojni.so`) does without the C library: it makes Linux system calls
with `svc #0` and keeps its current goroutine at `[TPIDR_EL0 + 16]` (bionic's TLS_SLOT_APP). Neither is an import, so the
shim never saw them. `native/rawsyscalls.c` rewrites both as a library loads that has an `svc #0` in its code (arm64
only), Go's or not (a crash reporter with system calls of its own, say); other libraries load as before.

What was traced (wireguard and syncup of the corpus, at 94dcb265). WireGuard did not hang, it crashed, one cause behind another:
- SIGBUS at its first store to the thread block, the read-only page every `mrs xN, tpidr_el0` got; then SIGSYS at the
  first of 40 `svc #0`. `setresuid` and `setresgid`, the imports it lacks, were not reached.
- Go asks `/proc/self/auxv` for the page size and, without one, tries `mincore` on unaligned addresses until one is
  accepted. macOS accepts any, so it took 4 KB and its `mmap`s were refused ("cannot map pages in arena address space").
- gomobile `dup3`s a pipe over 1 and 2 and logs what it reads there. The log here *is* 2: the pipe filled itself and the
  main thread waited in `write` for ever (syncup, on both hosts).
- Go recovers from a nil dereference through its SIGSEGV handler (`fmt` prints `<nil>` that way); HotSpot's took the fault
  and ended the process (syncup).

How it works:
- Each site becomes a branch to a thunk of its own (20 instructions) on pages after the image, so nothing is written
  once it is executable. `mrs` gives this thread's block, made at its first use (`raw_first_use`), with the stack guard in
  its slot; the module's TLSDESC offsets count from it. The block is found through a pthread key on the Mac (its value is at
  the thread pointer; asked at start, not assumed) and through `librawslot.so` on Linux (`native/linux/rawslot.c`: one
  initial-exec pointer; in `libelfloader.so`, with its 9 KB of thread buffers, it kept that library from loading in some
  apps, "cannot allocate memory in static TLS block").
- On the Mac `svc` saves every register, as the kernel does, and runs `linux_syscall` on a 128 KB stack of the thread's (a goroutine's
  has a few hundred bytes left). `linux_syscall` maps arm64 Linux's numbers to the shim's functions (`calls[]`), so a raw `openat`
  and an imported one are the same code; results are negative error numbers and errno is not touched. An unknown number
  is said once and gets ENOSYS. bionic's `syscall()` goes the same way now, which had five numbers before.
- On Linux the kernel answers, but for `dup3` over 1 or 2 in this process (`raw_dup3`; a child Go clones does get it).
- `dup2`/`dup3` over 1 or 2 are answered and not done, whoever asks (`bionic_keeps_output`, both hosts).
- `setresuid`/`setresgid` (and raw) take -1 or the app's own id for each, and give EPERM for another, as the kernel does
  for a process without privileges; the host's ids are never changed. `getresuid`/`getresgid`, `setfsuid`/`setfsgid`, `dup3` and a `mincore` that
  refuses unaligned addresses are the shim's too; `/proc/self/auxv` has the page size, 16384.
- A SIGSEGV or SIGBUS handler such a library sets (Mac) goes in front of HotSpot's: it is called only for a fault whose pc is in that library,
  on the stack it gave `sigaltstack`, with Linux's siginfo and context, whose registers are put back. Every other fault
  goes to HotSpot, and nothing is installed until a library asks. On Linux Go's `rt_sigaction` reaches the kernel: its
  handler is the process's, in front of HotSpot's, and passes on what is not Go's, as it does on a device with ART's.
- `exit_group` (Go's `os.Exit(N)`) on the Mac prints `[apksim] exit N: native code ended the process ...` and ends at
  once, without the JVM's shutdown.

Checked by `rawfixture.c` / `NativeLoaderTest` (`setresuid...`, `aSystemCall...`, `everyThread...`, `raw...`, `loggingGoesOn...`,
`aFault...`): the first eight failed on 94dcb265's library, all nine pass on the Mac; in the arm64 and amd64 images all but the fault one, skipped there. Not compared with a device or an emulator yet.
WireGuard draws its first frame and names its Go backend's version in Settings, on the Mac and in the arm64 image; syncup runs its
daemon on the Mac. In the image its screen shows an error: a raw `openat("/storage/emulated/0/...")` reaches the kernel without
`devicepaths.c`, which only the C library's calls go through. Reading a 25 MB library's code for sites takes under 2 ms once in
memory, and loading read all of it before too (for `mrs`).

Not done: a WireGuard tunnel was not brought up (`VpnService`). On the Mac: Go's SIGURG preemption (a goroutine that loops without
calls is not interrupted) and its profiler's timers; child processes (`clone` is ENOSYS) and a raw thread `exit`; futex
operations other than WAIT and WAKE; inotify, recvmmsg, netlink (Go lists no network interfaces, as on Android 11 and
later); a bad pointer is a crash where the kernel says EFAULT. `svc` with another number than 0, or in code made at run time, still ends with
SIGSYS (host.md "Fatal signals"; `gaps-fixture`). A 4 KB-aligned library of this kind under `--move-shared-data` was not tried. On x86_64 Linux nothing is rewritten: Go's slot there (`fs:0x10`) is glibc's.

## What a device answers

`getauxval` and `/proc/self/auxv` answer one auxiliary vector (`bionic.c` `AUXV`): the 16 KB page, `AT_HWCAP` of every
Apple Silicon Mac (FP, ASIMD, AES, PMULL, SHA1, SHA2, CRC32, atomics, RDM and the rest; not CPUID, whose registers EL0
cannot read here), 100 clock ticks, not secure. Before, `getauxval` answered 0 to all but the page size, so a library
that picks its NEON or crypto paths by `AT_HWCAP` took a CPU without them, which no arm64 device is
(`NativeLoaderTest.auxiliaryVectorIsADevices`). An IFUNC resolver gets them as bionic passes them (`elfloader.c`
`resolve_ifunc`): arm64's `AT_HWCAP | _IFUNC_ARG_HWCAP` and the `__ifunc_arg_t`. A library's relocations that need a
resolver of its own are applied once its code is executable, before its initializers (`apply_ifuncs`): an IRELATIVE
resolver was called while the library was not executable yet, which ended the process (SIGBUS), and an exported IFUNC
symbol was bound to the resolver in place of its function (`NativeLoaderTest.ifuncResolversGetTheHardwareCapabilities`).
`/proc/cpuinfo` and `/proc/self/statm`: storage-and-device.md
"`/proc` on the Mac".

## System properties

`__system_property_get`, `_find`, `_read` and `_read_callback` (`bionic_common.c`, both hosts) answer what
`android.os.SystemProperties` answers the app's Java code: ElfLoader gives the shim the framework's properties (Robolectric's
build.prop with apksim's overrides, such as the ABIs) before each library loads. The ABIs are overridden before the
app's Application class is initialized (`DeviceIdentity.beforeApplication`): a library loaded in its static initializer
keeps what it reads there. Before, no property had a value, so a
library read `""` for `ro.build.version.sdk` while Java read `37`, which no device does. The values are the framework's:
`ro.product.model` is `robolectric` in both (`--build MODEL=...` changes `Build.MODEL`, not the property, as before).
`NativeLoaderTest.systemPropertiesFindAndReadBack` checks the API level and the ABI through each reader. Not done:
`SystemProperties.set` after the last library loaded does not reach native code; `__system_property_foreach`, `_serial`,
`_wait` and `_find_nth` are missing imports, as before.

## What an app asks

`APKSIM_QUERY_TRACE=1` prints what the app asks of the device, one line each on stderr, for finding where an answer
differs from a device's: run the app with it, then ask the device the same with `adb shell`. It launches cold (a
standby's JVM does not take the launch's environment), and nothing of it runs without the variable.
`scripts/native-trace-check.sh` (in `native-loader-check.sh`) checks a line of each main kind on the test app and that
none is printed without it. **Do not share the output as it is:** nothing is masked, so it holds the strings the app
passes through JNI (300 characters of each: tokens and passwords among them), environment values, the addresses it
connects to, the commands it runs, and paths of the host, with the user's name.

- The APK's own libraries (`native/nativetrace.c`): `[apksim] query-trace libfoo.so+0x1a2b stat("/system/bin/su") = -1
  errno=2`, errno in Android's numbers. Files and folders (open, fopen, stat, access, readlink, realpath, opendir,
  statfs, inotify), system properties, environment variables, dlopen/dlsym/dladdr/dl_iterate_phdr, commands and
  processes (exec, popen, system, posix_spawn, fork), ptrace, prctl, getauxval, uname, signals sent, exit and abort,
  connections and name lookups, the library's own system calls (rawsyscalls.c; not closes, reads, writes, futexes,
  clocks or sleeps), and through JNI FindClass, member lookups and strings both ways. Only calls from ELF code. A system
  call's offset is the instruction after the library's `svc`, as a libc call's is the one after the call.
  `bionic_lookup` wraps the shim's function for a traced name, and the JNI table is wrapped where it is installed (both
  hosts).
- Java (`QueryTrace`): `[apksim] query-trace java ...` for the package manager's getPackageInfo, getInstalledPackages,
  getInstallSourceInfo, getInstallerPackageName and hasSigningCertificate with their answers (the framework's and
  apksim's own calls among them), and each system path (/proc, /sys, /system, /dev, /data/local...) the app's code
  makes a File, FileInputStream or FileReader of (`SysFiles.map`; not Paths.get or `File(parent, child)`).

Not done, so no line does not mean the app did not ask: `execl`, `execlp` and `execle` (variadic); a Linux build's own
`svc`, which goes to the kernel; what is read from a file once it is open; Build fields (static reads), system
properties read from Java and the other services.

## Checking an APK before launch

`scripts/compat.py` estimates HostOs.apkAbi from Python's machine architecture (a translated Python may
differ from the JVM). `so-imports.py` reads the loader's `is_system_lib` list from elfloader.c. Every other
DT_NEEDED name must appear in this ABI's directory or the referring library cannot load. The scanner
also shares the import check with `corpus.py`, and reads the shim's names by following `bionic_lookup` to the
`*_lookup` functions it asks and the tables they walk (a new table or lookup needs no change there). An APK library's definitions count even if it might load
later. Missing functions are partial findings because the loader can substitute stubs until called. The
512 stub slots are process-wide, one per name (later names share stubs), and the scan cannot predict their use. Weak imports may stay null.
Strong imports need another library, a shim entry or a `host-same` row of scripts/native-census.tsv: what the loader binds,
whatever machine the scan runs on. Never load the APK's libraries. Desktop GL exports cannot supply Android GL: EGL and
GLES 2/3 are the shim's own (`egl_lookup`). The scanner checks PT_LOAD alignment and also mirrors
`code_page_conflict` for a 16 KB host, including the GNU RELRO exception. Only overlapping writable data
outside RELRO needs the move on Mac. The test app has both cases in loader-fixture. The scan cannot predict whether
rewriting a particular reference will succeed or whether a missing import will be called.

## Rules
- macOS (16 KB pages) never makes a page writable and executable at once: `mprotect`/`mmap` refuse RWX, and MAP_JIT
  memory is writable or executable per thread, never both (checked: a thread executing a MAP_JIT page it may write
  faults). A 4 KB-aligned `.so` (an NDK before r27) has 16 KB pages holding the end of its code and what lld put
  after it, RELRO first: `elfloader.c` makes such pages read+execute once relocated, which a device's linker does to
  RELRO anyway. Writable `.data`/`.bss` on a page with code (`code_page_conflict`: a RELRO under ~12 KB, as in
  libevent's in a Flipper debug build, or `-z norelro`) is refused by default before anything is mapped: a catchable
  UnsatisfiedLinkError naming the APK entry, the rebuild (16 KB pages) and the switch. `--move-shared-data`
  (`-Dapksim.moveSharedData`, warm launches too; ElfLoader hands it to the native side before each load) moves it
  instead (`plan_data_move`): from its 4 KB page to the end of the image, the file's bytes are copied to pages after
  the image, a multiple of 16 KB on, so low 12 bits stay; the code's adrp (and adr/ldr-literal, if still within 1 MB)
  of moved pages is repointed (`patch_moved_refs`, executable sections only); relocations, symbol lookups and the
  dynamic section go through `at()`; dl_iterate_phdr's view follows the move (program headers, the dynamic section's
  address entries, moved symbols' st_value, then read as they are: `symbols_moved`); .eh_frame's PC-relative
  personality and LSDA pointers and each LSDA's type-table entries (typed catches) are repointed (`move_eh_frame`,
  `move_lsda`). What cannot be repointed (code after the moved data, an adr/ldr out of reach, an unwind pointer it
  cannot rewrite) refuses the library; a failed load gives its range back. A line on stderr names each moved library.
  Opt-in only because references with no relocation and no recognisable instruction cannot all be found: clang's
  relative lookup tables (offsets from a table in .rodata to globals), other link-time offsets in data, address
  differences folded into immediates, a one-past-the-end pointer at the moved boundary, data words in code that look
  like adrp. Each review of the move found another class. `--skip-library NAME` makes the app's
  `System.loadLibrary(NAME)` throw without trying (`ElfLoader.skipped`; not DT_NEEDED or dlopen). Every loader error
  names the library's APK entry (`lib/arm64-v8a/NAME.so`) (issue 137).
- A `.so`'s code and read-only data pages are mapped from the extracted file (`elfloader.c` `load_segment`), not
  copied, so pages nothing patches stay clean (a large app's WebRTC library: 6.1 of 10.9 MB). macOS refuses
  `mmap(PROT_EXEC)` of a file but allows `mprotect` to read+execute of a private file mapping; if refused, the range is
  copied as before. Both hosts, as a device's linker for whole pages: `madvise(MADV_DONTNEED)` on a file's pages gives its bytes back
  at the next read, on anonymous memory zeros (Linux; macOS's leaves them). The partial pages at a segment's two ends
  are still copied (a device maps them too), so a range given back over one of them reads zeros there; no case was found.
  `libcfixture.c` `rodataMadvise` / `NativeLoaderTest.readOnlyDataSurvivesMadviseDontNeed` (128 KB of read-only data,
  its whole pages given back, every word read again; only Linux zeroed them when they were copied). Flutter's engine gives back a Dart
  snapshot's pages once the VM has read it (libapp.so's isolate snapshot data; in a debug build the snapshot inside
  libflutter.so) and the VM reads them again later: with the pages copied, the Linux image read zeros there (a profile
  build's SIGSEGV in a binary search of an empty instructions table, a debug build's "Unexpected tag 0" in kernel
  reading, each wherever the VM first read a given page again; flutter.md "D"). Never rewrite an extracted `.so` in
  place (ElfLoader renames a new file over it).
- Nothing may change the process locale once the JVM runs threads: macOS's `setlocale` swaps the global locale under
  any thread in `vsnprintf` (a JIT compiler thread crashed in `localeconv_l` while a standby booted, under load). The
  launcher sets `LC_NUMERIC=en_US.UTF-8` on macOS, the value libandroid_runtime's `JNI_OnLoad` sets, so its
  `setlocale` changes nothing. Check new native libraries for `setlocale` imports (`nm -u`).
