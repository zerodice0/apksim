package dev.apksim.gms;

/**
 * A screen Play services or the Play Store would show for a result: a row of {@link GmsTable}. Most answer without
 * drawing one; the Play Store's dialogs (billing.StoreScreens) draw it over the requester. A public class with a public
 * no-argument constructor; one instance per {@link Gms}.
 */
public interface GmsActivity {
  /** The app started this screen for a result (main thread). */
  void start(GmsActivityRequest request);
}
