package simp

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"regexp"
	"slices"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

// Scope identifies one of the 7 SIMP capability modules.
type Scope string

const (
	ScopeSMS           Scope = "sms"
	ScopeVoice         Scope = "voice"
	ScopeNotifications Scope = "notifications"
	ScopeSignals       Scope = "signals"
	ScopeUI            Scope = "ui"
	ScopeScreen        Scope = "screen"
	ScopeData          Scope = "data"
)

// AllScopes lists all 7 valid SIMP capability scopes in canonical order.
var AllScopes = []Scope{
	ScopeSMS,
	ScopeVoice,
	ScopeNotifications,
	ScopeSignals,
	ScopeUI,
	ScopeScreen,
	ScopeData,
}

// EventTypes lists all 6 valid SIMP device control event types.
var EventTypes = []string{
	"voice.call",
	"voice.health",
	"notifications.posted",
	"notifications.removed",
	"signals.status",
	"screen.session",
}

// Control protocol wire and state byte limits (spec/core/transport.md).
const (
	MaxCommandBytes          = 32768
	MaxResultBytes           = 131072
	MaxHealthBytes           = 16384
	MaxEventBytes            = 8192
	MaxPendingBytes          = 700000
	MaxCompletedCommandBytes = 262144
	maxSafeJSONInt           = 9007199254740991

	dispatchedL1SpillThreshold = 200
	dispatchedSpillChunk       = 150
	dispatchedPageTTLMs        = int64(72 * 3600 * 1000)
	maxDispatchedPages         = 2000
	dispatchedL1HardCap        = 4000
	maxEvictedCommands         = 300
)

var (
	ScreenSessionIDRe = regexp.MustCompile(`^[A-Za-z0-9_-]{8,64}$`)
	DataStreamIDRe    = regexp.MustCompile(`^[A-Za-z0-9_-]{16,64}$`)
	EnrollmentTokenRe = regexp.MustCompile(`^[A-Za-z0-9_-]{43,256}$`)
	DataAppPackageRe  = regexp.MustCompile(`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$`)

	packageNameRe = regexp.MustCompile(`^[a-zA-Z0-9._-]{1,256}$`)
	intlPhoneRe   = regexp.MustCompile(`^\+[1-9]\d{6,14}$`)
	dtmfDigitRe   = regexp.MustCompile(`^[0-9*#A-D]$`)
	sipHostRe     = regexp.MustCompile(`^[a-zA-Z0-9.-]+$`)
	sipIdentityRe = regexp.MustCompile(`^[a-zA-Z0-9+_.-]+$`)
)

// ProtectedDeleteRoots are top-level Android paths refused by data.files.delete when recursive is true.
var ProtectedDeleteRoots = map[string]bool{
	"/":                   true,
	"/data":               true,
	"/system":             true,
	"/vendor":             true,
	"/proc":               true,
	"/sys":                true,
	"/dev":                true,
	"/storage":            true,
	"/sdcard":             true,
	"/storage/emulated":   true,
	"/storage/emulated/0": true,
}

var (
	allScopeSet = map[Scope]bool{
		ScopeSMS: true, ScopeVoice: true, ScopeNotifications: true,
		ScopeSignals: true, ScopeUI: true, ScopeScreen: true, ScopeData: true,
	}
	allCommandTypes = map[string]bool{
		"sms.send": true, "mms.send": true, "sms.unseal": true,
		"voice.preflight": true, "voice.configure": true, "voice.dial": true, "voice.answer": true, "voice.hangup": true, "voice.dtmf": true,
		"notifications.list": true, "notifications.dismiss": true, "notifications.action": true, "notifications.configure": true,
		"signals.status": true, "signals.call_log": true, "signals.sms_log": true,
		"ui.tree": true, "ui.find": true, "ui.tap": true, "ui.type": true, "ui.scroll": true,
		"ui.gesture": true, "ui.global": true, "ui.wait": true, "ui.screenshot": true, "ui.service": true,
		"screen.start": true, "screen.stop": true,
		"data.contacts.list": true, "data.contacts.upsert": true, "data.contacts.delete": true,
		"data.clipboard.get": true, "data.clipboard.set": true,
		"data.files.list": true, "data.files.stat": true, "data.files.mkdir": true,
		"data.files.delete": true, "data.files.pull": true, "data.files.push": true,
		"data.apps.list": true, "data.apps.launch": true, "data.apps.install": true, "data.apps.uninstall": true,
	}
	allEventTypes = map[string]bool{
		"voice.call": true, "voice.health": true,
		"notifications.posted": true, "notifications.removed": true,
		"signals.status": true, "screen.session": true,
	}
	contactPhoneTypes          = map[string]bool{"mobile": true, "home": true, "work": true, "main": true, "other": true}
	contactEmailTypes          = map[string]bool{"home": true, "work": true, "other": true}
	dataFilePushModes          = map[string]bool{"overwrite": true, "append": true, "create_new": true}
	screenCodecs               = map[string]bool{"h264": true, "h265": true}
	screenSessionStates        = map[string]bool{"active": true, "ended": true, "failed": true}
	callLogTypes               = map[string]bool{"incoming": true, "outgoing": true, "missed": true, "rejected": true, "blocked": true, "voicemail": true, "all": true}
	smsLogBoxes                = map[string]bool{"inbox": true, "sent": true, "draft": true, "outbox": true, "failed": true, "all": true}
	notificationRemovedReasons = map[string]bool{"click": true, "cancel": true, "cancel_all": true, "app_cancel": true, "timeout": true, "listener_cancel": true, "other": true}
	signalStatusReasons        = map[string]bool{"initial": true, "battery": true, "network": true, "sim": true, "periodic": true}
	uiTreeFormats              = map[string]bool{"compact": true, "text": true, "json": true}
	uiDirections               = map[string]bool{"up": true, "down": true, "left": true, "right": true}
	uiTypeModes                = map[string]bool{"replace": true, "append": true, "clear": true}
	uiWaitStates               = map[string]bool{"present": true, "gone": true, "idle": true}
	uiScreenshotFormats        = map[string]bool{"webp": true, "jpeg": true}
	uiGlobalActions            = map[string]bool{
		"back": true, "home": true, "recents": true, "notifications": true, "quick_settings": true,
		"power_dialog": true, "lock_screen": true, "dismiss_notification_shade": true, "toggle_split_screen": true, "wake": true,
	}

	uiSelectorTextKeys  = []string{"text", "textContains", "description", "descriptionContains", "hint"}
	uiSelectorCleanKeys = []string{"resourceId", "className"}
	uiSelectorBoolKeys  = []string{"clickable", "editable", "scrollable", "focused", "checked", "enabled"}
	uiSelectorKeys      = []string{
		"text", "textContains", "description", "descriptionContains", "hint",
		"resourceId", "className", "packageName",
		"clickable", "editable", "scrollable", "focused", "checked", "enabled",
	}
	uiTypeSelectorKeys = []string{
		"textContains", "description", "descriptionContains", "hint",
		"resourceId", "className", "packageName",
		"clickable", "editable", "scrollable", "focused", "checked", "enabled",
	}
)

// Command is the signed command envelope sent to a device.
type Command struct {
	Version        int            `json:"version"`
	ID             string         `json:"id"`
	DeviceID       string         `json:"deviceId"`
	Type           string         `json:"type"`
	Scope          Scope          `json:"scope"`
	Params         map[string]any `json:"params"`
	IdempotencyKey string         `json:"idempotencyKey"`
	CreatedAt      int64          `json:"createdAt"`
	ExpiresAt      int64          `json:"expiresAt"`
}

// CommandRecord extends Command with execution lifecycle state.
type CommandRecord struct {
	Version        int            `json:"version"`
	ID             string         `json:"id"`
	DeviceID       string         `json:"deviceId"`
	Type           string         `json:"type"`
	Scope          Scope          `json:"scope"`
	Params         map[string]any `json:"params"`
	IdempotencyKey string         `json:"idempotencyKey"`
	CreatedAt      int64          `json:"createdAt"`
	ExpiresAt      int64          `json:"expiresAt"`
	Status         string         `json:"status"`
	Result         any            `json:"-"`
	HasResult      bool           `json:"-"`
	Error          *string        `json:"error,omitempty"`
	FinishedAt     *int64         `json:"finishedAt,omitempty"`

	smsExpiredReconciled bool
	cachedBytes          int
}

func (r *CommandRecord) jsonByteLen() int {
	if r.cachedBytes > 0 {
		return r.cachedBytes
	}
	b, err := r.MarshalJSON()
	if err != nil {
		return 0
	}
	r.cachedBytes = len(b)
	return r.cachedBytes
}

func commandSliceJSONBytes(cmds []CommandRecord) int {
	if len(cmds) == 0 {
		return 2
	}
	total := 2 + (len(cmds) - 1)
	for i := range cmds {
		total += cmds[i].jsonByteLen()
	}
	return total
}

func isSimpleJSONASCII(s string) bool {
	for i := 0; i < len(s); i++ {
		c := s[i]
		if c < 0x20 || c > 0x7e || c == '"' || c == '\\' {
			return false
		}
	}
	return true
}

func (r CommandRecord) MarshalJSON() ([]byte, error) {
	// Serialize in deterministic field order while preserving explicit null/falsy Result when HasResult is true.
	var buf bytes.Buffer
	buf.Grow(256)
	var valBuf bytes.Buffer
	var enc *json.Encoder
	writeEncoded := func(v any) error {
		if enc == nil {
			enc = json.NewEncoder(&valBuf)
			enc.SetEscapeHTML(false)
		}
		valBuf.Reset()
		if err := enc.Encode(v); err != nil {
			return err
		}
		b := valBuf.Bytes()
		if len(b) > 0 && b[len(b)-1] == '\n' {
			b = b[:len(b)-1]
		}
		buf.Write(b)
		return nil
	}
	writeStr := func(s string) error {
		if isSimpleJSONASCII(s) {
			buf.WriteByte('"')
			buf.WriteString(s)
			buf.WriteByte('"')
			return nil
		}
		return writeEncoded(s)
	}

	buf.WriteString(`{"version":`)
	buf.WriteString(strconv.Itoa(r.Version))
	buf.WriteString(`,"id":`)
	if err := writeStr(r.ID); err != nil {
		return nil, err
	}
	buf.WriteString(`,"deviceId":`)
	if err := writeStr(r.DeviceID); err != nil {
		return nil, err
	}
	buf.WriteString(`,"type":`)
	if err := writeStr(r.Type); err != nil {
		return nil, err
	}
	buf.WriteString(`,"scope":`)
	if err := writeStr(string(r.Scope)); err != nil {
		return nil, err
	}
	buf.WriteString(`,"params":`)
	if len(r.Params) == 0 {
		buf.WriteString(`{}`)
	} else if err := writeEncoded(r.Params); err != nil {
		return nil, err
	}
	buf.WriteString(`,"idempotencyKey":`)
	if err := writeStr(r.IdempotencyKey); err != nil {
		return nil, err
	}
	buf.WriteString(`,"createdAt":`)
	buf.WriteString(strconv.FormatInt(r.CreatedAt, 10))
	buf.WriteString(`,"expiresAt":`)
	buf.WriteString(strconv.FormatInt(r.ExpiresAt, 10))
	buf.WriteString(`,"status":`)
	if err := writeStr(r.Status); err != nil {
		return nil, err
	}
	if r.HasResult {
		buf.WriteString(`,"result":`)
		if err := writeEncoded(r.Result); err != nil {
			return nil, err
		}
	}
	if r.Error != nil {
		buf.WriteString(`,"error":`)
		if err := writeStr(*r.Error); err != nil {
			return nil, err
		}
	}
	if r.FinishedAt != nil {
		buf.WriteString(`,"finishedAt":`)
		buf.WriteString(strconv.FormatInt(*r.FinishedAt, 10))
	}
	buf.WriteByte('}')
	return buf.Bytes(), nil
}

func (r *CommandRecord) UnmarshalJSON(data []byte) error {
	type commandRecordBase struct {
		Version              int             `json:"version"`
		ID                   string          `json:"id"`
		DeviceID             string          `json:"deviceId"`
		Type                 string          `json:"type"`
		Scope                Scope           `json:"scope"`
		Params               map[string]any  `json:"params"`
		IdempotencyKey       string          `json:"idempotencyKey"`
		CreatedAt            int64           `json:"createdAt"`
		ExpiresAt            int64           `json:"expiresAt"`
		Status               string          `json:"status"`
		Result               json.RawMessage `json:"result"`
		Error                *string         `json:"error"`
		FinishedAt           *int64          `json:"finishedAt"`
		SmsExpiredReconciled bool            `json:"smsExpiredReconciled"`
	}
	var base commandRecordBase
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	if err := dec.Decode(&base); err != nil {
		return err
	}
	r.Version = base.Version
	r.ID = base.ID
	r.DeviceID = base.DeviceID
	r.Type = base.Type
	r.Scope = base.Scope
	r.Params = base.Params
	r.IdempotencyKey = base.IdempotencyKey
	r.CreatedAt = base.CreatedAt
	r.ExpiresAt = base.ExpiresAt
	r.Status = base.Status
	r.Error = base.Error
	r.FinishedAt = base.FinishedAt
	r.smsExpiredReconciled = base.SmsExpiredReconciled
	r.cachedBytes = 0
	if len(base.Result) > 0 {
		r.HasResult = true
		if bytes.Equal(bytes.TrimSpace(base.Result), []byte("null")) {
			r.Result = nil
		} else {
			var val any
			rDec := json.NewDecoder(bytes.NewReader(base.Result))
			rDec.UseNumber()
			if err := rDec.Decode(&val); err != nil {
				return err
			}
			r.Result = val
		}
	} else {
		r.HasResult = false
		r.Result = nil
	}
	return nil
}

func (r CommandRecord) Envelope() Command {
	return Command{
		Version:        r.Version,
		ID:             r.ID,
		DeviceID:       r.DeviceID,
		Type:           r.Type,
		Scope:          r.Scope,
		Params:         r.Params,
		IdempotencyKey: r.IdempotencyKey,
		CreatedAt:      r.CreatedAt,
		ExpiresAt:      r.ExpiresAt,
	}
}

// CommandDelivery is the signed wire frame delivered to a device over WS or GET /commands.
type CommandDelivery struct {
	Kind      string `json:"kind"`
	Payload   string `json:"payload"`
	Signature string `json:"signature"`
}

// CommandInput is the payload of POST /devices/{id}/commands.
type CommandInput struct {
	Type           string         `json:"type"`
	Params         map[string]any `json:"params"`
	IdempotencyKey string         `json:"idempotencyKey"`
	TTLMs          *int64         `json:"ttlMs,omitempty"`

	rawInvalidTTL bool
	rawUnknownKey string
	rawSurrogate  bool
}

func (in *CommandInput) UnmarshalJSON(data []byte) error {
	if !utf8.Valid(data) {
		return BadRequest("Invalid UTF-8")
	}
	if HasLoneJSONSurrogate(data) {
		in.rawSurrogate = true
	}
	var raw map[string]any
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	if err := dec.Decode(&raw); err != nil {
		return err
	}
	if raw == nil {
		return BadRequest("Expected object")
	}
	var extra any
	if err := dec.Decode(&extra); err != io.EOF {
		return BadRequest("Invalid JSON")
	}
	if hasInvalidJSONNumber(raw) {
		return BadRequest("Invalid number")
	}
	for k := range raw {
		if k != "type" && k != "params" && k != "idempotencyKey" && k != "ttlMs" {
			in.rawUnknownKey = k
		}
	}
	if t, ok := raw["type"].(string); ok {
		in.Type = t
	}
	if p, ok := raw["params"].(map[string]any); ok {
		in.Params = p
	}
	if idk, ok := raw["idempotencyKey"].(string); ok {
		in.IdempotencyKey = idk
	}
	if ttlRaw, exists := raw["ttlMs"]; exists {
		n, ok := asSafeInt(ttlRaw)
		if !ok {
			in.rawInvalidTTL = true
		} else {
			in.TTLMs = &n
		}
	}
	return nil
}

// ResultInput is the payload of POST /devices/{id}/results and WS {kind:"result"}.
type ResultInput struct {
	CommandID string  `json:"commandId"`
	Status    string  `json:"status"`
	Result    any     `json:"result,omitempty"`
	HasResult bool    `json:"-"`
	Error     *string `json:"error,omitempty"`

	rawInvalidError bool
	rawUnknownKey   string
	rawSurrogate    bool
}

func (in *ResultInput) UnmarshalJSON(data []byte) error {
	if !utf8.Valid(data) {
		return BadRequest("Invalid UTF-8")
	}
	if HasLoneJSONSurrogate(data) {
		in.rawSurrogate = true
	}
	var raw map[string]any
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	if err := dec.Decode(&raw); err != nil {
		return err
	}
	if raw == nil {
		return BadRequest("Expected object")
	}
	var extra any
	if err := dec.Decode(&extra); err != io.EOF {
		return BadRequest("Invalid JSON")
	}
	if hasInvalidJSONNumber(raw) {
		return BadRequest("Invalid number")
	}
	for k := range raw {
		if k != "commandId" && k != "status" && k != "result" && k != "error" {
			in.rawUnknownKey = k
		}
	}
	if cid, ok := raw["commandId"].(string); ok {
		in.CommandID = cid
	}
	if st, ok := raw["status"].(string); ok {
		in.Status = st
	}
	if res, exists := raw["result"]; exists {
		in.Result = res
		in.HasResult = true
	}
	if errRaw, exists := raw["error"]; exists && errRaw != nil {
		errStr, ok := errRaw.(string)
		if !ok {
			in.rawInvalidError = true
		} else {
			in.Error = &errStr
		}
	}
	return nil
}

// DeviceEvent is a stored SIMP device event with monotonic per-device sequence.
type DeviceEvent struct {
	ID        string         `json:"id"`
	Sequence  int64          `json:"sequence"`
	Type      string         `json:"type"`
	Data      map[string]any `json:"data"`
	CreatedAt int64          `json:"createdAt"`
}

// EventInput is the payload of POST /devices/{id}/events and WS {kind:"event"}.
type EventInput struct {
	ID   string         `json:"id"`
	Type string         `json:"type"`
	Data map[string]any `json:"data"`

	rawUnknownKey string
	rawSurrogate  bool
}

func (in *EventInput) UnmarshalJSON(data []byte) error {
	if !utf8.Valid(data) {
		return BadRequest("Invalid UTF-8")
	}
	if HasLoneJSONSurrogate(data) {
		in.rawSurrogate = true
	}
	var raw map[string]any
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	if err := dec.Decode(&raw); err != nil {
		return err
	}
	if raw == nil {
		return BadRequest("Expected object")
	}
	var extra any
	if err := dec.Decode(&extra); err != io.EOF {
		return BadRequest("Invalid JSON")
	}
	if hasInvalidJSONNumber(raw) {
		return BadRequest("Invalid number")
	}
	for k := range raw {
		if k != "id" && k != "type" && k != "data" {
			in.rawUnknownKey = k
		}
	}
	if id, ok := raw["id"].(string); ok {
		in.ID = id
	}
	if t, ok := raw["type"].(string); ok {
		in.Type = t
	}
	if d, ok := raw["data"].(map[string]any); ok {
		in.Data = d
	}
	return nil
}

// Capabilities describes a device's server grants, advertised capabilities, health, and online state.
type Capabilities struct {
	Grants       []Scope        `json:"grants"`
	Capabilities []Scope        `json:"capabilities"`
	Health       map[string]any `json:"health"`
	LastSeenAt   *int64         `json:"lastSeenAt"`
	Online       *bool          `json:"online,omitempty"`
}

// EnrollmentResult is returned by POST /enrollments.
type EnrollmentResult struct {
	Token     string `json:"token"`
	ExpiresAt int64  `json:"expiresAt"`
}

// ConsumedEnrollment holds the scopes and host metadata recovered when consuming a one-use enrollment token.
type ConsumedEnrollment struct {
	Scopes   []Scope
	Metadata map[string]any
}

// HasLoneJSONSurrogate scans raw JSON bytes for unpaired UTF-16 surrogate escapes (\uD800..\uDFFF)
// inside JSON string literals before Go's encoding/json replaces them with U+FFFD.
func HasLoneJSONSurrogate(raw []byte) bool {
	inString := false
	for i := 0; i < len(raw); i++ {
		b := raw[i]
		if !inString {
			if b == '"' {
				inString = true
			}
			continue
		}
		if b == '"' {
			inString = false
			continue
		}
		if b != '\\' {
			continue
		}
		i++
		if i >= len(raw) {
			break
		}
		if raw[i] != 'u' || i+4 >= len(raw) {
			continue
		}
		u1, ok1 := parseHex4(raw[i+1 : i+5])
		i += 4
		if !ok1 {
			continue
		}
		if u1 >= 0xDC00 && u1 <= 0xDFFF {
			return true
		}
		if u1 >= 0xD800 && u1 <= 0xDBFF {
			if i+6 >= len(raw) || raw[i+1] != '\\' || raw[i+2] != 'u' {
				return true
			}
			u2, ok2 := parseHex4(raw[i+3 : i+7])
			if !ok2 || u2 < 0xDC00 || u2 > 0xDFFF {
				return true
			}
			i += 6
		}
	}
	return false
}

func parseHex4(b []byte) (uint16, bool) {
	if len(b) != 4 {
		return 0, false
	}
	var out uint16
	for _, c := range b {
		out <<= 4
		switch {
		case c >= '0' && c <= '9':
			out |= uint16(c - '0')
		case c >= 'a' && c <= 'f':
			out |= uint16(c - 'a' + 10)
		case c >= 'A' && c <= 'F':
			out |= uint16(c - 'A' + 10)
		default:
			return 0, false
		}
	}
	return out, true
}

// ValidateScopes validates a non-duplicate slice of SIMP scopes.
func ValidateScopes(scopes []Scope) ([]Scope, error) {
	if scopes == nil {
		return nil, BadRequest("scopes must contain only sms, voice, notifications, signals, ui, screen, and/or data")
	}
	seen := make(map[Scope]bool, len(scopes))
	out := make([]Scope, 0, len(scopes))
	for _, s := range scopes {
		if !allScopeSet[s] {
			return nil, BadRequest("scopes must contain only sms, voice, notifications, signals, ui, screen, and/or data")
		}
		if seen[s] {
			return nil, BadRequest("scopes must not repeat a scope")
		}
		seen[s] = true
		out = append(out, s)
	}
	return out, nil
}

// ParseScopesAny validates an arbitrary JSON-decoded value as a Scope slice.
func ParseScopesAny(value any) ([]Scope, error) {
	switch v := value.(type) {
	case []Scope:
		return ValidateScopes(v)
	case []string:
		conv := make([]Scope, len(v))
		for i, s := range v {
			conv[i] = Scope(s)
		}
		return ValidateScopes(conv)
	case []any:
		conv := make([]Scope, len(v))
		for i, item := range v {
			s, ok := item.(string)
			if !ok {
				return nil, BadRequest("scopes must contain only sms, voice, notifications, signals, ui, screen, and/or data")
			}
			conv[i] = Scope(s)
		}
		return ValidateScopes(conv)
	default:
		return nil, BadRequest("scopes must contain only sms, voice, notifications, signals, ui, screen, and/or data")
	}
}

// ScopeOf returns the capability scope governing a command or event type.
func ScopeOf(typ string) (Scope, bool) {
	switch {
	case strings.HasPrefix(typ, "sms.") || strings.HasPrefix(typ, "mms."):
		return ScopeSMS, true
	case strings.HasPrefix(typ, "voice."):
		return ScopeVoice, true
	case strings.HasPrefix(typ, "notifications."):
		return ScopeNotifications, true
	case strings.HasPrefix(typ, "signals."):
		return ScopeSignals, true
	case strings.HasPrefix(typ, "ui."):
		return ScopeUI, true
	case strings.HasPrefix(typ, "screen."):
		return ScopeScreen, true
	case strings.HasPrefix(typ, "data."):
		return ScopeData, true
	default:
		return "", false
	}
}

// NormalizePosixPath lexically normalizes an absolute POSIX path.
func NormalizePosixPath(rawPath string) string {
	var segments []string
	for _, part := range strings.Split(rawPath, "/") {
		if part == "" || part == "." {
			continue
		}
		if part == ".." {
			if len(segments) > 0 {
				segments = segments[:len(segments)-1]
			}
		} else {
			segments = append(segments, part)
		}
	}
	return "/" + strings.Join(segments, "/")
}

func asSafeInt(v any) (int64, bool) {
	switch n := v.(type) {
	case int:
		return int64(n), true
	case int8:
		return int64(n), true
	case int16:
		return int64(n), true
	case int32:
		return int64(n), true
	case int64:
		if n < -maxSafeJSONInt || n > maxSafeJSONInt {
			return 0, false
		}
		return n, true
	case uint:
		if uint64(n) > maxSafeJSONInt {
			return 0, false
		}
		return int64(n), true
	case uint8:
		return int64(n), true
	case uint16:
		return int64(n), true
	case uint32:
		return int64(n), true
	case uint64:
		if n > maxSafeJSONInt {
			return 0, false
		}
		return int64(n), true
	case float64:
		if math.IsNaN(n) || math.IsInf(n, 0) || math.Trunc(n) != n || n < -maxSafeJSONInt || n > maxSafeJSONInt {
			return 0, false
		}
		return int64(n), true
	case float32:
		f := float64(n)
		if math.IsNaN(f) || math.IsInf(f, 0) || math.Trunc(f) != f {
			return 0, false
		}
		return int64(f), true
	case json.Number:
		s := n.String()
		if i, err := strconv.ParseInt(s, 10, 64); err == nil {
			if i < -maxSafeJSONInt || i > maxSafeJSONInt {
				return 0, false
			}
			return i, true
		}
		f, err := strconv.ParseFloat(s, 64)
		if err != nil || math.IsNaN(f) || math.IsInf(f, 0) || math.Trunc(f) != f || f < -maxSafeJSONInt || f > maxSafeJSONInt {
			return 0, false
		}
		return int64(f), true
	default:
		return 0, false
	}
}

func isNonNegInt(v any) bool {
	n, ok := asSafeInt(v)
	return ok && n >= 0
}

func isIntInRange(v any, minVal, maxVal int64) bool {
	n, ok := asSafeInt(v)
	return ok && n >= minVal && n <= maxVal
}

func isPackageName(v any) bool {
	s, ok := v.(string)
	return ok && utf8.ValidString(s) && packageNameRe.MatchString(s)
}

