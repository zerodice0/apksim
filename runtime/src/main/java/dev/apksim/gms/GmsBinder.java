package dev.apksim.gms;

import android.os.Binder;
import android.os.DeadObjectException;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * A service binder the client's own Proxy talks to. It is attached to no local interface, so the client's asInterface
 * always wraps it in that Proxy and transacts; its descriptor is the service's, which the client library checks.
 */
public abstract class GmsBinder extends Binder {
  private final String descriptor;
  /** The instance this binder was made for. */
  private final Gms owner = Gms.current();

  protected GmsBinder(String descriptor) {
    this.descriptor = descriptor;
    attachInterface(null, descriptor);
  }

  /**
   * Whether calls are still answered after a new Application replaced the instance this binder was made for: for a
   * service whose client ignores onServiceDisconnected and so keeps the binder. Such a binder keeps nothing of its
   * instance, and asks Gms.current() at each call.
   */
  protected boolean outlivesInstance() {
    return false;
  }

  /**
   * Binder's own does nothing for a binder of this process. Kept, so that the client hears of it when this instance's
   * successor replaces it, as when the service's process dies: Play Core fails the requests it waits on only then. Once
   * replaced, linking throws DeadObjectException, as on a dead binder (IBinder's linkToDeath declares it; Binder's,
   * which this overrides, does not).
   */
  @Override
  public void linkToDeath(DeathRecipient recipient, int flags) {
    if (owner != null && !outlivesInstance() && !owner.link(this, recipient)) {
      GmsBinder.<RuntimeException>sneak(new DeadObjectException(descriptor + " is dead"));
    }
  }

  @Override
  public boolean unlinkToDeath(DeathRecipient recipient, int flags) {
    return outlivesInstance() || owner != null && owner.unlink(this, recipient);
  }

  @SuppressWarnings("unchecked")
  private static <T extends Throwable> void sneak(Throwable e) throws T {
    throw (T) e;
  }

  /**
   * One call; {@code data} is past the interface token. Arguments are read before returning (the caller recycles
   * data); callbacks go through {@link Gms#reply}, never from inside this. A two-way call writes
   * reply.writeNoException() and its result. False for a code this does not know: it is counted for `gms`, said once a
   * code, and a two-way caller gets UnsupportedOperationException.
   */
  protected abstract boolean call(int code, Parcel data, Parcel reply, boolean oneway) throws RemoteException;

  @Override
  protected final boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
    if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
    if (owner != null && owner.closed() && !outlivesInstance()) {
      // A client that still holds it (from the last test): as a dead service's binder, which makes it bind again.
      String dead = descriptor + " transaction " + code + " after close";
      owner.log("binder", dead);
      throw new DeadObjectException(dead);
    }
    data.enforceInterface(descriptor);
    boolean oneway = (flags & FLAG_ONEWAY) != 0;
    try {
      if (call(code, data, reply, oneway)) return true;
      Gms gms = Gms.current();
      String name = descriptor.substring(descriptor.lastIndexOf('.') + 1);
      if (gms != null && gms.unknown(name, code)) gms.log(name, "transaction " + code + " is not simulated");
      if (!oneway && reply != null) reply.writeException(new UnsupportedOperationException(name + " transaction " + code));
      return true;
    } catch (RuntimeException e) {
      // As Binder.execTransact: a two-way caller gets the exception from the reply, a one-way one nothing.
      if (oneway || reply == null) {
        Gms gms = Gms.current();
        if (gms != null) gms.log("binder", descriptor + " " + code + ": " + e);
        return true;
      }
      reply.setDataPosition(0);
      reply.writeException(e);
      return true;
    }
  }
}
