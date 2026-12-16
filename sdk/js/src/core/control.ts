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
export const ALL_SCOPES = ["sms", "voice", "notifications", "signals"] as const;
export type Scope = (typeof ALL_SCOPES)[number];
export const EVENT_TYPES = [
  "voice.call",
  "voice.health",
  "notifications.posted",
  "notifications.removed",
  "signals.status",
] as const;
export type DeviceEventType = (typeof EVENT_TYPES)[number];
export const MAX_COMMAND_BYTES = 32768;
export const MAX_RESULT_BYTES = 131072;
export const MAX_HEALTH_BYTES = 16384;
export const MAX_EVENT_BYTES = 8192;
const MAX_PENDING_BYTES = 700000;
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
const isPlainObject = (value: unknown): value is Record<string, any> =>
  Boolean(value) && typeof value === "object" && !Array.isArray(value);
export function object(value: unknown): asserts value is Record<string, any> {
  if (!isPlainObject(value)) throw badRequest("Expected object");
}
const scopeSet = new Set<string>(ALL_SCOPES);
export function scopes(value: unknown): Scope[] {
  if (!Array.isArray(value) || value.some(v => typeof v !== "string" || !scopeSet.has(v)))
    throw badRequest("scopes must contain only sms, voice, notifications, and/or signals");
  if (new Set(value).size !== value.length) throw badRequest("scopes must not repeat a scope");
  return [...value] as Scope[];
}
export function scopeOf(type: string): Scope | undefined {
  // mms.send runs under the sms scope (spec/modules/sms/README.md, MMS).
  if (type.startsWith("sms.") || type.startsWith("mms.")) return "sms";
  if (type.startsWith("voice.")) return "voice";
  if (type.startsWith("notifications.")) return "notifications";
  if (type.startsWith("signals.")) return "signals";
  return undefined;
}
const commandTypes = new Set([
  "sms.send", "mms.send",
  "voice.preflight", "voice.configure", "voice.dial", "voice.answer", "voice.hangup", "voice.dtmf",
  "notifications.list", "notifications.dismiss", "notifications.action", "notifications.configure",
  "signals.status", "signals.call_log", "signals.sms_log",
]);
const eventTypes = new Set<string>(EVENT_TYPES);
const PACKAGE_RE = /^[a-zA-Z0-9._-]{1,256}$/;
const CALL_LOG_TYPES = new Set(["incoming", "outgoing", "missed", "rejected", "blocked", "voicemail", "all"]);
const SMS_LOG_BOXES = new Set(["inbox", "sent", "draft", "outbox", "failed", "all"]);
const NOTIFICATION_REMOVED_REASONS = new Set(["click", "cancel", "cancel_all", "app_cancel", "timeout", "listener_cancel", "other"]);
const SIGNAL_STATUS_REASONS = new Set(["initial", "battery", "network", "sim", "periodic"]);
const isPackageName = (v: unknown): v is string => typeof v === "string" && PACKAGE_RE.test(v);
const isCleanString = (v: unknown, min: number, max: number): v is string =>
  typeof v === "string" && v.length >= min && v.length <= max && !/[\r\n\0]/.test(v);
const isNonBlankCleanString = (v: unknown, max: number): v is string =>
  isCleanString(v, 1, max) && v.trim().length > 0;
const isNonNegInt = (v: unknown): v is number => Number.isSafeInteger(v) && (v as number) >= 0;
const isIntInRange = (v: unknown, min: number, max: number): v is number =>
  Number.isInteger(v) && (v as number) >= min && (v as number) <= max;
