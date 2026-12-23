#!/usr/bin/env python3
"""Checks real FCM's protocol code (dev.apksim.gms.fcm) against TLS servers of its own on the loopback: nothing reaches
Google, and it takes some seconds.

    scripts/build.sh && python3 scripts/gms-fcm-loopback-check.py

Checkin and register3: the answers, a 401 refusal, oversized and cut-off answers, a certificate for another name, a
certificate the JDK does not trust, and that what an app sets for its own HTTPS (default factory and verifier, cookies,
proxy selector) changes none of it. MCS: login, a message and its ack, no second delivery, the port fallback, going
offline in the middle of an attempt, refusals by error code, a server's tiny heartbeat interval, and close(). The
credential files: a damaged one is set aside; what `--fresh` and Wipe Data leave of a slot's (dev.apksim.Storage), so
that the next token request asks for no new checkin; `gms fcm forget-device`'s deletion. The app's network tap, with a
recording: the checkin, register3 and MCS connections are in it and none of the credentials or tokens, also with
`--network-redact -authorization`; the network conditions slow and drop the connections, and `--network-host` moves none
of them. The certificates are made with the JDK's keytool in a temporary folder.
"""
import os
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

HARNESS = r"""
package dev.apksim.gms.fcm;

import dev.apksim.FreshSlot;
import dev.apksim.net.Net;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.CookieHandler;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

public final class LoopbackCheck {
  private static final Checkin.Device DEVICE = new Checkin.Device("f", "h", "b", "", "u", 1, "p", "d", 36, "m", "mf",
      "ID", "en_US", "UTC");
  private static final Register.App APP = new Register.App("a.b", "00", 1, "1.0", 36);

  public static void main(String[] args) throws Exception {
    Path dir = Path.of(args[0]);
    KeyStore right = keys(dir.resolve("right.p12"));
    KeyStore wrong = keys(dir.resolve("wrong.p12"));
    KeyStore trust = KeyStore.getInstance("PKCS12"); // both certificates: the wrong one fails on its name alone
    trust.load(null, null);
    trust.setCertificateEntry("right", right.getCertificate("right"));
    trust.setCertificateEntry("wrong", wrong.getCertificate("wrong"));
    SSLContext server = context(right);
    SSLContext other = context(wrong);
    appSetsItsDefaults();
    http(server, other, trust);
    mcs(server, other, trust, dir);
    credentials(dir.resolve("damaged"));
    fresh(server, trust, dir.resolve("slot.device"));
    tap(server, trust, dir); // last: it turns the network layer on
    System.exit(0);
  }

  // ------------------------------------------------------------------ checkin and register3

  private static Handler answering(BlockingQueue<String> requests, BlockingQueue<byte[]> answers) {
    return socket -> {
      InputStream in = new BufferedInputStream(socket.getInputStream());
      StringBuilder head = new StringBuilder();
      while (!head.toString().endsWith("\r\n\r\n")) {
        int b = in.read();
        if (b < 0) return;
        head.append((char) b);
      }
      int length = Integer.parseInt(head.toString().split("Content-Length: ")[1].split("\r\n")[0]);
      requests.add(head + new String(in.readNBytes(length), StandardCharsets.ISO_8859_1));
      socket.getOutputStream().write(answers.take());
      socket.getOutputStream().flush();
    };
  }

  private static void http(SSLContext right, SSLContext wrong, KeyStore trust) throws Exception {
    BlockingQueue<String> requests = new LinkedBlockingQueue<>();
    BlockingQueue<byte[]> answers = new LinkedBlockingQueue<>();
    Handler serve = answering(requests, answers);
    try (Server google = new Server(right, serve); Server other = new Server(wrong, serve)) {
      Https https = google.https(trust);

      byte[] checkin = new Proto.Writer().string(4, "digest-1").fixed64(7, 1234567890123L).fixed64(8, 987654321L)
          .toByteArray();
      answers.add(answer(200, "Content-Encoding: gzip\r\n", gzip(checkin)));
      Checkin.Result device = Checkin.request(https, DEVICE, null);
      check(device.androidId() == 1234567890123L && device.securityToken() == 987654321L
          && device.digest().equals("digest-1"), "checkin: a gzipped answer is read");
      String sent = requests.take();
      check(sent.startsWith("POST /checkin HTTP/1.0\r\nHost: android.clients.google.com\r\n")
          && !sent.contains("Cookie"), "checkin: an HTTP/1.0 POST without the app's cookies, past its proxy selector");

      answers.add(answer(200, "", "token=the-token\n".getBytes()));
      check(Register.register(https, device, DEVICE, APP, "1", Map.of("appid", "fid")).equals("the-token"),
          "register3: the token");
      sent = requests.take();
      check(sent.contains("Authorization: AidLogin 1234567890123:987654321\r\n") && sent.contains("X-appid=fid")
          && sent.contains("app=a.b"), "register3: the device's authorization and the client's extras");

      answers.add(answer(401, "", "Error=AUTHENTICATION_FAILED\n".getBytes()));
      String code = null;
      try {
        Register.register(https, device, DEVICE, APP, "1", Map.of());
      } catch (Register.Rejected e) {
        code = e.code();
      }
      check("AUTHENTICATION_FAILED".equals(code), "register3: the Error= of a 401 answer is read: " + code);

      answers.add(answer(200, "", "deleted=a.b\n".getBytes()));
      Register.unregister(https, device, DEVICE, APP, "1", Map.of());
      requests.clear();

      answers.add(answer(200, "Content-Encoding: gzip\r\n", gzip(new byte[(4 << 20) + 1])));
      refused(() -> Checkin.request(https, DEVICE, null), "an answer over 4 MiB once decompressed is refused");
      answers.add("HTTP/1.0 200 OK\r\nContent-Length: 100\r\n\r\nshort".getBytes());
      refused(() -> Checkin.request(https, DEVICE, null), "a cut-off answer is refused");
      requests.clear();

      refused(() -> Register.register(other.https(trust), device, DEVICE, APP, "1", Map.of()),
          "a certificate for another name is refused");
      refused(() -> Register.register(google.https(null), device, DEVICE, APP, "1", Map.of()),
          "a certificate the JDK does not trust is refused");
      check(requests.poll(200, TimeUnit.MILLISECONDS) == null, "neither got the request or its authorization");
    }
  }

  private static byte[] answer(int status, String headers, byte[] body) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(("HTTP/1.0 " + status + " X\r\n" + headers + "Content-Length: " + body.length + "\r\n\r\n").getBytes());
    out.write(body);
    return out.toByteArray();
  }

  private static byte[] gzip(byte[] body) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
      gzip.write(body);
    }
    return out.toByteArray();
  }

  // ------------------------------------------------------------------ MCS

  /** One connection of the MCS server: the client's login read, then frames either way. */
  private record Push(SSLSocket socket, InputStream in, byte[] login) {
    void send(int tag, Proto.Writer message) throws IOException {
      byte[] body = message.toByteArray();
      ByteArrayOutputStream frame = new ByteArrayOutputStream();
      frame.write(tag);
      Proto.writeVarint(frame, body.length);
      frame.write(body);
      frame.writeTo(socket.getOutputStream());
      socket.getOutputStream().flush();
    }

    void answerLogin(Proto.Writer response) throws IOException {
      socket.getOutputStream().write(41);
      send(3, response);
    }

    /** The next frame's tag, its body read and dropped. */
    int frame() throws IOException {
      int tag = in.read();
      if (tag >= 0) in.readNBytes((int) Proto.readVarint(in));
      return tag;
    }

    List<String> persistentIds() throws IOException {
      List<String> ids = new ArrayList<>();
      Proto.Reader r = new Proto.Reader(login);
      while (r.next()) {
        if (r.field() == 10) ids.add(r.string());
        else r.skip();
      }
      return ids;
    }
  }

  private interface Script {
    void run(Push push) throws Exception;
  }

  private static final class Events implements Mcs.Listener {
    final List<Mcs.Message> messages = new CopyOnWriteArrayList<>();
    final List<Integer> refusals = new CopyOnWriteArrayList<>();
    final AtomicInteger logins = new AtomicInteger();
    final AtomicInteger ends = new AtomicInteger();

    @Override public void message(Mcs.Message message) {
      messages.add(message);
    }

    @Override public void connected() {
      logins.incrementAndGet();
    }

    @Override public void disconnected(String reason, long retryInMillis) {
      ends.incrementAndGet();
    }

    @Override public void loginRefused(int consecutive) {
      refusals.add(consecutive);
    }
  }

  private static void mcs(SSLContext right, SSLContext wrong, KeyStore trust, Path dir) throws Exception {
    BlockingQueue<Script> scripts = new LinkedBlockingQueue<>();
    Handler serve = socket -> {
      InputStream in = new BufferedInputStream(socket.getInputStream());
      if (in.read() != 41 || in.read() != 2) return;
      byte[] login = in.readNBytes((int) Proto.readVarint(in));
      Script script = scripts.poll(5, TimeUnit.SECONDS);
      if (script != null) script.run(new Push(socket, in, login));
    };
    Credentials store = new Credentials(dir.resolve("private"), System.out::println);
    store.saveDevice(new Checkin.Result(1234567890123L, 987654321L, "d", System.currentTimeMillis()));
    Proto.Writer data = new Proto.Writer().string(3, "123").string(5, "a.b").string(9, "p1")
        .message(7, new Proto.Writer().string(1, "k").string(2, "v"));

    try (Server google = new Server(right, serve); Server other = new Server(wrong, serve)) {
      Events events = new Events();
      BlockingQueue<String> seen = new LinkedBlockingQueue<>();
      scripts.add(push -> {
        push.answerLogin(new Proto.Writer().string(1, "ok"));
        push.send(8, data);
        seen.add("first ack " + push.frame());
        push.send(8, data);
        seen.add("second ack " + push.frame());
        push.send(4, new Proto.Writer()); // Close
      });
      scripts.add(push -> {
        seen.add("repeated " + push.persistentIds());
        push.answerLogin(new Proto.Writer().string(1, "ok").message(7, new Proto.Writer().varint(3, 1)));
        push.socket().setSoTimeout(700);
        try {
          seen.add("a ping: " + push.frame());
        } catch (SocketTimeoutException e) {
          seen.add("quiet");
        }
        push.frame(); // until the client goes
      });
      // The first port has nothing listening on it, so the second is used.
      Https https = new Https(trust, (host, port) -> port == 443 ? google.address() : nothing());
      try (Mcs mcs = new Mcs(https, store, events, () -> true, 60_000, 5_000, 50)) {
        mcs.start();
        check("first ack 7".equals(seen.poll(5, TimeUnit.SECONDS)), "MCS: logged in on the second port, message acked");
        check("second ack 7".equals(seen.poll(5, TimeUnit.SECONDS)) && events.messages.size() == 1
            && events.messages.get(0).data().equals(Map.of("k", "v")), "MCS: a redelivery is acked, not handed on");
        check("repeated [p1]".equals(seen.poll(5, TimeUnit.SECONDS)), "MCS: the next login repeats the message ID");
        check("quiet".equals(seen.poll(5, TimeUnit.SECONDS)), "MCS: a 1 ms heartbeat interval is raised, no ping");
        long before = System.nanoTime();
        mcs.close();
        check(System.nanoTime() - before < 500_000_000L && !mcs.connected(), "close() returns at once");
        check(await(() -> threads() == 0), "close() ends the thread");
      }

      // Refusals: only the authentication error counts.
      for (int code : new int[] {401, 503}) {
        Events refused = new Events();
        for (int i = 0; i < 3; i++) {
          scripts.add(push -> push.answerLogin(new Proto.Writer().string(1, "no")
              .message(3, new Proto.Writer().varint(1, code).string(2, "no"))));
        }
        try (Mcs mcs = new Mcs(google.https(trust), store, refused, () -> true, 60_000, 5_000, 20)) {
          mcs.start();
          check(await(() -> refused.ends.get() >= 3), "MCS: retried after error " + code);
        }
        check(refused.refusals.equals(code == 401 ? List.of(1, 2, 3) : List.of()),
            "MCS: error " + code + " counts as refused credentials " + refused.refusals);
        scripts.clear();
        await(() -> threads() == 0);
      }

      // Offline while the first port is being dialled: the second is not tried.
      AtomicBoolean online = new AtomicBoolean(true);
      AtomicInteger fallbacks = new AtomicInteger();
      Mcs[] caught = new Mcs[1];
      Events offline = new Events();
      Https cut = new Https(trust, (host, port) -> {
        if (port == 5228) {
          online.set(false);
          caught[0].reconnect();
        } else {
          fallbacks.incrementAndGet();
        }
        return google.address();
      });
      try (Mcs mcs = new Mcs(cut, store, offline, online::get, 60_000, 5_000, 20)) {
        caught[0] = mcs;
        mcs.start();
        check(await(() -> offline.ends.get() >= 1), "MCS: the attempt ends");
        Thread.sleep(300);
        check(fallbacks.get() == 0 && offline.logins.get() == 0 && !mcs.connected(),
            "MCS: offline during the first port's connect: no second port, not connected");
      }
      await(() -> threads() == 0);

      Events named = new Events();
      try (Mcs mcs = new Mcs(other.https(trust), store, named, () -> true, 60_000, 5_000, 20)) {
        mcs.start();
        check(await(() -> named.ends.get() >= 1) && named.logins.get() == 0, "MCS: another name is refused");
      }
    }
  }

  // ------------------------------------------------------------------ the credential files

  private static void credentials(Path dir) throws Exception {
    Files.createDirectories(dir);
    List<String> log = new ArrayList<>();
    Credentials store = new Credentials(dir, log::add);
    Path registration = Files.createDirectories(dir.resolve("device"));
    for (String damaged : new String[] {"androidId=\\u12", "androidId=x\ndigest=d", "androidId=1"}) {
      Files.writeString(registration.resolve("checkin.properties"), damaged);
      check(store.device() == null && !Files.exists(registration.resolve("checkin.properties"))
          && Files.exists(registration.resolve("checkin.properties.corrupt")), "a damaged checkin.properties is set aside");
    }
    Files.writeString(dir.resolve("fcm-real.properties"), "a.b|1=when token");
    check(store.registrations().isEmpty() && Files.exists(dir.resolve("fcm-real.properties.corrupt")),
        "a damaged fcm-real.properties is set aside");
    store.saveRegistration(new Credentials.Registration("a.b", "1", "t", 1));
    check(store.registrations().size() == 1 && log.size() == 4, "and a new one is written; each was logged");
  }

  // ------------------------------------------------------------------ --fresh

  private static void fresh(SSLContext right, KeyStore trust, Path slot) throws Exception {
    Path secrets = slot.resolve("gms/private");
    Credentials store = new Credentials(secrets, System.out::println);
    Checkin.Result device = new Checkin.Result(1234567890123L, 987654321L, "d", System.currentTimeMillis());
    store.saveDevice(device);
    store.addPersistentId("p9");
    // As an earlier build left them: beside the tokens.
    for (String name : new String[] {"checkin.properties", "mcs.properties"}) {
      Files.move(secrets.resolve("device").resolve(name), secrets.resolve(name));
    }
    FreshSlot.launch(slot, false, false);
    check(device.equals(store.device()) && store.persistentIds().contains("p9")
        && !Files.exists(secrets.resolve("checkin.properties")), "a launch moves the registration to its own folder");

    store.saveRegistration(new Credentials.Registration("a.b", "1", "t", 1));
    Files.writeString(slot.resolve("gms/signin.properties"), "x=y");
    FreshSlot.launch(slot, true, false);
    check(store.registrations().isEmpty() && !Files.exists(slot.resolve("gms/signin.properties")),
        "--fresh empties the device folder: no token");
    check(mode(secrets.resolve("device/checkin.properties")).equals("rw-------")
        && mode(secrets.resolve("device")).equals("rwx------"), "the registration stays, for its owner alone");
    BlockingQueue<String> requests = new LinkedBlockingQueue<>();
    try (Server google = new Server(right, answering(requests, new LinkedBlockingQueue<>()))) {
      check(device.equals(Checkin.ensure(google.https(trust), store, DEVICE)) && requests.isEmpty(),
          "after --fresh a token request uses the device it had: no new checkin");
    }

    store.saveRegistration(new Credentials.Registration("a.b", "1", "t", 1));
    // A damaged file of an earlier build's, and one a killed process half wrote.
    for (String left : new String[] {"checkin.properties.corrupt", "device/checkin.properties1.tmp"}) {
      Files.writeString(secrets.resolve(left), "securityToken=987654321");
    }
    // Sign-in's, in the same folder (dev.apksim.gms.signin.PrivateList).
    String[] signIn = {"passwords.json", "passwords.json.corrupt", "passkeys.json", "passkeys.json1.tmp"};
    for (String name : signIn) Files.writeString(secrets.resolve(name), "[]");
    int before = store.generation();
    check(store.forgetDevice() && store.device() == null && store.registrations().isEmpty()
        && store.persistentIds().isEmpty() && !store.forgetDevice(), "forget-device deletes the device and its tokens");
    check(!Files.exists(secrets.resolve("checkin.properties.corrupt"))
        && !Files.exists(secrets.resolve("device/checkin.properties1.tmp")), "and damaged and half-written files");
    check(Arrays.stream(signIn).allMatch(name -> Files.exists(secrets.resolve(name))),
        "passwords.json and passkeys.json stay after forget-device");
    check(!store.saveDevice(device, before)
        && !store.saveRegistration(new Credentials.Registration("a.b", "1", "t", 1), before)
        && store.device() == null && store.registrations().isEmpty(),
        "a request made before forget-device saves nothing");

    store.saveDevice(device);
    FreshSlot.launch(slot, true, true);
    check(store.device() == null, "Wipe Data takes the registration too");
  }

  private static String mode(Path path) throws IOException {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
  }

  // ------------------------------------------------------------------ the app's network tap and conditions

  private static void tap(SSLContext right, KeyStore trust, Path dir) throws Exception {
    Path har = dir.resolve("tap.har");
    System.setProperty("apksim.network", "record:" + har);
    System.setProperty("apksim.networkRedact", "-authorization"); // the device's is blanked all the same
    // Where --network-host sends Google's name, and one DNS does not have: nothing of apksim's own may arrive there.
    ServerSocket elsewhere = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    AtomicInteger strays = new AtomicInteger();
    daemon(() -> {
      while (true) {
        try {
          elsewhere.accept().close();
        } catch (IOException e) {
          return;
        }
        strays.incrementAndGet();
      }
    });
    String there = "=127.0.0.1:" + elsewhere.getLocalPort();
    System.setProperty("apksim.networkHost", "android.clients.google.com" + there + ",own.invalid" + there);
    Net.configure();
    check(new InetSocketAddress("own.invalid", 443).getAddress().getHostAddress().startsWith("198.18.")
        && Net.ownAddress("own.invalid", 443).isUnresolved(), "a mapped name's placeholder is not given to apksim's own");
    BlockingQueue<String> requests = new LinkedBlockingQueue<>();
    BlockingQueue<byte[]> answers = new LinkedBlockingQueue<>();
    BlockingQueue<Script> scripts = new LinkedBlockingQueue<>();
    Handler push = socket -> {
      InputStream in = new BufferedInputStream(socket.getInputStream());
      if (in.read() != 41 || in.read() != 2) return;
      byte[] login = in.readNBytes((int) Proto.readVarint(in));
      Script script = scripts.poll(5, TimeUnit.SECONDS);
      if (script != null) script.run(new Push(socket, in, login));
    };
    try (Server google = new Server(right, answering(requests, answers)); Server mtalk = new Server(right, push)) {
      Https https = google.https(trust);
      byte[] checkin = new Proto.Writer().string(4, "digest-1").fixed64(7, 1111222233334444L)
          .fixed64(8, 5555666677778888L).toByteArray();
      answers.add(answer(200, "Content-Encoding: gzip\r\n", gzip(checkin)));
      Checkin.Result device = Checkin.request(https, DEVICE, null);
      answers.add(answer(200, "", "token=push-token-secret\n".getBytes()));
      check(Register.register(https, device, DEVICE, APP, "1",
              Map.of("appid", "fid-secret", "Goog-Firebase-Installations-Auth", "fis-secret"))
          .equals("push-token-secret"), "tap on: register3 answers as before");
      String sent = String.join("\n", requests);
      check(sent.contains("AidLogin 1111222233334444:5555666677778888") && sent.contains("fis-secret"),
          "tap on: the server gets the credentials, not what is recorded");

      Credentials store = new Credentials(dir.resolve("tapped"), System.out::println);
      store.saveDevice(device);
      Events events = new Events();
      for (int i = 0; i < 2; i++) {
        scripts.add(p -> {
          p.answerLogin(new Proto.Writer().string(1, "ok"));
          while (p.frame() >= 0) {
            // until the client goes
          }
        });
      }
      try (Mcs mcs = new Mcs(new Https(trust, (host, port) -> mtalk.address()), store, events, () -> true, 60_000, 5_000, 20)) {
        mcs.start();
        check(await(() -> events.logins.get() == 1), "tap on: MCS logs in");
        check(Net.command(new String[] {"network", "3g"}).contains("3g") && await(() -> events.logins.get() == 2),
            "network 3g: the open MCS connection closes and the next one logs in through the shaping");
        long start = System.nanoTime();
        answers.add(answer(200, "", "token=push-token-secret\n".getBytes()));
        Register.register(https, device, DEVICE, APP, "1", Map.of());
        long took = (System.nanoTime() - start) / 1_000_000;
        check(took >= 600, "network 3g: register3 takes round trips of 300 ms: " + took + " ms");
        refused(() -> new Https(trust, Net::ownAddress).post("own.invalid", "/", Map.of(), new byte[0],
            new Https.Shown(body -> body, body -> body)), "network 3g: a mapped name DNS lacks is not connected");
        check(strays.get() == 0, "nothing went where --network-host sends the names, directly or shaped");
      }

      Net.command(new String[] {"network", "offline"});
      requests.clear();
      refused(() -> Register.register(https, device, DEVICE, APP, "1", Map.of()), "network offline: no connection");
      check(requests.poll(200, TimeUnit.MILLISECONDS) == null, "network offline: nothing reaches the server");
      Net.command(new String[] {"network", "online"});

      String saved = Net.command(new String[] {"network", "save"});
      String recorded = Files.readString(har);
      check(recorded.contains("https://android.clients.google.com/checkin")
          && recorded.contains("https://android.clients.google.com/c2dm/register3")
          && recorded.contains("REDACTED (checkin protobuf)") && recorded.contains("sender=1"),
          "recorded: checkin and register3 (" + saved + ")");
      check(recorded.contains("mtalk.google.com") && recorded.contains("opaque (not HTTP)"),
          "recorded: the MCS connection, with no bytes of it");
      for (String secret : new String[] {"1111222233334444", "5555666677778888", "push-token-secret", "fis-secret",
          "fid-secret"}) {
        check(!recorded.contains(secret), "not recorded: " + secret);
      }
    }
  }

  // ------------------------------------------------------------------ plumbing

  /** What an app may set for its own HTTPS, which must not reach these connections. */
  private static void appSetsItsDefaults() throws Exception {
    SSLContext all = SSLContext.getInstance("TLS");
    all.init(null, new TrustManager[] {new X509TrustManager() {
      @Override public void checkClientTrusted(X509Certificate[] chain, String type) {}
      @Override public void checkServerTrusted(X509Certificate[] chain, String type) {}
      @Override public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
      }
    }}, null);
    SSLContext.setDefault(all);
    HttpsURLConnection.setDefaultSSLSocketFactory(all.getSocketFactory());
    HttpsURLConnection.setDefaultHostnameVerifier((host, session) -> true);
    CookieHandler.setDefault(new CookieHandler() {
      @Override public Map<String, List<String>> get(URI uri, Map<String, List<String>> headers) {
        return Map.of("Cookie", List.of("app=cookie"));
      }
      @Override public void put(URI uri, Map<String, List<String>> headers) {}
    });
    ProxySelector.setDefault(new ProxySelector() {
      @Override public List<Proxy> select(URI uri) {
        return List.of(new Proxy(Proxy.Type.SOCKS, new InetSocketAddress("127.0.0.1", 9)));
      }
      @Override public void connectFailed(URI uri, SocketAddress address, IOException e) {}
    });
  }

  private interface Handler {
    void handle(SSLSocket socket) throws Exception;
  }

  private static final class Server implements AutoCloseable {
    private final SSLServerSocket socket;

    Server(SSLContext tls, Handler handler) throws IOException {
      socket = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
      daemon(() -> {
        while (true) {
          SSLSocket client;
          try {
            client = (SSLSocket) socket.accept();
          } catch (IOException e) {
            return;
          }
          daemon(() -> {
            try (client) {
              handler.handle(client);
            } catch (Exception e) {
              // the client went, or refused the certificate
            }
          });
        }
      });
    }

    InetSocketAddress address() {
      return new InetSocketAddress("127.0.0.1", socket.getLocalPort());
    }

    Https https(KeyStore trust) {
      return new Https(trust, (host, port) -> address());
    }

    @Override public void close() throws IOException {
      socket.close();
    }
  }

  private static void daemon(Runnable r) {
    Thread t = new Thread(r, "loopback");
    t.setDaemon(true);
    t.start();
  }

  private static InetSocketAddress nothing() {
    try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      return new InetSocketAddress("127.0.0.1", free.getLocalPort());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static KeyStore keys(Path file) throws Exception {
    return KeyStore.getInstance(file.toFile(), "changeit".toCharArray());
  }

  private static SSLContext context(KeyStore keys) throws Exception {
    KeyManagerFactory managers = KeyManagerFactory.getInstance("SunX509");
    managers.init(keys, "changeit".toCharArray());
    SSLContext tls = SSLContext.getInstance("TLS");
    tls.init(managers.getKeyManagers(), null, null);
    return tls;
  }

  private interface Request {
    void run() throws IOException;
  }

  private static void refused(Request request, String what) {
    try {
      request.run();
      check(false, what);
    } catch (IOException e) {
      check(true, what);
    }
  }

  private static void check(boolean ok, String what) {
    System.out.println((ok ? "ok   " : "FAIL ") + what);
    if (!ok) System.exit(1);
  }

  private static boolean await(BooleanSupplier condition) throws InterruptedException {
    for (int i = 0; i < 500 && !condition.getAsBoolean(); i++) Thread.sleep(10);
    return condition.getAsBoolean();
  }

  private static long threads() {
    return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("apksim-gms-")).count();
  }
}
"""


