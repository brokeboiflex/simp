import {
  AndroidKeyCode,
  AndroidKeyEventAction,
  AndroidKeyEventMeta,
  AndroidMotionEventAction,
  AndroidMotionEventButton,
  AndroidScreenPowerMode,
  ScrcpyControlMessageSerializer,
  ScrcpyControlMessageType,
  ScrcpyOptions3_3_3,
  ScrcpyPointerId,
  ScrcpyVideoCodecId,
  type ScrcpyInjectKeyCodeControlMessage,
  type ScrcpyInjectScrollControlMessage,
  type ScrcpyInjectTouchControlMessage,
  type ScrcpyMediaStreamConfigurationPacket,
  type ScrcpyMediaStreamDataPacket,
  type ScrcpyMediaStreamPacket,
} from "@yume-chan/scrcpy";

export {
  AndroidKeyCode,
  AndroidKeyEventAction,
  AndroidKeyEventMeta,
  AndroidMotionEventAction,
  AndroidMotionEventButton,
  AndroidScreenPowerMode,
  ScrcpyControlMessageSerializer,
  ScrcpyControlMessageType,
  ScrcpyOptions3_3_3,
  ScrcpyPointerId,
  ScrcpyVideoCodecId,
  type ScrcpyInjectKeyCodeControlMessage,
  type ScrcpyInjectScrollControlMessage,
  type ScrcpyInjectTouchControlMessage,
  type ScrcpyMediaStreamConfigurationPacket,
  type ScrcpyMediaStreamDataPacket,
  type ScrcpyMediaStreamPacket,
};

/** Leading binary tag for device -> consumer `scrcpy-server-v3.3.3` video stream bytes (`0x01 || payload`). */
export const SCREEN_FRAME_TAG_VIDEO = 0x01;

/** Leading binary tag for bidirectional `scrcpy-server-v3.3.3` control / device message bytes (`0x02 || payload`). */
export const SCREEN_FRAME_TAG_CONTROL = 0x02;

const DEVICE_MSG_TYPE_CLIPBOARD = 0;
const DEVICE_MSG_TYPE_ACK_CLIPBOARD = 1;
const DEVICE_MSG_TYPE_UHID_OUTPUT = 2;
const CLIPBOARD_MAX_BYTES = (1 << 18) - 5; // scrcpy DeviceMessageWriter.CLIPBOARD_TEXT_MAX_LENGTH (262139)
const SET_CLIPBOARD_MAX_BYTES = (1 << 18) - 14; // scrcpy ControlMessageReader.CLIPBOARD_TEXT_MAX_LENGTH (262130)
const UHID_OUTPUT_MAX_BYTES = 65_535;
const MAX_DEVICE_MSG_BUFFER_BYTES = 524_288;
const utf8Encoder = new TextEncoder();

function serializeSetClipboardPacket(
  type: number,
  sequence: bigint,
  paste: boolean,
  content: string,
): Uint8Array {
  if (typeof content !== "string") {
    throw new TypeError("Clipboard content must be a string");
  }
  if (
    typeof sequence !== "bigint" ||
    sequence < 0n ||
    sequence > 0xffff_ffff_ffff_ffffn
  ) {
    throw new RangeError(`Invalid clipboard sequence: ${String(sequence)}`);
  }
  const encoded = utf8Encoder.encode(content);
  if (encoded.byteLength > SET_CLIPBOARD_MAX_BYTES) {
    throw new RangeError(
      `Clipboard content exceeds scrcpy maximum of ${SET_CLIPBOARD_MAX_BYTES} UTF-8 bytes`,
    );
  }
  const out = new Uint8Array(14 + encoded.byteLength);
  const view = new DataView(out.buffer);
  out[0] = type;
  view.setBigUint64(1, sequence, false);
  out[9] = paste ? 1 : 0;
  view.setUint32(10, encoded.byteLength, false);
  out.set(encoded, 14);
  return out;
}

export function encodeScreenVideoFrame(payload: Uint8Array): Uint8Array {
  if (payload.byteLength < 1) {
    throw new Error("Screen video payload must be non-empty");
  }
  const out = new Uint8Array(1 + payload.byteLength);
  out[0] = SCREEN_FRAME_TAG_VIDEO;
  out.set(payload, 1);
  return out;
}

export function encodeScreenControlFrame(payload: Uint8Array): Uint8Array {
  if (payload.byteLength < 1) {
    throw new Error("Screen control payload must be non-empty");
  }
  const out = new Uint8Array(1 + payload.byteLength);
  out[0] = SCREEN_FRAME_TAG_CONTROL;
  out.set(payload, 1);
  return out;
}

export interface ScreenCloseInfo {
  code?: number;
  reason?: string;
}

