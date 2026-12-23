package dev.apksim.gms.fcm;

import dev.apksim.net.Net;
import dev.apksim.net.OwnConnection;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import javax.net.ssl.SSLSocket;

/**
 * The connection Google pushes on: MCS over TLS to mtalk.google.com, logged in as the checked-in device of a
 * {@link Credentials} folder. One thread, {@code apksim-gms-mcs}, connects, reads, answers pings, sends its own when
 * the connection has been quiet, and reconnects with a delay doubling from 5 seconds to 5 minutes. All timing is
 * real time: the app's clock plays no part.
 *
 * <p>A received message is handed to the {@link Listener} and acked once it returns. Its ID is saved, so that the
 * next login repeats it if the ack was lost, and a redelivery is not handed on twice.
 *
 * <p>The app's network conditions apply to the connection, and its network tap lists it with its byte counts alone
 * ({@link OwnConnection}): the login carries the device's credentials.
 *
 * <p>Written from microG GmsCore's {@code org.microg.gms.gcm.McsService}, {@code McsInputStream},
 * {@code McsOutputStream} and {@code McsConstants} (Apache 2.0, commit 998388eba3cc2e09deae4a5387c962e3fc6770e4) and
 * the {@code mcs.proto} it takes from Chromium (BSD); no code is copied from them.
 */
public final class Mcs implements Closeable {
  private static final String HOST = "mtalk.google.com";
  private static final int[] PORTS = {5228, 443};
  private static final int VERSION = 41;
  private static final int HEARTBEAT_PING = 0;
  private static final int HEARTBEAT_ACK = 1;
  private static final int LOGIN_REQUEST = 2;
  private static final int LOGIN_RESPONSE = 3;
  private static final int CLOSE = 4;
  private static final int IQ_STANZA = 7;
  private static final int DATA_MESSAGE = 8;
  private static final int STREAM_ERROR = 10;
  private static final int STREAM_ACK_EXTENSION = 13;
  /** Messages to the device itself, not to an app. */
  private static final String SELF_CATEGORY = "com.google.android.gsf.gtalkservice";
  private static final int MAX_MESSAGE_BYTES = 4 << 20;
  private static final int CONNECT_TIMEOUT_MILLIS = 15_000;
  private static final long FIRST_BACKOFF_MILLIS = 5_000;
  private static final long MAX_BACKOFF_MILLIS = 5 * 60_000;
  /** A server's heartbeat interval below this is raised to it. */
  private static final int MIN_HEARTBEAT_MILLIS = 30_000;
  /** The LoginResponse error code for credentials that do not fit: what a wrong security token gets. */
  private static final int AUTHENTICATION_FAILED = 401;

  /** Called on the {@code apksim-gms-mcs} thread; none of these may block on the app's main thread. */
  public interface Listener {
    /** A push for an app. An exception ends the connection before the ack, so the server sends it again. */
    void message(Message message);

    /** The server accepted the login. */
    default void connected() {}

    /** The connection, or an attempt at one, ended; the next attempt is in {@code retryInMillis}. */
    default void disconnected(String reason, long retryInMillis) {}

    /**
     * The server refused the device's credentials (error 401), {@code consecutive} times since the last login. They are
     * kept, and read again from the folder before each attempt: a caller that checks in anew saves them and the next
     * login uses them. A login refused for another reason is only retried.
     */
    default void loginRefused(int consecutive) {}
  }

  private static final Set<String> PRIORITY_KEYS =
      Set.of("google.delivered_priority", "google.original_priority", "google.priority", "google.priority_reduced");

  /** A DataMessageStanza. {@code category} is the package it is for, {@code from} the sender ID or topic. */
  public record Message(String id, String persistentId, String from, String category, String collapseKey,
      Map<String, String> data, byte[] rawData, int ttlSeconds, long sentTime) {
    /**
     * The extras of the {@code com.google.android.c2dm.intent.RECEIVE} broadcast that delivers this message, as
     * Play services fills them. Values are String, Long, Integer or byte[].
     */
    public Map<String, Object> extras() {
      Map<String, Object> extras = new LinkedHashMap<>();
      if (from != null) extras.put("from", from);
      String messageId = persistentId != null ? persistentId : id;
      if (messageId != null) extras.put("google.message_id", messageId);
      if (sentTime != 0) extras.put("google.sent_time", sentTime);
      if (ttlSeconds != 0) extras.put("google.ttl", ttlSeconds);
      if (collapseKey != null) extras.put("collapse_key", collapseKey);
      if (rawData != null) {
        extras.put("gcm.rawData64", Base64.getMimeEncoder().encodeToString(rawData));
        extras.put("rawData", rawData);
      }
      data.forEach((key, value) -> {
        // "from" and google.* (but not google.c.*) are Play services' to set, not the sender's. The priority ones are
        // Google's server's (no sender can send google.*), and Play services passes them on.
        if (!key.equalsIgnoreCase("from")
            && (!key.regionMatches(true, 0, "google.", 0, 7) || key.regionMatches(true, 0, "google.c.", 0, 9)
                || PRIORITY_KEYS.contains(key))) {
          extras.put(key, value);
        }
      });
      // Told only the sender's priority, the delivery had it: RemoteMessage.getPriority() reads delivered_priority.
      if (extras.get("google.original_priority") instanceof String original
          && !extras.containsKey("google.priority_reduced")) {
        extras.putIfAbsent("google.delivered_priority", original);
      }
      return extras;
    }
  }

