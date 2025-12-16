import firebaseAdmin from 'firebase-admin'

let firebaseInitialized = false

export function initFirebase() {
  if (firebaseInitialized) return

  const projectId = process.env.FIREBASE_PROJECT_ID
  const clientEmail = process.env.FIREBASE_CLIENT_EMAIL
  const privateKey = process.env.FIREBASE_PRIVATE_KEY?.replace(/\\n/g, '\n')

  if (!projectId || !clientEmail || !privateKey) {
    // eslint-disable-next-line no-console
    console.warn('Firebase env vars not set; SMS sending will fail until configured')
    return
  }

  firebaseAdmin.initializeApp({
    credential: firebaseAdmin.credential.cert({
      projectId,
      clientEmail,
      privateKey,
    }),
  })

  firebaseInitialized = true
}

export function getFirebaseMessaging() {
  if (!firebaseInitialized) {
    throw new Error('Firebase is not initialized')
  }
  return firebaseAdmin.messaging()
}

