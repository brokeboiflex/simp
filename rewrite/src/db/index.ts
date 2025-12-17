import { sql } from 'drizzle-orm'
import { drizzle } from 'drizzle-orm/postgres-js'
import postgres from 'postgres'
import * as schema from './schema'

const databaseUrl = process.env.DATABASE_URL
if (!databaseUrl) {
  throw new Error('Missing env var: DATABASE_URL')
}

const client = postgres(databaseUrl, {
  prepare: false,
})

export const db = drizzle(client, { schema })

export async function connectDb() {
  await db.execute(sql`select 1`)
}

