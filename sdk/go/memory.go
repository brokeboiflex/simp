package simp

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"math"
	"slices"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

func clonePtr[T any](p *T) *T {
	if p == nil {
		return nil
	}
	v := *p
	return &v
}

func cloneTimePtr(p *time.Time) *time.Time {
	if p == nil {
		return nil
	}
	v := p.UTC()
	return &v
}

func cloneMap(m map[string]any) map[string]any {
	if m == nil {
		return nil
	}
	raw, err := marshalNoEscapeHTML(m)
	if err != nil {
		out := make(map[string]any, len(m))
		for k, v := range m {
			out[k] = v
		}
		return out
	}
	var out map[string]any
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if err := dec.Decode(&out); err != nil {
		return map[string]any{}
	}
	return out
}

func cloneDevice(d Device) Device {
	return Device{
		ID:               d.ID,
		Enabled:          d.Enabled,
		FcmToken:         clonePtr(d.FcmToken),
		ApiKeyHash:       clonePtr(d.ApiKeyHash),
		Brand:            clonePtr(d.Brand),
		Manufacturer:     clonePtr(d.Manufacturer),
		Model:            clonePtr(d.Model),
		Serial:           clonePtr(d.Serial),
		BuildID:          clonePtr(d.BuildID),
		OS:               clonePtr(d.OS),
		OSVersion:        clonePtr(d.OSVersion),
		AppVersionName:   clonePtr(d.AppVersionName),
		AppVersionCode:   clonePtr(d.AppVersionCode),
		SimCardCount:     clonePtr(d.SimCardCount),
		SentSmsCount:     d.SentSmsCount,
		ReceivedSmsCount: d.ReceivedSmsCount,
		CreatedAt:        d.CreatedAt.UTC(),
		UpdatedAt:        d.UpdatedAt.UTC(),
	}
}

func cloneAttachments(in []MmsAttachment) []MmsAttachment {
	if in == nil {
		return nil
	}
	out := make([]MmsAttachment, len(in))
	for i, a := range in {
		out[i] = MmsAttachment{
			ID:          a.ID,
			ContentType: a.ContentType,
			Name:        clonePtr(a.Name),
			Size:        a.Size,
		}
	}
	return out
}

func cloneSms(s Sms) Sms {
	return Sms{
		ID:           s.ID,
		DeviceID:     s.DeviceID,
		SmsBatchID:   clonePtr(s.SmsBatchID),
		Message:      clonePtr(s.Message),
		Subject:      clonePtr(s.Subject),
		Attachments:  cloneAttachments(s.Attachments),
		Type:         s.Type,
		Sender:       clonePtr(s.Sender),
		Recipient:    clonePtr(s.Recipient),
		Status:       s.Status,
		ReceivedAt:   cloneTimePtr(s.ReceivedAt),
		RequestedAt:  cloneTimePtr(s.RequestedAt),
		SentAt:       cloneTimePtr(s.SentAt),
		DeliveredAt:  cloneTimePtr(s.DeliveredAt),
		FailedAt:     cloneTimePtr(s.FailedAt),
		ErrorCode:    clonePtr(s.ErrorCode),
		ErrorMessage: clonePtr(s.ErrorMessage),
		Metadata:     cloneMap(s.Metadata),
		CreatedAt:    s.CreatedAt.UTC(),
		UpdatedAt:    s.UpdatedAt.UTC(),
	}
}

func cloneSmsBatch(b SmsBatch) SmsBatch {
	return SmsBatch{
		ID:               b.ID,
		DeviceID:         b.DeviceID,
		Message:          clonePtr(b.Message),
		RecipientCount:   clonePtr(b.RecipientCount),
		RecipientPreview: clonePtr(b.RecipientPreview),
		Status:           b.Status,
		Error:            clonePtr(b.Error),
		CompletedAt:      cloneTimePtr(b.CompletedAt),
		SuccessCount:     b.SuccessCount,
		FailureCount:     b.FailureCount,
		CreatedAt:        b.CreatedAt.UTC(),
		UpdatedAt:        b.UpdatedAt.UTC(),
	}
}

func cloneWebhookSub(s WebhookSubscription) WebhookSubscription {
	return WebhookSubscription{
		ID:                      s.ID,
		IsActive:                s.IsActive,
		Events:                  slices.Clone(s.Events),
		DeliveryURL:             s.DeliveryURL,
		SigningSecret:           s.SigningSecret,
		SuccessfulDeliveryCount: s.SuccessfulDeliveryCount,
		DeliveryFailureCount:    s.DeliveryFailureCount,
		DeliveryAttemptCount:    s.DeliveryAttemptCount,
		LastDeliveryAttemptAt:   cloneTimePtr(s.LastDeliveryAttemptAt),
		LastDeliverySuccessAt:   cloneTimePtr(s.LastDeliverySuccessAt),
		LastDeliveryFailureAt:   cloneTimePtr(s.LastDeliveryFailureAt),
		CreatedAt:               s.CreatedAt.UTC(),
		UpdatedAt:               s.UpdatedAt.UTC(),
	}
}

func cloneWebhookNotif(n WebhookNotification) WebhookNotification {
	return WebhookNotification{
		ID:                       n.ID,
		WebhookSubscriptionID:    n.WebhookSubscriptionID,
		Event:                    n.Event,
		Payload:                  cloneMap(n.Payload),
		SmsID:                    clonePtr(n.SmsID),
		DeliveredAt:              cloneTimePtr(n.DeliveredAt),
		LastDeliveryAttemptAt:    cloneTimePtr(n.LastDeliveryAttemptAt),
		NextDeliveryAttemptAt:    cloneTimePtr(n.NextDeliveryAttemptAt),
		DeliveryAttemptCount:     n.DeliveryAttemptCount,
		DeliveryAttemptAbortedAt: cloneTimePtr(n.DeliveryAttemptAbortedAt),
		CreatedAt:                n.CreatedAt.UTC(),
		UpdatedAt:                n.UpdatedAt.UTC(),
	}
}

// MemoryDeviceStore is a goroutine-safe in-memory implementation of DeviceStore.
type MemoryDeviceStore struct {
	mu      sync.RWMutex
	order   []string
	devices map[string]Device
}

func NewMemoryDeviceStore() *MemoryDeviceStore {
	return &MemoryDeviceStore{
		devices: make(map[string]Device),
	}
}

