/**
 * Initializes Firebase Admin SDK once, exposing the Firestore client and the
 * FCM configuration derived from the same service account.
 *
 * One set of credentials covers both Firestore reads/writes and the FCM
 * JWT the SDK uses to push messages — that's the whole "one additional
 * service" promise.
 */

import { applicationDefault, cert, initializeApp, type App } from "firebase-admin/app";
import { getFirestore, type Firestore } from "firebase-admin/firestore";
import type { AppConfig } from "./config";

export interface FirebaseHandle {
  app: App;
  firestore: Firestore;
  /** Email and key are absent under Application Default Credentials. */
  fcm: {
    projectId: string;
    clientEmail?: string;
    privateKey?: string;
  };
}

let cached: FirebaseHandle | undefined;

export function initFirebase({ serviceAccount, projectId, databaseId }: AppConfig["firebase"]): FirebaseHandle {
  if (cached) return cached;

  const app = initializeApp({
    credential: serviceAccount ? cert(serviceAccount as Parameters<typeof cert>[0]) : applicationDefault(),
    projectId,
  });

  const firestore = databaseId
    ? getFirestore(app, databaseId)
    : getFirestore(app);

  cached = {
    app,
    firestore,
    fcm: {
      projectId,
      clientEmail: serviceAccount?.client_email,
      privateKey: serviceAccount?.private_key,
    },
  };
  return cached;
}
