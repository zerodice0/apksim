package dev.apksim.gmsfixture;

import android.util.Base64;
import com.google.android.play.core.integrity.IntegrityManager;
import com.google.android.play.core.integrity.IntegrityManagerFactory;
import com.google.android.play.core.integrity.IntegrityTokenRequest;
import com.google.android.play.core.integrity.IntegrityTokenResponse;
import com.google.android.play.core.integrity.StandardIntegrityManager;
import com.google.android.play.core.integrity.model.IntegrityDialogTypeCode;
import java.nio.charset.StandardCharsets;

/**
 * Play Integrity: a classic token request with a good and a short nonce, the standard API's prepare and request, and a
 * remediation dialog on the last classic token. The cloud project number is fake.
 */
final class IntegrityScreen extends Screen {
  private static final long PROJECT = 123456789012L;
  private static final String NONCE = encode("gms-fixture-integrity-nonce");
  private static final String REQUEST_HASH = "gms-fixture-request-hash";

  private final IntegrityManager classic;
  private final StandardIntegrityManager standard;
  private IntegrityTokenResponse response;
  private StandardIntegrityManager.StandardIntegrityTokenProvider provider;

  IntegrityScreen(MainActivity activity) {
    super(activity);
    classic = IntegrityManagerFactory.create(activity);
    standard = IntegrityManagerFactory.createStandard(activity);
  }

  private static String encode(String text) {
    return Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8), Base64.URL_SAFE | Base64.NO_WRAP);
  }

  @Override
  void open() {
    activity.button("Classic token", () -> request("integrity.classic", NONCE));
    activity.button("Short nonce", () -> request("integrity.short", encode("too short")));
    activity.button("Prepare", this::prepare);
    activity.button("Standard token", () -> standardRequest("integrity.request", REQUEST_HASH));
    // 500 bytes: one over the longest request hash.
    activity.button("Long hash", () -> standardRequest("integrity.long", new String(new char[500]).replace('\0', 'x')));
    activity.button("Dialog", this::dialog);
  }

  /** Logs item "ok token=TOKEN". */
  private void request(String item, String nonce) {
    try {
      classic.requestIntegrityToken(
              IntegrityTokenRequest.builder().setNonce(nonce).setCloudProjectNumber(PROJECT).build())
          .addOnSuccessListener(result -> {
            response = result;
            Report.line(item, "ok token=" + result.token());
          })
          .addOnFailureListener(e -> Report.failure(item, e));
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  private void prepare() {
    try {
      standard.prepareIntegrityToken(
              StandardIntegrityManager.PrepareIntegrityTokenRequest.builder().setCloudProjectNumber(PROJECT).build())
          .addOnSuccessListener(result -> {
            provider = result;
            Report.line("integrity.prepare", "ok");
          })
          .addOnFailureListener(e -> Report.failure("integrity.prepare", e));
    } catch (RuntimeException e) {
      Report.failure("integrity.prepare", e);
    }
  }

  private void standardRequest(String item, String hash) {
    if (provider == null) {
      Report.line(item, "failure not prepared");
      return;
    }
    try {
      provider.request(StandardIntegrityManager.StandardIntegrityTokenRequest.builder().setRequestHash(hash).build())
          .addOnSuccessListener(token -> Report.line(item, "ok token=" + token.token()))
          .addOnFailureListener(e -> Report.failure(item, e));
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  private void dialog() {
    if (response == null) {
      Report.line("integrity.dialog", "failure no token");
      return;
    }
    response.showDialog(activity, IntegrityDialogTypeCode.GET_LICENSED)
        .addOnSuccessListener(code -> Report.line("integrity.dialog", "ok code=" + code))
        .addOnFailureListener(e -> Report.failure("integrity.dialog", e));
  }
}
