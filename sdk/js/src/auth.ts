import type { DeviceStore } from "./abstractions.js";
import { forbidden, unauthorized } from "./errors.js";
import { canonicalId, hashApiKey, safeEqual, verifyApiKey } from "./utils.js";

/**
 * Auth identity attached to a verified request.
 *
 * - `server`: came in with `x-server-secret` — can act on any device.
 * - `device`: came in with `x-api-key` valid for the given `deviceId` — scoped to that device only.
 */
export type AuthIdentity =
  { kind: "server" } | { kind: "device"; deviceId: string };

/**
 * Generic request shape. Any HTTP framework can produce one of these:
 * - Bun.serve: `Request`
 * - Node/Express: `{ headers: ... }`
 * - Hono: `c.req.raw.headers`
 */
export interface AuthRequest {
  headers: { get(name: string): string | null };
}

/**
 * Verify a service-to-service secret from a request.
 * Accepts either `x-server-secret: <secret>` or `Authorization: Bearer <secret>`.
 */
export function verifyServerSecret(
  request: AuthRequest,
  expected: string,
): boolean {
  if (!expected) return false;
  let headerSecret = request.headers.get("x-server-secret");
  if (headerSecret === null) {
    const authHeader = request.headers.get("authorization");
    if (authHeader !== null && /^bearer /i.test(authHeader)) {
      headerSecret = authHeader.slice(7);
    }
  }
  if (!headerSecret) return false;
  return safeEqual(headerSecret, expected);
}

/**
 * Resolve a candidate API key to a device. Hashes the candidate, looks it up
 * via the store, and constant-time confirms with the stored hash.
 *
 * Returns the device id on success, null on failure. Never throws.
 */
export async function resolveDeviceByApiKey(
  devices: DeviceStore,
  apiKey: string | null,
): Promise<{ deviceId: string } | null> {
  if (!apiKey || apiKey.length > 256) return null;
  const target = await devices.getByApiKeyHash(hashApiKey(apiKey));
  if (!target?.apiKeyHash) return null;
  if (!verifyApiKey(apiKey, target.apiKeyHash)) return null;
  return { deviceId: canonicalId(target.id) };
}

/**
 * Extract the API key from a request. Returns null if missing.
 */
export function extractApiKey(request: AuthRequest): string | null {
  return request.headers.get("x-api-key");
}

/**
 * Resolve the auth identity for a device-scoped request.
 *
 * Accepts:
 * - `x-server-secret` (service identity, scoped to any device)
 * - `x-api-key` matching the device in the URL (device identity, scoped to that device)
 *
 * Throws `forbidden` if unauthenticated.
 */
export async function requireDeviceAccess(
  devices: DeviceStore,
  request: AuthRequest,
  deviceId: string,
  serverSecret: string,
): Promise<AuthIdentity> {
  if (verifyServerSecret(request, serverSecret)) {
    return { kind: "server" };
  }
  const targetId = canonicalId(deviceId);
  const apiKey = extractApiKey(request);
  if (apiKey) {
    const result = await resolveDeviceByApiKey(devices, apiKey);
    if (result && canonicalId(result.deviceId) === targetId) {
      return { kind: "device", deviceId: targetId };
    }
  }
  throw forbidden("Invalid or missing credentials");
}

/**
 * For routes that don't reference a specific device (device list, stats,
 * webhook admin). Server-secret only.
 */
export function requireServer(
  request: AuthRequest,
  serverSecret: string,
): AuthIdentity {
  if (!verifyServerSecret(request, serverSecret)) {
    throw unauthorized("Missing or invalid server secret");
  }
  return { kind: "server" };
}