export interface ScreenTransport {
  send(frame: Uint8Array): void;
  close(code?: number, reason?: string): void;
  onMessage(handler: (frame: Uint8Array) => void): (() => void) | void;
  onClose?(handler: (info?: ScreenCloseInfo) => void): (() => void) | void;
  onError?(handler: (error: unknown) => void): (() => void) | void;
}

/** Structural type matching Browser, Bun, Undici, and Node `ws` WebSocket instances. */
export interface ScreenWebSocketLike {
  binaryType?: string;
  send(data: Uint8Array): unknown;
  close(code?: number, reason?: string): void;
  addEventListener?(
    type: string,
    listener: (event: any) => void,
  ): unknown;
  removeEventListener?(
    type: string,
    listener: (event: any) => void,
  ): unknown;
  on?(event: string, listener: (...args: any[]) => void): unknown;
  off?(event: string, listener: (...args: any[]) => void): unknown;
  removeListener?(event: string, listener: (...args: any[]) => void): unknown;
}

export type ScreenTransportInput = ScreenTransport | ScreenWebSocketLike;

export type ScreenDeviceMessage =
  | { type: "clipboard"; text: string }
  | { type: "ack_clipboard"; sequence: bigint }
  | { type: "uhid_output"; id: number; data: Uint8Array };

export type ScreenVideoCodecName = "h264" | "h265" | "av1";

export interface ScreenVideoMetadata {
  deviceName: string;
  codec: ScreenVideoCodecName;
  codecId: number;
  width: number;
  height: number;
}

export interface ScreenVideo extends ScreenVideoMetadata {
  metadata: ScreenVideoMetadata;
  packets: ReadableStream<ScrcpyMediaStreamPacket>;
}

export interface ScreenClientOptions {
  /** Whether control messages are enabled on this session (default true). */
  control?: boolean;
  /** Raw callback fired for every `0x02` device -> consumer chunk (payload stripped of leading `0x02` tag). */
  onDeviceMessage?: (payload: Uint8Array) => void;
  /** Typed callback fired for each parsed `scrcpy` v3.3.3 device message (`clipboard`, `ack_clipboard`, `uhid_output`). */
  onParsedDeviceMessage?: (message: ScreenDeviceMessage) => void;
  /** Callback fired whenever the phone sends a clipboard update (`TYPE_CLIPBOARD`). */
  onClipboard?: (text: string) => void;
  /** Callback fired when the underlying transport closes. */
  onClose?: (info?: ScreenCloseInfo) => void;
  /** Callback fired on transport or device-message protocol errors. */
  onError?: (error: unknown) => void;
}

export interface ScreenTapOptions {
  pointerId?: bigint;
  /** Optional press hold duration in ms before emitting `MotionEvent.ACTION_UP` (default 0). */
  durationMs?: number;
}

export interface ScreenClipboardOptions {
  paste?: boolean;
  /** Non-zero sequence awaits the phone's `TYPE_ACK_CLIPBOARD` confirmation. Default `0n` (fire-and-forget). */
  sequence?: bigint;
  /** Optional timeout in ms when awaiting a non-zero `sequence` acknowledgement. */
  timeoutMs?: number;
}

export interface ScreenClipboardInput extends ScreenClipboardOptions {
  content: string;
}

export interface ScreenClient {
  readonly options: ScrcpyOptions3_3_3<true>;
  readonly serializer: ScrcpyControlMessageSerializer;
  /** Resolves once the 76-byte `scrcpy-server-v3.3.3` video metadata header arrives, yielding `{ deviceName, codec, width, height, packets }`. */
  readonly video: Promise<ScreenVideo>;
  /** Resolves once the transport closes. */
  readonly closed: Promise<ScreenCloseInfo>;
  readonly isClosed: boolean;
  /** Sends a raw `scrcpy` control payload prefixed with `0x02`. */
  sendControl(payload: Uint8Array): void;
  injectTouch(message: Omit<ScrcpyInjectTouchControlMessage, "type">): void;
  tap(
    x: number,
    y: number,
    screenWidth: number,
    screenHeight: number,
    options?: ScreenTapOptions,
  ): Promise<void>;
  swipe(
    x1: number,
    y1: number,
    x2: number,
    y2: number,
    screenWidth: number,
    screenHeight: number,
    steps?: number,
    durationMs?: number,
  ): Promise<void>;
  injectKeyCode(message: Omit<ScrcpyInjectKeyCodeControlMessage, "type">): void;
  pressKey(
    keyCode: AndroidKeyCode | number,
    metaState?: AndroidKeyEventMeta | number,
  ): void;
  injectText(text: string): void;
  injectScroll(message: Omit<ScrcpyInjectScrollControlMessage, "type">): void;
  backOrScreenOn(action?: AndroidKeyEventAction): void;
  setDisplayPower(mode: AndroidScreenPowerMode | boolean): void;
  rotateDevice(): void;
  setClipboard(
    content: string | ScreenClipboardInput,
    options?: ScreenClipboardOptions,
  ): Promise<void>;
  resetVideo(): void;
  close(code?: number, reason?: string): void;
}

