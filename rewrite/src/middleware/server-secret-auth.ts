import type { NextFunction, Request, Response } from 'express'
import crypto from 'crypto'
import mongoose from 'mongoose'
import { badRequest, unauthorized } from '../utils/http-error'

function safeEqual(a: string, b: string) {
  const aBuf = Buffer.from(a)
  const bBuf = Buffer.from(b)
  if (aBuf.length !== bBuf.length) return false
  return crypto.timingSafeEqual(aBuf, bBuf)
}

export function serverSecretAuth(req: Request, _res: Response, next: NextFunction) {
  try {
    const expectedSecret = process.env.SERVER_SECRET
    if (!expectedSecret) {
      throw new Error('Missing env var: SERVER_SECRET')
    }

    const headerSecret =
      (req.headers['x-server-secret'] as string | undefined) ||
      (req.headers['x-service-secret'] as string | undefined)

    let providedSecret = headerSecret
    if (!providedSecret && req.headers.authorization?.startsWith('Bearer ')) {
      providedSecret = req.headers.authorization.slice('Bearer '.length)
    }

    if (!providedSecret || !safeEqual(providedSecret, expectedSecret)) {
      throw unauthorized()
    }

    const userIdRaw =
      (req.headers['x-user-id'] as string | undefined) || (req.query.userId as string | undefined)

    if (userIdRaw) {
      if (!mongoose.Types.ObjectId.isValid(userIdRaw)) {
        throw badRequest('Invalid userId')
      }
      req.userId = new mongoose.Types.ObjectId(userIdRaw)
    }

    next()
  } catch (error) {
    next(error)
  }
}

