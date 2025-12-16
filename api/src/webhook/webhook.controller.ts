import {
  Body,
  Param,
  Post,
  Patch,
  Controller,
  Get,
  UseGuards,
  Query,
} from '@nestjs/common'
import { WebhookService } from './webhook.service'
import { ApiTags } from '@nestjs/swagger'
import { CreateWebhookDto, UpdateWebhookDto } from './webhook.dto'
import { AuthGuard } from 'src/auth/guards/auth.guard'
import { RequireServerSecretGuard } from 'src/auth/guards/require-server-secret.guard'

@ApiTags('webhooks')
@Controller('webhooks')
@UseGuards(AuthGuard, RequireServerSecretGuard)
export class WebhookController {
  constructor(private readonly webhookService: WebhookService) {}

  @Get()
  async getWebhooks() {
    const data = await this.webhookService.findWebhooks()
    return { data }
  }
  @Get('notifications')
  async getWebhookNotifications(
    @Query('page') page?: number,
    @Query('limit') limit?: number,
    @Query('status') status?: string,
    @Query('eventType') eventType?: string,
    @Query('deviceId') deviceId?: string,
    @Query('start') start?: Date,
    @Query('end') end?: Date,
    @Query('webhookId') webhookId?: string,
  ) {
    const data = await this.webhookService.findWebhookNotifications({
      page,
      limit,
      eventType,
      status,
      start,
      end,
      deviceId,
      webhookId,
    })
    return { data }
  }
  @Get(':webhookId')
  async getWebhook(@Param('webhookId') webhookId: string) {
    const data = await this.webhookService.findOne({
      webhookId,
    })
    return { data }
  }

  @Post()
  async createWebhook(@Body() createWebhookDto: CreateWebhookDto) {
    const data = await this.webhookService.create({
      createWebhookDto,
    })
    return { data }
  }

  @Patch(':webhookId')
  async updateWebhook(
    @Param('webhookId') webhookId: string,
    @Body() updateWebhookDto: UpdateWebhookDto,
  ) {
    const data = await this.webhookService.update({
      webhookId,
      updateWebhookDto,
    })
    return { data }
  }
}
