import { and, asc, desc, eq, isNull, sql } from 'drizzle-orm'
import { db } from '../db'
import { devices, sms, smsBatches } from '../db/schema'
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
  simNumber?: unknown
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

const uuidRegex =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

function requireValidUuid(id: string, message: string) {
  if (!uuidRegex.test(id)) throw badRequest(message, { error: message })
}

async function requireDeviceForUser(params: {
  deviceId: string
}) {
  requireValidUuid(params.deviceId, 'Invalid device id')
  const [device] = await db.select().from(devices).where(eq(devices._id, params.deviceId)).limit(1)
  return device ?? null
}

function assertCanAccessDevice(device: { user: string | null }, userId?: string) {
  if (!userId) return
  if (!device.user || device.user !== userId) {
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
  userId?: string
}) {
  if (!params.userId) {
    const [created] = await db
      .insert(devices)
      .values({ ...pickDefined(params.input), updatedAt: new Date() })
      .returning()
    return created
  }

  const modelMatch = params.input.model
    ? eq(devices.model, params.input.model)
    : isNull(devices.model)
  const buildIdMatch = params.input.buildId
    ? eq(devices.buildId, params.input.buildId)
    : isNull(devices.buildId)

  const [device] = await db
    .select()
    .from(devices)
    .where(and(eq(devices.user, params.userId), modelMatch, buildIdMatch))
    .limit(1)

  // Keep legacy behavior: only update for old clients (<= 11)
  if (device && typeof device.appVersionCode === 'number' && device.appVersionCode <= 11) {
    return updateDevice({
      deviceId: device._id,
      userId: params.userId,
      input: { ...params.input, enabled: true },
    })
  }

  const [created] = await db
    .insert(devices)
    .values({ ...pickDefined(params.input), user: params.userId, updatedAt: new Date() })
    .returning()
  return created
}

export async function getDevicesForUser(params: { userId?: string }) {
  if (params.userId) {
    return db.select().from(devices).where(eq(devices.user, params.userId)).orderBy(asc(devices.createdAt))
  }
  return db.select().from(devices).orderBy(asc(devices.createdAt))
}

