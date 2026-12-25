// Run serve.html's Play services panel (docs/serve.md "Play services panel") on a fake DOM and a fake socket: its
// command queue, what it reads from `gms` answers, refusals, a replay, focus and the form fields. No browser or server.
// The answers here have the shape of GMS_REPLY, which serve-check.py and gms-check.py match against real ones.
const assert = require("node:assert/strict");
const vm = require("node:vm");
const path = require("node:path");
const html = require("node:fs").readFileSync(path.join(__dirname,
  "../runtime/src/main/resources/dev/apksim/serve/serve.html"), "utf8");
const page = html.split("<script>")[1].split("</script>")[0];
const panel = page.slice(page.indexOf("// The panel's `gms` (and `push`) commands"), page.indexOf("function onText(t)"));

function tab() {
  const sent = [], ids = new Map();
  const document = { activeElement: null };
  class Element {
    constructor(tag, id = "") {
      Object.assign(this, { tag, id, value: "", textContent: "", hidden: false, disabled: false, required: false, open: false,
        validity: "", className: "", dataset: {}, attributes: {}, children: [], listeners: {} });
    }
    append(...c) { this.children.push(...c); }
    replaceChildren(...c) {
      if (this.querySelectorAll("button").includes(document.activeElement)) document.activeElement = null;
      this.children = c;
    }
    querySelectorAll() { return this.children.flatMap(c => [...(c.tag === "button" ? [c] : []), ...c.querySelectorAll()]); }
    querySelector() { return this.children[0]; }  // a group's summary
    after(b) { ids.set(b.id, b); }
    focus() { document.activeElement = this; }
    setAttribute(k, v) { this.attributes[k] = v; }
    setCustomValidity(v) { this.validity = v; }
    addEventListener(name, fn) { this.listeners[name] = fn; }
  }
  const $ = id => { if (!ids.has(id)) ids.set(id, new Element("input", id)); return ids.get(id); };
  const groups = ["account", "billing", "push", "integrity", "activity", "wear"].map(name => {
    const d = new Element("details"), summary = new Element("summary");
    d.dataset.gms = name; summary.textContent = name; d.children = [summary];
    return d;
  });
  Object.assign(document, { createElement: tag => new Element(tag), querySelectorAll: () => groups });
  const env = { $, document, ws: { readyState: 1 }, ended: false, send: cmd => sent.push(cmd) };
  const api = vm.runInNewContext(panel + "({ answer: gmsAnswer, session: gmsSession, replies: GMS_REPLY })", env);
  const settle = () => new Promise(done => setImmediate(done));
  return {
    $, document, sent, api,
    group: name => groups.find(d => d.dataset.gms === name),
    async open(name) { const d = this.group(name); d.open = true; d.listeners.toggle(); await settle(); },
    async reply(line, handled = true) { assert.equal(api.answer(line), handled, line); await settle(); },
    async submit(form) { $(form).onsubmit({ preventDefault() {} }); await settle(); },
    async click(element) { element.focus(); element.onclick(); await settle(); },
    async change(id, value) {
      $(id).value = value;
      $("gmsCard").listeners.input({ target: $(id) });
      $(id).listeners.input?.();
      $(id).onchange?.();
      await settle();
    },
    rows: id => $(id).children.map(li => [li.children[0].textContent, ...li.children.slice(1).map(b => b.textContent)]),
  };
}

const ACCOUNT = "gms: google account kim@example.com (Kim, next door), next error 7, last: GoogleSignIn -> ok; ID tokens are fake";
const billing = next => `gms: simulated Play Store (no money moves; purchase signatures are empty, so a server's check fails); products: coins inapp 0.99 USD, pro.m subs 4.50/40 EUR; country: US; enrolled in external-offer; next purchase: ${next}; purchases: 2`;
const PURCHASES = "gms: apksim.1.ab coins inapp pending; apksim.2.cd pro.m+extra subs acknowledged canceled period-end=2030-01-01T00:00:00Z price=4.5";
const integrity = (device, next) => `gms: simulated Play Integrity (test tokens; Google rejects them); verdict device=${device} app=PLAY_RECOGNIZED licensing=LICENSED sdk=current recent=LEVEL_1 access=KNOWN_INSTALLED protect=NO_ISSUES recall=000 location=LOW_RISK_DEVICE,LOW_RISK_NETWORK account=TYPICAL_BASIC; optin: none; next: ${next}; last request: none`;
const INTEGRITY = integrity("MEETS_DEVICE_INTEGRITY", "ok");
const wear = watch => `gms: wear: ${watch}; phone 11112222 "Pixel 8", capabilities [phone_app]; data items 1; listeners: message 1, data 1, capability 0, channel 0; open channels 0`;
const WEAR_NONE = wear("no watch connected");
const WEAR = wear('watch 0a1b2c3d "Pixel "Watch"", capabilities [watch_app, voice]');

