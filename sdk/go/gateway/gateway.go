package gateway

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"

	simp "github.com/brokeboiflex/simp/sdk/go"
	"github.com/gorilla/websocket"
)

// Gateway payload, backpressure, concurrency, and timeout bounds (spec/core/transport.md,
// spec/modules/screen/README.md, spec/modules/data/README.md).
const (
	MaxSmallJSONBodyBytes      int64 = 64 * 1024
	MaxMediumJSONBodyBytes     int64 = 256 * 1024
	MaxRequestBodyBytes        int64 = ((simp.MaxMmsBytes+2)/3)*4 + 131072
	MaxStreamBytes             int64 = 536_870_912
	StreamRendezvousTimeout          = 30 * time.Second
	MaxStreamsPerDevice              = 4
	MaxWSPayloadBytes          int64 = 262_144
	MaxControlBufferedBytes    int64 = 4 * 1024 * 1024
	MaxScreenWSPayloadBytes    int64 = 2_097_152
	MaxScreenBufferedBytes     int64 = 4_194_304
	MaxAudioBufferedBytes      int64 = 64_000
	AudioFrameBytes                  = 320
	ScreenRendezvousTimeout          = 30 * time.Second
	MaxScreenSessionsPerDevice       = 2
	HeartbeatTimeout                 = 75 * time.Second

	ScreenFrameTagVideo   byte = 0x01
	ScreenFrameTagControl byte = 0x02

	maxScreenPoliciesPerDevice = 64
	maxSeenScreenCommands      = 4096
	defaultScreenPolicyTTL     = 5 * time.Minute
	maxBurnedStreamsPerDevice  = 512
	maxDataAuthEpochs          = 4096
	maxActiveDispatchHistory   = 4096
	postActiveDispatchGraceMs  = int64(2000)
	streamBurnTTL              = 5 * time.Minute
)

var digitsOnlyRe = regexp.MustCompile(`^\d+$`)

// Config configures a SIMP HTTP, WebSocket, and Binary Stream Gateway.
type Config struct {
	Stores       simp.Stores
	State        simp.StateStore
	ServerSecret string
	Fcm          simp.FcmConfig

	OnEvent       func(ctx context.Context, event string, sms simp.Sms) error
	OnDeviceEvent func(ctx context.Context, deviceID string, event simp.DeviceEvent) error
	OnRegistered  func(ctx context.Context, device simp.Device, metadata map[string]any) error

	ScreenRendezvousTimeout    time.Duration
	MaxScreenSessionsPerDevice int
	StreamRendezvousTimeout    time.Duration
	MaxStreamsPerDevice        int
	MaxStreamBytes             int64
}

type activeCall struct {
	callID string
	mode   string
}

type wsOutbound struct {
	msgType int
	data    []byte
}

type wsSession struct {
	deviceID  string
	apiKey    string
	role      string // "device" or "consumer"
	channel   string // "control", "audio", or "screen"
	callID    string
	sessionID string
	authEpoch uint64
	ready     atomic.Bool
	lastSeen  atomic.Int64

	conn          *websocket.Conn
	qMu           sync.Mutex
	qCond         *sync.Cond
	queue         []wsOutbound
	priorityCount int   // protected by qMu; count of priority control frames at the head of queue
	bufferedBytes int64 // protected by qMu; counts queued + currently in-flight WriteMessage bytes
	draining      bool  // protected by qMu; stop accepting new frames and close flushedCh once queue drains
	flushedCh     chan struct{}
	flushOnce     sync.Once
	closed        atomic.Bool
	terminated    atomic.Bool
	closeOnce     sync.Once
	doneCh        chan struct{}
}

func newWSSession(conn *websocket.Conn, deviceID, apiKey, role, channel, callID, sessionID string, authEpoch uint64) *wsSession {
	s := &wsSession{
		deviceID:  deviceID,
		apiKey:    apiKey,
		role:      role,
		channel:   channel,
		callID:    callID,
		sessionID: sessionID,
		authEpoch: authEpoch,
		conn:      conn,
		flushedCh: make(chan struct{}),
		doneCh:    make(chan struct{}),
	}
	s.qCond = sync.NewCond(&s.qMu)
	s.lastSeen.Store(time.Now().UnixMilli())
	go s.writeLoop()
	return s
}

func (s *wsSession) markFlushed() {
	s.flushOnce.Do(func() {
		close(s.flushedCh)
	})
}

