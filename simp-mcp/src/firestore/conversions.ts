/**
 * Field-name and value conversion helpers shared by the three Firestore
 * stores.
 *
 * Field naming: the spec's domain model is camelCase (`fcmToken`,
 * `smsBatchId`, ...). Firestore has no convention here — we store camelCase
 * to match the protocol 1:1 and avoid a rename layer on every read/write.
 *
 * Timestamps: the SDK's internal representation is `Date`. Firestore
 * Admin SDK returns Timestamp objects on read; we defensively unwrap them
 * via `toDate()` if present, otherwise pass through. On write, the SDK
 * accepts plain Date objects and the Firestore client serializes them.
 */

import { Timestamp } from "firebase-admin/firestore";

export function toDate(value: unknown): Date | null {
  if (value === null || value === undefined) return null;
  if (value instanceof Date) return value;
  if (value instanceof Timestamp) return value.toDate();
  // Firestore Admin may return ISO strings depending on options; tolerate them.
  if (typeof value === "string") {
    const d = new Date(value);
    return Number.isNaN(d.getTime()) ? null : d;
  }
  return null;
}

/**
 * Drop keys whose value is `undefined`. Firestore treats `undefined` as
 * "do not write", but mixing it with `null` (which writes a null field)
 * leads to surprises. Mirrors `pickDefined` in sdk/bun/src/utils.ts.
 */
export function stripUndefined<T extends Record<string, unknown>>(
  obj: T,
): Partial<T> {
  const out: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(obj)) {
    if (v !== undefined) out[k] = v;
  }
  return out as Partial<T>;
}
