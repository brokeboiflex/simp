export { createSender, type Sender, type SenderConfig } from "./sender.js";

export {
  FcmClient,
  type FcmConfig,
  type FcmMessage,
  type FcmSendResponse,
} from "./fcm.js";

export {
  WebhookEvent,
  createWebhook,
  listWebhooks,
  getWebhook,
  updateWebhook,
  listNotifications,
  enqueueWebhook,
  enqueueDeviceEventWebhook,
  startWebhookDelivery,
  type WebhookPayload,
} from "./webhooks.js";

export {
  registerDevice,
  updateDevice,
  revokeDevice,
  getDevice,
  getDevices,
  requireDevice,
  type RegisterDeviceInput,
  type UpdateDeviceInput,
  type RegisteredDevice,
} from "./devices.js";

export {
  sendSMS,
  sendBulkSMS,
  receiveSMS,
  updateSMSStatus,
  computeSmsBatchRollup,
  hasActiveSmsDispatch,
  isSmsDispatchInFlight,
  getMessages,
  getReceivedSMS,
  getSMS,
  getSmsBatch,
  getMedia,
  type SendSMSInput,
  type SendBulkSMSInput,
  type SendSMSResult,
  type ReceiveSMSInput,
  type UpdateSMSStatusInput,
  type MessagesOptions,
} from "./sms.js";

export {
  MAX_MMS_ATTACHMENTS,
  MAX_MMS_BYTES,
  MAX_MMS_SUBJECT,
} from "./mms.js";

export {
  HttpError,
  IndeterminateDispatchError,
  badRequest,
  unauthorized,
  forbidden,
  notFound,
  gone,
  toResponse,
} from "./errors.js";

export {
  verifyServerSecret,
  extractApiKey,
  resolveDeviceByApiKey,
  requireDeviceAccess,
  requireServer,
  type AuthIdentity,
  type AuthRequest,
} from "./auth.js";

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
} from "./utils.js";

export type {
  Device,
  Media,
  MmsAttachment,
  MmsAttachmentInput,
  Sms,
  SmsBatch,
  WebhookSubscription,
  WebhookNotification,
  Paginated,
} from "./domain.js";

export type {
  DeviceStore,
  SmsStore,
  WebhookStore,
  Stores,
  NewDevice,
  DeviceUpdate,
  NewSms,
  ReceiveInboundSmsInput,
  ReceiveInboundSmsResult,
  NewMedia,
  StoredMedia,
  SmsUpdate,
  TransitionSmsStatusInput,
  TransitionSmsStatusResult,
  NewSmsBatch,
  SmsBatchUpdate,
  ListSmsOptions,
  StalePendingSmsCursor,
  NewWebhookSubscription,
  WebhookSubscriptionUpdate,
  NewWebhookNotification,
  WebhookNotificationUpdate,
  ListNotificationsOptions,
  ClaimDueWebhookOptions,
  StatsTotals,
} from "./abstractions.js";

export * from "./core/control.js";
export type { SmsTransport } from "./fcm.js";

export {
  createGateway,
  setupLink,
  publicData,
  MAX_MEDIUM_JSON_BODY_BYTES,
  MAX_REQUEST_BODY_BYTES,
  MAX_SMALL_JSON_BODY_BYTES,
  MAX_STREAM_BYTES,
  STREAM_RENDEZVOUS_TIMEOUT_MS,
  MAX_STREAMS_PER_DEVICE,
  MAX_WS_PAYLOAD_BYTES,
  MAX_CONTROL_BUFFERED_BYTES,
  MAX_SCREEN_WS_PAYLOAD_BYTES,
  MAX_SCREEN_BUFFERED_BYTES,
  AUDIO_RENDEZVOUS_TIMEOUT_MS,
  SCREEN_RENDEZVOUS_TIMEOUT_MS,
  MAX_SCREEN_SESSIONS_PER_DEVICE,
  SCREEN_FRAME_TAG_VIDEO,
  SCREEN_FRAME_TAG_CONTROL,
  type Gateway,
  type GatewayConfig,
  type GatewaySocket,
  type SocketPeer,
} from "./gateway/index.js";
