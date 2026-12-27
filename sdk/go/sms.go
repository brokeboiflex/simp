package simp

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"
)

// SendSMSInput is the input to SendSMS / POST /devices/{id}/send-sms.
type SendSMSInput struct {
	DeviceID    string               `json:"deviceId,omitempty"`
	Message     string               `json:"message,omitempty"`
	Recipients  []string             `json:"recipients,omitempty"`
	SimNumber   *int                 `json:"simNumber,omitempty"`
	Subject     *string              `json:"subject,omitempty"`
	Attachments []MmsAttachmentInput `json:"attachments,omitempty"`
	Metadata    map[string]any       `json:"metadata,omitempty"`
	// Legacy aliases kept for older clients:
	SmsBody   string   `json:"smsBody,omitempty"`
	Receivers []string `json:"receivers,omitempty"`
}

// BulkSMSMessageInput is one entry inside SendBulkSMSInput.Messages.
type BulkSMSMessageInput struct {
	Message     string               `json:"message,omitempty"`
	Recipients  []string             `json:"recipients,omitempty"`
	SimNumber   *int                 `json:"simNumber,omitempty"`
	Subject     *string              `json:"subject,omitempty"`
	Attachments []MmsAttachmentInput `json:"attachments,omitempty"`
	Metadata    map[string]any       `json:"metadata,omitempty"`
	SmsBody     string               `json:"smsBody,omitempty"`
	Receivers   []string             `json:"receivers,omitempty"`
}

// SendBulkSMSInput is the input to SendBulkSMS / POST /devices/{id}/send-bulk-sms.
type SendBulkSMSInput struct {
	DeviceID        string                `json:"deviceId,omitempty"`
	MessageTemplate string                `json:"messageTemplate"`
	Messages        []BulkSMSMessageInput `json:"messages"`
}

// SendSMSResult is the wire result of send-sms and send-bulk-sms.
type SendSMSResult struct {
	SmsBatchID string          `json:"smsBatchId"`
	SmsIDs     []string        `json:"smsIds"`
	Fcm        FcmSendResponse `json:"fcm"`
}

// ReceiveSMSInput is the input to ReceiveSMS / POST /devices/{id}/receive-sms.
// ReceivedAtInMillis is a pointer so Unix epoch 0 is preserved rather than treated as omitted.
type ReceiveSMSInput struct {
	DeviceID           string               `json:"deviceId,omitempty"`
	SmsID              *string              `json:"smsId,omitempty"`
	Sender             string               `json:"sender"`
	Message            string               `json:"message,omitempty"`
	Subject            *string              `json:"subject,omitempty"`
	Attachments        []MmsAttachmentInput `json:"attachments,omitempty"`
	ReceivedAt         *string              `json:"receivedAt,omitempty"`
	ReceivedAtTime     *time.Time           `json:"-"`
	ReceivedAtInMillis *int64               `json:"receivedAtInMillis,omitempty"`
}

// UpdateSMSStatusInput is the input to UpdateSMSStatus / PATCH /devices/{id}/sms-status.
type UpdateSMSStatusInput struct {
	DeviceID            string  `json:"deviceId,omitempty"`
	SmsID               string  `json:"smsId"`
	SmsBatchID          *string `json:"smsBatchId,omitempty"`
	Status              string  `json:"status"`
	SentAtInMillis      *int64  `json:"sentAtInMillis,omitempty"`
	DeliveredAtInMillis *int64  `json:"deliveredAtInMillis,omitempty"`
	FailedAtInMillis    *int64  `json:"failedAtInMillis,omitempty"`
	ErrorCode           *string `json:"errorCode,omitempty"`
	ErrorMessage        *string `json:"errorMessage,omitempty"`
	OnlyIfPending       bool    `json:"-"`
}

// UpdateSMSStatusResult is the acknowledgement returned by UpdateSMSStatus.
type UpdateSMSStatusResult struct {
	Success bool   `json:"success"`
	Message string `json:"message"`
}

// SmsNotifyFunc enqueues a webhook notification for an SMS lifecycle transition.
type SmsNotifyFunc func(ctx context.Context, event, smsID string) error

var smsStatusRank = map[string]int{
	"pending":   0,
	"sent":      1,
	"delivered": 2,
	"failed":    2,
}

// SmsStatusRank returns the monotonic lifecycle rank of a normalized SMS status.
func SmsStatusRank(status string) (int, bool) {
	r, ok := smsStatusRank[status]
	return r, ok
}

func isTerminalSmsStatus(status string) bool {
	return status == "delivered" || status == "failed"
}

type keyedMutexEntry struct {
	mu   sync.Mutex
	refs int
}

type keyedMutex struct {
	mu      sync.Mutex
	entries map[string]*keyedMutexEntry
}

func (km *keyedMutex) lock(key string) func() {
	km.mu.Lock()
	if km.entries == nil {
		km.entries = make(map[string]*keyedMutexEntry)
	}
	e, ok := km.entries[key]
	if !ok {
		e = &keyedMutexEntry{}
		km.entries[key] = e
	}
	e.refs++
	km.mu.Unlock()

	e.mu.Lock()
	return func() {
		e.mu.Unlock()
		km.mu.Lock()
		e.refs--
		if e.refs == 0 {
			delete(km.entries, key)
		}
		km.mu.Unlock()
	}
}

var fallbackSmsDeviceLocks keyedMutex

var (
	inFlightSmsMu       sync.RWMutex
	activeDeviceSends   = make(map[string]int)
	inFlightDispatchSms = make(map[string]int)
)

// HasActiveSmsDispatch reports whether any outbound SMS/MMS dispatch is currently
// in flight in this process for deviceID.
func HasActiveSmsDispatch(deviceID string) bool {
	if deviceID == "" {
		return false
	}
	cid := CanonicalID(deviceID)
	inFlightSmsMu.RLock()
	n := activeDeviceSends[cid]
	inFlightSmsMu.RUnlock()
	return n > 0
}

// IsSmsDispatchInFlight reports whether smsID is currently owned by an active
// in-flight SendSMS / SendBulkSMS dispatch in this process.
func IsSmsDispatchInFlight(smsID string) bool {
	if smsID == "" {
		return false
	}
	cid := CanonicalID(smsID)
	inFlightSmsMu.RLock()
	n := inFlightDispatchSms[cid]
	inFlightSmsMu.RUnlock()
	return n > 0
}

// ComputeSmsBatchRollup inspects all sibling messages of an SmsBatch and returns
// the SmsBatchUpdate to apply (updating SuccessCount, FailureCount, and settling
// Status + CompletedAt once every sibling is settled).
func ComputeSmsBatchRollup(siblings []Sms, now time.Time) (SmsBatchUpdate, bool) {
	if len(siblings) == 0 {
		return SmsBatchUpdate{}, false
	}
	settledCount := 0
	successCount := 0
	failureCount := 0
	for _, sib := range siblings {
		st := strings.ToLower(strings.TrimSpace(sib.Status))
		isMMS := len(sib.Attachments) > 0
		switch {
		case st == "failed":
			failureCount++
			settledCount++
		case st == "delivered" || (isMMS && st == "sent"):
			successCount++
			settledCount++
		}
	}
	patch := SmsBatchUpdate{
		SuccessCount: &successCount,
		FailureCount: &failureCount,
	}
	if settledCount == len(siblings) {
		batchStatus := "completed"
		if failureCount == len(siblings) {
			batchStatus = "failed"
		}
		patch.Status = &batchStatus
		patch.CompletedAt = Some(now.UTC())
	}
	return patch, true
}

type preparedMessage struct {
	message     string
	recipients  []string
	simNumber   *int
	subject     *string
	attachments []DecodedAttachment
	hasMms      bool
	metadata    map[string]any
}

