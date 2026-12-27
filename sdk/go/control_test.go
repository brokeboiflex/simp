package simp_test

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"strings"
	"testing"

	simp "github.com/brokeboiflex/simp/sdk/go"
)

func TestValidateAll43CommandsAndRejections(t *testing.T) {
	u1 := simp.NewUUID()
	u2 := simp.NewUUID()
	u3 := simp.NewUUID()
	streamID := "stream_0123456789abcdef"
	sessionID := "scr_session_01"

	validCases := []struct {
		typ    string
		scope  simp.Scope
		params map[string]any
	}{
		// SMS (3)
		{"sms.send", simp.ScopeSMS, map[string]any{"smsId": u1, "smsBatchId": u2, "message": "hello", "recipients": []any{"+48123456789"}, "simNumber": 1}},
		{"mms.send", simp.ScopeSMS, map[string]any{"smsId": u1, "smsBatchId": u2, "message": "", "recipients": []any{"+48123456789"}, "subject": "Subj", "attachments": []any{map[string]any{"id": u3, "contentType": "image/jpeg", "name": "a.jpg", "size": 123}}}},
		{"sms.unseal", simp.ScopeSMS, map[string]any{"enabled": true, "maxCount": 999999, "intervalMs": 1, "reboot": false}},
		// Voice (6)
		{"voice.preflight", simp.ScopeVoice, map[string]any{}},
		{"voice.configure", simp.ScopeVoice, map[string]any{"host": "pbx.example.com", "port": 5061, "username": "u1", "password": "pw", "inboundNumber": "100", "simNumber": 2}},
		{"voice.dial", simp.ScopeVoice, map[string]any{"number": "+48123456789", "mode": "raw"}},
		{"voice.answer", simp.ScopeVoice, map[string]any{"callId": "call-1", "mode": "raw"}},
		{"voice.hangup", simp.ScopeVoice, map[string]any{"callId": "call-1"}},
		{"voice.dtmf", simp.ScopeVoice, map[string]any{"callId": "call-1", "digit": "#"}},
		// Notifications (4)
		{"notifications.list", simp.ScopeNotifications, map[string]any{"packageName": "com.example.app", "includeOngoing": false, "limit": 25}},
		{"notifications.dismiss", simp.ScopeNotifications, map[string]any{"key": "0|com.example|1|null|100"}},
		{"notifications.action", simp.ScopeNotifications, map[string]any{"key": "0|com.example|1|null|100", "actionIndex": 0, "replyText": "On my way\nThanks!"}},
		{"notifications.configure", simp.ScopeNotifications, map[string]any{"allowPackages": []any{"com.a"}, "denyPackages": []any{"com.b"}, "includeOngoing": true, "maxTextLength": 500}},
		// Signals (3)
		{"signals.status", simp.ScopeSignals, map[string]any{}},
		{"signals.call_log", simp.ScopeSignals, map[string]any{"since": 100, "until": 200, "afterId": 5, "type": "incoming", "number": "+48111", "limit": 50, "order": "desc"}},
		{"signals.sms_log", simp.ScopeSignals, map[string]any{"since": 100, "until": 200, "box": "inbox", "address": "+48111", "maxBodyLength": 500}},
		// UI (10)
		{"ui.tree", simp.ScopeUI, map[string]any{"format": "compact", "singleWindow": false, "maxDepth": 20, "maxNodes": 200}},
		{"ui.find", simp.ScopeUI, map[string]any{"textContains": "Sign in", "clickable": true, "limit": 10}},
		{"ui.tap", simp.ScopeUI, map[string]any{"x": 120, "y": 340, "doubleTap": true}},
		{"ui.type", simp.ScopeUI, map[string]any{"hint": "Email", "text": "a@b.co 😀", "mode": "replace", "submit": true}},
		{"ui.scroll", simp.ScopeUI, map[string]any{"direction": "down", "steps": 3, "findTextContains": "Settings"}},
		{"ui.gesture", simp.ScopeUI, map[string]any{"strokes": []any{map[string]any{"points": []any{map[string]any{"x": 10, "y": 10}, map[string]any{"x": 100, "y": 200}}, "startTimeMs": 0, "durationMs": 300}}}},
		{"ui.global", simp.ScopeUI, map[string]any{"action": "wake"}},
		{"ui.wait", simp.ScopeUI, map[string]any{"state": "idle", "timeoutMs": 3000, "quietPeriodMs": 500}},
		{"ui.screenshot", simp.ScopeUI, map[string]any{"format": "webp", "maxDimension": 1024, "quality": 70, "maxBytes": 72000}},
		{"ui.service", simp.ScopeUI, map[string]any{"enabled": false}},
		// Screen (2)
		{"screen.start", simp.ScopeScreen, map[string]any{"sessionId": sessionID, "codec": "h264", "maxSize": 1280, "maxFps": 30, "bitRate": 4000000, "control": true, "wake": true}},
		{"screen.stop", simp.ScopeScreen, map[string]any{"sessionId": sessionID}},
		// Data (15)
		{"data.contacts.list", simp.ScopeData, map[string]any{"query": "Alice", "limit": 20, "offset": 0}},
		{"data.contacts.upsert", simp.ScopeData, map[string]any{"displayName": "Alice", "phones": []any{map[string]any{"number": "+48123456789", "type": "mobile"}}, "emails": []any{map[string]any{"address": "a@b.co", "type": "work"}}, "organization": map[string]any{"company": "Acme"}, "note": "VIP"}},
		{"data.contacts.delete", simp.ScopeData, map[string]any{"lookupKey": "0r1-2A"}},
		{"data.clipboard.get", simp.ScopeData, map[string]any{}},
		{"data.clipboard.set", simp.ScopeData, map[string]any{"text": "Copied emoji \U0001F680"}},
		{"data.files.list", simp.ScopeData, map[string]any{"path": "/sdcard/Download", "limit": 100, "offset": 0}},
		{"data.files.stat", simp.ScopeData, map[string]any{"path": "/sdcard/Download/a.txt"}},
		{"data.files.mkdir", simp.ScopeData, map[string]any{"path": "/sdcard/SimpTest", "parents": true}},
		{"data.files.delete", simp.ScopeData, map[string]any{"path": "/sdcard/SimpTest/file.txt", "recursive": false}},
		{"data.files.pull", simp.ScopeData, map[string]any{"path": "/sdcard/Download/a.txt", "streamId": streamID}},
		{"data.files.push", simp.ScopeData, map[string]any{"path": "/sdcard/Download/b.txt", "streamId": streamID, "mode": "overwrite", "parents": true}},
		{"data.apps.list", simp.ScopeData, map[string]any{"includeSystem": false, "query": "maps", "limit": 50, "offset": 0}},
		{"data.apps.launch", simp.ScopeData, map[string]any{"packageName": "com.example.app"}},
		{"data.apps.install", simp.ScopeData, map[string]any{"streamId": streamID, "allowDowngrade": false, "grantRuntimePermissions": true}},
		{"data.apps.uninstall", simp.ScopeData, map[string]any{"packageName": "com.example.app", "keepData": false}},
	}

	if len(validCases) != 43 {
		t.Fatalf("expected exactly 43 command types, got %d", len(validCases))
	}
	seenTypes := map[string]bool{}
	for _, tc := range validCases {
		seenTypes[tc.typ] = true
		gotScope, err := simp.ValidateCommand(simp.CommandInput{
			Type:           tc.typ,
			Params:         tc.params,
			IdempotencyKey: "idem-" + tc.typ,
		})
		if err != nil {
			t.Fatalf("valid command %s failed validation: %v", tc.typ, err)
		}
		if gotScope != tc.scope {
			t.Fatalf("command %s scope=%s, want %s", tc.typ, gotScope, tc.scope)
		}
	}
	if len(seenTypes) != 43 {
		t.Fatalf("duplicate command type in table, unique=%d", len(seenTypes))
	}

	// Negative validation cases across tricky invariants:
	rawRejectJSONCases := []struct {
		name string
		raw  string
	}{
		{"unknown command type", `{"type":"unknown.cmd","params":{},"idempotencyKey":"k1"}`},
		{"extra top-level field", `{"type":"signals.status","params":{},"idempotencyKey":"k1","extra":1}`},
		{"explicit null ttlMs", `{"type":"signals.status","params":{},"idempotencyKey":"k1","ttlMs":null}`},
		{"float ttlMs", `{"type":"signals.status","params":{},"idempotencyKey":"k1","ttlMs":1500.5}`},
		{"ttl > 300000 on non-sms", `{"type":"ui.tree","params":{},"idempotencyKey":"k1","ttlMs":300001}`},
		{"ttl > 300000 on sms.unseal", `{"type":"sms.unseal","params":{},"idempotencyKey":"k1","ttlMs":300001}`},
		{"sms.unseal maxCount when enabled=false", `{"type":"sms.unseal","params":{"enabled":false,"maxCount":100},"idempotencyKey":"k1"}`},
		{"sms.unseal intervalMs when enabled=false", `{"type":"sms.unseal","params":{"enabled":false,"intervalMs":100},"idempotencyKey":"k1"}`},
		{"sms.unseal explicit null enabled", `{"type":"sms.unseal","params":{"enabled":null},"idempotencyKey":"k1"}`},
		{"sms.unseal out-of-range maxCount", `{"type":"sms.unseal","params":{"maxCount":0},"idempotencyKey":"k1"}`},
		{"explicit null optional param", `{"type":"ui.tree","params":{"format":null},"idempotencyKey":"k1"}`},
		{"unknown param key", `{"type":"signals.status","params":{"foo":1},"idempotencyKey":"k1"}`},
		{"float integer param", `{"type":"notifications.list","params":{"limit":1.5},"idempotencyKey":"k1"}`},
		{"NUL byte in string", `{"type":"data.clipboard.set","params":{"text":"abc\u0000def"},"idempotencyKey":"k1"}`},
		{"lone high UTF-16 surrogate", `{"type":"data.clipboard.set","params":{"text":"bad \ud800 here"},"idempotencyKey":"k1"}`},
		{"lone low UTF-16 surrogate", `{"type":"data.clipboard.set","params":{"text":"bad \udc00 here"},"idempotencyKey":"k1"}`},
		{"protected root / delete", `{"type":"data.files.delete","params":{"path":"/sdcard/.."},"idempotencyKey":"k1"}`},
		{"protected recursive root /sdcard", `{"type":"data.files.delete","params":{"path":"/sdcard/foo/..","recursive":true},"idempotencyKey":"k1"}`},
		{"protected recursive root /storage/emulated/0", `{"type":"data.files.delete","params":{"path":"/storage/emulated/0/","recursive":true},"idempotencyKey":"k1"}`},
		{"ui.tap conflicting addressing modes", `{"type":"ui.tap","params":{"x":10,"y":20,"text":"OK"},"idempotencyKey":"k1"}`},
		{"ui.tap snapshotId without nodeId", `{"type":"ui.tap","params":{"snapshotId":"s1"},"idempotencyKey":"k1"}`},
		{"ui.tap longPress + doubleTap", `{"type":"ui.tap","params":{"x":10,"y":20,"longPress":true,"doubleTap":true},"idempotencyKey":"k1"}`},
		{"ui.tap fallbackToGesture with coords", `{"type":"ui.tap","params":{"x":10,"y":20,"fallbackToGesture":true},"idempotencyKey":"k1"}`},
		{"ui.type text with mode=clear", `{"type":"ui.type","params":{"mode":"clear","text":"x"},"idempotencyKey":"k1"}`},
		{"ui.type append empty text", `{"type":"ui.type","params":{"mode":"append","text":""},"idempotencyKey":"k1"}`},
		{"ui.wait idle with selector", `{"type":"ui.wait","params":{"state":"idle","text":"Hi"},"idempotencyKey":"k1"}`},
		{"ui.wait present without selector", `{"type":"ui.wait","params":{"state":"present"},"idempotencyKey":"k1"}`},
		{"ui.gesture duration > 15000", `{"type":"ui.gesture","params":{"strokes":[{"points":[{"x":1,"y":1}],"startTimeMs":8000,"durationMs":8000}]},"idempotencyKey":"k1"}`},
		{"notifications.configure empty", `{"type":"notifications.configure","params":{},"idempotencyKey":"k1"}`},
		{"notifications.configure duplicate package", `{"type":"notifications.configure","params":{"allowPackages":["com.a","com.a"]},"idempotencyKey":"k1"}`},
		{"signals.call_log since > until", `{"type":"signals.call_log","params":{"since":500,"until":100},"idempotencyKey":"k1"}`},
		{"voice.dial local non-intl number", `{"type":"voice.dial","params":{"number":"1234567","mode":"raw"},"idempotencyKey":"k1"}`},
		{"data.apps.launch single-segment package", `{"type":"data.apps.launch","params":{"packageName":"settings"},"idempotencyKey":"k1"}`},
		{"screen.start short sessionId", `{"type":"screen.start","params":{"sessionId":"short"},"idempotencyKey":"k1"}`},
	}

	for _, tc := range rawRejectJSONCases {
		var in simp.CommandInput
		if err := json.Unmarshal([]byte(tc.raw), &in); err != nil {
			t.Fatalf("%s: unexpected JSON syntax failure: %v", tc.name, err)
		}
		if _, err := simp.ValidateCommand(in); err == nil {
			t.Fatalf("%s: expected 400 validation failure, but succeeded", tc.name)
		}
	}

	// Valid emoji surrogate pair in raw JSON MUST pass!
	var validSurrogatePair simp.CommandInput
	if err := json.Unmarshal([]byte(`{"type":"data.clipboard.set","params":{"text":"Hello \ud83d\ude00!"},"idempotencyKey":"k-emoji"}`), &validSurrogatePair); err != nil {
		t.Fatalf("unmarshal valid surrogate pair: %v", err)
	}
	if _, err := simp.ValidateCommand(validSurrogatePair); err != nil {
		t.Fatalf("valid emoji surrogate pair rejected: %v", err)
	}

	// > 32 KiB command envelope rejected.
	hugeText := strings.Repeat("a", 32000)
	var hugeCmd simp.CommandInput
	hugeCmd.Type = "data.clipboard.set"
	hugeCmd.IdempotencyKey = strings.Repeat("k", 128)
	hugeCmd.Params = map[string]any{"text": hugeText + strings.Repeat("b", 900)}
	if _, err := simp.ValidateCommand(hugeCmd); err == nil {
		t.Fatal("expected >32 KiB command to be rejected")
	}
}

