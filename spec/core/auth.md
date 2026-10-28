# SIMP authorization

The server/device credentials and hashing rules in `../auth.md` still apply.
Registration now requires an enrollment token or admin authentication.
Per-capability grants are administered through `/devices/{id}/capabilities`.
Commands require a grant and, once advertised, the compiled phone capability.
Only the owning device key may open its command/audio socket or report results.
Only admin may submit voice commands, change grants, create enrollments or attach
to raw audio. No credentials are accepted in URLs. WebSocket browser clients
should use a trusted backend because browser APIs cannot set these headers.

Signed commands use the exact payload bytes described in `transport.md`.
Phone consent is separate: gateway enabled, voice enabled, Shizuku approved,
and the phone selected as default dialer are required locally. Server-side
permission never silently grants Android permissions or the dialer role.
