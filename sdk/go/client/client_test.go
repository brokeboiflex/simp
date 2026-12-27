package client_test

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	simp "github.com/brokeboiflex/simp/sdk/go"
	"github.com/brokeboiflex/simp/sdk/go/client"
	"github.com/brokeboiflex/simp/sdk/go/screen"
	"github.com/gorilla/websocket"
)

func TestClientValidationRedirectProtectionAndAllCommandHelpers(t *testing.T) {
	if _, err := client.New(client.Options{URL: ""}); err == nil {
		t.Fatal("expected error on empty URL")
	}
	if _, err := client.New(client.Options{URL: "ftp://example.com"}); err == nil {
		t.Fatal("expected error on non-http URL")
	}
	if _, err := client.New(client.Options{URL: "http://127.0.0.1:3000", Secret: "bad\nsecret"}); err == nil {
		t.Fatal("expected error on newline in header secret")
	}

	// Redirect protection: Client MUST NOT follow 302 redirects (which would leak x-server-secret).
	redirectSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "http://evil.example/steal", http.StatusFound)
	}))
	defer redirectSrv.Close()

	cRedir, err := client.New(client.Options{
		URL:        redirectSrv.URL,
		Secret:     "top-secret",
		HTTPClient: redirectSrv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}
	_, err = cRedir.Health(context.Background())
	var ce *client.ClientError
	if !errors.As(err, &ce) || ce.Status != http.StatusFound || !strings.Contains(ce.Message, "redirected") {
		t.Fatalf("expected 302 ClientError on redirect, got %v", err)
	}

	// Exercise typed command helper methods against a mock SIMP command endpoint.
	var submittedTypes []string
	mockCmdSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var in simp.CommandInput
		_ = simp.PublicData(in)
		var raw map[string]any
		_ = json.NewDecoder(r.Body).Decode(&raw)
		typ, _ := raw["type"].(string)
		submittedTypes = append(submittedTypes, typ)
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusAccepted)
		_, _ = w.Write([]byte(`{"data":{"version":1,"id":"` + simp.NewUUID() + `","deviceId":"` + simp.NewUUID() + `","type":"` + typ + `","scope":"ui","params":{},"idempotencyKey":"k","createdAt":1,"expiresAt":2,"status":"pending"}}`))
	}))
	defer mockCmdSrv.Close()

	cli, err := client.New(client.Options{
		URL:        mockCmdSrv.URL,
		Secret:     "sec",
		HTTPClient: mockCmdSrv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}
	ctx := context.Background()
	devID := simp.NewUUID()

	enabledTrue := true
	maxCount := 999999
	intervalMs := 1
	calls := []func() error{
		func() error {
			_, e := cli.SMSUnseal(ctx, devID, client.SMSUnsealParams{
				Enabled:    &enabledTrue,
				MaxCount:   &maxCount,
				IntervalMs: &intervalMs,
			}, "k0", 0)
			return e
		},
		func() error { _, e := cli.VoicePreflight(ctx, devID, "k1"); return e },
		func() error { _, e := cli.VoiceConfigure(ctx, devID, map[string]any{"host": "h"}, "k2"); return e },
		func() error {
			_, e := cli.VoiceDial(ctx, devID, map[string]any{"number": "+48123456789", "mode": "raw"}, "k3")
			return e
		},
		func() error { _, e := cli.VoiceAnswer(ctx, devID, "c1", "k4"); return e },
		func() error { _, e := cli.VoiceHangup(ctx, devID, "c1", "k5"); return e },
		func() error { _, e := cli.VoiceDTMF(ctx, devID, "c1", "1", "k6"); return e },
		func() error { _, e := cli.NotificationsList(ctx, devID, nil, "k7", 0); return e },
		func() error { _, e := cli.NotificationsDismiss(ctx, devID, "n1", "k8", 0); return e },
		func() error {
			_, e := cli.NotificationsAction(ctx, devID, map[string]any{"key": "n1", "actionIndex": 0}, "k9", 0)
			return e
		},
		func() error {
			_, e := cli.NotificationsConfigure(ctx, devID, map[string]any{"includeOngoing": true}, "k10", 0)
			return e
		},
		func() error { _, e := cli.SignalsStatus(ctx, devID, "k11", 0); return e },
		func() error { _, e := cli.SignalsCallLog(ctx, devID, nil, "k12", 0); return e },
		func() error { _, e := cli.SignalsSmsLog(ctx, devID, nil, "k13", 0); return e },
		func() error { _, e := cli.UITree(ctx, devID, nil, "k14", 0); return e },
		func() error { _, e := cli.UIFind(ctx, devID, map[string]any{"text": "OK"}, "k15", 0); return e },
		func() error { _, e := cli.UITap(ctx, devID, map[string]any{"x": 1, "y": 2}, "k16", 0); return e },
		func() error { _, e := cli.UIType(ctx, devID, map[string]any{"text": "hi"}, "k17", 0); return e },
		func() error {
			_, e := cli.UIScroll(ctx, devID, map[string]any{"direction": "down"}, "k18", 0)
			return e
		},
		func() error {
			_, e := cli.UIGesture(ctx, devID, map[string]any{"strokes": []any{}}, "k19", 0)
			return e
		},
		func() error { _, e := cli.UIGlobal(ctx, devID, "back", "k20", 0); return e },
		func() error { _, e := cli.UIWait(ctx, devID, map[string]any{"state": "idle"}, "k21", 0); return e },
		func() error { _, e := cli.UIScreenshot(ctx, devID, nil, "k22", 0); return e },
		func() error { _, e := cli.UIService(ctx, devID, true, "k23", 0); return e },
		func() error { _, _, e := cli.ScreenStart(ctx, devID, nil, "k24", 0); return e },
		func() error { _, e := cli.ScreenStop(ctx, devID, "scr_12345678", "k25", 0); return e },
		func() error { _, e := cli.ContactsList(ctx, devID, nil, "k26", 0); return e },
		func() error {
			_, e := cli.ContactsUpsert(ctx, devID, map[string]any{"displayName": "Bob"}, "k27", 0)
			return e
		},
		func() error { _, e := cli.ContactsDelete(ctx, devID, "lk1", "k28", 0); return e },
		func() error { _, e := cli.ClipboardGet(ctx, devID, "k29", 0); return e },
		func() error { _, e := cli.ClipboardSet(ctx, devID, "txt", "k30", 0); return e },
		func() error { _, e := cli.FilesList(ctx, devID, map[string]any{"path": "/sdcard"}, "k31", 0); return e },
		func() error { _, e := cli.FilesStat(ctx, devID, "/sdcard", "k32", 0); return e },
		func() error { _, e := cli.FilesMkdir(ctx, devID, "/sdcard/a", nil, "k33", 0); return e },
		func() error { _, e := cli.FilesDelete(ctx, devID, "/sdcard/a", nil, "k34", 0); return e },
		func() error { _, e := cli.AppsList(ctx, devID, nil, "k35", 0); return e },
		func() error { _, e := cli.AppsLaunch(ctx, devID, "com.a.b", "k36", 0); return e },
		func() error { _, e := cli.AppsUninstall(ctx, devID, "com.a.b", nil, "k37", 0); return e },
	}
	for i, fn := range calls {
		if err := fn(); err != nil {
			t.Fatalf("helper call %d failed: %v", i, err)
		}
	}
	if len(submittedTypes) != len(calls) {
		t.Fatalf("submitted %d commands, want %d", len(submittedTypes), len(calls))
	}
}

