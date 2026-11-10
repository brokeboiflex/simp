export { createSender, type Sender, type SenderConfig } from "./sender";

export {
  FcmClient,
  type FcmConfig,
  type FcmMessage,
  type FcmSendResponse,
} from "./fcm";

export {
  WebhookEvent,
  createWebhook,
  listWebhooks,
  getWebhook,
  updateWebhook,
  listNotifications,
  enqueueWebhook,
  startWebhookDelivery,
  type WebhookPayload,
} from "./webhooks";

export {
  registerDevice,
  updateDevice,
  getDevice,
  getDevices,
  requireDevice,
  type RegisterDeviceInput,
  type UpdateDeviceInput,
  type RegisteredDevice,
} from "./devices";

export {
  sendSMS,
  sendBulkSMS,
  receiveSMS,
  updateSMSStatus,
  getMessages,
  getReceivedSMS,
  getSMS,
  getSmsBatch,
  type SendSMSInput,
  type SendBulkSMSInput,
  type SendSMSResult,
  type ReceiveSMSInput,
  type UpdateSMSStatusInput,
  type MessagesOptions,
} from "./sms";

export {
  HttpError,
  badRequest,
  unauthorized,
  forbidden,
  notFound,
  gone,
  toResponse,
} from "./errors";

export {
  verifyServerSecret,
  extractApiKey,
  resolveDeviceByApiKey,
  requireDeviceAccess,
  requireServer,
  type AuthIdentity,
  type AuthRequest,
} from "./auth";

export {
  generateApiKey,
  hashApiKey,
  verifyApiKey,
  safeEqual,
  canonicalId,
  isUuid,
  MAX_SIM_NUMBER,
  pickDefined,
  normalizeRecipients,
  parseSimNumber,
  getRecipientsPreview,
} from "./utils";

export type {
  Device,
  Sms,
  SmsBatch,
  WebhookSubscription,
  WebhookNotification,
  Paginated,
} from "./domain";

export type {
  DeviceStore,
  SmsStore,
  WebhookStore,
  Stores,
  NewDevice,
  DeviceUpdate,
  NewSms,
  SmsUpdate,
  NewSmsBatch,
  SmsBatchUpdate,
  ListSmsOptions,
  NewWebhookSubscription,
  WebhookSubscriptionUpdate,
  NewWebhookNotification,
  WebhookNotificationUpdate,
  ListNotificationsOptions,
  StatsTotals,
} from "./abstractions";

export * from "./core/control";
export type { SmsTransport } from "./fcm";
