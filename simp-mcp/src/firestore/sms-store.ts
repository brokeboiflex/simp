/**
 * Firestore implementation of `SmsStore` from
 * `sdk/js/src/abstractions.ts`.
 *
 * Collection layout:
 *   - `sms_batches/{batchId}` — one document per logical batch.
 *   - `sms/{smsId}`           — one document per individual message.
 *   - `sms_media/{mediaId}`   — MMS attachment metadata; its bytes live in
 *     `sms_media/{mediaId}/chunks/{0..chunkCount-1}`, at most 512 KiB each,
 *     because a document is limited to 1 MiB and media can reach 5 MiB.
 *
 * Required composite indexes (see firestore.indexes.json):
 *   - sms: (deviceId ASC, createdAt DESC)            — `listByDevice` w/o type filter
 *   - sms: (deviceId ASC, type ASC, createdAt DESC)   — `listByDevice` with type filter
 *   - sms: (smsBatchId ASC, createdAt ASC)            — `listForBatch`
 */

import { type Firestore, FieldValue, Timestamp } from "firebase-admin/firestore";
import {
  badRequest,
  canonicalId,
  computeSmsBatchRollup,
  HttpError,
  isUuid,
  notFound,
  type ListSmsOptions,
  type MmsAttachment,
  type NewMedia,
  type NewSms,
  type NewSmsBatch,
  type Paginated,
  type ReceiveInboundSmsInput,
  type ReceiveInboundSmsResult,
  type Sms,
  type SmsBatch,
  type SmsBatchUpdate,
  type SmsStore,
  type SmsUpdate,
  type StalePendingSmsCursor,
  type StoredMedia,
  type TransitionSmsStatusInput,
  type TransitionSmsStatusResult,
  type WebhookStore,
} from "@brokeboiflex/simp";
import { createHash, randomUUID } from "node:crypto";
import { sanitizeFirestoreValue, stripUndefined, toDate } from "./conversions";
import { isNativeFirestoreWebhookStore } from "./webhook-store";

const DEVICES = "devices";
const BATCHES = "sms_batches";
const MESSAGES = "sms";
const MEDIA = "sms_media";
const CHUNKS = "chunks";
const SUBS = "webhook_subscriptions";
const NOTIFS = "webhook_notifications";
const CHUNK_BYTES = 512 * 1024;
const STATUS_RANK: Record<string, number> = {
  pending: 0,
  sent: 1,
  delivered: 2,
  failed: 2,
};
const TERMINAL_STATUSES = new Set(["delivered", "failed"]);

function fromBatchDoc(id: string, data: Record<string, unknown>): SmsBatch {
  return {
    id,
    deviceId: String(data.deviceId),
    message: (data.message as string | null) ?? null,
    recipientCount:
      data.recipientCount === null || data.recipientCount === undefined
        ? null
        : Number(data.recipientCount),
    recipientPreview: (data.recipientPreview as string | null) ?? null,
    status: String(data.status ?? "pending"),
    error: (data.error as string | null) ?? null,
    completedAt: toDate(data.completedAt),
    successCount: Number(data.successCount ?? 0),
    failureCount: Number(data.failureCount ?? 0),
    createdAt: toDate(data.createdAt) ?? new Date(),
    updatedAt: toDate(data.updatedAt) ?? new Date(),
  } as SmsBatch;
}

function encodeSmsMetadata(
  metadata: Record<string, unknown> | null | undefined,
): string | null {
  if (metadata === null || metadata === undefined) return null;
  return JSON.stringify(sanitizeFirestoreValue(metadata));
}

function decodeSmsMetadata(
  data: Record<string, unknown>,
): Record<string, unknown> | null {
  if (typeof data.metadataJson === "string") {
    const parsed = JSON.parse(data.metadataJson);
    return parsed !== null &&
      typeof parsed === "object" &&
      !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : null;
  }
  if (
    data.metadata !== null &&
    data.metadata !== undefined &&
    typeof data.metadata === "object" &&
    !Array.isArray(data.metadata)
  ) {
    return sanitizeFirestoreValue(data.metadata) as Record<string, unknown>;
  }
  return null;
}

