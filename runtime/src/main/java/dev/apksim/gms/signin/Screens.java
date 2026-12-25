package dev.apksim.gms.signin;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import dev.apksim.gms.Gms;
import dev.apksim.gms.Wire;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.robolectric.Shadows;

/**
 * What Play services would show the user. Each screen is a {@link Page} kept here by number; the Intent or PendingIntent
 * of a ScreenActivity names it. The activity is in the app's package here, as a test's launch and apksim's activity
 * stack need.
 */
final class Screens {
  private static final String SCHEME = "apksim-gms";

  /** The activity result of a screen. */
  record Result(int code, Intent data) {
    /** RESULT_OK with the Status and the object the client reads from the result. */
    static Result ok(String key, byte[] value) {
      return ok(new Intent().putExtra(key, value));
    }

    static Result ok(Intent data) {
      return new Result(Activity.RESULT_OK, data.putExtra("status", status(Wire.Status.SUCCESS)));
    }

    static Result canceled() {
      return failed(Parcels.CANCELED);
    }

    /** RESULT_CANCELED with the Status the client throws from. */
    static Result failed(Wire.Status status) {
      return new Result(Activity.RESULT_CANCELED, new Intent().putExtra("status", status(status)));
    }

    private static byte[] status(Wire.Status status) {
      return Parcels.bytes(p -> Wire.writeStatus(p, status));
    }
  }

  /** One way to answer a request for a saved sign-in: what the user sees of it, and what picking it does. */
  record Choice<T>(String label, T then) {}

  /** A device's sheet for using a saved sign-in: one to confirm, or several to choose from. */
  static <T> Content use(List<Choice<T>> choices, BiConsumer<Page, T> picked) {
    return (page, screen, column) -> {
      boolean one = choices.size() == 1;
      column.addView(title(screen, one ? "Use your saved sign-in?" : "Choose a saved sign-in"));
      column.addView(text(screen, "For " + label(screen) + (one ? ": " + choices.get(0).label() : "")));
      for (Choice<T> choice : choices) {
        column.addView(button(screen, one ? "Continue" : choice.label(), () -> picked.accept(page, choice.then())));
      }
    };
  }

  /** A device's sheet for saving a password or passkey. */
  static Content save(String title, String label, Consumer<Page> agreed) {
    return (page, screen, column) -> {
      column.addView(title(screen, title));
      column.addView(text(screen, "For " + label(screen) + ": " + label));
      column.addView(button(screen, "Continue", () -> agreed.accept(page)));
    };
  }

  /** Builds a page's views, or answers it. */
  interface Content {
    void build(Page page, ScreenActivity screen, LinearLayout column);
  }

  /** One screen: what it shows and how far the user is. Main thread. */
  static final class Page {
    private final Content content;
    /** For a screen that answers a callback: what closing it without a choice answers. Null for one with a result. */
    private final Runnable unanswered;
    /** The account chosen on this page, when it chooses one before asking more. */
    Accounts.Account account;
    /** "Use another account" was pressed. */
    boolean adding;
    /** Account linking: the user agreed, and the app's consent screen was started. */
    boolean agreed;
    /** The answer is to come from a sign-in in the browser. */
    private boolean waiting;
    private ScreenActivity activity;
    private boolean done;
    private BiConsumer<Integer, Intent> started;

    private Page(Content content, Runnable unanswered) {
      this.content = content;
      this.unanswered = unanswered;
    }

    /** False when the page has been answered or closed. A PendingIntent started again shows its page anew. */
    boolean shownBy(ScreenActivity screen, boolean started) {
      if (unanswered == null) {
        if (started) {
          done = false;
          adding = false;
          account = null;
          agreed = false;
          waiting = false;
        }
        Result canceled = Result.canceled();
        screen.setResult(canceled.code(), canceled.data());
      }
      if (done) return false;
      activity = screen;
      return true;
    }

    void build(ScreenActivity screen, LinearLayout column) {
      if (waiting) column.addView(text(screen, "Sign in with Google in your browser"));
      else content.build(this, screen, column);
    }

    /**
     * What the user does now is in the browser (--google-account oauth): the screen says so until begin's answer finishes
     * it. Once, however often it is asked for or the screen is drawn.
     */
    void await(Consumer<Page> begin) {
      if (waiting) return;
      waiting = true;
      redraw();
      begin.accept(this);
    }

