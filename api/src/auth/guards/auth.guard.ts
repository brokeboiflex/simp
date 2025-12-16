import {
  CanActivate,
  ExecutionContext,
  HttpException,
  HttpStatus,
  Injectable,
} from '@nestjs/common'
import { AuthService } from '../auth.service'
import * as bcrypt from 'bcryptjs'

@Injectable()
// Guard for authenticating requests by server secret and/or API key
export class AuthGuard implements CanActivate {
  constructor(private authService: AuthService) {}

  async canActivate(context: ExecutionContext): Promise<boolean> {
    const request = context.switchToHttp().getRequest()

    const serverSecret = process.env.SERVER_SECRET
    const serverSecretHeader = request.headers['x-server-secret']
    if (
      serverSecret &&
      typeof serverSecretHeader === 'string' &&
      serverSecretHeader === serverSecret
    ) {
      request.isServer = true
      this.authService.trackAccessLog({ request })
      return true
    }

    const apiKeyString = request.headers['x-api-key'] || request.query.apiKey

    if (serverSecret && apiKeyString === serverSecret) {
      request.isServer = true
      this.authService.trackAccessLog({ request })
      return true
    }

    if (typeof apiKeyString === 'string' && apiKeyString.length > 0) {
      const regex = new RegExp(`^${apiKeyString.substr(0, 17)}`, 'g')
      const apiKey = await this.authService.findApiKey({
        apiKey: { $regex: regex },
        $or: [{ revokedAt: null }, { revokedAt: { $exists: false } }],
      })

      if (apiKey && bcrypt.compareSync(apiKeyString, apiKey.hashedApiKey)) {
        request.apiKey = apiKey
        this.authService.trackAccessLog({ request })
        return true
      }
    }

    throw new HttpException({ error: 'Unauthorized' }, HttpStatus.UNAUTHORIZED)
  }
}
