import type {
  DeviceStore,
  NewSms,
  ReceiveInboundSmsInput,
  ReceiveInboundSmsResult,
  SmsBatchUpdate,
  SmsStore,
  SmsUpdate,
  TransitionSmsStatusInput,
  TransitionSmsStatusResult,
} from "./abstractions.js";
import type {
  Device,
  Media,
  MmsAttachment,
  MmsAttachmentInput,
  Paginated,
  Sms,
  SmsBatch,
} from "./domain.js";
import {
  badRequest,
  HttpError,
  IndeterminateDispatchError,
  notFound,
} from "./errors.js";
import { decodeAttachments, parseSubject, type DecodedAttachment } from "./mms.js";
import {
  canonicalId,
  getRecipientsPreview,
  hasInvalidText,
  isUuid,
  MAX_SIM_NUMBER,
  normalizeRecipients,
  parseSimNumber,
  validateJsonValue,
} from "./utils.js";
import {
  getDispatchStorageError,
  type SmsTransport,
  type FcmSendResponse,
} from "./fcm.js";

export interface SendSMSInput {
  deviceId: string;
  message?: string;
  recipients?: string[];
  simNumber?: number;
  /** MMS subject; only valid with `attachments`. */
  subject?: string;
  /** Sends one MMS per recipient. Needs a transport with `supportsMms`. */
  attachments?: MmsAttachmentInput[];
  /** Host metadata stored on each message with `simNumber`, to match status reports. */
  metadata?: Record<string, unknown>;
  /** Legacy fields kept for older clients. */
  smsBody?: string;
  receivers?: string[];
}

export interface SendBulkSMSInput {
  deviceId: string;
  messageTemplate?: string;
  messages: Array<{
    message?: string;
    recipients?: string[];
    simNumber?: number;
    metadata?: Record<string, unknown>;
    smsBody?: string;
    receivers?: string[];
  }>;
}

export interface SendSMSResult {
  smsBatchId: string;
  smsIds: string[];
  fcm: FcmSendResponse;
}

export interface ReceiveSMSInput {
  deviceId: string;
  /** Optional client-assigned UUID for idempotent delivery retries. */
  smsId?: string;
  sender: string;
  /** Required and non-empty unless `attachments` has an item. */
  message?: string;
  subject?: string | null;
  attachments?: MmsAttachmentInput[] | null;
  /** A Date, or an ISO-8601 string as sent over HTTP. */
  receivedAt?: Date | string;
  receivedAtInMillis?: number;
}

export interface UpdateSMSStatusInput {
  deviceId: string;
  smsId: string;
  smsBatchId?: string;
  status: string;
  sentAtInMillis?: number;
  deliveredAtInMillis?: number;
  failedAtInMillis?: number;
  errorCode?: string;
  errorMessage?: string;
  /** Internal reconciliation guard: transition only if the SMS is still `pending`. */
  onlyFromPending?: boolean;
}

export interface MessagesOptions {
  type?: "sent" | "received" | "all";
  page?: number;
  limit?: number;
}

const FCM_DATA_KEY = "smsData";
type ValidSmsStatus = "pending" | "sent" | "delivered" | "failed";
const VALID_SMS_STATUSES = new Set<string>(["pending", "sent", "delivered", "failed"]);
const STATUS_RANK: Record<string, number> = { pending: 0, sent: 1, delivered: 2, failed: 2 };
const TERMINAL_STATUSES = new Set(["delivered", "failed"]);

const deviceStatusLocks = new Map<string, Promise<void>>();
const activeDispatchesByDevice = new Map<string, number>();
const activeDispatchSmsIds = new Set<string>();

export function hasActiveSmsDispatch(deviceId: string): boolean {
  if (!isUuid(deviceId)) return false;
  return (activeDispatchesByDevice.get(canonicalId(deviceId)) ?? 0) > 0;
}

export function isSmsDispatchInFlight(smsId: string): boolean {
  if (!isUuid(smsId)) return false;
  return activeDispatchSmsIds.has(canonicalId(smsId));
}

async function withDeviceStatusLock<T>(
  deviceId: string,
  fn: () => Promise<T>,
): Promise<T> {
  const prev = deviceStatusLocks.get(deviceId) ?? Promise.resolve();
  let release!: () => void;
  const gate = new Promise<void>((resolve) => {
    release = resolve;
  });
  const tail = prev.then(() => gate);
  deviceStatusLocks.set(deviceId, tail);
  await prev;
  try {
    return await fn();
  } finally {
    release();
    if (deviceStatusLocks.get(deviceId) === tail) {
      deviceStatusLocks.delete(deviceId);
    }
  }
}

