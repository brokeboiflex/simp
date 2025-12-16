import express from "express";
import cors from "cors";
import { serverSecretAuth } from "./middleware/server-secret-auth";

import { gatewayRouter } from "./routes/gateway";
import { webhooksRouter } from "./routes/webhooks";

export function createApp() {
  const app = express();

  app.use(express.json({ limit: "2mb" }));
  app.use(cors());

  app.get(["/health", "/healthcheck"], (_req, res) => res.json({ ok: true }));

  const api = express.Router();
  api.use(serverSecretAuth);

  api.use("/gateway", gatewayRouter);
  api.use("/webhooks", webhooksRouter);

  app.use("/api/v1", api);

  return app;
}
