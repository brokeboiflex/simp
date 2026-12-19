import type { Stores } from "../abstractions.js";
import type { Device } from "../domain.js";
import {
  requireDeviceAccess,
  requireServer,
  resolveDeviceByApiKey,
  verifyServerSecret,
} from "../auth.js";
import {
  ControlPlane,
  createCommandTransport,
  DATA_STREAM_ID_RE,
  ENROLLMENT_TOKEN_RE,
  object,
  SCREEN_SESSION_ID_RE,
  wakeMessage,
  type CommandInput,
  type DeviceEvent,
  type ResultInput,
  type Scope,
  type StateStore,
} from "../core/control.js";
import { HttpError, toResponse, unauthorized } from "../errors.js";
import { FcmClient, type FcmConfig } from "../fcm.js";
import { MAX_MMS_BYTES } from "../mms.js";
import { createSender, type Sender, type SenderConfig } from "../sender.js";
import { canonicalId, hashApiKey, isUuid } from "../utils.js";
import { enqueueDeviceEventWebhook } from "../webhooks.js";
import {
  MAX_MEDIUM_JSON_BODY_BYTES,
  MAX_SMALL_JSON_BODY_BYTES,
  publicData,
  readJsonBody,
  smsRoutes,
} from "./sms-routes.js";

export {
  MAX_MEDIUM_JSON_BODY_BYTES,
  MAX_SMALL_JSON_BODY_BYTES,
  publicData,
};

export interface GatewayConfig {
  stores: Stores;
  state: StateStore;
  serverSecret: string;
  fcm: FcmConfig;
  onEvent?: SenderConfig["onEvent"];
  /**
   * In-process observer for newly stored device events (`voice.*`, `notifications.*`,
   * `signals.*`). Fires once per newly stored event over WebSocket or HTTP; never on
   * duplicate replay. Observer errors are logged and isolated so the durable commit
   * and device acknowledgement still succeed.
   */
  onDeviceEvent?: (deviceId: string, event: DeviceEvent) => Promise<void> | void;
  /**
   * Runs after a phone registers, with the metadata of the enrollment it used (null for a
   * server-secret registration). A throw fails the registration response.
   */
  onRegistered?: (device: Device, metadata: Record<string, unknown> | null) => Promise<void> | void;
  /** Orphan rendezvous timeout in ms for `/devices/{id}/screen/{sessionId}` (default 30000). */
  screenRendezvousTimeoutMs?: number;
  /** Maximum concurrent active/pending screen sessions per device (default 2). */
  maxScreenSessionsPerDevice?: number;
  /** Orphan rendezvous timeout in ms for `/devices/{id}/streams/{streamId}` (default 30000). */
  streamRendezvousTimeoutMs?: number;
  /** Maximum concurrent active/waiting binary HTTP streams per device (default 4). */
  maxStreamsPerDevice?: number;
  /** Maximum payload bytes per binary HTTP stream (default 536870912 / 512 MiB). */
  maxStreamBytes?: number;
}

/** Request body limit for non-stream JSON routes: base64 of the largest MMS (5 MiB decoded) plus 128 KiB for JSON framing. */
export const MAX_REQUEST_BODY_BYTES = Math.ceil(MAX_MMS_BYTES / 3) * 4 + 131072;

/** Maximum binary payload size (512 MiB) for `/devices/{id}/streams/{streamId}`. */
export const MAX_STREAM_BYTES = 536_870_912;

/** Default orphan peer rendezvous timeout (30 s) for `/devices/{id}/streams/{streamId}`. */
export const STREAM_RENDEZVOUS_TIMEOUT_MS = 30_000;

/** Default maximum concurrent active/waiting binary HTTP streams per device. */
export const MAX_STREAMS_PER_DEVICE = 4;

/** WebSocket payload limit for control/audio sockets: fits a max-size 128 KiB command result plus framing overhead. */
export const MAX_WS_PAYLOAD_BYTES = 262144;

/** Maximum binary WebSocket frame size for `/devices/{id}/screen/{sessionId}` (2 MiB, fitting 1080p/4K IDR keyframes). */
export const MAX_SCREEN_WS_PAYLOAD_BYTES = 2097152;

/** Outbound backpressure high-water mark (4 MiB) per `/devices/{id}/screen/{sessionId}` peer. */
export const MAX_SCREEN_BUFFERED_BYTES = 4194304;

/** Default orphan peer rendezvous timeout (30 s) for `/devices/{id}/screen/{sessionId}`. */
export const SCREEN_RENDEZVOUS_TIMEOUT_MS = 30000;

/** Default maximum concurrent screen sessions per device. */
export const MAX_SCREEN_SESSIONS_PER_DEVICE = 2;

/** Leading binary tag for device -> consumer `scrcpy-server-v3.3.3` video stream chunks. */
export const SCREEN_FRAME_TAG_VIDEO = 0x01;

/** Leading binary tag for bidirectional `scrcpy-server-v3.3.3` control / device message chunks. */
export const SCREEN_FRAME_TAG_CONTROL = 0x02;

/** The host's WebSocket connection, whatever library provides it. */
export interface SocketPeer {
  send(data: string | Uint8Array): void;
  close(code?: number, reason?: string): void;
  bufferedAmount?(): number;
}

/**
 * One phone control socket, raw-audio socket, or live-screen socket. A host either awaits
 * `authorize()` and rejects with its HTTP response before upgrading, or upgrades at once and
 * lets `open()` authorize, which closes the socket with 1008 on rejection.
 */
export interface GatewaySocket {
  readonly maxPayloadBytes?: number;
  authorize(): Promise<Response | undefined>;
  open(peer: SocketPeer): void;
  message(data: string | Uint8Array): void;
  close(): void;
}

export interface Gateway {
  control: ControlPlane;
  sender: Sender;
  /** Fetch-standard HTTP handler for every SIMP route. */
  handle(request: Request): Promise<Response>;
  /** Returns a socket session for a WebSocket upgrade to a SIMP socket route, otherwise undefined. */
  accept(request: Request): GatewaySocket | undefined;
  stop(): void;
}

interface Session {
  deviceId: string;
  key: string;
  role: "device" | "consumer";
  channel: "control" | "audio" | "screen";
  callId?: string;
  sessionId?: string;
  lastSeen: number;
  chain: Promise<void>;
  peer?: SocketPeer;
}

interface ScreenPair {
  deviceId: string;
  sessionId: string;
  controlAllowed: boolean;
  device?: Session;
  consumer?: Session;
  rendezvousTimer?: ReturnType<typeof setTimeout>;
  pendingForConsumer: Uint8Array[];
  pendingForDevice: Uint8Array[];
  pendingBytes: number;
}

interface ScreenPolicy {
  control: boolean;
  fromCommand: boolean;
  expiresAt: number;
}

interface StreamWriterPeer {
  role: "device" | "consumer";
  req: Request;
  expectedBytes?: number;
  resolveResponse: (res: Response) => void;
  detachWaiting: () => void;
}

interface StreamReaderPeer {
  role: "device" | "consumer";
  req: Request;
  resolveResponse: (res: Response) => void;
  detachWaiting: () => void;
}

interface StreamSlot {
  deviceId: string;
  streamId: string;
  paired: boolean;
  settled: boolean;
  writer?: StreamWriterPeer;
  reader?: StreamReaderPeer;
  rendezvousTimer?: ReturnType<typeof setTimeout>;
  abortTransfer?: (reason: string, status?: number) => void;
}