function isScreenTransport(input: ScreenTransportInput): input is ScreenTransport {
  return typeof (input as ScreenTransport).onMessage === "function";
}

function toUint8ArraySync(raw: unknown): Uint8Array | undefined {
  if (raw instanceof Uint8Array) return raw;
  if (raw instanceof ArrayBuffer) return new Uint8Array(raw);
  if (ArrayBuffer.isView(raw)) {
    return new Uint8Array(raw.buffer, raw.byteOffset, raw.byteLength);
  }
  if (Array.isArray(raw) && raw.every((chunk) => chunk instanceof Uint8Array || ArrayBuffer.isView(chunk))) {
    const views = raw.map((chunk) =>
      chunk instanceof Uint8Array
        ? chunk
        : new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength),
    );
    const total = views.reduce((sum, v) => sum + v.byteLength, 0);
    const out = new Uint8Array(total);
    let offset = 0;
    for (const v of views) {
      out.set(v, offset);
      offset += v.byteLength;
    }
    return out;
  }
  return undefined;
}

function normalizeTransport(input: ScreenTransportInput): ScreenTransport {
  if (isScreenTransport(input)) return input;
  const ws = input;
  if ("binaryType" in ws) {
    try {
      ws.binaryType = "arraybuffer";
    } catch {
      // Ignore read-only binaryType implementations.
    }
  }

  if (typeof ws.addEventListener === "function") {
    return {
      send(frame) {
        ws.send(frame);
      },
      close(code, reason) {
        ws.close(code, reason);
      },
      onMessage(handler) {
        let blobChain: Promise<void> | undefined;
        const listener = (event: any) => {
          const data = event?.data !== undefined ? event.data : event;
          const sync = toUint8ArraySync(data);
          if (sync && !blobChain) {
            handler(sync);
            return;
          }
          if (sync && blobChain) {
            blobChain = blobChain.then(() => handler(sync));
            return;
          }
          if (typeof Blob !== "undefined" && data instanceof Blob) {
            blobChain = (blobChain ?? Promise.resolve())
              .then(() => data.arrayBuffer())
              .then((ab) => handler(new Uint8Array(ab)))
              .catch(() => {});
          }
        };
        ws.addEventListener!("message", listener);
        return () => ws.removeEventListener?.("message", listener);
      },
      onClose(handler) {
        const listener = (event: any) => {
          handler({
            code: typeof event?.code === "number" ? event.code : undefined,
            reason: typeof event?.reason === "string" ? event.reason : undefined,
          });
        };
        ws.addEventListener!("close", listener);
        return () => ws.removeEventListener?.("close", listener);
      },
      onError(handler) {
        const listener = (event: any) => handler(event?.error ?? event);
        ws.addEventListener!("error", listener);
        return () => ws.removeEventListener?.("error", listener);
      },
    };
  }

  if (typeof ws.on === "function") {
    const off = (event: string, fn: (...args: any[]) => void) => {
      if (typeof ws.off === "function") ws.off(event, fn);
      else if (typeof ws.removeListener === "function") ws.removeListener(event, fn);
    };
    return {
      send(frame) {
        ws.send(frame);
      },
      close(code, reason) {
        ws.close(code, reason);
      },
      onMessage(handler) {
        const listener = (data: unknown, isBinary?: boolean) => {
          if (isBinary === false && typeof data === "string") return;
          const bytes = toUint8ArraySync(data);
          if (bytes) handler(bytes);
        };
        ws.on!("message", listener);
        return () => off("message", listener);
      },
      onClose(handler) {
        const listener = (code?: number, reason?: unknown) => {
          const reasonText =
            typeof reason === "string"
              ? reason
              : reason instanceof Uint8Array
                ? new TextDecoder().decode(reason)
                : undefined;
          handler({ code, reason: reasonText });
        };
        ws.on!("close", listener);
        return () => off("close", listener);
      },
      onError(handler) {
        const listener = (err: unknown) => handler(err);
        ws.on!("error", listener);
        return () => off("error", listener);
      },
    };
  }

  throw new Error("Unsupported screen transport: expected WebSocket or ScreenTransport");
}

function mapCodecId(codecId: number): ScreenVideoCodecName {
  if (codecId === ScrcpyVideoCodecId.H264) return "h264";
  if (codecId === ScrcpyVideoCodecId.H265) return "h265";
  if (codecId === ScrcpyVideoCodecId.AV1) return "av1";
  throw new Error(`Unsupported or failed scrcpy video codec id: 0x${(codecId >>> 0).toString(16)}`);
}

function assertPositiveDimension(label: string, value: number): number {
  if (!Number.isFinite(value) || value <= 0 || value > 65535) {
    throw new Error(`Invalid ${label}: ${value}`);
  }
  return Math.round(value);
}