func (s *MemoryDeviceStore) Create(_ context.Context, input NewDevice) (*Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now().UTC()
	id := NewUUID()
	fcm := input.FcmToken
	hash := input.ApiKeyHash
	dev := Device{
		ID:               id,
		Enabled:          input.Enabled,
		FcmToken:         &fcm,
		ApiKeyHash:       &hash,
		Brand:            clonePtr(input.Brand),
		Manufacturer:     clonePtr(input.Manufacturer),
		Model:            clonePtr(input.Model),
		Serial:           clonePtr(input.Serial),
		BuildID:          clonePtr(input.BuildID),
		OS:               clonePtr(input.OS),
		OSVersion:        clonePtr(input.OSVersion),
		AppVersionName:   clonePtr(input.AppVersionName),
		AppVersionCode:   clonePtr(input.AppVersionCode),
		SimCardCount:     clonePtr(input.SimCardCount),
		SentSmsCount:     0,
		ReceivedSmsCount: 0,
		CreatedAt:        now,
		UpdatedAt:        now,
	}
	s.devices[id] = dev
	s.order = append(s.order, id)
	out := cloneDevice(dev)
	return &out, nil
}

func (s *MemoryDeviceStore) GetByID(_ context.Context, id string) (*Device, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	dev, ok := s.devices[CanonicalID(id)]
	if !ok {
		return nil, nil
	}
	out := cloneDevice(dev)
	return &out, nil
}

func (s *MemoryDeviceStore) GetByApiKeyHash(_ context.Context, apiKeyHash string) (*Device, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	for _, id := range s.order {
		dev := s.devices[id]
		if dev.ApiKeyHash != nil && *dev.ApiKeyHash == apiKeyHash {
			out := cloneDevice(dev)
			return &out, nil
		}
	}
	return nil, nil
}

func (s *MemoryDeviceStore) Update(_ context.Context, id string, input DeviceUpdate) (*Device, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	cid := CanonicalID(id)
	dev, ok := s.devices[cid]
	if !ok {
		return nil, nil
	}
	if input.Enabled != nil && *input.Enabled && !input.ClearApiKeyHash {
		if dev.ApiKeyHash == nil || *dev.ApiKeyHash == "" {
			return nil, Conflict("The device key was revoked; enroll the phone again")
		}
	}
	if input.Enabled != nil {
		dev.Enabled = *input.Enabled
	}
	if input.ClearApiKeyHash {
		dev.ApiKeyHash = nil
	}
	if input.FcmToken.Set {
		dev.FcmToken = input.FcmToken.Ptr()
	}
	if input.Brand.Set {
		dev.Brand = input.Brand.Ptr()
	}
	if input.Manufacturer.Set {
		dev.Manufacturer = input.Manufacturer.Ptr()
	}
	if input.Model.Set {
		dev.Model = input.Model.Ptr()
	}
	if input.Serial.Set {
		dev.Serial = input.Serial.Ptr()
	}
	if input.BuildID.Set {
		dev.BuildID = input.BuildID.Ptr()
	}
	if input.OS.Set {
		dev.OS = input.OS.Ptr()
	}
	if input.OSVersion.Set {
		dev.OSVersion = input.OSVersion.Ptr()
	}
	if input.AppVersionName.Set {
		dev.AppVersionName = input.AppVersionName.Ptr()
	}
	if input.AppVersionCode.Set {
		dev.AppVersionCode = input.AppVersionCode.Ptr()
	}
	if input.SimCardCount.Set {
		dev.SimCardCount = input.SimCardCount.Ptr()
	}
	dev.UpdatedAt = time.Now().UTC()
	s.devices[cid] = dev
	out := cloneDevice(dev)
	return &out, nil
}

func (s *MemoryDeviceStore) List(_ context.Context) ([]Device, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]Device, 0, len(s.order))
	for _, id := range s.order {
		out = append(out, cloneDevice(s.devices[id]))
	}
	return out, nil
}

func (s *MemoryDeviceStore) IncrementSentCount(_ context.Context, id string, by int) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	cid := CanonicalID(id)
	if dev, ok := s.devices[cid]; ok {
		dev.SentSmsCount += by
		dev.UpdatedAt = time.Now().UTC()
		s.devices[cid] = dev
	}
	return nil
}

func (s *MemoryDeviceStore) IncrementReceivedCount(_ context.Context, id string, by int) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	cid := CanonicalID(id)
	if dev, ok := s.devices[cid]; ok {
		dev.ReceivedSmsCount += by
		dev.UpdatedAt = time.Now().UTC()
		s.devices[cid] = dev
	}
	return nil
}

func (s *MemoryDeviceStore) Totals(_ context.Context) (StatsTotals, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	var totals StatsTotals
	totals.TotalDevices = len(s.devices)
	for _, dev := range s.devices {
		totals.TotalSent += dev.SentSmsCount
		totals.TotalReceived += dev.ReceivedSmsCount
	}
	return totals, nil
}

type smsRecord struct {
	seq int64
	sms Sms
}

// MemorySmsStore is a goroutine-safe in-memory implementation of SmsStore.
type MemorySmsStore struct {
	mu       sync.RWMutex
	nextSeq  int64
	batches  map[string]SmsBatch
	messages map[string]smsRecord
	media    map[string]StoredMedia
	devices  *MemoryDeviceStore
	webhooks *MemoryWebhookStore
}

func NewMemorySmsStore() *MemorySmsStore {
	return &MemorySmsStore{
		batches:  make(map[string]SmsBatch),
		messages: make(map[string]smsRecord),
		media:    make(map[string]StoredMedia),
	}
}

func (s *MemorySmsStore) CreateBatch(_ context.Context, input NewSmsBatch) (*SmsBatch, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now().UTC()
	id := NewUUID()
	status := input.Status
	if status == "" {
		status = "pending"
	}
	b := SmsBatch{
		ID:               id,
		DeviceID:         CanonicalID(input.DeviceID),
		Message:          clonePtr(input.Message),
		RecipientCount:   clonePtr(input.RecipientCount),
		RecipientPreview: clonePtr(input.RecipientPreview),
		Status:           status,
		SuccessCount:     0,
		FailureCount:     0,
		CreatedAt:        now,
		UpdatedAt:        now,
	}
	s.batches[id] = b
	out := cloneSmsBatch(b)
	return &out, nil
}

func (s *MemorySmsStore) GetBatchByID(_ context.Context, id string) (*SmsBatch, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	b, ok := s.batches[CanonicalID(id)]
	if !ok {
		return nil, nil
	}
	out := cloneSmsBatch(b)
	return &out, nil
}

