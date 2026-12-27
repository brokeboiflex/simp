package screen

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"runtime"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"

	"github.com/gorilla/websocket"
)

// SIMP binary WebSocket frame tags on /devices/{id}/screen/{sessionId}.
const (
	FrameTagVideo   byte = 0x01
	FrameTagControl byte = 0x02
)

// scrcpy-server-v3.3.3 video codec 4-byte ASCII/integer IDs.
const (
	VideoCodecIDH264 uint32 = 0x68323634 // "h264"
	VideoCodecIDH265 uint32 = 0x68323635 // "h265"
	VideoCodecIDAV1  uint32 = 0x00617631 // "\x00av1"
)

// VideoHeaderBytes is the fixed 76-byte scrcpy-server-v3.3.3 stream header
// (64-byte NUL-padded device name + 12-byte codec/width/height).
const (
	VideoHeaderBytes       = 76
	VideoPacketHeaderBytes = 12
	MaxVideoPacketBytes    = 16 * 1024 * 1024
)

// scrcpy-server-v3.3.3 device -> consumer message types (carried inside 0x02 frames).
const (
	DeviceMsgTypeClipboard    byte = 0x00
	DeviceMsgTypeAckClipboard byte = 0x01
	DeviceMsgTypeUHIDOutput   byte = 0x02

	ClipboardMaxBytes       = (1 << 18) - 5  // 262139 (DeviceMessageWriter.CLIPBOARD_TEXT_MAX_LENGTH)
	SetClipboardMaxBytes    = (1 << 18) - 14 // 262130 (ControlMessageReader.CLIPBOARD_TEXT_MAX_LENGTH)
	InjectTextMaxBytes      = 300            // ControlMessageReader.INJECT_TEXT_MAX_LENGTH
	UHIDOutputMaxBytes      = 65535
	MaxDeviceMsgBufferBytes = 524288
)

// scrcpy-server-v3.3.3 consumer -> device control message types (carried inside 0x02 frames).
const (
	ControlTypeInjectKeycode            byte = 0
	ControlTypeInjectText               byte = 1
	ControlTypeInjectTouch              byte = 2
	ControlTypeInjectScroll             byte = 3
	ControlTypeBackOrScreenOn           byte = 4
	ControlTypeExpandNotificationPanel  byte = 5
	ControlTypeExpandSettingsPanel      byte = 6
	ControlTypeCollapsePanels           byte = 7
	ControlTypeGetClipboard             byte = 8
	ControlTypeSetClipboard             byte = 9
	ControlTypeSetDisplayPower          byte = 10
	ControlTypeRotateDevice             byte = 11
	ControlTypeUHIDCreate               byte = 12
	ControlTypeUHIDInput                byte = 13
	ControlTypeUHIDDestroy              byte = 14
	ControlTypeOpenHardKeyboardSettings byte = 15
	ControlTypeStartApp                 byte = 16
	ControlTypeResetVideo               byte = 17
)

// Android key/motion/power constants used by scrcpy control messages.
const (
	KeyActionDown uint8 = 0
	KeyActionUp   uint8 = 1

	MotionActionDown          uint8 = 0
	MotionActionUp            uint8 = 1
	MotionActionMove          uint8 = 2
	MotionActionCancel        uint8 = 3
	MotionActionOutside       uint8 = 4
	MotionActionPointerDown   uint8 = 5
	MotionActionPointerUp     uint8 = 6
	MotionActionHoverMove     uint8 = 7
	MotionActionScroll        uint8 = 8
	MotionActionHoverEnter    uint8 = 9
	MotionActionHoverExit     uint8 = 10
	MotionActionButtonPress   uint8 = 11
	MotionActionButtonRelease uint8 = 12

	MotionButtonNone            uint32 = 0
	MotionButtonPrimary         uint32 = 1
	MotionButtonSecondary       uint32 = 2
	MotionButtonTertiary        uint32 = 4
	MotionButtonBack            uint32 = 8
	MotionButtonForward         uint32 = 16
	MotionButtonStylusPrimary   uint32 = 32
	MotionButtonStylusSecondary uint32 = 64

	PointerIDMouse         int64 = -1
	PointerIDFinger        int64 = -2
	PointerIDVirtualMouse  int64 = -3
	PointerIDVirtualFinger int64 = -4

	DisplayPowerOff    uint8 = 0
	DisplayPowerNormal uint8 = 2

	KeyCodeHome      uint32 = 3
	KeyCodeBack      uint32 = 4
	KeyCodePower     uint32 = 26
	KeyCodeEnter     uint32 = 66
	KeyCodeDel       uint32 = 67
	KeyCodeAppSwitch uint32 = 187
)

// EncodeVideoFrame prefixes a non-empty scrcpy video chunk with FrameTagVideo (0x01).
func EncodeVideoFrame(payload []byte) ([]byte, error) {
	if len(payload) == 0 {
		return nil, errors.New("screen video payload must be non-empty")
	}
	out := make([]byte, 1+len(payload))
	out[0] = FrameTagVideo
	copy(out[1:], payload)
	return out, nil
}

// EncodeControlFrame prefixes a non-empty scrcpy control/device-message chunk with FrameTagControl (0x02).
func EncodeControlFrame(payload []byte) ([]byte, error) {
	if len(payload) == 0 {
		return nil, errors.New("screen control payload must be non-empty")
	}
	out := make([]byte, 1+len(payload))
	out[0] = FrameTagControl
	copy(out[1:], payload)
	return out, nil
}

// VideoMetadata describes the 76-byte scrcpy-server-v3.3.3 stream header.
type VideoMetadata struct {
	DeviceName string
	Codec      string // "h264", "h265", or "av1"
	CodecID    uint32
	Width      int
	Height     int
}

