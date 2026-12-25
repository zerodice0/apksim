package dev.apksim.gms;

import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import dev.apksim.GmsGate;

/**
 * Everything the simulation answers for, with the class that answers it by name: a class is loaded at its first use,
 * and a row whose class this build lacks is as if Play services lacked that module (bindService false). The codes and
 * names are the wire protocol of the client libraries, which R8 cannot rename.
 */
final class GmsTable {
  private GmsTable() {}

  /** serviceId of a service whose binder the client gets straight from its bind, not through IGmsServiceBroker. */
  static final int DIRECT = -1;

  /** component: the class name the service has in the simulated package (queryIntentServices answers it). */
  record Service(String key, String pkg, String action, String component, int serviceId, String impl) {
    /** Listed in the package and bindable: its class is here. */
    boolean served() {
      return present(impl);
    }
  }

  record Screen(String key, String pkg, String action, String impl) {}

  static final Service[] SERVICES = {
    new Service("location", GmsGate.GMS, "com.google.android.location.internal.GoogleLocationManagerService.START",
        "com.google.android.location.internal.GoogleLocationManagerService", 23, "dev.apksim.gms.location.LocationService"),
    new Service("iid", GmsGate.GMS, "com.google.android.c2dm.intent.REGISTER",
        "com.google.android.gms.iid.RegisterService", DIRECT, "dev.apksim.gms.fcm.IidService"),
    new Service("cloudmessaging", GmsGate.GMS, "com.google.android.gms.cloudmessaging.service.START",
        "com.google.android.gms.cloudmessaging.service.CloudMessagingService", 457,
        "dev.apksim.gms.fcm.CloudMessagingService"),
    new Service("signin", GmsGate.GMS, "com.google.android.gms.auth.api.signin.service.START",
        "com.google.android.gms.auth.api.signin.RevocationBoundService", 91, "dev.apksim.gms.signin.SignInService"),
    new Service("identity-signin", GmsGate.GMS, "com.google.android.gms.auth.api.identity.service.signin.START",
        "com.google.android.gms.auth.api.identity.IdentitySignInService", 212, "dev.apksim.gms.signin.IdentityService"),
    new Service("authorization", GmsGate.GMS, "com.google.android.gms.auth.api.identity.service.authorization.START",
        "com.google.android.gms.auth.api.identity.AuthorizationService", 219,
        "dev.apksim.gms.signin.AuthorizationService"),
    new Service("credential-saving", GmsGate.GMS,
        "com.google.android.gms.auth.api.identity.service.credentialsaving.START",
        "com.google.android.gms.auth.api.identity.CredentialSavingService", 223,
        "dev.apksim.gms.signin.CredentialSavingService"),
    // Bound by its class name (GoogleAuthUtil); no action is published for it.
    new Service("auth-token", GmsGate.GMS, "com.google.android.gms.auth.GetToken",
        "com.google.android.gms.auth.GetToken", DIRECT, "dev.apksim.gms.signin.TokenService"),
    new Service("billing", GmsGate.VENDING, "com.android.vending.billing.InAppBillingService.BIND",
        "com.google.android.finsky.billingservice.InAppBillingService", DIRECT, "dev.apksim.gms.billing.BillingService"),
    new Service("integrity", GmsGate.VENDING, "com.google.android.play.core.integrityservice.BIND_INTEGRITY_SERVICE",
        "com.google.android.finsky.integrityservice.IntegrityService", DIRECT,
        "dev.apksim.gms.integrity.IntegrityService"),
    new Service("integrity-standard", GmsGate.VENDING,
        "com.google.android.play.core.expressintegrityservice.BIND_EXPRESS_INTEGRITY_SERVICE",
        "com.google.android.finsky.expressintegrityservice.ExpressIntegrityService", DIRECT,
        "dev.apksim.gms.integrity.IntegrityService$Standard"),
    new Service("adsid", GmsGate.GMS, "com.google.android.gms.ads.identifier.service.START",
        "com.google.android.gms.ads.identifier.service.AdvertisingIdService", DIRECT, "dev.apksim.gms.adid.AdIdService"),
    new Service("measurement", GmsGate.GMS, "com.google.android.gms.measurement.START",
        "com.google.android.gms.measurement.service.MeasurementBrokerService", 93,
        "dev.apksim.gms.analytics.MeasurementService"),
    // Only with `gms adsid provider on` (enabled).
    new Service("adsid-androidx", GmsGate.GMS, "androidx.ads.identifier.provider.GET_AD_ID",
        "com.google.android.gms.ads.identifier.service.AdvertisingIdProviderService", DIRECT,
        "dev.apksim.gms.adid.AndroidXAdIdService"),
    new Service("safetynet", GmsGate.GMS, "com.google.android.gms.safetynet.service.START",
        "com.google.android.gms.chimera.GmsApiService", 45, "dev.apksim.gms.safetynet.SafetyNetService"),
    new Service("wearable", GmsGate.GMS, "com.google.android.gms.wearable.BIND",
        "com.google.android.gms.wearable.service.WearableService", 14, "dev.apksim.gms.wear.WearableService"),
  };

