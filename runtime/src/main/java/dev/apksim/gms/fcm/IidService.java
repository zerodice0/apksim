package dev.apksim.gms.fcm;

import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import dev.apksim.GmsGate;
import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCall;
import dev.apksim.gms.GmsService;

/**
 * Play services' {@code com.google.android.c2dm.intent.REGISTER} service: the Messenger FCM's client
 * ({@code com.google.android.gms.cloudmessaging}) asks for tokens through (docs/internals/play-services.md "FCM").
 * Same process, so a Message and its Bundles arrive as objects. Requests are answered one at a time on
 * {@code apksim-gms-iid}, which real FCM's requests to Google block.
 *
 * <p>It is bound with {@code --fcm off} too: the client of a Play services this new binds without asking anything first,
 * and only the service's answer can say there is no push ({@link #off}). Then nothing is started: no thread, file or
 * connection.
 */
public final class IidService implements GmsService {
  // Message.what of the client's requests.
  private static final int REGISTER = 1;
  private static final int MESSAGE_RECEIVED = 2;
  private static final int PROXY_RETENTION = 4;
  private static final int PROXIED_NOTIFICATION = 5;

  private Messenger messenger;

  @Override
  public synchronized IBinder connect(GmsCall call) {
    Gms gms = call.gms();
    String mode = GmsGate.fcm();
    if (mode.equals("off")) return messenger(gms, Looper.getMainLooper()).getBinder();  // nothing that can block
    if (mode.equals("real")) RealFcm.resume(gms);
    if (messenger == null) messenger = messenger(gms, worker(gms));
    return messenger.getBinder();
  }

  /** The looper of {@code apksim-gms-iid}, started at its first use: requests that may block are answered on it. */
  static Looper worker(Gms gms) {
    return gms.state(Worker.class, Worker::new).looper(gms);
  }

  private static final class Worker {
    private Looper looper;

    synchronized Looper looper(Gms gms) {
      if (looper == null) {
        HandlerThread thread = new HandlerThread("apksim-gms-iid");
        thread.setDaemon(true);
        thread.start();
        gms.onClose(thread::quit);
        looper = thread.getLooper();
      }
      return looper;
    }
  }

  private static Messenger messenger(Gms gms, Looper looper) {
    return new Messenger(new Handler(looper, request -> {
      answer(gms, request);
      return true;
    }));
  }

  /**
   * The reply: the request's what and arg1, and in its data {@code ack} for a one-way request (2 message received, 3
   * message handled: nothing to do; 4 proxy retention: kept), {@code data} for a two-way one (for 5 a proxied message
   * the app has not read, if any: NotificationProxy), or {@code unsupported}.
   */
  private static void answer(Gms gms, Message request) {
    Bundle envelope = request.getData();
    Bundle answer = new Bundle();
    int what = request.what;
    if (envelope.getBoolean("oneWay")) {
      answer.putBoolean(what >= MESSAGE_RECEIVED && what <= PROXY_RETENTION ? "ack" : "unsupported", true);
      Bundle data = envelope.getBundle("data");
      if (what == PROXY_RETENTION && data != null) NotificationProxy.retain(gms, data.getBoolean("proxy_retention"));
    } else if (what == REGISTER) {
      answer.putBundle("data", register(gms, envelope.getBundle("data")));
    } else if (what == PROXIED_NOTIFICATION) {
      answer.putBundle("data", NotificationProxy.next(gms));
    } else {
      answer.putBoolean("unsupported", true);
    }
    Message reply = Message.obtain();
    reply.what = what;
    reply.arg1 = request.arg1;
    reply.setData(answer);
    try {
      request.replyTo.send(reply);
    } catch (RemoteException e) {
      gms.log("fcm", "a reply was not delivered: " + e);
    }
  }

  /** A token request, a deletion ({@code delete}) or, from older clients, a topic subscription ({@code gcm.topic}). */
  static Bundle register(Gms gms, Bundle request) {
    if (request.getString("sender") == null) return result("error", "INVALID_PARAMETERS");
    return switch (GmsGate.fcm()) {
      case "local" -> LocalTokens.of(gms).answer(request);
      case "real" -> RealFcm.of(gms).answer(request);
      default -> result("error", off(request));
    };
  }

  /**
   * --fcm off's answer. A library that registers with Firebase Installations first (it names its Firebase app) and got
   * no auth token there, as with a made-up project, is refused as a phone's Play services refused it
   * ({@code FIS_AUTH_ERROR}); any other request is told there is no push service.
   */
  private static String off(Bundle request) {
    return request.containsKey("firebase-app-name-hash") && !request.containsKey("Goog-Firebase-Installations-Auth")
        ? "FIS_AUTH_ERROR" : "MISSING_INSTANCEID_SERVICE";
  }

  /** A result Bundle as the client reads it: {@code registration_id}, {@code unregistered} or {@code error}. */
  static Bundle result(String key, String value) {
    Bundle result = new Bundle();
    result.putString(key, value);
    return result;
  }
}
