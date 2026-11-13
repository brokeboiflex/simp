// Cases follow spec/openapi.yaml and docs/phone-gateway.md; the gateway under
// test is the reference host on PGlite, reached over real HTTP.
import { afterEach, expect, setDefaultTimeout, test } from "bun:test";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { PGlite } from "@electric-sql/pglite";
import { pgcrypto } from "@electric-sql/pglite/contrib/pgcrypto";
import { drizzle } from "drizzle-orm/pglite";
import { createStores, createStateStore } from "@brokeboiflex/simp/adapters/drizzle";
import { createGateway } from "@anytech/simp-server";
import * as QRCode from "qrcode";
import { commands, createClient, runCli, type Env } from "../src";

// Each test boots PGlite (WASM PostgreSQL), slow on a loaded machine; sms-flow.test.ts allows 20 s.
setDefaultTimeout(30_000);

const secret = "cli-test-secret";
const cleanup: Array<() => Promise<void>> = [];
afterEach(async () => {
  for (const fn of cleanup.splice(0)) await fn();
});

async function setup() {
  const pg = new PGlite({ extensions: { pgcrypto } });
  await pg.exec(
    await Bun.file(new URL("../../sdk/js/schema.sql", import.meta.url)).text(),
  );
  const db = drizzle(pg);
  const stores = createStores(db);
  const gateway = createGateway({
    stores,
    state: createStateStore(db),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  gateway.control.onQueued = async () => {}; // no phone and no FCM project in tests
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch: gateway.fetch,
    websocket: gateway.websocket,
  });
  cleanup.push(async () => {
    gateway.stop();
    await server.stop(true);
    await pg.close();
  });
  const requests: string[] = [];
  const cli = async (
    args: string[],
    options: { env?: Env; stdin?: string; tty?: boolean } = {},
  ) => {
    const out: string[] = [];
    const err: string[] = [];
    const code = await runCli(args, {
      env: { SIMP_URL: server.url.href, SERVER_SECRET: secret, ...options.env },
      io: {
        out: (t) => out.push(t),
        err: (t) => err.push(t),
        errIsTTY: options.tty ?? false,
        readStdin: async () => options.stdin ?? "",
      },
      fetch: (request) => {
        requests.push(`${request.method} ${new URL(request.url).pathname}`);
        return fetch(request);
      },
    });
    const stdout = out.join("\n");
    return {
      code,
      stdout,
      stderr: err.join("\n"),
      json: () => JSON.parse(stdout),
    };
  };
  // A phone registering itself with an enrollment token, as the Android app does.
  const enrollPhone = async (scopes: string[]) => {
    const token = (
      await cli(["enroll", ...scopes.flatMap((s) => ["--scopes", s])])
    ).json().token;
    const response = await fetch(new URL("devices", server.url), {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "x-enrollment-token": token,
      },
      body: JSON.stringify({ fcmToken: "fake" }),
    });
    return ((await response.json()) as any).data as {
      id: string;
      apiKey: string;
    };
  };
  return { cli, enrollPhone, requests, server, stores };
}

test("every command has a unique CLI path and MCP tool name", () => {
  expect(new Set(commands.map((c) => c.path.join(" "))).size).toBe(
    commands.length,
  );
  expect(new Set(commands.map((c) => c.tool)).size).toBe(commands.length);
});

test("enrollment, device listing and scope changes go through the admin API", async () => {
  const f = await setup();
  const enrolled = await f.cli([
    "enroll",
    "--scopes",
    "sms",
    "--scopes",
    "voice",
  ]);
  expect(enrolled.code).toBe(0);
  expect(enrolled.json().token).toBeString();
  expect(enrolled.json().expiresAt).toBeGreaterThan(Date.now());

  const phone = await f.enrollPhone(["sms", "voice"]);
  const listed = (await f.cli(["devices", "list"])).json();
  expect(listed.map((d: any) => d.id)).toContain(phone.id);
  expect(listed.every((d: any) => d.apiKeyHash === undefined)).toBe(true);

  expect(
    (await f.cli(["devices", "capabilities", phone.id])).json().grants,
  ).toEqual(["sms", "voice"]);
  // A JSON array replaces the repeated-option list, so all scopes can be revoked.
  expect(
    (await f.cli(["devices", "scopes", phone.id, "--scopes", "[]"])).json(),
  ).toEqual({ grants: [] });
  expect(
    (await f.cli(["devices", "update", phone.id, "--no-enabled"])).json()
      .enabled,
  ).toBe(false);
});