async function applySmsStatusTransition(
  smsStore: SmsStore,
  input: TransitionSmsStatusInput,
): Promise<TransitionSmsStatusResult> {
  const deviceId = canonicalId(input.deviceId);
  const smsId = canonicalId(input.smsId);
  const requestedBatchId =
    input.requestedBatchId !== null ? canonicalId(input.requestedBatchId) : null;
  const normalizedInput: TransitionSmsStatusInput = {
    ...input,
    deviceId,
    smsId,
    requestedBatchId,
  };

  return withDeviceStatusLock(deviceId, async (): Promise<TransitionSmsStatusResult> => {
    if (smsStore.transitionStatus) {
      return smsStore.transitionStatus(normalizedInput);
    }

    const existing = await smsStore.getById(smsId);
    if (!existing) throw notFound("SMS not found");
    if (canonicalId(existing.deviceId) !== deviceId) {
      throw new HttpError(403, "SMS does not belong to this device");
    }

    const existingBatchId = existing.smsBatchId
      ? canonicalId(existing.smsBatchId)
      : null;
    let existingBatch: SmsBatch | null = null;
    if (requestedBatchId !== null && typeof smsStore.getBatchById === "function") {
      existingBatch = await smsStore.getBatchById(requestedBatchId);
      if (existingBatch && canonicalId(existingBatch.deviceId) !== deviceId) {
        throw new HttpError(403, "SMS batch does not belong to this device");
      }
    }
    if (existing.type === "RECEIVED" || (existing.status ?? "").toLowerCase() === "received") {
      throw badRequest("Cannot update status of a received SMS");
    }
    if (requestedBatchId !== null && (!existingBatchId || existingBatchId !== requestedBatchId)) {
      throw badRequest("smsBatchId does not match SMS batch");
    }
    const batchId = requestedBatchId ?? existingBatchId;

    // spec/data-model.md & spec/openapi.yaml: status only moves forward and a late, repeated,
    // or conflicting terminal report is acknowledged without changing it.
    const current = (existing.status ?? "").toLowerCase();
    const rank = (status: string) => STATUS_RANK[status] ?? 0;
    if (
      (normalizedInput.onlyFromPending && current !== "pending") ||
      rank(normalizedInput.status) <= rank(current) ||
      TERMINAL_STATUSES.has(current)
    ) {
      if (
        normalizedInput.status === "sent" &&
        normalizedInput.sentAt !== undefined &&
        !existing.sentAt
      ) {
        const filled = await smsStore.update(smsId, { sentAt: normalizedInput.sentAt });
        return { sms: filled ?? existing, transitioned: false };
      }
      return { sms: existing, transitioned: false };
    }

    const updated = await smsStore.update(smsId, normalizedInput.patch);
    if (!updated) throw notFound("SMS not found");

    if (batchId) {
      const batchRow =
        requestedBatchId === batchId && existingBatch
          ? existingBatch
          : typeof smsStore.getBatchById === "function"
            ? await smsStore.getBatchById(batchId)
            : null;
      const siblings =
        typeof smsStore.listForBatch === "function"
          ? await smsStore.listForBatch(batchId)
          : [];
      const rollup = computeSmsBatchRollup(siblings, batchRow?.completedAt);
      if (rollup) {
        await smsStore.updateBatch(batchId, rollup);
      }
    }

    return { sms: updated, transitioned: true };
  });
}

export function computeSmsBatchRollup(
  siblings: ReadonlyArray<Pick<Sms, "status" | "attachments">>,
  existingCompletedAt?: Date | null,
  now: Date = new Date(),
): SmsBatchUpdate | null {
  if (siblings.length === 0) return null;
  let successCount = 0;
  let failureCount = 0;
  let settledCount = 0;
  for (const s of siblings) {
    const st = (s.status ?? "").toLowerCase();
    const isMms = Array.isArray(s.attachments) && s.attachments.length > 0;
    if (st === "delivered" || (isMms && st === "sent")) {
      successCount++;
      settledCount++;
    } else if (st === "failed") {
      failureCount++;
      settledCount++;
    }
  }
  if (settledCount === siblings.length) {
    const allFailed = failureCount === siblings.length;
    return {
      status: allFailed ? "failed" : "completed",
      completedAt: existingCompletedAt ?? now,
      successCount,
      failureCount,
    };
  }
  return {
    successCount,
    failureCount,
  };
}
const MIN_TIMESTAMP_MS = -62135596800000; // 0001-01-01T00:00:00.000Z
const MAX_TIMESTAMP_MS = 253402300799999; // 9999-12-31T23:59:59.999Z
const RFC3339_RE =
  /^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?(?:Z|([+-])(\d{2}):(\d{2}))$/i;

function parseReceivedAt(value: unknown): Date {
  if (value instanceof Date) {
    const ms = value.getTime();
    if (Number.isNaN(ms) || ms < MIN_TIMESTAMP_MS || ms > MAX_TIMESTAMP_MS) {
      throw badRequest("Invalid receivedAt");
    }
    return value;
  }
  if (typeof value !== "string") {
    throw badRequest("Invalid receivedAt");
  }
  const match = RFC3339_RE.exec(value);
  if (!match) {
    throw badRequest("Invalid receivedAt");
  }
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  const hour = Number(match[4]);
  const minute = Number(match[5]);
  const second = Number(match[6]);
  const tzHour = match[9] !== undefined ? Number(match[9]) : 0;
  const tzMin = match[10] !== undefined ? Number(match[10]) : 0;
  if (
    year < 1 ||
    year > 9999 ||
    month < 1 ||
    month > 12 ||
    day < 1 ||
    day > 31 ||
    hour > 23 ||
    minute > 59 ||
    second > 59 ||
    tzHour > 23 ||
    tzMin > 59
  ) {
    throw badRequest("Invalid receivedAt");
  }
  const checkDate = new Date(0);
  checkDate.setUTCFullYear(year, month - 1, day);
  if (
    checkDate.getUTCFullYear() !== year ||
    checkDate.getUTCMonth() !== month - 1 ||
    checkDate.getUTCDate() !== day
  ) {
    throw badRequest("Invalid receivedAt");
  }
  const parsed = new Date(value.includes(" ") ? value.replace(" ", "T") : value);
  const ms = parsed.getTime();
  if (Number.isNaN(ms) || ms < MIN_TIMESTAMP_MS || ms > MAX_TIMESTAMP_MS) {
    throw badRequest("Invalid receivedAt");
  }
  return parsed;
}

function buildSmsDataPayload(args: {
  smsId: string;
  smsBatchId: string;
  message: string;
  simNumber?: number;
  recipient: string;
  subject?: string;
  attachments?: MmsAttachment[];
}): string {
  const { smsId, smsBatchId, message, simNumber, recipient, subject, attachments } = args;
  return JSON.stringify({
    smsId,
    smsBatchId,
    message,
    simNumber,
    recipients: [recipient],
    // MMS only (spec/modules/sms/README.md): metadata, never bytes.
    subject,
    attachments,
    // legacy fields kept for older Android clients:
    smsBody: message,
    receivers: [recipient],
  });
}

