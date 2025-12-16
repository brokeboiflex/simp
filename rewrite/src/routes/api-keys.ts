import { Router } from 'express'
import bcrypt from 'bcryptjs'
import { v4 as uuidv4 } from 'uuid'
import { ApiKeyModel } from '../models/ApiKey'
import { asyncHandler } from '../utils/async-handler'
import { unauthorized } from '../utils/http-error'

export const apiKeysRouter = Router()

apiKeysRouter.get(
  '/',
  asyncHandler(async (req, res) => {
    if (!req.userId) {
      throw unauthorized()
    }

    const data = await ApiKeyModel.find({ user: req.userId }, null, {
      sort: { createdAt: -1 },
    })
    return res.json({ data })
  }),
)

apiKeysRouter.post(
  '/',
  asyncHandler(async (req, res) => {
    if (!req.userId) {
      throw unauthorized()
    }

    const apiKey = uuidv4()
    const hashedApiKey = await bcrypt.hash(apiKey, 10)

    const newApiKey = await ApiKeyModel.create({
      apiKey: apiKey.substr(0, 17) + '*'.repeat(18),
      hashedApiKey,
      user: req.userId,
    })

    return res.status(201).json({
      data: {
        apiKey,
        apiKeyId: newApiKey._id,
        message: 'Save this key, it wont be shown again ;)',
      },
    })
  }),
)

