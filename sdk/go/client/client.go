package client

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"

	simp "github.com/brokeboiflex/simp/sdk/go"
	"github.com/brokeboiflex/simp/sdk/go/screen"
	"github.com/gorilla/websocket"
)

var hex64Re = regexp.MustCompile(`^[0-9a-fA-F]{64}$`)

// ClientError represents a non-2xx HTTP response from a SIMP gateway.
type ClientError struct {
	Status  int
	Message string
}

func (e *ClientError) Error() string {
	return fmt.Sprintf("HTTP %d: %s", e.Status, e.Message)
}

// Options configures a SIMP HTTP/WebSocket Client.
type Options struct {
	// URL is the base URL the SIMP gateway is mounted at (e.g. "http://127.0.0.1:3000/api/v1/sender/").
	URL string
	// Secret is the admin x-server-secret credential.
	Secret string
	// DeviceAPIKey is an optional per-device x-api-key credential when acting as a device peer.
	DeviceAPIKey string
	// HTTPClient is an optional custom HTTP transport/client (redirects are always disabled).
	HTTPClient *http.Client
	// Timeout is the per-request timeout for JSON API calls (default 30s).
	Timeout time.Duration
}

// StreamUploadOutcome is returned by PutStream once the paired GET peer consumes through clean EOF.
type StreamUploadOutcome struct {
	StreamID string `json:"streamId"`
	Bytes    int64  `json:"bytes"`
}

// Client is a typed admin/device client for the SIMP v1 HTTP, WebSocket, and Stream Pipe API.
type Client struct {
	baseURL           string
	parsedBase        *url.URL
	secret            string
	deviceAPIKey      string
	jsonClient        *http.Client
	streamClient      *http.Client
	wsDialer          websocket.Dialer
	useExpectContinue bool
	timeout           time.Duration
}

// New validates opts and constructs a SIMP Client.
func New(opts Options) (*Client, error) {
	if strings.TrimSpace(opts.URL) == "" {
		return nil, errors.New("gateway URL is required")
	}
	base := opts.URL
	if !strings.HasSuffix(base, "/") {
		base += "/"
	}
	u, err := url.Parse(base)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return nil, fmt.Errorf("gateway URL %q is not a valid http/https URL", opts.URL)
	}
	for _, cred := range []string{opts.Secret, opts.DeviceAPIKey} {
		for i := 0; i < len(cred); i++ {
			if cred[i] < 0x20 || cred[i] > 0x7e {
				return nil, errors.New("credential contains characters that are not valid in an HTTP header")
			}
		}
	}

	timeout := opts.Timeout
	if timeout == 0 && opts.HTTPClient != nil && opts.HTTPClient.Timeout > 0 {
		timeout = opts.HTTPClient.Timeout
	}
	if timeout <= 0 {
		timeout = 30 * time.Second
	}

	var jar http.CookieJar
	if opts.HTTPClient != nil {
		jar = opts.HTTPClient.Jar
	}

	var jsonTransport http.RoundTripper = http.DefaultTransport
	if opts.HTTPClient != nil && opts.HTTPClient.Transport != nil {
		jsonTransport = opts.HTTPClient.Transport
	}
	streamTransport := jsonTransport
	useExpectContinue := false
	wsDialer := websocket.Dialer{
		HandshakeTimeout: 15 * time.Second,
		Proxy:            http.ProxyFromEnvironment,
		Jar:              jar,
	}
	if baseTr, ok := jsonTransport.(*http.Transport); ok {
		if len(baseTr.TLSNextProto) == 0 {
			if baseTr.ExpectContinueTimeout == 0 {
				cloned := baseTr.Clone()
				cloned.ExpectContinueTimeout = 2 * time.Second
				streamTransport = cloned
			}
			useExpectContinue = true
		}
		if baseTr.TLSClientConfig != nil {
			tlsCfg := baseTr.TLSClientConfig.Clone()
			if len(tlsCfg.NextProtos) > 0 {
				var http1Protos []string
				for _, p := range tlsCfg.NextProtos {
					if p != "h2" {
						http1Protos = append(http1Protos, p)
					}
				}
				tlsCfg.NextProtos = http1Protos
			}
			wsDialer.TLSClientConfig = tlsCfg
		}
		wsDialer.Proxy = baseTr.Proxy
		if baseTr.DialContext != nil {
			wsDialer.NetDialContext = baseTr.DialContext
		}
		if baseTr.DialTLSContext != nil {
			wsDialer.NetDialTLSContext = baseTr.DialTLSContext
		}
	}
	noRedirect := func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}

	return &Client{
		baseURL:      base,
		parsedBase:   u,
		secret:       opts.Secret,
		deviceAPIKey: opts.DeviceAPIKey,
		jsonClient: &http.Client{
			Transport:     jsonTransport,
			CheckRedirect: noRedirect,
			Jar:           jar,
			Timeout:       timeout,
		},
		streamClient: &http.Client{
			Transport:     streamTransport,
			CheckRedirect: noRedirect,
			Jar:           jar,
		},
		wsDialer:          wsDialer,
		useExpectContinue: useExpectContinue,
		timeout:           timeout,
	}, nil
}

// URL returns the normalized base URL (with trailing slash).
func (c *Client) URL() string {
	return c.baseURL
}

func joinRoute(segments ...string) string {
	escaped := make([]string, len(segments))
	for i, s := range segments {
		escaped[i] = url.PathEscape(s)
	}
	return strings.Join(escaped, "/")
}

func (c *Client) resolveURL(relPath string, query map[string]string) string {
	rel := strings.TrimPrefix(relPath, "/")
	var unescapedSegs []string
	var escapedSegs []string
	if rel != "" {
		rawSegs := strings.Split(rel, "/")
		unescapedSegs = make([]string, len(rawSegs))
		escapedSegs = make([]string, len(rawSegs))
		for i, seg := range rawSegs {
			uSeg, err := url.PathUnescape(seg)
			if err != nil {
				uSeg = seg
			}
			unescapedSegs[i] = uSeg
			escapedSegs[i] = url.PathEscape(uSeg)
		}
	}
	u := c.parsedBase.ResolveReference(&url.URL{
		Path:    strings.Join(unescapedSegs, "/"),
		RawPath: strings.Join(escapedSegs, "/"),
	})
	if len(query) > 0 {
		q := u.Query()
		for k, v := range query {
			q.Set(k, v)
		}
		u.RawQuery = q.Encode()
	}
	return u.String()
}

func (c *Client) applyAuthHeaders(h http.Header) {
	if c.secret != "" {
		h.Set("x-server-secret", c.secret)
	} else if c.deviceAPIKey != "" {
		h.Set("x-api-key", c.deviceAPIKey)
	}
}

func parseErrorFromResponse(resp *http.Response, rawBody []byte, hadAuth bool) error {
	if resp.StatusCode >= 300 && resp.StatusCode < 400 {
		loc := resp.Header.Get("Location")
		if loc == "" {
			loc = "another URL"
		}
		return &ClientError{
			Status:  resp.StatusCode,
			Message: fmt.Sprintf("redirected to %s; set the gateway URL to the final API base URL", loc),
		}
	}
	var parsed struct {
		Error string `json:"error"`
	}
	msg := ""
	if json.Unmarshal(rawBody, &parsed) == nil && parsed.Error != "" {
		msg = parsed.Error
	} else {
		trimmed := strings.TrimSpace(string(rawBody))
		if len(trimmed) > 200 {
			trimmed = trimmed[:200]
		}
		if trimmed != "" {
			msg = trimmed
		} else {
			msg = resp.Status
		}
	}
	if (resp.StatusCode == 401 || resp.StatusCode == 403) && !hadAuth {
		msg += " (SERVER_SECRET is not set)"
	}
	return &ClientError{
		Status:  resp.StatusCode,
		Message: msg,
	}
}

