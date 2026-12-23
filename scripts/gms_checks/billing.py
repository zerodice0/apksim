"""Play Billing on the simulated Play Store: connect, products, a purchase and each of its outcomes, what a later launch
and --fresh own, a subscription and a pending change of it, the calls that are not simulated, and a --billing that does
not load. With the switch off the library says billing is unavailable."""
import json
import os
from pathlib import Path
import subprocess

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


def open_screen(ctx, app):
    """The billing screen, once its connection, product query and purchase query have answered."""
    app.open("gmsfixture://billing")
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
    for prefix, start in (("billing.features ", "billing.features subscriptions=0 ggg=0 bbb=0 jjj=0 kkk=0"),
                          ("billing.config ", "billing.config code=-2 "),
                          ("billing.alternative ", "billing.alternative code=-2 "),
                          ("billing.message ", "billing.message code=0")):
        line = app.wait_line(prefix)
        ctx.expect(line is not None and line.startswith(start), f"not simulated: {line}")
    answer = app.command("gms")
    ctx.expect(answer.endswith("unknown codes: none"), f"no transaction went unanswered: {answer}")


def bad_option(ctx):
    """One bad product ends the launch, as a bad --health does: nothing of the file is sold."""
    catalog = json.dumps([{"id": "good", "price": "0.99", "currency": "USD"},
                          {"id": "bad", "price": "1,99", "currency": "USD"}])
    env = dict(os.environ)
    env.pop("APKSIM_STANDBY", None)
    if ctx.cold:
        env["APKSIM_STANDBY"] = "0"
    done = subprocess.run([str(ROOT / "apksim"), "--headless", "--fresh", "--no-network", "--play-services", "sim",
                           "--billing", catalog, str(ctx.apk)], cwd=ROOT, env=env, stdin=subprocess.DEVNULL,
                          capture_output=True, text=True, errors="replace", timeout=120)
    output = done.stdout + done.stderr
    ctx.expect(done.returncode == 2 and "price is a number like 0.99: 1,99" in output,
               f"a bad --billing ends the launch: exit {done.returncode}: {output.strip().splitlines()[-1:]}")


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
