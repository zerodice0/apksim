"""Play Billing on the simulated Play Store: connect, products, a purchase and each of its outcomes (the store's error
screen for a product it does not sell among them), what a later launch and --fresh own, a subscription and a pending
change of it, its declined payment and the in-app message about it, several products in one purchase, the subscription
center an app links to, alternative billing, user choice billing, external offers and links, external payments and
billing choice before and after `gms billing enroll`, the billing config and the features, the added products
a later launch sells, signatures made with --billing-key (keys from openssl) and that neither a recording nor a test
bundle's repro.sh names the key, Play Billing 4.1.0 and 5.2.1 and the old AIDL's calls
(testapks/gms-fixture/billing-legacy), and a --billing or --billing-key that does not load. Base plans and offers with their eligibility, and a subscription's life
by the app's clock: renewals through the offer's phases, each management action's flow, a pause, the grace period,
account hold and expiry; price changes (opt-in, opt-out, decrease) and South Korea's price step-up consent, prepaid
plans and their top-ups, installment plans; the billing country of --billing and `gms billing country`. With the switch off the library
says billing is unavailable."""
import base64
import json
import os
from pathlib import Path
import platform
import subprocess
import tempfile
from urllib.parse import quote
import zipfile

import gms_panel

ROOT = Path(__file__).resolve().parents[2]
PRODUCT = "gms_fixture_fake_product"
BASIC = "gms_fixture_fake_sub_basic"
PRO = "gms_fixture_fake_sub_pro"
EXTRA = "gms_fixture_fake_extra"
CATALOG = json.dumps({"products": [{"id": PRODUCT, "type": "inapp", "price": "0.99", "currency": "USD",
                                    "title": "Fake product"}]})
SUBSCRIPTIONS = json.dumps([{"id": BASIC, "type": "subs", "price": "1.99", "currency": "USD"},
                            {"id": PRO, "type": "subs", "price": "4.50", "currency": "EUR", "period": "P1Y"}])
OPTIONS = ["--no-network", "--permissions", "grant"]
# Two base plans; a free trial and introductory price for new subscribers, and an offer for those who have the plan.
OFFERS = json.dumps({"country": "JP", "products": [{"id": BASIC, "type": "subs", "currency": "USD", "basePlans": [
    {"id": "monthly", "price": "4.99", "period": "P1M", "tags": ["m"], "gracePeriod": "P3D", "offers": [
        {"id": "trial", "tags": ["free"], "eligibility": "new-subscription", "phases": [
            {"price": "0", "period": "P1W"}, {"price": "0.99", "period": "P1M", "cycles": 2}]}]},
    {"id": "yearly", "price": "39.99", "period": "P1Y", "offers": [
        {"id": "switch", "eligibility": "upgrade:" + BASIC, "phases": [{"price": "29.99", "period": "P1Y"}]}]}]}]})
MONTHLY = "monthly#m{4990000 P1M 1 0}"
YEARLY = "yearly{39990000 P1Y 1 0}"
TRIAL = "monthly/trial#m#free{0 P1W 2 1, 990000 P1M 2 2, 4990000 P1M 1 0}"
SWITCH = "yearly/switch{29990000 P1Y 2 1, 39990000 P1Y 1 0}"
ACTIVE = f"[{BASIC}:state=1]"
PRICED = json.dumps([{"id": BASIC, "type": "subs", "price": "5", "currency": "USD"}])
STEP_UP = json.dumps({"country": "KR", "products": [{"id": BASIC, "type": "subs", "currency": "KRW", "basePlans": [
    {"id": "monthly", "price": "5000", "period": "P1M", "offers": [
        {"id": "trial", "phases": [{"price": "0", "period": "P1W"}]}]}]}]})
PREPAID = json.dumps([{"id": BASIC, "type": "subs", "currency": "USD", "basePlans": [
    {"id": "month", "type": "prepaid", "price": "6", "period": "P1M"}]}])
INSTALLMENTS = json.dumps({"country": "FR", "products": [{"id": BASIC, "type": "subs", "currency": "EUR", "basePlans": [
    {"id": "plan", "type": "installments", "price": "3", "period": "P1M", "commitmentPayments": 3}]}]})
ONCE = f"[{BASIC}:state=1 cancelled]"  # a prepaid plan never renews: autoRenewing is false
BOUGHT = f"[{PRODUCT}:state=1]"  # Purchase.PurchaseState.PURCHASED
PENDING = f"[{PRODUCT}:state=2]"


def open_screen(ctx, app, public_key=None):
    """The billing screen, once its connection, product query and purchase query have answered. With a public key, the
    screen checks purchase signatures against it."""
    app.open("gmsfixture://billing" + ("?billingKey=" + quote(public_key, safe="") if public_key else ""))
    line = app.wait_line("billing.connect ")
    ctx.expect(line is not None and line.startswith("billing.connect code=0 "), f"connected: {line}")
    app.wait_line("billing.products ")
    app.wait_line("billing.purchases ")
    app.command("wait 500")


def press(app, button, prefix):
    """The line a button leads to."""
    app.mark()
    app.command("tap-text " + button)
    return app.wait_line(prefix)


def expect_line(ctx, line, start, end, what):
    ctx.expect(line is not None and line.startswith(start) and line.endswith(end), f"{what}: {line}")


def buy(ctx, app, outcome, code, purchases):
    """One purchase flow with this outcome: what the purchases listener is told."""
    if outcome != "ok":
        answer = app.command("gms billing next " + outcome)
        ctx.expect(answer.startswith("ok"), f"`gms billing next {outcome}`: {answer}")
    updated = press(app, "launchBillingFlow", "billing.updated ")
    expect_line(ctx, updated, f"billing.updated code={code} ", "purchases=" + purchases, f"{outcome}: the listener")


def owned(ctx, app, purchases, what):
    line = press(app, "queryPurchases", "billing.purchases ")
    expect_line(ctx, line, "billing.purchases code=0 ", "purchases=" + purchases, what)


def token(app):
    return app.command("gms billing purchases").split()[0]


def run(ctx):
    if ctx.mode == "off":
        app = ctx.launch(OPTIONS)
        app.open("gmsfixture://billing")
        line = app.wait_line("billing.connect ")
        ctx.expect(line is not None and line.startswith("billing.connect code=3 "), f"unavailable: {line}")
        return
    purchase_and_restore(ctx)
    outcomes(ctx)
    subscriptions_and_messages(ctx)
    payment_problems(ctx)
    programs(ctx)
    user_choice(ctx)
    developer_billing(ctx)
    several_products(ctx)
    subscription_center(ctx)
    offers_and_lifecycle(ctx)
    price_changes(ctx)
    price_step_up(ctx)
    prepaid_plan(ctx)
    installment_plan(ctx)
    old_libraries(ctx)
    config_and_features(ctx)
    saved_products(ctx)
    signatures(ctx)
    bad_option(ctx)


def purchase_and_restore(ctx):
    options = [*OPTIONS, "--billing", CATALOG]
    app = ctx.launch(options)
    open_screen(ctx, app)
    lines = app.lines()
    ctx.expect(f'billing.products code=0 message="" found={PRODUCT} unfetched=' in lines, f"the product: {lines}")
    ctx.expect('billing.purchases code=0 message="" purchases=[]' in lines, f"nothing owned yet: {lines}")
    app.mark()
    app.command("tap-text launchBillingFlow")
    expect_line(ctx, app.wait_line("billing.flow "), "billing.flow code=0 ", '""', "the flow starts")
    expect_line(ctx, app.wait_line("billing.updated "), "billing.updated code=0 ", "purchases=" + BOUGHT, "bought")
    owned(ctx, app, BOUGHT, "owned after the purchase")
    line = press(app, "launchBillingFlow", "billing.flow ")
    ctx.expect(line is not None and line.startswith("billing.flow code=7 "), f"a second purchase: {line}")
    app.quit()

    app = ctx.launch(options, fresh=False)
    open_screen(ctx, app)
    ctx.expect('billing.purchases code=0 message="" purchases=' + BOUGHT in app.lines(), f"restored: {app.lines()}")
    answer = app.command("gms billing purchases")
    ctx.expect(answer.endswith(f" {PRODUCT} inapp unacknowledged"), f"`gms billing purchases`: {answer}")
    panel_reads(ctx, app)
    acknowledge_and_consume(ctx, app)
    app.quit()

    app = ctx.launch(options)
    open_screen(ctx, app)
    ctx.expect('billing.purchases code=0 message="" purchases=[]' in app.lines(), f"--fresh owns nothing: {app.lines()}")


def panel_reads(ctx, app):
    """serve's panel reads the products and the next purchase's outcome from `gms billing`, and each purchase's token and
    state from `gms billing purchases`."""
    patterns = gms_panel.patterns()
    status = app.command("gms billing")
    listed = patterns["billing"].search(status)
    ctx.expect(listed is not None
               and all(patterns["product"].search(each) for each in listed.group(1).split(", ")),
               f"the panel reads the products: {status}")
    for each in app.command("gms billing purchases").split("; "):
        ctx.expect(patterns["purchase"].search(each) is not None, f"the panel reads the purchase: {each}")


