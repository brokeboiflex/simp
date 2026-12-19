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
import { canonicalId } from "./utils.js";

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

export async function createWebhook(
  webhooks: WebhookStore,
  input: NewWebhookSubscription,
): Promise<WebhookSubscription> {
  if (!input.deliveryUrl) throw badRequest("deliveryUrl is required");
  if (!input.signingSecret) throw badRequest("signingSecret is required");
  if (!Array.isArray(input.events) || input.events.length === 0) {
    throw badRequest("events is required");
  }
  return webhooks.createSubscription(input);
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
  return webhooks.getSubscription(id);
}

export async function updateWebhook(
  webhooks: WebhookStore,
  id: string,
  input: WebhookSubscriptionUpdate,
): Promise<WebhookSubscription> {
  const update: WebhookSubscriptionUpdate = input;
  const updated = await webhooks.updateSubscription(id, update);
  if (!updated) throw notFound("Webhook not found");
  return updated;
}

export async function listNotifications(
  webhooks: WebhookStore,
  opts: ListNotificationsOptions = {},
): Promise<Paginated<WebhookNotification>> {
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
  const subscribers = await webhooks.listActiveSubscriptionsForEvent(event);
  if (subscribers.length === 0) return;
  const now = new Date();
  for (const sub of subscribers) {
    await webhooks.createNotification({
      webhookSubscriptionId: sub.id,
      event,
      payload: { event, smsId },
      smsId,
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
): Promise<void> {
  const subscribers = await webhooks.listActiveSubscriptionsForEvent(event.type);
  if (subscribers.length === 0) return;
  const now = new Date();
  const payload = {
    event: event.type,
    deviceId: canonicalId(deviceId),
    eventId: event.id,
    sequence: event.sequence,
    data: event.data,
    createdAt: event.createdAt,
  };
  for (const sub of subscribers) {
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

async function deliverOne(
  webhooks: WebhookStore,
  notification: WebhookNotification,
  sub: WebhookSubscription,
): Promise<boolean> {
  const body = JSON.stringify(notification.payload);
  const signature = await hmacSha256Hex(sub.signingSecret, body);

  let ok = false;
  try {
    const res = await fetch(sub.deliveryUrl, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Anytech-Signature": signature,
        "X-Anytech-Event": notification.event,
      },
      body,
      signal: AbortSignal.timeout(10_000),
    });
    ok = res.ok;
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
  let stopped = false;
  let timer: ReturnType<typeof setTimeout> | undefined;

  const tick = async () => {
    timer = undefined;
    if (stopped) return;
    try {
      const due = await webhooks.listDueNotifications(50);
      for (const notif of due) {
        if (stopped) break;
        const sub = await webhooks.getSubscription(notif.webhookSubscriptionId);
        if (!sub || !sub.isActive) {
          await webhooks.updateNotification(notif.id, {
            nextDeliveryAttemptAt: null,
          });
          continue;
        }
        await deliverOne(webhooks, notif, sub);
      }
    } catch (err) {
      console.error("webhook delivery tick failed:", err);
    } finally {
      if (!stopped) timer = setTimeout(tick, intervalMs);
    }
  };

  timer = setTimeout(tick, intervalMs);
  return () => {
    stopped = true;
    if (timer !== undefined) clearTimeout(timer);
  };
}

export type WebhookPayload = Record<string, unknown>;
