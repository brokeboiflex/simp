package simp

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Webhook event names defined in spec/webhooks.md (5 SMS events + 6 device control events).
const (
	WebhookEventMessageReceived      = "message.received"
	WebhookEventMessageSent          = "message.sent"
	WebhookEventMessageDelivered     = "message.delivered"
	WebhookEventMessageFailed        = "message.failed"
	WebhookEventMessageStatus        = "message.status"
	WebhookEventNotificationsPosted  = "notifications.posted"
	WebhookEventNotificationsRemoved = "notifications.removed"
	WebhookEventSignalsStatus        = "signals.status"
	WebhookEventVoiceCall            = "voice.call"
	WebhookEventVoiceHealth          = "voice.health"
	WebhookEventScreenSession        = "screen.session"
)

const (
	WebhookSignatureHeader            = "X-Anytech-Signature"
	WebhookEventHeader                = "X-Anytech-Event"
	webhookMaxAttempts                = 6
	webhookDeliveryConcurrency        = 32
	webhookPerSubConcurrency          = 4
	webhookPerSubscriptionConcurrency = webhookPerSubConcurrency
	webhookMaxClaimPerSubscription    = webhookPerSubscriptionConcurrency * 2
	webhookClaimLease                 = 180 * time.Second
	webhookMaxInFlightWindow          = 96
)

func interleaveWebhooksBySubscription(due []WebhookNotification) []WebhookNotification {
	if len(due) <= 1 {
		out := make([]WebhookNotification, len(due))
		copy(out, due)
		return out
	}
	order := make([]string, 0, 8)
	buckets := make(map[string][]WebhookNotification, 8)
	for _, n := range due {
		if _, exists := buckets[n.WebhookSubscriptionID]; !exists {
			order = append(order, n.WebhookSubscriptionID)
		}
		buckets[n.WebhookSubscriptionID] = append(buckets[n.WebhookSubscriptionID], n)
	}
	if len(order) <= 1 {
		out := make([]WebhookNotification, len(due))
		copy(out, due)
		return out
	}
	out := make([]WebhookNotification, 0, len(due))
	for pos := 0; len(out) < len(due); pos++ {
		progressed := false
		for _, subID := range order {
			q := buckets[subID]
			if pos < len(q) {
				out = append(out, q[pos])
				progressed = true
			}
		}
		if !progressed {
			break
		}
	}
	return out
}

var webhookBackoffDurations = [...]time.Duration{
	30 * time.Second,
	2 * time.Minute,
	10 * time.Minute,
	1 * time.Hour,
	6 * time.Hour,
}

// CreateWebhookInput is the JSON request body for POST /webhooks.
type CreateWebhookInput struct {
	Events        []string `json:"events"`
	DeliveryURL   string   `json:"deliveryUrl"`
	SigningSecret string   `json:"signingSecret"`
	IsActive      *bool    `json:"isActive,omitempty"`
}

func validateWebhookDeliveryURL(rawURL string, emptyMsg string) error {
	if strings.TrimSpace(rawURL) == "" {
		return BadRequest(emptyMsg)
	}
	if !isValidTextString(rawURL) || strings.ContainsAny(rawURL, "\r\n") || strings.TrimSpace(rawURL) != rawURL {
		return BadRequest("deliveryUrl contains invalid characters")
	}
	u, err := url.Parse(rawURL)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" || u.Hostname() == "" {
		return BadRequest("deliveryUrl must be a valid http or https URL")
	}
	return nil
}

// CreateWebhook validates and creates a WebhookSubscription.
func CreateWebhook(ctx context.Context, webhooks WebhookStore, input NewWebhookSubscription) (*WebhookSubscription, error) {
	if err := validateWebhookDeliveryURL(input.DeliveryURL, "deliveryUrl is required"); err != nil {
		return nil, err
	}
	if strings.TrimSpace(input.SigningSecret) == "" {
		return nil, BadRequest("signingSecret is required")
	}
	if !isValidTextString(input.SigningSecret) {
		return nil, BadRequest("signingSecret contains invalid characters")
	}
	if len(input.Events) == 0 {
		return nil, BadRequest("events is required")
	}
	for _, ev := range input.Events {
		if !isValidTextString(ev) {
			return nil, BadRequest("events contains invalid characters")
		}
		if strings.TrimSpace(ev) == "" {
			return nil, BadRequest("events must contain non-empty strings")
		}
	}
	return webhooks.CreateSubscription(ctx, input)
}

