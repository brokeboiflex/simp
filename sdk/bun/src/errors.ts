export class HttpError extends Error {
  status: number
  body?: Record<string, unknown>

  constructor(status: number, message: string, body?: Record<string, unknown>) {
    super(message)
    this.status = status
    this.body = body
  }
}

export const badRequest = (message: string, extra?: Record<string, unknown>) =>
  new HttpError(400, message, { success: false, error: message, ...extra })

export const unauthorized = (message = 'Unauthorized') =>
  new HttpError(401, message, { success: false, error: message })

export const forbidden = (message = 'Forbidden') =>
  new HttpError(403, message, { success: false, error: message })

export const notFound = (message = 'Not Found') =>
  new HttpError(404, message, { success: false, error: message })

export const gone = (message: string) =>
  new HttpError(410, message, { success: false, error: message })

export const toResponse = (err: unknown): { status: number; body: unknown } => {
  if (err instanceof HttpError) {
    return { status: err.status, body: err.body ?? { success: false, error: err.message } }
  }
  return { status: 500, body: { success: false, error: (err as Error)?.message ?? 'Internal error' } }
}
