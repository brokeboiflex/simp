package simp

import (
	"encoding/base64"
	"fmt"
	"regexp"
	"strings"
	"unicode/utf8"
)

const (
	// MaxMmsAttachments is the maximum number of inline MMS attachments per send or receive.
	MaxMmsAttachments = 20
	// MaxMmsBytes is the maximum total decoded MMS attachment byte count (5 MiB).
	MaxMmsBytes = 5 * 1024 * 1024
	// MaxMmsSubject is the maximum MMS subject length in Unicode code points.
	MaxMmsSubject = 256
)

var (
	mmsContentTypeRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*$`)
)

// DecodedAttachment holds validated MMS attachment metadata and decoded raw bytes.
type DecodedAttachment struct {
	ContentType string
	Name        *string
	Data        []byte
}

func isValidMmsContentType(s string) bool {
	return len(s) > 0 && len(s) <= 127 && mmsContentTypeRe.MatchString(s)
}

func isValidMmsName(s string) bool {
	if !utf8.ValidString(s) {
		return false
	}
	n := utf8.RuneCountInString(s)
	if n < 1 || n > 128 {
		return false
	}
	for _, r := range s {
		if r == '/' || r == '\\' || (r >= 0x00 && r <= 0x1f) || r == 0x7f {
			return false
		}
	}
	return true
}

// DecodeAttachments validates and base64-decodes inline MMS attachments.
// minItems is 1 on send and 0 on receive.
func DecodeAttachments(items []MmsAttachmentInput, minItems int, label string) ([]DecodedAttachment, error) {
	if items == nil || len(items) < minItems || len(items) > MaxMmsAttachments {
		return nil, BadRequest(fmt.Sprintf("%sattachments must be an array of %d to %d items", label, minItems, MaxMmsAttachments))
	}
	total := 0
	out := make([]DecodedAttachment, 0, len(items))
	for i, item := range items {
		at := fmt.Sprintf("%sattachments[%d]", label, i)
		if !isValidMmsContentType(item.ContentType) {
			return nil, BadRequest(fmt.Sprintf("%s.contentType must be a MIME type without parameters, such as image/jpeg", at))
		}
		ct := strings.ToLower(item.ContentType)
		if ct == "application/smil" {
			return nil, BadRequest(fmt.Sprintf("%s.contentType application/smil is not allowed; the phone writes the presentation", at))
		}
		var cleanName *string
		if item.Name != nil {
			if !isValidMmsName(*item.Name) {
				return nil, BadRequest(fmt.Sprintf("%s.name must be 1-128 characters without slashes or control characters", at))
			}
			n := *item.Name
			cleanName = &n
		}
		decoded, err := base64.StdEncoding.DecodeString(item.Data)
		if err != nil || base64.StdEncoding.EncodeToString(decoded) != item.Data {
			return nil, BadRequest(fmt.Sprintf("%s.data must be standard padded base64", at))
		}
		if len(decoded) == 0 {
			return nil, BadRequest(fmt.Sprintf("%s.data must hold at least one byte", at))
		}
		total += len(decoded)
		if total > MaxMmsBytes {
			return nil, BadRequest(fmt.Sprintf("%sattachments exceed %d decoded bytes in total", label, MaxMmsBytes))
		}
		out = append(out, DecodedAttachment{
			ContentType: ct,
			Name:        cleanName,
			Data:        decoded,
		})
	}
	return out, nil
}

// ParseSubject validates an MMS subject string (minLen is 1 on send, 0 on receive).
func ParseSubject(subject *string, minLen int, label string) (*string, error) {
	if subject == nil {
		return nil, nil
	}
	s := *subject
	if !utf8.ValidString(s) {
		return nil, BadRequest(fmt.Sprintf("%ssubject must be valid UTF-8", label))
	}
	if strings.IndexByte(s, 0) >= 0 {
		return nil, BadRequest(fmt.Sprintf("%ssubject contains invalid characters", label))
	}
	n := utf8.RuneCountInString(s)
	if n < minLen || n > MaxMmsSubject {
		return nil, BadRequest(fmt.Sprintf("%ssubject must be %d to %d characters", label, minLen, MaxMmsSubject))
	}
	return &s, nil
}

// IsAttachmentMetadata reports whether value is valid stored MmsAttachment metadata (no bytes)
// as carried by an mms.send command envelope.
func IsAttachmentMetadata(value any) bool {
	if m, ok := value.(MmsAttachment); ok {
		if !IsUUID(m.ID) || !isValidMmsContentType(m.ContentType) || m.ContentType != strings.ToLower(m.ContentType) || m.ContentType == "application/smil" {
			return false
		}
		if m.Name != nil && !isValidMmsName(*m.Name) {
			return false
		}
		return m.Size >= 1
	}
	obj, ok := value.(map[string]any)
	if !ok {
		return false
	}
	for k := range obj {
		if k != "id" && k != "contentType" && k != "name" && k != "size" {
			return false
		}
	}
	id, ok := obj["id"].(string)
	if !ok || !IsUUID(id) {
		return false
	}
	ct, ok := obj["contentType"].(string)
	if !ok || !isValidMmsContentType(ct) || ct != strings.ToLower(ct) || ct == "application/smil" {
		return false
	}
	nameRaw, hasName := obj["name"]
	if !hasName {
		return false
	}
	if nameRaw != nil {
		ns, ok := nameRaw.(string)
		if !ok || !isValidMmsName(ns) {
			return false
		}
	}
	sizeVal, hasSize := obj["size"]
	if !hasSize {
		return false
	}
	sizeInt, ok := asSafeInt(sizeVal)
	return ok && sizeInt >= 1
}
