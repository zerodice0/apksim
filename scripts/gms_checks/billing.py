"""Play Billing on the simulated Play Store: connect, products, a purchase and each of its outcomes, what a later launch
and --fresh own, a subscription and a pending change of it, the billing config and the features, the added products a
later launch sells, signatures made with --billing-key (keys from openssl) and that neither a recording nor a test
bundle's repro.sh names the key, the calls that are not simulated, and a --billing or --billing-key that does not load. With the switch off the library says billing is unavailable."""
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
CATALOG = json.dumps({"products": [{"id": PRODUCT, "type": "inapp", "price": "0.99", "currency": "USD",
                                    "title": "Fake product"}]})
SUBSCRIPTIONS = json.dumps([{"id": BASIC, "type": "subs", "price": "1.99", "currency": "USD"},
                            {"id": PRO, "type": "subs", "price": "4.50", "currency": "EUR", "period": "P1Y"}])
OPTIONS = ["--no-network", "--permissions", "grant"]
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
    subscriptions_and_unsupported(ctx)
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
    row = gms_panel.patterns()["purchase"].search(answer)  # serve's panel takes the token and the state from it
    ctx.expect(row is not None and row.group(3) == "unacknowledged", f"the panel reads the purchase: {answer}")
    acknowledge_and_consume(ctx, app)
    app.quit()

    app = ctx.launch(options)
    open_screen(ctx, app)
    ctx.expect('billing.purchases code=0 message="" purchases=[]' in app.lines(), f"--fresh owns nothing: {app.lines()}")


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


def subscriptions_and_unsupported(ctx):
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
    app.command("tap-text unsupportedCalls")
    # BILLING_UNAVAILABLE for alternative billing and 0 for in-app messages, as measured on devices.
    for prefix, start in (("billing.alternative ", "billing.alternative code=3 "),
                          ("billing.message ", "billing.message code=0")):
        line = app.wait_line(prefix)
        ctx.expect(line is not None and line.startswith(start), f"not simulated: {line}")
    answer = app.command("gms")
    ctx.expect(answer.endswith("unknown codes: none"), f"no transaction went unanswered: {answer}")


def billing_config(ctx, app, country):
    line = press(app, "getBillingConfig", "billing.config ")
    ctx.expect(line == f'billing.config code=0 message="" country={country}', f"the billing config: {line}")


def config_and_features(ctx):
    app = ctx.launch(OPTIONS)
    open_screen(ctx, app)
    line = press(app, "listFeatures", "billing.features ")
    # As on a device whose Play Store is as new: the library answers from the API version alone.
    ctx.expect(line == "billing.features subscriptions=0 subscriptionsUpdate=0 priceChangeConfirmation=0 aaa=0 bbb=0 "
                       "fff=0 ggg=0 jjj=0 kkk=0 nnn=0", f"the features: {line}")
    billing_config(ctx, app, "US")
    app.command("locale fr-FR")
    app.command("wait 500")
    open_screen(ctx, app)
    billing_config(ctx, app, "FR")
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
    answer = app.command("gms")
    ctx.expect(answer.endswith("unknown codes: none"), f"no transaction went unanswered: {answer}")
