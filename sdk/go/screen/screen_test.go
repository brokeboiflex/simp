package screen_test

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
	"unicode/utf8"

	"github.com/brokeboiflex/simp/sdk/go/screen"
	"github.com/gorilla/websocket"
)

func TestControlSerializerExactScrcpyV3_3_3Bytes(t *testing.T) {
	var s screen.ControlSerializer

	if got := hex.EncodeToString(s.InjectKeycode(screen.KeyActionDown, screen.KeyCodeBack, 0, 0)); got != "0000000000040000000000000000" {
		t.Fatalf("InjectKeycode hex = %s", got)
	}

	txt, err := s.InjectText("abc")
	if err != nil {
		t.Fatalf("InjectText: %v", err)
	}
	if got := hex.EncodeToString(txt); got != "0100000003616263" {
		t.Fatalf("InjectText hex = %s", got)
	}
	if _, err := s.InjectText(string(bytes.Repeat([]byte("a"), 301))); err == nil {
		t.Fatal("expected >300B InjectText error")
	}

	touch1, err := s.InjectTouch(screen.TouchEvent{
		Action:       screen.MotionActionDown,
		PointerID:    screen.PointerIDFinger,
		PointerX:     100,
		PointerY:     200,
		VideoWidth:   1080,
		VideoHeight:  1920,
		Pressure:     1.0,
		ActionButton: screen.MotionButtonPrimary,
		Buttons:      screen.MotionButtonPrimary,
	})
	if err != nil {
		t.Fatalf("InjectTouch(1.0): %v", err)
	}
	if got := hex.EncodeToString(touch1); got != "0200fffffffffffffffe00000064000000c804380780ffff0000000100000001" {
		t.Fatalf("InjectTouch(1.0) hex = %s", got)
	}

	touchHalf, _ := s.InjectTouch(screen.TouchEvent{
		Action:       screen.MotionActionDown,
		PointerID:    screen.PointerIDFinger,
		PointerX:     100,
		PointerY:     200,
		VideoWidth:   1080,
		VideoHeight:  1920,
		Pressure:     0.5,
		ActionButton: screen.MotionButtonPrimary,
		Buttons:      screen.MotionButtonPrimary,
	})
	if got := hex.EncodeToString(touchHalf); got != "0200fffffffffffffffe00000064000000c80438078080000000000100000001" {
		t.Fatalf("InjectTouch(0.5) hex = %s", got)
	}

	scrollHalf, err := s.InjectScroll(screen.ScrollEvent{
		PointerX:    100,
		PointerY:    200,
		VideoWidth:  1080,
		VideoHeight: 1920,
		ScrollX:     0.5,
		ScrollY:     -0.5,
		Buttons:     0,
	})
	if err != nil {
		t.Fatalf("InjectScroll: %v", err)
	}
	if got := hex.EncodeToString(scrollHalf); got != "0300000064000000c8043807800400fc0000000000" {
		t.Fatalf("InjectScroll(0.5,-0.5) hex = %s", got)
	}

	scrollMax, _ := s.InjectScroll(screen.ScrollEvent{
		PointerX:    0,
		PointerY:    0,
		VideoWidth:  100,
		VideoHeight: 100,
		ScrollX:     16,
		ScrollY:     -16,
		Buttons:     0,
	})
	if got := hex.EncodeToString(scrollMax); got != "030000000000000000006400647fff800000000000" {
		t.Fatalf("InjectScroll(16,-16) hex = %s", got)
	}

	if got := hex.EncodeToString(s.BackOrScreenOn(screen.KeyActionDown)); got != "0400" {
		t.Fatalf("BackOrScreenOn hex = %s", got)
	}
	if got := hex.EncodeToString(s.SetDisplayPower(screen.DisplayPowerNormal)); got != "0a02" {
		t.Fatalf("SetDisplayPower(Normal) hex = %s", got)
	}
	if got := hex.EncodeToString(s.SetDisplayPower(screen.DisplayPowerOff)); got != "0a00" {
		t.Fatalf("SetDisplayPower(Off) hex = %s", got)
	}
	if got := hex.EncodeToString(s.RotateDevice()); got != "0b" {
		t.Fatalf("RotateDevice hex = %s", got)
	}
	if got := hex.EncodeToString(s.ResetVideo()); got != "11" {
		t.Fatalf("ResetVideo hex = %s", got)
	}

	clip, err := s.SetClipboard(42, true, "hi")
	if err != nil {
		t.Fatalf("SetClipboard: %v", err)
	}
	if len(clip) != 16 || clip[0] != screen.ControlTypeSetClipboard || binary.BigEndian.Uint64(clip[1:9]) != 42 || clip[9] != 1 || binary.BigEndian.Uint32(clip[10:14]) != 2 || string(clip[14:]) != "hi" {
		t.Fatalf("unexpected SetClipboard bytes: %x", clip)
	}
}

