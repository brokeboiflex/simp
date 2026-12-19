`assets/scrcpy-server-v3.3.3.jar` is the unmodified official `scrcpy-server`
release artifact from https://github.com/Genymobile/scrcpy/releases/tag/v3.3.3
(`e5e58b1b307d92cbe3432431a9e22cd648f8d4d1`, Apache-2.0):

- Release asset URL:
  `https://github.com/Genymobile/scrcpy/releases/download/v3.3.3/scrcpy-server-v3.3.3`
- Size: `90,164` bytes
- SHA-256: `7e70323ba7f259649dd4acce97ac4fefbae8102b2c6d91e2e7be613fd5354be0`

SIMP bundles `scrcpy-server-v3.3.3.jar` exclusively inside `:providers:screen`
so APKs built without the `screen` feature never carry the server payload. At
session start, `PrivilegedBroker` (`uid 2000`) verifies the exact SHA-256 digest
in memory before staging the JAR into a private `0700` owner-scoped directory
under `/data/local/tmp` (`0400`, symlink-rejected, atomic rename) and launching
`com.genymobile.scrcpy.Server` over a private abstract `LocalServerSocket`
bridged to `ParcelFileDescriptor` socket pairs.

The Apache License 2.0 text is bundled in `screen` APKs at
`assets/licenses/scrcpy.txt`.
