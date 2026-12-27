/**
 * MMS attachment rules from spec/schemas/mms-attachment-input.json and the
 * MMS section of spec/data-model.md. Validation decodes but stores nothing.
 */

import type { MmsAttachment } from "./domain.js";
import { badRequest } from "./errors.js";
import { hasInvalidText, isUuid, LONE_SURROGATE_RE } from "./utils.js";

/** Most attachments one send or receive may carry. */
export const MAX_MMS_ATTACHMENTS = 20;
/** Most decoded attachment bytes one send or receive may carry: 5 MiB. */
export const MAX_MMS_BYTES = 5 * 1024 * 1024;
/** Longest MMS subject, in characters. */
export const MAX_MMS_SUBJECT = 256;

const CONTENT_TYPE =
  /^[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*\/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*$/;
const NAME = /^[^/\\\u0000-\u001f\u007f]+$/;
const FIELDS = new Set(["contentType", "name", "data"]);
const METADATA_FIELDS = new Set(["id", "contentType", "name", "size"]);

// JSON Schema lengths count code points; a UTF-16 unit count is at most twice that.
const tooLong = (text: string, max: number) =>
  text.length > max && (text.length > 2 * max || [...text].length > max);

const isContentType = (value: unknown): value is string =>
  typeof value === "string" &&
  value.length <= 127 &&
  !hasInvalidText(value) &&
  CONTENT_TYPE.test(value);
const isName = (value: unknown): value is string =>
  typeof value === "string" &&
  !tooLong(value, 128) &&
  !LONE_SURROGATE_RE.test(value) &&
  NAME.test(value);

export interface DecodedAttachment {
  contentType: string;
  name: string | null;
  data: Uint8Array;
}

/**
 * Validates inline attachments and decodes their base64. `minItems` is 1 on
 * send and 0 on receive. Throws 400 naming the first problem.
 */
export function decodeAttachments(
  value: unknown,
  minItems: 0 | 1,
  label = "",
): DecodedAttachment[] {
  if (
    !Array.isArray(value) ||
    value.length < minItems ||
    value.length > MAX_MMS_ATTACHMENTS
  )
    throw badRequest(
      `${label}attachments must be an array of ${minItems} to ${MAX_MMS_ATTACHMENTS} items`,
    );
  let total = 0;
  return value.map((item, i) => {
    const at = `${label}attachments[${i}]`;
    if (!item || typeof item !== "object" || Array.isArray(item))
      throw badRequest(`${at} must be an object`);
    const unknown = Object.keys(item).find((key) => !FIELDS.has(key));
    if (unknown) throw badRequest(`${at}: unknown field ${unknown}`);
    const { contentType, name, data } = item as Record<string, unknown>;
    if (!isContentType(contentType))
      throw badRequest(
        `${at}.contentType must be a MIME type without parameters, such as image/jpeg`,
      );
    const type = contentType.toLowerCase();
    if (type === "application/smil")
      throw badRequest(
        `${at}.contentType application/smil is not allowed; the phone writes the presentation`,
      );
    if (name != null && !isName(name))
      throw badRequest(
        `${at}.name must be 1-128 characters without slashes or control characters`,
      );
    // Buffer skips characters outside the alphabet and accepts missing padding;
    // only the canonical encoding round-trips.
    const bytes =
      typeof data === "string" ? Buffer.from(data, "base64") : undefined;
    if (!bytes || bytes.toString("base64") !== data)
      throw badRequest(`${at}.data must be standard padded base64`);
    if (bytes.length === 0)
      throw badRequest(`${at}.data must hold at least one byte`);
    total += bytes.length;
    if (total > MAX_MMS_BYTES)
      throw badRequest(
        `${label}attachments exceed ${MAX_MMS_BYTES} decoded bytes in total`,
      );
    return { contentType: type, name: name ?? null, data: bytes };
  });
}

/**
 * Validates a subject. `minLength` is 1 on send and 0 on receive. Null and
 * undefined mean no subject.
 */
export function parseSubject(
  value: unknown,
  minLength: 0 | 1,
  label = "",
): string | undefined {
  if (value == null) return undefined;
  if (
    typeof value !== "string" ||
    value.length < minLength ||
    tooLong(value, MAX_MMS_SUBJECT) ||
    hasInvalidText(value)
  )
    throw badRequest(
      `${label}subject must be ${minLength} to ${MAX_MMS_SUBJECT} characters`,
    );
  return value;
}

/** Stored attachment metadata as an `mms.send` command carries it: no bytes. */
export function isAttachmentMetadata(value: unknown): value is MmsAttachment {
  if (!value || typeof value !== "object" || Array.isArray(value)) return false;
  if (Object.keys(value).some((key) => !METADATA_FIELDS.has(key))) return false;
  const { id, contentType, name, size } = value as Record<string, unknown>;
  return (
    isUuid(id) &&
    isContentType(contentType) &&
    contentType === contentType.toLowerCase() &&
    (name === null || isName(name)) &&
    Number.isSafeInteger(size) &&
    (size as number) >= 1
  );
}