func prepareMessageEntry(
	msgText, legacyBody string,
	rawRecipients, legacyReceivers []string,
	simNumber *int,
	rawSubject *string,
	hasAttachmentsField bool,
	rawAttachments []MmsAttachmentInput,
	extraMeta map[string]any,
	label string,
) (preparedMessage, error) {
	message := msgText
	if message == "" {
		message = legacyBody
	}
	if message == "" && !hasAttachmentsField {
		return preparedMessage{}, BadRequest(label + "Message cannot be blank")
	}
	if !isValidTextString(message) {
		return preparedMessage{}, BadRequest(label + "message contains invalid characters")
	}
	recList := rawRecipients
	if len(recList) == 0 {
		recList = legacyReceivers
	}
	recipients, ok := NormalizeRecipients(recList)
	if !ok {
		return preparedMessage{}, BadRequest(label + "Invalid recipients")
	}
	for _, r := range recipients {
		if !isValidTextString(r) {
			return preparedMessage{}, BadRequest(label + "Invalid recipients")
		}
		if strings.ContainsAny(r, ",;") {
			return preparedMessage{}, BadRequest(label + "Each recipient must be one phone number; list them separately instead of joining with , or ;")
		}
	}
	var validSim *int
	if simNumber != nil {
		if *simNumber < 1 || *simNumber > MaxSimNumber {
			return preparedMessage{}, BadRequest(fmt.Sprintf("%ssimNumber must be an integer from 1 to %d", label, MaxSimNumber))
		}
		v := *simNumber
		validSim = &v
	}
	subject, err := ParseSubject(rawSubject, 1, label)
	if err != nil {
		return preparedMessage{}, err
	}
	if subject != nil && !hasAttachmentsField {
		return preparedMessage{}, BadRequest(label + "subject requires attachments")
	}
	var attachments []DecodedAttachment
	if hasAttachmentsField {
		attachments, err = DecodeAttachments(rawAttachments, 1, label)
		if err != nil {
			return preparedMessage{}, err
		}
	}
	if extraMeta != nil && hasInvalidTextValue(extraMeta) {
		return preparedMessage{}, BadRequest(label + "metadata contains invalid characters")
	}
	var metadata map[string]any
	if extraMeta != nil || validSim != nil {
		metadata = make(map[string]any)
		for k, v := range extraMeta {
			metadata[k] = v
		}
		if validSim != nil {
			metadata["simNumber"] = *validSim
		}
	}
	return preparedMessage{
		message:     message,
		recipients:  recipients,
		simNumber:   validSim,
		subject:     subject,
		attachments: attachments,
		hasMms:      hasAttachmentsField,
		metadata:    metadata,
	}, nil
}

func requireEnabledSmsDevice(ctx context.Context, devices DeviceStore, deviceID string) (*Device, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	dev, err := devices.GetByID(ctx, CanonicalID(deviceID))
	if err != nil {
		return nil, err
	}
	if dev == nil || !dev.Enabled {
		return nil, BadRequest("Device does not exist or is not enabled")
	}
	return dev, nil
}

func buildSmsDataPayload(
	smsID, smsBatchID, message string,
	simNumber *int,
	recipient string,
	subject *string,
	attachments []MmsAttachment,
) (string, error) {
	payload := map[string]any{
		"smsId":      smsID,
		"smsBatchId": smsBatchID,
		"message":    message,
		"recipients": []string{recipient},
		"smsBody":    message,
		"receivers":  []string{recipient},
	}
	if simNumber != nil {
		payload["simNumber"] = *simNumber
	}
	if subject != nil {
		payload["subject"] = *subject
	}
	if len(attachments) > 0 {
		payload["attachments"] = attachments
	}
	raw, err := marshalNoEscapeHTML(payload)
	if err != nil {
		return "", err
	}
	return string(raw), nil
}

type storageDispatchError struct {
	cause error
}

func (e *storageDispatchError) Error() string {
	if e != nil && e.cause != nil {
		return e.cause.Error()
	}
	return "SMS command storage dispatch failure"
}

func (e *storageDispatchError) Unwrap() error {
	if e == nil {
		return nil
	}
	return e.cause
}

type smsDispatchRetryHooks struct {
	prepareRetry func(ctx context.Context, candidateSmsIDs []string) (map[string]bool, error)
}

type smsDispatchRetryHooksKey struct{}

