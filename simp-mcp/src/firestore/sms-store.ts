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

import { type Firestore, Timestamp } from "firebase-admin/firestore";
import type {
  ListSmsOptions,
  MmsAttachment,
  NewMedia,
  NewSms,
  NewSmsBatch,
  Paginated,
  Sms,
  SmsBatch,
  SmsBatchUpdate,
  SmsStore,
  SmsUpdate,
  StoredMedia,
} from "@brokeboiflex/simp";
import { randomUUID } from "node:crypto";
import { stripUndefined, toDate } from "./conversions";

const BATCHES = "sms_batches";
const MESSAGES = "sms";
const MEDIA = "sms_media";
const CHUNKS = "chunks";
const CHUNK_BYTES = 512 * 1024;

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
    metadata: (data.metadata as Record<string, unknown> | null) ?? null,
    createdAt: toDate(data.createdAt) ?? new Date(),
    updatedAt: toDate(data.updatedAt) ?? new Date(),
  } as Sms;
}

export function createSmsStore(firestore: Firestore): SmsStore {
  const batchCol = firestore.collection(BATCHES);
  const msgCol = firestore.collection(MESSAGES);
  const mediaCol = firestore.collection(MEDIA);

  return {
    // ── batches ────────────────────────────────────────────────────────
    async createBatch(input: NewSmsBatch): Promise<SmsBatch> {
      const id = randomUUID();
      const now = Timestamp.now();
      const doc = {
        deviceId: input.deviceId,
        message: input.message,
        recipientCount: input.recipientCount,
        recipientPreview: input.recipientPreview,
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
      const patch = stripUndefined({
        ...input,
        updatedAt: Timestamp.now(),
      });
      await batchCol.doc(id).set(patch, { merge: true });
      return this.getBatchById(id);
    },

    // ── messages ───────────────────────────────────────────────────────
    async create(input: NewSms): Promise<Sms> {
      const id = randomUUID();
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
        metadata: input.metadata ?? null,
        createdAt: now,
        updatedAt: now,
      };
      await msgCol.doc(id).set(doc);
      return fromSmsDoc(id, doc);
    },

    async getById(id: string): Promise<Sms | null> {
      const snap = await msgCol.doc(id).get();
      return snap.exists ? fromSmsDoc(snap.id, snap.data() ?? {}) : null;
    },

    async update(id: string, input: SmsUpdate): Promise<Sms | null> {
      const patch = stripUndefined({ ...input, updatedAt: Timestamp.now() });
      await msgCol.doc(id).set(patch, { merge: true });
      return this.getById(id);
    },

    async listByDevice(
      deviceId: string,
      opts: ListSmsOptions = {},
    ): Promise<Paginated<Sms>> {
      const page = Math.max(1, opts.page ?? 1);
      const limit = Math.min(100, Math.max(1, opts.limit ?? 50));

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

      // Page slice.
      const pageQuery = query.orderBy("createdAt", "desc").limit(limit);
      const offset = (page - 1) * limit;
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