func (s *wsSession) writeLoop() {
	defer s.markFlushed()
	for {
		s.qMu.Lock()
		for len(s.queue) == 0 && !s.terminated.Load() && !s.draining {
			s.qCond.Wait()
		}
		if s.terminated.Load() {
			s.qMu.Unlock()
			return
		}
		if len(s.queue) == 0 && s.draining {
			s.qMu.Unlock()
			return
		}
		msg := s.queue[0]
		s.queue[0] = wsOutbound{}
		s.queue = s.queue[1:]
		if s.priorityCount > 0 {
			s.priorityCount--
		}
		if len(s.queue) == 0 {
			s.queue = nil
			s.priorityCount = 0
		}
		s.qMu.Unlock()

		if s.terminated.Load() {
			return
		}
		_ = s.conn.SetWriteDeadline(time.Now().Add(15 * time.Second))
		err := s.conn.WriteMessage(msg.msgType, msg.data)

		// Decrement bufferedBytes only AFTER WriteMessage completes so in-flight writes count against the cap.
		s.qMu.Lock()
		if !s.terminated.Load() {
			s.bufferedBytes -= int64(len(msg.data))
			if s.bufferedBytes < 0 {
				s.bufferedBytes = 0
			}
		}
		s.qMu.Unlock()

		if err != nil {
			s.closeWith(websocket.CloseGoingAway, "")
			return
		}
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

func (s *wsSession) sendJSON(v any) error {
	raw, err := marshalNoEscapeHTML(v)
	if err != nil {
		return err
	}
	return s.enqueue(websocket.TextMessage, raw, 0)
}

func (s *wsSession) sendBoundedJSON(v any, maxBuffered int64) error {
	raw, err := marshalNoEscapeHTML(v)
	if err != nil {
		return err
	}
	return s.enqueue(websocket.TextMessage, raw, maxBuffered)
}

func (s *wsSession) sendPriorityJSON(v any) error {
	raw, err := marshalNoEscapeHTML(v)
	if err != nil {
		return err
	}
	return s.enqueuePriority(websocket.TextMessage, raw)
}

func (s *wsSession) sendJSONAndClose(v any, code int, reason string, maxWait time.Duration) {
	raw, err := marshalNoEscapeHTML(v)
	s.qMu.Lock()
	if !s.terminated.Load() {
		if err == nil && !s.draining {
			s.bufferedBytes += int64(len(raw))
			s.queue = append(s.queue, wsOutbound{msgType: websocket.TextMessage, data: raw})
		}
		s.draining = true
		s.closed.Store(true)
		s.qCond.Broadcast()
	}
	s.qMu.Unlock()

	flushed := false
	if maxWait > 0 {
		timer := time.NewTimer(maxWait)
		select {
		case <-s.flushedCh:
			timer.Stop()
			flushed = true
		case <-s.doneCh:
			timer.Stop()
		case <-timer.C:
		}
	}
	if flushed {
		s.closeWith(code, reason)
	} else {
		// Flush timed out on a write-stalled peer or socket already closed; tear down immediately.
		s.closeWith(0, "")
	}
}

func (s *wsSession) enqueue(msgType int, data []byte, maxBuffered int64) error {
	if s.closed.Load() {
		return errors.New("socket closed")
	}
	n := int64(len(data))
	s.qMu.Lock()
	if s.closed.Load() || s.draining {
		s.qMu.Unlock()
		return errors.New("socket closed")
	}
	if maxBuffered > 0 && s.bufferedBytes+n > maxBuffered {
		s.qMu.Unlock()
		return errBackpressureExceeded
	}
	s.bufferedBytes += n
	s.queue = append(s.queue, wsOutbound{msgType: msgType, data: slices.Clone(data)})
	s.qCond.Signal()
	s.qMu.Unlock()
	return nil
}

func (s *wsSession) enqueuePriority(msgType int, data []byte) error {
	if s.closed.Load() {
		return errors.New("socket closed")
	}
	n := int64(len(data))
	s.qMu.Lock()
	if s.closed.Load() || s.draining {
		s.qMu.Unlock()
		return errors.New("socket closed")
	}
	idx := min(s.priorityCount, len(s.queue))
	s.queue = slices.Insert(s.queue, idx, wsOutbound{msgType: msgType, data: slices.Clone(data)})
	s.priorityCount = idx + 1
	s.bufferedBytes += n
	s.qCond.Signal()
	s.qMu.Unlock()
	return nil
}

var errBackpressureExceeded = errors.New("backpressure exceeded")

func (s *wsSession) closeWith(code int, reason string) {
	s.closeOnce.Do(func() {
		s.closed.Store(true)
		s.terminated.Store(true)
		s.qMu.Lock()
		s.queue = nil
		s.priorityCount = 0
		s.bufferedBytes = 0
		s.qCond.Broadcast()
		s.qMu.Unlock()
		close(s.doneCh)
		// gorilla/websocket permits WriteControl and Close concurrently with WriteMessage/NextReader.
		// Using a short control deadline prevents stalling behind a backpressured TCP send buffer.
		if code != 0 {
			_ = s.conn.WriteControl(
				websocket.CloseMessage,
				websocket.FormatCloseMessage(code, reason),
				time.Now().Add(150*time.Millisecond),
			)
		}
		_ = s.conn.Close()
	})
}

type audioPair struct {
	device   *wsSession
	consumer *wsSession
}

type screenPair struct {
	deviceID           string
	sessionID          string
	controlAllowed     bool
	device             *wsSession
	consumer           *wsSession
	rendezvousTimer    *time.Timer
	pendingForConsumer [][]byte
	pendingForDevice   [][]byte
	pendingBytes       int64
}

type screenPolicy struct {
	control     bool
	fromCommand bool
	expiresAt   int64
}

type streamSlot struct {
	deviceID      string
	streamID      string
	activePeers   int
	paired        bool
	settled       bool
	writerRole    string
	readerRole    string
	hasWriter     bool
	hasReader     bool
	expectedBytes *int64

	pairedCh    chan struct{}
	abortCh     chan struct{}
	abortOnce   sync.Once
	abortReason string
	abortStatus int

	pipeReader      *io.PipeReader
	pipeWriter      *io.PipeWriter
	readerDoneCh    chan error
	readerAbortedCh chan struct{}
	readerOnce      sync.Once
}

func (s *streamSlot) finishReader(err error) {
	s.readerOnce.Do(func() {
		if err != nil && s.readerAbortedCh != nil {
			close(s.readerAbortedCh)
		}
		s.readerDoneCh <- err
		close(s.readerDoneCh)
	})
}

func (s *streamSlot) triggerAbort(reason string, status int) {
	s.abortOnce.Do(func() {
		s.abortReason = reason
		s.abortStatus = status
		close(s.abortCh)
		err := simp.NewHttpError(status, reason)
		if s.pipeWriter != nil {
			_ = s.pipeWriter.CloseWithError(err)
		}
		if s.pipeReader != nil {
			_ = s.pipeReader.CloseWithError(err)
		}
	})
}

type deviceWakeFlight struct {
	activeDone   chan struct{}
	trailingDone chan struct{}
}

type activeDispatchStamp struct {
	wallMs int64
	ctrlMs int64
}

type reconcileLockEntry struct {
	mu   sync.Mutex
	refs int
}

// Gateway implements net/http.Handler for the full SIMP v1 REST, WebSocket, and Stream Pipe surface.
type Gateway struct {
	Control *simp.ControlPlane
	Sender  *simp.Sender

	cfg                     Config
	fcm                     *simp.FcmClient
	upgrader                websocket.Upgrader
	screenRendezvousTimeout time.Duration
	maxScreenSessions       int
	streamRendezvousTimeout time.Duration
	maxStreams              int
	maxStreamBytes          int64
	streamLimitMsg          string

	wakeMu      sync.Mutex
	wakeFlights map[string]*deviceWakeFlight

	expiredSmsMu    sync.Mutex
	expiredSmsLocks map[string]*reconcileLockEntry

	mu                      sync.Mutex
	stopped                 bool
	sockets                 map[string]*wsSession
	activeCalls             map[string]activeCall
	audio                   map[string]*audioPair
	screens                 map[string]*screenPair
	screenPolicies          map[string]map[string]screenPolicy
	screenPolicyOrder       map[string][]string
	seenScreenCommands      map[string]bool
	seenScreenCmdOrder      []string
	streams                 map[string]*streamSlot
	burnedStreams           map[string]map[string]int64
	burnedStreamOrder       map[string][]string
	dataAuthEpoch           map[string]uint64
	dataAuthEpochOrder      []string
	wsAuthEpoch             map[string]uint64
	wsAuthEpochOrder        []string
	lastActiveDispatchAt    map[string]activeDispatchStamp
	lastActiveDispatchOrder []string
	lastBurnNow             int64

	stopSweep         chan struct{}
	sweepDone         chan struct{}
	sweepCtx          context.Context
	cancelSweep       context.CancelFunc
	asyncReconcileSem chan struct{}
	reconcileWg       sync.WaitGroup
	closeOnce         sync.Once
}

func formatStreamByteLimit(b int64) string {
	if b%(1024*1024) == 0 {
		return fmt.Sprintf("%d bytes (%d MiB)", b, b/(1024*1024))
	}
	if b%1024 == 0 {
		return fmt.Sprintf("%d bytes (%d KiB)", b, b/1024)
	}
	return fmt.Sprintf("%d bytes", b)
}

// New constructs a live SIMP Gateway ready to serve HTTP, WebSockets, and binary streams.
func New(cfg Config) (*Gateway, error) {
	if cfg.ServerSecret == "" {
		return nil, errors.New("SERVER_SECRET is required")
	}
	fcm, err := simp.NewFcmClient(cfg.Fcm)
	if err != nil {
		return nil, err
	}

	screenTimeout := cfg.ScreenRendezvousTimeout
	if screenTimeout <= 0 {
		screenTimeout = ScreenRendezvousTimeout
	}
	maxScreens := cfg.MaxScreenSessionsPerDevice
	if maxScreens <= 0 {
		maxScreens = MaxScreenSessionsPerDevice
	}
	streamTimeout := cfg.StreamRendezvousTimeout
	if streamTimeout <= 0 {
		streamTimeout = StreamRendezvousTimeout
	}
	maxStreams := cfg.MaxStreamsPerDevice
	if maxStreams <= 0 {
		maxStreams = MaxStreamsPerDevice
	}
	maxStreamBytes := cfg.MaxStreamBytes
	if maxStreamBytes <= 0 {
		maxStreamBytes = MaxStreamBytes
	}

	control := simp.NewControlPlane(cfg.Stores.Devices, cfg.State)
	control.Webhooks = cfg.Stores.Webhooks
	sender, err := simp.NewSender(simp.SenderConfig{
		Stores:       cfg.Stores,
		ServerSecret: cfg.ServerSecret,
		Fcm:          cfg.Fcm,
		SmsTransport: simp.NewCommandTransport(control),
		OnEvent:      cfg.OnEvent,
	})
	if err != nil {
		return nil, err
	}

	sweepCtx, cancelSweep := context.WithCancel(context.Background())

	g := &Gateway{
		Control:                 control,
		Sender:                  sender,
		cfg:                     cfg,
		fcm:                     fcm,
		upgrader:                websocket.Upgrader{CheckOrigin: func(*http.Request) bool { return true }},
		screenRendezvousTimeout: screenTimeout,
		maxScreenSessions:       maxScreens,
		streamRendezvousTimeout: streamTimeout,
		maxStreams:              maxStreams,
		maxStreamBytes:          maxStreamBytes,
		streamLimitMsg:          fmt.Sprintf("Stream payload exceeds %s limit", formatStreamByteLimit(maxStreamBytes)),
		sockets:                 make(map[string]*wsSession),
		activeCalls:             make(map[string]activeCall),
		audio:                   make(map[string]*audioPair),
		screens:                 make(map[string]*screenPair),
		screenPolicies:          make(map[string]map[string]screenPolicy),
		screenPolicyOrder:       make(map[string][]string),
		seenScreenCommands:      make(map[string]bool),
		streams:                 make(map[string]*streamSlot),
		burnedStreams:           make(map[string]map[string]int64),
		burnedStreamOrder:       make(map[string][]string),
		dataAuthEpoch:           make(map[string]uint64),
		wsAuthEpoch:             make(map[string]uint64),
		lastActiveDispatchAt:    make(map[string]activeDispatchStamp),
		stopSweep:               make(chan struct{}),
		sweepDone:               make(chan struct{}),
		sweepCtx:                sweepCtx,
		cancelSweep:             cancelSweep,
		asyncReconcileSem:       make(chan struct{}, 16),
	}

	control.OnSubmitted = g.handleCommandSubmitted

	control.OnCompleted = func(ctx context.Context, deviceID string, record simp.CommandRecord) error {
		if (record.Type != "sms.send" && record.Type != "mms.send") || record.Status != "failed" {
			return nil
		}
		if !simp.IsUUID(deviceID) {
			return nil
		}
		cid := simp.CanonicalID(deviceID)
		unlock := g.lockExpiredSmsReconcile(cid)
		defer unlock()

		workCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 30*time.Second)
		defer cancel()

		smsID, _ := record.Params["smsId"].(string)
		batchID, _ := record.Params["smsBatchId"].(string)
		if smsID != "" && simp.IsUUID(smsID) {
			var batchPtr *string
			if batchID != "" && simp.IsUUID(batchID) {
				b := batchID
				batchPtr = &b
			}
			failedAt := g.Control.Now()
			if record.FinishedAt != nil {
				failedAt = *record.FinishedAt
			}
			code := "COMMAND_FAILED"
			msg := "Device failed to execute SMS command"
			if record.Error != nil {
				if trimmed := strings.TrimSpace(*record.Error); trimmed != "" {
					msg = trimmed
				}
			}
			_, uErr := g.Sender.UpdateSMSStatus(workCtx, simp.UpdateSMSStatusInput{
				DeviceID:         cid,
				SmsID:            smsID,
				SmsBatchID:       batchPtr,
				Status:           "failed",
				FailedAtInMillis: &failedAt,
				ErrorCode:        &code,
				ErrorMessage:     &msg,
				OnlyIfPending:    true,
			})
			if uErr != nil {
				var httpErr *simp.HttpError
				if !errors.As(uErr, &httpErr) ||
					(httpErr.Status != http.StatusNotFound &&
						httpErr.Status != http.StatusBadRequest &&
						httpErr.Status != http.StatusForbidden) {
					return uErr
				}
			}
		}
		return g.Control.MarkExpiredSmsReconciled(workCtx, cid, []string{record.ID})
	}

	control.OnQueuedBatch = func(ctx context.Context, deviceID string, deliveries []simp.CommandDelivery) error {
		var delivered bool
		if deliveries != nil {
			delivered = g.deliverBatchToSocket(deviceID, deliveries)
		} else {
			delivered = g.deliverPendingToSocket(ctx, deviceID)
		}
		if !delivered {
			g.wakeDevice(ctx, deviceID)
		}
		return nil
	}

	control.OnGrantsChanged = g.handleGrantsChanged

	sender.OnDeviceUpdated = func(_ context.Context, dev simp.Device) {
		if !dev.Enabled {
			g.handleGrantsChanged(dev.ID, nil)
		}
	}
	sender.OnDeviceRevoked = func(_ context.Context, dev simp.Device) {
		cid := simp.CanonicalID(dev.ID)
		g.mu.Lock()
		delete(g.burnedStreams, cid)
		delete(g.burnedStreamOrder, cid)
		g.mu.Unlock()
		g.handleGrantsChanged(dev.ID, nil)
	}

	control.OnEvent = func(ctx context.Context, deviceID string, ev simp.DeviceEvent) error {
		if ev.Type == "screen.session" {
			sid, _ := ev.Data["sessionId"].(string)
			st, _ := ev.Data["state"].(string)
			if st == "active" {
				if ctrlAllowed, ok := ev.Data["control"].(bool); ok {
					g.setScreenPolicy(deviceID, sid, ctrlAllowed, 0, false)
				}
			} else if st == "ended" || st == "failed" {
				g.deleteScreenPolicy(deviceID, sid)
				reason := "Screen session ended"
				if st == "failed" {
					reason = "Screen session failed"
				}
				g.closeScreen(deviceID, sid, websocket.CloseNormalClosure, reason, "")
			}
		}
		if g.cfg.OnDeviceEvent != nil {
			_ = g.cfg.OnDeviceEvent(ctx, deviceID, ev)
		}
		return nil
	}

	go g.sweepLoop()
	return g, nil
}

func (g *Gateway) lockExpiredSmsReconcile(cid string) func() {
	g.expiredSmsMu.Lock()
	if g.expiredSmsLocks == nil {
		g.expiredSmsLocks = make(map[string]*reconcileLockEntry)
	}
	entry, ok := g.expiredSmsLocks[cid]
	if !ok {
		entry = &reconcileLockEntry{}
		g.expiredSmsLocks[cid] = entry
	}
	entry.refs++
	g.expiredSmsMu.Unlock()

	entry.mu.Lock()
	return func() {
		entry.mu.Unlock()
		g.expiredSmsMu.Lock()
		entry.refs--
		if entry.refs == 0 {
			delete(g.expiredSmsLocks, cid)
		}
		g.expiredSmsMu.Unlock()
	}
}

func filterFallbackStalePendingSent(rows []simp.Sms, olderThan time.Time, limit int) []simp.Sms {
	out := make([]simp.Sms, 0)
	for _, m := range rows {
		if !strings.EqualFold(m.Type, "SENT") || !strings.EqualFold(m.Status, "pending") {
			continue
		}
		ts := m.CreatedAt
		if m.RequestedAt != nil {
			ts = *m.RequestedAt
		}
		if !ts.After(olderThan) {
			out = append(out, m)
			if limit > 0 && len(out) >= limit {
				break
			}
		}
	}
	return out
}

func (g *Gateway) fetchStalePendingSentCandidates(ctx context.Context, cid string, olderThan time.Time, limit int) ([]simp.Sms, error) {
	if g.cfg.Stores.Sms == nil {
		return nil, nil
	}
	if cursorLister, ok := g.cfg.Stores.Sms.(simp.StalePendingSmsCursorLister); ok {
		return cursorLister.ListStalePendingSentAfter(ctx, cid, olderThan, limit, nil)
	}
	if lister, ok := g.cfg.Stores.Sms.(simp.StalePendingSmsLister); ok {
		return lister.ListStalePendingSent(ctx, cid, olderThan, limit)
	}
	const fallbackPageSize = 200
	const maxFallbackPages = 40
	out := make([]simp.Sms, 0)
	for page := 0; page < maxFallbackPages; page++ {
		res, err := g.cfg.Stores.Sms.ListByDevice(ctx, cid, simp.ListSmsOptions{
			Type:  "sent",
			Page:  page + 1,
			Limit: fallbackPageSize,
		})
		if err != nil {
			return nil, err
		}
		rem := 0
		if limit > 0 {
			rem = limit - len(out)
		}
		out = append(out, filterFallbackStalePendingSent(res.Data, olderThan, rem)...)
		if (limit > 0 && len(out) >= limit) || len(res.Data) < fallbackPageSize {
			break
		}
	}
	return out, nil
}

func (g *Gateway) recordActiveDispatch(cid string, ctrlNowMs int64) {
	wallNowMs := time.Now().UnixMilli()
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.stopped {
		return
	}
	if g.lastActiveDispatchAt == nil {
		g.lastActiveDispatchAt = make(map[string]activeDispatchStamp)
	}
	if _, existed := g.lastActiveDispatchAt[cid]; existed {
		g.lastActiveDispatchOrder = slices.DeleteFunc(g.lastActiveDispatchOrder, func(s string) bool { return s == cid })
	}
	g.lastActiveDispatchAt[cid] = activeDispatchStamp{
		wallMs: wallNowMs,
		ctrlMs: ctrlNowMs,
	}
	g.lastActiveDispatchOrder = append(g.lastActiveDispatchOrder, cid)
	for len(g.lastActiveDispatchAt) > maxActiveDispatchHistory && len(g.lastActiveDispatchOrder) > 0 {
		oldest := g.lastActiveDispatchOrder[0]
		g.lastActiveDispatchOrder = g.lastActiveDispatchOrder[1:]
		delete(g.lastActiveDispatchAt, oldest)
	}
}

func (g *Gateway) recentActiveDispatchWallAt(cid string, ctrlNowMs int64) (int64, bool) {
	wallNowMs := time.Now().UnixMilli()
	g.mu.Lock()
	defer g.mu.Unlock()
	stamp, ok := g.lastActiveDispatchAt[cid]
	if !ok {
		return 0, false
	}
	wallDiff := wallNowMs - stamp.wallMs
	ctrlDiff := ctrlNowMs - stamp.ctrlMs
	if wallDiff >= 0 && wallDiff < postActiveDispatchGraceMs &&
		ctrlDiff >= 0 && ctrlDiff < postActiveDispatchGraceMs {
		return stamp.wallMs, true
	}
	return 0, false
}

func (g *Gateway) clearRecentActiveDispatch(cid string) {
	g.mu.Lock()
	delete(g.lastActiveDispatchAt, cid)
	g.mu.Unlock()
}

func (g *Gateway) checkLiveDispatch(ctx context.Context, cid string) bool {
	nowMs := g.Control.NowMs()
	if simp.HasActiveSmsDispatch(cid) {
		g.recordActiveDispatch(cid, nowMs)
		return true
	}
	if g.cfg.Stores.Sms != nil {
		if guardStore, hasGuardStore := g.cfg.Stores.Sms.(simp.SmsDispatchGuardStore); hasGuardStore {
			guardActive, err := guardStore.HasActiveDispatch(ctx, cid)
			if err != nil {
				// Fail closed on transient DB/storage errors so sweeps never falsely fail in-flight sends.
				return true
			}
			if guardActive {
				g.recordActiveDispatch(cid, g.Control.NowMs())
				return true
			}
		}
	}
	return false
}

func (g *Gateway) computeOrphanOlderThan(ctx context.Context, cid string) time.Time {
	active := g.checkLiveDispatch(ctx, cid)
	grace := 2 * time.Second
	if active {
		grace = 120 * time.Second
	}
	return time.UnixMilli(g.Control.NowMs() - grace.Milliseconds()).UTC()
}

func (g *Gateway) reconcileExpiredSms(ctx context.Context, deviceID string) bool {
	if !simp.IsUUID(deviceID) {
		return false
	}
	select {
	case <-g.stopSweep:
		return false
	default:
	}
	cid := simp.CanonicalID(deviceID)

	unlock := g.lockExpiredSmsReconcile(cid)
	defer unlock()

	refs, err := g.Control.FindUnreconciledExpiredSms(ctx, cid)
	hasExpiredRefs := err == nil && len(refs) > 0
	if !hasExpiredRefs {
		probe, pErr := g.fetchStalePendingSentCandidates(ctx, cid, g.computeOrphanOlderThan(ctx, cid), 1)
		if pErr != nil || len(probe) == 0 {
			return false
		}
	}

	select {
	case <-g.stopSweep:
		return false
	default:
	}

	workCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 30*time.Second)
	defer cancel()

	anyTransitioned := false

	refs, err = g.Control.FindUnreconciledExpiredSms(workCtx, cid)
	if err == nil && len(refs) > 0 {
		reconciledIDs := make([]string, 0, len(refs))
		for _, ref := range refs {
			if ref.SmsID != "" && simp.IsUUID(ref.SmsID) {
				var batchPtr *string
				if ref.SmsBatchID != "" && simp.IsUUID(ref.SmsBatchID) {
					b := ref.SmsBatchID
					batchPtr = &b
				}
				code := ref.ErrorCode
				if code == "" {
					code = "COMMAND_EXPIRED"
				}
				msg := ref.ErrorMessage
				if msg == "" {
					msg = "SMS command expired before device dispatch"
				}
				failedAt := ref.ExpiresAt
				_, uErr := g.Sender.UpdateSMSStatus(workCtx, simp.UpdateSMSStatusInput{
					DeviceID:         cid,
					SmsID:            ref.SmsID,
					SmsBatchID:       batchPtr,
					Status:           "failed",
					FailedAtInMillis: &failedAt,
					ErrorCode:        &code,
					ErrorMessage:     &msg,
					OnlyIfPending:    true,
				})
				if uErr != nil {
					var httpErr *simp.HttpError
					if !errors.As(uErr, &httpErr) ||
						(httpErr.Status != http.StatusNotFound &&
							httpErr.Status != http.StatusBadRequest &&
							httpErr.Status != http.StatusForbidden) {
						continue
					}
				}
			}
			reconciledIDs = append(reconciledIDs, ref.CommandID)
		}
		if len(reconciledIDs) > 0 {
			_ = g.Control.MarkExpiredSmsReconciled(workCtx, cid, reconciledIDs)
			anyTransitioned = true
		}
	}

	// Reconcile orphaned pending SENT Sms rows (interrupted sends with no committed command).
	if g.cfg.Stores.Sms != nil {
		olderThan := g.computeOrphanOlderThan(workCtx, cid)
		cursorLister, hasCursorLister := g.cfg.Stores.Sms.(simp.StalePendingSmsCursorLister)
		indexedLister, hasIndexedLister := g.cfg.Stores.Sms.(simp.StalePendingSmsLister)

		const (
			cursorPageLimit   = 250
			fallbackPageLimit = 200
			maxOrphanPages    = 40
		)
		maxPages := maxOrphanPages
		if !hasCursorLister && hasIndexedLister {
			maxPages = 5
		}
		legacyFetchLimit := 200
		var cursor *simp.StalePendingSmsCursor

		for page := 0; page < maxPages; page++ {
			select {
			case <-g.stopSweep:
				return anyTransitioned
			default:
			}
			if workCtx.Err() != nil {
				break
			}

			var (
				rawCandidates []simp.Sms
				cErr          error
				isLastPage    bool
			)
			switch {
			case hasCursorLister:
				rawCandidates, cErr = cursorLister.ListStalePendingSentAfter(workCtx, cid, olderThan, cursorPageLimit, cursor)
				if cErr != nil || len(rawCandidates) == 0 {
					isLastPage = true
					break
				}
				last := rawCandidates[len(rawCandidates)-1]
				cursor = &simp.StalePendingSmsCursor{
					CreatedAt: last.CreatedAt,
					ID:        simp.CanonicalID(last.ID),
				}
				isLastPage = len(rawCandidates) < cursorPageLimit

			case hasIndexedLister:
				rawCandidates, cErr = indexedLister.ListStalePendingSent(workCtx, cid, olderThan, legacyFetchLimit)
				isLastPage = len(rawCandidates) < legacyFetchLimit

			default:
				var res simp.Paginated[simp.Sms]
				res, cErr = g.cfg.Stores.Sms.ListByDevice(workCtx, cid, simp.ListSmsOptions{
					Type:  "sent",
					Page:  page + 1,
					Limit: fallbackPageLimit,
				})
				if cErr == nil {
					isLastPage = len(res.Data) < fallbackPageLimit
					rawCandidates = filterFallbackStalePendingSent(res.Data, olderThan, 0)
				}
			}

			if cErr != nil {
				break
			}
			if len(rawCandidates) == 0 {
				if !hasCursorLister && !hasIndexedLister && !isLastPage {
					continue
				}
				if page == 0 && !g.checkLiveDispatch(workCtx, cid) {
					g.clearRecentActiveDispatch(cid)
				}
				break
			}

			candidates := make([]simp.Sms, 0, len(rawCandidates))
			candidateIDs := make([]string, 0, len(rawCandidates))
			for _, m := range rawCandidates {
				if !simp.IsSmsDispatchInFlight(m.ID) {
					candidates = append(candidates, m)
					candidateIDs = append(candidateIDs, m.ID)
				}
			}
			if len(candidates) == 0 {
				if (hasCursorLister || !hasIndexedLister) && !isLastPage {
					continue
				}
				break
			}

			orphansList, fErr := g.Control.FilterOrphanSmsIDs(workCtx, cid, candidateIDs)
			if fErr != nil {
				break
			}
			orphanSet := make(map[string]bool, len(orphansList))
			for _, oid := range orphansList {
				orphanSet[simp.CanonicalID(oid)] = true
			}

			orphans := make([]simp.Sms, 0, len(orphansList))
			for _, m := range candidates {
				if orphanSet[simp.CanonicalID(m.ID)] && !simp.IsSmsDispatchInFlight(m.ID) {
					orphans = append(orphans, m)
				}
			}
			if len(orphans) == 0 {
				if hasCursorLister {
					if isLastPage {
						if !g.checkLiveDispatch(workCtx, cid) {
							g.clearRecentActiveDispatch(cid)
						}
						break
					}
					continue
				}
				if hasIndexedLister {
					if !isLastPage && legacyFetchLimit < 500 {
						legacyFetchLimit = 500
						continue
					}
					if isLastPage && !g.checkLiveDispatch(workCtx, cid) {
						g.clearRecentActiveDispatch(cid)
					}
					break
				}
				if isLastPage {
					if !g.checkLiveDispatch(workCtx, cid) {
						g.clearRecentActiveDispatch(cid)
					}
					break
				}
				continue
			}

			code := "DISPATCH_INTERRUPTED"
			msg := "SMS dispatch was interrupted before command queueing completed"
			progressedOnPage := 0
			for _, m := range orphans {
				select {
				case <-g.stopSweep:
					return anyTransitioned
				default:
				}
				if simp.IsSmsDispatchInFlight(m.ID) {
					continue
				}
				nowMs := g.Control.NowMs()
				msgTs := m.CreatedAt
				if m.RequestedAt != nil {
					msgTs = *m.RequestedAt
				}
				if time.UnixMilli(nowMs).UTC().Sub(msgTs.UTC()) < 120*time.Second {
					if g.checkLiveDispatch(workCtx, cid) {
						continue
					}
					if lastWallAt, recent := g.recentActiveDispatchWallAt(cid, g.Control.NowMs()); recent {
						if m.CreatedAt.UnixMilli() <= lastWallAt+50 {
							continue
						}
					}
				}
				failedAt := nowMs
				var batchPtr *string
				if m.SmsBatchID != nil && simp.IsUUID(*m.SmsBatchID) {
					b := *m.SmsBatchID
					batchPtr = &b
				}
				_, uErr := g.Sender.UpdateSMSStatus(workCtx, simp.UpdateSMSStatusInput{
					DeviceID:         cid,
					SmsID:            m.ID,
					SmsBatchID:       batchPtr,
					Status:           "failed",
					FailedAtInMillis: &failedAt,
					ErrorCode:        &code,
					ErrorMessage:     &msg,
					OnlyIfPending:    true,
				})
				if uErr != nil {
					var httpErr *simp.HttpError
					if errors.As(uErr, &httpErr) &&
						(httpErr.Status == http.StatusNotFound ||
							httpErr.Status == http.StatusBadRequest ||
							httpErr.Status == http.StatusForbidden) {
						progressedOnPage++
					}
					continue
				}
				progressedOnPage++
				anyTransitioned = true
			}
			if progressedOnPage == 0 || isLastPage {
				break
			}
		}
	}

	return anyTransitioned
}

func (g *Gateway) triggerAsyncReconcile(deviceID string) {
	if !simp.IsUUID(deviceID) {
		return
	}
	cid := simp.CanonicalID(deviceID)
	select {
	case g.asyncReconcileSem <- struct{}{}:
	default:
		return
	}
	g.mu.Lock()
	if g.stopped {
		g.mu.Unlock()
		<-g.asyncReconcileSem
		return
	}
	g.reconcileWg.Add(1)
	g.mu.Unlock()

	go func() {
		defer func() {
			<-g.asyncReconcileSem
			g.reconcileWg.Done()
		}()
		select {
		case <-g.stopSweep:
			return
		default:
		}
		bgCtx, cancel := context.WithTimeout(g.sweepCtx, 30*time.Second)
		defer cancel()
		if g.reconcileExpiredSms(bgCtx, cid) {
			return
		}
		if _, recent := g.recentActiveDispatchWallAt(cid, g.Control.NowMs()); !recent {
			return
		}
		retryTimer := time.NewTimer(time.Duration(postActiveDispatchGraceMs+75) * time.Millisecond)
		defer retryTimer.Stop()
		select {
		case <-g.stopSweep:
			return
		case <-bgCtx.Done():
			return
		case <-retryTimer.C:
		}
		g.reconcileExpiredSms(bgCtx, cid)
	}()
}

func (g *Gateway) reconcileAllExpiredSms(ctx context.Context) {
	if g.cfg.Stores.Devices == nil {
		return
	}
	devs, err := g.cfg.Stores.Devices.List(ctx)
	if err != nil {
		return
	}
	for _, dev := range devs {
		select {
		case <-g.stopSweep:
			return
		default:
		}
		if ctx.Err() != nil {
			return
		}
		g.reconcileExpiredSms(ctx, dev.ID)
	}
}

func (g *Gateway) sweepLoop() {
	defer close(g.sweepDone)

	ticker := time.NewTicker(25 * time.Second)
	defer ticker.Stop()
	smsExpiryTicker := time.NewTicker(2500 * time.Millisecond)
	defer smsExpiryTicker.Stop()
	initialSweep := time.NewTimer(1500 * time.Millisecond)
	defer initialSweep.Stop()
	initialC := initialSweep.C

	for {
		select {
		case <-g.stopSweep:
			return
		case <-initialC:
			initialC = nil
			g.reconcileAllExpiredSms(g.sweepCtx)
		case <-smsExpiryTicker.C:
			g.reconcileAllExpiredSms(g.sweepCtx)
		case <-ticker.C:
			nowMs := time.Now().UnixMilli()
			var expired []*wsSession
			g.mu.Lock()
			g.sweepScreenPoliciesLocked(nowMs)
			g.sweepBurnedStreamsLocked(nowMs)
			for _, sess := range g.sockets {
				if nowMs-sess.lastSeen.Load() > HeartbeatTimeout.Milliseconds() {
					expired = append(expired, sess)
				}
			}
			g.mu.Unlock()
			for _, sess := range expired {
				sess.closeWith(websocket.CloseGoingAway, "Heartbeat expired")
			}
		}
	}
}

