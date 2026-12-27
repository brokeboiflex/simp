package gateway_test

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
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
	"github.com/brokeboiflex/simp/sdk/go/screen"
	"github.com/gorilla/websocket"
	"github.com/jackc/pgx/v5/pgxpool"
)

type testHarness struct {
	t      *testing.T
	stores simp.Stores
	state  *simp.MemoryStateStore
	gw     *gateway.Gateway
	srv    *httptest.Server
	admin  *client.Client
	wakes  atomic.Int32
}

func newTestHarness(t *testing.T, customCfg ...func(*gateway.Config)) *testHarness {
	t.Helper()
	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()
	h := &testHarness{
		t:      t,
		stores: stores,
		state:  state,
	}
	cfg := gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "test-server-secret-1234",
		Fcm: simp.FcmConfig{
			ProjectID: "simp-test",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				h.wakes.Add(1)
				return simp.FcmResponseItem{Success: true, MessageID: "fcm-wake-1"}, nil
			},
		},
	}
	for _, fn := range customCfg {
		fn(&cfg)
	}
	gw, err := gateway.New(cfg)
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	srv := httptest.NewServer(gw)
	admin, err := client.New(client.Options{
		URL:        srv.URL + "/api/v1/sender/",
		Secret:     cfg.ServerSecret,
		HTTPClient: srv.Client(),
	})
	if err != nil {
		srv.Close()
		_ = gw.Close()
		t.Fatalf("client.New: %v", err)
	}
	h.gw = gw
	h.srv = srv
	h.admin = admin
	t.Cleanup(func() {
		srv.Close()
		_ = gw.Close()
	})
	return h
}

func (h *testHarness) enrollAndRegister(scopes ...simp.Scope) (*simp.RegisteredDevice, *client.Client) {
	h.t.Helper()
	ctx := context.Background()
	if len(scopes) == 0 {
		scopes = simp.AllScopes
	}
	enr, err := h.admin.Enroll(ctx, scopes)
	if err != nil {
		h.t.Fatalf("Enroll: %v", err)
	}
	reg, err := h.admin.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{
		FcmToken: "phone-fcm-token",
	})
	if err != nil {
		h.t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devClient, err := client.New(client.Options{
		URL:          h.srv.URL + "/gateway/",
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   h.srv.Client(),
	})
	if err != nil {
		h.t.Fatalf("device client.New: %v", err)
	}
	return reg, devClient
}

func TestGatewayEnrollmentPrefixesSmsMmsAndWebhooks(t *testing.T) {
	ctx := context.Background()
	h := newTestHarness(t)

	// Health under /api/v1/sender/health
	health, err := h.admin.Health(ctx)
	if err != nil || !health.OK || health.Protocol != 1 {
		t.Fatalf("Health failed: %+v err=%v", health, err)
	}

	// Enroll & register device, verify one-use token cannot be replayed.
	enr, err := h.admin.Enroll(ctx, simp.AllScopes)
	if err != nil || !strings.HasPrefix(enr.SetupLink, "simp://setup?") {
		t.Fatalf("Enroll: %+v err=%v", enr, err)
	}
	reg, err := h.admin.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{
		FcmToken: "fcm-tok-a",
	})
	if err != nil || !simp.IsValidApiKeyFormat(reg.ApiKey) {
		t.Fatalf("RegisterDeviceWithToken: %+v err=%v", reg, err)
	}
	if _, err := h.admin.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "fcm-tok-b"}); err == nil {
		t.Fatal("expected 403 replaying consumed enrollment token")
	}

	devClient, _ := client.New(client.Options{
		URL:          h.srv.URL,
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   h.srv.Client(),
	})

	// Case-insensitive UUID routing + raw JSON inspection confirming apiKeyHash/signingSecret never leak.
	rawReq, _ := http.NewRequest(http.MethodGet, h.srv.URL+"/devices/"+strings.ToUpper(reg.Device.ID), nil)
	rawReq.Header.Set("x-server-secret", "test-server-secret-1234")
	rawResp, err := h.srv.Client().Do(rawReq)
	if err != nil {
		t.Fatalf("GET device raw: %v", err)
	}
	rawBody, _ := io.ReadAll(rawResp.Body)
	_ = rawResp.Body.Close()
	if strings.Contains(string(rawBody), "apiKeyHash") {
		t.Fatalf("HTTP response leaked apiKeyHash: %s", string(rawBody))
	}

	// Register webhook subscriber for SMS & device control events.
	var hookMu sync.Mutex
	var hookEvents []string
	hookSecret := "whsec_live_1234567890abcdef"
	hookSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		if !simp.VerifyWebhookSignature(hookSecret, b, r.Header.Get(simp.WebhookSignatureHeader)) {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		hookMu.Lock()
		hookEvents = append(hookEvents, r.Header.Get(simp.WebhookEventHeader))
		hookMu.Unlock()
		w.WriteHeader(http.StatusOK)
	}))
	defer hookSrv.Close()

	wh, err := h.admin.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{simp.WebhookEventMessageSent, simp.WebhookEventMessageReceived, simp.WebhookEventSignalsStatus},
		DeliveryURL:   hookSrv.URL,
		SigningSecret: hookSecret,
	})
	if err != nil || wh.ID == "" {
		t.Fatalf("CreateWebhook: %+v err=%v", wh, err)
	}

	// Send MMS via admin client -> queues mms.send command + triggers FCM wake (since no WS connected).
	attBytes := []byte("hello-mms-binary-payload")
	attName := "note.txt"
	sendRes, err := h.admin.SendSMS(ctx, reg.Device.ID, simp.SendSMSInput{
		Message:    "Check attachment",
		Recipients: []string{"+48500600700"},
		Attachments: []simp.MmsAttachmentInput{
			{
				ContentType: "text/plain",
				Name:        &attName,
				Data:        base64.StdEncoding.EncodeToString(attBytes),
			},
		},
	})
	if err != nil || len(sendRes.SmsIDs) != 1 || h.wakes.Load() == 0 {
		t.Fatalf("SendSMS MMS failed: %+v wakes=%d err=%v", sendRes, h.wakes.Load(), err)
	}

	// Device pulls pending commands over HTTP GET /devices/{id}/commands and verifies HMAC signature!
	var pending []simp.CommandDelivery
	if err := devClient.Request(ctx, http.MethodGet, "devices/"+reg.Device.ID+"/commands", nil, nil, &pending); err != nil {
		t.Fatalf("device GET /commands: %v", err)
	}
	if len(pending) != 1 {
		t.Fatalf("expected 1 pending command, got %d", len(pending))
	}
	cmdEnv, err := simp.VerifyCommandDelivery(pending[0], simp.HashApiKey(reg.ApiKey))
	if err != nil || cmdEnv.Type != "mms.send" {
		t.Fatalf("VerifyCommandDelivery mms.send failed: %+v err=%v", cmdEnv, err)
	}

	// Device fetches stored attachment media via GET /devices/{id}/media/{mediaId}.
	atts := cmdEnv.Params["attachments"].([]any)
	mediaID := atts[0].(map[string]any)["id"].(string)
	media, err := devClient.GetMedia(ctx, reg.Device.ID, mediaID)
	if err != nil || media.Data != base64.StdEncoding.EncodeToString(attBytes) {
		t.Fatalf("device GetMedia failed: %+v err=%v", media, err)
	}

	// Device reports SMS status "sent", inbound SMS, and a signals.status HTTP device event.
	nowMs := time.Now().UnixMilli()
	if _, err := devClient.UpdateSMSStatus(ctx, reg.Device.ID, simp.UpdateSMSStatusInput{
		SmsID:          sendRes.SmsIDs[0],
		SmsBatchID:     &sendRes.SmsBatchID,
		Status:         "sent",
		SentAtInMillis: &nowMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus: %v", err)
	}
	if _, err := devClient.ReceiveSMS(ctx, reg.Device.ID, simp.ReceiveSMSInput{
		Sender:  "+48900800700",
		Message: "Inbound reply",
	}); err != nil {
		t.Fatalf("ReceiveSMS: %v", err)
	}
	var publishedEv simp.DeviceEvent
	if err := devClient.Request(ctx, http.MethodPost, "devices/"+reg.Device.ID+"/events", nil, map[string]any{
		"id":   simp.NewUUID(),
		"type": "signals.status",
		"data": map[string]any{
			"collectedAt": nowMs,
			"reason":      "initial",
			"battery":     map[string]any{"level": 90},
			"network":     map[string]any{"connected": true},
			"sims":        []any{},
		},
	}, &publishedEv); err != nil {
		t.Fatalf("POST /events: %v", err)
	}

	// Deliver queued webhooks and verify all 3 HMAC-verified events arrived!
	if _, err := simp.DeliverDueWebhooks(ctx, h.stores.Webhooks, hookSrv.Client()); err != nil {
		t.Fatalf("DeliverDueWebhooks: %v", err)
	}
	hookMu.Lock()
	gotHookCount := len(hookEvents)
	hookMu.Unlock()
	if gotHookCount != 3 {
		t.Fatalf("expected 3 delivered webhooks (sent, received, signals.status), got %d (%v)", gotHookCount, hookEvents)
	}

	// Self-pause by device keeps key; admin disable revokes key and blocks re-enable with 409!
	f := false
	tr := true
	if _, err := devClient.UpdateDevice(ctx, reg.Device.ID, simp.UpdateDeviceInput{Enabled: &f}); err != nil {
		t.Fatalf("device self-pause failed: %v", err)
	}
	if _, err := devClient.UpdateDevice(ctx, reg.Device.ID, simp.UpdateDeviceInput{Enabled: &tr}); err != nil {
		t.Fatalf("device self-resume should succeed: %v", err)
	}
	if _, err := h.admin.UpdateDevice(ctx, reg.Device.ID, simp.UpdateDeviceInput{Enabled: &f}); err != nil {
		t.Fatalf("admin disable failed: %v", err)
	}
	_, err = h.admin.UpdateDevice(ctx, reg.Device.ID, simp.UpdateDeviceInput{Enabled: &tr})
	var ce *client.ClientError
	if !errors.As(err, &ce) || ce.Status != 409 {
		t.Fatalf("expected 409 re-enabling admin-revoked device, got %v", err)
	}
}

func TestControlAndRawAudioWebSocketsAndScreenshotToFile(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	h := newTestHarness(t)
	reg, devClient := h.enrollAndRegister()
	devID := reg.Device.ID

	// Audio upgrade BEFORE active raw call on live control socket MUST fail with 409!
	if _, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/audio/call-raw-1"); err == nil {
		t.Fatal("expected 409 opening audio socket without active raw call")
	}

	// Open control WebSocket as device, send hello, verify online: true.
	ctrlWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("open control WS: %v", err)
	}
	defer ctrlWS.Close()

	if err := ctrlWS.WriteJSON(map[string]any{
		"kind":         "hello",
		"capabilities": []string{"sms", "voice", "notifications", "signals", "ui", "screen", "data"},
		"health":       map[string]any{"ui": map[string]any{"status": "ready"}},
	}); err != nil {
		t.Fatalf("write hello: %v", err)
	}

	var readyFrame map[string]any
	if err := ctrlWS.ReadJSON(&readyFrame); err != nil || readyFrame["kind"] != "ready" {
		t.Fatalf("expected ready frame, got %+v err=%v", readyFrame, err)
	}

	caps, err := h.admin.GetCapabilities(ctx, devID)
	if err != nil || caps.Online == nil || !*caps.Online {
		t.Fatalf("expected online=true after hello, got %+v err=%v", caps, err)
	}

	// Test UIScreenshotToFile end-to-end while simulated device answers over control WS!
	tmpDir := t.TempDir()
	shotPath := filepath.Join(tmpDir, "screen.webp")
	fakeWebP := []byte("RIFF\x10\x00\x00\x00WEBPVP8 ")

	var responderWG sync.WaitGroup
	responderWG.Add(1)
	go func() {
		defer responderWG.Done()
		var delivery simp.CommandDelivery
		if err := ctrlWS.ReadJSON(&delivery); err != nil {
			return
		}
		cmd, err := simp.VerifyCommandDelivery(delivery, simp.HashApiKey(reg.ApiKey))
		if err != nil {
			return
		}
		_ = ctrlWS.WriteJSON(map[string]any{
			"kind":      "result",
			"commandId": cmd.ID,
			"status":    "succeeded",
			"result": map[string]any{
				"format":     "webp",
				"mimeType":   "image/webp",
				"width":      540,
				"height":     1200,
				"byteLength": len(fakeWebP),
				"data":       base64.StdEncoding.EncodeToString(fakeWebP),
			},
		})
		var ack map[string]any
		_ = ctrlWS.ReadJSON(&ack)
	}()

	rec, writtenPath, err := h.admin.UIScreenshotToFile(ctx, devID, shotPath, map[string]any{"format": "webp"}, "shot-1", 5*time.Second)
	responderWG.Wait()
	if err != nil || rec.Status != "succeeded" || writtenPath != shotPath {
		t.Fatalf("UIScreenshotToFile failed: rec=%+v path=%s err=%v", rec, writtenPath, err)
	}
	diskBytes, err := os.ReadFile(shotPath)
	if err != nil || !bytes.Equal(diskBytes, fakeWebP) {
		t.Fatalf("screenshot file contents mismatch: %v", err)
	}
	// Non-clobber check: writing to existing shotPath MUST fail before queuing a command!
	if _, _, err := h.admin.UIScreenshotToFile(ctx, devID, shotPath, nil, "shot-clobber", time.Second); err == nil {
		t.Fatal("expected UIScreenshotToFile to refuse clobbering existing file")
	}

	// Publish active raw voice.call event over control WS -> attach device & consumer audio sockets!
	callEventID := simp.NewUUID()
	if err := ctrlWS.WriteJSON(map[string]any{
		"kind": "event",
		"id":   callEventID,
		"type": "voice.call",
		"data": map[string]any{"callId": "Call_Case_01", "state": "active", "mode": "raw"},
	}); err != nil {
		t.Fatalf("write voice.call active: %v", err)
	}
	var evAck map[string]any
	if err := ctrlWS.ReadJSON(&evAck); err != nil || evAck["kind"] != "event.ack" {
		t.Fatalf("expected event.ack, got %+v err=%v", evAck, err)
	}

	devAudioWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/audio/Call_Case_01")
	if err != nil {
		t.Fatalf("open device audio WS: %v", err)
	}
	defer devAudioWS.Close()

	consAudioWS, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/audio/Call_Case_01")
	if err != nil {
		t.Fatalf("open consumer audio WS: %v", err)
	}
	defer consAudioWS.Close()

	// Duplicate consumer audio peer must return 409!
	if _, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/audio/Call_Case_01"); err == nil {
		t.Fatal("expected 409 on duplicate consumer audio peer")
	}

	// Bidirectional 320-byte PCM frames relay cleanly.
	pcm := bytes.Repeat([]byte{0x12, 0x34}, 160) // 320 bytes
	if err := devAudioWS.WriteMessage(websocket.BinaryMessage, pcm); err != nil {
		t.Fatalf("write PCM: %v", err)
	}
	mt, gotPCM, err := consAudioWS.ReadMessage()
	if err != nil || mt != websocket.BinaryMessage || !bytes.Equal(gotPCM, pcm) {
		t.Fatalf("read PCM mismatch: mt=%d len=%d err=%v", mt, len(gotPCM), err)
	}

	// Invalid 100-byte audio frame closes offending socket with 1008!
	_ = consAudioWS.WriteMessage(websocket.BinaryMessage, make([]byte, 100))
	_, _, closeErr := consAudioWS.ReadMessage()
	var wsClose *websocket.CloseError
	if !errors.As(closeErr, &wsClose) || wsClose.Code != websocket.ClosePolicyViolation {
		t.Fatalf("expected 1008 close on non-320B audio frame, got %v", closeErr)
	}
}

func TestScreenWebSocketRelayRecordAndEnforcement(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	h := newTestHarness(t)
	reg, devClient := h.enrollAndRegister()
	devID := reg.Device.ID

	// 1. Live interactive ScreenConnect: 0x01 video + 0x02 bidirectional control + clipboard ack.
	sessID := "scr_Interactive_1"
	sc, err := h.admin.ScreenConnect(ctx, devID, sessID, screen.ClientOptions{})
	if err != nil {
		t.Fatalf("ScreenConnect: %v", err)
	}
	defer sc.Close(1000, "done")

	devScreenWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+sessID)
	if err != nil {
		t.Fatalf("device screen WS: %v", err)
	}
	defer devScreenWS.Close()

	hdr, _ := screen.EncodeVideoHeader(screen.VideoMetadata{
		DeviceName: "SimpPhone",
		Codec:      "h264",
		Width:      720,
		Height:     1280,
	})
	pkt1 := screen.EncodeVideoPacket(screen.VideoPacket{Config: true, Data: []byte{0, 0, 0, 1, 0x67, 0x42}})
	pkt2 := screen.EncodeVideoPacket(screen.VideoPacket{Keyframe: true, PtsUs: 1000, Data: []byte{0, 0, 0, 1, 0x65, 0x88}})
	vFrame, _ := screen.EncodeVideoFrame(append(append(hdr, pkt1...), pkt2...))
	if err := devScreenWS.WriteMessage(websocket.BinaryMessage, vFrame); err != nil {
		t.Fatalf("write video frame: %v", err)
	}

	meta, pkts, err := sc.WaitVideo(ctx)
	if err != nil || meta.Codec != "h264" || meta.Width != 720 || meta.Height != 1280 {
		t.Fatalf("WaitVideo failed: %+v err=%v", meta, err)
	}
	pA := <-pkts
	pB := <-pkts
	if !pA.Config || !pB.Keyframe {
		t.Fatalf("unexpected demuxed packets: %+v %+v", pA, pB)
	}

	// Consumer sends SetClipboard(seq=5) -> device receives 0x02 control frame & replies with ack_clipboard(5).
	go func() {
		_, rawCtrl, rErr := devScreenWS.ReadMessage()
		if rErr != nil || rawCtrl[0] != screen.FrameTagControl || rawCtrl[1] != screen.ControlTypeSetClipboard {
			return
		}
		seq := binary.BigEndian.Uint64(rawCtrl[2:10])
		var ack [9]byte
		ack[0] = screen.DeviceMsgTypeAckClipboard
		binary.BigEndian.PutUint64(ack[1:9], seq)
		ackFrame, _ := screen.EncodeControlFrame(ack[:])
		_ = devScreenWS.WriteMessage(websocket.BinaryMessage, ackFrame)
	}()
	if err := sc.SetClipboard(ctx, "hello-screen", false, 5); err != nil {
		t.Fatalf("SetClipboard round-trip failed: %v", err)
	}
	_ = sc.Close(1000, "finished interactive test")
	_ = devScreenWS.Close()
	time.Sleep(30 * time.Millisecond)

	// 2. Policy enforcement:
	//    a) Consumer sending 0x01 video frame -> closed with 1008!
	badVidSess := "scr_BadVideo_01"
	consWS1, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+badVidSess)
	if err != nil {
		t.Fatalf("open consWS1: %v", err)
	}
	_ = consWS1.WriteMessage(websocket.BinaryMessage, []byte{0x01, 0xff})
	_, _, cErr1 := consWS1.ReadMessage()
	var wsErr1 *websocket.CloseError
	if !errors.As(cErr1, &wsErr1) || wsErr1.Code != websocket.ClosePolicyViolation {
		t.Fatalf("expected 1008 when consumer sends 0x01, got %v", cErr1)
	}

	//    b) screen.start with control: false -> consumer sending 0x02 control frame -> closed with 1008!
	noCtrlSess := "scr_ViewOnly_01"
	if _, _, err := h.admin.ScreenStart(ctx, devID, map[string]any{
		"sessionId": noCtrlSess,
		"control":   false,
	}, "start-noctrl", 0); err != nil {
		t.Fatalf("ScreenStart control=false: %v", err)
	}
	consWS2, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+noCtrlSess)
	if err != nil {
		t.Fatalf("open consWS2: %v", err)
	}
	_ = consWS2.WriteMessage(websocket.BinaryMessage, []byte{0x02, screen.ControlTypeRotateDevice})
	_, _, cErr2 := consWS2.ReadMessage()
	var wsErr2 *websocket.CloseError
	if !errors.As(cErr2, &wsErr2) || wsErr2.Code != websocket.ClosePolicyViolation {
		t.Fatalf("expected 1008 when consumer sends 0x02 on control:false session, got %v", cErr2)
	}

	//    c) Max 2 concurrent screen sessions per device -> 3rd returns 409!
	s1WS, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/screen/scr_SlotOne_01")
	if err != nil {
		t.Fatalf("open slot 1: %v", err)
	}
	s2WS, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/screen/scr_SlotTwo_02")
	if err != nil {
		t.Fatalf("open slot 2: %v", err)
	}
	_, err3 := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/screen/scr_SlotThree_03")
	var ce3 *client.ClientError
	if !errors.As(err3, &ce3) || ce3.Status != 409 {
		t.Fatalf("expected 409 on 3rd concurrent screen session, got %v", err3)
	}
	_ = s1WS.Close()
	_ = s2WS.Close()
	time.Sleep(30 * time.Millisecond)

	// 3. End-to-end client.ScreenRecord writing pure Annex-B .h264 and dispatching screen.stop!
	ctrlWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("open control WS for ScreenRecord: %v", err)
	}
	defer ctrlWS.Close()
	_ = ctrlWS.WriteJSON(map[string]any{"kind": "hello", "capabilities": []string{"screen"}, "health": map[string]any{}})
	var rdy map[string]any
	_ = ctrlWS.ReadJSON(&rdy)

	spsPPS := []byte{0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x1f}
	idrNAL := []byte{0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x21}
	pNAL := []byte{0x00, 0x00, 0x00, 0x01, 0x41, 0x9a}
	var gotScreenStop atomic.Bool

	go func() {
		seenCmds := make(map[string]bool)
		for {
			var del simp.CommandDelivery
			if err := ctrlWS.ReadJSON(&del); err != nil {
				return
			}
			if del.Kind != "command" {
				continue
			}
			cmd, err := simp.VerifyCommandDelivery(del, simp.HashApiKey(reg.ApiKey))
			if err != nil {
				continue
			}
			if seenCmds[cmd.ID] {
				continue
			}
			seenCmds[cmd.ID] = true
			if cmd.Type == "screen.start" {
				recSessID, _ := cmd.Params["sessionId"].(string)
				if recSessID == noCtrlSess {
					continue
				}
				dws, dErr := devClient.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+recSessID)
				if dErr != nil {
					return
				}
				recHdr, _ := screen.EncodeVideoHeader(screen.VideoMetadata{
					DeviceName: "PixelRecorder",
					Codec:      "h264",
					Width:      576,
					Height:     1280,
				})
				f0, _ := screen.EncodeVideoFrame(recHdr)
				f1, _ := screen.EncodeVideoFrame(screen.EncodeVideoPacket(screen.VideoPacket{Config: true, Data: spsPPS}))
				f2, _ := screen.EncodeVideoFrame(screen.EncodeVideoPacket(screen.VideoPacket{Keyframe: true, PtsUs: 0, Data: idrNAL}))
				f3, _ := screen.EncodeVideoFrame(screen.EncodeVideoPacket(screen.VideoPacket{Keyframe: false, PtsUs: 33333, Data: pNAL}))
				_ = dws.WriteMessage(websocket.BinaryMessage, f0)
				_ = dws.WriteMessage(websocket.BinaryMessage, f1)
				_ = dws.WriteMessage(websocket.BinaryMessage, f2)
				_ = dws.WriteMessage(websocket.BinaryMessage, f3)
				_ = ctrlWS.WriteJSON(map[string]any{
					"kind":      "result",
					"commandId": cmd.ID,
					"status":    "succeeded",
					"result":    map[string]any{"sessionId": recSessID, "codec": "h264", "width": 576, "height": 1280, "control": false},
				})
				go func() {
					time.Sleep(120 * time.Millisecond)
					_ = dws.Close()
				}()
			} else if cmd.Type == "screen.stop" {
				gotScreenStop.Store(true)
				_ = ctrlWS.WriteJSON(map[string]any{
					"kind":      "result",
					"commandId": cmd.ID,
					"status":    "succeeded",
					"result":    map[string]any{"stopped": true},
				})
				return
			}
		}
	}()

	outH264 := filepath.Join(t.TempDir(), "capture.h264")
	recRes, err := h.admin.ScreenRecord(ctx, devID, client.ScreenRecordInput{
		OutPath:  outH264,
		Duration: 600 * time.Millisecond,
	})
	if err != nil {
		t.Fatalf("ScreenRecord failed: %v", err)
	}
	wantAnnexB := append(append(slices_Clone(spsPPS), idrNAL...), pNAL...)
	gotAnnexB, err := os.ReadFile(outH264)
	if err != nil || !bytes.Equal(gotAnnexB, wantAnnexB) {
		t.Fatalf("ScreenRecord Annex-B file mismatch: got %x, want %x (err=%v)", gotAnnexB, wantAnnexB, err)
	}
	if recRes.Frames != 2 || recRes.Keyframes != 1 || recRes.BytesWritten != int64(len(wantAnnexB)) {
		t.Fatalf("unexpected ScreenRecordResult: %+v", recRes)
	}
	stopDeadline := time.Now().Add(time.Second)
	for !gotScreenStop.Load() && time.Now().Before(stopDeadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if !gotScreenStop.Load() {
		t.Fatal("ScreenRecord did not dispatch screen.stop on exit")
	}
}

func slices_Clone(b []byte) []byte {
	out := make([]byte, len(b))
	copy(out, b)
	return out
}

func TestBinaryHTTPStreamPipeFilesPullPushInstallTruncationAndLimits(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	h := newTestHarness(t, func(cfg *gateway.Config) {
		cfg.StreamRendezvousTimeout = 400 * time.Millisecond
		cfg.MaxStreamBytes = 1024 * 1024 // 1 MiB for fast limit testing
	})
	reg, devClient := h.enrollAndRegister()
	devID := reg.Device.ID

	ctrlWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("open control WS: %v", err)
	}
	defer ctrlWS.Close()
	_ = ctrlWS.WriteJSON(map[string]any{"kind": "hello", "capabilities": []string{"data"}, "health": map[string]any{}})
	var rdy map[string]any
	_ = ctrlWS.ReadJSON(&rdy)

	remoteFiles := make(map[string][]byte)
	var remoteMu sync.Mutex
	remoteFiles["/sdcard/Download/hello.bin"] = bytes.Repeat([]byte("SIMP-STREAM-DATA-"), 4096)
	var truncateNextPull atomic.Bool

	// Simulated Android data provider handling pull, push, and apps.install over HTTP /streams/{streamId}.
	go func() {
		for {
			var del simp.CommandDelivery
			if err := ctrlWS.ReadJSON(&del); err != nil {
				return
			}
			cmd, err := simp.VerifyCommandDelivery(del, simp.HashApiKey(reg.ApiKey))
			if err != nil {
				continue
			}
			switch cmd.Type {
			case "data.files.pull":
				p := cmd.Params["path"].(string)
				sid := cmd.Params["streamId"].(string)
				go func(cmdID, path, streamID string) {
					remoteMu.Lock()
					content := slices_Clone(remoteFiles[path])
					remoteMu.Unlock()

					if truncateNextPull.Swap(false) {
						// Declare Content-Length = len(content) but drop TCP connection halfway!
						pr, pw := io.Pipe()
						go func() {
							_, _ = pw.Write(content[:len(content)/2])
							_ = pw.CloseWithError(errors.New("simulated writer crash"))
						}()
						totalLen := int64(len(content))
						_, _ = devClient.PutStream(ctx, "devices/"+devID+"/streams/"+streamID, pr, &totalLen)
						return
					}

					totalLen := int64(len(content))
					_, pErr := devClient.PutStream(ctx, "devices/"+devID+"/streams/"+streamID, bytes.NewReader(content), &totalLen)
					if pErr != nil {
						return
					}
					sum := sha256.Sum256(content)
					_ = devClient.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
						"commandId": cmdID,
						"status":    "succeeded",
						"result": map[string]any{
							"path":     path,
							"streamId": streamID,
							"size":     len(content),
							"sha256":   hex.EncodeToString(sum[:]),
						},
					}, nil)
				}(cmd.ID, p, sid)

			case "data.files.push":
				p := cmd.Params["path"].(string)
				sid := cmd.Params["streamId"].(string)
				go func(cmdID, path, streamID string) {
					rc, gErr := devClient.GetStream(ctx, "devices/"+devID+"/streams/"+streamID)
					if gErr != nil {
						return
					}
					data, rErr := io.ReadAll(rc)
					_ = rc.Close()
					if rErr != nil {
						return
					}
					remoteMu.Lock()
					remoteFiles[path] = data
					remoteMu.Unlock()
					sum := sha256.Sum256(data)
					_ = devClient.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
						"commandId": cmdID,
						"status":    "succeeded",
						"result": map[string]any{
							"path":     path,
							"streamId": streamID,
							"size":     len(data),
							"sha256":   hex.EncodeToString(sum[:]),
							"mode":     "overwrite",
						},
					}, nil)
				}(cmd.ID, p, sid)

			case "data.apps.install":
				sid := cmd.Params["streamId"].(string)
				go func(cmdID, streamID string) {
					rc, gErr := devClient.GetStream(ctx, "devices/"+devID+"/streams/"+streamID)
					if gErr != nil {
						return
					}
					apkBytes, rErr := io.ReadAll(rc)
					_ = rc.Close()
					if rErr != nil {
						return
					}
					_ = devClient.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
						"commandId": cmdID,
						"status":    "succeeded",
						"result": map[string]any{
							"installed":   true,
							"packageName": "com.example.demo",
							"streamId":    streamID,
							"bytes":       len(apkBytes),
						},
					}, nil)
				}(cmd.ID, sid)
			}
		}
	}()

	tmpDir := t.TempDir()

	// 1. FilesPull with SHA-256 & byte-count verification.
	pulledPath := filepath.Join(tmpDir, "pulled.bin")
	pullRes, err := h.admin.FilesPull(ctx, devID, client.FilesPullInput{
		RemotePath: "/sdcard/Download/hello.bin",
		OutPath:    pulledPath,
	})
	if err != nil {
		t.Fatalf("FilesPull failed: %v", err)
	}
	diskPulled, err := os.ReadFile(pulledPath)
	if err != nil || !bytes.Equal(diskPulled, remoteFiles["/sdcard/Download/hello.bin"]) {
		t.Fatalf("pulled file mismatch: len=%d err=%v", len(diskPulled), err)
	}
	if pullRes.Bytes != int64(len(diskPulled)) {
		t.Fatalf("pullRes.Bytes=%d, want %d", pullRes.Bytes, len(diskPulled))
	}

	// 2. Burned streamId reuse returns 409 Conflict!
	_, burnErr := h.admin.GetStream(ctx, fmt.Sprintf("devices/%s/streams/%s", devID, pullRes.StreamID))
	var ceBurn *client.ClientError
	if !errors.As(burnErr, &ceBurn) || ceBurn.Status != 409 {
		t.Fatalf("expected 409 reusing burned streamId, got %v", burnErr)
	}

	// 3. FilesPush uploads local file -> verified on phone!
	pushSrcPath := filepath.Join(tmpDir, "upload.bin")
	pushPayload := bytes.Repeat([]byte{0xca, 0xfe, 0xba, 0xbe}, 5000)
	if err := os.WriteFile(pushSrcPath, pushPayload, 0o644); err != nil {
		t.Fatalf("write upload.bin: %v", err)
	}
	pushRes, err := h.admin.FilesPush(ctx, devID, client.FilesPushInput{
		InPath:     pushSrcPath,
		RemotePath: "/sdcard/Download/uploaded.bin",
	})
	if err != nil || pushRes.Bytes != int64(len(pushPayload)) {
		t.Fatalf("FilesPush failed: %+v err=%v", pushRes, err)
	}
	remoteMu.Lock()
	gotUploaded := slices_Clone(remoteFiles["/sdcard/Download/uploaded.bin"])
	remoteMu.Unlock()
	if !bytes.Equal(gotUploaded, pushPayload) {
		t.Fatal("uploaded bytes on simulated phone did not match source file")
	}

	// 4. AppsInstall streams APK (and rejects 0-byte APK upfront).
	emptyAPK := filepath.Join(tmpDir, "empty.apk")
	_ = os.WriteFile(emptyAPK, nil, 0o644)
	if _, err := h.admin.AppsInstall(ctx, devID, client.AppsInstallInput{APKPath: emptyAPK}); err == nil {
		t.Fatal("expected 0-byte APK to be rejected")
	}
	validAPK := filepath.Join(tmpDir, "app.apk")
	_ = os.WriteFile(validAPK, []byte("PK\x03\x04fake-apk-payload"), 0o644)
	instRes, err := h.admin.AppsInstall(ctx, devID, client.AppsInstallInput{APKPath: validAPK})
	if err != nil || instRes.Status != "succeeded" {
		t.Fatalf("AppsInstall failed: %+v err=%v", instRes, err)
	}

	// 5. Mid-stream writer abort MUST cause GET truncation error (never clean EOF) AND unlink OutPath!
	truncateNextPull.Store(true)
	truncatedOut := filepath.Join(tmpDir, "truncated.bin")
	if _, err := h.admin.FilesPull(ctx, devID, client.FilesPullInput{
		RemotePath:  "/sdcard/Download/hello.bin",
		OutPath:     truncatedOut,
		WaitTimeout: 3 * time.Second,
	}); err == nil {
		t.Fatal("expected FilesPull to fail on mid-stream writer truncation")
	}
	if _, statErr := os.Lstat(truncatedOut); !os.IsNotExist(statErr) {
		t.Fatalf("truncated output file was not unlinked! statErr=%v", statErr)
	}

	// 6. Early GET reader disconnect -> PUT receives 502 Bad Gateway!
	earlyStreamID := "stream_early_reader_drop_01"
	putErrCh := make(chan error, 1)
	go func() {
		slowReader, slowWriter := io.Pipe()
		go func() {
			_, _ = slowWriter.Write(bytes.Repeat([]byte("X"), 64*1024))
			time.Sleep(300 * time.Millisecond)
			_, _ = slowWriter.Write(bytes.Repeat([]byte("Y"), 64*1024))
			_ = slowWriter.Close()
		}()
		_, pErr := devClient.PutStream(ctx, "devices/"+devID+"/streams/"+earlyStreamID, slowReader, nil)
		putErrCh <- pErr
	}()
	rcEarly, err := h.admin.GetStream(ctx, "devices/"+devID+"/streams/"+earlyStreamID)
	if err != nil {
		t.Fatalf("GetStream early: %v", err)
	}
	oneByte := make([]byte, 16)
	_, _ = rcEarly.Read(oneByte)
	_ = rcEarly.Close() // Disconnect reader early before EOF!
	pErr := <-putErrCh
	var cePut *client.ClientError
	if !errors.As(pErr, &cePut) || cePut.Status != 502 {
		t.Fatalf("expected 502 on PUT when GET reader disconnects early, got %v", pErr)
	}

	// 7. Upfront 413 Payload Too Large (> 1 MiB configured MaxStreamBytes), live chunked 413, 408 timeout, and 5th stream 429!
	tooBigLen := int64(2 * 1024 * 1024)
	_, err413 := h.admin.PutStream(ctx, "devices/"+devID+"/streams/stream_too_large_upfront_01", io.LimitReader(zeroByteReader{}, tooBigLen), &tooBigLen)
	var ce413 *client.ClientError
	if !errors.As(err413, &ce413) || ce413.Status != 413 {
		t.Fatalf("expected 413 upfront on oversized Content-Length, got %v", err413)
	}

	// Live chunked > 1 MiB (no Content-Length header): PUT fails with 413 AND paired GET aborts with truncation error!
	liveChunkedID := "stream_too_large_live_chunked_01"
	liveGetErrCh := make(chan error, 1)
	go func() {
		rcLive, gErr := h.admin.GetStream(ctx, "devices/"+devID+"/streams/"+liveChunkedID)
		if gErr != nil {
			liveGetErrCh <- gErr
			return
		}
		_, rErr := io.ReadAll(rcLive)
		_ = rcLive.Close()
		liveGetErrCh <- rErr
	}()
	liveOverLimitLen := int64(1024*1024 + 1024)
	_, errLive413 := devClient.PutStream(ctx, "devices/"+devID+"/streams/"+liveChunkedID, io.LimitReader(zeroByteReader{}, liveOverLimitLen), nil)
	var ceLive413 *client.ClientError
	if !errors.As(errLive413, &ceLive413) || ceLive413.Status != 413 {
		t.Fatalf("expected 413 on live chunked stream exceeding MaxStreamBytes, got %v", errLive413)
	}
	if liveGetErr := <-liveGetErrCh; liveGetErr == nil {
		t.Fatal("expected paired GET to fail with truncation error when live chunked PUT exceeded MaxStreamBytes")
	}

	// 4 waiting streams fill concurrency limit -> 5th returns 429 Too Many Requests!
	var waitWG sync.WaitGroup
	cancelWaitCtx, cancelWait := context.WithCancel(ctx)
	for i := 0; i < 4; i++ {
		waitWG.Add(1)
		sid := fmt.Sprintf("stream_concurrent_slot_%02d", i)
		go func(s string) {
			defer waitWG.Done()
			_, _ = h.admin.GetStream(cancelWaitCtx, "devices/"+devID+"/streams/"+s)
		}(sid)
	}
	time.Sleep(60 * time.Millisecond)
	_, err429 := h.admin.GetStream(ctx, "devices/"+devID+"/streams/stream_concurrent_fifth_05")
	var ce429 *client.ClientError
	if !errors.As(err429, &ce429) || ce429.Status != 429 {
		cancelWait()
		waitWG.Wait()
		t.Fatalf("expected 429 on 5th concurrent stream, got %v", err429)
	}
	// Let the 4 orphan streams hit the 400ms rendezvous timeout (408)!
	waitWG.Wait()
	cancelWait()

	// 8. Mid-stream "data" grant revocation aborts active GET stream with unexpected EOF and PUT with 403!
	revokeStreamID := "stream_revoke_mid_flight_01"
	revokePutCh := make(chan error, 1)
	prRev, pwRev := io.Pipe()
	go func() {
		_, _ = pwRev.Write([]byte("first-chunk-before-revoke"))
		// Keep open until revoked!
	}()
	go func() {
		_, rPutErr := devClient.PutStream(ctx, "devices/"+devID+"/streams/"+revokeStreamID, prRev, nil)
		revokePutCh <- rPutErr
	}()
	rcRev, err := h.admin.GetStream(ctx, "devices/"+devID+"/streams/"+revokeStreamID)
	if err != nil {
		t.Fatalf("GetStream revoke test: %v", err)
	}
	firstBuf := make([]byte, 64)
	nFirst, _ := rcRev.Read(firstBuf)
	if nFirst == 0 {
		t.Fatal("expected initial bytes before grant revocation")
	}
	// Revoke "data" grant while stream is mid-flight!
	if _, err := h.admin.SetScopes(ctx, devID, []simp.Scope{simp.ScopeSMS}); err != nil {
		t.Fatalf("SetScopes revoke data: %v", err)
	}
	_, restErr := io.ReadAll(rcRev)
	_ = rcRev.Close()
	_ = pwRev.Close()
	if restErr == nil {
		t.Fatal("expected GET stream to fail with truncation error upon mid-stream data grant revocation, got clean EOF!")
	}
	revPutErr := <-revokePutCh
	var ceRev *client.ClientError
	if !errors.As(revPutErr, &ceRev) || ceRev.Status != 403 {
		t.Fatalf("expected PUT to fail with 403 upon data grant revocation, got %v", revPutErr)
	}
}

func slicesClone(b []byte) []byte { return slices_Clone(b) }

type zeroByteReader struct{}

func (zeroByteReader) Read(p []byte) (int, error) {
	clear(p)
	return len(p), nil
}

type stalledAfterNBody struct {
	payload []byte
	sent    bool
	closed  chan struct{}
	once    sync.Once
}

func newStalledAfterNBody(b []byte) *stalledAfterNBody {
	return &stalledAfterNBody{
		payload: b,
		closed:  make(chan struct{}),
	}
}

func (s *stalledAfterNBody) Read(p []byte) (int, error) {
	if !s.sent {
		s.sent = true
		n := copy(p, s.payload)
		return n, nil
	}
	<-s.closed
	return 0, errors.New("stalled body closed")
}

func (s *stalledAfterNBody) Close() error {
	s.once.Do(func() { close(s.closed) })
	return nil
}

func TestGatewayRound1Regressions(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	h := newTestHarness(t, func(cfg *gateway.Config) {
		cfg.StreamRendezvousTimeout = 150 * time.Millisecond
	})
	reg, devClient := h.enrollAndRegister()
	devID := reg.Device.ID

	// 1. Falsy/null CommandRecord.Result values survive POST /results and GET /commands/{id},
	//    while nested apiKeyHash/signingSecret inside Result and Sms.Metadata are stripped!
	falsyResults := []struct {
		name     string
		val      any
		wantJSON string
	}{
		{"null", nil, "null"},
		{"false", false, "false"},
		{"zero", 0, "0"},
		{"empty_str", "", `""`},
		{"empty_arr", []any{}, "[]"},
		{"empty_obj", map[string]any{}, "{}"},
	}
	for _, tc := range falsyResults {
		cmd, err := h.admin.SubmitCommand(ctx, devID, simp.CommandInput{
			Type:           "signals.status",
			Params:         map[string]any{},
			IdempotencyKey: "http-falsy-" + tc.name,
		})
		if err != nil {
			t.Fatalf("%s SubmitCommand: %v", tc.name, err)
		}
		if err := devClient.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
			"commandId": cmd.ID,
			"status":    "succeeded",
			"result":    tc.val,
		}, nil); err != nil {
			t.Fatalf("%s POST /results: %v", tc.name, err)
		}

		var rawFields map[string]json.RawMessage
		if err := h.admin.Request(ctx, http.MethodGet, "devices/"+devID+"/commands/"+cmd.ID, nil, nil, &rawFields); err != nil {
			t.Fatalf("%s GET /commands: %v", tc.name, err)
		}
		gotRaw, ok := rawFields["result"]
		if !ok {
			t.Fatalf("%s: GET /commands omitted \"result\" field", tc.name)
		}
		if string(gotRaw) != tc.wantJSON {
			t.Fatalf("%s: GET /commands result = %s, want %s", tc.name, string(gotRaw), tc.wantJSON)
		}
		gotCmd, err := h.admin.GetCommand(ctx, devID, cmd.ID)
		if err != nil || !gotCmd.HasResult {
			t.Fatalf("%s: GetCommand HasResult=%v err=%v", tc.name, gotCmd != nil && gotCmd.HasResult, err)
		}
	}

	// Nested secret redaction over HTTP GET /commands/{id} and GET /messages.
	secCmd, err := h.admin.SubmitCommand(ctx, devID, simp.CommandInput{
		Type:           "signals.status",
		Params:         map[string]any{},
		IdempotencyKey: "http-nested-secret-cmd",
	})
	if err != nil {
		t.Fatalf("SubmitCommand nested secret: %v", err)
	}
	if err := devClient.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
		"commandId": secCmd.ID,
		"status":    "succeeded",
		"result": map[string]any{
			"safe":          "visible",
			"apiKeyHash":    "must-not-leak-hash",
			"signingSecret": "must-not-leak-secret",
		},
	}, nil); err != nil {
		t.Fatalf("POST /results nested secret: %v", err)
	}
	var secCmdRaw json.RawMessage
	if err := h.admin.Request(ctx, http.MethodGet, "devices/"+devID+"/commands/"+secCmd.ID, nil, nil, &secCmdRaw); err != nil {
		t.Fatalf("GET /commands nested secret: %v", err)
	}
	if strings.Contains(string(secCmdRaw), "apiKeyHash") || strings.Contains(string(secCmdRaw), "signingSecret") || strings.Contains(string(secCmdRaw), "must-not-leak") {
		t.Fatalf("HTTP GET /commands leaked nested secret fields: %s", string(secCmdRaw))
	}

	msgBody := "hello metadata"
	recip := "+48123456789"
	_, err = h.stores.Sms.Create(ctx, simp.NewSms{
		DeviceID:  devID,
		Message:   &msgBody,
		Type:      "SENT",
		Recipient: &recip,
		Status:    "sent",
		Metadata: map[string]any{
			"simNumber":     1,
			"apiKeyHash":    "sms-meta-hash-leak",
			"signingSecret": "sms-meta-sign-leak",
		},
	})
	if err != nil {
		t.Fatalf("Sms.Create with nested secret metadata: %v", err)
	}
	var rawMsgs json.RawMessage
	if err := h.admin.Request(ctx, http.MethodGet, "devices/"+devID+"/messages", nil, nil, &rawMsgs); err != nil {
		t.Fatalf("GET /messages: %v", err)
	}
	if strings.Contains(string(rawMsgs), "apiKeyHash") || strings.Contains(string(rawMsgs), "signingSecret") || strings.Contains(string(rawMsgs), "sms-meta-") {
		t.Fatalf("HTTP GET /messages leaked nested secret fields: %s", string(rawMsgs))
	}

	// 2. serveStreamPUT EOF-drain timeout: writer declares Content-Length: 32, sends 32 bytes
	//    (so GET finishes reading all 32 bytes), and then stalls without sending EOF.
	//    PUT MUST time out cleanly with 502 Bad Gateway within StreamRendezvousTimeout!
	stalledStreamID := "stream_stalled_after_byte_n_01"
	payload32 := bytes.Repeat([]byte("Z"), 32)
	getDone := make(chan error, 1)
	go func() {
		rc, gErr := h.admin.GetStream(ctx, "devices/"+devID+"/streams/"+stalledStreamID)
		if gErr != nil {
			getDone <- gErr
			return
		}
		got, rErr := io.ReadAll(rc)
		_ = rc.Close()
		if rErr != nil {
			getDone <- rErr
			return
		}
		if !bytes.Equal(got, payload32) {
			getDone <- fmt.Errorf("got %d bytes, want 32", len(got))
			return
		}
		getDone <- nil
	}()

	stalledBody := newStalledAfterNBody(payload32)
	defer stalledBody.Close()
	putReq := httptest.NewRequest(http.MethodPut, "/api/v1/sender/devices/"+devID+"/streams/"+stalledStreamID, stalledBody)
	putReq.Header.Set("x-api-key", reg.ApiKey)
	putReq.Header.Set("Content-Type", "application/octet-stream")
	putReq.Header.Set("Content-Length", "32")
	putRec := httptest.NewRecorder()

	putDone := make(chan struct{})
	go func() {
		h.gw.ServeHTTP(putRec, putReq)
		close(putDone)
	}()

	select {
	case gErr := <-getDone:
		if gErr != nil {
			t.Fatalf("GET on fixed-length stream failed: %v", gErr)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("GET timed out waiting for 32 bytes")
	}

	select {
	case <-putDone:
		if putRec.Code != http.StatusBadGateway {
			t.Fatalf("expected 502 Bad Gateway on stalled post-byte-N PUT writer, got %d (%s)", putRec.Code, putRec.Body.String())
		}
	case <-time.After(2 * time.Second):
		t.Fatal("serveStreamPUT hung waiting for post-byte-N EOF!")
	}

	// 3. High-frame-count small screen frames (> 2048 frames, ~260 KiB << 4 MiB) MUST NOT
	//    trigger premature 1008 drop, AND direct Go h.gw.Control.Submit({control: false})
	//    MUST enforce read-only consumer policy!
	burstSessID := "scr_burst_frames_01"
	if _, err := h.gw.Control.Submit(ctx, devID, simp.CommandInput{
		Type:           "screen.start",
		Params:         map[string]any{"sessionId": burstSessID, "control": false},
		IdempotencyKey: "direct-go-submit-readonly",
	}); err != nil {
		t.Fatalf("direct gw.Control.Submit screen.start: %v", err)
	}

	devScrWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+burstSessID)
	if err != nil {
		t.Fatalf("open devScrWS: %v", err)
	}
	defer devScrWS.Close()
	conScrWS, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+burstSessID)
	if err != nil {
		t.Fatalf("open conScrWS: %v", err)
	}
	defer conScrWS.Close()

	const frameCount = 2600 // > 2048 old fixed channel cap, 2600 * 100B = 260 KiB << 4 MiB
	smallPayload := bytes.Repeat([]byte{0x42}, 99)
	smallFrame, _ := screen.EncodeVideoFrame(smallPayload) // 100 bytes total
	for i := 0; i < frameCount; i++ {
		if err := devScrWS.WriteMessage(websocket.BinaryMessage, smallFrame); err != nil {
			t.Fatalf("write small frame %d: %v", i, err)
		}
	}
	for i := 0; i < frameCount; i++ {
		mt, data, rErr := conScrWS.ReadMessage()
		if rErr != nil || mt != websocket.BinaryMessage || len(data) != 100 {
			t.Fatalf("read small frame %d failed: mt=%d len=%d err=%v", i, mt, len(data), rErr)
		}
	}

	// Because h.gw.Control.Submit registered control: false via OnSubmitted hook,
	// consumer sending 0x02 control frame MUST be rejected with 1008!
	badCtrl, _ := screen.EncodeControlFrame([]byte{screen.ControlTypeRotateDevice})
	_ = conScrWS.WriteMessage(websocket.BinaryMessage, badCtrl)
	_, _, ctrlPolicyErr := conScrWS.ReadMessage()
	var wsCloseErr *websocket.CloseError
	if !errors.As(ctrlPolicyErr, &wsCloseErr) || wsCloseErr.Code != 1008 {
		t.Fatalf("expected 1008 when consumer sends 0x02 after direct gw.Control.Submit(control:false), got %v", ctrlPolicyErr)
	}

	// 4. Special-character callId ("call id#1") over audio WebSocket single-encodes and pairs cleanly!
	ctrlWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("open control WS: %v", err)
	}
	defer ctrlWS.Close()
	_ = ctrlWS.WriteJSON(map[string]any{"kind": "hello", "capabilities": []string{"voice"}, "health": map[string]any{}})
	var readyMsg map[string]any
	if err := ctrlWS.ReadJSON(&readyMsg); err != nil {
		t.Fatalf("read ready: %v", err)
	}
	// Drain pending screen.start delivery if queued before hello.
	_ = ctrlWS.SetReadDeadline(time.Now().Add(80 * time.Millisecond))
	var maybePending map[string]any
	_ = ctrlWS.ReadJSON(&maybePending)
	_ = ctrlWS.SetReadDeadline(time.Time{})

	specialCallID := "call id#1"
	_ = ctrlWS.WriteJSON(map[string]any{
		"kind": "event",
		"id":   simp.NewUUID(),
		"type": "voice.call",
		"data": map[string]any{"callId": specialCallID, "state": "active", "mode": "raw"},
	})
	var evAck map[string]any
	if err := ctrlWS.ReadJSON(&evAck); err != nil {
		t.Fatalf("read voice.call event ack: %v", err)
	}

	devAudioWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/audio/"+specialCallID)
	if err != nil {
		t.Fatalf("open devAudioWS with special callId: %v", err)
	}
	defer devAudioWS.Close()
	conAudioWS, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/audio/"+specialCallID)
	if err != nil {
		t.Fatalf("open conAudioWS with special callId: %v", err)
	}
	defer conAudioWS.Close()

	pcm320 := bytes.Repeat([]byte{0x7f}, 320)
	if err := devAudioWS.WriteMessage(websocket.BinaryMessage, pcm320); err != nil {
		t.Fatalf("write pcm320: %v", err)
	}
	if _, gotPCM, err := conAudioWS.ReadMessage(); err != nil || !bytes.Equal(gotPCM, pcm320) {
		t.Fatalf("audio relay with special callId failed: len=%d err=%v", len(gotPCM), err)
	}

	// 5. Direct programmatic call to h.gw.Sender.RevokeDevice MUST flush {"kind":"ready","grants":[]}
	//    and then tear down active control & audio sockets!
	if _, err := h.gw.Sender.RevokeDevice(ctx, devID); err != nil {
		t.Fatalf("direct gw.Sender.RevokeDevice: %v", err)
	}
	ctrlClosedCh := make(chan error, 1)
	go func() {
		var readyMsg map[string]any
		if err := ctrlWS.ReadJSON(&readyMsg); err != nil {
			ctrlClosedCh <- fmt.Errorf("expected ready frame before close on RevokeDevice, got %w", err)
			return
		}
		if readyMsg["kind"] != "ready" {
			ctrlClosedCh <- fmt.Errorf("expected kind=ready before close, got %#v", readyMsg)
			return
		}
		if grants, ok := readyMsg["grants"].([]any); !ok || len(grants) != 0 {
			ctrlClosedCh <- fmt.Errorf("expected empty grants on RevokeDevice ready frame, got %#v", readyMsg["grants"])
			return
		}
		var after map[string]any
		if err := ctrlWS.ReadJSON(&after); err == nil {
			ctrlClosedCh <- fmt.Errorf("expected control WebSocket to close after ready frame, got %#v", after)
			return
		}
		ctrlClosedCh <- nil
	}()
	select {
	case cErr := <-ctrlClosedCh:
		if cErr != nil {
			t.Fatal(cErr)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("control WebSocket remained open after direct gw.Sender.RevokeDevice")
	}
}

func TestGatewayRound2Regressions(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	// Use a large 10s StreamRendezvousTimeout so any failure to interrupt (*http.body).Read
	// via SetReadDeadline(time.Now()) immediately fails the < 1s assertion!
	h := newTestHarness(t, func(cfg *gateway.Config) {
		cfg.StreamRendezvousTimeout = 10 * time.Second
	})
	reg, devClient := h.enrollAndRegister()
	devID := reg.Device.ID

	// 1(a). Mid-flight "data" grant revocation over real HTTP/1.1 httptest.NewServer while PUT
	//       has an open stalled io.PipeReader (pw NEVER closed until AFTER PUT returns!).
	midFlightID := "stream_r2_midflight_open_pipe_01"
	prMid, pwMid := io.Pipe()
	putMidCh := make(chan error, 1)
	go func() {
		declLen := int64(4096)
		_, pErr := devClient.PutStream(ctx, "devices/"+devID+"/streams/"+midFlightID, prMid, &declLen)
		putMidCh <- pErr
	}()
	go func() {
		_, _ = pwMid.Write([]byte("initial-24-bytes-chunk!!"))
		// Intentionally do NOT close pwMid here — server is blocked inside (*http.body).Read!
	}()

	rcMid, err := h.admin.GetStream(ctx, "devices/"+devID+"/streams/"+midFlightID)
	if err != nil {
		_ = pwMid.Close()
		t.Fatalf("GetStream mid-flight: %v", err)
	}
	firstChunk := make([]byte, 24)
	if _, err := io.ReadFull(rcMid, firstChunk); err != nil {
		_ = rcMid.Close()
		_ = pwMid.Close()
		t.Fatalf("io.ReadFull initial 24 bytes: %v", err)
	}

	startRevokeMid := time.Now()
	if _, err := h.admin.SetScopes(ctx, devID, []simp.Scope{simp.ScopeSMS, simp.ScopeScreen}); err != nil {
		_ = rcMid.Close()
		_ = pwMid.Close()
		t.Fatalf("SetScopes revoke data mid-flight: %v", err)
	}

	select {
	case pErr := <-putMidCh:
		elapsed := time.Since(startRevokeMid)
		var ce *client.ClientError
		if !errors.As(pErr, &ce) || ce.Status != http.StatusForbidden {
			_ = rcMid.Close()
			_ = pwMid.Close()
			t.Fatalf("expected PUT to fail with 403 Forbidden on mid-flight revoke, got %v", pErr)
		}
		if elapsed >= 1*time.Second {
			_ = rcMid.Close()
			_ = pwMid.Close()
			t.Fatalf("mid-flight PUT took %v to unblock (expected < 1s with 10s rendezvous timeout)", elapsed)
		}
	case <-time.After(1500 * time.Millisecond):
		_ = rcMid.Close()
		_ = pwMid.Close()
		t.Fatal("mid-flight stalled PUT hung > 1.5s on data revocation (blocked on (*http.body).mu)!")
	}
	_, getRestErr := io.ReadAll(rcMid)
	_ = rcMid.Close()
	_ = pwMid.Close() // Closed ONLY AFTER PUT already returned!
	if getRestErr == nil {
		t.Fatal("expected GET to see truncation error after mid-flight data grant revocation")
	}

	// 1(b). Post-byte-N EOF drain "data" grant revocation over a REAL HTTP/1.1 httptest.NewServer
	//       with 10s StreamRendezvousTimeout: PUT streams chunked over live TCP (so r.Body is a real
	//       Go net/http *http.body holding b.mu on Read!) with Content-Length: 32 injected before
	//       gw.ServeHTTP, writes all 32 bytes without closing pwDrain (no 0\r\n\r\n chunk EOF),
	//       GET finishes reading all 32 bytes, serveStreamPUT blocks in post-byte-N r.Body.Read(extra[:]),
	//       and revoking "data" MUST unblock PUT with 403 Forbidden in < 1s!
	if _, err := h.admin.SetScopes(ctx, devID, simp.AllScopes); err != nil {
		t.Fatalf("re-grant scopes: %v", err)
	}
	realDrainSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if forcedCL := r.Header.Get("X-Test-Declared-Length"); forcedCL != "" {
			r.Header.Set("Content-Length", forcedCL)
		}
		h.gw.ServeHTTP(w, r)
	}))
	defer realDrainSrv.Close()

	drainAdmin, err := client.New(client.Options{
		URL:        realDrainSrv.URL + "/api/v1/sender/",
		Secret:     "test-server-secret-1234",
		HTTPClient: realDrainSrv.Client(),
	})
	if err != nil {
		t.Fatalf("drainAdmin New: %v", err)
	}

	drainStreamID := "stream_r2_post_byte_n_drain_01"
	payload32 := bytes.Repeat([]byte("D"), 32)
	prDrain, pwDrain := io.Pipe()
	type putOutcome struct {
		status int
		body   string
	}
	putDrainCh := make(chan putOutcome, 1)
	putDrainErrCh := make(chan error, 1)
	go func() {
		putURL := realDrainSrv.URL + "/api/v1/sender/devices/" + devID + "/streams/" + drainStreamID
		req, rErr := http.NewRequestWithContext(ctx, http.MethodPut, putURL, prDrain)
		if rErr != nil {
			putDrainErrCh <- rErr
			return
		}
		req.Close = true
		req.Header.Set("x-api-key", reg.ApiKey)
		req.Header.Set("Content-Type", "application/octet-stream")
		req.Header.Set("X-Test-Declared-Length", "32")
		resp, dErr := realDrainSrv.Client().Do(req)
		if dErr != nil {
			putDrainErrCh <- dErr
			return
		}
		b, _ := io.ReadAll(resp.Body)
		_ = resp.Body.Close()
		putDrainCh <- putOutcome{status: resp.StatusCode, body: string(b)}
	}()
	go func() {
		_, _ = pwDrain.Write(payload32)
		// Keep pwDrain OPEN after all 32 declared bytes so PUT blocks in post-byte-N (*http.body).Read!
	}()

	rcDrain, err := drainAdmin.GetStream(ctx, "devices/"+devID+"/streams/"+drainStreamID)
	if err != nil {
		_ = pwDrain.Close()
		t.Fatalf("drainAdmin.GetStream: %v", err)
	}
	got32, err := io.ReadAll(rcDrain)
	_ = rcDrain.Close()
	if err != nil || !bytes.Equal(got32, payload32) {
		_ = pwDrain.Close()
		t.Fatalf("GET fixed 32B failed: len=%d err=%v", len(got32), err)
	}

	// Give serveStreamPUT 20ms to enter the post-byte-N EOF drain read (with 10s deadline), then revoke "data"!
	time.Sleep(20 * time.Millisecond)
	startRevokeDrain := time.Now()
	if _, err := h.admin.SetScopes(ctx, devID, []simp.Scope{simp.ScopeSMS, simp.ScopeScreen}); err != nil {
		_ = pwDrain.Close()
		t.Fatalf("SetScopes revoke during post-byte-N drain: %v", err)
	}

	select {
	case out := <-putDrainCh:
		elapsed := time.Since(startRevokeDrain)
		if out.status != http.StatusForbidden {
			_ = pwDrain.Close()
			t.Fatalf("expected PUT in post-byte-N drain to abort with 403 Forbidden, got HTTP %d (%s)", out.status, out.body)
		}
		if elapsed >= 1*time.Second {
			_ = pwDrain.Close()
			t.Fatalf("post-byte-N drain PUT took %v to unblock (expected < 1s, timeout was 10s)", elapsed)
		}
	case pErr := <-putDrainErrCh:
		_ = pwDrain.Close()
		t.Fatalf("post-byte-N drain PUT transport error instead of 403 response: %v", pErr)
	case <-time.After(1500 * time.Millisecond):
		_ = pwDrain.Close()
		t.Fatal("post-byte-N drain PUT hung > 1.5s on data revocation (blocked on (*http.body).mu)!")
	}
	_ = pwDrain.Close() // Closed ONLY AFTER PUT already returned 403!

	// 2. Concurrent idempotent retry (8 goroutines x 6 rounds) for screen.start {control: false}
	//    MUST NEVER poison seenScreenCommands or lose the read-only control: false policy!
	for round := 0; round < 6; round++ {
		sessID := fmt.Sprintf("scr_r2_idem_race_%02d", round)
		idemKey := fmt.Sprintf("idem-r2-screen-%02d", round)

		var wg sync.WaitGroup
		startGun := make(chan struct{})
		errs := make(chan error, 8)
		for g := 0; g < 8; g++ {
			wg.Add(1)
			go func() {
				defer wg.Done()
				<-startGun
				_, sErr := h.admin.SubmitCommand(ctx, devID, simp.CommandInput{
					Type:           "screen.start",
					Params:         map[string]any{"sessionId": sessID, "control": false},
					IdempotencyKey: idemKey,
				})
				if sErr != nil {
					errs <- sErr
				}
			}()
		}
		close(startGun)
		wg.Wait()
		close(errs)
		for sErr := range errs {
			t.Fatalf("round %d concurrent SubmitCommand failed: %v", round, sErr)
		}

		dws, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+sessID)
		if err != nil {
			t.Fatalf("round %d open device screen WS: %v", round, err)
		}
		cws, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+sessID)
		if err != nil {
			_ = dws.Close()
			t.Fatalf("round %d open consumer screen WS: %v", round, err)
		}

		ctrlFrame, _ := screen.EncodeControlFrame([]byte{screen.ControlTypeRotateDevice})
		_ = cws.WriteMessage(websocket.BinaryMessage, ctrlFrame)
		_, _, rErr := cws.ReadMessage()
		_ = cws.Close()
		_ = dws.Close()

		var closeErr *websocket.CloseError
		if !errors.As(rErr, &closeErr) || closeErr.Code != websocket.ClosePolicyViolation {
			t.Fatalf("round %d: expected 1008 policy violation on consumer 0x02 after concurrent screen.start(control:false), got %v", round, rErr)
		}
	}
}

type hookStateStore struct {
	inner     simp.StateStore
	onReadMu  sync.Mutex
	onReadKey string
	onReadFn  func()
}

func (h *hookStateStore) Transact(ctx context.Context, key string, mutate func(state map[string]any) error) error {
	return h.inner.Transact(ctx, key, mutate)
}

func (h *hookStateStore) Read(ctx context.Context, key string, view func(state map[string]any) error) error {
	err := h.inner.Read(ctx, key, view)
	h.onReadMu.Lock()
	var fn func()
	if h.onReadFn != nil && h.onReadKey == key {
		fn = h.onReadFn
		h.onReadFn = nil
	}
	h.onReadMu.Unlock()
	if fn != nil {
		fn()
	}
	return err
}

type hijackHookResponseWriter struct {
	http.ResponseWriter
	onHijack func()
}

func (w *hijackHookResponseWriter) Flush() {
	if f, ok := w.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

func (w *hijackHookResponseWriter) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	hj, ok := w.ResponseWriter.(http.Hijacker)
	if !ok {
		return nil, nil, errors.New("underlying ResponseWriter does not support Hijack")
	}
	conn, rw, err := hj.Hijack()
	if err == nil && w.onHijack != nil {
		w.onHijack()
	}
	return conn, rw, err
}

func TestGatewayRound3Regressions(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	// 1. WebSocket upgrade TOCTOU (wsAuthEpoch) both BEFORE upgrader.Upgrade (during async
	//    Capabilities read -> HTTP 403) and DURING upgrader.Upgrade Hijack (after pre-upgrade
	//    checks pass -> immediate WebSocket 1008 close without attaching to g.screens / g.sockets).
	stores := simp.NewMemoryStores()
	hState := &hookStateStore{inner: simp.NewMemoryStateStore()}
	gw, err := gateway.New(gateway.Config{
		Stores:                     stores,
		State:                      hState,
		ServerSecret:               "r3-secret-1234",
		MaxScreenSessionsPerDevice: 1,
		StreamRendezvousTimeout:    10 * time.Second,
		Fcm: simp.FcmConfig{
			ProjectID: "simp-r3",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "fcm-r3"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()

	var hijackMu sync.Mutex
	var hijackOnceFn func()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hijackMu.Lock()
		fn := hijackOnceFn
		hijackOnceFn = nil
		hijackMu.Unlock()
		if fn != nil {
			gw.ServeHTTP(&hijackHookResponseWriter{ResponseWriter: w, onHijack: fn}, r)
			return
		}
		gw.ServeHTTP(w, r)
	}))
	defer srv.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL + "/api/v1/sender/",
		Secret:     "r3-secret-1234",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("adminCli: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "r3-fcm"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	devCli, err := client.New(client.Options{
		URL:          srv.URL + "/api/v1/sender/",
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("devCli: %v", err)
	}

	// 1(a). Revoke "screen" right inside async Capabilities read BEFORE upgrader.Upgrade -> HTTP 403!
	hState.onReadMu.Lock()
	hState.onReadKey = "device:" + devID
	hState.onReadFn = func() {
		_, _ = gw.Control.Grant(ctx, devID, []simp.Scope{simp.ScopeSMS, simp.ScopeData})
	}
	hState.onReadMu.Unlock()

	if wsPre, preErr := devCli.OpenWebSocket(ctx, "devices/"+devID+"/screen/scr_toctou_pre_01"); preErr == nil {
		_ = wsPre.Close()
		t.Fatal("expected screen WS upgrade to fail when grant was revoked during pre-upgrade Capabilities check")
	} else if !strings.Contains(preErr.Error(), "403") {
		t.Fatalf("expected HTTP 403 on pre-upgrade wsAuthEpoch mismatch, got %v", preErr)
	}

	// 1(b). Revoke "screen" DURING upgrader.Upgrade Hijack (after pre-upgrade checks passed!)
	//       -> WebSocket closes immediately with 1008 and NEVER consumes the 1-session device limit!
	if _, err := gw.Control.Grant(ctx, devID, simp.AllScopes); err != nil {
		t.Fatalf("re-grant scopes: %v", err)
	}
	hijackMu.Lock()
	hijackOnceFn = func() {
		_, _ = gw.Control.Grant(ctx, devID, []simp.Scope{simp.ScopeSMS, simp.ScopeData})
	}
	hijackMu.Unlock()

	wsHijack, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/screen/scr_toctou_hijack_01")
	if err == nil {
		_, _, rErr := wsHijack.ReadMessage()
		_ = wsHijack.Close()
		var closeErr *websocket.CloseError
		if !errors.As(rErr, &closeErr) || closeErr.Code != websocket.ClosePolicyViolation {
			t.Fatalf("expected 1008 close on mid-upgrade screen grant revocation, got %v", rErr)
		}
	}

	// Re-grant "screen": since MaxScreenSessionsPerDevice == 1, a fresh session MUST attach cleanly
	// proving the aborted mid-upgrade socket never leaked into g.screens!
	if _, err := gw.Control.Grant(ctx, devID, simp.AllScopes); err != nil {
		t.Fatalf("re-grant scopes 2: %v", err)
	}
	wsCleanDev, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/screen/scr_after_toctou_01")
	if err != nil {
		t.Fatalf("fresh screen WS failed (leaked slot in g.screens!): %v", err)
	}
	_ = wsCleanDev.Close()

	// 2. Early GET disconnect while PUT is stalled mid-stream (4 of 100 declared bytes written,
	//    open io.PipeReader, StreamRendezvousTimeout = 10s) MUST interrupt PUT with 502 in < 1s!
	earlyDropID := "stream_r3_stalled_put_early_get_01"
	prStalled, pwStalled := io.Pipe()
	put502Ch := make(chan error, 1)
	go func() {
		decl100 := int64(100)
		_, pErr := devCli.PutStream(ctx, "devices/"+devID+"/streams/"+earlyDropID, prStalled, &decl100)
		put502Ch <- pErr
	}()
	go func() {
		_, _ = pwStalled.Write([]byte("ABCD"))
		// Keep pwStalled OPEN without writing bytes 5..100 so serveStreamPUT blocks in r.Body.Read!
	}()

	rcGet4, err := adminCli.GetStream(ctx, "devices/"+devID+"/streams/"+earlyDropID)
	if err != nil {
		_ = pwStalled.Close()
		t.Fatalf("GetStream early drop: %v", err)
	}
	four := make([]byte, 4)
	if _, err := io.ReadFull(rcGet4, four); err != nil || string(four) != "ABCD" {
		_ = rcGet4.Close()
		_ = pwStalled.Close()
		t.Fatalf("io.ReadFull 4 bytes failed: got=%q err=%v", string(four), err)
	}

	startEarlyDrop := time.Now()
	_ = rcGet4.Close() // Early GET disconnect at 4/100 bytes!

	select {
	case pErr := <-put502Ch:
		elapsed := time.Since(startEarlyDrop)
		var ce *client.ClientError
		if !errors.As(pErr, &ce) || ce.Status != http.StatusBadGateway {
			_ = pwStalled.Close()
			t.Fatalf("expected stalled PUT to fail with 502 Bad Gateway on early GET close, got %v", pErr)
		}
		if elapsed >= 1*time.Second {
			_ = pwStalled.Close()
			t.Fatalf("stalled PUT took %v to unblock after early GET close (expected < 1s, timeout was 10s)", elapsed)
		}
	case <-time.After(1500 * time.Millisecond):
		_ = pwStalled.Close()
		t.Fatal("stalled PUT hung > 1.5s after early GET reader disconnect!")
	}
	_ = pwStalled.Close() // Closed ONLY AFTER PUT already returned 502!

	// 3. Concurrent idempotent screen.start {control: false} replay ordering BEFORE OnQueued:
	//    When 8 goroutines race SubmitCommand with a live control WS connected, the read-only
	//    policy MUST already be installed the instant OnQueued pushes screen.start to the socket!
	ctrlWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("open ctrlWS: %v", err)
	}
	defer ctrlWS.Close()
	_ = ctrlWS.WriteJSON(map[string]any{"kind": "hello", "capabilities": []string{"screen"}, "health": map[string]any{}})
	var ready map[string]any
	if err := ctrlWS.ReadJSON(&ready); err != nil {
		t.Fatalf("read ready: %v", err)
	}

	onQueuedSessID := "scr_r3_onqueued_order_01"
	policyCheckCh := make(chan error, 1)
	go func() {
		var del simp.CommandDelivery
		if rErr := ctrlWS.ReadJSON(&del); rErr != nil {
			policyCheckCh <- rErr
			return
		}
		// Immediately attach screen sockets upon receiving OnQueued push!
		dws, dErr := devCli.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+onQueuedSessID)
		if dErr != nil {
			policyCheckCh <- dErr
			return
		}
		defer dws.Close()
		cws, cErr := adminCli.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+onQueuedSessID)
		if cErr != nil {
			policyCheckCh <- cErr
			return
		}
		defer cws.Close()

		ctrlFrame, _ := screen.EncodeControlFrame([]byte{screen.ControlTypeRotateDevice})
		_ = cws.WriteMessage(websocket.BinaryMessage, ctrlFrame)
		_, _, msgErr := cws.ReadMessage()
		var closeErr *websocket.CloseError
		if !errors.As(msgErr, &closeErr) || closeErr.Code != websocket.ClosePolicyViolation {
			policyCheckCh <- fmt.Errorf("expected 1008 on consumer 0x02 right after OnQueued, got %v", msgErr)
			return
		}
		policyCheckCh <- nil
	}()

	var submitWG sync.WaitGroup
	gun := make(chan struct{})
	for i := 0; i < 8; i++ {
		submitWG.Add(1)
		go func() {
			defer submitWG.Done()
			<-gun
			_, _ = adminCli.SubmitCommand(ctx, devID, simp.CommandInput{
				Type:           "screen.start",
				Params:         map[string]any{"sessionId": onQueuedSessID, "control": false},
				IdempotencyKey: "r3-idem-onqueued-order",
			})
		}()
	}
	close(gun)
	submitWG.Wait()

	if pErr := <-policyCheckCh; pErr != nil {
		t.Fatal(pErr)
	}

	// 4. Delayed retry after initial 403 (no screen grant): Call 1 commits idemKey and fails 403;
	//    >5 seconds later (via synthetic Control.Now clock advance) admin grants "screen" and Call 2
	//    retries with the same idempotencyKey -> wasReplay MUST be false and control: false enforced!
	var clockOffsetMs atomic.Int64
	baseNow := gw.Control.Now
	gw.Control.Now = func() int64 {
		return baseNow() + clockOffsetMs.Load()
	}

	if _, err := adminCli.SetScopes(ctx, devID, []simp.Scope{simp.ScopeSMS}); err != nil {
		t.Fatalf("revoke screen before 403 test: %v", err)
	}
	delayedSessID := "scr_r3_delayed_after_403"
	delayedIdem := "r3-idem-after-403-grant"
	_, err403 := adminCli.SubmitCommand(ctx, devID, simp.CommandInput{
		Type:           "screen.start",
		Params:         map[string]any{"sessionId": delayedSessID, "control": false},
		IdempotencyKey: delayedIdem,
	})
	var ce403 *client.ClientError
	if !errors.As(err403, &ce403) || ce403.Status != http.StatusForbidden {
		t.Fatalf("expected 403 on first SubmitCommand without screen grant, got %v", err403)
	}

	// Advance clock by +5000ms (> 2000ms window), grant "screen", and retry with same idempotencyKey!
	clockOffsetMs.Add(5000)
	if _, err := adminCli.SetScopes(ctx, devID, simp.AllScopes); err != nil {
		t.Fatalf("grant AllScopes after 5s: %v", err)
	}
	retriedRec, err := adminCli.SubmitCommand(ctx, devID, simp.CommandInput{
		Type:           "screen.start",
		Params:         map[string]any{"sessionId": delayedSessID, "control": false},
		IdempotencyKey: delayedIdem,
	})
	if err != nil || retriedRec.Status != "pending" {
		t.Fatalf("retried SubmitCommand after grant failed: %+v err=%v", retriedRec, err)
	}

	dwsDelayed, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+delayedSessID)
	if err != nil {
		t.Fatalf("open dwsDelayed: %v", err)
	}
	defer dwsDelayed.Close()
	cwsDelayed, err := adminCli.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+delayedSessID)
	if err != nil {
		t.Fatalf("open cwsDelayed: %v", err)
	}
	defer cwsDelayed.Close()

	ctrlFrame, _ := screen.EncodeControlFrame([]byte{screen.ControlTypeRotateDevice})
	_ = cwsDelayed.WriteMessage(websocket.BinaryMessage, ctrlFrame)
	_, _, delayedErr := cwsDelayed.ReadMessage()
	var delayedClose *websocket.CloseError
	if !errors.As(delayedErr, &delayedClose) || delayedClose.Code != websocket.ClosePolicyViolation {
		t.Fatalf("expected 1008 on consumer 0x02 after 403 -> +5s -> grant -> retry, got %v", delayedErr)
	}
}

type failingDeviceStore struct {
	simp.DeviceStore
	err error
}

func (f failingDeviceStore) List(ctx context.Context) ([]simp.Device, error) {
	return nil, f.err
}

func TestGatewayNeonR1Regressions(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	// 1. [HIGH] Screen rendezvous FIFO ordering: Peer 1 blasts numbered binary video frames
	//    before and concurrently while Peer 2 attaches; Peer 2 MUST receive strict 0..N-1 order.
	t.Run("ScreenRendezvousStrictFIFOOrdering", func(t *testing.T) {
		h := newTestHarness(t)
		reg, devCli := h.enrollAndRegister()
		devID := reg.Device.ID

		const iterations = 15
		const preFrames = 20
		const totalFrames = 80
		for iter := 0; iter < iterations; iter++ {
			sessID := fmt.Sprintf("scr_fifo_order_%02d", iter)
			devWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+sessID)
			if err != nil {
				t.Fatalf("iter %d open devWS: %v", iter, err)
			}

			// Send pre-rendezvous frames and then keep blasting concurrently while consumer attaches.
			preSent := make(chan struct{})
			devDone := make(chan error, 1)
			go func() {
				for seq := 0; seq < totalFrames; seq++ {
					buf := make([]byte, 1+4+256)
					buf[0] = gateway.ScreenFrameTagVideo
					binary.BigEndian.PutUint32(buf[1:5], uint32(seq))
					if wErr := devWS.WriteMessage(websocket.BinaryMessage, buf); wErr != nil {
						devDone <- wErr
						return
					}
					if seq == preFrames-1 {
						close(preSent)
					}
				}
				devDone <- nil
			}()

			<-preSent
			conWS, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+sessID)
			if err != nil {
				_ = devWS.Close()
				t.Fatalf("iter %d open conWS: %v", iter, err)
			}

			for expected := 0; expected < totalFrames; expected++ {
				_ = conWS.SetReadDeadline(time.Now().Add(5 * time.Second))
				mt, data, rErr := conWS.ReadMessage()
				if rErr != nil {
					_ = devWS.Close()
					_ = conWS.Close()
					t.Fatalf("iter %d frame %d read err: %v", iter, expected, rErr)
				}
				if mt != websocket.BinaryMessage || len(data) < 5 || data[0] != gateway.ScreenFrameTagVideo {
					_ = devWS.Close()
					_ = conWS.Close()
					t.Fatalf("iter %d frame %d bad header: mt=%d len=%d", iter, expected, mt, len(data))
				}
				gotSeq := int(binary.BigEndian.Uint32(data[1:5]))
				if gotSeq != expected {
					_ = devWS.Close()
					_ = conWS.Close()
					t.Fatalf("iter %d OUT-OF-ORDER binary screen frame: got seq %d, expected %d", iter, gotSeq, expected)
				}
			}
			if dErr := <-devDone; dErr != nil {
				t.Fatalf("iter %d device write err: %v", iter, dErr)
			}
			_ = devWS.Close()
			_ = conWS.Close()
		}
	})

	// 2A. [HIGH] wsSession.closeWith MUST NOT stall 15s on a backpressured/unreading peer.
	t.Run("BackpressuredSocketImmediateTeardown", func(t *testing.T) {
		h := newTestHarness(t)
		reg, devCli := h.enrollAndRegister()
		devID := reg.Device.ID
		sessID := "scr_stalled_peer_teardown"

		devWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+sessID)
		if err != nil {
			t.Fatalf("open devWS: %v", err)
		}
		defer devWS.Close()

		// Open consumer with a tiny TCP receive buffer and NEVER read from it, so the server's
		// writeLoop saturates the kernel TCP send buffer and blocks inside conn.WriteMessage.
		wsURL := "ws" + strings.TrimPrefix(h.srv.URL, "http") + "/api/v1/sender/devices/" + devID + "/screen/" + sessID
		dialer := websocket.Dialer{
			NetDialContext: func(dctx context.Context, network, addr string) (net.Conn, error) {
				var d net.Dialer
				c, dErr := d.DialContext(dctx, network, addr)
				if dErr != nil {
					return nil, dErr
				}
				if tc, ok := c.(*net.TCPConn); ok {
					_ = tc.SetReadBuffer(4096)
				}
				return c, nil
			},
		}
		hdr := http.Header{}
		hdr.Set("x-server-secret", "test-server-secret-1234")
		conWS, _, err := dialer.DialContext(ctx, wsURL, hdr)
		if err != nil {
			t.Fatalf("dial stalled consumer: %v", err)
		}
		defer conWS.Close()

		// Flood ~2.5 MiB (below 4 MiB backpressure close cap, well above kernel loopback TCP buffer).
		chunk := make([]byte, 256*1024)
		chunk[0] = gateway.ScreenFrameTagVideo
		for i := 0; i < 10; i++ {
			if wErr := devWS.WriteMessage(websocket.BinaryMessage, chunk); wErr != nil {
				break
			}
		}
		// Give server writeLoop a moment to enter blocked WriteMessage on the full TCP socket.
		time.Sleep(50 * time.Millisecond)

		start := time.Now()
		if _, err := h.admin.SetScopes(ctx, devID, []simp.Scope{simp.ScopeSMS}); err != nil {
			t.Fatalf("SetScopes revoking screen failed: %v", err)
		}
		elapsed := time.Since(start)
		if elapsed > 1*time.Second {
			t.Fatalf("PATCH /capabilities stalled %v behind backpressured screen socket (expected < 1s, not 15s)", elapsed)
		}
	})

	// 2B. [HIGH] Connected control WebSocket MUST receive updated {"kind":"ready","grants":[...]}
	//     frame BEFORE the close frame when admin changes grants.
	t.Run("GrantChangeFlushesReadyFrameBeforeClose", func(t *testing.T) {
		h := newTestHarness(t)
		reg, devCli := h.enrollAndRegister()
		devID := reg.Device.ID

		ctrlWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/socket")
		if err != nil {
			t.Fatalf("open ctrlWS: %v", err)
		}
		defer ctrlWS.Close()

		if err := ctrlWS.WriteJSON(map[string]any{
			"kind":         "hello",
			"capabilities": []string{"sms", "screen"},
			"health":       map[string]any{},
		}); err != nil {
			t.Fatalf("write hello: %v", err)
		}
		var initialReady map[string]any
		if err := ctrlWS.ReadJSON(&initialReady); err != nil || initialReady["kind"] != "ready" {
			t.Fatalf("initial ready failed: %#v err=%v", initialReady, err)
		}

		// Revoke everything except sms & data.
		if _, err := h.admin.SetScopes(ctx, devID, []simp.Scope{simp.ScopeSMS, simp.ScopeData}); err != nil {
			t.Fatalf("SetScopes: %v", err)
		}

		_ = ctrlWS.SetReadDeadline(time.Now().Add(2 * time.Second))
		var revokedReady map[string]any
		if err := ctrlWS.ReadJSON(&revokedReady); err != nil {
			t.Fatalf("expected updated ready frame before close on grant change, got err: %v", err)
		}
		if revokedReady["kind"] != "ready" {
			t.Fatalf("expected kind=ready, got %#v", revokedReady)
		}
		grantsRaw, ok := revokedReady["grants"].([]any)
		if !ok || len(grantsRaw) != 2 || grantsRaw[0] != "sms" || grantsRaw[1] != "data" {
			t.Fatalf("expected grants=[sms data] in pre-close ready frame, got %#v", revokedReady["grants"])
		}

		// Next read MUST see the close frame.
		_, _, closeErr := ctrlWS.ReadMessage()
		var wsClose *websocket.CloseError
		if !errors.As(closeErr, &wsClose) || wsClose.Code != websocket.CloseNormalClosure {
			t.Fatalf("expected 1000 close after ready frame, got %v", closeErr)
		}
	})

	// 4. [MEDIUM] Screen rendezvous time.AfterFunc callback MUST NOT kill a paired session
	//    or a newly created session reusing the same sessionId.
	t.Run("ScreenRendezvousTimerDoesNotKillReusedSession", func(t *testing.T) {
		h := newTestHarness(t, func(cfg *gateway.Config) {
			cfg.ScreenRendezvousTimeout = 40 * time.Millisecond
		})
		reg, devCli := h.enrollAndRegister()
		devID := reg.Device.ID
		sessID := "scr_timer_reuse_race"

		// Session 1: orphan connects and disconnects shortly before its 40ms timer fires.
		orphanWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+sessID)
		if err != nil {
			t.Fatalf("open orphanWS: %v", err)
		}
		time.Sleep(20 * time.Millisecond)
		_ = orphanWS.Close()
		time.Sleep(5 * time.Millisecond)

		// Session 2 with the same sessionId attaches and pairs right around Session 1's timer expiry.
		devWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+sessID)
		if err != nil {
			t.Fatalf("open devWS session 2: %v", err)
		}
		defer devWS.Close()
		conWS, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/screen/"+sessID)
		if err != nil {
			t.Fatalf("open conWS session 2: %v", err)
		}
		defer conWS.Close()

		// Wait well past 3x rendezvous timeout and verify frames still flow cleanly.
		time.Sleep(120 * time.Millisecond)
		frame := []byte{gateway.ScreenFrameTagVideo, 0xde, 0xad, 0xbe, 0xef}
		if err := devWS.WriteMessage(websocket.BinaryMessage, frame); err != nil {
			t.Fatalf("write after timer window: %v", err)
		}
		_ = conWS.SetReadDeadline(time.Now().Add(2 * time.Second))
		_, got, err := conWS.ReadMessage()
		if err != nil || !bytes.Equal(got, frame) {
			t.Fatalf("session 2 was killed by stale rendezvous timer: got=%x err=%v", got, err)
		}
	})

	// 5. [MEDIUM] Near-32KiB command containing '&'/'<'/'>' flows end-to-end through Client -> Gateway -> WS
	//    without HTML-escaping 6x bloat and verifies cleanly.
	t.Run("Near32KiBHTMLCharsEndToEndCommand", func(t *testing.T) {
		h := newTestHarness(t)
		reg, devCli := h.enrollAndRegister()
		devID := reg.Device.ID

		ctrlWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/socket")
		if err != nil {
			t.Fatalf("open ctrlWS: %v", err)
		}
		defer ctrlWS.Close()
		_ = ctrlWS.WriteJSON(map[string]any{"kind": "hello", "capabilities": []string{"data"}, "health": map[string]any{}})
		var ready map[string]any
		if err := ctrlWS.ReadJSON(&ready); err != nil {
			t.Fatalf("read ready: %v", err)
		}

		text30k := strings.Repeat("&", 30_000)
		rec, err := h.admin.SubmitCommand(ctx, devID, simp.CommandInput{
			Type:           "data.clipboard.set",
			Params:         map[string]any{"text": text30k},
			IdempotencyKey: "e2e-30k-ampersands",
		})
		if err != nil {
			t.Fatalf("SubmitCommand 30k '&' failed: %v", err)
		}

		_ = ctrlWS.SetReadDeadline(time.Now().Add(2 * time.Second))
		var del simp.CommandDelivery
		if err := ctrlWS.ReadJSON(&del); err != nil {
			t.Fatalf("read delivery: %v", err)
		}
		cmd, err := simp.VerifyCommandDelivery(del, simp.HashApiKey(reg.ApiKey))
		if err != nil {
			t.Fatalf("VerifyCommandDelivery: %v", err)
		}
		if cmd.ID != rec.ID || cmd.Params["text"] != text30k {
			t.Fatalf("delivered command mismatch: id=%s len=%d", cmd.ID, len(fmt.Sprint(cmd.Params["text"])))
		}
	})

	// 6. [MEDIUM] serveStreamPUT post-byte-N EOF drain MUST NOT overwrite readerAbortedCh deadline.
	t.Run("StreamPUTReaderAbortDuringEOFDrainDoesNotStall", func(t *testing.T) {
		h := newTestHarness(t, func(cfg *gateway.Config) {
			cfg.StreamRendezvousTimeout = 10 * time.Second
		})
		reg, devCli := h.enrollAndRegister()
		devID := reg.Device.ID
		streamID := "stream_r1_eof_drain_abort"

		// Open raw TCP GET with tiny recv buffer so server's GET write fails mid-stream or on close.
		hostAddr := strings.TrimPrefix(h.srv.URL, "http://")
		getConn, err := net.Dial("tcp", hostAddr)
		if err != nil {
			t.Fatalf("dial GET: %v", err)
		}
		defer getConn.Close()
		getReq := fmt.Sprintf("GET /api/v1/sender/devices/%s/streams/%s HTTP/1.1\r\nHost: %s\r\nx-server-secret: test-server-secret-1234\r\n\r\n", devID, streamID, hostAddr)
		if _, err := getConn.Write([]byte(getReq)); err != nil {
			t.Fatalf("write GET req: %v", err)
		}
		time.Sleep(40 * time.Millisecond)

		// PUT declares 64 KiB via io.Pipe; writes 32 KiB then aborts GET while PUT completes byte N
		// without closing pw (testing synchronized readDeadlineMu / readerAbortedCh handling).
		pr, pw := io.Pipe()
		declLen := int64(32 * 1024)
		putResCh := make(chan error, 1)
		putStart := time.Now()
		go func() {
			_, pErr := devCli.PutStream(ctx, "devices/"+devID+"/streams/"+streamID, pr, &declLen)
			putResCh <- pErr
		}()

		// Read only the HTTP status line on GET and abruptly reset TCP connection before consuming body.
		br := bufio.NewReader(getConn)
		_, _ = br.ReadString('\n')
		if tc, ok := getConn.(*net.TCPConn); ok {
			_ = tc.SetLinger(0)
		}
		_ = getConn.Close()

		// Now write payload without closing pw so PUT hits byte N or fails writePipe without hanging 10s.
		go func() {
			_, _ = pw.Write(bytes.Repeat([]byte("A"), 32*1024))
		}()

		select {
		case pErr := <-putResCh:
			elapsed := time.Since(putStart)
			if elapsed > 2*time.Second {
				t.Fatalf("PUT stalled %v after GET abort (expected < 2s, not 10s)", elapsed)
			}
			var ce *client.ClientError
			if pErr == nil {
				// Acceptable only if OS buffered all 32 KiB before RST; ensure it still completed fast.
				return
			}
			if errors.As(pErr, &ce) && ce.Status != http.StatusBadGateway {
				t.Fatalf("expected 502 on GET disconnect, got %v", pErr)
			}
		case <-time.After(3 * time.Second):
			_ = pw.Close()
			t.Fatal("PUT hung waiting for 10s EOF drain timeout after GET aborted")
		}
		_ = pw.Close()
	})

	// 7. [MEDIUM] Gateway HTTP 500 MUST NOT leak raw internal error strings.
	t.Run("GatewayRedactsInternal500ErrorString", func(t *testing.T) {
		stores := simp.NewMemoryStores()
		stores.Devices = failingDeviceStore{
			DeviceStore: stores.Devices,
			err:         errors.New("pgx: secret-dsn-credential-leak-999"),
		}
		gw, err := gateway.New(gateway.Config{
			Stores:       stores,
			State:        simp.NewMemoryStateStore(),
			ServerSecret: "sec-500-redact",
			Fcm: simp.FcmConfig{
				ProjectID: "simp-test",
				SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
					return simp.FcmResponseItem{Success: true, MessageID: "m1"}, nil
				},
			},
		})
		if err != nil {
			t.Fatalf("gateway.New: %v", err)
		}
		defer gw.Close()
		srv := httptest.NewServer(gw)
		defer srv.Close()

		req, _ := http.NewRequest(http.MethodGet, srv.URL+"/devices", nil)
		req.Header.Set("x-server-secret", "sec-500-redact")
		resp, err := srv.Client().Do(req)
		if err != nil {
			t.Fatalf("GET /devices: %v", err)
		}
		defer resp.Body.Close()
		bodyBytes, _ := io.ReadAll(resp.Body)
		if resp.StatusCode != http.StatusInternalServerError {
			t.Fatalf("expected 500, got %d: %s", resp.StatusCode, string(bodyBytes))
		}
		if strings.Contains(string(bodyBytes), "secret-dsn-credential-leak-999") {
			t.Fatalf("HTTP 500 leaked raw internal error: %s", string(bodyBytes))
		}
		if !strings.Contains(string(bodyBytes), "Internal server error") {
			t.Fatalf("expected generic 'Internal server error', got %s", string(bodyBytes))
		}
	})

	// 8. [LOW] Strict JSON parsing & schema conformance:
	//    - invalid raw UTF-8 bytes in HTTP & WS
	//    - trailing tokens after JSON object
	//    - additionalProperties: false on POST /enrollments, PATCH /capabilities, and WS {kind:"event"}
	t.Run("StrictJSONAndSchemaConformance", func(t *testing.T) {
		h := newTestHarness(t)
		reg, devCli := h.enrollAndRegister()
		devID := reg.Device.ID

		doRaw := func(method, path string, body []byte) int {
			req, _ := http.NewRequest(method, h.srv.URL+"/api/v1/sender"+path, bytes.NewReader(body))
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("x-server-secret", "test-server-secret-1234")
			resp, err := h.srv.Client().Do(req)
			if err != nil {
				t.Fatalf("%s %s: %v", method, path, err)
			}
			_ = resp.Body.Close()
			return resp.StatusCode
		}

		// Invalid raw UTF-8 bytes -> 400
		if st := doRaw(http.MethodPost, "/enrollments", []byte("{\"scopes\":[\"sms\"]} // \xff")); st != http.StatusBadRequest {
			t.Fatalf("expected 400 for invalid UTF-8 on POST /enrollments, got %d", st)
		}
		if st := doRaw(http.MethodPost, "/devices/"+devID+"/commands", []byte("{\"type\":\"ui.tree\",\"params\":{},\"idempotencyKey\":\"k-\xff\"}")); st != http.StatusBadRequest {
			t.Fatalf("expected 400 for invalid UTF-8 on POST /commands, got %d", st)
		}

		// Trailing non-whitespace tokens -> 400
		if st := doRaw(http.MethodPost, "/enrollments", []byte(`{"scopes":["sms"]} trailing`)); st != http.StatusBadRequest {
			t.Fatalf("expected 400 for trailing garbage on POST /enrollments, got %d", st)
		}
		if st := doRaw(http.MethodPost, "/enrollments", []byte(`{"scopes":["sms"]}{"scopes":["sms"]}`)); st != http.StatusBadRequest {
			t.Fatalf("expected 400 for second JSON object on POST /enrollments, got %d", st)
		}

		// additionalProperties: false on POST /enrollments & PATCH /devices/{id}/capabilities -> 400
		if st := doRaw(http.MethodPost, "/enrollments", []byte(`{"scopes":["sms"],"extra":true}`)); st != http.StatusBadRequest {
			t.Fatalf("expected 400 for unknown key on POST /enrollments, got %d", st)
		}
		if st := doRaw(http.MethodPatch, "/devices/"+devID+"/capabilities", []byte(`{"scopes":["sms"],"extra":true}`)); st != http.StatusBadRequest {
			t.Fatalf("expected 400 for unknown key on PATCH /capabilities, got %d", st)
		}

		// WS {kind:"event"} with unknown extra key -> 1008 Policy Violation and event NOT stored.
		ctrlWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/socket")
		if err != nil {
			t.Fatalf("open ctrlWS for event check: %v", err)
		}
		defer ctrlWS.Close()
		extraEvID := simp.NewUUID()
		if err := ctrlWS.WriteJSON(map[string]any{
			"kind":  "event",
			"id":    extraEvID,
			"type":  "signals.status",
			"data":  map[string]any{"reason": "initial"},
			"extra": "not-allowed",
		}); err != nil {
			t.Fatalf("write extra-key event: %v", err)
		}
		_ = ctrlWS.SetReadDeadline(time.Now().Add(2 * time.Second))
		_, _, evErr := ctrlWS.ReadMessage()
		var closeErr *websocket.CloseError
		if !errors.As(evErr, &closeErr) || closeErr.Code != websocket.ClosePolicyViolation {
			t.Fatalf("expected 1008 on WS event with unknown extra key, got %v", evErr)
		}
		storedEvents, err := h.admin.ListEvents(ctx, devID, 0, "")
		if err != nil {
			t.Fatalf("list events: %v", err)
		}
		for _, ev := range storedEvents {
			if ev.ID == extraEvID {
				t.Fatalf("rejected WS event with unknown extra key was unexpectedly stored")
			}
		}

		// WS text frame with raw invalid UTF-8 bytes -> 1008 Policy Violation.
		ctrlWS2, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/socket")
		if err != nil {
			t.Fatalf("open ctrlWS2 for utf8 check: %v", err)
		}
		defer ctrlWS2.Close()
		if err := ctrlWS2.WriteMessage(websocket.TextMessage, []byte("{\"kind\":\"heartbeat\",\"capabilities\":[],\"health\":{\"x\":\"\xff\"}}")); err != nil {
			t.Fatalf("write invalid utf8 WS frame: %v", err)
		}
		_ = ctrlWS2.SetReadDeadline(time.Now().Add(2 * time.Second))
		_, _, utf8Err := ctrlWS2.ReadMessage()
		if !errors.As(utf8Err, &closeErr) || closeErr.Code != websocket.ClosePolicyViolation {
			t.Fatalf("expected 1008 on invalid UTF-8 WS control frame, got %v", utf8Err)
		}
	})
}

func TestGatewayNeonR2Polish(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	h := newTestHarness(t)
	reg, devCli := h.enrollAndRegister(simp.AllScopes...)
	devID := reg.Device.ID

	sub, err := h.admin.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{"message.received"},
		DeliveryURL:   "https://example.com/wh",
		SigningSecret: "wh-sec-1",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	doAdminRaw := func(method, path, body string) int {
		t.Helper()
		req, rErr := http.NewRequestWithContext(ctx, method, h.srv.URL+"/api/v1/sender"+path, strings.NewReader(body))
		if rErr != nil {
			t.Fatalf("NewRequest: %v", rErr)
		}
		if body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		req.Header.Set("x-server-secret", "test-server-secret-1234")
		resp, dErr := h.srv.Client().Do(req)
		if dErr != nil {
			t.Fatalf("Do: %v", dErr)
		}
		defer resp.Body.Close()
		return resp.StatusCode
	}

	// 1. PATCH /webhooks/{id} MUST reject literal null and JSON arrays with 400.
	if st := doAdminRaw(http.MethodPatch, "/webhooks/"+sub.ID, "null"); st != http.StatusBadRequest {
		t.Fatalf("PATCH /webhooks/{id} null expected 400, got %d", st)
	}
	if st := doAdminRaw(http.MethodPatch, "/webhooks/"+sub.ID, "[]"); st != http.StatusBadRequest {
		t.Fatalf("PATCH /webhooks/{id} array expected 400, got %d", st)
	}

	// 2. Lone UTF-16 surrogates rejected with 400 across HTTP JSON endpoints.
	if st := doAdminRaw(http.MethodPost, "/devices", `{"fcmToken":"tok","brand":"bad\ud800"}`); st != http.StatusBadRequest {
		t.Fatalf("POST /devices lone surrogate expected 400, got %d", st)
	}
	if st := doAdminRaw(http.MethodPatch, "/webhooks/"+sub.ID, `{"deliveryUrl":"https://example.com/\udc00"}`); st != http.StatusBadRequest {
		t.Fatalf("PATCH /webhooks/{id} lone surrogate expected 400, got %d", st)
	}

	// 3. Pagination query overflow returns 400.
	for _, p := range []string{
		"/devices/" + devID + "/messages?page=99999999999999999999",
		"/devices/" + devID + "/get-received-sms?page=3000000000",
		"/webhooks/notifications?page=99999999999999999999",
	} {
		if st := doAdminRaw(http.MethodGet, p, ""); st != http.StatusBadRequest {
			t.Fatalf("GET %s expected 400, got %d", p, st)
		}
	}

	// 4. handleGrantsChanged tears down active data streams before waiting on control socket close.
	ctrlWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("open ctrlWS: %v", err)
	}
	defer ctrlWS.Close()
	if err := ctrlWS.WriteJSON(map[string]any{"kind": "hello", "capabilities": simp.AllScopes, "health": map[string]any{}}); err != nil {
		t.Fatalf("hello: %v", err)
	}
	var ready map[string]any
	if err := ctrlWS.ReadJSON(&ready); err != nil {
		t.Fatalf("read ready: %v", err)
	}

	pr, pw := io.Pipe()
	defer pw.Close()
	streamErrCh := make(chan error, 1)
	go func() {
		sz := int64(1024)
		_, pErr := devCli.PutStream(ctx, "devices/"+devID+"/streams/stream_revoke_order_001", pr, &sz)
		streamErrCh <- pErr
	}()
	// Wait briefly for PUT to register in g.streams, then revoke ScopeData.
	time.Sleep(40 * time.Millisecond)
	start := time.Now()
	if _, err := h.gw.Control.Grant(ctx, devID, []simp.Scope{simp.ScopeSMS}); err != nil {
		t.Fatalf("Grant revoke data: %v", err)
	}
	select {
	case sErr := <-streamErrCh:
		if sErr == nil || !strings.Contains(sErr.Error(), "403") {
			t.Fatalf("expected 403 stream abort on data grant revocation, got %v", sErr)
		}
		if elapsed := time.Since(start); elapsed > 200*time.Millisecond {
			t.Fatalf("stream abort took %v (should tear down immediately before 250ms control close)", elapsed)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for revoked data stream abort")
	}
}

func TestGatewayNeonR3TimestampBoundsAndPreMarshal(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	h := newTestHarness(t)
	reg, _ := h.enrollAndRegister(simp.AllScopes...)
	devID := reg.Device.ID

	sendRes, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "outbound for status timestamp checks",
		Recipients: []string{"+15550001234"},
	})
	if err != nil || len(sendRes.SmsIDs) != 1 {
		t.Fatalf("SendSMS: %+v err=%v", sendRes, err)
	}
	smsID := sendRes.SmsIDs[0]

	doRaw := func(method, path, body string, useDeviceKey bool) (int, []byte) {
		t.Helper()
		req, rErr := http.NewRequestWithContext(ctx, method, h.srv.URL+"/api/v1/sender"+path, strings.NewReader(body))
		if rErr != nil {
			t.Fatalf("NewRequest %s %s: %v", method, path, rErr)
		}
		if body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		if useDeviceKey {
			req.Header.Set("x-api-key", reg.ApiKey)
		} else {
			req.Header.Set("x-server-secret", "test-server-secret-1234")
		}
		resp, dErr := h.srv.Client().Do(req)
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
			t.Fatalf("POST /receive-sms receivedAtInMillis=%d expected 400, got %d: %s", ms, st, string(body))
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
				t.Fatalf("PATCH /sms-status %s=%d expected 400, got %d: %s", tc.field, ms, st, string(body))
			}
		}
	}

	// ISO-8601 year 0 rejected with 400.
	if st, body := doRaw(http.MethodPost, "/devices/"+devID+"/receive-sms",
		`{"sender":"+15551112222","message":"year0","receivedAt":"0000-01-01T00:00:00Z"}`, true); st != http.StatusBadRequest {
		t.Fatalf("POST /receive-sms receivedAt=0000 expected 400, got %d: %s", st, string(body))
	}

	// Unix epoch 0 remains valid.
	if st, body := doRaw(http.MethodPost, "/devices/"+devID+"/receive-sms",
		`{"sender":"+15551112222","message":"epoch0","receivedAtInMillis":0}`, true); st != http.StatusOK {
		t.Fatalf("POST /receive-sms receivedAtInMillis=0 expected 200, got %d: %s", st, string(body))
	}

	// Subsequent GET /devices/{id}/messages returns valid JSON 200 OK.
	st, msgBody := doRaw(http.MethodGet, "/devices/"+devID+"/messages", "", false)
	if st != http.StatusOK {
		t.Fatalf("GET /messages expected 200, got %d: %s", st, string(msgBody))
	}
	var parsed map[string]any
	if err := json.Unmarshal(msgBody, &parsed); err != nil {
		t.Fatalf("GET /messages returned invalid JSON: %v (%s)", err, string(msgBody))
	}

	// Pre-marshal protection in writeJSONData: if a pre-existing stored record fails JSON marshaling
	// (e.g. a corrupt out-of-range year injected directly into the store), the gateway MUST return
	// 500 Internal Server Error with valid JSON instead of 200 OK with a 0-byte or truncated body.
	corruptYear := time.Date(10000, 1, 1, 0, 0, 0, 0, time.UTC)
	corruptMsg := "corrupt-ts"
	corruptSender := "+15559990000"
	if _, err := h.stores.Sms.Create(ctx, simp.NewSms{
		DeviceID:   devID,
		Message:    &corruptMsg,
		Type:       "RECEIVED",
		Status:     "received",
		Sender:     &corruptSender,
		ReceivedAt: &corruptYear,
	}); err != nil {
		t.Fatalf("inject corrupt Sms: %v", err)
	}
	st500, body500 := doRaw(http.MethodGet, "/devices/"+devID+"/messages", "", false)
	if st500 != http.StatusInternalServerError {
		t.Fatalf("expected 500 when writeJSONData pre-marshal fails, got %d: %q", st500, string(body500))
	}
	var errJSON map[string]any
	if err := json.Unmarshal(body500, &errJSON); err != nil {
		t.Fatalf("expected valid JSON error body on pre-marshal failure, got %v: %q", err, string(body500))
	}
	if errJSON["success"] != false || errJSON["error"] != "Internal server error" {
		t.Fatalf("unexpected pre-marshal 500 error body: %#v", errJSON)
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

func TestGatewayNeonR4OnEventTransitionGateAndAtomicAdminRevoke(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	// Part A: Gateway OnEvent only fires on real SMS status transitions (even when Stores.Webhooks == nil).
	var evMu sync.Mutex
	type smsEv struct {
		event string
		smsID string
	}
	var gotEvents []smsEv

	hEv := newTestHarness(t, func(cfg *gateway.Config) {
		cfg.Stores.Webhooks = nil
		cfg.OnEvent = func(_ context.Context, event string, sms simp.Sms) error {
			evMu.Lock()
			gotEvents = append(gotEvents, smsEv{event: event, smsID: sms.ID})
			evMu.Unlock()
			return nil
		}
	})
	regEv, devEv := hEv.enrollAndRegister(simp.AllScopes...)

	send1, err := hEv.admin.SendSMS(ctx, regEv.Device.ID, simp.SendSMSInput{
		Message:    "r4-msg-1",
		Recipients: []string{"+15551110001"},
	})
	if err != nil {
		t.Fatalf("SendSMS 1: %v", err)
	}
	send2, err := hEv.admin.SendSMS(ctx, regEv.Device.ID, simp.SendSMSInput{
		Message:    "r4-msg-2",
		Recipients: []string{"+15551110002"},
	})
	if err != nil {
		t.Fatalf("SendSMS 2: %v", err)
	}
	send3, err := hEv.admin.SendSMS(ctx, regEv.Device.ID, simp.SendSMSInput{
		Message:    "r4-msg-3",
		Recipients: []string{"+15551110003"},
	})
	if err != nil {
		t.Fatalf("SendSMS 3: %v", err)
	}

	tSent := int64(1000)
	tDelivered := int64(2000)
	tFailed := int64(3000)

	// Explicit blank / whitespace-only smsBatchId must be rejected with 400 Bad Request and emit no OnEvent.
	for _, blank := range []string{"", "   "} {
		b := blank
		_, err := devEv.UpdateSMSStatus(ctx, regEv.Device.ID, simp.UpdateSMSStatusInput{
			SmsID:      send1.SmsIDs[0],
			SmsBatchID: &b,
			Status:     "sent",
		})
		var ce *client.ClientError
		if !errors.As(err, &ce) || ce.Status != http.StatusBadRequest {
			t.Fatalf("UpdateSMSStatus blank smsBatchId=%q expected 400, got %v", blank, err)
		}
	}

	// SMS 1: sent -> delivered -> duplicate delivered -> late sent -> conflicting failed
	for _, in := range []simp.UpdateSMSStatusInput{
		{SmsID: send1.SmsIDs[0], Status: "sent", SentAtInMillis: &tSent},
		{SmsID: send1.SmsIDs[0], Status: "delivered", DeliveredAtInMillis: &tDelivered},
		{SmsID: send1.SmsIDs[0], Status: "delivered", DeliveredAtInMillis: &tDelivered},
		{SmsID: send1.SmsIDs[0], Status: "sent"},
		{SmsID: send1.SmsIDs[0], Status: "failed", FailedAtInMillis: &tFailed},
	} {
		if _, err := devEv.UpdateSMSStatus(ctx, regEv.Device.ID, in); err != nil {
			t.Fatalf("UpdateSMSStatus msg1 %s: %v", in.Status, err)
		}
	}

	// SMS 2: delivered directly -> late sent WITH sentAt backfill -> duplicate delivered
	for _, in := range []simp.UpdateSMSStatusInput{
		{SmsID: send2.SmsIDs[0], Status: "delivered", DeliveredAtInMillis: &tDelivered},
		{SmsID: send2.SmsIDs[0], Status: "sent", SentAtInMillis: &tSent},
		{SmsID: send2.SmsIDs[0], Status: "delivered", DeliveredAtInMillis: &tDelivered},
	} {
		if _, err := devEv.UpdateSMSStatus(ctx, regEv.Device.ID, in); err != nil {
			t.Fatalf("UpdateSMSStatus msg2 %s: %v", in.Status, err)
		}
	}
	sms2After, err := hEv.admin.GetSMS(ctx, regEv.Device.ID, send2.SmsIDs[0])
	if err != nil || sms2After.SentAt == nil || sms2After.SentAt.UnixMilli() != tSent || sms2After.Status != "delivered" {
		t.Fatalf("expected msg2 sentAt backfilled while delivered, got %+v err=%v", sms2After, err)
	}

	// SMS 3: pending -> failed -> duplicate failed -> conflicting delivered
	for _, in := range []simp.UpdateSMSStatusInput{
		{SmsID: send3.SmsIDs[0], Status: "failed", FailedAtInMillis: &tFailed},
		{SmsID: send3.SmsIDs[0], Status: "failed", FailedAtInMillis: &tFailed},
		{SmsID: send3.SmsIDs[0], Status: "delivered", DeliveredAtInMillis: &tDelivered},
	} {
		if _, err := devEv.UpdateSMSStatus(ctx, regEv.Device.ID, in); err != nil {
			t.Fatalf("UpdateSMSStatus msg3 %s: %v", in.Status, err)
		}
	}

	evMu.Lock()
	eventsCopy := append([]smsEv(nil), gotEvents...)
	evMu.Unlock()
	wantEvents := []smsEv{
		{event: simp.WebhookEventMessageSent, smsID: send1.SmsIDs[0]},
		{event: simp.WebhookEventMessageDelivered, smsID: send1.SmsIDs[0]},
		{event: simp.WebhookEventMessageDelivered, smsID: send2.SmsIDs[0]},
		{event: simp.WebhookEventMessageFailed, smsID: send3.SmsIDs[0]},
	}
	if len(eventsCopy) != len(wantEvents) {
		t.Fatalf("unexpected gateway OnEvent calls: got %+v, want %+v", eventsCopy, wantEvents)
	}
	for i := range wantEvents {
		if eventsCopy[i] != wantEvents[i] {
			t.Fatalf("gateway OnEvent[%d]: got %+v, want %+v", i, eventsCopy[i], wantEvents[i])
		}
	}

	// Part B: Admin PATCH /devices/{id} with {"enabled": false, "brand": "UpdatedBrand"} performs
	// exactly ONE atomic DeviceStore.Update and tears down live WebSocket connections cleanly.
	var counting *countingDeviceStore
	hRev := newTestHarness(t, func(cfg *gateway.Config) {
		counting = &countingDeviceStore{DeviceStore: cfg.Stores.Devices}
		cfg.Stores.Devices = counting
	})
	regRev, devRev := hRev.enrollAndRegister(simp.AllScopes...)
	devID := regRev.Device.ID

	ctrlWS, err := devRev.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("open control WS: %v", err)
	}
	defer ctrlWS.Close()
	if err := ctrlWS.WriteJSON(map[string]any{
		"kind":         "hello",
		"capabilities": []string{"sms", "voice", "data"},
	}); err != nil {
		t.Fatalf("write hello: %v", err)
	}
	var readyInit map[string]any
	if err := ctrlWS.ReadJSON(&readyInit); err != nil || readyInit["kind"] != "ready" {
		t.Fatalf("expected initial ready frame, got %+v err=%v", readyInit, err)
	}

	// Invalid field alongside enabled:false must fail validation with 400, make 0 store updates, and keep WS alive.
	f := false
	if _, err := hRev.admin.UpdateDevice(ctx, devID, simp.UpdateDeviceInput{
		Enabled: &f,
		Brand:   simp.Some("bad\x00brand"),
	}); err == nil {
		t.Fatal("expected 400 for invalid brand with enabled:false")
	}
	if got := len(counting.snapshot()); got != 0 {
		t.Fatalf("invalid admin disable must not call DeviceStore.Update, got %d", got)
	}

	// Watch control socket close after atomic admin disable.
	wsDone := make(chan error, 1)
	go func() {
		var readyRevoke map[string]any
		if rErr := ctrlWS.ReadJSON(&readyRevoke); rErr != nil {
			wsDone <- fmt.Errorf("expected ready frame on admin revoke, got %w", rErr)
			return
		}
		if readyRevoke["kind"] != "ready" {
			wsDone <- fmt.Errorf("expected kind=ready, got %#v", readyRevoke)
			return
		}
		if grants, ok := readyRevoke["grants"].([]any); !ok || len(grants) != 0 {
			wsDone <- fmt.Errorf("expected empty grants on revoke ready frame, got %#v", readyRevoke["grants"])
			return
		}
		// Next read must observe socket closure.
		_, _, closeErr := ctrlWS.ReadMessage()
		if closeErr == nil {
			wsDone <- errors.New("expected control socket closure after ready frame")
			return
		}
		wsDone <- nil
	}()

	updatedDev, err := hRev.admin.UpdateDevice(ctx, devID, simp.UpdateDeviceInput{
		Enabled: &f,
		Brand:   simp.Some("UpdatedBrand"),
	})
	if err != nil {
		t.Fatalf("admin PATCH enabled=false + brand: %v", err)
	}
	if updatedDev.Enabled || updatedDev.Brand == nil || *updatedDev.Brand != "UpdatedBrand" {
		t.Fatalf("unexpected PATCH response: %+v", updatedDev)
	}

	select {
	case wsErr := <-wsDone:
		if wsErr != nil {
			t.Fatalf("control WS teardown check failed: %v", wsErr)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for control WS teardown after atomic admin revoke")
	}

	// Assert exactly ONE DeviceStore.Update call setting enabled=false, ClearApiKeyHash=true, brand="UpdatedBrand".
	updates := counting.snapshot()
	if len(updates) != 1 {
		t.Fatalf("expected exactly 1 DeviceStore.Update call on admin disable, got %d (%+v)", len(updates), updates)
	}
	u := updates[0]
	if u.Enabled == nil || *u.Enabled || !u.ClearApiKeyHash || !u.Brand.Set || !u.Brand.Valid || u.Brand.Value != "UpdatedBrand" {
		t.Fatalf("expected atomic DeviceUpdate{Enabled:false, ClearApiKeyHash:true, Brand:UpdatedBrand}, got %+v", u)
	}

	// Verify persisted state in store has apiKeyHash == nil, enabled == false, brand == "UpdatedBrand".
	stored, err := counting.GetByID(ctx, devID)
	if err != nil || stored == nil {
		t.Fatalf("GetByID after revoke: %+v err=%v", stored, err)
	}
	if stored.Enabled || stored.ApiKeyHash != nil || stored.Brand == nil || *stored.Brand != "UpdatedBrand" {
		t.Fatalf("unexpected persisted device after atomic admin revoke: %+v", stored)
	}

	// Re-enabling must return 409 Conflict.
	tr := true
	_, err = hRev.admin.UpdateDevice(ctx, devID, simp.UpdateDeviceInput{Enabled: &tr})
	var ce *client.ClientError
	if !errors.As(err, &ce) || ce.Status != http.StatusConflict {
		t.Fatalf("expected 409 Conflict re-enabling revoked device, got %v", err)
	}
}

func TestGatewayOpusFindingsHTTPValidationAndRouting(t *testing.T) {
	ctx := context.Background()
	h := newTestHarness(t)

	enr, err := h.admin.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := h.admin.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "opus-fcm-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	upperDevID := strings.ToUpper(devID)

	sub, err := h.admin.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{simp.WebhookEventMessageReceived},
		DeliveryURL:   "https://example.com/hook",
		SigningSecret: "opus-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}
	upperSubID := strings.ToUpper(sub.ID)

	doRaw := func(method, path, body string, useDeviceKey bool) (int, []byte) {
		t.Helper()
		var bodyReader io.Reader
		if body != "" {
			bodyReader = strings.NewReader(body)
		}
		req, err := http.NewRequestWithContext(ctx, method, h.srv.URL+path, bodyReader)
		if err != nil {
			t.Fatalf("NewRequest %s %s: %v", method, path, err)
		}
		if body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		if useDeviceKey {
			req.Header.Set("x-api-key", reg.ApiKey)
		} else {
			req.Header.Set("x-server-secret", "test-server-secret-1234")
		}
		resp, err := h.srv.Client().Do(req)
		if err != nil {
			t.Fatalf("Do %s %s: %v", method, path, err)
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		return resp.StatusCode, b
	}

	// 1. Exact-case static route segments (uppercase static segments -> 404; uppercase UUIDs -> 200).
	for _, p := range []string{
		"/DEVICES",
		"/HEALTH",
		"/STATS",
		"/WEBHOOKS",
		"/webhooks/NOTIFICATIONS",
		"/devices/" + devID + "/CAPABILITIES",
		"/devices/" + devID + "/MESSAGES",
		"/devices/" + devID + "/SOCKET",
	} {
		if code, body := doRaw(http.MethodGet, p, "", false); code != http.StatusNotFound {
			t.Fatalf("GET %s: expected 404, got %d (%s)", p, code, string(body))
		}
	}
	for _, p := range []string{
		"/devices/" + upperDevID,
		"/devices/" + upperDevID + "/capabilities",
		"/webhooks/" + upperSubID,
	} {
		if code, body := doRaw(http.MethodGet, p, "", false); code != http.StatusOK {
			t.Fatalf("GET %s: expected 200 for uppercase UUID, got %d (%s)", p, code, string(body))
		}
	}

	// 2. Malformed percent-encoding (%ZZ) falls through to 404 Not Found (not 400).
	{
		rec := httptest.NewRecorder()
		req := &http.Request{
			Method: http.MethodGet,
			URL:    &url.URL{Path: "/devices/%ZZ", RawPath: "/devices/%ZZ"},
			Header: http.Header{"X-Server-Secret": []string{"test-server-secret-1234"}},
		}
		h.gw.ServeHTTP(rec, req)
		if rec.Code != http.StatusNotFound {
			t.Fatalf("GET /devices/%%ZZ: expected 404, got %d (%s)", rec.Code, rec.Body.String())
		}
	}

	// 3. Strict pagination & type query parameter validation.
	badQueryPaths := []string{
		"/devices/" + devID + "/messages?page=0",
		"/devices/" + devID + "/messages?page=-1",
		"/devices/" + devID + "/messages?page=abc",
		"/devices/" + devID + "/messages?page=1.5",
		"/devices/" + devID + "/messages?page=1e3",
		"/devices/" + devID + "/messages?page=",
		"/devices/" + devID + "/messages?page=2147483648",
		"/devices/" + devID + "/messages?limit=0",
		"/devices/" + devID + "/messages?limit=-1",
		"/devices/" + devID + "/messages?limit=abc",
		"/devices/" + devID + "/messages?limit=1.5",
		"/devices/" + devID + "/messages?limit=1e3",
		"/devices/" + devID + "/messages?limit=",
		"/devices/" + devID + "/messages?limit=2147483648",
		"/devices/" + devID + "/messages?type=bogus",
		"/devices/" + devID + "/messages?type=",
		"/devices/" + devID + "/messages?type=SENT",
		"/devices/" + devID + "/get-received-sms?page=0",
		"/devices/" + devID + "/get-received-sms?limit=abc",
		"/devices/" + devID + "/get-received-sms?page=",
		"/webhooks/notifications?page=0",
		"/webhooks/notifications?limit=-1",
		"/webhooks/notifications?limit=1.5",
		"/webhooks/notifications?limit=",
	}
	for _, p := range badQueryPaths {
		if code, body := doRaw(http.MethodGet, p, "", false); code != http.StatusBadRequest {
			t.Fatalf("GET %s: expected 400, got %d (%s)", p, code, string(body))
		}
	}
	for _, p := range []string{
		"/devices/" + devID + "/messages?type=sent&page=1&limit=10",
		"/devices/" + devID + "/messages?type=received",
		"/devices/" + devID + "/messages?type=all",
	} {
		if code, body := doRaw(http.MethodGet, p, "", false); code != http.StatusOK {
			t.Fatalf("GET %s: expected 200, got %d (%s)", p, code, string(body))
		}
	}

	// 4. Explicit null & empty field rejections on POST/PATCH /webhooks and POST/PATCH /devices.
	badWebhookBodies := []string{
		`{"deliveryUrl":null,"signingSecret":"s","events":["message.received"]}`,
		`{"deliveryUrl":"https://example.com","signingSecret":null,"events":["message.received"]}`,
		`{"deliveryUrl":"https://example.com","signingSecret":"s","events":null}`,
		`{"deliveryUrl":"https://example.com","signingSecret":"s","events":["message.received"],"isActive":null}`,
		`{"deliveryUrl":"https://example.com","signingSecret":"s","events":["message.received",null]}`,
		`{"deliveryUrl":"   ","signingSecret":"s","events":["message.received"]}`,
		`{"deliveryUrl":"https://example.com\r\nb","signingSecret":"s","events":["message.received"]}`,
		`{"deliveryUrl":"https://example.com","signingSecret":"   ","events":["message.received"]}`,
		`{"deliveryUrl":"https://example.com","signingSecret":"s","events":[]}`,
		`{"deliveryUrl":"https://example.com","signingSecret":"s","events":[" "]}`,
	}
	for _, b := range badWebhookBodies {
		if code, resp := doRaw(http.MethodPost, "/webhooks", b, false); code != http.StatusBadRequest {
			t.Fatalf("POST /webhooks %s: expected 400, got %d (%s)", b, code, string(resp))
		}
	}
	badWebhookPatchBodies := []string{
		`{"deliveryUrl":null}`,
		`{"deliveryUrl":""}`,
		`{"deliveryUrl":"   "}`,
		`{"deliveryUrl":"https://example.com\nb"}`,
		`{"signingSecret":null}`,
		`{"signingSecret":""}`,
		`{"signingSecret":"   "}`,
		`{"events":null}`,
		`{"events":[]}`,
		`{"events":["message.received",null]}`,
		`{"events":["  "]}`,
		`{"isActive":null}`,
	}
	for _, b := range badWebhookPatchBodies {
		if code, resp := doRaw(http.MethodPatch, "/webhooks/"+sub.ID, b, false); code != http.StatusBadRequest {
			t.Fatalf("PATCH /webhooks/%s %s: expected 400, got %d (%s)", sub.ID, b, code, string(resp))
		}
	}

	// POST /devices & PATCH /devices/{id}
	if code, resp := doRaw(http.MethodPost, "/devices", `{"fcmToken":"tok-null-en","enabled":null}`, false); code != http.StatusBadRequest {
		t.Fatalf("POST /devices enabled:null expected 400, got %d (%s)", code, string(resp))
	}
	for _, b := range []string{
		`{"enabled":null}`,
		`{"fcmToken":""}`,
		`{"fcmToken":"   "}`,
	} {
		if code, resp := doRaw(http.MethodPatch, "/devices/"+devID, b, false); code != http.StatusBadRequest {
			t.Fatalf("PATCH /devices/%s %s: expected 400, got %d (%s)", devID, b, code, string(resp))
		}
	}
	// PATCH /devices/{id} {"fcmToken": null} clears fcmToken.
	if code, resp := doRaw(http.MethodPatch, "/devices/"+devID, `{"fcmToken":null}`, false); code != http.StatusOK {
		t.Fatalf("PATCH /devices/%s fcmToken:null expected 200, got %d (%s)", devID, code, string(resp))
	} else {
		var env struct {
			Data simp.Device `json:"data"`
		}
		if err := json.Unmarshal(resp, &env); err != nil {
			t.Fatalf("unmarshal PATCH response: %v", err)
		}
		if env.Data.FcmToken != nil {
			t.Fatalf("expected fcmToken cleared to nil, got %v", *env.Data.FcmToken)
		}
	}
	// Restore fcmToken so SendSMS works below.
	if code, resp := doRaw(http.MethodPatch, "/devices/"+devID, `{"fcmToken":"opus-fcm-tok-2"}`, false); code != http.StatusOK {
		t.Fatalf("PATCH /devices/%s restore fcmToken expected 200, got %d (%s)", devID, code, string(resp))
	}

	// 5. POST /devices/{id}/results with error:null succeeds; invalid error / NUL / surrogate returns 400 before commandId lookup.
	cmd, err := h.admin.SubmitCommand(ctx, devID, simp.CommandInput{
		Type: "signals.status", Params: map[string]any{}, IdempotencyKey: "opus-res-null",
	})
	if err != nil {
		t.Fatalf("SubmitCommand: %v", err)
	}
	if code, resp := doRaw(http.MethodPost, "/devices/"+devID+"/results",
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":null}`, cmd.ID), true); code != http.StatusOK {
		t.Fatalf("POST /results error:null expected 200, got %d (%s)", code, string(resp))
	}
	missingID := simp.NewUUID()
	for _, b := range []string{
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":5}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":true}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":[]}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":{}}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":"bad\u0000err"}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","result":{"a":"bad\u0000val"}}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","error":"\uD800"}`, missingID),
		fmt.Sprintf(`{"commandId":%q,"status":"succeeded","result":"\uD800"}`, missingID),
	} {
		if code, resp := doRaw(http.MethodPost, "/devices/"+devID+"/results", b, true); code != http.StatusBadRequest {
			t.Fatalf("POST /results %s: expected 400 before lookup, got %d (%s)", b, code, string(resp))
		}
	}

	// 6. SendSMS through gateway commandSmsTransport still works with strict sms.send allowedKeys.
	sendRes, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "hello opus",
		Recipients: []string{"+48123456789"},
	})
	if err != nil {
		t.Fatalf("SendSMS through gateway commandSmsTransport: %v", err)
	}
	if sendRes.Fcm.SuccessCount != 1 {
		t.Fatalf("expected SuccessCount=1, got %+v", sendRes.Fcm)
	}
}

func TestGatewayProductionReadinessExactCaseStreamFlushTLSAndVoiceHTTP(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	h := newTestHarness(t)
	reg, devClient := h.enrollAndRegister()
	devID := reg.Device.ID

	doRaw := func(method, path, body string, useDeviceKey bool) (int, []byte) {
		t.Helper()
		req, err := http.NewRequestWithContext(ctx, method, h.srv.URL+path, strings.NewReader(body))
		if err != nil {
			t.Fatalf("NewRequest: %v", err)
		}
		if body != "" {
			req.Header.Set("Content-Type", "application/json")
		}
		if useDeviceKey {
			req.Header.Set("x-api-key", reg.ApiKey)
		} else {
			req.Header.Set("x-server-secret", "test-server-secret-1234")
		}
		resp, err := h.srv.Client().Do(req)
		if err != nil {
			t.Fatalf("Do: %v", err)
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		return resp.StatusCode, b
	}

	// 1. Exact-case JSON: PATCH /devices/{id} with {"Enabled": false} MUST NOT disable or revoke the device!
	st, respBody := doRaw(http.MethodPatch, "/devices/"+devID, `{"Enabled":false,"FcmToken":null}`, false)
	if st != http.StatusOK {
		t.Fatalf("PATCH /devices/{id} {\"Enabled\":false} expected 200, got %d (%s)", st, string(respBody))
	}
	devAfter, err := h.admin.GetDevice(ctx, devID)
	if err != nil || !devAfter.Enabled || devAfter.FcmToken == nil || *devAfter.FcmToken != "phone-fcm-token" {
		t.Fatalf("miscased PATCH /devices/{id} mutated or disabled device: %+v err=%v", devAfter, err)
	}
	// Device's API key must STILL authenticate (never revoked!).
	if _, err := devClient.GetDevice(ctx, devID); err != nil {
		t.Fatalf("device API key was unexpectedly revoked by {\"Enabled\":false}: %v", err)
	}

	// 2. {"Attachments": [{"evil": 1}]} MUST NOT bypass attachment validation on send-sms or receive-sms!
	b64PNG := base64.StdEncoding.EncodeToString([]byte{0x89, 0x50, 0x4e, 0x47})
	st, _ = doRaw(http.MethodPost, "/devices/"+devID+"/send-sms",
		fmt.Sprintf(`{"recipients":["+15551234567"],"Attachments":[{"contentType":"image/png","data":%q,"evil":1}]}`, b64PNG), false)
	if st != http.StatusBadRequest {
		t.Fatalf("send-sms with miscased Attachments & blank message expected 400, got %d", st)
	}
	st, respBody = doRaw(http.MethodPost, "/devices/"+devID+"/send-sms",
		fmt.Sprintf(`{"message":"plain text","recipients":["+15551234567"],"Attachments":[{"contentType":"image/png","data":%q,"evil":1}]}`, b64PNG), false)
	if st != http.StatusOK {
		t.Fatalf("send-sms with plain text + ignored miscased Attachments expected 200, got %d (%s)", st, string(respBody))
	} else {
		var env struct {
			Data simp.SendSMSResult `json:"data"`
		}
		_ = json.Unmarshal(respBody, &env)
		storedMsg, gErr := h.admin.GetSMS(ctx, devID, env.Data.SmsIDs[0])
		if gErr != nil || len(storedMsg.Attachments) != 0 {
			t.Fatalf("miscased Attachments bypassed validation and stored attachments: %+v err=%v", storedMsg, gErr)
		}
	}
	// Lowercase "attachments" with evil field or miscased inner fields MUST return 400!
	for _, badAttBody := range []string{
		`{"message":"hi","recipients":["+15551234567"],"attachments":[{"evil":1}]}`,
		fmt.Sprintf(`{"message":"hi","recipients":["+15551234567"],"attachments":[{"contentType":"image/png","data":%q,"evil":1}]}`, b64PNG),
		fmt.Sprintf(`{"message":"hi","recipients":["+15551234567"],"attachments":[{"ContentType":"image/png","Data":%q}]}`, b64PNG),
	} {
		if code, b := doRaw(http.MethodPost, "/devices/"+devID+"/send-sms", badAttBody, false); code != http.StatusBadRequest {
			t.Fatalf("send-sms %s expected 400, got %d (%s)", badAttBody, code, string(b))
		}
	}
	if code, _ := doRaw(http.MethodPost, "/devices/"+devID+"/receive-sms",
		fmt.Sprintf(`{"sender":"+15559990000","Attachments":[{"contentType":"image/png","data":%q,"evil":1}]}`, b64PNG), true); code != http.StatusBadRequest {
		t.Fatalf("receive-sms with miscased Attachments & no message expected 400, got %d", code)
	}
	if code, _ := doRaw(http.MethodPost, "/devices/"+devID+"/receive-sms",
		`{"sender":"+15559990000","message":"hi","attachments":[{"evil":1}]}`, true); code != http.StatusBadRequest {
		t.Fatalf("receive-sms with evil attachment field expected 400, got %d", code)
	}

	// Exact-case check across remaining endpoints (POST /devices, send-bulk-sms, sms-status, POST/PATCH /webhooks).
	if code, _ := doRaw(http.MethodPost, "/devices", `{"FcmToken":"miscased-tok"}`, false); code != http.StatusBadRequest {
		t.Fatalf("POST /devices miscased FcmToken expected 400, got %d", code)
	}
	if code, _ := doRaw(http.MethodPost, "/devices/"+devID+"/send-bulk-sms",
		`{"MessageTemplate":"t","Messages":[{"message":"hi","recipients":["+15551234567"]}]}`, false); code != http.StatusBadRequest {
		t.Fatalf("POST /send-bulk-sms miscased Messages expected 400, got %d", code)
	}
	if code, _ := doRaw(http.MethodPatch, "/devices/"+devID+"/sms-status",
		fmt.Sprintf(`{"SmsId":%q,"Status":"sent"}`, simp.NewUUID()), true); code != http.StatusBadRequest {
		t.Fatalf("PATCH /sms-status miscased fields expected 400, got %d", code)
	}
	if code, _ := doRaw(http.MethodPost, "/webhooks",
		`{"Events":["message.sent"],"DeliveryUrl":"https://example.com/h","SigningSecret":"s"}`, false); code != http.StatusBadRequest {
		t.Fatalf("POST /webhooks miscased fields expected 400, got %d", code)
	}

	// 3. Empty ?webhookSubscriptionId= MUST return 400 Bad Request!
	if code, b := doRaw(http.MethodGet, "/webhooks/notifications?webhookSubscriptionId=", "", false); code != http.StatusBadRequest {
		t.Fatalf("GET /webhooks/notifications?webhookSubscriptionId= expected 400, got %d (%s)", code, string(b))
	}

	// 4. Stream GET flush error detection on <= 4 KiB payload when GET client resets TCP before consuming body!
	for trial := 0; trial < 5; trial++ {
		streamID := fmt.Sprintf("stream_flush_rst_small_%02d", trial)
		hostAddr := strings.TrimPrefix(h.srv.URL, "http://")
		getConn, dErr := net.Dial("tcp", hostAddr)
		if dErr != nil {
			t.Fatalf("dial raw GET: %v", dErr)
		}
		rawGet := fmt.Sprintf("GET /api/v1/sender/devices/%s/streams/%s HTTP/1.1\r\nHost: %s\r\nx-server-secret: test-server-secret-1234\r\n\r\n", devID, streamID, hostAddr)
		_, _ = getConn.Write([]byte(rawGet))
		time.Sleep(25 * time.Millisecond)

		pr, pw := io.Pipe()
		smallPayload := bytes.Repeat([]byte("Z"), 512) // 512B << 4 KiB net/http bufio.Writer
		putErrCh := make(chan error, 1)
		go func() {
			// Chunked PUT (no Content-Length) + small 512B payload.
			_, pErr := devClient.PutStream(ctx, "devices/"+devID+"/streams/"+streamID, pr, nil)
			putErrCh <- pErr
		}()

		br := bufio.NewReader(getConn)
		_, _ = br.ReadString('\n') // Wait until 200 OK header arrives
		if tc, ok := getConn.(*net.TCPConn); ok {
			_ = tc.SetLinger(0) // Force immediate TCP RST!
		}
		_ = getConn.Close()
		time.Sleep(15 * time.Millisecond)

		_, _ = pw.Write(smallPayload)
		_ = pw.Close()

		pErr := <-putErrCh
		var ce *client.ClientError
		if !errors.As(pErr, &ce) || ce.Status != http.StatusBadGateway {
			t.Fatalf("trial %d: expected PUT <=4KiB to fail with 502 Bad Gateway after GET RST, got %v", trial, pErr)
		}
	}

	// 5. HTTP POST /devices/{id}/events with voice.call ended tears down active raw audio session.
	ctrlWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("OpenWebSocket ctrl: %v", err)
	}
	defer ctrlWS.Close()
	_ = ctrlWS.WriteJSON(map[string]any{"kind": "hello", "capabilities": []string{"voice"}, "health": map[string]any{}})
	var ready map[string]any
	_ = ctrlWS.ReadJSON(&ready)

	_ = ctrlWS.WriteJSON(map[string]any{
		"kind": "event",
		"id":   simp.NewUUID(),
		"type": "voice.call",
		"data": map[string]any{"callId": "call-http-end-1", "state": "active", "mode": "raw"},
	})
	var evAck map[string]any
	for {
		if rErr := ctrlWS.ReadJSON(&evAck); rErr != nil {
			t.Fatalf("read waiting for event.ack: %v", rErr)
		}
		if evAck["kind"] == "event.ack" {
			break
		}
	}

	audioWS, err := h.admin.OpenWebSocket(ctx, "devices/"+devID+"/audio/call-http-end-1")
	if err != nil {
		t.Fatalf("open consumer audio WS: %v", err)
	}
	defer audioWS.Close()

	// End call over HTTP POST /devices/{id}/events instead of WS!
	var endedEv simp.DeviceEvent
	if err := devClient.Request(ctx, http.MethodPost, "devices/"+devID+"/events", nil, map[string]any{
		"id":   simp.NewUUID(),
		"type": "voice.call",
		"data": map[string]any{"callId": "call-http-end-1", "state": "ended", "mode": "raw"},
	}, &endedEv); err != nil {
		t.Fatalf("HTTP POST voice.call ended: %v", err)
	}
	_ = audioWS.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, _, aCloseErr := audioWS.ReadMessage()
	var wsClose *websocket.CloseError
	if !errors.As(aCloseErr, &wsClose) || wsClose.Code != websocket.CloseNormalClosure {
		t.Fatalf("expected audio WS to close with 1000 when voice.call ended over HTTP, got %v", aCloseErr)
	}

	// 6. Full Gateway + Client over httptest.NewTLSServer (wss:// OpenWebSocket and ScreenConnect)!
	tlsSrv := httptest.NewTLSServer(h.gw)
	defer tlsSrv.Close()

	tlsAdmin, err := client.New(client.Options{
		URL:        tlsSrv.URL + "/api/v1/sender/",
		Secret:     "test-server-secret-1234",
		HTTPClient: tlsSrv.Client(),
	})
	if err != nil {
		t.Fatalf("tlsAdmin New: %v", err)
	}
	tlsEnr, err := tlsAdmin.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("tlsAdmin Enroll: %v", err)
	}
	tlsReg, err := tlsAdmin.RegisterDeviceWithToken(ctx, tlsEnr.Token, simp.RegisterDeviceInput{FcmToken: "tls-fcm"})
	if err != nil {
		t.Fatalf("tlsAdmin RegisterDeviceWithToken: %v", err)
	}
	tlsDev, err := client.New(client.Options{
		URL:          tlsSrv.URL + "/gateway/",
		DeviceAPIKey: tlsReg.ApiKey,
		HTTPClient:   tlsSrv.Client(),
	})
	if err != nil {
		t.Fatalf("tlsDev New: %v", err)
	}

	tlsCtrlWS, err := tlsDev.OpenWebSocket(ctx, "devices/"+tlsReg.Device.ID+"/socket")
	if err != nil {
		t.Fatalf("tlsDev OpenWebSocket failed: %v", err)
	}
	defer tlsCtrlWS.Close()
	if err := tlsCtrlWS.WriteJSON(map[string]any{"kind": "hello", "capabilities": []string{"screen"}, "health": map[string]any{}}); err != nil {
		t.Fatalf("tlsCtrlWS WriteJSON: %v", err)
	}
	var tlsReady map[string]any
	if err := tlsCtrlWS.ReadJSON(&tlsReady); err != nil || tlsReady["kind"] != "ready" {
		t.Fatalf("tlsCtrlWS ReadJSON ready failed: %+v err=%v", tlsReady, err)
	}

	tlsSessID := "scr_tls_full_gw_1"
	tlsSC, err := tlsAdmin.ScreenConnect(ctx, tlsReg.Device.ID, tlsSessID, screen.ClientOptions{})
	if err != nil {
		t.Fatalf("tlsAdmin ScreenConnect failed: %v", err)
	}
	defer tlsSC.Close(websocket.CloseNormalClosure, "done")

	tlsDevScreenWS, err := tlsDev.OpenWebSocket(ctx, "devices/"+tlsReg.Device.ID+"/screen/"+tlsSessID)
	if err != nil {
		t.Fatalf("tlsDev screen OpenWebSocket failed: %v", err)
	}
	defer tlsDevScreenWS.Close()

	vHdr, _ := screen.EncodeVideoHeader(screen.VideoMetadata{DeviceName: "TLSGwPhone", Codec: "h264", Width: 720, Height: 1280})
	vFrame, _ := screen.EncodeVideoFrame(vHdr)
	if err := tlsDevScreenWS.WriteMessage(websocket.BinaryMessage, vFrame); err != nil {
		t.Fatalf("tlsDevScreenWS WriteMessage: %v", err)
	}
	gotMeta, _, err := tlsSC.WaitVideo(ctx)
	if err != nil || gotMeta.DeviceName != "TLSGwPhone" {
		t.Fatalf("tlsSC WaitVideo failed: %+v err=%v", gotMeta, err)
	}
}

type throttledConn struct {
	net.Conn
	delayNs *atomic.Int64
}

func (c *throttledConn) Write(p []byte) (int, error) {
	if d := c.delayNs.Load(); d > 0 {
		time.Sleep(time.Duration(d))
	}
	return c.Conn.Write(p)
}

type throttledListener struct {
	net.Listener
	delayNs *atomic.Int64
}

func (l *throttledListener) Accept() (net.Conn, error) {
	conn, err := l.Listener.Accept()
	if err != nil {
		return nil, err
	}
	return &throttledConn{Conn: conn, delayNs: l.delayNs}, nil
}

func TestBulk500SendSMSLiveSocketAndPriorityControlFrames(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()
	var wakes atomic.Int32
	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "bulk-500-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "simp-bulk-500",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				wakes.Add(1)
				return simp.FcmResponseItem{Success: true, MessageID: "wake-1"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		_ = gw.Close()
		t.Fatalf("net.Listen: %v", err)
	}
	var writeDelayNs atomic.Int64
	srv := httptest.NewUnstartedServer(gw)
	srv.Listener = &throttledListener{Listener: ln, delayNs: &writeDelayNs}
	srv.Start()
	defer func() {
		writeDelayNs.Store(0)
		_ = gw.Close()
		srv.Close()
	}()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL + "/api/v1/sender/",
		Secret:     "bulk-500-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "tok-bulk-500"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	keyHash := simp.HashApiKey(reg.ApiKey)

	devCli, err := client.New(client.Options{
		URL:          srv.URL + "/gateway/",
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("dev client.New: %v", err)
	}

	ctrlWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("OpenWebSocket: %v", err)
	}
	defer ctrlWS.Close()

	if err := ctrlWS.WriteJSON(map[string]any{
		"kind":         "hello",
		"capabilities": []string{"sms", "signals"},
		"health":       map[string]any{},
	}); err != nil {
		t.Fatalf("write hello: %v", err)
	}
	var initReady map[string]any
	if err := ctrlWS.ReadJSON(&initReady); err != nil || initReady["kind"] != "ready" {
		t.Fatalf("read initial ready: %+v err=%v", initReady, err)
	}

	// 1. 500-recipient SendSMS delivers STRICTLY 500 {kind:"command"} frames (never O(N^2) = 125,250) and 0 FCM wakes.
	const totalRecipients = 500
	recipients := make([]string, totalRecipients)
	for i := 0; i < totalRecipients; i++ {
		recipients[i] = fmt.Sprintf("+1555100%04d", i)
	}

	sendRes, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "bulk-500-live-ws-check",
		Recipients: recipients,
	})
	if err != nil || len(sendRes.SmsIDs) != totalRecipients {
		t.Fatalf("SendSMS 500 failed: res=%+v err=%v", sendRes, err)
	}
	if wakes.Load() != 0 {
		t.Fatalf("expected 0 FCM wakes when live control WS delivered batch, got %d", wakes.Load())
	}

	seenSmsIDs := make(map[string]string, totalRecipients) // smsID -> commandID
	for i := 0; i < totalRecipients; i++ {
		_ = ctrlWS.SetReadDeadline(time.Now().Add(5 * time.Second))
		var del simp.CommandDelivery
		if rErr := ctrlWS.ReadJSON(&del); rErr != nil {
			t.Fatalf("read command frame %d/%d failed: %v", i, totalRecipients, rErr)
		}
		cmd, vErr := simp.VerifyCommandDelivery(del, keyHash)
		if vErr != nil {
			t.Fatalf("VerifyCommandDelivery %d failed: %v", i, vErr)
		}
		if cmd.Type != "sms.send" {
			t.Fatalf("unexpected command type %q", cmd.Type)
		}
		sid, _ := cmd.Params["smsId"].(string)
		if _, dup := seenSmsIDs[sid]; dup {
			t.Fatalf("frame %d duplicated smsId %s (O(N^2) re-delivery regression!)", i, sid)
		}
		seenSmsIDs[sid] = cmd.ID
	}
	if len(seenSmsIDs) != totalRecipients {
		t.Fatalf("unique sms.send frames = %d, want %d", len(seenSmsIDs), totalRecipients)
	}

	// Complete all 500 commands over REST first, then send a heartbeat and verify the VERY NEXT frame on ctrlWS
	// is {kind:"ready"} — proving with zero socket poisoning that strictly 500 command frames (not 501..125,250) were queued!
	for _, cmdID := range seenSmsIDs {
		if _, cErr := gw.Control.Complete(ctx, devID, simp.ResultInput{
			CommandID: cmdID,
			Status:    "succeeded",
		}); cErr != nil {
			t.Fatalf("Complete %s: %v", cmdID, cErr)
		}
	}
	if err := ctrlWS.WriteJSON(map[string]any{
		"kind":   "heartbeat",
		"health": map[string]any{},
	}); err != nil {
		t.Fatalf("write post-500 verification heartbeat: %v", err)
	}
	_ = ctrlWS.SetReadDeadline(time.Now().Add(5 * time.Second))
	var post500Frame map[string]any
	if err := ctrlWS.ReadJSON(&post500Frame); err != nil {
		t.Fatalf("read post-500 verification ready: %v", err)
	}
	if post500Frame["kind"] != "ready" {
		t.Fatalf("expected frame #501 to be heartbeat ready (0 duplicate commands), got kind=%v (%+v)", post500Frame["kind"], post500Frame)
	}
	_ = ctrlWS.SetReadDeadline(time.Time{})

	// 2. Priority enqueue check: throttle outbound socket writes to 2ms/frame, queue 500 new commands,
	//    then send {kind:"event"} + {kind:"heartbeat"} while ~480+ command frames are still buffered in wsSession.queue.
	//    Both {kind:"event.ack"} and {kind:"ready"} MUST jump ahead in FIFO priority order promptly!
	writeDelayNs.Store(int64(2 * time.Millisecond))
	sendRes2, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "bulk-500-priority-queue-check",
		Recipients: recipients,
	})
	if err != nil || len(sendRes2.SmsIDs) != totalRecipients {
		t.Fatalf("SendSMS 500 phase 2 failed: %v", err)
	}

	evID := simp.NewUUID()
	hbSentAt := time.Now()
	if err := ctrlWS.WriteJSON(map[string]any{
		"kind": "event",
		"id":   evID,
		"type": "signals.status",
		"data": map[string]any{
			"collectedAt": time.Now().UnixMilli(),
			"reason":      "periodic",
			"battery":     map[string]any{"level": 88},
			"network":     map[string]any{"connected": true},
			"sims":        []any{},
		},
	}); err != nil {
		t.Fatalf("write event: %v", err)
	}
	if err := ctrlWS.WriteJSON(map[string]any{
		"kind":   "heartbeat",
		"health": map[string]any{"sms": map[string]any{"status": "ready"}},
	}); err != nil {
		t.Fatalf("write heartbeat: %v", err)
	}

	eventAckIndex := -1
	readyIndex := -1
	var readyLatency time.Duration
	framesRead := 0
	for framesRead < totalRecipients*2+10 && (eventAckIndex < 0 || readyIndex < 0) {
		_ = ctrlWS.SetReadDeadline(time.Now().Add(5 * time.Second))
		var frame map[string]any
		if rErr := ctrlWS.ReadJSON(&frame); rErr != nil {
			t.Fatalf("read frame %d waiting for priority acks: %v", framesRead, rErr)
		}
		switch frame["kind"] {
		case "event.ack":
			if eventAckIndex < 0 {
				eventAckIndex = framesRead
			}
		case "ready":
			if readyIndex < 0 {
				readyIndex = framesRead
				readyLatency = time.Since(hbSentAt)
				// Lift artificial write throttle once priority frames are observed.
				writeDelayNs.Store(0)
			}
		}
		framesRead++
	}
	writeDelayNs.Store(0)

	if eventAckIndex < 0 || readyIndex < 0 {
		t.Fatalf("did not receive priority frames: eventAckIndex=%d readyIndex=%d", eventAckIndex, readyIndex)
	}
	if eventAckIndex >= readyIndex {
		t.Fatalf("priority frames lost FIFO ordering: event.ack arrived at %d, ready at %d", eventAckIndex, readyIndex)
	}
	// Without priority insertion, ready would sit behind all 500 queued command frames (index >= 500, > 1s under 2ms/frame).
	if readyIndex >= 200 {
		t.Fatalf("heartbeat ready did not jump ahead of bulk commands: arrived at frame index %d (want << 500)", readyIndex)
	}
	if readyLatency > 500*time.Millisecond {
		t.Fatalf("heartbeat ready took %v (expected prompt priority delivery)", readyLatency)
	}
}

func TestOfflineBulk100SendSMSSingleCoalescedFcmWake(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	var fcmWakes atomic.Int32
	var fcmDelayNs atomic.Int64
	fcmDelayNs.Store(int64(50 * time.Millisecond))
	h := newTestHarness(t, func(cfg *gateway.Config) {
		cfg.Fcm.SendFunc = func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
			time.Sleep(time.Duration(fcmDelayNs.Load()))
			fcmWakes.Add(1)
			return simp.FcmResponseItem{Success: true, MessageID: "coalesced-wake"}, nil
		}
	})
	reg, _ := h.enrollAndRegister()
	devID := reg.Device.ID

	// 1. 100-recipient SendSMS on an offline phone with 50ms FCM delay MUST send 1 FCM wake (< 1s), not 100!
	recipients := make([]string, 100)
	for i := 0; i < 100; i++ {
		recipients[i] = fmt.Sprintf("+1555200%04d", i)
	}
	start := time.Now()
	res, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "offline-100-wake-coalesce",
		Recipients: recipients,
	})
	elapsed := time.Since(start)
	if err != nil || len(res.SmsIDs) != 100 {
		t.Fatalf("SendSMS 100 failed: res=%+v err=%v", res, err)
	}
	if got := fcmWakes.Load(); got != 1 {
		t.Fatalf("expected strictly 1 FCM wake for 100-recipient SendSMS, got %d", got)
	}
	if elapsed >= time.Second {
		t.Fatalf("100-recipient offline SendSMS took %v, expected < 1s", elapsed)
	}

	// 2. 10 concurrent SubmitCommand calls overlapping an active FCM wake coalesce to <= 2 wakes (1 active + 1 trailing).
	fcmWakes.Store(0)
	fcmDelayNs.Store(int64(150 * time.Millisecond))
	var wg sync.WaitGroup
	gun := make(chan struct{})
	for i := 0; i < 10; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			<-gun
			_, sErr := h.admin.SubmitCommand(ctx, devID, simp.CommandInput{
				Type:           "signals.status",
				Params:         map[string]any{},
				IdempotencyKey: fmt.Sprintf("coalesce-concurrent-%d", idx),
			})
			if sErr != nil {
				t.Errorf("SubmitCommand %d: %v", idx, sErr)
			}
		}(i)
	}
	close(gun)
	wg.Wait()

	if got := fcmWakes.Load(); got < 1 || got > 2 {
		t.Fatalf("expected 1..2 coalesced FCM wakes across 10 concurrent commands, got %d", got)
	}
}

type dynamicDelayedStateStore struct {
	simp.StateStore
	active *atomic.Bool
	delay  time.Duration
}

func (d *dynamicDelayedStateStore) Transact(ctx context.Context, key string, mutate func(state map[string]any) error) error {
	if d.active.Load() && strings.HasPrefix(key, "device:") {
		select {
		case <-time.After(d.delay):
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	return d.StateStore.Transact(ctx, key, mutate)
}

func TestSendSMSClientDisconnectDoesNotStrandOrphanedPendingRows(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	stores := simp.NewMemoryStores()
	baseState := simp.NewMemoryStateStore()
	var delayActive atomic.Bool
	dynamicState := &dynamicDelayedStateStore{
		StateStore: baseState,
		active:     &delayActive,
		delay:      80 * time.Millisecond,
	}

	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        dynamicState,
		ServerSecret: "disconnect-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "simp-disconnect",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "wake-disc"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	defer gw.Close()

	sendEntered := make(chan struct{})
	sendFinished := make(chan struct{})
	var enterOnce, finishOnce sync.Once
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		isSendSMS := strings.HasSuffix(r.URL.Path, "/send-sms")
		if isSendSMS {
			enterOnce.Do(func() { close(sendEntered) })
			defer finishOnce.Do(func() { close(sendFinished) })
		}
		gw.ServeHTTP(w, r)
	}))
	defer srv.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL + "/api/v1/sender/",
		Secret:     "disconnect-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "tok-disc"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID

	// Enable 5ms per-command store delay (60 * 5ms = ~300ms server work) and cut off HTTP client 20ms after server enters /send-sms!
	delayActive.Store(true)
	const count = 60
	recipients := make([]string, count)
	for i := 0; i < count; i++ {
		recipients[i] = fmt.Sprintf("+1555300%04d", i)
	}
	bodyBytes, _ := json.Marshal(map[string]any{
		"message":    "60-recipient-disconnect-test",
		"recipients": recipients,
	})

	shortCtx, cancelShort := context.WithCancel(ctx)
	defer cancelShort()
	go func() {
		select {
		case <-sendEntered:
			time.Sleep(20 * time.Millisecond)
			cancelShort()
		case <-ctx.Done():
		}
	}()
	req, err := http.NewRequestWithContext(shortCtx, http.MethodPost, srv.URL+"/api/v1/sender/devices/"+devID+"/send-sms", bytes.NewReader(bodyBytes))
	if err != nil {
		t.Fatalf("NewRequest: %v", err)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("x-server-secret", "disconnect-secret")

	_, doErr := srv.Client().Do(req)
	if doErr == nil {
		t.Fatal("expected HTTP client canceled mid-request to disconnect before 300ms 60-command SendSMS finished")
	}

	// Wait for the server handler to finish its uncanceled workCtx completion.
	select {
	case <-sendFinished:
	case <-ctx.Done():
		t.Fatal("timed out waiting for server /send-sms handler to finish")
	}
	delayActive.Store(false)

	msgs, err := stores.Sms.ListByDevice(ctx, devID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 200})
	if err != nil {
		t.Fatalf("ListByDevice: %v", err)
	}
	if len(msgs.Data) != count {
		t.Fatalf("expected %d persisted SMS rows, got %d", count, len(msgs.Data))
	}

	pendingDeliveries, err := gw.Control.Pending(ctx, devID)
	if err != nil {
		t.Fatalf("Control.Pending: %v", err)
	}
	if len(pendingDeliveries) != count {
		t.Fatalf("expected %d queued sms.send commands (zero orphaned pending rows), got %d", count, len(pendingDeliveries))
	}

	cmdSmsIDs := make(map[string]bool, count)
	keyHash := simp.HashApiKey(reg.ApiKey)
	for _, del := range pendingDeliveries {
		cmd, vErr := simp.VerifyCommandDelivery(del, keyHash)
		if vErr != nil {
			t.Fatalf("VerifyCommandDelivery: %v", vErr)
		}
		sid, _ := cmd.Params["smsId"].(string)
		cmdSmsIDs[sid] = true
	}
	for _, row := range msgs.Data {
		if row.Status != "pending" {
			t.Fatalf("unexpected row %s status=%s", row.ID, row.Status)
		}
		if !cmdSmsIDs[row.ID] {
			t.Fatalf("orphaned pending SMS row %s has NO matching queued command!", row.ID)
		}
	}
	devAfter, err := stores.Devices.GetByID(ctx, devID)
	if err != nil || devAfter.SentSmsCount != count {
		t.Fatalf("expected SentSmsCount=%d after server SendSMS completion, got %+v err=%v", count, devAfter, err)
	}
}

type partialFailRaceStateStore struct {
	simp.StateStore
	mu          sync.Mutex
	activeTrial bool
	onEndBatch  func(succeededSmsIDs []string)
}

func (s *partialFailRaceStateStore) beginTrial(onEndBatch func(succeededSmsIDs []string)) {
	s.mu.Lock()
	s.activeTrial = true
	s.onEndBatch = onEndBatch
	s.mu.Unlock()
}

func (s *partialFailRaceStateStore) Transact(ctx context.Context, key string, mutate func(state map[string]any) error) error {
	if strings.HasPrefix(key, "device:") {
		s.mu.Lock()
		active := s.activeTrial
		var cb func([]string)
		if active {
			s.activeTrial = false
			cb = s.onEndBatch
			s.onEndBatch = nil
		}
		s.mu.Unlock()
		if active {
			devID := strings.TrimPrefix(key, "device:")
			var ids []string
			err := s.StateStore.Transact(ctx, key, func(raw map[string]any) error {
				// 4-recipient SendSMS via single-tx SubmitBatch: pad pending queue to 498 slots so
				// items 1 & 2 succeed (reaching 500) and items 3 & 4 fail with 429 Device queue is full,
				// then fire concurrent HTTP PATCH /sms-status on items 1 & 2 right as compensation runs!
				var existingCmds []any
				if cur, ok := raw["commands"].([]any); ok {
					existingCmds = append([]any(nil), cur...)
				}
				existingPending := 0
				priorIDs := make(map[string]bool, len(existingCmds))
				for _, item := range existingCmds {
					if m, ok := item.(map[string]any); ok {
						if idStr, _ := m["id"].(string); idStr != "" {
							priorIDs[idStr] = true
						}
						if st, _ := m["status"].(string); st == "pending" {
							existingPending++
						}
					}
				}
				padNeeded := max(0, 498-existingPending)
				padded := make([]any, 0, len(existingCmds)+padNeeded)
				padded = append(padded, existingCmds...)
				nowMs := time.Now().UnixMilli()
				expMs := nowMs + 120000
				padIDs := make(map[string]bool, padNeeded)
				for i := 0; i < padNeeded; i++ {
					pid := fmt.Sprintf("00000000-0000-4000-8000-%012d", i)
					padIDs[pid] = true
					padded = append(padded, map[string]any{
						"version":        json.Number("1"),
						"id":             pid,
						"deviceId":       devID,
						"type":           "signals.status",
						"scope":          "signals",
						"params":         map[string]any{},
						"idempotencyKey": fmt.Sprintf("__pad_%d__", i),
						"createdAt":      json.Number(strconv.FormatInt(nowMs, 10)),
						"expiresAt":      json.Number(strconv.FormatInt(expMs, 10)),
						"status":         "pending",
					})
				}
				raw["commands"] = padded

				if err := mutate(raw); err != nil {
					return err
				}

				ids = nil
				if cmds, ok := raw["commands"].([]any); ok {
					cleaned := make([]any, 0, len(cmds))
					for _, item := range cmds {
						m, mOk := item.(map[string]any)
						if !mOk {
							continue
						}
						idStr, _ := m["id"].(string)
						if padIDs[idStr] {
							continue
						}
						cleaned = append(cleaned, item)
						if !priorIDs[idStr] {
							if p, pOk := m["params"].(map[string]any); pOk {
								if sid, sOk := p["smsId"].(string); sOk && sid != "" {
									ids = append(ids, sid)
								}
							}
						}
					}
					raw["commands"] = cleaned
				}
				return nil
			})
			if err == nil && cb != nil {
				cb(ids)
			}
			return err
		}
	}
	return s.StateStore.Transact(ctx, key, mutate)
}

func openIsolatedGatewayPostgresSchemaPool(t *testing.T, schemaName string) *pgxpool.Pool {
	t.Helper()
	dbURL := os.Getenv("SIMP_TEST_DATABASE_URL")
	if dbURL == "" {
		t.Skip("SIMP_TEST_DATABASE_URL is not set; skipping live PostgreSQL gateway test")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	adminPool, err := pgxpool.New(ctx, dbURL)
	if err != nil {
		t.Fatalf("pgxpool.New admin: %v", err)
	}
	rawDDL, err := os.ReadFile(filepath.Join("..", "schema.sql"))
	if err != nil {
		adminPool.Close()
		t.Fatalf("ReadFile ../schema.sql: %v", err)
	}
	if _, err := adminPool.Exec(ctx, `DROP SCHEMA IF EXISTS `+schemaName+` CASCADE; CREATE SCHEMA `+schemaName); err != nil {
		adminPool.Close()
		t.Fatalf("CREATE SCHEMA %s: %v", schemaName, err)
	}
	adminPool.Close()

	cfg, err := pgxpool.ParseConfig(dbURL)
	if err != nil {
		t.Fatalf("pgxpool.ParseConfig: %v", err)
	}
	if cfg.ConnConfig.RuntimeParams == nil {
		cfg.ConnConfig.RuntimeParams = make(map[string]string)
	}
	cfg.ConnConfig.RuntimeParams["search_path"] = schemaName + ",public"

	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		t.Fatalf("pgxpool.NewWithConfig: %v", err)
	}
	cleanDDL := strings.ReplaceAll(string(rawDDL), `create extension if not exists "pgcrypto";`, "")
	if _, err := pool.Exec(ctx, cleanDDL); err != nil {
		pool.Close()
		t.Fatalf("apply schema.sql to %s: %v", schemaName, err)
	}
	t.Cleanup(func() {
		cctx, ccancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer ccancel()
		_, _ = pool.Exec(cctx, `DROP SCHEMA IF EXISTS `+schemaName+` CASCADE`)
		pool.Close()
	})
	return pool
}

func openIsolatedGatewayPostgresPool(t *testing.T) *pgxpool.Pool {
	t.Helper()
	return openIsolatedGatewayPostgresSchemaPool(t, "simp_gw_partial_race_test")
}

func TestPostgresConcurrentPartialTransportFailureAndPatchSMSStatus100Trials(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()

	pool := openIsolatedGatewayPostgresPool(t)
	stores := postgres.NewStores(pool)
	raceState := &partialFailRaceStateStore{
		StateStore: postgres.NewStateStore(pool),
	}

	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        raceState,
		ServerSecret: "pg-partial-race-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "pg-partial-race",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "pg-partial-wake"}, nil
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
		URL:        srv.URL + "/api/v1/sender/",
		Secret:     "pg-partial-race-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-partial-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	devCli, err := client.New(client.Options{
		URL:          srv.URL + "/gateway/",
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("dev client.New: %v", err)
	}

	const trials = 100
	delivMs := time.Now().UnixMilli()
	for trial := 0; trial < trials; trial++ {
		var patchWG sync.WaitGroup
		raceState.beginTrial(func(succeededSmsIDs []string) {
			for _, sid := range succeededSmsIDs {
				patchWG.Add(1)
				go func(smsID string) {
					defer patchWG.Done()
					if _, uErr := devCli.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
						SmsID:               smsID,
						Status:              "delivered",
						DeliveredAtInMillis: &delivMs,
					}); uErr != nil {
						t.Errorf("trial %d PATCH /sms-status %s failed: %v", trial, smsID, uErr)
					}
				}(sid)
			}
		})

		res, sErr := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
			Message: fmt.Sprintf("pg-partial-race-%d", trial),
			Recipients: []string{
				fmt.Sprintf("+1555400%04d", trial*4+0),
				fmt.Sprintf("+1555400%04d", trial*4+1),
				fmt.Sprintf("+1555400%04d", trial*4+2),
				fmt.Sprintf("+1555400%04d", trial*4+3),
			},
		})
		patchWG.Wait()

		if sErr != nil {
			t.Fatalf("trial %d SendSMS failed: %v", trial, sErr)
		}
		if res.Fcm.SuccessCount != 2 || res.Fcm.FailureCount != 2 {
			t.Fatalf("trial %d unexpected FcmSendResponse: %+v", trial, res.Fcm)
		}

		batchView, bErr := adminCli.GetSmsBatch(ctx, devID, res.SmsBatchID)
		if bErr != nil {
			t.Fatalf("trial %d GetSmsBatch failed: %v", trial, bErr)
		}
		if batchView.Batch.Status != "completed" ||
			batchView.Batch.SuccessCount != 2 ||
			batchView.Batch.FailureCount != 2 ||
			batchView.Batch.CompletedAt == nil {
			t.Fatalf("trial %d batch rollup race mismatch: status=%q success=%d failure=%d completedAt=%v",
				trial, batchView.Batch.Status, batchView.Batch.SuccessCount, batchView.Batch.FailureCount, batchView.Batch.CompletedAt)
		}

		// Clear the 2 pending control commands so the 500-command queue never fills across 100 trials.
		pending, pErr := gw.Control.Pending(ctx, devID)
		if pErr != nil {
			t.Fatalf("trial %d Pending: %v", trial, pErr)
		}
		keyHash := simp.HashApiKey(reg.ApiKey)
		for _, del := range pending {
			cmd, vErr := simp.VerifyCommandDelivery(del, keyHash)
			if vErr != nil {
				t.Fatalf("trial %d VerifyCommandDelivery: %v", trial, vErr)
			}
			_, _ = gw.Control.Complete(ctx, devID, simp.ResultInput{
				CommandID: cmd.ID,
				Status:    "succeeded",
			})
		}
	}
}

func TestExpiredSmsAndMmsReconciliationOnReadsAndSweep(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	h := newTestHarness(t)
	var fakeNow atomic.Int64
	fakeNow.Store(time.Now().UnixMilli())
	h.gw.Control.Now = func() int64 { return fakeNow.Load() }

	reg, devClient := h.enrollAndRegister()
	devID := reg.Device.ID

	sub, err := h.admin.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{simp.WebhookEventMessageFailed},
		DeliveryURL:   "https://example.com/expired-sms-hook",
		SigningSecret: "expired-sms-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	// 1. Reconcile via GET /devices/{id}/commands (device polling pending commands).
	res1, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "expire on GET /commands",
		Recipients: []string{"+15551110001"},
	})
	if err != nil {
		t.Fatalf("SendSMS 1: %v", err)
	}
	fakeNow.Add(86_400_000 + 1000)

	var pending []simp.CommandDelivery
	if err := devClient.Request(ctx, http.MethodGet, "devices/"+devID+"/commands", nil, nil, &pending); err != nil {
		t.Fatalf("GET /commands: %v", err)
	}
	if len(pending) != 0 {
		t.Fatalf("expected 0 pending commands after expiry, got %d", len(pending))
	}
	sms1, err := h.stores.Sms.GetByID(ctx, res1.SmsIDs[0])
	if err != nil || sms1 == nil || sms1.Status != "failed" || sms1.ErrorCode == nil || *sms1.ErrorCode != "COMMAND_EXPIRED" {
		t.Fatalf("expected GET /commands to reconcile expired SMS to failed COMMAND_EXPIRED, got %+v err=%v", sms1, err)
	}
	batch1, err := h.stores.Sms.GetBatchByID(ctx, res1.SmsBatchID)
	if err != nil || batch1 == nil || batch1.Status != "failed" || batch1.FailureCount != 1 {
		t.Fatalf("expected SmsBatch 1 rolled up to failed, got %+v err=%v", batch1, err)
	}

	// 2. Reconcile via background 5s sweepLoop without any HTTP GET read!
	res2, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "expire on background sweepLoop",
		Recipients: []string{"+15551110002"},
	})
	if err != nil {
		t.Fatalf("SendSMS 2: %v", err)
	}
	fakeNow.Add(86_400_000 + 1000)

	sweepDeadline := time.Now().Add(7 * time.Second)
	for {
		sms2, gErr := h.stores.Sms.GetByID(ctx, res2.SmsIDs[0])
		if gErr != nil {
			t.Fatalf("Sms.GetByID 2: %v", gErr)
		}
		if sms2 != nil && sms2.Status == "failed" {
			if sms2.ErrorCode == nil || *sms2.ErrorCode != "COMMAND_EXPIRED" {
				t.Fatalf("unexpected errorCode from sweepLoop: %+v", sms2)
			}
			break
		}
		if time.Now().After(sweepDeadline) {
			t.Fatalf("timed out waiting for 5s sweepLoop to reconcile expired sms.send (last=%+v)", sms2)
		}
		time.Sleep(100 * time.Millisecond)
	}

	notifs, err := h.admin.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageFailed,
		Page:                  1,
		Limit:                 10,
	})
	if err != nil || notifs.Meta.Total != 2 {
		t.Fatalf("expected exactly 2 message.failed notifications (1 from GET /commands, 1 from sweepLoop), got %+v err=%v", notifs, err)
	}
}

func TestControlSocketCommandPushGatedUntilHelloReady(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	h := newTestHarness(t)
	reg, devClient := h.enrollAndRegister(simp.ScopeSMS, simp.ScopeSignals)
	devID := reg.Device.ID
	keyHash := simp.HashApiKey(reg.ApiKey)

	// 1. Open control WebSocket WITHOUT sending hello: SendSMS MUST push 0 frames (and trigger FCM wake).
	preWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("open pre-hello control WS: %v", err)
	}
	h.wakes.Store(0)
	send1, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "gated-before-hello-1",
		Recipients: []string{"+15557000001"},
	})
	if err != nil || len(send1.SmsIDs) != 1 {
		t.Fatalf("SendSMS 1: %+v err=%v", send1, err)
	}
	if gotWakes := h.wakes.Load(); gotWakes != 1 {
		t.Fatalf("expected FCM wake when control WS has not completed hello/ready, got %d", gotWakes)
	}

	_ = preWS.SetReadDeadline(time.Now().Add(120 * time.Millisecond))
	_, unexpectedFrame, readErr := preWS.ReadMessage()
	var netErr net.Error
	if !errors.As(readErr, &netErr) || !netErr.Timeout() {
		t.Fatalf("expected 0 frames pushed before hello (read timeout), got frame=%s err=%v", string(unexpectedFrame), readErr)
	}
	_ = preWS.Close()

	// 2. Open fresh control WebSocket, call a second SendSMS BEFORE hello on the same live socket,
	//    then send hello -> frame #1 MUST be {kind:"ready"}, followed by the 2 {kind:"command"} frames!
	ctrlWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("open control WS: %v", err)
	}
	defer ctrlWS.Close()

	send2, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "gated-before-hello-2",
		Recipients: []string{"+15557000002"},
	})
	if err != nil || len(send2.SmsIDs) != 1 {
		t.Fatalf("SendSMS 2: %+v err=%v", send2, err)
	}
	// Allow any erroneous pre-hello push time to reach the socket buffer before sending hello.
	time.Sleep(80 * time.Millisecond)

	if err := ctrlWS.WriteJSON(map[string]any{
		"kind":         "hello",
		"capabilities": []string{"sms", "signals"},
		"health":       map[string]any{},
	}); err != nil {
		t.Fatalf("write hello: %v", err)
	}

	_ = ctrlWS.SetReadDeadline(time.Now().Add(3 * time.Second))
	var firstFrame map[string]any
	if err := ctrlWS.ReadJSON(&firstFrame); err != nil {
		t.Fatalf("read first frame after hello: %v", err)
	}
	if firstFrame["kind"] != "ready" {
		t.Fatalf("expected first frame after hello to be ready (never command), got %+v", firstFrame)
	}

	gotSmsIDs := make(map[string]bool)
	var cmdIDs []string
	for i := 0; i < 2; i++ {
		var del simp.CommandDelivery
		if err := ctrlWS.ReadJSON(&del); err != nil {
			t.Fatalf("read command frame %d after ready: %v", i, err)
		}
		if del.Kind != "command" {
			t.Fatalf("expected command frame after ready, got %+v", del)
		}
		cmd, vErr := simp.VerifyCommandDelivery(del, keyHash)
		if vErr != nil {
			t.Fatalf("VerifyCommandDelivery: %v", vErr)
		}
		sid, _ := cmd.Params["smsId"].(string)
		gotSmsIDs[sid] = true
		cmdIDs = append(cmdIDs, cmd.ID)
	}
	for _, cid := range cmdIDs {
		if err := ctrlWS.WriteJSON(map[string]any{
			"kind":      "result",
			"commandId": cid,
			"status":    "succeeded",
		}); err != nil {
			t.Fatalf("write result: %v", err)
		}
		var ack map[string]any
		if err := ctrlWS.ReadJSON(&ack); err != nil || ack["kind"] != "result.ack" {
			t.Fatalf("expected result.ack, got %+v err=%v", ack, err)
		}
	}
	if !gotSmsIDs[send1.SmsIDs[0]] || !gotSmsIDs[send2.SmsIDs[0]] {
		t.Fatalf("expected both pre-hello SMS commands delivered after ready, got %+v", gotSmsIDs)
	}
	_ = ctrlWS.Close()

	// 3. Reconnect race: 25 trials racing concurrent SendSMS against hello on newly upgraded control WS;
	//    ready MUST always arrive strictly before any command frame!
	for trial := 0; trial < 25; trial++ {
		ws, dErr := devClient.OpenWebSocket(ctx, "devices/"+devID+"/socket")
		if dErr != nil {
			t.Fatalf("trial %d open WS: %v", trial, dErr)
		}

		start := make(chan struct{})
		var sendWG sync.WaitGroup
		var expectedCmdID string
		sendWG.Add(1)
		go func(tr int) {
			defer sendWG.Done()
			<-start
			res, sErr := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
				Message:    fmt.Sprintf("race-hello-%d", tr),
				Recipients: []string{fmt.Sprintf("+1555710%04d", tr)},
			})
			if sErr != nil {
				t.Errorf("trial %d SendSMS: %v", tr, sErr)
				return
			}
			expectedCmdID = res.Fcm.Responses[0].MessageID
		}(trial)

		close(start)
		if wErr := ws.WriteJSON(map[string]any{
			"kind":         "hello",
			"capabilities": []string{"sms", "signals"},
			"health":       map[string]any{},
		}); wErr != nil {
			_ = ws.Close()
			sendWG.Wait()
			t.Fatalf("trial %d write hello: %v", trial, wErr)
		}

		_ = ws.SetReadDeadline(time.Now().Add(3 * time.Second))
		var f0 map[string]any
		if rErr := ws.ReadJSON(&f0); rErr != nil {
			_ = ws.Close()
			sendWG.Wait()
			t.Fatalf("trial %d read f0: %v", trial, rErr)
		}
		if f0["kind"] != "ready" {
			_ = ws.Close()
			sendWG.Wait()
			t.Fatalf("trial %d reconnect race violation: command arrived BEFORE ready: %+v", trial, f0)
		}

		sendWG.Wait()
		if expectedCmdID != "" {
			var rawDel map[string]any
			if rErr := ws.ReadJSON(&rawDel); rErr != nil {
				_ = ws.Close()
				t.Fatalf("trial %d read command after ready: %v", trial, rErr)
			}
			if rawDel["kind"] != "command" {
				_ = ws.Close()
				t.Fatalf("trial %d expected command frame after ready, got %+v", trial, rawDel)
			}
			_, _ = h.gw.Control.Complete(ctx, devID, simp.ResultInput{
				CommandID: expectedCmdID,
				Status:    "succeeded",
			})
		}
		_ = ws.Close()
	}
}

func TestSmsAndMmsCommandResultFailedAndIndeterminateReconciliation(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	var failedOnEventCount atomic.Int32
	h := newTestHarness(t, func(cfg *gateway.Config) {
		cfg.OnEvent = func(_ context.Context, event string, _ simp.Sms) error {
			if event == simp.WebhookEventMessageFailed {
				failedOnEventCount.Add(1)
			}
			return nil
		}
	})
	var fakeNow atomic.Int64
	fakeNow.Store(time.Now().UnixMilli())
	h.gw.Control.Now = func() int64 { return fakeNow.Load() }

	reg, devClient := h.enrollAndRegister(simp.ScopeSMS, simp.ScopeSignals)
	devID := reg.Device.ID

	sub, err := h.admin.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{simp.WebhookEventMessageFailed},
		DeliveryURL:   "https://example.com/cmd-result-failed-hook",
		SigningSecret: "cmd-result-failed-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	// 1. WebSocket {kind:"result", status:"failed"} on sms.send -> immediate COMMAND_FAILED + message.failed.
	ctrlWS, err := devClient.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("open control WS: %v", err)
	}
	defer ctrlWS.Close()
	if err := ctrlWS.WriteJSON(map[string]any{
		"kind":         "hello",
		"capabilities": []string{"sms", "signals"},
		"health":       map[string]any{},
	}); err != nil {
		t.Fatalf("write hello: %v", err)
	}
	var ready map[string]any
	if err := ctrlWS.ReadJSON(&ready); err != nil || ready["kind"] != "ready" {
		t.Fatalf("expected ready, got %+v err=%v", ready, err)
	}

	wsFailSend, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "ws-failed-sms",
		Recipients: []string{"+15558000001"},
	})
	if err != nil {
		t.Fatalf("SendSMS wsFailSend: %v", err)
	}
	var wsDel simp.CommandDelivery
	if err := ctrlWS.ReadJSON(&wsDel); err != nil {
		t.Fatalf("read wsDel: %v", err)
	}
	wsCmdID := wsFailSend.Fcm.Responses[0].MessageID
	if err := ctrlWS.WriteJSON(map[string]any{
		"kind":      "result",
		"commandId": wsCmdID,
		"status":    "failed",
		"error":     "  Radio off / no service  ",
	}); err != nil {
		t.Fatalf("write failed result over WS: %v", err)
	}
	var resAck map[string]any
	if err := ctrlWS.ReadJSON(&resAck); err != nil || resAck["kind"] != "result.ack" {
		t.Fatalf("expected result.ack, got %+v err=%v", resAck, err)
	}

	gotWsSms, err := h.admin.GetSMS(ctx, devID, wsFailSend.SmsIDs[0])
	if err != nil {
		t.Fatalf("GetSMS wsFailSend: %v", err)
	}
	if gotWsSms.Status != "failed" ||
		gotWsSms.FailedAt == nil ||
		gotWsSms.ErrorCode == nil || *gotWsSms.ErrorCode != "COMMAND_FAILED" ||
		gotWsSms.ErrorMessage == nil || *gotWsSms.ErrorMessage != "Radio off / no service" {
		t.Fatalf("expected immediate COMMAND_FAILED on WS failed result, got %+v", gotWsSms)
	}
	gotWsBatch, err := h.admin.GetSmsBatch(ctx, devID, wsFailSend.SmsBatchID)
	if err != nil || gotWsBatch.Batch.Status != "failed" || gotWsBatch.Batch.FailureCount != 1 || gotWsBatch.Batch.CompletedAt == nil {
		t.Fatalf("expected SmsBatch failed immediately, got %+v err=%v", gotWsBatch, err)
	}
	gotWsCmd, err := h.admin.GetCommand(ctx, devID, wsCmdID)
	if err != nil || gotWsCmd.Status != "failed" {
		t.Fatalf("expected CommandRecord.Status == failed preserved, got %+v err=%v", gotWsCmd, err)
	}
	_ = ctrlWS.Close()

	// 2. HTTP POST /devices/{id}/results on mms.send with status:"failed" (default error message) -> immediate COMMAND_FAILED.
	mmsSend, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "http-failed-mms",
		Recipients: []string{"+15558000002"},
		Attachments: []simp.MmsAttachmentInput{{
			ContentType: "image/png",
			Data:        base64.StdEncoding.EncodeToString([]byte{0x89, 0x50, 0x4e, 0x47}),
		}},
	})
	if err != nil {
		t.Fatalf("SendSMS MMS: %v", err)
	}
	mmsCmdID := mmsSend.Fcm.Responses[0].MessageID
	var httpCmdRec simp.CommandRecord
	if err := devClient.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
		"commandId": mmsCmdID,
		"status":    "failed",
	}, &httpCmdRec); err != nil {
		t.Fatalf("POST /results MMS failed: %v", err)
	}
	if httpCmdRec.Status != "failed" {
		t.Fatalf("expected POST /results status failed, got %+v", httpCmdRec)
	}
	gotMms, err := h.admin.GetSMS(ctx, devID, mmsSend.SmsIDs[0])
	if err != nil || gotMms.Status != "failed" ||
		gotMms.ErrorCode == nil || *gotMms.ErrorCode != "COMMAND_FAILED" ||
		gotMms.ErrorMessage == nil || *gotMms.ErrorMessage != "Device failed to execute SMS command" {
		t.Fatalf("expected MMS immediate COMMAND_FAILED with default message, got %+v err=%v", gotMms, err)
	}
	gotMmsBatch, err := h.admin.GetSmsBatch(ctx, devID, mmsSend.SmsBatchID)
	if err != nil || gotMmsBatch.Batch.Status != "failed" || gotMmsBatch.Batch.FailureCount != 1 {
		t.Fatalf("expected MMS batch rolled up to failed, got %+v err=%v", gotMmsBatch, err)
	}

	// 3. Mixed 2-recipient batch via direct gw.Control.Complete(status:"failed"):
	//    recipient #0 is ALREADY "sent" (MUST NOT be overwritten!), recipient #1 is "pending" (MUST fail with COMMAND_FAILED).
	mixedSend, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "mixed-sent-and-cmd-failed",
		Recipients: []string{"+15558000003", "+15558000004"},
	})
	if err != nil || len(mixedSend.SmsIDs) != 2 {
		t.Fatalf("SendSMS mixed: %+v err=%v", mixedSend, err)
	}
	sentMs := fakeNow.Load()
	if _, err := devClient.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
		SmsID:          mixedSend.SmsIDs[0],
		SmsBatchID:     &mixedSend.SmsBatchID,
		Status:         "sent",
		SentAtInMillis: &sentMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus sent: %v", err)
	}
	errAlreadySent := "late failure after carrier sent"
	if _, err := h.gw.Control.Complete(ctx, devID, simp.ResultInput{
		CommandID: mixedSend.Fcm.Responses[0].MessageID,
		Status:    "failed",
		Error:     &errAlreadySent,
	}); err != nil {
		t.Fatalf("Complete mixed[0]: %v", err)
	}
	errPendingSib := "SIM slot unavailable"
	if _, err := h.gw.Control.Complete(ctx, devID, simp.ResultInput{
		CommandID: mixedSend.Fcm.Responses[1].MessageID,
		Status:    "failed",
		Error:     &errPendingSib,
	}); err != nil {
		t.Fatalf("Complete mixed[1]: %v", err)
	}
	sib0, err := h.admin.GetSMS(ctx, devID, mixedSend.SmsIDs[0])
	if err != nil || sib0.Status != "sent" || sib0.ErrorCode != nil {
		t.Fatalf("expected already-sent sibling to stay sent, got %+v err=%v", sib0, err)
	}
	sib1, err := h.admin.GetSMS(ctx, devID, mixedSend.SmsIDs[1])
	if err != nil || sib1.Status != "failed" || sib1.ErrorCode == nil || *sib1.ErrorCode != "COMMAND_FAILED" {
		t.Fatalf("expected pending sibling to fail with COMMAND_FAILED, got %+v err=%v", sib1, err)
	}
	mixedBatch, err := h.admin.GetSmsBatch(ctx, devID, mixedSend.SmsBatchID)
	if err != nil || mixedBatch.Batch.FailureCount != 1 || mixedBatch.Batch.SuccessCount != 0 {
		t.Fatalf("expected mixed batch FailureCount=1 while sibling #0 is sent, got %+v err=%v", mixedBatch, err)
	}
	if _, err := devClient.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
		SmsID:               mixedSend.SmsIDs[0],
		SmsBatchID:          &mixedSend.SmsBatchID,
		Status:              "delivered",
		DeliveredAtInMillis: &sentMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus delivered mixed[0]: %v", err)
	}
	mixedBatchDone, err := h.admin.GetSmsBatch(ctx, devID, mixedSend.SmsBatchID)
	if err != nil || mixedBatchDone.Batch.Status != "completed" || mixedBatchDone.Batch.SuccessCount != 1 || mixedBatchDone.Batch.FailureCount != 1 {
		t.Fatalf("expected mixed batch completed (1 success, 1 failure), got %+v err=%v", mixedBatchDone, err)
	}

	// So far strictly 3 pending messages failed via COMMAND_FAILED: wsFailSend + mmsSend + mixedSend[1].
	if got := failedOnEventCount.Load(); got != 3 {
		t.Fatalf("expected strictly 3 message.failed OnEvent notifications so far, got %d", got)
	}

	// 4. status:"indeterminate" before expiresAt stays pending (accepting carrier "delivered" on indetDelivered),
	//    survives >100 unrelated completed commands in ring buffer, and transitions still-pending indetExpired
	//    to COMMAND_INDETERMINATE once expiresAt passes while keeping CommandRecord.Status == "indeterminate"!
	indetDelivered, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "indeterminate-then-delivered",
		Recipients: []string{"+15558000005"},
	})
	if err != nil {
		t.Fatalf("SendSMS indetDelivered: %v", err)
	}
	indetDeliveredCmdID := indetDelivered.Fcm.Responses[0].MessageID

	indetExpired, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "indeterminate-then-expires",
		Recipients: []string{"+15558000006"},
	})
	if err != nil {
		t.Fatalf("SendSMS indetExpired: %v", err)
	}
	indetExpiredCmdID := indetExpired.Fcm.Responses[0].MessageID

	if err := devClient.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
		"commandId": indetDeliveredCmdID,
		"status":    "indeterminate",
	}, nil); err != nil {
		t.Fatalf("POST /results indetDelivered: %v", err)
	}
	if err := devClient.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
		"commandId": indetExpiredCmdID,
		"status":    "indeterminate",
		"error":     "  Process restarted during SmsManager dispatch  ",
	}, nil); err != nil {
		t.Fatalf("POST /results indetExpired: %v", err)
	}

	// Before expiresAt, BOTH Sms rows MUST remain "pending"!
	preExp1, err := h.admin.GetSMS(ctx, devID, indetDelivered.SmsIDs[0])
	if err != nil || preExp1.Status != "pending" {
		t.Fatalf("expected indetDelivered Sms still pending before expiresAt, got %+v err=%v", preExp1, err)
	}
	preExp2, err := h.admin.GetSMS(ctx, devID, indetExpired.SmsIDs[0])
	if err != nil || preExp2.Status != "pending" {
		t.Fatalf("expected indetExpired Sms still pending before expiresAt, got %+v err=%v", preExp2, err)
	}
	if got := failedOnEventCount.Load(); got != 3 {
		t.Fatalf("indeterminate result before expiresAt must NOT emit message.failed, got %d", got)
	}

	// Carrier reports "delivered" before expiresAt on indetDelivered -> MUST be accepted!
	delivMs := fakeNow.Load() + 500
	if _, err := devClient.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
		SmsID:               indetDelivered.SmsIDs[0],
		SmsBatchID:          &indetDelivered.SmsBatchID,
		Status:              "delivered",
		DeliveredAtInMillis: &delivMs,
	}); err != nil {
		t.Fatalf("UpdateSMSStatus delivered on indeterminate SMS before expiresAt: %v", err)
	}

	// Advance clock past 24h SMS TTL -> indetExpired MUST transition to COMMAND_INDETERMINATE,
	// indetDelivered MUST stay "delivered", and BOTH CommandRecords MUST keep Status == "indeterminate"!
	fakeNow.Add(86_400_000 + 2000)

	postExpDeliv, err := h.admin.GetSMS(ctx, devID, indetDelivered.SmsIDs[0])
	if err != nil || postExpDeliv.Status != "delivered" || postExpDeliv.ErrorCode != nil {
		t.Fatalf("expected indetDelivered Sms to stay delivered after expiresAt, got %+v err=%v", postExpDeliv, err)
	}
	postExpFailed, err := h.admin.GetSMS(ctx, devID, indetExpired.SmsIDs[0])
	if err != nil ||
		postExpFailed.Status != "failed" ||
		postExpFailed.FailedAt == nil ||
		postExpFailed.ErrorCode == nil || *postExpFailed.ErrorCode != "COMMAND_INDETERMINATE" ||
		postExpFailed.ErrorMessage == nil || *postExpFailed.ErrorMessage != "Process restarted during SmsManager dispatch" {
		t.Fatalf("expected indetExpired Sms to reconcile to COMMAND_INDETERMINATE after expiresAt, got %+v err=%v", postExpFailed, err)
	}
	postExpBatch, err := h.admin.GetSmsBatch(ctx, devID, indetExpired.SmsBatchID)
	if err != nil || postExpBatch.Batch.Status != "failed" || postExpBatch.Batch.FailureCount != 1 {
		t.Fatalf("expected indetExpired batch rolled up to failed, got %+v err=%v", postExpBatch, err)
	}

	cmdDelivRec, err := h.admin.GetCommand(ctx, devID, indetDeliveredCmdID)
	if err != nil || cmdDelivRec.Status != "indeterminate" {
		t.Fatalf("expected CommandRecord.Status == indeterminate preserved on indetDelivered, got %+v err=%v", cmdDelivRec, err)
	}
	cmdExpRec, err := h.admin.GetCommand(ctx, devID, indetExpiredCmdID)
	if err != nil || cmdExpRec.Status != "indeterminate" {
		t.Fatalf("expected CommandRecord.Status == indeterminate preserved on indetExpired, got %+v err=%v", cmdExpRec, err)
	}

	// 5. Ring-trim retention check: an unreconciled indeterminate SMS command MUST survive >100 newer
	//    completed commands before expiresAt so it still reconciles to COMMAND_INDETERMINATE at expiry!
	indetChurn, err := h.admin.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "indeterminate-survives-ring-churn",
		Recipients: []string{"+15558000007"},
	})
	if err != nil {
		t.Fatalf("SendSMS indetChurn: %v", err)
	}
	indetChurnCmdID := indetChurn.Fcm.Responses[0].MessageID
	if err := devClient.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
		"commandId": indetChurnCmdID,
		"status":    "indeterminate",
	}, nil); err != nil {
		t.Fatalf("POST /results indetChurn: %v", err)
	}
	for i := 0; i < 115; i++ {
		c, sErr := h.admin.SubmitCommand(ctx, devID, simp.CommandInput{
			Type:           "signals.status",
			Params:         map[string]any{},
			IdempotencyKey: fmt.Sprintf("ring-churn-before-indet-exp-%d", i),
		})
		if sErr != nil {
			t.Fatalf("SubmitCommand churn %d: %v", i, sErr)
		}
		if _, cErr := h.gw.Control.Complete(ctx, devID, simp.ResultInput{
			CommandID: c.ID,
			Status:    "succeeded",
		}); cErr != nil {
			t.Fatalf("Complete churn %d: %v", i, cErr)
		}
	}
	fakeNow.Add(86_400_000 + 2000)
	churnSms, err := h.admin.GetSMS(ctx, devID, indetChurn.SmsIDs[0])
	if err != nil ||
		churnSms.Status != "failed" ||
		churnSms.ErrorCode == nil || *churnSms.ErrorCode != "COMMAND_INDETERMINATE" ||
		churnSms.ErrorMessage == nil || *churnSms.ErrorMessage != "SMS command outcome was indeterminate and no status was reported before expiry" {
		t.Fatalf("expected indetChurn Sms to survive >100 ring churn and reconcile to COMMAND_INDETERMINATE, got %+v err=%v", churnSms, err)
	}

	if refs, err := h.gw.Control.FindUnreconciledExpiredSms(ctx, devID); err != nil || len(refs) != 0 {
		t.Fatalf("expected 0 remaining unreconciled SMS commands, got %+v err=%v", refs, err)
	}

	notifs, err := h.admin.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageFailed,
		Page:                  1,
		Limit:                 20,
	})
	if err != nil || notifs.Meta.Total != 5 || failedOnEventCount.Load() != 5 {
		t.Fatalf("expected strictly 5 message.failed webhooks (3 COMMAND_FAILED + 2 COMMAND_INDETERMINATE), got webhooks=%d onEvent=%d err=%v",
			notifs.Meta.Total, failedOnEventCount.Load(), err)
	}
}

type gatewayTxCounterStateStore struct {
	simp.StateStore
	deviceTxCount        atomic.Int32
	failNextTx           atomic.Bool
	failWriteTxRemaining atomic.Int32
}

func (s *gatewayTxCounterStateStore) Transact(ctx context.Context, key string, mutate func(state map[string]any) error) error {
	if strings.HasPrefix(key, "device:") {
		s.deviceTxCount.Add(1)
		if s.failNextTx.CompareAndSwap(true, false) {
			return errors.New("simulated transient StateStore connection drop")
		}
		if s.failWriteTxRemaining.Load() > 0 {
			isReadOnly := false
			_ = s.StateStore.Read(ctx, key, func(snap map[string]any) error {
				if mutate(snap) != nil {
					isReadOnly = true
				}
				return nil
			})
			if !isReadOnly {
				for {
					rem := s.failWriteTxRemaining.Load()
					if rem <= 0 {
						break
					}
					if s.failWriteTxRemaining.CompareAndSwap(rem, rem-1) {
						return errors.New("simulated pre-commit StateStore write failure")
					}
				}
			}
		}
	}
	return s.StateStore.Transact(ctx, key, mutate)
}

type failMidCreateOnlySmsStore struct {
	base       simp.SmsStore
	failAtCall int32
	creates    atomic.Int32
}

func (f *failMidCreateOnlySmsStore) CreateBatch(ctx context.Context, input simp.NewSmsBatch) (*simp.SmsBatch, error) {
	return f.base.CreateBatch(ctx, input)
}
func (f *failMidCreateOnlySmsStore) GetBatchByID(ctx context.Context, id string) (*simp.SmsBatch, error) {
	return f.base.GetBatchByID(ctx, id)
}
func (f *failMidCreateOnlySmsStore) UpdateBatch(ctx context.Context, id string, input simp.SmsBatchUpdate) (*simp.SmsBatch, error) {
	return f.base.UpdateBatch(ctx, id, input)
}
func (f *failMidCreateOnlySmsStore) Create(ctx context.Context, input simp.NewSms) (*simp.Sms, error) {
	n := f.creates.Add(1)
	if f.failAtCall > 0 && n == f.failAtCall {
		return nil, errors.New("simulated transient DB drop mid-Create loop")
	}
	return f.base.Create(ctx, input)
}
func (f *failMidCreateOnlySmsStore) GetByID(ctx context.Context, id string) (*simp.Sms, error) {
	return f.base.GetByID(ctx, id)
}
func (f *failMidCreateOnlySmsStore) Update(ctx context.Context, id string, input simp.SmsUpdate) (*simp.Sms, error) {
	return f.base.Update(ctx, id, input)
}
func (f *failMidCreateOnlySmsStore) ListByDevice(ctx context.Context, deviceID string, opts simp.ListSmsOptions) (simp.Paginated[simp.Sms], error) {
	return f.base.ListByDevice(ctx, deviceID, opts)
}
func (f *failMidCreateOnlySmsStore) ListForBatch(ctx context.Context, batchID string) ([]simp.Sms, error) {
	return f.base.ListForBatch(ctx, batchID)
}
func (f *failMidCreateOnlySmsStore) SaveMedia(ctx context.Context, input simp.NewMedia) (simp.MmsAttachment, error) {
	return f.base.SaveMedia(ctx, input)
}
func (f *failMidCreateOnlySmsStore) GetMedia(ctx context.Context, id string) (*simp.StoredMedia, error) {
	return f.base.GetMedia(ctx, id)
}

type failOnceTransitionSmsStore struct {
	simp.SmsStore
	failNextTransition atomic.Bool
}

func (f *failOnceTransitionSmsStore) CreateBatchWithMessages(ctx context.Context, batch simp.NewSmsBatch, messages []simp.NewSms) (*simp.SmsBatch, []simp.Sms, error) {
	return f.SmsStore.(simp.BatchWithMessagesCreator).CreateBatchWithMessages(ctx, batch, messages)
}

func (f *failOnceTransitionSmsStore) ListStalePendingSent(ctx context.Context, deviceID string, olderThan time.Time, limit int) ([]simp.Sms, error) {
	return f.SmsStore.(simp.StalePendingSmsLister).ListStalePendingSent(ctx, deviceID, olderThan, limit)
}

func (f *failOnceTransitionSmsStore) TransitionSMSStatus(ctx context.Context, params simp.AtomicSmsStatusParams) (*simp.Sms, bool, error) {
	if f.failNextTransition.CompareAndSwap(true, false) {
		return nil, false, errors.New("simulated transient DB error on first compensation TransitionSMSStatus")
	}
	return f.SmsStore.(simp.AtomicSmsStatusStore).TransitionSMSStatus(ctx, params)
}

func runOrphanPendingSmsAndBulk500Suite(t *testing.T, stores simp.Stores, rawState simp.StateStore) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()

	countedState := &gatewayTxCounterStateStore{StateStore: rawState}
	var failedOnEventCount atomic.Int32
	var wakes atomic.Int32

	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        countedState,
		ServerSecret: "orphan-and-bulk500-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "orphan-and-bulk500",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				wakes.Add(1)
				return simp.FcmResponseItem{Success: true, MessageID: "wake-1"}, nil
			},
		},
		OnEvent: func(_ context.Context, event string, _ simp.Sms) error {
			if event == simp.WebhookEventMessageFailed {
				failedOnEventCount.Add(1)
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
		URL:        srv.URL + "/api/v1/sender/",
		Secret:     "orphan-and-bulk500-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "orphan-bulk-fcm"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	devCli, err := client.New(client.Options{
		URL:          srv.URL + "/gateway/",
		DeviceAPIKey: reg.ApiKey,
		HTTPClient:   srv.Client(),
	})
	if err != nil {
		t.Fatalf("dev client.New: %v", err)
	}

	sub, err := adminCli.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{simp.WebhookEventMessageFailed},
		DeliveryURL:   "https://example.com/orphan-reconcile-hook",
		SigningSecret: "orphan-reconcile-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	// ── Regression 1: 250 orphaned pending SENT SMS rows + 20 command-backed pending SENT SMS rows ──
	// Send 20 legitimate command-backed SMS messages FIRST (oldest created_at) so page 0 of
	// ListStalePendingSent contains BOTH the 20 command-backed rows AND 180 of the 250 orphans!
	cmdBackedRecs := make([]string, 20)
	for i := 0; i < 20; i++ {
		cmdBackedRecs[i] = fmt.Sprintf("+1555700%04d", i)
	}
	cmdBackedSend, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message:    "legitimate-20-command-backed",
		Recipients: cmdBackedRecs,
	})
	if err != nil || len(cmdBackedSend.SmsIDs) != 20 {
		t.Fatalf("SendSMS 20 command-backed: %+v err=%v", cmdBackedSend, err)
	}

	// Persist 250 orphaned pending SENT SMS rows directly via BatchWithMessagesCreator (simulating
	// a server crash right after Sms persistence before ControlPlane.SubmitBatch committed).
	reqTime := time.UnixMilli(fakeNow.Load()).UTC()
	orphanMsgText := "interrupted-orphan-250"
	orphanCount := 250
	newOrphans := make([]simp.NewSms, orphanCount)
	for i := 0; i < orphanCount; i++ {
		rec := fmt.Sprintf("+1555710%04d", i)
		msg := orphanMsgText
		ts := reqTime
		newOrphans[i] = simp.NewSms{
			DeviceID:    devID,
			Message:     &msg,
			Type:        "SENT",
			Recipient:   &rec,
			Status:      "pending",
			RequestedAt: &ts,
		}
	}
	atomicCreator := stores.Sms.(simp.BatchWithMessagesCreator)
	orphanBatch, orphanMsgs, err := atomicCreator.CreateBatchWithMessages(ctx, simp.NewSmsBatch{
		DeviceID:         devID,
		Message:          &orphanMsgText,
		RecipientCount:   &orphanCount,
		RecipientPreview: simp.GetRecipientsPreview([]string{"+15557100000", "+15557100001"}),
	}, newOrphans)
	if err != nil || len(orphanMsgs) != 250 {
		t.Fatalf("CreateBatchWithMessages 250 orphans: batch=%+v len=%d err=%v", orphanBatch, len(orphanMsgs), err)
	}

	// Advance clock by +3500ms (> 2000ms grace window), and insert 1 fresh in-grace orphan at fakeNow - 400ms.
	fakeNow.Add(3500)
	freshTs := time.UnixMilli(fakeNow.Load() - 400).UTC()
	freshRec := "+15557990001"
	freshMsg := "fresh-within-2s-grace"
	freshCreated, err := stores.Sms.Create(ctx, simp.NewSms{
		DeviceID:    devID,
		Message:     &freshMsg,
		Type:        "SENT",
		Recipient:   &freshRec,
		Status:      "pending",
		RequestedAt: &freshTs,
	})
	if err != nil {
		t.Fatalf("Create fresh in-grace row: %v", err)
	}

	// Trigger reconciliation in ONE single sweep via GET /devices/{id}/sms-batch/{orphanBatch.ID}!
	gotOrphanBatch, err := adminCli.GetSmsBatch(ctx, devID, orphanBatch.ID)
	if err != nil {
		t.Fatalf("GetSmsBatch orphanBatch: %v", err)
	}
	if gotOrphanBatch.Batch.Status != "failed" ||
		gotOrphanBatch.Batch.FailureCount != 250 ||
		gotOrphanBatch.Batch.SuccessCount != 0 ||
		gotOrphanBatch.Batch.CompletedAt == nil {
		t.Fatalf("expected all 250 orphaned SMS rows reconciled in one multi-page sweep and batch rolled up to failed, got %+v", gotOrphanBatch.Batch)
	}
	for i, m := range gotOrphanBatch.Messages {
		if m.Status != "failed" ||
			m.FailedAt == nil ||
			m.ErrorCode == nil || *m.ErrorCode != "DISPATCH_INTERRUPTED" ||
			m.ErrorMessage == nil || *m.ErrorMessage != "SMS dispatch was interrupted before command queueing completed" {
			t.Fatalf("orphan message[%d] unexpected state: %+v", i, m)
		}
	}

	// All 20 command-backed rows MUST remain pending!
	gotCmdBackedBatch, err := adminCli.GetSmsBatch(ctx, devID, cmdBackedSend.SmsBatchID)
	if err != nil {
		t.Fatalf("GetSmsBatch cmdBackedSend: %v", err)
	}
	if gotCmdBackedBatch.Batch.Status != "pending" || gotCmdBackedBatch.Batch.FailureCount != 0 {
		t.Fatalf("command-backed batch was falsely altered: %+v", gotCmdBackedBatch.Batch)
	}
	for i, m := range gotCmdBackedBatch.Messages {
		if m.Status != "pending" || m.ErrorCode != nil {
			t.Fatalf("command-backed message[%d] was falsely failed: %+v", i, m)
		}
	}

	// Fresh (< 2000ms) row MUST still be pending until grace window passes!
	gotFreshBefore, err := stores.Sms.GetByID(ctx, freshCreated.ID)
	if err != nil || gotFreshBefore == nil || gotFreshBefore.Status != "pending" {
		t.Fatalf("expected fresh in-grace row to remain pending, got %+v err=%v", gotFreshBefore, err)
	}

	// Verify strictly 250 message.failed webhooks queued and 250 OnEvent callbacks fired!
	notifs, err := adminCli.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageFailed,
		Page:                  1,
		Limit:                 1,
	})
	if err != nil || notifs.Meta.Total != 250 || failedOnEventCount.Load() != 250 {
		t.Fatalf("expected 250 message.failed webhooks & OnEvent notifications, got webhooks=%d onEvent=%d err=%v",
			notifs.Meta.Total, failedOnEventCount.Load(), err)
	}

	// Advance clock past grace window for freshCreated and connect WebSocket sending "hello" ->
	// async hello reconciliation MUST reconcile freshCreated to DISPATCH_INTERRUPTED!
	fakeNow.Add(3000)
	ctrlWS, err := devCli.OpenWebSocket(ctx, "devices/"+devID+"/socket")
	if err != nil {
		t.Fatalf("OpenWebSocket: %v", err)
	}
	if err := ctrlWS.WriteJSON(map[string]any{
		"kind":         "hello",
		"capabilities": []string{"sms", "signals"},
		"health":       map[string]any{},
	}); err != nil {
		_ = ctrlWS.Close()
		t.Fatalf("write hello: %v", err)
	}
	var readyFrame map[string]any
	if err := ctrlWS.ReadJSON(&readyFrame); err != nil || readyFrame["kind"] != "ready" {
		_ = ctrlWS.Close()
		t.Fatalf("expected ready after hello, got %+v err=%v", readyFrame, err)
	}
	// Drain the 20 pending command frames pushed on hello, and complete those 20 commands so the queue is empty for the 500-message bulk send test!
	for i := 0; i < 20; i++ {
		var del simp.CommandDelivery
		if rErr := ctrlWS.ReadJSON(&del); rErr != nil {
			_ = ctrlWS.Close()
			t.Fatalf("read pending command %d: %v", i, rErr)
		}
		if _, cErr := gw.Control.Complete(ctx, devID, simp.ResultInput{
			CommandID: cmdBackedSend.Fcm.Responses[i].MessageID,
			Status:    "succeeded",
		}); cErr != nil {
			_ = ctrlWS.Close()
			t.Fatalf("Complete cmdBacked %d: %v", i, cErr)
		}
	}
	_ = ctrlWS.Close()

	helloDeadline := time.Now().Add(3 * time.Second)
	for {
		gotFreshAfter, gErr := stores.Sms.GetByID(ctx, freshCreated.ID)
		if gErr != nil {
			t.Fatalf("GetByID freshCreated: %v", gErr)
		}
		if gotFreshAfter != nil && gotFreshAfter.Status == "failed" {
			if gotFreshAfter.ErrorCode == nil || *gotFreshAfter.ErrorCode != "DISPATCH_INTERRUPTED" {
				t.Fatalf("expected DISPATCH_INTERRUPTED from WS hello async reconcile, got %+v", gotFreshAfter)
			}
			break
		}
		if time.Now().After(helloDeadline) {
			t.Fatalf("timed out waiting for WS hello async reconciliation of freshCreated")
		}
		time.Sleep(25 * time.Millisecond)
	}

	// ── Regression 2: 500-message bulk send in 1 single device StateStore.Transact + DispatchedSmsIDs protection ──
	bulkEntries := make([]simp.BulkSMSMessageInput, 500)
	for i := 0; i < 500; i++ {
		bulkEntries[i] = simp.BulkSMSMessageInput{
			Message:    fmt.Sprintf("bulk-500-msg-%d", i),
			Recipients: []string{fmt.Sprintf("+1555800%04d", i)},
		}
	}
	txBeforeBulk := countedState.deviceTxCount.Load()
	wakesBeforeBulk := wakes.Load()
	startBulk := time.Now()
	bulkRes, err := adminCli.SendBulkSMS(ctx, devID, simp.SendBulkSMSInput{
		MessageTemplate: "bulk-500-msg",
		Messages:        bulkEntries,
	})
	bulkElapsed := time.Since(startBulk)
	if err != nil || len(bulkRes.SmsIDs) != 500 || bulkRes.Fcm.SuccessCount != 500 {
		t.Fatalf("SendBulkSMS 500 failed: res=%+v err=%v", bulkRes, err)
	}
	// 500 >= dispatchedL1SpillThreshold (200), so SendBulkSMS executes strictly 2 device:<id>
	// transactions: 1 batched SubmitBatch transaction + 1 batched spillover commit transaction.
	if gotTx := countedState.deviceTxCount.Load() - txBeforeBulk; gotTx != 2 {
		t.Fatalf("expected strictly 2 device:<id> StateStore.Transact (1 SubmitBatch + 1 batched L1 spill) for 500-message SendBulkSMS, got %d", gotTx)
	}
	if gotWakes := wakes.Load() - wakesBeforeBulk; gotWakes != 1 {
		t.Fatalf("expected strictly 1 FCM wake for offline 500-message SendBulkSMS, got %d", gotWakes)
	}
	if bulkElapsed > 2*time.Second {
		t.Fatalf("500-message SendBulkSMS took %v (expected well under 2s)", bulkElapsed)
	}

	// Complete commands #1..#300 (indices 0..299) as "succeeded" while ALL 500 Sms rows remain "pending"!
	// Commands #1..#100 (indices 0..99) are evicted past the 200-completed-command ring buffer into DispatchedSmsIDs!
	for i := 0; i < 300; i++ {
		fakeNow.Add(1)
		if _, cErr := gw.Control.Complete(ctx, devID, simp.ResultInput{
			CommandID: bulkRes.Fcm.Responses[i].MessageID,
			Status:    "succeeded",
		}); cErr != nil {
			t.Fatalf("Complete bulk[%d]: %v", i, cErr)
		}
	}

	// Verify command #0 and #199 were indeed evicted from the 100-completed-command ring buffer, while #200 and #299 remain.
	if _, gErr := adminCli.GetCommand(ctx, devID, bulkRes.Fcm.Responses[0].MessageID); gErr == nil {
		t.Fatal("expected command #1 (index 0) to be evicted past the 100-completed-command ring buffer")
	}
	if _, gErr := adminCli.GetCommand(ctx, devID, bulkRes.Fcm.Responses[199].MessageID); gErr == nil {
		t.Fatal("expected command #200 (index 199) to be evicted past the 100-completed-command ring buffer")
	}
	if rec200, gErr := adminCli.GetCommand(ctx, devID, bulkRes.Fcm.Responses[200].MessageID); gErr != nil || rec200.Status != "succeeded" {
		t.Fatalf("expected command #201 (index 200) retained in 100-completed-command ring buffer, got %+v err=%v", rec200, gErr)
	}

	// Advance clock by +60s (far beyond the 2s / 30s orphan grace window!) and run reconciliation!
	failedBeforeSweep := failedOnEventCount.Load()
	fakeNow.Add(60_000)
	gotBulkBatch, err := adminCli.GetSmsBatch(ctx, devID, bulkRes.SmsBatchID)
	if err != nil {
		t.Fatalf("GetSmsBatch bulk 500: %v", err)
	}
	if gotBulkBatch.Batch.Status != "pending" || gotBulkBatch.Batch.FailureCount != 0 || len(gotBulkBatch.Messages) != 500 {
		t.Fatalf("expected all 500 bulk Sms rows (including 100 evicted into DispatchedSmsIDs) to stay pending, got batch=%+v len=%d",
			gotBulkBatch.Batch, len(gotBulkBatch.Messages))
	}
	for i, m := range gotBulkBatch.Messages {
		if m.Status != "pending" || m.ErrorCode != nil {
			t.Fatalf("bulk message[%d] (%s) was falsely marked failed (%v): %+v", i, m.ID, m.ErrorCode, m)
		}
	}
	if failedOnEventCount.Load() != failedBeforeSweep {
		t.Fatalf("expected 0 new message.failed events on 500 protected pending bulk messages, got %d -> %d",
			failedBeforeSweep, failedOnEventCount.Load())
	}
}

func TestOrphanPendingSentSmsAndBulk500DispatchedLedgerMemoryAndPostgres(t *testing.T) {
	t.Run("Memory", func(t *testing.T) {
		runOrphanPendingSmsAndBulk500Suite(t, simp.NewMemoryStores(), simp.NewMemoryStateStore())
	})
	t.Run("Postgres", func(t *testing.T) {
		pool := openIsolatedGatewayPostgresSchemaPool(t, "simp_gw_orphan_bulk500_test")
		runOrphanPendingSmsAndBulk500Suite(t, postgres.NewStores(pool), postgres.NewStateStore(pool))
	})
}

type blockingInspectSmsTransport struct {
	enteredCh chan struct{}
	releaseCh chan struct{}
}

func (b *blockingInspectSmsTransport) SupportsMMS() bool { return true }
func (b *blockingInspectSmsTransport) SendEach(ctx context.Context, messages []simp.FcmMessage, _ string) (simp.FcmSendResponse, error) {
	close(b.enteredCh)
	select {
	case <-b.releaseCh:
	case <-ctx.Done():
		return simp.FcmSendResponse{}, ctx.Err()
	}
	resps := make([]simp.FcmResponseItem, len(messages))
	for i := range resps {
		resps[i] = simp.FcmResponseItem{Success: true, MessageID: fmt.Sprintf("msg-%d", i)}
	}
	return simp.FcmSendResponse{
		SuccessCount: len(messages),
		Responses:    resps,
	}, nil
}

func TestTransientStorageFailuresMidSendLeaveZeroStuckPendingRows(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	// 1. Custom non-atomic SmsStore (without BatchWithMessagesCreator) failing mid-loop on Create #4 of 8 ->
	//    items #1..#3 MUST be compensated immediately to failed (DISPATCH_INTERRUPTED) with 0 stuck pending rows!
	t.Run("FallbackCreateLoopFailureMidSendCompensatesCreatedRows", func(t *testing.T) {
		memStores := simp.NewMemoryStores()
		wrappedSms := &failMidCreateOnlySmsStore{
			base:       memStores.Sms,
			failAtCall: 4,
		}
		stores := simp.Stores{
			Devices:  memStores.Devices,
			Sms:      wrappedSms,
			Webhooks: memStores.Webhooks,
		}
		reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "mid-create-tok"})
		if err != nil {
			t.Fatalf("RegisterDevice: %v", err)
		}
		sub, err := simp.CreateWebhook(ctx, stores.Webhooks, simp.NewWebhookSubscription{
			Events:        []string{simp.WebhookEventMessageFailed},
			DeliveryURL:   "https://example.com/mid-create-fail",
			SigningSecret: "mid-create-secret",
		})
		if err != nil {
			t.Fatalf("CreateWebhook: %v", err)
		}
		sender, err := simp.NewSender(simp.SenderConfig{
			Stores:       stores,
			ServerSecret: "mid-create-sec",
			Fcm: simp.FcmConfig{
				ProjectID: "mid-create",
				SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
					return simp.FcmResponseItem{Success: true, MessageID: "ok"}, nil
				},
			},
		})
		if err != nil {
			t.Fatalf("NewSender: %v", err)
		}

		recs := make([]string, 8)
		for i := range recs {
			recs[i] = fmt.Sprintf("+1555610%04d", i)
		}
		if _, err := sender.SendSMS(ctx, simp.SendSMSInput{
			DeviceID:   reg.Device.ID,
			Message:    "fail-at-4th-create",
			Recipients: recs,
		}); err == nil {
			t.Fatal("expected SendSMS to fail on 4th Create call")
		}

		page, err := stores.Sms.ListByDevice(ctx, reg.Device.ID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 50})
		if err != nil {
			t.Fatalf("ListByDevice: %v", err)
		}
		if len(page.Data) != 3 {
			t.Fatalf("expected 3 created rows before 4th failed, got %d", len(page.Data))
		}
		for i, m := range page.Data {
			if m.Status != "failed" || m.ErrorCode == nil || *m.ErrorCode != "DISPATCH_INTERRUPTED" {
				t.Fatalf("expected created row[%d] compensated to failed DISPATCH_INTERRUPTED, got %+v", i, m)
			}
		}
		notifs, err := stores.Webhooks.ListNotifications(ctx, simp.ListNotificationsOptions{
			WebhookSubscriptionID: sub.ID,
			Event:                 simp.WebhookEventMessageFailed,
			Page:                  1,
			Limit:                 20,
		})
		if err != nil || notifs.Meta.Total != 3 {
			t.Fatalf("expected 3 message.failed notifications for compensated rows, got %+v err=%v", notifs, err)
		}
	})

	// 2. Transient StateStore failure on SubmitBatch + transient TransitionSMSStatus failure on item #0 ->
	//    compensation loop MUST continue compensating items #1..#9 immediately, and Gateway orphan reconciliation
	//    sweeps survivor item #0 once DB recovers -> 0 stuck pending rows!
	t.Run("TransientStateAndCompensationErrorLeavesZeroPendingRows", func(t *testing.T) {
		memStores := simp.NewMemoryStores()
		flakySms := &failOnceTransitionSmsStore{SmsStore: memStores.Sms}
		flakyState := &gatewayTxCounterStateStore{StateStore: simp.NewMemoryStateStore()}

		gw, err := gateway.New(gateway.Config{
			Stores: simp.Stores{
				Devices:  memStores.Devices,
				Sms:      flakySms,
				Webhooks: memStores.Webhooks,
			},
			State:        flakyState,
			ServerSecret: "transient-comp-secret",
			Fcm: simp.FcmConfig{
				ProjectID: "transient-comp",
				SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
					return simp.FcmResponseItem{Success: true, MessageID: "w"}, nil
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

		enr, err := gw.Control.Enrollment(ctx, simp.AllScopes, nil)
		if err != nil {
			t.Fatalf("Enrollment: %v", err)
		}
		consumed, err := gw.Control.ConsumeEnrollment(ctx, enr.Token)
		if err != nil {
			t.Fatalf("ConsumeEnrollment: %v", err)
		}
		reg, err := gw.Control.Register(ctx, simp.RegisterDeviceInput{FcmToken: "flaky-tok"}, consumed.Scopes)
		if err != nil {
			t.Fatalf("Register: %v", err)
		}
		devID := reg.Device.ID

		flakyState.failWriteTxRemaining.Store(2)
		flakySms.failNextTransition.Store(true)

		recs := make([]string, 10)
		for i := range recs {
			recs[i] = fmt.Sprintf("+1555620%04d", i)
		}
		if _, err := gw.Sender.SendSMS(ctx, simp.SendSMSInput{
			DeviceID:   devID,
			Message:    "transient-double-fault",
			Recipients: recs,
		}); err == nil {
			t.Fatal("expected SendSMS to return error on transient StateStore + TransitionSMSStatus failure")
		}

		// Immediately after SendSMS returns: 9 of 10 rows MUST already be failed (loop continued past item #0!),
		// and 1 survivor is pending awaiting orphan reconciliation.
		beforeSweep, err := memStores.Sms.ListByDevice(ctx, devID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 50})
		if err != nil || len(beforeSweep.Data) != 10 {
			t.Fatalf("ListByDevice before sweep: len=%d err=%v", len(beforeSweep.Data), err)
		}
		failedImmediate := 0
		pendingSurvivors := 0
		var batchID string
		for _, m := range beforeSweep.Data {
			if m.SmsBatchID != nil {
				batchID = *m.SmsBatchID
			}
			switch m.Status {
			case "failed":
				failedImmediate++
			case "pending":
				pendingSurvivors++
			}
		}
		if failedImmediate != 9 || pendingSurvivors != 1 {
			t.Fatalf("expected 9 immediately compensated + 1 pending survivor, got failed=%d pending=%d",
				failedImmediate, pendingSurvivors)
		}

		// Advance clock +3000ms (> 2000ms grace) and hit GET /devices/{id}/sms-batch/{batchID} via gateway HTTP handler.
		fakeNow.Add(3000)
		req := httptest.NewRequest(http.MethodGet, "/devices/"+devID+"/sms-batch/"+batchID, nil)
		req.Header.Set("x-server-secret", "transient-comp-secret")
		rec := httptest.NewRecorder()
		gw.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("GET /sms-batch status=%d body=%s", rec.Code, rec.Body.String())
		}

		afterSweep, err := gw.Sender.GetSmsBatch(ctx, devID, batchID)
		if err != nil {
			t.Fatalf("GetSmsBatch after sweep: %v", err)
		}
		if afterSweep.Batch.Status != "failed" || afterSweep.Batch.FailureCount != 10 {
			t.Fatalf("expected batch settled to failed (FailureCount=10), got %+v", afterSweep.Batch)
		}
		for i, m := range afterSweep.Messages {
			if m.Status != "failed" {
				t.Fatalf("expected 0 stuck pending rows after reconciliation, message[%d]=%+v", i, m)
			}
		}
	})

	// 3. In-flight active dispatch tracking (HasActiveSmsDispatch + IsSmsDispatchInFlight) protects
	//    newly persisted pending rows while transport.SendEach is still executing, and cleans up on return!
	t.Run("InFlightDispatchTrackingAndCleanup", func(t *testing.T) {
		stores := simp.NewMemoryStores()
		reg, err := simp.RegisterDevice(ctx, stores.Devices, simp.RegisterDeviceInput{FcmToken: "inflight-tok"})
		if err != nil {
			t.Fatalf("RegisterDevice: %v", err)
		}
		devID := reg.Device.ID
		bt := &blockingInspectSmsTransport{
			enteredCh: make(chan struct{}),
			releaseCh: make(chan struct{}),
		}
		sender, err := simp.NewSender(simp.SenderConfig{
			Stores:       stores,
			ServerSecret: "inflight-sec",
			SmsTransport: bt,
		})
		if err != nil {
			t.Fatalf("NewSender: %v", err)
		}

		doneCh := make(chan *simp.SendSMSResult, 1)
		errCh := make(chan error, 1)
		go func() {
			res, sErr := sender.SendSMS(ctx, simp.SendSMSInput{
				DeviceID:   devID,
				Message:    "in-flight-check",
				Recipients: []string{"+15556300001", "+15556300002"},
			})
			if sErr != nil {
				errCh <- sErr
				return
			}
			doneCh <- res
		}()

		<-bt.enteredCh
		if !simp.HasActiveSmsDispatch(devID) {
			close(bt.releaseCh)
			t.Fatal("expected HasActiveSmsDispatch(devID) == true while SendEach is in flight")
		}
		page, err := stores.Sms.ListByDevice(ctx, devID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 10})
		if err != nil || len(page.Data) != 2 {
			close(bt.releaseCh)
			t.Fatalf("expected 2 persisted in-flight rows, got len=%d err=%v", len(page.Data), err)
		}
		for _, m := range page.Data {
			if !simp.IsSmsDispatchInFlight(m.ID) {
				close(bt.releaseCh)
				t.Fatalf("expected IsSmsDispatchInFlight(%s) == true while SendEach is in flight", m.ID)
			}
		}
		close(bt.releaseCh)

		var res *simp.SendSMSResult
		select {
		case sErr := <-errCh:
			t.Fatalf("SendSMS failed: %v", sErr)
		case res = <-doneCh:
		}
		if simp.HasActiveSmsDispatch(devID) {
			t.Fatal("expected HasActiveSmsDispatch(devID) == false after SendSMS returned")
		}
		for _, id := range res.SmsIDs {
			if simp.IsSmsDispatchInFlight(id) {
				t.Fatalf("expected IsSmsDispatchInFlight(%s) == false after SendSMS returned", id)
			}
		}
	})

	// 4. PostgreSQL multi-chunk CreateBatchWithMessages atomic rollback (chunk 1 of 250 rows + chunk 2 failing row -> 0 rows committed!).
	t.Run("PostgresAtomicCreateBatchWithMessagesRollback", func(t *testing.T) {
		pool := openIsolatedGatewayPostgresSchemaPool(t, "simp_gw_atomic_batch_rollback_test")
		pgStores := postgres.NewStores(pool)
		reg, err := simp.RegisterDevice(ctx, pgStores.Devices, simp.RegisterDeviceInput{FcmToken: "pg-atomic-rb-tok"})
		if err != nil {
			t.Fatalf("RegisterDevice: %v", err)
		}
		devID := reg.Device.ID

		// 300 messages (chunk 1 = 250 valid rows; chunk 2 row #275 has an unreferenced FK device_id UUID so chunk 2 fails inside the tx!).
		missingDeviceID := simp.NewUUID()
		msgs := make([]simp.NewSms, 300)
		msgText := "pg-atomic-chunk-test"
		now := time.Now().UTC()
		for i := 0; i < 300; i++ {
			rec := fmt.Sprintf("+1555640%04d", i)
			targetDev := devID
			if i == 275 {
				targetDev = missingDeviceID // triggers FK violation in chunk 2 after chunk 1 already inserted 250 rows in tx!
			}
			mCopy := msgText
			tCopy := now
			msgs[i] = simp.NewSms{
				DeviceID:    targetDev,
				Message:     &mCopy,
				Type:        "SENT",
				Recipient:   &rec,
				Status:      "pending",
				RequestedAt: &tCopy,
			}
		}
		cnt := 300
		creator := pgStores.Sms.(simp.BatchWithMessagesCreator)
		if _, _, err := creator.CreateBatchWithMessages(ctx, simp.NewSmsBatch{
			DeviceID:       devID,
			Message:        &msgText,
			RecipientCount: &cnt,
		}, msgs); err == nil {
			t.Fatal("expected FK failure on row 275 in chunk 2 of CreateBatchWithMessages")
		}

		var batchRows, smsRows int
		if err := pool.QueryRow(ctx, `SELECT COUNT(*) FROM sms_batches`).Scan(&batchRows); err != nil {
			t.Fatalf("count sms_batches: %v", err)
		}
		if err := pool.QueryRow(ctx, `SELECT COUNT(*) FROM sms`).Scan(&smsRows); err != nil {
			t.Fatalf("count sms: %v", err)
		}
		if batchRows != 0 || smsRows != 0 {
			t.Fatalf("expected atomic rollback (0 sms_batches, 0 sms), got sms_batches=%d sms=%d", batchRows, smsRows)
		}
	})

	// 5. Transient SmsStore fault during Complete(status: "failed"): Complete returns error (no premature ack),
	//    and once the fault clears, reconciliation repairs the Sms to failed / COMMAND_FAILED even without replay.
	t.Run("TransientDbFaultOnFailedCommandWithholdsAckAndReconciles", func(t *testing.T) {
		memStores := simp.NewMemoryStores()
		faultySms := &failOnceTransitionSmsStore{SmsStore: memStores.Sms}
		gw, err := gateway.New(gateway.Config{
			Stores: simp.Stores{
				Devices:  memStores.Devices,
				Sms:      faultySms,
				Webhooks: memStores.Webhooks,
			},
			State:        simp.NewMemoryStateStore(),
			ServerSecret: "go-cmd-fail-fault-secret",
			Fcm: simp.FcmConfig{
				ProjectID: "go-cmd-fail-fault",
				SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
					return simp.FcmResponseItem{Success: true, MessageID: "w"}, nil
				},
			},
		})
		if err != nil {
			t.Fatalf("gateway.New: %v", err)
		}
		defer gw.Close()
		ts := httptest.NewServer(gw)
		defer ts.Close()

		adminCli, err := client.New(client.Options{
			URL:        ts.URL,
			Secret:     "go-cmd-fail-fault-secret",
			HTTPClient: ts.Client(),
		})
		if err != nil {
			t.Fatalf("client.New: %v", err)
		}
		enr, err := gw.Control.Enrollment(ctx, []simp.Scope{simp.ScopeSMS}, nil)
		if err != nil {
			t.Fatalf("Enrollment: %v", err)
		}
		consumed, err := gw.Control.ConsumeEnrollment(ctx, enr.Token)
		if err != nil {
			t.Fatalf("ConsumeEnrollment: %v", err)
		}
		reg, err := gw.Control.Register(ctx, simp.RegisterDeviceInput{FcmToken: "fault-tok"}, consumed.Scopes)
		if err != nil {
			t.Fatalf("Register: %v", err)
		}
		devID := reg.Device.ID

		sendRes, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
			Recipients: []string{"+15559990001"},
			Message:    "fail-command-during-db-blip",
		})
		if err != nil {
			t.Fatalf("SendSMS: %v", err)
		}
		cmdID := sendRes.Fcm.Responses[0].MessageID
		smsID := sendRes.SmsIDs[0]

		// Inject one-shot transient SmsStore fault when device reports status: "failed".
		faultySms.failNextTransition.Store(true)
		errMsg := "SIM_NOT_READY"
		if _, cErr := gw.Control.Complete(ctx, devID, simp.ResultInput{
			CommandID: cmdID,
			Status:    "failed",
			Error:     &errMsg,
		}); cErr == nil {
			t.Fatal("expected Complete(status=failed) to propagate transient SmsStore error instead of silently acking")
		}

		// Fault automatically cleared after 1 failure; verify GET /sms/:id immediately reconciles COMMAND_FAILED even without phone replay!
		gotSms, err := adminCli.GetSMS(ctx, devID, smsID)
		if err != nil {
			t.Fatalf("GetSMS after fault cleared: %v", err)
		}
		if gotSms.Status != "failed" || gotSms.ErrorCode == nil || *gotSms.ErrorCode != "COMMAND_FAILED" {
			t.Fatalf("expected Sms repaired to failed / COMMAND_FAILED, got %+v", gotSms)
		}
		gotBatch, err := adminCli.GetSmsBatch(ctx, devID, sendRes.SmsBatchID)
		if err != nil {
			t.Fatalf("GetSmsBatch: %v", err)
		}
		if gotBatch.Batch.Status != "failed" || gotBatch.Batch.FailureCount != 1 {
			t.Fatalf("expected SmsBatch rolled up to failed (failureCount=1), got %+v", gotBatch.Batch)
		}
	})
}

type gwCutMode int32

const (
	gwCutPass          gwCutMode = 0
	gwCutEOF           gwCutMode = 1
	gwCutUnexpectedEOF gwCutMode = 2
)

type gwPostgresTCPCutProxy struct {
	ln                  net.Listener
	targetAddr          string
	mode                atomic.Int32
	skipClientReadsLeft atomic.Int32

	mu     sync.Mutex
	closed bool
	conns  map[net.Conn]struct{}
	wg     sync.WaitGroup
}

func startGwPostgresTCPCutProxy(t *testing.T, targetAddr string) *gwPostgresTCPCutProxy {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("net.Listen proxy: %v", err)
	}
	p := &gwPostgresTCPCutProxy{
		ln:         ln,
		targetAddr: targetAddr,
		conns:      make(map[net.Conn]struct{}),
	}
	p.wg.Add(1)
	go p.acceptLoop()
	t.Cleanup(p.Close)
	return p
}

func (p *gwPostgresTCPCutProxy) Addr() string {
	return p.ln.Addr().String()
}

func (p *gwPostgresTCPCutProxy) ArmCut(mode gwCutMode, skipClientReads int32) {
	p.skipClientReadsLeft.Store(skipClientReads)
	p.mode.Store(int32(mode))
}

func (p *gwPostgresTCPCutProxy) SetPass() {
	p.mode.Store(int32(gwCutPass))
	p.skipClientReadsLeft.Store(0)
}

func (p *gwPostgresTCPCutProxy) trackConn(c net.Conn) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		_ = c.Close()
		return false
	}
	p.conns[c] = struct{}{}
	return true
}

func (p *gwPostgresTCPCutProxy) untrackConn(c net.Conn) {
	p.mu.Lock()
	delete(p.conns, c)
	p.mu.Unlock()
}

func (p *gwPostgresTCPCutProxy) Close() {
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		p.wg.Wait()
		return
	}
	p.closed = true
	_ = p.ln.Close()
	for c := range p.conns {
		_ = c.Close()
	}
	clear(p.conns)
	p.mu.Unlock()
	p.wg.Wait()
}

func (p *gwPostgresTCPCutProxy) acceptLoop() {
	defer p.wg.Done()
	for {
		clientConn, err := p.ln.Accept()
		if err != nil {
			return
		}
		if !p.trackConn(clientConn) {
			continue
		}
		p.wg.Add(1)
		go p.handleConn(clientConn)
	}
}

func (p *gwPostgresTCPCutProxy) handleConn(clientConn net.Conn) {
	defer p.wg.Done()
	defer p.untrackConn(clientConn)

	pgConn, err := net.DialTimeout("tcp", p.targetAddr, 5*time.Second)
	if err != nil {
		_ = clientConn.Close()
		return
	}
	if !p.trackConn(pgConn) {
		_ = clientConn.Close()
		return
	}
	defer p.untrackConn(pgConn)

	var closeOnce sync.Once
	closeBoth := func() {
		closeOnce.Do(func() {
			_ = clientConn.Close()
			_ = pgConn.Close()
		})
	}
	defer closeBoth()

	var truncateNextReply atomic.Bool
	var pairWG sync.WaitGroup
	pairWG.Add(2)

	// Client (pgx) -> PostgreSQL
	go func() {
		defer pairWG.Done()
		buf := make([]byte, 32*1024)
		for {
			n, rErr := clientConn.Read(buf)
			if n > 0 {
				m := gwCutMode(p.mode.Load())
				if m != gwCutPass {
					rem := p.skipClientReadsLeft.Add(-1)
					if rem < 0 {
						if m == gwCutEOF {
							closeBoth()
							return
						}
						// gwCutUnexpectedEOF: forward client packet so PostgreSQL replies,
						// then let the server->client loop write strictly 2 header bytes before FIN!
						truncateNextReply.Store(true)
						_, _ = pgConn.Write(buf[:n])
						timer := time.AfterFunc(1500*time.Millisecond, closeBoth)
						defer timer.Stop()
						return
					}
				}
				if _, wErr := pgConn.Write(buf[:n]); wErr != nil {
					closeBoth()
					return
				}
			}
			if rErr != nil {
				closeBoth()
				return
			}
		}
	}()

	// PostgreSQL -> Client (pgx)
	go func() {
		defer pairWG.Done()
		defer closeBoth()
		buf := make([]byte, 32*1024)
		for {
			n, rErr := pgConn.Read(buf)
			if n > 0 {
				if truncateNextReply.Load() {
					// PostgreSQL wire frame headers are 5 bytes (1-byte tag + 4-byte length);
					// writing strictly 2 bytes + FIN forces io.ReadFull inside pgx to return io.ErrUnexpectedEOF!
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

type faultErrDeviceStore struct {
	simp.DeviceStore
	fault atomic.Pointer[error]
}

func (s *faultErrDeviceStore) GetByApiKeyHash(ctx context.Context, hash string) (*simp.Device, error) {
	if ep := s.fault.Load(); ep != nil && *ep != nil {
		return nil, *ep
	}
	return s.DeviceStore.GetByApiKeyHash(ctx, hash)
}

func (s *faultErrDeviceStore) GetByID(ctx context.Context, id string) (*simp.Device, error) {
	if ep := s.fault.Load(); ep != nil && *ep != nil {
		return nil, *ep
	}
	return s.DeviceStore.GetByID(ctx, id)
}

type faultErrStateStore struct {
	simp.StateStore
	fault atomic.Pointer[error]
}

func (s *faultErrStateStore) Transact(ctx context.Context, key string, mutate func(map[string]any) error) error {
	if ep := s.fault.Load(); ep != nil && *ep != nil {
		return *ep
	}
	return s.StateStore.Transact(ctx, key, mutate)
}

func (s *faultErrStateStore) Read(ctx context.Context, key string, view func(map[string]any) error) error {
	if ep := s.fault.Load(); ep != nil && *ep != nil {
		return *ep
	}
	return s.StateStore.Read(ctx, key, view)
}

type fallbackOnlyListByDeviceSmsStore struct {
	base simp.SmsStore
}

func (f *fallbackOnlyListByDeviceSmsStore) CreateBatch(ctx context.Context, input simp.NewSmsBatch) (*simp.SmsBatch, error) {
	return f.base.CreateBatch(ctx, input)
}
func (f *fallbackOnlyListByDeviceSmsStore) GetBatchByID(ctx context.Context, id string) (*simp.SmsBatch, error) {
	return f.base.GetBatchByID(ctx, id)
}
func (f *fallbackOnlyListByDeviceSmsStore) UpdateBatch(ctx context.Context, id string, input simp.SmsBatchUpdate) (*simp.SmsBatch, error) {
	return f.base.UpdateBatch(ctx, id, input)
}
func (f *fallbackOnlyListByDeviceSmsStore) Create(ctx context.Context, input simp.NewSms) (*simp.Sms, error) {
	return f.base.Create(ctx, input)
}
func (f *fallbackOnlyListByDeviceSmsStore) GetByID(ctx context.Context, id string) (*simp.Sms, error) {
	return f.base.GetByID(ctx, id)
}
func (f *fallbackOnlyListByDeviceSmsStore) Update(ctx context.Context, id string, input simp.SmsUpdate) (*simp.Sms, error) {
	return f.base.Update(ctx, id, input)
}
func (f *fallbackOnlyListByDeviceSmsStore) ListByDevice(ctx context.Context, deviceID string, opts simp.ListSmsOptions) (simp.Paginated[simp.Sms], error) {
	return f.base.ListByDevice(ctx, deviceID, opts)
}
func (f *fallbackOnlyListByDeviceSmsStore) ListForBatch(ctx context.Context, batchID string) ([]simp.Sms, error) {
	return f.base.ListForBatch(ctx, batchID)
}
func (f *fallbackOnlyListByDeviceSmsStore) SaveMedia(ctx context.Context, input simp.NewMedia) (simp.MmsAttachment, error) {
	return f.base.SaveMedia(ctx, input)
}
func (f *fallbackOnlyListByDeviceSmsStore) GetMedia(ctx context.Context, id string) (*simp.StoredMedia, error) {
	return f.base.GetMedia(ctx, id)
}
func (f *fallbackOnlyListByDeviceSmsStore) CreateBatchWithMessages(ctx context.Context, batch simp.NewSmsBatch, messages []simp.NewSms) (*simp.SmsBatch, []simp.Sms, error) {
	return f.base.(simp.BatchWithMessagesCreator).CreateBatchWithMessages(ctx, batch, messages)
}
func (f *fallbackOnlyListByDeviceSmsStore) TransitionSMSStatus(ctx context.Context, params simp.AtomicSmsStatusParams) (*simp.Sms, bool, error) {
	return f.base.(simp.AtomicSmsStatusStore).TransitionSMSStatus(ctx, params)
}

func TestStorageEOFSyntaxErrorsAndPostgresTCPCutNeverReturn400(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	// 1. Direct verification: io.EOF, io.ErrUnexpectedEOF, *json.SyntaxError, and *json.UnmarshalTypeError
	//    originating from Stores / StateStore ALWAYS return 500 {"success":false,"error":"Internal server error"}, NEVER 400!
	t.Run("StoreEOFSyntaxAndUnmarshalTypeErrorsAlwaysMapTo500", func(t *testing.T) {
		memStores := simp.NewMemoryStores()
		devFault := &faultErrDeviceStore{DeviceStore: memStores.Devices}
		stateFault := &faultErrStateStore{StateStore: simp.NewMemoryStateStore()}

		gw, err := gateway.New(gateway.Config{
			Stores: simp.Stores{
				Devices:  devFault,
				Sms:      memStores.Sms,
				Webhooks: memStores.Webhooks,
			},
			State:        stateFault,
			ServerSecret: "eof-store-secret",
			Fcm: simp.FcmConfig{
				ProjectID: "eof-store",
				SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
					return simp.FcmResponseItem{Success: true, MessageID: "w"}, nil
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
			Secret:     "eof-store-secret",
			HTTPClient: srv.Client(),
		})
		if err != nil {
			t.Fatalf("client.New: %v", err)
		}
		enr, err := adminCli.Enroll(ctx, simp.AllScopes)
		if err != nil {
			t.Fatalf("Enroll: %v", err)
		}
		reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "eof-tok"})
		if err != nil {
			t.Fatalf("Register: %v", err)
		}
		devID := reg.Device.ID
		pendingCmd, err := adminCli.SignalsStatus(ctx, devID, "eof-cmd-0", 0)
		if err != nil {
			t.Fatalf("SignalsStatus: %v", err)
		}

		var badSyntaxTarget map[string]any
		realSyntaxErr := json.Unmarshal([]byte("{bad"), &badSyntaxTarget)
		realTypeErr := json.Unmarshal([]byte("[1,2,3]"), &badSyntaxTarget)
		storageErrors := []error{
			io.EOF,
			fmt.Errorf("pgx read packet: %w", io.ErrUnexpectedEOF),
			realSyntaxErr,
			realTypeErr,
		}

		for _, injected := range storageErrors {
			eCopy := injected
			// (a) Fault during DeviceStore auth (affects receive-sms, WS /socket upgrade, results, events)
			devFault.fault.Store(&eCopy)
			stateFault.fault.Store(nil)

			wsURL := "ws" + strings.TrimPrefix(srv.URL, "http") + "/devices/" + devID + "/socket"
			wsHdr := http.Header{"x-api-key": []string{reg.ApiKey}}
			wsConn, wsResp, wsErr := websocket.DefaultDialer.DialContext(ctx, wsURL, wsHdr)
			if wsConn != nil {
				_ = wsConn.Close()
				t.Fatalf("expected WS upgrade failure on %v", injected)
			}
			if wsResp == nil {
				t.Fatalf("expected HTTP response on WS rejection for %v, got err=%v", injected, wsErr)
			}
			wsBody, _ := io.ReadAll(wsResp.Body)
			_ = wsResp.Body.Close()
			if wsResp.StatusCode != http.StatusInternalServerError {
				t.Fatalf("WS /socket upgrade with DB err %T (%v) returned status %d (%s), expected 500!",
					injected, injected, wsResp.StatusCode, string(wsBody))
			}

			for _, reqSpec := range []struct {
				path string
				body string
			}{
				{"/devices/" + devID + "/receive-sms", `{"sender":"+15550001","message":"hi"}`},
				{"/devices/" + devID + "/results", fmt.Sprintf(`{"commandId":%q,"status":"succeeded"}`, pendingCmd.ID)},
				{"/devices/" + devID + "/events", fmt.Sprintf(`{"id":%q,"type":"signals.status","data":{"collectedAt":1700000000000,"reason":"initial","battery":{"level":80},"network":{"connected":true},"sims":[]}}`, simp.NewUUID())},
			} {
				req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+reqSpec.path, strings.NewReader(reqSpec.body))
				req.Header.Set("Content-Type", "application/json")
				req.Header.Set("x-api-key", reg.ApiKey)
				resp, dErr := srv.Client().Do(req)
				if dErr != nil {
					t.Fatalf("POST %s: %v", reqSpec.path, dErr)
				}
				b, _ := io.ReadAll(resp.Body)
				_ = resp.Body.Close()
				if resp.StatusCode != http.StatusInternalServerError {
					t.Fatalf("POST %s with DeviceStore err %T (%v) returned %d (%s), expected 500!",
						reqSpec.path, injected, injected, resp.StatusCode, string(b))
				}
			}

			// (b) Fault inside StateStore after auth succeeds (POST /commands, POST /results, POST /events)
			devFault.fault.Store(nil)
			stateFault.fault.Store(&eCopy)
			for _, reqSpec := range []struct {
				path      string
				body      string
				serverSec bool
			}{
				{"/devices/" + devID + "/commands", fmt.Sprintf(`{"type":"signals.status","params":{},"idempotencyKey":%q}`, simp.NewUUID()), true},
				{"/devices/" + devID + "/results", fmt.Sprintf(`{"commandId":%q,"status":"succeeded"}`, pendingCmd.ID), false},
				{"/devices/" + devID + "/events", fmt.Sprintf(`{"id":%q,"type":"signals.status","data":{"collectedAt":1700000000000,"reason":"initial","battery":{"level":80},"network":{"connected":true},"sims":[]}}`, simp.NewUUID()), false},
			} {
				req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+reqSpec.path, strings.NewReader(reqSpec.body))
				req.Header.Set("Content-Type", "application/json")
				if reqSpec.serverSec {
					req.Header.Set("x-server-secret", "eof-store-secret")
				} else {
					req.Header.Set("x-api-key", reg.ApiKey)
				}
				resp, dErr := srv.Client().Do(req)
				if dErr != nil {
					t.Fatalf("POST %s: %v", reqSpec.path, dErr)
				}
				b, _ := io.ReadAll(resp.Body)
				_ = resp.Body.Close()
				if resp.StatusCode != http.StatusInternalServerError {
					t.Fatalf("POST %s with StateStore err %T (%v) returned %d (%s), expected 500!",
						reqSpec.path, injected, injected, resp.StatusCode, string(b))
				}
			}
		}
		devFault.fault.Store(nil)
		stateFault.fault.Store(nil)
	})

	// 2. Real TCP proxy in front of PostgreSQL cutting connections mid-request to produce
	//    genuine pgx io.EOF and io.ErrUnexpectedEOF (NOT pg_terminate_backend!).
	t.Run("RealPostgresTCPProxyCutProducesEOFAndNever400", func(t *testing.T) {
		dbURL := os.Getenv("SIMP_TEST_DATABASE_URL")
		if dbURL == "" {
			t.Skip("SIMP_TEST_DATABASE_URL is not set; skipping live PostgreSQL TCP cut test")
		}
		schemaName := "simp_gw_tcp_cut_no_400_test"
		directPool := openIsolatedGatewayPostgresSchemaPool(t, schemaName)

		parsedCfg, err := pgxpool.ParseConfig(dbURL)
		if err != nil {
			t.Fatalf("pgxpool.ParseConfig: %v", err)
		}
		targetAddr := net.JoinHostPort(parsedCfg.ConnConfig.Host, strconv.Itoa(int(parsedCfg.ConnConfig.Port)))
		proxy := startGwPostgresTCPCutProxy(t, targetAddr)

		u, err := url.Parse(dbURL)
		if err != nil {
			t.Fatalf("url.Parse(dbURL): %v", err)
		}
		u.Host = proxy.Addr()

		proxiedCfg, err := pgxpool.ParseConfig(u.String())
		if err != nil {
			t.Fatalf("pgxpool.ParseConfig proxied: %v", err)
		}
		proxiedCfg.MaxConns = 2
		if proxiedCfg.ConnConfig.RuntimeParams == nil {
			proxiedCfg.ConnConfig.RuntimeParams = make(map[string]string)
		}
		proxiedCfg.ConnConfig.RuntimeParams["search_path"] = schemaName + ",public"

		proxiedPool, err := pgxpool.NewWithConfig(ctx, proxiedCfg)
		if err != nil {
			t.Fatalf("pgxpool.NewWithConfig proxied: %v", err)
		}
		t.Cleanup(proxiedPool.Close)

		if err := proxiedPool.Ping(ctx); err != nil {
			t.Fatalf("proxiedPool.Ping: %v", err)
		}

		// Prove directly on proxiedPool that gwCutEOF produces raw io.EOF inside pgx
		// and gwCutUnexpectedEOF produces raw io.ErrUnexpectedEOF inside pgx!
		proxy.ArmCut(gwCutEOF, 0)
		var dummy int
		eofErr := proxiedPool.QueryRow(ctx, `SELECT 1`).Scan(&dummy)
		proxy.SetPass()
		if eofErr == nil || (!errors.Is(eofErr, io.EOF) && !errors.Is(eofErr, io.ErrUnexpectedEOF)) {
			t.Fatalf("expected raw io.EOF / io.ErrUnexpectedEOF from pgx through TCP cut proxy, got %v", eofErr)
		}
		if err := proxiedPool.Ping(ctx); err != nil {
			t.Fatalf("proxiedPool.Ping recovery 1: %v", err)
		}

		proxy.ArmCut(gwCutUnexpectedEOF, 0)
		ueofErr := proxiedPool.QueryRow(ctx, `SELECT 1`).Scan(&dummy)
		proxy.SetPass()
		if ueofErr == nil || !errors.Is(ueofErr, io.ErrUnexpectedEOF) {
			t.Fatalf("expected raw io.ErrUnexpectedEOF from pgx through TCP cut proxy, got %v", ueofErr)
		}
		if err := proxiedPool.Ping(ctx); err != nil {
			t.Fatalf("proxiedPool.Ping recovery 2: %v", err)
		}

		gw, err := gateway.New(gateway.Config{
			Stores:       postgres.NewStores(proxiedPool),
			State:        postgres.NewStateStore(proxiedPool),
			ServerSecret: "pg-tcp-cut-secret",
			Fcm: simp.FcmConfig{
				ProjectID: "pg-tcp-cut",
				SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
					return simp.FcmResponseItem{Success: true, MessageID: "pg-tcp-wake"}, nil
				},
			},
		})
		if err != nil {
			t.Fatalf("gateway.New: %v", err)
		}
		srv := httptest.NewServer(gw)
		defer srv.Close()
		defer gw.Close()

		// Use a direct setup client against directPool-backed Control/Stores via HTTP while proxy is in pass mode.
		adminCli, err := client.New(client.Options{
			URL:        srv.URL,
			Secret:     "pg-tcp-cut-secret",
			HTTPClient: srv.Client(),
		})
		if err != nil {
			t.Fatalf("client.New: %v", err)
		}
		enr, err := adminCli.Enroll(ctx, simp.AllScopes)
		if err != nil {
			t.Fatalf("Enroll: %v", err)
		}
		reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "pg-tcp-cut-fcm"})
		if err != nil {
			t.Fatalf("RegisterDeviceWithToken: %v", err)
		}
		devID := reg.Device.ID

		// Prepare dedicated pending commands on directPool so POST /results always targets a real pending command.
		directControl := simp.NewControlPlane(postgres.NewDeviceStore(directPool), postgres.NewStateStore(directPool))

		doPost := func(path, rawBody string, useServerSecret bool) (int, string) {
			req, rErr := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+path, strings.NewReader(rawBody))
			if rErr != nil {
				t.Fatalf("NewRequest POST %s: %v", path, rErr)
			}
			req.Header.Set("Content-Type", "application/json")
			if useServerSecret {
				req.Header.Set("x-server-secret", "pg-tcp-cut-secret")
			} else {
				req.Header.Set("x-api-key", reg.ApiKey)
			}
			resp, dErr := srv.Client().Do(req)
			if dErr != nil {
				t.Fatalf("Do POST %s: %v", path, dErr)
			}
			b, _ := io.ReadAll(resp.Body)
			_ = resp.Body.Close()
			return resp.StatusCode, string(b)
		}

		assertErrBody500 := func(endpoint string, mode gwCutMode, skip int32, status int, body string) {
			t.Helper()
			if status == http.StatusBadRequest || status == http.StatusForbidden {
				t.Fatalf("FATAL: %s (mode=%d skip=%d) returned HTTP %d (%s) — NEVER allowed on Postgres TCP drop!",
					endpoint, mode, skip, status, body)
			}
			if status != http.StatusInternalServerError {
				t.Fatalf("%s (mode=%d skip=%d): expected 500 Internal Server Error, got %d (%s)",
					endpoint, mode, skip, status, body)
			}
			var parsed map[string]any
			if uErr := json.Unmarshal([]byte(body), &parsed); uErr != nil {
				t.Fatalf("%s 500 body not valid JSON (%q): %v", endpoint, body, uErr)
			}
			if parsed["success"] != false || parsed["error"] != "Internal server error" {
				t.Fatalf("%s 500 unexpected JSON body: %s", endpoint, body)
			}
		}

		for _, mode := range []gwCutMode{gwCutEOF, gwCutUnexpectedEOF} {
			for skip := int32(0); skip <= 4; skip++ {
				// 1) POST /devices/{id}/receive-sms
				proxy.SetPass()
				_ = proxiedPool.Ping(ctx)
				proxy.ArmCut(mode, skip)
				code, body := doPost(
					"/devices/"+devID+"/receive-sms",
					fmt.Sprintf(`{"smsId":%q,"sender":"+15551230001","message":"tcp-cut-rx"}`, simp.NewUUID()),
					false,
				)
				proxy.SetPass()
				if skip == 0 || code != http.StatusOK {
					assertErrBody500("POST /receive-sms", mode, skip, code, body)
				}

				// 2) GET /devices/{id}/socket (WebSocket upgrade)
				_ = proxiedPool.Ping(ctx)
				proxy.ArmCut(mode, skip)
				wsURL := "ws" + strings.TrimPrefix(srv.URL, "http") + "/devices/" + devID + "/socket"
				wsConn, wsResp, _ := websocket.DefaultDialer.DialContext(ctx, wsURL, http.Header{"x-api-key": []string{reg.ApiKey}})
				proxy.SetPass()
				if wsConn != nil {
					_ = wsConn.Close()
					if skip == 0 {
						t.Fatalf("GET /socket unexpectedly upgraded at skip=0 mode=%d", mode)
					}
				} else {
					if wsResp == nil {
						t.Fatalf("GET /socket mode=%d skip=%d nil HTTP response", mode, skip)
					}
					wsBody, _ := io.ReadAll(wsResp.Body)
					_ = wsResp.Body.Close()
					assertErrBody500("GET /socket", mode, skip, wsResp.StatusCode, string(wsBody))
				}

				// 3) POST /devices/{id}/commands
				_ = proxiedPool.Ping(ctx)
				proxy.ArmCut(mode, skip)
				code, body = doPost(
					"/devices/"+devID+"/commands",
					fmt.Sprintf(`{"type":"signals.status","params":{},"idempotencyKey":%q}`, simp.NewUUID()),
					true,
				)
				proxy.SetPass()
				if skip == 0 || code != http.StatusAccepted {
					assertErrBody500("POST /commands", mode, skip, code, body)
				}

				// 4) POST /devices/{id}/results
				cmdForRes, cErr := directControl.Submit(ctx, devID, simp.CommandInput{
					Type:           "signals.status",
					Params:         map[string]any{},
					IdempotencyKey: "res-prep-" + simp.NewUUID(),
				})
				if cErr != nil {
					t.Fatalf("prep Submit: %v", cErr)
				}
				_ = proxiedPool.Ping(ctx)
				proxy.ArmCut(mode, skip)
				code, body = doPost(
					"/devices/"+devID+"/results",
					fmt.Sprintf(`{"commandId":%q,"status":"succeeded","result":{"ok":true}}`, cmdForRes.ID),
					false,
				)
				proxy.SetPass()
				if skip == 0 || code != http.StatusOK {
					assertErrBody500("POST /results", mode, skip, code, body)
				}

				// 5) POST /devices/{id}/events
				_ = proxiedPool.Ping(ctx)
				proxy.ArmCut(mode, skip)
				code, body = doPost(
					"/devices/"+devID+"/events",
					fmt.Sprintf(`{"id":%q,"type":"signals.status","data":{"collectedAt":1700000000000,"reason":"initial","battery":{"level":85},"network":{"connected":true},"sims":[]}}`, simp.NewUUID()),
					false,
				)
				proxy.SetPass()
				if skip == 0 || code != http.StatusOK {
					assertErrBody500("POST /events", mode, skip, code, body)
				}
			}
		}

		// Restore pass mode and verify genuinely malformed / empty HTTP JSON bodies STILL return
		// 400 {"success":false,"error":"Invalid JSON"} across all 4 POST JSON endpoints!
		proxy.SetPass()
		if err := proxiedPool.Ping(ctx); err != nil {
			t.Fatalf("proxiedPool.Ping final: %v", err)
		}
		malformedPayloads := []string{
			"",
			"   \n\t  ",
			"{bad",
			`{"unterminated": "str`,
			"[1, 2, 3]",
			"12345",
			`"just-a-string"`,
			`{"a":1}{"b":2}`,
		}
		malformedEndpoints := []struct {
			path      string
			serverSec bool
		}{
			{"/devices/" + devID + "/commands", true},
			{"/devices/" + devID + "/results", false},
			{"/devices/" + devID + "/events", false},
			{"/devices/" + devID + "/receive-sms", false},
		}
		for _, ep := range malformedEndpoints {
			for _, bad := range malformedPayloads {
				code, body := doPost(ep.path, bad, ep.serverSec)
				if code != http.StatusBadRequest {
					t.Fatalf("POST %s with malformed JSON %q returned %d (%s), expected 400!",
						ep.path, bad, code, body)
				}
				var parsed map[string]any
				if uErr := json.Unmarshal([]byte(body), &parsed); uErr != nil {
					t.Fatalf("POST %s 400 body invalid JSON %q: %v", ep.path, body, uErr)
				}
				if parsed["success"] != false || parsed["error"] != "Invalid JSON" {
					t.Fatalf("POST %s with malformed JSON %q returned %s, expected {\"success\":false,\"error\":\"Invalid JSON\"}",
						ep.path, bad, body)
				}
			}
		}
	})
}

func runOrphanSweepPast500QueuedCommandsSuite(t *testing.T, stores simp.Stores, state simp.StateStore) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()

	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "orphan-530-keyset-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "orphan-530-keyset",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "wake-530"}, nil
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
		Secret:     "orphan-530-keyset-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "orphan-530-fcm"})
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
		DeliveryURL:   "https://example.com/orphan-530-hook",
		SigningSecret: "orphan-530-wh-secret",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	// 1. Queue 500 valid sms.send commands (#1..#500) on the offline device.
	bulkEntries := make([]simp.BulkSMSMessageInput, 500)
	for i := range bulkEntries {
		bulkEntries[i] = simp.BulkSMSMessageInput{
			Message:    fmt.Sprintf("offline-queued-500-%d", i),
			Recipients: []string{fmt.Sprintf("+1555910%04d", i)},
		}
	}
	queuedRes, err := adminCli.SendBulkSMS(ctx, devID, simp.SendBulkSMSInput{
		MessageTemplate: "offline-queued-500",
		Messages:        bulkEntries,
	})
	if err != nil || len(queuedRes.SmsIDs) != 500 {
		t.Fatalf("SendBulkSMS 500 failed: res=%+v err=%v", queuedRes, err)
	}

	// Ensure #501..#530 sort AFTER #1..#500 in created_at ASC so keyset pagination MUST traverse past all 500 valid rows!
	time.Sleep(10 * time.Millisecond)
	fakeNow.Store(time.Now().UnixMilli())

	// 2. Persist 30 orphaned pending SENT SMS rows (#501..#530) with NO commands in ControlPlane.
	const orphanCount = 30
	orphanMsg := "interrupted-orphan-past-500"
	reqAt := time.UnixMilli(fakeNow.Load()).UTC()
	orphanInputs := make([]simp.NewSms, orphanCount)
	for i := 0; i < orphanCount; i++ {
		rec := fmt.Sprintf("+1555920%04d", i)
		mCopy := orphanMsg
		tCopy := reqAt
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
		t.Fatalf("CreateBatchWithMessages 30 orphans: len=%d err=%v", len(createdOrphans), err)
	}

	// 3. Advance clock +5000ms (> 2000ms orphan grace window, well below command TTL) and trigger ONE reconciliation pass!
	fakeNow.Add(5000)

	gotOrphanBatch, err := adminCli.GetSmsBatch(ctx, devID, orphanBatch.ID)
	if err != nil {
		t.Fatalf("GetSmsBatch(orphanBatch) single pass: %v", err)
	}
	if gotOrphanBatch.Batch.Status != "failed" || gotOrphanBatch.Batch.FailureCount != orphanCount || gotOrphanBatch.Batch.SuccessCount != 0 {
		t.Fatalf("expected all %d orphans (#501..#530) reconciled to failed in a single pass, got batch=%+v",
			orphanCount, gotOrphanBatch.Batch)
	}
	for i, m := range gotOrphanBatch.Messages {
		if m.Status != "failed" || m.ErrorCode == nil || *m.ErrorCode != "DISPATCH_INTERRUPTED" {
			t.Fatalf("orphan[%d] (%s) not transitioned to DISPATCH_INTERRUPTED in single pass: %+v", i, m.ID, m)
		}
	}

	// 4. Verify all 500 command-backed rows (#1..#500) stayed pending and all 500 commands remain pending for the offline phone!
	gotQueuedBatch, err := adminCli.GetSmsBatch(ctx, devID, queuedRes.SmsBatchID)
	if err != nil {
		t.Fatalf("GetSmsBatch(queuedBatch): %v", err)
	}
	if gotQueuedBatch.Batch.Status != "pending" || gotQueuedBatch.Batch.FailureCount != 0 || len(gotQueuedBatch.Messages) != 500 {
		t.Fatalf("expected all 500 command-backed rows to stay pending, got batch=%+v len=%d",
			gotQueuedBatch.Batch, len(gotQueuedBatch.Messages))
	}
	for i, m := range gotQueuedBatch.Messages {
		if m.Status != "pending" || m.ErrorCode != nil {
			t.Fatalf("command-backed row[%d] (%s) falsely marked failed: %+v", i, m.ID, m)
		}
	}

	var pendingDeliveries []simp.CommandDelivery
	if err := devCli.Request(ctx, http.MethodGet, "devices/"+devID+"/commands", nil, nil, &pendingDeliveries); err != nil {
		t.Fatalf("device GET /commands: %v", err)
	}
	if len(pendingDeliveries) != 500 {
		t.Fatalf("expected 500 pending commands still queued for device, got %d", len(pendingDeliveries))
	}

	notifs, err := adminCli.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageFailed,
		Page:                  1,
		Limit:                 100,
	})
	if err != nil || notifs.Meta.Total != orphanCount {
		t.Fatalf("expected strictly %d message.failed webhooks (only for orphans #501..#530), got %+v err=%v",
			orphanCount, notifs, err)
	}
}

func TestOrphanSweepKeysetPaginationPast500QueuedCommands(t *testing.T) {
	t.Run("MemoryCursorLister", func(t *testing.T) {
		runOrphanSweepPast500QueuedCommandsSuite(t, simp.NewMemoryStores(), simp.NewMemoryStateStore())
	})
	t.Run("FallbackListByDeviceWithoutStaleLister", func(t *testing.T) {
		mem := simp.NewMemoryStores()
		fallbackStores := simp.Stores{
			Devices:  mem.Devices,
			Sms:      &fallbackOnlyListByDeviceSmsStore{base: mem.Sms},
			Webhooks: mem.Webhooks,
		}
		runOrphanSweepPast500QueuedCommandsSuite(t, fallbackStores, simp.NewMemoryStateStore())
	})
	t.Run("PostgresCursorLister", func(t *testing.T) {
		pool := openIsolatedGatewayPostgresSchemaPool(t, "simp_gw_orphan_keyset_530_test")
		runOrphanSweepPast500QueuedCommandsSuite(t, postgres.NewStores(pool), postgres.NewStateStore(pool))
	})
}

type lostCommitDeviceStateStore struct {
	base simp.StateStore

	mu                          sync.Mutex
	targetDeviceKey             string
	commitThenFailOnce          bool
	commitThenFailAndBlockReads int
	failBeforeCommitOnce        bool
}

func (s *lostCommitDeviceStateStore) shouldIntercept(key string) (mode string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.targetDeviceKey != "" && key != s.targetDeviceKey {
		return ""
	}
	if s.failBeforeCommitOnce {
		s.failBeforeCommitOnce = false
		return "before"
	}
	if s.commitThenFailOnce {
		s.commitThenFailOnce = false
		return "after"
	}
	if s.commitThenFailAndBlockReads > 0 {
		s.commitThenFailAndBlockReads--
		return "block"
	}
	return ""
}

func (s *lostCommitDeviceStateStore) Transact(ctx context.Context, key string, mutate func(map[string]any) error) error {
	s.mu.Lock()
	matchKey := s.targetDeviceKey == "" || key == s.targetDeviceKey
	if matchKey && s.failBeforeCommitOnce {
		s.failBeforeCommitOnce = false
		s.mu.Unlock()
		return io.ErrUnexpectedEOF
	}
	if matchKey && s.commitThenFailOnce {
		s.commitThenFailOnce = false
		// If commitThenFailAndBlockReads is set, subsequent recovery checks will also fail.
		s.mu.Unlock()
		if err := s.base.Transact(ctx, key, mutate); err != nil {
			return err
		}
		return io.ErrUnexpectedEOF
	}
	if matchKey && s.commitThenFailAndBlockReads > 0 {
		s.commitThenFailAndBlockReads--
		s.mu.Unlock()
		return io.ErrUnexpectedEOF
	}
	s.mu.Unlock()
	return s.base.Transact(ctx, key, mutate)
}

func (s *lostCommitDeviceStateStore) Read(ctx context.Context, key string, view func(map[string]any) error) error {
	return s.base.Read(ctx, key, view)
}

type failCountWebhookStore struct {
	simp.WebhookStore
	failCreateRemaining atomic.Int32
}

func (f *failCountWebhookStore) CreateNotification(ctx context.Context, input simp.NewWebhookNotification) (*simp.WebhookNotification, error) {
	for {
		cur := f.failCreateRemaining.Load()
		if cur <= 0 {
			break
		}
		if f.failCreateRemaining.CompareAndSwap(cur, cur-1) {
			return nil, errors.New("simulated webhook_notifications insert failure")
		}
	}
	return f.WebhookStore.CreateNotification(ctx, input)
}

func TestGatewayCommandIdempotencyLostCommitAndRingEviction(t *testing.T) {
	runSuite := func(t *testing.T, stores simp.Stores, baseState simp.StateStore) {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
		defer cancel()

		faultState := &lostCommitDeviceStateStore{base: baseState}
		var wakes atomic.Int32
		gw, err := gateway.New(gateway.Config{
			Stores:       stores,
			State:        faultState,
			ServerSecret: "idem-evict-secret",
			Fcm: simp.FcmConfig{
				ProjectID: "idem-evict",
				SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
					wakes.Add(1)
					return simp.FcmResponseItem{Success: true, MessageID: "wake-idem"}, nil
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
			Secret:     "idem-evict-secret",
			HTTPClient: srv.Client(),
		})
		if err != nil {
			t.Fatalf("admin client.New: %v", err)
		}
		enr, err := adminCli.Enroll(ctx, simp.AllScopes)
		if err != nil {
			t.Fatalf("Enroll: %v", err)
		}
		reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "idem-fcm-tok"})
		if err != nil {
			t.Fatalf("RegisterDeviceWithToken: %v", err)
		}
		devID := reg.Device.ID
		faultState.mu.Lock()
		faultState.targetDeviceKey = "device:" + simp.CanonicalID(devID)
		faultState.mu.Unlock()

		devCli, err := client.New(client.Options{
			URL:          srv.URL,
			DeviceAPIKey: reg.ApiKey,
			HTTPClient:   srv.Client(),
		})
		if err != nil {
			t.Fatalf("dev client.New: %v", err)
		}

		postCommandRaw := func(body map[string]any) (int, string, *simp.CommandRecord) {
			rawReqBytes, _ := json.Marshal(body)
			req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/devices/"+devID+"/commands", bytes.NewReader(rawReqBytes))
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("x-server-secret", "idem-evict-secret")
			resp, dErr := srv.Client().Do(req)
			if dErr != nil {
				t.Fatalf("POST /commands: %v", dErr)
			}
			rawResp, _ := io.ReadAll(resp.Body)
			_ = resp.Body.Close()
			var env struct {
				Data *simp.CommandRecord `json:"data"`
			}
			_ = json.Unmarshal(rawResp, &env)
			return resp.StatusCode, string(rawResp), env.Data
		}

		// 1. Lost COMMIT reply where immediate locked read-only check succeeds -> inline 202 Accepted recovery!
		faultState.mu.Lock()
		faultState.commitThenFailOnce = true
		faultState.mu.Unlock()
		wakesBefore := wakes.Load()
		code, rawBody, inlineRec := postCommandRaw(map[string]any{
			"type":           "voice.dial",
			"params":         map[string]any{"number": "+48500100100", "mode": "raw"},
			"idempotencyKey": "inline-recover-voice-1",
		})
		if code != http.StatusAccepted || inlineRec == nil || inlineRec.Status != "pending" {
			t.Fatalf("expected inline 202 Accepted recovery after lost COMMIT reply, got %d (%s)", code, rawBody)
		}
		if wakes.Load() <= wakesBefore {
			t.Fatal("expected inline recovered pending command to trigger FCM wake")
		}
		if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
			"commandId": inlineRec.ID,
			"status":    "succeeded",
		}, nil); err != nil {
			t.Fatalf("complete inlineRec: %v", err)
		}

		// 2. Pre-COMMIT failure rolls back newly created idempotency key when locked check confirms command did not commit.
		faultState.mu.Lock()
		faultState.failBeforeCommitOnce = true
		faultState.mu.Unlock()
		code, _, _ = postCommandRaw(map[string]any{
			"type":           "voice.dial",
			"params":         map[string]any{"number": "+48500100111", "mode": "raw"},
			"idempotencyKey": "pre-commit-rollback-key",
		})
		if code != http.StatusInternalServerError {
			t.Fatalf("expected 500 on pre-commit failure, got %d", code)
		}
		code, rawBody, afterRollbackRec := postCommandRaw(map[string]any{
			"type":           "voice.dial",
			"params":         map[string]any{"number": "+48500100222", "mode": "raw"},
			"idempotencyKey": "pre-commit-rollback-key",
		})
		if code != http.StatusAccepted || afterRollbackRec == nil {
			t.Fatalf("expected rolled-back idempotency key to accept new params cleanly, got %d (%s)", code, rawBody)
		}
		if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
			"commandId": afterRollbackRec.ID,
			"status":    "succeeded",
		}, nil); err != nil {
			t.Fatalf("complete afterRollbackRec: %v", err)
		}

		// 3. Lost COMMIT reply + brief DB outage (returning 500), followed by command completion + 120 completed
		//    commands evicting Command A from s.Commands, followed by retry with same idempotencyKey
		//    for BOTH voice.dial and sms.send!
		smsIDForCmd := simp.NewUUID()
		smsBatchIDForCmd := simp.NewUUID()
		cases := []struct {
			name         string
			cmdType      string
			idemKey      string
			params       map[string]any
			conflictBody map[string]any
		}{
			{
				name:    "voice.dial",
				cmdType: "voice.dial",
				idemKey: "evicted-lost-commit-voice",
				params:  map[string]any{"number": "+48500200300", "mode": "raw"},
				conflictBody: map[string]any{
					"type":           "voice.dial",
					"params":         map[string]any{"number": "+48500200999", "mode": "raw"},
					"idempotencyKey": "evicted-lost-commit-voice",
				},
			},
			{
				name:    "sms.send",
				cmdType: "sms.send",
				idemKey: "evicted-lost-commit-sms",
				params: map[string]any{
					"smsId":      smsIDForCmd,
					"smsBatchId": smsBatchIDForCmd,
					"message":    "evict-me-safely",
					"recipients": []any{"+48500300400"},
				},
				conflictBody: map[string]any{
					"type": "sms.send",
					"params": map[string]any{
						"smsId":      smsIDForCmd,
						"smsBatchId": smsBatchIDForCmd,
						"message":    "different-message-conflict",
						"recipients": []any{"+48500300400"},
					},
					"idempotencyKey": "evicted-lost-commit-sms",
				},
			},
		}

		for _, tc := range cases {
			faultState.mu.Lock()
			faultState.commitThenFailOnce = true
			faultState.commitThenFailAndBlockReads = 2 // block both locked recovery attempts so caller receives HTTP 500
			faultState.mu.Unlock()

			code, rawBody, _ := postCommandRaw(map[string]any{
				"type":           tc.cmdType,
				"params":         tc.params,
				"idempotencyKey": tc.idemKey,
			})
			if code != http.StatusInternalServerError {
				t.Fatalf("%s: expected 500 when COMMIT reply lost and recovery check blocked, got %d (%s)", tc.name, code, rawBody)
			}

			// Phone pulls pending commands, finds committed Command A, and reports succeeded.
			var pending []simp.CommandDelivery
			if err := devCli.Request(ctx, http.MethodGet, "devices/"+devID+"/commands", nil, nil, &pending); err != nil {
				t.Fatalf("%s: GET /commands: %v", tc.name, err)
			}
			if len(pending) != 1 {
				t.Fatalf("%s: expected 1 committed pending command on device, got %d", tc.name, len(pending))
			}
			decodedCmd, err := simp.VerifyCommandDelivery(pending[0], simp.HashApiKey(reg.ApiKey))
			if err != nil {
				t.Fatalf("%s: VerifyCommandDelivery: %v", tc.name, err)
			}
			origID := decodedCmd.ID
			if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
				"commandId": origID,
				"status":    "succeeded",
				"result":    map[string]any{"dispatched": true},
			}, nil); err != nil {
				t.Fatalf("%s: POST /results Command A: %v", tc.name, err)
			}

			// Complete 120 more commands to evict Command A completely out of s.Commands (100-completed ring).
			for i := 0; i < 120; i++ {
				fillerKey := fmt.Sprintf("filler-%s-%d", tc.name, i)
				cCode, cBody, fillerRec := postCommandRaw(map[string]any{
					"type":           "signals.status",
					"params":         map[string]any{},
					"idempotencyKey": fillerKey,
				})
				if cCode != http.StatusAccepted || fillerRec == nil {
					t.Fatalf("%s: filler %d submit failed: %d (%s)", tc.name, i, cCode, cBody)
				}
				if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
					"commandId": fillerRec.ID,
					"status":    "succeeded",
				}, nil); err != nil {
					t.Fatalf("%s: filler %d complete failed: %v", tc.name, i, err)
				}
			}

			// Confirm Command A is evicted from s.Commands (GET /commands/{origID} -> 404).
			var evictedLookup simp.CommandRecord
			lookupErr := adminCli.Request(ctx, http.MethodGet, "devices/"+devID+"/commands/"+origID, nil, nil, &evictedLookup)
			var cliErr *client.ClientError
			if !errors.As(lookupErr, &cliErr) || cliErr.Status != http.StatusNotFound {
				t.Fatalf("%s: expected Command A (%s) evicted from 100-command ring (404), got err=%v", tc.name, origID, lookupErr)
			}

			// Retry with the exact same idempotencyKey -> returns Command A's original ID with Status == "succeeded",
			// leaves 0 pending commands, and leaks no internal fields!
			wakesBeforeRetry := wakes.Load()
			retryCode, retryRaw, retryRec := postCommandRaw(map[string]any{
				"type":           tc.cmdType,
				"params":         tc.params,
				"idempotencyKey": tc.idemKey,
			})
			if retryCode != http.StatusAccepted || retryRec == nil {
				t.Fatalf("%s: expected 202 Accepted on retry after ring eviction, got %d (%s)", tc.name, retryCode, retryRaw)
			}
			if retryRec.ID != origID {
				t.Fatalf("%s: expected original Command A ID %s, got %s", tc.name, origID, retryRec.ID)
			}
			if retryRec.Status != "succeeded" || retryRec.FinishedAt == nil {
				t.Fatalf("%s: expected Status=succeeded and non-nil FinishedAt, got %+v", tc.name, retryRec)
			}
			if strings.Contains(retryRaw, "evictedCommands") || strings.Contains(retryRaw, "paramsHash") {
				t.Fatalf("%s: HTTP response leaked internal eviction metadata: %s", tc.name, retryRaw)
			}
			if wakes.Load() != wakesBeforeRetry {
				t.Fatalf("%s: expected 0 FCM wakes on already-succeeded command replay", tc.name)
			}

			var pendingAfter []simp.CommandDelivery
			if err := devCli.Request(ctx, http.MethodGet, "devices/"+devID+"/commands", nil, nil, &pendingAfter); err != nil {
				t.Fatalf("%s: GET /commands after retry: %v", tc.name, err)
			}
			if len(pendingAfter) != 0 {
				t.Fatalf("%s: expected 0 pending commands after retry, got %d", tc.name, len(pendingAfter))
			}

			// Retry with the same idempotencyKey and DIFFERENT params -> 409 Conflict!
			conflictCode, conflictRaw, _ := postCommandRaw(tc.conflictBody)
			if conflictCode != http.StatusConflict {
				t.Fatalf("%s: expected 409 Conflict on different params after ring eviction, got %d (%s)", tc.name, conflictCode, conflictRaw)
			}
		}
	}

	t.Run("Memory", func(t *testing.T) {
		runSuite(t, simp.NewMemoryStores(), simp.NewMemoryStateStore())
	})
	t.Run("Postgres", func(t *testing.T) {
		pool := openIsolatedGatewayPostgresSchemaPool(t, "simp_gw_cmd_idem_evict_test")
		runSuite(t, postgres.NewStores(pool), postgres.NewStateStore(pool))
	})
}

func TestGatewayDeviceEventWebhooksLostCommitAndReplayBackfill(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	memStores := simp.NewMemoryStores()
	faultWh := &failCountWebhookStore{WebhookStore: memStores.Webhooks}
	faultState := &lostCommitDeviceStateStore{base: simp.NewMemoryStateStore()}

	var onDevEventMu sync.Mutex
	onDevEventCounts := make(map[string]int)

	gw, err := gateway.New(gateway.Config{
		Stores: simp.Stores{
			Devices:  memStores.Devices,
			Sms:      memStores.Sms,
			Webhooks: faultWh,
		},
		State:        faultState,
		ServerSecret: "evt-wh-replay-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "evt-wh-replay",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "w"}, nil
			},
		},
		OnDeviceEvent: func(_ context.Context, _ string, ev simp.DeviceEvent) error {
			raw, mErr := json.Marshal(ev)
			if mErr != nil || strings.Contains(string(raw), "webhooksEnqueued") {
				t.Errorf("OnDeviceEvent leaked webhooksEnqueued: %s err=%v", string(raw), mErr)
			}
			onDevEventMu.Lock()
			onDevEventCounts[ev.ID]++
			onDevEventMu.Unlock()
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
		Secret:     "evt-wh-replay-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "evt-wh-fcm"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	faultState.mu.Lock()
	faultState.targetDeviceKey = "device:" + simp.CanonicalID(devID)
	faultState.mu.Unlock()

	sub, err := adminCli.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{simp.WebhookEventSignalsStatus, simp.WebhookEventNotificationsPosted},
		DeliveryURL:   "https://example.com/device-events-hook",
		SigningSecret: "whsec_device_events_12345",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	postEventHTTP := func(eventID string) (int, string, *simp.DeviceEvent) {
		body := map[string]any{
			"id":   eventID,
			"type": "signals.status",
			"data": map[string]any{
				"collectedAt": 1700000000000,
				"reason":      "initial",
				"battery":     map[string]any{"level": 88},
				"network":     map[string]any{"connected": true},
				"sims":        []any{},
			},
		}
		rawBytes, _ := json.Marshal(body)
		req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/devices/"+devID+"/events", bytes.NewReader(rawBytes))
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("x-api-key", reg.ApiKey)
		resp, dErr := srv.Client().Do(req)
		if dErr != nil {
			t.Fatalf("POST /events: %v", dErr)
		}
		respBytes, _ := io.ReadAll(resp.Body)
		_ = resp.Body.Close()
		var env struct {
			Data *simp.DeviceEvent `json:"data"`
		}
		_ = json.Unmarshal(respBytes, &env)
		return resp.StatusCode, string(respBytes), env.Data
	}

	countNotifsForEventID := func(eventID string) int {
		notifs, lErr := adminCli.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
			WebhookSubscriptionID: sub.ID,
			Page:                  1,
			Limit:                 200,
		})
		if lErr != nil {
			t.Fatalf("ListWebhookNotifications: %v", lErr)
		}
		cnt := 0
		for _, n := range notifs.Data {
			if eid, _ := n.Payload["eventId"].(string); simp.CanonicalID(eid) == simp.CanonicalID(eventID) {
				cnt++
			}
		}
		return cnt
	}

	// 1. HTTP POST /events: Lost COMMIT reply on device:<id> (500) -> retry returns 200 and produces strictly 1 WebhookNotification!
	evLostHTTP := simp.NewUUID()
	faultState.mu.Lock()
	faultState.commitThenFailOnce = true
	faultState.mu.Unlock()

	code, _, _ := postEventHTTP(evLostHTTP)
	if code != http.StatusInternalServerError {
		t.Fatalf("expected 500 on simulated lost COMMIT reply for POST /events, got %d", code)
	}
	code, rawResp, ev1 := postEventHTTP(evLostHTTP)
	if code != http.StatusOK || ev1 == nil {
		t.Fatalf("expected 200 on retry after lost COMMIT reply, got %d (%s)", code, rawResp)
	}
	if strings.Contains(rawResp, "webhooksEnqueued") {
		t.Fatalf("POST /events leaked webhooksEnqueued: %s", rawResp)
	}
	if got := countNotifsForEventID(evLostHTTP); got != 1 {
		t.Fatalf("expected strictly 1 WebhookNotification after lost-COMMIT retry on POST /events, got %d", got)
	}
	// Third replay stays strictly at 1!
	code, _, _ = postEventHTTP(evLostHTTP)
	if code != http.StatusOK || countNotifsForEventID(evLostHTTP) != 1 {
		t.Fatalf("expected idempotent 3rd replay to keep 1 WebhookNotification")
	}

	// 2. HTTP POST /events: Failed webhook_notifications insert on attempt 1 (200), then replay on attempt 2 (200) ->
	//    strictly 1 WebhookNotification row and OnDeviceEvent fired strictly once!
	evWhFailHTTP := simp.NewUUID()
	faultWh.failCreateRemaining.Store(1)

	code, rawResp1, firstStored := postEventHTTP(evWhFailHTTP)
	if code != http.StatusOK || firstStored == nil {
		t.Fatalf("expected 200 when webhook insert fails (per spec/webhooks.md), got %d (%s)", code, rawResp1)
	}
	if got := countNotifsForEventID(evWhFailHTTP); got != 0 {
		t.Fatalf("expected 0 WebhookNotifications immediately after failed attempt 1, got %d", got)
	}
	code, rawResp2, secondStored := postEventHTTP(evWhFailHTTP)
	if code != http.StatusOK || secondStored == nil || secondStored.Sequence != firstStored.Sequence {
		t.Fatalf("expected 200 with preserved sequence on replay attempt 2, got %d (%s)", code, rawResp2)
	}
	if got := countNotifsForEventID(evWhFailHTTP); got != 1 {
		t.Fatalf("expected replay attempt 2 to backfill strictly 1 WebhookNotification, got %d", got)
	}
	code, _, _ = postEventHTTP(evWhFailHTTP)
	if code != http.StatusOK || countNotifsForEventID(evWhFailHTTP) != 1 {
		t.Fatalf("expected replay attempt 3 to keep strictly 1 WebhookNotification")
	}
	onDevEventMu.Lock()
	httpOnDevCount := onDevEventCounts[evWhFailHTTP]
	onDevEventMu.Unlock()
	if httpOnDevCount != 1 {
		t.Fatalf("expected OnDeviceEvent to fire strictly once for %s, got %d", evWhFailHTTP, httpOnDevCount)
	}

	// 3. WebSocket {kind:"event"}: Both lost COMMIT reply (reconnect + replay) AND failed webhook insert on attempt 1 + replay on attempt 2!
	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http") + "/devices/" + devID + "/socket"
	dialAndHello := func() *websocket.Conn {
		conn, _, dErr := websocket.DefaultDialer.DialContext(ctx, wsURL, http.Header{"x-api-key": []string{reg.ApiKey}})
		if dErr != nil {
			t.Fatalf("WS dial: %v", dErr)
		}
		if wErr := conn.WriteJSON(map[string]any{
			"kind":         "hello",
			"capabilities": []string{"sms", "voice", "notifications", "signals", "ui", "screen", "data"},
			"health":       map[string]any{},
		}); wErr != nil {
			_ = conn.Close()
			t.Fatalf("WS hello write: %v", wErr)
		}
		var ready map[string]any
		_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
		if rErr := conn.ReadJSON(&ready); rErr != nil || ready["kind"] != "ready" {
			_ = conn.Close()
			t.Fatalf("WS ready read: ready=%+v err=%v", ready, rErr)
		}
		return conn
	}

	// 3a. WS lost COMMIT reply -> socket closes without event.ack -> reconnect & replay -> event.ack + strictly 1 WebhookNotification!
	wsConn1 := dialAndHello()
	evLostWS := simp.NewUUID()
	faultState.mu.Lock()
	faultState.commitThenFailOnce = true
	faultState.mu.Unlock()
	_ = wsConn1.WriteJSON(map[string]any{
		"kind": "event",
		"id":   evLostWS,
		"type": "notifications.posted",
		"data": map[string]any{"key": "k-ws-1", "packageName": "com.test.app", "postTime": 1700000001000},
	})
	var unexpectedAck map[string]any
	_ = wsConn1.SetReadDeadline(time.Now().Add(3 * time.Second))
	if rErr := wsConn1.ReadJSON(&unexpectedAck); rErr == nil && unexpectedAck["kind"] == "event.ack" {
		_ = wsConn1.Close()
		t.Fatalf("expected WS close without event.ack when COMMIT reply lost, got %+v", unexpectedAck)
	}
	_ = wsConn1.Close()

	wsConn2 := dialAndHello()
	defer wsConn2.Close()
	if err := wsConn2.WriteJSON(map[string]any{
		"kind": "event",
		"id":   evLostWS,
		"type": "notifications.posted",
		"data": map[string]any{"key": "k-ws-1", "packageName": "com.test.app", "postTime": 1700000001000},
	}); err != nil {
		t.Fatalf("WS replay write: %v", err)
	}
	var ack1 map[string]any
	_ = wsConn2.SetReadDeadline(time.Now().Add(5 * time.Second))
	if err := wsConn2.ReadJSON(&ack1); err != nil || ack1["kind"] != "event.ack" || ack1["id"] != evLostWS {
		t.Fatalf("expected event.ack on WS replay after lost COMMIT, got %+v err=%v", ack1, err)
	}
	if got := countNotifsForEventID(evLostWS); got != 1 {
		t.Fatalf("expected strictly 1 WebhookNotification after WS lost-COMMIT replay, got %d", got)
	}

	// 3b. WS failed webhook_notifications insert on attempt 1 (event.ack) -> replay on attempt 2 (event.ack) -> strictly 1 WebhookNotification & 1 OnDeviceEvent!
	evWhFailWS := simp.NewUUID()
	faultWh.failCreateRemaining.Store(1)
	wsFrame := map[string]any{
		"kind": "event",
		"id":   evWhFailWS,
		"type": "notifications.posted",
		"data": map[string]any{"key": "k-ws-2", "packageName": "com.test.app", "postTime": 1700000002000},
	}
	for attempt := 1; attempt <= 3; attempt++ {
		if err := wsConn2.WriteJSON(wsFrame); err != nil {
			t.Fatalf("WS attempt %d write: %v", attempt, err)
		}
		var ack map[string]any
		_ = wsConn2.SetReadDeadline(time.Now().Add(5 * time.Second))
		if err := wsConn2.ReadJSON(&ack); err != nil || ack["kind"] != "event.ack" || ack["id"] != evWhFailWS {
			t.Fatalf("WS attempt %d read ack: %+v err=%v", attempt, ack, err)
		}
		if attempt == 1 && countNotifsForEventID(evWhFailWS) != 0 {
			t.Fatalf("expected 0 notifications after failed WS attempt 1")
		}
		if attempt >= 2 && countNotifsForEventID(evWhFailWS) != 1 {
			t.Fatalf("expected strictly 1 notification after WS attempt %d, got %d", attempt, countNotifsForEventID(evWhFailWS))
		}
	}
	onDevEventMu.Lock()
	wsOnDevCount := onDevEventCounts[evWhFailWS]
	onDevEventMu.Unlock()
	if wsOnDevCount != 1 {
		t.Fatalf("expected OnDeviceEvent to fire strictly once for WS event %s, got %d", evWhFailWS, wsOnDevCount)
	}

	// Verify GET /devices/{id}/events wire JSON never exposes webhooksEnqueued!
	rawEvReq, _ := http.NewRequestWithContext(ctx, http.MethodGet, srv.URL+"/devices/"+devID+"/events?after=0", nil)
	rawEvReq.Header.Set("x-server-secret", "evt-wh-replay-secret")
	rawEvResp, err := srv.Client().Do(rawEvReq)
	if err != nil {
		t.Fatalf("GET /events: %v", err)
	}
	rawEvBytes, _ := io.ReadAll(rawEvResp.Body)
	_ = rawEvResp.Body.Close()
	if strings.Contains(string(rawEvBytes), "webhooksEnqueued") {
		t.Fatalf("GET /events leaked webhooksEnqueued: %s", string(rawEvBytes))
	}
}

func runR10SpilloverAndCompactionAfter2200SmsSuite(t *testing.T, stores simp.Stores, state simp.StateStore) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Minute)
	defer cancel()

	var fakeNow atomic.Int64
	// Keep fakeNow slightly behind wall clock while seeding 2,205 SMS so background 2.5s sweepLoop
	// does not contend on simp_state FOR UPDATE mid-setup, then jump +30s ahead of wall clock below
	// so GET /messages reconciles all 2,206 stale pending SENT rows in one deterministic sweep.
	fakeNow.Store(time.Now().UnixMilli() - 60_000)

	var failedSmsEvents atomic.Int32
	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "r10-spill-compaction-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "r10-spill-test",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "r10-wake"}, nil
			},
		},
		OnEvent: func(_ context.Context, event string, _ simp.Sms) error {
			if event == simp.WebhookEventMessageFailed {
				failedSmsEvents.Add(1)
			}
			return nil
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	gw.Control.Now = func() int64 { return fakeNow.Load() }
	defer gw.Close()

	srv := httptest.NewServer(gw)
	defer srv.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "r10-spill-compaction-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "r10-fcm-tok"})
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

	// 1. Publish 50 device events before high-volume SMS traffic.
	expectedEventIDs := make([]string, 0, 70)
	for i := 0; i < 50; i++ {
		evID := simp.NewUUID()
		expectedEventIDs = append(expectedEventIDs, evID)
		var out simp.DeviceEvent
		if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/events", nil, map[string]any{
			"id":   evID,
			"type": "signals.status",
			"data": map[string]any{
				"collectedAt": fakeNow.Add(1),
				"reason":      "periodic",
				"battery":     map[string]any{"level": 95},
				"network":     map[string]any{"connected": true},
				"sims":        []any{},
			},
		}, &out); err != nil {
			t.Fatalf("POST initial event %d: %v", i, err)
		}
	}

	// 2. Send 5 initial SMS whose commands succeed on the phone while carrier PATCH /sms-status callbacks are delayed.
	initialSend, err := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
		Message: "delayed-carrier-callback",
		Recipients: []string{
			"+15557000001",
			"+15557000002",
			"+15557000003",
			"+15557000004",
			"+15557000005",
		},
	})
	if err != nil || len(initialSend.SmsIDs) != 5 || initialSend.Fcm.SuccessCount != 5 {
		t.Fatalf("SendSMS initial 5 failed: res=%+v err=%v", initialSend, err)
	}
	for i := 0; i < 5; i++ {
		fakeNow.Add(1)
		if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
			"commandId": initialSend.Fcm.Responses[i].MessageID,
			"status":    "succeeded",
		}, nil); err != nil {
			t.Fatalf("POST /results initial SMS[%d]: %v", i, err)
		}
	}

	// 3. Send & complete 2,200 additional SMS in 11 bulk batches of 200.
	const bulkWaves = 11
	const bulkPerWave = 200
	for wave := 0; wave < bulkWaves; wave++ {
		entries := make([]simp.BulkSMSMessageInput, bulkPerWave)
		for i := 0; i < bulkPerWave; i++ {
			idx := wave*bulkPerWave + i
			entries[i] = simp.BulkSMSMessageInput{
				Message:    fmt.Sprintf("r10-bulk-%d", idx),
				Recipients: []string{fmt.Sprintf("+15559%06d", idx)},
			}
		}
		bulkRes, bErr := adminCli.SendBulkSMS(ctx, devID, simp.SendBulkSMSInput{
			MessageTemplate: "r10-bulk",
			Messages:        entries,
		})
		if bErr != nil || len(bulkRes.SmsIDs) != bulkPerWave || bulkRes.Fcm.SuccessCount != bulkPerWave {
			t.Fatalf("wave %d SendBulkSMS(200) failed: res=%+v err=%v", wave, bulkRes, bErr)
		}
		for i := 0; i < bulkPerWave; i++ {
			if _, cErr := gw.Control.Complete(ctx, devID, simp.ResultInput{
				CommandID: bulkRes.Fcm.Responses[i].MessageID,
				Status:    "succeeded",
			}); cErr != nil {
				t.Fatalf("wave %d Complete[%d]: %v", wave, i, cErr)
			}
		}
	}

	// 4. Publish 20 more device events after the 2,205 SMS commands.
	for i := 0; i < 20; i++ {
		evID := simp.NewUUID()
		expectedEventIDs = append(expectedEventIDs, evID)
		var out simp.DeviceEvent
		if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/events", nil, map[string]any{
			"id":   evID,
			"type": "notifications.posted",
			"data": map[string]any{
				"key":         fmt.Sprintf("0|com.example.r10|%d|null|1000", i),
				"packageName": "com.example.r10",
				"postTime":    fakeNow.Add(1),
			},
		}, &out); err != nil {
			t.Fatalf("POST post-SMS event %d: %v", i, err)
		}
	}

	// 5. Submit & complete 10 data.apps.list commands via HTTP (as simp apps list --wait-ms 5000 does).
	appListCmdIDs := make([]string, 10)
	for i := 0; i < 10; i++ {
		rec, sErr := adminCli.SubmitCommand(ctx, devID, simp.CommandInput{
			Type:           "data.apps.list",
			Params:         map[string]any{"includeSystem": false, "limit": 50, "offset": 0},
			IdempotencyKey: fmt.Sprintf("r10-apps-list-%d", i),
		})
		if sErr != nil {
			t.Fatalf("SubmitCommand data.apps.list[%d]: %v", i, sErr)
		}
		appListCmdIDs[i] = rec.ID
		fakeNow.Add(1)
		if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
			"commandId": rec.ID,
			"status":    "succeeded",
			"result": map[string]any{
				"apps": []any{
					map[string]any{"packageName": "com.anytech.simp", "label": "SIMP", "versionName": "1.3.0"},
				},
				"total": 1,
			},
		}, nil); err != nil {
			t.Fatalf("POST /results data.apps.list[%d]: %v", i, err)
		}
	}

	// 6. Insert 1 genuinely uncommitted pending SENT orphan row aged > 2s directly into SmsStore.
	one := 1
	orphanBody := "genuinely-uncommitted-r10-orphan"
	orphanRecip := "+15557999999"
	staleReqAt := time.Now().UTC().Add(-5 * time.Second)
	orphanBatch, err := stores.Sms.CreateBatch(ctx, simp.NewSmsBatch{
		DeviceID:       devID,
		Message:        &orphanBody,
		RecipientCount: &one,
		Status:         "pending",
	})
	if err != nil {
		t.Fatalf("CreateBatch orphan: %v", err)
	}
	orphanSms, err := stores.Sms.Create(ctx, simp.NewSms{
		DeviceID:    devID,
		SmsBatchID:  &orphanBatch.ID,
		Message:     &orphanBody,
		Type:        "SENT",
		Recipient:   &orphanRecip,
		Status:      "pending",
		RequestedAt: &staleReqAt,
	})
	if err != nil {
		t.Fatalf("Create orphan Sms: %v", err)
	}

	// Advance clock +30s ahead of real wall clock (well past the 2s orphan grace window for all
	// 2,205 committed SMS + 1 uncommitted orphan) and trigger reconcileExpiredSms via GET /devices/{id}/messages!
	fakeNow.Store(time.Now().UnixMilli() + 30_000)
	if _, err := adminCli.GetMessages(ctx, devID, simp.ListSmsOptions{
		Type:  "sent",
		Page:  1,
		Limit: 50,
	}); err != nil {
		t.Fatalf("GET /devices/{id}/messages: %v", err)
	}

	// Assert A: 0 of 5 initial delayed-callback sent SMS were falsely marked failed / DISPATCH_INTERRUPTED!
	initialBatchBeforeCallback, err := adminCli.GetSmsBatch(ctx, devID, initialSend.SmsBatchID)
	if err != nil {
		t.Fatalf("GetSmsBatch initial 5 before callback: %v", err)
	}
	if initialBatchBeforeCallback.Batch.FailureCount != 0 || len(initialBatchBeforeCallback.Messages) != 5 {
		t.Fatalf("expected 0 failures among 5 delayed-callback initial SMS after 2,200+ SMS, got batch=%+v",
			initialBatchBeforeCallback.Batch)
	}
	for i, m := range initialBatchBeforeCallback.Messages {
		if m.Status != "pending" || m.ErrorCode != nil {
			t.Fatalf("initial delayed-callback SMS[%d] (%s) was falsely failed: status=%s errorCode=%v",
				i, m.ID, m.Status, m.ErrorCode)
		}
	}

	// Later carrier PATCH /sms-status (status: "SENT") transitions all 5 initial SMS to "sent"!
	for i, smsID := range initialSend.SmsIDs {
		sentAt := fakeNow.Add(1)
		if _, uErr := devCli.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
			SmsID:          smsID,
			SmsBatchID:     &initialSend.SmsBatchID,
			Status:         "SENT",
			SentAtInMillis: &sentAt,
		}); uErr != nil {
			t.Fatalf("PATCH /sms-status SENT initial SMS[%d] (%s): %v", i, smsID, uErr)
		}
	}
	initialBatchAfterCallback, err := adminCli.GetSmsBatch(ctx, devID, initialSend.SmsBatchID)
	if err != nil {
		t.Fatalf("GetSmsBatch initial 5 after callback: %v", err)
	}
	if initialBatchAfterCallback.Batch.FailureCount != 0 || len(initialBatchAfterCallback.Messages) != 5 {
		t.Fatalf("expected 0 failures on initial 5 SMS batch after SENT callbacks, got %+v",
			initialBatchAfterCallback.Batch)
	}
	for i, m := range initialBatchAfterCallback.Messages {
		if m.Status != "sent" || m.SentAt == nil || m.ErrorCode != nil {
			t.Fatalf("expected initial SMS[%d] status=sent, got %+v", i, m)
		}
	}

	// Assert B: All 70 device events (50 + 20) are still readable via GET /devices/{id}/events (0 events starved)!
	gotEvents, err := adminCli.ListEvents(ctx, devID, 0, "")
	if err != nil {
		t.Fatalf("GET /devices/{id}/events: %v", err)
	}
	if len(gotEvents) != 70 {
		t.Fatalf("expected all 70 device events retained (0 starved), got %d", len(gotEvents))
	}
	for i, ev := range gotEvents {
		if ev.ID != simp.CanonicalID(expectedEventIDs[i]) || ev.Sequence != int64(i+1) {
			t.Fatalf("event[%d] mismatch: got id=%s seq=%d, want id=%s seq=%d",
				i, ev.ID, ev.Sequence, simp.CanonicalID(expectedEventIDs[i]), i+1)
		}
	}

	// Assert C: All 10 completed data.apps.list commands are still readable (200 OK, not 404) via GET /devices/{id}/commands/{cmdId}!
	for i, cmdID := range appListCmdIDs {
		gotCmd, gErr := adminCli.GetCommand(ctx, devID, cmdID)
		if gErr != nil {
			t.Fatalf("expected completed data.apps.list[%d] (%s) to remain readable (200 OK), got %v", i, cmdID, gErr)
		}
		if gotCmd.Status != "succeeded" || !gotCmd.HasResult {
			t.Fatalf("unexpected data.apps.list[%d] state: %+v", i, gotCmd)
		}
	}

	// Assert D: The genuinely uncommitted pending SENT orphan row aged > 2s IS marked failed / DISPATCH_INTERRUPTED,
	// and strictly 1 message.failed event fired across the entire 2,206-SMS run!
	gotOrphan, err := adminCli.GetSMS(ctx, devID, orphanSms.ID)
	if err != nil {
		t.Fatalf("GetSMS orphan: %v", err)
	}
	if gotOrphan.Status != "failed" || gotOrphan.ErrorCode == nil || *gotOrphan.ErrorCode != "DISPATCH_INTERRUPTED" {
		t.Fatalf("expected genuinely uncommitted orphan marked failed / DISPATCH_INTERRUPTED, got %+v", gotOrphan)
	}
	if gotFailedCount := failedSmsEvents.Load(); gotFailedCount != 1 {
		t.Fatalf("expected strictly 1 message.failed event (for the 1 true orphan, 0 false orphans among 2,205 committed SMS), got %d", gotFailedCount)
	}
}

func TestGatewayR10SpilloverPagesAndHistoryCompactionAfter2200Sms(t *testing.T) {
	t.Run("Memory", func(t *testing.T) {
		runR10SpilloverAndCompactionAfter2200SmsSuite(t, simp.NewMemoryStores(), simp.NewMemoryStateStore())
	})
	t.Run("Postgres", func(t *testing.T) {
		pool := openIsolatedGatewayPostgresSchemaPool(t, "simp_gw_r10_spill_compaction_test")
		runR10SpilloverAndCompactionAfter2200SmsSuite(t, postgres.NewStores(pool), postgres.NewStateStore(pool))
	})
}

func runR11HighVolumeNotifications700KBAnd720SmsNoFalseDispatchInterruptedSuite(
	t *testing.T,
	stores simp.Stores,
	state simp.StateStore,
) {
	t.Helper()
	ctx := context.Background()

	var fakeNow atomic.Int64
	// Keep fakeNow behind wall clock during setup so the 2.5s background sweepLoop does not contend
	// mid-seeding, then advance +30s ahead of wall clock so GET /devices/{id}/messages reconciles
	// all 720 executed SMS + 1 uncommitted orphan deterministically in one sweep.
	fakeNow.Store(time.Now().UnixMilli() - 60_000)

	var failedMu sync.Mutex
	var failedSmsIDs []string

	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: "r11-700k-notif-720-sms-secret",
		Fcm: simp.FcmConfig{
			ProjectID: "r11-spill-test",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "r11-wake"}, nil
			},
		},
		OnEvent: func(_ context.Context, event string, sms simp.Sms) error {
			if event == simp.WebhookEventMessageFailed {
				failedMu.Lock()
				failedSmsIDs = append(failedSmsIDs, simp.CanonicalID(sms.ID))
				failedMu.Unlock()
			}
			return nil
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	gw.Control.Now = func() int64 { return fakeNow.Load() }
	defer gw.Close()

	srv := httptest.NewServer(gw)
	defer srv.Close()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "r11-700k-notif-720-sms-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("admin client.New: %v", err)
	}

	// Register a message.failed webhook subscriber so WebhookStore notifications are also verified.
	if _, err := adminCli.CreateWebhook(ctx, simp.CreateWebhookInput{
		DeliveryURL:   "https://example.invalid/r11-webhooks",
		Events:        []string{simp.WebhookEventMessageFailed},
		SigningSecret: "r11-webhook-signing-secret-123456",
	}); err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	// 1. Enroll a device with ["sms", "notifications"].
	enr, err := adminCli.Enroll(ctx, []simp.Scope{simp.ScopeSMS, simp.ScopeNotifications})
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "r11-fcm-tok"})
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

	// 2. Publish 500 notifications.posted events with 500-char text and 500-char bigText
	//    (pushing cumulative device:<id> JSON above 700 KB).
	text500 := strings.Repeat("N", 500)
	bigText500 := strings.Repeat("B", 500)
	title170 := strings.Repeat("T", 170)
	for i := 0; i < 500; i++ {
		var out simp.DeviceEvent
		if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/events", nil, map[string]any{
			"id":   simp.NewUUID(),
			"type": "notifications.posted",
			"data": map[string]any{
				"key":         fmt.Sprintf("0|com.example.r11|%d|tag-%04d|10142", i, i),
				"packageName": "com.example.r11",
				"postTime":    fakeNow.Add(1),
				"title":       title170,
				"text":        text500,
				"bigText":     bigText500,
				"clearable":   true,
				"ongoing":     false,
			},
		}, &out); err != nil {
			t.Fatalf("POST notifications.posted event[%d]: %v", i, err)
		}
	}

	// 3. Send 12 POST /devices/{id}/send-sms calls of 60 recipients each (720 SMS total),
	//    completing all 720 commands as succeeded while withholding carrier PATCH /sms-status.
	const numBatches = 12
	const recipientsPerBatch = 60
	batchIDs := make([]string, numBatches)
	batchSmsIDs := make([][]string, numBatches)
	for b := 0; b < numBatches; b++ {
		recips := make([]string, recipientsPerBatch)
		for r := 0; r < recipientsPerBatch; r++ {
			recips[r] = fmt.Sprintf("+15558%02d%04d", b, r)
		}
		sendRes, sErr := adminCli.SendSMS(ctx, devID, simp.SendSMSInput{
			Message:    fmt.Sprintf("r11-batch-%d", b),
			Recipients: recips,
		})
		if sErr != nil || len(sendRes.SmsIDs) != recipientsPerBatch || sendRes.Fcm.SuccessCount != recipientsPerBatch {
			t.Fatalf("batch %d SendSMS(60) failed: res=%+v err=%v", b, sendRes, sErr)
		}
		batchIDs[b] = sendRes.SmsBatchID
		batchSmsIDs[b] = sendRes.SmsIDs
		for r := 0; r < recipientsPerBatch; r++ {
			fakeNow.Add(1)
			if err := devCli.Request(ctx, http.MethodPost, "devices/"+devID+"/results", nil, map[string]any{
				"commandId": sendRes.Fcm.Responses[r].MessageID,
				"status":    "succeeded",
			}, nil); err != nil {
				t.Fatalf("POST /results batch[%d] recipient[%d]: %v", b, r, err)
			}
		}
	}

	// 4. Insert 1 genuinely uncommitted pending SENT orphan row and age all 720 + 1 SMS rows
	//    past the 2s grace window, then trigger GET /devices/{id}/messages reconciliation.
	one := 1
	orphanBody := "genuinely-uncommitted-r11-orphan"
	orphanRecip := "+15558999999"
	staleReqAt := time.Now().UTC().Add(-5 * time.Second)
	orphanBatch, err := stores.Sms.CreateBatch(ctx, simp.NewSmsBatch{
		DeviceID:       devID,
		Message:        &orphanBody,
		RecipientCount: &one,
		Status:         "pending",
	})
	if err != nil {
		t.Fatalf("CreateBatch orphan: %v", err)
	}
	orphanSms, err := stores.Sms.Create(ctx, simp.NewSms{
		DeviceID:    devID,
		SmsBatchID:  &orphanBatch.ID,
		Message:     &orphanBody,
		Type:        "SENT",
		Recipient:   &orphanRecip,
		Status:      "pending",
		RequestedAt: &staleReqAt,
	})
	if err != nil {
		t.Fatalf("Create orphan Sms: %v", err)
	}

	fakeNow.Store(time.Now().UnixMilli() + 30_000)
	if _, err := adminCli.GetMessages(ctx, devID, simp.ListSmsOptions{
		Type:  "sent",
		Page:  1,
		Limit: 50,
	}); err != nil {
		t.Fatalf("GET /devices/{id}/messages: %v", err)
	}

	// 5. Assert 0 of 720 executed SMS are marked failed (all 720 stay pending), while the 1 genuine
	//    orphan IS marked failed / DISPATCH_INTERRUPTED with strictly 1 message.failed webhook!
	for b := 0; b < numBatches; b++ {
		gotBatch, bErr := adminCli.GetSmsBatch(ctx, devID, batchIDs[b])
		if bErr != nil {
			t.Fatalf("GetSmsBatch[%d] before carrier status: %v", b, bErr)
		}
		if gotBatch.Batch.FailureCount != 0 || len(gotBatch.Messages) != recipientsPerBatch {
			t.Fatalf("batch[%d] expected 0 failures among 60 executed SMS, got batch=%+v len=%d",
				b, gotBatch.Batch, len(gotBatch.Messages))
		}
		for i, m := range gotBatch.Messages {
			if m.Status != "pending" || m.ErrorCode != nil {
				t.Fatalf("batch[%d] SMS[%d] (%s) falsely marked %s (errorCode=%v)",
					b, i, m.ID, m.Status, m.ErrorCode)
			}
		}
	}

	gotOrphan, err := adminCli.GetSMS(ctx, devID, orphanSms.ID)
	if err != nil {
		t.Fatalf("GetSMS orphan: %v", err)
	}
	if gotOrphan.Status != "failed" || gotOrphan.ErrorCode == nil || *gotOrphan.ErrorCode != "DISPATCH_INTERRUPTED" {
		t.Fatalf("expected 1 genuine orphan marked failed / DISPATCH_INTERRUPTED, got %+v", gotOrphan)
	}

	failedMu.Lock()
	gotFailedIDs := append([]string(nil), failedSmsIDs...)
	failedMu.Unlock()
	if len(gotFailedIDs) != 1 || gotFailedIDs[0] != simp.CanonicalID(orphanSms.ID) {
		t.Fatalf("expected strictly 1 message.failed OnEvent (for orphan %s, 0 for 720 executed SMS), got %+v",
			orphanSms.ID, gotFailedIDs)
	}

	notifsPage, err := stores.Webhooks.ListNotifications(ctx, simp.ListNotificationsOptions{Page: 1, Limit: 100})
	if err != nil {
		t.Fatalf("ListNotifications: %v", err)
	}
	if len(notifsPage.Data) != 1 ||
		notifsPage.Data[0].Event != simp.WebhookEventMessageFailed ||
		notifsPage.Data[0].SmsID == nil ||
		simp.CanonicalID(*notifsPage.Data[0].SmsID) != simp.CanonicalID(orphanSms.ID) {
		t.Fatalf("expected strictly 1 message.failed webhook notification queued (for genuine orphan %s), got %d: %+v",
			orphanSms.ID, len(notifsPage.Data), notifsPage.Data)
	}

	// Delayed carrier PATCH /sms-status transitions all 720 executed SMS cleanly to sent!
	for b := 0; b < numBatches; b++ {
		bID := batchIDs[b]
		for r, smsID := range batchSmsIDs[b] {
			sentAt := fakeNow.Add(1)
			if _, uErr := devCli.UpdateSMSStatus(ctx, devID, simp.UpdateSMSStatusInput{
				SmsID:          smsID,
				SmsBatchID:     &bID,
				Status:         "SENT",
				SentAtInMillis: &sentAt,
			}); uErr != nil {
				t.Fatalf("PATCH /sms-status SENT batch[%d] SMS[%d] (%s): %v", b, r, smsID, uErr)
			}
		}
		afterBatch, bErr := adminCli.GetSmsBatch(ctx, devID, bID)
		if bErr != nil {
			t.Fatalf("GetSmsBatch[%d] after SENT callbacks: %v", b, bErr)
		}
		if afterBatch.Batch.FailureCount != 0 || len(afterBatch.Messages) != recipientsPerBatch {
			t.Fatalf("batch[%d] expected 0 failures across 60 messages after SENT callbacks, got %+v", b, afterBatch.Batch)
		}
		for i, m := range afterBatch.Messages {
			if m.Status != "sent" || m.SentAt == nil || m.ErrorCode != nil {
				t.Fatalf("batch[%d] SMS[%d] expected status=sent after callback, got %+v", b, i, m)
			}
		}
	}
}

func TestGatewayR11Notifications700KBAnd720SmsZeroFalseDispatchInterrupted(t *testing.T) {
	t.Run("Memory", func(t *testing.T) {
		runR11HighVolumeNotifications700KBAnd720SmsNoFalseDispatchInterruptedSuite(
			t,
			simp.NewMemoryStores(),
			simp.NewMemoryStateStore(),
		)
	})
	t.Run("Postgres", func(t *testing.T) {
		pool := openIsolatedGatewayPostgresSchemaPool(t, "simp_gw_r11_notif_700k_720sms_test")
		runR11HighVolumeNotifications700KBAnd720SmsNoFalseDispatchInterruptedSuite(
			t,
			postgres.NewStores(pool),
			postgres.NewStateStore(pool),
		)
	})
}

type failingWriteStateStore struct {
	simp.StateStore
	failWrites atomic.Bool
}

func (f *failingWriteStateStore) Transact(ctx context.Context, key string, mutate func(state map[string]any) error) error {
	if !f.failWrites.Load() {
		return f.StateStore.Transact(ctx, key, mutate)
	}
	// Let read-only rollback probes (RecoverCommittedSmsCommands) succeed while failing actual mutations!
	return f.StateStore.Transact(ctx, key, func(state map[string]any) error {
		if err := mutate(state); err != nil {
			return err
		}
		return errors.New("simulated database write outage on simp_state")
	})
}

type erroringDispatchGuardSmsStore struct {
	simp.SmsStore
	failHasActive atomic.Bool
	activeRefs    atomic.Int32
}

func (e *erroringDispatchGuardSmsStore) AcquireDispatchGuard(_ context.Context, _ string) (func(), error) {
	e.activeRefs.Add(1)
	var once sync.Once
	return func() {
		once.Do(func() {
			e.activeRefs.Add(-1)
		})
	}, nil
}

func (e *erroringDispatchGuardSmsStore) HasActiveDispatch(_ context.Context, _ string) (bool, error) {
	if e.failHasActive.Load() {
		return false, errors.New("simulated postgres connection hiccup in HasActiveDispatch")
	}
	return e.activeRefs.Load() > 0, nil
}

func TestGatewayR13SendSmsStorageFaultReturns500AndFailClosedActiveDispatch(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	memStores := simp.NewMemoryStores()
	guardSms := &erroringDispatchGuardSmsStore{SmsStore: memStores.Sms}
	flakyState := &failingWriteStateStore{StateStore: simp.NewMemoryStateStore()}
	const secret = "r13-storage-fault-500-secret"

	gw, err := gateway.New(gateway.Config{
		Stores: simp.Stores{
			Devices:  memStores.Devices,
			Sms:      guardSms,
			Webhooks: memStores.Webhooks,
		},
		State:        flakyState,
		ServerSecret: secret,
		Fcm: simp.FcmConfig{
			ProjectID: "r13-500",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "w"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	srv := httptest.NewServer(gw)
	defer func() {
		srv.Close()
		_ = gw.Close()
	}()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     secret,
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}

	sub, err := adminCli.CreateWebhook(ctx, simp.CreateWebhookInput{
		Events:        []string{simp.WebhookEventMessageFailed},
		DeliveryURL:   "https://example.com/r13-storage-500",
		SigningSecret: "r13-wh-sec",
	})
	if err != nil {
		t.Fatalf("CreateWebhook: %v", err)
	}

	enr, err := adminCli.Enroll(ctx, []simp.Scope{simp.ScopeSMS})
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "r13-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID

	// 1. Storage write outage during POST /send-sms and POST /send-bulk-sms MUST return 500 (never 400!),
	//    while compensating created Sms rows to failed (DISPATCH_INTERRUPTED).
	flakyState.failWrites.Store(true)
	for _, route := range []struct {
		path string
		body string
	}{
		{"/devices/" + devID + "/send-sms", `{"message":"db-down-single","recipients":["+15557000001","+15557000002"]}`},
		{"/devices/" + devID + "/send-bulk-sms", `{"messageTemplate":"db-down-bulk","messages":[{"message":"m1","recipients":["+15557000003"]}]}`},
	} {
		req, rErr := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+route.path, strings.NewReader(route.body))
		if rErr != nil {
			t.Fatalf("NewRequest %s: %v", route.path, rErr)
		}
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("x-server-secret", secret)
		resp, dErr := srv.Client().Do(req)
		if dErr != nil {
			t.Fatalf("Do %s: %v", route.path, dErr)
		}
		rawBody, _ := io.ReadAll(resp.Body)
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusInternalServerError {
			t.Fatalf("POST %s on DB fault: expected 500 Internal Server Error (never 400), got %d (%s)",
				route.path, resp.StatusCode, string(rawBody))
		}
	}
	flakyState.failWrites.Store(false)

	msgsAfterFault, err := adminCli.GetMessages(ctx, devID, simp.ListSmsOptions{Type: "sent", Page: 1, Limit: 20})
	if err != nil || len(msgsAfterFault.Data) != 3 {
		t.Fatalf("expected 3 compensated rows after 2 failed send requests, got %+v err=%v", msgsAfterFault, err)
	}
	for i, m := range msgsAfterFault.Data {
		if m.Status != "failed" || m.ErrorCode == nil || *m.ErrorCode != "DISPATCH_INTERRUPTED" {
			t.Fatalf("row[%d] expected status=failed errorCode=DISPATCH_INTERRUPTED, got %+v", i, m)
		}
	}
	notifs, err := adminCli.ListWebhookNotifications(ctx, simp.ListNotificationsOptions{
		WebhookSubscriptionID: sub.ID,
		Event:                 simp.WebhookEventMessageFailed,
		Page:                  1,
		Limit:                 20,
	})
	if err != nil || notifs.Meta.Total != 3 {
		t.Fatalf("expected 3 message.failed webhooks for compensated rows, got %+v err=%v", notifs, err)
	}

	// 2. Domain rejection (revoked sms grant -> 403 inside SubmitBatch) STILL returns 400 Failed to send SMS!
	if _, err := gw.Control.Grant(ctx, devID, []simp.Scope{}); err != nil {
		t.Fatalf("Grant([]): %v", err)
	}
	domainReq, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/devices/"+devID+"/send-sms",
		strings.NewReader(`{"message":"no-sms-grant","recipients":["+15557000009"]}`))
	domainReq.Header.Set("Content-Type", "application/json")
	domainReq.Header.Set("x-server-secret", secret)
	domainResp, err := srv.Client().Do(domainReq)
	if err != nil {
		t.Fatalf("Do domain refusal: %v", err)
	}
	_ = domainResp.Body.Close()
	if domainResp.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 Bad Request on domain grant refusal, got %d", domainResp.StatusCode)
	}
	if _, err := gw.Control.Grant(ctx, devID, []simp.Scope{simp.ScopeSMS}); err != nil {
		t.Fatalf("Grant([sms]): %v", err)
	}

	// 3. Fail-closed HasActiveDispatch: if HasActiveDispatch returns a DB error, orphan reconciliation
	//    MUST treat dispatch as active (120s grace) and NOT mark a 5s-old pending row DISPATCH_INTERRUPTED!
	one := 1
	probeBody := "fail-closed-guard-probe"
	probeRecip := "+15557000099"
	fiveSecAgo := time.Now().UTC().Add(-5 * time.Second)
	probeBatch, err := memStores.Sms.CreateBatch(ctx, simp.NewSmsBatch{
		DeviceID:       devID,
		Message:        &probeBody,
		RecipientCount: &one,
		Status:         "pending",
	})
	if err != nil {
		t.Fatalf("CreateBatch probe: %v", err)
	}
	probeRow, err := memStores.Sms.Create(ctx, simp.NewSms{
		DeviceID:    devID,
		SmsBatchID:  &probeBatch.ID,
		Message:     &probeBody,
		Type:        "SENT",
		Recipient:   &probeRecip,
		Status:      "pending",
		RequestedAt: &fiveSecAgo,
	})
	if err != nil {
		t.Fatalf("Create probe: %v", err)
	}

	guardSms.failHasActive.Store(true)
	gotWhileErr, err := adminCli.GetSMS(ctx, devID, probeRow.ID)
	if err != nil || gotWhileErr.Status != "pending" {
		t.Fatalf("expected fail-closed HasActiveDispatch error to keep 5s-old row pending, got %+v err=%v", gotWhileErr, err)
	}
	guardSms.failHasActive.Store(false)
	gotAfterRecover, err := adminCli.GetSMS(ctx, devID, probeRow.ID)
	if err != nil || gotAfterRecover.Status != "failed" || gotAfterRecover.ErrorCode == nil || *gotAfterRecover.ErrorCode != "DISPATCH_INTERRUPTED" {
		t.Fatalf("expected row to reconcile to DISPATCH_INTERRUPTED once HasActiveDispatch returns (false, nil), got %+v err=%v", gotAfterRecover, err)
	}
}

func TestGatewayR13StalledStreamReadersReleaseSlotsAtZeroMsOnDataGrantRevoke(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	stores := simp.NewMemoryStores()
	state := simp.NewMemoryStateStore()
	const secret = "r13-stream-revoke-secret"

	gw, err := gateway.New(gateway.Config{
		Stores:              stores,
		State:               state,
		ServerSecret:        secret,
		MaxStreamsPerDevice: 4,
		Fcm: simp.FcmConfig{
			ProjectID: "r13-stream",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "w"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	srv := httptest.NewServer(gw)
	defer func() {
		srv.Close()
		_ = gw.Close()
	}()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     secret,
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}

	enr, err := adminCli.Enroll(ctx, []simp.Scope{simp.ScopeSMS, simp.ScopeData})
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "r13-stream-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	devKey := reg.ApiKey

	u, err := url.Parse(srv.URL)
	if err != nil {
		t.Fatalf("url.Parse: %v", err)
	}
	hostAddr := u.Host

	// Open 4 concurrent streams (saturating MaxStreamsPerDevice == 4) with raw TCP GET readers
	// having tiny receive buffers that stop reading immediately after HTTP 200 headers while PUT
	// writers push 8 MiB each so serveStreamGET blocks inside w.Write / flushResp()!
	const stalledCount = 4
	rawConns := make([]net.Conn, stalledCount)
	putDone := make([]chan int, stalledCount)
	chunk8MiB := bytes.Repeat([]byte("S"), 8*1024*1024)

	for i := 0; i < stalledCount; i++ {
		sid := fmt.Sprintf("stalled_r13_stream_%04d", i)
		conn, dErr := net.DialTimeout("tcp", hostAddr, 5*time.Second)
		if dErr != nil {
			t.Fatalf("Dial stalled GET %d: %v", i, dErr)
		}
		if tcpConn, ok := conn.(*net.TCPConn); ok {
			_ = tcpConn.SetReadBuffer(4096)
		}
		rawConns[i] = conn
		defer conn.Close()

		reqText := fmt.Sprintf(
			"GET /devices/%s/streams/%s HTTP/1.1\r\nHost: %s\r\nx-server-secret: %s\r\n\r\n",
			devID, sid, hostAddr, secret,
		)
		if _, wErr := conn.Write([]byte(reqText)); wErr != nil {
			t.Fatalf("Write GET headers %d: %v", i, wErr)
		}

		putDone[i] = make(chan int, 1)
		go func(idx int, streamID string) {
			putReq, _ := http.NewRequestWithContext(ctx, http.MethodPut,
				srv.URL+"/devices/"+devID+"/streams/"+streamID,
				bytes.NewReader(chunk8MiB))
			putReq.Header.Set("Content-Type", "application/octet-stream")
			putReq.Header.Set("x-api-key", devKey)
			resp, pErr := (&http.Client{}).Do(putReq)
			if pErr != nil {
				putDone[idx] <- -1
				return
			}
			_ = resp.Body.Close()
			putDone[idx] <- resp.StatusCode
		}(i, sid)

		// Read just the HTTP 200 status line so pairing succeeded, then STOP reading!
		_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
		var hdrBuf [128]byte
		n, rErr := conn.Read(hdrBuf[:])
		if rErr != nil || !strings.Contains(string(hdrBuf[:n]), "200") {
			t.Fatalf("stalled GET %d expected HTTP 200 start, got %q err=%v", i, string(hdrBuf[:n]), rErr)
		}
	}

	// Give the 4 PUT writers 50ms to fill kernel TCP buffers so serveStreamGET is stalled inside Write.
	time.Sleep(50 * time.Millisecond)

	// Revoke data grant and IMMEDIATELY (0 ms sleep!) re-grant data and launch 4 brand-new streams!
	revokeAt := time.Now()
	for _, scopesJSON := range []string{`{"scopes":["sms"]}`, `{"scopes":["sms","data"]}`} {
		patchReq, _ := http.NewRequestWithContext(ctx, http.MethodPatch, srv.URL+"/devices/"+devID+"/capabilities", strings.NewReader(scopesJSON))
		patchReq.Header.Set("Content-Type", "application/json")
		patchReq.Header.Set("x-server-secret", secret)
		patchResp, pErr := srv.Client().Do(patchReq)
		if pErr != nil {
			t.Fatalf("PATCH /capabilities %s: %v", scopesJSON, pErr)
		}
		_ = patchResp.Body.Close()
		if patchResp.StatusCode != http.StatusOK {
			t.Fatalf("PATCH /capabilities %s status=%d", scopesJSON, patchResp.StatusCode)
		}
	}

	// Immediately open 4 new concurrent streams at 0 ms: ALL 4 MUST succeed (zero 429s)!
	payload := []byte("fresh-post-revoke-stream-payload")
	var freshWG sync.WaitGroup
	freshErrs := make(chan error, 4)
	for i := 0; i < 4; i++ {
		freshWG.Add(1)
		go func(idx int) {
			defer freshWG.Done()
			sid := fmt.Sprintf("fresh_r13_stream_ok_%04d", idx)
			getDone := make(chan error, 1)
			go func() {
				gReq, _ := http.NewRequestWithContext(ctx, http.MethodGet, srv.URL+"/devices/"+devID+"/streams/"+sid, nil)
				gReq.Header.Set("x-server-secret", secret)
				gResp, gErr := (&http.Client{}).Do(gReq)
				if gErr != nil {
					getDone <- fmt.Errorf("fresh GET[%d] err: %w", idx, gErr)
					return
				}
				got, rErr := io.ReadAll(gResp.Body)
				_ = gResp.Body.Close()
				if gResp.StatusCode != http.StatusOK {
					getDone <- fmt.Errorf("fresh GET[%d] expected 200, got %d (%s)", idx, gResp.StatusCode, string(got))
					return
				}
				if rErr != nil || !bytes.Equal(got, payload) {
					getDone <- fmt.Errorf("fresh GET[%d] body mismatch: len=%d err=%v", idx, len(got), rErr)
					return
				}
				getDone <- nil
			}()

			pReq, _ := http.NewRequestWithContext(ctx, http.MethodPut, srv.URL+"/devices/"+devID+"/streams/"+sid, bytes.NewReader(payload))
			pReq.Header.Set("Content-Type", "application/octet-stream")
			pReq.Header.Set("x-api-key", devKey)
			pResp, pErr := (&http.Client{}).Do(pReq)
			if pErr != nil {
				freshErrs <- fmt.Errorf("fresh PUT[%d] err: %w", idx, pErr)
				return
			}
			pBody, _ := io.ReadAll(pResp.Body)
			_ = pResp.Body.Close()
			if pResp.StatusCode != http.StatusOK {
				freshErrs <- fmt.Errorf("fresh PUT[%d] expected 200 (never 429), got %d (%s)", idx, pResp.StatusCode, string(pBody))
				return
			}
			if gErr := <-getDone; gErr != nil {
				freshErrs <- gErr
			}
		}(i)
	}
	freshWG.Wait()
	close(freshErrs)
	for fErr := range freshErrs {
		t.Fatal(fErr)
	}

	// Verify all 4 pre-revoke stalled PUT handlers unblocked promptly (well under 500ms, not 5s!).
	for i := 0; i < stalledCount; i++ {
		select {
		case code := <-putDone[i]:
			if code != http.StatusForbidden && code != -1 {
				t.Fatalf("stalled PUT[%d] expected 403 Forbidden abort, got %d", i, code)
			}
		case <-time.After(1500 * time.Millisecond):
			t.Fatalf("stalled PUT[%d] failed to unblock promptly after grant revocation (elapsed=%v)", i, time.Since(revokeAt))
		}
	}
	if elapsed := time.Since(revokeAt); elapsed > 2*time.Second {
		t.Fatalf("expected stalled streams + 4 new streams to settle well under 2s, took %v", elapsed)
	}
}

func TestGatewayR13Rejects1e400And1e3000AcrossHTTPAndWebSocket(t *testing.T) {
	t.Run("Memory", func(t *testing.T) {
		runGatewayR13OverflowNumbersSuite(t, simp.NewMemoryStores(), simp.NewMemoryStateStore())
	})
	t.Run("Postgres", func(t *testing.T) {
		pool := openIsolatedGatewayPostgresSchemaPool(t, "simp_gw_r13_overflow_num_test")
		runGatewayR13OverflowNumbersSuite(t, postgres.NewStores(pool), postgres.NewStateStore(pool))
	})
}

func runGatewayR13OverflowNumbersSuite(t *testing.T, stores simp.Stores, state simp.StateStore) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()

	const secret = "r13-overflow-num-secret"
	gw, err := gateway.New(gateway.Config{
		Stores:       stores,
		State:        state,
		ServerSecret: secret,
		Fcm: simp.FcmConfig{
			ProjectID: "r13-num",
			SendFunc: func(_ context.Context, _ simp.FcmMessage) (simp.FcmResponseItem, error) {
				return simp.FcmResponseItem{Success: true, MessageID: "w"}, nil
			},
		},
	})
	if err != nil {
		t.Fatalf("gateway.New: %v", err)
	}
	srv := httptest.NewServer(gw)
	defer func() {
		srv.Close()
		_ = gw.Close()
	}()

	adminCli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     secret,
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}
	enr, err := adminCli.Enroll(ctx, simp.AllScopes)
	if err != nil {
		t.Fatalf("Enroll: %v", err)
	}
	reg, err := adminCli.RegisterDeviceWithToken(ctx, enr.Token, simp.RegisterDeviceInput{FcmToken: "r13-num-tok"})
	if err != nil {
		t.Fatalf("RegisterDeviceWithToken: %v", err)
	}
	devID := reg.Device.ID
	devKey := reg.ApiKey

	cmd, err := gw.Control.Submit(ctx, devID, simp.CommandInput{
		Type:           "signals.status",
		Params:         map[string]any{},
		IdempotencyKey: "r13-num-cmd",
	})
	if err != nil {
		t.Fatalf("Submit: %v", err)
	}

	doRaw := func(method, path, body string, useDevKey bool) int {
		req, rErr := http.NewRequestWithContext(ctx, method, srv.URL+path, strings.NewReader(body))
		if rErr != nil {
			t.Fatalf("NewRequest: %v", rErr)
		}
		req.Header.Set("Content-Type", "application/json")
		if useDevKey {
			req.Header.Set("x-api-key", devKey)
		} else {
			req.Header.Set("x-server-secret", secret)
		}
		resp, dErr := srv.Client().Do(req)
		if dErr != nil {
			t.Fatalf("Do %s %s: %v", method, path, dErr)
		}
		_ = resp.Body.Close()
		return resp.StatusCode
	}

	httpCases := []struct {
		name   string
		method string
		path   string
		body   string
		devKey bool
	}{
		{"POST /devices 1e400", http.MethodPost, "/devices", `{"fcmToken":"t","appVersionCode":1e400}`, false},
		{"POST /devices extra 1e3000", http.MethodPost, "/devices", `{"fcmToken":"t","extra":1e3000}`, false},
		{"PATCH /devices/{id} 1e400", http.MethodPatch, "/devices/" + devID, `{"simCardCount":1e400}`, false},
		{"POST /send-sms metadata 1e400", http.MethodPost, "/devices/" + devID + "/send-sms", `{"message":"hi","recipients":["+15551234567"],"metadata":{"big":1e400}}`, false},
		{"POST /send-sms metadata 1e3000", http.MethodPost, "/devices/" + devID + "/send-sms", `{"message":"hi","recipients":["+15551234567"],"metadata":{"nested":[1e3000]}}`, false},
		{"POST /send-bulk-sms metadata 1e3000", http.MethodPost, "/devices/" + devID + "/send-bulk-sms", `{"messageTemplate":"t","messages":[{"message":"hi","recipients":["+15551234567"],"metadata":{"n":-1e3000}}]}`, false},
		{"POST /receive-sms 1e400", http.MethodPost, "/devices/" + devID + "/receive-sms", `{"sender":"+15551112222","message":"hi","receivedAtInMillis":1e400}`, true},
		{"PATCH /sms-status 1e400", http.MethodPatch, "/devices/" + devID + "/sms-status", `{"smsId":"` + simp.NewUUID() + `","status":"sent","sentAtInMillis":1e400}`, true},
		{"POST /commands params 1e400", http.MethodPost, "/devices/" + devID + "/commands", `{"type":"ui.tap","params":{"x":1e400,"y":1},"idempotencyKey":"k1"}`, false},
		{"POST /commands ttlMs 1e3000", http.MethodPost, "/devices/" + devID + "/commands", `{"type":"signals.status","params":{},"idempotencyKey":"k2","ttlMs":1e3000}`, false},
		{"POST /results 1e400", http.MethodPost, "/devices/" + devID + "/results", `{"commandId":"` + cmd.ID + `","status":"succeeded","result":{"x":1e400}}`, true},
		{"POST /results 1e3000", http.MethodPost, "/devices/" + devID + "/results", `{"commandId":"` + cmd.ID + `","status":"succeeded","result":{"x":1e3000}}`, true},
		{"POST /events 1e400", http.MethodPost, "/devices/" + devID + "/events", `{"id":"` + simp.NewUUID() + `","type":"voice.health","data":{"x":1e400}}`, true},
		{"POST /events 1e3000", http.MethodPost, "/devices/" + devID + "/events", `{"id":"` + simp.NewUUID() + `","type":"voice.health","data":{"x":1e3000}}`, true},
		{"POST /enrollments extra 1e400", http.MethodPost, "/enrollments", `{"scopes":["sms"],"extra":1e400}`, false},
		{"PATCH /capabilities extra 1e3000", http.MethodPatch, "/devices/" + devID + "/capabilities", `{"scopes":["sms"],"extra":1e3000}`, false},
		{"POST /webhooks extra 1e400", http.MethodPost, "/webhooks", `{"events":["message.sent"],"deliveryUrl":"https://example.com","signingSecret":"s","extra":1e400}`, false},
	}

	for _, tc := range httpCases {
		if code := doRaw(tc.method, tc.path, tc.body, tc.devKey); code != http.StatusBadRequest {
			t.Fatalf("%s: expected 400 Bad Request, got %d", tc.name, code)
		}
	}

	// WebSocket control frames (hello, heartbeat, result, event) carrying 1e400 or 1e3000 MUST be rejected!
	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http") + "/devices/" + devID + "/socket"
	wsFrames := []struct {
		name      string
		sendHello bool
		frame     string
	}{
		{"WS hello 1e400", false, `{"kind":"hello","capabilities":["sms"],"health":{"battery":1e400}}`},
		{"WS heartbeat 1e3000", true, `{"kind":"heartbeat","capabilities":["sms"],"health":{"temp":1e3000}}`},
		{"WS result 1e3000", true, `{"kind":"result","commandId":"` + cmd.ID + `","status":"succeeded","result":{"big":1e3000}}`},
		{"WS event 1e400", true, `{"kind":"event","id":"` + simp.NewUUID() + `","type":"voice.health","data":{"big":1e400}}`},
	}
	for _, wf := range wsFrames {
		hdr := http.Header{}
		hdr.Set("x-api-key", devKey)
		wsConn, _, dErr := websocket.DefaultDialer.DialContext(ctx, wsURL, hdr)
		if dErr != nil {
			t.Fatalf("%s: WS dial: %v", wf.name, dErr)
		}
		if wf.sendHello {
			if err := wsConn.WriteMessage(websocket.TextMessage, []byte(`{"kind":"hello","capabilities":["sms","voice"],"health":{"ok":true}}`)); err != nil {
				_ = wsConn.Close()
				t.Fatalf("%s: write valid hello: %v", wf.name, err)
			}
			// Drain ready + any pending command deliveries until ready is seen.
			_ = wsConn.SetReadDeadline(time.Now().Add(3 * time.Second))
			for {
				_, raw, rErr := wsConn.ReadMessage()
				if rErr != nil {
					_ = wsConn.Close()
					t.Fatalf("%s: read ready: %v", wf.name, rErr)
				}
				if strings.Contains(string(raw), `"kind":"ready"`) {
					break
				}
			}
		}
		if err := wsConn.WriteMessage(websocket.TextMessage, []byte(wf.frame)); err != nil {
			_ = wsConn.Close()
			t.Fatalf("%s: write bad frame: %v", wf.name, err)
		}
		_ = wsConn.SetReadDeadline(time.Now().Add(3 * time.Second))
		closedWithPolicyErr := false
		for {
			_, _, rErr := wsConn.ReadMessage()
			if rErr != nil {
				var closeErr *websocket.CloseError
				if errors.As(rErr, &closeErr) && closeErr.Code == websocket.ClosePolicyViolation {
					closedWithPolicyErr = true
				}
				break
			}
		}
		_ = wsConn.Close()
		if !closedWithPolicyErr {
			t.Fatalf("%s: expected WS ClosePolicyViolation (1008) on overflow number", wf.name)
		}
	}

	// Verify command remained pending (WS result 1e3000 did NOT mutate state) and 0 events stored!
	stillPending, err := gw.Control.Command(ctx, devID, cmd.ID)
	if err != nil || stillPending.Status != "pending" {
		t.Fatalf("expected command %s still pending after rejected 1e3000 results, got %+v err=%v", cmd.ID, stillPending, err)
	}
	evs, err := gw.Control.Events(ctx, devID, 0, nil)
	if err != nil || len(evs) != 0 {
		t.Fatalf("expected 0 stored events after rejected 1e400/1e3000 events, got %+v err=%v", evs, err)
	}
}
