from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator, Awaitable, Callable, Mapping
from dataclasses import dataclass
from enum import IntEnum
import math
import struct
from typing import Any, Literal, Protocol, Union

import websockets
from websockets.asyncio.client import (
    ClientConnection,
    connect as _WsConnect,
)

SCREEN_FRAME_TAG_VIDEO = 0x01
SCREEN_FRAME_TAG_CONTROL = 0x02

SCRCPY_CODEC_ID_H264 = 0x68323634  # "h264" (1748121140)
SCRCPY_CODEC_ID_H265 = 0x68323635  # "h265" (1748121141)
SCRCPY_CODEC_ID_AV1 = 0x00617631   # "\x00av1" (6387249)

VIDEO_HEADER_BYTES = 76
FRAME_HEADER_BYTES = 12
PTS_CONFIG_FLAG = 1 << 63
PTS_KEYFRAME_FLAG = 1 << 62
PTS_MASK = (1 << 62) - 1

DEVICE_MSG_TYPE_CLIPBOARD = 0
DEVICE_MSG_TYPE_ACK_CLIPBOARD = 1
DEVICE_MSG_TYPE_UHID_OUTPUT = 2

CLIPBOARD_MAX_BYTES = (1 << 18) - 5      # 262139 (DeviceMessageWriter)
SET_CLIPBOARD_MAX_BYTES = (1 << 18) - 14 # 262130 (ControlMessageReader)
INJECT_TEXT_MAX_BYTES = 300              # scrcpy-server-v3.3.3 INJECT_TEXT limit
UHID_OUTPUT_MAX_BYTES = 65_535
MAX_DEVICE_MSG_BUFFER_BYTES = 524_288
MAX_VIDEO_PACKET_BYTES = 16 * 1024 * 1024
DEFAULT_MAX_QUEUED_PACKETS = 512

ScreenVideoCodecName = Literal["h264", "h265", "av1"]


class ScrcpyVideoCodecId(IntEnum):
    H264 = SCRCPY_CODEC_ID_H264
    H265 = SCRCPY_CODEC_ID_H265
    AV1 = SCRCPY_CODEC_ID_AV1


class ScrcpyControlMessageType(IntEnum):
    INJECT_KEYCODE = 0
    INJECT_TEXT = 1
    INJECT_TOUCH = 2
    INJECT_SCROLL = 3
    BACK_OR_SCREEN_ON = 4
    EXPAND_NOTIFICATION_PANEL = 5
    EXPAND_SETTINGS_PANEL = 6
    COLLAPSE_PANELS = 7
    GET_CLIPBOARD = 8
    SET_CLIPBOARD = 9
    SET_DISPLAY_POWER = 10
    ROTATE_DEVICE = 11
    UHID_CREATE = 12
    UHID_INPUT = 13
    UHID_DESTROY = 14
    OPEN_HARD_KEYBOARD_SETTINGS = 15
    START_APP = 16
    RESET_VIDEO = 17


class AndroidKeyEventAction(IntEnum):
    DOWN = 0
    UP = 1
    MULTIPLE = 2


class AndroidKeyEventMeta(IntEnum):
    NONE = 0
    ALT_ON = 0x02
    SHIFT_ON = 0x01
    CTRL_ON = 0x1000
    META_ON = 0x10000


class AndroidMotionEventAction(IntEnum):
    DOWN = 0
    UP = 1
    MOVE = 2
    CANCEL = 3
    OUTSIDE = 4
    POINTER_DOWN = 5
    POINTER_UP = 6
    HOVER_MOVE = 7
    SCROLL = 8
    HOVER_ENTER = 9
    HOVER_EXIT = 10
    BUTTON_PRESS = 11
    BUTTON_RELEASE = 12


class AndroidMotionEventButton(IntEnum):
    NONE = 0
    PRIMARY = 1
    SECONDARY = 2
    TERTIARY = 4
    BACK = 8
    FORWARD = 16


class AndroidScreenPowerMode(IntEnum):
    OFF = 0
    NORMAL = 2


class ScrcpyPointerId:
    MOUSE = -1
    FINGER = -2
    VIRTUAL_MOUSE = -3
    VIRTUAL_FINGER = -4


def encode_screen_video_frame(payload: bytes | bytearray | memoryview) -> bytes:
    raw = bytes(payload)
    if not raw:
        raise ValueError("Screen video payload must be non-empty")
    return b"\x01" + raw


def encode_screen_control_frame(payload: bytes | bytearray | memoryview) -> bytes:
    raw = bytes(payload)
    if not raw:
        raise ValueError("Screen control payload must be non-empty")
    return b"\x02" + raw


def map_codec_id(codec_id: int) -> ScreenVideoCodecName:
    if codec_id == SCRCPY_CODEC_ID_H264:
        return "h264"
    if codec_id == SCRCPY_CODEC_ID_H265:
        return "h265"
    if codec_id == SCRCPY_CODEC_ID_AV1:
        return "av1"
    raise ValueError(f"Unsupported scrcpy video codec id: 0x{codec_id & 0xFFFFFFFF:08x}")