  private final Https https;
  private final Credentials store;
  private final Listener listener;
  private final BooleanSupplier online;
  /** How long the connection may be quiet before a ping, and how long a ping may go unanswered. */
  private final int heartbeatMillis;
  private final int ackTimeoutMillis;
  private final long firstBackoffMillis;

  private final Object lock = new Object();
  private Thread thread; // guarded by lock
  private Socket socket; // guarded by lock; the TCP socket under TLS, closed to interrupt connect, read and write
  private boolean closed; // guarded by lock
  private boolean retryNow; // guarded by lock
  private volatile boolean connected;
  private volatile long heartbeatsAcked;

  // The thread's own, per connection.
  private OutputStream out;
  private int received;
  private int ids;

  /** ONLINE is asked before each connection attempt; going offline also needs {@link #reconnect} to drop one. */
  public Mcs(Credentials store, Listener listener, BooleanSupplier online) {
    this(Https.GOOGLE, store, listener, online);
  }

  Mcs(Https https, Credentials store, Listener listener, BooleanSupplier online) {
    this(https, store, listener, online, 4 * 60_000, 60_000, FIRST_BACKOFF_MILLIS);
  }

  Mcs(Https https, Credentials store, Listener listener, BooleanSupplier online, int heartbeatMillis,
      int ackTimeoutMillis, long firstBackoffMillis) {
    this.https = https;
    this.store = store;
    this.listener = listener;
    this.online = online;
    this.heartbeatMillis = heartbeatMillis;
    this.ackTimeoutMillis = ackTimeoutMillis;
    this.firstBackoffMillis = firstBackoffMillis;
  }

  /** Starts the thread; returns at once. Does nothing when started or closed already. */
  public void start() {
    synchronized (lock) {
      if (closed || thread != null) return;
      thread = new Thread(this::run, "apksim-gms-mcs");
      thread.setDaemon(true);
      thread.start();
    }
  }

  /** Whether the server has accepted a login on the connection open now. */
  public boolean connected() {
    return connected;
  }

  long heartbeatsAcked() {
    return heartbeatsAcked;
  }

  /** Drops the connection and tries again without waiting (after the network or the device's credentials changed). */
  public void reconnect() {
    synchronized (lock) {
      retryNow = true;
      closeQuietly(socket);
      lock.notifyAll();
    }
  }

  /**
   * Ends the connection and the thread, for good. Returns at once, so the main thread may call it: a thread inside a
   * name lookup, the listener or a delay of the network conditions ends when that returns.
   */
  @Override
  public void close() {
    synchronized (lock) {
      closed = true;
      connected = false;
      closeQuietly(socket);
      lock.notifyAll();
    }
  }

  private static void closeQuietly(Socket s) {
    if (s == null) return;
    try {
      s.close();
    } catch (IOException ignored) {
      // closing is all that was asked
    }
  }

  private boolean isClosed() {
    synchronized (lock) {
      return closed;
    }
  }

  private void run() {
    long backoff = firstBackoffMillis;
    int refused = 0;
    while (!isClosed()) {
      synchronized (lock) {
        retryNow = false; // a reconnect() asked before this attempt is this attempt
      }
      if (!online.getAsBoolean()) {
        pause(1000);
        continue;
      }
      String reason;
      try {
        session();
        reason = "server closed the connection";
      } catch (LoginRefused e) {
        reason = e.getMessage();
        if (e.code == AUTHENTICATION_FAILED) listener.loginRefused(++refused);
      } catch (IOException | RuntimeException e) {
        reason = e.toString();
      }
      if (connected) {
        backoff = firstBackoffMillis;
        refused = 0;
      }
      connected = false;
      boolean asked;
      synchronized (lock) {
        if (closed) break;
        asked = retryNow;
      }
      listener.disconnected(reason, asked ? 0 : backoff);
      backoff = pause(backoff) ? firstBackoffMillis : Math.min(backoff * 2, MAX_BACKOFF_MILLIS);
    }
  }