// MapCodecID maps a 4-byte scrcpy codec ID to its canonical codec name.
func MapCodecID(codecID uint32) (string, error) {
	switch codecID {
	case VideoCodecIDH264:
		return "h264", nil
	case VideoCodecIDH265:
		return "h265", nil
	case VideoCodecIDAV1:
		return "av1", nil
	default:
		return "", fmt.Errorf("unsupported or failed scrcpy video codec id: 0x%x", codecID)
	}
}

// ParseVideoHeader parses a complete 76-byte scrcpy-server-v3.3.3 video header.
func ParseVideoHeader(header []byte) (VideoMetadata, error) {
	if len(header) < VideoHeaderBytes {
		return VideoMetadata{}, fmt.Errorf("scrcpy video header requires %d bytes, got %d", VideoHeaderBytes, len(header))
	}
	nameField := header[:64]
	if nul := bytes.IndexByte(nameField, 0); nul >= 0 {
		nameField = nameField[:nul]
	}
	codecID := binary.BigEndian.Uint32(header[64:68])
	codec, err := MapCodecID(codecID)
	if err != nil {
		return VideoMetadata{}, err
	}
	width := int(binary.BigEndian.Uint32(header[68:72]))
	height := int(binary.BigEndian.Uint32(header[72:76]))
	if width <= 0 || width > 65535 || height <= 0 || height > 65535 {
		return VideoMetadata{}, fmt.Errorf("invalid scrcpy video dimensions: %dx%d", width, height)
	}
	return VideoMetadata{
		DeviceName: strings.ToValidUTF8(string(nameField), "\uFFFD"),
		Codec:      codec,
		CodecID:    codecID,
		Width:      width,
		Height:     height,
	}, nil
}

// EncodeVideoHeader builds a 76-byte scrcpy-server-v3.3.3 video stream header.
func EncodeVideoHeader(meta VideoMetadata) ([]byte, error) {
	codecID := meta.CodecID
	if codecID == 0 {
		switch meta.Codec {
		case "h264", "":
			codecID = VideoCodecIDH264
		case "h265":
			codecID = VideoCodecIDH265
		case "av1":
			codecID = VideoCodecIDAV1
		default:
			return nil, fmt.Errorf("unknown codec: %s", meta.Codec)
		}
	}
	if meta.Width <= 0 || meta.Width > 65535 || meta.Height <= 0 || meta.Height > 65535 {
		return nil, fmt.Errorf("invalid video dimensions: %dx%d", meta.Width, meta.Height)
	}
	out := make([]byte, VideoHeaderBytes)
	cleanName := strings.ToValidUTF8(meta.DeviceName, "\uFFFD")
	if len(cleanName) > 63 {
		cut := 0
		for cut < len(cleanName) {
			_, size := utf8.DecodeRuneInString(cleanName[cut:])
			if cut+size > 63 {
				break
			}
			cut += size
		}
		cleanName = cleanName[:cut]
	}
	copy(out[:64], cleanName)
	binary.BigEndian.PutUint32(out[64:68], codecID)
	binary.BigEndian.PutUint32(out[68:72], uint32(meta.Width))
	binary.BigEndian.PutUint32(out[72:76], uint32(meta.Height))
	return out, nil
}

// VideoPacket represents one demuxed scrcpy-server-v3.3.3 Annex-B video packet.
type VideoPacket struct {
	Config   bool   // Bit 63: SPS/PPS/VPS codec configuration packet
	Keyframe bool   // Bit 62: IDR keyframe packet
	PtsUs    uint64 // Bits 0..61: presentation timestamp in microseconds (0 when Config)
	Data     []byte // Raw Annex-B NAL unit bytes (12-byte scrcpy frame header stripped)
}

// EncodeVideoPacket builds a 12-byte scrcpy frame header followed by Annex-B data.
func EncodeVideoPacket(pkt VideoPacket) []byte {
	var ptsAndFlags uint64
	if pkt.Config {
		ptsAndFlags |= uint64(1) << 63
	} else {
		ptsAndFlags |= pkt.PtsUs & ((uint64(1) << 62) - 1)
	}
	if pkt.Keyframe {
		ptsAndFlags |= uint64(1) << 62
	}
	out := make([]byte, VideoPacketHeaderBytes+len(pkt.Data))
	binary.BigEndian.PutUint64(out[0:8], ptsAndFlags)
	binary.BigEndian.PutUint32(out[8:12], uint32(len(pkt.Data)))
	copy(out[12:], pkt.Data)
	return out
}

// VideoDemuxer incrementally parses a chunked scrcpy-server-v3.3.3 video stream
// (76-byte header followed by 12-byte-prefixed Annex-B packets).
type VideoDemuxer struct {
	buf       bytes.Buffer
	gotHeader bool
	meta      VideoMetadata
}

func (d *VideoDemuxer) Metadata() (VideoMetadata, bool) {
	return d.meta, d.gotHeader
}

