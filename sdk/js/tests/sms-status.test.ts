import { expect, test } from "bun:test";
import { updateSMSStatus, type Sms, type SmsStore } from "../src";

/** spec/data-model.md, Sms.status lifecycle: forward only, first terminal status wins. */
function smsFixture() {
  const rows = new Map<string, Sms>();
  const store = {
    getById: async (id: string) => structuredClone(rows.get(id) ?? null),
    update: async (id: string, input: Partial<Sms>) => { const row = rows.get(id); if (!row) return null; Object.assign(row, input); return structuredClone(row); },
    listForBatch: async (batchId: string) => [...rows.values()].filter(r => r.smsBatchId === batchId),
    updateBatch: async () => null,
  } as unknown as SmsStore;
  const deviceId = crypto.randomUUID(); const id = crypto.randomUUID();
  rows.set(id, { id, deviceId, type: "SENT", status: "pending", message: "hi" } as Sms);
  const report = (status: string, at = Date.now()) => updateSMSStatus(store, async () => {}, { deviceId, smsId: id, status, sentAtInMillis: at, deliveredAtInMillis: at, failedAtInMillis: at, errorCode: "X" });
  return { rows, id, report };
}

test("a late sent after delivered keeps delivered and only fills the missing sentAt", async () => {
  const f = smsFixture();
  await f.report("delivered", 2000);
  expect((await f.report("sent", 1000)).success).toBe(true);
  expect(f.rows.get(f.id)).toMatchObject({ status: "delivered", sentAt: new Date(1000), deliveredAt: new Date(2000) });
});

test("the first terminal status wins and a repeated report is acknowledged", async () => {
  const f = smsFixture();
  await f.report("sent", 1000); await f.report("failed", 2000);
  await f.report("delivered", 3000); await f.report("sent", 4000);
  expect(f.rows.get(f.id)).toMatchObject({ status: "failed", sentAt: new Date(1000), failedAt: new Date(2000) });
  expect(f.rows.get(f.id)?.deliveredAt).toBeUndefined();
  expect((await f.report("failed", 5000)).success).toBe(true);
});