    /** Whether the screen was answered or backed out of. */
    boolean over() {
      return done;
    }

    /** The activity is being destroyed: for good, or to be recreated. */
    void gone(ScreenActivity screen) {
      if (activity != screen) return;
      activity = null;
      if (screen.isFinishing() && !done) {
        done = true;
        if (unanswered != null) unanswered.run();
      }
    }

    /** Starts the app's own screen over this one, whose result goes to then. */
    void start(PendingIntent pending, BiConsumer<Integer, Intent> then) throws IntentSender.SendIntentException {
      if (activity == null) return;
      started = then;
      activity.startIntentSenderForResult(pending.getIntentSender(), 1, null, 0, 0, 0);
    }

    void result(int code, Intent data) {
      BiConsumer<Integer, Intent> then = started;
      started = null;
      if (then != null) then.accept(code, data);
    }

    /** Answers a for-result screen and closes it. */
    void finish(Result result) {
      if (done) return;
      done = true;
      if (activity != null) {
        activity.setResult(result.code(), result.data());
        activity.finish();
      }
    }

    /** Closes the screen; its callback, if it has one, has been or is not to be called. */
    void close() {
      done = true;
      if (activity != null) activity.finish();
    }

    void redraw() {
      if (activity != null) activity.draw();
    }
  }

  private final Map<Integer, Page> pages = new ConcurrentHashMap<>();
  private final AtomicInteger numbers = new AtomicInteger();

  private Screens() {}

  private static Screens of(Gms gms) {
    return gms.state(Screens.class, Screens::new);
  }

  private static Intent intent(Gms gms, Page page) {
    Screens all = of(gms);
    int number = all.numbers.incrementAndGet();
    all.pages.put(number, page);
    ComponentName screen = new ComponentName(gms.app().getPackageName(), ScreenActivity.class.getName());
    Shadows.shadowOf(gms.app().getPackageManager()).addActivityIfNotPresent(screen);
    // The data tells the Intents apart, as PendingIntent and request codes go by it.
    return new Intent().setComponent(screen).setData(Uri.parse(SCHEME + ":screen/" + number));
  }

  /** The page an Intent names, or null. */
  static Page find(Gms gms, Intent intent) {
    Uri data = intent.getData();
    if (data == null || !SCHEME.equals(data.getScheme())) return null;
    return of(gms).pages.get(Integer.parseInt(data.getSchemeSpecificPart().substring("screen/".length())));
  }

  /** A screen the app starts itself, for a result. */
  static Intent intent(Gms gms, Content content) {
    return intent(gms, new Page(content, null));
  }

  static PendingIntent pending(Gms gms, Content content) {
    return pending(gms, intent(gms, content));
  }

