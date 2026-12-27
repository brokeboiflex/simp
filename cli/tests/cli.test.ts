// Cases follow spec/openapi.yaml and docs/phone-gateway.md; the gateway under
// test is the reference host on PGlite, reached over real HTTP.
import { afterEach, expect, setDefaultTimeout, test } from "bun:test";
import { createHash } from "node:crypto";
import { lstat, mkdtemp, readFile, rm, symlink, writeFile } from "node:fs/promises";
import net from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { PGlite } from "@electric-sql/pglite";
import { pgcrypto } from "@electric-sql/pglite/contrib/pgcrypto";
import { drizzle } from "drizzle-orm/pglite";
import { createStores, createStateStore } from "@brokeboiflex/simp/adapters/drizzle";
import { MAX_MMS_BYTES } from "@brokeboiflex/simp";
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
    void server.stop(true);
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

test("notifications and signals scopes, commands, and completed results round-trip over HTTP", async () => {
  const f = await setup();
  const enrolled = await f.cli([
    "enroll",
    "--scopes", "sms",
    "--scopes", "notifications",
    "--scopes", "signals",
  ]);
  expect(enrolled.code).toBe(0);

  const phone = await f.enrollPhone(["sms", "notifications", "signals"]);
  expect((await f.cli(["devices", "capabilities", phone.id])).json().grants).toEqual([
    "sms",
    "notifications",
    "signals",
  ]);
  expect(
    (await f.cli([
      "devices", "scopes", phone.id,
      "--scopes", "sms",
      "--scopes", "voice",
      "--scopes", "notifications",
      "--scopes", "signals",
    ])).json(),
  ).toEqual({ grants: ["sms", "voice", "notifications", "signals"] });

  const pullPending = async () => {
    const res: any = await (
      await fetch(new URL(`devices/${phone.id}/commands`, f.server.url), {
        headers: { "x-api-key": phone.apiKey },
      })
    ).json();
    return res.data.map((d: any) =>
      JSON.parse(Buffer.from(d.payload, "base64url").toString()),
    );
  };
  const complete = async (commandId: string, result: unknown) => {
    const res = await fetch(new URL(`devices/${phone.id}/results`, f.server.url), {
      method: "POST",
      headers: { "Content-Type": "application/json", "x-api-key": phone.apiKey },
      body: JSON.stringify({ commandId, status: "succeeded", result }),
    });
    expect(res.status).toBe(200);
  };

  // notifications list, dismiss, configure (including --allow-packages '[]' and --no-include-ongoing / --include-ongoing)
  const nList = await f.cli([
    "notifications", "list", phone.id,
    "--package-name", "com.example.chat",
    "--include-ongoing",
    "--limit", "25",
    "--idempotency-key", "n-list-1",
  ]);
  expect(nList.code).toBe(0);
  expect(nList.stdout).not.toContain("com.example.chat");
  const nDismiss = await f.cli([
    "notifications", "dismiss", phone.id,
    "--key", "0|com.example.chat|42|null|10001",
    "--idempotency-key", "n-dismiss-1",
  ]);
  expect(nDismiss.code).toBe(0);
  const nConfig = await f.cli([
    "notifications", "configure", phone.id,
    "--allow-packages", "[]",
    "--deny-packages", "com.example.noisy",
    "--deny-packages", "com.example.ads",
    "--no-include-ongoing",
    "--max-text-length", "256",
    "--idempotency-key", "n-cfg-1",
  ]);
  expect(nConfig.code).toBe(0);
  const nConfigOn = await f.cli([
    "notifications", "configure", phone.id,
    "--include-ongoing",
    "--idempotency-key", "n-cfg-2",
  ]);
  expect(nConfigOn.code).toBe(0);

  // signals status, call-log, sms-log
  const sStatus = await f.cli([
    "signals", "status", phone.id,
    "--idempotency-key", "s-status-1",
  ]);
  expect(sStatus.code).toBe(0);
  const sCallLog = await f.cli([
    "signals", "call-log", phone.id,
    "--since", "1760000000000",
    "--until", "1760086400000",
    "--after-id", "12",
    "--type", "missed",
    "--number", "+48123456789",
    "--limit", "20",
    "--order", "asc",
    "--idempotency-key", "s-call-1",
  ]);
  expect(sCallLog.code).toBe(0);
  const sSmsLog = await f.cli([
    "signals", "sms-log", phone.id,
    "--since", "1760000000000",
    "--after-id", "99",
    "--box", "inbox",
    "--address", "+48123456789",
    "--limit", "15",
    "--order", "desc",
    "--max-body-length", "0",
    "--idempotency-key", "s-sms-1",
  ]);
  expect(sSmsLog.code).toBe(0);

  const pending = await pullPending();
  const byKey = Object.fromEntries(pending.map((c: any) => [c.idempotencyKey, c]));
  expect(byKey["n-list-1"]).toMatchObject({
    type: "notifications.list",
    scope: "notifications",
    params: { packageName: "com.example.chat", includeOngoing: true, limit: 25 },
  });
  expect(byKey["n-dismiss-1"]).toMatchObject({
    type: "notifications.dismiss",
    scope: "notifications",
    params: { key: "0|com.example.chat|42|null|10001" },
  });
  expect(byKey["n-cfg-1"]).toMatchObject({
    type: "notifications.configure",
    scope: "notifications",
    params: {
      allowPackages: [],
      denyPackages: ["com.example.noisy", "com.example.ads"],
      includeOngoing: false,
      maxTextLength: 256,
    },
  });
  expect(byKey["n-cfg-2"]).toMatchObject({
    type: "notifications.configure",
    scope: "notifications",
    params: { includeOngoing: true },
  });
  expect(byKey["s-status-1"]).toMatchObject({
    type: "signals.status",
    scope: "signals",
    params: {},
  });
  expect(byKey["s-call-1"]).toMatchObject({
    type: "signals.call_log",
    scope: "signals",
    params: {
      since: 1760000000000,
      until: 1760086400000,
      afterId: 12,
      type: "missed",
      number: "+48123456789",
      limit: 20,
      order: "asc",
    },
  });
  expect(byKey["s-sms-1"]).toMatchObject({
    type: "signals.sms_log",
    scope: "signals",
    params: {
      since: 1760000000000,
      afterId: 99,
      box: "inbox",
      address: "+48123456789",
      limit: 15,
      order: "desc",
      maxBodyLength: 0,
    },
  });

  // Phone reports results and `commands get` reads them back without echoing params.
  const listResult = {
    notifications: [{ key: "0|com.example.chat|42|null|10001", packageName: "com.example.chat", id: 42, postTime: 1760000000000, ongoing: false, clearable: true }],
    truncated: false,
  };
  await complete(nList.json().commandId, listResult);
  const gotList = await f.cli(["commands", "get", phone.id, nList.json().commandId]);
  expect(gotList.code).toBe(0);
  expect(gotList.json()).toMatchObject({
    id: nList.json().commandId,
    type: "notifications.list",
    status: "succeeded",
    result: listResult,
  });
  expect(gotList.json().params).toBeUndefined();

  const smsLogResult = {
    entries: [{ id: 100, threadId: 5, address: "+48123456789", body: "", box: "inbox", date: 1760000001000, read: true, seen: true, bodyTruncated: true }],
    hasMore: false,
    truncated: false,
    latestDate: 1760000001000,
    latestId: 100,
  };
  await complete(sSmsLog.json().commandId, smsLogResult);
  const gotSmsLog = await f.cli(["commands", "get", phone.id, sSmsLog.json().commandId]);
  expect(gotSmsLog.code).toBe(0);
  expect(gotSmsLog.json()).toMatchObject({
    id: sSmsLog.json().commandId,
    type: "signals.sms_log",
    status: "succeeded",
    result: smsLogResult,
  });
  expect(gotSmsLog.json().params).toBeUndefined();
});

test("devices events --type filters mixed event streams and preserves sequence", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "voice", "notifications", "signals"]);
  const publish = async (type: string, data: Record<string, unknown>) => {
    const res = await fetch(new URL(`devices/${phone.id}/events`, f.server.url), {
      method: "POST",
      headers: { "Content-Type": "application/json", "x-api-key": phone.apiKey },
      body: JSON.stringify({ id: crypto.randomUUID(), type, data }),
    });
    expect(res.status).toBe(200);
    return ((await res.json()) as any).data as { id: string; sequence: number; type: string };
  };

  const e1 = await publish("voice.call", { callId: "c1", state: "ringing", mode: "raw" });
  const e2 = await publish("notifications.posted", {
    key: "0|com.example.chat|1|null|10001",
    packageName: "com.example.chat",
    id: 1,
    postTime: 1760000000000,
    ongoing: false,
    clearable: true,
    title: "Hello",
  });
  const e3 = await publish("signals.status", {
    collectedAt: 1760000001000,
    reason: "initial",
    battery: { level: 80, charging: true },
    network: { connected: true, transport: "wifi" },
    sims: [],
  });
  const e4 = await publish("notifications.posted", {
    key: "0|com.example.mail|2|null|10002",
    packageName: "com.example.mail",
    id: 2,
    postTime: 1760000002000,
    ongoing: false,
    clearable: true,
    title: "Inbox",
  });

  const all = (await f.cli(["devices", "events", phone.id])).json();
  expect(all.map((e: any) => [e.sequence, e.type])).toEqual([
    [e1.sequence, "voice.call"],
    [e2.sequence, "notifications.posted"],
    [e3.sequence, "signals.status"],
    [e4.sequence, "notifications.posted"],
  ]);

  const posted = (
    await f.cli(["devices", "events", phone.id, "--type", "notifications.posted"])
  ).json();
  expect(posted.map((e: any) => [e.sequence, e.id, e.type])).toEqual([
    [e2.sequence, e2.id, "notifications.posted"],
    [e4.sequence, e4.id, "notifications.posted"],
  ]);

  const afterFirst = (
    await f.cli([
      "devices", "events", phone.id,
      "--after", String(e2.sequence),
      "--type", "notifications.posted",
    ])
  ).json();
  expect(afterFirst.map((e: any) => [e.sequence, e.id])).toEqual([[e4.sequence, e4.id]]);

  const signalsOnly = (
    await f.cli(["devices", "events", phone.id, "--type", "signals.status"])
  ).json();
  expect(signalsOnly.map((e: any) => [e.sequence, e.type])).toEqual([
    [e3.sequence, "signals.status"],
  ]);
});

test("notifications and signals enforce grants, gateway rules, and strict CLI validation", async () => {
  const f = await setup();
  const smsOnly = await f.enrollPhone(["sms"]);

  // Missing grants exit 1 with HTTP 403.
  const noNotif = await f.cli([
    "notifications", "list", smsOnly.id,
    "--idempotency-key", "denied-n",
  ]);
  expect([noNotif.code, noNotif.stderr]).toEqual([
    1,
    "simp: HTTP 403: Device has no notifications grant",
  ]);
  const noSig = await f.cli([
    "signals", "status", smsOnly.id,
    "--idempotency-key", "denied-s",
  ]);
  expect([noSig.code, noSig.stderr]).toEqual([
    1,
    "simp: HTTP 403: Device has no signals grant",
  ]);

  // Gateway business rules exit 1 with HTTP 400.
  const granted = await f.enrollPhone(["notifications", "signals"]);
  const emptyCfg = await f.cli([
    "notifications", "configure", granted.id,
    "--idempotency-key", "empty-cfg",
  ]);
  expect([emptyCfg.code, emptyCfg.stderr]).toEqual([
    1,
    "simp: HTTP 400: notifications.configure requires at least one setting",
  ]);
  const dupAllow = await f.cli([
    "notifications", "configure", granted.id,
    "--allow-packages", "com.example.chat",
    "--allow-packages", "com.example.chat",
    "--idempotency-key", "dup-allow",
  ]);
  expect([dupAllow.code, dupAllow.stderr]).toEqual([
    1,
    "simp: HTTP 400: Duplicate package name in allowPackages",
  ]);
  const dupDeny = await f.cli([
    "notifications", "configure", granted.id,
    "--deny-packages", "com.example.ads",
    "--deny-packages", "com.example.ads",
    "--idempotency-key", "dup-deny",
  ]);
  expect([dupDeny.code, dupDeny.stderr]).toEqual([
    1,
    "simp: HTTP 400: Duplicate package name in denyPackages",
  ]);
  const badWindow = await f.cli([
    "signals", "call-log", granted.id,
    "--since", "2000",
    "--until", "1000",
    "--idempotency-key", "bad-win",
  ]);
  expect([badWindow.code, badWindow.stderr]).toEqual([
    1,
    "simp: HTTP 400: since must be <= until",
  ]);
  const pendingRes: any = await (
    await fetch(new URL(`devices/${granted.id}/commands`, f.server.url), {
      headers: { "x-api-key": granted.apiKey },
    })
  ).json();
  expect(pendingRes.data).toEqual([]);

  // Usage and strict --input errors exit 2 before sending any HTTP request.
  const before = f.requests.length;
  const usageCases: Array<[string[], string, string?]> = [
    [["notifications", "list", granted.id, "--limit", "101", "--idempotency-key", "k"], "--limit:"],
    [["notifications", "dismiss", granted.id, "--idempotency-key", "k"], "missing --key"],
    [["notifications", "configure", granted.id, "--max-text-length", "32", "--idempotency-key", "k"], "--max-text-length:"],
    [["notifications", "configure", granted.id, "--no-include-ongoing", "--include-ongoing", "--idempotency-key", "k"], "--include-ongoing given more than once"],
    [["signals", "call-log", granted.id, "--type", "invalid", "--idempotency-key", "k"], "--type:"],
    [["signals", "call-log", granted.id, "--since", "-1", "--idempotency-key", "k"], "--since:"],
    [["signals", "sms-log", granted.id, "--box", "spam", "--idempotency-key", "k"], "--box:"],
    [["signals", "sms-log", granted.id, "--max-body-length", "2001", "--idempotency-key", "k"], "--max-body-length:"],
    [["devices", "events", granted.id, "--type", "unknown.event"], "--type:"],
    [
      ["notifications", "list", granted.id, "--input", "-"],
      '--input: Unrecognized key: "package_name"',
      JSON.stringify({ package_name: "com.example", idempotencyKey: "k" }),
    ],
    [
      ["signals", "sms-log", granted.id, "--input", "-"],
      '--input: Unrecognized key: "max_body_length"',
      JSON.stringify({ max_body_length: 100, idempotencyKey: "k" }),
    ],
  ];
  for (const [args, message, stdin] of usageCases) {
    const res = await f.cli(args, stdin === undefined ? {} : { stdin });
    expect(res.code).toBe(2);
    expect(res.stderr).toContain(message);
  }
  expect(f.requests.length).toBe(before);
});

