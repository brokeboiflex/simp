/**
 * Wires the Firestore-backed stores and FCM credentials into a single
 * `Sender` facade from the protocol SDK. The Sender is what every MCP tool
 * ultimately calls into.
 */

import { createSender, type Sender } from "anytech-sender";
import type { FirebaseHandle } from "./firebase";
import { createStores } from "./firestore";

export function buildSender(
  firebase: FirebaseHandle,
  serverSecret: string,
): Sender {
  // The SDK keeps `serverSecret` on its config because the auth helpers
  // (`requireServer`, `requireDeviceAccess`) consume it. The MCP host
  // doesn't call those helpers — every tool runs as the server itself
  // — but we still pass the configured value through for type symmetry.
  return createSender({
    stores: createStores(firebase.firestore),
    serverSecret,
    fcm: {
      projectId: firebase.fcm.projectId,
      clientEmail: firebase.fcm.clientEmail,
      privateKey: firebase.fcm.privateKey,
    },
  });
}
