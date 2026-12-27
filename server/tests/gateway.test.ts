import { afterEach, expect, test } from "bun:test";
import { createHmac } from "node:crypto";
import { PGlite } from "@electric-sql/pglite";
import { pgcrypto } from "@electric-sql/pglite/contrib/pgcrypto";
import { drizzle } from "drizzle-orm/pglite";
import { createStores, createStateStore } from "@brokeboiflex/simp/adapters/drizzle";
import { createGateway, serveBun } from "../src/gateway";
import { devicesFixture, memoryState } from "../../sdk/js/tests/fixtures";
import type { DeviceEvent, GatewayConfig, Stores, WebhookStore } from "@brokeboiflex/simp";

const cleanup: Array<() => Promise<void> | void> = [];
afterEach(async () => { for (const fn of cleanup.splice(0)) await fn(); });
async function setup(extra: Partial<Pick<GatewayConfig, "onDeviceEvent" | "audioRendezvousTimeoutMs">> = {}) {
  const f = devicesFixture();
  const gateway = createGateway({ stores: { devices: f.devices } as Stores, state: memoryState(), serverSecret: "test-admin-secret",
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" }, ...extra });
  const server = await serveBun(gateway, { port: 0, hostname: "127.0.0.1" });
  cleanup.push(async () => { gateway.stop(); await server.stop(true); });
  const request = (path: string, method = "GET", body?: unknown, headers: Record<string, string> = { "x-server-secret": "test-admin-secret" }) => fetch(new URL(path, server.url), { method, headers: { ...headers, "Content-Type": "application/json" }, body: body === undefined ? undefined : JSON.stringify(body) });
  return { ...f, gateway, server, request };
}
async function socket(url: URL, headers: Record<string, string>) {
  const messages: any[] = []; const waiters: Array<(v: any) => void> = [];
  const ws = new WebSocket(url.toString().replace(/^http/, "ws"), { headers });
  ws.addEventListener("message", event => { const message = typeof event.data === "string" ? JSON.parse(event.data) : event.data; const waiter = waiters.shift(); if (waiter) waiter(message); else messages.push(message); });
  await new Promise<void>((resolve, reject) => { ws.onopen = () => resolve(); ws.onerror = () => reject(Error("upgrade failed")); });
  cleanup.push(() => ws.close());
  return { ws, next: () => messages.length ? Promise.resolve(messages.shift()) : new Promise<any>(resolve => waiters.push(resolve)) };
}
test("registration requires enrollment; response never exposes signing hash", async () => {
  const f = await setup();
  expect((await f.request("/devices", "POST", { fcmToken: "fake" }, {})).status).toBe(401);
  const enrollment: any = await (await f.request("/enrollments", "POST", { scopes: ["sms", "voice"] })).json();
  const registered = await f.request("/api/v1/sender/devices", "POST", { fcmToken: "fake", apiKeyHash: "injected" }, { "x-enrollment-token": enrollment.data.token });
  expect(registered.status).toBe(201); const body: any = await registered.json(); expect(body.data.apiKey).toStartWith("sk_"); expect(body.data.apiKeyHash).toBeUndefined();
  expect(f.rows.get(body.data.id).apiKeyHash).not.toBe("injected");
  expect((await f.request("/devices", "POST", { fcmToken: "fake" }, { "x-enrollment-token": enrollment.data.token })).status).toBe(403);
  const listed: any = await (await f.request("/devices")).json(); expect(listed.data.every((d: any) => d.apiKeyHash === undefined)).toBe(true);
});
test("an admin disable revokes the device key; a phone pausing itself keeps it", async () => {
  const f = await setup(); const own = { "x-api-key": f.key };
  const status = { smsId: crypto.randomUUID(), status: "DELIVERED" };
  expect((await f.request(`/devices/${f.id}`, "PATCH", { enabled: false }, own)).status).toBe(200);
  expect((await f.request(`/devices/${f.id}`, "PATCH", { enabled: true }, own)).status).toBe(200);
  expect(f.rows.get(f.id).apiKeyHash).not.toBeNull();
  const disabled: any = await (await f.request(`/devices/${f.id}`, "PATCH", { enabled: false })).json();
  expect(disabled.data.enabled).toBe(false); expect(disabled.data.apiKeyHash).toBeUndefined();
  expect(f.rows.get(f.id).apiKeyHash).toBeNull();
  for (const [path, method, body] of [[`/devices/${f.id}`, "PATCH", { enabled: true }], [`/devices/${f.id}`, "GET", undefined], [`/devices/${f.id}/sms-status`, "PATCH", status], [`/devices/${f.id}/receive-sms`, "POST", { message: "x", sender: "+48500000000", receivedAtInMillis: 1 }], [`/devices/${f.id}/commands`, "GET", undefined]] as const)
    expect((await f.request(path, method, body, own)).status).toBe(403);
  expect((await f.request(`/devices/${f.id}`, "PATCH", { enabled: true })).status).toBe(409);
  expect(f.rows.get(f.id).enabled).toBe(false);
});
test("device key cannot issue voice commands or impersonate another device", async () => {
  const f = await setup(); await f.gateway.control.grant(f.id, ["voice"]);
  const input = { type: "voice.preflight", params: {}, idempotencyKey: "only-admin" };
  expect((await f.request(`/devices/${f.id}/commands`, "POST", input, { "x-api-key": f.key })).status).toBe(401);
  expect((await f.request(`/devices/${crypto.randomUUID()}/commands`, "GET", undefined, { "x-api-key": f.key })).status).toBe(403);
});
test("WebSocket reconnect replays commands until durable result acknowledgement", async () => {
  const f = await setup(); await f.gateway.control.grant(f.id, ["voice"]);
  const c = await f.gateway.control.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "socket" });
  const peer = await socket(new URL(`/devices/${f.id}/socket`, f.server.url), { "x-api-key": f.key });
  peer.ws.send(JSON.stringify({ kind: "hello", capabilities: ["voice"], health: {} }));
  expect((await peer.next()).kind).toBe("ready"); const command = await peer.next(); expect(command.kind).toBe("command");
  peer.ws.send(JSON.stringify({ kind: "result", commandId: c.id, status: "succeeded", result: { telephonyRx: true } }));
  expect((await peer.next()).kind).toBe("result.ack");
  expect(await f.gateway.control.pending(f.id)).toHaveLength(0);
});
test("raw audio requires active matching call and forwards only 320-byte frames", async () => {
  const f = await setup(); await f.gateway.control.grant(f.id, ["voice"]);
  const callId = crypto.randomUUID(); const path = `/devices/${f.id}/audio/${callId}`;
  expect((await f.request(path)).status).toBe(400);
  const control = await socket(new URL(`/devices/${f.id}/socket`, f.server.url), { "x-api-key": f.key });
  control.ws.send(JSON.stringify({ kind: "hello", capabilities: ["voice"], health: {} }));
  await control.next();
  control.ws.send(JSON.stringify({ kind: "event", id: crypto.randomUUID(), type: "voice.call", data: { callId, state: "active", mode: "raw" } }));
  expect((await control.next()).kind).toBe("event.ack");
  const phone = await socket(new URL(path, f.server.url), { "x-api-key": f.key });
  const consumer = await socket(new URL(path, f.server.url), { "x-server-secret": "test-admin-secret" });
  consumer.ws.binaryType = "arraybuffer";
  phone.ws.send(new Uint8Array(320).fill(17));
  expect(new Uint8Array(await consumer.next())).toEqual(new Uint8Array(320).fill(17));
  const closed = new Promise<number>(resolve => phone.ws.addEventListener("close", e => resolve(e.code)));
  phone.ws.send(new Uint8Array(319)); expect(await closed).toBe(1008);
});
test("revoking a scope clears live phone authority before closing the socket", async () => {
  const f = await setup(); await f.gateway.control.grant(f.id, ["voice"]);
  const control = await socket(new URL(`/devices/${f.id}/socket`, f.server.url), { "x-api-key": f.key });
  control.ws.send(JSON.stringify({ kind: "hello", capabilities: ["voice"], health: {} }));
  await control.next();
  await f.gateway.control.grant(f.id, []);
  const revoked = await control.next();
  expect(revoked.kind).toBe("ready"); expect(revoked.grants).toEqual([]);
});

