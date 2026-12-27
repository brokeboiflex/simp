import { afterEach, describe, expect, setDefaultTimeout, test } from "bun:test";
import { spawn, spawnSync } from "node:child_process";
import { createHash, randomBytes } from "node:crypto";
import { createServer } from "node:http";
import net from "node:net";
import type { AddressInfo } from "node:net";
import { fileURLToPath } from "node:url";
import {
  createGateway,
  MAX_MEDIUM_JSON_BODY_BYTES,
  MAX_SMALL_JSON_BODY_BYTES,
  MAX_STREAM_BYTES,
  type Gateway,
  type GatewayConfig,
  type Stores,
} from "../src/index.js";
import { serveBun } from "../src/hosts/bun.js";
import { nodeListener } from "../src/hosts/node.js";
import { devicesFixture, memoryState } from "./fixtures.js";

setDefaultTimeout(20_000);

const secret = "streams-test-secret";
const cleanup: Array<() => Promise<void> | void> = [];
afterEach(async () => {
  for (const fn of cleanup.splice(0)) await fn();
});

type HostKind = "bun" | "node";

async function startHost(
  kind: HostKind,
  extra: Partial<
    Pick<
      GatewayConfig,
      "streamRendezvousTimeoutMs" | "maxStreamsPerDevice" | "maxStreamBytes"
    >
  > = {},
) {
  const f = devicesFixture();
  const gateway: Gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    ...extra,
  });
  await gateway.control.grant(f.id, ["sms", "data"]);

  if (kind === "bun") {
    const server = await serveBun(gateway, {
      hostname: "127.0.0.1",
      port: 0,
      maxBodyBytes: extra.maxStreamBytes ?? MAX_STREAM_BYTES,
    });
    cleanup.push(async () => {
      gateway.stop();
      await server.stop(true);
    });
    return {
      ...f,
      gateway,
      port: server.port,
      base: `http://127.0.0.1:${server.port}`,
    };
  }

  const server = createServer(nodeListener(gateway));
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const port = (server.address() as AddressInfo).port;
  cleanup.push(
    () =>
      new Promise<void>((resolve) => {
        gateway.stop();
        server.closeAllConnections?.();
        server.close(() => resolve());
      }),
  );
  return {
    ...f,
    gateway,
    port,
    base: `http://127.0.0.1:${port}`,
  };
}

const makeStreamId = (prefix = "strm") =>
  `${prefix}_${randomBytes(12).toString("base64url")}`;

const sha256Hex = (data: Uint8Array) =>
  createHash("sha256").update(data).digest("hex");

function chunkedStream(
  payload: Uint8Array,
  chunkSize: number,
  delayMs = 0,
): ReadableStream<Uint8Array> {
  let offset = 0;
  return new ReadableStream<Uint8Array>({
    async pull(controller) {
      if (offset >= payload.byteLength) {
        controller.close();
        return;
      }
      if (delayMs > 0) {
        await new Promise((r) => setTimeout(r, delayMs));
      }
      const end = Math.min(payload.byteLength, offset + chunkSize);
      controller.enqueue(payload.subarray(offset, end));
      offset = end;
    },
  });
}

async function drainStream(response: Response): Promise<{
  bytes: number;
  sha256: string;
}> {
  const reader = response.body!.getReader();
  const hasher = createHash("sha256");
  let bytes = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    hasher.update(value);
    bytes += value.byteLength;
  }
  return { bytes, sha256: hasher.digest("hex") };
}