func TestIncrementalVideoDemuxerAndDeviceMessageDecoder(t *testing.T) {
	hdr, err := screen.EncodeVideoHeader(screen.VideoMetadata{
		DeviceName: "Pixel 8 Pro",
		Codec:      "h265",
		Width:      576,
		Height:     1280,
	})
	if err != nil {
		t.Fatalf("EncodeVideoHeader: %v", err)
	}
	pktCfg := screen.EncodeVideoPacket(screen.VideoPacket{
		Config: true,
		Data:   []byte{0x00, 0x00, 0x00, 0x01, 0x40},
	})
	pktIDR := screen.EncodeVideoPacket(screen.VideoPacket{
		Keyframe: true,
		PtsUs:    123456,
		Data:     []byte{0x00, 0x00, 0x00, 0x01, 0x26, 0xaa, 0xbb},
	})
	stream := append(append(hdr, pktCfg...), pktIDR...)

	var demux screen.VideoDemuxer
	var gotMeta *screen.VideoMetadata
	var gotPkts []screen.VideoPacket
	// Feed 1 byte at a time to exercise every boundary condition.
	for i := 0; i < len(stream); i++ {
		if err := demux.Push(stream[i:i+1], func(m screen.VideoMetadata) {
			gotMeta = &m
		}, func(p screen.VideoPacket) {
			gotPkts = append(gotPkts, p)
		}); err != nil {
			t.Fatalf("demux byte %d: %v", i, err)
		}
	}
	if gotMeta == nil || gotMeta.DeviceName != "Pixel 8 Pro" || gotMeta.Codec != "h265" || gotMeta.Width != 576 || gotMeta.Height != 1280 {
		t.Fatalf("unexpected demuxed VideoMetadata: %+v", gotMeta)
	}
	if len(gotPkts) != 2 || !gotPkts[0].Config || !gotPkts[1].Keyframe || gotPkts[1].PtsUs != 123456 {
		t.Fatalf("unexpected demuxed packets: %+v", gotPkts)
	}

	// DeviceMessageDecoder across all 3 device message types fed 2 bytes at a time.
	var devStream bytes.Buffer
	// 1. TYPE_CLIPBOARD ("hello")
	devStream.WriteByte(screen.DeviceMsgTypeClipboard)
	_ = binary.Write(&devStream, binary.BigEndian, uint32(5))
	devStream.WriteString("hello")
	// 2. TYPE_ACK_CLIPBOARD (seq = 99)
	devStream.WriteByte(screen.DeviceMsgTypeAckClipboard)
	_ = binary.Write(&devStream, binary.BigEndian, uint64(99))
	// 3. TYPE_UHID_OUTPUT (id = 7, data = {0xde, 0xad})
	devStream.WriteByte(screen.DeviceMsgTypeUHIDOutput)
	_ = binary.Write(&devStream, binary.BigEndian, uint16(7))
	_ = binary.Write(&devStream, binary.BigEndian, uint16(2))
	devStream.Write([]byte{0xde, 0xad})

	rawDev := devStream.Bytes()
	var dec screen.DeviceMessageDecoder
	var msgs []screen.DeviceMessage
	for i := 0; i < len(rawDev); i += 2 {
		end := min(i+2, len(rawDev))
		if err := dec.Push(rawDev[i:end], func(m screen.DeviceMessage) {
			msgs = append(msgs, m)
		}); err != nil {
			t.Fatalf("DeviceMessageDecoder.Push: %v", err)
		}
	}
	if len(msgs) != 3 || msgs[0].Text != "hello" || msgs[1].Sequence != 99 || msgs[2].UHIDID != 7 || !bytes.Equal(msgs[2].Data, []byte{0xde, 0xad}) {
		t.Fatalf("unexpected decoded device messages: %+v", msgs)
	}
}

