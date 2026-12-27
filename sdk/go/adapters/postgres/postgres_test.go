package postgres_test

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	simp "github.com/brokeboiflex/simp/sdk/go"
	"github.com/brokeboiflex/simp/sdk/go/adapters/postgres"
	"github.com/brokeboiflex/simp/sdk/go/client"
	"github.com/brokeboiflex/simp/sdk/go/gateway"
	"github.com/gorilla/websocket"
	"github.com/jackc/pgx/v5/pgxpool"
)

func openTestPool(t *testing.T) *pgxpool.Pool {
	t.Helper()
	dbURL := os.Getenv("SIMP_TEST_DATABASE_URL")
	if dbURL == "" {
		t.Skip("SIMP_TEST_DATABASE_URL is not set; skipping live PostgreSQL integration tests")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	pool, err := pgxpool.New(ctx, dbURL)
	if err != nil {
		t.Fatalf("pgxpool.New: %v", err)
	}
	if err := pool.Ping(ctx); err != nil {
		pool.Close()
		t.Fatalf("pool.Ping: %v", err)
	}

	cleanTables := func() {
		cctx, ccancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer ccancel()
		_, tErr := pool.Exec(cctx, `
			TRUNCATE TABLE
				webhook_notifications,
				webhook_subscriptions,
				sms_media,
				sms,
				sms_batches,
				devices,
				simp_state
			RESTART IDENTITY CASCADE`)
		if tErr != nil {
			t.Fatalf("TRUNCATE tables: %v", tErr)
		}
	}
	cleanTables()
	t.Cleanup(func() {
		cleanTables()
		pool.Close()
	})
	return pool
}

func TestPostgresStoresAndConcurrentStateStore(t *testing.T) {
	ctx := context.Background()
	pool := openTestPool(t)
	stores := postgres.NewStores(pool)
	state := postgres.NewStateStore(pool)

	// 1. DeviceStore CRUD, Optional partial updates, ClearApiKeyHash, concurrent increments, Totals.
	brand := "Samsung"
	model := "S24"
	dev, err := stores.Devices.Create(ctx, simp.NewDevice{
		Enabled:    true,
		FcmToken:   "pg-fcm-1",
		ApiKeyHash: simp.HashApiKey("sk_0123456789abcdef0123456789abcdef"),
		Brand:      &brand,
		Model:      &model,
	})
	if err != nil || dev == nil {
		t.Fatalf("Devices.Create: %v", err)
	}

	byHash, err := stores.Devices.GetByApiKeyHash(ctx, *dev.ApiKeyHash)
	if err != nil || byHash == nil || byHash.ID != dev.ID {
		t.Fatalf("GetByApiKeyHash failed: %+v err=%v", byHash, err)
	}

	// Clear Model with Null while leaving Brand untouched.
	upd, err := stores.Devices.Update(ctx, dev.ID, simp.DeviceUpdate{
		Model: simp.Null[string](),
	})
	if err != nil || upd.Brand == nil || *upd.Brand != "Samsung" || upd.Model != nil {
		t.Fatalf("Devices.Update partial/null failed: %+v err=%v", upd, err)
	}

	var incWG sync.WaitGroup
	for i := 0; i < 10; i++ {
		incWG.Add(2)
		go func() {
			defer incWG.Done()
			_ = stores.Devices.IncrementSentCount(ctx, dev.ID, 2)
		}()
		go func() {
			defer incWG.Done()
			_ = stores.Devices.IncrementReceivedCount(ctx, dev.ID, 3)
		}()
	}
	incWG.Wait()

	totals, err := stores.Devices.Totals(ctx)
	if err != nil || totals.TotalDevices != 1 || totals.TotalSent != 20 || totals.TotalReceived != 30 {
		t.Fatalf("Devices.Totals mismatch: %+v err=%v", totals, err)
	}

	// 2. SmsStore: batch, messages, media binary round-trip, ListByDevice pagination.
	rawMedia := []byte{0x00, 0xff, 0x10, 0x20, 0x30}
	mediaName := "clip.bin"
	att, err := stores.Sms.SaveMedia(ctx, simp.NewMedia{
		DeviceID:    dev.ID,
		ContentType: "application/octet-stream",
		Name:        &mediaName,
		Data:        rawMedia,
	})
	if err != nil || att.Size != len(rawMedia) {
		t.Fatalf("Sms.SaveMedia: %+v err=%v", att, err)
	}
	storedMedia, err := stores.Sms.GetMedia(ctx, att.ID)
	if err != nil || storedMedia == nil || !bytes.Equal(storedMedia.Data, rawMedia) {
		t.Fatalf("Sms.GetMedia mismatch: %+v err=%v", storedMedia, err)
	}

	recCount := 1
	batch, err := stores.Sms.CreateBatch(ctx, simp.NewSmsBatch{
		DeviceID:       dev.ID,
		RecipientCount: &recCount,
	})
	if err != nil {
		t.Fatalf("CreateBatch: %v", err)
	}
	bodyText := "Hello from Postgres"
	recip := "+48123456789"
	now := time.Now().UTC()
	smsRow, err := stores.Sms.Create(ctx, simp.NewSms{
		DeviceID:    dev.ID,
		SmsBatchID:  &batch.ID,
		Message:     &bodyText,
		Attachments: []simp.MmsAttachment{att},
		Type:        "SENT",
		Recipient:   &recip,
		Status:      "pending",
		Metadata:    map[string]any{"simNumber": 1},
		RequestedAt: &now,
	})
	if err != nil || len(smsRow.Attachments) != 1 {
		t.Fatalf("Sms.Create: %+v err=%v", smsRow, err)
	}
	page, err := stores.Sms.ListByDevice(ctx, dev.ID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 10})
	if err != nil || page.Meta.Total != 1 || len(page.Data) != 1 {
		t.Fatalf("Sms.ListByDevice: %+v err=%v", page, err)
	}
	if simNum, ok := page.Data[0].Metadata["simNumber"].(json.Number); !ok || simNum.String() != "1" {
		t.Fatalf("expected Sms.Metadata[\"simNumber\"] decoded via UseNumber() as json.Number(\"1\"), got %T (%v)", page.Data[0].Metadata["simNumber"], page.Data[0].Metadata["simNumber"])
	}

	// 3. WebhookStore: subscriptions, ANY(events) matching, due notifications, delivery stats.
	sub, err := stores.Webhooks.CreateSubscription(ctx, simp.NewWebhookSubscription{
		Events:        []string{simp.WebhookEventMessageSent, simp.WebhookEventVoiceCall},
		DeliveryURL:   "https://example.com/pg-hook",
		SigningSecret: "pg_signing_secret_1234",
	})
	if err != nil {
		t.Fatalf("CreateSubscription: %v", err)
	}
	activeSubs, err := stores.Webhooks.ListActiveSubscriptionsForEvent(ctx, simp.WebhookEventVoiceCall)
	if err != nil || len(activeSubs) != 1 || activeSubs[0].ID != sub.ID {
		t.Fatalf("ListActiveSubscriptionsForEvent: %+v err=%v", activeSubs, err)
	}
	dueAt := time.Now().UTC().Add(-time.Second)
	notif, err := stores.Webhooks.CreateNotification(ctx, simp.NewWebhookNotification{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageSent,
		Payload:               map[string]any{"event": simp.WebhookEventMessageSent, "smsId": smsRow.ID},
		SmsID:                 &smsRow.ID,
		NextDeliveryAttemptAt: &dueAt,
	})
	if err != nil {
		t.Fatalf("CreateNotification: %v", err)
	}
	dueList, err := stores.Webhooks.ListDueNotifications(ctx, 10)
	if err != nil || len(dueList) != 1 || dueList[0].ID != notif.ID {
		t.Fatalf("ListDueNotifications: %+v err=%v", dueList, err)
	}
	attemptOne := 1
	if err := stores.Webhooks.UpdateNotification(ctx, notif.ID, simp.WebhookNotificationUpdate{
		DeliveredAt:           simp.Some(now),
		LastDeliveryAttemptAt: simp.Some(now),
		NextDeliveryAttemptAt: simp.Null[time.Time](),
		DeliveryAttemptCount:  &attemptOne,
	}); err != nil {
		t.Fatalf("UpdateNotification: %v", err)
	}
	if err := stores.Webhooks.IncrementSubscriptionDeliveryStats(ctx, sub.ID, true); err != nil {
		t.Fatalf("IncrementSubscriptionDeliveryStats: %v", err)
	}
	dueAfter, _ := stores.Webhooks.ListDueNotifications(ctx, 10)
	if len(dueAfter) != 0 {
		t.Fatalf("expected 0 due notifications after delivery, got %d", len(dueAfter))
	}

	// 4. StateStore: 16 concurrent FOR UPDATE row-locked transactions on the same key + rollback safety!
	var txWG sync.WaitGroup
	for i := 0; i < 16; i++ {
		txWG.Add(1)
		go func() {
			defer txWG.Done()
			if tErr := state.Transact(ctx, "pg:lock:test", func(s map[string]any) error {
				var cur int64
				if n, ok := s["count"].(json.Number); ok {
					cur, _ = n.Int64()
				}
				s["count"] = cur + 1
				return nil
			}); tErr != nil {
				t.Errorf("concurrent StateStore.Transact failed: %v", tErr)
			}
		}()
	}
	txWG.Wait()

	// Rollback check on error + Read isolation check.
	_ = state.Transact(ctx, "pg:lock:test", func(s map[string]any) error {
		s["count"] = 999
		return errors.New("rollback this")
	})
	var gotCount int64
	if err := state.Read(ctx, "pg:lock:test", func(s map[string]any) error {
		n := s["count"].(json.Number)
		gotCount, _ = n.Int64()
		s["count"] = 7777
		return nil
	}); err != nil || gotCount != 16 {
		t.Fatalf("expected FOR UPDATE serialized count == 16, got %d (err=%v)", gotCount, err)
	}

	// 5. Full live Gateway + Client end-to-end over real PostgreSQL 16!
	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "pg-e2e-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-test",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-fcm-msg"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New on Postgres: %v", err)
	}
	defer gw.Close()
	srv := httptest.NewServer(gw)
	defer srv.Close()

	cli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-e2e-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}
	enr, err := cli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Postgres Enroll: %v", err)
	}
	regDev, err := cli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-phone-tok"})
	if err != nil {
		t.Fatalf("Postgres RegisterDeviceWithToken: %v", err)
	}
	cmdRec, err := cli.UIGlobal(ctx, regDev.Device.ID, "home", "pg-idem-1", 0)
	if err != nil || cmdRec.Status != "pending" {
		t.Fatalf("Postgres SubmitCommand UIGlobal: %+v err=%v", cmdRec, err)
	}

	// Verify falsy (false) and null (nil) CommandRecord.Result values survive Postgres JSONB StateStore round-trip!
	if _, err := gw.Control.Complete(ctx, regDev.Device.ID, simp.ResultInput{
		CommandID: cmdRec.ID,
		Status:    "succeeded",
		Result:    false,
		HasResult: true,
	}); err != nil {
		t.Fatalf("Postgres Complete(false): %v", err)
	}
	gotFalseCmd, err := cli.GetCommand(ctx, regDev.Device.ID, cmdRec.ID)
	if err != nil || !gotFalseCmd.HasResult || gotFalseCmd.Result != false {
		t.Fatalf("Postgres GetCommand(false) lost falsy result: %+v err=%v", gotFalseCmd, err)
	}

	cmdNull, err := cli.SignalsStatus(ctx, regDev.Device.ID, "pg-idem-null", 0)
	if err != nil {
		t.Fatalf("Postgres SubmitCommand SignalsStatus: %v", err)
	}
	if _, err := gw.Control.Complete(ctx, regDev.Device.ID, simp.ResultInput{
		CommandID: cmdNull.ID,
		Status:    "succeeded",
		Result:    nil,
		HasResult: true,
	}); err != nil {
		t.Fatalf("Postgres Complete(null): %v", err)
	}
	gotNullCmd, err := cli.GetCommand(ctx, regDev.Device.ID, cmdNull.ID)
	if err != nil || !gotNullCmd.HasResult || gotNullCmd.Result != nil {
		t.Fatalf("Postgres GetCommand(null) lost explicit null result: %+v err=%v", gotNullCmd, err)
	}
}

func TestPostgresNulByteSurrogateInt4AndPaginationNever500(t *testing.T) {
	ctx := context.Background()
	pool := openTestPool(t)
	stores := postgres.NewStores(pool)
	state := postgres.NewStateStore(pool)

	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "pg-guard-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-guard",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-fcm-guard"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()
	srv := httptest.NewServer(gw)
	defer srv.Close()

	cli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-guard-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}
	enr, err := cli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := cli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-guard-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	sub, err := cli.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{"message.received"},
		DeliveryURL:   "https://example.com/pg-hook",
		SigningSecret: "pg-wh-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}
	pendingCmd, err := cli.SignalsStatus(ctx, devID, "pg-guard-cmd", 0)
	if err != nil {
		t.Fatalf("SignalsStatus: %v", err)
	}

	doRaw := func(method, path, body string, useDeviceKey bool) int {
		t.Helper()
		req, rErr := http.NewRequestWithContext(ctx, method, srv.URL+path, bytes.NewBufferString(body))
		if rErr != nil {
			t.Fatalf("NewRequest %s %s: %v", method, path, rErr)
		}
		if body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		if useDeviceKey {
			req.Header.Set("x-api-key", reg.ApiKey)
		} else {
			req.Header.Set("x-server-secret", "pg-guard-secret")
		}
		resp, dErr := srv.Client().Do(req)
		if dErr != nil {
			t.Fatalf("Do %s %s: %v", method, path, dErr)
		}
		defer resp.Body.Close()
		return resp.StatusCode
	}

	cases := []struct {
		name      string
		method    string
		path      string
		body      string
		deviceKey bool
	}{
		{"POST /devices NUL brand", http.MethodPost, "/devices", `{"fcmToken":"t","brand":"a\u0000b"}`, false},
		{"POST /devices lone surrogate", http.MethodPost, "/devices", `{"fcmToken":"t","brand":"a\ud800b"}`, false},
		{"POST /devices int4 overflow appVersionCode", http.MethodPost, "/devices", `{"fcmToken":"t","appVersionCode":2147483648}`, false},
		{"POST /devices int4 overflow simCardCount", http.MethodPost, "/devices", `{"fcmToken":"t","simCardCount":2147483648}`, false},
		{"PATCH /devices/{id} NUL model", http.MethodPatch, "/devices/" + devID, `{"model":"m\u0000x"}`, false},
		{"PATCH /devices/{id} int4 overflow", http.MethodPatch, "/devices/" + devID, `{"appVersionCode":2147483648}`, false},
		{"POST /webhooks NUL event", http.MethodPost, "/webhooks", `{"events":["a\u0000b"],"deliveryUrl":"https://example.com","signingSecret":"s"}`, false},
		{"PATCH /webhooks/{id} NUL url", http.MethodPatch, "/webhooks/" + sub.ID, `{"deliveryUrl":"https://example.com/\u0000"}`, false},
		{"PATCH /webhooks/{id} null body", http.MethodPatch, "/webhooks/" + sub.ID, `null`, false},
		{"GET /webhooks/notifications NUL event", http.MethodGet, "/webhooks/notifications?event=foo%00bar", "", false},
		{"GET /webhooks/notifications overflow page", http.MethodGet, "/webhooks/notifications?page=99999999999999999999", "", false},
		{"GET /devices/{id}/messages overflow page", http.MethodGet, "/devices/" + devID + "/messages?page=99999999999999999999", "", false},
		{"GET /devices/{id}/get-received-sms huge page", http.MethodGet, "/devices/" + devID + "/get-received-sms?page=3000000000", "", false},
		{"POST /send-sms NUL message", http.MethodPost, "/devices/" + devID + "/send-sms", `{"message":"hi\u0000","recipients":["+15551234567"]}`, false},
		{"POST /send-sms NUL metadata", http.MethodPost, "/devices/" + devID + "/send-sms", `{"message":"hi","recipients":["+15551234567"],"metadata":{"nested":{"v":"a\u0000b"}}}`, false},
		{"POST /send-bulk-sms NUL template", http.MethodPost, "/devices/" + devID + "/send-bulk-sms", `{"messageTemplate":"tpl\u0000","messages":[{"message":"ok","recipients":["+15551234567"]}]}`, false},
		{"POST /receive-sms NUL sender", http.MethodPost, "/devices/" + devID + "/receive-sms", `{"sender":"+1555\u0000","message":"ok"}`, true},
		{"POST /commands NUL idempotencyKey", http.MethodPost, "/devices/" + devID + "/commands", `{"type":"signals.status","params":{},"idempotencyKey":"k\u00001"}`, false},
		{"POST /results NUL result", http.MethodPost, "/devices/" + devID + "/results", `{"commandId":"` + pendingCmd.ID + `","status":"succeeded","result":{"a":"b\u0000c"}}`, true},
		{"POST /events NUL data", http.MethodPost, "/devices/" + devID + "/events", `{"id":"` + simp.NewUUID() + `","type":"voice.health","data":{"k":"v\u0000"}}`, true},
	}

	for _, tc := range cases {
		if status := doRaw(tc.method, tc.path, tc.body, tc.deviceKey); status != http.StatusBadRequest {
			t.Fatalf("%s: expected 400 Bad Request (never 500), got %d", tc.name, status)
		}
	}

	// Direct Postgres store calls with math.MaxInt page MUST short-circuit without SQL OFFSET overflow.
	pgSms, err := stores.Sms.ListByDevice(ctx, devID, simp.ListSmsOptions{Page: math.MaxInt, Limit: 50})
	if err != nil || len(pgSms.Data) != 0 {
		t.Fatalf("postgres SmsStore.ListByDevice MaxInt page: %+v err=%v", pgSms, err)
	}
	pgNotifs, err := stores.Webhooks.ListNotifications(ctx, simp.ListNotificationsOptions{Page: math.MaxInt, Limit: 50})
	if err != nil || len(pgNotifs.Data) != 0 {
		t.Fatalf("postgres WebhookStore.ListNotifications MaxInt page: %+v err=%v", pgNotifs, err)
	}
}

func TestPostgresTimestampBoundsAndValidMessagesJSON(t *testing.T) {
	ctx := context.Background()
	pool := openTestPool(t)
	stores := postgres.NewStores(pool)
	state := postgres.NewStateStore(pool)

	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "pg-ts-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-ts",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-fcm-ts"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()
	srv := httptest.NewServer(gw)
	defer srv.Close()

	cli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-ts-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}
	enr, err := cli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := cli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-ts-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID

	sendRes, err := cli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "pg outbound ts check",
		Recipients: []string{"+15551230000"},
	})
	if err != nil || len(sendRes.SmsIDs) != 1 {
		t.Fatalf("SendSMS: %+v err=%v", sendRes, err)
	}
	smsID := sendRes.SmsIDs[0]

	doRaw := func(method, path, body string, useDeviceKey bool) (int, []byte) {
		t.Helper()
		req, rErr := http.NewRequestWithContext(ctx, method, srv.URL+path, bytes.NewBufferString(body))
		if rErr != nil {
			t.Fatalf("NewRequest %s %s: %v", method, path, rErr)
		}
		if body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		if useDeviceKey {
			req.Header.Set("x-api-key", reg.ApiKey)
		} else {
			req.Header.Set("x-server-secret", "pg-ts-secret")
		}
		resp, dErr := srv.Client().Do(req)
		if dErr != nil {
			t.Fatalf("Do %s %s: %v", method, path, dErr)
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		return resp.StatusCode, b
	}

	oobMillis := []int64{-300000000000000, -100000000000000, 999999999999999, math.MaxInt64}
	for _, ms := range oobMillis {
		st, body := doRaw(http.MethodPost, "/devices/"+devID+"/receive-sms",
			fmt.Sprintf(`{"sender":"+15551112222","message":"oob","receivedAtInMillis":%d}`, ms), true)
		if st != http.StatusBadRequest {
			t.Fatalf("Postgres POST /receive-sms receivedAtInMillis=%d expected 400, got %d: %s", ms, st, string(body))
		}

		for _, tc := range []struct {
			status string
			field  string
		}{
			{"sent", "sentAtInMillis"},
			{"delivered", "deliveredAtInMillis"},
			{"failed", "failedAtInMillis"},
		} {
			st, body = doRaw(http.MethodPatch, "/devices/"+devID+"/sms-status",
				fmt.Sprintf(`{"smsId":%q,"status":%q,%q:%d}`, smsID, tc.status, tc.field, ms), true)
			if st != http.StatusBadRequest {
				t.Fatalf("Postgres PATCH /sms-status %s=%d expected 400, got %d: %s", tc.field, ms, st, string(body))
			}
		}
	}

	if st, body := doRaw(http.MethodPost, "/devices/"+devID+"/receive-sms",
		`{"sender":"+15551112222","message":"year0","receivedAt":"0000-01-01T00:00:00Z"}`, true); st != http.StatusBadRequest {
		t.Fatalf("Postgres POST /receive-sms receivedAt=0000 expected 400, got %d: %s", st, string(body))
	}

	// Valid boundary timestamps (min, Unix epoch 0, max) store cleanly in Postgres and serialize back cleanly.
	for _, ms := range []int64{-62135596800000, 0, 253402300799999} {
		st, body := doRaw(http.MethodPost, "/devices/"+devID+"/receive-sms",
			fmt.Sprintf(`{"sender":"+15551112222","message":"valid-%d","receivedAtInMillis":%d}`, ms, ms), true)
		if st != http.StatusOK {
			t.Fatalf("Postgres POST /receive-sms valid boundary %d expected 200, got %d: %s", ms, st, string(body))
		}
	}

	// Subsequent GET /devices/{id}/messages returns valid JSON 200 OK.
	st, msgBody := doRaw(http.MethodGet, "/devices/"+devID+"/messages", "", false)
	if st != http.StatusOK {
		t.Fatalf("Postgres GET /messages expected 200, got %d: %s", st, string(msgBody))
	}
	var parsed map[string]any
	if err := json.Unmarshal(msgBody, &parsed); err != nil {
		t.Fatalf("Postgres GET /messages returned invalid JSON: %v (%s)", err, string(msgBody))
	}
}

type pgCountingDeviceStore struct {
	simp.DeviceStore
	updates int
	last    simp.DeviceUpdate
}

func (c *pgCountingDeviceStore) Update(ctx context.Context, id string, input simp.DeviceUpdate) (*simp.Device, error) {
	c.updates++
	c.last = input
	return c.DeviceStore.Update(ctx, id, input)
}

func TestPostgresAtomicAdminRevokeSingleUpdate(t *testing.T) {
	ctx := context.Background()
	pool := openTestPool(t)
	stores := postgres.NewStores(pool)
	counting := &pgCountingDeviceStore{DeviceStore: stores.Devices}
	stores.Devices = counting
	state := postgres.NewStateStore(pool)

	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "pg-revoke-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-revoke",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-fcm-revoke"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()
	srv := httptest.NewServer(gw)
	defer srv.Close()

	cli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-revoke-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}
	enr, err := cli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := cli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-revoke-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}

	f := false
	revoked, err := cli.UpdateDevice(ctx, reg.Device.ID, simp.UpdateDeviceInput{
		Enabled: &f,
		Brand:   simp.Some("UpdatedBrand"),
	})
	if err != nil {
		t.Fatalf("admin UpdateDevice disable+brand: %v", err)
	}
	if revoked.Enabled || revoked.Brand == nil || *revoked.Brand != "UpdatedBrand" {
		t.Fatalf("unexpected revoked response: %+v", revoked)
	}
	if counting.updates != 1 {
		t.Fatalf("expected exactly 1 Postgres DeviceStore.Update call, got %d", counting.updates)
	}
	if counting.last.Enabled == nil || *counting.last.Enabled || !counting.last.ClearApiKeyHash || !counting.last.Brand.Set || counting.last.Brand.Value != "UpdatedBrand" {
		t.Fatalf("unexpected atomic Postgres DeviceUpdate: %+v", counting.last)
	}
	stored, err := stores.Devices.GetByID(ctx, reg.Device.ID)
	if err != nil || stored == nil {
		t.Fatalf("Postgres GetByID after revoke: %+v err=%v", stored, err)
	}
	if stored.Enabled || stored.ApiKeyHash != nil || stored.Brand == nil || *stored.Brand != "UpdatedBrand" {
		t.Fatalf("unexpected persisted Postgres device after atomic revoke: %+v", stored)
	}
}

func TestPostgresAtomicReenableGuardAndNullFcmToken(t *testing.T) {
	pool := openTestPool(t)

	ctx := context.Background()
	stores := postgres.NewStores(pool)

	reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "pg-null-tok"})
	if err != nil {
		t.Fatalf("RegisterDevice: %v", err)
	}

	// Clearing fcmToken with Null[string]() sets fcm_token to NULL in Postgres.
	cleared, err := simp.UpdateDevice(ctx, stores.Devices, reg.Device.ID, simp.UpdateDeviceInput{
		FcmToken: simp.Null[string](),
	})
	if err != nil {
		t.Fatalf("UpdateDevice clear fcmToken: %v", err)
	}
	if cleared.FcmToken != nil {
		t.Fatalf("expected nil FcmToken after Null update, got %v", *cleared.FcmToken)
	}

	// Revoke and verify direct PostgresDeviceStore.Update refuses re-enable with 409 Conflict.
	if _, err := simp.RevokeDevice(ctx, stores.Devices, reg.Device.ID); err != nil {
		t.Fatalf("RevokeDevice: %v", err)
	}
	tr := true
	_, err = stores.Devices.Update(ctx, reg.Device.ID, simp.DeviceUpdate{Enabled: &tr})
	var httpErr *simp.HttpError
	if !errors.As(err, &httpErr) || httpErr.Status != http.StatusConflict {
		t.Fatalf("expected 409 Conflict from PostgresDeviceStore.Update on revoked device, got %v", err)
	}

	// Non-existent UUID still returns (nil, nil) rather than 409.
	missing, err := stores.Devices.Update(ctx, simp.NewUUID(), simp.DeviceUpdate{Enabled: &tr})
	if err != nil || missing != nil {
		t.Fatalf("expected (nil, nil) for missing device, got (%+v, %v)", missing, err)
	}

	// Concurrent revoke vs re-enable against real PostgreSQL must never leave enabled=true with api_key_hash=NULL.
	for i := 0; i < 15; i++ {
		r, rErr := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: fmt.Sprintf("pg-race-%d", i)})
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
			t.Fatalf("iter %d: invariant violated in Postgres: enabled=true with nil apiKeyHash", i)
		}
	}
}

