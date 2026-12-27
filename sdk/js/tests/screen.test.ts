import { afterEach, describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import { resolve } from "node:path";
import { WebSocketServer } from "ws";
import {
  AndroidKeyCode,
  AndroidKeyEventAction,
  AndroidMotionEventAction,
  AndroidScreenPowerMode,
  attachScreenTransport,
  createScreenClient,
  encodeScreenControlFrame,
  encodeScreenVideoFrame,
  SCREEN_FRAME_TAG_CONTROL,
  SCREEN_FRAME_TAG_VIDEO,
  type ScreenDeviceMessage,
  type ScrcpyMediaStreamPacket,
} from "../screen/index.js";
import { serveBun } from "../src/hosts/bun.js";
import { nodeListener, nodeUpgrade } from "../src/hosts/node.js";
import {
  createGateway,
  MAX_SCREEN_BUFFERED_BYTES,
  MAX_SCREEN_WS_PAYLOAD_BYTES,
  MAX_WS_PAYLOAD_BYTES,
  type GatewayConfig,
  type SocketPeer,
  type Stores,
} from "../src/index.js";
import { devicesFixture, memoryState } from "./fixtures.js";

const SAMPLE_SCRCPY_STREAM = new Uint8Array(
  readFileSync(resolve(import.meta.dir, "./fixtures/scrcpy-v3.3.3-sample.bin")),
);

const SECRET = "screen-test-secret";
const cleanup: Array<() => Promise<void> | void> = [];
afterEach(async () => {
  for (const fn of cleanup.splice(0)) await fn();
});

async function setupBunGateway(extra: Partial<GatewayConfig> = {}) {
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: SECRET,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    ...extra,
  });
  const server = await serveBun(gateway, {
    hostname: "127.0.0.1",
    port: 0,
  });
  cleanup.push(async () => {
    gateway.stop();
    await server.stop(true);
  });
  const request = (
    path: string,
    method = "GET",
    body?: unknown,
    headers: Record<string, string> = { "x-server-secret": SECRET },
  ) =>
    fetch(new URL(path, server.url), {
      method,
      headers: {
        ...headers,
        ...(body === undefined ? {} : { "Content-Type": "application/json" }),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  const upgradeAttempt = async (
    path: string,
    headers: Record<string, string>,
  ) => {
    const req = new Request(new URL(path, server.url).href, {
      method: "GET",
      headers: {
        ...headers,
        upgrade: "websocket",
      },
    });
    const sock = gateway.accept(req);
    if (!sock) return new Response("Not a socket route", { status: 404 });
    return (await sock.authorize()) ?? new Response(null, { status: 101 });
  };
  return {
    ...f,
    gateway,
    server,
    base: server.url.href.replace(/\/$/, ""),
    request,
    upgradeAttempt,
  };
}

async function setupNodeGateway(extra: Partial<GatewayConfig> = {}) {
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: SECRET,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    ...extra,
  });
  const wss = new WebSocketServer({
    noServer: true,
    maxPayload: MAX_SCREEN_WS_PAYLOAD_BYTES,
  });
  const upgrade = nodeUpgrade(gateway, wss);
  const server = createServer(nodeListener(gateway));
  server.on("upgrade", (req, socket, head) => {
    if (!upgrade(req, socket, head)) socket.destroy();
  });
  await new Promise<void>((done) => server.listen(0, "127.0.0.1", done));
  cleanup.push(() => {
    gateway.stop();
    wss.close();
    server.close();
  });
  const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  return { ...f, gateway, base };
}

function openRawSocket(url: string, headers: Record<string, string>) {
  const frames: Array<Uint8Array | string> = [];
  const waiters: Array<(v: Uint8Array | string) => void> = [];
  const ws = new WebSocket(url.replace(/^http/, "ws"), {
    headers,
  } as any);
  ws.binaryType = "arraybuffer";
  ws.addEventListener("message", (event) => {
    const val =
      typeof event.data === "string"
        ? event.data
        : new Uint8Array(event.data as ArrayBuffer);
    const waiter = waiters.shift();
    if (waiter) waiter(val);
    else frames.push(val);
  });
  cleanup.push(() => {
    try {
      ws.close();
    } catch {}
  });
  const opened = new Promise<void>((resolveOpen, rejectOpen) => {
    ws.addEventListener("open", () => resolveOpen(), { once: true });
    ws.addEventListener(
      "error",
      () => rejectOpen(new Error("WebSocket upgrade failed")),
      { once: true },
    );
  });
  const closed = new Promise<{ code: number; reason: string }>((resolveClose) => {
    ws.addEventListener(
      "close",
      (ev) => resolveClose({ code: ev.code, reason: ev.reason }),
      { once: true },
    );
  });
  return {
    ws,
    opened,
    closed,
    next: () =>
      frames.length
        ? Promise.resolve(frames.shift()!)
        : new Promise<Uint8Array | string>((resolveNext) =>
            waiters.push(resolveNext),
          ),
  };
}

