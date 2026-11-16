import { describe, expect, test } from "bun:test";
import { createHmac } from "node:crypto";
import { ControlPlane, createCommandTransport, hashApiKey, wakeMessage, type DeviceStore, type StateStore } from "../src";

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
});