for (const hostKind of ["bun", "node"] as const) {
  describe(`Ephemeral paired binary HTTP stream pipe [${hostKind} host]`, () => {
    test("streams multi-megabyte payloads with SHA-256 integrity across both directions and both arrival orders", async () => {
      const h = await startHost(hostKind);

      // 3 MiB deterministic pseudo-random payload transferred in 64 KiB chunks.
      const size = 3 * 1024 * 1024 + 137;
      const payload = new Uint8Array(size);
      for (let i = 0; i < size; i++) payload[i] = (i * 73 + (i >>> 8)) & 0xff;
      const expectedSha = sha256Hex(payload);

      // Case 1: Direction 1 (device PUT -> consumer GET), GET arrives BEFORE PUT, mixed-case streamId preserved.
      const sid1 = "Pull_CasePreserved_01";
      const get1Promise = fetch(
        `${h.base}/api/v1/sender/devices/${h.id.toUpperCase()}/streams/${sid1}`,
        {
          headers: { Authorization: `Bearer ${secret}` },
        },
      );
      await new Promise((r) => setTimeout(r, 25));
      const put1Promise = fetch(
        `${h.base}/devices/${h.id}/streams/${sid1}`,
        {
          method: "PUT",
          headers: {
            "x-api-key": h.key,
            "Content-Type": "application/octet-stream",
            "Content-Length": String(payload.byteLength),
          },
          body: chunkedStream(payload, 65536),
          duplex: "half",
        } as RequestInit,
      );

      const get1Res = await get1Promise;
      expect(get1Res.status).toBe(200);
      expect(get1Res.headers.get("content-type")).toBe(
        "application/octet-stream",
      );
      const [received1, put1Res] = await Promise.all([
        drainStream(get1Res),
        put1Promise,
      ]);
      expect(received1).toEqual({ bytes: size, sha256: expectedSha });
      expect(put1Res.status).toBe(200);
      expect(await put1Res.json()).toEqual({
        data: { streamId: sid1, bytes: size },
      });

      // Case 2: Direction 2 (consumer PUT -> device GET), PUT arrives BEFORE GET, chunked without Content-Length.
      const sid2 = "Push_PutFirst_0002";
      const put2Promise = fetch(
        `${h.base}/devices/${h.id}/streams/${sid2}`,
        {
          method: "PUT",
          headers: {
            "x-server-secret": secret,
            "Content-Type": "application/octet-stream",
          },
          body: chunkedStream(payload, 49152),
          duplex: "half",
        } as RequestInit,
      );
      await new Promise((r) => setTimeout(r, 25));
      const get2Res = await fetch(
        `${h.base}/devices/${h.id}/streams/${sid2}`,
        {
          headers: { "x-api-key": h.key },
        },
      );
      expect(get2Res.status).toBe(200);
      const [received2, put2Res] = await Promise.all([
        drainStream(get2Res),
        put2Promise,
      ]);
      expect(received2).toEqual({ bytes: size, sha256: expectedSha });
      expect(put2Res.status).toBe(200);
      expect(await put2Res.json()).toEqual({
        data: { streamId: sid2, bytes: size },
      });

      // Case 3: 0-byte empty file transfer works cleanly.
      const sidEmpty = makeStreamId("empty");
      const [putEmptyRes, getEmptyRes] = await Promise.all([
        fetch(`${h.base}/devices/${h.id}/streams/${sidEmpty}`, {
          method: "PUT",
          headers: {
            "x-server-secret": secret,
            "Content-Type": "application/octet-stream",
            "Content-Length": "0",
          },
          body: new Uint8Array(0),
        }),
        fetch(`${h.base}/devices/${h.id}/streams/${sidEmpty}`, {
          headers: { "x-api-key": h.key },
        }),
      ]);
      expect(getEmptyRes.status).toBe(200);
      expect((await getEmptyRes.arrayBuffer()).byteLength).toBe(0);
      expect(putEmptyRes.status).toBe(200);
      expect(await putEmptyRes.json()).toEqual({
        data: { streamId: sidEmpty, bytes: 0 },
      });
    });

    test("enforces auth, data grant, streamId format, method/role conflicts (409), and single-use streamId burn", async () => {
      const h = await startHost(hostKind);

      // Invalid streamId (<16 chars, >64 chars, invalid characters) -> 400.
      for (const badId of ["short_123456789", "a".repeat(65), "bad.dot.123456789"]) {
        const res = await fetch(`${h.base}/devices/${h.id}/streams/${badId}`, {
          headers: { "x-server-secret": secret },
        });
        expect(res.status).toBe(400);
      }

      // Invalid deviceId -> 400; unsupported HTTP method -> 405.
      expect(
        (
          await fetch(`${h.base}/devices/not-a-uuid/streams/${makeStreamId()}`, {
            headers: { "x-server-secret": secret },
          })
        ).status,
      ).toBe(400);
      expect(
        (
          await fetch(`${h.base}/devices/${h.id}/streams/${makeStreamId()}`, {
            method: "POST",
            headers: { "x-server-secret": secret },
          })
        ).status,
      ).toBe(405);

      // Missing/wrong credentials -> 403.
      expect(
        (await fetch(`${h.base}/devices/${h.id}/streams/${makeStreamId()}`)).status,
      ).toBe(403);
      expect(
        (
          await fetch(`${h.base}/devices/${h.id}/streams/${makeStreamId()}`, {
            headers: { "x-api-key": "sk_wrong" },
          })
        ).status,
      ).toBe(403);

      // Missing "data" grant -> 403.
      await h.gateway.control.grant(h.id, ["sms"]);
      expect(
        (
          await fetch(`${h.base}/devices/${h.id}/streams/${makeStreamId()}`, {
            headers: { "x-server-secret": secret },
          })
        ).status,
      ).toBe(403);
      await h.gateway.control.grant(h.id, ["sms", "data"]);

      // Role & method conflict tests while a consumer GET is waiting:
      // 1) GET + GET (even from device!) -> 409
      // 2) consumer GET + consumer PUT (same role!) -> 409
      // Neither 409 disturbs the waiting consumer GET, which then pairs with device PUT!
      const sid = makeStreamId("conflict");
      const waitingGet = fetch(`${h.base}/devices/${h.id}/streams/${sid}`, {
        headers: { "x-server-secret": secret },
      });
      await new Promise((r) => setTimeout(r, 25));

      const dupGet = await fetch(`${h.base}/devices/${h.id}/streams/${sid}`, {
        headers: { "x-api-key": h.key },
      });
      expect(dupGet.status).toBe(409);

      const sameRolePut = await fetch(
        `${h.base}/devices/${h.id}/streams/${sid}`,
        {
          method: "PUT",
          headers: {
            "x-server-secret": secret,
            "Content-Type": "application/octet-stream",
          },
          body: new Uint8Array([1, 2, 3]),
        },
      );
      expect(sameRolePut.status).toBe(409);

      // Also test PUT + PUT and device + device in opposite direction.
      const sidPut = makeStreamId("putconflict");
      const putAc = new AbortController();
      const waitingPut = fetch(`${h.base}/devices/${h.id}/streams/${sidPut}`, {
        method: "PUT",
        headers: {
          "x-api-key": h.key,
          "Content-Type": "application/octet-stream",
        },
        body: new Uint8Array([9, 8, 7]),
        signal: putAc.signal,
      });
      await new Promise((r) => setTimeout(r, 25));

      const dupPut = await fetch(
        `${h.base}/devices/${h.id}/streams/${sidPut}`,
        {
          method: "PUT",
          headers: {
            "x-server-secret": secret,
            "Content-Type": "application/octet-stream",
          },
          body: new Uint8Array([4, 5, 6]),
        },
      );
      expect(dupPut.status).toBe(409);

      const sameDeviceGet = await fetch(
        `${h.base}/devices/${h.id}/streams/${sidPut}`,
        {
          headers: { "x-api-key": h.key },
        },
      );
      expect(sameDeviceGet.status).toBe(409);
      putAc.abort();
      await waitingPut.catch(() => {});

      // Legitimate device PUT completes the original waitingGet!
      const validPut = await fetch(`${h.base}/devices/${h.id}/streams/${sid}`, {
        method: "PUT",
        headers: {
          "x-api-key": h.key,
          "Content-Type": "application/octet-stream",
        },
        body: new Uint8Array([10, 20, 30, 40]),
      });
      const completedGet = await waitingGet;
      expect(completedGet.status).toBe(200);
      expect(new Uint8Array(await completedGet.arrayBuffer())).toEqual(
        new Uint8Array([10, 20, 30, 40]),
      );
      expect(validPut.status).toBe(200);

      // Reusing the burned streamId after completion returns 409 for both GET and PUT!
      expect(
        (
          await fetch(`${h.base}/devices/${h.id}/streams/${sid}`, {
            headers: { "x-server-secret": secret },
          })
        ).status,
      ).toBe(409);
      expect(
        (
          await fetch(`${h.base}/devices/${h.id}/streams/${sid}`, {
            method: "PUT",
            headers: {
              "x-api-key": h.key,
              "Content-Type": "application/octet-stream",
            },
            body: new Uint8Array([1]),
          })
        ).status,
      ).toBe(409);
    });

    test("enforces 512 MiB Content-Length 413 rejection, live byte-counter cap, 4-stream per-device limit, and rendezvous timeout", async () => {
      // 1. Default 512 MiB Content-Length check rejects 536_870_913 upfront with 413.
      const h512 = await startHost(hostKind);
      const overHeaderRes = await new Promise<{ status: number; body: string }>(
        (resolve) => {
          const sock = net.connect(h512.port, "127.0.0.1", () => {
            sock.write(
              `PUT /devices/${h512.id}/streams/${makeStreamId("over512")} HTTP/1.1\r\n` +
                `Host: 127.0.0.1:${h512.port}\r\n` +
                `x-server-secret: ${secret}\r\n` +
                `Content-Type: application/octet-stream\r\n` +
                `Content-Length: ${MAX_STREAM_BYTES + 1}\r\n` +
                `Connection: close\r\n\r\n`,
            );
          });
          const chunks: Buffer[] = [];
          sock.on("data", (d) => chunks.push(Buffer.from(d)));
          sock.on("close", () => {
            const raw = Buffer.concat(chunks).toString("utf8");
            const status = Number(raw.match(/^HTTP\/1\.1 (\d{3})/)?.[1] ?? 0);
            resolve({ status, body: raw });
          });
        },
      );
      expect(overHeaderRes.status).toBe(413);

      // 2. Live chunked byte-counter cap (without Content-Length) aborts PUT with 413 AND errors GET stream!
      const hCap = await startHost(hostKind, {
        maxStreamBytes: 128 * 1024,
        streamRendezvousTimeoutMs: 150,
      });
      const sidCap = makeStreamId("livecap");
      const getCapPromise = fetch(
        `${hCap.base}/devices/${hCap.id}/streams/${sidCap}`,
        { headers: { "x-api-key": hCap.key } },
      );
      await new Promise((r) => setTimeout(r, 20));
      const putCapPromise = fetch(
        `${hCap.base}/devices/${hCap.id}/streams/${sidCap}`,
        {
          method: "PUT",
          headers: {
            "x-server-secret": secret,
            "Content-Type": "application/octet-stream",
            Connection: "close",
          },
          body: chunkedStream(new Uint8Array(256 * 1024).fill(0x3c), 32768, 5),
          duplex: "half",
        } as RequestInit,
      );

      const getCapRes = await getCapPromise;
      expect(getCapRes.status).toBe(200);
      await expect(drainStream(getCapRes)).rejects.toThrow();
      const putCapRes = await putCapPromise;
      expect(putCapRes.status).toBe(413);

      // 3. Per-device 4-stream concurrency cap: 4 waiting streams accepted, 5th returns 429, freeing once aborted.
      const hSlots = await startHost(hostKind, {
        streamRendezvousTimeoutMs: 5000,
      });
      const controllers = Array.from({ length: 4 }, () => new AbortController());
      const waitingFour = controllers.map((ac, idx) =>
        fetch(
          `${hSlots.base}/devices/${hSlots.id}/streams/${makeStreamId(`slot${idx}`)}`,
          {
            headers: { "x-server-secret": secret },
            signal: ac.signal,
          },
        ),
      );
      await new Promise((r) => setTimeout(r, 30));

      const fifth = await fetch(
        `${hSlots.base}/devices/${hSlots.id}/streams/${makeStreamId("slot4")}`,
        { headers: { "x-server-secret": secret } },
      );
      expect(fifth.status).toBe(429);

      controllers[0]!.abort();
      await waitingFour[0]!.catch(() => {});
      await new Promise((r) => setTimeout(r, 20));

      // Now a 4th slot is free again; verify a new waiting stream is accepted (not 429) and then clean up.
      const fourthAgainAc = new AbortController();
      let fourthStatus = 0;
      const fourthAgain = fetch(
        `${hSlots.base}/devices/${hSlots.id}/streams/${makeStreamId("slot_reopen")}`,
        { headers: { "x-server-secret": secret }, signal: fourthAgainAc.signal },
      ).then((r) => {
        fourthStatus = r.status;
        return r;
      });
      await new Promise((r) => setTimeout(r, 30));
      expect(fourthStatus).toBe(0); // Still waiting for rendezvous, not rejected with 429!
      fourthAgainAc.abort();
      for (const ac of controllers.slice(1)) ac.abort();
      await Promise.allSettled([...waitingFour, fourthAgain]);

      // 4. Rendezvous timeout (150 ms) returns 408 for both orphan GET and orphan PUT.

      const orphanGet = await fetch(
        `${hCap.base}/devices/${hCap.id}/streams/${makeStreamId("orphan_get")}`,
        { headers: { "x-server-secret": secret } },
      );
      expect(orphanGet.status).toBe(408);

      const orphanPut = await fetch(
        `${hCap.base}/devices/${hCap.id}/streams/${makeStreamId("orphan_put")}`,
        {
          method: "PUT",
          headers: {
            "x-api-key": hCap.key,
            "Content-Type": "application/octet-stream",
          },
          body: new Uint8Array([1, 2, 3]),
        },
      );
      expect(orphanPut.status).toBe(408);
    });

    test("propagates mid-stream PUT truncation to GET reader, mid-stream GET abort to PUT (502), and mid-stream data grant revocation", async () => {
      const h = await startHost(hostKind);

      // 1. Mid-stream PUT abort (incomplete chunked TCP upload destroyed mid-stream) -> GET reader MUST throw!
      const sidTrunc = makeStreamId("trunc");
      const getTruncPromise = fetch(
        `${h.base}/devices/${h.id}/streams/${sidTrunc}`,
        { headers: { "x-server-secret": secret } },
      );
      await new Promise((r) => setTimeout(r, 25));

      await new Promise<void>((resolve) => {
        const sock = net.connect(h.port, "127.0.0.1", () => {
          sock.write(
            `PUT /devices/${h.id}/streams/${sidTrunc} HTTP/1.1\r\n` +
              `Host: 127.0.0.1:${h.port}\r\n` +
              `x-api-key: ${h.key}\r\n` +
              `Content-Type: application/octet-stream\r\n` +
              `Transfer-Encoding: chunked\r\n\r\n` +
              `10\r\n0123456789abcdef\r\n`,
          );
          setTimeout(() => {
            sock.destroy();
            resolve();
          }, 40);
        });
      });

      const getTruncRes = await getTruncPromise;
      expect(getTruncRes.status).toBe(200);
      await expect(drainStream(getTruncRes)).rejects.toThrow();

      // 2. Mid-stream GET abort -> PUT MUST NOT get 200 OK (fails with 502!).
      const sidGetAbort = makeStreamId("getabort");
      const getAc = new AbortController();
      const getEarlyAbortPromise = fetch(
        `${h.base}/devices/${h.id}/streams/${sidGetAbort}`,
        {
          headers: { "x-api-key": h.key },
          signal: getAc.signal,
        },
      );
      await new Promise((r) => setTimeout(r, 20));

      // Slow 2 MiB stream so PUT is mid-flight when GET aborts after reading first chunk.
      const putMidAbortPromise = fetch(
        `${h.base}/devices/${h.id}/streams/${sidGetAbort}`,
        {
          method: "PUT",
          headers: {
            "x-server-secret": secret,
            "Content-Type": "application/octet-stream",
            Connection: "close",
          },
          body: chunkedStream(new Uint8Array(2 * 1024 * 1024).fill(0x7a), 32768, 25),
          duplex: "half",
        } as RequestInit,
      );

      const getEarlyRes = await getEarlyAbortPromise;
      const reader = getEarlyRes.body!.getReader();
      const first = await reader.read();
      expect(first.done).toBe(false);
      getAc.abort();
      await reader.cancel().catch(() => {});

      const putMidAbortRes = await putMidAbortPromise;
      expect(putMidAbortRes.status).toBe(502);

      // 3. Mid-stream "data" scope revocation immediately tears down active transfer (PUT gets 403, GET throws!).
      const sidRevoke = makeStreamId("revoke");
      const getRevokePromise = fetch(
        `${h.base}/devices/${h.id}/streams/${sidRevoke}`,
        { headers: { "x-server-secret": secret } },
      );
      await new Promise((r) => setTimeout(r, 20));

      const putRevokePromise = fetch(
        `${h.base}/devices/${h.id}/streams/${sidRevoke}`,
        {
          method: "PUT",
          headers: {
            "x-api-key": h.key,
            "Content-Type": "application/octet-stream",
            Connection: "close",
          },
          body: chunkedStream(new Uint8Array(2 * 1024 * 1024).fill(0x22), 32768, 30),
          duplex: "half",
        } as RequestInit,
      );

      const getRevokeRes = await getRevokePromise;
      expect(getRevokeRes.status).toBe(200);
      const revReader = getRevokeRes.body!.getReader();
      const revChunk1 = await revReader.read();
      expect(revChunk1.done).toBe(false);

      // Revoke "data" scope mid-transfer!
      await h.gateway.control.grant(h.id, ["sms"]);

      await expect(
        (async () => {
          while (true) {
            const next = await revReader.read();
            if (next.done) return;
          }
        })(),
      ).rejects.toThrow();

      const putRevokeRes = await putRevokePromise;
      expect(putRevokeRes.status).toBe(403);
    });
  });
}

