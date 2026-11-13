import { expect, test } from "bun:test";
import { PGlite } from "@electric-sql/pglite";
import { pgcrypto } from "@electric-sql/pglite/contrib/pgcrypto";
import { drizzle } from "drizzle-orm/pglite";
import { createStores, createStateStore } from "@brokeboiflex/simp/adapters/drizzle";
import { createGateway } from "../src/gateway";

test("SMS REST flow persists the signed queue, phone statuses and received reply", async () => {
  const pg = new PGlite({ extensions: { pgcrypto } });
  await pg.exec(await Bun.file(new URL("../../sdk/js/schema.sql", import.meta.url)).text());
  const db = drizzle(pg); const stores = createStores(db);
  const events: Array<[string, string]> = []; let observerFails = false;
  const gateway = createGateway({ stores, state: createStateStore(db), serverSecret: "test-server",
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
    onEvent: (event, sms) => { if (observerFails) throw Error("observer down"); events.push([event, sms.id]); } });
  // A simulated offline push proves queue persistence without using an external FCM project.
  gateway.control.onQueued = async () => { throw Error("push offline"); };
  const server = Bun.serve({ hostname: "127.0.0.1", port: 0, fetch: gateway.fetch, websocket: gateway.websocket });
  const request = (path: string, method: string, body: unknown, key?: string) => fetch(new URL(path, server.url), {
    method, headers: { "Content-Type": "application/json", ...(key ? { "x-api-key": key } : { "x-server-secret": "test-server" }) },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  try {
    const registration: any = await (await request("/devices", "POST", { enabled: true, fcmToken: "fake-token" })).json();
    const device = registration.data;
    const queued = await request(`/devices/${device.id}/send-sms`, "POST", { recipients: ["+48123456789"], message: "contract test", simNumber: 2, metadata: { operationId: "op-1" } });
    expect(queued.status).toBe(200);
    const sent: any = await queued.json();
    const pending: any = await (await request(`/devices/${device.id}/commands`, "GET", undefined, device.apiKey)).json();
    expect(pending.data).toHaveLength(1);
    const envelope = JSON.parse(Buffer.from(pending.data[0].payload, "base64url").toString());
    expect(envelope.type).toBe("sms.send"); expect(envelope.params.simNumber).toBe(2);
    expect(envelope.params.smsId).toBe(sent.data.smsIds[0]);
    expect((await stores.sms.getById(sent.data.smsIds[0]))?.metadata).toEqual({ operationId: "op-1", simNumber: 2 });
    expect((await request(`/devices/${device.id}/sms-status`, "PATCH", {
      smsId: sent.data.smsIds[0], smsBatchId: sent.data.smsBatchId, status: "delivered", deliveredAtInMillis: Date.now(),
    }, device.apiKey)).status).toBe(200);
    expect((await stores.sms.getById(sent.data.smsIds[0]))?.status).toBe("delivered");
    expect((await request(`/devices/${device.id}/receive-sms`, "POST", { sender: "+48123456789", message: "reply", receivedAtInMillis: Date.now() }, device.apiKey)).status).toBe(200);
    expect((await stores.devices.getById(device.id))?.receivedSmsCount).toBe(1);
    // The host observes phone reports in-process; a failing observer fails the phone's request so it retries.
    expect(events.map(([event]) => event)).toEqual(["message.delivered", "message.received"]);
    expect(events[0][1]).toBe(sent.data.smsIds[0]);
    observerFails = true;
    expect((await request(`/devices/${device.id}/receive-sms`, "POST", { sender: "+48123456789", message: "again", receivedAtInMillis: Date.now() }, device.apiKey)).status).toBe(500);
    observerFails = false;
    // spec/openapi.yaml: webhookSubscriptionId is format uuid, so a malformed one is a client error.
    expect((await request("/webhooks/notifications?webhookSubscriptionId=not-a-uuid", "GET", undefined)).status).toBe(400);
    // A device disabled by admin cannot retain voice grants via the HTTP fallback.
    await stores.devices.update(device.id, { enabled: false });
    expect((await request(`/devices/${device.id}/capabilities`, "GET", undefined, device.apiKey)).status).toBe(403);
  } finally { gateway.stop(); await server.stop(true); await pg.close(); }
}, 20000);