func (s *MemorySmsStore) UpdateBatch(_ context.Context, id string, input SmsBatchUpdate) (*SmsBatch, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	cid := CanonicalID(id)
	b, ok := s.batches[cid]
	if !ok {
		return nil, nil
	}
	if input.Status != nil {
		b.Status = *input.Status
	}
	if input.Error.Set {
		b.Error = input.Error.Ptr()
	}
	if input.CompletedAt.Set {
		b.CompletedAt = cloneTimePtr(input.CompletedAt.Ptr())
	}
	if input.SuccessCount != nil {
		b.SuccessCount = *input.SuccessCount
	}
	if input.FailureCount != nil {
		b.FailureCount = *input.FailureCount
	}
	b.UpdatedAt = time.Now().UTC()
	s.batches[cid] = b
	out := cloneSmsBatch(b)
	return &out, nil
}

func (s *MemorySmsStore) Create(_ context.Context, input NewSms) (*Sms, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now().UTC()
	id := NewUUID()
	if input.ID != nil && *input.ID != "" {
		id = CanonicalID(*input.ID)
	}
	status := input.Status
	if status == "" {
		if input.Type == "RECEIVED" {
			status = "received"
		} else {
			status = "pending"
		}
	}
	var batchID *string
	if input.SmsBatchID != nil {
		cb := CanonicalID(*input.SmsBatchID)
		batchID = &cb
	}
	msg := Sms{
		ID:          id,
		DeviceID:    CanonicalID(input.DeviceID),
		SmsBatchID:  batchID,
		Message:     clonePtr(input.Message),
		Subject:     clonePtr(input.Subject),
		Attachments: cloneAttachments(input.Attachments),
		Type:        input.Type,
		Recipient:   clonePtr(input.Recipient),
		Sender:      clonePtr(input.Sender),
		Status:      status,
		Metadata:    cloneMap(input.Metadata),
		ReceivedAt:  cloneTimePtr(input.ReceivedAt),
		RequestedAt: cloneTimePtr(input.RequestedAt),
		CreatedAt:   now,
		UpdatedAt:   now,
	}
	s.nextSeq++
	s.messages[id] = smsRecord{seq: s.nextSeq, sms: msg}
	out := cloneSms(msg)
	return &out, nil
}

func (s *MemorySmsStore) CreateBatchWithMessages(_ context.Context, batch NewSmsBatch, messages []NewSms) (*SmsBatch, []Sms, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now().UTC()
	batchID := NewUUID()
	batchStatus := batch.Status
	if batchStatus == "" {
		batchStatus = "pending"
	}
	b := SmsBatch{
		ID:               batchID,
		DeviceID:         CanonicalID(batch.DeviceID),
		Message:          clonePtr(batch.Message),
		RecipientCount:   clonePtr(batch.RecipientCount),
		RecipientPreview: clonePtr(batch.RecipientPreview),
		Status:           batchStatus,
		SuccessCount:     0,
		FailureCount:     0,
		CreatedAt:        now,
		UpdatedAt:        now,
	}
	s.batches[batchID] = b

	outMsgs := make([]Sms, len(messages))
	for i, input := range messages {
		id := NewUUID()
		if input.ID != nil && *input.ID != "" {
			id = CanonicalID(*input.ID)
		}
		status := input.Status
		if status == "" {
			if input.Type == "RECEIVED" {
				status = "received"
			} else {
				status = "pending"
			}
		}
		linkedBatchID := batchID
		if input.SmsBatchID != nil && *input.SmsBatchID != "" {
			linkedBatchID = CanonicalID(*input.SmsBatchID)
		}
		batchPtr := linkedBatchID
		msg := Sms{
			ID:          id,
			DeviceID:    CanonicalID(input.DeviceID),
			SmsBatchID:  &batchPtr,
			Message:     clonePtr(input.Message),
			Subject:     clonePtr(input.Subject),
			Attachments: cloneAttachments(input.Attachments),
			Type:        input.Type,
			Recipient:   clonePtr(input.Recipient),
			Sender:      clonePtr(input.Sender),
			Status:      status,
			Metadata:    cloneMap(input.Metadata),
			ReceivedAt:  cloneTimePtr(input.ReceivedAt),
			RequestedAt: cloneTimePtr(input.RequestedAt),
			CreatedAt:   now,
			UpdatedAt:   now,
		}
		s.nextSeq++
		s.messages[id] = smsRecord{seq: s.nextSeq, sms: msg}
		outMsgs[i] = cloneSms(msg)
	}

	outBatch := cloneSmsBatch(b)
	return &outBatch, outMsgs, nil
}

func (s *MemorySmsStore) ListStalePendingSent(ctx context.Context, deviceID string, olderThan time.Time, limit int) ([]Sms, error) {
	return s.ListStalePendingSentAfter(ctx, deviceID, olderThan, limit, nil)
}

func (s *MemorySmsStore) ListStalePendingSentAfter(_ context.Context, deviceID string, olderThan time.Time, limit int, cursor *StalePendingSmsCursor) ([]Sms, error) {
	if !IsUUID(deviceID) {
		return []Sms{}, nil
	}
	var hasCursor bool
	var curTime time.Time
	var curID string
	if cursor != nil {
		if !IsUUID(cursor.ID) {
			return nil, BadRequest("Invalid cursor id")
		}
		hasCursor = true
		curTime = cursor.CreatedAt.UTC()
		curID = CanonicalID(cursor.ID)
	}
	if limit <= 0 {
		limit = 200
	}
	bounded := max(1, min(limit, 500))
	cutoff := olderThan.UTC()
	cid := CanonicalID(deviceID)

	s.mu.RLock()
	defer s.mu.RUnlock()

	var matched []smsRecord
	for _, rec := range s.messages {
		if rec.sms.DeviceID != cid || rec.sms.Type != "SENT" || rec.sms.Status != "pending" {
			continue
		}
		ts := rec.sms.CreatedAt
		if rec.sms.RequestedAt != nil {
			ts = *rec.sms.RequestedAt
		}
		if ts.After(cutoff) {
			continue
		}
		if hasCursor {
			createdUTC := rec.sms.CreatedAt.UTC()
			if createdUTC.Before(curTime) {
				continue
			}
			if createdUTC.Equal(curTime) && CanonicalID(rec.sms.ID) <= curID {
				continue
			}
		}
		matched = append(matched, rec)
	}
	sort.Slice(matched, func(i, j int) bool {
		ci := matched[i].sms.CreatedAt.UTC()
		cj := matched[j].sms.CreatedAt.UTC()
		if !ci.Equal(cj) {
			return ci.Before(cj)
		}
		return CanonicalID(matched[i].sms.ID) < CanonicalID(matched[j].sms.ID)
	})
	if len(matched) > bounded {
		matched = matched[:bounded]
	}
	out := make([]Sms, len(matched))
	for i, rec := range matched {
		out[i] = cloneSms(rec.sms)
	}
	return out, nil
}

