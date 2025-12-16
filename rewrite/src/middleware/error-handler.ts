import type { NextFunction, Request, Response } from 'express'
import mongoose from 'mongoose'
import { HttpError } from '../utils/http-error'

export function errorHandler(
  err: unknown,
  _req: Request,
  res: Response,
  _next: NextFunction,
) {
  if (err instanceof HttpError) {
    return res.status(err.status).json(err.body ?? { error: err.message })
  }

  if (err instanceof mongoose.Error.ValidationError) {
    return res.status(400).json({ error: err.message })
  }

  // eslint-disable-next-line no-console
  console.error(err)
  return res.status(500).json({ error: 'Internal Server Error' })
}