func TestControlPlaneSigningIdempotencyEventsAndCompaction(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()
	nowMs := int64(1_700_000_000_000)
	cp := simp.NewControlPlane(stores.Devices, state, func() int64 { return nowMs })

	var fanoutCount int
	cp.OnEvent = func(_ context.Context, _ string, _ simp.DeviceEvent) error {
		fanoutCount++
		return nil
	}

	// Enrollment create -> consume once -> second consume returns 403.
	enr, err := cp.Enrollment(ctx, simp.AllScopes, map[string]any{"tenant": "acme"})
	if err != nil {
		t.Fatalf("Enrollment: %v", err)
	}
	consumed, err := cp.ConsumeEnrollment(ctx, enr.Token)
	if err != nil || len(consumed.Scopes) != 7 || consumed.Metadata["tenant"] != "acme" {
		t.Fatalf("ConsumeEnrollment: %+v err=%v", consumed, err)
	}
	if _, err := cp.ConsumeEnrollment(ctx, enr.Token); err == nil {
		t.Fatal("expected 403 on second ConsumeEnrollment")
	}

	reg, err := cp.Register(ctx, simp.RegisterDeviceInput{FcmToken: "fcm-1"}, consumed.Scopes)
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	devID := reg.Device.ID

	// Submit command + durable idempotency: same params reuses ID; different params returns 409.
	rec1, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "home"},
		IdempotencyKey: "idem-home",
	})
	if err != nil {
		t.Fatalf("Submit: %v", err)
	}
	recReplay, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "home"},
		IdempotencyKey: "idem-home",
	})
	if err != nil || recReplay.ID != rec1.ID {
		t.Fatalf("idempotent replay mismatch: %+v vs %+v err=%v", recReplay, rec1, err)
	}
	_, err = cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "back"},
		IdempotencyKey: "idem-home",
	})
	var he *simp.HttpError
	if !errors.As(err, &he) || he.Status != 409 {
		t.Fatalf("expected 409 on idempotency key conflict, got %v", err)
	}

	// Signed pending command deliveries + signature verification + tamper rejection.
	deliveries, err := cp.Pending(ctx, devID)
	if err != nil || len(deliveries) != 1 {
		t.Fatalf("Pending: %+v err=%v", deliveries, err)
	}
	verifiedCmd, err := simp.VerifyCommandDelivery(deliveries[0], *reg.Device.ApiKeyHash)
	if err != nil || verifiedCmd.ID != rec1.ID || verifiedCmd.Type != "ui.global" {
		t.Fatalf("VerifyCommandDelivery failed: %+v err=%v", verifiedCmd, err)
	}
	tampered := deliveries[0]
	tampered.Signature = strings.Repeat("0", 64)
	if _, err := simp.VerifyCommandDelivery(tampered, *reg.Device.ApiKeyHash); err == nil {
		t.Fatal("expected tampered signature to fail VerifyCommandDelivery")
	}

	// VerifyCommandDelivery MUST reject '='-padded base64url payloads and unknown command types.
	rawEnvBytes, _ := json.Marshal(*verifiedCmd)
	// Ensure byte length % 3 != 0 so StdEncoding/URLEncoding emits '=' padding.
	for len(rawEnvBytes)%3 == 0 {
		rawEnvBytes = append(rawEnvBytes, ' ')
	}
	paddedB64 := base64.URLEncoding.EncodeToString(rawEnvBytes)
	mac := hmac.New(sha256.New, []byte(*reg.Device.ApiKeyHash))
	mac.Write([]byte(paddedB64))
	paddedDel := simp.CommandDelivery{
		Kind:      "command",
		Payload:   paddedB64,
		Signature: hex.EncodeToString(mac.Sum(nil)),
	}
	if _, err := simp.VerifyCommandDelivery(paddedDel, *reg.Device.ApiKeyHash); err == nil {
		t.Fatalf("expected VerifyCommandDelivery to reject '='-padded base64url payload %q", paddedB64)
	}

	badUnknownCmd := *verifiedCmd
	badUnknownCmd.Type = "ui.bogus_unknown"
	badUnknownDel, err := simp.SignCommandDelivery(badUnknownCmd, *reg.Device.ApiKeyHash)
	if err != nil {
		t.Fatalf("SignCommandDelivery badUnknownCmd: %v", err)
	}
	if _, err := simp.VerifyCommandDelivery(badUnknownDel, *reg.Device.ApiKeyHash); err == nil {
		t.Fatal("expected VerifyCommandDelivery to reject unknown command type 'ui.bogus_unknown'")
	}

	// All 6 event types + case-insensitive UUID deduplication + webhook fan-out once.
	evID := simp.NewUUID()
	sixEvents := []simp.EventInput{
		{ID: evID, Type: "voice.call", Data: map[string]any{"callId": "c1", "state": "ringing", "mode": "raw"}},
		{ID: simp.NewUUID(), Type: "voice.health", Data: map[string]any{"status": "ready"}},
		{ID: simp.NewUUID(), Type: "notifications.posted", Data: map[string]any{"key": "k1", "packageName": "com.app", "postTime": 100}},
		{ID: simp.NewUUID(), Type: "notifications.removed", Data: map[string]any{"key": "k1", "packageName": "com.app", "removedAt": 200, "reason": "click"}},
		{ID: simp.NewUUID(), Type: "signals.status", Data: map[string]any{"collectedAt": 300, "reason": "initial", "battery": map[string]any{}, "network": map[string]any{}, "sims": []any{}}},
		{ID: simp.NewUUID(), Type: "screen.session", Data: map[string]any{"sessionId": "scr_12345678", "state": "active", "codec": "h264", "width": 720, "height": 1280, "control": true}},
	}
	for _, ev := range sixEvents {
		if _, err := cp.Event(ctx, devID, ev); err != nil {
			t.Fatalf("valid event %s rejected: %v", ev.Type, err)
		}
	}
	if fanoutCount != 6 {
		t.Fatalf("expected 6 newly created events to trigger OnEvent, got %d", fanoutCount)
	}
	// Replay first event with UPPERCASE UUID -> must deduplicate and NOT increment fanoutCount!
	replayed, err := cp.Event(ctx, devID, simp.EventInput{
		ID:   strings.ToUpper(evID),
		Type: "voice.call",
		Data: map[string]any{"callId": "c1", "state": "ringing", "mode": "raw"},
	})
	if err != nil || replayed.Sequence != 1 || fanoutCount != 6 {
		t.Fatalf("duplicate event replay failed deduplication: seq=%d fanout=%d err=%v", replayed.Sequence, fanoutCount, err)
	}

	// Complete 6 large (~80 KiB) ui.screenshot commands (> 256 KiB total completed commands):
	// Completed commands MUST compact under 256 KiB WITHOUT evicting ANY of the 6 retained events!
	largeData := strings.Repeat("A", 80_000)
	var lastScreenshotID string
	for i := 0; i < 6; i++ {
		scCmd, sErr := cp.Submit(ctx, devID, simp.CommandInput{
			Type:           "ui.screenshot",
			Params:         map[string]any{"format": "webp"},
			IdempotencyKey: "shot-" + simp.NewUUID(),
		})
		if sErr != nil {
			t.Fatalf("submit screenshot %d: %v", i, sErr)
		}
		lastScreenshotID = scCmd.ID
		nowMs += 10
		if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{
			CommandID: scCmd.ID,
			Status:    "succeeded",
			Result:    map[string]any{"data": largeData},
			HasResult: true,
		}); cErr != nil {
			t.Fatalf("complete screenshot %d: %v", i, cErr)
		}
	}

	// Latest completed command MUST still be retrievable, AND all 6 events MUST still be retained!
	latestCmd, err := cp.Command(ctx, devID, lastScreenshotID)
	if err != nil || latestCmd.Status != "succeeded" {
		t.Fatalf("newest completed command was evicted: %v", err)
	}
	retainedEvents, err := cp.Events(ctx, devID, 0, nil)
	if err != nil || len(retainedEvents) != 6 {
		t.Fatalf("large command results starved retained events! got %d events, want 6", len(retainedEvents))
	}
}