func queuePreparedMessages(
	ctx context.Context,
	devices DeviceStore,
	smsStore SmsStore,
	transport SmsTransport,
	notify SmsNotifyFunc,
	useAtomicWebhooks bool,
	device *Device,
	batchMessage *string,
	prepared []preparedMessage,
) (*SendSMSResult, error) {
	mediaPerEntry := make([][]MmsAttachment, len(prepared))
	for i, p := range prepared {
		if len(p.attachments) == 0 {
			continue
		}
		saved := make([]MmsAttachment, 0, len(p.attachments))
		for _, att := range p.attachments {
			m, err := smsStore.SaveMedia(ctx, NewMedia{
				DeviceID:    device.ID,
				ContentType: att.ContentType,
				Name:        att.Name,
				Data:        att.Data,
			})
			if err != nil {
				return nil, err
			}
			saved = append(saved, m)
		}
		mediaPerEntry[i] = saved
	}

	var allRecipients []string
	for _, p := range prepared {
		allRecipients = append(allRecipients, p.recipients...)
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	workCtx, cancelWork := context.WithTimeout(context.WithoutCancel(ctx), 2*time.Minute)
	defer cancelWork()

	devIDCanon := CanonicalID(device.ID)
	var extraGuardsMu sync.Mutex
	var extraGuardReleases []func()
	defer func() {
		extraGuardsMu.Lock()
		rels := extraGuardReleases
		extraGuardReleases = nil
		extraGuardsMu.Unlock()
		for i := len(rels) - 1; i >= 0; i-- {
			rels[i]()
		}
	}()
	if guardStore, ok := smsStore.(SmsDispatchGuardStore); ok {
		releaseGuard, gErr := guardStore.AcquireDispatchGuard(workCtx, devIDCanon)
		if gErr != nil {
			return nil, gErr
		}
		if releaseGuard != nil {
			defer releaseGuard()
		}
	}
	var trackedSmsIDs []string
	inFlightSmsMu.Lock()
	activeDeviceSends[devIDCanon]++
	inFlightSmsMu.Unlock()
	defer func() {
		inFlightSmsMu.Lock()
		if activeDeviceSends[devIDCanon] <= 1 {
			delete(activeDeviceSends, devIDCanon)
		} else {
			activeDeviceSends[devIDCanon]--
		}
		for _, id := range trackedSmsIDs {
			if inFlightDispatchSms[id] <= 1 {
				delete(inFlightDispatchSms, id)
			} else {
				inFlightDispatchSms[id]--
			}
		}
		inFlightSmsMu.Unlock()
	}()
	trackSmsIDs := func(ids ...string) {
		if len(ids) == 0 {
			return
		}
		inFlightSmsMu.Lock()
		for _, rawID := range ids {
			cid := CanonicalID(rawID)
			inFlightDispatchSms[cid]++
			trackedSmsIDs = append(trackedSmsIDs, cid)
		}
		inFlightSmsMu.Unlock()
	}

	type plannedSmsEntry struct {
		newSms    NewSms
		message   string
		simNumber *int
		recipient string
		subject   *string
		savedAtts []MmsAttachment
	}
	planned := make([]plannedSmsEntry, 0, len(allRecipients))
	nowReq := time.Now().UTC()
	for i, p := range prepared {
		var savedAtts []MmsAttachment
		if len(mediaPerEntry[i]) > 0 {
			savedAtts = mediaPerEntry[i]
		}
		for _, recipient := range p.recipients {
			msgCopy := p.message
			recCopy := recipient
			reqCopy := nowReq
			planned = append(planned, plannedSmsEntry{
				newSms: NewSms{
					DeviceID:    device.ID,
					Message:     &msgCopy,
					Subject:     p.subject,
					Attachments: savedAtts,
					Type:        "SENT",
					Recipient:   &recCopy,
					Status:      "pending",
					Metadata:    p.metadata,
					RequestedAt: &reqCopy,
				},
				message:   p.message,
				simNumber: p.simNumber,
				recipient: recipient,
				subject:   p.subject,
				savedAtts: savedAtts,
			})
		}
	}

	recCount := len(allRecipients)
	newBatch := NewSmsBatch{
		DeviceID:         device.ID,
		Message:          batchMessage,
		RecipientCount:   &recCount,
		RecipientPreview: GetRecipientsPreview(allRecipients),
	}

	fcmToken := ""
	if device.FcmToken != nil {
		fcmToken = *device.FcmToken
	}
	fcmMessages := make([]FcmMessage, 0, len(planned))
	smsIDs := make([]string, 0, len(planned))
	var batch *SmsBatch

	compensateInterruptedCreate := func(batchID string, createdSoFar []string, cause error) {
		failedAt := time.Now().UTC()
		errCode := "DISPATCH_INTERRUPTED"
		errMsg := "SMS dispatch was interrupted before command queueing completed"
		if cause != nil && strings.TrimSpace(cause.Error()) != "" {
			errMsg = cause.Error()
		}
		batchIDCanon := CanonicalID(batchID)
		atomicFailedEvent := ""
		if useAtomicWebhooks {
			atomicFailedEvent = WebhookEventMessageFailed
		}
		for _, createdID := range createdSoFar {
			webhooksEnqueued := false
			_, transitioned, uErr := transitionSMSStatus(workCtx, smsStore, AtomicSmsStatusParams{
				DeviceID:            devIDCanon,
				SmsID:               CanonicalID(createdID),
				RequestedBatchID:    &batchIDCanon,
				Status:              "failed",
				FailedAt:            &failedAt,
				ErrorCode:           &errCode,
				ErrorMessage:        &errMsg,
				OnlyIfPending:       true,
				AtomicWebhookEvent:  atomicFailedEvent,
				WebhooksEnqueuedOut: &webhooksEnqueued,
			})
			if uErr == nil && transitioned && !webhooksEnqueued && notify != nil {
				_ = notify(workCtx, WebhookEventMessageFailed, createdID)
			}
		}
		batchPatch := SmsBatchUpdate{
			Error: Some(errMsg),
		}
		if len(createdSoFar) == 0 {
			failedSt := "failed"
			zero := 0
			batchPatch.Status = &failedSt
			batchPatch.CompletedAt = Some(failedAt)
			batchPatch.SuccessCount = &zero
			batchPatch.FailureCount = &zero
		}
		_, _ = smsStore.UpdateBatch(workCtx, batchID, batchPatch)
	}

	if atomicCreator, ok := smsStore.(BatchWithMessagesCreator); ok {
		newMessages := make([]NewSms, len(planned))
		for i := range planned {
			newMessages[i] = planned[i].newSms
		}
		createdBatch, createdMsgs, err := atomicCreator.CreateBatchWithMessages(workCtx, newBatch, newMessages)
		if err != nil {
			return nil, err
		}
		batch = createdBatch
		createdIDs := make([]string, len(createdMsgs))
		for i := range createdMsgs {
			createdIDs[i] = createdMsgs[i].ID
		}
		trackSmsIDs(createdIDs...)
		for i := range createdMsgs {
			p := &planned[i]
			smsIDs = append(smsIDs, createdMsgs[i].ID)
			dataJSON, err := buildSmsDataPayload(
				createdMsgs[i].ID,
				batch.ID,
				p.message,
				p.simNumber,
				p.recipient,
				p.subject,
				p.savedAtts,
			)
			if err != nil {
				compensateInterruptedCreate(batch.ID, createdIDs, err)
				return nil, err
			}
			fcmMessages = append(fcmMessages, FcmMessage{
				Token: fcmToken,
				Data: map[string]string{
					"smsData": dataJSON,
				},
				Android: &FcmAndroidConfig{Priority: "high"},
			})
		}
	} else {
		createdBatch, err := smsStore.CreateBatch(workCtx, newBatch)
		if err != nil {
			return nil, err
		}
		batch = createdBatch
		for i := range planned {
			p := &planned[i]
			in := p.newSms
			in.SmsBatchID = &batch.ID
			created, err := smsStore.Create(workCtx, in)
			if err != nil {
				compensateInterruptedCreate(batch.ID, smsIDs, err)
				return nil, err
			}
			trackSmsIDs(created.ID)
			smsIDs = append(smsIDs, created.ID)

			dataJSON, err := buildSmsDataPayload(
				created.ID,
				batch.ID,
				p.message,
				p.simNumber,
				p.recipient,
				p.subject,
				p.savedAtts,
			)
			if err != nil {
				compensateInterruptedCreate(batch.ID, smsIDs, err)
				return nil, err
			}
			fcmMessages = append(fcmMessages, FcmMessage{
				Token: fcmToken,
				Data: map[string]string{
					"smsData": dataJSON,
				},
				Android: &FcmAndroidConfig{Priority: "high"},
			})
		}
	}

	retryHooks := &smsDispatchRetryHooks{
		prepareRetry: func(rCtx context.Context, candidateSmsIDs []string) (map[string]bool, error) {
			if guardStore, ok := smsStore.(SmsDispatchGuardStore); ok {
				rel, gErr := guardStore.AcquireDispatchGuard(rCtx, devIDCanon)
				if gErr != nil {
					return nil, gErr
				}
				if rel != nil {
					extraGuardsMu.Lock()
					extraGuardReleases = append(extraGuardReleases, rel)
					extraGuardsMu.Unlock()
				}
				active, hErr := guardStore.HasActiveDispatch(rCtx, devIDCanon)
				if hErr != nil {
					return nil, hErr
				}
				if !active {
					return nil, errors.New("failed to verify active SMS dispatch guard before retry")
				}
			}
			stillPending := make(map[string]bool, len(candidateSmsIDs))
			for _, rawID := range candidateSmsIDs {
				if !IsUUID(rawID) {
					continue
				}
				cid := CanonicalID(rawID)
				row, gErr := smsStore.GetByID(rCtx, cid)
				if gErr != nil {
					return nil, gErr
				}
				if row != nil && strings.EqualFold(strings.TrimSpace(row.Status), "pending") {
					stillPending[cid] = true
				}
			}
			return stillPending, nil
		},
	}
	transportCtx := context.WithValue(workCtx, smsDispatchRetryHooksKey{}, retryHooks)

	fcmResp, sendErr := transport.SendEach(transportCtx, fcmMessages, device.ID)
	var storageErr *storageDispatchError
	isStorageFault := false
	if sendErr != nil {
		var indetErr *IndeterminateDispatchError
		if errors.As(sendErr, &indetErr) {
			return nil, sendErr
		}
		if errors.As(sendErr, &storageErr) && storageErr != nil && storageErr.cause != nil {
			isStorageFault = true
			errMsg := "SMS dispatch was interrupted before command queueing completed"
			if trimmed := strings.TrimSpace(storageErr.cause.Error()); trimmed != "" {
				errMsg = trimmed
			}
			resps := make([]FcmResponseItem, len(fcmMessages))
			for i := range resps {
				resps[i] = FcmResponseItem{
					Success: false,
					Error: &FcmErrorInfo{
						Code:    "DISPATCH_INTERRUPTED",
						Message: errMsg,
					},
				}
			}
			fcmResp = FcmSendResponse{
				SuccessCount: 0,
				FailureCount: len(fcmMessages),
				Responses:    resps,
			}
		} else {
			errMsg := sendErr.Error()
			resps := make([]FcmResponseItem, len(fcmMessages))
			for i := range resps {
				resps[i] = FcmResponseItem{
					Success: false,
					Error:   &FcmErrorInfo{Message: errMsg},
				}
			}
			fcmResp = FcmSendResponse{
				SuccessCount: 0,
				FailureCount: len(fcmMessages),
				Responses:    resps,
			}
		}
	}

	failedAt := time.Now().UTC()
	batchIDCanon := CanonicalID(batch.ID)
	atomicFailedEvent := ""
	if useAtomicWebhooks {
		atomicFailedEvent = WebhookEventMessageFailed
	}
	var firstTransitionErr error
	for i, smsID := range smsIDs {
		if i < len(fcmResp.Responses) && fcmResp.Responses[i].Success {
			continue
		}
		var errCode *string
		errMsg := "Dispatch failed"
		if i < len(fcmResp.Responses) && fcmResp.Responses[i].Error != nil {
			if fcmResp.Responses[i].Error.Code != "" {
				codeCopy := fcmResp.Responses[i].Error.Code
				errCode = &codeCopy
			}
			if fcmResp.Responses[i].Error.Message != "" {
				errMsg = fcmResp.Responses[i].Error.Message
			}
		}
		webhooksEnqueued := false
		_, transitioned, uErr := transitionSMSStatus(workCtx, smsStore, AtomicSmsStatusParams{
			DeviceID:            devIDCanon,
			SmsID:               CanonicalID(smsID),
			RequestedBatchID:    &batchIDCanon,
			Status:              "failed",
			FailedAt:            &failedAt,
			ErrorCode:           errCode,
			ErrorMessage:        &errMsg,
			OnlyIfPending:       true,
			AtomicWebhookEvent:  atomicFailedEvent,
			WebhooksEnqueuedOut: &webhooksEnqueued,
		})
		if uErr != nil {
			if firstTransitionErr == nil {
				firstTransitionErr = uErr
			}
			continue
		}
		if transitioned && !webhooksEnqueued && notify != nil {
			_ = notify(workCtx, WebhookEventMessageFailed, smsID)
		}
	}

	if fcmResp.SuccessCount == 0 {
		firstErr := "Dispatch failed"
		if len(fcmResp.Responses) > 0 && fcmResp.Responses[0].Error != nil && fcmResp.Responses[0].Error.Message != "" {
			firstErr = fcmResp.Responses[0].Error.Message
		}
		_, _ = smsStore.UpdateBatch(workCtx, batch.ID, SmsBatchUpdate{
			Error: Some(firstErr),
		})
		if isStorageFault {
			return nil, storageErr.cause
		}
		if firstTransitionErr != nil {
			return nil, firstTransitionErr
		}
		return nil, BadRequest("Failed to send SMS")
	}

	if incErr := devices.IncrementSentCount(workCtx, device.ID, fcmResp.SuccessCount); incErr != nil {
		time.Sleep(20 * time.Millisecond)
		_ = devices.IncrementSentCount(workCtx, device.ID, fcmResp.SuccessCount)
	}
	if firstTransitionErr != nil {
		return nil, firstTransitionErr
	}

	return &SendSMSResult{
		SmsBatchID: batch.ID,
		SmsIDs:     smsIDs,
		Fcm:        fcmResp,
	}, nil
}

// SendSMS validates and dispatches an SMS or MMS to one or more recipients.
func SendSMS(
	ctx context.Context,
	devices DeviceStore,
	smsStore SmsStore,
	transport SmsTransport,
	notify SmsNotifyFunc,
	input SendSMSInput,
) (*SendSMSResult, error) {
	return sendSMSInternal(ctx, devices, smsStore, transport, notify, false, input)
}

func sendSMSInternal(
	ctx context.Context,
	devices DeviceStore,
	smsStore SmsStore,
	transport SmsTransport,
	notify SmsNotifyFunc,
	useAtomicWebhooks bool,
	input SendSMSInput,
) (*SendSMSResult, error) {
	dev, err := requireEnabledSmsDevice(ctx, devices, input.DeviceID)
	if err != nil {
		return nil, err
	}
	hasAttachments := input.Attachments != nil
	if hasAttachments && (transport == nil || !transport.SupportsMMS()) {
		return nil, BadRequest("MMS needs a host with the SIMP command transport")
	}
	prep, err := prepareMessageEntry(
		input.Message,
		input.SmsBody,
		input.Recipients,
		input.Receivers,
		input.SimNumber,
		input.Subject,
		hasAttachments,
		input.Attachments,
		input.Metadata,
		"",
	)
	if err != nil {
		return nil, err
	}
	batchMsg := prep.message
	return queuePreparedMessages(ctx, devices, smsStore, transport, notify, useAtomicWebhooks, dev, &batchMsg, []preparedMessage{prep})
}

// SendBulkSMS validates every message entry upfront before persisting any batch or SMS rows.
// MMS fields (subject, attachments) are rejected with 400 Bad Request.
func SendBulkSMS(
	ctx context.Context,
	devices DeviceStore,
	smsStore SmsStore,
	transport SmsTransport,
	notify SmsNotifyFunc,
	input SendBulkSMSInput,
) (*SendSMSResult, error) {
	return sendBulkSMSInternal(ctx, devices, smsStore, transport, notify, false, input)
}

func sendBulkSMSInternal(
	ctx context.Context,
	devices DeviceStore,
	smsStore SmsStore,
	transport SmsTransport,
	notify SmsNotifyFunc,
	useAtomicWebhooks bool,
	input SendBulkSMSInput,
) (*SendSMSResult, error) {
	dev, err := requireEnabledSmsDevice(ctx, devices, input.DeviceID)
	if err != nil {
		return nil, err
	}
	if len(input.Messages) == 0 {
		return nil, BadRequest("Invalid message list")
	}
	if !isValidTextString(input.MessageTemplate) {
		return nil, BadRequest("messageTemplate contains invalid characters")
	}
	prepared := make([]preparedMessage, 0, len(input.Messages))
	for i, entry := range input.Messages {
		label := fmt.Sprintf("messages[%d]: ", i)
		if entry.Subject != nil || entry.Attachments != nil {
			return nil, BadRequest(label + "send-bulk-sms sends SMS only; send an MMS with send-sms")
		}
		prep, err := prepareMessageEntry(
			entry.Message,
			entry.SmsBody,
			entry.Recipients,
			entry.Receivers,
			entry.SimNumber,
			nil,
			false,
			nil,
			entry.Metadata,
			label,
		)
		if err != nil {
			return nil, err
		}
		prepared = append(prepared, prep)
	}
	tpl := input.MessageTemplate
	return queuePreparedMessages(ctx, devices, smsStore, transport, notify, useAtomicWebhooks, dev, &tpl, prepared)
}

const (
	// RFC 3339 and PostgreSQL timestamptz-safe UTC bounds:
	// 0001-01-01T00:00:00.000Z .. 9999-12-31T23:59:59.999Z.
	minValidTimestampMillis int64 = -62135596800000
	maxValidTimestampMillis int64 = 253402300799999
)

func parseTimestampMillis(ms int64, errMsg string) (time.Time, error) {
	if ms < minValidTimestampMillis || ms > maxValidTimestampMillis {
		return time.Time{}, BadRequest(errMsg)
	}
	return time.UnixMilli(ms).UTC(), nil
}

func validateTimestampTime(t time.Time, errMsg string) (time.Time, error) {
	utc := t.UTC()
	if y := utc.Year(); y < 1 || y > 9999 {
		return time.Time{}, BadRequest(errMsg)
	}
	return utc, nil
}

func parseISO8601(s string) (time.Time, error) {
	if t, err := time.Parse(time.RFC3339Nano, s); err == nil {
		return validateTimestampTime(t, "Invalid receivedAt")
	}
	if t, err := time.Parse(time.RFC3339, s); err == nil {
		return validateTimestampTime(t, "Invalid receivedAt")
	}
	return time.Time{}, BadRequest("Invalid receivedAt")
}

const (
	maxUncertainInboundEntries = 2048
	uncertainInboundTTL        = 120 * time.Second
)

type uncertainInboundEntry struct {
	smsID      string
	receivedAt time.Time
	expiresAt  time.Time
}

var (
	uncertainInboundMu       sync.Mutex
	uncertainInboundIDs      = make(map[string]uncertainInboundEntry)
	uncertainCommittedSmsIDs = make(map[string]time.Time)
	pendingInboundWebhooks   = make(map[string]time.Time)
	pendingStatusWebhooks    = make(map[string]time.Time)
)

func buildInboundFingerprint(
	smsStore SmsStore,
	targetDev string,
	sender string,
	message string,
	subject *string,
	hasExplicitTimestamp bool,
	receivedAt time.Time,
	decoded []DecodedAttachment,
) string {
	var b strings.Builder
	fmt.Fprintf(&b, "%p|%s|%d:%s|%d:%s|", smsStore, targetDev, len(sender), sender, len(message), message)
	if subject != nil {
		fmt.Fprintf(&b, "1:%d:%s|", len(*subject), *subject)
	} else {
		b.WriteString("0:|")
	}
	if hasExplicitTimestamp {
		fmt.Fprintf(&b, "ts:%d|", receivedAt.UTC().UnixNano())
	} else {
		b.WriteString("nots|")
	}
	fmt.Fprintf(&b, "atts:%d", len(decoded))
	for _, att := range decoded {
		nameStr := ""
		hasName := 0
		if att.Name != nil {
			hasName = 1
			nameStr = *att.Name
		}
		sum := sha256.Sum256(att.Data)
		fmt.Fprintf(&b, "|%s:%d:%d:%s:%d:%x", att.ContentType, hasName, len(nameStr), nameStr, len(att.Data), sum[:8])
	}
	return b.String()
}

func lookupUncertainInbound(fp string) (uncertainInboundEntry, bool) {
	if fp == "" {
		return uncertainInboundEntry{}, false
	}
	now := time.Now()
	uncertainInboundMu.Lock()
	defer uncertainInboundMu.Unlock()
	entry, ok := uncertainInboundIDs[fp]
	if !ok {
		return uncertainInboundEntry{}, false
	}
	if !now.Before(entry.expiresAt) {
		delete(uncertainInboundIDs, fp)
		return uncertainInboundEntry{}, false
	}
	return entry, true
}

func stashUncertainInbound(fp, smsID string, receivedAt time.Time) {
	if fp == "" || smsID == "" {
		return
	}
	now := time.Now()
	uncertainInboundMu.Lock()
	defer uncertainInboundMu.Unlock()
	if _, exists := uncertainInboundIDs[fp]; !exists && len(uncertainInboundIDs) >= maxUncertainInboundEntries {
		var oldestKey string
		var oldestExp time.Time
		for k, v := range uncertainInboundIDs {
			if !now.Before(v.expiresAt) {
				delete(uncertainInboundIDs, k)
				continue
			}
			if oldestKey == "" || v.expiresAt.Before(oldestExp) {
				oldestKey = k
				oldestExp = v.expiresAt
			}
		}
		if len(uncertainInboundIDs) >= maxUncertainInboundEntries && oldestKey != "" {
			delete(uncertainInboundIDs, oldestKey)
		}
	}
	uncertainInboundIDs[fp] = uncertainInboundEntry{
		smsID:      CanonicalID(smsID),
		receivedAt: receivedAt.UTC(),
		expiresAt:  now.Add(uncertainInboundTTL),
	}
}

func clearUncertainInbound(fp string) {
	if fp == "" {
		return
	}
	uncertainInboundMu.Lock()
	delete(uncertainInboundIDs, fp)
	uncertainInboundMu.Unlock()
}

func pruneExpiredWebhookRetryMapLocked(m map[string]time.Time, now time.Time) {
	if len(m) < maxUncertainInboundEntries {
		return
	}
	var oldestKey string
	var oldestExp time.Time
	for k, exp := range m {
		if !now.Before(exp) {
			delete(m, k)
			continue
		}
		if oldestKey == "" || exp.Before(oldestExp) {
			oldestKey = k
			oldestExp = exp
		}
	}
	if len(m) >= maxUncertainInboundEntries && oldestKey != "" {
		delete(m, oldestKey)
	}
}

func markPendingInboundWebhook(smsID string) {
	cid := CanonicalID(smsID)
	now := time.Now()
	uncertainInboundMu.Lock()
	pruneExpiredWebhookRetryMapLocked(pendingInboundWebhooks, now)
	pendingInboundWebhooks[cid] = now.Add(uncertainInboundTTL)
	uncertainInboundMu.Unlock()
}

func hasPendingInboundWebhook(smsID string) bool {
	cid := CanonicalID(smsID)
	now := time.Now()
	uncertainInboundMu.Lock()
	defer uncertainInboundMu.Unlock()
	exp, ok := pendingInboundWebhooks[cid]
	if !ok {
		return false
	}
	if !now.Before(exp) {
		delete(pendingInboundWebhooks, cid)
		return false
	}
	return true
}

func clearPendingInboundWebhook(smsID string) {
	cid := CanonicalID(smsID)
	uncertainInboundMu.Lock()
	delete(pendingInboundWebhooks, cid)
	uncertainInboundMu.Unlock()
}

func markUncertainCommittedSmsID(smsID string) {
	if smsID == "" {
		return
	}
	cid := CanonicalID(smsID)
	now := time.Now()
	uncertainInboundMu.Lock()
	pruneExpiredWebhookRetryMapLocked(uncertainCommittedSmsIDs, now)
	uncertainCommittedSmsIDs[cid] = now.Add(uncertainInboundTTL)
	uncertainInboundMu.Unlock()
}

func consumeUncertainCommittedSmsID(smsID string) bool {
	if smsID == "" {
		return false
	}
	cid := CanonicalID(smsID)
	now := time.Now()
	uncertainInboundMu.Lock()
	defer uncertainInboundMu.Unlock()
	exp, ok := uncertainCommittedSmsIDs[cid]
	if !ok {
		return false
	}
	delete(uncertainCommittedSmsIDs, cid)
	return now.Before(exp)
}

func markPendingStatusWebhook(smsID, event string) {
	key := CanonicalID(smsID) + "|" + event
	now := time.Now()
	uncertainInboundMu.Lock()
	pruneExpiredWebhookRetryMapLocked(pendingStatusWebhooks, now)
	pendingStatusWebhooks[key] = now.Add(uncertainInboundTTL)
	uncertainInboundMu.Unlock()
}

func hasPendingStatusWebhook(smsID, event string) bool {
	key := CanonicalID(smsID) + "|" + event
	now := time.Now()
	uncertainInboundMu.Lock()
	defer uncertainInboundMu.Unlock()
	exp, ok := pendingStatusWebhooks[key]
	if !ok {
		return false
	}
	if !now.Before(exp) {
		delete(pendingStatusWebhooks, key)
		return false
	}
	return true
}

func clearPendingStatusWebhook(smsID, event string) {
	key := CanonicalID(smsID) + "|" + event
	uncertainInboundMu.Lock()
	delete(pendingStatusWebhooks, key)
	uncertainInboundMu.Unlock()
}

func sameSmsAttachmentMeta(a, b []MmsAttachment) bool {
	if len(a) == 0 && len(b) == 0 {
		return true
	}
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		nameA := ""
		if a[i].Name != nil {
			nameA = *a[i].Name
		}
		nameB := ""
		if b[i].Name != nil {
			nameB = *b[i].Name
		}
		if a[i].ContentType != b[i].ContentType ||
			(a[i].Name == nil) != (b[i].Name == nil) ||
			nameA != nameB ||
			a[i].Size != b[i].Size {
			return false
		}
	}
	return true
}