export async function updateDevice(params: {
  deviceId: string
  userId?: string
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

  const [updated] = await db
    .update(devices)
    .set({ ...pickDefined(input), updatedAt: new Date() })
    .where(eq(devices._id, params.deviceId))
    .returning()
  return updated
}

export async function deleteDevice(params: { deviceId: string; userId?: string }) {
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

function pickDefined<T extends Record<string, unknown>>(obj: T) {
  const out: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(obj)) {
    if (value !== undefined) out[key] = value
  }
  return out as Partial<T>
}

export async function sendSMS(params: {
  deviceId: string
  userId?: string
  smsData: SendSMSInput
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
  const simNumber = parseSimNumber(params.smsData.simNumber)

  if (!message) {
    throw badRequest('Message cannot be blank', { success: false, error: 'Message cannot be blank' })
  }

  if (!recipients) {
    throw badRequest('Invalid recipients', { success: false, error: 'Invalid recipients' })
  }

  const [smsBatch] = await db.insert(smsBatches).values({
    device: device._id,
    message,
    recipientCount: recipients.length,
    recipientPreview: getRecipientsPreview(recipients),
    status: 'pending',
    updatedAt: new Date(),
  }).returning()

  const fcmMessages: any[] = []

  for (const recipient of recipients) {
    const [createdSms] = await db.insert(sms).values({
      device: device._id,
      smsBatch: smsBatch._id,
      message,
      type: SMSType.SENT,
      recipient,
      requestedAt: new Date(),
      status: 'pending',
      metadata: simNumber ? { simNumber } : null,
      updatedAt: new Date(),
    }).returning()

    const payload = {
      smsId: createdSms._id,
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

    try {
      await db
        .update(devices)
        .set({
          sentSMSCount: sql`${devices.sentSMSCount} + ${response.successCount}`,
          updatedAt: new Date(),
        })
        .where(eq(devices._id, params.deviceId))
    } catch {
      // ignore
    }

    try {
      await db
        .update(smsBatches)
        .set({ status: 'completed', updatedAt: new Date() })
        .where(eq(smsBatches._id, smsBatch._id))
    } catch {
      // ignore
    }

    return response
  } catch (error: any) {
    try {
      await db
        .update(smsBatches)
        .set({ status: 'failed', error: error?.message, updatedAt: new Date() })
        .where(eq(smsBatches._id, smsBatch._id))
    } catch {
      // ignore
    }

    throw badRequest('Failed to send SMS', {
      success: false,
      error: 'Failed to send SMS',
      additionalInfo: error,
    })
  }
}

export async function sendBulkSMS(params: {
  deviceId: string
  userId?: string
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

  const [smsBatch] = await db.insert(smsBatches).values({
    device: device._id,
    message: messageTemplate,
    recipientCount: messages.map((m) => (m.recipients || []).length).reduce((a, b) => a + b, 0),
    recipientPreview: getRecipientsPreview(messages.map((m) => m.recipients || []).flat()),
    status: 'pending',
    updatedAt: new Date(),
  }).returning()

  const fcmMessages: any[] = []

  for (const smsData of messages) {
    const message = smsData.message
    const recipients = normalizeRecipients(smsData.recipients)
    const simNumber = parseSimNumber(smsData.simNumber)

    if (!message || !recipients) {
      continue
    }

    for (const recipient of recipients) {
      const [createdSms] = await db.insert(sms).values({
        device: device._id,
        smsBatch: smsBatch._id,
        message,
        type: SMSType.SENT,
        recipient,
        requestedAt: new Date(),
        status: 'pending',
        metadata: simNumber ? { simNumber } : null,
        updatedAt: new Date(),
      }).returning()

      const payload = {
        smsId: createdSms._id,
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

      try {
        await db
          .update(devices)
          .set({
            sentSMSCount: sql`${devices.sentSMSCount} + ${response.successCount}`,
            updatedAt: new Date(),
          })
          .where(eq(devices._id, params.deviceId))
      } catch {
        // ignore
      }

      try {
        await db
          .update(smsBatches)
          .set({ status: 'completed', updatedAt: new Date() })
          .where(eq(smsBatches._id, smsBatch._id))
      } catch {
        // ignore
      }
    } catch (error: any) {
      try {
        await db
          .update(smsBatches)
          .set({ status: 'failed', error: error?.message, updatedAt: new Date() })
          .where(eq(smsBatches._id, smsBatch._id))
      } catch {
        // ignore
      }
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
  userId?: string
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

  const [createdSms] = await db.insert(sms).values({
    device: device._id,
    message: params.dto.message,
    type: SMSType.RECEIVED,
    status: 'received',
    sender: params.dto.sender,
    receivedAt,
    updatedAt: new Date(),
  }).returning()

  try {
    await db
      .update(devices)
      .set({ receivedSMSCount: sql`${devices.receivedSMSCount} + 1`, updatedAt: new Date() })
      .where(eq(devices._id, params.deviceId))
  } catch {
    // ignore
  }

  deliverNotification({
    sms: createdSms,
    userId: device.user || params.userId,
    event: WebhookEvent.MESSAGE_RECEIVED,
  }).catch(() => {})

  return createdSms
}

export async function getReceivedSMS(params: {
  deviceId: string
  userId?: string
  page: number
  limit: number
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw badRequest('Device does not exist', { success: false, error: 'Device does not exist' })
  }
  assertCanAccessDevice(device, params.userId)

  const skip = (params.page - 1) * params.limit
  const [countRow] = await db
    .select({ count: sql`count(*)` })
    .from(sms)
    .where(and(eq(sms.device, device._id), eq(sms.type, SMSType.RECEIVED)))

  const total = Number(countRow?.count || 0)

  const data = await db
    .select({
      _id: sms._id,
      smsBatch: sms.smsBatch,
      message: sms.message,
      encrypted: sms.encrypted,
      encryptedMessage: sms.encryptedMessage,
      type: sms.type,
      sender: sms.sender,
      receivedAt: sms.receivedAt,
      recipient: sms.recipient,
      requestedAt: sms.requestedAt,
      sentAt: sms.sentAt,
      deliveredAt: sms.deliveredAt,
      failedAt: sms.failedAt,
      errorCode: sms.errorCode,
      errorMessage: sms.errorMessage,
      status: sms.status,
      metadata: sms.metadata,
      createdAt: sms.createdAt,
      updatedAt: sms.updatedAt,
      device: {
        _id: devices._id,
        brand: devices.brand,
        model: devices.model,
        buildId: devices.buildId,
        enabled: devices.enabled,
      },
    })
    .from(sms)
    .leftJoin(devices, eq(sms.device, devices._id))
    .where(and(eq(sms.device, device._id), eq(sms.type, SMSType.RECEIVED)))
    .orderBy(desc(sms.receivedAt), desc(sms.createdAt))
    .limit(params.limit)
    .offset(skip)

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
  userId?: string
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

  const typeMatch =
    params.type === 'sent'
      ? eq(sms.type, SMSType.SENT)
      : params.type === 'received'
        ? eq(sms.type, SMSType.RECEIVED)
        : undefined

  const whereClause = and(eq(sms.device, device._id), ...(typeMatch ? [typeMatch] : []))

  const [countRow] = await db.select({ count: sql`count(*)` }).from(sms).where(whereClause)
  const total = Number(countRow?.count || 0)

  const data = await db
    .select({
      _id: sms._id,
      smsBatch: sms.smsBatch,
      message: sms.message,
      encrypted: sms.encrypted,
      encryptedMessage: sms.encryptedMessage,
      type: sms.type,
      sender: sms.sender,
      receivedAt: sms.receivedAt,
      recipient: sms.recipient,
      requestedAt: sms.requestedAt,
      sentAt: sms.sentAt,
      deliveredAt: sms.deliveredAt,
      failedAt: sms.failedAt,
      errorCode: sms.errorCode,
      errorMessage: sms.errorMessage,
      status: sms.status,
      metadata: sms.metadata,
      createdAt: sms.createdAt,
      updatedAt: sms.updatedAt,
      device: {
        _id: devices._id,
        brand: devices.brand,
        model: devices.model,
        buildId: devices.buildId,
        enabled: devices.enabled,
      },
    })
    .from(sms)
    .leftJoin(devices, eq(sms.device, devices._id))
    .where(whereClause)
    .orderBy(desc(sms.createdAt))
    .limit(params.limit)
    .offset(skip)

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
  userId?: string
  dto: UpdateSMSStatusInput
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw new HttpError(404, 'Device not found', { success: false, error: 'Device not found' })
  }
  assertCanAccessDevice(device, params.userId)

  requireValidUuid(params.dto.smsId, 'Invalid smsId')
  if (params.dto.smsBatchId) requireValidUuid(params.dto.smsBatchId, 'Invalid smsBatchId')

  const [existingSms] = await db.select().from(sms).where(eq(sms._id, params.dto.smsId)).limit(1)
  if (!existingSms) {
    throw new HttpError(404, 'SMS not found', { success: false, error: 'SMS not found' })
  }

  if (existingSms.device !== params.deviceId) {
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

  updateData.updatedAt = new Date()

  const [updatedSms] = await db
    .update(sms)
    .set(updateData)
    .where(eq(sms._id, params.dto.smsId))
    .returning()
  if (!updatedSms) {
    throw new HttpError(404, 'SMS not found', { success: false, error: 'SMS not found' })
  }

  if (params.dto.smsBatchId) {
    const [existingBatch] = await db
      .select({ _id: smsBatches._id })
      .from(smsBatches)
      .where(eq(smsBatches._id, params.dto.smsBatchId))
      .limit(1)

    if (existingBatch) {
      const statuses = await db
        .select({ status: sms.status })
        .from(sms)
        .where(eq(sms.smsBatch, params.dto.smsBatchId))

      const allHaveSameStatus = statuses.every(
        (s) => (s.status || '').toString().toLowerCase() === normalizedStatus,
      )

      if (allHaveSameStatus) {
        const smsBatchStatus = normalizedStatus === 'failed' ? 'failed' : 'completed'
        await db
          .update(smsBatches)
          .set({ status: smsBatchStatus, updatedAt: new Date() })
          .where(eq(smsBatches._id, params.dto.smsBatchId))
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

    deliverNotification({ sms: updatedSms, userId: device.user || params.userId, event }).catch(() => {})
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
  userId?: string
  smsId: string
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw new HttpError(404, 'Device not found', { success: false, error: 'Device not found' })
  }
  assertCanAccessDevice(device, params.userId)

  requireValidUuid(params.smsId, 'Invalid smsId')

  const [existingSms] = await db.select().from(sms).where(eq(sms._id, params.smsId)).limit(1)
  if (!existingSms) {
    throw new HttpError(404, 'SMS not found', { success: false, error: 'SMS not found' })
  }

  if (existingSms.device !== params.deviceId) {
    throw new HttpError(403, 'SMS does not belong to this device', {
      success: false,
      error: 'SMS does not belong to this device',
    })
  }

  return existingSms
}

export async function getSmsBatchById(params: {
  deviceId: string
  userId?: string
  smsBatchId: string
}) {
  const device = await requireDeviceForUser({ deviceId: params.deviceId })
  if (!device) {
    throw new HttpError(404, 'Device not found', { success: false, error: 'Device not found' })
  }
  assertCanAccessDevice(device, params.userId)

  requireValidUuid(params.smsBatchId, 'Invalid smsBatchId')

  const [smsBatch] = await db.select().from(smsBatches).where(eq(smsBatches._id, params.smsBatchId)).limit(1)
  if (!smsBatch) {
    throw new HttpError(404, 'SMS batch not found', { success: false, error: 'SMS batch not found' })
  }

  if (smsBatch.device !== params.deviceId) {
    throw new HttpError(403, 'SMS batch does not belong to this device', {
      success: false,
      error: 'SMS batch does not belong to this device',
    })
  }

  const smsMessages = await db
    .select()
    .from(sms)
    .where(and(eq(sms.smsBatch, params.smsBatchId), eq(sms.device, smsBatch.device)))
    .orderBy(desc(sms.createdAt))

  return {
    batch: smsBatch,
    messages: smsMessages,
  }
}

export async function getStatsForUser(params: { userId?: string }) {
  const deviceRows = params.userId
    ? await db.select().from(devices).where(eq(devices.user, params.userId))
    : await db.select().from(devices)

  const totalSentSMSCount = deviceRows.reduce((acc, device) => acc + (device.sentSMSCount || 0), 0)
  const totalReceivedSMSCount = deviceRows.reduce(
    (acc, device) => acc + (device.receivedSMSCount || 0),
    0,
  )

  return {
    totalSentSMSCount,
    totalReceivedSMSCount,
    totalDeviceCount: deviceRows.length,
    totalApiKeyCount: 0,
  }
}