test("partial scope updates send remaining grants before closing; disabling device sends empty grants", async () => {
  const f = await setup();
  await f.gateway.control.grant(f.id, ["sms", "voice", "notifications"]);
  const control1 = await socket(new URL(`/devices/${f.id}/socket`, f.server.url), { "x-api-key": f.key });
  control1.ws.send(JSON.stringify({ kind: "hello", capabilities: ["sms", "voice", "notifications"], health: {} }));
  expect((await control1.next()).grants).toEqual(["sms", "voice", "notifications"]);

  // Revoke only voice while keeping sms + notifications: ready frame carries remaining grants (not []).
  const closed1 = new Promise<number>(resolve => control1.ws.addEventListener("close", e => resolve(e.code)));
  expect((await f.request(`/devices/${f.id}/capabilities`, "PATCH", { scopes: ["sms", "notifications"] })).status).toBe(200);
  const partial = await control1.next();
  expect(partial.kind).toBe("ready");
  expect(partial.grants).toEqual(["sms", "notifications"]);
  expect(await closed1).toBe(1000);

  // Reconnect and disable the device: ready frame sends empty grants before closing.
  const control2 = await socket(new URL(`/devices/${f.id}/socket`, f.server.url), { "x-api-key": f.key });
  control2.ws.send(JSON.stringify({ kind: "hello", capabilities: ["sms", "notifications"], health: {} }));
  expect((await control2.next()).grants).toEqual(["sms", "notifications"]);
  const closed2 = new Promise<number>(resolve => control2.ws.addEventListener("close", e => resolve(e.code)));
  expect((await f.request(`/devices/${f.id}`, "PATCH", { enabled: false })).status).toBe(200);
  const disabled = await control2.next();
  expect(disabled.kind).toBe("ready");
  expect(disabled.grants).toEqual([]);
  expect(await closed2).toBe(1000);
});

