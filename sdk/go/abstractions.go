package simp

import (
	"bytes"
	"context"
	"encoding/json"
	"time"
)

// Optional represents a tri-state partial-update field:
//   - Set == false: field omitted (leave existing stored value unchanged)
//   - Set == true && Valid == false: field explicitly set to null
//   - Set == true && Valid == true: field explicitly set to Value
type Optional[T any] struct {
	Set   bool
	Valid bool
	Value T
}

// Some constructs an Optional with an explicit non-null value.
func Some[T any](v T) Optional[T] {
	return Optional[T]{Set: true, Valid: true, Value: v}
}

// Null constructs an Optional explicitly set to null.
func Null[T any]() Optional[T] {
	return Optional[T]{Set: true, Valid: false}
}

// None constructs an omitted Optional.
func None[T any]() Optional[T] {
	return Optional[T]{}
}

// FromPtr converts a nullable pointer into an Optional that is always Set.
func FromPtr[T any](p *T) Optional[T] {
	if p == nil {
		return Null[T]()
	}
	return Some(*p)
}

// Ptr returns nil when !Valid (or !Set) and a copy pointer to Value when Valid.
func (o Optional[T]) Ptr() *T {
	if !o.Set || !o.Valid {
		return nil
	}
	v := o.Value
	return &v
}

func (o Optional[T]) MarshalJSON() ([]byte, error) {
	if !o.Set || !o.Valid {
		return []byte("null"), nil
	}
	return marshalNoEscapeHTML(o.Value)
}

func (o *Optional[T]) UnmarshalJSON(data []byte) error {
	o.Set = true
	if bytes.Equal(bytes.TrimSpace(data), []byte("null")) {
		o.Valid = false
		var zero T
		o.Value = zero
		return nil
	}
	var v T
	if err := json.Unmarshal(data, &v); err != nil {
		return err
	}
	o.Valid = true
	o.Value = v
	return nil
}

// NewDevice is the storage input for creating a Device row.
type NewDevice struct {
	Enabled        bool
	FcmToken       string
	ApiKeyHash     string
	Brand          *string
	Manufacturer   *string
	Model          *string
	Serial         *string
	BuildID        *string
	OS             *string
	OSVersion      *string
	AppVersionName *string
	AppVersionCode *int
	SimCardCount   *int
}

// DeviceUpdate describes a partial update to a Device row.
// ClearApiKeyHash revokes the device API key by setting api_key_hash to NULL.
type DeviceUpdate struct {
	Enabled         *bool
	ClearApiKeyHash bool
	FcmToken        Optional[string]
	Brand           Optional[string]
	Manufacturer    Optional[string]
	Model           Optional[string]
	Serial          Optional[string]
	BuildID         Optional[string]
	OS              Optional[string]
	OSVersion       Optional[string]
	AppVersionName  Optional[string]
	AppVersionCode  Optional[int]
	SimCardCount    Optional[int]
}

// NewSmsBatch is the storage input for creating an SmsBatch row.
type NewSmsBatch struct {
	DeviceID         string
	Message          *string
	RecipientCount   *int
	RecipientPreview *string
	Status           string
}

// SmsBatchUpdate describes a partial update to an SmsBatch row.
type SmsBatchUpdate struct {
	Status       *string
	Error        Optional[string]
	CompletedAt  Optional[time.Time]
	SuccessCount *int
	FailureCount *int
}

// NewSms is the storage input for creating an Sms row.
type NewSms struct {
	ID          *string
	DeviceID    string
	SmsBatchID  *string
	Message     *string
	Subject     *string
	Attachments []MmsAttachment
	Type        string
	Recipient   *string
	Sender      *string
	Status      string
	Metadata    map[string]any
	ReceivedAt  *time.Time
	RequestedAt *time.Time
}

// SmsUpdate describes a partial update to an Sms row.
type SmsUpdate struct {
	Status       *string
	SentAt       Optional[time.Time]
	DeliveredAt  Optional[time.Time]
	FailedAt     Optional[time.Time]
	ErrorCode    Optional[string]
	ErrorMessage Optional[string]
}

