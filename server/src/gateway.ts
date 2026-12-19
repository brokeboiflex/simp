import { createGateway as createSimpGateway, type GatewayConfig } from "@brokeboiflex/simp";
import { bunHandlers } from "@brokeboiflex/simp/bun";

export { MAX_REQUEST_BODY_BYTES, MAX_STREAM_BYTES, publicData, type GatewayConfig } from "@brokeboiflex/simp";

/** The SDK gateway with its `Bun.serve` handlers, as the reference hosts serve it. */
export function createGateway(config: GatewayConfig) {
  const gateway = createSimpGateway(config);
  return { ...gateway, ...bunHandlers(gateway) };
}
