package simp_test

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	simp "github.com/brokeboiflex/simp/sdk/go"
)

func TestAuthAndPublicDataRedaction(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()

	key, err := simp.GenerateApiKey()
	if err != nil {
		t.Fatalf("GenerateApiKey: %v", err)
	}
	if !simp.IsValidApiKeyFormat(key) {
		t.Fatalf("unexpected API key format: %s", key)
	}
	hash := simp.HashApiKey(key)
	if !simp.VerifyApiKey(key, &hash) {
		t.Fatal("VerifyApiKey failed for valid key")
	}
	if simp.VerifyApiKey(key+"x", &hash) || simp.VerifyApiKey(key, nil) {
		t.Fatal("VerifyApiKey matched wrong key")
	}

	reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{
		FcmToken: "fcm-tok-1",
	})
	if err != nil {
		t.Fatalf("RegisterDevice: %v", err)
	}

	// Verify Device and WebhookSubscription JSON never leak apiKeyHash or signingSecret.
	devJSON, err := json.Marshal(reg.Device)
	if err != nil {
		t.Fatalf("marshal device: %v", err)
	}
	if strings.Contains(string(devJSON), "apiKeyHash") || strings.Contains(string(devJSON), *reg.Device.ApiKeyHash) {
		t.Fatalf("Device JSON leaked apiKeyHash: %s", string(devJSON))
	}

	sub, err := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		Events:        []string{simp.WebhookEventMessageReceived},
		DeliveryURL:   "https://example.com/hook",
		SigningSecret: "super-secret-signing-key",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}
	subJSON, err := json.Marshal(sub)
	if err != nil {
		t.Fatalf("marshal webhook: %v", err)
	}
	if strings.Contains(string(subJSON), "signingSecret") || strings.Contains(string(subJSON), "super-secret-signing-key") {
		t.Fatalf("WebhookSubscription JSON leaked signingSecret: %s", string(subJSON))
	}

	redacted := simp.PublicData(map[string]any{
		"id":            reg.Device.ID,
		"apiKeyHash":    "deadbeef",
		"signingSecret": "topsecret",
		"nested":        []any{map[string]any{"apiKeyHash": "hidden", "ok": true}},
	}).(map[string]any)
	if _, exists := redacted["apiKeyHash"]; exists {
		t.Fatal("PublicData did not strip apiKeyHash")
	}
	if _, exists := redacted["signingSecret"]; exists {
		t.Fatal("PublicData did not strip signingSecret")
	}

	// Verify PublicData ALSO strips apiKeyHash and signingSecret nested inside Go structs and slices.
	nestedStructPayload := map[string]any{
		"sms": simp.Sms{
			ID:       simp.NewUUID(),
			DeviceID: reg.Device.ID,
			Type:     "SENT",
			Status:   "sent",
			Metadata: map[string]any{
				"simNumber":     1,
				"apiKeyHash":    "secret_hash_in_sms_metadata",
				"signingSecret": "secret_sign_in_sms_metadata",
				"deep":          map[string]any{"apiKeyHash": "secret_hash_deep"},
			},
		},
		"command": simp.CommandRecord{
			Version:        1,
			ID:             simp.NewUUID(),
			DeviceID:       reg.Device.ID,
			Type:           "signals.status",
			Scope:          simp.ScopeSignals,
			Params:         map[string]any{"signingSecret": "secret_in_cmd_params", "keepParam": "ok"},
			IdempotencyKey: "k1",
			Status:         "succeeded",
			Result:         map[string]any{"apiKeyHash": "secret_in_cmd_result", "keepResult": true},
			HasResult:      true,
		},
		"events": []simp.DeviceEvent{
			{
				ID:       simp.NewUUID(),
				Sequence: 1,
				Type:     "signals.status",
				Data:     map[string]any{"signingSecret": "secret_in_event_data", "battery": 95},
			},
		},
	}
	sanitizedBytes, err := json.Marshal(simp.PublicData(nestedStructPayload))
	if err != nil {
		t.Fatalf("marshal sanitized nested structs: %v", err)
	}
	sanitizedStr := string(sanitizedBytes)
	for _, forbidden := range []string{
		"apiKeyHash",
		"signingSecret",
		"secret_hash_in_sms_metadata",
		"secret_sign_in_sms_metadata",
		"secret_hash_deep",
		"secret_in_cmd_params",
		"secret_in_cmd_result",
		"secret_in_event_data",
	} {
		if strings.Contains(sanitizedStr, forbidden) {
			t.Fatalf("PublicData leaked %q in nested struct JSON: %s", forbidden, sanitizedStr)
		}
	}
	for _, preserved := range []string{`"simNumber":1`, `"keepParam":"ok"`, `"keepResult":true`, `"battery":95`} {
		if !strings.Contains(sanitizedStr, preserved) {
			t.Fatalf("PublicData lost expected field %s in %s", preserved, sanitizedStr)
		}
	}

	// Header auth verification (x-server-secret, RFC 9110 case-insensitive Bearer, x-api-key, cross-device 403).
	for _, scheme := range []string{"Bearer", "bearer", "BEARER", "bEaReR"} {
		hAdmin := http.Header{}
		hAdmin.Set("Authorization", scheme+" s3cr3t")
		if !simp.VerifyServerSecret(hAdmin, "s3cr3t") {
			t.Fatalf("%s server secret failed VerifyServerSecret", scheme)
		}
		if ident, rErr := simp.RequireServer(hAdmin, "s3cr3t"); rErr != nil || ident.Kind != simp.AuthServer {
			t.Fatalf("%s server secret failed RequireServer: %v", scheme, rErr)
		}
		if ident, rErr := simp.RequireDeviceAccess(ctx, stores.Devices, hAdmin, reg.Device.ID, "s3cr3t"); rErr != nil || ident.Kind != simp.AuthServer {
			t.Fatalf("%s server secret failed RequireDeviceAccess: %v", scheme, rErr)
		}
	}
	for _, badAuth := range []string{"bearer S3CR3T", "Basic s3cr3t", "bearer", "bearer ", "Bearer  s3cr3t"} {
		hBad := http.Header{}
		hBad.Set("Authorization", badAuth)
		if simp.VerifyServerSecret(hBad, "s3cr3t") {
			t.Fatalf("expected invalid Authorization %q to fail VerifyServerSecret", badAuth)
		}
	}
	if _, err := simp.RequireServer(http.Header{}, "s3cr3t"); err == nil {
		t.Fatal("expected 401 on missing server secret")
	}

	hDev := http.Header{}
	hDev.Set("x-api-key", reg.ApiKey)
	ident, err := simp.RequireDeviceAccess(ctx, stores.Devices, hDev, strings.ToUpper(reg.Device.ID), "s3cr3t")
	if err != nil || ident.Kind != simp.AuthDevice {
		t.Fatalf("RequireDeviceAccess own device failed: %v", err)
	}

	otherID := simp.NewUUID()
	if _, err := simp.RequireDeviceAccess(ctx, stores.Devices, hDev, otherID, "s3cr3t"); err == nil {
		t.Fatal("expected 403 when device key accesses foreign device")
	} else {
		var he *simp.HttpError
		if !errors.As(err, &he) || he.Status != 403 {
			t.Fatalf("expected 403 HttpError, got %v", err)
		}
	}
}

func TestDeviceLifecycleAndRevocation409(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()

	brand := "Google"
	model := "Pixel 8"
	reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{
		FcmToken: "tok-pixel",
		Brand:    &brand,
		Model:    &model,
	})
	if err != nil {
		t.Fatalf("RegisterDevice: %v", err)
	}

	// Partial update: clear Model with explicit Null, omit Brand so Brand stays "Google".
	updated, err := simp.UpdateDevice(ctx, stores.Devices, reg.Device.ID, simp.UpdateDeviceInput{
		Model: simp.Null[string](),
	})
	if err != nil {
		t.Fatalf("UpdateDevice: %v", err)
	}
	if updated.Brand == nil || *updated.Brand != "Google" {
		t.Fatalf("omitted Brand was unexpectedly modified: %v", updated.Brand)
	}
	if updated.Model != nil {
		t.Fatalf("Null Model was not cleared: %v", *updated.Model)
	}

	// Revoke device -> enabled=false, apiKeyHash=nil -> re-enable must return 409 Conflict.
	revoked, err := simp.RevokeDevice(ctx, stores.Devices, reg.Device.ID)
	if err != nil {
		t.Fatalf("RevokeDevice: %v", err)
	}
	if revoked.Enabled || revoked.ApiKeyHash != nil {
		t.Fatalf("expected disabled & nil apiKeyHash, got enabled=%v hash=%v", revoked.Enabled, revoked.ApiKeyHash)
	}

	tr := true
	_, err = simp.UpdateDevice(ctx, stores.Devices, reg.Device.ID, simp.UpdateDeviceInput{Enabled: &tr})
	var he *simp.HttpError
	if !errors.As(err, &he) || he.Status != 409 {
		t.Fatalf("expected 409 Conflict re-enabling revoked device, got %v", err)
	}
}

type mockSmsTransport struct {
	supportsMMS bool
	failIdx     map[int]bool
	sent        []simp.FcmMessage
}

func (m *mockSmsTransport) SupportsMMS() bool { return m.supportsMMS }

func (m *mockSmsTransport) SendEach(_ context.Context, msgs []simp.FcmMessage, _ string) (simp.FcmSendResponse, error) {
	m.sent = append(m.sent, msgs...)
	resps := make([]simp.FcmResponseItem, len(msgs))
	okCount := 0
	for i := range msgs {
		if m.failIdx[i] {
			resps[i] = simp.FcmResponseItem{Success: false, Error: &simp.FcmErrorInfo{Code: "UNREGISTERED", Message: "bad token"}}
		} else {
			okCount++
			resps[i] = simp.FcmResponseItem{Success: true, MessageID: simp.NewUUID()}
		}
	}
	return simp.FcmSendResponse{
		SuccessCount: okCount,
		FailureCount: len(msgs) - okCount,
		Responses:    resps,
	}, nil
}

func TestSmsMmsLifecycleAndEpochZero(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "tok-1"})
	if err != nil {
		t.Fatalf("RegisterDevice: %v", err)
	}
	devID := reg.Device.ID

	// Legacy transport without SupportsMMS rejects MMS before storing anything.
	legacyTransport := &mockSmsTransport{supportsMMS: false}
	imgBytes := []byte{0x89, 0x50, 0x4e, 0x47}
	imgB64 := base64.StdEncoding.EncodeToString(imgBytes)
	picName := "photo.png"
	_, err = simp.SendSMS(ctx, stores.Devices, stores.Sms, legacyTransport, nil, simp.SendSMSInput{
		DeviceID:   devID,
		Recipients: []string{"+48111222333"},
		Attachments: []simp.MmsAttachmentInput{
			{ContentType: "IMAGE/PNG", Name: &picName, Data: imgB64},
		},
	})
	if err == nil {
		t.Fatal("expected 400 when sending MMS over legacy transport")
	}

	// Command-capable transport accepts MMS even with empty text message.
	mmsTransport := &mockSmsTransport{supportsMMS: true}
	subj := "Hello MMS 🎉"
	sendRes, err := simp.SendSMS(ctx, stores.Devices, stores.Sms, mmsTransport, nil, simp.SendSMSInput{
		DeviceID:   devID,
		Recipients: []string{"+48 111 222 333", "+48444555666"},
		Subject:    &subj,
		Attachments: []simp.MmsAttachmentInput{
			{ContentType: "IMAGE/PNG", Name: &picName, Data: imgB64},
		},
	})
	if err != nil {
		t.Fatalf("SendSMS MMS: %v", err)
	}
	if len(sendRes.SmsIDs) != 2 {
		t.Fatalf("expected 2 smsIds, got %d", len(sendRes.SmsIDs))
	}

	// Both recipients share the single stored media attachment.
	msg0, err := simp.GetSMS(ctx, stores.Sms, devID, sendRes.SmsIDs[0])
	if err != nil || len(msg0.Attachments) != 1 || msg0.Attachments[0].ContentType != "image/png" {
		t.Fatalf("unexpected MMS record: %+v err=%v", msg0, err)
	}
	media, err := simp.GetMedia(ctx, stores.Sms, devID, msg0.Attachments[0].ID)
	if err != nil || media.Data != imgB64 {
		t.Fatalf("GetMedia mismatch: %+v err=%v", media, err)
	}
	// Wrong device gets 403 on GetMedia and GetSMS.
	if _, err := simp.GetMedia(ctx, stores.Sms, simp.NewUUID(), media.ID); err == nil {
		t.Fatal("expected 403 on cross-device GetMedia")
	}

	// SendBulkSMS rejects MMS and validates all entries upfront before storing anything.
	_, err = simp.SendBulkSMS(ctx, stores.Devices, stores.Sms, mmsTransport, nil, simp.SendBulkSMSInput{
		DeviceID:        devID,
		MessageTemplate: "tpl",
		Messages: []simp.BulkSMSMessageInput{
			{Message: "valid first", Recipients: []string{"+48123123123"}},
			{Message: "bad second", Recipients: []string{"+48111,+48222"}},
		},
	})
	if err == nil {
		t.Fatal("expected upfront validation error on comma-joined recipient in SendBulkSMS")
	}
	msgsAfterRejectedBulk, _ := simp.GetMessages(ctx, stores.Sms, devID, simp.ListSmsOptions{})
	if msgsAfterRejectedBulk.Meta.Total != 2 {
		t.Fatalf("rejected SendBulkSMS must not store partial rows, total=%d", msgsAfterRejectedBulk.Meta.Total)
	}

	// Monotonic SMS status transitions: delivered first -> late sent only fills missing sentAt; failed cannot overwrite delivered!
	tDelivered := int64(2000)
	tSent := int64(1000)
	tFailed := int64(3000)
	if _, err := simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{
		DeviceID:            devID,
		SmsID:               sendRes.SmsIDs[0],
		SmsBatchID:          &sendRes.SmsBatchID,
		Status:              "delivered",
		DeliveredAtInMillis: &tDelivered,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus delivered: %v", err)
	}
	if _, err := simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{
		DeviceID:       devID,
		SmsID:          sendRes.SmsIDs[0],
		Status:         "sent",
		SentAtInMillis: &tSent,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus late sent: %v", err)
	}
	if _, err := simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{
		DeviceID:         devID,
		SmsID:            sendRes.SmsIDs[0],
		Status:           "failed",
		FailedAtInMillis: &tFailed,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus conflicting failed: %v", err)
	}

	afterStatus, err := simp.GetSMS(ctx, stores.Sms, devID, sendRes.SmsIDs[0])
	if err != nil {
		t.Fatalf("GetSMS: %v", err)
	}
	if afterStatus.Status != "delivered" || afterStatus.SentAt == nil || afterStatus.SentAt.UnixMilli() != 1000 || afterStatus.FailedAt != nil {
		t.Fatalf("unexpected monotonic status state: %+v", afterStatus)
	}

	// ReceiveSMS with ReceivedAtInMillis = 0 (Unix epoch!) and empty message with MMS attachment.
	epochZero := int64(0)
	inbound, err := simp.ReceiveSMS(ctx, stores.Devices, stores.Sms, nil, simp.ReceiveSMSInput{
		DeviceID:           devID,
		Sender:             "+48999888777",
		ReceivedAtInMillis: &epochZero,
		Attachments: []simp.MmsAttachmentInput{
			{ContentType: "image/png", Data: imgB64},
		},
	})
	if err != nil {
		t.Fatalf("ReceiveSMS epoch 0: %v", err)
	}
	if inbound.ReceivedAt == nil || inbound.ReceivedAt.UnixMilli() != 0 {
		t.Fatalf("expected ReceivedAt == 1970-01-01T00:00:00Z, got %v", inbound.ReceivedAt)
	}

	// MemoryStores cloneMap MUST preserve 64-bit integer precision above 2^53 via json.Number.
	const bigInt64 int64 = 9007199254740993 // 2^53 + 1 (loses precision if decoded as float64)
	bodyBig := "precision check"
	recipBig := "+48123456789"
	createdBig, err := stores.Sms.Create(ctx, simp.NewSms{
		DeviceID:  devID,
		Message:   &bodyBig,
		Type:      "SENT",
		Recipient: &recipBig,
		Status:    "sent",
		Metadata:  map[string]any{"snowflakeId": bigInt64},
	})
	if err != nil {
		t.Fatalf("Sms.Create bigInt64 metadata: %v", err)
	}
	numVal, ok := createdBig.Metadata["snowflakeId"].(json.Number)
	if !ok || numVal.String() != "9007199254740993" {
		t.Fatalf("expected MemoryStores cloneMap to preserve json.Number(\"9007199254740993\"), got %T (%v)", createdBig.Metadata["snowflakeId"], createdBig.Metadata["snowflakeId"])
	}
}