// Push feeds raw video stream bytes (with leading 0x01 WebSocket tag already stripped)
// and invokes onHeader once when the 76-byte header completes and onPacket for each complete frame.
func (d *VideoDemuxer) Push(
	chunk []byte,
	onHeader func(VideoMetadata),
	onPacket func(VideoPacket),
) error {
	if len(chunk) == 0 {
		return nil
	}
	_, _ = d.buf.Write(chunk)

	if !d.gotHeader {
		if d.buf.Len() < VideoHeaderBytes {
			return nil
		}
		var hdr [VideoHeaderBytes]byte
		_, _ = io.ReadFull(&d.buf, hdr[:])
		meta, err := ParseVideoHeader(hdr[:])
		if err != nil {
			d.buf.Reset()
			return err
		}
		d.meta = meta
		d.gotHeader = true
		if onHeader != nil {
			onHeader(meta)
		}
	}

	for d.buf.Len() >= VideoPacketHeaderBytes {
		raw := d.buf.Bytes()
		ptsAndFlags := binary.BigEndian.Uint64(raw[0:8])
		pktSize := binary.BigEndian.Uint32(raw[8:12])
		if pktSize > MaxVideoPacketBytes {
			d.buf.Reset()
			return fmt.Errorf("scrcpy video packet size %d exceeds safety cap", pktSize)
		}
		totalNeeded := VideoPacketHeaderBytes + int(pktSize)
		if d.buf.Len() < totalNeeded {
			break
		}
		_ = d.buf.Next(VideoPacketHeaderBytes)
		data := slices.Clone(d.buf.Next(int(pktSize)))
		isConfig := (ptsAndFlags & (uint64(1) << 63)) != 0
		isKeyframe := (ptsAndFlags & (uint64(1) << 62)) != 0
		ptsUs := uint64(0)
		if !isConfig {
			ptsUs = ptsAndFlags & ((uint64(1) << 62) - 1)
		}
		if onPacket != nil {
			onPacket(VideoPacket{
				Config:   isConfig,
				Keyframe: isKeyframe,
				PtsUs:    ptsUs,
				Data:     data,
			})
		}
	}
	return nil
}

// DeviceMessage represents a parsed scrcpy-server-v3.3.3 0x02 device -> consumer message.
type DeviceMessage struct {
	Type     string // "clipboard", "ack_clipboard", or "uhid_output"
	Text     string
	Sequence uint64
	UHIDID   uint16
	Data     []byte
}

// DeviceMessageDecoder incrementally decodes scrcpy-server-v3.3.3 DeviceMessageWriter streams.
type DeviceMessageDecoder struct {
	buf []byte
}

func (d *DeviceMessageDecoder) Reset() {
	d.buf = nil
}

// Push appends a 0x02 payload chunk (with leading 0x02 tag stripped) and emits complete DeviceMessages.
func (d *DeviceMessageDecoder) Push(chunk []byte, emit func(DeviceMessage)) error {
	if len(chunk) == 0 {
		return nil
	}
	d.buf = append(d.buf, chunk...)

	offset := 0
	for offset < len(d.buf) {
		msgType := d.buf[offset]
		rem := len(d.buf) - offset
		switch msgType {
		case DeviceMsgTypeClipboard:
			if rem < 5 {
				goto done
			}
			length := binary.BigEndian.Uint32(d.buf[offset+1 : offset+5])
			if length > ClipboardMaxBytes {
				d.Reset()
				return fmt.Errorf("invalid scrcpy clipboard message length: %d", length)
			}
			if rem < 5+int(length) {
				goto done
			}
			text := string(d.buf[offset+5 : offset+5+int(length)])
			offset += 5 + int(length)
			if emit != nil {
				emit(DeviceMessage{Type: "clipboard", Text: text})
			}

		case DeviceMsgTypeAckClipboard:
			if rem < 9 {
				goto done
			}
			seq := binary.BigEndian.Uint64(d.buf[offset+1 : offset+9])
			offset += 9
			if emit != nil {
				emit(DeviceMessage{Type: "ack_clipboard", Sequence: seq})
			}

		case DeviceMsgTypeUHIDOutput:
			if rem < 5 {
				goto done
			}
			id := binary.BigEndian.Uint16(d.buf[offset+1 : offset+3])
			length := binary.BigEndian.Uint16(d.buf[offset+3 : offset+5])
			if int(length) > UHIDOutputMaxBytes {
				d.Reset()
				return fmt.Errorf("invalid scrcpy UHID output message length: %d", length)
			}
			if rem < 5+int(length) {
				goto done
			}
			payload := slices.Clone(d.buf[offset+5 : offset+5+int(length)])
			offset += 5 + int(length)
			if emit != nil {
				emit(DeviceMessage{Type: "uhid_output", UHIDID: id, Data: payload})
			}

		default:
			d.Reset()
			return fmt.Errorf("unknown scrcpy device message type: %d", msgType)
		}
	}

done:
	if offset > 0 {
		d.buf = slices.Clone(d.buf[offset:])
	}
	if len(d.buf) > MaxDeviceMsgBufferBytes {
		d.Reset()
		return errors.New("device message buffer exceeded 512 KiB")
	}
	return nil
}

// TouchEvent describes a scrcpy v3.3.3 TYPE_INJECT_TOUCH_EVENT control message.
type TouchEvent struct {
	Action       uint8
	PointerID    int64
	PointerX     int32
	PointerY     int32
	VideoWidth   uint16
	VideoHeight  uint16
	Pressure     float64 // 0.0..1.0 encoded as u16 fixed point (1.0 -> 0xffff)
	ActionButton uint32
	Buttons      uint32
}

// ScrollEvent describes a scrcpy v3.3.3 TYPE_INJECT_SCROLL_EVENT control message.
type ScrollEvent struct {
	PointerX    int32
	PointerY    int32
	VideoWidth  uint16
	VideoHeight uint16
	ScrollX     float64 // -16.0..16.0 encoded as i16 fixed point of scroll/16
	ScrollY     float64 // -16.0..16.0 encoded as i16 fixed point of scroll/16
	Buttons     uint32
}

// ControlSerializer serializes scrcpy-server-v3.3.3 binary control messages (without the leading 0x02 WS tag).
type ControlSerializer struct{}

