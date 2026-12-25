package dev.apksim.composeapp

import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import android.os.StrictMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * A ParcelFileDescriptor's number and who owns it, as on a device: detachFd hands the descriptor to the caller, adoptFd
 * takes it over, fromFd and dup are second descriptors of the same open file. Robolectric kept a RandomAccessFile beside
 * an empty descriptor: detachFd threw, getFd of an adopted one threw, and dup copied the file or opened it anew.
 */
@RunWith(AndroidJUnit4::class)
class ParcelFileDescriptorTest {
  private val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir

  private fun file(name: String, text: String) = File(cache, "pfd-$name").apply { writeText(text) }

  // The stream does not close the descriptor: its owner does.
  private fun read(pfd: ParcelFileDescriptor) = FileInputStream(pfd.fileDescriptor).readBytes().decodeToString()

  private fun write(pfd: ParcelFileDescriptor, text: String) = FileOutputStream(pfd.fileDescriptor).write(text.toByteArray())

  private fun detached(f: File, mode: Int = MODE_READ_ONLY) = ParcelFileDescriptor.open(f, mode).detachFd()

  @Test
  fun aDetachedNumberIsTheCallers() {
    val pfd = ParcelFileDescriptor.open(file("detach", "kept"), MODE_READ_ONLY)
    val number = pfd.detachFd()
    assertThrows(IllegalStateException::class.java) { pfd.fd }
    assertThrows(IllegalStateException::class.java) { pfd.detachFd() }
    pfd.close()  // nothing left to close
    ParcelFileDescriptor.adoptFd(number).use { assertEquals("kept", read(it)) }
  }

  @Test
  fun anAdoptedNumberIsClosedWithIt() {
    val number = detached(file("adopt", "mine"))
    val pfd = ParcelFileDescriptor.adoptFd(number)
    assertEquals(number, pfd.fd)
    assertEquals(4L, pfd.statSize)
    assertEquals("mine", read(pfd))
    pfd.close()
    assertThrows(IOException::class.java) { ParcelFileDescriptor.fromFd(number) }
  }

  @Test
  fun fromFdLeavesTheNumberToItsOwner() {
    val owner = ParcelFileDescriptor.open(file("from", "shared"), MODE_READ_ONLY)
    val copy = ParcelFileDescriptor.fromFd(owner.fd)
    assertNotEquals(owner.fd, copy.fd)
    assertEquals("shared", read(copy))
    copy.close()
    assertEquals(6L, owner.statSize)
    owner.close()
  }

  @Test
  fun dupIsTheSameOpenFile() {
    val f = file("dup", "old")
    val pfd = ParcelFileDescriptor.open(f, MODE_READ_WRITE or MODE_CREATE or MODE_TRUNCATE)
    write(pfd, "abc")
    val second = pfd.dup()
    assertEquals("dup does not open the file again", "abc", f.readText())
    write(second, "def")  // at the offset the first one reached
    second.close()
    write(pfd, "ghi")
    assertEquals("abcdefghi", f.readText())
    pfd.close()
  }

  @Test
  fun anAppendingNumberAppends() {
    val f = file("append", "one")
    ParcelFileDescriptor.adoptFd(detached(f, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_APPEND)).use {
      f.appendText(" two")  // after the descriptor was opened
      write(it, " three")
    }
    assertEquals("one two three", f.readText())
  }

  @Test
  fun dupOfADescriptorWritesToItsFile() {
    val f = file("dupfd", "")
    FileOutputStream(f).use { out ->
      ParcelFileDescriptor.dup(out.fd).use { write(it, "through") }
      out.write(" and after".toByteArray())  // the dup's close left this one open
    }
    assertEquals("through and after", f.readText())
  }