func isCleanString(v any, minRunes, maxRunes int) bool {
	s, ok := v.(string)
	if !ok || !utf8.ValidString(s) {
		return false
	}
	if strings.ContainsAny(s, "\r\n\x00") {
		return false
	}
	rc := utf8.RuneCountInString(s)
	return rc >= minRunes && rc <= maxRunes
}

func isJSONSchemaSpace(r rune) bool {
	switch r {
	case ' ', '\t', '\n', '\v', '\f', '\r',
		0x00a0, 0x1680,
		0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006, 0x2007, 0x2008, 0x2009, 0x200a,
		0x2028, 0x2029, 0x202f, 0x205f, 0x3000, 0xfeff:
		return true
	default:
		return false
	}
}

func isJSONSchemaBlank(s string) bool {
	for _, r := range s {
		if !isJSONSchemaSpace(r) {
			return false
		}
	}
	return true
}

func isNonBlankCleanString(v any, maxRunes int) bool {
	if !isCleanString(v, 1, maxRunes) {
		return false
	}
	return !isJSONSchemaBlank(v.(string))
}

func isNoNulString(v any, minRunes, maxRunes int) bool {
	s, ok := v.(string)
	if !ok || !utf8.ValidString(s) || strings.ContainsRune(s, 0) {
		return false
	}
	rc := utf8.RuneCountInString(s)
	return rc >= minRunes && rc <= maxRunes
}

func isDataSingleLineNonBlank(v any, minRunes, maxRunes int) bool {
	if !isNoNulString(v, minRunes, maxRunes) {
		return false
	}
	s := v.(string)
	return !strings.ContainsAny(s, "\r\n") && !isJSONSchemaBlank(s)
}

func isDataPath(v any) bool {
	return isNoNulString(v, 1, 4096) && strings.HasPrefix(v.(string), "/")
}

func isStrictAppPackageName(v any) bool {
	s, ok := v.(string)
	return ok && len(s) <= 255 && DataAppPackageRe.MatchString(s)
}

func asObjectSlice(v any) ([]map[string]any, bool) {
	switch arr := v.(type) {
	case []map[string]any:
		return arr, true
	case []any:
		out := make([]map[string]any, len(arr))
		for i, item := range arr {
			m, ok := item.(map[string]any)
			if !ok || m == nil {
				return nil, false
			}
			out[i] = m
		}
		return out, true
	default:
		return nil, false
	}
}

func asStringSlice(v any) ([]string, bool) {
	switch arr := v.(type) {
	case []string:
		return arr, true
	case []any:
		out := make([]string, len(arr))
		for i, item := range arr {
			s, ok := item.(string)
			if !ok {
				return nil, false
			}
			out[i] = s
		}
		return out, true
	default:
		return nil, false
	}
}

func asAnySlice(v any) ([]any, bool) {
	switch arr := v.(type) {
	case []any:
		return arr, true
	case []string:
		out := make([]any, len(arr))
		for i, s := range arr {
			out[i] = s
		}
		return out, true
	case []map[string]any:
		out := make([]any, len(arr))
		for i, m := range arr {
			out[i] = m
		}
		return out, true
	case []MmsAttachment:
		out := make([]any, len(arr))
		for i, m := range arr {
			out[i] = m
		}
		return out, true
	default:
		return nil, false
	}
}

func utf8JSONBytes(v any) int {
	raw, err := marshalNoEscapeHTML(v)
	if err != nil {
		return math.MaxInt32
	}
	return len(raw)
}

func checkAllowedKeys(obj map[string]any, keys []string, label string) error {
	allowed := make(map[string]bool, len(keys))
	for _, k := range keys {
		allowed[k] = true
	}
	for k := range obj {
		if !allowed[k] {
			return BadRequest(fmt.Sprintf("Unknown %s parameter: %s", label, k))
		}
	}
	return nil
}

func hasUISelector(p map[string]any, keys []string) bool {
	for _, k := range keys {
		if _, exists := p[k]; exists {
			return true
		}
	}
	return false
}

func validateUISelector(p map[string]any, allowText bool) error {
	for _, k := range uiSelectorTextKeys {
		if !allowText && k == "text" {
			continue
		}
		if v, exists := p[k]; exists && !isNoNulString(v, 1, 512) {
			return BadRequest("Invalid " + k)
		}
	}
	for _, k := range uiSelectorCleanKeys {
		if v, exists := p[k]; exists && !isNonBlankCleanString(v, 256) {
			return BadRequest("Invalid " + k)
		}
	}
	if v, exists := p["packageName"]; exists && !isPackageName(v) {
		return BadRequest("Invalid packageName")
	}
	for _, k := range uiSelectorBoolKeys {
		if v, exists := p[k]; exists {
			if _, ok := v.(bool); !ok {
				return BadRequest("Invalid " + k)
			}
		}
	}
	return nil
}

func checkUINodeRef(p map[string]any) (bool, error) {
	snapVal, hasSnap := p["snapshotId"]
	nodeVal, hasNode := p["nodeId"]
	if hasSnap != hasNode {
		return false, BadRequest("snapshotId and nodeId must be provided together")
	}
	if !hasSnap {
		return false, nil
	}
	if !isNonBlankCleanString(snapVal, 128) {
		return false, BadRequest("Invalid snapshotId")
	}
	if !isIntInRange(nodeVal, 1, 100000) {
		return false, BadRequest("Invalid nodeId")
	}
	return true, nil
}

func validateLogWindow(p map[string]any) error {
	var sinceVal, untilVal int64
	hasSince := false
	hasUntil := false
	if v, exists := p["since"]; exists {
		if !isNonNegInt(v) {
			return BadRequest("Invalid since")
		}
		sinceVal, _ = asSafeInt(v)
		hasSince = true
	}
	if v, exists := p["until"]; exists {
		if !isNonNegInt(v) {
			return BadRequest("Invalid until")
		}
		untilVal, _ = asSafeInt(v)
		hasUntil = true
	}
	if hasSince && hasUntil && sinceVal > untilVal {
		return BadRequest("since must be <= until")
	}
	if v, exists := p["afterId"]; exists && !isNonNegInt(v) {
		return BadRequest("Invalid afterId")
	}
	if v, exists := p["limit"]; exists && !isIntInRange(v, 1, 100) {
		return BadRequest("Invalid limit")
	}
	if v, exists := p["order"]; exists {
		s, ok := v.(string)
		if !ok || (s != "asc" && s != "desc") {
			return BadRequest("Invalid order")
		}
	}
	return nil
}

// ValidateCommand validates all 43 SIMP v1 command types and returns the governing Scope.
func ValidateCommand(input CommandInput) (Scope, error) {
	if input.rawSurrogate {
		return "", BadRequest("Command contains invalid UTF-16 lone surrogate")
	}
	if input.rawUnknownKey != "" {
		return "", BadRequest("Unknown command field: " + input.rawUnknownKey)
	}
	if input.rawInvalidTTL {
		return "", BadRequest("Invalid command TTL")
	}
	if input.Params == nil {
		return "", BadRequest("Expected object")
	}
	if !allCommandTypes[input.Type] {
		return "", BadRequest("Unknown command type")
	}
	if !utf8.ValidString(input.IdempotencyKey) {
		return "", BadRequest("idempotencyKey must be valid UTF-8")
	}
	if strings.IndexByte(input.IdempotencyKey, 0) >= 0 {
		return "", BadRequest("idempotencyKey contains invalid characters")
	}
	idkLen := utf8.RuneCountInString(input.IdempotencyKey)
	if idkLen < 1 || idkLen > 128 {
		return "", BadRequest("idempotencyKey is required (1-128 characters)")
	}
	if hasInvalidTextValue(input.Params) {
		return "", BadRequest("Command params contain invalid characters")
	}
	scope, _ := ScopeOf(input.Type)
	maxTTL := int64(300000)
	if input.Type == "sms.send" || input.Type == "mms.send" {
		maxTTL = 86400000
	}
	if input.TTLMs != nil && (*input.TTLMs < 1000 || *input.TTLMs > maxTTL) {
		return "", BadRequest("Invalid command TTL")
	}

	p := input.Params
	requireCleanText := func(key string, maxLen int) (string, error) {
		v, ok := p[key]
		if !ok || !isCleanString(v, 1, maxLen) {
			return "", BadRequest("Invalid " + key)
		}
		return v.(string), nil
	}

	switch input.Type {
	case "voice.preflight":
		if err := checkAllowedKeys(p, nil, input.Type); err != nil {
			return "", err
		}

	case "voice.dial":
		if err := checkAllowedKeys(p, []string{"number", "mode", "sipTarget", "simNumber"}, input.Type); err != nil {
			return "", err
		}
		num, err := requireCleanText("number", 16)
		if err != nil {
			return "", err
		}
		if !intlPhoneRe.MatchString(num) {
			return "", BadRequest("Use an international phone number")
		}
		mode, ok := p["mode"].(string)
		if !ok || (mode != "sip" && mode != "raw") {
			return "", BadRequest("mode must be sip or raw")
		}
		if _, exists := p["sipTarget"]; exists {
			if _, err := requireCleanText("sipTarget", 128); err != nil {
				return "", err
			}
		}

	case "voice.answer":
		if err := checkAllowedKeys(p, []string{"callId", "mode"}, input.Type); err != nil {
			return "", err
		}
		if _, err := requireCleanText("callId", 128); err != nil {
			return "", err
		}
		if mode, _ := p["mode"].(string); mode != "raw" {
			return "", BadRequest("Explicit answers use raw mode")
		}

	case "voice.hangup":
		if err := checkAllowedKeys(p, []string{"callId"}, input.Type); err != nil {
			return "", err
		}
		if _, err := requireCleanText("callId", 128); err != nil {
			return "", err
		}

	case "voice.dtmf":
		if err := checkAllowedKeys(p, []string{"callId", "digit"}, input.Type); err != nil {
			return "", err
		}
		if _, err := requireCleanText("callId", 128); err != nil {
			return "", err
		}
		digit, ok := p["digit"].(string)
		if !ok || !dtmfDigitRe.MatchString(digit) {
			return "", BadRequest("Invalid DTMF digit")
		}

	case "voice.configure":
		if err := checkAllowedKeys(p, []string{"host", "port", "username", "password", "inboundNumber", "simNumber"}, input.Type); err != nil {
			return "", err
		}
		host, err := requireCleanText("host", 256)
		if err != nil {
			return "", err
		}
		username, err := requireCleanText("username", 256)
		if err != nil {
			return "", err
		}
		if _, err := requireCleanText("password", 256); err != nil {
			return "", err
		}
		inbound, err := requireCleanText("inboundNumber", 256)
		if err != nil {
			return "", err
		}
		if !sipHostRe.MatchString(host) {
			return "", BadRequest("Invalid SIP host")
		}
		if !sipIdentityRe.MatchString(username) || !sipIdentityRe.MatchString(inbound) {
			return "", BadRequest("Invalid SIP identity")
		}
		if portRaw, exists := p["port"]; exists && !isIntInRange(portRaw, 1, 65535) {
			return "", BadRequest("Invalid SIP port")
		}

	case "sms.send":
		if err := checkAllowedKeys(p, []string{"smsId", "smsBatchId", "message", "recipients", "simNumber"}, input.Type); err != nil {
			return "", err
		}
		smsID, _ := p["smsId"].(string)
		batchID, _ := p["smsBatchId"].(string)
		msg, msgOk := p["message"].(string)
		recs, recsOk := asStringSlice(p["recipients"])
		if !IsUUID(smsID) || !IsUUID(batchID) || !msgOk || msg == "" || !recsOk || len(recs) != 1 || isJSONSchemaBlank(recs[0]) {
			return "", BadRequest("Invalid SMS command")
		}

	case "mms.send":
		if err := checkAllowedKeys(p, []string{"smsId", "smsBatchId", "message", "recipients", "subject", "attachments", "simNumber"}, input.Type); err != nil {
			return "", err
		}
		smsID, _ := p["smsId"].(string)
		batchID, _ := p["smsBatchId"].(string)
		_, msgOk := p["message"].(string)
		recs, recsOk := asStringSlice(p["recipients"])
		if !IsUUID(smsID) || !IsUUID(batchID) || !msgOk || !recsOk || len(recs) != 1 || isJSONSchemaBlank(recs[0]) {
			return "", BadRequest("Invalid MMS command")
		}
		if subjRaw, exists := p["subject"]; exists {
			subj, ok := subjRaw.(string)
			if !ok || !utf8.ValidString(subj) || subj == "" || utf8.RuneCountInString(subj) > MaxMmsSubject {
				return "", BadRequest("Invalid MMS command")
			}
		}
		atts, attsOk := asAnySlice(p["attachments"])
		if !attsOk || len(atts) == 0 || len(atts) > MaxMmsAttachments {
			return "", BadRequest("Invalid MMS command")
		}
		for _, item := range atts {
			if !IsAttachmentMetadata(item) {
				return "", BadRequest("Invalid MMS command")
			}
		}

	case "sms.unseal":
		if err := checkAllowedKeys(p, []string{"enabled", "maxCount", "intervalMs", "reboot"}, input.Type); err != nil {
			return "", err
		}
		enabledVal := true
		if v, exists := p["enabled"]; exists {
			b, ok := v.(bool)
			if !ok {
				return "", BadRequest("Invalid enabled")
			}
			enabledVal = b
		}
		_, hasMaxCount := p["maxCount"]
		if hasMaxCount && !isIntInRange(p["maxCount"], 1, 2147483647) {
			return "", BadRequest("Invalid maxCount")
		}
		_, hasIntervalMs := p["intervalMs"]
		if hasIntervalMs && !isIntInRange(p["intervalMs"], 1, 86400000) {
			return "", BadRequest("Invalid intervalMs")
		}
		if v, exists := p["reboot"]; exists {
			if _, ok := v.(bool); !ok {
				return "", BadRequest("Invalid reboot")
			}
		}
		if !enabledVal && (hasMaxCount || hasIntervalMs) {
			return "", BadRequest("maxCount and intervalMs must be omitted when enabled is false")
		}

	case "notifications.list":
		if err := checkAllowedKeys(p, []string{"packageName", "includeOngoing", "limit"}, input.Type); err != nil {
			return "", err
		}
		if v, exists := p["packageName"]; exists && !isPackageName(v) {
			return "", BadRequest("Invalid packageName")
		}
		if v, exists := p["includeOngoing"]; exists {
			if _, ok := v.(bool); !ok {
				return "", BadRequest("Invalid includeOngoing")
			}
		}
		if v, exists := p["limit"]; exists && !isIntInRange(v, 1, 100) {
			return "", BadRequest("Invalid limit")
		}

	case "notifications.dismiss":
		if err := checkAllowedKeys(p, []string{"key"}, input.Type); err != nil {
			return "", err
		}
		if !isNonBlankCleanString(p["key"], 512) {
			return "", BadRequest("Invalid key")
		}

	case "notifications.action":
		if err := checkAllowedKeys(p, []string{"key", "actionIndex", "replyText"}, input.Type); err != nil {
			return "", err
		}
		if !isNonBlankCleanString(p["key"], 512) {
			return "", BadRequest("Invalid key")
		}
		if !isIntInRange(p["actionIndex"], 0, 19) {
			return "", BadRequest("Invalid actionIndex")
		}
		if v, exists := p["replyText"]; exists {
			s, ok := v.(string)
			if !ok || !utf8.ValidString(s) || strings.ContainsRune(s, 0) || isJSONSchemaBlank(s) {
				return "", BadRequest("Invalid replyText")
			}
			rc := utf8.RuneCountInString(s)
			if rc < 1 || rc > 2000 {
				return "", BadRequest("Invalid replyText")
			}
		}

	case "notifications.configure":
		if err := checkAllowedKeys(p, []string{"allowPackages", "denyPackages", "includeOngoing", "maxTextLength"}, input.Type); err != nil {
			return "", err
		}
		_, hasAllow := p["allowPackages"]
		_, hasDeny := p["denyPackages"]
		_, hasOngoing := p["includeOngoing"]
		_, hasMaxLen := p["maxTextLength"]
		if !hasAllow && !hasDeny && !hasOngoing && !hasMaxLen {
			return "", BadRequest("notifications.configure requires at least one setting")
		}
		for _, field := range []string{"allowPackages", "denyPackages"} {
			if rawList, exists := p[field]; exists {
				pkgs, ok := asStringSlice(rawList)
				if !ok || len(pkgs) > 100 {
					return "", BadRequest("Invalid " + field)
				}
				seen := make(map[string]bool, len(pkgs))
				for _, pkg := range pkgs {
					if !isPackageName(pkg) {
						return "", BadRequest("Invalid " + field)
					}
					if seen[pkg] {
						return "", BadRequest("Duplicate package name in " + field)
					}
					seen[pkg] = true
				}
			}
		}
		if v, exists := p["includeOngoing"]; exists {
			if _, ok := v.(bool); !ok {
				return "", BadRequest("Invalid includeOngoing")
			}
		}
		if v, exists := p["maxTextLength"]; exists && !isIntInRange(v, 64, 2000) {
			return "", BadRequest("Invalid maxTextLength")
		}

	case "signals.status":
		if err := checkAllowedKeys(p, nil, input.Type); err != nil {
			return "", err
		}

	case "signals.call_log":
		if err := checkAllowedKeys(p, []string{"since", "until", "afterId", "type", "number", "limit", "order"}, input.Type); err != nil {
			return "", err
		}
		if err := validateLogWindow(p); err != nil {
			return "", err
		}
		if v, exists := p["type"]; exists {
			s, ok := v.(string)
			if !ok || !callLogTypes[s] {
				return "", BadRequest("Invalid call log type")
			}
		}
		if v, exists := p["number"]; exists && !isCleanString(v, 1, 64) {
			return "", BadRequest("Invalid number")
		}

	case "signals.sms_log":
		if err := checkAllowedKeys(p, []string{"since", "until", "afterId", "box", "address", "limit", "order", "maxBodyLength"}, input.Type); err != nil {
			return "", err
		}
		if err := validateLogWindow(p); err != nil {
			return "", err
		}
		if v, exists := p["box"]; exists {
			s, ok := v.(string)
			if !ok || !smsLogBoxes[s] {
				return "", BadRequest("Invalid SMS log box")
			}
		}
		if v, exists := p["address"]; exists && !isCleanString(v, 1, 64) {
			return "", BadRequest("Invalid address")
		}
		if v, exists := p["maxBodyLength"]; exists && !isIntInRange(v, 0, 2000) {
			return "", BadRequest("Invalid maxBodyLength")
		}

	case "ui.tree":
		if err := checkAllowedKeys(p, []string{"format", "singleWindow", "includeInvisible", "includeOccluded", "maxDepth", "maxNodes", "packageName"}, input.Type); err != nil {
			return "", err
		}
		if v, exists := p["format"]; exists {
			s, ok := v.(string)
			if !ok || !uiTreeFormats[s] {
				return "", BadRequest("Invalid format")
			}
		}
		for _, k := range []string{"singleWindow", "includeInvisible", "includeOccluded"} {
			if v, exists := p[k]; exists {
				if _, ok := v.(bool); !ok {
					return "", BadRequest("Invalid " + k)
				}
			}
		}
		if v, exists := p["maxDepth"]; exists && !isIntInRange(v, 1, 50) {
			return "", BadRequest("Invalid maxDepth")
		}
		if v, exists := p["maxNodes"]; exists && !isIntInRange(v, 1, 500) {
			return "", BadRequest("Invalid maxNodes")
		}
		if v, exists := p["packageName"]; exists && !isPackageName(v) {
			return "", BadRequest("Invalid packageName")
		}

	case "ui.find":
		allowed := append(slices.Clone(uiSelectorKeys), "singleWindow", "includeInvisible", "includeOccluded", "limit")
		if err := checkAllowedKeys(p, allowed, input.Type); err != nil {
			return "", err
		}
		if err := validateUISelector(p, true); err != nil {
			return "", err
		}
		if !hasUISelector(p, uiSelectorKeys) {
			return "", BadRequest("ui.find requires at least one selector field")
		}
		for _, k := range []string{"singleWindow", "includeInvisible", "includeOccluded"} {
			if v, exists := p[k]; exists {
				if _, ok := v.(bool); !ok {
					return "", BadRequest("Invalid " + k)
				}
			}
		}
		if v, exists := p["limit"]; exists && !isIntInRange(v, 1, 100) {
			return "", BadRequest("Invalid limit")
		}

	case "ui.tap":
		allowed := append([]string{"snapshotId", "nodeId"}, uiSelectorKeys...)
		allowed = append(allowed, "index", "x", "y", "longPress", "doubleTap", "durationMs", "fallbackToGesture")
		if err := checkAllowedKeys(p, allowed, input.Type); err != nil {
			return "", err
		}
		nodeRef, err := checkUINodeRef(p)
		if err != nil {
			return "", err
		}
		xRaw, hasX := p["x"]
		yRaw, hasY := p["y"]
		if hasX != hasY {
			return "", BadRequest("x and y must be provided together")
		}
		coords := hasX
		if coords && (!isIntInRange(xRaw, 0, 32767) || !isIntInRange(yRaw, 0, 32767)) {
			return "", BadRequest("Invalid coordinates")
		}
		if err := validateUISelector(p, true); err != nil {
			return "", err
		}
		selector := hasUISelector(p, uiSelectorKeys)
		modes := 0
		if nodeRef {
			modes++
		}
		if coords {
			modes++
		}
		if selector {
			modes++
		}
		if modes != 1 {
			return "", BadRequest("ui.tap requires exactly one of snapshotId+nodeId, x+y, or selector")
		}
		if idxRaw, exists := p["index"]; exists {
			if !selector {
				return "", BadRequest("index requires a selector")
			}
			if !isIntInRange(idxRaw, 0, 499) {
				return "", BadRequest("Invalid index")
			}
		}
		longPress := false
		if v, exists := p["longPress"]; exists {
			b, ok := v.(bool)
			if !ok {
				return "", BadRequest("Invalid longPress")
			}
			longPress = b
		}
		doubleTap := false
		if v, exists := p["doubleTap"]; exists {
			b, ok := v.(bool)
			if !ok {
				return "", BadRequest("Invalid doubleTap")
			}
			doubleTap = b
		}
		if longPress && doubleTap {
			return "", BadRequest("longPress and doubleTap cannot both be true")
		}
		if durRaw, exists := p["durationMs"]; exists {
			if doubleTap {
				return "", BadRequest("durationMs cannot be used with doubleTap")
			}
			minDur := int64(1)
			if longPress {
				minDur = 400
			}
			if !isIntInRange(durRaw, minDur, 10000) {
				return "", BadRequest("Invalid durationMs")
			}
		}
		if fbRaw, exists := p["fallbackToGesture"]; exists {
			if _, ok := fbRaw.(bool); !ok {
				return "", BadRequest("Invalid fallbackToGesture")
			}
			if coords {
				return "", BadRequest("fallbackToGesture cannot be used with coordinates")
			}
		}

	case "ui.type":
		allowed := append([]string{"snapshotId", "nodeId"}, uiTypeSelectorKeys...)
		allowed = append(allowed, "index", "text", "mode", "submit")
		if err := checkAllowedKeys(p, allowed, input.Type); err != nil {
			return "", err
		}
		nodeRef, err := checkUINodeRef(p)
		if err != nil {
			return "", err
		}
		if err := validateUISelector(p, false); err != nil {
			return "", err
		}
		selector := hasUISelector(p, uiTypeSelectorKeys)
		if nodeRef && selector {
			return "", BadRequest("ui.type cannot combine snapshotId+nodeId with selector fields")
		}
		if idxRaw, exists := p["index"]; exists {
			if !selector {
				return "", BadRequest("index requires a selector")
			}
			if !isIntInRange(idxRaw, 0, 499) {
				return "", BadRequest("Invalid index")
			}
		}
		mode := "replace"
		if modeRaw, exists := p["mode"]; exists {
			s, ok := modeRaw.(string)
			if !ok || !uiTypeModes[s] {
				return "", BadRequest("Invalid mode")
			}
			mode = s
		}
		textRaw, hasText := p["text"]
		if mode == "clear" {
			if hasText {
				return "", BadRequest("text must be omitted when mode is clear")
			}
		} else {
			minLen := 0
			if mode == "append" {
				minLen = 1
			}
			if !hasText || !isNoNulString(textRaw, minLen, 4000) {
				return "", BadRequest("Invalid text")
			}
		}
		if subRaw, exists := p["submit"]; exists {
			if _, ok := subRaw.(bool); !ok {
				return "", BadRequest("Invalid submit")
			}
		}

	case "ui.scroll":
		allowed := []string{"direction", "snapshotId", "nodeId", "steps", "durationMs", "settleMs", "timeoutMs", "findTextContains", "findDescriptionContains", "findResourceId"}
		if err := checkAllowedKeys(p, allowed, input.Type); err != nil {
			return "", err
		}
		dir, ok := p["direction"].(string)
		if !ok || !uiDirections[dir] {
			return "", BadRequest("Invalid direction")
		}
		if _, err := checkUINodeRef(p); err != nil {
			return "", err
		}
		if v, exists := p["findTextContains"]; exists && !isNoNulString(v, 1, 512) {
			return "", BadRequest("Invalid findTextContains")
		}
		if v, exists := p["findDescriptionContains"]; exists && !isNoNulString(v, 1, 512) {
			return "", BadRequest("Invalid findDescriptionContains")
		}
		if v, exists := p["findResourceId"]; exists && !isNonBlankCleanString(v, 256) {
			return "", BadRequest("Invalid findResourceId")
		}
		if v, exists := p["steps"]; exists && !isIntInRange(v, 1, 20) {
			return "", BadRequest("Invalid steps")
		}
		if v, exists := p["durationMs"]; exists && !isIntInRange(v, 100, 2000) {
			return "", BadRequest("Invalid durationMs")
		}
		if v, exists := p["settleMs"]; exists && !isIntInRange(v, 100, 2000) {
			return "", BadRequest("Invalid settleMs")
		}
		if v, exists := p["timeoutMs"]; exists && !isIntInRange(v, 1000, 30000) {
			return "", BadRequest("Invalid timeoutMs")
		}

	case "ui.gesture":
		if err := checkAllowedKeys(p, []string{"strokes"}, input.Type); err != nil {
			return "", err
		}
		strokes, ok := asObjectSlice(p["strokes"])
		if !ok || len(strokes) < 1 || len(strokes) > 10 {
			return "", BadRequest("Invalid strokes")
		}
		for _, stroke := range strokes {
			if err := checkAllowedKeys(stroke, []string{"points", "startTimeMs", "durationMs"}, "ui.gesture stroke"); err != nil {
				return "", err
			}
			pts, ok := asObjectSlice(stroke["points"])
			if !ok || len(pts) < 1 || len(pts) > 64 {
				return "", BadRequest("Invalid stroke points")
			}
			for _, pt := range pts {
				if err := checkAllowedKeys(pt, []string{"x", "y"}, "ui.gesture point"); err != nil {
					return "", err
				}
				if !isIntInRange(pt["x"], 0, 32767) || !isIntInRange(pt["y"], 0, 32767) {
					return "", BadRequest("Invalid stroke point coordinates")
				}
			}
			startTimeMs := int64(0)
			if stRaw, exists := stroke["startTimeMs"]; exists {
				if !isIntInRange(stRaw, 0, 10000) {
					return "", BadRequest("Invalid startTimeMs")
				}
				startTimeMs, _ = asSafeInt(stRaw)
			}
			if !isIntInRange(stroke["durationMs"], 1, 10000) {
				return "", BadRequest("Invalid durationMs")
			}
			durMs, _ := asSafeInt(stroke["durationMs"])
			if startTimeMs+durMs > 15000 {
				return "", BadRequest("Gesture duration exceeds 15000 ms")
			}
		}

	case "ui.global":
		if err := checkAllowedKeys(p, []string{"action"}, input.Type); err != nil {
			return "", err
		}
		act, ok := p["action"].(string)
		if !ok || !uiGlobalActions[act] {
			return "", BadRequest("Invalid global action")
		}

	case "ui.wait":
		allowed := append([]string{"state"}, uiSelectorKeys...)
		allowed = append(allowed, "timeoutMs", "pollIntervalMs", "quietPeriodMs")
		if err := checkAllowedKeys(p, allowed, input.Type); err != nil {
			return "", err
		}
		state := "present"
		if stRaw, exists := p["state"]; exists {
			s, ok := stRaw.(string)
			if !ok || !uiWaitStates[s] {
				return "", BadRequest("Invalid state")
			}
			state = s
		}
		if err := validateUISelector(p, true); err != nil {
			return "", err
		}
		selector := hasUISelector(p, uiSelectorKeys)
		timeoutMs := int64(5000)
		if toRaw, exists := p["timeoutMs"]; exists {
			if !isIntInRange(toRaw, 100, 30000) {
				return "", BadRequest("Invalid timeoutMs")
			}
			timeoutMs, _ = asSafeInt(toRaw)
		}
		if state == "idle" {
			if selector {
				return "", BadRequest("Selector fields cannot be used when state is idle")
			}
			if _, hasPoll := p["pollIntervalMs"]; hasPoll {
				return "", BadRequest("pollIntervalMs cannot be used when state is idle")
			}
			quietMs := int64(500)
			if qRaw, exists := p["quietPeriodMs"]; exists {
				if !isIntInRange(qRaw, 100, 5000) {
					return "", BadRequest("Invalid quietPeriodMs")
				}
				quietMs, _ = asSafeInt(qRaw)
			}
			if quietMs > timeoutMs {
				return "", BadRequest("quietPeriodMs must be <= timeoutMs")
			}
		} else {
			if !selector {
				return "", BadRequest("ui.wait requires at least one selector field")
			}
			if _, hasQuiet := p["quietPeriodMs"]; hasQuiet {
				return "", BadRequest("quietPeriodMs can only be used when state is idle")
			}
			if pollRaw, exists := p["pollIntervalMs"]; exists && !isIntInRange(pollRaw, 100, 2000) {
				return "", BadRequest("Invalid pollIntervalMs")
			}
		}

	case "ui.screenshot":
		if err := checkAllowedKeys(p, []string{"format", "maxDimension", "quality", "maxBytes"}, input.Type); err != nil {
			return "", err
		}
		if v, exists := p["format"]; exists {
			s, ok := v.(string)
			if !ok || !uiScreenshotFormats[s] {
				return "", BadRequest("Invalid format")
			}
		}
		if v, exists := p["maxDimension"]; exists && !isIntInRange(v, 160, 2048) {
			return "", BadRequest("Invalid maxDimension")
		}
		if v, exists := p["quality"]; exists && !isIntInRange(v, 10, 95) {
			return "", BadRequest("Invalid quality")
		}
		if v, exists := p["maxBytes"]; exists && !isIntInRange(v, 4096, 90000) {
			return "", BadRequest("Invalid maxBytes")
		}

	case "ui.service":
		if err := checkAllowedKeys(p, []string{"enabled"}, input.Type); err != nil {
			return "", err
		}
		if _, ok := p["enabled"].(bool); !ok {
			return "", BadRequest("Invalid enabled")
		}

	case "screen.start":
		if err := checkAllowedKeys(p, []string{"sessionId", "codec", "maxSize", "maxFps", "bitRate", "control", "wake"}, input.Type); err != nil {
			return "", err
		}
		sid, ok := p["sessionId"].(string)
		if !ok || !ScreenSessionIDRe.MatchString(sid) {
			return "", BadRequest("Invalid sessionId")
		}
		if v, exists := p["codec"]; exists {
			s, ok := v.(string)
			if !ok || !screenCodecs[s] {
				return "", BadRequest("Invalid codec")
			}
		}
		if v, exists := p["maxSize"]; exists && !isIntInRange(v, 240, 4096) {
			return "", BadRequest("Invalid maxSize")
		}
		if v, exists := p["maxFps"]; exists && !isIntInRange(v, 1, 120) {
			return "", BadRequest("Invalid maxFps")
		}
		if v, exists := p["bitRate"]; exists && !isIntInRange(v, 100000, 50000000) {
			return "", BadRequest("Invalid bitRate")
		}
		if v, exists := p["control"]; exists {
			if _, ok := v.(bool); !ok {
				return "", BadRequest("Invalid control")
			}
		}
		if v, exists := p["wake"]; exists {
			if _, ok := v.(bool); !ok {
				return "", BadRequest("Invalid wake")
			}
		}

	case "screen.stop":
		if err := checkAllowedKeys(p, []string{"sessionId"}, input.Type); err != nil {
			return "", err
		}
		sid, ok := p["sessionId"].(string)
		if !ok || !ScreenSessionIDRe.MatchString(sid) {
			return "", BadRequest("Invalid sessionId")
		}

	case "data.contacts.list":
		if err := checkAllowedKeys(p, []string{"query", "phone", "limit", "offset"}, input.Type); err != nil {
			return "", err
		}
		if v, exists := p["query"]; exists && !isNoNulString(v, 1, 200) {
			return "", BadRequest("Invalid query")
		}
		if v, exists := p["phone"]; exists && !isNoNulString(v, 1, 64) {
			return "", BadRequest("Invalid phone")
		}
		if v, exists := p["limit"]; exists && !isIntInRange(v, 1, 200) {
			return "", BadRequest("Invalid limit")
		}
		if v, exists := p["offset"]; exists && !isIntInRange(v, 0, 10000) {
			return "", BadRequest("Invalid offset")
		}

	case "data.contacts.upsert":
		if err := checkAllowedKeys(p, []string{"lookupKey", "displayName", "phones", "emails", "organization", "note"}, input.Type); err != nil {
			return "", err
		}
		if v, exists := p["lookupKey"]; exists && !isDataSingleLineNonBlank(v, 1, 256) {
			return "", BadRequest("Invalid lookupKey")
		}
		if !isNoNulString(p["displayName"], 1, 200) || isJSONSchemaBlank(p["displayName"].(string)) {
			return "", BadRequest("Invalid displayName")
		}
		if phonesRaw, exists := p["phones"]; exists {
			phones, ok := asObjectSlice(phonesRaw)
			if !ok || len(phones) > 20 {
				return "", BadRequest("Invalid phones")
			}
			for _, item := range phones {
				if err := checkAllowedKeys(item, []string{"number", "type", "label"}, "data.contacts.upsert phone"); err != nil {
					return "", err
				}
				if !isDataSingleLineNonBlank(item["number"], 1, 64) {
					return "", BadRequest("Invalid phone number")
				}
				if tRaw, hasType := item["type"]; hasType {
					ts, ok := tRaw.(string)
					if !ok || !contactPhoneTypes[ts] {
						return "", BadRequest("Invalid phone type")
					}
				}
				if lRaw, hasLabel := item["label"]; hasLabel && !isNoNulString(lRaw, 1, 64) {
					return "", BadRequest("Invalid phone label")
				}
			}
		}
		if emailsRaw, exists := p["emails"]; exists {
			emails, ok := asObjectSlice(emailsRaw)
			if !ok || len(emails) > 20 {
				return "", BadRequest("Invalid emails")
			}
			for _, item := range emails {
				if err := checkAllowedKeys(item, []string{"address", "type", "label"}, "data.contacts.upsert email"); err != nil {
					return "", err
				}
				if !isDataSingleLineNonBlank(item["address"], 1, 254) {
					return "", BadRequest("Invalid email address")
				}
				if tRaw, hasType := item["type"]; hasType {
					ts, ok := tRaw.(string)
					if !ok || !contactEmailTypes[ts] {
						return "", BadRequest("Invalid email type")
					}
				}
				if lRaw, hasLabel := item["label"]; hasLabel && !isNoNulString(lRaw, 1, 64) {
					return "", BadRequest("Invalid email label")
				}
			}
		}
		if orgRaw, exists := p["organization"]; exists {
			org, ok := orgRaw.(map[string]any)
			if !ok || org == nil {
				return "", BadRequest("Invalid organization")
			}
			if err := checkAllowedKeys(org, []string{"company", "title"}, "data.contacts.upsert organization"); err != nil {
				return "", err
			}
			if cRaw, hasComp := org["company"]; hasComp && !isNoNulString(cRaw, 1, 200) {
				return "", BadRequest("Invalid organization company")
			}
			if tRaw, hasTitle := org["title"]; hasTitle && !isNoNulString(tRaw, 1, 200) {
				return "", BadRequest("Invalid organization title")
			}
		}
		if noteRaw, exists := p["note"]; exists && !isNoNulString(noteRaw, 0, 2000) {
			return "", BadRequest("Invalid note")
		}

	case "data.contacts.delete":
		if err := checkAllowedKeys(p, []string{"lookupKey"}, input.Type); err != nil {
			return "", err
		}
		if !isDataSingleLineNonBlank(p["lookupKey"], 1, 256) {
			return "", BadRequest("Invalid lookupKey")
		}

	case "data.clipboard.get":
		if err := checkAllowedKeys(p, nil, input.Type); err != nil {
			return "", err
		}

	case "data.clipboard.set":
		if err := checkAllowedKeys(p, []string{"text"}, input.Type); err != nil {
			return "", err
		}
		if !isNoNulString(p["text"], 0, 32000) {
			return "", BadRequest("Invalid text")
		}

	case "data.files.list":
		if err := checkAllowedKeys(p, []string{"path", "limit", "offset"}, input.Type); err != nil {
			return "", err
		}
		if !isDataPath(p["path"]) {
			return "", BadRequest("Invalid path")
		}
		if v, exists := p["limit"]; exists && !isIntInRange(v, 1, 500) {
			return "", BadRequest("Invalid limit")
		}
		if v, exists := p["offset"]; exists && !isIntInRange(v, 0, 50000) {
			return "", BadRequest("Invalid offset")
		}

	case "data.files.stat":
		if err := checkAllowedKeys(p, []string{"path"}, input.Type); err != nil {
			return "", err
		}
		if !isDataPath(p["path"]) {
			return "", BadRequest("Invalid path")
		}

	case "data.files.mkdir":
		if err := checkAllowedKeys(p, []string{"path", "parents"}, input.Type); err != nil {
			return "", err
		}
		if !isDataPath(p["path"]) {
			return "", BadRequest("Invalid path")
		}
		if v, exists := p["parents"]; exists {
			if _, ok := v.(bool); !ok {
				return "", BadRequest("Invalid parents")
			}
		}

	case "data.files.delete":
		if err := checkAllowedKeys(p, []string{"path", "recursive"}, input.Type); err != nil {
			return "", err
		}
		if !isDataPath(p["path"]) {
			return "", BadRequest("Invalid path")
		}
		recursive := false
		if v, exists := p["recursive"]; exists {
			b, ok := v.(bool)
			if !ok {
				return "", BadRequest("Invalid recursive")
			}
			recursive = b
		}
		normalized := NormalizePosixPath(p["path"].(string))
		if normalized == "/" || (recursive && ProtectedDeleteRoots[normalized]) {
			return "", BadRequest("Refusing to delete protected root path")
		}

	case "data.files.pull":
		if err := checkAllowedKeys(p, []string{"path", "streamId"}, input.Type); err != nil {
			return "", err
		}
		if !isDataPath(p["path"]) {
			return "", BadRequest("Invalid path")
		}
		sid, ok := p["streamId"].(string)
		if !ok || !DataStreamIDRe.MatchString(sid) {
			return "", BadRequest("Invalid streamId")
		}

	case "data.files.push":
		if err := checkAllowedKeys(p, []string{"path", "streamId", "mode", "parents"}, input.Type); err != nil {
			return "", err
		}
		if !isDataPath(p["path"]) {
			return "", BadRequest("Invalid path")
		}
		sid, ok := p["streamId"].(string)
		if !ok || !DataStreamIDRe.MatchString(sid) {
			return "", BadRequest("Invalid streamId")
		}
		if v, exists := p["mode"]; exists {
			s, ok := v.(string)
			if !ok || !dataFilePushModes[s] {
				return "", BadRequest("Invalid mode")
			}
		}
		if v, exists := p["parents"]; exists {
			if _, ok := v.(bool); !ok {
				return "", BadRequest("Invalid parents")
			}
		}

	case "data.apps.list":
		if err := checkAllowedKeys(p, []string{"includeSystem", "query", "limit", "offset"}, input.Type); err != nil {
			return "", err
		}
		if v, exists := p["includeSystem"]; exists {
			if _, ok := v.(bool); !ok {
				return "", BadRequest("Invalid includeSystem")
			}
		}
		if v, exists := p["query"]; exists && !isNoNulString(v, 1, 200) {
			return "", BadRequest("Invalid query")
		}
		if v, exists := p["limit"]; exists && !isIntInRange(v, 1, 500) {
			return "", BadRequest("Invalid limit")
		}
		if v, exists := p["offset"]; exists && !isIntInRange(v, 0, 10000) {
			return "", BadRequest("Invalid offset")
		}

	case "data.apps.launch":
		if err := checkAllowedKeys(p, []string{"packageName"}, input.Type); err != nil {
			return "", err
		}
		if !isStrictAppPackageName(p["packageName"]) {
			return "", BadRequest("Invalid packageName")
		}

	case "data.apps.install":
		if err := checkAllowedKeys(p, []string{"streamId", "allowDowngrade", "grantRuntimePermissions"}, input.Type); err != nil {
			return "", err
		}
		sid, ok := p["streamId"].(string)
		if !ok || !DataStreamIDRe.MatchString(sid) {
			return "", BadRequest("Invalid streamId")
		}
		if v, exists := p["allowDowngrade"]; exists {
			if _, ok := v.(bool); !ok {
				return "", BadRequest("Invalid allowDowngrade")
			}
		}
		if v, exists := p["grantRuntimePermissions"]; exists {
			if _, ok := v.(bool); !ok {
				return "", BadRequest("Invalid grantRuntimePermissions")
			}
		}

	case "data.apps.uninstall":
		if err := checkAllowedKeys(p, []string{"packageName", "keepData"}, input.Type); err != nil {
			return "", err
		}
		if !isStrictAppPackageName(p["packageName"]) {
			return "", BadRequest("Invalid packageName")
		}
		if v, exists := p["keepData"]; exists {
			if _, ok := v.(bool); !ok {
				return "", BadRequest("Invalid keepData")
			}
		}
	}

	if simRaw, exists := p["simNumber"]; exists {
		if !isIntInRange(simRaw, 1, MaxSimNumber) {
			return "", BadRequest("Invalid SIM slot")
		}
	}

	wireObj := map[string]any{
		"type":           input.Type,
		"params":         input.Params,
		"idempotencyKey": input.IdempotencyKey,
	}
	if input.TTLMs != nil {
		wireObj["ttlMs"] = *input.TTLMs
	}
	if utf8JSONBytes(wireObj) > MaxCommandBytes {
		return "", BadRequest("Command too large")
	}
	return scope, nil
}

