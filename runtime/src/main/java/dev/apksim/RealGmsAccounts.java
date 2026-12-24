package dev.apksim;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.accounts.AuthenticatorDescription;
import android.accounts.IAccountAuthenticator;
import android.accounts.IAccountAuthenticatorResponse;
import android.accounts.IAccountManagerResponse;
import android.app.ActivityThread;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Process;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Proxy;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * --play-services real: the part of AccountManagerService that Google's apps use, behind the "account" binder
 * (IAccountManager). Accounts, their user data, passwords (Play services keeps its long-lived token there) and token
 * caches are kept in DATA_ROOT/real-accounts.json (owner-only, outside every data slot, so no recording copies it) and
 * read again at each call, so that instances of one device see the same accounts. The com.google authenticator is Play
 * services' own, bound in this process. Tokens of getAuthToken are asked for each time: Play services declares custom
 * tokens, which a device does not cache either. The calls that read or change credentials check the caller, which is
 * this process's app, as AccountManagerService does ({@link #demand}). docs/internals/play-services-real.md.
 */
final class RealGmsAccounts {
  static final String TYPE = "com.google";
  static final String AUTHENTICATOR = "com.google.android.gms.auth.account.authenticator.GoogleAccountAuthenticatorService";

  private RealGmsAccounts() {}