def acknowledge_and_consume(ctx, app):
    line = press(app, "acknowledgePurchase", "billing.acknowledge ")
    expect_line(ctx, line, "billing.acknowledge code=0 ", '""', "acknowledged")
    answer = app.command("gms billing purchases")
    ctx.expect(answer.endswith(f" {PRODUCT} inapp acknowledged"), f"`gms billing purchases`: {answer}")
    line = press(app, "consumeAsync", "billing.consume ")
    expect_line(ctx, line, "billing.consume code=0 ", '""', "consumed")
    owned(ctx, app, "[]", "a consumed product is not owned")
    # With nothing owned the buttons send a token no purchase has: DEVELOPER_ERROR, as measured on devices.
    for button, prefix in (("acknowledgePurchase", "billing.acknowledge "), ("consumeAsync", "billing.consume ")):
        line = press(app, button, prefix)
        ctx.expect(line is not None and line.startswith(prefix + "code=5 "), f"an unknown token: {line}")


def subscriptions_and_messages(ctx):
    app = ctx.launch([*OPTIONS, "--billing", SUBSCRIPTIONS])
    open_screen(ctx, app)
    updated = press(app, "subscribeBasic", "billing.updated ")
    expect_line(ctx, updated, "billing.updated code=0 ", f"purchases=[{BASIC}:state=1]", "subscribed")
    answer = app.command("gms billing next pending")
    ctx.expect(answer.startswith("ok"), f"`gms billing next pending`: {answer}")
    updated = press(app, "upgradeToPro", "billing.updated ")
    expect_line(ctx, updated, "billing.updated code=0 ", f"purchases=[{PRO}:state=2]", "a pending change")
    line = press(app, "querySubscriptions", "billing.subscriptions ")
    expect_line(ctx, line, "billing.subscriptions code=0 ", f"purchases=[{BASIC}:state=1 update={PRO},{PRO}:state=2]",
                "the old subscription stays while the change is pending")
    pending = [each.split()[0] for each in app.command("gms billing purchases").split("; ") if each.endswith("pending")]
    app.mark()
    answer = app.command("gms billing complete " + (pending[0] if pending else "none"))
    ctx.expect(answer.startswith("ok: completed"), f"`gms billing complete`: {answer}")
    expect_line(ctx, app.wait_line("billing.updated "), "billing.updated code=0 ", f"purchases=[{PRO}:state=1]",
                "the change is paid")
    line = press(app, "querySubscriptions", "billing.subscriptions ")
    expect_line(ctx, line, "billing.subscriptions code=0 ", f"purchases=[{PRO}:state=1]", "the old subscription is gone")

    app.mark()
    app.command("tap-text alternativeAndMessages")
    # BILLING_UNAVAILABLE for alternative billing without enrolling, and no action needed with no payment declined, as
    # measured on devices.
    line = app.wait_line("billing.alternative ")
    ctx.expect(line is not None and line.startswith("billing.alternative code=3 "), f"not enrolled: {line}")
    line = app.wait_line("billing.message ")
    ctx.expect(line == "billing.message code=0 token=null", f"no message: {line}")
    answer = app.command("gms")
    ctx.expect(answer.endswith("unknown codes: none"), f"no transaction went unanswered: {answer}")


def on_screen(ctx, app, text, button):
    """Presses a button of the Play Store's dialog once the dialog, which shows text, is up."""
    for _ in range(100):
        if text in app.command("nodes"):
            break
        app.command("wait 100")
    else:
        ctx.expect(False, f"a dialog that says {text!r}: {app.command('nodes')}")
        return
    app.mark()
    answer = app.command("tap-text " + button)
    ctx.expect(answer.startswith("tapped "), f"`tap-text {button}`: {answer}")


def says(ctx, app, button, want, what):
    line = press(app, button, want.split()[0] + " ")
    ctx.expect(line == want, f"{what}: {line}")


def enroll(ctx, app, program, on=True):
    answer = app.command(f"gms billing enroll {program} {'on' if on else 'off'}")
    ctx.expect(answer.startswith("ok: "), f"`gms billing enroll {program}`: {answer}")


def payment(ctx, app, token, state):
    answer = app.command(f"gms billing payment {token} {state}")
    ctx.expect(answer == f"ok: the payment of {token} is {state}", f"`gms billing payment {state}`: {answer}")


def payment_problems(ctx):
    """A declined subscription payment: the grace period, account hold, and the in-app message that fixes it."""
    app = ctx.launch([*OPTIONS, "--billing", SUBSCRIPTIONS])
    open_screen(ctx, app)
    updated = press(app, "subscribeBasic", "billing.updated ")
    expect_line(ctx, updated, "billing.updated code=0 ", f"purchases=[{BASIC}:state=1]", "subscribed")
    subscription = token(app)

    payment(ctx, app, subscription, "grace")
    answer = app.command("gms billing purchases")
    ctx.expect(" unacknowledged payment-grace period-end=" in answer, f"`gms billing purchases`: {answer}")
    line = press(app, "querySubscriptions", "billing.subscriptions ")
    expect_line(ctx, line, "billing.subscriptions code=0 ", f"purchases=[{BASIC}:state=1]", "the grace period serves it")
    app.mark()
    app.command("tap-text alternativeAndMessages")
    on_screen(ctx, app, "Payment declined", "Not now")
    line = app.wait_line("billing.message ")
    ctx.expect(line == "billing.message code=0 token=null", f"a dismissed message: {line}")

    payment(ctx, app, subscription, "hold")
    line = press(app, "querySubscriptions", "billing.subscriptions ")
    expect_line(ctx, line, "billing.subscriptions code=0 ", "purchases=[]", "account hold withholds it")
    line = press(app, "querySuspended", "billing.suspended ")
    expect_line(ctx, line, "billing.suspended code=0 ", f"purchases=[{BASIC}:state=1 suspended]", "listed when asked")
    app.quit()

    app = ctx.launch([*OPTIONS, "--billing", SUBSCRIPTIONS], fresh=False)
    open_screen(ctx, app)
    app.mark()
    app.command("tap-text alternativeAndMessages")
    on_screen(ctx, app, "Payment declined", "Update payment method")
    line = app.wait_line("billing.message ")
    ctx.expect(line == f"billing.message code=1 token={subscription}", f"the payment fixed in the message: {line}")
    line = press(app, "querySubscriptions", "billing.subscriptions ")
    expect_line(ctx, line, "billing.subscriptions code=0 ", f"purchases=[{BASIC}:state=1]", "and it is served again")
    answer = app.command("gms billing payment no-such-token grace")
    ctx.expect(answer == "error: no paid subscription no-such-token", f"`gms billing payment`: {answer}")

    payment(ctx, app, subscription, "hold")
    payment(ctx, app, subscription, "grace")
    answer = app.command("gms billing purchases")
    ctx.expect(" payment-grace " in answer, f"a grace period after account hold: {answer}")
    payment(ctx, app, subscription, "hold")
    app.command("gms billing next pending")
    updated = press(app, "subscribeBasic", "billing.updated ")
    expect_line(ctx, updated, "billing.updated code=0 ", f"purchases=[{BASIC}:state=2]", "bought again while on hold")
    pending = [each.split()[0] for each in app.command("gms billing purchases").split("; ") if " pending" in each]
    answer = app.command("gms billing complete " + (pending[0] if pending else "none"))
    ctx.expect(answer.startswith("ok: completed"), f"`gms billing complete`: {answer}")
    answer = app.command("gms billing purchases")
    ctx.expect(";" not in answer and subscription not in answer, f"paid, it replaces the held one: {answer}")
    answer = app.command("gms")
    ctx.expect(answer.endswith("unknown codes: none"), f"no transaction went unanswered: {answer}")


def reported(ctx, app, button, item, what):
    """A reporting call's external transaction token."""
    line = press(app, button, item + " ")
    ok = line is not None and line.startswith(item + " code=0 apksim-external.")
    ctx.expect(ok, f"{what}: {line}")
    return line.split()[-1] if ok else None