// ListWebhooks returns all webhook subscriptions.
func ListWebhooks(ctx context.Context, webhooks WebhookStore) ([]WebhookSubscription, error) {
	return webhooks.ListSubscriptions(ctx)
}

// GetWebhook returns a webhook subscription by ID or (nil, nil) if not found.
func GetWebhook(ctx context.Context, webhooks WebhookStore, id string) (*WebhookSubscription, error) {
	if !IsUUID(id) {
		return nil, nil
	}
	return webhooks.GetSubscription(ctx, CanonicalID(id))
}

// UpdateWebhook partially updates a webhook subscription by ID (404 if not found).
func UpdateWebhook(ctx context.Context, webhooks WebhookStore, id string, input WebhookSubscriptionUpdate) (*WebhookSubscription, error) {
	if !IsUUID(id) {
		return nil, BadRequest("Invalid webhook id")
	}
	if input.DeliveryURL != nil {
		if err := validateWebhookDeliveryURL(*input.DeliveryURL, "deliveryUrl cannot be empty"); err != nil {
			return nil, err
		}
	}
	if input.SigningSecret != nil {
		if strings.TrimSpace(*input.SigningSecret) == "" {
			return nil, BadRequest("signingSecret cannot be empty")
		}
		if !isValidTextString(*input.SigningSecret) {
			return nil, BadRequest("signingSecret contains invalid characters")
		}
	}
	if input.Events != nil {
		if len(input.Events) == 0 {
			return nil, BadRequest("events must be a non-empty array")
		}
		for _, ev := range input.Events {
			if !isValidTextString(ev) {
				return nil, BadRequest("events contains invalid characters")
			}
			if strings.TrimSpace(ev) == "" {
				return nil, BadRequest("events must contain non-empty strings")
			}
		}
	}
	updated, err := webhooks.UpdateSubscription(ctx, CanonicalID(id), input)
	if err != nil {
		return nil, err
	}
	if updated == nil {
		return nil, NotFound("Webhook not found")
	}
	return updated, nil
}

// ListNotifications returns a paginated list of webhook notifications.
func ListNotifications(ctx context.Context, webhooks WebhookStore, opts ListNotificationsOptions) (Paginated[WebhookNotification], error) {
	if opts.Event != "" && !isValidTextString(opts.Event) {
		return Paginated[WebhookNotification]{}, BadRequest("event contains invalid characters")
	}
	if opts.WebhookSubscriptionID != "" {
		if !IsUUID(opts.WebhookSubscriptionID) {
			return Paginated[WebhookNotification]{}, BadRequest("webhookSubscriptionId must be a UUID")
		}
		opts.WebhookSubscriptionID = CanonicalID(opts.WebhookSubscriptionID)
	}
	return webhooks.ListNotifications(ctx, opts)
}

// EnqueueWebhook queues one WebhookNotification per active subscriber matching an SMS event.
func EnqueueWebhook(ctx context.Context, webhooks WebhookStore, event, smsID string) error {
	if webhooks == nil {
		return nil
	}
	subs, err := webhooks.ListActiveSubscriptionsForEvent(ctx, event)
	if err != nil || len(subs) == 0 {
		return err
	}
	now := time.Now().UTC()
	csms := CanonicalID(smsID)
	for _, sub := range subs {
		_, err := webhooks.CreateNotification(ctx, NewWebhookNotification{
			WebhookSubscriptionID: sub.ID,
			Event:                 event,
			Payload: map[string]any{
				"event": event,
				"smsId": csms,
			},
			SmsID:                 &csms,
			NextDeliveryAttemptAt: &now,
		})
		if err != nil {
			return err
		}
	}
	return nil
}