type MessageEntry = SendBulkSMSInput["messages"][number];
interface PreparedMessage {
  message: string;
  recipients: string[];
  simNumber?: number;
  subject?: string;
  attachments: DecodedAttachment[];
  metadata: Record<string, unknown> | null;
}

/** Validates one entry. Callers validate every entry before storing anything. */
function prepareMessage(entry: MessageEntry | SendSMSInput, label = ""): PreparedMessage {
  if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
    throw badRequest(`${label}Expected object`);
  }
  const { subject: rawSubject, attachments: rawAttachments } = entry as SendSMSInput;
  const mms = rawAttachments != null;
  if (entry.message != null && typeof entry.message !== "string") {
    throw badRequest(`${label}Invalid message`);
  }
  if (entry.smsBody != null && typeof entry.smsBody !== "string") {
    throw badRequest(`${label}Invalid message`);
  }
  // An MMS may have no text (spec/schemas/send-sms-input.json).
  const message = entry.message ?? entry.smsBody ?? "";
  if (hasInvalidText(message)) throw badRequest(`${label}Invalid message`);
  if (!message && !mms) throw badRequest(`${label}Message cannot be blank`);
  const recipients = normalizeRecipients(entry.recipients ?? entry.receivers);
  if (!recipients) throw badRequest(`${label}Invalid recipients`);
  if (recipients.some((r) => /[,;]/.test(r)))
    throw badRequest(
      `${label}Each recipient must be one phone number; list them separately instead of joining with , or ;`,
    );
  const simNumber = parseSimNumber(entry.simNumber);
  if (entry.simNumber != null && simNumber === undefined)
    throw badRequest(`${label}simNumber must be an integer from 1 to ${MAX_SIM_NUMBER}`);
  const subject = parseSubject(rawSubject, 1, label);
  if (subject !== undefined && !mms) throw badRequest(`${label}subject requires attachments`);
  const attachments = mms ? decodeAttachments(rawAttachments, 1, label) : [];
  const extra = (entry as SendSMSInput).metadata;
  if (extra != null) {
    if (typeof extra !== "object" || Array.isArray(extra))
      throw badRequest(`${label}metadata must be an object`);
    const proto = Object.getPrototypeOf(extra);
    if (proto !== Object.prototype && proto !== null)
      throw badRequest(`${label}metadata must be an object`);
    validateJsonValue(extra, `${label}metadata`);
  }
  const metadata = extra || simNumber !== undefined ? { ...extra, ...(simNumber !== undefined ? { simNumber } : {}) } : null;
  return { message, recipients, simNumber, subject, attachments, metadata };
}

async function enabledDevice(devices: DeviceStore, deviceId: string): Promise<Device> {
  if (!isUuid(deviceId)) throw badRequest("Invalid device id");
  const targetDeviceId = canonicalId(deviceId);
  const device = await devices.getById(targetDeviceId);
  if (!device || !device.enabled) {
    throw badRequest("Device does not exist or is not enabled");
  }
  return device;
}

