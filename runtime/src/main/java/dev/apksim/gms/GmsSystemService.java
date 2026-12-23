package dev.apksim.gms;

/** A framework system service the simulation publishes (ServiceManager), made at the app's first lookup of it. */
public interface GmsSystemService {
  android.os.IBinder binder(Gms gms);
}
