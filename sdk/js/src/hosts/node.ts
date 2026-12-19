import type { IncomingMessage, ServerResponse } from "node:http";
import type { Duplex } from "node:stream";
import {
  MAX_MEDIUM_JSON_BODY_BYTES,
  MAX_REQUEST_BODY_BYTES,
  MAX_SCREEN_WS_PAYLOAD_BYTES,
  MAX_SMALL_JSON_BODY_BYTES,
  MAX_STREAM_BYTES,
  MAX_WS_PAYLOAD_BYTES,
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
  /**
   * The raw body when a body parser already consumed the stream, such as Express
   * `express.json({ verify })` keeping a copy. Return undefined to read the stream.
   */
  rawBody?: (req: IncomingMessage) => Uint8Array | undefined;
}

function buildHeaders(req: IncomingMessage) {
  const headers = new Headers();
  for (const [name, value] of Object.entries(req.headers))
    for (const item of Array.isArray(value) ? value : value === undefined ? [] : [value])
      headers.append(name, item);
  return headers;
}

function requestUrl(req: IncomingMessage) {
  return new URL(req.url ?? "/", `http://${req.headers.host ?? "localhost"}`);
}

function toRequest(req: IncomingMessage, body?: Uint8Array) {
  return new Request(requestUrl(req).toString(), {
    method: req.method,
    headers: buildHeaders(req),
    body: body?.byteLength ? body : undefined,
  });
}

function routePathParts(req: IncomingMessage): string[] {
  const pathname = requestUrl(req).pathname
    .replace(/^\/api\/v1\/sender(?=\/|$)/, "")
    .replace(/^\/gateway(?=\/|$)/, "");
  return pathname
    .split("/")
    .filter(Boolean)
    .map((p) => p.toLowerCase());
}

