/**
 * Main utility screen for the web prototype.
 *
 * There is no separate configuration route. The daily controls live in this
 * flat operational sheet: status, server, device, gateway, permissions.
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
import { el, mount, snackbar } from "../components";
import * as router from "../router";
import * as storage from "../storage";

const BRAND = "Anytech";
const MODEL =
  typeof navigator !== "undefined"
    ? `${navigator.platform || "Web"} Browser`
    : "Web";

const SIM_SLOTS: { id: number; label: string }[] = [
  { id: 1, label: "SIM 1 - T-Mobile" },
  { id: 2, label: "SIM 2 - Vodafone" },
];

type Status = "ok" | "warn" | "err";

export function renderMainView(): void {
  mount(
    "app",
    el("div", { class: "page" }, [
      renderTopbar(),
      el("main", { class: "shell" }, [
        renderHero(),
        renderStatusStrip(),
        renderServerSection(),
        renderDeviceSection(),
        renderGatewaySection(),
        renderPermissionsSection(),
        renderBuildFooter(),
      ]),
    ]),
  );
}

function renderTopbar(): HTMLElement {
  return el("header", { class: "topbar" }, [
    el("div", { class: "topbar__inner" }, [
      el("img", {
        class: "topbar__logo",
        src: "/public/anytech-logo.png",
        alt: "SIMP",
        height: 36,
      }),
      el("div", { class: "topbar__spacer" }),
      el(
        "button",
        {
          class: "topbar__btn topbar__btn--text",
          onclick: () => router.showSetup(),
        },
        ["Setup"],
      ),
      el(
        "button",
        {
          class: "topbar__btn topbar__btn--text",
          onclick: () => location.reload(),
        },
        ["Reload"],
      ),
    ]),
  ]);
}

function renderHero(): HTMLElement {
  const status = overallHealth();
  return el("section", { class: "hero hero--compact" }, [
    el("div", {}, [
      el("p", { class: "hero__eyebrow" }, ["Device console"]),
      el("h1", { class: "hero__title" }, ["SMS gateway"]),
    ]),
    stateText(status, statusTitle(status)),
  ]);
}

function renderStatusStrip(): HTMLElement {
  const server = serverState();
  const registered = isRegistered();
  const gateway = storage.getBool(PREF_GATEWAY_ENABLED, false);
  const permissions = permissionsGranted();
  return el("section", { class: "status-strip", "aria-label": "Status" }, [
    statusCell("Server", server.label, server.status),
    statusCell(
      "Device",
      registered ? "Registered" : "Missing",
      registered ? "ok" : "err",
    ),
    statusCell("Gateway", gateway ? "On" : "Off", gateway ? "ok" : "warn"),
    statusCell(
      "SMS access",
      permissions ? "Granted" : "Missing",
      permissions ? "ok" : "err",
    ),
  ]);
}

function renderServerSection(): HTMLElement {
  const server = serverState();
  const input = el("input", {
    class: "input input--mono",
    type: "url",
    value: server.url,
    placeholder: DEFAULT_API_BASE_URL,
  }) as HTMLInputElement;

  return el("section", { class: "section" }, [
    sectionHeader("Server", server.status, server.label, "Backend URL"),
    el("div", { class: "section__body" }, [
      el("div", { class: "field" }, [
        el("label", { class: "field__label" }, ["URL"]),
        input,
        el("p", { class: "field__helper" }, [
          "Dev proxy: http://localhost:5173/",
        ]),
      ]),
      el("div", { class: "btn-row btn-row--end" }, [
        el(
          "button",
          {
            class: "btn btn--outline",
            onclick: () => {
              storage.clear(PREF_API_BASE_URL);
              api.invalidateCache();
              snackbar("Reset to default endpoint.");
              renderMainView();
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
              snackbar("Endpoint saved.");
              renderMainView();
            },
          },
          ["Save"],
        ),
      ]),
    ]),
  ]);
}

function renderDeviceSection(): HTMLElement {
  const deviceId = storage.getString(PREF_DEVICE_ID, "");
  const apiKey = storage.getString(PREF_API_KEY, "");
  const registered = !!(deviceId && apiKey);

  const deviceIdInput = el("input", {
    class: "input input--mono",
    type: "text",
    placeholder: "Device id",
    value: deviceId,
  }) as HTMLInputElement;

  const apiKeyInput = el("input", {
    class: "input input--mono",
    type: "text",
    placeholder: "Enrollment token / device API key",
    value: apiKey,
  }) as HTMLInputElement;

  const actions: HTMLElement[] = [];
  if (registered) {
    actions.push(
      el(
        "button",
        {
          class: "btn btn--outline",
          onclick: () => {
            storage.clear(PREF_DEVICE_ID);
            storage.clear(PREF_API_KEY);
            storage.setBool(PREF_GATEWAY_ENABLED, false);
            snackbar("Device unregistered.");
            renderMainView();
          },
        },
        ["Unregister"],
      ),
    );
  }
  actions.push(
    el(
      "button",
      {
        class: "btn btn--solid",
        onclick: () => void onRegister(deviceIdInput.value, apiKeyInput.value),
      },
      [registered ? "Update" : "Connect"],
    ),
  );

  return el("section", { class: "section" }, [
    sectionHeader(
      "Device",
      registered ? "ok" : "err",
      registered ? "Registered" : "Missing",
      registered ? `${BRAND} ${MODEL}` : "Device credentials",
      registered ? `ID ${deviceId}` : "Paste the backend API key.",
    ),
    el("div", { class: "section__body section__body--grid" }, [
      el("div", { class: "field" }, [
        el("label", { class: "field__label" }, ["Device ID"]),
        deviceIdInput,
      ]),
      el("div", { class: "field" }, [
        el("label", { class: "field__label" }, ["API key"]),
        apiKeyInput,
      ]),
      el("div", { class: "btn-row btn-row--end section__span" }, actions),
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
    let savedKey = apiKeyTrimmed;
    if (existing || typedDeviceId) {
      const target = typedDeviceId || existing;
      const res = await api.updateDevice(target, apiKeyTrimmed, payload);
      deviceId = (res.data?.id as string) ?? target;
    } else {
      const res = await api.registerDevice(apiKeyTrimmed, payload);
      deviceId = (res.data?.id as string) ?? "";
      savedKey = res.data?.apiKey as string;
      if (!savedKey) throw new Error("Backend did not return a device API key");
    }
    if (!deviceId) throw new Error("Backend did not return a device id");
    storage.setString(PREF_DEVICE_ID, deviceId);
    storage.setString(PREF_API_KEY, savedKey);
    storage.setBool(PREF_GATEWAY_ENABLED, true);
    snackbar("Device saved.");
    renderMainView();
  } catch (err) {
    snackbar(`Registration failed: ${(err as Error).message}`);
  }
}

function renderGatewaySection(): HTMLElement {
  const enabled = storage.getBool(PREF_GATEWAY_ENABLED, false);
  return el("section", { class: "section" }, [
    sectionHeader(
      "Gateway",
      enabled ? "ok" : "warn",
      enabled ? "On" : "Off",
      "Runtime controls",
    ),
    el("div", { class: "section__body" }, [
      switchRow({
        title: "Gateway",
        subtitle: "Outbound SMS worker",
        prefKey: PREF_GATEWAY_ENABLED,
        defaultOn: false,
      }),
      switchRow({
        title: "Receive SMS",
        subtitle: "Inbound forwarding",
        prefKey: PREF_RECEIVE_SMS_ENABLED,
        defaultOn: true,
      }),
      switchRow({
        title: "Sticky notification",
        subtitle: "Foreground keep-alive",
        prefKey: PREF_STICKY_NOTIFICATION_ENABLED,
        defaultOn: true,
      }),
      el("div", { class: "divider" }),
      el("div", {}, [
        el("p", { class: "section__label" }, ["Default SIM"]),
        renderSimRadioGroup(),
      ]),
    ]),
  ]);
}

function renderPermissionsSection(): HTMLElement {
  const granted = permissionsGranted();
  const actions = granted
    ? [
        el(
          "button",
          {
            class: "btn btn--outline",
            onclick: () => {
              storage.setBool("WEB_PERMS_OK", false);
              snackbar("Permissions cleared.");
              renderMainView();
            },
          },
          ["Clear"],
        ),
      ]
    : [];
  actions.push(
    el(
      "button",
      {
        class: "btn btn--solid",
        onclick: () => {
          storage.setBool("WEB_PERMS_OK", true);
          snackbar("Permissions granted.");
          renderMainView();
        },
      },
      [granted ? "Re-grant" : "Grant"],
    ),
  );

  return el("section", { class: "section" }, [
    sectionHeader(
      "Permissions",
      granted ? "ok" : "err",
      granted ? "Granted" : "Missing",
      "SMS permissions",
    ),
    el("div", { class: "section__body" }, [
      row("SEND_SMS", granted ? "Ready" : "Missing"),
      row("READ_SMS", granted ? "Ready" : "Missing"),
      row("RECEIVE_SMS", granted ? "Ready" : "Missing"),
      row("READ_PHONE_STATE", granted ? "Ready" : "Missing"),
      el("div", { class: "btn-row btn-row--end" }, actions),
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
      const next = (e.target as HTMLInputElement).checked;
      storage.setBool(opts.prefKey, next);
      snackbar(`${opts.title}: ${next ? "on" : "off"}`);
      renderMainView();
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
      snackbar(`Default SIM: ${label}`);
      renderMainView();
    },
  }) as HTMLInputElement;

  return el("label", { class: selected ? "radio radio--selected" : "radio" }, [
    radio,
    label,
  ]);
}

function renderBuildFooter(): HTMLElement {
  return el("footer", { class: "build-footer" }, [
    `SIMP - v${APP_VERSION_NAME} - build ${APP_VERSION_CODE}`,
  ]);
}

function sectionHeader(
  label: string,
  status: Status,
  statusLabel: string,
  title: string,
  sub?: string,
): HTMLElement {
  return el("div", { class: "section__header" }, [
    el("div", { class: "section__top" }, [
      el("p", { class: "section__label" }, [label]),
      stateText(status, statusLabel),
    ]),
    el("h2", { class: "section__title" }, [title]),
    sub ? el("p", { class: "section__sub" }, [sub]) : el("span"),
  ]);
}

function statusCell(label: string, value: string, status: Status): HTMLElement {
  return el("div", { class: `status-cell status-cell--${status}` }, [
    el("span", { class: "status-cell__label" }, [label]),
    el("span", { class: "status-cell__value" }, [
      el("span", { class: "status-dot" }),
      value,
    ]),
  ]);
}

function row(key: string, value: string): HTMLElement {
  return el("div", { class: "section__row" }, [
    el("div", { class: "section__row-key" }, [key]),
    el("div", { class: "section__row-value" }, [value]),
  ]);
}

function overallHealth(): Status {
  if (!isRegistered() || !permissionsGranted()) return "err";
  if (!storage.getBool(PREF_GATEWAY_ENABLED, false)) return "warn";
  if (serverState().status === "warn") return "warn";
  return "ok";
}

function statusTitle(status: Status): string {
  if (status === "ok") return "Ready";
  if (status === "warn") return "Attention";
  return "Blocked";
}

function isRegistered(): boolean {
  return !!(
    storage.getString(PREF_DEVICE_ID, "") && storage.getString(PREF_API_KEY, "")
  );
}

function permissionsGranted(): boolean {
  return storage.getBool("WEB_PERMS_OK", false);
}

function serverState(): { url: string; label: string; status: Status } {
  const saved = storage.getString(PREF_API_BASE_URL, "").trim();
  if (!saved) {
    return { url: DEFAULT_API_BASE_URL, label: "Default", status: "warn" };
  }
  return { url: saved, label: "Configured", status: "ok" };
}

function stateText(status: Status, label: string): HTMLElement {
  return el("span", { class: `state-text state-text--${status}` }, [
    el("span", { class: "status-dot" }),
    label,
  ]);
}
