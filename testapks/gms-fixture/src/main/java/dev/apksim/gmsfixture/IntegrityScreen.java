package dev.apksim.gmsfixture;

import android.net.Uri;
import android.util.Base64;
import com.google.android.play.core.integrity.IntegrityDialogRequest;
import com.google.android.play.core.integrity.IntegrityDialogRequest.IntegrityResponse;
import com.google.android.play.core.integrity.IntegrityManager;
import com.google.android.play.core.integrity.IntegrityManagerFactory;
import com.google.android.play.core.integrity.IntegrityServiceException;
import com.google.android.play.core.integrity.IntegrityTokenRequest;
import com.google.android.play.core.integrity.IntegrityTokenResponse;
import com.google.android.play.core.integrity.StandardIntegrityException;
import com.google.android.play.core.integrity.StandardIntegrityManager;
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityDialogRequest;
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityDialogRequest.StandardIntegrityResponse;
import com.google.android.play.core.integrity.model.IntegrityDialogTypeCode;
import com.google.android.play.core.integrity.model.StandardIntegrityVerdictOptOut;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

/**
 * Play Integrity: a classic token request with a good nonce, a short one, the longest and one over it; the standard API's
 * prepare and requests (the longest request hash and one over it, one opting out of app access risk); the remediation
 * dialog of each type on the last classic token, one on the last standard token, and one on the last failed request of
 * each API. The cloud project number is fake unless the link names one (gmsfixture://integrity?project=NUMBER, for a
 * real token with --play-services real).
 */
final class IntegrityScreen extends Screen {
  private static final long FAKE_PROJECT = 123456789012L;
  private long project = FAKE_PROJECT;
  private static final String NONCE = encode("gms-fixture-integrity-nonce");
  private static final String REQUEST_HASH = "gms-fixture-request-hash";

  private final IntegrityManager classic;
  private final StandardIntegrityManager standard;
  private IntegrityTokenResponse response;
  private IntegrityServiceException failure;
  private StandardIntegrityManager.StandardIntegrityTokenProvider provider;
  private StandardIntegrityManager.StandardIntegrityToken standardToken;
  private StandardIntegrityException standardFailure;

  IntegrityScreen(MainActivity activity) {
    super(activity);
    classic = IntegrityManagerFactory.create(activity);
    standard = IntegrityManagerFactory.createStandard(activity);
  }

  private static String text(int length, char c) {
    return new String(new char[length]).replace('\0', c);
  }

