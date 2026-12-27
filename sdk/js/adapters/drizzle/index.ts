import type { Stores } from "../../src/abstractions.js";
import type { StateStore } from "../../src/core/control.js";
import {
  createPostgresClient,
  ensureSafeDrizzleDb,
  type PostgresClient,
  type PostgresClientOptions,
} from "./safe-db.js";
import { createStateStore } from "./state-store.js";
import {
  createDeviceStore,
  createSmsStore,
  createStores,
  createWebhookStore,
  type DrizzleDb,
} from "./stores.js";

export {
  createDeviceStore,
  createSmsStore,
  createWebhookStore,
  createStores,
  type DrizzleDb,
};
export {
  devices,
  smsBatches,
  sms,
  smsMedia,
  webhookSubscriptions,
  webhookNotifications,
  simpState,
  schema,
} from "./schema.js";
export { createStateStore };
export {
  createPostgresClient,
  ensureSafeDrizzleDb,
  type PostgresClient,
  type PostgresClientOptions,
};

export interface PostgresAdapter {
  sql: PostgresClient;
  db: DrizzleDb;
  stores: Stores;
  state: StateStore;
}

/**
 * Convenience helper that creates a crash-safe vendored `postgres-js` client,
 * wraps it with `drizzle-orm/postgres-js`, and initializes both `Stores` and
 * `StateStore` over the shared pool.
 */
export async function openPostgresAdapter(
  url: string,
  options?: PostgresClientOptions,
): Promise<PostgresAdapter> {
  const client = createPostgresClient(url, options);
  let db: DrizzleDb;
  try {
    const pgJsSpecifier = "drizzle-orm/postgres-js";
    const mod = (await import(pgJsSpecifier)) as {
      drizzle: (c: unknown) => DrizzleDb;
    };
    db = mod.drizzle(client);
  } catch (err: unknown) {
    const code = (err as { code?: string } | null)?.code;
    const msg =
      err instanceof Error && typeof err.message === "string"
        ? err.message
        : "";
    if (
      (code === "ERR_MODULE_NOT_FOUND" || code === "MODULE_NOT_FOUND") &&
      msg.includes("postgres") &&
      !msg.includes("drizzle-orm")
    ) {
      const pgCoreSpecifier = "drizzle-orm/pg-core";
      const pgSessionSpecifier = "drizzle-orm/postgres-js/session";
      const [pgCore, pgSession] = (await Promise.all([
        import(pgCoreSpecifier),
        import(pgSessionSpecifier),
      ])) as [
        {
          PgDatabase: new (
            dialect: unknown,
            session: unknown,
            schema: unknown,
          ) => DrizzleDb & { $client?: unknown };
          PgDialect: new () => unknown;
        },
        {
          PostgresJsSession: new (
            client: unknown,
            dialect: unknown,
            schema: unknown,
          ) => unknown;
        },
      ];
      const transparentParser = (val: unknown) => val;
      const clientOpts = (client as unknown as { options: Record<string, any> })
        .options;
      for (const oid of [
        "1184",
        "1082",
        "1083",
        "1114",
        "1182",
        "1185",
        "1115",
        "1231",
      ]) {
        clientOpts.parsers[oid] = transparentParser;
        clientOpts.serializers[oid] = transparentParser;
      }
      clientOpts.serializers["114"] = transparentParser;
      clientOpts.serializers["3802"] = transparentParser;
      const dialect = new pgCore.PgDialect();
      const session = new pgSession.PostgresJsSession(
        client,
        dialect,
        undefined,
      );
      const fallbackDb = new pgCore.PgDatabase(dialect, session, undefined);
      fallbackDb.$client = client;
      db = fallbackDb;
    } else {
      await client.end({ timeout: 0 }).catch(() => {});
      throw err;
    }
  }
  return {
    sql: client,
    db,
    stores: createStores(db),
    state: createStateStore(db),
  };
}
