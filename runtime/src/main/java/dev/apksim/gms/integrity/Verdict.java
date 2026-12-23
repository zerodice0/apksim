package dev.apksim.gms.integrity;

import android.app.Application;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import dev.apksim.SimClock;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the test tokens say besides their requestDetails: the verdicts `gms integrity verdict` sets, which optional ones
 * are opted in (Play Console's "Change responses"), and what a remediation dialog changes. The fields and values are
 * those of decodeIntegrityToken's TokenPayloadExternal. Guarded by its State.
 */
final class Verdict {
  private static final String BASIC = "MEETS_BASIC_INTEGRITY";
  private static final String DEVICE = "MEETS_DEVICE_INTEGRITY";
  private static final String STRONG = "MEETS_STRONG_INTEGRITY";
  private static final List<String> LABELS = List.of(BASIC, DEVICE, STRONG, "MEETS_VIRTUAL_INTEGRITY");
  private static final List<String> APPS = List.of("KNOWN_INSTALLED", "KNOWN_CAPTURING", "KNOWN_CONTROLLING",
      "KNOWN_OVERLAYS", "UNKNOWN_INSTALLED", "UNKNOWN_CAPTURING", "UNKNOWN_CONTROLLING", "UNKNOWN_OVERLAYS");
  /** The optional verdicts an app is opted in to, all off at first as in Play Console. */
  private static final List<String> OPTIONAL = List.of("labels", "attributes", "recent", "recall", "access", "protect");
  private static final Map<String, Pattern> KEYS = new LinkedHashMap<>();

  static {
    key("device", "none|" + list(LABELS));
    key("app", "PLAY_RECOGNIZED|UNRECOGNIZED_VERSION|UNEVALUATED");
    key("licensing", "LICENSED|UNLICENSED|UNEVALUATED");
    key("sdk", "current|none|[1-9][0-9]{0,2}");
    key("recent", "LEVEL_[1-4]|UNEVALUATED");
    key("access", "none|" + list(APPS));
    key("protect", "NO_ISSUES|NO_DATA|POSSIBLE_RISK|MEDIUM_RISK|HIGH_RISK|UNEVALUATED");
    key("recall", "none|[01]{3}");
  }

  private static void key(String name, String values) {
    KEYS.put(name, Pattern.compile(values));
  }

  /** One or more of names, with commas. */
  private static String list(List<String> names) {
    String one = "(" + String.join("|", names) + ")";
    return one + "(," + one + ")*";
  }

  private final Map<String, String> values = new LinkedHashMap<>();
  private final TreeSet<String> optedIn = new TreeSet<>();
  /** When each recall bit was last set to true, as YYYYMM in UTC (deviceRecall.writeDates). */
  private final int[] recallMonths = new int[3];

  Verdict() {
    values.put("device", DEVICE);
    values.put("app", "PLAY_RECOGNIZED");
    values.put("licensing", "LICENSED");
    values.put("sdk", "current");
    values.put("recent", "LEVEL_1");
    values.put("access", "KNOWN_INSTALLED");
    values.put("protect", "NO_ISSUES");
    values.put("recall", "000");
  }

  /** Sets every KEY=VALUE, or none when one is not known. */
  boolean set(String[] assignments) {
    for (String assignment : assignments) {
      int equals = assignment.indexOf('=');
      Pattern pattern = equals < 0 ? null : KEYS.get(assignment.substring(0, equals));
      if (pattern == null || !pattern.matcher(assignment.substring(equals + 1)).matches()) return false;
    }
    for (String assignment : assignments) {
      String key = assignment.substring(0, assignment.indexOf('='));
      String value = assignment.substring(key.length() + 1);
      if (!value.equals("none") && key.equals("device")) value = ordered(LABELS, value);
      if (!value.equals("none") && key.equals("access")) value = ordered(APPS, value);
      values.put(key, value);
      if (key.equals("recall") && !value.equals("none")) {
        OffsetDateTime now = OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(SimClock.currentTimeMillis()),
            ZoneOffset.UTC);
        for (int i = 0; i < 3; i++) {
          if (value.charAt(i) == '1') recallMonths[i] = now.getYear() * 100 + now.getMonthValue();
        }
      }
    }
    return true;
  }

  private static String ordered(List<String> order, String commaList) {
    List<String> given = Arrays.asList(commaList.split(","));
    return String.join(",", order.stream().filter(given::contains).toList());
  }

  /** `gms integrity optin NAME=on|off...` (NAME may be all): false, changing nothing, when one is not known. */
  boolean optIn(String[] assignments) {
    for (String assignment : assignments) {
      if (!assignment.matches("(all|" + String.join("|", OPTIONAL) + ")=(on|off)")) return false;
    }
    for (String assignment : assignments) {
      String name = assignment.substring(0, assignment.indexOf('='));
      List<String> names = name.equals("all") ? OPTIONAL : List.of(name);
      if (assignment.endsWith("=on")) optedIn.addAll(names);
      else optedIn.removeAll(names);
    }
    return true;
  }

  /** The optional verdicts that assignments set but no token will carry, as not opted in. */
  List<String> hidden(String[] assignments) {
    TreeSet<String> hidden = new TreeSet<>();
    for (String assignment : assignments) {
      String name = switch (assignment.substring(0, assignment.indexOf('='))) {
        case "device" -> assignment.contains(BASIC) || assignment.contains(STRONG) ? "labels" : null;
        case "sdk" -> "attributes";
        case "recent" -> "recent";
        case "recall" -> "recall";
        case "access" -> "access";
        case "protect" -> "protect";
        default -> null;
      };
      if (name != null && !optedIn.contains(name)) hidden.add(name);
    }
    return List.copyOf(hidden);
  }

  String describe() {
    StringBuilder s = new StringBuilder();
    values.forEach((key, value) -> s.append(s.length() == 0 ? "" : " ").append(key).append('=').append(value));
    return s.toString();
  }

  String optedIn() {
    return optedIn.isEmpty() ? "none" : String.join(",", optedIn);
  }

  /**
   * What a remediation dialog of IntegrityDialogTypeCode {@code type} fixes when the user finishes it, as Google's
   * remediation guide describes each.
   */
  void remediate(int type) {
    switch (type) {
      case 1 -> license();  // GET_LICENSED
      case 2 -> close("UNKNOWN_");  // CLOSE_UNKNOWN_ACCESS_RISK
      case 3 -> {  // CLOSE_ALL_ACCESS_RISK
        close("KNOWN_");
        close("UNKNOWN_");
      }
      case 4 -> {  // GET_INTEGRITY
        license();
        meet(BASIC, DEVICE);
      }
      case 5 -> {  // GET_STRONG_INTEGRITY
        license();
        meet(BASIC, DEVICE, STRONG);
        values.put("protect", "NO_ISSUES");
      }
      default -> throw new IllegalArgumentException("dialog type " + type);
    }
  }

  /** The user has the app from Google Play. */
  private void license() {
    values.put("licensing", "LICENSED");
    values.put("app", "PLAY_RECOGNIZED");
  }

  private void meet(String... labels) {
    String device = values.get("device");
    String add = String.join(",", labels);
    values.put("device", ordered(LABELS, device.equals("none") ? add : device + "," + add));
  }

  /** Closes the capturing and controlling apps of one install source; they stay installed. */
  private void close(String source) {
    String access = values.get("access");
    if (access.equals("none")) return;
    List<String> apps = new ArrayList<>(Arrays.asList(access.split(",")));
    if (apps.removeAll(List.of(source + "CAPTURING", source + "CONTROLLING"))) apps.add(source + "INSTALLED");
    values.put("access", ordered(APPS, String.join(",", apps)));
  }

  /**
   * The payload: {@code requestDetails} as given, appIntegrity with the running APK's package, version code and
   * certificate, deviceIntegrity, accountDetails, and environmentDetails when one of its verdicts is opted in.
   * {@code noAccessRisk}: the request opted out of the app access risk verdict, which is then unevaluated.
   */
  JSONObject payload(JSONObject requestDetails, Application app, boolean noAccessRisk) throws JSONException {
    JSONObject appIntegrity = new JSONObject().put("appRecognitionVerdict", values.get("app"));
    // Google sets the package, version and certificate whenever the app was evaluated, recognized or not.
    if (!values.get("app").equals("UNEVALUATED")) identify(appIntegrity, app);

    JSONObject deviceIntegrity = new JSONObject();
    List<String> labels = new ArrayList<>();
    if (!values.get("device").equals("none")) {
      for (String label : values.get("device").split(",")) {
        if (optedIn.contains("labels") || !label.equals(BASIC) && !label.equals(STRONG)) labels.add(label);
      }
    }
    // For a device that meets no label Google leaves the field out, rather than giving an empty array.
    if (!labels.isEmpty()) deviceIntegrity.put("deviceRecognitionVerdict", new JSONArray(labels));
    if (optedIn.contains("attributes")) {
      String sdk = values.get("sdk");
      JSONObject attributes = new JSONObject();
      if (!sdk.equals("none")) {
        attributes.put("sdkVersion", sdk.equals("current") ? Build.VERSION.SDK_INT : Integer.parseInt(sdk));
      }
      deviceIntegrity.put("deviceAttributes", attributes);
    }
    if (optedIn.contains("recent")) {
      deviceIntegrity.put("recentDeviceActivity", new JSONObject().put("deviceActivityLevel", values.get("recent")));
    }
    if (optedIn.contains("recall")) deviceIntegrity.put("deviceRecall", recall());

    JSONObject payload = new JSONObject().put("requestDetails", requestDetails).put("appIntegrity", appIntegrity)
        .put("deviceIntegrity", deviceIntegrity)
        .put("accountDetails", new JSONObject().put("appLicensingVerdict", values.get("licensing")));

    JSONObject environment = new JSONObject();
    if (optedIn.contains("access")) {
      String access = values.get("access");
      JSONObject risk = new JSONObject();
      if (!noAccessRisk && !access.equals("none")) risk.put("appsDetected", new JSONArray(Arrays.asList(access.split(","))));
      environment.put("appAccessRiskVerdict", risk);
    }
    if (optedIn.contains("protect")) environment.put("playProtectVerdict", values.get("protect"));
    if (environment.length() > 0) payload.put("environmentDetails", environment);
    return payload;
  }

  private JSONObject recall() throws JSONException {
    JSONObject bits = new JSONObject();
    JSONObject dates = new JSONObject();
    String recall = values.get("recall");
    if (!recall.equals("none")) {  // none: not available, both empty
      String[] names = {"First", "Second", "Third"};
      for (int i = 0; i < 3; i++) {
        boolean set = recall.charAt(i) == '1';
        bits.put("bit" + names[i], set);
        if (set) dates.put("yyyymm" + names[i], recallMonths[i]);
      }
    }
    return new JSONObject().put("values", bits).put("writeDates", dates);
  }

  private static void identify(JSONObject appIntegrity, Application app) throws JSONException {
    PackageInfo info;
    MessageDigest sha256;
    try {
      info = app.getPackageManager().getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
      sha256 = MessageDigest.getInstance("SHA-256");
    } catch (PackageManager.NameNotFoundException | NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
    appIntegrity.put("packageName", info.packageName)
        .put("versionCode", Long.toString(info.getLongVersionCode()));
    Signature[] signers = info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
    if (signers == null) return;  // an unsigned APK
    JSONArray digests = new JSONArray();
    for (Signature signer : signers) {
      digests.put(Base64.getUrlEncoder().withoutPadding().encodeToString(sha256.digest(signer.toByteArray())));
    }
    appIntegrity.put("certificateSha256Digest", digests);
  }
}