/** Stores the batch and its messages, hands them to the transport and settles both. */
async function queueMessages(
  devices: DeviceStore,
  smsStore: SmsStore,
  fcm: SmsTransport,
  notify: (event: string, smsId: string) => Promise<void>,
  device: Device,
  batchMessage: string,
  prepared: PreparedMessage[],
): Promise<SendSMSResult> {
  const targetDeviceId = canonicalId(device.id);
  activeDispatchesByDevice.set(
    targetDeviceId,
    (activeDispatchesByDevice.get(targetDeviceId) ?? 0) + 1,
  );
  const trackedSmsIds: string[] = [];

  const trackSmsId = (rawId: string) => {
    const cid = canonicalId(rawId);
    activeDispatchSmsIds.add(cid);
    trackedSmsIds.push(cid);
  };

  let releaseStoreGuard: (() => Promise<void>) | undefined;
  try {
    releaseStoreGuard =
      typeof smsStore.acquireDispatchGuard === "function"
        ? await smsStore.acquireDispatchGuard(targetDeviceId)
        : undefined;

    // Each attachment is stored once; every recipient's message lists the same media.
    const media: MmsAttachment[][] = [];
    for (const { attachments } of prepared) {
      const saved: MmsAttachment[] = [];
      for (const attachment of attachments)
        saved.push(await smsStore.saveMedia({ deviceId: device.id, ...attachment }));
      media.push(saved);
    }

    const allRecipients = prepared.flatMap((p) => p.recipients);
    const requestedAt = new Date();
    const pendingSpecs: Array<{
      newSms: NewSms;
      message: string;
      recipient: string;
      simNumber?: number;
      subject?: string;
      attachments?: MmsAttachment[];
    }> = [];

    for (const [i, { message, recipients, simNumber, subject, metadata }] of prepared.entries()) {
      const attachments = media[i]!.length ? media[i] : undefined;
      for (const recipient of recipients) {
        pendingSpecs.push({
          newSms: {
            deviceId: device.id,
            message,
            subject: subject ?? null,
            attachments: attachments ?? null,
            type: "SENT",
            recipient,
            status: "pending",
            metadata,
            requestedAt,
          },
          message,
          recipient,
          simNumber,
          subject,
          attachments,
        });
      }
    }

    const fcmMessages: Array<{
      token: string;
      data: Record<string, string>;
      android: { priority: "high" };
    }> = [];
    const smsIds: string[] = [];
    let batch: SmsBatch;

    if (typeof smsStore.createBatchWithMessages === "function") {
      const created = await smsStore.createBatchWithMessages(
        {
          deviceId: device.id,
          message: batchMessage,
          recipientCount: allRecipients.length,
          recipientPreview: getRecipientsPreview(allRecipients),
        },
        pendingSpecs.map((spec) => spec.newSms),
      );
      batch = created.batch;
      for (let idx = 0; idx < created.messages.length; idx++) {
        const msg = created.messages[idx]!;
        const spec = pendingSpecs[idx]!;
        trackSmsId(msg.id);
        smsIds.push(msg.id);
        fcmMessages.push({
          token: device.fcmToken!,
          data: {
            [FCM_DATA_KEY]: buildSmsDataPayload({
              smsId: msg.id,
              smsBatchId: batch.id,
              message: spec.message,
              simNumber: spec.simNumber,
              recipient: spec.recipient,
              subject: spec.subject,
              attachments: spec.attachments,
            }),
          },
          android: { priority: "high" },
        });
      }
    } else {
      batch = await smsStore.createBatch({
        deviceId: device.id,
        message: batchMessage,
        recipientCount: allRecipients.length,
        recipientPreview: getRecipientsPreview(allRecipients),
      });
      try {
        for (const spec of pendingSpecs) {
          const created = await smsStore.create({
            ...spec.newSms,
            smsBatchId: batch.id,
          });
          trackSmsId(created.id);
          smsIds.push(created.id);
          fcmMessages.push({
            token: device.fcmToken!,
            data: {
              [FCM_DATA_KEY]: buildSmsDataPayload({
                smsId: created.id,
                smsBatchId: batch.id,
                message: spec.message,
                simNumber: spec.simNumber,
                recipient: spec.recipient,
                subject: spec.subject,
                attachments: spec.attachments,
              }),
            },
            android: { priority: "high" },
          });
        }
      } catch (createErr) {
        const interruptedAt = new Date();
        const errMsg =
          createErr instanceof Error && createErr.message
            ? createErr.message
            : "SMS persistence interrupted";
        let compensated = 0;
        for (const createdId of smsIds) {
          try {
            const outcome = await applySmsStatusTransition(smsStore, {
              deviceId: targetDeviceId,
              smsId: canonicalId(createdId),
              requestedBatchId: null,
              status: "failed",
              patch: {
                status: "failed",
                failedAt: interruptedAt,
                errorCode: "DISPATCH_INTERRUPTED",
                errorMessage: errMsg,
              },
            });
            if (outcome.transitioned) {
              compensated++;
              try {
                await notify("message.failed", outcome.sms.id);
              } catch {
                // Webhook fan-out errors never block persistence compensation.
              }
            }
          } catch {
            // Best-effort compensation; reconcileExpiredSms catches any survivors once DB recovers.
          }
        }
        try {
          await smsStore.updateBatch(canonicalId(batch.id), {
            ...(smsIds.length === 0 ||
            (compensated === smsIds.length && !smsStore.transitionStatus)
              ? {
                  status: "failed",
                  failureCount: smsIds.length,
                  completedAt: interruptedAt,
                }
              : {}),
            error: errMsg,
          });
        } catch {
          // Best-effort batch update before rethrowing original persistence error.
        }
        throw createErr;
      }
    }

    let fcmResponse: FcmSendResponse;
    try {
      fcmResponse = await fcm.sendEach(fcmMessages, device.id, {
        smsStore,
        brandNewSmsIds: true,
        persistedAtMs: requestedAt.getTime(),
      });
    } catch (err) {
      if (err instanceof IndeterminateDispatchError) {
        throw err;
      }
      const error = { message: (err as Error).message };
      fcmResponse = {
        successCount: 0,
        failureCount: fcmMessages.length,
        responses: fcmMessages.map(() => ({ success: false, error })),
      };
    }

    // A message that never reached the transport is failed, not pending: it
    // would otherwise look in flight forever. spec/webhooks.md: message.failed.
    const failedAt = new Date();
    let transitionedFailures = 0;
    let firstTransitionError: unknown;
    for (const [i, smsId] of smsIds.entries()) {
      const response = fcmResponse.responses[i];
      if (response?.success) continue;
      try {
        const outcome = await applySmsStatusTransition(smsStore, {
          deviceId: targetDeviceId,
          smsId: canonicalId(smsId),
          requestedBatchId: null,
          status: "failed",
          patch: {
            status: "failed",
            failedAt,
            errorCode: response?.error?.code ?? null,
            errorMessage: response?.error?.message ?? "Dispatch failed",
          },
        });
        if (outcome.transitioned) {
          transitionedFailures++;
          try {
            await notify("message.failed", outcome.sms.id);
          } catch {
            // Webhook fan-out errors never roll back SMS status transitions.
          }
        }
      } catch (transitionErr) {
        firstTransitionError ??= transitionErr;
      }
    }

    if (fcmResponse.successCount === 0) {
      try {
        await smsStore.updateBatch(canonicalId(batch.id), {
          ...(transitionedFailures === smsIds.length && !smsStore.transitionStatus
            ? {
                status: "failed",
                failureCount: smsIds.length,
                completedAt: failedAt,
              }
            : {}),
          error: fcmResponse.responses[0]?.error?.message ?? "Dispatch failed",
        });
      } catch (batchErr) {
        firstTransitionError ??= batchErr;
      }
      if (firstTransitionError !== undefined) {
        throw firstTransitionError;
      }
      const storageFault = getDispatchStorageError(fcmResponse);
      if (storageFault !== undefined) {
        throw storageFault instanceof Error
          ? storageFault
          : new Error(String(storageFault));
      }
      throw badRequest("Failed to send SMS");
    }

    try {
      await devices.incrementSentCount(targetDeviceId, fcmResponse.successCount);
    } catch {
      await new Promise<void>((resolve) => setTimeout(resolve, 20));
      try {
        await devices.incrementSentCount(targetDeviceId, fcmResponse.successCount);
      } catch {
        // An already-queued SMS send must never fail on a transient counter update drop.
      }
    }
    if (firstTransitionError !== undefined) {
      throw firstTransitionError;
    }

    return { smsBatchId: batch.id, smsIds, fcm: fcmResponse };
  } finally {
    await releaseStoreGuard?.().catch(() => {});
    for (const cid of trackedSmsIds) {
      activeDispatchSmsIds.delete(cid);
    }
    const nextCount = (activeDispatchesByDevice.get(targetDeviceId) ?? 1) - 1;
    if (nextCount <= 0) {
      activeDispatchesByDevice.delete(targetDeviceId);
    } else {
      activeDispatchesByDevice.set(targetDeviceId, nextCount);
    }
  }
}

