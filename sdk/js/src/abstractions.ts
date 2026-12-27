/**
 * Authoritative interface contracts for Anytech Sender backend SDKs.
 *
 * Every backend SDK (Bun, Python, Go, Rust, ...) MUST implement `Stores`
 * against whatever storage it prefers. The Android app talks to whichever
 * SDK you point it at — it doesn't know or care which storage the SDK uses.
 *
 * The Drizzle + Postgres adapter lives in `adapters/drizzle/`. To add a
 * different backend (e.g. Kysely on MySQL, raw SQL on SQLite, in-memory
 * for tests), implement `Stores` against it and pass the result to
 * `createSender({ stores, ... })`.
 *
 * ─────────────────────────────────────────────────────────────────────────
 * AUTHORITATIVE SOURCE OF TRUTH: /spec/storage-contract.md
 * ─────────────────────────────────────────────────────────────────────────
 * This file is the TypeScript expression of the storage contract. If the
 * two disagree, /spec/ wins and this file must be updated to match. Do not
 * edit one without updating the other in the same patch.
 *
 * Adding another language SDK? Port /spec/data-model.md and
 * /spec/storage-contract.md to your language's idioms; do not have your
 * SDK read these TypeScript files.
 */

import type {
  Device,
  Media,
  MmsAttachment,
  Paginated,
  Sms,
  SmsBatch,
  WebhookNotification,
  WebhookSubscription,
} from "./domain.js";

export interface NewDevice {
  enabled: boolean;
  fcmToken: string;
  apiKeyHash: string;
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

export interface DeviceUpdate {
  enabled?: boolean;
  /** Only ever `null`: an admin disable revokes the device key (spec/auth.md#revocation). */
  apiKeyHash?: null;
  fcmToken?: string | null;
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

export interface NewSmsBatch {
  deviceId: string;
  message: string | null;
  recipientCount: number | null;
  recipientPreview: string | null;
  status?: string;
}

export interface SmsBatchUpdate {
  status?: string;
  error?: string | null;
  completedAt?: Date | null;
  successCount?: number;
  failureCount?: number;
}

export interface NewSms {
  id?: string;
  deviceId: string;
  smsBatchId?: string | null;
  message: string | null;
  subject?: string | null;
  /** As returned by `saveMedia`. */
  attachments?: MmsAttachment[] | null;
  type: Sms["type"];
  recipient?: string | null;
  sender?: string | null;
  status?: string;
  metadata?: Record<string, unknown> | null;
  receivedAt?: Date | null;
  requestedAt?: Date | null;
}

export interface ReceiveInboundSmsInput {
  id: string;
  explicitSmsId: boolean;
  deduplicateByTimestamp: boolean;
  deviceId: string;
  sender: string;
  message: string;
  subject: string | null;
  attachments: MmsAttachment[] | null;
  receivedAt: Date;
  atomicWebhookEvent?: string;
}

export interface ReceiveInboundSmsResult {
  sms: Sms;
  created: boolean;
  webhooksEnqueued?: boolean;
}

export interface NewMedia {
  deviceId: string;
  /** Lowercase. */
  contentType: string;
  name: string | null;
  /** At least one byte. */
  data: Uint8Array;
}

/**
 * The storage contract's `Media`: the wire `Media` with raw bytes in `data`
 * instead of base64.
 */
export type StoredMedia = Omit<Media, "data"> & { data: Uint8Array };

export interface SmsUpdate {
  status?: string;
  sentAt?: Date | null;
  deliveredAt?: Date | null;
  failedAt?: Date | null;
  errorCode?: string | null;
  errorMessage?: string | null;
}

export interface TransitionSmsStatusInput {
  deviceId: string;
  smsId: string;
  requestedBatchId: string | null;
  status: "pending" | "sent" | "delivered" | "failed";
  patch: SmsUpdate;
  sentAt?: Date;
  onlyFromPending?: boolean;
  atomicWebhookEvent?: string;
}

export interface TransitionSmsStatusResult {
  sms: Sms;
  transitioned: boolean;
  webhooksEnqueued?: boolean;
}

export interface ListSmsOptions {
  type?: "sent" | "received" | "all";
  page?: number;
  limit?: number;
}

export interface StalePendingSmsCursor {
  createdAt: Date;
  id: string;
}

export interface NewWebhookSubscription {
  events: string[];
  deliveryUrl: string;
  signingSecret: string;
  isActive?: boolean;
}

export interface WebhookSubscriptionUpdate {
  isActive?: boolean;
  events?: string[];
  deliveryUrl?: string;
  signingSecret?: string;
}

export interface NewWebhookNotification {
  webhookSubscriptionId: string;
  event: string;
  payload: Record<string, unknown>;
  smsId?: string | null;
  nextDeliveryAttemptAt?: Date | null;
}

export interface WebhookNotificationUpdate {
  deliveredAt?: Date | null;
  lastDeliveryAttemptAt?: Date | null;
  nextDeliveryAttemptAt?: Date | null;
  deliveryAttemptCount?: number;
  deliveryAttemptAbortedAt?: Date | null;
}

export interface ListNotificationsOptions {
  page?: number;
  limit?: number;
  webhookSubscriptionId?: string;
  event?: string;
}

export interface ClaimDueWebhookOptions {
  maxPerSubscription?: number;
  excludeSubscriptionIds?: string[];
}

export interface StatsTotals {
  totalSent: number;
  totalReceived: number;
  totalDevices: number;
}

/** Owns device records. */
export interface DeviceStore {
  create(input: NewDevice): Promise<Device>;
  getById(id: string): Promise<Device | null>;
  /** Used by `x-api-key` verification. Hash is SHA-256. */
  getByApiKeyHash(apiKeyHash: string): Promise<Device | null>;
  update(id: string, input: DeviceUpdate): Promise<Device | null>;
  list(): Promise<Device[]>;
  incrementSentCount(id: string, by: number): Promise<void>;
  incrementReceivedCount(id: string, by: number): Promise<void>;
  totals(): Promise<StatsTotals>;
}

/** Owns SMS batches and individual SMS messages. */
export interface SmsStore {
  // batches
  createBatch(input: NewSmsBatch): Promise<SmsBatch>;
  getBatchById(id: string): Promise<SmsBatch | null>;
  updateBatch(id: string, input: SmsBatchUpdate): Promise<SmsBatch | null>;

