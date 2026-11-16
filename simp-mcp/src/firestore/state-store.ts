import type { Firestore } from "firebase-admin/firestore";
import type { StateStore } from "@brokeboiflex/simp";

export function createStateStore(db: Firestore): StateStore {
  return {
    transact: (key, mutate) => db.runTransaction(async tx => {
      const ref = db.collection("simp_state").doc(key);
      const snapshot = await tx.get(ref);
      const state = snapshot.data() ?? {};
      const result = mutate(state);
      tx.set(ref, state);
      return result;
    }),
    read: async (key, view) => view((await db.collection("simp_state").doc(key).get()).data() ?? {}),
  };
}