// spec/core/transport.md, Setup link: simp://setup with percent-encoded values.
function setupParams(setupLink: string): Record<string, string> {
  const link = new URL(setupLink);
  expect([link.protocol, link.host, link.pathname]).toEqual(["simp:", "setup", ""]);
  const raw = link.search.slice(1).split("&").map((pair) => pair.split("=").map(decodeURIComponent));
  expect(raw.every((pair) => pair.length === 2)).toBe(true);
  // A plain percent-decoder and a form decoder read the same values.
  expect(Object.fromEntries(raw)).toEqual(Object.fromEntries(link.searchParams));
  return Object.fromEntries(raw);
}

test("enroll's setup link carries the gateway URL and a token that registers the phone", async () => {
  const f = await setup();
  const enrolled = await f.cli(["enroll", "--scopes", "sms", "--scopes", "voice"]);
  expect(enrolled.code).toBe(0);
  const { token, setupLink } = enrolled.json();
  const link = setupParams(setupLink);
  expect(link).toEqual({ url: f.server.url.href, token });
  // The phone resolves `devices` against url and registers with the token, as the Android app does.
  const register = () => fetch(new URL("devices", link.url), { method: "POST",
    headers: { "Content-Type": "application/json", "x-enrollment-token": link.token! }, body: JSON.stringify({ fcmToken: "fake" }) });
  const registered = await register();
  expect(registered.status).toBe(201);
  const phone = ((await registered.json()) as any).data;
  expect((await f.cli(["devices", "capabilities", phone.id])).json().grants).toEqual(["sms", "voice"]);
  expect((await register()).status).not.toBe(201); // the token is one-use
});

test("--phone-url sets the setup link's url, keeping any path prefix", async () => {
  const f = await setup();
  const enroll = async (phoneUrl: string) =>
    setupParams((await f.cli(["enroll", "--scopes", "sms", "--phone-url", phoneUrl])).json().setupLink);
  expect((await enroll("https://gw.example/api/v1/sender/")).url).toBe("https://gw.example/api/v1/sender/");
  expect((await enroll("https://gw.example:8443/a&b=c%20d/")).url).toBe("https://gw.example:8443/a&b=c%20d/");
  // Routes resolve under the prefix even when it is given without a trailing slash.
  expect(new URL("devices", (await enroll("https://gw.example/api/v1/sender")).url).href)
    .toBe("https://gw.example/api/v1/sender/devices");
  // The reference gateway also serves the legacy /api/v1/sender/ prefix, so the phone can register there.
  const link = await enroll(`${f.server.url.href}api/v1/sender`);
  const registered = await fetch(new URL("devices", link.url), { method: "POST",
    headers: { "Content-Type": "application/json", "x-enrollment-token": link.token! }, body: JSON.stringify({ fcmToken: "fake" }) });
  expect(registered.status).toBe(201);
  const requests = f.requests.length;
  const bad = await f.cli(["enroll", "--scopes", "sms", "--phone-url", "simp://setup"]);
  expect([bad.code, bad.stderr]).toEqual([2, expect.stringContaining("--phone-url:")]);
  expect(f.requests.length).toBe(requests);
});

test("devices register's setup link carries a device id and key that authenticate as that device", async () => {
  const f = await setup();
  const registered = await f.cli(["devices", "register", "--fcm-token", "fake"]);
  expect(registered.code).toBe(0);
  const { id, apiKey, setupLink } = registered.json();
  const link = setupParams(setupLink);
  expect(link).toEqual({ url: f.server.url.href, device: id, key: apiKey });
  const commands = (deviceId: string) =>
    fetch(new URL(`devices/${deviceId}/commands`, link.url), { headers: { "x-api-key": link.key! } });
  expect((await commands(link.device!)).status).toBe(200);
  const other = await f.enrollPhone(["sms"]);
  expect((await commands(other.id)).status).toBeGreaterThanOrEqual(400);
  const viaPrefix = await f.cli(["devices", "register", "--fcm-token", "fake", "--phone-url", "https://gw.example/api/v1/sender/"]);
  expect(setupParams(viaPrefix.json().setupLink).url).toBe("https://gw.example/api/v1/sender/");
});