type pipeTransport struct {
	inCh   chan []byte
	outCh  chan []byte
	closed chan struct{}
	once   sync.Once
}

func newPipeTransport() *pipeTransport {
	return &pipeTransport{
		inCh:   make(chan []byte, 32),
		outCh:  make(chan []byte, 32),
		closed: make(chan struct{}),
	}
}

func (p *pipeTransport) ReadBinary() ([]byte, error) {
	select {
	case b, ok := <-p.inCh:
		if !ok {
			return nil, io.EOF
		}
		return b, nil
	case <-p.closed:
		return nil, io.EOF
	}
}

func (p *pipeTransport) WriteBinary(frame []byte) error {
	select {
	case p.outCh <- frame:
		return nil
	case <-p.closed:
		return io.ErrClosedPipe
	}
}

func (p *pipeTransport) CloseWithCode(_ int, _ string) error {
	p.once.Do(func() { close(p.closed) })
	return nil
}

func TestScreenClientSetClipboardAckAndTap(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	pt := newPipeTransport()
	clipCh := make(chan string, 1)
	sc := screen.NewClient(pt, screen.ClientOptions{
		OnClipboard: func(text string) {
			select {
			case clipCh <- text:
			default:
			}
		},
	})
	defer sc.Close(1000, "done")

	hdr, _ := screen.EncodeVideoHeader(screen.VideoMetadata{
		DeviceName: "TestPhone",
		Codec:      "h264",
		Width:      720,
		Height:     1280,
	})
	vFrame, _ := screen.EncodeVideoFrame(hdr)
	pt.inCh <- vFrame

	meta, _, err := sc.WaitVideo(ctx)
	if err != nil || meta.Width != 720 || meta.Height != 1280 {
		t.Fatalf("WaitVideo: meta=%+v err=%v", meta, err)
	}

	// Respond to SetClipboard(seq=77) with TYPE_ACK_CLIPBOARD(77) from simulated device.
	go func() {
		frame := <-pt.outCh
		if frame[0] != screen.FrameTagControl || frame[1] != screen.ControlTypeSetClipboard {
			return
		}
		seq := binary.BigEndian.Uint64(frame[2:10])
		var ack [9]byte
		ack[0] = screen.DeviceMsgTypeAckClipboard
		binary.BigEndian.PutUint64(ack[1:9], seq)
		ackFrame, _ := screen.EncodeControlFrame(ack[:])
		pt.inCh <- ackFrame

		// Also push a TYPE_CLIPBOARD update.
		var clipBuf bytes.Buffer
		clipBuf.WriteByte(screen.DeviceMsgTypeClipboard)
		_ = binary.Write(&clipBuf, binary.BigEndian, uint32(6))
		clipBuf.WriteString("copied")
		clipFrame, _ := screen.EncodeControlFrame(clipBuf.Bytes())
		pt.inCh <- clipFrame
	}()

	if err := sc.SetClipboard(ctx, "hello device", true, 77); err != nil {
		t.Fatalf("SetClipboard with ack failed: %v", err)
	}
	select {
	case gotClip := <-clipCh:
		if gotClip != "copied" {
			t.Fatalf("expected OnClipboard='copied', got %q", gotClip)
		}
	case <-ctx.Done():
		t.Fatal("timed out waiting for OnClipboard")
	}
}

func TestScreenClientCloseBeforeHeaderUnblocksWaitVideo(t *testing.T) {
	pt := newPipeTransport()
	sc := screen.NewClient(pt, screen.ClientOptions{})

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	waitErrCh := make(chan error, 1)
	go func() {
		_, _, err := sc.WaitVideo(ctx)
		waitErrCh <- err
	}()

	// Also verify a pending clipboard ack waiter is unblocked when Close() runs.
	clipErrCh := make(chan error, 1)
	go func() {
		clipErrCh <- sc.SetClipboard(ctx, "pending", true, 1234)
	}()

	time.Sleep(20 * time.Millisecond)
	if err := sc.Close(1000, "closed-before-header"); err != nil {
		t.Fatalf("Close: %v", err)
	}

	select {
	case err := <-waitErrCh:
		if err == nil {
			t.Fatal("expected WaitVideo to return error when closed before 76-byte video header")
		}
	case <-time.After(1 * time.Second):
		t.Fatal("WaitVideo hung after ScreenClient.Close() before video header arrived")
	}

	select {
	case err := <-clipErrCh:
		if err == nil {
			t.Fatal("expected pending SetClipboard ack waiter to fail on Close()")
		}
	case <-time.After(1 * time.Second):
		t.Fatal("pending SetClipboard ack waiter hung after Close()")
	}
}

