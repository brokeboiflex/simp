/**
 * Admin client for a SIMP gateway's HTTP API (spec/openapi.yaml). It sends the
 * server secret on every request and unwraps the `{ data }` envelope, so it
 * works against any host that implements the spec, not only the reference ones.
 */

export type Fetch = (request: Request) => Response | Promise<Response>;
export type OpenSocket = (
  url: string,
  headers: Record<string, string>,
) => WebSocket;

export interface ClientOptions {
  /** Base URL the API is mounted at, e.g. `https://gw.example/api/v1/sender/`. */
  url: string;
  /** Server secret; omitted only for unauthenticated routes such as `/health`. */
  secret?: string;
  /** Request transport. Defaults to the global `fetch`. */
  fetch?: Fetch;
  /** Binary WebSocket transport for routes like `/devices/{id}/screen/{sessionId}`. */
  openSocket?: OpenSocket;
  /** Give up on a request after this long. Default 30 s. */
  timeoutMs?: number;
}

type Query = Record<string, string | number | undefined>;

export interface StreamUploadOutcome {
  streamId: string;
  bytes: number;
}

export interface Client {
  readonly url: string;
  request(
    method: string,
    path: string,
    options?: { query?: Query; body?: unknown },
  ): Promise<unknown>;
  /** Opens a binary download stream against `/devices/{id}/streams/{streamId}`. */
  getStream(
    path: string,
    options?: { signal?: AbortSignal },
  ): Promise<ReadableStream<Uint8Array>>;
  /** Streams binary bytes to `/devices/{id}/streams/{streamId}` and awaits receiver EOF. */
  putStream(
    path: string,
    body: ReadableStream<Uint8Array> | Uint8Array,
    options?: { contentLength?: number; signal?: AbortSignal },
  ): Promise<StreamUploadOutcome>;
  /** Opens a binary WebSocket against a gateway route, sending `x-server-secret` when configured. */
  openSocket(path: string): WebSocket;
}

/** A non-2xx gateway response. `message` is the API's `error` field when present. */
export class SimpError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message);
    this.name = "SimpError";
  }
}

