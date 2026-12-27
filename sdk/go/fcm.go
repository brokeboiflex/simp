package simp

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"
)

const (
	fcmOAuthScope   = "https://www.googleapis.com/auth/firebase.messaging"
	defaultTokenURI = "https://oauth2.googleapis.com/token"
)

// FcmConfig configures Firebase Cloud Messaging HTTP v1 dispatch.
type FcmConfig struct {
	ProjectID   string
	ClientEmail string
	PrivateKey  string
	TokenURI    string
	Endpoint    string
	HTTPClient  *http.Client
	// SendFunc, when non-nil, overrides HTTP dispatch (useful for tests or custom FCM relays).
	SendFunc func(ctx context.Context, msg FcmMessage) (FcmResponseItem, error)
}

// FcmAndroidConfig holds Android-specific FCM options.
type FcmAndroidConfig struct {
	Priority string `json:"priority,omitempty"`
}

// FcmNotification holds an optional FCM display notification block.
type FcmNotification struct {
	Title string `json:"title,omitempty"`
	Body  string `json:"body,omitempty"`
}

// FcmMessage is a single FCM HTTP v1 message payload.
type FcmMessage struct {
	Token        string            `json:"token"`
	Data         map[string]string `json:"data,omitempty"`
	Notification *FcmNotification  `json:"notification,omitempty"`
	Android      *FcmAndroidConfig `json:"android,omitempty"`
}

// FcmErrorInfo describes a per-message FCM failure.
type FcmErrorInfo struct {
	Code    string `json:"code,omitempty"`
	Message string `json:"message,omitempty"`
}

// FcmResponseItem is the outcome for a single FcmMessage in FcmSendResponse.
type FcmResponseItem struct {
	Success   bool          `json:"success"`
	MessageID string        `json:"messageId,omitempty"`
	Error     *FcmErrorInfo `json:"error,omitempty"`
}

// FcmSendResponse aggregates batch dispatch outcomes across messages.
type FcmSendResponse struct {
	SuccessCount int               `json:"successCount"`
	FailureCount int               `json:"failureCount"`
	Responses    []FcmResponseItem `json:"responses"`
}

// SmsTransport abstracts message dispatch so bare Sender uses FCM smsData
// while the SIMP Gateway injects durable signed commands (NewCommandTransport).
type SmsTransport interface {
	SendEach(ctx context.Context, messages []FcmMessage, deviceID string) (FcmSendResponse, error)
	SupportsMMS() bool
}

// WakeMessage builds the minimal FCM wake data message ({simpWake: "1"}) with high Android priority.
func WakeMessage(fcmToken string) FcmMessage {
	return FcmMessage{
		Token:   fcmToken,
		Data:    map[string]string{"simpWake": "1"},
		Android: &FcmAndroidConfig{Priority: "high"},
	}
}

// FcmClient dispatches data messages via the FCM HTTP v1 API using a service account RS256 JWT.
type FcmClient struct {
	cfg        FcmConfig
	endpoint   string
	tokenURI   string
	httpClient *http.Client
	rsaKey     *rsa.PrivateKey

	mu          sync.Mutex
	cachedToken string
	tokenExpiry time.Time
}