// CanonicalJSON renders arbitrary JSON values with sorted object keys for deterministic parameter comparison.
func CanonicalJSON(v any) string {
	switch val := v.(type) {
	case nil:
		return "null"
	case bool:
		if val {
			return "true"
		}
		return "false"
	case string:
		b, _ := marshalNoEscapeHTML(val)
		return string(b)
	case json.Number:
		if i, ok := asSafeInt(val); ok {
			return strconv.FormatInt(i, 10)
		}
		if f, err := val.Float64(); err == nil {
			b, _ := json.Marshal(f)
			return string(b)
		}
		return val.String()
	case int, int8, int16, int32, int64, uint, uint8, uint16, uint32, uint64, float32, float64:
		if i, ok := asSafeInt(val); ok {
			return strconv.FormatInt(i, 10)
		}
		b, _ := json.Marshal(val)
		return string(b)
	case []any:
		parts := make([]string, len(val))
		for i, item := range val {
			parts[i] = CanonicalJSON(item)
		}
		return "[" + strings.Join(parts, ",") + "]"
	case []string:
		parts := make([]string, len(val))
		for i, item := range val {
			parts[i] = CanonicalJSON(item)
		}
		return "[" + strings.Join(parts, ",") + "]"
	case map[string]any:
		keys := make([]string, 0, len(val))
		for k := range val {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		parts := make([]string, 0, len(keys))
		for _, k := range keys {
			kb, _ := marshalNoEscapeHTML(k)
			parts = append(parts, string(kb)+":"+CanonicalJSON(val[k]))
		}
		return "{" + strings.Join(parts, ",") + "}"
	default:
		raw, err := marshalNoEscapeHTML(val)
		if err != nil {
			return "null"
		}
		var generic any
		dec := json.NewDecoder(bytes.NewReader(raw))
		dec.UseNumber()
		if dec.Decode(&generic) == nil {
			return CanonicalJSON(generic)
		}
		return string(raw)
	}
}

// SignCommandDelivery signs a Command envelope using lowercase hex HMAC-SHA256 over base64url(JSON(cmd))
// keyed by the device's lowercase SHA-256 API-key hash.
func SignCommandDelivery(cmd Command, apiKeyHash string) (CommandDelivery, error) {
	envelopeBytes, err := marshalNoEscapeHTML(cmd)
	if err != nil {
		return CommandDelivery{}, err
	}
	payload := base64.RawURLEncoding.EncodeToString(envelopeBytes)
	mac := hmac.New(sha256.New, []byte(apiKeyHash))
	mac.Write([]byte(payload))
	sig := hex.EncodeToString(mac.Sum(nil))
	return CommandDelivery{
		Kind:      "command",
		Payload:   payload,
		Signature: sig,
	}, nil
}

// SignCommandRecord signs a CommandRecord's envelope using SignCommandDelivery.
func SignCommandRecord(rec CommandRecord, apiKeyHash string) (CommandDelivery, error) {
	return SignCommandDelivery(rec.Envelope(), apiKeyHash)
}

// VerifyCommandDelivery verifies a signed CommandDelivery against apiKeyHash and returns the decoded Command.
func VerifyCommandDelivery(delivery CommandDelivery, apiKeyHash string) (*Command, error) {
	if delivery.Kind != "command" || delivery.Payload == "" || delivery.Signature == "" || apiKeyHash == "" {
		return nil, Forbidden("Invalid command delivery")
	}
	mac := hmac.New(sha256.New, []byte(apiKeyHash))
	mac.Write([]byte(delivery.Payload))
	expectedHex := hex.EncodeToString(mac.Sum(nil))
	if len(expectedHex) != len(delivery.Signature) || subtle.ConstantTimeCompare([]byte(expectedHex), []byte(delivery.Signature)) != 1 {
		return nil, Forbidden("Command signature mismatch")
	}
	if strings.ContainsRune(delivery.Payload, '=') {
		return nil, BadRequest("Invalid base64url command payload")
	}
	raw, err := base64.RawURLEncoding.DecodeString(delivery.Payload)
	if err != nil {
		return nil, BadRequest("Invalid base64url command payload")
	}
	if !utf8.Valid(raw) {
		return nil, BadRequest("Invalid command envelope JSON")
	}
	var cmd Command
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if err := dec.Decode(&cmd); err != nil {
		return nil, BadRequest("Invalid command envelope JSON")
	}
	var extra any
	if err := dec.Decode(&extra); err != io.EOF {
		return nil, BadRequest("Invalid command envelope JSON")
	}
	expectedScope, ok := ScopeOf(cmd.Type)
	if cmd.Version != 1 || !IsUUID(cmd.ID) || !IsUUID(cmd.DeviceID) || !ok || !allCommandTypes[cmd.Type] || cmd.Scope != expectedScope || cmd.Params == nil || strings.TrimSpace(cmd.IdempotencyKey) == "" {
		return nil, BadRequest("Malformed command envelope")
	}
	return &cmd, nil
}

type expiredSmsBacklogEntry struct {
	CommandID    string `json:"commandId"`
	SmsID        string `json:"smsId"`
	SmsBatchID   string `json:"smsBatchId,omitempty"`
	ExpiresAt    int64  `json:"expiresAt"`
	Reason       string `json:"reason"`
	ErrorMessage string `json:"errorMessage"`
}

// EvictedCommandRef records a compact summary of a completed command evicted from the 100-command ring.
type EvictedCommandRef struct {
	ID             string  `json:"id"`
	IdempotencyKey string  `json:"idempotencyKey"`
	Type           string  `json:"type"`
	Scope          Scope   `json:"scope"`
	ParamsHash     string  `json:"paramsHash"`
	CreatedAt      int64   `json:"createdAt"`
	ExpiresAt      int64   `json:"expiresAt"`
	Status         string  `json:"status"`
	FinishedAt     *int64  `json:"finishedAt,omitempty"`
	Error          *string `json:"error,omitempty"`
}

type storedDeviceEvent struct {
	ID               string         `json:"id"`
	Sequence         int64          `json:"sequence"`
	Type             string         `json:"type"`
	Data             map[string]any `json:"data"`
	CreatedAt        int64          `json:"createdAt"`
	WebhooksEnqueued bool           `json:"webhooksEnqueued,omitempty"`
}

func (e storedDeviceEvent) publicEvent() DeviceEvent {
	return DeviceEvent{
		ID:        e.ID,
		Sequence:  e.Sequence,
		Type:      e.Type,
		Data:      cloneMap(e.Data),
		CreatedAt: e.CreatedAt,
	}
}

// DeviceEventWebhookTxRequest describes a device control event whose matching
// WebhookNotification rows should be enqueued atomically inside the same database
// transaction as simp_state when StateStore and WebhookStore share a transactional backend.
type DeviceEventWebhookTxRequest struct {
	DeviceID      string
	Event         DeviceEvent
	MarkAttempted func()
	MarkEnqueued  func() error
}

// DeviceEventWebhookStateStore is an optional extension implemented by transactional
// StateStore adapters (such as adapters/postgres.StateStore) to commit simp_state and
// matching device-event WebhookNotification rows atomically in a single transaction.
type DeviceEventWebhookStateStore interface {
	TransactWithDeviceEventWebhook(
		ctx context.Context,
		key string,
		webhooks WebhookStore,
		mutate func(state map[string]any) (*DeviceEventWebhookTxRequest, error),
	) error
}

type dispatchedSmsPageRef struct {
	Page      int   `json:"page"`
	CreatedAt int64 `json:"createdAt"`
}

type deviceControlState struct {
	Grants                []Scope                  `json:"grants"`
	Capabilities          []Scope                  `json:"capabilities"`
	Health                map[string]any           `json:"health"`
	Commands              []CommandRecord          `json:"commands"`
	Events                []storedDeviceEvent      `json:"events"`
	Sequence              int64                    `json:"sequence"`
	LastSeenAt            *int64                   `json:"lastSeenAt,omitempty"`
	ExpiredSmsBacklog     []expiredSmsBacklogEntry `json:"expiredSmsBacklog,omitempty"`
	DispatchedSmsIDs      []string                 `json:"dispatchedSmsIds,omitempty"`
	DispatchedSmsPages    []dispatchedSmsPageRef   `json:"dispatchedSmsPages,omitempty"`
	DispatchedSmsNextPage int                      `json:"dispatchedSmsNextPage,omitempty"`
	EvictedCommands       []EvictedCommandRef      `json:"evictedCommands,omitempty"`

	prunedDispatchedPages []int
}

func deepCloneJSONValue(v any) any {
	switch val := v.(type) {
	case nil, bool, string, json.Number,
		int, int8, int16, int32, int64,
		uint, uint8, uint16, uint32, uint64,
		float32, float64:
		return val
	case map[string]any:
		return deepCloneJSONMap(val)
	case []any:
		out := make([]any, len(val))
		for i, item := range val {
			out[i] = deepCloneJSONValue(item)
		}
		return out
	case []string:
		out := make([]any, len(val))
		for i, item := range val {
			out[i] = item
		}
		return out
	default:
		raw, err := marshalNoEscapeHTML(val)
		if err != nil {
			return val
		}
		var decoded any
		dec := json.NewDecoder(bytes.NewReader(raw))
		dec.UseNumber()
		if err := dec.Decode(&decoded); err != nil {
			return val
		}
		return decoded
	}
}

func deepCloneJSONMap(m map[string]any) map[string]any {
	if m == nil {
		return nil
	}
	out := make(map[string]any, len(m))
	for k, v := range m {
		out[k] = deepCloneJSONValue(v)
	}
	return out
}

func parseScopeSliceFast(v any) ([]Scope, bool) {
	switch val := v.(type) {
	case []Scope:
		return slices.Clone(val), true
	case []string:
		out := make([]Scope, len(val))
		for i, s := range val {
			out[i] = Scope(s)
		}
		return out, true
	case []any:
		out := make([]Scope, len(val))
		for i, item := range val {
			s, ok := item.(string)
			if !ok {
				return nil, false
			}
			out[i] = Scope(s)
		}
		return out, true
	default:
		return nil, false
	}
}

func parseCommandRecordFast(item any) (CommandRecord, bool) {
	m, ok := item.(map[string]any)
	if !ok || m == nil {
		return CommandRecord{}, false
	}
	ver, ok := asSafeInt(m["version"])
	if !ok {
		return CommandRecord{}, false
	}
	id, ok1 := m["id"].(string)
	devID, ok2 := m["deviceId"].(string)
	typ, ok3 := m["type"].(string)
	var scope Scope
	switch sc := m["scope"].(type) {
	case string:
		scope = Scope(sc)
	case Scope:
		scope = sc
	default:
		return CommandRecord{}, false
	}
	var params map[string]any
	if pRaw, hasP := m["params"]; hasP && pRaw != nil {
		pm, pOk := pRaw.(map[string]any)
		if !pOk {
			return CommandRecord{}, false
		}
		params = deepCloneJSONMap(pm)
	}
	idem, ok4 := m["idempotencyKey"].(string)
	createdAt, ok5 := asSafeInt(m["createdAt"])
	expiresAt, ok6 := asSafeInt(m["expiresAt"])
	status, ok7 := m["status"].(string)
	if !ok1 || !ok2 || !ok3 || !ok4 || !ok5 || !ok6 || !ok7 {
		return CommandRecord{}, false
	}
	rec := CommandRecord{
		Version:        int(ver),
		ID:             id,
		DeviceID:       devID,
		Type:           typ,
		Scope:          scope,
		Params:         params,
		IdempotencyKey: idem,
		CreatedAt:      createdAt,
		ExpiresAt:      expiresAt,
		Status:         status,
	}
	if resVal, hasRes := m["result"]; hasRes {
		rec.HasResult = true
		rec.Result = deepCloneJSONValue(resVal)
	}
	if errRaw, hasErr := m["error"]; hasErr && errRaw != nil {
		errStr, eOk := errRaw.(string)
		if !eOk {
			return CommandRecord{}, false
		}
		rec.Error = &errStr
	}
	if finRaw, hasFin := m["finishedAt"]; hasFin && finRaw != nil {
		fin, fOk := asSafeInt(finRaw)
		if !fOk {
			return CommandRecord{}, false
		}
		rec.FinishedAt = &fin
	}
	if recRaw, hasRec := m["smsExpiredReconciled"]; hasRec && recRaw != nil {
		recBool, bOk := recRaw.(bool)
		if !bOk {
			return CommandRecord{}, false
		}
		rec.smsExpiredReconciled = recBool
	}
	return rec, true
}

func parseDeviceEventFast(item any) (storedDeviceEvent, bool) {
	m, ok := item.(map[string]any)
	if !ok || m == nil {
		return storedDeviceEvent{}, false
	}
	id, ok1 := m["id"].(string)
	seq, ok2 := asSafeInt(m["sequence"])
	typ, ok3 := m["type"].(string)
	createdAt, ok4 := asSafeInt(m["createdAt"])
	if !ok1 || !ok2 || !ok3 || !ok4 {
		return storedDeviceEvent{}, false
	}
	var data map[string]any
	if dRaw, hasD := m["data"]; hasD && dRaw != nil {
		dm, dOk := dRaw.(map[string]any)
		if !dOk {
			return storedDeviceEvent{}, false
		}
		data = deepCloneJSONMap(dm)
	}
	var whEnq bool
	if wRaw, hasW := m["webhooksEnqueued"]; hasW && wRaw != nil {
		wb, wOk := wRaw.(bool)
		if !wOk {
			return storedDeviceEvent{}, false
		}
		whEnq = wb
	}
	return storedDeviceEvent{
		ID:               id,
		Sequence:         seq,
		Type:             typ,
		Data:             data,
		CreatedAt:        createdAt,
		WebhooksEnqueued: whEnq,
	}, true
}

func parseEvictedCommandRefFast(item any) (EvictedCommandRef, bool) {
	switch v := item.(type) {
	case EvictedCommandRef:
		if !IsUUID(v.ID) || v.IdempotencyKey == "" {
			return EvictedCommandRef{}, false
		}
		sc := v.Scope
		if sc == "" {
			sc, _ = ScopeOf(v.Type)
		}
		return EvictedCommandRef{
			ID:             CanonicalID(v.ID),
			IdempotencyKey: v.IdempotencyKey,
			Type:           v.Type,
			Scope:          sc,
			ParamsHash:     v.ParamsHash,
			CreatedAt:      v.CreatedAt,
			ExpiresAt:      v.ExpiresAt,
			Status:         v.Status,
			FinishedAt:     clonePtr(v.FinishedAt),
			Error:          clonePtr(v.Error),
		}, true
	case map[string]any:
		if v == nil {
			return EvictedCommandRef{}, false
		}
		id, ok1 := v["id"].(string)
		idem, ok2 := v["idempotencyKey"].(string)
		typ, ok3 := v["type"].(string)
		var scope Scope
		switch sc := v["scope"].(type) {
		case string:
			scope = Scope(sc)
		case Scope:
			scope = sc
		case nil:
			scope, _ = ScopeOf(typ)
		default:
			return EvictedCommandRef{}, false
		}
		pHash, ok4 := v["paramsHash"].(string)
		createdAt, ok5 := asSafeInt(v["createdAt"])
		expiresAt, ok6 := asSafeInt(v["expiresAt"])
		status, ok7 := v["status"].(string)
		if !ok1 || !ok2 || !ok3 || !ok4 || !ok5 || !ok6 || !ok7 || !IsUUID(id) || idem == "" {
			return EvictedCommandRef{}, false
		}
		ref := EvictedCommandRef{
			ID:             CanonicalID(id),
			IdempotencyKey: idem,
			Type:           typ,
			Scope:          scope,
			ParamsHash:     pHash,
			CreatedAt:      createdAt,
			ExpiresAt:      expiresAt,
			Status:         status,
		}
		if finRaw, hasFin := v["finishedAt"]; hasFin && finRaw != nil {
			fin, fOk := asSafeInt(finRaw)
			if !fOk {
				return EvictedCommandRef{}, false
			}
			ref.FinishedAt = &fin
		}
		if errRaw, hasErr := v["error"]; hasErr && errRaw != nil {
			errStr, eOk := errRaw.(string)
			if !eOk {
				return EvictedCommandRef{}, false
			}
			ref.Error = &errStr
		}
		return ref, true
	default:
		return EvictedCommandRef{}, false
	}
}

func parseDispatchedSmsPageRefFast(item any) (dispatchedSmsPageRef, bool) {
	switch v := item.(type) {
	case dispatchedSmsPageRef:
		if v.Page < 1 {
			return dispatchedSmsPageRef{}, false
		}
		return v, true
	case map[string]any:
		if v == nil {
			return dispatchedSmsPageRef{}, false
		}
		page, ok1 := asSafeInt(v["page"])
		createdAt, ok2 := asSafeInt(v["createdAt"])
		if !ok1 || !ok2 || page < 1 || page > math.MaxInt32 {
			return dispatchedSmsPageRef{}, false
		}
		return dispatchedSmsPageRef{
			Page:      int(page),
			CreatedAt: createdAt,
		}, true
	default:
		return dispatchedSmsPageRef{}, false
	}
}

func tryLoadDeviceControlStateFast(raw map[string]any) (*deviceControlState, bool) {
	s := &deviceControlState{
		Grants:       []Scope{ScopeSMS},
		Capabilities: []Scope{},
		Health:       map[string]any{},
		Commands:     []CommandRecord{},
		Events:       []storedDeviceEvent{},
	}
	if gRaw, hasG := raw["grants"]; hasG && gRaw != nil {
		g, ok := parseScopeSliceFast(gRaw)
		if !ok {
			return nil, false
		}
		s.Grants = g
	}
	if cRaw, hasC := raw["capabilities"]; hasC && cRaw != nil {
		c, ok := parseScopeSliceFast(cRaw)
		if !ok {
			return nil, false
		}
		s.Capabilities = c
	}
	if hRaw, hasH := raw["health"]; hasH && hRaw != nil {
		hm, ok := hRaw.(map[string]any)
		if !ok {
			return nil, false
		}
		s.Health = deepCloneJSONMap(hm)
	}
	if cmdsRaw, hasCmds := raw["commands"]; hasCmds && cmdsRaw != nil {
		switch arr := cmdsRaw.(type) {
		case []any:
			cmds := make([]CommandRecord, len(arr))
			for i, item := range arr {
				rec, ok := parseCommandRecordFast(item)
				if !ok {
					return nil, false
				}
				cmds[i] = rec
			}
			s.Commands = cmds
		default:
			return nil, false
		}
	}
	if evsRaw, hasEvs := raw["events"]; hasEvs && evsRaw != nil {
		switch arr := evsRaw.(type) {
		case []any:
			evs := make([]storedDeviceEvent, len(arr))
			for i, item := range arr {
				ev, ok := parseDeviceEventFast(item)
				if !ok {
					return nil, false
				}
				evs[i] = ev
			}
			s.Events = evs
		default:
			return nil, false
		}
	}
	if seqRaw, hasSeq := raw["sequence"]; hasSeq && seqRaw != nil {
		seq, ok := asSafeInt(seqRaw)
		if !ok {
			return nil, false
		}
		s.Sequence = seq
	}
	if lsRaw, hasLS := raw["lastSeenAt"]; hasLS && lsRaw != nil {
		ls, ok := asSafeInt(lsRaw)
		if !ok {
			return nil, false
		}
		s.LastSeenAt = &ls
	}
	if ebRaw, hasEB := raw["expiredSmsBacklog"]; hasEB && ebRaw != nil {
		arr, ok := ebRaw.([]any)
		if !ok {
			return nil, false
		}
		backlog := make([]expiredSmsBacklogEntry, 0, len(arr))
		for _, item := range arr {
			m, mOk := item.(map[string]any)
			if !mOk || m == nil {
				return nil, false
			}
			cmdID, ok1 := m["commandId"].(string)
			smsID, ok2 := m["smsId"].(string)
			exp, ok3 := asSafeInt(m["expiresAt"])
			if !ok1 || !ok2 || !ok3 || cmdID == "" || !IsUUID(smsID) {
				continue
			}
			reason, _ := m["reason"].(string)
			if reason != "COMMAND_INDETERMINATE" && reason != "COMMAND_FAILED" {
				reason = "COMMAND_EXPIRED"
			}
			errMsg, _ := m["errorMessage"].(string)
			var batchID string
			if bStr, bOk := m["smsBatchId"].(string); bOk && IsUUID(bStr) {
				batchID = CanonicalID(bStr)
			}
			backlog = append(backlog, expiredSmsBacklogEntry{
				CommandID:    CanonicalID(cmdID),
				SmsID:        CanonicalID(smsID),
				SmsBatchID:   batchID,
				ExpiresAt:    exp,
				Reason:       reason,
				ErrorMessage: errMsg,
			})
		}
		s.ExpiredSmsBacklog = backlog
	}
	if dsRaw, hasDS := raw["dispatchedSmsIds"]; hasDS && dsRaw != nil {
		switch arr := dsRaw.(type) {
		case []string:
			ids := make([]string, 0, len(arr))
			for _, id := range arr {
				if IsUUID(id) {
					ids = append(ids, CanonicalID(id))
				}
			}
			s.DispatchedSmsIDs = ids
		case []any:
			ids := make([]string, 0, len(arr))
			for _, item := range arr {
				str, ok := item.(string)
				if !ok {
					return nil, false
				}
				if IsUUID(str) {
					ids = append(ids, CanonicalID(str))
				}
			}
			s.DispatchedSmsIDs = ids
		default:
			return nil, false
		}
	}
	if dpRaw, hasDP := raw["dispatchedSmsPages"]; hasDP && dpRaw != nil {
		switch arr := dpRaw.(type) {
		case []dispatchedSmsPageRef:
			pages := make([]dispatchedSmsPageRef, 0, len(arr))
			for _, item := range arr {
				if item.Page >= 1 {
					pages = append(pages, item)
				}
			}
			s.DispatchedSmsPages = pages
		case []any:
			pages := make([]dispatchedSmsPageRef, 0, len(arr))
			for _, item := range arr {
				ref, ok := parseDispatchedSmsPageRefFast(item)
				if !ok {
					return nil, false
				}
				pages = append(pages, ref)
			}
			s.DispatchedSmsPages = pages
		default:
			return nil, false
		}
	}
	if dnpRaw, hasDNP := raw["dispatchedSmsNextPage"]; hasDNP && dnpRaw != nil {
		np, ok := asSafeInt(dnpRaw)
		if !ok || np < 0 || np > math.MaxInt32 {
			return nil, false
		}
		s.DispatchedSmsNextPage = int(np)
	}
	if ecRaw, hasEC := raw["evictedCommands"]; hasEC && ecRaw != nil {
		switch arr := ecRaw.(type) {
		case []EvictedCommandRef:
			refs := make([]EvictedCommandRef, 0, len(arr))
			for _, item := range arr {
				if ref, ok := parseEvictedCommandRefFast(item); ok {
					refs = append(refs, ref)
				}
			}
			s.EvictedCommands = refs
		case []any:
			refs := make([]EvictedCommandRef, 0, len(arr))
			for _, item := range arr {
				ref, ok := parseEvictedCommandRefFast(item)
				if !ok {
					return nil, false
				}
				refs = append(refs, ref)
			}
			s.EvictedCommands = refs
		default:
			return nil, false
		}
	}
	return s, true
}

func loadDeviceControlState(raw map[string]any) (*deviceControlState, error) {
	if len(raw) == 0 {
		return &deviceControlState{
			Grants:       []Scope{ScopeSMS},
			Capabilities: []Scope{},
			Health:       map[string]any{},
			Commands:     []CommandRecord{},
			Events:       []storedDeviceEvent{},
		}, nil
	}
	if fast, ok := tryLoadDeviceControlStateFast(raw); ok {
		return fast, nil
	}
	s := &deviceControlState{
		Grants:       []Scope{ScopeSMS},
		Capabilities: []Scope{},
		Health:       map[string]any{},
		Commands:     []CommandRecord{},
		Events:       []storedDeviceEvent{},
	}
	encoded, err := json.Marshal(raw)
	if err != nil {
		return nil, err
	}
	var parsed struct {
		Grants                *[]Scope                  `json:"grants"`
		Capabilities          *[]Scope                  `json:"capabilities"`
		Health                map[string]any            `json:"health"`
		Commands              *[]CommandRecord          `json:"commands"`
		Events                *[]storedDeviceEvent      `json:"events"`
		Sequence              *int64                    `json:"sequence"`
		LastSeenAt            *int64                    `json:"lastSeenAt"`
		ExpiredSmsBacklog     *[]expiredSmsBacklogEntry `json:"expiredSmsBacklog"`
		DispatchedSmsIDs      *[]string                 `json:"dispatchedSmsIds"`
		DispatchedSmsPages    *[]dispatchedSmsPageRef   `json:"dispatchedSmsPages"`
		DispatchedSmsNextPage *int                      `json:"dispatchedSmsNextPage"`
		EvictedCommands       *[]EvictedCommandRef      `json:"evictedCommands"`
	}
	dec := json.NewDecoder(bytes.NewReader(encoded))
	dec.UseNumber()
	if err := dec.Decode(&parsed); err != nil {
		return nil, err
	}
	if parsed.Grants != nil {
		s.Grants = *parsed.Grants
	}
	if parsed.Capabilities != nil {
		s.Capabilities = *parsed.Capabilities
	}
	if parsed.Health != nil {
		s.Health = parsed.Health
	}
	if parsed.Commands != nil {
		s.Commands = *parsed.Commands
	}
	if parsed.Events != nil {
		s.Events = *parsed.Events
	}
	if parsed.Sequence != nil {
		s.Sequence = *parsed.Sequence
	}
	s.LastSeenAt = parsed.LastSeenAt
	if parsed.ExpiredSmsBacklog != nil {
		backlog := make([]expiredSmsBacklogEntry, 0, len(*parsed.ExpiredSmsBacklog))
		for _, item := range *parsed.ExpiredSmsBacklog {
			if item.CommandID == "" || !IsUUID(item.SmsID) {
				continue
			}
			reason := item.Reason
			if reason != "COMMAND_INDETERMINATE" && reason != "COMMAND_FAILED" {
				reason = "COMMAND_EXPIRED"
			}
			var batchID string
			if IsUUID(item.SmsBatchID) {
				batchID = CanonicalID(item.SmsBatchID)
			}
			backlog = append(backlog, expiredSmsBacklogEntry{
				CommandID:    CanonicalID(item.CommandID),
				SmsID:        CanonicalID(item.SmsID),
				SmsBatchID:   batchID,
				ExpiresAt:    item.ExpiresAt,
				Reason:       reason,
				ErrorMessage: item.ErrorMessage,
			})
		}
		s.ExpiredSmsBacklog = backlog
	}
	if parsed.DispatchedSmsIDs != nil {
		ids := make([]string, 0, len(*parsed.DispatchedSmsIDs))
		for _, id := range *parsed.DispatchedSmsIDs {
			if IsUUID(id) {
				ids = append(ids, CanonicalID(id))
			}
		}
		s.DispatchedSmsIDs = ids
	}
	if parsed.DispatchedSmsPages != nil {
		pages := make([]dispatchedSmsPageRef, 0, len(*parsed.DispatchedSmsPages))
		for _, item := range *parsed.DispatchedSmsPages {
			if item.Page >= 1 {
				pages = append(pages, item)
			}
		}
		s.DispatchedSmsPages = pages
	}
	if parsed.DispatchedSmsNextPage != nil && *parsed.DispatchedSmsNextPage > 0 {
		s.DispatchedSmsNextPage = *parsed.DispatchedSmsNextPage
	}
	if parsed.EvictedCommands != nil {
		refs := make([]EvictedCommandRef, 0, len(*parsed.EvictedCommands))
		for _, item := range *parsed.EvictedCommands {
			if !IsUUID(item.ID) || item.IdempotencyKey == "" {
				continue
			}
			sc := item.Scope
			if sc == "" {
				sc, _ = ScopeOf(item.Type)
			}
			refs = append(refs, EvictedCommandRef{
				ID:             CanonicalID(item.ID),
				IdempotencyKey: item.IdempotencyKey,
				Type:           item.Type,
				Scope:          sc,
				ParamsHash:     item.ParamsHash,
				CreatedAt:      item.CreatedAt,
				ExpiresAt:      item.ExpiresAt,
				Status:         item.Status,
				FinishedAt:     clonePtr(item.FinishedAt),
				Error:          clonePtr(item.Error),
			})
		}
		s.EvictedCommands = refs
	}
	return s, nil
}

func storeDeviceControlState(dst map[string]any, s *deviceControlState) error {
	for k := range dst {
		delete(dst, k)
	}
	grants := make([]any, len(s.Grants))
	for i, g := range s.Grants {
		grants[i] = string(g)
	}
	caps := make([]any, len(s.Capabilities))
	for i, c := range s.Capabilities {
		caps[i] = string(c)
	}
	health := map[string]any{}
	if s.Health != nil {
		health = deepCloneJSONMap(s.Health)
	}
	cmds := make([]any, len(s.Commands))
	for i := range s.Commands {
		c := &s.Commands[i]
		params := map[string]any{}
		if c.Params != nil {
			params = deepCloneJSONMap(c.Params)
		}
		cm := map[string]any{
			"version":        json.Number(strconv.Itoa(c.Version)),
			"id":             c.ID,
			"deviceId":       c.DeviceID,
			"type":           c.Type,
			"scope":          string(c.Scope),
			"params":         params,
			"idempotencyKey": c.IdempotencyKey,
			"createdAt":      json.Number(strconv.FormatInt(c.CreatedAt, 10)),
			"expiresAt":      json.Number(strconv.FormatInt(c.ExpiresAt, 10)),
			"status":         c.Status,
		}
		if c.HasResult {
			cm["result"] = deepCloneJSONValue(c.Result)
		}
		if c.Error != nil {
			cm["error"] = *c.Error
		}
		if c.FinishedAt != nil {
			cm["finishedAt"] = json.Number(strconv.FormatInt(*c.FinishedAt, 10))
		}
		if c.smsExpiredReconciled {
			cm["smsExpiredReconciled"] = true
		}
		cmds[i] = cm
	}
	evs := make([]any, len(s.Events))
	for i := range s.Events {
		e := &s.Events[i]
		data := map[string]any{}
		if e.Data != nil {
			data = deepCloneJSONMap(e.Data)
		}
		em := map[string]any{
			"id":        e.ID,
			"sequence":  json.Number(strconv.FormatInt(e.Sequence, 10)),
			"type":      e.Type,
			"data":      data,
			"createdAt": json.Number(strconv.FormatInt(e.CreatedAt, 10)),
		}
		if e.WebhooksEnqueued {
			em["webhooksEnqueued"] = true
		}
		evs[i] = em
	}
	dst["grants"] = grants
	dst["capabilities"] = caps
	dst["health"] = health
	dst["commands"] = cmds
	dst["events"] = evs
	dst["sequence"] = json.Number(strconv.FormatInt(s.Sequence, 10))
	if s.LastSeenAt != nil {
		dst["lastSeenAt"] = json.Number(strconv.FormatInt(*s.LastSeenAt, 10))
	}
	if len(s.ExpiredSmsBacklog) > 0 {
		backlog := make([]any, len(s.ExpiredSmsBacklog))
		for i := range s.ExpiredSmsBacklog {
			item := &s.ExpiredSmsBacklog[i]
			entry := map[string]any{
				"commandId":    item.CommandID,
				"smsId":        item.SmsID,
				"expiresAt":    json.Number(strconv.FormatInt(item.ExpiresAt, 10)),
				"reason":       item.Reason,
				"errorMessage": item.ErrorMessage,
			}
			if item.SmsBatchID != "" {
				entry["smsBatchId"] = item.SmsBatchID
			}
			backlog[i] = entry
		}
		dst["expiredSmsBacklog"] = backlog
	}
	if len(s.DispatchedSmsIDs) > 0 {
		dispatched := make([]any, len(s.DispatchedSmsIDs))
		for i, id := range s.DispatchedSmsIDs {
			dispatched[i] = id
		}
		dst["dispatchedSmsIds"] = dispatched
	}
	if len(s.DispatchedSmsPages) > 0 {
		pages := make([]any, len(s.DispatchedSmsPages))
		for i := range s.DispatchedSmsPages {
			item := &s.DispatchedSmsPages[i]
			pages[i] = map[string]any{
				"page":      json.Number(strconv.Itoa(item.Page)),
				"createdAt": json.Number(strconv.FormatInt(item.CreatedAt, 10)),
			}
		}
		dst["dispatchedSmsPages"] = pages
	}
	if s.DispatchedSmsNextPage > 0 {
		dst["dispatchedSmsNextPage"] = json.Number(strconv.Itoa(s.DispatchedSmsNextPage))
	}
	if len(s.EvictedCommands) > 0 {
		evicted := make([]any, len(s.EvictedCommands))
		for i := range s.EvictedCommands {
			item := &s.EvictedCommands[i]
			entry := map[string]any{
				"id":             item.ID,
				"idempotencyKey": item.IdempotencyKey,
				"type":           item.Type,
				"scope":          string(item.Scope),
				"paramsHash":     item.ParamsHash,
				"createdAt":      json.Number(strconv.FormatInt(item.CreatedAt, 10)),
				"expiresAt":      json.Number(strconv.FormatInt(item.ExpiresAt, 10)),
				"status":         item.Status,
			}
			if item.FinishedAt != nil {
				entry["finishedAt"] = json.Number(strconv.FormatInt(*item.FinishedAt, 10))
			}
			if item.Error != nil {
				entry["error"] = *item.Error
			}
			evicted[i] = entry
		}
		dst["evictedCommands"] = evicted
	}
	return nil
}

func dispatchedIdsFieldJSONBytes(ids []string) int {
	if len(ids) == 0 {
		return 0
	}
	n := len(`,"dispatchedSmsIds":[]`) + (len(ids) - 1)
	for _, id := range ids {
		if isSimpleJSONASCII(id) {
			n += len(id) + 2
		} else {
			n += utf8JSONBytes(id)
		}
	}
	return n
}

func dispatchedPagesFieldJSONBytes(pages []dispatchedSmsPageRef) int {
	if len(pages) == 0 {
		return 0
	}
	n := len(`,"dispatchedSmsPages":[]`) + (len(pages) - 1)
	var scratch [24]byte
	for _, p := range pages {
		n += len(`{"page":,"createdAt":}`)
		n += len(strconv.AppendInt(scratch[:0], int64(p.Page), 10))
		n += len(strconv.AppendInt(scratch[:0], p.CreatedAt, 10))
	}
	return n
}

func evictedCommandsFieldJSONBytes(refs []EvictedCommandRef) int {
	if len(refs) == 0 {
		return 0
	}
	n := len(`,"evictedCommands":[]`) + (len(refs) - 1)
	var scratch [24]byte
	for i := range refs {
		r := &refs[i]
		n += len(`{"id":,"idempotencyKey":,"type":,"scope":,"paramsHash":,"createdAt":,"expiresAt":,"status":}`)
		for _, str := range [6]string{r.ID, r.IdempotencyKey, r.Type, string(r.Scope), r.ParamsHash, r.Status} {
			if isSimpleJSONASCII(str) {
				n += len(str) + 2
			} else {
				n += utf8JSONBytes(str)
			}
		}
		n += len(strconv.AppendInt(scratch[:0], r.CreatedAt, 10))
		n += len(strconv.AppendInt(scratch[:0], r.ExpiresAt, 10))
		if r.FinishedAt != nil {
			n += len(`,"finishedAt":`) + len(strconv.AppendInt(scratch[:0], *r.FinishedAt, 10))
		}
		if r.Error != nil {
			n += len(`,"error":`)
			if isSimpleJSONASCII(*r.Error) {
				n += len(*r.Error) + 2
			} else {
				n += utf8JSONBytes(*r.Error)
			}
		}
	}
	return n
}

func stateJSONBytes(s *deviceControlState) int {
	shell := deviceControlState{
		Grants:                s.Grants,
		Capabilities:          s.Capabilities,
		Health:                s.Health,
		Commands:              []CommandRecord{},
		Events:                s.Events,
		Sequence:              s.Sequence,
		LastSeenAt:            s.LastSeenAt,
		ExpiredSmsBacklog:     s.ExpiredSmsBacklog,
		DispatchedSmsNextPage: s.DispatchedSmsNextPage,
	}
	extra := dispatchedIdsFieldJSONBytes(s.DispatchedSmsIDs) +
		dispatchedPagesFieldJSONBytes(s.DispatchedSmsPages) +
		evictedCommandsFieldJSONBytes(s.EvictedCommands)
	for i := range s.Commands {
		if s.Commands[i].smsExpiredReconciled {
			extra += len(`,"smsExpiredReconciled":true`)
		}
	}
	return utf8JSONBytes(shell) - 2 + commandSliceJSONBytes(s.Commands) + extra
}

func extractExpiredSmsBacklogEntry(c *CommandRecord, nowMs int64, allowFutureDone bool) *expiredSmsBacklogEntry {
	if c == nil || (c.Type != "sms.send" && c.Type != "mms.send") || c.smsExpiredReconciled {
		return nil
	}
	smsID, ok := c.Params["smsId"].(string)
	if !ok || !IsUUID(smsID) {
		return nil
	}
	var batchID string
	if rawBatch, bOk := c.Params["smsBatchId"].(string); bOk && IsUUID(rawBatch) {
		batchID = CanonicalID(rawBatch)
	}
	if c.Status == "failed" {
		failedAt := nowMs
		if c.FinishedAt != nil {
			failedAt = *c.FinishedAt
		}
		errMsg := "Device failed to execute SMS command"
		if c.Error != nil {
			if trimmed := strings.TrimSpace(*c.Error); trimmed != "" {
				errMsg = trimmed
			}
		}
		return &expiredSmsBacklogEntry{
			CommandID:    CanonicalID(c.ID),
			SmsID:        CanonicalID(smsID),
			SmsBatchID:   batchID,
			ExpiresAt:    failedAt,
			Reason:       "COMMAND_FAILED",
			ErrorMessage: errMsg,
		}
	}
	if c.Status != "pending" && c.Status != "expired" && c.Status != "indeterminate" {
		return nil
	}
	if !allowFutureDone && c.ExpiresAt > nowMs {
		return nil
	}
	if allowFutureDone && c.Status == "pending" && c.ExpiresAt > nowMs {
		return nil
	}
	reason := "COMMAND_EXPIRED"
	errMsg := "SMS command expired before device dispatch"
	if c.Status == "indeterminate" {
		reason = "COMMAND_INDETERMINATE"
		errMsg = "SMS command outcome was indeterminate and no status was reported before expiry"
		if c.Error != nil {
			if trimmed := strings.TrimSpace(*c.Error); trimmed != "" {
				errMsg = trimmed
			}
		}
	}
	return &expiredSmsBacklogEntry{
		CommandID:    CanonicalID(c.ID),
		SmsID:        CanonicalID(smsID),
		SmsBatchID:   batchID,
		ExpiresAt:    c.ExpiresAt,
		Reason:       reason,
		ErrorMessage: errMsg,
	}
}

func appendDispatchedSmsIDs(existing []string, added []string, capLimit int) []string {
	if capLimit <= 0 {
		return nil
	}
	if len(added) == 0 && len(existing) <= capLimit {
		seen := make(map[string]bool, len(existing))
		hasDup := false
		for _, id := range existing {
			if !IsUUID(id) {
				hasDup = true
				break
			}
			cid := CanonicalID(id)
			if seen[cid] || cid != id {
				hasDup = true
				break
			}
			seen[cid] = true
		}
		if !hasDup {
			return existing
		}
	}
	combined := make([]string, 0, len(existing)+len(added))
	combined = append(combined, existing...)
	combined = append(combined, added...)
	seenFromEnd := make(map[string]bool, len(combined))
	rev := make([]string, 0, min(len(combined), capLimit))
	for i := len(combined) - 1; i >= 0; i-- {
		id := combined[i]
		if !IsUUID(id) {
			continue
		}
		cid := CanonicalID(id)
		if seenFromEnd[cid] {
			continue
		}
		seenFromEnd[cid] = true
		rev = append(rev, cid)
		if len(rev) >= capLimit {
			break
		}
	}
	slices.Reverse(rev)
	return rev
}

const maxEvictedErrorRunes = 256

func truncateEvictedError(errPtr *string) *string {
	if errPtr == nil || *errPtr == "" {
		return nil
	}
	errStr := *errPtr
	if utf8.RuneCountInString(errStr) > maxEvictedErrorRunes {
		runes := []rune(errStr)
		errStr = string(runes[:maxEvictedErrorRunes])
	}
	return &errStr
}

func buildEvictedCommandRef(c *CommandRecord) EvictedCommandRef {
	scope := c.Scope
	if scope == "" {
		if sc, ok := ScopeOf(c.Type); ok {
			scope = sc
		}
	}
	var shortErr *string
	if c.Status == "failed" || c.Status == "indeterminate" || c.Error != nil {
		shortErr = truncateEvictedError(c.Error)
	}
	return EvictedCommandRef{
		ID:             CanonicalID(c.ID),
		IdempotencyKey: c.IdempotencyKey,
		Type:           c.Type,
		Scope:          scope,
		ParamsHash:     HashApiKey(CanonicalJSON(c.Params)),
		CreatedAt:      c.CreatedAt,
		ExpiresAt:      c.ExpiresAt,
		Status:         c.Status,
		FinishedAt:     clonePtr(c.FinishedAt),
		Error:          shortErr,
	}
}

func appendEvictedCommands(existing []EvictedCommandRef, added []EvictedCommandRef, capLimit int, nowMs int64) []EvictedCommandRef {
	if capLimit <= 0 {
		return nil
	}
	if len(added) == 0 && len(existing) <= capLimit {
		seen := make(map[string]bool, len(existing))
		needsClean := false
		for i := range existing {
			item := &existing[i]
			if !IsUUID(item.ID) || item.IdempotencyKey == "" || item.ExpiresAt <= nowMs {
				needsClean = true
				break
			}
			cid := CanonicalID(item.ID)
			if seen[item.IdempotencyKey] || cid != item.ID {
				needsClean = true
				break
			}
			seen[item.IdempotencyKey] = true
		}
		if !needsClean {
			return existing
		}
	}
	combined := make([]EvictedCommandRef, 0, len(existing)+len(added))
	combined = append(combined, existing...)
	combined = append(combined, added...)
	seenFromEnd := make(map[string]bool, len(combined))
	rev := make([]EvictedCommandRef, 0, min(len(combined), capLimit))
	for i := len(combined) - 1; i >= 0; i-- {
		item := combined[i]
		if !IsUUID(item.ID) || item.IdempotencyKey == "" || item.ExpiresAt <= nowMs {
			continue
		}
		if seenFromEnd[item.IdempotencyKey] {
			continue
		}
		seenFromEnd[item.IdempotencyKey] = true
		item.ID = CanonicalID(item.ID)
		item.FinishedAt = clonePtr(item.FinishedAt)
		item.Error = clonePtr(item.Error)
		rev = append(rev, item)
		if len(rev) >= capLimit {
			break
		}
	}
	slices.Reverse(rev)
	return rev
}

func pruneDispatchedSmsPages(pages []dispatchedSmsPageRef, nowMs int64, capLimit int) ([]dispatchedSmsPageRef, []int) {
	if len(pages) == 0 {
		return nil, nil
	}
	if capLimit <= 0 {
		pruned := make([]int, 0, len(pages))
		for _, p := range pages {
			if p.Page >= 1 {
				pruned = append(pruned, p.Page)
			}
		}
		return nil, pruned
	}
	minCreatedAt := nowMs - dispatchedPageTTLMs
	kept := make([]dispatchedSmsPageRef, 0, len(pages))
	var pruned []int
	seen := make(map[int]bool, len(pages))
	for _, p := range pages {
		if p.Page < 1 || seen[p.Page] {
			continue
		}
		seen[p.Page] = true
		if p.CreatedAt > 0 && p.CreatedAt <= minCreatedAt {
			pruned = append(pruned, p.Page)
			continue
		}
		kept = append(kept, p)
	}
	if len(kept) > capLimit {
		excess := kept[:len(kept)-capLimit]
		for _, p := range excess {
			pruned = append(pruned, p.Page)
		}
		kept = slices.Clone(kept[len(kept)-capLimit:])
	}
	return kept, pruned
}

func activeDispatchedSmsPagesDesc(pages []dispatchedSmsPageRef, nowMs int64) []dispatchedSmsPageRef {
	if len(pages) == 0 {
		return nil
	}
	minCreatedAt := nowMs - dispatchedPageTTLMs
	out := make([]dispatchedSmsPageRef, 0, len(pages))
	seen := make(map[int]bool, len(pages))
	for _, p := range pages {
		if p.Page < 1 || seen[p.Page] {
			continue
		}
		if p.CreatedAt > 0 && p.CreatedAt <= minCreatedAt {
			continue
		}
		seen[p.Page] = true
		out = append(out, p)
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].Page > out[j].Page
	})
	return out
}

