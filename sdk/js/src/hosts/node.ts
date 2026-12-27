import { STATUS_CODES, type IncomingMessage, type ServerResponse } from "node:http";
import type { Duplex } from "node:stream";
import {
  MAX_MEDIUM_JSON_BODY_BYTES,
  MAX_REQUEST_BODY_BYTES,
  MAX_SCREEN_WS_PAYLOAD_BYTES,
  MAX_SMALL_JSON_BODY_BYTES,
  MAX_STREAM_BYTES,
  MAX_WS_PAYLOAD_BYTES,
  STREAM_READER_INCOMPLETE,
  type Gateway,
} from "../gateway/index.js";

export { MAX_SCREEN_WS_PAYLOAD_BYTES, MAX_STREAM_BYTES, MAX_WS_PAYLOAD_BYTES };

/** The parts of a `ws` WebSocketServer and WebSocket the gateway uses, typed structurally so the SDK needs no `ws` dependency. */
export interface NodeWebSocket {
  readonly bufferedAmount: number;
  send(data: string | Uint8Array): void;
  close(code?: number, reason?: string): void;
  on(event: string, listener: (...args: any[]) => void): unknown;
}
export interface NodeWebSocketServer {
  handleUpgrade(request: IncomingMessage, socket: Duplex, head: Buffer, callback: (ws: NodeWebSocket) => void): void;
}
export interface NodeListenerOptions {
  /** Defaults to MAX_REQUEST_BODY_BYTES, which fits the largest MMS. */
  maxBodyBytes?: number;
  /** Read timeout in ms for buffered non-stream JSON bodies (default 60000). */
  bodyReadTimeoutMs?: number;
  /**
   * The raw body when a body parser already consumed the stream, such as Express
   * `express.json({ verify })` keeping a copy. Return undefined to read the stream.
   */
  rawBody?: (req: IncomingMessage) => Uint8Array | undefined;
}

function parseSafeHost(rawHost: string | string[] | undefined): string {
  if (rawHost === undefined) return "localhost";
  if (Array.isArray(rawHost)) {
    if (rawHost.length !== 1) {
      throw new BodyReadError(400, "Duplicate Host header");
    }
    rawHost = rawHost[0];
  }
  const trimmed = (rawHost ?? "").trim();
  if (
    trimmed.length === 0 ||
    /[\s/\\?#@\u0000-\u001f\u007f]/.test(trimmed)
  ) {
    throw new BodyReadError(400, "Invalid Host header");
  }
  let parsed: URL;
  try {
    parsed = new URL(`http://${trimmed}`);
  } catch {
    throw new BodyReadError(400, "Invalid Host header");
  }
  if (
    parsed.pathname !== "/" ||
    parsed.username !== "" ||
    parsed.password !== "" ||
    parsed.search !== "" ||
    parsed.hash !== ""
  ) {
    throw new BodyReadError(400, "Invalid Host header");
  }
  return parsed.host;
}

function buildHeaders(req: IncomingMessage) {
  const headers = new Headers();
  for (const [name, value] of Object.entries(req.headers)) {
    for (const item of Array.isArray(value) ? value : value === undefined ? [] : [value]) {
      try {
        headers.append(name, item);
      } catch {
        throw new BodyReadError(400, "Invalid request header");
      }
    }
  }
  return headers;
}

function requestUrl(req: IncomingMessage) {
  const host = parseSafeHost(req.headers.host);
  const rawTarget = req.url ?? "/";
  try {
    if (rawTarget.startsWith("/")) {
      return new URL(`http://${host}${rawTarget}`);
    }
    if (/^https?:\/\//i.test(rawTarget)) {
      return new URL(rawTarget);
    }
  } catch {
    throw new BodyReadError(400, "Invalid request URL");
  }
  throw new BodyReadError(400, "Invalid request URL");
}

function toRequest(req: IncomingMessage, body?: Uint8Array) {
  const url = requestUrl(req).toString();
  const headers = buildHeaders(req);
  try {
    return new Request(url, {
      method: req.method,
      headers,
      body: body?.byteLength ? body : undefined,
    });
  } catch {
    throw new BodyReadError(400, "Invalid HTTP request");
  }
}

function decodeNodePathSegments(req: IncomingMessage): string[] {
  const rawSegments = requestUrl(req)
    .pathname.split("/")
    .filter(Boolean)
    .map((seg) => {
      try {
        return decodeURIComponent(seg);
      } catch {
        throw new BodyReadError(400, "Malformed URL path");
      }
    });
  if (
    rawSegments.length >= 3 &&
    rawSegments[0]?.toLowerCase() === "api" &&
    rawSegments[1]?.toLowerCase() === "v1" &&
    rawSegments[2]?.toLowerCase() === "sender"
  ) {
    return rawSegments.slice(3);
  }
  if (rawSegments.length >= 1 && rawSegments[0]?.toLowerCase() === "gateway") {
    return rawSegments.slice(1);
  }
  return rawSegments;
}

function streamPairKeyFromSegments(parts: string[]): string | undefined {
  if (
    parts.length === 4 &&
    parts[0]?.toLowerCase() === "devices" &&
    parts[2]?.toLowerCase() === "streams"
  ) {
    return `${parts[1]!.toLowerCase()}:${parts[3]!}`;
  }
  return undefined;
}

const MAX_RECENT_ABORTED_GETS = 256;

function hasConnectionClose(
  value: string | string[] | null | undefined,
): boolean {
  if (!value) return false;
  if (Array.isArray(value)) return value.some(hasConnectionClose);
  return value
    .split(",")
    .some((token) => token.trim().toLowerCase() === "close");
}

function routeBodyLimitFromSegments(rawParts: string[]): number {
  const parts = rawParts.map((p) => p.toLowerCase());
  if (
    parts.length === 3 &&
    parts[0] === "devices" &&
    (parts[2] === "send-sms" || parts[2] === "receive-sms")
  ) {
    return MAX_REQUEST_BODY_BYTES;
  }
  if (
    parts.length === 3 &&
    parts[0] === "devices" &&
    (parts[2] === "results" || parts[2] === "send-bulk-sms")
  ) {
    return MAX_MEDIUM_JSON_BODY_BYTES;
  }
  return MAX_SMALL_JSON_BODY_BYTES;
}

class BodyReadError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message);
    this.name = "BodyReadError";
  }
}