func TestPostgresConcurrentPatchSMSStatus200TrialsBatchRollupAndWebhookSkipLocked(t *testing.T) {
	ctx := context.Background()
	pool := openTestPool(t)
	stores := postgres.NewStores(pool)
	state := postgres.NewStateStore(pool)

	var onEventMu sync.Mutex
	onEventCounts := make(map[string]int)

	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "pg-200-race-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-200-race",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-fcm-race"}, nil
			},
		},
		OnEvent: func(_ context.Context, _ string, sms simp.Sms) error {
			onEventMu.Lock()
			onEventCounts[sms.ID]++
			onEventMu.Unlock()
			return nil
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()
	srv := httptest.NewServer(gw)
	defer srv.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-200-race-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-race-200-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	devCli, err := client.New(client.Options{
		URL:          srv.URL,
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("dev client.New: %v", err)
	}

	registerRaceDevice := func(tag string) (string, *client.Client) {
		e, eErr := adminCli.Enroll(ctx, simp.AllScopes)
		if eErr != nil {
			t.Fatalf("Enroll %s: %v", tag, eErr)
		}
		r, rErr := adminCli.RegisterDeviceWithToken(ctx, e.Token, simp.RegisterDeviceInput{FcmToken: "pg-tok-" + tag})
		if rErr != nil {
			t.Fatalf("Register %s: %v", tag, rErr)
		}
		dc, cErr := client.New(client.Options{
			URL:          srv.URL,
			DeviceAPIKey: r.ApiKey,
			HTTPClient:   srv.Client(),
		})
		if cErr != nil {
			t.Fatalf("dev client %s: %v", tag, cErr)
		}
		return r.Device.ID, dc
	}
	devDS, cliDS := registerRaceDevice("ds")
	devDF, cliDF := registerRaceDevice("df")
	devSS, cliSS := registerRaceDevice("ss")

	sub, err := adminCli.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events: []string{
			simp.WebhookEventMessageSent,
			simp.WebhookEventMessageDelivered,
			simp.WebhookEventMessageFailed,
		},
		DeliveryURL:   "https://example.com/pg-race-hook",
		SigningSecret: "pg-race-wh-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	const trials = 200
	recipients200 := make([]string, trials)
	for i := 0; i < trials; i++ {
		recipients200[i] = fmt.Sprintf("+1555200%04d", i)
	}
	tSent := int64(1700000001000)
	tDeliv := int64(1700000002000)
	tFail := int64(1700000003000)
	errCode := "PG_ERR"
	errMsg := "carrier failed"

	// 1(a). 200 trials of concurrent HTTP PATCH /devices/{id}/sms-status: delivered + sent
	dsBatch, err := adminCli.SendSMS(ctx, devDS, simp.SendSMSInput{
		Message:    "pg-ds",
		Recipients: recipients200,
	})
	if err != nil || len(dsBatch.SmsIDs) != trials {
		t.Fatalf("SendSMS ds 200: %+v err=%v", dsBatch, err)
	}
	regressionsDS := 0
	for i := 0; i < trials; i++ {
		smsID := dsBatch.SmsIDs[i]
		start := make(chan struct{})
		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			<-start
			if _, uErr := cliDS.UpdateSMSStatus(ctx, devDS, simp.UpdateSMSStatusInput{
				SmsID: smsID, Status: "delivered", DeliveredAtInMillis: &tDeliv,
			}); uErr != nil {
				t.Errorf("ds trial %d delivered err: %v", i, uErr)
			}
		}()
		go func() {
			defer wg.Done()
			<-start
			if _, uErr := cliDS.UpdateSMSStatus(ctx, devDS, simp.UpdateSMSStatusInput{
				SmsID: smsID, Status: "sent", SentAtInMillis: &tSent,
			}); uErr != nil {
				t.Errorf("ds trial %d sent err: %v", i, uErr)
			}
		}()
		close(start)
		wg.Wait()

		got, gErr := adminCli.GetSMS(ctx, devDS, smsID)
		if gErr != nil {
			t.Fatalf("GetSMS ds %d: %v", i, gErr)
		}
		if got.Status != "delivered" || got.SentAt == nil || got.DeliveredAt == nil || got.FailedAt != nil {
			regressionsDS++
		}
	}
	if regressionsDS != 0 {
		t.Fatalf("Postgres delivered+sent had %d/%d regressions", regressionsDS, trials)
	}

	// 1(b). 200 trials of concurrent HTTP PATCH /devices/{id}/sms-status: delivered + failed
	dfBatch, err := adminCli.SendSMS(ctx, devDF, simp.SendSMSInput{
		Message:    "pg-df",
		Recipients: recipients200,
	})
	if err != nil || len(dfBatch.SmsIDs) != trials {
		t.Fatalf("SendSMS df 200: %+v err=%v", dfBatch, err)
	}
	regressionsDF := 0
	dualTimestampsDF := 0
	multiWebhookDF := 0
	dfSmsIDs := dfBatch.SmsIDs
	for i := 0; i < trials; i++ {
		smsID := dfBatch.SmsIDs[i]
		start := make(chan struct{})
		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			<-start
			if _, uErr := cliDF.UpdateSMSStatus(ctx, devDF, simp.UpdateSMSStatusInput{
				SmsID: smsID, Status: "delivered", DeliveredAtInMillis: &tDeliv,
			}); uErr != nil {
				t.Errorf("df trial %d delivered err: %v", i, uErr)
			}
		}()
		go func() {
			defer wg.Done()
			<-start
			if _, uErr := cliDF.UpdateSMSStatus(ctx, devDF, simp.UpdateSMSStatusInput{
				SmsID: smsID, Status: "failed", FailedAtInMillis: &tFail,
				ErrorCode: &errCode, ErrorMessage: &errMsg,
			}); uErr != nil {
				t.Errorf("df trial %d failed err: %v", i, uErr)
			}
		}()
		close(start)
		wg.Wait()

		got, gErr := adminCli.GetSMS(ctx, devDF, smsID)
		if gErr != nil {
			t.Fatalf("GetSMS df %d: %v", i, gErr)
		}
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
			multiWebhookDF++
		}
	}
	if regressionsDF != 0 || dualTimestampsDF != 0 || multiWebhookDF != 0 {
		t.Fatalf("Postgres delivered+failed: regressions=%d/200 dualTimestamps=%d/200 multiOnEvent=%d/200",
			regressionsDF, dualTimestampsDF, multiWebhookDF)
	}

	// 1(c). 200 trials of concurrent HTTP PATCH /devices/{id}/sms-status: sent + sent
	ssBatch, err := adminCli.SendSMS(ctx, devSS, simp.SendSMSInput{
		Message:    "pg-ss",
		Recipients: recipients200,
	})
	if err != nil || len(ssBatch.SmsIDs) != trials {
		t.Fatalf("SendSMS ss 200: %+v err=%v", ssBatch, err)
	}
	multiWebhookSS := 0
	ssSmsIDs := ssBatch.SmsIDs
	for i := 0; i < trials; i++ {
		smsID := ssBatch.SmsIDs[i]
		start := make(chan struct{})
		var wg sync.WaitGroup
		wg.Add(2)
		for g := 0; g < 2; g++ {
			ts := tSent + int64(g*1000)
			go func(ms int64) {
				defer wg.Done()
				<-start
				if _, uErr := cliSS.UpdateSMSStatus(ctx, devSS, simp.UpdateSMSStatusInput{
					SmsID: smsID, Status: "sent", SentAtInMillis: &ms,
				}); uErr != nil {
					t.Errorf("ss trial %d sent err: %v", i, uErr)
				}
			}(ts)
		}
		close(start)
		wg.Wait()

		onEventMu.Lock()
		evCnt := onEventCounts[smsID]
		onEventMu.Unlock()
		if evCnt != 1 {
			multiWebhookSS++
		}
	}
	if multiWebhookSS != 0 {
		t.Fatalf("Postgres sent+sent emitted duplicate OnEvent in %d/%d trials", multiWebhookSS, trials)
	}

	// Verify Postgres webhook_notifications table has STRICTLY 1 row for each of the 200 DF and 200 SS SMS IDs!
	rows, err := pool.Query(ctx,
		`SELECT sms_id::text, COUNT(*) FROM webhook_notifications WHERE webhook_subscription_id = $1::uuid AND sms_id IS NOT NULL GROUP BY sms_id`,
		sub.ID)
	if err != nil {
		t.Fatalf("query webhook_notifications counts: %v", err)
	}
	pgNotifCounts := make(map[string]int)
	for rows.Next() {
		var sid string
		var cnt int
		if sErr := rows.Scan(&sid, &cnt); sErr != nil {
			rows.Close()
			t.Fatalf("scan count: %v", sErr)
		}
		pgNotifCounts[simp.CanonicalID(sid)] = cnt
	}
	rows.Close()
	for _, id := range dfSmsIDs {
		if pgNotifCounts[id] != 1 {
			t.Fatalf("Postgres DF sms %s expected 1 webhook_notifications row, got %d", id, pgNotifCounts[id])
		}
	}
	for _, id := range ssSmsIDs {
		if pgNotifCounts[id] != 1 {
			t.Fatalf("Postgres SS sms %s expected 1 webhook_notifications row, got %d", id, pgNotifCounts[id])
		}
	}

	// 2. Verify Postgres MMS batch rollup settles on concurrent "sent" reports across siblings!
	mmsRes, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Recipients: []string{"+15553000001", "+15553000002", "+15553000003"},
		Attachments: []simp.MmsAttachmentInput{{
			ContentType: "image/png",
			Data:        base64.StdEncoding.EncodeToString([]byte{0x89, 0x50, 0x4e, 0x47}),
		}},
	})
	if err != nil {
		t.Fatalf("Postgres SendSMS MMS: %v", err)
	}
	initBatch, err := adminCli.GetSmsBatch(ctx, devID, mmsRes.SmsBatchID)
	if err != nil || initBatch.Batch.Status != "pending" {
		t.Fatalf("expected initial Postgres MMS batch pending, got %+v err=%v", initBatch, err)
	}
	var mmsWG sync.WaitGroup
	for _, sid := range mmsRes.SmsIDs {
		mmsWG.Add(1)
		go func(id string) {
			defer mmsWG.Done()
			_, _ = devCli.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
				SmsID: id, Status: "sent", SentAtInMillis: &tSent,
			})
		}(sid)
	}
	mmsWG.Wait()
	doneBatch, err := adminCli.GetSmsBatch(ctx, devID, mmsRes.SmsBatchID)
	if err != nil || doneBatch.Batch.Status != "completed" || doneBatch.Batch.SuccessCount != 3 || doneBatch.Batch.FailureCount != 0 || doneBatch.Batch.CompletedAt == nil {
		t.Fatalf("Postgres concurrent MMS batch rollup mismatch: %+v err=%v", doneBatch, err)
	}

	// 3. Verify PostgresWebhookStore.ClaimDueNotifications FOR UPDATE SKIP LOCKED under 8 concurrent workers!
	pgWh := stores.Webhooks.(*postgres.WebhookStore)
	claimSub, err := stores.Webhooks.CreateSubscription(ctx, simp.NewWebhookSubscription{
		Events:        []string{"signals.status"},
		DeliveryURL:   "https://example.com/pg-skip-locked",
		SigningSecret: "skip-locked-sec",
	})
	if err != nil {
		t.Fatalf("CreateSubscription skip-locked: %v", err)
	}
	nowUTC := time.Now().UTC()
	past := nowUTC.Add(-time.Second)
	const dueTotal = 24
	for i := 0; i < dueTotal; i++ {
		if _, cErr := stores.Webhooks.CreateNotification(ctx, simp.NewWebhookNotification{
			WebhookSubscriptionID: claimSub.ID,
			Event:                 "signals.status",
			Payload:               map[string]any{"idx": i},
			NextDeliveryAttemptAt: &past,
		}); cErr != nil {
			t.Fatalf("CreateNotification %d: %v", i, cErr)
		}
	}

	var claimMu sync.Mutex
	claimedAll := make(map[string]int)
	claimedSub := make(map[string]int)
	var workersWG sync.WaitGroup
	var totalClaimed atomic.Int32
	for w := 0; w < 8; w++ {
		workersWG.Add(1)
		go func() {
			defer workersWG.Done()
			for {
				batch, cErr := pgWh.ClaimDueNotifications(ctx, nowUTC, 10, nowUTC.Add(2*time.Minute))
				if cErr != nil {
					t.Errorf("Postgres ClaimDueNotifications: %v", cErr)
					return
				}
				if len(batch) == 0 {
					return
				}
				totalClaimed.Add(int32(len(batch)))
				claimMu.Lock()
				for _, n := range batch {
					claimedAll[n.ID]++
					if n.WebhookSubscriptionID == claimSub.ID {
						claimedSub[n.ID]++
					}
				}
				claimMu.Unlock()
			}
		}()
	}
	workersWG.Wait()
	if int(totalClaimed.Load()) != len(claimedAll) {
		t.Fatalf("duplicate notifications claimed under SKIP LOCKED: total=%d unique=%d",
			totalClaimed.Load(), len(claimedAll))
	}
	if len(claimedSub) != dueTotal {
		t.Fatalf("expected %d unique claimed notifications for claimSub via SKIP LOCKED, got %d",
			dueTotal, len(claimedSub))
	}
	for id, cnt := range claimedAll {
		if cnt != 1 {
			t.Fatalf("Postgres notification %s claimed %d times (expected 1)", id, cnt)
		}
	}
}

func TestPostgresFairWebhookDeliveryAndFastRefill(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	pool := openTestPool(t)
	stores := postgres.NewStores(pool)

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

	healthyBCh := make(chan struct{}, 8)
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

	subA, err := stores.Webhooks.CreateSubscription(ctx, simp.NewWebhookSubscription{
		Events:        []string{simp.WebhookEventMessageReceived},
		DeliveryURL:   hangSrv.URL,
		SigningSecret: "pg-hang-sub-a-secret",
	})
	if err != nil {
		t.Fatalf("CreateSubscription subA: %v", err)
	}
	subB, err := stores.Webhooks.CreateSubscription(ctx, simp.NewWebhookSubscription{
		Events:        []string{simp.WebhookEventMessageReceived},
		DeliveryURL:   healthyBSrv.URL,
		SigningSecret: "pg-healthy-sub-b-secret",
	})
	if err != nil {
		t.Fatalf("CreateSubscription subB: %v", err)
	}
	subC, err := stores.Webhooks.CreateSubscription(ctx, simp.NewWebhookSubscription{
		Events:        []string{simp.WebhookEventMessageReceived},
		DeliveryURL:   healthyCSrv.URL,
		SigningSecret: "pg-healthy-sub-c-secret",
	})
	if err != nil {
		t.Fatalf("CreateSubscription subC: %v", err)
	}

	// 1. Queue 80 due webhooks for hanging Subscriber A (10s stall per POST).
	past := time.Now().UTC().Add(-2 * time.Second)
	for i := 0; i < 80; i++ {
		if _, err := stores.Webhooks.CreateNotification(ctx, simp.NewWebhookNotification{
			WebhookSubscriptionID: subA.ID,
			Event:                 simp.WebhookEventMessageReceived,
			Payload:               map[string]any{"event": simp.WebhookEventMessageReceived, "seq": i},
			NextDeliveryAttemptAt: &past,
		}); err != nil {
			t.Fatalf("CreateNotification subA %d: %v", i, err)
		}
	}

	stopDelivery := simp.StartWebhookDelivery(ctx, stores.Webhooks, 1*time.Second)
	defer stopDelivery()

	// 2. 100ms later, queue 1 due webhook for healthy Subscriber B; verify it arrives in < 2.5s (not 90s!).
	time.Sleep(100 * time.Millisecond)
	bStart := time.Now()
	nowB := time.Now().UTC().Add(-time.Millisecond)
	notifB, err := stores.Webhooks.CreateNotification(ctx, simp.NewWebhookNotification{
		WebhookSubscriptionID: subB.ID,
		Event:                 simp.WebhookEventMessageReceived,
		Payload:               map[string]any{"event": simp.WebhookEventMessageReceived, "healthy": "B"},
		NextDeliveryAttemptAt: &nowB,
	})
	if err != nil {
		t.Fatalf("CreateNotification subB: %v", err)
	}

	select {
	case <-healthyBCh:
		if elapsed := time.Since(bStart); elapsed >= 2500*time.Millisecond {
			t.Fatalf("Subscriber B webhook delayed too long behind hanging Subscriber A: %v", elapsed)
		}
	case <-time.After(2500 * time.Millisecond):
		t.Fatal("timed out (>= 2.5s) waiting for healthy Subscriber B webhook while Subscriber A had 80 hanging rows")
	}

	// Confirm Subscriber B's notification row is marked delivered in PostgreSQL.
	deadlineB := time.Now().Add(time.Second)
	for {
		pageB, lErr := stores.Webhooks.ListNotifications(ctx, simp.ListNotificationsOptions{
			WebhookSubscriptionID: subB.ID,
			Page:                  1,
			Limit:                 10,
		})
		if lErr != nil {
			t.Fatalf("ListNotifications subB: %v", lErr)
		}
		if len(pageB.Data) == 1 && pageB.Data[0].ID == notifB.ID && pageB.Data[0].DeliveredAt != nil {
			break
		}
		if time.Now().After(deadlineB) {
			t.Fatalf("expected subB notification to be marked delivered, got %+v", pageB.Data)
		}
		time.Sleep(15 * time.Millisecond)
	}

	// 3. Queue 120 due rows for healthy Subscriber C while Subscriber A is STILL stalling 4 slots;
	//    verify all 120 rows drain in < 2s via fast refillCh!
	nowC := time.Now().UTC().Add(-time.Second)
	for i := 0; i < 120; i++ {
		if _, err := stores.Webhooks.CreateNotification(ctx, simp.NewWebhookNotification{
			WebhookSubscriptionID: subC.ID,
			Event:                 simp.WebhookEventMessageReceived,
			Payload:               map[string]any{"event": simp.WebhookEventMessageReceived, "idx": i},
			NextDeliveryAttemptAt: &nowC,
		}); err != nil {
			t.Fatalf("CreateNotification subC %d: %v", i, err)
		}
	}
	cStart := time.Now()
	select {
	case <-healthyCDone:
		if elapsed := time.Since(cStart); elapsed >= 2*time.Second {
			t.Fatalf("120 healthy webhooks took %v (expected < 2s via fast refill)", elapsed)
		}
	case <-time.After(2 * time.Second):
		t.Fatalf("timed out (>= 2s) draining 120 healthy webhooks; only delivered %d/120", healthyCCount.Load())
	}
}

func TestPostgresExpiredSmsAndMmsCommandReconciliation(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	pool := openTestPool(t)
	stores := postgres.NewStores(pool)
	state := postgres.NewStateStore(pool)

	var failedEvents atomic.Int32
	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "pg-expired-sms-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-expired-sms",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-fcm-exp"}, nil
			},
		},
		OnEvent: func(_ context.Context, event string, _ simp.Sms) error {
			if event == simp.WebhookEventMessageFailed {
				failedEvents.Add(1)
			}
			return nil
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()
	srv := httptest.NewServer(gw)
	defer srv.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-expired-sms-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-exp-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	devCli, err := client.New(client.Options{
		URL:          srv.URL,
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("dev client.New: %v", err)
	}

	sub, err := adminCli.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{simp.WebhookEventMessageFailed},
		DeliveryURL:   "https://example.com/pg-expired-sms",
		SigningSecret: "pg-expired-sms-wh-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	// 1. Single-recipient SMS whose sms.send command expires in PostgreSQL simp_state.
	smsSendRes, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "expiring postgres sms",
		Recipients: []string{"+15550001111"},
	})
	if err != nil || len(smsSendRes.SmsIDs) != 1 {
		t.Fatalf("SendSMS: %+v err=%v", smsSendRes, err)
	}
	expiredSmsID := smsSendRes.SmsIDs[0]
	expiredCmdID := smsSendRes.Fcm.Responses[0].MessageID

	// 2. Two-recipient SMS batch where recipient #0 already reported "sent" before command expiry,
	//    while recipient #1 remains "pending" and expires.
	mixedRes, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "mixed sent and expiring",
		Recipients: []string{"+15550002221", "+15550002222"},
	})
	if err != nil || len(mixedRes.SmsIDs) != 2 {
		t.Fatalf("SendSMS mixed: %+v err=%v", mixedRes, err)
	}
	sentMs := time.Now().UnixMilli()
	if _, err := devCli.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
		SmsID:          mixedRes.SmsIDs[0],
		SmsBatchID:     &mixedRes.SmsBatchID,
		Status:         "sent",
		SentAtInMillis: &sentMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus sent: %v", err)
	}

	// 3. Single-recipient MMS whose mms.send command also expires.
	attName := "dot.png"
	mmsRes, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "expiring postgres mms",
		Recipients: []string{"+15550003333"},
		Attachments: []simp.MmsAttachmentInput{{
			ContentType: "image/png",
			Name:        &attName,
			Data:        base64.StdEncoding.EncodeToString([]byte{0x89, 0x50, 0x4e, 0x47}),
		}},
	})
	if err != nil || len(mmsRes.SmsIDs) != 1 {
		t.Fatalf("SendSMS MMS: %+v err=%v", mmsRes, err)
	}

	// Age all queued commands in PostgreSQL simp_state so expiresAt <= now.
	expiredAtMs := time.Now().Add(-5 * time.Second).UnixMilli()
	if err := state.Transact(ctx, "device:"+simp.CanonicalID(devID), func(raw map[string]any) error {
		cmds, _ := raw["commands"].([]any)
		for _, item := range cmds {
			if cm, ok := item.(map[string]any); ok {
				cm["expiresAt"] = expiredAtMs
			}
		}
		return nil
	}); err != nil {
		t.Fatalf("age commands in simp_state: %v", err)
	}

	// Fire 8 concurrent readers across GET /sms, GET /sms-batch, GET /messages, and GET /commands/{id}!
	var readWG sync.WaitGroup
	for i := 0; i < 8; i++ {
		readWG.Add(1)
		go func(idx int) {
			defer readWG.Done()
			switch idx % 4 {
			case 0:
				_, _ = adminCli.GetSMS(ctx, devID, expiredSmsID)
			case 1:
				_, _ = adminCli.GetSmsBatch(ctx, devID, smsSendRes.SmsBatchID)
			case 2:
				_, _ = adminCli.GetMessages(ctx, devID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 20})
			case 3:
				_, _ = adminCli.GetCommand(ctx, devID, expiredCmdID)
			}
		}(i)
	}
	readWG.Wait()

	// Verify SMS #1 and its batch rolled up to failed with COMMAND_EXPIRED.
	gotSms, err := adminCli.GetSMS(ctx, devID, expiredSmsID)
	if err != nil {
		t.Fatalf("GetSMS expired: %v", err)
	}
	if gotSms.Status != "failed" ||
		gotSms.ErrorCode == nil || *gotSms.ErrorCode != "COMMAND_EXPIRED" ||
		gotSms.ErrorMessage == nil || *gotSms.ErrorMessage != "SMS command expired before device dispatch" ||
		gotSms.FailedAt == nil || gotSms.FailedAt.UnixMilli() != expiredAtMs {
		t.Fatalf("unexpected reconciled SMS: %+v", gotSms)
	}
	gotBatch1, err := adminCli.GetSmsBatch(ctx, devID, smsSendRes.SmsBatchID)
	if err != nil {
		t.Fatalf("GetSmsBatch 1: %v", err)
	}
	if gotBatch1.Batch.Status != "failed" || gotBatch1.Batch.FailureCount != 1 || gotBatch1.Batch.SuccessCount != 0 || gotBatch1.Batch.CompletedAt == nil {
		t.Fatalf("unexpected reconciled SmsBatch 1: %+v", gotBatch1.Batch)
	}

	// Verify already-"sent" sibling #0 was NOT overwritten to failed, while pending sibling #1 failed.
	gotMixedBatch, err := adminCli.GetSmsBatch(ctx, devID, mixedRes.SmsBatchID)
	if err != nil {
		t.Fatalf("GetSmsBatch mixed: %v", err)
	}
	gotSentSib, err := adminCli.GetSMS(ctx, devID, mixedRes.SmsIDs[0])
	if err != nil || gotSentSib.Status != "sent" {
		t.Fatalf("expected already-sent sibling to stay sent, got %+v err=%v", gotSentSib, err)
	}
	gotExpSib, err := adminCli.GetSMS(ctx, devID, mixedRes.SmsIDs[1])
	if err != nil || gotExpSib.Status != "failed" || gotExpSib.ErrorCode == nil || *gotExpSib.ErrorCode != "COMMAND_EXPIRED" {
		t.Fatalf("expected pending sibling to fail with COMMAND_EXPIRED, got %+v err=%v", gotExpSib, err)
	}
	if gotMixedBatch.Batch.FailureCount != 1 {
		t.Fatalf("expected mixed batch FailureCount == 1, got %+v", gotMixedBatch.Batch)
	}

	// Verify MMS command also transitioned to failed with COMMAND_EXPIRED.
	gotMmsBatch, err := adminCli.GetSmsBatch(ctx, devID, mmsRes.SmsBatchID)
	if err != nil {
		t.Fatalf("GetSmsBatch MMS: %v", err)
	}
	if gotMmsBatch.Batch.Status != "failed" || gotMmsBatch.Batch.FailureCount != 1 || len(gotMmsBatch.Messages) != 1 || gotMmsBatch.Messages[0].Status != "failed" {
		t.Fatalf("unexpected reconciled MMS batch: %+v", gotMmsBatch)
	}

	// Verify CommandRecord status is "expired" and wire JSON never leaks smsExpiredReconciled.
	var rawCmd json.RawMessage
	if err := adminCli.Request(ctx, http.MethodGet, "devices/"+devID+"/commands/"+expiredCmdID, nil, nil, &rawCmd); err != nil {
		t.Fatalf("raw GET /commands/{id}: %v", err)
	}
	if bytes.Contains(rawCmd, []byte("smsExpiredReconciled")) {
		t.Fatalf("wire CommandRecord leaked internal smsExpiredReconciled field: %s", string(rawCmd))
	}
	gotCmd, err := adminCli.GetCommand(ctx, devID, expiredCmdID)
	if err != nil || gotCmd.Status != "expired" {
		t.Fatalf("expected command status expired, got %+v err=%v", gotCmd, err)
	}

	// Verify FindUnreconciledExpiredSms now returns 0 items (reconciled flag persisted in simp_state).
	remRefs, err := gw.Control.FindUnreconciledExpiredSms(ctx, devID)
	if err != nil || len(remRefs) != 0 {
		t.Fatalf("expected 0 unreconciled expired SMS commands after reconciliation, got %+v err=%v", remRefs, err)
	}

	// Exactly 3 pending messages expired (expiredSmsID + mixedRes.SmsIDs[1] + mmsRes.SmsIDs[0]) -> 3 message.failed webhooks!
	notifs, err := adminCli.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageFailed,
		Page:                  1,
		Limit:                 20,
	})
	if err != nil {
		t.Fatalf("ListWebhookNotifications: %v", err)
	}
	if notifs.Meta.Total != 3 || len(notifs.Data) != 3 || failedEvents.Load() != 3 {
		t.Fatalf("expected exactly 3 message.failed webhooks and 3 OnEvent calls (no duplicates), got webhooks=%d onEvent=%d",
			notifs.Meta.Total, failedEvents.Load())
	}
}