test("notifications action (button + inline reply) and device-event webhooks round-trip through the CLI", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "notifications", "signals"]);

  // Button action (no --reply-text) and inline reply (with multi-line --reply-text).
  const btn = await f.cli([
    "notifications", "action", phone.id,
    "--key", "0|com.example.chat|42|null|10001",
    "--action-index", "0",
    "--idempotency-key", "n-act-btn",
  ]);
  expect(btn.code).toBe(0);
  expect(btn.json()).toMatchObject({ commandId: expect.any(String), status: "pending" });

  const reply = await f.cli([
    "notifications", "action", phone.id,
    "--key", "0|com.example.chat|42|null|10001",
    "--action-index", "1",
    "--reply-text", "On my way\nSee you soon",
    "--idempotency-key", "n-act-reply",
  ]);
  expect(reply.code).toBe(0);
  expect(reply.json()).toMatchObject({ commandId: expect.any(String), status: "pending" });

  // Verify exact queued command envelopes on the phone side.
  const pendingRes: any = await (
    await fetch(new URL(`devices/${phone.id}/commands`, f.server.url), {
      headers: { "x-api-key": phone.apiKey },
    })
  ).json();
  const envelopes = pendingRes.data.map((d: any) =>
    JSON.parse(Buffer.from(d.payload, "base64url").toString()),
  );
  const byKey = Object.fromEntries(envelopes.map((c: any) => [c.idempotencyKey, c]));
  expect(byKey["n-act-btn"]).toMatchObject({
    type: "notifications.action",
    scope: "notifications",
    params: { key: "0|com.example.chat|42|null|10001", actionIndex: 0 },
  });
  expect(byKey["n-act-btn"].params.replyText).toBeUndefined();
  expect(byKey["n-act-reply"]).toMatchObject({
    type: "notifications.action",
    scope: "notifications",
    params: {
      key: "0|com.example.chat|42|null|10001",
      actionIndex: 1,
      replyText: "On my way\nSee you soon",
    },
  });

  // Phone completes action and `commands get` reads result without exposing params.
  const complete = await fetch(new URL(`devices/${phone.id}/results`, f.server.url), {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-api-key": phone.apiKey },
    body: JSON.stringify({
      commandId: reply.json().commandId,
      status: "succeeded",
      result: { invoked: true, key: "0|com.example.chat|42|null|10001", actionIndex: 1, replied: true },
    }),
  });
  expect(complete.status).toBe(200);
  const got = await f.cli(["commands", "get", phone.id, reply.json().commandId]);
  expect(got.code).toBe(0);
  expect(got.json()).toMatchObject({
    id: reply.json().commandId,
    type: "notifications.action",
    status: "succeeded",
    result: { invoked: true, key: "0|com.example.chat|42|null|10001", actionIndex: 1, replied: true },
  });
  expect(got.json().params).toBeUndefined();

  // Blank replyText is rejected by the gateway (HTTP 400); missing grant is HTTP 403.
  const blankReply = await f.cli([
    "notifications", "action", phone.id,
    "--key", "0|com.example.chat|42|null|10001",
    "--action-index", "1",
    "--reply-text", "   ",
    "--idempotency-key", "n-act-blank",
  ]);
  expect([blankReply.code, blankReply.stderr]).toEqual([1, "simp: HTTP 400: Invalid replyText"]);

  const smsOnly = await f.enrollPhone(["sms"]);
  const noGrant = await f.cli([
    "notifications", "action", smsOnly.id,
    "--key", "0|com.example.chat|42|null|10001",
    "--action-index", "0",
    "--idempotency-key", "n-act-denied",
  ]);
  expect([noGrant.code, noGrant.stderr]).toEqual([1, "simp: HTTP 403: Device has no notifications grant"]);

  // Device-event webhooks: create subscription for device control events and inspect enqueued notifications.
  const hook = await f.cli([
    "webhooks", "create",
    "--delivery-url", "https://example.invalid/device-hook",
    "--signing-secret", "0123456789abcdef",
    "--events", "notifications.posted",
    "--events", "signals.status",
  ]);
  expect(hook.code).toBe(0);
  expect(hook.json().events).toEqual(["notifications.posted", "signals.status"]);

  const eventId = crypto.randomUUID();
  const postEvent = await fetch(new URL(`devices/${phone.id}/events`, f.server.url), {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-api-key": phone.apiKey },
    body: JSON.stringify({
      id: eventId,
      type: "notifications.posted",
      data: { key: "0|com.example.chat|42|null|10001", packageName: "com.example.chat", postTime: 1760000000000, title: "Ping" },
    }),
  });
  expect(postEvent.status).toBe(200);
  const postedEvent = ((await postEvent.json()) as any).data;

  const notifs = await f.cli(["webhooks", "notifications", "--event", "notifications.posted"]);
  expect(notifs.code).toBe(0);
  expect(notifs.json().data).toHaveLength(1);
  expect(notifs.json().data[0]).toMatchObject({
    webhookSubscriptionId: hook.json().id,
    event: "notifications.posted",
    smsId: null,
    payload: {
      event: "notifications.posted",
      deviceId: phone.id,
      eventId,
      sequence: postedEvent.sequence,
      createdAt: postedEvent.createdAt,
    },
  });

  // Usage validation errors exit 2 before sending any HTTP request.
  const before = f.requests.length;
  for (const [args, message] of [
    [["notifications", "action", phone.id, "--key", "k", "--action-index", "20", "--idempotency-key", "k"], "--action-index:"],
    [["notifications", "action", phone.id, "--key", "k", "--action-index", "-1", "--idempotency-key", "k"], "--action-index:"],
    [["notifications", "action", phone.id, "--key", "k", "--idempotency-key", "k"], "missing --action-index"],
    [["webhooks", "create", "--delivery-url", "https://example.invalid/h", "--signing-secret", "0123456789abcdef", "--events", "bogus.event"], "--events"],
  ] as Array<[string[], string]>) {
    const res = await f.cli(args);
    expect(res.code).toBe(2);
    expect(res.stderr).toContain(message);
  }
  expect(f.requests.length).toBe(before);
});