@dataclass(slots=True)
class ScreenVideoMetadata:
    device_name: str
    codec: ScreenVideoCodecName
    codec_id: int
    width: int
    height: int


@dataclass(slots=True)
class ScreenMediaPacket:
    type: Literal["configuration", "data"]
    configuration: bool
    keyframe: bool
    pts_us: int | None
    data: bytes


def parse_video_header(header: bytes | bytearray | memoryview) -> ScreenVideoMetadata:
    """Parse scrcpy v3.3.3 76-byte video stream header (64B device name + 12B codec/dims)."""
    raw = bytes(header)
    if len(raw) != VIDEO_HEADER_BYTES:
        raise ValueError(
            f"Expected {VIDEO_HEADER_BYTES}-byte scrcpy video header, got {len(raw)}"
        )
    raw_name, codec_id, width, height = struct.unpack(">64sIII", raw)
    nul_idx = raw_name.find(0)
    name_bytes = raw_name[:nul_idx] if nul_idx >= 0 else raw_name
    device_name = name_bytes.decode("utf-8", errors="replace")
    codec = map_codec_id(codec_id)
    if not (0 < width <= 0xFFFF and 0 < height <= 0xFFFF):
        raise ValueError(f"Invalid scrcpy video dimensions: {width}x{height}")
    return ScreenVideoMetadata(
        device_name=device_name,
        codec=codec,
        codec_id=codec_id,
        width=width,
        height=height,
    )


def build_video_header(
    *,
    device_name: str = "SIMP",
    codec: Literal["h264", "h265", "av1"] = "h264",
    width: int = 1080,
    height: int = 2400,
) -> bytes:
    """Build a valid 76-byte scrcpy v3.3.3 video stream header."""
    codec_id = {
        "h264": SCRCPY_CODEC_ID_H264,
        "h265": SCRCPY_CODEC_ID_H265,
        "av1": SCRCPY_CODEC_ID_AV1,
    }[codec]
    encoded_name = (
        device_name.encode("utf-8", errors="replace")[:63]
        .decode("utf-8", errors="ignore")
        .encode("utf-8")
    )
    padded_name = encoded_name.ljust(64, b"\x00")
    return struct.pack(">64sIII", padded_name, codec_id, width, height)


def build_video_packet(
    data: bytes,
    *,
    pts_us: int = 0,
    configuration: bool = False,
    keyframe: bool = False,
) -> bytes:
    """Build a 12-byte scrcpy frame header followed by `data`."""
    if configuration:
        pts_and_flags = PTS_CONFIG_FLAG
    else:
        pts_and_flags = (pts_us & PTS_MASK) | (PTS_KEYFRAME_FLAG if keyframe else 0)
    return struct.pack(">QI", pts_and_flags, len(data)) + data


class ScrcpyVideoDemuxer:
    """Incremental parser for scrcpy v3.3.3 video stream (76-byte header + 12-byte frames)."""

    def __init__(self) -> None:
        self._buf = bytearray()
        self.metadata: ScreenVideoMetadata | None = None

    def push(
        self, chunk: bytes | bytearray | memoryview
    ) -> tuple[ScreenVideoMetadata | None, list[ScreenMediaPacket]]:
        if not chunk:
            return None, []
        self._buf.extend(chunk)
        emitted_meta: ScreenVideoMetadata | None = None
        packets: list[ScreenMediaPacket] = []

        if self.metadata is None:
            if len(self._buf) < VIDEO_HEADER_BYTES:
                return None, []
            header_bytes = bytes(self._buf[:VIDEO_HEADER_BYTES])
            del self._buf[:VIDEO_HEADER_BYTES]
            self.metadata = parse_video_header(header_bytes)
            emitted_meta = self.metadata

        while len(self._buf) >= FRAME_HEADER_BYTES:
            pts_and_flags, pkt_size = struct.unpack(
                ">QI", self._buf[:FRAME_HEADER_BYTES]
            )
            if pkt_size > MAX_VIDEO_PACKET_BYTES:
                self._buf.clear()
                raise ValueError(f"scrcpy video packet size {pkt_size} exceeds limit")
            if len(self._buf) < FRAME_HEADER_BYTES + pkt_size:
                break
            payload = bytes(
                self._buf[FRAME_HEADER_BYTES : FRAME_HEADER_BYTES + pkt_size]
            )
            del self._buf[: FRAME_HEADER_BYTES + pkt_size]

            if pts_and_flags == PTS_CONFIG_FLAG or (pts_and_flags & PTS_CONFIG_FLAG):
                packets.append(
                    ScreenMediaPacket(
                        type="configuration",
                        configuration=True,
                        keyframe=False,
                        pts_us=None,
                        data=payload,
                    )
                )
            else:
                is_key = bool(pts_and_flags & PTS_KEYFRAME_FLAG)
                pts = pts_and_flags & PTS_MASK
                packets.append(
                    ScreenMediaPacket(
                        type="data",
                        configuration=False,
                        keyframe=is_key,
                        pts_us=pts,
                        data=payload,
                    )
                )

        return emitted_meta, packets


@dataclass(slots=True)
class ClipboardDeviceMessage:
    type: Literal["clipboard"]
    text: str