/**
 * Pull-driven Web ReadableStream over Node `IncomingMessage` with true backpressure.
 * Unlike `Readable.toWeb(req)`, `cancel()` pauses `req` without destroying the shared
 * HTTP socket before the ServerResponse has written a `4xx`/`5xx` error payload.
 */
function incomingToWebStream(req: IncomingMessage): ReadableStream<Uint8Array> {
  const queued: Buffer[] = [];
  let ended = req.readableEnded;
  let closed = Boolean((req as { closed?: boolean }).closed) || req.destroyed;
  let streamErr: Error | undefined =
    req.aborted || (req.destroyed && !req.complete)
      ? new Error("Request aborted")
      : ended && !req.complete
        ? new Error("Request truncated")
        : undefined;
  let cancelled = false;
  let cleanedUp = false;
  let wake: (() => void) | undefined;

  const pauseIngress = () => {
    req.pause();
    if (!ended && !closed && !req.complete && !req.readableEnded) {
      req.socket?.pause?.();
    }
  };
  const resumeIngress = () => {
    req.socket?.resume?.();
    req.resume();
  };
  pauseIngress();

  const notifyWake = () => {
    const fn = wake;
    wake = undefined;
    fn?.();
  };
  const cleanup = () => {
    if (cleanedUp) return;
    cleanedUp = true;
    req.off("data", onData);
    req.off("end", onEnd);
    req.off("aborted", onAborted);
    req.off("error", onError);
    req.off("close", onClose);
  };
  const onData = (chunk: Buffer | Uint8Array) => {
    const buf = Buffer.isBuffer(chunk)
      ? chunk
      : Buffer.from(chunk.buffer, chunk.byteOffset, chunk.byteLength);
    if (buf.byteLength > 0) {
      queued.push(buf);
    }
    pauseIngress();
    notifyWake();
  };
  const onEnd = () => {
    ended = true;
    if (!req.complete && !streamErr) {
      streamErr = new Error("Request truncated");
    }
    cleanup();
    notifyWake();
  };
  const onAborted = () => {
    closed = true;
    if (!streamErr) {
      streamErr = new Error("Request aborted");
    }
    cleanup();
    notifyWake();
  };
  const onError = (err: Error) => {
    closed = true;
    if (!streamErr) {
      streamErr = err;
    }
    cleanup();
    notifyWake();
  };
  const onClose = () => {
    closed = true;
    if (!ended && !req.complete && !streamErr) {
      streamErr = new Error("Request closed before EOF");
    }
    cleanup();
    notifyWake();
  };

  if (!ended && !closed && !streamErr) {
    req.on("data", onData);
    req.on("end", onEnd);
    req.on("aborted", onAborted);
    req.on("error", onError);
    req.on("close", onClose);
    pauseIngress();
  }

  return new ReadableStream<Uint8Array>(
    {
      async pull(controller) {
        while (!cancelled) {
          if (queued.length > 0) {
            const chunk = queued.shift()!;
            pauseIngress();
            if (queued.length === 0 && (ended || closed || streamErr)) {
              cleanup();
            }
            controller.enqueue(
              new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength),
            );
            return;
          }
          if (streamErr) {
            cleanup();
            controller.error(streamErr);
            return;
          }
          if (req.aborted || (req.destroyed && !req.complete)) {
            cleanup();
            controller.error(new Error("Request aborted"));
            return;
          }
          if (
            ended ||
            closed ||
            (req as { closed?: boolean }).closed ||
            req.destroyed ||
            req.readableEnded
          ) {
            cleanup();
            if (!req.complete) controller.error(new Error("Request truncated"));
            else controller.close();
            return;
          }
          await new Promise<void>((resolve) => {
            wake = resolve;
            resumeIngress();
          });
        }
      },
      cancel() {
        cancelled = true;
        pauseIngress();
        cleanup();
        notifyWake();
      },
    },
    { highWaterMark: 0 },
  );
}

