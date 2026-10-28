// Firestore adapter contract tests. They mirror the PGlite tests in
// sdk/bun/tests/state-store.test.ts and server/tests/sms-flow.test.ts and run
// only against the Firestore emulator:
//   FIRESTORE_EMULATOR_HOST=127.0.0.1:8085 bun test simp-mcp/tests
import { afterAll, beforeEach, expect, test } from "bun:test";
import { initializeApp, deleteApp } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import { ControlPlane } from "@anytech/simp";
import { createGateway } from "@anytech/simp-server";
import { createStores } from "../src/firestore";
import { createStateStore } from "../src/firestore/state-store";
import { devicesFixture } from "../../sdk/bun/tests/fixtures";

const emulator = process.env.FIRESTORE_EMULATOR_HOST;
const projectId = "demo-simp-contract";
const app = emulator
  ? initializeApp({ projectId }, "firestore-contract")
  : undefined;
const db = app ? getFirestore(app) : undefined;
afterAll(async () => {
  if (app) await deleteApp(app);
});
beforeEach(async () => {
  if (emulator)
    await fetch(
      `http://${emulator}/emulator/v1/projects/${projectId}/databases/(default)/documents`,
      { method: "DELETE" },
    );
});

test.skipIf(!emulator)(
  "Firestore state store serializes mutations, rolls back failures and keeps idempotency",
  async () => {
    const state = createStateStore(db!);
    await Promise.all(
      Array.from({ length: 20 }, () =>
        state.transact("counter", (s) => {
          s.value = (s.value ?? 0) + 1;
        }),
      ),
    );
    expect(await state.transact("counter", (s) => s.value)).toBe(20);
    await expect(
      state.transact("counter", (s) => {
        s.value = 0;
        throw Error("rollback");
      }),
    ).rejects.toThrow();
    expect(await state.transact("counter", (s) => s.value)).toBe(20);
    const f = devicesFixture();
    let now = 1000000;
    const cp = new ControlPlane(f.devices, state, () => now);
    await cp.grant(f.id, ["voice"]);
    const input = {
      type: "voice.preflight",
      params: {},
      idempotencyKey: "stable",
      ttlMs: 1000,
    };
    const original = await cp.submit(f.id, input);
    await cp.complete(f.id, { commandId: original.id, status: "succeeded" });
    await state.transact(`device:${f.id}`, (s) => {
      s.commands = [];
    });
    now += 2000;
    const retry = await new ControlPlane(f.devices, state, () => now).submit(
      f.id,
      input,
    );
    expect(retry.id).toBe(original.id);
    expect(retry.status).toBe("expired");
    expect(await cp.pending(f.id)).toHaveLength(0);
  },
  30000,
);

test.skipIf(!emulator)(
  "Firestore enrollment is one-use and simultaneous retries create one command",
  async () => {
    const f = devicesFixture();
    const cp = new ControlPlane(f.devices, createStateStore(db!));
    const { token } = await cp.enrollment(["sms", "voice"]);
    const consumed = await Promise.allSettled([
      cp.consumeEnrollment(token),
      cp.consumeEnrollment(token),
    ]);
    expect(consumed.filter((r) => r.status === "fulfilled")).toHaveLength(1);
    await cp.grant(f.id, ["voice"]);
    const input = {
      type: "voice.dial",
      params: { number: "+48123456789", mode: "raw" },
      idempotencyKey: "once",
    };
    const results = await Promise.all(
      Array.from({ length: 10 }, () => cp.submit(f.id, input)),
    );
    expect(new Set(results.map((c) => c.id)).size).toBe(1);
  },
  30000,
);

test.skipIf(!emulator)(
  "SMS REST flow persists the signed queue, phone statuses and received reply in Firestore",
  async () => {
    const stores = createStores(db!);
    const gateway = createGateway({
      stores,
      state: createStateStore(db!),
      serverSecret: "test-server",
      fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    });
    gateway.control.onQueued = async () => {
      throw Error("push offline");
    };
    const server = Bun.serve({
      hostname: "127.0.0.1",
      port: 0,
      fetch: gateway.fetch,
      websocket: gateway.websocket,
    });
    const request = (
      path: string,
      method: string,
      body: unknown,
      key?: string,
    ) =>
      fetch(new URL(path, server.url), {
        method,
        headers: {
          "Content-Type": "application/json",
          ...(key
            ? { "x-api-key": key }
            : { "x-server-secret": "test-server" }),
        },
        body: body === undefined ? undefined : JSON.stringify(body),
      });
    try {
      const device = (
        (await (
          await request("/devices", "POST", {
            enabled: true,
            fcmToken: "fake-token",
          })
        ).json()) as any
      ).data;
      const queued = await request(`/devices/${device.id}/send-sms`, "POST", {
        recipients: ["+48123456789"],
        message: "contract test",
        simNumber: 2,
      });
      expect(queued.status).toBe(200);
      const sent: any = await queued.json();
      const pending: any = await (
        await request(
          `/devices/${device.id}/commands`,
          "GET",
          undefined,
          device.apiKey,
        )
      ).json();
      expect(pending.data).toHaveLength(1);
      const envelope = JSON.parse(
        Buffer.from(pending.data[0].payload, "base64url").toString(),
      );
      expect(envelope.type).toBe("sms.send");
      expect(envelope.params.smsId).toBe(sent.data.smsIds[0]);
      expect(
        (
          await request(
            `/devices/${device.id}/sms-status`,
            "PATCH",
            {
              smsId: sent.data.smsIds[0],
              smsBatchId: sent.data.smsBatchId,
              status: "delivered",
              deliveredAtInMillis: Date.now(),
            },
            device.apiKey,
          )
        ).status,
      ).toBe(200);
      expect((await stores.sms.getById(sent.data.smsIds[0]))?.status).toBe(
        "delivered",
      );
      expect(
        (
          await request(
            `/devices/${device.id}/receive-sms`,
            "POST",
            {
              sender: "+48123456789",
              message: "reply",
              receivedAtInMillis: Date.now(),
            },
            device.apiKey,
          )
        ).status,
      ).toBe(200);
      expect((await stores.devices.getById(device.id))?.receivedSmsCount).toBe(
        1,
      );
      await stores.devices.update(device.id, { enabled: false });
      expect(
        (
          await request(
            `/devices/${device.id}/capabilities`,
            "GET",
            undefined,
            device.apiKey,
          )
        ).status,
      ).toBe(403);
    } finally {
      gateway.stop();
      await server.stop(true);
    }
  },
  30000,
);
