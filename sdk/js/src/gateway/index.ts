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
  object,
  wakeMessage,
  type CommandInput,
  type DeviceEvent,
  type ResultInput,
  type Scope,
  type StateStore,
} from "../core/control.js";
import { HttpError, toResponse } from "../errors.js";
import { FcmClient, type FcmConfig } from "../fcm.js";
import { MAX_MMS_BYTES } from "../mms.js";
import { createSender, type Sender, type SenderConfig } from "../sender.js";
import { canonicalId } from "../utils.js";
import { enqueueDeviceEventWebhook } from "../webhooks.js";
import { publicData, smsRoutes } from "./sms-routes.js";

export { publicData };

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
}

/** Request body limit for hosts: base64 of the largest MMS (5 MiB decoded) plus 128 KiB for the rest of the JSON. */
export const MAX_REQUEST_BODY_BYTES = Math.ceil(MAX_MMS_BYTES / 3) * 4 + 131072;

/** WebSocket payload limit for hosts: fits a max-size 128 KiB command result plus framing overhead. */
export const MAX_WS_PAYLOAD_BYTES = 262144;

/** The host's WebSocket connection, whatever library provides it. */
export interface SocketPeer {
  send(data: string | Uint8Array): void;
  close(code?: number, reason?: string): void;
  bufferedAmount(): number;
}

/**
 * One phone control socket or raw-audio socket. A host either awaits `authorize()` and
 * rejects with its HTTP response before upgrading, or upgrades at once and lets `open()`
 * authorize, which closes the socket with 1008 on rejection.
 */
export interface GatewaySocket {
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
  channel: "control" | "audio";
  callId?: string;
  lastSeen: number;
  chain: Promise<void>;
  peer?: SocketPeer;
}

const HEARTBEAT_MS = 75000;
const resultInput = (body: Record<string, any>): ResultInput => ({
  commandId: body.commandId,
  status: body.status,
  ...(body.result !== undefined ? { result: body.result } : {}),
  ...(body.error !== undefined ? { error: body.error } : {}),
});
const json = (data: unknown, status = 200) =>
  Response.json({ data }, { status });
const errorResponse = (error: unknown) => {
  if (error instanceof SyntaxError)
    return Response.json({ error: "Invalid JSON" }, { status: 400 });
  if (!(error instanceof HttpError))
    console.error(
      "SIMP request failed:",
      error instanceof Error ? error.name : "unknown",
    );
  const { status, body } =
    error instanceof HttpError
      ? toResponse(error)
      : { status: 500, body: { error: "Internal server error" } };
  return Response.json(body, { status });
};
// Accepted under the reference prefixes so existing saved phone base URLs keep working.
function routeParts(request: Request) {
  const url = new URL(request.url);
  const path = url.pathname.replace(/^\/api\/v1\/sender(?=\/|$)/, "").replace(/^\/gateway(?=\/|$)/, "");
  // IDs match case-insensitively (spec/data-model.md); an audio callId is the phone's own string.
  const parts = path
    .split("/")
    .filter(Boolean)
    .map((p, i, all) => (i === 3 && all[2] === "audio" ? p : canonicalId(p)));
  return { url, path, parts };
}