function parseContentLength(
  req: IncomingMessage,
  limit: number,
): number | undefined {
  const raw = req.headers["content-length"];
  if (raw === undefined) return undefined;
  let trimmed: string;
  if (Array.isArray(raw)) {
    if (raw.length === 0) return undefined;
    trimmed = raw[0]!.trim();
    for (let i = 1; i < raw.length; i++) {
      if (raw[i]!.trim() !== trimmed) {
        throw new BodyReadError(400, "Invalid Content-Length");
      }
    }
  } else {
    trimmed = raw.trim();
  }
  if (trimmed.length === 0 || !/^\d+$/.test(trimmed)) {
    throw new BodyReadError(400, "Invalid Content-Length");
  }
  const parsed = Number(trimmed);
  if (!Number.isSafeInteger(parsed) || parsed > limit) {
    throw new BodyReadError(413, "Request body too large");
  }
  return parsed;
}

const DEFAULT_BODY_READ_TIMEOUT_MS = 60_000;

async function readBody(
  req: IncomingMessage,
  limit: number,
  timeoutMs = DEFAULT_BODY_READ_TIMEOUT_MS,
): Promise<Uint8Array> {
  const expectedLength = parseContentLength(req, limit);
  if (req.aborted || (req.destroyed && !req.complete)) {
    throw new BodyReadError(400, "Request aborted");
  }
  if (req.readableEnded) {
    if (!req.complete || (expectedLength !== undefined && expectedLength !== 0)) {
      throw new BodyReadError(400, "Request truncated");
    }
    return new Uint8Array(0);
  }
  return await new Promise<Uint8Array>((resolve, reject) => {
    const chunks: Buffer[] = [];
    let total = 0;
    let settled = false;
    const timer =
      timeoutMs > 0
        ? setTimeout(() => {
            fail(new BodyReadError(408, "Request timeout"));
          }, timeoutMs)
        : undefined;
    (timer as { unref?: () => void } | undefined)?.unref?.();
    const cleanup = () => {
      if (timer !== undefined) clearTimeout(timer);
      req.off("data", onData);
      req.off("end", onEnd);
      req.off("aborted", onAborted);
      req.off("close", onClose);
      req.off("error", onError);
    };
    const fail = (err: BodyReadError) => {
      if (settled) return;
      settled = true;
      cleanup();
      req.unpipe?.();
      req.pause();
      reject(err);
    };
    const onData = (chunk: Buffer | Uint8Array) => {
      if (settled) return;
      const buf = Buffer.isBuffer(chunk)
        ? chunk
        : Buffer.from(chunk.buffer, chunk.byteOffset, chunk.byteLength);
      total += buf.byteLength;
      if (total > limit) {
        fail(new BodyReadError(413, "Request body too large"));
        return;
      }
      if (expectedLength !== undefined && total > expectedLength) {
        fail(new BodyReadError(400, "Request body exceeded Content-Length"));
        return;
      }
      chunks.push(buf);
    };
    const onEnd = () => {
      if (settled) return;
      if (
        !req.complete ||
        (expectedLength !== undefined && total !== expectedLength)
      ) {
        fail(new BodyReadError(400, "Request truncated"));
        return;
      }
      settled = true;
      cleanup();
      resolve(new Uint8Array(Buffer.concat(chunks, total)));
    };
    const onAborted = () => {
      fail(new BodyReadError(400, "Request aborted"));
    };
    const onClose = () => {
      if (settled) return;
      fail(new BodyReadError(400, "Request closed before EOF"));
    };
    const onError = () => {
      fail(new BodyReadError(400, "Request stream error"));
    };
    req.on("aborted", onAborted);
    req.on("close", onClose);
    req.on("end", onEnd);
    req.on("error", onError);
    req.on("data", onData);
  });
}