// EnqueueDeviceEventWebhook queues one WebhookNotification per active subscriber matching
// a SIMP device control event ({event, deviceId, eventId, sequence, data, createdAt}, smsId: nil).
func EnqueueDeviceEventWebhook(ctx context.Context, webhooks WebhookStore, deviceID string, ev DeviceEvent) error {
	return EnqueueDeviceEventWebhookIdempotent(ctx, webhooks, deviceID, ev, false)
}

// EnqueueDeviceEventWebhookIdempotent queues one WebhookNotification per active subscriber matching
// a SIMP device control event, optionally deduplicating against existing notifications by (subscription, event, payload.eventId).
func EnqueueDeviceEventWebhookIdempotent(ctx context.Context, webhooks WebhookStore, deviceID string, ev DeviceEvent, deduplicate bool) error {
	if webhooks == nil {
		return nil
	}
	subs, err := webhooks.ListActiveSubscriptionsForEvent(ctx, ev.Type)
	if err != nil || len(subs) == 0 {
		return err
	}
	now := time.Now().UTC()
	targetEventID := CanonicalID(ev.ID)
	payload := map[string]any{
		"event":     ev.Type,
		"deviceId":  CanonicalID(deviceID),
		"eventId":   ev.ID,
		"sequence":  ev.Sequence,
		"data":      ev.Data,
		"createdAt": ev.CreatedAt,
	}
	for _, sub := range subs {
		if deduplicate {
			alreadyQueued := false
			for page := 1; page <= 3; page++ {
				existing, lErr := webhooks.ListNotifications(ctx, ListNotificationsOptions{
					Page:                  page,
					Limit:                 200,
					WebhookSubscriptionID: sub.ID,
					Event:                 ev.Type,
				})
				if lErr != nil {
					return lErr
				}
				for _, n := range existing.Data {
					if rawID, ok := n.Payload["eventId"].(string); ok && CanonicalID(rawID) == targetEventID {
						alreadyQueued = true
						break
					}
				}
				if alreadyQueued || page >= existing.Meta.TotalPages || len(existing.Data) < 200 {
					break
				}
			}
			if alreadyQueued {
				continue
			}
		}
		_, err := webhooks.CreateNotification(ctx, NewWebhookNotification{
			WebhookSubscriptionID: sub.ID,
			Event:                 ev.Type,
			Payload:               payload,
			SmsID:                 nil,
			NextDeliveryAttemptAt: &now,
		})
		if err != nil {
			return err
		}
	}
	return nil
}

// ComputeWebhookSignature returns the lowercase hex HMAC-SHA256 of rawBody using signingSecret.
func ComputeWebhookSignature(signingSecret string, rawBody []byte) string {
	mac := hmac.New(sha256.New, []byte(signingSecret))
	mac.Write(rawBody)
	return hex.EncodeToString(mac.Sum(nil))
}

// VerifyWebhookSignature verifies X-Anytech-Signature against rawBody using constant-time comparison.
func VerifyWebhookSignature(signingSecret string, rawBody []byte, headerSignature string) bool {
	if signingSecret == "" || headerSignature == "" {
		return false
	}
	expectedHex := ComputeWebhookSignature(signingSecret, rawBody)
	sigLower := strings.ToLower(strings.TrimSpace(headerSignature))
	if len(expectedHex) != len(sigLower) {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(expectedHex), []byte(sigLower)) == 1
}

func noRedirectCheck(*http.Request, []*http.Request) error {
	return http.ErrUseLastResponse
}

// webhookHTTPClient returns a cloned http.Client that never follows HTTP redirects,
// ensuring 3xx responses are treated as non-2xx delivery failures (spec/webhooks.md).
func webhookHTTPClient(base *http.Client) *http.Client {
	var c http.Client
	if base != nil {
		c = *base
	} else {
		c.Timeout = 10 * time.Second
	}
	c.CheckRedirect = noRedirectCheck
	return &c
}

