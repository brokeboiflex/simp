/**
 * The command table. The CLI parses argv into these inputs, and simp-mcp
 * registers every entry as an MCP tool with the same schema and handler, so a
 * capability added here appears in both. Routes and bodies follow
 * spec/openapi.yaml. Schemas check shape only; the gateway owns the rules.
 */

import { createHash, randomBytes } from "node:crypto";
import { lstat, open, readFile, stat, unlink, writeFile } from "node:fs/promises";
import { basename, dirname, extname, resolve } from "node:path";
import {
  DATA_APP_PACKAGE_RE,
  MAX_MMS_BYTES,
  MAX_STREAM_BYTES,
} from "@brokeboiflex/simp";
import { createScreenClient } from "@brokeboiflex/simp/screen";
import { z } from "zod/v4";
import { SimpError, type Client } from "./client";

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
  .array(
    z.enum([
      "sms",
      "voice",
      "notifications",
      "signals",
      "ui",
      "screen",
      "data",
    ]),
  )
  .describe(
    "Capability scopes: sms, voice, notifications, signals, ui, screen, data.",
  );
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
const smsMetadata = z
  .record(z.string(), z.unknown())
  .optional()
  .describe("Arbitrary JSON metadata object stored on each message.");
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
/** Reads a local file into an inline attachment; checks stat() size & type before reading bytes into memory. */
async function readAttachment(path: string) {
  const contentType = attachmentTypes[extname(path).slice(1).toLowerCase()];
  if (!contentType)
    throw new Error(
      `cannot attach ${path}: unknown file type; pass it in attachments with its contentType`,
    );
  const st = await stat(path).catch((error: Error) => {
    throw new Error(`cannot attach ${path}: ${error.message}`);
  });
  if (!st.isFile()) {
    throw new Error(`cannot attach ${path}: not a regular file`);
  }
  if (st.size <= 0) {
    throw new Error(`cannot attach ${path}: file is empty`);
  }
  if (st.size > MAX_MMS_BYTES) {
    throw new Error(
      `cannot attach ${path}: file size ${st.size} exceeds ${MAX_MMS_BYTES} byte MMS limit`,
    );
  }
  const bytes = await readFile(path).catch((error: Error) => {
    throw new Error(`cannot attach ${path}: ${error.message}`);
  });
  if (bytes.byteLength <= 0) {
    throw new Error(`cannot attach ${path}: file is empty`);
  }
  if (bytes.byteLength > MAX_MMS_BYTES) {
    throw new Error(
      `cannot attach ${path}: file size ${bytes.byteLength} exceeds ${MAX_MMS_BYTES} byte MMS limit`,
    );
  }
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
  "screen.session",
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
 * Queued device commands (`voice.*`, `notifications.*`, `signals.*`, `ui.*`)
 * share one route; the result omits params, which can hold SIP credentials,
 * filters, or typed text.
 */
function deviceCommand(
  scope: "voice" | "notifications" | "signals" | "ui",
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
const uiWaitMs = z
  .number()
  .int()
  .min(100)
  .max(30000)
  .optional()
  .describe(
    "Poll up to this many ms for the phone to finish and return the command outcome (client-side only).",
  );
const sleep = (ms: number) => new Promise((done) => setTimeout(done, ms));

function ttlForWaitMs(
  waitMs?: number,
  defaultBudgetMs?: number,
): { ttlMs?: number } {
  const budget = waitMs ?? defaultBudgetMs;
  if (budget === undefined || budget <= 105_000) return {};
  return {
    ttlMs: Math.min(300_000, Math.max(120_000, Math.ceil(budget) + 15_000)),
  };
}

async function pollCommand(
  client: Client,
  deviceId: string,
  commandId: string,
  budgetMs: number,
): Promise<Record<string, any>> {
  const deadline = Date.now() + budgetMs;
  const delays = [100, 150, 250, 500, 1000];
  let attempt = 0;
  let record: Record<string, any> | undefined;
  while (true) {
    const remaining = deadline - Date.now();
    if (record !== undefined && remaining <= 0) return record;
    const wait = Math.min(
      delays[Math.min(attempt, delays.length - 1)]!,
      Math.max(0, remaining),
    );
    if (wait > 0) await sleep(wait);
    attempt++;
    record = (await client.request(
      "GET",
      route("devices", deviceId, "commands", commandId),
    )) as Record<string, any>;
    if (record.status !== "pending") return record;
  }
}

function formatPolledCommand(record: Record<string, any>) {
  if (record.status === "pending") {
    return { commandId: record.id, status: "pending" };
  }
  if (record.status !== "succeeded") {
    return {
      commandId: record.id,
      type: record.type,
      status: record.status,
      ...(record.error !== undefined ? { error: record.error } : {}),
      ...(record.finishedAt !== undefined ? { finishedAt: record.finishedAt } : {}),
    };
  }
  return {
    commandId: record.id,
    type: record.type,
    status: record.status,
    result: record.result,
    ...(record.finishedAt !== undefined ? { finishedAt: record.finishedAt } : {}),
  };
}

const ui = (
  name: string,
  description: string,
  params: z.ZodRawShape,
) =>
  define({
    path: ["ui", name.replaceAll("_", "-")],
    tool: `ui_${name}`,
    description: `${description} Without waitMs, returns the queued command id; with waitMs, polls and returns the command outcome.`,
    positional: ["deviceId"],
    input: z.object({ deviceId, ...params, waitMs: uiWaitMs, idempotencyKey }),
    async run({ client }, input) {
      const { deviceId, idempotencyKey, waitMs, ...rest } = input as Record<
        string,
        any
      >;
      const queued = (await client.request(
        "POST",
        route("devices", deviceId, "commands"),
        {
          body: {
            type: `ui.${name}`,
            params: rest,
            idempotencyKey,
            ...ttlForWaitMs(waitMs),
          },
        },
      )) as Record<string, any>;
      if (waitMs === undefined) {
        return { commandId: queued.id, status: queued.status };
      }
      if (queued.status !== "pending") {
        return formatPolledCommand(queued);
      }
      return formatPolledCommand(
        await pollCommand(client, deviceId, queued.id, waitMs),
      );
    },
  });

const uiSnapshotRef = {
  snapshotId: z
    .string()
    .min(1)
    .max(128)
    .optional()
    .describe("Snapshot id returned by ui_tree or ui_find (pair with nodeId)."),
  nodeId: z
    .number()
    .int()
    .min(1)
    .max(100000)
    .optional()
    .describe("Node id from the referenced snapshot (pair with snapshotId)."),
};
const LONE_SURROGATE_RE =
  /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/;
const codePointRange = (min: number, max: number) =>
  z.string().refine((v) => {
    if (v.length > max * 2 || LONE_SURROGATE_RE.test(v)) return false;
    const len = [...v].length;
    return len >= min && len <= max;
  }, `Expected well-formed ${min}-${max} Unicode characters`);
const noNulCodePointRange = (min: number, max: number) =>
  z.string().refine((v) => {
    if (v.length > max * 2 || /\0/.test(v) || LONE_SURROGATE_RE.test(v)) {
      return false;
    }
    const len = [...v].length;
    return len >= min && len <= max;
  }, `Expected well-formed ${min}-${max} Unicode characters without NUL bytes`);
const singleLineNonBlankRange = (min: number, max: number) =>
  noNulCodePointRange(min, max).refine(
    (v) => !/[\r\n]/.test(v) && v.trim().length > 0,
    "Expected non-blank single-line string",
  );
const dataAbsolutePath = noNulCodePointRange(1, 4096).refine(
  (v) => v.startsWith("/"),
  "Path must start with /",
);
const dataPackageName = z
  .string()
  .max(255)
  .regex(
    DATA_APP_PACKAGE_RE,
    "Expected valid Android package name (e.g. com.example.app)",
  );
const dataWaitMs = z
  .number()
  .int()
  .min(100)
  .max(300000)
  .optional()
  .describe(
    "Poll up to this many ms for the phone to finish and return the command outcome (client-side only).",
  );

const dataCommand = (
  group: "contacts" | "clipboard" | "files" | "apps",
  action: string,
  description: string,
  params: z.ZodRawShape,
) =>
  define({
    path: [group, action.replaceAll("_", "-")],
    tool: `${group}_${action}`,
    description: `${description} Without waitMs, returns the queued command id; with waitMs, polls and returns the command outcome.`,
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      ...params,
      waitMs: dataWaitMs,
      idempotencyKey: idempotencyKey.optional(),
    }),
    async run({ client }, input) {
      const {
        deviceId,
        idempotencyKey: givenKey,
        waitMs,
        ...rest
      } = input as Record<string, any>;
      const queued = (await client.request(
        "POST",
        route("devices", deviceId, "commands"),
        {
          body: {
            type: `data.${group}.${action}`,
            params: rest,
            idempotencyKey: givenKey ?? crypto.randomUUID(),
            ...ttlForWaitMs(waitMs),
          },
        },
      )) as Record<string, any>;
      if (waitMs === undefined) {
        return { commandId: queued.id, status: queued.status };
      }
      if (queued.status !== "pending") {
        return formatPolledCommand(queued);
      }
      return formatPolledCommand(
        await pollCommand(client, deviceId, queued.id, waitMs),
      );
    },
  });

