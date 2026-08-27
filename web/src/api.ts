/**
 * Mirrors `android/app/src/main/java/com/vernu/sms/ApiManager.java`.
 *
 * - Resolves the base URL from `storage.getString(PREF_API_BASE_URL)`,
 *   falling back to `DEFAULT_API_BASE_URL`.
 * - `invalidateCache()` after the user saves a new URL in the
 *   main utility sheet, so the next request rebuilds headers.
 * - Provides a `request()` helper that mirrors the Retrofit annotations
 *   declared in `services/GatewayApiService.java`. The Android app
 *   also calls /receive-sms, /sms-status, and /sms-batch/:id/message;
 *   those endpoints aren't surfaced in the web UI yet.
 */

import * as storage from "./storage";
import { DEFAULT_API_BASE_URL, PREF_API_BASE_URL } from "./constants";
import type { ApiResponse, RegisterDeviceInput } from "./types";

function resolveBaseUrl(): string {
  const saved = storage.getString(PREF_API_BASE_URL, "").trim();
  return saved === "" ? DEFAULT_API_BASE_URL : saved;
}

function authHeaders(extra?: HeadersInit): Headers {
  const headers = new Headers(extra);
  headers.set("Content-Type", "application/json");
  headers.set("Accept", "application/json");
  return headers;
}

function deviceHeaders(deviceApiKey: string, extra?: HeadersInit): Headers {
  const headers = authHeaders(extra);
  headers.set("x-api-key", deviceApiKey);
  return headers;
}

export function invalidateCache(): void {
  // The next request() re-resolves the URL from storage. Reserved for
  // future use if we add per-base-URL header caching.
  void resolveBaseUrl();
}

async function request<T>(
  path: string,
  init: RequestInit & { deviceApiKey?: string } = {},
): Promise<T> {
  const base = resolveBaseUrl().replace(/\/?$/, "/");
  const url = new URL(path.replace(/^\//, ""), base).toString();

  const headers = init.deviceApiKey
    ? deviceHeaders(init.deviceApiKey, init.headers)
    : authHeaders(init.headers);

  const res = await fetch(url, { ...init, headers });
  if (!res.ok) {
    const text = await res.text().catch(() => "");
    throw new Error(
      `HTTP ${res.status} ${res.statusText} on ${init.method ?? "GET"} ${url}\n${text}`,
    );
  }
  const text = await res.text();
  if (text === "") return undefined as T;
  return JSON.parse(text) as T;
}

/**
 * Mirrors `@POST("gateway/devices") registerDevice(...)`.
 */
export function registerDevice(
  apiKey: string,
  body: RegisterDeviceInput,
): Promise<ApiResponse<Record<string, unknown>>> {
  return request("gateway/devices", {
    method: "POST",
    headers: { "x-api-key": apiKey },
    body: JSON.stringify(body),
  });
}

/**
 * Mirrors `@PATCH("gateway/devices/{deviceId}") updateDevice(...)`.
 */
export function updateDevice(
  deviceId: string,
  apiKey: string,
  body: RegisterDeviceInput,
): Promise<ApiResponse<Record<string, unknown>>> {
  return request(`gateway/devices/${encodeURIComponent(deviceId)}`, {
    method: "PATCH",
    headers: { "x-api-key": apiKey },
    body: JSON.stringify(body),
  });
}