export async function sendSMS(
  devices: DeviceStore,
  smsStore: SmsStore,
  fcm: SmsTransport,
  notify: (event: string, smsId: string) => Promise<void>,
  input: SendSMSInput,
): Promise<SendSMSResult> {
  const device = await enabledDevice(devices, input.deviceId);
  // spec/fcm.md: legacy smsData carries no attachments.
  if (input.attachments != null && !fcm.supportsMms)
    throw badRequest("MMS needs a host with the SIMP command transport");
  const prepared = prepareMessage(input);
  return queueMessages(devices, smsStore, fcm, notify, device, prepared.message, [prepared]);
}

export async function sendBulkSMS(
  devices: DeviceStore,
  smsStore: SmsStore,
  fcm: SmsTransport,
  notify: (event: string, smsId: string) => Promise<void>,
  input: SendBulkSMSInput,
): Promise<SendSMSResult> {
  const device = await enabledDevice(devices, input.deviceId);
  if (
    input.messageTemplate !== undefined &&
    (typeof input.messageTemplate !== "string" || hasInvalidText(input.messageTemplate))
  ) {
    throw badRequest("Invalid messageTemplate");
  }
  const messageTemplate = input.messageTemplate ?? "";
  if (!Array.isArray(input.messages) || input.messages.length === 0)
    throw badRequest("Invalid message list");
  // Reject the whole batch on one bad entry instead of sending the rest.
  const prepared = input.messages.map((entry, i) => {
    const label = `messages[${i}]: `;
    if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
      throw badRequest(`${label}Expected object`);
    }
    const { subject, attachments } = entry as SendSMSInput;
    // spec/data-model.md, MMS: send-bulk-sms sends SMS only.
    if (subject != null || attachments != null)
      throw badRequest(`${label}send-bulk-sms sends SMS only; send an MMS with send-sms`);
    return prepareMessage(entry, label);
  });
  return queueMessages(devices, smsStore, fcm, notify, device, messageTemplate, prepared);
}

interface UncertainInboundEntry {
  smsId: string;
  receivedAt: Date;
  expiresAt: number;
}

const MAX_UNCERTAIN_INBOUND = 2048;
const UNCERTAIN_INBOUND_TTL_MS = 120_000;
const uncertainInboundByStore = new WeakMap<
  SmsStore,
  Map<string, UncertainInboundEntry>
>();
const pendingInboundWebhookByStore = new WeakMap<SmsStore, Set<string>>();
const pendingStatusWebhookByStore = new WeakMap<
  SmsStore,
  Map<string, string>
>();

function getUncertainInboundMap(
  smsStore: SmsStore,
): Map<string, UncertainInboundEntry> {
  let map = uncertainInboundByStore.get(smsStore);
  if (!map) {
    map = new Map();
    uncertainInboundByStore.set(smsStore, map);
  }
  return map;
}

function getUncertainInbound(
  smsStore: SmsStore,
  fingerprint: string,
  now = Date.now(),
): UncertainInboundEntry | undefined {
  const map = uncertainInboundByStore.get(smsStore);
  if (!map) return undefined;
  for (const [k, entry] of map) {
    if (entry.expiresAt <= now) map.delete(k);
  }
  return map.get(fingerprint);
}

function setUncertainInbound(
  smsStore: SmsStore,
  fingerprint: string,
  entry: UncertainInboundEntry,
  now = Date.now(),
): void {
  const map = getUncertainInboundMap(smsStore);
  for (const [k, existing] of map) {
    if (existing.expiresAt <= now) map.delete(k);
  }
  map.delete(fingerprint);
  map.set(fingerprint, entry);
  while (map.size > MAX_UNCERTAIN_INBOUND) {
    const oldest = map.keys().next().value;
    if (oldest === undefined) break;
    map.delete(oldest);
  }
}

function deleteUncertainInbound(smsStore: SmsStore, fingerprint: string): void {
  uncertainInboundByStore.get(smsStore)?.delete(fingerprint);
}

function getPendingInboundWebhooks(smsStore: SmsStore): Set<string> {
  let set = pendingInboundWebhookByStore.get(smsStore);
  if (!set) {
    set = new Set();
    pendingInboundWebhookByStore.set(smsStore, set);
  }
  return set;
}

function rememberPendingInboundWebhook(smsStore: SmsStore, smsId: string): void {
  const set = getPendingInboundWebhooks(smsStore);
  const cid = canonicalId(smsId);
  set.delete(cid);
  set.add(cid);
  while (set.size > MAX_UNCERTAIN_INBOUND) {
    const oldest = set.values().next().value;
    if (oldest === undefined) break;
    set.delete(oldest);
  }
}

function getPendingStatusWebhooks(smsStore: SmsStore): Map<string, string> {
  let map = pendingStatusWebhookByStore.get(smsStore);
  if (!map) {
    map = new Map();
    pendingStatusWebhookByStore.set(smsStore, map);
  }
  return map;
}

function rememberPendingStatusWebhook(
  smsStore: SmsStore,
  key: string,
  event: string,
): void {
  const map = getPendingStatusWebhooks(smsStore);
  map.delete(key);
  map.set(key, event);
  while (map.size > MAX_UNCERTAIN_INBOUND) {
    const oldest = map.keys().next().value;
    if (oldest === undefined) break;
    map.delete(oldest);
  }
}

export interface ReceiveSMSOptions {
  useAtomicWebhooks?: boolean;
}

