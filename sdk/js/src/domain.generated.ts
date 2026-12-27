/**
 * ─────────────────────────────────────────────────────────────────────────
 *  AUTO-GENERATED — DO NOT EDIT.
 *  Source: ../../spec/schemas/*.json
 *  Regenerate: `bun run gen:types` from sdk/js/
 *  CI verifies this file is up to date.
 *
 *  Mapping rule: any property declared as
 *    { "type": "string", "format": "date-time" }
 *  in the source schema is emitted here as `Date`, not `string`. This
 *  matches the SDK's internal representation; the wire format is ISO-8601
 *  string per the OpenAPI spec. See scripts/generate-types.ts.
 * ─────────────────────────────────────────────────────────────────────────
 */

/**
 * The shape returned by `POST /devices` on success. Same as `Device` plus the plain `apiKey`, which is returned exactly once.
 */
export type RegisteredDevice = Device & {
  /**
   * Plain API key. Returned exactly once at registration; the server never stores it in plain text. Format: `sk_<base64url>`.
   */
  apiKey: string;
};

export interface AnytechSender {
  ApiError?: ApiError;
  Device?: Device;
  RegisteredDevice?: RegisteredDevice;
  RegisterDeviceInput?: RegisterDeviceInput;
  MmsAttachment?: MmsAttachment;
  MmsAttachmentInput?: MmsAttachmentInput;
  Media?: Media;
  Sms?: Sms;
  SmsBatch?: SmsBatch;
  SendSmsInput?: SendSmsInput;
  SendBulkSmsInput?: SendBulkSmsInput;
  SendSmsResult?: SendSmsResult;
  ReceiveSmsInput?: ReceiveSmsInput;
  UpdateSmsStatusInput?: UpdateSmsStatusInput;
  PaginatedMeta?: PaginatedMeta;
  PaginatedSms?: PaginatedSms;
  SmsBatchWithMessages?: SmsBatchWithMessages;
  Stats?: Stats;
  WebhookSubscription?: WebhookSubscription;
  WebhookNotification?: WebhookNotification;
  PaginatedNotifications?: PaginatedNotifications;
}
/**
 * Standard error envelope. Every non-2xx response from the Anytech Sender HTTP API uses this shape.
 */
export interface ApiError {
  success: false;
  error: string;
  details?: {
    [k: string]: unknown;
  };
}
/**
 * A registered phone. Created by `POST /devices`. Carries the FCM token the backend pushes to and the hashed API key the phone uses to authenticate.
 */
export interface Device {
  id: string;
  enabled: boolean;
  fcmToken: string | null;
  /**
   * SHA-256 hex of the device's API key. Never the plain key.
   */
  apiKeyHash?: string | null;
  brand?: string | null;
  manufacturer?: string | null;
  model?: string | null;
  serial?: string | null;
  buildId?: string | null;
  os?: string | null;
  osVersion?: string | null;
  appVersionName?: string | null;
  appVersionCode?: number | null;
  simCardCount?: number | null;
  sentSmsCount: number;
  receivedSmsCount: number;
  createdAt: Date;
  updatedAt: Date;
}
/**
 * Body of `POST /devices`. Only `fcmToken` is required.
 */
export interface RegisterDeviceInput {
  enabled?: boolean;
  fcmToken: string;
  brand?: string | null;
  manufacturer?: string | null;
  model?: string | null;
  serial?: string | null;
  buildId?: string | null;
  os?: string | null;
  osVersion?: string | null;
  appVersionName?: string | null;
  appVersionCode?: number | null;
  simCardCount?: number | null;
}
/**
 * A stored MMS attachment as it appears on an `Sms`. Fetch its bytes with `GET /devices/{deviceId}/media/{id}`.
 */
export interface MmsAttachment {
  /**
   * Media ID.
   */
  id: string;
  /**
   * Lowercase MIME type without parameters.
   */
  contentType: string;
  name: string | null;
  /**
   * Bytes.
   */
  size: number;
}
/**
 * One MMS attachment supplied inline, on send or receive. A message with at least one attachment is an MMS.
 */
