import type {
  ListNotificationsOptions,
  NewWebhookSubscription,
  Stores,
  WebhookSubscriptionUpdate,
} from "./abstractions.js";
import type {
  MessagesOptions,
  ReceiveSMSInput,
  SendBulkSMSInput,
  SendSMSInput,
  SendSMSResult,
  UpdateSMSStatusInput,
} from "./sms.js";
import type {
  Device,
  Media,
  Paginated,
  Sms,
  SmsBatch,
  WebhookNotification,
  WebhookSubscription,
} from "./domain.js";
import {
  FcmClient,
  type FcmConfig,
  type SmsTransport,
  type FcmMessage,
  type FcmSendResponse,
} from "./fcm.js";
import {
  createWebhook,
  enqueueWebhook,
  getWebhook,
  listNotifications,
  listWebhooks,
  startWebhookDelivery,
  updateWebhook,
  WebhookEvent,
  type WebhookPayload,
} from "./webhooks.js";
import {
  getDevice,
  getDevices,
  registerDevice,
  updateDevice,
  revokeDevice,
  type RegisterDeviceInput,
  type RegisteredDevice,
  type UpdateDeviceInput,
} from "./devices.js";
import {
  getMedia,
  getMessages,
  getReceivedSMS,
  getSMS,
  getSmsBatch,
  hasActiveSmsDispatch,
  isSmsDispatchInFlight,
  receiveSMSWithOutcome,
  sendBulkSMS,
  sendSMS,
  updateSMSStatus,
} from "./sms.js";
import { canonicalId } from "./utils.js";

export interface SenderConfig {
  stores: Stores;
  serverSecret: string;
  fcm: FcmConfig;
  smsTransport?: SmsTransport;
  /**
   * In-process observer for messages the phone reports: `message.received` after an
   * inbound SMS is stored, and `message.sent`/`message.delivered`/`message.failed`/
   * `message.status` after a status update. It runs before the phone gets its response,
   * so a throw fails that request and the phone retries. Webhooks are still queued.
   */
  onEvent?: (event: string, sms: Sms) => Promise<void> | void;
}

export interface Sender {
  // devices
  registerDevice(input: RegisterDeviceInput): Promise<RegisteredDevice>;
  updateDevice(deviceId: string, input: UpdateDeviceInput): Promise<Device>;
  /** Admin disable: also revokes the device key (spec/auth.md#revocation). */
  revokeDevice(deviceId: string, input?: UpdateDeviceInput): Promise<Device>;
  getDevice(deviceId: string): Promise<Device | null>;
  getDevices(): Promise<Device[]>;

  // sms
  sendSMS(input: SendSMSInput): Promise<SendSMSResult>;
  sendBulkSMS(input: SendBulkSMSInput): Promise<SendSMSResult>;
  receiveSMS(input: ReceiveSMSInput): Promise<Sms>;
  updateSMSStatus(
    input: UpdateSMSStatusInput,
  ): Promise<{ success: boolean; message: string }>;
  getMessages(
    deviceId: string,
    opts?: MessagesOptions,
  ): Promise<Paginated<Sms>>;
  getReceivedSMS(
    deviceId: string,
    opts?: MessagesOptions,
  ): Promise<Paginated<Sms>>;
  getSMS(deviceId: string, smsId: string): Promise<Sms>;
  getSmsBatch(
    deviceId: string,
    batchId: string,
  ): Promise<{ batch: SmsBatch; messages: Sms[] }>;
  /** One MMS attachment with base64 `data`; 403 if another device owns it. */
  getMedia(deviceId: string, mediaId: string): Promise<Media>;

  // stats
  getStats(): Promise<{
    totalSentSmsCount: number;
    totalReceivedSmsCount: number;
    totalDeviceCount: number;
  }>;

  // webhooks
  createWebhook(input: NewWebhookSubscription): Promise<WebhookSubscription>;
  listWebhooks(): Promise<WebhookSubscription[]>;
  getWebhook(id: string): Promise<WebhookSubscription | null>;
  updateWebhook(
    id: string,
    input: WebhookSubscriptionUpdate,
  ): Promise<WebhookSubscription>;
  listNotifications(
    opts?: ListNotificationsOptions,
  ): Promise<Paginated<WebhookNotification>>;

