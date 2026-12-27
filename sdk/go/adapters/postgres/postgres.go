package postgres

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"sort"
	"strings"
	"sync"
	"time"

	simp "github.com/brokeboiflex/simp/sdk/go"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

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

// DeviceStore implements simp.DeviceStore backed by pgxpool.Pool.
type DeviceStore struct {
	pool *pgxpool.Pool
}

func NewDeviceStore(pool *pgxpool.Pool) *DeviceStore {
	return &DeviceStore{pool: pool}
}

const deviceColumns = `id::text, enabled, fcm_token, api_key_hash, brand, manufacturer, model, serial, build_id, os, os_version, app_version_name, app_version_code, sim_card_count, sent_sms_count, received_sms_count, created_at, updated_at`

func scanDevice(row pgx.Row) (*simp.Device, error) {
	var d simp.Device
	err := row.Scan(
		&d.ID,
		&d.Enabled,
		&d.FcmToken,
		&d.ApiKeyHash,
		&d.Brand,
		&d.Manufacturer,
		&d.Model,
		&d.Serial,
		&d.BuildID,
		&d.OS,
		&d.OSVersion,
		&d.AppVersionName,
		&d.AppVersionCode,
		&d.SimCardCount,
		&d.SentSmsCount,
		&d.ReceivedSmsCount,
		&d.CreatedAt,
		&d.UpdatedAt,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	d.ID = simp.CanonicalID(d.ID)
	d.CreatedAt = d.CreatedAt.UTC()
	d.UpdatedAt = d.UpdatedAt.UTC()
	return &d, nil
}

func (s *DeviceStore) Create(ctx context.Context, input simp.NewDevice) (*simp.Device, error) {
	now := time.Now().UTC()
	row := s.pool.QueryRow(ctx, `
		INSERT INTO devices (
			enabled, fcm_token, api_key_hash, brand, manufacturer, model, serial, build_id,
			os, os_version, app_version_name, app_version_code, sim_card_count,
			sent_sms_count, received_sms_count, updated_at
		) VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,0,0,$14)
		RETURNING `+deviceColumns,
		input.Enabled,
		input.FcmToken,
		input.ApiKeyHash,
		input.Brand,
		input.Manufacturer,
		input.Model,
		input.Serial,
		input.BuildID,
		input.OS,
		input.OSVersion,
		input.AppVersionName,
		input.AppVersionCode,
		input.SimCardCount,
		now,
	)
	return scanDevice(row)
}

func (s *DeviceStore) GetByID(ctx context.Context, id string) (*simp.Device, error) {
	if !simp.IsUUID(id) {
		return nil, nil
	}
	row := s.pool.QueryRow(ctx, `SELECT `+deviceColumns+` FROM devices WHERE id = $1::uuid LIMIT 1`, simp.CanonicalID(id))
	return scanDevice(row)
}

func (s *DeviceStore) GetByApiKeyHash(ctx context.Context, apiKeyHash string) (*simp.Device, error) {
	if apiKeyHash == "" {
		return nil, nil
	}
	row := s.pool.QueryRow(ctx, `SELECT `+deviceColumns+` FROM devices WHERE api_key_hash = $1 LIMIT 1`, apiKeyHash)
	return scanDevice(row)
}

func (s *DeviceStore) Update(ctx context.Context, id string, input simp.DeviceUpdate) (*simp.Device, error) {
	if !simp.IsUUID(id) {
		return nil, nil
	}
	var sets []string
	var args []any
	addArg := func(col string, val any) {
		args = append(args, val)
		sets = append(sets, fmt.Sprintf("%s = $%d", col, len(args)))
	}

	addArg("updated_at", time.Now().UTC())
	if input.Enabled != nil {
		addArg("enabled", *input.Enabled)
	}
	if input.ClearApiKeyHash {
		addArg("api_key_hash", nil)
	}
	if input.FcmToken.Set {
		addArg("fcm_token", input.FcmToken.Ptr())
	}
	if input.Brand.Set {
		addArg("brand", input.Brand.Ptr())
	}
	if input.Manufacturer.Set {
		addArg("manufacturer", input.Manufacturer.Ptr())
	}
	if input.Model.Set {
		addArg("model", input.Model.Ptr())
	}
	if input.Serial.Set {
		addArg("serial", input.Serial.Ptr())
	}
	if input.BuildID.Set {
		addArg("build_id", input.BuildID.Ptr())
	}
	if input.OS.Set {
		addArg("os", input.OS.Ptr())
	}
	if input.OSVersion.Set {
		addArg("os_version", input.OSVersion.Ptr())
	}
	if input.AppVersionName.Set {
		addArg("app_version_name", input.AppVersionName.Ptr())
	}
	if input.AppVersionCode.Set {
		addArg("app_version_code", input.AppVersionCode.Ptr())
	}
	if input.SimCardCount.Set {
		addArg("sim_card_count", input.SimCardCount.Ptr())
	}

	cid := simp.CanonicalID(id)
	args = append(args, cid)
	if input.Enabled != nil && *input.Enabled && !input.ClearApiKeyHash {
		// Guard against concurrent revoke vs re-enable atomically in PostgreSQL:
		// a revoked device (api_key_hash IS NULL or '') can never be re-enabled.
		query := fmt.Sprintf(
			`UPDATE devices SET %s WHERE id = $%d::uuid AND api_key_hash IS NOT NULL AND api_key_hash <> '' RETURNING %s`,
			strings.Join(sets, ", "), len(args), deviceColumns,
		)
		updated, err := scanDevice(s.pool.QueryRow(ctx, query, args...))
		if err != nil {
			return nil, err
		}
		if updated != nil {
			return updated, nil
		}
		var exists bool
		if err := s.pool.QueryRow(ctx, `SELECT EXISTS(SELECT 1 FROM devices WHERE id = $1::uuid)`, cid).Scan(&exists); err != nil {
			return nil, err
		}
		if exists {
			return nil, simp.Conflict("The device key was revoked; enroll the phone again")
		}
		return nil, nil
	}

	query := fmt.Sprintf(`UPDATE devices SET %s WHERE id = $%d::uuid RETURNING %s`,
		strings.Join(sets, ", "), len(args), deviceColumns)
	return scanDevice(s.pool.QueryRow(ctx, query, args...))
}

func (s *DeviceStore) List(ctx context.Context) ([]simp.Device, error) {
	rows, err := s.pool.Query(ctx, `SELECT `+deviceColumns+` FROM devices ORDER BY created_at ASC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := []simp.Device{}
	for rows.Next() {
		d, sErr := scanDevice(rows)
		if sErr != nil {
			return nil, sErr
		}
		if d != nil {
			out = append(out, *d)
		}
	}
	return out, rows.Err()
}

func (s *DeviceStore) IncrementSentCount(ctx context.Context, id string, by int) error {
	if !simp.IsUUID(id) {
		return nil
	}
	_, err := s.pool.Exec(ctx,
		`UPDATE devices SET sent_sms_count = sent_sms_count + $1, updated_at = $2 WHERE id = $3::uuid`,
		by, time.Now().UTC(), simp.CanonicalID(id))
	return err
}

func (s *DeviceStore) IncrementReceivedCount(ctx context.Context, id string, by int) error {
	if !simp.IsUUID(id) {
		return nil
	}
	_, err := s.pool.Exec(ctx,
		`UPDATE devices SET received_sms_count = received_sms_count + $1, updated_at = $2 WHERE id = $3::uuid`,
		by, time.Now().UTC(), simp.CanonicalID(id))
	return err
}

func (s *DeviceStore) Totals(ctx context.Context) (simp.StatsTotals, error) {
	var t simp.StatsTotals
	err := s.pool.QueryRow(ctx, `
		SELECT COALESCE(SUM(sent_sms_count), 0)::bigint,
		       COALESCE(SUM(received_sms_count), 0)::bigint,
		       COUNT(*)::bigint
		FROM devices`).Scan(&t.TotalSent, &t.TotalReceived, &t.TotalDevices)
	return t, err
}

// SmsStore implements simp.SmsStore backed by pgxpool.Pool.
type SmsStore struct {
	pool *pgxpool.Pool

	dispatchMu     sync.Mutex
	totalActive    int
	deviceRefs     map[string]int
	lockedOnConn   map[string]bool
	lockConn       *pgxpool.Conn
	zombieLockConn *pgx.Conn
	discardOnIdle  bool
	keeperGen      uint64
	keeperRunning  bool
	keeperCancel   context.CancelFunc
}

var _ simp.SmsDispatchGuardStore = (*SmsStore)(nil)

func NewSmsStore(pool *pgxpool.Pool) *SmsStore {
	return &SmsStore{pool: pool}
}

func closeRawPgConnAsync(raw *pgx.Conn) {
	if raw == nil {
		return
	}
	go func() {
		closeCtx, cancel := context.WithTimeout(context.Background(), 250*time.Millisecond)
		_ = raw.Close(closeCtx)
		cancel()
	}()
}

func (s *SmsStore) closeZombieLockConnLocked() {
	if s.zombieLockConn == nil {
		return
	}
	raw := s.zombieLockConn
	s.zombieLockConn = nil
	closeRawPgConnAsync(raw)
}

func (s *SmsStore) discardDispatchConnLocked(preserveAsZombie bool) {
	s.discardOnIdle = false
	if s.lockConn == nil {
		s.lockedOnConn = nil
		return
	}
	hadLocks := len(s.lockedOnConn) > 0
	isClosed := s.lockConn.Conn().IsClosed()
	raw := s.lockConn.Hijack()
	s.lockConn = nil
	s.lockedOnConn = nil
	if preserveAsZombie && hadLocks && !isClosed && s.zombieLockConn == nil {
		s.zombieLockConn = raw
		return
	}
	closeRawPgConnAsync(raw)
}

func (s *SmsStore) collectMissingGuardDevicesLocked(targetDev string) []string {
	var missing []string
	for d, cnt := range s.deviceRefs {
		if cnt > 0 && !s.lockedOnConn[d] {
			missing = append(missing, d)
		}
	}
	if targetDev != "" && !s.lockedOnConn[targetDev] && s.deviceRefs[targetDev] <= 0 {
		missing = append(missing, targetDev)
	}
	if len(missing) > 1 {
		sort.Strings(missing)
	}
	return missing
}

func (s *SmsStore) ensureGuardLocksLocked(ctx context.Context, targetDev string, verifyExisting bool) error {
	if s.deviceRefs == nil {
		s.deviceRefs = make(map[string]int)
	}
	if s.lockedOnConn == nil {
		s.lockedOnConn = make(map[string]bool)
	}
	if s.lockConn != nil && (s.discardOnIdle || s.lockConn.Conn().IsClosed()) {
		s.discardDispatchConnLocked(false)
		s.lockedOnConn = make(map[string]bool)
	}

	for attempt := 0; attempt < 2; attempt++ {
		reused := s.lockConn != nil
		if !reused {
			conn, err := s.pool.Acquire(ctx)
			if err != nil {
				return err
			}
			s.lockConn = conn
			s.lockedOnConn = make(map[string]bool)
		}

		missing := s.collectMissingGuardDevicesLocked(targetDev)
		var lockErr error
		if len(missing) == 0 {
			if verifyExisting {
				_, lockErr = s.lockConn.Exec(ctx, "SELECT 1")
			}
		} else {
			for _, d := range missing {
				if _, err := s.lockConn.Exec(
					ctx,
					"SELECT pg_advisory_lock_shared(hashtext('simp_sms_dispatch'), hashtext($1))",
					d,
				); err != nil {
					lockErr = err
					break
				}
				s.lockedOnConn[d] = true
			}
		}
		if lockErr == nil {
			s.closeZombieLockConnLocked()
			return nil
		}

		s.discardDispatchConnLocked(true)
		s.lockedOnConn = make(map[string]bool)
		if !reused || ctx.Err() != nil {
			return lockErr
		}
	}
	return nil
}

func (s *SmsStore) startGuardKeeperLocked() {
	if s.keeperRunning || s.totalActive <= 0 {
		return
	}
	baseCtx, cancel := context.WithCancel(context.Background())
	s.keeperGen++
	gen := s.keeperGen
	s.keeperCancel = cancel
	s.keeperRunning = true
	go s.runDispatchGuardKeeper(gen, baseCtx)
}

func (s *SmsStore) stopGuardKeeperLocked() {
	if !s.keeperRunning {
		return
	}
	if s.keeperCancel != nil {
		s.keeperCancel()
		s.keeperCancel = nil
	}
	s.keeperRunning = false
	s.keeperGen++
}

func (s *SmsStore) runDispatchGuardKeeper(gen uint64, baseCtx context.Context) {
	ticker := time.NewTicker(150 * time.Millisecond)
	defer ticker.Stop()

	for {
		select {
		case <-baseCtx.Done():
			return
		case <-ticker.C:
		}

		s.dispatchMu.Lock()
		if !s.keeperRunning || s.keeperGen != gen || s.totalActive <= 0 {
			s.dispatchMu.Unlock()
			return
		}
		checkCtx, cancel := context.WithTimeout(baseCtx, time.Second)
		_ = s.ensureGuardLocksLocked(checkCtx, "", true)
		cancel()
		s.dispatchMu.Unlock()
	}
}

func (s *SmsStore) AcquireDispatchGuard(ctx context.Context, deviceID string) (func(), error) {
	if s == nil || s.pool == nil || !simp.IsUUID(deviceID) {
		return func() {}, nil
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	devID := simp.CanonicalID(deviceID)
	if cfg := s.pool.Config(); cfg != nil && cfg.MaxConns <= 1 {
		s.dispatchMu.Lock()
		if s.deviceRefs == nil {
			s.deviceRefs = make(map[string]int)
		}
		s.deviceRefs[devID]++
		s.totalActive++
		s.dispatchMu.Unlock()

		var singleOnce sync.Once
		return func() {
			singleOnce.Do(func() {
				s.dispatchMu.Lock()
				if s.deviceRefs[devID] <= 1 {
					delete(s.deviceRefs, devID)
				} else {
					s.deviceRefs[devID]--
				}
				if s.totalActive > 0 {
					s.totalActive--
				}
				s.dispatchMu.Unlock()
			})
		}, nil
	}

	s.dispatchMu.Lock()
	if err := s.ensureGuardLocksLocked(ctx, devID, true); err != nil {
		if s.totalActive == 0 {
			s.closeZombieLockConnLocked()
			if s.lockConn != nil {
				s.discardDispatchConnLocked(false)
			}
		}
		s.dispatchMu.Unlock()
		return nil, err
	}
	s.deviceRefs[devID]++
	s.totalActive++
	s.startGuardKeeperLocked()
	s.dispatchMu.Unlock()

	var once sync.Once
	return func() {
		once.Do(func() {
			s.dispatchMu.Lock()
			defer s.dispatchMu.Unlock()

			if s.deviceRefs[devID] <= 1 {
				delete(s.deviceRefs, devID)
				if s.lockConn != nil && s.lockedOnConn[devID] {
					unlockCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
					var unlocked bool
					uErr := s.lockConn.QueryRow(
						unlockCtx,
						"SELECT pg_advisory_unlock_shared(hashtext('simp_sms_dispatch'), hashtext($1))",
						devID,
					).Scan(&unlocked)
					cancel()
					if uErr != nil || !unlocked || s.lockConn.Conn().IsClosed() {
						s.discardDispatchConnLocked(false)
						s.lockedOnConn = make(map[string]bool)
					} else {
						delete(s.lockedOnConn, devID)
					}
				}
			} else {
				s.deviceRefs[devID]--
			}

			if s.totalActive > 0 {
				s.totalActive--
			}
			if s.totalActive == 0 {
				s.stopGuardKeeperLocked()
				s.closeZombieLockConnLocked()
				if s.lockConn != nil {
					if s.discardOnIdle || s.lockConn.Conn().IsClosed() {
						s.discardDispatchConnLocked(false)
					} else {
						s.lockConn.Release()
						s.lockConn = nil
						s.lockedOnConn = nil
					}
				}
			} else if s.lockConn == nil && len(s.deviceRefs) > 0 {
				reCtx, cancel := context.WithTimeout(context.Background(), time.Second)
				_ = s.ensureGuardLocksLocked(reCtx, "", false)
				cancel()
			}
		})
	}, nil
}

func (s *SmsStore) HasActiveDispatch(ctx context.Context, deviceID string) (bool, error) {
	if s == nil || s.pool == nil || !simp.IsUUID(deviceID) {
		return false, nil
	}
	devID := simp.CanonicalID(deviceID)
	if cfg := s.pool.Config(); cfg != nil && cfg.MaxConns <= 1 {
		s.dispatchMu.Lock()
		localRefs := s.deviceRefs[devID]
		s.dispatchMu.Unlock()
		if localRefs > 0 {
			var one int
			if err := s.pool.QueryRow(ctx, "SELECT 1").Scan(&one); err != nil {
				return false, err
			}
			return true, nil
		}
	}
	var active bool
	err := s.pool.QueryRow(
		ctx,
		`SELECT CASE
			WHEN pg_try_advisory_lock(hashtext('simp_sms_dispatch'), hashtext($1))
				THEN NOT pg_advisory_unlock(hashtext('simp_sms_dispatch'), hashtext($1))
			ELSE TRUE
		END AS active`,
		devID,
	).Scan(&active)
	return active, err
}

const batchColumns = `id::text, device_id::text, message, recipient_count, recipient_preview, status, error, completed_at, success_count, failure_count, created_at, updated_at`

func scanBatch(row pgx.Row) (*simp.SmsBatch, error) {
	var b simp.SmsBatch
	err := row.Scan(
		&b.ID,
		&b.DeviceID,
		&b.Message,
		&b.RecipientCount,
		&b.RecipientPreview,
		&b.Status,
		&b.Error,
		&b.CompletedAt,
		&b.SuccessCount,
		&b.FailureCount,
		&b.CreatedAt,
		&b.UpdatedAt,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	b.ID = simp.CanonicalID(b.ID)
	b.DeviceID = simp.CanonicalID(b.DeviceID)
	if b.CompletedAt != nil {
		t := b.CompletedAt.UTC()
		b.CompletedAt = &t
	}
	b.CreatedAt = b.CreatedAt.UTC()
	b.UpdatedAt = b.UpdatedAt.UTC()
	return &b, nil
}

func (s *SmsStore) CreateBatch(ctx context.Context, input simp.NewSmsBatch) (*simp.SmsBatch, error) {
	status := input.Status
	if status == "" {
		status = "pending"
	}
	now := time.Now().UTC()
	row := s.pool.QueryRow(ctx, `
		INSERT INTO sms_batches (
			device_id, message, recipient_count, recipient_preview, status, success_count, failure_count, updated_at
		) VALUES ($1::uuid, $2, $3, $4, $5, 0, 0, $6)
		RETURNING `+batchColumns,
		simp.CanonicalID(input.DeviceID),
		input.Message,
		input.RecipientCount,
		input.RecipientPreview,
		status,
		now,
	)
	return scanBatch(row)
}

func (s *SmsStore) GetBatchByID(ctx context.Context, id string) (*simp.SmsBatch, error) {
	if !simp.IsUUID(id) {
		return nil, nil
	}
	row := s.pool.QueryRow(ctx, `SELECT `+batchColumns+` FROM sms_batches WHERE id = $1::uuid LIMIT 1`, simp.CanonicalID(id))
	return scanBatch(row)
}

func (s *SmsStore) UpdateBatch(ctx context.Context, id string, input simp.SmsBatchUpdate) (*simp.SmsBatch, error) {
	if !simp.IsUUID(id) {
		return nil, nil
	}
	var sets []string
	var args []any
	addArg := func(col string, val any) {
		args = append(args, val)
		sets = append(sets, fmt.Sprintf("%s = $%d", col, len(args)))
	}
	addArg("updated_at", time.Now().UTC())
	if input.Status != nil {
		addArg("status", *input.Status)
	}
	if input.Error.Set {
		addArg("error", input.Error.Ptr())
	}
	if input.CompletedAt.Set {
		addArg("completed_at", input.CompletedAt.Ptr())
	}
	if input.SuccessCount != nil {
		addArg("success_count", *input.SuccessCount)
	}
	if input.FailureCount != nil {
		addArg("failure_count", *input.FailureCount)
	}
	args = append(args, simp.CanonicalID(id))
	query := fmt.Sprintf(`UPDATE sms_batches SET %s WHERE id = $%d::uuid RETURNING %s`,
		strings.Join(sets, ", "), len(args), batchColumns)
	return scanBatch(s.pool.QueryRow(ctx, query, args...))
}

const smsColumns = `id::text, device_id::text, sms_batch_id::text, message, subject, attachments, type, sender, recipient, status, received_at, requested_at, sent_at, delivered_at, failed_at, error_code, error_message, metadata, created_at, updated_at`

func scanSms(row pgx.Row) (*simp.Sms, error) {
	var m simp.Sms
	var rawAttachments []byte
	var rawMetadata []byte
	err := row.Scan(
		&m.ID,
		&m.DeviceID,
		&m.SmsBatchID,
		&m.Message,
		&m.Subject,
		&rawAttachments,
		&m.Type,
		&m.Sender,
		&m.Recipient,
		&m.Status,
		&m.ReceivedAt,
		&m.RequestedAt,
		&m.SentAt,
		&m.DeliveredAt,
		&m.FailedAt,
		&m.ErrorCode,
		&m.ErrorMessage,
		&rawMetadata,
		&m.CreatedAt,
		&m.UpdatedAt,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	m.ID = simp.CanonicalID(m.ID)
	m.DeviceID = simp.CanonicalID(m.DeviceID)
	if m.SmsBatchID != nil {
		cb := simp.CanonicalID(*m.SmsBatchID)
		m.SmsBatchID = &cb
	}
	if len(rawAttachments) > 0 && !bytes.Equal(bytes.TrimSpace(rawAttachments), []byte("null")) {
		if uErr := json.Unmarshal(rawAttachments, &m.Attachments); uErr != nil {
			return nil, uErr
		}
	}
	if len(rawMetadata) > 0 && !bytes.Equal(bytes.TrimSpace(rawMetadata), []byte("null")) {
		dec := json.NewDecoder(bytes.NewReader(rawMetadata))
		dec.UseNumber()
		if uErr := dec.Decode(&m.Metadata); uErr != nil {
			return nil, uErr
		}
	}
	for _, tp := range []**time.Time{&m.ReceivedAt, &m.RequestedAt, &m.SentAt, &m.DeliveredAt, &m.FailedAt} {
		if *tp != nil {
			ut := (**tp).UTC()
			*tp = &ut
		}
	}
	m.CreatedAt = m.CreatedAt.UTC()
	m.UpdatedAt = m.UpdatedAt.UTC()
	return &m, nil
}

func (s *SmsStore) Create(ctx context.Context, input simp.NewSms) (*simp.Sms, error) {
	status := input.Status
	if status == "" {
		if input.Type == "RECEIVED" {
			status = "received"
		} else {
			status = "pending"
		}
	}
	var attJSON []byte
	if input.Attachments != nil {
		var err error
		attJSON, err = json.Marshal(input.Attachments)
		if err != nil {
			return nil, err
		}
	}
	var metaJSON []byte
	if input.Metadata != nil {
		var err error
		metaJSON, err = json.Marshal(input.Metadata)
		if err != nil {
			return nil, err
		}
	}
	var batchID *string
	if input.SmsBatchID != nil {
		cb := simp.CanonicalID(*input.SmsBatchID)
		batchID = &cb
	}
	var explicitID *string
	if input.ID != nil && *input.ID != "" {
		cid := simp.CanonicalID(*input.ID)
		explicitID = &cid
	}
	now := time.Now().UTC()
	row := s.pool.QueryRow(ctx, `
		INSERT INTO sms (
			id, device_id, sms_batch_id, message, subject, attachments, type, recipient, sender,
			status, metadata, received_at, requested_at, updated_at
		) VALUES (COALESCE($1::uuid, gen_random_uuid()), $2::uuid, $3::uuid, $4, $5, $6::jsonb, $7, $8, $9, $10, $11::jsonb, $12, $13, $14)
		RETURNING `+smsColumns,
		explicitID,
		simp.CanonicalID(input.DeviceID),
		batchID,
		input.Message,
		input.Subject,
		attJSON,
		input.Type,
		input.Recipient,
		input.Sender,
		status,
		metaJSON,
		input.ReceivedAt,
		input.RequestedAt,
		now,
	)
	return scanSms(row)
}

func (s *SmsStore) CanEnqueueWebhooksWith(webhooks simp.WebhookStore) bool {
	if s == nil || s.pool == nil || webhooks == nil {
		return false
	}
	wh, ok := webhooks.(*WebhookStore)
	return ok && wh != nil && wh.pool == s.pool
}

func attachmentsDedupeSignatureJSON(atts []simp.MmsAttachment) ([]byte, error) {
	if len(atts) == 0 {
		return []byte("[]"), nil
	}
	tuples := make([][3]any, len(atts))
	for i, a := range atts {
		var nameVal any
		if a.Name != nil {
			nameVal = *a.Name
		}
		tuples[i] = [3]any{a.ContentType, nameVal, a.Size}
	}
	return json.Marshal(tuples)
}

func enqueueWebhooksInTx(ctx context.Context, tx pgx.Tx, event, canonicalSmsID string, now time.Time) error {
	rows, err := tx.Query(ctx,
		`SELECT id::text FROM webhook_subscriptions WHERE is_active = true AND $1 = ANY(events) ORDER BY created_at ASC`,
		event,
	)
	if err != nil {
		return err
	}
	var subIDs []string
	for rows.Next() {
		var subID string
		if sErr := rows.Scan(&subID); sErr != nil {
			rows.Close()
			return sErr
		}
		subIDs = append(subIDs, simp.CanonicalID(subID))
	}
	if rErr := rows.Err(); rErr != nil {
		rows.Close()
		return rErr
	}
	rows.Close()

	if len(subIDs) == 0 {
		return nil
	}
	payloadJSON, err := json.Marshal(map[string]any{
		"event": event,
		"smsId": canonicalSmsID,
	})
	if err != nil {
		return err
	}
	for _, subID := range subIDs {
		if _, iErr := tx.Exec(ctx, `
			INSERT INTO webhook_notifications (
				webhook_subscription_id, event, payload, sms_id,
				next_delivery_attempt_at, delivery_attempt_count, created_at, updated_at
			) VALUES ($1::uuid, $2, $3::jsonb, $4::uuid, $5, 0, $5, $5)`,
			subID,
			event,
			payloadJSON,
			canonicalSmsID,
			now,
		); iErr != nil {
			return iErr
		}
	}
	return nil
}

func (s *SmsStore) ReceiveInboundSMS(ctx context.Context, params simp.ReceiveInboundSmsParams) (simp.ReceiveInboundSmsOutcome, error) {
	targetDev := simp.CanonicalID(params.DeviceID)
	targetID := simp.CanonicalID(params.ID)
	if targetID == "" {
		targetID = simp.NewUUID()
	}

	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return simp.ReceiveInboundSmsOutcome{}, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	var lockedDevID string
	err = tx.QueryRow(ctx, `SELECT id::text FROM devices WHERE id = $1::uuid FOR UPDATE`, targetDev).Scan(&lockedDevID)
	if errors.Is(err, pgx.ErrNoRows) {
		return simp.ReceiveInboundSmsOutcome{}, simp.NotFound("Device not found")
	}
	if err != nil {
		return simp.ReceiveInboundSmsOutcome{}, err
	}

	existing, err := scanSms(tx.QueryRow(ctx, `SELECT `+smsColumns+` FROM sms WHERE id = $1::uuid LIMIT 1`, targetID))
	if err != nil {
		return simp.ReceiveInboundSmsOutcome{}, err
	}
	if existing != nil {
		if simp.CanonicalID(existing.DeviceID) != targetDev || !strings.EqualFold(existing.Type, "RECEIVED") {
			return simp.ReceiveInboundSmsOutcome{}, simp.Conflict("smsId already exists")
		}
		return simp.ReceiveInboundSmsOutcome{
			Sms:              existing,
			Created:          false,
			WebhooksEnqueued: params.AtomicWebhookEvent != "",
		}, nil
	}

	if !params.ExplicitSmsID && params.DeduplicateByTimestamp {
		subjVal := ""
		if params.Subject != nil {
			subjVal = *params.Subject
		}
		attSigJSON, sigErr := attachmentsDedupeSignatureJSON(params.Attachments)
		if sigErr != nil {
			return simp.ReceiveInboundSmsOutcome{}, sigErr
		}
		matched, qErr := scanSms(tx.QueryRow(ctx,
			`SELECT `+smsColumns+`
			 FROM sms
			 WHERE device_id = $1::uuid
			   AND type = 'RECEIVED'
			   AND received_at = $2
			   AND sender = $3
			   AND COALESCE(message, '') = $4
			   AND COALESCE(subject, '') = $5
			   AND COALESCE(
			     (
			       SELECT jsonb_agg(
			         jsonb_build_array(
			           elem->'contentType',
			           COALESCE(elem->'name', 'null'::jsonb),
			           elem->'size'
			         )
			         ORDER BY ord
			       )
			       FROM jsonb_array_elements(
			         CASE
			           WHEN jsonb_typeof(attachments) = 'array' THEN attachments
			           ELSE '[]'::jsonb
			         END
			       ) WITH ORDINALITY AS att_elem(elem, ord)
			     ),
			     '[]'::jsonb
			   ) = $6::jsonb
			 ORDER BY created_at ASC, id ASC
			 LIMIT 1`,
			targetDev,
			params.ReceivedAt.UTC(),
			params.Sender,
			params.Message,
			subjVal,
			string(attSigJSON),
		))
		if qErr != nil {
			return simp.ReceiveInboundSmsOutcome{}, qErr
		}
		if matched != nil {
			return simp.ReceiveInboundSmsOutcome{
				Sms:              matched,
				Created:          false,
				WebhooksEnqueued: params.AtomicWebhookEvent != "",
			}, nil
		}
	}

	var attJSON []byte
	if len(params.Attachments) > 0 {
		attJSON, err = json.Marshal(params.Attachments)
		if err != nil {
			return simp.ReceiveInboundSmsOutcome{}, err
		}
	}
	now := time.Now().UTC()
	msg := params.Message
	sender := params.Sender
	recAt := params.ReceivedAt.UTC()
	created, err := scanSms(tx.QueryRow(ctx, `
		INSERT INTO sms (
			id, device_id, message, subject, attachments, type, status, sender,
			received_at, created_at, updated_at
		) VALUES ($1::uuid, $2::uuid, $3, $4, $5::jsonb, 'RECEIVED', 'received', $6, $7, $8, $8)
		RETURNING `+smsColumns,
		targetID,
		targetDev,
		&msg,
		params.Subject,
		attJSON,
		&sender,
		recAt,
		now,
	))
	if err != nil {
		return simp.ReceiveInboundSmsOutcome{}, err
	}

	if _, err := tx.Exec(ctx,
		`UPDATE devices SET received_sms_count = received_sms_count + 1, updated_at = $2 WHERE id = $1::uuid`,
		targetDev,
		now,
	); err != nil {
		return simp.ReceiveInboundSmsOutcome{}, err
	}

	if params.AtomicWebhookEvent != "" {
		if err := enqueueWebhooksInTx(ctx, tx, params.AtomicWebhookEvent, targetID, now); err != nil {
			return simp.ReceiveInboundSmsOutcome{}, err
		}
	}

	if err := tx.Commit(ctx); err != nil {
		return simp.ReceiveInboundSmsOutcome{}, err
	}
	return simp.ReceiveInboundSmsOutcome{
		Sms:              created,
		Created:          true,
		WebhooksEnqueued: params.AtomicWebhookEvent != "",
	}, nil
}

func (s *SmsStore) CreateBatchWithMessages(ctx context.Context, batch simp.NewSmsBatch, messages []simp.NewSms) (*simp.SmsBatch, []simp.Sms, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return nil, nil, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	batchStatus := batch.Status
	if batchStatus == "" {
		batchStatus = "pending"
	}
	now := time.Now().UTC()
	createdBatch, err := scanBatch(tx.QueryRow(ctx, `
		INSERT INTO sms_batches (
			device_id, message, recipient_count, recipient_preview, status, success_count, failure_count, updated_at
		) VALUES ($1::uuid, $2, $3, $4, $5, 0, 0, $6)
		RETURNING `+batchColumns,
		simp.CanonicalID(batch.DeviceID),
		batch.Message,
		batch.RecipientCount,
		batch.RecipientPreview,
		batchStatus,
		now,
	))
	if err != nil {
		return nil, nil, err
	}

	createdMessages := make([]simp.Sms, 0, len(messages))
	const chunkSize = 250
	for start := 0; start < len(messages); start += chunkSize {
		chunk := messages[start:min(start+chunkSize, len(messages))]
		var q strings.Builder
		q.WriteString(`INSERT INTO sms (
			device_id, sms_batch_id, message, subject, attachments, type, recipient, sender,
			status, metadata, received_at, requested_at, updated_at
		) VALUES `)
		args := make([]any, 0, len(chunk)*13)
		for i, input := range chunk {
			if i > 0 {
				q.WriteString(", ")
			}
			status := input.Status
			if status == "" {
				if input.Type == "RECEIVED" {
					status = "received"
				} else {
					status = "pending"
				}
			}
			var attJSON []byte
			if input.Attachments != nil {
				attJSON, err = json.Marshal(input.Attachments)
				if err != nil {
					return nil, nil, err
				}
			}
			var metaJSON []byte
			if input.Metadata != nil {
				metaJSON, err = json.Marshal(input.Metadata)
				if err != nil {
					return nil, nil, err
				}
			}
			linkedBatchID := createdBatch.ID
			if input.SmsBatchID != nil && *input.SmsBatchID != "" {
				linkedBatchID = simp.CanonicalID(*input.SmsBatchID)
			}
			base := len(args)
			fmt.Fprintf(
				&q,
				"($%d::uuid, $%d::uuid, $%d, $%d, $%d::jsonb, $%d, $%d, $%d, $%d, $%d::jsonb, $%d, $%d, $%d)",
				base+1, base+2, base+3, base+4, base+5, base+6, base+7, base+8, base+9, base+10, base+11, base+12, base+13,
			)
			args = append(args,
				simp.CanonicalID(input.DeviceID),
				linkedBatchID,
				input.Message,
				input.Subject,
				attJSON,
				input.Type,
				input.Recipient,
				input.Sender,
				status,
				metaJSON,
				input.ReceivedAt,
				input.RequestedAt,
				now,
			)
		}
		q.WriteString(" RETURNING ")
		q.WriteString(smsColumns)

		rows, qErr := tx.Query(ctx, q.String(), args...)
		if qErr != nil {
			return nil, nil, qErr
		}
		for rows.Next() {
			item, sErr := scanSms(rows)
			if sErr != nil {
				rows.Close()
				return nil, nil, sErr
			}
			if item != nil {
				createdMessages = append(createdMessages, *item)
			}
		}
		if rErr := rows.Err(); rErr != nil {
			rows.Close()
			return nil, nil, rErr
		}
		rows.Close()
	}

	if err := tx.Commit(ctx); err != nil {
		return nil, nil, err
	}
	return createdBatch, createdMessages, nil
}

func (s *SmsStore) ListStalePendingSent(ctx context.Context, deviceID string, olderThan time.Time, limit int) ([]simp.Sms, error) {
	return s.ListStalePendingSentAfter(ctx, deviceID, olderThan, limit, nil)
}

func (s *SmsStore) ListStalePendingSentAfter(
	ctx context.Context,
	deviceID string,
	olderThan time.Time,
	limit int,
	cursor *simp.StalePendingSmsCursor,
) ([]simp.Sms, error) {
	if !simp.IsUUID(deviceID) {
		return []simp.Sms{}, nil
	}
	if limit <= 0 {
		limit = 200
	}
	bounded := max(1, min(limit, 500))

	var (
		rows pgx.Rows
		err  error
	)
	if cursor == nil {
		rows, err = s.pool.Query(ctx,
			`SELECT `+smsColumns+`
			 FROM sms
			 WHERE device_id = $1::uuid
			   AND type = 'SENT'
			   AND status = 'pending'
			   AND COALESCE(requested_at, created_at) <= $2
			 ORDER BY created_at ASC, id ASC
			 LIMIT $3`,
			simp.CanonicalID(deviceID),
			olderThan.UTC(),
			bounded,
		)
	} else {
		if !simp.IsUUID(cursor.ID) {
			return nil, simp.BadRequest("Invalid cursor id")
		}
		rows, err = s.pool.Query(ctx,
			`SELECT `+smsColumns+`
			 FROM sms
			 WHERE device_id = $1::uuid
			   AND type = 'SENT'
			   AND status = 'pending'
			   AND COALESCE(requested_at, created_at) <= $2
			   AND (created_at > $4 OR (created_at = $4 AND id > $5::uuid))
			 ORDER BY created_at ASC, id ASC
			 LIMIT $3`,
			simp.CanonicalID(deviceID),
			olderThan.UTC(),
			bounded,
			cursor.CreatedAt.UTC(),
			simp.CanonicalID(cursor.ID),
		)
	}
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := []simp.Sms{}
	for rows.Next() {
		item, sErr := scanSms(rows)
		if sErr != nil {
			return nil, sErr
		}
		if item != nil {
			out = append(out, *item)
		}
	}
	return out, rows.Err()
}

func (s *SmsStore) GetByID(ctx context.Context, id string) (*simp.Sms, error) {
	if !simp.IsUUID(id) {
		return nil, nil
	}
	row := s.pool.QueryRow(ctx, `SELECT `+smsColumns+` FROM sms WHERE id = $1::uuid LIMIT 1`, simp.CanonicalID(id))
	return scanSms(row)
}

func (s *SmsStore) Update(ctx context.Context, id string, input simp.SmsUpdate) (*simp.Sms, error) {
	if !simp.IsUUID(id) {
		return nil, nil
	}
	var sets []string
	var args []any
	addArg := func(col string, val any) {
		args = append(args, val)
		sets = append(sets, fmt.Sprintf("%s = $%d", col, len(args)))
	}
	addArg("updated_at", time.Now().UTC())
	if input.Status != nil {
		addArg("status", *input.Status)
	}
	if input.SentAt.Set {
		addArg("sent_at", input.SentAt.Ptr())
	}
	if input.DeliveredAt.Set {
		addArg("delivered_at", input.DeliveredAt.Ptr())
	}
	if input.FailedAt.Set {
		addArg("failed_at", input.FailedAt.Ptr())
	}
	if input.ErrorCode.Set {
		addArg("error_code", input.ErrorCode.Ptr())
	}
	if input.ErrorMessage.Set {
		addArg("error_message", input.ErrorMessage.Ptr())
	}
	args = append(args, simp.CanonicalID(id))
	query := fmt.Sprintf(`UPDATE sms SET %s WHERE id = $%d::uuid RETURNING %s`,
		strings.Join(sets, ", "), len(args), smsColumns)
	return scanSms(s.pool.QueryRow(ctx, query, args...))
}

func (s *SmsStore) TransitionSMSStatus(ctx context.Context, params simp.AtomicSmsStatusParams) (*simp.Sms, bool, error) {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return nil, false, err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	// Read immutable ownership & batch association first so parent sms_batches rows
	// are always locked BEFORE sms rows in deterministic UUID order (preventing deadlocks).
	var preDevID string
	var preBatchID *string
	err = tx.QueryRow(ctx,
		`SELECT device_id::text, sms_batch_id::text FROM sms WHERE id = $1::uuid`,
		params.SmsID,
	).Scan(&preDevID, &preBatchID)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, false, simp.NotFound("SMS not found")
	}
	if err != nil {
		return nil, false, err
	}
	if simp.CanonicalID(preDevID) != params.DeviceID {
		return nil, false, simp.Forbidden("SMS does not belong to this device")
	}

	batchIDSet := make(map[string]bool, 2)
	if preBatchID != nil && *preBatchID != "" {
		batchIDSet[simp.CanonicalID(*preBatchID)] = true
	}
	if params.RequestedBatchID != nil && *params.RequestedBatchID != "" {
		batchIDSet[simp.CanonicalID(*params.RequestedBatchID)] = true
	}
	var batchIDsToLock []string
	for bid := range batchIDSet {
		batchIDsToLock = append(batchIDsToLock, bid)
	}
	sort.Strings(batchIDsToLock)

	lockedBatchOwners := make(map[string]string, len(batchIDsToLock))
	for _, bid := range batchIDsToLock {
		var bOwner string
		bErr := tx.QueryRow(ctx,
			`SELECT device_id::text FROM sms_batches WHERE id = $1::uuid FOR UPDATE`,
			bid,
		).Scan(&bOwner)
		if errors.Is(bErr, pgx.ErrNoRows) {
			continue
		}
		if bErr != nil {
			return nil, false, bErr
		}
		lockedBatchOwners[bid] = simp.CanonicalID(bOwner)
	}

	if params.RequestedBatchID != nil {
		reqBid := simp.CanonicalID(*params.RequestedBatchID)
		if bOwner, exists := lockedBatchOwners[reqBid]; exists && bOwner != params.DeviceID {
			return nil, false, simp.Forbidden("SMS batch does not belong to this device")
		}
	}

	existing, err := scanSms(tx.QueryRow(ctx,
		`SELECT `+smsColumns+` FROM sms WHERE id = $1::uuid FOR UPDATE`,
		params.SmsID,
	))
	if err != nil {
		return nil, false, err
	}
	if existing == nil {
		return nil, false, simp.NotFound("SMS not found")
	}
	if simp.CanonicalID(existing.DeviceID) != params.DeviceID {
		return nil, false, simp.Forbidden("SMS does not belong to this device")
	}
	if strings.EqualFold(existing.Type, "RECEIVED") || strings.EqualFold(existing.Status, "received") {
		return nil, false, simp.BadRequest("Cannot update status of a received SMS")
	}

	rollupBatchID := ""
	if params.RequestedBatchID != nil {
		reqBid := simp.CanonicalID(*params.RequestedBatchID)
		if existing.SmsBatchID == nil || simp.CanonicalID(*existing.SmsBatchID) != reqBid {
			return nil, false, simp.BadRequest("SMS does not belong to the specified smsBatchId")
		}
		rollupBatchID = reqBid
	} else if existing.SmsBatchID != nil && *existing.SmsBatchID != "" {
		rollupBatchID = simp.CanonicalID(*existing.SmsBatchID)
	}

	current := strings.ToLower(strings.TrimSpace(existing.Status))
	if params.OnlyIfPending && current != "pending" {
		return existing, false, nil
	}
	normRank, _ := simp.SmsStatusRank(params.Status)
	currRank, _ := simp.SmsStatusRank(current)
	if normRank <= currRank || current == "delivered" || current == "failed" {
		if params.Status == "sent" && params.SentAt != nil && existing.SentAt == nil {
			now := time.Now().UTC()
			updated, uErr := scanSms(tx.QueryRow(ctx,
				`UPDATE sms SET sent_at = $1, updated_at = $2 WHERE id = $3::uuid RETURNING `+smsColumns,
				*params.SentAt, now, params.SmsID,
			))
			if uErr != nil {
				return nil, false, uErr
			}
			if err := tx.Commit(ctx); err != nil {
				return nil, false, err
			}
			return updated, false, nil
		}
		return existing, false, nil
	}

	now := time.Now().UTC()
	var sets []string
	var args []any
	addArg := func(col string, val any) {
		args = append(args, val)
		sets = append(sets, fmt.Sprintf("%s = $%d", col, len(args)))
	}
	addArg("updated_at", now)
	addArg("status", params.Status)
	switch params.Status {
	case "sent":
		if params.SentAt != nil {
			addArg("sent_at", *params.SentAt)
		}
	case "delivered":
		if params.DeliveredAt != nil {
			addArg("delivered_at", *params.DeliveredAt)
		}
	case "failed":
		if params.FailedAt != nil {
			addArg("failed_at", *params.FailedAt)
			addArg("error_code", params.ErrorCode)
			if params.ErrorMessage != nil {
				addArg("error_message", *params.ErrorMessage)
			} else {
				addArg("error_message", "Unknown error")
			}
		} else {
			if params.ErrorCode != nil {
				addArg("error_code", *params.ErrorCode)
			}
			if params.ErrorMessage != nil {
				addArg("error_message", *params.ErrorMessage)
			}
		}
	}
	args = append(args, params.SmsID)
	whereClause := fmt.Sprintf(`id = $%d::uuid`, len(args))
	if params.OnlyIfPending {
		whereClause += ` AND status = 'pending'`
	}
	if params.OnlyIfPending && params.ErrorCode != nil && *params.ErrorCode == "DISPATCH_INTERRUPTED" {
		whereClause += ` AND pg_try_advisory_xact_lock(hashtext('simp_sms_dispatch'), hashtext(device_id::text))`
	}
	updateQuery := fmt.Sprintf(`UPDATE sms SET %s WHERE %s RETURNING %s`,
		strings.Join(sets, ", "), whereClause, smsColumns)
	updated, err := scanSms(tx.QueryRow(ctx, updateQuery, args...))
	if err != nil {
		return nil, false, err
	}
	if updated == nil {
		if params.OnlyIfPending {
			return existing, false, nil
		}
		return nil, false, simp.NotFound("SMS not found")
	}

	if rollupBatchID != "" {
		rows, qErr := tx.Query(ctx,
			`SELECT status, attachments FROM sms WHERE sms_batch_id = $1::uuid`,
			rollupBatchID,
		)
		if qErr != nil {
			return nil, false, qErr
		}
		var siblings []simp.Sms
		for rows.Next() {
			var sib simp.Sms
			var rawAtts []byte
			if sErr := rows.Scan(&sib.Status, &rawAtts); sErr != nil {
				rows.Close()
				return nil, false, sErr
			}
			if len(rawAtts) > 0 && !bytes.Equal(bytes.TrimSpace(rawAtts), []byte("null")) {
				if uErr := json.Unmarshal(rawAtts, &sib.Attachments); uErr != nil {
					rows.Close()
					return nil, false, uErr
				}
			}
			siblings = append(siblings, sib)
		}
		if rErr := rows.Err(); rErr != nil {
			rows.Close()
			return nil, false, rErr
		}
		rows.Close()

		if batchPatch, hasPatch := simp.ComputeSmsBatchRollup(siblings, now); hasPatch {
			var bSets []string
			var bArgs []any
			addBatchArg := func(col string, val any) {
				bArgs = append(bArgs, val)
				bSets = append(bSets, fmt.Sprintf("%s = $%d", col, len(bArgs)))
			}
			addBatchArg("updated_at", now)
			if batchPatch.Status != nil {
				addBatchArg("status", *batchPatch.Status)
			}
			if batchPatch.CompletedAt.Set {
				addBatchArg("completed_at", batchPatch.CompletedAt.Ptr())
			}
			if batchPatch.SuccessCount != nil {
				addBatchArg("success_count", *batchPatch.SuccessCount)
			}
			if batchPatch.FailureCount != nil {
				addBatchArg("failure_count", *batchPatch.FailureCount)
			}
			bArgs = append(bArgs, rollupBatchID)
			bQuery := fmt.Sprintf(`UPDATE sms_batches SET %s WHERE id = $%d::uuid`,
				strings.Join(bSets, ", "), len(bArgs))
			if _, bErr := tx.Exec(ctx, bQuery, bArgs...); bErr != nil {
				return nil, false, bErr
			}
		}
	}

	if params.AtomicWebhookEvent != "" {
		if err := enqueueWebhooksInTx(ctx, tx, params.AtomicWebhookEvent, simp.CanonicalID(updated.ID), now); err != nil {
			return nil, false, err
		}
	}

	if err := tx.Commit(ctx); err != nil {
		return nil, false, err
	}
	if params.AtomicWebhookEvent != "" && params.WebhooksEnqueuedOut != nil {
		*params.WebhooksEnqueuedOut = true
	}
	return updated, true, nil
}

func (s *SmsStore) ListByDevice(ctx context.Context, deviceID string, opts simp.ListSmsOptions) (simp.Paginated[simp.Sms], error) {
	page, limit := normalizePageLimit(opts.Page, opts.Limit)
	if !simp.IsUUID(deviceID) {
		return simp.Paginated[simp.Sms]{
			Meta: simp.PageMeta{Page: page, Limit: limit, Total: 0, TotalPages: 0},
			Data: []simp.Sms{},
		}, nil
	}

	where := `device_id = $1::uuid`
	args := []any{simp.CanonicalID(deviceID)}
	switch opts.Type {
	case "sent":
		where += ` AND type = 'SENT'`
	case "received":
		where += ` AND type = 'RECEIVED'`
	}

	var total int
	if err := s.pool.QueryRow(ctx, `SELECT COUNT(*) FROM sms WHERE `+where, args...).Scan(&total); err != nil {
		return simp.Paginated[simp.Sms]{}, err
	}
	totalPages := 0
	if total > 0 {
		totalPages = int(math.Ceil(float64(total) / float64(limit)))
	}
	if total == 0 || page-1 > math.MaxInt/limit || (page-1)*limit >= total {
		return simp.Paginated[simp.Sms]{
			Meta: simp.PageMeta{
				Page:       page,
				Limit:      limit,
				Total:      total,
				TotalPages: totalPages,
			},
			Data: []simp.Sms{},
		}, nil
	}

	offset := (page - 1) * limit
	qArgs := append(args, limit, offset)
	rows, err := s.pool.Query(ctx,
		fmt.Sprintf(`SELECT %s FROM sms WHERE %s ORDER BY created_at DESC, id DESC LIMIT $%d OFFSET $%d`,
			smsColumns, where, len(qArgs)-1, len(qArgs)),
		qArgs...,
	)
	if err != nil {
		return simp.Paginated[simp.Sms]{}, err
	}
	defer rows.Close()

	data := []simp.Sms{}
	for rows.Next() {
		item, sErr := scanSms(rows)
		if sErr != nil {
			return simp.Paginated[simp.Sms]{}, sErr
		}
		if item != nil {
			data = append(data, *item)
		}
	}
	if err := rows.Err(); err != nil {
		return simp.Paginated[simp.Sms]{}, err
	}
	return simp.Paginated[simp.Sms]{
		Meta: simp.PageMeta{
			Page:       page,
			Limit:      limit,
			Total:      total,
			TotalPages: totalPages,
		},
		Data: data,
	}, nil
}

func (s *SmsStore) ListForBatch(ctx context.Context, batchID string) ([]simp.Sms, error) {
	if !simp.IsUUID(batchID) {
		return []simp.Sms{}, nil
	}
	rows, err := s.pool.Query(ctx, `SELECT `+smsColumns+` FROM sms WHERE sms_batch_id = $1::uuid ORDER BY created_at DESC`, simp.CanonicalID(batchID))
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := []simp.Sms{}
	for rows.Next() {
		item, sErr := scanSms(rows)
		if sErr != nil {
			return nil, sErr
		}
		if item != nil {
			out = append(out, *item)
		}
	}
	return out, rows.Err()
}

func (s *SmsStore) SaveMedia(ctx context.Context, input simp.NewMedia) (simp.MmsAttachment, error) {
	var att simp.MmsAttachment
	err := s.pool.QueryRow(ctx, `
		INSERT INTO sms_media (device_id, content_type, name, size, data)
		VALUES ($1::uuid, $2, $3, $4, $5)
		RETURNING id::text, content_type, name, size`,
		simp.CanonicalID(input.DeviceID),
		input.ContentType,
		input.Name,
		len(input.Data),
		input.Data,
	).Scan(&att.ID, &att.ContentType, &att.Name, &att.Size)
	att.ID = simp.CanonicalID(att.ID)
	return att, err
}

func (s *SmsStore) GetMedia(ctx context.Context, id string) (*simp.StoredMedia, error) {
	if !simp.IsUUID(id) {
		return nil, nil
	}
	var m simp.StoredMedia
	err := s.pool.QueryRow(ctx, `
		SELECT id::text, device_id::text, content_type, name, size, data, created_at
		FROM sms_media WHERE id = $1::uuid LIMIT 1`,
		simp.CanonicalID(id),
	).Scan(&m.ID, &m.DeviceID, &m.ContentType, &m.Name, &m.Size, &m.Data, &m.CreatedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	m.ID = simp.CanonicalID(m.ID)
	m.DeviceID = simp.CanonicalID(m.DeviceID)
	m.CreatedAt = m.CreatedAt.UTC()
	return &m, nil
}

// WebhookStore implements simp.WebhookStore backed by pgxpool.Pool.
type WebhookStore struct {
	pool *pgxpool.Pool
}

func NewWebhookStore(pool *pgxpool.Pool) *WebhookStore {
	return &WebhookStore{pool: pool}
}

const subColumns = `id::text, is_active, events, delivery_url, signing_secret, successful_delivery_count, delivery_failure_count, delivery_attempt_count, last_delivery_attempt_at, last_delivery_success_at, last_delivery_failure_at, created_at, updated_at`

func scanSub(row pgx.Row) (*simp.WebhookSubscription, error) {
	var sub simp.WebhookSubscription
	err := row.Scan(
		&sub.ID,
		&sub.IsActive,
		&sub.Events,
		&sub.DeliveryURL,
		&sub.SigningSecret,
		&sub.SuccessfulDeliveryCount,
		&sub.DeliveryFailureCount,
		&sub.DeliveryAttemptCount,
		&sub.LastDeliveryAttemptAt,
		&sub.LastDeliverySuccessAt,
		&sub.LastDeliveryFailureAt,
		&sub.CreatedAt,
		&sub.UpdatedAt,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	sub.ID = simp.CanonicalID(sub.ID)
	if sub.Events == nil {
		sub.Events = []string{}
	}
	for _, tp := range []**time.Time{&sub.LastDeliveryAttemptAt, &sub.LastDeliverySuccessAt, &sub.LastDeliveryFailureAt} {
		if *tp != nil {
			ut := (**tp).UTC()
			*tp = &ut
		}
	}
	sub.CreatedAt = sub.CreatedAt.UTC()
	sub.UpdatedAt = sub.UpdatedAt.UTC()
	return &sub, nil
}

func (s *WebhookStore) CreateSubscription(ctx context.Context, input simp.NewWebhookSubscription) (*simp.WebhookSubscription, error) {
	active := true
	if input.IsActive != nil {
		active = *input.IsActive
	}
	now := time.Now().UTC()
	row := s.pool.QueryRow(ctx, `
		INSERT INTO webhook_subscriptions (
			is_active, events, delivery_url, signing_secret,
			successful_delivery_count, delivery_failure_count, delivery_attempt_count, updated_at
		) VALUES ($1, $2, $3, $4, 0, 0, 0, $5)
		RETURNING `+subColumns,
		active,
		input.Events,
		input.DeliveryURL,
		input.SigningSecret,
		now,
	)
	return scanSub(row)
}

func (s *WebhookStore) GetSubscription(ctx context.Context, id string) (*simp.WebhookSubscription, error) {
	if !simp.IsUUID(id) {
		return nil, nil
	}
	row := s.pool.QueryRow(ctx, `SELECT `+subColumns+` FROM webhook_subscriptions WHERE id = $1::uuid LIMIT 1`, simp.CanonicalID(id))
	return scanSub(row)
}

func (s *WebhookStore) ListSubscriptions(ctx context.Context) ([]simp.WebhookSubscription, error) {
	rows, err := s.pool.Query(ctx, `SELECT `+subColumns+` FROM webhook_subscriptions ORDER BY created_at ASC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := []simp.WebhookSubscription{}
	for rows.Next() {
		sub, sErr := scanSub(rows)
		if sErr != nil {
			return nil, sErr
		}
		if sub != nil {
			out = append(out, *sub)
		}
	}
	return out, rows.Err()
}

func (s *WebhookStore) UpdateSubscription(ctx context.Context, id string, input simp.WebhookSubscriptionUpdate) (*simp.WebhookSubscription, error) {
	if !simp.IsUUID(id) {
		return nil, nil
	}
	var sets []string
	var args []any
	addArg := func(col string, val any) {
		args = append(args, val)
		sets = append(sets, fmt.Sprintf("%s = $%d", col, len(args)))
	}
	addArg("updated_at", time.Now().UTC())
	if input.IsActive != nil {
		addArg("is_active", *input.IsActive)
	}
	if input.Events != nil {
		addArg("events", input.Events)
	}
	if input.DeliveryURL != nil {
		addArg("delivery_url", *input.DeliveryURL)
	}
	if input.SigningSecret != nil {
		addArg("signing_secret", *input.SigningSecret)
	}
	args = append(args, simp.CanonicalID(id))
	query := fmt.Sprintf(`UPDATE webhook_subscriptions SET %s WHERE id = $%d::uuid RETURNING %s`,
		strings.Join(sets, ", "), len(args), subColumns)
	return scanSub(s.pool.QueryRow(ctx, query, args...))
}

func (s *WebhookStore) ListActiveSubscriptionsForEvent(ctx context.Context, event string) ([]simp.WebhookSubscription, error) {
	rows, err := s.pool.Query(ctx,
		`SELECT `+subColumns+` FROM webhook_subscriptions WHERE is_active = true AND $1 = ANY(events) ORDER BY created_at ASC`,
		event)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := []simp.WebhookSubscription{}
	for rows.Next() {
		sub, sErr := scanSub(rows)
		if sErr != nil {
			return nil, sErr
		}
		if sub != nil {
			out = append(out, *sub)
		}
	}
	return out, rows.Err()
}

func (s *WebhookStore) IncrementSubscriptionDeliveryStats(ctx context.Context, id string, ok bool) error {
	if !simp.IsUUID(id) {
		return nil
	}
	now := time.Now().UTC()
	if ok {
		_, err := s.pool.Exec(ctx, `
			UPDATE webhook_subscriptions
			SET delivery_attempt_count = delivery_attempt_count + 1,
			    successful_delivery_count = successful_delivery_count + 1,
			    last_delivery_attempt_at = $1,
			    last_delivery_success_at = $1,
			    updated_at = $1
			WHERE id = $2::uuid`, now, simp.CanonicalID(id))
		return err
	}
	_, err := s.pool.Exec(ctx, `
		UPDATE webhook_subscriptions
		SET delivery_attempt_count = delivery_attempt_count + 1,
		    delivery_failure_count = delivery_failure_count + 1,
		    last_delivery_attempt_at = $1,
		    last_delivery_failure_at = $1,
		    updated_at = $1
		WHERE id = $2::uuid`, now, simp.CanonicalID(id))
	return err
}

const notifColumns = `id::text, webhook_subscription_id::text, event, payload, sms_id::text, delivered_at, last_delivery_attempt_at, next_delivery_attempt_at, delivery_attempt_count, delivery_attempt_aborted_at, created_at, updated_at`

func scanNotif(row pgx.Row) (*simp.WebhookNotification, error) {
	var n simp.WebhookNotification
	var rawPayload []byte
	err := row.Scan(
		&n.ID,
		&n.WebhookSubscriptionID,
		&n.Event,
		&rawPayload,
		&n.SmsID,
		&n.DeliveredAt,
		&n.LastDeliveryAttemptAt,
		&n.NextDeliveryAttemptAt,
		&n.DeliveryAttemptCount,
		&n.DeliveryAttemptAbortedAt,
		&n.CreatedAt,
		&n.UpdatedAt,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	n.ID = simp.CanonicalID(n.ID)
	n.WebhookSubscriptionID = simp.CanonicalID(n.WebhookSubscriptionID)
	if n.SmsID != nil {
		cs := simp.CanonicalID(*n.SmsID)
		n.SmsID = &cs
	}
	if len(rawPayload) > 0 {
		dec := json.NewDecoder(bytes.NewReader(rawPayload))
		dec.UseNumber()
		if dErr := dec.Decode(&n.Payload); dErr != nil {
			return nil, dErr
		}
	}
	if n.Payload == nil {
		n.Payload = map[string]any{}
	}
	for _, tp := range []**time.Time{&n.DeliveredAt, &n.LastDeliveryAttemptAt, &n.NextDeliveryAttemptAt, &n.DeliveryAttemptAbortedAt} {
		if *tp != nil {
			ut := (**tp).UTC()
			*tp = &ut
		}
	}
	n.CreatedAt = n.CreatedAt.UTC()
	n.UpdatedAt = n.UpdatedAt.UTC()
	return &n, nil
}

func (s *WebhookStore) CreateNotification(ctx context.Context, input simp.NewWebhookNotification) (*simp.WebhookNotification, error) {
	payloadJSON, err := json.Marshal(input.Payload)
	if err != nil {
		return nil, err
	}
	var smsID *string
	if input.SmsID != nil {
		cs := simp.CanonicalID(*input.SmsID)
		smsID = &cs
	}
	now := time.Now().UTC()
	row := s.pool.QueryRow(ctx, `
		INSERT INTO webhook_notifications (
			webhook_subscription_id, event, payload, sms_id, next_delivery_attempt_at,
			delivery_attempt_count, updated_at
		) VALUES ($1::uuid, $2, $3::jsonb, $4::uuid, $5, 0, $6)
		RETURNING `+notifColumns,
		simp.CanonicalID(input.WebhookSubscriptionID),
		input.Event,
		payloadJSON,
		smsID,
		input.NextDeliveryAttemptAt,
		now,
	)
	return scanNotif(row)
}

func (s *WebhookStore) ListNotifications(ctx context.Context, opts simp.ListNotificationsOptions) (simp.Paginated[simp.WebhookNotification], error) {
	page, limit := normalizePageLimit(opts.Page, opts.Limit)
	var conds []string
	var args []any

	if opts.WebhookSubscriptionID != "" {
		if !simp.IsUUID(opts.WebhookSubscriptionID) {
			return simp.Paginated[simp.WebhookNotification]{
				Meta: simp.PageMeta{Page: page, Limit: limit, Total: 0, TotalPages: 0},
				Data: []simp.WebhookNotification{},
			}, nil
		}
		args = append(args, simp.CanonicalID(opts.WebhookSubscriptionID))
		conds = append(conds, fmt.Sprintf("webhook_subscription_id = $%d::uuid", len(args)))
	}
	if opts.Event != "" {
		args = append(args, opts.Event)
		conds = append(conds, fmt.Sprintf("event = $%d", len(args)))
	}
	where := "TRUE"
	if len(conds) > 0 {
		where = strings.Join(conds, " AND ")
	}

	var total int
	if err := s.pool.QueryRow(ctx, `SELECT COUNT(*) FROM webhook_notifications WHERE `+where, args...).Scan(&total); err != nil {
		return simp.Paginated[simp.WebhookNotification]{}, err
	}
	totalPages := 0
	if total > 0 {
		totalPages = int(math.Ceil(float64(total) / float64(limit)))
	}
	if total == 0 || page-1 > math.MaxInt/limit || (page-1)*limit >= total {
		return simp.Paginated[simp.WebhookNotification]{
			Meta: simp.PageMeta{
				Page:       page,
				Limit:      limit,
				Total:      total,
				TotalPages: totalPages,
			},
			Data: []simp.WebhookNotification{},
		}, nil
	}

	offset := (page - 1) * limit
	qArgs := append(args, limit, offset)
	rows, err := s.pool.Query(ctx,
		fmt.Sprintf(`SELECT %s FROM webhook_notifications WHERE %s ORDER BY created_at DESC, id DESC LIMIT $%d OFFSET $%d`,
			notifColumns, where, len(qArgs)-1, len(qArgs)),
		qArgs...,
	)
	if err != nil {
		return simp.Paginated[simp.WebhookNotification]{}, err
	}
	defer rows.Close()

	data := []simp.WebhookNotification{}
	for rows.Next() {
		item, sErr := scanNotif(rows)
		if sErr != nil {
			return simp.Paginated[simp.WebhookNotification]{}, sErr
		}
		if item != nil {
			data = append(data, *item)
		}
	}
	if err := rows.Err(); err != nil {
		return simp.Paginated[simp.WebhookNotification]{}, err
	}
	return simp.Paginated[simp.WebhookNotification]{
		Meta: simp.PageMeta{
			Page:       page,
			Limit:      limit,
			Total:      total,
			TotalPages: totalPages,
		},
		Data: data,
	}, nil
}

func (s *WebhookStore) ListDueNotifications(ctx context.Context, limit int) ([]simp.WebhookNotification, error) {
	if limit <= 0 {
		limit = 50
	}
	rows, err := s.pool.Query(ctx, `
		SELECT `+notifColumns+`
		FROM webhook_notifications
		WHERE next_delivery_attempt_at IS NOT NULL
		  AND next_delivery_attempt_at <= $1
		  AND delivered_at IS NULL
		  AND delivery_attempt_aborted_at IS NULL
		  AND webhook_subscription_id IN (SELECT id FROM webhook_subscriptions)
		ORDER BY next_delivery_attempt_at ASC
		LIMIT $2`,
		time.Now().UTC(), limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := []simp.WebhookNotification{}
	for rows.Next() {
		item, sErr := scanNotif(rows)
		if sErr != nil {
			return nil, sErr
		}
		if item != nil {
			out = append(out, *item)
		}
	}
	return out, rows.Err()
}

func (s *WebhookStore) ClaimDueNotifications(ctx context.Context, now time.Time, limit int, leaseUntil time.Time) ([]simp.WebhookNotification, error) {
	if limit <= 0 {
		limit = 50
	}
	return s.ClaimDueNotificationsFair(ctx, now, limit, leaseUntil, simp.WebhookFairClaimOptions{
		MaxPerSubscription: limit,
	})
}

func (s *WebhookStore) ClaimDueNotificationsFair(
	ctx context.Context,
	now time.Time,
	limit int,
	leaseUntil time.Time,
	opts simp.WebhookFairClaimOptions,
) ([]simp.WebhookNotification, error) {
	if limit <= 0 {
		limit = 50
	}
	maxPerSub := opts.MaxPerSubscription
	if maxPerSub <= 0 {
		maxPerSub = limit
	}
	excludeIDs := make([]string, 0, len(opts.ExcludeSubscriptionIDs))
	for _, rawID := range opts.ExcludeSubscriptionIDs {
		if simp.IsUUID(rawID) {
			excludeIDs = append(excludeIDs, simp.CanonicalID(rawID))
		}
	}

	nowUTC := now.UTC()
	leaseUTC := leaseUntil.UTC()
	rows, err := s.pool.Query(ctx, `
		WITH ranked AS (
			SELECT
				n.id,
				n.next_delivery_attempt_at AS prev_due_at,
				n.created_at AS prev_created_at,
				ROW_NUMBER() OVER (
					PARTITION BY n.webhook_subscription_id
					ORDER BY n.next_delivery_attempt_at ASC, n.created_at ASC, n.id ASC
				) AS sub_rn
			FROM webhook_notifications n
			WHERE n.next_delivery_attempt_at IS NOT NULL
			  AND n.next_delivery_attempt_at <= $1
			  AND n.delivered_at IS NULL
			  AND n.delivery_attempt_aborted_at IS NULL
			  AND NOT (n.webhook_subscription_id = ANY(COALESCE($5::uuid[], '{}'::uuid[])))
			  AND EXISTS (
				SELECT 1 FROM webhook_subscriptions s WHERE s.id = n.webhook_subscription_id
			  )
		),
		candidates AS (
			SELECT id, sub_rn, prev_due_at, prev_created_at
			FROM ranked
			WHERE sub_rn <= $4
			ORDER BY sub_rn ASC, prev_due_at ASC, prev_created_at ASC, id ASC
			LIMIT $2
		),
		due AS (
			SELECT wn.id, c.sub_rn, c.prev_due_at, c.prev_created_at
			FROM webhook_notifications wn
			JOIN candidates c ON c.id = wn.id
			WHERE wn.delivered_at IS NULL
			  AND wn.delivery_attempt_aborted_at IS NULL
			  AND wn.next_delivery_attempt_at IS NOT NULL
			  AND wn.next_delivery_attempt_at <= $1
			ORDER BY wn.id
			FOR UPDATE OF wn SKIP LOCKED
		),
		claimed AS (
			UPDATE webhook_notifications wn
			SET next_delivery_attempt_at = $3,
			    updated_at = $1
			FROM due
			WHERE wn.id = due.id
			RETURNING
				wn.id,
				wn.webhook_subscription_id,
				wn.event,
				wn.payload,
				wn.sms_id,
				wn.delivered_at,
				wn.last_delivery_attempt_at,
				wn.next_delivery_attempt_at,
				wn.delivery_attempt_count,
				wn.delivery_attempt_aborted_at,
				wn.created_at,
				wn.updated_at,
				due.sub_rn AS _sub_rn,
				due.prev_due_at AS _prev_due_at,
				due.prev_created_at AS _prev_created_at
		)
		SELECT `+notifColumns+`
		FROM claimed
		ORDER BY _sub_rn ASC, _prev_due_at ASC, _prev_created_at ASC, id ASC`,
		nowUTC, limit, leaseUTC, maxPerSub, excludeIDs)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := []simp.WebhookNotification{}
	for rows.Next() {
		item, sErr := scanNotif(rows)
		if sErr != nil {
			return nil, sErr
		}
		if item != nil {
			out = append(out, *item)
		}
	}
	return out, rows.Err()
}

func (s *WebhookStore) UpdateNotification(ctx context.Context, id string, input simp.WebhookNotificationUpdate) error {
	if !simp.IsUUID(id) {
		return nil
	}
	var sets []string
	var args []any
	addArg := func(col string, val any) {
		args = append(args, val)
		sets = append(sets, fmt.Sprintf("%s = $%d", col, len(args)))
	}
	addArg("updated_at", time.Now().UTC())
	if input.DeliveredAt.Set {
		addArg("delivered_at", input.DeliveredAt.Ptr())
	}
	if input.LastDeliveryAttemptAt.Set {
		addArg("last_delivery_attempt_at", input.LastDeliveryAttemptAt.Ptr())
	}
	if input.NextDeliveryAttemptAt.Set {
		addArg("next_delivery_attempt_at", input.NextDeliveryAttemptAt.Ptr())
	}
	if input.DeliveryAttemptCount != nil {
		addArg("delivery_attempt_count", *input.DeliveryAttemptCount)
	}
	if input.DeliveryAttemptAbortedAt.Set {
		addArg("delivery_attempt_aborted_at", input.DeliveryAttemptAbortedAt.Ptr())
	}
	args = append(args, simp.CanonicalID(id))
	query := fmt.Sprintf(
		`UPDATE webhook_notifications SET %s WHERE id = $%d::uuid AND delivered_at IS NULL AND delivery_attempt_aborted_at IS NULL`,
		strings.Join(sets, ", "), len(args),
	)
	_, err := s.pool.Exec(ctx, query, args...)
	return err
}

// NewStores builds a complete simp.Stores bundle backed by pool.
func NewStores(pool *pgxpool.Pool) simp.Stores {
	return simp.Stores{
		Devices:  NewDeviceStore(pool),
		Sms:      NewSmsStore(pool),
		Webhooks: NewWebhookStore(pool),
	}
}

// StateStore implements simp.StateStore using row-level locking on simp_state.
type StateStore struct {
	pool *pgxpool.Pool
}

func NewStateStore(pool *pgxpool.Pool) *StateStore {
	return &StateStore{pool: pool}
}

func decodeJSONObject(raw []byte) (map[string]any, error) {
	if len(raw) == 0 {
		return map[string]any{}, nil
	}
	var obj map[string]any
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if err := dec.Decode(&obj); err != nil {
		return nil, err
	}
	if obj == nil {
		obj = map[string]any{}
	}
	return obj, nil
}

func acquireDeviceDispatchTxLockIfNeeded(ctx context.Context, tx pgx.Tx, key string) error {
	if strings.HasPrefix(key, "device:") && simp.IsUUID(key[7:]) {
		devID := simp.CanonicalID(key[7:])
		if simp.HasActiveSmsDispatch(devID) {
			_, err := tx.Exec(
				ctx,
				"SELECT pg_advisory_xact_lock_shared(hashtext('simp_sms_dispatch'), hashtext($1))",
				devID,
			)
			return err
		}
	}
	return nil
}

func (s *StateStore) Transact(ctx context.Context, key string, mutate func(state map[string]any) error) error {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	if err := acquireDeviceDispatchTxLockIfNeeded(ctx, tx, key); err != nil {
		return err
	}

	var raw []byte
	err = tx.QueryRow(ctx, `SELECT data FROM simp_state WHERE id = $1 FOR UPDATE`, key).Scan(&raw)
	if errors.Is(err, pgx.ErrNoRows) {
		if _, err := tx.Exec(ctx, `INSERT INTO simp_state (id, data) VALUES ($1, '{}'::jsonb) ON CONFLICT (id) DO NOTHING`, key); err != nil {
			return err
		}
		if err := tx.QueryRow(ctx, `SELECT data FROM simp_state WHERE id = $1 FOR UPDATE`, key).Scan(&raw); err != nil {
			return err
		}
	} else if err != nil {
		return err
	}
	obj, err := decodeJSONObject(raw)
	if err != nil {
		return err
	}
	if err := mutate(obj); err != nil {
		return err
	}
	encoded, err := json.Marshal(obj)
	if err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `UPDATE simp_state SET data = $2::jsonb WHERE id = $1`, key, encoded); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

func enqueueDeviceEventWebhooksInTx(ctx context.Context, tx pgx.Tx, deviceID string, ev simp.DeviceEvent, now time.Time) error {
	rows, err := tx.Query(ctx,
		`SELECT id::text FROM webhook_subscriptions WHERE is_active = true AND $1 = ANY(events) ORDER BY created_at ASC`,
		ev.Type,
	)
	if err != nil {
		return err
	}
	var subIDs []string
	for rows.Next() {
		var subID string
		if sErr := rows.Scan(&subID); sErr != nil {
			rows.Close()
			return sErr
		}
		subIDs = append(subIDs, simp.CanonicalID(subID))
	}
	if rErr := rows.Err(); rErr != nil {
		rows.Close()
		return rErr
	}
	rows.Close()

	if len(subIDs) == 0 {
		return nil
	}
	payloadJSON, err := json.Marshal(map[string]any{
		"event":     ev.Type,
		"deviceId":  simp.CanonicalID(deviceID),
		"eventId":   ev.ID,
		"sequence":  ev.Sequence,
		"data":      ev.Data,
		"createdAt": ev.CreatedAt,
	})
	if err != nil {
		return err
	}
	for _, subID := range subIDs {
		if _, iErr := tx.Exec(ctx, `
			INSERT INTO webhook_notifications (
				webhook_subscription_id, event, payload, sms_id,
				next_delivery_attempt_at, delivery_attempt_count, created_at, updated_at
			)
			SELECT $1::uuid, $2::text, $3::jsonb, NULL::uuid, $4::timestamptz, 0, $4::timestamptz, $4::timestamptz
			WHERE NOT EXISTS (
				SELECT 1 FROM webhook_notifications wn
				WHERE wn.webhook_subscription_id = $1::uuid
				  AND wn.event = $2::text
				  AND wn.payload->>'eventId' = $5::text
			)`,
			subID,
			ev.Type,
			payloadJSON,
			now,
			ev.ID,
		); iErr != nil {
			return iErr
		}
	}
	return nil
}

func (s *StateStore) TransactWithDeviceEventWebhook(
	ctx context.Context,
	key string,
	webhooks simp.WebhookStore,
	mutate func(state map[string]any) (*simp.DeviceEventWebhookTxRequest, error),
) error {
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return err
	}
	defer func() { _ = tx.Rollback(ctx) }()

	if err := acquireDeviceDispatchTxLockIfNeeded(ctx, tx, key); err != nil {
		return err
	}

	var raw []byte
	err = tx.QueryRow(ctx, `SELECT data FROM simp_state WHERE id = $1 FOR UPDATE`, key).Scan(&raw)
	if errors.Is(err, pgx.ErrNoRows) {
		if _, err := tx.Exec(ctx, `INSERT INTO simp_state (id, data) VALUES ($1, '{}'::jsonb) ON CONFLICT (id) DO NOTHING`, key); err != nil {
			return err
		}
		if err := tx.QueryRow(ctx, `SELECT data FROM simp_state WHERE id = $1 FOR UPDATE`, key).Scan(&raw); err != nil {
			return err
		}
	} else if err != nil {
		return err
	}
	obj, err := decodeJSONObject(raw)
	if err != nil {
		return err
	}
	whReq, err := mutate(obj)
	if err != nil {
		return err
	}

	pgWh, ok := webhooks.(*WebhookStore)
	isCoupled := s != nil && s.pool != nil && ok && pgWh != nil && pgWh.pool == s.pool
	if whReq != nil && isCoupled {
		if whReq.MarkAttempted != nil {
			whReq.MarkAttempted()
		}
		if _, spErr := tx.Exec(ctx, `SAVEPOINT simp_evt_wh`); spErr != nil {
			return spErr
		}
		enqErr := enqueueDeviceEventWebhooksInTx(ctx, tx, whReq.DeviceID, whReq.Event, time.Now().UTC())
		if enqErr == nil {
			if _, rErr := tx.Exec(ctx, `RELEASE SAVEPOINT simp_evt_wh`); rErr != nil {
				return rErr
			}
			if whReq.MarkEnqueued != nil {
				if mErr := whReq.MarkEnqueued(); mErr != nil {
					return mErr
				}
			}
		} else {
			if _, rbErr := tx.Exec(ctx, `ROLLBACK TO SAVEPOINT simp_evt_wh`); rbErr != nil {
				return enqErr
			}
			if _, relErr := tx.Exec(ctx, `RELEASE SAVEPOINT simp_evt_wh`); relErr != nil {
				return relErr
			}
		}
	}

	encoded, err := json.Marshal(obj)
	if err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `UPDATE simp_state SET data = $2::jsonb WHERE id = $1`, key, encoded); err != nil {
		return err
	}
	return tx.Commit(ctx)
}

func (s *StateStore) Read(ctx context.Context, key string, view func(state map[string]any) error) error {
	var raw []byte
	err := s.pool.QueryRow(ctx, `SELECT data FROM simp_state WHERE id = $1`, key).Scan(&raw)
	if errors.Is(err, pgx.ErrNoRows) {
		return view(map[string]any{})
	}
	if err != nil {
		return err
	}
	obj, err := decodeJSONObject(raw)
	if err != nil {
		return err
	}
	return view(obj)
}