// Close gracefully tears down all live WebSockets, binary HTTP streams, and background timers.
func (g *Gateway) Close() error {
	g.closeOnce.Do(func() {
		close(g.stopSweep)
		if g.cancelSweep != nil {
			g.cancelSweep()
		}
		<-g.sweepDone

		g.mu.Lock()
		g.stopped = true
		var toClose []*wsSession
		for _, s := range g.sockets {
			toClose = append(toClose, s)
		}
		for _, pair := range g.audio {
			if pair.device != nil {
				toClose = append(toClose, pair.device)
			}
			if pair.consumer != nil {
				toClose = append(toClose, pair.consumer)
			}
		}
		var screenPairs []struct{ devID, sessID string }
		for _, pair := range g.screens {
			screenPairs = append(screenPairs, struct{ devID, sessID string }{pair.deviceID, pair.sessionID})
		}
		var activeStreams []*streamSlot
		for key, slot := range g.streams {
			slot.settled = true
			delete(g.streams, key)
			activeStreams = append(activeStreams, slot)
		}
		clear(g.sockets)
		clear(g.activeCalls)
		clear(g.audio)
		clear(g.screenPolicies)
		clear(g.screenPolicyOrder)
		clear(g.seenScreenCommands)
		g.seenScreenCmdOrder = nil
		clear(g.streams)
		clear(g.burnedStreams)
		clear(g.burnedStreamOrder)
		clear(g.dataAuthEpoch)
		g.dataAuthEpochOrder = nil
		clear(g.wsAuthEpoch)
		g.wsAuthEpochOrder = nil
		clear(g.lastActiveDispatchAt)
		g.lastActiveDispatchOrder = nil
		g.mu.Unlock()

		g.reconcileWg.Wait()

		for _, s := range toClose {
			s.closeWith(websocket.CloseGoingAway, "Server stopping")
		}
		for _, sp := range screenPairs {
			g.closeScreen(sp.devID, sp.sessID, websocket.CloseGoingAway, "Server stopping", "")
		}
		for _, slot := range activeStreams {
			slot.triggerAbort("Server stopping", http.StatusServiceUnavailable)
		}
	})
	return nil
}

func (g *Gateway) isCurrentControlSessionLocked(sess *wsSession) bool {
	return sess != nil &&
		!g.stopped &&
		!sess.closed.Load() &&
		g.sockets[sess.deviceID] == sess &&
		g.wsAuthEpoch[sess.deviceID] == sess.authEpoch
}

func (g *Gateway) isLiveControl(sess *wsSession) bool {
	if sess == nil || sess.closed.Load() {
		return false
	}
	return time.Now().UnixMilli()-sess.lastSeen.Load() <= HeartbeatTimeout.Milliseconds()
}

func (g *Gateway) isLiveReadyControl(sess *wsSession) bool {
	return g.isLiveControl(sess) && sess.ready.Load()
}

func (g *Gateway) hasLiveControlSocket(deviceID string) bool {
	cid := simp.CanonicalID(deviceID)
	g.mu.Lock()
	sess := g.sockets[cid]
	live := g.isCurrentControlSessionLocked(sess) && g.isLiveReadyControl(sess)
	g.mu.Unlock()
	return live
}

func (g *Gateway) deliverBatchToSocket(deviceID string, deliveries []simp.CommandDelivery) bool {
	cid := simp.CanonicalID(deviceID)
	g.mu.Lock()
	sess := g.sockets[cid]
	live := g.isCurrentControlSessionLocked(sess) && g.isLiveReadyControl(sess)
	g.mu.Unlock()
	if !live {
		return false
	}
	for _, d := range deliveries {
		if err := sess.sendBoundedJSON(d, MaxControlBufferedBytes); err != nil {
			return false
		}
	}
	return true
}

func (g *Gateway) deliverPendingToSocket(ctx context.Context, deviceID string) bool {
	cid := simp.CanonicalID(deviceID)
	g.mu.Lock()
	sess := g.sockets[cid]
	live := g.isCurrentControlSessionLocked(sess) && g.isLiveReadyControl(sess)
	g.mu.Unlock()
	if !live {
		return false
	}
	deliveries, err := g.Control.Pending(ctx, cid)
	if err != nil {
		return false
	}
	g.mu.Lock()
	stillCurrent := g.isCurrentControlSessionLocked(sess) && sess.ready.Load()
	g.mu.Unlock()
	if !stillCurrent {
		return false
	}
	for _, d := range deliveries {
		if err := sess.sendBoundedJSON(d, MaxControlBufferedBytes); err != nil {
			return false
		}
	}
	return true
}

func (g *Gateway) sendSingleWake(baseCtx context.Context, cid string) {
	g.mu.Lock()
	stopped := g.stopped
	sess := g.sockets[cid]
	live := g.isCurrentControlSessionLocked(sess) && g.isLiveReadyControl(sess)
	g.mu.Unlock()
	if stopped || live {
		return
	}

	wakeCtx, cancel := context.WithTimeout(context.WithoutCancel(baseCtx), 15*time.Second)
	defer cancel()

	dev, err := g.cfg.Stores.Devices.GetByID(wakeCtx, cid)
	if err != nil || dev == nil || !dev.Enabled || dev.FcmToken == nil || *dev.FcmToken == "" {
		return
	}
	if g.hasLiveControlSocket(cid) {
		return
	}
	_, _ = g.fcm.SendEach(wakeCtx, []simp.FcmMessage{simp.WakeMessage(*dev.FcmToken)}, cid)
}

func (g *Gateway) wakeDevice(ctx context.Context, deviceID string) {
	cid := simp.CanonicalID(deviceID)
	if g.hasLiveControlSocket(cid) {
		return
	}

	g.wakeMu.Lock()
	if g.wakeFlights == nil {
		g.wakeFlights = make(map[string]*deviceWakeFlight)
	}
	flight, exists := g.wakeFlights[cid]
	if !exists {
		done := make(chan struct{})
		flight = &deviceWakeFlight{activeDone: done}
		g.wakeFlights[cid] = flight
		g.wakeMu.Unlock()

		detachedCtx := context.WithoutCancel(ctx)
		go func() {
			curDone := done
			for {
				g.sendSingleWake(detachedCtx, cid)

				g.wakeMu.Lock()
				close(curDone)
				if flight.trailingDone == nil {
					delete(g.wakeFlights, cid)
					g.wakeMu.Unlock()
					return
				}
				curDone = flight.trailingDone
				flight.activeDone = curDone
				flight.trailingDone = nil
				g.wakeMu.Unlock()
			}
		}()

		select {
		case <-done:
		case <-ctx.Done():
		}
		return
	}

	if flight.trailingDone == nil {
		flight.trailingDone = make(chan struct{})
	}
	waitCh := flight.trailingDone
	g.wakeMu.Unlock()

	select {
	case <-waitCh:
	case <-ctx.Done():
	}
}

func (g *Gateway) handleGrantsChanged(deviceID string, grants []simp.Scope) {
	cid := simp.CanonicalID(deviceID)
	hasScreen := slices.Contains(grants, simp.ScopeScreen)
	hasData := slices.Contains(grants, simp.ScopeData)

	g.mu.Lock()
	g.bumpWSAuthEpochLocked(cid)
	ctrlSess := g.sockets[cid]
	delete(g.sockets, cid)
	if ctrlSess != nil {
		ctrlSess.closed.Store(true)
	}
	var audioToClose []*wsSession
	for k, pair := range g.audio {
		if strings.HasPrefix(k, cid+":") {
			if pair.device != nil {
				audioToClose = append(audioToClose, pair.device)
			}
			if pair.consumer != nil {
				audioToClose = append(audioToClose, pair.consumer)
			}
			delete(g.audio, k)
		}
	}
	delete(g.activeCalls, cid)

	var screensToClose []string
	if !hasScreen {
		delete(g.screenPolicies, cid)
		delete(g.screenPolicyOrder, cid)
		for _, pair := range g.screens {
			if pair.deviceID == cid {
				screensToClose = append(screensToClose, pair.sessionID)
			}
		}
	}

	var streamsToAbort []*streamSlot
	if !hasData {
		g.bumpDataAuthEpochLocked(cid)
		for key, slot := range g.streams {
			if slot.deviceID == cid {
				slot.settled = true
				delete(g.streams, key)
				streamsToAbort = append(streamsToAbort, slot)
			}
		}
	}
	g.mu.Unlock()

	for _, as := range audioToClose {
		as.closeWith(websocket.CloseNormalClosure, "Authorization changed")
	}
	for _, sid := range screensToClose {
		g.closeScreen(cid, sid, websocket.ClosePolicyViolation, "Screen authorization revoked", "")
	}
	for _, slot := range streamsToAbort {
		slot.triggerAbort("Data authorization revoked", http.StatusForbidden)
	}
	if ctrlSess != nil {
		gVal := grants
		if gVal == nil {
			gVal = []simp.Scope{}
		}
		ctrlSess.sendJSONAndClose(map[string]any{
			"kind":         "ready",
			"grants":       gVal,
			"capabilities": []simp.Scope{},
			"health":       map[string]any{},
			"lastSeenAt":   time.Now().UnixMilli(),
		}, websocket.CloseNormalClosure, "Authorization changed; reconnect", 250*time.Millisecond)
	}
}

func stripPrefixSegment(path, prefix string) string {
	if path == prefix {
		return "/"
	}
	if strings.HasPrefix(path, prefix+"/") {
		return path[len(prefix):]
	}
	return path
}

func parseRouteParts(u *url.URL) (cleanPath string, parts []string) {
	p := u.RawPath
	if p == "" {
		p = u.EscapedPath()
	}
	if p == "" {
		p = "/"
	}
	p = stripPrefixSegment(p, "/api/v1/sender")
	p = stripPrefixSegment(p, "/gateway")
	if p == "" {
		p = "/"
	}

	var rawSegs []string
	for _, seg := range strings.Split(p, "/") {
		if seg != "" {
			unescaped, err := url.PathUnescape(seg)
			if err != nil {
				unescaped = seg
			}
			rawSegs = append(rawSegs, unescaped)
		}
	}

	parts = make([]string, len(rawSegs))
	for i, seg := range rawSegs {
		if i == 3 && rawSegs[0] == "devices" &&
			(rawSegs[2] == "audio" || rawSegs[2] == "screen" || rawSegs[2] == "streams") {
			// Preserve caller case and decoded characters for callId, sessionId, and streamId.
			parts[i] = seg
			continue
		}
		if i > 0 && simp.IsUUID(seg) {
			parts[i] = simp.CanonicalID(seg)
			continue
		}
		parts[i] = seg
	}
	cleanUnescaped, err := url.PathUnescape(p)
	if err != nil {
		cleanUnescaped = p
	}
	return cleanUnescaped, parts
}

func isWebSocketUpgrade(r *http.Request) bool {
	return r.Method == http.MethodGet && strings.EqualFold(r.Header.Get("Upgrade"), "websocket")
}

