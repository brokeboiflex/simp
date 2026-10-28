/**
 * MCP tools for device management.
 *
 * These are thin wrappers over `Sender`'s device methods, with Zod-validated
 * input schemas. Output is JSON-serialized as a single `text` content block,
 * matching the convention used by every other MCP server.
 */

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod/v4";
import { publicData } from "@anytech/simp-server";
import type { Sender } from "@anytech/simp";

export function registerDeviceTools(server: McpServer, sender: Sender): void {
  server.registerTool(
    "register_device",
    {
      description:
        "Register a new phone with the gateway. Returns the device id and a one-time API key the caller must save immediately — the server never returns the plain key again.",
      inputSchema: z.object({
        enabled: z
          .boolean()
          .optional()
          .describe("Defaults to true. Pause the device by setting false."),
        fcmToken: z
          .string()
          .describe("FCM registration token from the phone. Required."),
        brand: z.string().optional(),
        manufacturer: z.string().optional(),
        model: z.string().optional(),
        serial: z.string().optional(),
        buildId: z.string().optional(),
        os: z.string().optional(),
        osVersion: z.string().optional(),
        appVersionName: z.string().optional(),
        appVersionCode: z.number().int().optional(),
        simCardCount: z.number().int().optional(),
      }),
    },
    async (input) => {
      const result = await sender.registerDevice(input);
      return {
        content: [
          {
            type: "text" as const,
            text: JSON.stringify(
              {
                ...publicData(result.device),
                apiKey: result.apiKey,
                _warning: "Save apiKey now. The server cannot return it again.",
              },
              null,
              2,
            ),
          },
        ],
      };
    },
  );

  server.registerTool(
    "list_devices",
    {
      description: "List all registered devices, newest first.",
      inputSchema: z.object({}),
    },
    async () => {
      const devices = await sender.getDevices();
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(publicData(devices), null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "get_device",
    {
      description: "Fetch a single device by id.",
      inputSchema: z.object({
        deviceId: z
          .string()
          .uuid()
          .describe("Device UUID returned by register_device."),
      }),
    },
    async ({ deviceId }) => {
      const device = await sender.getDevice(deviceId);
      if (!device) {
        return {
          content: [
            { type: "text" as const, text: `Device ${deviceId} not found.` },
          ],
          isError: true,
        };
      }
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(publicData(device), null, 2) },
        ],
      };
    },
  );

  server.registerTool(
    "update_device",
    {
      description:
        "Partially update a device. Use this to refresh fcmToken (Firebase rotates it) or to toggle `enabled`.",
      inputSchema: z.object({
        deviceId: z.string().uuid(),
        enabled: z.boolean().optional(),
        fcmToken: z.string().optional(),
        brand: z.string().optional(),
        manufacturer: z.string().optional(),
        model: z.string().optional(),
        serial: z.string().optional(),
        buildId: z.string().optional(),
        os: z.string().optional(),
        osVersion: z.string().optional(),
        appVersionName: z.string().optional(),
        appVersionCode: z.number().int().optional(),
        simCardCount: z.number().int().optional(),
      }),
    },
    async ({ deviceId, ...patch }) => {
      const device = await sender.updateDevice(deviceId, patch);
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(publicData(device), null, 2) },
        ],
      };
    },
  );
}
