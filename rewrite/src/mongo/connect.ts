import mongoose from 'mongoose'

export async function connectMongo() {
  const mongoUri = process.env.MONGO_URI || process.env.MONGODB_URI
  if (!mongoUri) {
    throw new Error('Missing env var: MONGO_URI')
  }

  mongoose.set('strictQuery', true)
  await mongoose.connect(mongoUri)
}