test("ui scope, all 9 ui commands, screenshot --out/--wait-ms, and strict validation round-trip over HTTP", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "ui"]);
  expect((await f.cli(["devices", "capabilities", phone.id])).json().grants).toEqual(["sms", "ui"]);
  expect(
    (await f.cli([
      "devices", "scopes", phone.id,
      "--scopes", "sms",
      "--scopes", "voice",
      "--scopes", "notifications",
      "--scopes", "signals",
      "--scopes", "ui",
    ])).json(),
  ).toEqual({ grants: ["sms", "voice", "notifications", "signals", "ui"] });

  const pullPending = async () => {
    const res: any = await (
      await fetch(new URL(`devices/${phone.id}/commands`, f.server.url), {
        headers: { "x-api-key": phone.apiKey },
      })
    ).json();
    return res.data.map((d: any) =>
      JSON.parse(Buffer.from(d.payload, "base64url").toString()),
    );
  };
  const complete = async (commandId: string, body: Record<string, unknown>) => {
    const res = await fetch(new URL(`devices/${phone.id}/results`, f.server.url), {
      method: "POST",
      headers: { "Content-Type": "application/json", "x-api-key": phone.apiKey },
      body: JSON.stringify({ commandId, ...body }),
    });
    expect(res.status).toBe(200);
  };

  // Queue all 9 ui commands (including immediate ui screenshot without out/waitMs).
  expect((await f.cli([
    "ui", "tree", phone.id,
    "--format", "compact",
    "--single-window",
    "--max-depth", "20",
    "--max-nodes", "150",
    "--package-name", "com.example.app",
    "--idempotency-key", "ui-tree-1",
  ])).code).toBe(0);
  expect((await f.cli([
    "ui", "find", phone.id,
    "--text-contains", "Save",
    "--clickable",
    "--limit", "10",
    "--idempotency-key", "ui-find-1",
  ])).code).toBe(0);
  expect((await f.cli([
    "ui", "tap", phone.id,
    "--snapshot-id", "snap-1",
    "--node-id", "4",
    "--long-press",
    "--duration-ms", "650",
    "--no-fallback-to-gesture",
    "--idempotency-key", "ui-tap-1",
  ])).code).toBe(0);
  expect((await f.cli([
    "ui", "type", phone.id,
    "--hint", "Message",
    "--text", "Hello 🌍\nWorld",
    "--mode", "append",
    "--submit",
    "--idempotency-key", "ui-type-1",
  ])).code).toBe(0);
  expect((await f.cli([
    "ui", "scroll", phone.id,
    "--direction", "down",
    "--find-text-contains", "About",
    "--steps", "5",
    "--duration-ms", "300",
    "--settle-ms", "200",
    "--timeout-ms", "8000",
    "--idempotency-key", "ui-scroll-1",
  ])).code).toBe(0);
  expect((await f.cli([
    "ui", "gesture", phone.id,
    "--strokes", JSON.stringify([
      { points: [{ x: 300, y: 800 }, { x: 150, y: 800 }], startTimeMs: 0, durationMs: 300 },
      { points: [{ x: 700, y: 800 }, { x: 850, y: 800 }], startTimeMs: 0, durationMs: 300 },
    ]),
    "--idempotency-key", "ui-gesture-1",
  ])).code).toBe(0);
  expect((await f.cli([
    "ui", "global", phone.id,
    "--action", "home",
    "--idempotency-key", "ui-global-1",
  ])).code).toBe(0);
  expect((await f.cli([
    "ui", "global", phone.id,
    "--action", "wake",
    "--idempotency-key", "ui-global-wake",
  ])).code).toBe(0);
  expect((await f.cli([
    "ui", "service", phone.id,
    "--no-enabled",
    "--idempotency-key", "ui-service-off",
  ])).code).toBe(0);
  expect((await f.cli([
    "ui", "service", phone.id,
    "--enabled",
    "--idempotency-key", "ui-service-on",
  ])).code).toBe(0);
  expect((await f.cli([
    "ui", "wait", phone.id,
    "--state", "idle",
    "--timeout-ms", "2000",
    "--quiet-period-ms", "400",
    "--idempotency-key", "ui-wait-1",
  ])).code).toBe(0);
  const queuedShot = await f.cli([
    "ui", "screenshot", phone.id,
    "--format", "webp",
    "--max-dimension", "1024",
    "--quality", "70",
    "--max-bytes", "72000",
    "--idempotency-key", "ui-shot-1",
  ]);
  expect(queuedShot.code).toBe(0);
  expect(queuedShot.json()).toMatchObject({ commandId: expect.any(String), status: "pending" });

  // Verify exact signed envelopes queued on the gateway.
  const byKey = Object.fromEntries((await pullPending()).map((c: any) => [c.idempotencyKey, c]));
  expect(byKey["ui-tree-1"]).toMatchObject({
    type: "ui.tree",
    scope: "ui",
    params: { format: "compact", singleWindow: true, maxDepth: 20, maxNodes: 150, packageName: "com.example.app" },
  });
  expect(byKey["ui-find-1"]).toMatchObject({
    type: "ui.find",
    scope: "ui",
    params: { textContains: "Save", clickable: true, limit: 10 },
  });
  expect(byKey["ui-tap-1"]).toMatchObject({
    type: "ui.tap",
    scope: "ui",
    params: { snapshotId: "snap-1", nodeId: 4, longPress: true, durationMs: 650, fallbackToGesture: false },
  });
  expect(byKey["ui-type-1"]).toMatchObject({
    type: "ui.type",
    scope: "ui",
    params: { hint: "Message", text: "Hello 🌍\nWorld", mode: "append", submit: true },
  });
  expect(byKey["ui-scroll-1"]).toMatchObject({
    type: "ui.scroll",
    scope: "ui",
    params: { direction: "down", findTextContains: "About", steps: 5, durationMs: 300, settleMs: 200, timeoutMs: 8000 },
  });
  expect(byKey["ui-gesture-1"]).toMatchObject({
    type: "ui.gesture",
    scope: "ui",
    params: {
      strokes: [
        { points: [{ x: 300, y: 800 }, { x: 150, y: 800 }], startTimeMs: 0, durationMs: 300 },
        { points: [{ x: 700, y: 800 }, { x: 850, y: 800 }], startTimeMs: 0, durationMs: 300 },
      ],
    },
  });
  expect(byKey["ui-global-1"]).toMatchObject({
    type: "ui.global",
    scope: "ui",
    params: { action: "home" },
  });
  expect(byKey["ui-global-wake"]).toMatchObject({
    type: "ui.global",
    scope: "ui",
    params: { action: "wake" },
  });
  expect(byKey["ui-service-off"]).toMatchObject({
    type: "ui.service",
    scope: "ui",
    params: { enabled: false },
  });
  expect(byKey["ui-service-on"]).toMatchObject({
    type: "ui.service",
    scope: "ui",
    params: { enabled: true },
  });
  expect(byKey["ui-wait-1"]).toMatchObject({
    type: "ui.wait",
    scope: "ui",
    params: { state: "idle", timeoutMs: 2000, quietPeriodMs: 400 },
  });
  expect(byKey["ui-shot-1"]).toMatchObject({
    type: "ui.screenshot",
    scope: "ui",
    params: { format: "webp", maxDimension: 1024, quality: 70, maxBytes: 72000 },
  });

  // All non-screenshot ui commands also accept --wait-ms (client-side only, never in command params)
  // and short-circuit immediately without a GET when POST already returns a terminal command.
  const treeResult = { snapshotId: "snap-w", nodeCount: 1, truncated: false, format: "compact", elements: [] };
  await complete(byKey["ui-tree-1"].id, { status: "succeeded", result: treeResult });
  const reqBeforeTree = f.requests.length;
  const waitedTree = await f.cli([
    "ui", "tree", phone.id,
    "--format", "compact",
    "--single-window",
    "--max-depth", "20",
    "--max-nodes", "150",
    "--package-name", "com.example.app",
    "--wait-ms", "500",
    "--idempotency-key", "ui-tree-1",
  ]);
  expect(waitedTree.code).toBe(0);
  expect(waitedTree.json()).toMatchObject({
    commandId: byKey["ui-tree-1"].id,
    type: "ui.tree",
    status: "succeeded",
    result: treeResult,
  });
  expect(f.requests.slice(reqBeforeTree).filter((r) => r.startsWith("GET "))).toEqual([]);
  expect(byKey["ui-tree-1"].params.waitMs).toBeUndefined();

  await complete(byKey["ui-global-1"].id, { status: "failed", error: "Accessibility service disconnected" });
  const waitedFailed = await f.cli([
    "ui", "global", phone.id,
    "--action", "home",
    "--wait-ms", "500",
    "--idempotency-key", "ui-global-1",
  ]);
  expect(waitedFailed.code).toBe(0);
  expect(waitedFailed.json()).toMatchObject({
    commandId: byKey["ui-global-1"].id,
    type: "ui.global",
    status: "failed",
    error: "Accessibility service disconnected",
  });

  const reqBeforeWait = f.requests.length;
  const waitedPending = await f.cli([
    "ui", "wait", phone.id,
    "--state", "idle",
    "--timeout-ms", "2000",
    "--quiet-period-ms", "400",
    "--wait-ms", "150",
    "--idempotency-key", "ui-wait-1",
  ]);
  expect(waitedPending.code).toBe(0);
  expect(waitedPending.json()).toEqual({ commandId: byKey["ui-wait-1"].id, status: "pending" });
  const waitGets = f.requests.slice(reqBeforeWait).filter((r) => r.startsWith("GET "));
  expect(waitGets.length).toBeLessThanOrEqual(2);
  expect(waitGets.length).toBeGreaterThanOrEqual(1);

  // Unicode code-point limits: astral emoji above UTF-16 max (2001/512) pass locally and over HTTP.
  const emoji2001 = "🌍".repeat(2001);
  const emoji512 = "🌍".repeat(512);
  const emojiType = await f.cli([
    "ui", "type", phone.id,
    "--text", emoji2001,
    "--idempotency-key", "ui-type-emoji",
  ]);
  expect(emojiType.code).toBe(0);
  const emojiFind = await f.cli([
    "ui", "find", phone.id,
    "--text", emoji512,
    "--idempotency-key", "ui-find-emoji",
  ]);
  expect(emojiFind.code).toBe(0);

  // `ui screenshot --wait-ms` returns metadata + inline base64 data; `--out` saves exact bytes without data.
  const dir = await mkdtemp(join(tmpdir(), "simp-cli-ui-"));
  cleanup.push(() => rm(dir, { recursive: true, force: true }));
  const shotBytes = Buffer.from([0x52, 0x49, 0x46, 0x46, 0x10, 0x00, 0x00, 0x00, 0x57, 0x45, 0x42, 0x50]);
  const shotResult = {
    format: "webp",
    mimeType: "image/webp",
    width: 576,
    height: 1280,
    originalWidth: 720,
    originalHeight: 1600,
    quality: 70,
    byteLength: shotBytes.length,
    collectedAt: 1760000000000,
    data: shotBytes.toString("base64"),
  };
  await complete(queuedShot.json().commandId, { status: "succeeded", result: shotResult });

  const inlineShotReqStart = f.requests.length;
  const inlineShot = await f.cli([
    "ui", "screenshot", phone.id,
    "--format", "webp",
    "--max-dimension", "1024",
    "--quality", "70",
    "--max-bytes", "72000",
    "--wait-ms", "1000",
    "--idempotency-key", "ui-shot-1",
  ]);
  expect(inlineShot.code).toBe(0);
  expect(f.requests.slice(inlineShotReqStart).filter((r) => r.startsWith("GET "))).toEqual([]);
  expect(inlineShot.json()).toMatchObject({
    commandId: queuedShot.json().commandId,
    type: "ui.screenshot",
    status: "succeeded",
    result: shotResult,
  });

  const outPath = join(dir, "screen.webp");
  const savedShot = await f.cli([
    "ui", "screenshot", phone.id,
    "--format", "webp",
    "--max-dimension", "1024",
    "--quality", "70",
    "--max-bytes", "72000",
    "--out", outPath,
    "--idempotency-key", "ui-shot-1",
  ]);
  expect(savedShot.code).toBe(0);
  expect(savedShot.json()).toMatchObject({
    commandId: queuedShot.json().commandId,
    type: "ui.screenshot",
    status: "succeeded",
    result: {
      format: "webp",
      mimeType: "image/webp",
      width: 576,
      height: 1280,
      byteLength: shotBytes.length,
      path: outPath,
    },
  });
  expect(savedShot.json().result.data).toBeUndefined();
  expect((await readFile(outPath)).equals(shotBytes)).toBe(true);

  // Existing --out file, dangling symlink, and missing parent directory all fail fast BEFORE sending any HTTP request.
  const danglingLink = join(dir, "dangling.webp");
  await symlink(join(dir, "missing-target.webp"), danglingLink);
  const reqCount = f.requests.length;
  const overwrite = await f.cli([
    "ui", "screenshot", phone.id,
    "--out", outPath,
    "--idempotency-key", "ui-shot-never-sent",
  ]);
  expect(overwrite.code).toBe(1);
  expect(overwrite.stderr).toContain(`cannot write ${outPath}: file already exists`);
  const dangling = await f.cli([
    "ui", "screenshot", phone.id,
    "--out", danglingLink,
    "--idempotency-key", "ui-shot-dangling",
  ]);
  expect(dangling.code).toBe(1);
  expect(dangling.stderr).toContain(`cannot write ${danglingLink}: file already exists`);
  const missingParent = join(dir, "does-not-exist", "screen.webp");
  const badDir = await f.cli([
    "ui", "screenshot", phone.id,
    "--out", missingParent,
    "--idempotency-key", "ui-shot-bad-dir",
  ]);
  expect(badDir.code).toBe(1);
  expect(badDir.stderr).toContain(`cannot write ${missingParent}: parent directory does not exist`);
  expect(f.requests.length).toBe(reqCount);

  // Failed screenshot with --out exits 1 and writes no file; pending timeout exits 1 and writes no file.
  const failShot = await f.cli([
    "ui", "screenshot", phone.id,
    "--idempotency-key", "ui-shot-fail",
  ]);
  await complete(failShot.json().commandId, { status: "failed", error: "FLAG_SECURE" });
  const failOut = join(dir, "fail.webp");
  const failSaved = await f.cli([
    "ui", "screenshot", phone.id,
    "--out", failOut,
    "--idempotency-key", "ui-shot-fail",
  ]);
  expect([failSaved.code, failSaved.stderr]).toEqual([
    1,
    expect.stringContaining("FLAG_SECURE"),
  ]);
  const pendingOut = join(dir, "pending.webp");
  const pendingSaved = await f.cli([
    "ui", "screenshot", phone.id,
    "--wait-ms", "150",
    "--out", pendingOut,
    "--idempotency-key", "ui-shot-timeout",
  ]);
  expect([pendingSaved.code, pendingSaved.stderr]).toEqual([
    1,
    expect.stringContaining("still pending after 150 ms"),
  ]);

  // Missing ui grant exits 1 with HTTP 403; gateway validation exits 1 with HTTP 400.
  const smsOnly = await f.enrollPhone(["sms"]);
  const denied = await f.cli(["ui", "tree", smsOnly.id, "--idempotency-key", "ui-denied"]);
  expect([denied.code, denied.stderr]).toEqual([1, "simp: HTTP 403: Device has no ui grant"]);
  const badTap = await f.cli(["ui", "tap", phone.id, "--x", "10", "--idempotency-key", "ui-bad-tap"]);
  expect([badTap.code, badTap.stderr]).toEqual([1, "simp: HTTP 400: x and y must be provided together"]);

  // Usage and strict --input errors exit 2 before sending any HTTP request.
  const before = f.requests.length;
  for (const [args, message, stdin] of [
    [["ui", "global", phone.id, "--action", "reboot", "--idempotency-key", "k"], "--action:"],
    [["ui", "service", phone.id, "--idempotency-key", "k"], "missing --enabled"],
    [["ui", "service", phone.id, "--enabled", "--no-enabled", "--idempotency-key", "k"], "--enabled given more than once"],
    [["ui", "scroll", phone.id, "--direction", "sideways", "--idempotency-key", "k"], "--direction:"],
    [["ui", "scroll", phone.id, "--direction", "down", "--timeout-ms", "999", "--idempotency-key", "k"], "--timeout-ms:"],
    [["ui", "scroll", phone.id, "--direction", "down", "--wait-ms", "50", "--idempotency-key", "k"], "--wait-ms:"],
    [["ui", "tree", phone.id, "--wait-ms", "30001", "--idempotency-key", "k"], "--wait-ms:"],
    [["ui", "find", phone.id, "--text", "🌍".repeat(513), "--idempotency-key", "k"], "1-512 Unicode characters"],
    [["ui", "type", phone.id, "--text", "🌍".repeat(4001), "--idempotency-key", "k"], "0-4000 Unicode characters"],
    [["ui", "type", phone.id, "--text", "\uD800", "--idempotency-key", "k"], "well-formed"],
    [["ui", "find", phone.id, "--text", "\uDC00", "--idempotency-key", "k"], "well-formed"],
    [["ui", "screenshot", phone.id, "--max-bytes", "90001", "--idempotency-key", "k"], "--max-bytes:"],
    [
      ["ui", "gesture", phone.id, "--strokes", JSON.stringify([{ points: [{ x: 1, y: 2, z: 3 }], durationMs: 100 }]), "--idempotency-key", "k"],
      'Unrecognized key: "z"',
    ],
    [
      ["ui", "type", phone.id, "--input", "-"],
      '--input: Unrecognized key: "node_id"',
      JSON.stringify({ node_id: 1, text: "hi", idempotencyKey: "k" }),
    ],
  ] as Array<[string[], string, string?]>) {
    const res = await f.cli(args, stdin === undefined ? {} : { stdin });
    expect(res.code).toBe(2);
    expect(res.stderr).toContain(message);
  }
  expect(f.requests.length).toBe(before);
});

