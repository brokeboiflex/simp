package simp

import (
	"context"
	"net/http"
	"time"
)

// SenderConfig configures a Sender facade.
type SenderConfig struct {
	Stores       Stores
	ServerSecret string
	Fcm          FcmConfig
	SmsTransport SmsTransport
	// OnEvent runs synchronously after receiveSMS or updateSMSStatus before responding to the phone.
	OnEvent func(ctx context.Context, event string, sms Sms) error
}

// Sender provides the high-level device, SMS/MMS, stats, and webhook facade over Stores.
type Sender struct {
	cfg       SenderConfig
	transport SmsTransport

	// OnDeviceUpdated runs after UpdateDevice persists changes (used by Gateway to tear down disabled sessions).
	OnDeviceUpdated func(ctx context.Context, device Device)
	// OnDeviceRevoked runs after RevokeDevice persists revocation (used by Gateway to clear burned streams & sessions).
	OnDeviceRevoked func(ctx context.Context, device Device)
}

// NewSender constructs a Sender from cfg.
func NewSender(cfg SenderConfig) (*Sender, error) {
	transport := cfg.SmsTransport
	if transport == nil {
		fcmClient, err := NewFcmClient(cfg.Fcm)
		if err != nil {
			return nil, err
		}
		transport = fcmClient
	}
	return &Sender{
		cfg:       cfg,
		transport: transport,
	}, nil
}

func (s *Sender) notify(ctx context.Context, event, smsID string) error {
	if s.cfg.Stores.Webhooks == nil {
		return nil
	}
	return EnqueueWebhook(ctx, s.cfg.Stores.Webhooks, event, smsID)
}

func (s *Sender) canEnqueueAtomicWebhooks() bool {
	if s.cfg.Stores.Sms == nil || s.cfg.Stores.Webhooks == nil {
		return false
	}
	coupled, ok := s.cfg.Stores.Sms.(WebhookCoupledSmsStore)
	return ok && coupled.CanEnqueueWebhooksWith(s.cfg.Stores.Webhooks)
}

func (s *Sender) RegisterDevice(ctx context.Context, input RegisterDeviceInput) (*RegisteredDevice, error) {
	return RegisterDevice(ctx, s.cfg.Stores.Devices, input)
}

func (s *Sender) UpdateDevice(ctx context.Context, deviceID string, input UpdateDeviceInput) (*Device, error) {
	dev, err := UpdateDevice(ctx, s.cfg.Stores.Devices, deviceID, input)
	if err != nil {
		return nil, err
	}
	if s.OnDeviceUpdated != nil {
		s.OnDeviceUpdated(ctx, *dev)
	}
	return dev, nil
}

func (s *Sender) RevokeDevice(ctx context.Context, deviceID string) (*Device, error) {
	dev, err := RevokeDevice(ctx, s.cfg.Stores.Devices, deviceID)
	if err != nil {
		return nil, err
	}
	if s.OnDeviceRevoked != nil {
		s.OnDeviceRevoked(ctx, *dev)
	}
	return dev, nil
}

func (s *Sender) RevokeDeviceWithUpdate(ctx context.Context, deviceID string, input UpdateDeviceInput) (*Device, error) {
	dev, err := RevokeDeviceWithUpdate(ctx, s.cfg.Stores.Devices, deviceID, input)
	if err != nil {
		return nil, err
	}
	if s.OnDeviceRevoked != nil {
		s.OnDeviceRevoked(ctx, *dev)
	}
	return dev, nil
}

func (s *Sender) GetDevice(ctx context.Context, deviceID string) (*Device, error) {
	return GetDevice(ctx, s.cfg.Stores.Devices, deviceID)
}

func (s *Sender) GetDevices(ctx context.Context) ([]Device, error) {
	return GetDevices(ctx, s.cfg.Stores.Devices)
}

func (s *Sender) SendSMS(ctx context.Context, input SendSMSInput) (*SendSMSResult, error) {
	return sendSMSInternal(ctx, s.cfg.Stores.Devices, s.cfg.Stores.Sms, s.transport, s.notify, s.canEnqueueAtomicWebhooks(), input)
}

