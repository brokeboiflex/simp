/**
 * Aggregate stats across every device.
 */

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import type { Sender } from "anytech-sender";

export function registerStatsTools(server: McpServer, sender: Sender): void {
  server.registerTool(
    "get_stats",
    {
      description:
        "Aggregate counters across all devices: total sent, total received, total devices.",
      inputSchema: {},
    },
    async () => {
      const stats = await sender.getStats();
      return {
        content: [
          { type: "text" as const, text: JSON.stringify(stats, null, 2) },
        ],
      };
    },
  );
}
