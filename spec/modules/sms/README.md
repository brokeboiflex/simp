# Sender SMS provider

The existing contracts remain authoritative: `../../data-model.md`,
`../../fcm.md`, `../../webhooks.md` and the SMS paths in `../../openapi.yaml`.
REST send routes create the same batch/message records. SIMP hosts route each
phone payload through the durable `sms.send` command, with `smsId`, `smsBatchId`,
`message`, a single-element `recipients` array and optional 1-based `simNumber`.
The SDK injects a transport adapter; it does not duplicate SMS business logic.
Legacy hosts retain FCM delivery. Both transports call the same Android provider.
Receipt of a command is not carrier delivery; sent/delivered/failed callbacks
and inbound SMS continue through WorkManager and the existing HTTP endpoints.
