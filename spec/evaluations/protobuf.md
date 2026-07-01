# Protobuf for the storage contract — evaluation

Should the [storage contract](../storage-contract.md) be expressed in
[Protobuf](https://protobuf.dev/) instead of markdown pseudocode?

This is a deliberate evaluation, not a roadmap. The conclusion is
"not yet" — and the steps below explain when that answer would change.

## What Protobuf would give us

A `.proto` file with `service` and `message` declarations can be
codegen'd into TypeScript, Python, Go, Rust, Java, C++, and ~20 other
languages. The generated code is type-checked, IDL-validated, and
binary-serializable. The standard toolchain (`buf`, `protoc`) is
mature, and there are pre-built CI actions for both.

For our three Store interfaces, the equivalent `.proto` would look
roughly like:

```proto
syntax = "proto3";
package anytech.sender.v1;

service DeviceStore {
  rpc Create(NewDevice) returns (Device);
  rpc GetById(GetByIdRequest) returns (Device);
  rpc GetByApiKeyHash(GetByApiKeyHashRequest) returns (Device);
  rpc Update(UpdateDeviceRequest) returns (Device);
  rpc List(ListDevicesRequest) returns (ListDevicesResponse);
  rpc IncrementSentCount(IncrementCountRequest) returns (google.protobuf.Empty);
  rpc IncrementReceivedCount(IncrementCountRequest) returns (google.protobuf.Empty);
  rpc Totals(google.protobuf.Empty) returns (StatsTotals);
}

message Device {
  string id = 1;
  bool   enabled = 2;
  optional string fcm_token = 3;
  optional string api_key_hash = 4;
  // … full field list …
  int64  sent_sms_count = 14;
  int64  received_sms_count = 15;
  google.protobuf.Timestamp created_at = 16;
  google.protobuf.Timestamp updated_at = 17;
}
```

…and similar for `SmsStore` and `WebhookStore`.

## When Protobuf is the right call

- **>3 language SDKs are live and maintained.** Protobuf's payoff is
  proportional to the number of consumers. At 1 SDK (current state) the
  toolchain overhead is net negative. At 4+ it pays for itself in
  reduced drift and faster SDK bring-up.
- **Drift is observed in practice.** The CI check we added
  (`spec.yml → check-generated-types`) catches the OpenAPI / TS drift
  case. If storage interfaces become the drift source — e.g. a Python
  SDK ships with subtly different semantics — Protobuf is the fix.
- **The contract becomes RPC-shaped.** If we want SDKs to talk to a
  central "gateway" service instead of embedding the storage adapter
  in-process, Protobuf's gRPC transport is the obvious wire format.
- **The team is comfortable with `protoc` and the build overhead.** It
  is not a small addition to a beginner-friendly repo.

## Why we are NOT migrating now

1. **1 SDK is live, 0 are planned.** The current markdown pseudocode
   has been read by exactly one team (us). We have no evidence it's
   hard to port to other languages.
2. **The drift risk is already addressed.** The JSON Schema
   codegen-pipeline for HTTP types (the only contract that has actually
   drifted) is now enforced by CI. Storage contracts haven't drifted
   because there is only one implementation.
3. **The toolchain cost is real.** Adding `buf`, `protoc`, generated
   `.pb.go` / `.pb.py` / `.pb.ts` files, and a generated-vs-checked-in
   diff check is a significant repo-footprint increase. It is the
   right cost at 4+ SDKs; it is overhead at 1.
4. **Markdown is friendlier for contributors.** A potential Python or
   Go contributor can read the storage contract and start coding in
   10 minutes. A `.proto` file requires understanding Protobuf's
   field types, RPC semantics, and the `protoc` build step before
   they can write a line of their SDK.
5. **Protobuf is over-fitted to wire serialization.** The storage
   contract is *not* a wire format — it's an in-process API. Encoding
   "increment count by N" as RPC and then immediately re-marshaling
   it inside the SDK is wasted ceremony. The current async-functions-
   over-interfaces approach is closer to the actual use case.

## Migration path (if/when we change our mind)

When the conditions above flip, the migration is:

1. Write `spec/storage.proto` with `service` + `message` definitions
   that mirror the current pseudocode.
2. Add a `buf.gen.yaml` with the language list we support.
3. Add a CI job that runs `buf generate` and `buf lint` and diffs
   generated files.
4. Each SDK stops hand-writing the `Stores` interface and consumes
   the generated client. The storage adapter becomes a server.
5. Update `spec/storage-contract.md` to redirect to `storage.proto`,
   or delete it in favor of the `.proto`.

Estimated effort: 2–3 days for one engineer, mostly testing
codegen-tool edges. The contract change itself is zero — the markdown
is already in the right shape to translate 1:1.

## What we should NOT do

- Adopt Protobuf "just in case." It will cost more than it saves at
  the current scale.
- Half-migrate: keep the HTTP contract in OpenAPI and the storage
  contract in Protobuf. That fragments the toolchain for no benefit.
- Use Protobuf for *data* types only (without the `service`
  definitions) and keep interfaces in markdown. That gets us the
  worst of both: codegen for shapes we already cover with JSON
  Schema, and still hand-maintained interfaces.