@dataclass(slots=True)
class AckClipboardDeviceMessage:
    type: Literal["ack_clipboard"]
    sequence: int


@dataclass(slots=True)
class UhidOutputDeviceMessage:
    type: Literal["uhid_output"]
    id: int
    data: bytes


ScreenDeviceMessage = Union[
    ClipboardDeviceMessage, AckClipboardDeviceMessage, UhidOutputDeviceMessage
]


class DeviceMessageDecoder:
    """
    Incremental parser for scrcpy-server-v3.3.3 `DeviceMessageWriter` byte streams:
    - `0x00`: `[1B type][4B BE len][UTF-8 text]` (`TYPE_CLIPBOARD`)
    - `0x01`: `[1B type][8B BE sequence]` (`TYPE_ACK_CLIPBOARD`)
    - `0x02`: `[1B type][2B BE id][2B BE len][bytes]` (`TYPE_UHID_OUTPUT`)
    """

    def __init__(self) -> None:
        self._buf = bytearray()

    def reset(self) -> None:
        self._buf.clear()

    def push(
        self, chunk: bytes | bytearray | memoryview
    ) -> list[ScreenDeviceMessage]:
        if not chunk:
            return []
        self._buf.extend(chunk)
        out: list[ScreenDeviceMessage] = []
        offset = 0
        total = len(self._buf)

        try:
            while offset < total:
                msg_type = self._buf[offset]
                rem = total - offset
                if msg_type == DEVICE_MSG_TYPE_CLIPBOARD:
                    if rem < 5:
                        break
                    (length,) = struct.unpack_from(">I", self._buf, offset + 1)
                    if length > CLIPBOARD_MAX_BYTES:
                        self.reset()
                        raise ValueError(
                            f"Invalid scrcpy clipboard message length: {length}"
                        )
                    if rem < 5 + length:
                        break
                    text = bytes(
                        self._buf[offset + 5 : offset + 5 + length]
                    ).decode("utf-8", errors="replace")
                    offset += 5 + length
                    out.append(ClipboardDeviceMessage(type="clipboard", text=text))
                elif msg_type == DEVICE_MSG_TYPE_ACK_CLIPBOARD:
                    if rem < 9:
                        break
                    (seq,) = struct.unpack_from(">Q", self._buf, offset + 1)
                    offset += 9
                    out.append(
                        AckClipboardDeviceMessage(type="ack_clipboard", sequence=seq)
                    )
                elif msg_type == DEVICE_MSG_TYPE_UHID_OUTPUT:
                    if rem < 5:
                        break
                    uhid_id, length = struct.unpack_from(">HH", self._buf, offset + 1)
                    if length > UHID_OUTPUT_MAX_BYTES:
                        self.reset()
                        raise ValueError(
                            f"Invalid scrcpy UHID output message length: {length}"
                        )
                    if rem < 5 + length:
                        break
                    raw_data = bytes(self._buf[offset + 5 : offset + 5 + length])
                    offset += 5 + length
                    out.append(
                        UhidOutputDeviceMessage(
                            type="uhid_output", id=uhid_id, data=raw_data
                        )
                    )
                else:
                    self.reset()
                    raise ValueError(f"Unknown scrcpy device message type: {msg_type}")
        finally:
            if offset > 0 and self._buf:
                del self._buf[:offset]

        if len(self._buf) > MAX_DEVICE_MSG_BUFFER_BYTES:
            self.reset()
            raise ValueError("Device message buffer exceeded 512 KiB")
        return out


def _encode_u16_fixed_point(value: float) -> int:
    if not math.isfinite(value):
        raise ValueError(f"Invalid float value: {value}")
    clamped = max(0.0, min(1.0, float(value)))
    if clamped == 1.0:
        return 0xFFFF
    return int(clamped * 0x10000) & 0xFFFF


def _encode_s16_scroll_v3_3(scroll: float) -> int:
    """scrcpy v3.3.1+ scales scroll by 1/16 before encoding SignedFloat in [-1, 1]."""
    if not math.isfinite(scroll):
        raise ValueError(f"Invalid scroll value: {scroll}")
    scaled = max(-1.0, min(1.0, float(scroll) / 16.0))
    if scaled == 1.0:
        return 0x7FFF
    return max(-0x8000, min(0x7FFF, int(scaled * 0x8000)))