func (s *MemorySmsStore) GetByID(_ context.Context, id string) (*Sms, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	rec, ok := s.messages[CanonicalID(id)]
	if !ok {
		return nil, nil
	}
	out := cloneSms(rec.sms)
	return &out, nil
}

func (s *MemorySmsStore) Update(_ context.Context, id string, input SmsUpdate) (*Sms, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	cid := CanonicalID(id)
	rec, ok := s.messages[cid]
	if !ok {
		return nil, nil
	}
	msg := rec.sms
	if input.Status != nil {
		msg.Status = *input.Status
	}
	if input.SentAt.Set {
		msg.SentAt = cloneTimePtr(input.SentAt.Ptr())
	}
	if input.DeliveredAt.Set {
		msg.DeliveredAt = cloneTimePtr(input.DeliveredAt.Ptr())
	}
	if input.FailedAt.Set {
		msg.FailedAt = cloneTimePtr(input.FailedAt.Ptr())
	}
	if input.ErrorCode.Set {
		msg.ErrorCode = input.ErrorCode.Ptr()
	}
	if input.ErrorMessage.Set {
		msg.ErrorMessage = input.ErrorMessage.Ptr()
	}
	msg.UpdatedAt = time.Now().UTC()
	rec.sms = msg
	s.messages[cid] = rec
	out := cloneSms(msg)
	return &out, nil
}

func (s *MemorySmsStore) CanEnqueueWebhooksWith(webhooks WebhookStore) bool {
	if s == nil || s.webhooks == nil || webhooks == nil {
		return false
	}
	wh, ok := webhooks.(*MemoryWebhookStore)
	return ok && wh != nil && wh == s.webhooks
}

