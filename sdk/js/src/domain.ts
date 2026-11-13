/**
 * Domain types — the shapes every backend SDK must produce from its storage.
 *
 * These are independent of any database, ORM, or HTTP framework.
 * Every backend SDK (Bun, Python, Go, ...) stores whatever it likes,
 * as long as a `Device`, `Sms`, etc. can be produced from it.
 *
 * ─────────────────────────────────────────────────────────────────────────
 * AUTHORITATIVE SOURCE OF TRUTH: /spec/data-model.md and /spec/schemas/
 * ─────────────────────────────────────────────────────────────────────────
 * The concrete types below are generated from the JSON Schemas in
 * /spec/schemas/. The generic `Paginated<T>` is added by hand because
 * JSON Schema cannot express generics. If the generated types disagree
 * with /spec/, the spec wins. Regenerate with `bun run gen:types`.
 */

// Pull generated types into local scope and re-export them. The local
// alias is required so the hand-written `Paginated<T>` below can use
// `PaginatedMeta` without re-importing.
import type {
  ApiError,
  Device,
  Media,
  MmsAttachment,
  MmsAttachmentInput,
  PaginatedMeta,
  PaginatedNotifications,
  PaginatedSms,
  ReceiveSmsInput,
  RegisterDeviceInput,
  RegisteredDevice,
  SendBulkSmsInput,
  SendSmsInput,
  SendSmsResult,
  Sms,
  SmsBatch,
  SmsBatchWithMessages,
  Stats,
  UpdateSmsStatusInput,
  WebhookNotification,
  WebhookSubscription,
} from "./domain.generated.js";

export type {
  ApiError,
  Device,
  Media,
  MmsAttachment,
  MmsAttachmentInput,
  PaginatedMeta,
  PaginatedNotifications,
  PaginatedSms,
  ReceiveSmsInput,
  RegisterDeviceInput,
  RegisteredDevice,
  SendBulkSmsInput,
  SendSmsInput,
  SendSmsResult,
  Sms,
  SmsBatch,
  SmsBatchWithMessages,
  Stats,
  UpdateSmsStatusInput,
  WebhookNotification,
  WebhookSubscription,
};

/**
 * Generic page envelope. JSON Schema cannot express this; the OpenAPI
 * spec uses concrete instantiations (PaginatedSms, PaginatedNotifications).
 * The generic exists for SDK internal use where a `Sms`-shaped item is
 * not known statically.
 */
export interface Paginated<T> {
  meta: PaginatedMeta;
  data: T[];
}
