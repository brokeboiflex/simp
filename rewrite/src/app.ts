import express from 'express'
import cors from 'cors'
import { apiKeyAuth } from './middleware/api-key-auth'
import { errorHandler } from './middleware/error-handler'
import { gatewayRouter } from './routes/gateway'
import { webhooksRouter } from './routes/webhooks'
import { apiKeysRouter } from './routes/api-keys'

export function createApp() {
  const app = express()

  app.use(express.json({ limit: '2mb' }))
  app.use(cors())

  app.get(['/health', '/healthcheck'], (_req, res) => res.json({ ok: true }))

  const api = express.Router()
  api.use(apiKeyAuth)

  api.use('/gateway', gatewayRouter)
  api.use('/webhooks', webhooksRouter)
  api.use('/api-keys', apiKeysRouter)

  app.use('/api/v1', api)

  app.use(errorHandler)
  return app
}