func marshalNoEscapeHTML(v any) ([]byte, error) {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(v); err != nil {
		return nil, err
	}
	b := buf.Bytes()
	if len(b) > 0 && b[len(b)-1] == '\n' {
		b = b[:len(b)-1]
	}
	return b, nil
}

// Request executes a JSON HTTP request against the gateway and unwraps the {"data": ...} envelope into out.
func (c *Client) Request(
	ctx context.Context,
	method, relPath string,
	query map[string]string,
	body any,
	out any,
) error {
	targetURL := c.resolveURL(relPath, query)
	var bodyReader io.Reader
	if body != nil {
		raw, err := marshalNoEscapeHTML(body)
		if err != nil {
			return err
		}
		bodyReader = bytes.NewReader(raw)
	}

	reqCtx, cancel := context.WithTimeout(ctx, c.timeout)
	defer cancel()

	req, err := http.NewRequestWithContext(reqCtx, method, targetURL, bodyReader)
	if err != nil {
		return err
	}
	c.applyAuthHeaders(req.Header)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}

	resp, err := c.jsonClient.Do(req)
	if err != nil {
		return fmt.Errorf("cannot reach %s: %w", c.baseURL, err)
	}
	defer resp.Body.Close()

	respBytes, err := io.ReadAll(resp.Body)
	if err != nil {
		return err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return parseErrorFromResponse(resp, respBytes, c.secret != "" || c.deviceAPIKey != "")
	}

	var env struct {
		Data json.RawMessage `json:"data"`
	}
	var rawMap map[string]json.RawMessage
	if err := json.Unmarshal(respBytes, &rawMap); err != nil {
		return fmt.Errorf("HTTP %d from %s is not a valid JSON SIMP API response", resp.StatusCode, targetURL)
	}
	dataBytes, hasData := rawMap["data"]
	if !hasData {
		return fmt.Errorf("HTTP %d from %s is not a SIMP API response; check the gateway URL", resp.StatusCode, targetURL)
	}
	env.Data = dataBytes
	if out != nil {
		dec := json.NewDecoder(bytes.NewReader(env.Data))
		dec.UseNumber()
		if err := dec.Decode(out); err != nil {
			return err
		}
	}
	return nil
}

// GetStream opens a binary download stream against /devices/{id}/streams/{streamId}.
// Callers MUST read until io.EOF and check for non-EOF errors (such as io.ErrUnexpectedEOF on truncation).
func (c *Client) GetStream(ctx context.Context, relPath string) (io.ReadCloser, error) {
	targetURL := c.resolveURL(relPath, nil)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, targetURL, nil)
	if err != nil {
		return nil, err
	}
	req.Close = true
	c.applyAuthHeaders(req.Header)

	resp, err := c.streamClient.Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		defer resp.Body.Close()
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
		return nil, parseErrorFromResponse(resp, raw, c.secret != "" || c.deviceAPIKey != "")
	}
	ct := strings.ToLower(strings.TrimSpace(resp.Header.Get("Content-Type")))
	if ct != "application/octet-stream" && !strings.HasPrefix(ct, "application/octet-stream;") {
		_ = resp.Body.Close()
		return nil, fmt.Errorf("HTTP %d from %s is not a SIMP binary stream response", resp.StatusCode, targetURL)
	}
	return resp.Body, nil
}

// PutStream streams binary bytes to /devices/{id}/streams/{streamId} and awaits paired GET completion.
func (c *Client) PutStream(
	ctx context.Context,
	relPath string,
	body io.Reader,
	contentLength *int64,
) (StreamUploadOutcome, error) {
	targetURL := c.resolveURL(relPath, nil)
	if body == nil {
		body = bytes.NewReader(nil)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPut, targetURL, body)
	if err != nil {
		return StreamUploadOutcome{}, err
	}
	req.Close = true
	req.Header.Set("Content-Type", "application/octet-stream")
	c.applyAuthHeaders(req.Header)
	if contentLength != nil {
		req.ContentLength = *contentLength
		if *contentLength == 0 {
			req.Body = http.NoBody
		}
	}
	if req.Body != http.NoBody && c.useExpectContinue {
		req.Header.Set("Expect", "100-continue")
	}

	resp, err := c.streamClient.Do(req)
	if err != nil {
		return StreamUploadOutcome{}, err
	}
	defer resp.Body.Close()

	respBytes, err := io.ReadAll(resp.Body)
	if err != nil {
		return StreamUploadOutcome{}, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return StreamUploadOutcome{}, parseErrorFromResponse(resp, respBytes, c.secret != "" || c.deviceAPIKey != "")
	}
	var env struct {
		Data *StreamUploadOutcome `json:"data"`
	}
	if err := json.Unmarshal(respBytes, &env); err != nil || env.Data == nil {
		return StreamUploadOutcome{}, fmt.Errorf("HTTP %d from %s is not a SIMP API response", resp.StatusCode, targetURL)
	}
	return *env.Data, nil
}

func (c *Client) wsURL(relPath string) string {
	raw := c.resolveURL(relPath, nil)
	u, err := url.Parse(raw)
	if err != nil {
		return raw
	}
	if u.Scheme == "https" {
		u.Scheme = "wss"
	} else {
		u.Scheme = "ws"
	}
	host := u.Hostname()
	port := u.Port()
	if host == "0.0.0.0" {
		if port != "" {
			u.Host = "127.0.0.1:" + port
		} else {
			u.Host = "127.0.0.1"
		}
	} else if host == "::" {
		if port != "" {
			u.Host = "[::1]:" + port
		} else {
			u.Host = "[::1]"
		}
	}
	return u.String()
}

// OpenWebSocket upgrades a WebSocket connection against relPath with configured credentials.
func (c *Client) OpenWebSocket(ctx context.Context, relPath string) (*websocket.Conn, error) {
	hdr := http.Header{}
	c.applyAuthHeaders(hdr)
	dialer := c.wsDialer
	conn, resp, err := dialer.DialContext(ctx, c.wsURL(relPath), hdr)
	if err != nil {
		if resp != nil {
			defer resp.Body.Close()
			raw, _ := io.ReadAll(io.LimitReader(resp.Body, 16*1024))
			return nil, parseErrorFromResponse(resp, raw, c.secret != "" || c.deviceAPIKey != "")
		}
		return nil, err
	}
	return conn, nil
}

// ── Health, Enrollment, Devices, Capabilities, Commands, Events ────────────

type HealthStatus struct {
	OK       bool `json:"ok"`
	Protocol int  `json:"protocol"`
}

func (c *Client) Health(ctx context.Context) (HealthStatus, error) {
	var out HealthStatus
	err := c.Request(ctx, http.MethodGet, "health", nil, nil, &out)
	return out, err
}

type EnrollOutcome struct {
	Token     string `json:"token"`
	ExpiresAt int64  `json:"expiresAt"`
	SetupLink string `json:"setupLink"`
}

func (c *Client) Enroll(ctx context.Context, scopes []simp.Scope, phoneURL ...string) (EnrollOutcome, error) {
	var res simp.EnrollmentResult
	if err := c.Request(ctx, http.MethodPost, "enrollments", nil, map[string]any{"scopes": scopes}, &res); err != nil {
		return EnrollOutcome{}, err
	}
	pURL := c.baseURL
	if len(phoneURL) > 0 && phoneURL[0] != "" {
		pURL = phoneURL[0]
		if !strings.HasSuffix(pURL, "/") {
			pURL += "/"
		}
	}
	return EnrollOutcome{
		Token:     res.Token,
		ExpiresAt: res.ExpiresAt,
		SetupLink: simp.SetupLink(simp.SetupLinkInput{URL: pURL, Token: res.Token}),
	}, nil
}

type RegisterDeviceOutcome struct {
	simp.RegisteredDevice
	SetupLink string
}

