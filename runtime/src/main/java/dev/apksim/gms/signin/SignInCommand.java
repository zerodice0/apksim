package dev.apksim.gms.signin;

import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;
import java.util.Arrays;

/**
 * `gms signin [account EMAIL [NAME] [PHOTO_URL]|none] [next ok|cancel|error CODE|wait] [consent allow|deny|ask]
 * [phone NUMBER|none] [password ...] [passkey ...] [securitykey ...] [jwks]`: the simulated account, the next answers,
 * the phone number, the saved passwords and passkeys, the virtual security key, and the ID tokens' public key.
 */
public final class SignInCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms signin [account EMAIL [NAME...] [PHOTO_URL]|none | next ok|cancel|error CODE"
      + " | consent allow|deny|ask | phone NUMBER|none | password add ID PASSWORD [https://SITE]|remove ID|clear|list"
      + " | passkey list|clear | securitykey connect [no-uv]|disconnect|list|reset | jwks]";

  @Override
  public String run(Gms gms, String[] args) {
    Accounts accounts = Accounts.of(gms);
    if (args.length == 1) {
      String number = PhoneNumber.of(gms).get();
      return accounts.status() + (number == null ? "" : "; phone " + number)
          + "; security key " + Passkeys.of(gms).keyStatus();
    }
    if (args.length == 2 && args[1].equals("jwks")) return IdToken.keys(gms).jwks();
    if (args.length < 3) return USAGE;
    switch (args[1]) {
      case "account" -> {
        if (args.length == 3 && args[2].equals("none")) {
          accounts.set(null);
          return "ok";
        }
        if (!args[2].matches(Accounts.EMAIL)) return USAGE;
        int end = args.length;
        String photo = end > 3 && args[end - 1].matches(Accounts.PHOTO_URL) ? args[--end] : null;
        accounts.set(Accounts.Account.of(args[2], String.join(" ", Arrays.copyOfRange(args, 3, end)), photo));
        return "ok";
      }
      case "consent" -> {
        if (args.length != 3) return USAGE;
        switch (args[2]) {
          case "allow" -> accounts.consent(true);
          case "deny" -> accounts.consent(false);
          case "ask" -> accounts.consent(null);
          default -> {
            return USAGE;
          }
        }
        return "ok";
      }
      case "next" -> {
        if (args.length == 3 && args[2].equals("ok")) accounts.next(Accounts.Kind.OK, 0);
        else if (args.length == 3 && args[2].equals("cancel")) accounts.next(Accounts.Kind.CANCEL, 0);
        else if (args.length == 3 && args[2].equals("wait")) accounts.nextScreenWaits();
        else if (args.length == 4 && args[2].equals("error") && args[3].matches("[0-9]{1,5}")) {
          accounts.next(Accounts.Kind.ERROR, Integer.parseInt(args[3]));
        } else return USAGE;
        return "ok";
      }
      case "phone" -> {
        if (args.length != 3 || !args[2].equals("none") && !args[2].matches("\\+?[0-9]{3,20}")) return USAGE;
        PhoneNumber.of(gms).set(args[2].equals("none") ? null : args[2]);
        return "ok";
      }
      case "securitykey" -> {
        Passkeys passkeys = Passkeys.of(gms);
        if (args.length == 3 && args[2].equals("connect")) passkeys.connectKey(true);
        else if (args.length == 4 && args[2].equals("connect") && args[3].equals("no-uv")) passkeys.connectKey(false);
        else if (args.length == 3 && args[2].equals("disconnect")) passkeys.disconnectKey();
        else if (args.length == 3 && args[2].equals("reset")) passkeys.resetKey();
        else if (args.length == 3 && args[2].equals("list")) return passkeys.keyList();
        else return USAGE;
        return "ok";
      }
      case "password" -> {
        Passwords passwords = Passwords.of(gms);
        if (args.length == 5 && args[2].equals("add")) passwords.add(args[3], args[4], null);
        else if (args.length == 6 && args[2].equals("add") && args[5].matches("https://[A-Za-z0-9.-]{1,253}")) {
          passwords.add(args[3], args[4], args[5]);
        }
        else if (args.length == 4 && args[2].equals("remove")) {
          if (!passwords.remove(args[3])) return "error: no saved password for " + args[3];
        } else if (args.length == 3 && args[2].equals("clear")) passwords.clear();
        else if (args.length == 3 && args[2].equals("list")) return passwords.list();
        else return USAGE;
        return "ok";
      }
      case "passkey" -> {
        if (args.length == 3 && args[2].equals("list")) return Passkeys.of(gms).list();
        if (args.length != 3 || !args[2].equals("clear")) return USAGE;
        Passkeys.of(gms).clear();
        return "ok";
      }
      default -> {
        return USAGE;
      }
    }
  }
}