func parseDispatchedPageIDs(raw map[string]any) []string {
	if len(raw) == 0 {
		return nil
	}
	idsRaw, ok := raw["ids"]
	if !ok || idsRaw == nil {
		return nil
	}
	switch arr := idsRaw.(type) {
	case []string:
		out := make([]string, 0, len(arr))
		for _, s := range arr {
			if IsUUID(s) {
				out = append(out, CanonicalID(s))
			}
		}
		return out
	case []any:
		out := make([]string, 0, len(arr))
		for _, item := range arr {
			if s, sOk := item.(string); sOk && IsUUID(s) {
				out = append(out, CanonicalID(s))
			}
		}
		return out
	default:
		return nil
	}
}

func mergeExpiredSmsBacklog(existing []expiredSmsBacklogEntry, added []expiredSmsBacklogEntry) []expiredSmsBacklogEntry {
	if len(added) == 0 {
		if len(existing) > 2000 {
			return existing[len(existing)-2000:]
		}
		return existing
	}
	seen := make(map[string]bool, len(existing)+len(added))
	for _, item := range existing {
		seen[CanonicalID(item.CommandID)] = true
	}
	out := existing
	for _, ref := range added {
		if !seen[ref.CommandID] {
			seen[ref.CommandID] = true
			out = append(out, ref)
		}
	}
	if len(out) > 2000 {
		out = out[len(out)-2000:]
	}
	return out
}