test("in-process Gateway.handle enforces true pull-driven backpressure (holds at most 1 chunk in transit)", async () => {
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  cleanup.push(() => gateway.stop());
  await gateway.control.grant(f.id, ["data"]);

  const sid = makeStreamId("backpressure");
  let producedChunks = 0;
  const totalChunks = 8;
  const source = new ReadableStream<Uint8Array>(
    {
      pull(controller) {
        if (producedChunks >= totalChunks) {
          controller.close();
          return;
        }
        producedChunks++;
        controller.enqueue(new Uint8Array(65536).fill(producedChunks));
      },
    },
    { highWaterMark: 0 },
  );

  let putResolved = false;
  const putPromise = gateway
    .handle(
      new Request(`http://gw.local/devices/${f.id}/streams/${sid}`, {
        method: "PUT",
        headers: {
          "x-server-secret": secret,
          "Content-Type": "application/octet-stream",
        },
        body: source,
        duplex: "half",
      } as RequestInit),
    )
    .then((res) => {
      putResolved = true;
      return res;
    });

  // Before GET attaches, 0 chunks have been pulled into gateway RAM!
  await new Promise((r) => setTimeout(r, 20));
  expect(producedChunks).toBe(0);

  const getRes = await gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sid}`, {
      headers: { "x-api-key": f.key },
    }),
  );
  expect(getRes.status).toBe(200);
  // Still 0 chunks pulled until GET reader calls read()!
  expect(producedChunks).toBe(0);

  const reader = getRes.body!.getReader();
  for (let i = 1; i <= totalChunks; i++) {
    const { done, value } = await reader.read();
    expect(done).toBe(false);
    expect(value![0]).toBe(i);
    expect(producedChunks).toBe(i);
    expect(putResolved).toBe(false);
  }

  // Final read reaches EOF and only NOW resolves PUT 200 OK!
  const end = await reader.read();
  expect(end.done).toBe(true);
  const putRes = await putPromise;
  expect(putResolved).toBe(true);
  expect(putRes.status).toBe(200);
  expect(await putRes.json()).toEqual({
    data: { streamId: sid, bytes: totalChunks * 65536 },
  });
});

test("device disablement, gateway.stop(), and Content-Length under-run abort active/waiting streams cleanly", async () => {
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  cleanup.push(() => gateway.stop());
  await gateway.control.grant(f.id, ["data"]);

  // 1. Content-Length under-run (declares 100 bytes, closes stream after 20 bytes) -> PUT gets 400 and GET stream errors!
  const sidUnderrun = makeStreamId("underrun");
  const getUnderPromise = gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidUnderrun}`, {
      headers: { "x-server-secret": secret },
    }),
  );
  const putUnderPromise = gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidUnderrun}`, {
      method: "PUT",
      headers: {
        "x-api-key": f.key,
        "Content-Type": "application/octet-stream",
        "Content-Length": "100",
      },
      body: chunkedStream(new Uint8Array(20).fill(1), 10),
      duplex: "half",
    } as RequestInit),
  );
  const getUnderRes = await getUnderPromise;
  await expect(drainStream(getUnderRes)).rejects.toThrow("truncated");
  expect((await putUnderPromise).status).toBe(400);

  // 2. Disabling device tears down waiting stream with 403.
  const sidDisable = makeStreamId("disable");
  const waitingOnDisable = gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidDisable}`, {
      headers: { "x-server-secret": secret },
    }),
  );
  await new Promise((r) => setTimeout(r, 15));
  await gateway.sender.updateDevice(f.id, { enabled: false });
  expect((await waitingOnDisable).status).toBe(403);

  // 3. gateway.stop() tears down both already-waiting streams AND in-flight auth races with 503.
  const f2 = devicesFixture();
  const gw2 = createGateway({
    stores: { devices: f2.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  await gw2.control.grant(f2.id, ["data"]);
  const sidStopWaiting = makeStreamId("gwstop_wait");
  const waitingOnStop = gw2.handle(
    new Request(`http://gw.local/devices/${f2.id}/streams/${sidStopWaiting}`, {
      headers: { "x-server-secret": secret },
    }),
  );
  await new Promise((r) => setTimeout(r, 15));
  const sidStopRace = makeStreamId("gwstop_race");
  const racingOnStop = gw2.handle(
    new Request(`http://gw.local/devices/${f2.id}/streams/${sidStopRace}`, {
      headers: { "x-server-secret": secret },
    }),
  );
  gw2.stop();
  expect((await waitingOnStop).status).toBe(503);
  expect((await racingOnStop).status).toBe(503);
});

for (const hostKind of ["bun", "node"] as const) {
  test(`warm HTTP/1.1 keep-alive GET /streams/ errors cleanly on 64 KiB mid-stream PUT abort without splicing 409 JSON [${hostKind} host]`, async () => {
    const h = await startHost(hostKind);

    for (const clientMode of ["isolated", "warm-pooled"] as const) {
      // Warm up the HTTP/1.1 keep-alive socket pool before EVERY stream attempt with both GET and POST!
      const warmGet = await fetch(`${h.base}/health`);
      expect(warmGet.status).toBe(200);
      await warmGet.text();

      const warmPost = await fetch(`${h.base}/devices/${h.id}/commands`, {
        method: "POST",
        headers: {
          "x-server-secret": secret,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          type: "data.clipboard.get",
          params: {},
          idempotencyKey: `warm-pool-${hostKind}-${clientMode}`,
        }),
      });
      expect(warmPost.status).toBe(202);
      await warmPost.text();

      const sid = makeStreamId(
        clientMode === "isolated" ? "warm_isolated" : "warm_pooled",
      );
      const getInit: RequestInit =
        clientMode === "isolated"
          ? {
              keepalive: false,
              headers: { "x-server-secret": secret, Connection: "close" },
            }
          : {
              headers: { "x-server-secret": secret },
            };

      const getPromise = fetch(
        `${h.base}/devices/${h.id}/streams/${sid}`,
        getInit,
      );
      await new Promise((r) => setTimeout(r, 25));

      // PUT streams exactly 64 KiB and then aborts mid-stream over raw TCP.
      await new Promise<void>((resolve) => {
        const chunk64k = Buffer.alloc(65536, 0x5a);
        const sock = net.connect(h.port, "127.0.0.1", () => {
          sock.write(
            `PUT /devices/${h.id}/streams/${sid} HTTP/1.1\r\n` +
              `Host: 127.0.0.1:${h.port}\r\n` +
              `x-api-key: ${h.key}\r\n` +
              `Content-Type: application/octet-stream\r\n` +
              `Transfer-Encoding: chunked\r\n\r\n` +
              `${chunk64k.byteLength.toString(16)}\r\n`,
          );
          sock.write(chunk64k);
          sock.write("\r\n");
          setTimeout(() => {
            sock.destroy();
            resolve();
          }, 40);
        });
      });

      const chunks: Uint8Array[] = [];
      let streamError: unknown;
      try {
        const getRes = await getPromise;
        expect(getRes.status).toBe(200);
        expect(getRes.headers.get("connection")?.toLowerCase()).toBe("close");
        const reader = getRes.body!.getReader();
        try {
          while (true) {
            const { done, value } = await reader.read();
            if (done) break;
            chunks.push(value);
          }
        } finally {
          try {
            reader.releaseLock();
          } catch {
            // Ignore release lock error after stream abort.
          }
        }
      } catch (err) {
        streamError = err;
      }

      const received = Buffer.concat(chunks);
      expect(received.toString("utf8")).not.toContain("Stream id already used");
      expect(received.toString("utf8")).not.toContain('{"success":false');
      expect(streamError).toBeDefined();

      // Replaying the burned streamId immediately after failure (zero sleep!) returns 409 with Connection: close.
      const replayStart = Date.now();
      const replayConnectionHeader =
        clientMode === "isolated" ? "close" : "keep-alive, Close";
      const replayRes = await fetch(`${h.base}/devices/${h.id}/streams/${sid}`, {
        keepalive: false,
        headers: {
          "x-server-secret": secret,
          Connection: replayConnectionHeader,
        },
      });
      expect(Date.now() - replayStart).toBeLessThan(250);
      expect(replayRes.status).toBe(409);
      expect(replayRes.headers.get("connection")?.toLowerCase()).toBe("close");
      expect((await replayRes.json()) as { error: string }).toMatchObject({
        error: "Stream id already used",
      });
    }
  });

  test(`fixed-length GET closing TCP socket immediately upon byte N (OkHttp FixedLengthSource) completes PUT with 200 OK instead of false 502 [${hostKind} host]`, async () => {
    const h = await startHost(hostKind);

    const sendRawTcpFixedLengthPut = (
      streamId: string,
      data: Uint8Array,
      chunkBytes: number,
      closeDelayMs: number,
    ): Promise<{ status: number; body: any; finSentAt: number }> =>
      new Promise((resolve, reject) => {
        let finSentAt = 0;
        let settled = false;
        const resChunks: Buffer[] = [];
        const sock = net.connect(h.port, "127.0.0.1", () => {
          sock.write(
            `PUT /devices/${h.id}/streams/${streamId} HTTP/1.1\r\n` +
              `Host: 127.0.0.1:${h.port}\r\n` +
              `x-server-secret: ${secret}\r\n` +
              `Content-Type: application/octet-stream\r\n` +
              `Content-Length: ${data.byteLength}\r\n` +
              `Connection: close\r\n\r\n`,
          );
          void (async () => {
            try {
              for (let off = 0; off < data.byteLength; off += chunkBytes) {
                if (sock.destroyed) return;
                const end = Math.min(data.byteLength, off + chunkBytes);
                const slice = Buffer.from(
                  data.buffer,
                  data.byteOffset + off,
                  end - off,
                );
                if (!sock.write(slice)) {
                  await new Promise<void>((r) => sock.once("drain", r));
                }
                await new Promise((r) => setTimeout(r, 2));
              }
              await new Promise((r) => setTimeout(r, closeDelayMs));
              finSentAt = Date.now();
              if (!sock.destroyed) sock.end();
            } catch {
              // Socket closed by server response before delayed FIN.
            }
          })();
        });
        sock.on("data", (d) => resChunks.push(Buffer.from(d)));
        sock.on("error", (err) => {
          if (!settled) {
            settled = true;
            reject(err);
          }
        });
        sock.on("close", () => {
          if (settled) return;
          settled = true;
          const raw = Buffer.concat(resChunks).toString("utf8");
          const idx = raw.indexOf("\r\n\r\n");
          const status = Number(raw.match(/^HTTP\/1\.1 (\d{3})/)?.[1] ?? 0);
          const bodyStr = idx === -1 ? "" : raw.slice(idx + 4).trim();
          let parsed: any;
          try {
            parsed = bodyStr ? JSON.parse(bodyStr) : undefined;
          } catch {
            parsed = bodyStr;
          }
          resolve({ status, body: parsed, finSentAt });
        });
      });

    const readFixedLengthRawTcp = (
      streamId: string,
      stopAfterBytes: number,
      includeConnectionClose = true,
    ): Promise<{ status: number; headersRaw: string; body: Buffer }> =>
      new Promise((resolve, reject) => {
        let headerEnd = -1;
        let headersRaw = "";
        let status = 0;
        let isChunked = false;
        const rawChunks: Buffer[] = [];
        let totalRawLen = 0;
        let settled = false;

        const decodeAvailablePayload = (rawBody: Buffer): Buffer => {
          if (!isChunked) return rawBody;
          const out: Buffer[] = [];
          let pos = 0;
          while (pos < rawBody.byteLength) {
            const lineEnd = rawBody.indexOf("\r\n", pos);
            if (lineEnd === -1) break;
            const sizeHex = rawBody
              .subarray(pos, lineEnd)
              .toString("ascii")
              .split(";")[0]!
              .trim();
            const chunkSize = Number.parseInt(sizeHex, 16);
            if (!Number.isFinite(chunkSize) || chunkSize < 0) break;
            if (chunkSize === 0) break;
            const chunkStart = lineEnd + 2;
            const available = Math.min(
              chunkSize,
              rawBody.byteLength - chunkStart,
            );
            if (available > 0) {
              out.push(rawBody.subarray(chunkStart, chunkStart + available));
            }
            if (rawBody.byteLength < chunkStart + chunkSize + 2) break;
            pos = chunkStart + chunkSize + 2;
          }
          return Buffer.concat(out);
        };

        const finish = (bodyBuf: Buffer) => {
          if (settled) return;
          settled = true;
          sock.destroy();
          resolve({ status, headersRaw, body: bodyBuf });
        };

        const sock = net.connect(h.port, "127.0.0.1", () => {
          sock.write(
            `GET /devices/${h.id}/streams/${streamId} HTTP/1.1\r\n` +
              `Host: 127.0.0.1:${h.port}\r\n` +
              `x-api-key: ${h.key}\r\n` +
              (includeConnectionClose ? `Connection: close\r\n` : "") +
              `\r\n`,
          );
        });
        sock.on("data", (chunk) => {
          if (settled) return;
          const buf = Buffer.from(chunk);
          rawChunks.push(buf);
          totalRawLen += buf.byteLength;
          const combined = Buffer.concat(rawChunks, totalRawLen);
          if (headerEnd === -1) {
            const idx = combined.indexOf("\r\n\r\n");
            if (idx === -1) return;
            headerEnd = idx + 4;
            headersRaw = combined.subarray(0, idx).toString("utf8");
            status = Number(
              headersRaw.match(/^HTTP\/1\.1 (\d{3})/)?.[1] ?? 0,
            );
            isChunked = /transfer-encoding:\s*chunked/i.test(headersRaw);
          }
          const decoded = decodeAvailablePayload(combined.subarray(headerEnd));
          if (decoded.byteLength >= stopAfterBytes) {
            // Immediately close TCP socket upon receiving byte N, just like OkHttp FixedLengthSource!
            finish(decoded.subarray(0, stopAfterBytes));
          }
        });
        sock.on("error", (err) => {
          if (!settled) {
            settled = true;
            reject(err);
          }
        });
        sock.on("close", () => {
          if (!settled) {
            const combined = Buffer.concat(rawChunks, totalRawLen);
            const decoded =
              headerEnd === -1
                ? Buffer.alloc(0)
                : decodeAvailablePayload(combined.subarray(headerEnd));
            finish(decoded);
          }
        });
      });

    // 1. N = 131_125 bytes streamed in 32 KiB chunks with Content-Length: N and a 50 ms delay before PUT closes its socket/stream.
    const size = 128 * 1024 + 53;
    const payload = new Uint8Array(size);
    for (let i = 0; i < size; i++) payload[i] = (i * 97 + 19) & 0xff;
    const expectedSha = sha256Hex(payload);

    const sidOk = makeStreamId("okhttp_fixed");
    const putPromise = sendRawTcpFixedLengthPut(sidOk, payload, 32768, 50);

    await new Promise((r) => setTimeout(r, 15));
    const tcpGet = await readFixedLengthRawTcp(sidOk, size);
    expect(tcpGet.status).toBe(200);
    if (hostKind === "node") {
      expect(tcpGet.headersRaw.toLowerCase()).toContain(
        `content-length: ${size}`,
      );
    }
    expect(tcpGet.body.byteLength).toBe(size);
    expect(sha256Hex(tcpGet.body)).toBe(expectedSha);

    const putRes = await putPromise;
    expect(putRes.status).toBe(200);
    expect(putRes.body).toEqual({
      data: { streamId: sidOk, bytes: size },
    });

    // 2. Content-Length: 0 where GET closes socket immediately upon reading 200 OK headers while PUT delays 50 ms before closing.
    const sidZero = makeStreamId("okhttp_zero");
    const putZeroPromise = sendRawTcpFixedLengthPut(
      sidZero,
      new Uint8Array(0),
      1024,
      50,
    );
    await new Promise((r) => setTimeout(r, 15));
    const tcpZero = await readFixedLengthRawTcp(sidZero, 0);
    expect(tcpZero.status).toBe(200);
    const putZeroRes = await putZeroPromise;
    expect(putZeroRes.status).toBe(200);
    expect(putZeroRes.body).toEqual({
      data: { streamId: sidZero, bytes: 0 },
    });

    // 3. Genuine early reader disconnect (< N bytes read) STILL fails PUT with 502 and does NOT record recentAbortedGets!
    const sidEarly = makeStreamId("okhttp_early");
    const putEarlyPromise = sendRawTcpFixedLengthPut(
      sidEarly,
      payload,
      16384,
      50,
    );
    await new Promise((r) => setTimeout(r, 15));
    // Raw TCP GET WITHOUT Connection: close reads only 16 KiB of 128+ KiB and destroys socket.
    await readFixedLengthRawTcp(sidEarly, 16384, false);
    const putEarlyRes = await putEarlyPromise;
    expect(putEarlyRes.status).toBe(502);

    // Because the reader initiated the disconnect, recentAbortedGets was NOT set: even a non-Connection:close GET replay immediately gets 409!
    const immediateReplay = await fetch(
      `${h.base}/devices/${h.id}/streams/${sidEarly}`,
      { headers: { "x-api-key": h.key } },
    );
    expect(immediateReplay.status).toBe(409);
    await immediateReplay.text();
  });
}