function streamPairKey(req: IncomingMessage): string | undefined {
  const pathname = requestUrl(req).pathname
    .replace(/^\/api\/v1\/sender(?=\/|$)/, "")
    .replace(/^\/gateway(?=\/|$)/, "");
  const parts = pathname.split("/").filter(Boolean);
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

function routeBodyLimit(req: IncomingMessage): number {
  const parts = routePathParts(req);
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
  let cancelled = false;
  let closed = Boolean((req as { closed?: boolean }).closed);
  let cleanupWait: (() => void) | undefined;
  return new ReadableStream<Uint8Array>(
    {
      async pull(controller) {
        while (!cancelled) {
          if (req.aborted || (req.destroyed && !req.complete)) {
            closed = true;
            controller.error(new Error("Request aborted"));
            return;
          }
          const chunk = req.read() as Buffer | null;
          if (chunk !== null) {
            if (chunk.byteLength > 0) {
              controller.enqueue(
                new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength),
              );
              return;
            }
            continue;
          }
          if (
            closed ||
            (req as { closed?: boolean }).closed ||
            req.destroyed ||
            req.readableEnded
          ) {
            closed = true;
            if (!req.complete) controller.error(new Error("Request truncated"));
            else controller.close();
            return;
          }
          try {
            await new Promise<void>((resolve, reject) => {
              const onReadable = () => {
                done();
                resolve();
              };
              const onEnd = () => {
                done();
                resolve();
              };
              const onAbort = () => {
                closed = true;
                done();
                reject(new Error("Request aborted"));
              };
              const onError = (err: Error) => {
                closed = true;
                done();
                reject(err);
              };
              const onClose = () => {
                closed = true;
                done();
                if (!req.complete) reject(new Error("Request closed before EOF"));
                else resolve();
              };
              const done = () => {
                cleanupWait = undefined;
                req.off("readable", onReadable);
                req.off("end", onEnd);
                req.off("aborted", onAbort);
                req.off("error", onError);
                req.off("close", onClose);
              };
              cleanupWait = () => {
                done();
                resolve();
              };
              req.on("readable", onReadable);
              req.on("end", onEnd);
              req.on("aborted", onAbort);
              req.on("error", onError);
              req.on("close", onClose);
            });
          } catch (err) {
            if (!cancelled) {
              controller.error(
                err instanceof Error ? err : new Error(String(err)),
              );
            }
            return;
          }
        }
      },
      cancel() {
        cancelled = true;
        cleanupWait?.();
        req.pause();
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

async function readBody(req: IncomingMessage, limit: number): Promise<Uint8Array> {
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
    const cleanup = () => {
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
  req.socket?.setTimeout?.(0);
  const ac = new AbortController();
  let readerClosed = false;
  const onReqAbort = () => {
    readerClosed = true;
    ac.abort();
  };
  const onReqClose = () => {
    if (!req.complete) {
      readerClosed = true;
      ac.abort();
    }
  };
  const onResClose = () => {
    if (!res.writableEnded) {
      readerClosed = true;
      ac.abort();
    }
  };
  req.on("aborted", onReqAbort);
  req.on("close", onReqClose);
  res.on("close", onResClose);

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
    if (response.status >= 400 && !req.complete) {
      const destroyReq = () => {
        if (!req.complete && !req.destroyed) req.destroy();
      };
      res.once("finish", destroyReq);
      res.once("close", destroyReq);
    }

    if (!response.body || req.method === "HEAD") {
      res.end();
      return;
    }

    if (req.method === "GET" && response.status === 200) {
      res.flushHeaders?.();
      const reader = response.body.getReader();
      try {
        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          if (res.destroyed || res.writableEnded) {
            await reader.cancel().catch(() => {});
            return;
          }
          const ok = res.write(
            Buffer.from(value.buffer, value.byteOffset, value.byteLength),
          );
          if (!ok) {
            await new Promise<void>((resolve, reject) => {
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
              };
              res.on("drain", onDrain);
              res.on("close", onClose);
              res.on("error", onError);
            });
          }
        }
        if (!res.destroyed && !res.writableEnded) {
          res.end();
        }
      } catch (err) {
        if (!readerClosed && !res.destroyed && !isCloseReq) {
          setRecentAbortedGet(pairKey, Date.now() + 50);
        }
        await reader.cancel().catch(() => {});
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
  }
}

/**
 * Node `http` request listener for a gateway; also works as Express or Connect middleware.
 * Mount it before any body parser so the raw body is still unread, or pass `rawBody`.
 */
export function nodeListener(gateway: Gateway, options: NodeListenerOptions = {}) {
  const limit = options.maxBodyBytes ?? MAX_REQUEST_BODY_BYTES;
  const recentAbortedGets = new Map<string, number>();
  return async (req: IncomingMessage, res: ServerResponse) => {
    const ignoreStreamError = () => {};
    req.on("error", ignoreStreamError);
    res.on("error", ignoreStreamError);

    try {
      const pairKey = streamPairKey(req);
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
      const effectiveLimit = Math.min(limit, routeBodyLimit(req));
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
          body = await readBody(req, effectiveLimit);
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
          err.status === 413 || !req.complete,
        );
        return;
      }
      sendNodeJsonError(
        req,
        res,
        500,
        { error: "Internal server error" },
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
 * The upgrade completes synchronously and the socket authorizes after opening, closing with 1008 on rejection.
 * Control and audio sockets enforce `MAX_WS_PAYLOAD_BYTES` (256 KiB) per frame while `/screen/` allows up to 2 MiB.
 */
export function nodeUpgrade(gateway: Gateway, server: NodeWebSocketServer) {
  return (req: IncomingMessage, socket: Duplex, head: Buffer): boolean => {
    const session = gateway.accept(toRequest(req));
    if (!session) return false;
    const limit = session.maxPayloadBytes ?? MAX_WS_PAYLOAD_BYTES;
    server.handleUpgrade(req, socket, head, ws => {
      session.open({ send: data => ws.send(data), close: (code, reason) => ws.close(code, reason), bufferedAmount: () => ws.bufferedAmount });
      ws.on("message", (data: Buffer | ArrayBuffer | Buffer[], isBinary: boolean) => {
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
            : Buffer.from(view.buffer, view.byteOffset, view.byteLength).toString("utf8"),
        );
      });
      ws.on("close", () => session.close());
    });
    return true;
  };
}
