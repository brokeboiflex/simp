import { Router } from 'express'
import { asyncHandler } from '../utils/async-handler'
import { unauthorized } from '../utils/http-error'
import {
  createWebhook,
  findWebhookById,
  findWebhookNotificationsForUser,
  findWebhooksForUser,
  updateWebhook,
} from '../services/webhook-service'

export const webhooksRouter = Router()

webhooksRouter.get(
  '/',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await findWebhooksForUser({ userId: req.userId })
    return res.json({ data })
  }),
)

webhooksRouter.get(
  '/notifications',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await findWebhookNotificationsForUser({
      userId: req.userId,
      page: req.query.page ? Number(req.query.page) : undefined,
      limit: req.query.limit ? Number(req.query.limit) : undefined,
      status: (req.query.status as string) || undefined,
      eventType: (req.query.eventType as string) || undefined,
      deviceId: (req.query.deviceId as string) || undefined,
      start: (req.query.start as string) || undefined,
      end: (req.query.end as string) || undefined,
    })
    return res.json({ data })
  }),
)

webhooksRouter.get(
  '/:webhookId',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await findWebhookById({ userId: req.userId, webhookId: req.params.webhookId })
    return res.json({ data })
  }),
)

webhooksRouter.post(
  '/',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await createWebhook({ userId: req.userId, input: req.body })
    return res.status(201).json({ data })
  }),
)

webhooksRouter.patch(
  '/:webhookId',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await updateWebhook({
      userId: req.userId,
      webhookId: req.params.webhookId,
      input: req.body,
    })
    return res.json({ data })
  }),
)