export async function receiveSMSWithOutcome(
  devices: DeviceStore,
  smsStore: SmsStore,
  notify: (event: string, smsId: string) => Promise<void>,
  input: ReceiveSMSInput,
  options?: ReceiveSMSOptions,
): Promise<{ sms: Sms; created: boolean }> {
  if (!isUuid(input.deviceId)) throw badRequest("Invalid device id");
  const targetDeviceId = canonicalId(input.deviceId);
  if (input.smsId !== undefined) {
    if (typeof input.smsId !== "string" || !isUuid(input.smsId)) {
      throw badRequest("Invalid smsId");
    }
  }
  const explicitSmsId = input.smsId !== undefined;
  if (
    typeof input.sender !== "string" ||
    input.sender.trim().length === 0 ||
    hasInvalidText(input.sender)
  ) {
    throw badRequest("Sender is required");
  }
  if (
    input.message != null &&
    (typeof input.message !== "string" || hasInvalidText(input.message))
  ) {
    throw badRequest("Invalid message");
  }
  // spec/schemas/receive-sms-input.json: an MMS with attachments may have no text.
  const hasAttachments = Array.isArray(input.attachments) && input.attachments.length > 0;
  if (!input.message && !hasAttachments) throw badRequest("Message is required");
  const subject = parseSubject(input.subject, 0);
  const attachments = input.attachments == null ? [] : decodeAttachments(input.attachments, 0);

  // `!= null`, not truthiness: 0 is the Unix epoch, a valid time.
  const parsedMillis = parseMillis(input.receivedAtInMillis, "receivedAtInMillis");
  const parsedReceivedAt =
    input.receivedAt != null ? parseReceivedAt(input.receivedAt) : undefined;
  const hasExplicitTimestamp =
    parsedMillis !== undefined || parsedReceivedAt !== undefined;
  const rawReceivedAt = parsedMillis ?? parsedReceivedAt ?? new Date();
  const messageText = input.message ?? "";
  const useAtomicWebhooks = Boolean(options?.useAtomicWebhooks);

  const attachmentsMeta = attachments.map((a) => ({
    contentType: a.contentType,
    name: a.name ?? null,
    size: a.data.byteLength,
  }));
  const fingerprint = JSON.stringify([
    targetDeviceId,
    input.sender,
    messageText,
    subject ?? "",
    hasExplicitTimestamp ? rawReceivedAt.toISOString() : "",
    attachmentsMeta,
  ]);

  const uncertainEntry = explicitSmsId
    ? undefined
    : getUncertainInbound(smsStore, fingerprint);
  const effectiveSmsId = explicitSmsId
    ? canonicalId(input.smsId!)
    : uncertainEntry
      ? uncertainEntry.smsId
      : crypto.randomUUID();
  const reusedUncertainId = !explicitSmsId && uncertainEntry !== undefined;
  const receivedAt =
    reusedUncertainId && !hasExplicitTimestamp
      ? uncertainEntry!.receivedAt
      : rawReceivedAt;

  const stashUncertain = (id = effectiveSmsId) => {
    if (!explicitSmsId) {
      const now = Date.now();
      setUncertainInbound(
        smsStore,
        fingerprint,
        {
          smsId: canonicalId(id),
          receivedAt,
          expiresAt: now + UNCERTAIN_INBOUND_TTL_MS,
        },
        now,
      );
    }
  };
  const clearUncertain = () => {
    if (!explicitSmsId) {
      deleteUncertainInbound(smsStore, fingerprint);
    }
  };
  const pendingWebhooks = getPendingInboundWebhooks(smsStore);
  const deliverNonAtomicWebhook = async (smsId: string) => {
    const cid = canonicalId(smsId);
    try {
      await notify("message.received", cid);
      pendingWebhooks.delete(cid);
    } catch (err) {
      rememberPendingInboundWebhook(smsStore, cid);
      stashUncertain(cid);
      throw err;
    }
  };
  const readBackExisting = async (id: string): Promise<Sms | null> => {
    if (typeof smsStore.getById !== "function") return null;
    try {
      return await smsStore.getById(id);
    } catch {
      await new Promise<void>((resolve) => setTimeout(resolve, 15));
      return await smsStore.getById(id);
    }
  };
  const assertInboundOwner = (row: Sms) => {
    if (
      canonicalId(row.deviceId) !== targetDeviceId ||
      row.type !== "RECEIVED"
    ) {
      throw new HttpError(409, "smsId already exists");
    }
  };

  const hasReceiveInbound = typeof smsStore.receiveInbound === "function";
  let verifiedDeviceId = targetDeviceId;
  if (!hasReceiveInbound || attachments.length > 0) {
    const device = await devices.getById(targetDeviceId);
    if (!device) throw notFound("Device not found");
    verifiedDeviceId = canonicalId(device.id);
  }

  if (
    attachments.length > 0 &&
    (explicitSmsId || reusedUncertainId) &&
    typeof smsStore.getById === "function"
  ) {
    const existingBeforeMedia = await smsStore.getById(effectiveSmsId);
    if (existingBeforeMedia) {
      assertInboundOwner(existingBeforeMedia);
      if (
        !useAtomicWebhooks &&
        pendingWebhooks.has(canonicalId(existingBeforeMedia.id))
      ) {
        await deliverNonAtomicWebhook(existingBeforeMedia.id);
      }
      clearUncertain();
      return { sms: existingBeforeMedia, created: false };
    }
  }

  const saved: MmsAttachment[] = [];
  for (const attachment of attachments) {
    saved.push(
      await smsStore.saveMedia({ deviceId: verifiedDeviceId, ...attachment }),
    );
  }

  if (hasReceiveInbound) {
    const inboundInput: ReceiveInboundSmsInput = {
      id: effectiveSmsId,
      explicitSmsId,
      deduplicateByTimestamp: hasExplicitTimestamp,
      deviceId: targetDeviceId,
      sender: input.sender,
      message: messageText,
      subject: subject ?? null,
      attachments: saved.length ? saved : null,
      receivedAt,
      ...(useAtomicWebhooks ? { atomicWebhookEvent: "message.received" } : {}),
    };

    const finalizeOutcome = async (
      outcome: ReceiveInboundSmsResult,
    ): Promise<{ sms: Sms; created: boolean }> => {
      const cid = canonicalId(outcome.sms.id);
      if (!outcome.webhooksEnqueued) {
        if (outcome.created || pendingWebhooks.has(cid)) {
          await deliverNonAtomicWebhook(outcome.sms.id);
        }
      }
      clearUncertain();
      return { sms: outcome.sms, created: outcome.created };
    };

    let finalOutcome: ReceiveInboundSmsResult;
    try {
      finalOutcome = await smsStore.receiveInbound!(inboundInput);
    } catch (err) {
      if (err instanceof HttpError) throw err;
      stashUncertain(effectiveSmsId);
      let existingAfterFirst: Sms | null = null;
      try {
        existingAfterFirst = await readBackExisting(effectiveSmsId);
      } catch {
        throw err;
      }
      if (existingAfterFirst) {
        assertInboundOwner(existingAfterFirst);
        finalOutcome = {
          sms: existingAfterFirst,
          created: true,
          webhooksEnqueued: useAtomicWebhooks,
        };
      } else {
        try {
          finalOutcome = await smsStore.receiveInbound!(inboundInput);
        } catch (retryErr) {
          if (retryErr instanceof HttpError) throw retryErr;
          stashUncertain(effectiveSmsId);
          let existingAfterRetry: Sms | null = null;
          try {
            existingAfterRetry = await readBackExisting(effectiveSmsId);
          } catch {
            throw retryErr;
          }
          if (!existingAfterRetry) {
            throw retryErr;
          }
          assertInboundOwner(existingAfterRetry);
          finalOutcome = {
            sms: existingAfterRetry,
            created: true,
            webhooksEnqueued: useAtomicWebhooks,
          };
        }
      }
    }
    return await finalizeOutcome(finalOutcome);
  }

  // Fallback SmsStore without receiveInbound
  if (
    attachments.length === 0 &&
    (explicitSmsId || reusedUncertainId) &&
    typeof smsStore.getById === "function"
  ) {
    const existing = await smsStore.getById(effectiveSmsId);
    if (existing) {
      assertInboundOwner(existing);
      if (pendingWebhooks.has(canonicalId(existing.id))) {
        await deliverNonAtomicWebhook(existing.id);
      }
      clearUncertain();
      return { sms: existing, created: false };
    }
  }

  let created: Sms;
  try {
    created = await smsStore.create({
      id: effectiveSmsId,
      deviceId: verifiedDeviceId,
      message: messageText,
      subject: subject ?? null,
      attachments: saved.length ? saved : null,
      type: "RECEIVED",
      status: "received",
      sender: input.sender,
      receivedAt,
    });
  } catch (createErr) {
    if (createErr instanceof HttpError) throw createErr;
    stashUncertain(effectiveSmsId);
    const existing = await readBackExisting(effectiveSmsId).catch(() => null);
    if (!existing) throw createErr;
    assertInboundOwner(existing);
    created = existing;
  }

  try {
    await devices.incrementReceivedCount(verifiedDeviceId, 1);
  } catch (countErr) {
    rememberPendingInboundWebhook(smsStore, created.id);
    stashUncertain(created.id);
    throw countErr;
  }
  await deliverNonAtomicWebhook(created.id);
  clearUncertain();

  return { sms: created, created: true };
}

