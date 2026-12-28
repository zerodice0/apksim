package dev.apksim.composeapp

import android.graphics.SurfaceTexture
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith

/**
 * The native loader fixture (testapks/loader-fixture/loaderfixture.c): the stack guard read through the thread
 * pointer, thread-local variables on several threads, barriers, mutexes and condition variables at 4 mod 8, thread attributes
 * and setjmp/longjmp and zlib (imported from libz.so), as Android code uses them. Each passes on a device; on the Mac and in both Linux images (arm64
 * and x86_64) they check the loader and the bionic shims. A broken stack guard aborts the process instead of failing.
 */
@RunWith(AndroidJUnit4::class)
class NativeLoaderTest {
  // A broken barrier, wait or join would hang: the watchdog then ends the process and instrument.py runs the rest.
  @get:Rule val timeout: Timeout = Timeout.seconds(60)

  // A library loaded first as another's dependency, then by the app: ART runs its JNI_OnLoad then (fbjni under React
  // Native's SoLoader registers its natives there). apksim ran it only for a library not loaded before.
  @Test fun jniOnLoadRunsForALibraryFirstLoadedAsADependency() {
    OnLoadFixture.loadParentThenChild()
    assertEquals(42, OnLoadFixture.childValue())
    assertEquals(43, OnLoadFixture.parentValue())
  }

  // dlsym(RTLD_NEXT) from an interposer (a library defining __cxa_throw or getpagesize that forwards to the real one):
  // the next definition, never the caller's own (issue 875: apksim's returned it, and the call recursed until the
  // stack overflowed). In a dependency of the caller, in a dependency of that, in a library opened RTLD_GLOBAL after
  // the caller (the first of two, ahead of the dependency's), then in the C library.
  @Test fun rtldNextSkipsTheCallersOwnDefinition() {
    OnLoadFixture.loadParentThenChild()
    assertEquals(107, OnLoadFixture.rtldNext())
    assertEquals(213, OnLoadFixture.rtldNextDeep())
    assertEquals(123, OnLoadFixture.rtldNextChain())
    assertEquals(301, OnLoadFixture.rtldNextLater())
    assertEquals("ok", LoaderFixture.check("rtldNext"))
  }

  // SoLoader (React Native) makes a File of ApplicationInfo.nativeLibraryDir (apksim left it null: a
  // NullPointerException in Application.onCreate) and names libraries with System.mapLibraryName (the host's
  // libNAME.dylib here before). A library found there loads by path, as SoLoader loads it.
  @Test fun nativeLibraryDirAndLibraryNamesAreAndroids() {
    assertEquals("libonloadchild.so", System.mapLibraryName("onloadchild"))
    val dir = InstrumentationRegistry.getInstrumentation().targetContext.applicationInfo.nativeLibraryDir
    assertTrue("nativeLibraryDir is null", dir != null)
    // A device leaves the folder empty when the APK keeps its libraries uncompressed (extractNativeLibs false).
    val lib = java.io.File(dir, System.mapLibraryName("onloadchild"))
    if (lib.isFile) {
      System.load(lib.path)
      assertEquals(42, OnLoadFixture.childValue())
    }
  }

  // Only with `-e nativeStackOverflow java` or `native` (scripts/native-overflow-check.sh): native code that overflows
  // its stack, on a Java thread or on one the library started, ends the process, as on a device, and apksim must say so
  // ("native crash: stack overflow") rather than vanish with SIGILL (issue 876). Skipped otherwise: it ends the run.
  @Test fun nativeStackOverflowIsReported() {
    val where = InstrumentationRegistry.getArguments().getString("nativeStackOverflow")
    assumeTrue(where == "java" || where == "native")
    // Load the library here, so the worker's alternate stack can only come from the native-entry trampoline
    // (jt_common), not from System.loadLibrary on the worker.
    LoaderFixture.toString()
    val worker = Thread { LoaderFixture.overflowStack(where == "native") }
    worker.start()
    worker.join()
  }

  @Test fun nativeEntryRebuildsStackArguments() {
    assertEquals(-41, LoaderFixture.stackArgs(1, 2, 3, 4, 5, 6, -7, 8))
  }