test("screen start, stop, events, and record write pure Annex-B H.264 NAL units with non-clobber/non-symlink --out safety", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "screen"]);
  expect(
    (await f.cli(["devices", "capabilities", phone.id])).json().grants,
  ).toEqual(["sms", "screen"]);

  const pullCommands = async () => {
    const res = await fetch(new URL(`devices/${phone.id}/commands`, f.server.url), {
      headers: { "x-api-key": phone.apiKey },
    });
    expect(res.status).toBe(200);
    const body = (await res.json()) as { data: Array<{ payload: string }> };
    return body.data.map((d) =>
      JSON.parse(Buffer.from(d.payload, "base64url").toString("utf8")),
    );
  };
  const complete = async (commandId: string, outcome: Record<string, unknown>) => {
    const res = await fetch(new URL(`devices/${phone.id}/results`, f.server.url), {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "x-api-key": phone.apiKey,
      },
      body: JSON.stringify({ commandId, ...outcome }),
    });
    expect(res.status).toBe(200);
  };

  // 1. `screen start` auto-generates a valid sessionId when omitted.
  const autoStarted = await f.cli(["screen", "start", phone.id]);
  expect(autoStarted.code).toBe(0);
  const autoJson = autoStarted.json();
  expect(autoJson.status).toBe("pending");
  expect(autoJson.sessionId).toMatch(/^[A-Za-z0-9_-]{8,64}$/);
  await complete(autoJson.commandId, {
    status: "succeeded",
    result: { sessionId: autoJson.sessionId },
  });

  // 2. `screen start` with explicit options + `--wait-ms` and `screen stop` round-trip cleanly.
  const explicitStarted = await f.cli([
    "screen", "start", phone.id,
    "--session-id", "Sess_Explicit_01",
    "--codec", "h265",
    "--max-size", "1280",
    "--max-fps", "30",
    "--bit-rate", "4000000",
    "--no-control",
    "--no-wake",
    "--idempotency-key", "scr-start-explicit",
  ]);
  expect(explicitStarted.code).toBe(0);
  expect(explicitStarted.json()).toMatchObject({
    status: "pending",
    sessionId: "Sess_Explicit_01",
  });
  const pendingStart = (await pullCommands()).find(
    (c) => c.id === explicitStarted.json().commandId,
  );
  expect(pendingStart.params).toEqual({
    sessionId: "Sess_Explicit_01",
    codec: "h265",
    maxSize: 1280,
    maxFps: 30,
    bitRate: 4000000,
    control: false,
    wake: false,
  });
  await complete(explicitStarted.json().commandId, {
    status: "succeeded",
    result: { sessionId: "Sess_Explicit_01", codec: "h265" },
  });
  const waitedStart = await f.cli([
    "screen", "start", phone.id,
    "--session-id", "Sess_Explicit_01",
    "--codec", "h265",
    "--max-size", "1280",
    "--max-fps", "30",
    "--bit-rate", "4000000",
    "--no-control",
    "--no-wake",
    "--wait-ms", "1000",
    "--idempotency-key", "scr-start-explicit",
  ]);
  expect(waitedStart.code).toBe(0);
  expect(waitedStart.json()).toMatchObject({
    commandId: explicitStarted.json().commandId,
    type: "screen.start",
    status: "succeeded",
    sessionId: "Sess_Explicit_01",
  });

  const stopped = await f.cli([
    "screen", "stop", phone.id,
    "--session-id", "Sess_Explicit_01",
  ]);
  expect(stopped.code).toBe(0);
  expect(stopped.json().sessionId).toBe("Sess_Explicit_01");
  await complete(stopped.json().commandId, {
    status: "succeeded",
    result: { sessionId: "Sess_Explicit_01", stopped: true },
  });

  // 3. `devices events --type screen.session` and `webhooks create --events screen.session` work.
  const evPost = await fetch(new URL(`devices/${phone.id}/events`, f.server.url), {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "x-api-key": phone.apiKey,
    },
    body: JSON.stringify({
      id: crypto.randomUUID(),
      type: "screen.session",
      data: {
        sessionId: "Sess_Explicit_01",
        state: "active",
        codec: "h264",
        width: 312,
        height: 720,
        control: true,
      },
    }),
  });
  expect(evPost.status).toBe(200);
  const eventsOut = await f.cli([
    "devices", "events", phone.id,
    "--type", "screen.session",
  ]);
  expect(eventsOut.code).toBe(0);
  expect(eventsOut.json()).toHaveLength(1);
  expect(eventsOut.json()[0].data.sessionId).toBe("Sess_Explicit_01");

  const whOut = await f.cli([
    "webhooks", "create",
    "--delivery-url", "https://example.com/screen-hook",
    "--signing-secret", "1234567890abcdef",
    "--events", "screen.session",
  ]);
  expect(whOut.code).toBe(0);

  // 4. `screen record` streams real scrcpy-server-v3.3.3 packets into pure Annex-B .h264 and always sends screen.stop.
  const dir = await mkdtemp(join(tmpdir(), "simp-cli-screen-"));
  cleanup.push(() => rm(dir, { recursive: true, force: true }));
  const sampleStream = new Uint8Array(
    await readFile(
      new URL("../../sdk/js/tests/fixtures/scrcpy-v3.3.3-sample.bin", import.meta.url),
    ),
  );

  // Background simulated phone loop: detects `screen.start`, opens `/screen/{sessionId}`, streams H.264 chunks.
  let phoneLoopActive = true;
  let recordedSessionId: string | undefined;
  const phoneWorker = (async () => {
    while (phoneLoopActive) {
      const cmds = await pullCommands();
      const startCmd = cmds.find(
        (c) => c.type === "screen.start" && c.params.sessionId !== "Sess_Explicit_01",
      );
      if (startCmd) {
        recordedSessionId = startCmd.params.sessionId;
        await complete(startCmd.id, {
          status: "succeeded",
          result: { sessionId: recordedSessionId },
        });
        const wsUrl = new URL(
          `devices/${phone.id}/screen/${recordedSessionId}`,
          f.server.url,
        )
          .toString()
          .replace(/^http/, "ws");
        const devWs = new WebSocket(wsUrl, {
          headers: { "x-api-key": phone.apiKey },
        } as any);
        await new Promise<void>((resolveOpen, rejectOpen) => {
          devWs.onopen = () => resolveOpen();
          devWs.onerror = () => rejectOpen(new Error("devWs failed"));
        });
        // Stream real scrcpy-server-v3.3.3 fixture in 2048-byte 0x01 chunks.
        for (let off = 0; off < sampleStream.byteLength; off += 2048) {
          const slice = sampleStream.subarray(
            off,
            Math.min(sampleStream.byteLength, off + 2048),
          );
          const framed = new Uint8Array(1 + slice.byteLength);
          framed[0] = 0x01;
          framed.set(slice, 1);
          devWs.send(framed);
        }
        // Keep socket alive until recorder closes after durationMs.
        await new Promise<void>((resolveClose) => {
          devWs.onclose = () => resolveClose();
        });
        return;
      }
      await new Promise((r) => setTimeout(r, 25));
    }
  })();
  cleanup.push(async () => {
    phoneLoopActive = false;
    await phoneWorker.catch(() => {});
  });

  const outH264 = join(dir, "capture.h264");
  const recorded = await f.cli([
    "screen", "record", phone.id,
    "--out", outH264,
    "--duration-ms", "500",
    "--codec", "h264",
    "--max-size", "720",
    "--max-fps", "15",
    "--bit-rate", "2000000",
  ]);
  phoneLoopActive = false;
  await phoneWorker;

  expect(recorded.code).toBe(0);
  const recJson = recorded.json();
  expect(recJson).toEqual({
    sessionId: recordedSessionId,
    codec: "h264",
    width: 312,
    height: 720,
    frames: 2,
    keyframes: 1,
    bytesWritten: 13091,
    endedEarly: false,
    outPath: outH264,
  });

  const writtenBytes = await readFile(outH264);
  expect(writtenBytes.byteLength).toBe(13091);
  // Starts with H.264 Annex-B 4-byte NAL start code + SPS header (00 00 00 01 67) — zero scrcpy metadata headers!
  expect([...writtenBytes.subarray(0, 5)]).toEqual([0x00, 0x00, 0x00, 0x01, 0x67]);
  expect(writtenBytes.includes(Buffer.from("23129RN51X"))).toBe(false);

  // `screen.stop` was dispatched in `finally` for the recorded sessionId.
  const postRecordPending = await pullCommands();
  expect(
    postRecordPending.some(
      (c) => c.type === "screen.stop" && c.params.sessionId === recordedSessionId,
    ),
  ).toBe(true);

  // 5. `--out` non-clobber / non-symlink / missing-parent safety fails fast BEFORE sending any HTTP request.
  const liveSymlink = join(dir, "live-link.h264");
  await symlink(outH264, liveSymlink);
  const danglingSymlink = join(dir, "dangling-link.h264");
  await symlink(join(dir, "nonexistent-target.h264"), danglingSymlink);
  const missingParentOut = join(dir, "no-such-dir", "clip.h264");

  const reqBeforeOutChecks = f.requests.length;
  for (const [badPath, expectedErr] of [
    [outH264, `cannot write ${outH264}: file already exists`],
    [liveSymlink, `cannot write ${liveSymlink}: file already exists`],
    [danglingSymlink, `cannot write ${danglingSymlink}: file already exists`],
    [
      missingParentOut,
      `cannot write ${missingParentOut}: parent directory does not exist`,
    ],
  ] as const) {
    const res = await f.cli([
      "screen", "record", phone.id,
      "--out", badPath,
      "--duration-ms", "500",
    ]);
    expect(res.code).toBe(1);
    expect(res.stderr).toContain(expectedErr);
  }
  expect(f.requests.length).toBe(reqBeforeOutChecks);
  // Existing captured file was not modified or truncated.
  expect((await readFile(outH264)).byteLength).toBe(13091);

  // 6. CLI usage errors exit 2 before sending any HTTP request.
  const reqBeforeUsage = f.requests.length;
  for (const [args, expectedMsg] of [
    [["screen", "start", phone.id, "--session-id", "short"], "--session-id:"],
    [["screen", "start", phone.id, "--codec", "av1"], "--codec:"],
    [["screen", "start", phone.id, "--max-size", "120"], "--max-size:"],
    [["screen", "stop", phone.id], "missing --session-id"],
    [["screen", "record", phone.id, "--out", join(dir, "x.h264"), "--duration-ms", "499"], "--duration-ms:"],
    [["screen", "record", phone.id, "--out", join(dir, "x.h264"), "--duration-ms", "60001"], "--duration-ms:"],
  ] as const) {
    const res = await f.cli([...args]);
    expect(res.code).toBe(2);
    expect(res.stderr).toContain(expectedMsg);
  }
  expect(f.requests.length).toBe(reqBeforeUsage);
});

test("screen record fast-fails when screen.start fails, unlinks --out on 0-frame EOF, reports endedEarly on mid-stream disconnect, and createClient normalizes 0.0.0.0/[::] in openSocket", async () => {
  // 1. createClient openSocket override & 0.0.0.0 / [::] normalization.
  const seenSockets: Array<{ url: string; headers: Record<string, string> }> = [];
  const fakeSocket = () =>
    ({
      binaryType: "blob",
      send() {},
      close() {},
      addEventListener() {},
      removeEventListener() {},
    }) as unknown as WebSocket;

  const ipv4Client = createClient({
    url: "http://0.0.0.0:3000/api/v1/sender",
    secret: "s3cr3t",
    openSocket: (socketUrl, headers) => {
      seenSockets.push({ url: socketUrl, headers });
      return fakeSocket();
    },
  });
  const ws1 = ipv4Client.openSocket("devices/d1/screen/sess_0001");
  expect(ws1.binaryType).toBe("arraybuffer");

  const ipv6Client = createClient({
    url: "https://[::]:8443",
    secret: "s3cr3t",
    openSocket: (socketUrl, headers) => {
      seenSockets.push({ url: socketUrl, headers });
      return fakeSocket();
    },
  });
  ipv6Client.openSocket("devices/d1/screen/sess_0002");

  expect(seenSockets).toEqual([
    {
      url: "ws://127.0.0.1:3000/api/v1/sender/devices/d1/screen/sess_0001",
      headers: { "x-server-secret": "s3cr3t" },
    },
    {
      url: "wss://[::1]:8443/devices/d1/screen/sess_0002",
      headers: { "x-server-secret": "s3cr3t" },
    },
  ]);

  // 2. Live gateway + simulated phone scenarios for `screen record`.
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "screen"]);
  const dir = await mkdtemp(join(tmpdir(), "simp-cli-screen-edge-"));
  cleanup.push(() => rm(dir, { recursive: true, force: true }));
  const sampleStream = new Uint8Array(
    await readFile(
      new URL("../../sdk/js/tests/fixtures/scrcpy-v3.3.3-sample.bin", import.meta.url),
    ),
  );

  const pullCommands = async () => {
    const res = await fetch(new URL(`devices/${phone.id}/commands`, f.server.url), {
      headers: { "x-api-key": phone.apiKey },
    });
    const body = (await res.json()) as { data: Array<{ payload: string }> };
    return body.data.map((d) =>
      JSON.parse(Buffer.from(d.payload, "base64url").toString("utf8")),
    );
  };
  const complete = async (commandId: string, outcome: Record<string, unknown>) => {
    const res = await fetch(new URL(`devices/${phone.id}/results`, f.server.url), {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "x-api-key": phone.apiKey,
      },
      body: JSON.stringify({ commandId, ...outcome }),
    });
    expect(res.status).toBe(200);
  };

  const handledStartIds = new Set<string>();
  const drainStops = async () => {
    for (const cmd of await pullCommands()) {
      if (cmd.type === "screen.stop") {
        await complete(cmd.id, {
          status: "succeeded",
          result: { sessionId: cmd.params.sessionId, stopped: false },
        });
      }
    }
  };

  // Scenario A: Phone rejects `screen.start` (e.g. local consent disabled).
  // `screen record` MUST fail fast (< 2 s, instead of waiting 15 s) and leave no `--out` file on disk.
  let activeA = true;
  const workerA = (async () => {
    while (activeA) {
      for (const cmd of await pullCommands()) {
        if (cmd.type === "screen.start" && !handledStartIds.has(cmd.id)) {
          handledStartIds.add(cmd.id);
          await complete(cmd.id, {
            status: "failed",
            error: "Local screen streaming consent is disabled",
          });
          return;
        }
      }
      await new Promise((r) => setTimeout(r, 15));
    }
  })();
  cleanup.push(async () => {
    activeA = false;
    await workerA.catch(() => {});
  });

  const outFailStart = join(dir, "failed-start.h264");
  const tStartA = Date.now();
  const resFailStart = await f.cli([
    "screen", "record", phone.id,
    "--out", outFailStart,
    "--duration-ms", "5000",
  ]);
  const elapsedA = Date.now() - tStartA;
  activeA = false;
  await workerA;
  await drainStops();

  expect(resFailStart.code).toBe(1);
  expect(elapsedA).toBeLessThan(2000);
  expect(resFailStart.stderr).toContain("Local screen streaming consent is disabled");
  expect(await lstat(outFailStart).then(() => true, () => false)).toBe(false);

  // Scenario B: Phone sends 76-byte scrcpy metadata header (opening `fh`), then immediately closes with 0 frames.
  // `screen record` MUST fail with code 1 and unlink the 0-byte `--out` file.
  let activeB = true;
  const workerB = (async () => {
    while (activeB) {
      for (const cmd of await pullCommands()) {
        if (cmd.type === "screen.start" && !handledStartIds.has(cmd.id)) {
          handledStartIds.add(cmd.id);
          await complete(cmd.id, {
            status: "succeeded",
            result: { sessionId: cmd.params.sessionId },
          });
          const wsUrl = new URL(
            `devices/${phone.id}/screen/${cmd.params.sessionId}`,
            f.server.url,
          )
            .toString()
            .replace(/^http/, "ws");
          const devWs = new WebSocket(wsUrl, {
            headers: { "x-api-key": phone.apiKey },
          } as any);
          await new Promise<void>((resolveOpen, rejectOpen) => {
            devWs.onopen = () => resolveOpen();
            devWs.onerror = () => rejectOpen(new Error("devWs failed"));
          });
          // Send ONLY the 76-byte metadata header (0 video packets, 0 bytes written), then close.
          const metaOnly = new Uint8Array(1 + 76);
          metaOnly[0] = 0x01;
          metaOnly.set(sampleStream.subarray(0, 76), 1);
          devWs.send(metaOnly);
          await new Promise((r) => setTimeout(r, 20));
          devWs.close(1000, "EOF after metadata");
          return;
        }
      }
      await new Promise((r) => setTimeout(r, 15));
    }
  })();
  cleanup.push(async () => {
    activeB = false;
    await workerB.catch(() => {});
  });

  const outZeroFrames = join(dir, "zero-frames.h264");
  const resZero = await f.cli([
    "screen", "record", phone.id,
    "--out", outZeroFrames,
    "--duration-ms", "5000",
  ]);
  activeB = false;
  await workerB;
  await drainStops();

  expect(resZero.code).toBe(1);
  expect(resZero.stderr).toContain("ended without any video frames");
  expect(await lstat(outZeroFrames).then(() => true, () => false)).toBe(false);

  // Scenario C: Phone streams metadata + SPS/PPS + 1 IDR keyframe, then closes mid-recording (before 5000 ms durationMs).
  // `screen record` returns promptly with `endedEarly: true` and keeps the valid 1-frame file on disk.
  let activeC = true;
  let earlySessionId: string | undefined;
  const workerC = (async () => {
    while (activeC) {
      for (const cmd of await pullCommands()) {
        if (cmd.type === "screen.start" && !handledStartIds.has(cmd.id)) {
          handledStartIds.add(cmd.id);
          earlySessionId = cmd.params.sessionId;
          await complete(cmd.id, {
            status: "succeeded",
            result: { sessionId: earlySessionId },
          });
          const wsUrl = new URL(
            `devices/${phone.id}/screen/${earlySessionId}`,
            f.server.url,
          )
            .toString()
            .replace(/^http/, "ws");
          const devWs = new WebSocket(wsUrl, {
            headers: { "x-api-key": phone.apiKey },
          } as any);
          await new Promise<void>((resolveOpen, rejectOpen) => {
            devWs.onopen = () => resolveOpen();
            devWs.onerror = () => rejectOpen(new Error("devWs failed"));
          });
          // Bytes 0..11955 = 76B metadata + 44B config packet (32B SPS/PPS) + 11835B IDR packet (11823B NAL).
          const oneFrameSlice = sampleStream.subarray(0, 11955);
          const framed = new Uint8Array(1 + oneFrameSlice.byteLength);
          framed[0] = 0x01;
          framed.set(oneFrameSlice, 1);
          devWs.send(framed);
          await new Promise((r) => setTimeout(r, 30));
          devWs.close(1000, "Phone stopped early");
          return;
        }
      }
      await new Promise((r) => setTimeout(r, 15));
    }
  })();
  cleanup.push(async () => {
    activeC = false;
    await workerC.catch(() => {});
  });

  const outEarly = join(dir, "ended-early.h264");
  const tStartC = Date.now();
  const resEarly = await f.cli([
    "screen", "record", phone.id,
    "--out", outEarly,
    "--duration-ms", "5000",
  ]);
  const elapsedC = Date.now() - tStartC;
  activeC = false;
  await workerC;
  await drainStops();

  expect(resEarly.code).toBe(0);
  expect(elapsedC).toBeLessThan(2000);
  expect(resEarly.json()).toEqual({
    sessionId: earlySessionId,
    codec: "h264",
    width: 312,
    height: 720,
    frames: 1,
    keyframes: 1,
    bytesWritten: 11855,
    endedEarly: true,
    outPath: outEarly,
  });
  expect((await readFile(outEarly)).byteLength).toBe(11855);
});

