# Security Policy

## Supported versions

Only the latest commit on `main` is supported with security updates. Older
releases are not patched.

## Reporting a vulnerability

Please **do not** file a public GitHub issue for security problems. Email
`security@anytech.dev` (or open a [GitHub security advisory][advisory]) with:

- A description of the vulnerability and its impact
- Reproduction steps or a proof of concept
- The commit hash or version you tested against

We aim to acknowledge new reports within 3 business days and to publish a fix
before any public disclosure. We follow coordinated disclosure and credit
reporters on request.

[advisory]: https://github.com/anytech/sender/security/advisories/new

## Notes on this project's threat model

- The `x-server-secret` header is a bearer credential. Anyone with it can
  read and write every device, every message, and every webhook. Treat it
  like a database root password.
- Per-device `x-api-key` values are returned **exactly once** at
  registration (`POST /devices`). The server stores only the SHA-256 hex
  digest. A lost key cannot be recovered — the device must re-register.
- The Android app stores the API key in `SharedPreferences`. If you fork
  the app, consider moving it to `EncryptedSharedPreferences` or the
  Android Keystore.
- Webhook payloads are signed with HMAC-SHA256 in the `X-Anytech-Signature`
  header. Subscribers **must** verify the signature before acting on the
  payload. See `spec/webhooks.md`.

This is general-purpose gateway software. You are responsible for hardening
it for your deployment (TLS, rate limiting, network policy, key rotation).
