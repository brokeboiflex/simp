import {
  MAX_SCREEN_BUFFERED_BYTES,
  MAX_SCREEN_WS_PAYLOAD_BYTES,
  MAX_STREAM_BYTES,
  MAX_WS_PAYLOAD_BYTES,
  type Gateway,
  type GatewaySocket,
} from "../gateway/index.js";

export { MAX_STREAM_BYTES };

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
  const pathname = new URL(request.url).pathname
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

/** `Bun.serve({ fetch, websocket })` handlers for a gateway. Sockets are authorized before the upgrade. */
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
            const upstream = response.body.getReader();
            const wrapped = new ReadableStream<Uint8Array>(
              {
                async pull(controller) {
                  try {
                    const { done, value } = await upstream.read();
                    if (done) {
                      upstream.releaseLock();
                      controller.close();
                      return;
                    }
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
                  return upstream.cancel(reason).catch(() => {});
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
