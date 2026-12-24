package dev.apksim.gms;

import android.app.Activity;
import android.content.Intent;

/**
 * The page an availability error's resolution opens: Play services' page in the Play Store (missing or out of date) or in
 * Settings (disabled). What `gms availability` broke, it repairs as its button would, and comes back RESULT_OK, which
 * has GoogleApiActivity retry; with nothing for it to do, or after `gms availability next cancel`, it comes back
 * cancelled, as backing out of the page.
 */
public final class Resolution implements GmsActivity {
  @Override
  public void start(GmsActivityRequest request) {
    Gms gms = request.gms();
    boolean store = Intent.ACTION_VIEW.equals(request.intent().getAction());
    boolean repaired = Availability.resolve(gms, store);
    gms.log("availability", (store ? "the Play Store's page" : "the Settings page") + (repaired ? ": repaired" : ": cancelled"));
    request.finish(repaired ? Activity.RESULT_OK : Activity.RESULT_CANCELED, null);
  }
}