test("programmatic updateDevice and revokeDevice with uppercase UUIDs close live sockets and audio sessions", async () => {
  const f = await setup();
  await f.gateway.control.grant(f.id, ["sms", "voice"]);
  const upper = f.id.toUpperCase();

  // Disable via programmatic updateDevice(UPPER_UUID, { enabled: false }) with active raw audio attached.
  const callId = crypto.randomUUID();
  const control1 = await socket(new URL(`/devices/${f.id}/socket`, f.server.url), { "x-api-key": f.key });
  control1.ws.send(JSON.stringify({ kind: "hello", capabilities: ["sms", "voice"], health: {} }));
  expect((await control1.next()).grants).toEqual(["sms", "voice"]);
  control1.ws.send(JSON.stringify({ kind: "event", id: crypto.randomUUID(), type: "voice.call", data: { callId, state: "active", mode: "raw" } }));
  expect((await control1.next()).kind).toBe("event.ack");
  const phoneAudio = await socket(new URL(`/devices/${f.id}/audio/${callId}`, f.server.url), { "x-api-key": f.key });

  const closed1 = new Promise<number>(resolve => control1.ws.addEventListener("close", e => resolve(e.code)));
  const audioClosed = new Promise<void>(resolve => phoneAudio.ws.addEventListener("close", () => resolve()));
  await f.gateway.sender.updateDevice(upper, { enabled: false });
  const disabled = await control1.next();
  expect(disabled.kind).toBe("ready");
  expect(disabled.grants).toEqual([]);
  expect(await closed1).toBe(1000);
  await audioClosed;

  // Re-enable, reconnect, and revoke via programmatic revokeDevice(UPPER_UUID).
  await f.gateway.sender.updateDevice(upper, { enabled: true });
  const control2 = await socket(new URL(`/devices/${f.id}/socket`, f.server.url), { "x-api-key": f.key });
  control2.ws.send(JSON.stringify({ kind: "hello", capabilities: ["sms", "voice"], health: {} }));
  expect((await control2.next()).grants).toEqual(["sms", "voice"]);

  const closed2 = new Promise<number>(resolve => control2.ws.addEventListener("close", e => resolve(e.code)));
  await f.gateway.sender.revokeDevice(upper);
  const revoked = await control2.next();
  expect(revoked.kind).toBe("ready");
  expect(revoked.grants).toEqual([]);
  expect(await closed2).toBe(1000);
  expect(f.rows.get(f.id).enabled).toBe(false);
  expect(f.rows.get(f.id).apiKeyHash).toBeNull();
});

test("POST /devices/{id}/events enforces device-key-only auth and rejects disabled devices", async () => {
  const f = await setup();
  await f.gateway.control.grant(f.id, ["notifications", "signals"]);
  const notifEvent = {
    id: crypto.randomUUID(),
    type: "notifications.posted",
    data: { key: "0|com.chat|1", packageName: "com.chat", postTime: 1000, title: "Hello" },
  };

  // Admin secret alone is rejected with 403 (device-key only).
  expect((await f.request(`/devices/${f.id}/events`, "POST", notifEvent)).status).toBe(403);
  // Missing credentials rejected with 403.
  expect((await f.request(`/devices/${f.id}/events`, "POST", notifEvent, {})).status).toBe(403);
  // Wrong device id with this device's key rejected with 403.
  expect((await f.request(`/devices/${crypto.randomUUID()}/events`, "POST", notifEvent, { "x-api-key": f.key })).status).toBe(403);

  // Owning enabled device succeeds.
  const ok = await f.request(`/devices/${f.id}/events`, "POST", notifEvent, { "x-api-key": f.key });
  expect(ok.status).toBe(200);
  const okBody: any = await ok.json();
  expect(okBody.data).toMatchObject({ id: notifEvent.id, sequence: 1, type: "notifications.posted" });

  // Phone pausing itself (enabled: false, key still present) is rejected with 403.
  expect((await f.request(`/devices/${f.id}`, "PATCH", { enabled: false }, { "x-api-key": f.key })).status).toBe(200);
  expect((await f.request(`/devices/${f.id}/events`, "POST", { ...notifEvent, id: crypto.randomUUID() }, { "x-api-key": f.key })).status).toBe(403);

  // Re-enabling works; missing scope grant rejected with 403; invalid payload rejected with 400.
  expect((await f.request(`/devices/${f.id}`, "PATCH", { enabled: true }, { "x-api-key": f.key })).status).toBe(200);
  expect((await f.request(`/devices/${f.id}/events`, "POST", { id: crypto.randomUUID(), type: "voice.call", data: { callId: "c1", state: "active", mode: "raw" } }, { "x-api-key": f.key })).status).toBe(403);
  expect((await f.request(`/devices/${f.id}/events`, "POST", { id: crypto.randomUUID(), type: "notifications.posted", data: { key: "", packageName: "com.chat", postTime: 1 } }, { "x-api-key": f.key })).status).toBe(400);
});

