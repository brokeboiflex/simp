import 'dotenv/config'
import bcrypt from 'bcryptjs'
import mongoose from 'mongoose'
import { v4 as uuidv4 } from 'uuid'
import { connectMongo } from '../mongo/connect'
import { ApiKeyModel } from '../models/ApiKey'

function getArg(name: string) {
  const idx = process.argv.indexOf(name)
  if (idx === -1) return undefined
  return process.argv[idx + 1]
}

async function main() {
  await connectMongo()

  const userArg = getArg('--user')
  const nameArg = getArg('--name')

  const userId = userArg ? new mongoose.Types.ObjectId(userArg) : new mongoose.Types.ObjectId()
  const apiKey = uuidv4()
  const hashedApiKey = await bcrypt.hash(apiKey, 10)

  const doc = await ApiKeyModel.create({
    apiKey: apiKey.substr(0, 17) + '*'.repeat(18),
    hashedApiKey,
    user: userId,
    name: nameArg || 'API Key',
  })

  // eslint-disable-next-line no-console
  console.log(JSON.stringify({ apiKey, apiKeyId: doc._id, userId }, null, 2))
}

main()
  .catch((error) => {
    // eslint-disable-next-line no-console
    console.error(error)
    process.exitCode = 1
  })
  .finally(async () => {
    await mongoose.disconnect().catch(() => {})
  })