type caseSensitiveWebhookStore struct {
	simp.WebhookStore
	lastSubID string
}

func (c *caseSensitiveWebhookStore) ListNotifications(ctx context.Context, opts simp.ListNotificationsOptions) (simp.Paginated[simp.WebhookNotification], error) {
	c.lastSubID = opts.WebhookSubscriptionID
	if opts.WebhookSubscriptionID != "" && opts.WebhookSubscriptionID != strings.ToLower(opts.WebhookSubscriptionID) {
		return simp.Paginated[simp.WebhookNotification]{}, errors.New("non-canonical webhookSubscriptionId reached store")
	}
	return c.WebhookStore.ListNotifications(ctx, opts)
}

func TestWebhooksHMACBackoffAbortAndInactiveSkip(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()

	var attempts atomic.Int32
	var succeed atomic.Bool
	secret := "whsec_test_secret_123456"

	var lastEventHdr string
	var sigVerified atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		attempts.Add(1)
		var buf [4096]byte
		n, _ := r.Body.Read(buf[:])
		raw := buf[:n]
		lastEventHdr = r.Header.Get(simp.WebhookEventHeader)
		if simp.VerifyWebhookSignature(secret, raw, r.Header.Get(simp.WebhookSignatureHeader)) {
			sigVerified.Store(true)
		}
		if succeed.Load() {
			w.WriteHeader(http.StatusOK)
			return
		}
		w.WriteHeader(http.StatusInternalServerError)
	}))
	defer srv.Close()

	sub, err := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		Events:        []string{simp.WebhookEventMessageReceived, simp.WebhookEventSignalsStatus},
		DeliveryURL:   srv.URL,
		SigningSecret: secret,
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	// 1. Device event webhook (smsId == nil) succeeds and verifies HMAC signature.
	succeed.Store(true)
	if err := simp.EnqueueDeviceEventWebhook(ctx, stores.Webhooks, simp.NewUUID(), simp.DeviceEvent{
		ID:        simp.NewUUID(),
		Sequence:  7,
		Type:      simp.WebhookEventSignalsStatus,
		Data:      map[string]any{"reason": "initial"},
		CreatedAt: 1700000000000,
	}); err != nil {
		t.Fatalf("EnqueueDeviceEventWebhook: %v", err)
	}
	n, err := simp.DeliverDueWebhooks(ctx, stores.Webhooks, srv.Client())
	if err != nil || n != 1 || !sigVerified.Load() || lastEventHdr != simp.WebhookEventSignalsStatus {
		t.Fatalf("DeliverDueWebhooks failed: n=%d sig=%v hdr=%s err=%v", n, sigVerified.Load(), lastEventHdr, err)
	}

	// 2. Failing 6 times aborts delivery and clears nextDeliveryAttemptAt.
	succeed.Store(false)
	smsID := simp.NewUUID()
	if err := simp.EnqueueWebhook(ctx, stores.Webhooks, simp.WebhookEventMessageReceived, smsID); err != nil {
		t.Fatalf("EnqueueWebhook: %v", err)
	}
	for i := 1; i <= 6; i++ {
		page, _ := simp.ListNotifications(ctx, stores.Webhooks, simp.ListNotificationsOptions{Event: simp.WebhookEventMessageReceived})
		notif := page.Data[0]
		ok, dErr := simp.DeliverOneWebhook(ctx, stores.Webhooks, notif, *sub, srv.Client())
		if dErr != nil || ok {
			t.Fatalf("attempt %d expected ok=false err=nil, got ok=%v err=%v", i, ok, dErr)
		}
	}
	page, _ := simp.ListNotifications(ctx, stores.Webhooks, simp.ListNotificationsOptions{Event: simp.WebhookEventMessageReceived})
	aborted := page.Data[0]
	if aborted.DeliveryAttemptCount != 6 || aborted.DeliveryAttemptAbortedAt == nil || aborted.NextDeliveryAttemptAt != nil {
		t.Fatalf("expected aborted after 6 attempts with nil nextDeliveryAttemptAt, got %+v", aborted)
	}

	// 3. Inactive subscription skip sets nextDeliveryAttemptAt = nil without POSTing.
	beforeAttempts := attempts.Load()
	smsID2 := simp.NewUUID()
	_ = simp.EnqueueWebhook(ctx, stores.Webhooks, simp.WebhookEventMessageReceived, smsID2)
	f := false
	_, _ = simp.UpdateWebhook(ctx, stores.Webhooks, sub.ID, simp.WebhookSubscriptionUpdate{IsActive: &f})
	_, _ = simp.DeliverDueWebhooks(ctx, stores.Webhooks, srv.Client())
	if attempts.Load() != beforeAttempts {
		t.Fatal("inactive subscription must not receive HTTP POST")
	}
	page2, _ := simp.ListNotifications(ctx, stores.Webhooks, simp.ListNotificationsOptions{Event: simp.WebhookEventMessageReceived})
	if page2.Data[0].NextDeliveryAttemptAt != nil {
		t.Fatalf("expected skipped notification nextDeliveryAttemptAt=nil, got %v", page2.Data[0].NextDeliveryAttemptAt)
	}

	// 4. ListNotifications validates non-UUID webhookSubscriptionId (400) and canonicalizes uppercase UUIDs.
	csWebhooks := &caseSensitiveWebhookStore{WebhookStore: stores.Webhooks}
	_, err = simp.ListNotifications(ctx, csWebhooks, simp.ListNotificationsOptions{
		WebhookSubscriptionID: "not-a-uuid",
	})
	var httpErr *simp.HttpError
	if !errors.As(err, &httpErr) || httpErr.Status != http.StatusBadRequest {
		t.Fatalf("expected 400 Bad Request for non-UUID webhookSubscriptionId, got %v", err)
	}
	if csWebhooks.lastSubID != "" {
		t.Fatalf("non-UUID webhookSubscriptionId should not reach store, got %q", csWebhooks.lastSubID)
	}
	page3, err := simp.ListNotifications(ctx, csWebhooks, simp.ListNotificationsOptions{
		WebhookSubscriptionID: strings.ToUpper(sub.ID),
	})
	if err != nil {
		t.Fatalf("ListNotifications with uppercase UUID failed: %v", err)
	}
	if csWebhooks.lastSubID != strings.ToLower(sub.ID) {
		t.Fatalf("expected canonical lowercase webhookSubscriptionId %q, got %q", strings.ToLower(sub.ID), csWebhooks.lastSubID)
	}
	if page3.Meta.Total == 0 {
		t.Fatalf("expected notifications for subscription %s, got total=0", sub.ID)
	}
}

func TestFcmClientJWTAndMemoryStateStoreIsolation(t *testing.T) {
	ctx := context.Background()

	// NewFcmClient without SendFunc requires non-empty ProjectID.
	if _, err := simp.NewFcmClient(simp.FcmConfig{}); err == nil {
		t.Fatal("expected NewFcmClient with empty ProjectID and nil SendFunc to return error")
	}

	// Generate ephemeral RSA keypair to test real RS256 JWT assertion + FCM v1 HTTP call.
	priv, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatalf("rsa.GenerateKey: %v", err)
	}
	pkcs8, err := x509.MarshalPKCS8PrivateKey(priv)
	if err != nil {
		t.Fatalf("MarshalPKCS8PrivateKey: %v", err)
	}
	pemBytes := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: pkcs8})

	var gotBearer string
	mockGoogle := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/token" {
			_ = r.ParseForm()
			if r.Form.Get("assertion") == "" {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"access_token": "ya29.mock_token",
				"expires_in":   3600,
			})
			return
		}
		gotBearer = r.Header.Get("Authorization")
		_ = json.NewEncoder(w).Encode(map[string]any{"name": "projects/demo/messages/42"})
	}))
	defer mockGoogle.Close()

	fcm, err := simp.NewFcmClient(simp.FcmConfig{
		ProjectID:   "demo",
		ClientEmail: "firebase-adminsdk@demo.iam.gserviceaccount.com",
		PrivateKey:  string(pemBytes),
		TokenURI:    mockGoogle.URL + "/token",
		Endpoint:    mockGoogle.URL + "/v1/projects/demo/messages:send",
		HTTPClient:  mockGoogle.Client(),
	})
	if err != nil {
		t.Fatalf("NewFcmClient: %v", err)
	}
	resp, err := fcm.SendEach(ctx, []simp.FcmMessage{simp.WakeMessage("dev-fcm-tok")}, "")
	if err != nil || resp.SuccessCount != 1 || gotBearer != "Bearer ya29.mock_token" {
		t.Fatalf("FcmClient.SendEach failed: resp=%+v bearer=%q err=%v", resp, gotBearer, err)
	}

	// MemoryStateStore: mutations inside Read never persist, and concurrent Transacts serialize cleanly.
	state := simp.NewMemoryStateStore()
	var wg sync.WaitGroup
	for i := 0; i < 20; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_ = state.Transact(ctx, "counter", func(s map[string]any) error {
				cur := 0
				if n, ok := s["n"].(json.Number); ok {
					v, _ := n.Int64()
					cur = int(v)
				}
				s["n"] = cur + 1
				return nil
			})
		}()
	}
	wg.Wait()

	// Mutate inside Read and attempt a failing Transact: neither may alter stored value 20.
	_ = state.Read(ctx, "counter", func(s map[string]any) error {
		s["n"] = 9999
		return nil
	})
	_ = state.Transact(ctx, "counter", func(s map[string]any) error {
		s["n"] = 8888
		return errors.New("abort")
	})

	var finalCount int64
	_ = state.Read(ctx, "counter", func(s map[string]any) error {
		n := s["n"].(json.Number)
		finalCount, _ = n.Int64()
		return nil
	})
	if finalCount != 20 {
		t.Fatalf("expected counter == 20, got %d", finalCount)
	}

	// SetupLink RFC 3986 space -> %20 (never +) and literal + -> %2B.
	link := simp.SetupLink(simp.SetupLinkInput{
		URL:   "http://10.0.2.2:3000/api v1+test/",
		Token: "tok_abc123",
	})
	if strings.Contains(link, "+") || !strings.Contains(link, "%20") || !strings.Contains(link, "%2B") {
		t.Fatalf("SetupLink violated RFC 3986 encoding: %s", link)
	}
}

func TestUpdateSMSStatusBatchOwnershipAndOmittedRollup(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	sender, err := simp.NewSender(simp.SenderConfig{
		Stores:       stores,
		ServerSecret: "sec-batch-idor",
		Fcm: simp.FcmConfig{
			ProjectID: "test",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "m1"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("NewSender: %v", err)
	}

	regA, err := sender.RegisterDevice(ctx, simp.RegisterDeviceInput{FcmToken: "tok-a"})
	if err != nil {
		t.Fatalf("RegisterDevice A: %v", err)
	}
	regB, err := sender.RegisterDevice(ctx, simp.RegisterDeviceInput{FcmToken: "tok-b"})
	if err != nil {
		t.Fatalf("RegisterDevice B: %v", err)
	}

	// Create two batches for Device A and one batch for Device B directly in pending state.
	batchA1, err := stores.Sms.CreateBatch(ctx, simp.NewSmsBatch{DeviceID: regA.Device.ID, Status: "pending"})
	if err != nil {
		t.Fatalf("CreateBatch A1: %v", err)
	}
	smsA1, err := stores.Sms.Create(ctx, simp.NewSms{
		DeviceID:   regA.Device.ID,
		SmsBatchID: &batchA1.ID,
		Type:       "SENT",
		Status:     "pending",
	})
	if err != nil {
		t.Fatalf("Create smsA1: %v", err)
	}

	batchA2, err := stores.Sms.CreateBatch(ctx, simp.NewSmsBatch{DeviceID: regA.Device.ID, Status: "pending"})
	if err != nil {
		t.Fatalf("CreateBatch A2: %v", err)
	}
	_, err = stores.Sms.Create(ctx, simp.NewSms{
		DeviceID:   regA.Device.ID,
		SmsBatchID: &batchA2.ID,
		Type:       "SENT",
		Status:     "pending",
	})
	if err != nil {
		t.Fatalf("Create smsA2: %v", err)
	}

	batchB, err := stores.Sms.CreateBatch(ctx, simp.NewSmsBatch{DeviceID: regB.Device.ID, Status: "pending"})
	if err != nil {
		t.Fatalf("CreateBatch B: %v", err)
	}
	_, err = stores.Sms.Create(ctx, simp.NewSms{
		DeviceID:   regB.Device.ID,
		SmsBatchID: &batchB.ID,
		Type:       "SENT",
		Status:     "failed",
	})
	if err != nil {
		t.Fatalf("Create smsB: %v", err)
	}

	// 1. Cross-device SmsBatch tampering (IDOR): Device A passes Device B's smsBatchId -> 403 Forbidden.
	_, err = sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
		DeviceID:   regA.Device.ID,
		SmsID:      smsA1.ID,
		SmsBatchID: &batchB.ID,
		Status:     "failed",
	})
	var httpErr *simp.HttpError
	if !errors.As(err, &httpErr) || httpErr.Status != http.StatusForbidden {
		t.Fatalf("expected 403 Forbidden on cross-device smsBatchId, got %v", err)
	}
	bAfter, _ := stores.Sms.GetBatchByID(ctx, batchB.ID)
	if bAfter.Status != "pending" {
		t.Fatalf("foreign device batch was tampered with: status=%q", bAfter.Status)
	}
	a1After, _ := stores.Sms.GetByID(ctx, smsA1.ID)
	if a1After.Status != "pending" {
		t.Fatalf("smsA1 should remain pending after rejected cross-device batch update, got %q", a1After.Status)
	}

	// 2. Same-device mismatched smsBatchId -> 400 Bad Request; batchA2 untouched.
	_, err = sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
		DeviceID:   regA.Device.ID,
		SmsID:      smsA1.ID,
		SmsBatchID: &batchA2.ID,
		Status:     "sent",
	})
	if !errors.As(err, &httpErr) || httpErr.Status != http.StatusBadRequest {
		t.Fatalf("expected 400 Bad Request on mismatched smsBatchId, got %v", err)
	}
	a2BatchAfter, _ := stores.Sms.GetBatchByID(ctx, batchA2.ID)
	if a2BatchAfter.Status != "pending" {
		t.Fatalf("unrelated batchA2 was modified: status=%q", a2BatchAfter.Status)
	}

	// 2b. Explicit blank or whitespace-only smsBatchId -> 400 Bad Request (matching JS/Python/spec).
	for _, blank := range []string{"", "   "} {
		b := blank
		_, err = sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
			DeviceID:   regA.Device.ID,
			SmsID:      smsA1.ID,
			SmsBatchID: &b,
			Status:     "sent",
		})
		if !errors.As(err, &httpErr) || httpErr.Status != http.StatusBadRequest {
			t.Fatalf("expected 400 Bad Request on blank smsBatchId=%q, got %v", blank, err)
		}
	}
	a1StillPending, _ := stores.Sms.GetByID(ctx, smsA1.ID)
	if a1StillPending.Status != "pending" {
		t.Fatalf("smsA1 should remain pending after rejected blank smsBatchId, got %q", a1StillPending.Status)
	}

	// 2c. Blank status must return 400 Bad Request upfront even for a non-existent smsId (never 404).
	_, err = sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
		DeviceID: regA.Device.ID,
		SmsID:    simp.NewUUID(),
		Status:   "   ",
	})
	if !errors.As(err, &httpErr) || httpErr.Status != http.StatusBadRequest {
		t.Fatalf("expected 400 Bad Request for blank status on non-existent smsId, got %v", err)
	}

	// 3. Omitted smsBatchId MUST still roll up existing.SmsBatchID!
	if _, err := sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
		DeviceID: regA.Device.ID,
		SmsID:    smsA1.ID,
		Status:   "delivered",
	}); err != nil {
		t.Fatalf("UpdateSMSStatus omitting smsBatchId failed: %v", err)
	}
	a1BatchAfter, _ := stores.Sms.GetBatchByID(ctx, batchA1.ID)
	if a1BatchAfter.Status != "completed" {
		t.Fatalf("expected batchA1 to roll up to 'completed' when smsBatchId omitted, got %q", a1BatchAfter.Status)
	}
}