class ScrcpyControlSerializer:
    """Exact binary control message serializer for `scrcpy-server-v3.3.3`."""

    def inject_keycode(
        self,
        *,
        action: int = AndroidKeyEventAction.DOWN,
        key_code: int,
        repeat: int = 0,
        meta_state: int = 0,
    ) -> bytes:
        return struct.pack(
            ">BBIII",
            int(ScrcpyControlMessageType.INJECT_KEYCODE),
            int(action) & 0xFF,
            int(key_code) & 0xFFFFFFFF,
            int(repeat) & 0xFFFFFFFF,
            int(meta_state) & 0xFFFFFFFF,
        )

    def inject_text(self, text: str) -> bytes:
        if not isinstance(text, str):
            raise TypeError("text must be a string")
        encoded = text.encode("utf-8")
        if len(encoded) > INJECT_TEXT_MAX_BYTES:
            raise ValueError("inject_text exceeds 300 UTF-8 bytes")
        return (
            struct.pack(
                ">BI", int(ScrcpyControlMessageType.INJECT_TEXT), len(encoded)
            )
            + encoded
        )

    def inject_touch(
        self,
        *,
        action: int,
        pointer_id: int = ScrcpyPointerId.FINGER,
        pointer_x: int,
        pointer_y: int,
        video_width: int,
        video_height: int,
        pressure: float = 1.0,
        action_button: int = 0,
        buttons: int = 0,
    ) -> bytes:
        if not (0 < video_width <= 65535) or not (0 < video_height <= 65535):
            raise ValueError(
                f"Invalid video dimensions: {video_width}x{video_height}"
            )
        ptr_u64 = int(pointer_id) & 0xFFFFFFFFFFFFFFFF
        u16_pressure = _encode_u16_fixed_point(pressure)
        return struct.pack(
            ">BBQiiHHHII",
            int(ScrcpyControlMessageType.INJECT_TOUCH),
            int(action) & 0xFF,
            ptr_u64,
            int(pointer_x),
            int(pointer_y),
            int(video_width),
            int(video_height),
            u16_pressure,
            int(action_button) & 0xFFFFFFFF,
            int(buttons) & 0xFFFFFFFF,
        )

    def inject_scroll(
        self,
        *,
        pointer_x: int,
        pointer_y: int,
        video_width: int,
        video_height: int,
        scroll_x: float,
        scroll_y: float,
        buttons: int = 0,
    ) -> bytes:
        if not (0 < video_width <= 65535) or not (0 < video_height <= 65535):
            raise ValueError(
                f"Invalid video dimensions: {video_width}x{video_height}"
            )
        sx = _encode_s16_scroll_v3_3(scroll_x)
        sy = _encode_s16_scroll_v3_3(scroll_y)
        return struct.pack(
            ">BiiHHhhI",
            int(ScrcpyControlMessageType.INJECT_SCROLL),
            int(pointer_x),
            int(pointer_y),
            int(video_width),
            int(video_height),
            sx,
            sy,
            int(buttons) & 0xFFFFFFFF,
        )

    def back_or_screen_on(
        self, action: int = AndroidKeyEventAction.DOWN
    ) -> bytes:
        return struct.pack(
            ">BB",
            int(ScrcpyControlMessageType.BACK_OR_SCREEN_ON),
            int(action) & 0xFF,
        )

    def set_display_power(self, mode: int | bool) -> bytes:
        if isinstance(mode, bool):
            resolved = (
                int(AndroidScreenPowerMode.NORMAL)
                if mode
                else int(AndroidScreenPowerMode.OFF)
            )
        else:
            resolved = int(mode) & 0xFF
        return struct.pack(
            ">BB", int(ScrcpyControlMessageType.SET_DISPLAY_POWER), resolved
        )

    def rotate_device(self) -> bytes:
        return bytes([int(ScrcpyControlMessageType.ROTATE_DEVICE)])

    def set_clipboard(
        self,
        content: str,
        *,
        paste: bool = False,
        sequence: int = 0,
    ) -> bytes:
        if not isinstance(content, str):
            raise TypeError("Clipboard content must be a string")
        if not isinstance(sequence, int) or isinstance(sequence, bool) or not (
            0 <= sequence <= 0xFFFFFFFFFFFFFFFF
        ):
            raise ValueError(f"Invalid clipboard sequence: {sequence}")
        encoded = content.encode("utf-8")
        if len(encoded) > SET_CLIPBOARD_MAX_BYTES:
            raise ValueError(
                f"Clipboard content exceeds scrcpy maximum of {SET_CLIPBOARD_MAX_BYTES} UTF-8 bytes"
            )
        return (
            struct.pack(
                ">BQBI",
                int(ScrcpyControlMessageType.SET_CLIPBOARD),
                sequence,
                1 if paste else 0,
                len(encoded),
            )
            + encoded
        )

    def reset_video(self) -> bytes:
        return bytes([int(ScrcpyControlMessageType.RESET_VIDEO)])


class AsyncBinarySocket(Protocol):
    async def send(self, message: bytes) -> Any: ...
    async def recv(self) -> bytes | str: ...
    async def close(self, code: int = 1000, reason: str = "") -> Any: ...


@dataclass(slots=True)
class ScreenCloseInfo:
    code: int | None = None
    reason: str | None = None


def _clamp_coord(coord: float, limit: int) -> int:
    if not math.isfinite(coord):
        raise ValueError(f"Invalid coordinate: {coord}")
    return max(0, min(limit, round(coord)))


def _assert_positive_dim(label: str, val: int) -> int:
    if not isinstance(val, int) or isinstance(val, bool) or not (0 < val <= 65535):
        raise ValueError(f"Invalid {label}: {val}")
    return val


