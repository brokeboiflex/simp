import { eq } from "drizzle-orm";
import type { StateStore } from "../../src/core/control.js";
import { simpState as state } from "./schema.js";
import type { DrizzleDb } from "./stores.js";

export function createStateStore(db: DrizzleDb): StateStore {
  return {
    transact: (key, mutate) => db.transaction(async tx => {
      await tx.insert(state).values({ id: key, data: {} }).onConflictDoNothing();
      const [row] = await tx.select().from(state).where(eq(state.id, key)).for("update");
      const data = row.data as Record<string, any>;
      const result = mutate(data);
      await tx.update(state).set({ data }).where(eq(state.id, key));
      return result;
    }),
    read: async (key, view) => {
      const [row] = await db.select({ data: state.data }).from(state).where(eq(state.id, key));
      return view(structuredClone((row?.data ?? {}) as Record<string, any>));
    },
  };
}
