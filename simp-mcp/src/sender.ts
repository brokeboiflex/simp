import { createGateway } from "@anytech/simp-server";
import type { FirebaseHandle } from "./firebase";
import { createStores } from "./firestore";
import { createStateStore } from "./firestore/state-store";
export function buildGateway(firebase: FirebaseHandle, serverSecret: string) {
  return createGateway({ stores: createStores(firebase.firestore), state: createStateStore(firebase.firestore), serverSecret,
    fcm: { projectId: firebase.fcm.projectId, clientEmail: firebase.fcm.clientEmail, privateKey: firebase.fcm.privateKey } });
}