func (c *Client) RegisterDevice(ctx context.Context, input simp.RegisterDeviceInput, phoneURL ...string) (*RegisterDeviceOutcome, error) {
	var reg simp.RegisteredDevice
	if err := c.Request(ctx, http.MethodPost, "devices", nil, input, &reg); err != nil {
		return nil, err
	}
	pURL := c.baseURL
	if len(phoneURL) > 0 && phoneURL[0] != "" {
		pURL = phoneURL[0]
		if !strings.HasSuffix(pURL, "/") {
			pURL += "/"
		}
	}
	return &RegisterDeviceOutcome{
		RegisteredDevice: reg,
		SetupLink: simp.SetupLink(simp.SetupLinkInput{
			URL:    pURL,
			Device: reg.Device.ID,
			Key:    reg.ApiKey,
		}),
	}, nil
}

// RegisterDeviceWithToken registers a phone using a one-use x-enrollment-token header.
func (c *Client) RegisterDeviceWithToken(ctx context.Context, enrollmentToken string, input simp.RegisterDeviceInput) (*simp.RegisteredDevice, error) {
	targetURL := c.resolveURL("devices", nil)
	raw, err := marshalNoEscapeHTML(input)
	if err != nil {
		return nil, err
	}
	reqCtx, cancel := context.WithTimeout(ctx, c.timeout)
	defer cancel()
	req, err := http.NewRequestWithContext(reqCtx, http.MethodPost, targetURL, bytes.NewReader(raw))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("x-enrollment-token", enrollmentToken)
	resp, err := c.jsonClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	respBytes, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, parseErrorFromResponse(resp, respBytes, enrollmentToken != "")
	}
	var env struct {
		Data simp.RegisteredDevice `json:"data"`
	}
	if err := json.Unmarshal(respBytes, &env); err != nil {
		return nil, err
	}
	return &env.Data, nil
}

func (c *Client) ListDevices(ctx context.Context) ([]simp.Device, error) {
	var out []simp.Device
	err := c.Request(ctx, http.MethodGet, "devices", nil, nil, &out)
	return out, err
}