func writeJSONData(w http.ResponseWriter, status int, data any) {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(map[string]any{
		"data": simp.PublicData(data),
	}); err != nil {
		writeError(w, err)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write(buf.Bytes())
}

func writeError(w http.ResponseWriter, err error, extraHeaders ...map[string]string) {
	for _, hdrs := range extraHeaders {
		for k, v := range hdrs {
			w.Header().Set(k, v)
		}
	}
	status, body := simp.ToErrorResponse(err)
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if encErr := enc.Encode(body); encErr != nil {
		status = http.StatusInternalServerError
		buf.Reset()
		buf.WriteString("{\"success\":false,\"error\":\"Internal server error\"}\n")
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write(buf.Bytes())
}

func readJSONBodyRaw(r *http.Request, limit int64) ([]byte, error) {
	if rawCL := strings.TrimSpace(r.Header.Get("Content-Length")); rawCL != "" {
		if !digitsOnlyRe.MatchString(rawCL) {
			return nil, simp.BadRequest("Invalid Content-Length")
		}
		parsedLen, err := strconv.ParseInt(rawCL, 10, 64)
		if err != nil || parsedLen > limit {
			return nil, simp.PayloadTooLarge("Request body too large")
		}
	}
	if r.Body == nil {
		return nil, simp.BadRequest("Invalid JSON")
	}
	data, err := io.ReadAll(io.LimitReader(r.Body, limit+1))
	if err != nil {
		return nil, simp.BadRequest("Invalid JSON")
	}
	if int64(len(data)) > limit {
		return nil, simp.PayloadTooLarge("Request body too large")
	}
	if len(bytes.TrimSpace(data)) == 0 {
		return nil, simp.BadRequest("Invalid JSON")
	}
	if !utf8.Valid(data) {
		return nil, simp.BadRequest("Invalid UTF-8")
	}
	if simp.HasLoneJSONSurrogate(data) {
		return nil, simp.BadRequest("Invalid UTF-16 surrogate")
	}
	return data, nil
}

func decodeJSONObjectBytes(raw []byte) (map[string]any, error) {
	if !utf8.Valid(raw) {
		return nil, simp.BadRequest("Invalid UTF-8")
	}
	if simp.HasLoneJSONSurrogate(raw) {
		return nil, simp.BadRequest("Invalid UTF-16 surrogate")
	}
	var obj map[string]any
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if err := dec.Decode(&obj); err != nil {
		return nil, simp.BadRequest("Invalid JSON")
	}
	if obj == nil {
		return nil, simp.BadRequest("Expected object")
	}
	var extra any
	if err := dec.Decode(&extra); err != io.EOF {
		return nil, simp.BadRequest("Invalid JSON")
	}
	if simp.HasInvalidJSONNumber(obj) {
		return nil, simp.BadRequest("Invalid number")
	}
	if simp.HasInvalidTextValue(obj) {
		return nil, simp.BadRequest("Invalid JSON")
	}
	return obj, nil
}

func unmarshalRequestJSON(raw []byte, dst any) error {
	if err := json.Unmarshal(raw, dst); err != nil {
		var httpErr *simp.HttpError
		if errors.As(err, &httpErr) {
			return httpErr
		}
		return simp.BadRequest("Invalid JSON")
	}
	return nil
}

func parsePaginationQuery(q url.Values) (int, int, error) {
	var page, limit int
	if q.Has("page") {
		rawPage := q.Get("page")
		if !digitsOnlyRe.MatchString(rawPage) {
			return 0, 0, simp.BadRequest("Invalid page")
		}
		p, err := strconv.ParseInt(rawPage, 10, 64)
		if err != nil || p < 1 || p > math.MaxInt32 {
			return 0, 0, simp.BadRequest("Invalid page")
		}
		page = int(p)
	}
	if q.Has("limit") {
		rawLimit := q.Get("limit")
		if !digitsOnlyRe.MatchString(rawLimit) {
			return 0, 0, simp.BadRequest("Invalid limit")
		}
		l, err := strconv.ParseInt(rawLimit, 10, 64)
		if err != nil || l < 1 || l > math.MaxInt32 {
			return 0, 0, simp.BadRequest("Invalid limit")
		}
		limit = int(l)
	}
	return page, limit, nil
}

func validateWebhookRawFields(obj map[string]any) error {
	for _, k := range []string{"deliveryUrl", "signingSecret", "isActive"} {
		if val, exists := obj[k]; exists && val == nil {
			return simp.BadRequest(k + " cannot be null")
		}
	}
	if evRaw, exists := obj["events"]; exists {
		if evRaw == nil {
			return simp.BadRequest("events cannot be null")
		}
		arr, ok := evRaw.([]any)
		if !ok {
			return simp.BadRequest("events must be an array")
		}
		for _, item := range arr {
			if item == nil {
				return simp.BadRequest("events must contain non-empty strings")
			}
			if _, ok := item.(string); !ok {
				return simp.BadRequest("events must contain strings")
			}
		}
	}
	return nil
}

func (g *Gateway) requireOwningDeviceKey(ctx context.Context, r *http.Request, deviceID string) (string, error) {
	key := r.Header.Get("x-api-key")
	resolvedID, ok, err := simp.ResolveDeviceByApiKey(ctx, g.cfg.Stores.Devices, key)
	if err != nil {
		return "", err
	}
	if !ok || resolvedID != simp.CanonicalID(deviceID) {
		return "", simp.Forbidden("Owning device key required")
	}
	if _, err := g.Control.RequireEnabled(ctx, deviceID); err != nil {
		return "", err
	}
	return key, nil
}

// ServeHTTP implements net/http.Handler.
func (g *Gateway) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	cleanPath, parts := parseRouteParts(r.URL)

	// Check WebSocket upgrade routes first.
	if len(parts) >= 3 && parts[0] == "devices" &&
		(parts[2] == "socket" || parts[2] == "audio" || parts[2] == "screen") {
		if isWebSocketUpgrade(r) {
			g.handleWebSocketUpgrade(w, r, parts)
			return
		}
		writeError(w, simp.BadRequest("WebSocket upgrade required"))
		return
	}

	// Binary stream pipe route handles its own streaming headers and errors.
	if len(parts) >= 3 && parts[0] == "devices" && parts[2] == "streams" {
		if len(parts) != 4 {
			writeError(w, simp.NotFound("Not found"), streamCloseHeaders(r))
			return
		}
		g.handleStream(w, r, parts[1], parts[3])
		return
	}

	if err := g.handleHTTP(w, r, cleanPath, parts); err != nil {
		writeError(w, err)
	}
}

func (g *Gateway) handleCommandSubmitted(_ context.Context, rec simp.CommandRecord, replay bool) {
	isScreenCmd := rec.Type == "screen.start" || rec.Type == "screen.stop"
	if !isScreenCmd {
		return
	}
	nowMs := g.Control.Now()
	if rec.Status != "pending" || rec.ExpiresAt <= nowMs {
		return
	}
	// Allow an in-flight concurrent retry (created within the last 2s and not yet seen)
	// to install the policy atomically under g.mu before OnQueued/HTTP return if it races
	// ahead of the primary submitter, while ignoring historical replays of older commands.
	if replay && (nowMs-rec.CreatedAt > 2000 || rec.CreatedAt > nowMs+2000) {
		return
	}

	sid, _ := rec.Params["sessionId"].(string)
	var closePendingConsumer bool
	var shouldCloseStopped bool

	g.mu.Lock()
	if g.seenScreenCommands[rec.ID] {
		g.mu.Unlock()
		return
	}
	if len(g.seenScreenCmdOrder) >= maxSeenScreenCommands {
		oldest := g.seenScreenCmdOrder[0]
		g.seenScreenCmdOrder = g.seenScreenCmdOrder[1:]
		delete(g.seenScreenCommands, oldest)
	}
	g.seenScreenCommands[rec.ID] = true
	g.seenScreenCmdOrder = append(g.seenScreenCmdOrder, rec.ID)

	if rec.Type == "screen.start" {
		ctrlAllowed := true
		if cVal, ok := rec.Params["control"].(bool); ok && !cVal {
			ctrlAllowed = false
		}
		closePendingConsumer = g.setScreenPolicyLocked(rec.DeviceID, sid, ctrlAllowed, rec.ExpiresAt, true, nowMs)
	} else if rec.Type == "screen.stop" {
		g.deleteScreenPolicyLocked(rec.DeviceID, sid)
		shouldCloseStopped = true
	}
	g.mu.Unlock()

	if closePendingConsumer {
		g.closeScreen(rec.DeviceID, sid, websocket.ClosePolicyViolation, "Screen control is disabled for this session", "consumer")
	}
	if shouldCloseStopped {
		g.closeScreen(rec.DeviceID, sid, websocket.CloseNormalClosure, "Screen session ended", "")
	}
}

func (g *Gateway) handleHTTP(w http.ResponseWriter, r *http.Request, cleanPath string, parts []string) error {
	ctx := r.Context()
	method := r.Method

	if cleanPath == "/health" && method == http.MethodGet {
		writeJSONData(w, http.StatusOK, map[string]any{"ok": true, "protocol": 1})
		return nil
	}

	// POST /enrollments
	if len(parts) == 1 && parts[0] == "enrollments" && method == http.MethodPost {
		if _, err := simp.RequireServer(r.Header, g.cfg.ServerSecret); err != nil {
			return err
		}
		raw, err := readJSONBodyRaw(r, MaxSmallJSONBodyBytes)
		if err != nil {
			return err
		}
		obj, err := decodeJSONObjectBytes(raw)
		if err != nil {
			return err
		}
		for k := range obj {
			if k != "scopes" {
				return simp.BadRequest("Unknown field: " + k)
			}
		}
		scopes, err := simp.ParseScopesAny(obj["scopes"])
		if err != nil {
			return err
		}
		res, err := g.Control.Enrollment(ctx, scopes, nil)
		if err != nil {
			return err
		}
		writeJSONData(w, http.StatusOK, res)
		return nil
	}

	// POST /devices & GET /devices
	if len(parts) == 1 && parts[0] == "devices" {
		if method == http.MethodPost {
			isAdmin := simp.VerifyServerSecret(r.Header, g.cfg.ServerSecret)
			enrollmentToken := ""
			if !isAdmin {
				enrollmentToken = r.Header.Get("x-enrollment-token")
				if enrollmentToken == "" || !simp.EnrollmentTokenRe.MatchString(enrollmentToken) {
					return simp.Unauthorized("Missing or invalid credentials")
				}
			}
			raw, err := readJSONBodyRaw(r, MaxSmallJSONBodyBytes)
			if err != nil {
				return err
			}
			input, err := parseRegisterDeviceInput(raw)
			if err != nil {
				return err
			}

			scopes := []simp.Scope{simp.ScopeSMS}
			var meta map[string]any
			if !isAdmin {
				consumed, cErr := g.Control.ConsumeEnrollment(ctx, enrollmentToken)
				if cErr != nil {
					return cErr
				}
				scopes = consumed.Scopes
				meta = consumed.Metadata
			}
			reg, err := g.Control.Register(ctx, input, scopes)
			if err != nil {
				return err
			}
			if g.cfg.OnRegistered != nil {
				if err := g.cfg.OnRegistered(ctx, reg.Device, meta); err != nil {
					return err
				}
			}
			writeJSONData(w, http.StatusCreated, reg)
			return nil
		}
		if method == http.MethodGet {
			if _, err := simp.RequireServer(r.Header, g.cfg.ServerSecret); err != nil {
				return err
			}
			devs, err := g.Sender.GetDevices(ctx)
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusOK, devs)
			return nil
		}
	}

	// Control routes: /devices/{id}/{commands|results|events|capabilities}
	if len(parts) >= 3 && parts[0] == "devices" {
		deviceID := parts[1]
		res := parts[2]
		if res == "commands" || res == "results" || res == "events" || res == "capabilities" {
			if _, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret); err != nil {
				return err
			}
			switch res {
			case "commands":
				if method == http.MethodPost && len(parts) == 3 {
					if _, err := simp.RequireServer(r.Header, g.cfg.ServerSecret); err != nil {
						return err
					}
					raw, err := readJSONBodyRaw(r, MaxSmallJSONBodyBytes)
					if err != nil {
						return err
					}
					var input simp.CommandInput
					if err := unmarshalRequestJSON(raw, &input); err != nil {
						return err
					}
					rec, err := g.Control.Submit(ctx, deviceID, input)
					if err != nil {
						return err
					}
					writeJSONData(w, http.StatusAccepted, rec)
					return nil
				}
				if method == http.MethodGet && len(parts) == 3 {
					if _, err := g.requireOwningDeviceKey(ctx, r, deviceID); err != nil {
						return err
					}
					g.reconcileExpiredSms(ctx, deviceID)
					pending, err := g.Control.Pending(ctx, deviceID)
					if err != nil {
						return err
					}
					writeJSONData(w, http.StatusOK, pending)
					return nil
				}
				if method == http.MethodGet && len(parts) == 4 {
					g.reconcileExpiredSms(ctx, deviceID)
					rec, err := g.Control.Command(ctx, deviceID, parts[3])
					if err != nil {
						return err
					}
					writeJSONData(w, http.StatusOK, rec)
					return nil
				}

			case "results":
				if method == http.MethodPost && len(parts) == 3 {
					if _, err := g.requireOwningDeviceKey(ctx, r, deviceID); err != nil {
						return err
					}
					raw, err := readJSONBodyRaw(r, MaxMediumJSONBodyBytes)
					if err != nil {
						return err
					}
					var input simp.ResultInput
					if err := unmarshalRequestJSON(raw, &input); err != nil {
						return err
					}
					rec, err := g.Control.Complete(ctx, deviceID, input)
					if err != nil {
						return err
					}
					writeJSONData(w, http.StatusOK, rec)
					return nil
				}

			case "events":
				if len(parts) == 3 && method == http.MethodGet {
					query := r.URL.Query()
					after := int64(0)
					if rawAfter := query.Get("after"); rawAfter != "" || query.Has("after") {
						if !digitsOnlyRe.MatchString(rawAfter) {
							return simp.BadRequest("Invalid event cursor")
						}
						parsed, pErr := strconv.ParseInt(rawAfter, 10, 64)
						if pErr != nil {
							return simp.BadRequest("Invalid event cursor")
						}
						after = parsed
					}
					var typeFilter *string
					if query.Has("type") {
						t := query.Get("type")
						typeFilter = &t
					}
					events, err := g.Control.Events(ctx, deviceID, after, typeFilter)
					if err != nil {
						return err
					}
					writeJSONData(w, http.StatusOK, events)
					return nil
				}
				if len(parts) == 3 && method == http.MethodPost {
					if _, err := g.requireOwningDeviceKey(ctx, r, deviceID); err != nil {
						return err
					}
					raw, err := readJSONBodyRaw(r, MaxSmallJSONBodyBytes)
					if err != nil {
						return err
					}
					var input simp.EventInput
					if err := unmarshalRequestJSON(raw, &input); err != nil {
						return err
					}
					ev, err := g.Control.Event(ctx, deviceID, input)
					if err != nil {
						return err
					}
					if input.Type == "voice.call" {
						callID, _ := input.Data["callId"].(string)
						state, _ := input.Data["state"].(string)
						if state == "ended" || state == "failed" {
							cid := simp.CanonicalID(deviceID)
							g.mu.Lock()
							if cur, ok := g.activeCalls[cid]; ok && cur.callID == callID {
								delete(g.activeCalls, cid)
							}
							g.mu.Unlock()
							if callID != "" {
								g.closeAudio(cid, callID, websocket.CloseNormalClosure, "Call ended")
							}
						}
					}
					writeJSONData(w, http.StatusOK, ev)
					return nil
				}

			case "capabilities":
				if len(parts) == 3 && method == http.MethodGet {
					if !simp.VerifyServerSecret(r.Header, g.cfg.ServerSecret) {
						if _, err := g.Control.RequireEnabled(ctx, deviceID); err != nil {
							return err
						}
					}
					caps, err := g.Control.Capabilities(ctx, deviceID)
					if err != nil {
						return err
					}
					cid := simp.CanonicalID(deviceID)
					g.mu.Lock()
					sess := g.sockets[cid]
					g.mu.Unlock()
					lastSeen := int64(0)
					if caps.LastSeenAt != nil {
						lastSeen = *caps.LastSeenAt
					}
					online := sess != nil && !sess.closed.Load() && (time.Now().UnixMilli()-lastSeen < HeartbeatTimeout.Milliseconds())
					caps.Online = &online
					writeJSONData(w, http.StatusOK, caps)
					return nil
				}
				if len(parts) == 3 && method == http.MethodPatch {
					if _, err := simp.RequireServer(r.Header, g.cfg.ServerSecret); err != nil {
						return err
					}
					raw, err := readJSONBodyRaw(r, MaxSmallJSONBodyBytes)
					if err != nil {
						return err
					}
					obj, err := decodeJSONObjectBytes(raw)
					if err != nil {
						return err
					}
					for k := range obj {
						if k != "scopes" {
							return simp.BadRequest("Unknown field: " + k)
						}
					}
					scopes, err := simp.ParseScopesAny(obj["scopes"])
					if err != nil {
						return err
					}
					granted, err := g.Control.Grant(ctx, deviceID, scopes)
					if err != nil {
						return err
					}
					writeJSONData(w, http.StatusOK, map[string]any{"grants": granted})
					return nil
				}
			}
			return simp.NotFound("Not found")
		}
	}

	// GET|PATCH /devices/{id}
	if len(parts) == 2 && parts[0] == "devices" && simp.IsUUID(parts[1]) {
		deviceID := parts[1]
		identity, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret)
		if err != nil {
			return err
		}
		if method == http.MethodGet {
			dev, err := g.Sender.GetDevice(ctx, deviceID)
			if err != nil {
				return err
			}
			if dev == nil {
				return simp.NotFound("Device not found")
			}
			writeJSONData(w, http.StatusOK, dev)
			return nil
		}
		if method == http.MethodPatch {
			raw, err := readJSONBodyRaw(r, MaxSmallJSONBodyBytes)
			if err != nil {
				return err
			}
			input, err := parseUpdateDeviceInput(raw)
			if err != nil {
				return err
			}
			if identity.Kind == simp.AuthServer && input.Enabled != nil && !*input.Enabled {
				revoked, err := g.Sender.RevokeDeviceWithUpdate(ctx, deviceID, input)
				if err != nil {
					return err
				}
				writeJSONData(w, http.StatusOK, revoked)
				return nil
			}
			dev, err := g.Sender.UpdateDevice(ctx, deviceID, input)
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusOK, dev)
			return nil
		}
	}

	// SMS & Media routes under /devices/{id}/...
	if len(parts) >= 3 && parts[0] == "devices" {
		deviceID := parts[1]
		switch {
		case len(parts) == 3 && parts[2] == "send-sms" && method == http.MethodPost:
			if _, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret); err != nil {
				return err
			}
			raw, err := readJSONBodyRaw(r, MaxRequestBodyBytes)
			if err != nil {
				return err
			}
			input, err := parseSendSMSInput(raw)
			if err != nil {
				return err
			}
			input.DeviceID = deviceID
			res, err := g.Sender.SendSMS(ctx, input)
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusOK, res)
			return nil

		case len(parts) == 3 && parts[2] == "send-bulk-sms" && method == http.MethodPost:
			if _, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret); err != nil {
				return err
			}
			raw, err := readJSONBodyRaw(r, MaxMediumJSONBodyBytes)
			if err != nil {
				return err
			}
			input, err := parseSendBulkSMSInput(raw)
			if err != nil {
				return err
			}
			input.DeviceID = deviceID
			res, err := g.Sender.SendBulkSMS(ctx, input)
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusOK, res)
			return nil

		case len(parts) == 3 && parts[2] == "receive-sms" && method == http.MethodPost:
			if _, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret); err != nil {
				return err
			}
			raw, err := readJSONBodyRaw(r, MaxRequestBodyBytes)
			if err != nil {
				return err
			}
			input, err := parseReceiveSMSInput(raw)
			if err != nil {
				return err
			}
			input.DeviceID = deviceID
			sms, err := g.Sender.ReceiveSMS(ctx, input)
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusOK, sms)
			return nil

		case len(parts) == 3 && parts[2] == "sms-status" && method == http.MethodPatch:
			if _, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret); err != nil {
				return err
			}
			raw, err := readJSONBodyRaw(r, MaxSmallJSONBodyBytes)
			if err != nil {
				return err
			}
			input, err := parseUpdateSMSStatusInput(raw)
			if err != nil {
				return err
			}
			input.DeviceID = deviceID
			res, err := g.Sender.UpdateSMSStatus(ctx, input)
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusOK, res)
			return nil

		case len(parts) == 3 && parts[2] == "messages" && method == http.MethodGet:
			if _, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret); err != nil {
				return err
			}
			q := r.URL.Query()
			page, limit, err := parsePaginationQuery(q)
			if err != nil {
				return err
			}
			msgType := ""
			if q.Has("type") {
				msgType = q.Get("type")
				if msgType != "sent" && msgType != "received" && msgType != "all" {
					return simp.BadRequest("Invalid type")
				}
			}
			if msgType != "received" {
				g.reconcileExpiredSms(ctx, deviceID)
			}
			res, err := g.Sender.GetMessages(ctx, deviceID, simp.ListSmsOptions{
				Type:  msgType,
				Page:  page,
				Limit: limit,
			})
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusOK, res)
			return nil

		case len(parts) == 3 && parts[2] == "get-received-sms" && method == http.MethodGet:
			if _, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret); err != nil {
				return err
			}
			q := r.URL.Query()
			page, limit, err := parsePaginationQuery(q)
			if err != nil {
				return err
			}
			res, err := g.Sender.GetReceivedSMS(ctx, deviceID, simp.ListSmsOptions{
				Page:  page,
				Limit: limit,
			})
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusOK, res)
			return nil

		case len(parts) == 4 && parts[2] == "sms" && method == http.MethodGet:
			if _, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret); err != nil {
				return err
			}
			sms, err := g.Sender.GetSMS(ctx, deviceID, parts[3])
			if err != nil {
				return err
			}
			if sms != nil && sms.Status == "pending" {
				if g.reconcileExpiredSms(ctx, deviceID) {
					sms, err = g.Sender.GetSMS(ctx, deviceID, parts[3])
					if err != nil {
						return err
					}
				}
			}
			writeJSONData(w, http.StatusOK, sms)
			return nil

		case len(parts) == 4 && parts[2] == "sms-batch" && method == http.MethodGet:
			if _, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret); err != nil {
				return err
			}
			batch, err := g.Sender.GetSmsBatch(ctx, deviceID, parts[3])
			if err != nil {
				return err
			}
			if batch != nil && (batch.Batch.Status == "pending" || batch.Batch.Status == "processing") {
				if g.reconcileExpiredSms(ctx, deviceID) {
					batch, err = g.Sender.GetSmsBatch(ctx, deviceID, parts[3])
					if err != nil {
						return err
					}
				}
			}
			writeJSONData(w, http.StatusOK, batch)
			return nil

		case len(parts) == 4 && parts[2] == "media" && method == http.MethodGet:
			if _, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret); err != nil {
				return err
			}
			media, err := g.Sender.GetMedia(ctx, deviceID, parts[3])
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusOK, media)
			return nil
		}
	}

	// GET /stats
	if len(parts) == 1 && parts[0] == "stats" && method == http.MethodGet {
		if _, err := simp.RequireServer(r.Header, g.cfg.ServerSecret); err != nil {
			return err
		}
		stats, err := g.Sender.GetStats(ctx)
		if err != nil {
			return err
		}
		writeJSONData(w, http.StatusOK, stats)
		return nil
	}

	// /webhooks...
	if len(parts) == 1 && parts[0] == "webhooks" {
		if _, err := simp.RequireServer(r.Header, g.cfg.ServerSecret); err != nil {
			return err
		}
		if method == http.MethodPost {
			raw, err := readJSONBodyRaw(r, MaxSmallJSONBodyBytes)
			if err != nil {
				return err
			}
			in, err := parseCreateWebhookInput(raw)
			if err != nil {
				return err
			}
			sub, err := g.Sender.CreateWebhook(ctx, simp.NewWebhookSubscription{
				Events:        in.Events,
				DeliveryURL:   in.DeliveryURL,
				SigningSecret: in.SigningSecret,
				IsActive:      in.IsActive,
			})
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusCreated, sub)
			return nil
		}
		if method == http.MethodGet {
			subs, err := g.Sender.ListWebhooks(ctx)
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusOK, subs)
			return nil
		}
	}

	if len(parts) == 2 && parts[0] == "webhooks" && parts[1] == "notifications" && method == http.MethodGet {
		if _, err := simp.RequireServer(r.Header, g.cfg.ServerSecret); err != nil {
			return err
		}
		q := r.URL.Query()
		subID := ""
		if q.Has("webhookSubscriptionId") {
			rawSubID := q.Get("webhookSubscriptionId")
			if !simp.IsUUID(rawSubID) {
				return simp.BadRequest("webhookSubscriptionId must be a UUID")
			}
			subID = simp.CanonicalID(rawSubID)
		}
		page, limit, err := parsePaginationQuery(q)
		if err != nil {
			return err
		}
		notifs, err := g.Sender.ListNotifications(ctx, simp.ListNotificationsOptions{
			Page:                  page,
			Limit:                 limit,
			WebhookSubscriptionID: subID,
			Event:                 q.Get("event"),
		})
		if err != nil {
			return err
		}
		writeJSONData(w, http.StatusOK, notifs)
		return nil
	}

	if len(parts) == 2 && parts[0] == "webhooks" && simp.IsUUID(parts[1]) {
		if _, err := simp.RequireServer(r.Header, g.cfg.ServerSecret); err != nil {
			return err
		}
		id := parts[1]
		if method == http.MethodGet {
			sub, err := g.Sender.GetWebhook(ctx, id)
			if err != nil {
				return err
			}
			if sub == nil {
				return simp.NotFound("Webhook not found")
			}
			writeJSONData(w, http.StatusOK, sub)
			return nil
		}
		if method == http.MethodPatch {
			raw, err := readJSONBodyRaw(r, MaxSmallJSONBodyBytes)
			if err != nil {
				return err
			}
			patch, err := parseUpdateWebhookInput(raw)
			if err != nil {
				return err
			}
			sub, err := g.Sender.UpdateWebhook(ctx, id, patch)
			if err != nil {
				return err
			}
			writeJSONData(w, http.StatusOK, sub)
			return nil
		}
	}

	return simp.NotFound("Not found")
}