test("in-process fixed-length reader cancel after byte N drains delayed 50 ms PUT EOF (200 OK), rejects extra bytes (400), and rejects PUT errors (502)", async () => {
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  cleanup.push(() => gateway.stop());
  await gateway.control.grant(f.id, ["data"]);

  // 0. PUT declares Content-Length: 8, sends 8 bytes, delays 50 ms before controller.close(), while GET cancels immediately upon byte 8 -> 200 OK!
  const sidDelayedOk = makeStreamId("eof_delayed_ok");
  let step0 = 0;
  let putStreamClosed = false;
  const delayedOkBody = new ReadableStream<Uint8Array>(
    {
      async pull(controller) {
        if (step0 === 0) {
          step0 = 1;
          controller.enqueue(new Uint8Array(8).fill(0x55));
          return;
        }
        await new Promise((r) => setTimeout(r, 50));
        putStreamClosed = true;
        controller.close();
      },
    },
    { highWaterMark: 0 },
  );
  const getAbortController = new AbortController();
  const putDelayedOk = gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidDelayedOk}`, {
      method: "PUT",
      headers: {
        "x-server-secret": secret,
        "Content-Type": "application/octet-stream",
        "Content-Length": "8",
      },
      body: delayedOkBody,
      duplex: "half",
    } as RequestInit),
  );
  const getDelayedOk = await gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidDelayedOk}`, {
      headers: { "x-api-key": f.key },
      signal: getAbortController.signal,
    }),
  );
  const r0 = getDelayedOk.body!.getReader();
  const c0 = await r0.read();
  expect(c0.value?.byteLength).toBe(8);
  expect(putStreamClosed).toBe(false);
  getAbortController.abort();
  await r0.cancel();
  const putDelayedOkRes = await putDelayedOk;
  expect(putStreamClosed).toBe(true);
  expect(putDelayedOkRes.status).toBe(200);
  expect(await putDelayedOkRes.json()).toEqual({
    data: { streamId: sidDelayedOk, bytes: 8 },
  });

  // 1. PUT declares Content-Length: 8, sends 8 bytes, GET cancels after reading 8 bytes, then PUT sends 1 extra byte -> 400!
  const sidOverflow = makeStreamId("eof_overflow");
  let step1 = 0;
  const overflowBody = new ReadableStream<Uint8Array>(
    {
      async pull(controller) {
        if (step1 === 0) {
          step1 = 1;
          controller.enqueue(new Uint8Array(8).fill(0x11));
          return;
        }
        await new Promise((r) => setTimeout(r, 40));
        controller.enqueue(new Uint8Array([0x22]));
        controller.close();
      },
    },
    { highWaterMark: 0 },
  );
  const putOverflow = gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidOverflow}`, {
      method: "PUT",
      headers: {
        "x-server-secret": secret,
        "Content-Type": "application/octet-stream",
        "Content-Length": "8",
      },
      body: overflowBody,
      duplex: "half",
    } as RequestInit),
  );
  const getOverflow = await gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidOverflow}`, {
      headers: { "x-api-key": f.key },
    }),
  );
  const r1 = getOverflow.body!.getReader();
  const c1 = await r1.read();
  expect(c1.value?.byteLength).toBe(8);
  await r1.cancel();
  const putOverflowRes = await putOverflow;
  expect(putOverflowRes.status).toBe(400);

  // 2. PUT declares Content-Length: 8, sends 8 bytes, GET cancels after reading 8 bytes, then PUT stream errors -> 502!
  const sidPutErr = makeStreamId("eof_puterr");
  let step2 = 0;
  const erroringBody = new ReadableStream<Uint8Array>(
    {
      async pull(controller) {
        if (step2 === 0) {
          step2 = 1;
          controller.enqueue(new Uint8Array(8).fill(0x33));
          return;
        }
        await new Promise((r) => setTimeout(r, 40));
        controller.error(new Error("Upstream disk read failed"));
      },
    },
    { highWaterMark: 0 },
  );
  const putErrPromise = gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidPutErr}`, {
      method: "PUT",
      headers: {
        "x-server-secret": secret,
        "Content-Type": "application/octet-stream",
        "Content-Length": "8",
      },
      body: erroringBody,
      duplex: "half",
    } as RequestInit),
  );
  const getErr = await gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidPutErr}`, {
      headers: { "x-api-key": f.key },
    }),
  );
  const r2 = getErr.body!.getReader();
  const c2 = await r2.read();
  expect(c2.value?.byteLength).toBe(8);
  await r2.cancel();
  const putErrRes = await putErrPromise;
  expect(putErrRes.status).toBe(502);
});

