import { createHash, randomBytes, timingSafeEqual } from "node:crypto";

// Shape only, any case (spec/data-model.md, `id`). Lowercase with canonicalId before lookups.
const UUID_RE =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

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
  const normalized = value
    .map((r) => (typeof r === "string" ? r : ""))
    .map((r) => r.replace(/\s+/g, ""))
    .filter(Boolean);
  return normalized.length > 0 ? normalized : null;
}

export function parseSimNumber(value: unknown): number | undefined {
  if (value === undefined || value === null) return undefined;
  const parsed = Number(value);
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
  const aBuf = Buffer.from(a);
  const bBuf = Buffer.from(b);
  if (aBuf.length !== bBuf.length) return false;
  return timingSafeEqual(aBuf, bBuf);
}
