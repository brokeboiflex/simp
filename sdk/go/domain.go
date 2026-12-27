package simp

import (
	"bytes"
	"encoding/json"
	"math"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

// Device represents a registered Android handset (spec/data-model.md).
// ApiKeyHash is never serialized to JSON so HTTP responses cannot leak it.
type Device struct {
	ID               string    `json:"id"`
	Enabled          bool      `json:"enabled"`
	FcmToken         *string   `json:"fcmToken"`
	ApiKeyHash       *string   `json:"-"`
	Brand            *string   `json:"brand"`
	Manufacturer     *string   `json:"manufacturer"`
	Model            *string   `json:"model"`
	Serial           *string   `json:"serial"`
	BuildID          *string   `json:"buildId"`
	OS               *string   `json:"os"`
	OSVersion        *string   `json:"osVersion"`
	AppVersionName   *string   `json:"appVersionName"`
	AppVersionCode   *int      `json:"appVersionCode"`
	SimCardCount     *int      `json:"simCardCount"`
	SentSmsCount     int       `json:"sentSmsCount"`
	ReceivedSmsCount int       `json:"receivedSmsCount"`
	CreatedAt        time.Time `json:"createdAt"`
	UpdatedAt        time.Time `json:"updatedAt"`
}

// RegisteredDevice is returned once by POST /devices, flattening Device fields
// alongside the one-time plain ApiKey (spec/schemas/registered-device.json).
type RegisteredDevice struct {
	Device Device
	ApiKey string
}

type registeredDeviceWire struct {
	ID               string    `json:"id"`
	Enabled          bool      `json:"enabled"`
	FcmToken         *string   `json:"fcmToken"`
	Brand            *string   `json:"brand"`
	Manufacturer     *string   `json:"manufacturer"`
	Model            *string   `json:"model"`
	Serial           *string   `json:"serial"`
	BuildID          *string   `json:"buildId"`
	OS               *string   `json:"os"`
	OSVersion        *string   `json:"osVersion"`
	AppVersionName   *string   `json:"appVersionName"`
	AppVersionCode   *int      `json:"appVersionCode"`
	SimCardCount     *int      `json:"simCardCount"`
	SentSmsCount     int       `json:"sentSmsCount"`
	ReceivedSmsCount int       `json:"receivedSmsCount"`
	CreatedAt        time.Time `json:"createdAt"`
	UpdatedAt        time.Time `json:"updatedAt"`
	ApiKey           string    `json:"apiKey"`
}

func (r RegisteredDevice) MarshalJSON() ([]byte, error) {
	d := r.Device
	return marshalNoEscapeHTML(registeredDeviceWire{
		ID:               d.ID,
		Enabled:          d.Enabled,
		FcmToken:         d.FcmToken,
		Brand:            d.Brand,
		Manufacturer:     d.Manufacturer,
		Model:            d.Model,
		Serial:           d.Serial,
		BuildID:          d.BuildID,
		OS:               d.OS,
		OSVersion:        d.OSVersion,
		AppVersionName:   d.AppVersionName,
		AppVersionCode:   d.AppVersionCode,
		SimCardCount:     d.SimCardCount,
		SentSmsCount:     d.SentSmsCount,
		ReceivedSmsCount: d.ReceivedSmsCount,
		CreatedAt:        d.CreatedAt.UTC(),
		UpdatedAt:        d.UpdatedAt.UTC(),
		ApiKey:           r.ApiKey,
	})
}

func (r *RegisteredDevice) UnmarshalJSON(data []byte) error {
	var w registeredDeviceWire
	if err := json.Unmarshal(data, &w); err != nil {
		return err
	}
	r.Device = Device{
		ID:               w.ID,
		Enabled:          w.Enabled,
		FcmToken:         w.FcmToken,
		Brand:            w.Brand,
		Manufacturer:     w.Manufacturer,
		Model:            w.Model,
		Serial:           w.Serial,
		BuildID:          w.BuildID,
		OS:               w.OS,
		OSVersion:        w.OSVersion,
		AppVersionName:   w.AppVersionName,
		AppVersionCode:   w.AppVersionCode,
		SimCardCount:     w.SimCardCount,
		SentSmsCount:     w.SentSmsCount,
		ReceivedSmsCount: w.ReceivedSmsCount,
		CreatedAt:        w.CreatedAt,
		UpdatedAt:        w.UpdatedAt,
	}
	r.ApiKey = w.ApiKey
	return nil
}

// SmsBatch groups one or more Sms messages created by a send request.
type SmsBatch struct {
	ID               string     `json:"id"`
	DeviceID         string     `json:"deviceId"`
	Message          *string    `json:"message"`
	RecipientCount   *int       `json:"recipientCount"`
	RecipientPreview *string    `json:"recipientPreview"`
	Status           string     `json:"status"`
	Error            *string    `json:"error"`
	CompletedAt      *time.Time `json:"completedAt"`
	SuccessCount     int        `json:"successCount"`
	FailureCount     int        `json:"failureCount"`
	CreatedAt        time.Time  `json:"createdAt"`
	UpdatedAt        time.Time  `json:"updatedAt"`
}

// MmsAttachment is stored attachment metadata without raw bytes.
type MmsAttachment struct {
	ID          string  `json:"id"`
	ContentType string  `json:"contentType"`
	Name        *string `json:"name"`
	Size        int     `json:"size"`
}

// MmsAttachmentInput is an inline base64 MMS attachment on send or receive.
type MmsAttachmentInput struct {
	ContentType string  `json:"contentType"`
	Name        *string `json:"name,omitempty"`
	Data        string  `json:"data"`
}

// Media is a stored MMS attachment with standard padded base64 Data.
type Media struct {
	ID          string    `json:"id"`
	DeviceID    string    `json:"deviceId"`
	ContentType string    `json:"contentType"`
	Name        *string   `json:"name"`
	Size        int       `json:"size"`
	Data        string    `json:"data"`
	CreatedAt   time.Time `json:"createdAt"`
}

// Sms represents a single SENT or RECEIVED SMS/MMS message.
type Sms struct {
	ID           string          `json:"id"`
	DeviceID     string          `json:"deviceId"`
	SmsBatchID   *string         `json:"smsBatchId"`
	Message      *string         `json:"message"`
	Subject      *string         `json:"subject"`
	Attachments  []MmsAttachment `json:"attachments"`
	Type         string          `json:"type"`
	Sender       *string         `json:"sender"`
	Recipient    *string         `json:"recipient"`
	Status       string          `json:"status"`
	ReceivedAt   *time.Time      `json:"receivedAt"`
	RequestedAt  *time.Time      `json:"requestedAt"`
	SentAt       *time.Time      `json:"sentAt"`
	DeliveredAt  *time.Time      `json:"deliveredAt"`
	FailedAt     *time.Time      `json:"failedAt"`
	ErrorCode    *string         `json:"errorCode"`
	ErrorMessage *string         `json:"errorMessage"`
	Metadata     map[string]any  `json:"metadata"`
	CreatedAt    time.Time       `json:"createdAt"`
	UpdatedAt    time.Time       `json:"updatedAt"`
}

// SmsBatchWithMessages is the wire payload of GET /devices/{id}/sms-batch/{batchId}.
type SmsBatchWithMessages struct {
	Batch    SmsBatch `json:"batch"`
	Messages []Sms    `json:"messages"`
}

// WebhookSubscription represents a webhook subscriber.
// SigningSecret is write-only and never serialized to JSON responses.
type WebhookSubscription struct {
	ID                      string     `json:"id"`
	IsActive                bool       `json:"isActive"`
	Events                  []string   `json:"events"`
	DeliveryURL             string     `json:"deliveryUrl"`
	SigningSecret           string     `json:"-"`
	SuccessfulDeliveryCount int        `json:"successfulDeliveryCount"`
	DeliveryFailureCount    int        `json:"deliveryFailureCount"`
	DeliveryAttemptCount    int        `json:"deliveryAttemptCount"`
	LastDeliveryAttemptAt   *time.Time `json:"lastDeliveryAttemptAt"`
	LastDeliverySuccessAt   *time.Time `json:"lastDeliverySuccessAt"`
	LastDeliveryFailureAt   *time.Time `json:"lastDeliveryFailureAt"`
	CreatedAt               time.Time  `json:"createdAt"`
	UpdatedAt               time.Time  `json:"updatedAt"`
}

// WebhookNotification represents one queued webhook delivery record.
type WebhookNotification struct {
	ID                       string         `json:"id"`
	WebhookSubscriptionID    string         `json:"webhookSubscriptionId"`
	Event                    string         `json:"event"`
	Payload                  map[string]any `json:"payload"`
	SmsID                    *string        `json:"smsId"`
	DeliveredAt              *time.Time     `json:"deliveredAt"`
	LastDeliveryAttemptAt    *time.Time     `json:"lastDeliveryAttemptAt"`
	NextDeliveryAttemptAt    *time.Time     `json:"nextDeliveryAttemptAt"`
	DeliveryAttemptCount     int            `json:"deliveryAttemptCount"`
	DeliveryAttemptAbortedAt *time.Time     `json:"deliveryAttemptAbortedAt"`
	CreatedAt                time.Time      `json:"createdAt"`
	UpdatedAt                time.Time      `json:"updatedAt"`
}

// PageMeta holds 1-based pagination metadata.
type PageMeta struct {
	Page       int `json:"page"`
	Limit      int `json:"limit"`
	Total      int `json:"total"`
	TotalPages int `json:"totalPages"`
}

// Paginated wraps a page of items and its PageMeta.
type Paginated[T any] struct {
	Meta PageMeta `json:"meta"`
	Data []T      `json:"data"`
}

// StatsTotals is the storage-level aggregate across all devices.
type StatsTotals struct {
	TotalSent     int `json:"totalSent"`
	TotalReceived int `json:"totalReceived"`
	TotalDevices  int `json:"totalDevices"`
}

// Stats is the wire payload of GET /stats.
type Stats struct {
	TotalSentSmsCount     int `json:"totalSentSmsCount"`
	TotalReceivedSmsCount int `json:"totalReceivedSmsCount"`
	TotalDeviceCount      int `json:"totalDeviceCount"`
}

// ApiError is the standard error envelope returned by non-2xx HTTP responses.
type ApiError struct {
	Success bool           `json:"success"`
	Error   string         `json:"error"`
	Details map[string]any `json:"details,omitempty"`
}

// isValidTextString reports whether s is valid UTF-8 and contains no NUL (\x00) bytes,
// which PostgreSQL text/text[]/jsonb columns reject with SQLSTATE 22P05.
func isValidTextString(s string) bool {
	return utf8.ValidString(s) && strings.IndexByte(s, 0) < 0
}

func isInvalidJSONNumber(val json.Number) bool {
	if len(val) == 0 || len(val) > 64 {
		return true
	}
	f, err := strconv.ParseFloat(string(val), 64)
	return err != nil || math.IsNaN(f) || math.IsInf(f, 0)
}

func hasInvalidJSONNumber(v any) bool {
	switch val := v.(type) {
	case nil, bool, string, *string, []string,
		int, int8, int16, int32, int64,
		uint, uint8, uint16, uint32, uint64,
		time.Time, MmsAttachment, []MmsAttachment:
		return false
	case json.Number:
		return isInvalidJSONNumber(val)
	case *json.Number:
		return val != nil && isInvalidJSONNumber(*val)
	case float64:
		return math.IsNaN(val) || math.IsInf(val, 0)
	case *float64:
		return val != nil && (math.IsNaN(*val) || math.IsInf(*val, 0))
	case float32:
		return math.IsNaN(float64(val)) || math.IsInf(float64(val), 0)
	case *float32:
		return val != nil && (math.IsNaN(float64(*val)) || math.IsInf(float64(*val), 0))
	case []any:
		for _, item := range val {
			if hasInvalidJSONNumber(item) {
				return true
			}
		}
		return false
	case []map[string]any:
		for _, item := range val {
			if hasInvalidJSONNumber(item) {
				return true
			}
		}
		return false
	case map[string]any:
		for _, item := range val {
			if hasInvalidJSONNumber(item) {
				return true
			}
		}
		return false
	default:
		raw, err := marshalNoEscapeHTML(val)
		if err != nil {
			return true
		}
		var generic any
		dec := json.NewDecoder(bytes.NewReader(raw))
		dec.UseNumber()
		if err := dec.Decode(&generic); err != nil {
			return true
		}
		return hasInvalidJSONNumber(generic)
	}
}

// HasInvalidJSONNumber recursively reports whether v contains any non-finite or
// out-of-range IEEE-754 number (such as 1e400, 1e3000, NaN, Inf, or >64-char json.Number).
func HasInvalidJSONNumber(v any) bool {
	return hasInvalidJSONNumber(v)
}

// HasInvalidTextValue recursively reports whether v contains any invalid UTF-8,
// lone UTF-16 surrogates, embedded NUL (\x00) bytes, or non-finite/overflow JSON numbers.
func HasInvalidTextValue(v any) bool {
	return hasInvalidTextValue(v)
}

// hasInvalidTextValue recursively reports whether v contains any string or map key
// with invalid UTF-8, lone UTF-16 surrogates, embedded NUL (\x00) bytes, or non-finite numbers.
func hasInvalidTextValue(v any) bool {
	switch val := v.(type) {
	case nil, bool,
		int, int8, int16, int32, int64,
		uint, uint8, uint16, uint32, uint64,
		time.Time:
		return false
	case json.Number:
		return isInvalidJSONNumber(val)
	case *json.Number:
		return val != nil && isInvalidJSONNumber(*val)
	case float64:
		return math.IsNaN(val) || math.IsInf(val, 0)
	case *float64:
		return val != nil && (math.IsNaN(*val) || math.IsInf(*val, 0))
	case float32:
		return math.IsNaN(float64(val)) || math.IsInf(float64(val), 0)
	case *float32:
		return val != nil && (math.IsNaN(float64(*val)) || math.IsInf(float64(*val), 0))
	case string:
		return !isValidTextString(val)
	case *string:
		return val != nil && !isValidTextString(*val)
	case []string:
		for _, s := range val {
			if !isValidTextString(s) {
				return true
			}
		}
		return false
	case []any:
		for _, item := range val {
			if hasInvalidTextValue(item) {
				return true
			}
		}
		return false
	case []map[string]any:
		for _, item := range val {
			if hasInvalidTextValue(item) {
				return true
			}
		}
		return false
	case map[string]any:
		for k, item := range val {
			if !isValidTextString(k) || hasInvalidTextValue(item) {
				return true
			}
		}
		return false
	case MmsAttachment:
		if !isValidTextString(val.ID) || !isValidTextString(val.ContentType) {
			return true
		}
		return val.Name != nil && !isValidTextString(*val.Name)
	case []MmsAttachment:
		for _, item := range val {
			if hasInvalidTextValue(item) {
				return true
			}
		}
		return false
	default:
		raw, err := marshalNoEscapeHTML(val)
		if err != nil {
			return true
		}
		if !utf8.Valid(raw) || bytes.IndexByte(raw, 0) >= 0 || HasLoneJSONSurrogate(raw) {
			return true
		}
		var generic any
		dec := json.NewDecoder(bytes.NewReader(raw))
		dec.UseNumber()
		if err := dec.Decode(&generic); err != nil {
			return true
		}
		return hasInvalidTextValue(generic)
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

// PublicData strips private/write-only credential fields (apiKeyHash, signingSecret)
// recursively from maps, slices, and Go structs (including nested map/any fields such as
// Sms.Metadata, CommandRecord.Params/Result, DeviceEvent.Data, and WebhookNotification.Payload).
func PublicData(v any) any {
	switch val := v.(type) {
	case nil, bool, string, json.Number,
		int, int8, int16, int32, int64,
		uint, uint8, uint16, uint32, uint64,
		float32, float64, time.Time:
		return val
	case map[string]any:
		out := make(map[string]any, len(val))
		for k, item := range val {
			if k == "apiKeyHash" || k == "signingSecret" {
				continue
			}
			out[k] = PublicData(item)
		}
		return out
	case []any:
		out := make([]any, len(val))
		for i, item := range val {
			out[i] = PublicData(item)
		}
		return out
	default:
		raw, err := marshalNoEscapeHTML(v)
		if err != nil {
			return v
		}
		var generic any
		dec := json.NewDecoder(bytes.NewReader(raw))
		dec.UseNumber()
		if err := dec.Decode(&generic); err != nil {
			return v
		}
		return PublicData(generic)
	}
}