func (c *Client) GetDevice(ctx context.Context, deviceID string) (*simp.Device, error) {
	var out simp.Device
	if err := c.Request(ctx, http.MethodGet, joinRoute("devices", deviceID), nil, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) UpdateDevice(ctx context.Context, deviceID string, input simp.UpdateDeviceInput) (*simp.Device, error) {
	body := map[string]any{}
	if input.Enabled != nil {
		body["enabled"] = *input.Enabled
	}
	addOptStr := func(k string, opt simp.Optional[string]) {
		if opt.Set {
			if opt.Valid {
				body[k] = opt.Value
			} else {
				body[k] = nil
			}
		}
	}
	addOptInt := func(k string, opt simp.Optional[int]) {
		if opt.Set {
			if opt.Valid {
				body[k] = opt.Value
			} else {
				body[k] = nil
			}
		}
	}
	addOptStr("fcmToken", input.FcmToken)
	addOptStr("brand", input.Brand)
	addOptStr("manufacturer", input.Manufacturer)
	addOptStr("model", input.Model)
	addOptStr("serial", input.Serial)
	addOptStr("buildId", input.BuildID)
	addOptStr("os", input.OS)
	addOptStr("osVersion", input.OSVersion)
	addOptStr("appVersionName", input.AppVersionName)
	addOptInt("appVersionCode", input.AppVersionCode)
	addOptInt("simCardCount", input.SimCardCount)

	var out simp.Device
	if err := c.Request(ctx, http.MethodPatch, joinRoute("devices", deviceID), nil, body, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) GetCapabilities(ctx context.Context, deviceID string) (simp.Capabilities, error) {
	var out simp.Capabilities
	err := c.Request(ctx, http.MethodGet, joinRoute("devices", deviceID, "capabilities"), nil, nil, &out)
	return out, err
}

func (c *Client) SetScopes(ctx context.Context, deviceID string, scopes []simp.Scope) ([]simp.Scope, error) {
	if scopes == nil {
		scopes = []simp.Scope{}
	}
	var out struct {
		Grants []simp.Scope `json:"grants"`
	}
	err := c.Request(ctx, http.MethodPatch, joinRoute("devices", deviceID, "capabilities"), nil, map[string]any{"scopes": scopes}, &out)
	return out.Grants, err
}

func (c *Client) SubmitCommand(ctx context.Context, deviceID string, input simp.CommandInput) (*simp.CommandRecord, error) {
	if input.Params == nil {
		input.Params = map[string]any{}
	}
	if input.IdempotencyKey == "" {
		input.IdempotencyKey = simp.NewUUID()
	}
	var out simp.CommandRecord
	if err := c.Request(ctx, http.MethodPost, joinRoute("devices", deviceID, "commands"), nil, input, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) GetCommand(ctx context.Context, deviceID, commandID string) (*simp.CommandRecord, error) {
	var out simp.CommandRecord
	if err := c.Request(ctx, http.MethodGet, joinRoute("devices", deviceID, "commands", commandID), nil, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// WaitCommand polls GET /devices/{id}/commands/{commandId} until status != "pending" or timeout elapses.
func (c *Client) WaitCommand(ctx context.Context, deviceID, commandID string, timeout time.Duration) (*simp.CommandRecord, error) {
	if timeout <= 0 {
		timeout = 15 * time.Second
	}
	deadline := time.Now().Add(timeout)
	delays := []time.Duration{
		25 * time.Millisecond,
		50 * time.Millisecond,
		100 * time.Millisecond,
		150 * time.Millisecond,
		250 * time.Millisecond,
		500 * time.Millisecond,
	}
	attempt := 0
	var last *simp.CommandRecord
	for {
		rec, err := c.GetCommand(ctx, deviceID, commandID)
		if err != nil {
			return nil, err
		}
		last = rec
		if rec.Status != "pending" {
			return rec, nil
		}
		rem := time.Until(deadline)
		if rem <= 0 {
			return last, nil
		}
		wait := delays[min(attempt, len(delays)-1)]
		if wait > rem {
			wait = rem
		}
		attempt++
		t := time.NewTimer(wait)
		select {
		case <-t.C:
		case <-ctx.Done():
			t.Stop()
			return nil, ctx.Err()
		}
	}
}

func ttlMsForWait(waitTimeout time.Duration) *int64 {
	ms := waitTimeout.Milliseconds()
	if ms <= 105_000 {
		return nil
	}
	ttl := min(int64(300_000), max(int64(120_000), ms+15_000))
	return &ttl
}

func (c *Client) submitAndMaybeWait(
	ctx context.Context,
	deviceID, cmdType string,
	params map[string]any,
	idempotencyKey string,
	waitTimeout time.Duration,
) (*simp.CommandRecord, error) {
	rec, err := c.SubmitCommand(ctx, deviceID, simp.CommandInput{
		Type:           cmdType,
		Params:         params,
		IdempotencyKey: idempotencyKey,
		TTLMs:          ttlMsForWait(waitTimeout),
	})
	if err != nil {
		return nil, err
	}
	if waitTimeout <= 0 || rec.Status != "pending" {
		return rec, nil
	}
	return c.WaitCommand(ctx, deviceID, rec.ID, waitTimeout)
}

func (c *Client) ListEvents(ctx context.Context, deviceID string, after int64, eventType string) ([]simp.DeviceEvent, error) {
	q := map[string]string{
		"after": strconv.FormatInt(after, 10),
	}
	if eventType != "" {
		q["type"] = eventType
	}
	var out []simp.DeviceEvent
	err := c.Request(ctx, http.MethodGet, joinRoute("devices", deviceID, "events"), q, nil, &out)
	return out, err
}

// ── SMS, MMS, Stats, Webhooks ──────────────────────────────────────────────

func (c *Client) SendSMS(ctx context.Context, deviceID string, input simp.SendSMSInput) (*simp.SendSMSResult, error) {
	var out simp.SendSMSResult
	if err := c.Request(ctx, http.MethodPost, joinRoute("devices", deviceID, "send-sms"), nil, input, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) SendBulkSMS(ctx context.Context, deviceID string, input simp.SendBulkSMSInput) (*simp.SendSMSResult, error) {
	var out simp.SendSMSResult
	if err := c.Request(ctx, http.MethodPost, joinRoute("devices", deviceID, "send-bulk-sms"), nil, input, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// SMSUnsealParams configures Android's outgoing SMS rate-limit overrides via sms.unseal.
type SMSUnsealParams struct {
	Enabled    *bool `json:"enabled,omitempty"`
	MaxCount   *int  `json:"maxCount,omitempty"`
	IntervalMs *int  `json:"intervalMs,omitempty"`
	Reboot     *bool `json:"reboot,omitempty"`
}

func (c *Client) SMSUnseal(ctx context.Context, deviceID string, params SMSUnsealParams, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	body := map[string]any{}
	if params.Enabled != nil {
		body["enabled"] = *params.Enabled
	}
	if params.MaxCount != nil {
		body["maxCount"] = *params.MaxCount
	}
	if params.IntervalMs != nil {
		body["intervalMs"] = *params.IntervalMs
	}
	if params.Reboot != nil {
		body["reboot"] = *params.Reboot
	}
	return c.submitAndMaybeWait(ctx, deviceID, "sms.unseal", body, idempotencyKey, wait)
}

func (c *Client) ReceiveSMS(ctx context.Context, deviceID string, input simp.ReceiveSMSInput) (*simp.Sms, error) {
	var out simp.Sms
	if err := c.Request(ctx, http.MethodPost, joinRoute("devices", deviceID, "receive-sms"), nil, input, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) UpdateSMSStatus(ctx context.Context, deviceID string, input simp.UpdateSMSStatusInput) (simp.UpdateSMSStatusResult, error) {
	var out simp.UpdateSMSStatusResult
	err := c.Request(ctx, http.MethodPatch, joinRoute("devices", deviceID, "sms-status"), nil, input, &out)
	return out, err
}

func (c *Client) GetMessages(ctx context.Context, deviceID string, opts simp.ListSmsOptions) (simp.Paginated[simp.Sms], error) {
	q := map[string]string{}
	if opts.Type != "" {
		q["type"] = opts.Type
	}
	if opts.Page > 0 {
		q["page"] = strconv.Itoa(opts.Page)
	}
	if opts.Limit > 0 {
		q["limit"] = strconv.Itoa(opts.Limit)
	}
	var out simp.Paginated[simp.Sms]
	err := c.Request(ctx, http.MethodGet, joinRoute("devices", deviceID, "messages"), q, nil, &out)
	return out, err
}

func (c *Client) GetReceivedSMS(ctx context.Context, deviceID string, opts simp.ListSmsOptions) (simp.Paginated[simp.Sms], error) {
	q := map[string]string{}
	if opts.Page > 0 {
		q["page"] = strconv.Itoa(opts.Page)
	}
	if opts.Limit > 0 {
		q["limit"] = strconv.Itoa(opts.Limit)
	}
	var out simp.Paginated[simp.Sms]
	err := c.Request(ctx, http.MethodGet, joinRoute("devices", deviceID, "get-received-sms"), q, nil, &out)
	return out, err
}

func (c *Client) GetSMS(ctx context.Context, deviceID, smsID string) (*simp.Sms, error) {
	var out simp.Sms
	if err := c.Request(ctx, http.MethodGet, joinRoute("devices", deviceID, "sms", smsID), nil, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) GetSmsBatch(ctx context.Context, deviceID, batchID string) (*simp.SmsBatchWithMessages, error) {
	var out simp.SmsBatchWithMessages
	if err := c.Request(ctx, http.MethodGet, joinRoute("devices", deviceID, "sms-batch", batchID), nil, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) GetMedia(ctx context.Context, deviceID, mediaID string) (*simp.Media, error) {
	var out simp.Media
	if err := c.Request(ctx, http.MethodGet, joinRoute("devices", deviceID, "media", mediaID), nil, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) GetStats(ctx context.Context) (simp.Stats, error) {
	var out simp.Stats
	err := c.Request(ctx, http.MethodGet, "stats", nil, nil, &out)
	return out, err
}

func (c *Client) CreateWebhook(ctx context.Context, input simp.CreateWebhookInput) (*simp.WebhookSubscription, error) {
	var out simp.WebhookSubscription
	if err := c.Request(ctx, http.MethodPost, "webhooks", nil, input, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) ListWebhooks(ctx context.Context) ([]simp.WebhookSubscription, error) {
	var out []simp.WebhookSubscription
	err := c.Request(ctx, http.MethodGet, "webhooks", nil, nil, &out)
	return out, err
}

func (c *Client) GetWebhook(ctx context.Context, webhookID string) (*simp.WebhookSubscription, error) {
	var out simp.WebhookSubscription
	if err := c.Request(ctx, http.MethodGet, joinRoute("webhooks", webhookID), nil, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) UpdateWebhook(ctx context.Context, webhookID string, input simp.WebhookSubscriptionUpdate) (*simp.WebhookSubscription, error) {
	var out simp.WebhookSubscription
	if err := c.Request(ctx, http.MethodPatch, joinRoute("webhooks", webhookID), nil, input, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

func (c *Client) ListWebhookNotifications(ctx context.Context, opts simp.ListNotificationsOptions) (simp.Paginated[simp.WebhookNotification], error) {
	q := map[string]string{}
	if opts.Page > 0 {
		q["page"] = strconv.Itoa(opts.Page)
	}
	if opts.Limit > 0 {
		q["limit"] = strconv.Itoa(opts.Limit)
	}
	if opts.WebhookSubscriptionID != "" {
		q["webhookSubscriptionId"] = opts.WebhookSubscriptionID
	}
	if opts.Event != "" {
		q["event"] = opts.Event
	}
	var out simp.Paginated[simp.WebhookNotification]
	err := c.Request(ctx, http.MethodGet, "webhooks/notifications", q, nil, &out)
	return out, err
}

// ── Typed Module Command Helpers (All 7 Scopes) ────────────────────────────

// Voice
func (c *Client) VoicePreflight(ctx context.Context, deviceID, idempotencyKey string) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "voice.preflight", map[string]any{}, idempotencyKey, 0)
}

func (c *Client) VoiceConfigure(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "voice.configure", params, idempotencyKey, 0)
}

func (c *Client) VoiceDial(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "voice.dial", params, idempotencyKey, 0)
}

func (c *Client) VoiceAnswer(ctx context.Context, deviceID, callID, idempotencyKey string) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "voice.answer", map[string]any{"callId": callID, "mode": "raw"}, idempotencyKey, 0)
}

func (c *Client) VoiceHangup(ctx context.Context, deviceID, callID, idempotencyKey string) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "voice.hangup", map[string]any{"callId": callID}, idempotencyKey, 0)
}

func (c *Client) VoiceDTMF(ctx context.Context, deviceID, callID, digit, idempotencyKey string) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "voice.dtmf", map[string]any{"callId": callID, "digit": digit}, idempotencyKey, 0)
}

// Notifications
func (c *Client) NotificationsList(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "notifications.list", params, idempotencyKey, wait)
}

func (c *Client) NotificationsDismiss(ctx context.Context, deviceID, key, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "notifications.dismiss", map[string]any{"key": key}, idempotencyKey, wait)
}

func (c *Client) NotificationsAction(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "notifications.action", params, idempotencyKey, wait)
}

func (c *Client) NotificationsConfigure(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "notifications.configure", params, idempotencyKey, wait)
}

// Signals
func (c *Client) SignalsStatus(ctx context.Context, deviceID, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "signals.status", map[string]any{}, idempotencyKey, wait)
}

func (c *Client) SignalsCallLog(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "signals.call_log", params, idempotencyKey, wait)
}

func (c *Client) SignalsSmsLog(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "signals.sms_log", params, idempotencyKey, wait)
}

// UI
func (c *Client) UITree(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "ui.tree", params, idempotencyKey, wait)
}

func (c *Client) UIFind(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "ui.find", params, idempotencyKey, wait)
}

func (c *Client) UITap(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "ui.tap", params, idempotencyKey, wait)
}

