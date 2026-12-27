import type { DeviceStore } from "./abstractions.js";
import type { Device } from "./domain.js";
import { canonicalId, generateApiKey, hashApiKey, hasInvalidText, isUuid } from "./utils.js";
import { badRequest, HttpError, notFound } from "./errors.js";

const MAX_INT32 = 2147483647;
const OPTIONAL_STRING_FIELDS = [
  "brand",
  "manufacturer",
  "model",
  "serial",
  "buildId",
  "os",
  "osVersion",
  "appVersionName",
] as const;
const OPTIONAL_INT_FIELDS = ["appVersionCode", "simCardCount"] as const;

export interface RegisterDeviceInput {
  enabled?: boolean;
  fcmToken?: string;
  brand?: string | null;
  manufacturer?: string | null;
  model?: string | null;
  serial?: string | null;
  buildId?: string | null;
  os?: string | null;
  osVersion?: string | null;
  appVersionName?: string | null;
  appVersionCode?: number | null;
  simCardCount?: number | null;
}

export interface UpdateDeviceInput {
  enabled?: boolean;
  fcmToken?: string | null;
  brand?: string | null;
  manufacturer?: string | null;
  model?: string | null;
  serial?: string | null;
  buildId?: string | null;
  os?: string | null;
  osVersion?: string | null;
  appVersionName?: string | null;
  appVersionCode?: number | null;
  simCardCount?: number | null;
}

export interface RegisteredDevice {
  device: Device;
  /** Plain API key. Returned ONLY at registration; never stored. */
  apiKey: string;
}

function assertPlainObject(value: unknown): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw badRequest("Expected object");
  }
  return value as Record<string, unknown>;
}

function validateDeviceFields(
  input: RegisterDeviceInput | UpdateDeviceInput,
  mode: "register" | "update",
): UpdateDeviceInput {
  const raw = assertPlainObject(input);
  const out: UpdateDeviceInput = {};
  if (raw.enabled !== undefined) {
    if (typeof raw.enabled !== "boolean") {
      throw badRequest("enabled must be a boolean");
    }
    out.enabled = raw.enabled;
  }
  if (mode === "register") {
    if (
      typeof raw.fcmToken !== "string" ||
      raw.fcmToken.trim().length === 0 ||
      hasInvalidText(raw.fcmToken)
    ) {
      throw badRequest("fcmToken must be a non-empty string");
    }
    out.fcmToken = raw.fcmToken;
  } else if (raw.fcmToken !== undefined) {
    if (raw.fcmToken === null) {
      out.fcmToken = null;
    } else if (
      typeof raw.fcmToken === "string" &&
      raw.fcmToken.trim().length > 0 &&
      !hasInvalidText(raw.fcmToken)
    ) {
      out.fcmToken = raw.fcmToken;
    } else {
      throw badRequest("fcmToken must be a non-empty string or null");
    }
  }
  for (const key of OPTIONAL_STRING_FIELDS) {
    const val = raw[key];
    if (val === undefined) continue;
    if (val === null) {
      out[key] = null;
      continue;
    }
    if (typeof val !== "string" || hasInvalidText(val)) {
      throw badRequest(`Invalid ${key}`);
    }
    out[key] = val;
  }
  for (const key of OPTIONAL_INT_FIELDS) {
    const val = raw[key];
    if (val === undefined) continue;
    if (val === null) {
      out[key] = null;
      continue;
    }
    if (!Number.isInteger(val) || (val as number) < 0 || (val as number) > MAX_INT32) {
      throw badRequest(`Invalid ${key}`);
    }
    out[key] = val as number;
  }
  return out;
}

/** The format every device key has (spec/auth.md): `sk_` and 24 bytes in base64url. */
const API_KEY_FORMAT = /^sk_[A-Za-z0-9_-]{32}$/;

/**
 * `apiKey` is host-supplied key material (spec/auth.md, Hashing), for a host that rebuilds
 * a lost registration response instead of storing the key. Omit it for a random key.
 */
export async function registerDevice(
  stores: DeviceStore,
  input: RegisterDeviceInput,
  apiKey: string = generateApiKey(),
): Promise<RegisteredDevice> {
  const fields = validateDeviceFields(input, "register");
  if (!API_KEY_FORMAT.test(apiKey)) throw new Error("A device key is sk_ and 24 bytes in base64url");

  const apiKeyHash = hashApiKey(apiKey);

  const device = await stores.create({
    ...fields,
    enabled: fields.enabled ?? true,
    fcmToken: fields.fcmToken as string,
    apiKeyHash,
  });

  return { device, apiKey };
}

export async function updateDevice(
  stores: DeviceStore,
  deviceId: string,
  input: UpdateDeviceInput,
): Promise<Device> {
  if (!isUuid(deviceId)) throw badRequest("Invalid device id");
  const fields = validateDeviceFields(input, "update");
  deviceId = canonicalId(deviceId);
  if (fields.enabled === true) {
    // A revoked device must not receive pushes it can no longer authenticate for.
    const current = await stores.getById(deviceId);
    if (!current) throw notFound("Device not found");
    if (!current.apiKeyHash) throw new HttpError(409, "The device key was revoked; enroll the phone again");
  }
  const updated = await stores.update(deviceId, fields);
  if (!updated) throw notFound("Device not found");
  return updated;
}

/** Disables a device and revokes its API key at once (spec/auth.md#revocation). */
export async function revokeDevice(
  stores: DeviceStore,
  deviceId: string,
  input?: UpdateDeviceInput,
): Promise<Device> {
  if (!isUuid(deviceId)) throw badRequest("Invalid device id");
  const fields = input !== undefined ? validateDeviceFields(input, "update") : {};
  deviceId = canonicalId(deviceId);
  const updated = await stores.update(deviceId, { ...fields, enabled: false, apiKeyHash: null });
  if (!updated) throw notFound("Device not found");
  return updated;
}

export async function getDevice(
  stores: DeviceStore,
  deviceId: string,
): Promise<Device | null> {
  if (!isUuid(deviceId)) return null;
  return stores.getById(canonicalId(deviceId));
}

export async function getDevices(stores: DeviceStore): Promise<Device[]> {
  return stores.list();
}

export async function requireDevice(
  stores: DeviceStore,
  deviceId: string,
): Promise<Device> {
  const device = await getDevice(stores, deviceId);
  if (!device) throw notFound("Device not found");
  return device;
}
