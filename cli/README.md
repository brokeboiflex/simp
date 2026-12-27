# simp CLI

`simp` is the admin command line for a SIMP gateway. It calls the gateway's HTTP
API ([`../spec/openapi.yaml`](../spec/openapi.yaml)) with the server secret, so
it works against either reference host (`server/`, `simp-mcp/`) or your own host
built on the SDK.

[simp-mcp](../simp-mcp/README.md) is a wrapper over this CLI. Every command
here is one MCP tool with the same input schema, handler and JSON output. To add
a capability, add a command to [`src/commands.ts`](src/commands.ts); it then
shows up in both the CLI and MCP.

```
simp sms send ──┐                       ┌─ server/   (PostgreSQL)
                ├─ commands.ts ─ HTTP ──┤
MCP send_sms  ──┘                       └─ simp-mcp/ (Firestore) or your own host
```

## Run

From the repository root, after `bun install`:

```sh
bun cli/bin/simp.ts --help
alias simp="bun $PWD/cli/bin/simp.ts"   # optional
```

Configuration comes from the environment, the same names
[phone setup](../docs/phone-gateway.md) uses:

| Variable | Meaning |
| --- | --- |
| `SIMP_URL` | Gateway API base URL, including any mount prefix. Default `http://127.0.0.1:3000`. `--url` overrides it. |
| `SERVER_SECRET` | Server secret, sent as `x-server-secret`. Required for everything except `health`. |
| `DEFAULT_SIM_NUMBER` | SIM slot `sms send` uses when `--sim-number` is omitted. |

Keep the secret in a private env file (`bun --env-file=… cli/bin/simp.ts …`) or
your shell profile. The CLI has no secret flag, so the secret never lands in
shell history or the process list.

## Commands

| Command | MCP tool | Route |
| --- | --- | --- |
| `health` | `get_health` | `GET /health` |
| `enroll --scopes … [--phone-url url]` | `create_enrollment` | `POST /enrollments` |
| `devices list` | `list_devices` | `GET /devices` |
| `devices get <deviceId>` | `get_device` | `GET /devices/:id` |
| `devices register --fcm-token …` | `register_device` | `POST /devices` |
| `devices update <deviceId> [--no-enabled]` | `update_device` | `PATCH /devices/:id` |
| `devices capabilities <deviceId>` | `device_capabilities` | `GET /devices/:id/capabilities` |
| `devices scopes <deviceId> --scopes …` | `set_device_scopes` | `PATCH /devices/:id/capabilities` |
| `devices events <deviceId> [--after n] [--type …]` | `device_events` | `GET /devices/:id/events` |
| `sms send <deviceId> --recipients … --message … [--attach file]` | `send_sms` | `POST /devices/:id/send-sms` |
| `sms send-bulk <deviceId> --input file.json` | `send_bulk_sms` | `POST /devices/:id/send-bulk-sms` |
| `sms receive <deviceId> --sender … --message … [--attach file]` | `receive_sms` | `POST /devices/:id/receive-sms` |
| `sms status <deviceId> --sms-id … --status …` | `update_sms_status` | `PATCH /devices/:id/sms-status` |
| `sms list <deviceId> [--type sent]` | `list_messages` | `GET /devices/:id/messages` |
| `sms received <deviceId>` | `list_received_sms` | `GET /devices/:id/get-received-sms` |
| `sms get <deviceId> <smsId>` | `get_message` | `GET /devices/:id/sms/:smsId` |
| `sms batch <deviceId> <batchId>` | `get_sms_batch` | `GET /devices/:id/sms-batch/:batchId` |
| `sms media <deviceId> <mediaId> [--out file]` | `get_media` | `GET /devices/:id/media/:mediaId` |
| `sms unseal <deviceId> [--no-enabled] [--max-count n] [--interval-ms n] [--reboot] [--wait-ms n]` | `sms_unseal` | `POST /devices/:id/commands` |
| `voice preflight\|configure\|dial\|answer\|hangup\|dtmf <deviceId> …` | `voice_<type>` | `POST /devices/:id/commands` |
| `notifications list\|dismiss\|action\|configure <deviceId> …` | `notifications_<type>` | `POST /devices/:id/commands` |
| `signals status\|call-log\|sms-log <deviceId> …` | `signals_status`, `signals_call_log`, `signals_sms_log` | `POST /devices/:id/commands` |
| `ui tree\|find\|tap\|type\|scroll\|gesture\|global\|wait\|screenshot\|service <deviceId> …` | `ui_<type>` | `POST /devices/:id/commands` |
| `screen start\|stop\|record <deviceId> …` | `screen_start`, `screen_stop`, `screen_record` | `POST /devices/:id/commands` + `/devices/:id/screen/:sessionId` |
| `contacts list\|upsert\|delete <deviceId> …` | `contacts_list`, `contacts_upsert`, `contacts_delete` | `POST /devices/:id/commands` |
| `clipboard get\|set <deviceId> …` | `clipboard_get`, `clipboard_set` | `POST /devices/:id/commands` |
| `files list\|stat\|mkdir\|delete\|pull\|push <deviceId> …` | `files_list`, `files_stat`, `files_mkdir`, `files_delete`, `files_pull`, `files_push` | `POST /devices/:id/commands` + `/devices/:id/streams/:streamId` |
| `apps list\|launch\|install\|uninstall <deviceId> …` | `apps_list`, `apps_launch`, `apps_install`, `apps_uninstall` | `POST /devices/:id/commands` + `/devices/:id/streams/:streamId` |
| `commands get <deviceId> <commandId>` | `command_result` | `GET /devices/:id/commands/:commandId` |
| `webhooks create\|list\|get\|update` | `create_webhook`, … | `/webhooks` |
| `webhooks notifications [--event …]` | `list_notifications` | `GET /webhooks/notifications` |
| `stats` | `get_stats` | `GET /stats` |

