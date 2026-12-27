package simp

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"regexp"
	"strings"
	"unicode"
)

// MaxSimNumber is the highest 1-based SIM slot index (spec/schemas/send-sms-input.json).
const MaxSimNumber = 8

var apiKeyRe = regexp.MustCompile(`^sk_[A-Za-z0-9_-]{32}$`)

// NewUUID generates a lowercase RFC 4122 UUIDv4 using crypto/rand.
func NewUUID() string {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		panic("simp: crypto/rand failed: " + err.Error())
	}
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	return fmt.Sprintf("%08x-%04x-%04x-%04x-%012x",
		b[0:4], b[4:6], b[6:8], b[8:10], b[10:16])
}

func isHexByte(c byte) bool {
	return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
}

// IsUUID reports whether value has an 8-4-4-4-12 hex UUID shape (any case).
func IsUUID(value string) bool {
	if len(value) != 36 {
		return false
	}
	if value[8] != '-' || value[13] != '-' || value[18] != '-' || value[23] != '-' {
		return false
	}
	for i := 0; i < 36; i++ {
		if i == 8 || i == 13 || i == 18 || i == 23 {
			continue
		}
		if !isHexByte(value[i]) {
			return false
		}
	}
	return true
}

// CanonicalID lowercases UUID strings while passing non-UUID strings through unchanged.
func CanonicalID(value string) string {
	if len(value) != 36 {
		return value
	}
	if value[8] != '-' || value[13] != '-' || value[18] != '-' || value[23] != '-' {
		return value
	}
	hasUpper := false
	for i := 0; i < 36; i++ {
		if i == 8 || i == 13 || i == 18 || i == 23 {
			continue
		}
		c := value[i]
		if c >= 'A' && c <= 'F' {
			hasUpper = true
		} else if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return value
		}
	}
	if !hasUpper {
		return value
	}
	var buf [36]byte
	for i := 0; i < 36; i++ {
		c := value[i]
		if c >= 'A' && c <= 'F' {
			c += 'a' - 'A'
		}
		buf[i] = c
	}
	return string(buf[:])
}

// IsValidApiKeyFormat reports whether key matches ^sk_[A-Za-z0-9_-]{32}$.
func IsValidApiKeyFormat(key string) bool {
	return apiKeyRe.MatchString(key)
}

// GenerateApiKey creates a fresh device API key: "sk_" + 24 random bytes in base64url (no padding).
func GenerateApiKey() (string, error) {
	var raw [24]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return "", err
	}
	return "sk_" + base64.RawURLEncoding.EncodeToString(raw[:]), nil
}

// MustGenerateApiKey calls GenerateApiKey and panics only if the OS CSPRNG fails.
func MustGenerateApiKey() string {
	k, err := GenerateApiKey()
	if err != nil {
		panic("simp: crypto/rand failed: " + err.Error())
	}
	return k
}

// HashApiKey returns the lowercase SHA-256 hex digest of key.
func HashApiKey(key string) string {
	sum := sha256.Sum256([]byte(key))
	return hex.EncodeToString(sum[:])
}

// VerifyApiKey hashes plain and constant-time compares it against storedHash.
func VerifyApiKey(plain string, storedHash *string) bool {
	if storedHash == nil || *storedHash == "" {
		return false
	}
	sum := sha256.Sum256([]byte(plain))
	storedBytes, err := hex.DecodeString(*storedHash)
	if err != nil || len(storedBytes) != len(sum) {
		return false
	}
	return subtle.ConstantTimeCompare(sum[:], storedBytes) == 1
}