  private static String encode(String text) {
    return Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8), Base64.URL_SAFE | Base64.NO_WRAP);
  }

  @Override
  void open() {
    Uri link = activity.getIntent().getData();
    String given = link == null ? null : link.getQueryParameter("project");
    if (given != null) project = Long.parseLong(given);
    activity.columns = 2;
    activity.button("Classic token", () -> request("integrity.classic", NONCE));
    activity.button("Short nonce", () -> request("integrity.short", encode("too short")));
    // 500 bytes is the longest nonce, and the longest request hash.
    activity.button("Max nonce", () -> request("integrity.maxnonce", encode(text(500, 'n'))));
    activity.button("Long nonce", () -> request("integrity.nonce", encode(text(501, 'n'))));
    activity.button("Prepare", this::prepare);
    activity.button("Standard token", () -> standardRequest("integrity.request", REQUEST_HASH, false));
    activity.button("Max hash", () -> standardRequest("integrity.maxhash", text(500, 'x'), false));
    activity.button("Long hash", () -> standardRequest("integrity.long", text(501, 'x'), false));
    activity.button("Opt-out token", () -> standardRequest("integrity.optout", REQUEST_HASH, true));
    activity.button("Licensed dialog", () -> dialog(IntegrityDialogTypeCode.GET_LICENSED));
    activity.button("Unknown access dialog", () -> dialog(IntegrityDialogTypeCode.CLOSE_UNKNOWN_ACCESS_RISK));
    activity.button("All access dialog", () -> dialog(IntegrityDialogTypeCode.CLOSE_ALL_ACCESS_RISK));
    activity.button("Integrity dialog", () -> dialog(IntegrityDialogTypeCode.GET_INTEGRITY));
    activity.button("Strong dialog", () -> dialog(IntegrityDialogTypeCode.GET_STRONG_INTEGRITY));
    activity.button("Unknown dialog", () -> dialog(6));  // no IntegrityDialogTypeCode
    activity.button("Standard dialog", this::standardDialog);
    activity.button("Error dialog", this::errorDialog);
    activity.button("Standard error dialog", this::standardErrorDialog);
  }

  /** Logs item "ok token=TOKEN". */
  private void request(String item, String nonce) {
    try {
      classic.requestIntegrityToken(
              IntegrityTokenRequest.builder().setNonce(nonce).setCloudProjectNumber(project).build())
          .addOnSuccessListener(result -> {
            response = result;
            Report.line(item, "ok token=" + Report.secret(activity, item, result.token()));
          })
          .addOnFailureListener(e -> failed(item, e));
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  private void prepare() {
    try {
      standard.prepareIntegrityToken(
              StandardIntegrityManager.PrepareIntegrityTokenRequest.builder().setCloudProjectNumber(project).build())
          .addOnSuccessListener(result -> {
            provider = result;
            Report.line("integrity.prepare", "ok");
          })
          .addOnFailureListener(e -> failed("integrity.prepare", e));
    } catch (RuntimeException e) {
      Report.failure("integrity.prepare", e);
    }
  }

  private void standardRequest(String item, String hash, boolean optOut) {
    if (provider == null) {
      Report.line(item, "failure not prepared");
      return;
    }
    StandardIntegrityManager.StandardIntegrityTokenRequest.Builder request =
        StandardIntegrityManager.StandardIntegrityTokenRequest.builder().setRequestHash(hash);
    if (optOut) request.setVerdictOptOut(Collections.singleton(StandardIntegrityVerdictOptOut.APP_ACCESS_RISK));
    try {
      provider.request(request.build())
          .addOnSuccessListener(token -> {
            standardToken = token;
            Report.line(item, "ok token=" + Report.secret(activity, item, token.token()));
          })
          .addOnFailureListener(e -> failed(item, e));
    } catch (RuntimeException e) {
      Report.failure(item, e);
    }
  }

  /** Logs item "failure ... remediable=true|false" and keeps the exception for an error dialog. */
  private void failed(String item, Exception e) {
    String remediable = "";
    if (e instanceof IntegrityServiceException) {
      failure = (IntegrityServiceException) e;
      remediable = " remediable=" + failure.isRemediable();
    } else if (e instanceof StandardIntegrityException) {
      standardFailure = (StandardIntegrityException) e;
      remediable = " remediable=" + standardFailure.isRemediable();
    }
    Report.line(item, "failure " + Report.describe(e) + remediable);
  }

  private void dialog(int type) {
    if (response == null) {
      Report.line("integrity.dialog", "failure no token");
      return;
    }
    response.showDialog(activity, type)
        .addOnSuccessListener(code -> Report.line("integrity.dialog", "ok code=" + code))
        .addOnFailureListener(e -> Report.failure("integrity.dialog", e));
  }

  private void standardDialog() {
    if (standardToken == null) {
      Report.line("integrity.dialog", "failure no token");
      return;
    }
    standardToken.showDialog(activity, IntegrityDialogTypeCode.GET_LICENSED)
        .addOnSuccessListener(code -> Report.line("integrity.dialog", "ok code=" + code))
        .addOnFailureListener(e -> Report.failure("integrity.dialog", e));
  }

  private void errorDialog() {
    if (failure == null) {
      Report.line("integrity.dialog", "failure no error");
      return;
    }
    classic.showDialog(IntegrityDialogRequest.builder()
            .setActivity(activity)
            .setTypeCode(IntegrityDialogTypeCode.GET_INTEGRITY)
            .setIntegrityResponse(new IntegrityResponse.ExceptionDetails(failure))
            .build())
        .addOnSuccessListener(code -> Report.line("integrity.dialog", "ok code=" + code))
        .addOnFailureListener(e -> Report.failure("integrity.dialog", e));
  }

  private void standardErrorDialog() {
    if (standardFailure == null) {
      Report.line("integrity.dialog", "failure no error");
      return;
    }
    standard.showDialog(StandardIntegrityDialogRequest.builder()
            .setActivity(activity)
            .setTypeCode(IntegrityDialogTypeCode.GET_INTEGRITY)
            .setStandardIntegrityResponse(new StandardIntegrityResponse.ExceptionDetails(standardFailure))
            .build())
        .addOnSuccessListener(code -> Report.line("integrity.dialog", "ok code=" + code))
        .addOnFailureListener(e -> Report.failure("integrity.dialog", e));
  }
}