func TestScreenClientConcurrentCloseDuringActiveStreaming(t *testing.T) {
	hdr, err := screen.EncodeVideoHeader(screen.VideoMetadata{
		DeviceName: "RacePhone",
		Codec:      "h264",
		Width:      720,
		Height:     1280,
	})
	if err != nil {
		t.Fatalf("EncodeVideoHeader: %v", err)
	}
	hdrFrame, _ := screen.EncodeVideoFrame(hdr)
	pktFrame, _ := screen.EncodeVideoFrame(screen.EncodeVideoPacket(screen.VideoPacket{
		Keyframe: true,
		PtsUs:    1000,
		Data:     []byte{0x00, 0x00, 0x00, 0x01, 0x65, 0x88},
	}))

	for iter := 0; iter < 40; iter++ {
		pt := newPipeTransport()
		// PacketBufferSize=1 maximizes backpressure on c.packets while Close() races with readLoop().
		sc := screen.NewClient(pt, screen.ClientOptions{PacketBufferSize: 1})

		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		pt.inCh <- hdrFrame
		_, pkts, wErr := sc.WaitVideo(ctx)
		if wErr != nil {
			cancel()
			t.Fatalf("iter %d WaitVideo: %v", iter, wErr)
		}

		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			for i := 0; i < 200; i++ {
				select {
				case pt.inCh <- pktFrame:
				case <-pt.closed:
					return
				}
			}
		}()
		go func() {
			defer wg.Done()
			// Read only a couple packets so readLoop contends on sending to c.packets.
			for i := 0; i < 2; i++ {
				if _, ok := <-pkts; !ok {
					return
				}
			}
		}()

		time.Sleep(time.Duration(iter%4) * time.Millisecond)
		if cErr := sc.Close(1000, "race-stop"); cErr != nil {
			cancel()
			t.Fatalf("iter %d Close: %v", iter, cErr)
		}
		// Drain until closed; c.packets MUST be closed cleanly by readLoop without panic.
		for range pkts {
		}
		wg.Wait()
		cancel()
	}
}

func TestScreenClientCallbackReentrancyVsExternalCallerWait(t *testing.T) {
	// 1. External caller invoking Close() while readLoop is inside OnClipboard MUST wait
	//    until the callback and readLoop finish (<-sc.Done() already closed upon return).
	pt1 := newPipeTransport()
	enteredCb := make(chan struct{})
	var cbFinished atomic.Bool

	sc1 := screen.NewClient(pt1, screen.ClientOptions{
		OnClipboard: func(_ string) {
			close(enteredCb)
			time.Sleep(80 * time.Millisecond)
			cbFinished.Store(true)
		},
	})

	var clipBuf bytes.Buffer
	clipBuf.WriteByte(screen.DeviceMsgTypeClipboard)
	_ = binary.Write(&clipBuf, binary.BigEndian, uint32(2))
	clipBuf.WriteString("hi")
	clipFrame, _ := screen.EncodeControlFrame(clipBuf.Bytes())
	pt1.inCh <- clipFrame

	<-enteredCb
	if err := sc1.Close(1000, "external-caller"); err != nil {
		t.Fatalf("external Close: %v", err)
	}
	if !cbFinished.Load() {
		t.Fatal("external Close() returned before readLoop's active OnClipboard callback finished!")
	}
	select {
	case <-sc1.Done():
	default:
		t.Fatal("external Close() returned before sc1.Done() was closed!")
	}

	// 2. Re-entrant Close() invoked directly from OnClipboard on readLoop's goroutine
	//    MUST NOT deadlock waiting on its own doneCh.
	pt2 := newPipeTransport()
	reentrantReturned := make(chan error, 1)
	var sc2 *screen.ScreenClient
	sc2 = screen.NewClient(pt2, screen.ClientOptions{
		OnClipboard: func(_ string) {
			reentrantReturned <- sc2.Close(1000, "reentrant-caller")
		},
	})
	pt2.inCh <- clipFrame

	select {
	case err := <-reentrantReturned:
		if err != nil {
			t.Fatalf("re-entrant Close returned error: %v", err)
		}
	case <-time.After(1 * time.Second):
		t.Fatal("re-entrant Close() inside OnClipboard deadlocked!")
	}
	select {
	case <-sc2.Done():
	case <-time.After(1 * time.Second):
		t.Fatal("sc2.Done() did not close after re-entrant Close()")
	}
}