// SafeEqual compares two strings in constant time when their byte lengths match.
func SafeEqual(a, b string) bool {
	if len(a) != len(b) {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1
}

// GetRecipientsPreview builds the advisory human-readable summary for an SmsBatch.
func GetRecipientsPreview(recipients []string) *string {
	var s string
	switch len(recipients) {
	case 0:
		return nil
	case 1:
		s = recipients[0]
	case 2:
		s = fmt.Sprintf("%s and %s", recipients[0], recipients[1])
	case 3:
		s = fmt.Sprintf("%s, %s, and %s", recipients[0], recipients[1], recipients[2])
	default:
		s = fmt.Sprintf("%s, %s, and %d others", recipients[0], recipients[1], len(recipients)-2)
	}
	return &s
}

// NormalizeRecipients strips all whitespace from each recipient and drops empty entries.
func NormalizeRecipients(recipients []string) ([]string, bool) {
	if len(recipients) == 0 {
		return nil, false
	}
	out := make([]string, 0, len(recipients))
	for _, r := range recipients {
		cleaned := strings.Map(func(ch rune) rune {
			if unicode.IsSpace(ch) {
				return -1
			}
			return ch
		}, r)
		if cleaned != "" {
			out = append(out, cleaned)
		}
	}
	if len(out) == 0 {
		return nil, false
	}
	return out, true
}

// AuthKind identifies whether a caller authenticated as admin server or owning device.
type AuthKind string

const (
	AuthServer AuthKind = "server"
	AuthDevice AuthKind = "device"
)

// AuthIdentity describes the verified caller of an HTTP or WebSocket request.
type AuthIdentity struct {
	Kind     AuthKind
	DeviceID string
}

// HeaderGetter abstracts HTTP request headers (satisfied by net/http.Header).
type HeaderGetter interface {
	Get(key string) string
}

// VerifyServerSecret checks x-server-secret or Authorization: Bearer <secret>
// (matching the Bearer scheme case-insensitively per RFC 9110 §11.1) in constant time.
func VerifyServerSecret(headers HeaderGetter, expected string) bool {
	if expected == "" || headers == nil {
		return false
	}
	candidate := headers.Get("x-server-secret")
	if candidate == "" {
		auth := headers.Get("Authorization")
		if len(auth) >= 7 && strings.EqualFold(auth[:7], "Bearer ") {
			candidate = auth[7:]
		}
	}
	if candidate == "" {
		return false
	}
	return SafeEqual(candidate, expected)
}

// ExtractApiKey returns the x-api-key header value (or empty string if absent).
func ExtractApiKey(headers HeaderGetter) string {
	if headers == nil {
		return ""
	}
	return headers.Get("x-api-key")
}

// ResolveDeviceByApiKey hashes apiKey, looks up the device, and constant-time verifies the hash.
// Returns ("", false, nil) when unauthenticated or unknown.
func ResolveDeviceByApiKey(ctx context.Context, devices DeviceStore, apiKey string) (string, bool, error) {
	if len(apiKey) > 512 {
		return "", false, nil
	}
	trimmed := strings.TrimSpace(apiKey)
	if len(trimmed) == 0 || len(trimmed) > 256 {
		return "", false, nil
	}
	target, err := devices.GetByApiKeyHash(ctx, HashApiKey(apiKey))
	if err != nil {
		return "", false, err
	}
	if target == nil || target.ApiKeyHash == nil {
		return "", false, nil
	}
	if !VerifyApiKey(apiKey, target.ApiKeyHash) {
		return "", false, nil
	}
	return CanonicalID(target.ID), true, nil
}

// RequireDeviceAccess accepts either the server secret or the owning device's x-api-key.
func RequireDeviceAccess(
	ctx context.Context,
	devices DeviceStore,
	headers HeaderGetter,
	deviceID string,
	serverSecret string,
) (AuthIdentity, error) {
	if VerifyServerSecret(headers, serverSecret) {
		return AuthIdentity{Kind: AuthServer}, nil
	}
	canonicalTarget := CanonicalID(deviceID)
	if apiKey := ExtractApiKey(headers); apiKey != "" {
		resolvedID, ok, err := ResolveDeviceByApiKey(ctx, devices, apiKey)
		if err != nil {
			return AuthIdentity{}, err
		}
		if ok && resolvedID == canonicalTarget {
			return AuthIdentity{Kind: AuthDevice, DeviceID: canonicalTarget}, nil
		}
	}
	return AuthIdentity{}, Forbidden("Invalid or missing credentials")
}

// RequireServer enforces server-secret authentication (401 Unauthorized on failure).
func RequireServer(headers HeaderGetter, serverSecret string) (AuthIdentity, error) {
	if !VerifyServerSecret(headers, serverSecret) {
		return AuthIdentity{}, Unauthorized("Missing or invalid server secret")
	}
	return AuthIdentity{Kind: AuthServer}, nil
}
