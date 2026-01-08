import { createHash, randomInt, timingSafeEqual } from 'crypto'

export const OTP_TTL_MS = 5 * 60 * 1000 // 5 minutes

export function generateOtp(): string {
  return randomInt(0, 1000000)
    .toString()
    .padStart(6, '0')
}

export function hashOtp(value: string): string {
  return createHash('sha256').update(value).digest('hex')
}

export function verifyOtpHash(storedHash: string | null, candidate: string): boolean {
  if (!storedHash) {
    return false
  }

  const candidateHash = hashOtp(candidate)
  const storedBuffer = Buffer.from(storedHash, 'hex')
  const candidateBuffer = Buffer.from(candidateHash, 'hex')

  if (storedBuffer.length !== candidateBuffer.length) {
    return false
  }

  return timingSafeEqual(storedBuffer, candidateBuffer)
}