  /** Whether the device has the service now: all but the AndroidX advertising ID provider, which is opted into. */
  static boolean enabled(Gms gms, Service row) {
    return !row.key().equals("adsid-androidx") || dev.apksim.gms.adid.AdvertisingId.provider(gms);
  }

  static final Screen[] SCREENS = {
    new Screen("signin", GmsGate.GMS, "com.google.android.gms.auth.GOOGLE_SIGN_IN", "dev.apksim.gms.signin.SignInActivity"),
    // The action of the PendingIntent the billing service answers getBuyIntent with.
    new Screen("billing", GmsGate.VENDING, "dev.apksim.gms.billing.BUY", "dev.apksim.gms.billing.BuyActivity"),
    // The action of the PendingIntent the integrity services answer a remediation dialog with.
    new Screen("integrity", GmsGate.VENDING, "dev.apksim.gms.integrity.DIALOG",
        "dev.apksim.gms.integrity.DialogActivity"),
    // The action of the PendingIntents of the Play Store's dialogs: in-app messages, alternative billing and offers.
    new Screen("billing-dialog", GmsGate.VENDING, "dev.apksim.gms.billing.SCREEN",
        "dev.apksim.gms.billing.StoreScreens"),
    // The action of the PendingIntent a settings check answers with while location is off.
    new Screen("location", GmsGate.GMS, "dev.apksim.gms.location.SETTINGS", "dev.apksim.gms.location.SettingsDialog"),
  };

  /** The framework services published on the app's first lookup, by ServiceManager name. */
  static String systemService(String name) {
    return "credential".equals(name) ? "dev.apksim.gms.signin.CredentialService" : null;
  }

  /** `gms NAME`'s class. */
  static String command(String name) {
    return switch (name) {
      case "fcm" -> "dev.apksim.gms.fcm.FcmCommand";
      case "signin" -> "dev.apksim.gms.signin.SignInCommand";
      case "billing" -> "dev.apksim.gms.billing.BillingCommand";
      case "integrity" -> "dev.apksim.gms.integrity.IntegrityCommand";
      case "activity" -> "dev.apksim.gms.location.ActivityCommand";
      case "adsid" -> "dev.apksim.gms.adid.AdIdCommand";
      case "safetynet" -> "dev.apksim.gms.safetynet.SafetyNetCommand";
      case "availability" -> "dev.apksim.gms.Availability";
      case "sleep" -> "dev.apksim.gms.location.SleepCommand";
      case "location" -> "dev.apksim.gms.location.LocationCommand";
      case "wear" -> "dev.apksim.gms.wear.WearCommand";
      case "analytics" -> "dev.apksim.gms.analytics.AnalyticsCommand";
      default -> null;
    };
  }

  /** The pages GoogleApiAvailability.getErrorResolutionIntent names: they are told by their data too. */
  private static final Screen RESOLVE = new Screen("availability", GmsGate.GMS, null, "dev.apksim.gms.Resolution");

  static Screen screen(Intent intent) {
    String pkg = intent.getPackage();
    if (pkg == null && intent.getComponent() != null) pkg = intent.getComponent().getPackageName();
    String action = intent.getAction();
    // The subscription center, linked to by its web address: the Play Store's dialogs answer it.
    if (GmsActivities.storeLink(intent)) {
      pkg = GmsGate.VENDING;
      action = "dev.apksim.gms.billing.SCREEN";
    }
    for (Screen s : SCREENS) if (s.pkg().equals(pkg) && s.action().equals(action)) return s;
    Uri data = intent.getData();
    if (data == null) return null;
    // Missing or too old: market://details?id=com.google.android.gms, in the Play Store.
    boolean store = Intent.ACTION_VIEW.equals(action) && GmsGate.VENDING.equals(pkg) && "market".equals(data.getScheme())
        && "details".equals(data.getAuthority()) && GmsGate.GMS.equals(data.getQueryParameter("id"));
    // Disabled: its page in Settings.
    boolean settings = Settings.ACTION_APPLICATION_DETAILS_SETTINGS.equals(action)
        && data.toString().equals("package:" + GmsGate.GMS);
    return store || settings ? RESOLVE : null;
  }

  /** Whether this build has the class, without loading it. */
  static boolean present(String impl) {
    return GmsTable.class.getClassLoader().getResource(impl.replace('.', '/') + ".class") != null;
  }
}