func encodeU16FixedPoint(val float64) uint16 {
	if math.IsNaN(val) || val <= 0 {
		return 0
	}
	if val >= 1.0 {
		return 0xffff
	}
	scaled := uint32(val * 65536.0)
	if scaled > 0xffff {
		return 0xffff
	}
	return uint16(scaled)
}

func encodeScrollFixedPoint(scroll float64) int16 {
	if math.IsNaN(scroll) || scroll == 0 {
		return 0
	}
	norm := scroll / 16.0
	if norm >= 1.0 {
		return 0x7fff
	}
	if norm <= -1.0 {
		return -0x8000
	}
	scaled := int32(norm * 32768.0)
	if scaled > 0x7fff {
		return 0x7fff
	}
	if scaled < -0x8000 {
		return -0x8000
	}
	return int16(scaled)
}

// InjectKeycode serializes a 14-byte TYPE_INJECT_KEYCODE message.
func (ControlSerializer) InjectKeycode(action uint8, keyCode, repeat, metaState uint32) []byte {
	var out [14]byte
	out[0] = ControlTypeInjectKeycode
	out[1] = action
	binary.BigEndian.PutUint32(out[2:6], keyCode)
	binary.BigEndian.PutUint32(out[6:10], repeat)
	binary.BigEndian.PutUint32(out[10:14], metaState)
	return out[:]
}

// InjectText serializes a TYPE_INJECT_TEXT message (up to 300 UTF-8 bytes).
func (ControlSerializer) InjectText(text string) ([]byte, error) {
	if !utf8.ValidString(text) {
		return nil, errors.New("injectText requires valid UTF-8")
	}
	b := []byte(text)
	if len(b) > InjectTextMaxBytes {
		return nil, fmt.Errorf("injectText exceeds %d UTF-8 bytes", InjectTextMaxBytes)
	}
	out := make([]byte, 5+len(b))
	out[0] = ControlTypeInjectText
	binary.BigEndian.PutUint32(out[1:5], uint32(len(b)))
	copy(out[5:], b)
	return out, nil
}

// InjectTouch serializes a 32-byte TYPE_INJECT_TOUCH_EVENT message.
func (ControlSerializer) InjectTouch(ev TouchEvent) ([]byte, error) {
	if ev.VideoWidth == 0 || ev.VideoHeight == 0 {
		return nil, errors.New("videoWidth and videoHeight must be positive")
	}
	var out [32]byte
	out[0] = ControlTypeInjectTouch
	out[1] = ev.Action
	binary.BigEndian.PutUint64(out[2:10], uint64(ev.PointerID))
	binary.BigEndian.PutUint32(out[10:14], uint32(ev.PointerX))
	binary.BigEndian.PutUint32(out[14:18], uint32(ev.PointerY))
	binary.BigEndian.PutUint16(out[18:20], ev.VideoWidth)
	binary.BigEndian.PutUint16(out[20:22], ev.VideoHeight)
	binary.BigEndian.PutUint16(out[22:24], encodeU16FixedPoint(ev.Pressure))
	binary.BigEndian.PutUint32(out[24:28], ev.ActionButton)
	binary.BigEndian.PutUint32(out[28:32], ev.Buttons)
	return out[:], nil
}

// InjectScroll serializes a 21-byte TYPE_INJECT_SCROLL_EVENT message.
func (ControlSerializer) InjectScroll(ev ScrollEvent) ([]byte, error) {
	if ev.VideoWidth == 0 || ev.VideoHeight == 0 {
		return nil, errors.New("videoWidth and videoHeight must be positive")
	}
	var out [21]byte
	out[0] = ControlTypeInjectScroll
	binary.BigEndian.PutUint32(out[1:5], uint32(ev.PointerX))
	binary.BigEndian.PutUint32(out[5:9], uint32(ev.PointerY))
	binary.BigEndian.PutUint16(out[9:11], ev.VideoWidth)
	binary.BigEndian.PutUint16(out[11:13], ev.VideoHeight)
	binary.BigEndian.PutUint16(out[13:15], uint16(encodeScrollFixedPoint(ev.ScrollX)))
	binary.BigEndian.PutUint16(out[15:17], uint16(encodeScrollFixedPoint(ev.ScrollY)))
	binary.BigEndian.PutUint32(out[17:21], ev.Buttons)
	return out[:], nil
}

// BackOrScreenOn serializes a 2-byte TYPE_BACK_OR_SCREEN_ON message.
func (ControlSerializer) BackOrScreenOn(action uint8) []byte {
	return []byte{ControlTypeBackOrScreenOn, action}
}

// SetDisplayPower serializes a 2-byte TYPE_SET_DISPLAY_POWER message (0 = off, 2 = normal).
func (ControlSerializer) SetDisplayPower(mode uint8) []byte {
	return []byte{ControlTypeSetDisplayPower, mode}
}

// RotateDevice serializes a 1-byte TYPE_ROTATE_DEVICE message.
func (ControlSerializer) RotateDevice() []byte {
	return []byte{ControlTypeRotateDevice}
}

// SetClipboard serializes a TYPE_SET_CLIPBOARD message (14-byte header + UTF-8 content up to 262130 bytes).
func (ControlSerializer) SetClipboard(sequence uint64, paste bool, content string) ([]byte, error) {
	if !utf8.ValidString(content) {
		return nil, errors.New("clipboard content must be valid UTF-8")
	}
	encoded := []byte(content)
	if len(encoded) > SetClipboardMaxBytes {
		return nil, fmt.Errorf("clipboard content exceeds scrcpy maximum of %d UTF-8 bytes", SetClipboardMaxBytes)
	}
	out := make([]byte, 14+len(encoded))
	out[0] = ControlTypeSetClipboard
	binary.BigEndian.PutUint64(out[1:9], sequence)
	if paste {
		out[9] = 1
	}
	binary.BigEndian.PutUint32(out[10:14], uint32(len(encoded)))
	copy(out[14:], encoded)
	return out, nil
}