// NewMedia is the storage input for saving immutable MMS attachment bytes.
type NewMedia struct {
	DeviceID    string
	ContentType string
	Name        *string
	Data        []byte
}

// StoredMedia is the storage representation of Media with raw bytes.
type StoredMedia struct {
	ID          string
	DeviceID    string
	ContentType string
	Name        *string
	Size        int
	Data        []byte
	CreatedAt   time.Time
}

// ListSmsOptions controls pagination and type filtering ("sent", "received", "all").
type ListSmsOptions struct {
	Type  string
	Page  int
	Limit int
}

// NewWebhookSubscription is the storage input for creating a WebhookSubscription.
type NewWebhookSubscription struct {
	Events        []string
	DeliveryURL   string
	SigningSecret string
	IsActive      *bool
}

// WebhookSubscriptionUpdate describes a partial update to a WebhookSubscription.
type WebhookSubscriptionUpdate struct {
	IsActive      *bool    `json:"isActive,omitempty"`
	Events        []string `json:"events,omitempty"`
	DeliveryURL   *string  `json:"deliveryUrl,omitempty"`
	SigningSecret *string  `json:"signingSecret,omitempty"`
}

// NewWebhookNotification is the storage input for enqueueing a WebhookNotification.
type NewWebhookNotification struct {
	WebhookSubscriptionID string
	Event                 string
	Payload               map[string]any
	SmsID                 *string
	NextDeliveryAttemptAt *time.Time
}

// WebhookNotificationUpdate describes a partial update to a WebhookNotification.
type WebhookNotificationUpdate struct {
	DeliveredAt              Optional[time.Time]
	LastDeliveryAttemptAt    Optional[time.Time]
	NextDeliveryAttemptAt    Optional[time.Time]
	DeliveryAttemptCount     *int
	DeliveryAttemptAbortedAt Optional[time.Time]
}

// ListNotificationsOptions controls pagination and filtering of webhook notifications.
type ListNotificationsOptions struct {
	Page                  int
	Limit                 int
	WebhookSubscriptionID string
	Event                 string
}

// DeviceStore owns Device rows (spec/storage-contract.md).
type DeviceStore interface {
	Create(ctx context.Context, input NewDevice) (*Device, error)
	GetByID(ctx context.Context, id string) (*Device, error)
	GetByApiKeyHash(ctx context.Context, apiKeyHash string) (*Device, error)
	Update(ctx context.Context, id string, input DeviceUpdate) (*Device, error)
	List(ctx context.Context) ([]Device, error)
	IncrementSentCount(ctx context.Context, id string, by int) error
	IncrementReceivedCount(ctx context.Context, id string, by int) error
	Totals(ctx context.Context) (StatsTotals, error)
}

// SmsStore owns SmsBatch, Sms, and Media rows (spec/storage-contract.md).
type SmsStore interface {
	CreateBatch(ctx context.Context, input NewSmsBatch) (*SmsBatch, error)
	GetBatchByID(ctx context.Context, id string) (*SmsBatch, error)
	UpdateBatch(ctx context.Context, id string, input SmsBatchUpdate) (*SmsBatch, error)

	Create(ctx context.Context, input NewSms) (*Sms, error)
	GetByID(ctx context.Context, id string) (*Sms, error)
	Update(ctx context.Context, id string, input SmsUpdate) (*Sms, error)
	ListByDevice(ctx context.Context, deviceID string, opts ListSmsOptions) (Paginated[Sms], error)
	ListForBatch(ctx context.Context, batchID string) ([]Sms, error)

	SaveMedia(ctx context.Context, input NewMedia) (MmsAttachment, error)
	GetMedia(ctx context.Context, id string) (*StoredMedia, error)
}

// AtomicSmsStatusParams holds pre-validated parameters for an atomic forward-only
// SMS status transition and parent SmsBatch rollup.
type AtomicSmsStatusParams struct {
	DeviceID            string
	SmsID               string
	RequestedBatchID    *string
	Status              string
	SentAt              *time.Time
	DeliveredAt         *time.Time
	FailedAt            *time.Time
	ErrorCode           *string
	ErrorMessage        *string
	OnlyIfPending       bool
	AtomicWebhookEvent  string
	WebhooksEnqueuedOut *bool
}

