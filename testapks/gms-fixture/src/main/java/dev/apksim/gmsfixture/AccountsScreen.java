package dev.apksim.gmsfixture;

import android.accounts.Account;
import android.accounts.AccountManager;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/**
 * What an app with no privileges may do through AccountManager (scripts/real-accounts-check.py, under --play-services
 * real): with an account type of its own, with com.google's accounts, and with another app's type ("other.type"). The
 * check seeds the last two. A line says "ok VALUE", or "failure CLASS" for what was thrown.
 */
final class AccountsScreen extends Screen {
  AccountsScreen(MainActivity activity) {
    super(activity);
  }

  @Override
  void open() {
    AccountManager accounts = AccountManager.get(activity.getApplicationContext());
    Account own = new Account("own", "dev.apksim.gmsfixture.account");
    Account google = new Account("fake@example.com", "com.google");
    Account other = new Account("other", "other.type");
    new Thread(() -> {
      say("own.add", () -> accounts.addAccountExplicitly(own, "own-password", null));
      say("own.password", () -> accounts.getPassword(own));
      say("own.userdata", () -> {
        accounts.setUserData(own, "key", "own-data");
        return accounts.getUserData(own, "key");
      });
      say("google.list", () -> accounts.getAccountsByType("com.google").length);
      say("google.password", () -> accounts.getPassword(google));
      say("google.userdata", () -> accounts.getUserData(google, "key"));
      say("google.token", () -> accounts.peekAuthToken(google, "scope"));
      say("google.setpassword", () -> {
        accounts.setPassword(google, "changed");
        return "done";
      });
      say("google.add", () -> accounts.addAccountExplicitly(new Account("new@example.com", "com.google"), "x", null));
      say("google.remove", () -> accounts.removeAccountExplicitly(google));
      say("other.password", () -> accounts.getPassword(other));
      say("other.add", () -> accounts.addAccountExplicitly(new Account("mine", "other.type"), "x", null));
      say("rename", () -> accounts.renameAccount(own, "renamed", null, null).getResult(10, TimeUnit.SECONDS).name);
      say("own.remove", () -> accounts.removeAccountExplicitly(own));
      // With no Play services there is no authenticator: each call binds, fails and ends.
      for (String item : new String[] {"authtoken", "authtoken.again"}) {
        say(item, () -> accounts.getAuthToken(google, "scope", null, false, null, null).getResult(10, TimeUnit.SECONDS)
            .getString(AccountManager.KEY_AUTHTOKEN));
      }
      Report.line("accounts.done", "ok");
    }, "fixture-accounts").start();
  }

  private static void say(String item, Callable<?> call) {
    try {
      Report.line("accounts." + item, "ok " + call.call());
    } catch (Exception e) {
      Report.line("accounts." + item, "failure " + e.getClass().getSimpleName());
    }
  }
}