func (c *Client) UIType(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "ui.type", params, idempotencyKey, wait)
}

func (c *Client) UIScroll(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "ui.scroll", params, idempotencyKey, wait)
}

func (c *Client) UIGesture(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "ui.gesture", params, idempotencyKey, wait)
}

func (c *Client) UIGlobal(ctx context.Context, deviceID, action, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "ui.global", map[string]any{"action": action}, idempotencyKey, wait)
}

func (c *Client) UIWait(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "ui.wait", params, idempotencyKey, wait)
}

func (c *Client) UIScreenshot(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "ui.screenshot", params, idempotencyKey, wait)
}

func (c *Client) UIService(ctx context.Context, deviceID string, enabled bool, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "ui.service", map[string]any{"enabled": enabled}, idempotencyKey, wait)
}

func validateNewOutputFilePath(outPath string) (string, error) {
	if strings.TrimSpace(outPath) == "" {
		return "", errors.New("output file path is required")
	}
	target, err := filepath.Abs(outPath)
	if err != nil {
		return "", err
	}
	parent := filepath.Dir(target)
	st, err := os.Stat(parent)
	if err != nil || !st.IsDir() {
		return "", fmt.Errorf("cannot write %s: parent directory does not exist", target)
	}
	if _, err := os.Lstat(target); err == nil {
		return "", fmt.Errorf("cannot write %s: file already exists", target)
	}
	return target, nil
}

// UIScreenshotToFile queues ui.screenshot, waits for completion, and writes the decoded image bytes
// atomically with O_CREATE|O_EXCL (never clobbering existing files or symlinks).
func (c *Client) UIScreenshotToFile(
	ctx context.Context,
	deviceID, outPath string,
	params map[string]any,
	idempotencyKey string,
	wait time.Duration,
) (*simp.CommandRecord, string, error) {
	target, err := validateNewOutputFilePath(outPath)
	if err != nil {
		return nil, "", err
	}
	if wait <= 0 {
		wait = 15 * time.Second
	}
	rec, err := c.UIScreenshot(ctx, deviceID, params, idempotencyKey, wait)
	if err != nil {
		return nil, "", err
	}
	if rec.Status == "pending" {
		return nil, "", fmt.Errorf("screenshot command %s is still pending after %v", rec.ID, wait)
	}
	if rec.Status != "succeeded" {
		errMsg := ""
		if rec.Error != nil && *rec.Error != "" {
			errMsg = ": " + *rec.Error
		}
		return nil, "", fmt.Errorf("screenshot command %s %s%s", rec.ID, rec.Status, errMsg)
	}
	resMap, ok := rec.Result.(map[string]any)
	if !ok {
		return nil, "", fmt.Errorf("screenshot command %s returned invalid result", rec.ID)
	}
	b64Data, ok := resMap["data"].(string)
	if !ok || b64Data == "" {
		return nil, "", fmt.Errorf("screenshot command %s returned no image data", rec.ID)
	}
	imgBytes, err := base64.StdEncoding.DecodeString(b64Data)
	if err != nil {
		return nil, "", fmt.Errorf("decode screenshot base64: %w", err)
	}

	f, err := os.OpenFile(target, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o644)
	if err != nil {
		return nil, "", fmt.Errorf("cannot write %s: %w", target, err)
	}
	_, wErr := f.Write(imgBytes)
	cErr := f.Close()
	if wErr != nil {
		_ = os.Remove(target)
		return nil, "", fmt.Errorf("cannot write %s: %w", target, wErr)
	}
	if cErr != nil {
		_ = os.Remove(target)
		return nil, "", fmt.Errorf("cannot write %s: %w", target, cErr)
	}

	metaCopy := make(map[string]any, len(resMap))
	for k, v := range resMap {
		if k != "data" {
			metaCopy[k] = v
		}
	}
	metaCopy["path"] = target
	rec.Result = metaCopy
	return rec, target, nil
}

// ── Screen Start, Stop, Connect, Record ────────────────────────────────────

func (c *Client) ScreenStart(
	ctx context.Context,
	deviceID string,
	params map[string]any,
	idempotencyKey string,
	wait time.Duration,
) (*simp.CommandRecord, string, error) {
	p := make(map[string]any, len(params)+1)
	for k, v := range params {
		p[k] = v
	}
	sessionID, _ := p["sessionId"].(string)
	if sessionID == "" {
		sessionID = simp.NewUUID()
		p["sessionId"] = sessionID
	}
	if idempotencyKey == "" {
		idempotencyKey = "screen.start:" + sessionID
	}
	rec, err := c.submitAndMaybeWait(ctx, deviceID, "screen.start", p, idempotencyKey, wait)
	return rec, sessionID, err
}

func (c *Client) ScreenStop(
	ctx context.Context,
	deviceID, sessionID, idempotencyKey string,
	wait time.Duration,
) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "screen.stop", map[string]any{"sessionId": sessionID}, idempotencyKey, wait)
}

// ScreenConnect dials /devices/{id}/screen/{sessionId} as a consumer and returns a live screen.ScreenClient.
func (c *Client) ScreenConnect(ctx context.Context, deviceID, sessionID string, opts screen.ClientOptions) (*screen.ScreenClient, error) {
	hdr := http.Header{}
	c.applyAuthHeaders(hdr)
	if opts.Dialer == nil {
		d := c.wsDialer
		opts.Dialer = &d
	}
	return screen.Dial(ctx, c.wsURL(joinRoute("devices", deviceID, "screen", sessionID)), hdr, opts)
}

// ScreenRecordInput configures ScreenRecord.
type ScreenRecordInput struct {
	OutPath  string
	Duration time.Duration // 500ms..60s (defaults to 5s)
	Codec    string
	MaxSize  *int
	MaxFps   *int
	BitRate  *int
	Wake     *bool
}

// ScreenRecordResult reports the outcome of ScreenRecord.
type ScreenRecordResult struct {
	SessionID    string `json:"sessionId"`
	Codec        string `json:"codec"`
	Width        int    `json:"width"`
	Height       int    `json:"height"`
	Frames       int    `json:"frames"`
	Keyframes    int    `json:"keyframes"`
	BytesWritten int64  `json:"bytesWritten"`
	EndedEarly   bool   `json:"endedEarly"`
	OutPath      string `json:"outPath"`
}

func formatCommandFailure(cmdType string, rec *simp.CommandRecord) error {
	msg := fmt.Sprintf("%s command %s %s", cmdType, rec.ID, rec.Status)
	if rec.Error != nil && *rec.Error != "" {
		msg += ": " + *rec.Error
	}
	return errors.New(msg)
}

