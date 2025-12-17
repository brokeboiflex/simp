import axios from 'axios'
import * as crypto from 'crypto'
import { and, arrayContains, asc, desc, eq, gt, gte, isNotNull, isNull, lt, lte, or, sql } from 'drizzle-orm'
import { db } from '../db'
import { devices, sms, webhookNotifications, webhookSubscriptions } from '../db/schema'
import { WebhookEvent } from '../webhook/webhook-event'
import { badRequest, notFound } from '../utils/http-error'

export type CreateWebhookInput = {
  deliveryUrl: string
  signingSecret: string
  events: WebhookEvent[]
}

export type UpdateWebhookInput = Partial<CreateWebhookInput> & {
  isActive?: boolean
}

const uuidRegex =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i

function requireValidUuid(id: string, message: string) {
  if (!uuidRegex.test(id)) throw badRequest(message)
}

function getNotificationStatus(notification: {
  deliveredAt: Date | null
  deliveryAttemptAbortedAt: Date | null
  deliveryAttemptCount: number
}) {
  if (notification.deliveredAt) return 'delivered'
  if (notification.deliveryAttemptAbortedAt || notification.deliveryAttemptCount >= 10) return 'failed'
  if (notification.deliveryAttemptCount > 0) return 'retrying'
  return 'pending'
}

function getNextDeliveryAttemptAt(deliveryAttemptCount: number): Date {
  const delaySequence = [3, 5, 30, 60, 360, 1440, 4320, 10080, 43200]
  const delayInMinutes =
    delaySequence[Math.min(deliveryAttemptCount - 1, delaySequence.length - 1)] ||
    delaySequence[delaySequence.length - 1]
  return new Date(Date.now() + delayInMinutes * 60 * 1000)
}

async function attemptWebhookDelivery(webhookNotification: any) {
  const now = new Date()
  const webhookSubscriptionId = webhookNotification.webhookSubscription

  const [webhookSubscription] = await db
    .select()
    .from(webhookSubscriptions)
    .where(eq(webhookSubscriptions._id, webhookSubscriptionId))
    .limit(1)

  if (!webhookSubscription) {
    // eslint-disable-next-line no-console
    console.log(`Webhook subscription not found for ${webhookSubscriptionId}`)
    return
  }

  if (!webhookSubscription.isActive) {
    await db
      .update(webhookNotifications)
      .set({ deliveryAttemptAbortedAt: now, updatedAt: now })
      .where(eq(webhookNotifications._id, webhookNotification._id))

    // eslint-disable-next-line no-console
    console.log(`Webhook subscription is not active for ${webhookNotification._id}, aborting delivery`)
    return
  }

  const signature = crypto
    .createHmac('sha256', webhookSubscription.signingSecret)
    .update(JSON.stringify(webhookNotification.payload))
    .digest('hex')

  const nextAttemptCount = (webhookNotification.deliveryAttemptCount || 0) + 1

  try {
    await axios.post(webhookSubscription.deliveryUrl, webhookNotification.payload, {
      headers: { 'X-Signature': signature },
      timeout: 10000,
    })

    await db
      .update(webhookNotifications)
      .set({
        deliveryAttemptCount: nextAttemptCount,
        lastDeliveryAttemptAt: now,
        nextDeliveryAttemptAt: getNextDeliveryAttemptAt(nextAttemptCount),
        deliveredAt: now,
        updatedAt: now,
      })
      .where(eq(webhookNotifications._id, webhookNotification._id))

    await db
      .update(webhookSubscriptions)
      .set({
        successfulDeliveryCount: sql`${webhookSubscriptions.successfulDeliveryCount} + 1`,
        deliveryAttemptCount: sql`${webhookSubscriptions.deliveryAttemptCount} + 1`,
        lastDeliveryAttemptAt: now,
        lastDeliverySuccessAt: now,
        updatedAt: now,
      })
      .where(eq(webhookSubscriptions._id, webhookSubscription._id))
  } catch (error: any) {
    // eslint-disable-next-line no-console
    console.log(
      `Failed to deliver webhook notification: ID ${webhookNotification._id}, status code: ${error.response?.status}, message: ${error.message}`,
    )

    await db
      .update(webhookNotifications)
      .set({
        deliveryAttemptCount: nextAttemptCount,
        lastDeliveryAttemptAt: now,
        nextDeliveryAttemptAt: getNextDeliveryAttemptAt(nextAttemptCount),
        updatedAt: now,
      })
      .where(eq(webhookNotifications._id, webhookNotification._id))

    await db
      .update(webhookSubscriptions)
      .set({
        deliveryFailureCount: sql`${webhookSubscriptions.deliveryFailureCount} + 1`,
        deliveryAttemptCount: sql`${webhookSubscriptions.deliveryAttemptCount} + 1`,
        lastDeliveryAttemptAt: now,
        lastDeliveryFailureAt: now,
        updatedAt: now,
      })
      .where(eq(webhookSubscriptions._id, webhookSubscription._id))
  }
}

