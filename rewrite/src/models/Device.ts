import mongoose, { type InferSchemaType } from 'mongoose'

const deviceSchema = new mongoose.Schema(
  {
    user: { type: mongoose.Schema.Types.ObjectId, required: true },
    enabled: { type: Boolean, default: false },
    fcmToken: { type: String },
    brand: { type: String },
    manufacturer: { type: String },
    model: { type: String },
    serial: { type: String },
    buildId: { type: String },
    os: { type: String },
    osVersion: { type: String },
    appVersionName: { type: String },
    appVersionCode: { type: Number },
    sentSMSCount: { type: Number, default: 0 },
    receivedSMSCount: { type: Number, default: 0 },
  },
  {
    timestamps: true,
    collection: 'devices',
  },
)

export type Device = InferSchemaType<typeof deviceSchema>
export type DeviceDocument = mongoose.HydratedDocument<Device>

export const DeviceModel =
  (mongoose.models.Device as mongoose.Model<Device>) ||
  mongoose.model<Device>('Device', deviceSchema)

