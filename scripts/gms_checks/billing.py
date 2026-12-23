"""Play Billing on the simulated Play Store: connect, products, a purchase and each of its outcomes, what a later launch
and --fresh own. With the switch off the library says billing is unavailable."""
import json

PRODUCT = "gms_fixture_fake_product"
CATALOG = json.dumps({"products": [{"id": PRODUCT, "type": "inapp", "price": "0.99", "currency": "USD",
                                    "title": "Fake product"}]})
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
    """The fixture's buttons for the two, where it has them; said otherwise, not passed over in silence."""
    if app.command("tap-text acknowledgePurchase").startswith("not found"):
        print("skip billing: the fixture has no acknowledgePurchase and consumeAsync buttons")
        return
    expect_line(ctx, app.wait_line("billing.acknowledge "), "billing.acknowledge code=0 ", '""', "acknowledged")
    answer = app.command("gms billing purchases")
    ctx.expect(answer.endswith(f" {PRODUCT} inapp acknowledged"), f"`gms billing purchases`: {answer}")
    line = press(app, "consumeAsync", "billing.consume ")
    expect_line(ctx, line, "billing.consume code=0 ", '""', "consumed")
    owned(ctx, app, "[]", "a consumed product is not owned")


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