test("on a terminal the setup link is also drawn on stderr as a QR code; stdout stays JSON", async () => {
  const f = await setup();
  const qr = (link: string) => QRCode.toString(link, { type: "terminal", small: true });
  const piped = await f.cli(["enroll", "--scopes", "sms"]);
  expect([piped.code, piped.stderr]).toEqual([0, ""]);
  for (const args of [["enroll", "--scopes", "sms"], ["devices", "register", "--fcm-token", "fake"]]) {
    const shown = await f.cli(args, { tty: true });
    expect(shown.code).toBe(0);
    expect(shown.stdout).not.toContain("\x1b");
    expect(shown.stderr).toContain(await qr(shown.json().setupLink));
  }
  // Results without a setup link draw nothing.
  expect((await f.cli(["devices", "list"], { tty: true })).stderr).toBe("");
});

test("sms send, get and batch round-trip with the requested SIM", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms"]);
  const sent = await f.cli([
    "sms",
    "send",
    phone.id,
    "--recipients",
    "+48123456789",
    "--message",
    "cli test",
    "--sim-number",
    "2",
  ]);
  expect(sent.code).toBe(0);
  const { smsIds, smsBatchId } = sent.json();
  expect(smsIds).toHaveLength(1);
  const sms = (await f.cli(["sms", "get", phone.id, smsIds[0]])).json();
  expect(sms.message).toBe("cli test");
  expect(
    (await f.cli(["sms", "batch", phone.id, smsBatchId])).json().messages,
  ).toHaveLength(1);
  // The queued phone command carries the SIM slot.
  const pending: any = await (
    await fetch(new URL(`devices/${phone.id}/commands`, f.server.url), {
      headers: { "x-api-key": phone.apiKey },
    })
  ).json();
  expect(
    JSON.parse(Buffer.from(pending.data[0].payload, "base64url").toString())
      .params.simNumber,
  ).toBe(2);
});

test("DEFAULT_SIM_NUMBER applies when --sim-number is omitted", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms"]);
  await f.cli(
    ["sms", "send", phone.id, "--recipients", "+48123456789", "--message", "x"],
    { env: { DEFAULT_SIM_NUMBER: "3" } },
  );
  const pending: any = await (
    await fetch(new URL(`devices/${phone.id}/commands`, f.server.url), {
      headers: { "x-api-key": phone.apiKey },
    })
  ).json();
  expect(
    JSON.parse(Buffer.from(pending.data[0].payload, "base64url").toString())
      .params.simNumber,
  ).toBe(3);
  const bad = await f.cli(["stats"], { env: { DEFAULT_SIM_NUMBER: "two" } });
  expect(bad.code).toBe(2);
  expect(bad.stderr).toContain("DEFAULT_SIM_NUMBER must be a positive integer");
});

test("notification filters from the spec reach the store", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms"]);
  const create = (events: string[]) =>
    f.cli([
      "webhooks",
      "create",
      "--delivery-url",
      "https://example.invalid/hook",
      "--signing-secret",
      "0123456789abcdef",
      ...events.flatMap((e) => ["--events", e]),
    ]);
  const a = (await create(["message.received"])).json();
  const b = (await create(["message.received", "message.sent"])).json();
  await f.cli([
    "sms",
    "receive",
    phone.id,
    "--sender",
    "+48123456789",
    "--message",
    "reply",
    "--received-at",
    "2026-10-29T10:00:00Z",
  ]);
  const sent = (
    await f.cli([
      "sms",
      "send",
      phone.id,
      "--recipients",
      "+48123456789",
      "--message",
      "out",
    ])
  ).json();
  await f.cli([
    "sms",
    "status",
    phone.id,
    "--sms-id",
    sent.smsIds[0],
    "--status",
    "sent",
  ]);

  const all = (await f.cli(["webhooks", "notifications"])).json();
  expect(all.data).toHaveLength(3);
  const forA = (
    await f.cli([
      "webhooks",
      "notifications",
      "--webhook-subscription-id",
      a.id,
    ])
  ).json();
  expect(forA.data.map((n: any) => n.webhookSubscriptionId)).toEqual([a.id]);
  const sentOnly = (
    await f.cli(["webhooks", "notifications", "--event", "message.sent"])
  ).json();
  expect(
    sentOnly.data.map((n: any) => [n.webhookSubscriptionId, n.event]),
  ).toEqual([[b.id, "message.sent"]]);

  const received = (await f.cli(["sms", "received", phone.id])).json();
  expect(new Date(received.data[0].receivedAt).toISOString()).toBe(
    "2026-10-29T10:00:00.000Z",
  );
});

