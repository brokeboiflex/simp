import 'dotenv/config'
import * as crypto from 'crypto'
import { connectMongo } from './mongo/connect'
import { initFirebase } from './services/firebase'
import { startWebhookDeliveryScheduler } from './services/webhook-service'
import { createApp } from './app'

if (typeof globalThis.crypto === 'undefined') {
  globalThis.crypto = crypto as any
}

process.on('uncaughtException', (error: Error) => {
  // eslint-disable-next-line no-console
  console.error('Uncaught Exception:', error.stack || error.message)
})

process.on('unhandledRejection', (reason: any) => {
  // eslint-disable-next-line no-console
  console.error('Unhandled Rejection:', reason)
})

async function main() {
  const port = Number(process.env.PORT || 3000)
  if (!process.env.SERVER_SECRET) {
    throw new Error('Missing env var: SERVER_SECRET')
  }
  await connectMongo()
  initFirebase()
  await startWebhookDeliveryScheduler()

  const app = createApp()
  app.listen(port, () => {
    // eslint-disable-next-line no-console
    console.log(`rewrite listening on :${port}`)
  })
}

main().catch((error) => {
  // eslint-disable-next-line no-console
  console.error('Failed to start server:', error)
  process.exitCode = 1
})