def programs(ctx):
    """Alternative billing only, external offers and the billing programs' forms of them: refused until enrolled."""
    app = ctx.launch(OPTIONS)
    app.open("gmsfixture://programs")
    line = app.wait_line("programs.connect ")
    ctx.expect(line == "programs.connect code=0", f"connected: {line}")

    # Not enrolled, as devices answered.
    for button, want in (("altAvailable", "programs.alternativeAvailable code=3"),
                         ("altDetails", "programs.alternativeDetails code=3"),
                         ("offerAvailable", "programs.offerAvailable code=3"),
                         ("offerDetails", "programs.offerDetails code=3"),
                         ("linkAvailable", "programs.linkAvailable code=3 program=1"),
                         ("linkDetails", "programs.linkDetails code=3"),
                         ("programAvailable", "programs.programAvailable code=3 program=3"),
                         ("programDetails", "programs.programDetails code=3")):
        says(ctx, app, button, want, "not enrolled")
    for button, item, shows, code in (("altDialog", "programs.alternativeDialogClosed", "not in the alternative", 1),
                                      ("offerDialog", "programs.offerDialogClosed", "Server error.", 6)):
        app.mark()
        app.command("tap-text " + button)
        on_screen(ctx, app, shows, "OK")
        line = app.wait_line(item + " ")
        ctx.expect(line == f"{item} code={code}", f"not enrolled: {line}")
    says(ctx, app, "launchLink", "programs.link code=3", "not enrolled")

    for program in ("alternative-billing-only", "external-offer", "external-content-link"):
        enroll(ctx, app, program)
    answer = app.command("gms billing")
    ctx.expect("; enrolled in alternative-billing-only, external-offer, external-content-link;" in answer,
               f"`gms billing`: {answer}")
    for button, want in (("altAvailable", "programs.alternativeAvailable code=0"),
                         ("offerAvailable", "programs.offerAvailable code=0"),
                         ("linkAvailable", "programs.linkAvailable code=0 program=1"),
                         ("programAvailable", "programs.programAvailable code=0 program=3")):
        says(ctx, app, button, want, "enrolled")
    tokens = [reported(ctx, app, button, item, "enrolled") for button, item in
              (("altDetails", "programs.alternativeDetails"), ("offerDetails", "programs.offerDetails"),
               ("linkDetails", "programs.linkDetails"), ("programDetails", "programs.programDetails"))]
    ctx.expect(len(set(tokens)) == 4, f"a new token each time: {tokens}")

    app.mark()
    app.command("tap-text altDialog")
    on_screen(ctx, app, "Alternative billing", "Continue")
    line = app.wait_line("programs.alternativeDialogClosed ")
    ctx.expect(line == "programs.alternativeDialogClosed code=0", f"accepted: {line}")
    says(ctx, app, "altDialog", "programs.alternativeDialogClosed code=0", "not shown again")

    app.mark()
    app.command("tap-text offerDialog")
    on_screen(ctx, app, "purchases outside Google Play", "Cancel")
    line = app.wait_line("programs.offerDialogClosed ")
    ctx.expect(line == "programs.offerDialogClosed code=1", f"cancelled: {line}")
    app.mark()
    app.command("tap-text offerDialog")
    on_screen(ctx, app, "purchases outside Google Play", "Continue")
    line = app.wait_line("programs.offerDialogClosed ")
    ctx.expect(line == "programs.offerDialogClosed code=0", f"accepted: {line}")
    app.mark()
    app.command("tap-text offerDialog")
    on_screen(ctx, app, "purchases outside Google Play", "Cancel")  # shown each time
    app.wait_line("programs.offerDialogClosed ")

    app.mark()
    app.command("tap-text launchLink")
    on_screen(ctx, app, "https://example.com/offer", "Continue")
    line = app.wait_line("programs.link ")
    ctx.expect(line == "programs.link code=0", f"the external link: {line}")
    ctx.expect(any("a device would now open https://example.com/offer" in each for each in app.output),
               "the link a device would open is logged")
    app.mark()
    app.command("tap-text launchLink")
    on_screen(ctx, app, "https://example.com/offer", "Cancel")
    line = app.wait_line("programs.link ")
    ctx.expect(line == "programs.link code=1", f"a cancelled link: {line}")
    answer = app.command("gms")
    ctx.expect(answer.endswith("unknown codes: none"), f"no transaction went unanswered: {answer}")
    app.quit()

    app = ctx.launch(OPTIONS, fresh=False)
    answer = app.command("gms billing")
    ctx.expect("enrolled in alternative-billing-only" in answer, f"enrollment is kept: {answer}")
    enroll(ctx, app, "external-offer", on=False)
    app.open("gmsfixture://programs")
    app.wait_line("programs.connect ")
    says(ctx, app, "offerAvailable", "programs.offerAvailable code=3", "no longer enrolled")


def user_choice(ctx):
    """A user choice billing app's purchase: the choice screen, once enrolled."""
    app = ctx.launch([*OPTIONS, "--billing", CATALOG])
    app.open("gmsfixture://programs?choice=1")
    line = app.wait_line("programs.connect ")
    ctx.expect(line == "programs.connect code=0", f"connected: {line}")
    line = press(app, "buyWithChoice", "programs.updated ")
    ctx.expect(line == "programs.updated code=0 purchases=1", f"not enrolled: bought with no choice: {line}")
    app.command("gms billing clear")
    enroll(ctx, app, "user-choice-billing")

    app.mark()
    app.command("tap-text buyWithChoice")
    on_screen(ctx, app, "Choose how to pay", "Alternative billing")
    line = app.wait_line("programs.choice ")
    ok = line is not None and line.startswith("programs.choice apksim-external.")
    ctx.expect(ok and line.endswith(f" {PRODUCT}:inapp"), f"the alternative choice: {line}")
    answer = app.command("gms billing purchases")
    ctx.expect(answer == "no purchases", f"nothing bought: {answer}")

    app.mark()
    app.command("tap-text buyWithChoice")
    on_screen(ctx, app, "Choose how to pay", "Google Play")
    line = app.wait_line("programs.updated ")
    ctx.expect(line == "programs.updated code=0 purchases=1", f"the Google Play choice: {line}")
    app.command("gms billing clear")

    app.mark()
    app.command("tap-text buyWithChoice")
    for _ in range(100):
        if "Choose how to pay" in app.command("nodes"):
            break
        app.command("wait 100")
    app.mark()
    app.command("back")
    line = app.wait_line("programs.updated ")
    ctx.expect(line == "programs.updated code=1", f"backed out of the choice: {line}")

    app.command("gms billing clear")
    app.mark()
    app.command("tap-text buyWithChoice")
    for _ in range(100):
        if "Choose how to pay" in app.command("nodes"):
            break
        app.command("wait 100")
    app.command("gms billing product remove " + PRODUCT)
    app.command("tap-text Google Play")
    on_screen(ctx, app, "not available for purchase", "OK")
    line = app.wait_line("programs.updated ")
    ctx.expect(line == "programs.updated code=6", f"the product gone while the choice was up: {line}")


def choose(ctx, app, button):
    """Buys on the programs screen, presses `button` on the choice screen."""
    app.mark()
    app.command("tap-text buyWithChoice")
    on_screen(ctx, app, "Choose how to pay", button)


def developer_billing(ctx):
    """External payments and billing choice: developerBillingOptionParams on a purchase, and billing choice's own calls."""
    app = ctx.launch([*OPTIONS, "--billing", CATALOG])
    app.open("gmsfixture://programs?program=4")
    line = app.wait_line("programs.connect ")
    ctx.expect(line == "programs.connect code=0", f"connected: {line}")
    for button, want in (("payAvailable", "programs.payAvailable code=3 program=4"),
                         ("payDetails", "programs.payDetails code=3"),
                         ("choiceAvailable", "programs.choiceAvailable code=6 program=5 screen=0 link=false"),
                         ("choiceDetails", "programs.choiceDetails code=3"),
                         ("choiceInfo", "programs.choiceInfo code=3"),
                         ("choiceLink", "programs.choiceLink code=3")):
        says(ctx, app, button, want, "not enrolled")
    app.mark()
    app.command("tap-text programInfo")
    on_screen(ctx, app, "Something went wrong.", "OK")
    line = app.wait_line("programs.programInfo ")
    ctx.expect(line == "programs.programInfo code=1", f"the information screen, not enrolled: {line}")
    line = press(app, "buyWithChoice", "programs.updated ")
    ctx.expect(line == "programs.updated code=0 purchases=1", f"not enrolled: bought with no choice: {line}")
    app.command("gms billing clear")

    enroll(ctx, app, "external-payments")
    says(ctx, app, "payAvailable", "programs.payAvailable code=0 program=4", "enrolled")
    reported(ctx, app, "payDetails", "programs.payDetails", "enrolled")
    choose(ctx, app, "Alternative billing")
    line = app.wait_line("programs.developer ")
    ok = line is not None and line.startswith("programs.developer apksim-external.")
    ctx.expect(ok and line.endswith(f" {PRODUCT}:inapp https://example.com/pay"), f"the developer's billing: {line}")
    ctx.expect(any("a device would now open https://example.com/pay" in each for each in app.output),
               "the link a device would open is logged")
    answer = app.command("gms billing purchases")
    ctx.expect(answer == "no purchases", f"nothing bought: {answer}")
    choose(ctx, app, "Google Play")
    line = app.wait_line("programs.updated ")
    ctx.expect(line == "programs.updated code=0 purchases=1", f"the Google Play choice: {line}")
    app.command("gms billing clear")

    enroll(ctx, app, "billing-choice")
    app.open("gmsfixture://programs?program=5")
    app.wait_line("programs.connect ")
    says(ctx, app, "choiceAvailable", "programs.choiceAvailable code=0 program=5 screen=2 link=true", "enrolled")
    reported(ctx, app, "choiceDetails", "programs.choiceDetails", "enrolled")
    says(ctx, app, "choiceInfo", "programs.choiceInfo code=0 https://apksim.invalid/play-billing-choice.png",
         "enrolled")
    choose(ctx, app, "Alternative billing")
    line = app.wait_line("programs.developer ")
    ctx.expect(line == f"programs.developer token-from-the-app {PRODUCT}:inapp https://example.com/pay",
               f"billing choice's developer billing, with the app's token: {line}")
    app.mark()
    app.command("tap-text choiceLink")
    on_screen(ctx, app, "https://example.com/offer", "Continue")
    line = app.wait_line("programs.choiceLink ")
    ctx.expect(line == "programs.choiceLink code=0", f"billing choice's external link: {line}")

    enroll(ctx, app, "billing-choice-developer-screen")
    says(ctx, app, "choiceAvailable", "programs.choiceAvailable code=0 program=5 screen=1 link=true",
         "the app draws the choice screen")
    line = press(app, "buyWithChoice", "programs.updated ")
    ctx.expect(line == "programs.updated code=0 purchases=1", f"no choice screen of the store's: {line}")
    answer = app.command("gms")
    ctx.expect(answer.endswith("unknown codes: none"), f"no transaction went unanswered: {answer}")