test("voice commands queue for the device and command results omit params", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "voice"]);
  const configured = await f.cli(
    [
      "voice",
      "configure",
      phone.id,
      "--input",
      "-",
      "--idempotency-key",
      "sip-1",
    ],
    {
      stdin: JSON.stringify({
        host: "pbx.example.com",
        username: "gw",
        password: "never-printed",
        inboundNumber: "1000",
      }),
    },
  );
  expect(configured.code).toBe(0);
  expect(configured.stdout).not.toContain("never-printed");
  const { commandId, status } = configured.json();
  expect(status).toBe("pending");
  const result = await f.cli(["commands", "get", phone.id, commandId]);
  expect(result.json()).toMatchObject({
    id: commandId,
    type: "voice.configure",
    status: "pending",
  });
  expect(result.stdout).not.toContain("never-printed");

  // Same key and same action returns the same command instead of a second one.
  const dial = [
    "voice",
    "dial",
    phone.id,
    "--number",
    "+48123456789",
    "--mode",
    "sip",
    "--idempotency-key",
    "call-1",
  ];
  expect((await f.cli(dial)).json().commandId).toBe(
    (await f.cli(dial)).json().commandId,
  );
});

test("gateway rejections exit 1 with the API's message", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "voice"]);
  const local = await f.cli([
    "voice",
    "dial",
    phone.id,
    "--number",
    "112",
    "--mode",
    "sip",
    "--idempotency-key",
    "k",
  ]);
  expect(local.code).toBe(1);
  expect(local.stderr).toBe(
    "simp: HTTP 400: Use an international phone number",
  );

  const noGrant = await f.enrollPhone(["sms"]);
  const denied = await f.cli([
    "voice",
    "preflight",
    noGrant.id,
    "--idempotency-key",
    "k",
  ]);
  expect(denied.stderr).toBe("simp: HTTP 403: Device has no voice grant");

  const anonymous = await f.cli(["devices", "list"], {
    env: { SERVER_SECRET: undefined },
  });
  expect(anonymous.code).toBe(1);
  expect(anonymous.stderr).toContain("HTTP 401");
  expect(anonymous.stderr).toContain("SERVER_SECRET is not set");
  // /health needs no credentials.
  expect(
    (await f.cli(["health"], { env: { SERVER_SECRET: undefined } })).json(),
  ).toEqual({ ok: true, protocol: 1 });
});

test("usage errors exit 2 before any request", async () => {
  const f = await setup();
  const id = crypto.randomUUID();
  const cases: Array<[string[], string]> = [
    [["sms", "send", id, "--message", "x"], "missing --recipients"],
    [
      ["sms", "send", "--message", "x", "--recipients", "+1"],
      "missing <deviceId>",
    ],
    [
      [
        "sms",
        "send",
        id,
        "--recipients",
        "+1",
        "--message",
        "x",
        "--colour",
        "red",
      ],
      "unknown option --colour",
    ],
    [["sms", "get", id, "not-a-uuid"], "<smsId>:"],
    [
      ["sms", "list", id, "--limit", "lots"],
      "--limit: Invalid input: expected number",
    ],
    [["devices", "get", id, "extra"], 'unexpected argument "extra"'],
    [
      [
        "sms",
        "send-bulk",
        id,
        "--message-template",
        "t",
        "--messages",
        "{nope",
      ],
      "--messages expects JSON",
    ],
    [["sms", "sned"], 'unknown command "sms sned"'],
    [["voice", "configure", id, "--input", "/nonexistent/sip.json"], "cannot read --input /nonexistent/sip.json"],
    [["--url"], "--url needs a value"],
    [["sms", "send", id, "--recipients", "+1", "--message", "a", "--message", "b"], "--message given more than once"],
    [["devices", "update", id, "--no-enabled", "--enabled"], "--enabled given more than once"],
    [["devices", "get", id, "--device-id", crypto.randomUUID()], "<deviceId> given both as an argument and as --device-id"],
    [["sms", "list", id, "--limit", "0x1"], "--limit: Invalid input: expected number"],
    [["--url", "notaurl", "stats"], 'gateway URL "notaurl" is not a valid URL'],
  ];
  for (const [args, message] of cases) {
    const result = await f.cli(args);
    expect(result.code).toBe(2);
    expect(result.stderr).toContain(message);
  }
  expect(f.requests).toEqual([]);
});

test("help lists every command and each command's options", async () => {
  const f = await setup();
  const main = await f.cli(["--help"]);
  expect(main.code).toBe(0);
  for (const c of commands) expect(main.stdout).toContain(c.path.join(" "));
  const send = await f.cli(["sms", "send", "--help"]);
  expect(send.stdout).toContain("Usage: simp sms send <deviceId> [options]");
  expect(send.stdout).toContain("--recipients <string>...");
  expect(send.stdout).toContain("MCP tool: send_sms");
  expect((await f.cli(["devices", "update", "-h"])).stdout).toContain(
    "--[no-]enabled",
  );
  expect(f.requests).toEqual([]);
});