  @Test fun tailCallFromNativeToClassLoader() {
    val app = LoaderFixture::class.java
    val loader = app.classLoader!!
    assertEquals(app, LoaderFixture.load(loader, app.name))
    assertThrows(ClassNotFoundException::class.java) { LoaderFixture.load(loader, "missing.NoSuchClass") }
    val custom = object : ClassLoader(loader) {
      override fun loadClass(name: String, resolve: Boolean): Class<*> =
        if (name == "my/alias") app else super.loadClass(name, resolve)
    }
    assertEquals(app, LoaderFixture.load(custom, "my/alias"))
    // What the custom loader leaves to its parent is found by slashed name and array descriptor too (Cronet's jni_zero).
    assertEquals(app, LoaderFixture.load(custom, app.name.replace('.', '/')))
    assertEquals(ByteArray::class.java, LoaderFixture.load(custom, "[B"))
    assertThrows(ClassNotFoundException::class.java) { LoaderFixture.load(custom, "missing/NoSuchClass") }
    assertEquals(String::class.java, LoaderFixture.load(loader, "java/lang/String"))
    assertEquals(ByteArray::class.java, LoaderFixture.load(loader, "[B"))
    assertEquals(Array<String>::class.java, LoaderFixture.load(loader, "[Ljava/lang/String;"))
  }

  @Test fun relocatedStringsOnNativeThread() = assertEquals("ok", LoaderFixture.check("table"))

  @Test fun stackGuardIsStableOnEveryThread() = assertEquals("ok", LoaderFixture.check("stackGuard"))

  @Test fun threadLocalsArePerThreadAndKeepRegisters() = assertEquals("ok", LoaderFixture.check("tls"))

  @Test fun mutexesWorkAtFourModEight() = assertEquals("ok", LoaderFixture.check("mutex"))

  @Test fun conditionVariablesWorkAtFourModEight() = assertEquals("ok", LoaderFixture.check("cond"))

  @Test fun threadAttributesReachTheThread() = assertEquals("ok", LoaderFixture.check("threadAttr"))

  @Test fun barriersCanBeReusedAndDestroyedAtOnce() = assertEquals("ok", LoaderFixture.check("barrier"))

  // Unnamed semaphores at 4 mod 8 (issue 848: macOS's sem_init fails, so sem_wait returned at once): a wait that
  // blocks until another thread posts, counts, trywait, timed waits on both clocks, and a semaphore as a mutex.
  @Test fun semaphoresBlockUntilPostedAtFourModEight() = assertEquals("ok", LoaderFixture.check("sem"))

  @Test fun setjmpStaysInsideItsBuffer() = assertEquals("ok", LoaderFixture.check("setjmp"))

  // The library imports zlib from libz.so: on Linux the JVM keeps its zlib private, so the loader must find the host's (issue 148).
  // AHardwareBuffer_allocate, describe, lock, unlock and the rest, found by dlsym: a buffer's pixels written with the CPU
  // read back, its stride at least its width, and the usage and lock rules of a device.
  @Test fun hardwareBuffersAreAllocatedLockedAndDescribed() = assertEquals("ok", LoaderFixture.check("hardwareBuffer"))

  @Test fun zlibRoundTripsThroughTheHostsLibz() = assertEquals("ok", LoaderFixture.check("zlib"))

  // timerfd: counts added up for a late reader, EAGAIN, disarm, EINVAL, 200 create/close cycles (issue 477).
  // The fixture reads twice in a row and wants nothing the second time; a 10 ms expiry that falls between the two reads
  // gives it one more count, on Linux too (macOS wakes sleeps and timers together, so about one run in 50).
  @Test fun timerfdCountsLikeLinux() {
    val between = "a second read at once gave 8 "
    val result = (1..3).firstNotNullOfOrNull { LoaderFixture.check("timerfd").takeUnless { it.startsWith(between) } }
    assertEquals("ok", result)
  }

  // setpriority on a thread of the process succeeds, as on a device (Flutter's engine logs a failure otherwise).
  @Test fun setpriorityOnOwnThreadsSucceeds() = assertEquals("ok", LoaderFixture.check("priority"))

  // What Dart's event handler and Rust's mio need first (every Flutter app aborted at pipe2): pipe2's flags, eventfd's
  // counter, epoll level-triggered, edge-triggered and one-shot, and the API-26 system property calls.
  @Test fun pipe2TakesLinuxFlags() = assertEquals("ok", LoaderFixture.check("pipe2"))

  @Test fun eventfdCountsLikeLinux() = assertEquals("ok", LoaderFixture.check("eventfd"))

  @Test fun epollLevelEdgeAndOneShot() = assertEquals("ok", LoaderFixture.check("epoll"))

  // Read-write-execute memory, as Dart's JIT in a Flutter debug build maps its code (macOS refused it): written, run,
  // rewritten on another thread, made read-execute and read-write-execute again, also 20,000 times while another
  // thread keeps running it.
  @Test fun readWriteExecuteMemoryRunsWhatIsWrittenThere() = assertEquals("ok", LoaderFixture.check("jitRwx"))

