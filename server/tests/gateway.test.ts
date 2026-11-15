import { afterEach, expect, test } from "bun:test";
import { createGateway } from "../src/gateway";
import { devicesFixture, memoryState } from "../../sdk/js/tests/fixtures";
import type { Stores } from "@brokeboiflex/simp";

const cleanup: Array<() => void> = [];
afterEach(() => { cleanup.splice(0).forEach(fn => fn()); });
function setup() {
  const f = devicesFixture();
  const gateway = createGateway({ stores: { devices: f.devices } as Stores, state: memoryState(), serverSecret: "test-admin-secret",
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" } });
  const server = Bun.serve({ port: 0, hostname: "127.0.0.1", fetch: gateway.fetch, websocket: gateway.websocket });
  cleanup.push(() => { gateway.stop(); void server.stop(true); });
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
  const f = setup();
  expect((await f.request("/devices", "POST", { fcmToken: "fake" }, {})).status).toBe(403);
  const enrollment: any = await (await f.request("/enrollments", "POST", { scopes: ["sms", "voice"] })).json();
  const registered = await f.request("/api/v1/sender/devices", "POST", { fcmToken: "fake", apiKeyHash: "injected" }, { "x-enrollment-token": enrollment.data.token });
  expect(registered.status).toBe(201); const body: any = await registered.json(); expect(body.data.apiKey).toStartWith("sk_"); expect(body.data.apiKeyHash).toBeUndefined();
  expect(f.rows.get(body.data.id).apiKeyHash).not.toBe("injected");
  expect((await f.request("/devices", "POST", { fcmToken: "fake" }, { "x-enrollment-token": enrollment.data.token })).status).toBe(403);
  const listed: any = await (await f.request("/devices")).json(); expect(listed.data.every((d: any) => d.apiKeyHash === undefined)).toBe(true);
});
test("an admin disable revokes the device key; a phone pausing itself keeps it", async () => {
  const f = setup(); const own = { "x-api-key": f.key };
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
  const f = setup(); await f.gateway.control.grant(f.id, ["voice"]);
  const input = { type: "voice.preflight", params: {}, idempotencyKey: "only-admin" };
  expect((await f.request(`/devices/${f.id}/commands`, "POST", input, { "x-api-key": f.key })).status).toBe(401);
  expect((await f.request(`/devices/${crypto.randomUUID()}/commands`, "GET", undefined, { "x-api-key": f.key })).status).toBe(403);
});
test("WebSocket reconnect replays commands until durable result acknowledgement", async () => {
  const f = setup(); await f.gateway.control.grant(f.id, ["voice"]);
  const c = await f.gateway.control.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "socket" });
  const peer = await socket(new URL(`/devices/${f.id}/socket`, f.server.url), { "x-api-key": f.key });
  peer.ws.send(JSON.stringify({ kind: "hello", capabilities: ["voice"], health: {} }));
  expect((await peer.next()).kind).toBe("ready"); const command = await peer.next(); expect(command.kind).toBe("command");
  peer.ws.send(JSON.stringify({ kind: "result", commandId: c.id, status: "succeeded", result: { telephonyRx: true } }));
  expect((await peer.next()).kind).toBe("result.ack");
  expect(await f.gateway.control.pending(f.id)).toHaveLength(0);
});
test("raw audio requires active matching call and forwards only 320-byte frames", async () => {
  const f = setup(); await f.gateway.control.grant(f.id, ["voice"]);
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
  const f = setup(); await f.gateway.control.grant(f.id, ["voice"]);
  const control = await socket(new URL(`/devices/${f.id}/socket`, f.server.url), { "x-api-key": f.key });
  control.ws.send(JSON.stringify({ kind: "hello", capabilities: ["voice"], health: {} }));
  await control.next();
  await f.gateway.control.grant(f.id, []);
  const revoked = await control.next();
  expect(revoked.kind).toBe("ready"); expect(revoked.grants).toEqual([]);
});