  private static final Binder BINDER = new Binder();
  private static CompletableFuture<IAccountAuthenticator> authenticator;
  private static ServiceConnection connection;
  private static final ExecutorService CALLS = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "apksim-gms-accounts");
    t.setDaemon(true);
    return t;
  });

  /**
   * Serves IAccountManager as the "account" service, over Robolectric's own registration of it (which answers every call
   * with null). Before the app is attached, so before any AccountManager is made.
   */
  @SuppressWarnings({"unchecked", "rawtypes"})
  static void install() {
    try {
      Class iface = Class.forName("android.accounts.IAccountManager", false, ClassLoader.getSystemClassLoader());
      Object service = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface}, (proxy, method, args) -> {
        Object result = switch (method.getName()) {
          case "asBinder" -> BINDER;
          case "hashCode" -> System.identityHashCode(proxy);
          case "equals" -> proxy == args[0];
          case "toString" -> "apksim AccountManagerService";
          default -> call(method.getName(), args);
        };
        Class<?> r = method.getReturnType();
        if (result == null && r.isPrimitive() && r != void.class) {
          return java.lang.reflect.Array.get(java.lang.reflect.Array.newInstance(r, 1), 0);
        }
        return result;
      });
      org.robolectric.shadows.ShadowServiceManager.addBinderService("account", iface, (IInterface) service);
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Context app() {
    return ActivityThread.currentApplication();
  }

  private static Object call(String method, Object[] a) {
    switch (method) {
      case "getAuthenticatorTypes" -> {
        return new AuthenticatorDescription[] {new AuthenticatorDescription(TYPE, GmsGate.GMS, 0, 0, 0, 0, true)};
      }
      case "getAccountsAsUser" -> {
        return accounts((String) a[0]);
      }
      case "getAccountsForPackage" -> {
        return accounts(null);
      }
      case "getAccountsByTypeForPackage" -> {
        return accounts((String) a[0]);
      }
      case "getPassword" -> {
        return read(state -> text(own(state, (Account) a[0]), "password"));
      }
      case "getUserData" -> {
        return read(state -> {
          JSONObject account = own(state, (Account) a[0]);
          return account == null ? null : text(account.optJSONObject("data"), (String) a[1]);
        });
      }
      case "peekAuthToken" -> {
        return read(state -> {
          JSONObject account = own(state, (Account) a[0]);
          return account == null ? null : text(account.optJSONObject("tokens"), (String) a[1]);
        });
      }
      case "addAccountExplicitly", "addAccountExplicitlyWithVisibility" -> {
        boolean added = write(state -> add(state, (Account) a[0], (String) a[1], (Bundle) a[2]));
        if (added) changed();
        return added;
      }
      case "removeAccountExplicitly" -> {
        boolean removed = write(state -> remove(state, (Account) a[0]));
        if (removed) changed();
        return removed;
      }
      case "removeAccountAsUser" -> {
        boolean removed = write(state -> remove(state, (Account) a[1]));
        if (removed) changed();
        answer((IAccountManagerResponse) a[0], booleanResult(removed));
      }
      case "setPassword" -> set((Account) a[0], account -> put(account, "password", (String) a[1]));
      case "clearPassword" -> set((Account) a[0], account -> put(account, "password", null));
      case "setUserData" -> set((Account) a[0], account -> put(object(account, "data"), (String) a[1], (String) a[2]));
      case "setAuthToken" -> set((Account) a[0], account -> put(object(account, "tokens"), (String) a[1], (String) a[2]));
      case "invalidateAuthToken" -> write(state -> {
        for (JSONObject account : all(state)) {
          JSONObject tokens = account.optJSONObject("tokens");
          if (tokens == null) continue;
          List<String> gone = new ArrayList<>();
          tokens.keys().forEachRemaining(k -> {
            if (tokens.optString(k).equals(a[1])) gone.add(k);
          });
          gone.forEach(tokens::remove);
        }
        return true;
      });
      case "getAccountVisibility" -> {
        return AccountManager.VISIBILITY_VISIBLE;
      }
      case "setAccountVisibility", "accountAuthenticated", "hasAccountAccess" -> {
        return true;
      }
      case "someUserHasAccount" -> {
        return read(state -> find(state, (Account) a[0])) != null;
      }
      case "getAccountsAndVisibilityForPackage" -> {
        Map<Account, Integer> out = new HashMap<>();
        for (Account account : accounts((String) a[1])) out.put(account, AccountManager.VISIBILITY_VISIBLE);
        return out;
      }
      case "getPackagesAndVisibilityForAccount" -> {
        return new HashMap<>();
      }
      case "addAccount", "addAccountAsUser" -> {
        Bundle options = a[5] == null ? new Bundle() : (Bundle) a[5];
        options.putInt(AccountManager.KEY_CALLER_UID, Process.myUid());
        options.putInt(AccountManager.KEY_CALLER_PID, Process.myPid());
        ask((IAccountManagerResponse) a[0], (auth, response) ->
            auth.addAccount(response, (String) a[1], (String) a[2], (String[]) a[3], options));
      }
      case "getAuthToken" -> {
        Bundle options = a[5] == null ? new Bundle() : (Bundle) a[5];
        options.putInt(AccountManager.KEY_CALLER_UID, Process.myUid());
        options.putInt(AccountManager.KEY_CALLER_PID, Process.myPid());
        // The caller's own package, whatever it put there (a device refuses another's).
        options.putString(AccountManager.KEY_ANDROID_PACKAGE_NAME, app().getPackageName());
        ask((IAccountManagerResponse) a[0], (auth, response) ->
            auth.getAuthToken(response, (Account) a[1], (String) a[2], options));
      }
      case "updateCredentials" -> ask((IAccountManagerResponse) a[0], (auth, response) ->
          auth.updateCredentials(response, (Account) a[1], (String) a[2], (Bundle) a[4]));
      case "confirmCredentialsAsUser" -> ask((IAccountManagerResponse) a[0], (auth, response) ->
          auth.confirmCredentials(response, (Account) a[1], (Bundle) a[2]));
      case "hasFeatures" -> ask((IAccountManagerResponse) a[0], (auth, response) ->
          auth.hasFeatures(response, (Account) a[1], (String[]) a[2]));
      case "getAccountsByFeatures", "getAccountByTypeAndFeatures" -> {
        IAccountManagerResponse response = (IAccountManagerResponse) a[0];
        Account[] found = accounts((String) a[1]);
        String[] features = (String[]) a[2];
        boolean one = method.equals("getAccountByTypeAndFeatures");
        CALLS.execute(() -> {
          List<Account> with = new ArrayList<>();
          for (Account account : found) {
            if (features == null || features.length == 0 || has(account, features)) with.add(account);
          }
          Bundle result = new Bundle();
          if (!one) {
            result.putParcelableArray(AccountManager.KEY_ACCOUNTS, with.toArray(new Account[0]));
          } else if (!with.isEmpty()) {
            result.putString(AccountManager.KEY_ACCOUNT_NAME, with.get(0).name);
            result.putString(AccountManager.KEY_ACCOUNT_TYPE, with.get(0).type);
          }
          answer(response, result);
        });
      }
      default -> {
        // Listeners, shared accounts, access grants: nothing to do on a one-user device. A call that waits for an answer
        // (renameAccount, editProperties, the account sessions...) is told it is not supported, or its caller's future
        // would never end.
        if (a != null && a.length > 0 && a[0] instanceof IAccountManagerResponse to) {
          error(to, AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION, method + " is not supported under --play-services real");
        }
      }
    }
    return null;
  }

  // The authenticator.

  private interface Ask {
    void run(IAccountAuthenticator authenticator, IAccountAuthenticatorResponse response) throws Exception;
  }

  private static synchronized CompletableFuture<IAccountAuthenticator> authenticator() {
    if (authenticator != null) return authenticator;
    CompletableFuture<IAccountAuthenticator> connected = authenticator = new CompletableFuture<>();
    connection = new ServiceConnection() {
      @Override
      public void onServiceConnected(ComponentName name, IBinder b) {
        connected.complete(IAccountAuthenticator.Stub.asInterface(b));
      }

      @Override
      public void onServiceDisconnected(ComponentName name) {
        drop(connected, "disconnected");
      }

      @Override
      public void onBindingDied(ComponentName name) {
        drop(connected, "ended its binding");
      }

      @Override
      public void onNullBinding(ComponentName name) {
        drop(connected, "answered no binder");
      }
    };
    try {
      Intent service = new Intent(AccountManager.ACTION_AUTHENTICATOR_INTENT).setClassName(GmsGate.GMS, AUTHENTICATOR);
      if (!app().bindService(service, connection, Context.BIND_AUTO_CREATE)) drop(connected, "did not bind");
    } catch (RuntimeException e) {
      drop(connected, "was not bound: " + e);
    }
    return connected;
  }

  /**
   * Forgets a connection that failed, went silent or ended (Play services starting late, or again), so that the next
   * call binds anew; the calls waiting on it fail.
   */
  private static synchronized void drop(CompletableFuture<IAccountAuthenticator> lost, String why) {
    lost.completeExceptionally(new IllegalStateException("the authenticator service " + why));
    if (lost != authenticator) return;
    authenticator = null;
    try {
      app().unbindService(connection);
    } catch (RuntimeException e) {
      // It never bound.
    }
  }

  /** Calls the authenticator on a thread of its own (it blocks on services), its answer passed to {@code to}. */
  private static void ask(IAccountManagerResponse to, Ask ask) {
    CompletableFuture<IAccountAuthenticator> connected = authenticator();
    CALLS.execute(() -> {
      try {
        ask.run(connected.get(30, TimeUnit.SECONDS), response(to));
      } catch (Exception e) {
        if (e instanceof TimeoutException || e instanceof DeadObjectException) drop(connected, "did not answer");
        System.err.println("[apksim] account authenticator: " + e);
        error(to, AccountManager.ERROR_CODE_REMOTE_EXCEPTION, e.toString());
      }
    });
  }

  private static IAccountAuthenticatorResponse response(IAccountManagerResponse to) {
    return response(result -> answer(to, result), (code, message) -> error(to, code, message));
  }

  /** A Binder, not a plain object: Play services' authenticator answers it from its own process in another app. */
  private static IAccountAuthenticatorResponse response(Consumer<Bundle> result, BiConsumer<Integer, String> error) {
    return new IAccountAuthenticatorResponse.Stub() {
      @Override
      public void onResult(Bundle value) {
        result.accept(value);
      }

      @Override
      public void onRequestContinued() {}

      /** As RemoteProviders' Remote: Robolectric gives Stub this accessor as a synthetic method javac does not see. */
      public Object $$robo$getData() {
        try {
          return IAccountAuthenticatorResponse.Stub.class.getDeclaredField("__robo_data__").get(this);
        } catch (ReflectiveOperationException e) {
          return null;
        }
      }

      @Override
      public void onError(int code, String message) {
        error.accept(code, message);
      }
    };
  }

  private static boolean has(Account account, String[] features) {
    CompletableFuture<IAccountAuthenticator> connected = authenticator();
    CompletableFuture<Boolean> answer = new CompletableFuture<>();
    try {
      IAccountAuthenticatorResponse response = response(
          result -> answer.complete(result.getBoolean(AccountManager.KEY_BOOLEAN_RESULT)),
          (code, message) -> answer.complete(false));
      connected.get(30, TimeUnit.SECONDS).hasFeatures(response, account, features);
      return answer.get(30, TimeUnit.SECONDS);
    } catch (Exception e) {
      if (e instanceof TimeoutException || e instanceof DeadObjectException) drop(connected, "did not answer");
      return false;
    }
  }

  private static void answer(IAccountManagerResponse to, Bundle result) {
    try {
      to.onResult(result);
    } catch (android.os.RemoteException e) {
      System.err.println("[apksim] account response: " + e);
    }
  }

  private static void error(IAccountManagerResponse to, int code, String message) {
    try {
      to.onError(code, message);
    } catch (android.os.RemoteException e) {
      System.err.println("[apksim] account response: " + e);
    }
  }

  private static Bundle booleanResult(boolean value) {
    Bundle b = new Bundle();
    b.putBoolean(AccountManager.KEY_BOOLEAN_RESULT, value);
    return b;
  }

  /** What AccountManagerService broadcasts, and the client-side caches of AccountManager dropped. */
  private static void changed() {
    for (String cache : new String[] {"invalidateLocalAccountsDataCaches", "invalidateLocalAccountUserDataCaches"}) {
      try {
        var m = AccountManager.class.getDeclaredMethod(cache);
        m.setAccessible(true);
        m.invoke(null);
      } catch (ReflectiveOperationException e) {
        // This framework has no such cache.
      }
    }
    Context app = app();
    app.sendBroadcast(new Intent("android.accounts.LOGIN_ACCOUNTS_CHANGED"));
    app.sendBroadcast(new Intent(AccountManager.ACTION_VISIBLE_ACCOUNTS_CHANGED));
  }

  // The store.

  static Account[] accounts(String type) {
    return read(state -> {
      List<Account> out = new ArrayList<>();
      for (JSONObject account : all(state)) {
        if (type == null || type.equals(account.optString("type"))) {
          out.add(new Account(account.optString("name"), account.optString("type")));
        }
      }
      return out.toArray(new Account[0]);
    });
  }

  private static Path file() {
    String root = System.getProperty("apksim.dataRoot", System.getProperty("apksim.cacheRoot"));
    return Path.of(root, "real-accounts.json");
  }

  private static <T> T read(Function<JSONObject, T> what) {
    return locked(false, what);
  }

  private static <T> T write(Function<JSONObject, T> what) {
    return locked(true, what);
  }

  private static synchronized <T> T locked(boolean save, Function<JSONObject, T> what) {
    Path file = file();
    try {
      Files.createDirectories(file.getParent());
      try (RandomAccessFile lockFile = new RandomAccessFile(file + ".lock", "rw");
          FileLock lock = lockFile.getChannel().lock()) {
        JSONObject state = Files.isRegularFile(file)
            ? new JSONObject(Files.readString(file, StandardCharsets.UTF_8)) : new JSONObject();
        T result = what.apply(state);
        if (save) {
          Path part = file.resolveSibling(file.getFileName() + ".part");
          Files.deleteIfExists(part);
          Files.createFile(part, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
          Files.writeString(part, state.toString(), StandardCharsets.UTF_8);
          Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        return result;
      }
    } catch (IOException | JSONException e) {
      // The message of a JSONException quotes the input, which holds tokens: not printed.
      throw new IllegalStateException("cannot use " + file + ": " + e.getClass().getSimpleName());
    }
  }

  private static List<JSONObject> all(JSONObject state) {
    List<JSONObject> out = new ArrayList<>();
    JSONArray accounts = state.optJSONArray("accounts");
    for (int i = 0; accounts != null && i < accounts.length(); i++) out.add(accounts.optJSONObject(i));
    return out;
  }

  private static JSONObject find(JSONObject state, Account account) {
    for (JSONObject a : all(state)) {
      if (a.optString("name").equals(account.name) && a.optString("type").equals(account.type)) return a;
    }
    return null;
  }

  /**
   * AccountManagerService lets a type's credentials be read and changed by its authenticator's app and by privileged
   * ones. Here: Google's own apps; and for a type other than com.google (Play services'), the app that added every
   * account there is of it. Anything else gets a device's SecurityException. This guards the AccountManager API: an app
   * runs as the Mac's user, so nothing stops its code opening the file itself.
   */
  private static void demand(JSONObject state, String type) {
    String caller = app().getPackageName();
    if (GmsGate.googleApp(caller)) return;
    boolean theirs = TYPE.equals(type);
    for (JSONObject account : all(state)) {
      theirs |= account.optString("type").equals(type) && !account.optString("owner").equals(caller);
    }
    if (theirs) throw new SecurityException("caller " + caller + " cannot manage accounts of type " + type);
  }

  /** The account, for a caller that may manage it ({@link #demand}); null when there is none. */
  private static JSONObject own(JSONObject state, Account account) {
    demand(state, account.type);
    return find(state, account);
  }

  private static boolean add(JSONObject state, Account account, String password, Bundle data) {
    demand(state, account.type);
    if (find(state, account) != null) return false;
    JSONObject made = new JSONObject();
    put(made, "name", account.name);
    put(made, "type", account.type);
    put(made, "owner", app().getPackageName());
    put(made, "password", password);
    if (data != null) {
      for (String key : data.keySet()) put(object(made, "data"), key, data.getString(key));
    }
    JSONArray accounts = state.optJSONArray("accounts");
    if (accounts == null) accounts = new JSONArray();
    accounts.put(made);
    try {
      state.put("accounts", accounts);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return true;
  }

  private static boolean remove(JSONObject state, Account account) {
    demand(state, account.type);
    JSONArray accounts = state.optJSONArray("accounts");
    for (int i = 0; accounts != null && i < accounts.length(); i++) {
      JSONObject a = accounts.optJSONObject(i);
      if (a.optString("name").equals(account.name) && a.optString("type").equals(account.type)) {
        accounts.remove(i);
        return true;
      }
    }
    return false;
  }

  private static void set(Account account, java.util.function.Consumer<JSONObject> change) {
    write(state -> {
      JSONObject a = own(state, account);
      if (a != null) change.accept(a);
      return a != null;
    });
  }

  private static JSONObject object(JSONObject in, String key) {
    JSONObject o = in.optJSONObject(key);
    if (o == null) {
      o = new JSONObject();
      try {
        in.put(key, o);
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    }
    return o;
  }

  private static void put(JSONObject in, String key, String value) {
    try {
      in.put(key, value);  // a null value removes the key
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String text(JSONObject in, String key) {
    return in == null || !in.has(key) ? null : in.optString(key);
  }
}