func TestPostgresWebSocketHelloGateCommandOrdering(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	pool := openTestPool(t)
	stores := postgres.NewStores(pool)
	state := postgres.NewStateStore(pool)

	var wakes atomic.Int32
	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "pg-ws-hello-gate-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-ws-hello-gate",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				wakes.Add(1)
				return simp.FcmResponseItem{Success: true, MessageID: "pg-wake-gate"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()
	srv := httptest.NewServer(gw)
	defer srv.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-ws-hello-gate-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-gate-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	keyHash := simp.HashApiKey(reg.ApiKey)
	devCli, err := client.New(client.Options{
		URL:          srv.URL,
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("dev client.New: %v", err)
	}

	// 1. Connect WS before hello -> SendSMS pushes 0 frames until hello!
	preWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("OpenWebSocket preWS: %v", err)
	}
	wakes.Store(0)
	send1, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "pg-pre-hello-1",
		Recipients: []string{"+15559000001"},
	})
	if err != nil {
		t.Fatalf("SendSMS 1: %v", err)
	}
	if wakes.Load() != 1 {
		t.Fatalf("expected FCM wake when control WS has not completed hello/ready, got %d", wakes.Load())
	}
	_ = preWS.SetReadDeadline(time.Now().Add(120 * time.Millisecond))
	_, unexpected, rErr := preWS.ReadMessage()
	var netErr net.Error
	if !errors.As(rErr, &netErr) || !netErr.Timeout() {
		t.Fatalf("expected 0 frames before hello on Postgres gateway, got frame=%s err=%v", string(unexpected), rErr)
	}
	_ = preWS.Close()

	// 2. Fresh WS: call SendSMS while connected before hello, then send hello -> ready arrives strictly before commands!
	ctrlWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("OpenWebSocket ctrlWS: %v", err)
	}
	defer ctrlWS.Close()

	send2, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "pg-pre-hello-2",
		Recipients: []string{"+15559000002"},
	})
	if err != nil {
		t.Fatalf("SendSMS 2: %v", err)
	}
	time.Sleep(80 * time.Millisecond)

	if err := ctrlWS.WriteJSON(map[string]any{
		"kind":         "hello",
		"capabilities": []string{"sms"},
		"health":       map[string]any{},
	}); err != nil {
		t.Fatalf("write hello: %v", err)
	}
	_ = ctrlWS.SetReadDeadline(time.Now().Add(3 * time.Second))
	var first map[string]any
	if err := ctrlWS.ReadJSON(&first); err != nil {
		t.Fatalf("read first frame: %v", err)
	}
	if first["kind"] != "ready" {
		t.Fatalf("expected ready strictly before command, got %+v", first)
	}

	seen := make(map[string]bool)
	for i := 0; i < 2; i++ {
		var del simp.CommandDelivery
		if err := ctrlWS.ReadJSON(&del); err != nil {
			t.Fatalf("read command %d: %v", i, err)
		}
		if del.Kind != "command" {
			t.Fatalf("expected command frame, got %+v", del)
		}
		cmd, vErr := simp.VerifyCommandDelivery(del, keyHash)
		if vErr != nil {
			t.Fatalf("VerifyCommandDelivery: %v", vErr)
		}
		sid, _ := cmd.Params["smsId"].(string)
		seen[sid] = true
	}
	if !seen[send1.SmsIDs[0]] || !seen[send2.SmsIDs[0]] {
		t.Fatalf("expected both SMS commands after ready, got %+v", seen)
	}
}

func TestPostgresCommandResultFailedAndIndeterminateSmsReconciliation(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	pool := openTestPool(t)
	stores := postgres.NewStores(pool)
	state := postgres.NewStateStore(pool)

	var failedEvents atomic.Int32
	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "pg-cmd-result-reconcile-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-cmd-result-reconcile",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-fcm-res"}, nil
			},
		},
		OnEvent: func(_ context.Context, event string, _ simp.Sms) error {
			if event == simp.WebhookEventMessageFailed {
				failedEvents.Add(1)
			}
			return nil
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()

	var fakeNow atomic.Int64
	fakeNow.Store(time.Now().UnixMilli())
	gw.Control.Now = func() int64 { return fakeNow.Load() }

	srv := httptest.NewServer(gw)
	defer srv.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-cmd-result-reconcile-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-res-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	devCli, err := client.New(client.Options{
		URL:          srv.URL,
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("dev client.New: %v", err)
	}

	sub, err := adminCli.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{simp.WebhookEventMessageFailed},
		DeliveryURL:   "https://example.com/pg-cmd-failed",
		SigningSecret: "pg-cmd-failed-wh-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	// 1. Mixed 2-recipient SMS batch + 1 MMS completed with status:"failed":
	//    already-sent sibling preserved; pending SMS & pending MMS transition immediately to COMMAND_FAILED!
	mixedRes, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "pg-mixed-cmd-failed",
		Recipients: []string{"+15559100001", "+15559100002"},
	})
	if err != nil || len(mixedRes.SmsIDs) != 2 {
		t.Fatalf("SendSMS mixed: %+v err=%v", mixedRes, err)
	}
	sentMs := fakeNow.Load()
	if _, err := devCli.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
		SmsID:          mixedRes.SmsIDs[0],
		SmsBatchID:     &mixedRes.SmsBatchID,
		Status:         "sent",
		SentAtInMillis: &sentMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus sent: %v", err)
	}
	if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
		"commandId": mixedRes.Fcm.Responses[0].MessageID,
		"status":    "failed",
		"error":     "late failure on sent row",
	}, nil); err != nil {
		t.Fatalf("POST /results mixed[0]: %v", err)
	}
	if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
		"commandId": mixedRes.Fcm.Responses[1].MessageID,
		"status":    "failed",
		"error":     "  Carrier radio error  ",
	}, nil); err != nil {
		t.Fatalf("POST /results mixed[1]: %v", err)
	}

	mmsRes, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "pg-mms-cmd-failed",
		Recipients: []string{"+15559100003"},
		Attachments: []simp.MmsAttachmentInput{{
			ContentType: "image/png",
			Data:        base64.StdEncoding.EncodeToString([]byte{0x89, 0x50, 0x4e, 0x47}),
		}},
	})
	if err != nil {
		t.Fatalf("SendSMS MMS: %v", err)
	}
	if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
		"commandId": mmsRes.Fcm.Responses[0].MessageID,
		"status":    "failed",
	}, nil); err != nil {
		t.Fatalf("POST /results mms: %v", err)
	}

	gotSent, err := adminCli.GetSMS(ctx, devID, mixedRes.SmsIDs[0])
	if err != nil || gotSent.Status != "sent" || gotSent.ErrorCode != nil {
		t.Fatalf("expected already-sent Postgres SMS preserved, got %+v err=%v", gotSent, err)
	}
	gotFailedSms, err := adminCli.GetSMS(ctx, devID, mixedRes.SmsIDs[1])
	if err != nil || gotFailedSms.Status != "failed" ||
		gotFailedSms.ErrorCode == nil || *gotFailedSms.ErrorCode != "COMMAND_FAILED" ||
		gotFailedSms.ErrorMessage == nil || *gotFailedSms.ErrorMessage != "Carrier radio error" {
		t.Fatalf("expected pending Postgres SMS failed with COMMAND_FAILED, got %+v err=%v", gotFailedSms, err)
	}
	gotMixedBatch, err := adminCli.GetSmsBatch(ctx, devID, mixedRes.SmsBatchID)
	if err != nil || gotMixedBatch.Batch.FailureCount != 1 || gotMixedBatch.Batch.SuccessCount != 0 {
		t.Fatalf("unexpected Postgres mixed batch rollup while sibling #0 sent: %+v err=%v", gotMixedBatch, err)
	}
	if _, err := devCli.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
		SmsID:               mixedRes.SmsIDs[0],
		SmsBatchID:          &mixedRes.SmsBatchID,
		Status:              "delivered",
		DeliveredAtInMillis: &sentMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus delivered mixed[0]: %v", err)
	}
	gotMixedBatchDone, err := adminCli.GetSmsBatch(ctx, devID, mixedRes.SmsBatchID)
	if err != nil || gotMixedBatchDone.Batch.Status != "completed" || gotMixedBatchDone.Batch.SuccessCount != 1 || gotMixedBatchDone.Batch.FailureCount != 1 {
		t.Fatalf("unexpected Postgres mixed batch final rollup: %+v err=%v", gotMixedBatchDone, err)
	}
	gotFailedMms, err := adminCli.GetSMS(ctx, devID, mmsRes.SmsIDs[0])
	if err != nil || gotFailedMms.Status != "failed" ||
		gotFailedMms.ErrorCode == nil || *gotFailedMms.ErrorCode != "COMMAND_FAILED" ||
		gotFailedMms.ErrorMessage == nil || *gotFailedMms.ErrorMessage != "Device failed to execute SMS command" {
		t.Fatalf("expected pending Postgres MMS failed with COMMAND_FAILED, got %+v err=%v", gotFailedMms, err)
	}

	// 2. status:"indeterminate": stays pending before expiresAt (accepting "delivered" on indet1),
	//    transitions indet2 to COMMAND_INDETERMINATE after expiresAt while keeping CommandRecord.Status == "indeterminate"!
	indet1, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "pg-indet-delivered",
		Recipients: []string{"+15559100004"},
	})
	if err != nil {
		t.Fatalf("SendSMS indet1: %v", err)
	}
	indet2, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "pg-indet-expired",
		Recipients: []string{"+15559100005"},
	})
	if err != nil {
		t.Fatalf("SendSMS indet2: %v", err)
	}
	indet1CmdID := indet1.Fcm.Responses[0].MessageID
	indet2CmdID := indet2.Fcm.Responses[0].MessageID

	if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
		"commandId": indet1CmdID,
		"status":    "indeterminate",
	}, nil); err != nil {
		t.Fatalf("POST /results indet1: %v", err)
	}
	if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
		"commandId": indet2CmdID,
		"status":    "indeterminate",
	}, nil); err != nil {
		t.Fatalf("POST /results indet2: %v", err)
	}

	pre1, err := adminCli.GetSMS(ctx, devID, indet1.SmsIDs[0])
	if err != nil || pre1.Status != "pending" {
		t.Fatalf("expected indet1 pending before expiresAt, got %+v err=%v", pre1, err)
	}
	pre2, err := adminCli.GetSMS(ctx, devID, indet2.SmsIDs[0])
	if err != nil || pre2.Status != "pending" {
		t.Fatalf("expected indet2 pending before expiresAt, got %+v err=%v", pre2, err)
	}

	delivMs := fakeNow.Load() + 1000
	if _, err := devCli.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
		SmsID:               indet1.SmsIDs[0],
		SmsBatchID:          &indet1.SmsBatchID,
		Status:              "delivered",
		DeliveredAtInMillis: &delivMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus delivered on indet1: %v", err)
	}

	fakeNow.Add(86_400_000 + 2000)

	post1, err := adminCli.GetSMS(ctx, devID, indet1.SmsIDs[0])
	if err != nil || post1.Status != "delivered" {
		t.Fatalf("expected indet1 to stay delivered after expiresAt, got %+v err=%v", post1, err)
	}
	post2, err := adminCli.GetSMS(ctx, devID, indet2.SmsIDs[0])
	if err != nil || post2.Status != "failed" ||
		post2.ErrorCode == nil || *post2.ErrorCode != "COMMAND_INDETERMINATE" ||
		post2.ErrorMessage == nil || *post2.ErrorMessage != "SMS command outcome was indeterminate and no status was reported before expiry" {
		t.Fatalf("expected indet2 COMMAND_INDETERMINATE after expiresAt, got %+v err=%v", post2, err)
	}
	post2Batch, err := adminCli.GetSmsBatch(ctx, devID, indet2.SmsBatchID)
	if err != nil || post2Batch.Batch.Status != "failed" || post2Batch.Batch.FailureCount != 1 {
		t.Fatalf("expected indet2 batch failed, got %+v err=%v", post2Batch, err)
	}

	gotCmd1, err := adminCli.GetCommand(ctx, devID, indet1CmdID)
	if err != nil || gotCmd1.Status != "indeterminate" {
		t.Fatalf("expected Postgres CommandRecord.Status == indeterminate on indet1, got %+v err=%v", gotCmd1, err)
	}
	gotCmd2, err := adminCli.GetCommand(ctx, devID, indet2CmdID)
	if err != nil || gotCmd2.Status != "indeterminate" {
		t.Fatalf("expected Postgres CommandRecord.Status == indeterminate on indet2, got %+v err=%v", gotCmd2, err)
	}
	gotFailedCmd, err := adminCli.GetCommand(ctx, devID, mixedRes.Fcm.Responses[1].MessageID)
	if err != nil || gotFailedCmd.Status != "failed" {
		t.Fatalf("expected Postgres CommandRecord.Status == failed preserved, got %+v err=%v", gotFailedCmd, err)
	}

	notifs, err := adminCli.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageFailed,
		Page:                  1,
		Limit:                 20,
	})
	if err != nil || notifs.Meta.Total != 3 || failedEvents.Load() != 3 {
		t.Fatalf("expected strictly 3 message.failed webhooks (mixed[1] + mms + indet2), got webhooks=%d onEvent=%d err=%v",
			notifs.Meta.Total, failedEvents.Load(), err)
	}
}

func TestPostgresMultiHangingSubscribersWebhookConcurrency(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	pool := openTestPool(t)
	stores := postgres.NewStores(pool)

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

	subHang1, err := stores.Webhooks.CreateSubscription(ctx, simp.NewWebhookSubscription{
		Events:        []string{simp.WebhookEventMessageReceived},
		DeliveryURL:   hangSrv1.URL,
		SigningSecret: "pg-multi-hang-1",
	})
	if err != nil {
		t.Fatalf("CreateSubscription subHang1: %v", err)
	}
	subHang2, err := stores.Webhooks.CreateSubscription(ctx, simp.NewWebhookSubscription{
		Events:        []string{simp.WebhookEventMessageReceived},
		DeliveryURL:   hangSrv2.URL,
		SigningSecret: "pg-multi-hang-2",
	})
	if err != nil {
		t.Fatalf("CreateSubscription subHang2: %v", err)
	}
	subHealthy, err := stores.Webhooks.CreateSubscription(ctx, simp.NewWebhookSubscription{
		Events:        []string{simp.WebhookEventMessageReceived},
		DeliveryURL:   healthySrv.URL,
		SigningSecret: "pg-multi-healthy",
	})
	if err != nil {
		t.Fatalf("CreateSubscription subHealthy: %v", err)
	}

	past := time.Now().UTC().Add(-2 * time.Second)
	for i := 0; i < 50; i++ {
		if _, err := stores.Webhooks.CreateNotification(ctx, simp.NewWebhookNotification{
			WebhookSubscriptionID: subHang1.ID,
			Event:                 simp.WebhookEventMessageReceived,
			Payload:               map[string]any{"sub": "hang1", "seq": i},
			NextDeliveryAttemptAt: &past,
		}); err != nil {
			t.Fatalf("CreateNotification subHang1 %d: %v", i, err)
		}
		if _, err := stores.Webhooks.CreateNotification(ctx, simp.NewWebhookNotification{
			WebhookSubscriptionID: subHang2.ID,
			Event:                 simp.WebhookEventMessageReceived,
			Payload:               map[string]any{"sub": "hang2", "seq": i},
			NextDeliveryAttemptAt: &past,
		}); err != nil {
			t.Fatalf("CreateNotification subHang2 %d: %v", i, err)
		}
	}
	for i := 0; i < healthyTotal; i++ {
		if _, err := stores.Webhooks.CreateNotification(ctx, simp.NewWebhookNotification{
			WebhookSubscriptionID: subHealthy.ID,
			Event:                 simp.WebhookEventMessageReceived,
			Payload:               map[string]any{"sub": "healthy", "seq": i},
			NextDeliveryAttemptAt: &past,
		}); err != nil {
			t.Fatalf("CreateNotification subHealthy %d: %v", i, err)
		}
	}

	start := time.Now()
	stop := simp.StartWebhookDelivery(ctx, stores.Webhooks, 500*time.Millisecond)
	defer stop()

	select {
	case <-healthyDone:
		if elapsed := time.Since(start); elapsed >= 2500*time.Millisecond {
			t.Fatalf("Postgres 40 healthy rows took %v (>= 2.5s) behind 2 hanging subscribers", elapsed)
		}
	case <-time.After(2500 * time.Millisecond):
		t.Fatalf("Postgres timed out (>= 2.5s) draining 40 healthy rows behind 2 hanging subscribers (%d/40 delivered)",
			healthyDelivered.Load())
	}

	deadline := time.Now().Add(time.Second)
	for {
		var deliveredCount int
		if qErr := pool.QueryRow(ctx,
			`SELECT COUNT(*) FROM webhook_notifications WHERE webhook_subscription_id = $1::uuid AND delivered_at IS NOT NULL`,
			subHealthy.ID,
		).Scan(&deliveredCount); qErr != nil {
			t.Fatalf("query deliveredCount: %v", qErr)
		}
		if deliveredCount == healthyTotal {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("expected %d delivered Postgres rows for subHealthy, got %d", healthyTotal, deliveredCount)
		}
		time.Sleep(15 * time.Millisecond)
	}
}

type pgFaultStateStore struct {
	base                    *postgres.StateStore
	commitThenFailNextWrite atomic.Bool
	failPreCommitWrites     atomic.Int32
	outageActive            atomic.Bool
}

func (s *pgFaultStateStore) Transact(ctx context.Context, key string, mutate func(state map[string]any) error) error {
	if strings.HasPrefix(key, "device:") {
		if s.outageActive.Load() {
			return errors.New("simulated PostgreSQL connection outage")
		}
		// Probe whether callback is a read-only verification rollback vs a write transaction.
		isReadOnly := false
		_ = s.base.Read(ctx, key, func(snap map[string]any) error {
			if mutate(snap) != nil {
				isReadOnly = true
			}
			return nil
		})
		if !isReadOnly {
			for {
				rem := s.failPreCommitWrites.Load()
				if rem <= 0 {
					break
				}
				if s.failPreCommitWrites.CompareAndSwap(rem, rem-1) {
					return errors.New("simulated PostgreSQL connection drop before COMMIT")
				}
			}
			if s.commitThenFailNextWrite.CompareAndSwap(true, false) {
				if err := s.base.Transact(ctx, key, mutate); err != nil {
					return err
				}
				return errors.New("simulated lost COMMIT reply after PostgreSQL committed simp_state")
			}
		}
	}
	return s.base.Transact(ctx, key, mutate)
}

func (s *pgFaultStateStore) Read(ctx context.Context, key string, view func(state map[string]any) error) error {
	if strings.HasPrefix(key, "device:") && s.outageActive.Load() {
		return errors.New("simulated PostgreSQL connection outage on Read")
	}
	return s.base.Read(ctx, key, view)
}

type pgFaultDeviceStore struct {
	*postgres.DeviceStore
	failIncrementSentRemaining atomic.Int32
	incrementSentCalls         atomic.Int32
}

func (d *pgFaultDeviceStore) IncrementSentCount(ctx context.Context, id string, by int) error {
	d.incrementSentCalls.Add(1)
	for {
		rem := d.failIncrementSentRemaining.Load()
		if rem <= 0 {
			break
		}
		if d.failIncrementSentRemaining.CompareAndSwap(rem, rem-1) {
			return errors.New("simulated PostgreSQL drop on IncrementSentCount")
		}
	}
	return d.DeviceStore.IncrementSentCount(ctx, id, by)
}

type pgFaultInboundSmsStore struct {
	*postgres.SmsStore
	commitInboundThenFail    atomic.Bool
	commitInboundThenFailGet atomic.Bool
	failGetByIDRemaining     atomic.Int32
}

func (s *pgFaultInboundSmsStore) CanEnqueueWebhooksWith(webhooks simp.WebhookStore) bool {
	return s.SmsStore.CanEnqueueWebhooksWith(webhooks)
}

func (s *pgFaultInboundSmsStore) ReceiveInboundSMS(ctx context.Context, params simp.ReceiveInboundSmsParams) (simp.ReceiveInboundSmsOutcome, error) {
	if s.commitInboundThenFailGet.CompareAndSwap(true, false) {
		if _, err := s.SmsStore.ReceiveInboundSMS(ctx, params); err != nil {
			return simp.ReceiveInboundSmsOutcome{}, err
		}
		s.failGetByIDRemaining.Store(2)
		return simp.ReceiveInboundSmsOutcome{}, errors.New("simulated lost COMMIT reply + brief outage")
	}
	if s.commitInboundThenFail.CompareAndSwap(true, false) {
		if _, err := s.SmsStore.ReceiveInboundSMS(ctx, params); err != nil {
			return simp.ReceiveInboundSmsOutcome{}, err
		}
		return simp.ReceiveInboundSmsOutcome{}, errors.New("simulated lost COMMIT reply on ReceiveInboundSMS")
	}
	return s.SmsStore.ReceiveInboundSMS(ctx, params)
}

func (s *pgFaultInboundSmsStore) GetByID(ctx context.Context, id string) (*simp.Sms, error) {
	for {
		rem := s.failGetByIDRemaining.Load()
		if rem <= 0 {
			break
		}
		if s.failGetByIDRemaining.CompareAndSwap(rem, rem-1) {
			return nil, errors.New("simulated transient PostgreSQL GetByID outage")
		}
	}
	return s.SmsStore.GetByID(ctx, id)
}

