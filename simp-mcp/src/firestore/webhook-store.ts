/**
 * Firestore implementation of `WebhookStore` from
 * `sdk/js/src/abstractions.ts`.
 *
 * Collection layout:
 *   - `webhook_subscriptions/{subId}`  — admin-defined webhook endpoints.
 *   - `webhook_notifications/{notifId}` — delivery queue; one row per
 *                                         (event, subscription) pair.
 *
 * Required composite indexes (see firestore.indexes.json):
 *   - webhook_subscriptions: (isActive ASC, events ARRAY_CONTAINS) — `listActiveSubscriptionsForEvent`
 *   - webhook_notifications: (deliveredAt ASC, nextDeliveryAttemptAt ASC) — `listDueNotifications`
 *   - webhook_notifications: (webhookSubscriptionId ASC, createdAt DESC),
 *     (event ASC, createdAt DESC) and (webhookSubscriptionId ASC, event ASC,
 *     createdAt DESC) — filtered `listNotifications`; unfiltered uses the
 *     automatic single-field createdAt index
 */

import { type Firestore, FieldValue, Timestamp } from "firebase-admin/firestore";
import type {
  ListNotificationsOptions,
  NewWebhookNotification,
  NewWebhookSubscription,
  Paginated,
  WebhookNotification,
  WebhookNotificationUpdate,
  WebhookStore,
  WebhookSubscription,
  WebhookSubscriptionUpdate,
} from "@brokeboiflex/simp";
import { randomUUID } from "node:crypto";
import { stripUndefined, toDate } from "./conversions";

const SUBS = "webhook_subscriptions";
const NOTIFS = "webhook_notifications";

function fromSubDoc(
  id: string,
  data: Record<string, unknown>,
): WebhookSubscription {
  return {
    id,
    isActive: Boolean(data.isActive),
    events: Array.isArray(data.events) ? (data.events as string[]) : [],
    deliveryUrl: String(data.deliveryUrl ?? ""),
    signingSecret: String(data.signingSecret ?? ""),
    successfulDeliveryCount: Number(data.successfulDeliveryCount ?? 0),
    deliveryFailureCount: Number(data.deliveryFailureCount ?? 0),
    deliveryAttemptCount: Number(data.deliveryAttemptCount ?? 0),
    lastDeliveryAttemptAt: toDate(data.lastDeliveryAttemptAt),
    lastDeliverySuccessAt: toDate(data.lastDeliverySuccessAt),
    lastDeliveryFailureAt: toDate(data.lastDeliveryFailureAt),
    createdAt: toDate(data.createdAt) ?? new Date(),
    updatedAt: toDate(data.updatedAt) ?? new Date(),
  } as WebhookSubscription;
}

function fromNotifDoc(
  id: string,
  data: Record<string, unknown>,
): WebhookNotification {
  return {
    id,
    webhookSubscriptionId: String(data.webhookSubscriptionId),
    event: String(data.event),
    payload: (data.payload as Record<string, unknown>) ?? {},
    smsId: (data.smsId as string | null) ?? null,
    deliveredAt: toDate(data.deliveredAt),
    lastDeliveryAttemptAt: toDate(data.lastDeliveryAttemptAt),
    nextDeliveryAttemptAt: toDate(data.nextDeliveryAttemptAt),
    deliveryAttemptCount: Number(data.deliveryAttemptCount ?? 0),
    deliveryAttemptAbortedAt: toDate(data.deliveryAttemptAbortedAt),
    createdAt: toDate(data.createdAt) ?? new Date(),
    updatedAt: toDate(data.updatedAt) ?? new Date(),
  } as WebhookNotification;
}

