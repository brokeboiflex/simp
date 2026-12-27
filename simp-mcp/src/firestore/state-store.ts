import { Timestamp, type Firestore } from "firebase-admin/firestore";
import { canonicalId, type StateStore } from "@brokeboiflex/simp";
import { sanitizeFirestoreValue } from "./conversions";
import {
  deterministicDeviceEventNotificationId,
  isNativeFirestoreWebhookStore,
} from "./webhook-store";

const SUBS = "webhook_subscriptions";
const NOTIFS = "webhook_notifications";

export function encodeStateDoc(
  state: Record<string, any>,
): Record<string, unknown> {
  return {
    __simpStateJson: JSON.stringify(sanitizeFirestoreValue(state)),
  };
}

export function decodeStateDoc(
  raw: Record<string, unknown> | undefined,
): Record<string, any> {
  if (typeof raw?.__simpStateJson === "string") {
    const parsed = JSON.parse(raw.__simpStateJson);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed as Record<string, any>;
    }
    return {};
  }
  return sanitizeFirestoreValue((raw ?? {}) as Record<string, any>);
}

export function createStateStore(db: Firestore): StateStore {
  return {
    transact: (key, mutate) =>
      db.runTransaction(async (tx) => {
        const ref = db.collection("simp_state").doc(key);
        const snapshot = await tx.get(ref);
        const state = decodeStateDoc(snapshot.data());
        const result = mutate(state);
        tx.set(ref, encodeStateDoc(state));
        return result;
      }),
    transactWithDeviceEventWebhook: (key, webhooks, mutate) =>
      db.runTransaction(async (tx) => {
        const ref = db.collection("simp_state").doc(key);
        const snapshot = await tx.get(ref);
        const state = decodeStateDoc(snapshot.data());
        const out = mutate(state);
        if (out.webhookEvent && isNativeFirestoreWebhookStore(webhooks, db)) {
          const { deviceId, event: ev, markEnqueued } = out.webhookEvent;
          const subCol = db.collection(SUBS);
          const notifCol = db.collection(NOTIFS);
          const subsSnap = await tx.get(
            subCol
              .where("isActive", "==", true)
              .where("events", "array-contains", ev.type),
          );
          if (subsSnap.docs.length <= 450) {
            const notifEntries = subsSnap.docs.map((subDoc) => ({
              subId: subDoc.id,
              notifRef: notifCol.doc(
                deterministicDeviceEventNotificationId(subDoc.id, ev.id),
              ),
            }));
            const existingSnaps =
              notifEntries.length > 0
                ? await Promise.all(
                    notifEntries.map((entry) => tx.get(entry.notifRef)),
                  )
                : [];
            const nowTs = Timestamp.now();
            const payloadJson = JSON.stringify(
              sanitizeFirestoreValue({
                event: ev.type,
                deviceId: canonicalId(deviceId),
                eventId: ev.id,
                sequence: ev.sequence,
                data: ev.data,
                createdAt: ev.createdAt,
              }),
            );
            for (let i = 0; i < notifEntries.length; i++) {
              if (existingSnaps[i]?.exists) continue;
              const { subId, notifRef } = notifEntries[i]!;
              tx.set(notifRef, {
                webhookSubscriptionId: subId,
                event: ev.type,
                payloadJson,
                smsId: null,
                deliveredAt: null,
                lastDeliveryAttemptAt: null,
                nextDeliveryAttemptAt: nowTs,
                deliveryAttemptCount: 0,
                deliveryAttemptAbortedAt: null,
                createdAt: nowTs,
                updatedAt: nowTs,
              });
            }
            markEnqueued();
          }
        }
        tx.set(ref, encodeStateDoc(state));
        return out.result;
      }),
    read: async (key, view) =>
      view(
        decodeStateDoc(
          (await db.collection("simp_state").doc(key).get()).data(),
        ),
      ),
  };
}
