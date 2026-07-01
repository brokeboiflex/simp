/**
 * Settings — manual override for every piece the wizard sets up
 * (server URL, registration, permissions), plus the behaviour
 * toggles that aren't part of the wizard (receive SMS, sticky
 * notifications, default SIM). A small build footer marks the
 * bottom of the page.
 *
 * Sections are stacked as columns: the eyebrow and the status
 * pill share the first row, then the title, then the sub-line.
 */

import * as api from "../api";
import {
  APP_VERSION_CODE,
  APP_VERSION_NAME,
  DEFAULT_API_BASE_URL,
  PREF_API_BASE_URL,
  PREF_API_KEY,
  PREF_DEVICE_ID,
  PREF_GATEWAY_ENABLED,
  PREF_PREFERRED_SIM,
  PREF_RECEIVE_SMS_ENABLED,
  PREF_STICKY_NOTIFICATION_ENABLED,
} from "../constants";
import { el, Icon, mount, snackbar } from "../components";
import * as router from "../router";
import * as storage from "../storage";

const BRAND = "Anytech";
const MODEL =
  typeof navigator !== "undefined"
    ? `${navigator.platform || "Web"} Browser`
    : "Web";

const SIM_SLOTS: { id: number; label: string }[] = [
  { id: 1, label: "SIM 1 · T-Mobile" },
  { id: 2, label: "SIM 2 · Vodafone" },
];

// ---------------------------------------------------------------------------
// Public entry
// ---------------------------------------------------------------------------

export function renderSettingsView(): void {
  mount(
    "app",
    el("div", { class: "page" }, [
      renderTopbar(),
      el("main", { class: "shell" }, [
        renderServerSection(),
        renderRegistrationSection(),
        renderPermissionsSection(),
        renderBehaviourSection(),
        renderBuildFooter(),
      ]),
    ]),
  );
}

// ---------------------------------------------------------------------------
// Topbar
// ---------------------------------------------------------------------------

function renderTopbar(): HTMLElement {
  return el("header", { class: "topbar" }, [
    el("div", { class: "topbar__inner" }, [
      el(
        "button",
        {
          class: "topbar__back",
          "aria-label": "Back",
          title: "Back",
          onclick: () => router.go("#/"),
        },
        [el("span", { html: Icon.arrowBack })],
      ),
      el("div", { class: "topbar__title" }, ["Settings"]),
      el("div", { class: "topbar__spacer" }),
      el(
        "button",
        {
          class: "topbar__btn topbar__btn--text",
          onclick: () => location.reload(),
          title: "Reload",
        },
        ["Reload"],
      ),
    ]),
  ]);
}

// ---------------------------------------------------------------------------
// Section: Server
// ---------------------------------------------------------------------------

function renderServerSection(): HTMLElement {
  const saved = storage.getString(PREF_API_BASE_URL, "").trim();
  const initial = saved === "" ? DEFAULT_API_BASE_URL : saved;

  const input = el("input", {
    class: "input input--mono",
    type: "url",
    value: initial,
    placeholder: DEFAULT_API_BASE_URL,
  }) as HTMLInputElement;

  const note = el("p", { class: "field__helper" }, [`Currently ${initial}`]);

  const status: Status = saved === "" ? "warn" : "ok";

  return el("section", { class: "section" }, [
    el("div", { class: "section__header" }, [
      el("div", { class: "section__top" }, [
        el("p", { class: "section__label" }, ["Server"]),
        pill(status, saved === "" ? "Default" : "Custom"),
      ]),
      el("h2", { class: "section__title" }, ["Backend URL"]),
      el("p", { class: "section__sub" }, [
        "The SDK instance this app talks to.",
      ]),
    ]),
    el("div", { class: "section__body" }, [
      el("div", { class: "field" }, [
        el("label", { class: "field__label" }, ["URL"]),
        input,
        note,
      ]),
      el("div", { class: "btn-row" }, [
        el(
          "button",
          {
            class: "btn btn--outline",
            onclick: () => {
              storage.clear(PREF_API_BASE_URL);
              api.invalidateCache();
              const v = DEFAULT_API_BASE_URL;
              input.value = v;
              note.textContent = `Currently ${v}`;
              snackbar(`Reset to default: ${v}`);
            },
          },
          ["Reset"],
        ),
        el(
          "button",
          {
            class: "btn btn--solid",
            onclick: () => {
              const value = input.value.trim();
              if (!value) {
                snackbar("URL can't be empty.");
                return;
              }
              if (
                !value.startsWith("http://") &&
                !value.startsWith("https://")
              ) {
                snackbar("URL must start with http:// or https://.");
                return;
              }
              storage.setString(PREF_API_BASE_URL, value);
              api.invalidateCache();
              note.textContent = `Currently ${value}`;
              snackbar("Saved.");
            },
          },
          ["Save"],
        ),
      ]),
    ]),
  ]);
}

