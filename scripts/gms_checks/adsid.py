"""The advertising ID on the fixture's adsid screen: the ID play-services-ads-identifier reads, kept for the data slot and
new with `gms adsid reset` or --fresh, zeros with ad tracking limited or without the AD_ID permission (the fixture's
noAdId build); androidx.ads.identifier finds no provider, as on the devices compared, until `gms adsid provider on`.
With the simulation off, neither client gets an ID and no dev.apksim.gms class
loads."""
import re

from gms_checks.integrity import command

ZEROS = "00000000-0000-0000-0000-000000000000"
UUID = r"[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"
NO_ANDROIDX = ("adsid.androidx failure java.util.concurrent.ExecutionException: "
               "androidx.ads.identifier.AdvertisingIdNotAvailableException: "
               "No compatible AndroidX Advertising ID Provider available.")


def read(ctx, app, how):
    """How the screen reads the ID (app.open, or the button again); returns the Play services client's line."""
    app.mark()
    answer = app.command(how)
    ctx.expect(not answer.startswith("not found"), how)
    line = app.wait_line("adsid.info ")
    androidx = app.wait_line("adsid.androidx ")
    ctx.expect(androidx is not None and androidx.startswith(NO_ANDROIDX), f"androidx finds no provider: {androidx}")
    return line or ""


def given(ctx, app, want_limit, how="tap-text Advertising ID"):
    """The ID the app gets, with its limit ad tracking flag as wanted."""
    line = read(ctx, app, how)
    match = re.fullmatch(rf"adsid\.info ok id=({UUID}|{ZEROS}) limit={want_limit}", line)
    ctx.expect(match is not None, f"an ID with limit={want_limit}: {line}")
    return match.group(1) if match else ""


def androidx(ctx, app, how, want_id, want_limit):
    """With `gms adsid provider on`, androidx.ads.identifier finds Play services' provider and reads the same ID."""
    app.mark()
    answer = app.command(how)
    ctx.expect(not answer.startswith("not found"), how)
    line = app.wait_line("adsid.androidx.available ")
    ctx.expect(line == "adsid.androidx.available true", f"a provider is found: {line}")
    line = app.wait_line("adsid.androidx ")
    ctx.expect(line == f"adsid.androidx ok id={want_id} limit={want_limit}", f"the provider's answer: {line}")


def launch(ctx, fresh=True, apk=None):
    app = ctx.launch(["--no-network"], fresh=fresh, apk=apk)
    app.command("wait 500")
    return app


def run(ctx):
    if ctx.mode == "off":
        off(ctx)
    else:
        sim(ctx)


def off(ctx):
    extra = ["--jvm", "-Xlog:class+load"] if ctx.cold else []  # (a JVM option launches cold)
    app = ctx.launch(["--no-network", *extra])
    line = read(ctx, app, "open gmsfixture://adsid")
    ctx.expect(line == "adsid.info failure java.io.IOException: AdvertisingIdClient cannot reconnect."
               " (cause com.google.android.gms.common.GooglePlayServicesNotAvailableException)", f"no Play services: {line}")
    command(ctx, app, "gms adsid", "error: Play services simulation is off")
    if ctx.cold:
        loaded = [line for line in app.output if re.search(r"\] dev\.apksim\.gms\.", line)]
        ctx.expect(not loaded, "no dev.apksim.gms class loaded " + "".join("\n       " + line for line in loaded[:5]))


def sim(ctx):
    app = launch(ctx)
    first = given(ctx, app, "false", how="open gmsfixture://adsid")
    ctx.expect(first != ZEROS, "an ID, not zeros")
    line = app.wait_line("adsid.debug ")
    ctx.expect(line == "adsid.debug ok fake=false", f"not faked for logging: {line}")
    answer = app.command("gms adsid")
    ctx.expect(answer == f"advertising ID {first}; limit ad tracking off; the app gets it", "`gms adsid`: " + answer)
    ctx.expect(given(ctx, app, "false") == first, "the same ID again")

    command(ctx, app, "gms adsid limit on")
    ctx.expect(given(ctx, app, "true") == ZEROS, "zeros with ad tracking limited")
    command(ctx, app, "gms adsid limit off")
    ctx.expect(given(ctx, app, "false") == first, "the ID again without the limit")

    answer = app.command("gms adsid reset")
    second = answer.removeprefix("ok: advertising ID ")
    ctx.expect(re.fullmatch(UUID, second) is not None and second != first, "`gms adsid reset` gives another: " + answer)
    ctx.expect(given(ctx, app, "false") == second, "the app gets the new ID")
    command(ctx, app, "gms adsid limit maybe", "error: usage")
    answer = app.command("gms")
    ctx.expect("adsid x" in answer and "unknown codes: none" in answer, "`gms` lists the service: " + answer)
    command(ctx, app, "gms adsid provider on")
    answer = app.command("gms adsid")
    ctx.expect(answer.endswith("; the app gets it; AndroidX provider on"), "`gms adsid` says so: " + answer)
    androidx(ctx, app, "tap-text Advertising ID", second, "false")
    command(ctx, app, "gms adsid limit on")
    androidx(ctx, app, "tap-text Advertising ID", ZEROS, "true")
    command(ctx, app, "gms adsid limit off")
    app.quit()

    app = launch(ctx, fresh=False)
    androidx(ctx, app, "open gmsfixture://adsid", second, "false")  # the provider is kept in the data slot
    command(ctx, app, "gms adsid provider off")
    app.quit()

    app = launch(ctx, fresh=False)
    ctx.expect(given(ctx, app, "false", how="open gmsfixture://adsid") == second, "kept in the data slot")
    app.quit()
    app = launch(ctx)
    third = given(ctx, app, "false", how="open gmsfixture://adsid")
    ctx.expect(third not in (first, second, ZEROS), f"--fresh gives another: {third}")
    app.quit()

    # The fixture targets Android 16: without the AD_ID permission it gets zeros, with the limit as the user set it.
    apk = ctx.apk.parent.parent / "noAdId" / "gms-fixture-noAdId.apk"
    if not ctx.expect(apk.is_file(), f"the noAdId APK is built (testapks/gms-fixture/build.sh): {apk}"):
        return
    app = launch(ctx, apk=apk)
    ctx.expect(given(ctx, app, "false", how="open gmsfixture://adsid") == ZEROS, "zeros without the AD_ID permission")
    answer = app.command("gms adsid")
    ctx.expect(answer.endswith("the app gets zeros (no com.google.android.gms.permission.AD_ID permission)"),
               "`gms adsid` says why: " + answer)