func TestToErrorResponseRedactsInternal500AndWebhookNoHTMLEscape(t *testing.T) {
	status, body := simp.ToErrorResponse(errors.New("pq: password authentication failed for user simp_prod"))
	if status != 500 {
		t.Fatalf("expected 500, got %d", status)
	}
	if body["error"] != "Internal server error" {
		t.Fatalf("ToErrorResponse leaked internal error string: %#v", body)
	}
	if body["success"] != false {
		t.Fatalf("expected success=false, got %#v", body)
	}

	status400, body400 := simp.ToErrorResponse(simp.BadRequest("explicit client error"))
	if status400 != 400 || body400["error"] != "explicit client error" {
		t.Fatalf("HttpError should preserve status/message: %d %#v", status400, body400)
	}

	// DeliverOneWebhook must not HTML-escape <, >, & in webhook JSON payload.
	var receivedRaw []byte
	var receivedSig string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		receivedSig = r.Header.Get(simp.WebhookSignatureHeader)
		receivedRaw, _ = io.ReadAll(r.Body)
		w.WriteHeader(http.StatusOK)
	}))
	defer srv.Close()

	stores := simp.NewMemoryStores()
	ctx := context.Background()
	sub, err := stores.Webhooks.CreateSubscription(ctx, simp.NewWebhookSubscription{
		Events:        []string{"signals.status"},
		DeliveryURL:   srv.URL,
		SigningSecret: "whsec-html-test-1234",
	})
	if err != nil {
		t.Fatalf("CreateSubscription: %v", err)
	}
	notif, err := stores.Webhooks.CreateNotification(ctx, simp.NewWebhookNotification{
		WebhookSubscriptionID: sub.ID,
		Event:                 "signals.status",
		Payload: map[string]any{
			"event": "signals.status",
			"note":  "a < b & c > d",
		},
	})
	if err != nil {
		t.Fatalf("CreateNotification: %v", err)
	}
	ok, err := simp.DeliverOneWebhook(ctx, stores.Webhooks, *notif, *sub, srv.Client())
	if err != nil || !ok {
		t.Fatalf("DeliverOneWebhook failed: ok=%v err=%v", ok, err)
	}
	if strings.Contains(string(receivedRaw), `\u003c`) || !strings.Contains(string(receivedRaw), `"a < b & c > d"`) {
		t.Fatalf("webhook payload was HTML-escaped: %s", string(receivedRaw))
	}
	if !simp.VerifyWebhookSignature(sub.SigningSecret, receivedRaw, receivedSig) {
		t.Fatalf("webhook signature mismatch over raw non-HTML-escaped body")
	}
}

func TestUpdateSMSStatusReceivedImmutableAndRepeatedTerminalIdempotent(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	transport := &mockSmsTransport{supportsMMS: true}

	reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "tok-sms-imm"})
	if err != nil {
		t.Fatalf("RegisterDevice: %v", err)
	}

	// 1. Inbound RECEIVED SMS MUST reject UpdateSMSStatus with 400 and never transition.
	inbound, err := simp.ReceiveSMS(ctx, stores.Devices, stores.Sms, nil, simp.ReceiveSMSInput{
		DeviceID: reg.Device.ID,
		Sender:   "+15550001111",
		Message:  "hello inbound",
	})
	if err != nil {
		t.Fatalf("ReceiveSMS: %v", err)
	}
	var notifyCount int
	notifyFn := func(_ context.Context, _, _ string) error {
		notifyCount++
		return nil
	}
	_, err = simp.UpdateSMSStatus(ctx, stores.Sms, notifyFn, simp.UpdateSMSStatusInput{
		DeviceID: reg.Device.ID,
		SmsID:    inbound.ID,
		Status:   "delivered",
	})
	var httpErr *simp.HttpError
	if !errors.As(err, &httpErr) || httpErr.Status != http.StatusBadRequest {
		t.Fatalf("expected 400 Bad Request updating RECEIVED SMS, got %v", err)
	}
	if notifyCount != 0 {
		t.Fatalf("expected 0 notifications for rejected RECEIVED update, got %d", notifyCount)
	}
	inboundAfter, _ := stores.Sms.GetByID(ctx, inbound.ID)
	if inboundAfter.Status != "received" {
		t.Fatalf("RECEIVED SMS status mutated to %q", inboundAfter.Status)
	}
	// Combined RECEIVED SMS + foreign device's smsBatchId MUST enforce 403 cross-device isolation first.
	regForeign, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "tok-sms-foreign"})
	if err != nil {
		t.Fatalf("RegisterDevice foreign: %v", err)
	}
	foreignSend, err := simp.SendSMS(ctx, stores.Devices, stores.Sms, transport, nil, simp.SendSMSInput{
		DeviceID:   regForeign.Device.ID,
		Message:    "foreign-batch",
		Recipients: []string{"+15550009999"},
	})
	if err != nil {
		t.Fatalf("SendSMS foreign: %v", err)
	}
	foreignBatchID := strings.ToUpper(foreignSend.SmsBatchID)
	_, err = simp.UpdateSMSStatus(ctx, stores.Sms, notifyFn, simp.UpdateSMSStatusInput{
		DeviceID:   strings.ToUpper(reg.Device.ID),
		SmsID:      strings.ToUpper(inbound.ID),
		SmsBatchID: &foreignBatchID,
		Status:     "delivered",
	})
	if !errors.As(err, &httpErr) || httpErr.Status != http.StatusForbidden {
		t.Fatalf("expected 403 Forbidden for RECEIVED SMS with foreign smsBatchId, got %v", err)
	}

	// 2. Repeated delivered report MUST ack without overwriting deliveredAt or firing duplicate webhook.
	res1, err := simp.SendSMS(ctx, stores.Devices, stores.Sms, transport, nil, simp.SendSMSInput{
		DeviceID:   reg.Device.ID,
		Message:    "outbound-1",
		Recipients: []string{"+15550002222"},
	})
	if err != nil {
		t.Fatalf("SendSMS 1: %v", err)
	}
	t1 := int64(1700000001000)
	t2 := int64(1700000099000)
	if _, err := simp.UpdateSMSStatus(ctx, stores.Sms, notifyFn, simp.UpdateSMSStatusInput{
		DeviceID:            reg.Device.ID,
		SmsID:               res1.SmsIDs[0],
		Status:              "delivered",
		DeliveredAtInMillis: &t1,
	}); err != nil {
		t.Fatalf("first delivered: %v", err)
	}
	if notifyCount != 1 {
		t.Fatalf("expected 1 webhook after first delivered, got %d", notifyCount)
	}
	ack, err := simp.UpdateSMSStatus(ctx, stores.Sms, notifyFn, simp.UpdateSMSStatusInput{
		DeviceID:            reg.Device.ID,
		SmsID:               res1.SmsIDs[0],
		Status:              "delivered",
		DeliveredAtInMillis: &t2,
	})
	if err != nil || !ack.Success {
		t.Fatalf("repeated delivered should ack cleanly: %+v err=%v", ack, err)
	}
	if notifyCount != 1 {
		t.Fatalf("repeated delivered fired duplicate webhook! count=%d", notifyCount)
	}
	got1, _ := stores.Sms.GetByID(ctx, res1.SmsIDs[0])
	if got1.DeliveredAt == nil || got1.DeliveredAt.UnixMilli() != t1 {
		t.Fatalf("repeated delivered overwrote deliveredAt: got %v, want %d", got1.DeliveredAt, t1)
	}

	// 3. Repeated failed report MUST ack without overwriting failedAt/errorCode/errorMessage or firing duplicate webhook.
	res2, err := simp.SendSMS(ctx, stores.Devices, stores.Sms, transport, nil, simp.SendSMSInput{
		DeviceID:   reg.Device.ID,
		Message:    "outbound-2",
		Recipients: []string{"+15550003333"},
	})
	if err != nil {
		t.Fatalf("SendSMS 2: %v", err)
	}
	notifyCount = 0
	code1, msg1 := "ERR_1", "first failure"
	code2, msg2 := "ERR_2", "second failure"
	if _, err := simp.UpdateSMSStatus(ctx, stores.Sms, notifyFn, simp.UpdateSMSStatusInput{
		DeviceID:         reg.Device.ID,
		SmsID:            res2.SmsIDs[0],
		Status:           "failed",
		FailedAtInMillis: &t1,
		ErrorCode:        &code1,
		ErrorMessage:     &msg1,
	}); err != nil {
		t.Fatalf("first failed: %v", err)
	}
	if notifyCount != 1 {
		t.Fatalf("expected 1 webhook after first failed, got %d", notifyCount)
	}
	ack2, err := simp.UpdateSMSStatus(ctx, stores.Sms, notifyFn, simp.UpdateSMSStatusInput{
		DeviceID:         reg.Device.ID,
		SmsID:            res2.SmsIDs[0],
		Status:           "failed",
		FailedAtInMillis: &t2,
		ErrorCode:        &code2,
		ErrorMessage:     &msg2,
	})
	if err != nil || !ack2.Success {
		t.Fatalf("repeated failed should ack cleanly: %+v err=%v", ack2, err)
	}
	if notifyCount != 1 {
		t.Fatalf("repeated failed fired duplicate webhook! count=%d", notifyCount)
	}
	got2, _ := stores.Sms.GetByID(ctx, res2.SmsIDs[0])
	if got2.FailedAt == nil || got2.FailedAt.UnixMilli() != t1 ||
		got2.ErrorCode == nil || *got2.ErrorCode != code1 ||
		got2.ErrorMessage == nil || *got2.ErrorMessage != msg1 {
		t.Fatalf("repeated failed overwrote fields: %+v", got2)
	}
}

func TestNulByteAndInt4AndPaginationOverflowGuards(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	transport := &mockSmsTransport{supportsMMS: true}

	expect400 := func(name string, err error) {
		t.Helper()
		var httpErr *simp.HttpError
		if !errors.As(err, &httpErr) || httpErr.Status != http.StatusBadRequest {
			t.Fatalf("%s: expected 400 Bad Request, got %v", name, err)
		}
	}

	nulStr := "bad\x00value"
	tooBigInt := math.MaxInt32 + 1
	negInt := -1

	// Devices
	_, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: nulStr})
	expect400("RegisterDevice fcmToken NUL", err)
	_, err = simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "ok", Brand: &nulStr})
	expect400("RegisterDevice brand NUL", err)
	_, err = simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "ok", AppVersionCode: &tooBigInt})
	expect400("RegisterDevice appVersionCode > MaxInt32", err)
	_, err = simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "ok", SimCardCount: &negInt})
	expect400("RegisterDevice simCardCount < 0", err)

	reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "ok-tok"})
	if err != nil {
		t.Fatalf("RegisterDevice valid: %v", err)
	}
	_, err = simp.UpdateDevice(ctx, stores.Devices, reg.Device.ID, simp.UpdateDeviceInput{Model: simp.Some(nulStr)})
	expect400("UpdateDevice model NUL", err)
	_, err = simp.UpdateDevice(ctx, stores.Devices, reg.Device.ID, simp.UpdateDeviceInput{AppVersionCode: simp.Some(tooBigInt)})
	expect400("UpdateDevice appVersionCode > MaxInt32", err)
	_, err = simp.UpdateDevice(ctx, stores.Devices, reg.Device.ID, simp.UpdateDeviceInput{SimCardCount: simp.Some(tooBigInt)})
	expect400("UpdateDevice simCardCount > MaxInt32", err)

	// Webhooks
	_, err = simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		DeliveryURL:   "https://example.com/\x00hook",
		SigningSecret: "sec",
		Events:        []string{"message.received"},
	})
	expect400("CreateWebhook deliveryUrl NUL", err)
	_, err = simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		DeliveryURL:   "https://example.com/hook",
		SigningSecret: "sec\x00",
		Events:        []string{"message.received"},
	})
	expect400("CreateWebhook signingSecret NUL", err)
	_, err = simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		DeliveryURL:   "https://example.com/hook",
		SigningSecret: "sec",
		Events:        []string{"message.\x00received"},
	})
	expect400("CreateWebhook events NUL", err)
	sub, err := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		DeliveryURL:   "https://example.com/hook",
		SigningSecret: "sec",
		Events:        []string{"message.received"},
	})
	if err != nil {
		t.Fatalf("CreateWebhook valid: %v", err)
	}
	_, err = simp.UpdateWebhook(ctx, stores.Webhooks, sub.ID, simp.WebhookSubscriptionUpdate{DeliveryURL: &nulStr})
	expect400("UpdateWebhook deliveryUrl NUL", err)
	_, err = simp.ListNotifications(ctx, stores.Webhooks, simp.ListNotificationsOptions{Event: nulStr})
	expect400("ListNotifications event NUL", err)

	// SMS / MMS
	_, err = simp.SendSMS(ctx, stores.Devices, stores.Sms, transport, nil, simp.SendSMSInput{
		DeviceID:   reg.Device.ID,
		Message:    nulStr,
		Recipients: []string{"+15551112222"},
	})
	expect400("SendSMS message NUL", err)
	_, err = simp.SendSMS(ctx, stores.Devices, stores.Sms, transport, nil, simp.SendSMSInput{
		DeviceID:   reg.Device.ID,
		Message:    "hi",
		Recipients: []string{"+1555\x002222"},
	})
	expect400("SendSMS recipient NUL", err)
	_, err = simp.SendSMS(ctx, stores.Devices, stores.Sms, transport, nil, simp.SendSMSInput{
		DeviceID:   reg.Device.ID,
		Message:    "hi",
		Recipients: []string{"+15551112222"},
		Metadata:   map[string]any{"nested": map[string]any{"k": nulStr}},
	})
	expect400("SendSMS nested metadata NUL", err)
	_, err = simp.SendSMS(ctx, stores.Devices, stores.Sms, transport, nil, simp.SendSMSInput{
		DeviceID:   reg.Device.ID,
		Message:    "hi",
		Recipients: []string{"+15551112222"},
		Subject:    &nulStr,
		Attachments: []simp.MmsAttachmentInput{{
			ContentType: "text/plain",
			Data:        base64.StdEncoding.EncodeToString([]byte("abc")),
		}},
	})
	expect400("SendSMS subject NUL", err)
	_, err = simp.SendBulkSMS(ctx, stores.Devices, stores.Sms, transport, nil, simp.SendBulkSMSInput{
		DeviceID:        reg.Device.ID,
		MessageTemplate: nulStr,
		Messages:        []simp.BulkSMSMessageInput{{Message: "ok", Recipients: []string{"+15551112222"}}},
	})
	expect400("SendBulkSMS messageTemplate NUL", err)
	_, err = simp.SendBulkSMS(ctx, stores.Devices, stores.Sms, transport, nil, simp.SendBulkSMSInput{
		DeviceID:        reg.Device.ID,
		MessageTemplate: "tpl",
		Messages:        []simp.BulkSMSMessageInput{{Message: "ok", Recipients: []string{"+15551112222"}, Metadata: map[string]any{"bad\x00key": "v"}}},
	})
	expect400("SendBulkSMS metadata key NUL", err)
	_, err = simp.ReceiveSMS(ctx, stores.Devices, stores.Sms, nil, simp.ReceiveSMSInput{
		DeviceID: reg.Device.ID,
		Sender:   nulStr,
		Message:  "ok",
	})
	expect400("ReceiveSMS sender NUL", err)
	_, err = simp.ReceiveSMS(ctx, stores.Devices, stores.Sms, nil, simp.ReceiveSMSInput{
		DeviceID: reg.Device.ID,
		Sender:   "+15551112222",
		Message:  nulStr,
	})
	expect400("ReceiveSMS message NUL", err)

	sent, err := simp.SendSMS(ctx, stores.Devices, stores.Sms, transport, nil, simp.SendSMSInput{
		DeviceID:   reg.Device.ID,
		Message:    "ok",
		Recipients: []string{"+15551112222"},
	})
	if err != nil {
		t.Fatalf("SendSMS valid: %v", err)
	}
	_, err = simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{
		DeviceID:     reg.Device.ID,
		SmsID:        sent.SmsIDs[0],
		Status:       "failed",
		ErrorCode:    &nulStr,
		ErrorMessage: nil,
	})
	expect400("UpdateSMSStatus errorCode NUL", err)
	_, err = simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{
		DeviceID:     reg.Device.ID,
		SmsID:        sent.SmsIDs[0],
		Status:       "failed",
		ErrorMessage: &nulStr,
	})
	expect400("UpdateSMSStatus errorMessage NUL", err)

	// Memory store pagination overflow guard (no slice panic on math.MaxInt).
	pgSms, err := stores.Sms.ListByDevice(ctx, reg.Device.ID, simp.ListSmsOptions{Page: math.MaxInt, Limit: 50})
	if err != nil || len(pgSms.Data) != 0 || pgSms.Meta.Total != 1 {
		t.Fatalf("MemorySmsStore ListByDevice MaxInt page: %+v err=%v", pgSms, err)
	}
	pgNotif, err := stores.Webhooks.ListNotifications(ctx, simp.ListNotificationsOptions{Page: math.MaxInt, Limit: 50})
	if err != nil || len(pgNotif.Data) != 0 {
		t.Fatalf("MemoryWebhookStore ListNotifications MaxInt page: %+v err=%v", pgNotif, err)
	}
}