// ReceiveSMS records an inbound SMS or MMS reported by a handset.
func ReceiveSMS(
	ctx context.Context,
	devices DeviceStore,
	smsStore SmsStore,
	notify SmsNotifyFunc,
	input ReceiveSMSInput,
) (*Sms, error) {
	sms, _, err := receiveSMSInternal(ctx, devices, smsStore, notify, false, input)
	return sms, err
}

func receiveSMSInternal(
	ctx context.Context,
	devices DeviceStore,
	smsStore SmsStore,
	notify SmsNotifyFunc,
	useAtomicWebhooks bool,
	input ReceiveSMSInput,
) (*Sms, bool, error) {
	if !IsUUID(input.DeviceID) {
		return nil, false, BadRequest("Invalid device id")
	}
	if input.SmsID != nil && !IsUUID(*input.SmsID) {
		return nil, false, BadRequest("Invalid smsId")
	}
	if strings.TrimSpace(input.Sender) == "" {
		return nil, false, BadRequest("Sender is required")
	}
	if !isValidTextString(input.Sender) {
		return nil, false, BadRequest("sender contains invalid characters")
	}
	hasAttachments := len(input.Attachments) > 0
	if input.Message == "" && !hasAttachments {
		return nil, false, BadRequest("Message is required")
	}
	if !isValidTextString(input.Message) {
		return nil, false, BadRequest("message contains invalid characters")
	}
	subject, err := ParseSubject(input.Subject, 0, "")
	if err != nil {
		return nil, false, err
	}
	var decoded []DecodedAttachment
	if input.Attachments != nil {
		decoded, err = DecodeAttachments(input.Attachments, 0, "")
		if err != nil {
			return nil, false, err
		}
	}

	hasExplicitTimestamp := false
	var receivedAt time.Time
	switch {
	case input.ReceivedAtInMillis != nil:
		receivedAt, err = parseTimestampMillis(*input.ReceivedAtInMillis, "Invalid receivedAt")
		if err != nil {
			return nil, false, err
		}
		hasExplicitTimestamp = true
	case input.ReceivedAtTime != nil:
		receivedAt, err = validateTimestampTime(*input.ReceivedAtTime, "Invalid receivedAt")
		if err != nil {
			return nil, false, err
		}
		hasExplicitTimestamp = true
	case input.ReceivedAt != nil:
		receivedAt, err = parseISO8601(*input.ReceivedAt)
		if err != nil {
			return nil, false, err
		}
		hasExplicitTimestamp = true
	default:
		receivedAt = time.Now().UTC()
	}

	if err := ctx.Err(); err != nil {
		return nil, false, err
	}
	workCtx, cancelWork := context.WithTimeout(context.WithoutCancel(ctx), 30*time.Second)
	defer cancelWork()

	targetDev := CanonicalID(input.DeviceID)
	explicitSmsID := input.SmsID != nil
	reusedUncertain := false
	var effectiveSmsID string
	var fp string
	if explicitSmsID {
		effectiveSmsID = CanonicalID(*input.SmsID)
	} else {
		fp = buildInboundFingerprint(smsStore, targetDev, input.Sender, input.Message, subject, hasExplicitTimestamp, receivedAt, decoded)
		if entry, ok := lookupUncertainInbound(fp); ok {
			effectiveSmsID = entry.smsID
			if !hasExplicitTimestamp {
				receivedAt = entry.receivedAt
			}
			reusedUncertain = true
		} else {
			effectiveSmsID = NewUUID()
		}
	}

	if len(decoded) > 0 && (explicitSmsID || reusedUncertain) {
		existing, gErr := smsStore.GetByID(workCtx, effectiveSmsID)
		if gErr == nil && existing != nil {
			dev, dErr := devices.GetByID(workCtx, targetDev)
			if dErr != nil {
				return nil, false, dErr
			}
			if dev == nil {
				return nil, false, NotFound("Device not found")
			}
			if CanonicalID(existing.DeviceID) != targetDev || !strings.EqualFold(existing.Type, "RECEIVED") {
				clearUncertainInbound(fp)
				return nil, false, Conflict("smsId already exists")
			}
			if !useAtomicWebhooks && notify != nil && hasPendingInboundWebhook(existing.ID) {
				if nErr := notify(workCtx, WebhookEventMessageReceived, existing.ID); nErr != nil {
					return nil, false, nErr
				}
				clearPendingInboundWebhook(existing.ID)
			}
			clearUncertainInbound(fp)
			return existing, consumeUncertainCommittedSmsID(existing.ID), nil
		}
	}

	var saved []MmsAttachment
	if len(decoded) > 0 {
		dev, dErr := devices.GetByID(workCtx, targetDev)
		if dErr != nil {
			return nil, false, dErr
		}
		if dev == nil {
			return nil, false, NotFound("Device not found")
		}
		saved = make([]MmsAttachment, 0, len(decoded))
		for _, att := range decoded {
			m, sErr := smsStore.SaveMedia(workCtx, NewMedia{
				DeviceID:    dev.ID,
				ContentType: att.ContentType,
				Name:        att.Name,
				Data:        att.Data,
			})
			if sErr != nil {
				return nil, false, sErr
			}
			saved = append(saved, m)
		}
	}

	var inboundStore InboundSmsTransactionalStore
	if ib, ok := smsStore.(InboundSmsTransactionalStore); ok {
		if memSms, isMem := smsStore.(*MemorySmsStore); isMem {
			if memSms.devices != nil && DeviceStore(memSms.devices) == devices {
				inboundStore = ib
			}
		} else {
			inboundStore = ib
		}
	}

	if inboundStore != nil {
		atomicEvent := ""
		if useAtomicWebhooks {
			atomicEvent = WebhookEventMessageReceived
		}
		params := ReceiveInboundSmsParams{
			ID:                     effectiveSmsID,
			ExplicitSmsID:          explicitSmsID,
			DeduplicateByTimestamp: hasExplicitTimestamp,
			DeviceID:               targetDev,
			Sender:                 input.Sender,
			Message:                input.Message,
			Subject:                subject,
			Attachments:            saved,
			ReceivedAt:             receivedAt,
			AtomicWebhookEvent:     atomicEvent,
		}

		deliverNonAtomicIfNeeded := func(sms *Sms, wasCreated bool) error {
			if sms == nil || notify == nil {
				return nil
			}
			if wasCreated || hasPendingInboundWebhook(sms.ID) {
				if nErr := notify(workCtx, WebhookEventMessageReceived, sms.ID); nErr != nil {
					markPendingInboundWebhook(sms.ID)
					markUncertainCommittedSmsID(sms.ID)
					if fp != "" {
						stashUncertainInbound(fp, effectiveSmsID, receivedAt)
					}
					return nErr
				}
				clearPendingInboundWebhook(sms.ID)
			}
			return nil
		}

		verifyCommittedByID := func() (*Sms, error) {
			existing, gErr := smsStore.GetByID(workCtx, effectiveSmsID)
			if gErr != nil {
				time.Sleep(15 * time.Millisecond)
				existing, gErr = smsStore.GetByID(workCtx, effectiveSmsID)
			}
			if gErr != nil {
				return nil, gErr
			}
			if existing != nil {
				if CanonicalID(existing.DeviceID) != targetDev || !strings.EqualFold(existing.Type, "RECEIVED") {
					return nil, Conflict("smsId already exists")
				}
			}
			return existing, nil
		}

		outcome, err := inboundStore.ReceiveInboundSMS(workCtx, params)
		if err == nil {
			if !outcome.WebhooksEnqueued {
				if nErr := deliverNonAtomicIfNeeded(outcome.Sms, outcome.Created); nErr != nil {
					return nil, false, nErr
				}
			}
			clearUncertainInbound(fp)
			unreported := consumeUncertainCommittedSmsID(outcome.Sms.ID)
			return outcome.Sms, outcome.Created || unreported, nil
		}

		var httpErr *HttpError
		if errors.As(err, &httpErr) {
			clearUncertainInbound(fp)
			return nil, false, err
		}
		markUncertainCommittedSmsID(effectiveSmsID)
		if fp != "" {
			stashUncertainInbound(fp, effectiveSmsID, receivedAt)
		}

		existing, gErr := verifyCommittedByID()
		if gErr == nil && existing != nil {
			if !useAtomicWebhooks {
				if nErr := deliverNonAtomicIfNeeded(existing, true); nErr != nil {
					return nil, false, nErr
				}
			}
			clearUncertainInbound(fp)
			unreported := consumeUncertainCommittedSmsID(existing.ID)
			return existing, !reusedUncertain || unreported, nil
		}
		if gErr != nil {
			var gHttpErr *HttpError
			if errors.As(gErr, &gHttpErr) {
				clearUncertainInbound(fp)
				consumeUncertainCommittedSmsID(effectiveSmsID)
				return nil, false, gErr
			}
			return nil, false, err
		}

		// First ReceiveInboundSMS rolled back before COMMIT: clear uncertain marker and retry once with effectiveSmsID.
		consumeUncertainCommittedSmsID(effectiveSmsID)
		outcome2, err2 := inboundStore.ReceiveInboundSMS(workCtx, params)
		if err2 == nil {
			if !outcome2.WebhooksEnqueued {
				if nErr := deliverNonAtomicIfNeeded(outcome2.Sms, outcome2.Created); nErr != nil {
					return nil, false, nErr
				}
			}
			clearUncertainInbound(fp)
			unreported := consumeUncertainCommittedSmsID(outcome2.Sms.ID)
			return outcome2.Sms, outcome2.Created || unreported, nil
		}
		if errors.As(err2, &httpErr) {
			clearUncertainInbound(fp)
			return nil, false, err2
		}
		markUncertainCommittedSmsID(effectiveSmsID)
		if existing2, gErr2 := verifyCommittedByID(); gErr2 == nil && existing2 != nil {
			if !useAtomicWebhooks {
				if nErr := deliverNonAtomicIfNeeded(existing2, true); nErr != nil {
					return nil, false, nErr
				}
			}
			clearUncertainInbound(fp)
			consumeUncertainCommittedSmsID(existing2.ID)
			return existing2, true, nil
		} else if gErr2 != nil {
			var gHttpErr2 *HttpError
			if errors.As(gErr2, &gHttpErr2) {
				clearUncertainInbound(fp)
				consumeUncertainCommittedSmsID(effectiveSmsID)
				return nil, false, gErr2
			}
		}
		return nil, false, err2
	}

	// Fallback path for SmsStore implementations without InboundSmsTransactionalStore.
	unlock := fallbackSmsDeviceLocks.lock(targetDev)
	defer unlock()

	dev, err := devices.GetByID(workCtx, targetDev)
	if err != nil {
		return nil, false, err
	}
	if dev == nil {
		return nil, false, NotFound("Device not found")
	}

	existing, err := smsStore.GetByID(workCtx, effectiveSmsID)
	if err != nil {
		if fp != "" {
			stashUncertainInbound(fp, effectiveSmsID, receivedAt)
		}
		return nil, false, err
	}
	if existing != nil {
		if CanonicalID(existing.DeviceID) != targetDev || !strings.EqualFold(existing.Type, "RECEIVED") {
			clearUncertainInbound(fp)
			return nil, false, Conflict("smsId already exists")
		}
		if notify != nil && hasPendingInboundWebhook(existing.ID) {
			if nErr := notify(workCtx, WebhookEventMessageReceived, existing.ID); nErr != nil {
				return nil, false, nErr
			}
			clearPendingInboundWebhook(existing.ID)
		}
		clearUncertainInbound(fp)
		return existing, consumeUncertainCommittedSmsID(existing.ID), nil
	}

	if !explicitSmsID && hasExplicitTimestamp {
		page, lErr := smsStore.ListByDevice(workCtx, targetDev, ListSmsOptions{
			Type:  "received",
			Page:  1,
			Limit: 200,
		})
		if lErr != nil {
			return nil, false, lErr
		}
		wantSubj := ""
		if subject != nil {
			wantSubj = *subject
		}
		recAtUTC := receivedAt.UTC()
		for i := range page.Data {
			m := &page.Data[i]
			if m.ReceivedAt == nil || !m.ReceivedAt.UTC().Equal(recAtUTC) {
				continue
			}
			gotSender := ""
			if m.Sender != nil {
				gotSender = *m.Sender
			}
			gotMsg := ""
			if m.Message != nil {
				gotMsg = *m.Message
			}
			gotSubj := ""
			if m.Subject != nil {
				gotSubj = *m.Subject
			}
			if gotSender == input.Sender && gotMsg == input.Message && gotSubj == wantSubj && sameSmsAttachmentMeta(m.Attachments, saved) {
				matched := *m
				if notify != nil && hasPendingInboundWebhook(matched.ID) {
					if nErr := notify(workCtx, WebhookEventMessageReceived, matched.ID); nErr != nil {
						return nil, false, nErr
					}
					clearPendingInboundWebhook(matched.ID)
				}
				clearUncertainInbound(fp)
				return &matched, consumeUncertainCommittedSmsID(matched.ID), nil
			}
		}
	}

	msg := input.Message
	sender := input.Sender
	created, err := smsStore.Create(workCtx, NewSms{
		ID:          &effectiveSmsID,
		DeviceID:    dev.ID,
		Message:     &msg,
		Subject:     subject,
		Attachments: saved,
		Type:        "RECEIVED",
		Status:      "received",
		Sender:      &sender,
		ReceivedAt:  &receivedAt,
	})
	if err != nil {
		var httpErr *HttpError
		if !errors.As(err, &httpErr) {
			markUncertainCommittedSmsID(effectiveSmsID)
			if fp != "" {
				stashUncertainInbound(fp, effectiveSmsID, receivedAt)
			}
		}
		return nil, false, err
	}
	if err := devices.IncrementReceivedCount(workCtx, dev.ID, 1); err != nil {
		markUncertainCommittedSmsID(created.ID)
		if notify != nil {
			markPendingInboundWebhook(created.ID)
		}
		if fp != "" {
			stashUncertainInbound(fp, effectiveSmsID, receivedAt)
		}
		return nil, false, err
	}
	if notify != nil {
		if err := notify(workCtx, WebhookEventMessageReceived, created.ID); err != nil {
			markUncertainCommittedSmsID(created.ID)
			markPendingInboundWebhook(created.ID)
			if fp != "" {
				stashUncertainInbound(fp, effectiveSmsID, receivedAt)
			}
			return nil, false, err
		}
	}
	clearPendingInboundWebhook(created.ID)
	consumeUncertainCommittedSmsID(created.ID)
	clearUncertainInbound(fp)
	return created, true, nil
}