describe("Phase 4 screen binary WebSocket relay and @brokeboiflex/simp/screen", () => {
  test("enforces auth, grants, device enablement, sessionId regex, single-consumer limit, and per-device session cap", async () => {
    const f = await setupBunGateway({ maxScreenSessionsPerDevice: 2 });
    const sessionId = "Session_MixCase_01";
    const path = `/devices/${f.id}/screen/${sessionId}`;

    // Non-upgrade GET returns 400.
    expect((await f.request(path)).status).toBe(400);

    // Without screen grant -> 403 for both device and consumer (and real WS upgrade fails).
    expect((await f.upgradeAttempt(path, { "x-api-key": f.key })).status).toBe(403);
    expect((await f.upgradeAttempt(path, { "x-server-secret": SECRET })).status).toBe(403);
    await expect(
      openRawSocket(`${f.base}${path}`, { "x-api-key": f.key }).opened,
    ).rejects.toThrow("WebSocket upgrade failed");
    await expect(
      openRawSocket(`${f.base}${path}`, { "x-server-secret": SECRET }).opened,
    ).rejects.toThrow("WebSocket upgrade failed");

    await f.gateway.control.grant(f.id, ["sms", "screen"]);

    // Invalid sessionId -> 400.
    for (const badId of ["short7", "a".repeat(65), "bad.dot.id"]) {
      expect(
        (
          await f.upgradeAttempt(`/devices/${f.id}/screen/${badId}`, {
            "x-server-secret": SECRET,
          })
        ).status,
      ).toBe(400);
    }

    // Wrong credentials -> 403.
    expect((await f.upgradeAttempt(path, { "x-api-key": "sk_wrong" })).status).toBe(403);
    expect((await f.upgradeAttempt(path, { "x-server-secret": "wrong" })).status).toBe(403);
    expect((await f.upgradeAttempt(path, {})).status).toBe(403);

    // Consumer with Bearer token + Device with uppercase deviceId in URL pair cleanly.
    const consumer1 = openRawSocket(`${f.base}${path}`, {
      Authorization: `Bearer ${SECRET}`,
    });
    await consumer1.opened;
    const device1 = openRawSocket(
      `${f.base}/devices/${f.id.toUpperCase()}/screen/${sessionId}`,
      { "x-api-key": f.key },
    );
    await device1.opened;

    // Duplicate consumer or duplicate device on same sessionId -> 409 without disturbing live session.
    expect((await f.upgradeAttempt(path, { "x-server-secret": SECRET })).status).toBe(409);
    expect((await f.upgradeAttempt(path, { "x-api-key": f.key })).status).toBe(409);
    await expect(
      openRawSocket(`${f.base}${path}`, { "x-server-secret": SECRET }).opened,
    ).rejects.toThrow("WebSocket upgrade failed");

    // Case-preserved sessionId: lowercase variant is a distinct second session (reaches cap of 2).
    const consumer2 = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${sessionId.toLowerCase()}`,
      { "x-server-secret": SECRET },
    );
    await consumer2.opened;

    // Third concurrent session exceeds cap of 2 -> 409.
    expect(
      (
        await f.upgradeAttempt(`/devices/${f.id}/screen/third_session_03`, {
          "x-server-secret": SECRET,
        })
      ).status,
    ).toBe(409);
    await expect(
      openRawSocket(`${f.base}/devices/${f.id}/screen/third_session_03`, {
        "x-server-secret": SECRET,
      }).opened,
    ).rejects.toThrow("WebSocket upgrade failed");

    // Closing second session frees slot for a new session immediately.
    consumer2.ws.close();
    await consumer2.closed;
    await new Promise((r) => setTimeout(r, 20));
    const consumer3 = openRawSocket(
      `${f.base}/devices/${f.id}/screen/third_session_03`,
      { "x-server-secret": SECRET },
    );
    await consumer3.opened;
    consumer3.ws.close();

    // First session still relays frames intact.
    device1.ws.send(encodeScreenVideoFrame(new Uint8Array([0xaa, 0xbb])));
    expect(await consumer1.next()).toEqual(
      new Uint8Array([SCREEN_FRAME_TAG_VIDEO, 0xaa, 0xbb]),
    );
  });

  test("rejects consumer sending 0x01, unknown tags, empty payloads, and text frames with 1008", async () => {
    const f = await setupBunGateway();
    await f.gateway.control.grant(f.id, ["screen"]);

    // 1. Consumer sending 0x01 video tag is rejected with 1008 and tears down device peer.
    const s1 = "sess_bad_dir_01";
    const dev1 = openRawSocket(`${f.base}/devices/${f.id}/screen/${s1}`, {
      "x-api-key": f.key,
    });
    const con1 = openRawSocket(`${f.base}/devices/${f.id}/screen/${s1}`, {
      "x-server-secret": SECRET,
    });
    await Promise.all([dev1.opened, con1.opened]);
    con1.ws.send(new Uint8Array([0x01, 0x99]));
    expect((await con1.closed).code).toBe(1008);
    expect((await dev1.closed).code).toBe(1000);

    // 2. Unknown tag 0x03 from device is rejected with 1008.
    const s2 = "sess_bad_tag_02";
    const dev2 = openRawSocket(`${f.base}/devices/${f.id}/screen/${s2}`, {
      "x-api-key": f.key,
    });
    const con2 = openRawSocket(`${f.base}/devices/${f.id}/screen/${s2}`, {
      "x-server-secret": SECRET,
    });
    await Promise.all([dev2.opened, con2.opened]);
    dev2.ws.send(new Uint8Array([0x03, 0x11]));
    expect((await dev2.closed).code).toBe(1008);
    expect((await con2.closed).code).toBe(1000);

    // 3. 1-byte tag-only frame (empty payload after tag) is rejected with 1008.
    const s3 = "sess_empty_pay_03";
    const dev3 = openRawSocket(`${f.base}/devices/${f.id}/screen/${s3}`, {
      "x-api-key": f.key,
    });
    await dev3.opened;
    dev3.ws.send(new Uint8Array([0x02]));
    expect((await dev3.closed).code).toBe(1008);

    // 4. Text frame on /screen/ is rejected with 1008.
    const s4 = "sess_text_frame_04";
    const con4 = openRawSocket(`${f.base}/devices/${f.id}/screen/${s4}`, {
      "x-server-secret": SECRET,
    });
    await con4.opened;
    con4.ws.send("{\"not\":\"binary\"}");
    expect((await con4.closed).code).toBe(1008);
  });

  test("permits 2 MiB frames on /screen/ while keeping 256 KiB limit on /socket across Bun and Node hosts", async () => {
    // Bun host
    const bunEnv = await setupBunGateway();
    await bunEnv.gateway.control.grant(bunEnv.id, ["screen"]);
    const sBun = "sess_2mib_bun_01";
    const bunDev = openRawSocket(`${bunEnv.base}/devices/${bunEnv.id}/screen/${sBun}`, {
      "x-api-key": bunEnv.key,
    });
    const bunCon = openRawSocket(`${bunEnv.base}/devices/${bunEnv.id}/screen/${sBun}`, {
      "x-server-secret": SECRET,
    });
    await Promise.all([bunDev.opened, bunCon.opened]);

    const exact2MiB = new Uint8Array(MAX_SCREEN_WS_PAYLOAD_BYTES);
    exact2MiB[0] = SCREEN_FRAME_TAG_VIDEO;
    exact2MiB[1] = 0x42;
    exact2MiB[exact2MiB.byteLength - 1] = 0x7e;
    bunDev.ws.send(exact2MiB);
    const gotBun = (await bunCon.next()) as Uint8Array;
    expect(gotBun.byteLength).toBe(MAX_SCREEN_WS_PAYLOAD_BYTES);
    expect([gotBun[0], gotBun[1], gotBun[gotBun.byteLength - 1]]).toEqual([
      0x01, 0x42, 0x7e,
    ]);

    // Control socket on Bun still rejects > 256 KiB with 1009.
    const bunCtrl = openRawSocket(`${bunEnv.base}/devices/${bunEnv.id}/socket`, {
      "x-api-key": bunEnv.key,
    });
    await bunCtrl.opened;
    bunCtrl.ws.send("x".repeat(MAX_WS_PAYLOAD_BYTES + 1));
    expect((await bunCtrl.closed).code).toBe(1009);

    // Node host
    const nodeEnv = await setupNodeGateway();
    await nodeEnv.gateway.control.grant(nodeEnv.id, ["screen"]);
    const sNode = "sess_2mib_node_01";
    const nodeDev = openRawSocket(`${nodeEnv.base}/devices/${nodeEnv.id}/screen/${sNode}`, {
      "x-api-key": nodeEnv.key,
    });
    const nodeCon = openRawSocket(`${nodeEnv.base}/devices/${nodeEnv.id}/screen/${sNode}`, {
      "x-server-secret": SECRET,
    });
    await Promise.all([nodeDev.opened, nodeCon.opened]);

    nodeDev.ws.send(exact2MiB);
    const gotNode = (await nodeCon.next()) as Uint8Array;
    expect(gotNode.byteLength).toBe(MAX_SCREEN_WS_PAYLOAD_BYTES);

    // Frame > 2 MiB on Node closes with 1009.
    nodeDev.ws.send(new Uint8Array(MAX_SCREEN_WS_PAYLOAD_BYTES + 1).fill(0x01));
    expect((await nodeDev.closed).code).toBe(1009);

    // Control socket on Node still rejects > 256 KiB with 1009 even when WSS maxPayload is 2 MiB.
    const nodeCtrl = openRawSocket(`${nodeEnv.base}/devices/${nodeEnv.id}/socket`, {
      "x-api-key": nodeEnv.key,
    });
    await nodeCtrl.opened;
    nodeCtrl.ws.send("x".repeat(MAX_WS_PAYLOAD_BYTES + 1));
    expect((await nodeCtrl.closed).code).toBe(1009);
  });

  test("enforces 4 MiB backpressure bound, orphan rendezvous timeout, and immediate teardown on disconnect, disable, scope revocation, or screen.session end", async () => {
    // 1. Orphan rendezvous timeout closes lone peer and frees slot.
    const f = await setupBunGateway({
      screenRendezvousTimeoutMs: 75,
      maxScreenSessionsPerDevice: 1,
    });
    await f.gateway.control.grant(f.id, ["sms", "screen"]);

    const orphan = openRawSocket(
      `${f.base}/devices/${f.id}/screen/sess_orphan_01`,
      { "x-server-secret": SECRET },
    );
    await orphan.opened;
    expect((await orphan.closed).code).toBe(1008);

    // Slot is freed after orphan timeout: a paired session now succeeds and does NOT time out.
    const devA = openRawSocket(`${f.base}/devices/${f.id}/screen/sess_paired_02`, {
      "x-api-key": f.key,
    });
    const conA = openRawSocket(`${f.base}/devices/${f.id}/screen/sess_paired_02`, {
      "x-server-secret": SECRET,
    });
    await Promise.all([devA.opened, conA.opened]);
    await new Promise((r) => setTimeout(r, 110));
    devA.ws.send(new Uint8Array([0x01, 0x55]));
    expect(await conA.next()).toEqual(new Uint8Array([0x01, 0x55]));

    // Revoking "screen" scope mid-stream immediately closes BOTH peers with 1008.
    await f.gateway.control.grant(f.id, ["sms"]);
    expect((await devA.closed).code).toBe(1008);
    expect((await conA.closed).code).toBe(1008);

    // 2. Disabling device mid-stream closes both peers immediately.
    await f.gateway.control.grant(f.id, ["sms", "screen"]);
    const devB = openRawSocket(`${f.base}/devices/${f.id}/screen/sess_disable_03`, {
      "x-api-key": f.key,
    });
    const conB = openRawSocket(`${f.base}/devices/${f.id}/screen/sess_disable_03`, {
      "x-server-secret": SECRET,
    });
    await Promise.all([devB.opened, conB.opened]);
    await f.request(`/devices/${f.id}`, "PATCH", { enabled: false }, { "x-api-key": f.key });
    await Promise.all([devB.closed, conB.closed]);
    await f.request(`/devices/${f.id}`, "PATCH", { enabled: true }, { "x-api-key": f.key });
    await f.gateway.control.grant(f.id, ["sms", "screen"]);

    // 3. Reporting screen.session state="ended" over HTTP POST /events closes live sockets.
    const devC = openRawSocket(`${f.base}/devices/${f.id}/screen/sess_event_end`, {
      "x-api-key": f.key,
    });
    const conC = openRawSocket(`${f.base}/devices/${f.id}/screen/sess_event_end`, {
      "x-server-secret": SECRET,
    });
    await Promise.all([devC.opened, conC.opened]);
    const evRes = await f.request(
      `/devices/${f.id}/events`,
      "POST",
      {
        id: crypto.randomUUID(),
        type: "screen.session",
        data: { sessionId: "sess_event_end", state: "ended" },
      },
      { "x-api-key": f.key },
    );
    expect(evRes.status).toBe(200);
    expect((await devC.closed).code).toBe(1000);
    expect((await conC.closed).code).toBe(1000);

    // 4. Slow consumer exceeding 4 MiB bufferedAmount closes both peers cleanly via Gateway.accept().
    const devReq = new Request(`http://gw.local/devices/${f.id}/screen/sess_backpressure`, {
      headers: { upgrade: "websocket", "x-api-key": f.key },
    });
    const conReq = new Request(`http://gw.local/devices/${f.id}/screen/sess_backpressure`, {
      headers: { upgrade: "websocket", "x-server-secret": SECRET },
    });
    const devSock = f.gateway.accept(devReq)!;
    const conSock = f.gateway.accept(conReq)!;
    let devCloseCode: number | undefined;
    let conCloseCode: number | undefined;
    let simulatedBuffered = MAX_SCREEN_BUFFERED_BYTES - 16;
    const devPeer: SocketPeer = {
      send() {},
      close(code) {
        devCloseCode = code;
      },
    };
    const conPeer: SocketPeer = {
      send() {},
      close(code) {
        conCloseCode = code;
      },
      bufferedAmount: () => simulatedBuffered,
    };
    devSock.open(devPeer);
    conSock.open(conPeer);
    await new Promise((r) => setTimeout(r, 15));

    // 16-byte frame fits exactly at 4 MiB boundary.
    devSock.message(new Uint8Array(16).fill(0x01));
    await new Promise((r) => setTimeout(r, 10));
    expect(conCloseCode).toBeUndefined();

    // 17-byte frame pushes bufferedAmount + frame past 4 MiB -> tears down both peers with 1008.
    devSock.message(new Uint8Array(17).fill(0x01));
    await new Promise((r) => setTimeout(r, 10));
    expect(conCloseCode).toBe(1008);
    expect(devCloseCode).toBe(1008);
  });

  test("end-to-end real captured scrcpy-server-v3.3.3 stream + bidirectional 0x02 touch/key/text/clipboard control over gateway into @brokeboiflex/simp/screen", async () => {
    const f = await setupBunGateway();
    await f.gateway.control.grant(f.id, ["screen"]);
    const sessionId = "sess_real_scrcpy_e2e";

    // Device connects FIRST and starts streaming initial metadata chunk before consumer even attaches,
    // verifying pre-attach rendezvous queue preserves byte-0 of the 76-byte scrcpy stream header!
    const deviceWs = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${sessionId}`,
      { "x-api-key": f.key },
    );
    await deviceWs.opened;

    // Split the real Xiaomi 23129RN51X scrcpy-server-v3.3.3 binary stream across unaligned chunk sizes
    // (including splitting the 76-byte header and 12-byte frame headers mid-field!).
    const splitSizes = [23, 53, 19, 401, 4096, 3333, 5278];
    deviceWs.ws.send(encodeScreenVideoFrame(SAMPLE_SCRCPY_STREAM.subarray(0, splitSizes[0]!)));

    // Now consumer attaches using `@brokeboiflex/simp/screen`.
    const consumerRawWs = new WebSocket(
      `${f.base.replace(/^http/, "ws")}/devices/${f.id}/screen/${sessionId}`,
      { headers: { "x-server-secret": SECRET } } as any,
    );
    cleanup.push(() => consumerRawWs.close());
    await new Promise<void>((resolveOpen, rejectOpen) => {
      consumerRawWs.onopen = () => resolveOpen();
      consumerRawWs.onerror = () => rejectOpen(new Error("consumer open failed"));
    });

    const rawDeviceMessages: Uint8Array[] = [];
    const clipboards: string[] = [];
    const client = attachScreenTransport(consumerRawWs, {
      onDeviceMessage: (payload) => rawDeviceMessages.push(payload.slice()),
      onClipboard: (text) => clipboards.push(text),
    });
    cleanup.push(() => client.close());

    // Stream remaining chunks of the real scrcpy-server-v3.3.3 fixture.
    let offset = splitSizes[0]!;
    for (let i = 1; i < splitSizes.length && offset < SAMPLE_SCRCPY_STREAM.byteLength; i++) {
      const end = Math.min(SAMPLE_SCRCPY_STREAM.byteLength, offset + splitSizes[i]!);
      deviceWs.ws.send(encodeScreenVideoFrame(SAMPLE_SCRCPY_STREAM.subarray(offset, end)));
      offset = end;
    }
    if (offset < SAMPLE_SCRCPY_STREAM.byteLength) {
      deviceWs.ws.send(encodeScreenVideoFrame(SAMPLE_SCRCPY_STREAM.subarray(offset)));
    }

    const video = await client.video;
    expect({
      deviceName: video.deviceName,
      codec: video.codec,
      width: video.width,
      height: video.height,
    }).toEqual({
      deviceName: "23129RN51X",
      codec: "h264",
      width: 312,
      height: 720,
    });

    const reader = video.packets.getReader();
    const receivedPackets: ScrcpyMediaStreamPacket[] = [];
    for (let i = 0; i < 3; i++) {
      const { done, value } = await reader.read();
      expect(done).toBe(false);
      receivedPackets.push(value!);
    }

    // Packet 0: H.264 configuration (SPS/PPS, 32 bytes, Annex-B start code 00 00 00 01 67).
    expect(receivedPackets[0]!.type).toBe("configuration");
    expect(receivedPackets[0]!.data.byteLength).toBe(32);
    expect([...receivedPackets[0]!.data.subarray(0, 5)]).toEqual([0, 0, 0, 1, 0x67]);

    // Packet 1: H.264 IDR keyframe (11823 bytes, Annex-B start code 00 00 00 01 65).
    expect(receivedPackets[1]!.type).toBe("data");
    if (receivedPackets[1]!.type === "data") {
      expect(receivedPackets[1]!.keyframe).toBe(true);
      expect(typeof receivedPackets[1]!.pts).toBe("bigint");
      expect(receivedPackets[1]!.data.byteLength).toBe(11823);
      expect([...receivedPackets[1]!.data.subarray(0, 5)]).toEqual([0, 0, 0, 1, 0x65]);
    }

    // Packet 2: H.264 delta P-frame (1236 bytes, Annex-B start code 00 00 00 01 41).
    expect(receivedPackets[2]!.type).toBe("data");
    if (receivedPackets[2]!.type === "data") {
      expect(receivedPackets[2]!.keyframe).toBe(false);
      expect(receivedPackets[2]!.data.byteLength).toBe(1236);
      expect([...receivedPackets[2]!.data.subarray(0, 5)]).toEqual([0, 0, 0, 1, 0x41]);
    }

    // Exercise Consumer -> Device 0x02 control messages and verify exact scrcpy v3.3.3 binary wire bytes.
    await client.tap(156, 600, video.width, video.height);
    const tapDown = (await deviceWs.next()) as Uint8Array;
    const tapUp = (await deviceWs.next()) as Uint8Array;
    // 0x02 SIMP control tag + 32-byte scrcpy InjectTouch (type=2, action=Down(0)/Up(1)).
    expect(tapDown.byteLength).toBe(33);
    expect([tapDown[0], tapDown[1], tapDown[2]]).toEqual([
      SCREEN_FRAME_TAG_CONTROL,
      2,
      AndroidMotionEventAction.Down,
    ]);
    expect(tapUp.byteLength).toBe(33);
    expect([tapUp[0], tapUp[1], tapUp[2]]).toEqual([
      SCREEN_FRAME_TAG_CONTROL,
      2,
      AndroidMotionEventAction.Up,
    ]);

    await client.swipe(156, 600, 156, 200, video.width, video.height, 3, 15);
    // 1 Down + 3 Move + 1 Up = 5 touch packets.
    const swipeActions: number[] = [];
    for (let i = 0; i < 5; i++) {
      const pkt = (await deviceWs.next()) as Uint8Array;
      expect(pkt[0]).toBe(SCREEN_FRAME_TAG_CONTROL);
      expect(pkt[1]).toBe(2);
      swipeActions.push(pkt[2]!);
    }
    expect(swipeActions).toEqual([
      AndroidMotionEventAction.Down,
      AndroidMotionEventAction.Move,
      AndroidMotionEventAction.Move,
      AndroidMotionEventAction.Move,
      AndroidMotionEventAction.Up,
    ]);

    client.pressKey(AndroidKeyCode.AndroidHome);
    const keyDown = (await deviceWs.next()) as Uint8Array;
    const keyUp = (await deviceWs.next()) as Uint8Array;
    expect([keyDown[0], keyDown[1], keyDown[2]]).toEqual([
      SCREEN_FRAME_TAG_CONTROL,
      0,
      AndroidKeyEventAction.Down,
    ]);
    expect([keyUp[0], keyUp[1], keyUp[2]]).toEqual([
      SCREEN_FRAME_TAG_CONTROL,
      0,
      AndroidKeyEventAction.Up,
    ]);

    client.injectText("Hi!");
    const textPkt = (await deviceWs.next()) as Uint8Array;
    expect([textPkt[0], textPkt[1]]).toEqual([SCREEN_FRAME_TAG_CONTROL, 1]);
    expect(new TextDecoder().decode(textPkt.subarray(6))).toBe("Hi!");

    client.injectScroll({
      pointerX: 156,
      pointerY: 360,
      videoWidth: video.width,
      videoHeight: video.height,
      scrollX: 0,
      scrollY: -0.5,
      buttons: 0,
    });
    const scrollPkt = (await deviceWs.next()) as Uint8Array;
    expect([scrollPkt[0], scrollPkt[1]]).toEqual([SCREEN_FRAME_TAG_CONTROL, 3]);

    client.backOrScreenOn(AndroidKeyEventAction.Down);
    const backPkt = (await deviceWs.next()) as Uint8Array;
    expect([backPkt[0], backPkt[1], backPkt[2]]).toEqual([
      SCREEN_FRAME_TAG_CONTROL,
      4,
      AndroidKeyEventAction.Down,
    ]);

    client.setDisplayPower(AndroidScreenPowerMode.Off);
    const powerPkt = (await deviceWs.next()) as Uint8Array;
    expect([powerPkt[0], powerPkt[1], powerPkt[2]]).toEqual([
      SCREEN_FRAME_TAG_CONTROL,
      10,
      AndroidScreenPowerMode.Off,
    ]);

    client.rotateDevice();
    const rotPkt = (await deviceWs.next()) as Uint8Array;
    expect([rotPkt[0], rotPkt[1]]).toEqual([SCREEN_FRAME_TAG_CONTROL, 11]);

    // Exercise SetClipboard with sequence ack + Device -> Consumer 0x02 messages split across chunks.
    const setClipDone = client.setClipboard("hello-clipboard", {
      paste: true,
      sequence: 42n,
    });
    const setClipPkt = (await deviceWs.next()) as Uint8Array;
    expect([setClipPkt[0], setClipPkt[1]]).toEqual([SCREEN_FRAME_TAG_CONTROL, 9]);

    // Device sends TYPE_ACK_CLIPBOARD (type=1 + 8B BE 42n) split across 2 frames, followed by TYPE_CLIPBOARD (type=0 + 4B len + UTF-8).
    const ackBytes = new Uint8Array(9);
    ackBytes[0] = 1;
    new DataView(ackBytes.buffer).setBigUint64(1, 42n, false);
    deviceWs.ws.send(encodeScreenControlFrame(ackBytes.subarray(0, 4)));
    deviceWs.ws.send(encodeScreenControlFrame(ackBytes.subarray(4)));
    await setClipDone;

    const clipPayloadBytes = new TextEncoder().encode("copied-on-phone 📱");
    const clipMsg = new Uint8Array(5 + clipPayloadBytes.byteLength);
    clipMsg[0] = 0;
    new DataView(clipMsg.buffer).setUint32(1, clipPayloadBytes.byteLength, false);
    clipMsg.set(clipPayloadBytes, 5);
    deviceWs.ws.send(encodeScreenControlFrame(clipMsg.subarray(0, 7)));
    deviceWs.ws.send(encodeScreenControlFrame(clipMsg.subarray(7)));

    await new Promise((r) => setTimeout(r, 25));
    expect(clipboards).toEqual(["copied-on-phone 📱"]);
    expect(rawDeviceMessages.length).toBe(4);

    // Clean reader cancellation & client close produce zero unhandled rejections.
    await reader.cancel();
    client.close();
    await client.closed;
  });

  test("closing a screen client before metadata arrives produces no unhandled rejection", async () => {
    let closeHandler: (() => void) | undefined;
    const client = createScreenClient({
      send() {},
      close() {},
      onMessage() {},
      onClose(cb) {
        closeHandler = () => cb({ code: 1000 });
      },
    });
    // Close without anyone awaiting client.video first.
    closeHandler?.();
    await new Promise((r) => setTimeout(r, 25));
    await expect(client.video).rejects.toThrow();
  });

  test("enforces control: false defense-in-depth on gateway (via screen.start and screen.session) and distinguishes ended vs failed close reasons", async () => {
    const f = await setupBunGateway();
    await f.gateway.control.grant(f.id, ["screen"]);

    // 1. screen.start with control: false submitted before WebSockets connect rejects consumer 0x02 with 1008.
    const s1 = "sess_no_ctrl_cmd";
    const submitRes = await f.request(`/devices/${f.id}/commands`, "POST", {
      type: "screen.start",
      params: { sessionId: s1, control: false },
      idempotencyKey: "k-no-ctrl-1",
    });
    expect(submitRes.status).toBe(202);

    const dev1 = openRawSocket(`${f.base}/devices/${f.id}/screen/${s1}`, {
      "x-api-key": f.key,
    });
    const con1 = openRawSocket(`${f.base}/devices/${f.id}/screen/${s1}`, {
      "x-server-secret": SECRET,
    });
    await Promise.all([dev1.opened, con1.opened]);

    // Video 0x01 from device -> consumer still flows normally.
    dev1.ws.send(encodeScreenVideoFrame(new Uint8Array([0x11, 0x22])));
    expect(await con1.next()).toEqual(new Uint8Array([0x01, 0x11, 0x22]));

    // Consumer sending 0x02 control frame on view-only session is rejected with 1008; device gets 1000.
    con1.ws.send(encodeScreenControlFrame(new Uint8Array([0x0b])));
    const con1Close = await con1.closed;
    const dev1Close = await dev1.closed;
    expect(con1Close.code).toBe(1008);
    expect(con1Close.reason).toContain("control is disabled");
    expect(dev1Close.code).toBe(1000);

    // 2. Consumer connects FIRST and pre-queues a 0x02 frame before screen.start(control: false) arrives:
    //    submitting screen.start(control: false) immediately closes consumer with 1008 before device attaches!
    const s2 = "sess_prequeue_ctrl";
    const con2 = openRawSocket(`${f.base}/devices/${f.id}/screen/${s2}`, {
      "x-server-secret": SECRET,
    });
    await con2.opened;
    con2.ws.send(encodeScreenControlFrame(new Uint8Array([0x0b])));
    await new Promise((r) => setTimeout(r, 15));

    const submitPre = await f.request(`/devices/${f.id}/commands`, "POST", {
      type: "screen.start",
      params: { sessionId: s2, control: false },
      idempotencyKey: "k-no-ctrl-2",
    });
    expect(submitPre.status).toBe(202);
    expect((await con2.closed).code).toBe(1008);

    // 3. screen.session event with state: "active", control: false ALSO disables consumer 0x02 frames.
    const s3 = "sess_no_ctrl_evt";
    const dev3 = openRawSocket(`${f.base}/devices/${f.id}/screen/${s3}`, {
      "x-api-key": f.key,
    });
    const con3 = openRawSocket(`${f.base}/devices/${f.id}/screen/${s3}`, {
      "x-server-secret": SECRET,
    });
    await Promise.all([dev3.opened, con3.opened]);
    const activeEv = await f.request(
      `/devices/${f.id}/events`,
      "POST",
      {
        id: crypto.randomUUID(),
        type: "screen.session",
        data: { sessionId: s3, state: "active", control: false },
      },
      { "x-api-key": f.key },
    );
    expect(activeEv.status).toBe(200);
    con3.ws.send(encodeScreenControlFrame(new Uint8Array([0x0b])));
    expect((await con3.closed).code).toBe(1008);
    expect((await dev3.closed).code).toBe(1000);

    // 4. screen.session state: "failed" vs "ended" pass distinct close reasons ("Screen session failed" vs "Screen session ended").
    const sFail = "sess_state_failed";
    const devFail = openRawSocket(`${f.base}/devices/${f.id}/screen/${sFail}`, {
      "x-api-key": f.key,
    });
    const conFail = openRawSocket(`${f.base}/devices/${f.id}/screen/${sFail}`, {
      "x-server-secret": SECRET,
    });
    await Promise.all([devFail.opened, conFail.opened]);
    await f.request(
      `/devices/${f.id}/events`,
      "POST",
      {
        id: crypto.randomUUID(),
        type: "screen.session",
        data: { sessionId: sFail, state: "failed", reason: "Encoder error" },
      },
      { "x-api-key": f.key },
    );
    expect(await devFail.closed).toEqual({
      code: 1000,
      reason: "Screen session failed",
    });
    expect(await conFail.closed).toEqual({
      code: 1000,
      reason: "Screen session failed",
    });

    const sEnd = "sess_state_ended";
    const devEnd = openRawSocket(`${f.base}/devices/${f.id}/screen/${sEnd}`, {
      "x-api-key": f.key,
    });
    const conEnd = openRawSocket(`${f.base}/devices/${f.id}/screen/${sEnd}`, {
      "x-server-secret": SECRET,
    });
    await Promise.all([devEnd.opened, conEnd.opened]);
    await f.request(
      `/devices/${f.id}/events`,
      "POST",
      {
        id: crypto.randomUUID(),
        type: "screen.session",
        data: { sessionId: sEnd, state: "ended" },
      },
      { "x-api-key": f.key },
    );
    expect(await devEnd.closed).toEqual({
      code: 1000,
      reason: "Screen session ended",
    });
    expect(await conEnd.closed).toEqual({
      code: 1000,
      reason: "Screen session ended",
    });
  });

  test("parses TYPE_UHID_OUTPUT (type = 2) and drains coalesced > 512 KiB multi-message 0x02 chunks with zero residual error", () => {
    let onMsg!: (frame: Uint8Array) => void;
    const parsed: ScreenDeviceMessage[] = [];
    const errors: unknown[] = [];
    const client = createScreenClient(
      {
        send() {},
        close() {},
        onMessage(cb) {
          onMsg = cb;
        },
      },
      {
        onParsedDeviceMessage: (msg) => parsed.push(msg),
        onError: (err) => errors.push(err),
      },
    );
    cleanup.push(() => client.close());

    const encodeClip = (text: string) => {
      const bytes = new TextEncoder().encode(text);
      const out = new Uint8Array(5 + bytes.byteLength);
      out[0] = 0; // TYPE_CLIPBOARD
      new DataView(out.buffer).setUint32(1, bytes.byteLength, false);
      out.set(bytes, 5);
      return out;
    };
    const encodeAck = (seq: bigint) => {
      const out = new Uint8Array(9);
      out[0] = 1; // TYPE_ACK_CLIPBOARD
      new DataView(out.buffer).setBigUint64(1, seq, false);
      return out;
    };
    const encodeUhid = (id: number, data: Uint8Array) => {
      const out = new Uint8Array(5 + data.byteLength);
      out[0] = 2; // TYPE_UHID_OUTPUT
      const dv = new DataView(out.buffer);
      dv.setUint16(1, id, false);
      dv.setUint16(3, data.byteLength, false);
      out.set(data, 5);
      return out;
    };

    // Build a single coalesced 0x02 payload exceeding 512 KiB (~690 KiB total < 2 MiB WS limit):
    // 3 x 200 KiB clipboards + 2 x 45 KiB UHID outputs + 1 ack_clipboard.
    const clipA = "A".repeat(200_000);
    const clipB = "B".repeat(200_000);
    const clipC = "C".repeat(200_000);
    const uhid1Payload = new Uint8Array(45_000).fill(0xa5);
    uhid1Payload[0] = 0x12;
    uhid1Payload[uhid1Payload.byteLength - 1] = 0x34;
    const uhid2Payload = new Uint8Array([0xde, 0xad, 0xbe, 0xef]);

    const parts = [
      encodeClip(clipA),
      encodeUhid(7, uhid1Payload),
      encodeClip(clipB),
      encodeAck(9001n),
      encodeClip(clipC),
      encodeUhid(513, uhid2Payload),
    ];
    const totalLen = parts.reduce((sum, p) => sum + p.byteLength, 0);
    expect(totalLen).toBeGreaterThan(524_288);
    const coalesced = new Uint8Array(totalLen);
    let pos = 0;
    for (const p of parts) {
      coalesced.set(p, pos);
      pos += p.byteLength;
    }

    onMsg(encodeScreenControlFrame(coalesced));

    expect(errors).toEqual([]);
    expect(parsed.length).toBe(6);
    expect(parsed[0]).toEqual({ type: "clipboard", text: clipA });
    expect(parsed[1]).toEqual({
      type: "uhid_output",
      id: 7,
      data: uhid1Payload,
    });
    expect(parsed[2]).toEqual({ type: "clipboard", text: clipB });
    expect(parsed[3]).toEqual({ type: "ack_clipboard", sequence: 9001n });
    expect(parsed[4]).toEqual({ type: "clipboard", text: clipC });
    expect(parsed[5]).toEqual({
      type: "uhid_output",
      id: 513,
      data: uhid2Payload,
    });

    // Also test TYPE_UHID_OUTPUT split mid-header across two separate 0x02 frames.
    const splitUhid = encodeUhid(42, new Uint8Array([1, 2, 3, 4, 5]));
    onMsg(encodeScreenControlFrame(splitUhid.subarray(0, 3)));
    onMsg(encodeScreenControlFrame(splitUhid.subarray(3)));
    expect(errors).toEqual([]);
    expect(parsed[6]).toEqual({
      type: "uhid_output",
      id: 42,
      data: new Uint8Array([1, 2, 3, 4, 5]),
    });
  });

  test("setClipboard cleans up waiter on throwing/closed transport, rejects duplicate active sequence, and settles deviceMessageParsers on disconnect", async () => {
    let onMsg!: (frame: Uint8Array) => void;
    let onClose!: (info?: { code?: number; reason?: string }) => void;
    let shouldThrowSend = true;
    const sentFrames: Uint8Array[] = [];

    const client = createScreenClient({
      send(frame) {
        if (shouldThrowSend) {
          throw new Error("Simulated socket send failure");
        }
        sentFrames.push(frame);
      },
      close() {},
      onMessage(cb) {
        onMsg = cb;
      },
      onClose(cb) {
        onClose = cb;
      },
    });

    // 1. Throwing sendControl cleans up sequence 11n immediately from clipboardAckWaiters.
    await expect(
      client.setClipboard("first-try", { sequence: 11n }),
    ).rejects.toThrow("Simulated socket send failure");

    // Re-using sequence 11n now succeeds (proving 11n was deleted when send threw!).
    shouldThrowSend = false;
    const inFlight11 = client.setClipboard("second-try", { sequence: 11n });
    expect(sentFrames.length).toBe(1);

    // 2. Duplicate active sequence 11n rejects without clobbering the original in-flight waiter.
    await expect(
      client.setClipboard("clobber-attempt", { sequence: 11n }),
    ).rejects.toThrow("already in flight");
    expect(sentFrames.length).toBe(1);

    // Original waiter for 11n still resolves cleanly when ACK arrives.
    const ack11 = new Uint8Array(9);
    ack11[0] = 1;
    new DataView(ack11.buffer).setBigUint64(1, 11n, false);
    onMsg(encodeScreenControlFrame(ack11));
    await inFlight11;

    // 3. Direct serializer.setClipboard promise settles cleanly on disconnect, and no dead PushReadableStreams are exposed on client.options.
    expect(client.options.clipboard).toBeUndefined();
    expect(client.options.uHidOutput).toBeUndefined();

    const pendingClientClip = client
      .setClipboard("will-disconnect", { sequence: 22n })
      .then(
        () => "resolved",
        (err: unknown) => err,
      );
    const rawDirect = client.serializer.setClipboard({
      sequence: 33n,
      paste: false,
      content: "direct-serializer",
    });
    expect(Array.isArray(rawDirect)).toBe(true);
    const directSerializerOutcome = (
      rawDirect as [Uint8Array, Promise<void>]
    )[1].then(
      () => ({ rejected: false }),
      (reason: unknown) => ({ rejected: true, reason }),
    );

    // Trigger transport disconnect.
    onClose({ code: 1006, reason: "Peer dropped" });

    const clientClipErr = await pendingClientClip;
    expect(clientClipErr).toBeInstanceOf(Error);
    expect((clientClipErr as Error).message).toContain("Screen transport closed");
    const directOutcome = await directSerializerOutcome;
    expect(directOutcome.rejected).toBe(true);
    expect(directOutcome.reason).toBeInstanceOf(Error);
    expect((directOutcome.reason as Error).message).toContain("Screen transport closed");

    // 4. Calling setClipboard after transport close rejects cleanly and leaves no dangling waiter.
    await expect(
      client.setClipboard("after-close", { sequence: 44n }),
    ).rejects.toThrow("Screen transport is closed");
  });

  test("PoC 1 regression: control: false policy persists after kicking pre-queuing Consumer A or early peer detach until terminal session end", async () => {
    const f = await setupBunGateway();
    await f.gateway.control.grant(f.id, ["screen"]);
    const sessionId = "sess_poc1_persist";

    // Consumer A connects early and pre-queues a 0x02 control frame before screen.start(control: false).
    const consumerA = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${sessionId}`,
      { "x-server-secret": SECRET },
    );
    await consumerA.opened;
    consumerA.ws.send(encodeScreenControlFrame(new Uint8Array([0x0b])));
    await new Promise((r) => setTimeout(r, 15));

    // Submitting screen.start(control: false) kicks Consumer A with 1008 AND retains the control: false policy.
    const submitRes = await f.request(`/devices/${f.id}/commands`, "POST", {
      type: "screen.start",
      params: { sessionId, control: false },
      idempotencyKey: "poc1-start-no-ctrl",
    });
    expect(submitRes.status).toBe(202);
    expect((await consumerA.closed).code).toBe(1008);

    // Consumer B connects and disconnects early before Device attaches -> still retains control: false policy.
    const consumerEarlyDetach = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${sessionId}`,
      { "x-server-secret": SECRET },
    );
    await consumerEarlyDetach.opened;
    consumerEarlyDetach.ws.close(1000, "early detach");
    await consumerEarlyDetach.closed;
    await new Promise((r) => setTimeout(r, 15));

    // Now Consumer B and Device connect for the active session; track every frame Device receives.
    const deviceFrames: Array<Uint8Array | string> = [];
    const deviceWs = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${sessionId}`,
      { "x-api-key": f.key },
    );
    deviceWs.ws.addEventListener("message", (ev) => {
      deviceFrames.push(
        typeof ev.data === "string"
          ? ev.data
          : new Uint8Array(ev.data as ArrayBuffer),
      );
    });
    const consumerB = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${sessionId}`,
      { "x-server-secret": SECRET },
    );
    await Promise.all([deviceWs.opened, consumerB.opened]);

    // Video 0x01 from Device -> Consumer B works normally.
    deviceWs.ws.send(encodeScreenVideoFrame(new Uint8Array([0xca, 0xfe])));
    expect(await consumerB.next()).toEqual(new Uint8Array([0x01, 0xca, 0xfe]));

    // Consumer B sending 0x02 is ALSO rejected with 1008, and Device receives ZERO 0x02 frames!
    consumerB.ws.send(encodeScreenControlFrame(new Uint8Array([0x0b])));
    const conBClose = await consumerB.closed;
    const devClose = await deviceWs.closed;
    expect(conBClose.code).toBe(1008);
    expect(conBClose.reason).toContain("control is disabled");
    expect(devClose.code).toBe(1000);
    expect(deviceFrames.length).toBe(0);

    // Even a third Consumer C before session end is still blocked by control: false!
    const deviceWs2 = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${sessionId}`,
      { "x-api-key": f.key },
    );
    deviceWs2.ws.addEventListener("message", (ev) => {
      deviceFrames.push(
        typeof ev.data === "string"
          ? ev.data
          : new Uint8Array(ev.data as ArrayBuffer),
      );
    });
    const consumerC = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${sessionId}`,
      { "x-server-secret": SECRET },
    );
    await Promise.all([deviceWs2.opened, consumerC.opened]);
    consumerC.ws.send(encodeScreenControlFrame(new Uint8Array([0x0b])));
    expect((await consumerC.closed).code).toBe(1008);
    expect((await deviceWs2.closed).code).toBe(1000);
    expect(deviceFrames.length).toBe(0);

    // Terminal screen.stop clears the policy so a subsequent fresh session can use control: true.
    const stopRes = await f.request(`/devices/${f.id}/commands`, "POST", {
      type: "screen.stop",
      params: { sessionId },
      idempotencyKey: "poc1-stop",
    });
    expect(stopRes.status).toBe(202);
  });

  test("PoC 2 regression: per-device policy isolation survives >1,100 noisy Device 2 events, phone control:true upgrade attempts, and failed/completed idempotent replays", async () => {
    const f = await setupBunGateway();
    await f.gateway.control.grant(f.id, ["screen"]);

    // Register a second independent device (Device 2) with screen grant.
    const dev2Id = crypto.randomUUID();
    f.rows.set(dev2Id, {
      id: dev2Id,
      enabled: true,
      fcmToken: "",
      apiKeyHash: "0".repeat(64),
    });
    await f.gateway.control.grant(dev2Id, ["screen"]);

    const targetSession = "sess_poc2_victim_01";

    // Pre-create and fail an old `screen.start(control: true)` command with idempotencyKey "old-ctrl-true"
    // so we can replay it AFTER `screen.start(control: false)` is queued!
    const oldStart = await f.gateway.control.submit(f.id, {
      type: "screen.start",
      params: { sessionId: targetSession, control: true },
      idempotencyKey: "old-ctrl-true",
    });
    await f.gateway.control.complete(f.id, {
      commandId: oldStart.id,
      status: "failed",
      error: "Broker unavailable",
    });

    // Device 1 queues `screen.start(control: false)` for targetSession.
    const lockedCmd = await f.gateway.control.submit(f.id, {
      type: "screen.start",
      params: { sessionId: targetSession, control: false },
      idempotencyKey: "new-ctrl-false",
    });
    expect(lockedCmd.status).toBe("pending");

    // 1. Device 2 floods 1,200 `screen.session(state: "active")` events (both control: true and control: false).
    for (let i = 0; i < 1200; i++) {
      await f.gateway.control.event(dev2Id, {
        id: crypto.randomUUID(),
        type: "screen.session",
        data: {
          sessionId: `dev2_flood_${String(i).padStart(5, "0")}`,
          state: "active",
          control: i % 2 === 0,
        },
      });
    }

    // 2. Device 1 itself emits `screen.session(state: "active", control: true)` trying to upgrade targetSession,
    //    AND floods 100 `screen.session(state: "active", control: false)` events on unrelated sessionIds.
    await f.gateway.control.event(f.id, {
      id: crypto.randomUUID(),
      type: "screen.session",
      data: { sessionId: targetSession, state: "active", control: true },
    });
    for (let i = 0; i < 100; i++) {
      await f.gateway.control.event(f.id, {
        id: crypto.randomUUID(),
        type: "screen.session",
        data: {
          sessionId: `dev1_noise_${String(i).padStart(4, "0")}`,
          state: "active",
          control: false,
        },
      });
    }

    // 3. Replay the already-failed `screen.start(control: true, idempotencyKey: "old-ctrl-true")` command!
    const replayOld = await f.gateway.control.submit(f.id, {
      type: "screen.start",
      params: { sessionId: targetSession, control: true },
      idempotencyKey: "old-ctrl-true",
    });
    expect(replayOld.status).toBe("failed");

    // Verify Device 1's `control: false` policy on targetSession is STILL active and blocks consumer 0x02 frames!
    const dev1Received: Uint8Array[] = [];
    const dev1Ws = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${targetSession}`,
      { "x-api-key": f.key },
    );
    dev1Ws.ws.addEventListener("message", (ev) => {
      if (ev.data instanceof ArrayBuffer) {
        dev1Received.push(new Uint8Array(ev.data));
      }
    });
    const con1Ws = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${targetSession}`,
      { "x-server-secret": SECRET },
    );
    await Promise.all([dev1Ws.opened, con1Ws.opened]);

    con1Ws.ws.send(encodeScreenControlFrame(new Uint8Array([0x0b])));
    const conClose = await con1Ws.closed;
    const devClose = await dev1Ws.closed;
    expect(conClose.code).toBe(1008);
    expect(conClose.reason).toContain("control is disabled");
    expect(devClose.code).toBe(1000);
    expect(dev1Received.length).toBe(0);
  }, { timeout: 20_000 });

  test("PoC 3 & PoC 4 regression: control: false rejects setClipboard({ content: 'x' }) and all control methods cleanly, exposes no dead streams, and decodes 1-byte fragments in O(N)", async () => {
    let onMsg!: (frame: Uint8Array) => void;
    const sentFrames: Uint8Array[] = [];

    // 1. PoC 3: control: false client throws "Control channel is disabled" (never TypeError) on setClipboard & all control helpers.
    const roClient = createScreenClient(
      {
        send(f) {
          sentFrames.push(f);
        },
        close() {},
        onMessage() {},
      },
      { control: false },
    );
    cleanup.push(() => roClient.close());

    expect(roClient.options.clipboard).toBeUndefined();
    expect(roClient.options.uHidOutput).toBeUndefined();

    for (const call of [
      () => roClient.setClipboard({ content: "x" }),
      () => roClient.setClipboard("x"),
      () => roClient.tap(10, 20, 100, 200),
      () => roClient.swipe(10, 20, 30, 40, 100, 200),
    ]) {
      let caught: unknown;
      try {
        await call();
      } catch (err) {
        caught = err;
      }
      expect(caught).toBeInstanceOf(Error);
      expect(caught).not.toBeInstanceOf(TypeError);
      expect((caught as Error).message).toContain("Control channel is disabled");
    }

    for (const syncCall of [
      () => roClient.sendControl(new Uint8Array([0x0b])),
      () =>
        roClient.injectTouch({
          action: AndroidMotionEventAction.Down,
          pointerId: 1n,
          pointerX: 0,
          pointerY: 0,
          videoWidth: 100,
          videoHeight: 100,
          pressure: 1,
          actionButton: 1,
          buttons: 1,
        }),
      () =>
        roClient.injectKeyCode({
          action: AndroidKeyEventAction.Down,
          keyCode: AndroidKeyCode.AndroidHome,
          repeat: 0,
          metaState: 0,
        }),
      () => roClient.pressKey(AndroidKeyCode.AndroidHome),
      () => roClient.injectText("hello"),
      () =>
        roClient.injectScroll({
          pointerX: 10,
          pointerY: 10,
          videoWidth: 100,
          videoHeight: 100,
          scrollX: 0,
          scrollY: 0.01,
          buttons: 0,
        }),
      () => roClient.backOrScreenOn(),
      () => roClient.setDisplayPower(false),
      () => roClient.rotateDevice(),
      () => roClient.resetVideo(),
      () =>
        roClient.serializer.setClipboard({
          content: "x",
          paste: false,
          sequence: 0n,
        }),
    ]) {
      let caught: unknown;
      try {
        syncCall();
      } catch (err) {
        caught = err;
      }
      expect(caught).toBeInstanceOf(Error);
      expect(caught).not.toBeInstanceOf(TypeError);
      expect((caught as Error).message).toContain("Control channel is disabled");
    }
    expect(sentFrames.length).toBe(0);

    // 2. PoC 4 + object overload + O(N) 1-byte fragmented DeviceMessageDecoder on control: true client.
    const receivedClipboards: string[] = [];
    const rwClient = createScreenClient(
      {
        send(f) {
          sentFrames.push(f);
        },
        close() {},
        onMessage(cb) {
          onMsg = cb;
        },
      },
      {
        control: true,
        onClipboard: (t) => receivedClipboards.push(t),
      },
    );
    cleanup.push(() => rwClient.close());

    expect(rwClient.options.clipboard).toBeUndefined();
    expect(rwClient.options.uHidOutput).toBeUndefined();

    // Verify object overload `setClipboard({ content, paste, sequence })` wire bytes + ACK.
    const pendingObjClip = rwClient.setClipboard({
      content: "obj-clip",
      paste: true,
      sequence: 77n,
    });
    expect(sentFrames.length).toBe(1);
    const wire = sentFrames[0]!;
    // [0x02 tag, 9 (TYPE_SET_CLIPBOARD), 8B BE 77n, 1B paste=1, 4B BE len=8, "obj-clip"]
    expect(wire.byteLength).toBe(1 + 14 + 8);
    expect([wire[0], wire[1], wire[10]]).toEqual([0x02, 9, 1]);
    const wireView = new DataView(wire.buffer, wire.byteOffset, wire.byteLength);
    expect(wireView.getBigUint64(2, false)).toBe(77n);
    expect(wireView.getUint32(11, false)).toBe(8);
    expect(new TextDecoder().decode(wire.subarray(15))).toBe("obj-clip");

    const ack77 = new Uint8Array(9);
    ack77[0] = 1;
    new DataView(ack77.buffer).setBigUint64(1, 77n, false);
    onMsg(encodeScreenControlFrame(ack77));
    await pendingObjClip;

    // Feed a 24 KiB TYPE_CLIPBOARD message 1 byte at a time (24,581 frames) to verify O(N) doubling decoder.
    const bigText = "Z".repeat(24_576);
    const bigTextBytes = new TextEncoder().encode(bigText);
    const rawClipMsg = new Uint8Array(5 + bigTextBytes.byteLength);
    rawClipMsg[0] = 0;
    new DataView(rawClipMsg.buffer).setUint32(1, bigTextBytes.byteLength, false);
    rawClipMsg.set(bigTextBytes, 5);

    const t0 = performance.now();
    for (let i = 0; i < rawClipMsg.byteLength; i++) {
      onMsg(new Uint8Array([0x02, rawClipMsg[i]!]));
    }
    const elapsedMs = performance.now() - t0;
    expect(receivedClipboards).toEqual([bigText]);
    expect(elapsedMs).toBeLessThan(500);
  });

  test("case-insensitive /devices/{id}/SCREEN/MixCaseSession preserves sessionId case (including uppercase UUIDs) and gateway isolates throwing SocketPeer.send()", async () => {
    const f = await setupBunGateway({ maxScreenSessionsPerDevice: 4 });
    await f.gateway.control.grant(f.id, ["screen"]);

    // 1. `/devices/{id}/SCREEN/MixCaseSession` pairs with `/devices/{id}/screen/MixCaseSession` (NOT `mixcasesession`).
    const mixSession = "MixCaseSession";
    const devMix = openRawSocket(
      `${f.base}/devices/${f.id}/SCREEN/${mixSession}`,
      { "x-api-key": f.key },
    );
    const conLower = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${mixSession.toLowerCase()}`,
      { "x-server-secret": SECRET },
    );
    const conExact = openRawSocket(
      `${f.base}/devices/${f.id}/Screen/${mixSession}`,
      { "x-server-secret": SECRET },
    );
    await Promise.all([devMix.opened, conLower.opened, conExact.opened]);

    devMix.ws.send(encodeScreenVideoFrame(new Uint8Array([0xde, 0xad])));
    expect(await conExact.next()).toEqual(new Uint8Array([0x01, 0xde, 0xad]));
    conLower.ws.close();
    devMix.ws.close();
    conExact.ws.close();
    await Promise.all([conLower.closed, devMix.closed, conExact.closed]);

    // 2. Uppercase UUID sessionId on `/devices/{id}/SCREEN/<UPPER_UUID>` also preserves exact UUID case!
    const upperUuidSession = "550E8400-E29B-41D4-A716-446655440000";
    const devUuid = openRawSocket(
      `${f.base}/devices/${f.id}/SCREEN/${upperUuidSession}`,
      { "x-api-key": f.key },
    );
    const conUuid = openRawSocket(
      `${f.base}/devices/${f.id}/screen/${upperUuidSession}`,
      { "x-server-secret": SECRET },
    );
    await Promise.all([devUuid.opened, conUuid.opened]);
    devUuid.ws.send(encodeScreenVideoFrame(new Uint8Array([0xbe, 0xef])));
    expect(await conUuid.next()).toEqual(new Uint8Array([0x01, 0xbe, 0xef]));
    devUuid.ws.close();
    conUuid.ws.close();
    await Promise.all([devUuid.closed, conUuid.closed]);

    // 3. Throwing SocketPeer.send() in attach() (pre-queued drain) and message() (live relay) closes cleanly with zero unhandled rejections.
    const sAttachThrow = "sess_send_throw_attach";
    const devAttachSock = f.gateway.accept(
      new Request(`http://gw.local/devices/${f.id}/screen/${sAttachThrow}`, {
        headers: { upgrade: "websocket", "x-api-key": f.key },
      }),
    )!;
    const conAttachSock = f.gateway.accept(
      new Request(`http://gw.local/devices/${f.id}/screen/${sAttachThrow}`, {
        headers: { upgrade: "websocket", "x-server-secret": SECRET },
      }),
    )!;
    let devAttachClosed = false;
    let conAttachClosed = false;
    devAttachSock.open({
      send() {},
      close() {
        devAttachClosed = true;
      },
    });
    await new Promise((r) => setTimeout(r, 15));
    // Pre-queue frame before consumer opens.
    devAttachSock.message(new Uint8Array([0x01, 0x77]));
    await new Promise((r) => setTimeout(r, 10));
    conAttachSock.open({
      send() {
        throw new Error("Socket closed mid-attach");
      },
      close() {
        conAttachClosed = true;
      },
    });
    await new Promise((r) => setTimeout(r, 20));
    expect(devAttachClosed).toBe(true);
    expect(conAttachClosed).toBe(true);

    const sLiveThrow = "sess_send_throw_live";
    const devLiveSock = f.gateway.accept(
      new Request(`http://gw.local/devices/${f.id}/screen/${sLiveThrow}`, {
        headers: { upgrade: "websocket", "x-api-key": f.key },
      }),
    )!;
    const conLiveSock = f.gateway.accept(
      new Request(`http://gw.local/devices/${f.id}/screen/${sLiveThrow}`, {
        headers: { upgrade: "websocket", "x-server-secret": SECRET },
      }),
    )!;
    let devLiveClosed = false;
    let conLiveClosed = false;
    devLiveSock.open({
      send() {},
      close() {
        devLiveClosed = true;
      },
    });
    conLiveSock.open({
      send() {
        throw new Error("Socket closed mid-send");
      },
      close() {
        conLiveClosed = true;
      },
    });
    await new Promise((r) => setTimeout(r, 15));
    devLiveSock.message(new Uint8Array([0x01, 0x88]));
    await new Promise((r) => setTimeout(r, 20));
    expect(devLiveClosed).toBe(true);
    expect(conLiveClosed).toBe(true);
  });

  test("ScreenClient hardening: slab-decoupled slice, bounded unread video queue, >300B UTF-8 injectText chunking, abnormal close & mid-packet truncation errors, [0,dim-1] touch clamping, <=512KiB decoder cap, and Blob error forwarding", async () => {
    // 1. frame.slice(1) decouples from shared Buffer slab, and unread video packets stay bounded by maxUnreadVideoBytes!
    let onMsg1!: (frame: Uint8Array) => void;
    let onClose1!: (info?: { code?: number; reason?: string }) => void;
    const sent1: Uint8Array[] = [];
    const client1 = createScreenClient(
      {
        send(f) {
          sent1.push(f);
        },
        close() {},
        onMessage(cb) {
          onMsg1 = cb;
        },
        onClose(cb) {
          onClose1 = cb;
        },
      },
      { maxUnreadVideoBytes: 32 * 1024 },
    );
    cleanup.push(() => client1.close());

    // Mutating caller's slab buffer immediately after onMessage MUST NOT corrupt metadata/video bytes!
    const sharedSlab = new Uint8Array(65536);
    sharedSlab[0] = SCREEN_FRAME_TAG_VIDEO;
    sharedSlab.set(SAMPLE_SCRCPY_STREAM.subarray(0, 76), 1);
    onMsg1(sharedSlab.subarray(0, 77));
    sharedSlab.fill(0xff);

    const v1 = await client1.video;
    expect(v1.deviceName).toBe("23129RN51X");
    expect(v1.width).toBe(312);
    expect(v1.height).toBe(720);

    // Control-only caller: never reads v1.packets while 40 valid IDR/P-frame packets (> 500 KiB >> 32 KiB cap) arrive!
    const packetsOnly = SAMPLE_SCRCPY_STREAM.subarray(76);
    for (let i = 0; i < 40; i++) {
      onMsg1(encodeScreenVideoFrame(packetsOnly));
    }
    await new Promise((r) => setTimeout(r, 25));

    // Touch coordinates clamp to [0, width - 1] and [0, height - 1] (311 and 719, NOT 312 and 720)!
    await client1.tap(312, 720, 312, 720);
    await client1.tap(-50, -20, 312, 720);
    // ScrcpyInjectTouch wire layout after 0x02 SIMP tag + 1B type + 1B action + 8B pointerId:
    // bytes [11..15) = pointerX (int32 BE), bytes [15..19) = pointerY (int32 BE)
    const downMax = sent1[0]!;
    const dvMax = new DataView(downMax.buffer, downMax.byteOffset, downMax.byteLength);
    expect(dvMax.getInt32(11, false)).toBe(311);
    expect(dvMax.getInt32(15, false)).toBe(719);

    const downMin = sent1[2]!;
    const dvMin = new DataView(downMin.buffer, downMin.byteOffset, downMin.byteLength);
    expect(dvMin.getInt32(11, false)).toBe(0);
    expect(dvMin.getInt32(15, false)).toBe(0);

    // 2. injectText rejects non-string, NUL, and lone surrogates, and chunks >300 UTF-8 bytes on code-point boundaries!
    expect(() => client1.injectText(123 as any)).toThrow(TypeError);
    expect(() => client1.injectText("bad\0text")).toThrow("NUL");
    expect(() => client1.injectText("bad\uD800text")).toThrow("surrogates");

    sent1.length = 0;
    // 299 ASCII bytes + 4-byte emoji "📱" (forces split at 299 before emoji!) + 120 3-byte CJK chars ("漢" = 360 bytes -> splits again!)
    const longUnicode = "a".repeat(299) + "📱" + "漢".repeat(120);
    client1.injectText(longUnicode);
    expect(sent1.length).toBe(3);
    const decodedChunks: string[] = [];
    for (const pkt of sent1) {
      expect(pkt[0]).toBe(SCREEN_FRAME_TAG_CONTROL);
      expect(pkt[1]).toBe(1); // TYPE_INJECT_TEXT
      const textByteLen = new DataView(pkt.buffer, pkt.byteOffset, pkt.byteLength).getUint32(2, false);
      expect(textByteLen).toBeGreaterThan(0);
      expect(textByteLen).toBeLessThanOrEqual(300);
      expect(pkt.byteLength).toBe(6 + textByteLen);
      decodedChunks.push(new TextDecoder("utf-8", { fatal: true }).decode(pkt.subarray(6)));
    }
    expect(decodedChunks[0]).toBe("a".repeat(299));
    expect(decodedChunks.join("")).toBe(longUnicode);

    onClose1({ code: 1000 });

    // 3. Abnormal WS close (code !== 1000) and "Screen session failed" propagate to video.packets!
    for (const badClose of [
      { code: 1006, reason: "Abnormal closure" },
      { code: 1000, reason: "Screen session failed" },
    ]) {
      let msgCb!: (frame: Uint8Array) => void;
      let closeCb!: (info?: { code?: number; reason?: string }) => void;
      const c = createScreenClient({
        send() {},
        close() {},
        onMessage(cb) {
          msgCb = cb;
        },
        onClose(cb) {
          closeCb = cb;
        },
      });
      msgCb(encodeScreenVideoFrame(SAMPLE_SCRCPY_STREAM.subarray(0, 120))); // 76B header + 44B config packet
      const vid = await c.video;
      const rdr = vid.packets.getReader();
      const first = await rdr.read();
      expect(first.done).toBe(false);
      closeCb(badClose);
      await expect(rdr.read()).rejects.toThrow();
    }

    // 4. Mid-packet truncation even on code === 1000 errors video.packets instead of returning clean { done: true }!
    {
      let msgCb!: (frame: Uint8Array) => void;
      let closeCb!: (info?: { code?: number; reason?: string }) => void;
      const c = createScreenClient({
        send() {},
        close() {},
        onMessage(cb) {
          msgCb = cb;
        },
        onClose(cb) {
          closeCb = cb;
        },
      });
      // Send 76B metadata + 44B config + truncated 500 bytes of the 11835B IDR packet, then close 1000!
      msgCb(encodeScreenVideoFrame(SAMPLE_SCRCPY_STREAM.subarray(0, 76 + 44 + 500)));
      const vid = await c.video;
      const rdr = vid.packets.getReader();
      const cfgPkt = await rdr.read();
      expect(cfgPkt.value?.type).toBe("configuration");
      closeCb({ code: 1000 });
      await expect(rdr.read()).rejects.toThrow();
    }

    // 5. DeviceMessageDecoder pre-parse buffer stays <= 512 KiB even when a 650 KiB coalesced chunk follows a 3-byte split header!
    {
      let msgCb!: (frame: Uint8Array) => void;
      const decodedMsgs: ScreenDeviceMessage[] = [];
      const decErrs: unknown[] = [];
      const c = createScreenClient(
        {
          send() {},
          close() {},
          onMessage(cb) {
            msgCb = cb;
          },
        },
        {
          onParsedDeviceMessage: (m) => decodedMsgs.push(m),
          onError: (e) => decErrs.push(e),
        },
      );
      cleanup.push(() => c.close());
      const encodeClip = (s: string) => {
        const b = new TextEncoder().encode(s);
        const out = new Uint8Array(5 + b.byteLength);
        out[0] = 0;
        new DataView(out.buffer).setUint32(1, b.byteLength, false);
        out.set(b, 5);
        return out;
      };
      const m1 = encodeClip("X".repeat(220_000));
      const m2 = encodeClip("Y".repeat(220_000));
      const m3 = encodeClip("Z".repeat(220_000));
      const all = new Uint8Array(m1.byteLength + m2.byteLength + m3.byteLength);
      all.set(m1, 0);
      all.set(m2, m1.byteLength);
      all.set(m3, m1.byteLength + m2.byteLength);
      // Send 3 bytes first so decoder has residual buffered > 0, then send remaining 660 KiB + 2 trailing partial bytes!
      const withTail = new Uint8Array(all.byteLength + 2);
      withTail.set(all, 0);
      withTail[all.byteLength] = 1; // start of 9-byte TYPE_ACK_CLIPBOARD
      withTail[all.byteLength + 1] = 0;
      msgCb(encodeScreenControlFrame(withTail.subarray(0, 3)));
      msgCb(encodeScreenControlFrame(withTail.subarray(3)));
      expect(decErrs).toEqual([]);
      expect(decodedMsgs).toHaveLength(3);
      // Complete the trailing 9-byte ACK_CLIPBOARD (7 remaining bytes).
      msgCb(encodeScreenControlFrame(new Uint8Array(7)));
      expect(decodedMsgs).toHaveLength(4);
    }

    // 6. Browser EventTarget WebSocket Blob transport forwards Blob read errors to onError and resets blobChain for subsequent sync frames!
    {
      const listeners = new Map<string, Set<(ev: any) => void>>();
      const fakeDomWs = {
        send() {},
        close() {},
        addEventListener(type: string, fn: (ev: any) => void) {
          const set = listeners.get(type) ?? new Set();
          set.add(fn);
          listeners.set(type, set);
        },
        removeEventListener(type: string, fn: (ev: any) => void) {
          listeners.get(type)?.delete(fn);
        },
      };
      const seenRaw: Uint8Array[] = [];
      const seenErrs: unknown[] = [];
      const c = createScreenClient(fakeDomWs, {
        onDeviceMessage: (p) => seenRaw.push(p),
        onError: (e) => seenErrs.push(e),
      });
      cleanup.push(() => c.close());

      const badBlob = new Blob([new Uint8Array([0x02, 0x11])]);
      Object.defineProperty(badBlob, "arrayBuffer", {
        value: () => Promise.reject(new Error("Blob read failed")),
      });
      const goodBlob = new Blob([new Uint8Array([0x02, 0x01, 0, 0, 0, 0, 0, 0, 0, 1])]);
      for (const fn of listeners.get("message") ?? []) {
        fn({ data: badBlob });
        fn({ data: goodBlob });
      }
      await new Promise((r) => setTimeout(r, 30));
      expect(seenErrs).toHaveLength(1);
      expect((seenErrs[0] as Error).message).toBe("Blob read failed");
      expect(seenRaw).toHaveLength(1);

      // Subsequent ArrayBuffer frame runs synchronously because blobChain reset to undefined!
      for (const fn of listeners.get("message") ?? []) {
        fn({ data: new Uint8Array([0x02, 0x01, 0, 0, 0, 0, 0, 0, 0, 2]).buffer });
      }
      expect(seenRaw).toHaveLength(2);
    }
  });
});