function sendNodeJsonError(
  req: IncomingMessage,
  res: ServerResponse,
  status: number,
  body: Record<string, unknown>,
  closeConnection: boolean,
) {
  const destroyReq = () => {
    if (!req.complete && !req.destroyed) req.destroy();
  };
  if (res.destroyed || res.writableEnded) {
    destroyReq();
    return;
  }
  if (res.headersSent) {
    res.destroy();
    destroyReq();
    return;
  }
  const payload = Buffer.from(JSON.stringify(body), "utf8");
  res.statusCode = status;
  res.setHeader("Content-Type", "application/json; charset=utf-8");
  res.setHeader("Content-Length", String(payload.byteLength));
  if (closeConnection || !req.complete) {
    res.setHeader("Connection", "close");
    res.once("finish", destroyReq);
    res.once("close", destroyReq);
  }
  res.end(payload);
}

async function handleStreamNodeRequest(
  gateway: Gateway,
  options: NodeListenerOptions,
  req: IncomingMessage,
  res: ServerResponse,
  pairKey: string,
  recentAbortedGets: Map<string, number>,
) {
  const sweepRecentAbortedGets = (now = Date.now()) => {
    for (const [key, expiresAt] of recentAbortedGets) {
      if (expiresAt <= now) recentAbortedGets.delete(key);
    }
  };
  const setRecentAbortedGet = (key: string, expiresAt: number) => {
    recentAbortedGets.delete(key);
    recentAbortedGets.set(key, expiresAt);
    while (recentAbortedGets.size > MAX_RECENT_ABORTED_GETS) {
      const oldest = recentAbortedGets.keys().next().value;
      if (oldest === undefined) break;
      recentAbortedGets.delete(oldest);
    }
  };

  const isCloseReq = hasConnectionClose(req.headers.connection);
  const sock = req.socket;
  sock?.setTimeout?.(0);
  if ((sock as any)?.server?.requestTimeout === 300_000) {
    (sock as any).server.requestTimeout = 0;
  }
  const ac = new AbortController();
  let readerClosed = false;
  let expectedGetBytes: number | undefined;
  let getBytesDrained = 0;
  let getStreamCompleted = false;
  const isGetReaderSatisfied = () =>
    getStreamCompleted ||
    (expectedGetBytes !== undefined && getBytesDrained >= expectedGetBytes);
  const abortStreamSignal = () => {
    if (ac.signal.aborted) return;
    if (req.method === "GET" && !isGetReaderSatisfied()) {
      ac.abort(STREAM_READER_INCOMPLETE);
    } else {
      ac.abort();
    }
  };
  const onReqAbort = () => {
    readerClosed = true;
    abortStreamSignal();
  };
  const onReqClose = () => {
    if (!req.complete) {
      readerClosed = true;
      abortStreamSignal();
    }
  };
  const onResClose = () => {
    if (!res.writableEnded) {
      readerClosed = true;
      abortStreamSignal();
    }
  };
  req.on("aborted", onReqAbort);
  req.on("close", onReqClose);
  res.on("close", onResClose);
  sock?.on("close", onResClose);

  try {
    const parsed = options.rawBody?.(req);
    const hasBody = req.method !== "GET" && req.method !== "HEAD";
    const body = !hasBody
      ? undefined
      : parsed !== undefined
        ? parsed.byteLength
          ? parsed
          : undefined
        : incomingToWebStream(req);
    const init: RequestInit & { duplex?: "half" } = {
      method: req.method,
      headers: buildHeaders(req),
      body,
      signal: ac.signal,
    };
    if (body && !(body instanceof Uint8Array)) {
      init.duplex = "half";
    }
    const response = await gateway.handle(
      new Request(requestUrl(req).toString(), init),
    );
    if (res.destroyed) {
      if (response.body) await response.body.cancel().catch(() => {});
      return;
    }

    if (req.method === "GET") {
      sweepRecentAbortedGets();
      if (
        !isCloseReq &&
        response.status === 409 &&
        recentAbortedGets.has(pairKey)
      ) {
        recentAbortedGets.delete(pairKey);
        if (response.body) await response.body.cancel().catch(() => {});
        res.destroy();
        return;
      }
    }

    res.statusCode = response.status;
    response.headers.forEach((value, name) => res.setHeader(name, value));
    res.setHeader("Connection", "close");
    if (response.status >= 400) {
      const closeErrorSocket = () => {
        if (hasBody && (!req.complete || !req.readableEnded)) {
          setImmediate(() => {
            if (!req.destroyed) req.destroy();
            if (res.socket && !res.socket.destroyed) res.socket.destroy();
          });
        } else if (res.socket && !res.socket.destroyed) {
          res.socket.end();
        }
      };
      res.once("finish", closeErrorSocket);
      res.once("close", closeErrorSocket);
    }

    if (!response.body || req.method === "HEAD") {
      res.end();
      return;
    }

    if (req.method === "GET" && response.status === 200) {
      const rawExpectedCl = response.headers.get("content-length");
      if (rawExpectedCl !== null && /^\d+$/.test(rawExpectedCl.trim())) {
        const parsedCl = Number(rawExpectedCl.trim());
        if (Number.isSafeInteger(parsedCl) && parsedCl >= 0) {
          expectedGetBytes = parsedCl;
        }
      }
      res.flushHeaders?.();
      const reader = response.body.getReader();
      try {
        while (true) {
          const { done, value } = await reader.read();
          if (done) {
            if (readerClosed || res.destroyed || sock?.destroyed) {
              readerClosed = true;
              abortStreamSignal();
              await reader
                .cancel(
                  isGetReaderSatisfied() ? undefined : STREAM_READER_INCOMPLETE,
                )
                .catch(() => {});
              return;
            }
            getStreamCompleted = true;
            break;
          }
          if (
            readerClosed ||
            ac.signal.aborted ||
            res.destroyed ||
            res.writableEnded ||
            sock?.destroyed
          ) {
            readerClosed = true;
            abortStreamSignal();
            await reader.cancel(STREAM_READER_INCOMPLETE).catch(() => {});
            return;
          }
          const buf = Buffer.from(
            value.buffer,
            value.byteOffset,
            value.byteLength,
          );
          const beforeProgress =
            (sock?.bytesWritten ?? 0) +
            (sock?.writableLength ?? 0) +
            (res.writableLength ?? 0);
          const ok = res.write(buf);
          const afterProgress =
            (sock?.bytesWritten ?? 0) +
            (sock?.writableLength ?? 0) +
            (res.writableLength ?? 0);
          if (buf.byteLength > 0 && sock && afterProgress <= beforeProgress) {
            // Bun's NodeHTTPResponse returns `true` without advancing `bytesWritten`
            // once uSockets marks the response aborted before emitting `'close'`.
            readerClosed = true;
            ac.abort(STREAM_READER_INCOMPLETE);
            await reader.cancel(STREAM_READER_INCOMPLETE).catch(() => {});
            return;
          }
          if (!ok) {
            await new Promise<void>((resolve, reject) => {
              if (ac.signal.aborted || res.destroyed || sock?.destroyed) {
                reject(new Error("Response closed while draining"));
                return;
              }
              const onDrain = () => {
                cleanupDrain();
                resolve();
              };
              const onClose = () => {
                cleanupDrain();
                reject(new Error("Response closed while draining"));
              };
              const onError = (err: Error) => {
                cleanupDrain();
                reject(err);
              };
              const cleanupDrain = () => {
                res.off("drain", onDrain);
                res.off("close", onClose);
                res.off("error", onError);
                sock?.off("close", onClose);
                sock?.off("error", onError);
                ac.signal.removeEventListener("abort", onClose);
              };
              res.on("drain", onDrain);
              res.on("close", onClose);
              res.on("error", onError);
              sock?.on("close", onClose);
              sock?.on("error", onError);
              ac.signal.addEventListener("abort", onClose, { once: true });
            });
          }
          if (readerClosed || res.destroyed || sock?.destroyed) {
            readerClosed = true;
            ac.abort(STREAM_READER_INCOMPLETE);
            await reader.cancel(STREAM_READER_INCOMPLETE).catch(() => {});
            return;
          }
          getBytesDrained += buf.byteLength;
        }
        if (!res.destroyed && !res.writableEnded) {
          res.end();
        }
      } catch (err) {
        if (!readerClosed && !res.destroyed && !isCloseReq) {
          setRecentAbortedGet(pairKey, Date.now() + 50);
        }
        abortStreamSignal();
        await reader
          .cancel(
            isGetReaderSatisfied() ? undefined : STREAM_READER_INCOMPLETE,
          )
          .catch(() => {});
        if (!res.destroyed) {
          res.destroy(err instanceof Error ? err : new Error(String(err)));
        }
      } finally {
        try {
          reader.releaseLock();
        } catch {
          // Ignore lock release errors.
        }
      }
      return;
    }

    res.end(Buffer.from(await response.arrayBuffer()));
  } finally {
    req.off("aborted", onReqAbort);
    req.off("close", onReqClose);
    res.off("close", onResClose);
    sock?.off("close", onResClose);
  }
}

