/**
 * Firestore implementation of `DeviceStore` from
 * `sdk/js/src/abstractions.ts`.
 *
 * Collection layout:
 *   - `devices/{deviceId}` — one document per registered phone.
 *
 * Lookups:
 *   - by id: `devices.doc(id)`
 *   - by api key hash: equality filter on `apiKeyHash`. Volume per project
 *     is small (one row per device), so a collection scan is fine; if
 *     it ever grows, add a single-field index on `apiKeyHash`.
 */

import { type Firestore, FieldValue } from "firebase-admin/firestore";
import {
  HttpError,
  type Device,
  type DeviceStore,
  type DeviceUpdate,
  type NewDevice,
  type StatsTotals,
} from "@brokeboiflex/simp";
import { randomUUID } from "node:crypto";
import { isFirestoreNotFound, stripUndefined, toDate } from "./conversions";

const COLLECTION = "devices";

interface DeviceDoc {
  id: string;
  enabled: boolean;
  fcmToken: string | null;
  apiKeyHash: string | null;
  brand: string | null;
  manufacturer: string | null;
  model: string | null;
  serial: string | null;
  buildId: string | null;
  os: string | null;
  osVersion: string | null;
  appVersionName: string | null;
  appVersionCode: number | null;
  simCardCount: number | null;
  sentSmsCount: number;
  receivedSmsCount: number;
  createdAt: Date;
  updatedAt: Date;
}

function fromDoc(id: string, data: Record<string, unknown>): Device {
  return {
    id,
    enabled: Boolean(data.enabled),
    fcmToken: (data.fcmToken as string | null) ?? null,
    apiKeyHash: (data.apiKeyHash as string | null) ?? null,
    brand: (data.brand as string | null) ?? null,
    manufacturer: (data.manufacturer as string | null) ?? null,
    model: (data.model as string | null) ?? null,
    serial: (data.serial as string | null) ?? null,
    buildId: (data.buildId as string | null) ?? null,
    os: (data.os as string | null) ?? null,
    osVersion: (data.osVersion as string | null) ?? null,
    appVersionName: (data.appVersionName as string | null) ?? null,
    appVersionCode:
      data.appVersionCode === null || data.appVersionCode === undefined
        ? null
        : Number(data.appVersionCode),
    simCardCount:
      data.simCardCount === null || data.simCardCount === undefined
        ? null
        : Number(data.simCardCount),
    sentSmsCount: Number(data.sentSmsCount ?? 0),
    receivedSmsCount: Number(data.receivedSmsCount ?? 0),
    createdAt: toDate(data.createdAt) ?? new Date(),
    updatedAt: toDate(data.updatedAt) ?? new Date(),
  } as Device;
}

export function createDeviceStore(firestore: Firestore): DeviceStore {
  const col = firestore.collection(COLLECTION);

  return {
    async create(input: NewDevice): Promise<Device> {
      const id = randomUUID();
      const now = new Date();
      const doc: Omit<DeviceDoc, "id"> = {
        enabled: input.enabled,
        fcmToken: input.fcmToken,
        apiKeyHash: input.apiKeyHash,
        brand: input.brand ?? null,
        manufacturer: input.manufacturer ?? null,
        model: input.model ?? null,
        serial: input.serial ?? null,
        buildId: input.buildId ?? null,
        os: input.os ?? null,
        osVersion: input.osVersion ?? null,
        appVersionName: input.appVersionName ?? null,
        appVersionCode: input.appVersionCode ?? null,
        simCardCount: input.simCardCount ?? null,
        sentSmsCount: 0,
        receivedSmsCount: 0,
        createdAt: now,
        updatedAt: now,
      };
      await col.doc(id).set(doc);
      return { ...doc, id } as Device;
    },

    async getById(id: string): Promise<Device | null> {
      const snap = await col.doc(id).get();
      return snap.exists ? fromDoc(snap.id, snap.data() ?? {}) : null;
    },

    async getByApiKeyHash(apiKeyHash: string): Promise<Device | null> {
      // Volume is bounded by registered devices (small), so a single
      // equality query is fine. If you scale to thousands, add a
      // single-field index on `apiKeyHash`.
      const snap = await col
        .where("apiKeyHash", "==", apiKeyHash)
        .limit(1)
        .get();
      if (snap.empty) return null;
      const first = snap.docs[0];
      return fromDoc(first.id, first.data() ?? {});
    },

    async update(id: string, input: DeviceUpdate): Promise<Device | null> {
      const ref = col.doc(id);
      return firestore.runTransaction(async (tx) => {
        const snap = await tx.get(ref);
        if (!snap.exists) return null;
        const current = snap.data() ?? {};
        if (
          input.enabled === true &&
          !current.apiKeyHash &&
          !(input as Record<string, unknown>).apiKeyHash
        ) {
          throw new HttpError(
            409,
            "The device key was revoked; enroll the phone again",
          );
        }
        const patch = stripUndefined({ ...input, updatedAt: new Date() });
        tx.update(ref, patch);
        return fromDoc(snap.id, { ...current, ...patch });
      });
    },

    async list(): Promise<Device[]> {
      const snap = await col.orderBy("createdAt", "desc").get();
      return snap.docs.map((d) => fromDoc(d.id, d.data() ?? {}));
    },

    async incrementSentCount(id: string, by: number): Promise<void> {
      if (!by) return;
      try {
        await col.doc(id).update({
          sentSmsCount: FieldValue.increment(by),
          updatedAt: new Date(),
        });
      } catch (err) {
        if (isFirestoreNotFound(err)) return;
        throw err;
      }
    },

    async incrementReceivedCount(id: string, by: number): Promise<void> {
      if (!by) return;
      try {
        await col.doc(id).update({
          receivedSmsCount: FieldValue.increment(by),
          updatedAt: new Date(),
        });
      } catch (err) {
        if (isFirestoreNotFound(err)) return;
        throw err;
      }
    },

    async totals(): Promise<StatsTotals> {
      // One read: compute device count and totals in a single pass.
      const snap = await col.get();
      let totalSent = 0;
      let totalReceived = 0;
      for (const d of snap.docs) {
        const data = d.data() ?? {};
        totalSent += Number(data.sentSmsCount ?? 0);
        totalReceived += Number(data.receivedSmsCount ?? 0);
      }
      return {
        totalSent,
        totalReceived,
        totalDevices: snap.size,
      };
    },
  };
}