func expireStaleCommands(s *deviceControlState, nowMs int64) {
	for i := range s.Commands {
		c := &s.Commands[i]
		if c.Status == "pending" && (c.ExpiresAt <= nowMs || !slices.Contains(s.Grants, c.Scope)) {
			c.Status = "expired"
			c.cachedBytes = 0
		}
	}
}

type txPreserve struct {
	commandID string
	eventID   string
}

// ControlPlane manages SIMP v1 durable commands, idempotency, capabilities, events, and enrollments.
type ControlPlane struct {
	Devices  DeviceStore
	Store    StateStore
	Webhooks WebhookStore
	Now      func() int64

	OnQueued        func(ctx context.Context, deviceID string) error
	OnQueuedBatch   func(ctx context.Context, deviceID string, deliveries []CommandDelivery) error
	OnSubmitted     func(ctx context.Context, record CommandRecord, replay bool)
	OnCompleted     func(ctx context.Context, deviceID string, record CommandRecord) error
	OnGrantsChanged func(deviceID string, grants []Scope)
	OnEvent         func(ctx context.Context, deviceID string, event DeviceEvent) error

	submitLocks       keyedMutex
	eventWebhookLocks keyedMutex
	spillLocks        keyedMutex
}

// NewControlPlane constructs a ControlPlane backed by devices and store.
func NewControlPlane(devices DeviceStore, store StateStore, nowFn ...func() int64) *ControlPlane {
	now := func() int64 { return time.Now().UnixMilli() }
	if len(nowFn) > 0 && nowFn[0] != nil {
		now = nowFn[0]
	}
	return &ControlPlane{
		Devices: devices,
		Store:   store,
		Now:     now,
	}
}

// NowMs returns the ControlPlane's current Unix millisecond timestamp, honoring an injected Now clock.
func (cp *ControlPlane) NowMs() int64 {
	if cp != nil && cp.Now != nil {
		return cp.Now()
	}
	return time.Now().UnixMilli()
}

func (cp *ControlPlane) applyDeviceStateMutation(
	raw map[string]any,
	preserve *txPreserve,
	extraReserveBytes int,
	fn func(s *deviceControlState) error,
) (*deviceControlState, error) {
	s, err := loadDeviceControlState(raw)
	if err != nil {
		return nil, err
	}
	if err := fn(s); err != nil {
		return nil, err
	}

	var preserveCmdID, preserveEvtID string
	if preserve != nil {
		preserveCmdID = preserve.commandID
		preserveEvtID = preserve.eventID
	}

	// Retain at most 500 events.
	if len(s.Events) > 500 {
		s.Events = s.Events[len(s.Events)-500:]
	}

	var doneAll []CommandRecord
	var pending []CommandRecord
	for _, c := range s.Commands {
		if c.Status == "pending" {
			pending = append(pending, c)
		} else {
			doneAll = append(doneAll, c)
		}
	}

	// Determine newest completed command BEFORE slicing to 100 so mass expirations
	// never evict the latest non-expired completed command.
	var latestCompleted *CommandRecord
	for i := range doneAll {
		c := &doneAll[i]
		if c.Status == "expired" {
			continue
		}
		cFin := int64(0)
		if c.FinishedAt != nil {
			cFin = *c.FinishedAt
		}
		lFin := int64(0)
		if latestCompleted != nil && latestCompleted.FinishedAt != nil {
			lFin = *latestCompleted.FinishedAt
		}
		if latestCompleted == nil || cFin >= lFin {
			latestCompleted = c
		}
	}

	keepCommandID := preserveCmdID
	if keepCommandID == "" && latestCompleted != nil {
		keepCommandID = latestCompleted.ID
	}
	if keepCommandID == "" && len(doneAll) > 0 {
		keepCommandID = doneAll[len(doneAll)-1].ID
	}

	var done []CommandRecord
	if preserveCmdID != "" {
		var others []CommandRecord
		var preserved []CommandRecord
		for _, c := range doneAll {
			if c.ID == preserveCmdID {
				preserved = append(preserved, c)
			} else {
				others = append(others, c)
			}
		}
		if len(others) > 99 {
			others = others[len(others)-99:]
		}
		done = append(others, preserved...)
	} else if len(doneAll) <= 100 {
		done = doneAll
	} else {
		cutoff := len(doneAll) - 100
		tail := doneAll[cutoff:]
		hasKeep := false
		for _, c := range tail {
			if c.ID == keepCommandID {
				hasKeep = true
				break
			}
		}
		if keepCommandID != "" && !hasKeep {
			var kept *CommandRecord
			for i := range doneAll {
				if doneAll[i].ID == keepCommandID {
					kept = &doneAll[i]
					break
				}
			}
			if kept != nil {
				done = make([]CommandRecord, 0, 100)
				done = append(done, *kept)
				done = append(done, doneAll[len(doneAll)-99:]...)
			} else {
				done = tail
			}
		} else {
			done = tail
		}
	}

	// Cap completed-command history independently at 256 KiB while keeping at least keepCommandID.
	doneBytes := commandSliceJSONBytes(done)
	if doneBytes > MaxCompletedCommandBytes && len(done) > 1 {
		dropped := make(map[string]bool)
		keptDone := len(done)
		for i := range done {
			c := &done[i]
			if doneBytes <= MaxCompletedCommandBytes || keptDone <= 1 {
				break
			}
			if c.ID == keepCommandID {
				continue
			}
			doneBytes -= c.jsonByteLen() + 1
			dropped[c.ID] = true
			keptDone--
		}
		if len(dropped) > 0 {
			filtered := make([]CommandRecord, 0, keptDone)
			for _, c := range done {
				if !dropped[c.ID] {
					filtered = append(filtered, c)
				}
			}
			done = filtered
		}
	}

	s.Commands = append(done, pending...)

	nowForEvict := cp.NowMs()
	dispatchedCap := dispatchedL1HardCap
	evictedCap := maxEvictedCommands
	pagesCap := maxDispatchedPages

	// Record evicted completed commands into EvictedCommands (capped at 300, pruning expired),
	// and sms.send/mms.send commands into ExpiredSmsBacklog (when still needing reconciliation)
	// or DispatchedSmsIDs (otherwise).
	if len(doneAll) > 0 {
		retainedIDs := make(map[string]bool, len(s.Commands))
		for i := range s.Commands {
			retainedIDs[CanonicalID(s.Commands[i].ID)] = true
		}
		var evictedBacklog []expiredSmsBacklogEntry
		var evictedDispatched []string
		var evictedRefs []EvictedCommandRef
		for i := range doneAll {
			c := &doneAll[i]
			if retainedIDs[CanonicalID(c.ID)] {
				continue
			}
			if c.IdempotencyKey != "" && IsUUID(c.ID) && c.ExpiresAt > nowForEvict {
				evictedRefs = append(evictedRefs, buildEvictedCommandRef(c))
			}
			if ref := extractExpiredSmsBacklogEntry(c, nowForEvict, true); ref != nil {
				evictedBacklog = append(evictedBacklog, *ref)
			} else if c.Type == "sms.send" || c.Type == "mms.send" {
				if smsID, ok := c.Params["smsId"].(string); ok && IsUUID(smsID) {
					evictedDispatched = append(evictedDispatched, CanonicalID(smsID))
				}
			}
		}
		if len(evictedBacklog) > 0 {
			s.ExpiredSmsBacklog = mergeExpiredSmsBacklog(s.ExpiredSmsBacklog, evictedBacklog)
		}
		if len(evictedDispatched) > 0 || len(s.DispatchedSmsIDs) > dispatchedCap {
			s.DispatchedSmsIDs = appendDispatchedSmsIDs(s.DispatchedSmsIDs, evictedDispatched, dispatchedCap)
		}
		s.EvictedCommands = appendEvictedCommands(s.EvictedCommands, evictedRefs, evictedCap, nowForEvict)
	} else {
		if len(s.DispatchedSmsIDs) > dispatchedCap {
			s.DispatchedSmsIDs = appendDispatchedSmsIDs(s.DispatchedSmsIDs, nil, dispatchedCap)
		}
		if len(s.EvictedCommands) > 0 {
			s.EvictedCommands = appendEvictedCommands(s.EvictedCommands, nil, evictedCap, nowForEvict)
		}
	}
	if len(s.DispatchedSmsPages) > 0 {
		var pruned []int
		s.DispatchedSmsPages, pruned = pruneDispatchedSmsPages(s.DispatchedSmsPages, nowForEvict, pagesCap)
		if len(pruned) > 0 {
			s.prunedDispatchedPages = append(s.prunedDispatchedPages, pruned...)
		}
	}

	totalBytes := stateJSONBytes(s)
	if totalBytes > 700000 {
		// FIRST: trim internal metadata before evicting any completed command or retained event!
		// Never trim unspilled s.DispatchedSmsIDs here — those IDs must spill to sms_dispatched:<id>:<page>.
		evictedCap = 100
		pagesCap = 500
		const backlogCap = 500
		trimmedMeta := false
		if len(s.EvictedCommands) > 100 {
			s.EvictedCommands = s.EvictedCommands[len(s.EvictedCommands)-100:]
			trimmedMeta = true
		}
		if len(s.DispatchedSmsPages) > pagesCap {
			for _, p := range s.DispatchedSmsPages[:len(s.DispatchedSmsPages)-pagesCap] {
				if p.Page >= 1 {
					s.prunedDispatchedPages = append(s.prunedDispatchedPages, p.Page)
				}
			}
			s.DispatchedSmsPages = s.DispatchedSmsPages[len(s.DispatchedSmsPages)-pagesCap:]
			trimmedMeta = true
		}
		if len(s.ExpiredSmsBacklog) > backlogCap {
			var droppedSmsIDs []string
			for _, item := range s.ExpiredSmsBacklog[:len(s.ExpiredSmsBacklog)-backlogCap] {
				if IsUUID(item.SmsID) {
					droppedSmsIDs = append(droppedSmsIDs, CanonicalID(item.SmsID))
				}
			}
			s.ExpiredSmsBacklog = s.ExpiredSmsBacklog[len(s.ExpiredSmsBacklog)-backlogCap:]
			if len(droppedSmsIDs) > 0 {
				s.DispatchedSmsIDs = appendDispatchedSmsIDs(s.DispatchedSmsIDs, droppedSmsIDs, dispatchedCap)
			}
			trimmedMeta = true
		}
		if trimmedMeta {
			totalBytes = stateJSONBytes(s)
		}

		// SECOND (only if still > 700,000): prune oldest completed commands (preserving keepCommandID).
		if totalBytes > 700000 {
			droppedCmds := make(map[string]bool)
			keptCmds := len(s.Commands)
			for i := range s.Commands {
				c := &s.Commands[i]
				if totalBytes <= 700000 {
					break
				}
				if c.Status == "pending" || c.ID == keepCommandID {
					continue
				}
				extra := 0
				if keptCmds > 1 {
					extra = 1
				}
				totalBytes -= c.jsonByteLen() + extra
				droppedCmds[c.ID] = true
				keptCmds--
			}
			if len(droppedCmds) > 0 {
				filtered := make([]CommandRecord, 0, keptCmds)
				var prunedBacklog []expiredSmsBacklogEntry
				var prunedDispatched []string
				var prunedRefs []EvictedCommandRef
				for i := range s.Commands {
					c := &s.Commands[i]
					if !droppedCmds[c.ID] {
						filtered = append(filtered, *c)
						continue
					}
					if c.IdempotencyKey != "" && IsUUID(c.ID) && c.ExpiresAt > nowForEvict {
						prunedRefs = append(prunedRefs, buildEvictedCommandRef(c))
					}
					if ref := extractExpiredSmsBacklogEntry(c, nowForEvict, true); ref != nil {
						prunedBacklog = append(prunedBacklog, *ref)
					} else if c.Type == "sms.send" || c.Type == "mms.send" {
						if smsID, ok := c.Params["smsId"].(string); ok && IsUUID(smsID) {
							prunedDispatched = append(prunedDispatched, CanonicalID(smsID))
						}
					}
				}
				s.Commands = filtered
				if len(prunedBacklog) > 0 {
					s.ExpiredSmsBacklog = mergeExpiredSmsBacklog(s.ExpiredSmsBacklog, prunedBacklog)
					if len(s.ExpiredSmsBacklog) > backlogCap {
						var droppedSmsIDs []string
						for _, item := range s.ExpiredSmsBacklog[:len(s.ExpiredSmsBacklog)-backlogCap] {
							if IsUUID(item.SmsID) {
								droppedSmsIDs = append(droppedSmsIDs, CanonicalID(item.SmsID))
							}
						}
						s.ExpiredSmsBacklog = s.ExpiredSmsBacklog[len(s.ExpiredSmsBacklog)-backlogCap:]
						if len(droppedSmsIDs) > 0 {
							s.DispatchedSmsIDs = appendDispatchedSmsIDs(s.DispatchedSmsIDs, droppedSmsIDs, dispatchedCap)
						}
					}
				}
				if len(prunedDispatched) > 0 {
					s.DispatchedSmsIDs = appendDispatchedSmsIDs(s.DispatchedSmsIDs, prunedDispatched, dispatchedCap)
				}
				if len(prunedRefs) > 0 {
					s.EvictedCommands = appendEvictedCommands(s.EvictedCommands, prunedRefs, evictedCap, nowForEvict)
				}
				totalBytes = stateJSONBytes(s)
			}
		}

		// THIRD (only if still > 700,000): prune oldest events (preserving preserveEvtID).
		if totalBytes > 700000 {
			droppedEvents := make(map[string]bool)
			keptEvents := len(s.Events)
			for _, e := range s.Events {
				if totalBytes <= 700000 {
					break
				}
				if e.ID == preserveEvtID {
					continue
				}
				extra := 0
				if keptEvents > 1 {
					extra = 1
				}
				totalBytes -= utf8JSONBytes(e) + extra
				droppedEvents[e.ID] = true
				keptEvents--
			}
			if len(droppedEvents) > 0 {
				filtered := make([]storedDeviceEvent, 0, keptEvents)
				for _, e := range s.Events {
					if !droppedEvents[e.ID] {
						filtered = append(filtered, e)
					}
				}
				s.Events = filtered
				totalBytes = stateJSONBytes(s)
			}
		}
	}

	if totalBytes+extraReserveBytes > 900000 {
		trimmed := false
		if len(s.EvictedCommands) > 100 {
			s.EvictedCommands = s.EvictedCommands[len(s.EvictedCommands)-100:]
			trimmed = true
		}
		if len(s.DispatchedSmsPages) > 500 {
			for _, p := range s.DispatchedSmsPages[:len(s.DispatchedSmsPages)-500] {
				if p.Page >= 1 {
					s.prunedDispatchedPages = append(s.prunedDispatchedPages, p.Page)
				}
			}
			s.DispatchedSmsPages = s.DispatchedSmsPages[len(s.DispatchedSmsPages)-500:]
			trimmed = true
		}
		if len(s.ExpiredSmsBacklog) > 500 {
			var droppedSmsIDs []string
			for _, item := range s.ExpiredSmsBacklog[:len(s.ExpiredSmsBacklog)-500] {
				if IsUUID(item.SmsID) {
					droppedSmsIDs = append(droppedSmsIDs, CanonicalID(item.SmsID))
				}
			}
			s.ExpiredSmsBacklog = s.ExpiredSmsBacklog[len(s.ExpiredSmsBacklog)-500:]
			if len(droppedSmsIDs) > 0 {
				s.DispatchedSmsIDs = appendDispatchedSmsIDs(s.DispatchedSmsIDs, droppedSmsIDs, dispatchedCap)
			}
			trimmed = true
		}
		if trimmed {
			totalBytes = stateJSONBytes(s)
		}

		emergencyDrop := make(map[string]bool)
		keptCmds := len(s.Commands)
		for i := range s.Commands {
			c := &s.Commands[i]
			if totalBytes+extraReserveBytes <= 900000 {
				break
			}
			if c.Status == "pending" {
				continue
			}
			extra := 0
			if keptCmds > 1 {
				extra = 1
			}
			totalBytes -= c.jsonByteLen() + extra
			emergencyDrop[c.ID] = true
			keptCmds--
		}
		if len(emergencyDrop) > 0 {
			filtered := make([]CommandRecord, 0, keptCmds)
			var extraBacklog []expiredSmsBacklogEntry
			var extraDispatched []string
			var extraEvicted []EvictedCommandRef
			for i := range s.Commands {
				c := &s.Commands[i]
				if !emergencyDrop[c.ID] {
					filtered = append(filtered, *c)
					continue
				}
				if c.IdempotencyKey != "" && IsUUID(c.ID) && c.ExpiresAt > nowForEvict {
					extraEvicted = append(extraEvicted, buildEvictedCommandRef(c))
				}
				if ref := extractExpiredSmsBacklogEntry(c, nowForEvict, true); ref != nil {
					extraBacklog = append(extraBacklog, *ref)
				} else if c.Type == "sms.send" || c.Type == "mms.send" {
					if smsID, ok := c.Params["smsId"].(string); ok && IsUUID(smsID) {
						extraDispatched = append(extraDispatched, CanonicalID(smsID))
					}
				}
			}
			s.Commands = filtered
			if len(extraBacklog) > 0 {
				s.ExpiredSmsBacklog = mergeExpiredSmsBacklog(s.ExpiredSmsBacklog, extraBacklog)
				if len(s.ExpiredSmsBacklog) > 500 {
					var droppedSmsIDs []string
					for _, item := range s.ExpiredSmsBacklog[:len(s.ExpiredSmsBacklog)-500] {
						if IsUUID(item.SmsID) {
							droppedSmsIDs = append(droppedSmsIDs, CanonicalID(item.SmsID))
						}
					}
					s.ExpiredSmsBacklog = s.ExpiredSmsBacklog[len(s.ExpiredSmsBacklog)-500:]
					if len(droppedSmsIDs) > 0 {
						s.DispatchedSmsIDs = appendDispatchedSmsIDs(s.DispatchedSmsIDs, droppedSmsIDs, dispatchedCap)
					}
				}
			}
			if len(extraDispatched) > 0 {
				s.DispatchedSmsIDs = appendDispatchedSmsIDs(s.DispatchedSmsIDs, extraDispatched, dispatchedCap)
			}
			if len(extraEvicted) > 0 {
				s.EvictedCommands = appendEvictedCommands(s.EvictedCommands, extraEvicted, 100, nowForEvict)
			}
			totalBytes = stateJSONBytes(s)
		}
		for totalBytes+extraReserveBytes > 900000 && len(s.EvictedCommands) > 0 {
			dropCount := min(len(s.EvictedCommands), max(1, (totalBytes+extraReserveBytes-900000)/200+1))
			s.EvictedCommands = s.EvictedCommands[dropCount:]
			totalBytes = stateJSONBytes(s)
		}
	}

	if totalBytes+extraReserveBytes > 900000 {
		return nil, TooManyRequests("Device queue is full")
	}
	if err := storeDeviceControlState(raw, s); err != nil {
		return nil, err
	}
	return s, nil
}