/**
 * Node `http` request listener for a gateway; also works as Express or Connect middleware.
 * Mount it before any body parser so the raw body is still unread, or pass `rawBody`.
 */
export function nodeListener(gateway: Gateway, options: NodeListenerOptions = {}) {
  const limit = options.maxBodyBytes ?? MAX_REQUEST_BODY_BYTES;
  const bodyReadTimeoutMs = options.bodyReadTimeoutMs ?? DEFAULT_BODY_READ_TIMEOUT_MS;
  const recentAbortedGets = new Map<string, number>();
  return async (req: IncomingMessage, res: ServerResponse) => {
    const ignoreStreamError = () => {};
    req.on("error", ignoreStreamError);
    res.on("error", ignoreStreamError);

    try {
      const segments = decodeNodePathSegments(req);
      const pairKey = streamPairKeyFromSegments(segments);
      if (pairKey !== undefined) {
        await handleStreamNodeRequest(
          gateway,
          options,
          req,
          res,
          pairKey,
          recentAbortedGets,
        );
        return;
      }
      const effectiveLimit = Math.min(
        limit,
        routeBodyLimitFromSegments(segments),
      );
      const hasBody = req.method !== "GET" && req.method !== "HEAD";
      let body: Uint8Array | undefined;
      if (hasBody) {
        const parsed = options.rawBody?.(req);
        if (parsed !== undefined) {
          if (parsed.byteLength > effectiveLimit) {
            throw new BodyReadError(413, "Request body too large");
          }
          body = parsed;
        } else {
          body = await readBody(req, effectiveLimit, bodyReadTimeoutMs);
        }
      }
      const response = await gateway.handle(toRequest(req, body));
      if (res.destroyed || res.writableEnded) return;
      res.statusCode = response.status;
      response.headers.forEach((value, name) => res.setHeader(name, value));
      if (response.status >= 400 && !req.complete) {
        const destroyReq = () => {
          if (!req.complete && !req.destroyed) req.destroy();
        };
        res.setHeader("Connection", "close");
        res.once("finish", destroyReq);
        res.once("close", destroyReq);
      }
      res.end(Buffer.from(await response.arrayBuffer()));
    } catch (err) {
      if (err instanceof BodyReadError) {
        sendNodeJsonError(
          req,
          res,
          err.status,
          { success: false, error: err.message },
          err.status === 408 || err.status === 413 || !req.complete,
        );
        return;
      }
      sendNodeJsonError(
        req,
        res,
        500,
        { success: false, error: "Internal server error" },
        true,
      );
    }
  };
}