def several_products(ctx):
    """Several one-time products, and a subscription with an add-on, in one purchase."""
    app = ctx.launch([*OPTIONS, "--billing", CATALOG, "--billing", SUBSCRIPTIONS])
    app.command(f"gms billing product add {EXTRA} inapp 2.00 USD")
    open_screen(ctx, app)
    both = f"purchases=[{PRODUCT}+{EXTRA}:state=1]"
    updated = press(app, "buyTwo", "billing.updated ")
    expect_line(ctx, updated, "billing.updated code=0 ", both, "two products bought")
    line = press(app, "queryPurchases", "billing.purchases ")
    expect_line(ctx, line, "billing.purchases code=0 ", both, "one purchase of both")
    answer = app.command("gms billing purchases")
    ctx.expect(answer.endswith(f" {PRODUCT}+{EXTRA} inapp unacknowledged"), f"`gms billing purchases`: {answer}")
    for button in ("buyTwo", "launchBillingFlow"):
        line = press(app, button, "billing.flow ")
        ctx.expect(line is not None and line.startswith("billing.flow code=7 "), f"{button}, owned: {line}")
    line = press(app, "consumeAsync", "billing.consume ")
    expect_line(ctx, line, "billing.consume code=0 ", '""', "consumed")
    owned(ctx, app, "[]", "consuming the purchase frees both")

    updated = press(app, "subscribeAddOn", "billing.updated ")
    expect_line(ctx, updated, "billing.updated code=0 ", f"purchases=[{BASIC}+{PRO}:state=1]", "with an add-on")
    updated = press(app, "dropAddOn", "billing.updated ")
    expect_line(ctx, updated, "billing.updated code=0 ", f"purchases=[{BASIC}:state=1]", "the add-on dropped")
    line = press(app, "querySubscriptions", "billing.subscriptions ")
    expect_line(ctx, line, "billing.subscriptions code=0 ", f"purchases=[{BASIC}:state=1]", "in place of the old one")
    line = press(app, "buyMixed", "billing.flow ")
    ctx.expect(line is not None and line.startswith("billing.flow code=5 "), f"one-time and subscription: {line}")
    app.quit()

    # The subscription that replaced the one with the add-on, after a restart: managed, and remembered once it is gone.
    app = ctx.launch([*OPTIONS, "--billing", CATALOG, "--billing", SUBSCRIPTIONS], fresh=False)
    app.open("gmsfixture://subscriptions")
    app.wait_line("billing.connect ")
    flow(ctx, app, "CANCEL", "Cancel this subscription?", "Cancel subscription", 0, f"[{BASIC}:state=1 cancelled]")
    clock(ctx, app, "2036-01-01T00:00:00Z")
    listed(ctx, app, "[]", "[]", "the cancelled one has ended")
    flow(ctx, app, "CANCEL", "not available", "OK", 1, "[]")


def subscription_center(ctx):
    """The Play Store link to the subscriptions, general and of one subscription: cancel and resubscribe."""
    options = [*OPTIONS, "--billing", SUBSCRIPTIONS]
    app = ctx.launch(options)
    open_screen(ctx, app)
    updated = press(app, "subscribeBasic", "billing.updated ")
    expect_line(ctx, updated, "billing.updated code=0 ", f"purchases=[{BASIC}:state=1]", "subscribed")
    app.mark()
    app.command("tap-text subscriptionCenter")
    line = app.wait_line("billing.store ")
    ctx.expect(line == "billing.store resolves=true", f"the link resolves: {line}")
    on_screen(ctx, app, f"{BASIC} (active)", f"{BASIC} (active)")
    on_screen(ctx, app, "It renews automatically.", "Cancel subscription")
    line = app.wait_line("billing.resumed ")
    expect_line(ctx, line, "billing.resumed code=0 ", f"purchases=[{BASIC}:state=1 cancelled]", "cancelled")
    answer = app.command("gms billing purchases")
    ctx.expect(" canceled period-end=" in answer, f"`gms billing purchases`: {answer}")
    app.quit()

    app = ctx.launch(options, fresh=False)
    open_screen(ctx, app)
    app.command("tap-text manageSubscription")
    on_screen(ctx, app, "Cancelled: it does not renew.", "Resubscribe")
    line = app.wait_line("billing.resumed ")
    expect_line(ctx, line, "billing.resumed code=0 ", f"purchases=[{BASIC}:state=1]", "resubscribed")
    app.mark()
    app.command("tap-text manageSubscription")
    on_screen(ctx, app, "It renews automatically.", "Close")
    line = app.wait_line("billing.resumed ")
    expect_line(ctx, line, "billing.resumed code=0 ", f"purchases=[{BASIC}:state=1]", "closed: unchanged")


def clock(ctx, app, at):
    answer = app.command("clock " + at)
    ctx.expect(answer.startswith(at[:10]), f"`clock {at}`: {answer}")


def state(ctx, app, want, what):
    """`gms billing purchases`: the one subscription's line has `want` (a string, or several) after its token and
    product."""
    answer = app.command("gms billing purchases")
    words = answer.split(" ", 1)
    wants = [want] if isinstance(want, str) else want
    ctx.expect(len(words) == 2 and words[1].startswith(f"{BASIC} subs ") and all(each in answer for each in wants),
               f"{what}: {answer}")


def listed(ctx, app, active, suspended, what):
    """What an app is told it owns, without and with includeSuspendedSubscriptions."""
    says(ctx, app, "querySubscriptions", "billing.subscriptions " + active, what)
    says(ctx, app, "querySuspended", "billing.suspended " + suspended, what + ", suspended ones too")


def flow(ctx, app, action, shows, button, code, purchases):
    """One management action's flow: its dialog (which says `shows`) and button, the flow's answer and what the purchases
    listener is told."""
    app.mark()
    app.command("tap-text flow" + action)
    on_screen(ctx, app, shows, button)
    line = app.wait_line("billing.manage ")
    ctx.expect(line == f"billing.manage {action} code={code}", f"the flow of {action}: {line}")
    line = app.wait_line("billing.updated ")
    ctx.expect(line == f"billing.updated code=0 purchases={purchases}", f"the listener after {action}: {line}")