test("events deduplicate case-insensitively across WS and HTTP, fire onDeviceEvent once, and filter by exact type", async () => {
  const observed: Array<[string, DeviceEvent]> = [];
  const f = await setup({ onDeviceEvent: (deviceId, event) => { observed.push([deviceId, event]); } });
  await f.gateway.control.grant(f.id, ["voice", "notifications", "signals"]);

  const control = await socket(new URL(`/devices/${f.id}/socket`, f.server.url), { "x-api-key": f.key });
  control.ws.send(JSON.stringify({ kind: "hello", capabilities: ["voice", "notifications", "signals"], health: {} }));
  await control.next();

  // 1. Send notifications.posted over WS with uppercase UUID.
  const id1 = crypto.randomUUID().toUpperCase();
  const notifData = { key: "0|com.app|1", packageName: "com.app", postTime: 100 };
  control.ws.send(JSON.stringify({ kind: "event", id: id1, type: "notifications.posted", data: notifData }));
  expect(await control.next()).toEqual({ kind: "event.ack", id: id1 });

  // Replay the same UUID in lowercase over HTTP -> returns original event, does NOT re-fire onDeviceEvent.
  const dupHttp = await f.request(`/devices/${f.id}/events`, "POST", { id: id1.toLowerCase(), type: "notifications.posted", data: notifData }, { "x-api-key": f.key });
  expect(dupHttp.status).toBe(200);
  const dupBody: any = await dupHttp.json();
  expect(dupBody.data.id).toBe(id1.toLowerCase());
  expect(dupBody.data.sequence).toBe(1);
  expect(observed).toHaveLength(1);

  // 2. Send signals.status over HTTP with lowercase UUID, then replay uppercase UUID over WS.
  const id2 = crypto.randomUUID().toLowerCase();
  const sigData = { collectedAt: 200, reason: "network", battery: { level: 80 }, network: { connected: true, transport: "wifi" }, sims: [] };
  const sigHttp = await f.request(`/devices/${f.id}/events`, "POST", { id: id2, type: "signals.status", data: sigData }, { "x-api-key": f.key });
  expect(sigHttp.status).toBe(200);
  expect(((await sigHttp.json()) as any).data.sequence).toBe(2);

  control.ws.send(JSON.stringify({ kind: "event", id: id2.toUpperCase(), type: "signals.status", data: sigData }));
  expect(await control.next()).toEqual({ kind: "event.ack", id: id2.toUpperCase() });
  expect(observed).toHaveLength(2);

  // 3. Send notifications.removed over HTTP.
  const id3 = crypto.randomUUID();
  const remHttp = await f.request(`/devices/${f.id}/events`, "POST", { id: id3, type: "notifications.removed", data: { key: "0|com.app|1", packageName: "com.app", removedAt: 300, reason: "click" } }, { "x-api-key": f.key });
  expect(remHttp.status).toBe(200);
  expect(observed).toHaveLength(3);
  expect(observed.map(([dev, ev]) => [dev, ev.type, ev.sequence])).toEqual([
    [f.id, "notifications.posted", 1],
    [f.id, "signals.status", 2],
    [f.id, "notifications.removed", 3],
  ]);

  // GET /devices/{id}/events with exact type filter preserves shared monotonic sequence.
  const all: any = await (await f.request(`/devices/${f.id}/events?after=0`)).json();
  expect(all.data.map((e: DeviceEvent) => [e.sequence, e.type])).toEqual([
    [1, "notifications.posted"],
    [2, "signals.status"],
    [3, "notifications.removed"],
  ]);
  const onlySignals: any = await (await f.request(`/devices/${f.id}/events?after=0&type=signals.status`)).json();
  expect(onlySignals.data.map((e: DeviceEvent) => e.sequence)).toEqual([2]);
  const afterSignals: any = await (await f.request(`/devices/${f.id}/events?after=2&type=signals.status`)).json();
  expect(afterSignals.data).toEqual([]);
  const onlyRemoved: any = await (await f.request(`/devices/${f.id}/events?after=1&type=notifications.removed`)).json();
  expect(onlyRemoved.data.map((e: DeviceEvent) => e.sequence)).toEqual([3]);

  // Invalid / empty / wildcard type and non-decimal after values return 400.
  for (const qs of [
    "?type=", "?type=notifications.*", "?type=*", "?type=bogus",
    "?after=", "?after=%20", "?after=1e2", "?after=0x10", "?after=+1", "?after=1.0", "?after=-1", "?after=abc",
  ]) {
    expect((await f.request(`/devices/${f.id}/events${qs}`)).status).toBe(400);
  }
});

