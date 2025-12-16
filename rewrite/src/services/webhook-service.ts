import axios from 'axios'
import * as crypto from 'crypto'
import mongoose, { type Types } from 'mongoose'
import { WebhookSubscriptionModel } from '../models/WebhookSubscription'
import {
  WebhookNotificationModel,
  type WebhookNotificationDocument,
} from '../models/WebhookNotification'
import type { SMSDocument } from '../models/SMS'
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

function getNextDeliveryAttemptAt(deliveryAttemptCount: number): Date {
  const delaySequence = [3, 5, 30, 60, 360, 1440, 4320, 10080, 43200]
  const delayInMinutes =
    delaySequence[Math.min(deliveryAttemptCount - 1, delaySequence.length - 1)] ||
    delaySequence[delaySequence.length - 1]
  return new Date(Date.now() + delayInMinutes * 60 * 1000)
}

async function attemptWebhookDelivery(webhookNotification: WebhookNotificationDocument) {
  const now = new Date()
  const webhookSubscriptionId = webhookNotification.webhookSubscription

  const webhookSubscription = await WebhookSubscriptionModel.findById(webhookSubscriptionId)
  if (!webhookSubscription) {
    // eslint-disable-next-line no-console
    console.log(`Webhook subscription not found for ${webhookSubscriptionId}`)
    return
  }

  if (!webhookSubscription.isActive) {
    webhookNotification.deliveryAttemptAbortedAt = now
    await webhookNotification.save()
    // eslint-disable-next-line no-console
    console.log(
      `Webhook subscription is not active for ${webhookNotification._id}, aborting delivery`,
    )
    return
  }

  const deliveryUrl = webhookSubscription.deliveryUrl
  const signingSecret = webhookSubscription.signingSecret

  const signature = crypto
    .createHmac('sha256', signingSecret)
    .update(JSON.stringify(webhookNotification.payload))
    .digest('hex')

  try {
    await axios.post(deliveryUrl, webhookNotification.payload, {
      headers: { 'X-Signature': signature },
      timeout: 10000,
    })

    webhookNotification.deliveryAttemptCount += 1
    webhookNotification.lastDeliveryAttemptAt = now
    webhookNotification.nextDeliveryAttemptAt = getNextDeliveryAttemptAt(
      webhookNotification.deliveryAttemptCount,
    )
    webhookNotification.deliveredAt = now
    await webhookNotification.save()

    webhookSubscription.successfulDeliveryCount += 1
    webhookSubscription.lastDeliverySuccessAt = now
  } catch (error: any) {
    // eslint-disable-next-line no-console
    console.log(
      `Failed to deliver webhook notification: ID ${webhookNotification._id}, status code: ${error.response?.status}, message: ${error.message}`,
    )

    webhookNotification.deliveryAttemptCount += 1
    webhookNotification.lastDeliveryAttemptAt = now
    webhookNotification.nextDeliveryAttemptAt = getNextDeliveryAttemptAt(
      webhookNotification.deliveryAttemptCount,
    )
    await webhookNotification.save()

    webhookSubscription.deliveryFailureCount += 1
    webhookSubscription.lastDeliveryFailureAt = now
  } finally {
    webhookSubscription.deliveryAttemptCount += 1
    await webhookSubscription.save()
  }
}

export async function startWebhookDeliveryScheduler() {
  if (process.env.NODE_ENV !== 'production') return

  const intervalMs = 3 * 60 * 1000
  setInterval(async () => {
    const now = new Date()
    const notifications = await WebhookNotificationModel.find({
      nextDeliveryAttemptAt: { $lte: now },
      deliveredAt: null,
      deliveryAttemptCount: { $lt: 10 },
      deliveryAttemptAbortedAt: null,
    })
      .sort({ nextDeliveryAttemptAt: 1 })
      .limit(30)

    if (notifications.length === 0) return

    // eslint-disable-next-line no-console
    console.log(`delivering ${notifications.length} webhook notifications`)
    for (const notification of notifications) {
      await attemptWebhookDelivery(notification)
    }
  }, intervalMs).unref()
}