func TestPostgresLostCommitDispatchRecoveryIndeterminate500AndIncrementSentResilience(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()

	pool := openTestPool(t)
	rawStores := postgres.NewStores(pool)
	faultDevices := &pgFaultDeviceStore{DeviceStore: rawStores.Devices.(*postgres.DeviceStore)}
	faultState := &pgFaultStateStore{base: postgres.NewStateStore(pool)}

	var wakes atomic.Int32
	var failedEvents atomic.Int32
	gw, err := gateway.New(gateway.Config{
		Stores: simp.Stores{
			Devices:  faultDevices,
			Sms:      rawStores.Sms,
			Webhooks: rawStores.Webhooks,
		},
		State:        faultState,
		ServerSecret: "pg-lost-commit-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-lost-commit",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				wakes.Add(1)
				return simp.FcmResponseItem{Success: true, MessageID: "pg-wake-ok"}, nil
			},
		},
		OnEvent: func(_ context.Context, event string, _ simp.Sms) error {
			if event == simp.WebhookEventMessageFailed {
				failedEvents.Add(1)
			}
			return nil
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()

	var fakeNow atomic.Int64
	fakeNow.Store(time.Now().UnixMilli())
	gw.Control.Now = func() int64 { return fakeNow.Load() }

	srv := httptest.NewServer(gw)
	defer srv.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-lost-commit-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New admin: %v", err)
	}

	enr, err := adminCli.Enroll(ctx, []simp.Scope{simp.ScopeSMS})
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	pubCli, err := client.New(client.Options{URL: srv.URL, HTTPClient: srv.Client()})
	if err != nil {
		t.Fatalf("client.New pub: %v", err)
	}
	reg, err := pubCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-lost-commit-fcm"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	devCli, err := client.New(client.Options{
		URL:          srv.URL,
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New dev: %v", err)
	}

	sub, err := adminCli.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{simp.WebhookEventMessageFailed, simp.WebhookEventMessageDelivered},
		DeliveryURL:   "https://example.com/pg-lost-commit-hook",
		SigningSecret: "pg-lost-commit-wh-sec",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	// 1. Simulated lost-COMMIT reply on SubmitBatch: commits device:<id> in Postgres simp_state,
	//    then returns connection error -> SendSMS recovers via locked SELECT FOR UPDATE read-back,
	//    wakes the offline device, returns 200 OK, and leaves 0 falsely failed SMS rows!
	wakesBefore := wakes.Load()
	faultState.commitThenFailNextWrite.Store(true)
	lostCommitRes, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Recipients: []string{"+15557000001", "+15557000002"},
		Message:    "lost-commit-recovered",
	})
	if err != nil {
		t.Fatalf("SendSMS on simulated lost COMMIT should recover with 200 OK, got err=%v", err)
	}
	if lostCommitRes.Fcm.SuccessCount != 2 || len(lostCommitRes.SmsIDs) != 2 {
		t.Fatalf("unexpected lost-commit SendSMS result: %+v", lostCommitRes)
	}
	// Wait briefly for async FCM wake dispatch triggered by RecoverCommittedSmsCommands -> OnQueuedBatch(nil).
	wakeDeadline := time.Now().Add(2 * time.Second)
	for wakes.Load() == wakesBefore && time.Now().Before(wakeDeadline) {
		time.Sleep(15 * time.Millisecond)
	}
	if wakes.Load() <= wakesBefore {
		t.Fatalf("expected FCM wake after lost-COMMIT recovery, wakes=%d -> %d", wakesBefore, wakes.Load())
	}

	var pendingDeliveries []simp.CommandDelivery
	err = devCli.Request(ctx, http.MethodGet, "devices/"+devID+"/commands", nil, nil, &pendingDeliveries)
	if err != nil || len(pendingDeliveries) != 2 {
		t.Fatalf("expected 2 pending signed commands on phone pull, got len=%d err=%v", len(pendingDeliveries), err)
	}
	batchAfterLostCommit, err := adminCli.GetSmsBatch(ctx, devID, lostCommitRes.SmsBatchID)
	if err != nil {
		t.Fatalf("GetSmsBatch lostCommit: %v", err)
	}
	for i, m := range batchAfterLostCommit.Messages {
		if m.Status != "pending" || m.ErrorCode != nil {
			t.Fatalf("expected 0 falsely failed SMS rows after lost-COMMIT recovery, row[%d]=%+v", i, m)
		}
	}
	for _, r := range lostCommitRes.Fcm.Responses {
		if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, simp.ResultInput{
			CommandID: r.MessageID,
			Status:    "succeeded",
		}, nil); err != nil {
			t.Fatalf("ReportResult %s: %v", r.MessageID, err)
		}
	}

	// 1b. Pre-commit transient error on SubmitBatch (0 committed) -> read-back confirms 0 committed ->
	//     automatic retry-once commits cleanly and returns 200 OK!
	faultState.failPreCommitWrites.Store(1)
	preCommitRetryRes, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Recipients: []string{"+15557000003"},
		Message:    "pre-commit-retried-once",
	})
	if err != nil || preCommitRetryRes.Fcm.SuccessCount != 1 {
		t.Fatalf("expected pre-commit transient error to succeed via retry-once, got res=%+v err=%v", preCommitRetryRes, err)
	}
	if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, simp.ResultInput{
		CommandID: preCommitRetryRes.Fcm.Responses[0].MessageID,
		Status:    "succeeded",
	}, nil); err != nil {
		t.Fatalf("ReportResult preCommitRetryRes: %v", err)
	}

	// 2. Simulated persistent DB outage during SubmitBatch + read-back:
	//    SendSMS MUST return HTTP 500 while leaving Sms rows in status="pending" (NEVER falsely failed!),
	//    then reconcile uncommitted orphans to DISPATCH_INTERRUPTED once DB recovers!
	faultState.outageActive.Store(true)
	_, outageErr := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Recipients: []string{"+15557000010", "+15557000011"},
		Message:    "persistent-outage-orphan",
	})
	var cliErr *client.ClientError
	if !errors.As(outageErr, &cliErr) || cliErr.Status != http.StatusInternalServerError {
		faultState.outageActive.Store(false)
		t.Fatalf("expected HTTP 500 on persistent StateStore outage, got %v", outageErr)
	}

	// Query Postgres directly while outage is still active: both newly inserted Sms rows MUST still be "pending",
	// with 0 message.failed webhooks!
	var pendingCount, failedCount int
	var outageBatchID string
	rows, err := pool.Query(ctx,
		`SELECT status, sms_batch_id::text FROM sms WHERE message = 'persistent-outage-orphan'`,
	)
	if err != nil {
		faultState.outageActive.Store(false)
		t.Fatalf("query outage rows: %v", err)
	}
	for rows.Next() {
		var st, bid string
		if sErr := rows.Scan(&st, &bid); sErr != nil {
			rows.Close()
			faultState.outageActive.Store(false)
			t.Fatalf("scan outage row: %v", sErr)
		}
		outageBatchID = bid
		switch st {
		case "pending":
			pendingCount++
		case "failed":
			failedCount++
		}
	}
	rows.Close()
	if pendingCount != 2 || failedCount != 0 || outageBatchID == "" {
		faultState.outageActive.Store(false)
		t.Fatalf("expected 2 pending and 0 failed rows during indeterminate outage, got pending=%d failed=%d batch=%q",
			pendingCount, failedCount, outageBatchID)
	}
	if failedEvents.Load() != 0 {
		faultState.outageActive.Store(false)
		t.Fatalf("expected 0 message.failed events during indeterminate outage, got %d", failedEvents.Load())
	}

	// Restore DB and advance clock past 2s grace window -> GET /sms-batch/:id reconciles uncommitted orphans to DISPATCH_INTERRUPTED!
	faultState.outageActive.Store(false)
	fakeNow.Add(3500)
	reconciledBatch, err := adminCli.GetSmsBatch(ctx, devID, outageBatchID)
	if err != nil {
		t.Fatalf("GetSmsBatch after outage recovery: %v", err)
	}
	if reconciledBatch.Batch.Status != "failed" || reconciledBatch.Batch.FailureCount != 2 {
		t.Fatalf("expected outage orphan batch reconciled to failed (failureCount=2), got %+v", reconciledBatch.Batch)
	}
	for i, m := range reconciledBatch.Messages {
		if m.Status != "failed" || m.ErrorCode == nil || *m.ErrorCode != "DISPATCH_INTERRUPTED" {
			t.Fatalf("expected outage orphan[%d] reconciled to DISPATCH_INTERRUPTED, got %+v", i, m)
		}
	}
	failedNotifs, err := adminCli.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageFailed,
		Page:                  1,
		Limit:                 10,
	})
	if err != nil || failedNotifs.Meta.Total != 2 {
		t.Fatalf("expected 2 atomic message.failed webhook notifications after orphan reconciliation, got %+v err=%v",
			failedNotifs, err)
	}

	// 3. Simulated DB failure on IncrementSentCount after SubmitBatch succeeds -> SendSMS MUST still return 200 OK!
	faultDevices.incrementSentCalls.Store(0)
	faultDevices.failIncrementSentRemaining.Store(5)
	incDropRes, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Recipients: []string{"+15557000020"},
		Message:    "inc-sent-count-failure-still-200",
	})
	if err != nil || incDropRes.Fcm.SuccessCount != 1 {
		t.Fatalf("expected 200 OK when IncrementSentCount fails post-queue, got res=%+v err=%v", incDropRes, err)
	}
	if faultDevices.incrementSentCalls.Load() != 2 {
		t.Fatalf("expected IncrementSentCount attempted twice (initial + 20ms retry), got %d", faultDevices.incrementSentCalls.Load())
	}
}

func TestPostgresAtomicInboundReceiveAndStatusWebhooksAndDeduplication(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()

	pool := openTestPool(t)
	rawStores := postgres.NewStores(pool)
	faultSms := &pgFaultInboundSmsStore{SmsStore: rawStores.Sms.(*postgres.SmsStore)}

	var onEventMu sync.Mutex
	var onEvents []string
	gw, err := gateway.New(gateway.Config{
		Stores: simp.Stores{
			Devices:  rawStores.Devices,
			Sms:      faultSms,
			Webhooks: rawStores.Webhooks,
		},
		State:        postgres.NewStateStore(pool),
		ServerSecret: "pg-atomic-inbound-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-atomic-inbound",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-wake-in"}, nil
			},
		},
		OnEvent: func(_ context.Context, event string, sms simp.Sms) error {
			onEventMu.Lock()
			onEvents = append(onEvents, event+":"+sms.ID)
			onEventMu.Unlock()
			return nil
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()

	srv := httptest.NewServer(gw)
	defer srv.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-atomic-inbound-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New admin: %v", err)
	}
	enr1, _ := adminCli.Enroll(ctx, []simp.Scope{simp.ScopeSMS})
	enr2, _ := adminCli.Enroll(ctx, []simp.Scope{simp.ScopeSMS})
	pubCli, _ := client.New(client.Options{URL: srv.URL, HTTPClient: srv.Client()})
	reg1, err := pubCli.RegisterDeviceWithToken(ctx, enr1.Token, simp.RegisterDeviceInput{FcmToken: "pg-in-1"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken 1: %v", err)
	}
	reg2, err := pubCli.RegisterDeviceWithToken(ctx, enr2.Token, simp.RegisterDeviceInput{FcmToken: "pg-in-2"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken 2: %v", err)
	}
	devID := reg1.Device.ID
	devCli, err := client.New(client.Options{
		URL:          srv.URL,
		DeviceAPIKey: reg1.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New dev1: %v", err)
	}
	dev2Cli, err := client.New(client.Options{
		URL:          srv.URL,
		DeviceAPIKey: reg2.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New dev2: %v", err)
	}

	sub, err := adminCli.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events: []string{
			simp.WebhookEventMessageReceived,
			simp.WebhookEventMessageSent,
			simp.WebhookEventMessageDelivered,
			simp.WebhookEventMessageFailed,
		},
		DeliveryURL:   "https://example.com/pg-atomic-inbound-hook",
		SigningSecret: "pg-atomic-wh-sec",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	doRawDevicePost := func(rawJSON string) (int, []byte) {
		req, rErr := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/devices/"+devID+"/receive-sms", strings.NewReader(rawJSON))
		if rErr != nil {
			t.Fatalf("NewRequest: %v", rErr)
		}
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("x-api-key", reg1.ApiKey)
		resp, dErr := srv.Client().Do(req)
		if dErr != nil {
			t.Fatalf("Do: %v", dErr)
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		return resp.StatusCode, b
	}

	// 1. Invalid smsId rejected with 400; Android extra fields (e.g. sentAtInMillis: 0) accepted with 200!
	for _, badBody := range []string{
		`{"smsId":null,"sender":"+15550001","message":"hi"}`,
		`{"smsId":123,"sender":"+15550001","message":"hi"}`,
		`{"smsId":"not-a-uuid","sender":"+15550001","message":"hi"}`,
	} {
		if code, body := doRawDevicePost(badBody); code != http.StatusBadRequest {
			t.Fatalf("expected 400 for %s, got %d: %s", badBody, code, string(body))
		}
	}

	explicitAndroidID := simp.NewUUID()
	code, body := doRawDevicePost(fmt.Sprintf(
		`{"smsId":%q,"sender":"+15558880001","message":"android-dto","sentAtInMillis":0,"deliveredAtInMillis":null,"receivedAtInMillis":1700000001000}`,
		explicitAndroidID,
	))
	if code != http.StatusOK {
		t.Fatalf("expected 200 OK with Android extra SMSDTO fields, got %d: %s", code, string(body))
	}

	// Concurrent retry storm with same smsId (mixed case) -> strictly 1 row, count +1, 1 webhook!
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			id := explicitAndroidID
			if idx%2 == 1 {
				id = strings.ToUpper(explicitAndroidID)
			}
			got, rErr := devCli.ReceiveSMS(ctx, devID, simp.ReceiveSMSInput{
				SmsID:   &id,
				Sender:  "+15558880001",
				Message: "android-dto",
			})
			if rErr != nil || got.ID != explicitAndroidID {
				t.Errorf("concurrent smsId retry %d: got=%+v err=%v", idx, got, rErr)
			}
		}(i)
	}
	wg.Wait()

	// Cross-device reuse of explicitAndroidID -> 409 Conflict (and MMS cross-device conflict must NOT save duplicate media!).
	imgB64 := base64.StdEncoding.EncodeToString([]byte{0x89, 0x50, 0x4e, 0x47})
	_, crossErr := dev2Cli.ReceiveSMS(ctx, reg2.Device.ID, simp.ReceiveSMSInput{
		SmsID:   &explicitAndroidID,
		Sender:  "+15558880001",
		Message: "hijack-mms",
		Attachments: []simp.MmsAttachmentInput{
			{ContentType: "image/png", Data: imgB64},
		},
	})
	var cliErr *client.ClientError
	if !errors.As(crossErr, &cliErr) || cliErr.Status != http.StatusConflict {
		t.Fatalf("expected 409 Conflict on cross-device smsId reuse, got %v", crossErr)
	}
	var mediaRows int
	if err := pool.QueryRow(ctx, `SELECT COUNT(*) FROM sms_media`).Scan(&mediaRows); err != nil || mediaRows != 0 {
		t.Fatalf("expected 0 sms_media rows after pre-SaveMedia 409 check, got %d err=%v", mediaRows, err)
	}

	// 2. Timestamp deduplication (receivedAtInMillis without smsId).
	tsMillis := int64(1_700_555_000_123)
	ts1, err := devCli.ReceiveSMS(ctx, devID, simp.ReceiveSMSInput{
		Sender:             "+15558880002",
		Message:            "ts-dedup-pg",
		ReceivedAtInMillis: &tsMillis,
	})
	if err != nil {
		t.Fatalf("ReceiveSMS ts1: %v", err)
	}
	ts2, err := devCli.ReceiveSMS(ctx, devID, simp.ReceiveSMSInput{
		Sender:             "+15558880002",
		Message:            "ts-dedup-pg",
		ReceivedAtInMillis: &tsMillis,
	})
	if err != nil || ts2.ID != ts1.ID {
		t.Fatalf("expected ts2.ID == ts1.ID (%s), got %+v err=%v", ts1.ID, ts2, err)
	}

	// 3a. Simulated lost-COMMIT reply on bare {sender, message} (no smsId, no receivedAt) where immediate GetByID succeeds:
	//     ReceiveSMS recovers in-flight and returns 200 OK with 1 row & 1 webhook!
	faultSms.commitInboundThenFail.Store(true)
	lostBare1, err := devCli.ReceiveSMS(ctx, devID, simp.ReceiveSMSInput{
		Sender:  "+15558880003",
		Message: "bare-lost-commit-inline-recovery",
	})
	if err != nil || lostBare1 == nil {
		t.Fatalf("expected inline lost-COMMIT recovery on bare ReceiveSMS, got %+v err=%v", lostBare1, err)
	}

	// 3b. Simulated lost-COMMIT reply + brief GetByID outage on bare {sender, message}:
	//     Attempt 1 returns 500, Attempt 2 reuses uncertainInboundIDs and deduplicates against the committed row!
	faultSms.commitInboundThenFailGet.Store(true)
	if _, err := devCli.ReceiveSMS(ctx, devID, simp.ReceiveSMSInput{
		Sender:  "+15558880004",
		Message: "bare-lost-commit-phone-retry",
	}); !errors.As(err, &cliErr) || cliErr.Status != http.StatusInternalServerError {
		t.Fatalf("expected HTTP 500 when both ReceiveInboundSMS and GetByID fail during brief outage, got %v", err)
	}
	lostBareRetry, err := devCli.ReceiveSMS(ctx, devID, simp.ReceiveSMSInput{
		Sender:  "+15558880004",
		Message: "bare-lost-commit-phone-retry",
	})
	if err != nil || lostBareRetry == nil {
		t.Fatalf("expected bare phone retry after outage to succeed: %v", err)
	}

	// 4. Two normal 200 OK calls with identical bare {sender, message} MUST create 2 distinct rows!
	normalBare1, err := devCli.ReceiveSMS(ctx, devID, simp.ReceiveSMSInput{
		Sender:  "+15558880005",
		Message: "identical-normal-bare",
	})
	if err != nil {
		t.Fatalf("normalBare1: %v", err)
	}
	normalBare2, err := devCli.ReceiveSMS(ctx, devID, simp.ReceiveSMSInput{
		Sender:  "+15558880005",
		Message: "identical-normal-bare",
	})
	if err != nil || normalBare2.ID == normalBare1.ID {
		t.Fatalf("expected 2 distinct rows for two normal bare calls, got %s vs %+v err=%v", normalBare1.ID, normalBare2, err)
	}

	// Verify exact counts across Postgres: 1 (explicitAndroidID) + 1 (ts1) + 1 (lostBare1) + 1 (lostBareRetry) + 2 (normalBare1/2) = 6!
	devAfterInbound, err := adminCli.GetDevice(ctx, devID)
	if err != nil || devAfterInbound.ReceivedSmsCount != 6 {
		t.Fatalf("expected ReceivedSmsCount == 6 in Postgres, got %+v err=%v", devAfterInbound, err)
	}
	var pgReceivedRows int
	if err := pool.QueryRow(ctx, `SELECT COUNT(*) FROM sms WHERE device_id = $1::uuid AND type = 'RECEIVED'`, devID).Scan(&pgReceivedRows); err != nil || pgReceivedRows != 6 {
		t.Fatalf("expected 6 RECEIVED rows in Postgres sms table, got %d err=%v", pgReceivedRows, err)
	}
	rxNotifs, err := adminCli.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageReceived,
		Page:                  1,
		Limit:                 20,
	})
	if err != nil || rxNotifs.Meta.Total != 6 {
		t.Fatalf("expected strictly 6 atomic message.received webhooks in Postgres, got %+v err=%v", rxNotifs, err)
	}

	// 5. Outbound SendSMS + UpdateSMSStatus (sent -> delivered) atomic Postgres webhook enqueueing + OnEvent callback!
	sendOut, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Recipients: []string{"+15558889999"},
		Message:    "outbound-atomic-status",
	})
	if err != nil {
		t.Fatalf("SendSMS: %v", err)
	}
	outSmsID := sendOut.SmsIDs[0]

	// Reusing SENT outSmsID on POST /receive-sms -> 409 Conflict!
	if _, err := devCli.ReceiveSMS(ctx, devID, simp.ReceiveSMSInput{
		SmsID:   &outSmsID,
		Sender:  "+15558889999",
		Message: "conflict-with-sent",
	}); !errors.As(err, &cliErr) || cliErr.Status != http.StatusConflict {
		t.Fatalf("expected 409 Conflict reusing SENT smsId on receive-sms, got %v", err)
	}

	sentMs := time.Now().UnixMilli()
	if _, err := devCli.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
		SmsID:          outSmsID,
		SmsBatchID:     &sendOut.SmsBatchID,
		Status:         "sent",
		SentAtInMillis: &sentMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus sent: %v", err)
	}
	delivMs := sentMs + 500
	if _, err := devCli.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
		SmsID:               outSmsID,
		SmsBatchID:          &sendOut.SmsBatchID,
		Status:              "delivered",
		DeliveredAtInMillis: &delivMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus delivered: %v", err)
	}
	// Duplicate delivered report -> idempotent 200 OK, no extra webhook or OnEvent!
	if _, err := devCli.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
		SmsID:               outSmsID,
		SmsBatchID:          &sendOut.SmsBatchID,
		Status:              "delivered",
		DeliveredAtInMillis: &delivMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus duplicate delivered: %v", err)
	}

	sentNotifs, err := adminCli.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageSent,
		Page:                  1,
		Limit:                 10,
	})
	if err != nil || sentNotifs.Meta.Total != 1 {
		t.Fatalf("expected 1 atomic message.sent webhook in Postgres, got %+v err=%v", sentNotifs, err)
	}
	delivNotifs, err := adminCli.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageDelivered,
		Page:                  1,
		Limit:                 10,
	})
	if err != nil || delivNotifs.Meta.Total != 1 {
		t.Fatalf("expected 1 atomic message.delivered webhook in Postgres, got %+v err=%v", delivNotifs, err)
	}

	onEventMu.Lock()
	gotEvents := append([]string(nil), onEvents...)
	onEventMu.Unlock()
	// 6 message.received + 1 message.sent + 1 message.delivered = 8 total OnEvent invocations!
	if len(gotEvents) != 8 {
		t.Fatalf("expected 8 OnEvent invocations (6 received + 1 sent + 1 delivered), got %d: %v", len(gotEvents), gotEvents)
	}
}

func TestPostgresKeysetPaginationPast500QueuedCommandsAndSameTimestampTieBreak(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()

	pool := openTestPool(t)
	stores := postgres.NewStores(pool)
	state := postgres.NewStateStore(pool)

	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "pg-keyset-530-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-keyset-530",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-wake-530"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()

	var fakeNow atomic.Int64
	fakeNow.Store(time.Now().UnixMilli())
	gw.Control.Now = func() int64 { return fakeNow.Load() }

	srv := httptest.NewServer(gw)
	defer srv.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-keyset-530-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-530-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID

	// 1. Queue 500 valid sms.send commands on the offline device (#1..#500).
	bulkEntries := make([]simp.BulkSMSMessageInput, 500)
	for i := range bulkEntries {
		bulkEntries[i] = simp.BulkSMSMessageInput{
			Message:    fmt.Sprintf("pg-queued-500-%d", i),
			Recipients: []string{fmt.Sprintf("+1555950%04d", i)},
		}
	}
	queuedRes, err := adminCli.SendBulkSMS(ctx, devID, simp.SendBulkSMSInput{
		MessageTemplate: "pg-queued-500",
		Messages:        bulkEntries,
	})
	if err != nil || len(queuedRes.SmsIDs) != 500 {
		t.Fatalf("SendBulkSMS 500: res=%+v err=%v", queuedRes, err)
	}

	// 2. Persist 30 orphaned pending SENT rows (#501..#530) without commands, AND force all 530 rows
	//    to share the exact same created_at timestamp in PostgreSQL so (created_at = $4 AND id > $5::uuid)
	//    tie-breaking is exercised directly across 3 keyset pages (250 + 250 + 30)!
	const orphanCount = 30
	orphanMsg := "pg-orphan-30-after-500"
	sharedTs := time.UnixMilli(fakeNow.Load()).UTC().Truncate(time.Microsecond)
	orphanInputs := make([]simp.NewSms, orphanCount)
	for i := 0; i < orphanCount; i++ {
		rec := fmt.Sprintf("+1555960%04d", i)
		mCopy := orphanMsg
		tCopy := sharedTs
		orphanInputs[i] = simp.NewSms{
			DeviceID:    devID,
			Message:     &mCopy,
			Type:        "SENT",
			Recipient:   &rec,
			Status:      "pending",
			RequestedAt: &tCopy,
		}
	}
	cnt := orphanCount
	creator := stores.Sms.(simp.BatchWithMessagesCreator)
	orphanBatch, createdOrphans, err := creator.CreateBatchWithMessages(ctx, simp.NewSmsBatch{
		DeviceID:       devID,
		Message:        &orphanMsg,
		RecipientCount: &cnt,
		Status:         "pending",
	}, orphanInputs)
	if err != nil || len(createdOrphans) != orphanCount {
		t.Fatalf("CreateBatchWithMessages 30: len=%d err=%v", len(createdOrphans), err)
	}

	if _, err := pool.Exec(ctx, `UPDATE sms SET created_at = $1, requested_at = $1 WHERE device_id = $2::uuid`, sharedTs, devID); err != nil {
		t.Fatalf("normalize shared created_at: %v", err)
	}

	// Verify ListStalePendingSentAfter directly pages through all 530 same-timestamp rows without duplicates or gaps.
	cursorLister := stores.Sms.(simp.StalePendingSmsCursorLister)
	var cursor *simp.StalePendingSmsCursor
	seenIDs := make(map[string]bool, 530)
	var prevID string
	pagesRead := 0
	for {
		pageRows, lErr := cursorLister.ListStalePendingSentAfter(ctx, devID, sharedTs, 250, cursor)
		if lErr != nil {
			t.Fatalf("ListStalePendingSentAfter page %d: %v", pagesRead, lErr)
		}
		if len(pageRows) == 0 {
			break
		}
		pagesRead++
		for _, r := range pageRows {
			if seenIDs[r.ID] {
				t.Fatalf("duplicate row %s returned by ListStalePendingSentAfter", r.ID)
			}
			if prevID != "" && r.ID <= prevID {
				t.Fatalf("expected strict id ASC order on equal created_at, got %s after %s", r.ID, prevID)
			}
			seenIDs[r.ID] = true
			prevID = r.ID
		}
		last := pageRows[len(pageRows)-1]
		cursor = &simp.StalePendingSmsCursor{CreatedAt: last.CreatedAt, ID: last.ID}
		if len(pageRows) < 250 {
			break
		}
	}
	if pagesRead != 3 || len(seenIDs) != 530 {
		t.Fatalf("expected 3 keyset pages totaling 530 unique rows, got pages=%d unique=%d", pagesRead, len(seenIDs))
	}

	// Now force #1..#500 to have created_at 1s earlier than #501..#530 so orphans sit strictly at positions #501..#530,
	// advance fakeNow +5s (> 2s grace), and verify ONE gateway reconciliation pass fails all 30 orphans while keeping 500 queued rows pending!
	earlierTs := sharedTs.Add(-time.Second)
	if _, err := pool.Exec(ctx, `UPDATE sms SET created_at = $1, requested_at = $1 WHERE sms_batch_id = $2::uuid`, earlierTs, queuedRes.SmsBatchID); err != nil {
		t.Fatalf("set earlier created_at on 500 queued rows: %v", err)
	}
	fakeNow.Add(5000)

	gotOrphanBatch, err := adminCli.GetSmsBatch(ctx, devID, orphanBatch.ID)
	if err != nil {
		t.Fatalf("GetSmsBatch(orphanBatch): %v", err)
	}
	if gotOrphanBatch.Batch.Status != "failed" || gotOrphanBatch.Batch.FailureCount != orphanCount {
		t.Fatalf("expected orphanBatch failed with FailureCount=%d in single pass, got %+v", orphanCount, gotOrphanBatch.Batch)
	}
	for i, m := range gotOrphanBatch.Messages {
		if m.Status != "failed" || m.ErrorCode == nil || *m.ErrorCode != "DISPATCH_INTERRUPTED" {
			t.Fatalf("orphan[%d] not reconciled to DISPATCH_INTERRUPTED: %+v", i, m)
		}
	}

	gotQueuedBatch, err := adminCli.GetSmsBatch(ctx, devID, queuedRes.SmsBatchID)
	if err != nil {
		t.Fatalf("GetSmsBatch(queuedBatch): %v", err)
	}
	if gotQueuedBatch.Batch.Status != "pending" || gotQueuedBatch.Batch.FailureCount != 0 || len(gotQueuedBatch.Messages) != 500 {
		t.Fatalf("expected all 500 command-backed rows still pending, got batch=%+v len=%d", gotQueuedBatch.Batch, len(gotQueuedBatch.Messages))
	}
}