test("onDeviceEvent sync throws and async rejections are isolated across WebSocket and HTTP", async () => {
  let mode: "sync" | "async" = "sync";
  let calls = 0;
  const f = await setup({
    onDeviceEvent: () => {
      calls++;
      if (mode === "sync") throw new Error("sync failure");
      return Promise.reject(new Error("async failure"));
    },
  });
  await f.gateway.control.grant(f.id, ["voice", "notifications"]);

  // WebSocket: sync throw during voice.call(active) still acks, keeps socket alive, and registers activeCalls for audio.
  const callId = crypto.randomUUID();
  const control = await socket(new URL(`/devices/${f.id}/socket`, f.server.url), { "x-api-key": f.key });
  control.ws.send(JSON.stringify({ kind: "hello", capabilities: ["voice", "notifications"], health: {} }));
  expect((await control.next()).kind).toBe("ready");

  const wsId1 = crypto.randomUUID();
  control.ws.send(JSON.stringify({ kind: "event", id: wsId1, type: "voice.call", data: { callId, state: "active", mode: "raw" } }));
  expect(await control.next()).toEqual({ kind: "event.ack", id: wsId1 });
  expect(calls).toBe(1);

  // Raw audio attaches cleanly -> proves activeCalls was updated despite sync throw in onDeviceEvent.
  const phoneAudio = await socket(new URL(`/devices/${f.id}/audio/${callId}`, f.server.url), { "x-api-key": f.key });
  const audioClosed = new Promise<number>(resolve => phoneAudio.ws.addEventListener("close", e => resolve(e.code)));

  // WebSocket: async rejection during voice.call(ended) still acks, closes audio, and keeps control socket alive.
  mode = "async";
  const wsId2 = crypto.randomUUID();
  control.ws.send(JSON.stringify({ kind: "event", id: wsId2, type: "voice.call", data: { callId, state: "ended", mode: "raw" } }));
  expect(await control.next()).toEqual({ kind: "event.ack", id: wsId2 });
  expect(await audioClosed).toBe(1000);
  expect(calls).toBe(2);

  // Control socket is still alive for subsequent heartbeat and ignores replay without re-calling onDeviceEvent.
  control.ws.send(JSON.stringify({ kind: "event", id: wsId2.toUpperCase(), type: "voice.call", data: { callId, state: "ended", mode: "raw" } }));
  expect(await control.next()).toEqual({ kind: "event.ack", id: wsId2.toUpperCase() });
  expect(calls).toBe(2);
  control.ws.send(JSON.stringify({ kind: "heartbeat", capabilities: ["voice", "notifications"], health: {} }));
  expect((await control.next()).kind).toBe("ready");

  // HTTP POST /devices/{id}/events: both sync throw and async rejection still return 200 and persist once.
  mode = "sync";
  const httpId1 = crypto.randomUUID();
  const h1 = await f.request(`/devices/${f.id}/events`, "POST", { id: httpId1, type: "notifications.posted", data: { key: "k1", packageName: "com.app", postTime: 1 } }, { "x-api-key": f.key });
  expect(h1.status).toBe(200);
  expect(calls).toBe(3);
  const h1Dup = await f.request(`/devices/${f.id}/events`, "POST", { id: httpId1, type: "notifications.posted", data: { key: "k1", packageName: "com.app", postTime: 1 } }, { "x-api-key": f.key });
  expect(h1Dup.status).toBe(200);
  expect(calls).toBe(3);

  mode = "async";
  const httpId2 = crypto.randomUUID();
  const h2 = await f.request(`/devices/${f.id}/events`, "POST", { id: httpId2, type: "notifications.posted", data: { key: "k2", packageName: "com.app", postTime: 2 } }, { "x-api-key": f.key });
  expect(h2.status).toBe(200);
  expect(calls).toBe(4);
  expect((await f.gateway.control.events(f.id)).map(e => e.id)).toEqual([wsId1, wsId2, httpId1, httpId2]);
});