// NewFcmClient validates FcmConfig and constructs an FcmClient.
// Either set both ClientEmail and PrivateKey, or omit both (falling back to GOOGLE_APPLICATION_CREDENTIALS or SendFunc).
func NewFcmClient(cfg FcmConfig) (*FcmClient, error) {
	if cfg.SendFunc == nil && strings.TrimSpace(cfg.ProjectID) == "" {
		return nil, errors.New("Firebase projectId is required")
	}
	hasEmail := cfg.ClientEmail != ""
	hasKey := cfg.PrivateKey != ""
	if hasEmail != hasKey {
		return nil, errors.New("Set both Firebase clientEmail and privateKey, or omit both to use Application Default Credentials")
	}

	endpoint := cfg.Endpoint
	if endpoint == "" {
		endpoint = fmt.Sprintf("https://fcm.googleapis.com/v1/projects/%s/messages:send", url.PathEscape(cfg.ProjectID))
	}
	tokenURI := cfg.TokenURI
	if tokenURI == "" {
		tokenURI = defaultTokenURI
	}
	hc := cfg.HTTPClient
	if hc == nil {
		hc = &http.Client{Timeout: 15 * time.Second}
	}

	client := &FcmClient{
		cfg:        cfg,
		endpoint:   endpoint,
		tokenURI:   tokenURI,
		httpClient: hc,
	}

	if hasEmail && hasKey {
		key, err := parseRSAPrivateKey(strings.ReplaceAll(cfg.PrivateKey, `\n`, "\n"))
		if err != nil {
			return nil, fmt.Errorf("parse firebase private key: %w", err)
		}
		client.rsaKey = key
	} else if adcPath := os.Getenv("GOOGLE_APPLICATION_CREDENTIALS"); adcPath != "" && cfg.SendFunc == nil {
		if raw, err := os.ReadFile(adcPath); err == nil {
			var sa struct {
				ClientEmail string `json:"client_email"`
				PrivateKey  string `json:"private_key"`
				TokenURI    string `json:"token_uri"`
			}
			if json.Unmarshal(raw, &sa) == nil && sa.ClientEmail != "" && sa.PrivateKey != "" {
				if key, kErr := parseRSAPrivateKey(sa.PrivateKey); kErr == nil {
					client.cfg.ClientEmail = sa.ClientEmail
					client.rsaKey = key
					if sa.TokenURI != "" && cfg.TokenURI == "" {
						client.tokenURI = sa.TokenURI
					}
				}
			}
		}
	}

	return client, nil
}

func parseRSAPrivateKey(pemStr string) (*rsa.PrivateKey, error) {
	block, _ := pem.Decode([]byte(pemStr))
	if block == nil {
		return nil, errors.New("invalid PEM block")
	}
	if k, err := x509.ParsePKCS8PrivateKey(block.Bytes); err == nil {
		rsaKey, ok := k.(*rsa.PrivateKey)
		if !ok {
			return nil, errors.New("private key is not RSA")
		}
		return rsaKey, nil
	}
	return x509.ParsePKCS1PrivateKey(block.Bytes)
}

func (c *FcmClient) SupportsMMS() bool {
	return false
}

func (c *FcmClient) accessToken(ctx context.Context) (string, error) {
	c.mu.Lock()
	defer c.mu.Unlock()

	now := time.Now().UTC()
	if c.cachedToken != "" && now.Add(60*time.Second).Before(c.tokenExpiry) {
		return c.cachedToken, nil
	}
	if c.rsaKey == nil || c.cfg.ClientEmail == "" {
		return "", errors.New("FCM service account credentials are not configured")
	}

	headerJSON, _ := json.Marshal(map[string]string{
		"alg": "RS256",
		"typ": "JWT",
	})
	claimsJSON, _ := json.Marshal(map[string]any{
		"iss":   c.cfg.ClientEmail,
		"scope": fcmOAuthScope,
		"aud":   c.tokenURI,
		"iat":   now.Unix(),
		"exp":   now.Add(time.Hour).Unix(),
	})
	unsigned := base64.RawURLEncoding.EncodeToString(headerJSON) + "." + base64.RawURLEncoding.EncodeToString(claimsJSON)
	digest := sha256.Sum256([]byte(unsigned))
	sig, err := rsa.SignPKCS1v15(rand.Reader, c.rsaKey, crypto.SHA256, digest[:])
	if err != nil {
		return "", err
	}
	assertion := unsigned + "." + base64.RawURLEncoding.EncodeToString(sig)

	form := url.Values{}
	form.Set("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
	form.Set("assertion", assertion)

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.tokenURI, strings.NewReader(form.Encode()))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return "", fmt.Errorf("oauth2 token exchange HTTP %d: %s", resp.StatusCode, string(body))
	}
	var tok struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int64  `json:"expires_in"`
	}
	if err := json.Unmarshal(body, &tok); err != nil || tok.AccessToken == "" {
		return "", errors.New("invalid oauth2 token response")
	}
	expSec := tok.ExpiresIn
	if expSec <= 0 {
		expSec = 3600
	}
	c.cachedToken = tok.AccessToken
	c.tokenExpiry = now.Add(time.Duration(expSec) * time.Second)
	return c.cachedToken, nil
}

