# Authentication

SIMP adds enrollment and capability scopes as specified in [core/auth.md](core/auth.md).
The two existing credentials remain valid for SMS.

## The two credentials

### `x-server-secret`

A single shared string set on the server (e.g. `SERVER_SECRET` env var)
and distributed to every backend that needs cross-device access. The
same value MAY be sent in `Authorization: Bearer <secret>` instead (with
the `Bearer` scheme matched case-insensitively per RFC 9110 §11.1).

Grants: full read/write on every device, every batch, every webhook
subscription, and `GET /stats`. This is the admin credential.

### `x-api-key`

A per-device key, returned **once** by `POST /devices` (in the response
body as `apiKey`) and never stored in plain text. The device's row
holds only `apiKeyHash`, the SHA-256 hex digest of the key.

Grants: full read/write on **its own device's resources only**. A key
issued for device A cannot read, send, update, or delete anything on
device B; the SDK rejects the call with `403 Forbidden`.

Format: `sk_<base64url>` where the base64url decodes to 24 random bytes.
Example: `sk_3Kj29dQw…`.

## Hashing

| Step | Rule |
|---|---|
| Generate the plain key | `sk_` + 24 random bytes, base64url-encoded. A host MAY supply the 24 bytes instead, from a keyed hash (such as HMAC-SHA-256) under a secret only it holds of a value unique to the registration, such as the enrollment token. |
| Store the hash | `SHA-256(plain).hex()` (lowercase hex). |
| Verify | Hash the incoming key, constant-time-compare against the stored hash. |
| Never | Log, echo or persist the plain key, or return it to anyone but the registering phone. |

A registration response can be lost after the server committed it. A host that
derives keys as above may answer a retry of the same registration (same
enrollment token and body) with the original response, key included, by
rebuilding the key instead of storing it, and only while the device still holds
that key. A host that does not derives nothing and stores nothing: the phone
needs a new enrollment, as for any failed registration.

Use a constant-time comparison (`timingSafeEqual` in Node, `hmac.compare_digest`
in Python, `subtle.ConstantTimeCompare` in Go, `subtle::ConstantTimeEq` in
Rust). String `==` is timing-leaky and is not acceptable.

## HTTP semantics

The protocol is HTTP-header-based, not cookie-based, and not OAuth-based.

| Endpoint shape | ServerSecret | DeviceApiKey |
|---|---|---|
| `POST /devices` (registration) | required, or one-use enrollment token | rejected |
| `GET /devices` (list) | required | rejected |
| `GET /stats` | required | rejected |
| `/webhooks/...` (all) | required | rejected |
| `GET/PATCH /devices/:id` | allowed | allowed (own device only) |
| `/devices/:id/send-sms`, `send-bulk-sms`, `receive-sms`, `sms-status`, `messages`, `get-received-sms`, `sms/...`, `sms-batch/...` | allowed | allowed (own device only) |
| `GET /sms-batch/:smsBatchId/message` | allowed | allowed (own device only) |

When a route accepts both credentials, the SDK MUST accept either. The
caller picks.

## Revocation

Disabling a device with `x-server-secret` (`PATCH /devices/:id` with
`enabled: false`) revokes its API key: the SDK sets `apiKeyHash` to `null`
in the same request, so the key stops authenticating at once and the phone's
live connections close. Only a new enrollment brings the phone back, as a new
device. Disabling with the device's own key only pauses it and keeps the key,
so the phone can resume itself.

A device whose key was revoked cannot be enabled again: the SDK answers
`409 Conflict`, because the backend would push to a phone that can no longer
authenticate.

The phone treats `401` or `403` on its own callbacks (`sms-status`,
`receive-sms`) as final and drops that callback instead of retrying it: a
missing, revoked or foreign key never authenticates again.

## Failure modes

| Situation | SDK response |
|---|---|
| Header missing entirely | `401 Unauthorized` |
| Header present but malformed | `401 Unauthorized` |
| `x-server-secret` does not match the configured value | `401 Unauthorized` |
| `x-api-key` does not match any device's hash | `403 Forbidden` |
| `x-api-key` was revoked by an admin disable | `403 Forbidden` |
| `x-api-key` matches but is for a different device than the URL | `403 Forbidden` |
| Device does not exist | `404 Not Found` |

The 401 vs 403 split is intentional: 401 means "we don't know who you
are"; 403 means "we know who you are but you can't do this". Some
implementations collapse these for simplicity; the protocol is
indifferent, but the split is what the reference JS SDK does.

## What the protocol is NOT

- Not OAuth. Capability grants are local to SIMP; no OAuth server is required.
- Not cookie-based. The Android app stores the API key in
  SharedPreferences and sends it as a header.
- Not mTLS. Optional, and entirely up to the deployer.
- Not SSO. Layer it on top if you need it.

If you need OAuth in front of this protocol, do it at a reverse proxy
(Keycloak, Auth0, …) that injects `x-server-secret` based on the
authenticated principal.