// ResetVideo serializes a 1-byte TYPE_RESET_VIDEO message.
func (ControlSerializer) ResetVideo() []byte {
	return []byte{ControlTypeResetVideo}
}

// CloseInfo records the WebSocket close code and reason when a ScreenClient disconnects.
type CloseInfo struct {
	Code   int
	Reason string
	Err    error
}

// ClientOptions configures a ScreenClient session.
type ClientOptions struct {
	// Control enables sending 0x02 control messages (defaults to true when nil).
	Control               *bool
	PacketBufferSize      int
	Dialer                *websocket.Dialer
	OnDeviceMessage       func(raw []byte)
	OnParsedDeviceMessage func(msg DeviceMessage)
	OnClipboard           func(text string)
	OnClose               func(info CloseInfo)
	OnError               func(err error)
}

var errNonBinaryScreenFrame = errors.New("expected binary screen frame")

// Transport abstracts a binary frame connection so ScreenClient works with gorilla/websocket
// or in-memory test transports.
type Transport interface {
	ReadBinary() ([]byte, error)
	WriteBinary(frame []byte) error
	CloseWithCode(code int, reason string) error
}

type gorillaTransport struct {
	conn    *websocket.Conn
	writeMu sync.Mutex
}

func NewWebSocketTransport(conn *websocket.Conn) Transport {
	conn.SetReadLimit(2 * 1024 * 1024)
	return &gorillaTransport{conn: conn}
}

func (t *gorillaTransport) ReadBinary() ([]byte, error) {
	mt, data, err := t.conn.ReadMessage()
	if err != nil {
		return nil, err
	}
	if mt != websocket.BinaryMessage {
		return nil, errNonBinaryScreenFrame
	}
	return data, nil
}

func (t *gorillaTransport) WriteBinary(frame []byte) error {
	t.writeMu.Lock()
	defer t.writeMu.Unlock()
	_ = t.conn.SetWriteDeadline(time.Now().Add(15 * time.Second))
	return t.conn.WriteMessage(websocket.BinaryMessage, frame)
}

func (t *gorillaTransport) CloseWithCode(code int, reason string) error {
	if code == 0 {
		code = websocket.CloseNormalClosure
	}
	_ = t.conn.WriteControl(
		websocket.CloseMessage,
		websocket.FormatCloseMessage(code, reason),
		time.Now().Add(150*time.Millisecond),
	)
	return t.conn.Close()
}

// ScreenClient demuxes 0x01 scrcpy video packets, decodes 0x02 device messages,
// and sends 0x02 scrcpy v3.3.3 control messages over /devices/{id}/screen/{sessionId}.
type ScreenClient struct {
	Serializer ControlSerializer

	transport      Transport
	controlEnabled bool
	opts           ClientOptions

	headerReady chan struct{}
	headerMeta  VideoMetadata
	headerErr   error
	packets     chan VideoPacket

	stopCh         chan struct{}
	stopOnce       sync.Once
	doneCh         chan struct{}
	closeMu        sync.Mutex
	requestedClose *CloseInfo
	closeInfo      CloseInfo
	readLoopGID    atomic.Int64

	ackMu      sync.Mutex
	ackWaiters map[uint64]chan struct{}
}

// Dial connects a consumer WebSocket to wsURL with headers and returns an active ScreenClient.
func Dial(ctx context.Context, wsURL string, headers http.Header, opts ClientOptions) (*ScreenClient, error) {
	var dialer websocket.Dialer
	if opts.Dialer != nil {
		dialer = *opts.Dialer
	}
	if dialer.HandshakeTimeout <= 0 {
		dialer.HandshakeTimeout = 15 * time.Second
	}
	conn, resp, err := dialer.DialContext(ctx, wsURL, headers)
	if err != nil {
		if resp != nil {
			defer resp.Body.Close()
			body, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
			return nil, fmt.Errorf("screen websocket upgrade HTTP %d: %s", resp.StatusCode, string(bytes.TrimSpace(body)))
		}
		return nil, err
	}
	return NewClient(NewWebSocketTransport(conn), opts), nil
}

// NewClient attaches a ScreenClient to an already-opened Transport.
func NewClient(transport Transport, opts ClientOptions) *ScreenClient {
	controlEnabled := true
	if opts.Control != nil {
		controlEnabled = *opts.Control
	}
	bufSize := opts.PacketBufferSize
	if bufSize <= 0 {
		bufSize = 256
	}
	c := &ScreenClient{
		transport:      transport,
		controlEnabled: controlEnabled,
		opts:           opts,
		headerReady:    make(chan struct{}),
		packets:        make(chan VideoPacket, bufSize),
		stopCh:         make(chan struct{}),
		doneCh:         make(chan struct{}),
		ackWaiters:     make(map[uint64]chan struct{}),
	}
	go c.readLoop()
	return c
}

func currentGoroutineID() int64 {
	var buf [64]byte
	n := runtime.Stack(buf[:], false)
	const prefix = "goroutine "
	if n <= len(prefix) || !bytes.HasPrefix(buf[:n], []byte(prefix)) {
		return -1
	}
	var id int64
	for _, b := range buf[len(prefix):n] {
		if b == ' ' {
			return id
		}
		if b < '0' || b > '9' {
			return -1
		}
		id = id*10 + int64(b-'0')
	}
	return -1
}