export interface MmsAttachmentInput {
  /**
   * MIME type without parameters, such as `image/jpeg`. Stored in lowercase. `application/smil` is rejected: the phone writes the presentation itself.
   */
  contentType: string;
  /**
   * File name shown to the recipient. No slashes or control characters. The phone generates one when absent and may replace characters an MMS header cannot carry.
   */
  name?: string | null;
  /**
   * Standard base64 (RFC 4648 section 4, with padding) of the attachment bytes. At least one byte.
   */
  data: string;
}
/**
 * One stored MMS attachment with its bytes. Returned by `GET /devices/{deviceId}/media/{mediaId}`.
 */
export interface Media {
  id: string;
  deviceId: string;
  contentType: string;
  name: string | null;
  size: number;
  /**
   * Standard base64 of the bytes.
   */
  data: string;
  createdAt: Date;
}
/**
 * A single SMS or MMS message, sent or received. See data-model.md for the full lifecycle.
 */
export interface Sms {
  id: string;
  deviceId: string;
  smsBatchId?: string | null;
  message?: string | null;
  /**
   * MMS subject.
   */
  subject?: string | null;
  /**
   * Null or empty for SMS; at least one item for MMS.
   */
  attachments?: MmsAttachment[] | null;
  type: "SENT" | "RECEIVED";
  sender?: string | null;
  recipient?: string | null;
  /**
   * Lower-case. Lifecycle: `pending` -> `sent` -> `delivered`, or `pending` -> `failed`. An MMS is never reported `delivered`. For RECEIVED messages, status is `received`.
   */
  status: string;
  receivedAt?: Date | null;
  requestedAt?: Date | null;
  sentAt?: Date | null;
  deliveredAt?: Date | null;
  failedAt?: Date | null;
  errorCode?: string | null;
  errorMessage?: string | null;
  /**
   * Free-form per-SMS metadata. Used for `simNumber` etc.
   */
  metadata?: {
    [k: string]: unknown;
  } | null;
  createdAt: Date;
  updatedAt: Date;
}
/**
 * A logical grouping of one or more `Sms` rows produced by a single send call.
 */
export interface SmsBatch {
  id: string;
  deviceId: string;
  /**
   * The template used for the batch (bulk). Null for single sends.
   */
  message?: string | null;
  recipientCount?: number | null;
  recipientPreview?: string | null;
  status: "pending" | "completed" | "failed";
  error?: string | null;
  completedAt?: Date | null;
  successCount: number;
  failureCount: number;
  createdAt: Date;
  updatedAt: Date;
}
/**
 * Body of `POST /devices/:id/send-sms`. The SDK accepts either `message` (canonical) or `smsBody` (legacy alias). A message without attachments must be non-empty; the SDK rejects empty sends. With `attachments` it is sent as one MMS per recipient, and the text may be empty.
 */
export interface SendSmsInput {
  message?: string;
  /**
   * @minItems 1
   */
  recipients?: [string, ...string[]];
  /**
   * 1-based SIM slot index. The server rejects an out-of-range slot before storing any message.
   */
  simNumber?: number;
  /**
   * MMS subject. Only valid with `attachments`.
   */
  subject?: string;
  /**
   * Sends an MMS. At most 20 items and 5 MiB of decoded bytes in total; the phone also enforces its carrier's smaller limit. Requires a host with the SIMP command transport.
   *
   * @minItems 1
   * @maxItems 20
   */
  attachments?: [MmsAttachmentInput, ...MmsAttachmentInput[]];
  /**
   * Free-form host metadata, stored on each queued message's `metadata` together with `simNumber`, so status reports and webhooks can be matched to the host's own records.
   */
  metadata?: {};
  smsBody?: string;
  receivers?: string[];
}
/**
 * Body of `POST /devices/:id/send-bulk-sms`. `messageTemplate` is a per-batch label; each entry in `messages` can override with its own body and SIM. Entries are SMS only: one with `subject` or `attachments` is rejected with 400; send MMS with `send-sms`.
 */
export interface SendBulkSmsInput {
  messageTemplate: string;
  /**
   * @minItems 1
   */
  messages: [SendSmsInput, ...SendSmsInput[]];
}
/**
 * Result of a `send-sms` or `send-bulk-sms` call. The `fcm` block is the raw Firebase response, useful for debugging delivery.
 */
