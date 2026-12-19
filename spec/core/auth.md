# SIMP authorization

The server/device credentials and hashing rules in `../auth.md` still apply.
Registration now requires an enrollment token or admin authentication.
Per-capability grants are administered through `/devices/{id}/capabilities`.
Commands require a grant and, once advertised, the compiled phone capability.
Only the owning device key may open its command/audio/screen socket, pull pending
commands, report results (`POST /devices/{id}/results`), publish device
events (`POST /devices/{id}/events`), or act as the device peer on
`/devices/{id}/streams/{streamId}`.
Only admin may submit commands via `POST /devices/{id}/commands` (including
`voice`, `notifications`, `signals`, `ui`, `screen`, and `data` commands), change grants, create
enrollments, attach as a consumer to raw audio or live screen streams, or act as
the consumer peer on `/devices/{id}/streams/{streamId}`. Existing device-scoped SMS HTTP routes keep
their credentials. No credentials are accepted in URLs. WebSocket browser
clients should use a trusted backend because browser APIs cannot set these
headers.

Signed commands use the exact payload bytes described in `transport.md`.
Phone consent is separate for every module: gateway enabled; for `voice`, voice
enabled, privileged broker / Shizuku approved, and the phone selected as default dialer; for
`notifications`, local notification mirroring enabled and Android Notification
Access granted in system settings; for `signals`, local signals & logs enabled
and runtime permissions (`READ_PHONE_STATE`/`READ_PHONE_NUMBERS`,
`READ_CALL_LOG`, `READ_SMS`) granted explicitly; for `ui`, local UI automation
enabled and Android Accessibility Access granted in system settings; for
`screen`, local screen streaming enabled and SIMP's `uid 2000` privileged broker
(or authorized external Shizuku v13+ fallback) active; for `data`, local data &
app access enabled plus Android Contacts/Storage runtime permissions or SIMP's
`uid 2000` privileged broker as required by each sub-capability. Server-side
grants never silently grant Android permissions, Notification Access,
Accessibility Access, Wireless-ADB pairing, Shizuku access, or the dialer role.