func buildSmsTransitionPatch(params AtomicSmsStatusParams) SmsUpdate {
	st := params.Status
	patch := SmsUpdate{Status: &st}
	switch params.Status {
	case "sent":
		if params.SentAt != nil {
			patch.SentAt = Some(*params.SentAt)
		}
	case "delivered":
		if params.DeliveredAt != nil {
			patch.DeliveredAt = Some(*params.DeliveredAt)
		}
	case "failed":
		if params.FailedAt != nil {
			patch.FailedAt = Some(*params.FailedAt)
			if params.ErrorCode != nil {
				patch.ErrorCode = Some(*params.ErrorCode)
			} else {
				patch.ErrorCode = Null[string]()
			}
			if params.ErrorMessage != nil {
				patch.ErrorMessage = Some(*params.ErrorMessage)
			} else {
				patch.ErrorMessage = Some("Unknown error")
			}
		} else {
			if params.ErrorCode != nil {
				patch.ErrorCode = Some(*params.ErrorCode)
			}
			if params.ErrorMessage != nil {
				patch.ErrorMessage = Some(*params.ErrorMessage)
			}
		}
	}
	return patch
}

func fallbackTransitionSMSStatus(ctx context.Context, smsStore SmsStore, params AtomicSmsStatusParams) (*Sms, bool, error) {
	unlock := fallbackSmsDeviceLocks.lock(params.DeviceID)
	defer unlock()

	existing, err := smsStore.GetByID(ctx, params.SmsID)
	if err != nil {
		return nil, false, err
	}
	if existing == nil {
		return nil, false, NotFound("SMS not found")
	}
	if CanonicalID(existing.DeviceID) != params.DeviceID {
		return nil, false, Forbidden("SMS does not belong to this device")
	}

	if params.RequestedBatchID != nil {
		batch, bErr := smsStore.GetBatchByID(ctx, *params.RequestedBatchID)
		if bErr != nil {
			return nil, false, bErr
		}
		if batch != nil && CanonicalID(batch.DeviceID) != params.DeviceID {
			return nil, false, Forbidden("SMS batch does not belong to this device")
		}
	}
	if strings.EqualFold(existing.Type, "RECEIVED") || strings.EqualFold(existing.Status, "received") {
		return nil, false, BadRequest("Cannot update status of a received SMS")
	}

	rollupBatchID := ""
	if params.RequestedBatchID != nil {
		if existing.SmsBatchID == nil || CanonicalID(*existing.SmsBatchID) != *params.RequestedBatchID {
			return nil, false, BadRequest("SMS does not belong to the specified smsBatchId")
		}
		rollupBatchID = *params.RequestedBatchID
	} else if existing.SmsBatchID != nil && *existing.SmsBatchID != "" {
		rollupBatchID = CanonicalID(*existing.SmsBatchID)
	}

	current := strings.ToLower(strings.TrimSpace(existing.Status))
	if params.OnlyIfPending && current != "pending" {
		return existing, false, nil
	}
	normRank := smsStatusRank[params.Status]
	currRank := smsStatusRank[current]
	if normRank <= currRank || isTerminalSmsStatus(current) {
		if params.Status == "sent" && params.SentAt != nil && existing.SentAt == nil {
			updated, uErr := smsStore.Update(ctx, params.SmsID, SmsUpdate{SentAt: Some(*params.SentAt)})
			if uErr != nil {
				return nil, false, uErr
			}
			return updated, false, nil
		}
		return existing, false, nil
	}

	patch := buildSmsTransitionPatch(params)
	updated, err := smsStore.Update(ctx, params.SmsID, patch)
	if err != nil {
		return nil, false, err
	}
	if updated == nil {
		return nil, false, NotFound("SMS not found")
	}

	if rollupBatchID != "" {
		siblings, sErr := smsStore.ListForBatch(ctx, rollupBatchID)
		if sErr != nil {
			return nil, false, sErr
		}
		if batchPatch, ok := ComputeSmsBatchRollup(siblings, time.Now().UTC()); ok {
			if _, bErr := smsStore.UpdateBatch(ctx, rollupBatchID, batchPatch); bErr != nil {
				return nil, false, bErr
			}
		}
	}
	return updated, true, nil
}

