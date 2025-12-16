import mongoose, { type InferSchemaType } from 'mongoose'

const webhookNotificationSchema = new mongoose.Schema(
  {
    webhookSubscription: {
      type: mongoose.Schema.Types.ObjectId,
      ref: 'WebhookSubscription',
      required: true,
    },
    event: { type: String, required: true },
    payload: { type: Object, required: true },
    sms: { type: mongoose.Schema.Types.ObjectId, ref: 'SMS' },
    deliveredAt: { type: Date },
    lastDeliveryAttemptAt: { type: Date },
    nextDeliveryAttemptAt: { type: Date },
    deliveryAttemptCount: { type: Number, default: 0 },
    deliveryAttemptAbortedAt: { type: Date },
  },
  {
    timestamps: true,
    collection: 'webhooknotifications',
  },
)

export type WebhookNotification = InferSchemaType<typeof webhookNotificationSchema>
export type WebhookNotificationDocument = mongoose.HydratedDocument<WebhookNotification>

export const WebhookNotificationModel =
  (mongoose.models.WebhookNotification as mongoose.Model<WebhookNotification>) ||
  mongoose.model<WebhookNotification>('WebhookNotification', webhookNotificationSchema)

