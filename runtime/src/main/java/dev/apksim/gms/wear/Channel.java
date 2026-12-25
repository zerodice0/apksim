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
 *
 * <p>The app takes the input once and the output once, as a stream or a file. Each is reported closed once, when it is
 * done: the input after the last byte went into the app's pipe or file, the output after the app's last byte was read.
 * A side that was not over when the channel closed says why it closed.
 */
final class Channel {
  /** ChannelEventParcelable's types. */
  static final int OPENED = 1, CLOSED = 2, INPUT_CLOSED = 3, OUTPUT_CLOSED = 4;
  private static final String STREAM_CALLBACKS = "com.google.android.gms.wearable.internal.IChannelStreamCallbacks";
  private static final int ON_STREAM_CLOSED = 2;

  /** What the app's channel callbacks and services are told; {@code reason} is a ChannelCallback CLOSE_REASON_*. */
  interface Events {
    void event(Channel channel, int type, int reason, int code);
  }

  final String token;
  final String nodeId;
  final String path;
  /** "app" or "watch". */
  final String openedBy;
  private final Events events;
  /** What the app wrote. Guarded by this, as the fields below. */
  private final ByteArrayOutputStream fromApp = new ByteArrayOutputStream();
  private boolean appOutputEnded;
  /** Why the channel closed: "app" or "watch" or "disconnected", and the reason and error code; null if open. */
  private String closedBy;
  private int closeReason;
  private int errorCode;
  private final ByteArrayOutputStream unread = new ByteArrayOutputStream();
  private OutputStream sink;
  private boolean sinkIsFile;
  private boolean watchEnded;
  private boolean inputTaken;
  private boolean outputTaken;
  private boolean outputReported;
  /** The process ends: nobody is told anything. */
  private boolean silent;
  private IBinder inputCallbacks;
  private IBinder outputCallbacks;
  private ExecutorService writer;

  Channel(String token, String nodeId, String path, String openedBy, Events events) {
    this.token = token;
    this.nodeId = nodeId;
    this.path = path;
    this.openedBy = openedBy;
    this.events = events;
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

  /** The app takes the input, for a stream or a file: false if it did already, or the channel is closed. */
  synchronized boolean takeInput() {
    if (inputTaken || closedBy != null) return false;
    inputTaken = true;
    return true;
  }

  /** As {@link #takeInput}, for the output. */
  synchronized boolean takeOutput() {
    if (outputTaken || closedBy != null) return false;
    outputTaken = true;
    return true;
  }

  /** getInputStream: the read end of a pipe the watch's bytes go into; null if the input cannot be taken. */
  synchronized ParcelFileDescriptor inputStream(IBinder callbacks) throws IOException {
    if (!takeInput()) return null;
    Pipes.Pipe pipe = Pipes.open(true);
    inputCallbacks = callbacks;
    sink(pipe.out(), false);
    return pipe.app();
  }

  /** getOutputStream: the write end of a pipe read until the app closes it; null if the output cannot be taken. */
  ParcelFileDescriptor outputStream(Gms gms, IBinder callbacks) throws IOException {
    if (!takeOutput()) return null;
    Pipes.Pipe pipe = Pipes.open(false);
    synchronized (this) {
      outputCallbacks = callbacks;
    }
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
          if (closed) {  // and the app's end is still open: the stream did not end
            outputClosed(false);
            return;
          }
          continue;
        }
        int n = in.read(buffer);
        if (n < 0) break;
        received(buffer, n);
      }
      outputClosed(true);
    } catch (IOException e) {
      gms.log("wear", "channel " + token + ": the app's output stream failed: " + e);
    }
  }

  /** The app's output is over: {@code ended} if it closed it itself (or sent all of a file), else the close cut it. */
  void outputClosed(boolean ended) {
    int reason;
    int code;
    synchronized (this) {
      if (ended) appOutputEnded = true;
      if (outputReported || silent) return;
      outputReported = true;
      reason = ended ? 0 : closeReason;  // CLOSE_REASON_NORMAL
      code = ended ? 0 : errorCode;
    }
    events.event(this, OUTPUT_CLOSED, reason, code);
  }

  /**
   * Where the watch's bytes go from now on (getInputStream's pipe, or receiveFile's {@code file}), starting with what
   * waited.
   */
  synchronized void sink(OutputStream out, boolean file) {
    sink = out;
    sinkIsFile = file;
    byte[] waiting = unread.toByteArray();
    unread.reset();
    if (waiting.length > 0) write(out, waiting);
    if (watchEnded || closedBy != null) closeSink();
  }

  /** The watch sends bytes. False once the watch ended its stream or the channel closed. */
  synchronized boolean send(byte[] bytes) {
    if (watchEnded || closedBy != null) return false;
    if (sink == null) unread.writeBytes(bytes);
    else write(sink, bytes);
    return true;
  }

  /** The watch ends its output: the app's input reaches its end after what was sent. */
  synchronized boolean end() {
    if (watchEnded || closedBy != null) return false;
    watchEnded = true;
    closeSink();
    return true;
  }

  /**
   * Closed by {@code by}, and the pipes close after what was sent; {@code closed} then tells the app. A stream the close
   * cuts short, also the app's own close, hears why first: the client then throws ChannelIOException at its end.
   */
  void close(Gms gms, String by, int reason, int code, Runnable closed) {
    boolean afterFile;
    synchronized (this) {
      if (closedBy != null) return;
      closedBy = by;
      closeReason = reason;
      errorCode = code;
      // A file is whole before the channel is said to be closed; a pipe nobody reads could hold that back for good.
      afterFile = sink != null && sinkIsFile;
      if (!appOutputEnded) streamClosed(gms, outputCallbacks, reason, code, () -> {});
      if (!watchEnded && inputCallbacks != null) {
        // The reason first: the input stream throws only if it has it when it reads the pipe's end.
        streamClosed(gms, inputCallbacks, reason, code, this::endSink);
      } else {
        closeSink();
      }
      if (afterFile) execute(closed);
    }
    if (!afterFile) closed.run();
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
    boolean report = !silent;
    int reason = watchEnded ? 0 : closeReason;  // CLOSE_REASON_NORMAL
    int code = watchEnded ? 0 : errorCode;
    execute(() -> {
      try {
        out.close();
      } catch (IOException e) {
        // closed already
      }
      if (report) events.event(this, INPUT_CLOSED, reason, code);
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
      silent = true;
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