func transitionSMSStatus(ctx context.Context, smsStore SmsStore, params AtomicSmsStatusParams) (*Sms, bool, error) {
	if atomicStore, ok := smsStore.(AtomicSmsStatusStore); ok {
		return atomicStore.TransitionSMSStatus(ctx, params)
	}
	return fallbackTransitionSMSStatus(ctx, smsStore, params)
}

func updateSMSStatusWithRecord(
	ctx context.Context,
	smsStore SmsStore,
	notify SmsNotifyFunc,
	useAtomicWebhooks bool,
	input UpdateSMSStatusInput,
) (UpdateSMSStatusResult, *Sms, string, error) {
	if !IsUUID(input.DeviceID) {
		return UpdateSMSStatusResult{}, nil, "", BadRequest("Invalid device id")
	}
	if !IsUUID(input.SmsID) {
		return UpdateSMSStatusResult{}, nil, "", BadRequest("Invalid smsId")
	}
	if input.SmsBatchID != nil && !IsUUID(*input.SmsBatchID) {
		return UpdateSMSStatusResult{}, nil, "", BadRequest("Invalid smsBatchId")
	}
	if !isValidTextString(input.Status) {
		return UpdateSMSStatusResult{}, nil, "", BadRequest("status contains invalid characters")
	}
	normalized := strings.ToLower(strings.TrimSpace(input.Status))
	if normalized == "" {
		return UpdateSMSStatusResult{}, nil, "", BadRequest("status is required")
	}
	if _, validStatus := smsStatusRank[normalized]; !validStatus {
		return UpdateSMSStatusResult{}, nil, "", BadRequest("Invalid status")
	}
	if input.ErrorCode != nil && !isValidTextString(*input.ErrorCode) {
		return UpdateSMSStatusResult{}, nil, "", BadRequest("errorCode contains invalid characters")
	}
	if input.ErrorMessage != nil && !isValidTextString(*input.ErrorMessage) {
		return UpdateSMSStatusResult{}, nil, "", BadRequest("errorMessage contains invalid characters")
	}
	var sentAt *time.Time
	if input.SentAtInMillis != nil {
		t, err := parseTimestampMillis(*input.SentAtInMillis, "Invalid sentAtInMillis")
		if err != nil {
			return UpdateSMSStatusResult{}, nil, "", err
		}
		sentAt = &t
	}
	var deliveredAt *time.Time
	if input.DeliveredAtInMillis != nil {
		t, err := parseTimestampMillis(*input.DeliveredAtInMillis, "Invalid deliveredAtInMillis")
		if err != nil {
			return UpdateSMSStatusResult{}, nil, "", err
		}
		deliveredAt = &t
	}
	var failedAt *time.Time
	if input.FailedAtInMillis != nil {
		t, err := parseTimestampMillis(*input.FailedAtInMillis, "Invalid failedAtInMillis")
		if err != nil {
			return UpdateSMSStatusResult{}, nil, "", err
		}
		failedAt = &t
	}

	if err := ctx.Err(); err != nil {
		return UpdateSMSStatusResult{}, nil, "", err
	}
	workCtx, cancelWork := context.WithTimeout(context.WithoutCancel(ctx), 30*time.Second)
	defer cancelWork()

	var event string
	switch normalized {
	case "sent":
		event = WebhookEventMessageSent
	case "delivered":
		event = WebhookEventMessageDelivered
	case "failed":
		event = WebhookEventMessageFailed
	default:
		event = WebhookEventMessageStatus
	}

	var reqBatchID *string
	if input.SmsBatchID != nil {
		cb := CanonicalID(*input.SmsBatchID)
		reqBatchID = &cb
	}
	atomicEvent := ""
	if useAtomicWebhooks {
		atomicEvent = event
	}
	webhooksEnqueued := false
	params := AtomicSmsStatusParams{
		DeviceID:            CanonicalID(input.DeviceID),
		SmsID:               CanonicalID(input.SmsID),
		RequestedBatchID:    reqBatchID,
		Status:              normalized,
		SentAt:              sentAt,
		DeliveredAt:         deliveredAt,
		FailedAt:            failedAt,
		ErrorCode:           input.ErrorCode,
		ErrorMessage:        input.ErrorMessage,
		OnlyIfPending:       input.OnlyIfPending,
		AtomicWebhookEvent:  atomicEvent,
		WebhooksEnqueuedOut: &webhooksEnqueued,
	}

	updated, transitioned, err := transitionSMSStatus(workCtx, smsStore, params)
	if err != nil {
		return UpdateSMSStatusResult{}, nil, "", err
	}

	ack := UpdateSMSStatusResult{
		Success: true,
		Message: "SMS status updated successfully",
	}
	if !transitioned {
		if !webhooksEnqueued && notify != nil && updated != nil && hasPendingStatusWebhook(updated.ID, event) {
			if nErr := notify(workCtx, event, updated.ID); nErr != nil {
				return UpdateSMSStatusResult{}, nil, "", nErr
			}
			clearPendingStatusWebhook(updated.ID, event)
		}
		return ack, updated, "", nil
	}

	if !webhooksEnqueued && notify != nil && updated != nil {
		if nErr := notify(workCtx, event, updated.ID); nErr != nil {
			markPendingStatusWebhook(updated.ID, event)
			return UpdateSMSStatusResult{}, nil, "", nErr
		}
		clearPendingStatusWebhook(updated.ID, event)
	}
	return ack, updated, event, nil
}