function clampCoord(coord: number, limit: number): number {
  if (!Number.isFinite(coord)) throw new Error(`Invalid coordinate: ${coord}`);
  return Math.max(0, Math.min(limit, Math.round(coord)));
}

/**
 * Incremental, zero-deadlock parser for `scrcpy-server-v3.3.3` `DeviceMessageWriter` byte streams:
 * - `0x00`: `[1B type][4B BE len][UTF-8 text]` (`TYPE_CLIPBOARD`)
 * - `0x01`: `[1B type][8B BE sequence]` (`TYPE_ACK_CLIPBOARD`)
 * - `0x02`: `[1B type][2B BE id][2B BE len][bytes]` (`TYPE_UHID_OUTPUT`)
 */
class DeviceMessageDecoder {
  private buf: Uint8Array = new Uint8Array(0);
  private head = 0;
  private tail = 0;
  private generation = 0;
  private readonly utf8 = new TextDecoder();

  private parseSlice(
    working: Uint8Array,
    gen: number,
    emit: (msg: ScreenDeviceMessage) => void,
  ): number {
    let offset = 0;
    const view = new DataView(
      working.buffer,
      working.byteOffset,
      working.byteLength,
    );

    while (offset < working.byteLength) {
      const type = working[offset]!;
      const remaining = working.byteLength - offset;
      if (type === DEVICE_MSG_TYPE_CLIPBOARD) {
        if (remaining < 5) break;
        const len = view.getUint32(offset + 1, false);
        if (len > CLIPBOARD_MAX_BYTES) {
          this.reset();
          throw new Error(`Invalid scrcpy clipboard message length: ${len}`);
        }
        if (remaining < 5 + len) break;
        const text = this.utf8.decode(
          working.subarray(offset + 5, offset + 5 + len),
        );
        offset += 5 + len;
        emit({ type: "clipboard", text });
      } else if (type === DEVICE_MSG_TYPE_ACK_CLIPBOARD) {
        if (remaining < 9) break;
        const sequence = view.getBigUint64(offset + 1, false);
        offset += 9;
        emit({ type: "ack_clipboard", sequence });
      } else if (type === DEVICE_MSG_TYPE_UHID_OUTPUT) {
        if (remaining < 5) break;
        const id = view.getUint16(offset + 1, false);
        const len = view.getUint16(offset + 3, false);
        if (len > UHID_OUTPUT_MAX_BYTES) {
          this.reset();
          throw new Error(`Invalid scrcpy UHID output message length: ${len}`);
        }
        if (remaining < 5 + len) break;
        const data = working.slice(offset + 5, offset + 5 + len);
        offset += 5 + len;
        emit({ type: "uhid_output", id, data });
      } else {
        this.reset();
        throw new Error(`Unknown scrcpy device message type: ${type}`);
      }
      if (this.generation !== gen) return offset;
    }

    return offset;
  }

  push(chunk: Uint8Array, emit: (msg: ScreenDeviceMessage) => void): void {
    if (chunk.byteLength === 0) return;
    const gen = this.generation;

    if (this.head === this.tail) {
      const consumed = this.parseSlice(chunk, gen, emit);
      if (this.generation !== gen) return;
      const residual = chunk.byteLength - consumed;
      if (residual === 0) return;
      if (residual > MAX_DEVICE_MSG_BUFFER_BYTES) {
        this.reset();
        throw new Error("Device message buffer exceeded 512 KiB");
      }
      if (this.buf.byteLength < residual) {
        let cap = Math.max(256, this.buf.byteLength);
        while (cap < residual) cap *= 2;
        this.buf = new Uint8Array(Math.min(cap, MAX_DEVICE_MSG_BUFFER_BYTES));
      }
      this.buf.set(chunk.subarray(consumed), 0);
      this.head = 0;
      this.tail = residual;
      return;
    }

    const buffered = this.tail - this.head;
    const needed = buffered + chunk.byteLength;
    if (this.tail + chunk.byteLength <= this.buf.byteLength) {
      this.buf.set(chunk, this.tail);
      this.tail += chunk.byteLength;
    } else if (
      needed <= this.buf.byteLength &&
      this.head >= (this.buf.byteLength >>> 1)
    ) {
      this.buf.copyWithin(0, this.head, this.tail);
      this.buf.set(chunk, buffered);
      this.head = 0;
      this.tail = needed;
    } else {
      let cap = Math.max(256, this.buf.byteLength * 2);
      while (cap < needed) cap *= 2;
      const next = new Uint8Array(cap);
      next.set(this.buf.subarray(this.head, this.tail), 0);
      next.set(chunk, buffered);
      this.buf = next;
      this.head = 0;
      this.tail = needed;
    }

    const consumed = this.parseSlice(
      this.buf.subarray(this.head, this.tail),
      gen,
      emit,
    );
    if (this.generation !== gen) return;
    this.head += consumed;
    const residual = this.tail - this.head;
    if (residual > MAX_DEVICE_MSG_BUFFER_BYTES) {
      this.reset();
      throw new Error("Device message buffer exceeded 512 KiB");
    }
    if (residual === 0) {
      this.head = 0;
      this.tail = 0;
      if (this.buf.byteLength > MAX_DEVICE_MSG_BUFFER_BYTES) {
        this.buf = new Uint8Array(0);
      }
    }
  }

