import type { DeviceStore } from "./abstractions.js";
import type { Device } from "./domain.js";
import { canonicalId, generateApiKey, hashApiKey, isUuid, pickDefined } from "./utils.js";
import { badRequest, HttpError, notFound } from "./errors.js";

export interface RegisterDeviceInput {
  enabled?: boolean;
  fcmToken?: string;
  brand?: string;
  manufacturer?: string;
  model?: string;
  serial?: string;
  buildId?: string;
  os?: string;
  osVersion?: string;
  appVersionName?: string;
  appVersionCode?: number;
  simCardCount?: number;
}

export interface UpdateDeviceInput {
  enabled?: boolean;
  fcmToken?: string;
  brand?: string;
  manufacturer?: string;
  model?: string;
  serial?: string;
  buildId?: string;
  os?: string;
  osVersion?: string;
  appVersionName?: string;
  appVersionCode?: number;
  simCardCount?: number;
}

export interface RegisteredDevice {
  device: Device;
  /** Plain API key. Returned ONLY at registration; never stored. */
  apiKey: string;
}

function deviceFields(input: RegisterDeviceInput): RegisterDeviceInput {
  const keys = ["enabled", "fcmToken", "brand", "manufacturer", "model", "serial", "buildId", "os", "osVersion", "appVersionName", "appVersionCode", "simCardCount"] as const;
  return Object.fromEntries(keys.filter(k => input[k] !== undefined).map(k => [k, input[k]]));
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
  if (!input.fcmToken) throw badRequest("fcmToken is required");
  if (!API_KEY_FORMAT.test(apiKey)) throw new Error("A device key is sk_ and 24 bytes in base64url");

  const apiKeyHash = hashApiKey(apiKey);

  const device = await stores.create({
    enabled: input.enabled ?? true,
    fcmToken: input.fcmToken,
    apiKeyHash,
    ...deviceFields(input),
  });

  return { device, apiKey };
}

export async function updateDevice(
  stores: DeviceStore,
  deviceId: string,
  input: UpdateDeviceInput,
): Promise<Device> {
  if (!isUuid(deviceId)) throw badRequest("Invalid device id");
  deviceId = canonicalId(deviceId);
  if (input.enabled === true) {
    // A revoked device must not receive pushes it can no longer authenticate for.
    const current = await stores.getById(deviceId);
    if (!current) throw notFound("Device not found");
    if (!current.apiKeyHash) throw new HttpError(409, "The device key was revoked; enroll the phone again");
  }
  const updated = await stores.update(deviceId, deviceFields(input));
  if (!updated) throw notFound("Device not found");
  return updated;
}

/** Disables a device and revokes its API key at once (spec/auth.md#revocation). */
export async function revokeDevice(
  stores: DeviceStore,
  deviceId: string,
): Promise<Device> {
  if (!isUuid(deviceId)) throw badRequest("Invalid device id");
  deviceId = canonicalId(deviceId);
  const updated = await stores.update(deviceId, { enabled: false, apiKeyHash: null });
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