  /** Waits, unless close() or reconnect() ends the wait; true for reconnect(). */
  private boolean pause(long millis) {
    synchronized (lock) {
      long until = System.nanoTime() + millis * 1_000_000;
      long left = millis;
      while (!closed && !retryNow && left > 0) {
        try {
          lock.wait(left);
        } catch (InterruptedException e) {
          closed = true;
        }
        left = (until - System.nanoTime()) / 1_000_000;
      }
      boolean asked = retryNow;
      retryNow = false;
      return asked;
    }
  }

  private static final class LoginRefused extends IOException {
    private final int code;

    LoginRefused(int code, String message) {
      super("login refused: " + code + " " + message);
      this.code = code;
    }
  }

  /** One connection, from dialling to its end: returns when the server says Close, else throws. */
  private void session() throws IOException {
    Checkin.Result device = store.device();
    if (device == null) throw new IOException("not checked in");
    Line line = dial();
    OwnConnection seen = null;
    boolean secured = false;
    try (SSLSocket ssl = line.tls()) {
      ssl.setSoTimeout(ackTimeoutMillis);
      ssl.startHandshake();
      secured = true;
      if (!online.getAsBoolean()) throw new IOException("offline");
      seen = OwnConnection.observe(line.tcp(), ssl, HOST, line.port(), line.connectMillis());
      out = ssl.getOutputStream();
      InputStream from = ssl.getInputStream();
      if (seen != null) {
        out = seen.counting(out);
        from = seen.counting(from);
      }
      received = 0;
      InputStream in = new BufferedInputStream(from);
      List<String> repeated = new ArrayList<>(store.persistentIds());
      login(device, repeated);
      int version = in.read();
      if (version < 0) throw new EOFException("closed before the login answer");
      boolean pinged = false;
      int quiet = ackTimeoutMillis; // until the login is answered
      while (true) {
        ssl.setSoTimeout(pinged ? ackTimeoutMillis : quiet);
        int tag;
        try {
          tag = in.read();
        } catch (SocketTimeoutException e) {
          if (pinged || !connected) throw e;
          Proto.Writer ping = new Proto.Writer();
          ping.varint(2, received);
          send(HEARTBEAT_PING, ping);
          pinged = true;
          continue;
        }
        if (tag < 0) throw new EOFException("connection closed");
        ssl.setSoTimeout(ackTimeoutMillis);
        long size = Proto.readVarint(in);
        if (size < 0 || size > MAX_MESSAGE_BYTES) throw new IOException("message of " + size + " bytes");
        byte[] body = in.readNBytes((int) size);
        if (body.length != size) throw new EOFException("connection closed inside a message");
        received++;
        pinged = false;
        switch (tag) {
          case LOGIN_RESPONSE -> {
            int interval = loggedIn(body);
            quiet = interval > 0
                ? Math.clamp(interval, Math.min(MIN_HEARTBEAT_MILLIS, heartbeatMillis), heartbeatMillis)
                : heartbeatMillis;
            store.removePersistentIds(repeated);
            connected = true;
            listener.connected();
          }
          case HEARTBEAT_PING -> {
            Proto.Writer ack = new Proto.Writer();
            ack.varint(2, received);
            send(HEARTBEAT_ACK, ack);
          }
          case HEARTBEAT_ACK -> heartbeatsAcked++;
          case DATA_MESSAGE -> data(body);
          case CLOSE -> {
            if (seen != null) seen.end(true, null);
            return;
          }
          case STREAM_ERROR -> throw new IOException("stream error from the server");
          default -> {
            // IQ stanzas (the server's acks) and anything newer need no answer.
          }
        }
      }
    } catch (IOException e) {
      // No reason for one this side ended: close(), reconnect() or going offline.
      boolean calledOff;
      synchronized (lock) {
        calledOff = closed || retryNow || !online.getAsBoolean();
      }
      if (seen != null) seen.end(false, calledOff ? null : e.toString());
      else if (!secured && !calledOff && !Net.closedHere(line.tcp())) {
        OwnConnection.failed(HOST, line.port(), "TLS handshake: " + e);
      }
      throw e;
    } finally {
      synchronized (lock) {
        closeQuietly(socket);
        socket = null;
      }
    }
  }

  /** A connected TCP socket, the TLS over it (its handshake to come), the port that answered and how long that took. */
  private record Line(Socket tcp, SSLSocket tls, int port, long connectMillis) {}

  /** TLS over a TCP socket close() can reach from the start, on the first port that answers. */
  private Line dial() throws IOException {
    IOException failure = null;
    for (int port : PORTS) {
      Socket tcp = Https.socket();
      synchronized (lock) {
        // Not the next port once close(), reconnect() or going offline has ended the attempt on the last one.
        if (closed || retryNow || !online.getAsBoolean()) throw new IOException("the connection attempt was called off");
        socket = tcp;
      }
      try {
        long t0 = System.nanoTime();
        https.connect(tcp, HOST, port, CONNECT_TIMEOUT_MILLIS);
        long millis = (System.nanoTime() - t0) / 1_000_000;
        return new Line(tcp, https.wrap(tcp, HOST, port), port, millis);
      } catch (IOException e) {
        closeQuietly(tcp);
        failure = e;
      }
    }
    throw failure;
  }

