package dev.apksim.gms;

/**
 * A screen Play services or the Play Store would show for a result, answered without one: a row of {@link GmsTable}. A
 * public class with a public no-argument constructor; one instance per {@link Gms}.
 */
public interface GmsActivity {
  /** The app started this screen for a result (main thread). */
  void start(GmsActivityRequest request);
}