  // A fault the handler for those pages (in front of the JVM's once such memory is mapped) has no part in stays the
  // JVM's, also where the page's protection allows the access: a write to a mapped file cut shorter is SIGBUS, which
  // HotSpot turns into an InternalError. The handler once let such a write go again forever. A device's ART ends the
  // process instead, so the Mac only.
  @Test fun aFaultThePagesProtectionAllowsStillReachesTheJvm() {
    assumeTrue(mac)
    assertEquals("ok", LoaderFixture.check("jitRwx"))
    val file = java.io.File.createTempFile("cut", null, InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
    var thrown: Throwable? = null
    val writer = Thread {
      java.io.RandomAccessFile(file, "rw").use { raf ->
        raf.setLength(32768)
        val buffer = raf.channel.map(java.nio.channels.FileChannel.MapMode.READ_WRITE, 0, 32768)
        raf.setLength(0)
        thrown = runCatching { buffer.put(0, 1) }.exceptionOrNull()
      }
    }
    writer.isDaemon = true
    writer.start()
    writer.join(10_000)
    file.delete()
    assertTrue("the write still faulting after 10 s", !writer.isAlive)
    assertTrue("$thrown", thrown is InternalError)
  }

  @Test fun systemPropertiesFindAndReadBack() = assertEquals("ok", LoaderFixture.check("properties"))

  // __openat_2, lseek64, malloc_usable_size: bionic names macOS lacks, which Dart's file code calls next.
  @Test fun bionicOnlyLibcNamesWork() = assertEquals("ok", LoaderFixture.check("libcNames"))

  // ioctl(FIOCLEX/FIONCLEX) with a stale pointer in the unused third argument (libuv's uv__cloexec): the shim read
  // through it and crashed (issue 829). FIONBIO, FIONREAD and an unhandled request's ENOTTY beside them.
  @Test fun ioctlCloexecIgnoresItsThirdArgument() = assertEquals("ok", LoaderFixture.check("ioctl"))

  // Bionic-only imports that were missing (issue 829): __fgets_chk, __fread_chk, __pread_chk, __pwrite_chk,
  // __readlink_chk, __strncpy_chk2, __get_h_errno, ATrace_beginSection/endSection.
  @Test fun bionicFortifyHErrnoAndATraceWork() = assertEquals(
    "ok",
    LoaderFixture.bionicExtras(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.path),
  )

  // Bionic's structs, constants and variadic functions against the host's (libcfixture.c), each struct with guard bytes
  // after it: macOS's statfs, utsname, termios and mbstate_t are larger and overran the caller's, and its msync,
  // unlinkat, signal and rlimit numbers differ.
  private fun libc(name: String) =
    LoaderFixture.checkLibc(name, InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.path)

  // A library's read-only data keeps its bytes after madvise(MADV_DONTNEED) on its pages, as a device's file-backed
  // mapping does (the Dart VM gives back its snapshot's pages so and reads them again).
  @Test fun readOnlyDataSurvivesMadviseDontNeed() = assertEquals("ok", libc("rodataMadvise"))

  @Test fun unameIsLinux() = assertEquals("ok", libc("uname"))

  @Test fun statfsAndStatvfsStayInsideTheirStructs() = assertEquals("ok", libc("statfs"))

  @Test fun timevalsAndRusageAreLinuxs() = assertEquals("ok", libc("times"))

  @Test fun tcgetattrStaysInsideTermios() = assertEquals("ok", libc("termios"))

  @Test fun sigaltstackReportsWhatWasSet() = assertEquals("ok", libc("sigaltstack"))

  @Test fun resourceLimitsHaveLinuxNumbers() = assertEquals("ok", libc("rlimits"))

  @Test fun multibyteConversionsStayInsideMbstate() = assertEquals("ok", libc("multibyte"))

  @Test fun fileFlagsAreLinuxs() = assertEquals("ok", libc("files"))

  @Test fun signalNumbersAreLinuxs() = assertEquals("ok", libc("signals"))

  @Test fun variadicFunctionsReadTheirArguments() = assertEquals("ok", libc("variadics"))

  // On Linux printf's wide conversions are glibc's, by the process's locale ("C" in the image).
  @Test fun wideTextIsUtf8InFormats() {
    assumeTrue(mac)
    assertEquals("ok", libc("wideText"))
  }

  // inotify, as Dart's FileSystemEntity.watch uses it (every Flutter engine imports it; macOS has none): a folder's
  // created, written, renamed and deleted files by name, a removed folder's IN_DELETE_SELF and IN_IGNORED, whole events
  // per read, FIONREAD, epoll and IN_IGNORED.
  @Test fun inotifyReportsAFoldersChanges() = assertEquals("ok", libc("inotify"))

  // Native code's liblog calls land in `logcat` as an app's Log calls do (the Dart VM service address a Flutter engine
  // logs, which `flutter attach` reads from `adb logcat -s flutter`): each entry point, from the calling thread and
  // from a thread of the library's own, a priority and a line each for a message of several lines.
  @Test fun nativeLogLinesReachLogcat() {
    shell("logcat -c")  // the shell's log is kept from a test's first logcat on
    val nonce = "n${System.nanoTime()}"
    assertEquals("ok", LoaderFixture.checkLibc("nativeLog", nonce))
    val want = listOf(
      "I loaderfixture: marker $nonce print 1",
      "W loaderfixture: marker write",
      "V loaderfixture: marker $nonce vprint 2.5",
      "D loaderfixture: multi $nonce first",
      "D loaderfixture: multi second",
      "E loaderfixture: thread $nonce buf_print 3",
      "F loaderfixture: thread buf_write",
    )
    // The lines of a native thread may arrive a moment after the call returns.
    var lines = emptyList<String>()
    val end = System.nanoTime() + 10_000_000_000L
    do {
      lines = shell("logcat -d -s loaderfixture:V").lines().map { it.trim() }
      if (want.all { w -> lines.any { it.endsWith(" $w") } }) return
      Thread.sleep(100)
    } while (System.nanoTime() < end)
    assertTrue("missing from the log: ${want.filter { w -> lines.none { it.endsWith(" $w") } }}\n${lines.joinToString("\n")}", false)
  }

  private fun shell(command: String): String {
    val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString() }
  }

