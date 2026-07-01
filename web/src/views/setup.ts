/**
 * Three-step onboarding wizard. Reachable from the entry route
 * (`#/`) and from settings.
 *
 *   1. Permissions   grant SMS permissions (auto-advances on grant)
 *   2. Server        point the app at the backend
 *   3. Registration  paste the API key + register the device
 *
 * Layout: each step renders its own header + body + a row of
 * actions at the bottom (secondary "Back" on the left, primary
 * pill on the right).
 */

import * as api from "../api";
import {
  DEFAULT_API_BASE_URL,
  PREF_API_BASE_URL,
  PREF_API_KEY,
  PREF_DEVICE_ID,
  PREF_GATEWAY_ENABLED,
} from "../constants";
import { el, mount, snackbar } from "../components";
import * as router from "../router";
import * as storage from "../storage";

type Step = "permissions" | "server" | "registration";
const STEP_ORDER: Step[] = ["permissions", "server", "registration"];

const STEP_TITLE: Record<Step, string> = {
  permissions: "Grant SMS access.",
  server: "Point at the backend.",
  registration: "Register this device.",
};

const STEP_LEDE: Record<Step, string> = {
  permissions:
    "Anytech Sender needs the four SMS permissions to send and receive text on behalf of your backend. Grant them once and you're done.",
  server:
    "Tell the app where your backend SDK lives. The default targets the Android emulator host loopback — change it to your own server when you're ready.",
  registration:
    "Paste the API key from your backend. The app registers this device and stores its API key locally so future updates only need a PATCH.",
};

// ---------------------------------------------------------------------------
// Public entry
// ---------------------------------------------------------------------------

let currentIndex = 0;

export function renderSetupView(): void {
  currentIndex = firstIncompleteStep();

  const root = el("div", { class: "wizard" }, [
    el("div", { class: "wizard__stage", id: "setup-stage" }, []),
  ]);
  mount("app", root);
  showStep(STEP_ORDER[currentIndex]!, /* withFade */ false);
}

// ---------------------------------------------------------------------------
// Step transitions
// ---------------------------------------------------------------------------

function showStep(step: Step, withFade: boolean): void {
  const stage = document.getElementById("setup-stage");
  if (!stage) return;
  stage.replaceChildren(buildStepView(step));
  if (withFade) {
    // Double RAF: the browser commits the new DOM before we trigger
    // the transition (otherwise the transition never runs).
    requestAnimationFrame(() => {
      requestAnimationFrame(() => stage.classList.add("is-visible"));
    });
  } else {
    // First render — show immediately.
    stage.classList.add("is-visible");
  }
}

function transitionTo(step: Step): void {
  const idx = STEP_ORDER.indexOf(step);
  if (idx === currentIndex) return;
  const stage = document.getElementById("setup-stage");
  if (!stage) return;
  stage.classList.remove("is-visible");
  setTimeout(() => {
    currentIndex = idx;
    showStep(step, true);
  }, 220);
}

// ---------------------------------------------------------------------------
// Step views
// ---------------------------------------------------------------------------

function buildStepView(step: Step): HTMLElement {
  switch (step) {
    case "permissions":
      return permissionsStep();
    case "server":
      return serverStep();
    case "registration":
      return registrationStep();
  }
}

function stepHeader(step: Step): HTMLElement {
  return el("div", {}, [
    el("h1", { class: "wizard__title" }, [STEP_TITLE[step]]),
    el("p", { class: "wizard__lede" }, [STEP_LEDE[step]]),
  ]);
}

function stepContainer(step: Step, body: HTMLElement[]): HTMLElement {
  return el("div", { class: "wizard__stage-inner" }, [
    stepHeader(step),
    el("div", { class: "wizard__content" }, body),
  ]);
}

function backButton(to: Step): HTMLElement {
  return el(
    "button",
    {
      class: "btn btn--xl btn--outline",
      onclick: () => transitionTo(to),
    },
    ["Back"],
  );
}

function actionsRow(children: HTMLElement[]): HTMLElement {
  return el("div", { class: "wizard__actions" }, children);
}