func (s *Sender) SendBulkSMS(ctx context.Context, input SendBulkSMSInput) (*SendSMSResult, error) {
	return sendBulkSMSInternal(ctx, s.cfg.Stores.Devices, s.cfg.Stores.Sms, s.transport, s.notify, s.canEnqueueAtomicWebhooks(), input)
}

func (s *Sender) ReceiveSMS(ctx context.Context, input ReceiveSMSInput) (*Sms, error) {
	sms, created, err := receiveSMSInternal(ctx, s.cfg.Stores.Devices, s.cfg.Stores.Sms, s.notify, s.canEnqueueAtomicWebhooks(), input)
	if err != nil {
		return nil, err
	}
	if created && s.cfg.OnEvent != nil {
		if err := s.cfg.OnEvent(ctx, WebhookEventMessageReceived, *sms); err != nil {
			return nil, err
		}
	}
	return sms, nil
}

func (s *Sender) UpdateSMSStatus(ctx context.Context, input UpdateSMSStatusInput) (UpdateSMSStatusResult, error) {
	res, updated, transitionedEvent, err := updateSMSStatusWithRecord(ctx, s.cfg.Stores.Sms, s.notify, s.canEnqueueAtomicWebhooks(), input)
	if err != nil {
		return UpdateSMSStatusResult{}, err
	}
	if s.cfg.OnEvent != nil && transitionedEvent != "" && updated != nil {
		if err := s.cfg.OnEvent(ctx, transitionedEvent, *updated); err != nil {
			return UpdateSMSStatusResult{}, err
		}
	}
	return res, nil
}

func (s *Sender) GetMessages(ctx context.Context, deviceID string, opts ListSmsOptions) (Paginated[Sms], error) {
	return GetMessages(ctx, s.cfg.Stores.Sms, deviceID, opts)
}

func (s *Sender) GetReceivedSMS(ctx context.Context, deviceID string, opts ListSmsOptions) (Paginated[Sms], error) {
	return GetReceivedSMS(ctx, s.cfg.Stores.Sms, deviceID, opts)
}

func (s *Sender) GetSMS(ctx context.Context, deviceID, smsID string) (*Sms, error) {
	return GetSMS(ctx, s.cfg.Stores.Sms, deviceID, smsID)
}

func (s *Sender) GetSmsBatch(ctx context.Context, deviceID, batchID string) (*SmsBatchWithMessages, error) {
	return GetSmsBatch(ctx, s.cfg.Stores.Sms, deviceID, batchID)
}

func (s *Sender) GetMedia(ctx context.Context, deviceID, mediaID string) (*Media, error) {
	return GetMedia(ctx, s.cfg.Stores.Sms, deviceID, mediaID)
}

func (s *Sender) GetStats(ctx context.Context) (Stats, error) {
	totals, err := s.cfg.Stores.Devices.Totals(ctx)
	if err != nil {
		return Stats{}, err
	}
	return Stats{
		TotalSentSmsCount:     totals.TotalSent,
		TotalReceivedSmsCount: totals.TotalReceived,
		TotalDeviceCount:      totals.TotalDevices,
	}, nil
}

func (s *Sender) CreateWebhook(ctx context.Context, input NewWebhookSubscription) (*WebhookSubscription, error) {
	return CreateWebhook(ctx, s.cfg.Stores.Webhooks, input)
}

func (s *Sender) ListWebhooks(ctx context.Context) ([]WebhookSubscription, error) {
	return ListWebhooks(ctx, s.cfg.Stores.Webhooks)
}

func (s *Sender) GetWebhook(ctx context.Context, id string) (*WebhookSubscription, error) {
	return GetWebhook(ctx, s.cfg.Stores.Webhooks, id)
}

func (s *Sender) UpdateWebhook(ctx context.Context, id string, input WebhookSubscriptionUpdate) (*WebhookSubscription, error) {
	return UpdateWebhook(ctx, s.cfg.Stores.Webhooks, id, input)
}

func (s *Sender) ListNotifications(ctx context.Context, opts ListNotificationsOptions) (Paginated[WebhookNotification], error) {
	return ListNotifications(ctx, s.cfg.Stores.Webhooks, opts)
}

func (s *Sender) StartWebhookDelivery(ctx context.Context, interval time.Duration, httpClient ...*http.Client) func() {
	return StartWebhookDelivery(ctx, s.cfg.Stores.Webhooks, interval, httpClient...)
}
