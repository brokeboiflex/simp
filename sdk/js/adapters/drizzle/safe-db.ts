import Postgres, { type postgres } from "./vendor/postgres/index.js";
import type { DrizzleDb } from "./stores.js";

export type PostgresClient<TTypes extends Record<string, unknown> = {}> =
  postgres.Sql<TTypes>;

export type PostgresClientOptions<
  T extends Record<string, postgres.PostgresType> = {},
> = postgres.Options<T> & Record<string, any>;

const patchedClientCache = new WeakMap<object, PostgresClient>();

/**
 * Create a crash-safe `postgres-js` client backed by the SDK's vendored
 * patched `postgres@3.4.9` driver (protected against null-socket `write`
 * crashes when PostgreSQL TCP connections drop).
 */
export function createPostgresClient<
  T extends Record<string, postgres.PostgresType> = {},
>(
  url: string,
  options?: PostgresClientOptions<T>,
): PostgresClient<
  Record<string, postgres.PostgresType> extends T
    ? {}
    : {
        [type in keyof T]: T[type] extends {
          serialize: (value: infer R) => any;
          parse: (raw: any) => infer R;
        }
          ? R
          : never;
      }
>;
export function createPostgresClient<
  T extends Record<string, postgres.PostgresType> = {},
>(
  urlOrOptions?: string | PostgresClientOptions<T>,
  options?: PostgresClientOptions<T>,
): PostgresClient<
  Record<string, postgres.PostgresType> extends T
    ? {}
    : {
        [type in keyof T]: T[type] extends {
          serialize: (value: infer R) => any;
          parse: (raw: any) => infer R;
        }
          ? R
          : never;
      }
>;
export function createPostgresClient(
  urlOrOptions?: string | Record<string, any>,
  options?: Record<string, any>,
): PostgresClient {
  if (arguments.length === 0) {
    return (Postgres as unknown as () => PostgresClient)();
  }
  if (arguments.length === 1) {
    return (Postgres as unknown as (a: unknown) => PostgresClient)(urlOrOptions);
  }
  return (Postgres as unknown as (a: unknown, b: unknown) => PostgresClient)(
    urlOrOptions,
    options,
  );
}

function isUnpatchedPostgresJsClient(rawClient: unknown): rawClient is ((
  ...args: unknown[]
) => unknown) & {
  begin: (...args: unknown[]) => unknown;
  unsafe: (...args: unknown[]) => unknown;
  end: (opts?: { timeout?: number }) => Promise<void>;
  options: Record<string, any>;
  __simpPatchedPostgres?: boolean;
} {
  if (typeof rawClient !== "function") return false;
  const candidate = rawClient as unknown as Record<string, any>;
  return (
    typeof candidate.begin === "function" &&
    typeof candidate.unsafe === "function" &&
    typeof candidate.end === "function" &&
    Boolean(candidate.options) &&
    typeof candidate.options === "object" &&
    "max_pipeline" in candidate.options &&
    "fetch_types" in candidate.options &&
    Boolean(candidate.options.shared) &&
    typeof candidate.options.shared === "object" &&
    !candidate.__simpPatchedPostgres
  );
}

/**
 * Automatically upgrades any `drizzle(postgres(url))` database handle created
 * with an unpatched `postgres@3.4.x` client to the vendored crash-safe client,
 * sharing one connection pool across `createStores(db)` and
 * `createStateStore(db)` while leaving `PGlite`, `node-postgres`, `neon`, and
 * mock handles untouched.
 */
export function ensureSafeDrizzleDb<T extends DrizzleDb>(db: T): T {
  if (!db || typeof db !== "object") return db;
  const rawDb = db as unknown as Record<string, any>;
  const rawClient = rawDb.$client ?? rawDb.session?.client;
  if (!isUnpatchedPostgresJsClient(rawClient)) {
    return db;
  }

  let patchedSql = patchedClientCache.get(rawClient);
  if (!patchedSql) {
    patchedSql = createPostgresClient({
      ...rawClient.options,
      parsers: { ...(rawClient.options.parsers ?? {}) },
      serializers: { ...(rawClient.options.serializers ?? {}) },
      parameters: { ...(rawClient.options.parameters ?? {}) },
      shared: {
        retries: 0,
        typeArrayMap: { ...(rawClient.options.shared?.typeArrayMap ?? {}) },
      },
    });
    patchedClientCache.set(rawClient, patchedSql);

    const origRawEnd = rawClient.end.bind(rawClient);
    const origPatchedEnd = patchedSql.end.bind(patchedSql);
    let endPromise: Promise<void> | undefined;
    const closeBoth = (opts?: { timeout?: number }) => {
      endPromise ??= Promise.all([
        Promise.resolve().then(() => origPatchedEnd(opts)),
        Promise.resolve().then(() => origRawEnd(opts)),
      ]).then(() => undefined);
      return endPromise;
    };
    rawClient.end = closeBoth;
    (patchedSql as unknown as { end: typeof closeBoth }).end = closeBoth;
  }

  if (rawDb.session && typeof rawDb.session === "object") {
    rawDb.session.client = patchedSql;
  }
  rawDb.$client = patchedSql;
  return db;
}