# Storage's step of a launch, package-private there.
FRESH_SLOT = r"""
package dev.apksim;

public final class FreshSlot {
  public static void launch(java.nio.file.Path device, boolean fresh, boolean wipe) throws java.io.IOException {
    Storage.prepareDeviceDir(device, fresh, wipe);
  }
}
"""


def main():
    jar = ROOT / "work" / "apksim.jar"
    jdk = subprocess.run(["bash", "-c", 'source "$ROOT/scripts/jdk.sh" && printf %s "$JDK"'],
                         env=dict(os.environ, ROOT=str(ROOT)), capture_output=True, text=True)
    if jdk.returncode or not jdk.stdout:
        sys.exit("gms-fcm-loopback-check: no JDK: " + jdk.stderr.strip())
    javac, java, keytool = (os.path.join(jdk.stdout, "bin", n) for n in ("javac", "java", "keytool"))
    with tempfile.TemporaryDirectory(prefix="apksim-gms-loopback-") as tmp:
        for name, names in (("right", "dns:android.clients.google.com,dns:mtalk.google.com"),
                            ("wrong", "dns:example.invalid")):
            subprocess.run([keytool, "-genkeypair", "-keystore", f"{tmp}/{name}.p12", "-storetype", "PKCS12",
                            "-storepass", "changeit", "-alias", name, "-keyalg", "RSA", "-keysize", "2048",
                            "-dname", f"CN={name}", "-ext", f"SAN={names}", "-validity", "2"],
                           check=True, capture_output=True)
        sources = [Path(tmp) / "LoopbackCheck.java", Path(tmp) / "FreshSlot.java"]
        for source, text in zip(sources, (HARNESS, FRESH_SLOT)):
            source.write_text(text)
        subprocess.run([javac, "-cp", str(jar), "-d", tmp, *map(str, sources)], check=True)
        # netCheckLoopback: the conditions reach the loopback servers, which stand in for Google's.
        sys.exit(subprocess.run([java, "-Dapksim.netCheckLoopback=true", "-cp", f"{jar}:{tmp}",
                                 "dev.apksim.gms.fcm.LoopbackCheck", tmp], timeout=60).returncode)


if __name__ == "__main__":
    main()
