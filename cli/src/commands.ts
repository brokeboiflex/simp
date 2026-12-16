/**
 * The command table. The CLI parses argv into these inputs, and simp-mcp
 * registers every entry as an MCP tool with the same schema and handler, so a
 * capability added here appears in both. Routes and bodies follow
 * spec/openapi.yaml. Schemas check shape only; the gateway owns the rules.
 */

import { readFile, writeFile } from "node:fs/promises";
import { basename, extname, resolve } from "node:path";
import { z } from "zod/v4";
import type { Client } from "./client";

export interface Context {
  client: Client;
  /** SIM slot `sms send` uses when the caller omits one (DEFAULT_SIM_NUMBER). */
  defaultSimNumber?: number;
}

export interface Command<Input extends z.ZodObject = z.ZodObject> {
  /** CLI words, e.g. `["sms", "send"]` for `simp sms send`. */
  path: string[];
  /** MCP tool name. */
  tool: string;
  description: string;
  input: Input;
  /** Input fields that may also be given as positional arguments, in order. */
  positional?: Array<keyof z.input<Input> & string>;
  run(context: Context, input: z.output<Input>): Promise<unknown>;
}

// Strict: an unknown or misspelled field (sim_number) is an error, not dropped.
const define = <Input extends z.ZodObject>(command: Command<Input>) =>
  ({ ...command, input: command.input.strict() }) as unknown as Command;

const route = (...parts: string[]) => parts.map(encodeURIComponent).join("/");

/**
 * spec/core/transport.md, Setup link: the server and credential a phone scans.
 * `url` gets the trailing slash its routes resolve against, as the client's does.
 */
function setupLink(url: string, credential: Record<string, string>): string {
  const params = { url: url.endsWith("/") ? url : `${url}/`, ...credential };
  return `simp://setup?${Object.entries(params)
    .map(([key, value]) => `${key}=${encodeURIComponent(value)}`)
    .join("&")}`;
}

// Any 8-4-4-4-12 hex, any case: the gateway's own check (spec/data-model.md, `id`).
const deviceId = z.guid().describe("Device id.");
const scopes = z
  .array(z.enum(["sms", "voice", "notifications", "signals"]))
  .describe("Capability scopes: sms, voice, notifications, signals.");
const phoneUrl = z
  .url({ protocol: /^https?$/ })
  .optional()
  .describe(
    "API base URL the phone reaches the gateway at, for setupLink. Defaults to the gateway URL this command uses.",
  );
const page = z
  .number()
  .int()
  .min(1)
  .optional()
  .describe("Page number, from 1.");
const limit = z
  .number()
  .int()
  .min(1)
  .max(200)
  .optional()
  .describe("Page size, up to 200.");
const recipients = z
  .array(z.string().min(1))
  .min(1)
  .describe("Phone numbers in E.164 or local format. Whitespace is stripped.");
const simNumber = z
  .number()
  .int()
  .min(1)
  .max(8)
  .optional()
  .describe("One-based SIM slot, 1-8.");
const idempotencyKey = z
  .string()
  .min(1)
  .max(128)
  .describe(
    "Reuse only to retry this same action. A new action needs a new key.",
  );