func TestClientSinglePathEncodingAndScreenRecordDurationBounds(t *testing.T) {
	ctx := context.Background()
	var gotEscapedPaths []string

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotEscapedPaths = append(gotEscapedPaths, r.URL.EscapedPath())
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"data":{"ok":true}}`))
	}))
	defer srv.Close()

	cli, err := client.New(client.Options{
		URL:        srv.URL + "/api/v1/sender/",
		Secret:     "sec",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}

	devID := simp.NewUUID()
	if err := cli.Request(ctx, http.MethodGet, "devices/"+devID+"/audio/call id#1", nil, nil, nil); err != nil {
		t.Fatalf("cli.Request with special segment chars: %v", err)
	}
	// OpenWebSocket uses resolveURL with ws:// as well (server returns 200 non-upgrade, which still records EscapedPath).
	_, _ = cli.OpenWebSocket(ctx, "devices/"+devID+"/audio/call id#1")

	if len(gotEscapedPaths) != 2 {
		t.Fatalf("expected 2 captured requests, got %d", len(gotEscapedPaths))
	}
	wantSuffix := "/devices/" + devID + "/audio/call%20id%231"
	for i, p := range gotEscapedPaths {
		if strings.Contains(p, "%25") || !strings.HasSuffix(p, wantSuffix) {
			t.Fatalf("request %d path double-encoded or wrong: got %q, want suffix %q", i, p, wantSuffix)
		}
	}

	// ScreenRecord must enforce [500ms, 60s] duration bounds upfront.
	if _, err := cli.ScreenRecord(ctx, devID, client.ScreenRecordInput{
		OutPath:  t.TempDir() + "/too_short.h264",
		Duration: 200 * time.Millisecond,
	}); err == nil {
		t.Fatal("expected ScreenRecord to reject Duration < 500ms")
	}
	if _, err := cli.ScreenRecord(ctx, devID, client.ScreenRecordInput{
		OutPath:  t.TempDir() + "/too_long.h264",
		Duration: 61 * time.Second,
	}); err == nil {
		t.Fatal("expected ScreenRecord to reject Duration > 60s")
	}
}

func TestClientRequestDoesNotHTMLEscapeNear32KiBCommand(t *testing.T) {
	ctx := context.Background()
	var capturedBody []byte

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		capturedBody, _ = io.ReadAll(r.Body)
		if len(capturedBody) > simp.MaxCommandBytes {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusRequestEntityTooLarge)
			_, _ = w.Write([]byte(`{"success":false,"error":"Request body too large"}`))
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusAccepted)
		_, _ = w.Write([]byte(`{"data":{"id":"` + simp.NewUUID() + `","status":"pending"}}`))
	}))
	defer srv.Close()

	cli, err := client.New(client.Options{
		URL:        srv.URL + "/api/v1/sender/",
		Secret:     "sec-no-html-escape",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}

	text30k := strings.Repeat("<>&", 10_000) // 30,000 bytes raw; 180,000 bytes if HTML-escaped!
	devID := simp.NewUUID()
	if _, err := cli.SubmitCommand(ctx, devID, simp.CommandInput{
		Type:           "data.clipboard.set",
		Params:         map[string]any{"text": text30k},
		IdempotencyKey: "client-no-html-escape-30k",
	}); err != nil {
		t.Fatalf("SubmitCommand with 30,000 '<>&' chars failed: %v", err)
	}
	if strings.Contains(string(capturedBody), `\u003c`) || strings.Contains(string(capturedBody), `\u0026`) {
		t.Fatalf("Client.Request HTML-escaped body characters")
	}
	if len(capturedBody) > simp.MaxCommandBytes {
		t.Fatalf("Client.Request bloated body to %d bytes", len(capturedBody))
	}
}

func TestClientStreamCommandFailureWatchChOrder(t *testing.T) {
	devID := simp.NewUUID()
	cmdID := simp.NewUUID()
	stopSrv := make(chan struct{})

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/commands"):
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusAccepted)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"data": map[string]any{
					"version": 1, "id": cmdID, "deviceId": devID,
					"type": "data.files.pull", "scope": "data",
					"params": map[string]any{}, "idempotencyKey": "k",
					"createdAt": 1, "expiresAt": 9999999999999, "status": "pending",
				},
			})
		case r.Method == http.MethodGet && strings.Contains(r.URL.Path, "/commands/"):
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]any{
				"data": map[string]any{
					"version": 1, "id": cmdID, "deviceId": devID,
					"type": "data.files.pull", "scope": "data",
					"params": map[string]any{}, "idempotencyKey": "k",
					"createdAt": 1, "expiresAt": 9999999999999,
					"status": "failed", "error": "disk full on handset",
				},
			})
		case strings.Contains(r.URL.Path, "/streams/"):
			// Drain request body so net/http observes client disconnect, and unblock on test teardown.
			_, _ = io.Copy(io.Discard, r.Body)
			select {
			case <-r.Context().Done():
			case <-stopSrv:
			}
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer func() {
		close(stopSrv)
		srv.Close()
	}()

	cli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "watch-order-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}

	tmpDir := t.TempDir()
	inPath := filepath.Join(tmpDir, "upload.bin")
	if err := os.WriteFile(inPath, []byte("hello-stream"), 0o644); err != nil {
		t.Fatalf("WriteFile: %v", err)
	}

	// Run multiple iterations so any race between cancelOp() and watchCh send is exposed.
	for i := 0; i < 5; i++ {
		outPath := filepath.Join(tmpDir, "pull-"+string(rune('a'+i))+".bin")
		_, pullErr := cli.FilesPull(context.Background(), devID, client.FilesPullInput{
			RemotePath:  "/sdcard/test.bin",
			OutPath:     outPath,
			WaitTimeout: 5 * time.Second,
		})
		if pullErr == nil || !strings.Contains(pullErr.Error(), "disk full on handset") {
			t.Fatalf("iter %d FilesPull expected command error 'disk full on handset', got %v", i, pullErr)
		}

		_, pushErr := cli.FilesPush(context.Background(), devID, client.FilesPushInput{
			InPath:      inPath,
			RemotePath:  "/sdcard/test.bin",
			WaitTimeout: 5 * time.Second,
		})
		if pushErr == nil || !strings.Contains(pushErr.Error(), "disk full on handset") {
			t.Fatalf("iter %d FilesPush expected command error 'disk full on handset', got %v", i, pushErr)
		}
	}
}

func TestClientTLSServerWebSocketScreenConnectJarAndTimeoutForwarding(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	upgrader := websocket.Upgrader{CheckOrigin: func(*http.Request) bool { return true }}
	var gotWSAuth, gotWSCookie string
	var gotScreenCookie string

	tlsSrv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/api/v1/sender/health":
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"data":{"ok":true,"protocol":1}}`))

		case strings.HasSuffix(r.URL.Path, "/socket"):
			gotWSAuth = r.Header.Get("x-server-secret")
			if c, err := r.Cookie("simp_session"); err == nil {
				gotWSCookie = c.Value
			}
			conn, err := upgrader.Upgrade(w, r, nil)
			if err != nil {
				return
			}
			defer conn.Close()
			_ = conn.WriteJSON(map[string]any{"kind": "ready"})

		case strings.Contains(r.URL.Path, "/screen/"):
			if c, err := r.Cookie("simp_session"); err == nil {
				gotScreenCookie = c.Value
			}
			conn, err := upgrader.Upgrade(w, r, nil)
			if err != nil {
				return
			}
			defer conn.Close()
			hdr, _ := screen.EncodeVideoHeader(screen.VideoMetadata{
				DeviceName: "TLSPhone",
				Codec:      "h264",
				Width:      720,
				Height:     1280,
			})
			vf, _ := screen.EncodeVideoFrame(hdr)
			_ = conn.WriteMessage(websocket.BinaryMessage, vf)

			_, ctrlRaw, rErr := conn.ReadMessage()
			if rErr == nil && len(ctrlRaw) >= 10 && ctrlRaw[0] == screen.FrameTagControl && ctrlRaw[1] == screen.ControlTypeSetClipboard {
				seq := binary.BigEndian.Uint64(ctrlRaw[2:10])
				var ack [9]byte
				ack[0] = screen.DeviceMsgTypeAckClipboard
				binary.BigEndian.PutUint64(ack[1:9], seq)
				ackFrame, _ := screen.EncodeControlFrame(ack[:])
				_ = conn.WriteMessage(websocket.BinaryMessage, ackFrame)
			}
			time.Sleep(50 * time.Millisecond)

		case r.URL.Path == "/api/v1/sender/slow":
			time.Sleep(250 * time.Millisecond)
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"data":{"ok":true}}`))
		}
	}))
	defer tlsSrv.Close()

	jar, err := cookiejar.New(nil)
	if err != nil {
		t.Fatalf("cookiejar.New: %v", err)
	}
	parsedTLS, _ := url.Parse(tlsSrv.URL)
	jar.SetCookies(parsedTLS, []*http.Cookie{{Name: "simp_session", Value: "tls-cookie-ok"}})

	customHTTP := tlsSrv.Client()
	customHTTP.Jar = jar
	customHTTP.Timeout = 100 * time.Millisecond

	cli, err := client.New(client.Options{
		URL:        tlsSrv.URL + "/api/v1/sender/",
		Secret:     "tls-secret",
		HTTPClient: customHTTP,
	})
	if err != nil {
		t.Fatalf("client.New TLS: %v", err)
	}

	// Make an HTTPS JSON call first so net/http initializes HTTP/2 ALPN ("h2") on the shared TLSClientConfig!
	h, err := cli.Health(ctx)
	if err != nil || !h.OK {
		t.Fatalf("HTTPS Health failed: %+v err=%v", h, err)
	}

	// Verify custom HTTPClient.Timeout (100ms) was inherited when Options.Timeout == 0.
	if err := cli.Request(context.Background(), http.MethodGet, "slow", nil, nil, nil); err == nil {
		t.Fatal("expected inherited 100ms HTTPClient.Timeout to time out /slow")
	}

	// OpenWebSocket MUST succeed over wss:// using custom TLSClientConfig & Jar even after HTTPS/h2 call!
	wsConn, err := cli.OpenWebSocket(ctx, "devices/"+simp.NewUUID()+"/socket")
	if err != nil {
		t.Fatalf("OpenWebSocket over httptest.NewTLSServer failed: %v", err)
	}
	var ready map[string]any
	if err := wsConn.ReadJSON(&ready); err != nil || ready["kind"] != "ready" {
		_ = wsConn.Close()
		t.Fatalf("unexpected WS frame over TLS: %+v err=%v", ready, err)
	}
	_ = wsConn.Close()
	if gotWSAuth != "tls-secret" || gotWSCookie != "tls-cookie-ok" {
		t.Fatalf("OpenWebSocket missing auth or Jar cookie: auth=%q cookie=%q", gotWSAuth, gotWSCookie)
	}

	// ScreenConnect MUST also succeed over wss:// using c.wsDialer!
	sc, err := cli.ScreenConnect(ctx, simp.NewUUID(), "scr_tls_session_1", screen.ClientOptions{})
	if err != nil {
		t.Fatalf("ScreenConnect over httptest.NewTLSServer failed: %v", err)
	}
	defer sc.Close(websocket.CloseNormalClosure, "done")

	meta, _, err := sc.WaitVideo(ctx)
	if err != nil || !bytes.Equal([]byte(meta.DeviceName), []byte("TLSPhone")) {
		t.Fatalf("ScreenConnect WaitVideo over TLS failed: %+v err=%v", meta, err)
	}
	if err := sc.SetClipboard(ctx, "hello-tls", false, 88); err != nil {
		t.Fatalf("ScreenConnect SetClipboard over TLS failed: %v", err)
	}
	if gotScreenCookie != "tls-cookie-ok" {
		t.Fatalf("ScreenConnect did not forward HTTPClient.Jar cookie, got %q", gotScreenCookie)
	}
}

func TestClientForwardTTLMsMatchingWaitTimeout(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	devID := simp.NewUUID()
	fileBytes := []byte("apk-or-file-stream-payload-0123456789")
	fileSum := sha256.Sum256(fileBytes)
	fileHex := hex.EncodeToString(fileSum[:])

	var mu sync.Mutex
	submittedBodies := make(map[string]map[string]any)
	cmdTypesByID := make(map[string]string)

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodPost && strings.HasSuffix(r.URL.Path, "/commands"):
			raw, _ := io.ReadAll(r.Body)
			var obj map[string]any
			dec := json.NewDecoder(bytes.NewReader(raw))
			dec.UseNumber()
			if err := dec.Decode(&obj); err != nil {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			cmdType, _ := obj["type"].(string)
			idem, _ := obj["idempotencyKey"].(string)
			cmdID := simp.NewUUID()

			mu.Lock()
			submittedBodies[idem] = obj
			cmdTypesByID[cmdID] = cmdType
			mu.Unlock()

			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusAccepted)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"data": map[string]any{
					"version": 1, "id": cmdID, "deviceId": devID,
					"type": cmdType, "scope": "data",
					"params": obj["params"], "idempotencyKey": idem,
					"createdAt": 1, "expiresAt": 9999999999999, "status": "pending",
				},
			})

		case r.Method == http.MethodGet && strings.Contains(r.URL.Path, "/commands/"):
			parts := strings.Split(r.URL.Path, "/")
			cmdID := parts[len(parts)-1]
			mu.Lock()
			cmdType := cmdTypesByID[cmdID]
			mu.Unlock()

			resPayload := map[string]any{
				"size":   len(fileBytes),
				"sha256": fileHex,
				"bytes":  len(fileBytes),
			}
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]any{
				"data": map[string]any{
					"version": 1, "id": cmdID, "deviceId": devID,
					"type": cmdType, "scope": "data",
					"params": map[string]any{}, "idempotencyKey": "k",
					"createdAt": 1, "expiresAt": 9999999999999,
					"status": "succeeded", "result": resPayload,
				},
			})

		case r.Method == http.MethodGet && strings.Contains(r.URL.Path, "/streams/"):
			w.Header().Set("Content-Type", "application/octet-stream")
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(fileBytes)

		case r.Method == http.MethodPut && strings.Contains(r.URL.Path, "/streams/"):
			n, _ := io.Copy(io.Discard, r.Body)
			parts := strings.Split(r.URL.Path, "/")
			streamID := parts[len(parts)-1]
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusOK)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"data": map[string]any{
					"streamId": streamID,
					"bytes":    n,
				},
			})

		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()

	cli, err := client.New(client.Options{
		URL:        srv.URL,
		Secret:     "ttl-wait-secret",
		HTTPClient: srv.Client(),
	})
	if err != nil {
		t.Fatalf("client.New: %v", err)
	}

	tmpDir := t.TempDir()
	inPath := filepath.Join(tmpDir, "app.apk")
	if err := os.WriteFile(inPath, fileBytes, 0o644); err != nil {
		t.Fatalf("WriteFile: %v", err)
	}

	assertTTL := func(idem string, wantPresent bool, wantTTL int64) {
		t.Helper()
		mu.Lock()
		body, ok := submittedBodies[idem]
		mu.Unlock()
		if !ok {
			t.Fatalf("missing submitted command for idempotencyKey=%q", idem)
		}
		rawTTL, hasTTL := body["ttlMs"]
		if !wantPresent {
			if hasTTL {
				t.Fatalf("%s: expected ttlMs omitted, got %v", idem, rawTTL)
			}
			return
		}
		if !hasTTL {
			t.Fatalf("%s: expected ttlMs=%d, but ttlMs was omitted", idem, wantTTL)
		}
		num, ok := rawTTL.(json.Number)
		if !ok {
			t.Fatalf("%s: unexpected ttlMs type %T (%v)", idem, rawTTL, rawTTL)
		}
		got, err := num.Int64()
		if err != nil || got != wantTTL {
			t.Fatalf("%s: got ttlMs=%v (err=%v), want %d", idem, rawTTL, err, wantTTL)
		}
	}

	// 1. FilesPull with WaitTimeout: 280s -> ttlMs: 295000.
	if _, err := cli.FilesPull(ctx, devID, client.FilesPullInput{
		RemotePath:     "/sdcard/large.bin",
		OutPath:        filepath.Join(tmpDir, "pulled-280.bin"),
		WaitTimeout:    280 * time.Second,
		IdempotencyKey: "pull-280s",
	}); err != nil {
		t.Fatalf("FilesPull 280s: %v", err)
	}
	assertTTL("pull-280s", true, 295_000)

	// 2. FilesPush with WaitTimeout: 280s -> ttlMs: 295000.
	if _, err := cli.FilesPush(ctx, devID, client.FilesPushInput{
		InPath:         inPath,
		RemotePath:     "/sdcard/pushed.bin",
		WaitTimeout:    280 * time.Second,
		IdempotencyKey: "push-280s",
	}); err != nil {
		t.Fatalf("FilesPush 280s: %v", err)
	}
	assertTTL("push-280s", true, 295_000)

	// 3. AppsInstall with WaitTimeout: 280s -> ttlMs: 295000.
	if _, err := cli.AppsInstall(ctx, devID, client.AppsInstallInput{
		APKPath:        inPath,
		WaitTimeout:    280 * time.Second,
		IdempotencyKey: "install-280s",
	}); err != nil {
		t.Fatalf("AppsInstall 280s: %v", err)
	}
	assertTTL("install-280s", true, 295_000)

	// 4. submitAndMaybeWait helper (e.g. UIWait / FilesDelete / ScreenStart) with WaitTimeout: 280s -> ttlMs: 295000.
	if _, err := cli.UIWait(ctx, devID, map[string]any{"state": "idle"}, "uiwait-280s", 280*time.Second); err != nil {
		t.Fatalf("UIWait 280s: %v", err)
	}
	assertTTL("uiwait-280s", true, 295_000)

	// 5. Ceiling clamp at 300000ms (WaitTimeout: 295s -> min(300000, 310000) = 300000) and omission at <= 105s.
	if _, err := cli.AppsInstall(ctx, devID, client.AppsInstallInput{
		APKPath:        inPath,
		WaitTimeout:    295 * time.Second,
		IdempotencyKey: "install-295s-clamp",
	}); err != nil {
		t.Fatalf("AppsInstall 295s: %v", err)
	}
	assertTTL("install-295s-clamp", true, 300_000)

	if _, err := cli.FilesPush(ctx, devID, client.FilesPushInput{
		InPath:         inPath,
		RemotePath:     "/sdcard/default-60s.bin",
		WaitTimeout:    105 * time.Second,
		IdempotencyKey: "push-105s-default",
	}); err != nil {
		t.Fatalf("FilesPush 105s: %v", err)
	}
	assertTTL("push-105s-default", false, 0)
}