  // /system/etc/fonts.xml and the fonts it names, which Flutter's engine reads for its text (it has no other fonts).
  @Test fun systemFontListAndFontsAreThere() = assertEquals("ok", libc("systemFonts"))

  // The root certificates folder, which Dart's TLS reads to trust a server (a Flutter app's dart:io failed with
  // "Failed to find root cert cache" without it): HASH.0 PEM files, at /system/etc/security/cacerts and, from
  // Android 14 (and in apksim, whatever the SDK), at /apex/com.android.conscrypt/cacerts.
  @Test fun systemRootCertificatesAreThere() = assertEquals("ok", libc("systemCerts"))

  @Test fun conscryptApexRootCertificatesAreThere() {
    assumeTrue(System.getProperty("apksim.runtime") != null || Build.VERSION.SDK_INT >= 34)
    assertEquals("ok", libc("apexCerts"))
  }

  // A failing read or recv still reports EAGAIN after the code assigned errno itself (BoringSSL does before its calls):
  // Dart's secure sockets failed with "Read failed (errno = 0)" without it.
  @Test fun errnoOfAFailedReadSurvivesTheCodesOwnAssignment() = assertEquals("ok", libc("errnoAfterClear"))

  // /proc/self/exe is a link, as Dart's Platform.resolvedExecutable reads it (a Flutter app's VM crashed without it).
  @Test fun procSelfExeIsALink() = assertEquals("ok", libc("procExe"))

  @Test fun auxiliaryVectorIsADevices() = assertEquals("ok", libc("auxv"))

  @Test fun ifuncResolversGetTheHardwareCapabilities() = assertEquals("ok", libc("ifunc"))

  // Engines read these (Flutter's: cpuinfo, and statm for its memory); the app's Java code reads them too.
  @Test fun procCpuinfoAndStatmAreThere() {
    assertEquals("ok", libc("procFiles"))
    assertTrue(java.io.File("/proc/cpuinfo").readText().startsWith("processor\t:"))
    assertEquals(7, java.io.File("/proc/self/statm").readText().trim().split(" ").size)
  }

  // prctl names the calling thread and reads the name back (Cronet's jni_zero reads it).
  @Test fun prctlSetsAndGetsTheThreadName() = assertEquals("ok", libc("prctlName"))

  // A copy of an epoll fd (F_DUPFD_CLOEXEC, dup) is the same instance, as tokio's runtime needs as it starts.
  @Test fun aCopyOfAnEpollFdIsTheSameInstance() = assertEquals("ok", libc("epollDup"))

  @Test fun closingANumberThatIsNoDescriptorLeavesMemoryAlone() = assertEquals("ok", libc("closeInvalid"))

  // dlopen of a library that does not exist is NULL with a dlerror, so an app's probe falls back as on a device.
  @Test fun dlopenFailsForALibraryThatIsNotThere() = assertEquals("ok", libc("dlopen"))

  // System libraries apksim has nothing of (Vulkan, AAudio, OpenSL ES, NNAPI) are not there for a probe either.
  @Test fun dlopenOfASystemLibraryWithNoImplementationFails() {
    assumeTrue(mac)
    assertEquals("none", libc("unimplemented"))
  }

