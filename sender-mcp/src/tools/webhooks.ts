/**
 * MCP tools for webhook subscriptions and the delivery queue.
 *
 * Subscribing is admin-level (server secret only in the HTTP API; here the
 * MCP host itself holds that secret, so all agents inherit it).
 */

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod/v4";
import type { Sender } from "anytech-sender";
import { WebhookEvent } from "anytech-sender";

export function registerWebhookTools(server: McpServer, sender: Sender): void {
  server.registerTool(
    "create_webhook",
    {
      description:
        "Create a webhook subscription. The backend will POST events to `deliveryUrl` and sign each payload with HMAC-SHA256 using `signingSecret`.",
      inputSchema: z.object({
        deliveryUrl: z.string().url(),
        signingSecret: z
          .string()
          .min(16)
          .describe("HMAC secret. Treat like a password."),
        events: z
          .array(z.enum(Object.values(WebhookEvent) as [string, ...string[]]))
          .min(1),
        isActive: z.boolean().optional(),
      }),
    },
    async (input) => {
      const sub = await sender.createWebhook(input);
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(sub, null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "list_webhooks",
    {
      description: "List all webhook subscriptions, newest first.",
      inputSchema: z.object({}),
    },
    async () => {
      const subs = await sender.listWebhooks();
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(subs, null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "get_webhook",
    {
      description: "Fetch a single webhook subscription by id.",
      inputSchema: z.object({
        webhookId: z.string().uuid(),
      }),
    },
    async ({ webhookId }) => {
      const sub = await sender.getWebhook(webhookId);
      if (!sub) {
        return {
          content: [
            { type: "text" as const, text: `Webhook ${webhookId} not found.` },
          ],
          isError: true,
        };
      }
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(sub, null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "update_webhook",
    {
      description:
        "Partially update a webhook subscription. Use this to toggle `isActive`, change events, rotate the signing secret, or repoint the delivery URL.",
      inputSchema: z.object({
        webhookId: z.string().uuid(),
        deliveryUrl: z.string().url().optional(),
        signingSecret: z.string().min(16).optional(),
        events: z.array(z.string()).min(1).optional(),
        isActive: z.boolean().optional(),
      }),
    },
    async ({ webhookId, ...patch }) => {
      const sub = await sender.updateWebhook(webhookId, patch);
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(sub, null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "list_notifications",
    {
      description:
        "List webhook delivery attempts (the queue), newest first. Useful for debugging stuck or failed deliveries.",
      inputSchema: z.object({
        page: z.number().int().min(1).optional(),
        limit: z.number().int().min(1).max(100).optional(),
        webhookSubscriptionId: z.string().uuid().optional(),
        event: z.string().optional(),
      }),
    },
    async (opts) => {
      const result = await sender.listNotifications(opts);
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(result, null, 2) },
        ],
      };
    },
  );
}
