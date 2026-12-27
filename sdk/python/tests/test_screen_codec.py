from __future__ import annotations

import struct

import pytest

from simp import (
    AckClipboardDeviceMessage,
    AndroidKeyEventAction,
    AndroidMotionEventAction,
    AndroidMotionEventButton,
    AndroidScreenPowerMode,
    ClipboardDeviceMessage,
    DeviceMessageDecoder,
    ScrcpyControlSerializer,
    ScrcpyPointerId,
    ScrcpyVideoDemuxer,
    UhidOutputDeviceMessage,
    build_video_header,
    build_video_packet,
    encode_screen_control_frame,
    encode_screen_video_frame,
    parse_video_header,
)


def test_scrcpy_v3_3_3_control_serializer_exact_wire_bytes() -> None:
    """Verified byte-for-byte against @yume-chan/scrcpy@2.3.0 ScrcpyOptions3_3_3."""
    ser = ScrcpyControlSerializer()

    assert (
        ser.inject_keycode(
            action=AndroidKeyEventAction.DOWN,
            key_code=4,
            repeat=0,
            meta_state=0,
        ).hex()
        == "0000000000040000000000000000"
    )
    assert ser.inject_text("Hi").hex() == "01000000024869"

    assert (
        ser.inject_touch(
            action=AndroidMotionEventAction.DOWN,
            pointer_id=ScrcpyPointerId.FINGER,
            pointer_x=100,
            pointer_y=200,
            video_width=1080,
            video_height=2400,
            pressure=1.0,
            action_button=AndroidMotionEventButton.PRIMARY,
            buttons=AndroidMotionEventButton.PRIMARY,
        ).hex()
        == "0200fffffffffffffffe00000064000000c804380960ffff0000000100000001"
    )

    assert (
        ser.inject_touch(
            action=AndroidMotionEventAction.MOVE,
            pointer_id=ScrcpyPointerId.FINGER,
            pointer_x=100,
            pointer_y=200,
            video_width=1080,
            video_height=2400,
            pressure=0.5,
            action_button=0,
            buttons=AndroidMotionEventButton.PRIMARY,
        ).hex()
        == "0202fffffffffffffffe00000064000000c80438096080000000000000000001"
    )

    # scrcpy v3.3.1+ divides scroll by 16 before SignedFloat i16 encoding
    assert (
        ser.inject_scroll(
            pointer_x=100,
            pointer_y=200,
            video_width=1080,
            video_height=2400,
            scroll_x=0.5,
            scroll_y=-1.0,
            buttons=0,
        ).hex()
        == "0300000064000000c8043809600400f80000000000"
    )

    assert (
        ser.back_or_screen_on(AndroidKeyEventAction.DOWN).hex() == "0400"
    )
    assert (
        ser.set_display_power(AndroidScreenPowerMode.NORMAL).hex() == "0a02"
    )
    assert ser.set_display_power(False).hex() == "0a00"
    assert ser.rotate_device().hex() == "0b"
    assert ser.reset_video().hex() == "11"

    clip_pkt = ser.set_clipboard("Hello", paste=True, sequence=42)
    assert clip_pkt == struct.pack(">BQBI", 9, 42, 1, 5) + b"Hello"

    assert encode_screen_video_frame(b"\xaa") == b"\x01\xaa"
    assert encode_screen_control_frame(b"\xbb") == b"\x02\xbb"


def test_scrcpy_video_header_and_incremental_demuxer() -> None:
    hdr = build_video_header(
        device_name="Pixel 9 Pro", codec="h265", width=576, height=1280
    )
    assert len(hdr) == 76
    parsed = parse_video_header(hdr)
    assert parsed.device_name == "Pixel 9 Pro"
    assert parsed.codec == "h265"
    assert parsed.width == 576
    assert parsed.height == 1280

    sps_pps = b"\x00\x00\x00\x01\x67\x42\x00\x1f"
    idr_nal = b"\x00\x00\x00\x01\x65\x88\x84"
    p_nal = b"\x00\x00\x00\x01\x41\x9a"

    stream = (
        build_video_header(device_name="TestPhone", codec="h264", width=720, height=1600)
        + build_video_packet(sps_pps, configuration=True)
        + build_video_packet(idr_nal, pts_us=16_666, keyframe=True)
        + build_video_packet(p_nal, pts_us=33_333, keyframe=False)
    )

    # Feed 3 bytes at a time to stress incremental boundary reassembly
    demux = ScrcpyVideoDemuxer()
    got_meta = None
    got_pkts = []
    for idx in range(0, len(stream), 3):
        m, pkts = demux.push(stream[idx : idx + 3])
        if m is not None:
            got_meta = m
        got_pkts.extend(pkts)

    assert got_meta is not None
    assert got_meta.device_name == "TestPhone"
    assert got_meta.codec == "h264"
    assert len(got_pkts) == 3

    assert got_pkts[0].type == "configuration"
    assert got_pkts[0].configuration is True
    assert got_pkts[0].keyframe is False
    assert got_pkts[0].pts_us is None
    assert got_pkts[0].data == sps_pps

    assert got_pkts[1].type == "data"
    assert got_pkts[1].keyframe is True
    assert got_pkts[1].pts_us == 16_666
    assert got_pkts[1].data == idr_nal

    assert got_pkts[2].type == "data"
    assert got_pkts[2].keyframe is False
    assert got_pkts[2].pts_us == 33_333
    assert got_pkts[2].data == p_nal


def test_device_message_decoder_incremental() -> None:
    clip_text = "Clipboard 🌍".encode("utf-8")
    msg0 = struct.pack(">BI", 0, len(clip_text)) + clip_text
    msg1 = struct.pack(">BQ", 1, 0x123456789ABCDEF0)
    msg2 = struct.pack(">BHH", 2, 7, 4) + b"\xde\xad\xbe\xef"
    combined = msg0 + msg1 + msg2

    dec = DeviceMessageDecoder()
    emitted = []
    for b in combined:
        emitted.extend(dec.push(bytes([b])))

    assert emitted == [
        ClipboardDeviceMessage(type="clipboard", text="Clipboard 🌍"),
        AckClipboardDeviceMessage(type="ack_clipboard", sequence=0x123456789ABCDEF0),
        UhidOutputDeviceMessage(type="uhid_output", id=7, data=b"\xde\xad\xbe\xef"),
    ]

    with pytest.raises(ValueError, match="Unknown scrcpy device message type"):
        dec.push(b"\x99\x00")