test("the simp binary runs and reports an unreachable gateway", async () => {
  const bin = new URL("../bin/simp.ts", import.meta.url).pathname;
  const run = (args: string[]) =>
    Bun.spawnSync(["bun", bin, ...args], {
      env: {
        ...process.env,
        SIMP_URL: "http://127.0.0.1:9",
        SERVER_SECRET: "x",
      },
    });
  const help = run(["--help"]);
  expect(help.exitCode).toBe(0);
  expect(help.stdout.toString()).toContain("Usage: simp <command>");
  const down = run(["stats"]);
  expect(down.exitCode).toBe(1);
  expect(down.stderr.toString()).toContain(
    "simp: cannot reach http://127.0.0.1:9/",
  );
});

test("misspelled --input fields are rejected, not silently dropped", async () => {
  const f = await setup();
  const result = await f.cli(["sms", "send", crypto.randomUUID(), "--input", "-"], {
    stdin: JSON.stringify({ recipients: ["+48123456789"], message: "typo", sim_number: 2 }),
  });
  expect(result.code).toBe(2);
  expect(result.stderr).toContain('--input: Unrecognized key: "sim_number"');
  expect(f.requests).toEqual([]);
});

test("bad local configuration exits 2 before any request and never echoes the secret", async () => {
  const f = await setup();
  for (const secretValue of ["abc\ndef-SECRETVAL", "pässwörd✓-SECRETVAL"]) {
    const result = await f.cli(["stats"], { env: { SERVER_SECRET: secretValue } });
    expect(result.code).toBe(2);
    expect(result.stderr).toBe("simp: SERVER_SECRET contains characters that are not valid in an HTTP header");
  }
  for (const sim of ["0x2", "1e0", "0", "two"]) {
    const result = await f.cli(["health"], { env: { DEFAULT_SIM_NUMBER: sim } });
    expect(result.code).toBe(2);
    expect(result.stderr).toContain("DEFAULT_SIM_NUMBER must be a positive integer");
  }
  expect(f.requests).toEqual([]);
});

test("a 2xx response without the {data} envelope is an error, not success", async () => {
  for (const response of [() => new Response("<html>app</html>", { headers: { "Content-Type": "text/html" } }),
    () => Response.json({ ok: true }), () => new Response(null, { status: 204 })]) {
    const out: string[] = []; const err: string[] = [];
    const code = await runCli(["sms", "send", crypto.randomUUID(), "--recipients", "+48123456789", "--message", "hi"], {
      env: { SIMP_URL: "http://gw.invalid/wrong-prefix/", SERVER_SECRET: secret },
      io: { out: t => out.push(t), err: t => err.push(t) }, fetch: async () => response(),
    });
    expect(code).toBe(1);
    expect(out).toEqual([]);
    expect(err.join("")).toContain("is not a SIMP API response; check the gateway URL");
  }
});

test("redirects are not followed, so the secret never reaches another origin", async () => {
  const seen: string[] = [];
  const other = Bun.serve({ hostname: "127.0.0.1", port: 0, fetch: req => {
    seen.push(`${req.method} ${req.headers.get("x-server-secret")}`); return Response.json({ data: {} }); } });
  const proxy = Bun.serve({ hostname: "127.0.0.1", port: 0, fetch: req =>
    Response.redirect(new URL(new URL(req.url).pathname, other.url).href, 302) });
  cleanup.push(async () => { await other.stop(true); await proxy.stop(true); });
  const out: string[] = []; const err: string[] = [];
  const io = { out: (t: string) => out.push(t), err: (t: string) => err.push(t) };
  const env = { SIMP_URL: proxy.url.href, SERVER_SECRET: secret };
  expect(await runCli(["sms", "send", crypto.randomUUID(), "--recipients", "+48123456789", "--message", "hi"], { env, io })).toBe(1);
  expect(await runCli(["stats"], { env, io })).toBe(1);
  expect(err.join("\n")).toContain(`simp: HTTP 302: redirected to ${other.url.origin}/`);
  expect(seen).toEqual([]);
});