func (c *FcmClient) sendOneHTTP(ctx context.Context, token string, msg FcmMessage) FcmResponseItem {
	raw, err := marshalNoEscapeHTML(map[string]any{"message": msg})
	if err != nil {
		return FcmResponseItem{Success: false, Error: &FcmErrorInfo{Message: err.Error()}}
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, bytes.NewReader(raw))
	if err != nil {
		return FcmResponseItem{Success: false, Error: &FcmErrorInfo{Message: err.Error()}}
	}
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Content-Type", "application/json")
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return FcmResponseItem{Success: false, Error: &FcmErrorInfo{Message: err.Error()}}
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		var parsed struct {
			Error *struct {
				Status  string `json:"status"`
				Message string `json:"message"`
			} `json:"error"`
		}
		_ = json.Unmarshal(body, &parsed)
		code := fmt.Sprintf("%d", resp.StatusCode)
		errMsg := string(body)
		if parsed.Error != nil {
			if parsed.Error.Status != "" {
				code = parsed.Error.Status
			}
			if parsed.Error.Message != "" {
				errMsg = parsed.Error.Message
			}
		}
		return FcmResponseItem{
			Success: false,
			Error:   &FcmErrorInfo{Code: code, Message: errMsg},
		}
	}
	var okResp struct {
		Name string `json:"name"`
	}
	_ = json.Unmarshal(body, &okResp)
	return FcmResponseItem{
		Success:   true,
		MessageID: okResp.Name,
	}
}

// SendEach dispatches every message in messages and aggregates per-message outcomes.
func (c *FcmClient) SendEach(ctx context.Context, messages []FcmMessage, _ string) (FcmSendResponse, error) {
	if len(messages) == 0 {
		return FcmSendResponse{Responses: []FcmResponseItem{}}, nil
	}
	if c.cfg.SendFunc != nil {
		resps := make([]FcmResponseItem, len(messages))
		successCount := 0
		for i, m := range messages {
			item, err := c.cfg.SendFunc(ctx, m)
			if err != nil {
				item = FcmResponseItem{
					Success: false,
					Error:   &FcmErrorInfo{Message: err.Error()},
				}
			}
			if item.Success {
				successCount++
			}
			resps[i] = item
		}
		return FcmSendResponse{
			SuccessCount: successCount,
			FailureCount: len(messages) - successCount,
			Responses:    resps,
		}, nil
	}

	token, err := c.accessToken(ctx)
	if err != nil {
		return FcmSendResponse{}, err
	}
	resps := make([]FcmResponseItem, len(messages))
	const maxFcmConcurrency = 32
	workers := len(messages)
	if workers > maxFcmConcurrency {
		workers = maxFcmConcurrency
	}
	jobs := make(chan int, len(messages))
	for i := range messages {
		jobs <- i
	}
	close(jobs)

	var wg sync.WaitGroup
	wg.Add(workers)
	for w := 0; w < workers; w++ {
		go func() {
			defer wg.Done()
			for idx := range jobs {
				resps[idx] = c.sendOneHTTP(ctx, token, messages[idx])
			}
		}()
	}
	wg.Wait()

	successCount := 0
	for _, r := range resps {
		if r.Success {
			successCount++
		}
	}
	return FcmSendResponse{
		SuccessCount: successCount,
		FailureCount: len(messages) - successCount,
		Responses:    resps,
	}, nil
}
