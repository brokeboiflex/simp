import { expect, test } from "bun:test";
import { PGlite } from "@electric-sql/pglite";
import { drizzle } from "drizzle-orm/pglite";
import { createStateStore } from "../adapters/drizzle/state-store";
import { ControlPlane, HttpError, type StateStore } from "../src";
import { validateJsonValue } from "../src/utils";
import { devicesFixture } from "./fixtures";

test("Postgres adapter serializes mutations and rolls back failures", async () => {
  const pg = new PGlite();
  try {
    await pg.exec("CREATE TABLE simp_state (id text PRIMARY KEY, data jsonb NOT NULL DEFAULT '{}'::jsonb)");
    const state = createStateStore(drizzle(pg));
    await Promise.all(Array.from({ length: 20 }, () => state.transact("counter", s => { s.value = (s.value ?? 0) + 1; })));
    expect(await state.transact("counter", s => s.value)).toBe(20);
    await expect(state.transact("counter", s => { s.value = 0; throw Error("rollback"); })).rejects.toThrow();
    expect(await state.transact("counter", s => s.value)).toBe(20);
    const f = devicesFixture(); let now = 1000000; const cp = new ControlPlane(f.devices, state, () => now);
    await cp.grant(f.id, ["voice"]);
    const input = { type: "voice.preflight", params: {}, idempotencyKey: "stable", ttlMs: 1000 };
    const original = await cp.submit(f.id, input);
    await cp.complete(f.id, { commandId: original.id, status: "succeeded" });
    // History compaction preserves an executed command's terminal outcome and does not queue a second run.
    await state.transact(`device:${f.id}`, s => { s.commands = []; });
    now += 2000;
    const retry = await new ControlPlane(f.devices, state, () => now).submit(f.id, input);
    expect(retry.id).toBe(original.id); expect(retry.expiresAt).toBe(original.expiresAt); expect(retry.status).toBe("succeeded"); expect(retry.finishedAt).toBe(1000000);
    expect(await cp.pending(f.id)).toHaveLength(0);

    // An unexecuted command whose history was compacted after TTL passes reports expired without re-queueing.
    const unexecInput = { type: "voice.preflight", params: {}, idempotencyKey: "unexecuted-stable", ttlMs: 1000 };
    const unexecOrig = await cp.submit(f.id, unexecInput);
    await state.transact(`device:${f.id}`, s => { s.commands = []; });
    now += 2000;
    const unexecRetry = await new ControlPlane(f.devices, state, () => now).submit(f.id, unexecInput);
    expect(unexecRetry.id).toBe(unexecOrig.id); expect(unexecRetry.expiresAt).toBe(unexecOrig.expiresAt); expect(unexecRetry.status).toBe("expired");
    expect(await cp.pending(f.id)).toHaveLength(0);

    // Real >100-command ring eviction + TTL passage preserves terminal succeeded status in both submit and submitBatch.
    const ringExec = await cp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "ring-exec", ttlMs: 1000 });
    const execFinishedAt = now + 250;
    now = execFinishedAt;
    await cp.complete(f.id, { commandId: ringExec.id, status: "succeeded" });
    now += 5000; // past ttlMs
    for (let i = 0; i < 105; i++) {
      const filler = await cp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: `filler-${i}`, ttlMs: 1000 });
      await cp.complete(f.id, { commandId: filler.id, status: "succeeded" });
    }
    const ringReplay = await cp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "ring-exec", ttlMs: 1000 });
    expect(ringReplay.id).toBe(ringExec.id); expect(ringReplay.status).toBe("succeeded"); expect(ringReplay.finishedAt).toBe(execFinishedAt);
    const batchReplay = await cp.submitBatch(f.id, [{ type: "voice.preflight", params: {}, idempotencyKey: "ring-exec", ttlMs: 1000 }]);
    expect(batchReplay[0]).toMatchObject({ ok: true, record: { id: ringExec.id, status: "succeeded", finishedAt: execFinishedAt } });

    // Lost COMMIT reply on complete() + retry stamps terminal status, and indeterminate error survives ring eviction + TTL passage.
    let dropNextDeviceCompleteReply = false;
    const flakyCompleteState: StateStore = {
      async transact(key, mutate) {
        const res = await state.transact(key, mutate);
        if (dropNextDeviceCompleteReply && key.startsWith("device:")) {
          dropNextDeviceCompleteReply = false;
          throw new Error("Lost COMMIT reply after device result write");
        }
        return res;
      },
      read: (key, view) => state.read(key, view),
    };
    const flakyCp = new ControlPlane(f.devices, flakyCompleteState, () => now);
    const lostResCmd = await flakyCp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "lost-commit-result", ttlMs: 1000 });
    const indetCmd = await flakyCp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "indet-error-keep", ttlMs: 1000 });
    const completeAt = now + 100;
    now = completeAt;
    dropNextDeviceCompleteReply = true;
    await expect(flakyCp.complete(f.id, { commandId: lostResCmd.id, status: "succeeded" })).rejects.toThrow("Lost COMMIT reply");
    // Phone retries complete(): command is already non-pending in device:<id>, so retry must still stamp idempotency:<device>:<hash>.
    const retriedComplete = await flakyCp.complete(f.id, { commandId: lostResCmd.id, status: "succeeded" });
    expect(retriedComplete.status).toBe("succeeded");
    await flakyCp.complete(f.id, { commandId: indetCmd.id, status: "indeterminate", error: "phone crashed mid-dial" });

    // Push both out of the 100-command ring, check pre-TTL indeterminate error, then advance past TTL and check both!
    for (let i = 0; i < 105; i++) {
      const filler = await flakyCp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: `r15-filler-${i}`, ttlMs: 1000 });
      await flakyCp.complete(f.id, { commandId: filler.id, status: "succeeded" });
    }
    const indetBeforeTtl = await flakyCp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "indet-error-keep", ttlMs: 1000 });
    expect(indetBeforeTtl).toMatchObject({ id: indetCmd.id, status: "indeterminate", finishedAt: completeAt, error: "phone crashed mid-dial" });

    now += 5000; // past TTL so evictedCommands prunes and fallback reads idempotency:<device>:<hash>
    const lostReplayAfterTtl = await flakyCp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "lost-commit-result", ttlMs: 1000 });
    expect(lostReplayAfterTtl).toMatchObject({ id: lostResCmd.id, status: "succeeded", finishedAt: completeAt });
    const indetAfterTtl = await flakyCp.submit(f.id, { type: "voice.preflight", params: {}, idempotencyKey: "indet-error-keep", ttlMs: 1000 });
    expect(indetAfterTtl).toMatchObject({ id: indetCmd.id, status: "indeterminate", finishedAt: completeAt, error: "phone crashed mid-dial" });

    // 10,000-level nested JSON raises 400 HttpError (never RangeError 500).
    let deepArr: unknown = "leaf";
    for (let i = 0; i < 10000; i++) deepArr = [deepArr];
    try {
      validateJsonValue(deepArr, "payload");
      throw new Error("expected validateJsonValue to reject 10,000-level nesting");
    } catch (err) {
      expect(err).toBeInstanceOf(HttpError);
      expect((err as HttpError).status).toBe(400);
    }
  } finally { await pg.close(); }
}, 20000);
