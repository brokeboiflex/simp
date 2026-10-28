import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod/v4";
import type { ControlPlane } from "@anytech/simp";
const output = (data: unknown) => ({ content: [{ type: "text" as const, text: JSON.stringify(data, null, 2) }] });
export function registerControlTools(server: McpServer, control: ControlPlane) {
  server.registerTool("create_enrollment", {
    description: "Create a one-use 15-minute phone enrollment token. Paste it into SIMP on the phone.",
    inputSchema: z.object({ scopes: z.array(z.enum(["sms", "voice"])) }),
  }, async ({ scopes }) => output(await control.enrollment(scopes)));
  server.registerTool("device_capabilities", {
    description: "Read phone capabilities, grants, last heartbeat and voice preflight health.",
    inputSchema: z.object({ deviceId: z.string().uuid() }),
  }, async ({ deviceId }) => output(await control.capabilities(deviceId)));
  server.registerTool("set_device_scopes", {
    description: "Grant or revoke a device's SMS/voice capabilities. Android local consent is also required.",
    inputSchema: z.object({ deviceId: z.string().uuid(), scopes: z.array(z.enum(["sms", "voice"])) }),
  }, async ({ deviceId, scopes }) => output(await control.grant(deviceId, scopes)));
  server.registerTool("voice_command", {
    description: "Queue voice.preflight/configure/dial/answer/hangup/dtmf. Dial places a real SIM call. Read spec/modules/voice for params. Reuse the idempotency key only for retries of the same action.",
    inputSchema: z.object({ deviceId: z.string().uuid(), type: z.enum(["voice.preflight", "voice.configure", "voice.dial", "voice.answer", "voice.hangup", "voice.dtmf"]), params: z.record(z.string(), z.unknown()), idempotencyKey: z.string().min(1).max(128) }),
  }, async ({ deviceId, ...input }) => {
    const command = await control.submit(deviceId, input);
    return output({ commandId: command.id, status: command.status });
  });
  server.registerTool("command_result", {
    description: "Read the dispatch outcome of a queued command. Carrier delivery and call end are separate events.",
    inputSchema: z.object({ deviceId: z.string().uuid(), commandId: z.string().uuid() }),
  }, async ({ deviceId, commandId }) => {
    const { params, ...result } = await control.command(deviceId, commandId); return output(result);
  });
  server.registerTool("device_events", {
    description: "Read call/health events after a sequence number. Archive them externally for long-term history.",
    inputSchema: z.object({ deviceId: z.string().uuid(), after: z.number().int().nonnegative().default(0) }),
  }, async ({ deviceId, after }) => output(await control.events(deviceId, after)));
}