type pgTestTCPCutProxy struct {
	ln           net.Listener
	targetAddr   string
	cutMidPacket atomic.Bool

	mu     sync.Mutex
	closed bool
	conns  map[net.Conn]struct{}
	wg     sync.WaitGroup
}

func startPgTestTCPCutProxy(t *testing.T, targetAddr string) *pgTestTCPCutProxy {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("net.Listen: %v", err)
	}
	p := &pgTestTCPCutProxy{
		ln:         ln,
		targetAddr: targetAddr,
		conns:      make(map[net.Conn]struct{}),
	}
	p.wg.Add(1)
	go func() {
		defer p.wg.Done()
		for {
			c, aErr := ln.Accept()
			if aErr != nil {
				return
			}
			p.mu.Lock()
			if p.closed {
				p.mu.Unlock()
				_ = c.Close()
				return
			}
			p.conns[c] = struct{}{}
			p.mu.Unlock()

			p.wg.Add(1)
			go p.serveConn(c)
		}
	}()
	t.Cleanup(func() {
		p.mu.Lock()
		p.closed = true
		_ = ln.Close()
		for c := range p.conns {
			_ = c.Close()
		}
		clear(p.conns)
		p.mu.Unlock()
		p.wg.Wait()
	})
	return p
}

func (p *pgTestTCPCutProxy) serveConn(clientConn net.Conn) {
	defer p.wg.Done()
	defer func() {
		p.mu.Lock()
		delete(p.conns, clientConn)
		p.mu.Unlock()
	}()

	pgConn, err := net.DialTimeout("tcp", p.targetAddr, 5*time.Second)
	if err != nil {
		_ = clientConn.Close()
		return
	}
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		_ = clientConn.Close()
		_ = pgConn.Close()
		return
	}
	p.conns[pgConn] = struct{}{}
	p.mu.Unlock()
	defer func() {
		p.mu.Lock()
		delete(p.conns, pgConn)
		p.mu.Unlock()
	}()

	var once sync.Once
	closeBoth := func() {
		once.Do(func() {
			_ = clientConn.Close()
			_ = pgConn.Close()
		})
	}
	defer closeBoth()

	var pairWG sync.WaitGroup
	pairWG.Add(2)
	go func() {
		defer pairWG.Done()
		defer closeBoth()
		buf := make([]byte, 16*1024)
		for {
			n, rErr := clientConn.Read(buf)
			if n > 0 {
				if p.cutMidPacket.Load() {
					// Cut TCP stream right as pgx sends a query packet -> pgx gets raw io.EOF!
					closeBoth()
					return
				}
				if _, wErr := pgConn.Write(buf[:n]); wErr != nil {
					return
				}
			}
			if rErr != nil {
				return
			}
		}
	}()
	go func() {
		defer pairWG.Done()
		defer closeBoth()
		_, _ = io.Copy(clientConn, pgConn)
	}()
	pairWG.Wait()
}

func TestPostgresTCPCutMidRequestReturns500Never400(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	directPool := openTestPool(t)
	dbURL := os.Getenv("SIMP_TEST_DATABASE_URL")
	baseCfg, err := pgxpool.ParseConfig(dbURL)
	if err != nil {
		t.Fatalf("ParseConfig: %v", err)
	}
	targetAddr := net.JoinHostPort(baseCfg.ConnConfig.Host, strconv.Itoa(int(baseCfg.ConnConfig.Port)))
	proxy := startPgTestTCPCutProxy(t, targetAddr)

	u, err := url.Parse(dbURL)
	if err != nil {
		t.Fatalf("url.Parse(dbURL): %v", err)
	}
	u.Host = proxy.ln.Addr().String()
	proxiedCfg, err := pgxpool.ParseConfig(u.String())
	if err != nil {
		t.Fatalf("ParseConfig proxied: %v", err)
	}
	proxiedCfg.MaxConns = 2

	proxiedPool, err := pgxpool.NewWithConfig(ctx, proxiedCfg)
	if err != nil {
		t.Fatalf("NewWithConfig: %v", err)
	}
	defer proxiedPool.Close()

	gw, err := gateway.New(gateway.Config{
		Stores:       postgres.NewStores(proxiedPool),
		State:        postgres.NewStateStore(proxiedPool),
		ServerSecret: "pg-test-cut-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-test-cut",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-cut-w"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	srv := httptest.NewServer(gw)
	defer srv.Close()
	defer gw.Close()

	adminCli, _ := client.New(client.Options{URL: srv.URL, Secret: "pg-test-cut-secret", HTTPClient: srv.Client()})
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-cut-fcm"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	pendingCmd, err := simp.NewControlPlane(postgres.NewDeviceStore(directPool), postgres.NewStateStore(directPool)).Submit(ctx, devID, simp.CommandInput{
		Type:           "signals.status",
		Params:         map[string]any{},
		IdempotencyKey: "pg-cut-cmd-1",
	})
	if err != nil {
		t.Fatalf("Submit prep: %v", err)
	}

	proxy.cutMidPacket.Store(true)

	// WebSocket upgrade GET /devices/{id}/socket
	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http") + "/devices/" + devID + "/socket"
	wsConn, wsResp, _ := websocket.DefaultDialer.DialContext(ctx, wsURL, http.Header{"x-api-key": []string{reg.ApiKey}})
	if wsConn != nil {
		_ = wsConn.Close()
		t.Fatal("expected WS upgrade failure while TCP cut active")
	}
	if wsResp == nil {
		t.Fatal("expected HTTP error response on WS upgrade failure")
	}
	wsBody, _ := io.ReadAll(wsResp.Body)
	_ = wsResp.Body.Close()
	if wsResp.StatusCode != http.StatusInternalServerError {
		t.Fatalf("GET /socket during Postgres TCP cut returned %d (%s), expected 500!", wsResp.StatusCode, string(wsBody))
	}

	// POST /receive-sms, POST /commands, POST /results, POST /events
	for _, tc := range []struct {
		path      string
		body      string
		serverSec bool
	}{
		{"/devices/" + devID + "/receive-sms", `{"sender":"+15551112222","message":"cut"}`, false},
		{"/devices/" + devID + "/commands", `{"type":"signals.status","params":{},"idempotencyKey":"cut-cmd-2"}`, true},
		{"/devices/" + devID + "/results", fmt.Sprintf(`{"commandId":%q,"status":"succeeded"}`, pendingCmd.ID), false},
		{"/devices/" + devID + "/events", fmt.Sprintf(`{"id":%q,"type":"signals.status","data":{"collectedAt":1700000000000,"reason":"initial","battery":{"level":75},"network":{"connected":true},"sims":[]}}`, simp.NewUUID()), false},
	} {
		req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+tc.path, strings.NewReader(tc.body))
		req.Header.Set("Content-Type", "application/json")
		if tc.serverSec {
			req.Header.Set("x-server-secret", "pg-test-cut-secret")
		} else {
			req.Header.Set("x-api-key", reg.ApiKey)
		}
		resp, dErr := srv.Client().Do(req)
		if dErr != nil {
			t.Fatalf("POST %s: %v", tc.path, dErr)
		}
		b, _ := io.ReadAll(resp.Body)
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusInternalServerError {
			t.Fatalf("POST %s during Postgres TCP cut returned %d (%s), expected 500!", tc.path, resp.StatusCode, string(b))
		}
	}

	// Restore TCP proxy -> malformed/empty JSON bodies MUST still return 400 {"success":false,"error":"Invalid JSON"}!
	proxy.cutMidPacket.Store(false)
	_ = proxiedPool.Ping(ctx)
	for _, tc := range []struct {
		path      string
		body      string
		serverSec bool
	}{
		{"/devices/" + devID + "/commands", "", true},
		{"/devices/" + devID + "/commands", "{broken", true},
		{"/devices/" + devID + "/results", "   ", false},
		{"/devices/" + devID + "/results", "[1]", false},
		{"/devices/" + devID + "/events", "", false},
		{"/devices/" + devID + "/events", "{broken", false},
		{"/devices/" + devID + "/receive-sms", "", false},
		{"/devices/" + devID + "/receive-sms", "{broken", false},
	} {
		req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+tc.path, strings.NewReader(tc.body))
		req.Header.Set("Content-Type", "application/json")
		if tc.serverSec {
			req.Header.Set("x-server-secret", "pg-test-cut-secret")
		} else {
			req.Header.Set("x-api-key", reg.ApiKey)
		}
		resp, dErr := srv.Client().Do(req)
		if dErr != nil {
			t.Fatalf("POST %s: %v", tc.path, dErr)
		}
		b, _ := io.ReadAll(resp.Body)
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusBadRequest || !strings.Contains(string(b), `"Invalid JSON"`) {
			t.Fatalf("POST %s malformed %q returned %d (%s), expected 400 Invalid JSON", tc.path, tc.body, resp.StatusCode, string(b))
		}
	}
}

type pgChaosProxy struct {
	ln                       net.Listener
	targetAddr               string
	cutNextCommit            atomic.Bool
	outageMsAfterCommitCut   atomic.Int64
	rejectConnsUntilUnixNano atomic.Int64
	chaosActive              atomic.Bool
	packetCounter            atomic.Uint64
	nextChaosPacket          atomic.Uint64
	chaosCutsFired           atomic.Uint64

	mu     sync.Mutex
	closed bool
	conns  map[net.Conn]struct{}
	wg     sync.WaitGroup
}

func startPgChaosProxy(t *testing.T, targetAddr string) *pgChaosProxy {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("net.Listen chaos proxy: %v", err)
	}
	p := &pgChaosProxy{
		ln:         ln,
		targetAddr: targetAddr,
		conns:      make(map[net.Conn]struct{}),
	}
	p.wg.Add(1)
	go func() {
		defer p.wg.Done()
		for {
			c, aErr := ln.Accept()
			if aErr != nil {
				return
			}
			if until := p.rejectConnsUntilUnixNano.Load(); until > 0 && time.Now().UnixNano() < until {
				_ = c.Close()
				continue
			}
			p.mu.Lock()
			if p.closed {
				p.mu.Unlock()
				_ = c.Close()
				return
			}
			p.conns[c] = struct{}{}
			p.mu.Unlock()
			p.wg.Add(1)
			go p.serveConn(c)
		}
	}()
	t.Cleanup(func() {
		p.mu.Lock()
		p.closed = true
		_ = ln.Close()
		for c := range p.conns {
			_ = c.Close()
		}
		clear(p.conns)
		p.mu.Unlock()
		p.wg.Wait()
	})
	return p
}

func (p *pgChaosProxy) dropAllActiveConns() {
	p.mu.Lock()
	conns := make([]net.Conn, 0, len(p.conns))
	for c := range p.conns {
		conns = append(conns, c)
	}
	p.mu.Unlock()
	for _, c := range conns {
		_ = c.Close()
	}
}

func (p *pgChaosProxy) serveConn(clientConn net.Conn) {
	defer p.wg.Done()
	defer func() {
		p.mu.Lock()
		delete(p.conns, clientConn)
		p.mu.Unlock()
	}()

	pgConn, err := net.DialTimeout("tcp", p.targetAddr, 5*time.Second)
	if err != nil {
		_ = clientConn.Close()
		return
	}
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		_ = clientConn.Close()
		_ = pgConn.Close()
		return
	}
	p.conns[pgConn] = struct{}{}
	p.mu.Unlock()
	defer func() {
		p.mu.Lock()
		delete(p.conns, pgConn)
		p.mu.Unlock()
	}()

	var once sync.Once
	closeBoth := func() {
		once.Do(func() {
			_ = clientConn.Close()
			_ = pgConn.Close()
		})
	}
	defer closeBoth()

	var truncateNextReply atomic.Bool
	var inTxOnConn atomic.Bool
	var seenDeviceKeyInTx atomic.Bool
	var pairWG sync.WaitGroup
	pairWG.Add(2)

	go func() {
		defer pairWG.Done()
		defer closeBoth()
		buf := make([]byte, 32*1024)
		for {
			n, rErr := clientConn.Read(buf)
			if n > 0 {
				pkt := buf[:n]
				lowerPkt := bytes.ToLower(pkt)
				if bytes.Contains(lowerPkt, []byte("begin")) {
					inTxOnConn.Store(true)
					seenDeviceKeyInTx.Store(false)
				}
				if inTxOnConn.Load() && bytes.Contains(pkt, []byte("device:")) {
					seenDeviceKeyInTx.Store(true)
				}
				if bytes.Contains(lowerPkt, []byte("commit")) {
					wasDeviceTx := seenDeviceKeyInTx.Swap(false)
					inTxOnConn.Store(false)
					if wasDeviceTx && p.cutNextCommit.CompareAndSwap(true, false) {
						if outageMs := p.outageMsAfterCommitCut.Swap(0); outageMs > 0 {
							p.rejectConnsUntilUnixNano.Store(time.Now().Add(time.Duration(outageMs) * time.Millisecond).UnixNano())
							p.mu.Lock()
							others := make([]net.Conn, 0, len(p.conns))
							for c := range p.conns {
								if c != clientConn && c != pgConn {
									others = append(others, c)
								}
							}
							p.mu.Unlock()
							for _, c := range others {
								_ = c.Close()
							}
						}
						// Forward COMMIT to PostgreSQL so the transaction genuinely commits on disk,
						// then truncate PostgreSQL's reply so pgx receives a real lost-COMMIT EOF!
						truncateNextReply.Store(true)
						_, _ = pgConn.Write(pkt)
						timer := time.AfterFunc(1500*time.Millisecond, closeBoth)
						defer timer.Stop()
						return
					}
				} else if bytes.Contains(lowerPkt, []byte("rollback")) && !bytes.Contains(lowerPkt, []byte("savepoint")) {
					seenDeviceKeyInTx.Store(false)
					inTxOnConn.Store(false)
				}

				if p.chaosActive.Load() {
					cnt := p.packetCounter.Add(1)
					target := p.nextChaosPacket.Load()
					if cnt >= target && p.nextChaosPacket.CompareAndSwap(target, cnt+45+((cnt*6364136223846793005+1442695040888963407)>>58)%55) {
						p.chaosCutsFired.Add(1)
						if cnt%2 == 0 {
							closeBoth()
							return
						}
						truncateNextReply.Store(true)
						_, _ = pgConn.Write(pkt)
						timer := time.AfterFunc(1500*time.Millisecond, closeBoth)
						defer timer.Stop()
						return
					}
				}

				if _, wErr := pgConn.Write(pkt); wErr != nil {
					return
				}
			}
			if rErr != nil {
				return
			}
		}
	}()

	go func() {
		defer pairWG.Done()
		defer closeBoth()
		buf := make([]byte, 32*1024)
		for {
			n, rErr := pgConn.Read(buf)
			if n > 0 {
				if truncateNextReply.Load() {
					_, _ = clientConn.Write(buf[:min(2, n)])
					closeBoth()
					return
				}
				if _, wErr := clientConn.Write(buf[:n]); wErr != nil {
					return
				}
			}
			if rErr != nil {
				return
			}
		}
	}()

	pairWG.Wait()
}

