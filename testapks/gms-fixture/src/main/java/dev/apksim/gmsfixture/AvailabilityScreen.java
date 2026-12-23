package dev.apksim.gmsfixture;

import com.google.android.gms.common.GoogleApiAvailability;

final class AvailabilityScreen extends Screen {
  AvailabilityScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    activity.button("check", this::check);
    check();
  }

  private void check() {
    try {
      GoogleApiAvailability api = GoogleApiAvailability.getInstance();
      int code = api.isGooglePlayServicesAvailable(activity);
      Report.line("availability", "code=" + code + " " + api.getErrorString(code)
          + " resolvable=" + api.isUserResolvableError(code));
    } catch (RuntimeException e) {
      Report.failure("availability", e);
    }
  }
}