func (c *ScreenClient) readLoop() {
	c.readLoopGID.Store(currentGoroutineID())
	var demux VideoDemuxer
	var devDec DeviceMessageDecoder
	gotHeader := false
	var exitInfo CloseInfo

	// readLoop exclusively owns closing headerReady, packets, and doneCh so concurrent Close()
	// can never panic sending on a closed packets channel or leave WaitVideo() hanging.
	defer func() {
		c.stopOnce.Do(func() { close(c.stopCh) })

		c.closeMu.Lock()
		if c.requestedClose != nil {
			if c.requestedClose.Code != 0 || exitInfo.Code == 0 {
				exitInfo.Code = c.requestedClose.Code
			}
			if c.requestedClose.Reason != "" || exitInfo.Reason == "" {
				exitInfo.Reason = c.requestedClose.Reason
			}
		}
		c.closeInfo = exitInfo
		c.closeMu.Unlock()

		if !gotHeader {
			if c.headerErr == nil {
				if exitInfo.Err != nil {
					c.headerErr = exitInfo.Err
				} else {
					c.headerErr = errors.New("screen transport closed before video metadata arrived")
				}
			}
			close(c.headerReady)
		}
		close(c.packets)

		c.ackMu.Lock()
		for seq := range c.ackWaiters {
			delete(c.ackWaiters, seq)
		}
		c.ackMu.Unlock()

		close(c.doneCh)

		if c.opts.OnClose != nil {
			c.opts.OnClose(exitInfo)
		}
	}()

	failProtocol := func(pErr error) {
		if c.opts.OnError != nil {
			c.opts.OnError(pErr)
		}
		if !gotHeader {
			c.headerErr = pErr
			gotHeader = true
			close(c.headerReady)
		}
		_ = c.transport.CloseWithCode(websocket.ClosePolicyViolation, pErr.Error())
		exitInfo = CloseInfo{Code: websocket.ClosePolicyViolation, Reason: pErr.Error(), Err: pErr}
	}

	for {
		frame, err := c.transport.ReadBinary()
		if err != nil {
			if errors.Is(err, errNonBinaryScreenFrame) {
				failProtocol(err)
				return
			}
			exitInfo = CloseInfo{Err: err}
			var closeErr *websocket.CloseError
			if errors.As(err, &closeErr) {
				exitInfo.Code = closeErr.Code
				exitInfo.Reason = closeErr.Text
			}
			return
		}
		if len(frame) < 2 {
			failProtocol(errors.New("invalid screen frame: shorter than 2 bytes"))
			return
		}
		tag := frame[0]
		payload := frame[1:]

		switch tag {
		case FrameTagVideo:
			dErr := demux.Push(payload, func(meta VideoMetadata) {
				if !gotHeader {
					gotHeader = true
					c.headerMeta = meta
					close(c.headerReady)
				}
			}, func(pkt VideoPacket) {
				select {
				case <-c.stopCh:
					return
				default:
				}
				select {
				case c.packets <- pkt:
				default:
					select {
					case <-c.packets:
					default:
					}
					select {
					case c.packets <- pkt:
					case <-c.stopCh:
					default:
					}
				}
			})
			if dErr != nil {
				failProtocol(dErr)
				return
			}

		case FrameTagControl:
			if c.opts.OnDeviceMessage != nil {
				cp := slices.Clone(payload)
				c.opts.OnDeviceMessage(cp)
			}
			if pErr := devDec.Push(payload, func(msg DeviceMessage) {
				switch msg.Type {
				case "ack_clipboard":
					c.ackMu.Lock()
					ch, ok := c.ackWaiters[msg.Sequence]
					if ok {
						delete(c.ackWaiters, msg.Sequence)
						close(ch)
					}
					c.ackMu.Unlock()
				case "clipboard":
					if c.opts.OnClipboard != nil {
						c.opts.OnClipboard(msg.Text)
					}
				}
				if c.opts.OnParsedDeviceMessage != nil {
					c.opts.OnParsedDeviceMessage(msg)
				}
			}); pErr != nil && c.opts.OnError != nil {
				c.opts.OnError(pErr)
			}

		default:
			failProtocol(fmt.Errorf("unknown screen frame tag: 0x%02x", tag))
			return
		}
	}
}

// WaitVideo blocks until the 76-byte scrcpy video header arrives (or ctx/connection closes),
// returning the negotiated VideoMetadata and the channel of demuxed Annex-B VideoPackets.
func (c *ScreenClient) WaitVideo(ctx context.Context) (VideoMetadata, <-chan VideoPacket, error) {
	select {
	case <-c.headerReady:
		if c.headerErr != nil {
			return VideoMetadata{}, nil, c.headerErr
		}
		return c.headerMeta, c.packets, nil
	case <-ctx.Done():
		return VideoMetadata{}, nil, ctx.Err()
	}
}

// Done returns a channel closed when the ScreenClient disconnects.
func (c *ScreenClient) Done() <-chan struct{} {
	return c.doneCh
}

// CloseInfo returns the CloseInfo after Done() is closed.
func (c *ScreenClient) CloseInfo() CloseInfo {
	c.closeMu.Lock()
	defer c.closeMu.Unlock()
	return c.closeInfo
}

// IsClosed reports whether the ScreenClient transport has closed.
func (c *ScreenClient) IsClosed() bool {
	select {
	case <-c.stopCh:
		return true
	case <-c.doneCh:
		return true
	default:
		return false
	}
}

func (c *ScreenClient) assertControlWritable() error {
	if c.IsClosed() {
		return errors.New("screen transport is closed")
	}
	if !c.controlEnabled {
		return errors.New("control channel is disabled on this screen client")
	}
	return nil
}

