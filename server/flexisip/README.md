# Flexisip for SIMP

One Flexisip 2.6.2 proxy process provides TLS registration, file-based digest
authentication and an SRTP packet relay. No database, Redis, account manager,
transcoder, presence server or B2BUA is started. The image installs the pinned
`bc-flexisip=2.6.2-1` package from Belledonne's signed Debian repository.

## Requirements

- Linux x86-64 with Docker Compose. The official package used here is amd64;
  Docker Desktop on an ARM Mac can run it under emulation for testing.
- A DNS hostname pointing to the host, with a valid certificate and private
  key. Both the Android phone and the softphone must trust that certificate.
- TCP 5061 for SIP/TLS; UDP 10000–10099 for media. Use the host's public address
  or forward those ports without changing their numbers. No plaintext SIP
  listener is opened. The service uses host networking on Linux.
- Start with the supplied 256 MiB memory and 0.5 CPU limits. These are limits,
  not measured capacity guarantees. MergeDirect used about 14 MiB idle with
  the phone registered; the local synthetic test used about 25 MiB under amd64
  emulation. Measure the deployment under its actual call load.
- A softphone supporting TLS, **SDES-SRTP** with
  `AES_CM_128_HMAC_SHA1_80`, G.722 or G.711, and SIP 302 redirection preserving
  the original `To` identity. WebRTC-only/DTLS-SRTP clients are not compatible.
- Phone requirements and carrier activation remain in
  [the gateway guide](../../docs/phone-gateway.md). A proxy cannot make an
  unsupported Android audio HAL work.

## Prepare and start

Run these commands from this directory on the target host:

```sh
python3 prepare.py --host smsgateway.mergedirect.customers.anytech.click
```

`runtime/` is ignored by Git. The generated `accounts.json`, digest database and
configuration are private (mode 0600); passwords are never printed. Re-running
the command retains passwords and the proxy instance ID. Protect the entire
directory as a credential store. `simp` is the phone account, and `1000` is the
operator account. Only provision credentials for people allowed to use the SIM.

Install the matching certificate as `runtime/tls/fullchain.pem` and its key as
`runtime/tls/privkey.pem`. On MergeDirect the existing Traefik ACME store already
contains the SMS gateway hostname, so use:

```sh
python3 certificate_from_traefik.py \
  --acme /etc/dokploy/traefik/dynamic/acme.json \
  --host smsgateway.mergedirect.customers.anytech.click \
  --output runtime/tls
docker compose build
docker compose up -d
docker compose logs --tail 30
```

The certificate helper validates the hostname, key pair and at least 24 hours
of remaining validity before replacing files. It reads the existing ACME store;
it does not request certificates or alter Traefik. With this directory installed
at `/opt/simp-flexisip`, install the supplied MergeDirect timer:

```sh
cp simp-flexisip-certificate.service simp-flexisip-certificate.timer /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now simp-flexisip-certificate.timer
```

The timer copies renewals every five minutes. Flexisip checks the files every
minute and reloads them. Other hosts must adjust the service paths and hostname.
Do not enable debug logging on a live instance:
upstream debug logs can include credentials and SDES key material.

The container has no Linux capabilities and cannot modify firewall rules.
Configure permitted networks/rate limits at the host or provider firewall.
File digest authentication is mandatory; foreign SIP domains are discarded.
The Compose log driver bounds stdout logs, and temporary files are limited to
16 MiB. Registrations are in memory; clients must reconnect/register after a
proxy restart. Stop with `docker compose down`; credentials remain in `runtime/`.

## Phone and softphone settings

Read the generated accounts privately; never paste their passwords into chat,
source files or shell command arguments.

| Setting | Android SIMP | Operator softphone |
|---|---|---|
| Domain / server | Generated `host` | Same host |
| Port / transport | 5061 / TLS | 5061 / TLS; use this as outbound proxy |
| Username | `simp` | `1000` |
| Password | `phone.password` | `operator.password` |
| Inbound destination | `1000` | Not applicable |
| Media | Mandatory SDES-SRTP | Mandatory SDES-SRTP; disable ICE for this setup |
| Codec | Offers G.722, then G.711 | Prefer G.722 for wideband; G.711 remains available for compatible narrowband peers |

For outgoing cellular calls, dial the full `+countrycode...` number. Flexisip
authenticates the operator and returns a 302 pointing to the phone's `simp`
account. The softphone follows that contact while retaining the original
number in `To`; the registrar resolves the phone's current TLS connection.
Clients that prompt for redirects need that prompt accepted. An API-controlled
SIP client can instead call `sip:simp@HOST` with `X-GSM-Forward: +number`.
Do not call the bare `simp` account without a cellular target.

Incoming cellular calls and REST-initiated SIP calls ring `1000`. SIMP's SIP
`From` remains the authenticated `simp` identity; cellular caller ID is carried
in `P-Asserted-Identity` and the display name. Both legs use the proxy's media
relay. One Android phone can bridge one cellular call at a time. This setup
routes outgoing calls to one phone; it does not implement a multi-phone pool.

## Verification without a SIM call

`test_proxy.py` is restricted to the literal hostname `flexisip.test` and two
synthetic clients. It cannot be pointed at a live phone. It verifies trusted
TLS, SHA-256/qop digest authentication, wrong-password rejection, number
redirection, both call directions, caller identity, ACK, BYE, CANCEL and an
independent libsrtp encrypted packet vector relayed unchanged both ways.

Run [test.sh](test.sh) with Docker and OpenSSL installed. The disposable network,
container and certificate are isolated from live credentials and removed on
exit. No cellular call or SMS is made. Android's separate
`SipProxyContractTest` covers digest vectors, repeated Via/Record-Route fields,
dialog route sets and registration identity.

These checks establish SIP transport and relay behavior. They do not prove
audible two-way SIM audio, carrier credit, softphone UX or device compatibility.
Complete the real-call acceptance steps in the gateway guide after activating
the SIM and agreeing on the test recipient.

References: [official installation](https://wiki.linphone.org/xwiki/wiki/public/view/Flexisip/Core%20servers/Installation/),
[file authentication](https://wiki.linphone.org/xwiki/wiki/public/view/Flexisip/HOWTOs/Minimal%20registrar%20with%20authentication/),
[Flexisip 2.6.2 source](https://github.com/BelledonneCommunications/flexisip/tree/2.6.2),
[SIP routing and redirection, RFC 3261](https://www.rfc-editor.org/rfc/rfc3261.html).