// ScreenRecord connects to /devices/{id}/screen/{sessionId}, starts scrcpy-server-v3.3.3 (control: false),
// strips scrcpy stream/frame headers to write pure Annex-B .h264/.h265 packets to OutPath,
// and always dispatches screen.stop on exit.
func (c *Client) ScreenRecord(ctx context.Context, deviceID string, input ScreenRecordInput) (*ScreenRecordResult, error) {
	targetPath, err := validateNewOutputFilePath(input.OutPath)
	if err != nil {
		return nil, err
	}
	dur := input.Duration
	if dur <= 0 {
		dur = 5 * time.Second
	}
	if dur < 500*time.Millisecond || dur > 60*time.Second {
		return nil, errors.New("screen record duration must be between 500ms and 60s")
	}

	sessionID := simp.NewUUID()
	ctrlFalse := false
	sc, err := c.ScreenConnect(ctx, deviceID, sessionID, screen.ClientOptions{Control: &ctrlFalse})
	if err != nil {
		return nil, err
	}

	stopNeeded := false
	completed := false
	var outFile *os.File
	fileCreated := false

	defer func() {
		if outFile != nil {
			_ = outFile.Close()
		}
		if fileCreated && !completed {
			_ = os.Remove(targetPath)
		}
		_ = sc.Close(websocket.CloseNormalClosure, "Recording complete")
		if stopNeeded {
			stopCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			_, _ = c.ScreenStop(stopCtx, deviceID, sessionID, "screen.record.stop:"+sessionID, 0)
			cancel()
		}
	}()

	startParams := map[string]any{
		"sessionId": sessionID,
		"control":   false,
	}
	if input.Codec != "" {
		startParams["codec"] = input.Codec
	}
	if input.MaxSize != nil {
		startParams["maxSize"] = *input.MaxSize
	}
	if input.MaxFps != nil {
		startParams["maxFps"] = *input.MaxFps
	}
	if input.BitRate != nil {
		startParams["bitRate"] = *input.BitRate
	}
	if input.Wake != nil {
		startParams["wake"] = *input.Wake
	}

	startQueued, err := c.SubmitCommand(ctx, deviceID, simp.CommandInput{
		Type:           "screen.start",
		Params:         startParams,
		IdempotencyKey: "screen.record.start:" + sessionID,
	})
	if err != nil {
		return nil, err
	}
	stopNeeded = true
	if startQueued.Status != "pending" && startQueued.Status != "succeeded" {
		return nil, formatCommandFailure("screen.start", startQueued)
	}

	// Race video header arrival against screen.start command failure/expiry.
	startupCtx, cancelStartup := context.WithTimeout(ctx, 15*time.Second)
	defer cancelStartup()

	cmdErrCh := make(chan error, 1)
	if startQueued.Status == "pending" {
		go func() {
			delays := []time.Duration{40 * time.Millisecond, 60 * time.Millisecond, 100 * time.Millisecond, 150 * time.Millisecond, 250 * time.Millisecond}
			attempt := 0
			for {
				wait := delays[min(attempt, len(delays)-1)]
				attempt++
				t := time.NewTimer(wait)
				select {
				case <-t.C:
				case <-startupCtx.Done():
					t.Stop()
					return
				}
				rec, gErr := c.GetCommand(startupCtx, deviceID, startQueued.ID)
				if gErr != nil {
					var ce *ClientError
					if errors.As(gErr, &ce) && ce.Status >= 400 && ce.Status < 500 {
						cmdErrCh <- gErr
						return
					}
					continue
				}
				if rec.Status == "pending" {
					continue
				}
				if rec.Status == "succeeded" {
					return
				}
				cmdErrCh <- formatCommandFailure("screen.start", rec)
				return
			}
		}()
	}

	type videoStart struct {
		meta screen.VideoMetadata
		pkts <-chan screen.VideoPacket
		err  error
	}
	vCh := make(chan videoStart, 1)
	go func() {
		m, p, vErr := sc.WaitVideo(startupCtx)
		vCh <- videoStart{meta: m, pkts: p, err: vErr}
	}()

	var meta screen.VideoMetadata
	var pkts <-chan screen.VideoPacket
	select {
	case cErr := <-cmdErrCh:
		return nil, cErr
	case vs := <-vCh:
		cancelStartup()
		if vs.err != nil {
			if rec, gErr := c.GetCommand(ctx, deviceID, startQueued.ID); gErr == nil && rec.Status != "pending" && rec.Status != "succeeded" {
				return nil, formatCommandFailure("screen.start", rec)
			}
			return nil, vs.err
		}
		meta = vs.meta
		pkts = vs.pkts
	}

	outFile, err = os.OpenFile(targetPath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o644)
	if err != nil {
		return nil, fmt.Errorf("cannot write %s: %w", targetPath, err)
	}
	fileCreated = true

	frames := 0
	keyframes := 0
	var bytesWritten int64
	timedOut := false
	recordTimer := time.NewTimer(dur)
	defer recordTimer.Stop()

loop:
	for {
		select {
		case <-recordTimer.C:
			timedOut = true
			break loop
		case <-ctx.Done():
			return nil, ctx.Err()
		case pkt, ok := <-pkts:
			if !ok {
				break loop
			}
			if len(pkt.Data) > 0 {
				n, wErr := outFile.Write(pkt.Data)
				bytesWritten += int64(n)
				if wErr != nil {
					return nil, wErr
				}
			}
			if !pkt.Config {
				frames++
				if pkt.Keyframe {
					keyframes++
				}
			}
		}
	}

	if err := outFile.Close(); err != nil {
		outFile = nil
		return nil, err
	}
	outFile = nil

	if frames == 0 || bytesWritten == 0 {
		return nil, fmt.Errorf("screen recording on session %s ended without any video frames", sessionID)
	}

	completed = true
	return &ScreenRecordResult{
		SessionID:    sessionID,
		Codec:        meta.Codec,
		Width:        meta.Width,
		Height:       meta.Height,
		Frames:       frames,
		Keyframes:    keyframes,
		BytesWritten: bytesWritten,
		EndedEarly:   !timedOut,
		OutPath:      targetPath,
	}, nil
}

// ── Data & App Management Commands (Contacts, Clipboard, Files, Apps) ──────

func (c *Client) ContactsList(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "data.contacts.list", params, idempotencyKey, wait)
}

func (c *Client) ContactsUpsert(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "data.contacts.upsert", params, idempotencyKey, wait)
}

func (c *Client) ContactsDelete(ctx context.Context, deviceID, lookupKey, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "data.contacts.delete", map[string]any{"lookupKey": lookupKey}, idempotencyKey, wait)
}

func (c *Client) ClipboardGet(ctx context.Context, deviceID, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "data.clipboard.get", map[string]any{}, idempotencyKey, wait)
}

func (c *Client) ClipboardSet(ctx context.Context, deviceID, text, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "data.clipboard.set", map[string]any{"text": text}, idempotencyKey, wait)
}

func (c *Client) FilesList(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "data.files.list", params, idempotencyKey, wait)
}

func (c *Client) FilesStat(ctx context.Context, deviceID, remotePath, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "data.files.stat", map[string]any{"path": remotePath}, idempotencyKey, wait)
}

func (c *Client) FilesMkdir(ctx context.Context, deviceID, remotePath string, parents *bool, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	p := map[string]any{"path": remotePath}
	if parents != nil {
		p["parents"] = *parents
	}
	return c.submitAndMaybeWait(ctx, deviceID, "data.files.mkdir", p, idempotencyKey, wait)
}

func (c *Client) FilesDelete(ctx context.Context, deviceID, remotePath string, recursive *bool, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	p := map[string]any{"path": remotePath}
	if recursive != nil {
		p["recursive"] = *recursive
	}
	return c.submitAndMaybeWait(ctx, deviceID, "data.files.delete", p, idempotencyKey, wait)
}

func (c *Client) AppsList(ctx context.Context, deviceID string, params map[string]any, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "data.apps.list", params, idempotencyKey, wait)
}

func (c *Client) AppsLaunch(ctx context.Context, deviceID, packageName, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	return c.submitAndMaybeWait(ctx, deviceID, "data.apps.launch", map[string]any{"packageName": packageName}, idempotencyKey, wait)
}

func (c *Client) AppsUninstall(ctx context.Context, deviceID, packageName string, keepData *bool, idempotencyKey string, wait time.Duration) (*simp.CommandRecord, error) {
	p := map[string]any{"packageName": packageName}
	if keepData != nil {
		p["keepData"] = *keepData
	}
	return c.submitAndMaybeWait(ctx, deviceID, "data.apps.uninstall", p, idempotencyKey, wait)
}

func deriveStreamID(commandType, givenKey string) string {
	if givenKey != "" {
		sum := sha256.Sum256([]byte("simp-stream:" + commandType + ":" + givenKey))
		return base64.RawURLEncoding.EncodeToString(sum[:])[:32]
	}
	var raw [16]byte
	if _, err := rand.Read(raw[:]); err != nil {
		panic("simp/client: crypto/rand failed: " + err.Error())
	}
	return base64.RawURLEncoding.EncodeToString(raw[:])
}

// FilesPullInput configures FilesPull.
type FilesPullInput struct {
	RemotePath     string
	OutPath        string
	WaitTimeout    time.Duration
	IdempotencyKey string
	TTLMs          *int64
}

