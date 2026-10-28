/**
 * Assembles the MCP server: one McpServer instance with every Sender tool
 * registered. The instance is meant to be long-lived (the SDK's webhook
 * delivery loop is wired in here too).
 */

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import type { Sender, ControlPlane } from "@anytech/simp";
import { registerDeviceTools } from "./tools/devices";
import { registerSmsTools } from "./tools/sms";
import { registerWebhookTools } from "./tools/webhooks";
import { registerStatsTools } from "./tools/stats";

import { registerControlTools } from "./tools/control";

export interface BuildServerOptions {
  control: ControlPlane;
  sender: Sender;
  defaultSimNumber: number | undefined;
  serverSecret: string;
  webhookDeliveryIntervalMs: number;
}

export function buildServer(opts: BuildServerOptions): {
  server: McpServer;
  stopWebhookDelivery: () => void;
} {
  const server = new McpServer({
    name: "simp-mcp",
    version: "0.1.0",
  });

  registerControlTools(server, opts.control);
  registerDeviceTools(server, opts.sender);
  registerSmsTools(server, opts.sender, opts.defaultSimNumber);
  registerWebhookTools(server, opts.sender);
  registerStatsTools(server, opts.sender);

  // The SDK's delivery loop polls Firestore for due webhook notifications
  // and POSTs them. It runs forever; stop it on shutdown.
  const stopWebhookDelivery = opts.sender.startWebhookDelivery(
    opts.webhookDeliveryIntervalMs,
  );

  return { server, stopWebhookDelivery };
}