export interface SendSmsResult {
  smsBatchId: string;
  smsIds: string[];
  /**
   * Raw FCM response.
   */
  fcm?: {
    successCount?: number;
    failureCount?: number;
    responses?: {
      success?: boolean;
      messageId?: string | null;
      error?: {
        code?: string;
        message?: string;
      } | null;
    }[];
  };
}
/**
 * Body of `POST /devices/:id/receive-sms`. Called by the phone when it receives an SMS or MMS. `message` is required and non-empty unless `attachments` has at least one item.
 */
export interface ReceiveSmsInput {
  /**
   * Optional client-assigned message UUID for idempotent delivery retries.
   */
  smsId?: string;
  sender: string;
  /**
   * Text. For an MMS, its text parts joined with newlines; may be empty.
   */
  message?: string;
  /**
   * MMS subject.
   */
  subject?: string | null;
  /**
   * Non-text MMS parts. Same limits as sending: 20 items and 5 MiB decoded in total.
   *
   * @maxItems 20
   */
  attachments?: MmsAttachmentInput[];
  receivedAt?: Date;
  /**
   * Alternative to `receivedAt`; takes precedence if both are sent.
   */
  receivedAtInMillis?: number;
}
/**
 * Body of `PATCH /devices/:id/sms-status`. Phone reports lifecycle transitions for a previously-queued SMS.
 */
export interface UpdateSmsStatusInput {
  smsId: string;
  smsBatchId?: string;
  /**
   * Lower-case. See Sms.status.
   */
  status: "sent" | "delivered" | "failed" | "pending";
  sentAtInMillis?: number;
  deliveredAtInMillis?: number;
  failedAtInMillis?: number;
  errorCode?: string;
  errorMessage?: string;
}
/**
 * Pagination metadata. Page is 1-based.
 */
export interface PaginatedMeta {
  page: number;
  limit: number;
  total: number;
  totalPages: number;
}
/**
 * A page of `Sms` records.
 */
export interface PaginatedSms {
  meta: PaginatedMeta;
  data: Sms[];
}
/**
 * Result of `GET /devices/:id/sms-batch/:smsBatchId` — the batch and all its messages.
 */
export interface SmsBatchWithMessages {
  batch: SmsBatch;
  messages: Sms[];
}
/**
 * Aggregate counts returned by `GET /stats`.
 */
export interface Stats {
  totalSentSmsCount: number;
  totalReceivedSmsCount: number;
  totalDeviceCount: number;
}
/**
 * A subscriber that wants to be notified about events.
 */
export interface WebhookSubscription {
  id: string;
  isActive: boolean;
  /**
   * One or more of the events listed in webhooks.md.
   */
  events: string[];
  deliveryUrl: string;
  /**
   * HMAC-SHA256 secret. Write-only: accepted on create and update, stored to sign deliveries, never returned by the HTTP API.
   */
  signingSecret: string;
  successfulDeliveryCount: number;
  deliveryFailureCount: number;
  deliveryAttemptCount: number;
  lastDeliveryAttemptAt?: Date | null;
  lastDeliverySuccessAt?: Date | null;
  lastDeliveryFailureAt?: Date | null;
  createdAt: Date;
  updatedAt: Date;
}
/**
 * A single delivery attempt in the queue. Lifecycle: see spec/webhooks.md.
 */
export interface WebhookNotification {
  id: string;
  webhookSubscriptionId: string;
  event: string;
  /**
   * Event-specific payload. See webhooks.md for each event's shape.
   */
  payload: {
    [k: string]: unknown;
  };
  smsId?: string | null;
  deliveredAt?: Date | null;
  lastDeliveryAttemptAt?: Date | null;
  nextDeliveryAttemptAt?: Date | null;
  deliveryAttemptCount: number;
  deliveryAttemptAbortedAt?: Date | null;
  createdAt: Date;
  updatedAt: Date;
}
/**
 * A page of `WebhookNotification` records.
 */
export interface PaginatedNotifications {
  meta: PaginatedMeta;
  data: WebhookNotification[];
}

