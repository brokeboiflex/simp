import { readFileSync } from "node:fs";
import {
  createServer as createHttpServer,
  STATUS_CODES,
  type IncomingMessage,
  type ServerResponse,
} from "node:http";
import { createServer as createHttpsServer } from "node:https";
import type { AddressInfo } from "node:net";
import type { Duplex } from "node:stream";
import { WebSocketServer } from "ws";
import {
  MAX_SCREEN_BUFFERED_BYTES,
  MAX_SCREEN_WS_PAYLOAD_BYTES,
  MAX_STREAM_BYTES,
  MAX_WS_PAYLOAD_BYTES,
  STREAM_READER_INCOMPLETE,
  type Gateway,
  type GatewaySocket,
} from "../gateway/index.js";
import { nodeListener } from "./node.js";

export { MAX_STREAM_BYTES };

export type TlsMaterial =
  | string
  | Uint8Array
  | ArrayBuffer
  | { arrayBuffer(): Promise<ArrayBuffer> };

export interface BunServeOptions {
  hostname?: string;
  port?: number;
  maxBodyBytes?: number;
  tls?: {
    cert: TlsMaterial;
    key: TlsMaterial;
  };
}

export interface BunGatewayServer {
  readonly hostname: string;
  readonly port: number;
  readonly url: URL;
  fetch(request: Request): Promise<Response>;
  stop(closeActive?: boolean): Promise<void>;
}