type failingUpdateSmsStore struct {
	simp.SmsStore
	failUpdate bool
	updateErr  error
}

func (f *failingUpdateSmsStore) Update(ctx context.Context, id string, patch simp.SmsUpdate) (*simp.Sms, error) {
	if f.failUpdate {
		return nil, f.updateErr
	}
	return f.SmsStore.Update(ctx, id, patch)
}

func TestTimestampBoundsAndLateSentAtErrorPropagation(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	transport := &mockSmsTransport{supportsMMS: true}

	reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "tok-ts"})
	if err != nil {
		t.Fatalf("RegisterDevice: %v", err)
	}
	devID := reg.Device.ID

	expect400Msg := func(name string, err error, wantMsg string) {
		t.Helper()
		var httpErr *simp.HttpError
		if !errors.As(err, &httpErr) || httpErr.Status != http.StatusBadRequest {
			t.Fatalf("%s: expected 400 Bad Request, got %v", name, err)
		}
		if httpErr.Message != wantMsg {
			t.Fatalf("%s: expected error %q, got %q", name, wantMsg, httpErr.Message)
		}
	}

	outOfRangeMillis := []int64{
		math.MinInt64,
		-300000000000000,
		-100000000000000,
		-62135596800001, // 0000-12-31T23:59:59.999Z
		253402300800000, // 10000-01-01T00:00:00.000Z
		999999999999999, // year 33658
		math.MaxInt64,
	}

	// 1. ReceiveSMS rejects out-of-range millis, ISO-8601, and time.Time values.
	for _, ms := range outOfRangeMillis {
		v := ms
		_, err := simp.ReceiveSMS(ctx, stores.Devices, stores.Sms, nil, simp.ReceiveSMSInput{
			DeviceID:           devID,
			Sender:             "+15551234567",
			Message:            "oob millis",
			ReceivedAtInMillis: &v,
		})
		expect400Msg("ReceiveSMS oob millis", err, "Invalid receivedAt")
	}

	for _, rawISO := range []string{
		"0000-01-01T00:00:00Z",
		"0001-01-01T00:00:00+02:00", // normalizes to year 0 in UTC
		"9999-12-31T23:59:59-02:00", // normalizes to year 10000 in UTC
		"not-a-timestamp",
	} {
		s := rawISO
		_, err := simp.ReceiveSMS(ctx, stores.Devices, stores.Sms, nil, simp.ReceiveSMSInput{
			DeviceID:   devID,
			Sender:     "+15551234567",
			Message:    "oob iso",
			ReceivedAt: &s,
		})
		expect400Msg("ReceiveSMS oob ISO "+rawISO, err, "Invalid receivedAt")
	}

	for _, tm := range []time.Time{
		time.Date(0, 1, 1, 0, 0, 0, 0, time.UTC),
		time.Date(-5, 6, 15, 0, 0, 0, 0, time.UTC),
		time.Date(10000, 1, 1, 0, 0, 0, 0, time.UTC),
	} {
		tv := tm
		_, err := simp.ReceiveSMS(ctx, stores.Devices, stores.Sms, nil, simp.ReceiveSMSInput{
			DeviceID:       devID,
			Sender:         "+15551234567",
			Message:        "oob time.Time",
			ReceivedAtTime: &tv,
		})
		expect400Msg("ReceiveSMS oob time.Time", err, "Invalid receivedAt")
	}

	// Valid boundary millis (min, Unix epoch 0, max) and ISO-8601 succeed and marshal to valid JSON.
	for _, ms := range []int64{-62135596800000, 0, 253402300799999} {
		v := ms
		rec, err := simp.ReceiveSMS(ctx, stores.Devices, stores.Sms, nil, simp.ReceiveSMSInput{
			DeviceID:           devID,
			Sender:             "+15551234567",
			Message:            "valid boundary",
			ReceivedAtInMillis: &v,
		})
		if err != nil {
			t.Fatalf("ReceiveSMS valid boundary %d failed: %v", ms, err)
		}
		if rec.ReceivedAt == nil || rec.ReceivedAt.UnixMilli() != ms {
			t.Fatalf("ReceiveSMS valid boundary %d mismatch: got %v", ms, rec.ReceivedAt)
		}
		if _, err := json.Marshal(rec); err != nil {
			t.Fatalf("json.Marshal valid boundary %d failed: %v", ms, err)
		}
	}

	// 2. UpdateSMSStatus rejects out-of-range millis upfront for all three timestamp fields.
	sentRes, err := simp.SendSMS(ctx, stores.Devices, stores.Sms, transport, nil, simp.SendSMSInput{
		DeviceID:   devID,
		Message:    "outbound ts check",
		Recipients: []string{"+15557654321"},
	})
	if err != nil {
		t.Fatalf("SendSMS: %v", err)
	}
	smsID := sentRes.SmsIDs[0]

	for _, ms := range outOfRangeMillis {
		v := ms
		_, err := simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{
			DeviceID:       devID,
			SmsID:          smsID,
			Status:         "sent",
			SentAtInMillis: &v,
		})
		expect400Msg("UpdateSMSStatus oob sentAtInMillis", err, "Invalid sentAtInMillis")

		_, err = simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{
			DeviceID:            devID,
			SmsID:               smsID,
			Status:              "delivered",
			DeliveredAtInMillis: &v,
		})
		expect400Msg("UpdateSMSStatus oob deliveredAtInMillis", err, "Invalid deliveredAtInMillis")

		_, err = simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{
			DeviceID:         devID,
			SmsID:            smsID,
			Status:           "failed",
			FailedAtInMillis: &v,
		})
		expect400Msg("UpdateSMSStatus oob failedAtInMillis", err, "Invalid failedAtInMillis")
	}

	// 3. Upfront validation on terminal SMS + late sentAt backfill error propagation.
	wrappedSms := &failingUpdateSmsStore{
		SmsStore:  stores.Sms,
		updateErr: errors.New("simulated db update error"),
	}
	delivMs := int64(2000)
	if _, err := simp.UpdateSMSStatus(ctx, wrappedSms, nil, simp.UpdateSMSStatusInput{
		DeviceID:            devID,
		SmsID:               smsID,
		Status:              "delivered",
		DeliveredAtInMillis: &delivMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus delivered: %v", err)
	}

	// Out-of-range late sentAtInMillis on already-delivered SMS must still fail upfront with 400.
	oobMs := int64(999999999999999)
	_, err = simp.UpdateSMSStatus(ctx, wrappedSms, nil, simp.UpdateSMSStatusInput{
		DeviceID:       devID,
		SmsID:          smsID,
		Status:         "sent",
		SentAtInMillis: &oobMs,
	})
	expect400Msg("UpdateSMSStatus late sent oob", err, "Invalid sentAtInMillis")

	// Valid late sentAtInMillis backfill MUST propagate smsStore.Update error!
	wrappedSms.failUpdate = true
	validSentMs := int64(1000)
	_, err = simp.UpdateSMSStatus(ctx, wrappedSms, nil, simp.UpdateSMSStatusInput{
		DeviceID:       devID,
		SmsID:          smsID,
		Status:         "sent",
		SentAtInMillis: &validSentMs,
	})
	if !errors.Is(err, wrappedSms.updateErr) {
		t.Fatalf("expected late sentAt backfill to propagate store error %v, got %v", wrappedSms.updateErr, err)
	}
}

type countingDeviceStore struct {
	simp.DeviceStore
	mu      sync.Mutex
	updates []simp.DeviceUpdate
}

func (c *countingDeviceStore) Update(ctx context.Context, id string, input simp.DeviceUpdate) (*simp.Device, error) {
	c.mu.Lock()
	c.updates = append(c.updates, input)
	c.mu.Unlock()
	return c.DeviceStore.Update(ctx, id, input)
}

func (c *countingDeviceStore) snapshot() []simp.DeviceUpdate {
	c.mu.Lock()
	defer c.mu.Unlock()
	out := make([]simp.DeviceUpdate, len(c.updates))
	copy(out, c.updates)
	return out
}

func TestSenderNeonR4OnEventTransitionsAndAtomicRevoke(t *testing.T) {
	ctx := context.Background()

	// 1. Verify Sender.UpdateSMSStatus OnEvent fires ONLY on real status transitions,
	//    even when Stores.Webhooks is nil.
	for _, withWebhooks := range []bool{false, true} {
		name := "without_webhooks"
		if withWebhooks {
			name = "with_webhooks"
		}
		t.Run(name, func(t *testing.T) {
			stores := simp.NewMemoryStores()
			if !withWebhooks {
				stores.Webhooks = nil
			}
			var mu sync.Mutex
			type evRecord struct {
				event  string
				smsID  string
				status string
			}
			var events []evRecord
			sender, err := simp.NewSender(simp.SenderConfig{
				Stores:       stores,
				ServerSecret: "test-secret",
				SmsTransport: &mockSmsTransport{supportsMMS: true},
				OnEvent: func(_ context.Context, event string, sms simp.Sms) error {
					mu.Lock()
					events = append(events, evRecord{event: event, smsID: sms.ID, status: sms.Status})
					mu.Unlock()
					return nil
				},
			})
			if err != nil {
				t.Fatalf("NewSender: %v", err)
			}
			reg, err := sender.RegisterDevice(ctx, simp.RegisterDeviceInput{FcmToken: "tok-events"})
			if err != nil {
				t.Fatalf("RegisterDevice: %v", err)
			}
			devID := reg.Device.ID

			// Message A: pending -> sent -> delivered, then repeated delivered, late sent (no backfill),
			// late sent (with sentAt), conflicting failed.
			resA, err := sender.SendSMS(ctx, simp.SendSMSInput{
				DeviceID:   devID,
				Message:    "msg-a",
				Recipients: []string{"+15550000001"},
			})
			if err != nil {
				t.Fatalf("SendSMS A: %v", err)
			}
			smsA := resA.SmsIDs[0]
			tSent := int64(1000)
			tDelivered := int64(2000)
			tFailed := int64(3000)

			if _, err := sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
				DeviceID:       devID,
				SmsID:          smsA,
				Status:         "sent",
				SentAtInMillis: &tSent,
			}); err != nil {
				t.Fatalf("UpdateSMSStatus A sent: %v", err)
			}
			if _, err := sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
				DeviceID:            devID,
				SmsID:               smsA,
				Status:              "delivered",
				DeliveredAtInMillis: &tDelivered,
			}); err != nil {
				t.Fatalf("UpdateSMSStatus A delivered: %v", err)
			}
			// No-op duplicate delivered, late sent (with & without sentAt), conflicting failed:
			for _, st := range []simp.UpdateSMSStatusInput{
				{DeviceID: devID, SmsID: smsA, Status: "delivered", DeliveredAtInMillis: &tDelivered},
				{DeviceID: devID, SmsID: smsA, Status: "sent"},
				{DeviceID: devID, SmsID: smsA, Status: "sent", SentAtInMillis: &tSent},
				{DeviceID: devID, SmsID: smsA, Status: "failed", FailedAtInMillis: &tFailed},
			} {
				if _, err := sender.UpdateSMSStatus(ctx, st); err != nil {
					t.Fatalf("UpdateSMSStatus A no-op %s: %v", st.Status, err)
				}
			}

			// Message B: pending -> delivered directly, then late sent WITH sentAt backfill (must backfill
			// sentAt in store without firing OnEvent!).
			resB, err := sender.SendSMS(ctx, simp.SendSMSInput{
				DeviceID:   devID,
				Message:    "msg-b",
				Recipients: []string{"+15550000002"},
			})
			if err != nil {
				t.Fatalf("SendSMS B: %v", err)
			}
			smsB := resB.SmsIDs[0]
			if _, err := sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
				DeviceID:            devID,
				SmsID:               smsB,
				Status:              "delivered",
				DeliveredAtInMillis: &tDelivered,
			}); err != nil {
				t.Fatalf("UpdateSMSStatus B delivered: %v", err)
			}
			if _, err := sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
				DeviceID:       devID,
				SmsID:          smsB,
				Status:         "sent",
				SentAtInMillis: &tSent,
			}); err != nil {
				t.Fatalf("UpdateSMSStatus B late sent backfill: %v", err)
			}
			gotB, err := sender.GetSMS(ctx, devID, smsB)
			if err != nil || gotB.SentAt == nil || gotB.SentAt.UnixMilli() != tSent || gotB.Status != "delivered" {
				t.Fatalf("expected B sentAt backfilled to %d while remaining delivered, got %+v err=%v", tSent, gotB, err)
			}

			// Message C: pending -> failed, then repeated failed, conflicting delivered, late sent backfill.
			resC, err := sender.SendSMS(ctx, simp.SendSMSInput{
				DeviceID:   devID,
				Message:    "msg-c",
				Recipients: []string{"+15550000003"},
			})
			if err != nil {
				t.Fatalf("SendSMS C: %v", err)
			}
			smsC := resC.SmsIDs[0]
			if _, err := sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
				DeviceID:         devID,
				SmsID:            smsC,
				Status:           "failed",
				FailedAtInMillis: &tFailed,
			}); err != nil {
				t.Fatalf("UpdateSMSStatus C failed: %v", err)
			}
			for _, st := range []simp.UpdateSMSStatusInput{
				{DeviceID: devID, SmsID: smsC, Status: "failed", FailedAtInMillis: &tFailed},
				{DeviceID: devID, SmsID: smsC, Status: "delivered", DeliveredAtInMillis: &tDelivered},
				{DeviceID: devID, SmsID: smsC, Status: "sent", SentAtInMillis: &tSent},
			} {
				if _, err := sender.UpdateSMSStatus(ctx, st); err != nil {
					t.Fatalf("UpdateSMSStatus C no-op %s: %v", st.Status, err)
				}
			}

			mu.Lock()
			got := append([]evRecord(nil), events...)
			mu.Unlock()
			want := []evRecord{
				{event: simp.WebhookEventMessageSent, smsID: smsA, status: "sent"},
				{event: simp.WebhookEventMessageDelivered, smsID: smsA, status: "delivered"},
				{event: simp.WebhookEventMessageDelivered, smsID: smsB, status: "delivered"},
				{event: simp.WebhookEventMessageFailed, smsID: smsC, status: "failed"},
			}
			if len(got) != len(want) {
				t.Fatalf("unexpected OnEvent count: got %+v, want %+v", got, want)
			}
			for i := range want {
				if got[i] != want[i] {
					t.Fatalf("OnEvent[%d]: got %+v, want %+v", i, got[i], want[i])
				}
			}
		})
	}

	// 2. Verify RevokeDeviceWithUpdate validates fields, executes exactly 1 DeviceStore.Update,
	//    and fires Sender.OnDeviceRevoked once (never OnDeviceUpdated).
	rawStores := simp.NewMemoryStores()
	counting := &countingDeviceStore{DeviceStore: rawStores.Devices}
	rawStores.Devices = counting

	sender, err := simp.NewSender(simp.SenderConfig{
		Stores:       rawStores,
		ServerSecret: "test-secret",
		SmsTransport: &mockSmsTransport{supportsMMS: true},
	})
	if err != nil {
		t.Fatalf("NewSender: %v", err)
	}
	var updatedCalls, revokedCalls atomic.Int32
	sender.OnDeviceUpdated = func(_ context.Context, _ simp.Device) { updatedCalls.Add(1) }
	sender.OnDeviceRevoked = func(_ context.Context, _ simp.Device) { revokedCalls.Add(1) }

	reg, err := sender.RegisterDevice(ctx, simp.RegisterDeviceInput{FcmToken: "tok-revoke"})
	if err != nil {
		t.Fatalf("RegisterDevice: %v", err)
	}

	// Invalid inputs rejected before hitting DeviceStore.Update or firing callbacks.
	if _, err := sender.RevokeDeviceWithUpdate(ctx, reg.Device.ID, simp.UpdateDeviceInput{
		Brand: simp.Some("bad\x00brand"),
	}); err == nil {
		t.Fatal("expected 400 for NUL byte in brand on RevokeDeviceWithUpdate")
	}
	if _, err := sender.RevokeDeviceWithUpdate(ctx, reg.Device.ID, simp.UpdateDeviceInput{
		AppVersionCode: simp.Some(math.MaxInt32 + 1),
	}); err == nil {
		t.Fatal("expected 400 for int4 overflow in appVersionCode on RevokeDeviceWithUpdate")
	}
	if len(counting.snapshot()) != 0 || revokedCalls.Load() != 0 {
		t.Fatalf("invalid RevokeDeviceWithUpdate must not call Update or OnDeviceRevoked: updates=%d revoked=%d",
			len(counting.snapshot()), revokedCalls.Load())
	}

	f := false
	revoked, err := sender.RevokeDeviceWithUpdate(ctx, reg.Device.ID, simp.UpdateDeviceInput{
		Enabled: &f,
		Brand:   simp.Some("UpdatedBrand"),
	})
	if err != nil {
		t.Fatalf("RevokeDeviceWithUpdate: %v", err)
	}
	if revoked.Enabled || revoked.ApiKeyHash != nil || revoked.Brand == nil || *revoked.Brand != "UpdatedBrand" {
		t.Fatalf("unexpected revoked device state: %+v", revoked)
	}
	updates := counting.snapshot()
	if len(updates) != 1 {
		t.Fatalf("expected exactly 1 DeviceStore.Update call, got %d", len(updates))
	}
	if updates[0].Enabled == nil || *updates[0].Enabled || !updates[0].ClearApiKeyHash || !updates[0].Brand.Set || updates[0].Brand.Value != "UpdatedBrand" {
		t.Fatalf("unexpected atomic DeviceUpdate payload: %+v", updates[0])
	}
	if updatedCalls.Load() != 0 || revokedCalls.Load() != 1 {
		t.Fatalf("expected OnDeviceUpdated=0 OnDeviceRevoked=1, got updated=%d revoked=%d", updatedCalls.Load(), revokedCalls.Load())
	}
}