test("Node host rejects oversized Content-Length: 536870912 on POST /devices immediately with 413 and survives immediate client socket reset without ECONNRESET crash", async () => {
  const h = await startHost("node");

  // 1. In-process Node http.Server: Content-Length: 536870912 on POST /devices returns 413 in <250ms and survives immediate TCP reset.
  const startedAt = Date.now();
  const outcome = await new Promise<{ status: number; raw: string }>(
    (resolve, reject) => {
      let settled = false;
      const buf: Buffer[] = [];
      const sock = net.connect(h.port, "127.0.0.1", () => {
        sock.write(
          `POST /devices HTTP/1.1\r\n` +
            `Host: 127.0.0.1:${h.port}\r\n` +
            `Content-Type: application/json\r\n` +
            `Content-Length: ${MAX_STREAM_BYTES}\r\n\r\n` +
            `{"fcmToken":"partial`,
        );
      });
      sock.on("data", (chunk) => {
        buf.push(Buffer.from(chunk));
        const raw = Buffer.concat(buf).toString("utf8");
        if (!settled && raw.includes("\r\n\r\n")) {
          settled = true;
          const status = Number(raw.match(/^HTTP\/1\.1 (\d{3})/)?.[1] ?? 0);
          (sock as net.Socket & { resetAndDestroy?: () => void }).resetAndDestroy?.() ??
            sock.destroy();
          resolve({ status, raw });
        }
      });
      sock.on("error", (err) => {
        if (!settled) {
          settled = true;
          reject(err);
        }
      });
      sock.on("close", () => {
        if (!settled) {
          settled = true;
          const raw = Buffer.concat(buf).toString("utf8");
          const status = Number(raw.match(/^HTTP\/1\.1 (\d{3})/)?.[1] ?? 0);
          resolve({ status, raw });
        }
      });
    },
  );
  expect(Date.now() - startedAt).toBeLessThan(250);
  expect(outcome.status).toBe(413);
  expect(outcome.raw.toLowerCase()).toContain("connection: close");

  // Server remains healthy immediately after the aborted 512 MiB upload.
  const health = await fetch(`${h.base}/health`);
  expect(health.status).toBe(200);

  // 2. Real Node.js v24 subprocess executing dist/src/hosts/node.js: zero uncaught ECONNRESET and instant 413!
  const sdkRoot = fileURLToPath(new URL("..", import.meta.url));
  const nodeScript = `
    import { createServer } from "node:http";
    import net from "node:net";
    import { createGateway, hashApiKey, MAX_STREAM_BYTES } from "./dist/src/index.js";
    import { nodeListener } from "./dist/src/hosts/node.js";

    let uncaught = null;
    process.on("uncaughtException", (e) => { uncaught = e; });
    process.on("unhandledRejection", (e) => { uncaught = e; });

    const id = crypto.randomUUID();
    const row = { id, enabled: true, fcmToken: "", apiKeyHash: hashApiKey("sk_node24") };
    const devices = {
      getById: async (k) => (k === id ? row : null),
      getByApiKeyHash: async (h) => (h === row.apiKeyHash ? row : null),
      create: async (inp) => ({ ...inp, id: crypto.randomUUID(), createdAt: new Date(), updatedAt: new Date() }),
      list: async () => [row],
      update: async (_k, inp) => Object.assign(row, inp),
      incrementSentCount: async () => {},
      incrementReceivedCount: async () => {},
      totals: async () => ({ totalSent: 0, totalReceived: 0, totalDevices: 1 }),
    };
    const data = new Map();
    const state = {
      transact: async (k, fn) => { const s = structuredClone(data.get(k) ?? {}); const v = fn(s); data.set(k, s); return structuredClone(v); },
      read: async (k, fn) => structuredClone(fn(structuredClone(data.get(k) ?? {}))),
    };
    const gw = createGateway({
      stores: { devices },
      state,
      serverSecret: "node24-sec",
      fcm: { projectId: "t", clientEmail: "t", privateKey: "t" },
    });
    const srv = createServer(nodeListener(gw));
    await new Promise((r) => srv.listen(0, "127.0.0.1", r));
    const port = srv.address().port;

    const t0 = Date.now();
    const status = await new Promise((resolve, reject) => {
      let done = false;
      const chunks = [];
      const sock = net.connect(port, "127.0.0.1", () => {
        sock.write(
          "POST /devices HTTP/1.1\\r\\n" +
          "Host: 127.0.0.1:" + port + "\\r\\n" +
          "Content-Type: application/json\\r\\n" +
          "Content-Length: " + MAX_STREAM_BYTES + "\\r\\n\\r\\n"
        );
        sock.write(Buffer.alloc(32768, 0x78));
      });
      sock.on("data", (d) => {
        chunks.push(d);
        const raw = Buffer.concat(chunks).toString("utf8");
        if (!done && raw.includes("\\r\\n\\r\\n")) {
          done = true;
          const code = Number(raw.match(/^HTTP\\/1\\.1 (\\d{3})/)?.[1] ?? 0);
          if (typeof sock.resetAndDestroy === "function") sock.resetAndDestroy();
          else sock.destroy();
          resolve(code);
        }
      });
      sock.on("error", (e) => { if (!done) { done = true; reject(e); } });
    });
    const elapsed = Date.now() - t0;

    // Also test oversized chunked body without Content-Length + immediate TCP RST.
    const chunkedStatus = await new Promise((resolve, reject) => {
      let done = false;
      const chunks = [];
      const sock = net.connect(port, "127.0.0.1", () => {
        sock.write(
          "POST /devices HTTP/1.1\\r\\n" +
          "Host: 127.0.0.1:" + port + "\\r\\n" +
          "x-server-secret: node24-sec\\r\\n" +
          "Content-Type: application/json\\r\\n" +
          "Transfer-Encoding: chunked\\r\\n\\r\\n" +
          "12000\\r\\n" + "a".repeat(0x12000) + "\\r\\n"
        );
      });
      sock.on("data", (d) => {
        chunks.push(d);
        const raw = Buffer.concat(chunks).toString("utf8");
        if (!done && raw.includes("\\r\\n\\r\\n")) {
          done = true;
          const code = Number(raw.match(/^HTTP\\/1\\.1 (\\d{3})/)?.[1] ?? 0);
          if (typeof sock.resetAndDestroy === "function") sock.resetAndDestroy();
          else sock.destroy();
          resolve(code);
        }
      });
      sock.on("error", (e) => { if (!done) { done = true; reject(e); } });
    });

    await new Promise((r) => setTimeout(r, 50));
    gw.stop();
    srv.closeAllConnections?.();
    await new Promise((r) => srv.close(r));
    if (uncaught) {
      console.error("UNCAUGHT:", uncaught);
      process.exit(1);
    }
    console.log(JSON.stringify({ status, chunkedStatus, elapsed }));
  `;
  const proc = spawnSync("node", ["--input-type=module", "-e", nodeScript], {
    cwd: sdkRoot,
    encoding: "utf8",
    timeout: 10_000,
  });
  expect(proc.status).toBe(0);
  const parsed = JSON.parse(proc.stdout.trim());
  expect(parsed.status).toBe(413);
  expect(parsed.chunkedStatus).toBe(413);
  expect(parsed.elapsed).toBeLessThan(300);
});

