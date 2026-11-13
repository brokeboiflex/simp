// simp-mcp is a wrapper over the simp CLI: its tools must be exactly the CLI
// commands, reach the gateway the same way, and return what the CLI prints.
import { afterEach, expect, test } from "bun:test";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { commands, createClient, runCli } from "@anytech/simp-cli";
import { createGateway } from "@anytech/simp-server";
import type { Stores } from "@brokeboiflex/simp";
import { buildServer } from "../src/server";
import { devicesFixture, memoryState } from "../../sdk/js/tests/fixtures";

const secret = "mcp-test-secret";
const cleanup: Array<() => Promise<void>> = [];
afterEach(async () => {
  for (const fn of cleanup.splice(0)) await fn();
});

async function setup() {
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  gateway.control.onQueued = async () => {};
  const http = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch: gateway.fetch,
    websocket: gateway.websocket,
  });
  // The same in-process transport bin/simp-mcp.ts uses for its embedded gateway.
  const server = buildServer({
    client: createClient({
      url: http.url.href,
      secret,
      fetch: (r) => http.fetch(r),
    }),
  });
  const mcp = new Client({ name: "test", version: "0" });
  const [clientSide, serverSide] = InMemoryTransport.createLinkedPair();
  await Promise.all([server.connect(serverSide), mcp.connect(clientSide)]);
  cleanup.push(async () => {
    await mcp.close();
    gateway.stop();
    await http.stop(true);
  });
  const cli = async (args: string[]) => {
    const out: string[] = [];
    await runCli(args, {
      env: { SIMP_URL: http.url.href, SERVER_SECRET: secret },
      io: { out: (t) => out.push(t), err: () => {} },
    });
    return out.join("\n");
  };
  const call = async (name: string, args: Record<string, unknown>) => {
    const result: any = await mcp.callTool({ name, arguments: args });
    return {
      isError: result.isError === true,
      text: result.content[0].text as string,
    };
  };
  return { ...f, gateway, mcp, cli, call };
}

test("tools are exactly the CLI commands, keeping the earlier tool names", async () => {
  const f = await setup();
  const { tools } = await f.mcp.listTools();
  expect(tools.map((t) => t.name).sort()).toEqual(
    commands.map((c) => c.tool).sort(),
  );
  // simp-mcp/README.md's tool table before the CLI; voice_command became voice_<type>.
  const earlier = [
    "create_enrollment",
    "device_capabilities",
    "set_device_scopes",
    "command_result",
    "device_events",
    "register_device",
    "list_devices",
    "get_device",
    "update_device",
    "send_sms",
    "send_bulk_sms",
    "receive_sms",
    "update_sms_status",
    "list_messages",
    "list_received_sms",
    "get_message",
    "get_sms_batch",
    "create_webhook",
    "list_webhooks",
    "get_webhook",
    "update_webhook",
    "list_notifications",
    "get_stats",
  ];
  const names = tools.map((t) => t.name);
  for (const name of [
    ...earlier,
    "voice_preflight",
    "voice_configure",
    "voice_dial",
    "voice_answer",
    "voice_hangup",
    "voice_dtmf",
  ])
    expect(names).toContain(name);
  const send = tools.find((t) => t.name === "send_sms")!;
  // An MMS may have no text (spec/schemas/send-sms-input.json).
  expect(send.inputSchema.required).toEqual(["deviceId", "recipients"]);
  expect(Object.keys(send.inputSchema.properties ?? {})).toEqual(
    expect.arrayContaining(["message", "subject", "attachments", "attach"]),
  );
});

test("a tool returns the same JSON the CLI prints", async () => {
  const f = await setup();
  await f.gateway.control.grant(f.id, ["sms", "voice"]);
  const tool = await f.call("device_capabilities", { deviceId: f.id });
  expect(tool.isError).toBe(false);
  expect(tool.text).toBe(await f.cli(["devices", "capabilities", f.id]));
  expect(JSON.parse(tool.text).grants).toEqual(["sms", "voice"]);

  const queued = await f.call("voice_preflight", {
    deviceId: f.id,
    idempotencyKey: "pre-1",
  });
  const { commandId } = JSON.parse(queued.text);
  expect(
    (await f.call("command_result", { deviceId: f.id, commandId })).text,
  ).toBe(await f.cli(["commands", "get", f.id, commandId]));
});

test("gateway and schema rejections come back as tool errors", async () => {
  const f = await setup();
  await f.gateway.control.grant(f.id, ["voice"]);
  const dial = await f.call("voice_dial", {
    deviceId: f.id,
    number: "112",
    mode: "sip",
    idempotencyKey: "k",
  });
  expect(dial).toEqual({
    isError: true,
    text: "HTTP 400: Use an international phone number",
  });
  expect((await f.call("get_device", { deviceId: "not-a-uuid" })).isError).toBe(
    true,
  );
  // Tool schemas are strict: a misspelled argument is an error, not dropped.
  const typo = await f.call("device_capabilities", { deviceId: f.id, device_id: f.id });
  expect(typo.isError).toBe(true);
  expect(typo.text).toContain("device_id");
});

test("a host that is not a SIMP API yields a tool error, not a protocol error", async () => {
  const server = buildServer({ client: createClient({ url: "http://gw.invalid/wrong-prefix/", secret,
    fetch: async () => new Response("<html>app</html>", { headers: { "Content-Type": "text/html" } }) }) });
  const mcp = new Client({ name: "test", version: "0" });
  const [clientSide, serverSide] = InMemoryTransport.createLinkedPair();
  await Promise.all([server.connect(serverSide), mcp.connect(clientSide)]);
  cleanup.push(async () => { await mcp.close(); });
  const result: any = await mcp.callTool({ name: "get_stats", arguments: {} });
  expect(result.isError).toBe(true);
  expect(result.content[0].text).toContain("is not a SIMP API response");
});
