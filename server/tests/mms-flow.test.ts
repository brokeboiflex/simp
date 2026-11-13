// Cases follow the MMS sections of spec/modules/sms/README.md and
// spec/data-model.md, spec/schemas/{send,receive}-sms-input.json,
// mms-attachment-input.json, media.json and GET /devices/{id}/media/{mediaId}
// in spec/openapi.yaml. The host is the reference gateway on PGlite over HTTP.
import { afterEach, expect, setDefaultTimeout, test } from "bun:test";
import { PGlite } from "@electric-sql/pglite";
import { pgcrypto } from "@electric-sql/pglite/contrib/pgcrypto";
import { drizzle } from "drizzle-orm/pglite";
import { createStores, createStateStore } from "@brokeboiflex/simp/adapters/drizzle";
import {
  createSender,
  HttpError,
  MAX_MMS_ATTACHMENTS,
  MAX_MMS_BYTES,
} from "@brokeboiflex/simp";
import { createGateway, MAX_REQUEST_BODY_BYTES } from "../src/gateway";

// PGlite (WASM PostgreSQL) is slow on a loaded machine.
setDefaultTimeout(60_000);

const secret = "mms-test-secret";
const schema = () =>
  Bun.file(new URL("../../sdk/js/schema.sql", import.meta.url)).text();
const cleanup: Array<() => Promise<void>> = [];
afterEach(async () => {
  for (const fn of cleanup.splice(0)) await fn();
});

const b64 = (bytes: Uint8Array) => Buffer.from(bytes).toString("base64");
const bytes = (length: number, seed = 1) =>
  Uint8Array.from({ length }, (_, i) => (i * 31 + seed) & 0xff);