  /** Start the background webhook delivery loop. Returns a stop function. */
  startWebhookDelivery(intervalMs?: number): () => void;
}

/**
 * Build a Sender from a config. The Sender is a thin facade over the gateway
 * business logic; storage is fully delegated to the `Stores` adapter.
 */
export function createSender(config: SenderConfig): Sender {
  const { stores, fcm: fcmConfig } = config;
  const fcm = config.smsTransport ?? new FcmClient(fcmConfig);

  const notify = (event: string, smsId: string) =>
    enqueueWebhook(stores.webhooks, event, smsId);

  const canUseAtomicWebhooks = () =>
    Boolean(stores.sms?.canEnqueueWebhooksWith?.(stores.webhooks));

  const MAX_OBSERVED_INBOUND = 4096;
  const observedInboundIds = new Set<string>();
  const rememberObservedInbound = (smsId: string) => {
    const cid = canonicalId(smsId);
    observedInboundIds.delete(cid);
    observedInboundIds.add(cid);
    while (observedInboundIds.size > MAX_OBSERVED_INBOUND) {
      const oldest = observedInboundIds.values().next().value;
      if (oldest === undefined) break;
      observedInboundIds.delete(oldest);
    }
  };

  return {
    registerDevice: (input) => registerDevice(stores.devices, input),
    updateDevice: (id, input) => updateDevice(stores.devices, id, input),
    revokeDevice: (id, input) => revokeDevice(stores.devices, id, input),
    getDevice: (id) => getDevice(stores.devices, id),
    getDevices: () => getDevices(stores.devices),

    sendSMS: (input) => sendSMS(stores.devices, stores.sms, fcm, notify, input),
    sendBulkSMS: (input) => sendBulkSMS(stores.devices, stores.sms, fcm, notify, input),
    async receiveSMS(input) {
      const { sms, created } = await receiveSMSWithOutcome(
        stores.devices,
        stores.sms,
        notify,
        input,
        { useAtomicWebhooks: canUseAtomicWebhooks() },
      );
      const cid = canonicalId(sms.id);
      if (config.onEvent && (created || !observedInboundIds.has(cid))) {
        await config.onEvent("message.received", sms);
        rememberObservedInbound(cid);
      }
      return sms;
    },
    async updateSMSStatus(input) {
      let transitioned: { event: string; sms: Sms } | null = null;
      const result = await updateSMSStatus(stores.sms, notify, input, {
        useAtomicWebhooks: canUseAtomicWebhooks(),
        onTransition: (event, sms) => {
          transitioned = { event, sms };
        },
      });
      const hit = transitioned as { event: string; sms: Sms } | null;
      if (config.onEvent && hit !== null) {
        await config.onEvent(hit.event, hit.sms);
      }
      return result;
    },
    getMessages: (deviceId, opts) => getMessages(stores.sms, deviceId, opts),
    getReceivedSMS: (deviceId, opts) =>
      getReceivedSMS(stores.sms, deviceId, opts),
    getSMS: (deviceId, smsId) => getSMS(stores.sms, deviceId, smsId),
    getSmsBatch: (deviceId, batchId) =>
      getSmsBatch(stores.sms, deviceId, batchId),
    getMedia: (deviceId, mediaId) => getMedia(stores.sms, deviceId, mediaId),

    async getStats() {
      const totals = await stores.devices.totals();
      return {
        totalSentSmsCount: totals.totalSent,
        totalReceivedSmsCount: totals.totalReceived,
        totalDeviceCount: totals.totalDevices,
      };
    },

    createWebhook: (input) => createWebhook(stores.webhooks, input),
    listWebhooks: () => listWebhooks(stores.webhooks),
    getWebhook: (id) => getWebhook(stores.webhooks, id),
    updateWebhook: (id, input) => updateWebhook(stores.webhooks, id, input),
    listNotifications: (opts) => listNotifications(stores.webhooks, opts),

    startWebhookDelivery: (intervalMs) =>
      startWebhookDelivery(stores.webhooks, intervalMs),
  };
}

export type { FcmSendResponse, FcmMessage, WebhookPayload };
export { WebhookEvent, hasActiveSmsDispatch, isSmsDispatchInFlight };