func TestPostgresRealLostCommitCommandEvictionAndAtomicDeviceEventChaos(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()

	directPool := openTestPool(t)
	dbURL := os.Getenv("SIMP_TEST_DATABASE_URL")
	baseCfg, err := pgxpool.ParseConfig(dbURL)
	if err != nil {
		t.Fatalf("ParseConfig: %v", err)
	}
	targetAddr := net.JoinHostPort(baseCfg.ConnConfig.Host, strconv.Itoa(int(baseCfg.ConnConfig.Port)))
	proxy := startPgChaosProxy(t, targetAddr)

	u, err := url.Parse(dbURL)
	if err != nil {
		t.Fatalf("url.Parse: %v", err)
	}
	u.Host = proxy.ln.Addr().String()
	proxiedCfg, err := pgxpool.ParseConfig(u.String())
	if err != nil {
		t.Fatalf("ParseConfig proxied: %v", err)
	}
	proxiedCfg.MaxConns = 4
	if proxiedCfg.ConnConfig.RuntimeParams == nil {
		proxiedCfg.ConnConfig.RuntimeParams = make(map[string]string)
	}
	proxiedCfg.ConnConfig.RuntimeParams["application_name"] = "simp_pg_chaos_target"

	proxiedPool, err := pgxpool.NewWithConfig(ctx, proxiedCfg)
	if err != nil {
		t.Fatalf("pgxpool.NewWithConfig: %v", err)
	}
	defer proxiedPool.Close()

	var onDevEventMu sync.Mutex
	onDevEventCounts := make(map[string]int)

	gw, err := gateway.New(gateway.Config{
		Stores:       postgres.NewStores(proxiedPool),
		State:        postgres.NewStateStore(proxiedPool),
		ServerSecret: "pg-atomic-chaos-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-atomic-chaos",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-chaos-wake"}, nil
			},
		},
		OnDeviceEvent: func(_ context.Context, _ string, ev simp.DeviceEvent) error {
			onDevEventMu.Lock()
			onDevEventCounts[ev.ID]++
			onDevEventMu.Unlock()
			return nil
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	srv := httptest.NewServer(gw)
	defer srv.Close()
	defer gw.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "pg-atomic-chaos-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-chaos-fcm"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	devCli, err := client.New(client.Options{
		URL:          srv.URL,
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("dev client.New: %v", err)
	}

	sub, err := adminCli.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events: []string{
			simp.WebhookEventSignalsStatus,
			simp.WebhookEventNotificationsPosted,
			simp.WebhookEventVoiceCall,
		},
		DeliveryURL:   "https://example.com/pg-atomic-device-events",
		SigningSecret: "pg_atomic_wh_secret_12345",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	// ── Part 1: Real TCP wire lost-COMMIT reply on POST /devices/{id}/commands (voice.dial & sms.send) + 120-command eviction ──
	t.Run("RealWireLostCommitOnCommandsPlusEviction", func(t *testing.T) {
		postCmd := func(body map[string]any) (int, string, *simp.CommandRecord) {
			rawReq, _ := json.Marshal(body)
			req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/devices/"+devID+"/commands", bytes.NewReader(rawReq))
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("x-server-secret", "pg-atomic-chaos-secret")
			resp, dErr := srv.Client().Do(req)
			if dErr != nil {
				t.Fatalf("POST /commands: %v", dErr)
			}
			b, _ := io.ReadAll(resp.Body)
			_ = resp.Body.Close()
			var env struct {
				Data *simp.CommandRecord `json:"data"`
			}
			_ = json.Unmarshal(b, &env)
			return resp.StatusCode, string(b), env.Data
		}

		// 1a. Real wire COMMIT cut where immediate locked read-only check reconnects and recovers 202 Accepted inline!
		proxy.cutNextCommit.Store(true)
		code, rawBody, recInline := postCmd(map[string]any{
			"type":           "voice.dial",
			"params":         map[string]any{"number": "+48500700100", "mode": "raw"},
			"idempotencyKey": "pg-wire-inline-voice",
		})
		if proxy.cutNextCommit.Load() {
			t.Fatal("expected pgChaosProxy to intercept real wire commit on device:<id>")
		}
		if code != http.StatusAccepted || recInline == nil || recInline.Status != "pending" {
			t.Fatalf("expected inline 202 Accepted recovery after real Postgres COMMIT wire cut, got %d (%s)", code, rawBody)
		}
		if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
			"commandId": recInline.ID,
			"status":    "succeeded",
		}, nil); err != nil {
			t.Fatalf("complete recInline: %v", err)
		}

		// 1b. Real wire COMMIT cut + brief reconnect outage (returning 500), then complete + 120-command ring eviction + retry!
		smsID := simp.NewUUID()
		batchID := simp.NewUUID()
		for _, tc := range []struct {
			name     string
			cmdType  string
			idemKey  string
			params   map[string]any
			badParam map[string]any
		}{
			{
				name:     "voice.dial",
				cmdType:  "voice.dial",
				idemKey:  "pg-wire-evict-voice",
				params:   map[string]any{"number": "+48500700200", "mode": "raw"},
				badParam: map[string]any{"number": "+48500700999", "mode": "raw"},
			},
			{
				name:    "sms.send",
				cmdType: "sms.send",
				idemKey: "pg-wire-evict-sms",
				params: map[string]any{
					"smsId":      smsID,
					"smsBatchId": batchID,
					"message":    "pg-evict-msg",
					"recipients": []any{"+48500700300"},
				},
				badParam: map[string]any{
					"smsId":      smsID,
					"smsBatchId": batchID,
					"message":    "pg-evict-msg-DIFFERENT",
					"recipients": []any{"+48500700300"},
				},
			},
		} {
			// Arm wire COMMIT cut on device:<id> + 150ms reconnect outage right AFTER that commit cut
			// so the 2 immediate recovery attempts fail and the caller genuinely receives HTTP 500!
			proxy.outageMsAfterCommitCut.Store(150)
			proxy.cutNextCommit.Store(true)

			code, rawBody, _ := postCmd(map[string]any{
				"type":           tc.cmdType,
				"params":         tc.params,
				"idempotencyKey": tc.idemKey,
			})
			proxy.outageMsAfterCommitCut.Store(0)
			proxy.rejectConnsUntilUnixNano.Store(0)
			if proxy.cutNextCommit.Load() {
				t.Fatalf("%s: expected pgChaosProxy to intercept real wire commit on device:<id>", tc.name)
			}
			if code != http.StatusInternalServerError {
				t.Fatalf("%s: expected 500 when COMMIT reply cut and recovery dials rejected, got %d (%s)", tc.name, code, rawBody)
			}

			var pending []simp.CommandDelivery
			if err := devCli.Request(ctx, http.MethodGet, "devices/"+devID+"/commands", nil, nil, &pending); err != nil {
				t.Fatalf("%s: GET /commands: %v", tc.name, err)
			}
			if len(pending) != 1 {
				t.Fatalf("%s: expected 1 committed pending command in Postgres, got %d", tc.name, len(pending))
			}
			envCmd, err := simp.VerifyCommandDelivery(pending[0], simp.HashApiKey(reg.ApiKey))
			if err != nil {
				t.Fatalf("%s: VerifyCommandDelivery: %v", tc.name, err)
			}
			origID := envCmd.ID
			if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
				"commandId": origID,
				"status":    "succeeded",
			}, nil); err != nil {
				t.Fatalf("%s: complete origID: %v", tc.name, err)
			}

			for i := 0; i < 120; i++ {
				cCode, cBody, fRec := postCmd(map[string]any{
					"type":           "signals.status",
					"params":         map[string]any{},
					"idempotencyKey": fmt.Sprintf("pg-filler-%s-%d", tc.name, i),
				})
				if cCode != http.StatusAccepted || fRec == nil {
					t.Fatalf("%s: filler %d submit failed: %d (%s)", tc.name, i, cCode, cBody)
				}
				if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
					"commandId": fRec.ID,
					"status":    "succeeded",
				}, nil); err != nil {
					t.Fatalf("%s: filler %d complete failed: %v", tc.name, i, err)
				}
			}

			retryCode, retryBody, retryRec := postCmd(map[string]any{
				"type":           tc.cmdType,
				"params":         tc.params,
				"idempotencyKey": tc.idemKey,
			})
			if retryCode != http.StatusAccepted || retryRec == nil {
				t.Fatalf("%s: expected 202 on retry after eviction, got %d (%s)", tc.name, retryCode, retryBody)
			}
			if retryRec.ID != origID || retryRec.Status != "succeeded" {
				t.Fatalf("%s: expected ID=%s Status=succeeded, got %+v", tc.name, origID, retryRec)
			}

			var pendingAfter []simp.CommandDelivery
			if err := devCli.Request(ctx, http.MethodGet, "devices/"+devID+"/commands", nil, nil, &pendingAfter); err != nil {
				t.Fatalf("%s: GET /commands after retry: %v", tc.name, err)
			}
			if len(pendingAfter) != 0 {
				t.Fatalf("%s: expected 0 pending commands after retry, got %d", tc.name, len(pendingAfter))
			}

			confCode, confBody, _ := postCmd(map[string]any{
				"type":           tc.cmdType,
				"params":         tc.badParam,
				"idempotencyKey": tc.idemKey,
			})
			if confCode != http.StatusConflict {
				t.Fatalf("%s: expected 409 Conflict on different params, got %d (%s)", tc.name, confCode, confBody)
			}
		}
	})

	// ── Part 2: Real Postgres SAVEPOINT fallback (trigger failure on webhook_notifications) + Lost COMMIT on POST /events & WS ──
	t.Run("SavepointTriggerFallbackAndLostCommitOnEvents", func(t *testing.T) {
		countNotifs := func(eventID string) int {
			var cnt int
			if qErr := directPool.QueryRow(ctx,
				`SELECT COUNT(*) FROM webhook_notifications WHERE webhook_subscription_id = $1::uuid AND payload->>'eventId' = $2`,
				sub.ID, simp.CanonicalID(eventID),
			).Scan(&cnt); qErr != nil {
				t.Fatalf("count webhook_notifications: %v", qErr)
			}
			return cnt
		}

		postEv := func(eventID string) (int, string) {
			rawReq, _ := json.Marshal(map[string]any{
				"id":   eventID,
				"type": "signals.status",
				"data": map[string]any{
					"collectedAt": 1700000010000,
					"reason":      "periodic",
					"battery":     map[string]any{"level": 91},
					"network":     map[string]any{"connected": true},
					"sims":        []any{},
				},
			})
			req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/devices/"+devID+"/events", bytes.NewReader(rawReq))
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("x-api-key", reg.ApiKey)
			resp, dErr := srv.Client().Do(req)
			if dErr != nil {
				t.Fatalf("POST /events: %v", dErr)
			}
			b, _ := io.ReadAll(resp.Body)
			_ = resp.Body.Close()
			return resp.StatusCode, string(b)
		}

		// 2a. Real wire COMMIT cut on POST /events (500) -> retry returns 200 and produces strictly 1 WebhookNotification row!
		evLostCommit := simp.NewUUID()
		proxy.cutNextCommit.Store(true)
		code, body := postEv(evLostCommit)
		if code != http.StatusInternalServerError {
			t.Fatalf("expected 500 on real wire COMMIT cut during POST /events, got %d (%s)", code, body)
		}
		// Because simp_state and webhook_notifications committed atomically in the SAME transaction before reply cut,
		// Postgres already has 1 row, and retry returns 200 without duplicating it!
		if got := countNotifs(evLostCommit); got != 1 {
			t.Fatalf("expected atomic Postgres transaction to have committed 1 webhook row even before retry, got %d", got)
		}
		code, body = postEv(evLostCommit)
		if code != http.StatusOK {
			t.Fatalf("expected 200 on retry after lost COMMIT reply, got %d (%s)", code, body)
		}
		if got := countNotifs(evLostCommit); got != 1 {
			t.Fatalf("expected strictly 1 webhook row after retry (0 duplicates), got %d", got)
		}

		// 2b. Install a real BEFORE INSERT trigger on webhook_notifications that raises an exception for a target eventId,
		//     proving SAVEPOINT simp_evt_wh rolls back ONLY the webhook insert (committing the event with 200 / event.ack),
		//     and once removed, replay backfills strictly 1 WebhookNotification row without re-firing OnDeviceEvent!
		evTriggerHTTP := simp.NewUUID()
		evTriggerWS := simp.NewUUID()
		_, err := directPool.Exec(ctx, fmt.Sprintf(`
			CREATE OR REPLACE FUNCTION simp_test_fail_wh_insert() RETURNS trigger AS $$
			BEGIN
				IF NEW.payload->>'eventId' IN (%q, %q) THEN
					RAISE EXCEPTION 'simulated webhook_notifications trigger failure';
				END IF;
				RETURN NEW;
			END;
			$$ LANGUAGE plpgsql;
			DROP TRIGGER IF EXISTS simp_test_fail_wh_trg ON webhook_notifications;
			CREATE TRIGGER simp_test_fail_wh_trg
				BEFORE INSERT ON webhook_notifications
				FOR EACH ROW EXECUTE FUNCTION simp_test_fail_wh_insert();
		`, evTriggerHTTP, evTriggerWS))
		if err != nil {
			t.Fatalf("create trigger: %v", err)
		}
		defer func() {
			_, _ = directPool.Exec(context.Background(), `
				DROP TRIGGER IF EXISTS simp_test_fail_wh_trg ON webhook_notifications;
				DROP FUNCTION IF EXISTS simp_test_fail_wh_insert();
			`)
		}()

		// Attempt 1 (HTTP) with trigger active -> 200 OK, 0 webhook rows, 1 OnDeviceEvent!
		code, body = postEv(evTriggerHTTP)
		if code != http.StatusOK {
			t.Fatalf("expected 200 OK when SAVEPOINT catches webhook trigger failure, got %d (%s)", code, body)
		}
		if got := countNotifs(evTriggerHTTP); got != 0 {
			t.Fatalf("expected 0 webhook rows while trigger active, got %d", got)
		}

		// Attempt 1 (WS) with trigger active -> event.ack, 0 webhook rows, 1 OnDeviceEvent!
		wsURL := "ws" + strings.TrimPrefix(srv.URL, "http") + "/devices/" + devID + "/socket"
		wsConn, _, err := websocket.DefaultDialer.DialContext(ctx, wsURL, http.Header{"x-api-key": []string{reg.ApiKey}})
		if err != nil {
			t.Fatalf("WS dial: %v", err)
		}
		defer wsConn.Close()
		_ = wsConn.WriteJSON(map[string]any{"kind": "hello", "capabilities": []string{"signals", "notifications"}, "health": map[string]any{}})
		var readyMsg map[string]any
		_ = wsConn.SetReadDeadline(time.Now().Add(5 * time.Second))
		if err := wsConn.ReadJSON(&readyMsg); err != nil || readyMsg["kind"] != "ready" {
			t.Fatalf("WS ready: %+v err=%v", readyMsg, err)
		}
		wsEvFrame := map[string]any{
			"kind": "event",
			"id":   evTriggerWS,
			"type": "notifications.posted",
			"data": map[string]any{"key": "pg-trg-ws", "packageName": "com.simp.test", "postTime": 1700000020000},
		}
		readWSUntilEventAck := func() map[string]any {
			for {
				var msg map[string]any
				_ = wsConn.SetReadDeadline(time.Now().Add(5 * time.Second))
				if rErr := wsConn.ReadJSON(&msg); rErr != nil {
					t.Fatalf("expected WS event.ack, read err=%v", rErr)
				}
				if msg["kind"] == "event.ack" {
					return msg
				}
			}
		}
		if err := wsConn.WriteJSON(wsEvFrame); err != nil {
			t.Fatalf("WS write attempt 1: %v", err)
		}
		wsAck1 := readWSUntilEventAck()
		if wsAck1["id"] != evTriggerWS {
			t.Fatalf("expected WS event.ack for %s, got %+v", evTriggerWS, wsAck1)
		}
		if got := countNotifs(evTriggerWS); got != 0 {
			t.Fatalf("expected 0 webhook rows for WS event while trigger active, got %d", got)
		}

		// Drop trigger -> replay Attempt 2 (HTTP & WS) -> strictly 1 webhook row each, OnDeviceEvent stays 1!
		if _, err := directPool.Exec(ctx, `
			DROP TRIGGER IF EXISTS simp_test_fail_wh_trg ON webhook_notifications;
			DROP FUNCTION IF EXISTS simp_test_fail_wh_insert();
		`); err != nil {
			t.Fatalf("drop trigger: %v", err)
		}

		code, body = postEv(evTriggerHTTP)
		if code != http.StatusOK || countNotifs(evTriggerHTTP) != 1 {
			t.Fatalf("expected HTTP replay attempt 2 to backfill 1 webhook row, code=%d body=%s cnt=%d", code, body, countNotifs(evTriggerHTTP))
		}
		if err := wsConn.WriteJSON(wsEvFrame); err != nil {
			t.Fatalf("WS write attempt 2: %v", err)
		}
		wsAck2 := readWSUntilEventAck()
		if wsAck2["id"] != evTriggerWS || countNotifs(evTriggerWS) != 1 {
			t.Fatalf("expected WS replay attempt 2 to backfill 1 webhook row, ack=%+v cnt=%d", wsAck2, countNotifs(evTriggerWS))
		}
		_ = wsConn.Close()

		onDevEventMu.Lock()
		cHTTP := onDevEventCounts[evTriggerHTTP]
		cWS := onDevEventCounts[evTriggerWS]
		onDevEventMu.Unlock()
		if cHTTP != 1 || cWS != 1 {
			t.Fatalf("expected OnDeviceEvent fired once each (HTTP=%d, WS=%d)", cHTTP, cWS)
		}
	})

	// ── Part 3: 100 Acknowledged POST /events + WS {kind:"event"} Under Random TCP Cuts + pg_terminate_backend Chaos ──
	t.Run("Chaos100EventsUnderRandomTCPCutsAndPgTerminateBackend", func(t *testing.T) {
		// Create a dedicated fresh device & webhook subscription so counts are strictly for the 100 chaos events.
		enrChaos, err := adminCli.Enroll(ctx, simp.AllScopes)
		if err != nil {
			t.Fatalf("Enroll chaos: %v", err)
		}
		regChaos, err := adminCli.RegisterDeviceWithToken(ctx, enrChaos.Token, simp.RegisterDeviceInput{FcmToken: "pg-chaos-100-fcm"})
		if err != nil {
			t.Fatalf("Register chaos: %v", err)
		}
		chaosDevID := regChaos.Device.ID
		chaosSub, err := adminCli.CreateWebhook(ctx, simp.CreateWebhookInput{
			Events:        []string{simp.WebhookEventVoiceCall},
			DeliveryURL:   "https://example.com/pg-chaos-100-hook",
			SigningSecret: "pg_chaos_100_secret_xyz",
		})
		if err != nil {
			t.Fatalf("CreateWebhook chaos: %v", err)
		}

		const totalEvents = 100
		const httpEvents = 50
		eventIDs := make([]string, totalEvents)
		for i := range eventIDs {
			eventIDs[i] = simp.NewUUID()
		}

		// Enable random TCP packet cuts (including COMMIT reply cuts) AND concurrent pg_terminate_backend!
		proxy.packetCounter.Store(0)
		proxy.nextChaosPacket.Store(25)
		proxy.chaosCutsFired.Store(0)
		proxy.chaosActive.Store(true)
		stopKiller := make(chan struct{})
		var stopOnce sync.Once
		var killerWG sync.WaitGroup
		var killedBackends atomic.Int32
		stopAllChaos := func() {
			proxy.chaosActive.Store(false)
			stopOnce.Do(func() {
				close(stopKiller)
			})
			killerWG.Wait()
		}
		defer stopAllChaos()

		killerWG.Add(1)
		go func() {
			defer killerWG.Done()
			ticker := time.NewTicker(65 * time.Millisecond)
			defer ticker.Stop()
			for {
				select {
				case <-stopKiller:
					return
				case <-ctx.Done():
					return
				case <-ticker.C:
					var killed bool
					if qErr := directPool.QueryRow(ctx, `
						SELECT COALESCE(bool_or(pg_terminate_backend(pid)), false)
						FROM (
							SELECT pid
							FROM pg_stat_activity
							WHERE datname = current_database()
							  AND pid <> pg_backend_pid()
							  AND application_name = 'simp_pg_chaos_target'
							LIMIT 1
						) sub`).Scan(&killed); qErr == nil && killed {
						killedBackends.Add(1)
					}
				}
			}
		}()

		var workersWG sync.WaitGroup

		// 50 HTTP POST /events across 5 concurrent workers retrying until HTTP 200 (plus occasional post-200 duplicate replay).
		for w := 0; w < 5; w++ {
			startIdx := w * 10
			endIdx := startIdx + 10
			workersWG.Add(1)
			go func(from, to int) {
				defer workersWG.Done()
				for idx := from; idx < to; idx++ {
					eid := eventIDs[idx]
					payload, _ := json.Marshal(map[string]any{
						"id":   eid,
						"type": "voice.call",
						"data": map[string]any{
							"callId": fmt.Sprintf("chaos-http-call-%d", idx),
							"state":  "ringing",
							"mode":   "raw",
						},
					})
					acked := false
					for attempt := 0; attempt < 150 && !acked; attempt++ {
						req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/devices/"+chaosDevID+"/events", bytes.NewReader(payload))
						req.Header.Set("Content-Type", "application/json")
						req.Header.Set("x-api-key", regChaos.ApiKey)
						resp, dErr := srv.Client().Do(req)
						if dErr == nil {
							_, _ = io.Copy(io.Discard, resp.Body)
							_ = resp.Body.Close()
							if resp.StatusCode == http.StatusOK {
								acked = true
								if idx%4 == 0 {
									dupReq, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/devices/"+chaosDevID+"/events", bytes.NewReader(payload))
									dupReq.Header.Set("Content-Type", "application/json")
									dupReq.Header.Set("x-api-key", regChaos.ApiKey)
									if dupResp, dupErr := srv.Client().Do(dupReq); dupErr == nil {
										_, _ = io.Copy(io.Discard, dupResp.Body)
										_ = dupResp.Body.Close()
									}
								}
								break
							}
						}
						time.Sleep(5 * time.Millisecond)
					}
					if !acked {
						t.Errorf("HTTP event[%d] (%s) never reached 200 OK within retry budget", idx, eid)
						return
					}
				}
			}(startIdx, endIdx)
		}

		// 50 WebSocket {kind:"event"} frames reconnecting & replaying unacknowledged events until {kind:"event.ack", id} arrives!
		workersWG.Add(1)
		go func() {
			defer workersWG.Done()
			wsURL := "ws" + strings.TrimPrefix(srv.URL, "http") + "/devices/" + chaosDevID + "/socket"
			var conn *websocket.Conn
			closeConn := func() {
				if conn != nil {
					_ = conn.Close()
					conn = nil
				}
			}
			defer closeConn()

			for idx := httpEvents; idx < totalEvents; idx++ {
				eid := eventIDs[idx]
				frame := map[string]any{
					"kind": "event",
					"id":   eid,
					"type": "voice.call",
					"data": map[string]any{
						"callId": fmt.Sprintf("chaos-ws-call-%d", idx),
						"state":  "active",
						"mode":   "raw",
					},
				}
				acked := false
				for attempt := 0; attempt < 200 && !acked; attempt++ {
					if conn == nil {
						c, wsResp, dErr := websocket.DefaultDialer.DialContext(ctx, wsURL, http.Header{"x-api-key": []string{regChaos.ApiKey}})
						if wsResp != nil && wsResp.Body != nil {
							_ = wsResp.Body.Close()
						}
						if dErr != nil {
							time.Sleep(5 * time.Millisecond)
							continue
						}
						if wErr := c.WriteJSON(map[string]any{
							"kind":         "hello",
							"capabilities": []string{"voice"},
							"health":       map[string]any{},
						}); wErr != nil {
							_ = c.Close()
							time.Sleep(5 * time.Millisecond)
							continue
						}
						var ready map[string]any
						_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
						if rErr := c.ReadJSON(&ready); rErr != nil || ready["kind"] != "ready" {
							_ = c.Close()
							time.Sleep(5 * time.Millisecond)
							continue
						}
						conn = c
					}

					if wErr := conn.WriteJSON(frame); wErr != nil {
						closeConn()
						time.Sleep(5 * time.Millisecond)
						continue
					}
					for {
						var msg map[string]any
						_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
						if rErr := conn.ReadJSON(&msg); rErr != nil {
							closeConn()
							break
						}
						if msg["kind"] == "event.ack" && msg["id"] == eid {
							acked = true
							if idx%5 == 0 {
								_ = conn.WriteJSON(frame)
								var dupMsg map[string]any
								_ = conn.SetReadDeadline(time.Now().Add(2 * time.Second))
								_ = conn.ReadJSON(&dupMsg)
							}
							break
						}
					}
					if !acked {
						time.Sleep(5 * time.Millisecond)
					}
				}
				if !acked {
					t.Errorf("WS event[%d] (%s) never received event.ack within retry budget", idx, eid)
					return
				}
			}
		}()

		workersWG.Wait()

		// Disarm BOTH TCP cuts AND pg_terminate_backend killer before running clean verification queries!
		stopAllChaos()
		if proxy.chaosCutsFired.Load() == 0 && killedBackends.Load() == 0 {
			t.Fatal("expected chaos test to inject TCP cuts and/or pg_terminate_backend kills")
		}
		for i := 0; i < 4; i++ {
			if err := proxiedPool.Ping(ctx); err == nil {
				break
			}
			time.Sleep(15 * time.Millisecond)
		}

		// Verify all 100 events are retained in device state and strictly 100 unique WebhookNotification rows exist (0 lost, 0 duplicates)!
		storedEvents, err := adminCli.ListEvents(ctx, chaosDevID, 0, "")
		if err != nil {
			t.Fatalf("ListEvents: %v", err)
		}
		if len(storedEvents) != totalEvents {
			t.Fatalf("expected %d stored device events, got %d", totalEvents, len(storedEvents))
		}

		var totalNotifRows, distinctEventNotifRows int
		if err := directPool.QueryRow(ctx, `
			SELECT COUNT(*), COUNT(DISTINCT payload->>'eventId')
			FROM webhook_notifications
			WHERE webhook_subscription_id = $1::uuid`,
			chaosSub.ID,
		).Scan(&totalNotifRows, &distinctEventNotifRows); err != nil {
			t.Fatalf("query chaos webhook_notifications: %v", err)
		}
		if totalNotifRows != totalEvents || distinctEventNotifRows != totalEvents {
			t.Fatalf("expected strictly %d webhook_notifications (0 lost, 0 duplicates), got total=%d distinct=%d",
				totalEvents, totalNotifRows, distinctEventNotifRows)
		}

		for i, eid := range eventIDs {
			var perEvent int
			if err := directPool.QueryRow(ctx, `
				SELECT COUNT(*)
				FROM webhook_notifications
				WHERE webhook_subscription_id = $1::uuid
				  AND payload->>'eventId' = $2`,
				chaosSub.ID, simp.CanonicalID(eid),
			).Scan(&perEvent); err != nil {
				t.Fatalf("check event[%d] (%s): %v", i, eid, err)
			}
			if perEvent != 1 {
				t.Fatalf("event[%d] (%s) expected strictly 1 webhook_notification row, got %d", i, eid, perEvent)
			}
		}
	})
}

func TestPostgresMultiGatewayCrossProcessDispatchGuardAndLowercaseBearer(t *testing.T) {
	ctx := context.Background()
	pool1 := openTestPool(t)
	dbURL := os.Getenv("SIMP_TEST_DATABASE_URL")

	pool2, err := pgxpool.New(ctx, dbURL)
	if err != nil {
		t.Fatalf("pgxpool.New pool2: %v", err)
	}
	defer pool2.Close()

	lockPool, err := pgxpool.New(ctx, dbURL)
	if err != nil {
		t.Fatalf("pgxpool.New lockPool: %v", err)
	}
	defer lockPool.Close()

	stores1 := postgres.NewStores(pool1)
	state1 := postgres.NewStateStore(pool1)
	stores2 := postgres.NewStores(pool2)
	state2 := postgres.NewStateStore(pool2)

	guard1, ok := stores1.Sms.(simp.SmsDispatchGuardStore)
	if !ok {
		t.Fatal("expected postgres.SmsStore to implement simp.SmsDispatchGuardStore")
	}
	guard2, ok := stores2.Sms.(simp.SmsDispatchGuardStore)
	if !ok {
		t.Fatal("expected pool2 postgres.SmsStore to implement simp.SmsDispatchGuardStore")
	}

	// 1. Verify single-connection advisory-lock multiplexing + zero idle connections + MaxConns<=1 no-op safety.
	devM1 := simp.NewUUID()
	devM2 := simp.NewUUID()
	rel1a, err := guard1.AcquireDispatchGuard(ctx, devM1)
	if err != nil {
		t.Fatalf("AcquireDispatchGuard devM1 #1: %v", err)
	}
	rel1b, err := guard1.AcquireDispatchGuard(ctx, strings.ToUpper(devM1))
	if err != nil {
		rel1a()
		t.Fatalf("AcquireDispatchGuard devM1 #2: %v", err)
	}
	rel2, err := guard1.AcquireDispatchGuard(ctx, devM2)
	if err != nil {
		rel1b()
		rel1a()
		t.Fatalf("AcquireDispatchGuard devM2: %v", err)
	}
	if acq := pool1.Stat().AcquiredConns(); acq != 1 {
		rel2()
		rel1b()
		rel1a()
		t.Fatalf("expected all active dispatches multiplexed over 1 acquired conn, got %d", acq)
	}
	if active, hErr := guard2.HasActiveDispatch(ctx, devM1); hErr != nil || !active {
		t.Fatalf("expected HasActiveDispatch(devM1)==true across pools, got active=%v err=%v", active, hErr)
	}
	if active, hErr := guard2.HasActiveDispatch(ctx, devM2); hErr != nil || !active {
		t.Fatalf("expected HasActiveDispatch(devM2)==true across pools, got active=%v err=%v", active, hErr)
	}
	if active, hErr := guard2.HasActiveDispatch(ctx, simp.NewUUID()); hErr != nil || active {
		t.Fatalf("expected HasActiveDispatch(unrelated)==false, got active=%v err=%v", active, hErr)
	}
	rel1a()
	if active, hErr := guard2.HasActiveDispatch(ctx, devM1); hErr != nil || !active {
		t.Fatalf("expected HasActiveDispatch(devM1) still true while ref #2 active, got active=%v err=%v", active, hErr)
	}
	rel1b()
	if active, hErr := guard2.HasActiveDispatch(ctx, devM1); hErr != nil || active {
		t.Fatalf("expected HasActiveDispatch(devM1)==false after last ref released, got active=%v err=%v", active, hErr)
	}
	if active, hErr := guard2.HasActiveDispatch(ctx, devM2); hErr != nil || !active {
		t.Fatalf("expected HasActiveDispatch(devM2) still true, got active=%v err=%v", active, hErr)
	}
	rel2()
	if active, hErr := guard2.HasActiveDispatch(ctx, devM2); hErr != nil || active {
		t.Fatalf("expected HasActiveDispatch(devM2)==false after release, got active=%v err=%v", active, hErr)
	}
	if acq := pool1.Stat().AcquiredConns(); acq != 0 {
		t.Fatalf("expected 0 idle connections held after totalActive==0, got %d", acq)
	}

	singleCfg, err := pgxpool.ParseConfig(dbURL)
	if err != nil {
		t.Fatalf("ParseConfig: %v", err)
	}
	singleCfg.MaxConns = 1
	singlePool, err := pgxpool.NewWithConfig(ctx, singleCfg)
	if err != nil {
		t.Fatalf("NewWithConfig MaxConns=1: %v", err)
	}
	defer singlePool.Close()
	singleSms := postgres.NewSmsStore(singlePool)
	noopRel, err := singleSms.AcquireDispatchGuard(ctx, devM1)
	if err != nil {
		t.Fatalf("MaxConns=1 AcquireDispatchGuard: %v", err)
	}
	if acq := singlePool.Stat().AcquiredConns(); acq != 0 {
		noopRel()
		t.Fatalf("expected MaxConns=1 AcquireDispatchGuard not to pin the sole pool connection, got %d", acq)
	}
	noopRel()

	// 2. Two independent Gateway instances sharing PostgreSQL during a 4.5s simp_state FOR UPDATE stall.
	const secret = "pg-multigw-secret"
	var failedOnEventCount atomic.Int32
	onEvent := func(_ context.Context, event string, sms simp.Sms) error {
		if event == simp.WebhookEventMessageFailed || sms.Status == "failed" {
			failedOnEventCount.Add(1)
		}
		return nil
	}
	fcmCfg := simp.FcmConfig{
		ProjectID: "pg-multigw",
		SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
			return simp.FcmResponseItem{Success: true, MessageID: "pg-multigw-fcm"}, nil
		},
	}

	gw1, err := gateway.New(gateway.Config{
		Stores:       stores1,
		State:        state1,
		ServerSecret: secret,
		Fcm:          fcmCfg,
		OnEvent:      onEvent,
	})
	if err != nil {
		t.Fatalf("gateway.New gw1: %v", err)
	}
	defer gw1.Close()
	srv1 := httptest.NewServer(gw1)
	defer srv1.Close()

	gw2, err := gateway.New(gateway.Config{
		Stores:       stores2,
		State:        state2,
		ServerSecret: secret,
		Fcm:          fcmCfg,
		OnEvent:      onEvent,
	})
	if err != nil {
		t.Fatalf("gateway.New gw2: %v", err)
	}
	defer gw2.Close()
	srv2 := httptest.NewServer(gw2)
	defer srv2.Close()

	cli1, err := client.New(client.Options{
		URL:        srv1.URL,
		Secret:     secret,
		HTTPClient: srv1.Client(),
	})
	if err != nil {
		t.Fatalf("client.New cli1: %v", err)
	}
	cli2, err := client.New(client.Options{
		URL:        srv2.URL,
		Secret:     secret,
		HTTPClient: srv2.Client(),
	})
	if err != nil {
		t.Fatalf("client.New cli2: %v", err)
	}

	enr, err := cli1.Enroll(ctx, []simp.Scope{simp.ScopeSMS})
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := cli1.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{
		FcmToken: "pg-multigw-tok",
	})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID

	sub, err := cli1.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{simp.WebhookEventMessageFailed},
		DeliveryURL:   "https://example.com/pg-multigw-failed",
		SigningSecret: "pg-multigw-wh-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	// Verify lowercase "Authorization: bearer <secret>" works end-to-end against HTTP gateway.
	bearerReq, err := http.NewRequestWithContext(ctx, http.MethodGet, srv2.URL+"/devices", nil)
	if err != nil {
		t.Fatalf("NewRequest lowercase bearer: %v", err)
	}
	bearerReq.Header.Set("Authorization", "bearer "+secret)
	bearerResp, err := srv2.Client().Do(bearerReq)
	if err != nil {
		t.Fatalf("Do lowercase bearer: %v", err)
	}
	_ = bearerResp.Body.Close()
	if bearerResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 OK with lowercase Authorization: bearer header, got %d", bearerResp.StatusCode)
	}

	// Hold SELECT data FROM simp_state WHERE id = 'device:<id>' FOR UPDATE for 4.5s in a separate transaction.
	stateKey := "device:" + simp.CanonicalID(devID)
	lockTx, err := lockPool.Begin(ctx)
	if err != nil {
		t.Fatalf("lockPool.Begin: %v", err)
	}
	lockedTxOpen := true
	defer func() {
		if lockedTxOpen {
			_ = lockTx.Rollback(context.Background())
		}
	}()
	var lockedRaw []byte
	if err := lockTx.QueryRow(ctx, `SELECT data FROM simp_state WHERE id = $1 FOR UPDATE`, stateKey).Scan(&lockedRaw); err != nil {
		t.Fatalf("SELECT simp_state FOR UPDATE: %v", err)
	}

	type sendOutcome struct {
		res *simp.SendSMSResult
		err error
	}
	sendDone := make(chan sendOutcome, 1)
	go func() {
		res, sErr := cli1.SendSMS(ctx, devID, simp.SendSMSInput{
			Message:    "multi-gw-inflight-4.5s-stall",
			Recipients: []string{"+15556667777"},
		})
		sendDone <- sendOutcome{res: res, err: sErr}
	}()

	// Wait until gw1 has committed the pending Sms row and is blocked on simp_state FOR UPDATE.
	var inflightSmsID string
	waitRowDeadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(waitRowDeadline) {
		var st string
		qErr := lockPool.QueryRow(ctx,
			`SELECT id::text, status FROM sms WHERE device_id = $1::uuid AND message = 'multi-gw-inflight-4.5s-stall' LIMIT 1`,
			simp.CanonicalID(devID),
		).Scan(&inflightSmsID, &st)
		if qErr == nil && inflightSmsID != "" {
			if st != "pending" {
				t.Fatalf("expected newly inserted Sms row to be pending, got %q", st)
			}
			break
		}
		time.Sleep(15 * time.Millisecond)
	}
	if inflightSmsID == "" {
		t.Fatal("timed out waiting for gw1 to insert pending Sms row before simp_state lock")
	}
	if active, hErr := guard2.HasActiveDispatch(ctx, devID); hErr != nil || !active {
		t.Fatalf("expected gw2 HasActiveDispatch==true while gw1 send is stalled on simp_state, got active=%v err=%v", active, hErr)
	}

	// Hold the simp_state row lock for 4.5s while gw2 sweeps GET /devices/{id}/messages every 400ms.
	stallDeadline := time.Now().Add(4500 * time.Millisecond)
	sweeps := 0
	for time.Now().Before(stallDeadline) {
		page, gErr := cli2.GetMessages(ctx, devID, simp.ListSmsOptions{
			Type:  "sent",
			Page:  1,
			Limit: 50,
		})
		if gErr != nil {
			t.Fatalf("gw2 GET /messages sweep #%d failed during stall: %v", sweeps+1, gErr)
		}
		sweeps++
		if len(page.Data) != 1 || page.Data[0].Status != "pending" || page.Data[0].ErrorCode != nil {
			t.Fatalf("gw2 sweep #%d falsely mutated gw1's live in-flight SMS during 4.5s stall: %+v", sweeps, page.Data)
		}
		select {
		case out := <-sendDone:
			t.Fatalf("expected gw1 SendSMS to remain blocked while lockTx held FOR UPDATE, returned early: res=%+v err=%v", out.res, out.err)
		default:
		}
		if rem := time.Until(stallDeadline); rem > 0 {
			sleepDur := 400 * time.Millisecond
			if rem < sleepDur {
				sleepDur = rem
			}
			time.Sleep(sleepDur)
		}
	}
	if sweeps < 10 {
		t.Fatalf("expected at least 10 gw2 sweeps during 4.5s stall, ran %d", sweeps)
	}

	// Release simp_state lock and verify gw1's POST /send-sms succeeds (200) with 0 false DISPATCH_INTERRUPTED.
	if err := lockTx.Rollback(ctx); err != nil {
		t.Fatalf("lockTx.Rollback: %v", err)
	}
	lockedTxOpen = false

	var sendOut sendOutcome
	select {
	case sendOut = <-sendDone:
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for gw1 SendSMS to complete after releasing simp_state lock")
	}
	if sendOut.err != nil || sendOut.res == nil || len(sendOut.res.SmsIDs) != 1 || sendOut.res.Fcm.SuccessCount != 1 {
		t.Fatalf("expected gw1 POST /send-sms to succeed (200 OK), got res=%+v err=%v", sendOut.res, sendOut.err)
	}

	// Sweep gw2 again after completion and verify Sms remains pending, command is queued, and 0 failed webhooks exist.
	postPage, err := cli2.GetMessages(ctx, devID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 50})
	if err != nil {
		t.Fatalf("gw2 post-stall GET /messages: %v", err)
	}
	if len(postPage.Data) != 1 || postPage.Data[0].Status != "pending" || postPage.Data[0].ErrorCode != nil {
		t.Fatalf("expected Sms row to remain pending after gw1 send finished, got %+v", postPage.Data)
	}
	if failedOnEventCount.Load() != 0 {
		t.Fatalf("expected 0 message.failed OnEvent transitions, got %d", failedOnEventCount.Load())
	}
	notifs, err := cli2.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageFailed,
		Page:                  1,
		Limit:                 10,
	})
	if err != nil || notifs.Meta.Total != 0 {
		t.Fatalf("expected 0 message.failed webhook notifications, got %+v err=%v", notifs, err)
	}

	devCli2, err := client.New(client.Options{
		URL:          srv2.URL,
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   srv2.Client(),
	})
	if err != nil {
		t.Fatalf("client.New devCli2: %v", err)
	}
	var pendingCmds []simp.CommandDelivery
	if err := devCli2.Request(ctx, http.MethodGet, "devices/"+devID+"/commands", nil, nil, &pendingCmds); err != nil {
		t.Fatalf("devCli2 GET /commands: %v", err)
	}
	if len(pendingCmds) != 1 {
		t.Fatalf("expected 1 queued sms.send command for gw1's send, got %d", len(pendingCmds))
	}

	if active, hErr := guard2.HasActiveDispatch(ctx, devID); hErr != nil || active {
		t.Fatalf("expected HasActiveDispatch==false after gw1 send returned, got active=%v err=%v", active, hErr)
	}
	if acq := pool1.Stat().AcquiredConns(); acq != 0 {
		t.Fatalf("expected pool1 to hold 0 idle connections after gw1 send returned, got %d", acq)
	}

	// 3. Once no live dispatch guard is held, an uncommitted pending SENT row aged > 2s DOES reconcile to DISPATCH_INTERRUPTED.
	one := 1
	orphanMsg := "uncommitted-stale-orphan"
	orphanRecip := "+15556668888"
	staleReqAt := time.Now().UTC().Add(-4 * time.Second)
	orphanBatch, err := stores1.Sms.CreateBatch(ctx, simp.NewSmsBatch{
		DeviceID:       devID,
		Message:        &orphanMsg,
		RecipientCount: &one,
		Status:         "pending",
	})
	if err != nil {
		t.Fatalf("CreateBatch orphan: %v", err)
	}
	orphanRow, err := stores1.Sms.Create(ctx, simp.NewSms{
		DeviceID:    devID,
		SmsBatchID:  &orphanBatch.ID,
		Message:     &orphanMsg,
		Type:        "SENT",
		Recipient:   &orphanRecip,
		Status:      "pending",
		RequestedAt: &staleReqAt,
	})
	if err != nil {
		t.Fatalf("Create orphan Sms: %v", err)
	}

	afterOrphanPage, err := cli2.GetMessages(ctx, devID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 50})
	if err != nil {
		t.Fatalf("gw2 GET /messages orphan reconcile: %v", err)
	}
	if len(afterOrphanPage.Data) != 2 {
		t.Fatalf("expected 2 SENT messages (1 pending command-backed + 1 reconciled orphan), got %+v", afterOrphanPage.Data)
	}
	byID := make(map[string]simp.Sms, 2)
	for _, m := range afterOrphanPage.Data {
		byID[m.ID] = m
	}
	if liveRow := byID[simp.CanonicalID(inflightSmsID)]; liveRow.Status != "pending" || liveRow.ErrorCode != nil {
		t.Fatalf("command-backed Sms row must remain pending during orphan reconciliation, got %+v", liveRow)
	}
	if recOrphan := byID[simp.CanonicalID(orphanRow.ID)]; recOrphan.Status != "failed" || recOrphan.ErrorCode == nil || *recOrphan.ErrorCode != "DISPATCH_INTERRUPTED" {
		t.Fatalf("expected stale uncommitted orphan reconciled to DISPATCH_INTERRUPTED, got %+v", recOrphan)
	}
	if failedOnEventCount.Load() != 1 {
		t.Fatalf("expected strictly 1 message.failed OnEvent for true orphan, got %d", failedOnEventCount.Load())
	}
	notifsAfter, err := cli2.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageFailed,
		Page:                  1,
		Limit:                 10,
	})
	if err != nil || notifsAfter.Meta.Total != 1 {
		t.Fatalf("expected strictly 1 message.failed webhook notification for true orphan, got %+v err=%v", notifsAfter, err)
	}
}

