import type {
  ListNotificationsOptions,
  NewWebhookSubscription,
  WebhookStore,
  WebhookSubscriptionUpdate,
  WebhookNotificationUpdate,
} from "./abstractions.js";
import type {
  Paginated,
  WebhookNotification,
  WebhookSubscription,
} from "./domain.js";
import type { DeviceEvent } from "./core/control.js";
import { badRequest, notFound } from "./errors.js";
import { canonicalId, hasInvalidText, isUuid } from "./utils.js";

export const WebhookEvent = {
  MESSAGE_RECEIVED: "message.received",
  MESSAGE_SENT: "message.sent",
  MESSAGE_DELIVERED: "message.delivered",
  MESSAGE_FAILED: "message.failed",
  MESSAGE_STATUS: "message.status",
  NOTIFICATIONS_POSTED: "notifications.posted",
  NOTIFICATIONS_REMOVED: "notifications.removed",
  SIGNALS_STATUS: "signals.status",
  VOICE_CALL: "voice.call",
  VOICE_HEALTH: "voice.health",
  SCREEN_SESSION: "screen.session",
} as const;
export type WebhookEventValue =
  (typeof WebhookEvent)[keyof typeof WebhookEvent];

function validateDeliveryUrl(value: unknown): string {
  if (
    typeof value !== "string" ||
    value.trim().length === 0 ||
    value !== value.trim() ||
    /[\r\n\0]/.test(value) ||
    hasInvalidText(value)
  ) {
    throw badRequest("deliveryUrl must be a valid http or https URL");
  }
  let parsed: URL;
  try {
    parsed = new URL(value);
  } catch {
    throw badRequest("deliveryUrl must be a valid http or https URL");
  }
  if (
    (parsed.protocol !== "http:" && parsed.protocol !== "https:") ||
    !parsed.hostname
  ) {
    throw badRequest("deliveryUrl must be a valid http or https URL");
  }
  return value;
}

function validateSigningSecret(value: unknown): string {
  if (
    typeof value !== "string" ||
    value.trim().length === 0 ||
    hasInvalidText(value)
  ) {
    throw badRequest("signingSecret must be a non-empty string");
  }
  return value;
}

function validateWebhookEvents(value: unknown): string[] {
  if (
    !Array.isArray(value) ||
    value.length === 0 ||
    value.some(
      (x) => typeof x !== "string" || x.trim().length === 0 || hasInvalidText(x),
    )
  ) {
    throw badRequest("events must be a non-empty array of non-empty strings");
  }
  return [...value];
}

export async function createWebhook(
  webhooks: WebhookStore,
  input: NewWebhookSubscription,
): Promise<WebhookSubscription> {
  if (!input || typeof input !== "object" || Array.isArray(input)) {
    throw badRequest("Expected object");
  }
  const deliveryUrl = validateDeliveryUrl(input.deliveryUrl);
  const signingSecret = validateSigningSecret(input.signingSecret);
  const events = validateWebhookEvents(input.events);
  if (input.isActive !== undefined && typeof input.isActive !== "boolean") {
    throw badRequest("isActive must be a boolean");
  }
  return webhooks.createSubscription({
    deliveryUrl,
    signingSecret,
    events,
    ...(input.isActive !== undefined ? { isActive: input.isActive } : {}),
  });
}

export async function listWebhooks(
  webhooks: WebhookStore,
): Promise<WebhookSubscription[]> {
  return webhooks.listSubscriptions();
}

export async function getWebhook(
  webhooks: WebhookStore,
  id: string,
): Promise<WebhookSubscription | null> {
  if (!isUuid(id)) return null;
  return webhooks.getSubscription(canonicalId(id));
}