func (s *MemorySmsStore) ReceiveInboundSMS(ctx context.Context, params ReceiveInboundSmsParams) (ReceiveInboundSmsOutcome, error) {
	targetDev := CanonicalID(params.DeviceID)
	targetID := CanonicalID(params.ID)
	if targetID == "" {
		targetID = NewUUID()
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	if s.devices != nil {
		dev, err := s.devices.GetByID(ctx, targetDev)
		if err != nil {
			return ReceiveInboundSmsOutcome{}, err
		}
		if dev == nil {
			return ReceiveInboundSmsOutcome{}, NotFound("Device not found")
		}
	}

	if rec, exists := s.messages[targetID]; exists {
		if CanonicalID(rec.sms.DeviceID) != targetDev || !strings.EqualFold(rec.sms.Type, "RECEIVED") {
			return ReceiveInboundSmsOutcome{}, Conflict("smsId already exists")
		}
		out := cloneSms(rec.sms)
		return ReceiveInboundSmsOutcome{
			Sms:              &out,
			Created:          false,
			WebhooksEnqueued: params.AtomicWebhookEvent != "" && s.webhooks != nil,
		}, nil
	}

	if !params.ExplicitSmsID && params.DeduplicateByTimestamp {
		recAtUTC := params.ReceivedAt.UTC()
		wantSubj := ""
		if params.Subject != nil {
			wantSubj = *params.Subject
		}
		var best *smsRecord
		for _, rec := range s.messages {
			if CanonicalID(rec.sms.DeviceID) != targetDev || !strings.EqualFold(rec.sms.Type, "RECEIVED") {
				continue
			}
			if rec.sms.ReceivedAt == nil || !rec.sms.ReceivedAt.UTC().Equal(recAtUTC) {
				continue
			}
			gotSender := ""
			if rec.sms.Sender != nil {
				gotSender = *rec.sms.Sender
			}
			gotMsg := ""
			if rec.sms.Message != nil {
				gotMsg = *rec.sms.Message
			}
			gotSubj := ""
			if rec.sms.Subject != nil {
				gotSubj = *rec.sms.Subject
			}
			if gotSender != params.Sender || gotMsg != params.Message || gotSubj != wantSubj {
				continue
			}
			if !sameSmsAttachmentMeta(rec.sms.Attachments, params.Attachments) {
				continue
			}
			if best == nil || rec.seq < best.seq {
				recCopy := rec
				best = &recCopy
			}
		}
		if best != nil {
			out := cloneSms(best.sms)
			return ReceiveInboundSmsOutcome{
				Sms:              &out,
				Created:          false,
				WebhooksEnqueued: params.AtomicWebhookEvent != "" && s.webhooks != nil,
			}, nil
		}
	}

	now := time.Now().UTC()
	msgStr := params.Message
	senderStr := params.Sender
	recAt := params.ReceivedAt.UTC()
	msg := Sms{
		ID:          targetID,
		DeviceID:    targetDev,
		Message:     &msgStr,
		Subject:     clonePtr(params.Subject),
		Attachments: cloneAttachments(params.Attachments),
		Type:        "RECEIVED",
		Sender:      &senderStr,
		Status:      "received",
		ReceivedAt:  &recAt,
		CreatedAt:   now,
		UpdatedAt:   now,
	}
	s.nextSeq++
	s.messages[targetID] = smsRecord{seq: s.nextSeq, sms: msg}

	if s.devices != nil {
		if err := s.devices.IncrementReceivedCount(ctx, targetDev, 1); err != nil {
			delete(s.messages, targetID)
			return ReceiveInboundSmsOutcome{}, err
		}
	}

	webhooksEnqueued := false
	if params.AtomicWebhookEvent != "" && s.webhooks != nil {
		if err := EnqueueWebhook(ctx, s.webhooks, params.AtomicWebhookEvent, targetID); err != nil {
			delete(s.messages, targetID)
			if s.devices != nil {
				_ = s.devices.IncrementReceivedCount(ctx, targetDev, -1)
			}
			return ReceiveInboundSmsOutcome{}, err
		}
		webhooksEnqueued = true
	}

	out := cloneSms(msg)
	return ReceiveInboundSmsOutcome{
		Sms:              &out,
		Created:          true,
		WebhooksEnqueued: webhooksEnqueued,
	}, nil
}

func (s *MemorySmsStore) TransitionSMSStatus(ctx context.Context, params AtomicSmsStatusParams) (*Sms, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	cid := CanonicalID(params.SmsID)
	rec, ok := s.messages[cid]
	if !ok {
		return nil, false, NotFound("SMS not found")
	}
	msg := rec.sms
	if CanonicalID(msg.DeviceID) != params.DeviceID {
		return nil, false, Forbidden("SMS does not belong to this device")
	}
	if params.RequestedBatchID != nil {
		if b, hasB := s.batches[*params.RequestedBatchID]; hasB && CanonicalID(b.DeviceID) != params.DeviceID {
			return nil, false, Forbidden("SMS batch does not belong to this device")
		}
	}
	if strings.EqualFold(msg.Type, "RECEIVED") || strings.EqualFold(msg.Status, "received") {
		return nil, false, BadRequest("Cannot update status of a received SMS")
	}

	rollupBatchID := ""
	if params.RequestedBatchID != nil {
		if msg.SmsBatchID == nil || CanonicalID(*msg.SmsBatchID) != *params.RequestedBatchID {
			return nil, false, BadRequest("SMS does not belong to the specified smsBatchId")
		}
		rollupBatchID = *params.RequestedBatchID
	} else if msg.SmsBatchID != nil && *msg.SmsBatchID != "" {
		rollupBatchID = CanonicalID(*msg.SmsBatchID)
	}

	current := strings.ToLower(strings.TrimSpace(msg.Status))
	if params.OnlyIfPending && current != "pending" {
		out := cloneSms(msg)
		return &out, false, nil
	}
	if smsStatusRank[params.Status] <= smsStatusRank[current] || isTerminalSmsStatus(current) {
		if params.Status == "sent" && params.SentAt != nil && msg.SentAt == nil {
			msg.SentAt = cloneTimePtr(params.SentAt)
			msg.UpdatedAt = time.Now().UTC()
			rec.sms = msg
			s.messages[cid] = rec
		}
		out := cloneSms(msg)
		return &out, false, nil
	}

	now := time.Now().UTC()
	msg.Status = params.Status
	switch params.Status {
	case "sent":
		if params.SentAt != nil {
			msg.SentAt = cloneTimePtr(params.SentAt)
		}
	case "delivered":
		if params.DeliveredAt != nil {
			msg.DeliveredAt = cloneTimePtr(params.DeliveredAt)
		}
	case "failed":
		if params.FailedAt != nil {
			msg.FailedAt = cloneTimePtr(params.FailedAt)
			msg.ErrorCode = clonePtr(params.ErrorCode)
			if params.ErrorMessage != nil {
				msg.ErrorMessage = clonePtr(params.ErrorMessage)
			} else {
				unk := "Unknown error"
				msg.ErrorMessage = &unk
			}
		} else {
			if params.ErrorCode != nil {
				msg.ErrorCode = clonePtr(params.ErrorCode)
			}
			if params.ErrorMessage != nil {
				msg.ErrorMessage = clonePtr(params.ErrorMessage)
			}
		}
	}
	msg.UpdatedAt = now
	rec.sms = msg
	s.messages[cid] = rec

	if rollupBatchID != "" {
		if b, hasB := s.batches[rollupBatchID]; hasB {
			var siblings []Sms
			for _, sRec := range s.messages {
				if sRec.sms.SmsBatchID != nil && *sRec.sms.SmsBatchID == rollupBatchID {
					siblings = append(siblings, sRec.sms)
				}
			}
			if patch, hasPatch := ComputeSmsBatchRollup(siblings, now); hasPatch {
				if patch.Status != nil {
					b.Status = *patch.Status
				}
				if patch.CompletedAt.Set {
					b.CompletedAt = cloneTimePtr(patch.CompletedAt.Ptr())
				}
				if patch.SuccessCount != nil {
					b.SuccessCount = *patch.SuccessCount
				}
				if patch.FailureCount != nil {
					b.FailureCount = *patch.FailureCount
				}
				b.UpdatedAt = now
				s.batches[rollupBatchID] = b
			}
		}
	}

	if params.AtomicWebhookEvent != "" && s.webhooks != nil {
		if err := EnqueueWebhook(ctx, s.webhooks, params.AtomicWebhookEvent, msg.ID); err != nil {
			return nil, false, err
		}
		if params.WebhooksEnqueuedOut != nil {
			*params.WebhooksEnqueuedOut = true
		}
	}

	out := cloneSms(msg)
	return &out, true, nil
}

func normalizePageLimit(page, limit int) (int, int) {
	if page < 1 {
		page = 1
	}
	if limit < 1 {
		limit = 50
	}
	if limit > 200 {
		limit = 200
	}
	return page, limit
}

func (s *MemorySmsStore) ListByDevice(_ context.Context, deviceID string, opts ListSmsOptions) (Paginated[Sms], error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	cid := CanonicalID(deviceID)
	page, limit := normalizePageLimit(opts.Page, opts.Limit)

	var matched []smsRecord
	for _, rec := range s.messages {
		if rec.sms.DeviceID != cid {
			continue
		}
		if opts.Type == "sent" && rec.sms.Type != "SENT" {
			continue
		}
		if opts.Type == "received" && rec.sms.Type != "RECEIVED" {
			continue
		}
		matched = append(matched, rec)
	}
	sort.Slice(matched, func(i, j int) bool {
		if !matched[i].sms.CreatedAt.Equal(matched[j].sms.CreatedAt) {
			return matched[i].sms.CreatedAt.After(matched[j].sms.CreatedAt)
		}
		return matched[i].seq > matched[j].seq
	})

	total := len(matched)
	totalPages := 0
	if total > 0 {
		totalPages = int(math.Ceil(float64(total) / float64(limit)))
	}
	data := []Sms{}
	if total > 0 && page-1 <= math.MaxInt/limit {
		offset := (page - 1) * limit
		if offset < total {
			end := min(offset+limit, total)
			data = make([]Sms, 0, end-offset)
			for _, rec := range matched[offset:end] {
				data = append(data, cloneSms(rec.sms))
			}
		}
	}
	return Paginated[Sms]{
		Meta: PageMeta{
			Page:       page,
			Limit:      limit,
			Total:      total,
			TotalPages: totalPages,
		},
		Data: data,
	}, nil
}

func (s *MemorySmsStore) ListForBatch(_ context.Context, batchID string) ([]Sms, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	cid := CanonicalID(batchID)
	var matched []smsRecord
	for _, rec := range s.messages {
		if rec.sms.SmsBatchID != nil && *rec.sms.SmsBatchID == cid {
			matched = append(matched, rec)
		}
	}
	sort.Slice(matched, func(i, j int) bool {
		return matched[i].seq > matched[j].seq
	})
	out := make([]Sms, len(matched))
	for i, rec := range matched {
		out[i] = cloneSms(rec.sms)
	}
	return out, nil
}

func (s *MemorySmsStore) SaveMedia(_ context.Context, input NewMedia) (MmsAttachment, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	id := NewUUID()
	now := time.Now().UTC()
	dataCopy := slices.Clone(input.Data)
	stored := StoredMedia{
		ID:          id,
		DeviceID:    CanonicalID(input.DeviceID),
		ContentType: input.ContentType,
		Name:        clonePtr(input.Name),
		Size:        len(dataCopy),
		Data:        dataCopy,
		CreatedAt:   now,
	}
	s.media[id] = stored
	return MmsAttachment{
		ID:          id,
		ContentType: stored.ContentType,
		Name:        clonePtr(stored.Name),
		Size:        stored.Size,
	}, nil
}

func (s *MemorySmsStore) GetMedia(_ context.Context, id string) (*StoredMedia, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	m, ok := s.media[CanonicalID(id)]
	if !ok {
		return nil, nil
	}
	return &StoredMedia{
		ID:          m.ID,
		DeviceID:    m.DeviceID,
		ContentType: m.ContentType,
		Name:        clonePtr(m.Name),
		Size:        m.Size,
		Data:        slices.Clone(m.Data),
		CreatedAt:   m.CreatedAt.UTC(),
	}, nil
}

type notifRecord struct {
	seq   int64
	notif WebhookNotification
}

// MemoryWebhookStore is a goroutine-safe in-memory implementation of WebhookStore.
type MemoryWebhookStore struct {
	mu       sync.RWMutex
	nextSeq  int64
	subOrder []string
	subs     map[string]WebhookSubscription
	notifs   map[string]notifRecord
}

func NewMemoryWebhookStore() *MemoryWebhookStore {
	return &MemoryWebhookStore{
		subs:   make(map[string]WebhookSubscription),
		notifs: make(map[string]notifRecord),
	}
}

func (s *MemoryWebhookStore) CreateSubscription(_ context.Context, input NewWebhookSubscription) (*WebhookSubscription, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now().UTC()
	id := NewUUID()
	active := true
	if input.IsActive != nil {
		active = *input.IsActive
	}
	sub := WebhookSubscription{
		ID:            id,
		IsActive:      active,
		Events:        slices.Clone(input.Events),
		DeliveryURL:   input.DeliveryURL,
		SigningSecret: input.SigningSecret,
		CreatedAt:     now,
		UpdatedAt:     now,
	}
	s.subs[id] = sub
	s.subOrder = append(s.subOrder, id)
	out := cloneWebhookSub(sub)
	return &out, nil
}

func (s *MemoryWebhookStore) GetSubscription(_ context.Context, id string) (*WebhookSubscription, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	sub, ok := s.subs[CanonicalID(id)]
	if !ok {
		return nil, nil
	}
	out := cloneWebhookSub(sub)
	return &out, nil
}

func (s *MemoryWebhookStore) ListSubscriptions(_ context.Context) ([]WebhookSubscription, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	out := make([]WebhookSubscription, 0, len(s.subOrder))
	for _, id := range s.subOrder {
		out = append(out, cloneWebhookSub(s.subs[id]))
	}
	return out, nil
}

func (s *MemoryWebhookStore) UpdateSubscription(_ context.Context, id string, input WebhookSubscriptionUpdate) (*WebhookSubscription, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	cid := CanonicalID(id)
	sub, ok := s.subs[cid]
	if !ok {
		return nil, nil
	}
	if input.IsActive != nil {
		sub.IsActive = *input.IsActive
	}
	if input.Events != nil {
		sub.Events = slices.Clone(input.Events)
	}
	if input.DeliveryURL != nil {
		sub.DeliveryURL = *input.DeliveryURL
	}
	if input.SigningSecret != nil {
		sub.SigningSecret = *input.SigningSecret
	}
	sub.UpdatedAt = time.Now().UTC()
	s.subs[cid] = sub
	out := cloneWebhookSub(sub)
	return &out, nil
}

func (s *MemoryWebhookStore) ListActiveSubscriptionsForEvent(_ context.Context, event string) ([]WebhookSubscription, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	var out []WebhookSubscription
	for _, id := range s.subOrder {
		sub := s.subs[id]
		if sub.IsActive && slices.Contains(sub.Events, event) {
			out = append(out, cloneWebhookSub(sub))
		}
	}
	return out, nil
}

func (s *MemoryWebhookStore) IncrementSubscriptionDeliveryStats(_ context.Context, id string, ok bool) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	cid := CanonicalID(id)
	sub, exists := s.subs[cid]
	if !exists {
		return nil
	}
	now := time.Now().UTC()
	sub.DeliveryAttemptCount++
	sub.LastDeliveryAttemptAt = &now
	if ok {
		sub.SuccessfulDeliveryCount++
		sub.LastDeliverySuccessAt = &now
	} else {
		sub.DeliveryFailureCount++
		sub.LastDeliveryFailureAt = &now
	}
	sub.UpdatedAt = now
	s.subs[cid] = sub
	return nil
}