func TestWebhookRedirectBlocked(t *testing.T) {
	ctx := context.Background()

	for _, status := range []int{http.StatusMovedPermanently, http.StatusFound, http.StatusSeeOther, http.StatusTemporaryRedirect, http.StatusPermanentRedirect} {
		var landingHits atomic.Int32
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == "/landing" {
				landingHits.Add(1)
				w.WriteHeader(http.StatusOK)
				return
			}
			w.Header().Set("Location", "/landing")
			w.WriteHeader(status)
		}))

		stores := simp.NewMemoryStores()
		sub, err := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
			Events:        []string{simp.WebhookEventMessageReceived},
			DeliveryURL:   srv.URL + "/hook",
			SigningSecret: "redirect-secret",
		})
		if err != nil {
			srv.Close()
			t.Fatalf("CreateWebhook: %v", err)
		}
		if err := simp.EnqueueWebhook(ctx, stores.Webhooks, simp.WebhookEventMessageReceived, simp.NewUUID()); err != nil {
			srv.Close()
			t.Fatalf("EnqueueWebhook: %v", err)
		}

		// Supply a custom http.Client whose CheckRedirect would otherwise follow redirects.
		calledCustomCheck := false
		customClient := &http.Client{
			Timeout: 5 * time.Second,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				calledCustomCheck = true
				return nil
			},
		}
		processed, err := simp.DeliverDueWebhooks(ctx, stores.Webhooks, customClient)
		srv.Close()
		if err != nil {
			t.Fatalf("status %d DeliverDueWebhooks: %v", status, err)
		}
		if processed != 1 {
			t.Fatalf("status %d expected processed=1, got %d", status, processed)
		}
		if landingHits.Load() != 0 {
			t.Fatalf("status %d redirect must NOT be followed, got %d hits on /landing", status, landingHits.Load())
		}
		if calledCustomCheck {
			t.Fatalf("status %d custom CheckRedirect must be overridden with ErrUseLastResponse", status)
		}
		if customClient.CheckRedirect == nil {
			t.Fatalf("status %d customClient must not be mutated", status)
		}

		page, err := simp.ListNotifications(ctx, stores.Webhooks, simp.ListNotificationsOptions{WebhookSubscriptionID: sub.ID})
		if err != nil || len(page.Data) != 1 {
			t.Fatalf("status %d ListNotifications: %+v err=%v", status, page, err)
		}
		n := page.Data[0]
		if n.DeliveredAt != nil {
			t.Fatalf("status %d must NOT mark DeliveredAt on redirect", status)
		}
		if n.DeliveryAttemptCount != 1 || n.NextDeliveryAttemptAt == nil {
			t.Fatalf("status %d expected attempt=1 and scheduled backoff, got %+v", status, n)
		}
		gotSub, _ := simp.GetWebhook(ctx, stores.Webhooks, sub.ID)
		if gotSub.DeliveryFailureCount != 1 || gotSub.SuccessfulDeliveryCount != 0 {
			t.Fatalf("status %d expected failure=1 success=0, got %+v", status, gotSub)
		}
	}
}

func TestWebhookAndDeviceValidationRejectsEmptyAndWhitespace(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()

	expect400 := func(label string, err error) {
		t.Helper()
		var httpErr *simp.HttpError
		if !errors.As(err, &httpErr) || httpErr.Status != http.StatusBadRequest {
			t.Fatalf("%s: expected 400 BadRequest, got %v", label, err)
		}
	}

	// CreateWebhook rejections
	_, err := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		Events: []string{"message.received"}, DeliveryURL: "   ", SigningSecret: "sec",
	})
	expect400("CreateWebhook whitespace deliveryUrl", err)
	_, err = simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		Events: []string{"message.received"}, DeliveryURL: "https://example.com/a\r\nb", SigningSecret: "sec",
	})
	expect400("CreateWebhook CRLF deliveryUrl", err)
	_, err = simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		Events: []string{"message.received"}, DeliveryURL: "https://example.com/hook", SigningSecret: "   ",
	})
	expect400("CreateWebhook whitespace signingSecret", err)
	_, err = simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		Events: []string{"message.received", "  "}, DeliveryURL: "https://example.com/hook", SigningSecret: "sec",
	})
	expect400("CreateWebhook whitespace event", err)

	sub, err := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		Events: []string{"message.received"}, DeliveryURL: "https://example.com/hook", SigningSecret: "sec",
	})
	if err != nil {
		t.Fatalf("CreateWebhook valid: %v", err)
	}

	// UpdateWebhook rejections
	empty := ""
	spaces := "   "
	crlfURL := "https://example.com/hook\nX-Inject: 1"
	_, err = simp.UpdateWebhook(ctx, stores.Webhooks, sub.ID, simp.WebhookSubscriptionUpdate{DeliveryURL: &empty})
	expect400("UpdateWebhook empty deliveryUrl", err)
	_, err = simp.UpdateWebhook(ctx, stores.Webhooks, sub.ID, simp.WebhookSubscriptionUpdate{DeliveryURL: &spaces})
	expect400("UpdateWebhook whitespace deliveryUrl", err)
	_, err = simp.UpdateWebhook(ctx, stores.Webhooks, sub.ID, simp.WebhookSubscriptionUpdate{DeliveryURL: &crlfURL})
	expect400("UpdateWebhook CRLF deliveryUrl", err)
	_, err = simp.UpdateWebhook(ctx, stores.Webhooks, sub.ID, simp.WebhookSubscriptionUpdate{SigningSecret: &empty})
	expect400("UpdateWebhook empty signingSecret", err)
	_, err = simp.UpdateWebhook(ctx, stores.Webhooks, sub.ID, simp.WebhookSubscriptionUpdate{SigningSecret: &spaces})
	expect400("UpdateWebhook whitespace signingSecret", err)
	_, err = simp.UpdateWebhook(ctx, stores.Webhooks, sub.ID, simp.WebhookSubscriptionUpdate{Events: []string{}})
	expect400("UpdateWebhook empty events slice", err)
	_, err = simp.UpdateWebhook(ctx, stores.Webhooks, sub.ID, simp.WebhookSubscriptionUpdate{Events: []string{"message.received", ""}})
	expect400("UpdateWebhook blank event item", err)

	// Device RegisterDevice & UpdateDevice FcmToken validation + null clearing
	_, err = simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "   "})
	expect400("RegisterDevice whitespace fcmToken", err)

	reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "tok-valid"})
	if err != nil {
		t.Fatalf("RegisterDevice: %v", err)
	}
	_, err = simp.UpdateDevice(ctx, stores.Devices, reg.Device.ID, simp.UpdateDeviceInput{FcmToken: simp.Some("")})
	expect400("UpdateDevice empty fcmToken", err)
	_, err = simp.UpdateDevice(ctx, stores.Devices, reg.Device.ID, simp.UpdateDeviceInput{FcmToken: simp.Some("   ")})
	expect400("UpdateDevice whitespace fcmToken", err)

	cleared, err := simp.UpdateDevice(ctx, stores.Devices, reg.Device.ID, simp.UpdateDeviceInput{FcmToken: simp.Null[string]()})
	if err != nil {
		t.Fatalf("UpdateDevice null fcmToken: %v", err)
	}
	if cleared.FcmToken != nil {
		t.Fatalf("expected FcmToken to be cleared to nil, got %v", *cleared.FcmToken)
	}
}

func TestMemoryDeviceStoreAtomicReenableGuard(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()

	// Direct store guard against re-enabling revoked device.
	reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "tok-atomic"})
	if err != nil {
		t.Fatalf("RegisterDevice: %v", err)
	}
	if _, err := simp.RevokeDevice(ctx, stores.Devices, reg.Device.ID); err != nil {
		t.Fatalf("RevokeDevice: %v", err)
	}
	tr := true
	_, err = stores.Devices.Update(ctx, reg.Device.ID, simp.DeviceUpdate{Enabled: &tr})
	var httpErr *simp.HttpError
	if !errors.As(err, &httpErr) || httpErr.Status != http.StatusConflict {
		t.Fatalf("expected 409 Conflict from MemoryDeviceStore.Update on revoked device, got %v", err)
	}

	// Concurrent revoke vs re-enable must never leave Enabled==true with ApiKeyHash==nil.
	for i := 0; i < 20; i++ {
		r, rErr := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "tok-race"})
		if rErr != nil {
			t.Fatalf("RegisterDevice %d: %v", i, rErr)
		}
		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			_, _ = simp.RevokeDevice(ctx, stores.Devices, r.Device.ID)
		}()
		go func() {
			defer wg.Done()
			_, _ = simp.UpdateDevice(ctx, stores.Devices, r.Device.ID, simp.UpdateDeviceInput{Enabled: &tr})
		}()
		wg.Wait()

		final, gErr := stores.Devices.GetByID(ctx, r.Device.ID)
		if gErr != nil || final == nil {
			t.Fatalf("GetByID %d: %+v err=%v", i, final, gErr)
		}
		if final.Enabled && (final.ApiKeyHash == nil || *final.ApiKeyHash == "") {
			t.Fatalf("iter %d: invariant violated: enabled=true with nil apiKeyHash", i)
		}
	}
}

type nonAtomicSmsStore struct {
	simp.SmsStore
}

type lookupCountingDeviceStore struct {
	simp.DeviceStore
	lookups atomic.Int32
}

func (l *lookupCountingDeviceStore) GetByApiKeyHash(ctx context.Context, hash string) (*simp.Device, error) {
	l.lookups.Add(1)
	return l.DeviceStore.GetByApiKeyHash(ctx, hash)
}

