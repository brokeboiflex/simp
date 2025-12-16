import mongoose, { type InferSchemaType } from 'mongoose'

const smsSchema = new mongoose.Schema(
  {
    device: { type: mongoose.Schema.Types.ObjectId, ref: 'Device', required: true },
    smsBatch: { type: mongoose.Schema.Types.ObjectId, ref: 'SMSBatch' },
    message: { type: String },
    encrypted: { type: Boolean, default: false },
    encryptedMessage: { type: String },
    type: { type: String, required: true },
    sender: { type: String },
    receivedAt: { type: Date },
    recipient: { type: String },
    requestedAt: { type: Date },
    sentAt: { type: Date },
    deliveredAt: { type: Date },
    failedAt: { type: Date },
    errorCode: { type: String },
    errorMessage: { type: String },
    status: { type: String, default: 'pending' },
    metadata: { type: Object },
  },
  {
    timestamps: true,
    collection: 'sms',
  },
)

smsSchema.index({ device: 1, type: 1, receivedAt: -1 })

export type SMS = InferSchemaType<typeof smsSchema>
export type SMSDocument = mongoose.HydratedDocument<SMS>

export const SMSModel =
  (mongoose.models.SMS as mongoose.Model<SMS>) || mongoose.model<SMS>('SMS', smsSchema)