function toBinaryView(data: Buffer | ArrayBuffer | Buffer[], byteLength: number): Uint8Array {
  if (Array.isArray(data)) {
    if (data.length === 0) return new Uint8Array(0);
    if (data.length === 1) {
      const only = data[0]!;
      return new Uint8Array(only.buffer, only.byteOffset, only.byteLength);
    }
    const merged = Buffer.concat(data, byteLength);
    return new Uint8Array(merged.buffer, merged.byteOffset, merged.byteLength);
  }
  if (data instanceof ArrayBuffer) {
    return new Uint8Array(data);
  }
  return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
}

/**
 * Node `upgrade` handler for a gateway over a `ws` server created with
 * `{ noServer: true, maxPayload: MAX_SCREEN_WS_PAYLOAD_BYTES }`.
 * Returns false for requests that are not SIMP sockets so the host can route them elsewhere.
 * Authorizes the SIMP session before completing the HTTP 101 handshake, answering with the
 * gateway's HTTP 4xx/5xx error response when unauthorized or disabled.
 * Control and audio sockets enforce `MAX_WS_PAYLOAD_BYTES` (256 KiB) per frame while `/screen/` allows up to 2 MiB.
 */
export function nodeUpgrade(gateway: Gateway, server: NodeWebSocketServer) {
  return (req: IncomingMessage, socket: Duplex, head: Buffer): boolean => {
    socket.on("error", () => {
      if (!socket.destroyed) socket.destroy();
    });
    const writeHttpRejection = (
      status: number,
      headers: Headers | Record<string, string>,
      bodyBytes: Uint8Array,
    ) => {
      queueMicrotask(() => {
        const statusText = STATUS_CODES[status] ?? "Error";
        const bodyBuf = Buffer.from(bodyBytes);
        const entries =
          headers instanceof Headers
            ? Array.from(headers.entries())
            : Object.entries(headers);
        const bunRes = (socket as Duplex & { _httpMessage?: ServerResponse })
          ._httpMessage;
        if (bunRes && !bunRes.headersSent && !bunRes.writableEnded) {
          try {
            const outHeaders: Record<string, string> = {};
            for (const [key, value] of entries) {
              if (key.toLowerCase() === "transfer-encoding") continue;
              outHeaders[key] = value;
            }
            outHeaders["Content-Length"] = String(bodyBuf.byteLength);
            outHeaders["Connection"] = "close";
            bunRes.writeHead(status, statusText, outHeaders);
            bunRes.end(bodyBuf);
            return;
          } catch {
            // Fall through to raw socket write on standard Node.js sockets.
          }
        }
        let raw = `HTTP/1.1 ${status} ${statusText}\r\n`;
        let hasContentLength = false;
        let hasConnection = false;
        for (const [key, value] of entries) {
          const lower = key.toLowerCase();
          if (lower === "transfer-encoding") continue;
          if (lower === "content-length") hasContentLength = true;
          if (lower === "connection") hasConnection = true;
          raw += `${key}: ${value}\r\n`;
        }
        if (!hasContentLength) {
          raw += `Content-Length: ${bodyBuf.byteLength}\r\n`;
        }
        if (!hasConnection) {
          raw += "Connection: close\r\n";
        }
        raw += "\r\n";
        const fullResponse = Buffer.concat([Buffer.from(raw, "utf8"), bodyBuf]);
        try {
          if (!socket.destroyed) {
            socket.end(fullResponse);
          }
        } catch {
          if (!socket.destroyed) socket.destroy();
        }
        const destroyTimer = setTimeout(() => {
          if (!socket.destroyed) socket.destroy();
        }, 2_000);
        (destroyTimer as { unref?: () => void }).unref?.();
      });
    };
    const rejectBadUpgrade = () => {
      const bodyBytes = Buffer.from(
        '{"success":false,"error":"Bad request"}',
        "utf8",
      );
      writeHttpRejection(
        400,
        { "Content-Type": "application/json; charset=utf-8" },
        bodyBytes,
      );
      return true;
    };

    if ((req.method ?? "GET").toUpperCase() !== "GET") {
      return rejectBadUpgrade();
    }
    let session: ReturnType<Gateway["accept"]>;
    try {
      session = gateway.accept(toRequest(req));
    } catch {
      return rejectBadUpgrade();
    }
    if (!session) return false;
    const limit = session.maxPayloadBytes ?? MAX_WS_PAYLOAD_BYTES;

    let socketClosed = false;
    const onEarlyClose = () => {
      socketClosed = true;
    };
    socket.once("close", onEarlyClose);

    // Capture any pipelined TCP bytes arriving while async authorize() resolves.
    const preUpgradeChunks: Buffer[] = head.length > 0 ? [head] : [];
    let preUpgradeBytes = head.length;
    let preUpgradeOverflow = false;
    const onPreUpgradeData = (chunk: Buffer) => {
      preUpgradeBytes += chunk.byteLength;
      if (preUpgradeBytes > limit) {
        preUpgradeOverflow = true;
        if (!socket.destroyed) socket.destroy();
        return;
      }
      preUpgradeChunks.push(chunk);
    };
    socket.on("data", onPreUpgradeData);

    void session
      .authorize()
      .then(async (rejected) => {
        socket.off("data", onPreUpgradeData);
        socket.off("close", onEarlyClose);
        if (socketClosed || socket.destroyed || preUpgradeOverflow) {
          if (!socket.destroyed) socket.destroy();
          return;
        }
        if (rejected) {
          const bodyBytes = new Uint8Array(await rejected.arrayBuffer());
          if (!socketClosed && !socket.destroyed) {
            writeHttpRejection(rejected.status || 403, rejected.headers, bodyBytes);
          }
          return;
        }
        const fullHead =
          preUpgradeChunks.length === 0
            ? Buffer.alloc(0)
            : preUpgradeChunks.length === 1
              ? preUpgradeChunks[0]!
              : Buffer.concat(preUpgradeChunks);
        try {
          server.handleUpgrade(req, socket, fullHead, (ws) => {
            ws.on("error", () => {
              try {
                ws.close();
              } catch {
                // Ignore close errors after protocol/payload fault.
              }
              session.close();
            });
            session.open({
              send: (data) => ws.send(data),
              close: (code, reason) => ws.close(code, reason),
              bufferedAmount: () => ws.bufferedAmount,
            });
            ws.on(
              "message",
              (data: Buffer | ArrayBuffer | Buffer[], isBinary: boolean) => {
                const byteLength = Array.isArray(data)
                  ? data.reduce((sum, chunk) => sum + chunk.byteLength, 0)
                  : data.byteLength;
                if (byteLength > limit) {
                  ws.close(1009, "Message too big");
                  return;
                }
                const view = toBinaryView(data, byteLength);
                session.message(
                  isBinary
                    ? view
                    : Buffer.from(
                        view.buffer,
                        view.byteOffset,
                        view.byteLength,
                      ).toString("utf8"),
                );
              },
            );
            ws.on("close", () => session.close());
          });
        } catch {
          if (!socket.destroyed) socket.destroy();
        }
      })
      .catch(() => {
        socket.off("data", onPreUpgradeData);
        socket.off("close", onEarlyClose);
        if (!socketClosed && !socket.destroyed) {
          rejectBadUpgrade();
        }
      });

    return true;
  };
}