test("help works for groups and as a word; -- ends global options", async () => {
  const f = await setup();
  const group = await f.cli(["sms", "--help"]);
  expect(group.code).toBe(0);
  expect(group.stdout).toContain("sms send-bulk");
  const word = await f.cli(["help", "sms", "send"]);
  expect(word.code).toBe(0);
  expect(word.stdout).toContain("Usage: simp sms send <deviceId> [options]");
  expect((await f.cli(["--", "health"])).json()).toEqual({ ok: true, protocol: 1 });
});

test("the missing-secret hint also covers 403 device routes", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms"]);
  const result = await f.cli(["devices", "get", phone.id], { env: { SERVER_SECRET: undefined } });
  expect(result.code).toBe(1);
  expect(result.stderr).toMatch(/HTTP 40[13]: .*\(SERVER_SECRET is not set\)/);
});

// spec/schemas/webhook-subscription.json: signingSecret is write-only.
test("no webhook response ever carries the signing secret, but deliveries keep it", async () => {
  const f = await setup();
  const created = await f.cli(["webhooks", "create", "--delivery-url", "https://example.invalid/hook", "--events", "message.received"],
    { stdin: "" });
  expect(created.code).toBe(2); // the secret is required
  const hook = await f.cli(["webhooks", "create", "--delivery-url", "https://example.invalid/hook", "--events", "message.received",
    "--signing-secret", "TOPSECRET-0123456789"]);
  const { id } = hook.json();
  const outputs = [hook, await f.cli(["webhooks", "list"]), await f.cli(["webhooks", "get", id]),
    await f.cli(["webhooks", "update", id, "--signing-secret", "ROTATED-0123456789"])];
  for (const output of outputs) {
    expect(output.code).toBe(0);
    expect(output.stdout).not.toContain("signingSecret");
    expect(output.stdout).not.toContain("0123456789");
  }
  expect((await f.stores.webhooks.getSubscription(id))?.signingSecret).toBe("ROTATED-0123456789");
});

// spec/data-model.md, `id`: case-insensitive IDs; well-formed but unknown is 404.
test("upper- and lowercase IDs name the same device, command and webhook", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "voice"]);
  const upper = phone.id.toUpperCase();
  expect((await f.cli(["devices", "capabilities", upper])).json().grants).toEqual(["sms", "voice"]);
  expect((await f.cli(["devices", "get", upper])).json().id).toBe(phone.id);
  const queued = await f.cli(["voice", "preflight", upper, "--idempotency-key", "case-1"]);
  expect(queued.code).toBe(0);
  const { commandId } = queued.json();
  // The same key through the other case is the same command, not a second one.
  expect((await f.cli(["voice", "preflight", phone.id, "--idempotency-key", "case-1"])).json().commandId).toBe(commandId);
  expect((await f.cli(["commands", "get", upper, commandId.toUpperCase()])).json().id).toBe(commandId);
  const hook = (await f.cli(["webhooks", "create", "--delivery-url", "https://example.invalid/h", "--events", "message.sent",
    "--signing-secret", "0123456789abcdef"])).json();
  expect((await f.cli(["webhooks", "get", hook.id.toUpperCase()])).json().id).toBe(hook.id);
  expect((await f.cli(["webhooks", "notifications", "--webhook-subscription-id", hook.id.toUpperCase()])).code).toBe(0);
});

test("a well-formed ID that names nothing is 404, whatever its UUID version", async () => {
  const f = await setup();
  for (const id of ["01890a5d-ac96-774b-bcce-b302099a8057", "00000000-0000-0000-0000-000000000000"]) {
    const device = await f.cli(["devices", "get", id]);
    expect([device.code, device.stderr]).toEqual([1, "simp: HTTP 404: Device not found"]);
    const hook = await f.cli(["webhooks", "get", id]);
    expect([hook.code, hook.stderr]).toEqual([1, "simp: HTTP 404: Webhook not found"]);
  }
});