func TestSmsBatchSpecLifecycleGetMessagesTypeAuthBoundsSmilFcmPoolAndWebhooks(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()

	// 1. ResolveDeviceByApiKey rejects empty/whitespace and >256B keys before hashing/DB lookup.
	cd := &lookupCountingDeviceStore{DeviceStore: stores.Devices}
	for _, badKey := range []string{"", "   ", "\t\r\n", strings.Repeat("a", 257), strings.Repeat(" ", 600) + "sk_x"} {
		id, ok, err := simp.ResolveDeviceByApiKey(ctx, cd, badKey)
		if err != nil || ok || id != "" {
			t.Fatalf("ResolveDeviceByApiKey(%d bytes) expected ('', false, nil), got (%q, %v, %v)", len(badKey), id, ok, err)
		}
	}
	if got := cd.lookups.Load(); got != 0 {
		t.Fatalf("expected 0 DB lookups for invalid-length/blank API keys, got %d", got)
	}

	// 2. IsAttachmentMetadata rejects application/smil in both struct and map forms.
	if simp.IsAttachmentMetadata(simp.MmsAttachment{ID: simp.NewUUID(), ContentType: "application/smil", Size: 10}) {
		t.Fatal("IsAttachmentMetadata accepted MmsAttachment with application/smil")
	}
	if simp.IsAttachmentMetadata(map[string]any{
		"id": simp.NewUUID(), "contentType": "application/smil", "name": nil, "size": 10,
	}) {
		t.Fatal("IsAttachmentMetadata accepted map with application/smil")
	}

	// 3. FcmClient.SendEach bounds concurrent HTTP dispatches to <= 32 goroutines.
	priv, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatalf("rsa.GenerateKey: %v", err)
	}
	pkcs8, _ := x509.MarshalPKCS8PrivateKey(priv)
	pemBytes := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: pkcs8})

	var activeReqs, peakReqs atomic.Int32
	fcmSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/token" {
			_ = json.NewEncoder(w).Encode(map[string]any{"access_token": "tok", "expires_in": 3600})
			return
		}
		cur := activeReqs.Add(1)
		for {
			prev := peakReqs.Load()
			if cur <= prev || peakReqs.CompareAndSwap(prev, cur) {
				break
			}
		}
		time.Sleep(8 * time.Millisecond)
		activeReqs.Add(-1)
		_ = json.NewEncoder(w).Encode(map[string]any{"name": "projects/p/messages/1"})
	}))
	defer fcmSrv.Close()

	fcmCli, err := simp.NewFcmClient(simp.FcmConfig{
		ProjectID:   "p",
		ClientEmail: "sa@p.iam.gserviceaccount.com",
		PrivateKey:  string(pemBytes),
		TokenURI:    fcmSrv.URL + "/token",
		Endpoint:    fcmSrv.URL + "/send",
		HTTPClient:  fcmSrv.Client(),
	})
	if err != nil {
		t.Fatalf("NewFcmClient: %v", err)
	}
	msgs := make([]simp.FcmMessage, 96)
	for i := range msgs {
		msgs[i] = simp.WakeMessage(fmt.Sprintf("tok-%d", i))
	}
	fcmRes, err := fcmCli.SendEach(ctx, msgs, "")
	if err != nil || fcmRes.SuccessCount != 96 {
		t.Fatalf("FcmClient.SendEach(96): %+v err=%v", fcmRes, err)
	}
	if peak := peakReqs.Load(); peak > 32 || peak < 2 {
		t.Fatalf("expected peak concurrent FCM HTTP requests in [2..32], got %d", peak)
	}

	// 4. CreateWebhook & UpdateWebhook require http:// or https:// with non-empty host;
	//    ClaimDueNotifications atomically leases once; UpdateNotification ignores settled rows.
	for _, badURL := range []string{"ftp://example.com/hook", "javascript:alert(1)", "/relative/path", "http:///missing-host", "https://:8443/nohost"} {
		if _, wErr := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
			Events: []string{simp.WebhookEventMessageSent}, DeliveryURL: badURL, SigningSecret: "sec",
		}); wErr == nil {
			t.Fatalf("CreateWebhook unexpectedly accepted %q", badURL)
		}
	}
	validSub, err := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		Events: []string{simp.WebhookEventMessageSent}, DeliveryURL: "https://example.com/hook", SigningSecret: "sec",
	})
	if err != nil {
		t.Fatalf("CreateWebhook valid: %v", err)
	}
	badPatchURL := "ftp://evil.example/hook"
	if _, wErr := simp.UpdateWebhook(ctx, stores.Webhooks, validSub.ID, simp.WebhookSubscriptionUpdate{DeliveryURL: &badPatchURL}); wErr == nil {
		t.Fatal("UpdateWebhook unexpectedly accepted ftp:// URL")
	}

	for i := 0; i < 12; i++ {
		if err := simp.EnqueueWebhook(ctx, stores.Webhooks, simp.WebhookEventMessageSent, simp.NewUUID()); err != nil {
			t.Fatalf("EnqueueWebhook %d: %v", i, err)
		}
	}
	memWh := stores.Webhooks.(*simp.MemoryWebhookStore)
	var claimMu sync.Mutex
	claimedIDs := make(map[string]int)
	var claimWG sync.WaitGroup
	now := time.Now().UTC().Add(time.Second)
	for w := 0; w < 6; w++ {
		claimWG.Add(1)
		go func() {
			defer claimWG.Done()
			claimed, cErr := memWh.ClaimDueNotifications(ctx, now, 4, now.Add(time.Minute))
			if cErr != nil {
				t.Errorf("ClaimDueNotifications: %v", cErr)
				return
			}
			claimMu.Lock()
			for _, n := range claimed {
				claimedIDs[n.ID]++
			}
			claimMu.Unlock()
		}()
	}
	claimWG.Wait()
	if len(claimedIDs) != 12 {
		t.Fatalf("expected all 12 notifications claimed, got %d", len(claimedIDs))
	}
	for id, cnt := range claimedIDs {
		if cnt != 1 {
			t.Fatalf("notification %s claimed %d times (expected 1)", id, cnt)
		}
	}

	// Terminal guard on UpdateNotification: once delivered_at is set, subsequent updates cannot overwrite it.
	var sampleNotifID string
	for id := range claimedIDs {
		sampleNotifID = id
		break
	}
	delivTime := time.UnixMilli(1700000000000).UTC()
	one := 1
	if err := memWh.UpdateNotification(ctx, sampleNotifID, simp.WebhookNotificationUpdate{
		DeliveredAt:           simp.Some(delivTime),
		NextDeliveryAttemptAt: simp.Null[time.Time](),
		DeliveryAttemptCount:  &one,
	}); err != nil {
		t.Fatalf("UpdateNotification delivered: %v", err)
	}
	six := 6
	laterTime := delivTime.Add(time.Hour)
	_ = memWh.UpdateNotification(ctx, sampleNotifID, simp.WebhookNotificationUpdate{
		DeliveryAttemptAbortedAt: simp.Some(laterTime),
		NextDeliveryAttemptAt:    simp.Some(laterTime),
		DeliveryAttemptCount:     &six,
	})
	notifsPage, _ := simp.ListNotifications(ctx, stores.Webhooks, simp.ListNotificationsOptions{WebhookSubscriptionID: validSub.ID})
	for _, n := range notifsPage.Data {
		if n.ID == sampleNotifID {
			if n.DeliveredAt == nil || !n.DeliveredAt.Equal(delivTime) || n.DeliveryAttemptAbortedAt != nil || n.DeliveryAttemptCount != 1 {
				t.Fatalf("settled notification was overwritten: %+v", n)
			}
		}
	}

	// 5. SmsBatch spec lifecycle (pending -> completed/failed; MMS settles on sent) + GetMessages type validation.
	reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "tok-batch-spec"})
	if err != nil {
		t.Fatalf("RegisterDevice: %v", err)
	}
	devID := reg.Device.ID

	if _, err := simp.GetMessages(ctx, stores.Sms, devID, simp.ListSmsOptions{Type: "invalid-type"}); err == nil {
		t.Fatal("GetMessages accepted invalid Type")
	}

	// Invalid status string on UpdateSMSStatus rejected with 400.
	partialTransport := &mockSmsTransport{supportsMMS: true, failIdx: map[int]bool{1: true}}
	partialRes, err := simp.SendSMS(ctx, stores.Devices, stores.Sms, partialTransport, nil, simp.SendSMSInput{
		DeviceID:   devID,
		Message:    "partial batch",
		Recipients: []string{"+15550000001", "+15550000002"},
	})
	if err != nil {
		t.Fatalf("SendSMS partial: %v", err)
	}
	if _, err := simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{
		DeviceID: devID, SmsID: partialRes.SmsIDs[0], Status: "bogus_status",
	}); err == nil {
		t.Fatal("UpdateSMSStatus accepted arbitrary bogus_status")
	}
	bPartial, err := simp.GetSmsBatch(ctx, stores.Sms, devID, partialRes.SmsBatchID)
	if err != nil || bPartial.Batch.Status != "pending" || bPartial.Batch.FailureCount != 1 || bPartial.Batch.CompletedAt != nil {
		t.Fatalf("expected pending batch with FailureCount=1 after partial dispatch, got %+v err=%v", bPartial, err)
	}
	// SMS "sent" alone does NOT settle an SMS batch; "delivered" settles it alongside the failed sibling -> completed (1 success, 1 failure).
	if _, err := simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{
		DeviceID: devID, SmsID: partialRes.SmsIDs[0], Status: "sent",
	}); err != nil {
		t.Fatalf("UpdateSMSStatus sent: %v", err)
	}
	bAfterSent, _ := simp.GetSmsBatch(ctx, stores.Sms, devID, partialRes.SmsBatchID)
	if bAfterSent.Batch.Status != "pending" {
		t.Fatalf("SMS batch settled prematurely on 'sent': %+v", bAfterSent.Batch)
	}
	if _, err := simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{
		DeviceID: devID, SmsID: partialRes.SmsIDs[0], Status: "delivered",
	}); err != nil {
		t.Fatalf("UpdateSMSStatus delivered: %v", err)
	}
	bAfterDeliv, _ := simp.GetSmsBatch(ctx, stores.Sms, devID, partialRes.SmsBatchID)
	if bAfterDeliv.Batch.Status != "completed" || bAfterDeliv.Batch.SuccessCount != 1 || bAfterDeliv.Batch.FailureCount != 1 || bAfterDeliv.Batch.CompletedAt == nil {
		t.Fatalf("unexpected settled SMS batch after partial failure + delivery: %+v", bAfterDeliv.Batch)
	}

	// MMS batch settles on "sent" (spec/data-model.md:157).
	mmsTransport := &mockSmsTransport{supportsMMS: true}
	mmsRes, err := simp.SendSMS(ctx, stores.Devices, stores.Sms, mmsTransport, nil, simp.SendSMSInput{
		DeviceID:   devID,
		Recipients: []string{"+15550000010", "+15550000011"},
		Attachments: []simp.MmsAttachmentInput{{
			ContentType: "image/png",
			Data:        base64.StdEncoding.EncodeToString([]byte{0x89, 0x50, 0x4e, 0x47}),
		}},
	})
	if err != nil {
		t.Fatalf("SendSMS MMS: %v", err)
	}
	bMmsInit, _ := simp.GetSmsBatch(ctx, stores.Sms, devID, mmsRes.SmsBatchID)
	if bMmsInit.Batch.Status != "pending" {
		t.Fatalf("MMS batch must start pending after dispatch, got %s", bMmsInit.Batch.Status)
	}
	_, _ = simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{DeviceID: devID, SmsID: mmsRes.SmsIDs[0], Status: "sent"})
	bMmsHalf, _ := simp.GetSmsBatch(ctx, stores.Sms, devID, mmsRes.SmsBatchID)
	if bMmsHalf.Batch.Status != "pending" || bMmsHalf.Batch.SuccessCount != 1 {
		t.Fatalf("MMS batch after 1/2 sent: %+v", bMmsHalf.Batch)
	}
	_, _ = simp.UpdateSMSStatus(ctx, stores.Sms, nil, simp.UpdateSMSStatusInput{DeviceID: devID, SmsID: mmsRes.SmsIDs[1], Status: "sent"})
	bMmsDone, _ := simp.GetSmsBatch(ctx, stores.Sms, devID, mmsRes.SmsBatchID)
	if bMmsDone.Batch.Status != "completed" || bMmsDone.Batch.SuccessCount != 2 || bMmsDone.Batch.FailureCount != 0 || bMmsDone.Batch.CompletedAt == nil {
		t.Fatalf("MMS batch after 2/2 sent must be completed: %+v", bMmsDone.Batch)
	}
}

func TestConcurrentUpdateSMSStatus200TrialsMemoryAndFallback(t *testing.T) {
	ctx := context.Background()

	for _, useFallback := range []bool{false, true} {
		modeName := "memory_atomic"
		if useFallback {
			modeName = "fallback_per_device_mutex"
		}
		t.Run(modeName, func(t *testing.T) {
			stores := simp.NewMemoryStores()
			if useFallback {
				stores.Sms = &nonAtomicSmsStore{SmsStore: stores.Sms}
			}
			_, err := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
				Events: []string{
					simp.WebhookEventMessageSent,
					simp.WebhookEventMessageDelivered,
					simp.WebhookEventMessageFailed,
				},
				DeliveryURL:   "https://example.com/race-hook",
				SigningSecret: "race-secret",
			})
			if err != nil {
				t.Fatalf("CreateWebhook: %v", err)
			}

			var onEventMu sync.Mutex
			onEventCounts := make(map[string]int)
			sender, err := simp.NewSender(simp.SenderConfig{
				Stores:       stores,
				ServerSecret: "race-sec",
				SmsTransport: &mockSmsTransport{supportsMMS: true},
				OnEvent: func(_ context.Context, _ string, sms simp.Sms) error {
					onEventMu.Lock()
					onEventCounts[sms.ID]++
					onEventMu.Unlock()
					return nil
				},
			})
			if err != nil {
				t.Fatalf("NewSender: %v", err)
			}
			reg, err := sender.RegisterDevice(ctx, simp.RegisterDeviceInput{FcmToken: "race-tok"})
			if err != nil {
				t.Fatalf("RegisterDevice: %v", err)
			}
			devID := reg.Device.ID

			const trials = 200
			tSent := int64(1700000001000)
			tDeliv := int64(1700000002000)
			tFail := int64(1700000003000)
			errCode := "E_RACE"
			errMsg := "carrier error"

			// Pair 1: 200 trials of concurrent delivered + sent.
			regressionsDS := 0
			for i := 0; i < trials; i++ {
				res, sErr := sender.SendSMS(ctx, simp.SendSMSInput{
					DeviceID: devID, Message: "ds", Recipients: []string{"+15551000001"},
				})
				if sErr != nil {
					t.Fatalf("SendSMS ds %d: %v", i, sErr)
				}
				smsID := res.SmsIDs[0]
				start := make(chan struct{})
				var wg sync.WaitGroup
				wg.Add(2)
				go func() {
					defer wg.Done()
					<-start
					_, _ = sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
						DeviceID: devID, SmsID: smsID, Status: "delivered", DeliveredAtInMillis: &tDeliv,
					})
				}()
				go func() {
					defer wg.Done()
					<-start
					_, _ = sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
						DeviceID: devID, SmsID: smsID, Status: "sent", SentAtInMillis: &tSent,
					})
				}()
				close(start)
				wg.Wait()

				got, gErr := sender.GetSMS(ctx, devID, smsID)
				if gErr != nil {
					t.Fatalf("GetSMS ds %d: %v", i, gErr)
				}
				if got.Status != "delivered" || got.SentAt == nil || got.DeliveredAt == nil || got.FailedAt != nil {
					regressionsDS++
				}
			}
			if regressionsDS != 0 {
				t.Fatalf("delivered+sent had %d/%d regressions", regressionsDS, trials)
			}

			// Pair 2: 200 trials of concurrent delivered + failed -> 0 regressions, 0 dual timestamps, single webhook!
			regressionsDF := 0
			dualTimestampsDF := 0
			badWebhooksDF := 0
			for i := 0; i < trials; i++ {
				res, sErr := sender.SendSMS(ctx, simp.SendSMSInput{
					DeviceID: devID, Message: "df", Recipients: []string{"+15551000002"},
				})
				if sErr != nil {
					t.Fatalf("SendSMS df %d: %v", i, sErr)
				}
				smsID := res.SmsIDs[0]
				start := make(chan struct{})
				var wg sync.WaitGroup
				wg.Add(2)
				go func() {
					defer wg.Done()
					<-start
					_, _ = sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
						DeviceID: devID, SmsID: smsID, Status: "delivered", DeliveredAtInMillis: &tDeliv,
					})
				}()
				go func() {
					defer wg.Done()
					<-start
					_, _ = sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
						DeviceID: devID, SmsID: smsID, Status: "failed", FailedAtInMillis: &tFail,
						ErrorCode: &errCode, ErrorMessage: &errMsg,
					})
				}()
				close(start)
				wg.Wait()

				got, _ := sender.GetSMS(ctx, devID, smsID)
				if got.Status != "delivered" && got.Status != "failed" {
					regressionsDF++
				}
				if (got.DeliveredAt != nil && got.FailedAt != nil) ||
					(got.Status == "delivered" && (got.DeliveredAt == nil || got.ErrorCode != nil || got.ErrorMessage != nil)) ||
					(got.Status == "failed" && got.FailedAt == nil) {
					dualTimestampsDF++
				}
				onEventMu.Lock()
				evCnt := onEventCounts[smsID]
				onEventMu.Unlock()
				if evCnt != 1 {
					badWebhooksDF++
				}
			}
			if regressionsDF != 0 || dualTimestampsDF != 0 || badWebhooksDF != 0 {
				t.Fatalf("delivered+failed failures: regressions=%d/200 dualTimestamps=%d/200 multiOnEvent=%d/200",
					regressionsDF, dualTimestampsDF, badWebhooksDF)
			}

			// Pair 3: 200 trials of concurrent sent + sent -> strictly 1 message.sent webhook & 1 OnEvent!
			dupSent := 0
			var sentSmsIDs []string
			for i := 0; i < trials; i++ {
				res, sErr := sender.SendSMS(ctx, simp.SendSMSInput{
					DeviceID: devID, Message: "ss", Recipients: []string{"+15551000003"},
				})
				if sErr != nil {
					t.Fatalf("SendSMS ss %d: %v", i, sErr)
				}
				smsID := res.SmsIDs[0]
				sentSmsIDs = append(sentSmsIDs, smsID)
				start := make(chan struct{})
				var wg sync.WaitGroup
				wg.Add(2)
				for g := 0; g < 2; g++ {
					tVal := tSent + int64(g*1000)
					go func(ms int64) {
						defer wg.Done()
						<-start
						_, _ = sender.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
							DeviceID: devID, SmsID: smsID, Status: "sent", SentAtInMillis: &ms,
						})
					}(tVal)
				}
				close(start)
				wg.Wait()

				onEventMu.Lock()
				evCnt := onEventCounts[smsID]
				onEventMu.Unlock()
				if evCnt != 1 {
					dupSent++
				}
			}
			if dupSent != 0 {
				t.Fatalf("sent+sent emitted duplicate OnEvent in %d/%d trials", dupSent, trials)
			}

			// Verify persisted WebhookNotification count per SMS ID in WebhookStore is also strictly 1 for DF and SS!
			notifCounts := make(map[string]int)
			for pageNum := 1; ; pageNum++ {
				p, lErr := sender.ListNotifications(ctx, simp.ListNotificationsOptions{Page: pageNum, Limit: 200})
				if lErr != nil {
					t.Fatalf("ListNotifications: %v", lErr)
				}
				for _, n := range p.Data {
					if n.SmsID != nil {
						notifCounts[*n.SmsID]++
					}
				}
				if pageNum >= p.Meta.TotalPages || len(p.Data) == 0 {
					break
				}
			}
			for _, id := range sentSmsIDs {
				if notifCounts[id] != 1 {
					t.Fatalf("sms %s expected exactly 1 persisted message.sent webhook notification, got %d", id, notifCounts[id])
				}
			}
		})
	}
}

