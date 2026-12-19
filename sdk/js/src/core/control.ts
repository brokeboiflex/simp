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
export const ALL_SCOPES = ["sms", "voice", "notifications", "signals", "ui"] as const;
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
const MAX_COMPLETED_COMMAND_BYTES = 262144;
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
    throw badRequest("scopes must contain only sms, voice, notifications, signals, and/or ui");
  if (new Set(value).size !== value.length) throw badRequest("scopes must not repeat a scope");
  return [...value] as Scope[];
}
export function scopeOf(type: string): Scope | undefined {
  // mms.send runs under the sms scope (spec/modules/sms/README.md, MMS).
  if (type.startsWith("sms.") || type.startsWith("mms.")) return "sms";
  if (type.startsWith("voice.")) return "voice";
  if (type.startsWith("notifications.")) return "notifications";
  if (type.startsWith("signals.")) return "signals";
  if (type.startsWith("ui.")) return "ui";
  return undefined;
}
const commandTypes = new Set([
  "sms.send", "mms.send",
  "voice.preflight", "voice.configure", "voice.dial", "voice.answer", "voice.hangup", "voice.dtmf",
  "notifications.list", "notifications.dismiss", "notifications.action", "notifications.configure",
  "signals.status", "signals.call_log", "signals.sms_log",
  "ui.tree", "ui.find", "ui.tap", "ui.type", "ui.scroll", "ui.gesture", "ui.global", "ui.wait", "ui.screenshot",
]);
const eventTypes = new Set<string>(EVENT_TYPES);
const PACKAGE_RE = /^[a-zA-Z0-9._-]{1,256}$/;
const CALL_LOG_TYPES = new Set(["incoming", "outgoing", "missed", "rejected", "blocked", "voicemail", "all"]);
const SMS_LOG_BOXES = new Set(["inbox", "sent", "draft", "outbox", "failed", "all"]);
const NOTIFICATION_REMOVED_REASONS = new Set(["click", "cancel", "cancel_all", "app_cancel", "timeout", "listener_cancel", "other"]);
const SIGNAL_STATUS_REASONS = new Set(["initial", "battery", "network", "sim", "periodic"]);
const UI_TREE_FORMATS = new Set(["compact", "text", "json"]);
const UI_DIRECTIONS = new Set(["up", "down", "left", "right"]);
const UI_TYPE_MODES = new Set(["replace", "append", "clear"]);
const UI_WAIT_STATES = new Set(["present", "gone", "idle"]);
const UI_SCREENSHOT_FORMATS = new Set(["webp", "jpeg"]);
const UI_GLOBAL_ACTIONS = new Set([
  "back", "home", "recents", "notifications", "quick_settings",
  "power_dialog", "lock_screen", "dismiss_notification_shade", "toggle_split_screen",
]);
const UI_SELECTOR_TEXT_KEYS = ["text", "textContains", "description", "descriptionContains", "hint"] as const;
const UI_SELECTOR_CLEAN_KEYS = ["resourceId", "className"] as const;
const UI_SELECTOR_BOOL_KEYS = ["clickable", "editable", "scrollable", "focused", "checked", "enabled"] as const;
const UI_SELECTOR_KEYS = [...UI_SELECTOR_TEXT_KEYS, ...UI_SELECTOR_CLEAN_KEYS, "packageName", ...UI_SELECTOR_BOOL_KEYS] as const;
const UI_TYPE_SELECTOR_KEYS = UI_SELECTOR_KEYS.filter(key => key !== "text") as readonly (typeof UI_SELECTOR_KEYS)[number][];
const isPackageName = (v: unknown): v is string => typeof v === "string" && PACKAGE_RE.test(v);
const isCleanString = (v: unknown, min: number, max: number): v is string =>
  typeof v === "string" && v.length >= min && v.length <= max && !/[\r\n\0]/.test(v);
const isNonBlankCleanString = (v: unknown, max: number): v is string =>
  isCleanString(v, 1, max) && v.trim().length > 0;