class ScreenClient:
    """Async consumer session client over `/devices/{id}/screen/{sessionId}`."""

    def __init__(
        self,
        ws: ClientConnection | AsyncBinarySocket,
        *,
        control: bool = True,
        max_queued_packets: int = DEFAULT_MAX_QUEUED_PACKETS,
        on_device_message: Callable[[bytes], Any] | None = None,
        on_parsed_device_message: Callable[[ScreenDeviceMessage], Any] | None = None,
        on_clipboard: Callable[[str], Any] | None = None,
        on_close: Callable[[ScreenCloseInfo], Any] | None = None,
        on_error: Callable[[BaseException], Any] | None = None,
    ) -> None:
        if (
            not isinstance(max_queued_packets, int)
            or isinstance(max_queued_packets, bool)
            or max_queued_packets < 1
        ):
            raise ValueError(
                f"max_queued_packets must be a positive integer, got {max_queued_packets}"
            )
        self._ws = ws
        self._control_enabled = control
        self._max_queued_packets = max_queued_packets
        self._on_device_message = on_device_message
        self._on_parsed_device_message = on_parsed_device_message
        self._on_clipboard = on_clipboard
        self._on_close = on_close
        self._on_error = on_error

        self.serializer = ScrcpyControlSerializer()
        self._demuxer = ScrcpyVideoDemuxer()
        self._device_decoder = DeviceMessageDecoder()

        loop = asyncio.get_running_loop()
        self._video_meta_future: asyncio.Future[ScreenVideoMetadata] = (
            loop.create_future()
        )
        self._video_meta_future.add_done_callback(
            lambda fut: None if fut.cancelled() else fut.exception()
        )
        self._closed_future: asyncio.Future[ScreenCloseInfo] = loop.create_future()
        # Reserve 1 extra slot for the None EOF sentinel so up to max_queued_packets
        # live media packets can be retained without losing a packet on close.
        self._packet_queue: asyncio.Queue[ScreenMediaPacket | None] = asyncio.Queue(
            maxsize=max_queued_packets + 1
        )
        self._clipboard_waiters: dict[int, asyncio.Future[None]] = {}
        self._closed = False
        self._ws_closed = False
        self._ws_close_task: asyncio.Task[None] | None = None
        self._close_task: asyncio.Task[None] | None = None
        self._reader_task = loop.create_task(self._read_loop())

    def _enqueue_packet(self, pkt: ScreenMediaPacket) -> None:
        while self._packet_queue.qsize() >= self._max_queued_packets:
            try:
                self._packet_queue.get_nowait()
            except asyncio.QueueEmpty:
                break
        self._packet_queue.put_nowait(pkt)

    @property
    def is_closed(self) -> bool:
        return self._closed

    @property
    def closed(self) -> asyncio.Future[ScreenCloseInfo]:
        return self._closed_future

    async def wait_video_metadata(
        self, timeout_s: float | None = 15.0
    ) -> ScreenVideoMetadata:
        if timeout_s is None:
            return await asyncio.shield(self._video_meta_future)
        return await asyncio.wait_for(
            asyncio.shield(self._video_meta_future), timeout=timeout_s
        )

    async def next_packet(self) -> ScreenMediaPacket | None:
        return await self._packet_queue.get()

    async def packets(self) -> AsyncIterator[ScreenMediaPacket]:
        while True:
            pkt = await self._packet_queue.get()
            if pkt is None:
                break
            yield pkt

    async def __aenter__(self) -> ScreenClient:
        return self

    async def __aexit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        await self.close()

    def _assert_control_writable(self) -> None:
        if self._closed:
            raise RuntimeError("Screen transport is closed")
        if not self._control_enabled:
            raise RuntimeError("Control channel is disabled on this screen client")

    async def _abort_policy_violation(
        self, reason: str
    ) -> tuple[int, str]:
        err = ValueError(reason)
        if self._on_error is not None:
            try:
                self._on_error(err)
            except Exception:
                pass
        if not self._video_meta_future.done():
            self._video_meta_future.set_exception(err)
        await self._close_ws_once(1008, reason)
        return 1008, reason

    async def _read_loop(self) -> None:
        close_code: int | None = None
        close_reason: str | None = None
        try:
            while not self._closed:
                raw = await self._ws.recv()
                if isinstance(raw, str) or not isinstance(
                    raw, (bytes, bytearray, memoryview)
                ):
                    close_code, close_reason = await self._abort_policy_violation(
                        "Expected binary screen frame"
                    )
                    break
                if len(raw) < 2:
                    close_code, close_reason = await self._abort_policy_violation(
                        "Invalid screen frame"
                    )
                    break
                tag = raw[0]
                payload = memoryview(raw)[1:]
                if tag == SCREEN_FRAME_TAG_VIDEO:
                    meta, pkts = self._demuxer.push(payload)
                    if meta is not None and not self._video_meta_future.done():
                        self._video_meta_future.set_result(meta)
                    for p in pkts:
                        self._enqueue_packet(p)
                elif tag == SCREEN_FRAME_TAG_CONTROL:
                    raw_payload = bytes(payload)
                    if self._on_device_message is not None:
                        try:
                            self._on_device_message(raw_payload)
                        except Exception as cb_err:
                            if self._on_error:
                                self._on_error(cb_err)
                    try:
                        decoded = self._device_decoder.push(raw_payload)
                        for msg in decoded:
                            if isinstance(msg, AckClipboardDeviceMessage):
                                waiter = self._clipboard_waiters.pop(
                                    msg.sequence, None
                                )
                                if waiter is not None and not waiter.done():
                                    waiter.set_result(None)
                            elif isinstance(msg, ClipboardDeviceMessage):
                                if self._on_clipboard is not None:
                                    try:
                                        self._on_clipboard(msg.text)
                                    except Exception as cb_err:
                                        if self._on_error:
                                            self._on_error(cb_err)
                            if self._on_parsed_device_message is not None:
                                try:
                                    self._on_parsed_device_message(msg)
                                except Exception as cb_err:
                                    if self._on_error:
                                        self._on_error(cb_err)
                    except Exception as dec_err:
                        if self._on_error:
                            self._on_error(dec_err)
                else:
                    close_code, close_reason = await self._abort_policy_violation(
                        "Unknown screen frame tag"
                    )
                    break
        except websockets.exceptions.ConnectionClosed as cc:
            self._ws_closed = True
            close_code = cc.rcvd.code if cc.rcvd is not None else None
            close_reason = cc.rcvd.reason if cc.rcvd is not None else None
        except asyncio.CancelledError:
            pass
        except Exception as exc:
            if self._on_error is not None:
                try:
                    self._on_error(exc)
                except Exception:
                    pass
            if not self._video_meta_future.done():
                self._video_meta_future.set_exception(exc)
            close_code = 1002
            raw_reason = str(exc) or "Screen protocol error"
            close_reason = (
                raw_reason.encode("utf-8")[:120].decode("utf-8", errors="ignore")
            )
            await self._close_ws_once(close_code, close_reason)
        finally:
            if close_code is None:
                close_code = getattr(self._ws, "close_code", None)
            if close_reason is None:
                close_reason = getattr(self._ws, "close_reason", None)
            self._finalize_close(
                ScreenCloseInfo(code=close_code, reason=close_reason)
            )

    def _finalize_close(self, info: ScreenCloseInfo) -> None:
        if self._closed:
            return
        self._closed = True
        self._device_decoder.reset()
        if self._packet_queue.full():
            try:
                self._packet_queue.get_nowait()
            except asyncio.QueueEmpty:
                pass
        self._packet_queue.put_nowait(None)
        if not self._video_meta_future.done():
            self._video_meta_future.set_exception(
                RuntimeError("Screen stream closed before video metadata arrived")
            )
        close_err = RuntimeError("Screen transport closed")
        for waiter in self._clipboard_waiters.values():
            if not waiter.done():
                waiter.set_exception(close_err)
        self._clipboard_waiters.clear()
        if self._on_close is not None:
            try:
                self._on_close(info)
            except Exception:
                pass
        if not self._closed_future.done():
            self._closed_future.set_result(info)

    async def send_control(
        self, payload: bytes | bytearray | memoryview
    ) -> None:
        self._assert_control_writable()
        await self._ws.send(encode_screen_control_frame(payload))

    async def inject_keycode(
        self,
        *,
        action: int = AndroidKeyEventAction.DOWN,
        key_code: int,
        repeat: int = 0,
        meta_state: int = 0,
    ) -> None:
        self._assert_control_writable()
        await self.send_control(
            self.serializer.inject_keycode(
                action=action,
                key_code=key_code,
                repeat=repeat,
                meta_state=meta_state,
            )
        )

    async def press_key(
        self,
        key_code: int,
        meta_state: int = AndroidKeyEventMeta.NONE,
    ) -> None:
        self._assert_control_writable()
        await self.inject_keycode(
            action=AndroidKeyEventAction.DOWN,
            key_code=key_code,
            repeat=0,
            meta_state=meta_state,
        )
        await self.inject_keycode(
            action=AndroidKeyEventAction.UP,
            key_code=key_code,
            repeat=0,
            meta_state=meta_state,
        )

    async def inject_text(self, text: str) -> None:
        self._assert_control_writable()
        await self.send_control(self.serializer.inject_text(text))

    async def inject_touch(
        self,
        *,
        action: int,
        pointer_id: int = ScrcpyPointerId.FINGER,
        pointer_x: int,
        pointer_y: int,
        video_width: int,
        video_height: int,
        pressure: float = 1.0,
        action_button: int = 0,
        buttons: int = 0,
    ) -> None:
        self._assert_control_writable()
        await self.send_control(
            self.serializer.inject_touch(
                action=action,
                pointer_id=pointer_id,
                pointer_x=pointer_x,
                pointer_y=pointer_y,
                video_width=video_width,
                video_height=video_height,
                pressure=pressure,
                action_button=action_button,
                buttons=buttons,
            )
        )

    async def tap(
        self,
        x: float,
        y: float,
        screen_width: int,
        screen_height: int,
        *,
        pointer_id: int = ScrcpyPointerId.FINGER,
        duration_ms: float = 0,
    ) -> None:
        self._assert_control_writable()
        vw = _assert_positive_dim("screen_width", screen_width)
        vh = _assert_positive_dim("screen_height", screen_height)
        px = _clamp_coord(x, vw)
        py = _clamp_coord(y, vh)
        if not math.isfinite(duration_ms) or duration_ms < 0:
            raise ValueError(f"Invalid tap duration_ms: {duration_ms}")

        down_sent = False
        up_sent = False
        try:
            await self.inject_touch(
                action=AndroidMotionEventAction.DOWN,
                pointer_id=pointer_id,
                pointer_x=px,
                pointer_y=py,
                video_width=vw,
                video_height=vh,
                pressure=1.0,
                action_button=AndroidMotionEventButton.PRIMARY,
                buttons=AndroidMotionEventButton.PRIMARY,
            )
            down_sent = True
            if duration_ms > 0:
                await asyncio.sleep(duration_ms / 1000.0)
                if self._closed:
                    return
            await self.inject_touch(
                action=AndroidMotionEventAction.UP,
                pointer_id=pointer_id,
                pointer_x=px,
                pointer_y=py,
                video_width=vw,
                video_height=vh,
                pressure=0.0,
                action_button=AndroidMotionEventButton.PRIMARY,
                buttons=AndroidMotionEventButton.NONE,
            )
            up_sent = True
        finally:
            if down_sent and not up_sent and not self._closed:
                try:
                    up_task = asyncio.create_task(
                        self.inject_touch(
                            action=AndroidMotionEventAction.UP,
                            pointer_id=pointer_id,
                            pointer_x=px,
                            pointer_y=py,
                            video_width=vw,
                            video_height=vh,
                            pressure=0.0,
                            action_button=AndroidMotionEventButton.PRIMARY,
                            buttons=AndroidMotionEventButton.NONE,
                        )
                    )
                    up_task.add_done_callback(
                        lambda fut: None if fut.cancelled() else fut.exception()
                    )
                    await asyncio.shield(up_task)
                except Exception:
                    pass

    async def swipe(
        self,
        x1: float,
        y1: float,
        x2: float,
        y2: float,
        screen_width: int,
        screen_height: int,
        *,
        steps: int = 10,
        duration_ms: float = 300,
    ) -> None:
        self._assert_control_writable()
        vw = _assert_positive_dim("screen_width", screen_width)
        vh = _assert_positive_dim("screen_height", screen_height)
        if not isinstance(steps, int) or isinstance(steps, bool) or not (
            1 <= steps <= 500
        ):
            raise ValueError(f"Invalid swipe steps: {steps}")
        if not math.isfinite(duration_ms) or not (0 <= duration_ms <= 60_000):
            raise ValueError(f"Invalid swipe duration_ms: {duration_ms}")

        sx = _clamp_coord(x1, vw)
        sy = _clamp_coord(y1, vh)
        ex = _clamp_coord(x2, vw)
        ey = _clamp_coord(y2, vh)

        down_sent = False
        up_sent = False
        last_x = sx
        last_y = sy
        try:
            await self.inject_touch(
                action=AndroidMotionEventAction.DOWN,
                pointer_id=ScrcpyPointerId.FINGER,
                pointer_x=sx,
                pointer_y=sy,
                video_width=vw,
                video_height=vh,
                pressure=1.0,
                action_button=AndroidMotionEventButton.PRIMARY,
                buttons=AndroidMotionEventButton.PRIMARY,
            )
            down_sent = True
            step_delay_s = (duration_ms / steps) / 1000.0
            for i in range(1, steps + 1):
                if step_delay_s > 0:
                    await asyncio.sleep(step_delay_s)
                if self._closed:
                    return
                ratio = i / steps
                mx = _clamp_coord(sx + (ex - sx) * ratio, vw)
                my = _clamp_coord(sy + (ey - sy) * ratio, vh)
                await self.inject_touch(
                    action=AndroidMotionEventAction.MOVE,
                    pointer_id=ScrcpyPointerId.FINGER,
                    pointer_x=mx,
                    pointer_y=my,
                    video_width=vw,
                    video_height=vh,
                    pressure=1.0,
                    action_button=AndroidMotionEventButton.NONE,
                    buttons=AndroidMotionEventButton.PRIMARY,
                )
                last_x, last_y = mx, my
            if self._closed:
                return
            await self.inject_touch(
                action=AndroidMotionEventAction.UP,
                pointer_id=ScrcpyPointerId.FINGER,
                pointer_x=ex,
                pointer_y=ey,
                video_width=vw,
                video_height=vh,
                pressure=0.0,
                action_button=AndroidMotionEventButton.PRIMARY,
                buttons=AndroidMotionEventButton.NONE,
            )
            up_sent = True
        finally:
            if down_sent and not up_sent and not self._closed:
                try:
                    up_task = asyncio.create_task(
                        self.inject_touch(
                            action=AndroidMotionEventAction.UP,
                            pointer_id=ScrcpyPointerId.FINGER,
                            pointer_x=last_x,
                            pointer_y=last_y,
                            video_width=vw,
                            video_height=vh,
                            pressure=0.0,
                            action_button=AndroidMotionEventButton.PRIMARY,
                            buttons=AndroidMotionEventButton.NONE,
                        )
                    )
                    up_task.add_done_callback(
                        lambda fut: None if fut.cancelled() else fut.exception()
                    )
                    await asyncio.shield(up_task)
                except Exception:
                    pass

    async def inject_scroll(
        self,
        *,
        pointer_x: int,
        pointer_y: int,
        video_width: int,
        video_height: int,
        scroll_x: float,
        scroll_y: float,
        buttons: int = 0,
    ) -> None:
        self._assert_control_writable()
        await self.send_control(
            self.serializer.inject_scroll(
                pointer_x=pointer_x,
                pointer_y=pointer_y,
                video_width=video_width,
                video_height=video_height,
                scroll_x=scroll_x,
                scroll_y=scroll_y,
                buttons=buttons,
            )
        )

    async def back_or_screen_on(
        self, action: int | None = None
    ) -> None:
        self._assert_control_writable()
        if action is not None:
            await self.send_control(self.serializer.back_or_screen_on(action))
            return
        await self.send_control(
            self.serializer.back_or_screen_on(AndroidKeyEventAction.DOWN)
        )
        await self.send_control(
            self.serializer.back_or_screen_on(AndroidKeyEventAction.UP)
        )

    async def set_display_power(self, mode: int | bool) -> None:
        self._assert_control_writable()
        await self.send_control(self.serializer.set_display_power(mode))

    async def rotate_device(self) -> None:
        self._assert_control_writable()
        await self.send_control(self.serializer.rotate_device())

    async def set_clipboard(
        self,
        content: str,
        *,
        paste: bool = False,
        sequence: int = 0,
        timeout_ms: float | None = None,
    ) -> None:
        self._assert_control_writable()
        packet = self.serializer.set_clipboard(
            content, paste=paste, sequence=sequence
        )
        if sequence == 0:
            await self.send_control(packet)
            return
        if sequence in self._clipboard_waiters:
            raise RuntimeError(
                f"Clipboard acknowledgement for sequence {sequence} is already in flight"
            )
        loop = asyncio.get_running_loop()
        ack_fut: asyncio.Future[None] = loop.create_future()
        ack_fut.add_done_callback(
            lambda fut: None if fut.cancelled() else fut.exception()
        )
        self._clipboard_waiters[sequence] = ack_fut
        try:
            await self.send_control(packet)
            if timeout_ms is not None:
                await asyncio.wait_for(ack_fut, timeout=timeout_ms / 1000.0)
            else:
                await ack_fut
        finally:
            self._clipboard_waiters.pop(sequence, None)

    async def reset_video(self) -> None:
        self._assert_control_writable()
        await self.send_control(self.serializer.reset_video())

    async def _close_ws_once(self, code: int, reason: str) -> None:
        if self._ws_closed:
            return
        if self._ws_close_task is None:
            async def _run_ws_close() -> None:
                try:
                    await self._ws.close(code, reason)
                except Exception:
                    pass
                finally:
                    self._ws_closed = True

            self._ws_close_task = asyncio.create_task(_run_ws_close())
            self._ws_close_task.add_done_callback(
                lambda fut: None if fut.cancelled() else fut.exception()
            )
        await asyncio.shield(self._ws_close_task)

    async def _do_close(self, code: int, reason: str) -> None:
        try:
            await self._close_ws_once(code, reason)
        finally:
            self._finalize_close(ScreenCloseInfo(code=code, reason=reason))
            if not self._reader_task.done():
                self._reader_task.cancel()
            await asyncio.gather(self._reader_task, return_exceptions=True)

    async def close(self, code: int = 1000, reason: str = "") -> None:
        if self._close_task is None:
            self._close_task = asyncio.create_task(self._do_close(code, reason))
            self._close_task.add_done_callback(
                lambda fut: None if fut.cancelled() else fut.exception()
            )
        await asyncio.shield(self._close_task)