func TestCommandRecordFalsyAndNullResultsRoundTrip(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()
	cp := simp.NewControlPlane(stores.Devices, state, nil)

	reg, err := cp.Register(ctx, simp.RegisterDeviceInput{FcmToken: "fcm-falsy"}, simp.AllScopes)
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	devID := reg.Device.ID

	// Pending command with HasResult == false MUST omit "result" from JSON.
	pendingCmd, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "signals.status",
		Params:         map[string]any{},
		IdempotencyKey: "pending-no-result",
	})
	if err != nil {
		t.Fatalf("Submit pending: %v", err)
	}
	if pendingCmd.HasResult {
		t.Fatal("expected pending command HasResult == false")
	}
	pendingRaw, err := json.Marshal(pendingCmd)
	if err != nil {
		t.Fatalf("Marshal pending command: %v", err)
	}
	var pendingMap map[string]json.RawMessage
	if err := json.Unmarshal(pendingRaw, &pendingMap); err != nil {
		t.Fatalf("Unmarshal pending map: %v", err)
	}
	if _, exists := pendingMap["result"]; exists {
		t.Fatalf("expected omitted result on pending command, got %s", string(pendingRaw))
	}

	cases := []struct {
		name     string
		val      any
		wantJSON string
	}{
		{"null", nil, "null"},
		{"false", false, "false"},
		{"zero", 0, "0"},
		{"empty_string", "", `""`},
		{"empty_array", []any{}, "[]"},
		{"empty_object", map[string]any{}, "{}"},
	}

	for _, tc := range cases {
		cmd, sErr := cp.Submit(ctx, devID, simp.CommandInput{
			Type:           "signals.status",
			Params:         map[string]any{},
			IdempotencyKey: "falsy-" + tc.name,
		})
		if sErr != nil {
			t.Fatalf("%s Submit: %v", tc.name, sErr)
		}
		if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{
			CommandID: cmd.ID,
			Status:    "succeeded",
			Result:    tc.val,
			HasResult: true,
		}); cErr != nil {
			t.Fatalf("%s Complete: %v", tc.name, cErr)
		}

		stored, gErr := cp.Command(ctx, devID, cmd.ID)
		if gErr != nil {
			t.Fatalf("%s Command: %v", tc.name, gErr)
		}
		if !stored.HasResult {
			t.Fatalf("%s: stored.HasResult was false after StateStore round-trip", tc.name)
		}
		raw, mErr := json.Marshal(stored)
		if mErr != nil {
			t.Fatalf("%s Marshal: %v", tc.name, mErr)
		}
		var m map[string]json.RawMessage
		if err := json.Unmarshal(raw, &m); err != nil {
			t.Fatalf("%s Unmarshal: %v", tc.name, err)
		}
		gotRes, exists := m["result"]
		if !exists {
			t.Fatalf("%s: \"result\" key was dropped from JSON: %s", tc.name, string(raw))
		}
		if string(gotRes) != tc.wantJSON {
			t.Fatalf("%s: got result JSON %s, want %s", tc.name, string(gotRes), tc.wantJSON)
		}
	}
}

func TestValidateCommandNoHTMLEscapingBloat(t *testing.T) {
	// 10,600 * 3 = 31,800 bytes of "<>&" easily fits within MaxCommandBytes (32,768)
	// when measured as real UTF-8 JSON (like JSON.stringify), whereas HTML-escaped
	// "\u003c\u003e\u0026" would inflate it 6x to >190 KiB.
	htmlChars := strings.Repeat("<>&", 10_600)
	scope, err := simp.ValidateCommand(simp.CommandInput{
		Type:           "data.clipboard.set",
		Params:         map[string]any{"text": htmlChars},
		IdempotencyKey: "html-chars-32k-check",
	})
	if err != nil {
		t.Fatalf("near-32KiB command containing '<>&' unexpectedly failed validation: %v", err)
	}
	if scope != simp.ScopeData {
		t.Fatalf("unexpected scope %s", scope)
	}
}

func TestCanonicalJSONSigningNoHTMLEscapeAndStrictLowercaseHexSig(t *testing.T) {
	// 1. CanonicalJSON must not HTML-escape <, >, & in keys or values (parity with JS JSON.stringify).
	got := simp.CanonicalJSON(map[string]any{
		"b&c": "x < y & z > w",
		"a<1": []any{"<tag>", "a&b"},
	})
	want := `{"a<1":["<tag>","a&b"],"b&c":"x < y & z > w"}`
	if got != want {
		t.Fatalf("CanonicalJSON mismatch:\n got: %s\nwant: %s", got, want)
	}

	// 2. SignCommandDelivery must not HTML-escape <, >, & (no 6x bloat on near-32KiB commands).
	text30k := strings.Repeat("&", 30_000)
	cmd := simp.Command{
		Version:        1,
		ID:             simp.NewUUID(),
		DeviceID:       simp.NewUUID(),
		Type:           "data.clipboard.set",
		Scope:          simp.ScopeData,
		Params:         map[string]any{"text": text30k},
		IdempotencyKey: "html-sign-parity",
		CreatedAt:      1700000000000,
		ExpiresAt:      1700000120000,
	}
	keyHash := simp.HashApiKey("simp_secret_test_key_0123456789abcdef")
	del, err := simp.SignCommandDelivery(cmd, keyHash)
	if err != nil {
		t.Fatalf("SignCommandDelivery: %v", err)
	}
	decoded, err := base64.RawURLEncoding.DecodeString(del.Payload)
	if err != nil {
		t.Fatalf("DecodeString: %v", err)
	}
	if strings.Contains(string(decoded), `\u0026`) {
		t.Fatalf("SignCommandDelivery HTML-escaped '&' in envelope")
	}
	if len(decoded) > simp.MaxCommandBytes {
		t.Fatalf("SignCommandDelivery bloated 30KiB '&' envelope to %d bytes (> %d)", len(decoded), simp.MaxCommandBytes)
	}
	if _, err := simp.VerifyCommandDelivery(del, keyHash); err != nil {
		t.Fatalf("VerifyCommandDelivery valid lowercase sig failed: %v", err)
	}

	// 3. VerifyCommandDelivery MUST reject uppercase hex signatures per spec/core/transport.md.
	upperDel := del
	upperDel.Signature = strings.ToUpper(del.Signature)
	if upperDel.Signature == del.Signature {
		// Ensure signature actually contains a-f hex letters; if all digits (astronomically rare), flip one.
		t.Skip("signature had no a-f hex letters")
	}
	if _, err := simp.VerifyCommandDelivery(upperDel, keyHash); err == nil {
		t.Fatalf("VerifyCommandDelivery unexpectedly accepted uppercase hex signature %q", upperDel.Signature)
	}

	// 4. CommandInput / ResultInput / EventInput reject raw invalid UTF-8 bytes.
	var ci simp.CommandInput
	if err := json.Unmarshal([]byte("{\"type\":\"ui.tree\",\"params\":{},\"idempotencyKey\":\"bad-\xff\"}"), &ci); err == nil {
		t.Fatal("CommandInput.UnmarshalJSON accepted raw invalid UTF-8")
	}
	var ri simp.ResultInput
	if err := json.Unmarshal([]byte("{\"commandId\":\""+simp.NewUUID()+"\",\"status\":\"failed\",\"error\":\"bad-\xff\"}"), &ri); err == nil {
		t.Fatal("ResultInput.UnmarshalJSON accepted raw invalid UTF-8")
	}
	var ei simp.EventInput
	if err := json.Unmarshal([]byte("{\"id\":\""+simp.NewUUID()+"\",\"type\":\"signals.status\",\"data\":{\"note\":\"\xff\"}}"), &ei); err == nil {
		t.Fatal("EventInput.UnmarshalJSON accepted raw invalid UTF-8")
	}
}

func TestControlNulByteGuardsAndCompleteReplayCompaction(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()
	nowMs := int64(1_700_000_000_000)
	cp := simp.NewControlPlane(stores.Devices, state, func() int64 { return nowMs })

	reg, err := cp.Register(ctx, simp.RegisterDeviceInput{FcmToken: "ctrl-nul-tok"}, simp.AllScopes)
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	devID := reg.Device.ID

	expect400 := func(name string, err error) {
		t.Helper()
		var httpErr *simp.HttpError
		if !errors.As(err, &httpErr) || httpErr.Status != 400 {
			t.Fatalf("%s: expected 400, got %v", name, err)
		}
	}

	// 1. ValidateCommand rejects NUL in idempotencyKey and sms.send/mms.send params.
	_, err = simp.ValidateCommand(simp.CommandInput{
		Type:           "signals.status",
		Params:         map[string]any{},
		IdempotencyKey: "k-\x00-1",
	})
	expect400("ValidateCommand idempotencyKey NUL", err)

	_, err = simp.ValidateCommand(simp.CommandInput{
		Type: "sms.send",
		Params: map[string]any{
			"smsId":      simp.NewUUID(),
			"smsBatchId": simp.NewUUID(),
			"message":    "hello\x00world",
			"recipients": []any{"+15551234567"},
		},
		IdempotencyKey: "sms-nul-1",
	})
	expect400("ValidateCommand sms.send message NUL", err)

	_, err = simp.ValidateCommand(simp.CommandInput{
		Type: "mms.send",
		Params: map[string]any{
			"smsId":      simp.NewUUID(),
			"smsBatchId": simp.NewUUID(),
			"message":    "ok",
			"subject":    "subj\x00",
			"recipients": []any{"+15551234567"},
			"attachments": []any{map[string]any{
				"id":          simp.NewUUID(),
				"contentType": "image/png",
				"name":        "a.png",
				"size":        10,
			}},
		},
		IdempotencyKey: "mms-nul-1",
	})
	expect400("ValidateCommand mms.send subject NUL", err)

	// 2. Presence rejects NUL in health.
	expect400("Presence health NUL", cp.Presence(ctx, devID, nil, map[string]any{"nested": map[string]any{"msg": "a\x00b"}}))

	// 3. Event rejects NUL in data.
	_, err = cp.Event(ctx, devID, simp.EventInput{
		ID:   simp.NewUUID(),
		Type: "voice.health",
		Data: map[string]any{"detail": "bad\x00event"},
	})
	expect400("Event data NUL", err)

	// 4. Complete rejects NUL in result and error.
	cmd, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "signals.status",
		Params:         map[string]any{},
		IdempotencyKey: "complete-nul-test",
	})
	if err != nil {
		t.Fatalf("Submit: %v", err)
	}
	_, err = cp.Complete(ctx, devID, simp.ResultInput{
		CommandID: cmd.ID,
		Status:    "succeeded",
		Result:    map[string]any{"items": []any{"ok", "bad\x00str"}},
		HasResult: true,
	})
	expect400("Complete result NUL", err)
	nulErr := "boom\x00err"
	_, err = cp.Complete(ctx, devID, simp.ResultInput{
		CommandID: cmd.ID,
		Status:    "failed",
		Error:     &nulErr,
	})
	expect400("Complete error NUL", err)

	// 5. Duplicate Complete replay of an older already-settled command MUST NOT promote it
	//    ahead of the newest completed command during 256 KiB compaction.
	bigPayload := strings.Repeat("x", 90_000)
	var ids []string
	for i := 0; i < 3; i++ {
		nowMs += 1000
		c, sErr := cp.Submit(ctx, devID, simp.CommandInput{
			Type:           "signals.status",
			Params:         map[string]any{},
			IdempotencyKey: fmt.Sprintf("compact-%d", i),
		})
		if sErr != nil {
			t.Fatalf("Submit %d: %v", i, sErr)
		}
		if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{
			CommandID: c.ID,
			Status:    "succeeded",
			Result:    map[string]any{"blob": bigPayload},
			HasResult: true,
		}); cErr != nil {
			t.Fatalf("Complete %d: %v", i, cErr)
		}
		ids = append(ids, c.ID)
	}
	// After 3 x ~90 KiB (~270 KiB > 256 KiB), ids[1] and ids[2] (~180 KiB) remain retained.
	// Replaying Complete on the older ids[1] MUST NOT reorder or promote ids[1] over ids[2]!
	nowMs += 1000
	if _, err := cp.Complete(ctx, devID, simp.ResultInput{
		CommandID: ids[1],
		Status:    "succeeded",
		Result:    map[string]any{"blob": "ignored-replay"},
		HasResult: true,
	}); err != nil {
		t.Fatalf("replay Complete ids[1]: %v", err)
	}
	// Add a 4th ~100 KiB command -> compaction should drop ids[1] (oldest) and keep ids[2] + ids[3]!
	nowMs += 1000
	c4, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "signals.status",
		Params:         map[string]any{},
		IdempotencyKey: "compact-3",
	})
	if err != nil {
		t.Fatalf("Submit 3: %v", err)
	}
	if _, err := cp.Complete(ctx, devID, simp.ResultInput{
		CommandID: c4.ID,
		Status:    "succeeded",
		Result:    map[string]any{"blob": bigPayload},
		HasResult: true,
	}); err != nil {
		t.Fatalf("Complete 3: %v", err)
	}
	if _, err := cp.Command(ctx, devID, ids[2]); err != nil {
		t.Fatalf("expected newer ids[2] to survive compaction instead of replayed older ids[1]: %v", err)
	}
	if _, err := cp.Command(ctx, devID, c4.ID); err != nil {
		t.Fatalf("expected newest c4 to survive compaction: %v", err)
	}
}

