package dev.apksim.gms.fcm;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.zip.GZIPInputStream;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Firebase Installations under {@code --fcm local}: what the network engine answers when the server cannot be reached
 * or refuses the request (dev.apksim.net.Net#standIn), so an app's installation ID registers and its token requests go
 * through with a made-up project and with no network. The installation ID is the one the app's library made, which it
 * keeps with its data; the two tokens are made from the project and that ID, so the same install gets the same ones and
 * another install other ones. Nothing is kept here, and no server knows any of them.
 */
public final class Installations {
  private Installations() {}

  /**
   * The JSON answering a request, or null for one that is none of the three calls of the client library
   * (create, authTokens:generate, delete). `path` is the URL's: /v1/projects/PROJECT/installations[/FID[/...]].
   */
  public static byte[] answer(String method, String path, String contentEncoding, byte[] body) throws IOException {
    String[] p = path.split("/");  // "", v1, projects, PROJECT, installations, FID, authTokens:generate
    if (p.length < 5 || !p[1].equals("v1") || !p[2].equals("projects") || !p[4].equals("installations")) return null;
    String project = p[3];
    try {
      JSONObject answer = null;
      if (p.length == 5 && method.equals("POST")) {
        String fid = new JSONObject(text(contentEncoding, body)).getString("fid");
        answer = new JSONObject()
            .put("name", "projects/" + project + "/installations/" + fid)
            .put("fid", fid)
            .put("refreshToken", token("refresh", project, fid))
            .put("authToken", authToken(project, fid));
      } else if (p.length == 7 && method.equals("POST") && p[6].equals("authTokens:generate")) {
        answer = authToken(project, p[5]);
      } else if (p.length == 6 && method.equals("DELETE")) {
        answer = new JSONObject();
      }
      return answer == null ? null : answer.toString().getBytes(StandardCharsets.UTF_8);
    } catch (JSONException e) {
      return null;  // a create without a readable installation ID
    }
  }

  /**
   * The library takes a lifetime as whole seconds with an "s", and keeps the token in the app's data, asking again once
   * under an hour of it is left. An hour and a minute, not Google's week: a token no server knows is soon asked for
   * again, when the slot is used another way. An hour or less would be stale as it arrived, and the library's Task for
   * it could then never complete.
   */
  private static JSONObject authToken(String project, String fid) throws JSONException {
    return new JSONObject().put("token", token("auth", project, fid)).put("expiresIn", "3660s");
  }

  private static String token(String kind, String project, String fid) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(String.join("\n", kind, project, fid).getBytes(StandardCharsets.UTF_8));
      return "apksim." + kind + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The request's body: the client library gzips it. */
  private static String text(String contentEncoding, byte[] body) throws IOException {
    if (body == null) return "";
    try (InputStream in = "gzip".equalsIgnoreCase(contentEncoding)
        ? new GZIPInputStream(new ByteArrayInputStream(body)) : new ByteArrayInputStream(body)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
