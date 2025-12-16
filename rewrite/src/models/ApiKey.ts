import mongoose, { type InferSchemaType } from 'mongoose'

const apiKeySchema = new mongoose.Schema(
  {
    apiKey: { type: String },
    name: { type: String, default: 'API Key' },
    hashedApiKey: { type: String },
    user: { type: mongoose.Schema.Types.ObjectId, required: true },
    usageCount: { type: Number, default: 0 },
    lastUsedAt: { type: Date },
    revokedAt: { type: Date },
  },
  {
    timestamps: true,
    collection: 'apikeys',
  },
)

export type ApiKey = InferSchemaType<typeof apiKeySchema>
export type ApiKeyDocument = mongoose.HydratedDocument<ApiKey>

export const ApiKeyModel =
  (mongoose.models.ApiKey as mongoose.Model<ApiKey>) ||
  mongoose.model<ApiKey>('ApiKey', apiKeySchema)

