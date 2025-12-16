import mongoose, { type Types } from 'mongoose'
import { DeviceModel, type DeviceDocument } from '../models/Device'
import { SMSBatchModel } from '../models/SMSBatch'
import { SMSModel, type SMSDocument } from '../models/SMS'
import { SMSType } from '../gateway/sms-type'
import { getFirebaseMessaging } from './firebase'
import { WebhookEvent } from '../webhook/webhook-event'
import { deliverNotification } from './webhook-service'
import { HttpError, badRequest, notFound, unauthorized } from '../utils/http-error'

export type RegisterDeviceInput = {
  enabled?: boolean
  fcmToken?: string
  brand?: string
  manufacturer?: string
  model?: string
  serial?: string
  buildId?: string
  os?: string
  osVersion?: string
  appVersionName?: string
  appVersionCode?: number
}

export type SendSMSInput = {
  message?: string
  simNumber?: number
  recipients?: string[]
  smsBody?: string
  receivers?: string[]
}

export type SendBulkSMSInput = {
  messageTemplate: string
  messages: SendSMSInput[]
}

export type ReceivedSMSInput = {
  message: string
  sender: string
  receivedAt?: Date
  receivedAtInMillis?: number
}

export type UpdateSMSStatusInput = {
  smsId: string
  smsBatchId: string
  status: string
  sentAtInMillis?: number
  deliveredAtInMillis?: number
  failedAtInMillis?: number
  errorCode?: string
  errorMessage?: string
}

function requireValidObjectId(id: string, message: string) {
  if (!mongoose.Types.ObjectId.isValid(id)) {
    throw badRequest(message, { error: message })
  }
}

async function requireDeviceForUser(params: {
  deviceId: string
}): Promise<DeviceDocument | null> {
  requireValidObjectId(params.deviceId, 'Invalid device id')

  const device = await DeviceModel.findById(params.deviceId)
  if (!device) {
    return null
  }

  return device
}

function assertCanAccessDevice(device: DeviceDocument, userId?: Types.ObjectId) {
  if (!userId) return
  if (device.user?.toString() !== userId.toString()) {
    throw unauthorized()
  }
}

function getRecipientsPreview(recipients: string[]): string | null {
  if (recipients.length === 0) return null
  if (recipients.length === 1) return recipients[0]
  if (recipients.length === 2) return `${recipients[0]} and ${recipients[1]}`
  if (recipients.length === 3)
    return `${recipients[0]}, ${recipients[1]}, and ${recipients[2]}`
  return `${recipients[0]}, ${recipients[1]}, and ${recipients.length - 2} others`
}

export async function registerDevice(params: {
  input: RegisterDeviceInput
  userId?: Types.ObjectId
}) {
  if (!params.userId) {
    return DeviceModel.create({ ...params.input })
  }

  const device = await DeviceModel.findOne({
    user: params.userId,
    model: params.input.model,
    buildId: params.input.buildId,
  })

  // Keep legacy behavior: only update for old clients (<= 11)
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  if (device && (device.appVersionCode as any) <= 11) {
    return updateDevice({
      deviceId: device._id.toString(),
      userId: params.userId,
      input: { ...params.input, enabled: true },
    })
  }

  return DeviceModel.create({ ...params.input, user: params.userId })
}

export async function getDevicesForUser(params: { userId?: Types.ObjectId }) {
  if (params.userId) {
    return DeviceModel.find({ user: params.userId })
  }
  return DeviceModel.find({})
}

export async function updateDevice(params: {
  deviceId: string
  userId?: Types.ObjectId
  input: RegisterDeviceInput
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw notFound('Device not found')
  }
  assertCanAccessDevice(device, params.userId)

  const input = { ...params.input }
  if (input.enabled !== false) {
    input.enabled = true
  }

  return DeviceModel.findByIdAndUpdate(params.deviceId, { $set: input }, { new: true })
}

export async function deleteDevice(params: { deviceId: string; userId?: Types.ObjectId }) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw notFound('Device not found')
  }
  assertCanAccessDevice(device, params.userId)

  return {}
}

function normalizeRecipients(value: unknown): string[] | null {
  if (!Array.isArray(value) || value.length === 0) return null
  const normalized = value
    .map((r) => (typeof r === 'string' ? r : ''))
    .map((r) => r.replace(/\s+/g, ''))
    .filter(Boolean)
  return normalized.length > 0 ? normalized : null
}

function parseSimNumber(value: unknown): number | undefined {
  if (value === undefined || value === null) return undefined
  const parsed = Number(value)
  if (!Number.isInteger(parsed) || parsed < 1) {
    throw badRequest('Invalid simNumber', { success: false, error: 'Invalid simNumber' })
  }
  return parsed
}