// FilesPullResult reports the verified download outcome of FilesPull.
type FilesPullResult struct {
	CommandID  string `json:"commandId"`
	Type       string `json:"type"`
	Status     string `json:"status"`
	StreamID   string `json:"streamId"`
	Path       string `json:"path"`
	OutPath    string `json:"outPath"`
	Bytes      int64  `json:"bytes"`
	SHA256     string `json:"sha256"`
	FinishedAt *int64 `json:"finishedAt,omitempty"`
}

func asInt64ResultField(v any) (int64, bool) {
	switch n := v.(type) {
	case int:
		return int64(n), true
	case int64:
		return n, true
	case float64:
		if float64(int64(n)) == n {
			return int64(n), true
		}
		return 0, false
	case json.Number:
		i, err := n.Int64()
		return i, err == nil
	default:
		return 0, false
	}
}

// FilesPull streams a remote file from the device to OutPath over GET /devices/{id}/streams/{streamId},
// verifies both byte length and SHA-256 against the phone's command result, and unlinks OutPath on any failure or truncation.
func (c *Client) FilesPull(ctx context.Context, deviceID string, input FilesPullInput) (*FilesPullResult, error) {
	targetPath, err := validateNewOutputFilePath(input.OutPath)
	if err != nil {
		return nil, err
	}
	budget := input.WaitTimeout
	if budget <= 0 {
		budget = 60 * time.Second
	}

	streamID := deriveStreamID("data.files.pull", input.IdempotencyKey)
	idemKey := input.IdempotencyKey
	if idemKey == "" {
		idemKey = "data.files.pull:" + streamID
	}

	opCtx, cancelOp := context.WithTimeout(ctx, budget)
	defer cancelOp()

	ttlMs := input.TTLMs
	if ttlMs == nil {
		ttlMs = ttlMsForWait(budget)
	}
	queued, err := c.SubmitCommand(opCtx, deviceID, simp.CommandInput{
		Type: "data.files.pull",
		Params: map[string]any{
			"path":     input.RemotePath,
			"streamId": streamID,
		},
		IdempotencyKey: idemKey,
		TTLMs:          ttlMs,
	})
	if err != nil {
		return nil, err
	}
	if queued.Status == "succeeded" {
		return nil, fmt.Errorf("data.files.pull command %s already succeeded for idempotency key %q and its ephemeral stream bytes were already consumed", queued.ID, idemKey)
	}
	if queued.Status != "pending" {
		return nil, formatCommandFailure("data.files.pull", queued)
	}

	type watchOutcome struct {
		rec *simp.CommandRecord
		err error
	}
	watchCh := make(chan watchOutcome, 1)
	wakePoll := make(chan struct{}, 1)
	stopPoll := make(chan struct{})
	defer close(stopPoll)

	go func() {
		delays := []time.Duration{25 * time.Millisecond, 50 * time.Millisecond, 100 * time.Millisecond, 150 * time.Millisecond, 250 * time.Millisecond, 500 * time.Millisecond}
		attempt := 0
		for {
			wait := delays[min(attempt, len(delays)-1)]
			attempt++
			t := time.NewTimer(wait)
			select {
			case <-t.C:
			case <-wakePoll:
				t.Stop()
			case <-stopPoll:
				t.Stop()
				return
			case <-opCtx.Done():
				t.Stop()
				watchCh <- watchOutcome{err: opCtx.Err()}
				return
			}
			latest, gErr := c.GetCommand(opCtx, deviceID, queued.ID)
			if gErr != nil {
				var ce *ClientError
				if errors.As(gErr, &ce) && ce.Status >= 400 && ce.Status < 500 {
					watchCh <- watchOutcome{err: gErr}
					cancelOp()
					return
				}
				continue
			}
			if latest.Status == "pending" {
				continue
			}
			if latest.Status != "succeeded" {
				fErr := formatCommandFailure("data.files.pull", latest)
				watchCh <- watchOutcome{rec: latest, err: fErr}
				cancelOp()
				return
			}
			watchCh <- watchOutcome{rec: latest}
			return
		}
	}()

	var outFile *os.File
	fileCreated := false
	completed := false
	defer func() {
		if outFile != nil {
			_ = outFile.Close()
		}
		if fileCreated && !completed {
			_ = os.Remove(targetPath)
		}
	}()

	bodyStream, err := c.GetStream(opCtx, joinRoute("devices", deviceID, "streams", streamID))
	if err != nil {
		select {
		case wo := <-watchCh:
			if wo.err != nil {
				return nil, wo.err
			}
		default:
		}
		return nil, err
	}
	defer bodyStream.Close()

	outFile, err = os.OpenFile(targetPath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o644)
	if err != nil {
		return nil, fmt.Errorf("cannot write %s: %w", targetPath, err)
	}
	fileCreated = true

	hasher := sha256.New()
	var bytesWritten int64
	buf := make([]byte, 32*1024)
	for {
		n, rErr := bodyStream.Read(buf)
		if n > 0 {
			if _, wErr := outFile.Write(buf[:n]); wErr != nil {
				return nil, wErr
			}
			hasher.Write(buf[:n])
			bytesWritten += int64(n)
		}
		if rErr != nil {
			if errors.Is(rErr, io.EOF) {
				break
			}
			select {
			case wo := <-watchCh:
				if wo.err != nil {
					return nil, wo.err
				}
			default:
			}
			return nil, fmt.Errorf("files pull stream truncated: %w", rErr)
		}
	}

	if err := outFile.Close(); err != nil {
		outFile = nil
		return nil, err
	}
	outFile = nil
	computedSHA := hex.EncodeToString(hasher.Sum(nil))

	select {
	case wakePoll <- struct{}{}:
	default:
	}

	var finalRec *simp.CommandRecord
	select {
	case wo := <-watchCh:
		if wo.err != nil {
			return nil, wo.err
		}
		finalRec = wo.rec
	case <-opCtx.Done():
		return nil, fmt.Errorf("data.files.pull command %s timed out after %v", queued.ID, budget)
	}

	if finalRec == nil || finalRec.Status == "pending" {
		latest, gErr := c.GetCommand(ctx, deviceID, queued.ID)
		if gErr != nil {
			return nil, gErr
		}
		finalRec = latest
	}
	if finalRec.Status != "succeeded" {
		return nil, formatCommandFailure("data.files.pull", finalRec)
	}

	resMap, _ := finalRec.Result.(map[string]any)
	reportedSize, sizeOk := asInt64ResultField(resMap["size"])
	if !sizeOk || reportedSize < 0 {
		return nil, errors.New("files pull integrity check failed: phone command result is missing valid integer size")
	}
	if reportedSize != bytesWritten {
		return nil, fmt.Errorf("files pull byte count mismatch: phone reported %d bytes, received %d bytes", reportedSize, bytesWritten)
	}
	reportedSHA, shaOk := resMap["sha256"].(string)
	if !shaOk || !hex64Re.MatchString(reportedSHA) {
		return nil, errors.New("files pull integrity check failed: phone command result is missing valid 64-hex sha256")
	}
	if strings.ToLower(reportedSHA) != computedSHA {
		return nil, fmt.Errorf("files pull SHA-256 mismatch: phone reported %s, received %s", reportedSHA, computedSHA)
	}

	completed = true
	return &FilesPullResult{
		CommandID:  finalRec.ID,
		Type:       "data.files.pull",
		Status:     "succeeded",
		StreamID:   streamID,
		Path:       input.RemotePath,
		OutPath:    targetPath,
		Bytes:      bytesWritten,
		SHA256:     computedSHA,
		FinishedAt: finalRec.FinishedAt,
	}, nil
}

// FilesPushInput configures FilesPush.
type FilesPushInput struct {
	InPath         string
	RemotePath     string
	Mode           string // "overwrite" (default), "append", or "create_new"
	Parents        *bool
	WaitTimeout    time.Duration
	IdempotencyKey string
	TTLMs          *int64
}

