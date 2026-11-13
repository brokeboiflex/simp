// The Node host over node:http and `ws`, as Express/Connect hosts embed it.
import { afterEach, expect, test } from "bun:test";
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import { WebSocket, WebSocketServer } from "ws";
import { createGateway, setupLink, type Stores } from "../src/index.js";
import { nodeListener, nodeUpgrade } from "../src/hosts/node.js";
import { devicesFixture, memoryState } from "./fixtures.js";

const secret = "node-host-secret";
const cleanup: Array<() => void> = [];
afterEach(() => {
  cleanup.splice(0).forEach((fn) => fn());
});

async function setup() {
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  const wss = new WebSocketServer({ noServer: true });
  const upgrade = nodeUpgrade(gateway, wss);
  const server = createServer(nodeListener(gateway, { maxBodyBytes: 1024 }));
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
