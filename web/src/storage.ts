/**
 * Mirrors `android/app/src/main/java/com/vernu/sms/helpers/SharedPreferenceHelper.java`.
 *
 * A thin localStorage-backed key/value store with the same key names
 * as the Android app. Anything you set here will be readable from the
 * Android app if you ever migrate, and vice versa.
 */

const PREF_FILE = "anytech-sender-prefs";

function readAll(): Record<string, string> {
  const raw = localStorage.getItem(PREF_FILE);
  if (!raw) return {};
  try {
    return JSON.parse(raw) as Record<string, string>;
  } catch {
    return {};
  }
}

function writeAll(prefs: Record<string, string>): void {
  localStorage.setItem(PREF_FILE, JSON.stringify(prefs));
}

export function getString(key: string, def = ""): string {
  const all = readAll();
  return key in all ? all[key]! : def;
}

export function setString(key: string, value: string): void {
  const all = readAll();
  all[key] = value;
  writeAll(all);
}

export function getInt(key: string, def = 0): number {
  const raw = getString(key, "");
  if (raw === "") return def;
  const n = Number(raw);
  return Number.isFinite(n) ? n : def;
}

export function setInt(key: string, value: number): void {
  setString(key, String(value));
}

export function getBool(key: string, def = false): boolean {
  const raw = getString(key, "");
  if (raw === "") return def;
  return raw === "true";
}

export function setBool(key: string, value: boolean): void {
  setString(key, value ? "true" : "false");
}

export function clear(key: string): void {
  const all = readAll();
  delete all[key];
  writeAll(all);
}

export function dumpAll(): Record<string, string> {
  return readAll();
}