const utf8Bytes = (value: unknown) => Buffer.byteLength(JSON.stringify(value), "utf8");
function allowedKeys(obj: Record<string, any>, keys: readonly string[], label: string) {
  const allowed = new Set(keys);
  for (const key of Object.keys(obj)) if (!allowed.has(key)) throw badRequest(`Unknown ${label} parameter: ${key}`);
}
function validateLogWindow(p: Record<string, any>) {
  if (p.since !== undefined && !isNonNegInt(p.since)) throw badRequest("Invalid since");
  if (p.until !== undefined && !isNonNegInt(p.until)) throw badRequest("Invalid until");
  if (p.since !== undefined && p.until !== undefined && p.since > p.until) throw badRequest("since must be <= until");
  if (p.afterId !== undefined && !isNonNegInt(p.afterId)) throw badRequest("Invalid afterId");
  if (p.limit !== undefined && !isIntInRange(p.limit, 1, 100)) throw badRequest("Invalid limit");
  if (p.order !== undefined && p.order !== "asc" && p.order !== "desc") throw badRequest("Invalid order");
}
export function validateCommand(input: CommandInput): Scope {
  object(input); object(input.params);
  if (!commandTypes.has(input.type)) throw badRequest("Unknown command type");
  if (typeof input.idempotencyKey !== "string" || !input.idempotencyKey.length || input.idempotencyKey.length > 128)
    throw badRequest("idempotencyKey is required (1-128 characters)");
  const scope = scopeOf(input.type)!;
  const maxTtl = scope === "sms" ? 86400000 : 300000;
  if (input.ttlMs !== undefined && (!Number.isInteger(input.ttlMs) || input.ttlMs < 1000 || input.ttlMs > maxTtl))
    throw badRequest("Invalid command TTL");
  const p = input.params;
  const text = (key: string, max = 256) => {
    if (!isCleanString(p[key], 1, max)) throw badRequest(`Invalid ${key}`);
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
  if (input.type === "notifications.list") {
    allowedKeys(p, ["packageName", "includeOngoing", "limit"], input.type);
    if (p.packageName !== undefined && !isPackageName(p.packageName)) throw badRequest("Invalid packageName");
    if (p.includeOngoing !== undefined && typeof p.includeOngoing !== "boolean") throw badRequest("Invalid includeOngoing");
    if (p.limit !== undefined && !isIntInRange(p.limit, 1, 100)) throw badRequest("Invalid limit");
  }
  if (input.type === "notifications.dismiss") {
    allowedKeys(p, ["key"], input.type);
    if (!isNonBlankCleanString(p.key, 512)) throw badRequest("Invalid key");
  }
  if (input.type === "notifications.action") {
    allowedKeys(p, ["key", "actionIndex", "replyText"], input.type);
    if (!isNonBlankCleanString(p.key, 512)) throw badRequest("Invalid key");
    if (!isIntInRange(p.actionIndex, 0, 19)) throw badRequest("Invalid actionIndex");
    if (
      p.replyText !== undefined &&
      (typeof p.replyText !== "string" ||
        p.replyText.length < 1 ||
        p.replyText.length > 2000 ||
        p.replyText.trim().length === 0 ||
        /\0/.test(p.replyText))
    ) {
      throw badRequest("Invalid replyText");
    }
  }
  if (input.type === "notifications.configure") {
    allowedKeys(p, ["allowPackages", "denyPackages", "includeOngoing", "maxTextLength"], input.type);
    if (p.allowPackages === undefined && p.denyPackages === undefined && p.includeOngoing === undefined && p.maxTextLength === undefined)
      throw badRequest("notifications.configure requires at least one setting");
    for (const field of ["allowPackages", "denyPackages"] as const) {
      if (p[field] !== undefined) {
        if (!Array.isArray(p[field]) || p[field].length > 100 || !p[field].every(isPackageName))
          throw badRequest(`Invalid ${field}`);
        if (new Set(p[field]).size !== p[field].length)
          throw badRequest(`Duplicate package name in ${field}`);
      }
    }
    if (p.includeOngoing !== undefined && typeof p.includeOngoing !== "boolean") throw badRequest("Invalid includeOngoing");
    if (p.maxTextLength !== undefined && !isIntInRange(p.maxTextLength, 64, 2000)) throw badRequest("Invalid maxTextLength");
  }
  if (input.type === "signals.status") {
    allowedKeys(p, [], input.type);
  }
  if (input.type === "signals.call_log") {
    allowedKeys(p, ["since", "until", "afterId", "type", "number", "limit", "order"], input.type);
    validateLogWindow(p);
    if (p.type !== undefined && (typeof p.type !== "string" || !CALL_LOG_TYPES.has(p.type))) throw badRequest("Invalid call log type");
    if (p.number !== undefined && !isCleanString(p.number, 1, 64)) throw badRequest("Invalid number");
  }
  if (input.type === "signals.sms_log") {
    allowedKeys(p, ["since", "until", "afterId", "box", "address", "limit", "order", "maxBodyLength"], input.type);
    validateLogWindow(p);
    if (p.box !== undefined && (typeof p.box !== "string" || !SMS_LOG_BOXES.has(p.box))) throw badRequest("Invalid SMS log box");
    if (p.address !== undefined && !isCleanString(p.address, 1, 64)) throw badRequest("Invalid address");
    if (p.maxBodyLength !== undefined && !isIntInRange(p.maxBodyLength, 0, 2000)) throw badRequest("Invalid maxBodyLength");
  }
  if (utf8Bytes(input) > MAX_COMMAND_BYTES) throw badRequest("Command too large");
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
  onGrantsChanged: (deviceId: string, grants: Scope[]) => void = () => {};
  onEvent: (deviceId: string, event: DeviceEvent) => Promise<void> | void = () => {};
  constructor(readonly devices: DeviceStore, readonly store: StateStore, private now = Date.now) {}
  private tx<T>(deviceId: string, fn: (s: ReturnType<typeof stateDefaults>) => T, preserve?: { commandId?: string; eventId?: string }) {
    if (!isUuid(deviceId)) throw badRequest("Invalid device id");
    // State keys use the lowercase id, so case never selects a different device state.
    return this.store.transact(`device:${canonicalId(deviceId)}`, raw => {
      const s = stateDefaults(raw); const result = fn(s);
      s.events = s.events.slice(-500);
      const doneAll = s.commands.filter(c => c.status !== "pending");
      const done = preserve?.commandId
        ? [...doneAll.filter(c => c.id !== preserve.commandId).slice(-99), ...doneAll.filter(c => c.id === preserve.commandId)]
        : doneAll.slice(-100);
      s.commands = [...done, ...s.commands.filter(c => c.status === "pending")];
      const size = () => Buffer.byteLength(JSON.stringify(s), "utf8");
      while (size() > 700000) {
        const idx = s.events.findIndex(e => e.id !== preserve?.eventId);
        if (idx === -1) break;
        s.events.splice(idx, 1);
      }
      while (size() > 800000) {
        const idx = s.commands.findIndex(c => c.status !== "pending" && c.id !== preserve?.commandId);
        if (idx === -1) break;
        s.commands.splice(idx, 1);
      }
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
      const command: CommandRecord = { ...envelope, status: envelope.expiresAt <= now ? "expired" : "pending" };
      const nextPending = command.status === "pending" ? [...pending, command] : pending;
      // Reserve headroom below the 900 KB state cap for a 128 KiB command result and 16 KiB health update.
      if (utf8Bytes(nextPending) > MAX_PENDING_BYTES) throw new HttpError(429, "Device queue is full");
      s.commands = [...s.commands.filter(c => c.status !== "pending").slice(-100), ...pending];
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
    if (utf8Bytes(input) > MAX_RESULT_BYTES) throw badRequest("Result too large");
    const now = this.now();
    const commandId = canonicalId(input.commandId);
    return this.tx(deviceId, s => {
      const c = s.commands.find(c => c.id === commandId);
      if (!c) throw notFound("Command not found");
      if (c.status !== "pending") return c;
      c.status = input.status; c.finishedAt = now;
      if (input.result !== undefined) c.result = input.result;
      if (typeof input.error === "string") c.error = input.error.slice(0, 1000);
      return c;
    }, { commandId });
  }
  async presence(deviceId: string, capabilities: unknown, health: unknown) {
    deviceId = canonicalId(deviceId);
    const caps = capabilities === undefined ? undefined : scopes(capabilities);
    object(health);
    if (utf8Bytes(health) > MAX_HEALTH_BYTES) throw badRequest("Health too large");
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
    this.onGrantsChanged(deviceId, grants); return result;
  }
  async event(deviceId: string, event: { id: string; type: string; data: Record<string, any> }) {
    deviceId = canonicalId(deviceId);
    object(event); object(event.data);
    if (!isUuid(event.id) || typeof event.type !== "string" || !eventTypes.has(event.type)) throw badRequest("Invalid event");
    const id = canonicalId(event.id);
    if (utf8Bytes({ id, type: event.type, data: event.data }) > MAX_EVENT_BYTES) throw badRequest("Event too large");
    const d = event.data;
    if (event.type === "voice.call" && (typeof d.callId !== "string" || !d.callId.length || d.callId.length > 128 ||
        !["ringing", "dialing", "active", "ended", "failed"].includes(d.state) || !["sip", "raw"].includes(d.mode)))
      throw badRequest("Invalid call event");
    if (event.type === "notifications.posted" && (!isNonBlankCleanString(d.key, 512) || !isPackageName(d.packageName) || !isNonNegInt(d.postTime)))
      throw badRequest("Invalid notification event");
    if (event.type === "notifications.removed" && (!isNonBlankCleanString(d.key, 512) || !isPackageName(d.packageName) || !isNonNegInt(d.removedAt) ||
        (d.reason !== undefined && (typeof d.reason !== "string" || !NOTIFICATION_REMOVED_REASONS.has(d.reason)))))
      throw badRequest("Invalid notification event");
    if (event.type === "signals.status" && (!isNonNegInt(d.collectedAt) || typeof d.reason !== "string" || !SIGNAL_STATUS_REASONS.has(d.reason) ||
        !isPlainObject(d.battery) || !isPlainObject(d.network) || !Array.isArray(d.sims)))
      throw badRequest("Invalid signal event");
    const scope = scopeOf(event.type)!;
    const now = this.now();
    const { item, created } = await this.tx(deviceId, s => {
      if (!s.grants.includes(scope)) throw forbidden(`Device has no ${scope} grant`);
      const prior = s.events.find(e => canonicalId(e.id) === id);
      if (prior) return { item: prior, created: false };
      const next: DeviceEvent = { id, type: event.type, data: structuredClone(event.data), sequence: ++s.sequence, createdAt: now };
      s.events.push(next); s.events = s.events.slice(-500);
      return { item: next, created: true };
    }, { eventId: id });
    if (created) {
      try {
        await this.onEvent(deviceId, item);
      } catch (error) {
        console.error(
          "SIMP event observer failed:",
          error instanceof Error ? error.name : "unknown",
        );
      }
    }
    return item;
  }
  async events(deviceId: string, after = 0, type?: string) {
    deviceId = canonicalId(deviceId);
    if (!Number.isSafeInteger(after) || after < 0) throw badRequest("Invalid event cursor");
    if (type !== undefined && (typeof type !== "string" || !eventTypes.has(type))) throw badRequest("Invalid event type");
    return this.view(deviceId, s => s.events.filter(e => e.sequence > after && (type === undefined || e.type === type)));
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
