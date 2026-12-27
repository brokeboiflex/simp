-- Anytech Sender — Postgres schema
-- Apply with: psql $DATABASE_URL -f schema.sql

create extension if not exists "pgcrypto";

create table if not exists devices (
  id uuid primary key default gen_random_uuid(),
  enabled boolean not null default true,
  fcm_token text,
  api_key_hash text,
  brand text,
  manufacturer text,
  model text,
  serial text,
  build_id text,
  os text,
  os_version text,
  app_version_name text,
  app_version_code integer,
  sim_card_count integer,
  sent_sms_count integer not null default 0,
  received_sms_count integer not null default 0,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create index if not exists devices_api_key_hash_idx on devices (api_key_hash);

create table if not exists sms_batches (
  id uuid primary key default gen_random_uuid(),
  device_id uuid not null references devices(id) on delete cascade,
  message text,
  recipient_count integer,
  recipient_preview text,
  status text not null default 'pending',
  error text,
  completed_at timestamptz,
  success_count integer not null default 0,
  failure_count integer not null default 0,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create index if not exists sms_batches_device_id_idx on sms_batches (device_id);

create table if not exists sms (
  id uuid primary key default gen_random_uuid(),
  device_id uuid not null references devices(id) on delete cascade,
  sms_batch_id uuid references sms_batches(id) on delete set null,
  message text,
  subject text,
  attachments jsonb,
  type text not null,
  sender text,
  recipient text,
  status text not null default 'pending',
  received_at timestamptz,
  requested_at timestamptz,
  sent_at timestamptz,
  delivered_at timestamptz,
  failed_at timestamptz,
  error_code text,
  error_message text,
  metadata jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create index if not exists sms_device_type_created_idx
  on sms (device_id, type, created_at desc);

create index if not exists sms_device_created_id_idx
  on sms (device_id, created_at desc, id desc);

create index if not exists sms_device_type_created_id_idx
  on sms (device_id, type, created_at desc, id desc);

create index if not exists sms_sms_batch_id_idx
  on sms (sms_batch_id);

create index if not exists sms_device_pending_sent_idx
  on sms (device_id, created_at asc)
  where type = 'SENT' and status = 'pending';

create index if not exists sms_device_received_at_idx
  on sms (device_id, received_at desc)
  where type = 'RECEIVED';

-- MMS. Re-applying this file upgrades a database created before MMS.
alter table sms add column if not exists subject text;
alter table sms add column if not exists attachments jsonb;

-- One stored MMS attachment; written once, never updated.
create table if not exists sms_media (
  id uuid primary key default gen_random_uuid(),
  device_id uuid not null references devices(id) on delete cascade,
  content_type text not null,
  name text,
  size integer not null,
  data bytea not null,
  created_at timestamptz not null default now()
);

create index if not exists sms_media_device_id_idx on sms_media (device_id);

create table if not exists webhook_subscriptions (
  id uuid primary key default gen_random_uuid(),
  is_active boolean not null default true,
  events text[] not null,
  delivery_url text not null,
  signing_secret text not null,
  successful_delivery_count integer not null default 0,
  delivery_failure_count integer not null default 0,
  delivery_attempt_count integer not null default 0,
  last_delivery_attempt_at timestamptz,
  last_delivery_success_at timestamptz,
  last_delivery_failure_at timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create table if not exists webhook_notifications (
  id uuid primary key default gen_random_uuid(),
  webhook_subscription_id uuid not null references webhook_subscriptions(id) on delete cascade,
  event text not null,
  payload jsonb not null,
  sms_id uuid references sms(id) on delete set null,
  delivered_at timestamptz,
  last_delivery_attempt_at timestamptz,
  next_delivery_attempt_at timestamptz,
  delivery_attempt_count integer not null default 0,
  delivery_attempt_aborted_at timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create index if not exists webhook_notifications_next_attempt_idx
  on webhook_notifications (next_delivery_attempt_at);
create index if not exists webhook_notifications_subscription_idx
  on webhook_notifications (webhook_subscription_id);

-- SIMP Phase 0 control state. Safe to apply to an existing Sender database.
CREATE TABLE IF NOT EXISTS simp_state (
  id text PRIMARY KEY,
  data jsonb NOT NULL DEFAULT '{}'::jsonb
);