// DeliverOneWebhook executes one HTTP POST delivery attempt for a due notification.
func DeliverOneWebhook(
	ctx context.Context,
	webhooks WebhookStore,
	notif WebhookNotification,
	sub WebhookSubscription,
	httpClient *http.Client,
) (bool, error) {
	rawBody, err := marshalNoEscapeHTML(notif.Payload)
	if err != nil {
		return false, err
	}
	signature := ComputeWebhookSignature(sub.SigningSecret, rawBody)

	client := webhookHTTPClient(httpClient)
	reqCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()

	ok := false
	req, reqErr := http.NewRequestWithContext(reqCtx, http.MethodPost, sub.DeliveryURL, bytes.NewReader(rawBody))
	if reqErr == nil {
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set(WebhookSignatureHeader, signature)
		req.Header.Set(WebhookEventHeader, notif.Event)
		resp, doErr := client.Do(req)
		if doErr == nil {
			ok = resp.StatusCode >= 200 && resp.StatusCode < 300
			drainDone := make(chan struct{})
			go func() {
				_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
				_ = resp.Body.Close()
				close(drainDone)
			}()
			select {
			case <-drainDone:
			case <-time.After(250 * time.Millisecond):
				_ = resp.Body.Close()
			case <-reqCtx.Done():
				_ = resp.Body.Close()
			}
		}
	}

	now := time.Now().UTC()
	attempt := notif.DeliveryAttemptCount + 1
	patch := WebhookNotificationUpdate{
		DeliveryAttemptCount:  &attempt,
		LastDeliveryAttemptAt: Some(now),
	}
	if ok {
		patch.DeliveredAt = Some(now)
		patch.NextDeliveryAttemptAt = Null[time.Time]()
	} else {
		if attempt >= webhookMaxAttempts {
			patch.DeliveryAttemptAbortedAt = Some(now)
			patch.NextDeliveryAttemptAt = Null[time.Time]()
		} else {
			next := now.Add(webhookBackoffDurations[attempt-1])
			patch.NextDeliveryAttemptAt = Some(next)
		}
	}
	if err := webhooks.UpdateNotification(ctx, notif.ID, patch); err != nil {
		return ok, err
	}
	if err := webhooks.IncrementSubscriptionDeliveryStats(ctx, sub.ID, ok); err != nil {
		return ok, err
	}
	return ok, nil
}

func deliverClaimedWebhookBatch(
	ctx context.Context,
	webhooks WebhookStore,
	client *http.Client,
	due []WebhookNotification,
	globalSem chan struct{},
	subSemMu *sync.Mutex,
	subSems map[string]chan struct{},
	onItemDone func(id string),
) (int, error) {
	ordered := interleaveWebhooksBySubscription(due)
	getSubSem := func(subID string) chan struct{} {
		subSemMu.Lock()
		defer subSemMu.Unlock()
		ch, ok := subSems[subID]
		if !ok {
			ch = make(chan struct{}, webhookPerSubConcurrency)
			subSems[subID] = ch
		}
		return ch
	}

	var wg sync.WaitGroup
	var processed atomic.Int64
	var firstErrMu sync.Mutex
	var firstErr error

	for _, notif := range ordered {
		n := notif
		subSem := getSubSem(n.WebhookSubscriptionID)
		wg.Add(1)
		go func() {
			defer wg.Done()
			if onItemDone != nil {
				defer onItemDone(n.ID)
			}
			if ctx.Err() != nil {
				return
			}
			select {
			case subSem <- struct{}{}:
			case <-ctx.Done():
				return
			}
			defer func() { <-subSem }()

			select {
			case globalSem <- struct{}{}:
			case <-ctx.Done():
				return
			}
			defer func() { <-globalSem }()

			if ctx.Err() != nil {
				return
			}
			sub, sErr := webhooks.GetSubscription(ctx, n.WebhookSubscriptionID)
			if sErr != nil {
				firstErrMu.Lock()
				if firstErr == nil {
					firstErr = sErr
				}
				firstErrMu.Unlock()
				return
			}
			if sub == nil || !sub.IsActive {
				_ = webhooks.UpdateNotification(ctx, n.ID, WebhookNotificationUpdate{
					NextDeliveryAttemptAt: Null[time.Time](),
				})
				return
			}
			_, _ = DeliverOneWebhook(ctx, webhooks, n, *sub, client)
			processed.Add(1)
		}()
	}
	wg.Wait()
	return int(processed.Load()), firstErr
}