(async () => {
  // One command at a time, each answered before the next; the answers into the lists and menus.
  let t = tab();
  t.api.session(true, false);
  assert.equal(t.$("gmsCard").hidden, false);
  assert.equal(t.$("gmsPushForm").hidden, true, "no push form where the server takes no push");
  assert.equal(t.$("gmsPushNote").hidden, false);
  await t.open("account");
  await t.open("billing");
  assert.deepEqual(t.sent, ["gms signin"], "one in flight");
  await t.reply("open: ok", false);  // another command's answer is the page's to log
  await t.reply(ACCOUNT);
  assert.equal(t.$("gmsAccountNow").textContent,
    "Account: kim@example.com (Kim, next door). Next sign-in: error 7. Last request: GoogleSignIn -> ok.");
  assert.deepEqual([t.$("gmsSigninNext").value, t.$("gmsSigninCode").value, t.$("gmsSigninCode").hidden, t.$("gmsSigninCode").disabled],
    ["error", "7", false, false]);
  assert.deepEqual(t.sent, ["gms signin", "gms billing"]);
  await t.reply(billing("ok"));
  assert.deepEqual(t.rows("gmsProducts"), [["coins inapp 0.99 USD", "Remove"], ["pro.m subs 4.50/40 EUR", "Remove"]]);
  assert.deepEqual([t.$("gmsBillingCode").hidden, t.$("gmsBillingCode").disabled, t.$("gmsBillingCode").required], [true, true, false]);
  await t.reply(PURCHASES);
  assert.deepEqual(t.rows("gmsPurchases"), [["coins inapp pending", "Complete", "Refund"],
    ["pro.m+extra subs acknowledged canceled period-end=2030-01-01T00:00:00Z price=4.5", "Refund"]]);

  // A row's button sends its token; the keyboard's place stays in the list, then on Refresh.
  t.sent.length = 0;
  await t.click(t.$("gmsPurchases").children[0].children[1]);
  assert.deepEqual(t.sent, ["gms billing complete apksim.1.ab"]);
  await t.reply("gms: ok: completed apksim.1.ab");
  assert.equal(t.$("gmsSaid").textContent, "ok: completed apksim.1.ab");
  await t.reply(billing("ok"));
  await t.reply("gms: apksim.1.ab coins inapp unacknowledged");
  assert.equal(t.document.activeElement, t.$("gmsPurchases").children[0].children[1], "focus on the button now there");
  await t.click(t.document.activeElement);
  assert.equal(t.sent.at(-1), "gms billing refund apksim.1.ab");
  await t.reply("gms: ok: refunded apksim.1.ab");
  await t.reply(billing("ok"));
  await t.reply("gms: no purchases");
  assert.equal(t.document.activeElement, t.$("gmsBillingRefresh"), "no button left: the group's Refresh");

  // A choice not sent yet stays through another form's command; Refresh and the form's own command drop it.
  await t.open("integrity");
  await t.reply(INTEGRITY);
  await t.change("gmsLicensing", "UNLICENSED");
  await t.change("gmsIntegrityCode", "-50");
  assert.notEqual(t.$("gmsIntegrityCode").validity, "", "a code the instance does not take");
  await t.change("gmsIntegrityCode", "-100");
  assert.equal(t.$("gmsIntegrityCode").validity, "");
  await t.submit("gmsIntegrityForm");
  await t.reply("gms: ok");
  await t.reply(INTEGRITY);
  assert.equal(t.$("gmsLicensing").value, "UNLICENSED", "kept");
  await t.click(t.$("gmsIntegrityRefresh"));
  await t.reply(INTEGRITY);
  assert.equal(t.$("gmsLicensing").value, "LICENSED", "Refresh reads all again");
  // Several labels and a preset dialog, as a `gms` command may have left them.
  await t.click(t.$("gmsIntegrityRefresh"));
  await t.reply(integrity("MEETS_BASIC_INTEGRITY,MEETS_DEVICE_INTEGRITY", "error -3, dialog failed"));
  assert.equal(t.$("gmsDevice").value, "MEETS_BASIC_INTEGRITY,MEETS_DEVICE_INTEGRITY");
  // The fake menu starts empty, so it has an entry for each verdict read, once.
  assert.deepEqual(t.$("gmsDevice").children.map(o => o.value),
    ["MEETS_DEVICE_INTEGRITY", "MEETS_BASIC_INTEGRITY,MEETS_DEVICE_INTEGRITY"]);
  assert.equal(t.$("gmsIntegrityNow").textContent, "Next request: error -3, dialog failed. Last: none.");
  await t.change("gmsBillingNext", "error");
  assert.deepEqual([t.$("gmsBillingCode").hidden, t.$("gmsBillingCode").disabled, t.$("gmsBillingCode").required], [false, false, true]);
  await t.change("gmsBillingCode", "0");
  assert.notEqual(t.$("gmsBillingCode").validity, "", "0 is ok, not an error");
  await t.change("gmsBillingNext", "pending");
  assert.equal(t.$("gmsBillingCode").disabled, true, "a hidden code cannot hold the form back");
  t.$("gmsProductId").value = "gems"; t.$("gmsProductType").value = "inapp"; t.$("gmsProductPrice").value = "2";
  t.$("gmsProductCurrency").value = "USD";
  await t.submit("gmsProductForm");
  await t.reply("gms: ok: added gems");
  await t.reply(billing("ok"));
  await t.reply("gms: no purchases");
  assert.equal(t.$("gmsBillingNext").value, "pending", "kept through Add product");
  await t.submit("gmsBillingForm");
  assert.equal(t.sent.at(-1), "gms billing next pending");
  await t.reply("gms: ok: the next purchase is pending");
  await t.reply(billing("pending"));
  await t.reply("gms: no purchases");

  // What `gms signin next ok`, `consent`, `phone` and a security key add to the answer is left out.
  t = tab();
  t.api.session(true, false);
  await t.open("account");
  await t.reply("gms: google account kim@example.com (Kim), next ok without asking, next consent allow, last: none; ID tokens are fake; security key disconnected");
  assert.equal(t.$("gmsAccountNow").textContent, "Account: kim@example.com (Kim). Next sign-in: ok. Last request: none.");
  assert.equal(t.$("gmsSigninNext").value, "ok");

  // "Go live from here": refused while it replays, without holding the queue; read again when it is over.
  t = tab();
  t.api.session(true, false);
  await t.open("activity");
  await t.reply("refused: gms (wait for replay to finish)");
  assert.match(t.$("gmsSaid").textContent, /Wait for the replay/);
  await t.open("integrity");
  assert.deepEqual(t.sent, ["gms activity", "gms integrity"], "the queue goes on");
  await t.reply("refused: gms (wait for replay to finish)");
  t.sent.length = 0;
  await t.reply("replay complete, live input enabled", false);
  assert.equal(t.$("gmsSaid").textContent, "");
  await t.reply(INTEGRITY);  // the groups in their order
  await t.reply("gms: activity RUNNING 80; 0 update requests, 0 transition requests");
  assert.deepEqual(t.sent, ["gms integrity", "gms activity"]);
  assert.equal(t.$("gmsActivity").value, "RUNNING");

  // An app's restart: the session answers what was owed, and the next command goes out.
  await t.click(t.$("gmsActivityRefresh"));
  await t.open("account");
  await t.reply("gms: error: the app restarted its process");
  assert.equal(t.sent.at(-1), "gms signin");

  // The virtual watch: its status, what it advertises, the data items and what the app sent it, with their buttons.
  t = tab();
  t.api.session(true, false);
  await t.open("wear");
  await t.reply(WEAR_NONE);
  assert.equal(t.$("gmsWearNow").textContent, "No watch connected.");
  await t.reply("gms: []");
  await t.reply("gms: []");
  assert.deepEqual(t.sent, ["gms wear", "gms wear data", "gms wear messages"]);
  assert.deepEqual([t.rows("gmsWatchCaps"), t.rows("gmsItems"), t.rows("gmsInbox")], [[], [], []]);
  assert.equal(t.$("gmsInboxClear").hidden, true);
  t.sent.length = 0;
  t.$("gmsWatchName").value = "  Pixel   Watch ";
  await t.submit("gmsWatchForm");
  assert.equal(t.sent.at(-1), "gms wear connect Pixel Watch");
  await t.reply("gms: ok: watch 0a1b2c3d connected");
  await t.reply(WEAR);
  assert.equal(t.$("gmsWearNow").textContent, "Connected: Pixel \"Watch\".");
  assert.deepEqual(t.rows("gmsWatchCaps"), [["Capability watch_app", "Remove"], ["Capability voice", "Remove"]]);
  await t.reply("gms: " + JSON.stringify([{ uri: "wear://11112222/phone/state", map: { count: 3 } },
    { uri: "wear://0a1b2c3d/raw", bytes: 2, hex: "0001" }, { uri: "wear://0a1b2c3d/a b", bytes: 0 }]));
  await t.reply("gms: " + JSON.stringify([{ kind: "message", path: "/from-phone", bytes: 2, text: "hi" }]));
  assert.deepEqual(t.rows("gmsItems"), [["App /phone/state: {\"count\":3}", "Delete"], ["Watch /raw: hex 0001", "Delete"],
    ["Watch /a b: empty"]]);
  assert.deepEqual(t.rows("gmsInbox"), [["message /from-phone: hi"]]);
  assert.equal(t.$("gmsInboxClear").hidden, false);
  t.sent.length = 0;
  await t.click(t.$("gmsItems").children[1].children[1]);
  assert.deepEqual(t.sent, ["gms wear delete /raw"]);
  await t.reply("gms: ok: deleted 1 item");
  for (const reply of [WEAR, "gms: []", "gms: []"]) await t.reply(reply);
  assert.equal(t.document.activeElement, t.$("gmsWearRefresh"), "no button left in the list: the group's Refresh");
  // Each form's command; the value's line breaks are spaces.
  const forms = [
    ["gmsCapForm", { gmsCap: "watch_app" }, "gms wear capability add watch_app"],
    ["gmsMessageForm", { gmsMessagePath: "/ping", gmsMessageText: "hello there" }, "gms wear message /ping hello there"],
    ["gmsMessageForm", { gmsMessagePath: "/ping", gmsMessageText: "" }, "gms wear message /ping"],
    ["gmsDataForm", { gmsDataPath: "/steps", gmsDataValue: "{\n  \"steps\": 1\n}" }, 'gms wear put /steps { "steps": 1 }'],
  ];
  for (const [form, values, command] of forms) {
    for (const [id, value] of Object.entries(values)) t.$(id).value = value;
    await t.submit(form);
    assert.equal(t.sent.at(-1), command);
    for (const reply of ["gms: ok", WEAR, "gms: []", "gms: []"]) await t.reply(reply);
  }
  await t.click(t.$("gmsWatchDisconnect"));
  assert.equal(t.sent.at(-1), "gms wear disconnect");
  for (const reply of ["gms: ok", WEAR_NONE, "gms: []", "gms: []"]) await t.reply(reply);
  await t.click(t.$("gmsInboxClear"));
  assert.equal(t.sent.at(-1), "gms wear messages clear");

  // Push, where the server takes it: a refused message leaves the form; an answer is said.
  t = tab();
  t.api.session(true, true);
  assert.equal(t.$("gmsPushForm").hidden, false);
  assert.equal(t.$("gmsPushNote").hidden, true);
  t.$("gmsPushTitle").value = "Hi"; t.$("gmsPushData").value = "a=1\nb=x=y";
  await t.submit("gmsPushForm");
  assert.equal(t.sent.at(-1), 'push {"data":{"a":"1","b":"x=y"},"notification":{"title":"Hi","body":""}}');
  await t.reply("refused: push {\"data\"...");
  assert.equal(t.$("gmsPushForm").hidden, false);
  await t.submit("gmsPushForm");
  await t.reply("push: ok: pushed through the app's receiver");
  assert.equal(t.$("gmsSaid").textContent, "ok: pushed through the app's receiver");
})().catch(e => { console.error(e); process.exitCode = 1; });
