/**
 * Initializes Firebase Admin SDK once, exposing the Firestore client and the
 * FCM configuration derived from the same service account.
 *
 * One set of credentials covers both Firestore reads/writes and the FCM
 * JWT the SDK uses to push messages — that's the whole "one additional
 * service" promise.
 */

import {
  applicationDefault,
  cert,
  getApps,
  initializeApp,
  type App,
} from "firebase-admin/app";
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

const cached = new Map<string, FirebaseHandle>();

export function initFirebase({
  serviceAccount,
  projectId,
  databaseId,
}: AppConfig["firebase"]): FirebaseHandle {
  const dbKey = databaseId ?? "(default)";
  const cacheKey = `${projectId}:${dbKey}`;
  const existing = cached.get(cacheKey);
  if (existing) return existing;

  const appName = `simp:${projectId}`;
  const existingApp = getApps().find((a) => a.name === appName);
  const app =
    existingApp ??
    initializeApp(
      {
        credential: serviceAccount
          ? cert(serviceAccount as Parameters<typeof cert>[0])
          : applicationDefault(),
        projectId,
      },
      appName,
    );

  const firestore = databaseId
    ? getFirestore(app, databaseId)
    : getFirestore(app);
  try {
    firestore.settings({ ignoreUndefinedProperties: true });
  } catch {
    // Firestore settings are locked if this database instance was already started.
  }

  const handle: FirebaseHandle = {
    app,
    firestore,
    fcm: {
      projectId,
      clientEmail: serviceAccount?.client_email,
      privateKey: serviceAccount?.private_key,
    },
  };
  cached.set(cacheKey, handle);
  return handle;
}
