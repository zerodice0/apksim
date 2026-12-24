package dev.apksim;

import android.net.ssl.EchConfigList;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/** android.net.ssl.SSLEngines for the JDK's engines, as ShadowSimSSLSockets for its sockets: the framework's takes only Conscrypt's. */
@Implements(android.net.ssl.SSLEngines.class)
public class ShadowSimSSLEngines {
  @Implementation
  protected static boolean isSupportedEngine(SSLEngine engine) {
    return engine != null;
  }

  @Implementation
  protected static void setUseSessionTickets(SSLEngine engine, boolean useSessionTickets) {
    if (engine == null) throw new IllegalArgumentException("Engine is not a supported engine");
    // The JDK's client sends the session ticket extension by default.
  }

  @Implementation
  protected static void setEchConfigList(SSLEngine engine, EchConfigList configs) {
    if (engine == null) throw new IllegalArgumentException("Engine is not a supported engine");
    // The JDK's TLS has no Encrypted Client Hello: the name goes in the clear.
  }

  @Implementation
  protected static byte[] exportKeyingMaterial(SSLEngine engine, String label, byte[] context, int length)
      throws SSLException {
    if (engine == null) throw new IllegalArgumentException("Engine is not a supported engine");
    throw new SSLException("exporting keying material is not supported on this JDK's TLS");
  }
}