// spec/schemas/send-sms-input.json: simNumber 1-8, one number per recipient,
// and an invalid send stores nothing.
test("invalid sends are rejected before any message is stored", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms"]);
  expect((await f.cli(["sms", "send", phone.id, "--recipients", "+48123456789", "--message", "x", "--sim-number", "9"])).code).toBe(2);
  const api = (path: string, body: unknown) => fetch(new URL(path, f.server.url), { method: "POST",
    headers: { "Content-Type": "application/json", "x-server-secret": secret }, body: JSON.stringify(body) });
  const slot = await api(`devices/${phone.id}/send-sms`, { recipients: ["+48123456789"], message: "x", simNumber: 9 });
  expect([slot.status, ((await slot.json()) as any).error]).toEqual([400, "simNumber must be an integer from 1 to 8"]);
  const bulk = await api(`devices/${phone.id}/send-bulk-sms`, { messageTemplate: "t", messages: [
    { message: "fine", recipients: ["+48123456789"] }, { message: "bad slot", recipients: ["+48123456789"], simNumber: 0 }] });
  expect([bulk.status, ((await bulk.json()) as any).error]).toEqual([400, "messages[1]: simNumber must be an integer from 1 to 8"]);
  const joined = await f.cli(["sms", "send", phone.id, "--recipients", "+48100000001,+48100000002", "--message", "x"]);
  expect(joined.code).toBe(1);
  expect(joined.stderr).toContain("HTTP 400: Each recipient must be one phone number");
  expect((await f.cli(["sms", "list", phone.id])).json().meta.total).toBe(0);
});

// spec/modules/sms/README.md, MMS; GET /devices/{id}/media/{mediaId} in spec/openapi.yaml.
test("sms send --attach sends a file as MMS and sms media --out writes back the same bytes", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms"]);
  const dir = await mkdtemp(join(tmpdir(), "simp-cli-mms-"));
  cleanup.push(() => rm(dir, { recursive: true, force: true }));
  const photo = join(dir, "Holiday.JPG");
  const bytes = Buffer.from(Uint8Array.from({ length: 70_000 }, (_, i) => (i * 7 + (i >> 8)) & 0xff));
  await writeFile(photo, bytes);

  const sent = await f.cli(["sms", "send", phone.id, "--recipients", "+48123456789", "--subject", "Trip", "--attach", photo]);
  expect(sent.code).toBe(0);
  const sms = (await f.cli(["sms", "get", phone.id, sent.json().smsIds[0]])).json();
  expect(sms.subject).toBe("Trip");
  expect(sms.attachments).toEqual([{ id: expect.any(String), contentType: "image/jpeg", name: "Holiday.JPG", size: bytes.length }]);
  const mediaId = sms.attachments[0].id;

  const out = join(dir, "copy.jpg");
  const saved = await f.cli(["sms", "media", phone.id, mediaId, "--out", out]);
  expect(saved.code).toBe(0);
  expect(saved.json()).toEqual({ id: mediaId, deviceId: phone.id, contentType: "image/jpeg", name: "Holiday.JPG",
    size: bytes.length, createdAt: expect.any(String), path: out });
  expect((await readFile(out)).equals(bytes)).toBe(true);
  expect((await f.cli(["sms", "media", phone.id, mediaId])).json().data).toBe(bytes.toString("base64"));
  // An existing file is never overwritten.
  const again = await f.cli(["sms", "media", phone.id, mediaId, "--out", out]);
  expect(again.code).toBe(1);
  expect(again.stderr).toContain(`cannot write ${out}`);
  expect((await readFile(out)).equals(bytes)).toBe(true);

  // Inline attachments come first; an unknown extension fails before any request.
  const card = join(dir, "me.vcf");
  await writeFile(card, "BEGIN:VCARD\r\nEND:VCARD\r\n");
  const inline = { contentType: "text/plain", name: "a.txt", data: Buffer.from("hi").toString("base64") };
  const both = await f.cli(["sms", "send", phone.id, "--recipients", "+48123456789", "--message", "two",
    "--attachments", JSON.stringify([inline]), "--attach", card]);
  expect(both.code).toBe(0);
  expect((await f.cli(["sms", "get", phone.id, both.json().smsIds[0]])).json().attachments
    .map((a: any) => [a.contentType, a.name])).toEqual([["text/plain", "a.txt"], ["text/x-vcard", "me.vcf"]]);
  const requests = f.requests.length;
  const unknown = await f.cli(["sms", "send", phone.id, "--recipients", "+48123456789", "--attach", join(dir, "notes.xyz")]);
  expect([unknown.code, unknown.stderr]).toEqual([1, `simp: cannot attach ${join(dir, "notes.xyz")}: unknown file type; pass it in attachments with its contentType`]);
  expect(f.requests.length).toBe(requests);
  expect((await f.cli(["sms", "media", phone.id, crypto.randomUUID()])).stderr).toBe("simp: HTTP 404: Media not found");
});