test("burnedStreams are partitioned per device so Device B burning 4,100 streams never evicts Device A's burned streamId", async () => {
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  cleanup.push(() => gateway.stop());

  const devB = await gateway.control.register(
    { fcmToken: "dev-b-token" },
    ["sms", "data"],
  );
  await gateway.control.grant(f.id, ["sms", "data"]);

  // Device A pairs and burns sidA.
  const sidA = "deviceA_burned_stream_0001";
  const putAPromise = gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidA}`, {
      method: "PUT",
      headers: {
        "x-api-key": f.key,
        "Content-Type": "application/octet-stream",
        "Content-Length": "4",
      },
      body: new Uint8Array([1, 2, 3, 4]),
    }),
  );
  const getA = await gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidA}`, {
      headers: { "x-server-secret": secret },
    }),
  );
  expect(getA.status).toBe(200);
  expect(new Uint8Array(await getA.arrayBuffer())).toEqual(
    new Uint8Array([1, 2, 3, 4]),
  );
  expect((await putAPromise).status).toBe(200);

  // Device B pairs and burns 4,100 streams (> old 4,096 global limit and > 512 per-device cap).
  for (let i = 0; i < 4100; i++) {
    const sidB = `deviceB_stream_${String(i).padStart(6, "0")}`;
    const putBPromise = gateway.handle(
      new Request(
        `http://gw.local/devices/${devB.device.id}/streams/${sidB}`,
        {
          method: "PUT",
          headers: {
            "x-api-key": devB.apiKey,
            "Content-Type": "application/octet-stream",
            "Content-Length": "0",
          },
          body: new Uint8Array(0),
        },
      ),
    );
    const getB = await gateway.handle(
      new Request(
        `http://gw.local/devices/${devB.device.id}/streams/${sidB}`,
        { headers: { "x-server-secret": secret } },
      ),
    );
    expect(getB.status).toBe(200);
    await getB.arrayBuffer();
    expect((await putBPromise).status).toBe(200);
  }

  // Replaying Device A's burned streamId MUST still be rejected with 409 Conflict!
  const replayGetA = await gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidA}`, {
      headers: { "x-server-secret": secret },
    }),
  );
  expect(replayGetA.status).toBe(409);

  const replayPutA = await gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${sidA}`, {
      method: "PUT",
      headers: {
        "x-api-key": f.key,
        "Content-Type": "application/octet-stream",
      },
      body: new Uint8Array([9]),
    }),
  );
  expect(replayPutA.status).toBe(409);
});

test("concurrent data grant revocation during capabilities() read fails closed (403) and custom maxStreamBytes appears in 413 messages", async () => {
  const f = devicesFixture();
  const baseState = memoryState();
  let triggerRace = false;
  let gateway!: Gateway;
  const hookedState = {
    transact: baseState.transact.bind(baseState),
    async read<T>(key: string, view: (state: Record<string, any>) => T): Promise<T> {
      const snapshot = await baseState.read(key, view);
      if (triggerRace) {
        triggerRace = false;
        // Revoke "data" grant AFTER capabilities() read its stale snapshot but BEFORE handleStream resumes!
        await gateway.control.grant(f.id, ["sms"]);
      }
      return snapshot;
    },
  };
  gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: hookedState,
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    maxStreamBytes: 128 * 1024,
  });
  cleanup.push(() => gateway.stop());
  await gateway.control.grant(f.id, ["sms", "data"]);

  triggerRace = true;
  const racedRes = await gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${makeStreamId("race")}`, {
      headers: { "x-server-secret": secret },
    }),
  );
  expect(racedRes.status).toBe(403);

  // Re-grant "data" and verify 413 error messages report the actual configured maxStreamBytes (131072 / 128 KiB).
  await gateway.control.grant(f.id, ["sms", "data"]);
  const tooLargeRes = await gateway.handle(
    new Request(`http://gw.local/devices/${f.id}/streams/${makeStreamId("msg413")}`, {
      method: "PUT",
      headers: {
        "x-server-secret": secret,
        "Content-Type": "application/octet-stream",
        "Content-Length": String(128 * 1024 + 1),
      },
      body: new Uint8Array(0),
    }),
  );
  expect(tooLargeRes.status).toBe(413);
  const errJson = (await tooLargeRes.json()) as { error: string };
  expect(errJson.error).toContain("131072 bytes (128 KiB)");
  expect(errJson.error).not.toContain("512 MiB");
});

test("POST /devices rejects unauthenticated requests with 401 before reading any body bytes, and non-MMS routes enforce tight 64 KiB / 256 KiB JSON limits", async () => {
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  cleanup.push(() => gateway.stop());

  // 1. Unauthenticated / malformed token POST /devices returns 401 without pulling a single byte from req.body!
  for (const badHeaders of [
    {},
    { "x-server-secret": "wrong-secret" },
    { "x-enrollment-token": "too-short" },
  ] as Record<string, string>[]) {
    let bodyPulled = false;
    const explodingBody = new ReadableStream<Uint8Array>(
      {
        pull() {
          bodyPulled = true;
          throw new Error("Body stream should never be read before auth gate");
        },
      },
      { highWaterMark: 0 },
    );
    const res = await gateway.handle(
      new Request("http://gw.local/devices", {
        method: "POST",
        headers: { "Content-Type": "application/json", ...badHeaders },
        body: explodingBody,
        duplex: "half",
      } as RequestInit),
    );
    expect(res.status).toBe(401);
    expect(bodyPulled).toBe(false);
  }

  // 2. Tight 64 KiB limit on non-MMS control/admin JSON routes and 256 KiB limit on POST /devices/{id}/results.
  const { token } = await gateway.control.enrollment(["sms"]);
  const over64k = JSON.stringify({ fcmToken: "t", pad: "x".repeat(MAX_SMALL_JSON_BODY_BYTES) });
  expect(
    (
      await gateway.handle(
        new Request("http://gw.local/devices", {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-enrollment-token": token,
          },
          body: over64k,
        }),
      )
    ).status,
  ).toBe(413);

  for (const [method, path, authHeader] of [
    ["POST", "/enrollments", { "x-server-secret": secret }],
    ["PATCH", `/devices/${f.id}`, { "x-server-secret": secret }],
    ["PATCH", `/devices/${f.id}/capabilities`, { "x-server-secret": secret }],
    ["POST", `/devices/${f.id}/commands`, { "x-server-secret": secret }],
    ["POST", `/devices/${f.id}/events`, { "x-api-key": f.key }],
    ["PATCH", `/devices/${f.id}/sms-status`, { "x-api-key": f.key }],
    ["POST", "/webhooks", { "x-server-secret": secret }],
  ] as const) {
    const res = await gateway.handle(
      new Request(`http://gw.local${path}`, {
        method,
        headers: { "Content-Type": "application/json", ...authHeader },
        body: over64k,
      }),
    );
    expect(res.status).toBe(413);
  }

  const over256k = JSON.stringify({
    commandId: crypto.randomUUID(),
    status: "succeeded",
    result: { pad: "y".repeat(MAX_MEDIUM_JSON_BODY_BYTES) },
  });
  expect(
    (
      await gateway.handle(
        new Request(`http://gw.local/devices/${f.id}/results`, {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-api-key": f.key,
          },
          body: over256k,
        }),
      )
    ).status,
  ).toBe(413);
});