export async function findWebhooksForUser(params: { userId?: Types.ObjectId }) {
  if (params.userId) {
    return WebhookSubscriptionModel.find({ user: params.userId })
  }
  return WebhookSubscriptionModel.find({})
}

export async function findWebhookById(params: { userId?: Types.ObjectId; webhookId: string }) {
  const query: any = { _id: params.webhookId }
  if (params.userId) {
    query.user = params.userId
  }

  const webhook = await WebhookSubscriptionModel.findOne(query)

  if (!webhook) {
    throw notFound('Subscription not found')
  }

  return webhook
}

export async function findWebhookNotificationsForUser(params: {
  userId?: Types.ObjectId
  page?: number
  limit?: number
  status?: string
  eventType?: string
  deviceId?: string
  start?: string | Date
  end?: string | Date
}): Promise<{ data: any[]; meta: any }> {
  const matchStage: any = {}
  if (params.userId) {
    const userWebhookSubscription = await WebhookSubscriptionModel.findOne({
      user: params.userId,
    })

    if (!userWebhookSubscription) {
      return {
        data: [],
        meta: { page: 1, limit: params.limit || 10, total: 0, totalPages: 0 },
      }
    }

    matchStage.webhookSubscription = userWebhookSubscription._id
  }

  if (params.eventType) {
    matchStage.event = params.eventType
  }

  if (
    params.start &&
    params.end &&
    !Number.isNaN(new Date(params.start).getTime()) &&
    !Number.isNaN(new Date(params.end).getTime())
  ) {
    matchStage.createdAt = { $gte: new Date(params.start), $lte: new Date(params.end) }
  }

  const pageNum = Math.max(1, Number.parseInt((params.page || 1).toString()) || 1)
  const limitNum = Math.max(1, Number.parseInt((params.limit || 10).toString()) || 10)
  const skip = (pageNum - 1) * limitNum

  const commonPipeline: any[] = [
    { $match: matchStage },
    {
      $lookup: {
        from: 'sms',
        localField: 'sms',
        foreignField: '_id',
        as: 'smsData',
      },
    },
    { $unwind: { path: '$smsData', preserveNullAndEmptyArrays: true } },
    {
      $lookup: {
        from: 'devices',
        localField: 'smsData.device',
        foreignField: '_id',
        as: 'deviceData',
      },
    },
    { $unwind: { path: '$deviceData', preserveNullAndEmptyArrays: true } },
    {
      $lookup: {
        from: 'webhooksubscriptions',
        localField: 'webhookSubscription',
        foreignField: '_id',
        as: 'webhookSubscriptionData',
      },
    },
    { $unwind: { path: '$webhookSubscriptionData', preserveNullAndEmptyArrays: true } },
    {
      $addFields: {
        computedStatus: {
          $cond: {
            if: { $ne: ['$deliveredAt', null] },
            then: 'delivered',
            else: {
              $cond: {
                if: {
                  $or: [
                    { $ne: ['$deliveryAttemptAbortedAt', null] },
                    { $gte: ['$deliveryAttemptCount', 10] },
                  ],
                },
                then: 'failed',
                else: {
                  $cond: {
                    if: {
                      $and: [
                        { $eq: ['$deliveredAt', null] },
                        { $eq: ['$deliveryAttemptAbortedAt', null] },
                        { $gt: ['$deliveryAttemptCount', 0] },
                        { $lt: ['$deliveryAttemptCount', 10] },
                      ],
                    },
                    then: 'retrying',
                    else: 'pending',
                  },
                },
              },
            },
          },
        },
      },
    },
  ]

  if (params.status) {
    commonPipeline.push({ $match: { computedStatus: params.status } })
  }

  if (params.deviceId) {
    if (!mongoose.Types.ObjectId.isValid(params.deviceId)) {
      throw badRequest('Invalid deviceId')
    }
    commonPipeline.push({
      $match: { 'deviceData._id': new mongoose.Types.ObjectId(params.deviceId) },
    })
  }

  const facetPipeline = [
    ...commonPipeline,
    {
      $facet: {
        totalCount: [{ $count: 'count' }],
        data: [{ $sort: { createdAt: -1 } }, { $skip: skip }, { $limit: limitNum }],
      },
    },
    {
      $project: {
        data: 1,
        totalCount: { $ifNull: [{ $arrayElemAt: ['$totalCount.count', 0] }, 0] },
      },
    },
  ]

  const [result] = await WebhookNotificationModel.aggregate(facetPipeline)
  const total = result?.totalCount || 0
  const data = result?.data || []
  const totalPages = Math.ceil(total / limitNum)

  return {
    data,
    meta: { page: pageNum, limit: limitNum, total, totalPages },
  }
}