export function createWebhookStore(firestore: Firestore): WebhookStore {
  const subCol = firestore.collection(SUBS);
  const notifCol = firestore.collection(NOTIFS);

  // ── subscriptions ──────────────────────────────────────────────────────
  async function createSubscription(
    input: NewWebhookSubscription,
  ): Promise<WebhookSubscription> {
    const id = randomUUID();
    const now = Timestamp.now();
    const doc = {
      isActive: input.isActive ?? true,
      events: input.events,
      deliveryUrl: input.deliveryUrl,
      signingSecret: input.signingSecret,
      successfulDeliveryCount: 0,
      deliveryFailureCount: 0,
      deliveryAttemptCount: 0,
      lastDeliveryAttemptAt: null,
      lastDeliverySuccessAt: null,
      lastDeliveryFailureAt: null,
      createdAt: now,
      updatedAt: now,
    };
    await subCol.doc(id).set(doc);
    return fromSubDoc(id, doc);
  }

  async function getSubscription(
    id: string,
  ): Promise<WebhookSubscription | null> {
    const snap = await subCol.doc(id).get();
    return snap.exists ? fromSubDoc(snap.id, snap.data() ?? {}) : null;
  }

  async function listSubscriptions(): Promise<WebhookSubscription[]> {
    const snap = await subCol.orderBy("createdAt", "desc").get();
    return snap.docs.map((d) => fromSubDoc(d.id, d.data() ?? {}));
  }

  async function updateSubscription(
    id: string,
    input: WebhookSubscriptionUpdate,
  ): Promise<WebhookSubscription | null> {
    const patch = stripUndefined({ ...input, updatedAt: Timestamp.now() });
    await subCol.doc(id).set(patch, { merge: true });
    return getSubscription(id);
  }

  async function listActiveSubscriptionsForEvent(
    event: string,
  ): Promise<WebhookSubscription[]> {
    // Composite query: `isActive == true` AND `events` array-contains `event`.
    // Requires the (isActive, events) composite index.
    const snap = await subCol
      .where("isActive", "==", true)
      .where("events", "array-contains", event)
      .get();
    return snap.docs.map((d) => fromSubDoc(d.id, d.data() ?? {}));
  }

  async function incrementSubscriptionDeliveryStats(
    id: string,
    ok: boolean,
  ): Promise<void> {
    const now = Timestamp.now();
    const patch: Record<string, unknown> = {
      deliveryAttemptCount: FieldValue.increment(1),
      lastDeliveryAttemptAt: now,
      updatedAt: now,
    };
    if (ok) {
      patch.successfulDeliveryCount = FieldValue.increment(1);
      patch.lastDeliverySuccessAt = now;
    } else {
      patch.deliveryFailureCount = FieldValue.increment(1);
      patch.lastDeliveryFailureAt = now;
    }
    await subCol.doc(id).set(patch, { merge: true });
  }

  // ── notifications (delivery queue) ──────────────────────────────────────
  async function createNotification(
    input: NewWebhookNotification,
  ): Promise<WebhookNotification> {
    const id = randomUUID();
    const now = Timestamp.now();
    const doc = {
      webhookSubscriptionId: input.webhookSubscriptionId,
      event: input.event,
      payload: input.payload,
      smsId: input.smsId ?? null,
      deliveredAt: null,
      lastDeliveryAttemptAt: null,
      nextDeliveryAttemptAt: input.nextDeliveryAttemptAt ?? now,
      deliveryAttemptCount: 0,
      deliveryAttemptAbortedAt: null,
      createdAt: now,
      updatedAt: now,
    };
    await notifCol.doc(id).set(doc);
    return fromNotifDoc(id, doc);
  }

  async function listNotifications(
    opts: ListNotificationsOptions = {},
  ): Promise<Paginated<WebhookNotification>> {
    const page = Math.max(1, opts.page ?? 1);
    const limit = Math.min(100, Math.max(1, opts.limit ?? 50));

    // Build a base query with optional filters. No orderBy yet — needed
    // for the count() aggregation to work.
    let query =
      notifCol as FirebaseFirestore.Query<FirebaseFirestore.DocumentData>;
    if (opts.webhookSubscriptionId) {
      query = query.where(
        "webhookSubscriptionId",
        "==",
        opts.webhookSubscriptionId,
      );
    }
    if (opts.event) {
      query = query.where("event", "==", opts.event);
    }
    const countSnap = await query.count().get();
    const total = countSnap.data().count;
    const totalPages = total === 0 ? 0 : Math.ceil(total / limit);

    const offset = (page - 1) * limit;
    const pagedQuery = query.orderBy("createdAt", "desc").limit(limit);
    const finalQuery = offset > 0 ? pagedQuery.offset(offset) : pagedQuery;
    const snap = await finalQuery.get();

    return {
      meta: { page, limit, total, totalPages },
      data: snap.docs.map((d) => fromNotifDoc(d.id, d.data() ?? {})),
    };
  }

  async function listDueNotifications(
    limit: number,
  ): Promise<WebhookNotification[]> {
    // We deliberately keep this query narrow: "deliveredAt == null AND
    // nextDeliveryAttemptAt <= now". The SDK's delivery loop checks
    // `deliveryAttemptAbortedAt` and `sub.isActive` per row in memory,
    // since Firestore can't express the three-way inequality cheaply.
    const now = Timestamp.now();
    const snap = await notifCol
      .where("deliveredAt", "==", null)
      .where("nextDeliveryAttemptAt", "<=", now)
      .orderBy("nextDeliveryAttemptAt", "asc")
      .limit(limit)
      .get();
    return snap.docs.map((d) => fromNotifDoc(d.id, d.data() ?? {}));
  }

  async function updateNotification(
    id: string,
    input: WebhookNotificationUpdate,
  ): Promise<void> {
    const patch = stripUndefined({ ...input, updatedAt: Timestamp.now() });
    await notifCol.doc(id).set(patch, { merge: true });
  }

  return {
    createSubscription,
    getSubscription,
    listSubscriptions,
    updateSubscription,
    listActiveSubscriptionsForEvent,
    incrementSubscriptionDeliveryStats,
    createNotification,
    listNotifications,
    listDueNotifications,
    updateNotification,
  };
}
