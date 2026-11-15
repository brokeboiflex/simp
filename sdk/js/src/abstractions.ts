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
  fcmToken?: string;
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

export interface ListSmsOptions {
  type?: "sent" | "received" | "all";
  page?: number;
  limit?: number;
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
  getById(id: string): Promise<Sms | null>;
  update(id: string, input: SmsUpdate): Promise<Sms | null>;
  listByDevice(
    deviceId: string,
    opts?: ListSmsOptions,
  ): Promise<Paginated<Sms>>;
  listForBatch(batchId: string): Promise<Sms[]>;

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