  @Test
  fun aDetachedDescriptorIsNotReportedAsALeak() {
    val violations = java.util.concurrent.CopyOnWriteArrayList<String>()
    val before = StrictMode.getVmPolicy()
    StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().detectLeakedClosableObjects()
        // (Only what this class opened: other tests' leaks are collected in the same process.)
        .penaltyListener({ it.run() }) { violation ->
          val opened = violation.cause?.stackTrace.orEmpty()
          if (opened.any { it.className == ParcelFileDescriptorTest::class.java.name }) violations += violation.toString()
        }.build())
    try {
      ParcelFileDescriptor.adoptFd(detached(file("leak", "closed"))).close()
      ParcelFileDescriptor(ParcelFileDescriptor.open(file("leak-wrapped", "closed"), MODE_READ_ONLY)).let {
        ParcelFileDescriptor.adoptFd(it.detachFd()).close()
        it.close()
      }
      repeat(5) {
        System.gc()
        System.runFinalization()
        Thread.sleep(100)
      }
      assertEquals(emptyList<String>(), violations)
    } finally {
      StrictMode.setVmPolicy(before)
    }
  }

  @Test
  fun aDetachedDescriptorTellsItsCloseListener() {
    val told = java.util.concurrent.LinkedBlockingQueue<Any>()
    val thread = android.os.HandlerThread("pfd").apply { start() }
    val pfd = ParcelFileDescriptor.open(file("listener", "told"), MODE_READ_ONLY, android.os.Handler(thread.looper)) {
      told.add(it ?: "closed")
    }
    ParcelFileDescriptor.adoptFd(pfd.detachFd()).close()
    pfd.close()
    val heard = told.poll(5, java.util.concurrent.TimeUnit.SECONDS)
    assertTrue("$heard", heard is ParcelFileDescriptor.FileDescriptorDetachedException)
    thread.quitSafely()
  }

  @Test
  fun aDetachedWrapperDetachesWhatItWraps() {
    val inner = ParcelFileDescriptor.open(file("wrapped", "inside"), MODE_READ_ONLY)
    val outer = ParcelFileDescriptor(inner)
    val number = outer.detachFd()
    assertThrows(IllegalStateException::class.java) { inner.fd }
    outer.close()
    ParcelFileDescriptor.adoptFd(number).use { assertEquals("inside", read(it)) }
  }

  @Test
  fun anAppendingDescriptorWithAListenerAppends() {
    val f = file("append-listener", "one")
    val thread = android.os.HandlerThread("pfd").apply { start() }
    ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_APPEND,
        android.os.Handler(thread.looper)) {}.use {
      f.appendText(" two")
      write(it, " three")
    }
    assertEquals("one two three", f.readText())
    thread.quitSafely()
  }

  @Test
  fun onlyAFileHasASize() {
    val (read, write) = ParcelFileDescriptor.createPipe()
    FileOutputStream(write.fileDescriptor).write("waiting".toByteArray())
    assertEquals(-1L, read.statSize)
    read.dup().use { assertEquals(-1L, it.statSize) }
    ParcelFileDescriptor.open(File("/dev/null"), MODE_READ_ONLY).use { assertEquals(-1L, it.statSize) }
    read.close()
    write.close()
  }

  @Test
  fun aWrittenThenDetachedDescriptorStillGoesThroughItsParcel() {
    val parcel = Parcel.obtain()
    val pfd = ParcelFileDescriptor.open(file("sent", "sent"), MODE_READ_ONLY)
    pfd.writeToParcel(parcel, 0)
    ParcelFileDescriptor.adoptFd(pfd.detachFd()).close()
    parcel.setDataPosition(0)
    ParcelFileDescriptor.CREATOR.createFromParcel(parcel).use { assertEquals("sent", read(it)) }
    parcel.recycle()
  }

  @Test
  fun anAdoptedDescriptorGoesThroughAParcel() {
    val parcel = Parcel.obtain()
    val pfd = ParcelFileDescriptor.adoptFd(detached(file("parcel", "packed")))
    pfd.writeToParcel(parcel, 0)
    pfd.close()  // (Robolectric's Parcel holds a closed descriptor's file for its reader)
    parcel.setDataPosition(0)
    ParcelFileDescriptor.CREATOR.createFromParcel(parcel).use { assertEquals("packed", read(it)) }
    parcel.recycle()
  }
}