export async function sendSMS(params: {
  deviceId: string
  userId?: Types.ObjectId
  smsData: SendSMSInput & { simNumber?: unknown }
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (device) {
    assertCanAccessDevice(device, params.userId)
  }

  if (!device?.enabled) {
    throw badRequest('Device does not exist or is not enabled', {
      success: false,
      error: 'Device does not exist or is not enabled',
    })
  }

  const message = params.smsData.message || params.smsData.smsBody
  const recipients = normalizeRecipients(params.smsData.recipients || params.smsData.receivers)
  const simNumber = parseSimNumber((params.smsData as any).simNumber)

  if (!message) {
    throw badRequest('Message cannot be blank', { success: false, error: 'Message cannot be blank' })
  }

  if (!recipients) {
    throw badRequest('Invalid recipients', { success: false, error: 'Invalid recipients' })
  }

  const smsBatch = await SMSBatchModel.create({
    device: device._id,
    message,
    recipientCount: recipients.length,
    recipientPreview: getRecipientsPreview(recipients),
    status: 'pending',
  })

  const fcmMessages: any[] = []

  for (const recipient of recipients) {
    const sms = await SMSModel.create({
      device: device._id,
      smsBatch: smsBatch._id,
      message,
      type: SMSType.SENT,
      recipient,
      requestedAt: new Date(),
      status: 'pending',
      metadata: simNumber ? { simNumber } : undefined,
    })

    const payload = {
      smsId: sms._id,
      smsBatchId: smsBatch._id,
      message,
      simNumber,
      recipients: [recipient],
      smsBody: message,
      receivers: [recipient],
    }

    fcmMessages.push({
      data: { smsData: JSON.stringify(payload) },
      token: device.fcmToken,
      android: { priority: 'high' },
    })
  }

  try {
    const response = await getFirebaseMessaging().sendEach(fcmMessages)

    if (response.successCount === 0) {
      throw badRequest('Failed to send SMS', {
        success: false,
        error: 'Failed to send SMS',
        additionalInfo: response,
      })
    }

    DeviceModel.findByIdAndUpdate(params.deviceId, { $inc: { sentSMSCount: response.successCount } })
      .exec()
      .catch(() => {})

    SMSBatchModel.findByIdAndUpdate(smsBatch._id, { $set: { status: 'completed' } })
      .exec()
      .catch(() => {})

    return response
  } catch (error: any) {
    SMSBatchModel.findByIdAndUpdate(smsBatch._id, { $set: { status: 'failed', error: error?.message } })
      .exec()
      .catch(() => {})

    throw badRequest('Failed to send SMS', {
      success: false,
      error: 'Failed to send SMS',
      additionalInfo: error,
    })
  }
}

export async function sendBulkSMS(params: {
  deviceId: string
  userId?: Types.ObjectId
  body: SendBulkSMSInput
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (device) {
    assertCanAccessDevice(device, params.userId)
  }

  if (!device?.enabled) {
    throw badRequest('Device does not exist or is not enabled', {
      success: false,
      error: 'Device does not exist or is not enabled',
    })
  }

  if (
    !Array.isArray(params.body.messages) ||
    params.body.messages.length === 0 ||
    params.body.messages.map((m) => (Array.isArray(m.recipients) ? m.recipients : [])).flat().length === 0
  ) {
    throw badRequest('Invalid message list', { success: false, error: 'Invalid message list' })
  }

  const { messageTemplate, messages } = params.body

  const smsBatch = await SMSBatchModel.create({
    device: device._id,
    message: messageTemplate,
    recipientCount: messages.map((m) => (m.recipients || []).length).reduce((a, b) => a + b, 0),
    recipientPreview: getRecipientsPreview(messages.map((m) => m.recipients || []).flat()),
    status: 'pending',
  })

  const fcmMessages: any[] = []

  for (const smsData of messages) {
    const message = smsData.message
    const recipients = normalizeRecipients(smsData.recipients)
    const simNumber = parseSimNumber((smsData as any).simNumber)

    if (!message || !recipients) {
      continue
    }

    for (const recipient of recipients) {
      const sms = await SMSModel.create({
        device: device._id,
        smsBatch: smsBatch._id,
        message,
        type: SMSType.SENT,
        recipient,
        requestedAt: new Date(),
        status: 'pending',
        metadata: simNumber ? { simNumber } : undefined,
      })

      const payload = {
        smsId: sms._id,
        smsBatchId: smsBatch._id,
        message,
        simNumber,
        recipients: [recipient],
        smsBody: message,
        receivers: [recipient],
      }

      fcmMessages.push({
        data: { smsData: JSON.stringify(payload) },
        token: device.fcmToken,
        android: { priority: 'high' },
      })
    }
  }

  const fcmResponses: any[] = []
  const fcmMessagesBatches = fcmMessages.map((m) => [m])

  for (const batch of fcmMessagesBatches) {
    try {
      const response = await getFirebaseMessaging().sendEach(batch)
      fcmResponses.push(response)

      DeviceModel.findByIdAndUpdate(params.deviceId, { $inc: { sentSMSCount: response.successCount } })
        .exec()
        .catch(() => {})

      SMSBatchModel.findByIdAndUpdate(smsBatch._id, { $set: { status: 'completed' } })
        .exec()
        .catch(() => {})
    } catch (error: any) {
      SMSBatchModel.findByIdAndUpdate(smsBatch._id, { $set: { status: 'failed', error: error?.message } })
        .exec()
        .catch(() => {})
    }
  }

  const successCount = fcmResponses.reduce((acc, r) => acc + (r.successCount || 0), 0)
  const failureCount = fcmResponses.reduce((acc, r) => acc + (r.failureCount || 0), 0)

  return {
    success: successCount > 0,
    successCount,
    failureCount,
    fcmResponses,
  }
}

export async function receiveSMS(params: {
  deviceId: string
  userId?: Types.ObjectId
  dto: ReceivedSMSInput
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw badRequest('Device does not exist', { success: false, error: 'Device does not exist' })
  }
  assertCanAccessDevice(device, params.userId)

  if ((!params.dto.receivedAt && !params.dto.receivedAtInMillis) || !params.dto.sender || !params.dto.message) {
    throw badRequest('Invalid received SMS data', {
      success: false,
      error: 'Invalid received SMS data',
    })
  }

  const receivedAt = params.dto.receivedAtInMillis
    ? new Date(params.dto.receivedAtInMillis)
    : params.dto.receivedAt

  const sms = await SMSModel.create({
    device: device._id,
    message: params.dto.message,
    type: SMSType.RECEIVED,
    status: 'received',
    sender: params.dto.sender,
    receivedAt,
  })

  DeviceModel.findByIdAndUpdate(params.deviceId, { $inc: { receivedSMSCount: 1 } })
    .exec()
    .catch(() => {})

  deliverNotification({
    sms,
    userId: (device.user as any) || params.userId,
    event: WebhookEvent.MESSAGE_RECEIVED,
  }).catch(() => {})

  return sms
}

export async function getReceivedSMS(params: {
  deviceId: string
  userId?: Types.ObjectId
  page: number
  limit: number
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw badRequest('Device does not exist', { success: false, error: 'Device does not exist' })
  }
  assertCanAccessDevice(device, params.userId)

  const skip = (params.page - 1) * params.limit
  const total = await SMSModel.countDocuments({ device: device._id, type: SMSType.RECEIVED })

  const data = await SMSModel.find(
    { device: device._id, type: SMSType.RECEIVED },
    null,
    {
      sort: { receivedAt: -1 },
      limit: params.limit,
      skip,
    },
  )
    .populate({ path: 'device', select: '_id brand model buildId enabled' })
    .lean()

  return {
    meta: {
      page: params.page,
      limit: params.limit,
      total,
      totalPages: Math.ceil(total / params.limit),
    },
    data,
  }
}

export async function getMessages(params: {
  deviceId: string
  userId?: Types.ObjectId
  type: string
  page: number
  limit: number
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw badRequest('Device does not exist', { success: false, error: 'Device does not exist' })
  }
  assertCanAccessDevice(device, params.userId)

  const skip = (params.page - 1) * params.limit

  const query: any = { device: device._id }
  if (params.type === 'sent') query.type = SMSType.SENT
  else if (params.type === 'received') query.type = SMSType.RECEIVED

  const total = await SMSModel.countDocuments(query)
  const data = await SMSModel.find(query, null, {
    sort: { createdAt: -1 },
    limit: params.limit,
    skip,
  })
    .populate({ path: 'device', select: '_id brand model buildId enabled' })
    .lean()

  return {
    meta: {
      page: params.page,
      limit: params.limit,
      total,
      totalPages: Math.ceil(total / params.limit),
    },
    data,
  }
}

export async function updateSMSStatus(params: {
  deviceId: string
  userId?: Types.ObjectId
  dto: UpdateSMSStatusInput
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw new HttpError(404, 'Device not found', { success: false, error: 'Device not found' })
  }
  assertCanAccessDevice(device, params.userId)

  const sms = await SMSModel.findById(params.dto.smsId)
  if (!sms) {
    throw new HttpError(404, 'SMS not found', { success: false, error: 'SMS not found' })
  }

  if (sms.device.toString() !== params.deviceId) {
    throw new HttpError(403, 'SMS does not belong to this device', {
      success: false,
      error: 'SMS does not belong to this device',
    })
  }

  const normalizedStatus = params.dto.status.toLowerCase()
  const updateData: any = { status: normalizedStatus }

  if (normalizedStatus === 'sent' && params.dto.sentAtInMillis) {
    updateData.sentAt = new Date(params.dto.sentAtInMillis)
  } else if (normalizedStatus === 'delivered' && params.dto.deliveredAtInMillis) {
    updateData.deliveredAt = new Date(params.dto.deliveredAtInMillis)
  } else if (normalizedStatus === 'failed' && params.dto.failedAtInMillis) {
    updateData.failedAt = new Date(params.dto.failedAtInMillis)
    updateData.errorCode = params.dto.errorCode
    updateData.errorMessage = params.dto.errorMessage || 'Unknown error'
  }

  const updatedSms = await SMSModel.findByIdAndUpdate(params.dto.smsId, { $set: updateData }, { new: true })
  if (!updatedSms) {
    throw new HttpError(404, 'SMS not found', { success: false, error: 'SMS not found' })
  }

  if (params.dto.smsBatchId) {
    const smsBatch = await SMSBatchModel.findById(params.dto.smsBatchId)
    if (smsBatch) {
      const allSmsInBatch = await SMSModel.find({ smsBatch: params.dto.smsBatchId })
      const allHaveSameStatus = allSmsInBatch.every(
        (s) => (s.status || '').toString().toLowerCase() === normalizedStatus,
      )

      if (allHaveSameStatus) {
        const smsBatchStatus = normalizedStatus === 'failed' ? 'failed' : 'completed'
        await SMSBatchModel.findByIdAndUpdate(params.dto.smsBatchId, { $set: { status: smsBatchStatus } })
      }
    }
  }

  try {
    let event: WebhookEvent
    switch (normalizedStatus) {
      case 'sent':
        event = WebhookEvent.MESSAGE_SENT
        break
      case 'delivered':
        event = WebhookEvent.MESSAGE_DELIVERED
        break
      case 'failed':
        event = WebhookEvent.MESSAGE_FAILED
        break
      case 'received':
        event = WebhookEvent.MESSAGE_RECEIVED
        break
      default:
        event = WebhookEvent.UNKNOWN_STATE
    }

    deliverNotification({ sms: updatedSms, userId: (device.user as any) || params.userId, event }).catch(() => {})
  } catch {
    // ignore
  }

  return {
    success: true,
    message: 'SMS status updated successfully',
  }
}

export async function getSMSById(params: {
  deviceId: string
  userId?: Types.ObjectId
  smsId: string
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw new HttpError(404, 'Device not found', { success: false, error: 'Device not found' })
  }
  assertCanAccessDevice(device, params.userId)

  const sms = await SMSModel.findById(params.smsId)
  if (!sms) {
    throw new HttpError(404, 'SMS not found', { success: false, error: 'SMS not found' })
  }

  if (sms.device.toString() !== params.deviceId) {
    throw new HttpError(403, 'SMS does not belong to this device', {
      success: false,
      error: 'SMS does not belong to this device',
    })
  }

  return sms
}

export async function getSmsBatchById(params: {
  deviceId: string
  userId?: Types.ObjectId
  smsBatchId: string
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw new HttpError(404, 'Device not found', { success: false, error: 'Device not found' })
  }
  assertCanAccessDevice(device, params.userId)

  const smsBatch = await SMSBatchModel.findById(params.smsBatchId)
  if (!smsBatch) {
    throw new HttpError(404, 'SMS batch not found', { success: false, error: 'SMS batch not found' })
  }

  if (smsBatch.device?.toString() !== params.deviceId) {
    throw new HttpError(403, 'SMS batch does not belong to this device', {
      success: false,
      error: 'SMS batch does not belong to this device',
    })
  }

  const smsMessages = await SMSModel.find({
    smsBatch: new mongoose.Types.ObjectId(params.smsBatchId),
    device: smsBatch.device,
  })

  return {
    batch: smsBatch,
    messages: smsMessages,
  }
}

export async function getStatsForUser(params: { userId?: Types.ObjectId }) {
  const devices = params.userId ? await DeviceModel.find({ user: params.userId }) : await DeviceModel.find({})

  const totalSentSMSCount = devices.reduce((acc, device) => acc + (device.sentSMSCount || 0), 0)
  const totalReceivedSMSCount = devices.reduce(
    (acc, device) => acc + (device.receivedSMSCount || 0),
    0,
  )

  return {
    totalSentSMSCount,
    totalReceivedSMSCount,
    totalDeviceCount: devices.length,
    totalApiKeyCount: 0,
  }
}