func TestCommandValidatorConvergenceAllowedKeysAndBlankness(t *testing.T) {
	u1 := simp.NewUUID()
	u2 := simp.NewUUID()
	u3 := simp.NewUUID()

	expect400 := func(name string, in simp.CommandInput) {
		t.Helper()
		if _, err := simp.ValidateCommand(in); err == nil {
			t.Fatalf("%s: expected 400 BadRequest, got nil", name)
		} else {
			var he *simp.HttpError
			if !errors.As(err, &he) || he.Status != 400 {
				t.Fatalf("%s: expected 400 BadRequest, got %v", name, err)
			}
		}
	}
	expectOK := func(name string, in simp.CommandInput) {
		t.Helper()
		if _, err := simp.ValidateCommand(in); err != nil {
			t.Fatalf("%s: expected valid, got %v", name, err)
		}
	}

	// allowedKeys enforcement on all 6 voice.* commands, sms.send, and mms.send.
	expect400("voice.preflight rejects simNumber", simp.CommandInput{
		Type: "voice.preflight", Params: map[string]any{"simNumber": 1}, IdempotencyKey: "k1",
	})
	expect400("voice.preflight rejects bogus", simp.CommandInput{
		Type: "voice.preflight", Params: map[string]any{"bogus": true}, IdempotencyKey: "k2",
	})
	expect400("voice.configure rejects bogus", simp.CommandInput{
		Type: "voice.configure", Params: map[string]any{
			"host": "pbx.example.com", "username": "u", "password": "p", "inboundNumber": "100", "bogus": 1,
		}, IdempotencyKey: "k3",
	})
	expect400("voice.dial rejects bogus", simp.CommandInput{
		Type: "voice.dial", Params: map[string]any{"number": "+48123456789", "mode": "raw", "bogus": 1}, IdempotencyKey: "k4",
	})
	expect400("voice.answer rejects simNumber", simp.CommandInput{
		Type: "voice.answer", Params: map[string]any{"callId": "c1", "mode": "raw", "simNumber": 1}, IdempotencyKey: "k5",
	})
	expect400("voice.hangup rejects simNumber", simp.CommandInput{
		Type: "voice.hangup", Params: map[string]any{"callId": "c1", "simNumber": 1}, IdempotencyKey: "k6",
	})
	expect400("voice.dtmf rejects simNumber", simp.CommandInput{
		Type: "voice.dtmf", Params: map[string]any{"callId": "c1", "digit": "5", "simNumber": 1}, IdempotencyKey: "k7",
	})
	expect400("sms.send rejects bogus key", simp.CommandInput{
		Type: "sms.send", Params: map[string]any{
			"smsId": u1, "smsBatchId": u2, "message": "hi", "recipients": []any{"+48123456789"}, "bogus": 1,
		}, IdempotencyKey: "k8",
	})
	expect400("sms.send rejects smsBody alias", simp.CommandInput{
		Type: "sms.send", Params: map[string]any{
			"smsId": u1, "smsBatchId": u2, "message": "hi", "recipients": []any{"+48123456789"}, "smsBody": "hi",
		}, IdempotencyKey: "k9",
	})
	expect400("mms.send rejects bogus key", simp.CommandInput{
		Type: "mms.send", Params: map[string]any{
			"smsId": u1, "smsBatchId": u2, "message": "", "recipients": []any{"+48123456789"},
			"attachments": []any{map[string]any{"id": u3, "contentType": "image/png", "name": "a.png", "size": 10}},
			"bogus":       1,
		}, IdempotencyKey: "k10",
	})

	// Blank recipients[0] rejection in sms.send and mms.send (including BOM \ufeff and ECMA-262 whitespace).
	for _, blank := range []string{"", "   ", "\t\n", "\ufeff", "\u00a0\u1680\u2000\u2028\u2029\u202f\u205f\u3000"} {
		expect400("sms.send blank recipient", simp.CommandInput{
			Type: "sms.send", Params: map[string]any{
				"smsId": u1, "smsBatchId": u2, "message": "hi", "recipients": []any{blank},
			}, IdempotencyKey: "k-sms-blank",
		})
		expect400("mms.send blank recipient", simp.CommandInput{
			Type: "mms.send", Params: map[string]any{
				"smsId": u1, "smsBatchId": u2, "message": "", "recipients": []any{blank},
				"attachments": []any{map[string]any{"id": u3, "contentType": "image/png", "name": "a.png", "size": 10}},
			}, IdempotencyKey: "k-mms-blank",
		})
	}

	// Exact ECMA-262 \s blankness across notifications and data validators:
	// \ufeff IS blank; 0x0085 (NEL) and 0x001c (FS) are NOT blank.
	expect400("notifications.dismiss BOM key", simp.CommandInput{
		Type: "notifications.dismiss", Params: map[string]any{"key": "\ufeff"}, IdempotencyKey: "k-bom-1",
	})
	expect400("notifications.action BOM replyText", simp.CommandInput{
		Type: "notifications.action", Params: map[string]any{"key": "k", "actionIndex": 0, "replyText": "\ufeff"}, IdempotencyKey: "k-bom-2",
	})
	expect400("data.contacts.upsert BOM displayName", simp.CommandInput{
		Type: "data.contacts.upsert", Params: map[string]any{"displayName": "\ufeff"}, IdempotencyKey: "k-bom-3",
	})
	expect400("data.contacts.delete BOM lookupKey", simp.CommandInput{
		Type: "data.contacts.delete", Params: map[string]any{"lookupKey": "\ufeff"}, IdempotencyKey: "k-bom-4",
	})

	for _, nonBlank := range []string{"\u0085", "\u001c"} {
		expectOK("notifications.dismiss non-ECMA space", simp.CommandInput{
			Type: "notifications.dismiss", Params: map[string]any{"key": nonBlank}, IdempotencyKey: "k-nb-1",
		})
		expectOK("notifications.action non-ECMA space replyText", simp.CommandInput{
			Type: "notifications.action", Params: map[string]any{"key": "k", "actionIndex": 0, "replyText": nonBlank}, IdempotencyKey: "k-nb-2",
		})
		expectOK("data.contacts.upsert non-ECMA space displayName", simp.CommandInput{
			Type: "data.contacts.upsert", Params: map[string]any{"displayName": nonBlank}, IdempotencyKey: "k-nb-3",
		})
		expectOK("data.contacts.delete non-ECMA space lookupKey", simp.CommandInput{
			Type: "data.contacts.delete", Params: map[string]any{"lookupKey": nonBlank}, IdempotencyKey: "k-nb-4",
		})
		expectOK("sms.send non-ECMA space recipient", simp.CommandInput{
			Type: "sms.send", Params: map[string]any{
				"smsId": u1, "smsBatchId": u2, "message": "hi", "recipients": []any{nonBlank},
			}, IdempotencyKey: "k-nb-5",
		})
	}
}