func (cp *ControlPlane) tx(
	ctx context.Context,
	deviceID string,
	preserve *txPreserve,
	fn func(s *deviceControlState) error,
) error {
	_, err := cp.txCheckSpill(ctx, deviceID, preserve, fn)
	return err
}

func (cp *ControlPlane) clearDispatchedSmsPages(ctx context.Context, cid string, pages []int) {
	if len(pages) == 0 {
		return
	}
	cleanCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	seen := make(map[int]bool, len(pages))
	for _, p := range pages {
		if p < 1 || seen[p] {
			continue
		}
		seen[p] = true
		oldKey := fmt.Sprintf("sms_dispatched:%s:%d", cid, p)
		_ = cp.Store.Transact(cleanCtx, oldKey, func(st map[string]any) error {
			for k := range st {
				delete(st, k)
			}
			return nil
		})
	}
}

func (cp *ControlPlane) txCheckSpill(
	ctx context.Context,
	deviceID string,
	preserve *txPreserve,
	fn func(s *deviceControlState) error,
) (bool, error) {
	if !IsUUID(deviceID) {
		return false, BadRequest("Invalid device id")
	}
	cid := CanonicalID(deviceID)
	key := "device:" + cid
	needsSpill := false
	var prunedPages []int
	err := cp.Store.Transact(ctx, key, func(raw map[string]any) error {
		needsSpill = false
		prunedPages = nil
		s, mErr := cp.applyDeviceStateMutation(raw, preserve, 0, fn)
		if mErr != nil {
			return mErr
		}
		needsSpill = len(s.DispatchedSmsIDs) >= dispatchedL1SpillThreshold
		prunedPages = s.prunedDispatchedPages
		return nil
	})
	if err == nil && len(prunedPages) > 0 {
		cp.clearDispatchedSmsPages(ctx, cid, prunedPages)
	}
	return needsSpill, err
}

// spillDispatchedSmsIDs persists chunks of 150 committed SMS IDs from L1 device:<id>
// into append-only sms_dispatched:<deviceId>:<page> spillover pages (two-phase: persist
// up to 30 chunks of 150 IDs to their spillover pages first, then remove the persisted
// IDs from L1 and record all persisted page refs in device:<id> in a single transaction).
func (cp *ControlPlane) spillDispatchedSmsIDs(ctx context.Context, deviceID string) error {
	if !IsUUID(deviceID) {
		return nil
	}
	devID := CanonicalID(deviceID)
	unlock := cp.spillLocks.lock(devID)
	defer unlock()

	workCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 30*time.Second)
	defer cancel()

	type plannedChunk struct {
		pageNum int
		ids     []string
	}

	remainingBudget := 30
	for remainingBudget > 0 {
		var chunks []plannedChunk
		if err := cp.Store.Read(workCtx, "device:"+devID, func(raw map[string]any) error {
			if len(raw) == 0 {
				return nil
			}
			s, lErr := loadDeviceControlState(raw)
			if lErr != nil {
				return lErr
			}
			if len(s.DispatchedSmsIDs) < dispatchedL1SpillThreshold {
				return nil
			}
			nextPage := s.DispatchedSmsNextPage
			for _, p := range s.DispatchedSmsPages {
				if p.Page >= nextPage {
					nextPage = p.Page + 1
				}
			}
			if nextPage < 1 {
				nextPage = 1
			}

			offset := 0
			for len(s.DispatchedSmsIDs)-offset >= dispatchedL1SpillThreshold && len(chunks) < remainingBudget {
				n := min(dispatchedSpillChunk, len(s.DispatchedSmsIDs)-offset)
				chunk := make([]string, 0, n)
				seen := make(map[string]bool, n)
				for _, id := range s.DispatchedSmsIDs[offset : offset+n] {
					if IsUUID(id) {
						cid := CanonicalID(id)
						if !seen[cid] {
							seen[cid] = true
							chunk = append(chunk, cid)
						}
					}
				}
				offset += n
				if len(chunk) > 0 {
					chunks = append(chunks, plannedChunk{
						pageNum: nextPage,
						ids:     chunk,
					})
					nextPage++
				}
			}
			return nil
		}); err != nil {
			return err
		}
		if len(chunks) == 0 {
			return nil
		}

		nowMs := cp.NowMs()
		persistedChunks := make([]plannedChunk, 0, len(chunks))
		var pageWriteErr error
		for _, pc := range chunks {
			pageKey := fmt.Sprintf("sms_dispatched:%s:%d", devID, pc.pageNum)
			chunkIDs := pc.ids
			if err := cp.Store.Transact(workCtx, pageKey, func(pageState map[string]any) error {
				existing := parseDispatchedPageIDs(pageState)
				merged := make([]string, 0, len(existing)+len(chunkIDs))
				seen := make(map[string]bool, len(existing)+len(chunkIDs))
				for _, id := range existing {
					if !seen[id] {
						seen[id] = true
						merged = append(merged, id)
					}
				}
				for _, id := range chunkIDs {
					if !seen[id] {
						seen[id] = true
						merged = append(merged, id)
					}
				}
				idsAny := make([]any, len(merged))
				for i, id := range merged {
					idsAny[i] = id
				}
				for k := range pageState {
					delete(pageState, k)
				}
				pageState["createdAt"] = json.Number(strconv.FormatInt(nowMs, 10))
				pageState["ids"] = idsAny
				return nil
			}); err != nil {
				pageWriteErr = err
				break
			}
			persistedChunks = append(persistedChunks, pc)
		}
		if len(persistedChunks) == 0 {
			return pageWriteErr
		}
		remainingBudget -= len(persistedChunks)

		spilledSet := make(map[string]bool, len(persistedChunks)*dispatchedSpillChunk)
		for _, pc := range persistedChunks {
			for _, id := range pc.ids {
				spilledSet[id] = true
			}
		}
		stillNeedsSpill, err := cp.txCheckSpill(workCtx, devID, nil, func(s *deviceControlState) error {
			if len(s.DispatchedSmsIDs) > 0 {
				rem := make([]string, 0, len(s.DispatchedSmsIDs))
				for _, id := range s.DispatchedSmsIDs {
					cid := CanonicalID(id)
					if !spilledSet[cid] {
						rem = append(rem, cid)
					}
				}
				s.DispatchedSmsIDs = rem
			}
			for _, pc := range persistedChunks {
				hasPage := false
				for i := range s.DispatchedSmsPages {
					if s.DispatchedSmsPages[i].Page == pc.pageNum {
						s.DispatchedSmsPages[i].CreatedAt = nowMs
						hasPage = true
						break
					}
				}
				if !hasPage {
					s.DispatchedSmsPages = append(s.DispatchedSmsPages, dispatchedSmsPageRef{
						Page:      pc.pageNum,
						CreatedAt: nowMs,
					})
				}
				if pc.pageNum+1 > s.DispatchedSmsNextPage {
					s.DispatchedSmsNextPage = pc.pageNum + 1
				}
			}
			return nil
		})
		if err != nil {
			return err
		}
		if pageWriteErr != nil {
			return pageWriteErr
		}
		if !stillNeedsSpill {
			return nil
		}
	}
	return nil
}

func (cp *ControlPlane) view(
	ctx context.Context,
	deviceID string,
	fn func(s *deviceControlState) error,
) error {
	if !IsUUID(deviceID) {
		return BadRequest("Invalid device id")
	}
	nowMs := cp.Now()
	key := "device:" + CanonicalID(deviceID)
	return cp.Store.Read(ctx, key, func(raw map[string]any) error {
		s, err := loadDeviceControlState(raw)
		if err != nil {
			return err
		}
		expireStaleCommands(s, nowMs)
		return fn(s)
	})
}

// RequireEnabled returns the Device if it exists and is enabled, else 403 Forbidden.
func (cp *ControlPlane) RequireEnabled(ctx context.Context, deviceID string) (*Device, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	dev, err := cp.Devices.GetByID(ctx, CanonicalID(deviceID))
	if err != nil {
		return nil, err
	}
	if dev == nil || !dev.Enabled {
		return nil, Forbidden("Device is missing or disabled")
	}
	return dev, nil
}

func (cp *ControlPlane) notifyQueued(ctx context.Context, cid string, deliveries []CommandDelivery) {
	if cp.OnQueued != nil {
		_ = cp.OnQueued(ctx, cid)
	} else if cp.OnQueuedBatch != nil {
		_ = cp.OnQueuedBatch(ctx, cid, deliveries)
	}
}

func (cp *ControlPlane) rollbackCreatedIdempotencyKey(idemKey, createdCommandID string) {
	rbCtx, rbCancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer rbCancel()
	_ = cp.Store.Transact(rbCtx, idemKey, func(s map[string]any) error {
		if existingRaw, hasExisting := s["command"]; hasExisting && existingRaw != nil {
			if rawBytes, mErr := json.Marshal(existingRaw); mErr == nil {
				var cur Command
				dec := json.NewDecoder(bytes.NewReader(rawBytes))
				dec.UseNumber()
				if dec.Decode(&cur) == nil && CanonicalID(cur.ID) == CanonicalID(createdCommandID) {
					delete(s, "command")
				}
			}
		}
		return nil
	})
}

func (cp *ControlPlane) recoverCommittedCommand(
	ctx context.Context,
	cid string,
	envelope Command,
	params map[string]any,
) (CommandRecord, bool, error) {
	recCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()

	targetID := CanonicalID(envelope.ID)
	var recovered CommandRecord
	var found bool

	attempt := func() error {
		recovered = CommandRecord{}
		found = false
		nowMs := cp.NowMs()
		err := cp.Store.Transact(recCtx, "device:"+cid, func(raw map[string]any) error {
			if len(raw) == 0 {
				return errReadOnlyRollback
			}
			s, lErr := loadDeviceControlState(raw)
			if lErr != nil {
				return lErr
			}
			expireStaleCommands(s, nowMs)
			for i := range s.Commands {
				c := &s.Commands[i]
				if CanonicalID(c.ID) == targetID {
					cpRec := *c
					cpRec.smsExpiredReconciled = false
					recovered = cpRec
					found = true
					return errReadOnlyRollback
				}
			}
			for i := range s.EvictedCommands {
				ev := &s.EvictedCommands[i]
				if CanonicalID(ev.ID) == targetID {
					evScope := ev.Scope
					if evScope == "" {
						evScope, _ = ScopeOf(ev.Type)
					}
					recovered = CommandRecord{
						Version:        1,
						ID:             ev.ID,
						DeviceID:       cid,
						Type:           ev.Type,
						Scope:          evScope,
						Params:         deepCloneJSONMap(params),
						IdempotencyKey: ev.IdempotencyKey,
						CreatedAt:      ev.CreatedAt,
						ExpiresAt:      ev.ExpiresAt,
						Status:         ev.Status,
						Error:          clonePtr(ev.Error),
						FinishedAt:     clonePtr(ev.FinishedAt),
					}
					found = true
					return errReadOnlyRollback
				}
			}
			return errReadOnlyRollback
		})
		if err == nil || errors.Is(err, errReadOnlyRollback) {
			return nil
		}
		return err
	}

	if err := attempt(); err != nil {
		time.Sleep(25 * time.Millisecond)
		if err2 := attempt(); err2 != nil {
			return CommandRecord{}, false, err2
		}
	}
	return recovered, found, nil
}

// Submit validates, deduplicates via durable idempotency, and queues a Command.
func (cp *ControlPlane) Submit(ctx context.Context, deviceID string, input CommandInput) (*CommandRecord, error) {
	rec, _, err := cp.submitInternal(ctx, deviceID, input, false)
	return rec, err
}

func (cp *ControlPlane) submitInternal(
	ctx context.Context,
	deviceID string,
	input CommandInput,
	skipNotify bool,
) (*CommandRecord, *CommandDelivery, error) {
	if !IsUUID(deviceID) {
		return nil, nil, BadRequest("Invalid device id")
	}
	cid := CanonicalID(deviceID)
	scope, err := ValidateCommand(input)
	if err != nil {
		return nil, nil, err
	}

	unlock := cp.submitLocks.lock(cid)
	var out CommandRecord
	var wasReplay bool
	var apiKeyHash string
	var needsDispatchedSpill bool
	err = func() error {
		defer unlock()

		dev, rErr := cp.RequireEnabled(ctx, cid)
		if rErr != nil {
			return rErr
		}
		if dev.ApiKeyHash != nil {
			apiKeyHash = *dev.ApiKeyHash
		}

		nowMs := cp.Now()
		ttlMs := int64(120000)
		if input.TTLMs != nil {
			ttlMs = *input.TTLMs
		}
		newID := NewUUID()
		idemKey := fmt.Sprintf("idempotency:%s:%s", cid, HashApiKey(input.IdempotencyKey))

		createdIdem := false
		var idemStatus string
		var idemFinishedAt *int64
		var idemError *string
		envelope, iErr := TransactState(ctx, cp.Store, idemKey, func(s map[string]any) (Command, error) {
			if existingRaw, hasExisting := s["command"]; hasExisting && existingRaw != nil {
				rawBytes, mErr := json.Marshal(existingRaw)
				if mErr != nil {
					return Command{}, mErr
				}
				var prior Command
				dec := json.NewDecoder(bytes.NewReader(rawBytes))
				dec.UseNumber()
				if dErr := dec.Decode(&prior); dErr != nil {
					return Command{}, dErr
				}
				if prior.Type != input.Type || CanonicalJSON(prior.Params) != CanonicalJSON(input.Params) {
					return Command{}, Conflict("Idempotency key has different parameters")
				}
				createdIdem = false
				idemStatus = ""
				idemFinishedAt = nil
				idemError = nil
				if stStr, ok := s["status"].(string); ok && stStr != "" {
					idemStatus = stStr
				}
				if finRaw, hasFin := s["finishedAt"]; hasFin && finRaw != nil {
					if finVal, fOk := asSafeInt(finRaw); fOk {
						idemFinishedAt = &finVal
					}
				}
				if errStr, ok := s["error"].(string); ok && errStr != "" {
					idemError = &errStr
				}
				return prior, nil
			}
			createdIdem = true
			idemStatus = ""
			idemFinishedAt = nil
			idemError = nil
			cmd := Command{
				Version:        1,
				ID:             newID,
				DeviceID:       cid,
				Type:           input.Type,
				Scope:          scope,
				Params:         deepCloneJSONMap(input.Params),
				IdempotencyKey: input.IdempotencyKey,
				CreatedAt:      nowMs,
				ExpiresAt:      nowMs + ttlMs,
			}
			s["command"] = cmd
			return cmd, nil
		})
		if iErr != nil {
			return iErr
		}

		inputParamsHash := HashApiKey(CanonicalJSON(input.Params))
		var txErr error
		needsDispatchedSpill, txErr = cp.txCheckSpill(ctx, cid, nil, func(s *deviceControlState) error {
			if !slices.Contains(s.Grants, scope) {
				return Forbidden(fmt.Sprintf("Device has no %s grant", scope))
			}
			if len(s.Capabilities) > 0 && !slices.Contains(s.Capabilities, scope) {
				return BadRequest(fmt.Sprintf("Device does not provide %s", scope))
			}
			expireStaleCommands(s, nowMs)
			for _, prior := range s.Commands {
				if prior.IdempotencyKey == input.IdempotencyKey {
					if prior.Type != input.Type || CanonicalJSON(prior.Params) != CanonicalJSON(input.Params) {
						return Conflict("Idempotency key has different parameters")
					}
					wasReplay = true
					cleanPrior := prior
					cleanPrior.smsExpiredReconciled = false
					out = cleanPrior
					return nil
				}
			}
			for _, ev := range s.EvictedCommands {
				if ev.IdempotencyKey == input.IdempotencyKey {
					if ev.Type != input.Type || ev.ParamsHash != inputParamsHash {
						return Conflict("Idempotency key has different parameters")
					}
					evScope := ev.Scope
					if evScope == "" {
						evScope = scope
					}
					evStatus := ev.Status
					if (evStatus == "" || evStatus == "pending") && ev.ExpiresAt <= nowMs {
						evStatus = "expired"
					}
					wasReplay = true
					out = CommandRecord{
						Version:        1,
						ID:             ev.ID,
						DeviceID:       cid,
						Type:           ev.Type,
						Scope:          evScope,
						Params:         deepCloneJSONMap(input.Params),
						IdempotencyKey: ev.IdempotencyKey,
						CreatedAt:      ev.CreatedAt,
						ExpiresAt:      ev.ExpiresAt,
						Status:         evStatus,
						Error:          clonePtr(ev.Error),
						FinishedAt:     clonePtr(ev.FinishedAt),
					}
					return nil
				}
			}
			if !createdIdem && (idemStatus != "" || envelope.ExpiresAt <= nowMs) {
				replayStatus := idemStatus
				if replayStatus == "" || (replayStatus == "pending" && envelope.ExpiresAt <= nowMs) {
					replayStatus = "expired"
				}
				wasReplay = true
				out = CommandRecord{
					Version:        envelope.Version,
					ID:             envelope.ID,
					DeviceID:       envelope.DeviceID,
					Type:           envelope.Type,
					Scope:          envelope.Scope,
					Params:         deepCloneJSONMap(envelope.Params),
					IdempotencyKey: envelope.IdempotencyKey,
					CreatedAt:      envelope.CreatedAt,
					ExpiresAt:      envelope.ExpiresAt,
					Status:         replayStatus,
					Error:          clonePtr(idemError),
					FinishedAt:     clonePtr(idemFinishedAt),
				}
				return nil
			}
			wasReplay = false
			expireStaleCommands(s, nowMs)
			var pending []CommandRecord
			var done []CommandRecord
			for _, c := range s.Commands {
				if c.Status == "pending" {
					pending = append(pending, c)
				} else {
					done = append(done, c)
				}
			}
			if len(pending) >= 500 {
				return TooManyRequests("Device queue is full")
			}
			status := "pending"
			if envelope.ExpiresAt <= nowMs {
				status = "expired"
			}
			rec := CommandRecord{
				Version:        envelope.Version,
				ID:             envelope.ID,
				DeviceID:       envelope.DeviceID,
				Type:           envelope.Type,
				Scope:          envelope.Scope,
				Params:         deepCloneJSONMap(envelope.Params),
				IdempotencyKey: envelope.IdempotencyKey,
				CreatedAt:      envelope.CreatedAt,
				ExpiresAt:      envelope.ExpiresAt,
				Status:         status,
			}
			nextPending := pending
			if rec.Status == "pending" {
				nextPending = append(slices.Clone(pending), rec)
			}
			if commandSliceJSONBytes(nextPending) > MaxPendingBytes {
				return TooManyRequests("Device queue is full")
			}
			s.Commands = append(append(done, pending...), rec)
			if rec.Type == "sms.send" || rec.Type == "mms.send" {
				if rawSmsID, ok := rec.Params["smsId"].(string); ok && IsUUID(rawSmsID) {
					s.DispatchedSmsIDs = appendDispatchedSmsIDs(s.DispatchedSmsIDs, []string{CanonicalID(rawSmsID)}, dispatchedL1HardCap)
				}
			}
			out = rec
			return nil
		})
		if txErr != nil {
			var httpErr *HttpError
			if errors.As(txErr, &httpErr) {
				if createdIdem && (httpErr.Status == 400 || httpErr.Status == 403 || httpErr.Status == 429) {
					cp.rollbackCreatedIdempotencyKey(idemKey, newID)
				}
				return txErr
			}
			recovered, found, recErr := cp.recoverCommittedCommand(ctx, cid, envelope, input.Params)
			if recErr == nil {
				if found {
					out = recovered
					wasReplay = !createdIdem
					if cp.OnSubmitted != nil {
						cp.OnSubmitted(ctx, out, wasReplay)
					}
					return nil
				}
				if createdIdem {
					cp.rollbackCreatedIdempotencyKey(idemKey, newID)
				}
			}
			return txErr
		}

		if cp.OnSubmitted != nil {
			cp.OnSubmitted(ctx, out, wasReplay)
		}
		return nil
	}()
	if err != nil {
		return nil, nil, err
	}

	var delivery *CommandDelivery
	var deliveries []CommandDelivery
	if out.Status == "pending" && apiKeyHash != "" {
		if signed, sErr := SignCommandRecord(out, apiKeyHash); sErr == nil {
			delivery = &signed
			deliveries = []CommandDelivery{signed}
		}
	}
	if !skipNotify && out.Status == "pending" {
		cp.notifyQueued(context.WithoutCancel(ctx), cid, deliveries)
	}
	if needsDispatchedSpill {
		_ = cp.spillDispatchedSmsIDs(context.WithoutCancel(ctx), cid)
	}
	return &out, delivery, nil
}

// SubmitBatchOutcome holds the per-item outcome of ControlPlane.SubmitBatch.
type SubmitBatchOutcome struct {
	Record *CommandRecord
	Err    error
}

