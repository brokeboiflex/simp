import { hashApiKey, type DeviceStore, type StateStore } from "../src";
export function memoryState(): StateStore {
  const data = new Map<string, Record<string, any>>();
  const locks = new Map<string, Promise<unknown>>();
  return { transact<T>(key: string, mutate: (state: Record<string, any>) => T): Promise<T> {
    const operation = (locks.get(key) ?? Promise.resolve()).catch(() => {}).then(() => {
      const state = structuredClone(data.get(key) ?? {}); const value = mutate(state); data.set(key, state); return structuredClone(value);
    }); locks.set(key, operation); return operation;
  },
  async read<T>(key: string, view: (state: Record<string, any>) => T): Promise<T> {
    return structuredClone(view(structuredClone(data.get(key) ?? {})));
  }};
}
export function devicesFixture() {
  const rows = new Map<string, any>();
  const devices = {
    getById: async (id: string) => rows.get(id) ?? null,
    getByApiKeyHash: async (hash: string) => [...rows.values()].find(d => d.apiKeyHash === hash) ?? null,
    create: async (input: any) => { const row = { ...input, id: crypto.randomUUID(), createdAt: new Date(), updatedAt: new Date() }; rows.set(row.id, row); return row; },
    list: async () => [...rows.values()],
    update: async (id: string, input: any) => { const row = rows.get(id); if (!row) return null; Object.assign(row, input); return row; },
    incrementSentCount: async () => {}, incrementReceivedCount: async () => {},
    totals: async () => ({ totalSent: 0, totalReceived: 0, totalDevices: rows.size }),
  } as DeviceStore;
  const id = crypto.randomUUID(); const key = "sk_spec-test-key";
  rows.set(id, { id, enabled: true, fcmToken: "", apiKeyHash: hashApiKey(key) });
  return { devices, id, key, rows };
}