  reset(): void {
    this.generation++;
    this.buf = new Uint8Array(0);
    this.head = 0;
    this.tail = 0;
  }
}

/**
 * Attaches a SIMP `/devices/{id}/screen/{sessionId}` binary transport (`0x01` video, `0x02` control)
 * to `@yume-chan/scrcpy@2.3.0`'s `ScrcpyOptions3_3_3` video demuxer and `ScrcpyControlMessageSerializer`.
 */
export function createScreenClient(
  transportInput: ScreenTransportInput,
  clientOptions: ScreenClientOptions = {},
): ScreenClient {
  const transport = normalizeTransport(transportInput);
  const controlEnabled = clientOptions.control ?? true;
  let closedState = false;

  function assertControlWritable(): void {
    if (closedState) {
      throw new Error("Screen transport is closed");
    }
    if (!controlEnabled) {
      throw new Error("Control channel is disabled on this screen client");
    }
  }

  const options = new ScrcpyOptions3_3_3({
    video: true,
    audio: false,
    control: controlEnabled,
    tunnelForward: false,
    sendDeviceMeta: true,
    sendCodecMeta: true,
    sendFrameMeta: true,
    sendDummyByte: false,
    clipboardAutosync: false,
  });
  // Immediately close and omit unused internal PushReadableStreams (`uHidOutput`) so
  // no dead stream on `client.options` can ever hang indefinitely on `.getReader().read()`.
  try {
    options.deviceMessageParsers.close();
  } catch {
    // Ignore when no device message parsers were registered.
  }
  Object.defineProperty(options, "uHidOutput", {
    get: () => undefined,
    configurable: true,
  });

  const setClipboardType = options.controlMessageTypes.indexOf(
    ScrcpyControlMessageType.SetClipboard,
  );
  const directSerializerWaiters = new Map<
    bigint,
    Array<{ resolve: () => void; reject: (reason?: unknown) => void }>
  >();
  options.serializeSetClipboardControlMessage = (message) => {
    assertControlWritable();
    const packet = serializeSetClipboardPacket(
      message.type,
      message.sequence,
      message.paste,
      message.content,
    );
    if (message.sequence === 0n) {
      return packet;
    }
    let resolve!: () => void;
    let reject!: (reason?: unknown) => void;
    const promise = new Promise<void>((res, rej) => {
      resolve = res;
      reject = rej;
    });
    const list = directSerializerWaiters.get(message.sequence) ?? [];
    list.push({ resolve, reject });
    directSerializerWaiters.set(message.sequence, list);
    return [packet, promise];
  };

  const serializer = new ScrcpyControlMessageSerializer(options);
  const deviceMessageDecoder = new DeviceMessageDecoder();
  const clipboardAckWaiters = new Map<
    bigint,
    {
      resolve: () => void;
      reject: (err: Error) => void;
      timer?: ReturnType<typeof setTimeout>;
    }
  >();

  let rawVideoEnded = false;
  let rawVideoController: ReadableStreamDefaultController<Uint8Array> | undefined;
  let activeSwipeTimers = new Set<ReturnType<typeof setTimeout>>();

  let resolveClosed!: (info: ScreenCloseInfo) => void;
  const closed = new Promise<ScreenCloseInfo>((resolve) => {
    resolveClosed = resolve;
  });

  const rawVideoStream = new ReadableStream<Uint8Array>({
    start(controller) {
      rawVideoController = controller;
      if (closedState && !rawVideoEnded) {
        rawVideoEnded = true;
        try {
          controller.close();
        } catch {
          // Ignore if already closed.
        }
      }
    },
    cancel() {
      rawVideoEnded = true;
    },
  });

  function endRawVideoStream() {
    if (rawVideoEnded) return;
    rawVideoEnded = true;
    try {
      rawVideoController?.close();
    } catch {
      // Ignore already closed/cancelled stream controller.
    }
  }

  const unsubscribes: Array<() => void> = [];

  function finalizeClose(info: ScreenCloseInfo = {}) {
    if (closedState) return;
    closedState = true;
    endRawVideoStream();
    deviceMessageDecoder.reset();
    for (const timer of activeSwipeTimers) clearTimeout(timer);
    activeSwipeTimers.clear();
    for (const fn of unsubscribes.splice(0)) {
      try {
        fn();
      } catch {
        // Ignore listener teardown errors.
      }
    }
    const closeErr = new Error("Screen transport closed");
    for (const waiter of clipboardAckWaiters.values()) {
      if (waiter.timer !== undefined) clearTimeout(waiter.timer);
      waiter.reject(closeErr);
    }
    clipboardAckWaiters.clear();
    for (const list of directSerializerWaiters.values()) {
      for (const waiter of list) waiter.reject(undefined);
    }
    directSerializerWaiters.clear();
    try {
      clientOptions.onClose?.(info);
    } catch {
      // Isolate user callback errors.
    }
    resolveClosed(info);
  }

  const offMsg = transport.onMessage((frame) => {
    if (closedState || frame.byteLength < 2) return;
    const tag = frame[0];
    const payload = new Uint8Array(
      frame.buffer,
      frame.byteOffset + 1,
      frame.byteLength - 1,
    );
    if (tag === SCREEN_FRAME_TAG_VIDEO) {
      if (rawVideoEnded || !rawVideoController) return;
      try {
        rawVideoController.enqueue(payload);
      } catch {
        rawVideoEnded = true;
      }
      return;
    }
    if (tag === SCREEN_FRAME_TAG_CONTROL) {
      try {
        clientOptions.onDeviceMessage?.(payload);
      } catch (err) {
        clientOptions.onError?.(err);
      }
      try {
        deviceMessageDecoder.push(payload, (msg) => {
          if (msg.type === "ack_clipboard") {
            const waiter = clipboardAckWaiters.get(msg.sequence);
            if (waiter) {
              if (waiter.timer !== undefined) clearTimeout(waiter.timer);
              clipboardAckWaiters.delete(msg.sequence);
              waiter.resolve();
            }
            const directList = directSerializerWaiters.get(msg.sequence);
            if (directList) {
              directSerializerWaiters.delete(msg.sequence);
              for (const directWaiter of directList) directWaiter.resolve();
            }
          } else if (msg.type === "clipboard") {
            try {
              clientOptions.onClipboard?.(msg.text);
            } catch (err) {
              clientOptions.onError?.(err);
            }
          }
          try {
            clientOptions.onParsedDeviceMessage?.(msg);
          } catch (err) {
            clientOptions.onError?.(err);
          }
        });
      } catch (err) {
        clientOptions.onError?.(err);
      }
    }
  });
  if (typeof offMsg === "function") unsubscribes.push(offMsg);

  const offClose = transport.onClose?.((info) => finalizeClose(info ?? {}));
  if (typeof offClose === "function") unsubscribes.push(offClose);

  const offErr = transport.onError?.((err) => {
    clientOptions.onError?.(err);
  });
  if (typeof offErr === "function") unsubscribes.push(offErr);

  const video = (async (): Promise<ScreenVideo> => {
    type ScrcpyReadable = Parameters<
      ScrcpyOptions3_3_3<true>["parseVideoStreamMetadata"]
    >[0];
    const parsed = await options.parseVideoStreamMetadata(
      rawVideoStream as unknown as ScrcpyReadable,
    );
    const codec = mapCodecId(parsed.metadata.codec);
    const width = parsed.metadata.width ?? 0;
    const height = parsed.metadata.height ?? 0;
    if (!Number.isInteger(width) || width <= 0 || !Number.isInteger(height) || height <= 0) {
      throw new Error(
        `Invalid scrcpy video dimensions: ${String(parsed.metadata.width)}x${String(parsed.metadata.height)}`,
      );
    }
    const metadata: ScreenVideoMetadata = {
      deviceName: parsed.metadata.deviceName ?? "",
      codec,
      codecId: parsed.metadata.codec,
      width,
      height,
    };

    const transformed = parsed.stream.pipeThrough(
      options.createMediaStreamTransformer(),
    ) as unknown as ReadableStream<ScrcpyMediaStreamPacket>;
    const innerReader = transformed.getReader();

    const packets = new ReadableStream<ScrcpyMediaStreamPacket>({
      async pull(controller) {
        try {
          const { done, value } = await innerReader.read();
          if (done) {
            controller.close();
            return;
          }
          controller.enqueue(value);
        } catch (err) {
          if (closedState || rawVideoEnded) {
            try {
              controller.close();
            } catch {
              // Ignore if already closed.
            }
            return;
          }
          controller.error(err);
        }
      },
      async cancel(reason) {
        rawVideoEnded = true;
        await innerReader.cancel(reason).catch(() => {});
      },
    });

    return {
      ...metadata,
      metadata,
      packets,
    };
  })();

  // Prevent UnhandledPromiseRejection when transport closes before a caller awaits `client.video`.
  video.catch(() => {});

  function sendControl(payload: Uint8Array): void {
    assertControlWritable();
    transport.send(encodeScreenControlFrame(payload));
  }

  function injectTouch(message: Omit<ScrcpyInjectTouchControlMessage, "type">): void {
    assertControlWritable();
    sendControl(serializer.injectTouch(message));
  }

  function waitDelay(ms: number): Promise<boolean> {
    if (ms <= 0) return Promise.resolve(!closedState);
    return new Promise<boolean>((resolve) => {
      const timer = setTimeout(() => {
        activeSwipeTimers.delete(timer);
        resolve(!closedState);
      }, ms);
      activeSwipeTimers.add(timer);
    });
  }

  async function tap(
    x: number,
    y: number,
    screenWidth: number,
    screenHeight: number,
    tapOptions: ScreenTapOptions = {},
  ): Promise<void> {
    assertControlWritable();
    const videoWidth = assertPositiveDimension("screenWidth", screenWidth);
    const videoHeight = assertPositiveDimension("screenHeight", screenHeight);
    const pointerX = clampCoord(x, videoWidth);
    const pointerY = clampCoord(y, videoHeight);
    const pointerId = tapOptions.pointerId ?? ScrcpyPointerId.Finger;
    const durationMs = tapOptions.durationMs ?? 0;
    if (!Number.isFinite(durationMs) || durationMs < 0) {
      throw new Error(`Invalid tap durationMs: ${durationMs}`);
    }

    injectTouch({
      action: AndroidMotionEventAction.Down,
      pointerId,
      pointerX,
      pointerY,
      videoWidth,
      videoHeight,
      pressure: 1,
      actionButton: AndroidMotionEventButton.Primary,
      buttons: AndroidMotionEventButton.Primary,
    });

    if (durationMs > 0) {
      const alive = await waitDelay(durationMs);
      if (!alive) return;
    }

    injectTouch({
      action: AndroidMotionEventAction.Up,
      pointerId,
      pointerX,
      pointerY,
      videoWidth,
      videoHeight,
      pressure: 0,
      actionButton: AndroidMotionEventButton.Primary,
      buttons: AndroidMotionEventButton.None,
    });
  }

  async function swipe(
    x1: number,
    y1: number,
    x2: number,
    y2: number,
    screenWidth: number,
    screenHeight: number,
    steps = 10,
    durationMs = 300,
  ): Promise<void> {
    assertControlWritable();
    const videoWidth = assertPositiveDimension("screenWidth", screenWidth);
    const videoHeight = assertPositiveDimension("screenHeight", screenHeight);
    if (!Number.isInteger(steps) || steps < 1 || steps > 500) {
      throw new Error(`Invalid swipe steps: ${steps}`);
    }
    if (!Number.isFinite(durationMs) || durationMs < 0 || durationMs > 60_000) {
      throw new Error(`Invalid swipe durationMs: ${durationMs}`);
    }
    const startX = clampCoord(x1, videoWidth);
    const startY = clampCoord(y1, videoHeight);
    const endX = clampCoord(x2, videoWidth);
    const endY = clampCoord(y2, videoHeight);
    const pointerId = ScrcpyPointerId.Finger;

    injectTouch({
      action: AndroidMotionEventAction.Down,
      pointerId,
      pointerX: startX,
      pointerY: startY,
      videoWidth,
      videoHeight,
      pressure: 1,
      actionButton: AndroidMotionEventButton.Primary,
      buttons: AndroidMotionEventButton.Primary,
    });

    const stepDelay = durationMs / steps;
    for (let i = 1; i <= steps; i++) {
      if (stepDelay > 0) {
        const alive = await waitDelay(stepDelay);
        if (!alive) return;
      } else if (closedState) {
        return;
      }
      const ratio = i / steps;
      const moveX = clampCoord(startX + (endX - startX) * ratio, videoWidth);
      const moveY = clampCoord(startY + (endY - startY) * ratio, videoHeight);
      injectTouch({
        action: AndroidMotionEventAction.Move,
        pointerId,
        pointerX: moveX,
        pointerY: moveY,
        videoWidth,
        videoHeight,
        pressure: 1,
        actionButton: AndroidMotionEventButton.None,
        buttons: AndroidMotionEventButton.Primary,
      });
    }

    if (closedState) return;
    injectTouch({
      action: AndroidMotionEventAction.Up,
      pointerId,
      pointerX: endX,
      pointerY: endY,
      videoWidth,
      videoHeight,
      pressure: 0,
      actionButton: AndroidMotionEventButton.Primary,
      buttons: AndroidMotionEventButton.None,
    });
  }

  function injectKeyCode(
    message: Omit<ScrcpyInjectKeyCodeControlMessage, "type">,
  ): void {
    assertControlWritable();
    sendControl(serializer.injectKeyCode(message));
  }

  function pressKey(
    keyCode: AndroidKeyCode | number,
    metaState: AndroidKeyEventMeta | number = AndroidKeyEventMeta.None,
  ): void {
    assertControlWritable();
    const code = keyCode as AndroidKeyCode;
    const meta = metaState as AndroidKeyEventMeta;
    injectKeyCode({
      action: AndroidKeyEventAction.Down,
      keyCode: code,
      repeat: 0,
      metaState: meta,
    });
    injectKeyCode({
      action: AndroidKeyEventAction.Up,
      keyCode: code,
      repeat: 0,
      metaState: meta,
    });
  }

  function injectText(text: string): void {
    assertControlWritable();
    sendControl(serializer.injectText(text));
  }

  function injectScroll(
    message: Omit<ScrcpyInjectScrollControlMessage, "type">,
  ): void {
    assertControlWritable();
    const bytes = serializer.injectScroll(message);
    if (bytes && bytes.byteLength > 0) {
      sendControl(bytes);
    }
  }

  function backOrScreenOn(action?: AndroidKeyEventAction): void {
    assertControlWritable();
    if (action !== undefined) {
      const bytes = serializer.backOrScreenOn(action);
      if (bytes) sendControl(bytes);
      return;
    }
    const down = serializer.backOrScreenOn(AndroidKeyEventAction.Down);
    if (down) sendControl(down);
    const up = serializer.backOrScreenOn(AndroidKeyEventAction.Up);
    if (up) sendControl(up);
  }

  function setDisplayPower(mode: AndroidScreenPowerMode | boolean): void {
    assertControlWritable();
    const resolved =
      typeof mode === "boolean"
        ? mode
          ? AndroidScreenPowerMode.Normal
          : AndroidScreenPowerMode.Off
        : mode;
    sendControl(serializer.setDisplayPower(resolved));
  }

  function rotateDevice(): void {
    assertControlWritable();
    sendControl(serializer.rotateDevice());
  }

  async function setClipboard(
    contentOrInput: string | ScreenClipboardInput,
    clipOptions?: ScreenClipboardOptions,
  ): Promise<void> {
    assertControlWritable();
    let content: string;
    let opts: ScreenClipboardOptions;
    if (typeof contentOrInput === "string") {
      content = contentOrInput;
      opts = clipOptions ?? {};
    } else if (
      typeof contentOrInput === "object" &&
      contentOrInput !== null &&
      typeof contentOrInput.content === "string"
    ) {
      content = contentOrInput.content;
      opts = contentOrInput;
    } else {
      throw new TypeError("Clipboard content must be a string");
    }

    const sequence = opts.sequence ?? 0n;
    if (sequence < 0n || sequence > 0xffff_ffff_ffff_ffffn) {
      throw new RangeError(`Invalid clipboard sequence: ${sequence.toString()}`);
    }
    const timeoutMs = opts.timeoutMs;
    if (timeoutMs !== undefined && (!Number.isFinite(timeoutMs) || timeoutMs <= 0)) {
      throw new Error(`Invalid clipboard timeoutMs: ${timeoutMs}`);
    }
    if (sequence !== 0n && clipboardAckWaiters.has(sequence)) {
      throw new Error(
        `Clipboard acknowledgement for sequence ${sequence.toString()} is already in flight`,
      );
    }
    const paste = opts.paste ?? false;
    if (setClipboardType === -1) {
      throw new Error("SetClipboard control message is not supported");
    }
    const packet = serializeSetClipboardPacket(
      setClipboardType,
      sequence,
      paste,
      content,
    );
    if (sequence !== 0n) {
      let resolveAck!: () => void;
      let rejectAck!: (err: Error) => void;
      const ackPromise = new Promise<void>((resolve, reject) => {
        resolveAck = resolve;
        rejectAck = reject;
      });
      const timer =
        timeoutMs !== undefined
          ? setTimeout(() => {
              clipboardAckWaiters.delete(sequence);
              rejectAck(
                new Error(
                  `Timed out waiting for clipboard acknowledgement (sequence ${sequence.toString()})`,
                ),
              );
            }, timeoutMs)
          : undefined;
      clipboardAckWaiters.set(sequence, {
        resolve: resolveAck,
        reject: rejectAck,
        timer,
      });
      try {
        sendControl(packet);
      } catch (err) {
        if (timer !== undefined) clearTimeout(timer);
        clipboardAckWaiters.delete(sequence);
        throw err;
      }
      await ackPromise;
      return;
    }
    sendControl(packet);
  }

  function resetVideo(): void {
    assertControlWritable();
    sendControl(serializer.resetVideo());
  }

  function close(code?: number, reason?: string): void {
    if (closedState) return;
    try {
      transport.close(code, reason);
    } finally {
      finalizeClose({ code, reason });
    }
  }

  return {
    options,
    serializer,
    video,
    closed,
    get isClosed() {
      return closedState;
    },
    sendControl,
    injectTouch,
    tap,
    swipe,
    injectKeyCode,
    pressKey,
    injectText,
    injectScroll,
    backOrScreenOn,
    setDisplayPower,
    rotateDevice,
    setClipboard,
    resetVideo,
    close,
  };
}

/** Alias for `createScreenClient`. */
export const attachScreenTransport = createScreenClient;
