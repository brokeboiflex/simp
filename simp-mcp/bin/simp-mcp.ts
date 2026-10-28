#!/usr/bin/env bun
/**
 * simp-mcp entry point.
 *
 * 1. Load env config.
 * 2. Initialize Firebase Admin (Firestore + FCM via one service account).
 * 3. Build a `Sender` from the Firestore adapter.
 * 4. Assemble the MCP server, wire tools, connect over stdio.
 *
 * Run with: `bun bin/simp-mcp.ts` or `bun start`.
 */

import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { loadConfig } from "../src/config";
import { initFirebase } from "../src/firebase";
import { buildGateway } from "../src/sender";
import { buildServer } from "../src/server";

async function main(): Promise<void> {
  // Load env first — fail fast with a helpful message if anything is missing.
  const config = loadConfig();

  // Initialize Firebase. One service account covers both Firestore and FCM.
  const firebase = initFirebase(
    config.firebase.serviceAccount,
    config.firebase.databaseId,
  );

  // Build the protocol-level Sender from the Firestore-backed stores.
  const gateway = buildGateway(firebase, config.serverSecret);
  const http = Bun.serve({ hostname: process.env.HOST ?? "127.0.0.1", port: Number(process.env.PORT ?? 3000), maxRequestBodySize: 131072, fetch: gateway.fetch, websocket: gateway.websocket });
  const sender = gateway.sender;

  // Wire the MCP server.
  const { server, stopWebhookDelivery } = buildServer({
    sender,
    control: gateway.control,
    defaultSimNumber: config.defaultSimNumber,
    serverSecret: config.serverSecret,
    webhookDeliveryIntervalMs: config.webhookDeliveryIntervalMs,
  });

  // Connect over stdio. Logs go to stderr so they don't corrupt the
  // JSON-RPC stream on stdout.
  const transport = new StdioServerTransport();
  await server.connect(transport);
  console.error(
    `simp-mcp ready (project=${config.firebase.serviceAccount.project_id})`,
  );

  // Graceful shutdown on SIGTERM/SIGINT.
  const shutdown = (signal: string) => {
    console.error(`simp-mcp: ${signal} received, shutting down`);
    stopWebhookDelivery();
    gateway.stop();
    http.stop(true);
    process.exit(0);
  };
  process.on("SIGTERM", () => shutdown("SIGTERM"));
  process.on("SIGINT", () => shutdown("SIGINT"));
}

main().catch((err) => {
  console.error("simp-mcp: fatal:", err);
  process.exit(1);
});
