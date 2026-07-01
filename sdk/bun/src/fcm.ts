import jwt from 'jsonwebtoken'

const TOKEN_URL = 'https://oauth2.googleapis.com/token'
const FCM_SCOPE = 'https://www.googleapis.com/auth/firebase.messaging'

export interface FcmConfig {
  projectId: string
  clientEmail: string
  /** Private key with `\n` newlines (escape them as `\\n` in env vars). */
  privateKey: string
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
  private cachedToken: { accessToken: string; expiresAt: number } | null = null

  constructor(private readonly config: FcmConfig) {}

  private normalizePrivateKey(): string {
    return this.config.privateKey.includes('\\n')
      ? this.config.privateKey.replace(/\\n/g, '\n')
      : this.config.privateKey
  }

  private async getAccessToken(): Promise<string> {
    if (this.cachedToken && this.cachedToken.expiresAt > Date.now() + 60_000) {
      return this.cachedToken.accessToken
    }

    const now = Math.floor(Date.now() / 1000)
    const assertion = jwt.sign(
      {
        iss: this.config.clientEmail,
        scope: FCM_SCOPE,
        aud: TOKEN_URL,
        iat: now,
        exp: now + 3600,
      },
      this.normalizePrivateKey(),
      { algorithm: 'RS256' },
    )

    const body = new URLSearchParams({
      grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
      assertion,
    })

    const res = await fetch(TOKEN_URL, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: body.toString(),
    })

    if (!res.ok) {
      const text = await res.text()
      throw new Error(`Failed to get FCM access token: ${res.status} ${text}`)
    }

    const json = (await res.json()) as { access_token: string; expires_in: number }
    this.cachedToken = {
      accessToken: json.access_token,
      expiresAt: Date.now() + json.expires_in * 1000,
    }
    return this.cachedToken.accessToken
  }

  private async sendOne(message: FcmMessage, accessToken: string) {
    const res = await fetch(
      `https://fcm.googleapis.com/v1/projects/${this.config.projectId}/messages:send`,
      {
        method: 'POST',
        headers: {
          Authorization: `Bearer ${accessToken}`,
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({ message }),
      },
    )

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
    const accessToken = await this.getAccessToken()
    const responses = await Promise.all(messages.map((m) => this.sendOne(m, accessToken)))
    const successCount = responses.filter((r) => r.success).length
    return {
      successCount,
      failureCount: responses.length - successCount,
      responses,
    }
  }
}
