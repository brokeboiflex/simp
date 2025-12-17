-- Supabase / Postgres schema for the Express rewrite (Drizzle runtime expects these tables)

create extension if not exists "pgcrypto";

create table if not exists devices (
  id uuid primary key default gen_random_uuid(),
  user_id text,
  enabled boolean not null default false,
  fcm_token text,
  brand text,
  manufacturer text,
  model text,
  serial text,
  build_id text,
  os text,
  os_version text,
  app_version_name text,
  app_version_code integer,
  sent_sms_count integer not null default 0,
  received_sms_count integer not null default 0,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create table if not exists sms_batches (
  id uuid primary key default gen_random_uuid(),
  device_id uuid references devices(id),
  message text,
  encrypted boolean not null default false,
  encrypted_message text,
  recipient_count integer,
  recipient_preview text,
  success_count integer not null default 0,
  failure_count integer not null default 0,
  status text not null default 'pending',
  error text,
  completed_at timestamptz,
  metadata jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create table if not exists sms (
  id uuid primary key default gen_random_uuid(),
  device_id uuid not null references devices(id),
  sms_batch_id uuid references sms_batches(id),
  message text,
  encrypted boolean not null default false,
  encrypted_message text,
  type text not null,
  sender text,
  received_at timestamptz,
  recipient text,
  requested_at timestamptz,
  sent_at timestamptz,
  delivered_at timestamptz,
  failed_at timestamptz,
  error_code text,
  error_message text,
  status text not null default 'pending',
  metadata jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create index if not exists sms_device_type_received_at_idx on sms (device_id, type, received_at desc);

create table if not exists webhook_subscriptions (
  id uuid primary key default gen_random_uuid(),
  user_id text,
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

create index if not exists webhook_subscriptions_user_id_idx on webhook_subscriptions (user_id);

create table if not exists webhook_notifications (
  id uuid primary key default gen_random_uuid(),
  webhook_subscription_id uuid not null references webhook_subscriptions(id),
  event text not null,
  payload jsonb not null,
  sms_id uuid references sms(id),
  delivered_at timestamptz,
  last_delivery_attempt_at timestamptz,
  next_delivery_attempt_at timestamptz,
  delivery_attempt_count integer not null default 0,
  delivery_attempt_aborted_at timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create index if not exists webhook_notifications_next_attempt_idx on webhook_notifications (next_delivery_attempt_at);
create index if not exists webhook_notifications_subscription_idx on webhook_notifications (webhook_subscription_id);
create index if not exists webhook_notifications_event_idx on webhook_notifications (event);