// SendControl prefixes payload with FrameTagControl (0x02) and writes it to the transport.
func (c *ScreenClient) SendControl(payload []byte) error {
	if err := c.assertControlWritable(); err != nil {
		return err
	}
	frame, err := EncodeControlFrame(payload)
	if err != nil {
		return err
	}
	return c.transport.WriteBinary(frame)
}

func (c *ScreenClient) InjectKeycode(action uint8, keyCode, repeat, metaState uint32) error {
	if err := c.assertControlWritable(); err != nil {
		return err
	}
	return c.SendControl(c.Serializer.InjectKeycode(action, keyCode, repeat, metaState))
}

func (c *ScreenClient) PressKey(keyCode, metaState uint32) error {
	if err := c.InjectKeycode(KeyActionDown, keyCode, 0, metaState); err != nil {
		return err
	}
	return c.InjectKeycode(KeyActionUp, keyCode, 0, metaState)
}

func (c *ScreenClient) InjectText(text string) error {
	if err := c.assertControlWritable(); err != nil {
		return err
	}
	pkt, err := c.Serializer.InjectText(text)
	if err != nil {
		return err
	}
	return c.SendControl(pkt)
}

func (c *ScreenClient) InjectTouch(ev TouchEvent) error {
	if err := c.assertControlWritable(); err != nil {
		return err
	}
	pkt, err := c.Serializer.InjectTouch(ev)
	if err != nil {
		return err
	}
	return c.SendControl(pkt)
}

func clampCoord(val int, limit int) int32 {
	if val < 0 {
		return 0
	}
	if val > limit {
		return int32(limit)
	}
	return int32(val)
}

