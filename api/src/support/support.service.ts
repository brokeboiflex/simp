import {
  Injectable,
  ConflictException,
  NotFoundException,
  HttpException,
  HttpStatus,
} from '@nestjs/common'
import { InjectModel } from '@nestjs/mongoose'
import { isValidObjectId, Model, Types } from 'mongoose'
import {
  SupportMessage,
  SupportMessageDocument,
} from './schemas/support-message.schema'
import { User, UserDocument } from '../users/schemas/user.schema'
import {
  CreateSupportMessageDto,
  SupportCategory,
} from './dto/create-support-message.dto'

@Injectable()
export class SupportService {
  constructor(
    @InjectModel(SupportMessage.name)
    private supportMessageModel: Model<SupportMessageDocument>,
    @InjectModel(User.name) private userModel: Model<UserDocument>,
  ) {}

  async createSupportMessage(
    createSupportMessageDto: CreateSupportMessageDto,
  ): Promise<{ message: string }> {
    const { turnstileToken, ...sanitizedDto } = createSupportMessageDto
    try {
      // Check rate limit: max 3 requests per 24 hours
      const twentyFourHoursAgo = new Date(Date.now() - 24 * 60 * 60 * 1000)
      const recentRequestsCount = await this.supportMessageModel.countDocuments({
        email: sanitizedDto.email,
        createdAt: { $gte: twentyFourHoursAgo },
      })

      if (recentRequestsCount >= 3) {
        throw new HttpException(
          'Too many support requests. Please try again later.',
          HttpStatus.TOO_MANY_REQUESTS,
        )
      }

      // Create and save the support message
      const createdMessage = new this.supportMessageModel(sanitizedDto)
      const savedMessage = await createdMessage.save()

      return { message: 'Support request submitted successfully' }
    } catch (error) {
      console.error('Error creating support message:', error)
      throw error
    }
  }

  // Method for account deletion requests
  async requestAccountDeletion(
    createSupportMessageDto: CreateSupportMessageDto,
  ): Promise<{ message: string }> {
    const { turnstileToken, ...sanitizedDto } = createSupportMessageDto
    try {
      // Check if user exists
      if (
        !sanitizedDto.user ||
        !isValidObjectId(sanitizedDto.user)
      ) {
        throw new NotFoundException('User not found')
      }

      const userId = new Types.ObjectId(sanitizedDto.user.toString())
      const user = await this.userModel.findById(userId)

      if (!user) {
        throw new NotFoundException('User not found')
      }

      // Check if user has already requested deletion
      const existingRequest = await this.supportMessageModel.findOne({
        user: userId,
        category: SupportCategory.ACCOUNT_DELETION,
      })

      if (existingRequest) {
        throw new ConflictException(
          'Account deletion has already been requested',
        )
      }

      // Create and save the support message
      const createdMessage = new this.supportMessageModel(
        sanitizedDto,
      )
      const savedMessage = await createdMessage.save()

      // Update user's account deletion requested timestamp
      await this.userModel.updateOne(
        { _id: userId },
        {
          accountDeletionRequestedAt: new Date(),
          accountDeletionReason: sanitizedDto.message || null,
        },
      )

      return { message: 'Account deletion request submitted successfully' }
    } catch (error) {
      console.error('Error requesting account deletion:', error)
      throw error
    }
  }
}
