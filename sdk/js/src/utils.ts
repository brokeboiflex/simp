import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
import { badRequest } from "./errors.js";

// Shape only, any case (spec/data-model.md, `id`). Lowercase with canonicalId before lookups.
const UUID_RE =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export const LONE_SURROGATE_RE =
  /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/;

export const JSON_SCHEMA_BLANK_RE =
  /^[ \f\n\r\t\v\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]*$/;

export function hasInvalidText(value: string): boolean {
  return /\0/.test(value) || LONE_SURROGATE_RE.test(value);
}

export function allowedKeys(
  obj: Record<string, any>,
  keys: readonly string[],
  label: string,
): void {
  const allowed = new Set(keys);
  for (const key of Object.keys(obj)) {
    if (!allowed.has(key)) throw badRequest(`Unknown ${label} parameter: ${key}`);
  }
}

export function validateJsonValue(
  value: unknown,
  fieldName: string,
  seen = new Set<object>(),
  maxDepth = 300,
): void {
  const EXIT = Symbol("exit");
  const stack: Array<
    | { kind: "enter"; val: unknown; depth: number }
    | { kind: typeof EXIT; obj: object }
  > = [{ kind: "enter", val: value, depth: 0 }];

  while (stack.length > 0) {
    const frame = stack.pop()!;
    if (frame.kind === EXIT) {
      seen.delete(frame.obj);
      continue;
    }
    const { val, depth } = frame;
    if (depth > maxDepth) {
      throw badRequest(`Invalid ${fieldName}: nesting too deep`);
    }
    if (val === null || val === undefined || typeof val === "boolean") {
      continue;
    }
    if (typeof val === "number") {
      if (!Number.isFinite(val)) throw badRequest(`Invalid ${fieldName}`);
      continue;
    }
    if (typeof val === "string") {
      if (hasInvalidText(val)) throw badRequest(`Invalid ${fieldName}`);
      continue;
    }
    if (Array.isArray(val)) {
      if (seen.has(val)) throw badRequest(`Invalid ${fieldName}`);
      seen.add(val);
      stack.push({ kind: EXIT, obj: val });
      for (let i = val.length - 1; i >= 0; i--) {
        stack.push({ kind: "enter", val: val[i], depth: depth + 1 });
      }
      continue;
    }
    if (typeof val === "object") {
      const proto = Object.getPrototypeOf(val);
      if (proto !== Object.prototype && proto !== null) {
        throw badRequest(`Invalid ${fieldName}`);
      }
      if (seen.has(val)) throw badRequest(`Invalid ${fieldName}`);
      seen.add(val);
      stack.push({ kind: EXIT, obj: val });
      const entries = Object.entries(val);
      for (let i = entries.length - 1; i >= 0; i--) {
        const [k, v] = entries[i]!;
        if (hasInvalidText(k)) throw badRequest(`Invalid ${fieldName}`);
        stack.push({ kind: "enter", val: v, depth: depth + 1 });
      }
      continue;
    }
    throw badRequest(`Invalid ${fieldName}`);
  }
}

export function isUuid(value: unknown): value is string {
  return typeof value === "string" && UUID_RE.test(value);
}

/** The lowercase form servers key and look up IDs by; non-IDs pass through unchanged. */
export function canonicalId<T>(value: T): T {
  return (isUuid(value) ? value.toLowerCase() : value) as T;
}

/** Highest 1-based SIM slot (spec/schemas/send-sms-input.json). */
export const MAX_SIM_NUMBER = 8;

/**
 * Drop keys whose value is `undefined`. Keeps `null`, `0`, `""`, `false`.
 */
export function pickDefined<T extends object>(obj: T): Partial<T> {
  const out: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(obj)) {
    if (value !== undefined) out[key] = value;
  }
  return out as Partial<T>;
}

export function getRecipientsPreview(recipients: string[]): string | null {
  if (recipients.length === 0) return null;
  if (recipients.length === 1) return recipients[0];
  if (recipients.length === 2) return `${recipients[0]} and ${recipients[1]}`;
  if (recipients.length === 3)
    return `${recipients[0]}, ${recipients[1]}, and ${recipients[2]}`;
  return `${recipients[0]}, ${recipients[1]}, and ${recipients.length - 2} others`;
}

export function normalizeRecipients(value: unknown): string[] | null {
  if (!Array.isArray(value) || value.length === 0) return null;
  const normalized: string[] = [];
  for (const r of value) {
    if (typeof r !== "string" || hasInvalidText(r)) return null;
    const stripped = r.replace(/\s+/g, "");
    if (!stripped) return null;
    normalized.push(stripped);
  }
  return normalized.length > 0 ? normalized : null;
}

export function parseSimNumber(value: unknown): number | undefined {
  if (value === undefined || value === null) return undefined;
  let parsed: number;
  if (typeof value === "number") {
    parsed = value;
  } else if (typeof value === "string") {
    const trimmed = value.trim();
    if (!/^[0-9]+$/.test(trimmed)) return undefined;
    parsed = Number(trimmed);
  } else {
    throw badRequest("Invalid simNumber");
  }
  if (!Number.isInteger(parsed) || parsed < 1 || parsed > MAX_SIM_NUMBER) return undefined;
  return parsed;
}

/**
 * Generate a fresh device API key (shown to the client once, never stored plain).
 */
export function generateApiKey(): string {
  return `sk_${randomBytes(24).toString("base64url")}`;
}

/**
 * SHA-256 hash with a constant-time compare. Stored on the device row.
 */
export function hashApiKey(key: string): string {
  return createHash("sha256").update(key).digest("hex");
}

export function verifyApiKey(
  plain: string,
  storedHash: string | null | undefined,
): boolean {
  if (!storedHash) return false;
  const a = Buffer.from(hashApiKey(plain), "hex");
  const b = Buffer.from(storedHash, "hex");
  if (a.length !== b.length) return false;
  return timingSafeEqual(a, b);
}

export function safeEqual(a: string, b: string): boolean {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const aHash = createHash("sha256").update(a).digest();
  const bHash = createHash("sha256").update(b).digest();
  return timingSafeEqual(aHash, bHash);
}
