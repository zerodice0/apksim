package dev.apksim.gms;

/**
 * A service of Play services or the Play Store that the simulation answers: one row of {@link GmsTable}. A public
 * class with a public no-argument constructor; one instance per {@link Gms}, made at the first bind.
 */
public interface GmsService {
  /**
   * Broker services (a serviceId in the table): once per IGmsServiceBroker.getService. Direct services: once per
   * binding, inside bindService. Returns the binder the client gets, whose getInterfaceDescriptor must be the service's
   * (a {@link GmsBinder}, or a Messenger's), or throws with the ConnectionResult code the client is to see.
   */
  android.os.IBinder connect(GmsCall call) throws GmsFailure;

  /** What the broker reports in ConnectionInfo: decides which transactions a client sends. */
  default Feature[] features() {
    return Feature.NONE;
  }

  /**
   * The connection was unbound: drop its listeners. Called with the call each connect of the binding got; right after
   * that connect if the unbind came while it ran.
   */
  default void disconnected(GmsCall call) {}
}