test("Phase 5 data commands (contacts, clipboard, files, apps) queue, poll, and enforce strict CLI and gateway validation", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "data"]);
  expect(
    (await f.cli(["devices", "capabilities", phone.id])).json().grants,
  ).toEqual(["sms", "data"]);

  const pullCommands = async () => {
    const res = await fetch(new URL(`devices/${phone.id}/commands`, f.server.url), {
      headers: { "x-api-key": phone.apiKey },
    });
    const body = (await res.json()) as { data: Array<{ payload: string }> };
    return body.data.map((d) =>
      JSON.parse(Buffer.from(d.payload, "base64url").toString("utf8")),
    );
  };
  const complete = async (commandId: string, outcome: Record<string, unknown>) => {
    const res = await fetch(new URL(`devices/${phone.id}/results`, f.server.url), {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "x-api-key": phone.apiKey,
      },
      body: JSON.stringify({ commandId, ...outcome }),
    });
    expect(res.status).toBe(200);
  };

  // Queue all 12 non-streaming data commands and verify exact wire types & params.
  const cases: Array<[string[], string, Record<string, unknown>]> = [
    [
      ["contacts", "list", phone.id, "--query", "Ada", "--phone", "+48123", "--limit", "25", "--offset", "5"],
      "data.contacts.list",
      { query: "Ada", phone: "+48123", limit: 25, offset: 5 },
    ],
    [
      [
        "contacts", "upsert", phone.id,
        "--display-name", "Ada Lovelace",
        "--phones", JSON.stringify([{ number: "+48123456789", type: "mobile" }]),
        "--emails", JSON.stringify([{ address: "ada@example.com", type: "work" }]),
        "--organization", JSON.stringify({ company: "Analytical Engine", title: "Architect" }),
        "--note", "VIP contact",
      ],
      "data.contacts.upsert",
      {
        displayName: "Ada Lovelace",
        phones: [{ number: "+48123456789", type: "mobile" }],
        emails: [{ address: "ada@example.com", type: "work" }],
        organization: { company: "Analytical Engine", title: "Architect" },
        note: "VIP contact",
      },
    ],
    [
      ["contacts", "delete", phone.id, "--lookup-key", "0r1-2A4C"],
      "data.contacts.delete",
      { lookupKey: "0r1-2A4C" },
    ],
    [
      ["clipboard", "get", phone.id, "--idempotency-key", "clip-get-1"],
      "data.clipboard.get",
      {},
    ],
    [
      ["clipboard", "set", phone.id, "--text", "Copied 🌍\nLine 2"],
      "data.clipboard.set",
      { text: "Copied 🌍\nLine 2" },
    ],
    [
      ["files", "list", phone.id, "--path", "/sdcard/Download", "--limit", "100", "--offset", "10"],
      "data.files.list",
      { path: "/sdcard/Download", limit: 100, offset: 10 },
    ],
    [
      ["files", "stat", phone.id, "--path", "/sdcard/Download/report.pdf"],
      "data.files.stat",
      { path: "/sdcard/Download/report.pdf" },
    ],
    [
      ["files", "mkdir", phone.id, "--path", "/sdcard/SIMP/exports", "--no-parents"],
      "data.files.mkdir",
      { path: "/sdcard/SIMP/exports", parents: false },
    ],
    [
      ["files", "delete", phone.id, "--path", "/sdcard/SIMP/exports", "--recursive"],
      "data.files.delete",
      { path: "/sdcard/SIMP/exports", recursive: true },
    ],
    [
      ["apps", "list", phone.id, "--include-system", "--query", "settings", "--limit", "50", "--offset", "0"],
      "data.apps.list",
      { includeSystem: true, query: "settings", limit: 50, offset: 0 },
    ],
    [
      ["apps", "launch", phone.id, "--package-name", "com.android.settings"],
      "data.apps.launch",
      { packageName: "com.android.settings" },
    ],
    [
      ["apps", "uninstall", phone.id, "--package-name", "com.example.demo", "--keep-data"],
      "data.apps.uninstall",
      { packageName: "com.example.demo", keepData: true },
    ],
  ];

  const pendingByCmdId = new Map<string, any>();
  for (const [args] of cases) {
    const res = await f.cli(args);
    expect(res.code).toBe(0);
    expect(res.json().status).toBe("pending");
    pendingByCmdId.set(res.json().commandId, args);
  }

  const delivered = await pullCommands();
  for (const [idx, [, expectedType, expectedParams]] of cases.entries()) {
    const cmdId = [...pendingByCmdId.keys()][idx]!;
    const env = delivered.find((c) => c.id === cmdId);
    expect(env).toBeDefined();
    expect(env.type).toBe(expectedType);
    expect(env.params).toEqual(expectedParams);
    await complete(cmdId, { status: "succeeded", result: { ok: true } });
  }

  // `--wait-ms` returns the completed command outcome directly.
  const waitedClip = await f.cli([
    "clipboard", "get", phone.id,
    "--wait-ms", "1000",
    "--idempotency-key", "clip-get-1",
  ]);
  expect(waitedClip.code).toBe(0);
  expect(waitedClip.json()).toMatchObject({
    type: "data.clipboard.get",
    status: "succeeded",
    result: { ok: true },
  });

  // Protected root recursive delete is rejected by gateway with HTTP 400.
  const rootDel = await f.cli([
    "files", "delete", phone.id,
    "--path", "/sdcard/Download/..",
    "--recursive",
  ]);
  expect(rootDel.code).toBe(1);
  expect(rootDel.stderr).toContain("HTTP 400: Refusing to delete protected root path");

  // CLI usage errors exit 2 with zero HTTP requests.
  const reqBefore = f.requests.length;
  for (const [badArgs, msg] of [
    [["files", "list", phone.id, "--path", "sdcard/relative"], "--path:"],
    [["apps", "launch", phone.id, "--package-name", "invalid-pkg"], "--package-name:"],
    [["contacts", "upsert", phone.id, "--display-name", "   "], "--display-name:"],
    [["files", "push", phone.id, "--in", "/tmp/a", "--path", "/sdcard/a", "--mode", "bad"], "--mode:"],
  ] as const) {
    const res = await f.cli([...badArgs]);
    expect(res.code).toBe(2);
    expect(res.stderr).toContain(msg);
  }
  expect(f.requests.length).toBe(reqBefore);
});

test("files pull, files push, and apps install stream binary files end-to-end, enforce --out/--in/--apk safety, fast-fail on command rejection, and unlink truncated pulls", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "data"]);
  const dir = await mkdtemp(join(tmpdir(), "simp-cli-data-streams-"));
  cleanup.push(() => rm(dir, { recursive: true, force: true }));

  const pullCommands = async () => {
    const res = await fetch(new URL(`devices/${phone.id}/commands`, f.server.url), {
      headers: { "x-api-key": phone.apiKey },
    });
    const body = (await res.json()) as { data: Array<{ payload: string }> };
    return body.data.map((d) =>
      JSON.parse(Buffer.from(d.payload, "base64url").toString("utf8")),
    );
  };
  const complete = async (commandId: string, outcome: Record<string, unknown>) => {
    const res = await fetch(new URL(`devices/${phone.id}/results`, f.server.url), {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "x-api-key": phone.apiKey,
      },
      body: JSON.stringify({ commandId, ...outcome }),
    });
    expect(res.status).toBe(200);
  };

  // 1. `files pull` streams 256 KiB binary file from simulated phone PUT -> local --out and verifies SHA-256.
  const remoteBytes = new Uint8Array(256 * 1024 + 77);
  for (let i = 0; i < remoteBytes.byteLength; i++) remoteBytes[i] = (i * 41 + 7) & 0xff;
  const remoteSha = createHash("sha256").update(remoteBytes).digest("hex");

  const handledIds = new Set<string>();
  let activePull = true;
  const pullWorker = (async () => {
    while (activePull) {
      for (const cmd of await pullCommands()) {
        if (cmd.type === "data.files.pull" && !handledIds.has(cmd.id)) {
          handledIds.add(cmd.id);
          const putRes = await fetch(
            new URL(`devices/${phone.id}/streams/${cmd.params.streamId}`, f.server.url),
            {
              method: "PUT",
              headers: {
                "x-api-key": phone.apiKey,
                "Content-Type": "application/octet-stream",
                "Content-Length": String(remoteBytes.byteLength),
              },
              body: remoteBytes,
            },
          );
          expect(putRes.status).toBe(200);
          await complete(cmd.id, {
            status: "succeeded",
            result: {
              path: cmd.params.path,
              streamId: cmd.params.streamId,
              size: remoteBytes.byteLength,
              sha256: remoteSha,
            },
          });
          return;
        }
      }
      await new Promise((r) => setTimeout(r, 15));
    }
  })();
  cleanup.push(async () => {
    activePull = false;
    await pullWorker.catch(() => {});
  });

  const pulledOut = join(dir, "pulled-photo.bin");
  const pullRes = await f.cli([
    "files", "pull", phone.id,
    "--path", "/sdcard/DCIM/photo.bin",
    "--out", pulledOut,
  ]);
  activePull = false;
  await pullWorker;

  expect(pullRes.code).toBe(0);
  expect(pullRes.json()).toMatchObject({
    type: "data.files.pull",
    status: "succeeded",
    path: "/sdcard/DCIM/photo.bin",
    outPath: pulledOut,
    bytes: remoteBytes.byteLength,
    sha256: remoteSha,
  });
  expect(new Uint8Array(await readFile(pulledOut))).toEqual(remoteBytes);

  // 2. `--out` non-clobber / symlink / missing-parent safety fails fast with 0 HTTP requests.
  const liveLink = join(dir, "live-link.bin");
  await symlink(pulledOut, liveLink);
  const danglingLink = join(dir, "dangling-link.bin");
  await symlink(join(dir, "missing-target.bin"), danglingLink);
  const reqBeforeOut = f.requests.length;
  for (const badOut of [
    pulledOut,
    liveLink,
    danglingLink,
    join(dir, "no-parent", "out.bin"),
  ]) {
    const res = await f.cli([
      "files", "pull", phone.id,
      "--path", "/sdcard/DCIM/photo.bin",
      "--out", badOut,
    ]);
    expect(res.code).toBe(1);
  }
  expect(f.requests.length).toBe(reqBeforeOut);

  // 3. `files pull` fast-fails (< 2 s) when phone rejects `data.files.pull`, and unlinks `--out` on SHA-256 mismatch.
  let activePullFail = true;
  const pullFailWorker = (async () => {
    while (activePullFail) {
      for (const cmd of await pullCommands()) {
        if (cmd.type === "data.files.pull" && !handledIds.has(cmd.id)) {
          handledIds.add(cmd.id);
          if (cmd.params.path.includes("com.anytech.simp")) {
            await complete(cmd.id, {
              status: "failed",
              error: "Refusing access to SIMP private app directory",
            });
          } else {
            await fetch(
              new URL(`devices/${phone.id}/streams/${cmd.params.streamId}`, f.server.url),
              {
                method: "PUT",
                headers: {
                  "x-api-key": phone.apiKey,
                  "Content-Type": "application/octet-stream",
                },
                body: new Uint8Array([1, 2, 3, 4]),
              },
            );
            await complete(cmd.id, {
              status: "succeeded",
              result: {
                path: cmd.params.path,
                streamId: cmd.params.streamId,
                size: 999, // Mismatched byte count -> must unlink!
                sha256: "0".repeat(64),
              },
            });
          }
        }
      }
      await new Promise((r) => setTimeout(r, 15));
    }
  })();
  cleanup.push(async () => {
    activePullFail = false;
    await pullFailWorker.catch(() => {});
  });

  const forbiddenOut = join(dir, "forbidden.bin");
  const tPullFail = Date.now();
  const forbiddenPull = await f.cli([
    "files", "pull", phone.id,
    "--path", "/data/data/com.anytech.simp/shared_prefs/simp.xml",
    "--out", forbiddenOut,
  ]);
  expect(forbiddenPull.code).toBe(1);
  expect(Date.now() - tPullFail).toBeLessThan(2000);
  expect(forbiddenPull.stderr).toContain("Refusing access to SIMP private app directory");
  expect(await lstat(forbiddenOut).then(() => true, () => false)).toBe(false);

  const mismatchOut = join(dir, "corrupt.bin");
  const mismatchPull = await f.cli([
    "files", "pull", phone.id,
    "--path", "/sdcard/corrupt.bin",
    "--out", mismatchOut,
  ]);
  activePullFail = false;
  await pullFailWorker;
  expect(mismatchPull.code).toBe(1);
  expect(mismatchPull.stderr).toContain("byte count mismatch");
  expect(await lstat(mismatchOut).then(() => true, () => false)).toBe(false);

  // 4. `files push` and `apps install` stream local files to simulated phone GET + fast-fail when phone rejects command.
  const pushBytes = new Uint8Array(300 * 1024 + 19);
  for (let i = 0; i < pushBytes.byteLength; i++) pushBytes[i] = (i * 59 + 3) & 0xff;
  const pushSha = createHash("sha256").update(pushBytes).digest("hex");
  const localUpload = join(dir, "upload.bin");
  await writeFile(localUpload, pushBytes);

  const apkBytes = new Uint8Array(180 * 1024 + 11);
  apkBytes.set([0x50, 0x4b, 0x03, 0x04], 0); // ZIP/APK magic header
  for (let i = 4; i < apkBytes.byteLength; i++) apkBytes[i] = (i * 29 + 13) & 0xff;
  const apkSha = createHash("sha256").update(apkBytes).digest("hex");
  const localApk = join(dir, "demo.apk");
  await writeFile(localApk, apkBytes);

  const emptyApk = join(dir, "empty.apk");
  await writeFile(emptyApk, new Uint8Array(0));

  // Local --in / --apk validation before network requests.
  const reqBeforeLocal = f.requests.length;
  expect(
    (await f.cli(["files", "push", phone.id, "--in", dir, "--path", "/sdcard/dir.bin"])).code,
  ).toBe(1);
  expect(
    (await f.cli(["apps", "install", phone.id, "--apk", emptyApk])).code,
  ).toBe(1);
  expect(f.requests.length).toBe(reqBeforeLocal);

  let activePush = true;
  const pushWorker = (async () => {
    while (activePush) {
      for (const cmd of await pullCommands()) {
        if (handledIds.has(cmd.id)) continue;
        if (cmd.type === "data.files.push") {
          handledIds.add(cmd.id);
          if (cmd.params.path.includes("reject")) {
            await complete(cmd.id, {
              status: "failed",
              error: "Destination file already exists (create_new)",
            });
            continue;
          }
          const getRes = await fetch(
            new URL(`devices/${phone.id}/streams/${cmd.params.streamId}`, f.server.url),
            { headers: { "x-api-key": phone.apiKey } },
          );
          expect(getRes.status).toBe(200);
          const got = new Uint8Array(await getRes.arrayBuffer());
          const sha = createHash("sha256").update(got).digest("hex");
          await complete(cmd.id, {
            status: "succeeded",
            result: {
              path: cmd.params.path,
              streamId: cmd.params.streamId,
              size: got.byteLength,
              sha256: sha,
              mode: cmd.params.mode ?? "overwrite",
            },
          });
        } else if (cmd.type === "data.apps.install") {
          handledIds.add(cmd.id);
          if (cmd.params.allowDowngrade === false) {
            await complete(cmd.id, {
              status: "failed",
              error: "INSTALL_FAILED_VERSION_DOWNGRADE",
            });
            continue;
          }
          const getRes = await fetch(
            new URL(`devices/${phone.id}/streams/${cmd.params.streamId}`, f.server.url),
            { headers: { "x-api-key": phone.apiKey } },
          );
          expect(getRes.status).toBe(200);
          const got = new Uint8Array(await getRes.arrayBuffer());
          const sha = createHash("sha256").update(got).digest("hex");
          await complete(cmd.id, {
            status: "succeeded",
            result: {
              installed: true,
              packageName: "com.example.demo",
              versionName: "1.2.0",
              versionCode: 12,
              streamId: cmd.params.streamId,
              bytes: got.byteLength,
              sha256: sha,
            },
          });
        }
      }
      await new Promise((r) => setTimeout(r, 15));
    }
  })();
  cleanup.push(async () => {
    activePush = false;
    await pushWorker.catch(() => {});
  });

  const pushed = await f.cli([
    "files", "push", phone.id,
    "--in", localUpload,
    "--path", "/sdcard/Download/upload.bin",
    "--mode", "create_new",
  ]);
  expect(pushed.code).toBe(0);
  expect(pushed.json()).toMatchObject({
    type: "data.files.push",
    status: "succeeded",
    bytes: pushBytes.byteLength,
    result: {
      path: "/sdcard/Download/upload.bin",
      size: pushBytes.byteLength,
      sha256: pushSha,
      mode: "create_new",
    },
  });

  // Fast-fail (< 2 s) when phone rejects `data.files.push`!
  const tPushFail = Date.now();
  const rejectedPush = await f.cli([
    "files", "push", phone.id,
    "--in", localUpload,
    "--path", "/sdcard/Download/reject.bin",
    "--mode", "create_new",
  ]);
  expect(rejectedPush.code).toBe(1);
  expect(Date.now() - tPushFail).toBeLessThan(2000);
  expect(rejectedPush.stderr).toContain("Destination file already exists");

  // `apps install` success + fast-fail when phone rejects install!
  const installed = await f.cli([
    "apps", "install", phone.id,
    "--apk", localApk,
    "--allow-downgrade",
    "--grant-runtime-permissions",
  ]);
  expect(installed.code).toBe(0);
  expect(installed.json()).toMatchObject({
    type: "data.apps.install",
    status: "succeeded",
    bytes: apkBytes.byteLength,
    result: {
      installed: true,
      packageName: "com.example.demo",
      bytes: apkBytes.byteLength,
      sha256: apkSha,
    },
  });

  const tInstallFail = Date.now();
  const rejectedInstall = await f.cli([
    "apps", "install", phone.id,
    "--apk", localApk,
    "--no-allow-downgrade",
  ]);
  activePush = false;
  await pushWorker;

  expect(rejectedInstall.code).toBe(1);
  expect(Date.now() - tInstallFail).toBeLessThan(2000);
  expect(rejectedInstall.stderr).toContain("INSTALL_FAILED_VERSION_DOWNGRADE");
});