export function createClient({
  url,
  secret,
  fetch: send = (request) =>
    fetch(
      request,
      request.headers.get("connection")?.toLowerCase() === "close"
        ? { keepalive: false }
        : undefined,
    ),
  openSocket: connectSocket = (socketUrl, headers) =>
    new (globalThis.WebSocket as any)(socketUrl, { headers }) as WebSocket,
  timeoutMs = 30_000,
}: ClientOptions): Client {
  const base = url.endsWith("/") ? url : `${url}/`;
  try {
    new URL(base);
  } catch {
    throw new ConfigError(`gateway URL "${url}" is not a valid URL`);
  }
  // Header-safe text only. The value is never echoed: runtime header errors would print it.
  if (secret !== undefined && !/^[\x20-\x7e]+$/.test(secret))
    throw new ConfigError(
      "SERVER_SECRET contains characters that are not valid in an HTTP header",
    );

  function throwForRedirect(response: Response): never {
    const location = response.headers.get("location") ?? "another URL";
    throw new SimpError(
      response.status,
      `redirected to ${location}; set the gateway URL to the final API base URL`,
    );
  }

  function throwForHttpError(response: Response, text: string, parsed: any): never {
    let message =
      typeof parsed?.error === "string"
        ? parsed.error
        : text.replace(/\s+/g, " ").trim().slice(0, 200) ||
          response.statusText;
    if ((response.status === 401 || response.status === 403) && !secret)
      message += " (SERVER_SECRET is not set)";
    throw new SimpError(response.status, message);
  }

  return {
    url: base,
    async request(method, path, { query, body } = {}) {
      const target = new URL(path, base);
      for (const [key, value] of Object.entries(query ?? {}))
        if (value !== undefined) target.searchParams.set(key, String(value));
      const headers: Record<string, string> = {};
      if (secret) headers["x-server-secret"] = secret;
      if (body !== undefined) headers["Content-Type"] = "application/json";
      const request = new Request(target.href, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
        // Following would resend the secret to the new origin and turn a POST into a GET.
        redirect: "manual",
        signal: AbortSignal.timeout(timeoutMs),
      });
      let response: Response;
      let text: string;
      try {
        response = await send(request);
        text = await response.text();
      } catch (error) {
        const reason = request.signal.aborted
          ? `no answer within ${timeoutMs / 1000} s`
          : error instanceof Error
            ? error.message
            : String(error);
        throw new Error(`cannot reach ${base}: ${reason}`);
      }
      let parsed: any;
      try {
        parsed = text ? JSON.parse(text) : undefined;
      } catch {
        parsed = undefined;
      }
      if (response.status >= 300 && response.status < 400) {
        throwForRedirect(response);
      }
      if (!response.ok) {
        throwForHttpError(response, text, parsed);
      }
      // Every SIMP route answers { data }; anything else is not a SIMP API, e.g. a wrong mount prefix.
      if (!parsed || typeof parsed !== "object" || !("data" in parsed))
        throw new Error(
          `HTTP ${response.status} from ${target.origin}${target.pathname} is not a SIMP API response; check the gateway URL`,
        );
      return parsed.data;
    },
    async getStream(path, { signal } = {}) {
      const target = new URL(path, base);
      const headers: Record<string, string> = {
        Connection: "close",
      };
      if (secret) headers["x-server-secret"] = secret;
      const request = new Request(target.href, {
        method: "GET",
        headers,
        redirect: "manual",
        signal,
      });
      let response: Response;
      try {
        response = await send(request);
      } catch (error) {
        if (signal?.aborted && signal.reason instanceof Error) {
          throw signal.reason;
        }
        const reason =
          error instanceof Error ? error.message : String(error);
        throw new Error(`cannot reach ${base}: ${reason}`);
      }
      if (response.status >= 300 && response.status < 400) {
        throwForRedirect(response);
      }
      if (!response.ok) {
        if (signal?.aborted && signal.reason instanceof Error) {
          throw signal.reason;
        }
        const text = await response.text().catch(() => "");
        let parsed: any;
        try {
          parsed = text ? JSON.parse(text) : undefined;
        } catch {
          parsed = undefined;
        }
        throwForHttpError(response, text, parsed);
      }
      const ct = response.headers.get("content-type") ?? "";
      if (
        !response.body ||
        !/^application\/octet-stream(?:\s*;|$)/i.test(ct.trim())
      ) {
        if (response.body) await response.body.cancel().catch(() => {});
        throw new Error(
          `HTTP ${response.status} from ${target.origin}${target.pathname} is not a SIMP binary stream response; check the gateway URL`,
        );
      }
      return response.body;
    },
    async putStream(path, body, { contentLength, signal } = {}) {
      const target = new URL(path, base);
      const headers: Record<string, string> = {
        "Content-Type": "application/octet-stream",
        Connection: "close",
      };
      if (secret) headers["x-server-secret"] = secret;
      if (contentLength !== undefined) {
        headers["Content-Length"] = String(contentLength);
      }
      const init: RequestInit & { duplex?: "half" } = {
        method: "PUT",
        headers,
        body: body instanceof Uint8Array ? Buffer.from(body.buffer, body.byteOffset, body.byteLength) : body,
        redirect: "manual",
        signal,
      };
      if (!(body instanceof Uint8Array)) {
        init.duplex = "half";
      }
      const request = new Request(target.href, init);
      let response: Response;
      let text: string;
      try {
        response = await send(request);
        text = await response.text();
      } catch (error) {
        if (signal?.aborted && signal.reason instanceof Error) {
          throw signal.reason;
        }
        const reason =
          error instanceof Error ? error.message : String(error);
        throw new Error(`cannot reach ${base}: ${reason}`);
      }
      let parsed: any;
      try {
        parsed = text ? JSON.parse(text) : undefined;
      } catch {
        parsed = undefined;
      }
      if (response.status >= 300 && response.status < 400) {
        throwForRedirect(response);
      }
      if (!response.ok) {
        if (signal?.aborted && signal.reason instanceof Error) {
          throw signal.reason;
        }
        throwForHttpError(response, text, parsed);
      }
      if (!parsed || typeof parsed !== "object" || !("data" in parsed)) {
        throw new Error(
          `HTTP ${response.status} from ${target.origin}${target.pathname} is not a SIMP API response; check the gateway URL`,
        );
      }
      return parsed.data as StreamUploadOutcome;
    },
    openSocket(path) {
      const target = new URL(path, base);
      target.protocol = target.protocol === "https:" ? "wss:" : "ws:";
      if (target.hostname === "0.0.0.0") {
        target.hostname = "127.0.0.1";
      } else if (target.hostname === "[::]" || target.hostname === "::") {
        target.hostname = "[::1]";
      }
      const headers: Record<string, string> = {};
      if (secret) headers["x-server-secret"] = secret;
      const ws = connectSocket(target.href, headers);
      try {
        ws.binaryType = "arraybuffer";
      } catch {
        // Custom WebSocket implementations may expose a read-only binaryType.
      }
      return ws;
    },
  };
}

/** Bad local configuration (URL, secret), found before any request is sent. */
export class ConfigError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "ConfigError";
  }
}

/** One-line description shared by the CLI's stderr and MCP's error results. */
export function describeError(error: unknown): string {
  if (error instanceof SimpError)
    return `HTTP ${error.status}: ${error.message}`;
  return error instanceof Error ? error.message : String(error);
}