func TestGorillaTransportCloseWithCodeConcurrentWrite(t *testing.T) {
	upgrader := websocket.Upgrader{CheckOrigin: func(*http.Request) bool { return true }}
	srvDone := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer close(srvDone)
		conn, err := upgrader.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		defer conn.Close()
		for {
			if _, _, err := conn.ReadMessage(); err != nil {
				return
			}
		}
	}))
	defer srv.Close()

	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http")
	conn, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatalf("Dial: %v", err)
	}
	tr := screen.NewWebSocketTransport(conn)

	// Concurrently write binary frames while closing; CloseWithCode must not deadlock or stall.
	writeDone := make(chan struct{})
	go func() {
		defer close(writeDone)
		payload := make([]byte, 4096)
		for i := 0; i < 100; i++ {
			if err := tr.WriteBinary(payload); err != nil {
				return
			}
		}
	}()

	start := time.Now()
	if err := tr.CloseWithCode(websocket.CloseNormalClosure, "shutdown"); err != nil {
		// Closing an already-closing connection is fine; ignore benign net errors.
		_ = err
	}
	if elapsed := time.Since(start); elapsed > 500*time.Millisecond {
		t.Fatalf("CloseWithCode took %v (expected < 500ms without blocking on writeMu)", elapsed)
	}
	select {
	case <-writeDone:
	case <-time.After(2 * time.Second):
		t.Fatal("WriteBinary goroutine did not exit after CloseWithCode")
	}
	select {
	case <-srvDone:
	case <-time.After(2 * time.Second):
		t.Fatal("server handler did not exit after CloseWithCode")
	}
}

func drainOutFrames(ch chan []byte) [][]byte {
	var out [][]byte
	for {
		select {
		case f := <-ch:
			out = append(out, f)
		default:
			return out
		}
	}
}

func TestScreenClientTapAndSwipeCancellationSendsTouchUp(t *testing.T) {
	// 1. Tap cancelled during holdDuration sends ActionDown then best-effort ActionUp.
	{
		pt := newPipeTransport()
		cli := screen.NewClient(pt, screen.ClientOptions{})
		defer cli.Close(websocket.CloseNormalClosure, "")

		ctx, cancel := context.WithCancel(context.Background())
		go func() {
			time.Sleep(25 * time.Millisecond)
			cancel()
		}()

		err := cli.Tap(ctx, 120, 240, 1080, 1920, 2*time.Second)
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("Tap cancel: expected context.Canceled, got %v", err)
		}
		writes := drainOutFrames(pt.outCh)
		if len(writes) != 2 {
			t.Fatalf("Tap cancel: expected 2 frames (DOWN + UP), got %d", len(writes))
		}
		if writes[0][0] != screen.FrameTagControl || writes[0][1] != screen.ControlTypeInjectTouch || writes[0][2] != screen.MotionActionDown {
			t.Fatalf("Tap cancel: frame 0 expected touch DOWN, got %x", writes[0][:4])
		}
		if writes[1][0] != screen.FrameTagControl || writes[1][1] != screen.ControlTypeInjectTouch || writes[1][2] != screen.MotionActionUp {
			t.Fatalf("Tap cancel: frame 1 expected touch UP, got %x", writes[1][:4])
		}
	}

	// 2. Swipe cancelled mid-gesture sends ActionDown, optional MOVEs, and final ActionUp at last coordinates.
	{
		pt := newPipeTransport()
		cli := screen.NewClient(pt, screen.ClientOptions{})
		defer cli.Close(websocket.CloseNormalClosure, "")

		ctx, cancel := context.WithCancel(context.Background())
		go func() {
			time.Sleep(60 * time.Millisecond)
			cancel()
		}()

		err := cli.Swipe(ctx, 100, 200, 900, 1600, 1080, 1920, 20, 1*time.Second)
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("Swipe cancel: expected context.Canceled, got %v", err)
		}
		writes := drainOutFrames(pt.outCh)
		if len(writes) < 2 {
			t.Fatalf("Swipe cancel: expected at least 2 frames (DOWN + ... + UP), got %d", len(writes))
		}
		first := writes[0]
		last := writes[len(writes)-1]
		if first[0] != screen.FrameTagControl || first[1] != screen.ControlTypeInjectTouch || first[2] != screen.MotionActionDown {
			t.Fatalf("Swipe cancel: first frame expected touch DOWN, got %x", first[:4])
		}
		if last[0] != screen.FrameTagControl || last[1] != screen.ControlTypeInjectTouch || last[2] != screen.MotionActionUp {
			t.Fatalf("Swipe cancel: last frame expected touch UP, got %x", last[:4])
		}
		// Final UP coordinates must match the previous DOWN/MOVE frame's coordinates.
		prev := writes[len(writes)-2]
		if !bytes.Equal(prev[11:19], last[11:19]) {
			t.Fatalf("Swipe cancel: UP coords (%x) did not match last touch coords (%x)", last[11:19], prev[11:19])
		}
	}
}

