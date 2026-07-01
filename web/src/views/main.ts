/**
 * Dashboard view — read-only health summary.
 *
 * Editorial layout: a hero headline, a single system-status banner,
 * then four hairline-separated sections (Device, Gateway, Server,
 * Permissions). No cards, no shadows; type carries the hierarchy.
 * Build info lives in the settings page footer.
 *
 * Sections are read-only. To change anything, open settings from
 * the topbar gear icon.
 */

import {
  DEFAULT_API_BASE_URL,
  PREF_API_BASE_URL,
  PREF_API_KEY,
  PREF_DEVICE_ID,
  PREF_GATEWAY_ENABLED,
  PREF_PREFERRED_SIM,
  PREF_RECEIVE_SMS_ENABLED,
  PREF_STICKY_NOTIFICATION_ENABLED,
} from "../constants";
import { el, Icon, mount } from "../components";
import * as router from "../router";
import * as storage from "../storage";

const BRAND = "Anytech";
const MODEL =
  typeof navigator !== "undefined"
    ? `${navigator.platform || "Web"} Browser`
    : "Web";

// ---------------------------------------------------------------------------
// Public entry
// ---------------------------------------------------------------------------

export function renderMainView(): void {
  mount(
    "app",
    el("div", { class: "page" }, [
      renderTopbar(),
      el("main", { class: "shell" }, [
        renderHero(),
        renderSystemBanner(),
        renderDeviceSection(),
        renderGatewaySection(),
        renderServerSection(),
        renderPermissionsSection(),
      ]),
    ]),
  );
}

// ---------------------------------------------------------------------------
// Top bar
// ---------------------------------------------------------------------------

function renderTopbar(): HTMLElement {
  return el("header", { class: "topbar" }, [
    el("div", { class: "topbar__inner" }, [
      el("img", {
        class: "topbar__logo",
        src: "/public/anytech-logo.png",
        alt: "Anytech Sender",
        height: 36,
      }),
      el("div", { class: "topbar__spacer" }),
      el(
        "button",
        {
          class: "topbar__btn",
          "aria-label": "Settings",
          title: "Settings",
          onclick: () => router.go("#/settings"),
        },
        [el("span", { html: Icon.settings })],
      ),
    ]),
  ]);
}

// ---------------------------------------------------------------------------
// Hero
// ---------------------------------------------------------------------------

function renderHero(): HTMLElement {
  return el("section", { class: "hero" }, [
    el("h1", { class: "hero__title" }, [statusTitle(overallHealth())]),
    el("p", { class: "hero__lede" }, [
      "No further action on this phone required. You should be able to send SMS messages using this device now.",
    ]),
  ]);
}

function statusTitle(status: Status): string {
  if (status === "ok") return "All systems operational.";
  if (status === "warn") return "Some settings need attention.";
  return "Setup is incomplete.";
}

// ---------------------------------------------------------------------------
// System banner
// ---------------------------------------------------------------------------

function renderSystemBanner(): HTMLElement {
  const status = overallHealth();
  const label =
    status === "ok"
      ? "Operational"
      : status === "warn"
        ? "Degraded"
        : "Setup required";
  return el("section", { class: "system" }, [
    el("div", {}, [
      el("div", { class: "system__label" }, ["System status"]),
      el("div", { class: "system__value" }, [label]),
    ]),
    pill(status, label),
  ]);
}

// ---------------------------------------------------------------------------
// Section: Device
// ---------------------------------------------------------------------------

function renderDeviceSection(): HTMLElement {
  const deviceId = storage.getString(PREF_DEVICE_ID, "");
  const apiKey = storage.getString(PREF_API_KEY, "");
  const registered = !!(deviceId && apiKey);
  const status: Status = registered ? "ok" : "err";

  return el("section", { class: "section" }, [
    el("div", { class: "section__header" }, [
      el("div", { class: "section__top" }, [
        el("p", { class: "section__label" }, ["Device"]),
        pill(status, registered ? "Registered" : "Missing"),
      ]),
      el("h2", { class: "section__title" }, [
        registered ? BRAND + " " + MODEL : "Not registered",
      ]),
      el("p", { class: "section__sub", title: deviceId }, [
        registered
          ? `ID ${deviceId || "—"}`
          : "No device has been registered with the backend yet.",
      ]),
    ]),
  ]);
}

// ---------------------------------------------------------------------------
// Section: Gateway
// ---------------------------------------------------------------------------