def offers_and_lifecycle(ctx):
    """Base plans and offers, and a subscription's life by the app's clock."""
    options = [*OPTIONS, "--billing", OFFERS]
    app = ctx.launch(options)
    clock(ctx, app, "2030-01-01T00:00:00Z")
    app.open("gmsfixture://subscriptions")
    line = app.wait_line("billing.connect ")
    ctx.expect(line == "billing.connect code=0", f"connected: {line}")
    says(ctx, app, "queryOffers", f"billing.offers {TRIAL}; {MONTHLY}; {YEARLY}", "a new account's offers")
    says(ctx, app, "subscribeFirstOffer", "billing.flow code=0", "the trial's flow")
    line = app.wait_line("billing.updated ")
    ctx.expect(line == f"billing.updated code=0 purchases={ACTIVE}", f"the trial: {line}")
    state(ctx, app, "period-end=2030-01-08T00:0", "the free week")
    says(ctx, app, "listActions", f"billing.actions {BASIC}:CANCEL,PAUSE", "an active one's actions")
    # The free week, then two months at the introductory price, then the plan's months.
    for at, end in (("2030-01-09", "2030-02-08"), ("2030-02-09", "2030-03-08"), ("2030-03-09", "2030-04-08")):
        clock(ctx, app, at + "T00:00:00Z")
        state(ctx, app, f"period-end={end}T00:0", f"renewed by {at}")

    flow(ctx, app, "CANCEL", "Cancel this subscription?", "Cancel subscription", 0, f"[{BASIC}:state=1 cancelled]")
    panel_reads(ctx, app)  # two base plans, and a cancelled purchase
    says(ctx, app, "listActions", f"billing.actions {BASIC}:RESTORE", "a cancelled one's actions")
    flow(ctx, app, "PAUSE", "not available", "OK", 1, f"[{BASIC}:state=1 cancelled]")  # while cancelled
    flow(ctx, app, "RESTORE", "it renews again", "Resubscribe", 0, ACTIVE)
    flow(ctx, app, "PAUSE", "1 month", "1 month", 0, ACTIVE)
    says(ctx, app, "listActions", f"billing.actions {BASIC}:CANCEL,RESUME", "a scheduled pause's actions")
    state(ctx, app, "period-end=2030-04-08T00:0", "served until the period ends")
    ctx.expect(" pause=P1M " in app.command("gms billing purchases"), "the pause is scheduled")
    app.quit()

    app = ctx.launch(options, fresh=False)
    clock(ctx, app, "2030-04-09T00:00:00Z")
    app.open("gmsfixture://subscriptions")
    app.wait_line("billing.connect ")
    listed(ctx, app, "[]", f"[{BASIC}:state=1 suspended]", "paused")
    state(ctx, app, " paused resumes=2030-05-08T00:0", "paused for a month, after a restart")
    flow(ctx, app, "RESUME", "Resume it now?", "Resume", 0, ACTIVE)
    state(ctx, app, "period-end=2030-05-09T00:0", "resumed: billed from then")

    token_ = token(app)
    answer = app.command(f"gms billing pause {token_} P1W")
    ctx.expect(answer == "error: a pause of this plan is P1M, P2M, P3M", f"a monthly plan's pause: {answer}")
    answer = app.command(f"gms billing pause {token_} P2M")
    ctx.expect(answer.startswith("ok: "), f"`gms billing pause`: {answer}")
    clock(ctx, app, "2030-05-10T00:00:00Z")
    state(ctx, app, " paused resumes=2030-07-09T00:0", "paused for two months")
    clock(ctx, app, "2030-07-10T00:00:00Z")
    state(ctx, app, "period-end=2030-08-09T00:0", "resumed by itself")

    # The grace period (P3D) serves it, account hold does not, and the payment made restarts its billing.
    payment(ctx, app, token_, "grace")
    listed(ctx, app, ACTIVE, ACTIVE, "in the grace period")
    clock(ctx, app, "2030-07-14T00:00:00Z")
    listed(ctx, app, "[]", f"[{BASIC}:state=1 suspended]", "on account hold after it")
    says(ctx, app, "listActions", f"billing.actions {BASIC}:CANCEL,FIX_PAYMENT", "on hold")
    flow(ctx, app, "FIX_PAYMENT", "Fix your payment method", "Update payment method", 0, ACTIVE)
    state(ctx, app, "period-end=2030-08-14T00:0", "recovered: billed from then")

    payment(ctx, app, token_, "grace")
    clock(ctx, app, "2030-09-13T00:00:00Z")  # past the 60 days of grace and hold
    listed(ctx, app, "[]", "[]", "expired after account hold")
    answer = app.command("gms billing purchases")
    ctx.expect(answer == "no purchases", f"expired: {answer}")
    flow(ctx, app, "CANCEL", "not available", "OK", 1, "[]")  # it is gone
    says(ctx, app, "queryOffers", f"billing.offers {MONTHLY}; {YEARLY}", "the trial is not offered again")
    says(ctx, app, "subscribeFirstOffer", "billing.flow code=0", "the plan alone")
    app.wait_line("billing.updated ")
    state(ctx, app, "period-end=2030-10-13T00:0", "no free week")
    says(ctx, app, "queryOffers", f"billing.offers {MONTHLY}; {SWITCH}; {YEARLY}", "the offer for who has it")
    flow(ctx, app, "CANCEL", "Cancel this subscription?", "Cancel subscription", 0, f"[{BASIC}:state=1 cancelled]")
    clock(ctx, app, "2030-10-14T00:00:00Z")
    listed(ctx, app, "[]", "[]", "a cancelled one expires at its period's end")
    answer = app.command("gms")
    ctx.expect(answer.endswith("unknown codes: none"), f"no transaction went unanswered: {answer}")
    app.quit()

    # The free trial's offer token, kept by the app after the account has had the trial.
    app = ctx.launch(options)
    clock(ctx, app, "2031-01-01T00:00:00Z")
    app.open("gmsfixture://subscriptions")
    app.wait_line("billing.connect ")
    says(ctx, app, "queryOffers", f"billing.offers {TRIAL}; {MONTHLY}; {YEARLY}", "--fresh: a new account again")
    says(ctx, app, "subscribeRemembered", "billing.flow code=0", "the trial again")
    app.wait_line("billing.updated ")
    flow(ctx, app, "CANCEL", "Cancel this subscription?", "Cancel subscription", 0, f"[{BASIC}:state=1 cancelled]")
    clock(ctx, app, "2031-01-09T00:00:00Z")
    listed(ctx, app, "[]", "[]", "cancelled in the free week, it ends with it")
    app.mark()
    app.command("tap-text subscribeRemembered")
    on_screen(ctx, app, "not available for purchase", "OK")
    line = app.wait_line("billing.updated ")
    ctx.expect(line == "billing.updated code=6 purchases=null", f"a trial taken twice: {line}")
    app.quit()


def subscriptions(ctx, options, at):
    """A launch with these products at this time, on the subscriptions screen."""
    app = ctx.launch([*OPTIONS, "--billing", options])
    clock(ctx, app, at)
    app.open("gmsfixture://subscriptions")
    line = app.wait_line("billing.connect ")
    ctx.expect(line == "billing.connect code=0", f"connected: {line}")
    return app


def subscribe(ctx, app, purchases, what):
    says(ctx, app, "subscribeFirstOffer", "billing.flow code=0", what)
    line = app.wait_line("billing.updated ")
    ctx.expect(line == f"billing.updated code=0 purchases={purchases}", f"{what}: {line}")


def price(ctx, app, words, moved=None):
    answer = app.command("gms billing price " + words)
    end = "" if moved is None else f"; {moved} subscribers move to it"
    ctx.expect(answer.startswith("ok: new purchases of ") and answer.endswith(end), f"`gms billing price {words}`: {answer}")


def message(ctx, app, shows, button, want):
    """The in-app message and what its button answers."""
    app.mark()
    app.command("tap-text showMessages")
    on_screen(ctx, app, shows, button)
    line = app.wait_line("billing.message ")
    ctx.expect(line == want, f"the in-app message: {line}")


def price_changes(ctx):
    """A price change moves subscribers at a renewal: an opt-in increase only once accepted, else it cancels."""
    app = subscriptions(ctx, PRICED, "2030-01-01T00:00:00Z")
    subscribe(ctx, app, ACTIVE, "subscribed at 5")
    app.command("tap-text openFromRedirect")  # the activity that opens the link finishes at once
    on_screen(ctx, app, "It renews automatically.", "Close")
    app.command("wait 500")
    price(ctx, app, f"{BASIC} 4")
    says(ctx, app, "queryOffers", "billing.offers base{4000000 P1M 1 0}", "a new price for new purchases")
    state(ctx, app, "period-end=2030-02-01T00:0", "the subscriber's month")
    ctx.expect("new-price" not in app.command("gms billing purchases"), "the legacy price is kept")

    price(ctx, app, f"{BASIC} 6 opt-in", 1)
    state(ctx, app, " new-price=6@2030-02-07T00:0", "an increase after 37 days' notice")
    ctx.expect(app.command("gms billing purchases").endswith(" unconfirmed"), "not accepted yet")
    panel_reads(ctx, app)
    says(ctx, app, "listActions", f"billing.actions {BASIC}:CANCEL,CONFIRM_PRICE_CHANGE,PAUSE", "an increase to accept")
    message(ctx, app, "goes up from", "Not now", "billing.message code=0 token=null")
    clock(ctx, app, "2030-02-02T00:00:00Z")
    state(ctx, app, ("period-end=2030-03-01T00:0", " price=5"), "renewed before the increase applies, at 5")
    flow(ctx, app, "CONFIRM_PRICE_CHANGE", "goes up from", "Accept new price", 0, ACTIVE)
    says(ctx, app, "listActions", f"billing.actions {BASIC}:CANCEL,PAUSE", "accepted")
    clock(ctx, app, "2030-03-02T00:00:00Z")
    state(ctx, app, ("period-end=2030-04-01T00:0", " price=6"), "renewed at the accepted price")

    price(ctx, app, f"{BASIC} 8 opt-in", 1)  # applies from April 8
    clock(ctx, app, "2030-04-02T00:00:00Z")
    state(ctx, app, ("period-end=2030-05-01T00:0", " price=6"), "still at 6 before the increase applies")
    clock(ctx, app, "2030-05-02T00:00:00Z")
    listed(ctx, app, "[]", "[]", "an increase not accepted cancels it at the renewal")

    subscribe(ctx, app, ACTIVE, "subscribed again, at 8")
    price(ctx, app, f"{BASIC} 10 opt-out", 1)
    state(ctx, app, " new-price=10@2030-06-01T00:0", "an opt-out increase after 30 days' notice")
    says(ctx, app, "listActions", f"billing.actions {BASIC}:CANCEL,PAUSE", "nothing to accept")
    clock(ctx, app, "2030-06-03T00:00:00Z")
    state(ctx, app, ("period-end=2030-07-02T00:0", " price=10"), "charged without consent")
    price(ctx, app, f"{BASIC} 3 opt-in", 1)
    clock(ctx, app, "2030-07-03T00:00:00Z")
    state(ctx, app, " price=3", "a decrease needs no consent")
    answer = app.command(f"gms billing price {BASIC}/nothing 2")
    ctx.expect(answer == f"error: name one of its base plans: {BASIC}/base", f"an unknown plan: {answer}")
    answer = app.command("gms")
    ctx.expect(answer.endswith("unknown codes: none"), f"no transaction went unanswered: {answer}")
    app.quit()


