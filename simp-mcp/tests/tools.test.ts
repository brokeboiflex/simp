// simp-mcp is a wrapper over the simp CLI: its tools must be exactly the CLI
// commands, reach the gateway the same way, and return what the CLI prints.
import { afterEach, expect, test } from "bun:test";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { commands, createClient, runCli } from "@anytech/simp-cli";
import { createGateway } from "@anytech/simp-server";
import type {
  NewWebhookSubscription,
  Stores,
  WebhookStore,
  WebhookSubscription,
} from "@brokeboiflex/simp";
import { FieldValue } from "firebase-admin/firestore";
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
  const http = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch: gateway.fetch,
    websocket: gateway.websocket,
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
  return { ...f, gateway, mcp, cli, call };
}

test("tools are exactly the CLI commands, keeping the earlier tool names", async () => {
  const f = await setup();
  const { tools } = await f.mcp.listTools();
  expect(tools).toHaveLength(47);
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

test("Firestore webhook store increments successfulDeliveryCount and deliveryFailureCount", async () => {
  const writes: Array<{ id: string; patch: Record<string, unknown> }> = [];
  const fakeFirestore = {
    collection: () => ({
      doc: (id: string) => ({
        set: async (patch: Record<string, unknown>) => {
          writes.push({ id, patch });
        },
      }),
    }),
  } as any;

  const store = createWebhookStore(fakeFirestore);
  await store.incrementSubscriptionDeliveryStats("sub-1", true);
  await store.incrementSubscriptionDeliveryStats("sub-1", false);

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
    "ui_gesture", "ui_global", "ui_wait", "ui_screenshot",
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
