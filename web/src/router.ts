/**
 * Tiny app coordinator.
 *
 * The prototype has two states: setup stepper when required, then the
 * operational sheet. There is no secondary route.
 */

import { renderSetupView } from "./views/setup";
import { renderMainView } from "./views/main";
import { PREF_API_KEY, PREF_DEVICE_ID } from "./constants";
import * as storage from "./storage";

export function needsSetup(): boolean {
  if (!storage.getBool("WEB_PERMS_OK", false)) return true;
  if (
    !storage.getString(PREF_DEVICE_ID, "") ||
    !storage.getString(PREF_API_KEY, "")
  ) {
    return true;
  }
  return false;
}

export function showSetup(): void {
  renderSetupView();
}

export function showDashboard(): void {
  renderMainView();
}

export function start(): void {
  if (location.hash) {
    history.replaceState(null, "", location.pathname + location.search);
  }
  if (needsSetup()) showSetup();
  else showDashboard();
}
