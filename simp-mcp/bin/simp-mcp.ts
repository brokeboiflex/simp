#!/usr/bin/env bun
/**
 * simp-mcp entry point. The MCP tools are the `simp` CLI commands; this file
 * only decides which gateway they talk to.
 *
 * Default (hosting): load env config, initialize Firebase Admin (Firestore +
 * FCM via one service account), start the phone gateway on HOST:PORT, and
 * point the tools at it.
 * With SIMP_MCP_GATEWAY_URL: point the tools at that running gateway and host
 * nothing.
 *
 * Run with: `bun bin/simp-mcp.ts` or `bun start`.
 */

import { readFileSync } from "node:fs";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { createClient, type Context } from "@anytech/simp-cli";
import { MAX_STREAM_BYTES, serveBun } from "@anytech/simp-server";
import { loadConfig, loadRemoteConfig, parseListenPort } from "../src/config";
import { initFirebase } from "../src/firebase";
import { buildGateway } from "../src/sender";
import { buildServer } from "../src/server";

async function main(): Promise<void> {
  // Load env first — fail fast with a helpful message if anything is missing.
  const remote = loadRemoteConfig();
  let context: Context;
  let label: string;
  let stop: () => Promise<void> | void = () => {};
  if (remote) {
    context = {
      client: createClient({ url: remote.url, secret: remote.serverSecret }),
      defaultSimNumber: remote.defaultSimNumber,
    };
    label = `gateway=${remote.url}`;
  } else {
    const config = loadConfig();
    const port = parseListenPort(process.env.PORT);
    const certPath = process.env.TLS_CERT_PATH?.trim() || undefined;
    const keyPath = process.env.TLS_KEY_PATH?.trim() || undefined;
    if (!!certPath !== !!keyPath) {
      throw new Error("TLS_CERT_PATH and TLS_KEY_PATH must be set together");
    }
    const tls =
      certPath && keyPath
        ? { cert: readFileSync(certPath), key: readFileSync(keyPath) }
        : undefined;

    // Initialize Firebase. One service account covers both Firestore and FCM.
    const firebase = initFirebase(config.firebase);

    // Build the gateway from the Firestore-backed stores and serve the phone API.
    const gateway = buildGateway(firebase, config.serverSecret);
    const http = await serveBun(gateway, {
      hostname: process.env.HOST ?? "127.0.0.1",
      port,
      maxBodyBytes: MAX_STREAM_BYTES,
      ...(tls ? { tls } : {}),
    });

    // The SDK's delivery loop polls Firestore for due webhook notifications
    // and POSTs them. It runs forever; stop it on shutdown.
    const stopWebhookDelivery = gateway.sender.startWebhookDelivery(
      config.webhookDeliveryIntervalMs,
    );

    // Tools call the embedded gateway's own HTTP handler in-process, exactly
    // as the CLI calls a remote one, so both paths share the same auth and routes.
    context = {
      client: createClient({
        url: http.url.href,
        secret: config.serverSecret,
        fetch: (request) => http.fetch(request),
      }),
      defaultSimNumber: config.defaultSimNumber,
    };
    label = `project=${config.firebase.projectId}`;
    let stopping = false;
    stop = async () => {
      if (stopping) return;
      stopping = true;
      stopWebhookDelivery();
      let gracefulTimer: ReturnType<typeof setTimeout> | undefined;
      await Promise.race([
        http.stop(false),
        new Promise<void>((resolve) => {
          gracefulTimer = setTimeout(resolve, 10_000);
          gracefulTimer.unref?.();
        }),
      ]);
      if (gracefulTimer !== undefined) clearTimeout(gracefulTimer);
      await gateway.drain?.(5_000);
      gateway.stop();
      await http.stop(true);
    };
  }

  // Connect over stdio. Logs go to stderr so they don't corrupt the
  // JSON-RPC stream on stdout.
  const server = buildServer(context);
  const transport = new StdioServerTransport();
  await server.connect(transport);
  console.error(`simp-mcp ready (${label})`);

  // Graceful shutdown on SIGTERM/SIGINT.
  const shutdown = (signal: string) => {
    console.error(`simp-mcp: ${signal} received, shutting down`);
    Promise.resolve(stop()).finally(() => {
      process.exit(0);
    });
  };
  process.on("SIGTERM", () => shutdown("SIGTERM"));
  process.on("SIGINT", () => shutdown("SIGINT"));
}

main().catch((err) => {
  console.error("simp-mcp: fatal:", err);
  process.exit(1);
});