// ---------------------------------------------------------------------------
// Section: Registration
// ---------------------------------------------------------------------------

function renderRegistrationSection(): HTMLElement {
  const deviceIdInput = el("input", {
    class: "input input--mono",
    type: "text",
    placeholder: "Leave empty to register as a new device",
    value: storage.getString(PREF_DEVICE_ID, ""),
  }) as HTMLInputElement;

  const apiKeyInput = el("input", {
    class: "input input--mono",
    type: "text",
    placeholder: "Paste the API key from your backend",
    value: storage.getString(PREF_API_KEY, ""),
  }) as HTMLInputElement;

  const hasReg = !!(
    storage.getString(PREF_DEVICE_ID, "") && storage.getString(PREF_API_KEY, "")
  );
  const status: Status = hasReg ? "ok" : "err";

  return el("section", { class: "section" }, [
    el("div", { class: "section__header" }, [
      el("div", { class: "section__top" }, [
        el("p", { class: "section__label" }, ["Registration"]),
        pill(status, hasReg ? "Registered" : "Missing"),
      ]),
      el("h2", { class: "section__title" }, ["Device credentials"]),
      el("p", { class: "section__sub" }, [
        "Equivalent to step 3 of the wizard.",
      ]),
    ]),
    el("div", { class: "section__body" }, [
      el("div", { class: "field" }, [
        el("label", { class: "field__label" }, ["Device ID (optional)"]),
        deviceIdInput,
      ]),
      el("div", { class: "field" }, [
        el("label", { class: "field__label" }, ["API key"]),
        apiKeyInput,
      ]),
      el("div", { class: "btn-row" }, [
        hasReg
          ? el(
              "button",
              {
                class: "btn btn--outline",
                onclick: () => {
                  storage.clear(PREF_DEVICE_ID);
                  storage.clear(PREF_API_KEY);
                  storage.setBool(PREF_GATEWAY_ENABLED, false);
                  snackbar("Device unregistered.");
                  renderSettingsView();
                },
              },
              ["Unregister"],
            )
          : el("span"),
        el(
          "button",
          {
            class: "btn btn--solid",
            onclick: () =>
              void onRegister(deviceIdInput.value, apiKeyInput.value),
          },
          [hasReg ? "Update" : "Connect"],
        ),
      ]),
    ]),
  ]);
}

async function onRegister(
  deviceIdInput: string,
  apiKey: string,
): Promise<void> {
  if (!apiKey.trim()) {
    snackbar("API key is required.");
    return;
  }
  const apiKeyTrimmed = apiKey.trim();
  const typedDeviceId = deviceIdInput.trim();
  const existing = storage.getString(PREF_DEVICE_ID, "");
  const payload = {
    enabled: true,
    fcmToken: `web-${crypto.randomUUID()}`,
    simCardCount: SIM_SLOTS.length,
    brand: BRAND,
    manufacturer: BRAND,
    model: MODEL,
    buildId: "web",
    os: navigator.userAgent,
    appVersionCode: APP_VERSION_CODE,
    appVersionName: APP_VERSION_NAME,
  };
  try {
    let deviceId = typedDeviceId;
    if (existing || typedDeviceId) {
      const target = typedDeviceId || existing;
      const res = await api.updateDevice(target, apiKeyTrimmed, payload);
      deviceId = (res.data?._id as string) ?? target;
    } else {
      const res = await api.registerDevice(apiKeyTrimmed, payload);
      deviceId = (res.data?._id as string) ?? "";
    }
    if (!deviceId) throw new Error("Backend did not return a device id");
    storage.setString(PREF_DEVICE_ID, deviceId);
    storage.setString(PREF_API_KEY, apiKeyTrimmed);
    storage.setBool(PREF_GATEWAY_ENABLED, true);
    snackbar("Saved.");
    renderSettingsView();
  } catch (err) {
    snackbar(`Registration failed: ${(err as Error).message}`);
  }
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
      el("h2", { class: "section__title" }, ["SMS permissions"]),
      el("p", { class: "section__sub" }, [
        "SEND_SMS · READ_SMS · RECEIVE_SMS · READ_PHONE_STATE.",
      ]),
    ]),
    el("div", { class: "section__body" }, [
      el("div", { class: "btn-row" }, [
        granted
          ? el(
              "button",
              {
                class: "btn btn--outline",
                onclick: () => {
                  storage.setBool("WEB_PERMS_OK", false);
                  snackbar("Permissions cleared.");
                  renderSettingsView();
                },
              },
              ["Revoke"],
            )
          : el("span"),
        el(
          "button",
          {
            class: "btn btn--solid",
            onclick: () => {
              storage.setBool("WEB_PERMS_OK", true);
              snackbar("Permissions granted (simulated).");
              renderSettingsView();
            },
          },
          [granted ? "Re-grant" : "Grant permissions"],
        ),
      ]),
    ]),
  ]);
}

