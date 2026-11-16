import { createHmac, randomBytes } from "node:crypto";
import type { DeviceStore } from "../abstractions.js";
import { registerDevice, type RegisterDeviceInput, type RegisteredDevice } from "../devices.js";
import { badRequest, forbidden, HttpError, notFound } from "../errors.js";
import type { FcmMessage, FcmSendResponse, SmsTransport } from "../fcm.js";
import { canonicalId, hashApiKey, isUuid, MAX_SIM_NUMBER } from "../utils.js";
import { isAttachmentMetadata, MAX_MMS_ATTACHMENTS, MAX_MMS_SUBJECT } from "../mms.js";

/** Derived from spec/core/transport.md. Mutators must be synchronous and pure. */
export interface StateStore {
  transact<T>(key: string, mutate: (state: Record<string, any>) => T): Promise<T>;
  /** Loads the object without locking or persisting it; `view` must not rely on changing it. */
  read<T>(key: string, view: (state: Record<string, any>) => T): Promise<T>;
}
export type Scope = "sms" | "voice";
export interface Command {
  version: 1; id: string; deviceId: string; type: string; scope: Scope;
  params: Record<string, any>; idempotencyKey: string; createdAt: number; expiresAt: number;
}
export interface CommandRecord extends Command {
  status: "pending" | "succeeded" | "failed" | "indeterminate" | "expired";
  result?: unknown; error?: string; finishedAt?: number;
}
export interface DeviceEvent {
  id: string; sequence: number; type: string; data: Record<string, any>; createdAt: number;
}
export interface CommandInput {
  type: string; params: Record<string, any>; idempotencyKey: string; ttlMs?: number;
}
export interface ResultInput {
  commandId: string; status: "succeeded" | "failed" | "indeterminate"; result?: unknown; error?: string;
}
export function object(value: unknown): asserts value is Record<string, any> {
  if (!value || typeof value !== "object" || Array.isArray(value)) throw badRequest("Expected object");
}
export function scopes(value: unknown): Scope[] {
  if (!Array.isArray(value) || value.some(v => v !== "sms" && v !== "voice"))
    throw badRequest("scopes must contain only sms and/or voice");
  if (new Set(value).size !== value.length) throw badRequest("scopes must not repeat a scope");
  return [...value];
}
const types = new Set(["sms.send", "mms.send", "voice.preflight", "voice.configure", "voice.dial", "voice.answer", "voice.hangup", "voice.dtmf"]);
export function validateCommand(input: CommandInput): Scope {
  object(input); object(input.params);
  if (!types.has(input.type)) throw badRequest("Unknown command type");
  if (typeof input.idempotencyKey !== "string" || !input.idempotencyKey.length || input.idempotencyKey.length > 128)
    throw badRequest("idempotencyKey is required (1-128 characters)");
  // mms.send runs under the sms scope (spec/modules/sms/README.md, MMS).
  const scope: Scope = input.type.startsWith("voice.") ? "voice" : "sms";
  if (input.ttlMs !== undefined && (!Number.isInteger(input.ttlMs) || input.ttlMs < 1000 || input.ttlMs > (scope === "voice" ? 300000 : 86400000)))
    throw badRequest("Invalid command TTL");
  const p = input.params;
  const text = (key: string, max = 256) => {
    if (typeof p[key] !== "string" || !p[key].length || p[key].length > max || /[\r\n\0]/.test(p[key])) throw badRequest(`Invalid ${key}`);
  };
  if (p.simNumber !== undefined && (!Number.isInteger(p.simNumber) || p.simNumber < 1 || p.simNumber > MAX_SIM_NUMBER)) throw badRequest("Invalid SIM slot");
  if (input.type === "voice.dial") {
    text("number", 16);
    if (!/^\+[1-9]\d{6,14}$/.test(p.number)) throw badRequest("Use an international phone number");
    if (!["sip", "raw"].includes(p.mode)) throw badRequest("mode must be sip or raw");
    if (p.sipTarget !== undefined) text("sipTarget", 128);
  }
  if (["voice.answer", "voice.hangup", "voice.dtmf"].includes(input.type)) text("callId", 128);
  if (input.type === "voice.answer" && p.mode !== "raw") throw badRequest("Explicit answers use raw mode");
  if (input.type === "voice.dtmf" && !/^[0-9*#A-D]$/.test(p.digit)) throw badRequest("Invalid DTMF digit");
  if (input.type === "voice.configure") {
    for (const key of ["host", "username", "password", "inboundNumber"]) text(key);
    if (!/^[a-zA-Z0-9.-]+$/.test(p.host)) throw badRequest("Invalid SIP host");
    if (!/^[a-zA-Z0-9+_.-]+$/.test(p.username) || !/^[a-zA-Z0-9+_.-]+$/.test(p.inboundNumber)) throw badRequest("Invalid SIP identity");
    if (p.port !== undefined && (!Number.isInteger(p.port) || p.port < 1 || p.port > 65535)) throw badRequest("Invalid SIP port");
  }
  if (input.type === "sms.send") {
    if (!isUuid(p.smsId) || !isUuid(p.smsBatchId) || typeof p.message !== "string" || !p.message ||
        !Array.isArray(p.recipients) || p.recipients.length !== 1 || typeof p.recipients[0] !== "string") throw badRequest("Invalid SMS command");
  }
  // sms.send params plus subject and attachment metadata; the text may be empty.
  if (input.type === "mms.send") {
    if (!isUuid(p.smsId) || !isUuid(p.smsBatchId) || typeof p.message !== "string" ||
        !Array.isArray(p.recipients) || p.recipients.length !== 1 || typeof p.recipients[0] !== "string" ||
        (p.subject !== undefined && (typeof p.subject !== "string" || !p.subject || [...p.subject].length > MAX_MMS_SUBJECT)) ||
        !Array.isArray(p.attachments) || !p.attachments.length || p.attachments.length > MAX_MMS_ATTACHMENTS ||
        !p.attachments.every(isAttachmentMetadata)) throw badRequest("Invalid MMS command");
  }
  if (JSON.stringify(input).length > 32768) throw badRequest("Command too large");
  return scope;
}
function canonical(value: any): string {
  if (Array.isArray(value)) return `[${value.map(canonical).join(",")}]`;
  if (value && typeof value === "object") return `{${Object.keys(value).sort().map(k => `${JSON.stringify(k)}:${canonical(value[k])}`).join(",")}}`;
  return JSON.stringify(value);
}
function stateDefaults(s: Record<string, any>) {
  s.grants ??= ["sms"]; s.capabilities ??= []; s.health ??= {}; s.commands ??= []; s.events ??= []; s.sequence ??= 0;
  return s as { grants: Scope[]; capabilities: Scope[]; health: Record<string, any>; commands: CommandRecord[]; events: DeviceEvent[]; sequence: number; lastSeenAt?: number };
}
/** A pending command past its expiry or outside the device's grants can no longer run. */
function expireStale(s: ReturnType<typeof stateDefaults>, now: number) {
  for (const c of s.commands) if (c.status === "pending" && (c.expiresAt <= now || !s.grants.includes(c.scope))) c.status = "expired";
  return s;
}
/** The FCM wake for queued commands: no executable payload or credentials (spec/core/transport.md). */
export function wakeMessage(fcmToken: string): FcmMessage {
  return { token: fcmToken, data: { simpWake: "1" }, android: { priority: "high" } };
}
export class ControlPlane {
  onQueued: (deviceId: string) => Promise<void> = async () => {};
  onGrantsChanged: (deviceId: string) => void = () => {};
  constructor(readonly devices: DeviceStore, readonly store: StateStore, private now = Date.now) {}
  private tx<T>(deviceId: string, fn: (s: ReturnType<typeof stateDefaults>) => T) {
    if (!isUuid(deviceId)) throw badRequest("Invalid device id");
    // State keys use the lowercase id, so case never selects a different device state.
    return this.store.transact(`device:${canonicalId(deviceId)}`, raw => {
      const s = stateDefaults(raw); const result = fn(s);
      s.events = s.events.slice(-500);
      const done = s.commands.filter(c => c.status !== "pending").slice(-100);
      s.commands = [...done, ...s.commands.filter(c => c.status === "pending")];
      const size = () => Buffer.byteLength(JSON.stringify(s));
      while (size() > 700000 && s.events.length) s.events.shift();
      while (size() > 800000 && s.commands.some(c => c.status !== "pending")) s.commands.splice(s.commands.findIndex(c => c.status !== "pending"), 1);
      if (size() > 900000) throw new HttpError(429, "Device queue is full");
      return result;
    });
  }
  /** A read-only view of a device's state; derived expiry is never written back. */
  private view<T>(deviceId: string, fn: (s: ReturnType<typeof stateDefaults>) => T) {
    if (!isUuid(deviceId)) throw badRequest("Invalid device id");
    const now = this.now();
    return this.store.read(`device:${canonicalId(deviceId)}`, raw => fn(expireStale(stateDefaults(structuredClone(raw)), now)));
  }
  async requireEnabled(deviceId: string) {
    deviceId = canonicalId(deviceId);
    const device = await this.devices.getById(deviceId);
    if (!device || !device.enabled) throw forbidden("Device is missing or disabled");
    return device;
  }
  async submit(deviceId: string, input: CommandInput): Promise<CommandRecord> {
    deviceId = canonicalId(deviceId);
    const scope = validateCommand(input);
    await this.requireEnabled(deviceId);
    const now = this.now(); const id = crypto.randomUUID();
    const envelope = await this.store.transact(`idempotency:${deviceId}:${hashApiKey(input.idempotencyKey)}`, s => {
      if (s.command) {
        if (s.command.type !== input.type || canonical(s.command.params) !== canonical(input.params)) throw new HttpError(409, "Idempotency key has different parameters");
        return s.command as Command;
      }
      const command: Command = { version: 1, id, deviceId, type: input.type, scope, params: structuredClone(input.params),
        idempotencyKey: input.idempotencyKey, createdAt: now, expiresAt: now + (input.ttlMs ?? 120000) };
      s.command = command; return command;
    });
    const result = await this.tx(deviceId, s => {
      if (!s.grants.includes(scope)) throw forbidden(`Device has no ${scope} grant`);
      if (s.capabilities.length && !s.capabilities.includes(scope)) throw badRequest(`Device does not provide ${scope}`);
      const prior = s.commands.find(c => c.idempotencyKey === input.idempotencyKey);
      if (prior) {
        if (prior.type !== input.type || canonical(prior.params) !== canonical(input.params)) throw new HttpError(409, "Idempotency key has different parameters");
        return prior;
      }
      for (const c of s.commands) if (c.status === "pending" && c.expiresAt <= now) c.status = "expired";
      const pending = s.commands.filter(c => c.status === "pending");
      if (pending.length >= 500) throw new HttpError(429, "Device queue is full");
      s.commands = [...s.commands.filter(c => c.status !== "pending").slice(-100), ...pending];
      const command: CommandRecord = { ...envelope, status: envelope.expiresAt <= now ? "expired" : "pending" };
      s.commands.push(command); return command;
    });
    // A failed wake must never roll back the durable queue or cause a duplicate send.
    await this.onQueued(deviceId).catch(() => {});
    return result;
  }
  async pending(deviceId: string) {
    deviceId = canonicalId(deviceId);
    const device = await this.requireEnabled(deviceId);
    const commands = await this.view(deviceId, s => s.commands.filter(c => c.status === "pending"));
    if (!device.apiKeyHash) throw forbidden("Device has no key");
    return commands.map(({ status, result, error, finishedAt, ...command }) => {
      const payload = Buffer.from(JSON.stringify(command)).toString("base64url");
      return { kind: "command", payload, signature: createHmac("sha256", device.apiKeyHash!).update(payload).digest("hex") };
    });
  }
  async command(deviceId: string, id: string) {
    deviceId = canonicalId(deviceId);
    id = canonicalId(id);
    return this.view(deviceId, s => { const c = s.commands.find(c => c.id === id); if (!c) throw notFound("Command not found"); return c; });
  }
  async complete(deviceId: string, input: ResultInput) {
    deviceId = canonicalId(deviceId);
    object(input);
    if (!["succeeded", "failed", "indeterminate"].includes(input.status) || !isUuid(input.commandId)) throw badRequest("Invalid command result");
    if (JSON.stringify(input).length > 32768) throw badRequest("Result too large");
    const now = this.now();
    return this.tx(deviceId, s => {
      const c = s.commands.find(c => c.id === canonicalId(input.commandId));
      if (!c) throw notFound("Command not found");
      if (c.status !== "pending") return c;
      c.status = input.status; c.finishedAt = now;
      if (input.result !== undefined) c.result = input.result;
      if (typeof input.error === "string") c.error = input.error.slice(0, 1000);
      return c;
    });
  }
  async presence(deviceId: string, capabilities: unknown, health: unknown) {
    deviceId = canonicalId(deviceId);
    const caps = capabilities === undefined ? undefined : scopes(capabilities);
    object(health);
    if (JSON.stringify(health).length > 8192) throw badRequest("Health too large");
    const now = this.now();
    return this.tx(deviceId, s => { if (caps) s.capabilities = caps; s.health = health; s.lastSeenAt = now; });
  }
  async capabilities(deviceId: string) {
    deviceId = canonicalId(deviceId);
    return this.view(deviceId, s => ({ grants: s.grants, capabilities: s.capabilities, health: s.health, lastSeenAt: s.lastSeenAt ?? null }));
  }
  async grant(deviceId: string, value: unknown) {
    deviceId = canonicalId(deviceId);
    const grants = scopes(value); await this.requireEnabled(deviceId);
    const result = await this.tx(deviceId, s => { s.grants = grants; return { grants }; });
    this.onGrantsChanged(deviceId); return result;
  }
  async event(deviceId: string, event: { id: string; type: string; data: Record<string, any> }) {
    deviceId = canonicalId(deviceId);
    object(event); object(event.data);
    if (!isUuid(event.id) || !["voice.call", "voice.health"].includes(event.type) || JSON.stringify(event).length > 8192) throw badRequest("Invalid event");
    if (event.type === "voice.call" && (typeof event.data.callId !== "string" || event.data.callId.length > 128 ||
        !["ringing", "dialing", "active", "ended", "failed"].includes(event.data.state) || !["sip", "raw"].includes(event.data.mode))) throw badRequest("Invalid call event");
    const now = this.now();
    return this.tx(deviceId, s => {
      if (!s.grants.includes("voice")) throw forbidden("Voice is not granted");
      const prior = s.events.find(e => e.id === event.id); if (prior) return prior;
      const item = { ...event, sequence: ++s.sequence, createdAt: now };
      s.events.push(item); s.events = s.events.slice(-500); return item;
    });
  }
  async events(deviceId: string, after = 0) {
    deviceId = canonicalId(deviceId);
    if (!Number.isSafeInteger(after) || after < 0) throw badRequest("Invalid event cursor");
    return this.view(deviceId, s => s.events.filter(e => e.sequence > after));
  }
  /**
   * `metadata` is host data handed back when the phone registers with this token, such as who it belongs to.
   * `token` is optional host-supplied token material (spec/core/transport.md, Enrollment).
   */
  async enrollment(value: unknown, metadata: Record<string, unknown> | null = null, token = randomBytes(32).toString("base64url")) {
    if (typeof token !== "string" || !/^[A-Za-z0-9_-]{43,256}$/.test(token)) throw new Error("An enrollment token is at least 32 bytes in base64url");
    const grants = scopes(value); const expiresAt = this.now() + 900000;
    await this.store.transact(`enrollment:${hashApiKey(token)}`, s => { s.scopes = grants; s.expiresAt = expiresAt; s.used = false; s.metadata = metadata; });
    return { token, expiresAt };
  }
  /**
   * Registers a phone with the scopes its consumed enrollment (or an admin) granted.
   * `apiKey` is optional host-supplied key material (spec/auth.md, Hashing).
   */
  async register(input: RegisterDeviceInput, grants: Scope[], apiKey?: string): Promise<RegisteredDevice> {
    const granted = scopes(grants);
    const registered = await registerDevice(this.devices, input, apiKey);
    await this.store.transact(`device:${canonicalId(registered.device.id)}`, s => { s.grants = granted; });
    return registered;
  }
  async consumeEnrollment(token: string | null) {
    if (!token || token.length > 256) throw forbidden("Enrollment token is required");
    const now = this.now();
    return this.store.transact(`enrollment:${hashApiKey(token)}`, s => {
      if (!s.expiresAt || s.expiresAt <= now || s.used) throw forbidden("Enrollment token is invalid, used or expired");
      s.used = true; return { scopes: s.scopes as Scope[], metadata: (s.metadata ?? null) as Record<string, unknown> | null };
    });
  }
}

/**
 * The SMS transport of the control protocol: each legacy `smsData` message becomes a
 * durable `sms.send` (or `mms.send`) command, keyed by its SMS id so a repeat never
 * queues a second send. Delivery is the phone's pull or socket, not this push.
 */
export function createCommandTransport(control: ControlPlane): SmsTransport {
  return {
    supportsMms: true,
    async sendEach(messages: FcmMessage[], deviceId?: string): Promise<FcmSendResponse> {
      if (!deviceId) throw new Error("SMS delivery requires a target device");
      const responses: FcmSendResponse["responses"] = [];
      for (const message of messages) {
        try {
          const params = JSON.parse(message.data!.smsData!);
          // Attachments make it an MMS (spec/modules/sms/README.md); params carry metadata, never bytes.
          const type = params.attachments?.length ? "mms.send" : "sms.send";
          const queued = await control.submit(deviceId, { type, params, idempotencyKey: `sms:${params.smsId}`, ttlMs: 86400000 });
          responses.push({ success: true, messageId: queued.id });
        } catch (error) {
          responses.push({ success: false, error: { message: error instanceof Error ? error.message : "Queue failed" } });
        }
      }
      const successCount = responses.filter(r => r.success).length;
      return { successCount, failureCount: responses.length - successCount, responses };
    },
  };
}
