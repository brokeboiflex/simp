/**
 * Assembles the MCP server as a wrapper over the CLI: every `simp` command in
 * `@anytech/simp-cli` becomes one tool with the same name table, input schema
 * and handler. Add capabilities in cli/src/commands.ts, never here.
 */

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { commands, describeError, type Context } from "@anytech/simp-cli";

function formatToolResult(value: unknown) {
  if (value && typeof value === "object" && !Array.isArray(value)) {
    const record = value as Record<string, unknown>;
    const result = record.result;
    if (
      record.type === "ui.screenshot" &&
      record.status === "succeeded" &&
      result &&
      typeof result === "object" &&
      !Array.isArray(result)
    ) {
      const payload = result as Record<string, unknown>;
      const mimeType = payload.mimeType;
      const imageData = payload.data;
      if (
        (mimeType === "image/webp" || mimeType === "image/jpeg") &&
        typeof imageData === "string" &&
        imageData.length > 0
      ) {
        const { data: _omitted, ...metadata } = payload;
        return {
          content: [
            {
              type: "text" as const,
              text: JSON.stringify({ ...record, result: metadata }, null, 2),
            },
            {
              type: "image" as const,
              data: imageData,
              mimeType,
            },
          ],
        };
      }
    }
  }
  return {
    content: [
      { type: "text" as const, text: JSON.stringify(value ?? null, null, 2) },
    ],
  };
}

export function buildServer(context: Context): McpServer {
  const server = new McpServer({
    name: "simp-mcp",
    version: "0.3.0",
  });

  for (const command of commands) {
    server.registerTool(
      command.tool,
      { description: command.description, inputSchema: command.input },
      async (input) => {
        try {
          const data = await command.run(context, input);
          return formatToolResult(data);
        } catch (error) {
          return {
            content: [{ type: "text" as const, text: describeError(error) }],
            isError: true,
          };
        }
      },
    );
  }

  return server;
}
