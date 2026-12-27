import { expect, spyOn, test } from "bun:test";
import {
  cpSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import * as net from "node:net";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { createRequire } from "node:module";
import { PGlite } from "@electric-sql/pglite";
import { drizzle as drizzlePglite } from "drizzle-orm/pglite";
import { drizzle as drizzlePgJs } from "drizzle-orm/postgres-js";
import {
  createPostgresClient,
  createStateStore,
  createStores,
  ensureSafeDrizzleDb,
  openPostgresAdapter,
} from "../adapters/drizzle";
import {
  createGateway,
  FcmClient,
  hasActiveSmsDispatch,
  isSmsDispatchInFlight,
} from "../src";

const SDK_JS_DIR = resolve(import.meta.dir, "..");
const REPO_ROOT = resolve(SDK_JS_DIR, "../..");
const SCHEMA_SQL_PATH = join(SDK_JS_DIR, "schema.sql");
const PATCH_FILE_PATH = join(REPO_ROOT, "patches/postgres@3.4.9.patch");

const ADMIN_PG_URL =
  process.env.SIMP_TEST_DATABASE_URL ??
  "postgresql://simp:simp@127.0.0.1:55439/postgres";

function buildDbUrl(baseUrl: string, dbName: string): string {
  const u = new URL(baseUrl);
  u.pathname = `/${dbName}`;
  return u.toString();
}

async function detectLivePostgres(): Promise<boolean> {
  if (process.env.SIMP_TEST_DATABASE_URL) return true;
  const sql = createPostgresClient(ADMIN_PG_URL, {
    max: 1,
    connect_timeout: 2,
  });
  try {
    const rows = await sql`SELECT 1 AS ok`;
    return rows[0]?.ok === 1;
  } catch {
    return false;
  } finally {
    await sql.end({ timeout: 1 }).catch(() => {});
  }
}

const HAS_LIVE_POSTGRES = await detectLivePostgres();

function resolvePackageRoot(pkgName: string): string {
  const req = createRequire(join(SDK_JS_DIR, "package.json"));
  let entry = req.resolve(pkgName);
  let dir = dirname(entry);
  while (dir !== dirname(dir)) {
    const pkgJsonPath = join(dir, "package.json");
    if (existsSync(pkgJsonPath)) {
      try {
        const parsed = JSON.parse(readFileSync(pkgJsonPath, "utf8"));
        if (parsed.name === pkgName) return dir;
      } catch {
        // Keep walking up.
      }
    }
    dir = dirname(dir);
  }
  throw new Error(`Could not locate package root for ${pkgName}`);
}

interface CuttableTcpProxy {
  port: number;
  activeCount: () => number;
  cutAll: (mode: "rst" | "fin") => number;
  close: () => Promise<void>;
}

async function startCuttableTcpProxy(
  targetHost: string,
  targetPort: number,
): Promise<CuttableTcpProxy> {
  const pairs = new Set<{ client: net.Socket; upstream: net.Socket }>();
  const server = net.createServer((client) => {
    const upstream = net.connect(targetPort, targetHost);
    const pair = { client, upstream };
    pairs.add(pair);

    client.setNoDelay(true);
    upstream.setNoDelay(true);

    client.pipe(upstream);
    upstream.pipe(client);

    const cleanup = () => {
      pairs.delete(pair);
    };
    client.on("error", () => {
      cleanup();
      upstream.destroy();
    });
    upstream.on("error", () => {
      cleanup();
      client.destroy();
    });
    client.on("close", () => {
      cleanup();
      upstream.destroy();
    });
    upstream.on("close", () => {
      cleanup();
      client.destroy();
    });
  });

  await new Promise<void>((res, rej) => {
    server.once("error", rej);
    server.listen(0, "127.0.0.1", () => res());
  });
  const port = (server.address() as net.AddressInfo).port;

  return {
    port,
    activeCount: () => pairs.size,
    cutAll(mode) {
      const snapshot = [...pairs];
      pairs.clear();
      for (const { client, upstream } of snapshot) {
        client.unpipe(upstream);
        upstream.unpipe(client);
        if (mode === "rst") {
          try {
            client.setNoDelay(true);
            if (typeof client.resetAndDestroy === "function") {
              client.resetAndDestroy();
            } else {
              client.destroy();
            }
          } catch {
            client.destroy();
          }
          try {
            if (typeof upstream.resetAndDestroy === "function") {
              upstream.resetAndDestroy();
            } else {
              upstream.destroy();
            }
          } catch {
            upstream.destroy();
          }
        } else {
          try {
            client.end();
            upstream.end();
          } catch {
            // Ignore half-close error.
          }
          const timer = setTimeout(() => {
            client.destroy();
            upstream.destroy();
          }, 15);
          (timer as { unref?: () => void }).unref?.();
        }
      }
      return snapshot.length;
    },
    async close() {
      for (const { client, upstream } of pairs) {
        client.destroy();
        upstream.destroy();
      }
      pairs.clear();
      await new Promise<void>((res) => server.close(() => res()));
    },
  };
}

test(
  "ensureSafeDrizzleDb upgrades unpatched postgres-js clients once per pool, closes both handles on end(), and leaves PGlite/node-postgres/mocks untouched",
  async () => {
    // 1. Vendored createPostgresClient carries non-enumerable __simpPatchedPostgres
    const vendored = createPostgresClient("postgresql://simp:simp@127.0.0.1:55439/postgres", {
      max: 2,
    });
    expect((vendored as any).__simpPatchedPostgres).toBe(true);
    expect(Object.keys(vendored)).not.toContain("__simpPatchedPostgres");
    const vendoredDb = drizzlePgJs(vendored as any);
    ensureSafeDrizzleDb(vendoredDb);
    expect((vendoredDb as any).$client).toBe(vendored);
    await vendored.end({ timeout: 1 });

    // 2. PGlite, drizzle.mock(), and node-postgres-shaped Pool objects are NOT touched
    const pglite = new PGlite();
    try {
      const pgliteDb = drizzlePglite(pglite);
      const beforeClient = (pgliteDb as any).$client;
      ensureSafeDrizzleDb(pgliteDb as any);
      expect((pgliteDb as any).$client).toBe(beforeClient);
      const pgLiteStores = createStores(pgliteDb as any);
      expect(pgLiteStores.sms.acquireDispatchGuard).toBeUndefined();
      expect(pgLiteStores.sms.hasActiveDispatch).toBeUndefined();
    } finally {
      await pglite.close();
    }

    const mockDb = drizzlePgJs.mock();
    const mockBefore = (mockDb as any).session?.client;
    ensureSafeDrizzleDb(mockDb as any);
    expect((mockDb as any).session?.client).toBe(mockBefore);

    const fakeNodePgPool = {
      query: async () => ({ rows: [] }),
      connect: async () => ({ release() {} }),
      end: async () => {},
    };
    const fakeNodePgDb = {
      $client: fakeNodePgPool,
      session: { client: fakeNodePgPool },
    };
    ensureSafeDrizzleDb(fakeNodePgDb as any);
    expect(fakeNodePgDb.$client).toBe(fakeNodePgPool);

    // 3. Simulated stock unpatched postgres-js client is upgraded once and shared across createStores + createStateStore
    let rawEndedCalls = 0;
    const fakeUnpatchedSql: any = Object.assign(
      function sqlTag() {
        throw new Error("unpatched client should not execute queries");
      },
      {
        begin: async () => {},
        unsafe: async () => {},
        reserve: async () => {},
        end: async () => {
          rawEndedCalls++;
        },
        options: {
          host: ["127.0.0.1"],
          port: [55439],
          path: false,
          database: "postgres",
          user: "simp",
          pass: "simp",
          max: 4,
          ssl: false,
          sslnegotiation: null,
          idle_timeout: null,
          connect_timeout: 5,
          max_lifetime: null,
          max_pipeline: 100,
          backoff: () => 0.1,
          keep_alive: 60,
          prepare: true,
          debug: false,
          fetch_types: true,
          publications: "alltables",
          target_session_attrs: null,
          connection: { application_name: "postgres.js" },
          types: {},
          transform: { undefined: undefined, column: {}, value: {}, row: {} },
          parsers: {},
          serializers: {},
          parameters: {},
          shared: { retries: 0, typeArrayMap: {} },
        },
      },
    );

    const db1 = drizzlePgJs(fakeUnpatchedSql);
    const db2 = drizzlePgJs(fakeUnpatchedSql);
    const stores = createStores(db1 as any);
    const state = createStateStore(db1 as any);
    createStateStore(db2 as any);

    const upgraded1 = (db1 as any).$client;
    const upgraded2 = (db2 as any).$client;
    expect(upgraded1).not.toBe(fakeUnpatchedSql);
    expect(upgraded1.__simpPatchedPostgres).toBe(true);
    expect((db1 as any).session.client).toBe(upgraded1);
    // WeakMap cache shares the exact same pool across createStores, createStateStore, and db2!
    expect(upgraded2).toBe(upgraded1);
    expect(stores.sms.canEnqueueWebhooksWith?.(stores.webhooks)).toBe(true);
    expect(typeof stores.sms.acquireDispatchGuard).toBe("function");
    expect(typeof stores.sms.hasActiveDispatch).toBe("function");
    expect(typeof state.transact).toBe("function");

    await fakeUnpatchedSql.end({ timeout: 1 });
    expect(rawEndedCalls).toBe(1);
  },
);

test.skipIf(!HAS_LIVE_POSTGRES)(
  "npm pack tarball + stock unpatched postgres@3.4.9 survives TCP RST and FIN connection cuts with 0 crashes across 6 concurrent receive-sms senders in BOTH Node ESM and Node CJS",
  async () => {
    const tmpDir = mkdtempSync(join(tmpdir(), "simp-packed-pg-cut-"));
    const scratchDb = `simp_pack_cut_${crypto.randomUUID().replace(/-/g, "").slice(0, 12)}`;
    const adminSql = createPostgresClient(ADMIN_PG_URL, { max: 2 });
    let proxy: CuttableTcpProxy | undefined;

    try {
      await adminSql.unsafe(`CREATE DATABASE "${scratchDb}"`);
      const directDbUrl = buildDbUrl(ADMIN_PG_URL, scratchDb);
      const setupSql = createPostgresClient(directDbUrl, {
        max: 1,
        onnotice: () => {},
      });
      try {
        await setupSql.unsafe(readFileSync(SCHEMA_SQL_PATH, "utf8"));
      } finally {
        await setupSql.end({ timeout: 2 });
      }

      const dbUrlObj = new URL(directDbUrl);
      const pgHost = dbUrlObj.hostname || "127.0.0.1";
      const pgPort = Number(dbUrlObj.port || 5432);
      proxy = await startCuttableTcpProxy(pgHost, pgPort);

      const proxyDbUrlObj = new URL(directDbUrl);
      proxyDbUrlObj.hostname = "127.0.0.1";
      proxyDbUrlObj.port = String(proxy.port);
      const proxyDbUrl = proxyDbUrlObj.toString();

      // 1. Pack @brokeboiflex/simp tarball via real `npm pack`
      const packProc = Bun.spawnSync(
        ["npm", "pack", "--pack-destination", tmpDir],
        { cwd: SDK_JS_DIR, stdout: "pipe", stderr: "pipe" },
      );
      if (packProc.exitCode !== 0) {
        throw new Error(
          `npm pack failed (${packProc.exitCode}): ${new TextDecoder().decode(packProc.stderr)}`,
        );
      }
      const packLines = new TextDecoder()
        .decode(packProc.stdout)
        .trim()
        .split(/\r?\n/)
        .filter(Boolean);
      const tarballName = packLines[packLines.length - 1]!.trim();
      const tarballPath = join(tmpDir, tarballName);
      expect(existsSync(tarballPath)).toBe(true);

      // 2. Extract packed tarball into isolated <tmpDir>/node_modules/@brokeboiflex/simp
      const installedSimpDir = join(
        tmpDir,
        "node_modules/@brokeboiflex/simp",
      );
      mkdirSync(installedSimpDir, { recursive: true });
      const untar = Bun.spawnSync(
        ["tar", "-xzf", tarballPath, "-C", installedSimpDir, "--strip-components=1"],
        { stdout: "pipe", stderr: "pipe" },
      );
      if (untar.exitCode !== 0) {
        throw new Error(
          `tar extract failed: ${new TextDecoder().decode(untar.stderr)}`,
        );
      }

      // Verify both ESM and CJS vendored postgres outputs & .d.ts exist inside packed tarball
      expect(
        existsSync(
          join(
            installedSimpDir,
            "dist/adapters/drizzle/vendor/postgres/index.js",
          ),
        ),
      ).toBe(true);
      expect(
        existsSync(
          join(
            installedSimpDir,
            "dist/adapters/drizzle/vendor/postgres/index.d.ts",
          ),
        ),
      ).toBe(true);
      expect(
        existsSync(
          join(
            installedSimpDir,
            "dist/cjs/adapters/drizzle/vendor/postgres/index.js",
          ),
        ),
      ).toBe(true);
      expect(
        existsSync(
          join(
            installedSimpDir,
            "dist/cjs/adapters/drizzle/vendor/postgres/index.d.ts",
          ),
        ),
      ).toBe(true);

      // 3. Install genuine stock UNPATCHED postgres@3.4.9 into <tmpDir>/node_modules/postgres
      const monorepoPgDir = resolvePackageRoot("postgres");
      const unpatchedPgDir = join(tmpDir, "node_modules/postgres");
      cpSync(monorepoPgDir, unpatchedPgDir, { recursive: true });
      const reversePatch = Bun.spawnSync(
        ["patch", "-R", "-p1", "-i", PATCH_FILE_PATH],
        { cwd: unpatchedPgDir, stdout: "pipe", stderr: "pipe" },
      );
      if (reversePatch.exitCode !== 0) {
        throw new Error(
          `Reverse-patching postgres failed: ${new TextDecoder().decode(reversePatch.stderr || reversePatch.stdout)}`,
        );
      }
      // Assert both ESM and CJS connection.js in <tmpDir>/node_modules/postgres are genuinely UNPATCHED
      const stockEsmConn = readFileSync(
        join(unpatchedPgDir, "src/connection.js"),
        "utf8",
      );
      const stockCjsConn = readFileSync(
        join(unpatchedPgDir, "cjs/src/connection.js"),
        "utf8",
      );
      expect(stockEsmConn).toContain("const x = socket.write(chunk, fn)");
      expect(stockCjsConn).toContain("const x = socket.write(chunk, fn)");

      // Symlink peer/runtime dependencies into isolated <tmpDir>/node_modules
      for (const depName of ["drizzle-orm", "google-auth-library"]) {
        const target = resolvePackageRoot(depName);
        symlinkSync(target, join(tmpDir, "node_modules", depName), "dir");
      }

      // Control Server inside test process so child Node process can trigger real proxy RST/FIN cuts mid-flight
      const cutStats = { rstCuts: 0, finCuts: 0, socketsCut: 0 };
      const cutServer = Bun.serve({
        hostname: "127.0.0.1",
        port: 0,
        fetch(req) {
          const url = new URL(req.url);
          const mode = url.searchParams.get("mode") === "fin" ? "fin" : "rst";
          const n = proxy!.cutAll(mode);
          if (mode === "rst") cutStats.rstCuts++;
          else cutStats.finCuts++;
          cutStats.socketsCut += n;
          return Response.json({ cut: n, mode });
        },
      });

      try {
        const sharedWorkloadBody = `
async function runWorkload({ modeLabel, postgres, drizzle, createGateway, adapterMod, proxyUrl, directUrl, cutControlUrl }) {
  let uncaught = 0;
  let unhandled = 0;
  process.on("uncaughtException", (err) => {
    uncaught++;
    console.error("[" + modeLabel + "] UNCAUGHT EXCEPTION:", err);
  });
  process.on("unhandledRejection", (reason) => {
    unhandled++;
    console.error("[" + modeLabel + "] UNHANDLED REJECTION:", reason);
  });

  // Pass stock UNPATCHED drizzle(postgres(proxyUrl)) to createStores & createStateStore
  const rawSql = postgres(proxyUrl, {
    max: 6,
    connect_timeout: 5,
    backoff: () => 0.02,
  });
  if (rawSql.__simpPatchedPostgres) {
    throw new Error("Expected stock postgres client to be unpatched before createStores");
  }
  const db = drizzle(rawSql);
  const stores = adapterMod.createStores(db);
  const state = adapterMod.createStateStore(db);
  if (!db.$client || !db.$client.__simpPatchedPostgres) {
    throw new Error("Expected ensureSafeDrizzleDb to upgrade db.$client to vendored patched client");
  }
  if (db.session.client !== db.$client) {
    throw new Error("Expected db.session.client to match upgraded db.$client");
  }

  const secret = "packed-" + modeLabel + "-secret";
  const gateway = createGateway({
    stores,
    state,
    serverSecret: secret,
    fcm: { projectId: "packed-test" },
  });

  const regRes = await gateway.handle(
    new Request("http://localhost/devices", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "x-server-secret": secret,
      },
      body: JSON.stringify({ enabled: true, fcmToken: "tok-" + modeLabel }),
    }),
  );
  if (regRes.status !== 201) {
    throw new Error("Device registration failed with " + regRes.status);
  }
  const device = (await regRes.json()).data;

  await gateway.handle(
    new Request("http://localhost/webhooks", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "x-server-secret": secret,
      },
      body: JSON.stringify({
        deliveryUrl: "https://example.com/packed-" + modeLabel,
        signingSecret: "packed-wh-secret",
        events: ["message.received"],
      }),
    }),
  );

  let keepSending = true;
  let total200 = 0;
  let total500 = 0;

  // 6 concurrent receive-sms senders hammering Postgres through the cuttable TCP proxy
  const senders = Array.from({ length: 6 }, (_, workerIdx) =>
    (async () => {
      let seq = 0;
      while (keepSending) {
        seq++;
        try {
          const res = await gateway.handle(
            new Request("http://localhost/devices/" + device.id + "/receive-sms", {
              method: "POST",
              headers: {
                "Content-Type": "application/json",
                "x-api-key": device.apiKey,
              },
              body: JSON.stringify({
                sender: "+155500" + workerIdx + String(seq).padStart(4, "0"),
                message: modeLabel + " msg #" + workerIdx + "-" + seq,
                receivedAtInMillis: 1710000000000 + workerIdx * 100000 + seq,
              }),
            }),
          );
          if (res.status === 200) total200++;
          else total500++;
        } catch {
          total500++;
        }
      }
    })(),
  );

  // Trigger 8 real mid-flight TCP connection cuts (4 RST + 4 FIN) while all 6 senders are active
  for (let wave = 0; wave < 8; wave++) {
    await new Promise((r) => setTimeout(r, 90));
    const cutMode = wave % 2 === 0 ? "rst" : "fin";
    await fetch(cutControlUrl + "/cut?mode=" + cutMode);
  }
  await new Promise((r) => setTimeout(r, 120));
  keepSending = false;
  await Promise.all(senders);

  // Post-cut recovery check: all 6 fresh sends after cuts stop MUST succeed with 200 OK!
  for (let i = 0; i < 6; i++) {
    const recoveryRes = await gateway.handle(
      new Request("http://localhost/devices/" + device.id + "/receive-sms", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-api-key": device.apiKey,
        },
        body: JSON.stringify({
          sender: "+1555999" + String(i).padStart(4, "0"),
          message: modeLabel + " post-cut recovery #" + i,
          receivedAtInMillis: 1720000000000 + i,
        }),
      }),
    );
    if (recoveryRes.status !== 200) {
      throw new Error("Post-cut recovery receive-sms returned " + recoveryRes.status);
    }
    total200++;
  }

  // Also verify openPostgresAdapter & createPostgresClient exports work directly from packed tarball
  const opened = await adapterMod.openPostgresAdapter(directUrl, { max: 2 });
  if (!opened.sql.__simpPatchedPostgres) {
    throw new Error("openPostgresAdapter sql missing __simpPatchedPostgres");
  }
  const devRow = await opened.stores.devices.getById(device.id);
  const allMsgs = await opened.stores.sms.listByDevice(device.id, {
    type: "received",
    limit: 200,
  });
  if (!devRow || devRow.receivedSmsCount !== allMsgs.meta.total || devRow.receivedSmsCount < 6) {
    throw new Error(
      "Inconsistent receivedSmsCount (" +
        (devRow && devRow.receivedSmsCount) +
        ") vs stored rows (" +
        allMsgs.meta.total +
        ")",
    );
  }

  gateway.stop();
  await opened.sql.end({ timeout: 2 });
  await rawSql.end({ timeout: 2 });

  if (uncaught !== 0 || unhandled !== 0) {
    throw new Error("Detected uncaught=" + uncaught + ", unhandled=" + unhandled);
  }
  console.log(
    JSON.stringify({
      mode: modeLabel,
      uncaught,
      unhandled,
      total200,
      total500,
      persistedCount: devRow.receivedSmsCount,
    }),
  );
}
`;

        // 4A. Test ESM consumer importing from packed tarball (`import(...)`)
        const esmScriptPath = join(tmpDir, "run-esm.mjs");
        writeFileSync(
          esmScriptPath,
          `import postgres from "postgres";
import { drizzle } from "drizzle-orm/postgres-js";
import { createGateway } from "@brokeboiflex/simp";
import * as adapterMod from "@brokeboiflex/simp/adapters/drizzle";
${sharedWorkloadBody}
await runWorkload({
  modeLabel: "esm",
  postgres,
  drizzle,
  createGateway,
  adapterMod,
  proxyUrl: process.env.PROXY_DB_URL,
  directUrl: process.env.DIRECT_DB_URL,
  cutControlUrl: process.env.CUT_CONTROL_URL,
});
`,
          "utf8",
        );

        const esmRun = Bun.spawn(["node", esmScriptPath], {
          cwd: tmpDir,
          env: {
            ...process.env,
            PROXY_DB_URL: proxyDbUrl,
            DIRECT_DB_URL: directDbUrl,
            CUT_CONTROL_URL: cutServer.url.toString().replace(/\/$/, ""),
          },
          stdout: "pipe",
          stderr: "pipe",
        });
        const [esmExit, esmOut, esmErr] = await Promise.all([
          esmRun.exited,
          new Response(esmRun.stdout).text(),
          new Response(esmRun.stderr).text(),
        ]);
        if (esmExit !== 0) {
          throw new Error(
            `Node ESM packed cut test failed (${esmExit}):\nSTDOUT: ${esmOut}\nSTDERR: ${esmErr}`,
          );
        }
        const esmSummary = JSON.parse(esmOut.trim().split(/\r?\n/).pop()!);
        expect(esmSummary.mode).toBe("esm");
        expect(esmSummary.uncaught).toBe(0);
        expect(esmSummary.unhandled).toBe(0);
        expect(esmSummary.persistedCount).toBeGreaterThanOrEqual(6);

        // 4B. Test CommonJS consumer requiring from packed tarball (`require(...)`)
        const cjsScriptPath = join(tmpDir, "run-cjs.cjs");
        writeFileSync(
          cjsScriptPath,
          `const postgres = require("postgres");
const { drizzle } = require("drizzle-orm/postgres-js");
const { createGateway } = require("@brokeboiflex/simp");
const adapterMod = require("@brokeboiflex/simp/adapters/drizzle");
${sharedWorkloadBody}
runWorkload({
  modeLabel: "cjs",
  postgres,
  drizzle,
  createGateway,
  adapterMod,
  proxyUrl: process.env.PROXY_DB_URL,
  directUrl: process.env.DIRECT_DB_URL,
  cutControlUrl: process.env.CUT_CONTROL_URL,
}).catch((err) => {
  console.error(err);
  process.exit(1);
});
`,
          "utf8",
        );

        const cjsRun = Bun.spawn(["node", cjsScriptPath], {
          cwd: tmpDir,
          env: {
            ...process.env,
            PROXY_DB_URL: proxyDbUrl,
            DIRECT_DB_URL: directDbUrl,
            CUT_CONTROL_URL: cutServer.url.toString().replace(/\/$/, ""),
          },
          stdout: "pipe",
          stderr: "pipe",
        });
        const [cjsExit, cjsOut, cjsErr] = await Promise.all([
          cjsRun.exited,
          new Response(cjsRun.stdout).text(),
          new Response(cjsRun.stderr).text(),
        ]);
        if (cjsExit !== 0) {
          throw new Error(
            `Node CJS packed cut test failed (${cjsExit}):\nSTDOUT: ${cjsOut}\nSTDERR: ${cjsErr}`,
          );
        }
        const cjsSummary = JSON.parse(cjsOut.trim().split(/\r?\n/).pop()!);
        expect(cjsSummary.mode).toBe("cjs");
        expect(cjsSummary.uncaught).toBe(0);
        expect(cjsSummary.unhandled).toBe(0);
        expect(cjsSummary.persistedCount).toBeGreaterThanOrEqual(6);

        expect(cutStats.rstCuts).toBe(8);
        expect(cutStats.finCuts).toBe(8);
        expect(cutStats.socketsCut).toBeGreaterThan(0);
      } finally {
        await cutServer.stop(true);
      }
    } finally {
      await proxy?.close().catch(() => {});
      await adminSql
        .unsafe(
          `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
          [scratchDb],
        )
        .catch(() => {});
      await adminSql
        .unsafe(`DROP DATABASE IF EXISTS "${scratchDb}"`)
        .catch(() => {});
      await adminSql.end({ timeout: 2 }).catch(() => {});
      rmSync(tmpDir, { recursive: true, force: true });
    }
  },
  60_000,
);

test.skipIf(!HAS_LIVE_POSTGRES)(
  "2-gateway cross-process PostgreSQL test: 12s SELECT FOR UPDATE stall on simp_state across 16 concurrent sends never causes Gateway 2 to falsely mark Gateway 1's live SMS DISPATCH_INTERRUPTED, while genuinely crashed/uncommitted rows DO reconcile after 2s",
  async () => {
    const scratchDb = `simp_multigw_${crypto.randomUUID().replace(/-/g, "").slice(0, 12)}`;
    const adminSql = createPostgresClient(ADMIN_PG_URL, { max: 2 });
    const childProcs: Array<ReturnType<typeof Bun.spawn>> = [];
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    let gw2Adapter: Awaited<ReturnType<typeof openPostgresAdapter>> | undefined;
    let gateway2: ReturnType<typeof createGateway> | undefined;
    let lockerSql: ReturnType<typeof createPostgresClient> | undefined;
    let releaseExternalLock: (() => void) | undefined;

    try {
      await adminSql.unsafe(`CREATE DATABASE "${scratchDb}"`);
      const dbUrl = buildDbUrl(ADMIN_PG_URL, scratchDb);
      const setupSql = createPostgresClient(dbUrl, {
        max: 1,
        onnotice: () => {},
      });
      try {
        await setupSql.unsafe(readFileSync(SCHEMA_SQL_PATH, "utf8"));
      } finally {
        await setupSql.end({ timeout: 2 });
      }

      const secret = "multi-gateway-rolling-restart-secret";

      // Start Gateway 1 in a REAL separate OS process so Gateway 2 shares ZERO in-memory state with Gateway 1!
      const gw1ChildScript = `
import { openPostgresAdapter } from "./sdk/js/adapters/drizzle/index.ts";
import { createGateway, FcmClient } from "./sdk/js/src/index.ts";
import { serveBun } from "./sdk/js/src/hosts/bun.ts";

FcmClient.prototype.sendEach = async (msgs) => ({
  successCount: msgs.length,
  failureCount: 0,
  responses: msgs.map(() => ({ success: true, messageId: "fcm-wake-gw1" })),
});

const adapter = await openPostgresAdapter(process.env.TEST_DB_URL!, { max: 20 });
const gateway = createGateway({
  stores: adapter.stores,
  state: adapter.state,
  serverSecret: process.env.TEST_SECRET!,
  fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
});
const server = await serveBun(gateway, { hostname: "127.0.0.1", port: 0 });
console.log(String(server.url));

process.on("SIGTERM", async () => {
  gateway.stop();
  await server.stop(true);
  await adapter.sql.end({ timeout: 2 });
  process.exit(0);
});
`;
      const gw1Proc = Bun.spawn(["bun", "-e", gw1ChildScript], {
        cwd: REPO_ROOT,
        env: {
          ...process.env,
          TEST_DB_URL: dbUrl,
          TEST_SECRET: secret,
        },
        stdout: "pipe",
        stderr: "inherit",
      });
      childProcs.push(gw1Proc);

      const gw1Reader = gw1Proc.stdout.getReader();
      let gw1UrlBuf = "";
      while (!gw1UrlBuf.includes("\n")) {
        const { done, value } = await gw1Reader.read();
        if (done) throw new Error("Gateway 1 child exited before printing URL");
        gw1UrlBuf += new TextDecoder().decode(value);
      }
      gw1Reader.releaseLock();
      const gw1BaseUrl = gw1UrlBuf.split(/\r?\n/)[0]!.trim();

      // Start Gateway 2 in this process sharing the same PostgreSQL database
      gw2Adapter = await openPostgresAdapter(dbUrl, { max: 6 });
      const gw2FailedEvents: Array<{ smsId: string; errorCode: string | null }> = [];
      gateway2 = createGateway({
        stores: gw2Adapter.stores,
        state: gw2Adapter.state,
        serverSecret: secret,
        fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
        onEvent: (ev, sms) => {
          if (ev === "message.failed") {
            gw2FailedEvents.push({
              smsId: sms.id,
              errorCode: sms.errorCode ?? null,
            });
          }
        },
      });

      const gw2Req = (path: string, method = "GET", body?: unknown) =>
        gateway2!.handle(
          new Request(`http://localhost${path}`, {
            method,
            headers: {
              "Content-Type": "application/json",
              "x-server-secret": secret,
            },
            body: body === undefined ? undefined : JSON.stringify(body),
          }),
        );

      // Register device (commits `device:<id>` row into `simp_state`)
      const regRes = await fetch(new URL("/devices", gw1BaseUrl), {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-server-secret": secret,
        },
        body: JSON.stringify({
          enabled: true,
          fcmToken: "tok-multi-gw",
        }),
      });
      expect(regRes.status).toBe(201);
      const device = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;

      // External PostgreSQL session holds `SELECT ... FOR UPDATE` on `simp_state` (`id = 'device:<id>'`) for 4.5s!
      lockerSql = createPostgresClient(dbUrl, { max: 2 });
      let lockAcquiredResolve!: () => void;
      const lockAcquired = new Promise<void>((r) => {
        lockAcquiredResolve = r;
      });
      const holdGate = new Promise<void>((r) => {
        releaseExternalLock = r;
      });

      const lockTxPromise = lockerSql.begin(async (tx) => {
        await tx`INSERT INTO simp_state (id, data) VALUES (${"device:" + device.id}, '{}'::jsonb) ON CONFLICT (id) DO NOTHING`;
        const rows =
          await tx`SELECT id FROM simp_state WHERE id = ${"device:" + device.id} FOR UPDATE`;
        expect(rows).toHaveLength(1);
        lockAcquiredResolve();
        await holdGate;
      });
      lockTxPromise.catch(() => {});
      await lockAcquired;

      const holdStart = Date.now();
      // Gateway 1 receives 16 concurrent send-sms requests: inserts 16 pending Sms rows,
      // then blocks on `simp_state` FOR UPDATE for 12s!
      const CONCURRENT_SENDS = 16;
      const gw1SendPromises = Array.from({ length: CONCURRENT_SENDS }, (_, i) =>
        fetch(new URL(`/devices/${device.id}/send-sms`, gw1BaseUrl), {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-server-secret": secret,
          },
          body: JSON.stringify({
            message: `live cross-process SMS #${i} under 12s state lock`,
            recipients: [`+1555700${String(1100 + i)}`],
          }),
        }).then(
          (res) => ({ ok: true as const, res }),
          (err) => ({ ok: false as const, err }),
        ),
      );

      // Wait until Gateway 1 has committed all 16 `pending` Sms rows in Postgres while still blocked on `simp_state`
      let inFlightSmsIds: string[] = [];
      const rowAppearDeadline = Date.now() + 5_000;
      while (Date.now() < rowAppearDeadline) {
        const page = await gw2Adapter.stores.sms.listByDevice(device.id, {
          type: "sent",
          limit: 50,
        });
        if (page.data.length >= CONCURRENT_SENDS) {
          inFlightSmsIds = page.data.map((m) => m.id);
          break;
        }
        await Bun.sleep(40);
      }
      expect(inFlightSmsIds).toHaveLength(CONCURRENT_SENDS);
      const inFlightSmsId = inFlightSmsIds[0]!;

      // Prove Gateway 2 has ZERO in-memory knowledge of Gateway 1's dispatch,
      // while PostgreSQL advisory lock `hasActiveDispatch` reports `true`!
      expect(hasActiveSmsDispatch(device.id)).toBe(false);
      expect(isSmsDispatchInFlight(inFlightSmsId)).toBe(false);
      expect(await gw2Adapter.stores.sms.hasActiveDispatch!(device.id)).toBe(
        true,
      );

      // Hold the lock on `simp_state` until 12s total have elapsed (well past 5s and the 2.0s orphan threshold!),
      // with Gateway 2 sweeping repeatedly every 400ms throughout the entire 12s window!
      let sweepCount = 0;
      let checkedLockPast8s = false;
      while (Date.now() - holdStart < 12_000) {
        sweepCount++;
        const elapsed = Date.now() - holdStart;
        if (elapsed >= 8_500) {
          checkedLockPast8s = true;
          expect(
            await gw2Adapter.stores.sms.hasActiveDispatch!(device.id),
          ).toBe(true);
        }
        const listRes = await gw2Req(
          `/devices/${device.id}/messages?type=sent&limit=50`,
        );
        expect(listRes.status).toBe(200);
        const listBody = (await listRes.json()) as {
          data: {
            data: Array<{ id: string; status: string; errorCode: string | null }>;
          };
        };
        expect(listBody.data.data).toHaveLength(CONCURRENT_SENDS);
        for (const row of listBody.data.data) {
          expect(row.status).toBe("pending");
          expect(row.errorCode).toBeNull();
        }
        await Bun.sleep(400);
      }
      expect(sweepCount).toBeGreaterThanOrEqual(20);
      expect(checkedLockPast8s).toBe(true);

      // Release the 12s external lock -> all 16 of Gateway 1's send-sms requests commit & finish cleanly with 200 OK!
      releaseExternalLock();
      await lockTxPromise;

      const gw1SendResList = await Promise.all(gw1SendPromises);
      const committedIds = new Set<string>();
      for (const item of gw1SendResList) {
        if (!item.ok) throw item.err;
        const gw1SendRes = item.res;
        expect(gw1SendRes.status).toBe(200);
        const gw1Sent = ((await gw1SendRes.json()) as any).data;
        expect(gw1Sent.smsIds).toHaveLength(1);
        committedIds.add(gw1Sent.smsIds[0]);
      }
      expect(committedIds.size).toBe(CONCURRENT_SENDS);

      // Verify Gateway 1 immediately released its advisory lock and holds 0 idle advisory locks!
      expect(await gw2Adapter.stores.sms.hasActiveDispatch!(device.id)).toBe(
        false,
      );
      const remainingAdvisoryLocks =
        await lockerSql`SELECT count(*)::int AS c FROM pg_locks WHERE locktype = 'advisory' AND database = (SELECT oid FROM pg_database WHERE datname = current_database())`;
      expect(remainingAdvisoryLocks[0]?.c).toBe(0);

      // Gateway 2 sweeps again after lock release: SMS MUST still be pending (command is committed in simp_state)!
      const postCommitCheck = await gw2Req(
        `/devices/${device.id}/sms/${inFlightSmsId}`,
      );
      expect(((await postCommitCheck.json()) as any).data.status).toBe(
        "pending",
      );
      expect(gw2FailedEvents).toHaveLength(0);

      // Now simulate a real SIGKILL process crash mid-dispatch:
      // Spawn a worker that acquires `acquireDispatchGuard`, inserts a `pending` SENT SMS row, prints the smsId,
      // and hangs before queueing a command — then SIGKILL it and verify Postgres releases the advisory lock
      // AND Gateway 2 reconciles the orphaned row to DISPATCH_INTERRUPTED after the 2s grace window!
      const crashChildScript = `
import { openPostgresAdapter } from "./sdk/js/adapters/drizzle/index.ts";
const adapter = await openPostgresAdapter(process.env.TEST_DB_URL!, { max: 4 });
const release = await adapter.stores.sms.acquireDispatchGuard!(process.env.DEVICE_ID!);
const created = await adapter.stores.sms.createBatchWithMessages!(
  {
    deviceId: process.env.DEVICE_ID!,
    message: "crashed mid-send before command commit",
    recipientCount: 1,
    recipientPreview: "+15557009999",
  },
  [
    {
      deviceId: process.env.DEVICE_ID!,
      message: "crashed mid-send before command commit",
      type: "SENT",
      recipient: "+15557009999",
      status: "pending",
      requestedAt: new Date(),
    },
  ],
);
console.log(JSON.stringify({ batchId: created.batch.id, smsId: created.messages[0]!.id }));
// Hang holding the advisory lock until parent sends SIGKILL
setInterval(() => {}, 60_000);
void release;
`;
      const crashProc = Bun.spawn(["bun", "-e", crashChildScript], {
        cwd: REPO_ROOT,
        env: {
          ...process.env,
          TEST_DB_URL: dbUrl,
          DEVICE_ID: device.id,
        },
        stdout: "pipe",
        stderr: "inherit",
      });
      childProcs.push(crashProc);

      const crashReader = crashProc.stdout.getReader();
      let crashLineBuf = "";
      while (!crashLineBuf.includes("\n")) {
        const { done, value } = await crashReader.read();
        if (done) throw new Error("Crash worker exited unexpectedly");
        crashLineBuf += new TextDecoder().decode(value);
      }
      crashReader.releaseLock();
      const crashed = JSON.parse(crashLineBuf.split(/\r?\n/)[0]!.trim()) as {
        batchId: string;
        smsId: string;
      };

      // Before SIGKILL, Gateway 2 sees the cross-process advisory lock is active
      expect(await gw2Adapter.stores.sms.hasActiveDispatch!(device.id)).toBe(
        true,
      );

      // Kill the worker with SIGKILL (simulating hard OOM/kernel crash)
      crashProc.kill("SIGKILL");
      await crashProc.exited;

      // PostgreSQL cleans up the killed backend's session advisory lock
      const unlockDeadline = Date.now() + 2_000;
      while (
        (await gw2Adapter.stores.sms.hasActiveDispatch!(device.id)) &&
        Date.now() < unlockDeadline
      ) {
        await Bun.sleep(25);
      }
      expect(await gw2Adapter.stores.sms.hasActiveDispatch!(device.id)).toBe(
        false,
      );

      // Wait past the 2s orphan grace window, then sweep via Gateway 2
      await Bun.sleep(2_200);
      const crashedBatchRes = await gw2Req(
        `/devices/${device.id}/sms-batch/${crashed.batchId}`,
      );
      expect(crashedBatchRes.status).toBe(200);
      const crashedBatchData = ((await crashedBatchRes.json()) as any).data;
      expect(crashedBatchData.batch.status).toBe("failed");
      expect(crashedBatchData.batch.failureCount).toBe(1);
      expect(crashedBatchData.messages[0].id).toBe(crashed.smsId);
      expect(crashedBatchData.messages[0].status).toBe("failed");
      expect(crashedBatchData.messages[0].errorCode).toBe(
        "DISPATCH_INTERRUPTED",
      );
      expect(gw2FailedEvents).toEqual([
        { smsId: crashed.smsId, errorCode: "DISPATCH_INTERRUPTED" },
      ]);

      // Meanwhile Gateway 1's legitimate command-backed SMS is STILL pending and untouched!
      const stillValidRes = await gw2Req(
        `/devices/${device.id}/sms/${inFlightSmsId}`,
      );
      expect(((await stillValidRes.json()) as any).data.status).toBe("pending");

      // Also directly verify filterOrphanSmsIds's SELECT ... FOR UPDATE barrier:
      // While a concurrent transaction holds FOR UPDATE on `simp_state` (`device:<id>`) and commits
      // a newly queued `sms.send` command before releasing, `gateway2.control.filterOrphanSmsIds`
      // waits behind the row lock and returns `[]` (0 false orphans)!
      const delayedCmdSmsId = crypto.randomUUID();
      let lock2Ready!: () => void;
      const lock2Acquired = new Promise<void>((r) => {
        lock2Ready = r;
      });
      const lateCommitTx = lockerSql.begin(async (tx) => {
        const [stRow] =
          await tx`SELECT data FROM simp_state WHERE id = ${"device:" + device.id} FOR UPDATE`;
        lock2Ready();
        await Bun.sleep(350);
        const nextData = structuredClone(
          (stRow?.data ?? {}) as Record<string, any>,
        );
        nextData.commands ??= [];
        nextData.commands.push({
          version: 1,
          id: crypto.randomUUID(),
          deviceId: device.id,
          type: "sms.send",
          scope: "sms",
          params: {
            smsId: delayedCmdSmsId,
            smsBatchId: crypto.randomUUID(),
            message: "committed right before lock release",
            recipients: ["+15557002222"],
          },
          idempotencyKey: `sms:${delayedCmdSmsId}`,
          createdAt: Date.now(),
          expiresAt: Date.now() + 86400000,
          status: "pending",
        });
        await tx`UPDATE simp_state SET data = ${lockerSql!.json(nextData)} WHERE id = ${"device:" + device.id}`;
      });
      await lock2Acquired;
      // Unlocked read sees prelimOrphans = [delayedCmdSmsId], then locked re-check blocks on FOR UPDATE
      // until lateCommitTx commits, and returns []!
      const filteredAfterWait = await gateway2.control.filterOrphanSmsIds(
        device.id,
        [delayedCmdSmsId],
      );
      await lateCommitTx;
      expect(filteredAfterWait).toEqual([]);
    } finally {
      releaseExternalLock?.();
      fcmSpy.mockRestore();
      gateway2?.stop();
      for (const p of childProcs) {
        try {
          p.kill("SIGKILL");
        } catch {
          // Already exited.
        }
        await p.exited.catch(() => {});
      }
      await lockerSql?.end({ timeout: 2 }).catch(() => {});
      await gw2Adapter?.sql.end({ timeout: 2 }).catch(() => {});
      await adminSql
        .unsafe(
          `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
          [scratchDb],
        )
        .catch(() => {});
      await adminSql
        .unsafe(`DROP DATABASE IF EXISTS "${scratchDb}"`)
        .catch(() => {});
      await adminSql.end({ timeout: 2 }).catch(() => {});
    }
  },
  60_000,
);

interface BlackholeTcpProxy {
  port: number;
  blackholeClientsAndDropUpstreams: () => number;
  restoreAndRstClients: () => number;
  close: () => Promise<void>;
}

async function startBlackholeTcpProxy(
  targetHost: string,
  targetPort: number,
): Promise<BlackholeTcpProxy> {
  let blackholed = false;
  const pairs = new Set<{
    client: net.Socket;
    upstream: net.Socket | null;
  }>();

  const destroyWithRst = (sock: net.Socket | null) => {
    if (!sock) return;
    try {
      sock.setNoDelay(true);
      if (typeof sock.resetAndDestroy === "function") {
        sock.resetAndDestroy();
      } else {
        sock.destroy();
      }
    } catch {
      sock.destroy();
    }
  };

  const server = net.createServer((client) => {
    client.setNoDelay(true);
    if (blackholed) {
      // Accept TCP handshake, then blackhole all bytes silently without opening upstream.
      const pair = { client, upstream: null };
      pairs.add(pair);
      client.on("data", () => {});
      client.on("error", () => pairs.delete(pair));
      client.on("close", () => pairs.delete(pair));
      return;
    }

    const upstream = net.connect(targetPort, targetHost);
    upstream.setNoDelay(true);
    const pair: { client: net.Socket; upstream: net.Socket | null } = {
      client,
      upstream,
    };
    pairs.add(pair);

    client.on("data", (chunk) => {
      if (!blackholed && pair.upstream && !pair.upstream.destroyed) {
        pair.upstream.write(chunk);
      }
    });
    upstream.on("data", (chunk) => {
      if (!blackholed && !client.destroyed) {
        client.write(chunk);
      }
    });

    client.on("error", () => {
      pairs.delete(pair);
      pair.upstream?.destroy();
    });
    client.on("close", () => {
      pairs.delete(pair);
      pair.upstream?.destroy();
    });
    upstream.on("error", () => {
      if (!blackholed) {
        pairs.delete(pair);
        client.destroy();
      }
    });
    upstream.on("close", () => {
      if (!blackholed) {
        pairs.delete(pair);
        client.destroy();
      }
    });
  });

  await new Promise<void>((res, rej) => {
    server.once("error", rej);
    server.listen(0, "127.0.0.1", () => res());
  });
  const port = (server.address() as net.AddressInfo).port;

  return {
    port,
    blackholeClientsAndDropUpstreams() {
      blackholed = true;
      let dropped = 0;
      for (const pair of pairs) {
        if (pair.upstream) {
          dropped++;
          const up = pair.upstream;
          pair.upstream = null;
          destroyWithRst(up);
        }
      }
      return dropped;
    },
    restoreAndRstClients() {
      blackholed = false;
      const snapshot = [...pairs];
      pairs.clear();
      for (const pair of snapshot) {
        destroyWithRst(pair.upstream);
        destroyWithRst(pair.client);
      }
      return snapshot.length;
    },
    async close() {
      blackholed = false;
      for (const pair of pairs) {
        pair.upstream?.destroy();
        pair.client.destroy();
      }
      pairs.clear();
      await new Promise<void>((res) => server.close(() => res()));
    },
  };
}

test.skipIf(!HAS_LIVE_POSTGRES)(
  "R13 compound fault #1: guard session killed via pg_terminate_backend during 5s simp_state lock with 16 concurrent sends + Gateway 2 sweeping produces 0 false failures",
  async () => {
    const scratchDb = `simp_ts_w13_guard_${crypto.randomUUID().replace(/-/g, "").slice(0, 10)}`;
    const adminSql = createPostgresClient(ADMIN_PG_URL, { max: 2 });
    const childProcs: Array<ReturnType<typeof Bun.spawn>> = [];
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    let gw2Adapter: Awaited<ReturnType<typeof openPostgresAdapter>> | undefined;
    let gateway2: ReturnType<typeof createGateway> | undefined;
    let lockerSql: ReturnType<typeof createPostgresClient> | undefined;
    let releaseExternalLock: (() => void) | undefined;

    try {
      await adminSql.unsafe(`CREATE DATABASE "${scratchDb}"`);
      const dbUrl = buildDbUrl(ADMIN_PG_URL, scratchDb);
      const setupSql = createPostgresClient(dbUrl, {
        max: 1,
        onnotice: () => {},
      });
      try {
        await setupSql.unsafe(readFileSync(SCHEMA_SQL_PATH, "utf8"));
      } finally {
        await setupSql.end({ timeout: 2 });
      }

      const secret = "r13-guard-kill-secret";
      const gw1ChildScript = `
import { openPostgresAdapter } from "./sdk/js/adapters/drizzle/index.ts";
import { createGateway, FcmClient } from "./sdk/js/src/index.ts";
import { serveBun } from "./sdk/js/src/hosts/bun.ts";

FcmClient.prototype.sendEach = async (msgs) => ({
  successCount: msgs.length,
  failureCount: 0,
  responses: msgs.map(() => ({ success: true, messageId: "fcm-wake-gw1" })),
});

const adapter = await openPostgresAdapter(process.env.TEST_DB_URL!, { max: 24 });
const gateway = createGateway({
  stores: adapter.stores,
  state: adapter.state,
  serverSecret: process.env.TEST_SECRET!,
  fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
});
const server = await serveBun(gateway, { hostname: "127.0.0.1", port: 0 });
console.log(String(server.url));

process.on("SIGTERM", async () => {
  gateway.stop();
  await server.stop(true);
  await adapter.sql.end({ timeout: 2 });
  process.exit(0);
});
`;
      const gw1Proc = Bun.spawn(["bun", "-e", gw1ChildScript], {
        cwd: REPO_ROOT,
        env: { ...process.env, TEST_DB_URL: dbUrl, TEST_SECRET: secret },
        stdout: "pipe",
        stderr: "inherit",
      });
      childProcs.push(gw1Proc);

      const gw1Reader = gw1Proc.stdout.getReader();
      let gw1UrlBuf = "";
      while (!gw1UrlBuf.includes("\n")) {
        const { done, value } = await gw1Reader.read();
        if (done) throw new Error("GW1 exited early");
        gw1UrlBuf += new TextDecoder().decode(value);
      }
      gw1Reader.releaseLock();
      const gw1BaseUrl = gw1UrlBuf.split(/\r?\n/)[0]!.trim();

      gw2Adapter = await openPostgresAdapter(dbUrl, { max: 6 });
      const gw2FailedEvents: string[] = [];
      gateway2 = createGateway({
        stores: gw2Adapter.stores,
        state: gw2Adapter.state,
        serverSecret: secret,
        fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
        onEvent: (ev, sms) => {
          if (ev === "message.failed") gw2FailedEvents.push(sms.id);
        },
      });
      const gw2Req = (path: string) =>
        gateway2!.handle(
          new Request(`http://localhost${path}`, {
            headers: { "x-server-secret": secret },
          }),
        );

      const regRes = await fetch(new URL("/devices", gw1BaseUrl), {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-server-secret": secret,
        },
        body: JSON.stringify({ enabled: true, fcmToken: "tok-r13-guard" }),
      });
      expect(regRes.status).toBe(201);
      const device = ((await regRes.json()) as any).data;

      lockerSql = createPostgresClient(dbUrl, { max: 2 });
      let lockReady!: () => void;
      const lockAcquired = new Promise<void>((r) => {
        lockReady = r;
      });
      const holdGate = new Promise<void>((r) => {
        releaseExternalLock = r;
      });
      const lockTx = lockerSql.begin(async (tx) => {
        await tx`SELECT id FROM simp_state WHERE id = ${"device:" + device.id} FOR UPDATE`;
        lockReady();
        await holdGate;
      });
      await lockAcquired;

      const CONCURRENT_SENDS = 16;
      const sendPromises = Array.from({ length: CONCURRENT_SENDS }, (_, i) =>
        fetch(new URL(`/devices/${device.id}/send-sms`, gw1BaseUrl), {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-server-secret": secret,
          },
          body: JSON.stringify({
            message: `r13 guard-kill sms #${i}`,
            recipients: [`+1555810${String(1000 + i)}`],
          }),
        }),
      );

      const appearDeadline = Date.now() + 5_000;
      while (Date.now() < appearDeadline) {
        const listed = await gw2Adapter.stores.sms.listByDevice(device.id, {
          type: "sent",
          limit: 50,
        });
        if (listed.data.length === CONCURRENT_SENDS) break;
        await Bun.sleep(30);
      }

      const holdStart = Date.now();
      let killedGuardSessions = 0;
      let sweeps = 0;
      while (Date.now() - holdStart < 5_400) {
        const elapsed = Date.now() - holdStart;
        // Kill the idle session-level advisory guard backend twice during the 5.4s lock window!
        if (
          (elapsed >= 600 && killedGuardSessions === 0) ||
          (elapsed >= 2_800 && killedGuardSessions === 1)
        ) {
          const killed = await lockerSql.unsafe(
            `SELECT pg_terminate_backend(l.pid)
             FROM pg_locks l
             JOIN pg_stat_activity a ON a.pid = l.pid
             WHERE l.locktype = 'advisory'
               AND l.mode = 'ShareLock'
               AND l.objsubid = 2
               AND a.datname = $1
               AND a.state = 'idle'`,
            [scratchDb],
          );
          expect(killed.length).toBeGreaterThanOrEqual(1);
          killedGuardSessions++;
        }

        // Even immediately after killing the session guard, xact advisory locks + 150ms keeper keep dispatch active!
        expect(await gw2Adapter.stores.sms.hasActiveDispatch!(device.id)).toBe(
          true,
        );

        const sweepRes = await gw2Req(
          `/devices/${device.id}/messages?type=sent&limit=50`,
        );
        expect(sweepRes.status).toBe(200);
        const rows = ((await sweepRes.json()) as any).data.data;
        expect(rows).toHaveLength(CONCURRENT_SENDS);
        for (const row of rows) {
          expect(row.status).toBe("pending");
          expect(row.errorCode).toBeNull();
        }
        sweeps++;
        await Bun.sleep(220);
      }

      expect(killedGuardSessions).toBe(2);
      expect(sweeps).toBeGreaterThanOrEqual(15);

      releaseExternalLock!();
      await lockTx;

      const responses = await Promise.all(sendPromises);
      for (const res of responses) {
        expect(res.status).toBe(200);
      }
      expect(gw2FailedEvents).toHaveLength(0);
      expect(await gateway2.control.pending(device.id)).toHaveLength(
        CONCURRENT_SENDS,
      );
      expect(await gw2Adapter.stores.sms.hasActiveDispatch!(device.id)).toBe(
        false,
      );
    } finally {
      releaseExternalLock?.();
      fcmSpy.mockRestore();
      gateway2?.stop();
      for (const p of childProcs) {
        try {
          p.kill("SIGKILL");
        } catch {}
        await p.exited.catch(() => {});
      }
      await lockerSql?.end({ timeout: 2 }).catch(() => {});
      await gw2Adapter?.sql.end({ timeout: 2 }).catch(() => {});
      await adminSql
        .unsafe(
          `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
          [scratchDb],
        )
        .catch(() => {});
      await adminSql
        .unsafe(`DROP DATABASE IF EXISTS "${scratchDb}"`)
        .catch(() => {});
      await adminSql.end({ timeout: 2 }).catch(() => {});
    }
  },
  60_000,
);

test.skipIf(!HAS_LIVE_POSTGRES)(
  "R13 compound fault #2: ALL Gateway 1 DB connections reset mid-flight during 5s simp_state lock with 16 concurrent sends + Gateway 2 sweeping produces 0 sent-while-failed and 0 false failures",
  async () => {
    const scratchDb = `simp_ts_w13_rst_${crypto.randomUUID().replace(/-/g, "").slice(0, 10)}`;
    const adminSql = createPostgresClient(ADMIN_PG_URL, { max: 2 });
    const childProcs: Array<ReturnType<typeof Bun.spawn>> = [];
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    let proxy: CuttableTcpProxy | undefined;
    let gw2Adapter: Awaited<ReturnType<typeof openPostgresAdapter>> | undefined;
    let gateway2: ReturnType<typeof createGateway> | undefined;
    let lockerSql: ReturnType<typeof createPostgresClient> | undefined;
    let releaseExternalLock: (() => void) | undefined;

    try {
      await adminSql.unsafe(`CREATE DATABASE "${scratchDb}"`);
      const directDbUrl = buildDbUrl(ADMIN_PG_URL, scratchDb);
      const setupSql = createPostgresClient(directDbUrl, {
        max: 1,
        onnotice: () => {},
      });
      try {
        await setupSql.unsafe(readFileSync(SCHEMA_SQL_PATH, "utf8"));
      } finally {
        await setupSql.end({ timeout: 2 });
      }

      const dbUrlObj = new URL(directDbUrl);
      proxy = await startCuttableTcpProxy(
        dbUrlObj.hostname || "127.0.0.1",
        Number(dbUrlObj.port || 5432),
      );
      const gw1ProxyDbUrlObj = new URL(directDbUrl);
      gw1ProxyDbUrlObj.hostname = "127.0.0.1";
      gw1ProxyDbUrlObj.port = String(proxy.port);
      const gw1ProxyDbUrl = gw1ProxyDbUrlObj.toString();

      const secret = "r13-all-conn-reset-secret";
      const gw1ChildScript = `
import { openPostgresAdapter } from "./sdk/js/adapters/drizzle/index.ts";
import { createGateway, FcmClient } from "./sdk/js/src/index.ts";
import { serveBun } from "./sdk/js/src/hosts/bun.ts";

FcmClient.prototype.sendEach = async (msgs) => ({
  successCount: msgs.length,
  failureCount: 0,
  responses: msgs.map(() => ({ success: true, messageId: "fcm-wake-gw1" })),
});

const adapter = await openPostgresAdapter(process.env.TEST_DB_URL!, {
  max: 24,
  backoff: () => 0.02,
});
const gateway = createGateway({
  stores: adapter.stores,
  state: adapter.state,
  serverSecret: process.env.TEST_SECRET!,
  fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
});
const server = await serveBun(gateway, { hostname: "127.0.0.1", port: 0 });
console.log(String(server.url));

process.on("SIGTERM", async () => {
  gateway.stop();
  await server.stop(true);
  await adapter.sql.end({ timeout: 2 });
  process.exit(0);
});
`;
      const gw1Proc = Bun.spawn(["bun", "-e", gw1ChildScript], {
        cwd: REPO_ROOT,
        env: {
          ...process.env,
          TEST_DB_URL: gw1ProxyDbUrl,
          TEST_SECRET: secret,
        },
        stdout: "pipe",
        stderr: "inherit",
      });
      childProcs.push(gw1Proc);

      const gw1Reader = gw1Proc.stdout.getReader();
      let gw1UrlBuf = "";
      while (!gw1UrlBuf.includes("\n")) {
        const { done, value } = await gw1Reader.read();
        if (done) throw new Error("GW1 exited early");
        gw1UrlBuf += new TextDecoder().decode(value);
      }
      gw1Reader.releaseLock();
      const gw1BaseUrl = gw1UrlBuf.split(/\r?\n/)[0]!.trim();

      // Gateway 2 talks DIRECTLY to Postgres (unaffected by Gateway 1's proxy reset)
      gw2Adapter = await openPostgresAdapter(directDbUrl, { max: 6 });
      gateway2 = createGateway({
        stores: gw2Adapter.stores,
        state: gw2Adapter.state,
        serverSecret: secret,
        fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
      });
      const gw2Req = (path: string) =>
        gateway2!.handle(
          new Request(`http://localhost${path}`, {
            headers: { "x-server-secret": secret },
          }),
        );

      const regRes = await fetch(new URL("/devices", gw1BaseUrl), {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-server-secret": secret,
        },
        body: JSON.stringify({ enabled: true, fcmToken: "tok-r13-rst" }),
      });
      expect(regRes.status).toBe(201);
      const device = ((await regRes.json()) as any).data;

      lockerSql = createPostgresClient(directDbUrl, { max: 2 });
      let lockReady!: () => void;
      const lockAcquired = new Promise<void>((r) => {
        lockReady = r;
      });
      const holdGate = new Promise<void>((r) => {
        releaseExternalLock = r;
      });
      const lockTx = lockerSql.begin(async (tx) => {
        await tx`SELECT id FROM simp_state WHERE id = ${"device:" + device.id} FOR UPDATE`;
        lockReady();
        await holdGate;
      });
      await lockAcquired;

      const CONCURRENT_SENDS = 16;
      const sendPromises = Array.from({ length: CONCURRENT_SENDS }, (_, i) =>
        fetch(new URL(`/devices/${device.id}/send-sms`, gw1BaseUrl), {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-server-secret": secret,
          },
          body: JSON.stringify({
            message: `r13 all-conn-rst sms #${i}`,
            recipients: [`+1555820${String(1000 + i)}`],
          }),
        }),
      );

      const appearDeadline = Date.now() + 5_000;
      while (Date.now() < appearDeadline) {
        const listed = await gw2Adapter.stores.sms.listByDevice(device.id, {
          type: "sent",
          limit: 50,
        });
        if (listed.data.length === CONCURRENT_SENDS) break;
        await Bun.sleep(30);
      }

      const holdStart = Date.now();
      let didCutAll = false;
      while (Date.now() - holdStart < 5_200) {
        const elapsed = Date.now() - holdStart;
        if (!didCutAll && elapsed >= 2_600) {
          didCutAll = true;
          // Reset ALL Gateway 1 DB sockets (both lockSql and all 16 in-flight tx connections) after 2.6s!
          const cutCount = proxy.cutAll("rst");
          expect(cutCount).toBeGreaterThanOrEqual(2);
        }
        const sweepRes = await gw2Req(
          `/devices/${device.id}/messages?type=sent&limit=50`,
        );
        expect(sweepRes.status).toBe(200);
        await Bun.sleep(150);
      }
      expect(didCutAll).toBe(true);

      releaseExternalLock!();
      await lockTx;

      const responses = await Promise.all(sendPromises);
      let okCount = 0;
      for (const res of responses) {
        expect([200, 500]).toContain(res.status);
        if (res.status === 200) okCount++;
      }

      // Sweep once more via Gateway 2 and verify ZERO sent-while-failed discrepancies!
      const finalSweep = await gw2Req(
        `/devices/${device.id}/messages?type=sent&limit=50`,
      );
      expect(finalSweep.status).toBe(200);
      const finalRows: Array<{ id: string; status: string }> = (
        (await finalSweep.json()) as any
      ).data.data;
      expect(finalRows).toHaveLength(CONCURRENT_SENDS);

      const pendingDeliveries = await gateway2.control.pending(device.id);
      const queuedSmsIds = new Set(
        pendingDeliveries.map((d) => {
          const env = JSON.parse(
            Buffer.from(d.payload, "base64url").toString("utf8"),
          );
          return String(env.params.smsId).toLowerCase();
        }),
      );

      let sentWhileFailed = 0;
      for (const row of finalRows) {
        const id = row.id.toLowerCase();
        if (row.status === "failed" && queuedSmsIds.has(id)) {
          sentWhileFailed++;
        }
      }
      expect(sentWhileFailed).toBe(0);
      expect(okCount).toBe(CONCURRENT_SENDS);
      expect(queuedSmsIds.size).toBe(CONCURRENT_SENDS);
    } finally {
      releaseExternalLock?.();
      fcmSpy.mockRestore();
      gateway2?.stop();
      for (const p of childProcs) {
        try {
          p.kill("SIGKILL");
        } catch {}
        await p.exited.catch(() => {});
      }
      await lockerSql?.end({ timeout: 2 }).catch(() => {});
      await gw2Adapter?.sql.end({ timeout: 2 }).catch(() => {});
      await proxy?.close().catch(() => {});
      await adminSql
        .unsafe(
          `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
          [scratchDb],
        )
        .catch(() => {});
      await adminSql
        .unsafe(`DROP DATABASE IF EXISTS "${scratchDb}"`)
        .catch(() => {});
      await adminSql.end({ timeout: 2 }).catch(() => {});
    }
  },
  60_000,
);

test.skipIf(!HAS_LIVE_POSTGRES)(
  "R13 compound fault #3 + storage-fault 500 + 1,000-command idempotency + unpaired drain: 8s TCP proxy blackhole + TCP RST on Gateway 1 while Gateway 2 sweeps produces 0 sent-while-failed and HTTP 500 (never 400)",
  async () => {
    const scratchDb = `simp_ts_w13_bh_${crypto.randomUUID().replace(/-/g, "").slice(0, 10)}`;
    const adminSql = createPostgresClient(ADMIN_PG_URL, { max: 2 });
    const childProcs: Array<ReturnType<typeof Bun.spawn>> = [];
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-wake" })),
      }),
    );

    let bhProxy: BlackholeTcpProxy | undefined;
    let gw2Adapter: Awaited<ReturnType<typeof openPostgresAdapter>> | undefined;
    let gateway2: ReturnType<typeof createGateway> | undefined;
    let lockerSql: ReturnType<typeof createPostgresClient> | undefined;
    let releaseExternalLock: (() => void) | undefined;

    try {
      await adminSql.unsafe(`CREATE DATABASE "${scratchDb}"`);
      const directDbUrl = buildDbUrl(ADMIN_PG_URL, scratchDb);
      const setupSql = createPostgresClient(directDbUrl, {
        max: 1,
        onnotice: () => {},
      });
      try {
        await setupSql.unsafe(readFileSync(SCHEMA_SQL_PATH, "utf8"));
      } finally {
        await setupSql.end({ timeout: 2 });
      }

      // Verify devices_api_key_hash_idx exists in applied schema.sql
      const idxCheckSql = createPostgresClient(directDbUrl, { max: 1 });
      try {
        const idxRows = await idxCheckSql`
          SELECT indexname FROM pg_indexes
          WHERE tablename = 'devices' AND indexname = 'devices_api_key_hash_idx'
        `;
        expect(idxRows).toHaveLength(1);
      } finally {
        await idxCheckSql.end({ timeout: 2 });
      }

      const dbUrlObj = new URL(directDbUrl);
      bhProxy = await startBlackholeTcpProxy(
        dbUrlObj.hostname || "127.0.0.1",
        Number(dbUrlObj.port || 5432),
      );
      const gw1BhUrlObj = new URL(directDbUrl);
      gw1BhUrlObj.hostname = "127.0.0.1";
      gw1BhUrlObj.port = String(bhProxy.port);
      const gw1BhDbUrl = gw1BhUrlObj.toString();

      const secret = "r13-blackhole-secret";
      const gw1ChildScript = `
import { openPostgresAdapter } from "./sdk/js/adapters/drizzle/index.ts";
import { createGateway, FcmClient } from "./sdk/js/src/index.ts";
import { serveBun } from "./sdk/js/src/hosts/bun.ts";

FcmClient.prototype.sendEach = async (msgs) => ({
  successCount: msgs.length,
  failureCount: 0,
  responses: msgs.map(() => ({ success: true, messageId: "fcm-wake-gw1" })),
});

const adapter = await openPostgresAdapter(process.env.TEST_DB_URL!, {
  max: 24,
  connect_timeout: 2,
  backoff: () => 0.02,
});
const gateway = createGateway({
  stores: adapter.stores,
  state: adapter.state,
  serverSecret: process.env.TEST_SECRET!,
  fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
});
const server = await serveBun(gateway, { hostname: "127.0.0.1", port: 0 });
console.log(String(server.url));

process.on("SIGTERM", async () => {
  gateway.stop();
  await server.stop(true);
  await adapter.sql.end({ timeout: 2 });
  process.exit(0);
});
`;
      const gw1Proc = Bun.spawn(["bun", "-e", gw1ChildScript], {
        cwd: REPO_ROOT,
        env: { ...process.env, TEST_DB_URL: gw1BhDbUrl, TEST_SECRET: secret },
        stdout: "pipe",
        stderr: "inherit",
      });
      childProcs.push(gw1Proc);

      const gw1Reader = gw1Proc.stdout.getReader();
      let gw1UrlBuf = "";
      while (!gw1UrlBuf.includes("\n")) {
        const { done, value } = await gw1Reader.read();
        if (done) throw new Error("GW1 exited early");
        gw1UrlBuf += new TextDecoder().decode(value);
      }
      gw1Reader.releaseLock();
      const gw1BaseUrl = gw1UrlBuf.split(/\r?\n/)[0]!.trim();

      gw2Adapter = await openPostgresAdapter(directDbUrl, { max: 6 });
      gateway2 = createGateway({
        stores: gw2Adapter.stores,
        state: gw2Adapter.state,
        serverSecret: secret,
        fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
      });
      const gw2Req = (path: string, method = "GET", body?: unknown) =>
        gateway2!.handle(
          new Request(`http://localhost${path}`, {
            method,
            headers: {
              "Content-Type": "application/json",
              "x-server-secret": secret,
            },
            body: body === undefined ? undefined : JSON.stringify(body),
          }),
        );

      const regRes = await fetch(new URL("/devices", gw1BaseUrl), {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-server-secret": secret,
        },
        body: JSON.stringify({ enabled: true, fcmToken: "tok-r13-bh" }),
      });
      expect(regRes.status).toBe(201);
      const device = ((await regRes.json()) as any).data;

      // Hold simp_state briefly until all 8 concurrent sends persist their pending Sms rows and enter submitBatch
      lockerSql = createPostgresClient(directDbUrl, { max: 2 });
      let lockReady!: () => void;
      const lockAcquired = new Promise<void>((r) => {
        lockReady = r;
      });
      const holdGate = new Promise<void>((r) => {
        releaseExternalLock = r;
      });
      const lockTx = lockerSql.begin(async (tx) => {
        await tx`SELECT id FROM simp_state WHERE id = ${"device:" + device.id} FOR UPDATE`;
        lockReady();
        await holdGate;
      });
      await lockAcquired;

      const CONCURRENT_SENDS = 8;
      const sendPromises = Array.from({ length: CONCURRENT_SENDS }, (_, i) =>
        fetch(new URL(`/devices/${device.id}/send-sms`, gw1BaseUrl), {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-server-secret": secret,
          },
          body: JSON.stringify({
            message: `r13 8s-blackhole sms #${i}`,
            recipients: [`+1555830${String(1000 + i)}`],
          }),
        }),
      );

      const appearDeadline = Date.now() + 5_000;
      while (Date.now() < appearDeadline) {
        const listed = await gw2Adapter.stores.sms.listByDevice(device.id, {
          type: "sent",
          limit: 50,
        });
        if (listed.data.length === CONCURRENT_SENDS) break;
        await Bun.sleep(30);
      }

      // Start 8s TCP blackhole on Gateway 1's DB link (severing upstream to Postgres while blackholing GW1's client sockets)
      const droppedUpstreams = bhProxy.blackholeClientsAndDropUpstreams();
      expect(droppedUpstreams).toBeGreaterThanOrEqual(2);
      releaseExternalLock!();
      await lockTx;
      releaseExternalLock = undefined;

      // During the 8s blackhole on Gateway 1, Gateway 2 sweeps directly against Postgres every 500ms
      const bhStart = Date.now();
      while (Date.now() - bhStart < 8_000) {
        const sweepRes = await gw2Req(
          `/devices/${device.id}/messages?type=sent&limit=50`,
        );
        expect(sweepRes.status).toBe(200);
        await Bun.sleep(500);
      }

      // By 8s, Gateway 2 has swept all 8 orphaned blackholed rows to failed (DISPATCH_INTERRUPTED)
      const midRows: Array<{ id: string; status: string; errorCode: string | null }> =
        (
          (await (
            await gw2Req(`/devices/${device.id}/messages?type=sent&limit=50`)
          ).json()) as any
        ).data.data;
      expect(midRows).toHaveLength(CONCURRENT_SENDS);
      expect(
        midRows.every(
          (r) => r.status === "failed" && r.errorCode === "DISPATCH_INTERRUPTED",
        ),
      ).toBe(true);

      // Now deliver TCP RST to Gateway 1 and restore proxy connectivity so Gateway 1's pre-retry check runs!
      bhProxy.restoreAndRstClients();

      const bhResponses = await Promise.all(sendPromises);
      for (const res of bhResponses) {
        // Storage fault MUST return 500 (NEVER 400 and NEVER 200)!
        expect(res.status).toBe(500);
      }

      // CRITICAL INVARIANT: Gateway 1 queued ZERO commands for any failed Sms row (0 sent-while-failed)!
      const pendingAfterBh = await gateway2.control.pending(device.id);
      expect(pendingAfterBh).toHaveLength(0);

      // Also verify direct storage fault on submitBatch + retry (when 0 committed and rows still pending)
      // marks rows failed (DISPATCH_INTERRUPTED) AND returns 500 (never 400), whereas missing sms grant returns 400!
      const origSubmitBatch = gateway2.control.submitBatch.bind(
        gateway2.control,
      );
      let injectStorageFault = true;
      gateway2.control.submitBatch = async (devId, inputs, opts) => {
        if (injectStorageFault) {
          throw new Error("Simulated Postgres disk full on simp_state");
        }
        return origSubmitBatch(devId, inputs, opts);
      };
      const storageFaultRes = await gw2Req(
        `/devices/${device.id}/send-sms`,
        "POST",
        {
          message: "storage fault must be 500",
          recipients: ["+15558309991", "+15558309992"],
        },
      );
      injectStorageFault = false;
      expect(storageFaultRes.status).toBe(500);
      const afterFaultRows = (
        await gw2Adapter.stores.sms.listByDevice(device.id, {
          type: "sent",
          limit: 50,
        })
      ).data.filter((r) => r.message === "storage fault must be 500");
      expect(afterFaultRows).toHaveLength(2);
      for (const r of afterFaultRows) {
        expect(r.status).toBe("failed");
        expect(r.errorCode).toBe("DISPATCH_INTERRUPTED");
      }

      // Contrast with domain/grant refusal -> still returns HTTP 400 Failed to send SMS!
      await gateway2.control.grant(device.id, ["signals", "data"]);
      const grantRefusalRes = await gw2Req(
        `/devices/${device.id}/send-sms`,
        "POST",
        {
          message: "missing sms grant is 400",
          recipients: ["+15558309993"],
        },
      );
      expect(grantRefusalRes.status).toBe(400);
      await gateway2.control.grant(device.id, ["sms", "signals", "data"]);

      // Verify 1,050 completed commands preserve terminal status ("succeeded" and "failed" + error) on replay!
      const firstSucceeded = await gateway2.control.submit(device.id, {
        type: "signals.status",
        params: {},
        idempotencyKey: "r13-old-succeeded-key",
      });
      await gateway2.control.complete(device.id, {
        commandId: firstSucceeded.id,
        status: "succeeded",
        result: { battery: 99 },
      });
      const firstFailed = await gateway2.control.submit(device.id, {
        type: "signals.status",
        params: {},
        idempotencyKey: "r13-old-failed-key",
      });
      await gateway2.control.complete(device.id, {
        commandId: firstFailed.id,
        status: "failed",
        error: "Sensor read failed",
      });

      for (let i = 0; i < 1_050; i++) {
        const c = await gateway2.control.submit(device.id, {
          type: "signals.status",
          params: {},
          idempotencyKey: `r13-evict-1050-${i}`,
        });
        await gateway2.control.complete(device.id, {
          commandId: c.id,
          status: "succeeded",
        });
      }

      const replaySucceeded = await gateway2.control.submit(device.id, {
        type: "signals.status",
        params: {},
        idempotencyKey: "r13-old-succeeded-key",
      });
      expect(replaySucceeded.id).toBe(firstSucceeded.id);
      expect(replaySucceeded.status).toBe("succeeded");
      expect(typeof replaySucceeded.finishedAt).toBe("number");

      const replayFailed = await gateway2.control.submit(device.id, {
        type: "signals.status",
        params: {},
        idempotencyKey: "r13-old-failed-key",
      });
      expect(replayFailed.id).toBe(firstFailed.id);
      expect(replayFailed.status).toBe("failed");
      expect(replayFailed.error).toBe("Sensor read failed");

      const batchReplays = await gateway2.control.submitBatch(device.id, [
        {
          type: "signals.status",
          params: {},
          idempotencyKey: "r13-old-succeeded-key",
        },
        {
          type: "signals.status",
          params: {},
          idempotencyKey: "r13-old-failed-key",
        },
      ]);
      expect(batchReplays[0]).toMatchObject({
        ok: true,
        record: { id: firstSucceeded.id, status: "succeeded" },
      });
      expect(batchReplays[1]).toMatchObject({
        ok: true,
        record: {
          id: firstFailed.id,
          status: "failed",
          error: "Sensor read failed",
        },
      });
      expect(await gateway2.control.pending(device.id)).toHaveLength(0);

      // Verify drain() immediately aborts unpaired waiting stream slots with 503 while letting paired streams finish!
      const unpairedStreamId = "unpaired_stream_1234567890";
      const pairedStreamId = "paired_stream_123456789012";
      const unpairedPromise = gateway2.handle(
        new Request(
          `http://localhost/devices/${device.id}/streams/${unpairedStreamId}`,
          {
            method: "GET",
            headers: { "x-server-secret": secret },
          },
        ),
      );

      let pushChunk!: (chunk: Uint8Array | null) => void;
      const putStream = new ReadableStream<Uint8Array>({
        start(controller) {
          pushChunk = (chunk) => {
            if (chunk === null) controller.close();
            else controller.enqueue(chunk);
          };
        },
      });
      const pairedPutPromise = gateway2.handle(
        new Request(
          `http://localhost/devices/${device.id}/streams/${pairedStreamId}`,
          {
            method: "PUT",
            headers: {
              "Content-Type": "application/octet-stream",
              "x-api-key": device.apiKey,
            },
            body: putStream,
            duplex: "half",
          } as RequestInit,
        ),
      );
      const pairedGetResPromise = gateway2.handle(
        new Request(
          `http://localhost/devices/${device.id}/streams/${pairedStreamId}`,
          {
            method: "GET",
            headers: { "x-server-secret": secret },
          },
        ),
      );
      const pairedGetRes = await pairedGetResPromise;
      expect(pairedGetRes.status).toBe(200);
      pushChunk(new Uint8Array([1, 2, 3, 4]));

      // Start drain(5000): unpaired GET must immediately resolve 503, while drain waits for pairedPutPromise!
      const drainStart = Date.now();
      const drainPromise = gateway2.drain!(5_000);
      const unpairedRes = await unpairedPromise;
      expect(unpairedRes.status).toBe(503);
      expect(Date.now() - drainStart).toBeLessThan(500);

      // Finish reading paired stream -> paired PUT resolves 200 and drain() completes promptly!
      const readerPromise = pairedGetRes.arrayBuffer();
      pushChunk(null);
      const [transferredBuf, pairedPutRes] = await Promise.all([
        readerPromise,
        pairedPutPromise,
      ]);
      await drainPromise;
      expect(pairedPutRes.status).toBe(200);
      expect(new Uint8Array(transferredBuf)).toEqual(
        new Uint8Array([1, 2, 3, 4]),
      );
    } finally {
      releaseExternalLock?.();
      fcmSpy.mockRestore();
      gateway2?.stop();
      for (const p of childProcs) {
        try {
          p.kill("SIGKILL");
        } catch {}
        await p.exited.catch(() => {});
      }
      await lockerSql?.end({ timeout: 2 }).catch(() => {});
      await gw2Adapter?.sql.end({ timeout: 2 }).catch(() => {});
      await bhProxy?.close().catch(() => {});
      await adminSql
        .unsafe(
          `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
          [scratchDb],
        )
        .catch(() => {});
      await adminSql
        .unsafe(`DROP DATABASE IF EXISTS "${scratchDb}"`)
        .catch(() => {});
      await adminSql.end({ timeout: 2 }).catch(() => {});
    }
  },
  90_000,
);

test.skipIf(!HAS_LIVE_POSTGRES)(
  "Wave 17: Bun serveBun gateway survives 16 Node SO_LINGER=0 TCP RST cuts across 8 concurrent devices without leaking pool sockets or wedging POST /commands or POST /send-sms",
  async () => {
    const { serveBun } = await import("../src/hosts/bun");
    const scratchDb = `simp_w17_bun_rst_${crypto.randomUUID().replace(/-/g, "").slice(0, 12)}`;
    const adminSql = createPostgresClient(ADMIN_PG_URL, { max: 2 });
    const fcmSpy = spyOn(FcmClient.prototype, "sendEach").mockImplementation(
      async (msgs) => ({
        successCount: msgs.length,
        failureCount: 0,
        responses: msgs.map(() => ({ success: true, messageId: "fcm-w17" })),
      }),
    );

    const dbUrlObj = new URL(ADMIN_PG_URL);
    const pgHost = dbUrlObj.hostname || "127.0.0.1";
    const pgPort = Number(dbUrlObj.port || 5432);

    // Spawn Node 24 SO_LINGER=0 TCP RST proxy so kernel RST frames hit Bun's node:net sockets genuinely
    const nodeProxyScript = `
const net = require("node:net");
const http = require("node:http");
const pairs = new Set();
const proxy = net.createServer((client) => {
  const upstream = net.connect(${pgPort}, ${JSON.stringify(pgHost)});
  const pair = { client, upstream };
  pairs.add(pair);
  client.setNoDelay(true);
  upstream.setNoDelay(true);
  client.on("data", (buf) => { if (!upstream.destroyed) upstream.write(buf); });
  upstream.on("data", (buf) => { if (!client.destroyed) client.write(buf); });
  const cleanup = () => pairs.delete(pair);
  client.on("error", () => { cleanup(); upstream.destroy(); });
  upstream.on("error", () => { cleanup(); client.destroy(); });
  client.on("close", () => { cleanup(); upstream.destroy(); });
  upstream.on("close", () => { cleanup(); client.destroy(); });
});
const ctrl = http.createServer((req, res) => {
  let n = 0;
  for (const p of [...pairs]) {
    pairs.delete(p);
    try { p.client.resetAndDestroy(); } catch { p.client.destroy(); }
    try { p.upstream.resetAndDestroy(); } catch { p.upstream.destroy(); }
    n++;
  }
  res.end(String(n));
});
proxy.listen(0, "127.0.0.1", () => {
  ctrl.listen(0, "127.0.0.1", () => {
    console.log(JSON.stringify({ proxyPort: proxy.address().port, ctrlPort: ctrl.address().port }));
  });
});
`;

    let proxyProc: ReturnType<typeof Bun.spawn> | undefined;
    let adapter: Awaited<ReturnType<typeof openPostgresAdapter>> | undefined;
    let gateway: ReturnType<typeof createGateway> | undefined;
    let server: Awaited<ReturnType<typeof serveBun>> | undefined;

    try {
      await adminSql.unsafe(`CREATE DATABASE "${scratchDb}"`);
      const directDbUrl = buildDbUrl(ADMIN_PG_URL, scratchDb);
      const setupSql = createPostgresClient(directDbUrl, {
        max: 1,
        onnotice: () => {},
      });
      try {
        await setupSql.unsafe(readFileSync(SCHEMA_SQL_PATH, "utf8"));
      } finally {
        await setupSql.end({ timeout: 2 });
      }

      proxyProc = Bun.spawn(["node", "-e", nodeProxyScript], {
        stdout: "pipe",
        stderr: "inherit",
      });
      const reader = proxyProc.stdout.getReader();
      let lineBuf = "";
      while (!lineBuf.includes("\n")) {
        const { value, done } = await reader.read();
        if (done) throw new Error("Node RST proxy exited unexpectedly");
        lineBuf += new TextDecoder().decode(value);
      }
      reader.releaseLock();
      const { proxyPort, ctrlPort } = JSON.parse(lineBuf.trim()) as {
        proxyPort: number;
        ctrlPort: number;
      };

      const proxyDbUrlObj = new URL(directDbUrl);
      proxyDbUrlObj.hostname = "127.0.0.1";
      proxyDbUrlObj.port = String(proxyPort);
      const proxyDbUrl = proxyDbUrlObj.toString();

      adapter = await openPostgresAdapter(proxyDbUrl, {
        max: 10,
        connect_timeout: 5,
      });
      const secret = "w17-bun-rst-secret";
      gateway = createGateway({
        stores: adapter.stores,
        state: adapter.state,
        serverSecret: secret,
        fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
      });
      server = await serveBun(gateway, { hostname: "127.0.0.1", port: 0 });
      const baseUrl = String(server.url).replace(/\/$/, "");
      const authHeaders = {
        "Content-Type": "application/json",
        "x-server-secret": secret,
      };

      const devices: Array<{ id: string; apiKey: string }> = [];
      for (let i = 0; i < 8; i++) {
        const regRes = await fetch(`${baseUrl}/devices`, {
          method: "POST",
          headers: authHeaders,
          body: JSON.stringify({
            enabled: true,
            fcmToken: `tok-w17-rst-${i}`,
          }),
        });
        expect(regRes.status).toBe(201);
        const reg = (await regRes.json()) as {
          data: { id: string; apiKey: string };
        };
        devices.push(reg.data);
      }

      let running = true;
      const workers: Promise<void>[] = [];
      for (const [idx, dev] of devices.entries()) {
        for (let w = 0; w < 2; w++) {
          workers.push(
            (async () => {
              let iter = 0;
              while (running) {
                iter++;
                const ac = new AbortController();
                const timer = setTimeout(() => ac.abort(), 3_000);
                try {
                  if (iter % 2 === 0) {
                    await fetch(`${baseUrl}/devices/${dev.id}/commands`, {
                      method: "POST",
                      headers: authHeaders,
                      body: JSON.stringify({
                        type: "sms.send",
                        idempotencyKey: crypto.randomUUID(),
                        params: {
                          smsId: crypto.randomUUID(),
                          smsBatchId: crypto.randomUUID(),
                          recipients: ["+15551230000"],
                          message: `cmd ${idx}-${w}-${iter}`,
                        },
                      }),
                      signal: ac.signal,
                    });
                  } else {
                    await fetch(`${baseUrl}/devices/${dev.id}/send-sms`, {
                      method: "POST",
                      headers: authHeaders,
                      body: JSON.stringify({
                        recipients: ["+15551230000"],
                        message: `sms ${idx}-${w}-${iter}`,
                      }),
                      signal: ac.signal,
                    });
                  }
                } catch {
                  // Expected during active RST storm
                } finally {
                  clearTimeout(timer);
                }
              }
            })(),
          );
        }
        workers.push(
          (async () => {
            while (running) {
              await new Promise((r) => setTimeout(r, 50));
              try {
                const pendRes = await fetch(
                  `${baseUrl}/devices/${dev.id}/commands`,
                  { headers: { "x-api-key": dev.apiKey } },
                );
                if (!pendRes.ok) continue;
                const pend = (await pendRes.json()) as {
                  data?: Array<{ payload: string }>;
                };
                for (const item of pend.data ?? []) {
                  const decoded = JSON.parse(
                    Buffer.from(item.payload, "base64url").toString("utf8"),
                  ) as { id: string };
                  await fetch(`${baseUrl}/devices/${dev.id}/results`, {
                    method: "POST",
                    headers: {
                      "Content-Type": "application/json",
                      "x-api-key": dev.apiKey,
                    },
                    body: JSON.stringify({
                      commandId: decoded.id,
                      status: "succeeded",
                      result: {},
                    }),
                  });
                }
              } catch {
                // Expected during active RST storm
              }
            }
          })(),
        );
      }

      let totalCutSockets = 0;
      for (let r = 0; r < 16; r++) {
        await new Promise((res) => setTimeout(res, 140));
        const cutText = await (
          await fetch(`http://127.0.0.1:${ctrlPort}/rst`)
        ).text();
        totalCutSockets += Number(cutText) || 0;
      }
      expect(totalCutSockets).toBeGreaterThan(20);

      running = false;
      await Promise.race([
        Promise.allSettled(workers),
        new Promise((r) => setTimeout(r, 4_000)),
      ]);
      await new Promise((r) => setTimeout(r, 500));

      // Every single device MUST drain pending commands and accept both POST /commands (202) and POST /send-sms (200) cleanly!
      for (const [idx, dev] of devices.entries()) {
        const ac = new AbortController();
        const timer = setTimeout(() => ac.abort(), 3_000);
        try {
          const pendRes = await fetch(`${baseUrl}/devices/${dev.id}/commands`, {
            headers: { "x-api-key": dev.apiKey },
            signal: ac.signal,
          });
          expect(pendRes.status).toBe(200);
          const pend = (await pendRes.json()) as {
            data?: Array<{ payload: string }>;
          };
          for (const item of pend.data ?? []) {
            const decoded = JSON.parse(
              Buffer.from(item.payload, "base64url").toString("utf8"),
            ) as { id: string };
            const resAck = await fetch(`${baseUrl}/devices/${dev.id}/results`, {
              method: "POST",
              headers: {
                "Content-Type": "application/json",
                "x-api-key": dev.apiKey,
              },
              body: JSON.stringify({
                commandId: decoded.id,
                status: "succeeded",
                result: {},
              }),
              signal: ac.signal,
            });
            expect(resAck.status).toBe(200);
          }

          const cmdRes = await fetch(`${baseUrl}/devices/${dev.id}/commands`, {
            method: "POST",
            headers: authHeaders,
            body: JSON.stringify({
              type: "sms.send",
              idempotencyKey: crypto.randomUUID(),
              params: {
                smsId: crypto.randomUUID(),
                smsBatchId: crypto.randomUUID(),
                recipients: ["+15559990000"],
                message: `post-rst-cmd-${idx}`,
              },
            }),
            signal: ac.signal,
          });
          expect(cmdRes.status).toBe(202);

          const smsRes = await fetch(`${baseUrl}/devices/${dev.id}/send-sms`, {
            method: "POST",
            headers: authHeaders,
            body: JSON.stringify({
              recipients: ["+15559990000"],
              message: `post-rst-sms-${idx}`,
            }),
            signal: ac.signal,
          });
          expect(smsRes.status).toBe(200);
        } finally {
          clearTimeout(timer);
        }
      }
    } finally {
      fcmSpy.mockRestore();
      gateway?.stop();
      await server?.stop(true).catch(() => {});
      await adapter?.sql.end({ timeout: 2 }).catch(() => {});
      try {
        proxyProc?.kill("SIGKILL");
      } catch {}
      await proxyProc?.exited.catch(() => {});
      await adminSql
        .unsafe(
          `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
          [scratchDb],
        )
        .catch(() => {});
      await adminSql
        .unsafe(`DROP DATABASE IF EXISTS "${scratchDb}"`)
        .catch(() => {});
      await adminSql.end({ timeout: 2 }).catch(() => {});
    }
  },
  60_000,
);

test.skipIf(!HAS_LIVE_POSTGRES)(
  "Wave 17: PostgreSQL inbound MMS deduplication matches exact attachment signature across >5 same-timestamp attachment-only messages without smsId",
  async () => {
    const scratchDb = `simp_w17_mms_dedup_${crypto.randomUUID().replace(/-/g, "").slice(0, 12)}`;
    const adminSql = createPostgresClient(ADMIN_PG_URL, { max: 2 });
    let adapter: Awaited<ReturnType<typeof openPostgresAdapter>> | undefined;
    let gateway: ReturnType<typeof createGateway> | undefined;

    try {
      await adminSql.unsafe(`CREATE DATABASE "${scratchDb}"`);
      const dbUrl = buildDbUrl(ADMIN_PG_URL, scratchDb);
      const setupSql = createPostgresClient(dbUrl, {
        max: 1,
        onnotice: () => {},
      });
      try {
        await setupSql.unsafe(readFileSync(SCHEMA_SQL_PATH, "utf8"));
      } finally {
        await setupSql.end({ timeout: 2 });
      }

      adapter = await openPostgresAdapter(dbUrl, { max: 6 });
      const secret = "w17-mms-dedup-secret";
      gateway = createGateway({
        stores: adapter.stores,
        state: adapter.state,
        serverSecret: secret,
        fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
      });

      const regRes = await gateway.handle(
        new Request("http://localhost/devices", {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-server-secret": secret,
          },
          body: JSON.stringify({ enabled: true, fcmToken: "tok-mms-dedup" }),
        }),
      );
      expect(regRes.status).toBe(201);
      const dev = (
        (await regRes.json()) as { data: { id: string; apiKey: string } }
      ).data;

      const fixedTs = 1710000000123;
      const payloads = Array.from({ length: 20 }, (_, i) => {
        const rawBytes = Buffer.alloc(16 + i, i + 1);
        return {
          sender: "+15554443333",
          receivedAtInMillis: fixedTs,
          attachments: [
            {
              contentType: i % 2 === 0 ? "image/jpeg" : "image/png",
              ...(i % 3 === 0 ? {} : { name: `img-${i}.bin` }),
              data: rawBytes.toString("base64"),
            },
          ],
        };
      });

      const firstIds: string[] = [];
      for (const body of payloads) {
        const res = await gateway.handle(
          new Request(`http://localhost/devices/${dev.id}/receive-sms`, {
            method: "POST",
            headers: {
              "Content-Type": "application/json",
              "x-api-key": dev.apiKey,
            },
            body: JSON.stringify(body),
          }),
        );
        expect(res.status).toBe(200);
        const json = (await res.json()) as { data: { id: string } };
        firstIds.push(json.data.id);
      }
      expect(new Set(firstIds).size).toBe(20);

      // Replay all 20 (including afterUncertainWindow simulation via fresh store instance sharing the same DB!)
      const adapter2 = await openPostgresAdapter(dbUrl, { max: 4 });
      const gateway2 = createGateway({
        stores: adapter2.stores,
        state: adapter2.state,
        serverSecret: secret,
        fcm: { projectId: "test-proj", clientEmail: "c", privateKey: "k" },
      });
      try {
        for (let i = 0; i < payloads.length; i++) {
          const res = await gateway2.handle(
            new Request(`http://localhost/devices/${dev.id}/receive-sms`, {
              method: "POST",
              headers: {
                "Content-Type": "application/json",
                "x-api-key": dev.apiKey,
              },
              body: JSON.stringify(payloads[i]),
            }),
          );
          expect(res.status).toBe(200);
          const json = (await res.json()) as { data: { id: string } };
          expect(json.data.id).toBe(firstIds[i]!);
        }
      } finally {
        gateway2.stop();
        await adapter2.sql.end({ timeout: 2 });
      }

      const listed = await adapter.stores.sms.listByDevice(dev.id, {
        type: "received",
        limit: 100,
      });
      expect(listed.meta.total).toBe(20);
      expect(listed.data).toHaveLength(20);

      const storedDev = await adapter.stores.devices.getById(dev.id);
      expect(storedDev?.receivedSmsCount).toBe(20);
    } finally {
      gateway?.stop();
      await adapter?.sql.end({ timeout: 2 }).catch(() => {});
      await adminSql
        .unsafe(
          `SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = $1 AND pid <> pg_backend_pid()`,
          [scratchDb],
        )
        .catch(() => {});
      await adminSql
        .unsafe(`DROP DATABASE IF EXISTS "${scratchDb}"`)
        .catch(() => {});
      await adminSql.end({ timeout: 2 }).catch(() => {});
    }
  },
  30_000,
);
