/**
 * Tiny hash-based router. Three routes:
 *
 *   #/            — entry; branches between the stepper
 *                    (when setup is incomplete) and the dashboard
 *   #/setup       — always the stepper (for manual re-runs)
 *   #/settings    — settings
 *
 * Handlers are stored under their hash string; the #/ entry is the
 * one that does the branching based on storage state.
 */

import { renderSetupView } from "./views/setup";
import { renderSettingsView } from "./views/settings";
import { renderMainView } from "./views/main";
import { PREF_API_BASE_URL, PREF_API_KEY, PREF_DEVICE_ID } from "./constants";
import * as storage from "./storage";

export type RouteHandler = () => void;

const routes = new Map<string, RouteHandler>();

export function onRoute(hash: string, handler: RouteHandler): void {
  routes.set(hash, handler);
}

export function go(hash: string): void {
  if (location.hash !== hash) {
    location.hash = hash;
  } else {
    dispatch();
  }
}

function needsSetup(): boolean {
  if (!storage.getBool("WEB_PERMS_OK", false)) return true;
  if (!storage.getString(PREF_API_BASE_URL, "").trim()) return true;
  if (
    !storage.getString(PREF_DEVICE_ID, "") ||
    !storage.getString(PREF_API_KEY, "")
  ) {
    return true;
  }
  return false;
}

function entryRoute(): void {
  if (needsSetup()) {
    renderSetupView();
  } else {
    renderMainView();
  }
}

function dispatch(): void {
  const hash = location.hash || "#/";
  const handler = routes.get(hash) ?? routes.get("#/") ?? entryRoute;
  handler();
}

export function start(): void {
  routes.set("#/", entryRoute);
  routes.set("#/setup", renderSetupView);
  routes.set("#/settings", renderSettingsView);
  window.addEventListener("hashchange", dispatch);
  dispatch();
}
