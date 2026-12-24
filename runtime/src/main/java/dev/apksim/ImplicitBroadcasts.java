package dev.apksim;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import java.util.Set;

/**
 * Which broadcasts a manifest receiver gets, as AOSP's BroadcastSkipPolicy decides: none with
 * FLAG_RECEIVER_REGISTERED_ONLY, and in an app targeting 26 or later an implicit one (no component, no package) only with
 * FLAG_RECEIVER_INCLUDE_BACKGROUND, with a signature permission the sender requires, or of an action Android documents as
 * exempt from the limit. Registered receivers get them all. Robolectric registers manifest receivers like the app's own.
 */
final class ImplicitBroadcasts {
  /**
   * developer.android.com/develop/background-work/background-tasks/broadcasts/broadcast-exceptions, "Implicit broadcast
   * exceptions" (the platform's senders set FLAG_RECEIVER_INCLUDE_BACKGROUND on these).
   */
  private static final Set<String> EXEMPT = Set.of(
      "android.intent.action.LOCKED_BOOT_COMPLETED", "android.intent.action.BOOT_COMPLETED",
      "android.intent.action.USER_INITIALIZE", "android.intent.action.USER_ADDED", "android.intent.action.USER_REMOVED",
      "android.intent.action.TIME_SET", "android.intent.action.TIMEZONE_CHANGED",
      "android.app.action.NEXT_ALARM_CLOCK_CHANGED", "android.intent.action.LOCALE_CHANGED",
      "android.hardware.usb.action.USB_ACCESSORY_ATTACHED", "android.hardware.usb.action.USB_ACCESSORY_DETACHED",
      "android.hardware.usb.action.USB_DEVICE_ATTACHED", "android.hardware.usb.action.USB_DEVICE_DETACHED",
      "android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED",
      "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED",
      "android.bluetooth.device.action.ACL_CONNECTED", "android.bluetooth.device.action.ACL_DISCONNECTED",
      "android.telephony.action.CARRIER_CONFIG_CHANGED",
      // TelephonyIntents' ACTION_*_SUBSCRIPTION_CHANGED and SECRET_CODE_ACTION.
      "android.telephony.action.DEFAULT_SUBSCRIPTION_CHANGED",
      "android.telephony.action.DEFAULT_SMS_SUBSCRIPTION_CHANGED",
      "android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED",
      "android.intent.action.ACTION_DEFAULT_VOICE_SUBSCRIPTION_CHANGED",
      "android.telephony.action.SECRET_CODE", "android.provider.Telephony.SECRET_CODE",
      "android.intent.action.PHONE_STATE", "android.telecom.action.PHONE_ACCOUNT_REGISTERED",
      "android.telecom.action.PHONE_ACCOUNT_UNREGISTERED", "android.accounts.LOGIN_ACCOUNTS_CHANGED",
      "android.accounts.action.ACCOUNT_REMOVED", "android.intent.action.PACKAGE_DATA_CLEARED",
      "android.intent.action.PACKAGE_FULLY_REMOVED", "android.intent.action.NEW_OUTGOING_CALL",
      "android.app.action.DEVICE_OWNER_CHANGED", "android.intent.action.EVENT_REMINDER",
      "android.intent.action.MEDIA_MOUNTED", "android.intent.action.MEDIA_CHECKING",
      "android.intent.action.MEDIA_UNMOUNTED", "android.intent.action.MEDIA_EJECT",
      "android.intent.action.MEDIA_UNMOUNTABLE", "android.intent.action.MEDIA_REMOVED",
      "android.intent.action.MEDIA_BAD_REMOVAL", "android.provider.Telephony.SMS_RECEIVED",
      "android.provider.Telephony.WAP_PUSH_RECEIVED");

  private ImplicitBroadcasts() {}

  static boolean reachesManifest(Intent intent, Context app) {
    int flags = intent.getFlags();
    if ((flags & Intent.FLAG_RECEIVER_REGISTERED_ONLY) != 0) return false;
    if (app.getApplicationInfo().targetSdkVersion < 26) return true;
    if ((flags & Intent.FLAG_RECEIVER_EXCLUDE_BACKGROUND) != 0) return false;
    return intent.getComponent() != null || intent.getPackage() != null
        || (flags & Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND) != 0
        || intent.getAction() != null && EXEMPT.contains(intent.getAction());
  }

  /**
   * The intent to send with {@code permission}: with a signature permission, a copy that carries what lets an implicit one
   * reach manifest receivers, as the system lets those through.
   */
  static Intent withPermission(Context context, Intent intent, String permission) {
    if (intent == null || permission == null) return intent;
    try {
      PermissionInfo info = context.getPackageManager().getPermissionInfo(permission, 0);
      int protection = info.protectionLevel
          & (PermissionInfo.PROTECTION_MASK_BASE | PermissionInfo.PROTECTION_FLAG_PRIVILEGED);
      if (protection != PermissionInfo.PROTECTION_SIGNATURE) return intent;
    } catch (PackageManager.NameNotFoundException e) {
      return intent;  // a permission nothing defines is no signature one
    }
    return new Intent(intent).addFlags(Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND);
  }
}