test("notifications and signals commands enforce exact 131072 / 131073 byte result limits over Bun WebSocket and HTTP", async () => {
  const f = await setup();
  const enr: any = await (await f.request("/enrollments", "POST", { scopes: ["notifications", "signals"] })).json();
  const reg: any = await (await f.request("/devices", "POST", { fcmToken: "tok" }, { "x-enrollment-token": enr.data.token })).json();
  const devId = reg.data.id;
  const devKey = reg.data.apiKey;

  const exactBody = (commandId: string, targetBytes: number) => {
    const base = { commandId, status: "succeeded", result: { d: "" } };
    const pad = targetBytes - Buffer.byteLength(JSON.stringify(base), "utf8");
    return { ...base, result: { d: "x".repeat(pad) } };
  };

  // HTTP: exact 131072 bytes accepted, 131073 bytes rejected with 400.
  const cmdHttpOk: any = await (await f.request(`/devices/${devId}/commands`, "POST", { type: "notifications.list", params: { limit: 50 }, idempotencyKey: "http-exact" })).json();
  const okPayload = exactBody(cmdHttpOk.data.id, 131_072);
  expect(Buffer.byteLength(JSON.stringify(okPayload), "utf8")).toBe(131_072);
  expect((await f.request(`/devices/${devId}/results`, "POST", okPayload, { "x-api-key": devKey })).status).toBe(200);

  const cmdHttpOver: any = await (await f.request(`/devices/${devId}/commands`, "POST", { type: "notifications.list", params: { limit: 50 }, idempotencyKey: "http-over" })).json();
  const overPayload = exactBody(cmdHttpOver.data.id, 131_073);
  expect(Buffer.byteLength(JSON.stringify(overPayload), "utf8")).toBe(131_073);
  expect((await f.request(`/devices/${devId}/results`, "POST", overPayload, { "x-api-key": devKey })).status).toBe(400);

  // Bun WebSocket: exact 131072-byte result accepted and acked; 131073-byte result closes socket with 1008.
  const cmdWsOk: any = await (await f.request(`/devices/${devId}/commands`, "POST", { type: "signals.call_log", params: { limit: 100 }, idempotencyKey: "ws-exact" })).json();
  const peer = await socket(new URL(`/devices/${devId}/socket`, f.server.url), { "x-api-key": devKey });
  peer.ws.send(JSON.stringify({ kind: "hello", capabilities: ["notifications", "signals"], health: { signals: { status: "ready" } } }));
  expect((await peer.next()).kind).toBe("ready");
  // Drain the two pending commands (cmdHttpOver + cmdWsOk).
  expect((await peer.next()).kind).toBe("command");
  expect((await peer.next()).kind).toBe("command");

  const wsOk = exactBody(cmdWsOk.data.id, 131_072);
  peer.ws.send(JSON.stringify({ kind: "result", ...wsOk }));
  expect(await peer.next()).toEqual({ kind: "result.ack", commandId: cmdWsOk.data.id });
  const wsRec: any = await (await f.request(`/devices/${devId}/commands/${cmdWsOk.data.id}`)).json();
  expect(wsRec.data.status).toBe("succeeded");
  expect(wsRec.data.result.d.length).toBe(wsOk.result.d.length);

  const closed = new Promise<number>(resolve => peer.ws.addEventListener("close", e => resolve(e.code)));
  peer.ws.send(JSON.stringify({ kind: "result", ...exactBody(cmdHttpOver.data.id, 131_073) }));
  expect(await closed).toBe(1008);
});

