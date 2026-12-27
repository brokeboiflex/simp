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
 *   - webhook_notifications: (webhookSubscriptionId ASC, deliveredAt ASC,
 *     nextDeliveryAttemptAt ASC) — per-subscription fair `claimDueNotifications`
 *   - webhook_notifications: (webhookSubscriptionId ASC, createdAt DESC),
 *     (event ASC, createdAt DESC) and (webhookSubscriptionId ASC, event ASC,
 *     createdAt DESC) — filtered `listNotifications`; unfiltered uses the
 *     automatic single-field createdAt index
 */

import { type Firestore, FieldValue, Timestamp } from "firebase-admin/firestore";
import type {
  ClaimDueWebhookOptions,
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
import { createHash, randomUUID } from "node:crypto";
import {
  isFirestoreNotFound,
  sanitizeFirestoreValue,
  stripUndefined,
  toDate,
} from "./conversions";

const SUBS = "webhook_subscriptions";
const NOTIFS = "webhook_notifications";
const firestoreWebhookInstances = new WeakMap<WebhookStore, Firestore>();

export function isNativeFirestoreWebhookStore(
  webhooks: WebhookStore | undefined,
  firestore: Firestore,
): boolean {
  return (
    Boolean(webhooks) && firestoreWebhookInstances.get(webhooks!) === firestore
  );
}

export function deterministicDeviceEventNotificationId(
  subscriptionId: string,
  eventId: string,
): string {
  const h = createHash("sha256")
    .update(
      `simp:device-event-webhook:${subscriptionId.toLowerCase()}:${eventId.toLowerCase()}`,
    )
    .digest("hex");
  const variantByte = ((parseInt(h.slice(16, 18), 16) & 0x3f) | 0x80)
    .toString(16)
    .padStart(2, "0");
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-5${h.slice(13, 16)}-${variantByte}${h.slice(18, 20)}-${h.slice(20, 32)}`;
}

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

function decodeNotifPayload(
  data: Record<string, unknown>,
): Record<string, unknown> {
  if (typeof data.payloadJson === "string") {
    const parsed = JSON.parse(data.payloadJson);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>;
    }
    return {};
  }
  return (data.payload as Record<string, unknown>) ?? {};
}

function fromNotifDoc(
  id: string,
  data: Record<string, unknown>,
): WebhookNotification {
  return {
    id,
    webhookSubscriptionId: String(data.webhookSubscriptionId),
    event: String(data.event),
    payload: decodeNotifPayload(data),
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
    const ref = subCol.doc(id);
    return firestore.runTransaction(async (tx) => {
      const snap = await tx.get(ref);
      if (!snap.exists) return null;
      const current = snap.data() ?? {};
      const patch = stripUndefined({ ...input, updatedAt: Timestamp.now() });
      tx.update(ref, patch);
      return fromSubDoc(snap.id, { ...current, ...patch });
    });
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
    try {
      await subCol.doc(id).update(patch);
    } catch (err) {
      if (isFirestoreNotFound(err)) return;
      throw err;
    }
  }

  // ── notifications (delivery queue) ──────────────────────────────────────
  async function createNotification(
    input: NewWebhookNotification,
  ): Promise<WebhookNotification> {
    const rawEventId = (
      input.payload as Record<string, unknown> | null | undefined
    )?.eventId;
    if (
      (input.smsId === null || input.smsId === undefined) &&
      typeof rawEventId === "string" &&
      rawEventId.length > 0
    ) {
      const detId = deterministicDeviceEventNotificationId(
        input.webhookSubscriptionId,
        rawEventId,
      );
      const ref = notifCol.doc(detId);
      return firestore.runTransaction(async (tx) => {
        const existing = await tx.get(ref);
        if (existing.exists) {
          return fromNotifDoc(existing.id, existing.data() ?? {});
        }
        const now = Timestamp.now();
        const doc = {
          webhookSubscriptionId: input.webhookSubscriptionId,
          event: input.event,
          payloadJson: JSON.stringify(sanitizeFirestoreValue(input.payload)),
          smsId: null,
          deliveredAt: null,
          lastDeliveryAttemptAt: null,
          nextDeliveryAttemptAt: input.nextDeliveryAttemptAt ?? now,
          deliveryAttemptCount: 0,
          deliveryAttemptAbortedAt: null,
          createdAt: now,
          updatedAt: now,
        };
        tx.set(ref, doc);
        return fromNotifDoc(detId, doc);
      });
    }
    const id = randomUUID();
    const now = Timestamp.now();
    const doc = {
      webhookSubscriptionId: input.webhookSubscriptionId,
      event: input.event,
      payloadJson: JSON.stringify(sanitizeFirestoreValue(input.payload)),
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
    const limit = Math.min(200, Math.max(1, opts.limit ?? 50));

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
    if (total === 0 || offset >= total) {
      return {
        meta: { page, limit, total, totalPages },
        data: [],
      };
    }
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
    if (limit <= 0) return [];
    const now = Timestamp.now();
    const snap = await notifCol
      .where("deliveredAt", "==", null)
      .where("nextDeliveryAttemptAt", "<=", now)
      .orderBy("nextDeliveryAttemptAt", "asc")
      .limit(Math.min(200, Math.max(limit * 2, limit)))
      .get();
    return snap.docs
      .filter((d) => {
        const data = d.data() ?? {};
        return data.deliveredAt == null && data.deliveryAttemptAbortedAt == null;
      })
      .slice(0, limit)
      .map((d) => fromNotifDoc(d.id, d.data() ?? {}));
  }

  async function claimDueNotifications(
    limit: number,
    leaseMs = 180_000,
    options?: ClaimDueWebhookOptions,
  ): Promise<WebhookNotification[]> {
    if (limit <= 0) return [];
    const cappedLimit = Math.min(200, Math.trunc(limit));
    if (cappedLimit <= 0) return [];
    const excluded = new Set(
      (options?.excludeSubscriptionIds ?? []).map((id) => id.toLowerCase()),
    );
    const subs = (await listSubscriptions()).filter(
      (s) => !excluded.has(s.id.toLowerCase()),
    );
    if (subs.length === 0) return [];

    const perSub = Math.min(
      200,
      Math.max(1, Math.trunc(options?.maxPerSubscription ?? cappedLimit)),
    );
    const now = Timestamp.now();
    const perSubBuckets: Array<
      Array<FirebaseFirestore.QueryDocumentSnapshot<FirebaseFirestore.DocumentData>>
    > = [];
    for (let offset = 0; offset < subs.length; offset += 32) {
      const batchSubs = subs.slice(offset, offset + 32);
      const batchBuckets = await Promise.all(
        batchSubs.map(async (sub) => {
          const snap = await notifCol
            .where("webhookSubscriptionId", "==", sub.id)
            .where("deliveredAt", "==", null)
            .where("nextDeliveryAttemptAt", "<=", now)
            .orderBy("nextDeliveryAttemptAt", "asc")
            .limit(Math.min(200, perSub * 2))
            .get();
          return snap.docs
            .filter((d) => {
              const data = d.data() ?? {};
              return (
                data.deliveredAt == null &&
                data.deliveryAttemptAbortedAt == null
              );
            })
            .slice(0, perSub);
        }),
      );
      for (const bucket of batchBuckets) {
        if (bucket.length > 0) perSubBuckets.push(bucket);
      }
    }
    if (perSubBuckets.length === 0) return [];

    const candidates: Array<
      FirebaseFirestore.QueryDocumentSnapshot<FirebaseFirestore.DocumentData>
    > = [];
    let pos = 0;
    while (candidates.length < cappedLimit) {
      const passDocs: Array<
        FirebaseFirestore.QueryDocumentSnapshot<FirebaseFirestore.DocumentData>
      > = [];
      for (const bucket of perSubBuckets) {
        if (pos < bucket.length) passDocs.push(bucket[pos]!);
      }
      if (passDocs.length === 0) break;
      passDocs.sort((a, b) => {
        const aData = a.data() ?? {};
        const bData = b.data() ?? {};
        const nextDiff =
          (toDate(aData.nextDeliveryAttemptAt)?.getTime() ?? 0) -
          (toDate(bData.nextDeliveryAttemptAt)?.getTime() ?? 0);
        if (nextDiff !== 0) return nextDiff;
        const createdDiff =
          (toDate(aData.createdAt)?.getTime() ?? 0) -
          (toDate(bData.createdAt)?.getTime() ?? 0);
        if (createdDiff !== 0) return createdDiff;
        return a.id.localeCompare(b.id);
      });
      for (const doc of passDocs) {
        candidates.push(doc);
        if (candidates.length >= cappedLimit) break;
      }
      pos++;
    }
    if (candidates.length === 0) return [];

    return firestore.runTransaction(async (tx) => {
      const txNow = Timestamp.now();
      const leaseUntil = Timestamp.fromMillis(txNow.toMillis() + leaseMs);
      const freshSnaps = await Promise.all(
        candidates.map((candidate) => tx.get(candidate.ref)),
      );
      const claimed: WebhookNotification[] = [];
      for (const fresh of freshSnaps) {
        if (!fresh.exists) continue;
        const data = fresh.data() ?? {};
        if (
          data.deliveredAt != null ||
          data.deliveryAttemptAbortedAt != null
        ) {
          continue;
        }
        const nextAt = toDate(data.nextDeliveryAttemptAt);
        if (!nextAt || nextAt.getTime() > txNow.toMillis()) {
          continue;
        }
        const leasePatch = {
          nextDeliveryAttemptAt: leaseUntil,
          updatedAt: txNow,
        };
        tx.update(fresh.ref, leasePatch);
        claimed.push(fromNotifDoc(fresh.id, { ...data, ...leasePatch }));
      }
      return claimed;
    });
  }

  async function updateNotification(
    id: string,
    input: WebhookNotificationUpdate,
  ): Promise<void> {
    const ref = notifCol.doc(id);
    await firestore.runTransaction(async (tx) => {
      const snap = await tx.get(ref);
      if (!snap.exists) return;
      const data = snap.data() ?? {};
      if (data.deliveredAt != null || data.deliveryAttemptAbortedAt != null) {
        return;
      }
      const patch = stripUndefined({ ...input, updatedAt: Timestamp.now() });
      tx.update(ref, patch);
    });
  }

  const store: WebhookStore = {
    createSubscription,
    getSubscription,
    listSubscriptions,
    updateSubscription,
    listActiveSubscriptionsForEvent,
    incrementSubscriptionDeliveryStats,
    createNotification,
    listNotifications,
    listDueNotifications,
    claimDueNotifications,
    updateNotification,
  };
  firestoreWebhookInstances.set(store, firestore);
  return store;
}
