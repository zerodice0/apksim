package dev.apksim.gms;

import android.app.Activity;

/**
 * Where GoogleApiAvailability sends the user to resolve an error (its getErrorResolutionIntent, which the error dialog's
 * button, getErrorResolutionPendingIntent and the library's GoogleApiActivity use): Play services' page in the Play Store
 * (missing, or too old) or in Settings (disabled). There is nothing to update or enable here, so the user backs out, and
 * the requester gets RESULT_CANCELED, as from either page on a device.
 */
public final class Resolution implements GmsActivity {
  @Override
  public void start(GmsActivityRequest request) {
    request.gms().log("availability", "asked to resolve an error with " + request.intent().getAction() + " "
        + request.intent().getData() + ": answered RESULT_CANCELED, as backing out of that page");
    request.finish(Activity.RESULT_CANCELED, null);
  }
}
