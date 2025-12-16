import type { NextFunction, Request, Response } from 'express'
import bcrypt from 'bcryptjs'
import { ApiKeyModel } from '../models/ApiKey'
import { unauthorized } from '../utils/http-error'

function escapeRegExp(value: string) {
  // https://developer.mozilla.org/en-US/docs/Web/JavaScript/Guide/Regular_expressions#escaping
  return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

export async function apiKeyAuth(req: Request, _res: Response, next: NextFunction) {
  try {
    const apiKeyString = (req.headers['x-api-key'] as string | undefined) || (req.query.apiKey as string | undefined)
    if (!apiKeyString || typeof apiKeyString !== 'string') {
      throw unauthorized()
    }

    const prefix = apiKeyString.substr(0, 17)
    const regex = new RegExp(`^${escapeRegExp(prefix)}`)

    const apiKey = await ApiKeyModel.findOne({
      apiKey: { $regex: regex },
      $or: [{ revokedAt: null }, { revokedAt: { $exists: false } }],
    })

    if (!apiKey || !bcrypt.compareSync(apiKeyString, apiKey.hashedApiKey)) {
      throw unauthorized()
    }

    req.apiKey = apiKey
    req.userId = apiKey.user as any

    ApiKeyModel.findByIdAndUpdate(
      apiKey._id,
      { $inc: { usageCount: 1 }, lastUsedAt: new Date() },
      { new: true },
    )
      .exec()
      .catch(() => {})

    next()
  } catch (error) {
    next(error)
  }
}

