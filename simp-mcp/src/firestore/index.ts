/**
 * Bundles the three Firestore stores into the single `Stores` shape the
 * SDK expects. One Firestore client powers all three.
 */

import type { Firestore } from "firebase-admin/firestore";
import type { Stores } from "@brokeboiflex/simp";
import { createDeviceStore } from "./device-store";
import { createSmsStore } from "./sms-store";
import { createWebhookStore } from "./webhook-store";

export function createStores(firestore: Firestore): Stores {
  return {
    devices: createDeviceStore(firestore),
    sms: createSmsStore(firestore),
    webhooks: createWebhookStore(firestore),
  };
}