export async function startWebhookDeliveryScheduler() {
  if (process.env.NODE_ENV !== 'production') return

  const intervalMs = 3 * 60 * 1000
  setInterval(async () => {
    const now = new Date()
    const notifications = await db
      .select()
      .from(webhookNotifications)
      .where(
        and(
          lte(webhookNotifications.nextDeliveryAttemptAt, now),
          isNull(webhookNotifications.deliveredAt),
          lt(webhookNotifications.deliveryAttemptCount, 10),
          isNull(webhookNotifications.deliveryAttemptAbortedAt),
        ),
      )
      .orderBy(asc(webhookNotifications.nextDeliveryAttemptAt))
      .limit(30)

    if (notifications.length === 0) return

    // eslint-disable-next-line no-console
    console.log(`delivering ${notifications.length} webhook notifications`)
    for (const notification of notifications) {
      await attemptWebhookDelivery(notification)
    }
  }, intervalMs).unref()
}

export async function findWebhooksForUser(params: { userId?: string }) {
  if (params.userId) {
    return db
      .select()
      .from(webhookSubscriptions)
      .where(eq(webhookSubscriptions.user, params.userId))
      .orderBy(desc(webhookSubscriptions.createdAt))
  }
  return db.select().from(webhookSubscriptions).orderBy(desc(webhookSubscriptions.createdAt))
}

export async function findWebhookById(params: { userId?: string; webhookId: string }) {
  requireValidUuid(params.webhookId, 'Invalid webhookId')

  const whereClause = params.userId
    ? and(eq(webhookSubscriptions._id, params.webhookId), eq(webhookSubscriptions.user, params.userId))
    : eq(webhookSubscriptions._id, params.webhookId)

  const [webhook] = await db.select().from(webhookSubscriptions).where(whereClause).limit(1)
  if (!webhook) {
    throw notFound('Subscription not found')
  }

  return webhook
}