test("device events fan out to real signed webhooks once across WS and HTTP without re-delivery on replay", async () => {
  const pg = new PGlite({ extensions: { pgcrypto } });
  await pg.exec(await Bun.file(new URL("../../sdk/js/schema.sql", import.meta.url)).text());
  const db = drizzle(pg);
  const stores = createStores(db);
  const gateway = createGateway({
    stores,
    state: createStateStore(db),
    serverSecret: "test-admin-secret",
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  gateway.control.onQueued = async () => {};

  const received: Array<{ rawBody: string; signature: string | null; event: string | null; contentType: string | null }> = [];
  const receiver = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    async fetch(req) {
      received.push({
        rawBody: await req.text(),
        signature: req.headers.get("x-anytech-signature"),
        event: req.headers.get("x-anytech-event"),
        contentType: req.headers.get("content-type"),
      });
      return new Response("ok", { status: 200 });
    },
  });
  const server = await serveBun(gateway, { hostname: "127.0.0.1", port: 0 });
  const stopWebhooks = gateway.sender.startWebhookDelivery(50);
  const req = (path: string, method = "GET", body?: unknown, headers: Record<string, string> = { "x-server-secret": "test-admin-secret" }) =>
    fetch(new URL(path, server.url), {
      method,
      headers: { ...headers, "Content-Type": "application/json" },
      body: body === undefined ? undefined : JSON.stringify(body),
    });

  try {
    const enr: any = await (await req("/enrollments", "POST", { scopes: ["notifications", "signals"] })).json();
    const reg: any = await (await req("/devices", "POST", { fcmToken: "tok" }, { "x-enrollment-token": enr.data.token })).json();
    const deviceId: string = reg.data.id;
    const deviceKey: string = reg.data.apiKey;

    const signingSecret = "webhook-device-event-secret-0123";
    const subRes = await req("/webhooks", "POST", {
      deliveryUrl: receiver.url.href,
      signingSecret,
      events: ["notifications.posted", "signals.status"],
      isActive: true,
    });
    expect(subRes.status).toBe(201);
    const subId: string = ((await subRes.json()) as any).data.id;

    // 1. Emit notifications.posted over WebSocket with uppercase UUID.
    const control = await socket(new URL(`/devices/${deviceId}/socket`, server.url), { "x-api-key": deviceKey });
    control.ws.send(JSON.stringify({ kind: "hello", capabilities: ["notifications", "signals"], health: {} }));
    expect((await control.next()).kind).toBe("ready");

    const wsEventId = crypto.randomUUID().toUpperCase();
    const notifData = {
      key: "0|com.chat|1|null|10001",
      packageName: "com.chat",
      id: 1,
      postTime: 1760000000000,
      ongoing: false,
      clearable: true,
      title: "Hello",
      actions: [{ index: 0, title: "Reply", replyable: true, replyLabel: "Write a reply" }],
    };
    control.ws.send(JSON.stringify({ kind: "event", id: wsEventId, type: "notifications.posted", data: notifData }));
    expect(await control.next()).toEqual({ kind: "event.ack", id: wsEventId });

    // Replay the exact same event UUID in mixed case over HTTP -> must NOT enqueue a second webhook.
    const mixedWsId = `${wsEventId.slice(0, 8).toLowerCase()}${wsEventId.slice(8).toUpperCase()}`;
    const replayWs = await req(`/devices/${deviceId}/events`, "POST", {
      id: mixedWsId,
      type: "notifications.posted",
      data: notifData,
    }, { "x-api-key": deviceKey });
    expect(replayWs.status).toBe(200);
    expect(((await replayWs.json()) as any).data.sequence).toBe(1);

    // 2. Emit signals.status over HTTP, then replay with uppercase UUID over HTTP.
    const httpEventId = crypto.randomUUID().toLowerCase();
    const sigData = {
      collectedAt: 1760000001000,
      reason: "battery",
      battery: { level: 75, charging: false },
      network: { connected: true, transport: "wifi" },
      sims: [],
    };
    const postedSig = await req(`/devices/${deviceId}/events`, "POST", {
      id: httpEventId,
      type: "signals.status",
      data: sigData,
    }, { "x-api-key": deviceKey });
    expect(postedSig.status).toBe(200);
    const sigEvent = ((await postedSig.json()) as any).data;
    expect(sigEvent.sequence).toBe(2);

    const replayHttp = await req(`/devices/${deviceId}/events`, "POST", {
      id: httpEventId.toUpperCase(),
      type: "signals.status",
      data: sigData,
    }, { "x-api-key": deviceKey });
    expect(replayHttp.status).toBe(200);
    expect(((await replayHttp.json()) as any).data.sequence).toBe(2);

    // 3. Emit an unsubscribed event (notifications.removed) -> stored, but no webhook.
    const unsub = await req(`/devices/${deviceId}/events`, "POST", {
      id: crypto.randomUUID(),
      type: "notifications.removed",
      data: { key: "0|com.chat|1|null|10001", packageName: "com.chat", removedAt: 1760000002000, reason: "cancel" },
    }, { "x-api-key": deviceKey });
    expect(unsub.status).toBe(200);

    // Wait for both subscribed deliveries to land.
    const deadline = Date.now() + 5_000;
    while (received.length < 2 && Date.now() < deadline) {
      await Bun.sleep(25);
    }
    // Let two additional scheduler ticks pass to verify delivered rows are never re-delivered.
    await Bun.sleep(150);
    stopWebhooks();
    await Bun.sleep(60);

    expect(received).toHaveLength(2);
    for (const delivery of received) {
      expect(delivery.contentType).toBe("application/json");
      const expectedSig = createHmac("sha256", signingSecret).update(delivery.rawBody).digest("hex");
      expect(delivery.signature).toBe(expectedSig);
      const parsed = JSON.parse(delivery.rawBody);
      expect(delivery.event).toBe(parsed.event);
    }

    const byEvent = Object.fromEntries(received.map(d => [d.event, JSON.parse(d.rawBody)]));
    expect(byEvent["notifications.posted"]).toEqual({
      event: "notifications.posted",
      deviceId,
      eventId: wsEventId.toLowerCase(),
      sequence: 1,
      data: notifData,
      createdAt: expect.any(Number),
    });
    expect(byEvent["signals.status"]).toEqual({
      event: "signals.status",
      deviceId,
      eventId: httpEventId,
      sequence: 2,
      data: sigData,
      createdAt: sigEvent.createdAt,
    });

    // Audit rows in GET /webhooks/notifications have smsId: null and completed delivery metadata.
    const notifs: any = await (await req(`/webhooks/notifications?webhookSubscriptionId=${subId}`)).json();
    expect(notifs.data.data).toHaveLength(2);
    for (const row of notifs.data.data) {
      expect(row.smsId).toBeNull();
      expect(row.deliveredAt).toBeString();
      expect(row.nextDeliveryAttemptAt).toBeNull();
      expect(row.deliveryAttemptCount).toBe(1);
    }
    const subAfter: any = await (await req(`/webhooks/${subId}`)).json();
    expect(subAfter.data).toMatchObject({
      successfulDeliveryCount: 2,
      deliveryAttemptCount: 2,
      deliveryFailureCount: 0,
    });
  } finally {
    stopWebhooks();
    gateway.stop();
    void receiver.stop(true);
    await server.stop(true);
    await pg.close();
  }
}, 20_000);