/** Framework-neutral SIMP gateway: REST over Fetch Request/Response and WebSockets over `SocketPeer`. */
export function createGateway(config: GatewayConfig): Gateway {
  if (!config.serverSecret) throw new Error("SERVER_SECRET is required");
  const control = new ControlPlane(config.stores.devices, config.state);
  control.onEvent = async (deviceId, event) => {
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
  const sockets = new Map<string, Session>();
  const activeCalls = new Map<string, { callId: string; mode: string }>();
  const audio = new Map<string, { device?: Session; consumer?: Session }>();
  const sender: Sender = createSender({
    ...config,
    smsTransport: createCommandTransport(control),
  });
  const live = (session?: Session) =>
    Boolean(session?.peer && Date.now() - session.lastSeen <= HEARTBEAT_MS);
  async function deliver(deviceId: string) {
    const session = sockets.get(deviceId);
    if (!live(session)) return false;
    for (const command of await control.pending(deviceId))
      session!.peer!.send(JSON.stringify(command));
    return true;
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
    pair?.device?.peer?.close(1000, "Call ended");
    pair?.consumer?.peer?.close(1000, "Call ended");
  }
  control.onGrantsChanged = (deviceId, grants) => {
    deviceId = canonicalId(deviceId);
    const session = sockets.get(deviceId);
    session?.peer?.send(
      JSON.stringify({
        kind: "ready",
        grants,
        capabilities: [],
        health: {},
        lastSeenAt: Date.now(),
      }),
    );
    session?.peer?.close(1000, "Authorization changed; reconnect");
    for (const [id, pair] of audio)
      if (id.startsWith(deviceId + ":")) {
        pair.device?.peer?.close();
        pair.consumer?.peer?.close();
        audio.delete(id);
      }
    activeCalls.delete(deviceId);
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
    control.onGrantsChanged(deviceId, []);
    return device;
  };
  const timer = setInterval(() => {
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
      !(resource === "socket" || resource === "audio")
    )
      return undefined;
    if (
      request.method !== "GET" ||
      request.headers.get("upgrade")?.toLowerCase() !== "websocket"
    )
      return undefined;
    const deviceId = parts[1];
    let authorized: Promise<Session> | undefined;
    let opened: Session | undefined;
    let closed = false;
    async function authorizeSession(): Promise<Session> {
      const consumer =
        resource === "audio" &&
        verifyServerSecret(request, config.serverSecret);
      const key = consumer ? "" : await deviceAuth(request, deviceId);
      await control.requireEnabled(deviceId);
      const callId = parts[3];
      if (resource === "socket" && parts.length !== 3)
        throw new HttpError(404, "Not found");
      if (resource === "audio") {
        if (parts.length !== 4 || !callId || callId.length > 128)
          throw new HttpError(400, "Invalid call id");
        const caps = await control.capabilities(deviceId);
        if (!caps.grants.includes("voice"))
          throw new HttpError(403, "Voice is not granted");
        const active = activeCalls.get(deviceId);
        if (
          !live(sockets.get(deviceId)) ||
          active?.callId !== callId ||
          active.mode !== "raw"
        )
          throw new HttpError(
            409,
            "Raw call is not active on the current connection",
          );
        const pair = audio.get(`${deviceId}:${callId}`);
        if (consumer ? pair?.consumer : pair?.device)
          throw new HttpError(409, "Audio peer already attached");
      }
      return {
        deviceId,
        key,
        channel: resource === "socket" ? "control" : "audio",
        role: consumer ? "consumer" : "device",
        callId,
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
      const id = `${session.deviceId}:${session.callId}`;
      const pair = audio.get(id) ?? {};
      if (pair[session.role]) {
        peer.close(1008, "Audio peer already attached");
        return;
      }
      pair[session.role] = session;
      audio.set(id, pair);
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
      const id = `${session.deviceId}:${session.callId}`;
      const pair = audio.get(id);
      if (pair?.[session.role] !== session) return;
      audio.delete(id);
      (session.role === "device" ? pair.consumer : pair.device)?.peer?.close(
        1000,
        "Audio peer disconnected",
      );
    }
    // Frames that arrive while a host-upgraded socket is still authorizing wait for it, in order.
    let pending: Promise<Session | undefined> = Promise.resolve(undefined);
    return {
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
            peer.close(1008, "Unauthorized");
            return undefined;
          },
        );
      },
      message(data) {
        pending.then((session) => {
          if (!session) return;
          if (session.channel === "audio") {
            if (typeof data === "string" || data.byteLength !== 320) {
              session.peer!.close(1008, "Expected 320-byte PCM frame");
              return;
            }
            const pair = audio.get(`${session.deviceId}:${session.callId}`);
            const peer =
              session.role === "device" ? pair?.consumer : pair?.device;
            if (peer?.peer && peer.peer.bufferedAmount() < 64000)
              peer.peer.send(data);
            return;
          }
          session.chain = session.chain
            .then(() => controlFrame(session, data))
            .catch(() => {
              session.peer!.close(
                1008,
                "Invalid or unauthorized control frame",
              );
            });
        });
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
        const body = await req.json();
        object(body);
        return json(await control.enrollment(body.scopes));
      }
      if (parts[0] === "devices" && parts.length === 1 && method === "POST") {
        const body = await req.json();
        object(body);
        const enrollment: { scopes: Scope[]; metadata: Record<string, unknown> | null } = verifyServerSecret(req, config.serverSecret)
          ? { scopes: ["sms"], metadata: null }
          : await control.consumeEnrollment(
              req.headers.get("x-enrollment-token"),
            );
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
        if (resource === "socket" || resource === "audio")
          throw new HttpError(400, "WebSocket upgrade required");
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
                    (await req.json()) as CommandInput,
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
            const body = await req.json();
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
              const body = await req.json();
              object(body);
              return json(
                await control.event(deviceId, {
                  id: body.id,
                  type: body.type,
                  data: body.data,
                }),
              );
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
              const body = await req.json();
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
      clearInterval(timer);
      for (const session of sockets.values())
        session.peer?.close(1001, "Server stopping");
      for (const pair of audio.values()) {
        pair.device?.peer?.close();
        pair.consumer?.peer?.close();
      }
      sockets.clear();
      audio.clear();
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