func TestResultInputErrorNullAndPreLookupValidation(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()
	cp := simp.NewControlPlane(stores.Devices, state)

	reg, err := cp.Register(ctx, simp.RegisterDeviceInput{FcmToken: "tok-res-null"}, simp.AllScopes)
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	cmd, err := cp.Submit(ctx, reg.Device.ID, simp.CommandInput{
		Type: "signals.status", Params: map[string]any{}, IdempotencyKey: "res-null-1",
	})
	if err != nil {
		t.Fatalf("Submit: %v", err)
	}

	// Explicit "error": null must be treated as omitted (nil).
	var okIn simp.ResultInput
	if err := json.Unmarshal([]byte(fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":null}`, cmd.ID)), &okIn); err != nil {
		t.Fatalf("Unmarshal error:null: %v", err)
	}
	rec, err := cp.Complete(ctx, reg.Device.ID, okIn)
	if err != nil {
		t.Fatalf("Complete with error:null failed: %v", err)
	}
	if rec.Status != "succeeded" || rec.Error != nil {
		t.Fatalf("expected succeeded with nil Error, got %+v", rec)
	}

	// Invalid error types, NUL, and lone surrogates must return 400 BEFORE looking up commandId.
	missingID := simp.NewUUID()
	badPayloads := []string{
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":5}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":true}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":[]}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":{}}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":"bad\u0000err"}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","result":{"x":"bad\u0000val"}}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":"\uD800"}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","result":"\uD800"}`, missingID),
	}
	for _, raw := range badPayloads {
		var in simp.ResultInput
		if err := json.Unmarshal([]byte(raw), &in); err != nil {
			t.Fatalf("Unmarshal(%s): %v", raw, err)
		}
		_, err := cp.Complete(ctx, reg.Device.ID, in)
		var he *simp.HttpError
		if !errors.As(err, &he) || he.Status != 400 {
			t.Fatalf("Complete(%s): expected 400 BadRequest before lookup, got %v", raw, err)
		}
	}
}

func TestControlPlaneSubmitIdempotencyRollbackExpireInCompleteAndVoiceCallID(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()
	nowMs := int64(1_700_000_000_000)
	cp := simp.NewControlPlane(stores.Devices, state, func() int64 { return nowMs })

	// Register device with ONLY sms grant initially.
	reg, err := cp.Register(ctx, simp.RegisterDeviceInput{FcmToken: "tok-ctrl-f11"}, []simp.Scope{simp.ScopeSMS})
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	devID := reg.Device.ID

	// 1. Submit ui.global without ui grant -> 403 Forbidden AND idempotency key MUST roll back
	//    so later reuse with DIFFERENT params after granting ui succeeds (never false 409!).
	_, err = cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "back"},
		IdempotencyKey: "rollback-key-403",
	})
	var he *simp.HttpError
	if !errors.As(err, &he) || he.Status != 403 {
		t.Fatalf("expected 403 without ui grant, got %v", err)
	}

	if _, err := cp.Grant(ctx, devID, []simp.Scope{simp.ScopeSMS, simp.ScopeUI, simp.ScopeVoice}); err != nil {
		t.Fatalf("Grant: %v", err)
	}
	recAfter403, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "home"},
		IdempotencyKey: "rollback-key-403",
	})
	if err != nil || recAfter403.Params["action"] != "home" {
		t.Fatalf("expected rolled-back 403 idempotency key to accept new params, got rec=%+v err=%v", recAfter403, err)
	}

	// Also verify 400 rollback when device advertises capabilities excluding ui.
	onlySmsCaps := []simp.Scope{simp.ScopeSMS, simp.ScopeVoice}
	if err := cp.Presence(ctx, devID, &onlySmsCaps, map[string]any{}); err != nil {
		t.Fatalf("Presence: %v", err)
	}
	_, err = cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "back"},
		IdempotencyKey: "rollback-key-400",
	})
	if !errors.As(err, &he) || he.Status != 400 {
		t.Fatalf("expected 400 when capability missing, got %v", err)
	}
	allCaps := []simp.Scope{simp.ScopeSMS, simp.ScopeUI, simp.ScopeVoice}
	_ = cp.Presence(ctx, devID, &allCaps, map[string]any{})
	if _, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "recents"},
		IdempotencyKey: "rollback-key-400",
	}); err != nil {
		t.Fatalf("expected rolled-back 400 idempotency key to succeed with new params: %v", err)
	}

	// 2. Complete runs expireStaleCommands: an expired command settles as "expired", never "succeeded".
	ttl := int64(5000)
	expCmd, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "wake"},
		IdempotencyKey: "will-expire-before-complete",
		TTLMs:          &ttl,
	})
	if err != nil {
		t.Fatalf("Submit expCmd: %v", err)
	}
	nowMs += 6000 // past ttlMs
	settled, err := cp.Complete(ctx, devID, simp.ResultInput{
		CommandID: expCmd.ID,
		Status:    "succeeded",
		Result:    map[string]any{"late": true},
		HasResult: true,
	})
	if err != nil {
		t.Fatalf("Complete expired cmd: %v", err)
	}
	if settled.Status != "expired" || settled.HasResult {
		t.Fatalf("expected expired command to remain expired without result, got %+v", settled)
	}

	// 3. voice.call events reject blank and multiline callId values.
	for _, badCallID := range []string{"", "   ", "\t", "call\nid", "call\rid", "\ufeff"} {
		_, evErr := cp.Event(ctx, devID, simp.EventInput{
			ID:   simp.NewUUID(),
			Type: "voice.call",
			Data: map[string]any{"callId": badCallID, "state": "ringing", "mode": "raw"},
		})
		if !errors.As(evErr, &he) || he.Status != 400 {
			t.Fatalf("voice.call callId=%q expected 400, got %v", badCallID, evErr)
		}
	}
}

type countingStateStore struct {
	simp.StateStore
	txCount   int
	readCount int
}

func (c *countingStateStore) Transact(ctx context.Context, key string, mutate func(state map[string]any) error) error {
	c.txCount++
	return c.StateStore.Transact(ctx, key, mutate)
}

func (c *countingStateStore) Read(ctx context.Context, key string, view func(state map[string]any) error) error {
	c.readCount++
	return c.StateStore.Read(ctx, key, view)
}

func TestControlPlaneSubmitBatchDispatchedSmsLedgerAndFilterOrphanSmsIDs(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	baseState := simp.NewMemoryStateStore()
	countedState := &countingStateStore{StateStore: baseState}
	nowMs := int64(1_700_000_000_000)
	cp := simp.NewControlPlane(stores.Devices, countedState, func() int64 { return nowMs })

	var queuedCalls int
	var lastDeliveries []simp.CommandDelivery
	cp.OnQueuedBatch = func(_ context.Context, _ string, deliveries []simp.CommandDelivery) error {
		queuedCalls++
		lastDeliveries = deliveries
		return nil
	}

	reg, err := cp.Register(ctx, simp.RegisterDeviceInput{FcmToken: "tok-batch-500"}, []simp.Scope{simp.ScopeSMS, simp.ScopeSignals})
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	devID := reg.Device.ID
	batchID := simp.NewUUID()

	// 1. SubmitBatch with mixed valid, pre-validation error, grant error, and intra-batch idempotency replay + 409 conflict
	//    executes in ONE single StateStore.Transact and ONE OnQueuedBatch callback!
	s1 := simp.NewUUID()
	s2 := simp.NewUUID()
	txBefore := countedState.txCount
	mixedInputs := []simp.CommandInput{
		{
			Type:           "sms.send",
			Params:         map[string]any{"smsId": s1, "smsBatchId": batchID, "message": "m1", "recipients": []any{"+15550000001"}},
			IdempotencyKey: "sms:" + s1,
		},
		{
			// Replay of s1 with identical params in same batch
			Type:           "sms.send",
			Params:         map[string]any{"smsId": s1, "smsBatchId": batchID, "message": "m1", "recipients": []any{"+15550000001"}},
			IdempotencyKey: "sms:" + s1,
		},
		{
			// Conflict of s1 with different params in same batch -> 409
			Type:           "sms.send",
			Params:         map[string]any{"smsId": s1, "smsBatchId": batchID, "message": "m1-diff", "recipients": []any{"+15550000001"}},
			IdempotencyKey: "sms:" + s1,
		},
		{
			// Missing ui grant -> 403
			Type:           "ui.global",
			Params:         map[string]any{"action": "home"},
			IdempotencyKey: "ui-no-grant",
		},
		{
			// Pre-validation error -> 400
			Type:           "unknown.bad",
			Params:         map[string]any{},
			IdempotencyKey: "bad-type",
		},
		{
			Type:           "sms.send",
			Params:         map[string]any{"smsId": s2, "smsBatchId": batchID, "message": "m2", "recipients": []any{"+15550000002"}},
			IdempotencyKey: "sms:" + s2,
		},
	}
	outcomes, err := cp.SubmitBatch(ctx, devID, mixedInputs)
	if err != nil {
		t.Fatalf("SubmitBatch mixed: %v", err)
	}
	if gotTx := countedState.txCount - txBefore; gotTx != 1 {
		t.Fatalf("expected strictly 1 StateStore.Transact for SubmitBatch, got %d", gotTx)
	}
	if queuedCalls != 1 || len(lastDeliveries) != 3 {
		t.Fatalf("expected 1 OnQueuedBatch call with 3 signed pending deliveries (2 new + 1 pending replay), got calls=%d deliveries=%d", queuedCalls, len(lastDeliveries))
	}
	if outcomes[0].Err != nil || outcomes[1].Err != nil || outcomes[0].Record.ID != outcomes[1].Record.ID {
		t.Fatalf("expected outcomes[0] and replay outcomes[1] to succeed with same ID: %+v vs %+v", outcomes[0], outcomes[1])
	}
	var he *simp.HttpError
	if !errors.As(outcomes[2].Err, &he) || he.Status != 409 {
		t.Fatalf("expected 409 on outcomes[2], got %v", outcomes[2].Err)
	}
	if !errors.As(outcomes[3].Err, &he) || he.Status != 403 {
		t.Fatalf("expected 403 on outcomes[3], got %v", outcomes[3].Err)
	}
	if !errors.As(outcomes[4].Err, &he) || he.Status != 400 {
		t.Fatalf("expected 400 on outcomes[4], got %v", outcomes[4].Err)
	}
	if outcomes[5].Err != nil || outcomes[5].Record == nil {
		t.Fatalf("expected outcomes[5] to succeed, got %+v", outcomes[5])
	}
	// Settle s1 and s2 before testing 2500-command DispatchedSmsIDs FIFO cap and >850KB emergency trim.
	for _, idx := range []int{0, 5} {
		if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{
			CommandID: outcomes[idx].Record.ID,
			Status:    "succeeded",
		}); cErr != nil {
			t.Fatalf("Complete initial %d: %v", idx, cErr)
		}
	}

	// 2. Push 2,300 SMS commands through SubmitBatch -> 200 remain in s.Commands,
	//    last 2,000 evicted UUIDs remain in DispatchedSmsIDs (FIFO capped at 2,000),
	//    and wire CommandRecord JSON never leaks dispatchedSmsIds!
	allDispatched := make([]string, 0, 2300)
	var latestCmdID string
	// First 4 waves of 500 (2,000 commands): batch-submit (1 tx) + expire + batch-reconcile (1 tx).
	for wave := 0; wave < 4; wave++ {
		batch := make([]simp.CommandInput, 500)
		for i := 0; i < 500; i++ {
			sid := simp.NewUUID()
			allDispatched = append(allDispatched, sid)
			batch[i] = simp.CommandInput{
				Type:           "sms.send",
				Params:         map[string]any{"smsId": sid, "smsBatchId": batchID, "message": "wave", "recipients": []any{"+15551234567"}},
				IdempotencyKey: "sms:" + sid,
			}
		}
		res, bErr := cp.SubmitBatch(ctx, devID, batch)
		if bErr != nil {
			t.Fatalf("wave %d SubmitBatch: %v", wave, bErr)
		}
		cmdIDs := make([]string, 500)
		for i, out := range res {
			if out.Err != nil || out.Record == nil {
				t.Fatalf("wave %d item %d failed: %+v", wave, i, out)
			}
			cmdIDs[i] = out.Record.ID
		}
		nowMs += 120_001
		if rErr := cp.MarkExpiredSmsReconciled(ctx, devID, cmdIDs); rErr != nil {
			t.Fatalf("wave %d MarkExpiredSmsReconciled: %v", wave, rErr)
		}
	}
	// Final wave of 300 succeeded commands via Complete -> evicts 100 more commands into DispatchedSmsIDs!
	finalBatch := make([]simp.CommandInput, 300)
	for i := 0; i < 300; i++ {
		sid := simp.NewUUID()
		allDispatched = append(allDispatched, sid)
		finalBatch[i] = simp.CommandInput{
			Type:           "sms.send",
			Params:         map[string]any{"smsId": sid, "smsBatchId": batchID, "message": "wave-ok", "recipients": []any{"+15551234567"}},
			IdempotencyKey: "sms:" + sid,
		}
	}
	finalRes, err := cp.SubmitBatch(ctx, devID, finalBatch)
	if err != nil {
		t.Fatalf("final SubmitBatch 300: %v", err)
	}
	for i, out := range finalRes {
		if out.Err != nil || out.Record == nil {
			t.Fatalf("final item %d failed: %+v", i, out)
		}
		latestCmdID = out.Record.ID
		nowMs++
		if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{
			CommandID: out.Record.ID,
			Status:    "succeeded",
		}); cErr != nil {
			t.Fatalf("final item %d Complete: %v", i, cErr)
		}
	}

	// With two-phase spillover pages (sms_dispatched:<deviceId>:<page>), ALL 2,300 SMS commands
	// (including oldest indices 0..199 spilled to page 1) remain protected across high-volume traffic!
	orphanProbe := simp.NewUUID()
	checkCandidates := []string{
		strings.ToUpper(s1),                  // earliest SMS before the 2,300-command flood (spilled to page 1)
		strings.ToUpper(allDispatched[0]),    // oldest of the 2,300-command flood (spilled to page 1)
		strings.ToUpper(allDispatched[100]),  // spilled to page 1
		strings.ToUpper(allDispatched[250]),  // spilled to page 1
		strings.ToUpper(allDispatched[2050]), // succeeded command evicted past 100-completed ring
		strings.ToUpper(allDispatched[2199]), // evicted from commands
		strings.ToUpper(allDispatched[2200]), // oldest still in 100-completed-commands ring
		strings.ToUpper(allDispatched[2299]), // newest in 100-completed-commands ring
		strings.ToUpper(orphanProbe),         // true orphan never submitted
	}
	orphans, err := cp.FilterOrphanSmsIDs(ctx, devID, checkCandidates)
	if err != nil {
		t.Fatalf("FilterOrphanSmsIDs: %v", err)
	}
	if len(orphans) != 1 || orphans[0] != simp.CanonicalID(orphanProbe) {
		t.Fatalf("expected strictly [orphanProbe] from FilterOrphanSmsIDs, got %+v", orphans)
	}

	// Fast-path check: candidate present in s.Commands / L1 dispatchedSmsIds does 1 Read and 0 page reads / 0 Transacts!
	readsBeforeFast := countedState.readCount
	txBeforeFast := countedState.txCount
	fastOrphans, err := cp.FilterOrphanSmsIDs(ctx, devID, []string{allDispatched[2299]})
	if err != nil || len(fastOrphans) != 0 {
		t.Fatalf("FilterOrphanSmsIDs fast path failed: orphans=%+v err=%v", fastOrphans, err)
	}
	if gotReads := countedState.readCount - readsBeforeFast; gotReads != 1 {
		t.Fatalf("expected strictly 1 StateStore.Read (0 page reads) on FilterOrphanSmsIDs fast path, got %d", gotReads)
	}
	if gotTx := countedState.txCount - txBeforeFast; gotTx != 0 {
		t.Fatalf("expected 0 StateStore.Transact on FilterOrphanSmsIDs fast path, got %d", gotTx)
	}

	// RecoverCommittedSmsCommands must also recover spilled SMS IDs from sms_dispatched:<devID>:<page>!
	recoveredMap, err := cp.RecoverCommittedSmsCommands(ctx, devID, []string{
		strings.ToUpper(s1),
		strings.ToUpper(allDispatched[0]),
		strings.ToUpper(allDispatched[250]),
		strings.ToUpper(allDispatched[2250]),
		strings.ToUpper(orphanProbe),
	})
	if err != nil {
		t.Fatalf("RecoverCommittedSmsCommands across spillover pages: %v", err)
	}
	for _, mustHave := range []string{s1, allDispatched[0], allDispatched[250], allDispatched[2250]} {
		if recoveredMap[simp.CanonicalID(mustHave)] == "" {
			t.Fatalf("expected RecoverCommittedSmsCommands to recover %s across spillover pages, got %+v", mustHave, recoveredMap)
		}
	}
	if _, bad := recoveredMap[simp.CanonicalID(orphanProbe)]; bad {
		t.Fatalf("expected orphanProbe absent from RecoverCommittedSmsCommands, got %+v", recoveredMap)
	}

	// Verify stored device state keeps L1 dispatchedSmsIds < 200, records spillover pages,
	// caps evictedCommands <= 300, and wire CommandRecord never leaks internal fields.
	var storedL1Count, storedPagesCount, storedEvictedCount int
	if err := baseState.Read(ctx, "device:"+simp.CanonicalID(devID), func(raw map[string]any) error {
		if arr, ok := raw["dispatchedSmsIds"].([]any); ok {
			storedL1Count = len(arr)
		}
		pagesArr, ok := raw["dispatchedSmsPages"].([]any)
		if !ok {
			t.Fatalf("expected dispatchedSmsPages array in device state, got %T", raw["dispatchedSmsPages"])
		}
		storedPagesCount = len(pagesArr)
		if evArr, ok := raw["evictedCommands"].([]any); ok {
			storedEvictedCount = len(evArr)
		}
		return nil
	}); err != nil {
		t.Fatalf("Read raw state: %v", err)
	}
	if storedL1Count >= 200 {
		t.Fatalf("expected L1 dispatchedSmsIds spilled below 200, got %d", storedL1Count)
	}
	if storedPagesCount < 14 {
		t.Fatalf("expected at least 14 spillover pages for 2,302 SMS (150/chunk), got %d", storedPagesCount)
	}
	if storedEvictedCount > 300 {
		t.Fatalf("expected evictedCommands capped at <= 300, got %d", storedEvictedCount)
	}

	gotLatest, err := cp.Command(ctx, devID, latestCmdID)
	if err != nil {
		t.Fatalf("Command(latest): %v", err)
	}
	wireBytes, err := json.Marshal(gotLatest)
	if err != nil {
		t.Fatalf("Marshal wire CommandRecord: %v", err)
	}
	for _, forbiddenField := range []string{"dispatchedSmsIds", "dispatchedSmsPages", "dispatchedSmsNextPage", "expiredSmsBacklog", "evictedCommands"} {
		if strings.Contains(string(wireBytes), forbiddenField) {
			t.Fatalf("wire CommandRecord leaked internal state field %q: %s", forbiddenField, string(wireBytes))
		}
	}

	// 3. >700 KB state compaction priority order:
	//    Publish 10 events, grow evictedCommands to 300 while spilling dispatchedSmsIds cleanly to
	//    sms_dispatched:<devID>:<page>, then push state > 700 KB via 420 large pending commands +
	//    1 ~10 KB completed command: internal metadata (evictedCommands -> 100) MUST trim FIRST
	//    (followed by older completed commands while preserving latest sigCmd, dropping total <= 700 KB)
	//    before evicting ANY of the 10 retained events, and 0 of the seeded SMS IDs may ever be lost!
	allProtectedSmsIDs := make([]string, 0, 2+len(allDispatched)+310+420)
	allProtectedSmsIDs = append(allProtectedSmsIDs, s1, s2)
	allProtectedSmsIDs = append(allProtectedSmsIDs, allDispatched...)

	for i := 0; i < 10; i++ {
		if _, evErr := cp.Event(ctx, devID, simp.EventInput{
			ID:   simp.NewUUID(),
			Type: "signals.status",
			Data: map[string]any{
				"collectedAt": nowMs,
				"reason":      "periodic",
				"battery":     map[string]any{"level": 80},
				"network":     map[string]any{"connected": true},
				"sims":        []any{},
			},
		}); evErr != nil {
			t.Fatalf("Event %d: %v", i, evErr)
		}
	}
	// Seed 310 completed SMS commands so evictedCommands reaches its 300 cap while L1 spills to pages.
	const needSeed = 310
	for i := 0; i < needSeed; i++ {
		sid := simp.NewUUID()
		allProtectedSmsIDs = append(allProtectedSmsIDs, sid)
		c, sErr := cp.Submit(ctx, devID, simp.CommandInput{
			Type:           "sms.send",
			Params:         map[string]any{"smsId": sid, "smsBatchId": batchID, "message": "seed", "recipients": []any{"+15551230000"}},
			IdempotencyKey: "seed-sms:" + sid,
		})
		if sErr != nil {
			t.Fatalf("seed Submit %d: %v", i, sErr)
		}
		nowMs++
		if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{
			CommandID: c.ID,
			Status:    "succeeded",
		}); cErr != nil {
			t.Fatalf("seed Complete %d: %v", i, cErr)
		}
	}

	smallBigMsg := strings.Repeat("Z", 1050)
	bigPending := make([]simp.CommandInput, 345)
	for i := 0; i < len(bigPending); i++ {
		sid := simp.NewUUID()
		allProtectedSmsIDs = append(allProtectedSmsIDs, sid)
		bigPending[i] = simp.CommandInput{
			Type:           "sms.send",
			Params:         map[string]any{"smsId": sid, "smsBatchId": batchID, "message": smallBigMsg, "recipients": []any{"+15559999999"}},
			IdempotencyKey: "big-sms:" + sid,
		}
	}
	bigRes, err := cp.SubmitBatch(ctx, devID, bigPending)
	if err != nil {
		t.Fatalf("SubmitBatch 345 near-limit pending: %v", err)
	}
	for i, out := range bigRes {
		if out.Err != nil {
			t.Fatalf("bigRes[%d] unexpected error: %v", i, out.Err)
		}
	}
	sigCmd, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "signals.status",
		Params:         map[string]any{},
		IdempotencyKey: "sig-trigger-700k",
	})
	if err != nil {
		t.Fatalf("Submit sigCmd: %v", err)
	}
	nowMs++
	if _, err := cp.Complete(ctx, devID, simp.ResultInput{
		CommandID: sigCmd.ID,
		Status:    "succeeded",
		Result:    map[string]any{"blob": strings.Repeat("R", 75_000)},
		HasResult: true,
	}); err != nil {
		t.Fatalf("Complete sigCmd >700KB: %v", err)
	}

	var trimmedDispatched, trimmedEvicted int
	if err := baseState.Read(ctx, "device:"+simp.CanonicalID(devID), func(raw map[string]any) error {
		if arr, ok := raw["dispatchedSmsIds"].([]any); ok {
			trimmedDispatched = len(arr)
		}
		if evArr, ok := raw["evictedCommands"].([]any); ok {
			trimmedEvicted = len(evArr)
		}
		return nil
	}); err != nil {
		t.Fatalf("Read raw state after >700KB trim: %v", err)
	}
	if trimmedDispatched >= 200 {
		t.Fatalf("expected L1 dispatchedSmsIds spilled below 200, got %d", trimmedDispatched)
	}
	if trimmedEvicted > 100 {
		t.Fatalf("expected >700KB priority trim to cap evictedCommands at <= 100 FIRST, got %d", trimmedEvicted)
	}
	// Verify 0 IDs were lost across all 3,032 seeded/submitted SMS IDs!
	lostOrphans, err := cp.FilterOrphanSmsIDs(ctx, devID, allProtectedSmsIDs)
	if err != nil || len(lostOrphans) != 0 {
		t.Fatalf("expected 0 lost SMS IDs across all %d seeded IDs after >700KB compaction + spill, got %d orphans (err=%v)",
			len(allProtectedSmsIDs), len(lostOrphans), err)
	}
	retainedEvs, err := cp.Events(ctx, devID, 0, nil)
	if err != nil || len(retainedEvs) != 10 {
		t.Fatalf("expected all 10 device events preserved under >700KB metadata trim, got len=%d err=%v", len(retainedEvs), err)
	}
}

func TestControlPlaneDispatchedSpillPage72hTTLAndEvictedCommandExpiryPruning(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()
	nowMs := int64(1_700_000_000_000)
	cp := simp.NewControlPlane(stores.Devices, state, func() int64 { return nowMs })

	reg, err := cp.Register(ctx, simp.RegisterDeviceInput{FcmToken: "ttl-spill-tok"}, simp.AllScopes)
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	devID := simp.CanonicalID(reg.Device.ID)
	batchID := simp.NewUUID()

	// 1. Submit 650 SMS commands (2 batches: 400 + 250) -> triggers spill of oldest 500 to sms_dispatched:<devID>:1!
	var page1SmsID string
	for _, n := range []int{400, 250} {
		batch := make([]simp.CommandInput, n)
		for i := 0; i < n; i++ {
			sid := simp.NewUUID()
			if page1SmsID == "" {
				page1SmsID = sid
			}
			batch[i] = simp.CommandInput{
				Type:           "sms.send",
				Params:         map[string]any{"smsId": sid, "smsBatchId": batchID, "message": "ttl", "recipients": []any{"+15551110000"}},
				IdempotencyKey: "sms:" + sid,
			}
		}
		res, bErr := cp.SubmitBatch(ctx, devID, batch)
		if bErr != nil {
			t.Fatalf("SubmitBatch(%d): %v", n, bErr)
		}
		for i := range res {
			if res[i].Err != nil || res[i].Record == nil {
				t.Fatalf("SubmitBatch(%d)[%d]: %+v", n, i, res[i])
			}
			if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{
				CommandID: res[i].Record.ID,
				Status:    "succeeded",
			}); cErr != nil {
				t.Fatalf("Complete(%d)[%d]: %v", n, i, cErr)
			}
		}
	}

	// Confirm page1SmsID is protected by sms_dispatched:<devID>:1 within 72h (e.g. at +48h, well past 25.7h carrier horizon).
	nowMs += 48 * 3600 * 1000
	orphans48h, err := cp.FilterOrphanSmsIDs(ctx, devID, []string{page1SmsID})
	if err != nil || len(orphans48h) != 0 {
		t.Fatalf("expected page1SmsID protected at +48h, got orphans=%+v err=%v", orphans48h, err)
	}

	// Advance past 72h (+25h more -> +73h total) and trigger another spill -> page 1 ref is pruned and page 1 key is cleared!
	nowMs += 25 * 3600 * 1000
	var freshPage2SmsID string
	for _, n := range []int{300, 300} {
		batch := make([]simp.CommandInput, n)
		for i := 0; i < n; i++ {
			sid := simp.NewUUID()
			if freshPage2SmsID == "" {
				freshPage2SmsID = sid
			}
			batch[i] = simp.CommandInput{
				Type:           "sms.send",
				Params:         map[string]any{"smsId": sid, "smsBatchId": batchID, "message": "ttl2", "recipients": []any{"+15551110001"}},
				IdempotencyKey: "sms:" + sid,
			}
		}
		if _, bErr := cp.SubmitBatch(ctx, devID, batch); bErr != nil {
			t.Fatalf("post-72h SubmitBatch(%d): %v", n, bErr)
		}
	}

	// Fresh page 2 SMS is protected, expired >72h page 1 key was cleared, and expired EvictedCommands were pruned!
	orphansFresh, err := cp.FilterOrphanSmsIDs(ctx, devID, []string{freshPage2SmsID})
	if err != nil || len(orphansFresh) != 0 {
		t.Fatalf("expected freshPage2SmsID protected, got orphans=%+v err=%v", orphansFresh, err)
	}
	if err := state.Read(ctx, "sms_dispatched:"+devID+":1", func(page1Raw map[string]any) error {
		if len(page1Raw) != 0 {
			t.Fatalf("expected expired >72h sms_dispatched:%s:1 key cleared, got %+v", devID, page1Raw)
		}
		return nil
	}); err != nil {
		t.Fatalf("Read page 1: %v", err)
	}
	if err := state.Read(ctx, "device:"+devID, func(raw map[string]any) error {
		if evArr, ok := raw["evictedCommands"].([]any); ok && len(evArr) != 0 {
			t.Fatalf("expected >72h expired EvictedCommandRefs pruned to 0, got %d", len(evArr))
		}
		return nil
	}); err != nil {
		t.Fatalf("Read device state: %v", err)
	}
}

func TestControlPlaneR11NeverTrimUnspilledDispatchedSmsAt700KBAndEventDrains4000Backlog(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()
	nowMs := int64(1_700_000_000_000)
	cp := simp.NewControlPlane(stores.Devices, state, func() int64 { return nowMs })
	cp.Webhooks = stores.Webhooks

	reg, err := cp.Register(ctx, simp.RegisterDeviceInput{FcmToken: "r11-ctrl-tok"}, []simp.Scope{simp.ScopeSMS, simp.ScopeNotifications})
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	devID := simp.CanonicalID(reg.Device.ID)
	batchID := simp.NewUUID()

	// 1. Seed 180 unspilled SMS IDs (< 200 spill threshold), push device:<id> above 700 KB via 500
	//    large notifications.posted events, then submit 500 SMS in ONE SubmitBatch transaction
	//    (680 unspilled IDs inside applyDeviceStateMutation while totalBytes > 700 KB).
	//    Compaction MUST NEVER drop any unspilled DispatchedSmsIDs, and SubmitBatch MUST spill them!
	all680 := make([]string, 0, 680)
	seed180 := make([]simp.CommandInput, 180)
	for i := 0; i < 180; i++ {
		sid := simp.NewUUID()
		all680 = append(all680, sid)
		seed180[i] = simp.CommandInput{
			Type:           "sms.send",
			Params:         map[string]any{"smsId": sid, "smsBatchId": batchID, "message": "r11-seed", "recipients": []any{"+15551000001"}},
			IdempotencyKey: "sms:" + sid,
		}
	}
	res180, err := cp.SubmitBatch(ctx, devID, seed180)
	if err != nil {
		t.Fatalf("SubmitBatch(180): %v", err)
	}
	for i, out := range res180 {
		if out.Err != nil || out.Record == nil {
			t.Fatalf("SubmitBatch(180)[%d]: %+v", i, out)
		}
		nowMs++
		if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{CommandID: out.Record.ID, Status: "succeeded"}); cErr != nil {
			t.Fatalf("Complete(180)[%d]: %v", i, cErr)
		}
	}

	txt500 := strings.Repeat("T", 500)
	big500 := strings.Repeat("B", 500)
	title180 := strings.Repeat("H", 180)
	for i := 0; i < 500; i++ {
		nowMs++
		if _, evErr := cp.Event(ctx, devID, simp.EventInput{
			ID:   simp.NewUUID(),
			Type: "notifications.posted",
			Data: map[string]any{
				"key":         fmt.Sprintf("0|com.example.r11|%d|tag-%04d|1000", i, i),
				"packageName": "com.example.r11",
				"postTime":    nowMs,
				"title":       title180,
				"text":        txt500,
				"bigText":     big500,
			},
		}); evErr != nil {
			t.Fatalf("Event %d: %v", i, evErr)
		}
	}

	burst500 := make([]simp.CommandInput, 500)
	for i := 0; i < 500; i++ {
		sid := simp.NewUUID()
		all680 = append(all680, sid)
		burst500[i] = simp.CommandInput{
			Type:           "sms.send",
			Params:         map[string]any{"smsId": sid, "smsBatchId": batchID, "message": "r11-burst", "recipients": []any{"+15551000002"}},
			IdempotencyKey: "sms:" + sid,
		}
	}
	res500, err := cp.SubmitBatch(ctx, devID, burst500)
	if err != nil {
		t.Fatalf("SubmitBatch(500) over >700KB state: %v", err)
	}
	for i, out := range res500 {
		if out.Err != nil || out.Record == nil {
			t.Fatalf("SubmitBatch(500)[%d]: %+v", i, out)
		}
		nowMs++
		if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{CommandID: out.Record.ID, Status: "succeeded"}); cErr != nil {
			t.Fatalf("Complete(500)[%d]: %v", i, cErr)
		}
	}

	orphans680, err := cp.FilterOrphanSmsIDs(ctx, devID, all680)
	if err != nil || len(orphans680) != 0 {
		t.Fatalf("expected 0 of 680 SMS IDs lost when device:<id> > 700 KB, got %d orphans (err=%v)", len(orphans680), err)
	}

	// 2. Seed a full 4,000-entry L1 backlog (dispatchedL1HardCap) in device:<id> and invoke cp.Event:
	//    Event MUST trigger spillDispatchedSmsIDs and drain all 4,000 entries down to < 200 in 1 pass
	//    (26 chunks of 150 <= 30 max chunks) with 0 of 4,000 IDs lost!
	backlog4000 := make([]string, 4000)
	backlogAny := make([]any, 4000)
	for i := 0; i < 4000; i++ {
		id := simp.CanonicalID(simp.NewUUID())
		backlog4000[i] = id
		backlogAny[i] = id
	}
	if err := state.Transact(ctx, "device:"+devID, func(raw map[string]any) error {
		raw["dispatchedSmsIds"] = backlogAny
		return nil
	}); err != nil {
		t.Fatalf("seed 4,000 L1 backlog: %v", err)
	}

	nowMs++
	if _, err := cp.Event(ctx, devID, simp.EventInput{
		ID:   simp.NewUUID(),
		Type: "notifications.posted",
		Data: map[string]any{
			"key":         "0|com.example.r11|drain4000|null|1000",
			"packageName": "com.example.r11",
			"postTime":    nowMs,
			"title":       title180,
			"text":        txt500,
			"bigText":     big500,
		},
	}); err != nil {
		t.Fatalf("Event draining 4,000 backlog: %v", err)
	}

	var l1AfterDrain int
	if err := state.Read(ctx, "device:"+devID, func(raw map[string]any) error {
		if arr, ok := raw["dispatchedSmsIds"].([]any); ok {
			l1AfterDrain = len(arr)
		}
		return nil
	}); err != nil {
		t.Fatalf("Read state after Event drain: %v", err)
	}
	if l1AfterDrain >= 200 {
		t.Fatalf("expected single Event spill pass (up to 30 chunks of 150) to drain 4,000 L1 entries below 200, got %d", l1AfterDrain)
	}

	orphans4000, err := cp.FilterOrphanSmsIDs(ctx, devID, backlog4000)
	if err != nil || len(orphans4000) != 0 {
		t.Fatalf("expected 0 of 4,000 backlog SMS IDs lost after >700KB Event compaction + spill, got %d orphans (err=%v)",
			len(orphans4000), err)
	}
}

func TestControlPlaneEvictedIdempotencyReplayPreservesTerminalStatusAndRejectsOverflowNumbers(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()
	nowMs := int64(1_700_000_000_000)
	cp := simp.NewControlPlane(stores.Devices, state, func() int64 { return nowMs })

	queuedNotifications := 0
	cp.OnQueuedBatch = func(_ context.Context, _ string, deliveries []simp.CommandDelivery) error {
		queuedNotifications += len(deliveries)
		return nil
	}

	reg, err := cp.Register(ctx, simp.RegisterDeviceInput{FcmToken: "r13-evict-tok"}, simp.AllScopes)
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	devID := simp.CanonicalID(reg.Device.ID)

	// 1. Submit 4 commands that settle into all 4 terminal statuses:
	//    succeeded, failed (with >256-char error), indeterminate, and expired.
	ttlLong := int64(300_000)
	ttlShort := int64(2_000)

	cmdSucc, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "signals.status",
		Params:         map[string]any{},
		IdempotencyKey: "evict-succeeded",
		TTLMs:          &ttlLong,
	})
	if err != nil {
		t.Fatalf("Submit succeeded: %v", err)
	}
	nowMs += 100
	succFinAt := nowMs
	if _, err := cp.Complete(ctx, devID, simp.ResultInput{
		CommandID: cmdSucc.ID,
		Status:    "succeeded",
		Result:    map[string]any{"ok": true},
		HasResult: true,
	}); err != nil {
		t.Fatalf("Complete succeeded: %v", err)
	}

	cmdFail, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "back"},
		IdempotencyKey: "evict-failed",
		TTLMs:          &ttlLong,
	})
	if err != nil {
		t.Fatalf("Submit failed: %v", err)
	}
	nowMs += 100
	failFinAt := nowMs
	longErr := "UI_ACTION_ERROR:" + strings.Repeat("x", 400)
	if _, err := cp.Complete(ctx, devID, simp.ResultInput{
		CommandID: cmdFail.ID,
		Status:    "failed",
		Error:     &longErr,
	}); err != nil {
		t.Fatalf("Complete failed: %v", err)
	}

	cmdIndet, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "home"},
		IdempotencyKey: "evict-indeterminate",
		TTLMs:          &ttlLong,
	})
	if err != nil {
		t.Fatalf("Submit indeterminate: %v", err)
	}
	nowMs += 100
	indetFinAt := nowMs
	if _, err := cp.Complete(ctx, devID, simp.ResultInput{
		CommandID: cmdIndet.ID,
		Status:    "indeterminate",
	}); err != nil {
		t.Fatalf("Complete indeterminate: %v", err)
	}

	// Submit a command with ttlShort=2000ms and another with ttlLong, let ttlShort expire while
	// still keep ExpiresAt > nowMs for an evicted expired command via grant temporary revocation,
	// AND also test natural TTL-expired command replay via Submit!
	cmdNaturalExp, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "recents"},
		IdempotencyKey: "evict-natural-expired",
		TTLMs:          &ttlShort,
	})
	if err != nil {
		t.Fatalf("Submit natural expired: %v", err)
	}
	cmdGrantExp, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "voice.preflight",
		Params:         map[string]any{},
		IdempotencyKey: "evict-grant-expired",
		TTLMs:          &ttlLong,
	})
	if err != nil {
		t.Fatalf("Submit grant expired: %v", err)
	}
	// Temporarily revoke voice so the first filler Submit transitions cmdGrantExp to "expired"
	// while ExpiresAt is still in the future, then restore all scopes.
	if _, err := cp.Grant(ctx, devID, []simp.Scope{simp.ScopeSMS, simp.ScopeSignals, simp.ScopeUI}); err != nil {
		t.Fatalf("Grant revoke voice: %v", err)
	}
	nowMs += 2500 // cmdNaturalExp is now past its 2000ms TTL

	// 2. Complete 120 more commands to evict all 5 commands out of the 100-command ring into evictedCommands.
	for i := 0; i < 120; i++ {
		nowMs++
		c, sErr := cp.Submit(ctx, devID, simp.CommandInput{
			Type:           "signals.status",
			Params:         map[string]any{},
			IdempotencyKey: fmt.Sprintf("filler-1-%03d", i),
			TTLMs:          &ttlLong,
		})
		if sErr != nil {
			t.Fatalf("filler1 Submit %d: %v", i, sErr)
		}
		if i == 0 {
			if _, err := cp.Grant(ctx, devID, simp.AllScopes); err != nil {
				t.Fatalf("Grant restore all: %v", err)
			}
		}
		if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{
			CommandID: c.ID,
			Status:    "succeeded",
		}); cErr != nil {
			t.Fatalf("filler1 Complete %d: %v", i, cErr)
		}
	}

	// Confirm none of the 5 commands remain in the live 100-command ring.
	for _, id := range []string{cmdSucc.ID, cmdFail.ID, cmdIndet.ID, cmdNaturalExp.ID, cmdGrantExp.ID} {
		if _, err := cp.Command(ctx, devID, id); err == nil {
			t.Fatalf("expected command %s to be evicted from 100-command ring", id)
		}
	}

	queuedBeforeReplay := queuedNotifications

	// 3. Replay all evicted keys via BOTH Submit AND SubmitBatch -> terminal Status, FinishedAt, and short Error preserved!
	repSucc, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "signals.status",
		Params:         map[string]any{},
		IdempotencyKey: "evict-succeeded",
	})
	if err != nil || repSucc.ID != cmdSucc.ID || repSucc.Status != "succeeded" || repSucc.FinishedAt == nil || *repSucc.FinishedAt != succFinAt {
		t.Fatalf("Submit replay succeeded mismatch: got %+v err=%v", repSucc, err)
	}

	repFail, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "back"},
		IdempotencyKey: "evict-failed",
	})
	if err != nil || repFail.ID != cmdFail.ID || repFail.Status != "failed" || repFail.FinishedAt == nil || *repFail.FinishedAt != failFinAt {
		t.Fatalf("Submit replay failed mismatch: got %+v err=%v", repFail, err)
	}
	if repFail.Error == nil || len(*repFail.Error) != 256 || !strings.HasPrefix(*repFail.Error, "UI_ACTION_ERROR:") {
		t.Fatalf("expected truncated 256-char Error on evicted failed replay, got %v", repFail.Error)
	}

	repIndet, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "home"},
		IdempotencyKey: "evict-indeterminate",
	})
	if err != nil || repIndet.ID != cmdIndet.ID || repIndet.Status != "indeterminate" || repIndet.FinishedAt == nil || *repIndet.FinishedAt != indetFinAt {
		t.Fatalf("Submit replay indeterminate mismatch: got %+v err=%v", repIndet, err)
	}

	repNatExp, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "recents"},
		IdempotencyKey: "evict-natural-expired",
	})
	if err != nil || repNatExp.ID != cmdNaturalExp.ID || repNatExp.Status != "expired" {
		t.Fatalf("Submit replay natural expired mismatch: got %+v err=%v", repNatExp, err)
	}

	repGrantExp, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "voice.preflight",
		Params:         map[string]any{},
		IdempotencyKey: "evict-grant-expired",
	})
	if err != nil || repGrantExp.ID != cmdGrantExp.ID || repGrantExp.Status != "expired" {
		t.Fatalf("Submit replay grant expired mismatch: got %+v err=%v", repGrantExp, err)
	}

	batchOuts, err := cp.SubmitBatch(ctx, devID, []simp.CommandInput{
		{Type: "signals.status", Params: map[string]any{}, IdempotencyKey: "evict-succeeded"},
		{Type: "ui.global", Params: map[string]any{"action": "back"}, IdempotencyKey: "evict-failed"},
		{Type: "ui.global", Params: map[string]any{"action": "home"}, IdempotencyKey: "evict-indeterminate"},
		{Type: "voice.preflight", Params: map[string]any{}, IdempotencyKey: "evict-grant-expired"},
		{Type: "ui.global", Params: map[string]any{"action": "home"}, IdempotencyKey: "evict-failed"}, // param mismatch -> 409
	})
	if err != nil || len(batchOuts) != 5 {
		t.Fatalf("SubmitBatch evicted replays: outs=%+v err=%v", batchOuts, err)
	}
	if batchOuts[0].Record == nil || batchOuts[0].Record.Status != "succeeded" || batchOuts[0].Record.ID != cmdSucc.ID {
		t.Fatalf("SubmitBatch[0] succeeded mismatch: %+v", batchOuts[0])
	}
	if batchOuts[1].Record == nil || batchOuts[1].Record.Status != "failed" || batchOuts[1].Record.Error == nil || len(*batchOuts[1].Record.Error) != 256 {
		t.Fatalf("SubmitBatch[1] failed mismatch: %+v", batchOuts[1])
	}
	if batchOuts[2].Record == nil || batchOuts[2].Record.Status != "indeterminate" {
		t.Fatalf("SubmitBatch[2] indeterminate mismatch: %+v", batchOuts[2])
	}
	if batchOuts[3].Record == nil || batchOuts[3].Record.Status != "expired" {
		t.Fatalf("SubmitBatch[3] expired mismatch: %+v", batchOuts[3])
	}
	var conflictErr *simp.HttpError
	if !errors.As(batchOuts[4].Err, &conflictErr) || conflictErr.Status != 409 {
		t.Fatalf("SubmitBatch[4] expected 409 Conflict on mismatched params, got %v", batchOuts[4].Err)
	}

	if queuedNotifications != queuedBeforeReplay {
		t.Fatalf("expected 0 new command deliveries queued on terminal evicted replays, got %d -> %d", queuedBeforeReplay, queuedNotifications)
	}

	// 4. Advance past ttlLong AND evict past the 300-entry evictedCommands ring:
	//    Submit still overlays terminal Status ("succeeded" / "failed" + Error + FinishedAt) from idempotency:<dev>:<hash>!
	nowMs += ttlLong + 10_000
	for i := 0; i < 320; i++ {
		nowMs++
		c, sErr := cp.Submit(ctx, devID, simp.CommandInput{
			Type:           "signals.status",
			Params:         map[string]any{},
			IdempotencyKey: fmt.Sprintf("filler-2-%03d", i),
			TTLMs:          &ttlLong,
		})
		if sErr != nil {
			t.Fatalf("filler2 Submit %d: %v", i, sErr)
		}
		if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{CommandID: c.ID, Status: "succeeded"}); cErr != nil {
			t.Fatalf("filler2 Complete %d: %v", i, cErr)
		}
	}
	queuedBeforeDeepReplay := queuedNotifications
	deepSucc, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "signals.status",
		Params:         map[string]any{},
		IdempotencyKey: "evict-succeeded",
	})
	if err != nil || deepSucc.ID != cmdSucc.ID || deepSucc.Status != "succeeded" || deepSucc.FinishedAt == nil || *deepSucc.FinishedAt != succFinAt {
		t.Fatalf("deep Submit replay succeeded expected status=succeeded (never clobbered to expired), got %+v err=%v", deepSucc, err)
	}
	deepFail, err := cp.Submit(ctx, devID, simp.CommandInput{
		Type:           "ui.global",
		Params:         map[string]any{"action": "back"},
		IdempotencyKey: "evict-failed",
	})
	if err != nil || deepFail.ID != cmdFail.ID || deepFail.Status != "failed" || deepFail.Error == nil {
		t.Fatalf("deep Submit replay failed expected status=failed with error preserved, got %+v err=%v", deepFail, err)
	}
	if queuedNotifications != queuedBeforeDeepReplay {
		t.Fatalf("expected 0 queued deliveries on deep evicted replay, got %d -> %d", queuedBeforeDeepReplay, queuedNotifications)
	}

	// 5. Direct JSON unmarshal & struct validation reject 1e400, 1e3000, >64-char json.Number, NaN, and Inf with 400.
	hugeDigits := "1" + strings.Repeat("0", 70)
	for _, badCmdJSON := range []string{
		`{"type":"ui.tap","params":{"x":1e400,"y":10},"idempotencyKey":"k-1e400"}`,
		`{"type":"ui.tap","params":{"x":10,"y":1e3000},"idempotencyKey":"k-1e3000"}`,
		`{"type":"signals.status","params":{},"idempotencyKey":"k-ttl","ttlMs":1e400}`,
		`{"type":"signals.status","params":{},"idempotencyKey":"k-extra","extra":1e3000}`,
		`{"type":"ui.tap","params":{"x":` + hugeDigits + `,"y":10},"idempotencyKey":"k-71digits"}`,
	} {
		var in simp.CommandInput
		uErr := json.Unmarshal([]byte(badCmdJSON), &in)
		var he *simp.HttpError
		if !errors.As(uErr, &he) || he.Status != 400 {
			t.Fatalf("CommandInput.UnmarshalJSON(%s): expected 400 HttpError, got %v", badCmdJSON, uErr)
		}
	}
	for _, badResJSON := range []string{
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","result":{"n":1e400}}`, simp.NewUUID()),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","result":[1e3000]}`, simp.NewUUID()),
	} {
		var in simp.ResultInput
		uErr := json.Unmarshal([]byte(badResJSON), &in)
		var he *simp.HttpError
		if !errors.As(uErr, &he) || he.Status != 400 {
			t.Fatalf("ResultInput.UnmarshalJSON(%s): expected 400 HttpError, got %v", badResJSON, uErr)
		}
	}
	for _, badEvJSON := range []string{
		fmt.Sprintf(`{"id":%q,"type":"voice.health","data":{"metric":1e400}}`, simp.NewUUID()),
		fmt.Sprintf(`{"id":%q,"type":"voice.health","data":{"nested":{"v":-1e3000}}}`, simp.NewUUID()),
	} {
		var in simp.EventInput
		uErr := json.Unmarshal([]byte(badEvJSON), &in)
		var he *simp.HttpError
		if !errors.As(uErr, &he) || he.Status != 400 {
			t.Fatalf("EventInput.UnmarshalJSON(%s): expected 400 HttpError, got %v", badEvJSON, uErr)
		}
	}
	for _, nonFinite := range []any{math.Inf(1), math.Inf(-1), math.NaN(), json.Number("1e400"), json.Number("1e3000")} {
		if !simp.HasInvalidTextValue(map[string]any{"v": nonFinite}) {
			t.Fatalf("expected HasInvalidTextValue==true for %v", nonFinite)
		}
		if err := cp.Presence(ctx, devID, nil, map[string]any{"v": nonFinite}); err == nil {
			t.Fatalf("expected Presence to reject non-finite value %v", nonFinite)
		}
	}
}