// ReceiveInboundSmsParams holds pre-validated parameters for atomic inbound SMS/MMS persistence.
type ReceiveInboundSmsParams struct {
	ID                     string
	ExplicitSmsID          bool
	DeduplicateByTimestamp bool
	DeviceID               string
	Sender                 string
	Message                string
	Subject                *string
	Attachments            []MmsAttachment
	ReceivedAt             time.Time
	AtomicWebhookEvent     string
}

// ReceiveInboundSmsOutcome reports the result of InboundSmsTransactionalStore.ReceiveInboundSMS.
type ReceiveInboundSmsOutcome struct {
	Sms              *Sms
	Created          bool
	WebhooksEnqueued bool
}

// InboundSmsTransactionalStore is an optional extension implemented by SmsStore adapters
// (MemorySmsStore and adapters/postgres.SmsStore) to persist an inbound SMS/MMS, increment
// device.receivedSmsCount, deduplicate retries, and (when paired with a coupled transactional
// WebhookStore) enqueue matching webhooks atomically.
type InboundSmsTransactionalStore interface {
	ReceiveInboundSMS(ctx context.Context, params ReceiveInboundSmsParams) (ReceiveInboundSmsOutcome, error)
}

// WebhookCoupledSmsStore is an optional extension implemented by transactional SmsStore
// adapters that can enqueue WebhookNotification rows inside the same transaction when paired
// with their sibling WebhookStore backed by the same database handle or pool.
type WebhookCoupledSmsStore interface {
	CanEnqueueWebhooksWith(webhooks WebhookStore) bool
}

// AtomicSmsStatusStore is an optional extension implemented by SmsStore adapters
// (MemorySmsStore and adapters/postgres.SmsStore) to execute forward-only SMS status
// transitions and SmsBatch rollups atomically.
type AtomicSmsStatusStore interface {
	TransitionSMSStatus(ctx context.Context, params AtomicSmsStatusParams) (updated *Sms, transitioned bool, err error)
}

// BatchWithMessagesCreator is an optional extension implemented by SmsStore adapters
// (MemorySmsStore and adapters/postgres.SmsStore) to persist an SmsBatch and all of its
// initial Sms rows atomically in a single storage transaction.
type BatchWithMessagesCreator interface {
	CreateBatchWithMessages(ctx context.Context, batch NewSmsBatch, messages []NewSms) (*SmsBatch, []Sms, error)
}

// StalePendingSmsLister is an optional extension implemented by SmsStore adapters
// (MemorySmsStore and adapters/postgres.SmsStore) to list outbound (type = "SENT")
// Sms rows still in status = "pending" whose COALESCE(requestedAt, createdAt) <= olderThan,
// ordered oldest-first, for DISPATCH_INTERRUPTED orphan reconciliation.
type StalePendingSmsLister interface {
	ListStalePendingSent(ctx context.Context, deviceID string, olderThan time.Time, limit int) ([]Sms, error)
}

// StalePendingSmsCursor represents a keyset pagination cursor (created_at, id)
// for scanning stale pending SENT Sms rows past 500+ queued commands.
type StalePendingSmsCursor struct {
	CreatedAt time.Time
	ID        string
}

// StalePendingSmsCursorLister is an optional extension implemented by SmsStore adapters
// (MemorySmsStore and adapters/postgres.SmsStore) to keyset-paginate outbound (type = "SENT")
// Sms rows still in status = "pending" whose COALESCE(requestedAt, createdAt) <= olderThan,
// ordered strictly by (created_at ASC, id ASC).
type StalePendingSmsCursorLister interface {
	ListStalePendingSentAfter(ctx context.Context, deviceID string, olderThan time.Time, limit int, cursor *StalePendingSmsCursor) ([]Sms, error)
}