  static PendingIntent pending(Gms gms, Intent screen) {
    return PendingIntent.getActivity(gms.app(), screen.getData().hashCode(), screen,
        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  /** A screen apksim starts over the app, which answers a callback. Returns what closes it unanswered. */
  static Runnable show(Gms gms, Content content, Runnable unanswered) {
    Page page = new Page(content, unanswered);
    gms.app().startActivity(intent(gms, page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    return page::close;
  }

  /** A screen that asks nothing: it gives the result once it is up, as the user's tap on a device's would. */
  static Content answer(Supplier<Result> result) {
    return act(page -> page.finish(result.get()));
  }

  /** A screen that asks nothing: what picking the one thing there is does, once it is up. */
  static Content act(Consumer<Page> picked) {
    return (page, screen, column) -> new Handler(Looper.getMainLooper()).post(() -> picked.accept(page));
  }

  /**
   * Asks the account's consent to scopes, choosing or adding an account first when there is none it may be; granted gives
   * the result once the user allows. `gms signin consent` answers instead of the screen, once.
   */
  static Content consent(Accounts accounts, Accounts.Account named, String hostedDomain, List<String> scopes,
      String asked, Function<Accounts.Account, Result> granted) {
    return (page, screen, column) -> {
      Accounts.Account account = named != null ? named : page.account;
      if (account == null) {
        choose(page, screen, column, accounts, hostedDomain, chosen -> {
          page.account = chosen;
          page.redraw();
        });
        return;
      }
      Consumer<Boolean> answer = allowed -> {
        if (allowed) accounts.grant(account, scopes);
        accounts.answered(asked, allowed ? "ok " + account.email() : "consent denied");
        page.finish(allowed ? granted.apply(account) : Result.canceled());
      };
      Boolean chosen = accounts.takeConsent();
      if (chosen != null) {
        new Handler(Looper.getMainLooper()).post(() -> answer.accept(chosen));
        return;
      }
      column.addView(title(screen, label(screen) + " wants access to your Google Account"));
      column.addView(text(screen, account.email() + " (apksim: no Google account is used)"));
      for (String scope : accounts.ungranted(account, scopes)) column.addView(text(screen, "• " + scope));
      column.addView(button(screen, "Allow", () -> answer.accept(true)));
      column.addView(button(screen, "Deny", () -> answer.accept(false)));
    };
  }

  /**
   * --google-account oauth's consent: the browser, where Google's own screen asks, and signedIn gives the result from
   * what came back. `gms signin consent deny` answers without it; `allow` cannot answer for Google.
   */
  static Content browser(Accounts accounts, Accounts.Outcome taken, Supplier<GoogleOAuth.Ask> ask, String asked,
      Function<Accounts.Outcome, Result> signedIn) {
    return act(page -> page.await(waiting -> {
      if (Boolean.FALSE.equals(accounts.takeConsent())) {
        accounts.answered(asked, "consent denied");
        waiting.finish(Result.canceled());
        return;
      }
      accounts.google(taken, ask.get(), answer -> {
        if (waiting.over()) return;  // backed out of meanwhile
        waiting.finish(switch (answer.kind()) {
          case CANCEL -> {
            accounts.answered(asked, "canceled (" + answer.why() + ")");
            yield Result.canceled();
          }
          case ERROR -> {
            accounts.answered(asked, "error " + answer.code() + ": " + answer.why());
            yield Result.failed(new Wire.Status(answer.code(), answer.why(), null));
          }
          case OK, NO_ACCOUNT -> signedIn.apply(answer);
        });
      });
    }));
  }

  /**
   * Choose the account, or add one (it becomes the simulated account, as `gms signin account`'s): only one in the hosted
   * domain the app asked for (null: any).
   */
  static void choose(Page page, ScreenActivity screen, LinearLayout column, Accounts accounts, String hostedDomain,
      Consumer<Accounts.Account> chosen) {
    column.addView(title(screen, "Sign in with Google"));
    column.addView(text(screen, "Choose an account for " + label(screen) + " (apksim: no Google account is used)"));
    Accounts.Account account = accounts.account();
    boolean offered = account != null && Accounts.domainRefusal(account, hostedDomain) == null;
    if (offered) {
      column.addView(text(screen, account.name()));
      column.addView(button(screen, account.email(), () -> chosen.accept(account)));
    }
    // With a hosted domain and no account in it, a device goes straight to adding one.
    if (!page.adding && (offered || hostedDomain == null || hostedDomain.isEmpty())) {
      column.addView(button(screen, "Use another account", () -> {
        page.adding = true;
        page.redraw();
      }));
      return;
    }
    EditText email = new EditText(screen);
    email.setId(android.R.id.edit);  // an id keeps what was typed through a recreation
    email.setHint("Email address");
    email.setSingleLine(true);
    email.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
    TextView wrong = text(screen, "");
    column.addView(email);
    column.addView(wrong);
    column.addView(button(screen, "Add account", () -> {
      String typed = email.getText().toString().trim();
      Accounts.Account added = typed.matches(Accounts.EMAIL) ? Accounts.Account.of(typed, null) : null;
      String refusal = added == null ? "Enter an email address" : Accounts.domainRefusal(added, hostedDomain);
      if (refusal != null) {
        wrong.setText(refusal);
        return;
      }
      accounts.set(added);
      chosen.accept(added);
    }));
    email.requestFocus();
  }

  static String label(Context context) {
    return context.getApplicationInfo().loadLabel(context.getPackageManager()).toString();
  }

  static TextView title(Context context, String text) {
    TextView view = text(context, text);
    view.setTextSize(18);
    view.setTextColor(0xff202124);
    return view;
  }

  static TextView text(Context context, String text) {
    TextView view = new TextView(context);
    view.setText(text);
    view.setPadding(0, 0, 0, Math.round(8 * context.getResources().getDisplayMetrics().density));
    return view;
  }

  static View button(Context context, String text, Runnable pressed) {
    Button button = new Button(context);
    button.setText(text);
    button.setAllCaps(false);
    button.setOnClickListener(v -> pressed.run());
    return button;
  }
}
