# SIMP authorization

The server/device credentials and hashing rules in `../auth.md` still apply.
Registration now requires an enrollment token or admin authentication.
Per-capability grants are administered through `/devices/{id}/capabilities`.
Commands require a grant and, once advertised, the compiled phone capability.
Only the owning device key may open its command/audio socket, pull pending
commands, report results (`POST /devices/{id}/results`), or publish device
events (`POST /devices/{id}/events`).
Only admin may submit commands via `POST /devices/{id}/commands` (including
`voice`, `notifications`, `signals`, and `ui` commands), change grants, create
enrollments or attach to raw audio. Existing device-scoped SMS HTTP routes keep
their credentials. No credentials are accepted in URLs. WebSocket browser
clients should use a trusted backend because browser APIs cannot set these
headers.

Signed commands use the exact payload bytes described in `transport.md`.
Phone consent is separate for every module: gateway enabled; for `voice`, voice
enabled, Shizuku approved, and the phone selected as default dialer; for
`notifications`, local notification mirroring enabled and Android Notification
Access granted in system settings; for `signals`, local signals & logs enabled
and runtime permissions (`READ_PHONE_STATE`/`READ_PHONE_NUMBERS`,
`READ_CALL_LOG`, `READ_SMS`) granted explicitly; for `ui`, local UI automation
enabled and Android Accessibility Access granted in system settings. Server-side
grants never silently grant Android permissions, Notification Access,
Accessibility Access, Shizuku access, or the dialer role.