// spec/schemas/mms-attachment-input.json.
const attachment = z.strictObject({
  contentType: z.string().describe("MIME type, e.g. image/jpeg."),
  name: z.string().nullable().optional().describe("File name shown to the recipient."),
  data: z.string().describe("Standard padded base64 of the bytes."),
});
/** Content types for `sms send --attach`, by lowercase file extension. */
const attachmentTypes: Record<string, string> = {
  jpg: "image/jpeg",
  jpeg: "image/jpeg",
  png: "image/png",
  gif: "image/gif",
  webp: "image/webp",
  bmp: "image/bmp",
  heic: "image/heic",
  mp4: "video/mp4",
  "3gp": "video/3gpp",
  mp3: "audio/mpeg",
  m4a: "audio/mp4",
  amr: "audio/amr",
  ogg: "audio/ogg",
  wav: "audio/wav",
  vcf: "text/x-vcard",
  txt: "text/plain",
  pdf: "application/pdf",
};
/** Reads a local file into an inline attachment; the gateway checks the limits. */
async function readAttachment(path: string) {
  const contentType = attachmentTypes[extname(path).slice(1).toLowerCase()];
  if (!contentType)
    throw new Error(
      `cannot attach ${path}: unknown file type; pass it in attachments with its contentType`,
    );
  const bytes = await readFile(path).catch((error: Error) => {
    throw new Error(`cannot attach ${path}: ${error.message}`);
  });
  return { contentType, name: basename(path), data: bytes.toString("base64") };
}
// spec/webhooks.md, Events.
const webhookEvents = z.enum([
  "message.received",
  "message.sent",
  "message.delivered",
  "message.failed",
  "message.status",
  "notifications.posted",
  "notifications.removed",
  "signals.status",
  "voice.call",
  "voice.health",
]);
/** Device info fields; `PATCH /devices/:id` also takes null to clear one. */
function deviceInfo(clearable: boolean) {
  const text = clearable ? z.string().nullable().optional() : z.string().optional();
  const int = clearable
    ? z.number().int().nullable().optional()
    : z.number().int().optional();
  return {
    brand: text,
    manufacturer: text,
    model: text,
    serial: text,
    buildId: text,
    os: text,
    osVersion: text,
    appVersionName: text,
    appVersionCode: int,
    simCardCount: int,
  };
}

/**
 * Queued device commands (`voice.*`, `notifications.*`, `signals.*`) share one
 * route; the result omits params, which can hold SIP credentials or filters.
 */
function deviceCommand(
  scope: "voice" | "notifications" | "signals",
  name: string,
  description: string,
  params: z.ZodRawShape,
  fixed: Record<string, unknown> = {},
) {
  return define({
    path: [scope, name.replaceAll("_", "-")],
    tool: `${scope}_${name}`,
    description: `${description} Returns the queued command id; read its outcome with command_result (simp commands get).`,
    positional: ["deviceId"],
    input: z.object({ deviceId, ...params, idempotencyKey }),
    async run({ client }, input) {
      const { deviceId, idempotencyKey, ...rest } = input as Record<
        string,
        any
      >;
      const command = (await client.request(
        "POST",
        route("devices", deviceId, "commands"),
        {
          body: {
            type: `${scope}.${name}`,
            params: { ...rest, ...fixed },
            idempotencyKey,
          },
        },
      )) as { id: string; status: string };
      return { commandId: command.id, status: command.status };
    },
  });
}

const voice = (
  name: string,
  description: string,
  params: z.ZodRawShape,
  fixed?: Record<string, unknown>,
) => deviceCommand("voice", name, description, params, fixed);
const notifications = (
  name: string,
  description: string,
  params: z.ZodRawShape,
) => deviceCommand("notifications", name, description, params);
const signals = (
  name: string,
  description: string,
  params: z.ZodRawShape,
) => deviceCommand("signals", name, description, params);

const logCursor = {
  since: z
    .number()
    .int()
    .nonnegative()
    .optional()
    .describe(
      "Inclusive start timestamp in Unix milliseconds (or exclusive date boundary when combined with afterId).",
    ),
  until: z
    .number()
    .int()
    .nonnegative()
    .optional()
    .describe("Inclusive end timestamp in Unix milliseconds."),
  afterId: z
    .number()
    .int()
    .nonnegative()
    .optional()
    .describe("Log entry id cursor for lossless pagination."),
};
const logPage = {
  limit: z
    .number()
    .int()
    .min(1)
    .max(100)
    .optional()
    .describe("Page size (1-100, default 50)."),
  order: z
    .enum(["asc", "desc"])
    .optional()
    .describe("Sort order by (date, id): asc or desc (default desc)."),
};