`simp <command> --help` (or `simp help <command>`) lists a command's options.
Options are the API's field names in kebab-case (`simNumber` → `--sim-number`):

- Repeat an option for each list item (`--recipients +48… --recipients +49…`),
  or pass a JSON array (`--scopes '[]'` revokes every scope). Any other option
  given twice is an error.
- Booleans take `--enabled` / `--no-enabled`.
- Numbers are plain decimals; nested values (`sms send-bulk --messages`) take JSON.
- `--input <file>` or `--input -` (stdin) reads options from a JSON object whose
  keys are the API's camelCase field names (`simNumber`, not `sim-number`).
  Unknown keys are rejected. Options given on the command line take precedence.
  Use it for SIP passwords and webhook signing secrets.

`sms send` sends one MMS per recipient when it has attachments. `--attach <file>`
(repeatable) attaches a local file, typed by its extension: jpg, jpeg, png, gif,
webp, bmp, heic, mp4, 3gp, mp3, m4a, amr, ogg, wav, vcf, txt or pdf. For any other
type pass `--attachments` a JSON array of `{contentType, name?, data}` with base64
`data`; `--attach` files follow those. With attachments `--message` may be
omitted, and `--subject` sets the MMS subject. A request carries at most 20
attachments and 5 MiB; the phone also applies its carrier's limit. Each message's
`attachments` list media ids; `sms media` prints one with base64 `data`, or with
`--out <file>` writes the bytes to that new file (never overwriting one) and
prints `path` instead of `data`. Files are read and written by the machine running
`simp` or simp-mcp, so an MCP client can attach any file that process can read.

The `voice`, `notifications`, `signals` and `ui` commands queue signed commands for
the phone and print `{commandId, status}` (the `ui` commands also accept optional
`--wait-ms` to poll `commands get` in a single turn, and `ui screenshot --out <file>`
writes the captured WebP/JPEG image to a new local file). `--idempotency-key` is required: use
a fresh key for each intended action and reuse it only to retry that same
request. `voice dial` places a real SIM call. Read the outcome (including
returned notification snapshots, device signals, call/SMS logs, and UI trees/screenshots) with
`simp commands get`, and read retained device events (`voice.call`,
`voice.health`, `notifications.posted`, `notifications.removed`,
`signals.status`, `screen.session`) with `simp devices events [--type …]` or subscribe to them
with `simp webhooks create --events …` (alongside `message.*` SMS events).
`notifications action` invokes an action button or inline reply (`--reply-text`)
from a notification's `actions` list. The command parameters, which can contain
SIP credentials, are never printed. Server grants (`sms`, `voice`,
`notifications`, `signals`, `ui`, `screen`, `data`) require explicit Android local consent on the phone.

Gateway rules the CLI relies on ([`../spec/`](../spec/)):

- IDs are matched case-insensitively, so an uppercase device ID names the same
  device. A well-formed ID that names nothing is `HTTP 404`.