for (const hostKind of ["bun", "node"] as const) {
  test(`external-socket stalled reader (SO_RCVBUF=4096) enforces real TCP backpressure (< 35 MiB RSS rise on 16 MiB PUT) and resolves PUT 502 on reader TCP RST [${hostKind} host]`, async () => {
    const sdkRoot = fileURLToPath(new URL("..", import.meta.url));
    const serverScript =
      hostKind === "bun"
        ? `
      import { createGateway, hashApiKey, MAX_STREAM_BYTES } from "./src/index.ts";
      import { serveBun } from "./src/hosts/bun.ts";

      const id = "550e8400-e29b-41d4-a716-446655440000";
      const key = "sk_backpressure_bun_0123456789abcdef";
      const row = { id, enabled: true, fcmToken: "", apiKeyHash: hashApiKey(key) };
      const devices = {
        getById: async (k) => (k === id ? row : null),
        getByApiKeyHash: async (h) => (h === row.apiKeyHash ? row : null),
        create: async (inp) => ({ ...inp, id, createdAt: new Date(), updatedAt: new Date() }),
        list: async () => [row],
        update: async (_k, inp) => Object.assign(row, inp),
        incrementSentCount: async () => {},
        incrementReceivedCount: async () => {},
        totals: async () => ({ totalSent: 0, totalReceived: 0, totalDevices: 1 }),
      };
      const map = new Map();
      const state = {
        transact: async (k, fn) => { const s = structuredClone(map.get(k) ?? {}); const v = fn(s); map.set(k, s); return structuredClone(v); },
        read: async (k, fn) => structuredClone(fn(structuredClone(map.get(k) ?? {}))),
      };
      const gw = createGateway({
        stores: { devices },
        state,
        serverSecret: "${secret}",
        fcm: { projectId: "t", clientEmail: "t", privateKey: "t" },
      });
      await gw.control.grant(id, ["sms", "data"]);
      const srv = await serveBun(gw, { hostname: "127.0.0.1", port: 0, maxBodyBytes: MAX_STREAM_BYTES });
      const rssSrv = Bun.serve({
        hostname: "127.0.0.1",
        port: 0,
        fetch() {
          Bun.gc(true);
          return Response.json({ rss: process.memoryUsage().rss });
        },
      });
      console.log(JSON.stringify({ port: srv.port, rssPort: rssSrv.port, id, key }));
      process.stdin.resume();
      process.stdin.on("data", async () => {
        gw.stop();
        rssSrv.stop(true);
        await srv.stop(true);
        process.exit(0);
      });
    `
        : `
      import { createServer } from "node:http";
      import { createGateway, hashApiKey, MAX_STREAM_BYTES } from "./dist/src/index.js";
      import { nodeListener } from "./dist/src/hosts/node.js";

      const id = "550e8400-e29b-41d4-a716-446655440000";
      const key = "sk_backpressure_node_0123456789abcde";
      const row = { id, enabled: true, fcmToken: "", apiKeyHash: hashApiKey(key) };
      const devices = {
        getById: async (k) => (k === id ? row : null),
        getByApiKeyHash: async (h) => (h === row.apiKeyHash ? row : null),
        create: async (inp) => ({ ...inp, id, createdAt: new Date(), updatedAt: new Date() }),
        list: async () => [row],
        update: async (_k, inp) => Object.assign(row, inp),
        incrementSentCount: async () => {},
        incrementReceivedCount: async () => {},
        totals: async () => ({ totalSent: 0, totalReceived: 0, totalDevices: 1 }),
      };
      const map = new Map();
      const state = {
        transact: async (k, fn) => { const s = structuredClone(map.get(k) ?? {}); const v = fn(s); map.set(k, s); return structuredClone(v); },
        read: async (k, fn) => structuredClone(fn(structuredClone(map.get(k) ?? {}))),
      };
      const gw = createGateway({
        stores: { devices },
        state,
        serverSecret: "${secret}",
        fcm: { projectId: "t", clientEmail: "t", privateKey: "t" },
      });
      await gw.control.grant(id, ["sms", "data"]);
      const srv = createServer(nodeListener(gw, { maxBodyBytes: MAX_STREAM_BYTES }));
      await new Promise((r) => srv.listen(0, "127.0.0.1", r));
      const rssSrv = createServer((_req, res) => {
        if (globalThis.gc) globalThis.gc();
        res.setHeader("Content-Type", "application/json");
        res.end(JSON.stringify({ rss: process.memoryUsage().rss }));
      });
      await new Promise((r) => rssSrv.listen(0, "127.0.0.1", r));
      console.log(JSON.stringify({ port: srv.address().port, rssPort: rssSrv.address().port, id, key }));
      process.stdin.resume();
      process.stdin.on("data", () => {
        gw.stop();
        rssSrv.closeAllConnections?.();
        srv.closeAllConnections?.();
        rssSrv.close();
        srv.close(() => process.exit(0));
      });
    `;

    const srvProc =
      hostKind === "bun"
        ? spawn(process.execPath, ["-e", serverScript], {
            cwd: sdkRoot,
            stdio: ["pipe", "pipe", "pipe"],
          })
        : spawn("node", ["--expose-gc", "--input-type=module", "-e", serverScript], {
            cwd: sdkRoot,
            stdio: ["pipe", "pipe", "pipe"],
          });
    cleanup.push(() => {
      try {
        srvProc.kill("SIGKILL");
      } catch {}
    });

    const readLine = (stream: NodeJS.ReadableStream): Promise<string> =>
      new Promise((resolve, reject) => {
        let buf = "";
        const onData = (chunk: Buffer) => {
          buf += chunk.toString("utf8");
          const nl = buf.indexOf("\n");
          if (nl !== -1) {
            stream.off("data", onData);
            resolve(buf.slice(0, nl).trim());
          }
        };
        stream.on("data", onData);
        srvProc.once("exit", (code) =>
          reject(new Error(`Server exited early (${code})`)),
        );
      });

    const boot = JSON.parse(await readLine(srvProc.stdout!)) as {
      port: number;
      rssPort: number;
      id: string;
      key: string;
    };
    const getRss = async (): Promise<number> => {
      const r = await fetch(`http://127.0.0.1:${boot.rssPort}/rss`);
      return ((await r.json()) as { rss: number }).rss;
    };

    // Warm one request before taking baseline RSS.
    expect((await fetch(`http://127.0.0.1:${boot.port}/health`)).status).toBe(200);
    const rssBefore = await getRss();

    const sid = makeStreamId(`stall_${hostKind}`);
    const totalBytes = 16 * 1024 * 1024; // 16 MiB

    // External Python TCP reader with kernel SO_RCVBUF = 4096 that reads <= 2048 bytes and stalls until stdin says "RST".
    const pyReader = `
import socket, struct, sys
port = int(sys.argv[1])
path = sys.argv[2]
secret = sys.argv[3]
s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4096)
s.connect(("127.0.0.1", port))
req = f"GET {path} HTTP/1.1\\r\\nHost: 127.0.0.1:{port}\\r\\nx-server-secret: {secret}\\r\\nConnection: close\\r\\n\\r\\n"
s.sendall(req.encode("ascii"))
data = b""
while b"\\r\\n\\r\\n" not in data and len(data) < 2048:
    chunk = s.recv(min(512, 2048 - len(data)))
    if not chunk:
        break
    data += chunk
# Read at most one tiny body slice while keeping total <= 2048 bytes, then stall completely!
if len(data) < 2048:
    chunk = s.recv(2048 - len(data))
    data += chunk
sys.stdout.write(f"STALLED:{len(data)}\\n")
sys.stdout.flush()
sys.stdin.readline()
s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
s.close()
sys.stdout.write("RESET_SENT\\n")
sys.stdout.flush()
`;
    const readerProc = spawn(
      "python3",
      ["-u", "-c", pyReader, String(boot.port), `/devices/${boot.id}/streams/${sid}`, secret],
      { stdio: ["pipe", "pipe", "pipe"] },
    );
    cleanup.push(() => {
      try {
        readerProc.kill("SIGKILL");
      } catch {}
    });

    // External Python TCP writer pushing 16 MiB over PUT.
    const pyWriter = `
import socket, sys
port = int(sys.argv[1])
path = sys.argv[2]
api_key = sys.argv[3]
total = int(sys.argv[4])
s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
s.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 65536)
s.connect(("127.0.0.1", port))
hdr = (
    f"PUT {path} HTTP/1.1\\r\\n"
    f"Host: 127.0.0.1:{port}\\r\\n"
    f"x-api-key: {api_key}\\r\\n"
    f"Content-Type: application/octet-stream\\r\\n"
    f"Content-Length: {total}\\r\\n"
    f"Connection: close\\r\\n\\r\\n"
)
s.sendall(hdr.encode("ascii"))
sys.stdout.write("WRITING\\n")
sys.stdout.flush()
buf = b"\\x5a" * 65536
rem = total
try:
    while rem > 0:
        step = buf if rem >= 65536 else buf[:rem]
        s.sendall(step)
        rem -= len(step)
except OSError:
    pass
resp = b""
while True:
    try:
        c = s.recv(4096)
    except OSError:
        break
    if not c:
        break
    resp += c
s.close()
first_line = resp.split(b"\\r\\n", 1)[0].decode("latin1", errors="replace")
parts = first_line.split(" ")
status = int(parts[1]) if len(parts) >= 2 and parts[1].isdigit() else 0
sys.stdout.write(f"PUT_DONE:{status}:{total - rem}\\n")
sys.stdout.flush()
`;
    const writerProc = spawn(
      "python3",
      [
        "-u",
        "-c",
        pyWriter,
        String(boot.port),
        `/devices/${boot.id}/streams/${sid}`,
        boot.key,
        String(totalBytes),
      ],
      { stdio: ["pipe", "pipe", "pipe"] },
    );
    cleanup.push(() => {
      try {
        writerProc.kill("SIGKILL");
      } catch {}
    });

    let writerLines: string[] = [];
    let putOutcome: { status: number; sentBytes: number } | undefined;
    let resolvePutDone!: (v: { status: number; sentBytes: number }) => void;
    const putDonePromise = new Promise<{ status: number; sentBytes: number }>(
      (resolve) => {
        resolvePutDone = resolve;
      },
    );
    let writerBuf = "";
    writerProc.stdout!.on("data", (chunk: Buffer) => {
      writerBuf += chunk.toString("utf8");
      let nl: number;
      while ((nl = writerBuf.indexOf("\n")) !== -1) {
        const line = writerBuf.slice(0, nl).trim();
        writerBuf = writerBuf.slice(nl + 1);
        writerLines.push(line);
        if (line.startsWith("PUT_DONE:")) {
          const [, st, sent] = line.split(":");
          putOutcome = { status: Number(st), sentBytes: Number(sent) };
          resolvePutDone(putOutcome);
        }
      }
    });

    const readerStalledLine = await new Promise<string>((resolve, reject) => {
      let buf = "";
      readerProc.stdout!.on("data", (c: Buffer) => {
        buf += c.toString("utf8");
        const nl = buf.indexOf("\n");
        if (nl !== -1) resolve(buf.slice(0, nl).trim());
      });
      readerProc.once("exit", (code) =>
        reject(new Error(`Reader exited before stalling (${code})`)),
      );
    });
    expect(readerStalledLine.startsWith("STALLED:")).toBe(true);
    const readerReadBytes = Number(readerStalledLine.split(":")[1]);
    expect(readerReadBytes).toBeGreaterThan(0);
    expect(readerReadBytes).toBeLessThanOrEqual(2048);

    // Hold stall for 350 ms while writer blasts 16 MiB: PUT MUST remain pending and server RSS rise < 35 MiB!
    await new Promise((r) => setTimeout(r, 350));
    expect(writerLines).toContain("WRITING");
    expect(putOutcome).toBeUndefined();

    const rssDuringStall = await getRss();
    const rssDeltaBytes = Math.max(0, rssDuringStall - rssBefore);
    expect(rssDeltaBytes).toBeLessThan(35 * 1024 * 1024);
    expect(putOutcome).toBeUndefined();

    // Command stalled reader to send TCP RST -> PUT must resolve with 502 Bad Gateway!
    readerProc.stdin!.write("RST\n");
    const finalPut = await putDonePromise;
    expect(finalPut.status).toBe(502);

    srvProc.stdin!.write("STOP\n");
  });
}