function renderGatewaySection(): HTMLElement {
  const enabled = storage.getBool(PREF_GATEWAY_ENABLED, false);
  const receive = storage.getBool(PREF_RECEIVE_SMS_ENABLED, true);
  const sticky = storage.getBool(PREF_STICKY_NOTIFICATION_ENABLED, true);
  const simRaw = storage.getInt(PREF_PREFERRED_SIM, -1);

  const simLabel =
    simRaw === -1
      ? "Phone default"
      : simRaw === 1
        ? "SIM 1 · T-Mobile"
        : simRaw === 2
          ? "SIM 2 · Vodafone"
          : `SIM ${simRaw}`;

  const status: Status = enabled ? "ok" : "warn";

  return el("section", { class: "section" }, [
    el("div", { class: "section__header" }, [
      el("div", { class: "section__top" }, [
        el("p", { class: "section__label" }, ["Gateway"]),
        pill(status, enabled ? "On" : "Off"),
      ]),
      el("h2", { class: "section__title" }, [enabled ? "Enabled" : "Disabled"]),
      el("p", { class: "section__sub" }, [
        "The runtime state of the SMS gateway on this device.",
      ]),
    ]),
    el("div", { class: "section__body" }, [
      row("Receiving SMS", receive ? "On" : "Off"),
      row("Sticky notifications", sticky ? "On" : "Off"),
      row("Default SIM", simLabel),
    ]),
  ]);
}

// ---------------------------------------------------------------------------
// Section: Server
// ---------------------------------------------------------------------------

function renderServerSection(): HTMLElement {
  const saved = storage.getString(PREF_API_BASE_URL, "").trim();
  const url = saved === "" ? DEFAULT_API_BASE_URL : saved;
  const isDefault = saved === "";
  const status: Status = isDefault ? "warn" : "ok";

  return el("section", { class: "section" }, [
    el("div", { class: "section__header" }, [
      el("div", { class: "section__top" }, [
        el("p", { class: "section__label" }, ["Server"]),
        pill(status, isDefault ? "Default" : "Configured"),
      ]),
      el("h2", { class: "section__title" }, [
        isDefault ? "Default emulator URL" : "Custom URL",
      ]),
      el("p", { class: "section__sub" }, [
        "The backend SDK this device talks to.",
      ]),
    ]),
    el("div", { class: "section__body" }, [
      el("div", { class: "section__row" }, [
        el("div", { class: "section__row-key" }, ["URL"]),
        el(
          "div",
          {
            class: "section__row-value section__row-value--mono",
            title: url,
          },
          [url],
        ),
      ]),
    ]),
  ]);
}

// ---------------------------------------------------------------------------
// Section: Permissions
// ---------------------------------------------------------------------------

function renderPermissionsSection(): HTMLElement {
  const granted = storage.getBool("WEB_PERMS_OK", false);
  const status: Status = granted ? "ok" : "err";

  return el("section", { class: "section" }, [
    el("div", { class: "section__header" }, [
      el("div", { class: "section__top" }, [
        el("p", { class: "section__label" }, ["Permissions"]),
        pill(status, granted ? "Granted" : "Missing"),
      ]),
      el("h2", { class: "section__title" }, [
        granted ? "All granted" : "Required permissions missing",
      ]),
      el("p", { class: "section__sub" }, [
        "SEND_SMS · READ_SMS · RECEIVE_SMS · READ_PHONE_STATE.",
      ]),
    ]),
  ]);
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

type Status = "ok" | "warn" | "err";

function overallHealth(): Status {
  const registered = !!(
    storage.getString(PREF_DEVICE_ID, "") && storage.getString(PREF_API_KEY, "")
  );
  const granted = storage.getBool("WEB_PERMS_OK", false);
  if (!registered || !granted) return "err";
  return "ok";
}

function pill(status: Status, label: string): HTMLElement {
  const cls =
    status === "ok"
      ? "pill pill--ok"
      : status === "warn"
        ? "pill pill--warn"
        : "pill pill--err";
  return el("span", { class: cls }, [
    el("span", { class: "pill__dot" }),
    label,
  ]);
}

function row(key: string, value: string): HTMLElement {
  return el("div", { class: "section__row" }, [
    el("div", { class: "section__row-key" }, [key]),
    el("div", { class: "section__row-value" }, [value]),
  ]);
}