func parseStrictInt64Field(val any, field string) (int64, error) {
	switch n := val.(type) {
	case json.Number:
		i, err := strconv.ParseInt(n.String(), 10, 64)
		if err != nil {
			return 0, simp.BadRequest("Invalid " + field)
		}
		return i, nil
	case int:
		return int64(n), nil
	case int64:
		return n, nil
	case float64:
		if math.IsNaN(n) || math.IsInf(n, 0) || math.Trunc(n) != n || n < float64(math.MinInt64) || n >= float64(math.MaxInt64) {
			return 0, simp.BadRequest("Invalid " + field)
		}
		return int64(n), nil
	default:
		return 0, simp.BadRequest("Invalid " + field)
	}
}

func parseStrictIntField(val any, field string) (int, error) {
	i64, err := parseStrictInt64Field(val, field)
	if err != nil {
		return 0, err
	}
	if strconv.IntSize == 32 && (i64 < math.MinInt32 || i64 > math.MaxInt32) {
		return 0, simp.BadRequest("Invalid " + field)
	}
	return int(i64), nil
}

func parseStringSliceField(val any, field string) ([]string, error) {
	if val == nil {
		return nil, simp.BadRequest(field + " cannot be null")
	}
	arr, ok := val.([]any)
	if !ok {
		return nil, simp.BadRequest(field + " must be an array")
	}
	out := make([]string, len(arr))
	for i, item := range arr {
		s, ok := item.(string)
		if !ok {
			return nil, simp.BadRequest(field + " must contain strings")
		}
		out[i] = s
	}
	return out, nil
}

func parseMmsAttachmentsField(val any, label string) ([]simp.MmsAttachmentInput, error) {
	if val == nil {
		return nil, simp.BadRequest(label + "attachments cannot be null")
	}
	arr, ok := val.([]any)
	if !ok {
		return nil, simp.BadRequest(label + "attachments must be an array")
	}
	out := make([]simp.MmsAttachmentInput, len(arr))
	for i, item := range arr {
		m, ok := item.(map[string]any)
		if !ok || m == nil {
			return nil, simp.BadRequest(fmt.Sprintf("%sattachments[%d] must be an object", label, i))
		}
		for k := range m {
			if k != "contentType" && k != "name" && k != "data" {
				return nil, simp.BadRequest(fmt.Sprintf("%sattachments[%d]: unknown field %s", label, i, k))
			}
		}
		ctRaw, hasCT := m["contentType"]
		if !hasCT || ctRaw == nil {
			return nil, simp.BadRequest(fmt.Sprintf("%sattachments[%d].contentType is required", label, i))
		}
		ct, ok := ctRaw.(string)
		if !ok {
			return nil, simp.BadRequest(fmt.Sprintf("%sattachments[%d].contentType must be a string", label, i))
		}
		dataRaw, hasData := m["data"]
		if !hasData || dataRaw == nil {
			return nil, simp.BadRequest(fmt.Sprintf("%sattachments[%d].data is required", label, i))
		}
		dataStr, ok := dataRaw.(string)
		if !ok {
			return nil, simp.BadRequest(fmt.Sprintf("%sattachments[%d].data must be a string", label, i))
		}
		var namePtr *string
		if nameRaw, hasName := m["name"]; hasName && nameRaw != nil {
			ns, ok := nameRaw.(string)
			if !ok {
				return nil, simp.BadRequest(fmt.Sprintf("%sattachments[%d].name must be a string", label, i))
			}
			namePtr = &ns
		}
		out[i] = simp.MmsAttachmentInput{
			ContentType: ct,
			Name:        namePtr,
			Data:        dataStr,
		}
	}
	return out, nil
}

func parseRegisterDeviceInput(raw []byte) (simp.RegisterDeviceInput, error) {
	obj, err := decodeJSONObjectBytes(raw)
	if err != nil {
		return simp.RegisterDeviceInput{}, err
	}
	var out simp.RegisterDeviceInput
	if val, exists := obj["enabled"]; exists {
		if val == nil {
			return simp.RegisterDeviceInput{}, simp.BadRequest("enabled cannot be null")
		}
		b, ok := val.(bool)
		if !ok {
			return simp.RegisterDeviceInput{}, simp.BadRequest("enabled must be a boolean")
		}
		out.Enabled = &b
	}
	if val, exists := obj["fcmToken"]; exists {
		if val == nil {
			return simp.RegisterDeviceInput{}, simp.BadRequest("fcmToken cannot be null")
		}
		s, ok := val.(string)
		if !ok {
			return simp.RegisterDeviceInput{}, simp.BadRequest("fcmToken must be a string")
		}
		out.FcmToken = s
	}
	nullableStrs := []struct {
		key string
		dst **string
	}{
		{"brand", &out.Brand},
		{"manufacturer", &out.Manufacturer},
		{"model", &out.Model},
		{"serial", &out.Serial},
		{"buildId", &out.BuildID},
		{"os", &out.OS},
		{"osVersion", &out.OSVersion},
		{"appVersionName", &out.AppVersionName},
	}
	for _, f := range nullableStrs {
		if val, exists := obj[f.key]; exists && val != nil {
			s, ok := val.(string)
			if !ok {
				return simp.RegisterDeviceInput{}, simp.BadRequest(f.key + " must be a string")
			}
			*f.dst = &s
		}
	}
	nullableInts := []struct {
		key string
		dst **int
	}{
		{"appVersionCode", &out.AppVersionCode},
		{"simCardCount", &out.SimCardCount},
	}
	for _, f := range nullableInts {
		if val, exists := obj[f.key]; exists && val != nil {
			n, pErr := parseStrictIntField(val, f.key)
			if pErr != nil {
				return simp.RegisterDeviceInput{}, pErr
			}
			*f.dst = &n
		}
	}
	return out, nil
}

func parseUpdateDeviceInput(raw []byte) (simp.UpdateDeviceInput, error) {
	obj, err := decodeJSONObjectBytes(raw)
	if err != nil {
		return simp.UpdateDeviceInput{}, err
	}
	var out simp.UpdateDeviceInput
	if val, exists := obj["enabled"]; exists {
		if val == nil {
			return simp.UpdateDeviceInput{}, simp.BadRequest("enabled cannot be null")
		}
		b, ok := val.(bool)
		if !ok {
			return simp.UpdateDeviceInput{}, simp.BadRequest("enabled must be a boolean")
		}
		out.Enabled = &b
	}
	optStrs := []struct {
		key string
		dst *simp.Optional[string]
	}{
		{"fcmToken", &out.FcmToken},
		{"brand", &out.Brand},
		{"manufacturer", &out.Manufacturer},
		{"model", &out.Model},
		{"serial", &out.Serial},
		{"buildId", &out.BuildID},
		{"os", &out.OS},
		{"osVersion", &out.OSVersion},
		{"appVersionName", &out.AppVersionName},
	}
	for _, f := range optStrs {
		if val, exists := obj[f.key]; exists {
			if val == nil {
				*f.dst = simp.Null[string]()
			} else {
				s, ok := val.(string)
				if !ok {
					return simp.UpdateDeviceInput{}, simp.BadRequest(f.key + " must be a string")
				}
				*f.dst = simp.Some(s)
			}
		}
	}
	optInts := []struct {
		key string
		dst *simp.Optional[int]
	}{
		{"appVersionCode", &out.AppVersionCode},
		{"simCardCount", &out.SimCardCount},
	}
	for _, f := range optInts {
		if val, exists := obj[f.key]; exists {
			if val == nil {
				*f.dst = simp.Null[int]()
			} else {
				n, pErr := parseStrictIntField(val, f.key)
				if pErr != nil {
					return simp.UpdateDeviceInput{}, pErr
				}
				*f.dst = simp.Some(n)
			}
		}
	}
	return out, nil
}

func parseSendEntryMap(obj map[string]any, label string) (simp.SendSMSInput, error) {
	var out simp.SendSMSInput
	if val, exists := obj["message"]; exists {
		if val == nil {
			return simp.SendSMSInput{}, simp.BadRequest(label + "message cannot be null")
		}
		s, ok := val.(string)
		if !ok {
			return simp.SendSMSInput{}, simp.BadRequest(label + "message must be a string")
		}
		out.Message = s
	}
	if val, exists := obj["smsBody"]; exists {
		if val == nil {
			return simp.SendSMSInput{}, simp.BadRequest(label + "smsBody cannot be null")
		}
		s, ok := val.(string)
		if !ok {
			return simp.SendSMSInput{}, simp.BadRequest(label + "smsBody must be a string")
		}
		out.SmsBody = s
	}
	if val, exists := obj["recipients"]; exists {
		arr, err := parseStringSliceField(val, label+"recipients")
		if err != nil {
			return simp.SendSMSInput{}, err
		}
		out.Recipients = arr
	}
	if val, exists := obj["receivers"]; exists {
		arr, err := parseStringSliceField(val, label+"receivers")
		if err != nil {
			return simp.SendSMSInput{}, err
		}
		out.Receivers = arr
	}
	if val, exists := obj["simNumber"]; exists {
		if val == nil {
			return simp.SendSMSInput{}, simp.BadRequest(label + "simNumber cannot be null")
		}
		n, err := parseStrictIntField(val, label+"simNumber")
		if err != nil {
			return simp.SendSMSInput{}, err
		}
		out.SimNumber = &n
	}
	if val, exists := obj["subject"]; exists {
		if val == nil {
			return simp.SendSMSInput{}, simp.BadRequest(label + "subject cannot be null")
		}
		s, ok := val.(string)
		if !ok {
			return simp.SendSMSInput{}, simp.BadRequest(label + "subject must be a string")
		}
		out.Subject = &s
	}
	if val, exists := obj["attachments"]; exists {
		atts, err := parseMmsAttachmentsField(val, label)
		if err != nil {
			return simp.SendSMSInput{}, err
		}
		out.Attachments = atts
	}
	if val, exists := obj["metadata"]; exists {
		if val == nil {
			return simp.SendSMSInput{}, simp.BadRequest(label + "metadata cannot be null")
		}
		m, ok := val.(map[string]any)
		if !ok {
			return simp.SendSMSInput{}, simp.BadRequest(label + "metadata must be an object")
		}
		out.Metadata = m
	}
	return out, nil
}

func parseSendSMSInput(raw []byte) (simp.SendSMSInput, error) {
	obj, err := decodeJSONObjectBytes(raw)
	if err != nil {
		return simp.SendSMSInput{}, err
	}
	return parseSendEntryMap(obj, "")
}

func parseSendBulkSMSInput(raw []byte) (simp.SendBulkSMSInput, error) {
	obj, err := decodeJSONObjectBytes(raw)
	if err != nil {
		return simp.SendBulkSMSInput{}, err
	}
	var out simp.SendBulkSMSInput
	if val, exists := obj["messageTemplate"]; exists {
		if val == nil {
			return simp.SendBulkSMSInput{}, simp.BadRequest("messageTemplate cannot be null")
		}
		s, ok := val.(string)
		if !ok {
			return simp.SendBulkSMSInput{}, simp.BadRequest("messageTemplate must be a string")
		}
		out.MessageTemplate = s
	}
	if val, exists := obj["messages"]; exists {
		if val == nil {
			return simp.SendBulkSMSInput{}, simp.BadRequest("messages cannot be null")
		}
		arr, ok := val.([]any)
		if !ok {
			return simp.SendBulkSMSInput{}, simp.BadRequest("messages must be an array")
		}
		out.Messages = make([]simp.BulkSMSMessageInput, len(arr))
		for i, item := range arr {
			label := fmt.Sprintf("messages[%d]: ", i)
			entryMap, ok := item.(map[string]any)
			if !ok || entryMap == nil {
				return simp.SendBulkSMSInput{}, simp.BadRequest(label + "Expected object")
			}
			if _, hasSubj := entryMap["subject"]; hasSubj {
				return simp.SendBulkSMSInput{}, simp.BadRequest(label + "send-bulk-sms sends SMS only; send an MMS with send-sms")
			}
			if _, hasAtt := entryMap["attachments"]; hasAtt {
				return simp.SendBulkSMSInput{}, simp.BadRequest(label + "send-bulk-sms sends SMS only; send an MMS with send-sms")
			}
			parsed, pErr := parseSendEntryMap(entryMap, label)
			if pErr != nil {
				return simp.SendBulkSMSInput{}, pErr
			}
			out.Messages[i] = simp.BulkSMSMessageInput{
				Message:    parsed.Message,
				Recipients: parsed.Recipients,
				SimNumber:  parsed.SimNumber,
				Metadata:   parsed.Metadata,
				SmsBody:    parsed.SmsBody,
				Receivers:  parsed.Receivers,
			}
		}
	}
	return out, nil
}

func parseReceiveSMSInput(raw []byte) (simp.ReceiveSMSInput, error) {
	obj, err := decodeJSONObjectBytes(raw)
	if err != nil {
		return simp.ReceiveSMSInput{}, err
	}
	var out simp.ReceiveSMSInput
	if val, exists := obj["smsId"]; exists {
		if val == nil {
			return simp.ReceiveSMSInput{}, simp.BadRequest("Invalid smsId")
		}
		s, ok := val.(string)
		if !ok || !simp.IsUUID(s) {
			return simp.ReceiveSMSInput{}, simp.BadRequest("Invalid smsId")
		}
		out.SmsID = &s
	}
	if val, exists := obj["sender"]; exists {
		if val == nil {
			return simp.ReceiveSMSInput{}, simp.BadRequest("sender cannot be null")
		}
		s, ok := val.(string)
		if !ok {
			return simp.ReceiveSMSInput{}, simp.BadRequest("sender must be a string")
		}
		out.Sender = s
	}
	if val, exists := obj["message"]; exists {
		if val == nil {
			return simp.ReceiveSMSInput{}, simp.BadRequest("message cannot be null")
		}
		s, ok := val.(string)
		if !ok {
			return simp.ReceiveSMSInput{}, simp.BadRequest("message must be a string")
		}
		out.Message = s
	}
	if val, exists := obj["subject"]; exists && val != nil {
		s, ok := val.(string)
		if !ok {
			return simp.ReceiveSMSInput{}, simp.BadRequest("subject must be a string")
		}
		out.Subject = &s
	}
	if val, exists := obj["attachments"]; exists {
		atts, err := parseMmsAttachmentsField(val, "")
		if err != nil {
			return simp.ReceiveSMSInput{}, err
		}
		out.Attachments = atts
	}
	if val, exists := obj["receivedAt"]; exists {
		if val == nil {
			return simp.ReceiveSMSInput{}, simp.BadRequest("Invalid receivedAt")
		}
		s, ok := val.(string)
		if !ok {
			return simp.ReceiveSMSInput{}, simp.BadRequest("Invalid receivedAt")
		}
		out.ReceivedAt = &s
	}
	if val, exists := obj["receivedAtInMillis"]; exists {
		if val == nil {
			return simp.ReceiveSMSInput{}, simp.BadRequest("Invalid receivedAt")
		}
		ms, err := parseStrictInt64Field(val, "receivedAt")
		if err != nil {
			return simp.ReceiveSMSInput{}, err
		}
		out.ReceivedAtInMillis = &ms
	}
	return out, nil
}

func parseUpdateSMSStatusInput(raw []byte) (simp.UpdateSMSStatusInput, error) {
	obj, err := decodeJSONObjectBytes(raw)
	if err != nil {
		return simp.UpdateSMSStatusInput{}, err
	}
	var out simp.UpdateSMSStatusInput
	if val, exists := obj["smsId"]; exists {
		if val == nil {
			return simp.UpdateSMSStatusInput{}, simp.BadRequest("Invalid smsId")
		}
		s, ok := val.(string)
		if !ok {
			return simp.UpdateSMSStatusInput{}, simp.BadRequest("Invalid smsId")
		}
		out.SmsID = s
	}
	if val, exists := obj["smsBatchId"]; exists {
		if val == nil {
			return simp.UpdateSMSStatusInput{}, simp.BadRequest("Invalid smsBatchId")
		}
		s, ok := val.(string)
		if !ok {
			return simp.UpdateSMSStatusInput{}, simp.BadRequest("Invalid smsBatchId")
		}
		out.SmsBatchID = &s
	}
	if val, exists := obj["status"]; exists {
		if val == nil {
			return simp.UpdateSMSStatusInput{}, simp.BadRequest("status is required")
		}
		s, ok := val.(string)
		if !ok {
			return simp.UpdateSMSStatusInput{}, simp.BadRequest("status must be a string")
		}
		out.Status = s
	}
	for _, tsField := range []struct {
		key string
		dst **int64
	}{
		{"sentAtInMillis", &out.SentAtInMillis},
		{"deliveredAtInMillis", &out.DeliveredAtInMillis},
		{"failedAtInMillis", &out.FailedAtInMillis},
	} {
		if val, exists := obj[tsField.key]; exists {
			if val == nil {
				return simp.UpdateSMSStatusInput{}, simp.BadRequest("Invalid " + tsField.key)
			}
			ms, pErr := parseStrictInt64Field(val, tsField.key)
			if pErr != nil {
				return simp.UpdateSMSStatusInput{}, pErr
			}
			*tsField.dst = &ms
		}
	}
	for _, strField := range []struct {
		key string
		dst **string
	}{
		{"errorCode", &out.ErrorCode},
		{"errorMessage", &out.ErrorMessage},
	} {
		if val, exists := obj[strField.key]; exists {
			if val == nil {
				return simp.UpdateSMSStatusInput{}, simp.BadRequest(strField.key + " cannot be null")
			}
			s, ok := val.(string)
			if !ok {
				return simp.UpdateSMSStatusInput{}, simp.BadRequest(strField.key + " must be a string")
			}
			*strField.dst = &s
		}
	}
	return out, nil
}

func parseCreateWebhookInput(raw []byte) (simp.CreateWebhookInput, error) {
	obj, err := decodeJSONObjectBytes(raw)
	if err != nil {
		return simp.CreateWebhookInput{}, err
	}
	if err := validateWebhookRawFields(obj); err != nil {
		return simp.CreateWebhookInput{}, err
	}
	var out simp.CreateWebhookInput
	if val, exists := obj["deliveryUrl"]; exists {
		s, ok := val.(string)
		if !ok {
			return simp.CreateWebhookInput{}, simp.BadRequest("deliveryUrl must be a string")
		}
		out.DeliveryURL = s
	}
	if val, exists := obj["signingSecret"]; exists {
		s, ok := val.(string)
		if !ok {
			return simp.CreateWebhookInput{}, simp.BadRequest("signingSecret must be a string")
		}
		out.SigningSecret = s
	}
	if val, exists := obj["events"]; exists {
		events, pErr := parseStringSliceField(val, "events")
		if pErr != nil {
			return simp.CreateWebhookInput{}, pErr
		}
		out.Events = events
	}
	if val, exists := obj["isActive"]; exists {
		b, ok := val.(bool)
		if !ok {
			return simp.CreateWebhookInput{}, simp.BadRequest("isActive must be a boolean")
		}
		out.IsActive = &b
	}
	return out, nil
}

