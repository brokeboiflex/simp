import { createHmac, randomBytes } from "node:crypto";
import type { DeviceStore, SmsStore, WebhookStore } from "../abstractions.js";
import type { Sms } from "../domain.js";
import { registerDevice, type RegisterDeviceInput, type RegisteredDevice } from "../devices.js";
import {
  badRequest,
  forbidden,
  HttpError,
  IndeterminateDispatchError,
  notFound,
} from "../errors.js";
import {
  attachDispatchStorageError,
  type FcmMessage,
  type FcmSendResponse,
  type SmsTransport,
  type SmsTransportSendOptions,
} from "../fcm.js";
import {
  allowedKeys,
  canonicalId,
  hashApiKey,
  hasInvalidText,
  isUuid,
  JSON_SCHEMA_BLANK_RE,
  LONE_SURROGATE_RE,
  MAX_SIM_NUMBER,
  validateJsonValue,
} from "../utils.js";
import { isAttachmentMetadata, MAX_MMS_ATTACHMENTS, MAX_MMS_SUBJECT } from "../mms.js";
import { enqueueDeviceEventWebhook } from "../webhooks.js";

/** Derived from spec/core/transport.md. Mutators must be synchronous and pure. */
export interface StateStore {
  transact<T>(key: string, mutate: (state: Record<string, any>) => T): Promise<T>;
  /** Loads the object without locking or persisting it; `view` must not rely on changing it. */
  read<T>(key: string, view: (state: Record<string, any>) => T): Promise<T>;
  transactWithDeviceEventWebhook?<T>(
    key: string,
    webhooks: WebhookStore | undefined,
    mutate: (state: Record<string, any>) => {
      result: T;
      webhookEvent?: {
        deviceId: string;
        event: DeviceEvent;
        markEnqueued: () => void;
      };
    },
  ): Promise<T>;
}
export const ALL_SCOPES = ["sms", "voice", "notifications", "signals", "ui", "screen", "data"] as const;
export const CAPABILITY_SCOPES = ALL_SCOPES;
export type Scope = (typeof ALL_SCOPES)[number];
export const EVENT_TYPES = [
  "voice.call",
  "voice.health",
  "notifications.posted",
  "notifications.removed",
  "signals.status",
  "screen.session",
] as const;
export type DeviceEventType = (typeof EVENT_TYPES)[number];
export const MAX_COMMAND_BYTES = 32768;
export const MAX_RESULT_BYTES = 131072;
export const MAX_HEALTH_BYTES = 16384;
export const MAX_EVENT_BYTES = 8192;
const MAX_PENDING_BYTES = 700000;
const MAX_COMPLETED_COMMAND_BYTES = 262144;
const DISPATCHED_L1_SPILL_THRESHOLD = 200;
const DISPATCHED_SPILL_CHUNK = 150;
const DISPATCHED_MAX_SPILL_CHUNKS_PER_PASS = 30;
const DISPATCHED_PAGE_TTL_MS = 72 * 3600 * 1000;
const MAX_DISPATCHED_PAGES = 2000;
const DISPATCHED_L1_HARD_CAP = 4000;
const MAX_EVICTED_COMMANDS = 300;
const READ_ONLY_ROLLBACK = new Error("SIMP_READ_ONLY_ROLLBACK");

interface DispatchedSmsPageRef {
  page: number;
  createdAt: number;
}

function appendDispatchedSmsIds(
  raw: Record<string, any>,
  ids: Iterable<string>,
  maxCap = DISPATCHED_L1_HARD_CAP,
): number {
  const existing = Array.isArray(raw.dispatchedSmsIds)
    ? (raw.dispatchedSmsIds as unknown[]).filter(
        (v): v is string => typeof v === "string" && isUuid(v),
      )
    : [];
  const seen = new Set<string>();
  const out: string[] = [];
  for (const rawId of existing) {
    const cid = canonicalId(rawId);
    if (!seen.has(cid)) {
      seen.add(cid);
      out.push(cid);
    }
  }
  for (const rawId of ids) {
    if (typeof rawId === "string" && isUuid(rawId)) {
      const cid = canonicalId(rawId);
      if (!seen.has(cid)) {
        seen.add(cid);
        out.push(cid);
      }
    }
  }
  const capped = out.length > maxCap ? out.slice(-maxCap) : out;
  if (capped.length > 0) {
    raw.dispatchedSmsIds = capped;
  } else {
    delete raw.dispatchedSmsIds;
  }
  return capped.length;
}

function extractValidDispatchedPages(
  raw: Record<string, any> | undefined,
  now: number,
): DispatchedSmsPageRef[] {
  if (!Array.isArray(raw?.dispatchedSmsPages)) return [];
  const minCreatedAt = now - DISPATCHED_PAGE_TTL_MS;
  const seenPages = new Set<number>();
  const out: DispatchedSmsPageRef[] = [];
  for (const entry of raw!.dispatchedSmsPages as unknown[]) {
    if (
      entry &&
      typeof entry === "object" &&
      typeof (entry as DispatchedSmsPageRef).page === "number" &&
      Number.isInteger((entry as DispatchedSmsPageRef).page) &&
      (entry as DispatchedSmsPageRef).page >= 1 &&
      typeof (entry as DispatchedSmsPageRef).createdAt === "number" &&
      Number.isFinite((entry as DispatchedSmsPageRef).createdAt) &&
      (entry as DispatchedSmsPageRef).createdAt > minCreatedAt
    ) {
      const p = (entry as DispatchedSmsPageRef).page;
      if (!seenPages.has(p)) {
        seenPages.add(p);
        out.push({
          page: p,
          createdAt: (entry as DispatchedSmsPageRef).createdAt,
        });
      }
    }
  }
  return out;
}

