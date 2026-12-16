import { MAX_WS_PAYLOAD_BYTES, type Gateway, type GatewaySocket } from "../gateway/index.js";

/** The parts of Bun's ServerWebSocket and Server the gateway uses, typed structurally so the SDK needs no Bun types. */
interface BunSocket {
  data: GatewaySocket;
  send(data: string | Uint8Array): unknown;
  close(code?: number, reason?: string): void;
  getBufferedAmount(): number;
}
interface BunServer {
  upgrade(request: Request, options: { data: GatewaySocket }): boolean;
}

/** `Bun.serve({ fetch, websocket })` handlers for a gateway. Sockets are authorized before the upgrade. */
export function bunHandlers(gateway: Gateway) {
  return {
    async fetch(request: Request, server: BunServer): Promise<Response | undefined> {
      const socket = gateway.accept(request);
      if (!socket) return gateway.handle(request);
      const rejected = await socket.authorize();
      if (rejected) return rejected;
      if (server.upgrade(request, { data: socket })) return undefined;
      return Response.json({ success: false, error: "Upgrade failed" }, { status: 400 });
    },
    websocket: {
      maxPayloadLength: MAX_WS_PAYLOAD_BYTES,
      idleTimeout: 90,
      backpressureLimit: 65536,
      open(ws: BunSocket) {
        ws.data.open({ send: data => { ws.send(data); }, close: (code, reason) => ws.close(code, reason), bufferedAmount: () => ws.getBufferedAmount() });
      },
      message(ws: BunSocket, message: string | Uint8Array) { ws.data.message(message); },
      close(ws: BunSocket) { ws.data.close(); },
    },
  };
}
