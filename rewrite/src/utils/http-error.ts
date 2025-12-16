export class HttpError extends Error {
  status: number
  body?: any

  constructor(status: number, message: string, body?: any) {
    super(message)
    this.status = status
    this.body = body
  }
}

export function badRequest(message: string, body?: any) {
  return new HttpError(400, message, body)
}

export function unauthorized(message = 'Unauthorized') {
  return new HttpError(401, message, { error: message })
}

export function forbidden(message = 'Forbidden') {
  return new HttpError(403, message, { error: message })
}

export function notFound(message = 'Not Found') {
  return new HttpError(404, message, { error: message })
}

