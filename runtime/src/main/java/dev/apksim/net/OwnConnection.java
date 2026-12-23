package dev.apksim.net;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import javax.net.ssl.SSLSocket;

/**
 * A TLS connection apksim makes itself on the app's behalf (real FCM's, to Google), listed by the tap beside the app's
 * own. Connect it with {@link Net#connectOwn}. What it carries includes the credentials of this machine's simulated
 * device, so the tap never gets its bytes: the caller hands over only what may be kept, an HTTP exchange with its
 * secrets blanked ({@link #shown}), or only how many bytes went each way ({@link #counting}).
 */
public final class OwnConnection {
  private static final byte[] NONE = new byte[0];

  private final Tap.Conn conn;

  private OwnConnection(Tap.Conn conn) {
    this.conn = conn;
  }

  /** For TLS whose handshake is over, layered on `tcp`; null while the tap is off. */
  public static OwnConnection observe(Socket tcp, SSLSocket tls, String host, int port, long connectMs) {
    if (!Tap.on) return null;
    Tap.Conn c = Tap.open(tls, host, port, connectMs);
    c.own = true;
    c.relayed = Net.carried(tcp);
    c.established = true;
    return new OwnConnection(c);
  }

  /**
   * A connection to HOST that did not open past its TCP connect (a proxy's refusal, the TLS handshake): listed as a
   * failed connect is, which a failed TCP connect already does ({@link Net#connectOwn}).
   */
  public static void failed(String host, int port, String why) {
    if (Tap.on) Tap.connectFailed(host, port, why);
  }

  /** Bytes to record as sent (`out`) or received: the caller's own rendering, never what was on the wire. */
  public void shown(boolean out, byte[] bytes) {
    conn.feed(out, bytes, 0, bytes.length);
  }

  /** `in`, its bytes counted and none of them kept. For a protocol that is not HTTP, from its first byte. */
  public InputStream counting(InputStream in) {
    return new FilterInputStream(in) {
      @Override
      public int read() throws IOException {
        int b = super.read();
        if (b >= 0) count(false, 1);
        return b;
      }

      @Override
      public int read(byte[] b, int off, int len) throws IOException {
        int n = super.read(b, off, len);
        count(false, n);
        return n;
      }
    };
  }

  public OutputStream counting(OutputStream to) {
    return new FilterOutputStream(to) {
      @Override
      public void write(int b) throws IOException {
        count(true, 1);
        out.write(b);
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        count(true, len);
        out.write(b, off, len);
      }
    };
  }

  /** Zeros stand for the bytes until the tap has seen that this is not HTTP; from then on it only adds them up. */
  private void count(boolean out, int n) {
    if (n <= 0 || conn.dead) return;
    conn.feed(out, conn.countOnly ? NONE : new byte[n], 0, n);
  }

  /** The connection is over: `eof` when the server ended it, else why (null: closed on this side). */
  public void end(boolean eof, String error) {
    conn.end(eof, error);
  }
}