func (s *MemoryWebhookStore) CreateNotification(_ context.Context, input NewWebhookNotification) (*WebhookNotification, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now().UTC()
	id := NewUUID()
	var smsID *string
	if input.SmsID != nil {
		cs := CanonicalID(*input.SmsID)
		smsID = &cs
	}
	notif := WebhookNotification{
		ID:                    id,
		WebhookSubscriptionID: CanonicalID(input.WebhookSubscriptionID),
		Event:                 input.Event,
		Payload:               cloneMap(input.Payload),
		SmsID:                 smsID,
		NextDeliveryAttemptAt: cloneTimePtr(input.NextDeliveryAttemptAt),
		DeliveryAttemptCount:  0,
		CreatedAt:             now,
		UpdatedAt:             now,
	}
	s.nextSeq++
	s.notifs[id] = notifRecord{seq: s.nextSeq, notif: notif}
	out := cloneWebhookNotif(notif)
	return &out, nil
}

func (s *MemoryWebhookStore) ListNotifications(_ context.Context, opts ListNotificationsOptions) (Paginated[WebhookNotification], error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	page, limit := normalizePageLimit(opts.Page, opts.Limit)
	subFilter := CanonicalID(opts.WebhookSubscriptionID)

	var matched []notifRecord
	for _, rec := range s.notifs {
		if subFilter != "" && rec.notif.WebhookSubscriptionID != subFilter {
			continue
		}
		if opts.Event != "" && rec.notif.Event != opts.Event {
			continue
		}
		matched = append(matched, rec)
	}
	sort.Slice(matched, func(i, j int) bool {
		if !matched[i].notif.CreatedAt.Equal(matched[j].notif.CreatedAt) {
			return matched[i].notif.CreatedAt.After(matched[j].notif.CreatedAt)
		}
		return matched[i].seq > matched[j].seq
	})

	total := len(matched)
	totalPages := 0
	if total > 0 {
		totalPages = int(math.Ceil(float64(total) / float64(limit)))
	}
	data := []WebhookNotification{}
	if total > 0 && page-1 <= math.MaxInt/limit {
		offset := (page - 1) * limit
		if offset < total {
			end := min(offset+limit, total)
			data = make([]WebhookNotification, 0, end-offset)
			for _, rec := range matched[offset:end] {
				data = append(data, cloneWebhookNotif(rec.notif))
			}
		}
	}
	return Paginated[WebhookNotification]{
		Meta: PageMeta{
			Page:       page,
			Limit:      limit,
			Total:      total,
			TotalPages: totalPages,
		},
		Data: data,
	}, nil
}