export const commands: Command[] = [
  define({
    path: ["health"],
    tool: "get_health",
    description:
      "Check that the gateway is reachable and report its protocol version.",
    input: z.object({}),
    run: ({ client }) => client.request("GET", "health"),
  }),
  define({
    path: ["enroll"],
    tool: "create_enrollment",
    description:
      "Create a one-use 15-minute phone enrollment token for capability scopes (sms, voice, notifications, signals). Explicit Android local consent is also required. Returns it with setupLink, a credential that SIMP on the phone scans as a QR code to set its server URL and register.",
    input: z.object({ scopes, phoneUrl }),
    async run({ client }, { scopes, phoneUrl }) {
      const enrollment = (await client.request("POST", "enrollments", {
        body: { scopes },
      })) as { token: string };
      return {
        ...enrollment,
        setupLink: setupLink(phoneUrl ?? client.url, {
          token: enrollment.token,
        }),
      };
    },
  }),

  define({
    path: ["devices", "list"],
    tool: "list_devices",
    description: "List all registered devices.",
    input: z.object({}),
    run: ({ client }) => client.request("GET", "devices"),
  }),
  define({
    path: ["devices", "get"],
    tool: "get_device",
    description: "Fetch a single device by id.",
    positional: ["deviceId"],
    input: z.object({ deviceId }),
    run: ({ client }, { deviceId }) =>
      client.request("GET", route("devices", deviceId)),
  }),
  define({
    path: ["devices", "register"],
    tool: "register_device",
    description:
      "Register a phone with server credentials and the default sms grant. Phones normally self-register with an enrollment token. Returns a one-time API key the caller must save immediately; the server never returns it again. setupLink carries the device id and key for SIMP on the phone to scan as a QR code.",
    input: z.object({
      enabled: z
        .boolean()
        .optional()
        .describe("Defaults to true. Pause the device by setting false."),
      fcmToken: z.string().describe("FCM registration token from the phone."),
      ...deviceInfo(false),
      phoneUrl,
    }),
    async run({ client }, { phoneUrl, ...body }) {
      const device = (await client.request("POST", "devices", {
        body,
      })) as { id: string; apiKey: string };
      return {
        ...device,
        setupLink: setupLink(phoneUrl ?? client.url, {
          device: device.id,
          key: device.apiKey,
        }),
        _warning: "Save apiKey now. The server cannot return it again.",
      };
    },
  }),
  define({
    path: ["devices", "update"],
    tool: "update_device",
    description:
      "Partially update a device. Use it to refresh fcmToken or to toggle enabled. Disabling revokes the device's API key and drops its live connection; enroll the phone again to bring it back. A null info field (e.g. model) clears it.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      enabled: z.boolean().optional(),
      fcmToken: z.string().optional(),
      ...deviceInfo(true),
    }),
    run: ({ client }, { deviceId, ...body }) =>
      client.request("PATCH", route("devices", deviceId), { body }),
  }),
  define({
    path: ["devices", "capabilities"],
    tool: "device_capabilities",
    description:
      "Read phone capabilities, grants, last heartbeat, online state, and provider health (SMS, voice, notifications, signals).",
    positional: ["deviceId"],
    input: z.object({ deviceId }),
    run: ({ client }, { deviceId }) =>
      client.request("GET", route("devices", deviceId, "capabilities")),
  }),
  define({
    path: ["devices", "scopes"],
    tool: "set_device_scopes",
    description:
      "Grant or revoke a device's capability scopes (sms, voice, notifications, signals). Explicit Android local consent is also required.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      scopes: scopes.describe(
        "Capability scopes: sms, voice, notifications, signals. Pass [] to revoke all.",
      ),
    }),
    run: ({ client }, { deviceId, scopes }) =>
      client.request("PATCH", route("devices", deviceId, "capabilities"), {
        body: { scopes },
      }),
  }),
  define({
    path: ["devices", "events"],
    tool: "device_events",
    description:
      "Read device events (voice, notifications, signals) after a sequence number. Archive them externally for long-term history.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      after: z
        .number()
        .int()
        .nonnegative()
        .default(0)
        .describe("Return events with a higher sequence number."),
      type: z
        .enum([
          "voice.call",
          "voice.health",
          "notifications.posted",
          "notifications.removed",
          "signals.status",
        ])
        .optional()
        .describe("Filter to one event type."),
    }),
    run: ({ client }, { deviceId, after, type }) =>
      client.request("GET", route("devices", deviceId, "events"), {
        query: { after, type },
      }),
  }),

  define({
    path: ["sms", "send"],
    tool: "send_sms",
    description:
      "Send an SMS from the device's SIM, or one MMS per recipient when it has attachments. Queues a signed command per recipient; the phone reports carrier status back. Acceptance is not delivery.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      recipients,
      message: z
        .string()
        .optional()
        .describe("Message text. Required unless there are attachments."),
      simNumber: simNumber.describe(
        "One-based SIM slot. Defaults to DEFAULT_SIM_NUMBER when set, else the phone's preferred SIM.",
      ),
      subject: z.string().optional().describe("MMS subject; needs attachments."),
      attachments: z
        .array(attachment)
        .optional()
        .describe(
          "JSON array of {contentType, name?, data} with base64 data. Up to 20 items and 5 MiB in total.",
        ),
      attach: z
        .array(z.string().min(1))
        .optional()
        .describe(
          `Local file to attach, read by the machine running simp or simp-mcp. Its extension sets the type: ${Object.keys(attachmentTypes).join(", ")}. Added after attachments.`,
        ),
    }),
    async run({ client, defaultSimNumber }, { deviceId, attach, ...body }) {
      const files = await Promise.all((attach ?? []).map(readAttachment));
      return client.request("POST", route("devices", deviceId, "send-sms"), {
        body: {
          ...body,
          attachments: files.length
            ? [...(body.attachments ?? []), ...files]
            : body.attachments,
          simNumber: body.simNumber ?? defaultSimNumber,
        },
      });
    },
  }),
  define({
    path: ["sms", "send-bulk"],
    tool: "send_bulk_sms",
    description:
      "Send several messages, each to its own recipients, as one batch.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      messageTemplate: z
        .string()
        .describe("Display-only template string for the batch."),
      messages: z
        .array(
          z.object({
            message: z.string().min(1),
            recipients,
            simNumber,
          }),
        )
        .min(1)
        .describe("JSON array of {message, recipients, simNumber?}."),
    }),
    run: ({ client }, { deviceId, ...body }) =>
      client.request("POST", route("devices", deviceId, "send-bulk-sms"), {
        body,
      }),
  }),
  define({
    path: ["sms", "receive"],
    tool: "receive_sms",
    description:
      "Record an inbound SMS or MMS as if the phone reported it. Triggers the message.received webhook for every active subscriber.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      sender: z.string().describe("Originating phone number."),
      message: z
        .string()
        .optional()
        .describe("Message text. Required unless there are attachments."),
      subject: z.string().optional().describe("MMS subject."),
      attachments: z
        .array(attachment)
        .optional()
        .describe(
          "JSON array of {contentType, name?, data} with base64 data. Up to 20 items and 5 MiB in total.",
        ),
      attach: z
        .array(z.string().min(1))
        .optional()
        .describe(
          `Local file to attach, read by the machine running simp or simp-mcp. Its extension sets the type: ${Object.keys(attachmentTypes).join(", ")}. Added after attachments.`,
        ),
      receivedAt: z.iso
        .datetime({ offset: true })
        .optional()
        .describe("ISO-8601 timestamp; defaults to now."),
    }),
    async run({ client }, { deviceId, receivedAt, attach, ...body }) {
      const files = await Promise.all((attach ?? []).map(readAttachment));
      return client.request("POST", route("devices", deviceId, "receive-sms"), {
        body: {
          ...body,
          message: body.message ?? "",
          attachments: files.length
            ? [...(body.attachments ?? []), ...files]
            : body.attachments,
          receivedAtInMillis: receivedAt ? Date.parse(receivedAt) : undefined,
        },
      });
    },
  }),
  define({
    path: ["sms", "status"],
    tool: "update_sms_status",
    description:
      "Update the status of a sent SMS as if the phone reported it. Triggers message.sent, message.delivered, message.failed or message.status webhooks.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      smsId: z.guid(),
      smsBatchId: z.guid().optional(),
      status: z.enum(["pending", "sent", "delivered", "failed"]),
      errorCode: z.string().optional(),
      errorMessage: z.string().optional(),
    }),
    run: ({ client }, { deviceId, ...body }) =>
      client.request("PATCH", route("devices", deviceId, "sms-status"), {
        body,
      }),
  }),
  define({
    path: ["sms", "list"],
    tool: "list_messages",
    description:
      "List SMS messages for a device, newest first. Filter by type to see only sent or only received.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      type: z.enum(["sent", "received", "all"]).optional(),
      page,
      limit,
    }),
    run: ({ client }, { deviceId, ...query }) =>
      client.request("GET", route("devices", deviceId, "messages"), { query }),
  }),
  define({
    path: ["sms", "received"],
    tool: "list_received_sms",
    description: "List received SMS messages for a device, newest first.",
    positional: ["deviceId"],
    input: z.object({ deviceId, page, limit }),
    run: ({ client }, { deviceId, ...query }) =>
      client.request("GET", route("devices", deviceId, "get-received-sms"), {
        query,
      }),
  }),
  define({
    path: ["sms", "get"],
    tool: "get_message",
    description: "Fetch a single SMS by id. Verifies it belongs to the device.",
    positional: ["deviceId", "smsId"],
    input: z.object({ deviceId, smsId: z.guid() }),
    run: ({ client }, { deviceId, smsId }) =>
      client.request("GET", route("devices", deviceId, "sms", smsId)),
  }),
  define({
    path: ["sms", "batch"],
    tool: "get_sms_batch",
    description:
      "Fetch an SMS batch and all its messages. Use it to check a bulk send.",
    positional: ["deviceId", "batchId"],
    input: z.object({ deviceId, batchId: z.guid() }),
    run: ({ client }, { deviceId, batchId }) =>
      client.request("GET", route("devices", deviceId, "sms-batch", batchId)),
  }),
  define({
    path: ["sms", "media"],
    tool: "get_media",
    description:
      "Fetch one MMS attachment with its bytes as base64 data. A message's attachments list the media ids. With out, write the bytes to that file and return its path instead of data.",
    positional: ["deviceId", "mediaId"],
    input: z.object({
      deviceId,
      mediaId: z.guid().describe("Media id from a message's attachments."),
      out: z
        .string()
        .min(1)
        .optional()
        .describe(
          "New file for the decoded bytes, on the machine running simp or simp-mcp. An existing file is never overwritten.",
        ),
    }),
    async run({ client }, { deviceId, mediaId, out }) {
      const media = (await client.request(
        "GET",
        route("devices", deviceId, "media", mediaId),
      )) as Record<string, unknown>;
      if (out === undefined) return media;
      const { data, ...metadata } = media;
      const path = resolve(out);
      await writeFile(path, Buffer.from(String(data), "base64"), {
        flag: "wx",
      }).catch((error: Error) => {
        throw new Error(`cannot write ${path}: ${error.message}`);
      });
      return { ...metadata, path };
    },
  }),

  voice(
    "preflight",
    "Queue a voice preflight that checks the phone's call-audio routes.",
    {},
  ),
  voice(
    "configure",
    "Queue SIP settings for the phone. TLS/SRTP only. The password goes to the phone and is never returned.",
    {
      host: z.string().describe("PBX hostname."),
      port: z.number().int().optional().describe("SIP TLS port, default 5061."),
      username: z.string(),
      password: z.string(),
      inboundNumber: z
        .string()
        .describe("PBX destination that inbound SIM calls ring."),
      simNumber,
    },
  ),
  voice(
    "dial",
    "Queue a real SIM call to an international number. SIP mode then rings sipTarget; raw mode streams PCM over the audio socket.",
    {
      number: z.string().describe("International number, e.g. +48123456789."),
      mode: z.enum(["sip", "raw"]),
      sipTarget: z
        .string()
        .optional()
        .describe("SIP destination; defaults to the configured inboundNumber."),
      simNumber,
    },
  ),
  voice(
    "answer",
    "Queue a raw-mode answer for a ringing incoming call.",
    { callId: z.string().describe("callId from a ringing voice.call event.") },
    { mode: "raw" },
  ),
  voice("hangup", "Queue a hangup of the current call.", {
    callId: z.string().describe("callId of the current call."),
  }),
  voice("dtmf", "Queue one DTMF digit on the current call.", {
    callId: z.string().describe("callId of the current call."),
    digit: z.string().describe("One of 0-9, *, #, A-D."),
  }),

  notifications(
    "list",
    "Queue a request for active status-bar notifications on the phone.",
    {
      packageName: z
        .string()
        .min(1)
        .max(256)
        .optional()
        .describe(
          "Filter to a single Android package name (intersected with persisted allow/deny filters).",
        ),
      includeOngoing: z
        .boolean()
        .optional()
        .describe("Include ongoing/foreground notifications. Defaults to false."),
      limit: z
        .number()
        .int()
        .min(1)
        .max(100)
        .optional()
        .describe("Maximum notifications to return (1-100, default 50)."),
    },
  ),
  notifications(
    "dismiss",
    "Queue dismissal of an active clearable notification on the phone.",
    {
      key: z
        .string()
        .min(1)
        .max(512)
        .describe(
          "Notification key from notifications.list or notifications.posted.",
        ),
    },
  ),
  notifications(
    "action",
    "Queue invocation of an action button or inline reply on an active notification on the phone.",
    {
      key: z
        .string()
        .min(1)
        .max(512)
        .describe(
          "Notification key from notifications.list or notifications.posted.",
        ),
      actionIndex: z
        .number()
        .int()
        .min(0)
        .max(19)
        .describe(
          "0-based action index from the notification's actions array.",
        ),
      replyText: z
        .string()
        .min(1)
        .max(2000)
        .optional()
        .describe(
          "Inline reply text for replyable actions (omit for button actions).",
        ),
    },
  ),
  notifications(
    "configure",
    "Queue notification mirroring filter settings for the phone.",
    {
      allowPackages: z
        .array(z.string().min(1).max(256))
        .max(100)
        .optional()
        .describe(
          "Allowlist of Android package names to mirror; empty array allows all non-denied packages.",
        ),
      denyPackages: z
        .array(z.string().min(1).max(256))
        .max(100)
        .optional()
        .describe(
          "Denylist of Android package names to exclude. SIMP's own package is always excluded.",
        ),
      includeOngoing: z
        .boolean()
        .optional()
        .describe("Whether to mirror ongoing notifications (default false)."),
      maxTextLength: z
        .number()
        .int()
        .min(64)
        .max(2000)
        .optional()
        .describe(
          "Maximum character length for mirrored text fields (64-2000, default 500).",
        ),
    },
  ),

  signals(
    "status",
    "Queue a live device signals snapshot (battery, network, SIM/radio, resources, permissions).",
    {},
  ),
  signals("call_log", "Queue a cursor-based Android call-log query on the phone.", {
    ...logCursor,
    type: z
      .enum([
        "incoming",
        "outgoing",
        "missed",
        "rejected",
        "blocked",
        "voicemail",
        "all",
      ])
      .optional()
      .describe("Call type filter (default all)."),
    number: z
      .string()
      .min(1)
      .max(64)
      .optional()
      .describe("Filter by phone number."),
    ...logPage,
  }),
  signals("sms_log", "Queue a cursor-based Android SMS-log query on the phone.", {
    ...logCursor,
    box: z
      .enum(["inbox", "sent", "draft", "outbox", "failed", "all"])
      .optional()
      .describe("SMS box filter (default all)."),
    address: z
      .string()
      .min(1)
      .max(64)
      .optional()
      .describe("Filter by sender/recipient address."),
    ...logPage,
    maxBodyLength: z
      .number()
      .int()
      .min(0)
      .max(2000)
      .optional()
      .describe("Max characters per message body (0-2000, default 1000)."),
  }),

  define({
    path: ["commands", "get"],
    tool: "command_result",
    description:
      "Read the outcome of a queued command (status, result, or error). Carrier delivery and call end are separate events.",
    positional: ["deviceId", "commandId"],
    input: z.object({ deviceId, commandId: z.guid() }),
    async run({ client }, { deviceId, commandId }) {
      const { params, ...result } = (await client.request(
        "GET",
        route("devices", deviceId, "commands", commandId),
      )) as Record<string, unknown>;
      return result;
    },
  }),

  define({
    path: ["webhooks", "create"],
    tool: "create_webhook",
    description:
      "Create a webhook subscription. The gateway POSTs events to deliveryUrl, signed with HMAC-SHA256 using signingSecret. The secret is write-only: keep your own copy, it is never returned.",
    input: z.object({
      deliveryUrl: z.url(),
      signingSecret: z
        .string()
        .min(16)
        .describe("HMAC secret. Treat like a password."),
      events: z.array(webhookEvents).min(1),
      isActive: z.boolean().optional(),
    }),
    run: ({ client }, body) => client.request("POST", "webhooks", { body }),
  }),
  define({
    path: ["webhooks", "list"],
    tool: "list_webhooks",
    description: "List all webhook subscriptions.",
    input: z.object({}),
    run: ({ client }) => client.request("GET", "webhooks"),
  }),
  define({
    path: ["webhooks", "get"],
    tool: "get_webhook",
    description: "Fetch a single webhook subscription by id.",
    positional: ["webhookId"],
    input: z.object({ webhookId: z.guid() }),
    run: ({ client }, { webhookId }) =>
      client.request("GET", route("webhooks", webhookId)),
  }),
  define({
    path: ["webhooks", "update"],
    tool: "update_webhook",
    description:
      "Partially update a webhook subscription: toggle isActive, change events, rotate the signing secret or repoint the URL.",
    positional: ["webhookId"],
    input: z.object({
      webhookId: z.guid(),
      deliveryUrl: z.url().optional(),
      signingSecret: z.string().min(16).optional(),
      events: z.array(webhookEvents).min(1).optional(),
      isActive: z.boolean().optional(),
    }),
    run: ({ client }, { webhookId, ...body }) =>
      client.request("PATCH", route("webhooks", webhookId), { body }),
  }),
  define({
    path: ["webhooks", "notifications"],
    tool: "list_notifications",
    description:
      "List webhook delivery attempts (the queue), newest first. Useful for debugging stuck or failed deliveries.",
    input: z.object({
      page,
      limit,
      webhookSubscriptionId: z.guid().optional(),
      event: z.string().optional(),
    }),
    run: ({ client }, query) =>
      client.request("GET", "webhooks/notifications", { query }),
  }),

  define({
    path: ["stats"],
    tool: "get_stats",
    description:
      "Aggregate counters across all devices: total sent, total received, total devices.",
    input: z.object({}),
    run: ({ client }) => client.request("GET", "stats"),
  }),
];
