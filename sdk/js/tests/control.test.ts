import { describe, expect, spyOn, test } from "bun:test";
import { createHmac } from "node:crypto";
import {
  ALL_SCOPES,
  CAPABILITY_SCOPES,
  ControlPlane,
  createCommandTransport,
  createGateway,
  enqueueDeviceEventWebhook,
  FcmClient,
  hashApiKey,
  MAX_CONTROL_BUFFERED_BYTES,
  scopeOf,
  scopes,
  signCommandRecord,
  validateCommand,
  wakeMessage,
  WebhookEvent,
  type DeviceEvent,
  type DeviceStore,
  type NewWebhookNotification,
  type Sms,
  type SmsBatch,
  type SmsStore,
  type SocketPeer,
  type StateStore,
  type WebhookStore,
  type WebhookSubscription,
} from "../src";

import { memoryState, devicesFixture } from "./fixtures";
describe("spec/core control contract", () => {
  test("reads never write: grants, pending commands, a command and events come from a read-only view", async () => {
    const f = devicesFixture(); let now = 1_000_000; const state = memoryState(); let writes = 0;
    const counting: StateStore = { transact: (key, mutate) => { writes++; return state.transact(key, mutate); }, read: (key, view) => state.read(key, view) };
    const cp = new ControlPlane(f.devices, counting, () => now);
    const c = await cp.submit(f.id, { type: "sms.send", params: { smsId: crypto.randomUUID(), smsBatchId: crypto.randomUUID(), message: "hi", recipients: ["+48123456789"] }, idempotencyKey: "read", ttlMs: 1000 });
    writes = 0;
    expect((await cp.capabilities(f.id)).grants).toEqual(["sms"]);
    expect(await cp.pending(f.id)).toHaveLength(1);
    expect(await cp.events(f.id)).toEqual([]);
    now += 1001;
    // Expiry is derived on read and never written back.
    expect(await cp.pending(f.id)).toHaveLength(0);
    expect((await cp.command(f.id, c.id)).status).toBe("expired");
    expect(writes).toBe(0);
    expect(await state.read(`device:${f.id}`, s => s.commands[0].status)).toBe("pending");
  });
  test("registration grants exactly the enrollment's scopes", async () => {
    const f = devicesFixture(); const state = memoryState(); const cp = new ControlPlane(f.devices, state);
    const { token } = await cp.enrollment(["sms"]);
    const { scopes } = await cp.consumeEnrollment(token);
    const registered = await cp.register({ fcmToken: "phone-token", model: "Pixel" }, scopes);
    expect(registered.apiKey).toMatch(/^sk_[\w-]{32}$/);
    expect((await cp.capabilities(registered.device.id)).grants).toEqual(["sms"]);
    expect(cp.register({ fcmToken: "phone-token" }, ["fax" as never])).rejects.toThrow("scopes");
  });
  test("a host may supply enrollment token and device key material it can rebuild without storing", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState());
    const token = createHmac("sha256", "host secret").update("enrollment-1").digest("base64url");
    expect((await cp.enrollment(["sms"], null, token)).token).toBe(token);
    const { scopes } = await cp.consumeEnrollment(token);
    const apiKey = `sk_${createHmac("sha256", "host secret").update(token).digest().subarray(0, 24).toString("base64url")}`;
    const registered = await cp.register({ fcmToken: "phone-token" }, scopes, apiKey);
    expect(registered.apiKey).toBe(apiKey);
    expect(registered.device.apiKeyHash).toBe(hashApiKey(apiKey));
    expect(cp.register({ fcmToken: "phone-token" }, scopes, "sk_short")).rejects.toThrow("24 bytes");
    expect(cp.enrollment(["sms"], null, "short")).rejects.toThrow("32 bytes");
  });
  test("the command transport queues one durable sms.send per SMS id and the wake carries nothing else", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState()); let wakes = 0;
    cp.onQueued = async () => { wakes++; };
    const transport = createCommandTransport(cp);
    const params = { smsId: crypto.randomUUID(), smsBatchId: crypto.randomUUID(), message: "hi", simNumber: 2, recipients: ["+48123456789"] };
    const message = { token: "t", data: { smsData: JSON.stringify(params) }, android: { priority: "high" as const } };
    const [first, again] = [await transport.sendEach([message], f.id), await transport.sendEach([message], f.id)];
    expect(first.successCount).toBe(1); expect(again.responses[0].messageId).toBe(first.responses[0].messageId);
    const pending = await cp.pending(f.id);
    expect(pending).toHaveLength(1);
    expect(JSON.parse(Buffer.from(pending[0].payload, "base64url").toString())).toMatchObject({ type: "sms.send", idempotencyKey: `sms:${params.smsId}`, params });
    expect(wakes).toBe(2);
    expect(wakeMessage("t")).toEqual({ token: "t", data: { simpWake: "1" }, android: { priority: "high" } });
    expect(transport.sendEach([message])).rejects.toThrow("target device");
  });
  test("enrollment is one-use under concurrent registration and expires in 15 minutes", async () => {
    const f = devicesFixture(); let now = 1_000_000;
    const cp = new ControlPlane(f.devices, memoryState(), () => now);
    const { token } = await cp.enrollment(["sms", "voice"]);
    const results = await Promise.allSettled([cp.consumeEnrollment(token), cp.consumeEnrollment(token)]);
    expect(results.filter(r => r.status === "fulfilled")).toHaveLength(1);
    const next = await cp.enrollment(["sms"]); now += 900001;
    expect(cp.consumeEnrollment(next.token)).rejects.toThrow("expired");
  });
  test("advertised voice capability cannot grant voice authority", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState());
    await cp.presence(f.id, ["sms", "voice"], {});
    expect(cp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "preflight" })).rejects.toThrow("grant");
  });
  test("simultaneous retry creates one command; different params with the same key conflict", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState()); await cp.grant(f.id, ["voice"]);
    const input = { type: "voice.dial", params: { number: "+48123456789", mode: "raw" }, idempotencyKey: "once" };
    const results = await Promise.all(Array.from({ length: 10 }, () => cp.submit(f.id, input)));
    expect(new Set(results.map(c => c.id)).size).toBe(1);
    expect(cp.submit(f.id, { ...input, params: { ...input.params, number: "+48123456780" } })).rejects.toThrow("different parameters");
  });
  test("reconnect replays exact signed command; another device's key cannot validate it", async () => {
    const f = devicesFixture(); const state = memoryState(); const cp = new ControlPlane(f.devices, state); await cp.grant(f.id, ["voice"]);
    await cp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "sign" });
    const [delivery] = await cp.pending(f.id);
    const restarted = new ControlPlane(f.devices, state);
    expect((await restarted.pending(f.id))[0]).toEqual(delivery);
    const expected = createHmac("sha256", hashApiKey(f.key)).update(delivery.payload).digest("hex");
    expect(delivery.signature).toBe(expected);
    expect(createHmac("sha256", hashApiKey("other")).update(delivery.payload).digest("hex")).not.toBe(expected);
    expect(JSON.parse(Buffer.from(delivery.payload, "base64url").toString()).deviceId).toBe(f.id);
  });
  test("expiry and scope revocation stop redelivery; failed wake retains commands", async () => {
    const f = devicesFixture(); let now = 1_000_000; const cp = new ControlPlane(f.devices, memoryState(), () => now); await cp.grant(f.id, ["voice"]);
    cp.onQueued = async () => { throw Error("FCM offline"); };
    const c = await cp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "offline", ttlMs: 1000 });
    expect(await cp.pending(f.id)).toHaveLength(1); now += 1001;
    expect(await cp.pending(f.id)).toHaveLength(0); expect((await cp.command(f.id, c.id)).status).toBe("expired");
    await cp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "revoke" }); await cp.grant(f.id, []);
    expect(await cp.pending(f.id)).toHaveLength(0);
  });
  test("another device cannot complete a command and duplicates cannot rewrite its outcome", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState()); await cp.grant(f.id, ["voice"]);
    const other = await cp.register({ fcmToken: "other-tok" }, ["voice"]);
    const c = await cp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "result" });
    expect(cp.complete(other.device.id, { commandId: c.id, status: "succeeded" })).rejects.toThrow("not found");
    expect(cp.complete(crypto.randomUUID(), { commandId: c.id, status: "succeeded" })).rejects.toThrow("missing or disabled");
    await cp.complete(f.id, { commandId: c.id, status: "failed", error: "Shizuku unavailable" });
    expect((await cp.complete(f.id, { commandId: c.id, status: "succeeded" })).status).toBe("failed");
    expect(await cp.pending(f.id)).toHaveLength(0);
  });
  test("event replay deduplicates by ID and preserves its cursor", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState()); await cp.grant(f.id, ["voice"]);
    const event = { id: crypto.randomUUID(), type: "voice.call", data: { callId: crypto.randomUUID(), state: "active", mode: "raw" } };
    const a = await cp.event(f.id, event); const b = await cp.event(f.id, event);
    expect(a.sequence).toBe(b.sequence); expect(await cp.events(f.id, a.sequence)).toHaveLength(0);
  });
  test("rejects non-phone strings, emergency short codes and invalid SIM/TTL values", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState()); await cp.grant(f.id, ["voice"]);
    for (const number of ["112", "911", "*#06#", "+48123456789\r\nX-Evil: yes"]) {
      expect(cp.submit(f.id, { type: "voice.dial", params: { number, mode: "raw" }, idempotencyKey: number })).rejects.toThrow();
    }
    expect(cp.submit(f.id, { type: "voice.dial", params: { number: "+48123456789", mode: "raw", simNumber: 0 }, idempotencyKey: "sim" })).rejects.toThrow("SIM");
  });
  test("mms.send needs the sms grant, allows the 24 h SMS TTL and carries attachment metadata, never bytes", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState());
    const attachment = { id: crypto.randomUUID(), contentType: "image/png", name: null, size: 10 };
    const params = { smsId: crypto.randomUUID(), smsBatchId: crypto.randomUUID(), message: "", recipients: ["+48123456789"], subject: "s", attachments: [attachment] };
    expect((await cp.submit(f.id, { type: "mms.send", params, idempotencyKey: "mms", ttlMs: 86400000 })).scope).toBe("sms");
    await expect(cp.submit(f.id, { type: "mms.send", params, idempotencyKey: "ttl", ttlMs: 86400001 })).rejects.toThrow("TTL");
    for (const bad of [{ ...params, attachments: [] }, { ...params, attachments: [{ ...attachment, data: "AA==" }] },
      { ...params, attachments: [{ ...attachment, contentType: "Image/PNG" }] }, { ...params, attachments: [{ ...attachment, size: 0 }] },
      { ...params, subject: "" }, { ...params, message: undefined }])
      await expect(cp.submit(f.id, { type: "mms.send", params: bad, idempotencyKey: crypto.randomUUID() })).rejects.toThrow("Invalid MMS command");
    await cp.grant(f.id, ["voice"]);
    await expect(cp.submit(f.id, { type: "mms.send", params, idempotencyKey: "no-grant" })).rejects.toThrow("no sms grant");
  });

  test("all seven scopes work in enrollment, registration, and grants; unknown or duplicate scopes fail", async () => {
    expect(ALL_SCOPES).toEqual(["sms", "voice", "notifications", "signals", "ui", "screen", "data"]);
    expect(CAPABILITY_SCOPES).toEqual(["sms", "voice", "notifications", "signals", "ui", "screen", "data"]);
    expect(scopes(["sms", "voice", "notifications", "signals", "ui", "screen", "data"])).toEqual(["sms", "voice", "notifications", "signals", "ui", "screen", "data"]);
    expect(scopes([])).toEqual([]);
    expect(() => scopes(["notifications", "notifications"])).toThrow("repeat");
    expect(() => scopes(["ui", "ui"])).toThrow("repeat");
    expect(() => scopes(["screen", "screen"])).toThrow("repeat");
    expect(() => scopes(["data", "data"])).toThrow("repeat");
    expect(() => scopes(["sms", "camera"])).toThrow("scopes");
    expect(() => scopes("sms")).toThrow("scopes");
    expect(scopeOf("notifications.list")).toBe("notifications");
    expect(scopeOf("notifications.action")).toBe("notifications");
    expect(scopeOf("signals.call_log")).toBe("signals");
    expect(scopeOf("ui.tree")).toBe("ui");
    expect(scopeOf("ui.screenshot")).toBe("ui");
    expect(scopeOf("screen.start")).toBe("screen");
    expect(scopeOf("screen.stop")).toBe("screen");
    expect(scopeOf("screen.session")).toBe("screen");
    expect(scopeOf("data.contacts.list")).toBe("data");
    expect(scopeOf("data.files.pull")).toBe("data");
    expect(scopeOf("data.apps.install")).toBe("data");
    expect(scopeOf("mms.send")).toBe("sms");
    expect(scopeOf("voice.dial")).toBe("voice");
    expect(scopeOf("unknown.op")).toBeUndefined();

    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState());
    const { token } = await cp.enrollment(["sms", "voice", "notifications", "signals", "ui", "screen", "data"]);
    const consumed = await cp.consumeEnrollment(token);
    expect(consumed.scopes).toEqual(["sms", "voice", "notifications", "signals", "ui", "screen", "data"]);
    const registered = await cp.register({ fcmToken: "phone-token" }, consumed.scopes);
    expect((await cp.capabilities(registered.device.id)).grants).toEqual(["sms", "voice", "notifications", "signals", "ui", "screen", "data"]);
    await cp.grant(registered.device.id, ["notifications", "signals", "ui", "screen"]);
    expect((await cp.capabilities(registered.device.id)).grants).toEqual(["notifications", "signals", "ui", "screen"]);
    await expect(cp.grant(registered.device.id, ["signals", "signals"])).rejects.toThrow("repeat");
    await expect(cp.enrollment(["bogus"])).rejects.toThrow("scopes");
  });

  test("notifications.* commands validate parameters, TTL, grants, and advertised capabilities", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState());
    // Advertised notifications capability without server grant still fails with 403.
    await cp.presence(f.id, ["sms", "notifications"], {});
    await expect(cp.submit(f.id, { type: "notifications.list", params: {}, idempotencyKey: "no-grant" })).rejects.toThrow("no notifications grant");

    await cp.grant(f.id, ["notifications"]);
    expect((await cp.submit(f.id, { type: "notifications.list", params: {}, idempotencyKey: "nl-1", ttlMs: 1000 })).scope).toBe("notifications");
    expect((await cp.submit(f.id, { type: "notifications.list", params: { packageName: "com.example_app-1.test", includeOngoing: true, limit: 100 }, idempotencyKey: "nl-2", ttlMs: 300000 })).scope).toBe("notifications");
    expect((await cp.submit(f.id, { type: "notifications.dismiss", params: { key: "0|com.example|1|null|10001" }, idempotencyKey: "nd-1" })).scope).toBe("notifications");
    expect((await cp.submit(f.id, { type: "notifications.configure", params: { allowPackages: [], denyPackages: ["com.spam.app"], includeOngoing: false, maxTextLength: 64 }, idempotencyKey: "nc-1" })).scope).toBe("notifications");
    expect((await cp.submit(f.id, { type: "notifications.configure", params: { allowPackages: Array.from({ length: 100 }, (_, i) => `com.app.${i}`), maxTextLength: 2000 }, idempotencyKey: "nc-2" })).scope).toBe("notifications");

    // TTL limits (1000..300000 for notifications)
    for (const ttlMs of [999, 300001, 1500.5]) {
      expect(() => validateCommand({ type: "notifications.list", params: {}, idempotencyKey: "ttl", ttlMs })).toThrow("TTL");
    }

    // Invalid notifications.list params
    for (const bad of [
      { packageName: "" },
      { packageName: "com.bad space" },
      { packageName: "com.bad/slash" },
      { packageName: "a".repeat(257) },
      { packageName: 123 },
      { includeOngoing: "true" },
      { limit: 0 },
      { limit: 101 },
      { limit: 1.5 },
      { unknownField: true },
    ]) {
      expect(() => validateCommand({ type: "notifications.list", params: bad as any, idempotencyKey: "bad-nl" })).toThrow();
    }

    // Invalid notifications.dismiss params
    for (const bad of [
      {},
      { key: "" },
      { key: "   " },
      { key: "\t" },
      { key: "x".repeat(513) },
      { key: "bad\rkey" },
      { key: "bad\nkey" },
      { key: "bad\u0000key" },
      { key: 42 },
      { key: "ok", extra: 1 },
    ]) {
      expect(() => validateCommand({ type: "notifications.dismiss", params: bad as any, idempotencyKey: "bad-nd" })).toThrow();
    }
    for (const blankKey of ["   ", "\t"]) {
      await expect(
        cp.submit(f.id, { type: "notifications.dismiss", params: { key: blankKey }, idempotencyKey: `blank-${blankKey.length}` }),
      ).rejects.toMatchObject({ status: 400, message: "Invalid key" });
    }

    // Invalid notifications.configure params
    for (const bad of [
      {},
      { allowPackages: Array.from({ length: 101 }, (_, i) => `com.app.${i}`) },
      { denyPackages: Array.from({ length: 101 }, (_, i) => `com.app.${i}`) },
      { allowPackages: ["com.dup.app", "com.dup.app"] },
      { denyPackages: ["com.dup.app", "com.dup.app"] },
      { allowPackages: ["bad package"] },
      { denyPackages: "com.app" },
      { includeOngoing: 1 },
      { maxTextLength: 63 },
      { maxTextLength: 2001 },
      { maxTextLength: 100.5 },
      { includeOngoing: true, unknownField: 1 },
    ]) {
      expect(() => validateCommand({ type: "notifications.configure", params: bad as any, idempotencyKey: "bad-nc" })).toThrow();
    }
    for (const field of ["allowPackages", "denyPackages"] as const) {
      await expect(
        cp.submit(f.id, { type: "notifications.configure", params: { [field]: ["com.dup.app", "com.dup.app"] }, idempotencyKey: `dup-${field}` }),
      ).rejects.toMatchObject({ status: 400, message: `Duplicate package name in ${field}` });
    }
    // None of the rejected dismiss/configure calls queued commands.
    expect(await cp.pending(f.id)).toHaveLength(5);

    // Grant present, but phone advertised only sms -> 400.
    await cp.presence(f.id, ["sms"], {});
    await expect(cp.submit(f.id, { type: "notifications.list", params: {}, idempotencyKey: "unadvertised" })).rejects.toThrow("does not provide notifications");
  });

  test("signals.* commands validate parameters, TTL, grants, and advertised capabilities", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState());
    await cp.presence(f.id, ["sms", "signals"], {});
    await expect(cp.submit(f.id, { type: "signals.status", params: {}, idempotencyKey: "no-grant" })).rejects.toThrow("no signals grant");

    await cp.grant(f.id, ["signals"]);
    expect((await cp.submit(f.id, { type: "signals.status", params: {}, idempotencyKey: "ss-1", ttlMs: 1000 })).scope).toBe("signals");
    expect((await cp.submit(f.id, { type: "signals.call_log", params: {}, idempotencyKey: "cl-1", ttlMs: 300000 })).scope).toBe("signals");
    expect((await cp.submit(f.id, {
      type: "signals.call_log",
      params: { since: 1000, until: 1000, afterId: 0, type: "missed", number: "+48123456789", limit: 100, order: "asc" },
      idempotencyKey: "cl-2",
    })).scope).toBe("signals");
    for (const type of ["incoming", "outgoing", "missed", "rejected", "blocked", "voicemail", "all"]) {
      expect(validateCommand({ type: "signals.call_log", params: { type }, idempotencyKey: `cl-${type}` })).toBe("signals");
    }
    expect((await cp.submit(f.id, {
      type: "signals.sms_log",
      params: { since: 0, until: 5000, afterId: 10, box: "inbox", address: "BankAlert", limit: 1, order: "desc", maxBodyLength: 0 },
      idempotencyKey: "sl-1",
    })).scope).toBe("signals");
    for (const box of ["inbox", "sent", "draft", "outbox", "failed", "all"]) {
      expect(validateCommand({ type: "signals.sms_log", params: { box, maxBodyLength: 2000 }, idempotencyKey: `sl-${box}` })).toBe("signals");
    }

    // TTL limits (1000..300000 for signals)
    for (const ttlMs of [999, 300001, 2000.5]) {
      expect(() => validateCommand({ type: "signals.status", params: {}, idempotencyKey: "ttl", ttlMs })).toThrow("TTL");
    }

    // signals.status rejects unknown fields
    expect(() => validateCommand({ type: "signals.status", params: { extra: true }, idempotencyKey: "bad-ss" })).toThrow();

    // Invalid signals.call_log params
    for (const bad of [
      { since: -1 },
      { since: 1.5 },
      { until: -1 },
      { since: 2000, until: 1000 },
      { afterId: -1 },
      { afterId: Number.MAX_SAFE_INTEGER + 1 },
      { type: "dialing" },
      { number: "" },
      { number: "1".repeat(65) },
      { number: "123\n456" },
      { number: "123\r456" },
      { number: "123\u0000456" },
      { limit: 0 },
      { limit: 101 },
      { order: "ascending" },
      { extra: 1 },
    ]) {
      expect(() => validateCommand({ type: "signals.call_log", params: bad as any, idempotencyKey: "bad-cl" })).toThrow();
    }

    // Invalid signals.sms_log params
    for (const bad of [
      { since: -1 },
      { until: "100" },
      { since: 500, until: 499 },
      { afterId: 1.2 },
      { box: "trash" },
      { address: "" },
      { address: "a".repeat(65) },
      { address: "foo\nbar" },
      { address: "foo\rbar" },
      { address: "foo\u0000bar" },
      { limit: 0 },
      { limit: 101 },
      { order: "latest" },
      { maxBodyLength: -1 },
      { maxBodyLength: 2001 },
      { maxBodyLength: 50.5 },
      { extra: 1 },
    ]) {
      expect(() => validateCommand({ type: "signals.sms_log", params: bad as any, idempotencyKey: "bad-sl" })).toThrow();
    }

    // Cross-scope isolation: notifications grant cannot run signals commands.
    await cp.grant(f.id, ["notifications"]);
    await expect(cp.submit(f.id, { type: "signals.status", params: {}, idempotencyKey: "wrong-scope" })).rejects.toThrow("no signals grant");
  });

  test("UTF-8 byte limits apply to commands (32 KiB), results (128 KiB), health (16 KiB), and events (8 KiB)", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState());
    await cp.grant(f.id, ["sms", "notifications", "signals"]);

    // Command: 11,000 CJK chars = 11,000 UTF-16 code units (< 32768) but 33,000 UTF-8 bytes (> 32768).
    const cjkCmd = {
      type: "sms.send",
      params: { smsId: crypto.randomUUID(), smsBatchId: crypto.randomUUID(), message: "中".repeat(11000), recipients: ["+48123456789"] },
      idempotencyKey: "utf8-cmd",
    };
    expect(JSON.stringify(cjkCmd).length).toBeLessThan(32768);
    expect(() => validateCommand(cjkCmd)).toThrow("Command too large");

    // Result: 120 KiB accepted; >128 KiB ASCII rejected; multi-byte UTF-8 >128 KiB rejected.
    const c1 = await cp.submit(f.id, { type: "signals.call_log", params: {}, idempotencyKey: "res-ok" });
    const done = await cp.complete(f.id, { commandId: c1.id, status: "succeeded", result: { entries: "a".repeat(120_000) } });
    expect(done.status).toBe("succeeded");

    const c2 = await cp.submit(f.id, { type: "signals.call_log", params: {}, idempotencyKey: "res-big" });
    await expect(cp.complete(f.id, { commandId: c2.id, status: "succeeded", result: { entries: "a".repeat(131_072) } })).rejects.toThrow("Result too large");
    const cjkResult = { commandId: c2.id, status: "succeeded" as const, result: { entries: "中".repeat(45_000) } };
    expect(JSON.stringify(cjkResult).length).toBeLessThan(131_072);
    await expect(cp.complete(f.id, cjkResult)).rejects.toThrow("Result too large");

    // Health: 15 KiB accepted; >16 KiB ASCII rejected; multi-byte UTF-8 >16 KiB rejected.
    await cp.presence(f.id, ["sms", "notifications", "signals"], { info: "a".repeat(15_000) });
    await expect(cp.presence(f.id, undefined, { info: "a".repeat(16_384) })).rejects.toThrow("Health too large");
    const cjkHealth = { info: "中".repeat(6_000) };
    expect(JSON.stringify(cjkHealth).length).toBeLessThan(16_384);
    await expect(cp.presence(f.id, undefined, cjkHealth)).rejects.toThrow("Health too large");

    // Event: exact 8192 UTF-8 bytes accepted, 8193 bytes rejected, multi-byte UTF-8 >8192 bytes rejected.
    const baseEvent = { id: crypto.randomUUID(), type: "notifications.posted", data: { key: "k", packageName: "com.app", postTime: 1, text: "" } };
    const overhead = Buffer.byteLength(JSON.stringify(baseEvent), "utf8");
    const exactOk = await cp.event(f.id, { ...baseEvent, data: { ...baseEvent.data, text: "a".repeat(8192 - overhead) } });
    expect(exactOk.sequence).toBe(1);
    await expect(cp.event(f.id, { ...baseEvent, id: crypto.randomUUID(), data: { ...baseEvent.data, text: "a".repeat(8193 - overhead) } })).rejects.toThrow("Event too large");
    const cjkEvent = { id: crypto.randomUUID(), type: "notifications.posted", data: { key: "k", packageName: "com.app", postTime: 1, text: "中".repeat(3000) } };
    expect(JSON.stringify(cjkEvent).length).toBeLessThan(8192);
    await expect(cp.event(f.id, cjkEvent)).rejects.toThrow("Event too large");
  });

  test("new event types validate fields, enforce per-scope grants, dedupe case-insensitively, fire onEvent once, and filter cleanly without writes", async () => {
    const f = devicesFixture(); let now = 5_000_000; const state = memoryState(); let writes = 0;
    const counting: StateStore = { transact: (key, mutate) => { writes++; return state.transact(key, mutate); }, read: (key, view) => state.read(key, view) };
    const cp = new ControlPlane(f.devices, counting, () => now);
    const seen: Array<[string, DeviceEvent]> = [];
    cp.onEvent = (deviceId, event) => { seen.push([deviceId, event]); };

    // Scope isolation: signals grant cannot publish notifications.posted or voice.call.
    await cp.grant(f.id, ["signals"]);
    await expect(cp.event(f.id, { id: crypto.randomUUID(), type: "notifications.posted", data: { key: "k1", packageName: "com.app", postTime: 100 } })).rejects.toThrow("no notifications grant");
    await expect(cp.event(f.id, { id: crypto.randomUUID(), type: "voice.call", data: { callId: "c1", state: "active", mode: "raw" } })).rejects.toThrow("no voice grant");

    // Grant all scopes for validation & mixed-stream tests.
    await cp.grant(f.id, ["voice", "notifications", "signals"]);

    // Invalid payloads for all three new event types + unknown type / bad id.
    for (const bad of [
      { id: "not-a-uuid", type: "notifications.posted", data: { key: "k", packageName: "com.app", postTime: 1 } },
      { id: crypto.randomUUID(), type: "notifications.unknown", data: {} },
      { id: crypto.randomUUID(), type: "notifications.posted", data: { key: "", packageName: "com.app", postTime: 1 } },
      { id: crypto.randomUUID(), type: "notifications.posted", data: { key: "   ", packageName: "com.app", postTime: 1 } },
      { id: crypto.randomUUID(), type: "notifications.posted", data: { key: "\t", packageName: "com.app", postTime: 1 } },
      { id: crypto.randomUUID(), type: "notifications.posted", data: { key: "k\n1", packageName: "com.app", postTime: 1 } },
      { id: crypto.randomUUID(), type: "notifications.posted", data: { key: "k", packageName: "bad pkg", postTime: 1 } },
      { id: crypto.randomUUID(), type: "notifications.posted", data: { key: "k", packageName: "com.app", postTime: -1 } },
      { id: crypto.randomUUID(), type: "notifications.removed", data: { key: "   ", packageName: "com.app", removedAt: 10 } },
      { id: crypto.randomUUID(), type: "notifications.removed", data: { key: "\t", packageName: "com.app", removedAt: 10 } },
      { id: crypto.randomUUID(), type: "notifications.removed", data: { key: "k", packageName: "com.app", removedAt: 1.5 } },
      { id: crypto.randomUUID(), type: "notifications.removed", data: { key: "k", packageName: "com.app", removedAt: 10, reason: "bogus" } },
      { id: crypto.randomUUID(), type: "signals.status", data: { collectedAt: -1, reason: "initial", battery: {}, network: {}, sims: [] } },
      { id: crypto.randomUUID(), type: "signals.status", data: { collectedAt: 10, reason: "manual", battery: {}, network: {}, sims: [] } },
      { id: crypto.randomUUID(), type: "signals.status", data: { collectedAt: 10, reason: "battery", battery: [], network: {}, sims: [] } },
      { id: crypto.randomUUID(), type: "signals.status", data: { collectedAt: 10, reason: "network", battery: {}, network: null, sims: [] } },
      { id: crypto.randomUUID(), type: "signals.status", data: { collectedAt: 10, reason: "sim", battery: {}, network: {}, sims: {} } },
    ]) {
      await expect(cp.event(f.id, bad as any)).rejects.toMatchObject({ status: 400 });
    }

    // Store mixed event types and verify shared monotonic sequence + case-insensitive UUID dedup + onEvent once.
    const rawId = crypto.randomUUID().toUpperCase();
    const e1 = await cp.event(f.id, { id: rawId, type: "notifications.posted", data: { key: "0|com.chat|1", packageName: "com.chat", postTime: 1000, title: "Hi" } });
    now += 500;
    const e1Dup = await cp.event(f.id, { id: rawId.toLowerCase(), type: "notifications.posted", data: { key: "0|com.chat|1", packageName: "com.chat", postTime: 1000, title: "Hi" } });
    expect(e1.id).toBe(rawId.toLowerCase());
    expect(e1Dup).toEqual(e1);
    expect(e1Dup.sequence).toBe(1);
    expect(e1Dup.createdAt).toBe(e1.createdAt);

    const e2 = await cp.event(f.id, { id: crypto.randomUUID(), type: "notifications.removed", data: { key: "0|com.chat|1", packageName: "com.chat", removedAt: 2000, reason: "cancel" } });
    const e3 = await cp.event(f.id, { id: crypto.randomUUID(), type: "signals.status", data: { collectedAt: 3000, reason: "battery", battery: { level: 50 }, network: { connected: true }, sims: [] } });
    const e4 = await cp.event(f.id, { id: crypto.randomUUID(), type: "voice.call", data: { callId: "call-1", state: "active", mode: "raw" } });
    const e5 = await cp.event(f.id, { id: crypto.randomUUID(), type: "notifications.posted", data: { key: "0|com.chat|2", packageName: "com.chat", postTime: 4000 } });

    expect([e1.sequence, e2.sequence, e3.sequence, e4.sequence, e5.sequence]).toEqual([1, 2, 3, 4, 5]);
    expect(seen).toHaveLength(5);
    expect(seen.map(([, ev]) => ev.id)).toEqual([e1.id, e2.id, e3.id, e4.id, e5.id]);

    // Read-only filtering by type preserves original sequence and performs 0 writes.
    writes = 0;
    const posted = await cp.events(f.id, 0, "notifications.posted");
    expect(posted.map(e => e.sequence)).toEqual([1, 5]);
    expect((await cp.events(f.id, 1, "notifications.posted")).map(e => e.sequence)).toEqual([5]);
    expect((await cp.events(f.id, 0, "signals.status")).map(e => e.sequence)).toEqual([3]);
    expect((await cp.events(f.id, 0, "notifications.removed")).map(e => e.sequence)).toEqual([2]);
    expect((await cp.events(f.id, 0, "voice.call")).map(e => e.sequence)).toEqual([4]);
    expect(await cp.events(f.id, 0, "voice.health")).toEqual([]);
    expect(writes).toBe(0);

    // Invalid / empty / wildcard type filters throw 400.
    for (const badType of ["", "notifications.*", "*", "unknown.event"]) {
      await expect(cp.events(f.id, 0, badType)).rejects.toThrow("Invalid event type");
    }
  });

  test("onEvent errors (sync throw or async rejection) never fail durable event commit or re-fire on replay", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState());
    await cp.grant(f.id, ["notifications"]);
    let calls = 0;

    cp.onEvent = () => { calls++; throw new Error("sync observer boom"); };
    const id1 = crypto.randomUUID();
    const e1 = await cp.event(f.id, { id: id1, type: "notifications.posted", data: { key: "k1", packageName: "com.app", postTime: 1 } });
    expect(e1.sequence).toBe(1);
    expect(await cp.event(f.id, { id: id1.toUpperCase(), type: "notifications.posted", data: { key: "k1", packageName: "com.app", postTime: 1 } })).toEqual(e1);
    expect(calls).toBe(1);

    cp.onEvent = async () => { calls++; throw new Error("async observer boom"); };
    const id2 = crypto.randomUUID();
    const e2 = await cp.event(f.id, { id: id2, type: "notifications.posted", data: { key: "k2", packageName: "com.app", postTime: 2 } });
    expect(e2.sequence).toBe(2);
    expect(await cp.event(f.id, { id: id2, type: "notifications.posted", data: { key: "k2", packageName: "com.app", postTime: 2 } })).toEqual(e2);
    expect(calls).toBe(2);
    expect((await cp.events(f.id)).map(e => e.id)).toEqual([id1, id2]);
  });

  test("pending queue stops at 429 before starving 16 KiB health or 128 KiB completion, and preserves the just-completed command", async () => {
    const f = devicesFixture(); const state = memoryState();
    const cp = new ControlPlane(f.devices, state);
    await cp.grant(f.id, ["sms", "notifications", "signals"]);

    // Fill the pending queue with ~30 KB commands until 429 triggers.
    const queued: string[] = [];
    const bigMsg = "m".repeat(30_000);
    let hit429 = false;
    for (let i = 0; i < 40; i++) {
      try {
        const c = await cp.submit(f.id, {
          type: "sms.send",
          params: { smsId: crypto.randomUUID(), smsBatchId: crypto.randomUUID(), message: bigMsg, recipients: ["+48123456789"] },
          idempotencyKey: `big-${i}`,
          ttlMs: 86400000,
        });
        queued.push(c.id);
      } catch (err: any) {
        expect(err.status).toBe(429);
        hit429 = true;
        break;
      }
    }
    expect(hit429).toBe(true);
    expect(queued.length).toBeGreaterThanOrEqual(20);

    // A full 16 KiB health update still succeeds at pending saturation.
    const healthOverhead = Buffer.byteLength(JSON.stringify({ h: "" }), "utf8");
    await cp.presence(f.id, ["sms", "notifications", "signals"], { h: "x".repeat(16_384 - healthOverhead) });
    expect((await cp.capabilities(f.id)).health.h.length).toBe(16_384 - healthOverhead);

    // Completing a pending command with an exact 128 KiB result succeeds AND remains readable (not 404).
    const targetId = queued[0];
    const resBase = { commandId: targetId, status: "succeeded" as const, result: { d: "" } };
    const resPayload = "r".repeat(131_072 - Buffer.byteLength(JSON.stringify(resBase), "utf8"));
    const done = await cp.complete(f.id, { ...resBase, result: { d: resPayload } });
    expect(done.status).toBe("succeeded");
    const fetched = await cp.command(f.id, targetId);
    expect(fetched.status).toBe("succeeded");
    expect((fetched.result as any).d.length).toBe(resPayload.length);
    const bytes = await state.read(`device:${f.id}`, s => Buffer.byteLength(JSON.stringify(s), "utf8"));
    expect(bytes).toBeLessThanOrEqual(900_000);
  });

  test("heavy event history (~700 KiB) plus repeated 128 KiB completions stay under 900 KiB and preserve the just-completed command", async () => {
    const f = devicesFixture(); const state = memoryState();
    const cp = new ControlPlane(f.devices, state);
    await cp.grant(f.id, ["notifications", "signals"]);

    // Fill ~700 KiB of events (95 events x ~7.5 KB each).
    const body = "e".repeat(7_500);
    for (let i = 0; i < 95; i++) {
      await cp.event(f.id, {
        id: crypto.randomUUID(),
        type: "notifications.posted",
        data: { key: `k-${i}`, packageName: "com.app", postTime: i, text: body },
      });
    }

    // Queue and complete 8 commands with 128 KiB results; each completion must be readable and state <= 900 KB.
    for (let i = 0; i < 8; i++) {
      const cmd = await cp.submit(f.id, { type: "signals.call_log", params: { limit: 100 }, idempotencyKey: `repeat-${i}` });
      const base = { commandId: cmd.id, status: "succeeded" as const, result: { rows: "" } };
      const rows = "x".repeat(131_072 - Buffer.byteLength(JSON.stringify(base), "utf8"));
      await cp.complete(f.id, { ...base, result: { rows } });
      const fetched = await cp.command(f.id, cmd.id);
      expect(fetched.status).toBe("succeeded");
      expect((fetched.result as any).rows.length).toBe(rows.length);
      const docBytes = await state.read(`device:${f.id}`, s => Buffer.byteLength(JSON.stringify(s), "utf8"));
      expect(docBytes).toBeLessThanOrEqual(900_000);
    }
  });

  test("notifications.action validates key, actionIndex, replyText, TTL, grants, and advertised capabilities", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState());
    // Advertised notifications capability without server grant still fails with 403.
    await cp.presence(f.id, ["sms", "notifications"], {});
    await expect(
      cp.submit(f.id, { type: "notifications.action", params: { key: "0|com.chat|1", actionIndex: 0 }, idempotencyKey: "na-no-grant" }),
    ).rejects.toThrow("no notifications grant");

    await cp.grant(f.id, ["notifications"]);

    // Valid button actions (without replyText) and inline replies (single-line, multi-line \n and \r\n, max length 2000).
    const btn0 = await cp.submit(f.id, {
      type: "notifications.action",
      params: { key: "0|com.chat|1", actionIndex: 0 },
      idempotencyKey: "na-btn-0",
      ttlMs: 1000,
    });
    expect(btn0.scope).toBe("notifications");
    expect(btn0.params).toEqual({ key: "0|com.chat|1", actionIndex: 0 });

    const btn19 = await cp.submit(f.id, {
      type: "notifications.action",
      params: { key: "0|com.chat|1", actionIndex: 19 },
      idempotencyKey: "na-btn-19",
      ttlMs: 300000,
    });
    expect(btn19.scope).toBe("notifications");

    const replyMulti = await cp.submit(f.id, {
      type: "notifications.action",
      params: { key: "0|com.chat|1", actionIndex: 1, replyText: "Line 1\nLine 2\r\nLine 3" },
      idempotencyKey: "na-reply-multi",
    });
    expect(replyMulti.params.replyText).toBe("Line 1\nLine 2\r\nLine 3");

    const replyMax = await cp.submit(f.id, {
      type: "notifications.action",
      params: { key: "0|com.chat|1", actionIndex: 2, replyText: "r".repeat(2000) },
      idempotencyKey: "na-reply-max",
    });
    expect(replyMax.scope).toBe("notifications");

    // TTL limits (1000..300000 for notifications)
    for (const ttlMs of [999, 300001, 1500.5]) {
      expect(() =>
        validateCommand({ type: "notifications.action", params: { key: "k", actionIndex: 0 }, idempotencyKey: "ttl", ttlMs }),
      ).toThrow("TTL");
    }

    // Invalid key
    for (const bad of [
      { actionIndex: 0 },
      { key: "", actionIndex: 0 },
      { key: "   ", actionIndex: 0 },
      { key: "\t", actionIndex: 0 },
      { key: "x".repeat(513), actionIndex: 0 },
      { key: "bad\rkey", actionIndex: 0 },
      { key: "bad\nkey", actionIndex: 0 },
      { key: "bad\u0000key", actionIndex: 0 },
      { key: 42, actionIndex: 0 },
    ]) {
      expect(() => validateCommand({ type: "notifications.action", params: bad as any, idempotencyKey: "bad-key" })).toThrow("Invalid key");
    }

    // Invalid actionIndex
    for (const bad of [
      { key: "k" },
      { key: "k", actionIndex: -1 },
      { key: "k", actionIndex: 20 },
      { key: "k", actionIndex: 1.5 },
      { key: "k", actionIndex: "0" },
      { key: "k", actionIndex: null },
      { key: "k", actionIndex: Number.NaN },
    ]) {
      expect(() => validateCommand({ type: "notifications.action", params: bad as any, idempotencyKey: "bad-idx" })).toThrow("Invalid actionIndex");
    }

    // Invalid replyText
    for (const bad of [
      { key: "k", actionIndex: 0, replyText: "" },
      { key: "k", actionIndex: 0, replyText: "   " },
      { key: "k", actionIndex: 0, replyText: "\n\r\t " },
      { key: "k", actionIndex: 0, replyText: "hi\u0000there" },
      { key: "k", actionIndex: 0, replyText: "r".repeat(2001) },
      { key: "k", actionIndex: 0, replyText: null },
      { key: "k", actionIndex: 0, replyText: 123 },
      { key: "k", actionIndex: 0, replyText: true },
    ]) {
      expect(() => validateCommand({ type: "notifications.action", params: bad as any, idempotencyKey: "bad-reply" })).toThrow("Invalid replyText");
    }

    // Unknown parameters rejected
    for (const bad of [
      { key: "k", actionIndex: 0, extra: true },
      { key: "k", actionIndex: 0, replyText: "ok", unknown: 1 },
    ]) {
      expect(() => validateCommand({ type: "notifications.action", params: bad as any, idempotencyKey: "bad-extra" })).toThrow("Unknown notifications.action parameter");
    }

    // None of the invalid inputs queued commands (only the 4 valid ones).
    expect(await cp.pending(f.id)).toHaveLength(4);

    // Grant present, but phone advertised only sms -> 400.
    await cp.presence(f.id, ["sms"], {});
    await expect(
      cp.submit(f.id, { type: "notifications.action", params: { key: "k", actionIndex: 0 }, idempotencyKey: "na-unadvertised" }),
    ).rejects.toThrow("does not provide notifications");
  });

  test("WebhookEvent includes all 11 events and enqueueDeviceEventWebhook builds exact spec payload", async () => {
    expect(WebhookEvent).toEqual({
      MESSAGE_RECEIVED: "message.received",
      MESSAGE_SENT: "message.sent",
      MESSAGE_DELIVERED: "message.delivered",
      MESSAGE_FAILED: "message.failed",
      MESSAGE_STATUS: "message.status",
      NOTIFICATIONS_POSTED: "notifications.posted",
      NOTIFICATIONS_REMOVED: "notifications.removed",
      SIGNALS_STATUS: "signals.status",
      VOICE_CALL: "voice.call",
      VOICE_HEALTH: "voice.health",
      SCREEN_SESSION: "screen.session",
    });

    const created: NewWebhookNotification[] = [];
    let subscribers: WebhookSubscription[] = [];
    const store = {
      listActiveSubscriptionsForEvent: async () => subscribers,
      createNotification: async (input: NewWebhookNotification) => {
        created.push(input);
        return { id: crypto.randomUUID(), ...input } as any;
      },
    } as unknown as WebhookStore;

    const deviceId = crypto.randomUUID();
    const event: DeviceEvent = {
      id: crypto.randomUUID(),
      sequence: 42,
      type: "notifications.posted",
      data: { key: "0|com.chat|1", packageName: "com.chat", postTime: 1700000000000, title: "Hi" },
      createdAt: 1700000000123,
    };

    // No subscribers -> no notifications inserted.
    await enqueueDeviceEventWebhook(store, deviceId.toUpperCase(), event);
    expect(created).toHaveLength(0);

    // Two subscribers -> one notification each with lowercase deviceId and smsId: null.
    subscribers = [
      { id: crypto.randomUUID(), isActive: true, events: ["notifications.posted"] } as WebhookSubscription,
      { id: crypto.randomUUID(), isActive: true, events: ["notifications.posted", "signals.status"] } as WebhookSubscription,
    ];
    await enqueueDeviceEventWebhook(store, deviceId.toUpperCase(), event);
    expect(created).toHaveLength(2);
    for (let i = 0; i < 2; i++) {
      expect(created[i]).toMatchObject({
        webhookSubscriptionId: subscribers[i].id,
        event: "notifications.posted",
        smsId: null,
        payload: {
          event: "notifications.posted",
          deviceId: deviceId.toLowerCase(),
          eventId: event.id,
          sequence: 42,
          data: event.data,
          createdAt: 1700000000123,
        },
      });
      expect(created[i].nextDeliveryAttemptAt).toBeInstanceOf(Date);
    }
  });

  test("ui.* commands validate parameters, boundaries, TTL, grants, advertised capabilities, and emit no event types", async () => {
    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState());
    // Advertised ui capability without server grant still fails with 403.
    await cp.presence(f.id, ["sms", "ui"], {});
    await expect(
      cp.submit(f.id, { type: "ui.tree", params: {}, idempotencyKey: "ui-no-grant" }),
    ).rejects.toThrow("no ui grant");

    await cp.grant(f.id, ["ui"]);

    // ui emits zero stored device event types.
    await expect(
      cp.event(f.id, { id: crypto.randomUUID(), type: "ui.tree", data: {} }),
    ).rejects.toMatchObject({ status: 400, message: "Invalid event" });
    await expect(cp.events(f.id, 0, "ui.tree")).rejects.toThrow("Invalid event type");

    // Positive + boundary cases for all 9 ui.* commands.
    const valid: Array<[string, Record<string, any>, number?]> = [
      ["ui.tree", {}, 1000],
      ["ui.tree", { format: "text", singleWindow: true, includeInvisible: true, includeOccluded: true, maxDepth: 1, maxNodes: 1, packageName: "com.example_app-1.test" }, 300000],
      ["ui.tree", { format: "json", maxDepth: 50, maxNodes: 500 }],
      ["ui.find", { textContains: "OK", limit: 1 }],
      ["ui.find", { text: "Line1\nLine2", description: "Submit", descriptionContains: "sub", hint: "Email", resourceId: "btn_ok", className: "Button", packageName: "com.example.app", clickable: true, editable: false, scrollable: false, focused: true, checked: false, enabled: true, singleWindow: false, includeInvisible: false, includeOccluded: false, limit: 100 }],
      ["ui.tap", { snapshotId: "snap-1", nodeId: 1 }],
      ["ui.tap", { snapshotId: "snap-1", nodeId: 100000, longPress: true, durationMs: 400, fallbackToGesture: false }],
      ["ui.tap", { x: 0, y: 0, doubleTap: true }],
      ["ui.tap", { x: 32767, y: 32767, durationMs: 1 }],
      ["ui.tap", { textContains: "Add", index: 499, longPress: true, durationMs: 10000 }],
      ["ui.type", { text: "" }],
      ["ui.type", { snapshotId: "snap-1", nodeId: 3, text: "Hello 🌍\r\n日本語", mode: "replace", submit: true }],
      ["ui.type", { hint: "Search", index: 0, text: "a".repeat(4000), mode: "append" }],
      ["ui.type", { text: "🌍".repeat(4000), mode: "replace" }],
      ["ui.find", { text: "🌍".repeat(512), textContains: "🌍".repeat(512), description: "🌍".repeat(512), descriptionContains: "🌍".repeat(512), hint: "🌍".repeat(512) }],
      ["ui.type", { mode: "clear" }],
      ["ui.type", { snapshotId: "snap-1", nodeId: 4, mode: "clear", submit: false }],
      ["ui.type", { editable: true, mode: "clear" }],
      ["ui.scroll", { direction: "down" }],
      ["ui.scroll", { direction: "up", snapshotId: "snap-1", nodeId: 2, steps: 20, durationMs: 2000, settleMs: 2000, timeoutMs: 30000 }],
      ["ui.scroll", { direction: "left", findTextContains: "About", findDescriptionContains: "Info", findResourceId: "about_row", steps: 1, durationMs: 100, settleMs: 100, timeoutMs: 1000 }],
      ["ui.scroll", { direction: "right" }],
      ["ui.gesture", { strokes: [{ points: [{ x: 100, y: 200 }], durationMs: 1 }] }],
      ["ui.gesture", { strokes: [
        { points: [{ x: 200, y: 500 }, { x: 100, y: 500 }], startTimeMs: 0, durationMs: 500 },
        { points: [{ x: 800, y: 500 }, { x: 900, y: 500 }], startTimeMs: 5000, durationMs: 10000 },
      ] }],
      ["ui.gesture", { strokes: Array.from({ length: 10 }, (_, i) => ({
        points: Array.from({ length: 64 }, (__, j) => ({ x: i * 10 + j, y: j })),
        durationMs: 300,
      })) }],
      ["ui.global", { action: "back" }],
      ["ui.global", { action: "home" }],
      ["ui.global", { action: "recents" }],
      ["ui.global", { action: "notifications" }],
      ["ui.global", { action: "quick_settings" }],
      ["ui.global", { action: "power_dialog" }],
      ["ui.global", { action: "lock_screen" }],
      ["ui.global", { action: "dismiss_notification_shade" }],
      ["ui.global", { action: "toggle_split_screen" }],
      ["ui.global", { action: "wake" }],
      ["ui.wait", { textContains: "Done" }],
      ["ui.wait", { state: "gone", resourceId: "spinner", timeoutMs: 30000, pollIntervalMs: 2000 }],
      ["ui.wait", { state: "idle", timeoutMs: 100, quietPeriodMs: 100 }],
      ["ui.wait", { state: "idle", timeoutMs: 5000, quietPeriodMs: 5000 }],
      ["ui.screenshot", {}],
      ["ui.screenshot", { format: "webp", maxDimension: 160, quality: 10, maxBytes: 4096 }],
      ["ui.screenshot", { format: "jpeg", maxDimension: 2048, quality: 95, maxBytes: 90000 }],
      ["ui.service", { enabled: false }],
      ["ui.service", { enabled: true }],
    ];
    for (let i = 0; i < valid.length; i++) {
      const [type, params, ttlMs] = valid[i];
      expect(validateCommand({ type, params, idempotencyKey: `ui-ok-${i}`, ttlMs })).toBe("ui");
    }

    // Queue a representative command and confirm scope + envelope + command byte cap.
    const queued = await cp.submit(f.id, {
      type: "ui.screenshot",
      params: { format: "webp", maxDimension: 1024, quality: 70, maxBytes: 72000 },
      idempotencyKey: "ui-shot-1",
    });
    expect(queued.scope).toBe("ui");

    // 90000 raw bytes in base64 = 120000 chars, which fits inside MAX_RESULT_BYTES (131072).
    const maxShot = {
      commandId: queued.id,
      status: "succeeded" as const,
      result: {
        format: "webp",
        mimeType: "image/webp",
        width: 576,
        height: 1280,
        originalWidth: 720,
        originalHeight: 1600,
        quality: 70,
        byteLength: 90000,
        collectedAt: 1760000000000,
        data: Buffer.alloc(90000, 0xab).toString("base64"),
      },
    };
    expect((await cp.complete(f.id, maxShot)).status).toBe("succeeded");

    // TTL boundaries (1000..300000 for ui).
    for (const ttlMs of [999, 300001, 1200.5]) {
      expect(() => validateCommand({ type: "ui.tree", params: {}, idempotencyKey: "ui-ttl", ttlMs })).toThrow("TTL");
    }

    // Invalid parameters across all 9 ui.* commands.
    const invalid: Array<[string, Record<string, any>]> = [
      // ui.tree
      ["ui.tree", { format: "xml" }],
      ["ui.tree", { maxDepth: 0 }],
      ["ui.tree", { maxDepth: 51 }],
      ["ui.tree", { maxNodes: 0 }],
      ["ui.tree", { maxNodes: 501 }],
      ["ui.tree", { packageName: "bad pkg" }],
      ["ui.tree", { singleWindow: "yes" }],
      ["ui.tree", { format: null }],
      ["ui.tree", { maxDepth: null }],
      ["ui.tree", { maxNodes: null }],
      ["ui.tree", { singleWindow: null }],
      ["ui.tree", { includeInvisible: null }],
      ["ui.tree", { includeOccluded: null }],
      ["ui.tree", { packageName: null }],
      ["ui.tree", { extra: true }],
      // ui.find
      ["ui.find", {}],
      ["ui.find", { snapshotId: "s1", nodeId: 1 }],
      ["ui.find", { textContains: "ok", index: 0 }],
      ["ui.find", { text: "" }],
      ["ui.find", { text: "a".repeat(513) }],
      ["ui.find", { text: "🌍".repeat(513) }],
      ["ui.find", { text: "\uD800" }],
      ["ui.find", { text: "\uDC00" }],
      ["ui.find", { text: "a\0b" }],
      ["ui.find", { text: null, clickable: true }],
      ["ui.find", { clickable: null, text: "OK" }],
      ["ui.find", { limit: null, text: "OK" }],
      ["ui.find", { resourceId: "   " }],
      ["ui.find", { resourceId: "a\nb" }],
      ["ui.find", { className: "Button\r" }],
      ["ui.find", { clickable: "true" }],
      ["ui.find", { limit: 0 }],
      ["ui.find", { limit: 101 }],
      // ui.tap
      ["ui.tap", {}],
      ["ui.tap", { snapshotId: "s1" }],
      ["ui.tap", { nodeId: 1 }],
      ["ui.tap", { snapshotId: "   ", nodeId: 1 }],
      ["ui.tap", { snapshotId: "s1", nodeId: 0 }],
      ["ui.tap", { snapshotId: "s1", nodeId: 100001 }],
      ["ui.tap", { snapshotId: "s1", nodeId: 1, longPress: null }],
      ["ui.tap", { snapshotId: "s1", nodeId: 1, doubleTap: null }],
      ["ui.tap", { snapshotId: "s1", nodeId: 1, durationMs: null }],
      ["ui.tap", { snapshotId: "s1", nodeId: 1, fallbackToGesture: null }],
      ["ui.tap", { text: "OK", index: null }],
      ["ui.tap", { x: 10 }],
      ["ui.tap", { y: 20 }],
      ["ui.tap", { x: -1, y: 20 }],
      ["ui.tap", { x: 10, y: 32768 }],
      ["ui.tap", { x: 10.5, y: 20 }],
      ["ui.tap", { snapshotId: "s1", nodeId: 1, x: 10, y: 20 }],
      ["ui.tap", { snapshotId: "s1", nodeId: 1, text: "OK" }],
      ["ui.tap", { x: 10, y: 20, text: "OK" }],
      ["ui.tap", { snapshotId: "s1", nodeId: 1, index: 0 }],
      ["ui.tap", { x: 10, y: 20, index: 0 }],
      ["ui.tap", { x: 10, y: 20, fallbackToGesture: false }],
      ["ui.tap", { text: "OK", index: -1 }],
      ["ui.tap", { text: "OK", index: 500 }],
      ["ui.tap", { text: "OK", longPress: true, doubleTap: true }],
      ["ui.tap", { text: "OK", doubleTap: true, durationMs: 50 }],
      ["ui.tap", { text: "OK", longPress: true, durationMs: 399 }],
      ["ui.tap", { text: "OK", durationMs: 0 }],
      ["ui.tap", { text: "OK", durationMs: 10001 }],
      // ui.type
      ["ui.type", {}],
      ["ui.type", { mode: "replace" }],
      ["ui.type", { mode: "append", text: "" }],
      ["ui.type", { mode: "clear", text: "" }],
      ["ui.type", { mode: "clear", text: "nope" }],
      ["ui.type", { mode: "clear", text: null }],
      ["ui.type", { mode: null, text: "x" }],
      ["ui.type", { mode: "replace", text: null }],
      ["ui.type", { submit: null, text: "x" }],
      ["ui.type", { mode: "overwrite", text: "x" }],
      ["ui.type", { text: "a".repeat(4001) }],
      ["ui.type", { text: "🌍".repeat(4001) }],
      ["ui.type", { text: "ok\uD800" }],
      ["ui.type", { text: "bad\0text" }],
      ["ui.type", { text: "hi", index: 0 }],
      ["ui.type", { snapshotId: "s1", nodeId: 1, hint: "Email", text: "x" }],
      ["ui.type", { snapshotId: "s1", text: "x" }],
      ["ui.type", { text: "x", submit: "true" }],
      // ui.scroll
      ["ui.scroll", {}],
      ["ui.scroll", { direction: "diagonal" }],
      ["ui.scroll", { direction: "down", snapshotId: "s1" }],
      ["ui.scroll", { direction: "down", nodeId: 1 }],
      ["ui.scroll", { direction: "down", steps: 0 }],
      ["ui.scroll", { direction: "down", steps: 21 }],
      ["ui.scroll", { direction: "down", steps: null }],
      ["ui.scroll", { direction: "down", durationMs: 99 }],
      ["ui.scroll", { direction: "down", durationMs: 2001 }],
      ["ui.scroll", { direction: "down", durationMs: null }],
      ["ui.scroll", { direction: "down", settleMs: 99 }],
      ["ui.scroll", { direction: "down", settleMs: 2001 }],
      ["ui.scroll", { direction: "down", settleMs: null }],
      ["ui.scroll", { direction: "down", timeoutMs: 999 }],
      ["ui.scroll", { direction: "down", timeoutMs: 30001 }],
      ["ui.scroll", { direction: "down", timeoutMs: null }],
      ["ui.scroll", { direction: "down", timeoutMs: 1000.5 }],
      ["ui.scroll", { direction: "down", findTextContains: "" }],
      ["ui.scroll", { direction: "down", findTextContains: "🌍".repeat(513) }],
      ["ui.scroll", { direction: "down", findDescriptionContains: "a\0b" }],
      ["ui.scroll", { direction: "down", findResourceId: "   " }],
      // ui.gesture
      ["ui.gesture", {}],
      ["ui.gesture", { strokes: [] }],
      ["ui.gesture", { strokes: Array.from({ length: 11 }, () => ({ points: [{ x: 0, y: 0 }], durationMs: 100 })) }],
      ["ui.gesture", { strokes: ["not-object"] }],
      ["ui.gesture", { strokes: [{ points: [], durationMs: 100 }] }],
      ["ui.gesture", { strokes: [{ points: Array.from({ length: 65 }, () => ({ x: 0, y: 0 })), durationMs: 100 }] }],
      ["ui.gesture", { strokes: [{ points: [{ x: -1, y: 0 }], durationMs: 100 }] }],
      ["ui.gesture", { strokes: [{ points: [{ x: 0, y: 32768 }], durationMs: 100 }] }],
      ["ui.gesture", { strokes: [{ points: [{ x: 0, y: 0, z: 1 }], durationMs: 100 }] }],
      ["ui.gesture", { strokes: [{ points: [{ x: 0, y: 0 }], startTimeMs: -1, durationMs: 100 }] }],
      ["ui.gesture", { strokes: [{ points: [{ x: 0, y: 0 }], startTimeMs: null, durationMs: 100 }] }],
      ["ui.gesture", { strokes: [{ points: [{ x: 0, y: 0 }], startTimeMs: 10001, durationMs: 100 }] }],
      ["ui.gesture", { strokes: [{ points: [{ x: 0, y: 0 }], durationMs: 0 }] }],
      ["ui.gesture", { strokes: [{ points: [{ x: 0, y: 0 }], durationMs: null }] }],
      ["ui.gesture", { strokes: [{ points: [{ x: 0, y: 0 }], durationMs: 10001 }] }],
      ["ui.gesture", { strokes: [{ points: [{ x: 0, y: 0 }], startTimeMs: 5001, durationMs: 10000 }] }],
      ["ui.gesture", { strokes: [{ points: [{ x: 0, y: 0 }], durationMs: 100, pressure: 1 }] }],
      // ui.global
      ["ui.global", {}],
      ["ui.global", { action: "take_screenshot" }],
      ["ui.global", { action: "reboot" }],
      ["ui.global", { action: null }],
      ["ui.global", { action: "home", extra: 1 }],
      // ui.wait
      ["ui.wait", {}],
      ["ui.wait", { state: "visible", text: "OK" }],
      ["ui.wait", { state: null, text: "OK" }],
      ["ui.wait", { state: "present", text: "OK", timeoutMs: null }],
      ["ui.wait", { state: "present", text: "OK", pollIntervalMs: null }],
      ["ui.wait", { state: "idle", quietPeriodMs: null }],
      ["ui.wait", { state: "idle", timeoutMs: null }],
      ["ui.wait", { state: "idle", text: "OK" }],
      ["ui.wait", { state: "idle", pollIntervalMs: 250 }],
      ["ui.wait", { state: "idle", timeoutMs: 300 }],
      ["ui.wait", { state: "idle", timeoutMs: 500, quietPeriodMs: 600 }],
      ["ui.wait", { state: "idle", quietPeriodMs: 99 }],
      ["ui.wait", { state: "idle", quietPeriodMs: 5001 }],
      ["ui.wait", { state: "present", quietPeriodMs: 500 }],
      ["ui.wait", { state: "present", text: "OK", timeoutMs: 99 }],
      ["ui.wait", { state: "present", text: "OK", timeoutMs: 30001 }],
      ["ui.wait", { state: "present", text: "OK", pollIntervalMs: 99 }],
      ["ui.wait", { state: "present", text: "OK", pollIntervalMs: 2001 }],
      // ui.screenshot
      ["ui.screenshot", { format: "png" }],
      ["ui.screenshot", { format: null }],
      ["ui.screenshot", { maxDimension: 159 }],
      ["ui.screenshot", { maxDimension: 2049 }],
      ["ui.screenshot", { maxDimension: null }],
      ["ui.screenshot", { quality: 9 }],
      ["ui.screenshot", { quality: 96 }],
      ["ui.screenshot", { quality: null }],
      ["ui.screenshot", { maxBytes: 4095 }],
      ["ui.screenshot", { maxBytes: 90001 }],
      ["ui.screenshot", { maxBytes: null }],
      ["ui.screenshot", { out: "/tmp/nope.webp" }],
      // ui.service
      ["ui.service", {}],
      ["ui.service", { enabled: null }],
      ["ui.service", { enabled: "true" }],
      ["ui.service", { enabled: 1 }],
      ["ui.service", { enabled: true, extra: 1 }],
    ];
    for (const [type, params] of invalid) {
      expect(() => validateCommand({ type, params, idempotencyKey: "ui-bad" })).toThrow();
    }

    // Grant present, but phone advertised only sms -> 400.
    await cp.presence(f.id, ["sms"], {});
    await expect(
      cp.submit(f.id, { type: "ui.tree", params: {}, idempotencyKey: "ui-unadvertised" }),
    ).rejects.toThrow("does not provide ui");

    // Cross-scope isolation: notifications grant cannot run ui commands.
    await cp.presence(f.id, ["notifications", "ui"], {});
    await cp.grant(f.id, ["notifications"]);
    await expect(
      cp.submit(f.id, { type: "ui.global", params: { action: "home" }, idempotencyKey: "ui-wrong-scope" }),
    ).rejects.toThrow("no ui grant");
  });

  test("20 x 90 KB completed ui.screenshot results stay bounded and never evict retained notifications.posted events", async () => {
    const f = devicesFixture(); const state = memoryState();
    const cp = new ControlPlane(f.devices, state);
    await cp.grant(f.id, ["notifications", "ui"]);

    // Retain 10 notifications.posted events before running heavy ui.screenshot commands.
    const eventIds: string[] = [];
    for (let i = 0; i < 10; i++) {
      const ev = await cp.event(f.id, {
        id: crypto.randomUUID(),
        type: "notifications.posted",
        data: { key: `n-${i}`, packageName: "com.example.chat", postTime: 1000 + i, title: `Msg ${i}` },
      });
      eventIds.push(ev.id);
    }

    // Complete 20 x 90 KB raw (~120 KB base64 JSON) ui.screenshot commands.
    const shotData = Buffer.alloc(90_000, 0x55).toString("base64");
    let newestId = "";
    for (let i = 0; i < 20; i++) {
      const cmd = await cp.submit(f.id, {
        type: "ui.screenshot",
        params: { format: "webp", maxBytes: 90000 },
        idempotencyKey: `shot-flood-${i}`,
      });
      newestId = cmd.id;
      await cp.complete(f.id, {
        commandId: cmd.id,
        status: "succeeded",
        result: {
          format: "webp",
          mimeType: "image/webp",
          width: 576,
          height: 1280,
          originalWidth: 720,
          originalHeight: 1600,
          quality: 70,
          byteLength: 90_000,
          collectedAt: 1760000000000 + i,
          data: shotData,
        },
      });
    }

    // All 10 events survive untouched, newest screenshot is readable, doc is well under 700 KB.
    const retained = await cp.events(f.id);
    expect(retained.map(e => e.id)).toEqual(eventIds);
    const newest = await cp.command(f.id, newestId);
    expect(newest.status).toBe("succeeded");
    expect((newest.result as any).data).toBe(shotData);
    const stats = await state.read(`device:${f.id}`, s => ({
      docBytes: Buffer.byteLength(JSON.stringify(s), "utf8"),
      doneBytes: Buffer.byteLength(JSON.stringify(s.commands.filter((c: any) => c.status !== "pending")), "utf8"),
      doneCount: s.commands.filter((c: any) => c.status !== "pending").length,
    }));
    expect(stats.doneBytes).toBeLessThanOrEqual(262_144);
    expect(stats.doneCount).toBeLessThanOrEqual(2);
    expect(stats.docBytes).toBeLessThan(700_000);
  });

  test("subsequent event() and presence() near 700 KB never evict the newest completed ui.screenshot command", async () => {
    const shotData = Buffer.alloc(90_000, 0x33).toString("base64");
    const shotResult = {
      format: "webp",
      mimeType: "image/webp",
      width: 576,
      height: 1280,
      originalWidth: 720,
      originalHeight: 1600,
      quality: 70,
      byteLength: 90_000,
      collectedAt: 1760000000000,
      data: shotData,
    };

    // (a) 450 notifications.posted events (~650 KB) + 90 KB screenshot + event() + 15 KB presence().
    const f1 = devicesFixture();
    const cp1 = new ControlPlane(f1.devices, memoryState());
    await cp1.grant(f1.id, ["notifications", "ui"]);
    const pad = "x".repeat(1_300);
    for (let i = 0; i < 450; i++) {
      await cp1.event(f1.id, {
        id: crypto.randomUUID(),
        type: "notifications.posted",
        data: { key: `n-${i}`, packageName: "com.example.chat", postTime: i, title: pad },
      });
    }
    const s1 = await cp1.submit(f1.id, { type: "ui.screenshot", params: {}, idempotencyKey: "keep-shot-a" });
    await cp1.complete(f1.id, { commandId: s1.id, status: "succeeded", result: shotResult });
    await cp1.event(f1.id, {
      id: crypto.randomUUID(),
      type: "notifications.posted",
      data: { key: "n-after", packageName: "com.example.chat", postTime: 999, title: pad },
    });
    await cp1.presence(f1.id, ["notifications", "ui"], { info: "h".repeat(15_000) });
    const got1 = await cp1.command(f1.id, s1.id);
    expect(got1.status).toBe("succeeded");
    expect((got1.result as any).data).toBe(shotData);

    // (b) ~650 KB pending sms.send commands + 90 KB screenshot + 15 KB presence().
    const f2 = devicesFixture();
    const cp2 = new ControlPlane(f2.devices, memoryState());
    await cp2.grant(f2.id, ["sms", "ui"]);
    const smsBody = "m".repeat(30_000);
    for (let i = 0; i < 21; i++) {
      await cp2.submit(f2.id, {
        type: "sms.send",
        params: { smsId: crypto.randomUUID(), smsBatchId: crypto.randomUUID(), message: smsBody, recipients: ["+48123456789"] },
        idempotencyKey: `pend-${i}`,
        ttlMs: 86400000,
      });
    }
    const s2 = await cp2.submit(f2.id, { type: "ui.screenshot", params: {}, idempotencyKey: "keep-shot-b" });
    await cp2.complete(f2.id, { commandId: s2.id, status: "succeeded", result: shotResult });
    await cp2.presence(f2.id, ["sms", "ui"], { info: "h".repeat(15_000) });
    const got2 = await cp2.command(f2.id, s2.id);
    expect(got2.status).toBe("succeeded");
    expect((got2.result as any).data).toBe(shotData);
  });

  test("expiring pending commands and duplicate complete() retries never steal newest completed-command protection", async () => {
    const shotData = Buffer.alloc(90_000, 0x44).toString("base64");
    const shotResult = {
      format: "webp",
      mimeType: "image/webp",
      width: 576,
      height: 1280,
      originalWidth: 720,
      originalHeight: 1600,
      quality: 70,
      byteLength: 90_000,
      collectedAt: 1760000000000,
      data: shotData,
    };

    // Probe 3b: 450 notifications.posted events + short-TTL pending sms.send + succeeded 90 KB ui.screenshot,
    // advance clock past sms.send expiry, call submit(ui.type) -> ui.screenshot remains readable.
    let now1 = 1_000_000;
    const f1 = devicesFixture();
    const cp1 = new ControlPlane(f1.devices, memoryState(), () => now1);
    await cp1.grant(f1.id, ["sms", "notifications", "ui"]);
    const pad = "x".repeat(1_300);
    for (let i = 0; i < 450; i++) {
      await cp1.event(f1.id, {
        id: crypto.randomUUID(),
        type: "notifications.posted",
        data: { key: `p3b-${i}`, packageName: "com.example.chat", postTime: i, title: pad },
      });
    }
    const shortSms = await cp1.submit(f1.id, {
      type: "sms.send",
      params: { smsId: crypto.randomUUID(), smsBatchId: crypto.randomUUID(), message: "hi", recipients: ["+48123456789"] },
      idempotencyKey: "short-sms",
      ttlMs: 1000,
    });
    const shot1 = await cp1.submit(f1.id, { type: "ui.screenshot", params: {}, idempotencyKey: "p3b-shot" });
    await cp1.complete(f1.id, { commandId: shot1.id, status: "succeeded", result: shotResult });
    now1 += 2000;
    await cp1.submit(f1.id, { type: "ui.type", params: { text: "hello" }, idempotencyKey: "p3b-type" });
    expect((await cp1.command(f1.id, shot1.id)).status).toBe("succeeded");
    expect(((await cp1.command(f1.id, shot1.id)).result as any).data).toBe(shotData);
    // shortSms expired when submit(ui.type) ran.
    const expiredSms = await cp1.command(f1.id, shortSms.id).catch(() => null);
    if (expiredSms) expect(expiredSms.status).toBe("expired");

    // Probe 4b: 200 notifications.posted events + succeeded sA (t=2000) + succeeded sB (t=3000),
    // duplicate complete(sA) at t=4000, then push events past 700 KB -> done order unchanged and sB readable.
    let now2 = 1000;
    const f2 = devicesFixture();
    const state2 = memoryState();
    const cp2 = new ControlPlane(f2.devices, state2, () => now2);
    await cp2.grant(f2.id, ["notifications", "ui"]);
    for (let i = 0; i < 200; i++) {
      await cp2.event(f2.id, {
        id: crypto.randomUUID(),
        type: "notifications.posted",
        data: { key: `p4b-${i}`, packageName: "com.example.chat", postTime: i, title: pad },
      });
    }
    const sA = await cp2.submit(f2.id, { type: "ui.screenshot", params: {}, idempotencyKey: "p4b-a" });
    const sB = await cp2.submit(f2.id, { type: "ui.screenshot", params: {}, idempotencyKey: "p4b-b" });
    now2 = 2000;
    await cp2.complete(f2.id, { commandId: sA.id, status: "succeeded", result: { ...shotResult, collectedAt: 2000 } });
    now2 = 3000;
    await cp2.complete(f2.id, { commandId: sB.id, status: "succeeded", result: { ...shotResult, collectedAt: 3000 } });
    now2 = 4000;
    const dup = await cp2.complete(f2.id, { commandId: sA.id, status: "failed", error: "late dup" });
    expect(dup.status).toBe("succeeded");
    expect(dup.finishedAt).toBe(2000);
    const orderAfterDup = await state2.read(`device:${f2.id}`, s =>
      s.commands.filter((c: any) => c.status !== "pending").map((c: any) => c.id),
    );
    expect(orderAfterDup).toEqual([sA.id, sB.id]);

    // Push events past 700 KB; sA is evicted first and the newer sB stays readable.
    for (let i = 200; i < 500; i++) {
      await cp2.event(f2.id, {
        id: crypto.randomUUID(),
        type: "notifications.posted",
        data: { key: `p4b-${i}`, packageName: "com.example.chat", postTime: i, title: pad },
      });
    }
    const gotB = await cp2.command(f2.id, sB.id);
    expect(gotB.status).toBe("succeeded");
    expect((gotB.result as any).collectedAt).toBe(3000);
    expect((gotB.result as any).data).toBe(shotData);
  });

  test("105 simultaneously expiring pending commands never drop the newest succeeded ui.screenshot before latestCompleted runs", async () => {
    for (const byteLength of [1_000, 90_000]) {
      let now = 1_000_000;
      const f = devicesFixture();
      const cp = new ControlPlane(f.devices, memoryState(), () => now);
      await cp.grant(f.id, ["ui"]);
      const shotData = Buffer.alloc(byteLength, 0x66).toString("base64");
      const shot = await cp.submit(f.id, {
        type: "ui.screenshot",
        params: { format: "webp", maxBytes: Math.max(4096, byteLength) },
        idempotencyKey: `shot-b2-${byteLength}`,
      });
      await cp.complete(f.id, {
        commandId: shot.id,
        status: "succeeded",
        result: {
          format: "webp",
          mimeType: "image/webp",
          width: 576,
          height: 1280,
          originalWidth: 720,
          originalHeight: 1600,
          quality: 70,
          byteLength,
          collectedAt: now,
          data: shotData,
        },
      });

      for (let i = 0; i < 105; i++) {
        await cp.submit(f.id, {
          type: "ui.tap",
          params: { x: i, y: 10 },
          idempotencyKey: `exp-tap-${i}`,
          ttlMs: 1000,
        });
      }
      now += 2000;
      await cp.submit(f.id, { type: "ui.tree", params: {}, idempotencyKey: "trigger-expire" });

      const got = await cp.command(f.id, shot.id);
      expect(got.status).toBe("succeeded");
      expect((got.result as any).data).toBe(shotData);
    }
  });

  test("screen.start, screen.stop, and screen.session strictly validate bounds, nulls, extra keys, TTL, and grants", async () => {
    const f = devicesFixture();
    const cp = new ControlPlane(f.devices, memoryState());

    // Valid boundary submissions for screen.start and screen.stop.
    expect(
      validateCommand({
        type: "screen.start",
        params: { sessionId: "AbCd1234" }, // exact 8-char min
        idempotencyKey: "scr-min-id",
      }),
    ).toBe("screen");
    expect(
      validateCommand({
        type: "screen.start",
        params: {
          sessionId: "A_b-9".repeat(12) + "1234", // exact 64-char max
          codec: "h265",
          maxSize: 240,
          maxFps: 1,
          bitRate: 100_000,
          control: false,
          wake: false,
        },
        idempotencyKey: "scr-min-bounds",
        ttlMs: 1_000,
      }),
    ).toBe("screen");
    expect(
      validateCommand({
        type: "screen.start",
        params: {
          sessionId: "scr_max_bounds_01",
          codec: "h264",
          maxSize: 4096,
          maxFps: 120,
          bitRate: 50_000_000,
          control: true,
          wake: true,
        },
        idempotencyKey: "scr-max-bounds",
        ttlMs: 300_000,
      }),
    ).toBe("screen");
    expect(
      validateCommand({
        type: "screen.stop",
        params: { sessionId: "scr_stop_valid_01" },
        idempotencyKey: "scr-stop",
      }),
    ).toBe("screen");

    // Reject invalid sessionId, null optional fields, out-of-range integers, floats, extra keys, and >300s TTL.
    const badStartParams: Array<Record<string, unknown>> = [
      {},
      { sessionId: null },
      { sessionId: "short77" }, // 7 chars (< 8)
      { sessionId: "a".repeat(65) }, // 65 chars (> 64)
      { sessionId: "bad/slash_12" },
      { sessionId: "bad space 12" },
      { sessionId: "bad.dot.1234" },
      { sessionId: "valid_id_1", codec: null },
      { sessionId: "valid_id_1", codec: "av1" },
      { sessionId: "valid_id_1", codec: "H264" },
      { sessionId: "valid_id_1", maxSize: null },
      { sessionId: "valid_id_1", maxSize: 239 },
      { sessionId: "valid_id_1", maxSize: 4097 },
      { sessionId: "valid_id_1", maxSize: 720.5 },
      { sessionId: "valid_id_1", maxFps: null },
      { sessionId: "valid_id_1", maxFps: 0 },
      { sessionId: "valid_id_1", maxFps: 121 },
      { sessionId: "valid_id_1", maxFps: 29.97 },
      { sessionId: "valid_id_1", bitRate: null },
      { sessionId: "valid_id_1", bitRate: 99_999 },
      { sessionId: "valid_id_1", bitRate: 50_000_001 },
      { sessionId: "valid_id_1", bitRate: 1_000_000.5 },
      { sessionId: "valid_id_1", control: null },
      { sessionId: "valid_id_1", control: "true" },
      { sessionId: "valid_id_1", wake: null },
      { sessionId: "valid_id_1", wake: 1 },
      { sessionId: "valid_id_1", audio: false },
      { sessionId: "valid_id_1", extra: 1 },
    ];
    for (const params of badStartParams) {
      expect(() =>
        validateCommand({
          type: "screen.start",
          params,
          idempotencyKey: "bad-start",
        }),
      ).toThrow();
    }

    for (const params of [
      {},
      { sessionId: null },
      { sessionId: "1234567" },
      { sessionId: "a".repeat(65) },
      { sessionId: "bad:colon" },
      { sessionId: "valid_id_1", force: true },
    ]) {
      expect(() =>
        validateCommand({
          type: "screen.stop",
          params,
          idempotencyKey: "bad-stop",
        }),
      ).toThrow();
    }

    expect(() =>
      validateCommand({
        type: "screen.start",
        params: { sessionId: "valid_id_1" },
        idempotencyKey: "bad-ttl",
        ttlMs: 300_001,
      }),
    ).toThrow("TTL");

    // Advertised screen capability without server grant fails with 403.
    await cp.presence(f.id, ["sms", "screen"], {});
    await expect(
      cp.submit(f.id, {
        type: "screen.start",
        params: { sessionId: "sess_no_grant" },
        idempotencyKey: "no-screen-grant",
      }),
    ).rejects.toThrow("no screen grant");
    await expect(
      cp.event(f.id, {
        id: crypto.randomUUID(),
        type: "screen.session",
        data: { sessionId: "sess_no_grant", state: "active" },
      }),
    ).rejects.toThrow("no screen grant");

    // Server grant when device advertises capabilities excluding screen fails with 400.
    await cp.grant(f.id, ["sms", "screen"]);
    await cp.presence(f.id, ["sms"], {});
    await expect(
      cp.submit(f.id, {
        type: "screen.start",
        params: { sessionId: "sess_no_cap" },
        idempotencyKey: "no-screen-cap",
      }),
    ).rejects.toThrow("does not provide screen");

    // Once both granted and advertised, commands and screen.session events succeed.
    await cp.presence(f.id, ["sms", "screen"], {
      screen: {
        enabled: true,
        privilegedReady: true,
        streaming: false,
        activeSessionId: null,
        apiLevel: 34,
        status: "ready",
      },
    });
    const started = await cp.submit(f.id, {
      type: "screen.start",
      params: { sessionId: "sess_live_01", codec: "h264", maxSize: 720, maxFps: 30 },
      idempotencyKey: "scr-live-1",
    });
    expect(started.scope).toBe("screen");

    const ev = await cp.event(f.id, {
      id: crypto.randomUUID(),
      type: "screen.session",
      data: {
        sessionId: "sess_live_01",
        state: "active",
        codec: "h264",
        width: 312,
        height: 720,
        control: true,
      },
    });
    expect(ev.type).toBe("screen.session");
    expect(await cp.events(f.id, 0, "screen.session")).toHaveLength(1);

    // Invalid screen.session event shapes are rejected with 400.
    for (const badData of [
      { sessionId: "short", state: "active" },
      { sessionId: "sess_live_01", state: "paused" },
      { sessionId: "sess_live_01", state: "active", codec: "vp9" },
      { sessionId: "sess_live_01", state: "active", codec: null },
      { sessionId: "sess_live_01", state: "active", width: 0 },
      { sessionId: "sess_live_01", state: "active", height: 9000 },
      { sessionId: "sess_live_01", state: "active", control: "yes" },
      { sessionId: "sess_live_01", state: "failed", reason: "bad\nline" },
      { sessionId: "sess_live_01", state: "ended", extra: true },
    ]) {
      await expect(
        cp.event(f.id, {
          id: crypto.randomUUID(),
          type: "screen.session",
          data: badData as Record<string, any>,
        }),
      ).rejects.toThrow();
    }
  });

  test("data scope and all 15 data.* commands enforce strict bounds, regexes, nulls, surrogates, NULs, and protected delete roots", async () => {
    const f = devicesFixture();
    const cp = new ControlPlane(f.devices, memoryState());
    const validStreamId = "AbCdEfGh01234567"; // exact 16-char minimum
    const maxStreamId = "S_9-".repeat(16); // exact 64-char maximum

    // Valid submissions across all 15 data.* command types.
    const validCommands: Array<[string, Record<string, unknown>]> = [
      ["data.contacts.list", {}],
      [
        "data.contacts.list",
        { query: "🌍".repeat(200), phone: "+48 123-456-789", limit: 200, offset: 10000 },
      ],
      ["data.contacts.upsert", { displayName: "Ada Lovelace" }],
      [
        "data.contacts.upsert",
        {
          lookupKey: "0r1-2A4C",
          displayName: "🌍".repeat(200),
          phones: Array.from({ length: 20 }, (_, i) => ({
            number: `+481234567${String(i).padStart(2, "0")}`,
            type: (["mobile", "home", "work", "main", "other"] as const)[i % 5],
            ...(i % 5 === 4 ? { label: "Pager" } : {}),
          })),
          emails: Array.from({ length: 20 }, (_, i) => ({
            address: `user${i}@example.com`,
            type: (["home", "work", "other"] as const)[i % 3],
            ...(i % 3 === 2 ? { label: "Personal" } : {}),
          })),
          organization: { company: "Analytical Engine Ltd", title: "Chief Architect" },
          note: "",
        },
      ],
      ["data.contacts.delete", { lookupKey: "0r1-2A4C" }],
      ["data.clipboard.get", {}],
      ["data.clipboard.set", { text: "" }],
      ["data.clipboard.set", { text: "Line 1\nLine 2 🌍" }],
      ["data.files.list", { path: "/sdcard/Download", limit: 500, offset: 50000 }],
      ["data.files.stat", { path: "/" }],
      ["data.files.mkdir", { path: "/sdcard/SIMP/exports", parents: false }],
      ["data.files.delete", { path: "/sdcard/SIMP/exports/old.txt", recursive: false }],
      ["data.files.delete", { path: "/sdcard/SIMP/exports", recursive: true }],
      ["data.files.delete", { path: "/data/local/tmp/stage-dir", recursive: true }],
      ["data.files.pull", { path: "/sdcard/DCIM/photo.jpg", streamId: validStreamId }],
      [
        "data.files.push",
        {
          path: "/sdcard/Download/report.pdf",
          streamId: maxStreamId,
          mode: "create_new",
          parents: true,
        },
      ],
      [
        "data.apps.list",
        { includeSystem: true, query: "settings", limit: 500, offset: 10000 },
      ],
      ["data.apps.launch", { packageName: "com.android.settings" }],
      [
        "data.apps.install",
        { streamId: validStreamId, allowDowngrade: true, grantRuntimePermissions: true },
      ],
      ["data.apps.uninstall", { packageName: "org.example.app_2", keepData: true }],
    ];

    for (const [type, params] of validCommands) {
      expect(
        validateCommand({ type, params, idempotencyKey: `ok-${type}`, ttlMs: 300_000 }),
      ).toBe("data");
    }

    // Protected root deletion rejections (including `.` / `..` / duplicate-slash lexical bypasses!).
    const protectedDeleteCases: Array<Record<string, unknown>> = [
      { path: "/", recursive: false },
      { path: "///", recursive: false },
      { path: "/", recursive: true },
      { path: "/data", recursive: true },
      { path: "/system", recursive: true },
      { path: "/vendor", recursive: true },
      { path: "/proc", recursive: true },
      { path: "/sys", recursive: true },
      { path: "/dev", recursive: true },
      { path: "/storage", recursive: true },
      { path: "/sdcard", recursive: true },
      { path: "/sdcard/", recursive: true },
      { path: "/sdcard/Download/..", recursive: true },
      { path: "/storage/emulated", recursive: true },
      { path: "/storage/emulated/0", recursive: true },
      { path: "/storage/emulated/0/.", recursive: true },
      { path: "/data/local/../..", recursive: true },
    ];
    for (const params of protectedDeleteCases) {
      expect(() =>
        validateCommand({
          type: "data.files.delete",
          params,
          idempotencyKey: "bad-root-del",
        }),
      ).toThrow("protected root");
    }

    // Invalid payloads across all 15 data.* commands: nulls, bounds, regexes, NUL bytes, lone surrogates, extra keys.
    const invalidCommands: Array<[string, Record<string, unknown>]> = [
      // data.contacts.list
      ["data.contacts.list", { query: "" }],
      ["data.contacts.list", { query: "a".repeat(201) }],
      ["data.contacts.list", { query: "bad\0nul" }],
      ["data.contacts.list", { query: "bad\uD800surrogate" }],
      ["data.contacts.list", { query: null }],
      ["data.contacts.list", { phone: "" }],
      ["data.contacts.list", { phone: "1".repeat(65) }],
      ["data.contacts.list", { phone: null }],
      ["data.contacts.list", { limit: 0 }],
      ["data.contacts.list", { limit: 201 }],
      ["data.contacts.list", { limit: null }],
      ["data.contacts.list", { offset: -1 }],
      ["data.contacts.list", { offset: 10001 }],
      ["data.contacts.list", { offset: null }],
      ["data.contacts.list", { extra: 1 }],
      // data.contacts.upsert
      ["data.contacts.upsert", {}],
      ["data.contacts.upsert", { displayName: "   " }],
      ["data.contacts.upsert", { displayName: "a".repeat(201) }],
      ["data.contacts.upsert", { displayName: "Ada\0" }],
      ["data.contacts.upsert", { displayName: "Ada\uDC00" }],
      ["data.contacts.upsert", { displayName: "Ada", lookupKey: null }],
      ["data.contacts.upsert", { displayName: "Ada", lookupKey: "   " }],
      ["data.contacts.upsert", { displayName: "Ada", lookupKey: "line1\nline2" }],
      ["data.contacts.upsert", { displayName: "Ada", lookupKey: "a".repeat(257) }],
      ["data.contacts.upsert", { displayName: "Ada", phones: null }],
      [
        "data.contacts.upsert",
        {
          displayName: "Ada",
          phones: Array.from({ length: 21 }, () => ({ number: "+12345" })),
        },
      ],
      ["data.contacts.upsert", { displayName: "Ada", phones: [{ number: "  " }] }],
      ["data.contacts.upsert", { displayName: "Ada", phones: [{ number: "+1\n2" }] }],
      [
        "data.contacts.upsert",
        { displayName: "Ada", phones: [{ number: "+123", type: "fax" }] },
      ],
      [
        "data.contacts.upsert",
        { displayName: "Ada", phones: [{ number: "+123", label: null }] },
      ],
      [
        "data.contacts.upsert",
        { displayName: "Ada", phones: [{ number: "+123", extra: true }] },
      ],
      ["data.contacts.upsert", { displayName: "Ada", emails: null }],
      [
        "data.contacts.upsert",
        {
          displayName: "Ada",
          emails: Array.from({ length: 21 }, () => ({ address: "a@b.co" })),
        },
      ],
      [
        "data.contacts.upsert",
        { displayName: "Ada", emails: [{ address: "a@b.co", type: "mobile" }] },
      ],
      [
        "data.contacts.upsert",
        { displayName: "Ada", emails: [{ address: "a@b.co\r\n" }] },
      ],
      [
        "data.contacts.upsert",
        { displayName: "Ada", organization: { company: null } },
      ],
      [
        "data.contacts.upsert",
        { displayName: "Ada", organization: { department: "R&D" } },
      ],
      ["data.contacts.upsert", { displayName: "Ada", note: null }],
      ["data.contacts.upsert", { displayName: "Ada", note: "n".repeat(2001) }],
      // data.contacts.delete
      ["data.contacts.delete", {}],
      ["data.contacts.delete", { lookupKey: null }],
      ["data.contacts.delete", { lookupKey: "" }],
      ["data.contacts.delete", { lookupKey: "bad\nkey" }],
      ["data.contacts.delete", { lookupKey: "k", extra: 1 }],
      // data.clipboard.get & set
      ["data.clipboard.get", { extra: 1 }],
      ["data.clipboard.set", {}],
      ["data.clipboard.set", { text: null }],
      ["data.clipboard.set", { text: "bad\0clip" }],
      ["data.clipboard.set", { text: "bad\uD83Dclip" }],
      ["data.clipboard.set", { text: "x".repeat(32001) }],
      ["data.clipboard.set", { text: "ok", html: "<b>ok</b>" }],
      // data.files.*
      ["data.files.list", {}],
      ["data.files.list", { path: "sdcard/Download" }],
      ["data.files.list", { path: "/sdcard/\0bad" }],
      ["data.files.list", { path: "/sdcard/\uD800bad" }],
      ["data.files.list", { path: "/" + "a".repeat(4096) }],
      ["data.files.list", { path: "/sdcard", limit: 0 }],
      ["data.files.list", { path: "/sdcard", limit: 501 }],
      ["data.files.list", { path: "/sdcard", limit: null }],
      ["data.files.list", { path: "/sdcard", offset: -1 }],
      ["data.files.list", { path: "/sdcard", offset: 50001 }],
      ["data.files.stat", { path: "relative.txt" }],
      ["data.files.stat", { path: "/sdcard/a", followSymlinks: true }],
      ["data.files.mkdir", { path: "/sdcard/dir", parents: null }],
      ["data.files.mkdir", { path: "/sdcard/dir", parents: "true" }],
      ["data.files.delete", { path: "/sdcard/dir", recursive: null }],
      ["data.files.pull", { path: "/sdcard/a.bin", streamId: "too_short_15chr" }],
      ["data.files.pull", { path: "/sdcard/a.bin", streamId: "a".repeat(65) }],
      ["data.files.pull", { path: "/sdcard/a.bin", streamId: "bad.dot.in.streamid" }],
      ["data.files.push", { path: "/sdcard/a.bin", streamId: validStreamId, mode: "truncate" }],
      ["data.files.push", { path: "/sdcard/a.bin", streamId: validStreamId, mode: null }],
      ["data.files.push", { path: "/sdcard/a.bin", streamId: validStreamId, parents: null }],
      // data.apps.*
      ["data.apps.list", { includeSystem: null }],
      ["data.apps.list", { query: "" }],
      ["data.apps.list", { query: "q".repeat(201) }],
      ["data.apps.list", { limit: 501 }],
      ["data.apps.list", { offset: 10001 }],
      ["data.apps.launch", { packageName: "settings" }],
      ["data.apps.launch", { packageName: "1com.example.app" }],
      ["data.apps.launch", { packageName: "com.my-app.foo" }],
      ["data.apps.launch", { packageName: "com.example." }],
      ["data.apps.launch", { packageName: "com." + "a".repeat(253) }],
      ["data.apps.launch", { packageName: null }],
      ["data.apps.install", { streamId: "short_stream_15" }],
      ["data.apps.install", { streamId: validStreamId, allowDowngrade: null }],
      ["data.apps.install", { streamId: validStreamId, grantRuntimePermissions: "yes" }],
      ["data.apps.uninstall", { packageName: "com.bad-pkg" }],
      ["data.apps.uninstall", { packageName: "com.example.app", keepData: null }],
      ["data.apps.uninstall", { packageName: "com.example.app", extra: 1 }],
    ];

    for (const [type, params] of invalidCommands) {
      expect(() =>
        validateCommand({ type, params, idempotencyKey: "bad-data" }),
      ).toThrow();
    }

    // TTL > 300_000 ms is rejected for data.* commands.
    expect(() =>
      validateCommand({
        type: "data.clipboard.get",
        params: {},
        idempotencyKey: "bad-data-ttl",
        ttlMs: 300_001,
      }),
    ).toThrow("TTL");

    // Grant & capability checks + zero stored events for data.*.
    await cp.presence(f.id, ["sms", "data"], {
      data: {
        enabled: true,
        contactsGranted: true,
        storageAccess: "privileged",
        privilegedReady: true,
        apiLevel: 34,
        status: "ready",
      },
    });
    await expect(
      cp.submit(f.id, {
        type: "data.clipboard.get",
        params: {},
        idempotencyKey: "no-data-grant",
      }),
    ).rejects.toThrow("no data grant");

    await cp.grant(f.id, ["sms", "data"]);
    await cp.presence(f.id, ["sms"], {});
    await expect(
      cp.submit(f.id, {
        type: "data.clipboard.get",
        params: {},
        idempotencyKey: "no-data-cap",
      }),
    ).rejects.toThrow("does not provide data");

    await cp.presence(f.id, ["sms", "data"], {});
    const submitted = await cp.submit(f.id, {
      type: "data.clipboard.get",
      params: {},
      idempotencyKey: "ok-data-cmd",
    });
    expect(submitted.scope).toBe("data");

    // Zero stored device events exist under data.*.
    await expect(
      cp.event(f.id, {
        id: crypto.randomUUID(),
        type: "data.files.changed",
        data: { path: "/sdcard/a.txt" },
      }),
    ).rejects.toThrow("Invalid event");

    // spec/schemas/control.json non-blank pattern parity for lookupKey, displayName, phones[].number, and emails[].address.
    const controlSchema = (await Bun.file(
      new URL("../../../spec/schemas/control.json", import.meta.url),
    ).json()) as Record<string, any>;
    const defs = controlSchema.$defs;
    const upsertLookupKeyRe = new RegExp(
      defs.DataContactsUpsertParams.properties.lookupKey.pattern,
    );
    const deleteLookupKeyRe = new RegExp(
      defs.DataContactsDeleteParams.properties.lookupKey.pattern,
    );
    const displayNameRe = new RegExp(
      defs.DataContactsUpsertParams.properties.displayName.pattern,
    );
    const phoneNumberRe = new RegExp(
      defs.DataContactsUpsertParams.properties.phones.items.properties.number
        .pattern,
    );
    const emailAddressRe = new RegExp(
      defs.DataContactsUpsertParams.properties.emails.items.properties.address
        .pattern,
    );

    for (const re of [
      upsertLookupKeyRe,
      deleteLookupKeyRe,
      phoneNumberRe,
      emailAddressRe,
    ]) {
      for (const bad of ["", " ", "   ", "\t", "\r", "\n", "a\nb", "\0", " \0 "]) {
        expect(re.test(bad)).toBe(false);
      }
      for (const good of ["0r1-2A4C", "  +48 123 456  ", "ada@example.com"]) {
        expect(re.test(good)).toBe(true);
      }
    }
    for (const bad of ["", " ", "   ", "\t\r\n ", "\0", "Ada\0"]) {
      expect(displayNameRe.test(bad)).toBe(false);
    }
    for (const good of ["Ada Lovelace", "  Ada  ", "\nAda\nLovelace"]) {
      expect(displayNameRe.test(good)).toBe(true);
    }
  });

  test("bulk 200-recipient sendSMS delivers 200 signed command frames over live WebSocket (O(N), zero pending() scan) and skips replay wakes", async () => {
    const f = devicesFixture();
    f.rows.get(f.id)!.fcmToken = "live-ws-fcm-tok";
    const smsRows = new Map<string, Sms>();
    const batches = new Map<string, SmsBatch>();
    const smsStore = {
      createBatch: async (b: Partial<SmsBatch>) => {
        const row = {
          id: crypto.randomUUID(),
          status: "pending",
          successCount: 0,
          failureCount: 0,
          createdAt: new Date(),
          updatedAt: new Date(),
          ...b,
        } as SmsBatch;
        batches.set(row.id, row);
        return structuredClone(row);
      },
      getBatchById: async (id: string) => structuredClone(batches.get(id) ?? null),
      updateBatch: async (id: string, patch: Partial<SmsBatch>) => {
        const cur = batches.get(id);
        if (!cur) return null;
        Object.assign(cur, patch);
        return structuredClone(cur);
      },
      create: async (s: Partial<Sms>) => {
        const row = {
          id: crypto.randomUUID(),
          createdAt: new Date(),
          updatedAt: new Date(),
          ...s,
        } as Sms;
        smsRows.set(row.id, row);
        return structuredClone(row);
      },
      getById: async (id: string) => structuredClone(smsRows.get(id) ?? null),
      update: async (id: string, patch: Partial<Sms>) => {
        const cur = smsRows.get(id);
        if (!cur) return null;
        Object.assign(cur, patch);
        return structuredClone(cur);
      },
      listForBatch: async (batchId: string) =>
        [...smsRows.values()]
          .filter((r) => r.smsBatchId === batchId)
          .map((r) => structuredClone(r)),
      saveMedia: async () => {
        throw new Error("unexpected saveMedia");
      },
    } as unknown as SmsStore;
    const webhookStore = {
      listActiveSubscriptionsForEvent: async () => [],
    } as unknown as WebhookStore;

    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(async (msgs) => ({
      successCount: msgs.length,
      failureCount: 0,
      responses: msgs.map(() => ({ success: true, messageId: "mock-fcm" })),
    }));

    const gateway = createGateway({
      stores: { devices: f.devices, sms: smsStore, webhooks: webhookStore },
      state: memoryState(),
      serverSecret: "bulk-ws-secret",
      fcm: { projectId: "test-proj" },
    });

    try {
      await gateway.control.grant(f.id, ["sms", "signals"]);

      const sentFrames: Array<Record<string, any>> = [];
      let readyWaiter: (() => void) | undefined;
      const readyPromise = new Promise<void>((resolve) => {
        readyWaiter = resolve;
      });
      let buffered = 0;
      const peer: SocketPeer = {
        send(data) {
          const parsed = JSON.parse(typeof data === "string" ? data : Buffer.from(data).toString("utf8"));
          sentFrames.push(parsed);
          if (parsed.kind === "ready") readyWaiter?.();
        },
        close() {},
        bufferedAmount: () => buffered,
      };

      const sock = gateway.accept(
        new Request(`http://localhost/devices/${f.id}/socket`, {
          method: "GET",
          headers: { upgrade: "websocket", "x-api-key": f.key },
        }),
      )!;
      expect(await sock.authorize()).toBeUndefined();
      sock.open(peer);
      sock.message(JSON.stringify({ kind: "hello", capabilities: ["sms", "signals"], health: {} }));
      await readyPromise;

      sentFrames.length = 0;
      const origPending = gateway.control.pending.bind(gateway.control);
      let pendingCalls = 0;
      gateway.control.pending = async (devId) => {
        pendingCalls++;
        return origPending(devId);
      };

      const recipients = Array.from(
        { length: 200 },
        (_, i) => `+1555${String(i).padStart(7, "0")}`,
      );
      const res = await gateway.sender.sendSMS({
        deviceId: f.id,
        message: "bulk 200 test",
        recipients,
      });

      expect(res.smsIds).toHaveLength(200);
      const commandFrames = sentFrames.filter((fr) => fr.kind === "command");
      expect(commandFrames).toHaveLength(200);
      expect(pendingCalls).toBe(0);
      expect(fcmSpy).toHaveBeenCalledTimes(0);

      const apiKeyHash = hashApiKey(f.key);
      const seenSmsIds = new Set<string>();
      for (const fr of commandFrames) {
        expect(fr.signature).toBe(
          createHmac("sha256", apiKeyHash).update(fr.payload).digest("hex"),
        );
        const decoded = JSON.parse(Buffer.from(fr.payload, "base64url").toString("utf8"));
        expect(decoded.type).toBe("sms.send");
        seenSmsIds.add(decoded.params.smsId);
      }
      expect(seenSmsIds.size).toBe(200);

      // Submitting 1 additional command while 200 commands are still pending sends ONLY 1 frame (not 201)!
      sentFrames.length = 0;
      const single = await gateway.control.submit(f.id, {
        type: "signals.status",
        params: {},
        idempotencyKey: "single-after-200",
      });
      expect(sentFrames).toHaveLength(1);
      expect(sentFrames[0]).toEqual(signCommandRecord(single, apiKeyHash));
      expect(pendingCalls).toBe(0);

      // Completing `single` and re-submitting with the same idempotencyKey does NOT re-send or wake.
      await gateway.control.complete(f.id, {
        commandId: single.id,
        status: "succeeded",
        result: { ok: true },
      });
      sentFrames.length = 0;
      const replayed = await gateway.control.submit(f.id, {
        type: "signals.status",
        params: {},
        idempotencyKey: "single-after-200",
      });
      expect(replayed.status).toBe("succeeded");
      expect(sentFrames).toHaveLength(0);
      expect(fcmSpy).toHaveBeenCalledTimes(0);

      // Backpressure guard (> MAX_CONTROL_BUFFERED_BYTES) refuses WS flood without losing durable pending state.
      buffered = MAX_CONTROL_BUFFERED_BYTES;
      sentFrames.length = 0;
      const pressured = await gateway.control.submit(f.id, {
        type: "signals.status",
        params: {},
        idempotencyKey: "under-backpressure",
      });
      expect(sentFrames).toHaveLength(0);
      expect((await origPending(f.id)).some((d) => {
        const cmd = JSON.parse(Buffer.from(d.payload, "base64url").toString("utf8"));
        return cmd.id === pressured.id;
      })).toBe(true);
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
    }
  });

  test("offline bulk 100-recipient sendSMS sends 1 FCM wake (not 100) and concurrent offline control.submit calls coalesce wakes", async () => {
    const f = devicesFixture();
    f.rows.get(f.id)!.fcmToken = "offline-phone-tok";
    const smsRows = new Map<string, Sms>();
    const batches = new Map<string, SmsBatch>();
    const smsStore = {
      createBatch: async (b: Partial<SmsBatch>) => {
        const row = {
          id: crypto.randomUUID(),
          status: "pending",
          successCount: 0,
          failureCount: 0,
          createdAt: new Date(),
          updatedAt: new Date(),
          ...b,
        } as SmsBatch;
        batches.set(row.id, row);
        return structuredClone(row);
      },
      getBatchById: async (id: string) => structuredClone(batches.get(id) ?? null),
      updateBatch: async (id: string, patch: Partial<SmsBatch>) => {
        const cur = batches.get(id);
        if (!cur) return null;
        Object.assign(cur, patch);
        return structuredClone(cur);
      },
      create: async (s: Partial<Sms>) => {
        const row = {
          id: crypto.randomUUID(),
          createdAt: new Date(),
          updatedAt: new Date(),
          ...s,
        } as Sms;
        smsRows.set(row.id, row);
        return structuredClone(row);
      },
      getById: async (id: string) => structuredClone(smsRows.get(id) ?? null),
      update: async (id: string, patch: Partial<Sms>) => {
        const cur = smsRows.get(id);
        if (!cur) return null;
        Object.assign(cur, patch);
        return structuredClone(cur);
      },
      listForBatch: async (batchId: string) =>
        [...smsRows.values()]
          .filter((r) => r.smsBatchId === batchId)
          .map((r) => structuredClone(r)),
      saveMedia: async () => {
        throw new Error("unexpected saveMedia");
      },
    } as unknown as SmsStore;
    const webhookStore = {
      listActiveSubscriptionsForEvent: async () => [],
    } as unknown as WebhookStore;

    const fcmBatches: Array<unknown[]> = [];
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(async (msgs) => {
      fcmBatches.push(msgs);
      await new Promise((r) => setTimeout(r, 30));
      return {
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "wake-ok" })),
      };
    });

    const gateway = createGateway({
      stores: { devices: f.devices, sms: smsStore, webhooks: webhookStore },
      state: memoryState(),
      serverSecret: "offline-wake-secret",
      fcm: { projectId: "test-proj" },
    });

    try {
      await gateway.control.grant(f.id, ["sms", "signals"]);

      // 1. 100-recipient offline sendSMS -> exactly 1 FCM wake call!
      const recipients = Array.from(
        { length: 100 },
        (_, i) => `+1555${String(i).padStart(7, "0")}`,
      );
      const sent = await gateway.sender.sendSMS({
        deviceId: f.id,
        message: "offline 100",
        recipients,
      });
      expect(sent.smsIds).toHaveLength(100);
      expect(fcmBatches).toHaveLength(1);
      expect(fcmBatches[0]).toEqual([
        {
          token: "offline-phone-tok",
          data: { simpWake: "1" },
          android: { priority: "high" },
        },
      ]);

      // 2. 25 concurrent offline control.submit calls during a 30ms FCM round-trip coalesce to at most 2 wakes (1 active + 1 trailing)!
      fcmBatches.length = 0;
      await Promise.all(
        Array.from({ length: 25 }, (_, i) =>
          gateway.control.submit(f.id, {
            type: "signals.status",
            params: {},
            idempotencyKey: `offline-conc-${i}`,
          }),
        ),
      );
      expect(fcmBatches.length).toBeGreaterThanOrEqual(1);
      expect(fcmBatches.length).toBeLessThanOrEqual(2);
      for (const batch of fcmBatches) {
        expect(batch).toEqual([wakeMessage("offline-phone-tok")]);
      }
      expect(await gateway.control.pending(f.id)).toHaveLength(125);
    } finally {
      gateway.stop();
      fcmSpy.mockRestore();
    }
  });

  test("sms.unseal validates params, enforces 300s TTL cap, and forbids limits when enabled is false", async () => {
    expect(
      validateCommand({
        type: "sms.unseal",
        params: {},
        idempotencyKey: "unseal-default",
        ttlMs: 300_000,
      }),
    ).toBe("sms");
    expect(
      validateCommand({
        type: "sms.unseal",
        params: { enabled: true, maxCount: 999999, intervalMs: 1, reboot: true },
        idempotencyKey: "unseal-full",
      }),
    ).toBe("sms");
    expect(
      validateCommand({
        type: "sms.unseal",
        params: { enabled: false, reboot: false },
        idempotencyKey: "unseal-restore",
      }),
    ).toBe("sms");

    for (const bad of [
      { type: "sms.unseal", params: {}, idempotencyKey: "u1", ttlMs: 300_001 },
      { type: "sms.unseal", params: { enabled: false, maxCount: 100 }, idempotencyKey: "u2" },
      { type: "sms.unseal", params: { enabled: false, intervalMs: 1000 }, idempotencyKey: "u3" },
      { type: "sms.unseal", params: { maxCount: 0 }, idempotencyKey: "u4" },
      { type: "sms.unseal", params: { maxCount: 2147483648 }, idempotencyKey: "u5" },
      { type: "sms.unseal", params: { intervalMs: 0 }, idempotencyKey: "u6" },
      { type: "sms.unseal", params: { intervalMs: 86400001 }, idempotencyKey: "u7" },
      { type: "sms.unseal", params: { enabled: null }, idempotencyKey: "u8" },
      { type: "sms.unseal", params: { reboot: "yes" }, idempotencyKey: "u9" },
      { type: "sms.unseal", params: { extra: 1 }, idempotencyKey: "u10" },
    ]) {
      expect(() => validateCommand(bad as any)).toThrow();
    }
  });
});