// AppsInstallInput configures AppsInstall.
type AppsInstallInput struct {
	APKPath                 string
	AllowDowngrade          *bool
	GrantRuntimePermissions *bool
	WaitTimeout             time.Duration
	IdempotencyKey          string
	TTLMs                   *int64
}

// StreamCommandResult reports the outcome of FilesPush and AppsInstall.
type StreamCommandResult struct {
	CommandID  string `json:"commandId"`
	Type       string `json:"type"`
	Status     string `json:"status"`
	StreamID   string `json:"streamId"`
	Bytes      int64  `json:"bytes"`
	Result     any    `json:"result,omitempty"`
	FinishedAt *int64 `json:"finishedAt,omitempty"`
}

func (c *Client) streamFileToDevice(
	ctx context.Context,
	deviceID, localPath string,
	requireNonEmpty bool,
	label, commandType string,
	buildParams func(streamID string) map[string]any,
	waitTimeout time.Duration,
	givenKey string,
	explicitTTL *int64,
) (*StreamCommandResult, error) {
	sourcePath, err := filepath.Abs(localPath)
	if err != nil {
		return nil, err
	}
	st, err := os.Stat(sourcePath)
	if err != nil {
		return nil, fmt.Errorf("cannot read %s: %w", sourcePath, err)
	}
	if !st.Mode().IsRegular() {
		return nil, fmt.Errorf("cannot read %s: not a regular file", sourcePath)
	}
	fileSize := st.Size()
	if requireNonEmpty && fileSize == 0 {
		return nil, fmt.Errorf("cannot %s %s: file is empty", label, sourcePath)
	}
	if fileSize > 536_870_912 {
		return nil, fmt.Errorf("cannot %s %s: file size %d exceeds 512 MiB stream limit", label, sourcePath, fileSize)
	}

	fh, err := os.Open(sourcePath)
	if err != nil {
		return nil, fmt.Errorf("cannot read %s: %w", sourcePath, err)
	}
	defer fh.Close()

	budget := waitTimeout
	if budget <= 0 {
		budget = 60 * time.Second
	}
	streamID := deriveStreamID(commandType, givenKey)
	idemKey := givenKey
	if idemKey == "" {
		idemKey = commandType + ":" + streamID
	}

	opCtx, cancelOp := context.WithTimeout(ctx, budget)
	defer cancelOp()

	ttlMs := explicitTTL
	if ttlMs == nil {
		ttlMs = ttlMsForWait(budget)
	}
	queued, err := c.SubmitCommand(opCtx, deviceID, simp.CommandInput{
		Type:           commandType,
		Params:         buildParams(streamID),
		IdempotencyKey: idemKey,
		TTLMs:          ttlMs,
	})
	if err != nil {
		return nil, err
	}
	if queued.Status == "succeeded" {
		return &StreamCommandResult{
			CommandID:  queued.ID,
			Type:       queued.Type,
			Status:     "succeeded",
			StreamID:   streamID,
			Bytes:      fileSize,
			Result:     queued.Result,
			FinishedAt: queued.FinishedAt,
		}, nil
	}
	if queued.Status != "pending" {
		return nil, formatCommandFailure(commandType, queued)
	}

	type watchOutcome struct {
		rec *simp.CommandRecord
		err error
	}
	watchCh := make(chan watchOutcome, 1)
	wakePoll := make(chan struct{}, 1)
	stopPoll := make(chan struct{})
	defer close(stopPoll)

	go func() {
		delays := []time.Duration{25 * time.Millisecond, 50 * time.Millisecond, 100 * time.Millisecond, 150 * time.Millisecond, 250 * time.Millisecond, 500 * time.Millisecond}
		attempt := 0
		for {
			wait := delays[min(attempt, len(delays)-1)]
			attempt++
			t := time.NewTimer(wait)
			select {
			case <-t.C:
			case <-wakePoll:
				t.Stop()
			case <-stopPoll:
				t.Stop()
				return
			case <-opCtx.Done():
				t.Stop()
				watchCh <- watchOutcome{err: opCtx.Err()}
				return
			}
			latest, gErr := c.GetCommand(opCtx, deviceID, queued.ID)
			if gErr != nil {
				var ce *ClientError
				if errors.As(gErr, &ce) && ce.Status >= 400 && ce.Status < 500 {
					watchCh <- watchOutcome{err: gErr}
					cancelOp()
					return
				}
				continue
			}
			if latest.Status == "pending" {
				continue
			}
			if latest.Status != "succeeded" {
				fErr := formatCommandFailure(commandType, latest)
				watchCh <- watchOutcome{rec: latest, err: fErr}
				cancelOp()
				return
			}
			watchCh <- watchOutcome{rec: latest}
			return
		}
	}()

	putOutcome, putErr := c.PutStream(opCtx, joinRoute("devices", deviceID, "streams", streamID), io.LimitReader(fh, fileSize), &fileSize)
	if putErr != nil {
		select {
		case wo := <-watchCh:
			if wo.err != nil {
				return nil, wo.err
			}
		default:
		}
		if latest, gErr := c.GetCommand(ctx, deviceID, queued.ID); gErr == nil && latest.Status != "pending" && latest.Status != "succeeded" {
			return nil, formatCommandFailure(commandType, latest)
		}
		return nil, putErr
	}

	select {
	case wakePoll <- struct{}{}:
	default:
	}

	var finalRec *simp.CommandRecord
	select {
	case wo := <-watchCh:
		if wo.err != nil {
			return nil, wo.err
		}
		finalRec = wo.rec
	case <-opCtx.Done():
		return nil, fmt.Errorf("%s command %s timed out after %v", commandType, queued.ID, budget)
	}

	if finalRec == nil || finalRec.Status == "pending" {
		latest, gErr := c.GetCommand(ctx, deviceID, queued.ID)
		if gErr != nil {
			return nil, gErr
		}
		finalRec = latest
	}
	if finalRec.Status != "succeeded" {
		return nil, formatCommandFailure(commandType, finalRec)
	}
	return &StreamCommandResult{
		CommandID:  finalRec.ID,
		Type:       finalRec.Type,
		Status:     "succeeded",
		StreamID:   streamID,
		Bytes:      putOutcome.Bytes,
		Result:     finalRec.Result,
		FinishedAt: finalRec.FinishedAt,
	}, nil
}

// FilesPush streams a local regular file (up to 512 MiB) to RemotePath on the phone over PUT /devices/{id}/streams/{streamId}.
func (c *Client) FilesPush(ctx context.Context, deviceID string, input FilesPushInput) (*StreamCommandResult, error) {
	return c.streamFileToDevice(
		ctx,
		deviceID,
		input.InPath,
		false,
		"push",
		"data.files.push",
		func(streamID string) map[string]any {
			p := map[string]any{
				"path":     input.RemotePath,
				"streamId": streamID,
			}
			if input.Mode != "" {
				p["mode"] = input.Mode
			}
			if input.Parents != nil {
				p["parents"] = *input.Parents
			}
			return p
		},
		input.WaitTimeout,
		input.IdempotencyKey,
		input.TTLMs,
	)
}

// AppsInstall streams a local non-empty .apk file (up to 512 MiB) directly into an Android PackageInstaller session on the phone.
func (c *Client) AppsInstall(ctx context.Context, deviceID string, input AppsInstallInput) (*StreamCommandResult, error) {
	return c.streamFileToDevice(
		ctx,
		deviceID,
		input.APKPath,
		true,
		"install",
		"data.apps.install",
		func(streamID string) map[string]any {
			p := map[string]any{
				"streamId": streamID,
			}
			if input.AllowDowngrade != nil {
				p["allowDowngrade"] = *input.AllowDowngrade
			}
			if input.GrantRuntimePermissions != nil {
				p["grantRuntimePermissions"] = *input.GrantRuntimePermissions
			}
			return p
		},
		input.WaitTimeout,
		input.IdempotencyKey,
		input.TTLMs,
	)
}
