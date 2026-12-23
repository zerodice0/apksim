package dev.apksim.gms;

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
    new Service("signin", GmsGate.GMS, "com.google.android.gms.auth.api.signin.service.START",
        "com.google.android.gms.auth.api.signin.RevocationBoundService", 91, "dev.apksim.gms.signin.SignInService"),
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
    new Service("safetynet", GmsGate.GMS, "com.google.android.gms.safetynet.service.START",
        "com.google.android.gms.chimera.GmsApiService", 45, "dev.apksim.gms.safetynet.SafetyNetService"),
  };

  static final Screen[] SCREENS = {
    new Screen("signin", GmsGate.GMS, "com.google.android.gms.auth.GOOGLE_SIGN_IN", "dev.apksim.gms.signin.SignInActivity"),
    // The action of the PendingIntent the billing service answers getBuyIntent with.
    new Screen("billing", GmsGate.VENDING, "dev.apksim.gms.billing.BUY", "dev.apksim.gms.billing.BuyActivity"),
    // The action of the PendingIntent the integrity services answer a remediation dialog with.
    new Screen("integrity", GmsGate.VENDING, "dev.apksim.gms.integrity.DIALOG",
        "dev.apksim.gms.integrity.DialogActivity"),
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
      default -> null;
    };
  }

  static Screen screen(String pkg, String action) {
    for (Screen s : SCREENS) if (s.pkg().equals(pkg) && s.action().equals(action)) return s;
    return null;
  }

  /** Whether this build has the class, without loading it. */
  static boolean present(String impl) {
    return GmsTable.class.getClassLoader().getResource(impl.replace('.', '/') + ".class") != null;
  }
}