function fromSmsDoc(id: string, data: Record<string, unknown>): Sms {
  return {
    id,
    deviceId: String(data.deviceId),
    smsBatchId: (data.smsBatchId as string | null) ?? null,
    message: (data.message as string | null) ?? null,
    subject: (data.subject as string | null) ?? null,
    attachments: (data.attachments as MmsAttachment[] | null) ?? null,
    type: data.type === "RECEIVED" ? "RECEIVED" : "SENT",
    sender: (data.sender as string | null) ?? null,
    recipient: (data.recipient as string | null) ?? null,
    status: String(data.status ?? "pending"),
    receivedAt: toDate(data.receivedAt),
    requestedAt: toDate(data.requestedAt),
    sentAt: toDate(data.sentAt),
    deliveredAt: toDate(data.deliveredAt),
    failedAt: toDate(data.failedAt),
    errorCode: (data.errorCode as string | null) ?? null,
    errorMessage: (data.errorMessage as string | null) ?? null,
    metadata: decodeSmsMetadata(data),
    createdAt: toDate(data.createdAt) ?? new Date(),
    updatedAt: toDate(data.updatedAt) ?? new Date(),
  } as Sms;
}

function attachmentsSig(
  attachments: ReadonlyArray<MmsAttachment> | null | undefined,
): string {
  if (!attachments || attachments.length === 0) return "[]";
  return JSON.stringify(
    attachments.map((a) => ({
      contentType: a.contentType,
      name: a.name ?? null,
      size: a.size,
    })),
  );
}

function computeInboundDedupeHash(
  deviceId: string,
  sender: string,
  receivedAtMs: number,
  message: string,
  subject: string | null | undefined,
  attachments: ReadonlyArray<MmsAttachment> | null | undefined,
): string {
  return createHash("sha256")
    .update(
      JSON.stringify([
        canonicalId(deviceId),
        sender,
        receivedAtMs,
        message,
        subject ?? "",
        attachmentsSig(attachments),
      ]),
    )
    .digest("hex");
}

