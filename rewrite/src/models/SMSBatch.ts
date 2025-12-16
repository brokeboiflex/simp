import mongoose, { type InferSchemaType } from 'mongoose'

const smsBatchSchema = new mongoose.Schema(
  {
    device: { type: mongoose.Schema.Types.ObjectId, ref: 'Device' },
    message: { type: String },
    encrypted: { type: Boolean, default: false },
    encryptedMessage: { type: String },
    recipientCount: { type: Number },
    recipientPreview: { type: String },
    successCount: { type: Number, default: 0 },
    failureCount: { type: Number, default: 0 },
    status: { type: String, default: 'pending' },
    error: { type: String },
    completedAt: { type: Date },
    metadata: { type: Object },
  },
  {
    timestamps: true,
    collection: 'smsbatches',
  },
)

export type SMSBatch = InferSchemaType<typeof smsBatchSchema>
export type SMSBatchDocument = mongoose.HydratedDocument<SMSBatch>

export const SMSBatchModel =
  (mongoose.models.SMSBatch as mongoose.Model<SMSBatch>) ||
  mongoose.model<SMSBatch>('SMSBatch', smsBatchSchema)