func (s *MemoryWebhookStore) ListDueNotifications(_ context.Context, limit int) ([]WebhookNotification, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	now := time.Now().UTC()
	var due []notifRecord
	for _, rec := range s.notifs {
		n := rec.notif
		if n.DeliveredAt != nil || n.DeliveryAttemptAbortedAt != nil || n.NextDeliveryAttemptAt == nil {
			continue
		}
		if _, hasSub := s.subs[n.WebhookSubscriptionID]; !hasSub {
			continue
		}
		if !n.NextDeliveryAttemptAt.After(now) {
			due = append(due, rec)
		}
	}
	sort.Slice(due, func(i, j int) bool {
		if !due[i].notif.NextDeliveryAttemptAt.Equal(*due[j].notif.NextDeliveryAttemptAt) {
			return due[i].notif.NextDeliveryAttemptAt.Before(*due[j].notif.NextDeliveryAttemptAt)
		}
		return due[i].seq < due[j].seq
	})
	if limit > 0 && len(due) > limit {
		due = due[:limit]
	}
	out := make([]WebhookNotification, len(due))
	for i, rec := range due {
		out[i] = cloneWebhookNotif(rec.notif)
	}
	return out, nil
}

func (s *MemoryWebhookStore) ClaimDueNotifications(ctx context.Context, now time.Time, limit int, leaseUntil time.Time) ([]WebhookNotification, error) {
	if limit <= 0 {
		limit = 50
	}
	return s.ClaimDueNotificationsFair(ctx, now, limit, leaseUntil, WebhookFairClaimOptions{
		MaxPerSubscription: limit,
	})
}

func (s *MemoryWebhookStore) ClaimDueNotificationsFair(
	_ context.Context,
	now time.Time,
	limit int,
	leaseUntil time.Time,
	opts WebhookFairClaimOptions,
) ([]WebhookNotification, error) {
	if limit <= 0 {
		limit = 50
	}
	maxPerSub := opts.MaxPerSubscription
	if maxPerSub <= 0 {
		maxPerSub = limit
	}
	excluded := make(map[string]bool, len(opts.ExcludeSubscriptionIDs))
	for _, rawID := range opts.ExcludeSubscriptionIDs {
		if IsUUID(rawID) {
			excluded[CanonicalID(rawID)] = true
		}
	}

	s.mu.Lock()
	defer s.mu.Unlock()
	nowUTC := now.UTC()
	leaseUTC := leaseUntil.UTC()

	bySub := make(map[string][]notifRecord)
	for _, rec := range s.notifs {
		n := rec.notif
		if n.DeliveredAt != nil || n.DeliveryAttemptAbortedAt != nil || n.NextDeliveryAttemptAt == nil {
			continue
		}
		if excluded[n.WebhookSubscriptionID] {
			continue
		}
		if _, hasSub := s.subs[n.WebhookSubscriptionID]; !hasSub {
			continue
		}
		if !n.NextDeliveryAttemptAt.After(nowUTC) {
			bySub[n.WebhookSubscriptionID] = append(bySub[n.WebhookSubscriptionID], rec)
		}
	}

	type rankedCandidate struct {
		rec           notifRecord
		subRn         int
		prevDueAt     time.Time
		prevCreatedAt time.Time
	}
	var candidates []rankedCandidate
	for _, list := range bySub {
		sort.Slice(list, func(i, j int) bool {
			di := *list[i].notif.NextDeliveryAttemptAt
			dj := *list[j].notif.NextDeliveryAttemptAt
			if !di.Equal(dj) {
				return di.Before(dj)
			}
			if !list[i].notif.CreatedAt.Equal(list[j].notif.CreatedAt) {
				return list[i].notif.CreatedAt.Before(list[j].notif.CreatedAt)
			}
			return list[i].notif.ID < list[j].notif.ID
		})
		capSub := min(len(list), maxPerSub)
		for idx := 0; idx < capSub; idx++ {
			rec := list[idx]
			candidates = append(candidates, rankedCandidate{
				rec:           rec,
				subRn:         idx + 1,
				prevDueAt:     *rec.notif.NextDeliveryAttemptAt,
				prevCreatedAt: rec.notif.CreatedAt,
			})
		}
	}

	sort.Slice(candidates, func(i, j int) bool {
		if candidates[i].subRn != candidates[j].subRn {
			return candidates[i].subRn < candidates[j].subRn
		}
		if !candidates[i].prevDueAt.Equal(candidates[j].prevDueAt) {
			return candidates[i].prevDueAt.Before(candidates[j].prevDueAt)
		}
		if !candidates[i].prevCreatedAt.Equal(candidates[j].prevCreatedAt) {
			return candidates[i].prevCreatedAt.Before(candidates[j].prevCreatedAt)
		}
		return candidates[i].rec.notif.ID < candidates[j].rec.notif.ID
	})
	if len(candidates) > limit {
		candidates = candidates[:limit]
	}

	out := make([]WebhookNotification, len(candidates))
	for i, c := range candidates {
		rec := c.rec
		updated := rec.notif
		updated.NextDeliveryAttemptAt = cloneTimePtr(&leaseUTC)
		updated.UpdatedAt = nowUTC
		rec.notif = updated
		s.notifs[updated.ID] = rec
		out[i] = cloneWebhookNotif(updated)
	}
	return out, nil
}

