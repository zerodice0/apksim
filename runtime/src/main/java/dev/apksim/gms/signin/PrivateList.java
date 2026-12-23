package dev.apksim.gms.signin;

import dev.apksim.gms.Gms;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Secrets of one kind, kept as a JSON array in {@code <slot>.device/gms/private/NAME} (folder 0700, file 0600), which
 * recordings leave out; in memory alone in a test run. A damaged file counts as empty and is kept as NAME.corrupt. Not
 * thread safe: the owner synchronizes.
 */
final class PrivateList {
  private final Gms gms;
  private final String name;
  private List<JSONObject> entries;

  PrivateList(Gms gms, String name) {
    this.gms = gms;
    this.name = name;
  }

  /** Oldest first; read at the first use. Changes are kept by {@link #save}. */
  List<JSONObject> entries() {
    if (entries != null) return entries;
    entries = new ArrayList<>();
    Path dir = gms.dir();
    if (dir == null) return entries;
    Path file = dir.resolve("private").resolve(name);
    if (!Files.exists(file)) return entries;
    try {
      JSONArray saved = new JSONArray(Files.readString(file));
      for (int i = 0; i < saved.length(); i++) {
        JSONObject entry = saved.optJSONObject(i);
        if (entry != null) entries.add(entry);
        else gms.log("signin", name + ": entry " + i + " ignored: not an object");
      }
    } catch (JSONException | CharacterCodingException e) {
      setAside(file);  // e is not logged: org.json's message quotes the file, passwords and keys with it
    } catch (IOException e) {
      gms.log("signin", name + " not read: " + e);
    }
    return entries;
  }

  private void setAside(Path file) {
    try {
      Files.move(file, file.resolveSibling(name + ".corrupt"), StandardCopyOption.REPLACE_EXISTING);
      gms.log("signin", name + " not read: damaged, kept as " + name + ".corrupt");
    } catch (IOException e) {
      gms.log("signin", name + " not read: damaged, and not set aside: " + e);
    }
  }

  void save() {
    Path dir = gms.dir();
    if (dir == null) return;
    Path folder = dir.resolve("private");
    try {
      Set<PosixFilePermission> own = PosixFilePermissions.fromString("rwx------");
      Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(own));
      Files.setPosixFilePermissions(folder, own);
      Path temp = Files.createTempFile(folder, name, ".tmp",
          PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
      try {
        Files.write(temp, new JSONArray(entries()).toString().getBytes(StandardCharsets.UTF_8));
        Files.move(temp, folder.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } finally {
        Files.deleteIfExists(temp);
      }
    } catch (IOException e) {
      gms.log("signin", name + " not saved: " + e);
    }
  }
}