export async function findWebhookNotificationsForUser(params: {
  userId?: string
  page?: number
  limit?: number
  status?: string
  eventType?: string
  deviceId?: string
  start?: string | Date
  end?: string | Date
}) {
  const pageNum = Math.max(1, Number.parseInt((params.page || 1).toString()) || 1)
  const limitNum = Math.max(1, Number.parseInt((params.limit || 10).toString()) || 10)
  const skip = (pageNum - 1) * limitNum

  const normalizedStatus = params.status?.toString().toLowerCase()
  if (
    normalizedStatus &&
    !['delivered', 'failed', 'retrying', 'pending'].includes(normalizedStatus)
  ) {
    return {
      data: [],
      meta: { page: pageNum, limit: limitNum, total: 0, totalPages: 0 },
    }
  }

  const whereParts: any[] = []

  if (params.userId) {
    whereParts.push(eq(webhookSubscriptions.user, params.userId))
  }

  if (params.eventType) {
    whereParts.push(eq(webhookNotifications.event, params.eventType))
  }

  if (params.start && params.end) {
    const startDate = new Date(params.start)
    const endDate = new Date(params.end)
    if (!Number.isNaN(startDate.getTime()) && !Number.isNaN(endDate.getTime())) {
      whereParts.push(gte(webhookNotifications.createdAt, startDate))
      whereParts.push(lte(webhookNotifications.createdAt, endDate))
    }
  }

  if (params.deviceId) {
    requireValidUuid(params.deviceId, 'Invalid deviceId')
    whereParts.push(eq(devices._id, params.deviceId))
  }

  if (normalizedStatus) {
    switch (normalizedStatus) {
      case 'delivered':
        whereParts.push(isNotNull(webhookNotifications.deliveredAt))
        break
      case 'failed':
        whereParts.push(
          and(
            isNull(webhookNotifications.deliveredAt),
            or(
              isNotNull(webhookNotifications.deliveryAttemptAbortedAt),
              gte(webhookNotifications.deliveryAttemptCount, 10),
            ),
          ),
        )
        break
      case 'retrying':
        whereParts.push(
          and(
            isNull(webhookNotifications.deliveredAt),
            isNull(webhookNotifications.deliveryAttemptAbortedAt),
            gt(webhookNotifications.deliveryAttemptCount, 0),
            lt(webhookNotifications.deliveryAttemptCount, 10),
          ),
        )
        break
      case 'pending':
        whereParts.push(
          and(
            isNull(webhookNotifications.deliveredAt),
            isNull(webhookNotifications.deliveryAttemptAbortedAt),
            eq(webhookNotifications.deliveryAttemptCount, 0),
          ),
        )
        break
    }
  }

  const whereClause = and(sql`true`, ...whereParts)

  const [countRow] = await db
    .select({ count: sql`count(*)` })
    .from(webhookNotifications)
    .leftJoin(
      webhookSubscriptions,
      eq(webhookNotifications.webhookSubscription, webhookSubscriptions._id),
    )
    .leftJoin(sms, eq(webhookNotifications.sms, sms._id))
    .leftJoin(devices, eq(sms.device, devices._id))
    .where(whereClause)

  const total = Number(countRow?.count || 0)
  const totalPages = Math.ceil(total / limitNum)

  const rows = await db
    .select({
      _id: webhookNotifications._id,
      webhookSubscription: webhookNotifications.webhookSubscription,
      event: webhookNotifications.event,
      payload: webhookNotifications.payload,
      sms: webhookNotifications.sms,
      deliveredAt: webhookNotifications.deliveredAt,
      lastDeliveryAttemptAt: webhookNotifications.lastDeliveryAttemptAt,
      nextDeliveryAttemptAt: webhookNotifications.nextDeliveryAttemptAt,
      deliveryAttemptCount: webhookNotifications.deliveryAttemptCount,
      deliveryAttemptAbortedAt: webhookNotifications.deliveryAttemptAbortedAt,
      createdAt: webhookNotifications.createdAt,
      updatedAt: webhookNotifications.updatedAt,
      smsData: {
        _id: sms._id,
        device: sms.device,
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
      },
      deviceData: {
        _id: devices._id,
        brand: devices.brand,
        model: devices.model,
        buildId: devices.buildId,
        enabled: devices.enabled,
      },
      webhookSubscriptionData: {
        _id: webhookSubscriptions._id,
        user: webhookSubscriptions.user,
        isActive: webhookSubscriptions.isActive,
        events: webhookSubscriptions.events,
        deliveryUrl: webhookSubscriptions.deliveryUrl,
        signingSecret: webhookSubscriptions.signingSecret,
        successfulDeliveryCount: webhookSubscriptions.successfulDeliveryCount,
        deliveryFailureCount: webhookSubscriptions.deliveryFailureCount,
        deliveryAttemptCount: webhookSubscriptions.deliveryAttemptCount,
        lastDeliveryAttemptAt: webhookSubscriptions.lastDeliveryAttemptAt,
        lastDeliverySuccessAt: webhookSubscriptions.lastDeliverySuccessAt,
        lastDeliveryFailureAt: webhookSubscriptions.lastDeliveryFailureAt,
        createdAt: webhookSubscriptions.createdAt,
        updatedAt: webhookSubscriptions.updatedAt,
      },
    })
    .from(webhookNotifications)
    .leftJoin(
      webhookSubscriptions,
      eq(webhookNotifications.webhookSubscription, webhookSubscriptions._id),
    )
    .leftJoin(sms, eq(webhookNotifications.sms, sms._id))
    .leftJoin(devices, eq(sms.device, devices._id))
    .where(whereClause)
    .orderBy(desc(webhookNotifications.createdAt))
    .limit(limitNum)
    .offset(skip)

  const data = rows.map((row) => ({
    ...row,
    smsData: row.smsData?._id ? row.smsData : null,
    deviceData: row.deviceData?._id ? row.deviceData : null,
    webhookSubscriptionData: row.webhookSubscriptionData?._id ? row.webhookSubscriptionData : null,
    computedStatus: getNotificationStatus(row),
  }))

  return {
    data,
    meta: { page: pageNum, limit: limitNum, total, totalPages },
  }
}

export async function createWebhook(params: { userId?: string; input: CreateWebhookInput }) {
  const { events, deliveryUrl, signingSecret } = params.input

  if (!deliveryUrl || typeof deliveryUrl !== 'string') {
    throw badRequest('Invalid delivery URL')
  }

  if (!signingSecret || typeof signingSecret !== 'string') {
    throw badRequest('Invalid signing secret')
  }

  if (!Array.isArray(events) || events.length === 0) {
    throw badRequest('Invalid event type')
  }

  try {
    new URL(deliveryUrl)
  } catch {
    throw badRequest('Invalid delivery URL')
  }

  if (signingSecret.length < 20) {
    throw badRequest('Invalid signing secret')
  }

  const userMatch = params.userId
    ? eq(webhookSubscriptions.user, params.userId)
    : isNull(webhookSubscriptions.user)

  const [existingSubscription] = await db
    .select({ _id: webhookSubscriptions._id })
    .from(webhookSubscriptions)
    .where(and(userMatch, eq(webhookSubscriptions.events, events)))
    .limit(1)

  if (existingSubscription) {
    throw badRequest('You have already subscribed to this event')
  }

  if (!events.every((event) => Object.values(WebhookEvent).includes(event))) {
    throw badRequest('Invalid event type')
  }

  const [created] = await db
    .insert(webhookSubscriptions)
    .values({
      user: params.userId ?? null,
      events,
      deliveryUrl,
      signingSecret,
      updatedAt: new Date(),
    })
    .returning()

  return created
}