export async function receiveSMS(
  devices: DeviceStore,
  smsStore: SmsStore,
  notify: (event: string, smsId: string) => Promise<void>,
  input: ReceiveSMSInput,
  options?: ReceiveSMSOptions,
): Promise<Sms> {
  const { sms } = await receiveSMSWithOutcome(
    devices,
    smsStore,
    notify,
    input,
    options,
  );
  return sms;
}

function parseMillis(value: unknown, fieldName: string): Date | undefined {
  if (value == null) return undefined;
  if (
    typeof value !== "number" ||
    !Number.isInteger(value) ||
    value < MIN_TIMESTAMP_MS ||
    value > MAX_TIMESTAMP_MS
  ) {
    throw badRequest(`Invalid ${fieldName}`);
  }
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) {
    throw badRequest(`Invalid ${fieldName}`);
  }
  return date;
}

export interface UpdateSMSStatusOptions {
  useAtomicWebhooks?: boolean;
  onTransition?: (event: string, sms: Sms) => Promise<void> | void;
}

export async function updateSMSStatus(
  smsStore: SmsStore,
  notify: (event: string, smsId: string) => Promise<void>,
  input: UpdateSMSStatusInput,
  options?: UpdateSMSStatusOptions,
): Promise<{ success: boolean; message: string }> {
  if (!isUuid(input.deviceId)) throw badRequest("Invalid device id");
  if (!isUuid(input.smsId)) throw badRequest("Invalid smsId");
  if (
    input.smsBatchId != null &&
    (typeof input.smsBatchId !== "string" || !isUuid(input.smsBatchId))
  ) {
    throw badRequest("Invalid smsBatchId");
  }
  if (
    typeof input.status !== "string" ||
    input.status.trim().length === 0 ||
    hasInvalidText(input.status)
  )
    throw badRequest("status is required");
  const normalizedRaw = input.status.trim().toLowerCase();
  if (!VALID_SMS_STATUSES.has(normalizedRaw)) {
    throw badRequest("Invalid status");
  }
  const normalized = normalizedRaw as ValidSmsStatus;
  if (
    input.errorCode != null &&
    (typeof input.errorCode !== "string" || hasInvalidText(input.errorCode))
  )
    throw badRequest("Invalid errorCode");
  if (
    input.errorMessage != null &&
    (typeof input.errorMessage !== "string" || hasInvalidText(input.errorMessage))
  )
    throw badRequest("Invalid errorMessage");

  const parsedSentAt = parseMillis(input.sentAtInMillis, "sentAtInMillis");
  const parsedDeliveredAt = parseMillis(input.deliveredAtInMillis, "deliveredAtInMillis");
  const parsedFailedAt = parseMillis(input.failedAtInMillis, "failedAtInMillis");

  const deviceId = canonicalId(input.deviceId);
  const smsId = canonicalId(input.smsId);
  const requestedBatchId = input.smsBatchId != null ? canonicalId(input.smsBatchId) : null;

  const update: SmsUpdate = { status: normalized };
  if (normalized === "sent" && parsedSentAt !== undefined) {
    update.sentAt = parsedSentAt;
  } else if (normalized === "delivered" && parsedDeliveredAt !== undefined) {
    update.deliveredAt = parsedDeliveredAt;
  } else if (normalized === "failed") {
    if (parsedFailedAt !== undefined) {
      update.failedAt = parsedFailedAt;
      update.errorCode = input.errorCode ?? null;
      update.errorMessage = input.errorMessage ?? "Unknown error";
    } else {
      if (input.errorCode !== undefined) {
        update.errorCode = input.errorCode ?? null;
      }
      if (input.errorMessage !== undefined) {
        update.errorMessage = input.errorMessage ?? null;
      }
    }
  }

  const acknowledged = { success: true, message: "SMS status updated successfully" };
  const event =
    normalized === "sent"
      ? "message.sent"
      : normalized === "delivered"
        ? "message.delivered"
        : normalized === "failed"
          ? "message.failed"
          : "message.status";
  const useAtomicWebhooks = Boolean(options?.useAtomicWebhooks);

  const outcome = await applySmsStatusTransition(smsStore, {
    deviceId,
    smsId,
    requestedBatchId,
    status: normalized,
    patch: update,
    sentAt: parsedSentAt,
    ...(input.onlyFromPending ? { onlyFromPending: true } : {}),
    ...(useAtomicWebhooks ? { atomicWebhookEvent: event } : {}),
  });

  const pendingStatusWebhooks = getPendingStatusWebhooks(smsStore);
  const retryWebhookKey = `${smsId}:${normalized}`;
  if (outcome.transitioned) {
    if (!outcome.webhooksEnqueued) {
      try {
        await notify(event, outcome.sms.id);
        pendingStatusWebhooks.delete(retryWebhookKey);
      } catch (err) {
        rememberPendingStatusWebhook(smsStore, retryWebhookKey, event);
        throw err;
      }
    }
    await options?.onTransition?.(event, outcome.sms);
  } else if (!outcome.webhooksEnqueued && pendingStatusWebhooks.has(retryWebhookKey)) {
    const pendingEvent = pendingStatusWebhooks.get(retryWebhookKey)!;
    await notify(pendingEvent, outcome.sms.id);
    pendingStatusWebhooks.delete(retryWebhookKey);
    await options?.onTransition?.(pendingEvent, outcome.sms);
  }

  return acknowledged;
}

