package dev.apksim.gms.signin;

import android.net.Uri;
import android.os.Parcel;
import dev.apksim.gms.SafeParcel;
import dev.apksim.gms.Wire;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/** The sign-in APIs' SafeParcelables more than one place reads or writes, by field number. */
final class Parcels {
  /** CommonStatusCodes.CANCELED, what a screen the user closed reports. */
  static final Wire.Status CANCELED = new Wire.Status(16, "Cancelled by user.", null);

  private Parcels() {}

  /** The marshalled object, as an Intent's extra carries it (SafeParcelableSerializer). */
  static byte[] bytes(Consumer<Parcel> writer) {
    Parcel parcel = Parcel.obtain();
    try {
      writer.accept(parcel);
      return parcel.marshall();
    } finally {
      parcel.recycle();
    }
  }

  /** Scope: 1 int version, 2 the scope's URI. */
  static String readScope(Parcel p) {
    String uri = null;
    int end = SafeParcel.beginRead(p);
    while (p.dataPosition() < end) {
      int h = SafeParcel.header(p);
      if (SafeParcel.id(h) == 2) uri = SafeParcel.readString(p, h);
      else SafeParcel.skip(p, h);
    }
    return uri;
  }

  static List<String> readScopes(Parcel p, int header) {
    List<String> scopes = SafeParcel.readList(p, header, Parcels::readScope);
    return scopes == null ? new ArrayList<>() : scopes;
  }

  private static boolean has(Collection<String> scopes, String name) {
    return scopes.contains(name) || scopes.contains("https://www.googleapis.com/auth/userinfo." + name);
  }

  /**
   * GoogleSignInAccount: 2 id, 3 idToken, 4 email, 5 displayName, 6 photo, 7 serverAuthCode, 8 expiry, 9 the key the
   * library saves it under, 10 granted scopes, 11 given name, 12 family name. As on a device, the email, the names and
   * the photo come only with their scopes. idToken and serverAuthCode: null when not asked for.
   */
  static void writeGoogleAccount(Parcel p, Accounts.Account account, Collection<String> scopes, String idToken,
      String serverAuthCode, long issuedAt) {
    boolean profile = has(scopes, "profile");
    int start = SafeParcel.beginWrite(p);
    SafeParcel.writeString(p, 2, account.sub());
    SafeParcel.writeString(p, 3, idToken);
    if (has(scopes, "email")) SafeParcel.writeString(p, 4, account.email());
    if (profile) {
      SafeParcel.writeString(p, 5, account.name());
      if (account.photo() != null) SafeParcel.writeParcelable(p, 6, Uri.parse(account.photo()));
    }
    SafeParcel.writeString(p, 7, serverAuthCode);
    SafeParcel.writeLong(p, 8, issuedAt + IdToken.LIFETIME);
    SafeParcel.writeString(p, 9, account.sub());
    SafeParcel.writeList(p, 10, new ArrayList<>(scopes), (q, scope) -> {
      int from = SafeParcel.beginWrite(q);
      SafeParcel.writeInt(q, 1, 1);
      SafeParcel.writeString(q, 2, scope);
      SafeParcel.endWrite(q, from);
    });
    if (profile) {
      SafeParcel.writeString(p, 11, account.givenName());
      SafeParcel.writeString(p, 12, account.familyName());
    }
    SafeParcel.endWrite(p, start);
  }
}