func (s *MemoryWebhookStore) UpdateNotification(_ context.Context, id string, input WebhookNotificationUpdate) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	cid := CanonicalID(id)
	rec, ok := s.notifs[cid]
	if !ok {
		return nil
	}
	n := rec.notif
	if n.DeliveredAt != nil || n.DeliveryAttemptAbortedAt != nil {
		return nil
	}
	if input.DeliveredAt.Set {
		n.DeliveredAt = cloneTimePtr(input.DeliveredAt.Ptr())
	}
	if input.LastDeliveryAttemptAt.Set {
		n.LastDeliveryAttemptAt = cloneTimePtr(input.LastDeliveryAttemptAt.Ptr())
	}
	if input.NextDeliveryAttemptAt.Set {
		n.NextDeliveryAttemptAt = cloneTimePtr(input.NextDeliveryAttemptAt.Ptr())
	}
	if input.DeliveryAttemptCount != nil {
		n.DeliveryAttemptCount = *input.DeliveryAttemptCount
	}
	if input.DeliveryAttemptAbortedAt.Set {
		n.DeliveryAttemptAbortedAt = cloneTimePtr(input.DeliveryAttemptAbortedAt.Ptr())
	}
	n.UpdatedAt = time.Now().UTC()
	rec.notif = n
	s.notifs[cid] = rec
	return nil
}

// NewMemoryStores constructs an in-memory Stores bundle for testing and embedded hosts.
func NewMemoryStores() Stores {
	devices := NewMemoryDeviceStore()
	sms := NewMemorySmsStore()
	webhooks := NewMemoryWebhookStore()
	sms.devices = devices
	sms.webhooks = webhooks
	return Stores{
		Devices:  devices,
		Sms:      sms,
		Webhooks: webhooks,
	}
}

// MemoryStateStore is a goroutine-safe in-memory StateStore with per-key serialization
// and deep JSON-normalized value isolation so failed transactions or Read callbacks never mutate stored state.
type MemoryStateStore struct {
	mu    sync.Mutex
	locks map[string]*sync.Mutex
	data  map[string]map[string]any
}

func NewMemoryStateStore() *MemoryStateStore {
	return &MemoryStateStore{
		locks: make(map[string]*sync.Mutex),
		data:  make(map[string]map[string]any),
	}
}

func (s *MemoryStateStore) keyLock(key string) *sync.Mutex {
	s.mu.Lock()
	defer s.mu.Unlock()
	lk, ok := s.locks[key]
	if !ok {
		lk = &sync.Mutex{}
		s.locks[key] = lk
	}
	return lk
}

func cloneStateValue(v any) (any, error) {
	switch val := v.(type) {
	case nil, bool, string, json.Number:
		return val, nil
	case int:
		return json.Number(strconv.Itoa(val)), nil
	case int8:
		return json.Number(strconv.FormatInt(int64(val), 10)), nil
	case int16:
		return json.Number(strconv.FormatInt(int64(val), 10)), nil
	case int32:
		return json.Number(strconv.FormatInt(int64(val), 10)), nil
	case int64:
		return json.Number(strconv.FormatInt(val, 10)), nil
	case uint:
		return json.Number(strconv.FormatUint(uint64(val), 10)), nil
	case uint8:
		return json.Number(strconv.FormatUint(uint64(val), 10)), nil
	case uint16:
		return json.Number(strconv.FormatUint(uint64(val), 10)), nil
	case uint32:
		return json.Number(strconv.FormatUint(uint64(val), 10)), nil
	case uint64:
		return json.Number(strconv.FormatUint(val, 10)), nil
	case float64:
		if math.IsNaN(val) || math.IsInf(val, 0) {
			return nil, errors.New("json: unsupported float value")
		}
		return json.Number(strconv.FormatFloat(val, 'g', -1, 64)), nil
	case float32:
		f := float64(val)
		if math.IsNaN(f) || math.IsInf(f, 0) {
			return nil, errors.New("json: unsupported float value")
		}
		return json.Number(strconv.FormatFloat(f, 'g', -1, 32)), nil
	case map[string]any:
		return cloneStateMap(val)
	case []any:
		out := make([]any, len(val))
		for i, item := range val {
			c, err := cloneStateValue(item)
			if err != nil {
				return nil, err
			}
			out[i] = c
		}
		return out, nil
	case []string:
		out := make([]any, len(val))
		for i, item := range val {
			out[i] = item
		}
		return out, nil
	case []Scope:
		out := make([]any, len(val))
		for i, item := range val {
			out[i] = string(item)
		}
		return out, nil
	default:
		raw, err := marshalNoEscapeHTML(val)
		if err != nil {
			return nil, err
		}
		var decoded any
		dec := json.NewDecoder(bytes.NewReader(raw))
		dec.UseNumber()
		if err := dec.Decode(&decoded); err != nil {
			return nil, err
		}
		return decoded, nil
	}
}

func cloneStateMap(m map[string]any) (map[string]any, error) {
	if m == nil {
		return map[string]any{}, nil
	}
	out := make(map[string]any, len(m))
	for k, v := range m {
		c, err := cloneStateValue(v)
		if err != nil {
			return nil, err
		}
		out[k] = c
	}
	return out, nil
}

func (s *MemoryStateStore) snapshotMap(key string) (map[string]any, error) {
	s.mu.Lock()
	stored, ok := s.data[key]
	s.mu.Unlock()
	if !ok || len(stored) == 0 {
		return map[string]any{}, nil
	}
	return cloneStateMap(stored)
}

func (s *MemoryStateStore) Transact(_ context.Context, key string, mutate func(state map[string]any) error) error {
	lk := s.keyLock(key)
	lk.Lock()
	defer lk.Unlock()

	obj, err := s.snapshotMap(key)
	if err != nil {
		return err
	}
	if err := mutate(obj); err != nil {
		return err
	}
	committed, err := cloneStateMap(obj)
	if err != nil {
		return err
	}
	s.mu.Lock()
	s.data[key] = committed
	s.mu.Unlock()
	return nil
}

func (s *MemoryStateStore) Read(_ context.Context, key string, view func(state map[string]any) error) error {
	obj, err := s.snapshotMap(key)
	if err != nil {
		return err
	}
	return view(obj)
}