const MAX_SCREEN_POLICIES_PER_DEVICE = 64;
const MAX_SEEN_SCREEN_COMMANDS = 4096;
const DEFAULT_SCREEN_POLICY_TTL_MS = 300_000;
const MAX_BURNED_STREAMS_PER_DEVICE = 512;
const MAX_DATA_AUTH_EPOCHS = 4096;
const STREAM_BURN_TTL_MS = 300_000;
const HEARTBEAT_MS = 75000;
const formatStreamByteLimit = (bytes: number) =>
  bytes % (1024 * 1024) === 0
    ? `${bytes} bytes (${bytes / (1024 * 1024)} MiB)`
    : bytes % 1024 === 0
      ? `${bytes} bytes (${bytes / 1024} KiB)`
      : `${bytes} bytes`;
const safeClose = (
  peer: SocketPeer | undefined,
  code?: number,
  reason?: string,
) => {
  try {
    peer?.close(code, reason);
  } catch {
    // Ignore synchronous close errors on already-closed peers.
  }
};
const resultInput = (body: Record<string, any>): ResultInput => ({
  commandId: body.commandId,
  status: body.status,
  ...(body.result !== undefined ? { result: body.result } : {}),
  ...(body.error !== undefined ? { error: body.error } : {}),
});
const json = (data: unknown, status = 200) =>
  Response.json({ data }, { status });
const errorResponse = (error: unknown, headers?: Record<string, string>) => {
  if (error instanceof SyntaxError)
    return Response.json({ error: "Invalid JSON" }, { status: 400, headers });
  if (!(error instanceof HttpError))
    console.error(
      "SIMP request failed:",
      error instanceof Error ? error.name : "unknown",
    );
  const { status, body } =
    error instanceof HttpError
      ? toResponse(error)
      : { status: 500, body: { error: "Internal server error" } };
  return Response.json(body, { status, headers });
};
// Accepted under the reference prefixes so existing saved phone base URLs keep working.
function routeParts(request: Request) {
  const url = new URL(request.url);
  const path = url.pathname.replace(/^\/api\/v1\/sender(?=\/|$)/, "").replace(/^\/gateway(?=\/|$)/, "");
  // IDs match case-insensitively (spec/data-model.md); audio callId, screen sessionId, and data streamId preserve caller case.
  const parts = path
    .split("/")
    .filter(Boolean)
    .map((p, i, all) => {
      if (i === 2 && all[0]?.toLowerCase() === "devices") {
        const lower = p.toLowerCase();
        if (lower === "audio" || lower === "screen" || lower === "streams") return lower;
      }
      if (i === 3 && all[0]?.toLowerCase() === "devices") {
        const resource = all[2]?.toLowerCase();
        if (resource === "audio" || resource === "screen" || resource === "streams") return p;
      }
      return canonicalId(p);
    });
  return { url, path, parts };
}

