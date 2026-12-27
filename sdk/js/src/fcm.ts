import { GoogleAuth, JWT } from 'google-auth-library'
import type { SmsStore } from './abstractions.js'

const FCM_SCOPE = 'https://www.googleapis.com/auth/firebase.messaging'

export interface FcmConfig {
  projectId: string
  /** Omit both service-account fields to use Application Default Credentials. */
  clientEmail?: string
  /** Private key with `\n` newlines (escape them as `\\n` in env vars). */
  privateKey?: string
}

export interface FcmMessage {
  token: string
  data?: Record<string, string>
  notification?: { title?: string; body?: string }
  android?: { priority?: 'normal' | 'high' }
  [key: string]: unknown
}

export interface FcmSendResponse {
  successCount: number
  failureCount: number
  responses: Array<{
    success: boolean
    messageId?: string
    error?: { code?: string; message?: string }
  }>
}

export class FcmClient {
  private readonly auth: GoogleAuth
  private readonly endpoint: string

  constructor(config: FcmConfig) {
    if (!!config.clientEmail !== !!config.privateKey) {
      throw new Error('Set both Firebase clientEmail and privateKey, or omit both to use Application Default Credentials')
    }
    this.endpoint = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(config.projectId)}/messages:send`
    this.auth = new GoogleAuth({
      projectId: config.projectId,
      scopes: [FCM_SCOPE],
      ...(config.clientEmail && config.privateKey ? {
        authClient: new JWT({
          email: config.clientEmail,
          key: config.privateKey.replace(/\\n/g, '\n'),
          scopes: [FCM_SCOPE],
        }),
      } : {}),
    })
  }

  private async sendOne(message: FcmMessage, headers: Headers) {
    let res: Response
    try {
      res = await fetch(
        this.endpoint,
        {
          method: 'POST',
          headers,
          body: JSON.stringify({ message }),
          signal: AbortSignal.timeout(10_000),
        },
      )
    } catch (err) {
      return {
        success: false as const,
        error: {
          code: (err as { name?: string })?.name === 'TimeoutError' ? 'DEADLINE_EXCEEDED' : 'NETWORK_ERROR',
          message: err instanceof Error ? err.message : String(err),
        },
      }
    }

    if (!res.ok) {
      const text = await res.text()
      let parsed: unknown = null
      try {
        parsed = JSON.parse(text)
      } catch {
        // not JSON, keep raw
      }
      const parsedError = parsed as { error?: { status?: string; message?: string } } | null
      return {
        success: false as const,
        error: {
          code: parsedError?.error?.status ?? String(res.status),
          message: parsedError?.error?.message ?? text,
        },
      }
    }

    const json = (await res.json()) as { name?: string }
    return { success: true as const, messageId: json.name }
  }

  async sendEach(messages: FcmMessage[]): Promise<FcmSendResponse> {
    if (messages.length === 0) {
      return { successCount: 0, failureCount: 0, responses: [] }
    }
    // Google owns credential discovery, refresh, caching and quota-project headers.
    const headers = new Headers(await this.auth.getRequestHeaders(this.endpoint))
    headers.set('Content-Type', 'application/json')
    const responses = await Promise.all(messages.map((m) => this.sendOne(m, headers)))
    const successCount = responses.filter((r) => r.success).length
    return {
      successCount,
      failureCount: responses.length - successCount,
      responses,
    }
  }
}

const DISPATCH_STORAGE_ERROR_SYM = Symbol.for('simp.dispatchStorageError')

export function attachDispatchStorageError(
  response: FcmSendResponse,
  error: unknown,
): FcmSendResponse {
  Object.defineProperty(response, DISPATCH_STORAGE_ERROR_SYM, {
    value: error,
    enumerable: false,
    configurable: true,
  })
  return response
}

export function getDispatchStorageError(response: FcmSendResponse): unknown {
  return (response as unknown as Record<symbol, unknown>)[
    DISPATCH_STORAGE_ERROR_SYM
  ]
}

export interface SmsTransportSendOptions {
  smsStore?: SmsStore
  brandNewSmsIds?: boolean
  persistedAtMs?: number
}

/** Delivery adapter shared by legacy FCM and SIMP durable commands. */
export interface SmsTransport {
  sendEach(
    messages: FcmMessage[],
    deviceId?: string,
    options?: SmsTransportSendOptions,
  ): Promise<FcmSendResponse>;
  /**
   * True when the transport delivers `mms.send` commands. Legacy FCM `smsData`
   * carries no attachments (spec/fcm.md), so an MMS send to a transport
   * without it is rejected before anything is stored.
   */
  supportsMms?: boolean;
}
