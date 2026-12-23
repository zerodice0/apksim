package dev.apksim.gms.signin;

import dev.apksim.gms.Gms;
import dev.apksim.gms.GmsCommand;
import java.util.Arrays;

/**
 * `gms signin [account EMAIL [NAME]|none] [next ok|cancel|error CODE] [password ...] [passkey ...] [jwks]`: the
 * simulated account, the next answer, the saved passwords and passkeys, and the ID tokens' public key.
 */
public final class SignInCommand implements GmsCommand {
  private static final String USAGE = "error: usage: gms signin [account EMAIL [NAME...]|none | next ok|cancel|error CODE"
      + " | password add ID PASSWORD|remove ID|clear|list | passkey list|clear | jwks]";

  @Override
  public String run(Gms gms, String[] args) {
    Accounts accounts = Accounts.of(gms);
    if (args.length == 1) return accounts.status();
    if (args.length == 2 && args[1].equals("jwks")) return IdToken.keys(gms).jwks();
    if (args.length < 3) return USAGE;
    switch (args[1]) {
      case "account" -> {
        if (args.length == 3 && args[2].equals("none")) {
          accounts.set(null);
          return "ok";
        }
        if (!args[2].matches(Accounts.EMAIL)) return USAGE;
        accounts.set(Accounts.Account.of(args[2], String.join(" ", Arrays.copyOfRange(args, 3, args.length))));
        return "ok";
      }
      case "next" -> {
        if (args.length == 3 && args[2].equals("ok")) accounts.next(Accounts.Kind.OK, 0);
        else if (args.length == 3 && args[2].equals("cancel")) accounts.next(Accounts.Kind.CANCEL, 0);
        else if (args.length == 4 && args[2].equals("error") && args[3].matches("[0-9]{1,5}")) {
          accounts.next(Accounts.Kind.ERROR, Integer.parseInt(args[3]));
        } else return USAGE;
        return "ok";
      }
      case "password" -> {
        Passwords passwords = Passwords.of(gms);
        if (args.length == 5 && args[2].equals("add")) passwords.add(args[3], args[4]);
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
