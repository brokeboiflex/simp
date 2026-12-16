import { describe, expect, test } from "bun:test";
import { createHmac } from "node:crypto";
import {
  ALL_SCOPES,
  ControlPlane,
  createCommandTransport,
  enqueueDeviceEventWebhook,
  hashApiKey,
  scopeOf,
  scopes,
  validateCommand,
  wakeMessage,
  WebhookEvent,
  type DeviceEvent,
  type DeviceStore,
  type NewWebhookNotification,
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
    const c = await cp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "result" });
    expect(cp.complete(crypto.randomUUID(), { commandId: c.id, status: "succeeded" })).rejects.toThrow("not found");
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

  test("all four scopes work in enrollment, registration, and grants; unknown or duplicate scopes fail", async () => {
    expect(ALL_SCOPES).toEqual(["sms", "voice", "notifications", "signals"]);
    expect(scopes(["sms", "voice", "notifications", "signals"])).toEqual(["sms", "voice", "notifications", "signals"]);
    expect(scopes([])).toEqual([]);
    expect(() => scopes(["notifications", "notifications"])).toThrow("repeat");
    expect(() => scopes(["sms", "camera"])).toThrow("scopes");
    expect(() => scopes("sms")).toThrow("scopes");
    expect(scopeOf("notifications.list")).toBe("notifications");
    expect(scopeOf("notifications.action")).toBe("notifications");
    expect(scopeOf("signals.call_log")).toBe("signals");
    expect(scopeOf("mms.send")).toBe("sms");
    expect(scopeOf("voice.dial")).toBe("voice");
    expect(scopeOf("unknown.op")).toBeUndefined();

    const f = devicesFixture(); const cp = new ControlPlane(f.devices, memoryState());
    const { token } = await cp.enrollment(["sms", "voice", "notifications", "signals"]);
    const consumed = await cp.consumeEnrollment(token);
    expect(consumed.scopes).toEqual(["sms", "voice", "notifications", "signals"]);
    const registered = await cp.register({ fcmToken: "phone-token" }, consumed.scopes);
    expect((await cp.capabilities(registered.device.id)).grants).toEqual(["sms", "voice", "notifications", "signals"]);
    await cp.grant(registered.device.id, ["notifications", "signals"]);
    expect((await cp.capabilities(registered.device.id)).grants).toEqual(["notifications", "signals"]);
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

  test("WebhookEvent includes all 10 events and enqueueDeviceEventWebhook builds exact spec payload", async () => {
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
});