func prepareIsolatedW13PostgresSchema(t *testing.T, schemaName string) string {
	t.Helper()
	dbURL := os.Getenv("SIMP_TEST_DATABASE_URL")
	if dbURL == "" {
		t.Skip("SIMP_TEST_DATABASE_URL is not set; skipping live PostgreSQL compound fault tests")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	adminPool, err := pgxpool.New(ctx, dbURL)
	if err != nil {
		t.Fatalf("pgxpool.New admin: %v", err)
	}
	rawDDL, err := os.ReadFile(filepath.Join("..", "..", "schema.sql"))
	if err != nil {
		adminPool.Close()
		t.Fatalf("ReadFile ../../schema.sql: %v", err)
	}
	if _, err := adminPool.Exec(ctx, `DROP SCHEMA IF EXISTS `+schemaName+` CASCADE; CREATE SCHEMA `+schemaName); err != nil {
		adminPool.Close()
		t.Fatalf("CREATE SCHEMA %s: %v", schemaName, err)
	}

	cfg, err := pgxpool.ParseConfig(dbURL)
	if err != nil {
		adminPool.Close()
		t.Fatalf("ParseConfig: %v", err)
	}
	if cfg.ConnConfig.RuntimeParams == nil {
		cfg.ConnConfig.RuntimeParams = make(map[string]string)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = schemaName + ",public"
	schemaPool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		adminPool.Close()
		t.Fatalf("NewWithConfig schemaPool: %v", err)
	}
	cleanDDL := strings.ReplaceAll(string(rawDDL), `create extension if not exists "pgcrypto";`, "")
	if _, err := schemaPool.Exec(ctx, cleanDDL); err != nil {
		schemaPool.Close()
		adminPool.Close()
		t.Fatalf("apply schema.sql to %s: %v", schemaName, err)
	}
	schemaPool.Close()

	t.Cleanup(func() {
		cctx, ccancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer ccancel()
		_, _ = adminPool.Exec(cctx, `DROP SCHEMA IF EXISTS `+schemaName+` CASCADE`)
		adminPool.Close()
	})
	return dbURL
}

func openNamedSchemaPool(t *testing.T, dbURL, schemaName, appName string, maxConns int32) *pgxpool.Pool {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	cfg, err := pgxpool.ParseConfig(dbURL)
	if err != nil {
		t.Fatalf("ParseConfig(%s): %v", appName, err)
	}
	if maxConns > 0 {
		cfg.MaxConns = maxConns
	}
	if cfg.ConnConfig.RuntimeParams == nil {
		cfg.ConnConfig.RuntimeParams = make(map[string]string)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = schemaName + ",public"
	cfg.ConnConfig.RuntimeParams["application_name"] = appName

	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatalf("NewWithConfig(%s): %v", appName, err)
	}
	t.Cleanup(func() {
		pool.Close()
	})
	return pool
}

// tcpBlackholeProxy proxies TCP connections to targetAddr, supporting on-demand blackholing
// (freezing packet forwarding without closing sockets) followed by immediate TCP RST on all active sockets.
type tcpBlackholeProxy struct {
	ln         net.Listener
	targetAddr string

	mu         sync.Mutex
	closed     bool
	blackholed bool
	unblockCh  chan struct{}
	conns      map[*net.TCPConn]struct{}
	wg         sync.WaitGroup
}

func newTCPBlackholeProxy(t *testing.T, targetAddr string) *tcpBlackholeProxy {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("net.Listen proxy: %v", err)
	}
	p := &tcpBlackholeProxy{
		ln:         ln,
		targetAddr: targetAddr,
		unblockCh:  make(chan struct{}),
		conns:      make(map[*net.TCPConn]struct{}),
	}
	close(p.unblockCh) // initially not blackholed

	p.wg.Add(1)
	go p.acceptLoop()
	t.Cleanup(func() {
		p.Close()
	})
	return p
}

func (p *tcpBlackholeProxy) Addr() string {
	return p.ln.Addr().String()
}

func (p *tcpBlackholeProxy) StartBlackhole() {
	p.mu.Lock()
	if !p.blackholed {
		p.blackholed = true
		p.unblockCh = make(chan struct{})
	}
	p.mu.Unlock()
}

func (p *tcpBlackholeProxy) ResetAllAndRecover() {
	p.mu.Lock()
	if p.blackholed {
		p.blackholed = false
		close(p.unblockCh)
	}
	active := make([]*net.TCPConn, 0, len(p.conns))
	for c := range p.conns {
		active = append(active, c)
	}
	p.conns = make(map[*net.TCPConn]struct{})
	p.mu.Unlock()

	for _, c := range active {
		_ = c.SetLinger(0)
		_ = c.Close()
	}
}

func (p *tcpBlackholeProxy) Close() {
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return
	}
	p.closed = true
	if p.blackholed {
		p.blackholed = false
		close(p.unblockCh)
	}
	active := make([]*net.TCPConn, 0, len(p.conns))
	for c := range p.conns {
		active = append(active, c)
	}
	p.conns = make(map[*net.TCPConn]struct{})
	p.mu.Unlock()

	_ = p.ln.Close()
	for _, c := range active {
		_ = c.SetLinger(0)
		_ = c.Close()
	}
	p.wg.Wait()
}

func (p *tcpBlackholeProxy) registerConn(c *net.TCPConn) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		return false
	}
	p.conns[c] = struct{}{}
	return true
}

func (p *tcpBlackholeProxy) unregisterConn(c *net.TCPConn) {
	p.mu.Lock()
	delete(p.conns, c)
	p.mu.Unlock()
}

func (p *tcpBlackholeProxy) waitIfBlackholed() bool {
	p.mu.Lock()
	bh := p.blackholed
	ch := p.unblockCh
	closed := p.closed
	p.mu.Unlock()
	if closed {
		return false
	}
	if bh {
		<-ch
		return false // connection is reset upon blackhole end
	}
	return true
}

func (p *tcpBlackholeProxy) acceptLoop() {
	defer p.wg.Done()
	for {
		clientRaw, err := p.ln.Accept()
		if err != nil {
			return
		}
		clientTCP, _ := clientRaw.(*net.TCPConn)
		if !p.registerConn(clientTCP) {
			_ = clientRaw.Close()
			continue
		}
		p.wg.Add(1)
		go func(cConn *net.TCPConn) {
			defer p.wg.Done()
			defer func() {
				p.unregisterConn(cConn)
				_ = cConn.Close()
			}()

			// If accepted during blackhole, freeze before dialing backend until blackhole ends + RSTs.
			if !p.waitIfBlackholed() {
				_ = cConn.SetLinger(0)
				return
			}
			backendRaw, dErr := net.DialTimeout("tcp", p.targetAddr, 5*time.Second)
			if dErr != nil {
				return
			}
			backendTCP, _ := backendRaw.(*net.TCPConn)
			if !p.registerConn(backendTCP) {
				_ = backendRaw.Close()
				return
			}
			defer func() {
				p.unregisterConn(backendTCP)
				_ = backendTCP.Close()
			}()

			pump := func(src, dst *net.TCPConn) {
				buf := make([]byte, 16*1024)
				for {
					if !p.waitIfBlackholed() {
						return
					}
					n, rErr := src.Read(buf)
					if n > 0 {
						if !p.waitIfBlackholed() {
							return
						}
						if _, wErr := dst.Write(buf[:n]); wErr != nil {
							return
						}
					}
					if rErr != nil {
						return
					}
				}
			}

			var pairWG sync.WaitGroup
			pairWG.Add(2)
			go func() {
				defer pairWG.Done()
				pump(cConn, backendTCP)
				_ = backendTCP.CloseWrite()
			}()
			go func() {
				defer pairWG.Done()
				pump(backendTCP, cConn)
				_ = cConn.CloseWrite()
			}()
			pairWG.Wait()
		}(clientTCP)
	}
}