test("files pull enforces mandatory size & sha256 result fields, handles 0-byte pull/push, survives warm keep-alive mid-stream abort, and derives deterministic streamId for --idempotency-key", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "data"]);
  const dir = await mkdtemp(join(tmpdir(), "simp-cli-data-regression-"));
  cleanup.push(() => rm(dir, { recursive: true, force: true }));

  const EMPTY_SHA256 =
    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

  const pullCommands = async () => {
    if (!running) return [];
    try {
      const res = await fetch(new URL(`devices/${phone.id}/commands`, f.server.url), {
        headers: { "x-api-key": phone.apiKey },
      });
      if (!res.ok) return [];
      const body = (await res.json()) as { data: Array<{ payload: string }> };
      return body.data.map((d) =>
        JSON.parse(Buffer.from(d.payload, "base64url").toString("utf8")),
      );
    } catch {
      return [];
    }
  };
  const complete = async (commandId: string, outcome: Record<string, unknown>) => {
    const res = await fetch(new URL(`devices/${phone.id}/results`, f.server.url), {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "x-api-key": phone.apiKey,
      },
      body: JSON.stringify({ commandId, ...outcome }),
    });
    expect(res.status).toBe(200);
  };

  const handled = new Set<string>();
  let running = true;
  let holdIdempotentPull = true;
  let workerError: unknown;
  const seenStreamIds: Record<string, string[]> = {};

  const worker = (async () => {
    try {
      while (running) {
        for (const cmd of await pullCommands()) {
          if (!running || handled.has(cmd.id)) continue;
          if (cmd.type === "data.files.pull") {
            const p = cmd.params.path as string;
            if (p === "/sdcard/idem-pull.bin" && holdIdempotentPull) {
              // Leave pending until second CLI invocation proves deterministic streamId reuse!
              continue;
            }
            handled.add(cmd.id);
            (seenStreamIds[p] ??= []).push(cmd.params.streamId);

            if (p === "/sdcard/missing-sha.bin") {
              const payload = new Uint8Array([1, 2, 3, 4]);
              await fetch(
                new URL(`devices/${phone.id}/streams/${cmd.params.streamId}`, f.server.url),
                {
                  method: "PUT",
                  headers: {
                    "x-api-key": phone.apiKey,
                    "Content-Type": "application/octet-stream",
                  },
                  body: payload,
                },
              );
              await complete(cmd.id, {
                status: "succeeded",
                result: {
                  path: p,
                  streamId: cmd.params.streamId,
                  size: payload.byteLength,
                  // sha256 deliberately omitted!
                },
              });
            } else if (p === "/sdcard/missing-size.bin") {
              const payload = new Uint8Array([5, 6, 7, 8]);
              const sha = createHash("sha256").update(payload).digest("hex");
              await fetch(
                new URL(`devices/${phone.id}/streams/${cmd.params.streamId}`, f.server.url),
                {
                  method: "PUT",
                  headers: {
                    "x-api-key": phone.apiKey,
                    "Content-Type": "application/octet-stream",
                  },
                  body: payload,
                },
              );
              await complete(cmd.id, {
                status: "succeeded",
                result: {
                  path: p,
                  streamId: cmd.params.streamId,
                  // size deliberately omitted!
                  sha256: sha,
                },
              });
            } else if (p === "/sdcard/empty.bin") {
              const putRes = await fetch(
                new URL(`devices/${phone.id}/streams/${cmd.params.streamId}`, f.server.url),
                {
                  method: "PUT",
                  headers: {
                    "x-api-key": phone.apiKey,
                    "Content-Type": "application/octet-stream",
                    "Content-Length": "0",
                  },
                  body: new Uint8Array(0),
                },
              );
              expect(putRes.status).toBe(200);
              await complete(cmd.id, {
                status: "succeeded",
                result: {
                  path: p,
                  streamId: cmd.params.streamId,
                  size: 0,
                  sha256: EMPTY_SHA256,
                },
              });
            } else if (p === "/sdcard/warm-trunc.bin") {
              const port = Number(f.server.url.port);
              await new Promise<void>((resolve) => {
                const chunk64k = Buffer.alloc(65536, 0x61);
                const sock = net.connect(port, "127.0.0.1", () => {
                  sock.write(
                    `PUT /devices/${phone.id}/streams/${cmd.params.streamId} HTTP/1.1\r\n` +
                      `Host: 127.0.0.1:${port}\r\n` +
                      `x-api-key: ${phone.apiKey}\r\n` +
                      `Content-Type: application/octet-stream\r\n` +
                      `Transfer-Encoding: chunked\r\n\r\n` +
                      `${chunk64k.byteLength.toString(16)}\r\n`,
                  );
                  sock.write(chunk64k);
                  sock.write("\r\n");
                  setTimeout(() => {
                    sock.destroy();
                    resolve();
                  }, 40);
                });
              });
            } else if (p === "/sdcard/idem-pull.bin") {
              const payload = new Uint8Array([42, 43, 44]);
              const sha = createHash("sha256").update(payload).digest("hex");
              const putRes = await fetch(
                new URL(`devices/${phone.id}/streams/${cmd.params.streamId}`, f.server.url),
                {
                  method: "PUT",
                  headers: {
                    "x-api-key": phone.apiKey,
                    "Content-Type": "application/octet-stream",
                  },
                  body: payload,
                },
              );
              expect(putRes.status).toBe(200);
              await complete(cmd.id, {
                status: "succeeded",
                result: {
                  path: p,
                  streamId: cmd.params.streamId,
                  size: payload.byteLength,
                  sha256: sha,
                },
              });
            }
          } else if (cmd.type === "data.files.push") {
            handled.add(cmd.id);
            const p = cmd.params.path as string;
            (seenStreamIds[p] ??= []).push(cmd.params.streamId);
            const getRes = await fetch(
              new URL(`devices/${phone.id}/streams/${cmd.params.streamId}`, f.server.url),
              { headers: { "x-api-key": phone.apiKey } },
            );
            expect(getRes.status).toBe(200);
            const got = new Uint8Array(await getRes.arrayBuffer());
            const sha = createHash("sha256").update(got).digest("hex");
            await complete(cmd.id, {
              status: "succeeded",
              result: {
                path: p,
                streamId: cmd.params.streamId,
                size: got.byteLength,
                sha256: sha,
                mode: cmd.params.mode ?? "overwrite",
              },
            });
          } else if (cmd.type === "data.apps.install") {
            handled.add(cmd.id);
            (seenStreamIds["install"] ??= []).push(cmd.params.streamId);
            const getRes = await fetch(
              new URL(`devices/${phone.id}/streams/${cmd.params.streamId}`, f.server.url),
              { headers: { "x-api-key": phone.apiKey } },
            );
            expect(getRes.status).toBe(200);
            const got = new Uint8Array(await getRes.arrayBuffer());
            await complete(cmd.id, {
              status: "succeeded",
              result: {
                installed: true,
                packageName: "com.example.idem",
                streamId: cmd.params.streamId,
                bytes: got.byteLength,
              },
            });
          }
        }
        await new Promise((r) => setTimeout(r, 15));
      }
    } catch (err) {
      workerError = err;
    }
  })();
  // Stop worker BEFORE f.server stops in afterEach.
  cleanup.unshift(async () => {
    running = false;
    await worker.catch(() => {});
  });

  // (a) Missing sha256 or missing size in phone's succeeded result MUST fail and unlink --out!
  const missingShaOut = join(dir, "missing-sha.bin");
  const missingShaRes = await f.cli([
    "files", "pull", phone.id,
    "--path", "/sdcard/missing-sha.bin",
    "--out", missingShaOut,
  ]);
  expect(missingShaRes.code).toBe(1);
  expect(missingShaRes.stderr).toContain("missing valid 64-hex sha256");
  expect(await lstat(missingShaOut).then(() => true, () => false)).toBe(false);

  const missingSizeOut = join(dir, "missing-size.bin");
  const missingSizeRes = await f.cli([
    "files", "pull", phone.id,
    "--path", "/sdcard/missing-size.bin",
    "--out", missingSizeOut,
  ]);
  expect(missingSizeRes.code).toBe(1);
  expect(missingSizeRes.stderr).toContain("missing valid integer size");
  expect(await lstat(missingSizeOut).then(() => true, () => false)).toBe(false);

  // (b) 0-byte `files pull` & 0-byte `files push` succeed with empty SHA-256.
  const emptyPullOut = join(dir, "pulled-empty.bin");
  const emptyPullRes = await f.cli([
    "files", "pull", phone.id,
    "--path", "/sdcard/empty.bin",
    "--out", emptyPullOut,
  ]);
  expect(emptyPullRes.code).toBe(0);
  expect(emptyPullRes.json()).toMatchObject({
    type: "data.files.pull",
    status: "succeeded",
    bytes: 0,
    sha256: EMPTY_SHA256,
    outPath: emptyPullOut,
  });
  expect((await readFile(emptyPullOut)).byteLength).toBe(0);

  const emptyPushIn = join(dir, "push-empty.bin");
  await writeFile(emptyPushIn, new Uint8Array(0));
  const emptyPushRes = await f.cli([
    "files", "push", phone.id,
    "--in", emptyPushIn,
    "--path", "/sdcard/pushed-empty.bin",
  ]);
  expect(emptyPushRes.code).toBe(0);
  expect(emptyPushRes.json()).toMatchObject({
    type: "data.files.push",
    status: "succeeded",
    bytes: 0,
    result: {
      path: "/sdcard/pushed-empty.bin",
      size: 0,
      sha256: EMPTY_SHA256,
    },
  });

  // (c) Deterministic streamId when --idempotency-key is supplied across files pull, files push, and apps install.
  // Simulate a transient network failure on `GET /streams/` AFTER `POST /commands` queued `data.files.pull` on attempt 1,
  // then retry with the SAME `--idempotency-key pull-key-1`: attempt 2 MUST reuse the exact same deterministic streamId & commandId!
  const idemPullOut = join(dir, "idem-pull.bin");
  const failStreamOnceCode = await runCli(
    [
      "files", "pull", phone.id,
      "--path", "/sdcard/idem-pull.bin",
      "--out", idemPullOut,
      "--idempotency-key", "pull-key-1",
    ],
    {
      env: { SIMP_URL: f.server.url.href, SERVER_SECRET: secret },
      io: {
        out: () => {},
        err: () => {},
        errIsTTY: false,
        readStdin: async () => "",
      },
      fetch: (request) => {
        if (new URL(request.url).pathname.includes("/streams/")) {
          throw new Error("simulated client network blip before stream attach");
        }
        return fetch(request);
      },
    },
  );
  expect(failStreamOnceCode).toBe(1);
  expect(await lstat(idemPullOut).then(() => true, () => false)).toBe(false);

  holdIdempotentPull = false;
  const secondPullTry = await f.cli([
    "files", "pull", phone.id,
    "--path", "/sdcard/idem-pull.bin",
    "--out", idemPullOut,
    "--idempotency-key", "pull-key-1",
  ]);
  expect(secondPullTry.code).toBe(0);
  const expectedPullStreamId = createHash("sha256")
    .update("simp-stream:data.files.pull:pull-key-1")
    .digest("base64url")
    .slice(0, 32);
  expect(secondPullTry.json().streamId).toBe(expectedPullStreamId);
  expect(seenStreamIds["/sdcard/idem-pull.bin"]).toEqual([expectedPullStreamId]);
  expect(new Uint8Array(await readFile(idemPullOut))).toEqual(
    new Uint8Array([42, 43, 44]),
  );

  // Replaying `files pull` with an already-`succeeded` `--idempotency-key` fast-fails (< 200 ms)
  // without issuing any `/streams/` request and leaves no `--out` file on disk!
  const replayPullOut = join(dir, "idem-pull-replay.bin");
  const reqCountBeforeReplay = f.requests.length;
  const replayStart = Date.now();
  const replayPullTry = await f.cli([
    "files", "pull", phone.id,
    "--path", "/sdcard/idem-pull.bin",
    "--out", replayPullOut,
    "--idempotency-key", "pull-key-1",
  ]);
  const replayElapsed = Date.now() - replayStart;
  expect(replayPullTry.code).toBe(1);
  expect(replayElapsed).toBeLessThan(200);
  expect(replayPullTry.stderr).toContain("already succeeded");
  expect(replayPullTry.stderr).toContain("pull-key-1");
  expect(replayPullTry.stderr).toContain("ephemeral stream bytes were already consumed");
  expect(replayPullTry.stderr).toContain("--idempotency-key");
  expect(
    f.requests
      .slice(reqCountBeforeReplay)
      .some((r) => r.includes("/streams/")),
  ).toBe(false);
  expect(await lstat(replayPullOut).then(() => true, () => false)).toBe(false);

  // `files push` and `apps install` with explicit --idempotency-key derive deterministic streamId and replay idempotently without 409!
  const nonEmptyIn = join(dir, "idem-upload.bin");
  await writeFile(nonEmptyIn, new Uint8Array([10, 20, 30, 40]));
  const push1 = await f.cli([
    "files", "push", phone.id,
    "--in", nonEmptyIn,
    "--path", "/sdcard/idem-push.bin",
    "--idempotency-key", "push-key-1",
  ]);
  expect(push1.code).toBe(0);
  const expectedPushStreamId = createHash("sha256")
    .update("simp-stream:data.files.push:push-key-1")
    .digest("base64url")
    .slice(0, 32);
  expect(push1.json().streamId).toBe(expectedPushStreamId);

  const push2 = await f.cli([
    "files", "push", phone.id,
    "--in", nonEmptyIn,
    "--path", "/sdcard/idem-push.bin",
    "--idempotency-key", "push-key-1",
  ]);
  expect(push2.code).toBe(0);
  expect(push2.json().commandId).toBe(push1.json().commandId);
  expect(push2.json().streamId).toBe(expectedPushStreamId);

  const apkFile = join(dir, "idem.apk");
  await writeFile(apkFile, new Uint8Array([0x50, 0x4b, 0x03, 0x04, 1, 2, 3]));
  const install1 = await f.cli([
    "apps", "install", phone.id,
    "--apk", apkFile,
    "--idempotency-key", "install-key-1",
  ]);
  expect(install1.code).toBe(0);
  const expectedInstallStreamId = createHash("sha256")
    .update("simp-stream:data.apps.install:install-key-1")
    .digest("base64url")
    .slice(0, 32);
  expect(install1.json().streamId).toBe(expectedInstallStreamId);

  const install2 = await f.cli([
    "apps", "install", phone.id,
    "--apk", apkFile,
    "--idempotency-key", "install-key-1",
  ]);
  expect(install2.code).toBe(0);
  expect(install2.json().commandId).toBe(install1.json().commandId);
  expect(install2.json().streamId).toBe(expectedInstallStreamId);

  // `files push` succeeds cleanly when phone GET acts like Android OkHttp FixedLengthSource (closing TCP socket right after byte N).
  const fixedPushPayload = new Uint8Array(140 * 1024 + 29);
  for (let i = 0; i < fixedPushPayload.byteLength; i++) {
    fixedPushPayload[i] = (i * 67 + 11) & 0xff;
  }
  const fixedPushSha = createHash("sha256").update(fixedPushPayload).digest("hex");
  const fixedPushIn = join(dir, "okhttp-fixed-push.bin");
  await writeFile(fixedPushIn, fixedPushPayload);
  const fixedPushRes = await f.cli([
    "files", "push", phone.id,
    "--in", fixedPushIn,
    "--path", "/sdcard/okhttp-fixed-push.bin",
  ]);
  expect(fixedPushRes.code).toBe(0);
  expect(fixedPushRes.json()).toMatchObject({
    type: "data.files.push",
    status: "succeeded",
    bytes: fixedPushPayload.byteLength,
    result: {
      path: "/sdcard/okhttp-fixed-push.bin",
      size: fixedPushPayload.byteLength,
      sha256: fixedPushSha,
    },
  });

  // (d) Warm HTTP/1.1 keep-alive truncated `files pull` (using real default createClient transport, PUT aborts after 64 KiB)
  // fails cleanly, never splices 409 JSON bytes, and unlinks --out!
  const warmTruncOut = join(dir, "warm-trunc.bin");
  const realErr: string[] = [];
  const warmTruncCode = await runCli(
    [
      "files", "pull", phone.id,
      "--path", "/sdcard/warm-trunc.bin",
      "--out", warmTruncOut,
    ],
    {
      env: { SIMP_URL: f.server.url.href, SERVER_SECRET: secret },
      io: {
        out: () => {},
        err: (t) => realErr.push(t),
        errIsTTY: false,
        readStdin: async () => "",
      },
    },
  );
  running = false;
  await worker;
  expect(workerError).toBeUndefined();
  expect(warmTruncCode).toBe(1);
  expect(await lstat(warmTruncOut).then(() => true, () => false)).toBe(false);
});