  // messages
  create(input: NewSms): Promise<Sms>;
  /**
   * Optional atomic inbound SMS/MMS persistence in a single storage transaction:
   * locks the owning `Device`, deduplicates phone retries, inserts the `RECEIVED`
   * `Sms` row, increments `device.receivedSmsCount`, and (when paired with the
   * same transactional `WebhookStore`) enqueues matching `WebhookNotification` rows.
   */
  receiveInbound?(
    input: ReceiveInboundSmsInput,
  ): Promise<ReceiveInboundSmsResult>;
  /**
   * Returns true only when `webhooks` is the native unaltered `WebhookStore`
   * sharing the exact transactional database handle with this `SmsStore`.
   */
  canEnqueueWebhooksWith?(webhooks: WebhookStore): boolean;
  /**
   * Optional atomic batch + message insert in a single storage transaction so a
   * transient storage failure during persistence rolls back cleanly without
   * leaving partially inserted `pending` rows. Falls back to `createBatch` +
   * `create` when omitted.
   */
  createBatchWithMessages?(
    batch: NewSmsBatch,
    messages: NewSms[],
  ): Promise<{ batch: SmsBatch; messages: Sms[] }>;
  getById(id: string): Promise<Sms | null>;
  update(id: string, input: SmsUpdate): Promise<Sms | null>;
  /**
   * Optional atomic status transition + batch rollup. Transactional adapters implement this
   * to prevent lost updates or duplicate webhook emissions across concurrent workers.
   */
  transitionStatus?(
    input: TransitionSmsStatusInput,
  ): Promise<TransitionSmsStatusResult>;
  listByDevice(
    deviceId: string,
    opts?: ListSmsOptions,
  ): Promise<Paginated<Sms>>;
  listForBatch(batchId: string): Promise<Sms[]>;
  /**
   * Optional indexed lookup of outbound (`type = "SENT"`) `Sms` rows for
   * `deviceId` still in `status = "pending"` whose `COALESCE(requestedAt,
   * createdAt) <= olderThan`, ordered by `(createdAt ASC, id ASC)` (default limit
   * 200). When `cursor` is provided, returns rows strictly after
   * `(cursor.createdAt, cursor.id)` so the gateway's `DISPATCH_INTERRUPTED` sweep
   * can paginate past 500+ older command-backed `pending` rows without starving
   * newer orphaned sends.
   */
  listStalePendingSent?(
    deviceId: string,
    olderThan: Date,
    limit?: number,
    cursor?: StalePendingSmsCursor,
  ): Promise<Sms[]>;
  /**
   * Optional cross-process live-dispatch guard held from before `SmsBatch`/`Sms`
   * rows are inserted until command queueing finishes. Automatically released by
   * the database when the session ends or the process crashes.
   */
  acquireDispatchGuard?(deviceId: string): Promise<() => Promise<void>>;
  /**
   * Optional non-blocking check returning `true` when any live process holds
   * `acquireDispatchGuard(deviceId)`.
   */
  hasActiveDispatch?(deviceId: string): Promise<boolean>;

  // media
  /** Storage assigns `id` and `createdAt` and sets `size` to the byte length. */
  saveMedia(input: NewMedia): Promise<MmsAttachment>;
  /** Callers check `deviceId` before returning it. */
  getMedia(id: string): Promise<StoredMedia | null>;
}

/** Owns webhook subscriptions and the per-event delivery queue. */
export interface WebhookStore {
  // subscriptions
  createSubscription(
    input: NewWebhookSubscription,
  ): Promise<WebhookSubscription>;
  getSubscription(id: string): Promise<WebhookSubscription | null>;
  listSubscriptions(): Promise<WebhookSubscription[]>;
  updateSubscription(
    id: string,
    input: WebhookSubscriptionUpdate,
  ): Promise<WebhookSubscription | null>;
  listActiveSubscriptionsForEvent(
    event: string,
  ): Promise<WebhookSubscription[]>;
  incrementSubscriptionDeliveryStats(id: string, ok: boolean): Promise<void>;

  // notifications (delivery queue)
  createNotification(
    input: NewWebhookNotification,
  ): Promise<WebhookNotification>;
  listNotifications(
    opts?: ListNotificationsOptions,
  ): Promise<Paginated<WebhookNotification>>;
  listDueNotifications(limit: number): Promise<WebhookNotification[]>;
  /**
   * Optional atomic lease over due notifications so concurrent delivery workers do not
   * double-deliver the same notification, with per-subscription fairness options so one
   * slow or saturated subscriber cannot monopolize the claim window.
   */
  claimDueNotifications?(
    limit: number,
    leaseMs?: number,
    options?: ClaimDueWebhookOptions,
  ): Promise<WebhookNotification[]>;
  updateNotification(
    id: string,
    input: WebhookNotificationUpdate,
  ): Promise<void>;
}

export interface Stores {
  devices: DeviceStore;
  sms: SmsStore;
  webhooks: WebhookStore;
}
