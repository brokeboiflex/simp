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

## MMS

`send-sms` with `attachments` queues an `mms.send` command (scope `sms`) per
recipient instead of `sms.send`. Its params are the `sms.send` params plus
optional `subject` and `attachments`, an array of `{id, contentType, name, size}`
without bytes. A phone app without MMS support fails the command rather than
sending the text alone. Only hosts with the command transport send MMS; the
legacy `smsData` path rejects attachments with `400`.

The phone:

1. Downloads each attachment with `GET /devices/{id}/media/{mediaId}` and its
   device key. When the MMS would exceed its carrier's MMS size limit, it
   re-encodes still images (JPEG, PNG, WebP, BMP, HEIC) as smaller, upright
   JPEGs until it fits, as messaging apps do; the stored attachments keep the
   originals. GIF, audio, video and other parts are never changed. If the MMS
   still does not fit, the send fails with `MMS_TOO_LARGE`.
2. Builds an `m-send-req` (OMA MMS 1.2 encapsulation): `multipart/related` with
   a generated SMIL presentation, a UTF-8 `text/plain` part for a non-empty
   message, then the attachments in order. The recipient is `<number>/TYPE=PLMN`.
3. Sends it with Android's `SmsManager.sendMultimediaMessage` on the requested
   SIM. The send needs mobile data allowed for the carrier's MMS APN, even on Wi-Fi.
4. Reports `sent` through `sms-status` when Android reports success and the MMS
   center's `m-send-conf` status is `Ok` (or Android returns no `m-send-conf`).
   Otherwise it reports `failed` with `errorCode` `MMS_ERROR_<NAME>` (Android's
   `SmsManager.MMS_ERROR_*` name, or the number when unknown) or
   `mms-response-<status>` with the decimal `X-Mms-Response-Status`. Failures
   before submission use `INVALID_COMMAND`, `SIM_NOT_AVAILABLE`, `MMS_DISABLED`,
   `MEDIA_UNAVAILABLE`, `MMS_TOO_LARGE` or `SENDING_EXCEPTION`. MMS has no
   `delivered` report.

For inbound MMS the phone's default SMS app downloads the message; it must
retrieve MMS automatically. SIMP needs `RECEIVE_MMS` and `READ_SMS`; it reads each
new downloaded inbox MMS from Android's MMS store and posts it to `receive-sms`:
the `From` address as `sender`, text parts joined with newlines as `message`, the
subject, and every non-text, non-SMIL part as an attachment. Parts beyond 20
attachments or 5 MiB are left out and the message text says how many. MMS that
arrived before MMS forwarding started are not forwarded. An MMS the default app
has not downloaded after 10 minutes is skipped.
