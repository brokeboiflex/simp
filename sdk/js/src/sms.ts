import type { DeviceStore, SmsStore } from "./abstractions.js";
import type {
  Device,
  Media,
  MmsAttachment,
  MmsAttachmentInput,
  Paginated,
  Sms,
  SmsBatch,
} from "./domain.js";
import { badRequest, HttpError, notFound } from "./errors.js";
import { decodeAttachments, parseSubject, type DecodedAttachment } from "./mms.js";
import {
  canonicalId,
  getRecipientsPreview,
  isUuid,
  MAX_SIM_NUMBER,
  normalizeRecipients,
  parseSimNumber,
} from "./utils.js";
import type { SmsTransport, FcmSendResponse } from "./fcm.js";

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
  messageTemplate: string;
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
}

export interface MessagesOptions {
  type?: "sent" | "received" | "all";
  page?: number;
  limit?: number;
}

const FCM_DATA_KEY = "smsData";
const STATUS_RANK: Record<string, number> = { pending: 0, sent: 1, delivered: 2, failed: 2 };
const TERMINAL_STATUSES = new Set(["delivered", "failed"]);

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
  const { subject: rawSubject, attachments: rawAttachments } = entry as SendSMSInput;
  const mms = rawAttachments != null;
  // An MMS may have no text (spec/schemas/send-sms-input.json).
  const message = entry.message ?? entry.smsBody ?? "";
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
  if (extra != null && (typeof extra !== "object" || Array.isArray(extra)))
    throw badRequest(`${label}metadata must be an object`);
  const metadata = extra || simNumber !== undefined ? { ...extra, ...(simNumber !== undefined ? { simNumber } : {}) } : null;
  return { message, recipients, simNumber, subject, attachments, metadata };
}

