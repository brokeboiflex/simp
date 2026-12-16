/**
 * Assembles the MCP server as a wrapper over the CLI: every `simp` command in
 * `@anytech/simp-cli` becomes one tool with the same name table, input schema
 * and handler. Add capabilities in cli/src/commands.ts, never here.
 */

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { commands, describeError, type Context } from "@anytech/simp-cli";

export function buildServer(context: Context): McpServer {
  const server = new McpServer({
    name: "simp-mcp",
    version: "0.2.0",
  });

  for (const command of commands) {
    server.registerTool(
      command.tool,
      { description: command.description, inputSchema: command.input },
      async (input) => {
        try {
          const data = await command.run(context, input);
          return {
            content: [
              { type: "text" as const, text: JSON.stringify(data ?? null, null, 2) },
            ],
          };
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