export async function updateWebhook(
  webhooks: WebhookStore,
  id: string,
  input: WebhookSubscriptionUpdate,
): Promise<WebhookSubscription> {
  if (!isUuid(id)) throw badRequest("Invalid webhook id");
  if (!input || typeof input !== "object" || Array.isArray(input)) {
    throw badRequest("Expected object");
  }
  const patch: WebhookSubscriptionUpdate = {};
  if (input.deliveryUrl !== undefined) {
    patch.deliveryUrl = validateDeliveryUrl(input.deliveryUrl);
  }
  if (input.signingSecret !== undefined) {
    patch.signingSecret = validateSigningSecret(input.signingSecret);
  }
  if (input.events !== undefined) {
    patch.events = validateWebhookEvents(input.events);
  }
  if (input.isActive !== undefined) {
    if (typeof input.isActive !== "boolean") {
      throw badRequest("isActive must be a boolean");
    }
    patch.isActive = input.isActive;
  }
  const updated = await webhooks.updateSubscription(canonicalId(id), patch);
  if (!updated) throw notFound("Webhook not found");
  return updated;
}

export async function listNotifications(
  webhooks: WebhookStore,
  opts: ListNotificationsOptions = {},
): Promise<Paginated<WebhookNotification>> {
  if (opts.event !== undefined && (typeof opts.event !== "string" || hasInvalidText(opts.event))) {
    throw badRequest("Invalid event");
  }
  if (opts.webhookSubscriptionId != null) {
    if (!isUuid(opts.webhookSubscriptionId)) {
      throw badRequest("webhookSubscriptionId must be a UUID");
    }
    return webhooks.listNotifications({
      ...opts,
      webhookSubscriptionId: canonicalId(opts.webhookSubscriptionId),
    });
  }
  return webhooks.listNotifications(opts);
}

/**
 * Persist a webhook notification row for each active subscriber matching the event.
 * The delivery scheduler (see `startWebhookDelivery`) picks them up and POSTs.
 */
export async function enqueueWebhook(
  webhooks: WebhookStore,
  event: string,
  smsId: string,
): Promise<void> {
  if (!webhooks || typeof webhooks.listActiveSubscriptionsForEvent !== "function") {
    return;
  }
  const subscribers = await webhooks.listActiveSubscriptionsForEvent(event);
  if (subscribers.length === 0) return;
  const now = new Date();
  const targetSmsId = canonicalId(smsId);
  for (const sub of subscribers) {
    await webhooks.createNotification({
      webhookSubscriptionId: sub.id,
      event,
      payload: { event, smsId: targetSmsId },
      smsId: targetSmsId,
      nextDeliveryAttemptAt: now,
    });
  }
}

/**
 * Persist a webhook notification row for each active subscriber matching a
 * SIMP device control event (`spec/webhooks.md`).
 */
export async function enqueueDeviceEventWebhook(
  webhooks: WebhookStore,
  deviceId: string,
  event: DeviceEvent,
  options?: { deduplicate?: boolean },
): Promise<void> {
  if (!webhooks || typeof webhooks.listActiveSubscriptionsForEvent !== "function") {
    return;
  }
  const subscribers = await webhooks.listActiveSubscriptionsForEvent(event.type);
  if (subscribers.length === 0) return;
  const now = new Date();
  const targetEventId = canonicalId(event.id);
  const payload = {
    event: event.type,
    deviceId: canonicalId(deviceId),
    eventId: event.id,
    sequence: event.sequence,
    data: event.data,
    createdAt: event.createdAt,
  };
  for (const sub of subscribers) {
    if (
      options?.deduplicate &&
      typeof webhooks.listNotifications === "function"
    ) {
      const existing = await webhooks.listNotifications({
        webhookSubscriptionId: sub.id,
        event: event.type,
        limit: 200,
      });
      const alreadyQueued = existing.data.some((n) => {
        const p = n.payload as Record<string, unknown> | null | undefined;
        return (
          typeof p?.eventId === "string" &&
          canonicalId(p.eventId) === targetEventId
        );
      });
      if (alreadyQueued) continue;
    }
    await webhooks.createNotification({
      webhookSubscriptionId: sub.id,
      event: event.type,
      payload,
      smsId: null,
      nextDeliveryAttemptAt: now,
    });
  }
}

