package dev.apksim.gms.wear;

import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import dev.apksim.gms.Gms;
import dev.apksim.gms.Wire;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * One channel between the app and the virtual watch. What the app writes (its output stream, sendFile) is kept for `gms
 * wear channel list`; what the watch sends goes into the app's input stream or receiveFile file, kept until the app
 * opens one. Writes to the app are made on the channel's own thread, in order: a full pipe blocks it, not the caller.
 */
final class Channel {
  private static final String STREAM_CALLBACKS = "com.google.android.gms.wearable.internal.IChannelStreamCallbacks";
  private static final int ON_STREAM_CLOSED = 2;

  final String token;
  final String nodeId;
  final String path;
  /** "app" or "watch". */
  final String openedBy;
  /** What the app wrote. Guarded by this, as the fields below. */
  private final ByteArrayOutputStream fromApp = new ByteArrayOutputStream();
  private boolean appOutputEnded;
  /** Why the channel closed: "app" or "watch" or "disconnected", and the app's or the watch's error code; null if open. */
  private String closedBy;
  private int errorCode;
  private final ByteArrayOutputStream unread = new ByteArrayOutputStream();
  private OutputStream sink;
  private boolean watchEnded;
  private boolean inputTaken;
  private IBinder inputCallbacks;
  private IBinder outputCallbacks;
  private ExecutorService writer;

  Channel(String token, String nodeId, String path, String openedBy) {
    this.token = token;
    this.nodeId = nodeId;
    this.path = path;
    this.openedBy = openedBy;
  }

  synchronized boolean open() {
    return closedBy == null;
  }

  synchronized String closedBy() {
    return closedBy;
  }

  synchronized int errorCode() {
    return errorCode;
  }

  synchronized byte[] fromApp() {
    return fromApp.toByteArray();
  }

  synchronized boolean appOutputEnded() {
    return appOutputEnded;
  }

  synchronized void received(byte[] bytes, int length) {
    fromApp.write(bytes, 0, length);
  }

  synchronized void outputEnded() {
    appOutputEnded = true;
  }

  /** getInputStream: the read end of a pipe the watch's bytes go into; null once taken (by it or receiveFile). */
  ParcelFileDescriptor inputStream(IBinder callbacks) throws IOException {
    Pipes.Pipe pipe = Pipes.open(true);
    synchronized (this) {
      if (inputTaken) return null;
      inputCallbacks = callbacks;
    }
    sink(pipe.out());
    return pipe.app();
  }

  /** getOutputStream: the write end of a pipe read until the app closes it; null once taken. */
  ParcelFileDescriptor outputStream(Gms gms, IBinder callbacks) throws IOException {
    synchronized (this) {
      if (outputCallbacks != null) return null;
      outputCallbacks = callbacks;
    }
    Pipes.Pipe pipe = Pipes.open(false);
    Thread reader = new Thread(() -> read(gms, pipe), "apksim-gms-wear-channel");
    reader.setDaemon(true);
    reader.start();
    return pipe.app();
  }

  /**
   * Keeps what the app writes. Once the channel is closed, what is in the pipe is read and then the pipe closed, so that
   * the app's next write fails.
   */
  private void read(Gms gms, Pipes.Pipe pipe) {
    byte[] buffer = new byte[8192];
    try (FileInputStream in = pipe.in()) {
      while (true) {
        boolean closed = !open();  // asked first: what was written before the close is still read
        if (!Pipes.readable(pipe.mine(), closed ? 0 : 20)) {
          if (closed) return;  // and the app's end is still open: the stream did not end
          continue;
        }
        int n = in.read(buffer);
        if (n < 0) break;
        received(buffer, n);
      }
      outputEnded();
    } catch (IOException e) {
      gms.log("wear", "channel " + token + ": the app's output stream failed: " + e);
    }
  }

  /** Where the watch's bytes go from now on (getInputStream's pipe, receiveFile's file), starting with what waited. */
  void sink(OutputStream out) {
    synchronized (this) {
      inputTaken = true;
      sink = out;
      byte[] waiting = unread.toByteArray();
      unread.reset();
      if (waiting.length > 0) write(out, waiting);
      if (watchEnded || closedBy != null) closeSink();
    }
  }

  /** The watch sends bytes. False once the watch ended its stream or the channel closed. */
  synchronized boolean send(byte[] bytes) {
    if (watchEnded || closedBy != null) return false;
    if (sink == null) unread.writeBytes(bytes);
    else write(sink, bytes);
    return true;
  }

  /** The watch ends its output: the app's input stream reads its end after what was sent. */
  synchronized boolean end() {
    if (watchEnded || closedBy != null) return false;
    watchEnded = true;
    closeSink();
    return true;
  }

  /**
   * Closed by {@code by}, and the pipes close after what was sent. A stream the close cuts short hears why
   * (ChannelClient.ChannelCallback's close reasons): the client then throws ChannelIOException at its end, so a stream
   * already finished, or closed by the app's own close, hears nothing.
   */
  synchronized void close(Gms gms, String by, int reason, int code) {
    if (closedBy != null) return;
    closedBy = by;
    errorCode = code;
    boolean cut = !"app".equals(by);
    if (cut && !appOutputEnded) streamClosed(gms, outputCallbacks, reason, code, () -> {});
    if (cut && !watchEnded && inputCallbacks != null) {
      // The reason first: the input stream throws only if it has it when it reads the pipe's end.
      streamClosed(gms, inputCallbacks, reason, code, this::endSink);
    } else {
      closeSink();
    }
  }

  private synchronized void endSink() {
    closeSink();
  }

  private void write(OutputStream out, byte[] bytes) {
    execute(() -> {
      try {
        out.write(bytes);
      } catch (IOException e) {
        // The app closed its end: what it had not read is gone, as when a device's stream is closed.
      }
    });
  }

  private void closeSink() {
    OutputStream out = sink;
    if (out == null) return;
    sink = null;
    execute(() -> {
      try {
        out.close();
      } catch (IOException e) {
        // closed already
      }
    });
  }

  private void execute(Runnable task) {
    if (writer == null) {
      ExecutorService made = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "apksim-gms-wear-channel");
        t.setDaemon(true);
        return t;
      });
      writer = made;
    }
    writer.execute(task);
  }

  /** Stops the writer thread once what was queued is written, for at most a second. */
  void shutdown() {
    ExecutorService w;
    synchronized (this) {
      if (closedBy == null) closedBy = "disconnected";  // ends the output stream's reader
      closeSink();
      w = writer;
      writer = null;
    }
    if (w == null) return;
    w.shutdown();
    try {
      if (!w.awaitTermination(1, TimeUnit.SECONDS)) w.shutdownNow();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void streamClosed(Gms gms, IBinder callbacks, int reason, int code, Runnable then) {
    if (callbacks == null) return;
    gms.reply(() -> {
      android.os.Parcel data = Wire.call(STREAM_CALLBACKS);
      data.writeInt(reason);
      data.writeInt(code);
      Wire.send(callbacks, ON_STREAM_CLOSED, data);
      then.run();
    });
  }
}