async function enabledDevice(devices: DeviceStore, deviceId: string): Promise<Device> {
  if (!isUuid(deviceId)) throw badRequest("Invalid device id");
  const device = await devices.getById(deviceId);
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
  // Each attachment is stored once; every recipient's message lists the same media.
  const media: MmsAttachment[][] = [];
  for (const { attachments } of prepared) {
    const saved: MmsAttachment[] = [];
    for (const attachment of attachments)
      saved.push(await smsStore.saveMedia({ deviceId: device.id, ...attachment }));
    media.push(saved);
  }

  const allRecipients = prepared.flatMap((p) => p.recipients);
  const batch = await smsStore.createBatch({
    deviceId: device.id,
    message: batchMessage,
    recipientCount: allRecipients.length,
    recipientPreview: getRecipientsPreview(allRecipients),
  });

  const fcmMessages: Array<{
    token: string;
    data: Record<string, string>;
    android: { priority: "high" };
  }> = [];
  const smsIds: string[] = [];

  for (const [i, { message, recipients, simNumber, subject, metadata }] of prepared.entries()) {
    const attachments = media[i]!.length ? media[i] : undefined;
    for (const recipient of recipients) {
      const created = await smsStore.create({
        deviceId: device.id,
        smsBatchId: batch.id,
        message,
        subject: subject ?? null,
        attachments: attachments ?? null,
        type: "SENT",
        recipient,
        status: "pending",
        metadata,
        requestedAt: new Date(),
      });
      smsIds.push(created.id);

      fcmMessages.push({
        token: device.fcmToken!,
        data: {
          [FCM_DATA_KEY]: buildSmsDataPayload({
            smsId: created.id,
            smsBatchId: batch.id,
            message,
            simNumber,
            recipient,
            subject,
            attachments,
          }),
        },
        android: { priority: "high" },
      });
    }
  }

  let fcmResponse: FcmSendResponse;
  try {
    fcmResponse = await fcm.sendEach(fcmMessages, device.id);
  } catch (err) {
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
  for (const [i, smsId] of smsIds.entries()) {
    const response = fcmResponse.responses[i];
    if (response?.success) continue;
    await smsStore.update(smsId, {
      status: "failed",
      failedAt,
      errorCode: response?.error?.code ?? null,
      errorMessage: response?.error?.message ?? "Dispatch failed",
    });
    notify("message.failed", smsId).catch(() => {});
  }

  if (fcmResponse.successCount === 0) {
    await smsStore.updateBatch(batch.id, {
      status: "failed",
      error: fcmResponse.responses[0]?.error?.message ?? "Dispatch failed",
    });
    throw badRequest("Failed to send SMS");
  }

  await devices.incrementSentCount(device.id, fcmResponse.successCount);
  await smsStore.updateBatch(batch.id, { status: "completed" });

  return { smsBatchId: batch.id, smsIds, fcm: fcmResponse };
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
  if (!Array.isArray(input.messages) || input.messages.length === 0)
    throw badRequest("Invalid message list");
  // Reject the whole batch on one bad entry instead of sending the rest.
  const prepared = input.messages.map((entry, i) => {
    const label = `messages[${i}]: `;
    const { subject, attachments } = entry as SendSMSInput;
    // spec/data-model.md, MMS: send-bulk-sms sends SMS only.
    if (subject != null || attachments != null)
      throw badRequest(`${label}send-bulk-sms sends SMS only; send an MMS with send-sms`);
    return prepareMessage(entry, label);
  });
  return queueMessages(devices, smsStore, fcm, notify, device, input.messageTemplate, prepared);
}

export async function receiveSMS(
  devices: DeviceStore,
  smsStore: SmsStore,
  notify: (event: string, smsId: string) => Promise<void>,
  input: ReceiveSMSInput,
): Promise<Sms> {
  if (!isUuid(input.deviceId)) throw badRequest("Invalid device id");
  if (!input.sender) throw badRequest("Sender is required");
  // spec/schemas/receive-sms-input.json: an MMS with attachments may have no text.
  const hasAttachments = Array.isArray(input.attachments) && input.attachments.length > 0;
  if (!input.message && !hasAttachments) throw badRequest("Message is required");
  const subject = parseSubject(input.subject, 0);
  const attachments = input.attachments == null ? [] : decodeAttachments(input.attachments, 0);

  const device = await devices.getById(input.deviceId);
  if (!device) throw notFound("Device not found");

  // `!= null`, not truthiness: 0 is the Unix epoch, a valid time.
  const receivedAt =
    input.receivedAtInMillis != null
      ? new Date(input.receivedAtInMillis)
      : input.receivedAt != null
        ? new Date(input.receivedAt)
        : new Date();
  if (Number.isNaN(receivedAt.getTime())) throw badRequest("Invalid receivedAt");

  const saved: MmsAttachment[] = [];
  for (const attachment of attachments)
    saved.push(await smsStore.saveMedia({ deviceId: device.id, ...attachment }));

  const created = await smsStore.create({
    deviceId: device.id,
    message: input.message ?? "",
    subject: subject ?? null,
    attachments: saved.length ? saved : null,
    type: "RECEIVED",
    status: "received",
    sender: input.sender,
    receivedAt,
  });

  await devices.incrementReceivedCount(device.id, 1);
  notify("message.received", created.id).catch(() => {});

  return created;
}

export async function updateSMSStatus(
  smsStore: SmsStore,
  notify: (event: string, smsId: string) => Promise<void>,
  input: UpdateSMSStatusInput,
): Promise<{ success: boolean; message: string }> {
  if (!isUuid(input.deviceId)) throw badRequest("Invalid device id");
  if (!isUuid(input.smsId)) throw badRequest("Invalid smsId");
  if (input.smsBatchId && !isUuid(input.smsBatchId))
    throw badRequest("Invalid smsBatchId");

  const existing = await smsStore.getById(input.smsId);
  if (!existing) throw notFound("SMS not found");
  if (existing.deviceId !== input.deviceId) {
    throw new HttpError(403, "SMS does not belong to this device");
  }

  const normalized = input.status.toLowerCase();
  const acknowledged = { success: true, message: "SMS status updated successfully" };
  // spec/data-model.md: status only moves forward and the first terminal status wins.
  const current = (existing.status ?? "").toLowerCase();
  const rank = (status: string) => STATUS_RANK[status] ?? 0;
  if (rank(normalized) < rank(current) || (TERMINAL_STATUSES.has(current) && normalized !== current)) {
    if (normalized === "sent" && input.sentAtInMillis && !existing.sentAt)
      await smsStore.update(input.smsId, { sentAt: new Date(input.sentAtInMillis) });
    return acknowledged;
  }
  const update: Parameters<SmsStore["update"]>[1] = { status: normalized };
  if (normalized === "sent" && input.sentAtInMillis) {
    update.sentAt = new Date(input.sentAtInMillis);
  } else if (normalized === "delivered" && input.deliveredAtInMillis) {
    update.deliveredAt = new Date(input.deliveredAtInMillis);
  } else if (normalized === "failed" && input.failedAtInMillis) {
    update.failedAt = new Date(input.failedAtInMillis);
    update.errorCode = input.errorCode ?? null;
    update.errorMessage = input.errorMessage ?? "Unknown error";
  }

  const updated = await smsStore.update(input.smsId, update);
  if (!updated) throw notFound("SMS not found");

  if (input.smsBatchId) {
    const siblings = await smsStore.listForBatch(input.smsBatchId);
    const allSame = siblings.every(
      (s) => (s.status ?? "").toLowerCase() === normalized,
    );
    if (allSame) {
      await smsStore.updateBatch(input.smsBatchId, {
        status: normalized === "failed" ? "failed" : "completed",
      });
    }
  }

  const event =
    normalized === "sent"
      ? "message.sent"
      : normalized === "delivered"
        ? "message.delivered"
        : normalized === "failed"
          ? "message.failed"
          : "message.status";
  notify(event, updated.id).catch(() => {});

  return acknowledged;
}

export async function getMessages(
  smsStore: SmsStore,
  deviceId: string,
  opts: MessagesOptions = {},
): Promise<Paginated<Sms>> {
  if (!isUuid(deviceId)) throw badRequest("Invalid device id");
  return smsStore.listByDevice(deviceId, opts);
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
  const row = await smsStore.getById(smsId);
  if (!row) throw notFound("SMS not found");
  if (row.deviceId !== deviceId) {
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
  if (row.deviceId !== canonicalId(deviceId)) {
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

  const batch = await smsStore.getBatchById(batchId);
  if (!batch) throw notFound("SMS batch not found");
  if (batch.deviceId !== deviceId) {
    throw new HttpError(403, "SMS batch does not belong to this device");
  }

  const messages = await smsStore.listForBatch(batchId);
  return { batch, messages };
}
