import { expect, test } from "bun:test";
import { PGlite } from "@electric-sql/pglite";
import { drizzle } from "drizzle-orm/pglite";
import { createStateStore } from "../adapters/drizzle/state-store";
import { ControlPlane } from "../src";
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
    // History compaction is not permission to repeat an already expired command.
    await state.transact(`device:${f.id}`, s => { s.commands = []; });
    now += 2000;
    const retry = await new ControlPlane(f.devices, state, () => now).submit(f.id, input);
    expect(retry.id).toBe(original.id); expect(retry.expiresAt).toBe(original.expiresAt); expect(retry.status).toBe("expired");
    expect(await cp.pending(f.id)).toHaveLength(0);
  } finally { await pg.close(); }
}, 20000);