def price_step_up(ctx):
    """South Korea: the step up after a free trial needs consent, given in the message, a flow or the Play Store."""
    app = subscriptions(ctx, STEP_UP, "2031-01-01T00:00:00Z")
    subscribe(ctx, app, ACTIVE, "the free week")
    says(ctx, app, "listActions", f"billing.actions {BASIC}:CANCEL,CONFIRM_PRICE_STEP_UP,PAUSE", "a step up to accept")
    message(ctx, app, "goes up from", "Accept new price", "billing.message code=1 token=set")
    says(ctx, app, "listActions", f"billing.actions {BASIC}:CANCEL,PAUSE", "accepted")
    clock(ctx, app, "2031-01-09T00:00:00Z")
    state(ctx, app, ("period-end=2031-02-08T00:0", " price=5000"), "the month at 5000")
    app.quit()

    app = subscriptions(ctx, STEP_UP, "2031-01-01T00:00:00Z")
    subscribe(ctx, app, ACTIVE, "the free week again")
    flow(ctx, app, "CONFIRM_PRICE_STEP_UP", "goes up from", "Accept new price", 0, ACTIVE)
    app.quit()
    app = subscriptions(ctx, STEP_UP, "2031-01-01T00:00:00Z")
    subscribe(ctx, app, ACTIVE, "the free week once more")
    app.command("tap-text openSubscription")
    on_screen(ctx, app, "goes up from", "Accept new price")
    app.command("wait 500")
    says(ctx, app, "listActions", f"billing.actions {BASIC}:CANCEL,PAUSE", "accepted in the Play Store")
    app.quit()
    app = subscriptions(ctx, STEP_UP, "2031-01-01T00:00:00Z")
    subscribe(ctx, app, ACTIVE, "a free week not accepted")
    clock(ctx, app, "2031-01-09T00:00:00Z")
    listed(ctx, app, "[]", "[]", "without consent it ends with the free week")
    app.quit()

    app = subscriptions(ctx, STEP_UP, "2031-01-01T00:00:00Z")
    subscribe(ctx, app, ACTIVE, "a free week, the plan's price then lowered")
    price(ctx, app, f"{BASIC} 4000 opt-in", 1)
    says(ctx, app, "listActions", f"billing.actions {BASIC}:CANCEL,CONFIRM_PRICE_STEP_UP,PAUSE", "still a step up")
    clock(ctx, app, "2031-01-09T00:00:00Z")
    listed(ctx, app, "[]", "[]", "the lower price needs consent all the same")
    app.quit()


def prepaid_plan(ctx):
    """A prepaid plan ends unless topped up: a top-up is a new purchase that adds its time."""
    app = subscriptions(ctx, PREPAID, "2032-01-01T00:00:00Z")
    says(ctx, app, "queryOffers", "billing.offers month{6000000 P1M 3 0}", "a prepaid plan")
    subscribe(ctx, app, ONCE, "a month paid")
    state(ctx, app, ("period-end=2032-02-01T00:0", " price=6 prepaid"), "until February")
    first = token(app)
    subscribe(ctx, app, ONCE, "topped up")
    state(ctx, app, "period-end=2032-03-01T00:0", "the month added")
    ctx.expect(token(app) != first and ";" not in app.command("gms billing purchases"), "a new token, one purchase")
    says(ctx, app, "subscribeFirstOffer", "billing.flow code=7", "no second top-up before February")
    says(ctx, app, "listActions", f"billing.actions {BASIC}:", "nothing to manage")
    flow(ctx, app, "CANCEL", "not available", "OK", 1, ONCE)
    answer = app.command(f"gms billing payment {token(app)} grace")
    ctx.expect(answer.endswith(" is prepaid: nothing is charged again"), f"no payment to decline: {answer}")
    clock(ctx, app, "2032-02-02T00:00:00Z")
    subscribe(ctx, app, ONCE, "topped up in February")
    state(ctx, app, "period-end=2032-04-01T00:0", "until April")

    clock(ctx, app, "2032-03-02T00:00:00Z")
    app.command("gms billing next pending")
    subscribe(ctx, app, f"[{BASIC}:state=2 cancelled]", "a pending top-up")
    says(ctx, app, "querySubscriptions",
         f"billing.subscriptions [{BASIC}:state=1 update={BASIC} cancelled,{BASIC}:state=2 cancelled]",
         "the old purchase stays while it is pending")
    pending = [each.split()[0] for each in app.command("gms billing purchases").split("; ") if " pending" in each]
    app.mark()
    app.command("gms billing complete " + (pending[0] if pending else "none"))
    line = app.wait_line("billing.updated ")
    ctx.expect(line == f"billing.updated code=0 purchases={ONCE}", f"the top-up paid: {line}")
    state(ctx, app, "period-end=2032-05-01T00:0", "and added")
    clock(ctx, app, "2032-05-02T00:00:00Z")
    listed(ctx, app, "[]", "[]", "expired at its end")
    app.quit()


def installment_plan(ctx):
    """An installment plan: cancelling and price changes wait for the commitment's end; sold only where Play sells it."""
    app = subscriptions(ctx, INSTALLMENTS, "2033-01-01T00:00:00Z")
    says(ctx, app, "queryOffers", "billing.offers plan commit=3,0{3000000 P1M 1 0}", "an installment plan")
    subscribe(ctx, app, ACTIVE, "committed to 3 payments")
    state(ctx, app, " commitment=3", "the first of 3")
    flow(ctx, app, "CANCEL", "Cancel this subscription?", "Cancel subscription", 0, f"[{BASIC}:state=1 cancelled]")
    clock(ctx, app, "2033-03-02T00:00:00Z")
    state(ctx, app, ("period-end=2033-04-01T00:0", " price=3 commitment=1"), "cancelled, still paying its commitment")
    listed(ctx, app, f"[{BASIC}:state=1 cancelled]", f"[{BASIC}:state=1 cancelled]", "and served")
    clock(ctx, app, "2033-04-02T00:00:00Z")
    listed(ctx, app, "[]", "[]", "expired at the commitment's end")

    subscribe(ctx, app, ACTIVE, "committed again")
    price(ctx, app, f"{BASIC} 4 opt-out", 1)
    clock(ctx, app, "2033-06-03T00:00:00Z")
    state(ctx, app, "price=3 commitment=1", "the commitment's price is firm")
    clock(ctx, app, "2033-07-03T00:00:00Z")
    state(ctx, app, ("period-end=2033-08-02T00:0", " price=4"), "the new price after it, a month at a time")
    ctx.expect("commitment=" not in app.command("gms billing purchases"), "no commitment left")
    app.command("gms billing clear")
    app.command("gms billing country US")
    says(ctx, app, "subscribeFirstOffer", "billing.flow skipped no-product-details 4", "not sold in this country")
    app.quit()


def old_library(ctx, apk, version):
    """testapks/gms-fixture/billing-legacy: a library before 6, then the old AIDL's own calls."""
    app = ctx.launch([*OPTIONS, "--billing", CATALOG, "--billing", SUBSCRIPTIONS], apk=apk)
    for want in ("legacy.connect code=0", f"legacy.skus.inapp code=0 found={PRODUCT}:inapp:990000:USD",
                 f"legacy.skus.subs code=0 found={BASIC}:subs:1990000:USD", "legacy.history code=0 records=[]",
                 "legacy.purchases code=0 purchases=[]", "legacy.aidl bound"):
        line = app.wait_line(want.split()[0] + " ")
        ctx.expect(line == want, f"{version}: {line}")

    def step(button, *wants):
        app.mark()
        app.command("tap-text " + button)
        for want in wants:
            line = app.wait_line(want.split()[0] + " ")
            ctx.expect(line == want, f"{version} {button}: {line}")

    step("buy", "legacy.flow code=0", f"legacy.updated code=0 purchases={BOUGHT}")
    step("history", f"legacy.history code=0 records=[{PRODUCT}]")
    # As both phones answered this app, which is not on Google Play; the purchases are answered as before.
    ctx.expect(app.command("gms billing published off").startswith("ok:"), "gms billing published off")
    ctx.expect("; the app is not published; products: " in app.command("gms billing"), "`gms billing` says so")
    step("history", "legacy.history code=6 records=[]")
    step("aidlQuery", "legacy.aidl.skus 0 1", "legacy.aidl.history 6 null")
    app.command("gms billing published on")
    step("consume", "legacy.consume code=0")
    step("purchases", "legacy.purchases code=0 purchases=[]")
    step("history", f"legacy.history code=0 records=[{PRODUCT}]")  # consumed, and still in the history
    step("aidlQuery", "legacy.aidl.skus 0 1", "legacy.aidl.purchases 0 []", f"legacy.aidl.history 0 [{PRODUCT}]")
    step("aidlBuy", "legacy.aidl.intent 0", f"legacy.aidl.result 0 {PRODUCT}")
    step("aidlConsume", "legacy.aidl.consume 0")
    step("subscribe", "legacy.flow code=0", f"legacy.updated code=0 purchases=[{BASIC}:state=1]")
    step("aidlReplace", "legacy.aidl.intent 0", f"legacy.aidl.result 0 {PRO}")
    answer = app.command("gms billing purchases")
    ctx.expect(f" {PRO} subs " in answer and BASIC not in answer, f"{version}: the subscription replaced: {answer}")
    answer = app.command("gms")
    ctx.expect(answer.endswith("unknown codes: none"), f"{version}: no transaction went unanswered: {answer}")
    app.quit()


