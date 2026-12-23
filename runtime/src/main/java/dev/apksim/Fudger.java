package dev.apksim;

import android.location.Location;

/**
 * Coarsens a fix as AOSP's LocationFudger does for a client without the fine location (the framework's LocationManager,
 * and Play services' clients with --play-services sim): a random offset that moves
 * slowly, then a snap to a grid of about 2 km, with an accuracy of at least 2000 m. AOSP draws at random and mixes each
 * hour's draw into the offset (3% of it); here the draws are a function of the data slot and the hour of the app's
 * clock, mixed the same way over the last {@link #HOURS} hours, so that a run with the same slot and `--clock` sees the
 * same coordinates.
 */
public final class Fudger {
  private static final float ACCURACY_M = 2000;
  private static final long HOUR_MS = 3_600_000;
  /** AOSP's weights of an hour's new draw and of the offset before it. */
  private static final double NEW_WEIGHT = 0.03;
  private static final double OLD_WEIGHT = Math.sqrt(1 - NEW_WEIGHT * NEW_WEIGHT);
  /** How far back draws are summed: what is older would weigh 2.5% of the offset. */
  private static final int HOURS = 8192;
  private static final double METERS_PER_DEGREE = 111_000;
  private static final double MAX_LATITUDE = 90 - 1 / METERS_PER_DEGREE;

  private final long seed;
  /** The offset in metres of {@link #hour}. */
  private double north;
  private double east;
  private long hour = Long.MIN_VALUE;

  public Fudger(String slot) {
    seed = String.valueOf(slot).hashCode();
  }

  public synchronized Location coarsen(Location fine) {
    long now = Math.floorDiv(SimClock.currentTimeMillis(), HOUR_MS);
    if (now != hour) offset(now);
    Location coarse = new Location(fine);
    coarse.removeBearing();
    coarse.removeSpeed();
    coarse.removeAltitude();
    coarse.setExtras(null);
    double latitude = clampLatitude(coarse.getLatitude());
    double longitude = wrapLongitude(coarse.getLongitude());
    // Longitude first: its metres per degree are those of the latitude before its own offset.
    longitude += longitudeDegrees(east, latitude);
    latitude = clampLatitude(latitude + north / METERS_PER_DEGREE);
    double latitudeGrid = ACCURACY_M / METERS_PER_DEGREE;
    latitude = clampLatitude(Math.round(latitude / latitudeGrid) * latitudeGrid);
    double longitudeGrid = longitudeDegrees(ACCURACY_M, latitude);
    coarse.setLatitude(latitude);
    coarse.setLongitude(wrapLongitude(Math.round(longitude / longitudeGrid) * longitudeGrid));
    coarse.setAccuracy(Math.max(ACCURACY_M, coarse.getAccuracy()));
    return coarse;
  }

  /** Each axis normally distributed with a deviation of a quarter of the accuracy, as AOSP's. */
  private void offset(long now) {
    double sumNorth = 0;
    double sumEast = 0;
    double weight = NEW_WEIGHT * ACCURACY_M / 4;
    for (long at = now; at > now - HOURS; at--) {
      // Box-Muller: the hour's two uniform numbers make a normal draw for each axis.
      double radius = weight * Math.sqrt(-2 * Math.log(1 - uniform(at * 2)));
      double angle = 2 * Math.PI * uniform(at * 2 + 1);
      sumNorth += radius * Math.cos(angle);
      sumEast += radius * Math.sin(angle);
      weight *= OLD_WEIGHT;
    }
    north = sumNorth;
    east = sumEast;
    hour = now;
  }

  /** The draw's number in [0, 1): SplitMix64 of the slot and the draw. */
  private double uniform(long draw) {
    long z = (seed << 32) + draw * 0x9e3779b97f4a7c15L;
    z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
    z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
    return ((z ^ (z >>> 31)) >>> 11) * 0x1p-53;
  }

  private static double longitudeDegrees(double metres, double latitude) {
    return metres / METERS_PER_DEGREE / Math.cos(Math.toRadians(latitude));
  }

  private static double clampLatitude(double latitude) {
    return Math.max(-MAX_LATITUDE, Math.min(MAX_LATITUDE, latitude));
  }

  private static double wrapLongitude(double longitude) {
    double wrapped = longitude % 360;
    return wrapped >= 180 ? wrapped - 360 : wrapped < -180 ? wrapped + 360 : wrapped;
  }
}