func TestWebhookBoundedConcurrencyNoHeadOfLineStallAndSlowBody200(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()

	releaseHanging := make(chan struct{})
	hangSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-releaseHanging:
		case <-r.Context().Done():
		}
	}))
	defer hangSrv.Close()

	healthyReceived := make(chan struct{}, 1)
	healthySrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		if f, ok := w.(http.Flusher); ok {
			f.Flush()
		}
		select {
		case healthyReceived <- struct{}{}:
		default:
		}
		// Stall response body after 200 OK headers; must still count as delivered quickly!
		select {
		case <-releaseHanging:
		case <-r.Context().Done():
		}
	}))
	defer healthySrv.Close()
	defer close(releaseHanging)

	subHang, err := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		Events:        []string{simp.WebhookEventMessageReceived},
		DeliveryURL:   hangSrv.URL,
		SigningSecret: "hang-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook hang: %v", err)
	}
	subHealthy, err := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
		Events:        []string{simp.WebhookEventMessageReceived},
		DeliveryURL:   healthySrv.URL,
		SigningSecret: "healthy-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook healthy: %v", err)
	}

	now := time.Now().UTC().Add(-time.Second)
	for i := 0; i < 12; i++ {
		if _, err := stores.Webhooks.CreateNotification(ctx, simp.NewWebhookNotification{
			WebhookSubscriptionID: subHang.ID,
			Event:                 simp.WebhookEventMessageReceived,
			Payload:               map[string]any{"seq": i},
			NextDeliveryAttemptAt: &now,
		}); err != nil {
			t.Fatalf("CreateNotification hang %d: %v", i, err)
		}
	}
	healthyNotif, err := stores.Webhooks.CreateNotification(ctx, simp.NewWebhookNotification{
		WebhookSubscriptionID: subHealthy.ID,
		Event:                 simp.WebhookEventMessageReceived,
		Payload:               map[string]any{"healthy": true},
		NextDeliveryAttemptAt: &now,
	})
	if err != nil {
		t.Fatalf("CreateNotification healthy: %v", err)
	}

	doneCh := make(chan error, 1)
	start := time.Now()
	go func() {
		_, dErr := simp.DeliverDueWebhooks(ctx, stores.Webhooks, &http.Client{Timeout: 2 * time.Second})
		doneCh <- dErr
	}()

	select {
	case <-healthyReceived:
		if elapsed := time.Since(start); elapsed > 1200*time.Millisecond {
			t.Fatalf("healthy subscriber was stalled behind hanging subscribers (%v)", elapsed)
		}
	case <-time.After(1500 * time.Millisecond):
		t.Fatalf("timed out waiting for healthy subscriber while 6 hanging deliveries were in flight")
	}

	if dErr := <-doneCh; dErr != nil {
		t.Fatalf("DeliverDueWebhooks: %v", dErr)
	}
	listed, err := stores.Webhooks.ListNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: subHealthy.ID,
		Page:                  1,
		Limit:                 10,
	})
	if err != nil || len(listed.Data) != 1 || listed.Data[0].ID != healthyNotif.ID || listed.Data[0].DeliveredAt == nil {
		t.Fatalf("expected healthy 200-with-stalled-body notification to be marked delivered, got %+v (err=%v)", listed.Data, err)
	}
}

type listOnlyWebhookStore struct {
	inner simp.WebhookStore
}

func (l *listOnlyWebhookStore) CreateSubscription(ctx context.Context, input simp.NewWebhookSubscription) (*simp.WebhookSubscription, error) {
	return l.inner.CreateSubscription(ctx, input)
}
func (l *listOnlyWebhookStore) GetSubscription(ctx context.Context, id string) (*simp.WebhookSubscription, error) {
	return l.inner.GetSubscription(ctx, id)
}
func (l *listOnlyWebhookStore) ListSubscriptions(ctx context.Context) ([]simp.WebhookSubscription, error) {
	return l.inner.ListSubscriptions(ctx)
}
func (l *listOnlyWebhookStore) UpdateSubscription(ctx context.Context, id string, input simp.WebhookSubscriptionUpdate) (*simp.WebhookSubscription, error) {
	return l.inner.UpdateSubscription(ctx, id, input)
}
func (l *listOnlyWebhookStore) ListActiveSubscriptionsForEvent(ctx context.Context, event string) ([]simp.WebhookSubscription, error) {
	return l.inner.ListActiveSubscriptionsForEvent(ctx, event)
}
func (l *listOnlyWebhookStore) IncrementSubscriptionDeliveryStats(ctx context.Context, id string, ok bool) error {
	return l.inner.IncrementSubscriptionDeliveryStats(ctx, id, ok)
}
func (l *listOnlyWebhookStore) CreateNotification(ctx context.Context, input simp.NewWebhookNotification) (*simp.WebhookNotification, error) {
	return l.inner.CreateNotification(ctx, input)
}
func (l *listOnlyWebhookStore) ListNotifications(ctx context.Context, opts simp.ListNotificationsOptions) (simp.Paginated[simp.WebhookNotification], error) {
	return l.inner.ListNotifications(ctx, opts)
}
func (l *listOnlyWebhookStore) ListDueNotifications(ctx context.Context, limit int) ([]simp.WebhookNotification, error) {
	return l.inner.ListDueNotifications(ctx, limit)
}
func (l *listOnlyWebhookStore) UpdateNotification(ctx context.Context, id string, input simp.WebhookNotificationUpdate) error {
	return l.inner.UpdateNotification(ctx, id, input)
}

func TestStartWebhookDeliveryFairClaimingAndFallbackFastRefill(t *testing.T) {
	for _, useListOnlyFallback := range []bool{false, true} {
		name := "fair-claimer"
		if useListOnlyFallback {
			name = "list-due-fallback"
		}
		t.Run(name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()

			var whStore simp.WebhookStore = simp.NewMemoryWebhookStore()
			if useListOnlyFallback {
				whStore = &listOnlyWebhookStore{inner: whStore}
			}

			stopHang := make(chan struct{})
			defer close(stopHang)
			hangSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				select {
				case <-r.Context().Done():
				case <-stopHang:
				case <-time.After(10 * time.Second):
				}
				w.WriteHeader(http.StatusOK)
			}))
			defer hangSrv.Close()

			healthyBCh := make(chan struct{}, 4)
			healthyBSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = io.Copy(io.Discard, r.Body)
				w.WriteHeader(http.StatusOK)
				select {
				case healthyBCh <- struct{}{}:
				default:
				}
			}))
			defer healthyBSrv.Close()

			var healthyCCount atomic.Int32
			healthyCDone := make(chan struct{})
			var healthyCOnce sync.Once
			healthyCSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = io.Copy(io.Discard, r.Body)
				w.WriteHeader(http.StatusOK)
				if healthyCCount.Add(1) >= 120 {
					healthyCOnce.Do(func() { close(healthyCDone) })
				}
			}))
			defer healthyCSrv.Close()

			subA, err := whStore.CreateSubscription(ctx, simp.NewWebhookSubscription{
				Events:        []string{simp.WebhookEventMessageReceived},
				DeliveryURL:   hangSrv.URL,
				SigningSecret: "hang-sub-a-secret",
			})
			if err != nil {
				t.Fatalf("CreateSubscription subA: %v", err)
			}
			subB, err := whStore.CreateSubscription(ctx, simp.NewWebhookSubscription{
				Events:        []string{simp.WebhookEventMessageReceived},
				DeliveryURL:   healthyBSrv.URL,
				SigningSecret: "healthy-sub-b-secret",
			})
			if err != nil {
				t.Fatalf("CreateSubscription subB: %v", err)
			}
			subC, err := whStore.CreateSubscription(ctx, simp.NewWebhookSubscription{
				Events:        []string{simp.WebhookEventMessageReceived},
				DeliveryURL:   healthyCSrv.URL,
				SigningSecret: "healthy-sub-c-secret",
			})
			if err != nil {
				t.Fatalf("CreateSubscription subC: %v", err)
			}

			past := time.Now().UTC().Add(-time.Second)
			for i := 0; i < 80; i++ {
				if _, err := whStore.CreateNotification(ctx, simp.NewWebhookNotification{
					WebhookSubscriptionID: subA.ID,
					Event:                 simp.WebhookEventMessageReceived,
					Payload:               map[string]any{"seq": i},
					NextDeliveryAttemptAt: &past,
				}); err != nil {
					t.Fatalf("CreateNotification subA %d: %v", i, err)
				}
			}

			stop := simp.StartWebhookDelivery(ctx, whStore, 1*time.Second)
			defer stop()

			time.Sleep(100 * time.Millisecond)
			bStart := time.Now()
			nowB := time.Now().UTC().Add(-time.Millisecond)
			if _, err := whStore.CreateNotification(ctx, simp.NewWebhookNotification{
				WebhookSubscriptionID: subB.ID,
				Event:                 simp.WebhookEventMessageReceived,
				Payload:               map[string]any{"sub": "B"},
				NextDeliveryAttemptAt: &nowB,
			}); err != nil {
				t.Fatalf("CreateNotification subB: %v", err)
			}

			select {
			case <-healthyBCh:
				if elapsed := time.Since(bStart); elapsed >= 2500*time.Millisecond {
					t.Fatalf("Subscriber B delayed %v (>= 2.5s)", elapsed)
				}
			case <-time.After(2500 * time.Millisecond):
				t.Fatal("timed out waiting for Subscriber B behind 80 hanging Subscriber A webhooks")
			}

			nowC := time.Now().UTC().Add(-time.Second)
			for i := 0; i < 120; i++ {
				if _, err := whStore.CreateNotification(ctx, simp.NewWebhookNotification{
					WebhookSubscriptionID: subC.ID,
					Event:                 simp.WebhookEventMessageReceived,
					Payload:               map[string]any{"idx": i},
					NextDeliveryAttemptAt: &nowC,
				}); err != nil {
					t.Fatalf("CreateNotification subC %d: %v", i, err)
				}
			}
			cStart := time.Now()
			select {
			case <-healthyCDone:
				if elapsed := time.Since(cStart); elapsed >= 2*time.Second {
					t.Fatalf("120 healthy rows took %v (expected < 2s)", elapsed)
				}
			case <-time.After(2 * time.Second):
				t.Fatalf("timed out draining 120 healthy rows (%d/120 delivered)", healthyCCount.Load())
			}
		})
	}
}

func TestStartWebhookDeliveryMultiHangingSubscribersHealthyDrainUnder2500ms(t *testing.T) {
	for _, useListOnlyFallback := range []bool{false, true} {
		name := "fair-claimer"
		if useListOnlyFallback {
			name = "list-due-fallback"
		}
		t.Run(name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()

			var whStore simp.WebhookStore = simp.NewMemoryWebhookStore()
			if useListOnlyFallback {
				whStore = &listOnlyWebhookStore{inner: whStore}
			}

			stopHang := make(chan struct{})
			hangHandler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				select {
				case <-r.Context().Done():
				case <-stopHang:
				case <-time.After(10 * time.Second):
				}
				w.WriteHeader(http.StatusOK)
			})
			hangSrv1 := httptest.NewServer(hangHandler)
			defer hangSrv1.Close()
			hangSrv2 := httptest.NewServer(hangHandler)
			defer hangSrv2.Close()
			defer close(stopHang)

			const healthyTotal = 40
			var healthyDelivered atomic.Int32
			healthyDone := make(chan struct{})
			var healthyOnce sync.Once
			healthySrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = io.Copy(io.Discard, r.Body)
				w.WriteHeader(http.StatusOK)
				if healthyDelivered.Add(1) >= healthyTotal {
					healthyOnce.Do(func() { close(healthyDone) })
				}
			}))
			defer healthySrv.Close()

			subHang1, err := whStore.CreateSubscription(ctx, simp.NewWebhookSubscription{
				Events:        []string{simp.WebhookEventMessageReceived},
				DeliveryURL:   hangSrv1.URL,
				SigningSecret: "multi-hang-1-secret",
			})
			if err != nil {
				t.Fatalf("CreateSubscription subHang1: %v", err)
			}
			subHang2, err := whStore.CreateSubscription(ctx, simp.NewWebhookSubscription{
				Events:        []string{simp.WebhookEventMessageReceived},
				DeliveryURL:   hangSrv2.URL,
				SigningSecret: "multi-hang-2-secret",
			})
			if err != nil {
				t.Fatalf("CreateSubscription subHang2: %v", err)
			}
			subHealthy, err := whStore.CreateSubscription(ctx, simp.NewWebhookSubscription{
				Events:        []string{simp.WebhookEventMessageReceived},
				DeliveryURL:   healthySrv.URL,
				SigningSecret: "multi-healthy-secret",
			})
			if err != nil {
				t.Fatalf("CreateSubscription subHealthy: %v", err)
			}

			past := time.Now().UTC().Add(-2 * time.Second)
			for i := 0; i < 50; i++ {
				if _, err := whStore.CreateNotification(ctx, simp.NewWebhookNotification{
					WebhookSubscriptionID: subHang1.ID,
					Event:                 simp.WebhookEventMessageReceived,
					Payload:               map[string]any{"sub": "hang1", "seq": i},
					NextDeliveryAttemptAt: &past,
				}); err != nil {
					t.Fatalf("CreateNotification subHang1 %d: %v", i, err)
				}
				if _, err := whStore.CreateNotification(ctx, simp.NewWebhookNotification{
					WebhookSubscriptionID: subHang2.ID,
					Event:                 simp.WebhookEventMessageReceived,
					Payload:               map[string]any{"sub": "hang2", "seq": i},
					NextDeliveryAttemptAt: &past,
				}); err != nil {
					t.Fatalf("CreateNotification subHang2 %d: %v", i, err)
				}
			}
			for i := 0; i < healthyTotal; i++ {
				if _, err := whStore.CreateNotification(ctx, simp.NewWebhookNotification{
					WebhookSubscriptionID: subHealthy.ID,
					Event:                 simp.WebhookEventMessageReceived,
					Payload:               map[string]any{"sub": "healthy", "seq": i},
					NextDeliveryAttemptAt: &past,
				}); err != nil {
					t.Fatalf("CreateNotification subHealthy %d: %v", i, err)
				}
			}

			start := time.Now()
			stop := simp.StartWebhookDelivery(ctx, whStore, 500*time.Millisecond)
			defer stop()

			select {
			case <-healthyDone:
				if elapsed := time.Since(start); elapsed >= 2500*time.Millisecond {
					t.Fatalf("40 healthy rows took %v (>= 2.5s) behind 2 hanging subscribers", elapsed)
				}
			case <-time.After(2500 * time.Millisecond):
				t.Fatalf("timed out (>= 2.5s) draining 40 healthy rows behind 2 hanging subscribers (%d/40 delivered)",
					healthyDelivered.Load())
			}

			deadline := time.Now().Add(time.Second)
			for {
				page, lErr := whStore.ListNotifications(ctx, simp.ListNotificationsOptions{
					WebhookSubscriptionID: subHealthy.ID,
					Page:                  1,
					Limit:                 100,
				})
				if lErr != nil {
					t.Fatalf("ListNotifications subHealthy: %v", lErr)
				}
				allDelivered := len(page.Data) == healthyTotal
				for _, n := range page.Data {
					if n.DeliveredAt == nil {
						allDelivered = false
						break
					}
				}
				if allDelivered {
					break
				}
				if time.Now().After(deadline) {
					t.Fatalf("expected all %d healthy notifications marked delivered", healthyTotal)
				}
				time.Sleep(15 * time.Millisecond)
			}
		})
	}
}

type failOnceWebhookStore struct {
	simp.WebhookStore
	failRemaining atomic.Int32
}

func (f *failOnceWebhookStore) CreateNotification(ctx context.Context, input simp.NewWebhookNotification) (*simp.WebhookNotification, error) {
	for {
		rem := f.failRemaining.Load()
		if rem <= 0 {
			break
		}
		if f.failRemaining.CompareAndSwap(rem, rem-1) {
			return nil, errors.New("simulated webhook notification write failure")
		}
	}
	return f.WebhookStore.CreateNotification(ctx, input)
}

type failIncrementSentDeviceStore struct {
	simp.DeviceStore
	failRemaining atomic.Int32
	calls         atomic.Int32
}

func (d *failIncrementSentDeviceStore) IncrementSentCount(ctx context.Context, id string, by int) error {
	d.calls.Add(1)
	for {
		rem := d.failRemaining.Load()
		if rem <= 0 {
			break
		}
		if d.failRemaining.CompareAndSwap(rem, rem-1) {
			return errors.New("simulated IncrementSentCount DB drop")
		}
	}
	return d.DeviceStore.IncrementSentCount(ctx, id, by)
}