const LONE_SURROGATE_RE = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/;
const isNoNulString = (v: unknown, min: number, max: number): v is string => {
  if (typeof v !== "string" || v.length > max * 2 || /\0/.test(v) || LONE_SURROGATE_RE.test(v)) return false;
  const codePoints = [...v].length;
  return codePoints >= min && codePoints <= max;
};
const isNonNegInt = (v: unknown): v is number => Number.isSafeInteger(v) && (v as number) >= 0;
const isIntInRange = (v: unknown, min: number, max: number): v is number =>
  Number.isInteger(v) && (v as number) >= min && (v as number) <= max;
const utf8Bytes = (value: unknown) => Buffer.byteLength(JSON.stringify(value), "utf8");
function allowedKeys(obj: Record<string, any>, keys: readonly string[], label: string) {
  const allowed = new Set(keys);
  for (const key of Object.keys(obj)) if (!allowed.has(key)) throw badRequest(`Unknown ${label} parameter: ${key}`);
}
function hasUiSelector(p: Record<string, any>, keys: readonly string[] = UI_SELECTOR_KEYS): boolean {
  return keys.some(key => p[key] !== undefined);
}
function validateUiSelector(p: Record<string, any>, allowText = true) {
  for (const key of UI_SELECTOR_TEXT_KEYS) {
    if (!allowText && key === "text") continue;
    if (p[key] !== undefined && !isNoNulString(p[key], 1, 512)) throw badRequest(`Invalid ${key}`);
  }
  for (const key of UI_SELECTOR_CLEAN_KEYS) {
    if (p[key] !== undefined && !isNonBlankCleanString(p[key], 256)) throw badRequest(`Invalid ${key}`);
  }
  if (p.packageName !== undefined && !isPackageName(p.packageName)) throw badRequest("Invalid packageName");
  for (const key of UI_SELECTOR_BOOL_KEYS) {
    if (p[key] !== undefined && typeof p[key] !== "boolean") throw badRequest(`Invalid ${key}`);
  }
}
function hasUiNodeRef(p: Record<string, any>): boolean {
  const hasSnap = p.snapshotId !== undefined;
  const hasNode = p.nodeId !== undefined;
  if (hasSnap !== hasNode) throw badRequest("snapshotId and nodeId must be provided together");
  if (!hasSnap) return false;
  if (!isNonBlankCleanString(p.snapshotId, 128)) throw badRequest("Invalid snapshotId");
  if (!isIntInRange(p.nodeId, 1, 100000)) throw badRequest("Invalid nodeId");
  return true;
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
  if (input.type === "ui.tree") {
    allowedKeys(p, ["format", "singleWindow", "includeInvisible", "includeOccluded", "maxDepth", "maxNodes", "packageName"], input.type);
    if (p.format !== undefined && (typeof p.format !== "string" || !UI_TREE_FORMATS.has(p.format))) throw badRequest("Invalid format");
    for (const key of ["singleWindow", "includeInvisible", "includeOccluded"] as const) {
      if (p[key] !== undefined && typeof p[key] !== "boolean") throw badRequest(`Invalid ${key}`);
    }
    if (p.maxDepth !== undefined && !isIntInRange(p.maxDepth, 1, 50)) throw badRequest("Invalid maxDepth");
    if (p.maxNodes !== undefined && !isIntInRange(p.maxNodes, 1, 500)) throw badRequest("Invalid maxNodes");
    if (p.packageName !== undefined && !isPackageName(p.packageName)) throw badRequest("Invalid packageName");
  }
  if (input.type === "ui.find") {
    allowedKeys(p, [...UI_SELECTOR_KEYS, "singleWindow", "includeInvisible", "includeOccluded", "limit"], input.type);
    validateUiSelector(p);
    if (!hasUiSelector(p)) throw badRequest("ui.find requires at least one selector field");
    for (const key of ["singleWindow", "includeInvisible", "includeOccluded"] as const) {
      if (p[key] !== undefined && typeof p[key] !== "boolean") throw badRequest(`Invalid ${key}`);
    }
    if (p.limit !== undefined && !isIntInRange(p.limit, 1, 100)) throw badRequest("Invalid limit");
  }
  if (input.type === "ui.tap") {
    allowedKeys(p, ["snapshotId", "nodeId", ...UI_SELECTOR_KEYS, "index", "x", "y", "longPress", "doubleTap", "durationMs", "fallbackToGesture"], input.type);
    const nodeRef = hasUiNodeRef(p);
    const hasX = p.x !== undefined;
    const hasY = p.y !== undefined;
    if (hasX !== hasY) throw badRequest("x and y must be provided together");
    const coords = hasX;
    if (coords && (!isIntInRange(p.x, 0, 32767) || !isIntInRange(p.y, 0, 32767))) throw badRequest("Invalid coordinates");
    validateUiSelector(p);
    const selector = hasUiSelector(p);
    const modes = Number(nodeRef) + Number(coords) + Number(selector);
    if (modes !== 1) throw badRequest("ui.tap requires exactly one of snapshotId+nodeId, x+y, or selector");
    if (p.index !== undefined) {
      if (!selector) throw badRequest("index requires a selector");
      if (!isIntInRange(p.index, 0, 499)) throw badRequest("Invalid index");
    }
    if (p.longPress !== undefined && typeof p.longPress !== "boolean") throw badRequest("Invalid longPress");
    if (p.doubleTap !== undefined && typeof p.doubleTap !== "boolean") throw badRequest("Invalid doubleTap");
    if (p.longPress === true && p.doubleTap === true) throw badRequest("longPress and doubleTap cannot both be true");
    if (p.durationMs !== undefined) {
      if (p.doubleTap === true) throw badRequest("durationMs cannot be used with doubleTap");
      const minDuration = p.longPress === true ? 400 : 1;
      if (!isIntInRange(p.durationMs, minDuration, 10000)) throw badRequest("Invalid durationMs");
    }
    if (p.fallbackToGesture !== undefined) {
      if (typeof p.fallbackToGesture !== "boolean") throw badRequest("Invalid fallbackToGesture");
      if (coords) throw badRequest("fallbackToGesture cannot be used with coordinates");
    }
  }
  if (input.type === "ui.type") {
    allowedKeys(p, ["snapshotId", "nodeId", ...UI_TYPE_SELECTOR_KEYS, "index", "text", "mode", "submit"], input.type);
    const nodeRef = hasUiNodeRef(p);
    validateUiSelector(p, false);
    const selector = hasUiSelector(p, UI_TYPE_SELECTOR_KEYS);
    if (nodeRef && selector) throw badRequest("ui.type cannot combine snapshotId+nodeId with selector fields");
    if (p.index !== undefined) {
      if (!selector) throw badRequest("index requires a selector");
      if (!isIntInRange(p.index, 0, 499)) throw badRequest("Invalid index");
    }
    if (p.mode !== undefined && (typeof p.mode !== "string" || !UI_TYPE_MODES.has(p.mode))) throw badRequest("Invalid mode");
    const mode = p.mode ?? "replace";
    if (mode === "clear") {
      if (p.text !== undefined) throw badRequest("text must be omitted when mode is clear");
    } else {
      const minLen = mode === "append" ? 1 : 0;
      if (!isNoNulString(p.text, minLen, 4000)) throw badRequest("Invalid text");
    }
    if (p.submit !== undefined && typeof p.submit !== "boolean") throw badRequest("Invalid submit");
  }
  if (input.type === "ui.scroll") {
    allowedKeys(p, ["direction", "snapshotId", "nodeId", "steps", "durationMs", "settleMs", "timeoutMs", "findTextContains", "findDescriptionContains", "findResourceId"], input.type);
    if (typeof p.direction !== "string" || !UI_DIRECTIONS.has(p.direction)) throw badRequest("Invalid direction");
    hasUiNodeRef(p);
    if (p.findTextContains !== undefined && !isNoNulString(p.findTextContains, 1, 512)) throw badRequest("Invalid findTextContains");
    if (p.findDescriptionContains !== undefined && !isNoNulString(p.findDescriptionContains, 1, 512)) throw badRequest("Invalid findDescriptionContains");
    if (p.findResourceId !== undefined && !isNonBlankCleanString(p.findResourceId, 256)) throw badRequest("Invalid findResourceId");
    if (p.steps !== undefined && !isIntInRange(p.steps, 1, 20)) throw badRequest("Invalid steps");
    if (p.durationMs !== undefined && !isIntInRange(p.durationMs, 100, 2000)) throw badRequest("Invalid durationMs");
    if (p.settleMs !== undefined && !isIntInRange(p.settleMs, 100, 2000)) throw badRequest("Invalid settleMs");
    if (p.timeoutMs !== undefined && !isIntInRange(p.timeoutMs, 1000, 30000)) throw badRequest("Invalid timeoutMs");
  }
  if (input.type === "ui.gesture") {
    allowedKeys(p, ["strokes"], input.type);
    if (!Array.isArray(p.strokes) || p.strokes.length < 1 || p.strokes.length > 10) throw badRequest("Invalid strokes");
    for (const stroke of p.strokes) {
      if (!isPlainObject(stroke)) throw badRequest("Invalid stroke");
      allowedKeys(stroke, ["points", "startTimeMs", "durationMs"], "ui.gesture stroke");
      if (!Array.isArray(stroke.points) || stroke.points.length < 1 || stroke.points.length > 64) throw badRequest("Invalid stroke points");
      for (const pt of stroke.points) {
        if (!isPlainObject(pt)) throw badRequest("Invalid stroke point");
        allowedKeys(pt, ["x", "y"], "ui.gesture point");
        if (!isIntInRange(pt.x, 0, 32767) || !isIntInRange(pt.y, 0, 32767)) throw badRequest("Invalid stroke point coordinates");
      }
      if (stroke.startTimeMs !== undefined && !isIntInRange(stroke.startTimeMs, 0, 10000)) throw badRequest("Invalid startTimeMs");
      const startTimeMs = stroke.startTimeMs ?? 0;
      if (!isIntInRange(stroke.durationMs, 1, 10000)) throw badRequest("Invalid durationMs");
      if (startTimeMs + stroke.durationMs > 15000) throw badRequest("Gesture duration exceeds 15000 ms");
    }
  }
  if (input.type === "ui.global") {
    allowedKeys(p, ["action"], input.type);
    if (typeof p.action !== "string" || !UI_GLOBAL_ACTIONS.has(p.action)) throw badRequest("Invalid global action");
  }
  if (input.type === "ui.wait") {
    allowedKeys(p, ["state", ...UI_SELECTOR_KEYS, "timeoutMs", "pollIntervalMs", "quietPeriodMs"], input.type);
    if (p.state !== undefined && (typeof p.state !== "string" || !UI_WAIT_STATES.has(p.state))) throw badRequest("Invalid state");
    const state = p.state ?? "present";
    validateUiSelector(p);
    const selector = hasUiSelector(p);
    if (p.timeoutMs !== undefined && !isIntInRange(p.timeoutMs, 100, 30000)) throw badRequest("Invalid timeoutMs");
    const timeoutMs = p.timeoutMs ?? 5000;
    if (state === "idle") {
      if (selector) throw badRequest("Selector fields cannot be used when state is idle");
      if (p.pollIntervalMs !== undefined) throw badRequest("pollIntervalMs cannot be used when state is idle");
      if (p.quietPeriodMs !== undefined && !isIntInRange(p.quietPeriodMs, 100, 5000)) throw badRequest("Invalid quietPeriodMs");
      const quietPeriodMs = p.quietPeriodMs ?? 500;
      if (quietPeriodMs > timeoutMs) throw badRequest("quietPeriodMs must be <= timeoutMs");
    } else {
      if (!selector) throw badRequest("ui.wait requires at least one selector field");
      if (p.quietPeriodMs !== undefined) throw badRequest("quietPeriodMs can only be used when state is idle");
      if (p.pollIntervalMs !== undefined && !isIntInRange(p.pollIntervalMs, 100, 2000)) throw badRequest("Invalid pollIntervalMs");
    }
  }
  if (input.type === "ui.screenshot") {
    allowedKeys(p, ["format", "maxDimension", "quality", "maxBytes"], input.type);
    if (p.format !== undefined && (typeof p.format !== "string" || !UI_SCREENSHOT_FORMATS.has(p.format))) throw badRequest("Invalid format");
    if (p.maxDimension !== undefined && !isIntInRange(p.maxDimension, 160, 2048)) throw badRequest("Invalid maxDimension");
    if (p.quality !== undefined && !isIntInRange(p.quality, 10, 95)) throw badRequest("Invalid quality");
    if (p.maxBytes !== undefined && !isIntInRange(p.maxBytes, 4096, 90000)) throw badRequest("Invalid maxBytes");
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
      const pending = s.commands.filter(c => c.status === "pending");
      // Scan doneAll BEFORE slicing to 100 so 100+ simultaneously expiring pending
      // commands never push the newest non-expired completed command out of history.
      let latestCompleted: CommandRecord | undefined;
      for (const c of doneAll) {
        if (c.status === "expired") continue;
        if (!latestCompleted || (c.finishedAt ?? 0) >= (latestCompleted.finishedAt ?? 0)) {
          latestCompleted = c;
        }
      }
      const keepCommandId = preserve?.commandId ?? latestCompleted?.id ?? doneAll[doneAll.length - 1]?.id;
      let done: CommandRecord[];
      if (preserve?.commandId) {
        done = [
          ...doneAll.filter(c => c.id !== preserve.commandId).slice(-99),
          ...doneAll.filter(c => c.id === preserve.commandId),
        ];
      } else if (doneAll.length <= 100) {
        done = doneAll;
      } else {
        const tail = doneAll.slice(-100);
        if (keepCommandId && !tail.some(c => c.id === keepCommandId)) {
          const kept = doneAll.find(c => c.id === keepCommandId);
          done = kept ? [kept, ...doneAll.slice(-99)] : tail;
        } else {
          done = tail;
        }
      }
      // Cap completed-command history independently so large results like ui.screenshot
      // or ui.tree never crowd out events.
      let doneBytes = utf8Bytes(done);
      if (doneBytes > MAX_COMPLETED_COMMAND_BYTES && done.length > 1) {
        const droppedDone = new Set<string>();
        let keptDone = done.length;
        for (const c of done) {
          if (doneBytes <= MAX_COMPLETED_COMMAND_BYTES || keptDone <= 1) break;
          if (c.id === keepCommandId) continue;
          doneBytes -= utf8Bytes(c) + 1;
          droppedDone.add(c.id);
          keptDone--;
        }
        if (droppedDone.size) done = done.filter(c => !droppedDone.has(c.id));
      }
      s.commands = [...done, ...pending];
      let bytes = utf8Bytes(s);
      if (bytes > 700000) {
        const droppedCmds = new Set<string>();
        let keptCmds = s.commands.length;
        for (const c of s.commands) {
          if (bytes <= 700000) break;
          if (c.status === "pending" || c.id === keepCommandId) continue;
          bytes -= utf8Bytes(c) + (keptCmds > 1 ? 1 : 0);
          droppedCmds.add(c.id);
          keptCmds--;
        }
        if (droppedCmds.size) s.commands = s.commands.filter(c => !droppedCmds.has(c.id));
        const droppedEvents = new Set<string>();
        let keptEvents = s.events.length;
        for (const e of s.events) {
          if (bytes <= 700000) break;
          if (e.id === preserve?.eventId) continue;
          bytes -= utf8Bytes(e) + (keptEvents > 1 ? 1 : 0);
          droppedEvents.add(e.id);
          keptEvents--;
        }
        if (droppedEvents.size) s.events = s.events.filter(e => !droppedEvents.has(e.id));
        // Re-measure once before enforcing the 900 KB emergency ceiling.
        bytes = utf8Bytes(s);
        if (bytes > 900000) {
          const emergencyDrop = new Set<string>();
          for (const c of s.commands) {
            if (bytes <= 900000) break;
            if (c.status === "pending") continue;
            bytes -= utf8Bytes(c) + (keptCmds > 1 ? 1 : 0);
            emergencyDrop.add(c.id);
            keptCmds--;
          }
          if (emergencyDrop.size) s.commands = s.commands.filter(c => !emergencyDrop.has(c.id));
          bytes = utf8Bytes(s);
        }
      }
      if (bytes > 900000) throw new HttpError(429, "Device queue is full");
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
      s.commands = [...s.commands.filter(c => c.status !== "pending"), ...pending];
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
    const preserve: { commandId?: string } = {};
    return this.tx(deviceId, s => {
      const c = s.commands.find(c => c.id === commandId);
      if (!c) throw notFound("Command not found");
      if (c.status !== "pending") return c;
      c.status = input.status; c.finishedAt = now;
      if (input.result !== undefined) c.result = input.result;
      if (typeof input.error === "string") c.error = input.error.slice(0, 1000);
      preserve.commandId = commandId;
      return c;
    }, preserve);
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
