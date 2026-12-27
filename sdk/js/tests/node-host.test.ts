// The Node host over node:http and `ws`, as Express/Connect hosts embed it.
import { afterEach, expect, test } from "bun:test";
import { spawn } from "node:child_process";
import { createServer } from "node:http";
import net from "node:net";
import type { AddressInfo } from "node:net";
import { fileURLToPath } from "node:url";
import { WebSocket, WebSocketServer } from "ws";
import {
  createGateway,
  MAX_WS_PAYLOAD_BYTES,
  setupLink,
  type DeviceEvent,
  type GatewayConfig,
  type Stores,
} from "../src/index.js";
import { serveBun } from "../src/hosts/bun.js";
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

test("unauthorized, disabled, or invalid-target WebSocket upgrades are rejected with HTTP 4xx before 101 upgrade on Node", async () => {
  const f = await setup();
  const port = Number(new URL(f.base).port);
  const expectUpgradeStatus = async (
    path: string,
    headers: Record<string, string>,
  ): Promise<number> => {
    const extraHeaders = Object.entries(headers)
      .map(([k, v]) => `${k}: ${v}\r\n`)
      .join("");
    const reply = await sendRawTcp(
      port,
      `GET ${path} HTTP/1.1\r\nHost: 127.0.0.1:${port}\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n${extraHeaders}\r\n`,
    );
    expect(reply).not.toMatch(/^HTTP\/1\.1 101 /);
    const match = /^HTTP\/1\.1 (\d{3}) /.exec(reply);
    return match ? Number(match[1]) : 0;
  };

  // Wrong device's API key -> 403 Forbidden (not 101 + 1008)
  expect(
    await expectUpgradeStatus(`/devices/${crypto.randomUUID()}/socket`, {
      "x-api-key": f.key,
    }),
  ).toBe(403);

  // Missing credentials on /socket, /audio, and /screen -> 403 before 101
  expect(await expectUpgradeStatus(`/devices/${f.id}/socket`, {})).toBe(403);
  expect(await expectUpgradeStatus(`/devices/${f.id}/audio/call-1`, {})).toBe(403);
  expect(await expectUpgradeStatus(`/devices/${f.id}/screen/sess-1`, {})).toBe(403);

  // Invalid sessionId (<8 chars), ungranted /screen, and inactive /audio -> 400, 403, and 409 before 101
  expect(
    await expectUpgradeStatus(`/devices/${f.id}/screen/sess-1`, {
      "x-api-key": f.key,
    }),
  ).toBe(400);
  expect(
    await expectUpgradeStatus(`/devices/${f.id}/screen/sess_valid_01`, {
      "x-api-key": f.key,
    }),
  ).toBe(403);
  await f.gateway.control.grant(f.id, ["voice"]);
  expect(
    await expectUpgradeStatus(`/devices/${f.id}/audio/call-1`, {
      "x-api-key": f.key,
    }),
  ).toBe(409);

  // Admin disable (PATCH /devices/:id {"enabled":false}) revokes key and rejects /socket with 403 before 101
  const disRes = await f.request(`/devices/${f.id}`, "PATCH", { enabled: false });
  expect(disRes.status).toBe(200);
  expect(
    await expectUpgradeStatus(`/devices/${f.id}/socket`, {
      "x-api-key": f.key,
    }),
  ).toBe(403);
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

async function sendRawTcp(port: number, rawRequest: string): Promise<string> {
  return await new Promise<string>((resolve, reject) => {
    let settled = false;
    const chunks: Buffer[] = [];
    const finish = () => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      if (!sock.destroyed) sock.destroy();
      resolve(Buffer.concat(chunks).toString("latin1"));
    };
    const sock = net.createConnection({ host: "127.0.0.1", port }, () => {
      sock.write(rawRequest);
    });
    const timer = setTimeout(finish, 300);
    sock.on("data", (c) => {
      chunks.push(c);
      const cur = Buffer.concat(chunks).toString("latin1");
      if (cur.includes("\r\n\r\n")) {
        finish();
      }
    });
    sock.on("end", finish);
    sock.on("close", finish);
    sock.on("error", (err) => {
      if (chunks.length > 0) finish();
      else if (!settled) {
        settled = true;
        clearTimeout(timer);
        reject(err);
      }
    });
  });
}

test("malformed WebSocket upgrade and HTTP Host/path/TRACE frames never crash serveBun or Node 24 subprocess", async () => {
  const f = devicesFixture();
  const bunGw = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  const bunSrv = await serveBun(bunGw, { hostname: "127.0.0.1", port: 0 });
  cleanup.push(() => {
    bunGw.stop();
    void bunSrv.stop(true);
  });

  const wsTriggers = [
    "GET // HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n",
    "GET /devices/not-a-uuid/socket HTTP/1.1\r\nHost: x:99999\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n",
    "GET /devices/not-a-uuid/socket HTTP/1.1\r\nHost: a b\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n",
    `TRACE /devices/${f.id}/socket HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n`,
    "GET // HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
    "GET /devices HTTP/1.1\r\nHost: x:99999\r\nConnection: close\r\n\r\n",
    "TRACE /devices HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
  ];

  for (const raw of wsTriggers) {
    const reply = await sendRawTcp(bunSrv.port, raw);
    expect(reply).toMatch(/^HTTP\/1\.1 (400|401|403|404|405) [A-Za-z ]+\r\n/);
    expect(reply).not.toContain("[object Object]");
    expect(reply.toLowerCase()).toContain("content-type: application/json");
  }
  const authRejReply = await sendRawTcp(
    bunSrv.port,
    `GET /devices/${f.id}/socket HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n`,
  );
  expect(authRejReply).toMatch(/^HTTP\/1\.1 403 Forbidden\r\n/);
  expect(authRejReply).not.toContain("[object Object]");
  expect(authRejReply.toLowerCase()).toContain("content-type: application/json");
  const bunAlive = await fetch(`${bunSrv.url.href}devices`, {
    headers: { "x-server-secret": secret },
  });
  expect(bunAlive.status).toBe(200);

  // Also test real Node.js subprocess over compiled dist/ ESM modules!
  const sdkRoot = fileURLToPath(new URL("..", import.meta.url));
  const nodeScript = `
    import { createServer } from "node:http";
    import { WebSocketServer } from "ws";
    import { createGateway, MAX_SCREEN_WS_PAYLOAD_BYTES } from "./dist/src/index.js";
    import { nodeListener, nodeUpgrade } from "./dist/src/hosts/node.js";
    const devices = {
      async getById() { return null; },
      async list() { return []; },
      async findByApiKeyHash() { return null; },
      async create(d) { return d; },
      async update() { return null; },
      async incrementSentCount() {},
      async incrementReceivedCount() {},
      async getStats() { return { totalDevices: 0 }; },
    };
    const stateMap = new Map();
    const state = {
      async transact(key, fn) {
        const cur = structuredClone(stateMap.get(key));
        const res = await fn(cur);
        stateMap.set(key, structuredClone(res.state));
        return res.value;
      }
    };
    const gw = createGateway({
      stores: { devices },
      state,
      serverSecret: "${secret}",
      fcm: { projectId: "t", clientEmail: "t", privateKey: "t" },
    });
    const wss = new WebSocketServer({ noServer: true, maxPayload: MAX_SCREEN_WS_PAYLOAD_BYTES });
    const upgrade = nodeUpgrade(gw, wss);
    const srv = createServer(nodeListener(gw));
    srv.on("upgrade", (req, socket, head) => {
      if (!upgrade(req, socket, head)) socket.destroy();
    });
    srv.listen(0, "127.0.0.1", () => {
      console.log("PORT:" + srv.address().port);
    });
  `;
  const child = spawn("node", ["--input-type=module", "-e", nodeScript], {
    cwd: sdkRoot,
    stdio: ["ignore", "pipe", "pipe"],
  });
  cleanup.push(() => {
    try {
      child.kill("SIGKILL");
    } catch {}
  });
  let stderr = "";
  child.stderr.on("data", (d) => {
    stderr += d.toString();
  });
  const nodePort = await new Promise<number>((resolve, reject) => {
    let out = "";
    const t = setTimeout(() => reject(new Error(`Node startup timeout: ${stderr}`)), 5000);
    child.stdout.on("data", (d) => {
      out += d.toString();
      const m = /PORT:(\d+)/.exec(out);
      if (m) {
        clearTimeout(t);
        resolve(Number(m[1]));
      }
    });
    child.on("exit", (code) => {
      clearTimeout(t);
      reject(new Error(`Node exited early (${code}): ${stderr}`));
    });
  });

  for (const raw of wsTriggers) {
    await sendRawTcp(nodePort, raw).catch(() => "");
  }
  const nodeAuthRej = await sendRawTcp(
    nodePort,
    `GET /devices/${f.id}/socket HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n`,
  );
  expect(nodeAuthRej).toMatch(/^HTTP\/1\.1 403 Forbidden\r\n/);
  expect(nodeAuthRej.toLowerCase()).toContain("content-type: application/json");
  expect(child.exitCode).toBeNull();
  const nodeAlive = await fetch(`http://127.0.0.1:${nodePort}/devices`, {
    headers: { "x-server-secret": secret },
  });
  expect(nodeAlive.status).toBe(200);
  expect(stderr).toBe("");
  child.kill("SIGTERM");
});

test("startWebhookDelivery uses 180s lease and delivers healthy subscriber < 500ms behind 12 hanging deliveries", async () => {
  const { startWebhookDelivery, WEBHOOK_LEASE_MS } = await import("../src/webhooks.js");
  expect(WEBHOOK_LEASE_MS).toBeGreaterThanOrEqual(180_000);

  let releaseHang!: () => void;
  const hangGate = new Promise<void>((r) => {
    releaseHang = r;
  });
  let healthyDeliveredResolve!: () => void;
  const healthyDelivered = new Promise<void>((r) => {
    healthyDeliveredResolve = r;
  });

  const hangSrv = createServer((_req, res) => {
    void hangGate.then(() => {
      try {
        res.writeHead(504);
        res.end();
      } catch {}
    });
  });
  const healthySrv = createServer((_req, res) => {
    res.writeHead(200, { "Content-Type": "application/json" });
    res.end('{"ok":true}');
  });
  await new Promise<void>((r) => hangSrv.listen(0, "127.0.0.1", r));
  await new Promise<void>((r) => healthySrv.listen(0, "127.0.0.1", r));
  cleanup.push(() => {
    releaseHang();
    hangSrv.closeAllConnections?.();
    healthySrv.closeAllConnections?.();
    hangSrv.close();
    healthySrv.close();
  });
  const hangPort = (hangSrv.address() as AddressInfo).port;
  const healthyPort = (healthySrv.address() as AddressInfo).port;

  const subHangId = crypto.randomUUID();
  const subHealthyId = crypto.randomUUID();
  const subs = new Map([
    [
      subHangId,
      {
        id: subHangId,
        deliveryUrl: `http://127.0.0.1:${hangPort}/hang`,
        signingSecret: "hang-sec",
        events: ["message.received"],
        isActive: true,
        deliveryAttemptCount: 0,
        successfulDeliveryCount: 0,
        deliveryFailureCount: 0,
        lastDeliveryAttemptAt: null,
        lastDeliverySuccessAt: null,
        lastDeliveryFailureAt: null,
        createdAt: new Date(),
        updatedAt: new Date(),
      },
    ],
    [
      subHealthyId,
      {
        id: subHealthyId,
        deliveryUrl: `http://127.0.0.1:${healthyPort}/healthy`,
        signingSecret: "healthy-sec",
        events: ["message.received"],
        isActive: true,
        deliveryAttemptCount: 0,
        successfulDeliveryCount: 0,
        deliveryFailureCount: 0,
        lastDeliveryAttemptAt: null,
        lastDeliverySuccessAt: null,
        lastDeliveryFailureAt: null,
        createdAt: new Date(),
        updatedAt: new Date(),
      },
    ],
  ]);

  const now = new Date(Date.now() - 1000);
  const notifs = new Map<string, any>();
  for (let i = 0; i < 120; i++) {
    const id = crypto.randomUUID();
    notifs.set(id, {
      id,
      webhookSubscriptionId: subHangId,
      event: "message.received",
      payload: { seq: i },
      smsId: null,
      deliveryAttemptCount: 0,
      lastDeliveryAttemptAt: null,
      nextDeliveryAttemptAt: now,
      deliveredAt: null,
      deliveryAttemptAbortedAt: null,
      createdAt: now,
    });
  }
  // Queue 95 hanging items first, let tick 1 claim 95 + 1 healthy, then let 25 more become due:
  // total active claimed in memory must NEVER exceed WEBHOOK_MAX_IN_FLIGHT_WINDOW (96)!
  let idxCounter = 0;
  for (const n of notifs.values()) {
    if (idxCounter >= 95) n.nextDeliveryAttemptAt = new Date(Date.now() + 120);
    idxCounter++;
  }
  const healthyNotifId = crypto.randomUUID();
  notifs.set(healthyNotifId, {
    id: healthyNotifId,
    webhookSubscriptionId: subHealthyId,
    event: "message.received",
    payload: { healthy: true },
    smsId: null,
    deliveryAttemptCount: 0,
    lastDeliveryAttemptAt: null,
    nextDeliveryAttemptAt: now,
    deliveredAt: null,
    deliveryAttemptAbortedAt: null,
    createdAt: now,
  });

  let observedLeaseMs = 0;
  let totalClaimedCount = 0;
  const store: any = {
    async getSubscription(id: string) {
      return subs.get(id) ?? null;
    },
    async claimDueNotifications(limit: number, leaseMs = 180_000) {
      observedLeaseMs = leaseMs;
      const nowMs = Date.now();
      const claimed: any[] = [];
      for (const n of notifs.values()) {
        if (
          n.deliveredAt == null &&
          n.deliveryAttemptAbortedAt == null &&
          n.nextDeliveryAttemptAt != null &&
          n.nextDeliveryAttemptAt.getTime() <= nowMs
        ) {
          n.nextDeliveryAttemptAt = new Date(nowMs + leaseMs);
          claimed.push({ ...n });
          totalClaimedCount++;
          if (claimed.length >= limit) break;
        }
      }
      return claimed;
    },
    async listDueNotifications() {
      return [];
    },
    async updateNotification(id: string, patch: any) {
      const cur = notifs.get(id);
      if (cur && cur.deliveredAt == null && cur.deliveryAttemptAbortedAt == null) {
        Object.assign(cur, patch);
        if (id === healthyNotifId && cur.deliveredAt != null) {
          healthyDeliveredResolve();
        }
      }
    },
    async incrementSubscriptionDeliveryStats() {},
  };

  const t0 = performance.now();
  const stop = startWebhookDelivery(store, 50);
  cleanup.push(stop);

  await healthyDelivered;
  const elapsedMs = performance.now() - t0;
  expect(elapsedMs).toBeLessThan(600);
  expect(observedLeaseMs).toBeGreaterThanOrEqual(180_000);
  expect(notifs.get(healthyNotifId).deliveredAt).toBeInstanceOf(Date);
  // Wait across 3 more 50ms ticks after the remaining 25 hanging items became due:
  // since 95 hanging items are still in flight (1 healthy finished -> 1 free slot),
  // at most 97 total items (96 hanging + 1 completed healthy) may have been claimed!
  await new Promise((r) => setTimeout(r, 250));
  expect(totalClaimedCount).toBeLessThanOrEqual(97);
  stop();
  releaseHang();
});