async function hmacSha256Hex(secret: string, payload: string): Promise<string> {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey(
    "raw",
    enc.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const sig = await crypto.subtle.sign("HMAC", key, enc.encode(payload));
  return Array.from(new Uint8Array(sig))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

const BACKOFF_SECONDS = [30, 120, 600, 3600, 21600] as const;
const MAX_ATTEMPTS = 6;
export const WEBHOOK_LEASE_MS = 180_000;
const WEBHOOK_DELIVERY_CONCURRENCY = 32;
const WEBHOOK_PER_SUBSCRIPTION_CONCURRENCY = 4;
const WEBHOOK_MAX_CLAIM_PER_SUBSCRIPTION =
  WEBHOOK_PER_SUBSCRIPTION_CONCURRENCY * 2;
const WEBHOOK_MAX_IN_FLIGHT_WINDOW = 96;
const WEBHOOK_FAST_REFILL_MS = 10;

/**
 * Interleaves notifications round-robin across distinct `webhookSubscriptionId`s
 * so a burst of deliveries for one slow/hanging subscriber cannot head-of-line
 * block other subscribers queued behind it.
 */
export function interleaveNotificationsBySubscription(
  due: ReadonlyArray<WebhookNotification>,
): WebhookNotification[] {
  if (due.length <= 1) return [...due];
  const buckets = new Map<string, WebhookNotification[]>();
  for (const notif of due) {
    let bucket = buckets.get(notif.webhookSubscriptionId);
    if (!bucket) {
      bucket = [];
      buckets.set(notif.webhookSubscriptionId, bucket);
    }
    bucket.push(notif);
  }
  if (buckets.size <= 1) return [...due];
  const out: WebhookNotification[] = [];
  const queues = [...buckets.values()];
  let pos = 0;
  while (out.length < due.length) {
    let progressed = false;
    for (const q of queues) {
      if (pos < q.length) {
        out.push(q[pos]!);
        progressed = true;
      }
    }
    if (!progressed) break;
    pos++;
  }
  return out;
}

async function deliverOne(
  webhooks: WebhookStore,
  notification: WebhookNotification,
  sub: WebhookSubscription,
): Promise<boolean> {
  if (
    notification.deliveredAt != null ||
    notification.deliveryAttemptAbortedAt != null
  ) {
    return false;
  }
  let ok = false;
  try {
    const body = JSON.stringify(notification.payload);
    const signature = await hmacSha256Hex(sub.signingSecret, body);
    const res = await fetch(sub.deliveryUrl, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Anytech-Signature": signature,
        "X-Anytech-Event": notification.event,
      },
      body,
      redirect: "manual",
      signal: AbortSignal.timeout(10_000),
    });
    ok = res.ok;
    await res.body?.cancel().catch(() => {});
  } catch {
    ok = false;
  }

  const now = new Date();
  const attempt = notification.deliveryAttemptCount + 1;
  const update: WebhookNotificationUpdate = {
    deliveryAttemptCount: attempt,
    lastDeliveryAttemptAt: now,
  };
  if (ok) {
    update.deliveredAt = now;
    update.nextDeliveryAttemptAt = null;
    await webhooks.updateNotification(notification.id, update);
  } else {
    if (attempt >= MAX_ATTEMPTS) {
      update.deliveryAttemptAbortedAt = now;
      update.nextDeliveryAttemptAt = null;
    } else {
      update.nextDeliveryAttemptAt = new Date(
        Date.now() + BACKOFF_SECONDS[attempt - 1] * 1000,
      );
    }
    await webhooks.updateNotification(notification.id, update);
  }

  await webhooks.incrementSubscriptionDeliveryStats(sub.id, ok);
  return ok;
}

/**
 * Start the webhook delivery scheduler. Returns a stop function.
 * Polls for notifications whose `nextDeliveryAttemptAt <= now()` and POSTs them.
 */
