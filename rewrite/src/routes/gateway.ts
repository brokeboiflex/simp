import { Router } from 'express'
import { asyncHandler } from '../utils/async-handler'
import { unauthorized } from '../utils/http-error'
import {
  deleteDevice,
  getDevicesForUser,
  getMessages,
  getReceivedSMS,
  getSMSById,
  getSmsBatchById,
  getStatsForUser,
  receiveSMS,
  registerDevice,
  sendBulkSMS,
  sendSMS,
  updateDevice,
  updateSMSStatus,
} from '../services/gateway.service'

export const gatewayRouter = Router()

gatewayRouter.get(
  '/stats',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await getStatsForUser({ userId: req.userId })
    return res.json({ data })
  }),
)

gatewayRouter.post(
  '/devices',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await registerDevice({ input: req.body, userId: req.userId })
    return res.status(201).json({ data })
  }),
)

gatewayRouter.get(
  '/devices',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await getDevicesForUser({ userId: req.userId })
    return res.json({ data })
  }),
)

gatewayRouter.patch(
  '/devices/:id',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await updateDevice({ deviceId: req.params.id, input: req.body, userId: req.userId })
    return res.json({ data })
  }),
)

gatewayRouter.delete(
  '/devices/:id',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await deleteDevice({ deviceId: req.params.id, userId: req.userId })
    return res.json({ data })
  }),
)

gatewayRouter.post(
  ['/devices/:id/sendSMS', '/devices/:id/send-sms'],
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await sendSMS({ deviceId: req.params.id, smsData: req.body, userId: req.userId })
    return res.json({ data })
  }),
)

gatewayRouter.post(
  '/devices/:id/send-bulk-sms',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await sendBulkSMS({ deviceId: req.params.id, body: req.body, userId: req.userId })
    return res.json({ data })
  }),
)

gatewayRouter.post(
  ['/devices/:id/receiveSMS', '/devices/:id/receive-sms'],
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await receiveSMS({ deviceId: req.params.id, dto: req.body, userId: req.userId })
    return res.status(200).json({ data })
  }),
)

gatewayRouter.get(
  ['/devices/:id/getReceivedSMS', '/devices/:id/get-received-sms'],
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const page = req.query.page ? Number.parseInt(req.query.page as string, 10) : 1
    const limitRaw = req.query.limit ? Number.parseInt(req.query.limit as string, 10) : 50
    const limit = Math.min(Number.isFinite(limitRaw) ? limitRaw : 50, 100)
    const result = await getReceivedSMS({ deviceId: req.params.id, userId: req.userId, page, limit })
    return res.json(result)
  }),
)

gatewayRouter.get(
  '/devices/:id/messages',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const page = req.query.page ? Number.parseInt(req.query.page as string, 10) : 1
    const limitRaw = req.query.limit ? Number.parseInt(req.query.limit as string, 10) : 50
    const limit = Math.min(Number.isFinite(limitRaw) ? limitRaw : 50, 100)
    const type = (req.query.type as string) || ''
    const result = await getMessages({ deviceId: req.params.id, userId: req.userId, type, page, limit })
    return res.json(result)
  }),
)

gatewayRouter.patch(
  '/devices/:id/sms-status',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await updateSMSStatus({ deviceId: req.params.id, dto: req.body, userId: req.userId })
    return res.status(200).json({ data })
  }),
)

gatewayRouter.get(
  '/devices/:id/sms/:smsId',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await getSMSById({ deviceId: req.params.id, smsId: req.params.smsId, userId: req.userId })
    return res.json({ data })
  }),
)

gatewayRouter.get(
  '/devices/:id/sms-batch/:smsBatchId',
  asyncHandler(async (req, res) => {
    if (!req.userId) throw unauthorized()
    const data = await getSmsBatchById({
      deviceId: req.params.id,
      smsBatchId: req.params.smsBatchId,
      userId: req.userId,
    })
    return res.json({ data })
  }),
)