// SmsDispatchGuardStore is an optional extension implemented by SmsStore adapters
// (such as adapters/postgres.SmsStore) to publish and query a cross-process live-dispatch
// guard from before SmsBatch/Sms rows are inserted until command queueing finishes
// (spec/storage-contract.md).
type SmsDispatchGuardStore interface {
	AcquireDispatchGuard(ctx context.Context, deviceID string) (func(), error)
	HasActiveDispatch(ctx context.Context, deviceID string) (bool, error)
}

// WebhookDueClaimer is an optional extension implemented by WebhookStore adapters
// (MemoryWebhookStore and adapters/postgres.WebhookStore) to atomically claim and lease
// due notifications across concurrent delivery workers.
type WebhookDueClaimer interface {
	ClaimDueNotifications(ctx context.Context, now time.Time, limit int, leaseUntil time.Time) ([]WebhookNotification, error)
}

// WebhookFairClaimOptions controls per-subscription fairness and saturation exclusion
// when atomically claiming due webhook notifications.
type WebhookFairClaimOptions struct {
	MaxPerSubscription     int
	ExcludeSubscriptionIDs []string
}

// WebhookFairDueClaimer is an optional extension implemented by WebhookStore adapters
// (MemoryWebhookStore and adapters/postgres.WebhookStore) to claim due notifications
// round-robin across subscriptions while bounding per-subscription claims and skipping
// currently saturated subscriptions.
type WebhookFairDueClaimer interface {
	ClaimDueNotificationsFair(ctx context.Context, now time.Time, limit int, leaseUntil time.Time, opts WebhookFairClaimOptions) ([]WebhookNotification, error)
}

// WebhookStore owns WebhookSubscription and WebhookNotification rows (spec/storage-contract.md).
type WebhookStore interface {
	CreateSubscription(ctx context.Context, input NewWebhookSubscription) (*WebhookSubscription, error)
	GetSubscription(ctx context.Context, id string) (*WebhookSubscription, error)
	ListSubscriptions(ctx context.Context) ([]WebhookSubscription, error)
	UpdateSubscription(ctx context.Context, id string, input WebhookSubscriptionUpdate) (*WebhookSubscription, error)
	ListActiveSubscriptionsForEvent(ctx context.Context, event string) ([]WebhookSubscription, error)
	IncrementSubscriptionDeliveryStats(ctx context.Context, id string, ok bool) error

	CreateNotification(ctx context.Context, input NewWebhookNotification) (*WebhookNotification, error)
	ListNotifications(ctx context.Context, opts ListNotificationsOptions) (Paginated[WebhookNotification], error)
	ListDueNotifications(ctx context.Context, limit int) ([]WebhookNotification, error)
	UpdateNotification(ctx context.Context, id string, input WebhookNotificationUpdate) error
}

// Stores bundles the three core storage adapters.
type Stores struct {
	Devices  DeviceStore
	Sms      SmsStore
	Webhooks WebhookStore
}

// StateStore atomically reads and mutates SIMP v1 control state JSON objects (spec/core/transport.md).
// Callbacks passed to Transact must be synchronous and pure; if mutate returns an error, changes are not persisted.
// Read loads a snapshot without locking or persisting mutations made inside view.
type StateStore interface {
	Transact(ctx context.Context, key string, mutate func(state map[string]any) error) error
	Read(ctx context.Context, key string, view func(state map[string]any) error) error
}

// TransactState is a generic helper around StateStore.Transact returning a typed value.
func TransactState[T any](ctx context.Context, store StateStore, key string, fn func(state map[string]any) (T, error)) (T, error) {
	var out T
	err := store.Transact(ctx, key, func(state map[string]any) error {
		var innerErr error
		out, innerErr = fn(state)
		return innerErr
	})
	return out, err
}

// ReadState is a generic helper around StateStore.Read returning a typed value.
func ReadState[T any](ctx context.Context, store StateStore, key string, fn func(state map[string]any) (T, error)) (T, error) {
	var out T
	err := store.Read(ctx, key, func(state map[string]any) error {
		var innerErr error
		out, innerErr = fn(state)
		return innerErr
	})
	return out, err
}