// UpdateSMSStatus advances an SMS status monotonically (pending -> sent -> delivered|failed),
// keeping the first terminal status sticky, filling a missing sentAt on late sent reports,
// and rolling up batch status when all siblings settle.
func UpdateSMSStatus(
	ctx context.Context,
	smsStore SmsStore,
	notify SmsNotifyFunc,
	input UpdateSMSStatusInput,
) (UpdateSMSStatusResult, error) {
	res, _, _, err := updateSMSStatusWithRecord(ctx, smsStore, notify, false, input)
	return res, err
}

// GetMessages returns a paginated list of messages for a device.
func GetMessages(ctx context.Context, smsStore SmsStore, deviceID string, opts ListSmsOptions) (Paginated[Sms], error) {
	if !IsUUID(deviceID) {
		return Paginated[Sms]{}, BadRequest("Invalid device id")
	}
	normType := strings.ToLower(strings.TrimSpace(opts.Type))
	switch normType {
	case "", "sent", "received", "all":
		opts.Type = normType
	default:
		return Paginated[Sms]{}, BadRequest("Invalid type")
	}
	return smsStore.ListByDevice(ctx, CanonicalID(deviceID), opts)
}

// GetReceivedSMS returns a paginated list of RECEIVED messages for a device.
func GetReceivedSMS(ctx context.Context, smsStore SmsStore, deviceID string, opts ListSmsOptions) (Paginated[Sms], error) {
	opts.Type = "received"
	return GetMessages(ctx, smsStore, deviceID, opts)
}