func parseUpdateWebhookInput(raw []byte) (simp.WebhookSubscriptionUpdate, error) {
	obj, err := decodeJSONObjectBytes(raw)
	if err != nil {
		return simp.WebhookSubscriptionUpdate{}, err
	}
	if err := validateWebhookRawFields(obj); err != nil {
		return simp.WebhookSubscriptionUpdate{}, err
	}
	var out simp.WebhookSubscriptionUpdate
	if val, exists := obj["deliveryUrl"]; exists {
		s, ok := val.(string)
		if !ok {
			return simp.WebhookSubscriptionUpdate{}, simp.BadRequest("deliveryUrl must be a string")
		}
		out.DeliveryURL = &s
	}
	if val, exists := obj["signingSecret"]; exists {
		s, ok := val.(string)
		if !ok {
			return simp.WebhookSubscriptionUpdate{}, simp.BadRequest("signingSecret must be a string")
		}
		out.SigningSecret = &s
	}
	if val, exists := obj["events"]; exists {
		events, pErr := parseStringSliceField(val, "events")
		if pErr != nil {
			return simp.WebhookSubscriptionUpdate{}, pErr
		}
		out.Events = events
	}
	if val, exists := obj["isActive"]; exists {
		b, ok := val.(bool)
		if !ok {
			return simp.WebhookSubscriptionUpdate{}, simp.BadRequest("isActive must be a boolean")
		}
		out.IsActive = &b
	}
	return out, nil
}

// ── Screen Policy Helpers ──────────────────────────────────────────────────

func (g *Gateway) sweepScreenPoliciesLocked(nowMs int64) {
	for devID, policies := range g.screenPolicies {
		var kept []string
		for _, sid := range g.screenPolicyOrder[devID] {
			pol, ok := policies[sid]
			if !ok {
				continue
			}
			if pol.expiresAt <= nowMs {
				delete(policies, sid)
			} else {
				kept = append(kept, sid)
			}
		}
		if len(policies) == 0 {
			delete(g.screenPolicies, devID)
			delete(g.screenPolicyOrder, devID)
		} else {
			g.screenPolicyOrder[devID] = kept
		}
	}
}

func (g *Gateway) deleteScreenPolicyLocked(rawDeviceID, sessionID string) {
	devID := simp.CanonicalID(rawDeviceID)
	policies := g.screenPolicies[devID]
	if policies == nil {
		return
	}
	delete(policies, sessionID)
	if len(policies) == 0 {
		delete(g.screenPolicies, devID)
		delete(g.screenPolicyOrder, devID)
	}
}

func (g *Gateway) deleteScreenPolicy(rawDeviceID, sessionID string) {
	g.mu.Lock()
	g.deleteScreenPolicyLocked(rawDeviceID, sessionID)
	g.mu.Unlock()
}

func (g *Gateway) getScreenControlAllowedLocked(rawDeviceID, sessionID string) bool {
	devID := simp.CanonicalID(rawDeviceID)
	policies := g.screenPolicies[devID]
	if policies == nil {
		return true
	}
	pol, ok := policies[sessionID]
	if !ok {
		return true
	}
	if pol.expiresAt <= time.Now().UnixMilli() {
		delete(policies, sessionID)
		return true
	}
	return pol.control
}

func (g *Gateway) setScreenPolicyLocked(rawDeviceID, sessionID string, allowControl bool, expiresAt int64, fromCommand bool, nowMs int64) bool {
	devID := simp.CanonicalID(rawDeviceID)
	pairID := devID + ":" + sessionID

	g.sweepScreenPoliciesLocked(nowMs)
	if !fromCommand && allowControl {
		return false
	}
	if fromCommand && allowControl {
		if policies := g.screenPolicies[devID]; policies != nil {
			delete(policies, sessionID)
			if len(policies) == 0 {
				delete(g.screenPolicies, devID)
				delete(g.screenPolicyOrder, devID)
			}
		}
		if pair := g.screens[pairID]; pair != nil {
			pair.controlAllowed = true
		}
		return false
	}

	policies := g.screenPolicies[devID]
	if policies == nil {
		policies = make(map[string]screenPolicy)
		g.screenPolicies[devID] = policies
	}
	existing, hadExisting := policies[sessionID]
	exp := nowMs + defaultScreenPolicyTTL.Milliseconds()
	if expiresAt > 0 {
		exp = expiresAt
	}
	minExp := nowMs + g.screenRendezvousTimeout.Milliseconds() + 30000
	if exp < minExp {
		exp = minExp
	}
	if hadExisting && existing.expiresAt > exp {
		exp = existing.expiresAt
	}
	policies[sessionID] = screenPolicy{
		control:     false,
		fromCommand: fromCommand || (hadExisting && existing.fromCommand),
		expiresAt:   exp,
	}
	order := slices.DeleteFunc(g.screenPolicyOrder[devID], func(s string) bool { return s == sessionID })
	order = append(order, sessionID)
	for len(policies) > maxScreenPoliciesPerDevice && len(order) > 0 {
		victimIdx := 0
		for idx, sid := range order {
			if pol, ok := policies[sid]; ok && !pol.fromCommand {
				victimIdx = idx
				break
			}
		}
		victim := order[victimIdx]
		order = slices.Delete(order, victimIdx, victimIdx+1)
		delete(policies, victim)
	}
	g.screenPolicyOrder[devID] = order

	closePendingConsumer := false
	if pair := g.screens[pairID]; pair != nil {
		pair.controlAllowed = false
		if len(pair.pendingForDevice) > 0 {
			closePendingConsumer = true
		}
	}
	return closePendingConsumer
}

func (g *Gateway) setScreenPolicy(rawDeviceID, sessionID string, allowControl bool, expiresAt int64, fromCommand bool) {
	nowMs := time.Now().UnixMilli()
	g.mu.Lock()
	closePendingConsumer := g.setScreenPolicyLocked(rawDeviceID, sessionID, allowControl, expiresAt, fromCommand, nowMs)
	g.mu.Unlock()

	if closePendingConsumer {
		g.closeScreen(simp.CanonicalID(rawDeviceID), sessionID, websocket.ClosePolicyViolation, "Screen control is disabled for this session", "consumer")
	}
}

func (g *Gateway) countDeviceScreensLocked(deviceID string) int {
	n := 0
	for _, p := range g.screens {
		if p.deviceID == deviceID {
			n++
		}
	}
	return n
}

func (g *Gateway) closeAudio(deviceID, callID string, code int, reason string) {
	id := simp.CanonicalID(deviceID) + ":" + callID
	g.mu.Lock()
	pair := g.audio[id]
	delete(g.audio, id)
	g.mu.Unlock()
	if pair == nil {
		return
	}
	if pair.device != nil {
		pair.device.closeWith(code, reason)
	}
	if pair.consumer != nil {
		pair.consumer.closeWith(code, reason)
	}
}

func (g *Gateway) closeScreen(deviceID, sessionID string, code int, reason string, offenderRole string) {
	id := simp.CanonicalID(deviceID) + ":" + sessionID
	g.mu.Lock()
	pair := g.screens[id]
	delete(g.screens, id)
	if pair != nil && pair.rendezvousTimer != nil {
		pair.rendezvousTimer.Stop()
		pair.rendezvousTimer = nil
	}
	if pair != nil {
		pair.pendingForConsumer = nil
		pair.pendingForDevice = nil
		pair.pendingBytes = 0
	}
	g.mu.Unlock()
	if pair == nil {
		return
	}

	switch offenderRole {
	case "consumer":
		if pair.consumer != nil {
			pair.consumer.closeWith(code, reason)
		}
		if pair.device != nil {
			pair.device.closeWith(websocket.CloseNormalClosure, "Screen peer disconnected")
		}
	case "device":
		if pair.device != nil {
			pair.device.closeWith(code, reason)
		}
		if pair.consumer != nil {
			pair.consumer.closeWith(websocket.CloseNormalClosure, "Screen peer disconnected")
		}
	default:
		if pair.device != nil {
			pair.device.closeWith(code, reason)
		}
		if pair.consumer != nil {
			pair.consumer.closeWith(code, reason)
		}
	}
}

// ── WebSocket Upgrade & Loops (Control, Raw Audio, Live Screen) ────────────

func (g *Gateway) handleWebSocketUpgrade(w http.ResponseWriter, r *http.Request, parts []string) {
	ctx := r.Context()
	rawDeviceID := parts[1]
	resource := parts[2]

	if !simp.IsUUID(rawDeviceID) {
		writeError(w, simp.BadRequest("Invalid device id"))
		return
	}
	deviceID := simp.CanonicalID(rawDeviceID)

	g.mu.Lock()
	stopped := g.stopped
	wsEpoch := g.wsAuthEpoch[deviceID]
	g.mu.Unlock()
	if stopped {
		writeError(w, simp.NewHttpError(http.StatusServiceUnavailable, "Server stopping"))
		return
	}

	isConsumer := (resource == "audio" || resource == "screen") &&
		simp.VerifyServerSecret(r.Header, g.cfg.ServerSecret)
	apiKey := ""
	if !isConsumer {
		var err error
		apiKey, err = g.requireOwningDeviceKey(ctx, r, deviceID)
		if err != nil {
			writeError(w, err)
			return
		}
	} else {
		if _, err := g.Control.RequireEnabled(ctx, deviceID); err != nil {
			writeError(w, err)
			return
		}
	}

	role := "device"
	if isConsumer {
		role = "consumer"
	}
	subID := ""
	if len(parts) >= 4 {
		subID = parts[3]
	}

	switch resource {
	case "socket":
		if len(parts) != 3 {
			writeError(w, simp.NotFound("Not found"))
			return
		}

	case "audio":
		if len(parts) != 4 || subID == "" || len(subID) > 128 {
			writeError(w, simp.BadRequest("Invalid call id"))
			return
		}
		caps, err := g.Control.Capabilities(ctx, deviceID)
		if err != nil {
			writeError(w, err)
			return
		}
		if !slices.Contains(caps.Grants, simp.ScopeVoice) {
			writeError(w, simp.Forbidden("Voice is not granted"))
			return
		}
		g.mu.Lock()
		ctrlSess := g.sockets[deviceID]
		act, hasAct := g.activeCalls[deviceID]
		pair := g.audio[deviceID+":"+subID]
		alreadyAttached := pair != nil && ((isConsumer && pair.consumer != nil) || (!isConsumer && pair.device != nil))
		g.mu.Unlock()
		if !g.isLiveControl(ctrlSess) || !hasAct || act.callID != subID || act.mode != "raw" {
			writeError(w, simp.Conflict("Raw call is not active on the current connection"))
			return
		}
		if alreadyAttached {
			writeError(w, simp.Conflict("Audio peer already attached"))
			return
		}

	case "screen":
		if len(parts) != 4 || !simp.ScreenSessionIDRe.MatchString(subID) {
			writeError(w, simp.BadRequest("Invalid session id"))
			return
		}
		caps, err := g.Control.Capabilities(ctx, deviceID)
		if err != nil {
			writeError(w, err)
			return
		}
		if !slices.Contains(caps.Grants, simp.ScopeScreen) {
			writeError(w, simp.Forbidden("Screen is not granted"))
			return
		}
		g.mu.Lock()
		pair := g.screens[deviceID+":"+subID]
		alreadyAttached := pair != nil && ((isConsumer && pair.consumer != nil) || (!isConsumer && pair.device != nil))
		tooMany := pair == nil && g.countDeviceScreensLocked(deviceID) >= g.maxScreenSessions
		g.mu.Unlock()
		if alreadyAttached {
			writeError(w, simp.Conflict("Screen peer already attached"))
			return
		}
		if tooMany {
			writeError(w, simp.Conflict("Too many active screen sessions"))
			return
		}
	}

	g.mu.Lock()
	if g.stopped {
		g.mu.Unlock()
		writeError(w, simp.NewHttpError(http.StatusServiceUnavailable, "Server stopping"))
		return
	}
	if g.wsAuthEpoch[deviceID] != wsEpoch {
		g.mu.Unlock()
		writeError(w, simp.Forbidden("Authorization changed; reconnect"))
		return
	}
	g.mu.Unlock()

	conn, err := g.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}

	switch resource {
	case "socket":
		g.runControlSocket(conn, deviceID, apiKey, wsEpoch)
	case "audio":
		g.runAudioSocket(conn, deviceID, subID, role, wsEpoch)
	case "screen":
		g.runScreenSocket(conn, deviceID, subID, role, wsEpoch)
	}
}

func readBoundedWSFrame(conn *websocket.Conn, limit int64) (int, []byte, bool, error) {
	mt, reader, err := conn.NextReader()
	if err != nil {
		return 0, nil, false, err
	}
	data, err := io.ReadAll(io.LimitReader(reader, limit+1))
	if err != nil {
		return mt, nil, false, err
	}
	if int64(len(data)) > limit {
		return mt, nil, true, nil
	}
	return mt, data, false, nil
}

func (g *Gateway) runControlSocket(conn *websocket.Conn, deviceID, apiKey string, wsEpoch uint64) {
	sess := newWSSession(conn, deviceID, apiKey, "device", "control", "", "", wsEpoch)

	g.mu.Lock()
	if g.stopped {
		g.mu.Unlock()
		sess.closeWith(websocket.CloseGoingAway, "Server stopping")
		return
	}
	if g.wsAuthEpoch[deviceID] != wsEpoch {
		g.mu.Unlock()
		sess.closeWith(websocket.ClosePolicyViolation, "Authorization changed; reconnect")
		return
	}
	prevCall, hadPrevCall := g.activeCalls[deviceID]
	delete(g.activeCalls, deviceID)
	prevSess := g.sockets[deviceID]
	g.sockets[deviceID] = sess
	g.mu.Unlock()

	if hadPrevCall {
		g.closeAudio(deviceID, prevCall.callID, websocket.CloseNormalClosure, "Call ended")
	}
	if prevSess != nil {
		prevSess.closeWith(websocket.CloseNormalClosure, "Replaced by a new connection")
	}

	defer func() {
		var endedCall string
		g.mu.Lock()
		if g.sockets[deviceID] == sess {
			delete(g.sockets, deviceID)
			if act, ok := g.activeCalls[deviceID]; ok {
				endedCall = act.callID
				delete(g.activeCalls, deviceID)
			}
		}
		g.mu.Unlock()
		if endedCall != "" {
			g.closeAudio(deviceID, endedCall, websocket.CloseNormalClosure, "Call ended")
		}
		sess.closeWith(0, "")
	}()

	for {
		mt, rawFrame, tooBig, err := readBoundedWSFrame(conn, MaxWSPayloadBytes)
		if err != nil {
			return
		}
		if tooBig {
			sess.closeWith(websocket.CloseMessageTooBig, "Message too big")
			return
		}
		if mt != websocket.TextMessage {
			sess.closeWith(websocket.ClosePolicyViolation, "Invalid or unauthorized control frame")
			return
		}
		if fErr := g.handleControlFrame(sess, rawFrame); fErr != nil {
			sess.closeWith(websocket.ClosePolicyViolation, "Invalid or unauthorized control frame")
			return
		}
	}
}

func (g *Gateway) handleControlFrame(sess *wsSession, rawFrame []byte) error {
	g.mu.Lock()
	isCurrent := g.isCurrentControlSessionLocked(sess)
	g.mu.Unlock()
	if !isCurrent {
		return nil
	}

	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	if _, err := g.Control.RequireEnabled(ctx, sess.deviceID); err != nil {
		return err
	}
	resolvedID, ok, err := simp.ResolveDeviceByApiKey(ctx, g.cfg.Stores.Devices, sess.apiKey)
	if err != nil || !ok || resolvedID != sess.deviceID {
		return simp.Forbidden("Key revoked")
	}
	if !utf8.Valid(rawFrame) {
		return simp.BadRequest("Invalid UTF-8")
	}
	if simp.HasLoneJSONSurrogate(rawFrame) {
		return simp.BadRequest("Invalid UTF-16 surrogate")
	}

	frame, err := decodeJSONObjectBytes(rawFrame)
	if err != nil {
		return err
	}
	sess.lastSeen.Store(time.Now().UnixMilli())

	kind, _ := frame["kind"].(string)
	switch kind {
	case "hello", "heartbeat":
		var capsPtr *[]simp.Scope
		if rawCaps, hasCaps := frame["capabilities"]; hasCaps {
			parsedCaps, cErr := simp.ParseScopesAny(rawCaps)
			if cErr != nil {
				return cErr
			}
			capsPtr = &parsedCaps
		}
		health := map[string]any{}
		if rawHealth, hasHealth := frame["health"]; hasHealth && rawHealth != nil {
			hMap, ok := rawHealth.(map[string]any)
			if !ok {
				return simp.BadRequest("Expected object")
			}
			health = hMap
		}
		if err := g.Control.Presence(ctx, sess.deviceID, capsPtr, health); err != nil {
			return err
		}
		caps, err := g.Control.Capabilities(ctx, sess.deviceID)
		if err != nil {
			return err
		}
		g.mu.Lock()
		stillCurrent := g.isCurrentControlSessionLocked(sess)
		g.mu.Unlock()
		if !stillCurrent {
			return nil
		}
		if err := sess.sendPriorityJSON(map[string]any{
			"kind":         "ready",
			"grants":       caps.Grants,
			"capabilities": caps.Capabilities,
			"health":       caps.Health,
			"lastSeenAt":   caps.LastSeenAt,
		}); err != nil {
			return err
		}
		sess.ready.Store(true)
		g.deliverPendingToSocket(ctx, sess.deviceID)
		if kind == "hello" {
			g.triggerAsyncReconcile(sess.deviceID)
		}
		return nil

	case "result":
		resultMap := make(map[string]any, len(frame))
		for k, v := range frame {
			if k != "kind" {
				resultMap[k] = v
			}
		}
		resultBytes, err := marshalNoEscapeHTML(resultMap)
		if err != nil {
			return err
		}
		var resIn simp.ResultInput
		if err := json.Unmarshal(resultBytes, &resIn); err != nil {
			return err
		}
		if _, err := g.Control.Complete(ctx, sess.deviceID, resIn); err != nil {
			var httpErr *simp.HttpError
			if !errors.As(err, &httpErr) || httpErr.Status != http.StatusNotFound {
				return err
			}
		}
		g.mu.Lock()
		stillCurrent := g.isCurrentControlSessionLocked(sess)
		g.mu.Unlock()
		if !stillCurrent {
			return nil
		}
		return sess.sendPriorityJSON(map[string]any{
			"kind":      "result.ack",
			"commandId": resIn.CommandID,
		})

	case "event":
		evMap := make(map[string]any, len(frame))
		for k, v := range frame {
			if k != "kind" {
				evMap[k] = v
			}
		}
		evBytes, err := marshalNoEscapeHTML(evMap)
		if err != nil {
			return err
		}
		var evIn simp.EventInput
		if err := json.Unmarshal(evBytes, &evIn); err != nil {
			return err
		}
		if _, err := g.Control.Event(ctx, sess.deviceID, evIn); err != nil {
			return err
		}

		var closeCallID string
		g.mu.Lock()
		stillCurrent := g.isCurrentControlSessionLocked(sess)
		if stillCurrent && evIn.Type == "voice.call" {
			callID, _ := evIn.Data["callId"].(string)
			state, _ := evIn.Data["state"].(string)
			mode, _ := evIn.Data["mode"].(string)
			if state == "active" {
				g.activeCalls[sess.deviceID] = activeCall{callID: callID, mode: mode}
			} else if state == "ended" || state == "failed" {
				if cur, ok := g.activeCalls[sess.deviceID]; ok && cur.callID == callID {
					delete(g.activeCalls, sess.deviceID)
				}
				closeCallID = callID
			}
		}
		g.mu.Unlock()
		if !stillCurrent {
			return nil
		}

		if err := sess.sendPriorityJSON(map[string]any{
			"kind": "event.ack",
			"id":   frame["id"],
		}); err != nil {
			return err
		}
		if closeCallID != "" {
			g.closeAudio(sess.deviceID, closeCallID, websocket.CloseNormalClosure, "Call ended")
		}
		return nil

	default:
		return simp.BadRequest("Unknown control frame")
	}
}