// ---------------------------------------------------------------------------
// Section: Behaviour
// ---------------------------------------------------------------------------

function renderBehaviourSection(): HTMLElement {
  return el("section", { class: "section" }, [
    el("div", { class: "section__header" }, [
      el("p", { class: "section__label" }, ["Behaviour"]),
      el("h2", { class: "section__title" }, ["Runtime toggles"]),
      el("p", { class: "section__sub" }, [
        "These don't affect setup — they tune the gateway day-to-day.",
      ]),
    ]),
    el("div", { class: "section__body" }, [
      switchRow({
        title: "Receiving SMS",
        subtitle: "Forward inbound SMS to the backend.",
        prefKey: PREF_RECEIVE_SMS_ENABLED,
        defaultOn: true,
      }),
      el("div", { class: "divider" }),
      switchRow({
        title: "Sticky notification",
        subtitle:
          "Keep a persistent notification alive so the system is less likely to kill the gateway.",
        prefKey: PREF_STICKY_NOTIFICATION_ENABLED,
        defaultOn: true,
      }),
      el("div", { class: "divider" }),
      el("div", {}, [
        el("p", { class: "section__label" }, ["Default SIM"]),
        el("h3", { class: "section__title" }, ["SIM for outbound SMS"]),
      ]),
      renderSimRadioGroup(),
    ]),
  ]);
}

function switchRow(opts: {
  title: string;
  subtitle: string;
  prefKey: string;
  defaultOn?: boolean;
}): HTMLElement {
  const checkbox = el("input", {
    type: "checkbox",
    checked: storage.getBool(opts.prefKey, opts.defaultOn ?? false),
    onchange: (e: Event) => {
      storage.setBool(opts.prefKey, (e.target as HTMLInputElement).checked);
      snackbar(
        `${opts.title}: ${
          (e.target as HTMLInputElement).checked ? "on" : "off"
        }`,
      );
    },
  }) as HTMLInputElement;

  return el("div", { class: "switch-row" }, [
    el("div", { class: "switch-row__text" }, [
      el("div", { class: "switch-row__title" }, [opts.title]),
      el("div", { class: "switch-row__subtitle" }, [opts.subtitle]),
    ]),
    el("label", { class: "switch" }, [
      checkbox,
      el("span", { class: "switch__slider" }),
    ]),
  ]);
}

function renderSimRadioGroup(): HTMLElement {
  const preferredSim = storage.getInt(PREF_PREFERRED_SIM, -1);
  const group = el("div", { class: "radio-group" });
  group.appendChild(simRadio(-1, "Phone default", preferredSim === -1));
  for (const slot of SIM_SLOTS) {
    group.appendChild(simRadio(slot.id, slot.label, preferredSim === slot.id));
  }
  return group;
}

function simRadio(id: number, label: string, selected: boolean): HTMLElement {
  const radio = el("input", {
    type: "radio",
    name: "preferred-sim",
    value: String(id),
    checked: selected,
    onchange: () => {
      if (id === -1) storage.clear(PREF_PREFERRED_SIM);
      else storage.setInt(PREF_PREFERRED_SIM, id);
    },
  }) as HTMLInputElement;
  return el("label", { class: selected ? "radio radio--selected" : "radio" }, [
    radio,
    label,
  ]);
}

// ---------------------------------------------------------------------------
// Build footer — small version marker at the bottom of the page.
// Lives outside the section list as a quiet afterthought.
// ---------------------------------------------------------------------------

function renderBuildFooter(): HTMLElement {
  return el("footer", { class: "build-footer" }, [
    `Anytech Sender · v${APP_VERSION_NAME} · build ${APP_VERSION_CODE}`,
  ]);
}

// ---------------------------------------------------------------------------
// Shared bits
// ---------------------------------------------------------------------------

type Status = "ok" | "warn" | "err";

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