test("failing webhook store never rolls back events, closes WebSockets, or blocks onDeviceEvent", async () => {
  const f = devicesFixture();
  let webhookMode: "sync" | "async" | "ok" = "sync";
  const enqueued: Array<{ event: string; payload: Record<string, unknown> }> = [];
  const observed: Array<[string, DeviceEvent]> = [];
  let observerThrows = false;

  const flakyWebhooks = {
    listActiveSubscriptionsForEvent: (event: string) => {
      if (webhookMode === "sync") throw new Error("webhook store sync down");
      return Promise.resolve([{ id: crypto.randomUUID(), isActive: true, events: [event] } as any]);
    },
    createNotification: async (input: any) => {
      if (webhookMode === "async") throw new Error("webhook store async down");
      enqueued.push({ event: input.event, payload: input.payload });
      return { id: crypto.randomUUID(), ...input };
    },
  } as unknown as WebhookStore;

  const gateway = createGateway({
    stores: { devices: f.devices, webhooks: flakyWebhooks } as Stores,
    state: memoryState(),
    serverSecret: "test-admin-secret",
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    onDeviceEvent: (deviceId, event) => {
      observed.push([deviceId, event]);
      if (observerThrows) throw new Error("observer boom");
    },
  });
  const server = await serveBun(gateway, { port: 0, hostname: "127.0.0.1" });
  cleanup.push(async () => { gateway.stop(); await server.stop(true); });
  const req = (path: string, method = "GET", body?: unknown, headers: Record<string, string> = { "x-server-secret": "test-admin-secret" }) =>
    fetch(new URL(path, server.url), {
      method,
      headers: { ...headers, "Content-Type": "application/json" },
      body: body === undefined ? undefined : JSON.stringify(body),
    });

  await gateway.control.grant(f.id, ["voice", "notifications"]);

  // 1. Sync throw in webhook store over WebSocket: event still stored, acked, socket alive, onDeviceEvent still runs.
  const control = await socket(new URL(`/devices/${f.id}/socket`, server.url), { "x-api-key": f.key });
  control.ws.send(JSON.stringify({ kind: "hello", capabilities: ["voice", "notifications"], health: {} }));
  expect((await control.next()).kind).toBe("ready");

  const wsId = crypto.randomUUID();
  control.ws.send(JSON.stringify({ kind: "event", id: wsId, type: "notifications.posted", data: { key: "k1", packageName: "com.app", postTime: 1 } }));
  expect(await control.next()).toEqual({ kind: "event.ack", id: wsId });
  expect(observed).toHaveLength(1);
  expect(observed[0][1].id).toBe(wsId);
  // Socket remains open and responsive.
  control.ws.send(JSON.stringify({ kind: "heartbeat", capabilities: ["voice", "notifications"], health: {} }));
  expect((await control.next()).kind).toBe("ready");

  // 2. Async rejection in webhook store over HTTP: returns 200, stores event, and still runs onDeviceEvent.
  webhookMode = "async";
  const httpId1 = crypto.randomUUID();
  const h1 = await req(`/devices/${f.id}/events`, "POST", {
    id: httpId1,
    type: "notifications.posted",
    data: { key: "k2", packageName: "com.app", postTime: 2 },
  }, { "x-api-key": f.key });
  expect(h1.status).toBe(200);
  expect(observed).toHaveLength(2);
  expect(observed[1][1].id).toBe(httpId1);

  // 3. Throwing onDeviceEvent still allows webhook fan-out to succeed and commit the event.
  webhookMode = "ok";
  observerThrows = true;
  const httpId2 = crypto.randomUUID();
  const h2 = await req(`/devices/${f.id}/events`, "POST", {
    id: httpId2,
    type: "notifications.posted",
    data: { key: "k3", packageName: "com.app", postTime: 3 },
  }, { "x-api-key": f.key });
  expect(h2.status).toBe(200);
  expect(observed).toHaveLength(3);
  expect(enqueued).toHaveLength(1);
  expect(enqueued[0].payload.eventId).toBe(httpId2);
  expect((await gateway.control.events(f.id)).map(e => e.id)).toEqual([wsId, httpId1, httpId2]);
});