func (g *Gateway) runAudioSocket(conn *websocket.Conn, deviceID, callID, role string, wsEpoch uint64) {
	// 64000B outbound buffer; excess frames drop cleanly without blocking.
	sess := newWSSession(conn, deviceID, "", role, "audio", callID, "", wsEpoch)
	pairKey := deviceID + ":" + callID

	g.mu.Lock()
	if g.stopped {
		g.mu.Unlock()
		sess.closeWith(websocket.CloseGoingAway, "Server stopping")
		return
	}
	if g.wsAuthEpoch[deviceID] != wsEpoch {
		g.mu.Unlock()
		sess.closeWith(websocket.ClosePolicyViolation, "Authorization changed; reconnect")
		return
	}
	ctrlSess := g.sockets[deviceID]
	act, hasAct := g.activeCalls[deviceID]
	if !g.isLiveControl(ctrlSess) || !hasAct || act.callID != callID || act.mode != "raw" {
		g.mu.Unlock()
		sess.closeWith(websocket.ClosePolicyViolation, "Raw call is not active on the current connection")
		return
	}
	pair := g.audio[pairKey]
	if pair == nil {
		pair = &audioPair{}
		g.audio[pairKey] = pair
	}
	if (role == "device" && pair.device != nil) || (role == "consumer" && pair.consumer != nil) {
		g.mu.Unlock()
		sess.closeWith(websocket.ClosePolicyViolation, "Audio peer already attached")
		return
	}
	if role == "device" {
		pair.device = sess
	} else {
		pair.consumer = sess
	}
	g.mu.Unlock()

	defer func() {
		var other *wsSession
		g.mu.Lock()
		cur := g.audio[pairKey]
		if cur != nil && ((role == "device" && cur.device == sess) || (role == "consumer" && cur.consumer == sess)) {
			delete(g.audio, pairKey)
			if role == "device" {
				other = cur.consumer
			} else {
				other = cur.device
			}
		}
		g.mu.Unlock()
		if other != nil {
			other.closeWith(websocket.CloseNormalClosure, "Audio peer disconnected")
		}
		sess.closeWith(0, "")
	}()

	for {
		mt, data, tooBig, err := readBoundedWSFrame(conn, MaxWSPayloadBytes)
		if err != nil {
			return
		}
		if tooBig || mt != websocket.BinaryMessage || len(data) != AudioFrameBytes {
			sess.closeWith(websocket.ClosePolicyViolation, "Expected 320-byte PCM frame")
			return
		}
		g.mu.Lock()
		cur := g.audio[pairKey]
		var target *wsSession
		if cur != nil {
			if role == "device" {
				target = cur.consumer
			} else {
				target = cur.device
			}
		}
		if target != nil {
			// Drop frames above 64 KiB without closing the audio call.
			_ = target.enqueue(websocket.BinaryMessage, data, MaxAudioBufferedBytes)
		}
		g.mu.Unlock()
	}
}

func (g *Gateway) runScreenSocket(conn *websocket.Conn, deviceID, sessionID, role string, wsEpoch uint64) {
	sess := newWSSession(conn, deviceID, "", role, "screen", "", sessionID, wsEpoch)
	pairKey := deviceID + ":" + sessionID

	var disableViolation bool
	var backpressureViolation bool
	var violationDevice *wsSession
	var violationConsumer *wsSession

	g.mu.Lock()
	if g.stopped {
		g.mu.Unlock()
		sess.closeWith(websocket.CloseGoingAway, "Server stopping")
		return
	}
	if g.wsAuthEpoch[deviceID] != wsEpoch {
		g.mu.Unlock()
		sess.closeWith(websocket.ClosePolicyViolation, "Authorization changed; reconnect")
		return
	}
	pair := g.screens[pairKey]
	if pair != nil && ((role == "device" && pair.device != nil) || (role == "consumer" && pair.consumer != nil)) {
		g.mu.Unlock()
		sess.closeWith(websocket.ClosePolicyViolation, "Screen peer already attached")
		return
	}
	if pair == nil && g.countDeviceScreensLocked(deviceID) >= g.maxScreenSessions {
		g.mu.Unlock()
		sess.closeWith(websocket.ClosePolicyViolation, "Too many active screen sessions")
		return
	}
	if pair == nil {
		pair = &screenPair{
			deviceID:       deviceID,
			sessionID:      sessionID,
			controlAllowed: g.getScreenControlAllowedLocked(deviceID, sessionID),
		}
		g.screens[pairKey] = pair
	}
	if role == "device" {
		pair.device = sess
	} else {
		pair.consumer = sess
	}

	var other *wsSession
	if role == "device" {
		other = pair.consumer
	} else {
		other = pair.device
	}

	if other == nil {
		targetPair := pair
		pair.rendezvousTimer = time.AfterFunc(g.screenRendezvousTimeout, func() {
			var toClose *wsSession
			g.mu.Lock()
			if cur := g.screens[pairKey]; cur == targetPair && (cur.device == nil || cur.consumer == nil) {
				delete(g.screens, pairKey)
				cur.rendezvousTimer = nil
				cur.pendingForConsumer = nil
				cur.pendingForDevice = nil
				cur.pendingBytes = 0
				if cur.device != nil {
					toClose = cur.device
				} else {
					toClose = cur.consumer
				}
			}
			g.mu.Unlock()
			if toClose != nil {
				toClose.closeWith(websocket.ClosePolicyViolation, "Screen peer rendezvous timed out")
			}
		})
	} else {
		if pair.rendezvousTimer != nil {
			pair.rendezvousTimer.Stop()
			pair.rendezvousTimer = nil
		}
		if !g.getScreenControlAllowedLocked(deviceID, sessionID) {
			pair.controlAllowed = false
		}
		if !pair.controlAllowed && len(pair.pendingForDevice) > 0 {
			disableViolation = true
			violationDevice = pair.device
			violationConsumer = pair.consumer
			delete(g.screens, pairKey)
			pair.pendingForConsumer = nil
			pair.pendingForDevice = nil
			pair.pendingBytes = 0
		} else {
			var flushQueue [][]byte
			if role == "consumer" {
				flushQueue = pair.pendingForConsumer
				pair.pendingForConsumer = nil
			} else {
				flushQueue = pair.pendingForDevice
				pair.pendingForDevice = nil
			}
			for _, frame := range flushQueue {
				pair.pendingBytes -= int64(len(frame))
			}
			// Enqueue buffered rendezvous frames BEFORE releasing g.mu so Peer 1's live read loop
			// cannot overtake them and corrupt the length-delimited scrcpy byte stream.
			for _, frame := range flushQueue {
				if err := sess.enqueue(websocket.BinaryMessage, frame, MaxScreenBufferedBytes); err != nil {
					backpressureViolation = true
					violationDevice = pair.device
					violationConsumer = pair.consumer
					delete(g.screens, pairKey)
					pair.pendingForConsumer = nil
					pair.pendingForDevice = nil
					pair.pendingBytes = 0
					break
				}
			}
		}
	}
	g.mu.Unlock()

	if disableViolation {
		if violationConsumer != nil {
			violationConsumer.closeWith(websocket.ClosePolicyViolation, "Screen control is disabled for this session")
		}
		if violationDevice != nil {
			violationDevice.closeWith(websocket.CloseNormalClosure, "Screen peer disconnected")
		}
		return
	}
	if backpressureViolation {
		if violationDevice != nil {
			violationDevice.closeWith(websocket.ClosePolicyViolation, "Screen backpressure limit exceeded")
		}
		if violationConsumer != nil {
			violationConsumer.closeWith(websocket.ClosePolicyViolation, "Screen backpressure limit exceeded")
		}
		return
	}

	defer func() {
		var peerToClose *wsSession
		g.mu.Lock()
		cur := g.screens[pairKey]
		if cur != nil && ((role == "device" && cur.device == sess) || (role == "consumer" && cur.consumer == sess)) {
			delete(g.screens, pairKey)
			if cur.rendezvousTimer != nil {
				cur.rendezvousTimer.Stop()
				cur.rendezvousTimer = nil
			}
			cur.pendingForConsumer = nil
			cur.pendingForDevice = nil
			cur.pendingBytes = 0
			if role == "device" {
				peerToClose = cur.consumer
			} else {
				peerToClose = cur.device
			}
		}
		g.mu.Unlock()
		if peerToClose != nil {
			peerToClose.closeWith(websocket.CloseNormalClosure, "Screen peer disconnected")
		}
		sess.closeWith(0, "")
	}()

	for {
		mt, data, tooBig, err := readBoundedWSFrame(conn, MaxScreenWSPayloadBytes)
		if err != nil {
			return
		}
		if tooBig {
			g.closeScreen(deviceID, sessionID, websocket.CloseMessageTooBig, "Screen frame too large", role)
			return
		}
		if mt != websocket.BinaryMessage {
			g.closeScreen(deviceID, sessionID, websocket.ClosePolicyViolation, "Expected binary screen frame", role)
			return
		}
		if len(data) < 2 {
			g.closeScreen(deviceID, sessionID, websocket.ClosePolicyViolation, "Invalid screen frame", role)
			return
		}
		tag := data[0]
		if tag != ScreenFrameTagVideo && tag != ScreenFrameTagControl {
			g.closeScreen(deviceID, sessionID, websocket.ClosePolicyViolation, "Unknown screen frame tag", role)
			return
		}
		if tag == ScreenFrameTagVideo && role != "device" {
			g.closeScreen(deviceID, sessionID, websocket.ClosePolicyViolation, "Consumer cannot send video frames", role)
			return
		}

		g.mu.Lock()
		cur := g.screens[pairKey]
		if cur == nil || ((role == "device" && cur.device != sess) || (role == "consumer" && cur.consumer != sess)) {
			g.mu.Unlock()
			return
		}
		if tag == ScreenFrameTagControl && role == "consumer" && !cur.controlAllowed {
			g.mu.Unlock()
			g.closeScreen(deviceID, sessionID, websocket.ClosePolicyViolation, "Screen control is disabled for this session", role)
			return
		}
		var target *wsSession
		if role == "device" {
			target = cur.consumer
		} else {
			target = cur.device
		}
		if target == nil {
			if cur.pendingBytes+int64(len(data)) > MaxScreenBufferedBytes {
				g.mu.Unlock()
				g.closeScreen(deviceID, sessionID, websocket.ClosePolicyViolation, "Screen backpressure limit exceeded", "")
				return
			}
			cp := slices.Clone(data)
			if role == "device" {
				cur.pendingForConsumer = append(cur.pendingForConsumer, cp)
			} else {
				cur.pendingForDevice = append(cur.pendingForDevice, cp)
			}
			cur.pendingBytes += int64(len(cp))
			g.mu.Unlock()
			continue
		}
		// Enqueue under g.mu (s.qMu is a non-blocking leaf lock) to preserve strict FIFO order
		// across the pre-rendezvous pending queue -> live enqueue transition.
		enqErr := target.enqueue(websocket.BinaryMessage, data, MaxScreenBufferedBytes)
		g.mu.Unlock()

		if enqErr != nil {
			if errors.Is(enqErr, errBackpressureExceeded) {
				g.closeScreen(deviceID, sessionID, websocket.ClosePolicyViolation, "Screen backpressure limit exceeded", "")
			} else {
				g.closeScreen(deviceID, sessionID, websocket.CloseNormalClosure, "Screen peer disconnected", "")
			}
			return
		}
	}
}

// ── Ephemeral Paired Binary HTTP Stream Pipe (/devices/{id}/streams/{streamId}) ──

func (g *Gateway) monotonicBurnNowLocked(nowMs int64) int64 {
	if nowMs > g.lastBurnNow {
		g.lastBurnNow = nowMs
	}
	return g.lastBurnNow
}

func (g *Gateway) sweepDeviceBurnedStreamsLocked(devID string, nowMs int64) {
	devBurned := g.burnedStreams[devID]
	if devBurned == nil {
		return
	}
	cutoff := g.monotonicBurnNowLocked(nowMs)
	order := g.burnedStreamOrder[devID]
	idx := 0
	for idx < len(order) {
		sid := order[idx]
		exp, ok := devBurned[sid]
		if !ok {
			idx++
			continue
		}
		if exp > cutoff {
			break
		}
		delete(devBurned, sid)
		idx++
	}
	if len(devBurned) == 0 {
		delete(g.burnedStreams, devID)
		delete(g.burnedStreamOrder, devID)
	} else {
		g.burnedStreamOrder[devID] = order[idx:]
	}
}

func (g *Gateway) sweepBurnedStreamsLocked(nowMs int64) {
	cutoff := g.monotonicBurnNowLocked(nowMs)
	for devID := range g.burnedStreams {
		g.sweepDeviceBurnedStreamsLocked(devID, cutoff)
	}
}

func (g *Gateway) isStreamBurnedLocked(devID, streamID string, nowMs int64) bool {
	g.sweepDeviceBurnedStreamsLocked(devID, nowMs)
	devBurned := g.burnedStreams[devID]
	if devBurned == nil {
		return false
	}
	_, exists := devBurned[streamID]
	return exists
}

func (g *Gateway) burnStreamLocked(devID, streamID string, nowMs int64) {
	ts := g.monotonicBurnNowLocked(nowMs)
	g.sweepDeviceBurnedStreamsLocked(devID, ts)
	devBurned := g.burnedStreams[devID]
	if devBurned == nil {
		devBurned = make(map[string]int64)
		g.burnedStreams[devID] = devBurned
	}
	if _, existed := devBurned[streamID]; existed {
		g.burnedStreamOrder[devID] = slices.DeleteFunc(g.burnedStreamOrder[devID], func(s string) bool { return s == streamID })
	}
	devBurned[streamID] = ts + streamBurnTTL.Milliseconds()
	g.burnedStreamOrder[devID] = append(g.burnedStreamOrder[devID], streamID)
	for len(devBurned) > maxBurnedStreamsPerDevice && len(g.burnedStreamOrder[devID]) > 0 {
		oldest := g.burnedStreamOrder[devID][0]
		g.burnedStreamOrder[devID] = g.burnedStreamOrder[devID][1:]
		delete(devBurned, oldest)
	}
}

func (g *Gateway) bumpDataAuthEpochLocked(devID string) {
	next := g.dataAuthEpoch[devID] + 1
	g.dataAuthEpoch[devID] = next
	g.dataAuthEpochOrder = slices.DeleteFunc(g.dataAuthEpochOrder, func(s string) bool { return s == devID })
	g.dataAuthEpochOrder = append(g.dataAuthEpochOrder, devID)
	for len(g.dataAuthEpoch) > maxDataAuthEpochs && len(g.dataAuthEpochOrder) > 0 {
		oldest := g.dataAuthEpochOrder[0]
		g.dataAuthEpochOrder = g.dataAuthEpochOrder[1:]
		delete(g.dataAuthEpoch, oldest)
	}
}

func (g *Gateway) bumpWSAuthEpochLocked(devID string) {
	next := g.wsAuthEpoch[devID] + 1
	g.wsAuthEpoch[devID] = next
	g.wsAuthEpochOrder = slices.DeleteFunc(g.wsAuthEpochOrder, func(s string) bool { return s == devID })
	g.wsAuthEpochOrder = append(g.wsAuthEpochOrder, devID)
	for len(g.wsAuthEpoch) > maxDataAuthEpochs && len(g.wsAuthEpochOrder) > 0 {
		oldest := g.wsAuthEpochOrder[0]
		g.wsAuthEpochOrder = g.wsAuthEpochOrder[1:]
		delete(g.wsAuthEpoch, oldest)
	}
}

func (g *Gateway) countDeviceStreamsLocked(devID string) int {
	n := 0
	for _, slot := range g.streams {
		if slot.deviceID == devID && !slot.settled {
			n++
		}
	}
	return n
}

func (g *Gateway) cleanupStreamSlot(pairKey string, slot *streamSlot) {
	g.mu.Lock()
	if slot.activePeers > 0 {
		slot.activePeers--
	}
	if slot.activePeers == 0 {
		slot.settled = true
		if g.streams[pairKey] == slot {
			delete(g.streams, pairKey)
		}
	}
	g.mu.Unlock()
}

func streamCloseHeaders(r *http.Request) map[string]string {
	if r != nil && r.ProtoMajor >= 2 {
		return nil
	}
	return map[string]string{"Connection": "close"}
}