func TestPostgresR13MultiGatewayCompoundFaultsZeroFalseDispatchInterrupted(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()

	// Verify devices_api_key_hash_idx is created by schema.sql.
	t.Run("SchemaApiKeyHashIndexExists", func(t *testing.T) {
		schemaName := "simp_go_w13_idx_check"
		dbURL := prepareIsolatedW13PostgresSchema(t, schemaName)
		pool := openNamedSchemaPool(t, dbURL, schemaName, "simp_go_w13_idx_pool", 4)
		var exists bool
		if err := pool.QueryRow(ctx, `
			SELECT EXISTS (
				SELECT 1 FROM pg_indexes
				WHERE schemaname = $1 AND tablename = 'devices' AND indexname = 'devices_api_key_hash_idx'
			)`, schemaName).Scan(&exists); err != nil {
			t.Fatalf("query pg_indexes: %v", err)
		}
		if !exists {
			t.Fatal("expected devices_api_key_hash_idx in schema.sql")
		}
	})

	// Scenario 1: Guard connection killed via pg_terminate_backend during 5s simp_state lock
	// + 16 concurrent sends + second active device guard preserved + atomic TransitionSMSStatus predicate.
	t.Run("GuardKilledDuring5sLockWith16ConcurrentSendsAndMultiDeviceRelock", func(t *testing.T) {
		schemaName := "simp_go_w13_scn1"
		dbURL := prepareIsolatedW13PostgresSchema(t, schemaName)
		const gw1App = "simp_go_w13_scn1_gw1"
		pool1 := openNamedSchemaPool(t, dbURL, schemaName, gw1App, 28)
		pool2 := openNamedSchemaPool(t, dbURL, schemaName, "simp_go_w13_scn1_gw2", 10)
		lockPool := openNamedSchemaPool(t, dbURL, schemaName, "simp_go_w13_scn1_lock", 6)

		stores1 := postgres.NewStores(pool1)
		state1 := postgres.NewStateStore(pool1)
		stores2 := postgres.NewStores(pool2)
		state2 := postgres.NewStateStore(pool2)
		guard1 := stores1.Sms.(simp.SmsDispatchGuardStore)
		guard2 := stores2.Sms.(simp.SmsDispatchGuardStore)
		atomicSms2 := stores2.Sms.(simp.AtomicSmsStatusStore)

		const secret = "w13-scn1-secret"
		var failedEvents atomic.Int32
		onEvent := func(_ context.Context, event string, sms simp.Sms) error {
			if event == simp.WebhookEventMessageFailed || sms.Status == "failed" {
				failedEvents.Add(1)
			}
			return nil
		}
		fcmCfg := simp.FcmConfig{
			ProjectID: "w13-scn1",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "w13-fcm"}, nil
			},
		}

		gw1, err := gateway.New(gateway.Config{Stores: stores1, State: state1, ServerSecret: secret, Fcm: fcmCfg, OnEvent: onEvent})
		if err != nil {
			t.Fatalf("gw1: %v", err)
		}
		srv1 := httptest.NewServer(gw1)
		defer func() {
			srv1.Close()
			_ = gw1.Close()
		}()

		gw2, err := gateway.New(gateway.Config{Stores: stores2, State: state2, ServerSecret: secret, Fcm: fcmCfg, OnEvent: onEvent})
		if err != nil {
			t.Fatalf("gw2: %v", err)
		}
		srv2 := httptest.NewServer(gw2)
		defer func() {
			srv2.Close()
			_ = gw2.Close()
		}()

		cli1, _ := client.New(client.Options{URL: srv1.URL, Secret: secret, HTTPClient: srv1.Client()})
		cli2, _ := client.New(client.Options{URL: srv2.URL, Secret: secret, HTTPClient: srv2.Client()})

		enr1, _ := cli1.Enroll(ctx, []simp.Scope{simp.ScopeSMS})
		reg1, err := cli1.RegisterDeviceWithToken(ctx, enr1.Token, simp.RegisterDeviceInput{FcmToken: "w13-scn1-tok1"})
		if err != nil {
			t.Fatalf("Register dev1: %v", err)
		}
		dev1 := reg1.Device.ID

		enr2, _ := cli1.Enroll(ctx, []simp.Scope{simp.ScopeSMS})
		reg2, err := cli1.RegisterDeviceWithToken(ctx, enr2.Token, simp.RegisterDeviceInput{FcmToken: "w13-scn1-tok2"})
		if err != nil {
			t.Fatalf("Register dev2: %v", err)
		}
		dev2 := reg2.Device.ID

		sub, err := cli1.CreateWebhook(ctx, simp.CreateWebhookInput{
			Events:        []string{simp.WebhookEventMessageFailed},
			DeliveryURL:   "https://example.com/w13-scn1",
			SigningSecret: "w13-scn1-wh",
		})
		if err != nil {
			t.Fatalf("CreateWebhook: %v", err)
		}

		// Hold an active guard ref on dev2 in gw1 before killing lockConn so we also verify multi-device re-locking!
		relDev2, err := guard1.AcquireDispatchGuard(ctx, dev2)
		if err != nil {
			t.Fatalf("AcquireDispatchGuard dev2: %v", err)
		}
		defer relDev2()

		// Lock simp_state row for dev1 for 5.0 seconds.
		lockTx, err := lockPool.Begin(ctx)
		if err != nil {
			t.Fatalf("lockPool.Begin: %v", err)
		}
		lockTxOpen := true
		defer func() {
			if lockTxOpen {
				_ = lockTx.Rollback(context.Background())
			}
		}()
		var rawState []byte
		if err := lockTx.QueryRow(ctx, `SELECT data FROM simp_state WHERE id = $1 FOR UPDATE`, "device:"+simp.CanonicalID(dev1)).Scan(&rawState); err != nil {
			t.Fatalf("SELECT simp_state FOR UPDATE: %v", err)
		}

		// Fire 16 concurrent POST /devices/{dev1}/send-sms requests against gw1.
		const concurrentSends = 16
		type sendOutcome struct {
			res *simp.SendSMSResult
			err error
		}
		outcomesCh := make(chan sendOutcome, concurrentSends)
		for i := 0; i < concurrentSends; i++ {
			go func(idx int) {
				res, sErr := cli1.SendSMS(ctx, dev1, simp.SendSMSInput{
					Message:    fmt.Sprintf("w13-scn1-msg-%02d", idx),
					Recipients: []string{fmt.Sprintf("+1555810%04d", idx)},
				})
				outcomesCh <- sendOutcome{res: res, err: sErr}
			}(i)
		}

		// Wait until all 16 pending Sms rows are committed in PostgreSQL and blocked on simp_state FOR UPDATE.
		waitDeadline := time.Now().Add(4 * time.Second)
		var sampleSmsID string
		for time.Now().Before(waitDeadline) {
			var cnt int
			_ = lockPool.QueryRow(ctx, `SELECT COUNT(*) FROM sms WHERE device_id = $1::uuid AND status = 'pending'`, simp.CanonicalID(dev1)).Scan(&cnt)
			if cnt == concurrentSends {
				_ = lockPool.QueryRow(ctx, `SELECT id::text FROM sms WHERE device_id = $1::uuid LIMIT 1`, simp.CanonicalID(dev1)).Scan(&sampleSmsID)
				break
			}
			time.Sleep(20 * time.Millisecond)
		}
		if sampleSmsID == "" {
			t.Fatal("timed out waiting for 16 concurrent pending Sms rows to commit before simp_state lock")
		}

		// Terminate gw1's idle session guard connection (s.lockConn) TWICE during the 5.0s simp_state stall,
		// while gw2 sweeps GET /messages every 200ms AND directly tests TransitionSMSStatus atomic predicate!
		killIdleGuardConn := func() int {
			var killed int
			_ = lockPool.QueryRow(ctx, `
				SELECT COUNT(*) FROM (
					SELECT pg_terminate_backend(a.pid)
					FROM pg_stat_activity a
					WHERE a.datname = current_database()
					  AND a.application_name = $1
					  AND a.state = 'idle'
					  AND a.pid <> pg_backend_pid()
				) t`, gw1App).Scan(&killed)
			return killed
		}

		if k := killIdleGuardConn(); k < 1 {
			t.Fatalf("expected to terminate gw1 idle guard connection #1, killed=%d", k)
		}

		stallStart := time.Now()
		killedSecond := false
		sweeps := 0
		for time.Since(stallStart) < 5*time.Second {
			if !killedSecond && time.Since(stallStart) >= 1500*time.Millisecond {
				// Confirm background guard-keeper re-locked BOTH dev1 AND dev2 before killing it a second time!
				act1, e1 := guard2.HasActiveDispatch(ctx, dev1)
				act2, e2 := guard2.HasActiveDispatch(ctx, dev2)
				if e1 != nil || !act1 || e2 != nil || !act2 {
					t.Fatalf("expected multi-device guard-keeper to hold BOTH dev1 (%v, %v) and dev2 (%v, %v)", act1, e1, act2, e2)
				}
				if k2 := killIdleGuardConn(); k2 < 1 {
					t.Fatalf("expected background guard-keeper to have reconnected idle lockConn before kill #2, killed=%d", k2)
				}
				killedSecond = true
			}

			// Even right after lockConn kill, pg_advisory_xact_lock_shared on the 16 in-flight transactions
			// MUST keep atomic TransitionSMSStatus(DISPATCH_INTERRUPTED) blocked in PostgreSQL!
			code := "DISPATCH_INTERRUPTED"
			msg := "direct atomic probe"
			nowUTC := time.Now().UTC()
			_, transitioned, tErr := atomicSms2.TransitionSMSStatus(ctx, simp.AtomicSmsStatusParams{
				DeviceID:      simp.CanonicalID(dev1),
				SmsID:         simp.CanonicalID(sampleSmsID),
				Status:        "failed",
				FailedAt:      &nowUTC,
				ErrorCode:     &code,
				ErrorMessage:  &msg,
				OnlyIfPending: true,
			})
			if tErr != nil || transitioned {
				t.Fatalf("expected PostgreSQL TransitionSMSStatus atomic advisory lock predicate to refuse DISPATCH_INTERRUPTED, transitioned=%v err=%v", transitioned, tErr)
			}

			page, gErr := cli2.GetMessages(ctx, dev1, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 50})
			if gErr != nil {
				t.Fatalf("gw2 sweep #%d failed: %v", sweeps+1, gErr)
			}
			sweeps++
			if len(page.Data) != concurrentSends {
				t.Fatalf("gw2 sweep #%d expected %d rows, got %d", sweeps, concurrentSends, len(page.Data))
			}
			for _, m := range page.Data {
				if m.Status != "pending" || m.ErrorCode != nil {
					t.Fatalf("gw2 sweep #%d falsely marked live SMS %s as %s (%v)", sweeps, m.ID, m.Status, m.ErrorCode)
				}
			}
			time.Sleep(200 * time.Millisecond)
		}

		// Verify dev2 was also re-locked after kill #2!
		if act2, e2 := guard2.HasActiveDispatch(ctx, dev2); e2 != nil || !act2 {
			t.Fatalf("expected dev2 re-locked after kill #2, got active=%v err=%v", act2, e2)
		}

		// Release simp_state lock and verify all 16 concurrent sends succeed with 200 OK!
		if err := lockTx.Rollback(ctx); err != nil {
			t.Fatalf("lockTx.Rollback: %v", err)
		}
		lockTxOpen = false

		for i := 0; i < concurrentSends; i++ {
			select {
			case out := <-outcomesCh:
				if out.err != nil || out.res == nil || out.res.Fcm.SuccessCount != 1 {
					t.Fatalf("send[%d] failed after 5s stall + double guard kill: res=%+v err=%v", i, out.res, out.err)
				}
			case <-time.After(10 * time.Second):
				t.Fatalf("timed out waiting for send[%d] to finish", i)
			}
		}

		relDev2()
		if failedEvents.Load() != 0 {
			t.Fatalf("expected 0 message.failed events, got %d", failedEvents.Load())
		}
		notifs, err := cli2.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
			WebhookSubscriptionID: sub.ID,
			Event:                 simp.WebhookEventMessageFailed,
			Page:                  1,
			Limit:                 20,
		})
		if err != nil || notifs.Meta.Total != 0 {
			t.Fatalf("expected 0 message.failed webhooks, got %+v err=%v", notifs, err)
		}

		devCli2, _ := client.New(client.Options{URL: srv2.URL, DeviceAPIKey: reg1.ApiKey, HTTPClient: srv2.Client()})
		var deliveries []simp.CommandDelivery
		if err := devCli2.Request(ctx, http.MethodGet, "devices/"+dev1+"/commands", nil, nil, &deliveries); err != nil {
			t.Fatalf("GET /commands: %v", err)
		}
		if len(deliveries) != concurrentSends {
			t.Fatalf("expected %d queued sms.send commands, got %d", concurrentSends, len(deliveries))
		}
	})

	// Scenario 2: ALL Gateway 1 connections reset (both s.lockConn AND all in-flight SubmitBatch transactions)
	// mid-way through a 5s simp_state lock while Gateway 2 sweeps every 150ms.
	t.Run("AllGateway1ConnectionsResetDuring5sLockRecoversZeroFalseInterrupted", func(t *testing.T) {
		schemaName := "simp_go_w13_scn2"
		dbURL := prepareIsolatedW13PostgresSchema(t, schemaName)
		const gw1App = "simp_go_w13_scn2_gw1"
		pool1 := openNamedSchemaPool(t, dbURL, schemaName, gw1App, 16)
		pool2 := openNamedSchemaPool(t, dbURL, schemaName, "simp_go_w13_scn2_gw2", 10)
		lockPool := openNamedSchemaPool(t, dbURL, schemaName, "simp_go_w13_scn2_lock", 6)

		stores1 := postgres.NewStores(pool1)
		state1 := postgres.NewStateStore(pool1)
		stores2 := postgres.NewStores(pool2)
		state2 := postgres.NewStateStore(pool2)

		const secret = "w13-scn2-secret"
		var failedEvents atomic.Int32
		onEvent := func(_ context.Context, event string, sms simp.Sms) error {
			if event == simp.WebhookEventMessageFailed || sms.Status == "failed" {
				failedEvents.Add(1)
			}
			return nil
		}
		fcmCfg := simp.FcmConfig{
			ProjectID: "w13-scn2",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "w13-fcm-2"}, nil
			},
		}

		gw1, _ := gateway.New(gateway.Config{Stores: stores1, State: state1, ServerSecret: secret, Fcm: fcmCfg, OnEvent: onEvent})
		srv1 := httptest.NewServer(gw1)
		defer func() {
			srv1.Close()
			_ = gw1.Close()
		}()
		gw2, _ := gateway.New(gateway.Config{Stores: stores2, State: state2, ServerSecret: secret, Fcm: fcmCfg, OnEvent: onEvent})
		srv2 := httptest.NewServer(gw2)
		defer func() {
			srv2.Close()
			_ = gw2.Close()
		}()

		cli1, _ := client.New(client.Options{URL: srv1.URL, Secret: secret, HTTPClient: srv1.Client()})
		cli2, _ := client.New(client.Options{URL: srv2.URL, Secret: secret, HTTPClient: srv2.Client()})

		enr, _ := cli1.Enroll(ctx, []simp.Scope{simp.ScopeSMS})
		reg, err := cli1.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "w13-scn2-tok"})
		if err != nil {
			t.Fatalf("Register: %v", err)
		}
		devID := reg.Device.ID

		lockTx, err := lockPool.Begin(ctx)
		if err != nil {
			t.Fatalf("lockPool.Begin: %v", err)
		}
		lockTxOpen := true
		defer func() {
			if lockTxOpen {
				_ = lockTx.Rollback(context.Background())
			}
		}()
		var rawState []byte
		if err := lockTx.QueryRow(ctx, `SELECT data FROM simp_state WHERE id = $1 FOR UPDATE`, "device:"+simp.CanonicalID(devID)).Scan(&rawState); err != nil {
			t.Fatalf("SELECT simp_state FOR UPDATE: %v", err)
		}

		const sendN = 4
		type sendOutcome struct {
			res *simp.SendSMSResult
			err error
		}
		outcomesCh := make(chan sendOutcome, sendN)
		for i := 0; i < sendN; i++ {
			go func(idx int) {
				res, sErr := cli1.SendSMS(ctx, devID, simp.SendSMSInput{
					Message:    fmt.Sprintf("w13-scn2-allreset-%d", idx),
					Recipients: []string{fmt.Sprintf("+1555820%04d", idx)},
				})
				outcomesCh <- sendOutcome{res: res, err: sErr}
			}(i)
		}

		waitDeadline := time.Now().Add(4 * time.Second)
		ready := false
		for time.Now().Before(waitDeadline) {
			var cnt int
			_ = lockPool.QueryRow(ctx, `SELECT COUNT(*) FROM sms WHERE device_id = $1::uuid AND status = 'pending'`, simp.CanonicalID(devID)).Scan(&cnt)
			if cnt == sendN {
				ready = true
				break
			}
			time.Sleep(20 * time.Millisecond)
		}
		if !ready {
			t.Fatal("timed out waiting for 4 pending Sms rows before full gw1 reset")
		}

		stallStart := time.Now()
		didMassKill := false
		for time.Since(stallStart) < 5*time.Second {
			if !didMassKill && time.Since(stallStart) >= 2400*time.Millisecond {
				var terminated int
				if err := lockPool.QueryRow(ctx, `
					SELECT COUNT(*) FROM (
						SELECT pg_terminate_backend(pid)
						FROM pg_stat_activity
						WHERE datname = current_database()
						  AND application_name = $1
						  AND pid <> pg_backend_pid()
					) t`, gw1App).Scan(&terminated); err != nil || terminated < sendN {
					t.Fatalf("expected mass termination of all gw1 connections (>= %d), terminated=%d err=%v", sendN, terminated, err)
				}
				didMassKill = true
			}
			page, gErr := cli2.GetMessages(ctx, devID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 20})
			if gErr != nil {
				t.Fatalf("gw2 sweep failed during mass reset: %v", gErr)
			}
			for _, m := range page.Data {
				if m.Status != "pending" || m.ErrorCode != nil {
					t.Fatalf("gw2 falsely marked live SMS %s as %s (%v) after mass connection reset", m.ID, m.Status, m.ErrorCode)
				}
			}
			time.Sleep(150 * time.Millisecond)
		}

		if err := lockTx.Rollback(ctx); err != nil {
			t.Fatalf("lockTx.Rollback: %v", err)
		}
		lockTxOpen = false

		for i := 0; i < sendN; i++ {
			select {
			case out := <-outcomesCh:
				if out.err != nil || out.res == nil || out.res.Fcm.SuccessCount != 1 {
					t.Fatalf("send[%d] failed to recover after mass connection reset: res=%+v err=%v", i, out.res, out.err)
				}
			case <-time.After(10 * time.Second):
				t.Fatalf("timed out waiting for send[%d] after mass connection reset", i)
			}
		}
		if failedEvents.Load() != 0 {
			t.Fatalf("expected 0 message.failed events after mass reset recovery, got %d", failedEvents.Load())
		}

		devCli2, _ := client.New(client.Options{URL: srv2.URL, DeviceAPIKey: reg.ApiKey, HTTPClient: srv2.Client()})
		var deliveries []simp.CommandDelivery
		if err := devCli2.Request(ctx, http.MethodGet, "devices/"+devID+"/commands", nil, nil, &deliveries); err != nil {
			t.Fatalf("GET /commands: %v", err)
		}
		if len(deliveries) != sendN {
			t.Fatalf("expected %d queued sms.send commands after mass reset recovery, got %d", sendN, len(deliveries))
		}
	})

	// Scenario 3: 8s TCP proxy blackhole + RST while Gateway 2 sweeps every 200ms,
	// PLUS Defense 1(d)(2) verification that an Sms row already marked failed is NEVER queued on retry!
	t.Run("EightSecondTCPProxyBlackholeAndRSTWhileGateway2SweepsAndPreRetryPendingFilter", func(t *testing.T) {
		schemaName := "simp_go_w13_scn3"
		dbURL := prepareIsolatedW13PostgresSchema(t, schemaName)
		parsedURL, err := url.Parse(dbURL)
		if err != nil {
			t.Fatalf("url.Parse: %v", err)
		}
		pgHost := parsedURL.Host
		proxy := newTCPBlackholeProxy(t, pgHost)

		proxiedURL := *parsedURL
		proxiedURL.Host = proxy.Addr()

		pool1 := openNamedSchemaPool(t, proxiedURL.String(), schemaName, "simp_go_w13_scn3_gw1_proxied", 12)
		pool2 := openNamedSchemaPool(t, dbURL, schemaName, "simp_go_w13_scn3_gw2_direct", 10)
		lockPool := openNamedSchemaPool(t, dbURL, schemaName, "simp_go_w13_scn3_lock", 6)

		stores1 := postgres.NewStores(pool1)
		state1 := postgres.NewStateStore(pool1)
		stores2 := postgres.NewStores(pool2)
		state2 := postgres.NewStateStore(pool2)

		const secret = "w13-scn3-secret"
		var failedEvents atomic.Int32
		onEvent := func(_ context.Context, event string, sms simp.Sms) error {
			if event == simp.WebhookEventMessageFailed || sms.Status == "failed" {
				failedEvents.Add(1)
			}
			return nil
		}
		fcmCfg := simp.FcmConfig{
			ProjectID: "w13-scn3",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "w13-fcm-3"}, nil
			},
		}

		gw1, _ := gateway.New(gateway.Config{Stores: stores1, State: state1, ServerSecret: secret, Fcm: fcmCfg, OnEvent: onEvent})
		srv1 := httptest.NewServer(gw1)
		defer func() {
			srv1.Close()
			_ = gw1.Close()
		}()
		gw2, _ := gateway.New(gateway.Config{Stores: stores2, State: state2, ServerSecret: secret, Fcm: fcmCfg, OnEvent: onEvent})
		srv2 := httptest.NewServer(gw2)
		defer func() {
			srv2.Close()
			_ = gw2.Close()
		}()

		cli1, _ := client.New(client.Options{URL: srv1.URL, Secret: secret, HTTPClient: srv1.Client()})
		cli2, _ := client.New(client.Options{URL: srv2.URL, Secret: secret, HTTPClient: srv2.Client()})

		enr, _ := cli1.Enroll(ctx, []simp.Scope{simp.ScopeSMS})
		reg, err := cli1.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "w13-scn3-tok"})
		if err != nil {
			t.Fatalf("Register: %v", err)
		}
		devID := reg.Device.ID

		// Briefly hold simp_state FOR UPDATE just until gw1 commits its Sms row and enters SubmitBatch,
		// then start the 8.0s TCP proxy blackhole and release lockTx so gw1's SubmitBatch response is
		// blackholed for 8 full seconds and then hit by TCP RST!
		lockTx, err := lockPool.Begin(ctx)
		if err != nil {
			t.Fatalf("lockPool.Begin: %v", err)
		}
		var rawState []byte
		if err := lockTx.QueryRow(ctx, `SELECT data FROM simp_state WHERE id = $1 FOR UPDATE`, "device:"+simp.CanonicalID(devID)).Scan(&rawState); err != nil {
			_ = lockTx.Rollback(ctx)
			t.Fatalf("SELECT simp_state FOR UPDATE: %v", err)
		}

		type sendOutcome struct {
			res *simp.SendSMSResult
			err error
		}
		sendDone := make(chan sendOutcome, 1)
		go func() {
			res, sErr := cli1.SendSMS(ctx, devID, simp.SendSMSInput{
				Message:    "w13-8s-tcp-blackhole-rst",
				Recipients: []string{"+15558300001"},
			})
			sendDone <- sendOutcome{res: res, err: sErr}
		}()

		var smsID string
		waitRow := time.Now().Add(4 * time.Second)
		for time.Now().Before(waitRow) {
			_ = lockPool.QueryRow(ctx, `SELECT id::text FROM sms WHERE device_id = $1::uuid LIMIT 1`, simp.CanonicalID(devID)).Scan(&smsID)
			if smsID != "" {
				break
			}
			time.Sleep(15 * time.Millisecond)
		}
		if smsID == "" {
			_ = lockTx.Rollback(ctx)
			t.Fatal("timed out waiting for Sms row before starting 8s TCP blackhole")
		}

		// Engage 8s TCP blackhole on gw1's proxy, then release lockTx after 100ms!
		// Note: lockTx held simp_state so gw1's SubmitBatch blocked before mutating simp_state;
		// once blackhole is active, gw1's proxy cannot deliver traffic in either direction for 8s.
		proxy.StartBlackhole()
		time.Sleep(100 * time.Millisecond)
		_ = lockTx.Rollback(ctx)

		bhStart := time.Now()
		sweeps := 0
		for time.Since(bhStart) < 8*time.Second {
			page, gErr := cli2.GetMessages(ctx, devID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 20})
			if gErr != nil {
				t.Fatalf("gw2 sweep #%d during 8s blackhole failed: %v", sweeps+1, gErr)
			}
			sweeps++
			if len(page.Data) != 1 || page.Data[0].Status != "pending" || page.Data[0].ErrorCode != nil {
				t.Fatalf("gw2 sweep #%d falsely marked SMS DISPATCH_INTERRUPTED during 8s blackhole: %+v", sweeps, page.Data)
			}
			time.Sleep(200 * time.Millisecond)
		}

		// At t = 8.0s: send TCP RST to all proxied gw1 connections and unblock the proxy,
		// while gw2 keeps sweeping right across the RST boundary!
		stopPostSweep := make(chan struct{})
		postSweepErr := make(chan error, 1)
		go func() {
			defer close(postSweepErr)
			for {
				select {
				case <-stopPostSweep:
					return
				default:
				}
				page, gErr := cli2.GetMessages(ctx, devID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 20})
				if gErr != nil {
					postSweepErr <- gErr
					return
				}
				if len(page.Data) != 1 || page.Data[0].Status != "pending" || page.Data[0].ErrorCode != nil {
					postSweepErr <- fmt.Errorf("post-RST gw2 sweep falsely marked SMS failed: %+v", page.Data)
					return
				}
				time.Sleep(50 * time.Millisecond)
			}
		}()

		proxy.ResetAllAndRecover()

		var out sendOutcome
		select {
		case out = <-sendDone:
		case <-time.After(15 * time.Second):
			close(stopPostSweep)
			t.Fatal("timed out waiting for gw1 SendSMS to recover after 8s TCP blackhole + RST")
		}
		close(stopPostSweep)
		if pErr := <-postSweepErr; pErr != nil {
			t.Fatal(pErr)
		}
		if out.err != nil || out.res == nil || out.res.Fcm.SuccessCount != 1 {
			t.Fatalf("expected gw1 SendSMS to succeed (200 OK) after 8s blackhole + RST, got res=%+v err=%v", out.res, out.err)
		}
		if failedEvents.Load() != 0 {
			t.Fatalf("expected 0 message.failed events across 8s blackhole + RST, got %d", failedEvents.Load())
		}

		devCli2, _ := client.New(client.Options{URL: srv2.URL, DeviceAPIKey: reg.ApiKey, HTTPClient: srv2.Client()})
		var deliveries []simp.CommandDelivery
		if err := devCli2.Request(ctx, http.MethodGet, "devices/"+devID+"/commands", nil, nil, &deliveries); err != nil {
			t.Fatalf("GET /commands: %v", err)
		}
		if len(deliveries) != 1 {
			t.Fatalf("expected 1 queued sms.send command after 8s blackhole + RST, got %d", len(deliveries))
		}

		// Also verify Defense 1(d)(2) directly: if an Sms row was ALREADY transitioned out of "pending"
		// (e.g. marked failed) before SubmitBatch retry runs, prepareRetry MUST exclude it so ZERO new
		// commands are queued to the phone and POST /send-sms returns 500!
		lockTx2, err := lockPool.Begin(ctx)
		if err != nil {
			t.Fatalf("lockPool.Begin #2: %v", err)
		}
		if err := lockTx2.QueryRow(ctx, `SELECT data FROM simp_state WHERE id = $1 FOR UPDATE`, "device:"+simp.CanonicalID(devID)).Scan(&rawState); err != nil {
			_ = lockTx2.Rollback(ctx)
			t.Fatalf("SELECT simp_state FOR UPDATE #2: %v", err)
		}

		preFailedCodeCh := make(chan int, 1)
		go func() {
			req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv1.URL+"/devices/"+devID+"/send-sms",
				strings.NewReader(`{"message":"w13-already-failed-before-retry","recipients":["+15558300099"]}`))
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("x-server-secret", secret)
			resp, dErr := srv1.Client().Do(req)
			if dErr != nil {
				preFailedCodeCh <- -1
				return
			}
			_ = resp.Body.Close()
			preFailedCodeCh <- resp.StatusCode
		}()

		var secondSmsID string
		waitRow2 := time.Now().Add(4 * time.Second)
		for time.Now().Before(waitRow2) {
			_ = lockPool.QueryRow(ctx,
				`SELECT id::text FROM sms WHERE device_id = $1::uuid AND message = 'w13-already-failed-before-retry' LIMIT 1`,
				simp.CanonicalID(devID),
			).Scan(&secondSmsID)
			if secondSmsID != "" {
				break
			}
			time.Sleep(15 * time.Millisecond)
		}
		if secondSmsID == "" {
			_ = lockTx2.Rollback(ctx)
			t.Fatal("timed out waiting for second Sms row")
		}

		// Force-mark secondSmsID as failed directly in DB, then RST gw1's blocked initial SubmitBatch connection
		// and release lockTx2: gw1's prepareRetry MUST see status == "failed", queue 0 commands for secondSmsID, and return 500!
		if _, err := lockPool.Exec(ctx,
			`UPDATE sms SET status = 'failed', error_code = 'DISPATCH_INTERRUPTED', error_message = 'pre-failed' WHERE id = $1::uuid`,
			simp.CanonicalID(secondSmsID),
		); err != nil {
			_ = lockTx2.Rollback(ctx)
			t.Fatalf("force fail secondSmsID: %v", err)
		}
		proxy.ResetAllAndRecover()
		_ = lockTx2.Rollback(ctx)

		select {
		case status := <-preFailedCodeCh:
			if status != http.StatusInternalServerError {
				t.Fatalf("expected 500 when pre-retry check finds Sms already failed, got %d", status)
			}
		case <-time.After(10 * time.Second):
			t.Fatal("timed out waiting for pre-failed retry SendSMS response")
		}

		var deliveriesAfter []simp.CommandDelivery
		if err := devCli2.Request(ctx, http.MethodGet, "devices/"+devID+"/commands", nil, nil, &deliveriesAfter); err != nil {
			t.Fatalf("GET /commands after pre-failed retry: %v", err)
		}
		if len(deliveriesAfter) != 1 {
			t.Fatalf("expected strictly 1 command (0 commands queued for pre-failed secondSmsID!), got %d", len(deliveriesAfter))
		}
	})
}

func TestWave17PostgresInboundMmsDedupBeyondFiveSameTimestamp(t *testing.T) {
	pool := openTestPool(t)
	ctx := context.Background()

	stores1 := postgres.NewStores(pool)
	state1 := postgres.NewStateStore(pool)
	stores2 := postgres.NewStores(pool)
	state2 := postgres.NewStateStore(pool)

	fcmCfg := simp.FcmConfig{
		ProjectID: "w17-go-mms",
		SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
			return simp.FcmResponseItem{Success: true, MessageID: "w17-fcm"}, nil
		},
	}

	const secret = "w17-go-mms-dedup-secret"
	gw1, err := gateway.New(gateway.Config{
		Stores:       stores1,
		State:        state1,
		ServerSecret: secret,
		Fcm:          fcmCfg,
	})
	if err != nil {
		t.Fatalf("gateway.New gw1: %v", err)
	}
	defer gw1.Close()
	srv1 := httptest.NewServer(gw1)
	defer srv1.Close()

	gw2, err := gateway.New(gateway.Config{
		Stores:       stores2,
		State:        state2,
		ServerSecret: secret,
		Fcm:          fcmCfg,
	})
	if err != nil {
		t.Fatalf("gateway.New gw2: %v", err)
	}
	defer gw2.Close()
	srv2 := httptest.NewServer(gw2)
	defer srv2.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv1.URL,
		Secret:     secret,
		HTTPClient: srv1.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{
		FcmToken: "tok-w17-go-mms",
	})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID

	const fixedTs = int64(1710000000789)
	type mmsAtt struct {
		ContentType string  `json:"contentType"`
		Name        *string `json:"name,omitempty"`
		Data        string  `json:"data"`
	}
	type recvPayload struct {
		Sender             string   `json:"sender"`
		ReceivedAtInMillis int64    `json:"receivedAtInMillis"`
		Attachments        []mmsAtt `json:"attachments"`
	}

	payloads := make([]recvPayload, 20)
	for i := 0; i < 20; i++ {
		raw := bytes.Repeat([]byte{byte(i + 1)}, 16+i)
		ct := "image/jpeg"
		if i%2 == 1 {
			ct = "image/png"
		}
		var namePtr *string
		if i%3 != 0 {
			n := fmt.Sprintf("go-att-%d.bin", i)
			namePtr = &n
		}
		payloads[i] = recvPayload{
			Sender:             "+15556667777",
			ReceivedAtInMillis: fixedTs,
			Attachments: []mmsAtt{
				{
					ContentType: ct,
					Name:        namePtr,
					Data:        base64.StdEncoding.EncodeToString(raw),
				},
			},
		}
	}

	postInbound := func(baseURL string, body recvPayload) (int, string) {
		b, mErr := json.Marshal(body)
		if mErr != nil {
			t.Fatalf("marshal payload: %v", mErr)
		}
		req, rErr := http.NewRequestWithContext(ctx, http.MethodPost, baseURL+"/devices/"+devID+"/receive-sms", bytes.NewReader(b))
		if rErr != nil {
			t.Fatalf("NewRequest: %v", rErr)
		}
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("x-api-key", reg.ApiKey)
		resp, dErr := http.DefaultClient.Do(req)
		if dErr != nil {
			t.Fatalf("POST receive-sms: %v", dErr)
		}
		defer resp.Body.Close()
		var env struct {
			Data struct {
				ID string `json:"id"`
			} `json:"data"`
		}
		if err := json.NewDecoder(resp.Body).Decode(&env); err != nil {
			t.Fatalf("decode receive-sms resp (status %d): %v", resp.StatusCode, err)
		}
		return resp.StatusCode, env.Data.ID
	}

	firstIDs := make([]string, 20)
	seen := make(map[string]struct{}, 20)
	for i, p := range payloads {
		code, id := postInbound(srv1.URL, p)
		if code != http.StatusOK {
			t.Fatalf("first post %d expected 200, got %d", i, code)
		}
		firstIDs[i] = id
		seen[id] = struct{}{}
	}
	if len(seen) != 20 {
		t.Fatalf("expected 20 distinct SMS IDs, got %d", len(seen))
	}

	// Replay all 20 against gw2 (separate store instance, no in-memory uncertain-inbound cache)
	for i, p := range payloads {
		code, id := postInbound(srv2.URL, p)
		if code != http.StatusOK {
			t.Fatalf("replay post %d expected 200, got %d", i, code)
		}
		if id != firstIDs[i] {
			t.Fatalf("replay post %d returned id %s, expected %s", i, id, firstIDs[i])
		}
	}

	page, err := stores1.Sms.ListByDevice(ctx, devID, simp.ListSmsOptions{
		Type:  "received",
		Page:  1,
		Limit: 100,
	})
	if err != nil {
		t.Fatalf("ListByDevice: %v", err)
	}
	if page.Meta.Total != 20 || len(page.Data) != 20 {
		t.Fatalf("expected 20 stored received rows, got total=%d len=%d", page.Meta.Total, len(page.Data))
	}
	storedDev, err := stores1.Devices.GetByID(ctx, devID)
	if err != nil || storedDev == nil {
		t.Fatalf("Devices.GetByID: dev=%v err=%v", storedDev, err)
	}
	if storedDev.ReceivedSmsCount != 20 {
		t.Fatalf("expected ReceivedSmsCount=20, got %d", storedDev.ReceivedSmsCount)
	}
}