- `signingSecret` is write-only: no webhook response returns it, including
  `webhooks create`. Keep your own copy.
- `--sim-number` is 1–8, and each `--recipients` value is one number (`,` and
  `;` are rejected). An invalid send stores no messages. Messages the gateway
  could not queue are marked `failed` and fire `message.failed`.
- On `devices update`, `null` clears an info field (`--model null`).

## Output and exit codes

stdout receives the API's `data` as indented JSON, ready for `jq`.
`devices register` adds a `_warning` field reminding you to save `apiKey`. Errors
go to stderr. A response without the API's `{data}` envelope (for example a web
page from a wrong mount prefix) is an error, and redirects are not followed, so
the secret is only ever sent to the configured URL. A request with no answer
within 30 s fails with exit 1.

`enroll` and `devices register` add a `setupLink`
([format](../spec/core/transport.md#setup-link)) that SIMP on the phone scans as a
QR code to set its server URL and credential. When stderr is a terminal, `simp`
also draws the link there as that QR code; stdout stays JSON, so
`simp enroll … > enrollment.json` still shows the code. The link holds the gateway
URL `simp` uses. When the phone reaches the gateway at another address, such as a
public HTTPS URL in front of a local host, pass it with `--phone-url`. The link is
a credential: show it only to the person setting up the phone.

| Exit | Meaning |
| --- | --- |
| 0 | Success |
| 1 | The gateway rejected the request (`simp: HTTP 403: Device has no voice grant`) or was unreachable, or an `--attach`/`--out` file could not be read or written |
| 2 | Usage or configuration error (bad option, URL, `SERVER_SECRET` or `DEFAULT_SIM_NUMBER`), found before any request is sent |

## Examples

```sh
export SIMP_URL=https://gw.example/ SERVER_SECRET=…   # private values
simp enroll --scopes sms --scopes voice
simp devices list | jq -r '.[].id'
simp sms send "$DEVICE_ID" --recipients +48123456789 --message "Gateway test" --sim-number 1
simp sms send "$DEVICE_ID" --recipients +48123456789 --subject "MMS test" --attach photo.jpg
simp sms media "$DEVICE_ID" "$MEDIA_ID" --out received.jpg
simp sms unseal "$DEVICE_ID" --wait-ms 5000
simp devices scopes "$DEVICE_ID" --scopes sms --scopes voice --scopes notifications --scopes signals --scopes ui --scopes screen --scopes data
simp ui tree "$DEVICE_ID" --wait-ms 5000 --idempotency-key ui-tree-1
simp ui screenshot "$DEVICE_ID" --out screen.webp --idempotency-key ui-shot-1
simp screen record "$DEVICE_ID" --duration-ms 3000 --out clip.h264
simp files pull "$DEVICE_ID" --path /sdcard/Download/report.pdf --out ./report.pdf
simp files push "$DEVICE_ID" --in ./config.json --path /sdcard/Download/config.json --mode create_new
simp apps install "$DEVICE_ID" --apk ./tool.apk --grant-runtime-permissions
simp voice configure "$DEVICE_ID" --idempotency-key sip-1 --input sip.json
simp voice dial "$DEVICE_ID" --number +48123456789 --mode sip --sip-target 1000 --idempotency-key call-001
simp notifications list "$DEVICE_ID" --limit 20 --idempotency-key notif-list-1
simp notifications action "$DEVICE_ID" --key "$NOTIF_KEY" --action-index 0 --reply-text "On my way" --idempotency-key notif-act-1
simp notifications configure "$DEVICE_ID" --deny-packages com.example.noisy --no-include-ongoing --idempotency-key notif-cfg-1
simp signals status "$DEVICE_ID" --idempotency-key sig-status-1
simp signals call-log "$DEVICE_ID" --type missed --limit 20 --idempotency-key call-log-1
simp signals sms-log "$DEVICE_ID" --box inbox --max-body-length 500 --idempotency-key sms-log-1
simp devices events "$DEVICE_ID" --after 0 --type notifications.posted
simp webhooks create --delivery-url https://hooks.example/simp --events notifications.posted --events signals.status --input webhook-secret.json
```

Replace the example numbers with a recipient who agreed to the test.

## Development

```sh
bun test cli/tests      # from the repo root; runs the commands against the PGlite reference host
bunx tsc --noEmit       # from cli/
```
