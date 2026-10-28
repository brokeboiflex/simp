import type { DeviceStore, SmsStore } from "./abstractions";
import type { Paginated, Sms, SmsBatch } from "./domain";
import { badRequest, HttpError, notFound } from "./errors";
import {
  getRecipientsPreview,
  isUuid,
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
  receivedAt?: Date;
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

export async function sendSMS(
  devices: DeviceStore,
  smsStore: SmsStore,
  fcm: SmsTransport,
  input: SendSMSInput,
): Promise<SendSMSResult> {
  if (!isUuid(input.deviceId)) throw badRequest("Invalid device id");

  const device = await devices.getById(input.deviceId);
  if (!device || !device.enabled) {
    throw badRequest("Device does not exist or is not enabled");
  }

  const message = input.message ?? input.smsBody;
  const recipients = normalizeRecipients(input.recipients ?? input.receivers);
  const simNumber = parseSimNumber(input.simNumber);
  if (input.simNumber !== undefined && simNumber === undefined) {
    throw badRequest("Invalid simNumber");
  }
  if (!message) throw badRequest("Message cannot be blank");
  if (!recipients) throw badRequest("Invalid recipients");

  const batch = await smsStore.createBatch({
    deviceId: device.id,
    message,
    recipientCount: recipients.length,
    recipientPreview: getRecipientsPreview(recipients),
  });

  const fcmMessages: Array<{
    token: string;
    data: Record<string, string>;
    android: { priority: "high" };
  }> = [];
  const smsIds: string[] = [];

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

  let fcmResponse: FcmSendResponse;
  try {
    fcmResponse = await fcm.sendEach(fcmMessages, input.deviceId);
  } catch (err) {
    await smsStore.updateBatch(batch.id, {
      status: "failed",
      error: (err as Error).message,
    });
    throw badRequest("Failed to send SMS");
  }

  if (
    fcmResponse.failureCount === fcmResponse.responses.length &&
    fcmResponse.responses.length > 0
  ) {
    await smsStore.updateBatch(batch.id, { status: "failed" });
    throw badRequest("Failed to send SMS");
  }

  await devices.incrementSentCount(device.id, fcmResponse.successCount);
  await smsStore.updateBatch(batch.id, { status: "completed" });

  return { smsBatchId: batch.id, smsIds, fcm: fcmResponse };
}

export async function sendBulkSMS(
  devices: DeviceStore,
  smsStore: SmsStore,
  fcm: SmsTransport,
  input: SendBulkSMSInput,
): Promise<SendSMSResult> {
  if (!isUuid(input.deviceId)) throw badRequest("Invalid device id");

  const device = await devices.getById(input.deviceId);
  if (!device || !device.enabled) {
    throw badRequest("Device does not exist or is not enabled");
  }

  const allRecipients = input.messages.flatMap(
    (m) => normalizeRecipients(m.recipients ?? m.receivers) ?? [],
  );
  if (allRecipients.length === 0) throw badRequest("Invalid message list");

  const batch = await smsStore.createBatch({
    deviceId: device.id,
    message: input.messageTemplate,
    recipientCount: allRecipients.length,
    recipientPreview: getRecipientsPreview(allRecipients),
  });

  const fcmMessages: Array<{
    token: string;
    data: Record<string, string>;
    android: { priority: "high" };
  }> = [];
  const smsIds: string[] = [];

  for (const smsInput of input.messages) {
    const message = smsInput.message ?? smsInput.smsBody;
    const recipients = normalizeRecipients(
      smsInput.recipients ?? smsInput.receivers,
    );
    const simNumber = parseSimNumber(smsInput.simNumber);
    if (!message || !recipients) continue;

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

  if (fcmMessages.length === 0) {
    await smsStore.updateBatch(batch.id, {
      status: "failed",
      error: "no resolvable messages",
    });
    throw badRequest("No messages could be queued");
  }

  const fcmResponse = await fcm.sendEach(fcmMessages, input.deviceId);

  await devices.incrementSentCount(device.id, fcmResponse.successCount);
  await smsStore.updateBatch(batch.id, { status: "completed" });

  return { smsBatchId: batch.id, smsIds, fcm: fcmResponse };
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

  const receivedAt = input.receivedAtInMillis
    ? new Date(input.receivedAtInMillis)
    : (input.receivedAt ?? new Date());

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
