import type { IncomingMessage, ServerResponse } from "node:http";
import type { Duplex } from "node:stream";
import { MAX_REQUEST_BODY_BYTES, MAX_WS_PAYLOAD_BYTES, type Gateway } from "../gateway/index.js";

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

function toRequest(req: IncomingMessage, body?: Uint8Array) {
  const headers = new Headers();
  for (const [name, value] of Object.entries(req.headers))
    for (const item of Array.isArray(value) ? value : value === undefined ? [] : [value]) headers.append(name, item);
  const url = new URL(req.url ?? "/", `http://${req.headers.host ?? "localhost"}`);
  return new Request(url.toString(), { method: req.method, headers, body: body?.byteLength ? body : undefined });
}
async function readBody(req: IncomingMessage, limit: number) {
  const chunks: Buffer[] = []; let size = 0;
  // Drain an oversized body instead of abandoning the stream, which would end the response early.
  for await (const chunk of req) {
    size += chunk.length;
    if (size <= limit) chunks.push(chunk);
  }
  return size > limit ? undefined : new Uint8Array(Buffer.concat(chunks));
}

/**
 * Node `http` request listener for a gateway; also works as Express or Connect middleware.
 * Mount it before any body parser so the raw body is still unread, or pass `rawBody`.
 */
export function nodeListener(gateway: Gateway, options: NodeListenerOptions = {}) {
  const limit = options.maxBodyBytes ?? MAX_REQUEST_BODY_BYTES;
  return async (req: IncomingMessage, res: ServerResponse) => {
    const parsed = options.rawBody?.(req);
    const body = req.method === "GET" || req.method === "HEAD"
      ? undefined
      : parsed ? (parsed.byteLength > limit ? undefined : parsed) : await readBody(req, limit);
    const response = body === undefined && req.method !== "GET" && req.method !== "HEAD"
      ? Response.json({ success: false, error: "Request body too large" }, { status: 413 })
      : await gateway.handle(toRequest(req, body));
    res.statusCode = response.status;
    response.headers.forEach((value, name) => res.setHeader(name, value));
    res.end(Buffer.from(await response.arrayBuffer()));
  };
}

/**
 * Node `upgrade` handler for a gateway over a `ws` server created with
 * `{ noServer: true, maxPayload: MAX_WS_PAYLOAD_BYTES }`.
 * Returns false for requests that are not SIMP sockets so the host can route them elsewhere.
 * The upgrade completes synchronously and the socket authorizes after opening, closing with 1008 on rejection.
 */
export function nodeUpgrade(gateway: Gateway, server: NodeWebSocketServer) {
  return (req: IncomingMessage, socket: Duplex, head: Buffer): boolean => {
    const session = gateway.accept(toRequest(req));
    if (!session) return false;
    server.handleUpgrade(req, socket, head, ws => {
      session.open({ send: data => ws.send(data), close: (code, reason) => ws.close(code, reason), bufferedAmount: () => ws.bufferedAmount });
      ws.on("message", (data: Buffer | ArrayBuffer | Buffer[], isBinary: boolean) => {
        const byteLength = Array.isArray(data)
          ? data.reduce((sum, chunk) => sum + chunk.byteLength, 0)
          : data.byteLength;
        if (byteLength > MAX_WS_PAYLOAD_BYTES) {
          ws.close(1009, "Message too big");
          return;
        }
        const bytes = Array.isArray(data) ? Buffer.concat(data) : Buffer.from(data as ArrayBuffer);
        session.message(isBinary ? new Uint8Array(bytes) : bytes.toString("utf8"));
      });
      ws.on("close", () => session.close());
    });
    return true;
  };
}