const formatCommandFailure = (type: string, record: Record<string, any>) =>
  new Error(
    `${type} command ${record.id} ${record.status}${
      typeof record.error === "string" && record.error.length
        ? `: ${record.error}`
        : ""
    }`,
  );

function deriveStreamId(
  commandType: "data.files.pull" | "data.files.push" | "data.apps.install",
  givenKey?: string,
): string {
  if (givenKey !== undefined) {
    return createHash("sha256")
      .update(`simp-stream:${commandType}:${givenKey}`)
      .digest("base64url")
      .slice(0, 32);
  }
  return randomBytes(16).toString("base64url");
}

async function streamFileToDevice(options: {
  client: Client;
  deviceId: string;
  localFilePath: string;
  requireNonEmpty: boolean;
  label: string;
  commandType: "data.files.push" | "data.apps.install";
  buildParams: (streamId: string) => Record<string, unknown>;
  waitMs?: number;
  idempotencyKey?: string;
}) {
  const {
    client,
    deviceId,
    localFilePath,
    requireNonEmpty,
    label,
    commandType,
    buildParams,
    waitMs,
    idempotencyKey: givenKey,
  } = options;
  const sourcePath = resolve(localFilePath);
  const st = await stat(sourcePath).catch((error: Error) => {
    throw new Error(`cannot read ${sourcePath}: ${error.message}`);
  });
  if (!st.isFile()) {
    throw new Error(`cannot read ${sourcePath}: not a regular file`);
  }
  if (requireNonEmpty && st.size === 0) {
    throw new Error(`cannot ${label} ${sourcePath}: file is empty`);
  }
  if (st.size > MAX_STREAM_BYTES) {
    throw new Error(
      `cannot ${label} ${sourcePath}: file size ${st.size} exceeds 512 MiB stream limit`,
    );
  }

  const fh = await open(sourcePath, "r").catch((error: Error) => {
    throw new Error(`cannot read ${sourcePath}: ${error.message}`);
  });
  let fhClosed = false;
  let activeRead: Promise<unknown> | undefined;
  const closeFh = async () => {
    if (fhClosed) return;
    fhClosed = true;
    if (activeRead) await activeRead.catch(() => {});
    await fh.close().catch(() => {});
  };

  const streamId = deriveStreamId(commandType, givenKey);
  const key = givenKey ?? `${commandType}:${streamId}`;
  const budgetMs = waitMs ?? 60_000;
  const deadline = Date.now() + budgetMs;
  const ac = new AbortController();
  let stopPolling = false;
  let pollWake: (() => void) | undefined;
  let commandRecord: Record<string, any> | undefined;
  let commandWatcher: Promise<Record<string, any>> | undefined;
  let deadlineTimer: ReturnType<typeof setTimeout> | undefined;

  try {
    const queued = (await client.request(
      "POST",
      route("devices", deviceId, "commands"),
      {
        body: {
          type: commandType,
          params: buildParams(streamId),
          idempotencyKey: key,
          ...ttlForWaitMs(waitMs, 60_000),
        },
      },
    )) as Record<string, any>;
    commandRecord = queued;

    if (queued.status === "succeeded") {
      return {
        commandId: queued.id,
        type: queued.type,
        status: "succeeded",
        streamId,
        bytes: st.size,
        result: queued.result,
        ...(queued.finishedAt !== undefined
          ? { finishedAt: queued.finishedAt }
          : {}),
      };
    }

    if (queued.status !== "pending") {
      throw formatCommandFailure(commandType, queued);
    }

    deadlineTimer = setTimeout(() => {
      deadlineTimer = undefined;
      if (!ac.signal.aborted) {
        ac.abort(
          new Error(
            `${commandType} command ${queued.id} timed out after ${budgetMs} ms`,
          ),
        );
      }
      pollWake?.();
    }, budgetMs);

    commandWatcher = (async () => {
      if (commandRecord!.status !== "pending") return commandRecord!;
      const delays = [25, 50, 100, 150, 250, 500];
      let attempt = 0;
      while (!stopPolling) {
        const remaining = deadline - Date.now();
        if (remaining <= 0) {
          if (!ac.signal.aborted) {
            ac.abort(
              new Error(
                `${commandType} command ${queued.id} timed out after ${budgetMs} ms`,
              ),
            );
          }
          return commandRecord!;
        }
        const delayMs = Math.min(
          delays[Math.min(attempt, delays.length - 1)]!,
          remaining,
        );
        attempt++;
        await new Promise<void>((resolveSleep) => {
          const t = setTimeout(() => {
            pollWake = undefined;
            resolveSleep();
          }, delayMs);
          pollWake = () => {
            clearTimeout(t);
            pollWake = undefined;
            resolveSleep();
          };
        });
        if (stopPolling) return commandRecord!;
        try {
          const latest = (await client.request(
            "GET",
            route("devices", deviceId, "commands", queued.id),
            { signal: ac.signal },
          )) as Record<string, any>;
          commandRecord = latest;
          if (latest.status === "pending") continue;
          if (latest.status !== "succeeded" && !ac.signal.aborted) {
            ac.abort(formatCommandFailure(commandType, latest));
          }
          return latest;
        } catch (err) {
          if (err instanceof SimpError && err.status >= 400 && err.status < 500) {
            if (!ac.signal.aborted) ac.abort(err);
            throw err;
          }
        }
      }
      return commandRecord!;
    })();

    let offset = 0;
    const fileStream = new ReadableStream<Uint8Array>(
      {
        async pull(controller) {
          if (fhClosed || ac.signal.aborted) {
            controller.error(
              ac.signal.reason instanceof Error
                ? ac.signal.reason
                : new Error("Upload stream aborted"),
            );
            return;
          }
          const toRead = Math.min(65536, Math.max(0, st.size - offset));
          if (toRead === 0) {
            await closeFh();
            if (ac.signal.aborted) {
              controller.error(
                ac.signal.reason instanceof Error
                  ? ac.signal.reason
                  : new Error("Upload stream aborted"),
              );
              return;
            }
            controller.close();
            return;
          }
          const buffer = Buffer.allocUnsafe(toRead);
          const op = fh.read(buffer, 0, toRead, offset);
          activeRead = op;
          let bytesRead: number;
          try {
            ({ bytesRead } = await op);
          } finally {
            if (activeRead === op) activeRead = undefined;
          }
          if (bytesRead === 0) {
            await closeFh();
            if (ac.signal.aborted) {
              controller.error(
                ac.signal.reason instanceof Error
                  ? ac.signal.reason
                  : new Error("Upload stream aborted"),
              );
              return;
            }
            controller.close();
            return;
          }
          offset += bytesRead;
          const reachedEof = offset >= st.size;
          if (reachedEof) {
            await closeFh();
            if (ac.signal.aborted) {
              controller.error(
                ac.signal.reason instanceof Error
                  ? ac.signal.reason
                  : new Error("Upload stream aborted"),
              );
              return;
            }
          }
          controller.enqueue(
            new Uint8Array(buffer.buffer, buffer.byteOffset, bytesRead),
          );
          if (reachedEof) {
            controller.close();
          }
        },
        async cancel() {
          await closeFh();
        },
      },
      { highWaterMark: 0 },
    );

    let putOutcome: { streamId: string; bytes: number };
    try {
      putOutcome = await client.putStream(
        route("devices", deviceId, "streams", streamId),
        fileStream,
        { contentLength: st.size, signal: ac.signal },
      );
    } catch (putErr) {
      stopPolling = true;
      pollWake?.();
      await commandWatcher.catch(() => {});
      if (
        commandRecord &&
        commandRecord.status !== "pending" &&
        commandRecord.status !== "succeeded"
      ) {
        throw formatCommandFailure(commandType, commandRecord);
      }
      if (!ac.signal.aborted) {
        try {
          const latest = (await client.request(
            "GET",
            route("devices", deviceId, "commands", queued.id),
            { signal: ac.signal },
          )) as Record<string, any>;
          if (latest.status !== "pending" && latest.status !== "succeeded") {
            throw formatCommandFailure(commandType, latest);
          }
        } catch (checkErr) {
          if (
            checkErr instanceof Error &&
            checkErr.message.startsWith(`${commandType} command `)
          ) {
            throw checkErr;
          }
        }
      }
      throw putErr;
    }

    // Stream upload reached receiver EOF; wake watcher immediately for final command result.
    pollWake?.();
    const finalRecord = await commandWatcher;
    if (finalRecord.status === "pending") {
      const latest = (await client.request(
        "GET",
        route("devices", deviceId, "commands", queued.id),
        { signal: ac.signal },
      )) as Record<string, any>;
      if (latest.status === "pending") {
        throw new Error(
          `${commandType} command ${queued.id} is still pending after ${budgetMs} ms`,
        );
      }
      if (latest.status !== "succeeded") {
        throw formatCommandFailure(commandType, latest);
      }
      return {
        commandId: latest.id,
        type: latest.type,
        status: "succeeded",
        streamId,
        bytes: putOutcome.bytes,
        result: latest.result,
        ...(latest.finishedAt !== undefined
          ? { finishedAt: latest.finishedAt }
          : {}),
      };
    }
    if (finalRecord.status !== "succeeded") {
      throw formatCommandFailure(commandType, finalRecord);
    }
    return {
      commandId: finalRecord.id,
      type: finalRecord.type,
      status: "succeeded",
      streamId,
      bytes: putOutcome.bytes,
      result: finalRecord.result,
      ...(finalRecord.finishedAt !== undefined
        ? { finishedAt: finalRecord.finishedAt }
        : {}),
    };
  } finally {
    if (deadlineTimer !== undefined) {
      clearTimeout(deadlineTimer);
      deadlineTimer = undefined;
    }
    stopPolling = true;
    pollWake?.();
    if (!ac.signal.aborted) ac.abort();
    await commandWatcher?.catch(() => {});
    await closeFh();
  }
}