class _NoRedirectConnect(_WsConnect):
    """WebSocket connector that refuses all HTTP 3xx handshake redirects so custom auth headers cannot leak."""

    def process_redirect(self, exc: Exception) -> Exception | str:
        return exc


async def connect_screen_socket(
    ws_url: str,
    *,
    headers: Mapping[str, str] | None = None,
    control: bool = True,
    max_size: int = 2_097_152 + 65_536,
    max_queued_packets: int = DEFAULT_MAX_QUEUED_PACKETS,
    on_device_message: Callable[[bytes], Any] | None = None,
    on_parsed_device_message: Callable[[ScreenDeviceMessage], Any] | None = None,
    on_clipboard: Callable[[str], Any] | None = None,
    on_close: Callable[[ScreenCloseInfo], Any] | None = None,
    on_error: Callable[[BaseException], Any] | None = None,
) -> ScreenClient:
    """Open a `websockets` connection to `/devices/{id}/screen/{sessionId}` and return a `ScreenClient`."""
    ws = await _NoRedirectConnect(
        ws_url,
        additional_headers=dict(headers) if headers else None,
        max_size=max_size,
    )
    return ScreenClient(
        ws,
        control=control,
        max_queued_packets=max_queued_packets,
        on_device_message=on_device_message,
        on_parsed_device_message=on_parsed_device_message,
        on_clipboard=on_clipboard,
        on_close=on_close,
        on_error=on_error,
    )