export async function getMessages(
  smsStore: SmsStore,
  deviceId: string,
  opts: MessagesOptions = {},
): Promise<Paginated<Sms>> {
  if (!isUuid(deviceId)) throw badRequest("Invalid device id");
  const targetDeviceId = canonicalId(deviceId);
  return smsStore.listByDevice(targetDeviceId, opts);
}

export async function getReceivedSMS(
  smsStore: SmsStore,
  deviceId: string,
  opts: MessagesOptions = {},
): Promise<Paginated<Sms>> {
  return getMessages(smsStore, deviceId, { ...opts, type: "received" });
}

export async function getSMS(
  smsStore: SmsStore,
  deviceId: string,
  smsId: string,
): Promise<Sms> {
  if (!isUuid(deviceId)) throw badRequest("Invalid device id");
  if (!isUuid(smsId)) throw badRequest("Invalid smsId");
  const row = await smsStore.getById(canonicalId(smsId));
  if (!row) throw notFound("SMS not found");
  if (canonicalId(row.deviceId) !== canonicalId(deviceId)) {
    throw new HttpError(403, "SMS does not belong to this device");
  }
  return row;
}

/** One stored attachment with base64 bytes, as `GET /devices/{id}/media/{mediaId}` returns it. */
export async function getMedia(
  smsStore: SmsStore,
  deviceId: string,
  mediaId: string,
): Promise<Media> {
  if (!isUuid(deviceId)) throw badRequest("Invalid device id");
  if (!isUuid(mediaId)) throw badRequest("Invalid mediaId");
  const row = await smsStore.getMedia(canonicalId(mediaId));
  if (!row) throw notFound("Media not found");
  if (canonicalId(row.deviceId) !== canonicalId(deviceId)) {
    throw new HttpError(403, "Media does not belong to this device");
  }
  const { id, contentType, name, size, data, createdAt } = row;
  const base64 = Buffer.from(data.buffer, data.byteOffset, data.byteLength).toString("base64");
  return { id, deviceId: row.deviceId, contentType, name, size, data: base64, createdAt };
}

export async function getSmsBatch(
  smsStore: SmsStore,
  deviceId: string,
  batchId: string,
): Promise<{ batch: SmsBatch; messages: Sms[] }> {
  if (!isUuid(deviceId)) throw badRequest("Invalid device id");
  if (!isUuid(batchId)) throw badRequest("Invalid smsBatchId");

  const canonicalBatchId = canonicalId(batchId);
  const batch = await smsStore.getBatchById(canonicalBatchId);
  if (!batch) throw notFound("SMS batch not found");
  if (canonicalId(batch.deviceId) !== canonicalId(deviceId)) {
    throw new HttpError(403, "SMS batch does not belong to this device");
  }

  const messages = await smsStore.listForBatch(canonicalBatchId);
  return { batch, messages };
}
