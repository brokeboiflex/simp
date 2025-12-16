import {
  Body,
  Controller,
  Delete,
  Get,
  Param,
  Patch,
  Post,
  UseGuards,
} from '@nestjs/common'
import { ApiOperation, ApiTags } from '@nestjs/swagger'
import { AuthService } from './auth.service'
import { AuthGuard } from './guards/auth.guard'
import { RequireServerSecretGuard } from './guards/require-server-secret.guard'

@ApiTags('api-keys')
@Controller('auth')
export class AuthController {
  constructor(private authService: AuthService) {}

  @UseGuards(AuthGuard, RequireServerSecretGuard)
  @ApiOperation({ summary: 'Generate API key' })
  @Post('/api-keys')
  async generateApiKey(@Body() body: { name?: string }) {
    const { apiKey, message } = await this.authService.generateApiKey({
      name: body?.name,
    })
    return { data: apiKey, message }
  }

  @UseGuards(AuthGuard, RequireServerSecretGuard)
  @ApiOperation({ summary: 'List API keys (masked)' })
  @Get('/api-keys')
  async listApiKeys() {
    const data = await this.authService.getApiKeys()
    return { data }
  }

  @UseGuards(AuthGuard, RequireServerSecretGuard)
  @ApiOperation({ summary: 'Delete API key' })
  @Delete('/api-keys/:id')
  async deleteApiKey(@Param('id') apiKeyId: string) {
    await this.authService.deleteApiKey(apiKeyId)
    return { message: 'API Key Deleted' }
  }

  @UseGuards(AuthGuard, RequireServerSecretGuard)
  @ApiOperation({ summary: 'Revoke API key' })
  @Post('/api-keys/:id/revoke')
  async revokeApiKey(@Param('id') apiKeyId: string) {
    await this.authService.revokeApiKey(apiKeyId)
    return { message: 'API Key Revoked' }
  }

  @UseGuards(AuthGuard, RequireServerSecretGuard)
  @ApiOperation({ summary: 'Rename API key' })
  @Patch('/api-keys/:id/rename')
  async renameApiKey(
    @Param('id') apiKeyId: string,
    @Body() input: { name: string },
  ) {
    await this.authService.renameApiKey(apiKeyId, input.name)
    return { message: 'API Key Renamed' }
  }
}