  // Imports nothing implements fail as the function does: NULL, 0, an error number (issue 897: glGetStringi's -1 crashed
  // the app in strlen).
  @Test fun missingImportsFailAsTheFunctionDoes() {
    val texture = SurfaceTexture(0)
    val surface = Surface(texture)
    assertEquals("ok", MissingFixture.check(surface))
    surface.release()
    texture.release()
  }

  // Names macOS, glibc or the JVM exports with another behaviour are missing imports, not bound (scripts/native-census.tsv).
  @Test fun aHostsOtherFunctionOfTheSameNameIsNotBound() {
    assumeTrue(!fallthrough && System.getProperties().stringPropertyNames().any { it.startsWith("apksim.") })
    assertEquals("refused", MissingFixture.refused())
  }

  // `--jvm -Dapksim.nativeFallthrough=true` (native-loader-check.sh), which binds them again. It goes with the switch.
  private val fallthrough = System.getProperty("apksim.nativeFallthrough") == "true"

  @Test fun theFallthroughSwitchBindsTheHostsFunctions() {
    assumeTrue(fallthrough)
    assertEquals("setitimer was bound (errno 0)", MissingFixture.refused())
  }

  // The same numbers, structs and types as bionic's where the host's differ: error numbers, long double, rounding
  // modes, regex_t, passwd, pathconf, sendfile, getnameinfo, the __sF streams (hostfixture.c).
  @Test fun numbersAndLongDoublesAreAndroids() = assertEquals("ok", libc("numbers"))

  @Test fun textAndPathFunctionsAreAndroids() = assertEquals("ok", libc("text"))

  // Byte and wide character classes, order, dates and nl_langinfo: the "C" locale with UTF-8, whatever the host's is.
  @Test fun localeFunctionsAreAndroids() = assertEquals("ok", libc("locale"))

  // glob_t and the GLOB_ numbers, popen's "e", hdestroy, zlib's CRC table, groups.
  @Test fun globAndOtherHostFunctionsAreAndroids() = assertEquals("ok", libc("glob"))

  // ptrace(PTRACE_TRACEME) as anti-debugging code calls it: on Linux the launcher became the JVM's tracer, and the next
  // signal stopped the process for good. Not on a device, where zygote would become it.
  @Test fun aLibraryThatTracesItselfIsNotTraced() {
    assumeTrue(System.getProperties().stringPropertyNames().any { it.startsWith("apksim.") })
    assertEquals("ok", libc("traceme"))
  }

  @Test fun filesAndSocketsTransferAsOnAndroid() = assertEquals("ok", libc("transfers"))

  // Overloaded natives bound by their long JNI names, one naming a nested class (LoaderFixture$Callback, spelled
  // _00024 in the symbol): the binder compared against an unescaped '$' and left it unbound (issue 813).
  @Test fun overloadedNativesWithANestedClassInTheSignatureAreBound() {
    assertEquals("null callback", LoaderFixture.overloaded(null as LoaderFixture.Callback?))
    assertEquals("callback", LoaderFixture.overloaded(object : LoaderFixture.Callback {}))
    assertEquals("int 7", LoaderFixture.overloaded(7))
  }

  // JNI IsAssignableFrom(clazz1, clazz2) is "can clazz1 be cast to clazz2": (String, Object) true, (Object, String)
  // false, as on a device (issue 812 read the arguments the other way round).
  @Test fun isAssignableFromFollowsTheJniSpec() = assertEquals("ok", LoaderFixture.check("assignable"))

  // The APK's assets through AAssetManager_*/AAsset_*/AAssetDir_* (Flutter's engine reads flutter_assets so), on the
  // test's thread and on a native thread: lengths, buffer, read, seek, a folder's files, a stored asset's descriptor.
  @Test fun assetsReadThroughLibandroid() =
    assertEquals("ok", LoaderFixture.assets(InstrumentationRegistry.getInstrumentation().targetContext.assets))

  // The NDK's ALooper on a native thread, run with pollOnce: a periodic timerfd, idents, a wake (issue 477).
  @Test fun aNativeThreadsLooperRunsATimerfdAndPipes() = assertEquals("ok", LoaderFixture.check("looperThread"))

