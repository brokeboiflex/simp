import type mongoose from 'mongoose'
import type { ApiKeyDocument } from '../models/ApiKey'

declare global {
  namespace Express {
    interface Request {
      apiKey?: ApiKeyDocument
      userId?: mongoose.Types.ObjectId
    }
  }
}

export {}