export async function updateWebhook(params: {
  userId?: string
  webhookId: string
  input: UpdateWebhookInput
}) {
  requireValidUuid(params.webhookId, 'Invalid webhookId')

  const whereClause = params.userId
    ? and(eq(webhookSubscriptions._id, params.webhookId), eq(webhookSubscriptions.user, params.userId))
    : eq(webhookSubscriptions._id, params.webhookId)

  const [existing] = await db.select().from(webhookSubscriptions).where(whereClause).limit(1)
  if (!existing) {
    throw notFound('Subscription not found')
  }

  const updates: any = { updatedAt: new Date() }

  if (Object.prototype.hasOwnProperty.call(params.input, 'isActive')) {
    updates.isActive = Boolean(params.input.isActive)
  }

  if (Object.prototype.hasOwnProperty.call(params.input, 'deliveryUrl') && params.input.deliveryUrl) {
    updates.deliveryUrl = params.input.deliveryUrl
  }

  if (Object.prototype.hasOwnProperty.call(params.input, 'signingSecret')) {
    if (!params.input.signingSecret || params.input.signingSecret.length < 20) {
      throw badRequest('Invalid signing secret')
    }
    updates.signingSecret = params.input.signingSecret
  }

  if (Object.prototype.hasOwnProperty.call(params.input, 'events')) {
    if (!Array.isArray(params.input.events) || params.input.events.length === 0) {
      throw badRequest('Choose atleast one event to receive')
    }
    updates.events = params.input.events
  }

  const [updated] = await db.update(webhookSubscriptions).set(updates).where(whereClause).returning()
  return updated || existing
}

export async function deliverNotification(params: {
  sms: any
  userId?: string
  event: WebhookEvent
}) {
  if (!Object.values(WebhookEvent).includes(params.event)) {
    throw badRequest('Invalid event type')
  }

  let [webhookSubscription] = params.userId
    ? await db
        .select()
        .from(webhookSubscriptions)
        .where(
          and(
            eq(webhookSubscriptions.user, params.userId),
            arrayContains(webhookSubscriptions.events, [params.event]),
            eq(webhookSubscriptions.isActive, true),
          ),
        )
        .limit(1)
    : []

  if (!webhookSubscription) {
    ;[webhookSubscription] = await db
      .select()
      .from(webhookSubscriptions)
      .where(
        and(
          isNull(webhookSubscriptions.user),
          arrayContains(webhookSubscriptions.events, [params.event]),
          eq(webhookSubscriptions.isActive, true),
        ),
      )
      .limit(1)
  }

  if (!webhookSubscription) return

  let payload: Record<string, any> = {
    smsId: params.sms._id,
    message: params.sms.message,
    deviceId: params.sms.device,
    webhookSubscriptionId: webhookSubscription._id,
    webhookEvent: params.event,
  }

  switch (params.event) {
    case WebhookEvent.MESSAGE_RECEIVED:
      payload = { ...payload, sender: params.sms.sender, receivedAt: params.sms.receivedAt }
      break
    case WebhookEvent.MESSAGE_DELIVERED:
      payload = {
        ...payload,
        smsBatchId: params.sms.smsBatch,
        status: params.sms.status,
        recipient: params.sms.recipient,
        sentAt: params.sms.sentAt,
        deliveredAt: params.sms.deliveredAt,
      }
      break
    case WebhookEvent.MESSAGE_SENT:
      payload = {
        ...payload,
        smsBatchId: params.sms.smsBatch,
        status: params.sms.status,
        recipient: params.sms.recipient,
        sentAt: params.sms.sentAt,
      }
      break
    case WebhookEvent.MESSAGE_FAILED:
      payload = {
        ...payload,
        smsBatchId: params.sms.smsBatch,
        status: params.sms.status,
        recipient: params.sms.recipient,
        errorCode: params.sms.errorCode,
        errorMessage: params.sms.errorMessage,
        failedAt: params.sms.failedAt,
      }
      break
    case WebhookEvent.UNKNOWN_STATE:
      payload = {
        ...payload,
        smsBatchId: params.sms.smsBatch,
        status: params.sms.status,
        recipient: params.sms.recipient,
      }
      break
  }

  const [webhookNotification] = await db
    .insert(webhookNotifications)
    .values({
      webhookSubscription: webhookSubscription._id,
      event: params.event,
      payload,
      sms: params.sms._id,
      updatedAt: new Date(),
    })
    .returning()

  await attemptWebhookDelivery(webhookNotification)
}