// SubmitBatch validates, deduplicates, and queues a batch of commands for deviceID
// in a single device control state transaction, signing pending commands and notifying once.
func (cp *ControlPlane) SubmitBatch(ctx context.Context, deviceID string, inputs []CommandInput) ([]SubmitBatchOutcome, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	cid := CanonicalID(deviceID)
	if len(inputs) == 0 {
		return []SubmitBatchOutcome{}, nil
	}

	type preValidated struct {
		valid bool
		scope Scope
		id    string
		err   error
	}
	pre := make([]preValidated, len(inputs))
	validCount := 0
	for i := range inputs {
		sc, vErr := ValidateCommand(inputs[i])
		if vErr != nil {
			pre[i] = preValidated{err: vErr}
			continue
		}
		pre[i] = preValidated{
			valid: true,
			scope: sc,
			id:    NewUUID(),
		}
		validCount++
	}

	unlock := cp.submitLocks.lock(cid)
	outcomes := make([]SubmitBatchOutcome, len(inputs))
	replays := make([]bool, len(inputs))
	var apiKeyHash string
	var needsDispatchedSpill bool

	err := func() error {
		defer unlock()

		dev, rErr := cp.RequireEnabled(ctx, cid)
		if rErr != nil {
			return rErr
		}
		if dev.ApiKeyHash != nil {
			apiKeyHash = *dev.ApiKeyHash
		}
		for i := range pre {
			if !pre[i].valid {
				outcomes[i] = SubmitBatchOutcome{Err: pre[i].err}
			}
		}
		if validCount == 0 {
			return nil
		}

		nowMs := cp.NowMs()
		var txErr error
		needsDispatchedSpill, txErr = cp.txCheckSpill(ctx, cid, nil, func(s *deviceControlState) error {
			for i := range pre {
				if pre[i].valid {
					outcomes[i] = SubmitBatchOutcome{}
					replays[i] = false
				}
			}

			expireStaleCommands(s, nowMs)

			done := make([]CommandRecord, 0, len(s.Commands))
			pending := make([]CommandRecord, 0, len(s.Commands)+validCount)
			byIdem := make(map[string]CommandRecord, len(s.Commands)+validCount)
			bySmsID := make(map[string]CommandRecord)
			var newlyDispatched []string
			for i := range s.Commands {
				c := s.Commands[i]
				if _, exists := byIdem[c.IdempotencyKey]; !exists {
					byIdem[c.IdempotencyKey] = c
				}
				if c.Type == "sms.send" || c.Type == "mms.send" {
					if rawSmsID, ok := c.Params["smsId"].(string); ok && IsUUID(rawSmsID) {
						cs := CanonicalID(rawSmsID)
						if _, exists := bySmsID[cs]; !exists {
							bySmsID[cs] = c
						}
					}
				}
				if c.Status == "pending" {
					pending = append(pending, c)
				} else {
					done = append(done, c)
				}
			}
			evictedByIdem := make(map[string]EvictedCommandRef, len(s.EvictedCommands))
			for i := range s.EvictedCommands {
				ev := s.EvictedCommands[i]
				if ev.IdempotencyKey != "" {
					evictedByIdem[ev.IdempotencyKey] = ev
				}
			}
			evictedBacklogBySmsID := make(map[string]expiredSmsBacklogEntry, len(s.ExpiredSmsBacklog))
			for i := range s.ExpiredSmsBacklog {
				item := &s.ExpiredSmsBacklog[i]
				if IsUUID(item.SmsID) && item.CommandID != "" {
					cs := CanonicalID(item.SmsID)
					if _, exists := evictedBacklogBySmsID[cs]; !exists {
						evictedBacklogBySmsID[cs] = *item
					}
				}
			}
			dispatchedSmsSet := make(map[string]bool, len(s.DispatchedSmsIDs))
			for _, id := range s.DispatchedSmsIDs {
				if IsUUID(id) {
					dispatchedSmsSet[CanonicalID(id)] = true
				}
			}
			pendingBytes := commandSliceJSONBytes(pending)

			for i := range inputs {
				if !pre[i].valid {
					continue
				}
				in := &inputs[i]
				sc := pre[i].scope
				if !slices.Contains(s.Grants, sc) {
					outcomes[i] = SubmitBatchOutcome{Err: Forbidden(fmt.Sprintf("Device has no %s grant", sc))}
					continue
				}
				if len(s.Capabilities) > 0 && !slices.Contains(s.Capabilities, sc) {
					outcomes[i] = SubmitBatchOutcome{Err: BadRequest(fmt.Sprintf("Device does not provide %s", sc))}
					continue
				}
				if prior, exists := byIdem[in.IdempotencyKey]; exists {
					if prior.Type != in.Type || CanonicalJSON(prior.Params) != CanonicalJSON(in.Params) {
						outcomes[i] = SubmitBatchOutcome{Err: Conflict("Idempotency key has different parameters")}
						continue
					}
					cleanPrior := prior
					cleanPrior.smsExpiredReconciled = false
					outcomes[i] = SubmitBatchOutcome{Record: &cleanPrior}
					replays[i] = true
					continue
				}
				if ev, exists := evictedByIdem[in.IdempotencyKey]; exists {
					if ev.Type != in.Type || ev.ParamsHash != HashApiKey(CanonicalJSON(in.Params)) {
						outcomes[i] = SubmitBatchOutcome{Err: Conflict("Idempotency key has different parameters")}
						continue
					}
					evScope := ev.Scope
					if evScope == "" {
						evScope = sc
					}
					evStatus := ev.Status
					if (evStatus == "" || evStatus == "pending") && ev.ExpiresAt <= nowMs {
						evStatus = "expired"
					}
					synthetic := CommandRecord{
						Version:        1,
						ID:             ev.ID,
						DeviceID:       cid,
						Type:           ev.Type,
						Scope:          evScope,
						Params:         deepCloneJSONMap(in.Params),
						IdempotencyKey: ev.IdempotencyKey,
						CreatedAt:      ev.CreatedAt,
						ExpiresAt:      ev.ExpiresAt,
						Status:         evStatus,
						Error:          clonePtr(ev.Error),
						FinishedAt:     clonePtr(ev.FinishedAt),
					}
					outcomes[i] = SubmitBatchOutcome{Record: &synthetic}
					replays[i] = true
					continue
				}
				if in.Type == "sms.send" || in.Type == "mms.send" {
					if rawSmsID, ok := in.Params["smsId"].(string); ok && IsUUID(rawSmsID) {
						cs := CanonicalID(rawSmsID)
						if priorSms, exists := bySmsID[cs]; exists {
							cleanPrior := priorSms
							cleanPrior.smsExpiredReconciled = false
							outcomes[i] = SubmitBatchOutcome{Record: &cleanPrior}
							replays[i] = true
							continue
						}
						if backlogItem, inBacklog := evictedBacklogBySmsID[cs]; inBacklog {
							ttlMs := int64(120000)
							if in.TTLMs != nil {
								ttlMs = *in.TTLMs
							}
							finAt := backlogItem.ExpiresAt
							if finAt <= 0 {
								finAt = nowMs
							}
							backlogStatus := "expired"
							var backlogErr *string
							if backlogItem.Reason == "COMMAND_FAILED" {
								backlogStatus = "failed"
								backlogErr = truncateEvictedError(&backlogItem.ErrorMessage)
							} else if backlogItem.Reason == "COMMAND_INDETERMINATE" {
								backlogStatus = "indeterminate"
								backlogErr = truncateEvictedError(&backlogItem.ErrorMessage)
							}
							synthetic := CommandRecord{
								Version:        1,
								ID:             CanonicalID(backlogItem.CommandID),
								DeviceID:       cid,
								Type:           in.Type,
								Scope:          sc,
								Params:         deepCloneJSONMap(in.Params),
								IdempotencyKey: in.IdempotencyKey,
								CreatedAt:      nowMs,
								ExpiresAt:      nowMs + ttlMs,
								Status:         backlogStatus,
								Error:          backlogErr,
								FinishedAt:     &finAt,
							}
							outcomes[i] = SubmitBatchOutcome{Record: &synthetic}
							replays[i] = true
							continue
						}
						if dispatchedSmsSet[cs] {
							ttlMs := int64(120000)
							if in.TTLMs != nil {
								ttlMs = *in.TTLMs
							}
							finAt := nowMs
							synthetic := CommandRecord{
								Version:        1,
								ID:             cs,
								DeviceID:       cid,
								Type:           in.Type,
								Scope:          sc,
								Params:         deepCloneJSONMap(in.Params),
								IdempotencyKey: in.IdempotencyKey,
								CreatedAt:      nowMs,
								ExpiresAt:      nowMs + ttlMs,
								Status:         "succeeded",
								FinishedAt:     &finAt,
							}
							outcomes[i] = SubmitBatchOutcome{Record: &synthetic}
							replays[i] = true
							continue
						}
					}
				}
				if len(pending) >= 500 {
					outcomes[i] = SubmitBatchOutcome{Err: TooManyRequests("Device queue is full")}
					continue
				}

				ttlMs := int64(120000)
				if in.TTLMs != nil {
					ttlMs = *in.TTLMs
				}
				expiresAt := nowMs + ttlMs
				status := "pending"
				if expiresAt <= nowMs {
					status = "expired"
				}
				rec := CommandRecord{
					Version:        1,
					ID:             pre[i].id,
					DeviceID:       cid,
					Type:           in.Type,
					Scope:          sc,
					Params:         deepCloneJSONMap(in.Params),
					IdempotencyKey: in.IdempotencyKey,
					CreatedAt:      nowMs,
					ExpiresAt:      expiresAt,
					Status:         status,
				}
				if rec.Status == "pending" {
					itemBytes := rec.jsonByteLen()
					nextPendingBytes := pendingBytes + itemBytes
					if len(pending) > 0 {
						nextPendingBytes += 1
					}
					if nextPendingBytes > MaxPendingBytes {
						outcomes[i] = SubmitBatchOutcome{Err: TooManyRequests("Device queue is full")}
						continue
					}
					pending = append(pending, rec)
					pendingBytes = nextPendingBytes
				} else {
					done = append(done, rec)
				}
				byIdem[rec.IdempotencyKey] = rec
				if rec.Type == "sms.send" || rec.Type == "mms.send" {
					if rawSmsID, ok := rec.Params["smsId"].(string); ok && IsUUID(rawSmsID) {
						cs := CanonicalID(rawSmsID)
						bySmsID[cs] = rec
						newlyDispatched = append(newlyDispatched, cs)
					}
				}
				recCopy := rec
				outcomes[i] = SubmitBatchOutcome{Record: &recCopy}
			}

			s.Commands = append(done, pending...)
			if len(newlyDispatched) > 0 {
				s.DispatchedSmsIDs = appendDispatchedSmsIDs(s.DispatchedSmsIDs, newlyDispatched, dispatchedL1HardCap)
			}
			return nil
		})
		if txErr != nil {
			return txErr
		}

		if cp.OnSubmitted != nil {
			for i := range outcomes {
				if outcomes[i].Record != nil {
					cp.OnSubmitted(ctx, *outcomes[i].Record, replays[i])
				}
			}
		}
		return nil
	}()
	if err != nil {
		return nil, err
	}

	var pendingDeliveries []CommandDelivery
	hasPending := false
	for i := range outcomes {
		rec := outcomes[i].Record
		if rec != nil && rec.Status == "pending" {
			hasPending = true
			if apiKeyHash != "" {
				if signed, sErr := SignCommandRecord(*rec, apiKeyHash); sErr == nil {
					pendingDeliveries = append(pendingDeliveries, signed)
				}
			}
		}
	}
	if hasPending {
		cp.notifyQueued(ctx, cid, pendingDeliveries)
	}
	if needsDispatchedSpill {
		_ = cp.spillDispatchedSmsIDs(context.WithoutCancel(ctx), cid)
	}
	return outcomes, nil
}

// Pending returns signed CommandDelivery frames for all non-expired pending commands of deviceID.
func (cp *ControlPlane) Pending(ctx context.Context, deviceID string) ([]CommandDelivery, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	cid := CanonicalID(deviceID)
	dev, err := cp.RequireEnabled(ctx, cid)
	if err != nil {
		return nil, err
	}
	if dev.ApiKeyHash == nil || *dev.ApiKeyHash == "" {
		return nil, Forbidden("Device has no key")
	}

	var pending []CommandRecord
	if err := cp.view(ctx, cid, func(s *deviceControlState) error {
		for _, c := range s.Commands {
			if c.Status == "pending" {
				pending = append(pending, c)
			}
		}
		return nil
	}); err != nil {
		return nil, err
	}

	deliveries := make([]CommandDelivery, 0, len(pending))
	for _, rec := range pending {
		d, sErr := SignCommandRecord(rec, *dev.ApiKeyHash)
		if sErr != nil {
			return nil, sErr
		}
		deliveries = append(deliveries, d)
	}
	return deliveries, nil
}

// ExpiredSmsCommandRef identifies an expired sms.send or mms.send command
// (pending, expired, or indeterminate) whose corresponding Sms row still needs
// COMMAND_EXPIRED or COMMAND_INDETERMINATE reconciliation.
type ExpiredSmsCommandRef struct {
	CommandID    string
	SmsID        string
	SmsBatchID   string
	ExpiresAt    int64
	ErrorCode    string
	ErrorMessage string
}