/** Framework-neutral SIMP gateway: REST over Fetch Request/Response and WebSockets over `SocketPeer`. */
export function createGateway(config: GatewayConfig): Gateway {
  if (!config.serverSecret) throw new Error("SERVER_SECRET is required");
  const control = new ControlPlane(config.stores.devices, config.state);
  control.onEvent = async (deviceId, event) => {
    if (event.type === "screen.session") {
      if (
        event.data.state === "active" &&
        typeof event.data.control === "boolean"
      ) {
        setScreenPolicy(deviceId, event.data.sessionId, event.data.control);
      } else if (["ended", "failed"].includes(event.data.state)) {
        deleteScreenPolicy(deviceId, event.data.sessionId);
        closeScreen(
          deviceId,
          event.data.sessionId,
          1000,
          event.data.state === "failed"
            ? "Screen session failed"
            : "Screen session ended",
        );
      }
    }
    if (config.stores.webhooks) {
      try {
        await enqueueDeviceEventWebhook(config.stores.webhooks, deviceId, event);
      } catch (error) {
        console.error(
          "SIMP webhook fan-out failed:",
          error instanceof Error ? error.name : "unknown",
        );
      }
    }
    if (config.onDeviceEvent) {
      await config.onDeviceEvent(deviceId, event);
    }
  };
  const fcm = new FcmClient(config.fcm);
  const rendezvousTimeoutMs = config.screenRendezvousTimeoutMs ?? SCREEN_RENDEZVOUS_TIMEOUT_MS;
  const maxScreenSessions = config.maxScreenSessionsPerDevice ?? MAX_SCREEN_SESSIONS_PER_DEVICE;
  const streamRendezvousTimeoutMs = config.streamRendezvousTimeoutMs ?? STREAM_RENDEZVOUS_TIMEOUT_MS;
  const maxStreams = config.maxStreamsPerDevice ?? MAX_STREAMS_PER_DEVICE;
  const maxStreamBytes = config.maxStreamBytes ?? MAX_STREAM_BYTES;
  const streamLimitMessage = `Stream payload exceeds ${formatStreamByteLimit(maxStreamBytes)} limit`;
  const sockets = new Map<string, Session>();
  const activeCalls = new Map<string, { callId: string; mode: string }>();
  const audio = new Map<string, { device?: Session; consumer?: Session }>();
  const screens = new Map<string, ScreenPair>();
  const screenPolicies = new Map<string, Map<string, ScreenPolicy>>();
  const seenScreenCommands = new Set<string>();
  const streams = new Map<string, StreamSlot>();
  const burnedStreams = new Map<string, Map<string, number>>();
  const dataAuthEpoch = new Map<string, number>();
  let lastBurnNow = 0;
  let stopped = false;
  function monotonicBurnNow(now = Date.now()) {
    if (now > lastBurnNow) lastBurnNow = now;
    return lastBurnNow;
  }
  function sweepDeviceBurnedStreams(rawDeviceId: string, now = Date.now()) {
    const devId = canonicalId(rawDeviceId);
    const devBurned = burnedStreams.get(devId);
    if (!devBurned) return;
    const cutoff = monotonicBurnNow(now);
    for (const [sid, expiresAt] of devBurned) {
      if (expiresAt > cutoff) break;
      devBurned.delete(sid);
    }
    if (devBurned.size === 0) {
      burnedStreams.delete(devId);
    }
  }
  function sweepBurnedStreams(now = Date.now()) {
    const cutoff = monotonicBurnNow(now);
    for (const devId of burnedStreams.keys()) {
      sweepDeviceBurnedStreams(devId, cutoff);
    }
  }
  function isStreamBurned(
    rawDeviceId: string,
    streamId: string,
    now = Date.now(),
  ): boolean {
    const devId = canonicalId(rawDeviceId);
    sweepDeviceBurnedStreams(devId, now);
    return burnedStreams.get(devId)?.has(streamId) ?? false;
  }
  function burnStream(
    rawDeviceId: string,
    streamId: string,
    now = Date.now(),
  ) {
    const devId = canonicalId(rawDeviceId);
    const ts = monotonicBurnNow(now);
    sweepDeviceBurnedStreams(devId, ts);
    let devBurned = burnedStreams.get(devId);
    if (!devBurned) {
      devBurned = new Map<string, number>();
      burnedStreams.set(devId, devBurned);
    }
    devBurned.delete(streamId);
    devBurned.set(streamId, ts + STREAM_BURN_TTL_MS);
    while (devBurned.size > MAX_BURNED_STREAMS_PER_DEVICE) {
      const oldest = devBurned.keys().next().value;
      if (oldest === undefined) break;
      devBurned.delete(oldest);
    }
  }
  function bumpDataAuthEpoch(rawDeviceId: string) {
    const devId = canonicalId(rawDeviceId);
    const next = (dataAuthEpoch.get(devId) ?? 0) + 1;
    dataAuthEpoch.delete(devId);
    dataAuthEpoch.set(devId, next);
    while (dataAuthEpoch.size > MAX_DATA_AUTH_EPOCHS) {
      const oldest = dataAuthEpoch.keys().next().value;
      if (oldest === undefined) break;
      dataAuthEpoch.delete(oldest);
    }
  }
  function countDeviceStreams(deviceId: string) {
    let count = 0;
    for (const slot of streams.values()) {
      if (slot.deviceId === deviceId && !slot.settled) count++;
    }
    return count;
  }
  function abortDeviceStreams(deviceId: string, reason: string, status = 403) {
    const devId = canonicalId(deviceId);
    for (const slot of [...streams.values()]) {
      if (slot.deviceId === devId) {
        slot.abortTransfer?.(reason, status);
      }
    }
  }
  function startPairedStream(pairKey: string, slot: StreamSlot) {
    const writer = slot.writer!;
    const reader = slot.reader!;
    const putReq = writer.req;
    const getReq = reader.req;
    const expectedBytes = writer.expectedBytes;

    if (putReq.signal.aborted || getReq.signal.aborted) {
      slot.settled = true;
      streams.delete(pairKey);
      const resErr = new HttpError(502, "Stream aborted during rendezvous");
      writer.resolveResponse(errorResponse(resErr, { Connection: "close" }));
      reader.resolveResponse(errorResponse(resErr));
      return;
    }

    const putBodyReader = putReq.body ? putReq.body.getReader() : undefined;
    let bytesTransferred = 0;
    let finished = false;
    let streamController: ReadableStreamDefaultController<Uint8Array> | undefined;
    let wakePull: ((err: Error) => void) | undefined;
    let drainingPutEof: Promise<void> | undefined;
    let eofDrainTimer: ReturnType<typeof setTimeout> | undefined;
    const isFixedLengthSatisfied = () =>
      expectedBytes !== undefined && bytesTransferred === expectedBytes;

    const cleanup = () => {
      putReq.signal.removeEventListener("abort", onPutAbort);
      getReq.signal.removeEventListener("abort", onGetAbort);
      if (eofDrainTimer !== undefined) {
        clearTimeout(eofDrainTimer);
        eofDrainTimer = undefined;
      }
      streams.delete(pairKey);
    };

    const readPutChunk = async () => {
      type ReadChunk = Awaited<
        ReturnType<NonNullable<typeof putBodyReader>["read"]>
      >;
      return await new Promise<ReadChunk>((resolveRead, rejectRead) => {
        wakePull = rejectRead;
        putBodyReader!.read().then(
          (res) => {
            if (wakePull === rejectRead) wakePull = undefined;
            resolveRead(res);
          },
          (err) => {
            if (wakePull === rejectRead) wakePull = undefined;
            rejectRead(err);
          },
        );
      });
    };

    const failTransfer = (
      reason: string,
      putStatus: number,
      cancelPutReader: boolean,
      errorGetStream: boolean,
    ) => {
      if (finished) return;
      finished = true;
      slot.settled = true;
      cleanup();
      const err = new Error(reason);
      wakePull?.(err);
      wakePull = undefined;
      if (cancelPutReader && putBodyReader) {
        void putBodyReader.cancel(err).catch(() => {});
      } else if (putBodyReader) {
        try {
          putBodyReader.releaseLock();
        } catch {
          // Ignore lock release while a reader promise settles.
        }
      }
      if (errorGetStream && streamController) {
        try {
          streamController.error(err);
        } catch {
          // Ignore if GET stream already closed/cancelled.
        }
      }
      writer.resolveResponse(
        errorResponse(new HttpError(putStatus, reason), { Connection: "close" }),
      );
    };

    const completeTransfer = () => {
      if (finished) return;
      const readerSatisfied = isFixedLengthSatisfied();
      finished = true;
      slot.settled = true;
      cleanup();
      wakePull = undefined;
      if (putBodyReader) {
        try {
          putBodyReader.releaseLock();
        } catch {
          // Ignore lock release errors.
        }
      }
      try {
        streamController?.close();
      } catch {
        if (!readerSatisfied) {
          writer.resolveResponse(
            errorResponse(new HttpError(502, "Stream reader disconnected"), {
              Connection: "close",
            }),
          );
          return;
        }
      }
      writer.resolveResponse(
        json({ streamId: slot.streamId, bytes: bytesTransferred }),
      );
    };

    // Fixed-length HTTP clients (e.g. Android OkHttp FixedLengthSource, curl) close
    // their Connection: close socket immediately upon reading byte N before PUT's
    // final reader.read() yields { done: true }. Drain PUT to confirm clean EOF.
    const ensurePutEofDrain = (armTimeout: boolean): Promise<void> => {
      if (armTimeout && !finished && eofDrainTimer === undefined) {
        eofDrainTimer = setTimeout(() => {
          eofDrainTimer = undefined;
          failTransfer("Stream writer disconnected", 502, true, false);
        }, streamRendezvousTimeoutMs);
        (eofDrainTimer as { unref?: () => void }).unref?.();
      }
      if (drainingPutEof) return drainingPutEof;
      drainingPutEof = (async () => {
        while (!finished) {
          if (putReq.signal.aborted) {
            failTransfer("Stream writer disconnected", 502, false, true);
            return;
          }
          if (!putBodyReader) {
            completeTransfer();
            return;
          }
          let chunkResult: Awaited<ReturnType<typeof readPutChunk>>;
          try {
            chunkResult = await readPutChunk();
          } catch (err) {
            if (!finished) {
              const msg =
                err instanceof Error && err.message
                  ? err.message
                  : "Stream writer disconnected";
              failTransfer(msg, 502, false, true);
            }
            return;
          }
          if (finished) return;
          if (putReq.signal.aborted) {
            failTransfer("Stream writer disconnected", 502, false, true);
            return;
          }
          if (chunkResult.done) {
            completeTransfer();
            return;
          }
          const chunk = chunkResult.value;
          if (!chunk || chunk.byteLength === 0) continue;
          const nextBytes = bytesTransferred + chunk.byteLength;
          if (nextBytes > maxStreamBytes) {
            failTransfer(streamLimitMessage, 413, true, true);
            return;
          }
          failTransfer(
            "Stream exceeded declared Content-Length",
            400,
            true,
            true,
          );
          return;
        }
      })();
      return drainingPutEof;
    };

    const onPutAbort = () =>
      failTransfer("Stream writer disconnected", 502, false, true);
    const onGetAbort = () => {
      if (isFixedLengthSatisfied()) {
        void ensurePutEofDrain(true);
        return;
      }
      failTransfer("Stream reader disconnected", 502, true, true);
    };

    putReq.signal.addEventListener("abort", onPutAbort, { once: true });
    getReq.signal.addEventListener("abort", onGetAbort, { once: true });
    slot.abortTransfer = (reason: string, status = 403) =>
      failTransfer(reason, status, true, true);

    const readable = new ReadableStream<Uint8Array>(
      {
        start(controller) {
          streamController = controller;
        },
        async pull(controller) {
          while (!finished) {
            if (isFixedLengthSatisfied()) {
              await ensurePutEofDrain(getReq.signal.aborted);
              return;
            }
            if (putReq.signal.aborted) {
              failTransfer("Stream writer disconnected", 502, false, true);
              return;
            }
            if (getReq.signal.aborted) {
              failTransfer("Stream reader disconnected", 502, true, true);
              return;
            }
            if (!putBodyReader) {
              if (expectedBytes !== undefined && expectedBytes !== 0) {
                failTransfer(
                  `Stream truncated (0 of ${expectedBytes} bytes)`,
                  400,
                  false,
                  true,
                );
                return;
              }
              completeTransfer();
              return;
            }

            let chunkResult: Awaited<ReturnType<typeof readPutChunk>>;
            try {
              chunkResult = await readPutChunk();
            } catch (err) {
              if (!finished) {
                const msg =
                  err instanceof Error && err.message
                    ? err.message
                    : "Stream writer disconnected";
                failTransfer(msg, 502, false, true);
              }
              return;
            }

            if (finished) return;
            if (putReq.signal.aborted) {
              failTransfer("Stream writer disconnected", 502, false, true);
              return;
            }
            if (getReq.signal.aborted) {
              failTransfer("Stream reader disconnected", 502, true, true);
              return;
            }

            if (chunkResult.done) {
              if (
                expectedBytes !== undefined &&
                bytesTransferred !== expectedBytes
              ) {
                failTransfer(
                  `Stream truncated (${bytesTransferred} of ${expectedBytes} bytes)`,
                  400,
                  false,
                  true,
                );
                return;
              }
              completeTransfer();
              return;
            }

            const chunk = chunkResult.value;
            if (!chunk || chunk.byteLength === 0) continue;
            const nextBytes = bytesTransferred + chunk.byteLength;
            if (nextBytes > maxStreamBytes) {
              failTransfer(
                streamLimitMessage,
                413,
                true,
                true,
              );
              return;
            }
            if (expectedBytes !== undefined && nextBytes > expectedBytes) {
              failTransfer(
                "Stream exceeded declared Content-Length",
                400,
                true,
                true,
              );
              return;
            }

            try {
              controller.enqueue(chunk);
            } catch {
              failTransfer("Stream reader disconnected", 502, true, false);
              return;
            }
            bytesTransferred = nextBytes;
            if (isFixedLengthSatisfied() && getReq.signal.aborted) {
              void ensurePutEofDrain(true);
            }
            return;
          }
        },
        cancel() {
          if (isFixedLengthSatisfied()) {
            void ensurePutEofDrain(true);
            return;
          }
          failTransfer("Stream reader disconnected", 502, true, false);
        },
      },
      { highWaterMark: 0 },
    );

    const headers: Record<string, string> = {
      "Content-Type": "application/octet-stream",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
    };
    if (expectedBytes !== undefined) {
      headers["Content-Length"] = String(expectedBytes);
    }
    reader.resolveResponse(new Response(readable, { status: 200, headers }));
  }
  async function handleStream(
    req: Request,
    deviceId: string,
    streamId: string | undefined,
  ): Promise<Response> {
    if (stopped) {
      throw new HttpError(503, "Server stopping");
    }
    if (!isUuid(deviceId)) throw new HttpError(400, "Invalid device id");
    if (req.method !== "GET" && req.method !== "PUT") {
      return Response.json(
        { error: "Method not allowed" },
        { status: 405, headers: { Allow: "GET, PUT" } },
      );
    }
    if (!streamId || !DATA_STREAM_ID_RE.test(streamId)) {
      throw new HttpError(400, "Invalid stream id");
    }

    let authEpoch = dataAuthEpoch.get(deviceId) ?? 0;
    const identity = await requireDeviceAccess(
      config.stores.devices,
      req,
      deviceId,
      config.serverSecret,
    );
    const role: "consumer" | "device" =
      identity.kind === "server" ? "consumer" : "device";
    let [caps] = await Promise.all([
      control.capabilities(deviceId),
      control.requireEnabled(deviceId),
    ]);
    if ((dataAuthEpoch.get(deviceId) ?? 0) !== authEpoch) {
      authEpoch = dataAuthEpoch.get(deviceId) ?? 0;
      [caps] = await Promise.all([
        control.capabilities(deviceId),
        control.requireEnabled(deviceId),
      ]);
    }
    if (stopped) {
      throw new HttpError(503, "Server stopping");
    }
    if (
      !caps.grants.includes("data") ||
      (dataAuthEpoch.get(deviceId) ?? 0) !== authEpoch
    ) {
      throw new HttpError(403, "Device has no data grant");
    }

    let expectedBytes: number | undefined;
    if (req.method === "PUT") {
      const rawCt = req.headers.get("content-type");
      if (
        rawCt !== null &&
        rawCt.trim().length > 0 &&
        !/^application\/octet-stream(?:\s*;|$)/i.test(rawCt.trim())
      ) {
        throw new HttpError(
          400,
          "Expected Content-Type: application/octet-stream",
        );
      }
      const rawCl = req.headers.get("content-length");
      if (rawCl !== null) {
        const trimmed = rawCl.trim();
        if (!/^\d+$/.test(trimmed)) {
          throw new HttpError(400, "Invalid Content-Length");
        }
        const parsedLen = Number(trimmed);
        if (!Number.isSafeInteger(parsedLen) || parsedLen > maxStreamBytes) {
          throw new HttpError(413, streamLimitMessage);
        }
        expectedBytes = parsedLen;
      }
    }

    const now = Date.now();
    const pairKey = `${deviceId}:${streamId}`;
    if (isStreamBurned(deviceId, streamId, now)) {
      throw new HttpError(409, "Stream id already used");
    }

    const existing = streams.get(pairKey);
    if (existing) {
      if (existing.paired || existing.settled) {
        throw new HttpError(409, "Stream already paired");
      }
      if (
        (req.method === "PUT" && existing.writer) ||
        (req.method === "GET" && existing.reader)
      ) {
        throw new HttpError(409, "Stream method already attached");
      }
      const waitingRole = existing.writer
        ? existing.writer.role
        : existing.reader!.role;
      if (waitingRole === role) {
        throw new HttpError(
          409,
          "Stream peers must be one device and one consumer",
        );
      }
    } else if (countDeviceStreams(deviceId) >= maxStreams) {
      throw new HttpError(429, "Too many concurrent streams for device");
    }

    if (req.signal.aborted) {
      throw new HttpError(408, "Stream request aborted");
    }

    if (!existing) {
      return await new Promise<Response>((resolveResponse) => {
        const errHeaders =
          req.method === "PUT" ? { Connection: "close" } : undefined;
        const slot: StreamSlot = {
          deviceId,
          streamId,
          paired: false,
          settled: false,
        };
        const onWaitingAbort = () => {
          if (slot.paired || slot.settled) return;
          slot.settled = true;
          if (slot.rendezvousTimer !== undefined) {
            clearTimeout(slot.rendezvousTimer);
            slot.rendezvousTimer = undefined;
          }
          streams.delete(pairKey);
          resolveResponse(
            errorResponse(
              new HttpError(408, "Stream request aborted"),
              errHeaders,
            ),
          );
        };
        req.signal.addEventListener("abort", onWaitingAbort, { once: true });
        const detachWaiting = () => {
          req.signal.removeEventListener("abort", onWaitingAbort);
          if (slot.rendezvousTimer !== undefined) {
            clearTimeout(slot.rendezvousTimer);
            slot.rendezvousTimer = undefined;
          }
        };
        if (req.method === "PUT") {
          slot.writer = {
            role,
            req,
            expectedBytes,
            resolveResponse,
            detachWaiting,
          };
        } else {
          slot.reader = { role, req, resolveResponse, detachWaiting };
        }
        slot.abortTransfer = (reason: string, status = 403) => {
          if (slot.settled) return;
          slot.settled = true;
          detachWaiting();
          streams.delete(pairKey);
          resolveResponse(
            errorResponse(new HttpError(status, reason), errHeaders),
          );
        };
        slot.rendezvousTimer = setTimeout(() => {
          if (slot.paired || slot.settled) return;
          slot.settled = true;
          req.signal.removeEventListener("abort", onWaitingAbort);
          slot.rendezvousTimer = undefined;
          streams.delete(pairKey);
          resolveResponse(
            errorResponse(
              new HttpError(408, "Stream peer rendezvous timed out"),
              errHeaders,
            ),
          );
        }, streamRendezvousTimeoutMs);
        (slot.rendezvousTimer as { unref?: () => void }).unref?.();
        streams.set(pairKey, slot);
      });
    }

    return await new Promise<Response>((resolveResponse) => {
      const slot = existing;
      slot.writer?.detachWaiting();
      slot.reader?.detachWaiting();
      if (req.method === "PUT") {
        slot.writer = {
          role,
          req,
          expectedBytes,
          resolveResponse,
          detachWaiting: () => {},
        };
      } else {
        slot.reader = {
          role,
          req,
          resolveResponse,
          detachWaiting: () => {},
        };
      }
      slot.paired = true;
      burnStream(deviceId, streamId, now);
      startPairedStream(pairKey, slot);
    });
  }
  function sweepScreenPolicies(now = Date.now()) {
    for (const [devId, policies] of screenPolicies) {
      for (const [sessId, policy] of policies) {
        if (policy.expiresAt <= now) policies.delete(sessId);
      }
      if (policies.size === 0) screenPolicies.delete(devId);
    }
  }
  function deleteScreenPolicy(rawDeviceId: string, sessionId: string) {
    const devId = canonicalId(rawDeviceId);
    const policies = screenPolicies.get(devId);
    if (!policies) return;
    policies.delete(sessionId);
    if (policies.size === 0) screenPolicies.delete(devId);
  }
  function getScreenControlAllowed(
    rawDeviceId: string,
    sessionId: string,
  ): boolean {
    const devId = canonicalId(rawDeviceId);
    const policies = screenPolicies.get(devId);
    const policy = policies?.get(sessionId);
    if (!policy) return true;
    if (policy.expiresAt <= Date.now()) {
      policies!.delete(sessionId);
      if (policies!.size === 0) screenPolicies.delete(devId);
      return true;
    }
    return policy.control;
  }
  function setScreenPolicy(
    rawDeviceId: string,
    sessionId: string,
    allowControl: boolean,
    expiresAt?: number,
    fromCommand = false,
  ) {
    const devId = canonicalId(rawDeviceId);
    const id = `${devId}:${sessionId}`;
    const now = Date.now();
    sweepScreenPolicies(now);

    // Default `control: true` phone events MUST NOT insert entries (preventing
    // cache pollution/eviction) and MUST NOT upgrade `control: false` policies.
    if (!fromCommand && allowControl) {
      return;
    }

    if (fromCommand && allowControl) {
      deleteScreenPolicy(devId, sessionId);
      const pair = screens.get(id);
      if (pair) pair.controlAllowed = true;
      return;
    }

    let policies = screenPolicies.get(devId);
    if (!policies) {
      policies = new Map<string, ScreenPolicy>();
      screenPolicies.set(devId, policies);
    }
    const existing = policies.get(sessionId);
    policies.delete(sessionId);
    policies.set(sessionId, {
      control: false,
      fromCommand: fromCommand || Boolean(existing?.fromCommand),
      expiresAt: Math.max(
        existing?.expiresAt ?? 0,
        expiresAt ?? now + DEFAULT_SCREEN_POLICY_TTL_MS,
        now + rendezvousTimeoutMs + 30_000,
      ),
    });
    while (policies.size > MAX_SCREEN_POLICIES_PER_DEVICE) {
      let victimKey: string | undefined;
      for (const [sessId, entry] of policies) {
        if (!entry.fromCommand) {
          victimKey = sessId;
          break;
        }
      }
      victimKey ??= policies.keys().next().value;
      if (victimKey === undefined) break;
      policies.delete(victimKey);
    }

    const pair = screens.get(id);
    if (pair) {
      pair.controlAllowed = false;
      if (pair.pendingForDevice.length > 0) {
        closeScreen(
          devId,
          sessionId,
          1008,
          "Screen control is disabled for this session",
          "consumer",
        );
      }
    }
  }
  const submitCommand = control.submit.bind(control);
  control.submit = async (deviceId, input) => {
    const isScreenCmd =
      input !== null &&
      typeof input === "object" &&
      (input.type === "screen.start" || input.type === "screen.stop") &&
      typeof input.idempotencyKey === "string" &&
      isUuid(deviceId);
    let replay = false;
    if (isScreenCmd) {
      await config.state.read(
        `idempotency:${canonicalId(deviceId)}:${hashApiKey(input.idempotencyKey)}`,
        (s) => {
          replay = Boolean(s?.command);
        },
      );
    }
    const record = await submitCommand(deviceId, input);
    const alreadySeen = seenScreenCommands.has(record.id);
    if (isScreenCmd && !alreadySeen) {
      if (seenScreenCommands.size >= MAX_SEEN_SCREEN_COMMANDS) {
        const oldest = seenScreenCommands.values().next().value;
        if (oldest !== undefined) seenScreenCommands.delete(oldest);
      }
      seenScreenCommands.add(record.id);
    }
    if (
      isScreenCmd &&
      !replay &&
      !alreadySeen &&
      record.status === "pending" &&
      record.expiresAt > Date.now()
    ) {
      if (record.type === "screen.start") {
        const params = record.params as { sessionId: string; control?: boolean };
        setScreenPolicy(
          record.deviceId,
          params.sessionId,
          params.control !== false,
          record.expiresAt,
          true,
        );
      } else if (record.type === "screen.stop") {
        const params = record.params as { sessionId: string };
        deleteScreenPolicy(record.deviceId, params.sessionId);
        closeScreen(
          record.deviceId,
          params.sessionId,
          1000,
          "Screen session ended",
        );
      }
    }
    return record;
  };
  const sender: Sender = createSender({
    ...config,
    smsTransport: createCommandTransport(control),
  });
  const live = (session?: Session) =>
    Boolean(session?.peer && Date.now() - session.lastSeen <= HEARTBEAT_MS);
  async function deliver(deviceId: string) {
    const session = sockets.get(deviceId);
    if (!live(session)) return false;
    try {
      for (const command of await control.pending(deviceId))
        session!.peer!.send(JSON.stringify(command));
      return true;
    } catch {
      return false;
    }
  }
  control.onQueued = async (deviceId) => {
    if (await deliver(deviceId)) return;
    const device = await config.stores.devices.getById(deviceId);
    if (device?.fcmToken) await fcm.sendEach([wakeMessage(device.fcmToken)]);
  };
  async function deviceAuth(req: Request, deviceId: string) {
    const key = req.headers.get("x-api-key");
    if (
      (await resolveDeviceByApiKey(config.stores.devices, key))?.deviceId !==
      deviceId
    )
      throw new HttpError(403, "Owning device key required");
    await control.requireEnabled(deviceId);
    return key!;
  }
  function closeAudio(deviceId: string, callId: string) {
    const id = `${deviceId}:${callId}`;
    const pair = audio.get(id);
    audio.delete(id);
    safeClose(pair?.device?.peer, 1000, "Call ended");
    safeClose(pair?.consumer?.peer, 1000, "Call ended");
  }
  function countDeviceScreens(deviceId: string) {
    let count = 0;
    for (const pair of screens.values()) if (pair.deviceId === deviceId) count++;
    return count;
  }
  function closeScreen(
    deviceId: string,
    sessionId: string,
    code = 1000,
    reason = "Screen session ended",
    offenderRole?: "device" | "consumer",
  ) {
    const id = `${canonicalId(deviceId)}:${sessionId}`;
    const pair = screens.get(id);
    if (!pair) return;
    screens.delete(id);
    if (pair.rendezvousTimer !== undefined) {
      clearTimeout(pair.rendezvousTimer);
      pair.rendezvousTimer = undefined;
    }
    pair.pendingForConsumer.length = 0;
    pair.pendingForDevice.length = 0;
    pair.pendingBytes = 0;
    if (offenderRole === "consumer") {
      safeClose(pair.consumer?.peer, code, reason);
      safeClose(pair.device?.peer, 1000, "Screen peer disconnected");
    } else if (offenderRole === "device") {
      safeClose(pair.device?.peer, code, reason);
      safeClose(pair.consumer?.peer, 1000, "Screen peer disconnected");
    } else {
      safeClose(pair.device?.peer, code, reason);
      safeClose(pair.consumer?.peer, code, reason);
    }
  }
  control.onGrantsChanged = (deviceId, grants) => {
    deviceId = canonicalId(deviceId);
    const session = sockets.get(deviceId);
    try {
      session?.peer?.send(
        JSON.stringify({
          kind: "ready",
          grants,
          capabilities: [],
          health: {},
          lastSeenAt: Date.now(),
        }),
      );
    } catch {
      // Ignore send failure on already-closing control peer.
    }
    safeClose(session?.peer, 1000, "Authorization changed; reconnect");
    for (const [id, pair] of audio)
      if (id.startsWith(deviceId + ":")) {
        safeClose(pair.device?.peer);
        safeClose(pair.consumer?.peer);
        audio.delete(id);
      }
    activeCalls.delete(deviceId);
    if (!grants.includes("screen")) {
      screenPolicies.delete(deviceId);
      for (const pair of [...screens.values()]) {
        if (pair.deviceId === deviceId) {
          closeScreen(deviceId, pair.sessionId, 1008, "Screen authorization revoked");
        }
      }
    }
    if (!grants.includes("data")) {
      bumpDataAuthEpoch(deviceId);
      abortDeviceStreams(deviceId, "Data authorization revoked", 403);
    }
  };
  const updateDevice = sender.updateDevice;
  sender.updateDevice = async (deviceId, input) => {
    const device = await updateDevice(deviceId, input);
    if (!device.enabled) control.onGrantsChanged(deviceId, []);
    return device;
  };
  const revokeDevice = sender.revokeDevice;
  sender.revokeDevice = async (deviceId) => {
    const device = await revokeDevice(deviceId);
    burnedStreams.delete(canonicalId(deviceId));
    control.onGrantsChanged(deviceId, []);
    return device;
  };
  const timer = setInterval(() => {
    sweepScreenPolicies();
    sweepBurnedStreams();
    for (const session of sockets.values())
      if (Date.now() - session.lastSeen > HEARTBEAT_MS)
        session.peer?.close(1001, "Heartbeat expired");
  }, 25000);
  (timer as { unref?: () => void }).unref?.();

  async function controlFrame(session: Session, message: string | Uint8Array) {
    if (sockets.get(session.deviceId) !== session) return;
    const peer = session.peer!;
    await control.requireEnabled(session.deviceId);
    if (
      (await resolveDeviceByApiKey(config.stores.devices, session.key))
        ?.deviceId !== session.deviceId
    )
      throw new HttpError(403, "Key revoked");
    if (typeof message !== "string")
      throw new HttpError(400, "Control messages must be JSON");
    if (Buffer.byteLength(message, "utf8") > MAX_WS_PAYLOAD_BYTES)
      throw new HttpError(400, "Control frame too large");
    const frame = JSON.parse(message);
    object(frame);
    session.lastSeen = Date.now();
    if (frame.kind === "hello" || frame.kind === "heartbeat") {
      await control.presence(
        session.deviceId,
        frame.capabilities,
        frame.health ?? {},
      );
      peer.send(
        JSON.stringify({
          kind: "ready",
          ...(await control.capabilities(session.deviceId)),
        }),
      );
      await deliver(session.deviceId);
    } else if (frame.kind === "result") {
      await control.complete(session.deviceId, resultInput(frame));
      peer.send(
        JSON.stringify({ kind: "result.ack", commandId: frame.commandId }),
      );
    } else if (frame.kind === "event") {
      await control.event(session.deviceId, {
        id: frame.id,
        type: frame.type,
        data: frame.data,
      });
      if (frame.type === "voice.call") {
        if (frame.data.state === "active")
          activeCalls.set(session.deviceId, {
            callId: frame.data.callId,
            mode: frame.data.mode,
          });
        else if (
          ["ended", "failed"].includes(frame.data.state) &&
          activeCalls.get(session.deviceId)?.callId === frame.data.callId
        )
          activeCalls.delete(session.deviceId);
      }
      peer.send(JSON.stringify({ kind: "event.ack", id: frame.id }));
      if (
        frame.type === "voice.call" &&
        ["ended", "failed"].includes(frame.data.state)
      )
        closeAudio(session.deviceId, frame.data.callId);
    } else throw new HttpError(400, "Unknown control frame");
  }

  function accept(request: Request): GatewaySocket | undefined {
    const { parts } = routeParts(request);
    const resource = parts[2];
    if (
      parts[0] !== "devices" ||
      !(resource === "socket" || resource === "audio" || resource === "screen")
    )
      return undefined;
    if (
      request.method !== "GET" ||
      request.headers.get("upgrade")?.toLowerCase() !== "websocket"
    )
      return undefined;
    const deviceId = parts[1];
    const maxPayloadBytes =
      resource === "screen" ? MAX_SCREEN_WS_PAYLOAD_BYTES : MAX_WS_PAYLOAD_BYTES;
    let authorized: Promise<Session> | undefined;
    let opened: Session | undefined;
    let closed = false;
    async function authorizeSession(): Promise<Session> {
      const consumer =
        (resource === "audio" || resource === "screen") &&
        verifyServerSecret(request, config.serverSecret);
      const key = consumer ? "" : await deviceAuth(request, deviceId);
      await control.requireEnabled(deviceId);
      const subId = parts[3];
      if (resource === "socket" && parts.length !== 3)
        throw new HttpError(404, "Not found");
      if (resource === "audio") {
        if (parts.length !== 4 || !subId || subId.length > 128)
          throw new HttpError(400, "Invalid call id");
        const caps = await control.capabilities(deviceId);
        if (!caps.grants.includes("voice"))
          throw new HttpError(403, "Voice is not granted");
        const active = activeCalls.get(deviceId);
        if (
          !live(sockets.get(deviceId)) ||
          active?.callId !== subId ||
          active.mode !== "raw"
        )
          throw new HttpError(
            409,
            "Raw call is not active on the current connection",
          );
        const pair = audio.get(`${deviceId}:${subId}`);
        if (consumer ? pair?.consumer : pair?.device)
          throw new HttpError(409, "Audio peer already attached");
      }
      if (resource === "screen") {
        if (parts.length !== 4 || !subId || !SCREEN_SESSION_ID_RE.test(subId))
          throw new HttpError(400, "Invalid session id");
        const caps = await control.capabilities(deviceId);
        if (!caps.grants.includes("screen"))
          throw new HttpError(403, "Screen is not granted");
        const pair = screens.get(`${deviceId}:${subId}`);
        if (consumer ? pair?.consumer : pair?.device)
          throw new HttpError(409, "Screen peer already attached");
        if (!pair && countDeviceScreens(deviceId) >= maxScreenSessions)
          throw new HttpError(409, "Too many active screen sessions");
      }
      return {
        deviceId,
        key,
        channel:
          resource === "socket"
            ? "control"
            : resource === "audio"
              ? "audio"
              : "screen",
        role: consumer ? "consumer" : "device",
        callId: resource === "audio" ? subId : undefined,
        sessionId: resource === "screen" ? subId : undefined,
        lastSeen: Date.now(),
        chain: Promise.resolve(),
      };
    }
    const authorize = () => (authorized ??= authorizeSession());
    function attach(session: Session, peer: SocketPeer) {
      session.peer = peer;
      if (session.channel === "control") {
        const previous = activeCalls.get(session.deviceId);
        if (previous) closeAudio(session.deviceId, previous.callId);
        activeCalls.delete(session.deviceId);
        sockets
          .get(session.deviceId)
          ?.peer?.close(1000, "Replaced by a new connection");
        sockets.set(session.deviceId, session);
        return;
      }
      if (session.channel === "audio") {
        const id = `${session.deviceId}:${session.callId}`;
        const pair = audio.get(id) ?? {};
        if (pair[session.role]) {
          peer.close(1008, "Audio peer already attached");
          return;
        }
        pair[session.role] = session;
        audio.set(id, pair);
        return;
      }
      const id = `${session.deviceId}:${session.sessionId}`;
      let pair = screens.get(id);
      if (pair?.[session.role]) {
        safeClose(peer, 1008, "Screen peer already attached");
        return;
      }
      if (!pair && countDeviceScreens(session.deviceId) >= maxScreenSessions) {
        safeClose(peer, 1008, "Too many active screen sessions");
        return;
      }
      if (!pair) {
        pair = {
          deviceId: session.deviceId,
          sessionId: session.sessionId!,
          controlAllowed: getScreenControlAllowed(
            session.deviceId,
            session.sessionId!,
          ),
          pendingForConsumer: [],
          pendingForDevice: [],
          pendingBytes: 0,
        };
        screens.set(id, pair);
      }
      pair[session.role] = session;
      const other = session.role === "device" ? pair.consumer : pair.device;
      if (!other) {
        pair.rendezvousTimer = setTimeout(() => {
          closeScreen(
            session.deviceId,
            session.sessionId!,
            1008,
            "Screen peer rendezvous timed out",
          );
        }, rendezvousTimeoutMs);
        (pair.rendezvousTimer as { unref?: () => void }).unref?.();
        return;
      }
      if (pair.rendezvousTimer !== undefined) {
        clearTimeout(pair.rendezvousTimer);
        pair.rendezvousTimer = undefined;
      }
      if (!getScreenControlAllowed(session.deviceId, session.sessionId!)) {
        pair.controlAllowed = false;
      }
      if (!pair.controlAllowed && pair.pendingForDevice.length > 0) {
        closeScreen(
          session.deviceId,
          session.sessionId!,
          1008,
          "Screen control is disabled for this session",
          "consumer",
        );
        return;
      }
      const queue =
        session.role === "consumer"
          ? pair.pendingForConsumer
          : pair.pendingForDevice;
      for (const frame of queue) {
        if ((peer.bufferedAmount?.() ?? 0) + frame.byteLength > MAX_SCREEN_BUFFERED_BYTES) {
          closeScreen(
            session.deviceId,
            session.sessionId!,
            1008,
            "Screen backpressure limit exceeded",
          );
          return;
        }
        try {
          peer.send(frame);
        } catch {
          closeScreen(
            session.deviceId,
            session.sessionId!,
            1000,
            "Screen peer disconnected",
          );
          return;
        }
        pair.pendingBytes -= frame.byteLength;
      }
      queue.length = 0;
    }
    function detach(session: Session) {
      if (session.channel === "control") {
        if (sockets.get(session.deviceId) === session) {
          sockets.delete(session.deviceId);
          const active = activeCalls.get(session.deviceId);
          activeCalls.delete(session.deviceId);
          if (active) closeAudio(session.deviceId, active.callId);
        }
        return;
      }
      if (session.channel === "audio") {
        const id = `${session.deviceId}:${session.callId}`;
        const pair = audio.get(id);
        if (pair?.[session.role] !== session) return;
        audio.delete(id);
        safeClose(
          (session.role === "device" ? pair.consumer : pair.device)?.peer,
          1000,
          "Audio peer disconnected",
        );
        return;
      }
      const id = `${session.deviceId}:${session.sessionId}`;
      const pair = screens.get(id);
      if (pair?.[session.role] !== session) return;
      screens.delete(id);
      if (pair.rendezvousTimer !== undefined) {
        clearTimeout(pair.rendezvousTimer);
        pair.rendezvousTimer = undefined;
      }
      pair.pendingForConsumer.length = 0;
      pair.pendingForDevice.length = 0;
      pair.pendingBytes = 0;
      safeClose(
        (session.role === "device" ? pair.consumer : pair.device)?.peer,
        1000,
        "Screen peer disconnected",
      );
    }
    // Frames that arrive while a host-upgraded socket is still authorizing wait for it, in order.
    let pending: Promise<Session | undefined> = Promise.resolve(undefined);
    return {
      maxPayloadBytes,
      async authorize() {
        try {
          await authorize();
          return undefined;
        } catch (error) {
          return errorResponse(error);
        }
      },
      open(peer) {
        pending = authorize().then(
          (session) => {
            if (closed) return undefined;
            attach(session, peer);
            opened = session;
            return session;
          },
          () => {
            safeClose(peer, 1008, "Unauthorized");
            return undefined;
          },
        );
      },
      message(data) {
        void pending
          .then((session) => {
            if (!session) return;
            if (session.channel === "audio") {
              if (typeof data === "string" || data.byteLength !== 320) {
                safeClose(session.peer, 1008, "Expected 320-byte PCM frame");
                return;
              }
              const pair = audio.get(`${session.deviceId}:${session.callId}`);
              const peer =
                session.role === "device" ? pair?.consumer : pair?.device;
              if (peer?.peer && (peer.peer.bufferedAmount?.() ?? 0) < 64000) {
                try {
                  peer.peer.send(data);
                } catch {
                  closeAudio(session.deviceId, session.callId!);
                }
              }
              return;
            }
            if (session.channel === "screen") {
              const id = `${session.deviceId}:${session.sessionId}`;
              const pair = screens.get(id);
              if (pair?.[session.role] !== session) return;
              if (typeof data === "string") {
                closeScreen(
                  session.deviceId,
                  session.sessionId!,
                  1008,
                  "Expected binary screen frame",
                  session.role,
                );
                return;
              }
              if (data.byteLength > MAX_SCREEN_WS_PAYLOAD_BYTES) {
                closeScreen(
                  session.deviceId,
                  session.sessionId!,
                  1009,
                  "Screen frame too large",
                  session.role,
                );
                return;
              }
              if (data.byteLength < 2) {
                closeScreen(
                  session.deviceId,
                  session.sessionId!,
                  1008,
                  "Invalid screen frame",
                  session.role,
                );
                return;
              }
              const tag = data[0];
              if (
                tag !== SCREEN_FRAME_TAG_VIDEO &&
                tag !== SCREEN_FRAME_TAG_CONTROL
              ) {
                closeScreen(
                  session.deviceId,
                  session.sessionId!,
                  1008,
                  "Unknown screen frame tag",
                  session.role,
                );
                return;
              }
              if (tag === SCREEN_FRAME_TAG_VIDEO && session.role !== "device") {
                closeScreen(
                  session.deviceId,
                  session.sessionId!,
                  1008,
                  "Consumer cannot send video frames",
                  session.role,
                );
                return;
              }
              if (
                tag === SCREEN_FRAME_TAG_CONTROL &&
                session.role === "consumer" &&
                !pair.controlAllowed
              ) {
                closeScreen(
                  session.deviceId,
                  session.sessionId!,
                  1008,
                  "Screen control is disabled for this session",
                  session.role,
                );
                return;
              }
              const target =
                session.role === "device" ? pair.consumer : pair.device;
              if (target?.peer) {
                if (
                  (target.peer.bufferedAmount?.() ?? 0) + data.byteLength >
                  MAX_SCREEN_BUFFERED_BYTES
                ) {
                  closeScreen(
                    session.deviceId,
                    session.sessionId!,
                    1008,
                    "Screen backpressure limit exceeded",
                  );
                  return;
                }
                try {
                  target.peer.send(data);
                } catch {
                  closeScreen(
                    session.deviceId,
                    session.sessionId!,
                    1000,
                    "Screen peer disconnected",
                  );
                }
                return;
              }
              if (pair.pendingBytes + data.byteLength > MAX_SCREEN_BUFFERED_BYTES) {
                closeScreen(
                  session.deviceId,
                  session.sessionId!,
                  1008,
                  "Screen backpressure limit exceeded",
                );
                return;
              }
              const copy = new Uint8Array(data.byteLength);
              copy.set(data);
              (session.role === "device"
                ? pair.pendingForConsumer
                : pair.pendingForDevice
              ).push(copy);
              pair.pendingBytes += copy.byteLength;
              return;
            }
            session.chain = session.chain
              .then(() => controlFrame(session, data))
              .catch(() => {
                safeClose(
                  session.peer,
                  1008,
                  "Invalid or unauthorized control frame",
                );
              });
          })
          .catch(() => {});
      },
      close() {
        closed = true;
        if (opened) detach(opened);
      },
    };
  }

  async function handle(req: Request): Promise<Response> {
    try {
      const { url, path, parts } = routeParts(req);
      const method = req.method;
      if (path === "/health") return json({ ok: true, protocol: 1 });
      if (
        parts[0] === "enrollments" &&
        parts.length === 1 &&
        method === "POST"
      ) {
        requireServer(req, config.serverSecret);
        const body = await readJsonBody(req, MAX_SMALL_JSON_BODY_BYTES);
        object(body);
        return json(await control.enrollment(body.scopes));
      }
      if (parts[0] === "devices" && parts.length === 1 && method === "POST") {
        const isAdmin = verifyServerSecret(req, config.serverSecret);
        const rawEnrollmentToken = isAdmin
          ? null
          : req.headers.get("x-enrollment-token");
        if (
          !isAdmin &&
          (!rawEnrollmentToken || !ENROLLMENT_TOKEN_RE.test(rawEnrollmentToken))
        ) {
          throw unauthorized("Missing or invalid credentials");
        }
        const body = await readJsonBody(req, MAX_SMALL_JSON_BODY_BYTES);
        object(body);
        const enrollment: {
          scopes: Scope[];
          metadata: Record<string, unknown> | null;
        } = isAdmin
          ? { scopes: ["sms"], metadata: null }
          : await control.consumeEnrollment(rawEnrollmentToken);
        // Enrollment controls scopes; temporary enabling is not needed to persist grants.
        const registered = await control.register(body, enrollment.scopes);
        await config.onRegistered?.(publicData(registered.device), enrollment.metadata);
        return json(
          { ...publicData(registered.device), apiKey: registered.apiKey },
          201,
        );
      }
      if (parts[0] === "devices" && parts.length >= 3) {
        const deviceId = parts[1];
        const resource = parts[2];
        if (resource === "socket" || resource === "audio" || resource === "screen")
          throw new HttpError(400, "WebSocket upgrade required");
        if (resource === "streams") {
          if (parts.length !== 4) throw new HttpError(404, "Not found");
          try {
            return await handleStream(req, deviceId, parts[3]);
          } catch (streamErr) {
            return errorResponse(streamErr, { Connection: "close" });
          }
        }
        if (
          ["commands", "results", "events", "capabilities"].includes(resource)
        ) {
          await requireDeviceAccess(
            config.stores.devices,
            req,
            deviceId,
            config.serverSecret,
          );
          if (resource === "commands") {
            if (method === "POST" && parts.length === 3) {
              requireServer(req, config.serverSecret);
              return json(
                publicData(
                  await control.submit(
                    deviceId,
                    (await readJsonBody(req, MAX_SMALL_JSON_BODY_BYTES)) as CommandInput,
                  ),
                ),
                202,
              );
            }
            if (method === "GET" && parts.length === 3) {
              await deviceAuth(req, deviceId);
              return json(await control.pending(deviceId));
            }
            if (method === "GET" && parts.length === 4)
              return json(
                publicData(await control.command(deviceId, parts[3])),
              );
          }
          if (
            resource === "results" &&
            parts.length === 3 &&
            method === "POST"
          ) {
            await deviceAuth(req, deviceId);
            const body = await readJsonBody(req, MAX_MEDIUM_JSON_BODY_BYTES);
            object(body);
            return json(await control.complete(deviceId, resultInput(body)));
          }
          if (resource === "events" && parts.length === 3) {
            if (method === "GET") {
              const afterParam = url.searchParams.get("after");
              const after =
                afterParam === null
                  ? 0
                  : /^\d+$/.test(afterParam)
                    ? Number(afterParam)
                    : Number.NaN;
              const type = url.searchParams.has("type")
                ? url.searchParams.get("type")!
                : undefined;
              return json(await control.events(deviceId, after, type));
            }
            if (method === "POST") {
              await deviceAuth(req, deviceId);
              const body = await readJsonBody(req, MAX_SMALL_JSON_BODY_BYTES);
              object(body);
              const stored = await control.event(deviceId, {
                id: body.id,
                type: body.type,
                data: body.data,
              });
              return json(stored);
            }
          }
          if (resource === "capabilities" && parts.length === 3) {
            if (method === "GET") {
              if (!verifyServerSecret(req, config.serverSecret))
                await control.requireEnabled(deviceId);
              const data = await control.capabilities(deviceId);
              return json({
                ...data,
                online:
                  sockets.has(deviceId) &&
                  Date.now() - (data.lastSeenAt ?? 0) < HEARTBEAT_MS,
              });
            }
            if (method === "PATCH") {
              requireServer(req, config.serverSecret);
              const body = await readJsonBody(req, MAX_SMALL_JSON_BODY_BYTES);
              object(body);
              return json(await control.grant(deviceId, body.scopes));
            }
          }
          throw new HttpError(404, "Not found");
        }
      }
      return await smsRoutes(
        req,
        url,
        parts,
        sender,
        config.stores,
        config.serverSecret,
      );
    } catch (error) {
      return errorResponse(error);
    }
  }

  return {
    control,
    sender,
    handle,
    accept,
    stop() {
      stopped = true;
      clearInterval(timer);
      for (const session of sockets.values())
        safeClose(session.peer, 1001, "Server stopping");
      for (const pair of audio.values()) {
        safeClose(pair.device?.peer);
        safeClose(pair.consumer?.peer);
      }
      for (const pair of [...screens.values()]) {
        closeScreen(pair.deviceId, pair.sessionId, 1001, "Server stopping");
      }
      for (const slot of [...streams.values()]) {
        slot.abortTransfer?.("Server stopping", 503);
      }
      sockets.clear();
      audio.clear();
      screens.clear();
      screenPolicies.clear();
      seenScreenCommands.clear();
      streams.clear();
      burnedStreams.clear();
      dataAuthEpoch.clear();
    },
  };
}

/** The setup link a phone scans to register (spec/core/transport.md#setup-link). `url` is the API base URL as the phone reaches it. */
export function setupLink(input: { url?: string; token: string } | { url?: string; device: string; key: string }) {
  const params = Object.entries({ url: input.url, ...("token" in input ? { token: input.token } : { device: input.device, key: input.key }) })
    .filter((entry): entry is [string, string] => entry[1] !== undefined)
    .map(([name, value]) => `${name}=${encodeURIComponent(value)}`);
  return `simp://setup?${params.join("&")}`;
}
