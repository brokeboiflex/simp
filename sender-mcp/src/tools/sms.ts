/**
 * MCP tools for sending, receiving, and querying SMS messages.
 *
 * send_sms and send_bulk_sms trigger FCM dispatch on the device. The phone
 * reports status back via PATCH /sms-status in a real deployment; here the
 * tool itself is the entry point.
 */

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod/v4";
import type { Sender } from "anytech-sender";

const recipientSchema = z
  .array(z.string().min(1))
  .min(1)
  .describe("Phone numbers in E.164 or local format. Whitespace is stripped.");

export function registerSmsTools(
  server: McpServer,
  sender: Sender,
  defaultSimNumber: number | undefined,
): void {
  server.registerTool(
    "send_sms",
    {
      description:
        "Send an SMS via the device's SIM. Pushes an FCM data message to the phone, which sends and reports back the delivery status.",
      inputSchema: z.object({
        deviceId: z.string().uuid().describe("Target device UUID."),
        recipients: recipientSchema,
        message: z.string().min(1).describe("SMS body."),
        simNumber: z
          .number()
          .int()
          .min(1)
          .optional()
          .describe(
            `SIM slot to use (1 or 2). ${
              defaultSimNumber !== undefined
                ? `Defaults to ${defaultSimNumber} if omitted.`
                : "Required if the device has more than one SIM."
            }`,
          ),
      }),
    },
    async (input) => {
      const result = await sender.sendSMS({
        ...input,
        simNumber: input.simNumber ?? defaultSimNumber,
      });
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(result, null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "send_bulk_sms",
    {
      description:
        "Send multiple messages to multiple recipients in a single FCM fan-out. Useful for templated blasts.",
      inputSchema: z.object({
        deviceId: z.string().uuid(),
        messageTemplate: z
          .string()
          .describe("Display-only template string for the batch."),
        messages: z
          .array(
            z.object({
              message: z.string().min(1),
              recipients: recipientSchema,
              simNumber: z.number().int().min(1).optional(),
            }),
          )
          .min(1),
      }),
    },
    async (input) => {
      const result = await sender.sendBulkSMS(input);
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(result, null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "receive_sms",
    {
      description:
        "Record an inbound SMS reported by the phone. Triggers the `message.received` webhook event for every active subscriber.",
      inputSchema: z.object({
        deviceId: z.string().uuid(),
        sender: z.string().describe("Originating phone number."),
        message: z.string().describe("SMS body."),
        receivedAt: z
          .string()
          .datetime()
          .optional()
          .describe("ISO-8601 timestamp; defaults to now."),
      }),
    },
    async (input) => {
      const sms = await sender.receiveSMS({
        deviceId: input.deviceId,
        sender: input.sender,
        message: input.message,
        receivedAt: input.receivedAt ? new Date(input.receivedAt) : undefined,
      });
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(sms, null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "update_sms_status",
    {
      description:
        "Update the status of a sent SMS. Called by the phone when delivery succeeds or fails. Triggers `message.sent`, `message.delivered`, `message.failed`, or `message.status` webhooks.",
      inputSchema: z.object({
        deviceId: z.string().uuid(),
        smsId: z.string().uuid(),
        smsBatchId: z.string().uuid().optional(),
        status: z.enum(["pending", "sent", "delivered", "failed"]),
        errorCode: z.string().optional(),
        errorMessage: z.string().optional(),
      }),
    },
    async (input) => {
      const result = await sender.updateSMSStatus(input);
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(result, null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "list_messages",
    {
      description:
        "List SMS messages for a device, newest first. Filter by `type` to see only sent or only received.",
      inputSchema: z.object({
        deviceId: z.string().uuid(),
        type: z.enum(["sent", "received", "all"]).optional(),
        page: z.number().int().min(1).optional(),
        limit: z.number().int().min(1).max(100).optional(),
      }),
    },
    async ({ deviceId, type, page, limit }) => {
      const result = await sender.getMessages(deviceId, { type, page, limit });
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(result, null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "list_received_sms",
    {
      description: "Shortcut for `list_messages` with type=received.",
      inputSchema: z.object({
        deviceId: z.string().uuid(),
        page: z.number().int().min(1).optional(),
        limit: z.number().int().min(1).max(100).optional(),
      }),
    },
    async ({ deviceId, page, limit }) => {
      const result = await sender.getReceivedSMS(deviceId, { page, limit });
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(result, null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "get_message",
    {
      description:
        "Fetch a single SMS by id. Verifies the message belongs to the device.",
      inputSchema: z.object({
        deviceId: z.string().uuid(),
        smsId: z.string().uuid(),
      }),
    },
    async ({ deviceId, smsId }) => {
      const sms = await sender.getSMS(deviceId, smsId);
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(sms, null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "get_sms_batch",
    {
      description:
        "Fetch an SMS batch and all its member messages. Useful for checking the outcome of a bulk send.",
      inputSchema: z.object({
        deviceId: z.string().uuid(),
        batchId: z.string().uuid(),
      }),
    },
    async ({ deviceId, batchId }) => {
      const result = await sender.getSmsBatch(deviceId, batchId);
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(result, null, 2) },
        ],
      };
    },
  );
}
