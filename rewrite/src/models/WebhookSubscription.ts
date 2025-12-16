import mongoose, { type InferSchemaType } from 'mongoose'
import { WebhookEvent } from '../webhook/webhook-event'

const webhookSubscriptionSchema = new mongoose.Schema(
  {
    user: { type: mongoose.Schema.Types.ObjectId, required: true },
    isActive: { type: Boolean, default: true },
    events: { type: [String], default: [WebhookEvent.MESSAGE_RECEIVED] },
    deliveryUrl: { type: String, required: true },
    signingSecret: { type: String, required: true },
    successfulDeliveryCount: { type: Number, default: 0 },
    deliveryFailureCount: { type: Number, default: 0 },
    deliveryAttemptCount: { type: Number, default: 0 },
    lastDeliveryAttemptAt: { type: Date },
    lastDeliverySuccessAt: { type: Date },
    lastDeliveryFailureAt: { type: Date },
  },
  {
    timestamps: true,
    collection: 'webhooksubscriptions',
  },
)

webhookSubscriptionSchema.index({ user: 1, events: 1 }, { unique: true })

export type WebhookSubscription = InferSchemaType<typeof webhookSubscriptionSchema>
export type WebhookSubscriptionDocument = mongoose.HydratedDocument<WebhookSubscription>

export const WebhookSubscriptionModel =
  (mongoose.models.WebhookSubscription as mongoose.Model<WebhookSubscription>) ||
  mongoose.model<WebhookSubscription>('WebhookSubscription', webhookSubscriptionSchema)

