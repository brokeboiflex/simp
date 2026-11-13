import { eq } from "drizzle-orm";
import { jsonb, pgTable, text } from "drizzle-orm/pg-core";
import type { StateStore } from "../../src/core/control.js";
import type { DrizzleDb } from "./stores.js";

const state = pgTable("simp_state", {
  id: text("id").primaryKey(), data: jsonb("data").notNull(),
});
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
  };
}
