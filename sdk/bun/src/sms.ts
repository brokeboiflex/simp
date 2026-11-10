import type { DeviceStore, SmsStore } from "./abstractions";
import type { Device, Paginated, Sms, SmsBatch } from "./domain";
import { badRequest, HttpError, notFound } from "./errors";
import {
  getRecipientsPreview,
  isUuid,
  MAX_SIM_NUMBER,
  normalizeRecipients,
  parseSimNumber,
} from "./utils";
import type { SmsTransport, FcmSendResponse } from "./fcm";

export interface SendSMSInput {
  deviceId: string;
  message?: string;
  recipients?: string[];
  simNumber?: number;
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
  message: string;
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

function buildSmsDataPayload(args: {
  smsId: string;
  smsBatchId: string;
  message: string;
  simNumber?: number;
  recipient: string;
}): string {
  const { smsId, smsBatchId, message, simNumber, recipient } = args;
  return JSON.stringify({
    smsId,
    smsBatchId,
    message,
    simNumber,
    recipients: [recipient],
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
}

/** Validates one entry. Callers validate every entry before storing anything. */
function prepareMessage(entry: MessageEntry, label = ""): PreparedMessage {
  const message = entry.message ?? entry.smsBody;
  if (!message) throw badRequest(`${label}Message cannot be blank`);
  const recipients = normalizeRecipients(entry.recipients ?? entry.receivers);
  if (!recipients) throw badRequest(`${label}Invalid recipients`);
  if (recipients.some((r) => /[,;]/.test(r)))
    throw badRequest(
      `${label}Each recipient must be one phone number; list them separately instead of joining with , or ;`,
    );
  const simNumber = parseSimNumber(entry.simNumber);
  if (entry.simNumber != null && simNumber === undefined)
    throw badRequest(`${label}simNumber must be an integer from 1 to ${MAX_SIM_NUMBER}`);
  return { message, recipients, simNumber };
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

  for (const { message, recipients, simNumber } of prepared) {
    for (const recipient of recipients) {
      const created = await smsStore.create({
        deviceId: device.id,
        smsBatchId: batch.id,
        message,
        type: "SENT",
        recipient,
        status: "pending",
        metadata: simNumber !== undefined ? { simNumber } : null,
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
  const prepared = input.messages.map((entry, i) => prepareMessage(entry, `messages[${i}]: `));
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
  if (!input.message) throw badRequest("Message is required");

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

  const created = await smsStore.create({
    deviceId: device.id,
    message: input.message,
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

  return { success: true, message: "SMS status updated successfully" };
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