// GetSMS returns a single Sms verifying it belongs to deviceID (403 otherwise).
func GetSMS(ctx context.Context, smsStore SmsStore, deviceID, smsID string) (*Sms, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	if !IsUUID(smsID) {
		return nil, BadRequest("Invalid smsId")
	}
	row, err := smsStore.GetByID(ctx, CanonicalID(smsID))
	if err != nil {
		return nil, err
	}
	if row == nil {
		return nil, NotFound("SMS not found")
	}
	if CanonicalID(row.DeviceID) != CanonicalID(deviceID) {
		return nil, Forbidden("SMS does not belong to this device")
	}
	return row, nil
}

// GetMedia returns one stored MMS attachment encoded as standard padded base64,
// verifying ownership against deviceID (403 otherwise).
func GetMedia(ctx context.Context, smsStore SmsStore, deviceID, mediaID string) (*Media, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	if !IsUUID(mediaID) {
		return nil, BadRequest("Invalid mediaId")
	}
	row, err := smsStore.GetMedia(ctx, CanonicalID(mediaID))
	if err != nil {
		return nil, err
	}
	if row == nil {
		return nil, NotFound("Media not found")
	}
	if CanonicalID(row.DeviceID) != CanonicalID(deviceID) {
		return nil, Forbidden("Media does not belong to this device")
	}
	return &Media{
		ID:          row.ID,
		DeviceID:    row.DeviceID,
		ContentType: row.ContentType,
		Name:        row.Name,
		Size:        row.Size,
		Data:        base64.StdEncoding.EncodeToString(row.Data),
		CreatedAt:   row.CreatedAt.UTC(),
	}, nil
}

// GetSmsBatch returns an SmsBatch together with all its messages, verifying device ownership.
func GetSmsBatch(ctx context.Context, smsStore SmsStore, deviceID, batchID string) (*SmsBatchWithMessages, error) {
	if !IsUUID(deviceID) {
		return nil, BadRequest("Invalid device id")
	}
	if !IsUUID(batchID) {
		return nil, BadRequest("Invalid smsBatchId")
	}
	cbatch := CanonicalID(batchID)
	batch, err := smsStore.GetBatchByID(ctx, cbatch)
	if err != nil {
		return nil, err
	}
	if batch == nil {
		return nil, NotFound("SMS batch not found")
	}
	if CanonicalID(batch.DeviceID) != CanonicalID(deviceID) {
		return nil, Forbidden("SMS batch does not belong to this device")
	}
	messages, err := smsStore.ListForBatch(ctx, cbatch)
	if err != nil {
		return nil, err
	}
	if messages == nil {
		messages = []Sms{}
	}
	return &SmsBatchWithMessages{
		Batch:    *batch,
		Messages: messages,
	}, nil
}
