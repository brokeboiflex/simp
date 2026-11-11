import type { ServerWebSocket } from "bun";
import {
  canonicalId, ControlPlane, createSender, FcmClient, HttpError, MAX_MMS_BYTES, object, requireDeviceAccess,
  requireServer, resolveDeviceByApiKey, toResponse, verifyServerSecret,
  type FcmConfig, type Sender, type StateStore, type Stores, type Scope, type CommandInput, type ResultInput,
} from "@anytech/simp";
import { smsRoutes } from "./sms-routes";

export interface GatewayConfig { stores: Stores; state: StateStore; serverSecret: string; fcm: FcmConfig }
/** Bun.serve body limit: base64 of the largest MMS (5 MiB decoded) plus 128 KiB for the rest of the JSON. */
export const MAX_REQUEST_BODY_BYTES = Math.ceil(MAX_MMS_BYTES / 3) * 4 + 131072;
interface SocketData {
  deviceId: string; key: string; role: "device" | "consumer"; channel: "control" | "audio";
  callId?: string; lastSeen: number; chain: Promise<void>;
}
type Socket = ServerWebSocket<SocketData>;
const json = (data: unknown, status = 200) => Response.json({ data }, { status });
// Stored credentials that responses never carry: the device key hash signs commands,
// and a webhook signingSecret is write-only (spec/schemas/webhook-subscription.json).
const privateFields = new Set(["apiKeyHash", "signingSecret"]);
export function publicData(data: any): any {
  if (Array.isArray(data)) return data.map(publicData);
  if (data && typeof data === "object" && !(data instanceof Date))
    return Object.fromEntries(Object.entries(data).filter(([k]) => !privateFields.has(k)).map(([k, v]) => [k, publicData(v)]));
  return data;
}
export function createGateway(config: GatewayConfig) {
  if (!config.serverSecret) throw new Error("SERVER_SECRET is required");
  const control = new ControlPlane(config.stores.devices, config.state);
  const fcm = new FcmClient(config.fcm);
  const sockets = new Map<string, Socket>();
  const activeCalls = new Map<string, { callId: string; mode: string }>();
  const audio = new Map<string, { device?: Socket; consumer?: Socket }>();
  const sender: Sender = createSender({ ...config, smsTransport: {
    supportsMms: true,
    async sendEach(messages, deviceId) {
      if (!deviceId) throw new Error("SMS delivery requires a target device");
      const responses = [];
      for (const message of messages) {
        try {
          const params = JSON.parse(message.data!.smsData);
          // Attachments make it an MMS (spec/modules/sms/README.md); params carry metadata, never bytes.
          const type = params.attachments?.length ? "mms.send" : "sms.send";
          const queued = await control.submit(deviceId, { type, params, idempotencyKey: `sms:${params.smsId}`, ttlMs: 86400000 });
          responses.push({ success: true as const, messageId: queued.id });
        } catch (error) {
          responses.push({ success: false as const, error: { message: error instanceof Error ? error.message : "Queue failed" } });
        }
      }
      return { successCount: responses.filter(r => r.success).length, failureCount: responses.filter(r => !r.success).length, responses };
    },
  }});
  async function deliver(deviceId: string) {
    const ws = sockets.get(deviceId);
    if (!ws || Date.now() - ws.data.lastSeen > 75000) return false;
    for (const command of await control.pending(deviceId)) ws.send(JSON.stringify(command));
    return true;
  }
  control.onQueued = async deviceId => {
    if (await deliver(deviceId)) return;
    const device = await config.stores.devices.getById(deviceId);
    if (device?.fcmToken) await fcm.sendEach([{ token: device.fcmToken, data: { simpWake: "1" }, android: { priority: "high" } }]);
  };
  async function deviceAuth(req: Request, deviceId: string) {
    const key = req.headers.get("x-api-key");
    if ((await resolveDeviceByApiKey(config.stores.devices, key))?.deviceId !== deviceId) throw new HttpError(403, "Owning device key required");
    await control.requireEnabled(deviceId); return key!;
  }
  function closeAudio(deviceId: string, callId: string) {
    const id = `${deviceId}:${callId}`; const pair = audio.get(id); audio.delete(id);
    pair?.device?.close(1000, "Call ended"); pair?.consumer?.close(1000, "Call ended");
  }
  control.onGrantsChanged = deviceId => {
    const socket = sockets.get(deviceId);
    socket?.send(JSON.stringify({ kind: "ready", grants: [], capabilities: [], health: {}, lastSeenAt: Date.now() }));
    socket?.close(1000, "Authorization changed; reconnect");
    for (const [id, pair] of audio) if (id.startsWith(deviceId + ":")) { pair.device?.close(); pair.consumer?.close(); audio.delete(id); }
    activeCalls.delete(deviceId);
  };
  const updateDevice = sender.updateDevice;
  sender.updateDevice = async (deviceId, input) => {
    const device = await updateDevice(deviceId, input);
    if (!device.enabled) control.onGrantsChanged(deviceId);
    return device;
  };
  const timer = setInterval(() => {
    for (const ws of sockets.values()) if (Date.now() - ws.data.lastSeen > 75000) ws.close(1001, "Heartbeat expired");
  }, 25000);
  timer.unref();
  return {
    control, sender,
    stop() {
      clearInterval(timer);
      for (const ws of sockets.values()) ws.close(1001, "Server stopping");
      for (const pair of audio.values()) { pair.device?.close(); pair.consumer?.close(); }
      sockets.clear(); audio.clear();
    },
    async fetch(req: Request, server: Bun.Server<SocketData>): Promise<Response | undefined> {
      try {
        const url = new URL(req.url);
        // Existing saved base URLs keep working; Retrofit now uses relative routes.
        let path = url.pathname.replace(/^\/api\/v1\/sender(?=\/|$)/, "").replace(/^\/gateway(?=\/|$)/, "");
        // IDs match case-insensitively (spec/data-model.md); an audio callId is the phone's own string.
        const parts = path.split("/").filter(Boolean).map((p, i, all) => i === 3 && all[2] === "audio" ? p : canonicalId(p));
        const method = req.method;
        if (path === "/health") return json({ ok: true, protocol: 1 });
        if (parts[0] === "enrollments" && parts.length === 1 && method === "POST") {
          requireServer(req, config.serverSecret); const body = await req.json(); object(body);
          return json(await control.enrollment(body.scopes));
        }
        if (parts[0] === "devices" && parts.length === 1 && method === "POST") {
          const body = await req.json(); object(body);
          const grants: Scope[] = verifyServerSecret(req, config.serverSecret) ? ["sms"] : await control.consumeEnrollment(req.headers.get("x-enrollment-token"));
          const registered = await sender.registerDevice(body);
          // Enrollment controls scopes; temporary enabling is not needed to persist grants.
          await config.state.transact(`device:${registered.device.id}`, s => { s.grants = grants; });
          return json({ ...publicData(registered.device), apiKey: registered.apiKey }, 201);
        }
        if (parts[0] === "devices" && parts.length >= 3) {
          const deviceId = parts[1]; const resource = parts[2];
          if (resource === "socket" || resource === "audio") {
            if (method !== "GET" || req.headers.get("upgrade")?.toLowerCase() !== "websocket") throw new HttpError(400, "WebSocket upgrade required");
            const consumer = resource === "audio" && verifyServerSecret(req, config.serverSecret);
            const key = consumer ? "" : await deviceAuth(req, deviceId);
            await control.requireEnabled(deviceId);
            const callId = parts[3];
            if (resource === "socket" && parts.length !== 3) throw new HttpError(404, "Not found");
            if (resource === "audio") {
              if (parts.length !== 4 || !callId || callId.length > 128) throw new HttpError(400, "Invalid call id");
              const caps = await control.capabilities(deviceId);
              if (!caps.grants.includes("voice")) throw new HttpError(403, "Voice is not granted");
              const active = activeCalls.get(deviceId); const phone = sockets.get(deviceId);
              if (!phone || Date.now() - phone.data.lastSeen > 75000 || active?.callId !== callId || active.mode !== "raw") throw new HttpError(409, "Raw call is not active on the current connection");
              const pair = audio.get(`${deviceId}:${callId}`);
              if (consumer ? pair?.consumer : pair?.device) throw new HttpError(409, "Audio peer already attached");
            }
            if (server.upgrade(req, { data: { deviceId, key, channel: resource === "socket" ? "control" : "audio", role: consumer ? "consumer" : "device", callId, lastSeen: Date.now(), chain: Promise.resolve() } })) return;
            throw new HttpError(400, "Upgrade failed");
          }
          if (["commands", "results", "events", "capabilities"].includes(resource)) {
            await requireDeviceAccess(config.stores.devices, req, deviceId, config.serverSecret);
            if (resource === "commands") {
              if (method === "POST" && parts.length === 3) {
                requireServer(req, config.serverSecret);
                return json(publicData(await control.submit(deviceId, await req.json() as CommandInput)), 202);
              }
              if (method === "GET" && parts.length === 3) { await deviceAuth(req, deviceId); return json(await control.pending(deviceId)); }
              if (method === "GET" && parts.length === 4) return json(publicData(await control.command(deviceId, parts[3])));
            }
            if (resource === "results" && parts.length === 3 && method === "POST") {
              await deviceAuth(req, deviceId); return json(await control.complete(deviceId, await req.json() as ResultInput));
            }
            if (resource === "events" && parts.length === 3 && method === "GET") return json(await control.events(deviceId, Number(url.searchParams.get("after") ?? 0)));
            if (resource === "capabilities" && parts.length === 3) {
              if (method === "GET") {
                if (!verifyServerSecret(req, config.serverSecret)) await control.requireEnabled(deviceId);
                const data = await control.capabilities(deviceId); return json({ ...data, online: sockets.has(deviceId) && Date.now() - (data.lastSeenAt ?? 0) < 75000 });
              }
              if (method === "PATCH") {
                requireServer(req, config.serverSecret); const body = await req.json(); object(body);
                const result = await control.grant(deviceId, body.scopes);
                return json(result);
              }
            }
            throw new HttpError(404, "Not found");
          }
        }
        return await smsRoutes(req, url, parts, sender, config.stores, config.serverSecret);
      } catch (error) {
        if (!(error instanceof HttpError) && !(error instanceof SyntaxError)) console.error("SIMP request failed:", error instanceof Error ? error.name : "unknown");
        if (error instanceof SyntaxError) return Response.json({ error: "Invalid JSON" }, { status: 400 });
        const { status, body } = error instanceof HttpError ? toResponse(error) : { status: 500, body: { error: "Internal server error" } };
        return Response.json(body, { status });
      }
    },
    websocket: {
      maxPayloadLength: 65536,
      idleTimeout: 90,
      backpressureLimit: 65536,
      open(ws: Socket) {
        const d = ws.data;
        if (d.channel === "control") {
          const previous = activeCalls.get(d.deviceId);
          if (previous) closeAudio(d.deviceId, previous.callId);
          activeCalls.delete(d.deviceId);
          sockets.get(d.deviceId)?.close(1000, "Replaced by a new connection"); sockets.set(d.deviceId, ws);

        } else {
          const id = `${d.deviceId}:${d.callId}`; const pair = audio.get(id) ?? {};
          if (pair[d.role]) { ws.close(1008, "Audio peer already attached"); return; }
          pair[d.role] = ws; audio.set(id, pair);
        }
      },
      message(ws: Socket, message: string | Buffer) {
        const d = ws.data;
        if (d.channel === "audio") {
          if (typeof message === "string" || message.length !== 320) { ws.close(1008, "Expected 320-byte PCM frame"); return; }
          const pair = audio.get(`${d.deviceId}:${d.callId}`);
          const peer = d.role === "device" ? pair?.consumer : pair?.device;
          if (peer && peer.getBufferedAmount() < 64000) peer.send(message);
          return;
        }
        d.chain = d.chain.then(async () => {
          if (sockets.get(d.deviceId) !== ws) return;
          await control.requireEnabled(d.deviceId);
          if ((await resolveDeviceByApiKey(config.stores.devices, d.key))?.deviceId !== d.deviceId) throw new HttpError(403, "Key revoked");
          if (typeof message !== "string") throw new HttpError(400, "Control messages must be JSON");
          const frame = JSON.parse(message); object(frame); d.lastSeen = Date.now();
          if (frame.kind === "hello" || frame.kind === "heartbeat") {
            await control.presence(d.deviceId, frame.capabilities, frame.health ?? {});
            ws.send(JSON.stringify({ kind: "ready", ...(await control.capabilities(d.deviceId)) }));
            await deliver(d.deviceId);
          } else if (frame.kind === "result") {
            await control.complete(d.deviceId, frame as any);
            ws.send(JSON.stringify({ kind: "result.ack", commandId: frame.commandId }));
          } else if (frame.kind === "event") {
            await control.event(d.deviceId, { id: frame.id, type: frame.type, data: frame.data });
            if (frame.type === "voice.call") {
              if (frame.data.state === "active") activeCalls.set(d.deviceId, { callId: frame.data.callId, mode: frame.data.mode });
              else if (["ended", "failed"].includes(frame.data.state) && activeCalls.get(d.deviceId)?.callId === frame.data.callId) activeCalls.delete(d.deviceId);
            }
            ws.send(JSON.stringify({ kind: "event.ack", id: frame.id }));
            if (frame.type === "voice.call" && ["ended", "failed"].includes(frame.data.state)) closeAudio(d.deviceId, frame.data.callId);
          } else throw new HttpError(400, "Unknown control frame");
        }).catch(() => { ws.close(1008, "Invalid or unauthorized control frame"); });
      },
      close(ws: Socket) {
        const d = ws.data;
        if (d.channel === "control") {
          if (sockets.get(d.deviceId) === ws) {
            sockets.delete(d.deviceId);
            const active = activeCalls.get(d.deviceId); activeCalls.delete(d.deviceId);
            if (active) closeAudio(d.deviceId, active.callId);
          }
          return;
        }
        const id = `${d.deviceId}:${d.callId}`; const pair = audio.get(id);
        if (pair?.[d.role] !== ws) return;
        audio.delete(id); (d.role === "device" ? pair.consumer : pair.device)?.close(1000, "Audio peer disconnected");
      },
    },
  };
}