async function setup(prepare?: (pg: PGlite) => Promise<void>) {
  const pg = new PGlite({ extensions: { pgcrypto } });
  if (prepare) await prepare(pg);
  else await pg.exec(await schema());
  const db = drizzle(pg);
  const stores = createStores(db);
  const gateway = createGateway({
    stores,
    state: createStateStore(db),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  gateway.control.onQueued = async () => {}; // no phone and no FCM project in tests
  // The body limit the reference hosts (server/src/main.ts, simp-mcp) listen with.
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    maxRequestBodySize: MAX_REQUEST_BODY_BYTES,
    fetch: gateway.fetch,
    websocket: gateway.websocket,
  });
  cleanup.push(async () => {
    gateway.stop();
    await server.stop(true);
    await pg.close();
  });
  const request = (
    path: string,
    method = "GET",
    body?: unknown,
    key?: string,
  ) =>
    fetch(new URL(path, server.url), {
      method,
      headers: {
        "Content-Type": "application/json",
        ...(key ? { "x-api-key": key } : { "x-server-secret": secret }),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  const register = async () =>
    (
      (await (
        await request("/devices", "POST", { enabled: true, fcmToken: "fake" })
      ).json()) as any
    ).data as { id: string; apiKey: string };
  const count = async (table: string) =>
    Number(
      (await pg.query<{ n: number }>(`select count(*)::int as n from ${table}`))
        .rows[0]!.n,
    );
  const commands = async (device: { id: string; apiKey: string }) =>
    (
      (await (
        await request(
          `/devices/${device.id}/commands`,
          "GET",
          undefined,
          device.apiKey,
        )
      ).json()) as any
    ).data.map((d: any) =>
      JSON.parse(Buffer.from(d.payload, "base64url").toString()),
    );
  return { pg, stores, gateway, request, register, count, commands };
}

test("send-sms with attachments queues one mms.send per recipient carrying metadata only", async () => {
  const f = await setup();
  const phone = await f.register();
  const photo = bytes(1500);
  const card = bytes(40, 7);
  const res = await f.request(`/devices/${phone.id}/send-sms`, "POST", {
    recipients: ["+48123456789", "+48123456780"],
    message: "Look",
    subject: "Photos",
    simNumber: 2,
    attachments: [
      { contentType: "Image/PNG", name: "a.png", data: b64(photo) },
      { contentType: "text/x-vcard", data: b64(card) },
    ],
  });
  expect(res.status).toBe(200);
  const sent: any = (await res.json() as any).data;
  expect(sent.smsIds).toHaveLength(2);
  // Stored once, listed by every recipient's message.
  expect(await f.count("sms_media")).toBe(2);

  const queued = await f.commands(phone);
  expect(queued.map((c: any) => c.type)).toEqual(["mms.send", "mms.send"]);
  const [first, second] = queued;
  expect(first.scope).toBe("sms");
  expect(first.expiresAt - first.createdAt).toBe(24 * 3600 * 1000);
  expect(first.params.recipients).toEqual(["+48123456789"]);
  expect(second.params.recipients).toEqual(["+48123456780"]);
  const metadata = first.params.attachments;
  expect(metadata).toEqual([
    {
      id: expect.any(String),
      contentType: "image/png",
      name: "a.png",
      size: photo.length,
    },
    {
      id: expect.any(String),
      contentType: "text/x-vcard",
      name: null,
      size: card.length,
    },
  ]);
  expect(second.params.attachments).toEqual(metadata);
  expect(first.params).toMatchObject({
    smsId: sent.smsIds[0],
    smsBatchId: sent.smsBatchId,
    message: "Look",
    subject: "Photos",
    simNumber: 2,
  });
  // Never bytes: the phone downloads each attachment.
  expect(JSON.stringify(queued)).not.toContain(b64(photo));

  const row: any = (
    await (await f.request(`/devices/${phone.id}/sms/${sent.smsIds[1]}`)).json() as any
  ).data;
  expect(row.subject).toBe("Photos");
  expect(row.attachments).toEqual(metadata);

  // The phone fetches with its device key; an admin with the server secret.
  for (const key of [phone.apiKey, undefined]) {
    const media = await f.request(
      `/devices/${phone.id}/media/${metadata[0].id}`,
      "GET",
      undefined,
      key,
    );
    expect(media.status).toBe(200);
    const body: any = (await media.json() as any).data;
    expect(body).toEqual({
      id: metadata[0].id,
      deviceId: phone.id,
      contentType: "image/png",
      name: "a.png",
      size: photo.length,
      data: b64(photo),
      createdAt: expect.any(String),
    });
    expect(Number.isNaN(Date.parse(body.createdAt))).toBe(false);
  }
  // IDs match case-insensitively.
  expect(
    (
      await f.request(
        `/devices/${phone.id.toUpperCase()}/media/${metadata[1].id.toUpperCase()}`,
      )
    ).status,
  ).toBe(200);
  expect(
    (await f.request(`/devices/${phone.id}/media/not-a-uuid`)).status,
  ).toBe(400);
  expect(
    (await f.request(`/devices/${phone.id}/media/${crypto.randomUUID()}`))
      .status,
  ).toBe(404);

  // Another device's key cannot read it through either device's path.
  const other = await f.register();
  expect(
    (
      await f.request(
        `/devices/${other.id}/media/${metadata[0].id}`,
        "GET",
        undefined,
        other.apiKey,
      )
    ).status,
  ).toBe(403);
  expect(
    (
      await f.request(
        `/devices/${phone.id}/media/${metadata[0].id}`,
        "GET",
        undefined,
        other.apiKey,
      )
    ).status,
  ).toBe(403);
  expect(
    (await f.request(`/devices/${other.id}/media/${metadata[0].id}`)).status,
  ).toBe(403);
});

test("an MMS may have no text, and one attachment may use the whole 5 MiB", async () => {
  const f = await setup();
  const phone = await f.register();
  const big = bytes(MAX_MMS_BYTES, 3);
  const res = await f.request(`/devices/${phone.id}/send-sms`, "POST", {
    recipients: ["+48123456789"],
    attachments: [
      { contentType: "video/mp4", name: "clip.mp4", data: b64(big) },
    ],
  });
  expect(res.status).toBe(200);
  const [command] = await f.commands(phone);
  expect(command.type).toBe("mms.send");
  expect(command.params.message).toBe("");
  expect(command.params.subject).toBeUndefined();
  const media: any = (
    await (
      await f.request(
        `/devices/${phone.id}/media/${command.params.attachments[0].id}`,
        "GET",
        undefined,
        phone.apiKey,
      )
    ).json() as any
  ).data;
  expect(media.size).toBe(MAX_MMS_BYTES);
  expect(Buffer.from(media.data, "base64").equals(Buffer.from(big))).toBe(true);
});

test("invalid MMS sends are rejected with 400 before anything is stored", async () => {
  const f = await setup();
  const phone = await f.register();
  const ok = { contentType: "image/jpeg", name: "a.jpg", data: b64(bytes(10)) };
  const send = (body: Record<string, unknown>) => ({
    recipients: ["+48123456789"],
    message: "x",
    ...body,
  });
  const cases: Array<[string, unknown, string]> = [
    [
      "send-sms",
      send({ attachments: [{ ...ok, data: "not base64!" }] }),
      "base64",
    ],
    ["send-sms", send({ attachments: [{ ...ok, data: "QQ" }] }), "base64"], // padding is required
    ["send-sms", send({ attachments: [{ ...ok, data: "-_8=" }] }), "base64"], // URL-safe alphabet
    [
      "send-sms",
      send({ attachments: [{ ...ok, data: "QUJD\nREVG" }] }),
      "base64",
    ],
    [
      "send-sms",
      send({ attachments: [{ ...ok, data: "" }] }),
      "at least one byte",
    ],
    [
      "send-sms",
      send({ attachments: [{ contentType: "image/jpeg" }] }),
      "base64",
    ],
    [
      "send-sms",
      send({
        attachments: Array.from({ length: MAX_MMS_ATTACHMENTS + 1 }, () => ok),
      }),
      "attachments",
    ],
    ["send-sms", send({ attachments: [] }), "attachments"],
    ["send-sms", send({ attachments: {} }), "attachments"],
    [
      "send-sms",
      send({
        attachments: [
          { ...ok, data: b64(bytes(MAX_MMS_BYTES)) },
          { ...ok, data: b64(bytes(1)) },
        ],
      }),
      "in total",
    ],
    [
      "send-sms",
      send({ attachments: [{ ...ok, contentType: "application/smil" }] }),
      "application/smil",
    ],
    [
      "send-sms",
      send({ attachments: [{ ...ok, contentType: "Application/SMIL" }] }),
      "application/smil",
    ],
    [
      "send-sms",
      send({ attachments: [{ ...ok, contentType: "image" }] }),
      "contentType",
    ],
    [
      "send-sms",
      send({ attachments: [{ ...ok, contentType: "image/jpeg; q=1" }] }),
      "contentType",
    ],
    [
      "send-sms",
      send({
        attachments: [{ ...ok, contentType: `image/${"x".repeat(122)}` }],
      }),
      "contentType",
    ],
    ["send-sms", send({ attachments: [{ ...ok, name: "dir/a.jpg" }] }), "name"],
    [
      "send-sms",
      send({ attachments: [{ ...ok, name: "dir\\a.jpg" }] }),
      "name",
    ],
    ["send-sms", send({ attachments: [{ ...ok, name: "a\nb.jpg" }] }), "name"],
    ["send-sms", send({ attachments: [{ ...ok, name: "" }] }), "name"],
    [
      "send-sms",
      send({ attachments: [{ ...ok, name: "a".repeat(129) }] }),
      "name",
    ],
    [
      "send-sms",
      send({ attachments: [{ ...ok, filename: "a.jpg" }] }),
      "filename",
    ],
    ["send-sms", send({ subject: "no attachments" }), "subject"],
    ["send-sms", send({ subject: "", attachments: [ok] }), "subject"],
    [
      "send-sms",
      send({ subject: "s".repeat(257), attachments: [ok] }),
      "subject",
    ],
    ["send-sms", { recipients: ["+48123456789"] }, "blank"],
    [
      "send-sms",
      send({ recipients: ["+1,+2"], attachments: [ok] }),
      "one phone number",
    ],
    [
      "send-bulk-sms",
      {
        messageTemplate: "t",
        messages: [send({}), send({ attachments: [ok] })],
      },
      "messages[1]: ",
    ],
    [
      "send-bulk-sms",
      { messageTemplate: "t", messages: [send({ subject: "s" })] },
      "messages[0]: ",
    ],
  ];
  for (const [route, body, message] of cases) {
    const res = await f.request(`/devices/${phone.id}/${route}`, "POST", body);
    expect({ body, status: res.status }).toEqual({ body, status: 400 });
    expect(((await res.json()) as any).error).toContain(message);
  }
  expect(await f.count("sms")).toBe(0);
  expect(await f.count("sms_batches")).toBe(0);
  expect(await f.count("sms_media")).toBe(0);
  expect(await f.commands(phone)).toEqual([]);
});

test("receive-sms stores an inbound MMS with its attachments and subject", async () => {
  const f = await setup();
  const phone = await f.register();
  const receive = (body: Record<string, unknown>) =>
    f.request(
      `/devices/${phone.id}/receive-sms`,
      "POST",
      { sender: "+48123456789", receivedAtInMillis: 0, ...body },
      phone.apiKey,
    );
  const picture = bytes(2048, 9);

  const mms = await receive({
    message: "",
    subject: "Hello",
    attachments: [
      { contentType: "IMAGE/JPEG", name: "p.jpg", data: b64(picture) },
    ],
  });
  expect(mms.status).toBe(200);
  const row: any = (await mms.json() as any).data;
  expect(row).toMatchObject({
    type: "RECEIVED",
    status: "received",
    sender: "+48123456789",
    subject: "Hello",
  });
  expect(row.attachments).toEqual([
    {
      id: expect.any(String),
      contentType: "image/jpeg",
      name: "p.jpg",
      size: picture.length,
    },
  ]);
  const media: any = (
    await (
      await f.request(
        `/devices/${phone.id}/media/${row.attachments[0].id}`,
        "GET",
        undefined,
        phone.apiKey,
      )
    ).json() as any
  ).data;
  expect(media.data).toBe(b64(picture));

  // message may be absent when there is an attachment.
  expect(
    (
      await receive({
        attachments: [{ contentType: "audio/amr", data: b64(bytes(5)) }],
      })
    ).status,
  ).toBe(200);
  // A text-only MMS keeps its subject.
  const textOnly = await receive({ message: "Body", subject: "Subject" });
  expect(textOnly.status).toBe(200);
  const textRow: any = (await textOnly.json() as any).data;
  expect(textRow).toMatchObject({ message: "Body", subject: "Subject" });
  expect(textRow.attachments ?? []).toEqual([]);
  expect((await receive({ message: "Body", subject: null })).status).toBe(200);
  expect((await f.stores.devices.getById(phone.id))?.receivedSmsCount).toBe(4);

  const stored = {
    sms: await f.count("sms"),
    media: await f.count("sms_media"),
  };
  for (const body of [
    { message: "", attachments: [] },
    { attachments: [] },
    {},
    { message: "x", subject: "s".repeat(257) },
    { message: "x", attachments: [{ contentType: "image/png", data: "%%%" }] },
    {
      message: "x",
      attachments: Array.from({ length: MAX_MMS_ATTACHMENTS + 1 }, () => ({
        contentType: "image/png",
        data: "AA==",
      })),
    },
  ]) {
    const res = await receive(body);
    expect({ body, status: res.status }).toEqual({ body, status: 400 });
  }
  expect({
    sms: await f.count("sms"),
    media: await f.count("sms_media"),
  }).toEqual(stored);
});

test("a host without the command transport rejects attachments before storing anything", async () => {
  const pg = new PGlite({ extensions: { pgcrypto } });
  await pg.exec(await schema());
  cleanup.push(() => pg.close());
  const stores = createStores(drizzle(pg));
  // Bare createSender delivers through legacy FCM smsData (spec/fcm.md).
  const sender = createSender({
    stores,
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  const { device } = await sender.registerDevice({
    fcmToken: "fake",
    enabled: true,
  });
  for (const data of [b64(bytes(10)), "not base64"]) {
    const error = await sender
      .sendSMS({
        deviceId: device.id,
        recipients: ["+48123456789"],
        message: "x",
        attachments: [{ contentType: "image/png", data }],
      })
      .catch((e) => e);
    expect(error).toBeInstanceOf(HttpError);
    expect(error.status).toBe(400);
  }
  for (const table of ["sms", "sms_batches", "sms_media"])
    expect(
      (await pg.query<{ n: number }>(`select count(*)::int as n from ${table}`))
        .rows[0]!.n,
    ).toBe(0);
});

test("a database created before MMS upgrades by re-applying schema.sql", async () => {
  const f = await setup(async (pg) => {
    await pg.exec(await schema());
    // The pre-MMS shape: no subject/attachments columns and no sms_media table.
    await pg.exec(
      "alter table sms drop column subject, drop column attachments; drop table sms_media;",
    );
    await pg.exec(
      "insert into devices (enabled, fcm_token) values (true, 'old'); insert into sms (device_id, message, type) select id, 'old sms', 'RECEIVED' from devices;",
    );
    await pg.exec(await schema());
    await pg.exec(await schema()); // idempotent
  });
  const phone = await f.register();
  const res = await f.request(`/devices/${phone.id}/send-sms`, "POST", {
    recipients: ["+48123456789"],
    subject: "s",
    attachments: [{ contentType: "image/gif", data: b64(bytes(3)) }],
  });
  expect(res.status).toBe(200);
  const [command] = await f.commands(phone);
  expect(
    (
      await f.request(
        `/devices/${phone.id}/media/${command.params.attachments[0].id}`,
      )
    ).status,
  ).toBe(200);
  const old = (
    await f.pg.query<{ device_id: string }>(
      "select device_id from sms where message = 'old sms'",
    )
  ).rows[0]!;
  const listed: any = (
    await (await f.request(`/devices/${old.device_id}/messages`)).json() as any
  ).data.data;
  expect(listed).toHaveLength(1);
  expect(listed[0]).toMatchObject({
    message: "old sms",
    subject: null,
    attachments: null,
  });
});