def old_libraries(ctx):
    """Play Billing 4.1.0 and 5.2.1, built by the fixture's build.sh; its --release builds them with R8, and those are
    checked when they are there."""
    folder = ctx.apk.parents[1] / "legacy"
    for version in ("4", "5"):
        apk = folder / f"gms-fixture-billing-{version}.apk"
        if ctx.expect(apk.is_file(), f"the old library's APK is built: {apk}"):
            old_library(ctx, apk, "billing " + version)
        release = folder / f"gms-fixture-billing-{version}-release.apk"
        if release.is_file():
            old_library(ctx, release, f"billing {version} with R8")
        else:
            print(f"     billing: no R8 build to check ({release.name}: testapks/gms-fixture/build.sh --release)")


def billing_config(ctx, app, country):
    line = press(app, "getBillingConfig", "billing.config ")
    ctx.expect(line == f'billing.config code=0 message="" country={country}', f"the billing config: {line}")


def config_and_features(ctx):
    app = ctx.launch(OPTIONS)
    open_screen(ctx, app)
    line = press(app, "listFeatures", "billing.features ")
    # As on a device whose Play Store is as new: the library answers from the API version alone.
    ctx.expect(line == "billing.features subscriptions=0 subscriptionsUpdate=0 priceChangeConfirmation=0 aaa=0 bbb=0 "
                       "fff=0 ggg=0 jjj=0 kkk=0 nnn=0 ccc=0 ddd=0 eee=0 hhh=0 iii=0 lll=0 mmm=0 ooo=0 ppp=0 qqq=5",
               f"the features: {line}")
    billing_config(ctx, app, "US")
    app.command("locale fr-FR")
    app.command("wait 500")
    open_screen(ctx, app)
    billing_config(ctx, app, "FR")
    for command, country in (("DE", "DE"), ("default", "FR")):
        answer = app.command("gms billing country " + command)
        ctx.expect(answer == f"ok: the billing country is {country}", f"`gms billing country {command}`: {answer}")
        billing_config(ctx, app, country)
    answer = app.command("gms billing country de")
    ctx.expect(answer == "error: a country is two capital letters like FR: de", f"a bad country: {answer}")
    app.quit()

    app = ctx.launch([*OPTIONS, "--billing", OFFERS, "--locale", "ko-KR"])
    open_screen(ctx, app)
    billing_config(ctx, app, "JP")  # --billing's country before the locale's
    answer = app.command("gms billing country US")
    ctx.expect(answer == "ok: the billing country is US", f"`gms billing country`: {answer}")
    app.quit()
    app = ctx.launch([*OPTIONS, "--billing", OFFERS], fresh=False)
    open_screen(ctx, app)
    billing_config(ctx, app, "US")  # the command's before --billing's, and kept
    app.quit()

    app = ctx.launch([*OPTIONS, "--locale", "ko-KR"])
    open_screen(ctx, app)
    billing_config(ctx, app, "KR")


def products(ctx, app, has, lacks, what):
    answer = app.command("gms billing")
    ctx.expect(all(each in answer for each in has) and not any(each in answer for each in lacks), f"{what}: {answer}")


def saved_products(ctx):
    saved = f"{PRODUCT} inapp 1.50 EUR"
    app = ctx.launch(OPTIONS)
    for line in (f"{PRODUCT} inapp 1.50 EUR Saved product", f"{BASIC} subs 1.99 USD"):
        answer = app.command("gms billing product add " + line)
        ctx.expect(answer.startswith("ok: added "), f"`gms billing product add {line}`: {answer}")
    for command in (f"price {PRODUCT} 9", f"price {BASIC} 8", f"product remove {PRODUCT}", "product clear",
                    f"product add {PRODUCT} inapp 1.50 EUR Saved product", f"product add {BASIC} subs 1.99 USD"):
        answer = app.command("gms billing " + command)
        ctx.expect(answer.startswith("ok: "), f"`gms billing {command}`: {answer}")
    products(ctx, app, [saved, f"{BASIC} subs 1.99 USD"], [], "added again, at the new price")
    app.quit()

    app = ctx.launch(OPTIONS, fresh=False)
    open_screen(ctx, app)
    ctx.expect(f'billing.products code=0 message="" found={PRODUCT} unfetched=' in app.lines(),
               f"an added product after a restart: {app.lines()}")
    products(ctx, app, [saved, f"{BASIC} subs 1.99 USD"], [], "both are kept")
    answer = app.command("gms billing product remove " + BASIC)
    ctx.expect(answer == f"ok: removed {BASIC}", f"`gms billing product remove`: {answer}")
    app.quit()

    app = ctx.launch([*OPTIONS, "--billing", CATALOG], fresh=False)
    products(ctx, app, [f"{PRODUCT} inapp 0.99 USD"], [saved, BASIC], "--billing wins over a saved product")
    app.quit()

    app = ctx.launch(OPTIONS, fresh=False)
    products(ctx, app, [saved], [BASIC], "the saved product without --billing, and the removed one gone")
    answer = app.command("gms billing product clear")
    ctx.expect(answer == "ok: cleared 1 products", f"`gms billing product clear`: {answer}")
    app.quit()

    app = ctx.launch(OPTIONS, fresh=False)
    products(ctx, app, ["products: none;"], [], "cleared for the next launch too")
    app.command("gms billing product add " + saved)
    app.quit()

    app = ctx.launch(OPTIONS)
    products(ctx, app, ["products: none;"], [], "--fresh has no added products")
    for line in (f"product add {PRODUCT} inapp 1.50 EUR Saved product", f"product add {BASIC} subs 1.99 USD",
                 f"price {PRODUCT} 9", f"price {BASIC} 8"):
        answer = app.command("gms billing " + line)
        ctx.expect(answer.startswith("ok: "), f"`gms billing {line}`: {answer}")
    answer = app.command("restart")
    ctx.expect(answer.startswith("ok"), f"`restart`: {answer}")
    products(ctx, app, [f"{PRODUCT} inapp 9 EUR", f"{BASIC} subs 8 USD"], [],
             "prices set after a product add are kept across the app's restart")


def openssl(*args):
    return subprocess.run(["openssl", *map(str, args)], check=True, capture_output=True).stdout


def key_pair(folder, name):
    """A new private key's file and its public key as Play Console shows one (base64 X.509)."""
    key = folder / (name + ".pem")
    openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", key)
    return key, base64.b64encode(openssl("pkey", "-in", key, "-pubout", "-outform", "DER")).decode()


def verified(ctx, app, result, what):
    line = press(app, "verifySignature", "billing.signature ")
    ctx.expect(line == f"billing.signature {PRODUCT}:{result}", f"{what}: {line}")


def signed_update(ctx, app, what):
    line = app.wait_line("billing.signature.updated ")
    ctx.expect(line == f"billing.signature.updated {PRODUCT}:valid", f"{what}: {line}")