test("CLI Round 2 hardening: readAttachment stat guards, [bracket] filenames, DEFAULT_SIM_NUMBER 1..8, upfront get_media --out checks, schema alignments, stream timeouts, independent budgetMs timers, and screen_record abnormal WS close", async () => {
  const f = await setup();
  const phone = await f.enrollPhone(["sms", "screen", "data"]);
  const dir = await mkdtemp(join(tmpdir(), "simp-cli-r2-"));
  cleanup.push(() => rm(dir, { recursive: true, force: true }));

  // 1. DEFAULT_SIM_NUMBER > 8 rejected with exit code 2 before any request.
  const beforeReqs = f.requests.length;
  const badSim9 = await f.cli(["health"], { env: { DEFAULT_SIM_NUMBER: "9" } });
  expect(badSim9.code).toBe(2);
  expect(badSim9.stderr).toContain("DEFAULT_SIM_NUMBER must be a positive integer");
  expect(f.requests.length).toBe(beforeReqs);

  // 2. readAttachment stat() rejects directory, 0-byte empty file, and > MAX_MMS_BYTES file before sending HTTP request.
  const emptyPng = join(dir, "empty.png");
  await writeFile(emptyPng, new Uint8Array(0));
  const emptyRes = await f.cli(["sms", "send", phone.id, "--recipients", "+48123456789", "--attach", emptyPng]);
  expect(emptyRes.code).toBe(1);
  expect(emptyRes.stderr).toContain("file is empty");

  const hugePng = join(dir, "huge.png");
  await writeFile(hugePng, new Uint8Array(MAX_MMS_BYTES + 1));
  const hugeRes = await f.cli(["sms", "send", phone.id, "--recipients", "+48123456789", "--attach", hugePng]);
  expect(hugeRes.code).toBe(1);
  expect(hugeRes.stderr).toContain("MMS limit");

  const dirWithExt = join(dir, "folder.png");
  await (await import("node:fs/promises")).mkdir(dirWithExt);
  const dirRes = await f.cli(["sms", "send", phone.id, "--recipients", "+48123456789", "--attach", dirWithExt]);
  expect(dirRes.code).toBe(1);
  expect(dirRes.stderr).toContain("not a regular file");
  expect(f.requests.length).toBe(beforeReqs);

  // 3. String-array flag starting with `[` (e.g. `--attach "[2026]-img.png"`) falls back to literal path,
  //    AND `--metadata` is accepted on `sms send` and `sms send-bulk`!
  const bracketFile = join(dir, "sub");
  await (await import("node:fs/promises")).mkdir(bracketFile);
  // Test relative/literal bracket filename via cwd-independent path AND direct literal `[2026]-missing.png` parse (not UsageError 2!).
  const literalBracketMissing = await f.cli([
    "sms", "send", phone.id,
    "--recipients", "+48123456789",
    "--attach", "[2026]-nonexistent-img.png",
  ]);
  // Exit code 1 (readAttachment ENOENT) instead of exit code 2 ("--attach expects JSON") proves parseArgs parsed literal string!
  expect(literalBracketMissing.code).toBe(1);
  expect(literalBracketMissing.stderr).toContain("[2026]-nonexistent-img.png");

  const validPng = join(dir, "ok.png");
  await writeFile(validPng, new Uint8Array([1, 2, 3, 4]));
  const sentWithMeta = await f.cli([
    "sms", "send", phone.id,
    "--recipients", "+48123456789",
    "--message", "with meta",
    "--attach", validPng,
    "--metadata", JSON.stringify({ ticketId: "T-42" }),
  ]);
  expect(sentWithMeta.code).toBe(0);
  const sentMsg = (await f.cli(["sms", "get", phone.id, sentWithMeta.json().smsIds[0]])).json();
  expect(sentMsg.metadata).toEqual({ ticketId: "T-42" });
  const mediaId = sentMsg.attachments[0].id;

  const bulkWithMeta = await f.cli([
    "sms", "send-bulk", phone.id,
    "--messages", JSON.stringify([
      { message: "bulk hi", recipients: ["+48123456789"], metadata: { job: "J-1" } },
    ]),
  ]);
  expect(bulkWithMeta.code).toBe(0);

  // 4. `sms media --out` checks missing parent directory and existing target BEFORE fetching media over HTTP!
  const reqCountBeforeMedia = f.requests.length;
  const missingParentMedia = await f.cli([
    "sms", "media", phone.id, mediaId,
    "--out", join(dir, "no-such-dir", "out.png"),
  ]);
  expect(missingParentMedia.code).toBe(1);
  expect(missingParentMedia.stderr).toContain("parent directory does not exist");

  const existingMediaTarget = join(dir, "already.png");
  await writeFile(existingMediaTarget, "keep");
  const existingMediaRes = await f.cli([
    "sms", "media", phone.id, mediaId,
    "--out", existingMediaTarget,
  ]);
  expect(existingMediaRes.code).toBe(1);
  expect(existingMediaRes.stderr).toContain("file already exists");
  expect(f.requests.length).toBe(reqCountBeforeMedia);

  // 5. `devices update --fcm-token null` clears fcmToken, and `webhooks create`/`update` accept short 1..15 char signingSecret.
  const clearedTok = await f.cli(["devices", "update", phone.id, "--fcm-token", "null"]);
  expect(clearedTok.code).toBe(0);
  expect(clearedTok.json().fcmToken).toBeNull();
  await f.cli(["devices", "update", phone.id, "--fcm-token", "restored-tok"]);

  const shortHook = await f.cli([
    "webhooks", "create",
    "--delivery-url", "https://example.com/short",
    "--signing-secret", "short-sec",
    "--events", "message.sent",
  ]);
  expect(shortHook.code).toBe(0);
  const shortUpdate = await f.cli([
    "webhooks", "update", shortHook.json().id,
    "--signing-secret", "s2",
  ]);
  expect(shortUpdate.code).toBe(0);

  // 6. `createClient` getStream & putStream enforce connect/header timeoutMs when `signal` is omitted.
  const hangingClient = createClient({
    url: "http://127.0.0.1:3000",
    secret,
    timeoutMs: 80,
    fetch: (req) =>
      new Promise<Response>((_resolve, reject) => {
        req.signal.addEventListener("abort", () => {
          reject(req.signal.reason ?? new Error("aborted"));
        });
      }),
  });
  await expect(hangingClient.getStream("devices/d/streams/strm_0123456789abcdef")).rejects.toThrow(
    "no answer within",
  );
  await expect(
    hangingClient.putStream(
      "devices/d/streams/strm_0123456789abcdef",
      new Uint8Array([1, 2, 3]),
    ),
  ).rejects.toThrow("no answer within");

  // 7. Independent deadline timer in `files push` and `files pull` aborts promptly at waitMs even when GET /commands/:id hangs!
  const makeHangingPollClient = () =>
    createClient({
      url: "http://127.0.0.1:3000",
      secret,
      fetch: (req) => {
        const u = new URL(req.url);
        if (req.method === "POST" && u.pathname.endsWith("/commands")) {
          return Response.json(
            {
              data: {
                id: crypto.randomUUID(),
                type: "data.files.pull",
                status: "pending",
              },
            },
            { status: 202 },
          );
        }
        // Hang both GET /commands/:id and /streams/:sid until req.signal aborts!
        return new Promise<Response>((_resolve, reject) => {
          req.signal.addEventListener("abort", () => {
            reject(req.signal.reason ?? new Error("aborted"));
          });
        });
      },
    });

  const pullCmd = commands.find((c) => c.tool === "files_pull")!;
  const pushCmd = commands.find((c) => c.tool === "files_push")!;
  const timedPullOut = join(dir, "timed-pull.bin");
  const tPull = Date.now();
  await expect(
    pullCmd.run(
      { client: makeHangingPollClient() },
      { deviceId: phone.id, path: "/sdcard/a.bin", out: timedPullOut, waitMs: 120 },
    ),
  ).rejects.toThrow("timed out after 120 ms");
  expect(Date.now() - tPull).toBeLessThan(1000);

  const tPush = Date.now();
  await expect(
    pushCmd.run(
      { client: makeHangingPollClient() },
      { deviceId: phone.id, in: validPng, path: "/sdcard/b.bin", waitMs: 120 },
    ),
  ).rejects.toThrow("timed out after 120 ms");
  expect(Date.now() - tPush).toBeLessThan(1000);

  // 8. `screen record` fails (exit 1) and unlinks `--out` if session fails ("Screen session failed") after 1 keyframe!
  const sampleStream = new Uint8Array(
    await readFile(
      new URL("../../sdk/js/tests/fixtures/scrcpy-v3.3.3-sample.bin", import.meta.url),
    ),
  );
  let watchFail = true;
  const failWorker = (async () => {
    const seen = new Set<string>();
    while (watchFail) {
      const res = await fetch(new URL(`devices/${phone.id}/commands`, f.server.url), {
        headers: { "x-api-key": phone.apiKey },
      });
      const body = (await res.json()) as { data: Array<{ payload: string }> };
      for (const item of body.data) {
        const cmd = JSON.parse(Buffer.from(item.payload, "base64url").toString("utf8"));
        if (seen.has(cmd.id)) continue;
        seen.add(cmd.id);
        if (cmd.type === "screen.start") {
          await fetch(new URL(`devices/${phone.id}/results`, f.server.url), {
            method: "POST",
            headers: { "Content-Type": "application/json", "x-api-key": phone.apiKey },
            body: JSON.stringify({
              commandId: cmd.id,
              status: "succeeded",
              result: { sessionId: cmd.params.sessionId },
            }),
          });
          const wsUrl = new URL(
            `devices/${phone.id}/screen/${cmd.params.sessionId}`,
            f.server.url,
          )
            .toString()
            .replace(/^http/, "ws");
          const devWs = new WebSocket(wsUrl, {
            headers: { "x-api-key": phone.apiKey },
          } as any);
          await new Promise<void>((resolveOpen, rejectOpen) => {
            devWs.onopen = () => resolveOpen();
            devWs.onerror = () => rejectOpen(new Error("devWs failed"));
          });
          const oneFrame = sampleStream.subarray(0, 11955);
          const framed = new Uint8Array(1 + oneFrame.byteLength);
          framed[0] = 0x01;
          framed.set(oneFrame, 1);
          devWs.send(framed);
          await new Promise((r) => setTimeout(r, 35));
          // Emit screen.session state="failed" -> gateway closes WS with 1000 "Screen session failed"!
          await fetch(new URL(`devices/${phone.id}/events`, f.server.url), {
            method: "POST",
            headers: { "Content-Type": "application/json", "x-api-key": phone.apiKey },
            body: JSON.stringify({
              id: crypto.randomUUID(),
              type: "screen.session",
              data: { sessionId: cmd.params.sessionId, state: "failed", reason: "Codec crashed" },
            }),
          });
          return;
        }
      }
      await new Promise((r) => setTimeout(r, 15));
    }
  })();
  cleanup.push(async () => {
    watchFail = false;
    await failWorker.catch(() => {});
  });

  const failedRecOut = join(dir, "failed-session.h264");
  const failedRecRes = await f.cli([
    "screen", "record", phone.id,
    "--out", failedRecOut,
    "--duration-ms", "5000",
  ]);
  watchFail = false;
  await failWorker;
  expect(failedRecRes.code).toBe(1);
  expect(await lstat(failedRecOut).then(() => true, () => false)).toBe(false);
});