const contactPhone = z.strictObject({
  number: singleLineNonBlankRange(1, 64).describe("Phone number."),
  type: z
    .enum(["mobile", "home", "work", "main", "other"])
    .optional()
    .describe("Phone type: mobile, home, work, main, or other."),
  label: noNulCodePointRange(1, 64)
    .optional()
    .describe("Custom phone label (used when type is other)."),
});
const contactEmail = z.strictObject({
  address: singleLineNonBlankRange(1, 254).describe("Email address."),
  type: z
    .enum(["home", "work", "other"])
    .optional()
    .describe("Email type: home, work, or other."),
  label: noNulCodePointRange(1, 64)
    .optional()
    .describe("Custom email label (used when type is other)."),
});
const contactOrganization = z.strictObject({
  company: noNulCodePointRange(1, 200).optional().describe("Company or organization name."),
  title: noNulCodePointRange(1, 200).optional().describe("Job title."),
});

const uiSelector = {
  text: codePointRange(1, 512).optional().describe("Exact node text match."),
  textContains: codePointRange(1, 512)
    .optional()
    .describe("Case-insensitive substring match on node text."),
  description: codePointRange(1, 512)
    .optional()
    .describe("Exact contentDescription match."),
  descriptionContains: codePointRange(1, 512)
    .optional()
    .describe("Case-insensitive substring match on contentDescription."),
  hint: codePointRange(1, 512)
    .optional()
    .describe("Exact hintText match (Android 8+)."),
  resourceId: z
    .string()
    .min(1)
    .max(256)
    .optional()
    .describe("Full viewIdResourceName or suffix after :id/."),
  className: z
    .string()
    .min(1)
    .max(256)
    .optional()
    .describe("Full class name or simple class name suffix (e.g. Button)."),
  packageName: z
    .string()
    .min(1)
    .max(256)
    .optional()
    .describe("Exact Android package name."),
  clickable: z.boolean().optional().describe("Match clickable state."),
  editable: z.boolean().optional().describe("Match editable state."),
  scrollable: z.boolean().optional().describe("Match scrollable state."),
  focused: z.boolean().optional().describe("Match focused state."),
  checked: z.boolean().optional().describe("Match checked state."),
  enabled: z.boolean().optional().describe("Match enabled state."),
};
const uiTypeSelector = {
  textContains: uiSelector.textContains,
  description: uiSelector.description,
  descriptionContains: uiSelector.descriptionContains,
  hint: uiSelector.hint,
  resourceId: uiSelector.resourceId,
  className: uiSelector.className,
  packageName: uiSelector.packageName,
  clickable: uiSelector.clickable,
  editable: uiSelector.editable,
  scrollable: uiSelector.scrollable,
  focused: uiSelector.focused,
  checked: uiSelector.checked,
  enabled: uiSelector.enabled,
};
const uiWindowOptions = {
  singleWindow: z
    .boolean()
    .optional()
    .describe("Only inspect rootInActiveWindow instead of all interactive windows."),
  includeInvisible: z
    .boolean()
    .optional()
    .describe("Include nodes reported invisible to the user."),
  includeOccluded: z
    .boolean()
    .optional()
    .describe("Include nodes occluded behind higher-z windows (dialogs, IME)."),
};
const uiIndex = z
  .number()
  .int()
  .min(0)
  .max(499)
  .optional()
  .describe("0-based match index when selector matches multiple nodes (default 0).");