// ---------------------------------------------------------------------------
// Step 1 — Permissions (auto-advances on grant)
// ---------------------------------------------------------------------------

function permissionsStep(): HTMLElement {
  const primary = el(
    "button",
    {
      class: "btn btn--xl",
      onclick: () => {
        storage.setBool("WEB_PERMS_OK", true);
        transitionTo("server");
      },
    },
    ["Grant permissions"],
  );

  return stepContainer("permissions", [actionsRow([primary])]);
}

// ---------------------------------------------------------------------------
// Step 2 — Server connection
// ---------------------------------------------------------------------------

function serverStep(): HTMLElement {
  const initial =
    storage.getString(PREF_API_BASE_URL, "").trim() || DEFAULT_API_BASE_URL;

  const input = el("input", {
    class: "input input--mono",
    type: "url",
    value: initial,
    placeholder: DEFAULT_API_BASE_URL,
  }) as HTMLInputElement;

  const primary = el(
    "button",
    {
      class: "btn btn--xl",
      onclick: () => {
        const value = input.value.trim();
        if (!value) {
          snackbar("URL can't be empty.");
          return;
        }
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
          snackbar("URL must start with http:// or https://.");
          return;
        }
        storage.setString(PREF_API_BASE_URL, value);
        api.invalidateCache();
        transitionTo("registration");
      },
    },
    ["Save & continue"],
  );

  return stepContainer("server", [
    el("div", { class: "field" }, [
      el("label", { class: "field__label" }, ["Backend URL"]),
      input,
      el("p", { class: "field__helper" }, [
        "Default targets the Android emulator host loopback (10.0.2.2). Point this at any Anytech Sender SDK instance.",
      ]),
    ]),
    actionsRow([backButton("permissions"), primary]),
  ]);
}

// ---------------------------------------------------------------------------
// Step 3 — Registration (mock: accepts any input)
// ---------------------------------------------------------------------------

function registrationStep(): HTMLElement {
  const deviceIdInput = el("input", {
    class: "input input--mono",
    type: "text",
    placeholder: "Leave empty to mint a fresh one",
    value: storage.getString(PREF_DEVICE_ID, ""),
  }) as HTMLInputElement;

  const apiKeyInput = el("input", {
    class: "input input--mono",
    type: "text",
    placeholder: "Anything goes — a fake key is generated when empty",
    value: storage.getString(PREF_API_KEY, ""),
  }) as HTMLInputElement;

  const primary = el(
    "button",
    {
      class: "btn btn--xl",
      onclick: () => {
        const typedDeviceId = deviceIdInput.value.trim();
        const apiKey =
          apiKeyInput.value.trim() || `mock-${crypto.randomUUID()}`;
        const deviceId = typedDeviceId || `mock-${crypto.randomUUID()}`;
        storage.setString(PREF_DEVICE_ID, deviceId);
        storage.setString(PREF_API_KEY, apiKey);
        storage.setBool(PREF_GATEWAY_ENABLED, true);
        snackbar("Registered. Welcome aboard.");
        router.go("#/");
      },
    },
    ["Register"],
  );

  return stepContainer("registration", [
    el("div", { class: "field" }, [
      el("label", { class: "field__label" }, ["Device ID (optional)"]),
      deviceIdInput,
      el("p", { class: "field__helper" }, [
        "Leave empty to mint a fresh device ID, or paste an existing one to restore a session.",
      ]),
    ]),
    el("div", { class: "field" }, [
      el("label", { class: "field__label" }, ["API key"]),
      apiKeyInput,
    ]),
    actionsRow([backButton("server"), primary]),
  ]);
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

function firstIncompleteStep(): number {
  if (!storage.getBool("WEB_PERMS_OK", false)) return 0;
  if (!storage.getString(PREF_API_BASE_URL, "").trim()) return 1;
  if (
    !storage.getString(PREF_DEVICE_ID, "") ||
    !storage.getString(PREF_API_KEY, "")
  ) {
    return 2;
  }
  return 0;
}