test("files pull, files push, and apps install with waitMs: 280_000 forward ttlMs: 295_000 and survive past 120s without expiring", async () => {
  const dir = await mkdtemp(join(tmpdir(), "simp-cli-ttl-"));
  cleanup.push(() => rm(dir, { recursive: true, force: true }));

  const pg = new PGlite({ extensions: { pgcrypto } });
  await pg.exec(
    await Bun.file(new URL("../../sdk/js/schema.sql", import.meta.url)).text(),
  );
  const db = drizzle(pg);
  const stores = createStores(db);
  let clockNow = 1_000_000;
  const gateway = createGateway({
    stores,
    state: createStateStore(db),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  (gateway.control as unknown as { now: () => number }).now = () => clockNow;
  gateway.control.onQueued = async () => {};
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch: gateway.fetch,
    websocket: gateway.websocket,
  });
  cleanup.push(async () => {
    gateway.stop();
    void server.stop(true);
    await pg.close();
  });

  const postedCommands: Array<Record<string, any>> = [];
  const cli = async (args: string[]) => {
    const out: string[] = [];
    const err: string[] = [];
    const code = await runCli(args, {
      env: { SIMP_URL: server.url.href, SERVER_SECRET: secret },
      io: {
        out: (t) => out.push(t),
        err: (t) => err.push(t),
        errIsTTY: false,
        readStdin: async () => "",
      },
      fetch: async (request) => {
        const u = new URL(request.url);
        if (request.method === "POST" && u.pathname.endsWith("/commands")) {
          postedCommands.push(
            (await request.clone().json()) as Record<string, any>,
          );
        }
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

  const enrollToken = (await cli(["enroll", "--scopes", "data"])).json().token as string;
  const regRes = await fetch(new URL("devices", server.url), {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "x-enrollment-token": enrollToken,
    },
    body: JSON.stringify({ fcmToken: "fake-ttl-tok" }),
  });
  const phone = ((await regRes.json()) as any).data as {
    id: string;
    apiKey: string;
  };

  const pushPayload = new Uint8Array([10, 20, 30, 40, 50]);
  const localPushFile = join(dir, "upload.bin");
  await writeFile(localPushFile, pushPayload);

  const apkPayload = new Uint8Array([0x50, 0x4b, 0x03, 0x04, 1, 2, 3, 4]);
  const localApkFile = join(dir, "app.apk");
  await writeFile(localApkFile, apkPayload);

  const pullPayload = new Uint8Array([99, 98, 97, 96, 95, 94]);
  const pullSha = createHash("sha256").update(pullPayload).digest("hex");
  const localPullOut = join(dir, "pulled.bin");

  // Background simulated phone worker: advances gateway clock by +200_000 ms (> 120_000 ms default TTL!)
  // BEFORE fetching pending commands, streaming bytes, and posting command results!
  let workerRunning = true;
  const handled = new Set<string>();
  const phoneWorker = (async () => {
    while (workerRunning) {
      const pendingRes = await fetch(
        new URL(`devices/${phone.id}/commands`, server.url),
        { headers: { "x-api-key": phone.apiKey } },
      );
      const pendingBody = (await pendingRes.json()) as {
        data: Array<{ payload: string }>;
      };
      for (const entry of pendingBody.data) {
        const cmd = JSON.parse(
          Buffer.from(entry.payload, "base64url").toString("utf8"),
        ) as Record<string, any>;
        if (handled.has(cmd.id)) continue;
        handled.add(cmd.id);

        // Advance logical clock by 200 seconds (> 120s default TTL, < 295s requested TTL)!
        clockNow = cmd.createdAt + 200_000;

        // Re-poll GET /devices/:id/commands at t + 200s to prove the command did NOT expire at 120s!
        const checkAfter200s = (await (
          await fetch(new URL(`devices/${phone.id}/commands`, server.url), {
            headers: { "x-api-key": phone.apiKey },
          })
        ).json()) as { data: Array<{ payload: string }> };
        const stillPending = checkAfter200s.data.some((d) => {
          const decoded = JSON.parse(
            Buffer.from(d.payload, "base64url").toString("utf8"),
          );
          return decoded.id === cmd.id;
        });
        if (!stillPending) {
          throw new Error(`Command ${cmd.id} (${cmd.type}) expired prematurely at +200s!`);
        }

        if (cmd.type === "data.files.pull") {
          const putRes = await fetch(
            new URL(
              `devices/${phone.id}/streams/${cmd.params.streamId}`,
              server.url,
            ),
            {
              method: "PUT",
              headers: {
                "x-api-key": phone.apiKey,
                "Content-Type": "application/octet-stream",
                "Content-Length": String(pullPayload.byteLength),
              },
              body: pullPayload,
            },
          );
          expect(putRes.status).toBe(200);
          const doneRes = await fetch(
            new URL(`devices/${phone.id}/results`, server.url),
            {
              method: "POST",
              headers: {
                "Content-Type": "application/json",
                "x-api-key": phone.apiKey,
              },
              body: JSON.stringify({
                commandId: cmd.id,
                status: "succeeded",
                result: {
                  path: cmd.params.path,
                  size: pullPayload.byteLength,
                  sha256: pullSha,
                },
              }),
            },
          );
          expect(doneRes.status).toBe(200);
        } else if (
          cmd.type === "data.files.push" ||
          cmd.type === "data.apps.install"
        ) {
          const getRes = await fetch(
            new URL(
              `devices/${phone.id}/streams/${cmd.params.streamId}`,
              server.url,
            ),
            {
              method: "GET",
              headers: { "x-api-key": phone.apiKey },
            },
          );
          expect(getRes.status).toBe(200);
          const received = new Uint8Array(await getRes.arrayBuffer());
          const doneRes = await fetch(
            new URL(`devices/${phone.id}/results`, server.url),
            {
              method: "POST",
              headers: {
                "Content-Type": "application/json",
                "x-api-key": phone.apiKey,
              },
              body: JSON.stringify({
                commandId: cmd.id,
                status: "succeeded",
                result:
                  cmd.type === "data.files.push"
                    ? {
                        path: cmd.params.path,
                        bytes: received.byteLength,
                        sha256: createHash("sha256")
                          .update(received)
                          .digest("hex"),
                      }
                    : { packageName: "com.example.demo" },
              }),
            },
          );
          expect(doneRes.status).toBe(200);
        } else if (cmd.type === "data.apps.list") {
          await fetch(new URL(`devices/${phone.id}/results`, server.url), {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              "x-api-key": phone.apiKey,
            },
            body: JSON.stringify({
              commandId: cmd.id,
              status: "succeeded",
              result: { apps: [], total: 0 },
            }),
          });
        }
      }
      await new Promise((r) => setTimeout(r, 15));
    }
  })();
  cleanup.push(async () => {
    workerRunning = false;
    await phoneWorker.catch(() => {});
  });

  // 1. files pull with --wait-ms 280000 -> sends ttlMs: 295000 and succeeds at t + 200s!
  const pullRes = await cli([
    "files",
    "pull",
    phone.id,
    "--path",
    "/sdcard/big.bin",
    "--out",
    localPullOut,
    "--wait-ms",
    "280000",
  ]);
  expect(pullRes.code).toBe(0);
  expect(pullRes.json()).toMatchObject({
    type: "data.files.pull",
    status: "succeeded",
    bytes: pullPayload.byteLength,
    sha256: pullSha,
  });

  // 2. files push with --wait-ms 280000 -> sends ttlMs: 295000 and succeeds at t + 200s!
  const pushRes = await cli([
    "files",
    "push",
    phone.id,
    "--in",
    localPushFile,
    "--path",
    "/sdcard/upload.bin",
    "--wait-ms",
    "280000",
  ]);
  expect(pushRes.code).toBe(0);
  expect(pushRes.json()).toMatchObject({
    type: "data.files.push",
    status: "succeeded",
    bytes: pushPayload.byteLength,
  });

  // 3. apps install with --wait-ms 280000 -> sends ttlMs: 295000 and succeeds at t + 200s!
  const installRes = await cli([
    "apps",
    "install",
    phone.id,
    "--apk",
    localApkFile,
    "--wait-ms",
    "280000",
  ]);
  expect(installRes.code).toBe(0);
  expect(installRes.json()).toMatchObject({
    type: "data.apps.install",
    status: "succeeded",
    bytes: apkPayload.byteLength,
  });

  // 4. dataCommand (apps list) with --wait-ms 300000 clamps ttlMs to 300000 (max gateway TTL), and default waitMs omits ttlMs.
  const listMaxWait = await cli([
    "apps",
    "list",
    phone.id,
    "--wait-ms",
    "300000",
  ]);
  expect(listMaxWait.code).toBe(0);

  workerRunning = false;
  await phoneWorker;

  const listDefault = await cli(["apps", "list", phone.id]);
  expect(listDefault.code).toBe(0);

  expect(postedCommands.map((c) => [c.type, c.ttlMs])).toEqual([
    ["data.files.pull", 295_000],
    ["data.files.push", 295_000],
    ["data.apps.install", 295_000],
    ["data.apps.list", 300_000],
    ["data.apps.list", undefined],
  ]);
});

test("sms unseal queues and polls outgoing rate-limit overrides and rejects invalid combinations", async () => {
  const { cli, enrollPhone, server } = await setup();
  const phone = await enrollPhone(["sms"]);

  // 1. Default unseal without --wait-ms returns queued commandId immediately.
  const queued = await cli(["sms", "unseal", phone.id, "--idempotency-key", "unseal-cli-1"]);
  expect(queued.code).toBe(0);
  const { commandId, status } = queued.json();
  expect(status).toBe("pending");

  // Complete it as the phone over HTTP and verify --wait-ms replay returns result.
  const doneRes = await fetch(new URL(`devices/${phone.id}/results`, server.url), {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "x-api-key": phone.apiKey,
    },
    body: JSON.stringify({
      commandId,
      status: "succeeded",
      result: {
        unsealed: true,
        maxCount: 999999,
        intervalMs: 1,
        rebootRequired: true,
        rebootScheduled: false,
      },
    }),
  });
  expect(doneRes.status).toBe(200);

  const replayed = await cli([
    "sms",
    "unseal",
    phone.id,
    "--wait-ms",
    "1000",
    "--idempotency-key",
    "unseal-cli-1",
  ]);
  expect(replayed.code).toBe(0);
  expect(replayed.json()).toMatchObject({
    commandId,
    type: "sms.unseal",
    status: "succeeded",
    result: {
      unsealed: true,
      maxCount: 999999,
      intervalMs: 1,
      rebootRequired: true,
      rebootScheduled: false,
    },
  });

  // 2. Restore stock defaults (--no-enabled) succeeds; combining --no-enabled with --max-count fails 400.
  const restore = await cli([
    "sms",
    "unseal",
    phone.id,
    "--no-enabled",
    "--idempotency-key",
    "restore-1",
  ]);
  expect(restore.code).toBe(0);

  const bad = await cli([
    "sms",
    "unseal",
    phone.id,
    "--no-enabled",
    "--max-count",
    "500",
  ]);
  expect(bad.code).not.toBe(0);
});