// spec/schemas/receive-sms-input.json: an inbound MMS may have no text.
test("sms receive --attach records an inbound MMS without text", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms"]);
  const dir = await mkdtemp(join(tmpdir(), "simp-cli-mms-in-"));
  cleanup.push(() => rm(dir, { recursive: true, force: true }));
  const picture = join(dir, "reply.png");
  const bytes = Buffer.from([0x89, 0x50, 0x4e, 0x47, 1, 2, 3, 4]);
  await writeFile(picture, bytes);
  const received = await f.cli(["sms", "receive", phone.id, "--sender", "+48123456789", "--subject", "Re", "--attach", picture]);
  expect(received.code).toBe(0);
  const sms = received.json();
  expect([sms.type, sms.message, sms.subject]).toEqual(["RECEIVED", "", "Re"]);
  expect(sms.attachments).toEqual([{ id: expect.any(String), contentType: "image/png", name: "reply.png", size: bytes.length }]);
  expect((await f.cli(["sms", "media", phone.id, sms.attachments[0].id])).json().data).toBe(bytes.toString("base64"));
  const empty = await f.cli(["sms", "receive", phone.id, "--sender", "+48123456789"]);
  expect([empty.code, empty.stderr]).toEqual([1, "simp: HTTP 400: Message is required"]);
});

test("a send the gateway cannot queue is marked failed, not left pending", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms"]);
  const hook = (await f.cli(["webhooks", "create", "--delivery-url", "https://example.invalid/h", "--events", "message.failed",
    "--signing-secret", "0123456789abcdef"])).json();
  await f.cli(["devices", "scopes", phone.id, "--scopes", "[]"]); // no sms grant: every command is refused
  const sent = await f.cli(["sms", "send", phone.id, "--recipients", "+48123456789", "--recipients", "+48123456780", "--message", "x"]);
  expect([sent.code, sent.stderr]).toEqual([1, "simp: HTTP 400: Failed to send SMS"]);
  const messages = (await f.cli(["sms", "list", phone.id])).json().data;
  expect(messages.map((m: any) => [m.status, m.errorMessage])).toEqual([
    ["failed", "Device has no sms grant"], ["failed", "Device has no sms grant"]]);
  const failed = (await f.cli(["webhooks", "notifications", "--webhook-subscription-id", hook.id])).json().data;
  expect(failed.map((n: any) => n.event)).toEqual(["message.failed", "message.failed"]);
});

test("receivedAt keeps the Unix epoch and accepts an ISO string over HTTP", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms"]);
  await f.cli(["sms", "receive", phone.id, "--sender", "+48123456789", "--message", "epoch", "--received-at", "1970-01-01T00:00:00Z"]);
  await fetch(new URL(`devices/${phone.id}/receive-sms`, f.server.url), { method: "POST",
    headers: { "Content-Type": "application/json", "x-api-key": phone.apiKey },
    body: JSON.stringify({ sender: "+48123456789", message: "iso", receivedAt: "2026-10-29T10:00:00Z" }) });
  const received = (await f.cli(["sms", "received", phone.id])).json().data;
  const at = Object.fromEntries(received.map((m: any) => [m.message, new Date(m.receivedAt).toISOString()]));
  expect(at).toEqual({ epoch: "1970-01-01T00:00:00.000Z", iso: "2026-10-29T10:00:00.000Z" });
  const bad = await fetch(new URL(`devices/${phone.id}/receive-sms`, f.server.url), { method: "POST",
    headers: { "Content-Type": "application/json", "x-api-key": phone.apiKey },
    body: JSON.stringify({ sender: "+48123456789", message: "bad", receivedAt: "yesterday" }) });
  expect(bad.status).toBe(400);
});

test("repeated scopes are named as the error; null clears a device field", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms"]);
  const repeated = await f.cli(["devices", "scopes", phone.id, "--scopes", "sms", "--scopes", "sms"]);
  expect(repeated.stderr).toBe("simp: HTTP 400: scopes must not repeat a scope");
  expect((await f.cli(["devices", "update", phone.id, "--model", "Pixel", "--app-version-code", "7"])).json())
    .toMatchObject({ model: "Pixel", appVersionCode: 7 });
  expect((await f.cli(["devices", "update", phone.id, "--model", "null"])).json().model).toBeNull();
  expect((await f.cli(["devices", "update", "--help"])).stdout).toContain("--model <string>");
});

test("a gateway that never answers times out", async () => {
  const client = createClient({ url: "http://gw.invalid/", secret, timeoutMs: 50,
    fetch: (request) => new Promise((_, reject) => request.signal.addEventListener("abort", () => reject(request.signal.reason))) });
  await expect(client.request("GET", "stats")).rejects.toThrow("cannot reach http://gw.invalid/: no answer within 0.05 s");
});