const uiStrokePoint = z.strictObject({
  x: z.number().int().min(0).max(32767).describe("Screen X pixel coordinate."),
  y: z.number().int().min(0).max(32767).describe("Screen Y pixel coordinate."),
});
const uiStroke = z.strictObject({
  points: z
    .array(uiStrokePoint)
    .min(1)
    .max(64)
    .describe("1 point for tap/hold, 2+ points for swipe/drag/curve."),
  startTimeMs: z
    .number()
    .int()
    .min(0)
    .max(10000)
    .optional()
    .describe("Delay before stroke starts, in ms (default 0)."),
  durationMs: z
    .number()
    .int()
    .min(1)
    .max(10000)
    .describe("Stroke duration in ms (1-10000)."),
});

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
      "Create a one-use 15-minute phone enrollment token for capability scopes (sms, voice, notifications, signals, ui, screen, data). Explicit Android local consent is also required. Returns it with setupLink, a credential that SIMP on the phone scans as a QR code to set its server URL and register.",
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
      fcmToken: z.string().nullable().optional(),
      ...deviceInfo(true),
    }),
    run: ({ client }, { deviceId, ...body }) =>
      client.request("PATCH", route("devices", deviceId), { body }),
  }),
  define({
    path: ["devices", "capabilities"],
    tool: "device_capabilities",
    description:
      "Read phone capabilities, grants, last heartbeat, online state, and provider health (SMS, voice, notifications, signals, ui, screen, data).",
    positional: ["deviceId"],
    input: z.object({ deviceId }),
    run: ({ client }, { deviceId }) =>
      client.request("GET", route("devices", deviceId, "capabilities")),
  }),
  define({
    path: ["devices", "scopes"],
    tool: "set_device_scopes",
    description:
      "Grant or revoke a device's capability scopes (sms, voice, notifications, signals, ui, screen, data). Explicit Android local consent is also required.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      scopes: scopes.describe(
        "Capability scopes: sms, voice, notifications, signals, ui, screen, data. Pass [] to revoke all.",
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
      "Read device events (voice, notifications, signals, screen) after a sequence number. Archive them externally for long-term history.",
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
          "screen.session",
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
      metadata: smsMetadata,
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
        .optional()
        .describe("Display-only template string for the batch."),
      messages: z
        .array(
          z.strictObject({
            message: z.string().min(1),
            recipients,
            simNumber,
            metadata: smsMetadata,
          }),
        )
        .min(1)
        .describe("JSON array of {message, recipients, simNumber?, metadata?}."),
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
      const targetPath = out === undefined ? undefined : resolve(out);
      if (targetPath !== undefined) {
        const parent = dirname(targetPath);
        const parentIsDir = await stat(parent).then(
          (s) => s.isDirectory(),
          () => false,
        );
        if (!parentIsDir) {
          throw new Error(
            `cannot write ${targetPath}: parent directory does not exist`,
          );
        }
        const exists = await lstat(targetPath).then(
          () => true,
          () => false,
        );
        if (exists) {
          throw new Error(`cannot write ${targetPath}: file already exists`);
        }
      }
      const media = (await client.request(
        "GET",
        route("devices", deviceId, "media", mediaId),
      )) as Record<string, unknown>;
      if (targetPath === undefined) return media;
      const { data, ...metadata } = media;
      await writeFile(targetPath, Buffer.from(String(data), "base64"), {
        flag: "wx",
      }).catch((error: Error) => {
        throw new Error(`cannot write ${targetPath}: ${error.message}`);
      });
      return { ...metadata, path: targetPath };
    },
  }),
  define({
    path: ["sms", "unseal"],
    tool: "sms_unseal",
    description:
      "Remove or customize Android's 30-SMS / 30-minute outgoing confirmation limit via Settings.Global (enabled=true, default maxCount=999999, intervalMs=1), or restore stock Android defaults (enabled=false). Requires both the server sms grant and explicit local consent on the phone. Without waitMs, returns the queued command id; with waitMs, polls and returns the command outcome.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      enabled: z
        .boolean()
        .optional()
        .describe(
          "Set true (default) to unseal outgoing SMS limits, or false (--no-enabled) to delete overrides and restore stock Android defaults.",
        ),
      maxCount: z
        .number()
        .int()
        .min(1)
        .max(2147483647)
        .optional()
        .describe(
          "Outgoing SMS count allowed per window before Android prompts (default 999999). Must be omitted when enabled is false.",
        ),
      intervalMs: z
        .number()
        .int()
        .min(1)
        .max(86400000)
        .optional()
        .describe(
          "Outgoing SMS check window in milliseconds (default 1). Must be omitted when enabled is false.",
        ),
      reboot: z
        .boolean()
        .optional()
        .describe(
          "Schedule a uid 2000 device reboot right after applying so Android reloads SmsUsageMonitor immediately (requires local reboot consent and an active privileged broker).",
        ),
      waitMs: uiWaitMs,
      idempotencyKey: idempotencyKey.optional(),
    }),
    async run({ client }, input) {
      const {
        deviceId,
        idempotencyKey: givenKey,
        waitMs,
        ...params
      } = input as Record<string, any>;
      const queued = (await client.request(
        "POST",
        route("devices", deviceId, "commands"),
        {
          body: {
            type: "sms.unseal",
            params,
            idempotencyKey: givenKey ?? crypto.randomUUID(),
            ...ttlForWaitMs(waitMs),
          },
        },
      )) as Record<string, any>;
      if (waitMs === undefined) {
        return { commandId: queued.id, status: queued.status };
      }
      if (queued.status !== "pending") {
        return formatPolledCommand(queued);
      }
      return formatPolledCommand(
        await pollCommand(client, deviceId, queued.id, waitMs),
      );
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

  ui(
    "tree",
    "Queue an on-demand UI hierarchy snapshot from Android AccessibilityService (compact LLM JSON, indented text, or verbose JSON).",
    {
      format: z
        .enum(["compact", "text", "json"])
        .optional()
        .describe("Output format: compact (default), text, or json."),
      ...uiWindowOptions,
      maxDepth: z
        .number()
        .int()
        .min(1)
        .max(50)
        .optional()
        .describe("Maximum traversal depth (1-50, default 30)."),
      maxNodes: z
        .number()
        .int()
        .min(1)
        .max(500)
        .optional()
        .describe("Maximum nodes returned (1-500, default 250)."),
      packageName: z
        .string()
        .min(1)
        .max(256)
        .optional()
        .describe("Restrict hierarchy to windows belonging to this package."),
    },
  ),
  ui(
    "find",
    "Queue a selector query across interactive windows without transferring the full UI tree. Returns flat matching nodes and a snapshotId.",
    {
      ...uiSelector,
      ...uiWindowOptions,
      limit: z
        .number()
        .int()
        .min(1)
        .max(100)
        .optional()
        .describe("Maximum matching nodes returned (1-100, default 25)."),
    },
  ),
  ui(
    "tap",
    "Queue a tap, double-tap, or long-press targeting a snapshot node (snapshotId+nodeId), a selector (+ optional index), or screen coordinates (x+y).",
    {
      ...uiSnapshotRef,
      ...uiSelector,
      index: uiIndex,
      x: z.number().int().min(0).max(32767).optional().describe("Screen X pixel coordinate (pair with y)."),
      y: z.number().int().min(0).max(32767).optional().describe("Screen Y pixel coordinate (pair with x)."),
      longPress: z.boolean().optional().describe("Perform a long press instead of a tap."),
      doubleTap: z.boolean().optional().describe("Perform a double tap (cannot combine with longPress or durationMs)."),
      durationMs: z
        .number()
        .int()
        .min(1)
        .max(10000)
        .optional()
        .describe("Gesture duration in ms (400-10000 when longPress is true, else 1-10000)."),
      fallbackToGesture: z
        .boolean()
        .optional()
        .describe("Fall back to coordinate gesture tap if ACTION_CLICK/LONG_CLICK fails (default true)."),
    },
  ),
  ui(
    "type",
    "Queue full Unicode text entry, append, or clear on an editable node via ACTION_SET_TEXT (defaults to the focused editable field).",
    {
      ...uiSnapshotRef,
      ...uiTypeSelector,
      index: uiIndex,
      text: codePointRange(0, 4000)
        .optional()
        .describe("Text to set or append (required for replace/append; omit for clear)."),
      mode: z
        .enum(["replace", "append", "clear"])
        .optional()
        .describe("Update mode: replace (default), append, or clear."),
      submit: z
        .boolean()
        .optional()
        .describe("Send ACTION_IME_ENTER after updating text (Android 11+)."),
    },
  ),
  ui(
    "scroll",
    "Queue a directional scroll on a container or screen, optionally looping until a target node appears.",
    {
      direction: z
        .enum(["up", "down", "left", "right"])
        .describe("Content direction to reveal: down, up, right, or left."),
      ...uiSnapshotRef,
      steps: z
        .number()
        .int()
        .min(1)
        .max(20)
        .optional()
        .describe("Scroll attempts (1-20; default 1, or 10 when find* is set)."),
      durationMs: z
        .number()
        .int()
        .min(100)
        .max(2000)
        .optional()
        .describe("Swipe duration in ms when falling back to gesture (default 300)."),
      settleMs: z
        .number()
        .int()
        .min(100)
        .max(2000)
        .optional()
        .describe("Wait after each scroll step in ms (default 400)."),
      timeoutMs: z
        .number()
        .int()
        .min(1000)
        .max(30000)
        .optional()
        .describe("Total on-device scroll time limit in ms (1000-30000, default 15000)."),
      findTextContains: codePointRange(1, 512)
        .optional()
        .describe("Stop when a visible node's text contains this substring (case-insensitive)."),
      findDescriptionContains: codePointRange(1, 512)
        .optional()
        .describe("Stop when a visible node's contentDescription contains this substring."),
      findResourceId: z
        .string()
        .min(1)
        .max(256)
        .optional()
        .describe("Stop when a visible node matches this resourceId or :id/ suffix."),
    },
  ),
  ui(
    "gesture",
    "Queue an arbitrary single- or multi-touch gesture (taps, swipes, drags, curves, pinch/zoom).",
    {
      strokes: z
        .array(uiStroke)
        .min(1)
        .max(10)
        .describe("JSON array of 1-10 strokes ({points:[{x,y}], startTimeMs?, durationMs})."),
    },
  ),
  ui(
    "global",
    "Queue an Android global navigation action via AccessibilityService.performGlobalAction (or wake a sleeping display via the privileged broker).",
    {
      action: z
        .enum([
          "back",
          "home",
          "recents",
          "notifications",
          "quick_settings",
          "power_dialog",
          "lock_screen",
          "dismiss_notification_shade",
          "toggle_split_screen",
          "wake",
        ])
        .describe("Global action name (lock_screen requires API 28+; dismiss_notification_shade API 31+; wake wakes a sleeping display when privileged access is active or succeeds immediately if already awake)."),
    },
  ),
  ui(
    "wait",
    "Queue a poll waiting for a selector to appear/disappear or for UI accessibility events to settle.",
    {
      state: z
        .enum(["present", "gone", "idle"])
        .optional()
        .describe("Condition to wait for: present (default), gone, or idle."),
      ...uiSelector,
      timeoutMs: z
        .number()
        .int()
        .min(100)
        .max(30000)
        .optional()
        .describe("Max wait time in ms (100-30000, default 5000)."),
      pollIntervalMs: z
        .number()
        .int()
        .min(100)
        .max(2000)
        .optional()
        .describe("Poll interval in ms for present/gone (100-2000, default 250)."),
      quietPeriodMs: z
        .number()
        .int()
        .min(100)
        .max(5000)
        .optional()
        .describe("Required quiet window in ms for state=idle (100-5000, default 500)."),
    },
  ),
  define({
    path: ["ui", "screenshot"],
    tool: "ui_screenshot",
    description:
      "Queue a headless single-frame screenshot (Android 11+, downscaled WebP/JPEG within the 128 KiB result budget). Without waitMs/out, returns the queued command id; with waitMs, polls and returns metadata plus inline base64 data (MCP ImageContent); with out, polls (default 15000 ms) and writes decoded bytes to a new file without overwriting.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      format: z
        .enum(["webp", "jpeg"])
        .optional()
        .describe("Image format: webp (default) or jpeg."),
      maxDimension: z
        .number()
        .int()
        .min(160)
        .max(2048)
        .optional()
        .describe("Longest image side in pixels (160-2048, default 1024)."),
      quality: z
        .number()
        .int()
        .min(10)
        .max(95)
        .optional()
        .describe("Initial encoder quality (10-95, default 70)."),
      maxBytes: z
        .number()
        .int()
        .min(4096)
        .max(90000)
        .optional()
        .describe("Raw encoded image byte cap (4096-90000, default 72000)."),
      waitMs: uiWaitMs.describe(
        "Poll up to this many ms for the phone to finish (default 15000 when out is set).",
      ),
      out: z
        .string()
        .min(1)
        .optional()
        .describe(
          "New file for decoded image bytes on the machine running simp or simp-mcp. Never overwrites an existing file.",
        ),
      idempotencyKey,
    }),
    async run({ client }, { deviceId, idempotencyKey, waitMs, out, ...params }) {
      const targetPath = out === undefined ? undefined : resolve(out);
      if (targetPath !== undefined) {
        const parent = dirname(targetPath);
        const parentIsDir = await stat(parent).then(
          (s) => s.isDirectory(),
          () => false,
        );
        if (!parentIsDir) {
          throw new Error(
            `cannot write ${targetPath}: parent directory does not exist`,
          );
        }
        const exists = await lstat(targetPath).then(() => true, () => false);
        if (exists) throw new Error(`cannot write ${targetPath}: file already exists`);
      }
      const queued = (await client.request(
        "POST",
        route("devices", deviceId, "commands"),
        {
          body: {
            type: "ui.screenshot",
            params,
            idempotencyKey,
            ...ttlForWaitMs(
              waitMs,
              targetPath !== undefined ? 15_000 : undefined,
            ),
          },
        },
      )) as Record<string, any>;
      if (targetPath === undefined && waitMs === undefined) {
        return { commandId: queued.id, status: queued.status };
      }
      const budgetMs = waitMs ?? 15000;
      const record =
        queued.status !== "pending"
          ? queued
          : await pollCommand(client, deviceId, queued.id, budgetMs);
      if (targetPath === undefined) {
        return formatPolledCommand(record);
      }
      if (record.status === "pending") {
        throw new Error(
          `screenshot command ${queued.id} is still pending after ${budgetMs} ms; read it later with command_result`,
        );
      }
      if (record.status !== "succeeded") {
        throw new Error(
          `screenshot command ${queued.id} ${record.status}${record.error ? `: ${record.error}` : ""}`,
        );
      }
      const res = record.result;
      if (!res || typeof res !== "object" || typeof res.data !== "string" || !res.data.length) {
        throw new Error(`screenshot command ${queued.id} returned no image data`);
      }
      const { data, ...metadata } = res as Record<string, unknown>;
      await writeFile(targetPath, Buffer.from(String(data), "base64"), {
        flag: "wx",
      }).catch((error: Error) => {
        throw new Error(`cannot write ${targetPath}: ${error.message}`);
      });
      return {
        commandId: record.id,
        type: record.type,
        status: record.status,
        result: { ...metadata, path: targetPath },
        ...(record.finishedAt !== undefined ? { finishedAt: record.finishedAt } : {}),
      };
    },
  }),
  ui(
    "service",
    "Dynamically toggle SimpAccessibilityService off (stealth mode for anti-accessibility apps) or back on when local UI automation consent is enabled and WRITE_SECURE_SETTINGS or the privileged broker is available.",
    {
      enabled: z
        .boolean()
        .describe(
          "Set false to disable SimpAccessibilityService (stealth mode), or true to re-enable it.",
        ),
    },
  ),

  define({
    path: ["screen", "start"],
    tool: "screen_start",
    description:
      "Queue a live H.264/H.265 screen capture + input session on the phone (scrcpy-server-v3.3.3 over /devices/{id}/screen/{sessionId}). Auto-generates sessionId when omitted. With waitMs, polls and returns the command outcome.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      sessionId: z
        .string()
        .regex(/^[A-Za-z0-9_-]{8,64}$/)
        .optional()
        .describe(
          "Screen session id (8-64 chars of A-Z, a-z, 0-9, _, -). Auto-generated if omitted.",
        ),
      codec: z
        .enum(["h264", "h265"])
        .optional()
        .describe("Video codec: h264 (default) or h265."),
      maxSize: z
        .number()
        .int()
        .min(240)
        .max(4096)
        .optional()
        .describe("Longest encoded video dimension in pixels (240-4096, default 1280)."),
      maxFps: z
        .number()
        .int()
        .min(1)
        .max(120)
        .optional()
        .describe("Maximum frame rate (1-120, default 30)."),
      bitRate: z
        .number()
        .int()
        .min(100000)
        .max(50000000)
        .optional()
        .describe("Target video bitrate in bps (100000-50000000, default 4000000)."),
      control: z
        .boolean()
        .optional()
        .describe("Enable touch/key/text control channel (default true)."),
      wake: z
        .boolean()
        .optional()
        .describe("Wake sleeping display when starting session (default true)."),
      waitMs: uiWaitMs,
      idempotencyKey: idempotencyKey.optional(),
    }),
    async run({ client }, input) {
      const {
        deviceId,
        sessionId: givenSessionId,
        idempotencyKey: givenKey,
        waitMs,
        ...rest
      } = input;
      const sessionId = givenSessionId ?? crypto.randomUUID();
      const key = givenKey ?? `screen.start:${sessionId}`;
      const queued = (await client.request(
        "POST",
        route("devices", deviceId, "commands"),
        {
          body: {
            type: "screen.start",
            params: { sessionId, ...rest },
            idempotencyKey: key,
            ...ttlForWaitMs(waitMs),
          },
        },
      )) as Record<string, any>;
      if (waitMs === undefined) {
        return { commandId: queued.id, status: queued.status, sessionId };
      }
      const record =
        queued.status !== "pending"
          ? queued
          : await pollCommand(client, deviceId, queued.id, waitMs);
      return { ...formatPolledCommand(record), sessionId };
    },
  }),
  define({
    path: ["screen", "stop"],
    tool: "screen_stop",
    description:
      "Queue teardown of an active live screen session on the phone. With waitMs, polls and returns the command outcome.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      sessionId: z
        .string()
        .regex(/^[A-Za-z0-9_-]{8,64}$/)
        .describe("Screen session id to stop."),
      waitMs: uiWaitMs,
      idempotencyKey: idempotencyKey.optional(),
    }),
    async run({ client }, { deviceId, sessionId, waitMs, idempotencyKey: givenKey }) {
      const key = givenKey ?? crypto.randomUUID();
      const queued = (await client.request(
        "POST",
        route("devices", deviceId, "commands"),
        {
          body: {
            type: "screen.stop",
            params: { sessionId },
            idempotencyKey: key,
            ...ttlForWaitMs(waitMs),
          },
        },
      )) as Record<string, any>;
      if (waitMs === undefined) {
        return { commandId: queued.id, status: queued.status, sessionId };
      }
      const record =
        queued.status !== "pending"
          ? queued
          : await pollCommand(client, deviceId, queued.id, waitMs);
      return { ...formatPolledCommand(record), sessionId };
    },
  }),
  define({
    path: ["screen", "record"],
    tool: "screen_record",
    description:
      "Record a live Annex-B .h264/.h265 video bitstream from the phone to a new local file for durationMs (500-60000, default 5000). Connects to /devices/{id}/screen/{sessionId}, starts scrcpy-server, strips scrcpy metadata headers into pure Annex-B NAL packets, and always dispatches screen.stop on exit.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      out: z
        .string()
        .min(1)
        .describe(
          "New output file path for the Annex-B .h264/.h265 bitstream. Never overwrites an existing file or symlink.",
        ),
      durationMs: z
        .number()
        .int()
        .min(500)
        .max(60000)
        .default(5000)
        .describe("Recording duration in milliseconds (500-60000, default 5000)."),
      codec: z
        .enum(["h264", "h265"])
        .optional()
        .describe("Video codec: h264 (default) or h265."),
      maxSize: z
        .number()
        .int()
        .min(240)
        .max(4096)
        .optional()
        .describe("Longest encoded video dimension in pixels (240-4096, default 1280)."),
      maxFps: z
        .number()
        .int()
        .min(1)
        .max(120)
        .optional()
        .describe("Maximum frame rate (1-120, default 30)."),
      bitRate: z
        .number()
        .int()
        .min(100000)
        .max(50000000)
        .optional()
        .describe("Target video bitrate in bps (100000-50000000, default 4000000)."),
      wake: z
        .boolean()
        .optional()
        .describe("Wake sleeping display when starting recording (default true)."),
    }),
    async run(
      { client },
      { deviceId, out, durationMs, codec, maxSize, maxFps, bitRate, wake },
    ) {
      const targetPath = resolve(out);
      const parent = dirname(targetPath);
      const parentIsDir = await stat(parent).then(
        (s) => s.isDirectory(),
        () => false,
      );
      if (!parentIsDir) {
        throw new Error(
          `cannot write ${targetPath}: parent directory does not exist`,
        );
      }
      const exists = await lstat(targetPath).then(
        () => true,
        () => false,
      );
      if (exists) {
        throw new Error(`cannot write ${targetPath}: file already exists`);
      }

      const sessionId = crypto.randomUUID();
      let ws: WebSocket | undefined;
      let screenClient: ReturnType<typeof createScreenClient> | undefined;
      let closeInfo: { code?: number; reason?: string } | undefined;
      let fh: Awaited<ReturnType<typeof open>> | undefined;
      let stopNeeded = false;
      let completed = false;

      try {
        ws = client.openSocket(route("devices", deviceId, "screen", sessionId));
        screenClient = createScreenClient(ws, {
          control: false,
          onClose: (info) => {
            closeInfo = info;
          },
        });
        if ((ws as { readyState?: number }).readyState !== 1) {
          await new Promise<void>((resolveOpen, rejectOpen) => {
            const timer = setTimeout(() => {
              cleanupListeners();
              rejectOpen(new Error("timed out connecting screen WebSocket"));
            }, 10_000);
            const onOpen = () => {
              cleanupListeners();
              resolveOpen();
            };
            const onFail = (ev?: any) => {
              cleanupListeners();
              const reason =
                typeof ev?.reason === "string" && ev.reason.length
                  ? `: ${ev.reason}`
                  : "";
              rejectOpen(
                new Error(`screen WebSocket upgrade failed${reason}`),
              );
            };
            const cleanupListeners = () => {
              clearTimeout(timer);
              ws!.removeEventListener("open", onOpen);
              ws!.removeEventListener("error", onFail);
              ws!.removeEventListener("close", onFail);
            };
            ws!.addEventListener("open", onOpen);
            ws!.addEventListener("error", onFail);
            ws!.addEventListener("close", onFail);
          });
        }

        const startQueued = (await client.request(
          "POST",
          route("devices", deviceId, "commands"),
          {
            body: {
              type: "screen.start",
              params: {
                sessionId,
                control: false,
                ...(codec !== undefined ? { codec } : {}),
                ...(maxSize !== undefined ? { maxSize } : {}),
                ...(maxFps !== undefined ? { maxFps } : {}),
                ...(bitRate !== undefined ? { bitRate } : {}),
                ...(wake !== undefined ? { wake } : {}),
              },
              idempotencyKey: `screen.record.start:${sessionId}`,
              ...ttlForWaitMs(durationMs + 15_000),
            },
          },
        )) as Record<string, any>;
        stopNeeded = true;

        const formatStartFailure = (record: Record<string, any>) =>
          new Error(
            `screen.start command ${record.id ?? startQueued.id} ${record.status}${
              typeof record.error === "string" && record.error.length
                ? `: ${record.error}`
                : ""
            }`,
          );

        if (
          startQueued.status !== "pending" &&
          startQueued.status !== "succeeded"
        ) {
          throw formatStartFailure(startQueued);
        }

        const video = await new Promise<
          Awaited<typeof screenClient.video>
        >((resolveVideo, rejectVideo) => {
          let settled = false;
          let pollTimer: ReturnType<typeof setTimeout> | undefined;
          const finish = (fn: () => void) => {
            if (settled) return;
            settled = true;
            clearTimeout(startupTimer);
            if (pollTimer !== undefined) {
              clearTimeout(pollTimer);
              pollTimer = undefined;
            }
            fn();
          };
          const startupTimer = setTimeout(() => {
            finish(() =>
              rejectVideo(
                new Error(
                  `timed out waiting for device video stream on session ${sessionId}`,
                ),
              ),
            );
          }, 15_000);

          screenClient!.video.then(
            (v) => finish(() => resolveVideo(v)),
            async (err) => {
              if (!settled && startQueued.status === "pending") {
                try {
                  const latest = (await client.request(
                    "GET",
                    route("devices", deviceId, "commands", startQueued.id),
                  )) as Record<string, any>;
                  if (
                    latest.status !== "pending" &&
                    latest.status !== "succeeded"
                  ) {
                    finish(() => rejectVideo(formatStartFailure(latest)));
                    return;
                  }
                } catch {
                  // Fall back to stream closure error below.
                }
              }
              finish(() =>
                rejectVideo(
                  err instanceof Error
                    ? err
                    : new Error("screen stream closed before video metadata arrived"),
                ),
              );
            },
          );

          if (startQueued.status === "pending") {
            void (async () => {
              const delays = [40, 60, 100, 150, 250, 500];
              let attempt = 0;
              while (!settled) {
                const delayMs = delays[Math.min(attempt, delays.length - 1)]!;
                attempt++;
                await new Promise<void>((resolveWait) => {
                  pollTimer = setTimeout(() => {
                    pollTimer = undefined;
                    resolveWait();
                  }, delayMs);
                });
                if (settled) return;
                let record: Record<string, any>;
                try {
                  record = (await client.request(
                    "GET",
                    route("devices", deviceId, "commands", startQueued.id),
                  )) as Record<string, any>;
                } catch (err) {
                  if (
                    !settled &&
                    err instanceof SimpError &&
                    err.status >= 400 &&
                    err.status < 500
                  ) {
                    finish(() => rejectVideo(err));
                    return;
                  }
                  continue;
                }
                if (settled) return;
                if (record.status === "pending") continue;
                if (record.status === "succeeded") return;
                finish(() => rejectVideo(formatStartFailure(record)));
                return;
              }
            })();
          }
        });

        fh = await open(targetPath, "wx").catch((error: Error) => {
          throw new Error(`cannot write ${targetPath}: ${error.message}`);
        });

        let frames = 0;
        let keyframes = 0;
        let bytesWritten = 0;
        const reader = video.packets.getReader();
        let timedOut = false;
        const recordTimer = setTimeout(() => {
          timedOut = true;
          void reader.cancel().catch(() => {});
        }, durationMs);

        try {
          while (true) {
            const { done, value } = await reader.read();
            if (done) break;
            if (value.data.byteLength > 0) {
              await fh.write(value.data);
              bytesWritten += value.data.byteLength;
            }
            if (value.type === "data") {
              frames++;
              if (value.keyframe) keyframes++;
            }
          }
        } catch (readErr) {
          if (!timedOut) throw readErr;
        } finally {
          clearTimeout(recordTimer);
          await reader.cancel().catch(() => {});
        }

        if (
          !timedOut &&
          closeInfo !== undefined &&
          ((closeInfo.code !== undefined && closeInfo.code !== 1000) ||
            closeInfo.reason === "Screen session failed")
        ) {
          throw new Error(
            closeInfo.reason === "Screen session failed"
              ? `screen session ${sessionId} failed on device`
              : `screen WebSocket closed abnormally (code ${closeInfo.code}${
                  closeInfo.reason ? `: ${closeInfo.reason}` : ""
                })`,
          );
        }

        if (frames === 0 || bytesWritten === 0) {
          throw new Error(
            `screen recording on session ${sessionId} ended without any video frames`,
          );
        }

        const endedEarly = !timedOut;
        completed = true;
        return {
          sessionId,
          codec: video.codec,
          width: video.width,
          height: video.height,
          frames,
          keyframes,
          bytesWritten,
          endedEarly,
          outPath: targetPath,
        };
      } finally {
        if (fh) {
          const handle = fh;
          fh = undefined;
          await handle.close().catch(() => {});
          if (!completed) {
            await unlink(targetPath).catch(() => {});
          }
        }
        screenClient?.close(1000, "Recording complete");
        if (stopNeeded) {
          await client
            .request("POST", route("devices", deviceId, "commands"), {
              body: {
                type: "screen.stop",
                params: { sessionId },
                idempotencyKey: `screen.record.stop:${sessionId}`,
              },
            })
            .catch(() => {});
        }
      }
    },
  }),

  dataCommand(
    "contacts",
    "list",
    "Queue a ContactsContract query on the phone.",
    {
      query: noNulCodePointRange(1, 200)
        .optional()
        .describe("Case-insensitive search across display name, email, organization, or note."),
      phone: noNulCodePointRange(1, 64)
        .optional()
        .describe("Filter by phone number."),
      limit: z
        .number()
        .int()
        .min(1)
        .max(200)
        .optional()
        .describe("Maximum contacts to return (1-200, default 50)."),
      offset: z
        .number()
        .int()
        .min(0)
        .max(10000)
        .optional()
        .describe("Pagination offset (0-10000, default 0)."),
    },
  ),
  dataCommand(
    "contacts",
    "upsert",
    "Queue creation of a new contact or update of an existing contact by lookupKey on the phone.",
    {
      lookupKey: singleLineNonBlankRange(1, 256)
        .optional()
        .describe("Existing contact lookupKey to update; omit to create a new contact."),
      displayName: noNulCodePointRange(1, 200)
        .refine((v) => v.trim().length > 0, "displayName must not be blank")
        .describe("Contact display name."),
      phones: z
        .array(contactPhone)
        .max(20)
        .optional()
        .describe("JSON array of up to 20 phone entries ({number, type?, label?})."),
      emails: z
        .array(contactEmail)
        .max(20)
        .optional()
        .describe("JSON array of up to 20 email entries ({address, type?, label?})."),
      organization: contactOrganization
        .optional()
        .describe("JSON object {company?, title?}."),
      note: noNulCodePointRange(0, 2000)
        .optional()
        .describe("Contact note (0-2000 characters)."),
    },
  ),
  dataCommand(
    "contacts",
    "delete",
    "Queue deletion of a contact by lookupKey on the phone.",
    {
      lookupKey: singleLineNonBlankRange(1, 256).describe(
        "Contact lookupKey from contacts_list or contacts_upsert.",
      ),
    },
  ),

  dataCommand(
    "clipboard",
    "get",
    "Queue a read of the phone's primary clipboard text.",
    {},
  ),
  dataCommand(
    "clipboard",
    "set",
    "Queue updating the phone's primary plain-text clipboard.",
    {
      text: noNulCodePointRange(0, 32000).describe(
        "Plain text to place on the clipboard (0-32000 Unicode characters).",
      ),
    },
  ),

  dataCommand(
    "files",
    "list",
    "Queue a directory listing on the phone.",
    {
      path: dataAbsolutePath.describe("Absolute directory path on the phone (e.g. /sdcard/Download)."),
      limit: z
        .number()
        .int()
        .min(1)
        .max(500)
        .optional()
        .describe("Maximum entries to return (1-500, default 200)."),
      offset: z
        .number()
        .int()
        .min(0)
        .max(50000)
        .optional()
        .describe("Pagination offset (0-50000, default 0)."),
    },
  ),
  dataCommand(
    "files",
    "stat",
    "Queue a metadata check for a file, directory, or symlink on the phone.",
    {
      path: dataAbsolutePath.describe("Absolute path on the phone."),
    },
  ),
  dataCommand(
    "files",
    "mkdir",
    "Queue directory creation on the phone.",
    {
      path: dataAbsolutePath.describe("Absolute directory path to create on the phone."),
      parents: z
        .boolean()
        .optional()
        .describe("Create missing parent directories (default true)."),
    },
  ),
  dataCommand(
    "files",
    "delete",
    "Queue deletion of a file, symlink, or directory on the phone. Protected top-level roots are rejected.",
    {
      path: dataAbsolutePath.describe("Absolute path to delete on the phone."),
      recursive: z
        .boolean()
        .optional()
        .describe("Recursively delete directory contents (default false; top-level roots are rejected)."),
    },
  ),
  define({
    path: ["files", "pull"],
    tool: "files_pull",
    description:
      "Stream a regular file from the phone to a new local file over /devices/{id}/streams/{streamId} without buffering in memory. Verifies byte count and SHA-256 against the phone's command result and unlinks --out on truncation or failure.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      path: dataAbsolutePath.describe("Absolute source file path on the phone."),
      out: z
        .string()
        .min(1)
        .describe(
          "New local destination file path. Never overwrites an existing file or symlink.",
        ),
      waitMs: dataWaitMs.describe(
        "Maximum wait time in ms for stream completion and command result (default 60000).",
      ),
      idempotencyKey: idempotencyKey.optional(),
    }),
    async run(
      { client },
      { deviceId, path: remotePath, out, waitMs, idempotencyKey: givenKey },
    ) {
      const targetPath = resolve(out);
      const parent = dirname(targetPath);
      const parentIsDir = await stat(parent).then(
        (s) => s.isDirectory(),
        () => false,
      );
      if (!parentIsDir) {
        throw new Error(
          `cannot write ${targetPath}: parent directory does not exist`,
        );
      }
      const exists = await lstat(targetPath).then(
        () => true,
        () => false,
      );
      if (exists) {
        throw new Error(`cannot write ${targetPath}: file already exists`);
      }

      const streamId = deriveStreamId("data.files.pull", givenKey);
      const key = givenKey ?? `data.files.pull:${streamId}`;
      const budgetMs = waitMs ?? 60_000;
      const deadline = Date.now() + budgetMs;
      const ac = new AbortController();
      let stopPolling = false;
      let pollWake: (() => void) | undefined;
      let fh: Awaited<ReturnType<typeof open>> | undefined;
      let fhClosed = false;
      let fileCreated = false;
      let completed = false;
      let commandRecord: Record<string, any> | undefined;
      let commandWatcher: Promise<Record<string, any>> | undefined;
      let deadlineTimer: ReturnType<typeof setTimeout> | undefined;

      try {
        const queued = (await client.request(
          "POST",
          route("devices", deviceId, "commands"),
          {
            body: {
              type: "data.files.pull",
              params: { path: remotePath, streamId },
              idempotencyKey: key,
              ...ttlForWaitMs(waitMs, 60_000),
            },
          },
        )) as Record<string, any>;
        commandRecord = queued;

        if (queued.status === "succeeded") {
          throw new Error(
            `data.files.pull command ${queued.id} already succeeded for --idempotency-key "${key}" and its ephemeral stream bytes were already consumed; pass a new --idempotency-key (or omit --idempotency-key) to pull the file again`,
          );
        }
        if (queued.status !== "pending") {
          throw formatCommandFailure("data.files.pull", queued);
        }

        deadlineTimer = setTimeout(() => {
          deadlineTimer = undefined;
          if (!ac.signal.aborted) {
            ac.abort(
              new Error(
                `data.files.pull command ${queued.id} timed out after ${budgetMs} ms`,
              ),
            );
          }
          pollWake?.();
        }, budgetMs);

        commandWatcher = (async () => {
          if (commandRecord!.status !== "pending") return commandRecord!;
          const delays = [25, 50, 100, 150, 250, 500];
          let attempt = 0;
          while (!stopPolling) {
            const remaining = deadline - Date.now();
            if (remaining <= 0) {
              if (!ac.signal.aborted) {
                ac.abort(
                  new Error(
                    `data.files.pull command ${queued.id} timed out after ${budgetMs} ms`,
                  ),
                );
              }
              return commandRecord!;
            }
            const delayMs = Math.min(
              delays[Math.min(attempt, delays.length - 1)]!,
              remaining,
            );
            attempt++;
            await new Promise<void>((resolveSleep) => {
              const t = setTimeout(() => {
                pollWake = undefined;
                resolveSleep();
              }, delayMs);
              pollWake = () => {
                clearTimeout(t);
                pollWake = undefined;
                resolveSleep();
              };
            });
            if (stopPolling) return commandRecord!;
            try {
              const latest = (await client.request(
                "GET",
                route("devices", deviceId, "commands", queued.id),
                { signal: ac.signal },
              )) as Record<string, any>;
              commandRecord = latest;
              if (latest.status === "pending") continue;
              if (latest.status !== "succeeded" && !ac.signal.aborted) {
                ac.abort(formatCommandFailure("data.files.pull", latest));
              }
              return latest;
            } catch (err) {
              if (
                err instanceof SimpError &&
                err.status >= 400 &&
                err.status < 500
              ) {
                if (!ac.signal.aborted) ac.abort(err);
                throw err;
              }
            }
          }
          return commandRecord!;
        })();

        const stream = await client.getStream(
          route("devices", deviceId, "streams", streamId),
          { signal: ac.signal },
        );

        fh = await open(targetPath, "wx").catch((error: Error) => {
          throw new Error(`cannot write ${targetPath}: ${error.message}`);
        });
        fileCreated = true;

        const hasher = createHash("sha256");
        let bytesWritten = 0;
        const reader = stream.getReader();
        try {
          while (true) {
            const { done, value } = await reader.read();
            if (done) break;
            if (ac.signal.aborted) {
              throw ac.signal.reason instanceof Error
                ? ac.signal.reason
                : new Error("Download stream aborted");
            }
            if (value.byteLength > 0) {
              await fh.write(value);
              hasher.update(value);
              bytesWritten += value.byteLength;
            }
          }
        } catch (readErr) {
          await reader.cancel().catch(() => {});
          if (ac.signal.aborted && ac.signal.reason instanceof Error) {
            throw ac.signal.reason;
          }
          throw readErr;
        } finally {
          try {
            reader.releaseLock();
          } catch {
            // Ignore lock release errors.
          }
        }

        if (ac.signal.aborted) {
          throw ac.signal.reason instanceof Error
            ? ac.signal.reason
            : new Error("Download stream aborted");
        }

        await fh.close();
        fhClosed = true;
        const sha256 = hasher.digest("hex");

        pollWake?.();
        let finalRecord = await commandWatcher;
        if (finalRecord.status === "pending") {
          finalRecord = (await client.request(
            "GET",
            route("devices", deviceId, "commands", queued.id),
            { signal: ac.signal },
          )) as Record<string, any>;
        }
        if (finalRecord.status === "pending") {
          throw new Error(
            `data.files.pull command ${queued.id} is still pending after ${budgetMs} ms`,
          );
        }
        if (finalRecord.status !== "succeeded") {
          throw formatCommandFailure("data.files.pull", finalRecord);
        }

        const res =
          finalRecord.result && typeof finalRecord.result === "object"
            ? (finalRecord.result as Record<string, unknown>)
            : undefined;
        const reportedSize = res?.size;
        if (
          typeof reportedSize !== "number" ||
          !Number.isSafeInteger(reportedSize) ||
          reportedSize < 0
        ) {
          throw new Error(
            "files pull integrity check failed: phone command result is missing valid integer size",
          );
        }
        if (reportedSize !== bytesWritten) {
          throw new Error(
            `files pull byte count mismatch: phone reported ${reportedSize} bytes, received ${bytesWritten} bytes`,
          );
        }
        const reportedSha = res?.sha256;
        if (
          typeof reportedSha !== "string" ||
          !/^[0-9a-fA-F]{64}$/.test(reportedSha)
        ) {
          throw new Error(
            "files pull integrity check failed: phone command result is missing valid 64-hex sha256",
          );
        }
        if (reportedSha.toLowerCase() !== sha256) {
          throw new Error(
            `files pull SHA-256 mismatch: phone reported ${reportedSha}, received ${sha256}`,
          );
        }

        completed = true;
        return {
          commandId: finalRecord.id,
          type: "data.files.pull",
          status: "succeeded",
          streamId,
          path: remotePath,
          outPath: targetPath,
          bytes: bytesWritten,
          sha256,
          ...(finalRecord.finishedAt !== undefined
            ? { finishedAt: finalRecord.finishedAt }
            : {}),
        };
      } finally {
        if (deadlineTimer !== undefined) {
          clearTimeout(deadlineTimer);
          deadlineTimer = undefined;
        }
        stopPolling = true;
        pollWake?.();
        if (!ac.signal.aborted) ac.abort();
        await commandWatcher?.catch(() => {});
        if (fh && !fhClosed) {
          fhClosed = true;
          await fh.close().catch(() => {});
        }
        if (fileCreated && !completed) {
          await unlink(targetPath).catch(() => {});
        }
      }
    },
  }),
  define({
    path: ["files", "push"],
    tool: "files_push",
    description:
      "Stream a local regular file (up to 512 MiB) to a destination path on the phone over /devices/{id}/streams/{streamId} concurrently with data.files.push. Fast-aborts the upload if the phone rejects the command.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      in: z
        .string()
        .min(1)
        .describe("Local regular file path to upload."),
      path: dataAbsolutePath.describe("Absolute destination file path on the phone."),
      mode: z
        .enum(["overwrite", "append", "create_new"])
        .optional()
        .describe("Write mode: overwrite (default), append, or create_new."),
      parents: z
        .boolean()
        .optional()
        .describe("Create missing parent directories on the phone (default true)."),
      waitMs: dataWaitMs.describe(
        "Maximum wait time in ms for upload and phone write completion (default 60000).",
      ),
      idempotencyKey: idempotencyKey.optional(),
    }),
    async run(
      { client },
      {
        deviceId,
        in: localFilePath,
        path: remotePath,
        mode,
        parents,
        waitMs,
        idempotencyKey: givenKey,
      },
    ) {
      return streamFileToDevice({
        client,
        deviceId,
        localFilePath,
        requireNonEmpty: false,
        label: "push",
        commandType: "data.files.push",
        buildParams: (streamId) => ({
          path: remotePath,
          streamId,
          ...(mode !== undefined ? { mode } : {}),
          ...(parents !== undefined ? { parents } : {}),
        }),
        waitMs,
        idempotencyKey: givenKey,
      });
    },
  }),

  dataCommand(
    "apps",
    "list",
    "Queue a listing of installed Android packages on the phone.",
    {
      includeSystem: z
        .boolean()
        .optional()
        .describe("Include system packages (default false)."),
      query: noNulCodePointRange(1, 200)
        .optional()
        .describe("Case-insensitive filter on package name or app label."),
      limit: z
        .number()
        .int()
        .min(1)
        .max(500)
        .optional()
        .describe("Maximum apps to return (1-500, default 200)."),
      offset: z
        .number()
        .int()
        .min(0)
        .max(10000)
        .optional()
        .describe("Pagination offset (0-10000, default 0)."),
    },
  ),
  dataCommand(
    "apps",
    "launch",
    "Queue launching an installed application's default launcher activity on the phone.",
    {
      packageName: dataPackageName.describe(
        "Android package name to launch (e.g. com.android.settings).",
      ),
    },
  ),
  define({
    path: ["apps", "install"],
    tool: "apps_install",
    description:
      "Stream a local .apk file (up to 512 MiB) directly into an Android PackageInstaller session on the phone over /devices/{id}/streams/{streamId} under uid 2000. Fast-aborts the upload if the phone rejects data.apps.install.",
    positional: ["deviceId"],
    input: z.object({
      deviceId,
      apk: z
        .string()
        .min(1)
        .describe("Local .apk regular file path to stream and install."),
      allowDowngrade: z
        .boolean()
        .optional()
        .describe("Allow version downgrade when supported (default false)."),
      grantRuntimePermissions: z
        .boolean()
        .optional()
        .describe("Grant all declared runtime permissions at install time (default false)."),
      waitMs: dataWaitMs.describe(
        "Maximum wait time in ms for APK stream and PackageInstaller commit (default 60000).",
      ),
      idempotencyKey: idempotencyKey.optional(),
    }),
    async run(
      { client },
      {
        deviceId,
        apk,
        allowDowngrade,
        grantRuntimePermissions,
        waitMs,
        idempotencyKey: givenKey,
      },
    ) {
      return streamFileToDevice({
        client,
        deviceId,
        localFilePath: apk,
        requireNonEmpty: true,
        label: "install",
        commandType: "data.apps.install",
        buildParams: (streamId) => ({
          streamId,
          ...(allowDowngrade !== undefined ? { allowDowngrade } : {}),
          ...(grantRuntimePermissions !== undefined
            ? { grantRuntimePermissions }
            : {}),
        }),
        waitMs,
        idempotencyKey: givenKey,
      });
    },
  }),
  dataCommand(
    "apps",
    "uninstall",
    "Queue uninstallation of an application package on the phone under uid 2000 (SIMP's own package is always rejected).",
    {
      packageName: dataPackageName.describe(
        "Android package name to uninstall.",
      ),
      keepData: z
        .boolean()
        .optional()
        .describe("Preserve application data and cache directories (default false)."),
    },
  ),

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
        .min(1)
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
      signingSecret: z.string().min(1).optional(),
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