function parseUpgradeHost(rawHost: string | string[] | undefined): string {
  if (rawHost === undefined) return "localhost";
  if (Array.isArray(rawHost)) {
    if (rawHost.length !== 1) throw new TypeError("Duplicate Host header");
    rawHost = rawHost[0];
  }
  const trimmed = (rawHost ?? "").trim();
  if (
    trimmed.length === 0 ||
    /[\s/\\?#@\u0000-\u001f\u007f]/.test(trimmed)
  ) {
    throw new TypeError("Invalid Host header");
  }
  const parsed = new URL(`http://${trimmed}`);
  if (
    parsed.pathname !== "/" ||
    parsed.username !== "" ||
    parsed.password !== "" ||
    parsed.search !== "" ||
    parsed.hash !== ""
  ) {
    throw new TypeError("Invalid Host header");
  }
  return parsed.host;
}

function buildUpgradeHeaders(req: IncomingMessage): Headers {
  const headers = new Headers();
  for (const [name, value] of Object.entries(req.headers)) {
    for (const item of Array.isArray(value) ? value : value === undefined ? [] : [value]) {
      headers.append(name, item);
    }
  }
  return headers;
}

function toUpgradeRequest(req: IncomingMessage): Request {
  const host = parseUpgradeHost(req.headers.host);
  const rawTarget = req.url ?? "/";
  let url: URL;
  if (rawTarget.startsWith("/")) {
    url = new URL(`http://${host}${rawTarget}`);
  } else if (/^https?:\/\//i.test(rawTarget)) {
    url = new URL(rawTarget);
  } else {
    throw new TypeError("Invalid request target");
  }
  return new Request(url.toString(), {
    method: "GET",
    headers: buildUpgradeHeaders(req),
  });
}

function toBinaryView(
  data: Buffer | ArrayBuffer | Buffer[],
  byteLength: number,
): Uint8Array {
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

async function resolveTlsMaterial(input: TlsMaterial): Promise<string | Buffer> {
  if (typeof input === "string") {
    return input.includes("-----BEGIN ") ? input : readFileSync(input);
  }
  if (input instanceof Uint8Array) {
    return Buffer.isBuffer(input)
      ? input
      : Buffer.from(input.buffer, input.byteOffset, input.byteLength);
  }
  if (input instanceof ArrayBuffer) {
    return Buffer.from(input);
  }
  return Buffer.from(await input.arrayBuffer());
}

/**
 * Starts a live TCP/TLS HTTP + WebSocket server for `gateway` on Bun (or Node) with
 * real bidirectional TCP backpressure (`node:http`/`node:https` + built-in `ws`).
 *
 * Prefer `serveBun` over `Bun.serve(bunHandlers(gateway))` for live TCP servers on Bun:
 * `Bun.serve`'s Fetch `Response` sink buffers multi-hundred-megabyte `/streams/` transfers
 * in RAM instead of propagating TCP backpressure from stalled readers.
 */
export async function serveBun(
  gateway: Gateway,
  options: BunServeOptions = {},
): Promise<BunGatewayServer> {
  const hostname = options.hostname ?? "127.0.0.1";
  const requestedPort = options.port ?? 3000;
  if (
    !Number.isInteger(requestedPort) ||
    requestedPort < 0 ||
    requestedPort > 65535
  ) {
    throw new RangeError(`Invalid port: ${String(options.port)}`);
  }

  let stopped = false;
  let forceClosed = false;
  let closePromise: Promise<void> | undefined;

  const rawListener = nodeListener(gateway, {
    maxBodyBytes: options.maxBodyBytes ?? MAX_STREAM_BYTES,
  });
  let activeHttpRequests = 0;
  const inFlightResponses = new Set<ServerResponse>();
  const httpDrainWaiters = new Set<() => void>();
  const listener = (req: IncomingMessage, res: ServerResponse) => {
    if (stopped) {
      const body = Buffer.from(
        JSON.stringify({ success: false, error: "Server stopping" }),
        "utf8",
      );
      try {
        res.writeHead(503, "Service Unavailable", {
          "Content-Type": "application/json; charset=utf-8",
          "Content-Length": String(body.byteLength),
          Connection: "close",
        });
        res.end(body);
      } catch {
        req.socket?.destroy();
      }
      return;
    }
    activeHttpRequests++;
    inFlightResponses.add(res);
    let released = false;
    const release = () => {
      if (released) return;
      released = true;
      inFlightResponses.delete(res);
      activeHttpRequests = Math.max(0, activeHttpRequests - 1);
      if (stopped) {
        srv.closeIdleConnections?.();
      }
      if (activeHttpRequests === 0 && httpDrainWaiters.size > 0) {
        for (const notify of [...httpDrainWaiters]) notify();
        httpDrainWaiters.clear();
      }
    };
    res.once("finish", release);
    res.once("close", release);
    rawListener(req, res);
  };
  const srv = options.tls
    ? createHttpsServer(
        {
          cert: await resolveTlsMaterial(options.tls.cert),
          key: await resolveTlsMaterial(options.tls.key),
        },
        listener,
      )
    : createHttpServer(listener);
  srv.requestTimeout = 0;

  const openSockets = new Set<Duplex>();
  const trackSocket = (sock: Duplex) => {
    openSockets.add(sock);
    sock.on("close", () => openSockets.delete(sock));
  };
  srv.on("connection", trackSocket);
  if (options.tls) {
    srv.on("secureConnection", trackSocket);
  }

  const wss = new WebSocketServer({
    noServer: true,
    maxPayload: MAX_SCREEN_WS_PAYLOAD_BYTES,
  });

  const writeUpgradeHttpRejection = (
    socket: Duplex,
    status: number,
    bodyText: string,
    contentType = "application/json; charset=utf-8",
  ) => {
    // Bun's node:http assigns `socket._httpMessage = ServerResponse` right after
    // synchronous `server.emit("upgrade", ...)` returns; deferring by one microtask
    // lets `bunRes.writeHead(...)` emit a clean RFC 9112 status line + headers.
    queueMicrotask(() => {
      const reasonPhrase = STATUS_CODES[status] ?? "Error";
      const bodyBuf = Buffer.from(bodyText, "utf8");
      const bunRes = (socket as Duplex & { _httpMessage?: ServerResponse })
        ._httpMessage;
      if (bunRes && !bunRes.headersSent && !bunRes.writableEnded) {
        try {
          bunRes.writeHead(status, reasonPhrase, {
            "Content-Type": contentType,
            "Content-Length": String(bodyBuf.byteLength),
            Connection: "close",
          });
          bunRes.end(bodyBuf);
          return;
        } catch {
          // Fall through to raw socket write / destroy.
        }
      }
      try {
        socket.end(
          `HTTP/1.1 ${status} ${reasonPhrase}\r\nContent-Type: ${contentType}\r\nContent-Length: ${bodyBuf.byteLength}\r\nConnection: close\r\n\r\n${bodyText}`,
        );
        const t = setTimeout(() => {
          if (!socket.destroyed) socket.destroy();
        }, 2_000);
        (t as { unref?: () => void }).unref?.();
      } catch {
        if (!socket.destroyed) socket.destroy();
      }
    });
  };

  const rejectJsonUpgrade = (socket: Duplex, status: number, errorMsg: string) =>
    writeUpgradeHttpRejection(
      socket,
      status,
      JSON.stringify({ success: false, error: errorMsg }),
    );

  srv.on("upgrade", (req, socket, head) => {
    socket.on("error", () => {
      if (!socket.destroyed) socket.destroy();
    });
    trackSocket(socket);

    if ((req.method ?? "GET").toUpperCase() !== "GET") {
      rejectJsonUpgrade(socket, 405, "Method not allowed");
      return;
    }

    let upgradeReq: Request;
    try {
      upgradeReq = toUpgradeRequest(req);
    } catch {
      rejectJsonUpgrade(socket, 400, "Bad request");
      return;
    }

    let session: GatewaySocket | undefined;
    try {
      session = gateway.accept(upgradeReq);
    } catch {
      rejectJsonUpgrade(socket, 400, "Bad request");
      return;
    }
    if (!session) {
      rejectJsonUpgrade(socket, 404, "Not found");
      return;
    }

    void (async () => {
      let rejected: Response | undefined;
      try {
        rejected = await session.authorize();
      } catch {
        rejectJsonUpgrade(socket, 500, "Internal server error");
        return;
      }
      if (rejected) {
        let text = "";
        try {
          text = await rejected.text();
        } catch {
          text = JSON.stringify({ success: false, error: "Request rejected" });
        }
        const ct =
          rejected.headers.get("content-type") ??
          "application/json; charset=utf-8";
        writeUpgradeHttpRejection(socket, rejected.status, text, ct);
        return;
      }
      if (stopped || socket.destroyed) return;
      const limit = session.maxPayloadBytes ?? MAX_WS_PAYLOAD_BYTES;
      try {
        wss.handleUpgrade(req, socket, head, (ws) => {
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
    })();
  });

  await new Promise<void>((resolve, reject) => {
    const onError = (err: Error) => {
      srv.off("listening", onListening);
      reject(err);
    };
    const onListening = () => {
      srv.off("error", onError);
      resolve();
    };
    srv.once("error", onError);
    srv.once("listening", onListening);
    srv.listen(requestedPort, hostname);
  });

  const addr = srv.address() as AddressInfo | string | null;
  const port =
    typeof addr === "object" && addr !== null ? addr.port : requestedPort;
  const boundHost = hostname || "127.0.0.1";
  const hostForUrl =
    boundHost.includes(":") && !boundHost.startsWith("[")
      ? `[${boundHost}]`
      : boundHost;
  const scheme = options.tls ? "https" : "http";
  const url = new URL(`${scheme}://${hostForUrl}:${port}/`);
  const handlers = bunHandlers(gateway);

  return {
    hostname: boundHost,
    port,
    url,
    async fetch(request: Request): Promise<Response> {
      return (
        (await handlers.fetch(request)) ??
        Response.json(
          { success: false, error: "Upgrade failed" },
          { status: 400 },
        )
      );
    },
    async stop(closeActive = false): Promise<void> {
      const firstStop = !stopped;
      stopped = true;
      if (firstStop) {
        void gateway.drain?.(0);
        wss.close();
        if (srv.listening) {
          closePromise = new Promise<void>((resolve) => {
            srv.close(() => resolve());
          });
        } else {
          closePromise = Promise.resolve();
        }
      }
      if (!closeActive) {
        for (const activeRes of inFlightResponses) {
          if (!activeRes.headersSent) {
            try {
              activeRes.setHeader("Connection", "close");
            } catch {
              // Ignore header errors on responses already finalizing.
            }
          }
        }
        if (firstStop) {
          srv.closeIdleConnections?.();
        }
        if (activeHttpRequests > 0) {
          await new Promise<void>((resolve) => {
            httpDrainWaiters.add(resolve);
          });
        }
        srv.closeIdleConnections?.();
        return;
      }
      if (!forceClosed) {
        forceClosed = true;
        for (const client of wss.clients) {
          try {
            client.terminate();
          } catch {
            try {
              client.close();
            } catch {
              // Ignore already-closed WebSocket clients.
            }
          }
        }
        srv.closeAllConnections?.();
        for (const sock of [...openSockets]) {
          if (!sock.destroyed) sock.destroy();
        }
        openSockets.clear();
      }
      (srv as { unref?: () => void }).unref?.();
      // Bun 1.3.9's node:http Server may never invoke srv.close()'s callback
      // after a WebSocket upgrade even once every socket is destroyed; cap the wait.
      let forceTimer: ReturnType<typeof setTimeout> | undefined;
      await Promise.race([
        closePromise ?? Promise.resolve(),
        new Promise<void>((resolve) => {
          forceTimer = setTimeout(resolve, 100);
          (forceTimer as { unref?: () => void }).unref?.();
        }),
      ]);
      if (forceTimer !== undefined) clearTimeout(forceTimer);
    },
  };
}

/** The parts of Bun's ServerWebSocket and Server the gateway uses, typed structurally so the SDK needs no Bun types. */
interface BunSocket {
  data: GatewaySocket;
  send(data: string | Uint8Array): unknown;
  close(code?: number, reason?: string): void;
  getBufferedAmount(): number;
}
interface BunServer {
  upgrade(request: Request, options: { data: GatewaySocket }): boolean;
  timeout?(request: Request, seconds: number): void;
  requestIP?(request: Request): unknown;
}

function streamPairKey(request: Request): string | undefined {
  let rawSegments: string[];
  try {
    rawSegments = new URL(request.url)
      .pathname.split("/")
      .filter(Boolean)
      .map((seg) => decodeURIComponent(seg));
  } catch {
    return undefined;
  }
  let parts = rawSegments;
  if (
    parts.length >= 3 &&
    parts[0]?.toLowerCase() === "api" &&
    parts[1]?.toLowerCase() === "v1" &&
    parts[2]?.toLowerCase() === "sender"
  ) {
    parts = parts.slice(3);
  } else if (parts.length >= 1 && parts[0]?.toLowerCase() === "gateway") {
    parts = parts.slice(1);
  }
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

function hasConnectionClose(value: string | null | undefined): boolean {
  if (!value) return false;
  return value
    .split(",")
    .some((token) => token.trim().toLowerCase() === "close");
}

function withConnectionClose(response: Response): Response {
  if (hasConnectionClose(response.headers.get("connection"))) {
    return response;
  }
  const headers = new Headers(response.headers);
  headers.set("Connection", "close");
  return new Response(response.body, {
    status: response.status,
    headers,
  });
}

async function waitForBunTcpAbort(
  request: Request,
  server: BunServer,
  onAborted?: () => void,
): Promise<boolean> {
  server.timeout!(request, 1);
  if (request.signal.aborted) {
    onAborted?.();
    return false;
  }
  let timedOut = false;
  await new Promise<void>((resolve) => {
    const onAbort = () => {
      clearTimeout(fallback);
      onAborted?.();
      resolve();
    };
    const fallback = setTimeout(() => {
      timedOut = true;
      request.signal.removeEventListener("abort", onAbort);
      resolve();
    }, 10_000);
    (fallback as { unref?: () => void }).unref?.();
    request.signal.addEventListener("abort", onAbort, { once: true });
  });
  return timedOut;
}

function tcpAbortStreamResponse(
  request: Request,
  server: BunServer,
  abortErr: Error,
): Response {
  const stream = new ReadableStream<Uint8Array>(
    {
      async pull(controller) {
        const timedOut = await waitForBunTcpAbort(request, server);
        if (timedOut) {
          controller.error(abortErr);
        }
      },
    },
    { highWaterMark: 0 },
  );
  return new Response(stream, {
    status: 200,
    headers: {
      "Content-Type": "application/octet-stream",
      "Cache-Control": "no-store",
      Connection: "close",
    },
  });
}

/**
 * `Bun.serve({ fetch, websocket })` handlers for Fetch-only routers and in-process `.fetch` calls.
 * Sockets are authorized before the upgrade.
 *
 * For live TCP servers on Bun, prefer {@link serveBun}: `Bun.serve`'s Fetch `Response` sink buffers
 * streams in RAM without propagating TCP backpressure from stalled readers.
 */
export function bunHandlers(gateway: Gateway) {
  const recentAbortedGets = new Map<string, number>();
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

  return {
    async fetch(request: Request, server?: BunServer): Promise<Response | undefined> {
      const socket = gateway.accept(request);
      if (!socket) {
        const pairKey = streamPairKey(request);
        const isLiveStream =
          pairKey !== undefined &&
          Boolean(server?.timeout && server.requestIP?.(request));
        if (isLiveStream) {
          server!.timeout!(request, 0);
        }
        const response = await gateway.handle(request);
        if (isLiveStream && request.method === "GET") {
          const isCloseReq = hasConnectionClose(
            request.headers.get("connection"),
          );
          const now = Date.now();
          sweepRecentAbortedGets(now);
          if (
            !isCloseReq &&
            response.status === 409 &&
            recentAbortedGets.has(pairKey!)
          ) {
            recentAbortedGets.delete(pairKey!);
            return tcpAbortStreamResponse(
              request,
              server!,
              new Error("Stream truncated"),
            );
          }
          if (response.status === 200 && response.body) {
            const rawCl = response.headers.get("content-length");
            const expectedGetBytes =
              rawCl !== null && /^\d+$/.test(rawCl.trim())
                ? Number(rawCl.trim())
                : undefined;
            let pulledBytes = 0;
            let upstreamDone = false;
            const upstream = response.body.getReader();
            const wrapped = new ReadableStream<Uint8Array>(
              {
                async pull(controller) {
                  try {
                    const { done, value } = await upstream.read();
                    if (done) {
                      upstreamDone = true;
                      upstream.releaseLock();
                      controller.close();
                      return;
                    }
                    pulledBytes += value.byteLength;
                    controller.enqueue(value);
                  } catch (err) {
                    const abortErr =
                      err instanceof Error ? err : new Error(String(err));
                    if (request.signal.aborted) {
                      controller.error(abortErr);
                      return;
                    }
                    // Bun's chunked HTTP streamer writes a normal `0\r\n\r\n` trailer if a
                    // response ReadableStream errors directly; setting a 1s request timeout
                    // while holding pull() open forces a TCP abort (ECONNRESET) instead.
                    if (!isCloseReq) {
                      setRecentAbortedGet(pairKey!, Date.now() + 6000);
                    }
                    const timedOut = await waitForBunTcpAbort(
                      request,
                      server!,
                      () => {
                        if (!isCloseReq) {
                          // Guard briefly post-reset against Bun HTTP/1.1 warm keep-alive GET auto-retry.
                          setRecentAbortedGet(pairKey!, Date.now() + 50);
                        }
                      },
                    );
                    if (timedOut) {
                      if (!isCloseReq) {
                        recentAbortedGets.delete(pairKey!);
                      }
                      controller.error(abortErr);
                    }
                  }
                },
                cancel(reason) {
                  const satisfied =
                    upstreamDone ||
                    (expectedGetBytes !== undefined &&
                      pulledBytes >= expectedGetBytes);
                  return upstream
                    .cancel(satisfied ? reason : STREAM_READER_INCOMPLETE)
                    .catch(() => {});
                },
              },
              { highWaterMark: 0 },
            );
            const headers = new Headers(response.headers);
            headers.set("Connection", "close");
            return new Response(wrapped, {
              status: response.status,
              headers,
            });
          }
        }
        return pairKey !== undefined ? withConnectionClose(response) : response;
      }
      const rejected = await socket.authorize();
      if (rejected) return rejected;
      if (server?.upgrade(request, { data: socket })) return undefined;
      return Response.json({ success: false, error: "Upgrade failed" }, { status: 400 });
    },
    websocket: {
      maxPayloadLength: MAX_SCREEN_WS_PAYLOAD_BYTES,
      idleTimeout: 90,
      backpressureLimit: MAX_SCREEN_BUFFERED_BYTES,
      open(ws: BunSocket) {
        ws.data.open({ send: data => { ws.send(data); }, close: (code, reason) => ws.close(code, reason), bufferedAmount: () => ws.getBufferedAmount() });
      },
      message(ws: BunSocket, message: string | Uint8Array) {
        const limit = ws.data.maxPayloadBytes ?? MAX_WS_PAYLOAD_BYTES;
        const byteLength =
          typeof message === "string"
            ? Buffer.byteLength(message, "utf8")
            : message.byteLength;
        if (byteLength > limit) {
          ws.close(1009, "Message too big");
          return;
        }
        ws.data.message(message);
      },
      close(ws: BunSocket) { ws.data.close(); },
    },
  };
}