  // A pipe added to the main thread's ALooper (forThread, no prepare: its Java Looper's) has its callback run on the
  // main thread while that Looper loops, once per write. The test body waits off the main looper's queue on a device
  // (the instrumentation thread) and here runs the main queue while it sleeps.
  @Test fun theMainThreadsLooperRunsFdCallbacksThere() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    var added = ""
    instrumentation.runOnMainSync { added = LoaderFixture.check("looperJavaAdd") }
    assertEquals("ok", added)
    try {
      assertEquals("ok", LoaderFixture.check("looperJavaWrite"))
      awaitHits("1")
      assertEquals("ok", LoaderFixture.check("looperJavaWrite"))
      awaitHits("2")
    } finally {
      var removed = ""
      instrumentation.runOnMainSync { removed = LoaderFixture.check("looperJavaRemove") }
      assertEquals("ok", removed)
    }
  }

  // The same on a HandlerThread's looper.
  @Test fun aHandlerThreadsLooperRunsFdCallbacksThere() {
    val thread = android.os.HandlerThread("looper-fixture").apply { start() }
    val handler = android.os.Handler(thread.looper)
    fun onThread(name: String): String {
      val latch = java.util.concurrent.CountDownLatch(1)
      var r = ""
      handler.post { r = LoaderFixture.check(name); latch.countDown() }
      assertTrue("$name never ran on the HandlerThread", latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
      return r
    }
    try {
      assertEquals("ok", onThread("looperJavaAdd"))
      assertEquals("ok", LoaderFixture.check("looperJavaWrite"))
      awaitHits("1")
      assertEquals("ok", onThread("looperJavaRemove"))
    } finally {
      thread.quitSafely()
    }
  }

  // The NDK's sensors: the manager lists what SensorManager does, and a native thread's event queue gets the
  // accelerometer's events through its own looper.
  @Test fun nativeSensorsAreSensorManagers() {
    val sensors = InstrumentationRegistry.getInstrumentation().targetContext
      .getSystemService(android.hardware.SensorManager::class.java)!!
    val accel = sensors.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER)!!
    val count = sensors.getSensorList(android.hardware.Sensor.TYPE_ALL).size
    assertEquals("ok $count ${accel.name}", LoaderFixture.check("sensorThread"))
  }

  // An event queue on the main thread's looper has its callback run there, as native SDKs read sensors; a rate change
  // and a restart keep its events coming with rising times, and none come once it is destroyed.
  @Test fun aNativeSensorQueueCallsBackOnItsJavaLooper() = withSensorQueue("sensorJavaAdd", "sensorJavaHits") { hits ->
    onMain("sensorJavaRate")
    hits.awaitMore()
    onMain("sensorJavaRestart")
    hits.awaitMore()
    assertEquals("ok", onMain("sensorJavaRemove"))
    val after = LoaderFixture.check("sensorJavaHits")
    pause(200)
    assertEquals(after, LoaderFixture.check("sensorJavaHits"))
    assertEquals("ok", onMain("sensorJavaAdd"))  // for withSensorQueue to remove
  }

  // A Java looper refuses an fd without a callback; libandroid's queue is there all the same, and is polled.
  @Test fun aNativeSensorQueueWithoutACallbackIsPolled() = withSensorQueue("sensorJavaAddPolled", "sensorJavaPoll") {}

  private fun onMain(name: String): String {
    var r = ""
    InstrumentationRegistry.getInstrumentation().runOnMainSync { r = LoaderFixture.check(name) }
    return r
  }

  // A latch wait lets the sensors' clock run: on apksim a test run's clock moves then, where Thread.sleep leaves it.
  private fun pause(ms: Long) {
    java.util.concurrent.CountDownLatch(1).await(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
  }

  /** The events the queue has had, as [read] counts them on the main thread. */
  private inner class Hits(val read: String) {
    fun awaitMore() {
      val before = onMain(read).toInt()
      val end = System.nanoTime() + 5_000_000_000L
      var now = before
      while (now <= before && System.nanoTime() < end) {
        pause(20)
        now = onMain(read).toInt()
      }
      assertTrue("no more events than $before", now > before)
    }
  }

  private fun withSensorQueue(add: String, read: String, body: (Hits) -> Unit) {
    assertEquals("ok", onMain(add))
    try {
      val hits = Hits(read)
      hits.awaitMore()
      body(hits)
    } finally {
      assertEquals("ok", onMain("sensorJavaRemove"))
    }
  }

  // What follows needs apksim's shell commands.
  private fun apksimOnly() = assumeTrue("apksim's shell commands", Build.FINGERPRINT == "robolectric")

  // ASensorEventQueue_enableSensor means 200 ms whatever the rate was, and setEventRate changes the registration's.
  @Test fun nativeSensorRatesAreTheQueues() {
    apksimOnly()
    shell("apksim sensor reset")
    withSensorQueue("sensorJavaAdd", "sensorJavaHits") {
      fun accelerometer() = shell("apksim sensor list").lines().first { it.startsWith("accelerometer:") }
      assertTrue(accelerometer(), accelerometer().contains("1 listener at 20.0 ms"))
      onMain("sensorJavaRate")
      assertTrue(accelerometer(), accelerometer().contains("1 listener at 40.0 ms"))
      onMain("sensorJavaRestart")
      assertTrue(accelerometer(), accelerometer().contains("1 listener at 200.0 ms"))
    }
  }

  @Test fun nativeSensorsReadWhatTheSensorCommandSets() {
    apksimOnly()
    val permission = android.Manifest.permission.ACTIVITY_RECOGNITION
    val pkg = InstrumentationRegistry.getInstrumentation().targetContext.packageName
    shell("pm grant $pkg $permission")
    try {
      shell("apksim sensor accel 1 2 3")
      assertEquals("1 2 3", LoaderFixture.check("sensorReadAccelerometer"))
      shell("apksim sensor steps 7")
      assertEquals("7", LoaderFixture.check("sensorReadSteps"))
    } finally {
      shell("apksim sensor reset")
    }
  }

  // Without HIGH_SAMPLING_RATE_SENSORS a debuggable app targeting 31+ is refused over 200 Hz on the accelerometer, and
  // not on the light or gravity sensors, from native code and from Java alike.
  @Test fun theSamplingRateLimitIsTheSensorServices() {
    apksimOnly()
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    assumeTrue(context.applicationInfo.targetSdkVersion >= 31)
    val permission = "android.permission.HIGH_SAMPLING_RATE_SENSORS"
    shell("pm revoke ${context.packageName} $permission")
    val sensors = context.getSystemService(android.hardware.SensorManager::class.java)!!
    val listener = object : android.hardware.SensorEventListener {
      override fun onSensorChanged(event: android.hardware.SensorEvent) {}
      override fun onAccuracyChanged(sensor: android.hardware.Sensor, accuracy: Int) {}
    }
    fun register(type: Int) =
      sensors.registerListener(listener, sensors.getDefaultSensor(type), android.hardware.SensorManager.SENSOR_DELAY_FASTEST)
    try {
      assertEquals("ok", onMain("sensorCap"))
      assertTrue(register(android.hardware.Sensor.TYPE_LIGHT))
      assertTrue(register(android.hardware.Sensor.TYPE_GRAVITY))
      assertThrows(SecurityException::class.java) { register(android.hardware.Sensor.TYPE_ACCELEROMETER) }
    } finally {
      sensors.unregisterListener(listener)
      shell("pm grant ${context.packageName} $permission")
    }
  }

  private fun awaitHits(want: String) {
    val end = System.nanoTime() + 5_000_000_000L
    var hits = LoaderFixture.check("looperJavaHits")
    while (hits != want && System.nanoTime() < end) {
      Thread.sleep(10)
      hits = LoaderFixture.check("looperJavaHits")
    }
    assertEquals(want, hits)
  }

  // A library linked for 4 KB pages (an NDK before r27) whose code shares a page with RELRO: on macOS (16 KB pages,
  // never writable and executable at once) the page is read+execute once relocated, with or without
  // --move-shared-data. Relocated pointers in RELRO,
  // .data and .bss on pages of their own, an exported variable and calls through the PLT on the shared page all work.
  @Test fun codeSharingAPageWithRelroLoadsAndRuns() {
    PageFixtures.load4k()
    assertEquals("ok", PageFixtures.check4k())
    assertEquals("ok", PageFixtures.check4k())
  }

  // On the Mac the rest need writable data moved off a page it shares with code, which only --move-shared-data does
  // (apksim's property for it is visible here, as the test runs in apksim's process; `-e moveSharedData true` says the
  // same); by default such a library is refused (below). Elsewhere (Linux, a device) nothing moves and they always run.
  private val mac = System.getProperty("os.name").orEmpty().startsWith("Mac")
  private val moving = System.getProperty("apksim.moveSharedData") == "true" ||
    InstrumentationRegistry.getArguments().getString("moveSharedData") == "true"

  private fun assumeLoadable() = assumeTrue(!mac || moving)

  // By default, on the Mac: a library whose writable data shares a page with code (-z norelro) is an
  // UnsatisfiedLinkError naming its APK entry, the rebuild and the switch, raised before it is registered, so the
  // app can catch it and every retry fails the same way.
  @Test fun writableDataSharingAPageWithCodeIsRefusedByDefault() {
    assumeTrue(mac && !moving)
    repeat(3) {
      val e = assertThrows(UnsatisfiedLinkError::class.java) { PageFixtures.loadNoRelro() }
      val message = e.message.orEmpty()
      assertTrue(message, message.contains("lib/arm64-v8a/libpagefixturenorelro.so is 4 KB aligned"))
      assertTrue(message, message.contains("max-page-size=16384"))
      assertTrue(message, message.contains("--move-shared-data"))
    }
  }

  // The same library with --move-shared-data: writable data (the table, .data, the GOT, .dynamic) moved to pages of
  // its own, the code (adrp, adr, a load literal) and relocations repointed at it.
  @Test fun writableDataSharingAPageWithCodeLoadsAndRuns() {
    assumeLoadable()
    PageFixtures.loadNoRelro()
    assertEquals("ok", PageFixtures.checkNoRelro())
    assertEquals("ok", PageFixtures.checkNoRelro())
  }

  // Moved data a C++ exception's unwinding needs (the personality slot .eh_frame reaches indirectly, and the typed
  // catches' type table): thrown three frames deep and caught by the right clause in the same library.
  @Test fun aCppExceptionIsCaughtWithItsPersonalitySlotMoved() {
    assumeLoadable()
    PageFixtures.loadCxx()
    assertEquals("ok", PageFixtures.checkCxx())
    assertEquals("ok", PageFixtures.checkCxx())
  }

  // With --move-shared-data on the Mac, moving libpagefixturefar.so's data puts it out of an adr's reach: every try
  // is an UnsatisfiedLinkError naming the APK entry that the app can catch (the failed load gives its address space
  // back). Elsewhere it loads and runs.
  @Test fun dataMovedOutOfReachIsALinkErrorEveryTime() {
    assumeLoadable()
    if (!mac) {
      PageFixtures.loadFar()
      assertEquals("ok", PageFixtures.checkFar())
      return
    }
    repeat(5) {
      val e = assertThrows(UnsatisfiedLinkError::class.java) { PageFixtures.loadFar() }
      val message = e.message.orEmpty()
      assertTrue(message, message.contains("lib/arm64-v8a/libpagefixturefar.so is 4 KB aligned"))
      assertTrue(message, message.contains("out of reach"))
    }
  }

  // --skip-library: the app's System.loadLibrary throws as for a library the APK lacks (run with
  // `--skip-library pagefixtureskipped -e skipLibrary true`; on a device the library does not exist at all).
  @Test fun aSkippedLibraryIsALinkErrorNamingItsEntry() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("skipLibrary") == "true")
    val e = assertThrows(UnsatisfiedLinkError::class.java) { System.loadLibrary("pagefixtureskipped") }
    assertTrue(e.message, e.message.orEmpty().contains("lib/arm64-v8a/libpagefixtureskipped.so is skipped") ||
      e.message.orEmpty().contains("lib/x86_64/libpagefixtureskipped.so is skipped"))
  }

  // librawfixture.so: what Go's runtime does without the C library (WireGuard, gomobile). Before, its first write to the
  // thread block faulted (one read-only page stood for every thread's), and its own `svc` ended the process with SIGSYS.
  private fun raw(name: String) =
    assertEquals("ok", RawFixture.check(name, InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.path))

  // macOS has neither function: Go's syscall package imports both.
  @Test fun setresuidAndSetresgidTakeOnlyTheAppsOwnIds() = raw("ids")

  // A goroutine's stack has a few hundred bytes left when it makes a call, and its code counts on every register.
  @Test fun aSystemCallKeepsRegistersAndTheStack() = raw("registers")

  @Test fun everyThreadHasItsOwnThreadSlot() = raw("threadSlot")

  @Test fun rawFutexesWaitAndWake() = raw("futex")

  @Test fun rawFileCallsAnswerAsTheKernel() = raw("files")

  @Test fun rawCallsAnswerAsTheKernelNotTheCLibrary() = raw("kernel")

  // Go recovers from a nil dereference by its SIGSEGV handler (fmt prints <nil> for one that way): it must run for a
  // fault in the library's own code, and only for that, as the JVM's implicit null checks are faults too. The Linux
  // image installs no handler set through the C library, and Go sets its own with a system call there.
  @Test fun aFaultInTheLibraryReachesItsHandlerAndNoOther() {
    assumeTrue(mac || System.getProperties().stringPropertyNames().none { it.startsWith("apksim.") })
    raw("fault")
    val none: Array<String?> = arrayOfNulls(1)
    repeat(20_000) { assertThrows(NullPointerException::class.java) { none[0]!!.length } }
    raw("rawFault")
    raw("fault")
  }

  @Test fun rawEpollAndEventfd() = raw("events")

  // gomobile points 1 and 2 at a pipe whose reader logs: the app hung once the pipe was full.
  @Test fun loggingGoesOnWithStderrSentToAPipe() = raw("output")
}