func TestScreenClientUnreadVideoOver300PacketsDoesNotBlockClipboardAckAndProtocol1008(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	// 1. > 300 unread video packets MUST NOT block readLoop (default buffer 256 evicts oldest),
	//    allowing SetClipboard with sequence ACK to succeed immediately!
	pt := newPipeTransport()
	sc := screen.NewClient(pt, screen.ClientOptions{}) // default PacketBufferSize = 256
	defer sc.Close(websocket.CloseNormalClosure, "done")

	hdr, err := screen.EncodeVideoHeader(screen.VideoMetadata{
		DeviceName: "UnreadBufferPhone",
		Codec:      "h264",
		Width:      1080,
		Height:     2400,
	})
	if err != nil {
		t.Fatalf("EncodeVideoHeader: %v", err)
	}
	hdrFrame, _ := screen.EncodeVideoFrame(hdr)
	pt.inCh <- hdrFrame

	_, pkts, err := sc.WaitVideo(ctx)
	if err != nil {
		t.Fatalf("WaitVideo: %v", err)
	}

	// Push 360 video frames WITHOUT reading a single packet from pkts!
	const totalPushed = 360
	for i := 1; i <= totalPushed; i++ {
		vf, _ := screen.EncodeVideoFrame(screen.EncodeVideoPacket(screen.VideoPacket{
			Keyframe: i%30 == 0,
			PtsUs:    uint64(i * 1000),
			Data:     []byte{0x00, 0x00, 0x00, 0x01, byte(i)},
		}))
		pt.inCh <- vf
	}

	// Simulated device replies with 0x02 TYPE_ACK_CLIPBOARD(seq=4242).
	go func() {
		frame := <-pt.outCh
		if frame[0] != screen.FrameTagControl || frame[1] != screen.ControlTypeSetClipboard {
			return
		}
		seq := binary.BigEndian.Uint64(frame[2:10])
		var ack [9]byte
		ack[0] = screen.DeviceMsgTypeAckClipboard
		binary.BigEndian.PutUint64(ack[1:9], seq)
		ackFrame, _ := screen.EncodeControlFrame(ack[:])
		pt.inCh <- ackFrame
	}()

	if err := sc.SetClipboard(ctx, "ack-after-360-unread", true, 4242); err != nil {
		t.Fatalf("SetClipboard ACK blocked or failed after %d unread video packets: %v", totalPushed, err)
	}

	// Verify newest packets were retained via ring eviction (PtsUs ends at 360000).
	var lastPts uint64
	drained := 0
	for len(pkts) > 0 {
		p := <-pkts
		lastPts = p.PtsUs
		drained++
	}
	if drained != 256 || lastPts != uint64(totalPushed*1000) {
		t.Fatalf("expected 256 newest buffered packets ending at PtsUs=%d, got drained=%d lastPts=%d",
			totalPushed*1000, drained, lastPts)
	}

	// 2. ParseVideoHeader UTF-8 sanitization & EncodeVideoHeader rune-boundary truncation (<= 63B).
	multiByteName := strings.Repeat("📱", 20) // 20 * 4 = 80 UTF-8 bytes (15 runes = 60 bytes <= 63)
	encHdr, err := screen.EncodeVideoHeader(screen.VideoMetadata{
		DeviceName: multiByteName,
		Codec:      "h264",
		Width:      720,
		Height:     1280,
	})
	if err != nil {
		t.Fatalf("EncodeVideoHeader multi-byte: %v", err)
	}
	if encHdr[63] != 0 {
		t.Fatalf("expected byte 63 to remain NUL terminator, got 0x%02x", encHdr[63])
	}
	parsedMeta, err := screen.ParseVideoHeader(encHdr)
	if err != nil {
		t.Fatalf("ParseVideoHeader: %v", err)
	}
	if !utf8.ValidString(parsedMeta.DeviceName) || parsedMeta.DeviceName != strings.Repeat("📱", 15) {
		t.Fatalf("unexpected rune-truncated DeviceName: %q (valid=%v)", parsedMeta.DeviceName, utf8.ValidString(parsedMeta.DeviceName))
	}

	rawBadUTF8 := slicesCloneBytes(encHdr)
	copy(rawBadUTF8[:6], []byte{'P', 'h', 0xff, 0xfe, 'X', 0x00})
	sanitizedMeta, err := screen.ParseVideoHeader(rawBadUTF8)
	if err != nil || !utf8.ValidString(sanitizedMeta.DeviceName) {
		t.Fatalf("expected ParseVideoHeader to sanitize invalid UTF-8, got %q err=%v", sanitizedMeta.DeviceName, err)
	}

	// 3. Protocol violations close ScreenClient with 1008 (non-binary frame, <2B frame, unknown tag).
	for _, tc := range []struct {
		name     string
		sendFunc func(conn *websocket.Conn) error
	}{
		{
			name: "text_frame",
			sendFunc: func(conn *websocket.Conn) error {
				return conn.WriteMessage(websocket.TextMessage, []byte("not-binary"))
			},
		},
		{
			name: "one_byte_frame",
			sendFunc: func(conn *websocket.Conn) error {
				return conn.WriteMessage(websocket.BinaryMessage, []byte{0x01})
			},
		},
		{
			name: "unknown_tag",
			sendFunc: func(conn *websocket.Conn) error {
				return conn.WriteMessage(websocket.BinaryMessage, []byte{0x7f, 0x00})
			},
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			upgrader := websocket.Upgrader{CheckOrigin: func(*http.Request) bool { return true }}
			peerCloseCh := make(chan int, 1)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				conn, uErr := upgrader.Upgrade(w, r, nil)
				if uErr != nil {
					return
				}
				defer conn.Close()
				_ = tc.sendFunc(conn)
				_, _, rErr := conn.ReadMessage()
				var ce *websocket.CloseError
				if errors.As(rErr, &ce) {
					peerCloseCh <- ce.Code
				}
			}))
			defer srv.Close()

			wsURL := "ws" + strings.TrimPrefix(srv.URL, "http")
			cli, dErr := screen.Dial(ctx, wsURL, nil, screen.ClientOptions{})
			if dErr != nil {
				t.Fatalf("Dial: %v", dErr)
			}
			select {
			case <-cli.Done():
			case <-time.After(2 * time.Second):
				t.Fatalf("%s: ScreenClient did not close", tc.name)
			}
			if info := cli.CloseInfo(); info.Code != websocket.ClosePolicyViolation {
				t.Fatalf("%s: expected CloseInfo.Code=1008, got %+v", tc.name, info)
			}
			select {
			case code := <-peerCloseCh:
				if code != websocket.ClosePolicyViolation {
					t.Fatalf("%s: expected server peer to observe 1008 close, got %d", tc.name, code)
				}
			case <-time.After(2 * time.Second):
				t.Fatalf("%s: server peer did not observe 1008 close frame", tc.name)
			}
		})
	}
}

func slicesCloneBytes(b []byte) []byte {
	out := make([]byte, len(b))
	copy(out, b)
	return out
}