test("real Node.js subprocess closes oversized WebSocket frames with 1009 without crashing on ERR_UNHANDLED_ERROR", () => {
  const sdkRoot = fileURLToPath(new URL("..", import.meta.url));
  const nodeWsScript = `
    import { createServer } from "node:http";
    import { WebSocket, WebSocketServer } from "ws";
    import {
      createGateway,
      hashApiKey,
      MAX_SCREEN_WS_PAYLOAD_BYTES,
      MAX_WS_PAYLOAD_BYTES,
    } from "./dist/src/index.js";
    import { nodeListener, nodeUpgrade } from "./dist/src/hosts/node.js";

    let uncaught = null;
    process.on("uncaughtException", (e) => { uncaught = e; });
    process.on("unhandledRejection", (e) => { uncaught = e; });

    const id = crypto.randomUUID();
    const key = "sk_node_ws_oversize_0123456789abcdef";
    const row = { id, enabled: true, fcmToken: "", apiKeyHash: hashApiKey(key) };
    const devices = {
      getById: async (k) => (k === id ? row : null),
      getByApiKeyHash: async (h) => (h === row.apiKeyHash ? row : null),
      create: async (inp) => ({ ...inp, id, createdAt: new Date(), updatedAt: new Date() }),
      list: async () => [row],
      update: async (_k, inp) => Object.assign(row, inp),
      incrementSentCount: async () => {},
      incrementReceivedCount: async () => {},
      totals: async () => ({ totalSent: 0, totalReceived: 0, totalDevices: 1 }),
    };
    const map = new Map();
    const state = {
      transact: async (k, fn) => { const s = structuredClone(map.get(k) ?? {}); const v = fn(s); map.set(k, s); return structuredClone(v); },
      read: async (k, fn) => structuredClone(fn(structuredClone(map.get(k) ?? {}))),
    };
    const gw = createGateway({
      stores: { devices },
      state,
      serverSecret: "node-ws-sec",
      fcm: { projectId: "t", clientEmail: "t", privateKey: "t" },
    });
    await gw.control.grant(id, ["sms", "screen"]);

    const wss = new WebSocketServer({
      noServer: true,
      maxPayload: MAX_SCREEN_WS_PAYLOAD_BYTES,
    });
    const upgrade = nodeUpgrade(gw, wss);
    const srv = createServer(nodeListener(gw));
    srv.on("upgrade", (req, socket, head) => {
      if (!upgrade(req, socket, head)) socket.destroy();
    });
    await new Promise((r) => srv.listen(0, "127.0.0.1", r));
    const port = srv.address().port;

    // 1) Exceed WebSocketServer's own maxPayload (2 MiB + 1 KiB) on /screen/ so ws@8 emits RangeError on ws!
    const screenCloseCode = await new Promise((resolve, reject) => {
      const ws = new WebSocket(
        "ws://127.0.0.1:" + port + "/devices/" + id + "/screen/sess_oversize_node",
        { headers: { "x-api-key": key } },
      );
      ws.on("error", () => {});
      ws.on("open", () => {
        ws.send(Buffer.alloc(MAX_SCREEN_WS_PAYLOAD_BYTES + 1024, 0x01));
      });
      ws.on("close", (code) => resolve(code));
      setTimeout(() => reject(new Error("timeout waiting for 1009")), 5000);
    });

    // 2) Exceed per-channel MAX_WS_PAYLOAD_BYTES (256 KiB + 1) on /socket/ control channel.
    const ctrlCloseCode = await new Promise((resolve, reject) => {
      const ws = new WebSocket(
        "ws://127.0.0.1:" + port + "/devices/" + id + "/socket",
        { headers: { "x-api-key": key } },
      );
      ws.on("error", () => {});
      ws.on("open", () => {
        ws.send("x".repeat(MAX_WS_PAYLOAD_BYTES + 1));
      });
      ws.on("close", (code) => resolve(code));
      setTimeout(() => reject(new Error("timeout waiting for control 1009")), 5000);
    });

    const healthRes = await fetch("http://127.0.0.1:" + port + "/health");
    const healthStatus = healthRes.status;

    gw.stop();
    wss.close();
    srv.closeAllConnections?.();
    await new Promise((r) => srv.close(r));
    if (uncaught) {
      console.error("UNCAUGHT:", uncaught);
      process.exit(1);
    }
    console.log(JSON.stringify({ screenCloseCode, ctrlCloseCode, healthStatus }));
  `;
  const proc = spawnSync("node", ["--input-type=module", "-e", nodeWsScript], {
    cwd: sdkRoot,
    encoding: "utf8",
    timeout: 15_000,
  });
  expect(proc.status).toBe(0);
  expect(JSON.parse(proc.stdout.trim())).toEqual({
    screenCloseCode: 1009,
    ctrlCloseCode: 1009,
    healthStatus: 200,
  });
});

for (const hostKind of ["bun", "node"] as const) {
  test(
    `20 MB concurrent stream uploads never return false 200 OK when GET reader cuts or stalls-then-resets at 1/3 [${hostKind} host]`,
    async () => {
      const h = await startHost(hostKind, { maxStreamsPerDevice: 8 });
      const totalBytes = 20 * 1024 * 1024;
      const cutAtBytes = Math.floor(totalBytes / 3);
      const payload = Buffer.alloc(totalBytes, 0x42);

      const runOneCutTrial = async (
        trialIdx: number,
        stallBeforeResetMs: number,
      ): Promise<number> => {
        const sid = makeStreamId(`r16_${hostKind}_${trialIdx}`);
        const readerResetDone = new Promise<void>((resolve) => {
          let receivedBodyBytes = 0;
          let headerEnd = -1;
          const headerBuf: Buffer[] = [];
          let cutTriggered = false;
          const sock = net.connect(h.port, "127.0.0.1", () => {
            sock.write(
              `GET /devices/${h.id}/streams/${sid} HTTP/1.1\r\n` +
                `Host: 127.0.0.1:${h.port}\r\n` +
                `x-server-secret: ${secret}\r\n` +
                `Connection: close\r\n\r\n`,
            );
          });
          const resetNow = () => {
            (
              sock as net.Socket & { resetAndDestroy?: () => void }
            ).resetAndDestroy?.() ?? sock.destroy();
            resolve();
          };
          sock.on("data", (chunk: Buffer) => {
            if (cutTriggered) return;
            if (headerEnd === -1) {
              headerBuf.push(chunk);
              const combined = Buffer.concat(headerBuf);
              const idx = combined.indexOf("\r\n\r\n");
              if (idx === -1) return;
              headerEnd = idx + 4;
              receivedBodyBytes += combined.byteLength - headerEnd;
            } else {
              receivedBodyBytes += chunk.byteLength;
            }
            if (receivedBodyBytes >= cutAtBytes) {
              cutTriggered = true;
              if (stallBeforeResetMs > 0) {
                sock.pause();
                setTimeout(resetNow, stallBeforeResetMs);
              } else {
                resetNow();
              }
            }
          });
          sock.on("error", () => resolve());
          sock.on("close", () => resolve());
        });

        await new Promise((r) => setTimeout(r, 10));
        const putRes = await fetch(
          `${h.base}/devices/${h.id}/streams/${sid}`,
          {
            method: "PUT",
            headers: {
              "x-api-key": h.key,
              "Content-Type": "application/octet-stream",
              "Content-Length": String(totalBytes),
              Connection: "close",
            },
            body: payload,
          },
        ).catch(() => ({ status: 502 }));
        await readerResetDone;
        return putRes.status;
      };

      // 4 waves of 6 concurrent 20 MB cuts (24 trials) + 2 waves of 4 stall-then-reset trials (8 trials) = 32 trials per host
      const statuses: number[] = [];
      for (let wave = 0; wave < 4; wave++) {
        const batch = await Promise.all(
          Array.from({ length: 6 }, (_, k) =>
            runOneCutTrial(wave * 6 + k, 0),
          ),
        );
        statuses.push(...batch);
      }
      for (let wave = 0; wave < 2; wave++) {
        const batch = await Promise.all(
          Array.from({ length: 4 }, (_, k) =>
            runOneCutTrial(100 + wave * 4 + k, 80),
          ),
        );
        statuses.push(...batch);
      }
      expect(statuses.filter((s) => s === 200)).toEqual([]);
      expect(statuses.every((s) => s === 502)).toBe(true);
    },
    45_000,
  );
}



