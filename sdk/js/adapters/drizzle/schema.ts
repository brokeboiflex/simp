import {
  boolean,
  customType,
  index,
  integer,
  jsonb,
  pgTable,
  text,
  timestamp,
  uuid,
} from 'drizzle-orm/pg-core'

// postgres-js returns bytea as a Buffer, PGlite as a Uint8Array; both are Uint8Arrays.
const bytea = customType<{ data: Uint8Array; driverData: Uint8Array }>({
  dataType: () => 'bytea',
})

export const devices = pgTable('devices', {
  id: uuid('id').defaultRandom().primaryKey(),
  enabled: boolean('enabled').notNull().default(true),
  fcmToken: text('fcm_token'),
  apiKeyHash: text('api_key_hash'),
  brand: text('brand'),
  manufacturer: text('manufacturer'),
  model: text('model'),
  serial: text('serial'),
  buildId: text('build_id'),
  os: text('os'),
  osVersion: text('os_version'),
  appVersionName: text('app_version_name'),
  appVersionCode: integer('app_version_code'),
  simCardCount: integer('sim_card_count'),
  sentSmsCount: integer('sent_sms_count').notNull().default(0),
  receivedSmsCount: integer('received_sms_count').notNull().default(0),
  createdAt: timestamp('created_at', { withTimezone: true }).notNull().defaultNow(),
  updatedAt: timestamp('updated_at', { withTimezone: true }).notNull().defaultNow(),
}, (t) => ({
  apiKeyHashIdx: index('devices_api_key_hash_idx').on(t.apiKeyHash),
}))

export const smsBatches = pgTable('sms_batches', {
  id: uuid('id').defaultRandom().primaryKey(),
  deviceId: uuid('device_id').notNull().references(() => devices.id, { onDelete: 'cascade' }),
  message: text('message'),
  recipientCount: integer('recipient_count'),
  recipientPreview: text('recipient_preview'),
  status: text('status').notNull().default('pending'),
  error: text('error'),
  completedAt: timestamp('completed_at', { withTimezone: true }),
  successCount: integer('success_count').notNull().default(0),
  failureCount: integer('failure_count').notNull().default(0),
  createdAt: timestamp('created_at', { withTimezone: true }).notNull().defaultNow(),
  updatedAt: timestamp('updated_at', { withTimezone: true }).notNull().defaultNow(),
}, (t) => ({
  deviceIdx: index('sms_batches_device_id_idx').on(t.deviceId),
}))

export const sms = pgTable('sms', {
  id: uuid('id').defaultRandom().primaryKey(),
  deviceId: uuid('device_id').notNull().references(() => devices.id, { onDelete: 'cascade' }),
  smsBatchId: uuid('sms_batch_id').references(() => smsBatches.id, { onDelete: 'set null' }),
  message: text('message'),
  subject: text('subject'),
  attachments: jsonb('attachments'),
  type: text('type').notNull(),
  sender: text('sender'),
  recipient: text('recipient'),
  status: text('status').notNull().default('pending'),
  receivedAt: timestamp('received_at', { withTimezone: true }),
  requestedAt: timestamp('requested_at', { withTimezone: true }),
  sentAt: timestamp('sent_at', { withTimezone: true }),
  deliveredAt: timestamp('delivered_at', { withTimezone: true }),
  failedAt: timestamp('failed_at', { withTimezone: true }),
  errorCode: text('error_code'),
  errorMessage: text('error_message'),
  metadata: jsonb('metadata'),
  createdAt: timestamp('created_at', { withTimezone: true }).notNull().defaultNow(),
  updatedAt: timestamp('updated_at', { withTimezone: true }).notNull().defaultNow(),
}, (t) => ({
  deviceTypeCreatedIdx: index('sms_device_type_created_idx').on(t.deviceId, t.type, t.createdAt),
  deviceCreatedIdIdx: index('sms_device_created_id_idx').on(t.deviceId, t.createdAt, t.id),
  deviceTypeCreatedIdIdx: index('sms_device_type_created_id_idx').on(t.deviceId, t.type, t.createdAt, t.id),
  smsBatchIdx: index('sms_sms_batch_id_idx').on(t.smsBatchId),
}))

export const smsMedia = pgTable('sms_media', {
  id: uuid('id').defaultRandom().primaryKey(),
  deviceId: uuid('device_id').notNull().references(() => devices.id, { onDelete: 'cascade' }),
  contentType: text('content_type').notNull(),
  name: text('name'),
  size: integer('size').notNull(),
  data: bytea('data').notNull(),
  createdAt: timestamp('created_at', { withTimezone: true }).notNull().defaultNow(),
}, (t) => ({
  deviceIdx: index('sms_media_device_id_idx').on(t.deviceId),
}))

export const webhookSubscriptions = pgTable('webhook_subscriptions', {
  id: uuid('id').defaultRandom().primaryKey(),
  isActive: boolean('is_active').notNull().default(true),
  events: text('events').array().notNull(),
  deliveryUrl: text('delivery_url').notNull(),
  signingSecret: text('signing_secret').notNull(),
  successfulDeliveryCount: integer('successful_delivery_count').notNull().default(0),
  deliveryFailureCount: integer('delivery_failure_count').notNull().default(0),
  deliveryAttemptCount: integer('delivery_attempt_count').notNull().default(0),
  lastDeliveryAttemptAt: timestamp('last_delivery_attempt_at', { withTimezone: true }),
  lastDeliverySuccessAt: timestamp('last_delivery_success_at', { withTimezone: true }),
  lastDeliveryFailureAt: timestamp('last_delivery_failure_at', { withTimezone: true }),
  createdAt: timestamp('created_at', { withTimezone: true }).notNull().defaultNow(),
  updatedAt: timestamp('updated_at', { withTimezone: true }).notNull().defaultNow(),
})

export const webhookNotifications = pgTable('webhook_notifications', {
  id: uuid('id').defaultRandom().primaryKey(),
  webhookSubscriptionId: uuid('webhook_subscription_id').notNull().references(() => webhookSubscriptions.id, { onDelete: 'cascade' }),
  event: text('event').notNull(),
  payload: jsonb('payload').notNull(),
  smsId: uuid('sms_id').references(() => sms.id, { onDelete: 'set null' }),
  deliveredAt: timestamp('delivered_at', { withTimezone: true }),
  lastDeliveryAttemptAt: timestamp('last_delivery_attempt_at', { withTimezone: true }),
  nextDeliveryAttemptAt: timestamp('next_delivery_attempt_at', { withTimezone: true }),
  deliveryAttemptCount: integer('delivery_attempt_count').notNull().default(0),
  deliveryAttemptAbortedAt: timestamp('delivery_attempt_aborted_at', { withTimezone: true }),
  createdAt: timestamp('created_at', { withTimezone: true }).notNull().defaultNow(),
  updatedAt: timestamp('updated_at', { withTimezone: true }).notNull().defaultNow(),
}, (t) => ({
  nextAttemptIdx: index('webhook_notifications_next_attempt_idx').on(t.nextDeliveryAttemptAt),
  subscriptionIdx: index('webhook_notifications_subscription_idx').on(t.webhookSubscriptionId),
}))

// Command queues, idempotency, enrollments and device health (createStateStore).
export const simpState = pgTable('simp_state', {
  id: text('id').primaryKey(),
  data: jsonb('data').notNull(),
})

export const schema = { devices, smsBatches, sms, smsMedia, webhookSubscriptions, webhookNotifications, simpState }