function syntheticEvictedCommandId(canonicalSmsId: string): string {
  const h = hashApiKey(`simp:evicted-sms:${canonicalSmsId}`);
  const variantByte = ((parseInt(h.slice(16, 18), 16) & 0x3f) | 0x80)
    .toString(16)
    .padStart(2, "0");
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-5${h.slice(13, 16)}-${variantByte}${h.slice(18, 20)}-${h.slice(20, 32)}`;
}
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
export interface SignedCommandDelivery {
  kind: "command";
  payload: string;
  signature: string;
}
export interface ExpiredSmsCommandRef {
  commandId: string;
  smsId: string;
  smsBatchId?: string;
  expiresAt: number;
  reason: "COMMAND_EXPIRED" | "COMMAND_INDETERMINATE" | "COMMAND_FAILED";
  errorMessage: string;
}
type StoredCommandRecord = CommandRecord & {
  smsExpiredReconciled?: boolean;
  smsDispatchedRecorded?: boolean;
};
interface EvictedCommandSummary {
  id: string;
  idempotencyKey: string;
  type: string;
  scope: Scope;
  paramsHash: string;
  createdAt: number;
  expiresAt: number;
  status: CommandRecord["status"];
  finishedAt?: number;
  error?: string;
}
interface IdempotencyTerminalSummary {
  status: CommandRecord["status"];
  finishedAt?: number;
  error?: string;
}
type StoredDeviceEvent = DeviceEvent & { webhooksEnqueued?: boolean };
function cleanCommandRecord(record: CommandRecord): CommandRecord {
  const {
    smsExpiredReconciled: _reconciled,
    smsDispatchedRecorded: _dispatchedRecorded,
    ...clean
  } = record as StoredCommandRecord;
  return clean;
}
function cleanDeviceEvent(event: DeviceEvent): DeviceEvent {
  return {
    id: event.id,
    sequence: event.sequence,
    type: event.type,
    data: event.data,
    createdAt: event.createdAt,
  };
}
function extractExpiredSmsRef(
  c: StoredCommandRecord,
  now: number,
  allowFutureDone = false,
): ExpiredSmsCommandRef | null {
  if (
    (c.type !== "sms.send" && c.type !== "mms.send") ||
    c.smsExpiredReconciled ||
    typeof c.expiresAt !== "number" ||
    typeof c.params?.smsId !== "string" ||
    !isUuid(c.params.smsId)
  ) {
    return null;
  }
  if (c.status === "failed") {
    const failedAt = typeof c.finishedAt === "number" ? c.finishedAt : now;
    const ref: ExpiredSmsCommandRef = {
      commandId: canonicalId(c.id),
      smsId: canonicalId(c.params.smsId),
      expiresAt: failedAt,
      reason: "COMMAND_FAILED",
      errorMessage:
        typeof c.error === "string" && c.error.trim().length > 0
          ? c.error
          : "Device failed to execute SMS command",
    };
    if (typeof c.params.smsBatchId === "string" && isUuid(c.params.smsBatchId)) {
      ref.smsBatchId = canonicalId(c.params.smsBatchId);
    }
    return ref;
  }
  if (
    (c.status !== "pending" &&
      c.status !== "expired" &&
      c.status !== "indeterminate") ||
    (!allowFutureDone && c.expiresAt > now) ||
    (allowFutureDone && c.status === "pending" && c.expiresAt > now)
  ) {
    return null;
  }
  const isIndeterminate = c.status === "indeterminate";
  const reason = isIndeterminate ? "COMMAND_INDETERMINATE" : "COMMAND_EXPIRED";
  const errorMessage = isIndeterminate
    ? typeof c.error === "string" && c.error.trim().length > 0
      ? c.error
      : "SMS command outcome was indeterminate and no status was reported before expiry"
    : "SMS command expired before device dispatch";
  const ref: ExpiredSmsCommandRef = {
    commandId: canonicalId(c.id),
    smsId: canonicalId(c.params.smsId),
    expiresAt: c.expiresAt,
    reason,
    errorMessage,
  };
  if (typeof c.params.smsBatchId === "string" && isUuid(c.params.smsBatchId)) {
    ref.smsBatchId = canonicalId(c.params.smsBatchId);
  }
  return ref;
}
export function signCommandRecord(
  record: CommandRecord,
  apiKeyHash: string,
): SignedCommandDelivery {
  const {
    status: _status,
    result: _result,
    error: _error,
    finishedAt: _finishedAt,
    smsExpiredReconciled: _reconciled,
    smsDispatchedRecorded: _dispatchedRecorded,
    ...command
  } = record as StoredCommandRecord;
  const payload = Buffer.from(JSON.stringify(command)).toString("base64url");
  return {
    kind: "command",
    payload,
    signature: createHmac("sha256", apiKeyHash).update(payload).digest("hex"),
  };
}
const isPlainObject = (value: unknown): value is Record<string, any> =>
  Boolean(value) && typeof value === "object" && !Array.isArray(value);
export function object(value: unknown): asserts value is Record<string, any> {
  if (!isPlainObject(value)) throw badRequest("Expected object");
}
const scopeSet = new Set<string>(ALL_SCOPES);
export function scopes(value: unknown): Scope[] {
  if (!Array.isArray(value) || value.some(v => typeof v !== "string" || !scopeSet.has(v)))
    throw badRequest("scopes must contain only sms, voice, notifications, signals, ui, screen, and/or data");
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
  if (type.startsWith("screen.")) return "screen";
  if (type.startsWith("data.")) return "data";
  return undefined;
}
const commandTypes = new Set([
  "sms.send", "mms.send", "sms.unseal",
  "voice.preflight", "voice.configure", "voice.dial", "voice.answer", "voice.hangup", "voice.dtmf",
  "notifications.list", "notifications.dismiss", "notifications.action", "notifications.configure",
  "signals.status", "signals.call_log", "signals.sms_log",
  "ui.tree", "ui.find", "ui.tap", "ui.type", "ui.scroll", "ui.gesture", "ui.global", "ui.wait", "ui.screenshot", "ui.service",
  "screen.start", "screen.stop",
  "data.contacts.list", "data.contacts.upsert", "data.contacts.delete",
  "data.clipboard.get", "data.clipboard.set",
  "data.files.list", "data.files.stat", "data.files.mkdir", "data.files.delete", "data.files.pull", "data.files.push",
  "data.apps.list", "data.apps.launch", "data.apps.install", "data.apps.uninstall",
]);
const eventTypes = new Set<string>(EVENT_TYPES);
export const SCREEN_SESSION_ID_RE = /^[A-Za-z0-9_-]{8,64}$/;
export const DATA_STREAM_ID_RE = /^[A-Za-z0-9_-]{16,64}$/;
export const ENROLLMENT_TOKEN_RE = /^[A-Za-z0-9_-]{43,256}$/;
export const DATA_APP_PACKAGE_RE = /^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$/;
export const PROTECTED_DELETE_ROOTS = new Set([
  "/",
  "/data",
  "/system",
  "/vendor",
  "/proc",
  "/sys",
  "/dev",
  "/storage",
  "/sdcard",
  "/storage/emulated",
  "/storage/emulated/0",
]);
const CONTACT_PHONE_TYPES = new Set(["mobile", "home", "work", "main", "other"]);
const CONTACT_EMAIL_TYPES = new Set(["home", "work", "other"]);
const DATA_FILE_PUSH_MODES = new Set(["overwrite", "append", "create_new"]);
const SCREEN_CODECS = new Set(["h264", "h265"]);
const SCREEN_SESSION_STATES = new Set(["active", "ended", "failed"]);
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
  "power_dialog", "lock_screen", "dismiss_notification_shade", "toggle_split_screen", "wake",
]);
const UI_SELECTOR_TEXT_KEYS = ["text", "textContains", "description", "descriptionContains", "hint"] as const;
const UI_SELECTOR_CLEAN_KEYS = ["resourceId", "className"] as const;
const UI_SELECTOR_BOOL_KEYS = ["clickable", "editable", "scrollable", "focused", "checked", "enabled"] as const;
const UI_SELECTOR_KEYS = [...UI_SELECTOR_TEXT_KEYS, ...UI_SELECTOR_CLEAN_KEYS, "packageName", ...UI_SELECTOR_BOOL_KEYS] as const;
const UI_TYPE_SELECTOR_KEYS = UI_SELECTOR_KEYS.filter(key => key !== "text") as readonly (typeof UI_SELECTOR_KEYS)[number][];
const isPackageName = (v: unknown): v is string => typeof v === "string" && PACKAGE_RE.test(v);
const isNoNulString = (v: unknown, min: number, max: number): v is string => {
  if (typeof v !== "string" || v.length > max * 2 || /\0/.test(v) || LONE_SURROGATE_RE.test(v)) return false;
  const codePoints = [...v].length;
  return codePoints >= min && codePoints <= max;
};
const isCleanString = (v: unknown, min: number, max: number): v is string =>
  isNoNulString(v, min, max) && !/[\r\n]/.test(v);
const isNonBlankCleanString = (v: unknown, max: number): v is string =>
  isCleanString(v, 1, max) && !JSON_SCHEMA_BLANK_RE.test(v);
const isDataSingleLineNonBlank = (v: unknown, min: number, max: number): v is string =>
  isNoNulString(v, min, max) && !/[\r\n]/.test(v) && !JSON_SCHEMA_BLANK_RE.test(v);
const isDataPath = (v: unknown): v is string =>
  isNoNulString(v, 1, 4096) && v.startsWith("/");
const isStrictAppPackageName = (v: unknown): v is string =>
  typeof v === "string" && v.length <= 255 && DATA_APP_PACKAGE_RE.test(v);
export function normalizePosixPath(rawPath: string): string {
  const segments: string[] = [];
  for (const part of rawPath.split("/")) {
    if (!part || part === ".") continue;
    if (part === "..") segments.pop();
    else segments.push(part);
  }
  return "/" + segments.join("/");
}
const isNonNegInt = (v: unknown): v is number => Number.isSafeInteger(v) && (v as number) >= 0;
const isIntInRange = (v: unknown, min: number, max: number): v is number =>
  Number.isInteger(v) && (v as number) >= min && (v as number) <= max;
const utf8Bytes = (value: unknown) => Buffer.byteLength(JSON.stringify(value), "utf8");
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
  allowedKeys(input as Record<string, any>, ["type", "params", "idempotencyKey", "ttlMs"], "command");
  if (!commandTypes.has(input.type)) throw badRequest("Unknown command type");
  if (!isNoNulString(input.idempotencyKey, 1, 128))
    throw badRequest("idempotencyKey is required (1-128 characters)");
  const scope = scopeOf(input.type)!;
  const maxTtl = input.type === "sms.send" || input.type === "mms.send" ? 86400000 : 300000;
  if (input.ttlMs !== undefined && (!Number.isInteger(input.ttlMs) || input.ttlMs < 1000 || input.ttlMs > maxTtl))
    throw badRequest("Invalid command TTL");
  const p = input.params;
  const text = (key: string, max = 256) => {
    if (!isCleanString(p[key], 1, max)) throw badRequest(`Invalid ${key}`);
  };
  const checkSimNumber = () => {
    if (p.simNumber !== undefined && (!Number.isInteger(p.simNumber) || p.simNumber < 1 || p.simNumber > MAX_SIM_NUMBER))
      throw badRequest("Invalid SIM slot");
  };
  if (input.type === "voice.preflight") {
    allowedKeys(p, [], input.type);
  }
  if (input.type === "voice.dial") {
    allowedKeys(p, ["number", "mode", "sipTarget", "simNumber"], input.type);
    checkSimNumber();
    text("number", 16);
    if (!/^\+[1-9]\d{6,14}$/.test(p.number)) throw badRequest("Use an international phone number");
    if (!["sip", "raw"].includes(p.mode)) throw badRequest("mode must be sip or raw");
    if (p.sipTarget !== undefined) text("sipTarget", 128);
  }
  if (input.type === "voice.answer") {
    allowedKeys(p, ["callId", "mode"], input.type);
    text("callId", 128);
    if (p.mode !== "raw") throw badRequest("Explicit answers use raw mode");
  }
  if (input.type === "voice.hangup") {
    allowedKeys(p, ["callId"], input.type);
    text("callId", 128);
  }
  if (input.type === "voice.dtmf") {
    allowedKeys(p, ["callId", "digit"], input.type);
    text("callId", 128);
    if (typeof p.digit !== "string" || !/^[0-9*#A-D]$/.test(p.digit)) throw badRequest("Invalid DTMF digit");
  }
  if (input.type === "voice.configure") {
    allowedKeys(p, ["host", "port", "username", "password", "inboundNumber", "simNumber"], input.type);
    checkSimNumber();
    for (const key of ["host", "username", "password", "inboundNumber"]) text(key);
    if (!/^[a-zA-Z0-9.-]+$/.test(p.host)) throw badRequest("Invalid SIP host");
    if (!/^[a-zA-Z0-9+_.-]+$/.test(p.username) || !/^[a-zA-Z0-9+_.-]+$/.test(p.inboundNumber)) throw badRequest("Invalid SIP identity");
    if (p.port !== undefined && (!Number.isInteger(p.port) || p.port < 1 || p.port > 65535)) throw badRequest("Invalid SIP port");
  }
  if (input.type === "sms.send") {
    allowedKeys(p, ["smsId", "smsBatchId", "message", "recipients", "simNumber"], input.type);
    checkSimNumber();
    if (
      !isUuid(p.smsId) ||
      !isUuid(p.smsBatchId) ||
      typeof p.message !== "string" ||
      !p.message ||
      hasInvalidText(p.message) ||
      !Array.isArray(p.recipients) ||
      p.recipients.length !== 1 ||
      typeof p.recipients[0] !== "string" ||
      hasInvalidText(p.recipients[0]) ||
      JSON_SCHEMA_BLANK_RE.test(p.recipients[0])
    ) {
      throw badRequest("Invalid SMS command");
    }
  }
  // sms.send params plus subject and attachment metadata; the text may be empty.
  if (input.type === "mms.send") {
    allowedKeys(p, ["smsId", "smsBatchId", "message", "recipients", "subject", "attachments", "simNumber"], input.type);
    checkSimNumber();
    if (
      !isUuid(p.smsId) ||
      !isUuid(p.smsBatchId) ||
      typeof p.message !== "string" ||
      hasInvalidText(p.message) ||
      !Array.isArray(p.recipients) ||
      p.recipients.length !== 1 ||
      typeof p.recipients[0] !== "string" ||
      hasInvalidText(p.recipients[0]) ||
      JSON_SCHEMA_BLANK_RE.test(p.recipients[0]) ||
      (p.subject !== undefined && (typeof p.subject !== "string" || !p.subject || hasInvalidText(p.subject) || [...p.subject].length > MAX_MMS_SUBJECT)) ||
      !Array.isArray(p.attachments) ||
      !p.attachments.length ||
      p.attachments.length > MAX_MMS_ATTACHMENTS ||
      !p.attachments.every(isAttachmentMetadata)
    ) {
      throw badRequest("Invalid MMS command");
    }
  }
  if (input.type === "sms.unseal") {
    allowedKeys(p, ["enabled", "maxCount", "intervalMs", "reboot"], input.type);
    if (p.enabled !== undefined && typeof p.enabled !== "boolean") throw badRequest("Invalid enabled");
    if (p.maxCount !== undefined && !isIntInRange(p.maxCount, 1, 2147483647)) throw badRequest("Invalid maxCount");
    if (p.intervalMs !== undefined && !isIntInRange(p.intervalMs, 1, 86400000)) throw badRequest("Invalid intervalMs");
    if (p.reboot !== undefined && typeof p.reboot !== "boolean") throw badRequest("Invalid reboot");
    if (p.enabled === false && (p.maxCount !== undefined || p.intervalMs !== undefined)) {
      throw badRequest("maxCount and intervalMs must be omitted when enabled is false");
    }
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
      (!isNoNulString(p.replyText, 1, 2000) || JSON_SCHEMA_BLANK_RE.test(p.replyText))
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
  if (input.type === "ui.service") {
    allowedKeys(p, ["enabled"], input.type);
    if (typeof p.enabled !== "boolean") throw badRequest("Invalid enabled");
  }
  if (input.type === "screen.start") {
    allowedKeys(p, ["sessionId", "codec", "maxSize", "maxFps", "bitRate", "control", "wake"], input.type);
    if (typeof p.sessionId !== "string" || !SCREEN_SESSION_ID_RE.test(p.sessionId)) throw badRequest("Invalid sessionId");
    if (p.codec !== undefined && (typeof p.codec !== "string" || !SCREEN_CODECS.has(p.codec))) throw badRequest("Invalid codec");
    if (p.maxSize !== undefined && !isIntInRange(p.maxSize, 240, 4096)) throw badRequest("Invalid maxSize");
    if (p.maxFps !== undefined && !isIntInRange(p.maxFps, 1, 120)) throw badRequest("Invalid maxFps");
    if (p.bitRate !== undefined && !isIntInRange(p.bitRate, 100000, 50000000)) throw badRequest("Invalid bitRate");
    if (p.control !== undefined && typeof p.control !== "boolean") throw badRequest("Invalid control");
    if (p.wake !== undefined && typeof p.wake !== "boolean") throw badRequest("Invalid wake");
  }
  if (input.type === "screen.stop") {
    allowedKeys(p, ["sessionId"], input.type);
    if (typeof p.sessionId !== "string" || !SCREEN_SESSION_ID_RE.test(p.sessionId)) throw badRequest("Invalid sessionId");
  }
  if (input.type === "data.contacts.list") {
    allowedKeys(p, ["query", "phone", "limit", "offset"], input.type);
    if (p.query !== undefined && !isNoNulString(p.query, 1, 200)) throw badRequest("Invalid query");
    if (p.phone !== undefined && !isNoNulString(p.phone, 1, 64)) throw badRequest("Invalid phone");
    if (p.limit !== undefined && !isIntInRange(p.limit, 1, 200)) throw badRequest("Invalid limit");
    if (p.offset !== undefined && !isIntInRange(p.offset, 0, 10000)) throw badRequest("Invalid offset");
  }
  if (input.type === "data.contacts.upsert") {
    allowedKeys(p, ["lookupKey", "displayName", "phones", "emails", "organization", "note"], input.type);
    if (p.lookupKey !== undefined && !isDataSingleLineNonBlank(p.lookupKey, 1, 256))
      throw badRequest("Invalid lookupKey");
    if (!isNoNulString(p.displayName, 1, 200) || JSON_SCHEMA_BLANK_RE.test(p.displayName))
      throw badRequest("Invalid displayName");
    if (p.phones !== undefined) {
      if (!Array.isArray(p.phones) || p.phones.length > 20) throw badRequest("Invalid phones");
      for (const item of p.phones) {
        if (!isPlainObject(item)) throw badRequest("Invalid phone entry");
        allowedKeys(item, ["number", "type", "label"], "data.contacts.upsert phone");
        if (!isDataSingleLineNonBlank(item.number, 1, 64)) throw badRequest("Invalid phone number");
        if (item.type !== undefined && (typeof item.type !== "string" || !CONTACT_PHONE_TYPES.has(item.type)))
          throw badRequest("Invalid phone type");
        if (item.label !== undefined && !isNoNulString(item.label, 1, 64))
          throw badRequest("Invalid phone label");
      }
    }
    if (p.emails !== undefined) {
      if (!Array.isArray(p.emails) || p.emails.length > 20) throw badRequest("Invalid emails");
      for (const item of p.emails) {
        if (!isPlainObject(item)) throw badRequest("Invalid email entry");
        allowedKeys(item, ["address", "type", "label"], "data.contacts.upsert email");
        if (!isDataSingleLineNonBlank(item.address, 1, 254)) throw badRequest("Invalid email address");
        if (item.type !== undefined && (typeof item.type !== "string" || !CONTACT_EMAIL_TYPES.has(item.type)))
          throw badRequest("Invalid email type");
        if (item.label !== undefined && !isNoNulString(item.label, 1, 64))
          throw badRequest("Invalid email label");
      }
    }
    if (p.organization !== undefined) {
      if (!isPlainObject(p.organization)) throw badRequest("Invalid organization");
      allowedKeys(p.organization, ["company", "title"], "data.contacts.upsert organization");
      if (p.organization.company !== undefined && !isNoNulString(p.organization.company, 1, 200))
        throw badRequest("Invalid organization company");
      if (p.organization.title !== undefined && !isNoNulString(p.organization.title, 1, 200))
        throw badRequest("Invalid organization title");
    }
    if (p.note !== undefined && !isNoNulString(p.note, 0, 2000)) throw badRequest("Invalid note");
  }
  if (input.type === "data.contacts.delete") {
    allowedKeys(p, ["lookupKey"], input.type);
    if (!isDataSingleLineNonBlank(p.lookupKey, 1, 256)) throw badRequest("Invalid lookupKey");
  }
  if (input.type === "data.clipboard.get") {
    allowedKeys(p, [], input.type);
  }
  if (input.type === "data.clipboard.set") {
    allowedKeys(p, ["text"], input.type);
    if (!isNoNulString(p.text, 0, 32000)) throw badRequest("Invalid text");
  }
  if (input.type === "data.files.list") {
    allowedKeys(p, ["path", "limit", "offset"], input.type);
    if (!isDataPath(p.path)) throw badRequest("Invalid path");
    if (p.limit !== undefined && !isIntInRange(p.limit, 1, 500)) throw badRequest("Invalid limit");
    if (p.offset !== undefined && !isIntInRange(p.offset, 0, 50000)) throw badRequest("Invalid offset");
  }
  if (input.type === "data.files.stat") {
    allowedKeys(p, ["path"], input.type);
    if (!isDataPath(p.path)) throw badRequest("Invalid path");
  }
  if (input.type === "data.files.mkdir") {
    allowedKeys(p, ["path", "parents"], input.type);
    if (!isDataPath(p.path)) throw badRequest("Invalid path");
    if (p.parents !== undefined && typeof p.parents !== "boolean") throw badRequest("Invalid parents");
  }
  if (input.type === "data.files.delete") {
    allowedKeys(p, ["path", "recursive"], input.type);
    if (!isDataPath(p.path)) throw badRequest("Invalid path");
    if (p.recursive !== undefined && typeof p.recursive !== "boolean") throw badRequest("Invalid recursive");
    const normalized = normalizePosixPath(p.path);
    if (normalized === "/" || (p.recursive === true && PROTECTED_DELETE_ROOTS.has(normalized)))
      throw badRequest("Refusing to delete protected root path");
  }
  if (input.type === "data.files.pull") {
    allowedKeys(p, ["path", "streamId"], input.type);
    if (!isDataPath(p.path)) throw badRequest("Invalid path");
    if (typeof p.streamId !== "string" || !DATA_STREAM_ID_RE.test(p.streamId))
      throw badRequest("Invalid streamId");
  }
  if (input.type === "data.files.push") {
    allowedKeys(p, ["path", "streamId", "mode", "parents"], input.type);
    if (!isDataPath(p.path)) throw badRequest("Invalid path");
    if (typeof p.streamId !== "string" || !DATA_STREAM_ID_RE.test(p.streamId))
      throw badRequest("Invalid streamId");
    if (p.mode !== undefined && (typeof p.mode !== "string" || !DATA_FILE_PUSH_MODES.has(p.mode)))
      throw badRequest("Invalid mode");
    if (p.parents !== undefined && typeof p.parents !== "boolean") throw badRequest("Invalid parents");
  }
  if (input.type === "data.apps.list") {
    allowedKeys(p, ["includeSystem", "query", "limit", "offset"], input.type);
    if (p.includeSystem !== undefined && typeof p.includeSystem !== "boolean")
      throw badRequest("Invalid includeSystem");
    if (p.query !== undefined && !isNoNulString(p.query, 1, 200)) throw badRequest("Invalid query");
    if (p.limit !== undefined && !isIntInRange(p.limit, 1, 500)) throw badRequest("Invalid limit");
    if (p.offset !== undefined && !isIntInRange(p.offset, 0, 10000)) throw badRequest("Invalid offset");
  }
  if (input.type === "data.apps.launch") {
    allowedKeys(p, ["packageName"], input.type);
    if (!isStrictAppPackageName(p.packageName)) throw badRequest("Invalid packageName");
  }
  if (input.type === "data.apps.install") {
    allowedKeys(p, ["streamId", "allowDowngrade", "grantRuntimePermissions"], input.type);
    if (typeof p.streamId !== "string" || !DATA_STREAM_ID_RE.test(p.streamId))
      throw badRequest("Invalid streamId");
    if (p.allowDowngrade !== undefined && typeof p.allowDowngrade !== "boolean")
      throw badRequest("Invalid allowDowngrade");
    if (p.grantRuntimePermissions !== undefined && typeof p.grantRuntimePermissions !== "boolean")
      throw badRequest("Invalid grantRuntimePermissions");
  }
  if (input.type === "data.apps.uninstall") {
    allowedKeys(p, ["packageName", "keepData"], input.type);
    if (!isStrictAppPackageName(p.packageName)) throw badRequest("Invalid packageName");
    if (p.keepData !== undefined && typeof p.keepData !== "boolean") throw badRequest("Invalid keepData");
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
  webhooks?: WebhookStore;
  onQueued: (deviceId: string, deliveries?: SignedCommandDelivery[]) => Promise<void> = async () => {};
  onGrantsChanged: (deviceId: string, grants: Scope[]) => void = () => {};
  onEvent: (deviceId: string, event: DeviceEvent) => Promise<void> | void = () => {};
  private readonly submitLocks = new Map<string, Promise<void>>();
  private readonly spillLocks = new Map<string, Promise<void>>();
  private readonly observedEvents = new Set<string>();
  private readonly unobservedInDoubtEvents = new Set<string>();
  constructor(readonly devices: DeviceStore, readonly store: StateStore, readonly now = Date.now) {}
  private rememberObservedEvent(obsKey: string) {
    this.observedEvents.delete(obsKey);
    this.observedEvents.add(obsKey);
    while (this.observedEvents.size > 4096) {
      const oldest = this.observedEvents.values().next().value;
      if (oldest === undefined) break;
      this.observedEvents.delete(oldest);
    }
  }
  private rememberInDoubtEvent(obsKey: string) {
    this.unobservedInDoubtEvents.delete(obsKey);
    this.unobservedInDoubtEvents.add(obsKey);
    while (this.unobservedInDoubtEvents.size > 1024) {
      const oldest = this.unobservedInDoubtEvents.values().next().value;
      if (oldest === undefined) break;
      this.unobservedInDoubtEvents.delete(oldest);
    }
  }
  private static readonly SUBMIT_OP_TIMEOUT_MS = 30_000;
  private async withSubmitLock<T>(deviceId: string, fn: () => Promise<T>): Promise<T> {
    const key = canonicalId(deviceId);
    const prev = this.submitLocks.get(key) ?? Promise.resolve();
    let release!: () => void;
    const gate = new Promise<void>(resolve => { release = resolve; });
    const tail = prev.then(() => gate);
    this.submitLocks.set(key, tail);
    await prev;
    let timer: ReturnType<typeof setTimeout> | undefined;
    try {
      return await Promise.race([
        fn(),
        new Promise<never>((_, reject) => {
          timer = setTimeout(() => {
            reject(new Error("Device command transaction timed out"));
          }, ControlPlane.SUBMIT_OP_TIMEOUT_MS);
          (timer as { unref?: () => void }).unref?.();
        }),
      ]);
    } finally {
      if (timer !== undefined) clearTimeout(timer);
      release();
      if (this.submitLocks.get(key) === tail) {
        this.submitLocks.delete(key);
      }
    }
  }
  private applyDeviceTx<T>(
    raw: Record<string, any>,
    fn: (s: ReturnType<typeof stateDefaults>) => T,
    preserve?: {
      commandId?: string;
      eventId?: string;
      onAfterTx?: (raw: Record<string, any>) => void;
    },
  ): T {
    const s = stateDefaults(raw);
    const result = fn(s);
    s.events = s.events.slice(-500);
    const doneAll = s.commands.filter(c => c.status !== "pending");
    const pending = s.commands.filter(c => c.status === "pending");
    // Scan doneAll BEFORE slicing to 100 so simultaneously expiring pending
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

    const nowForEvict = this.now();
    const isActiveEvictedSummary = (v: unknown): v is EvictedCommandSummary =>
      Boolean(v) &&
      typeof v === "object" &&
      typeof (v as EvictedCommandSummary).id === "string" &&
      typeof (v as EvictedCommandSummary).idempotencyKey === "string" &&
      typeof (v as EvictedCommandSummary).type === "string" &&
      typeof (v as EvictedCommandSummary).scope === "string" &&
      typeof (v as EvictedCommandSummary).paramsHash === "string" &&
      typeof (v as EvictedCommandSummary).expiresAt === "number" &&
      (v as EvictedCommandSummary).expiresAt > nowForEvict;

    if (Array.isArray(raw.evictedCommands)) {
      const activeExisting = (raw.evictedCommands as unknown[])
        .filter(isActiveEvictedSummary)
        .slice(-MAX_EVICTED_COMMANDS);
      if (activeExisting.length > 0) {
        raw.evictedCommands = activeExisting;
      } else {
        delete raw.evictedCommands;
      }
    }
    if (Array.isArray(raw.dispatchedSmsPages)) {
      const validPages = extractValidDispatchedPages(raw, nowForEvict).slice(
        -MAX_DISPATCHED_PAGES,
      );
      if (validPages.length > 0) {
        raw.dispatchedSmsPages = validPages;
      } else {
        delete raw.dispatchedSmsPages;
      }
    }

    const recordEvictedCommands = (
      evicted: ReadonlyArray<CommandRecord>,
      maxEvicted = MAX_EVICTED_COMMANDS,
    ) => {
      if (evicted.length === 0) return;
      const evictedSmsRefs: ExpiredSmsCommandRef[] = [];
      const evictedDispatchedSmsIds: string[] = [];
      const newSummaries: EvictedCommandSummary[] = [];
      for (const c of evicted) {
        if (typeof c.expiresAt === "number" && c.expiresAt > nowForEvict) {
          const shortErr =
            (c.status === "failed" || c.status === "indeterminate") &&
            typeof c.error === "string" &&
            c.error.length > 0
              ? [...c.error].slice(0, 256).join("")
              : undefined;
          newSummaries.push({
            id: c.id,
            idempotencyKey: c.idempotencyKey,
            type: c.type,
            scope: c.scope,
            paramsHash: hashApiKey(canonical(c.params)),
            createdAt: c.createdAt,
            expiresAt: c.expiresAt,
            status: c.status,
            ...(c.finishedAt !== undefined ? { finishedAt: c.finishedAt } : {}),
            ...(shortErr !== undefined ? { error: shortErr } : {}),
          });
        }
        const ref = extractExpiredSmsRef(
          c as StoredCommandRecord,
          nowForEvict,
          true,
        );
        if (ref) {
          evictedSmsRefs.push(ref);
        } else if (
          !(c as StoredCommandRecord).smsDispatchedRecorded &&
          (c.type === "sms.send" || c.type === "mms.send") &&
          typeof c.params?.smsId === "string" &&
          isUuid(c.params.smsId)
        ) {
          evictedDispatchedSmsIds.push(canonicalId(c.params.smsId));
        }
      }
      if (newSummaries.length > 0) {
        const existingEvicted = Array.isArray(raw.evictedCommands)
          ? (raw.evictedCommands as unknown[]).filter(isActiveEvictedSummary)
          : [];
        const combinedEvicted = [...existingEvicted, ...newSummaries];
        const seenEvictedKeys = new Set<string>();
        const dedupedEvictedRev: EvictedCommandSummary[] = [];
        for (let i = combinedEvicted.length - 1; i >= 0; i--) {
          const item = combinedEvicted[i]!;
          if (!seenEvictedKeys.has(item.idempotencyKey)) {
            seenEvictedKeys.add(item.idempotencyKey);
            dedupedEvictedRev.push(item);
          }
        }
        dedupedEvictedRev.reverse();
        const sliced = dedupedEvictedRev.slice(-maxEvicted);
        if (sliced.length > 0) {
          raw.evictedCommands = sliced;
        } else {
          delete raw.evictedCommands;
        }
      }
      if (evictedSmsRefs.length > 0) {
        const existingBacklog = Array.isArray(raw.expiredSmsBacklog)
          ? (raw.expiredSmsBacklog as ExpiredSmsCommandRef[])
          : [];
        const seenBacklog = new Set(
          existingBacklog.map(item => canonicalId(item.commandId)),
        );
        for (const ref of evictedSmsRefs) {
          if (!seenBacklog.has(ref.commandId)) {
            seenBacklog.add(ref.commandId);
            existingBacklog.push(ref);
          }
        }
        raw.expiredSmsBacklog = existingBacklog.slice(-2000);
      }
      if (evictedDispatchedSmsIds.length > 0) {
        appendDispatchedSmsIds(raw, evictedDispatchedSmsIds, DISPATCHED_L1_HARD_CAP);
      }
    };

    const retainedAfterRing = new Set(s.commands.map(c => canonicalId(c.id)));
    recordEvictedCommands(
      doneAll.filter(c => !retainedAfterRing.has(canonicalId(c.id))),
    );

    let bytes = utf8Bytes(raw);
    if (bytes > 700000) {
      // 1. FIRST: trim internal metadata before dropping any retained completed commands or events.
      // Never trim unspilled raw.dispatchedSmsIds here — dropping unspilled IDs would cause false
      // DISPATCH_INTERRUPTED reconciliation before spillDispatchedSmsIds persists them to L2 pages.
      let trimmedInternal = false;
      if (
        Array.isArray(raw.evictedCommands) &&
        raw.evictedCommands.length > 100
      ) {
        raw.evictedCommands = raw.evictedCommands.slice(-100);
        trimmedInternal = true;
      }
      if (
        Array.isArray(raw.dispatchedSmsPages) &&
        raw.dispatchedSmsPages.length > 500
      ) {
        raw.dispatchedSmsPages = raw.dispatchedSmsPages.slice(-500);
        trimmedInternal = true;
      }
      if (
        Array.isArray(raw.expiredSmsBacklog) &&
        raw.expiredSmsBacklog.length > 500
      ) {
        raw.expiredSmsBacklog = raw.expiredSmsBacklog.slice(-500);
        trimmedInternal = true;
      }
      if (trimmedInternal) {
        bytes = utf8Bytes(raw);
      }

      const dispatchedCount = Array.isArray(raw.dispatchedSmsIds)
        ? raw.dispatchedSmsIds.length
        : 0;
      const minSpillCount =
        dispatchedCount >= DISPATCHED_L1_SPILL_THRESHOLD
          ? dispatchedCount - (DISPATCHED_L1_SPILL_THRESHOLD - 1)
          : 0;
      const reclaimableSpillBytes =
        minSpillCount > 0 ? Math.max(0, minSpillCount * 38 - 64) : 0;
      const pruneTargetBytes = Math.min(860000, 700000 + reclaimableSpillBytes);

      // 2. SECOND (only if still > pruneTargetBytes): prune oldest completed commands (preserving keepCommandId).
      let keptCmds = s.commands.length;
      if (bytes > pruneTargetBytes) {
        const droppedCmds = new Set<string>();
        const droppedCmdRecords: CommandRecord[] = [];
        for (const c of s.commands) {
          if (bytes <= pruneTargetBytes) break;
          if (c.status === "pending" || c.id === keepCommandId) continue;
          bytes -= utf8Bytes(c) + (keptCmds > 1 ? 1 : 0);
          droppedCmds.add(c.id);
          droppedCmdRecords.push(c);
          keptCmds--;
        }
        if (droppedCmds.size) {
          s.commands = s.commands.filter(c => !droppedCmds.has(c.id));
          recordEvictedCommands(droppedCmdRecords, 100);
          bytes = utf8Bytes(raw);
        }
      }

      // 3. THIRD (only if still > pruneTargetBytes): prune oldest retained events (preserving preserve?.eventId).
      if (bytes > pruneTargetBytes) {
        const droppedEvents = new Set<string>();
        let keptEvents = s.events.length;
        for (const e of s.events) {
          if (bytes <= pruneTargetBytes) break;
          if (e.id === preserve?.eventId) continue;
          bytes -= utf8Bytes(e) + (keptEvents > 1 ? 1 : 0);
          droppedEvents.add(e.id);
          keptEvents--;
        }
        if (droppedEvents.size) {
          s.events = s.events.filter(e => !droppedEvents.has(e.id));
        }
        bytes = utf8Bytes(raw);
      }

      if (bytes > 900000) {
        const emergencyDrop = new Set<string>();
        const emergencyRecords: CommandRecord[] = [];
        keptCmds = s.commands.length;
        for (const c of s.commands) {
          if (bytes <= 900000) break;
          if (c.status === "pending") continue;
          bytes -= utf8Bytes(c) + (keptCmds > 1 ? 1 : 0);
          emergencyDrop.add(c.id);
          emergencyRecords.push(c);
          keptCmds--;
        }
        if (emergencyDrop.size) {
          s.commands = s.commands.filter(c => !emergencyDrop.has(c.id));
          recordEvictedCommands(emergencyRecords, 100);
        }
        if (
          Array.isArray(raw.dispatchedSmsPages) &&
          raw.dispatchedSmsPages.length > 500
        ) {
          raw.dispatchedSmsPages = raw.dispatchedSmsPages.slice(-500);
        }
        if (
          Array.isArray(raw.evictedCommands) &&
          raw.evictedCommands.length > 100
        ) {
          raw.evictedCommands = raw.evictedCommands.slice(-100);
        }
        bytes = utf8Bytes(raw);
      }
    }
    if (bytes > 900000) throw new HttpError(429, "Device queue is full");
    preserve?.onAfterTx?.(raw);
    return result;
  }
  private tx<T>(
    deviceId: string,
    fn: (s: ReturnType<typeof stateDefaults>) => T,
    preserve?: {
      commandId?: string;
      eventId?: string;
      onAfterTx?: (raw: Record<string, any>) => void;
    },
  ) {
    if (!isUuid(deviceId)) throw badRequest("Invalid device id");
    // State keys use the lowercase id, so case never selects a different device state.
    return this.store.transact(`device:${canonicalId(deviceId)}`, raw =>
      this.applyDeviceTx(raw, fn, preserve),
    );
  }
  async spillDispatchedSmsIds(deviceId: string): Promise<void> {
    if (!isUuid(deviceId)) return;
    const devId = canonicalId(deviceId);
    const prev = this.spillLocks.get(devId) ?? Promise.resolve();
    let release!: () => void;
    const gate = new Promise<void>(resolve => {
      release = resolve;
    });
    const tail = prev.then(() => gate);
    this.spillLocks.set(devId, tail);
    await prev;
    try {
      for (let iter = 0; iter < DISPATCHED_MAX_SPILL_CHUNKS_PER_PASS; iter++) {
        const snapshot = await this.store.read(`device:${devId}`, raw => {
          const ids = Array.isArray(raw?.dispatchedSmsIds)
            ? (raw.dispatchedSmsIds as unknown[])
                .filter((v): v is string => typeof v === "string" && isUuid(v))
                .map(v => canonicalId(v))
            : [];
          if (ids.length < DISPATCHED_L1_SPILL_THRESHOLD) {
            return null;
          }
          const pageNum =
            typeof raw?.dispatchedSmsNextPage === "number" &&
            Number.isFinite(raw.dispatchedSmsNextPage) &&
            raw.dispatchedSmsNextPage >= 1
              ? Math.trunc(raw.dispatchedSmsNextPage)
              : 1;
          return {
            chunk: ids.slice(0, DISPATCHED_SPILL_CHUNK),
            pageNum,
          };
        });
        if (!snapshot || snapshot.chunk.length === 0) break;

        const now = this.now();
        const seenChunk = new Set<string>();
        const dedupedChunk: string[] = [];
        for (const id of snapshot.chunk) {
          if (!seenChunk.has(id)) {
            seenChunk.add(id);
            dedupedChunk.push(id);
          }
        }
        const { pageNum } = snapshot;
        const pageKey = `sms_dispatched:${devId}:${pageNum}`;

        // Phase 1: Durably persist the spillover page BEFORE removing IDs from L1.
        await this.store.transact(pageKey, pageDoc => {
          const existingIds = Array.isArray(pageDoc.ids)
            ? (pageDoc.ids as unknown[]).filter(
                (v): v is string => typeof v === "string" && isUuid(v),
              )
            : [];
          const seen = new Set<string>();
          const merged: string[] = [];
          for (const rawId of existingIds) {
            const cid = canonicalId(rawId);
            if (!seen.has(cid)) {
              seen.add(cid);
              merged.push(cid);
            }
          }
          for (const cid of dedupedChunk) {
            if (!seen.has(cid)) {
              seen.add(cid);
              merged.push(cid);
            }
          }
          pageDoc.createdAt =
            typeof pageDoc.createdAt === "number" &&
            Number.isFinite(pageDoc.createdAt)
              ? pageDoc.createdAt
              : now;
          pageDoc.ids = merged;
        });

        // Phase 2: Atomically remove spilled IDs from L1 and register pageNum in dispatchedSmsPages.
        const commitNow = this.now();
        const minCreatedAt = commitNow - DISPATCHED_PAGE_TTL_MS;
        const { remainingCount, prunedPages } = await this.store.transact(
          `device:${devId}`,
          raw => {
            const currentIds = Array.isArray(raw.dispatchedSmsIds)
              ? (raw.dispatchedSmsIds as unknown[])
                  .filter(
                    (v): v is string => typeof v === "string" && isUuid(v),
                  )
                  .map(v => canonicalId(v))
              : [];
            const remaining = currentIds.filter(id => !seenChunk.has(id));
            if (remaining.length > 0) {
              raw.dispatchedSmsIds = remaining;
            } else {
              delete raw.dispatchedSmsIds;
            }

            const pruned: number[] = [];
            const keptPages: DispatchedSmsPageRef[] = [];
            const seenPageNums = new Set<number>();
            if (Array.isArray(raw.dispatchedSmsPages)) {
              for (const item of raw.dispatchedSmsPages as unknown[]) {
                if (
                  item &&
                  typeof item === "object" &&
                  typeof (item as DispatchedSmsPageRef).page === "number" &&
                  Number.isInteger((item as DispatchedSmsPageRef).page) &&
                  (item as DispatchedSmsPageRef).page >= 1 &&
                  typeof (item as DispatchedSmsPageRef).createdAt === "number"
                ) {
                  const p = (item as DispatchedSmsPageRef).page;
                  const ts = (item as DispatchedSmsPageRef).createdAt;
                  if (ts <= minCreatedAt) {
                    if (p !== pageNum) pruned.push(p);
                  } else if (!seenPageNums.has(p)) {
                    seenPageNums.add(p);
                    keptPages.push({ page: p, createdAt: ts });
                  }
                }
              }
            }
            if (!seenPageNums.has(pageNum)) {
              seenPageNums.add(pageNum);
              keptPages.push({ page: pageNum, createdAt: now });
            }
            if (keptPages.length > MAX_DISPATCHED_PAGES) {
              const overflowCount = keptPages.length - MAX_DISPATCHED_PAGES;
              for (let i = 0; i < overflowCount; i++) {
                const dropped = keptPages[i]!;
                if (dropped.page !== pageNum) pruned.push(dropped.page);
              }
              keptPages.splice(0, overflowCount);
            }
            raw.dispatchedSmsPages = keptPages;

            const curNext =
              typeof raw.dispatchedSmsNextPage === "number" &&
              Number.isFinite(raw.dispatchedSmsNextPage) &&
              raw.dispatchedSmsNextPage >= 1
                ? Math.trunc(raw.dispatchedSmsNextPage)
                : 1;
            raw.dispatchedSmsNextPage = Math.max(pageNum + 1, curNext);

            return {
              remainingCount: remaining.length,
              prunedPages: pruned,
            };
          },
        );

        for (const oldPage of prunedPages) {
          await this.store
            .transact(`sms_dispatched:${devId}:${oldPage}`, doc => {
              for (const k of Object.keys(doc)) delete doc[k];
            })
            .catch(() => {});
        }

        if (remainingCount < DISPATCHED_L1_SPILL_THRESHOLD) {
          break;
        }
      }
    } finally {
      release();
      if (this.spillLocks.get(devId) === tail) {
        this.spillLocks.delete(devId);
      }
    }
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
  async submit(
    deviceId: string,
    input: CommandInput,
    options?: { skipOnQueued?: boolean },
  ): Promise<CommandRecord> {
    if (!isUuid(deviceId)) throw badRequest("Invalid device id");
    deviceId = canonicalId(deviceId);
    const scope = validateCommand(input);
    const canonicalInputParams = canonical(input.params);
    const inputParamsHash = hashApiKey(canonicalInputParams);
    let deviceKeyHash: string | null | undefined;
    let shouldSpill = false;
    const result = await this.withSubmitLock(deviceId, async () => {
      const device = await this.requireEnabled(deviceId);
      deviceKeyHash = device.apiKeyHash;
      const now = this.now();
      const id = crypto.randomUUID();
      const idempKey = `idempotency:${deviceId}:${hashApiKey(input.idempotencyKey)}`;
      let createdEnvelope = false;
      let idempTerminal: IdempotencyTerminalSummary | undefined;
      const envelope = await this.store.transact(idempKey, s => {
        createdEnvelope = false;
        idempTerminal = undefined;
        if (s.command && typeof s.command === "object" && typeof s.command.id === "string") {
          if (s.command.type !== input.type || canonical(s.command.params) !== canonicalInputParams) {
            throw new HttpError(409, "Idempotency key has different parameters");
          }
          if (
            s.terminal &&
            typeof s.terminal === "object" &&
            typeof (s.terminal as IdempotencyTerminalSummary).status === "string"
          ) {
            idempTerminal = structuredClone(s.terminal as IdempotencyTerminalSummary);
          }
          return s.command as Command;
        }
        createdEnvelope = true;
        const command: Command = {
          version: 1,
          id,
          deviceId,
          type: input.type,
          scope,
          params: structuredClone(input.params),
          idempotencyKey: input.idempotencyKey,
          createdAt: now,
          expiresAt: now + (input.ttlMs ?? 120000),
        };
        s.command = command;
        return command;
      });
      try {
        return await this.tx<CommandRecord>(deviceId, s => {
          if (!s.grants.includes(scope)) throw forbidden(`Device has no ${scope} grant`);
          if (s.capabilities.length && !s.capabilities.includes(scope)) throw badRequest(`Device does not provide ${scope}`);
          const prior = s.commands.find(c => c.idempotencyKey === input.idempotencyKey);
          if (prior) {
            if (prior.type !== input.type || canonical(prior.params) !== canonicalInputParams) {
              throw new HttpError(409, "Idempotency key has different parameters");
            }
            if (prior.status === "pending" && prior.expiresAt <= now) {
              prior.status = "expired";
            }
            return cleanCommandRecord(prior);
          }
          const rawState = s as Record<string, any>;
          if (Array.isArray(rawState.evictedCommands)) {
            const evicted = (rawState.evictedCommands as EvictedCommandSummary[]).find(
              c => c && c.idempotencyKey === input.idempotencyKey,
            );
            if (evicted) {
              if (evicted.type !== input.type || evicted.paramsHash !== inputParamsHash) {
                throw new HttpError(409, "Idempotency key has different parameters");
              }
              const effectiveStatus =
                evicted.status === "pending" && evicted.expiresAt <= now
                  ? "expired"
                  : evicted.status;
              const recovered: CommandRecord = {
                version: 1,
                id: evicted.id,
                deviceId,
                type: evicted.type,
                scope: evicted.scope,
                params: structuredClone(input.params),
                idempotencyKey: evicted.idempotencyKey,
                createdAt: evicted.createdAt,
                expiresAt: evicted.expiresAt,
                status: effectiveStatus,
                ...(evicted.finishedAt !== undefined ? { finishedAt: evicted.finishedAt } : {}),
                ...(evicted.error !== undefined ? { error: evicted.error } : {}),
              };
              return recovered;
            }
          }
          if (!createdEnvelope) {
            if (idempTerminal) {
              const termStatus =
                idempTerminal.status === "pending" && envelope.expiresAt <= now
                  ? "expired"
                  : idempTerminal.status;
              return {
                ...envelope,
                params: structuredClone(input.params),
                status: termStatus,
                ...(termStatus !== "expired" &&
                idempTerminal.finishedAt !== undefined
                  ? { finishedAt: idempTerminal.finishedAt }
                  : {}),
                ...(termStatus !== "expired" &&
                idempTerminal.error !== undefined
                  ? { error: idempTerminal.error }
                  : {}),
              };
            }
            if (envelope.expiresAt <= now) {
              return {
                ...envelope,
                params: structuredClone(input.params),
                status: "expired",
              };
            }
          }
          for (const c of s.commands) if (c.status === "pending" && c.expiresAt <= now) c.status = "expired";
          const pending = s.commands.filter(c => c.status === "pending");
          if (pending.length >= 500) throw new HttpError(429, "Device queue is full");
          const command: CommandRecord = { ...envelope, status: envelope.expiresAt <= now ? "expired" : "pending" };
          const nextPending = command.status === "pending" ? [...pending, command] : pending;
          // Reserve headroom below the 900 KB state cap for a 128 KiB command result and 16 KiB health update.
          if (utf8Bytes(nextPending) > MAX_PENDING_BYTES) throw new HttpError(429, "Device queue is full");
          s.commands = [...s.commands.filter(c => c.status !== "pending"), ...pending];
          if (
            (command.type === "sms.send" || command.type === "mms.send") &&
            typeof command.params?.smsId === "string" &&
            isUuid(command.params.smsId)
          ) {
            (command as StoredCommandRecord).smsDispatchedRecorded = true;
            appendDispatchedSmsIds(rawState, [command.params.smsId]);
          }
          s.commands.push(command);
          return cleanCommandRecord(command);
        }, {
          onAfterTx: raw => {
            shouldSpill =
              Array.isArray(raw.dispatchedSmsIds) &&
              raw.dispatchedSmsIds.length >= DISPATCHED_L1_SPILL_THRESHOLD;
          },
        });
      } catch (err) {
        if (
          err instanceof HttpError &&
          (err.status === 400 || err.status === 403 || err.status === 409 || err.status === 429)
        ) {
          if (createdEnvelope) {
            await this.store
              .transact(idempKey, s => {
                if (s.command?.id === envelope.id) {
                  delete s.command;
                }
              })
              .catch(() => {});
          }
          throw err;
        }

        const checkCommitted = async (): Promise<CommandRecord | null> => {
          let found: CommandRecord | null = null;
          const checkNow = this.now();
          try {
            await this.store.transact(`device:${deviceId}`, raw => {
              shouldSpill =
                Array.isArray(raw?.dispatchedSmsIds) &&
                raw.dispatchedSmsIds.length >= DISPATCHED_L1_SPILL_THRESHOLD;
              if (Array.isArray(raw?.commands)) {
                const inRing = (raw.commands as StoredCommandRecord[]).find(
                  c =>
                    c &&
                    (canonicalId(c.id) === canonicalId(envelope.id) ||
                      c.idempotencyKey === input.idempotencyKey),
                );
                if (inRing) {
                  if (
                    inRing.type !== input.type ||
                    canonical(inRing.params) !== canonicalInputParams
                  ) {
                    throw new HttpError(409, "Idempotency key has different parameters");
                  }
                  const cleaned = cleanCommandRecord(structuredClone(inRing));
                  if (cleaned.status === "pending" && cleaned.expiresAt <= checkNow) {
                    cleaned.status = "expired";
                  }
                  found = cleaned;
                }
              }
              if (!found && Array.isArray(raw?.evictedCommands)) {
                const inEvicted = (raw.evictedCommands as EvictedCommandSummary[]).find(
                  c =>
                    c &&
                    (canonicalId(c.id) === canonicalId(envelope.id) ||
                      c.idempotencyKey === input.idempotencyKey),
                );
                if (inEvicted) {
                  if (
                    inEvicted.type !== input.type ||
                    inEvicted.paramsHash !== inputParamsHash
                  ) {
                    throw new HttpError(409, "Idempotency key has different parameters");
                  }
                  found = {
                    version: 1,
                    id: inEvicted.id,
                    deviceId,
                    type: inEvicted.type,
                    scope: inEvicted.scope,
                    params: structuredClone(input.params),
                    idempotencyKey: inEvicted.idempotencyKey,
                    createdAt: inEvicted.createdAt,
                    expiresAt: inEvicted.expiresAt,
                    status:
                      inEvicted.status === "pending" && inEvicted.expiresAt <= checkNow
                        ? "expired"
                        : inEvicted.status,
                    ...(inEvicted.finishedAt !== undefined
                      ? { finishedAt: inEvicted.finishedAt }
                      : {}),
                    ...(inEvicted.error !== undefined
                      ? { error: inEvicted.error }
                      : {}),
                  };
                }
              }
              throw READ_ONLY_ROLLBACK;
            });
          } catch (rollbackErr) {
            if (
              rollbackErr !== READ_ONLY_ROLLBACK &&
              !(rollbackErr instanceof Error && rollbackErr.cause === READ_ONLY_ROLLBACK)
            ) {
              throw rollbackErr;
            }
          }
          return found;
        };

        let committed: CommandRecord | null = null;
        let checkSucceeded = false;
        try {
          committed = await checkCommitted();
          checkSucceeded = true;
        } catch (firstCheckErr) {
          if (firstCheckErr instanceof HttpError) throw firstCheckErr;
          await new Promise<void>(resolve => setTimeout(resolve, 25));
          try {
            committed = await checkCommitted();
            checkSucceeded = true;
          } catch (secondCheckErr) {
            if (secondCheckErr instanceof HttpError) throw secondCheckErr;
          }
        }

        if (checkSucceeded) {
          if (committed) {
            return committed;
          }
          if (createdEnvelope) {
            await this.store
              .transact(idempKey, s => {
                if (s.command?.id === envelope.id) {
                  delete s.command;
                }
              })
              .catch(() => {});
          }
        }
        throw err;
      }
    });
    if (shouldSpill) {
      await this.spillDispatchedSmsIds(deviceId).catch(() => {});
    }
    if (!options?.skipOnQueued && result.status === "pending") {
      const deliveries = deviceKeyHash
        ? [signCommandRecord(result, deviceKeyHash)]
        : undefined;
      // A failed wake must never roll back the durable queue or cause a duplicate send.
      await this.onQueued(deviceId, deliveries).catch(() => {});
    }
    return result;
  }
  async submitBatch(
    deviceId: string,
    inputs: CommandInput[],
    options?: {
      skipExternalIdempotencyLookup?: boolean;
      beforeTx?: () => Promise<{
        excludedIndices?: Set<number>;
        cleanup?: () => Promise<void>;
      } | void>;
    },
  ): Promise<
    Array<
      | { ok: true; record: CommandRecord }
      | { ok: false; error: string; code?: string }
    >
  > {
    if (!isUuid(deviceId)) throw badRequest("Invalid device id");
    deviceId = canonicalId(deviceId);
    const results = new Array<
      | { ok: true; record: CommandRecord }
      | { ok: false; error: string; code?: string }
    >(inputs.length);
    const validEntries: Array<{
      index: number;
      input: CommandInput;
      scope: Scope;
      canonicalParams: string;
    }> = [];
    for (let i = 0; i < inputs.length; i++) {
      const input = inputs[i]!;
      try {
        const scope = validateCommand(input);
        validEntries.push({
          index: i,
          input,
          scope,
          canonicalParams: canonical(input.params),
        });
      } catch (err) {
        if (err instanceof HttpError) {
          results[i] = { ok: false, error: err.message };
        } else {
          throw err;
        }
      }
    }

    let deviceKeyHash: string | null | undefined;
    let shouldSpill = false;
    await this.withSubmitLock(deviceId, async () => {
      if (validEntries.length === 0) {
        await this.requireEnabled(deviceId);
        return;
      }
      const preTx = options?.beforeTx ? await options.beforeTx() : undefined;
      try {
        let activeEntries = validEntries;
        if (preTx?.excludedIndices && preTx.excludedIndices.size > 0) {
          activeEntries = [];
          for (const entry of validEntries) {
            if (preTx.excludedIndices.has(entry.index)) {
              results[entry.index] = {
                ok: false,
                code: "DISPATCH_INTERRUPTED",
                error: "SMS already marked failed before retry",
              };
            } else {
              activeEntries.push(entry);
            }
          }
          if (activeEntries.length === 0) {
            return;
          }
        }

        const device = await this.requireEnabled(deviceId);
        deviceKeyHash = device.apiKeyHash;

        const externalIdempMap = new Map<
          string,
          { command: Command; terminal?: IdempotencyTerminalSummary }
        >();
        if (!options?.skipExternalIdempotencyLookup) {
          const uniqueKeys = [
            ...new Set(activeEntries.map(e => e.input.idempotencyKey)),
          ];
          const loaded = await Promise.all(
            uniqueKeys.map(async idempotencyKey => {
              const k = `idempotency:${deviceId}:${hashApiKey(idempotencyKey)}`;
              return this.store.read(k, raw => {
                if (
                  raw?.command &&
                  typeof raw.command === "object" &&
                  typeof raw.command.id === "string"
                ) {
                  return {
                    idempotencyKey,
                    command: structuredClone(raw.command as Command),
                    ...(raw.terminal &&
                    typeof raw.terminal === "object" &&
                    typeof (raw.terminal as IdempotencyTerminalSummary)
                      .status === "string"
                      ? {
                          terminal: structuredClone(
                            raw.terminal as IdempotencyTerminalSummary,
                          ),
                        }
                      : {}),
                  };
                }
                return null;
              });
            }),
          );
          for (const item of loaded) {
            if (item) {
              externalIdempMap.set(item.idempotencyKey, {
                command: item.command,
                ...(item.terminal ? { terminal: item.terminal } : {}),
              });
            }
          }
        }

        const now = this.now();
        await this.tx(
          deviceId,
          s => {
            for (const c of s.commands) {
              if (c.status === "pending" && c.expiresAt <= now) {
                c.status = "expired";
              }
            }
            const nonPending = s.commands.filter(c => c.status !== "pending");
            const pending = s.commands.filter(c => c.status === "pending");
            const byIdempotencyKey = new Map<string, CommandRecord>();
            for (const c of s.commands) {
              if (!byIdempotencyKey.has(c.idempotencyKey)) {
                byIdempotencyKey.set(c.idempotencyKey, c);
              }
            }
            const rawState = s as Record<string, any>;
            const evictedByIdempotencyKey = new Map<
              string,
              EvictedCommandSummary
            >();
            if (Array.isArray(rawState.evictedCommands)) {
              for (const ev of rawState.evictedCommands as EvictedCommandSummary[]) {
                if (
                  ev &&
                  typeof ev.idempotencyKey === "string" &&
                  typeof ev.expiresAt === "number" &&
                  ev.expiresAt > now
                ) {
                  evictedByIdempotencyKey.set(ev.idempotencyKey, ev);
                }
              }
            }
            const expiredBacklogBySmsId = new Map<
              string,
              ExpiredSmsCommandRef
            >();
            if (Array.isArray(rawState.expiredSmsBacklog)) {
              for (const item of rawState.expiredSmsBacklog as Partial<ExpiredSmsCommandRef>[]) {
                if (item && typeof item.smsId === "string" && isUuid(item.smsId)) {
                  const cid = canonicalId(item.smsId);
                  if (!expiredBacklogBySmsId.has(cid)) {
                    expiredBacklogBySmsId.set(cid, item as ExpiredSmsCommandRef);
                  }
                }
              }
            }
            const dispatchedSmsSet = new Set<string>();
            if (Array.isArray(rawState.dispatchedSmsIds)) {
              for (const rawSmsId of rawState.dispatchedSmsIds as unknown[]) {
                if (typeof rawSmsId === "string" && isUuid(rawSmsId)) {
                  dispatchedSmsSet.add(canonicalId(rawSmsId));
                }
              }
            }
            const newlyDispatchedSmsIds: string[] = [];
            let pendingBytes = 2;
            for (let i = 0; i < pending.length; i++) {
              pendingBytes += (i === 0 ? 0 : 1) + utf8Bytes(pending[i]);
            }

            for (const entry of activeEntries) {
          const { index, input, scope, canonicalParams } = entry;
          if (!s.grants.includes(scope)) {
            results[index] = { ok: false, error: `Device has no ${scope} grant` };
            continue;
          }
          if (s.capabilities.length && !s.capabilities.includes(scope)) {
            results[index] = { ok: false, error: `Device does not provide ${scope}` };
            continue;
          }
          const prior = byIdempotencyKey.get(input.idempotencyKey);
          if (prior) {
            if (
              prior.type !== input.type ||
              canonical(prior.params) !== canonicalParams
            ) {
              results[index] = {
                ok: false,
                error: "Idempotency key has different parameters",
              };
            } else {
              results[index] = { ok: true, record: cleanCommandRecord(prior) };
            }
            continue;
          }
          const evicted = evictedByIdempotencyKey.get(input.idempotencyKey);
          if (evicted) {
            if (
              evicted.type !== input.type ||
              evicted.paramsHash !== hashApiKey(canonicalParams)
            ) {
              results[index] = {
                ok: false,
                error: "Idempotency key has different parameters",
              };
            } else {
              results[index] = {
                ok: true,
                record: {
                  version: 1,
                  id: evicted.id,
                  deviceId,
                  type: evicted.type,
                  scope: evicted.scope,
                  params: structuredClone(input.params),
                  idempotencyKey: evicted.idempotencyKey,
                  createdAt: evicted.createdAt,
                  expiresAt: evicted.expiresAt,
                  status:
                    evicted.status === "pending" && evicted.expiresAt <= now
                      ? "expired"
                      : evicted.status,
                  ...(evicted.finishedAt !== undefined
                    ? { finishedAt: evicted.finishedAt }
                    : {}),
                  ...(evicted.error !== undefined
                    ? { error: evicted.error }
                    : {}),
                },
              };
            }
            continue;
          }
          const extIdemp = externalIdempMap.get(input.idempotencyKey);
          if (extIdemp) {
            if (
              extIdemp.command.type !== input.type ||
              canonical(extIdemp.command.params) !== canonicalParams
            ) {
              results[index] = {
                ok: false,
                error: "Idempotency key has different parameters",
              };
              continue;
            }
            if (extIdemp.terminal) {
              const termStatus =
                extIdemp.terminal.status === "pending" &&
                extIdemp.command.expiresAt <= now
                  ? "expired"
                  : extIdemp.terminal.status;
              results[index] = {
                ok: true,
                record: {
                  ...extIdemp.command,
                  params: structuredClone(input.params),
                  status: termStatus,
                  ...(termStatus !== "expired" &&
                  extIdemp.terminal.finishedAt !== undefined
                    ? { finishedAt: extIdemp.terminal.finishedAt }
                    : {}),
                  ...(termStatus !== "expired" &&
                  extIdemp.terminal.error !== undefined
                    ? { error: extIdemp.terminal.error }
                    : {}),
                },
              };
              continue;
            }
            if (extIdemp.command.expiresAt <= now) {
              results[index] = {
                ok: true,
                record: {
                  ...extIdemp.command,
                  params: structuredClone(input.params),
                  status: "expired",
                },
              };
              continue;
            }
          }
          if (
            (input.type === "sms.send" || input.type === "mms.send") &&
            typeof input.params?.smsId === "string" &&
            isUuid(input.params.smsId)
          ) {
            const smsCid = canonicalId(input.params.smsId);
            const backlogRef = expiredBacklogBySmsId.get(smsCid);
            if (backlogRef) {
              const syntheticStatus =
                backlogRef.reason === "COMMAND_FAILED"
                  ? "failed"
                  : backlogRef.reason === "COMMAND_INDETERMINATE"
                    ? "indeterminate"
                    : "expired";
              results[index] = {
                ok: true,
                record: {
                  version: 1,
                  id:
                    typeof backlogRef.commandId === "string" &&
                    isUuid(backlogRef.commandId)
                      ? canonicalId(backlogRef.commandId)
                      : syntheticEvictedCommandId(smsCid),
                  deviceId,
                  type: input.type,
                  scope,
                  params: structuredClone(input.params),
                  idempotencyKey: input.idempotencyKey,
                  createdAt: now,
                  expiresAt:
                    typeof backlogRef.expiresAt === "number"
                      ? backlogRef.expiresAt
                      : now,
                  status: syntheticStatus,
                  ...(backlogRef.errorMessage
                    ? { error: backlogRef.errorMessage }
                    : {}),
                },
              };
              continue;
            }
            if (dispatchedSmsSet.has(smsCid)) {
              results[index] = {
                ok: true,
                record: {
                  version: 1,
                  id: syntheticEvictedCommandId(smsCid),
                  deviceId,
                  type: input.type,
                  scope,
                  params: structuredClone(input.params),
                  idempotencyKey: input.idempotencyKey,
                  createdAt: now,
                  expiresAt: now + (input.ttlMs ?? 120000),
                  status: "succeeded",
                  finishedAt: now,
                },
              };
              continue;
            }
          }
          if (pending.length >= 500) {
            results[index] = { ok: false, error: "Device queue is full" };
            continue;
          }
          const expiresAt = now + (input.ttlMs ?? 120000);
          const command: CommandRecord = {
            version: 1,
            id: crypto.randomUUID(),
            deviceId,
            type: input.type,
            scope,
            params: structuredClone(input.params),
            idempotencyKey: input.idempotencyKey,
            createdAt: now,
            expiresAt,
            status: expiresAt <= now ? "expired" : "pending",
          };
          if (command.status === "pending") {
            const cmdBytes = utf8Bytes(command);
            const nextPendingBytes =
              pendingBytes + (pending.length === 0 ? cmdBytes : 1 + cmdBytes);
            if (nextPendingBytes > MAX_PENDING_BYTES) {
              results[index] = { ok: false, error: "Device queue is full" };
              continue;
            }
            pendingBytes = nextPendingBytes;
            pending.push(command);
          } else {
            nonPending.push(command);
          }
          if (
            (command.type === "sms.send" || command.type === "mms.send") &&
            typeof command.params?.smsId === "string" &&
            isUuid(command.params.smsId)
          ) {
            const smsCid = canonicalId(command.params.smsId);
            (command as StoredCommandRecord).smsDispatchedRecorded = true;
            newlyDispatchedSmsIds.push(smsCid);
            dispatchedSmsSet.add(smsCid);
          }
          byIdempotencyKey.set(command.idempotencyKey, command);
          results[index] = { ok: true, record: cleanCommandRecord(command) };
        }

        s.commands = [...nonPending, ...pending];
        if (newlyDispatchedSmsIds.length > 0) {
          appendDispatchedSmsIds(rawState, newlyDispatchedSmsIds);
        }
      }, {
        onAfterTx: raw => {
          shouldSpill =
            Array.isArray(raw.dispatchedSmsIds) &&
            raw.dispatchedSmsIds.length >= DISPATCHED_L1_SPILL_THRESHOLD;
        },
      });
      } finally {
        await preTx?.cleanup?.().catch(() => {});
      }
    });

    if (shouldSpill) {
      await this.spillDispatchedSmsIds(deviceId).catch(() => {});
    }

    const pendingRecords = new Map<string, CommandRecord>();
    for (const r of results) {
      if (r && r.ok && r.record.status === "pending" && !pendingRecords.has(r.record.id)) {
        pendingRecords.set(r.record.id, r.record);
      }
    }
    if (pendingRecords.size > 0) {
      const deliveries = deviceKeyHash
        ? [...pendingRecords.values()].map(r => signCommandRecord(r, deviceKeyHash!))
        : undefined;
      await this.onQueued(deviceId, deliveries).catch(() => {});
    }
    return results;
  }
  async recoverCommittedSmsCommands(
    deviceId: string,
    smsIds: string[],
  ): Promise<Map<string, string>> {
    if (!isUuid(deviceId) || smsIds.length === 0) return new Map();
    const devId = canonicalId(deviceId);
    const targetIds = new Set<string>();
    for (const rawId of smsIds) {
      if (typeof rawId === "string" && isUuid(rawId)) {
        targetIds.add(canonicalId(rawId));
      }
    }
    if (targetIds.size === 0) return new Map();

    const runLockedReadBack = async (): Promise<{
      committed: Map<string, string>;
      hasPending: boolean;
    }> => {
      const committed = new Map<string, string>();
      let hasPending = false;
      let pages: DispatchedSmsPageRef[] = [];
      const now = this.now();
      try {
        await this.store.transact(`device:${devId}`, raw => {
          if (Array.isArray(raw?.commands)) {
            for (const c of raw.commands as StoredCommandRecord[]) {
              if (
                c &&
                (c.type === "sms.send" || c.type === "mms.send") &&
                typeof c.params?.smsId === "string" &&
                isUuid(c.params.smsId)
              ) {
                const cid = canonicalId(c.params.smsId);
                if (targetIds.has(cid)) {
                  committed.set(cid, canonicalId(c.id));
                  if (
                    c.status === "pending" &&
                    typeof c.expiresAt === "number" &&
                    c.expiresAt > now
                  ) {
                    hasPending = true;
                  }
                }
              }
            }
          }
          if (Array.isArray(raw?.expiredSmsBacklog)) {
            for (const item of raw.expiredSmsBacklog as Partial<ExpiredSmsCommandRef>[]) {
              if (item && typeof item.smsId === "string" && isUuid(item.smsId)) {
                const cid = canonicalId(item.smsId);
                if (targetIds.has(cid) && !committed.has(cid)) {
                  committed.set(
                    cid,
                    typeof item.commandId === "string" && isUuid(item.commandId)
                      ? canonicalId(item.commandId)
                      : syntheticEvictedCommandId(cid),
                  );
                }
              }
            }
          }
          if (Array.isArray(raw?.dispatchedSmsIds)) {
            for (const rawSmsId of raw.dispatchedSmsIds as unknown[]) {
              if (typeof rawSmsId === "string" && isUuid(rawSmsId)) {
                const cid = canonicalId(rawSmsId);
                if (targetIds.has(cid) && !committed.has(cid)) {
                  committed.set(cid, syntheticEvictedCommandId(cid));
                }
              }
            }
          }
          pages = extractValidDispatchedPages(raw, now).sort(
            (a, b) => b.page - a.page,
          );
          throw READ_ONLY_ROLLBACK;
        });
      } catch (err) {
        if (
          err !== READ_ONLY_ROLLBACK &&
          !(err instanceof Error && err.cause === READ_ONLY_ROLLBACK)
        ) {
          throw err;
        }
      }
      if (committed.size < targetIds.size && pages.length > 0) {
        for (const p of pages) {
          if (committed.size >= targetIds.size) break;
          await this.store.read(`sms_dispatched:${devId}:${p.page}`, pageRaw => {
            if (Array.isArray(pageRaw?.ids)) {
              for (const rawSmsId of pageRaw.ids as unknown[]) {
                if (typeof rawSmsId === "string" && isUuid(rawSmsId)) {
                  const cid = canonicalId(rawSmsId);
                  if (targetIds.has(cid) && !committed.has(cid)) {
                    committed.set(cid, syntheticEvictedCommandId(cid));
                    if (committed.size >= targetIds.size) break;
                  }
                }
              }
            }
          });
        }
      }
      return { committed, hasPending };
    };

    let outcome: { committed: Map<string, string>; hasPending: boolean };
    try {
      outcome = await runLockedReadBack();
    } catch {
      await new Promise<void>(resolve => setTimeout(resolve, 25));
      outcome = await runLockedReadBack();
    }

    if (outcome.committed.size > 0 && outcome.hasPending) {
      await this.onQueued(devId).catch(() => {});
    }
    return outcome.committed;
  }
  async filterOrphanSmsIds(
    deviceId: string,
    candidateSmsIds: string[],
  ): Promise<string[]> {
    if (!isUuid(deviceId) || candidateSmsIds.length === 0) return [];
    const normalizedCandidates: string[] = [];
    const seenCandidates = new Set<string>();
    for (const rawId of candidateSmsIds) {
      if (typeof rawId === "string" && isUuid(rawId)) {
        const cid = canonicalId(rawId);
        if (!seenCandidates.has(cid)) {
          seenCandidates.add(cid);
          normalizedCandidates.push(cid);
        }
      }
    }
    if (normalizedCandidates.length === 0) return [];
    const extractOrphans = (
      raw: Record<string, any> | undefined,
      candidates: string[],
    ): string[] => {
      const knownSmsIds = new Set<string>();
      if (Array.isArray(raw?.commands)) {
        for (const c of raw.commands as StoredCommandRecord[]) {
          if (
            c &&
            (c.type === "sms.send" || c.type === "mms.send") &&
            typeof c.params?.smsId === "string" &&
            isUuid(c.params.smsId)
          ) {
            knownSmsIds.add(canonicalId(c.params.smsId));
          }
        }
      }
      if (Array.isArray(raw?.expiredSmsBacklog)) {
        for (const item of raw.expiredSmsBacklog as Partial<ExpiredSmsCommandRef>[]) {
          if (item && typeof item.smsId === "string" && isUuid(item.smsId)) {
            knownSmsIds.add(canonicalId(item.smsId));
          }
        }
      }
      if (Array.isArray(raw?.dispatchedSmsIds)) {
        for (const id of raw.dispatchedSmsIds as unknown[]) {
          if (typeof id === "string" && isUuid(id)) {
            knownSmsIds.add(canonicalId(id));
          }
        }
      }
      return candidates.filter(id => !knownSmsIds.has(id));
    };

    const devId = canonicalId(deviceId);
    const stateKey = `device:${devId}`;
    const prelimOrphans = await this.store.read(stateKey, raw =>
      extractOrphans(raw, normalizedCandidates),
    );
    if (prelimOrphans.length === 0) return [];

    let verifiedOrphans: string[] = [];
    let pages: DispatchedSmsPageRef[] = [];
    const now = this.now();
    try {
      await this.store.transact(stateKey, raw => {
        verifiedOrphans = extractOrphans(raw, prelimOrphans);
        pages = extractValidDispatchedPages(raw, now).sort(
          (a, b) => b.page - a.page,
        );
        throw READ_ONLY_ROLLBACK;
      });
    } catch (err) {
      if (
        err !== READ_ONLY_ROLLBACK &&
        !(err instanceof Error && err.cause === READ_ONLY_ROLLBACK)
      ) {
        throw err;
      }
    }
    if (verifiedOrphans.length === 0 || pages.length === 0) {
      return verifiedOrphans;
    }

    const unknownSet = new Set<string>(verifiedOrphans);
    for (const p of pages) {
      if (unknownSet.size === 0) break;
      await this.store.read(`sms_dispatched:${devId}:${p.page}`, pageRaw => {
        if (Array.isArray(pageRaw?.ids)) {
          for (const rawId of pageRaw.ids as unknown[]) {
            if (typeof rawId === "string" && isUuid(rawId)) {
              unknownSet.delete(canonicalId(rawId));
              if (unknownSet.size === 0) break;
            }
          }
        }
      });
    }
    return verifiedOrphans.filter(id => unknownSet.has(id));
  }
  async pending(deviceId: string): Promise<SignedCommandDelivery[]> {
    deviceId = canonicalId(deviceId);
    const device = await this.requireEnabled(deviceId);
    const commands = await this.view(deviceId, s => s.commands.filter(c => c.status === "pending"));
    if (!device.apiKeyHash) throw forbidden("Device has no key");
    return commands.map(command => signCommandRecord(command, device.apiKeyHash!));
  }
  async command(deviceId: string, id: string) {
    deviceId = canonicalId(deviceId);
    id = canonicalId(id);
    return this.view(deviceId, s => { const c = s.commands.find(c => c.id === id); if (!c) throw notFound("Command not found"); return cleanCommandRecord(c); });
  }
  async findUnreconciledExpiredSms(deviceId: string): Promise<ExpiredSmsCommandRef[]> {
    if (!isUuid(deviceId)) return [];
    const now = this.now();
    return this.store.read(`device:${canonicalId(deviceId)}`, raw => {
      const out: ExpiredSmsCommandRef[] = [];
      const seen = new Set<string>();
      if (Array.isArray(raw?.expiredSmsBacklog)) {
        for (const item of raw.expiredSmsBacklog as Partial<ExpiredSmsCommandRef>[]) {
          if (
            item &&
            typeof item.commandId === "string" &&
            typeof item.smsId === "string" &&
            isUuid(item.smsId) &&
            typeof item.expiresAt === "number" &&
            item.expiresAt <= now
          ) {
            const cmdId = canonicalId(item.commandId);
            if (!seen.has(cmdId)) {
              seen.add(cmdId);
              const reason =
                item.reason === "COMMAND_FAILED"
                  ? "COMMAND_FAILED"
                  : item.reason === "COMMAND_INDETERMINATE"
                    ? "COMMAND_INDETERMINATE"
                    : "COMMAND_EXPIRED";
              const errorMessage =
                typeof item.errorMessage === "string" &&
                item.errorMessage.trim().length > 0
                  ? item.errorMessage
                  : reason === "COMMAND_FAILED"
                    ? "Device failed to execute SMS command"
                    : reason === "COMMAND_INDETERMINATE"
                      ? "SMS command outcome was indeterminate and no status was reported before expiry"
                      : "SMS command expired before device dispatch";
              out.push({
                commandId: cmdId,
                smsId: canonicalId(item.smsId),
                ...(typeof item.smsBatchId === "string" && isUuid(item.smsBatchId)
                  ? { smsBatchId: canonicalId(item.smsBatchId) }
                  : {}),
                expiresAt: item.expiresAt,
                reason,
                errorMessage,
              });
            }
          }
        }
      }
      if (Array.isArray(raw?.commands)) {
        for (const c of raw.commands as StoredCommandRecord[]) {
          const ref = extractExpiredSmsRef(c, now);
          if (ref && !seen.has(ref.commandId)) {
            seen.add(ref.commandId);
            out.push(ref);
          }
        }
      }
      return out;
    });
  }
  async markExpiredSmsReconciled(deviceId: string, commandIds: string[]): Promise<void> {
    if (commandIds.length === 0 || !isUuid(deviceId)) return;
    const devId = canonicalId(deviceId);
    const targetIds = new Set(commandIds.map(id => canonicalId(id)));
    const now = this.now();
    let needsDispatchedSpill = false;
    await this.tx(devId, s => {
      for (const c of s.commands) {
        if (!targetIds.has(canonicalId(c.id))) continue;
        if (c.status === "pending" && c.expiresAt <= now) {
          c.status = "expired";
        }
        (c as StoredCommandRecord).smsExpiredReconciled = true;
      }
      const rawState = s as Record<string, any>;
      if (Array.isArray(rawState.expiredSmsBacklog)) {
        rawState.expiredSmsBacklog = (
          rawState.expiredSmsBacklog as ExpiredSmsCommandRef[]
        ).filter(item => !targetIds.has(canonicalId(item.commandId)));
        if (rawState.expiredSmsBacklog.length === 0) {
          delete rawState.expiredSmsBacklog;
        }
      }
    }, {
      onAfterTx: raw => {
        needsDispatchedSpill =
          Array.isArray(raw.dispatchedSmsIds) &&
          raw.dispatchedSmsIds.length >= DISPATCHED_L1_SPILL_THRESHOLD;
      },
    });
    if (needsDispatchedSpill) {
      await this.spillDispatchedSmsIds(devId).catch(() => {});
    }
  }
  async complete(deviceId: string, input: ResultInput) {
    if (!isUuid(deviceId)) throw badRequest("Invalid device id");
    deviceId = canonicalId(deviceId);
    object(input);
    allowedKeys(input as Record<string, any>, ["commandId", "status", "result", "error"], "result");
    if (!["succeeded", "failed", "indeterminate"].includes(input.status) || !isUuid(input.commandId)) throw badRequest("Invalid command result");
    if (input.error !== undefined && input.error !== null) {
      if (typeof input.error !== "string" || hasInvalidText(input.error)) {
        throw badRequest("Invalid command result error");
      }
    }
    if (input.result !== undefined) {
      validateJsonValue(input.result, "result");
    }
    if (utf8Bytes(input) > MAX_RESULT_BYTES) throw badRequest("Result too large");
    await this.requireEnabled(deviceId);
    const now = this.now();
    const commandId = canonicalId(input.commandId);
    let shouldSpill = false;
    let didComplete = false;
    const preserve: {
      commandId?: string;
      onAfterTx?: (raw: Record<string, any>) => void;
    } = {
      onAfterTx: raw => {
        shouldSpill =
          Array.isArray(raw.dispatchedSmsIds) &&
          raw.dispatchedSmsIds.length >= DISPATCHED_L1_SPILL_THRESHOLD;
      },
    };
    const completed = await this.tx(deviceId, s => {
      expireStale(s, now);
      const c = s.commands.find(c => c.id === commandId);
      if (!c) throw notFound("Command not found");
      if (c.status !== "pending") return cleanCommandRecord(c);
      c.status = input.status; c.finishedAt = now;
      if (input.result !== undefined) c.result = input.result;
      if (typeof input.error === "string") c.error = [...input.error].slice(0, 1000).join("");
      didComplete = true;
      preserve.commandId = commandId;
      return cleanCommandRecord(c);
    }, preserve);
    if (completed.status !== "pending") {
      const idempKey = `idempotency:${deviceId}:${hashApiKey(completed.idempotencyKey)}`;
      const shortErr =
        (completed.status === "failed" ||
          completed.status === "indeterminate") &&
        typeof completed.error === "string" &&
        completed.error.length > 0
          ? [...completed.error].slice(0, 256).join("")
          : undefined;
      let alreadyStamped = false;
      if (!didComplete) {
        await this.store.read(idempKey, s => {
          const term = s?.terminal as IdempotencyTerminalSummary | undefined;
          alreadyStamped =
            Boolean(s?.command) &&
            s.command.id === completed.id &&
            Boolean(term) &&
            term?.status === completed.status &&
            term?.finishedAt === completed.finishedAt &&
            term?.error === shortErr;
        });
      }
      if (!alreadyStamped) {
        await this.store.transact(idempKey, s => {
          if (!s.command || typeof s.command !== "object") {
            s.command = {
              version: 1,
              id: completed.id,
              deviceId: completed.deviceId,
              type: completed.type,
              scope: completed.scope,
              params: structuredClone(completed.params),
              idempotencyKey: completed.idempotencyKey,
              createdAt: completed.createdAt,
              expiresAt: completed.expiresAt,
            } satisfies Command;
          }
          if (s.command.id === completed.id) {
            s.terminal = {
              status: completed.status,
              ...(completed.finishedAt !== undefined
                ? { finishedAt: completed.finishedAt }
                : {}),
              ...(shortErr !== undefined ? { error: shortErr } : {}),
            } satisfies IdempotencyTerminalSummary;
          }
        });
      }
    }
    if (shouldSpill) {
      await this.spillDispatchedSmsIds(deviceId).catch(() => {});
    }
    return completed;
  }
  async presence(deviceId: string, capabilities: unknown, health: unknown) {
    if (!isUuid(deviceId)) throw badRequest("Invalid device id");
    deviceId = canonicalId(deviceId);
    const caps = capabilities === undefined ? undefined : scopes(capabilities);
    object(health);
    validateJsonValue(health, "health");
    if (utf8Bytes(health) > MAX_HEALTH_BYTES) throw badRequest("Health too large");
    await this.requireEnabled(deviceId);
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
  async markEventWebhooksEnqueued(deviceId: string, eventId: string): Promise<void> {
    if (!isUuid(deviceId) || !isUuid(eventId)) return;
    const targetId = canonicalId(eventId);
    await this.tx(deviceId, s => {
      const found = (s.events as StoredDeviceEvent[]).find(
        e => canonicalId(e.id) === targetId,
      );
      if (found) {
        found.webhooksEnqueued = true;
      }
    });
  }
  async event(deviceId: string, event: { id: string; type: string; data: Record<string, any> }) {
    if (!isUuid(deviceId)) throw badRequest("Invalid device id");
    deviceId = canonicalId(deviceId);
    object(event);
    allowedKeys(event as Record<string, any>, ["id", "type", "data"], "event");
    object(event.data);
    validateJsonValue(event.data, "event data");
    if (!isUuid(event.id) || typeof event.type !== "string" || !eventTypes.has(event.type)) throw badRequest("Invalid event");
    const id = canonicalId(event.id);
    if (utf8Bytes({ id, type: event.type, data: event.data }) > MAX_EVENT_BYTES) throw badRequest("Event too large");
    const d = event.data;
    if (event.type === "voice.call" && (!isCleanString(d.callId, 1, 128) ||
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
    if (event.type === "screen.session") {
      allowedKeys(d, ["sessionId", "state", "codec", "width", "height", "control", "reason"], event.type);
      if (
        typeof d.sessionId !== "string" ||
        !SCREEN_SESSION_ID_RE.test(d.sessionId) ||
        typeof d.state !== "string" ||
        !SCREEN_SESSION_STATES.has(d.state) ||
        (d.codec !== undefined && (typeof d.codec !== "string" || !SCREEN_CODECS.has(d.codec))) ||
        (d.width !== undefined && !isIntInRange(d.width, 1, 8192)) ||
        (d.height !== undefined && !isIntInRange(d.height, 1, 8192)) ||
        (d.control !== undefined && typeof d.control !== "boolean") ||
        (d.reason !== undefined && !isCleanString(d.reason, 1, 512))
      )
        throw badRequest("Invalid screen session event");
    }
    const scope = scopeOf(event.type)!;
    await this.requireEnabled(deviceId);
    const now = this.now();
    const obsKey = `${deviceId}:${id}`;
    let mutatedCreated = false;
    let recoveredFromLostCommit = false;
    let needsDispatchedSpill = false;

    const mutateState = (raw: Record<string, any>) => {
      mutatedCreated = false;
      needsDispatchedSpill = false;
      let target!: StoredDeviceEvent;
      let cleanTarget!: DeviceEvent;
      const outcome = this.applyDeviceTx(
        raw,
        s => {
          if (!s.grants.includes(scope)) throw forbidden(`Device has no ${scope} grant`);
          const prior = (s.events as StoredDeviceEvent[]).find(
            e => canonicalId(e.id) === id,
          );
          if (prior) {
            target = prior;
            cleanTarget = cleanDeviceEvent(prior);
            return {
              item: cleanTarget,
              created: false,
              webhooksEnqueued: this.webhooks ? Boolean(prior.webhooksEnqueued) : true,
            };
          }
          mutatedCreated = true;
          const next: StoredDeviceEvent = {
            id,
            type: event.type,
            data: structuredClone(event.data),
            sequence: ++s.sequence,
            createdAt: now,
            ...(this.webhooks ? { webhooksEnqueued: false } : {}),
          };
          s.events.push(next);
          s.events = s.events.slice(-500);
          target = next;
          cleanTarget = cleanDeviceEvent(next);
          return {
            item: cleanTarget,
            created: true,
            webhooksEnqueued: !this.webhooks,
          };
        },
        {
          eventId: id,
          onAfterTx: rawAfter => {
            needsDispatchedSpill =
              Array.isArray(rawAfter.dispatchedSmsIds) &&
              rawAfter.dispatchedSmsIds.length >= DISPATCHED_L1_SPILL_THRESHOLD;
          },
        },
      );
      return {
        result: outcome,
        ...(this.webhooks && !outcome.webhooksEnqueued
          ? {
              webhookEvent: {
                deviceId,
                event: cleanTarget,
                markEnqueued: () => {
                  target.webhooksEnqueued = true;
                  outcome.webhooksEnqueued = true;
                },
              },
            }
          : {}),
      };
    };

    let txRes: { item: DeviceEvent; created: boolean; webhooksEnqueued: boolean };
    try {
      if (this.store.transactWithDeviceEventWebhook && this.webhooks) {
        txRes = await this.store.transactWithDeviceEventWebhook(
          `device:${deviceId}`,
          this.webhooks,
          mutateState,
        );
      } else {
        txRes = await this.store.transact(
          `device:${deviceId}`,
          raw => mutateState(raw).result,
        );
      }
    } catch (err) {
      if (err instanceof HttpError) throw err;
      const checkEventCommitted = async (): Promise<StoredDeviceEvent | null> => {
        let found: StoredDeviceEvent | null = null;
        try {
          await this.store.transact(`device:${deviceId}`, raw => {
            needsDispatchedSpill =
              Array.isArray(raw?.dispatchedSmsIds) &&
              raw.dispatchedSmsIds.length >= DISPATCHED_L1_SPILL_THRESHOLD;
            if (Array.isArray(raw?.events)) {
              const match = (raw.events as StoredDeviceEvent[]).find(
                e => e && typeof e.id === "string" && canonicalId(e.id) === id,
              );
              if (match) {
                found = structuredClone(match);
              }
            }
            throw READ_ONLY_ROLLBACK;
          });
        } catch (rollbackErr) {
          if (
            rollbackErr !== READ_ONLY_ROLLBACK &&
            !(
              rollbackErr instanceof Error &&
              rollbackErr.cause === READ_ONLY_ROLLBACK
            )
          ) {
            throw rollbackErr;
          }
        }
        return found;
      };

      let committedEvent: StoredDeviceEvent | null = null;
      let checkOk = false;
      try {
        committedEvent = await checkEventCommitted();
        checkOk = true;
      } catch {
        await new Promise<void>(resolve => setTimeout(resolve, 25));
        try {
          committedEvent = await checkEventCommitted();
          checkOk = true;
        } catch {
          // DB still unreachable during read-back
        }
      }
      if (!checkOk || !committedEvent) {
        if (!checkOk && mutatedCreated) {
          this.rememberInDoubtEvent(obsKey);
        }
        throw err;
      }
      recoveredFromLostCommit = true;
      txRes = {
        item: cleanDeviceEvent(committedEvent),
        created: mutatedCreated && !this.observedEvents.has(obsKey),
        webhooksEnqueued: this.webhooks
          ? Boolean(committedEvent.webhooksEnqueued)
          : true,
      };
    }

    const shouldFireObserver =
      txRes.created ||
      (this.unobservedInDoubtEvents.delete(obsKey) &&
        !this.observedEvents.has(obsKey));

    if (this.webhooks && !txRes.webhooksEnqueued) {
      try {
        await enqueueDeviceEventWebhook(this.webhooks, deviceId, txRes.item, {
          deduplicate: !txRes.created || recoveredFromLostCommit,
        });
        await this.markEventWebhooksEnqueued(deviceId, txRes.item.id).catch(
          () => {},
        );
      } catch (error) {
        console.error(
          "SIMP webhook fan-out failed:",
          error instanceof Error ? error.name : "unknown",
        );
      }
    }

    if (shouldFireObserver) {
      this.rememberObservedEvent(obsKey);
      this.unobservedInDoubtEvents.delete(obsKey);
      try {
        await this.onEvent(deviceId, txRes.item);
      } catch (error) {
        console.error(
          "SIMP event observer failed:",
          error instanceof Error ? error.name : "unknown",
        );
      }
    }
    if (needsDispatchedSpill) {
      await this.spillDispatchedSmsIds(deviceId).catch(() => {});
    }
    return txRes.item;
  }
  async events(deviceId: string, after = 0, type?: string) {
    deviceId = canonicalId(deviceId);
    if (!Number.isSafeInteger(after) || after < 0) throw badRequest("Invalid event cursor");
    if (type !== undefined && (typeof type !== "string" || !eventTypes.has(type))) throw badRequest("Invalid event type");
    return this.view(deviceId, s =>
      s.events
        .filter(e => e.sequence > after && (type === undefined || e.type === type))
        .map(cleanDeviceEvent),
    );
  }
  /**
   * `metadata` is host data handed back when the phone registers with this token, such as who it belongs to.
   * `token` is optional host-supplied token material (spec/core/transport.md, Enrollment).
   */
  async enrollment(value: unknown, metadata: Record<string, unknown> | null = null, token = randomBytes(32).toString("base64url")) {
    if (typeof token !== "string" || !ENROLLMENT_TOKEN_RE.test(token)) throw new Error("An enrollment token is at least 32 bytes in base64url");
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
    const cleanupId = canonicalId(registered.device.id);
    try {
      await this.store.transact(`device:${cleanupId}`, s => { s.grants = granted; });
    } catch (err) {
      const maybeDelete = (this.devices as DeviceStore & { delete?: (id: string) => Promise<void> }).delete;
      if (typeof maybeDelete === "function") {
        await maybeDelete.call(this.devices, cleanupId).catch(() => {});
      } else {
        await this.devices.update(cleanupId, { enabled: false, apiKeyHash: null }).catch(() => {});
      }
      throw err;
    }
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
export function createCommandTransport(
  control: ControlPlane,
  smsStore?: SmsStore,
): SmsTransport {
  return {
    supportsMms: true,
    async sendEach(
      messages: FcmMessage[],
      deviceId?: string,
      options?: SmsTransportSendOptions,
    ): Promise<FcmSendResponse> {
      if (!deviceId) throw new Error("SMS delivery requires a target device");
      const activeSmsStore = options?.smsStore ?? smsStore;
      const responses = new Array<FcmSendResponse["responses"][number]>(messages.length);
      const batchInputs: CommandInput[] = [];
      const batchIndices: number[] = [];
      let storageFault: unknown;

      for (let i = 0; i < messages.length; i++) {
        const message = messages[i]!;
        try {
          const raw = JSON.parse(message.data!.smsData!);
          // Attachments make it an MMS (spec/modules/sms/README.md); params carry metadata, never bytes.
          const type = raw.attachments?.length ? "mms.send" : "sms.send";
          const params: Record<string, unknown> = {
            smsId: raw.smsId,
            smsBatchId: raw.smsBatchId,
            message: raw.message,
            recipients: raw.recipients,
            ...(raw.simNumber !== undefined ? { simNumber: raw.simNumber } : {}),
            ...(type === "mms.send"
              ? {
                  ...(raw.subject !== undefined ? { subject: raw.subject } : {}),
                  attachments: raw.attachments,
                }
              : {}),
          };
          batchInputs.push({
            type,
            params,
            idempotencyKey: `sms:${params.smsId}`,
            ttlMs: 86400000,
          });
          batchIndices.push(i);
        } catch (error) {
          responses[i] = {
            success: false,
            error: { message: error instanceof Error ? error.message : "Queue failed" },
          };
        }
      }

      if (batchInputs.length > 0) {
        const applySubmitResults = (
          results: Awaited<ReturnType<ControlPlane["submitBatch"]>>,
          targetIndices: ReadonlyArray<number> = batchIndices,
        ) => {
          for (let j = 0; j < targetIndices.length; j++) {
            const origIdx = targetIndices[j]!;
            const res = results[j];
            if (res?.ok) {
              responses[origIdx] = { success: true, messageId: res.record.id };
            } else {
              responses[origIdx] = {
                success: false,
                error: {
                  ...(res?.code ? { code: res.code } : {}),
                  message: res ? res.error : "Queue failed",
                },
              };
            }
          }
        };
        const applyRecoveredCommit = (
          committed: Map<string, string>,
          targetInputs: ReadonlyArray<CommandInput> = batchInputs,
          targetIndices: ReadonlyArray<number> = batchIndices,
        ) => {
          for (let j = 0; j < targetIndices.length; j++) {
            const origIdx = targetIndices[j]!;
            const rawSmsId = targetInputs[j]?.params?.smsId;
            const cid =
              typeof rawSmsId === "string" && isUuid(rawSmsId)
                ? canonicalId(rawSmsId)
                : undefined;
            const cmdId = cid ? committed.get(cid) : undefined;
            if (cmdId !== undefined) {
              responses[origIdx] = { success: true, messageId: cmdId };
            } else {
              responses[origIdx] = {
                success: false,
                error: { message: "Command rejected during batch commit" },
              };
            }
          }
        };

        const verifyGuardAndPendingSms = async (
          targetInputs: ReadonlyArray<CommandInput>,
          forceVerify: boolean,
          causeErr?: unknown,
        ): Promise<{
          excludedIndices?: Set<number>;
          cleanup?: () => Promise<void>;
        } | void> => {
          if (!activeSmsStore) return;
          const stalledBeforeLock =
            options?.persistedAtMs !== undefined &&
            Date.now() - options.persistedAtMs >= 500;
          if (!forceVerify && !stalledBeforeLock) return;

          const targetDevId = canonicalId(deviceId);
          let releaseExtraGuard: (() => Promise<void>) | undefined;
          try {
            if (typeof activeSmsStore.acquireDispatchGuard === "function") {
              try {
                releaseExtraGuard =
                  await activeSmsStore.acquireDispatchGuard(targetDevId);
              } catch (guardErr) {
                throw new IndeterminateDispatchError(
                  guardErr instanceof Error
                    ? guardErr.message
                    : "Failed to re-acquire dispatch guard before command commit",
                  { cause: guardErr },
                );
              }
            }
            if (typeof activeSmsStore.hasActiveDispatch === "function") {
              let guardActive = false;
              try {
                guardActive =
                  await activeSmsStore.hasActiveDispatch(targetDevId);
              } catch (checkErr) {
                throw new IndeterminateDispatchError(
                  checkErr instanceof Error
                    ? checkErr.message
                    : "Failed to verify dispatch guard before command commit",
                  { cause: checkErr },
                );
              }
              if (!guardActive) {
                throw new IndeterminateDispatchError(
                  "Dispatch guard is not active on storage connection before command commit",
                  { cause: causeErr },
                );
              }
            }

            const excludedIndices = new Set<number>();
            if (typeof activeSmsStore.getById === "function") {
              for (let j = 0; j < targetInputs.length; j++) {
                const rawSmsId = targetInputs[j]?.params?.smsId;
                if (typeof rawSmsId === "string" && isUuid(rawSmsId)) {
                  let smsRow: Sms | null;
                  try {
                    smsRow = await activeSmsStore.getById(
                      canonicalId(rawSmsId),
                    );
                  } catch (readErr) {
                    throw new IndeterminateDispatchError(
                      readErr instanceof Error
                        ? readErr.message
                        : "Failed to verify SMS status before command commit",
                      { cause: readErr },
                    );
                  }
                  if (
                    !smsRow ||
                    (smsRow.status ?? "").toLowerCase() !== "pending"
                  ) {
                    excludedIndices.add(j);
                  }
                }
              }
            }

            if (excludedIndices.size > 0) {
              storageFault ??=
                causeErr ??
                new Error(
                  "SMS dispatch interrupted during storage stall before command commit",
                );
            }

            return {
              excludedIndices,
              cleanup: async () => {
                await releaseExtraGuard?.();
              },
            };
          } catch (verifyErr) {
            await releaseExtraGuard?.().catch(() => {});
            throw verifyErr;
          }
        };

        try {
          const results = await control.submitBatch(deviceId, batchInputs, {
            skipExternalIdempotencyLookup: Boolean(options?.brandNewSmsIds),
            beforeTx: () =>
              verifyGuardAndPendingSms(batchInputs, false, undefined),
          });
          applySubmitResults(results);
        } catch (error) {
          if (error instanceof IndeterminateDispatchError) {
            throw error;
          }
          if (error instanceof HttpError) {
            for (const origIdx of batchIndices) {
              responses[origIdx] = {
                success: false,
                error: { message: error.message },
              };
            }
          } else {
            const batchSmsIds = batchInputs
              .map(inp => inp.params?.smsId)
              .filter((id): id is string => typeof id === "string" && isUuid(id));
            let committed: Map<string, string>;
            try {
              committed = await control.recoverCommittedSmsCommands(
                deviceId,
                batchSmsIds,
              );
            } catch {
              throw new IndeterminateDispatchError(
                error instanceof Error
                  ? error.message
                  : "Indeterminate command dispatch",
                { cause: error },
              );
            }
            if (committed.size > 0) {
              applyRecoveredCommit(committed);
            } else {
              try {
                const retryResults = await control.submitBatch(
                  deviceId,
                  batchInputs,
                  {
                    skipExternalIdempotencyLookup: Boolean(
                      options?.brandNewSmsIds,
                    ),
                    beforeTx: () =>
                      verifyGuardAndPendingSms(batchInputs, true, error),
                  },
                );
                applySubmitResults(retryResults);
              } catch (retryErr) {
                if (retryErr instanceof IndeterminateDispatchError) {
                  throw retryErr;
                }
                if (retryErr instanceof HttpError) {
                  for (const origIdx of batchIndices) {
                    responses[origIdx] = {
                      success: false,
                      error: { message: retryErr.message },
                    };
                  }
                } else {
                  let committed2: Map<string, string>;
                  try {
                    committed2 = await control.recoverCommittedSmsCommands(
                      deviceId,
                      batchSmsIds,
                    );
                  } catch {
                    throw new IndeterminateDispatchError(
                      retryErr instanceof Error
                        ? retryErr.message
                        : "Indeterminate command dispatch",
                      { cause: retryErr },
                    );
                  }
                  if (committed2.size > 0) {
                    applyRecoveredCommit(committed2);
                  } else {
                    storageFault = retryErr;
                    const msg =
                      retryErr instanceof Error
                        ? retryErr.message
                        : "Queue failed";
                    for (const origIdx of batchIndices) {
                      responses[origIdx] = {
                        success: false,
                        error: {
                          code: "DISPATCH_INTERRUPTED",
                          message: msg,
                        },
                      };
                    }
                  }
                }
              }
            }
          }
        }
      }

      const successCount = responses.filter(r => r?.success).length;
      const out: FcmSendResponse = {
        successCount,
        failureCount: responses.length - successCount,
        responses,
      };
      if (successCount === 0 && storageFault !== undefined) {
        attachDispatchStorageError(out, storageFault);
      }
      return out;
    },
  };
}