def signatures(ctx):
    with tempfile.TemporaryDirectory() as folder:
        folder = Path(folder)
        key, public = key_pair(folder, "billing-check-private-key")
        _, other = key_pair(folder, "other")
        der = folder / "app.der"
        openssl("pkcs8", "-topk8", "-nocrypt", "-in", key, "-outform", "DER", "-out", der)
        pkcs1 = folder / "app-pkcs1.pem"
        # (LibreSSL writes PKCS#1 without the flag it does not know.)
        if subprocess.run(["openssl", "rsa", "-in", str(key), "-traditional", "-out", str(pkcs1)],
                          capture_output=True).returncode:
            openssl("rsa", "-in", key, "-out", pkcs1)
        options = [*OPTIONS, "--billing", CATALOG, "--billing-key", str(key)]

        app = ctx.launch(options)
        open_screen(ctx, app, public)
        app.mark()
        app.command("tap-text launchBillingFlow")
        signed_update(ctx, app, "the purchase screen's signature")
        app.wait_line("billing.updated ")
        verified(ctx, app, "valid", "a queried purchase's signature")
        answer = app.command("gms billing")
        ctx.expect("signed with --billing-key" in answer, f"`gms billing`: {answer}")
        open_screen(ctx, app, other)
        verified(ctx, app, "invalid", "checked against another key")
        app.quit()

        for form, path in (("PKCS#8 DER", der), ("PKCS#1 PEM", pkcs1)):
            app = ctx.launch([*OPTIONS, "--billing-key", str(path)], fresh=False)
            open_screen(ctx, app, public)
            verified(ctx, app, "valid", f"a {form} key")
            app.quit()

        app = ctx.launch(options)
        open_screen(ctx, app, public)
        buy(ctx, app, "pending", 0, PENDING)
        app.mark()
        app.command("gms billing complete " + token(app))
        signed_update(ctx, app, "the paid purchase's broadcast")
        app.quit()

        app = ctx.launch(OPTIONS, fresh=False)
        open_screen(ctx, app, public)
        verified(ctx, app, "unsigned", "without --billing-key")
        app.quit()

        not_recorded(ctx, folder, key, public)
        if ctx.cold:  # a test run boots its own JVM either way
            not_in_a_bundle(ctx, folder, key)


def not_recorded(ctx, folder, key, public):
    """A recording of a run that signed a purchase, checkpoint and all, names neither the key nor its file."""
    recording = folder / "signed.apkrec"
    app = ctx.launch([*OPTIONS, "--billing", CATALOG, "--billing-key", str(key), "--rec", "input,logcat"])
    open_screen(ctx, app, public)
    buy(ctx, app, "ok", 0, BOUGHT)
    answer = app.command("rec checkpoint now")
    ctx.expect(answer.startswith("checkpoint"), f"`rec checkpoint now`: {answer}")
    answer = app.command(f"rec save 60 {recording}")
    ctx.expect(not answer.startswith("error"), f"`rec save`: {answer}")
    app.quit()  # waits for the recording to be written
    if not ctx.expect(recording.is_file(), f"the recording is written: {recording}"):
        return
    with zipfile.ZipFile(recording) as entries:
        named = [name for name in entries.namelist() if key.name.encode() in entries.read(name)]
    ctx.expect(not named, f"the key's file is in no part of the recording: {named}")


def not_in_a_bundle(ctx, folder, key):
    """A failed test's bundle: repro.sh leaves --billing-key out and says so, and no file names the key."""
    test_apk = ctx.apk.parents[1] / "androidTest/debug/gms-fixture-debug-androidTest.apk"
    if not ctx.expect(test_apk.is_file(), f"the test APK is built: {test_apk}"):
        return
    bundles = folder / "bundles"
    done = subprocess.run([str(ROOT / "apksim"), "--play-services", "sim", "--no-network", "--billing-key", str(key),
                           "--bundles", str(bundles), "--instrument", str(test_apk), "-e", "class",
                           "dev.apksim.gmsfixture.FailOnRequestTest", "-e", "fail", "yes", str(ctx.apk)],
                          cwd=ROOT, stdin=subprocess.DEVNULL, capture_output=True, text=True, errors="replace",
                          timeout=300)
    repro = list(bundles.rglob("repro.sh"))
    if not ctx.expect(len(repro) == 1, f"one failure bundle: exit {done.returncode}: {repro}"):
        return
    text = repro[0].read_text()
    ctx.expect("# --billing-key was left out" in text, f"repro.sh says the option is left out: {text}")
    named = [str(each) for each in bundles.rglob("*") if each.is_file() and key.name.encode() in each.read_bytes()]
    ctx.expect(not named, f"the key's file is in no file of the bundle: {named}")


def refused(ctx, options, message, what, home=None):
    """A launch with these options ends with exit 2 and says why; home: as the launcher's APKSIM_REAL_HOME."""
    env = dict(os.environ)
    if home:
        env["APKSIM_REAL_HOME"] = str(home)
    env.pop("APKSIM_STANDBY", None)
    if ctx.cold:
        env["APKSIM_STANDBY"] = "0"
    done = subprocess.run([str(ROOT / "apksim"), "--headless", "--fresh", "--no-network", "--play-services", "sim",
                           *options, str(ctx.apk)], cwd=ROOT, env=env, stdin=subprocess.DEVNULL,
                          capture_output=True, text=True, errors="replace", timeout=120)
    output = done.stdout + done.stderr
    ctx.expect(done.returncode == 2 and message in output,
               f"{what} ends the launch: exit {done.returncode}: {output.strip().splitlines()[-1:]}")


def bad_option(ctx):
    """One bad product ends the launch, as a bad --health does: nothing of the file is sold. So does a bad key."""
    catalog = json.dumps([{"id": "good", "price": "0.99", "currency": "USD"},
                          {"id": "bad", "price": "1,99", "currency": "USD"}])
    refused(ctx, ["--billing", catalog], "price is a number like 0.99: 1,99", "a bad --billing")
    offer = {"id": "trial", "eligibility": "lapsed", "phases": [{"price": "0", "period": "P1W"}]}
    plans = json.dumps([{"id": "s", "type": "subs", "currency": "USD", "basePlans": [
        {"id": "m", "price": "1", "period": "P1M", "offers": [offer]}]}])
    refused(ctx, ["--billing", plans], "offer trial: eligibility is developer", "a bad offer")
    plans = json.dumps([{"id": "s", "type": "subs", "currency": "USD", "basePlans": [
        {"id": "m", "type": "prepaid", "price": "1", "period": "P1M", "offers": []}]}])
    refused(ctx, ["--billing", plans], "a prepaid plan has no offers", "a prepaid plan with offers")
    long = json.dumps([{"id": "s", "type": "subs", "price": "1", "currency": "USD", "period": "P" + "1D" * 4000}])
    refused(ctx, ["--billing", long], "period is an ISO 8601 period", "a period too long to match")
    with tempfile.NamedTemporaryFile(mode="w", suffix=".pem") as key:
        key.write("not a key\n")
        key.flush()
        refused(ctx, ["--billing-key", key.name], "not an unencrypted RSA private key", "a bad --billing-key")
    if platform.system() == "Darwin":  # the sandbox, and so the folders it keeps an instance out of
        with tempfile.TemporaryDirectory() as home:
            private = Path(home).resolve() / "Documents"
            private.mkdir()
            (private / "key.pem").write_text("not read\n")
            refused(ctx, ["--billing-key", str(private / "key.pem")], "does not let an instance read files under",
                    "a --billing-key in a private folder", home=private.parent)


def outcomes(ctx):
    app = ctx.launch(OPTIONS)  # no --billing: the products are added while it runs
    open_screen(ctx, app)
    ctx.expect(f'billing.products code=0 message="" found= unfetched={PRODUCT}:3' in app.lines(),
               f"an empty catalog: {app.lines()}")
    answer = app.command(f"gms billing product add {PRODUCT} inapp 0.99 USD Fake product")
    ctx.expect(answer == f"ok: added {PRODUCT}", f"`gms billing product add`: {answer}")
    line = press(app, "queryProductDetails", "billing.products ")
    expect_line(ctx, line, "billing.products code=0 ", f"found={PRODUCT} unfetched=", "the added product")

    buy(ctx, app, "cancel", 1, "null")
    buy(ctx, app, "error 6", 6, "null")
    owned(ctx, app, "[]", "neither bought anything")

    buy(ctx, app, "pending", 0, PENDING)
    owned(ctx, app, PENDING, "a pending purchase is listed")
    app.mark()
    answer = app.command("gms billing complete " + token(app))
    ctx.expect(answer.startswith("ok: completed"), f"`gms billing complete`: {answer}")
    expect_line(ctx, app.wait_line("billing.updated "), "billing.updated code=0 ", "purchases=" + BOUGHT,
                "the app is told of the payment")

    answer = app.command("gms billing refund " + token(app))
    ctx.expect(answer.startswith("ok: refunded"), f"`gms billing refund`: {answer}")
    owned(ctx, app, "[]", "a refunded purchase is gone")
    buy(ctx, app, "ok", 0, BOUGHT)  # `next` holds for one purchase
    answer = app.command("gms billing")
    ctx.expect(answer.endswith("next purchase: ok; purchases: 1"), f"`gms billing`: {answer}")

    # A product the store does not sell (the app still has its ProductDetails): the store's error screen, then ERROR, as
    # measured on a device.
    app.command("gms billing clear")
    app.command("gms billing product remove " + PRODUCT)
    line = press(app, "launchBillingFlow", "billing.flow ")
    expect_line(ctx, line, "billing.flow code=0 ", '""', "the flow of a product not sold starts")
    on_screen(ctx, app, "not available for purchase", "OK")
    updated = app.wait_line("billing.updated ")
    expect_line(ctx, updated, "billing.updated code=6 ", "purchases=null", "the listener gets ERROR")
    answer = app.command("gms")
    ctx.expect(answer.endswith("unknown codes: none"), f"no transaction went unanswered: {answer}")
