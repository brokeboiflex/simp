// simp-mcp is a wrapper over the simp CLI: its tools must be exactly the CLI
// commands, reach the gateway the same way, and return what the CLI prints.
import { afterEach, expect, test } from "bun:test";
import { createHash } from "node:crypto";
import { mkdtemp, readFile, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { commands, createClient, runCli } from "@anytech/simp-cli";
import { createGateway, serveBun } from "@anytech/simp-server";
import {
  HttpError,
  type NewWebhookSubscription,
  type Stores,
  type WebhookStore,
  type WebhookSubscription,
} from "@brokeboiflex/simp";
import { FieldValue, Timestamp } from "firebase-admin/firestore";
import { createDeviceStore } from "../src/firestore/device-store";
import { createSmsStore } from "../src/firestore/sms-store";
import { createStateStore } from "../src/firestore/state-store";
import { createWebhookStore } from "../src/firestore/webhook-store";
import { buildServer } from "../src/server";
import { devicesFixture, memoryState } from "../../sdk/js/tests/fixtures";

const secret = "mcp-test-secret";
const cleanup: Array<() => Promise<void>> = [];
afterEach(async () => {
  for (const fn of cleanup.splice(0)) await fn();
});

async function setup() {
  const f = devicesFixture();
  const subs = new Map<string, WebhookSubscription>();
  const webhooks = {
    createSubscription: async (input: NewWebhookSubscription) => {
      const now = new Date();
      const sub: WebhookSubscription = {
        id: crypto.randomUUID(),
        isActive: input.isActive ?? true,
        events: input.events,
        deliveryUrl: input.deliveryUrl,
        signingSecret: input.signingSecret,
        successfulDeliveryCount: 0,
        deliveryFailureCount: 0,
        deliveryAttemptCount: 0,
        lastDeliveryAttemptAt: null,
        lastDeliverySuccessAt: null,
        lastDeliveryFailureAt: null,
        createdAt: now,
        updatedAt: now,
      };
      subs.set(sub.id, sub);
      return sub;
    },
    listSubscriptions: async () => [...subs.values()],
    getSubscription: async (id: string) => subs.get(id) ?? null,
    updateSubscription: async (id: string, input: Partial<WebhookSubscription>) => {
      const sub = subs.get(id);
      if (!sub) return null;
      Object.assign(sub, input, { updatedAt: new Date() });
      return sub;
    },
    listActiveSubscriptionsForEvent: async (event: string) =>
      [...subs.values()].filter((s) => s.isActive && s.events.includes(event)),
    incrementSubscriptionDeliveryStats: async () => {},
    createNotification: async (input: any) => ({ id: crypto.randomUUID(), ...input }),
    listNotifications: async () => ({ meta: { page: 1, limit: 50, total: 0, totalPages: 0 }, data: [] }),
    listDueNotifications: async () => [],
    updateNotification: async () => {},
  } as unknown as WebhookStore;
  const gateway = createGateway({
    stores: { devices: f.devices, webhooks } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  gateway.control.onQueued = async () => {};
  const http = await serveBun(gateway, {
    hostname: "127.0.0.1",
    port: 0,
    maxBodyBytes: 536_870_912,
  });
  // The same in-process transport bin/simp-mcp.ts uses for its embedded gateway.
  const server = buildServer({
    client: createClient({
      url: http.url.href,
      secret,
      fetch: (r) => http.fetch(r),
    }),
  });
  const mcp = new Client({ name: "test", version: "0" });
  const [clientSide, serverSide] = InMemoryTransport.createLinkedPair();
  await Promise.all([server.connect(serverSide), mcp.connect(clientSide)]);
  cleanup.push(async () => {
    await mcp.close();
    gateway.stop();
    await http.stop(true);
  });
  const cli = async (args: string[]) => {
    const out: string[] = [];
    await runCli(args, {
      env: { SIMP_URL: http.url.href, SERVER_SECRET: secret },
      io: { out: (t) => out.push(t), err: () => {} },
    });
    return out.join("\n");
  };
  const call = async (name: string, args: Record<string, unknown>) => {
    const result: any = await mcp.callTool({ name, arguments: args });
    return {
      isError: result.isError === true,
      text: result.content[0].text as string,
    };
  };
  return { ...f, gateway, http, mcp, cli, call };
}

test("tools are exactly the CLI commands, keeping the earlier tool names", async () => {
  const f = await setup();
  const { tools } = await f.mcp.listTools();
  expect(tools).toHaveLength(67);
  expect(tools.map((t) => t.name).sort()).toEqual(
    commands.map((c) => c.tool).sort(),
  );
  // simp-mcp/README.md's tool table before the CLI; voice_command became voice_<type>.
  const earlier = [
    "create_enrollment",
    "device_capabilities",
    "set_device_scopes",
    "command_result",
    "device_events",
    "register_device",
    "list_devices",
    "get_device",
    "update_device",
    "send_sms",
    "send_bulk_sms",
    "receive_sms",
    "update_sms_status",
    "list_messages",
    "list_received_sms",
    "get_message",
    "get_sms_batch",
    "create_webhook",
    "list_webhooks",
    "get_webhook",
    "update_webhook",
    "list_notifications",
    "get_stats",
  ];
  const names = tools.map((t) => t.name);
  for (const name of [
    ...earlier,
    "sms_unseal",
    "voice_preflight",
    "voice_configure",
    "voice_dial",
    "voice_answer",
    "voice_hangup",
    "voice_dtmf",
    "notifications_list",
    "notifications_dismiss",
    "notifications_action",
    "notifications_configure",
    "signals_status",
    "signals_call_log",
    "signals_sms_log",
    "ui_tree",
    "ui_find",
    "ui_tap",
    "ui_type",
    "ui_scroll",
    "ui_gesture",
    "ui_global",
    "ui_wait",
    "ui_screenshot",
    "ui_service",
    "screen_start",
    "screen_stop",
    "screen_record",
    "contacts_list",
    "contacts_upsert",
    "contacts_delete",
    "clipboard_get",
    "clipboard_set",
    "files_list",
    "files_stat",
    "files_mkdir",
    "files_delete",
    "files_pull",
    "files_push",
    "apps_list",
    "apps_launch",
    "apps_install",
    "apps_uninstall",
  ])
    expect(names).toContain(name);
  const send = tools.find((t) => t.name === "send_sms")!;
  // An MMS may have no text (spec/schemas/send-sms-input.json).
  expect(send.inputSchema.required).toEqual(["deviceId", "recipients"]);
  expect(Object.keys(send.inputSchema.properties ?? {})).toEqual(
    expect.arrayContaining(["message", "subject", "attachments", "attach"]),
  );
});

test("a tool returns the same JSON the CLI prints", async () => {
  const f = await setup();
  await f.gateway.control.grant(f.id, ["sms", "voice"]);
  const tool = await f.call("device_capabilities", { deviceId: f.id });
  expect(tool.isError).toBe(false);
  expect(tool.text).toBe(await f.cli(["devices", "capabilities", f.id]));
  expect(JSON.parse(tool.text).grants).toEqual(["sms", "voice"]);

  const queued = await f.call("voice_preflight", {
    deviceId: f.id,
    idempotencyKey: "pre-1",
  });
  const { commandId } = JSON.parse(queued.text);
  expect(
    (await f.call("command_result", { deviceId: f.id, commandId })).text,
  ).toBe(await f.cli(["commands", "get", f.id, commandId]));

  const unsealTool = await f.call("sms_unseal", {
    deviceId: f.id,
    enabled: true,
    maxCount: 999999,
    intervalMs: 1,
    idempotencyKey: "unseal-parity-1",
  });
  expect(unsealTool.isError).toBe(false);
  expect(unsealTool.text).toBe(
    await f.cli([
      "sms",
      "unseal",
      f.id,
      "--enabled",
      "--max-count",
      "999999",
      "--interval-ms",
      "1",
      "--idempotency-key",
      "unseal-parity-1",
    ]),
  );
  const badUnseal = await f.call("sms_unseal", {
    deviceId: f.id,
    enabled: false,
    maxCount: 500,
    idempotencyKey: "unseal-bad-1",
  });
  expect(badUnseal).toEqual({
    isError: true,
    text: "HTTP 400: maxCount and intervalMs must be omitted when enabled is false",
  });
});

test("gateway and schema rejections come back as tool errors", async () => {
  const f = await setup();
  await f.gateway.control.grant(f.id, ["voice"]);
  const dial = await f.call("voice_dial", {
    deviceId: f.id,
    number: "112",
    mode: "sip",
    idempotencyKey: "k",
  });
  expect(dial).toEqual({
    isError: true,
    text: "HTTP 400: Use an international phone number",
  });
  expect((await f.call("get_device", { deviceId: "not-a-uuid" })).isError).toBe(
    true,
  );
  // Tool schemas are strict: a misspelled argument is an error, not dropped.
  const typo = await f.call("device_capabilities", { deviceId: f.id, device_id: f.id });
  expect(typo.isError).toBe(true);
  expect(typo.text).toContain("device_id");
});

test("a host that is not a SIMP API yields a tool error, not a protocol error", async () => {
  const server = buildServer({ client: createClient({ url: "http://gw.invalid/wrong-prefix/", secret,
    fetch: async () => new Response("<html>app</html>", { headers: { "Content-Type": "text/html" } }) }) });
  const mcp = new Client({ name: "test", version: "0" });
  const [clientSide, serverSide] = InMemoryTransport.createLinkedPair();
  await Promise.all([server.connect(serverSide), mcp.connect(clientSide)]);
  cleanup.push(async () => { await mcp.close(); });
  const result: any = await mcp.callTool({ name: "get_stats", arguments: {} });
  expect(result.isError).toBe(true);
  expect(result.content[0].text).toContain("is not a SIMP API response");
});

test("notifications, signals, and filtered device_events tools match CLI output", async () => {
  const f = await setup();
  const scoped = await f.call("set_device_scopes", {
    deviceId: f.id,
    scopes: ["sms", "voice", "notifications", "signals"],
  });
  expect(scoped.isError).toBe(false);
  expect(JSON.parse(scoped.text)).toEqual({
    grants: ["sms", "voice", "notifications", "signals"],
  });

  // Each Phase 2 tool returns the same JSON as the matching CLI command (reusing idempotencyKey checks exact payload parity).
  const cases: Array<[string, Record<string, unknown>, string[]]> = [
    [
      "notifications_list",
      { deviceId: f.id, packageName: "com.example.chat", includeOngoing: true, limit: 10, idempotencyKey: "mcp-nl-1" },
      ["notifications", "list", f.id, "--package-name", "com.example.chat", "--include-ongoing", "--limit", "10", "--idempotency-key", "mcp-nl-1"],
    ],
    [
      "notifications_dismiss",
      { deviceId: f.id, key: "0|com.example.chat|1|null|10001", idempotencyKey: "mcp-nd-1" },
      ["notifications", "dismiss", f.id, "--key", "0|com.example.chat|1|null|10001", "--idempotency-key", "mcp-nd-1"],
    ],
    [
      "notifications_action",
      { deviceId: f.id, key: "0|com.example.chat|1|null|10001", actionIndex: 0, idempotencyKey: "mcp-na-btn" },
      ["notifications", "action", f.id, "--key", "0|com.example.chat|1|null|10001", "--action-index", "0", "--idempotency-key", "mcp-na-btn"],
    ],
    [
      "notifications_action",
      { deviceId: f.id, key: "0|com.example.chat|1|null|10001", actionIndex: 1, replyText: "On it\nNow", idempotencyKey: "mcp-na-reply" },
      ["notifications", "action", f.id, "--key", "0|com.example.chat|1|null|10001", "--action-index", "1", "--reply-text", "On it\nNow", "--idempotency-key", "mcp-na-reply"],
    ],
    [
      "notifications_configure",
      { deviceId: f.id, allowPackages: [], denyPackages: ["com.example.ads"], includeOngoing: false, maxTextLength: 300, idempotencyKey: "mcp-nc-1" },
      ["notifications", "configure", f.id, "--allow-packages", "[]", "--deny-packages", "com.example.ads", "--no-include-ongoing", "--max-text-length", "300", "--idempotency-key", "mcp-nc-1"],
    ],
    [
      "signals_status",
      { deviceId: f.id, idempotencyKey: "mcp-ss-1" },
      ["signals", "status", f.id, "--idempotency-key", "mcp-ss-1"],
    ],
    [
      "signals_call_log",
      { deviceId: f.id, since: 1760000000000, until: 1760086400000, afterId: 5, type: "missed", number: "+48123456789", limit: 25, order: "asc", idempotencyKey: "mcp-scl-1" },
      ["signals", "call-log", f.id, "--since", "1760000000000", "--until", "1760086400000", "--after-id", "5", "--type", "missed", "--number", "+48123456789", "--limit", "25", "--order", "asc", "--idempotency-key", "mcp-scl-1"],
    ],
    [
      "signals_sms_log",
      { deviceId: f.id, since: 1760000000000, afterId: 7, box: "inbox", address: "+48123456789", limit: 20, order: "desc", maxBodyLength: 0, idempotencyKey: "mcp-ssl-1" },
      ["signals", "sms-log", f.id, "--since", "1760000000000", "--after-id", "7", "--box", "inbox", "--address", "+48123456789", "--limit", "20", "--order", "desc", "--max-body-length", "0", "--idempotency-key", "mcp-ssl-1"],
    ],
  ];

  for (const [toolName, args, cliArgs] of cases) {
    const tool = await f.call(toolName, args);
    expect(tool.isError).toBe(false);
    expect(tool.text).toBe(await f.cli(cliArgs));
    const { commandId, status } = JSON.parse(tool.text);
    expect(status).toBe("pending");
    expect((await f.call("command_result", { deviceId: f.id, commandId })).text).toBe(
      await f.cli(["commands", "get", f.id, commandId]),
    );
  }

  // Record mixed events and verify `device_events` filtering matches CLI output.
  await f.gateway.control.event(f.id, {
    id: crypto.randomUUID(),
    type: "voice.call",
    data: { callId: "c1", state: "ringing", mode: "raw" },
  });
  const posted = await f.gateway.control.event(f.id, {
    id: crypto.randomUUID(),
    type: "notifications.posted",
    data: {
      key: "0|com.example.chat|1|null|10001",
      packageName: "com.example.chat",
      id: 1,
      postTime: 1760000000000,
      ongoing: false,
      clearable: true,
    },
  });
  const signal = await f.gateway.control.event(f.id, {
    id: crypto.randomUUID(),
    type: "signals.status",
    data: {
      collectedAt: 1760000001000,
      reason: "battery",
      battery: { level: 50, charging: false },
      network: { connected: true, transport: "cellular" },
      sims: [],
    },
  });

  const filteredNotif = await f.call("device_events", {
    deviceId: f.id,
    type: "notifications.posted",
  });
  expect(filteredNotif.isError).toBe(false);
  expect(filteredNotif.text).toBe(
    await f.cli(["devices", "events", f.id, "--type", "notifications.posted"]),
  );
  expect(JSON.parse(filteredNotif.text)).toEqual([posted]);

  const filteredSig = await f.call("device_events", {
    deviceId: f.id,
    after: posted.sequence,
    type: "signals.status",
  });
  expect(filteredSig.isError).toBe(false);
  expect(filteredSig.text).toBe(
    await f.cli([
      "devices", "events", f.id,
      "--after", String(posted.sequence),
      "--type", "signals.status",
    ]),
  );
  expect(JSON.parse(filteredSig.text)).toEqual([signal]);
});

test("notifications and signals schema and gateway errors come back as MCP tool errors", async () => {
  const f = await setup();

  // Missing grants surface as MCP tool errors.
  const noNotif = await f.call("notifications_list", {
    deviceId: f.id,
    idempotencyKey: "e-1",
  });
  expect(noNotif).toEqual({
    isError: true,
    text: "HTTP 403: Device has no notifications grant",
  });
  const noSig = await f.call("signals_status", {
    deviceId: f.id,
    idempotencyKey: "e-2",
  });
  expect(noSig).toEqual({
    isError: true,
    text: "HTTP 403: Device has no signals grant",
  });

  // Gateway rule errors with grants enabled.
  await f.gateway.control.grant(f.id, ["notifications", "signals"]);
  const emptyCfg = await f.call("notifications_configure", {
    deviceId: f.id,
    idempotencyKey: "e-3",
  });
  expect(emptyCfg).toEqual({
    isError: true,
    text: "HTTP 400: notifications.configure requires at least one setting",
  });
  const badCallWindow = await f.call("signals_call_log", {
    deviceId: f.id,
    since: 5000,
    until: 1000,
    idempotencyKey: "e-4",
  });
  expect(badCallWindow).toEqual({
    isError: true,
    text: "HTTP 400: since must be <= until",
  });
  const badSmsWindow = await f.call("signals_sms_log", {
    deviceId: f.id,
    since: 5000,
    until: 1000,
    idempotencyKey: "e-5",
  });
  expect(badSmsWindow).toEqual({
    isError: true,
    text: "HTTP 400: since must be <= until",
  });

  // Schema validation errors (invalid enum, out-of-range int, strict unknown key, missing required key).
  expect((await f.call("device_events", { deviceId: f.id, type: "bad.type" })).isError).toBe(true);
  expect((await f.call("notifications_list", { deviceId: f.id, limit: 101, idempotencyKey: "e-6" })).isError).toBe(true);
  expect((await f.call("notifications_dismiss", { deviceId: f.id, idempotencyKey: "e-7" })).isError).toBe(true);
  const typo = await f.call("notifications_list", {
    deviceId: f.id,
    package_name: "com.example",
    idempotencyKey: "e-8",
  });
  expect(typo.isError).toBe(true);
  expect(typo.text).toContain("package_name");

  // notifications_action errors: blank replyText (HTTP 400), out-of-range actionIndex (schema), unknown key.
  const blankReply = await f.call("notifications_action", {
    deviceId: f.id,
    key: "0|com.example.chat|1",
    actionIndex: 0,
    replyText: "   ",
    idempotencyKey: "e-9",
  });
  expect(blankReply).toEqual({ isError: true, text: "HTTP 400: Invalid replyText" });
  expect((await f.call("notifications_action", {
    deviceId: f.id,
    key: "0|com.example.chat|1",
    actionIndex: 20,
    idempotencyKey: "e-10",
  })).isError).toBe(true);
});

test("create_webhook accepts device control events and rejects unknown events", async () => {
  const f = await setup();
  const created = await f.call("create_webhook", {
    deliveryUrl: "https://example.invalid/hook",
    signingSecret: "0123456789abcdef",
    events: [
      "notifications.posted",
      "notifications.removed",
      "signals.status",
      "voice.call",
      "voice.health",
    ],
  });
  expect(created.isError).toBe(false);
  const parsed = JSON.parse(created.text);
  expect(parsed.events).toEqual([
    "notifications.posted",
    "notifications.removed",
    "signals.status",
    "voice.call",
    "voice.health",
  ]);
  expect(parsed.signingSecret).toBeUndefined();

  const badEvent = await f.call("create_webhook", {
    deliveryUrl: "https://example.invalid/hook",
    signingSecret: "0123456789abcdef",
    events: ["unknown.event"],
  });
  expect(badEvent.isError).toBe(true);
});

test("Firestore webhook store increments successfulDeliveryCount and deliveryFailureCount and ignores NOT_FOUND", async () => {
  const writes: Array<{ id: string; patch: Record<string, unknown> }> = [];
  const fakeFirestore = {
    collection: () => ({
      doc: (id: string) => ({
        update: async (patch: Record<string, unknown>) => {
          if (id === "missing-sub") {
            const notFoundErr = Object.assign(new Error("NOT_FOUND: No document to update"), { code: 5 });
            throw notFoundErr;
          }
          writes.push({ id, patch });
        },
      }),
    }),
  } as any;

  const store = createWebhookStore(fakeFirestore);
  await store.incrementSubscriptionDeliveryStats("sub-1", true);
  await store.incrementSubscriptionDeliveryStats("sub-1", false);
  await store.incrementSubscriptionDeliveryStats("missing-sub", true);

  expect(writes).toHaveLength(2);
  expect(writes[0].patch.successfulDeliveryCount).toEqual(FieldValue.increment(1));
  expect(writes[0].patch.deliveryFailureCount).toBeUndefined();
  expect(writes[0].patch.deliveryAttemptCount).toEqual(FieldValue.increment(1));
  expect(writes[0].patch.lastDeliverySuccessAt).toBeDefined();

  expect(writes[1].patch.deliveryFailureCount).toEqual(FieldValue.increment(1));
  expect(writes[1].patch.successfulDeliveryCount).toBeUndefined();
  expect(writes[1].patch.deliveryAttemptCount).toEqual(FieldValue.increment(1));
  expect(writes[1].patch.lastDeliveryFailureAt).toBeDefined();
});

test("ui tools match CLI output, return MCP ImageContent for inline screenshots, and enforce strict validation", async () => {
  const f = await setup();
  const scoped = await f.call("set_device_scopes", {
    deviceId: f.id,
    scopes: ["sms", "voice", "notifications", "signals", "ui"],
  });
  expect(scoped.isError).toBe(false);
  expect(JSON.parse(scoped.text)).toEqual({
    grants: ["sms", "voice", "notifications", "signals", "ui"],
  });

  const cases: Array<[string, Record<string, unknown>, string[]]> = [
    [
      "ui_tree",
      { deviceId: f.id, format: "compact", maxDepth: 15, maxNodes: 100, idempotencyKey: "mcp-ui-tree" },
      ["ui", "tree", f.id, "--format", "compact", "--max-depth", "15", "--max-nodes", "100", "--idempotency-key", "mcp-ui-tree"],
    ],
    [
      "ui_find",
      { deviceId: f.id, textContains: "Save", clickable: true, limit: 10, idempotencyKey: "mcp-ui-find" },
      ["ui", "find", f.id, "--text-contains", "Save", "--clickable", "--limit", "10", "--idempotency-key", "mcp-ui-find"],
    ],
    [
      "ui_tap",
      { deviceId: f.id, snapshotId: "snap-1", nodeId: 3, idempotencyKey: "mcp-ui-tap" },
      ["ui", "tap", f.id, "--snapshot-id", "snap-1", "--node-id", "3", "--idempotency-key", "mcp-ui-tap"],
    ],
    [
      "ui_type",
      { deviceId: f.id, hint: "Email", text: "a@b.com", mode: "replace", submit: true, idempotencyKey: "mcp-ui-type" },
      ["ui", "type", f.id, "--hint", "Email", "--text", "a@b.com", "--mode", "replace", "--submit", "--idempotency-key", "mcp-ui-type"],
    ],
    [
      "ui_scroll",
      { deviceId: f.id, direction: "down", findTextContains: "Privacy", steps: 8, timeoutMs: 9000, idempotencyKey: "mcp-ui-scroll" },
      ["ui", "scroll", f.id, "--direction", "down", "--find-text-contains", "Privacy", "--steps", "8", "--timeout-ms", "9000", "--idempotency-key", "mcp-ui-scroll"],
    ],
    [
      "ui_gesture",
      {
        deviceId: f.id,
        strokes: [{ points: [{ x: 100, y: 200 }, { x: 100, y: 600 }], durationMs: 300 }],
        idempotencyKey: "mcp-ui-gesture",
      },
      [
        "ui", "gesture", f.id,
        "--strokes", JSON.stringify([{ points: [{ x: 100, y: 200 }, { x: 100, y: 600 }], durationMs: 300 }]),
        "--idempotency-key", "mcp-ui-gesture",
      ],
    ],
    [
      "ui_global",
      { deviceId: f.id, action: "back", idempotencyKey: "mcp-ui-global" },
      ["ui", "global", f.id, "--action", "back", "--idempotency-key", "mcp-ui-global"],
    ],
    [
      "ui_wait",
      { deviceId: f.id, state: "idle", timeoutMs: 2000, quietPeriodMs: 300, idempotencyKey: "mcp-ui-wait" },
      ["ui", "wait", f.id, "--state", "idle", "--timeout-ms", "2000", "--quiet-period-ms", "300", "--idempotency-key", "mcp-ui-wait"],
    ],
    [
      "ui_screenshot",
      { deviceId: f.id, format: "jpeg", maxDimension: 800, quality: 65, maxBytes: 50000, idempotencyKey: "mcp-ui-shot" },
      ["ui", "screenshot", f.id, "--format", "jpeg", "--max-dimension", "800", "--quality", "65", "--max-bytes", "50000", "--idempotency-key", "mcp-ui-shot"],
    ],
    [
      "ui_global",
      { deviceId: f.id, action: "wake", idempotencyKey: "mcp-ui-global-wake" },
      ["ui", "global", f.id, "--action", "wake", "--idempotency-key", "mcp-ui-global-wake"],
    ],
    [
      "ui_service",
      { deviceId: f.id, enabled: false, idempotencyKey: "mcp-ui-svc-off" },
      ["ui", "service", f.id, "--no-enabled", "--idempotency-key", "mcp-ui-svc-off"],
    ],
    [
      "ui_service",
      { deviceId: f.id, enabled: true, idempotencyKey: "mcp-ui-svc-on" },
      ["ui", "service", f.id, "--enabled", "--idempotency-key", "mcp-ui-svc-on"],
    ],
  ];
  for (const [toolName, args, cliArgs] of cases) {
    const tool = await f.call(toolName, args);
    expect(tool.isError).toBe(false);
    expect(tool.text).toBe(await f.cli(cliArgs));
  }

  // Completed ui_tree / ui_tap / etc. support single-turn waitMs polling in MCP.
  const queuedTree = await f.gateway.control.submit(f.id, {
    type: "ui.tree",
    params: { format: "text" },
    idempotencyKey: "mcp-ui-tree-wait",
  });
  await f.gateway.control.complete(f.id, {
    commandId: queuedTree.id,
    status: "succeeded",
    result: { snapshotId: "s-mcp", format: "text", text: "[1] Button text=\"OK\"" },
  });
  const waitedTree = await f.call("ui_tree", {
    deviceId: f.id,
    format: "text",
    waitMs: 500,
    idempotencyKey: "mcp-ui-tree-wait",
  });
  expect(waitedTree.isError).toBe(false);
  expect(JSON.parse(waitedTree.text)).toMatchObject({
    commandId: queuedTree.id,
    type: "ui.tree",
    status: "succeeded",
    result: { snapshotId: "s-mcp", format: "text", text: "[1] Button text=\"OK\"" },
  });
  // Verify every single ui_* tool advertises waitMs in its MCP inputSchema.
  const { tools } = await f.mcp.listTools();
  for (const name of [
    "ui_tree", "ui_find", "ui_tap", "ui_type", "ui_scroll",
    "ui_gesture", "ui_global", "ui_wait", "ui_screenshot", "ui_service",
  ]) {
    const tool = tools.find((t) => t.name === name)!;
    expect(Object.keys(tool.inputSchema.properties ?? {})).toContain("waitMs");
  }

  // Completed ui.screenshot returns metadata TextContent + ImageContent (no base64 blob dumped into text).
  const queued = await f.gateway.control.submit(f.id, {
    type: "ui.screenshot",
    params: { format: "webp", maxDimension: 1024, quality: 70, maxBytes: 72000 },
    idempotencyKey: "mcp-ui-shot-img",
  });
  const shotData = Buffer.from("fake-webp-bytes").toString("base64");
  await f.gateway.control.complete(f.id, {
    commandId: queued.id,
    status: "succeeded",
    result: {
      format: "webp",
      mimeType: "image/webp",
      width: 576,
      height: 1280,
      originalWidth: 720,
      originalHeight: 1600,
      quality: 70,
      byteLength: 15,
      collectedAt: 1760000000000,
      data: shotData,
    },
  });

  const viaResult: any = await f.mcp.callTool({
    name: "command_result",
    arguments: { deviceId: f.id, commandId: queued.id },
  });
  expect(viaResult.isError).toBeFalsy();
  expect(viaResult.content).toHaveLength(2);
  expect(viaResult.content[0].type).toBe("text");
  expect(JSON.parse(viaResult.content[0].text).result.data).toBeUndefined();
  expect(JSON.parse(viaResult.content[0].text).result.width).toBe(576);
  expect(viaResult.content[1]).toEqual({
    type: "image",
    mimeType: "image/webp",
    data: shotData,
  });

  const viaShot: any = await f.mcp.callTool({
    name: "ui_screenshot",
    arguments: {
      deviceId: f.id,
      format: "webp",
      maxDimension: 1024,
      quality: 70,
      maxBytes: 72000,
      waitMs: 500,
      idempotencyKey: "mcp-ui-shot-img",
    },
  });
  expect(viaShot.isError).toBeFalsy();
  expect(viaShot.content).toHaveLength(2);
  expect(JSON.parse(viaShot.content[0].text).result.data).toBeUndefined();
  expect(viaShot.content[1]).toEqual({
    type: "image",
    mimeType: "image/webp",
    data: shotData,
  });

  // Strict schema & gateway rejections surface as MCP tool errors.
  expect((await f.call("ui_type", { deviceId: f.id, text: "🌍".repeat(2001), idempotencyKey: "mcp-emoji-ok" })).isError).toBe(false);
  expect((await f.call("ui_find", { deviceId: f.id, text: "🌍".repeat(512), idempotencyKey: "mcp-emoji-find-ok" })).isError).toBe(false);
  expect((await f.call("ui_find", { deviceId: f.id, text: "🌍".repeat(513), idempotencyKey: "mcp-emoji-find-bad" })).isError).toBe(true);
  expect((await f.call("ui_type", { deviceId: f.id, text: "🌍".repeat(4001), idempotencyKey: "mcp-emoji-bad" })).isError).toBe(true);
  expect((await f.call("ui_screenshot", { deviceId: f.id, format: "png", idempotencyKey: "bad-1" })).isError).toBe(true);
  expect((await f.call("ui_tree", { deviceId: f.id, max_depth: 5, idempotencyKey: "bad-2" })).isError).toBe(true);
  expect(await f.call("ui_type", { deviceId: f.id, mode: "clear", text: "nope", idempotencyKey: "bad-3" })).toEqual({
    isError: true,
    text: "HTTP 400: text must be omitted when mode is clear",
  });
  await f.gateway.control.grant(f.id, ["sms"]);
  expect(await f.call("ui_tree", { deviceId: f.id, idempotencyKey: "bad-4" })).toEqual({
    isError: true,
    text: "HTTP 403: Device has no ui grant",
  });
});

test("screen_start, screen_stop, and screen_record MCP tools work end-to-end and enforce --out safety", async () => {
  const f = await setup();
  await f.gateway.control.grant(f.id, ["sms", "screen"]);

  const started = await f.call("screen_start", {
    deviceId: f.id,
    codec: "h264",
    maxSize: 720,
    maxFps: 30,
    bitRate: 2_000_000,
    control: true,
    wake: true,
  });
  expect(started.isError).toBe(false);
  const startJson = JSON.parse(started.text);
  expect(startJson.sessionId).toMatch(/^[A-Za-z0-9_-]{8,64}$/);
  expect(startJson.status).toBe("pending");

  const stopped = await f.call("screen_stop", {
    deviceId: f.id,
    sessionId: startJson.sessionId,
  });
  expect(stopped.isError).toBe(false);
  expect(JSON.parse(stopped.text).sessionId).toBe(startJson.sessionId);

  // Record Annex-B H.264 stream via screen_record MCP tool.
  const dir = await mkdtemp(join(tmpdir(), "simp-mcp-screen-"));
  cleanup.push(() => rm(dir, { recursive: true, force: true }));
  const sampleStream = new Uint8Array(
    await readFile(
      new URL("../../sdk/js/tests/fixtures/scrcpy-v3.3.3-sample.bin", import.meta.url),
    ),
  );

  let stopWatcher = false;
  let mcpSessionId: string | undefined;
  const deviceSimulator = (async () => {
    while (!stopWatcher) {
      const deliveries = await f.gateway.control.pending(f.id);
      for (const d of deliveries) {
        const env = JSON.parse(
          Buffer.from(d.payload, "base64url").toString("utf8"),
        );
        if (
          env.type === "screen.start" &&
          env.params.sessionId !== startJson.sessionId
        ) {
          mcpSessionId = env.params.sessionId;
          await f.gateway.control.complete(f.id, {
            commandId: env.id,
            status: "succeeded",
            result: { sessionId: mcpSessionId },
          });
          const wsUrl = new URL(
            `devices/${f.id}/screen/${mcpSessionId}`,
            f.http.url,
          )
            .toString()
            .replace(/^http/, "ws");
          const devWs = new WebSocket(wsUrl, {
            headers: { "x-api-key": f.key },
          } as any);
          await new Promise<void>((resolveOpen, rejectOpen) => {
            devWs.onopen = () => resolveOpen();
            devWs.onerror = () => rejectOpen(new Error("devWs failed"));
          });
          const framed = new Uint8Array(1 + sampleStream.byteLength);
          framed[0] = 0x01;
          framed.set(sampleStream, 1);
          devWs.send(framed);
          await new Promise<void>((resolveClose) => {
            devWs.onclose = () => resolveClose();
          });
          return;
        }
      }
      await new Promise((r) => setTimeout(r, 20));
    }
  })();
  cleanup.push(async () => {
    stopWatcher = true;
    await deviceSimulator.catch(() => {});
  });

  const outPath = join(dir, "mcp-record.h264");
  const rec = await f.call("screen_record", {
    deviceId: f.id,
    out: outPath,
    durationMs: 500,
    codec: "h264",
    maxSize: 720,
  });
  stopWatcher = true;
  await deviceSimulator;

  expect(rec.isError).toBe(false);
  expect(JSON.parse(rec.text)).toEqual({
    sessionId: mcpSessionId,
    codec: "h264",
    width: 312,
    height: 720,
    frames: 2,
    keyframes: 1,
    bytesWritten: 13091,
    endedEarly: false,
    outPath,
  });

  const saved = await readFile(outPath);
  expect([...saved.subarray(0, 5)]).toEqual([0x00, 0x00, 0x00, 0x01, 0x67]);

  // Existing file & symlink rejected with isError: true.
  const linkPath = join(dir, "mcp-link.h264");
  await symlink(outPath, linkPath);
  const dup = await f.call("screen_record", {
    deviceId: f.id,
    out: outPath,
    durationMs: 500,
  });
  expect(dup.isError).toBe(true);
  expect(dup.text).toContain("file already exists");

  const sym = await f.call("screen_record", {
    deviceId: f.id,
    out: linkPath,
    durationMs: 500,
  });
  expect(sym.isError).toBe(true);
  expect(sym.text).toContain("file already exists");

  // Missing screen grant returns tool error.
  await f.gateway.control.grant(f.id, ["sms"]);
  const noGrant = await f.call("screen_start", { deviceId: f.id });
  expect(noGrant).toEqual({
    isError: true,
    text: "HTTP 403: Device has no screen grant",
  });
});

test("Phase 5 data MCP tools (contacts, clipboard, files, apps) match CLI output, stream files/APKs end-to-end, and fast-fail on rejections", async () => {
  const f = await setup();
  const scoped = await f.call("set_device_scopes", {
    deviceId: f.id,
    scopes: ["sms", "data"],
  });
  expect(scoped.isError).toBe(false);
  expect(JSON.parse(scoped.text)).toEqual({ grants: ["sms", "data"] });

  const parityCases: Array<[string, Record<string, unknown>, string[]]> = [
    [
      "contacts_list",
      { deviceId: f.id, query: "Ada", limit: 20, offset: 0, idempotencyKey: "mcp-cl-1" },
      ["contacts", "list", f.id, "--query", "Ada", "--limit", "20", "--offset", "0", "--idempotency-key", "mcp-cl-1"],
    ],
    [
      "contacts_upsert",
      {
        deviceId: f.id,
        displayName: "Ada Lovelace",
        phones: [{ number: "+48123456789", type: "mobile" }],
        idempotencyKey: "mcp-cu-1",
      },
      [
        "contacts", "upsert", f.id,
        "--display-name", "Ada Lovelace",
        "--phones", JSON.stringify([{ number: "+48123456789", type: "mobile" }]),
        "--idempotency-key", "mcp-cu-1",
      ],
    ],
    [
      "contacts_delete",
      { deviceId: f.id, lookupKey: "0r1-2A4C", idempotencyKey: "mcp-cd-1" },
      ["contacts", "delete", f.id, "--lookup-key", "0r1-2A4C", "--idempotency-key", "mcp-cd-1"],
    ],
    [
      "clipboard_get",
      { deviceId: f.id, idempotencyKey: "mcp-cbg-1" },
      ["clipboard", "get", f.id, "--idempotency-key", "mcp-cbg-1"],
    ],
    [
      "clipboard_set",
      { deviceId: f.id, text: "Hello MCP 🌍", idempotencyKey: "mcp-cbs-1" },
      ["clipboard", "set", f.id, "--text", "Hello MCP 🌍", "--idempotency-key", "mcp-cbs-1"],
    ],
    [
      "files_list",
      { deviceId: f.id, path: "/sdcard/Download", limit: 50, idempotencyKey: "mcp-fl-1" },
      ["files", "list", f.id, "--path", "/sdcard/Download", "--limit", "50", "--idempotency-key", "mcp-fl-1"],
    ],
    [
      "files_stat",
      { deviceId: f.id, path: "/sdcard/Download/a.txt", idempotencyKey: "mcp-fs-1" },
      ["files", "stat", f.id, "--path", "/sdcard/Download/a.txt", "--idempotency-key", "mcp-fs-1"],
    ],
    [
      "files_mkdir",
      { deviceId: f.id, path: "/sdcard/SIMP", parents: true, idempotencyKey: "mcp-fm-1" },
      ["files", "mkdir", f.id, "--path", "/sdcard/SIMP", "--parents", "--idempotency-key", "mcp-fm-1"],
    ],
    [
      "files_delete",
      { deviceId: f.id, path: "/sdcard/SIMP/old.txt", recursive: false, idempotencyKey: "mcp-fd-1" },
      ["files", "delete", f.id, "--path", "/sdcard/SIMP/old.txt", "--no-recursive", "--idempotency-key", "mcp-fd-1"],
    ],
    [
      "apps_list",
      { deviceId: f.id, includeSystem: false, query: "chat", idempotencyKey: "mcp-al-1" },
      ["apps", "list", f.id, "--no-include-system", "--query", "chat", "--idempotency-key", "mcp-al-1"],
    ],
    [
      "apps_launch",
      { deviceId: f.id, packageName: "com.android.settings", idempotencyKey: "mcp-ala-1" },
      ["apps", "launch", f.id, "--package-name", "com.android.settings", "--idempotency-key", "mcp-ala-1"],
    ],
    [
      "apps_uninstall",
      { deviceId: f.id, packageName: "com.example.demo", keepData: true, idempotencyKey: "mcp-au-1" },
      ["apps", "uninstall", f.id, "--package-name", "com.example.demo", "--keep-data", "--idempotency-key", "mcp-au-1"],
    ],
  ];

  for (const [toolName, args, cliArgs] of parityCases) {
    const tool = await f.call(toolName, args);
    expect(tool.isError).toBe(false);
    expect(tool.text).toBe(await f.cli(cliArgs));
  }

  // Protected root recursive deletion returns MCP tool error.
  const badRoot = await f.call("files_delete", {
    deviceId: f.id,
    path: "/sdcard",
    recursive: true,
  });
  expect(badRoot).toEqual({
    isError: true,
    text: "HTTP 400: Refusing to delete protected root path",
  });

  // End-to-end streaming tools (`files_pull`, `files_push`, `apps_install`) over embedded gateway transport.
  const dir = await mkdtemp(join(tmpdir(), "simp-mcp-data-"));
  cleanup.push(() => rm(dir, { recursive: true, force: true }));

  const pullContent = Buffer.from("MCP pulled binary file contents \x00\xff\xfe".repeat(1024));
  const pullSha = createHash("sha256").update(pullContent).digest("hex");
  const pushContent = Buffer.from("MCP pushed binary file contents \x01\x02\x03".repeat(1024));
  const pushSha = createHash("sha256").update(pushContent).digest("hex");
  const apkContent = Buffer.concat([
    Buffer.from([0x50, 0x4b, 0x03, 0x04]),
    Buffer.alloc(65536, 0xab),
  ]);

  const pushInputPath = join(dir, "push-src.bin");
  await writeFile(pushInputPath, pushContent);
  const apkInputPath = join(dir, "app.apk");
  await writeFile(apkInputPath, apkContent);

  const handled = new Set<string>();
  let stopPhone = false;
  const phoneSim = (async () => {
    while (!stopPhone) {
      const deliveries = await f.gateway.control.pending(f.id);
      for (const d of deliveries) {
        const env = JSON.parse(
          Buffer.from(d.payload, "base64url").toString("utf8"),
        );
        if (handled.has(env.id)) continue;
        if (env.type === "data.files.pull") {
          handled.add(env.id);
          if (env.params.path === "/sdcard/missing.bin") {
            await f.gateway.control.complete(f.id, {
              commandId: env.id,
              status: "failed",
              error: "No such file or directory",
            });
            continue;
          }
          const putRes = await fetch(
            new URL(`devices/${f.id}/streams/${env.params.streamId}`, f.http.url),
            {
              method: "PUT",
              headers: {
                "x-api-key": f.key,
                "Content-Type": "application/octet-stream",
              },
              body: pullContent,
            },
          );
          expect(putRes.status).toBe(200);
          await f.gateway.control.complete(f.id, {
            commandId: env.id,
            status: "succeeded",
            result: {
              path: env.params.path,
              streamId: env.params.streamId,
              size: pullContent.byteLength,
              sha256: pullSha,
            },
          });
        } else if (env.type === "data.files.push") {
          handled.add(env.id);
          const getRes = await fetch(
            new URL(`devices/${f.id}/streams/${env.params.streamId}`, f.http.url),
            { headers: { "x-api-key": f.key } },
          );
          expect(getRes.status).toBe(200);
          const got = new Uint8Array(await getRes.arrayBuffer());
          const sha = createHash("sha256").update(got).digest("hex");
          await f.gateway.control.complete(f.id, {
            commandId: env.id,
            status: "succeeded",
            result: {
              path: env.params.path,
              streamId: env.params.streamId,
              size: got.byteLength,
              sha256: sha,
              mode: "overwrite",
            },
          });
        } else if (env.type === "data.apps.install") {
          handled.add(env.id);
          if (env.params.grantRuntimePermissions === true) {
            await f.gateway.control.complete(f.id, {
              commandId: env.id,
              status: "failed",
              error: "Refusing to install over SIMP package",
            });
            continue;
          }
          const getRes = await fetch(
            new URL(`devices/${f.id}/streams/${env.params.streamId}`, f.http.url),
            { headers: { "x-api-key": f.key } },
          );
          expect(getRes.status).toBe(200);
          const got = new Uint8Array(await getRes.arrayBuffer());
          await f.gateway.control.complete(f.id, {
            commandId: env.id,
            status: "succeeded",
            result: {
              installed: true,
              packageName: "com.example.mcpapp",
              streamId: env.params.streamId,
              bytes: got.byteLength,
            },
          });
        }
      }
      await new Promise((r) => setTimeout(r, 15));
    }
  })();
  cleanup.push(async () => {
    stopPhone = true;
    await phoneSim.catch(() => {});
  });

  const pulledOut = join(dir, "mcp-pulled.bin");
  const pullTool = await f.call("files_pull", {
    deviceId: f.id,
    path: "/sdcard/export.bin",
    out: pulledOut,
  });
  expect(pullTool.isError).toBe(false);
  expect(JSON.parse(pullTool.text)).toMatchObject({
    status: "succeeded",
    bytes: pullContent.byteLength,
    sha256: pullSha,
    outPath: pulledOut,
  });
  expect(await readFile(pulledOut)).toEqual(pullContent);

  // Symlink & existing file rejected on `files_pull`.
  const pullSymlink = join(dir, "pull-link.bin");
  await symlink(pulledOut, pullSymlink);
  expect(
    (await f.call("files_pull", { deviceId: f.id, path: "/sdcard/export.bin", out: pulledOut }))
      .isError,
  ).toBe(true);
  expect(
    (await f.call("files_pull", { deviceId: f.id, path: "/sdcard/export.bin", out: pullSymlink }))
      .isError,
  ).toBe(true);

  // Fast-fail on `files_pull` command failure leaves no `--out` file.
  const missingOut = join(dir, "missing-out.bin");
  const failedPull = await f.call("files_pull", {
    deviceId: f.id,
    path: "/sdcard/missing.bin",
    out: missingOut,
  });
  expect(failedPull.isError).toBe(true);
  expect(failedPull.text).toContain("No such file or directory");

  // `files_push` streams local file to phone.
  const pushTool = await f.call("files_push", {
    deviceId: f.id,
    in: pushInputPath,
    path: "/sdcard/uploaded.bin",
  });
  expect(pushTool.isError).toBe(false);
  expect(JSON.parse(pushTool.text)).toMatchObject({
    status: "succeeded",
    bytes: pushContent.byteLength,
    result: { size: pushContent.byteLength, sha256: pushSha },
  });

  // `apps_install` streams APK + fast-fails when phone rejects install.
  const installTool = await f.call("apps_install", {
    deviceId: f.id,
    apk: apkInputPath,
  });
  expect(installTool.isError).toBe(false);
  expect(JSON.parse(installTool.text)).toMatchObject({
    status: "succeeded",
    bytes: apkContent.byteLength,
    result: { installed: true, packageName: "com.example.mcpapp" },
  });

  const failedInstall = await f.call("apps_install", {
    deviceId: f.id,
    apk: apkInputPath,
    grantRuntimePermissions: true,
  });
  stopPhone = true;
  await phoneSim;

  expect(failedInstall.isError).toBe(true);
  expect(failedInstall.text).toContain("Refusing to install over SIMP package");
});

test("Firestore stores prevent phantom documents, enforce read-before-write transactions, cap pagination at 200 with empty-offset short-circuit, sanitize undefined state, and lease due webhooks atomically", async () => {
  // Build an in-memory strict Firestore mock enforcing:
  // - NO `undefined` values anywhere in written documents
  // - `doc.update()` throws code=5 NOT_FOUND when doc doesn't exist
  // - `runTransaction` enforces ALL `tx.get` calls strictly BEFORE any `tx.set` / `tx.update`!
  const collections = new Map<string, Map<string, Record<string, any>>>();
  let offsetQueriesExecuted = 0;

  const assertNoUndefined = (val: unknown, path = "root"): void => {
    if (val === undefined) {
      throw new Error(`Firestore rejected undefined at ${path}`);
    }
    if (
      val === null ||
      typeof val !== "object" ||
      val instanceof Date ||
      val instanceof Timestamp ||
      val instanceof Uint8Array ||
      val instanceof FieldValue
    ) {
      return;
    }
    if (Array.isArray(val)) {
      val.forEach((item, idx) => assertNoUndefined(item, `${path}[${idx}]`));
      return;
    }
    for (const [k, v] of Object.entries(val as Record<string, unknown>)) {
      assertNoUndefined(v, `${path}.${k}`);
    }
  };

  const applyPatch = (
    existing: Record<string, any>,
    patch: Record<string, any>,
  ): Record<string, any> => {
    assertNoUndefined(patch);
    const next = { ...existing };
    for (const [k, v] of Object.entries(patch)) {
      if (v && typeof v === "object" && "operand" in (v as any)) {
        next[k] = Number(next[k] ?? 0) + Number((v as any).operand);
      } else {
        next[k] = v;
      }
    }
    return next;
  };

  const getColMap = (name: string) => {
    let col = collections.get(name);
    if (!col) {
      col = new Map();
      collections.set(name, col);
    }
    return col;
  };

  const makeDocRef = (colName: string, id: string) => ({
    id,
    _col: colName,
    async get() {
      const data = getColMap(colName).get(id);
      return {
        id,
        exists: data !== undefined,
        ref: makeDocRef(colName, id),
        data: () => (data ? structuredClone(data) : undefined),
      };
    },
    async set(doc: Record<string, any>) {
      assertNoUndefined(doc);
      getColMap(colName).set(id, { ...doc });
    },
    async update(patch: Record<string, any>) {
      const col = getColMap(colName);
      const cur = col.get(id);
      if (!cur) {
        throw Object.assign(new Error("NOT_FOUND: No document to update"), {
          code: 5,
        });
      }
      col.set(id, applyPatch(cur, patch));
    },
  });

  const toComparableMs = (v: any): number => {
    if (v instanceof Timestamp) return v.toMillis();
    if (v instanceof Date) return v.getTime();
    return Number(v ?? 0);
  };

  const makeQuery = (
    colName: string,
    filters: Array<(doc: Record<string, any>) => boolean> = [],
    orderField?: string,
    orderDir: "asc" | "desc" = "asc",
    limitVal?: number,
    offsetVal = 0,
  ): any => {
    const evalDocs = () => {
      let entries = [...getColMap(colName).entries()].filter(([, d]) =>
        filters.every((fn) => fn(d)),
      );
      if (orderField) {
        entries.sort((a, b) => {
          const diff =
            toComparableMs(a[1][orderField]) - toComparableMs(b[1][orderField]);
          return orderDir === "asc" ? diff : -diff;
        });
      }
      if (offsetVal > 0) entries = entries.slice(offsetVal);
      if (limitVal !== undefined) entries = entries.slice(0, limitVal);
      return entries.map(([id, data]) => ({
        id,
        exists: true,
        ref: makeDocRef(colName, id),
        data: () => ({ ...data }),
      }));
    };
    return {
      _evalDocs: evalDocs,
      where(field: string, op: string, value: any) {
        const pred = (doc: Record<string, any>) => {
          const dv = doc[field];
          if (op === "==") {
            if (
              (dv instanceof Date || dv instanceof Timestamp) &&
              (value instanceof Date || value instanceof Timestamp)
            ) {
              return toComparableMs(dv) === toComparableMs(value);
            }
            return (dv ?? null) === value;
          }
          if (op === "<=") {
            if (dv === null || dv === undefined) return false;
            return toComparableMs(dv) <= toComparableMs(value);
          }
          if (op === "array-contains") {
            return Array.isArray(dv) && dv.includes(value);
          }
          return false;
        };
        return makeQuery(colName, [...filters, pred], orderField, orderDir, limitVal, offsetVal);
      },
      orderBy(field: string, dir: "asc" | "desc" = "asc") {
        return makeQuery(colName, filters, field, dir, limitVal, offsetVal);
      },
      limit(n: number) {
        return makeQuery(colName, filters, orderField, orderDir, n, offsetVal);
      },
      offset(n: number) {
        return makeQuery(colName, filters, orderField, orderDir, limitVal, n);
      },
      count() {
        return {
          async get() {
            return { data: () => ({ count: evalDocs().length }) };
          },
        };
      },
      async get() {
        offsetQueriesExecuted++;
        const docs = evalDocs();
        return { docs, empty: docs.length === 0, size: docs.length };
      },
    };
  };

  const strictFirestore = {
    collection(name: string) {
      return {
        ...makeQuery(name),
        doc: (id: string) => makeDocRef(name, id),
      };
    },
    batch() {
      const ops: Array<() => void> = [];
      return {
        set(ref: any, doc: Record<string, any>) {
          assertNoUndefined(doc);
          ops.push(() => {
            getColMap(ref._col).set(ref.id, { ...doc });
          });
        },
        async commit() {
          for (const op of ops) op();
        },
      };
    },
    async runTransaction<T>(fn: (tx: any) => Promise<T>): Promise<T> {
      let wrote = false;
      const staged: Array<() => void> = [];
      const tx = {
        async get(refOrQuery: any) {
          if (wrote) {
            throw new Error(
              "Firestore transactions require all reads to be executed before all writes",
            );
          }
          if (typeof refOrQuery._evalDocs === "function") {
            const docs = refOrQuery._evalDocs();
            return { docs, empty: docs.length === 0, size: docs.length };
          }
          return refOrQuery.get();
        },
        set(ref: any, doc: Record<string, any>) {
          wrote = true;
          assertNoUndefined(doc);
          staged.push(() => {
            getColMap(ref._col).set(ref.id, { ...doc });
          });
        },
        update(ref: any, patch: Record<string, any>) {
          wrote = true;
          assertNoUndefined(patch);
          const cur = getColMap(ref._col).get(ref.id);
          if (!cur) {
            throw Object.assign(new Error("NOT_FOUND: No document to update"), {
              code: 5,
            });
          }
          staged.push(() => {
            const latest = getColMap(ref._col).get(ref.id)!;
            getColMap(ref._col).set(ref.id, applyPatch(latest, patch));
          });
        },
      };
      const result = await fn(tx);
      for (const op of staged) op();
      return result;
    },
  } as any;

  // 1. StateStore strips nested undefined properties cleanly.
  const stateStore = createStateStore(strictFirestore);
  await stateStore.transact("device:test", (s) => {
    s.commands = [
      {
        id: "cmd-1",
        status: "pending",
        result: undefined,
        error: undefined,
      },
    ];
  });
  expect(
    await stateStore.read("device:test", (s) => s.commands[0].id),
  ).toBe("cmd-1");

  // 2. DeviceStore: no phantom docs on unknown IDs, and 409 on re-enabling revoked device.
  const deviceStore = createDeviceStore(strictFirestore);
  expect(await deviceStore.update("missing-dev", { model: "Ghost" })).toBeNull();
  await deviceStore.incrementSentCount("missing-dev", 3);
  await deviceStore.incrementReceivedCount("missing-dev", 2);
  expect(getColMap("devices").size).toBe(0);

  const dev = await deviceStore.create({
    enabled: true,
    fcmToken: "tok",
    apiKeyHash: "hash-1",
  });
  await deviceStore.update(dev.id, { enabled: false, apiKeyHash: null });
  let reenableErr: unknown;
  try {
    await deviceStore.update(dev.id, { enabled: true });
  } catch (e) {
    reenableErr = e;
  }
  expect(reenableErr).toBeInstanceOf(HttpError);
  expect((reenableErr as HttpError).status).toBe(409);

  // 3. SmsStore: undefined message normalized to null, no phantom docs, limit=200 + empty-page short-circuit, atomic transitionStatus + MMS rollup!
  const smsStore = createSmsStore(strictFirestore);
  expect(await smsStore.update("missing-sms", { status: "sent" })).toBeNull();
  expect(await smsStore.updateBatch("missing-batch", { status: "failed" })).toBeNull();
  expect(getColMap("sms").size).toBe(0);
  expect(getColMap("sms_batches").size).toBe(0);

  offsetQueriesExecuted = 0;
  const emptyList = await smsStore.listByDevice(dev.id, { page: 5, limit: 500 });
  expect(emptyList.meta.limit).toBe(200);
  expect(emptyList.data).toEqual([]);
  expect(offsetQueriesExecuted).toBe(0); // Short-circuited without executing paged query!

  const batch = await smsStore.createBatch({
    deviceId: dev.id,
    message: undefined as unknown as null,
    recipientCount: 2,
    recipientPreview: "+1, +2",
  });
  expect(batch.message).toBeNull();

  const mms1 = await smsStore.create({
    deviceId: dev.id,
    smsBatchId: batch.id,
    message: "",
    attachments: [{ id: "m1", contentType: "image/png", name: "a.png", size: 10 }],
    type: "SENT",
    recipient: "+15550001",
  });
  const mms2 = await smsStore.create({
    deviceId: dev.id,
    smsBatchId: batch.id,
    message: "",
    attachments: [{ id: "m1", contentType: "image/png", name: "a.png", size: 10 }],
    type: "SENT",
    recipient: "+15550002",
  });

  // First "sent" on mms1 transitions; duplicate "sent" fills missing sentAt with transitioned=false!
  const t1 = await smsStore.transitionStatus!({
    deviceId: dev.id,
    smsId: mms1.id,
    requestedBatchId: null,
    status: "sent",
    patch: { status: "sent" },
  });
  expect(t1.transitioned).toBe(true);
  expect((await smsStore.getBatchById(batch.id))?.status).toBe("pending");

  const t1Dup = await smsStore.transitionStatus!({
    deviceId: dev.id,
    smsId: mms1.id,
    requestedBatchId: null,
    status: "sent",
    patch: { status: "sent", sentAt: new Date(5000) },
    sentAt: new Date(5000),
  });
  expect(t1Dup.transitioned).toBe(false);
  expect(t1Dup.sms.sentAt?.getTime()).toBe(5000);

  // mms2 reaching "sent" settles the MMS batch to "completed"!
  const t2 = await smsStore.transitionStatus!({
    deviceId: dev.id,
    smsId: mms2.id,
    requestedBatchId: batch.id,
    status: "sent",
    patch: { status: "sent", sentAt: new Date(6000) },
    sentAt: new Date(6000),
  });
  expect(t2.transitioned).toBe(true);
  const settledBatch = await smsStore.getBatchById(batch.id);
  expect(settledBatch?.status).toBe("completed");
  expect(settledBatch?.successCount).toBe(2);
  expect(settledBatch?.completedAt).toBeInstanceOf(Date);

  // Out-of-range page (>= totalPages) also short-circuits OFFSET query!
  offsetQueriesExecuted = 0;
  const pageOut = await smsStore.listByDevice(dev.id, { page: 3, limit: 2 });
  expect(pageOut.meta.total).toBe(2);
  expect(pageOut.data).toEqual([]);
  expect(offsetQueriesExecuted).toBe(0);

  // 4. WebhookStore: no phantom docs, limit=200 + empty short-circuit, aborted filter, claimDueNotifications lease, terminal update guard!
  const webhookStore = createWebhookStore(strictFirestore);
  expect(await webhookStore.updateSubscription("missing-sub", { isActive: false })).toBeNull();
  await webhookStore.updateNotification("missing-notif", { deliveryAttemptCount: 1 });
  expect(getColMap("webhook_subscriptions").size).toBe(0);
  expect(getColMap("webhook_notifications").size).toBe(0);

  offsetQueriesExecuted = 0;
  const emptyNotifs = await webhookStore.listNotifications({ page: 2, limit: 500 });
  expect(emptyNotifs.meta.limit).toBe(200);
  expect(offsetQueriesExecuted).toBe(0);

  const sub = await webhookStore.createSubscription({
    deliveryUrl: "https://example.com/hook",
    signingSecret: "sec",
    events: ["message.sent"],
  });
  const dueNotif = await webhookStore.createNotification({
    webhookSubscriptionId: sub.id,
    event: "message.sent",
    payload: { event: "message.sent" },
    nextDeliveryAttemptAt: new Date(Date.now() - 1000),
  });
  const abortedNotif = await webhookStore.createNotification({
    webhookSubscriptionId: sub.id,
    event: "message.sent",
    payload: { event: "message.sent" },
    nextDeliveryAttemptAt: new Date(Date.now() - 1000),
  });
  await webhookStore.updateNotification(abortedNotif.id, {
    deliveryAttemptAbortedAt: new Date(),
  });

  // Aborted notification is excluded by listDueNotifications AND protected against subsequent updateNotification!
  const dueBeforeLease = await webhookStore.listDueNotifications(10);
  expect(dueBeforeLease.map((n) => n.id)).toEqual([dueNotif.id]);

  await webhookStore.updateNotification(abortedNotif.id, {
    deliveryAttemptCount: 99,
  });
  expect(getColMap("webhook_notifications").get(abortedNotif.id)?.deliveryAttemptCount).toBe(0);

  // claimDueNotifications leases dueNotif once; second claim returns []!
  const leased1 = await webhookStore.claimDueNotifications!(10, 60_000);
  expect(leased1.map((n) => n.id)).toEqual([dueNotif.id]);
  const leased2 = await webhookStore.claimDueNotifications!(10, 60_000);
  expect(leased2).toEqual([]);

  // Per-subscription fair claimDueNotifications: caps maxPerSubscription, skips excludeSubscriptionIds, and interleaves round-robin!
  const sub2 = await webhookStore.createSubscription({
    deliveryUrl: "https://example.com/hook-2",
    signingSecret: "sec-2",
    events: ["message.sent"],
  });
  const sub3 = await webhookStore.createSubscription({
    deliveryUrl: "https://example.com/hook-3",
    signingSecret: "sec-3",
    events: ["message.sent"],
  });
  const fairDueAt = new Date(Date.now() - 2_000);
  for (let i = 0; i < 4; i++) {
    await webhookStore.createNotification({
      webhookSubscriptionId: sub.id,
      event: "message.sent",
      payload: { sub: 1, i },
      nextDeliveryAttemptAt: fairDueAt,
    });
    await webhookStore.createNotification({
      webhookSubscriptionId: sub2.id,
      event: "message.sent",
      payload: { sub: 2, i },
      nextDeliveryAttemptAt: new Date(fairDueAt.getTime() + i),
    });
    await webhookStore.createNotification({
      webhookSubscriptionId: sub3.id,
      event: "message.sent",
      payload: { sub: 3, i },
      nextDeliveryAttemptAt: new Date(fairDueAt.getTime() + 10 + i),
    });
  }
  const fairLeased = await webhookStore.claimDueNotifications!(10, 60_000, {
    maxPerSubscription: 2,
    excludeSubscriptionIds: [sub.id],
  });
  expect(fairLeased.map((n) => n.webhookSubscriptionId)).toEqual([
    sub2.id,
    sub3.id,
    sub2.id,
    sub3.id,
  ]);

  // 5. Atomic receiveInbound + transitionStatus webhook enqueueing & canEnqueueWebhooksWith on strictFirestore
  expect(smsStore.canEnqueueWebhooksWith!(webhookStore)).toBe(true);
  expect(
    smsStore.canEnqueueWebhooksWith!({
      ...webhookStore,
    }),
  ).toBe(false);

  const inboundDev = await deviceStore.create({
    enabled: true,
    fcmToken: "tok-inbound",
    apiKeyHash: "hash-inbound",
  });
  const inboundSub = await webhookStore.createSubscription({
    deliveryUrl: "https://example.com/fs-atomic-hook",
    signingSecret: "sec-atomic",
    events: ["message.received", "message.delivered"],
  });

  const explicitInboundId = crypto.randomUUID();
  const recv1 = await smsStore.receiveInbound!({
    id: explicitInboundId,
    explicitSmsId: true,
    deduplicateByTimestamp: true,
    deviceId: inboundDev.id,
    sender: "+15559000001",
    message: "atomic firestore inbound",
    subject: null,
    attachments: null,
    receivedAt: new Date(1700000500000),
    atomicWebhookEvent: "message.received",
  });
  expect(recv1.created).toBe(true);
  expect(recv1.webhooksEnqueued).toBe(true);

  // Duplicate by explicit smsId does not re-create row, re-increment count, or re-enqueue webhook
  const recvDup = await smsStore.receiveInbound!({
    id: explicitInboundId,
    explicitSmsId: true,
    deduplicateByTimestamp: true,
    deviceId: inboundDev.id,
    sender: "+15559000001",
    message: "atomic firestore inbound",
    subject: null,
    attachments: null,
    receivedAt: new Date(1700000500000),
    atomicWebhookEvent: "message.received",
  });
  expect(recvDup.created).toBe(false);
  expect(recvDup.sms.id).toBe(explicitInboundId);

  // Duplicate by timestamp (new generated id, explicitSmsId: false, deduplicateByTimestamp: true)
  const recvTsDup = await smsStore.receiveInbound!({
    id: crypto.randomUUID(),
    explicitSmsId: false,
    deduplicateByTimestamp: true,
    deviceId: inboundDev.id,
    sender: "+15559000001",
    message: "atomic firestore inbound",
    subject: null,
    attachments: null,
    receivedAt: new Date(1700000500000),
    atomicWebhookEvent: "message.received",
  });
  expect(recvTsDup.created).toBe(false);
  expect(recvTsDup.sms.id).toBe(explicitInboundId);
  expect((await deviceStore.getById(inboundDev.id))?.receivedSmsCount).toBe(1);
  expect(
    (
      await webhookStore.listNotifications({
        webhookSubscriptionId: inboundSub.id,
        event: "message.received",
      })
    ).meta.total,
  ).toBe(1);

  // Atomic transitionStatus webhook enqueueing (strict read-before-write)
  const outboundForAtomic = await smsStore.create({
    id: crypto.randomUUID(),
    deviceId: inboundDev.id,
    message: "outbound atomic",
    type: "SENT",
    recipient: "+15559000002",
  });
  const atomicDelivered = await smsStore.transitionStatus!({
    deviceId: inboundDev.id,
    smsId: outboundForAtomic.id,
    requestedBatchId: null,
    status: "delivered",
    patch: { status: "delivered", deliveredAt: new Date(1700000600000) },
    atomicWebhookEvent: "message.delivered",
  });
  expect(atomicDelivered.transitioned).toBe(true);
  expect(atomicDelivered.webhooksEnqueued).toBe(true);
  expect(
    (
      await webhookStore.listNotifications({
        webhookSubscriptionId: inboundSub.id,
        event: "message.delivered",
      })
    ).meta.total,
  ).toBe(1);

  // 6. Firestore listStalePendingSent keyset cursor pagination across 530 pending SENT docs
  const cursorDev = await deviceStore.create({
    enabled: true,
    fcmToken: "tok-cursor",
    apiKeyHash: "hash-cursor",
  });
  const staleReqAt = new Date(Date.now() - 10_000);
  const created530 = await smsStore.createBatchWithMessages!(
    {
      deviceId: cursorDev.id,
      message: "530 cursor test",
      recipientCount: 530,
      recipientPreview: "+15550000 (+529)",
    },
    Array.from({ length: 530 }, (_, i) => ({
      deviceId: cursorDev.id,
      message: `fs-msg-${i}`,
      type: "SENT" as const,
      recipient: `+15559${String(i).padStart(4, "0")}`,
      status: "pending",
      requestedAt: staleReqAt,
    })),
  );
  expect(created530.messages).toHaveLength(530);

  const collectedIds: string[] = [];
  let fsCursor: { createdAt: Date; id: string } | undefined;
  while (true) {
    const page = await smsStore.listStalePendingSent!(
      cursorDev.id,
      new Date(Date.now() - 2_000),
      250,
      fsCursor,
    );
    if (page.length === 0) break;
    collectedIds.push(...page.map((m) => m.id));
    const last = page[page.length - 1]!;
    fsCursor = { createdAt: last.createdAt, id: last.id };
    if (page.length < 250) break;
  }
  expect(collectedIds).toHaveLength(530);
  expect(new Set(collectedIds).size).toBe(530);
});
