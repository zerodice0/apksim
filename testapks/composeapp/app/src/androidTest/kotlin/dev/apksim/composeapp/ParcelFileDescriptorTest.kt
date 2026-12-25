package dev.apksim.composeapp

import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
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
