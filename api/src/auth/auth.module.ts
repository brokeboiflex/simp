import { Module } from '@nestjs/common'
import { MongooseModule } from '@nestjs/mongoose'
import { AuthController } from './auth.controller'
import { AuthService } from './auth.service'
import { ApiKey, ApiKeySchema } from './schemas/api-key.schema'
import { AccessLog, AccessLogSchema } from './schemas/access-log.schema'
import { AuthGuard } from './guards/auth.guard'
import { RequireServerSecretGuard } from './guards/require-server-secret.guard'

@Module({
  imports: [
    MongooseModule.forFeature([
      {
        name: ApiKey.name,
        schema: ApiKeySchema,
      },
      {
        name: AccessLog.name,
        schema: AccessLogSchema,
      },
    ]),
  ],
  controllers: [AuthController],
  providers: [AuthService, AuthGuard, RequireServerSecretGuard, MongooseModule],
  exports: [AuthService, AuthGuard, RequireServerSecretGuard],
})
export class AuthModule {}