func TestSubmitBatchEvictedSmsDeduplicationAndIncrementSentResilience(t *testing.T) {
	ctx := context.Background()
	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()

	var nowMs atomic.Int64
	nowMs.Store(1_700_000_000_000)
	cp := simp.NewControlPlane(stores.Devices, state, func() int64 { return nowMs.Load() })

	reg, err := cp.Register(ctx, simp.RegisterDeviceInput{FcmToken: "evict-dedup-tok"}, []simp.Scope{simp.ScopeSMS, simp.ScopeSignals})
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	devID := reg.Device.ID

	// 1. Submit 2 SMS commands: smsA (will complete -> evicted to dispatchedSmsIds) and smsB (will expire -> evicted to expiredSmsBacklog).
	smsA := simp.NewUUID()
	smsB := simp.NewUUID()
	shortTTL := int64(2000)
	longTTL := int64(86400000)
	batch1, err := cp.SubmitBatch(ctx, devID, []simp.CommandInput{
		{
			Type:           "sms.send",
			Params:         map[string]any{"smsId": smsA, "smsBatchId": simp.NewUUID(), "recipients": []any{"+15550000001"}, "message": "evict-dispatched"},
			IdempotencyKey: "sms:" + smsA,
			TTLMs:          &longTTL,
		},
		{
			Type:           "sms.send",
			Params:         map[string]any{"smsId": smsB, "smsBatchId": simp.NewUUID(), "recipients": []any{"+15550000002"}, "message": "evict-expired"},
			IdempotencyKey: "sms:" + smsB,
			TTLMs:          &shortTTL,
		},
	})
	if err != nil || len(batch1) != 2 || batch1[0].Record == nil || batch1[1].Record == nil {
		t.Fatalf("SubmitBatch initial: %+v err=%v", batch1, err)
	}
	cmdIDA := batch1[0].Record.ID
	cmdIDB := batch1[1].Record.ID

	if _, err := cp.Complete(ctx, devID, simp.ResultInput{
		CommandID: cmdIDA,
		Status:    "succeeded",
	}); err != nil {
		t.Fatalf("Complete smsA: %v", err)
	}

	// Advance clock past smsB's TTL so smsB expires, then submit & complete 120 signals.status commands
	// to evict BOTH smsA (into dispatchedSmsIds) and smsB (into expiredSmsBacklog) out of s["commands"]!
	nowMs.Add(5000)
	for i := 0; i < 120; i++ {
		nowMs.Add(1)
		rec, sErr := cp.Submit(ctx, devID, simp.CommandInput{
			Type:           "signals.status",
			Params:         map[string]any{},
			IdempotencyKey: fmt.Sprintf("sig-churn-%d", i),
		})
		if sErr != nil {
			t.Fatalf("Submit churn %d: %v", i, sErr)
		}
		if _, cErr := cp.Complete(ctx, devID, simp.ResultInput{
			CommandID: rec.ID,
			Status:    "succeeded",
		}); cErr != nil {
			t.Fatalf("Complete churn %d: %v", i, cErr)
		}
	}

	// Confirm both cmdIDA and cmdIDB were evicted from s["commands"].
	if _, err := cp.Command(ctx, devID, cmdIDA); err == nil {
		t.Fatal("expected cmdIDA to be evicted from s[commands]")
	}
	if _, err := cp.Command(ctx, devID, cmdIDB); err == nil {
		t.Fatal("expected cmdIDB to be evicted from s[commands]")
	}

	// RecoverCommittedSmsCommands MUST recognize both evicted SMS IDs!
	recovered, err := cp.RecoverCommittedSmsCommands(ctx, devID, []string{strings.ToUpper(smsA), strings.ToUpper(smsB)})
	if err != nil {
		t.Fatalf("RecoverCommittedSmsCommands: %v", err)
	}
	if recovered[simp.CanonicalID(smsA)] == "" || recovered[simp.CanonicalID(smsB)] != cmdIDB {
		t.Fatalf("expected both evicted SMS IDs recovered, got %+v", recovered)
	}

	// Retrying SubmitBatch with smsA and smsB (even with uppercase UUIDs) MUST return synthetic completed records
	// and NEVER re-insert either command into pending!
	replayOutcomes, err := cp.SubmitBatch(ctx, devID, []simp.CommandInput{
		{
			Type:           "sms.send",
			Params:         map[string]any{"smsId": strings.ToUpper(smsA), "smsBatchId": simp.NewUUID(), "recipients": []any{"+15550000001"}, "message": "evict-dispatched"},
			IdempotencyKey: "sms:" + strings.ToUpper(smsA),
			TTLMs:          &longTTL,
		},
		{
			Type:           "sms.send",
			Params:         map[string]any{"smsId": strings.ToUpper(smsB), "smsBatchId": simp.NewUUID(), "recipients": []any{"+15550000002"}, "message": "evict-expired"},
			IdempotencyKey: "sms:" + strings.ToUpper(smsB),
			TTLMs:          &shortTTL,
		},
	})
	if err != nil || len(replayOutcomes) != 2 {
		t.Fatalf("SubmitBatch replay evicted: %+v err=%v", replayOutcomes, err)
	}
	for i, out := range replayOutcomes {
		if out.Err != nil || out.Record == nil || out.Record.Status == "pending" {
			t.Fatalf("expected replay outcome[%d] to be non-pending synthetic record, got %+v", i, out)
		}
	}
	pending, err := cp.Pending(ctx, devID)
	if err != nil || len(pending) != 0 {
		t.Fatalf("expected 0 pending commands after evicted SMS replay, got len=%d err=%v", len(pending), err)
	}

	// 2. IncrementSentCount failure (both 1-shot retry and persistent failure) MUST NEVER fail SendSMS after commands queue!
	flakyDev := &failIncrementSentDeviceStore{DeviceStore: stores.Devices}
	sender, err := simp.NewSender(simp.SenderConfig{
		Stores: simp.Stores{
			Devices:  flakyDev,
			Sms:      stores.Sms,
			Webhooks: stores.Webhooks,
		},
		ServerSecret: "inc-sent-sec",
		SmsTransport: simp.NewCommandTransport(cp),
	})
	if err != nil {
		t.Fatalf("NewSender: %v", err)
	}

	// Persistent IncrementSentCount failure (fails both initial and 20ms retry) -> SendSMS still succeeds!
	flakyDev.failRemaining.Store(5)
	res1, err := sender.SendSMS(ctx, simp.SendSMSInput{
		DeviceID:   devID,
		Recipients: []string{"+15550000010"},
		Message:    "queued-despite-inc-drop",
	})
	if err != nil || res1 == nil || res1.Fcm.SuccessCount != 1 {
		t.Fatalf("expected SendSMS to succeed despite IncrementSentCount failure, got res=%+v err=%v", res1, err)
	}
	if flakyDev.calls.Load() != 2 {
		t.Fatalf("expected IncrementSentCount tried twice (initial + 1 retry), got %d", flakyDev.calls.Load())
	}

	// One-shot IncrementSentCount failure -> 20ms retry succeeds and increments sentSmsCount!
	flakyDev.calls.Store(0)
	flakyDev.failRemaining.Store(1)
	res2, err := sender.SendSMS(ctx, simp.SendSMSInput{
		DeviceID:   devID,
		Recipients: []string{"+15550000011"},
		Message:    "queued-with-inc-retry-recovery",
	})
	if err != nil || res2 == nil || res2.Fcm.SuccessCount != 1 {
		t.Fatalf("expected SendSMS to succeed on IncrementSentCount retry, got res=%+v err=%v", res2, err)
	}
	devAfter, _ := stores.Devices.GetByID(ctx, devID)
	if devAfter == nil || devAfter.SentSmsCount != 1 {
		t.Fatalf("expected SentSmsCount==1 after retry recovery, got %+v", devAfter)
	}
}

func TestInboundReceiveDeduplicationAndWebhookErrorPropagationMemoryAndFallback(t *testing.T) {
	ctx := context.Background()

	for _, mode := range []string{"coupled_memory", "fallback_non_atomic"} {
		t.Run(mode, func(t *testing.T) {
			baseStores := simp.NewMemoryStores()
			stores := baseStores
			if mode == "fallback_non_atomic" {
				stores.Sms = &nonAtomicSmsStore{SmsStore: baseStores.Sms}
			}
			var events []string
			sender, err := simp.NewSender(simp.SenderConfig{
				Stores:       stores,
				ServerSecret: "dedup-mem-sec",
				SmsTransport: &mockSmsTransport{supportsMMS: true},
				OnEvent: func(_ context.Context, ev string, _ simp.Sms) error {
					events = append(events, ev)
					return nil
				},
			})
			if err != nil {
				t.Fatalf("NewSender: %v", err)
			}

			reg, err := sender.RegisterDevice(ctx, simp.RegisterDeviceInput{FcmToken: "dedup-tok"})
			if err != nil {
				t.Fatalf("RegisterDevice: %v", err)
			}
			devID := reg.Device.ID
			reg2, err := sender.RegisterDevice(ctx, simp.RegisterDeviceInput{FcmToken: "dedup-tok-2"})
			if err != nil {
				t.Fatalf("RegisterDevice 2: %v", err)
			}

			sub, err := sender.CreateWebhook(ctx, simp.NewWebhookSubscription{
				Events: []string{
					simp.WebhookEventMessageReceived,
					simp.WebhookEventMessageSent,
					simp.WebhookEventMessageDelivered,
				},
				DeliveryURL:   "https://example.com/hook",
				SigningSecret: "hook-sec",
			})
			if err != nil {
				t.Fatalf("CreateWebhook: %v", err)
			}

			// 1. Explicit smsId retry deduplication + 409 cross-device / SENT conflict.
			explicitID := simp.NewUUID()
			upperID := strings.ToUpper(explicitID)
			r1, err := sender.ReceiveSMS(ctx, simp.ReceiveSMSInput{
				DeviceID: devID,
				SmsID:    &explicitID,
				Sender:   "+15551110001",
				Message:  "explicit-id-msg",
			})
			if err != nil || r1.ID != explicitID {
				t.Fatalf("ReceiveSMS explicit 1: %+v err=%v", r1, err)
			}
			r2, err := sender.ReceiveSMS(ctx, simp.ReceiveSMSInput{
				DeviceID: devID,
				SmsID:    &upperID,
				Sender:   "+15551110001",
				Message:  "explicit-id-msg",
			})
			if err != nil || r2.ID != r1.ID {
				t.Fatalf("ReceiveSMS explicit retry mismatch: r1=%+v r2=%+v err=%v", r1, r2, err)
			}

			// Cross-device reuse -> 409 Conflict.
			_, err = sender.ReceiveSMS(ctx, simp.ReceiveSMSInput{
				DeviceID: reg2.Device.ID,
				SmsID:    &explicitID,
				Sender:   "+15551110001",
				Message:  "cross-device-conflict",
			})
			var httpErr *simp.HttpError
			if !errors.As(err, &httpErr) || httpErr.Status != http.StatusConflict {
				t.Fatalf("expected 409 Conflict on cross-device smsId, got %v", err)
			}

			// Reusing a SENT outbound smsId -> 409 Conflict.
			sentOut, err := sender.SendSMS(ctx, simp.SendSMSInput{
				DeviceID:   devID,
				Recipients: []string{"+15559990001"},
				Message:    "outbound-for-409",
			})
			if err != nil {
				t.Fatalf("SendSMS: %v", err)
			}
			sentID := sentOut.SmsIDs[0]
			_, err = sender.ReceiveSMS(ctx, simp.ReceiveSMSInput{
				DeviceID: devID,
				SmsID:    &sentID,
				Sender:   "+15551110001",
				Message:  "reuse-sent-id",
			})
			if !errors.As(err, &httpErr) || httpErr.Status != http.StatusConflict {
				t.Fatalf("expected 409 Conflict on SENT smsId reuse, got %v", err)
			}

			// 2. Timestamped retry deduplication without smsId.
			tsMs := int64(1_700_123_456_789)
			t1, err := sender.ReceiveSMS(ctx, simp.ReceiveSMSInput{
				DeviceID:           devID,
				Sender:             "+15551110002",
				Message:            "timestamp-dedup",
				ReceivedAtInMillis: &tsMs,
			})
			if err != nil {
				t.Fatalf("ReceiveSMS timestamp 1: %v", err)
			}
			t2, err := sender.ReceiveSMS(ctx, simp.ReceiveSMSInput{
				DeviceID:           devID,
				Sender:             "+15551110002",
				Message:            "timestamp-dedup",
				ReceivedAtInMillis: &tsMs,
			})
			if err != nil || t2.ID != t1.ID {
				t.Fatalf("ReceiveSMS timestamp retry expected same ID %s, got %+v err=%v", t1.ID, t2, err)
			}

			// 3. Two normal bare {sender, message} calls (without smsId or receivedAt) MUST create 2 distinct rows!
			b1, err := sender.ReceiveSMS(ctx, simp.ReceiveSMSInput{
				DeviceID: devID,
				Sender:   "+15551110003",
				Message:  "identical-bare",
			})
			if err != nil {
				t.Fatalf("ReceiveSMS bare 1: %v", err)
			}
			b2, err := sender.ReceiveSMS(ctx, simp.ReceiveSMSInput{
				DeviceID: devID,
				Sender:   "+15551110003",
				Message:  "identical-bare",
			})
			if err != nil || b2.ID == b1.ID {
				t.Fatalf("expected 2 distinct rows for two normal bare calls, got b1=%s b2=%+v err=%v", b1.ID, b2, err)
			}

			devGot, _ := sender.GetDevice(ctx, devID)
			if devGot.ReceivedSmsCount != 4 {
				t.Fatalf("expected ReceivedSmsCount==4 (1 explicit + 1 ts + 2 bare), got %d", devGot.ReceivedSmsCount)
			}
			notifs, err := sender.ListNotifications(ctx, simp.ListNotificationsOptions{
				WebhookSubscriptionID: sub.ID,
				Event:                 simp.WebhookEventMessageReceived,
				Page:                  1,
				Limit:                 20,
			})
			if err != nil || notifs.Meta.Total != 4 || len(events) != 4 {
				t.Fatalf("expected 4 message.received notifications and 4 OnEvent calls, got notifs=%d events=%d err=%v",
					notifs.Meta.Total, len(events), err)
			}

			// 4. Non-coupled failing WebhookStore MUST propagate errors on BOTH ReceiveSMS and UpdateSMSStatus,
			//    and recover cleanly when retried!
			flakyWh := &failOnceWebhookStore{WebhookStore: baseStores.Webhooks}
			senderFlakyWh, err := simp.NewSender(simp.SenderConfig{
				Stores: simp.Stores{
					Devices:  stores.Devices,
					Sms:      stores.Sms,
					Webhooks: flakyWh,
				},
				ServerSecret: "flaky-wh-sec",
				SmsTransport: &mockSmsTransport{supportsMMS: true},
			})
			if err != nil {
				t.Fatalf("NewSender flakyWh: %v", err)
			}

			flakyWh.failRemaining.Store(1)
			if _, err := senderFlakyWh.ReceiveSMS(ctx, simp.ReceiveSMSInput{
				DeviceID: devID,
				Sender:   "+15551110099",
				Message:  "bare-webhook-retry",
			}); err == nil {
				t.Fatal("expected ReceiveSMS to propagate WebhookStore error instead of swallowing it")
			}
			// Retry bare {sender, message} -> reuses uncertainInboundIDs, does NOT create a 2nd Sms row, and enqueues the missing webhook!
			recoveredRx, err := senderFlakyWh.ReceiveSMS(ctx, simp.ReceiveSMSInput{
				DeviceID: devID,
				Sender:   "+15551110099",
				Message:  "bare-webhook-retry",
			})
			if err != nil || recoveredRx == nil {
				t.Fatalf("expected bare ReceiveSMS retry to recover after WebhookStore recovers: %v", err)
			}
			devAfterRx, _ := sender.GetDevice(ctx, devID)
			if devAfterRx.ReceivedSmsCount != 5 {
				t.Fatalf("expected ReceivedSmsCount==5 (no duplicate row on bare retry), got %d", devAfterRx.ReceivedSmsCount)
			}

			flakyWh.failRemaining.Store(1)
			if _, err := senderFlakyWh.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
				DeviceID: devID,
				SmsID:    sentID,
				Status:   "delivered",
			}); err == nil {
				t.Fatal("expected UpdateSMSStatus to propagate WebhookStore error instead of swallowing it")
			}
			if _, err := senderFlakyWh.UpdateSMSStatus(ctx, simp.UpdateSMSStatusInput{
				DeviceID: devID,
				SmsID:    sentID,
				Status:   "delivered",
			}); err != nil {
				t.Fatalf("expected UpdateSMSStatus retry to recover missing webhook: %v", err)
			}
			delivNotifs, err := sender.ListNotifications(ctx, simp.ListNotificationsOptions{
				WebhookSubscriptionID: sub.ID,
				Event:                 simp.WebhookEventMessageDelivered,
				Page:                  1,
				Limit:                 10,
			})
			if err != nil || delivNotifs.Meta.Total != 1 {
				t.Fatalf("expected 1 message.delivered notification after retry recovery, got %+v err=%v", delivNotifs, err)
			}
		})
	}
}