export function startWebhookDelivery(
  webhooks: WebhookStore,
  intervalMs = 5_000,
): () => void {
  const effectiveIntervalMs =
    typeof intervalMs === "number" && Number.isFinite(intervalMs)
      ? Math.max(50, Math.trunc(intervalMs))
      : 5_000;
  let stopped = false;
  let timer: ReturnType<typeof setTimeout> | undefined;
  let timerDueAt = 0;
  let tickRunning = false;
  let refillRequested = false;
  let windowSaturated = false;
  const subsWithMoreDue = new Set<string>();
  const hasAtomicClaim = typeof webhooks.claimDueNotifications === "function";

  let inFlightTotal = 0;
  const inFlightBySub = new Map<string, number>();
  const inFlightIds = new Set<string>();
  const pendingQueue: WebhookNotification[] = [];
  let pumping = false;

  const queuedOrActiveCount = (subId: string): number => {
    let count = inFlightBySub.get(subId) ?? 0;
    for (const n of pendingQueue) {
      if (n.webhookSubscriptionId === subId) count++;
    }
    return count;
  };

  const getSaturatedSubscriptions = (): string[] => {
    const counts = new Map<string, number>(inFlightBySub);
    for (const n of pendingQueue) {
      counts.set(
        n.webhookSubscriptionId,
        (counts.get(n.webhookSubscriptionId) ?? 0) + 1,
      );
    }
    const saturated: string[] = [];
    for (const [subId, count] of counts) {
      if (count >= WEBHOOK_PER_SUBSCRIPTION_CONCURRENCY) {
        saturated.push(subId);
      }
    }
    return saturated;
  };

  const scheduleTick = (delayMs: number) => {
    if (stopped) return;
    if (tickRunning) {
      if (delayMs <= WEBHOOK_FAST_REFILL_MS) {
        refillRequested = true;
      }
      return;
    }
    const targetDueAt = Date.now() + delayMs;
    if (timer !== undefined) {
      if (timerDueAt <= targetDueAt + 2) return;
      clearTimeout(timer);
    }
    timerDueAt = targetDueAt;
    timer = setTimeout(tick, delayMs);
  };

  const processOne = async (notif: WebhookNotification) => {
    if (
      stopped ||
      notif.deliveredAt != null ||
      notif.deliveryAttemptAbortedAt != null
    ) {
      return;
    }
    try {
      const sub = await webhooks.getSubscription(notif.webhookSubscriptionId);
      if (!sub || !sub.isActive) {
        await webhooks.updateNotification(notif.id, {
          nextDeliveryAttemptAt: null,
        });
        return;
      }
      await deliverOne(webhooks, notif, sub);
    } catch (err) {
      console.error("webhook notification delivery failed:", err);
    }
  };

  const pump = () => {
    if (pumping || stopped) return;
    pumping = true;
    try {
      while (
        !stopped &&
        inFlightTotal < WEBHOOK_DELIVERY_CONCURRENCY &&
        pendingQueue.length > 0
      ) {
        let pickIdx = -1;
        for (let i = 0; i < pendingQueue.length; i++) {
          const subId = pendingQueue[i]!.webhookSubscriptionId;
          if ((inFlightBySub.get(subId) ?? 0) < WEBHOOK_PER_SUBSCRIPTION_CONCURRENCY) {
            pickIdx = i;
            break;
          }
        }
        if (pickIdx === -1) break;
        const [notif] = pendingQueue.splice(pickIdx, 1) as [WebhookNotification];
        const subId = notif.webhookSubscriptionId;
        inFlightTotal++;
        inFlightBySub.set(subId, (inFlightBySub.get(subId) ?? 0) + 1);
        void processOne(notif).finally(() => {
          inFlightTotal--;
          const rem = (inFlightBySub.get(subId) ?? 1) - 1;
          if (rem <= 0) inFlightBySub.delete(subId);
          else inFlightBySub.set(subId, rem);
          inFlightIds.delete(notif.id);
          if (!stopped) {
            pump();
            if (
              (subsWithMoreDue.has(subId) || windowSaturated) &&
              queuedOrActiveCount(subId) < WEBHOOK_PER_SUBSCRIPTION_CONCURRENCY &&
              inFlightIds.size < WEBHOOK_MAX_IN_FLIGHT_WINDOW
            ) {
              subsWithMoreDue.delete(subId);
              windowSaturated = false;
              scheduleTick(WEBHOOK_FAST_REFILL_MS);
            }
          }
        });
      }
    } finally {
      pumping = false;
    }
  };

  const tick = async () => {
    timer = undefined;
    timerDueAt = 0;
    if (stopped || tickRunning) return;
    tickRunning = true;
    refillRequested = false;
    try {
      const remaining = WEBHOOK_MAX_IN_FLIGHT_WINDOW - inFlightIds.size;
      if (remaining > 0) {
        const saturatedSubs = getSaturatedSubscriptions();
        let fresh: WebhookNotification[];
        if (hasAtomicClaim) {
          const due = await webhooks.claimDueNotifications!(
            remaining,
            WEBHOOK_LEASE_MS,
            {
              maxPerSubscription: WEBHOOK_MAX_CLAIM_PER_SUBSCRIPTION,
              excludeSubscriptionIds: saturatedSubs,
            },
          );
          fresh = due
            .filter((n) => !inFlightIds.has(n.id))
            .slice(0, remaining);
        } else {
          const saturatedSet = new Set(saturatedSubs);
          const due = await webhooks.listDueNotifications(500);
          const perSubCounts = new Map<string, number>();
          const perSubHasMore = new Set<string>();
          const capped: WebhookNotification[] = [];
          for (const n of due) {
            if (inFlightIds.has(n.id)) continue;
            if (saturatedSet.has(n.webhookSubscriptionId)) continue;
            const c = perSubCounts.get(n.webhookSubscriptionId) ?? 0;
            if (c >= WEBHOOK_MAX_CLAIM_PER_SUBSCRIPTION) {
              perSubHasMore.add(n.webhookSubscriptionId);
              continue;
            }
            perSubCounts.set(n.webhookSubscriptionId, c + 1);
            capped.push(n);
          }
          fresh = interleaveNotificationsBySubscription(capped).slice(
            0,
            remaining,
          );
          for (const subId of perSubHasMore) {
            subsWithMoreDue.add(subId);
          }
        }
        if (fresh.length > 0 && !stopped) {
          const claimedPerSub = new Map<string, number>();
          for (const n of fresh) {
            inFlightIds.add(n.id);
            claimedPerSub.set(
              n.webhookSubscriptionId,
              (claimedPerSub.get(n.webhookSubscriptionId) ?? 0) + 1,
            );
          }
          const hitWindowCap = fresh.length >= remaining;
          if (hitWindowCap) {
            windowSaturated = true;
          }
          for (const [subId, count] of claimedPerSub) {
            if (
              count >= WEBHOOK_MAX_CLAIM_PER_SUBSCRIPTION ||
              hitWindowCap
            ) {
              subsWithMoreDue.add(subId);
            }
          }
          const merged = interleaveNotificationsBySubscription([
            ...pendingQueue.splice(0),
            ...fresh,
          ]);
          pendingQueue.push(...merged);
          pump();
        }
      } else {
        windowSaturated = true;
      }
    } catch (err) {
      console.error("webhook delivery tick failed:", err);
    } finally {
      tickRunning = false;
      if (!stopped) {
        scheduleTick(
          refillRequested ? WEBHOOK_FAST_REFILL_MS : effectiveIntervalMs,
        );
      }
    }
  };

  scheduleTick(effectiveIntervalMs);
  return () => {
    stopped = true;
    pendingQueue.length = 0;
    subsWithMoreDue.clear();
    if (timer !== undefined) clearTimeout(timer);
  };
}

export type WebhookPayload = Record<string, unknown>;
