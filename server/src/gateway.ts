import { createGateway as createSimpGateway, type GatewayConfig } from "@brokeboiflex/simp";
import { bunHandlers, serveBun, type BunGatewayServer, type BunServeOptions } from "@brokeboiflex/simp/bun";

export { MAX_REQUEST_BODY_BYTES, MAX_STREAM_BYTES, publicData, type GatewayConfig } from "@brokeboiflex/simp";
export { serveBun, type BunGatewayServer, type BunServeOptions };

/** The SDK gateway with its Fetch/WebSocket handlers, as the reference hosts serve it. */
export function createGateway(config: GatewayConfig) {
  const gateway = createSimpGateway(config);
  return { ...gateway, ...bunHandlers(gateway) };
}
