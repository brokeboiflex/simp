// The Node host over node:http and `ws`, as Express/Connect hosts embed it.
import { afterEach, expect, test } from "bun:test";
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import { WebSocket, WebSocketServer } from "ws";
import {
  createGateway,
  MAX_WS_PAYLOAD_BYTES,
  setupLink,
  type DeviceEvent,
  type GatewayConfig,
  type Stores,
} from "../src/index.js";
import { nodeListener, nodeUpgrade } from "../src/hosts/node.js";
import { devicesFixture, memoryState } from "./fixtures.js";

const secret = "node-host-secret";
const cleanup: Array<() => void> = [];
afterEach(() => {
  cleanup.splice(0).forEach((fn) => fn());
});

async function setup(
  extra: Partial<Pick<GatewayConfig, "onDeviceEvent">> & {
    maxBodyBytes?: number;
    wsMaxPayload?: number;
  } = {},
) {
  const { wsMaxPayload = MAX_WS_PAYLOAD_BYTES, maxBodyBytes: _unused, ...gatewayExtra } = extra;
  const bodyLimit = "maxBodyBytes" in extra ? extra.maxBodyBytes : 1024;
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    ...gatewayExtra,
  });
  const wss = new WebSocketServer({ noServer: true, maxPayload: wsMaxPayload });
  const upgrade = nodeUpgrade(gateway, wss);
  const server = createServer(
    nodeListener(gateway, bodyLimit === undefined ? {} : { maxBodyBytes: bodyLimit }),
  );
  server.on("upgrade", (req, socket, head) => {
    if (!upgrade(req, socket, head)) socket.destroy();
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  cleanup.push(() => {
    gateway.stop();
    wss.close();
    server.close();
  });
  const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  const request = (
    path: string,
    method = "GET",
    body?: unknown,
    headers: Record<string, string> = { "x-server-secret": secret },
  ) =>
    fetch(base + path, {
      method,
      headers: { ...headers, "Content-Type": "application/json" },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  return { ...f, gateway, base, request };
}
function socket(url: string, headers: Record<string, string>) {
  const messages: any[] = [];
  const waiters: Array<(v: any) => void> = [];
  const ws = new WebSocket(url.replace(/^http/, "ws"), { headers });
  ws.on("message", (data, isBinary) => {
    const message = isBinary ? data : JSON.parse(String(data));
    const waiter = waiters.shift();
    if (waiter) waiter(message);
    else messages.push(message);
  });
  cleanup.push(() => ws.close());
  const closed = new Promise<number>((resolve) =>
    ws.on("close", (code) => resolve(code)),
  );
  return {
    ws,
    closed,
    opened: new Promise<void>((resolve) => ws.on("open", () => resolve())),
    next: () =>
      messages.length
        ? Promise.resolve(messages.shift())
        : new Promise<any>((resolve) => waiters.push(resolve)),
  };
}

test("enrollment registers a phone over the Node listener under the legacy prefix", async () => {
  const f = await setup();
  const enrollment: any = await (
    await f.request("/enrollments", "POST", { scopes: ["sms"] })
  ).json();
  const registered = await f.request(
    "/api/v1/sender/devices",
    "POST",
    { fcmToken: "fake" },
    { "x-enrollment-token": enrollment.data.token },
  );
  expect(registered.status).toBe(201);
  const body: any = await registered.json();
  expect(body.data.apiKey).toStartWith("sk_");
  expect(body.data.apiKeyHash).toBeUndefined();
  expect(
    (
      await f.request(
        "/devices",
        "POST",
        { fcmToken: "fake" },
        { "x-enrollment-token": enrollment.data.token },
      )
    ).status,
  ).toBe(403);
});

test("bodies over the configured limit are rejected before the gateway", async () => {
  const f = await setup();
  expect(
    (
      await f.request("/enrollments", "POST", {
        scopes: ["sms"],
        padding: "x".repeat(2048),
      })
    ).status,
  ).toBe(413);
});

test("control socket upgrades at once, authorizes, and delivers queued commands", async () => {
  const f = await setup();
  await f.gateway.control.grant(f.id, ["voice"]);
  const command = await f.gateway.control.submit(f.id, {
    type: "voice.preflight",
    params: {},
    idempotencyKey: "node",
  });
  const peer = socket(`${f.base}/devices/${f.id}/socket`, {
    "x-api-key": f.key,
  });
  await peer.opened;
  peer.ws.send(
    JSON.stringify({ kind: "hello", capabilities: ["voice"], health: {} }),
  );
  expect((await peer.next()).kind).toBe("ready");
  expect((await peer.next()).kind).toBe("command");
  peer.ws.send(
    JSON.stringify({
      kind: "result",
      commandId: command.id,
      status: "succeeded",
      result: {},
    }),
  );
  expect((await peer.next()).kind).toBe("result.ack");
  expect(await f.gateway.control.pending(f.id)).toHaveLength(0);
});

test("a socket with another device's key is closed with 1008 after upgrade", async () => {
  const f = await setup();
  const peer = socket(`${f.base}/devices/${crypto.randomUUID()}/socket`, {
    "x-api-key": f.key,
  });
  expect(await peer.closed).toBe(1008);
});

test("non-SIMP upgrades are left to the host", async () => {
  const f = await setup();
  const peer = socket(`${f.base}/realtime`, {});
  peer.ws.on("error", () => {});
  expect(await peer.closed).toBe(1006);
});

test("setup links percent-encode the base URL and credential", () => {
  expect(
    setupLink({ url: "https://crm.example/api/v1/sender/", token: "a+b c" }),
  ).toBe(
    "simp://setup?url=https%3A%2F%2Fcrm.example%2Fapi%2Fv1%2Fsender%2F&token=a%2Bb%20c",
  );
});

test("a body parser's raw copy is used when the stream was already consumed", async () => {
  const f = devicesFixture();
  const gateway = createGateway({ stores: { devices: f.devices } as Stores, state: memoryState(), serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" } });
  const listener = nodeListener(gateway, { rawBody: req => (req as { rawBody?: Uint8Array }).rawBody });
  const server = createServer(async (req, res) => {
    const chunks: Buffer[] = []; for await (const chunk of req) chunks.push(chunk);
    Object.assign(req, { rawBody: new Uint8Array(Buffer.concat(chunks)) });
    await listener(req, res);
  });
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
  cleanup.push(() => { gateway.stop(); server.close(); });
  const response = await fetch(`http://127.0.0.1:${(server.address() as AddressInfo).port}/enrollments`, {
    method: "POST", headers: { "x-server-secret": secret, "Content-Type": "application/json" }, body: JSON.stringify({ scopes: ["sms"] }) });
  expect(response.status).toBe(200);
  expect(((await response.json()) as any).data.token).toBeString();
});

test("enrollment metadata reaches the host when the phone registers", async () => {
  const f = devicesFixture();
  const registered: Array<[string, unknown]> = [];
  const gateway = createGateway({ stores: { devices: f.devices } as Stores, state: memoryState(), serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" }, onRegistered: (device, metadata) => { registered.push([device.id, metadata]); } });
  const server = createServer(nodeListener(gateway));
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
  cleanup.push(() => { gateway.stop(); server.close(); });
  const { token } = await gateway.control.enrollment(["sms"], { ownerId: "salon-1" });
  const response = await fetch(`http://127.0.0.1:${(server.address() as AddressInfo).port}/devices`, {
    method: "POST", headers: { "x-enrollment-token": token, "Content-Type": "application/json" }, body: JSON.stringify({ fcmToken: "fake" }) });
  expect(response.status).toBe(201);
  const body: any = await response.json();
  expect(registered).toEqual([[body.data.id, { ownerId: "salon-1" }]]);
});

test("POST and GET /devices/{id}/events work over the Node host with auth, dedup, type filter, and onDeviceEvent", async () => {
  const observed: Array<[string, DeviceEvent]> = [];
  const f = await setup({
    onDeviceEvent: (deviceId, event) => {
      observed.push([deviceId, event]);
    },
  });
  await f.gateway.control.grant(f.id, ["notifications", "signals"]);

  const eventId = crypto.randomUUID().toUpperCase();
  const notif = {
    id: eventId,
    type: "notifications.posted",
    data: { key: "0|com.node|1", packageName: "com.node", postTime: 1000, title: "Ping" },
  };
  const sig = {
    id: crypto.randomUUID(),
    type: "signals.status",
    data: { collectedAt: 2000, reason: "initial", battery: { level: 90 }, network: { connected: true }, sims: [] },
  };

  // Device-key-only auth: admin secret and wrong device rejected with 403.
  expect((await f.request(`/devices/${f.id}/events`, "POST", notif)).status).toBe(403);
  expect((await f.request(`/devices/${crypto.randomUUID()}/events`, "POST", notif, { "x-api-key": f.key })).status).toBe(403);

  // Owning enabled device publishes over HTTP and replays case-insensitively over Node WebSocket.
  const posted = await f.request(`/devices/${f.id}/events`, "POST", notif, { "x-api-key": f.key });
  expect(posted.status).toBe(200);
  const postedBody: any = await posted.json();
  expect(postedBody.data).toMatchObject({ id: eventId.toLowerCase(), sequence: 1, type: "notifications.posted" });

  const peer = socket(`${f.base}/devices/${f.id}/socket`, { "x-api-key": f.key });
  await peer.opened;
  peer.ws.send(JSON.stringify({ kind: "hello", capabilities: ["notifications", "signals"], health: {} }));
  expect((await peer.next()).kind).toBe("ready");
  peer.ws.send(JSON.stringify({ kind: "event", ...notif, id: eventId.toLowerCase() }));
  expect(await peer.next()).toEqual({ kind: "event.ack", id: eventId.toLowerCase() });

  const postedSig = await f.request(`/devices/${f.id}/events`, "POST", sig, { "x-api-key": f.key });
  expect(postedSig.status).toBe(200);
  expect(observed.map(([dev, ev]) => [dev, ev.type, ev.sequence])).toEqual([
    [f.id, "notifications.posted", 1],
    [f.id, "signals.status", 2],
  ]);

  // GET /devices/{id}/events?type=... filters exact type and rejects invalid type / non-decimal after with 400.
  const filtered: any = await (await f.request(`/devices/${f.id}/events?after=0&type=signals.status`)).json();
  expect(filtered.data.map((e: DeviceEvent) => e.sequence)).toEqual([2]);
  for (const qs of [
    "?type=", "?type=signals.*",
    "?after=", "?after=%20", "?after=1e2", "?after=0x10", "?after=+1", "?after=1.0", "?after=-1", "?after=abc",
  ]) {
    expect((await f.request(`/devices/${f.id}/events${qs}`)).status).toBe(400);
  }

  // Disabled device cannot POST events (403).
  await f.devices.update(f.id, { enabled: false });
  expect((await f.request(`/devices/${f.id}/events`, "POST", { ...sig, id: crypto.randomUUID() }, { "x-api-key": f.key })).status).toBe(403);
});

test("Node host enforces exact 131072 / 131073 byte result limits over HTTP and WebSocket and caps oversized WS frames", async () => {
  // Use default nodeListener body limit (MAX_REQUEST_BODY_BYTES) and omit ws maxPayload on server
  // to verify both exact result boundaries and nodeUpgrade's own MAX_WS_PAYLOAD_BYTES guard.
  const f = await setup({ maxBodyBytes: undefined, wsMaxPayload: 1024 * 1024 });
  await f.gateway.control.grant(f.id, ["notifications", "signals"]);

  const exactBody = (commandId: string, targetBytes: number) => {
    const base = { commandId, status: "succeeded", result: { d: "" } };
    const pad = targetBytes - Buffer.byteLength(JSON.stringify(base), "utf8");
    return { ...base, result: { d: "x".repeat(pad) } };
  };

  // HTTP: exact 131072 bytes accepted, 131073 bytes rejected with 400.
  const cmdHttpOk = await f.gateway.control.submit(f.id, { type: "notifications.list", params: {}, idempotencyKey: "node-http-ok" });
  const okBody = exactBody(cmdHttpOk.id, 131_072);
  expect(Buffer.byteLength(JSON.stringify(okBody), "utf8")).toBe(131_072);
  expect((await f.request(`/devices/${f.id}/results`, "POST", okBody, { "x-api-key": f.key })).status).toBe(200);

  const cmdHttpOver = await f.gateway.control.submit(f.id, { type: "notifications.list", params: {}, idempotencyKey: "node-http-over" });
  const overBody = exactBody(cmdHttpOver.id, 131_073);
  expect(Buffer.byteLength(JSON.stringify(overBody), "utf8")).toBe(131_073);
  expect((await f.request(`/devices/${f.id}/results`, "POST", overBody, { "x-api-key": f.key })).status).toBe(400);

  // WebSocket: exact 131072-byte result accepted & acked; 131073-byte result closes with 1008.
  const cmdWsOk = await f.gateway.control.submit(f.id, { type: "signals.call_log", params: {}, idempotencyKey: "node-ws-ok" });
  const peer = socket(`${f.base}/devices/${f.id}/socket`, { "x-api-key": f.key });
  await peer.opened;
  peer.ws.send(JSON.stringify({ kind: "hello", capabilities: ["notifications", "signals"], health: {} }));
  expect((await peer.next()).kind).toBe("ready");
  expect((await peer.next()).kind).toBe("command");
  expect((await peer.next()).kind).toBe("command");

  const wsOk = exactBody(cmdWsOk.id, 131_072);
  peer.ws.send(JSON.stringify({ kind: "result", ...wsOk }));
  expect(await peer.next()).toEqual({ kind: "result.ack", commandId: cmdWsOk.id });
  expect((await f.gateway.control.command(f.id, cmdWsOk.id)).status).toBe("succeeded");

  peer.ws.send(JSON.stringify({ kind: "result", ...exactBody(cmdHttpOver.id, 131_073) }));
  expect(await peer.closed).toBe(1008);

  // Oversized WS frame (> MAX_WS_PAYLOAD_BYTES) is closed with 1009 before UTF-8 decoding / JSON.parse.
  const peer2 = socket(`${f.base}/devices/${f.id}/socket`, { "x-api-key": f.key });
  await peer2.opened;
  peer2.ws.send(JSON.stringify({ kind: "hello", capabilities: ["signals"], health: {} }));
  expect((await peer2.next()).kind).toBe("ready");
  peer2.ws.send("x".repeat(MAX_WS_PAYLOAD_BYTES + 1));
  expect(await peer2.closed).toBe(1009);
});