func (g *Gateway) handleStream(w http.ResponseWriter, r *http.Request, rawDeviceID, streamID string) {
	closeHdr := streamCloseHeaders(r)
	ctx := r.Context()

	g.mu.Lock()
	stopped := g.stopped
	g.mu.Unlock()
	if stopped {
		writeError(w, simp.NewHttpError(http.StatusServiceUnavailable, "Server stopping"), closeHdr)
		return
	}
	if !simp.IsUUID(rawDeviceID) {
		writeError(w, simp.BadRequest("Invalid device id"), closeHdr)
		return
	}
	deviceID := simp.CanonicalID(rawDeviceID)
	if r.Method != http.MethodGet && r.Method != http.MethodPut {
		allowHdr := map[string]string{"Allow": "GET, PUT"}
		if r.ProtoMajor < 2 {
			allowHdr["Connection"] = "close"
		}
		writeError(w, simp.NewHttpError(http.StatusMethodNotAllowed, "Method not allowed"), allowHdr)
		return
	}
	if !simp.DataStreamIDRe.MatchString(streamID) {
		writeError(w, simp.BadRequest("Invalid stream id"), closeHdr)
		return
	}

	g.mu.Lock()
	authEpoch := g.dataAuthEpoch[deviceID]
	g.mu.Unlock()

	identity, err := simp.RequireDeviceAccess(ctx, g.cfg.Stores.Devices, r.Header, deviceID, g.cfg.ServerSecret)
	if err != nil {
		writeError(w, err, closeHdr)
		return
	}
	role := "device"
	if identity.Kind == simp.AuthServer {
		role = "consumer"
	}

	if _, err := g.Control.RequireEnabled(ctx, deviceID); err != nil {
		writeError(w, err, closeHdr)
		return
	}
	caps, err := g.Control.Capabilities(ctx, deviceID)
	if err != nil {
		writeError(w, err, closeHdr)
		return
	}

	g.mu.Lock()
	epochChanged := g.dataAuthEpoch[deviceID] != authEpoch
	if epochChanged {
		authEpoch = g.dataAuthEpoch[deviceID]
	}
	g.mu.Unlock()
	if epochChanged {
		if _, err := g.Control.RequireEnabled(ctx, deviceID); err != nil {
			writeError(w, err, closeHdr)
			return
		}
		caps, err = g.Control.Capabilities(ctx, deviceID)
		if err != nil {
			writeError(w, err, closeHdr)
			return
		}
	}
	if !slices.Contains(caps.Grants, simp.ScopeData) {
		writeError(w, simp.Forbidden("Device has no data grant"), closeHdr)
		return
	}

	var expectedBytes *int64
	if r.Method == http.MethodPut {
		if rawCT := strings.TrimSpace(r.Header.Get("Content-Type")); rawCT != "" {
			lowerCT := strings.ToLower(rawCT)
			if lowerCT != "application/octet-stream" && !strings.HasPrefix(lowerCT, "application/octet-stream;") && !strings.HasPrefix(lowerCT, "application/octet-stream ") {
				writeError(w, simp.BadRequest("Expected Content-Type: application/octet-stream"), closeHdr)
				return
			}
		}
		if rawCL := r.Header.Get("Content-Length"); rawCL != "" {
			trimmed := strings.TrimSpace(rawCL)
			if !digitsOnlyRe.MatchString(trimmed) {
				writeError(w, simp.BadRequest("Invalid Content-Length"), closeHdr)
				return
			}
			parsed, pErr := strconv.ParseInt(trimmed, 10, 64)
			if pErr != nil || parsed > g.maxStreamBytes {
				writeError(w, simp.PayloadTooLarge(g.streamLimitMsg), closeHdr)
				return
			}
			expectedBytes = &parsed
		}
	}

	if ctx.Err() != nil {
		writeError(w, simp.NewHttpError(http.StatusRequestTimeout, "Stream request aborted"), closeHdr)
		return
	}

	nowMs := time.Now().UnixMilli()
	pairKey := deviceID + ":" + streamID

	g.mu.Lock()
	if g.stopped {
		g.mu.Unlock()
		writeError(w, simp.NewHttpError(http.StatusServiceUnavailable, "Server stopping"), closeHdr)
		return
	}
	if g.dataAuthEpoch[deviceID] != authEpoch {
		g.mu.Unlock()
		writeError(w, simp.Forbidden("Device has no data grant"), closeHdr)
		return
	}
	if g.isStreamBurnedLocked(deviceID, streamID, nowMs) {
		g.mu.Unlock()
		writeError(w, simp.Conflict("Stream id already used"), closeHdr)
		return
	}

	slot := g.streams[pairKey]
	isFirstPeer := false
	if slot != nil {
		if slot.paired || slot.settled {
			g.mu.Unlock()
			writeError(w, simp.Conflict("Stream already paired"), closeHdr)
			return
		}
		if (r.Method == http.MethodPut && slot.hasWriter) || (r.Method == http.MethodGet && slot.hasReader) {
			g.mu.Unlock()
			writeError(w, simp.Conflict("Stream method already attached"), closeHdr)
			return
		}
		waitingRole := slot.readerRole
		if slot.hasWriter {
			waitingRole = slot.writerRole
		}
		if waitingRole == role {
			g.mu.Unlock()
			writeError(w, simp.Conflict("Stream peers must be one device and one consumer"), closeHdr)
			return
		}
		if r.Method == http.MethodPut {
			slot.hasWriter = true
			slot.writerRole = role
			slot.expectedBytes = expectedBytes
		} else {
			slot.hasReader = true
			slot.readerRole = role
		}
		slot.pipeReader, slot.pipeWriter = io.Pipe()
		slot.activePeers++
		slot.paired = true
		g.burnStreamLocked(deviceID, streamID, nowMs)
		close(slot.pairedCh)
	} else {
		if g.countDeviceStreamsLocked(deviceID) >= g.maxStreams {
			g.mu.Unlock()
			writeError(w, simp.TooManyRequests("Too many concurrent streams for device"), closeHdr)
			return
		}
		slot = &streamSlot{
			deviceID:        deviceID,
			streamID:        streamID,
			activePeers:     1,
			pairedCh:        make(chan struct{}),
			abortCh:         make(chan struct{}),
			readerDoneCh:    make(chan error, 1),
			readerAbortedCh: make(chan struct{}),
		}
		if r.Method == http.MethodPut {
			slot.hasWriter = true
			slot.writerRole = role
			slot.expectedBytes = expectedBytes
		} else {
			slot.hasReader = true
			slot.readerRole = role
		}
		g.streams[pairKey] = slot
		isFirstPeer = true
	}
	g.mu.Unlock()

	if isFirstPeer {
		timer := time.NewTimer(g.streamRendezvousTimeout)
		select {
		case <-slot.pairedCh:
			timer.Stop()
		case <-slot.abortCh:
			timer.Stop()
			g.cleanupStreamSlot(pairKey, slot)
			writeError(w, simp.NewHttpError(slot.abortStatus, slot.abortReason), closeHdr)
			return
		case <-timer.C:
			g.mu.Lock()
			if !slot.paired {
				slot.activePeers = 0
				slot.settled = true
				if g.streams[pairKey] == slot {
					delete(g.streams, pairKey)
				}
				g.mu.Unlock()
				writeError(w, simp.NewHttpError(http.StatusRequestTimeout, "Stream peer rendezvous timed out"), closeHdr)
				return
			}
			g.mu.Unlock()
		case <-ctx.Done():
			timer.Stop()
			g.mu.Lock()
			if !slot.paired {
				slot.activePeers = 0
				slot.settled = true
				if g.streams[pairKey] == slot {
					delete(g.streams, pairKey)
				}
				g.mu.Unlock()
				writeError(w, simp.NewHttpError(http.StatusRequestTimeout, "Stream request aborted"), closeHdr)
				return
			}
			g.mu.Unlock()
		}
	}

	if r.Method == http.MethodGet {
		g.serveStreamGET(w, r, pairKey, slot)
		return
	}
	g.serveStreamPUT(w, r, pairKey, slot)
}

var (
	errStreamReaderDisconnected = errors.New("Stream reader disconnected")
	errStreamWriterDisconnected = errors.New("Stream writer disconnected")
)

func (g *Gateway) serveStreamGET(w http.ResponseWriter, r *http.Request, pairKey string, slot *streamSlot) {
	defer g.cleanupStreamSlot(pairKey, slot)

	rc := http.NewResponseController(w)
	flusher, _ := w.(http.Flusher)
	var writeDeadlineMu sync.Mutex
	writeInterrupted := false

	interruptRespWrite := func() {
		writeDeadlineMu.Lock()
		writeInterrupted = true
		_ = rc.SetWriteDeadline(time.Now())
		writeDeadlineMu.Unlock()
	}
	_ = writeInterrupted

	flushResp := func() error {
		fErr := rc.Flush()
		if errors.Is(fErr, http.ErrNotSupported) {
			if flusher != nil {
				flusher.Flush()
			}
			return nil
		}
		return fErr
	}

	// Unblock pipeReader.Read AND any stalled w.Write / flushResp() immediately if the GET client
	// disconnects, data authorization is revoked, or the gateway stops.
	stopWatch := make(chan struct{})
	watchDone := make(chan struct{})
	go func() {
		defer close(watchDone)
		select {
		case <-r.Context().Done():
			interruptRespWrite()
			_ = slot.pipeReader.CloseWithError(errStreamReaderDisconnected)
		case <-slot.abortCh:
			interruptRespWrite()
			_ = slot.pipeReader.CloseWithError(simp.NewHttpError(slot.abortStatus, slot.abortReason))
		case <-stopWatch:
		}
	}()
	defer func() {
		close(stopWatch)
		<-watchDone
	}()

	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	if r.ProtoMajor < 2 {
		w.Header().Set("Connection", "close")
	}
	if slot.expectedBytes != nil {
		w.Header().Set("Content-Length", strconv.FormatInt(*slot.expectedBytes, 10))
	}
	w.WriteHeader(http.StatusOK)
	if fErr := flushResp(); fErr != nil {
		_ = slot.pipeReader.CloseWithError(errStreamReaderDisconnected)
		slot.finishReader(errStreamReaderDisconnected)
		panic(http.ErrAbortHandler)
	}

	buf := make([]byte, 32*1024)
	var bytesDelivered int64
	for {
		n, readErr := slot.pipeReader.Read(buf)
		if n > 0 {
			written, wErr := w.Write(buf[:n])
			fErr := flushResp()
			if wErr != nil || fErr != nil {
				_ = slot.pipeReader.CloseWithError(errStreamReaderDisconnected)
				slot.finishReader(errStreamReaderDisconnected)
				panic(http.ErrAbortHandler)
			}
			bytesDelivered += int64(written)
		}
		if readErr != nil {
			select {
			case <-slot.abortCh:
				slot.finishReader(readErr)
				panic(http.ErrAbortHandler)
			default:
			}
			if errors.Is(readErr, io.EOF) {
				if r.Context().Err() != nil {
					slot.finishReader(errStreamReaderDisconnected)
					panic(http.ErrAbortHandler)
				}
				if fErr := flushResp(); fErr != nil {
					slot.finishReader(errStreamReaderDisconnected)
					panic(http.ErrAbortHandler)
				}
				slot.finishReader(nil)
				return
			}
			if slot.expectedBytes != nil && bytesDelivered == *slot.expectedBytes &&
				(errors.Is(readErr, io.ErrClosedPipe) || errors.Is(readErr, errStreamReaderDisconnected)) {
				if fErr := flushResp(); fErr != nil {
					slot.finishReader(errStreamReaderDisconnected)
					panic(http.ErrAbortHandler)
				}
				slot.finishReader(nil)
				return
			}
			slot.finishReader(readErr)
			// Abort the chunked HTTP response abruptly (without writing 0\r\n\r\n)
			// so GET clients detect stream truncation via unexpected EOF.
			panic(http.ErrAbortHandler)
		}
	}
}

func (g *Gateway) serveStreamPUT(w http.ResponseWriter, r *http.Request, pairKey string, slot *streamSlot) {
	defer g.cleanupStreamSlot(pairKey, slot)
	closeHdr := streamCloseHeaders(r)
	rc := http.NewResponseController(w)
	var readDeadlineMu sync.Mutex
	readInterrupted := false

	interruptBodyRead := func() {
		// Expire the underlying net.Conn/stream read deadline FIRST so any blocked (*http.body).Read
		// unblocks and releases (*http.body).mu immediately without waiting for timeout.
		// For synthetic ResponseWriters without SetReadDeadline (e.g. httptest.ResponseRecorder),
		// fall back to closing r.Body directly.
		readDeadlineMu.Lock()
		readInterrupted = true
		err := rc.SetReadDeadline(time.Now())
		readDeadlineMu.Unlock()
		if errors.Is(err, http.ErrNotSupported) && r.Body != nil {
			_ = r.Body.Close()
		}
	}

	setBoundedReadDeadline := func(deadline time.Time) (bool, error) {
		readDeadlineMu.Lock()
		defer readDeadlineMu.Unlock()
		if readInterrupted {
			return false, nil
		}
		select {
		case <-slot.abortCh:
			readInterrupted = true
			_ = rc.SetReadDeadline(time.Now())
			return false, nil
		case <-slot.readerAbortedCh:
			readInterrupted = true
			_ = rc.SetReadDeadline(time.Now())
			return false, nil
		case <-r.Context().Done():
			readInterrupted = true
			_ = rc.SetReadDeadline(time.Now())
			return false, nil
		default:
		}
		return true, rc.SetReadDeadline(deadline)
	}

	stopWatch := make(chan struct{})
	watchDone := make(chan struct{})
	go func() {
		defer close(watchDone)
		select {
		case <-slot.abortCh:
			interruptBodyRead()
			_ = slot.pipeWriter.CloseWithError(simp.NewHttpError(slot.abortStatus, slot.abortReason))
		case <-slot.readerAbortedCh:
			interruptBodyRead()
		case <-r.Context().Done():
			interruptBodyRead()
		case <-stopWatch:
		}
	}()
	// Wait for the watcher goroutine to finish before ServeHTTP returns so rc.SetReadDeadline
	// never races with net/http (or http2) tearing down ResponseWriter state.
	defer func() {
		close(stopWatch)
		<-watchDone
	}()

	failWriter := func(status int, msg string) {
		_ = slot.pipeWriter.CloseWithError(simp.NewHttpError(status, msg))
		writeError(w, simp.NewHttpError(status, msg), closeHdr)
	}

	writePipe := func(chunk []byte) (int, error) {
		return slot.pipeWriter.Write(chunk)
	}

	var bytesTransferred int64
	if r.Body != nil {
		buf := make([]byte, 32*1024)
		for {
			select {
			case <-slot.abortCh:
				writeError(w, simp.NewHttpError(slot.abortStatus, slot.abortReason), closeHdr)
				return
			default:
			}
			select {
			case <-slot.readerAbortedCh:
				writeError(w, simp.NewHttpError(http.StatusBadGateway, errStreamReaderDisconnected.Error()), closeHdr)
				return
			default:
			}

			if slot.expectedBytes != nil && bytesTransferred == *slot.expectedBytes {
				// All declared bytes were transferred; bound the final PUT EOF drain synchronously
				// on this handler goroutine so a writer that stalls after byte N without closing
				// its stream fails cleanly with 502 (or 403 immediately on grant revocation).
				okToWait, dlErr := setBoundedReadDeadline(time.Now().Add(g.streamRendezvousTimeout))
				if !okToWait {
					select {
					case <-slot.abortCh:
						writeError(w, simp.NewHttpError(slot.abortStatus, slot.abortReason), closeHdr)
						return
					default:
					}
					select {
					case <-slot.readerAbortedCh:
						writeError(w, simp.NewHttpError(http.StatusBadGateway, errStreamReaderDisconnected.Error()), closeHdr)
						return
					default:
					}
					failWriter(http.StatusBadGateway, errStreamWriterDisconnected.Error())
					return
				}
				var fallbackTimer *time.Timer
				if errors.Is(dlErr, http.ErrNotSupported) {
					fallbackTimer = time.AfterFunc(g.streamRendezvousTimeout, func() {
						_ = r.Body.Close()
					})
				}
				var extra [1]byte
				en, eErr := r.Body.Read(extra[:])
				if fallbackTimer != nil {
					fallbackTimer.Stop()
				}
				select {
				case <-slot.abortCh:
					writeError(w, simp.NewHttpError(slot.abortStatus, slot.abortReason), closeHdr)
					return
				default:
				}
				select {
				case <-slot.readerAbortedCh:
					writeError(w, simp.NewHttpError(http.StatusBadGateway, errStreamReaderDisconnected.Error()), closeHdr)
					return
				default:
				}
				if en > 0 {
					if bytesTransferred+int64(en) > g.maxStreamBytes {
						failWriter(http.StatusRequestEntityTooLarge, g.streamLimitMsg)
						return
					}
					failWriter(http.StatusBadRequest, "Stream exceeded declared Content-Length")
					return
				}
				if errors.Is(eErr, io.EOF) {
					if r.Context().Err() != nil {
						failWriter(http.StatusBadGateway, "Stream writer disconnected")
						return
					}
					break
				}
				failWriter(http.StatusBadGateway, errStreamWriterDisconnected.Error())
				return
			}

			n, readErr := r.Body.Read(buf)
			if n > 0 {
				nextBytes := bytesTransferred + int64(n)
				if nextBytes > g.maxStreamBytes {
					failWriter(http.StatusRequestEntityTooLarge, g.streamLimitMsg)
					return
				}
				if slot.expectedBytes != nil && nextBytes > *slot.expectedBytes {
					failWriter(http.StatusBadRequest, "Stream exceeded declared Content-Length")
					return
				}
				if _, wErr := writePipe(buf[:n]); wErr != nil {
					select {
					case <-slot.abortCh:
						writeError(w, simp.NewHttpError(slot.abortStatus, slot.abortReason), closeHdr)
					default:
						writeError(w, simp.NewHttpError(http.StatusBadGateway, "Stream reader disconnected"), closeHdr)
					}
					return
				}
				bytesTransferred = nextBytes
			}
			if readErr != nil {
				select {
				case <-slot.abortCh:
					writeError(w, simp.NewHttpError(slot.abortStatus, slot.abortReason), closeHdr)
					return
				default:
				}
				select {
				case <-slot.readerAbortedCh:
					writeError(w, simp.NewHttpError(http.StatusBadGateway, errStreamReaderDisconnected.Error()), closeHdr)
					return
				default:
				}
				if errors.Is(readErr, io.EOF) {
					if r.Context().Err() != nil {
						failWriter(http.StatusBadGateway, "Stream writer disconnected")
						return
					}
					break
				}
				// Truncated fixed-length body (io.ErrUnexpectedEOF) or dropped chunked upload.
				if errors.Is(readErr, io.ErrUnexpectedEOF) && slot.expectedBytes != nil && bytesTransferred != *slot.expectedBytes {
					failWriter(http.StatusBadRequest, fmt.Sprintf("Stream truncated (%d of %d bytes)", bytesTransferred, *slot.expectedBytes))
					return
				}
				failWriter(http.StatusBadGateway, errStreamWriterDisconnected.Error())
				return
			}
		}
	}

	if slot.expectedBytes != nil && bytesTransferred != *slot.expectedBytes {
		failWriter(http.StatusBadRequest, fmt.Sprintf("Stream truncated (%d of %d bytes)", bytesTransferred, *slot.expectedBytes))
		return
	}

	_ = slot.pipeWriter.Close()

	// Do NOT return 200 until the GET reader has consumed every chunk through clean EOF.
	select {
	case readerErr := <-slot.readerDoneCh:
		select {
		case <-slot.abortCh:
			writeError(w, simp.NewHttpError(slot.abortStatus, slot.abortReason), closeHdr)
			return
		default:
		}
		if readerErr != nil {
			writeError(w, simp.NewHttpError(http.StatusBadGateway, "Stream reader disconnected"), closeHdr)
			return
		}
	case <-slot.abortCh:
		writeError(w, simp.NewHttpError(slot.abortStatus, slot.abortReason), closeHdr)
		return
	case <-r.Context().Done():
		writeError(w, simp.NewHttpError(http.StatusBadGateway, "Stream writer disconnected"), closeHdr)
		return
	}

	if r.ProtoMajor < 2 {
		w.Header().Set("Connection", "close")
	}
	writeJSONData(w, http.StatusOK, map[string]any{
		"streamId": slot.streamID,
		"bytes":    bytesTransferred,
	})
}