// DeliverDueWebhooks processes up to 50 due webhook notifications in one tick
// with round-robin subscription fairness and bounded 4-per-subscription / 32-global concurrency.
// Inactive or deleted subscriptions have their queued notification's nextDeliveryAttemptAt cleared.
func DeliverDueWebhooks(ctx context.Context, webhooks WebhookStore, httpClient *http.Client) (int, error) {
	var due []WebhookNotification
	var err error
	if claimer, ok := webhooks.(WebhookDueClaimer); ok {
		now := time.Now().UTC()
		due, err = claimer.ClaimDueNotifications(ctx, now, 50, now.Add(webhookClaimLease))
	} else {
		due, err = webhooks.ListDueNotifications(ctx, 50)
	}
	if err != nil {
		return 0, err
	}
	if len(due) == 0 {
		return 0, nil
	}
	client := webhookHTTPClient(httpClient)
	globalSem := make(chan struct{}, webhookDeliveryConcurrency)
	var subSemMu sync.Mutex
	subSems := make(map[string]chan struct{})
	return deliverClaimedWebhookBatch(ctx, webhooks, client, due, globalSem, &subSemMu, subSems, nil)
}

// StartWebhookDelivery runs the background webhook delivery loop every interval (default 5s)
// until ctx is cancelled or the returned stop function is called.
func StartWebhookDelivery(ctx context.Context, webhooks WebhookStore, interval time.Duration, httpClient ...*http.Client) func() {
	if interval <= 0 {
		interval = 5 * time.Second
	}
	var baseClient *http.Client
	if len(httpClient) > 0 && httpClient[0] != nil {
		baseClient = httpClient[0]
	}
	client := webhookHTTPClient(baseClient)

	loopCtx, cancel := context.WithCancel(ctx)
	done := make(chan struct{})
	globalSem := make(chan struct{}, webhookDeliveryConcurrency)
	var subSemMu sync.Mutex
	subSems := make(map[string]chan struct{})
	var inFlightMu sync.Mutex
	inFlightIDs := make(map[string]struct{})
	inFlightBySub := make(map[string]int)
	subsWithMoreDue := make(map[string]bool)
	hadMoreGlobal := false
	refillCh := make(chan struct{}, 1)
	refillCh <- struct{}{}
	var bgWg sync.WaitGroup

	go func() {
		defer func() {
			bgWg.Wait()
			close(done)
		}()
		ticker := time.NewTicker(interval)
		defer ticker.Stop()
		for {
			select {
			case <-loopCtx.Done():
				return
			case <-ticker.C:
			case <-refillCh:
			}
			if loopCtx.Err() != nil {
				return
			}

			inFlightMu.Lock()
			remaining := webhookMaxInFlightWindow - len(inFlightIDs)
			if remaining <= 0 {
				hadMoreGlobal = true
				inFlightMu.Unlock()
				continue
			}
			saturatedSubs := make([]string, 0, len(inFlightBySub))
			saturatedSet := make(map[string]bool, len(inFlightBySub))
			for subID, cnt := range inFlightBySub {
				if cnt >= webhookPerSubscriptionConcurrency {
					saturatedSubs = append(saturatedSubs, subID)
					saturatedSet[subID] = true
				}
			}
			inFlightMu.Unlock()

			var due []WebhookNotification
			var err error
			if fairClaimer, ok := webhooks.(WebhookFairDueClaimer); ok {
				now := time.Now().UTC()
				due, err = fairClaimer.ClaimDueNotificationsFair(loopCtx, now, remaining, now.Add(webhookClaimLease), WebhookFairClaimOptions{
					MaxPerSubscription:     webhookMaxClaimPerSubscription,
					ExcludeSubscriptionIDs: saturatedSubs,
				})
			} else if claimer, ok := webhooks.(WebhookDueClaimer); ok {
				now := time.Now().UTC()
				due, err = claimer.ClaimDueNotifications(loopCtx, now, remaining, now.Add(webhookClaimLease))
			} else {
				var rawDue []WebhookNotification
				rawDue, err = webhooks.ListDueNotifications(loopCtx, 500)
				if err == nil && len(rawDue) > 0 {
					inFlightMu.Lock()
					perSub := make(map[string]int)
					filtered := make([]WebhookNotification, 0, len(rawDue))
					for _, n := range rawDue {
						if _, dup := inFlightIDs[n.ID]; dup {
							continue
						}
						if saturatedSet[n.WebhookSubscriptionID] || inFlightBySub[n.WebhookSubscriptionID] >= webhookPerSubscriptionConcurrency {
							continue
						}
						if perSub[n.WebhookSubscriptionID] >= webhookMaxClaimPerSubscription {
							subsWithMoreDue[n.WebhookSubscriptionID] = true
							continue
						}
						perSub[n.WebhookSubscriptionID]++
						filtered = append(filtered, n)
					}
					inFlightMu.Unlock()
					due = interleaveWebhooksBySubscription(filtered)
					if len(due) > remaining {
						due = due[:remaining]
					}
				}
			}
			if err != nil || len(due) == 0 {
				continue
			}

			inFlightMu.Lock()
			capNow := webhookMaxInFlightWindow - len(inFlightIDs)
			fresh := make([]WebhookNotification, 0, len(due))
			claimedBySub := make(map[string]int)
			for _, n := range due {
				if len(fresh) >= capNow {
					break
				}
				if _, dup := inFlightIDs[n.ID]; dup {
					continue
				}
				inFlightIDs[n.ID] = struct{}{}
				inFlightBySub[n.WebhookSubscriptionID]++
				claimedBySub[n.WebhookSubscriptionID]++
				fresh = append(fresh, n)
			}
			hitLimit := len(fresh) >= remaining || (capNow > 0 && len(fresh) >= capNow)
			if len(inFlightIDs) >= webhookMaxInFlightWindow {
				hadMoreGlobal = true
			}
			for subID, cnt := range claimedBySub {
				if cnt >= webhookMaxClaimPerSubscription || hitLimit {
					subsWithMoreDue[subID] = true
				}
			}
			inFlightMu.Unlock()
			if len(fresh) == 0 {
				continue
			}

			bgWg.Add(1)
			go func(batch []WebhookNotification) {
				defer bgWg.Done()
				subByID := make(map[string]string, len(batch))
				for _, n := range batch {
					subByID[n.ID] = n.WebhookSubscriptionID
				}
				releaseOne := func(id string) {
					shouldRefill := false
					inFlightMu.Lock()
					if _, exists := inFlightIDs[id]; exists {
						delete(inFlightIDs, id)
						subID := subByID[id]
						rem := inFlightBySub[subID] - 1
						if rem <= 0 {
							delete(inFlightBySub, subID)
							rem = 0
						} else {
							inFlightBySub[subID] = rem
						}
						if subsWithMoreDue[subID] && rem < webhookPerSubscriptionConcurrency {
							delete(subsWithMoreDue, subID)
							shouldRefill = true
						}
						if hadMoreGlobal && len(inFlightIDs) < webhookMaxInFlightWindow {
							hadMoreGlobal = false
							shouldRefill = true
						}
					}
					inFlightMu.Unlock()
					if shouldRefill {
						select {
						case refillCh <- struct{}{}:
						default:
						}
					}
				}
				defer func() {
					for _, n := range batch {
						releaseOne(n.ID)
					}
				}()
				_, _ = deliverClaimedWebhookBatch(loopCtx, webhooks, client, batch, globalSem, &subSemMu, subSems, releaseOne)
			}(fresh)
		}
	}()
	return func() {
		cancel()
		<-done
	}
}