export async function createWebhook(params: { userId?: Types.ObjectId; input: CreateWebhookInput }) {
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

  const existingSubscriptionQuery: any = { events }
  if (params.userId) {
    existingSubscriptionQuery.user = params.userId
  } else {
    existingSubscriptionQuery.$or = [{ user: null }, { user: { $exists: false } }]
  }

  const existingSubscription = await WebhookSubscriptionModel.findOne(existingSubscriptionQuery)

  if (existingSubscription) {
    throw badRequest('You have already subscribed to this event')
  }

  if (!events.every((event) => Object.values(WebhookEvent).includes(event))) {
    throw badRequest('Invalid event type')
  }

  const createBody: any = {
    events,
    deliveryUrl,
    signingSecret,
  }
  if (params.userId) {
    createBody.user = params.userId
  }

  return WebhookSubscriptionModel.create(createBody)
}

export async function updateWebhook(params: {
  userId?: Types.ObjectId
  webhookId: string
  input: UpdateWebhookInput
}) {
  const query: any = { _id: params.webhookId }
  if (params.userId) {
    query.user = params.userId
  }

  const webhookSubscription = await WebhookSubscriptionModel.findOne(query)

  if (!webhookSubscription) {
    throw notFound('Subscription not found')
  }

  if (Object.prototype.hasOwnProperty.call(params.input, 'isActive')) {
    webhookSubscription.isActive = Boolean(params.input.isActive)
  }

  if (Object.prototype.hasOwnProperty.call(params.input, 'deliveryUrl') && params.input.deliveryUrl) {
    webhookSubscription.deliveryUrl = params.input.deliveryUrl
  }

  if (Object.prototype.hasOwnProperty.call(params.input, 'signingSecret')) {
    if (!params.input.signingSecret || params.input.signingSecret.length < 20) {
      throw badRequest('Invalid signing secret')
    }
    webhookSubscription.signingSecret = params.input.signingSecret
  }

  if (Object.prototype.hasOwnProperty.call(params.input, 'events')) {
    if (!Array.isArray(params.input.events) || params.input.events.length === 0) {
      throw badRequest('Choose atleast one event to receive')
    }
    webhookSubscription.events = params.input.events
  }

  await webhookSubscription.save()
  return webhookSubscription
}

export async function deliverNotification(params: {
  sms: SMSDocument
  userId?: Types.ObjectId
  event: WebhookEvent
}) {
  let webhookSubscription =
    params.userId
      ? await WebhookSubscriptionModel.findOne({
          user: params.userId,
          events: { $in: [params.event] },
          isActive: true,
        })
      : null

  if (!webhookSubscription) {
    webhookSubscription = await WebhookSubscriptionModel.findOne({
      $or: [{ user: null }, { user: { $exists: false } }],
      events: { $in: [params.event] },
      isActive: true,
    })
  }

  if (!webhookSubscription) return

  if (!Object.values(WebhookEvent).includes(params.event)) {
    throw badRequest('Invalid event type')
  }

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

  const webhookNotification = await WebhookNotificationModel.create({
    webhookSubscription: webhookSubscription._id,
    event: params.event,
    payload,
    sms: params.sms._id,
  })

  await attemptWebhookDelivery(webhookNotification)
}