// Tap injects a touch DOWN followed (after holdDuration) by touch UP at (x, y).
func (c *ScreenClient) Tap(ctx context.Context, x, y, screenWidth, screenHeight int, holdDuration time.Duration) error {
	if err := c.assertControlWritable(); err != nil {
		return err
	}
	if screenWidth <= 0 || screenWidth > 65535 || screenHeight <= 0 || screenHeight > 65535 {
		return fmt.Errorf("invalid screen dimensions: %dx%d", screenWidth, screenHeight)
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	px := clampCoord(x, screenWidth)
	py := clampCoord(y, screenHeight)
	vw := uint16(screenWidth)
	vh := uint16(screenHeight)

	downSent := false
	upSent := false
	touchUp := TouchEvent{
		Action:       MotionActionUp,
		PointerID:    PointerIDFinger,
		PointerX:     px,
		PointerY:     py,
		VideoWidth:   vw,
		VideoHeight:  vh,
		Pressure:     0.0,
		ActionButton: MotionButtonPrimary,
		Buttons:      MotionButtonNone,
	}
	defer func() {
		if downSent && !upSent {
			if pkt, pErr := c.Serializer.InjectTouch(touchUp); pErr == nil {
				if frame, fErr := EncodeControlFrame(pkt); fErr == nil {
					_ = c.transport.WriteBinary(frame)
				}
			}
		}
	}()

	if err := c.InjectTouch(TouchEvent{
		Action:       MotionActionDown,
		PointerID:    PointerIDFinger,
		PointerX:     px,
		PointerY:     py,
		VideoWidth:   vw,
		VideoHeight:  vh,
		Pressure:     1.0,
		ActionButton: MotionButtonPrimary,
		Buttons:      MotionButtonPrimary,
	}); err != nil {
		return err
	}
	downSent = true

	if holdDuration > 0 {
		t := time.NewTimer(holdDuration)
		defer t.Stop()
		select {
		case <-t.C:
		case <-c.stopCh:
			return errors.New("screen transport closed")
		case <-c.doneCh:
			return errors.New("screen transport closed")
		case <-ctx.Done():
			return ctx.Err()
		}
	}

	upSent = true
	return c.InjectTouch(touchUp)
}

// Swipe interpolates steps touch MOVE events from (x1, y1) to (x2, y2) over duration.
func (c *ScreenClient) Swipe(
	ctx context.Context,
	x1, y1, x2, y2, screenWidth, screenHeight, steps int,
	duration time.Duration,
) error {
	if err := c.assertControlWritable(); err != nil {
		return err
	}
	if screenWidth <= 0 || screenWidth > 65535 || screenHeight <= 0 || screenHeight > 65535 {
		return fmt.Errorf("invalid screen dimensions: %dx%d", screenWidth, screenHeight)
	}
	if steps < 1 || steps > 500 {
		return fmt.Errorf("invalid swipe steps: %d", steps)
	}
	if duration < 0 || duration > 60*time.Second {
		return fmt.Errorf("invalid swipe duration: %v", duration)
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	sx := clampCoord(x1, screenWidth)
	sy := clampCoord(y1, screenHeight)
	ex := clampCoord(x2, screenWidth)
	ey := clampCoord(y2, screenHeight)
	vw := uint16(screenWidth)
	vh := uint16(screenHeight)

	downSent := false
	upSent := false
	lastX, lastY := sx, sy
	defer func() {
		if downSent && !upSent {
			if pkt, pErr := c.Serializer.InjectTouch(TouchEvent{
				Action:       MotionActionUp,
				PointerID:    PointerIDFinger,
				PointerX:     lastX,
				PointerY:     lastY,
				VideoWidth:   vw,
				VideoHeight:  vh,
				Pressure:     0.0,
				ActionButton: MotionButtonPrimary,
				Buttons:      MotionButtonNone,
			}); pErr == nil {
				if frame, fErr := EncodeControlFrame(pkt); fErr == nil {
					_ = c.transport.WriteBinary(frame)
				}
			}
		}
	}()

	if err := c.InjectTouch(TouchEvent{
		Action:       MotionActionDown,
		PointerID:    PointerIDFinger,
		PointerX:     sx,
		PointerY:     sy,
		VideoWidth:   vw,
		VideoHeight:  vh,
		Pressure:     1.0,
		ActionButton: MotionButtonPrimary,
		Buttons:      MotionButtonPrimary,
	}); err != nil {
		return err
	}
	downSent = true

	releaseAt := func(rx, ry int32) error {
		upSent = true
		return c.InjectTouch(TouchEvent{
			Action:       MotionActionUp,
			PointerID:    PointerIDFinger,
			PointerX:     rx,
			PointerY:     ry,
			VideoWidth:   vw,
			VideoHeight:  vh,
			Pressure:     0.0,
			ActionButton: MotionButtonPrimary,
			Buttons:      MotionButtonNone,
		})
	}

	stepDelay := duration / time.Duration(steps)
	for i := 1; i <= steps; i++ {
		if stepDelay > 0 {
			t := time.NewTimer(stepDelay)
			select {
			case <-t.C:
			case <-c.stopCh:
				t.Stop()
				return errors.New("screen transport closed")
			case <-c.doneCh:
				t.Stop()
				return errors.New("screen transport closed")
			case <-ctx.Done():
				t.Stop()
				return ctx.Err()
			}
		} else if err := ctx.Err(); err != nil {
			return err
		}
		ratio := float64(i) / float64(steps)
		mx := clampCoord(int(math.Round(float64(sx)+float64(ex-sx)*ratio)), screenWidth)
		my := clampCoord(int(math.Round(float64(sy)+float64(ey-sy)*ratio)), screenHeight)
		if err := c.InjectTouch(TouchEvent{
			Action:       MotionActionMove,
			PointerID:    PointerIDFinger,
			PointerX:     mx,
			PointerY:     my,
			VideoWidth:   vw,
			VideoHeight:  vh,
			Pressure:     1.0,
			ActionButton: MotionButtonNone,
			Buttons:      MotionButtonPrimary,
		}); err != nil {
			return err
		}
		lastX, lastY = mx, my
	}

	return releaseAt(ex, ey)
}

func (c *ScreenClient) InjectScroll(ev ScrollEvent) error {
	if err := c.assertControlWritable(); err != nil {
		return err
	}
	pkt, err := c.Serializer.InjectScroll(ev)
	if err != nil {
		return err
	}
	return c.SendControl(pkt)
}

// BackOrScreenOn sends DOWN + UP (when action is nil) or a single action byte.
func (c *ScreenClient) BackOrScreenOn(action *uint8) error {
	if err := c.assertControlWritable(); err != nil {
		return err
	}
	if action != nil {
		return c.SendControl(c.Serializer.BackOrScreenOn(*action))
	}
	if err := c.SendControl(c.Serializer.BackOrScreenOn(KeyActionDown)); err != nil {
		return err
	}
	return c.SendControl(c.Serializer.BackOrScreenOn(KeyActionUp))
}

func (c *ScreenClient) SetDisplayPower(on bool) error {
	mode := DisplayPowerOff
	if on {
		mode = DisplayPowerNormal
	}
	return c.SendControl(c.Serializer.SetDisplayPower(mode))
}

func (c *ScreenClient) RotateDevice() error {
	return c.SendControl(c.Serializer.RotateDevice())
}

// SetClipboard sets device clipboard text. When sequence != 0, blocks until the device replies
// with TYPE_ACK_CLIPBOARD matching sequence or ctx expires.
func (c *ScreenClient) SetClipboard(ctx context.Context, content string, paste bool, sequence uint64) error {
	if err := c.assertControlWritable(); err != nil {
		return err
	}
	pkt, err := c.Serializer.SetClipboard(sequence, paste, content)
	if err != nil {
		return err
	}
	if sequence == 0 {
		return c.SendControl(pkt)
	}

	c.ackMu.Lock()
	if _, exists := c.ackWaiters[sequence]; exists {
		c.ackMu.Unlock()
		return fmt.Errorf("clipboard acknowledgement for sequence %d is already in flight", sequence)
	}
	waitCh := make(chan struct{})
	c.ackWaiters[sequence] = waitCh
	c.ackMu.Unlock()

	if err := c.SendControl(pkt); err != nil {
		c.ackMu.Lock()
		delete(c.ackWaiters, sequence)
		c.ackMu.Unlock()
		return err
	}

	select {
	case <-waitCh:
		return nil
	case <-c.stopCh:
		return errors.New("screen transport closed while awaiting clipboard ack")
	case <-c.doneCh:
		return errors.New("screen transport closed while awaiting clipboard ack")
	case <-ctx.Done():
		c.ackMu.Lock()
		delete(c.ackWaiters, sequence)
		c.ackMu.Unlock()
		return ctx.Err()
	}
}

func (c *ScreenClient) ResetVideo() error {
	return c.SendControl(c.Serializer.ResetVideo())
}

// Close closes the underlying WebSocket/transport with code and reason and waits for readLoop teardown.
func (c *ScreenClient) Close(code int, reason string) error {
	c.closeMu.Lock()
	if c.requestedClose == nil {
		c.requestedClose = &CloseInfo{Code: code, Reason: reason}
	}
	c.closeMu.Unlock()

	c.stopOnce.Do(func() { close(c.stopCh) })
	err := c.transport.CloseWithCode(code, reason)
	loopGID := c.readLoopGID.Load()
	if loopGID <= 0 || currentGoroutineID() != loopGID {
		<-c.doneCh
	}
	return err
}