export function createSmsStore(firestore: Firestore): SmsStore {
  const devCol = firestore.collection(DEVICES);
  const batchCol = firestore.collection(BATCHES);
  const msgCol = firestore.collection(MESSAGES);
  const mediaCol = firestore.collection(MEDIA);
  const subCol = firestore.collection(SUBS);
  const notifCol = firestore.collection(NOTIFS);

  return {
    canEnqueueWebhooksWith(webhooks: WebhookStore): boolean {
      return isNativeFirestoreWebhookStore(webhooks, firestore);
    },
    // ── batches ────────────────────────────────────────────────────────
    async createBatch(input: NewSmsBatch): Promise<SmsBatch> {
      const id = randomUUID();
      const now = Timestamp.now();
      const doc = {
        deviceId: input.deviceId,
        message: input.message ?? null,
        recipientCount: input.recipientCount ?? null,
        recipientPreview: input.recipientPreview ?? null,
        status: input.status ?? "pending",
        error: null,
        completedAt: null,
        successCount: 0,
        failureCount: 0,
        createdAt: now,
        updatedAt: now,
      };
      await batchCol.doc(id).set(doc);
      return fromBatchDoc(id, doc);
    },

    async getBatchById(id: string): Promise<SmsBatch | null> {
      const snap = await batchCol.doc(id).get();
      return snap.exists ? fromBatchDoc(snap.id, snap.data() ?? {}) : null;
    },

    async updateBatch(
      id: string,
      input: SmsBatchUpdate,
    ): Promise<SmsBatch | null> {
      const ref = batchCol.doc(id);
      return firestore.runTransaction(async (tx) => {
        const snap = await tx.get(ref);
        if (!snap.exists) return null;
        const current = snap.data() ?? {};
        const patch = stripUndefined({
          ...input,
          updatedAt: Timestamp.now(),
        });
        tx.update(ref, patch);
        return fromBatchDoc(snap.id, { ...current, ...patch });
      });
    },

    // ── messages ───────────────────────────────────────────────────────
    async create(input: NewSms): Promise<Sms> {
      const id = input.id ? canonicalId(input.id) : randomUUID();
      const now = Timestamp.now();
      const doc = {
        deviceId: input.deviceId,
        smsBatchId: input.smsBatchId ?? null,
        message: input.message ?? null,
        subject: input.subject ?? null,
        attachments: input.attachments ?? null,
        type: input.type,
        sender: input.sender ?? null,
        recipient: input.recipient ?? null,
        status:
          input.status ?? (input.type === "RECEIVED" ? "received" : "pending"),
        receivedAt: input.receivedAt ?? null,
        requestedAt: input.requestedAt ?? null,
        sentAt: null,
        deliveredAt: null,
        failedAt: null,
        errorCode: null,
        errorMessage: null,
        metadata: null,
        metadataJson: encodeSmsMetadata(input.metadata),
        ...(input.type === "RECEIVED" &&
        typeof input.sender === "string" &&
        input.receivedAt instanceof Date
          ? {
              inboundDedupeHash: computeInboundDedupeHash(
                input.deviceId,
                input.sender,
                input.receivedAt.getTime(),
                input.message ?? "",
                input.subject,
                input.attachments,
              ),
            }
          : {}),
        createdAt: now,
        updatedAt: now,
      };
      await msgCol.doc(id).set(doc);
      return fromSmsDoc(id, doc);
    },

    async receiveInbound(
      input: ReceiveInboundSmsInput,
    ): Promise<ReceiveInboundSmsResult> {
      const targetDeviceId = canonicalId(input.deviceId);
      const targetId = canonicalId(input.id);
      const devRef = devCol.doc(targetDeviceId);
      const smsRef = msgCol.doc(targetId);

      return firestore.runTransaction(async (tx) => {
        // Firestore transactions require all reads strictly before any writes.
        const [devSnap, byIdSnap] = await Promise.all([
          tx.get(devRef),
          tx.get(smsRef),
        ]);
        if (!devSnap.exists) throw notFound("Device not found");
        if (byIdSnap.exists) {
          const existing = fromSmsDoc(byIdSnap.id, byIdSnap.data() ?? {});
          if (
            canonicalId(existing.deviceId) !== targetDeviceId ||
            existing.type !== "RECEIVED"
          ) {
            throw new HttpError(409, "smsId already exists");
          }
          return {
            sms: existing,
            created: false,
            webhooksEnqueued: Boolean(input.atomicWebhookEvent),
          };
        }

        const receivedAtTs = Timestamp.fromDate(input.receivedAt);
        const inboundDedupeHash = computeInboundDedupeHash(
          targetDeviceId,
          input.sender,
          input.receivedAt.getTime(),
          input.message,
          input.subject,
          input.attachments,
        );
        if (!input.explicitSmsId && input.deduplicateByTimestamp) {
          const wantSig = attachmentsSig(input.attachments);
          const wantMs = input.receivedAt.getTime();
          const wantSubject = input.subject ?? "";
          const matchCandidateDocs = (
            docs: ReadonlyArray<FirebaseFirestore.QueryDocumentSnapshot>,
          ) =>
            docs
              .map((d) => fromSmsDoc(d.id, d.data() ?? {}))
              .filter(
                (m) =>
                  canonicalId(m.deviceId) === targetDeviceId &&
                  m.type === "RECEIVED" &&
                  m.sender === input.sender &&
                  m.receivedAt !== null &&
                  m.receivedAt !== undefined &&
                  m.receivedAt.getTime() === wantMs &&
                  (m.message ?? "") === input.message &&
                  (m.subject ?? "") === wantSubject &&
                  attachmentsSig(m.attachments) === wantSig,
              )
              .sort(
                (a, b) =>
                  a.createdAt.getTime() - b.createdAt.getTime() ||
                  a.id.localeCompare(b.id),
              )[0];

          const byHashSnap = await tx.get(
            msgCol.where("inboundDedupeHash", "==", inboundDedupeHash).limit(5),
          );
          let matched = matchCandidateDocs(byHashSnap.docs);
          if (!matched && byHashSnap.empty) {
            const legacySnap = await tx.get(
              msgCol
                .where("deviceId", "==", targetDeviceId)
                .where("type", "==", "RECEIVED")
                .where("sender", "==", input.sender)
                .where("receivedAt", "==", receivedAtTs)
                .limit(100),
            );
            matched = matchCandidateDocs(legacySnap.docs);
          }
          if (matched) {
            return {
              sms: matched,
              created: false,
              webhooksEnqueued: Boolean(input.atomicWebhookEvent),
            };
          }
        }

        let subsSnap: FirebaseFirestore.QuerySnapshot | undefined;
        if (input.atomicWebhookEvent) {
          subsSnap = await tx.get(
            subCol
              .where("isActive", "==", true)
              .where("events", "array-contains", input.atomicWebhookEvent),
          );
        }

        const nowTs = Timestamp.now();
        const nowDate = nowTs.toDate();
        const doc = {
          deviceId: targetDeviceId,
          smsBatchId: null,
          message: input.message,
          subject: input.subject ?? null,
          attachments: input.attachments ?? null,
          type: "RECEIVED",
          sender: input.sender,
          recipient: null,
          status: "received",
          receivedAt: receivedAtTs,
          inboundDedupeHash,
          requestedAt: null,
          sentAt: null,
          deliveredAt: null,
          failedAt: null,
          errorCode: null,
          errorMessage: null,
          metadata: null,
          createdAt: nowTs,
          updatedAt: nowTs,
        };
        tx.set(smsRef, doc);
        tx.update(devRef, {
          receivedSmsCount: FieldValue.increment(1),
          updatedAt: nowDate,
        });

        let webhooksEnqueued = false;
        if (input.atomicWebhookEvent) {
          const payloadJson = JSON.stringify({
            event: input.atomicWebhookEvent,
            smsId: targetId,
          });
          for (const subDoc of subsSnap?.docs ?? []) {
            tx.set(notifCol.doc(randomUUID()), {
              webhookSubscriptionId: subDoc.id,
              event: input.atomicWebhookEvent,
              payloadJson,
              smsId: targetId,
              deliveredAt: null,
              lastDeliveryAttemptAt: null,
              nextDeliveryAttemptAt: nowTs,
              deliveryAttemptCount: 0,
              deliveryAttemptAbortedAt: null,
              createdAt: nowTs,
              updatedAt: nowTs,
            });
          }
          webhooksEnqueued = true;
        }

        return {
          sms: fromSmsDoc(targetId, doc),
          created: true,
          webhooksEnqueued,
        };
      });
    },

    async createBatchWithMessages(
      batchInput: NewSmsBatch,
      messageInputs: NewSms[],
    ): Promise<{ batch: SmsBatch; messages: Sms[] }> {
      const batchId = randomUUID();
      const now = Timestamp.now();
      const batchDoc = {
        deviceId: batchInput.deviceId,
        message: batchInput.message ?? null,
        recipientCount: batchInput.recipientCount ?? null,
        recipientPreview: batchInput.recipientPreview ?? null,
        status: batchInput.status ?? "pending",
        error: null,
        completedAt: null,
        successCount: 0,
        failureCount: 0,
        createdAt: now,
        updatedAt: now,
      };

      const writes: Array<{
        ref: FirebaseFirestore.DocumentReference;
        doc: Record<string, unknown>;
      }> = [{ ref: batchCol.doc(batchId), doc: batchDoc }];
      const messages: Sms[] = [];

      for (const input of messageInputs) {
        const id = input.id ? canonicalId(input.id) : randomUUID();
        const doc = {
          deviceId: input.deviceId,
          smsBatchId: input.smsBatchId ?? batchId,
          message: input.message ?? null,
          subject: input.subject ?? null,
          attachments: input.attachments ?? null,
          type: input.type,
          sender: input.sender ?? null,
          recipient: input.recipient ?? null,
          status:
            input.status ??
            (input.type === "RECEIVED" ? "received" : "pending"),
          receivedAt: input.receivedAt ?? null,
          requestedAt: input.requestedAt ?? null,
          sentAt: null,
          deliveredAt: null,
          failedAt: null,
          errorCode: null,
          errorMessage: null,
          metadata: null,
          metadataJson: encodeSmsMetadata(input.metadata),
          createdAt: now,
          updatedAt: now,
        };
        writes.push({ ref: msgCol.doc(id), doc });
        messages.push(fromSmsDoc(id, doc));
      }

      // Firestore WriteBatch allows up to 500 writes (1 batch doc + up to 499 sms docs in one batch).
      const MAX_BATCH_WRITES = 500;
      for (let offset = 0; offset < writes.length; offset += MAX_BATCH_WRITES) {
        const wb = firestore.batch();
        for (const op of writes.slice(offset, offset + MAX_BATCH_WRITES)) {
          wb.set(op.ref, op.doc);
        }
        await wb.commit();
      }

      return {
        batch: fromBatchDoc(batchId, batchDoc),
        messages,
      };
    },

    async getById(id: string): Promise<Sms | null> {
      const snap = await msgCol.doc(id).get();
      return snap.exists ? fromSmsDoc(snap.id, snap.data() ?? {}) : null;
    },

    async update(id: string, input: SmsUpdate): Promise<Sms | null> {
      const ref = msgCol.doc(id);
      return firestore.runTransaction(async (tx) => {
        const snap = await tx.get(ref);
        if (!snap.exists) return null;
        const current = snap.data() ?? {};
        const rawInput: Record<string, unknown> = { ...input };
        if ("metadata" in rawInput && rawInput.metadata !== undefined) {
          rawInput.metadataJson = encodeSmsMetadata(
            rawInput.metadata as Record<string, unknown> | null,
          );
          rawInput.metadata = null;
        }
        const patch = stripUndefined({ ...rawInput, updatedAt: Timestamp.now() });
        tx.update(ref, patch);
        return fromSmsDoc(snap.id, { ...current, ...patch });
      });
    },

    async transitionStatus(
      input: TransitionSmsStatusInput,
    ): Promise<TransitionSmsStatusResult> {
      const smsRef = msgCol.doc(input.smsId);
      return firestore.runTransaction(async (tx) => {
        const smsSnap = await tx.get(smsRef);
        if (!smsSnap.exists) throw notFound("SMS not found");
        const rawSms = smsSnap.data() ?? {};
        const existing = fromSmsDoc(smsSnap.id, rawSms);
        if (canonicalId(existing.deviceId) !== input.deviceId) {
          throw new HttpError(403, "SMS does not belong to this device");
        }

        const existingBatchId = existing.smsBatchId
          ? canonicalId(existing.smsBatchId)
          : null;
        let reqBatchSnap: FirebaseFirestore.DocumentSnapshot | undefined;
        if (input.requestedBatchId !== null) {
          reqBatchSnap = await tx.get(batchCol.doc(input.requestedBatchId));
          if (reqBatchSnap.exists) {
            const reqBatch = fromBatchDoc(
              reqBatchSnap.id,
              reqBatchSnap.data() ?? {},
            );
            if (canonicalId(reqBatch.deviceId) !== input.deviceId) {
              throw new HttpError(
                403,
                "SMS batch does not belong to this device",
              );
            }
          }
        }

        if (
          existing.type === "RECEIVED" ||
          (existing.status ?? "").toLowerCase() === "received"
        ) {
          throw badRequest("Cannot update status of a received SMS");
        }
        if (
          input.requestedBatchId !== null &&
          (!existingBatchId || existingBatchId !== input.requestedBatchId)
        ) {
          throw badRequest("smsBatchId does not match SMS batch");
        }

        const batchId = input.requestedBatchId ?? existingBatchId;
        const current = (existing.status ?? "").toLowerCase();
        const rank = (status: string) => STATUS_RANK[status] ?? 0;
        const nowTs = Timestamp.now();
        const nowDate = nowTs.toDate();

        if (
          (input.onlyFromPending && current !== "pending") ||
          rank(input.status) <= rank(current) ||
          TERMINAL_STATUSES.has(current)
        ) {
          if (
            input.status === "sent" &&
            input.sentAt !== undefined &&
            !existing.sentAt
          ) {
            const fillPatch = { sentAt: input.sentAt, updatedAt: nowTs };
            tx.update(smsRef, fillPatch);
            return {
              sms: fromSmsDoc(smsSnap.id, { ...rawSms, ...fillPatch }),
              transitioned: false,
            };
          }
          return { sms: existing, transitioned: false };
        }

        // Firestore transactions require all reads before any writes.
        let batchSnap: FirebaseFirestore.DocumentSnapshot | undefined;
        let siblingsSnap: FirebaseFirestore.QuerySnapshot | undefined;
        if (batchId) {
          batchSnap =
            input.requestedBatchId === batchId && reqBatchSnap
              ? reqBatchSnap
              : await tx.get(batchCol.doc(batchId));
          siblingsSnap = await tx.get(
            msgCol.where("smsBatchId", "==", batchId),
          );
        }
        let subsSnap: FirebaseFirestore.QuerySnapshot | undefined;
        if (input.atomicWebhookEvent) {
          subsSnap = await tx.get(
            subCol
              .where("isActive", "==", true)
              .where("events", "array-contains", input.atomicWebhookEvent),
          );
        }

        const smsPatch = stripUndefined({ ...input.patch, updatedAt: nowTs });
        const updatedSms = fromSmsDoc(smsSnap.id, { ...rawSms, ...smsPatch });
        tx.update(smsRef, smsPatch);

        if (batchId && batchSnap?.exists && siblingsSnap) {
          const existingBatch = fromBatchDoc(
            batchSnap.id,
            batchSnap.data() ?? {},
          );
          const siblings = siblingsSnap.docs.map((d) =>
            d.id === smsSnap.id ? updatedSms : fromSmsDoc(d.id, d.data() ?? {}),
          );
          if (!siblings.some((s) => s.id === smsSnap.id)) {
            siblings.push(updatedSms);
          }
          const rollup = computeSmsBatchRollup(
            siblings,
            existingBatch.completedAt,
            nowDate,
          );
          if (rollup) {
            tx.update(
              batchCol.doc(batchId),
              stripUndefined({ ...rollup, updatedAt: nowTs }),
            );
          }
        }

        let webhooksEnqueued = false;
        if (input.atomicWebhookEvent) {
          const canonicalSmsId = canonicalId(updatedSms.id);
          const payloadJson = JSON.stringify({
            event: input.atomicWebhookEvent,
            smsId: canonicalSmsId,
          });
          for (const subDoc of subsSnap?.docs ?? []) {
            tx.set(notifCol.doc(randomUUID()), {
              webhookSubscriptionId: subDoc.id,
              event: input.atomicWebhookEvent,
              payloadJson,
              smsId: canonicalSmsId,
              deliveredAt: null,
              lastDeliveryAttemptAt: null,
              nextDeliveryAttemptAt: nowTs,
              deliveryAttemptCount: 0,
              deliveryAttemptAbortedAt: null,
              createdAt: nowTs,
              updatedAt: nowTs,
            });
          }
          webhooksEnqueued = true;
        }

        return { sms: updatedSms, transitioned: true, webhooksEnqueued };
      });
    },

    async listByDevice(
      deviceId: string,
      opts: ListSmsOptions = {},
    ): Promise<Paginated<Sms>> {
      const page = Math.max(1, opts.page ?? 1);
      const limit = Math.min(200, Math.max(1, opts.limit ?? 50));

      // Build the base query.
      let query = msgCol.where("deviceId", "==", deviceId);
      if (opts.type === "sent") {
        query = query.where("type", "==", "SENT");
      } else if (opts.type === "received") {
        query = query.where("type", "==", "RECEIVED");
      }

      // Total via aggregation. Counts ignore orderBy/limit, so we run it
      // on the same filter without pagination.
      const countSnap = await query.count().get();
      const total = countSnap.data().count;
      const totalPages = total === 0 ? 0 : Math.ceil(total / limit);
      const offset = (page - 1) * limit;
      if (total === 0 || offset >= total) {
        return {
          meta: { page, limit, total, totalPages },
          data: [],
        };
      }

      // Page slice.
      const pageQuery = query.orderBy("createdAt", "desc").limit(limit);
      const pagedQuery = offset > 0 ? pageQuery.offset(offset) : pageQuery;
      const snap = await pagedQuery.get();

      return {
        meta: { page, limit, total, totalPages },
        data: snap.docs.map((d) => fromSmsDoc(d.id, d.data() ?? {})),
      };
    },

    async listForBatch(batchId: string): Promise<Sms[]> {
      const snap = await msgCol
        .where("smsBatchId", "==", batchId)
        .orderBy("createdAt", "asc")
        .get();
      return snap.docs.map((d) => fromSmsDoc(d.id, d.data() ?? {}));
    },

    async listStalePendingSent(
      deviceId: string,
      olderThan: Date,
      limit = 200,
      cursor?: StalePendingSmsCursor,
    ): Promise<Sms[]> {
      if (!isUuid(deviceId)) return [];
      const effectiveLimit = Math.max(1, Math.min(Math.trunc(limit), 500));
      const cutoffMs = olderThan.getTime();
      let cursorMs: number | undefined;
      let cursorId: string | undefined;
      if (cursor && cursor.createdAt && isUuid(cursor.id)) {
        const d =
          cursor.createdAt instanceof Date
            ? cursor.createdAt
            : new Date(cursor.createdAt);
        if (!Number.isNaN(d.getTime())) {
          cursorMs = d.getTime();
          cursorId = canonicalId(cursor.id);
        }
      }
      // Single-field equality merge query (`deviceId` == X, `status` == "pending") requires
      // zero custom composite indexes on both Firestore Emulator and production Firestore.
      const snap = await msgCol
        .where("deviceId", "==", canonicalId(deviceId))
        .where("status", "==", "pending")
        .limit(10_000)
        .get();
      return snap.docs
        .map((d) => fromSmsDoc(d.id, d.data() ?? {}))
        .filter((m) => {
          if (m.type !== "SENT") return false;
          if ((m.requestedAt ?? m.createdAt).getTime() > cutoffMs) return false;
          if (cursorMs !== undefined && cursorId !== undefined) {
            const mMs = m.createdAt.getTime();
            const mId = canonicalId(m.id);
            if (mMs < cursorMs || (mMs === cursorMs && mId <= cursorId)) {
              return false;
            }
          }
          return true;
        })
        .sort((a, b) => {
          const diff = a.createdAt.getTime() - b.createdAt.getTime();
          if (diff !== 0) return diff;
          const aId = canonicalId(a.id);
          const bId = canonicalId(b.id);
          return aId < bId ? -1 : aId > bId ? 1 : 0;
        })
        .slice(0, effectiveLimit);
    },

    // ── media ──────────────────────────────────────────────────────────
    async saveMedia(input: NewMedia): Promise<MmsAttachment> {
      const id = randomUUID();
      const ref = mediaCol.doc(id);
      const bytes = Buffer.from(
        input.data.buffer,
        input.data.byteOffset,
        input.data.byteLength,
      );
      const chunkCount = Math.ceil(bytes.length / CHUNK_BYTES);
      // One batch, so the metadata never exists without all of its chunks.
      const batch = firestore.batch();
      for (let i = 0; i < chunkCount; i++) {
        batch.set(ref.collection(CHUNKS).doc(String(i)), {
          data: bytes.subarray(i * CHUNK_BYTES, (i + 1) * CHUNK_BYTES),
        });
      }
      batch.set(ref, {
        deviceId: input.deviceId,
        contentType: input.contentType,
        name: input.name,
        size: bytes.length,
        chunkCount,
        createdAt: Timestamp.now(),
      });
      await batch.commit();
      return {
        id,
        contentType: input.contentType,
        name: input.name,
        size: bytes.length,
      };
    },

    async getMedia(id: string): Promise<StoredMedia | null> {
      const ref = mediaCol.doc(id);
      const snap = await ref.get();
      if (!snap.exists) return null;
      const data = snap.data() ?? {};
      const refs = Array.from({ length: Number(data.chunkCount ?? 0) }, (_, i) =>
        ref.collection(CHUNKS).doc(String(i)),
      );
      const chunks = refs.length ? await firestore.getAll(...refs) : [];
      const parts = chunks.map((chunk) => {
        const part = chunk.get("data");
        if (!(part instanceof Uint8Array))
          throw new Error(`${MEDIA}/${id} is missing chunk ${chunk.id}`);
        return part;
      });
      return {
        id,
        deviceId: String(data.deviceId),
        contentType: String(data.contentType),
        name: (data.name as string | null) ?? null,
        size: Number(data.size),
        data: Buffer.concat(parts),
        createdAt: toDate(data.createdAt) ?? new Date(),
      };
    },
  };
}