  private void login(Checkin.Result device, List<String> persistentIds) throws IOException {
    String id = Long.toString(device.androidId());
    Proto.Writer request = new Proto.Writer()
        .string(1, "apksim") // id
        .string(2, "mcs.android.com")
        .string(3, id) // user
        .string(4, id) // resource
        .string(5, Long.toString(device.securityToken()))
        .string(6, "android-" + Long.toHexString(device.androidId()))
        .message(8, new Proto.Writer().string(1, "new_vc").string(2, "1"));
    for (String persistentId : persistentIds) request.string(10, persistentId);
    request.varint(12, 0) // adaptive_heartbeat
        .varint(14, 1) // use_rmq2
        .varint(16, 2) // auth_service ANDROID_ID
        .varint(17, 1); // network_type
    out.write(VERSION);
    send(LOGIN_REQUEST, request);
  }

  /** The server's heartbeat interval in ms, or 0; throws for a refused login. */
  private static int loggedIn(byte[] body) throws IOException {
    int interval = 0;
    Proto.Reader r = new Proto.Reader(body);
    while (r.next()) {
      switch (r.field()) {
        case 3 -> {
          Proto.Reader error = r.message();
          int code = 0;
          String message = "";
          while (error.next()) {
            switch (error.field()) {
              case 1 -> code = (int) error.varint();
              case 2 -> message = error.string();
              default -> error.skip();
            }
          }
          throw new LoginRefused(code, message);
        }
        case 7 -> {
          Proto.Reader config = r.message();
          while (config.next()) {
            if (config.field() == 3) interval = (int) config.varint();
            else config.skip();
          }
        }
        default -> r.skip();
      }
    }
    return interval;
  }

  private void data(byte[] body) throws IOException {
    Message message = decode(body);
    boolean self = SELF_CATEGORY.equals(message.category());
    String persistentId = message.persistentId();
    if (self) {
      if (message.data().containsKey("IdleNotification")) notIdle();
    } else if (persistentId == null || !store.persistentIds().contains(persistentId)) {
      listener.message(message);
    }
    if (persistentId == null) return;
    store.addPersistentId(persistentId);
    Proto.Writer ack = new Proto.Writer()
        .varint(2, 1) // type SET
        .string(3, "")
        .message(7, new Proto.Writer().varint(1, STREAM_ACK_EXTENSION).bytes(2, new byte[0]))
        .varint(10, received); // last_stream_id_received
    send(IQ_STANZA, ack);
  }

  private void notIdle() throws IOException {
    Proto.Writer reply = new Proto.Writer()
        .string(2, Integer.toHexString(++ids))
        .string(3, "gcm@android.com")
        .string(5, SELF_CATEGORY)
        .message(7, new Proto.Writer().string(1, "IdleNotification").string(2, "false"))
        .varint(11, received)
        .varint(17, 0)
        .varint(18, System.currentTimeMillis() / 1000);
    send(DATA_MESSAGE, reply);
  }

  // DataMessageStanza, by mcs.proto's field numbers.
  private static Message decode(byte[] body) throws IOException {
    String id = null;
    String persistentId = null;
    String from = null;
    String category = null;
    String collapseKey = null;
    Map<String, String> data = new LinkedHashMap<>();
    byte[] rawData = null;
    int ttl = 0;
    long sent = 0;
    Proto.Reader r = new Proto.Reader(body);
    while (r.next()) {
      switch (r.field()) {
        case 2 -> id = r.string();
        case 3 -> from = r.string();
        case 5 -> category = r.string();
        case 6 -> collapseKey = r.string();
        case 7 -> {
          Proto.Reader entry = r.message();
          String key = null;
          String value = "";
          while (entry.next()) {
            switch (entry.field()) {
              case 1 -> key = entry.string();
              case 2 -> value = entry.string();
              default -> entry.skip();
            }
          }
          if (key != null) data.put(key, value);
        }
        case 9 -> persistentId = r.string();
        case 17 -> ttl = (int) r.varint();
        case 18 -> sent = r.varint();
        case 21 -> rawData = r.bytes();
        default -> r.skip();
      }
    }
    return new Message(id, persistentId, from, category, collapseKey, data, rawData, ttl, sent);
  }

  private void send(int tag, Proto.Writer message) throws IOException {
    byte[] body = message.toByteArray();
    ByteArrayOutputStream frame = new ByteArrayOutputStream(body.length + 6);
    frame.write(tag);
    Proto.writeVarint(frame, body.length);
    frame.write(body);
    frame.writeTo(out);
    out.flush();
  }
}