// FindUnreconciledExpiredSms performs a pure lock-free read of deviceID's control state
// and returns any expired sms.send/mms.send commands that have not yet been reconciled.
func (cp *ControlPlane) FindUnreconciledExpiredSms(ctx context.Context, deviceID string) ([]ExpiredSmsCommandRef, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	cid := CanonicalID(deviceID)
	nowMs := cp.NowMs()
	var refs []ExpiredSmsCommandRef
	err := cp.Store.Read(ctx, "device:"+cid, func(raw map[string]any) error {
		if len(raw) == 0 {
			return nil
		}
		s, err := loadDeviceControlState(raw)
		if err != nil {
			return err
		}
		seen := make(map[string]bool)
		for i := range s.ExpiredSmsBacklog {
			item := &s.ExpiredSmsBacklog[i]
			if item.CommandID == "" || !IsUUID(item.SmsID) || item.ExpiresAt > nowMs {
				continue
			}
			cmdID := CanonicalID(item.CommandID)
			if seen[cmdID] {
				continue
			}
			seen[cmdID] = true
			errCode := "COMMAND_EXPIRED"
			if item.Reason == "COMMAND_FAILED" {
				errCode = "COMMAND_FAILED"
			} else if item.Reason == "COMMAND_INDETERMINATE" {
				errCode = "COMMAND_INDETERMINATE"
			}
			errMsg := item.ErrorMessage
			if strings.TrimSpace(errMsg) == "" {
				if errCode == "COMMAND_FAILED" {
					errMsg = "Device failed to execute SMS command"
				} else if errCode == "COMMAND_INDETERMINATE" {
					errMsg = "SMS command outcome was indeterminate and no status was reported before expiry"
				} else {
					errMsg = "SMS command expired before device dispatch"
				}
			}
			refs = append(refs, ExpiredSmsCommandRef{
				CommandID:    cmdID,
				SmsID:        CanonicalID(item.SmsID),
				SmsBatchID:   item.SmsBatchID,
				ExpiresAt:    item.ExpiresAt,
				ErrorCode:    errCode,
				ErrorMessage: errMsg,
			})
		}
		for i := range s.Commands {
			c := &s.Commands[i]
			if (c.Type != "sms.send" && c.Type != "mms.send") || c.smsExpiredReconciled {
				continue
			}
			if c.Status == "failed" {
				cmdID := CanonicalID(c.ID)
				if seen[cmdID] {
					continue
				}
				seen[cmdID] = true
				smsID, _ := c.Params["smsId"].(string)
				batchID, _ := c.Params["smsBatchId"].(string)
				failedAt := nowMs
				if c.FinishedAt != nil {
					failedAt = *c.FinishedAt
				}
				errMsg := "Device failed to execute SMS command"
				if c.Error != nil {
					if trimmed := strings.TrimSpace(*c.Error); trimmed != "" {
						errMsg = trimmed
					}
				}
				refs = append(refs, ExpiredSmsCommandRef{
					CommandID:    c.ID,
					SmsID:        smsID,
					SmsBatchID:   batchID,
					ExpiresAt:    failedAt,
					ErrorCode:    "COMMAND_FAILED",
					ErrorMessage: errMsg,
				})
				continue
			}
			if c.ExpiresAt <= nowMs && (c.Status == "pending" || c.Status == "expired" || c.Status == "indeterminate") {
				cmdID := CanonicalID(c.ID)
				if seen[cmdID] {
					continue
				}
				seen[cmdID] = true
				smsID, _ := c.Params["smsId"].(string)
				batchID, _ := c.Params["smsBatchId"].(string)
				errCode := "COMMAND_EXPIRED"
				errMsg := "SMS command expired before device dispatch"
				if c.Status == "indeterminate" {
					errCode = "COMMAND_INDETERMINATE"
					errMsg = "SMS command outcome was indeterminate and no status was reported before expiry"
					if c.Error != nil {
						if trimmed := strings.TrimSpace(*c.Error); trimmed != "" {
							errMsg = trimmed
						}
					}
				}
				refs = append(refs, ExpiredSmsCommandRef{
					CommandID:    c.ID,
					SmsID:        smsID,
					SmsBatchID:   batchID,
					ExpiresAt:    c.ExpiresAt,
					ErrorCode:    errCode,
					ErrorMessage: errMsg,
				})
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return refs, nil
}

// MarkExpiredSmsReconciled marks the given expired or failed sms.send/mms.send commands as reconciled
// (transitioning status from "pending" to "expired" if still "pending", while preserving "failed"
// and "indeterminate") in StateStore.
func (cp *ControlPlane) MarkExpiredSmsReconciled(ctx context.Context, deviceID string, commandIDs []string) error {
	if !IsUUID(deviceID) {
		return BadRequest("Invalid device id")
	}
	if len(commandIDs) == 0 {
		return nil
	}
	idSet := make(map[string]bool, len(commandIDs))
	for _, id := range commandIDs {
		if id != "" {
			idSet[CanonicalID(id)] = true
		}
	}
	if len(idSet) == 0 {
		return nil
	}
	cid := CanonicalID(deviceID)
	nowMs := cp.NowMs()
	needsDispatchedSpill, err := cp.txCheckSpill(ctx, cid, nil, func(s *deviceControlState) error {
		for i := range s.Commands {
			c := &s.Commands[i]
			if !idSet[CanonicalID(c.ID)] {
				continue
			}
			if c.Type != "sms.send" && c.Type != "mms.send" {
				continue
			}
			if c.Status == "failed" {
				c.smsExpiredReconciled = true
				c.cachedBytes = 0
				continue
			}
			if c.ExpiresAt <= nowMs {
				if c.Status == "pending" {
					c.Status = "expired"
				}
				if c.Status == "expired" || c.Status == "indeterminate" {
					c.smsExpiredReconciled = true
					c.cachedBytes = 0
				}
			}
		}
		if len(s.ExpiredSmsBacklog) > 0 {
			kept := make([]expiredSmsBacklogEntry, 0, len(s.ExpiredSmsBacklog))
			var clearedSmsIDs []string
			for _, item := range s.ExpiredSmsBacklog {
				if idSet[CanonicalID(item.CommandID)] {
					if IsUUID(item.SmsID) {
						clearedSmsIDs = append(clearedSmsIDs, CanonicalID(item.SmsID))
					}
					continue
				}
				kept = append(kept, item)
			}
			s.ExpiredSmsBacklog = kept
			if len(clearedSmsIDs) > 0 {
				s.DispatchedSmsIDs = appendDispatchedSmsIDs(s.DispatchedSmsIDs, clearedSmsIDs, dispatchedL1HardCap)
			}
		}
		return nil
	})
	if err != nil {
		return err
	}
	if needsDispatchedSpill {
		_ = cp.spillDispatchedSmsIDs(context.WithoutCancel(ctx), cid)
	}
	return nil
}

func collectKnownSmsIDsFromState(s *deviceControlState, known map[string]bool) {
	if s == nil {
		return
	}
	for i := range s.Commands {
		c := &s.Commands[i]
		if c.Type != "sms.send" && c.Type != "mms.send" {
			continue
		}
		if smsID, ok := c.Params["smsId"].(string); ok && IsUUID(smsID) {
			known[CanonicalID(smsID)] = true
		}
	}
	for i := range s.ExpiredSmsBacklog {
		if IsUUID(s.ExpiredSmsBacklog[i].SmsID) {
			known[CanonicalID(s.ExpiredSmsBacklog[i].SmsID)] = true
		}
	}
	for i := range s.EvictedCommands {
		ev := &s.EvictedCommands[i]
		if (ev.Type == "sms.send" || ev.Type == "mms.send") && strings.HasPrefix(ev.IdempotencyKey, "sms:") {
			rawSmsID := strings.TrimPrefix(ev.IdempotencyKey, "sms:")
			if IsUUID(rawSmsID) {
				known[CanonicalID(rawSmsID)] = true
			}
		}
	}
	for _, id := range s.DispatchedSmsIDs {
		if IsUUID(id) {
			known[CanonicalID(id)] = true
		}
	}
}

func collectKnownSmsIDsFromRawState(raw map[string]any, known map[string]bool) error {
	if len(raw) == 0 {
		return nil
	}
	s, err := loadDeviceControlState(raw)
	if err != nil {
		return err
	}
	collectKnownSmsIDsFromState(s, known)
	return nil
}

// FilterOrphanSmsIDs reads device:<canonical(deviceID)> (plus sms_dispatched:<deviceId>:<page>
// spillover pages on slow path) and returns candidate SMS IDs (canonicalized) that are NOT present
// in commands (params["smsId"] for sms.send/mms.send), expiredSmsBacklog, evictedCommands,
// L1 dispatchedSmsIds, or dispatchedSmsPages. Any preliminary orphans found via unlocked Read
// are re-verified inside StateStore.Transact (rolling back without persisting) so overlapping
// gateways block behind any in-flight Submit / SubmitBatch transaction.
func (cp *ControlPlane) FilterOrphanSmsIDs(ctx context.Context, deviceID string, candidateSmsIDs []string) ([]string, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	if len(candidateSmsIDs) == 0 {
		return []string{}, nil
	}
	cid := CanonicalID(deviceID)
	var known map[string]bool
	err := cp.Store.Read(ctx, "device:"+cid, func(raw map[string]any) error {
		known = make(map[string]bool)
		return collectKnownSmsIDsFromRawState(raw, known)
	})
	if err != nil {
		return nil, err
	}

	prelimOrphans := make([]string, 0)
	seen := make(map[string]bool, len(candidateSmsIDs))
	for _, rawID := range candidateSmsIDs {
		if !IsUUID(rawID) {
			continue
		}
		cs := CanonicalID(rawID)
		if !known[cs] && !seen[cs] {
			seen[cs] = true
			prelimOrphans = append(prelimOrphans, cs)
		}
	}
	if len(prelimOrphans) == 0 {
		return []string{}, nil
	}

	nowMs := cp.NowMs()
	var lockedKnown map[string]bool
	var pages []dispatchedSmsPageRef
	txErr := cp.Store.Transact(ctx, "device:"+cid, func(raw map[string]any) error {
		lockedKnown = make(map[string]bool)
		pages = nil
		if len(raw) == 0 {
			return errReadOnlyRollback
		}
		s, lErr := loadDeviceControlState(raw)
		if lErr != nil {
			return lErr
		}
		collectKnownSmsIDsFromState(s, lockedKnown)
		pages = activeDispatchedSmsPagesDesc(s.DispatchedSmsPages, nowMs)
		return errReadOnlyRollback
	})
	if txErr != nil && !errors.Is(txErr, errReadOnlyRollback) {
		return nil, txErr
	}

	unknownSet := make(map[string]bool, len(prelimOrphans))
	for _, cs := range prelimOrphans {
		if !lockedKnown[cs] {
			unknownSet[cs] = true
		}
	}
	if len(unknownSet) == 0 {
		return []string{}, nil
	}

	for _, p := range pages {
		if len(unknownSet) == 0 {
			break
		}
		pageKey := fmt.Sprintf("sms_dispatched:%s:%d", cid, p.Page)
		if pErr := cp.Store.Read(ctx, pageKey, func(pageRaw map[string]any) error {
			for _, id := range parseDispatchedPageIDs(pageRaw) {
				delete(unknownSet, id)
			}
			return nil
		}); pErr != nil {
			return nil, pErr
		}
	}

	orphans := make([]string, 0, len(unknownSet))
	for _, cs := range prelimOrphans {
		if unknownSet[cs] {
			orphans = append(orphans, cs)
		}
	}
	return orphans, nil
}

// Command looks up a single CommandRecord by deviceID and commandID (404 if unknown).
func (cp *ControlPlane) Command(ctx context.Context, deviceID, commandID string) (*CommandRecord, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	cid := CanonicalID(deviceID)
	targetID := CanonicalID(commandID)
	var found *CommandRecord
	err := cp.view(ctx, cid, func(s *deviceControlState) error {
		for i := range s.Commands {
			if s.Commands[i].ID == targetID {
				cpRec := s.Commands[i]
				found = &cpRec
				return nil
			}
		}
		return NotFound("Command not found")
	})
	if err != nil {
		return nil, err
	}
	return found, nil
}

// Complete records the execution result of a pending command (idempotent on already-settled commands).
func (cp *ControlPlane) Complete(ctx context.Context, deviceID string, input ResultInput) (*CommandRecord, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	if input.rawSurrogate || input.rawUnknownKey != "" || input.rawInvalidError {
		return nil, BadRequest("Invalid command result")
	}
	if input.Status != "succeeded" && input.Status != "failed" && input.Status != "indeterminate" {
		return nil, BadRequest("Invalid command result")
	}
	if !IsUUID(input.CommandID) {
		return nil, BadRequest("Invalid command result")
	}
	if hasInvalidTextValue(input.Result) {
		return nil, BadRequest("Invalid command result")
	}
	if input.Error != nil && !isValidTextString(*input.Error) {
		return nil, BadRequest("Invalid command result")
	}

	wireObj := map[string]any{
		"commandId": input.CommandID,
		"status":    input.Status,
	}
	if input.HasResult || input.Result != nil {
		wireObj["result"] = input.Result
	}
	if input.Error != nil {
		wireObj["error"] = *input.Error
	}
	if utf8JSONBytes(wireObj) > MaxResultBytes {
		return nil, BadRequest("Result too large")
	}

	cid := CanonicalID(deviceID)
	cmdID := CanonicalID(input.CommandID)
	nowMs := cp.Now()
	var out CommandRecord
	var preserve txPreserve
	transitioned := false
	needsDispatchedSpill, err := cp.txCheckSpill(ctx, cid, &preserve, func(s *deviceControlState) error {
		preserve.commandID = ""
		expireStaleCommands(s, nowMs)
		for i := range s.Commands {
			c := &s.Commands[i]
			if c.ID != cmdID {
				continue
			}
			if c.Status != "pending" {
				out = *c
				return nil
			}
			c.Status = input.Status
			c.FinishedAt = &nowMs
			c.cachedBytes = 0
			if input.HasResult || input.Result != nil {
				c.HasResult = true
				c.Result = input.Result
			}
			if input.Error != nil {
				errStr := *input.Error
				if utf8.RuneCountInString(errStr) > 1000 {
					runes := []rune(errStr)
					errStr = string(runes[:1000])
				}
				c.Error = &errStr
			}
			preserve.commandID = cmdID
			transitioned = true
			out = *c
			return nil
		}
		return NotFound("Command not found")
	})
	if err != nil {
		return nil, err
	}
	if out.IdempotencyKey != "" && out.Status != "pending" {
		idemKey := fmt.Sprintf("idempotency:%s:%s", cid, HashApiKey(out.IdempotencyKey))
		hasIdemRecord := false
		_ = cp.Store.Read(ctx, idemKey, func(raw map[string]any) error {
			hasIdemRecord = len(raw) > 0 && raw["command"] != nil
			return nil
		})
		if hasIdemRecord {
			shortErr := truncateEvictedError(out.Error)
			_ = cp.Store.Transact(ctx, idemKey, func(s map[string]any) error {
				if s["command"] == nil {
					return nil
				}
				s["status"] = out.Status
				if out.FinishedAt != nil {
					s["finishedAt"] = json.Number(strconv.FormatInt(*out.FinishedAt, 10))
				}
				if shortErr != nil {
					s["error"] = *shortErr
				}
				return nil
			})
		}
	}
	if cp.OnCompleted != nil &&
		(out.Type == "sms.send" || out.Type == "mms.send") &&
		out.Status == "failed" &&
		(transitioned || !out.smsExpiredReconciled) {
		cbCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 30*time.Second)
		cbErr := cp.OnCompleted(cbCtx, cid, out)
		cancel()
		if cbErr != nil {
			if needsDispatchedSpill {
				_ = cp.spillDispatchedSmsIDs(context.WithoutCancel(ctx), cid)
			}
			return nil, cbErr
		}
	}
	if needsDispatchedSpill {
		_ = cp.spillDispatchedSmsIDs(context.WithoutCancel(ctx), cid)
	}
	return &out, nil
}

// Presence records advertised capabilities, provider health (<= 16 KiB), and lastSeenAt.
func (cp *ControlPlane) Presence(ctx context.Context, deviceID string, capabilities *[]Scope, health map[string]any) error {
	if !IsUUID(deviceID) {
		return BadRequest("Invalid device id")
	}
	var validatedCaps []Scope
	if capabilities != nil {
		var err error
		validatedCaps, err = ValidateScopes(*capabilities)
		if err != nil {
			return err
		}
	}
	if health == nil {
		return BadRequest("Expected object")
	}
	if hasInvalidTextValue(health) {
		return BadRequest("Health contains invalid characters")
	}
	if utf8JSONBytes(health) > MaxHealthBytes {
		return BadRequest("Health too large")
	}
	nowMs := cp.Now()
	return cp.tx(ctx, CanonicalID(deviceID), nil, func(s *deviceControlState) error {
		if capabilities != nil {
			s.Capabilities = validatedCaps
		}
		s.Health = cloneMap(health)
		s.LastSeenAt = &nowMs
		return nil
	})
}

// Capabilities returns the read-only capabilities view for deviceID.
func (cp *ControlPlane) Capabilities(ctx context.Context, deviceID string) (Capabilities, error) {
	var out Capabilities
	err := cp.view(ctx, deviceID, func(s *deviceControlState) error {
		out = Capabilities{
			Grants:       slices.Clone(s.Grants),
			Capabilities: slices.Clone(s.Capabilities),
			Health:       cloneMap(s.Health),
			LastSeenAt:   clonePtr(s.LastSeenAt),
		}
		return nil
	})
	return out, err
}

// Grant updates the device's capability grants and triggers OnGrantsChanged.
func (cp *ControlPlane) Grant(ctx context.Context, deviceID string, scopes []Scope) ([]Scope, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	cid := CanonicalID(deviceID)
	grants, err := ValidateScopes(scopes)
	if err != nil {
		return nil, err
	}
	if _, err := cp.RequireEnabled(ctx, cid); err != nil {
		return nil, err
	}
	if err := cp.tx(ctx, cid, nil, func(s *deviceControlState) error {
		s.Grants = slices.Clone(grants)
		return nil
	}); err != nil {
		return nil, err
	}
	if cp.OnGrantsChanged != nil {
		cp.OnGrantsChanged(cid, slices.Clone(grants))
	}
	return grants, nil
}

// Event validates, deduplicates by case-insensitive UUID id, stores a DeviceEvent in the
// 500-event ring buffer, and invokes OnEvent only when newly created.
func (cp *ControlPlane) Event(ctx context.Context, deviceID string, event EventInput) (*DeviceEvent, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	if event.rawSurrogate || event.rawUnknownKey != "" {
		return nil, BadRequest("Invalid event")
	}
	if event.Data == nil || !IsUUID(event.ID) || !allEventTypes[event.Type] {
		return nil, BadRequest("Invalid event")
	}
	if hasInvalidTextValue(event.Data) {
		return nil, BadRequest("Invalid event")
	}
	cid := CanonicalID(deviceID)
	eventID := CanonicalID(event.ID)
	if utf8JSONBytes(map[string]any{
		"id":   eventID,
		"type": event.Type,
		"data": event.Data,
	}) > MaxEventBytes {
		return nil, BadRequest("Event too large")
	}

	d := event.Data
	switch event.Type {
	case "voice.call":
		callID, ok := d["callId"].(string)
		state, _ := d["state"].(string)
		mode, _ := d["mode"].(string)
		validState := state == "ringing" || state == "dialing" || state == "active" || state == "ended" || state == "failed"
		validMode := mode == "sip" || mode == "raw"
		if !ok || !isNonBlankCleanString(callID, 128) || len(callID) > 128 || !validState || !validMode {
			return nil, BadRequest("Invalid call event")
		}

	case "voice.health":
		// Free-form object validated by size cap and object check above.

	case "notifications.posted":
		if !isNonBlankCleanString(d["key"], 512) || !isPackageName(d["packageName"]) || !isNonNegInt(d["postTime"]) {
			return nil, BadRequest("Invalid notification event")
		}

	case "notifications.removed":
		if !isNonBlankCleanString(d["key"], 512) || !isPackageName(d["packageName"]) || !isNonNegInt(d["removedAt"]) {
			return nil, BadRequest("Invalid notification event")
		}
		if rRaw, hasReason := d["reason"]; hasReason {
			rs, ok := rRaw.(string)
			if !ok || !notificationRemovedReasons[rs] {
				return nil, BadRequest("Invalid notification event")
			}
		}

	case "signals.status":
		reason, _ := d["reason"].(string)
		_, batOk := d["battery"].(map[string]any)
		_, netOk := d["network"].(map[string]any)
		_, simsOk := asAnySlice(d["sims"])
		if !isNonNegInt(d["collectedAt"]) || !signalStatusReasons[reason] || !batOk || d["battery"] == nil || !netOk || d["network"] == nil || !simsOk {
			return nil, BadRequest("Invalid signal event")
		}

	case "screen.session":
		if err := checkAllowedKeys(d, []string{"sessionId", "state", "codec", "width", "height", "control", "reason"}, event.Type); err != nil {
			return nil, err
		}
		sid, sidOk := d["sessionId"].(string)
		st, stOk := d["state"].(string)
		if !sidOk || !ScreenSessionIDRe.MatchString(sid) || !stOk || !screenSessionStates[st] {
			return nil, BadRequest("Invalid screen session event")
		}
		if v, exists := d["codec"]; exists {
			cs, ok := v.(string)
			if !ok || !screenCodecs[cs] {
				return nil, BadRequest("Invalid screen session event")
			}
		}
		if v, exists := d["width"]; exists && !isIntInRange(v, 1, 8192) {
			return nil, BadRequest("Invalid screen session event")
		}
		if v, exists := d["height"]; exists && !isIntInRange(v, 1, 8192) {
			return nil, BadRequest("Invalid screen session event")
		}
		if v, exists := d["control"]; exists {
			if _, ok := v.(bool); !ok {
				return nil, BadRequest("Invalid screen session event")
			}
		}
		if v, exists := d["reason"]; exists && !isCleanString(v, 1, 512) {
			return nil, BadRequest("Invalid screen session event")
		}
	}

	if err := ctx.Err(); err != nil {
		return nil, err
	}
	workCtx, cancelWork := context.WithTimeout(context.WithoutCancel(ctx), 15*time.Second)
	defer cancelWork()

	scope, _ := ScopeOf(event.Type)
	nowMs := cp.Now()
	var item DeviceEvent
	created := false
	webhooksEnqueued := false
	attemptedInTx := false
	preserve := &txPreserve{eventID: eventID}

	mutateEvent := func(s *deviceControlState) error {
		created = false
		webhooksEnqueued = false
		if !slices.Contains(s.Grants, scope) {
			return Forbidden(fmt.Sprintf("Device has no %s grant", scope))
		}
		for _, prior := range s.Events {
			if CanonicalID(prior.ID) == eventID {
				item = prior.publicEvent()
				created = false
				webhooksEnqueued = prior.WebhooksEnqueued
				return nil
			}
		}
		s.Sequence++
		next := storedDeviceEvent{
			ID:        eventID,
			Sequence:  s.Sequence,
			Type:      event.Type,
			Data:      cloneMap(event.Data),
			CreatedAt: nowMs,
		}
		s.Events = append(s.Events, next)
		if len(s.Events) > 500 {
			s.Events = s.Events[len(s.Events)-500:]
		}
		item = next.publicEvent()
		created = true
		return nil
	}

	needsDispatchedSpill := false
	var prunedPages []int
	var err error
	if txWhStore, ok := cp.Store.(DeviceEventWebhookStateStore); ok && cp.Webhooks != nil {
		key := "device:" + cid
		err = txWhStore.TransactWithDeviceEventWebhook(workCtx, key, cp.Webhooks, func(raw map[string]any) (*DeviceEventWebhookTxRequest, error) {
			attemptedInTx = false
			needsDispatchedSpill = false
			prunedPages = nil
			s, mErr := cp.applyDeviceStateMutation(raw, preserve, len(`,"webhooksEnqueued":true`), mutateEvent)
			if mErr != nil {
				return nil, mErr
			}
			needsDispatchedSpill = len(s.DispatchedSmsIDs) >= dispatchedL1SpillThreshold
			prunedPages = s.prunedDispatchedPages
			if webhooksEnqueued {
				return nil, nil
			}
			return &DeviceEventWebhookTxRequest{
				DeviceID: cid,
				Event:    item,
				MarkAttempted: func() {
					attemptedInTx = true
				},
				MarkEnqueued: func() error {
					for i := range s.Events {
						if CanonicalID(s.Events[i].ID) == eventID {
							s.Events[i].WebhooksEnqueued = true
						}
					}
					webhooksEnqueued = true
					return storeDeviceControlState(raw, s)
				},
			}, nil
		})
		if err == nil && len(prunedPages) > 0 {
			cp.clearDispatchedSmsPages(workCtx, cid, prunedPages)
		}
	} else {
		needsDispatchedSpill, err = cp.txCheckSpill(workCtx, cid, preserve, mutateEvent)
	}
	if err != nil {
		return nil, err
	}

	if !webhooksEnqueued && !attemptedInTx && cp.Webhooks != nil {
		func() {
			unlockWh := cp.eventWebhookLocks.lock(cid)
			defer unlockWh()
			if enqErr := EnqueueDeviceEventWebhookIdempotent(workCtx, cp.Webhooks, cid, item, true); enqErr == nil {
				webhooksEnqueued = true
				_ = cp.MarkEventWebhooksEnqueued(workCtx, cid, item.ID)
			}
		}()
	}

	if created && cp.OnEvent != nil {
		_ = cp.OnEvent(workCtx, cid, item)
	}
	if needsDispatchedSpill {
		_ = cp.spillDispatchedSmsIDs(context.WithoutCancel(ctx), cid)
	}
	return &item, nil
}

// MarkEventWebhooksEnqueued marks a retained device event as having completed webhook fan-out.
func (cp *ControlPlane) MarkEventWebhooksEnqueued(ctx context.Context, deviceID, eventID string) error {
	if !IsUUID(deviceID) || !IsUUID(eventID) {
		return nil
	}
	cid := CanonicalID(deviceID)
	eid := CanonicalID(eventID)
	return cp.tx(ctx, cid, &txPreserve{eventID: eid}, func(s *deviceControlState) error {
		for i := range s.Events {
			if CanonicalID(s.Events[i].ID) == eid {
				s.Events[i].WebhooksEnqueued = true
			}
		}
		return nil
	})
}

// Events returns retained events with Sequence > after, optionally filtered by exact eventType.
// If eventType is non-nil and not one of the 6 valid event types, returns 400 Bad Request.
func (cp *ControlPlane) Events(ctx context.Context, deviceID string, after int64, eventType *string) ([]DeviceEvent, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	if after < 0 {
		return nil, BadRequest("Invalid event cursor")
	}
	if eventType != nil && !allEventTypes[*eventType] {
		return nil, BadRequest("Invalid event type")
	}
	out := []DeviceEvent{}
	err := cp.view(ctx, CanonicalID(deviceID), func(s *deviceControlState) error {
		for _, e := range s.Events {
			if e.Sequence > after && (eventType == nil || e.Type == *eventType) {
				out = append(out, e.publicEvent())
			}
		}
		return nil
	})
	return out, err
}

// Enrollment creates a one-use 15-minute enrollment token granting scopes.
func (cp *ControlPlane) Enrollment(
	ctx context.Context,
	scopes []Scope,
	metadata map[string]any,
	customToken ...string,
) (EnrollmentResult, error) {
	grants, err := ValidateScopes(scopes)
	if err != nil {
		return EnrollmentResult{}, err
	}
	if metadata != nil && hasInvalidTextValue(metadata) {
		return EnrollmentResult{}, BadRequest("Invalid enrollment metadata")
	}
	var token string
	if len(customToken) > 0 && customToken[0] != "" {
		token = customToken[0]
	} else {
		var raw [32]byte
		if _, rErr := rand.Read(raw[:]); rErr != nil {
			return EnrollmentResult{}, rErr
		}
		token = base64.RawURLEncoding.EncodeToString(raw[:])
	}
	if !EnrollmentTokenRe.MatchString(token) {
		return EnrollmentResult{}, errors.New("An enrollment token is at least 32 bytes in base64url")
	}

	expiresAt := cp.Now() + 900000
	key := "enrollment:" + HashApiKey(token)
	err = cp.Store.Transact(ctx, key, func(s map[string]any) error {
		s["scopes"] = grants
		s["expiresAt"] = expiresAt
		s["used"] = false
		if metadata != nil {
			s["metadata"] = cloneMap(metadata)
		} else {
			s["metadata"] = nil
		}
		return nil
	})
	if err != nil {
		return EnrollmentResult{}, err
	}
	return EnrollmentResult{
		Token:     token,
		ExpiresAt: expiresAt,
	}, nil
}

// ConsumeEnrollment atomically marks a one-use enrollment token as used and returns its scopes and metadata.
func (cp *ControlPlane) ConsumeEnrollment(ctx context.Context, token string) (ConsumedEnrollment, error) {
	if token == "" || len(token) > 256 {
		return ConsumedEnrollment{}, Forbidden("Enrollment token is required")
	}
	nowMs := cp.Now()
	key := "enrollment:" + HashApiKey(token)
	return TransactState(ctx, cp.Store, key, func(s map[string]any) (ConsumedEnrollment, error) {
		exp, ok := asSafeInt(s["expiresAt"])
		used, _ := s["used"].(bool)
		if !ok || exp <= nowMs || used {
			return ConsumedEnrollment{}, Forbidden("Enrollment token is invalid, used or expired")
		}
		scopes, err := ParseScopesAny(s["scopes"])
		if err != nil {
			return ConsumedEnrollment{}, Forbidden("Enrollment token is invalid, used or expired")
		}
		s["used"] = true
		var meta map[string]any
		if m, ok := s["metadata"].(map[string]any); ok && m != nil {
			meta = cloneMap(m)
		}
		return ConsumedEnrollment{
			Scopes:   scopes,
			Metadata: meta,
		}, nil
	})
}

// Register creates a device row and initializes its granted capability scopes in StateStore.
func (cp *ControlPlane) Register(
	ctx context.Context,
	input RegisterDeviceInput,
	grants []Scope,
	customApiKey ...string,
) (*RegisteredDevice, error) {
	granted, err := ValidateScopes(grants)
	if err != nil {
		return nil, err
	}
	reg, err := RegisterDevice(ctx, cp.Devices, input, customApiKey...)
	if err != nil {
		return nil, err
	}
	key := "device:" + CanonicalID(reg.Device.ID)
	if err := cp.Store.Transact(ctx, key, func(s map[string]any) error {
		s["grants"] = granted
		return nil
	}); err != nil {
		return nil, err
	}
	return reg, nil
}

// SetupLinkInput configures SetupLink generation (spec/core/transport.md#setup-link).
// Provide either Token (enrollment setup link) or Device + Key (existing device setup link).
type SetupLinkInput struct {
	URL    string
	Token  string
	Device string
	Key    string
}

func encodeRFC3986Component(s string) string {
	var buf strings.Builder
	buf.Grow(len(s))
	const hexUpper = "0123456789ABCDEF"
	for i := 0; i < len(s); i++ {
		c := s[i]
		if (c >= 'A' && c <= 'Z') ||
			(c >= 'a' && c <= 'z') ||
			(c >= '0' && c <= '9') ||
			c == '-' || c == '.' || c == '_' || c == '~' {
			buf.WriteByte(c)
		} else {
			buf.WriteByte('%')
			buf.WriteByte(hexUpper[c>>4])
			buf.WriteByte(hexUpper[c&0x0f])
		}
	}
	return buf.String()
}

// SetupLink builds an RFC 3986 percent-encoded simp://setup?... URI (encoding spaces as %20, never +).
func SetupLink(input SetupLinkInput) string {
	var parts []string
	if input.URL != "" {
		parts = append(parts, "url="+encodeRFC3986Component(input.URL))
	}
	if input.Token != "" {
		parts = append(parts, "token="+encodeRFC3986Component(input.Token))
	} else {
		parts = append(parts, "device="+encodeRFC3986Component(input.Device))
		parts = append(parts, "key="+encodeRFC3986Component(input.Key))
	}
	return "simp://setup?" + strings.Join(parts, "&")
}

var errReadOnlyRollback = errors.New("read-only control state verification rollback")

// RecoverCommittedSmsCommands performs a locked read-back of device:<id> via StateStore.Transact
// (rolling back without persisting or sending COMMIT) so any in-flight transaction finishes first,
// returning canonicalSmsID -> commandID for any smsIDs present in commands, expiredSmsBacklog, or
// dispatchedSmsIds, and triggering wake/socket delivery when pending commands were recovered.
func (cp *ControlPlane) RecoverCommittedSmsCommands(ctx context.Context, deviceID string, smsIDs []string) (map[string]string, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	cid := CanonicalID(deviceID)
	wanted := make(map[string]bool, len(smsIDs))
	for _, rawID := range smsIDs {
		if IsUUID(rawID) {
			wanted[CanonicalID(rawID)] = true
		}
	}
	if len(wanted) == 0 {
		return map[string]string{}, nil
	}

	recCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 20*time.Second)
	defer cancel()

	var committed map[string]string
	var hasPending bool

	attempt := func() error {
		committed = make(map[string]string, len(wanted))
		hasPending = false
		var pages []dispatchedSmsPageRef
		nowMs := cp.NowMs()
		err := cp.Store.Transact(recCtx, "device:"+cid, func(raw map[string]any) error {
			pages = nil
			if len(raw) == 0 {
				return errReadOnlyRollback
			}
			s, lErr := loadDeviceControlState(raw)
			if lErr != nil {
				return lErr
			}
			for i := range s.Commands {
				c := &s.Commands[i]
				if c.Type != "sms.send" && c.Type != "mms.send" {
					continue
				}
				rawSmsID, ok := c.Params["smsId"].(string)
				if !ok || !IsUUID(rawSmsID) {
					continue
				}
				cs := CanonicalID(rawSmsID)
				if !wanted[cs] {
					continue
				}
				committed[cs] = CanonicalID(c.ID)
				if c.Status == "pending" && c.ExpiresAt > nowMs {
					hasPending = true
				}
			}
			for i := range s.ExpiredSmsBacklog {
				item := &s.ExpiredSmsBacklog[i]
				if !IsUUID(item.SmsID) {
					continue
				}
				cs := CanonicalID(item.SmsID)
				if wanted[cs] {
					if _, exists := committed[cs]; !exists {
						cmdID := item.CommandID
						if IsUUID(cmdID) {
							cmdID = CanonicalID(cmdID)
						}
						committed[cs] = cmdID
					}
				}
			}
			for i := range s.EvictedCommands {
				ev := &s.EvictedCommands[i]
				if (ev.Type == "sms.send" || ev.Type == "mms.send") && strings.HasPrefix(ev.IdempotencyKey, "sms:") {
					rawSmsID := strings.TrimPrefix(ev.IdempotencyKey, "sms:")
					if IsUUID(rawSmsID) {
						cs := CanonicalID(rawSmsID)
						if wanted[cs] {
							if _, exists := committed[cs]; !exists {
								committed[cs] = CanonicalID(ev.ID)
							}
						}
					}
				}
			}
			for _, id := range s.DispatchedSmsIDs {
				if !IsUUID(id) {
					continue
				}
				cs := CanonicalID(id)
				if wanted[cs] {
					if _, exists := committed[cs]; !exists {
						committed[cs] = cs
					}
				}
			}
			pages = activeDispatchedSmsPagesDesc(s.DispatchedSmsPages, nowMs)
			return errReadOnlyRollback
		})
		if err != nil && !errors.Is(err, errReadOnlyRollback) {
			return err
		}
		if len(pages) > 0 && len(committed) < len(wanted) {
			missing := make(map[string]bool, len(wanted)-len(committed))
			for cs := range wanted {
				if _, ok := committed[cs]; !ok {
					missing[cs] = true
				}
			}
			for _, p := range pages {
				if len(missing) == 0 {
					break
				}
				pageKey := fmt.Sprintf("sms_dispatched:%s:%d", cid, p.Page)
				if rErr := cp.Store.Read(recCtx, pageKey, func(pageRaw map[string]any) error {
					for _, id := range parseDispatchedPageIDs(pageRaw) {
						if missing[id] {
							committed[id] = id
							delete(missing, id)
						}
					}
					return nil
				}); rErr != nil {
					return rErr
				}
			}
		}
		return nil
	}

	if err := attempt(); err != nil {
		time.Sleep(25 * time.Millisecond)
		if err2 := attempt(); err2 != nil {
			return nil, err2
		}
	}

	if len(committed) > 0 && hasPending {
		cp.notifyQueued(recCtx, cid, nil)
	}
	return committed, nil
}

type commandSmsTransport struct {
	control *ControlPlane
}

func (t *commandSmsTransport) SupportsMMS() bool {
	return true
}

func (t *commandSmsTransport) SendEach(ctx context.Context, messages []FcmMessage, deviceID string) (FcmSendResponse, error) {
	if deviceID == "" {
		return FcmSendResponse{}, errors.New("SMS delivery requires a target device")
	}
	resps := make([]FcmResponseItem, len(messages))
	validInputs := make([]CommandInput, 0, len(messages))
	validIndices := make([]int, 0, len(messages))
	batchSmsIDs := make([]string, 0, len(messages))
	ttl := int64(86400000)

	for i, msg := range messages {
		rawData := ""
		if msg.Data != nil {
			rawData = msg.Data["smsData"]
		}
		var params map[string]any
		dec := json.NewDecoder(strings.NewReader(rawData))
		dec.UseNumber()
		if err := dec.Decode(&params); err != nil {
			resps[i] = FcmResponseItem{
				Success: false,
				Error:   &FcmErrorInfo{Message: err.Error()},
			}
			continue
		}
		delete(params, "smsBody")
		delete(params, "receivers")
		cmdType := "sms.send"
		if atts, ok := asAnySlice(params["attachments"]); ok && len(atts) > 0 {
			cmdType = "mms.send"
		}
		smsID, _ := params["smsId"].(string)
		validInputs = append(validInputs, CommandInput{
			Type:           cmdType,
			Params:         params,
			IdempotencyKey: "sms:" + smsID,
			TTLMs:          &ttl,
		})
		validIndices = append(validIndices, i)
		batchSmsIDs = append(batchSmsIDs, smsID)
	}

	successCount := 0
	applyOutcomesForIndices := func(outcomes []SubmitBatchOutcome, indices []int) {
		for k, idx := range indices {
			out := outcomes[k]
			if out.Err != nil || out.Record == nil {
				errMsg := "Dispatch failed"
				if out.Err != nil {
					errMsg = out.Err.Error()
				}
				resps[idx] = FcmResponseItem{
					Success: false,
					Error:   &FcmErrorInfo{Message: errMsg},
				}
				continue
			}
			successCount++
			resps[idx] = FcmResponseItem{
				Success:   true,
				MessageID: out.Record.ID,
			}
		}
	}
	applyCommittedForIndices := func(committed map[string]string, indices []int, smsIDs []string) {
		for k, idx := range indices {
			smsID := smsIDs[k]
			if IsUUID(smsID) {
				if cmdID, ok := committed[CanonicalID(smsID)]; ok {
					successCount++
					resps[idx] = FcmResponseItem{
						Success:   true,
						MessageID: cmdID,
					}
					continue
				}
			}
			resps[idx] = FcmResponseItem{
				Success: false,
				Error:   &FcmErrorInfo{Message: "Command rejected during batch commit"},
			}
		}
	}

	if len(validInputs) > 0 {
		outcomes, err := t.control.SubmitBatch(ctx, deviceID, validInputs)
		if err == nil {
			applyOutcomesForIndices(outcomes, validIndices)
		} else {
			var httpErr *HttpError
			if errors.As(err, &httpErr) {
				return FcmSendResponse{}, err
			}
			committed, recErr := t.control.RecoverCommittedSmsCommands(ctx, deviceID, batchSmsIDs)
			if recErr != nil {
				return FcmSendResponse{}, &IndeterminateDispatchError{Cause: err}
			}
			if len(committed) > 0 {
				applyCommittedForIndices(committed, validIndices, batchSmsIDs)
			} else {
				retryInputs := validInputs
				retryIndices := validIndices
				retrySmsIDs := batchSmsIDs

				if hooks, ok := ctx.Value(smsDispatchRetryHooksKey{}).(*smsDispatchRetryHooks); ok && hooks != nil && hooks.prepareRetry != nil {
					stillPending, prepErr := hooks.prepareRetry(ctx, batchSmsIDs)
					if prepErr != nil {
						return FcmSendResponse{}, &IndeterminateDispatchError{Cause: err}
					}
					retryInputs = make([]CommandInput, 0, len(validInputs))
					retryIndices = make([]int, 0, len(validIndices))
					retrySmsIDs = make([]string, 0, len(batchSmsIDs))
					for k, idx := range validIndices {
						smsID := batchSmsIDs[k]
						if IsUUID(smsID) && stillPending[CanonicalID(smsID)] {
							retryInputs = append(retryInputs, validInputs[k])
							retryIndices = append(retryIndices, idx)
							retrySmsIDs = append(retrySmsIDs, smsID)
						} else {
							resps[idx] = FcmResponseItem{
								Success: false,
								Error: &FcmErrorInfo{
									Code:    "DISPATCH_INTERRUPTED",
									Message: "SMS dispatch was interrupted before command queueing completed",
								},
							}
						}
					}
					if len(retryInputs) == 0 {
						return FcmSendResponse{}, &storageDispatchError{cause: err}
					}
				}

				outcomes2, err2 := t.control.SubmitBatch(ctx, deviceID, retryInputs)
				if err2 == nil {
					applyOutcomesForIndices(outcomes2, retryIndices)
				} else if errors.As(err2, &httpErr) {
					return FcmSendResponse{}, err2
				} else {
					committed2, recErr2 := t.control.RecoverCommittedSmsCommands(ctx, deviceID, retrySmsIDs)
					if recErr2 != nil {
						return FcmSendResponse{}, &IndeterminateDispatchError{Cause: err2}
					}
					if len(committed2) > 0 {
						applyCommittedForIndices(committed2, retryIndices, retrySmsIDs)
					} else {
						return FcmSendResponse{}, &storageDispatchError{cause: err2}
					}
				}
			}
		}
	}

	return FcmSendResponse{
		SuccessCount: successCount,
		FailureCount: len(messages) - successCount,
		Responses:    resps,
	}, nil
}

// NewCommandTransport adapts ControlPlane into an SmsTransport that queues durable sms.send and mms.send commands.
func NewCommandTransport(control *ControlPlane) SmsTransport {
	return &commandSmsTransport{control: control}
}
