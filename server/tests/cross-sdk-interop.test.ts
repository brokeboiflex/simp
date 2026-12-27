import { afterEach, expect, test } from "bun:test";
import { createHash, createHmac } from "node:crypto";
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import * as net from "node:net";
import { homedir, tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { createGateway } from "../src/gateway";
import { devicesFixture, memoryState } from "../../sdk/js/tests/fixtures";
import { createScreenClient } from "@brokeboiflex/simp/screen";
import type { Stores } from "@brokeboiflex/simp";

const REPO_ROOT = resolve(import.meta.dir, "../..");
const PY_SDK_DIR = join(REPO_ROOT, "sdk/python");
const GO_SDK_DIR = join(REPO_ROOT, "sdk/go");
const CLI_BIN = join(REPO_ROOT, "cli/bin/simp.ts");

const UV_BIN =
  Bun.which("uv") ??
  (existsSync(join(homedir(), ".local/bin/uv"))
    ? join(homedir(), ".local/bin/uv")
    : "uv");
const GO_BIN =
  Bun.which("go") ??
  (existsSync("/opt/homebrew/bin/go") ? "/opt/homebrew/bin/go" : "go");

function hasExecutable(bin: string, args: string[]): boolean {
  try {
    const res = Bun.spawnSync([bin, ...args], { stdout: "ignore", stderr: "ignore" });
    return res.exitCode === 0;
  } catch {
    return false;
  }
}

const HAS_UV = hasExecutable(UV_BIN, ["--version"]);
const HAS_GO = hasExecutable(GO_BIN, ["version"]);
const REQUIRE_ALL_SDKS = process.env.SIMP_REQUIRE_ALL_SDKS === "1";

let cachedPyBin: string | null | undefined;
function resolvePythonBin(): string | null {
  if (cachedPyBin !== undefined) return cachedPyBin;
  const venvCandidates = [
    join(PY_SDK_DIR, ".venv/bin/python"),
    join(PY_SDK_DIR, ".venv/Scripts/python.exe"),
  ];
  for (const candidate of venvCandidates) {
    if (existsSync(candidate) && hasExecutable(candidate, ["-c", "import simp, uvicorn"])) {
      cachedPyBin = candidate;
      return cachedPyBin;
    }
  }
  if (!HAS_UV) {
    cachedPyBin = null;
    return null;
  }
  const res = Bun.spawnSync(
    [UV_BIN, "run", "python", "-c", "import sys; print(sys.executable)"],
    { cwd: PY_SDK_DIR, stdout: "pipe", stderr: "pipe" },
  );
  if (res.exitCode === 0) {
    const exe = new TextDecoder().decode(res.stdout).trim();
    if (exe && existsSync(exe)) {
      cachedPyBin = exe;
      return cachedPyBin;
    }
  }
  cachedPyBin = null;
  return null;
}

const HAS_PYTHON = resolvePythonBin() !== null || HAS_UV;
const SKIP_WITHOUT_UV = !HAS_PYTHON && !REQUIRE_ALL_SDKS;
const SKIP_WITHOUT_GO = !HAS_GO && !REQUIRE_ALL_SDKS;

function goEnv(): Record<string, string | undefined> {
  const goDir = GO_BIN.includes("/") ? dirname(GO_BIN) : "";
  const basePath = process.env.PATH ?? "";
  return {
    ...process.env,
    PATH: goDir && !basePath.split(":").includes(goDir) ? `${goDir}:${basePath}` : basePath,
  };
}

const cleanupFns: Array<() => Promise<void> | void> = [];
afterEach(async () => {
  while (cleanupFns.length > 0) {
    const fn = cleanupFns.pop()!;
    try {
      await fn();
    } catch {
      // One cleanup error must never skip killing child gateways, closing sockets, or removing temp dirs.
    }
  }
});

if (REQUIRE_ALL_SDKS) {
  test("SIMP_REQUIRE_ALL_SDKS=1 requires both Python SDK runtime and go (Go SDK)", () => {
    expect(HAS_PYTHON).toBe(true);
    expect(resolvePythonBin()).not.toBeNull();
    expect(HAS_GO).toBe(true);
  });
}

async function terminateProcess(
  proc: { kill: (signal?: number | NodeJS.Signals) => void; exited: Promise<number> },
  graceMs = 2000,
): Promise<void> {
  try {
    proc.kill("SIGTERM");
  } catch {
    // Already exited.
  }
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    await Promise.race([
      proc.exited.catch(() => {}),
      new Promise<void>((res) => {
        timer = setTimeout(() => {
          try {
            proc.kill("SIGKILL");
          } catch {
            // Already exited.
          }
          res();
        }, graceMs);
      }),
    ]);
  } finally {
    if (timer !== undefined) clearTimeout(timer);
  }
  await proc.exited.catch(() => {});
}

async function spawnWithTimeout(
  cmd: string[],
  opts: { cwd?: string; env?: Record<string, string | undefined> },
  timeoutMs = 25_000,
): Promise<{ stdout: string; stderr: string; exitCode: number }> {
  const proc = Bun.spawn(cmd, {
    cwd: opts.cwd ?? REPO_ROOT,
    env: opts.env ?? process.env,
    stdout: "pipe",
    stderr: "pipe",
  });
  let finished = false;
  cleanupFns.push(async () => {
    if (!finished) {
      await terminateProcess(proc);
    }
  });

  const stdoutPromise = new Response(proc.stdout).text();
  const stderrPromise = new Response(proc.stderr).text();
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    const exitCode = await Promise.race([
      proc.exited,
      new Promise<never>((_, rej) => {
        timer = setTimeout(() => {
          try {
            proc.kill("SIGKILL");
          } catch {
            // Ignore already-exited child.
          }
          rej(new Error(`Command timed out after ${timeoutMs}ms: ${cmd.join(" ")}`));
        }, timeoutMs);
      }),
    ]);
    finished = true;
    const [stdout, stderr] = await Promise.all([stdoutPromise, stderrPromise]);
    return { stdout, stderr, exitCode };
  } finally {
    if (timer !== undefined) clearTimeout(timer);
    if (!finished) {
      await terminateProcess(proc);
      finished = true;
    }
  }
}

async function runCliJson(baseUrl: string, secret: string, argv: string[], timeoutMs = 20_000): Promise<any> {
  const { stdout, stderr, exitCode } = await spawnWithTimeout(
    ["bun", CLI_BIN, ...argv],
    {
      cwd: REPO_ROOT,
      env: { ...process.env, SIMP_URL: baseUrl, SERVER_SECRET: secret },
    },
    timeoutMs,
  );
  if (exitCode !== 0) {
    throw new Error(`simp ${argv.join(" ")} exited ${exitCode}: ${stderr || stdout}`);
  }
  return JSON.parse(stdout);
}

async function runPythonScript(code: string, timeoutMs = 25_000): Promise<string> {
  const pyBin = resolvePythonBin();
  if (!pyBin) {
    throw new Error(`Python SDK virtualenv not available (uv=${UV_BIN})`);
  }
  const { stdout, stderr, exitCode } = await spawnWithTimeout(
    [pyBin, "-c", code],
    { cwd: PY_SDK_DIR },
    timeoutMs,
  );
  if (exitCode !== 0) {
    throw new Error(`Python script exited ${exitCode}: ${stderr || stdout}`);
  }
  return stdout;
}

async function runGoScript(source: string, prefix: string, timeoutMs = 30_000): Promise<string> {
  if (!HAS_GO) {
    throw new Error(`go binary not available (${GO_BIN})`);
  }
  const runnerDir = mkdtempSync(join(GO_SDK_DIR, `.tmp-${prefix}-`));
  cleanupFns.push(() => rmSync(runnerDir, { recursive: true, force: true }));
  const mainGo = join(runnerDir, "main.go");
  const binPath = join(runnerDir, "runner");
  writeFileSync(mainGo, source);

  const build = await spawnWithTimeout(
    [GO_BIN, "build", "-o", binPath, mainGo],
    { cwd: GO_SDK_DIR, env: goEnv() },
    timeoutMs,
  );
  if (build.exitCode !== 0) {
    throw new Error(`Go build exited ${build.exitCode}: ${build.stderr || build.stdout}`);
  }

  const { stdout, stderr, exitCode } = await spawnWithTimeout(
    [binPath],
    { cwd: GO_SDK_DIR, env: goEnv() },
    timeoutMs,
  );
  if (exitCode !== 0) {
    throw new Error(`Go script exited ${exitCode}: ${stderr || stdout}`);
  }
  return stdout;
}

async function readFirstLine(stream: ReadableStream<Uint8Array>, timeoutMs = 20_000): Promise<string> {
  const reader = stream.getReader();
  const decoder = new TextDecoder();
  let buf = "";
  const deadline = Date.now() + timeoutMs;
  try {
    while (Date.now() < deadline) {
      let timer: ReturnType<typeof setTimeout> | undefined;
      try {
        const { done, value } = await Promise.race([
          reader.read(),
          new Promise<{ done: true; value: undefined }>((_, rej) => {
            timer = setTimeout(
              () => rej(new Error("Timed out waiting for child gateway startup")),
              Math.max(50, deadline - Date.now()),
            );
          }),
        ]);
        if (done) break;
        buf += decoder.decode(value, { stream: true });
        const nl = buf.indexOf("\n");
        if (nl >= 0) return buf.slice(0, nl).trim();
      } finally {
        if (timer !== undefined) clearTimeout(timer);
      }
    }
    throw new Error(`Gateway exited before printing URL (buffer: ${buf})`);
  } finally {
    reader.releaseLock();
  }
}

async function startPythonGateway(secret: string): Promise<{ baseUrl: string; stop: () => Promise<void> }> {
  const pyBin = resolvePythonBin();
  if (!pyBin) throw new Error(`Python SDK virtualenv not available (uv=${UV_BIN})`);
  const pyScript = `
import asyncio, socket, uvicorn
from simp import GatewayConfig, MemoryStateStore, MemoryStores, FcmConfig, create_gateway

async def main():
    gw = create_gateway(GatewayConfig(
        stores=MemoryStores(),
        state=MemoryStateStore(),
        server_secret=${JSON.stringify(secret)},
        fcm=FcmConfig(project_id="test"),
    ))
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    cfg = uvicorn.Config(gw, host="127.0.0.1", port=port, log_level="error", ws="auto")
    server = uvicorn.Server(cfg)
    task = asyncio.create_task(server.serve(sockets=[sock]))
    while not server.started:
        await asyncio.sleep(0.02)
    print(f"http://127.0.0.1:{port}", flush=True)
    await task

asyncio.run(main())
`;
  const proc = Bun.spawn([pyBin, "-c", pyScript], {
    cwd: PY_SDK_DIR,
    stdout: "pipe",
    stderr: "inherit",
  });
  let baseUrl = "";
  let stopped = false;
  const stop = async () => {
    if (stopped) return;
    stopped = true;
    await terminateProcess(proc);
    if (baseUrl) {
      let stillAlive = false;
      try {
        await fetch(`${baseUrl}/stats`, { signal: AbortSignal.timeout(1500) });
        stillAlive = true;
      } catch {
        // Expected: connection refused once the Python gateway exits.
      }
      if (stillAlive) {
        throw new Error(`Orphaned Python gateway still listening at ${baseUrl} after shutdown`);
      }
    }
  };
  cleanupFns.push(stop);
  baseUrl = await readFirstLine(proc.stdout);
  return { baseUrl, stop };
}

async function startGoGateway(secret: string): Promise<{ baseUrl: string; stop: () => Promise<void> }> {
  if (!HAS_GO) throw new Error(`go binary not available (${GO_BIN})`);
  const runnerDir = mkdtempSync(join(GO_SDK_DIR, ".tmp-interop-gw-"));
  // Push dir removal before process stop so LIFO cleanup stops the compiled binary first.
  cleanupFns.push(() => rmSync(runnerDir, { recursive: true, force: true }));
  const mainGo = join(runnerDir, "main.go");
  const binPath = join(runnerDir, "gateway");
  writeFileSync(
    mainGo,
    `package main

import (
	"fmt"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"

	simp "github.com/brokeboiflex/simp/sdk/go"
	"github.com/brokeboiflex/simp/sdk/go/gateway"
)

func main() {
	gw, err := gateway.New(gateway.Config{
		Stores:       simp.NewMemoryStores(),
		State:        simp.NewMemoryStateStore(),
		ServerSecret: ${JSON.stringify(secret)},
		Fcm:          simp.FcmConfig{ProjectID: "test"},
	})
	if err != nil {
		panic(err)
	}
	defer gw.Close()

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		panic(err)
	}
	srv := &http.Server{Handler: gw}
	defer func() { _ = srv.Close() }()
	go func() { _ = srv.Serve(ln) }()
	fmt.Printf("http://%s\\n", ln.Addr().String())

	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGINT, syscall.SIGTERM)
	<-sig
}
`,
  );

  const build = await spawnWithTimeout(
    [GO_BIN, "build", "-o", binPath, mainGo],
    { cwd: GO_SDK_DIR, env: goEnv() },
    30_000,
  );
  if (build.exitCode !== 0) {
    throw new Error(`Go gateway build exited ${build.exitCode}: ${build.stderr || build.stdout}`);
  }

  const proc = Bun.spawn([binPath], {
    cwd: GO_SDK_DIR,
    env: goEnv(),
    stdout: "pipe",
    stderr: "inherit",
  });

  let baseUrl = "";
  let stopped = false;
  const stop = async () => {
    if (stopped) return;
    stopped = true;
    await terminateProcess(proc);
    if (baseUrl) {
      let stillAlive = false;
      try {
        await fetch(`${baseUrl}/stats`, { signal: AbortSignal.timeout(1500) });
        stillAlive = true;
      } catch {
        // Expected: connection refused once the compiled Go binary exits.
      }
      if (stillAlive) {
        throw new Error(`Orphaned Go gateway still listening at ${baseUrl} after shutdown`);
      }
    }
  };
  cleanupFns.push(stop);

  baseUrl = await readFirstLine(proc.stdout);
  return { baseUrl, stop };
}

function buildScrcpyH264Frames(): Uint8Array[] {
  // 76-byte scrcpy-server-v3.3.3 video header: 64B NUL-padded device name + 4B codec 'h264' + 4B width + 4B height
  const header = new Uint8Array(76);
  const nameBytes = new TextEncoder().encode("SIMP-Interop-Phone");
  header.set(nameBytes.subarray(0, 63), 0);
  const hv = new DataView(header.buffer);
  hv.setUint32(64, 0x68323634, false); // 'h264'
  hv.setUint32(68, 320, false);
  hv.setUint32(72, 640, false);

  // Config packet (SPS/PPS, bit 63 set) + IDR keyframe packet (bit 62 set)
  const spsPps = new Uint8Array([0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1e, 0x00, 0x00, 0x00, 0x01, 0x68, 0xce, 0x3c, 0x80]);
  const cfgPkt = new Uint8Array(12 + spsPps.byteLength);
  const cv = new DataView(cfgPkt.buffer);
  cv.setBigUint64(0, 1n << 63n, false);
  cv.setUint32(8, spsPps.byteLength, false);
  cfgPkt.set(spsPps, 12);

  const idrNal = new Uint8Array([0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x21, 0xa0]);
  const idrPkt = new Uint8Array(12 + idrNal.byteLength);
  const iv = new DataView(idrPkt.buffer);
  iv.setBigUint64(0, (1n << 62n) | 16666n, false);
  iv.setUint32(8, idrNal.byteLength, false);
  idrPkt.set(idrNal, 12);

  const wrapVideo = (payload: Uint8Array) => {
    const out = new Uint8Array(1 + payload.byteLength);
    out[0] = 0x01;
    out.set(payload, 1);
    return out;
  };
  return [wrapVideo(header), wrapVideo(cfgPkt), wrapVideo(idrPkt)];
}

function toBytes(data: unknown): Uint8Array | null {
  if (data instanceof Uint8Array) return data;
  if (data instanceof ArrayBuffer) return new Uint8Array(data);
  if (ArrayBuffer.isView(data)) {
    return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
  }
  return null;
}

/**
 * Attaches a simulated Android phone to any SIMP gateway (JS, Python, or Go),
 * verifying HMAC-SHA256 command signatures and handling `ui.tree`, `data.clipboard.set`,
 * `data.files.push`, `data.files.pull`, `screen.start` (including `0x01` video AND `0x02`
 * `SET_CLIPBOARD` -> `TYPE_ACK_CLIPBOARD` bidirectional control), and `screen.stop`.
 */
async function attachSimulatedPhone(baseUrl: string, deviceId: string, apiKey: string) {
  const apiKeyHash = createHash("sha256").update(apiKey, "utf8").digest("hex");
  const virtualFs = new Map<string, Uint8Array>();
  const screenSockets = new Map<string, WebSocket>();
  const receivedScreenClipboards: Array<{ sequence: bigint; paste: boolean; text: string }> = [];
  const protocolErrors: string[] = [];
  const activeTimers = new Set<ReturnType<typeof setTimeout>>();
  let disposed = false;

  const wsUrl = new URL(`/devices/${deviceId}/socket`, baseUrl).toString().replace(/^http/, "ws");
  const ws = new WebSocket(wsUrl, { headers: { "x-api-key": apiKey } });

  // Register cleanup immediately upon socket creation so any failure/timeout before ready still closes sockets.
  cleanupFns.push(() => {
    disposed = true;
    for (const t of activeTimers) clearTimeout(t);
    activeTimers.clear();
    for (const s of screenSockets.values()) {
      try {
        s.close();
      } catch {
        // Ignore.
      }
    }
    screenSockets.clear();
    try {
      ws.close();
    } catch {
      // Ignore.
    }
  });

  let readySettled = false;
  let readyResolve!: () => void;
  let readyReject!: (err: Error) => void;
  const readyPromise = new Promise<void>((res, rej) => {
    readyResolve = () => {
      if (!readySettled) {
        readySettled = true;
        res();
      }
    };
    readyReject = (err: Error) => {
      if (!readySettled) {
        readySettled = true;
        rej(err);
      }
    };
  });

  ws.addEventListener("error", () => {
    readyReject(new Error("Simulated phone control WebSocket errored before ready"));
  });
  ws.addEventListener("close", (ev) => {
    readyReject(
      new Error(`Simulated phone control WebSocket closed before ready (code=${ev.code}, reason=${ev.reason})`),
    );
  });

  ws.addEventListener("message", async (ev) => {
    if (disposed || typeof ev.data !== "string") return;
    try {
      const msg = JSON.parse(ev.data);
      if (msg.kind === "ready") {
        readyResolve();
        return;
      }
      if (msg.kind !== "command") return;

      // Verify wire HMAC-SHA256 signature using lowercase SHA-256 hex of apiKey.
      // Fail loudly (never report a fake 0000... commandId) if signature verification mismatches.
      const expectedSig = createHmac("sha256", apiKeyHash).update(msg.payload, "ascii").digest("hex");
      if (expectedSig !== msg.signature) {
        const errMsg = `Command HMAC signature mismatch (expected ${expectedSig}, got ${msg.signature})`;
        protocolErrors.push(errMsg);
        try {
          ws.close(1008, "HMAC mismatch");
        } catch {
          // Ignore.
        }
        return;
      }
      const env = JSON.parse(Buffer.from(msg.payload, "base64url").toString("utf8"));

      if (env.type === "ui.tree") {
        ws.send(
          JSON.stringify({
            kind: "result",
            commandId: env.id,
            status: "succeeded",
            result: {
              snapshotId: "snap_interop_1",
              collectedAt: Date.now(),
              screen: { width: 1080, height: 2400, rotation: 0 },
              packageName: "com.android.settings",
              keyboardVisible: false,
              format: env.params.format ?? "compact",
              truncated: false,
              nodeCount: 1,
              elements: [{ id: 1, b: [0, 0, 1080, 2400], txt: "Settings" }],
            },
          }),
        );
        return;
      }

      if (env.type === "data.clipboard.set") {
        ws.send(
          JSON.stringify({
            kind: "result",
            commandId: env.id,
            status: "succeeded",
            result: { updated: true, length: [...String(env.params.text)].length },
          }),
        );
        return;
      }

      if (env.type === "data.files.push") {
        const streamUrl = new URL(`/devices/${deviceId}/streams/${env.params.streamId}`, baseUrl);
        const res = await fetch(streamUrl, {
          method: "GET",
          headers: { "x-api-key": apiKey, Connection: "close" },
        });
        if (!res.ok) {
          ws.send(JSON.stringify({ kind: "result", commandId: env.id, status: "failed", error: `GET stream ${res.status}` }));
          return;
        }
        const bytes = new Uint8Array(await res.arrayBuffer());
        virtualFs.set(env.params.path, bytes);
        const sha256 = createHash("sha256").update(bytes).digest("hex");
        ws.send(
          JSON.stringify({
            kind: "result",
            commandId: env.id,
            status: "succeeded",
            result: {
              path: env.params.path,
              streamId: env.params.streamId,
              size: bytes.byteLength,
              sha256,
              mode: env.params.mode ?? "overwrite",
            },
          }),
        );
        return;
      }

      if (env.type === "data.files.pull") {
        const bytes = virtualFs.get(env.params.path) ?? new TextEncoder().encode("default-interop-payload");
        const sha256 = createHash("sha256").update(bytes).digest("hex");
        const streamUrl = new URL(`/devices/${deviceId}/streams/${env.params.streamId}`, baseUrl);
        const res = await fetch(streamUrl, {
          method: "PUT",
          headers: {
            "x-api-key": apiKey,
            "Content-Type": "application/octet-stream",
            "Content-Length": String(bytes.byteLength),
            Connection: "close",
          },
          body: bytes,
        });
        if (!res.ok) {
          ws.send(JSON.stringify({ kind: "result", commandId: env.id, status: "failed", error: `PUT stream ${res.status}` }));
          return;
        }
        ws.send(
          JSON.stringify({
            kind: "result",
            commandId: env.id,
            status: "succeeded",
            result: {
              path: env.params.path,
              streamId: env.params.streamId,
              size: bytes.byteLength,
              sha256,
            },
          }),
        );
        return;
      }

      if (env.type === "screen.start") {
        const sid = env.params.sessionId as string;
        const scrUrl = new URL(`/devices/${deviceId}/screen/${sid}`, baseUrl).toString().replace(/^http/, "ws");
        const scrWs = new WebSocket(scrUrl, { headers: { "x-api-key": apiKey } });
        scrWs.binaryType = "arraybuffer";
        screenSockets.set(sid, scrWs);

        // Handle consumer -> phone 0x02 control messages (scrcpy SET_CLIPBOARD -> TYPE_ACK_CLIPBOARD).
        scrWs.addEventListener("message", (scrEv) => {
          const frame = toBytes(scrEv.data);
          if (!frame || frame.byteLength < 2 || frame[0] !== 0x02) return;
          const payload = frame.subarray(1);
          // scrcpy ControlMessageType.SET_CLIPBOARD = 9: [1B type=9][8B BE seq][1B paste][4B BE len][UTF-8 text]
          if (payload[0] === 9 && payload.byteLength >= 14) {
            const dv = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
            const sequence = dv.getBigUint64(1, false);
            const paste = payload[9] === 1;
            const textLen = dv.getUint32(10, false);
            if (payload.byteLength >= 14 + textLen) {
              const text = new TextDecoder().decode(payload.subarray(14, 14 + textLen));
              receivedScreenClipboards.push({ sequence, paste, text });
              if (sequence !== 0n) {
                // Reply with 0x02 || DeviceMessage TYPE_ACK_CLIPBOARD (0x01 || 8B BE sequence)
                const ack = new Uint8Array(10);
                ack[0] = 0x02;
                ack[1] = 0x01;
                new DataView(ack.buffer).setBigUint64(2, sequence, false);
                scrWs.send(ack);
              }
            }
          }
        });

        await new Promise<void>((res, rej) => {
          let settled = false;
          let timer: ReturnType<typeof setTimeout> | undefined;
          const finish = (fn: () => void) => {
            if (settled) return;
            settled = true;
            if (timer !== undefined) {
              clearTimeout(timer);
              activeTimers.delete(timer);
            }
            fn();
          };
          timer = setTimeout(() => finish(() => rej(new Error("screen ws open timeout"))), 5000);
          activeTimers.add(timer);
          scrWs.addEventListener("open", () => finish(res), { once: true });
          scrWs.addEventListener("error", () => finish(() => rej(new Error("screen ws failed"))), { once: true });
          scrWs.addEventListener("close", () => finish(() => rej(new Error("screen ws closed before open"))), { once: true });
        });
        if (disposed) return;

        ws.send(
          JSON.stringify({
            kind: "result",
            commandId: env.id,
            status: "succeeded",
            result: { sessionId: sid, codec: "h264", width: 320, height: 640, control: env.params.control ?? true },
          }),
        );
        for (const frame of buildScrcpyH264Frames()) {
          scrWs.send(frame);
        }
        return;
      }

      if (env.type === "screen.stop") {
        const sid = env.params.sessionId as string;
        try {
          screenSockets.get(sid)?.close(1000, "Stopped");
        } catch {
          // Ignore.
        }
        screenSockets.delete(sid);
        ws.send(
          JSON.stringify({
            kind: "result",
            commandId: env.id,
            status: "succeeded",
            result: { sessionId: sid, stopped: true },
          }),
        );
      }
    } catch (err) {
      if (!disposed) {
        protocolErrors.push(err instanceof Error ? err.message : String(err));
      }
    }
  });

  // Bounded open + ready handshake wait (5s total).
  let handshakeTimer: ReturnType<typeof setTimeout> | undefined;
  try {
    await Promise.race([
      (async () => {
        await new Promise<void>((res, rej) => {
          ws.addEventListener("open", () => res(), { once: true });
          ws.addEventListener("error", () => rej(new Error("control ws upgrade failed")), { once: true });
          ws.addEventListener(
            "close",
            (ev) => rej(new Error(`control ws closed before open (code=${ev.code})`)),
            { once: true },
          );
        });
        ws.send(
          JSON.stringify({
            kind: "hello",
            capabilities: ["sms", "voice", "notifications", "signals", "ui", "screen", "data"],
            health: { ui: { enabled: true, status: "ready" }, screen: { enabled: true, status: "ready" }, data: { enabled: true, status: "ready" } },
          }),
        );
        await readyPromise;
      })(),
      new Promise<never>((_, rej) => {
        handshakeTimer = setTimeout(() => rej(new Error("Timed out waiting for phone WebSocket handshake")), 5000);
      }),
    ]);
  } finally {
    if (handshakeTimer !== undefined) clearTimeout(handshakeTimer);
  }

  return { virtualFs, receivedScreenClipboards, protocolErrors };
}

async function exerciseJsScreenBidirectional(
  baseUrl: string,
  secret: string,
  deviceId: string,
  clipboardText: string,
  sequence = 77n,
): Promise<void> {
  const sessionId = `js_scr_${crypto.randomUUID().replace(/-/g, "").slice(0, 16)}`;
  const startRes = await fetch(`${baseUrl}/devices/${deviceId}/commands`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-server-secret": secret },
    body: JSON.stringify({
      type: "screen.start",
      params: { sessionId, codec: "h264", control: true },
      idempotencyKey: `screen.start:${sessionId}`,
    }),
  });
  expect(startRes.status).toBe(202);

  const scrUrl = new URL(`/devices/${deviceId}/screen/${sessionId}`, baseUrl).toString().replace(/^http/, "ws");
  const consumerWs = new WebSocket(scrUrl, { headers: { "x-server-secret": secret } });
  cleanupFns.push(() => {
    try {
      consumerWs.close();
    } catch {
      // Ignore.
    }
  });

  const ackedSequences: bigint[] = [];
  const screenClient = createScreenClient(consumerWs, {
    control: true,
    onParsedDeviceMessage: (msg) => {
      if (msg.type === "ack_clipboard") ackedSequences.push(msg.sequence);
    },
  });
  cleanupFns.push(() => screenClient.close(1000, "test-cleanup"));

  await new Promise<void>((res, rej) => {
    let timer: ReturnType<typeof setTimeout> | undefined;
    const done = (fn: () => void) => {
      if (timer !== undefined) clearTimeout(timer);
      fn();
    };
    timer = setTimeout(() => done(() => rej(new Error("consumer screen ws open timeout"))), 5000);
    consumerWs.addEventListener("open", () => done(res), { once: true });
    consumerWs.addEventListener("error", () => done(() => rej(new Error("consumer screen ws error"))), { once: true });
  });

  const video = await screenClient.video;
  expect(video.codec).toBe("h264");
  expect(video.width).toBe(320);
  expect(video.height).toBe(640);
  expect(video.deviceName).toBe("SIMP-Interop-Phone");

  const reader = video.packets.getReader();
  const pkt1 = await reader.read();
  const pkt2 = await reader.read();
  expect(pkt1.done).toBe(false);
  expect(pkt2.done).toBe(false);
  reader.releaseLock();

  // Bidirectional 0x02 control: send SET_CLIPBOARD with seq=77 and await TYPE_ACK_CLIPBOARD(77).
  await screenClient.setClipboard(clipboardText, { sequence, timeoutMs: 5000 });
  expect(ackedSequences).toContain(sequence);

  const stopRes = await fetch(`${baseUrl}/devices/${deviceId}/commands`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-server-secret": secret },
    body: JSON.stringify({
      type: "screen.stop",
      params: { sessionId },
      idempotencyKey: `screen.stop:${sessionId}`,
    }),
  });
  expect(stopRes.status).toBe(202);
  screenClient.close(1000, "done");
}

// ============================================================================
// 1. Live Python ASGI Gateway (sdk/python) <- JS CLI + JS ScreenClient + Go Client + Go ScreenClient
// ============================================================================
test.skipIf(SKIP_WITHOUT_UV)("cross-SDK: JS CLI, JS ScreenClient, Go Client & Go ScreenClient interoperate with live Python ASGI gateway (sdk/python)", async () => {
  const secret = "interop-py-secret";
  const tmp = mkdtempSync(join(tmpdir(), "simp-interop-py-"));
  cleanupFns.push(() => rmSync(tmp, { recursive: true, force: true }));

  const pyGw = await startPythonGateway(secret);
  const baseUrl = pyGw.baseUrl;
  const enrolled = await runCliJson(baseUrl, secret, [
    "enroll",
    "--scopes", "sms",
    "--scopes", "ui",
    "--scopes", "screen",
    "--scopes", "data",
  ]);
  expect(enrolled.token).toBeString();
  expect(enrolled.setupLink).toContain("simp://setup?");

  const regRes = await fetch(`${baseUrl}/api/v1/sender/devices`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-enrollment-token": enrolled.token },
    body: JSON.stringify({ fcmToken: "fake-fcm-token", model: "InteropPhone" }),
  });
  expect(regRes.status).toBe(201);
  const regBody: any = await regRes.json();
  const deviceId = regBody.data.id as string;
  const apiKey = regBody.data.apiKey as string;

  const phone = await attachSimulatedPhone(baseUrl, deviceId, apiKey);

  // 1a. JS CLI -> Python Gateway: ui.tree, files.push/pull, screen.record
  const treeOut = await runCliJson(baseUrl, secret, [
    "ui", "tree", deviceId, "--idempotency-key", "interop-py-tree-1", "--wait-ms", "5000",
  ]);
  expect(treeOut.status).toBe("succeeded");
  expect(treeOut.result.snapshotId).toBe("snap_interop_1");

  const srcFile = join(tmp, "payload.bin");
  const pulledFile = join(tmp, "pulled.bin");
  const rawPayload = new Uint8Array(4096);
  for (let i = 0; i < rawPayload.length; i++) rawPayload[i] = (i * 31 + 7) & 0xff;
  writeFileSync(srcFile, rawPayload);

  const pushOut = await runCliJson(baseUrl, secret, [
    "files", "push", deviceId, "--in", srcFile, "--path", "/sdcard/interop.bin", "--idempotency-key", "interop-py-push-1",
  ]);
  expect(pushOut.status).toBe("succeeded");
  expect(pushOut.result.size).toBe(4096);

  const pullOut = await runCliJson(baseUrl, secret, [
    "files", "pull", deviceId, "--path", "/sdcard/interop.bin", "--out", pulledFile, "--idempotency-key", "interop-py-pull-1",
  ]);
  expect(pullOut.bytes).toBe(4096);
  expect(new Uint8Array(readFileSync(pulledFile))).toEqual(rawPayload);

  const h264Out = join(tmp, "clip.h264");
  const recOut = await runCliJson(baseUrl, secret, [
    "screen", "record", deviceId, "--out", h264Out, "--duration-ms", "600",
  ]);
  expect(recOut.codec).toBe("h264");
  expect(recOut.width).toBe(320);
  expect(recOut.height).toBe(640);
  expect(recOut.frames).toBeGreaterThanOrEqual(1);
  expect(readFileSync(h264Out).byteLength).toBeGreaterThan(16);

  // 1b. JS @brokeboiflex/simp/screen -> Python Gateway: 0x01 video + 0x02 setClipboard(seq=77) + TYPE_ACK_CLIPBOARD
  await exerciseJsScreenBidirectional(baseUrl, secret, deviceId, "js-screen-on-py", 77n);
  expect(phone.receivedScreenClipboards.some((c) => c.sequence === 77n && c.text === "js-screen-on-py")).toBe(true);

  // 1c. Go client.Client + sdk/go/screen.ScreenClient -> Python ASGI Gateway
  if (HAS_GO || REQUIRE_ALL_SDKS) {
    const goPushSrc = join(tmp, "go-to-py-push.bin");
    const goPullDst = join(tmp, "go-to-py-pull.bin");
    const goPayload = new Uint8Array(3072);
    for (let i = 0; i < goPayload.length; i++) goPayload[i] = (i * 17 + 13) & 0xff;
    writeFileSync(goPushSrc, goPayload);
    const goExpectedSha = createHash("sha256").update(goPayload).digest("hex");

    await runGoScript(
      `package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"os"
	"time"

	simp "github.com/brokeboiflex/simp/sdk/go"
	"github.com/brokeboiflex/simp/sdk/go/client"
	"github.com/brokeboiflex/simp/sdk/go/screen"
)

func main() {
	c, err := client.New(client.Options{
		URL:    ${JSON.stringify(baseUrl)},
		Secret: ${JSON.stringify(secret)},
	})
	if err != nil {
		panic(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	// Enrollment + command execution against Python ASGI gateway
	enrolled, err := c.Enroll(ctx, []simp.Scope{simp.ScopeSMS, simp.ScopeData})
	if err != nil || enrolled.Token == "" {
		panic(fmt.Sprintf("enroll failed: %v", err))
	}
	rec, err := c.UITree(ctx, ${JSON.stringify(deviceId)}, map[string]any{}, "go-on-py-tree-1", 5*time.Second)
	if err != nil || rec.Status != "succeeded" {
		panic(fmt.Sprintf("ui.tree failed: %v %+v", err, rec))
	}

	// FilesPush + FilesPull SHA-256 round-trip
	pushed, err := c.FilesPush(ctx, ${JSON.stringify(deviceId)}, client.FilesPushInput{
		InPath:         ${JSON.stringify(goPushSrc)},
		RemotePath:     "/sdcard/go-on-py.bin",
		IdempotencyKey: "go-on-py-push-1",
		WaitTimeout:    10 * time.Second,
	})
	if err != nil || pushed.Status != "succeeded" {
		panic(fmt.Sprintf("files.push failed: %v", err))
	}
	pulled, err := c.FilesPull(ctx, ${JSON.stringify(deviceId)}, client.FilesPullInput{
		RemotePath:     "/sdcard/go-on-py.bin",
		OutPath:        ${JSON.stringify(goPullDst)},
		IdempotencyKey: "go-on-py-pull-1",
		WaitTimeout:    10 * time.Second,
	})
	if err != nil || pulled.Bytes != ${goPayload.byteLength} {
		panic(fmt.Sprintf("files.pull failed: %v %+v", err, pulled))
	}
	gotBytes, err := os.ReadFile(${JSON.stringify(goPullDst)})
	if err != nil {
		panic(err)
	}
	sum := sha256.Sum256(gotBytes)
	if hex.EncodeToString(sum[:]) != ${JSON.stringify(goExpectedSha)} {
		panic("SHA-256 mismatch on Go -> Python -> Phone -> Python -> Go FilesPull")
	}

	// Bidirectional screen (0x01 video + 0x02 setClipboard seq=77 + TYPE_ACK_CLIPBOARD)
	_, sid, err := c.ScreenStart(ctx, ${JSON.stringify(deviceId)}, map[string]any{"codec": "h264", "control": true}, "go-on-py-scr-1", 5*time.Second)
	if err != nil {
		panic(fmt.Sprintf("screen.start failed: %v", err))
	}
	sc, err := c.ScreenConnect(ctx, ${JSON.stringify(deviceId)}, sid, screen.ClientOptions{})
	if err != nil {
		panic(fmt.Sprintf("screen.connect failed: %v", err))
	}
	defer sc.Close(1000, "done")
	meta, pkts, err := sc.WaitVideo(ctx)
	if err != nil || meta.Codec != "h264" || meta.Width != 320 || meta.Height != 640 {
		panic(fmt.Sprintf("wait video failed: %v %+v", err, meta))
	}
	select {
	case pkt := <-pkts:
		if len(pkt.Data) == 0 {
			panic("empty video packet")
		}
	case <-ctx.Done():
		panic("timed out waiting for video packet")
	}
	if err := sc.SetClipboard(ctx, "go-screen-on-py", false, 77); err != nil {
		panic(fmt.Sprintf("SetClipboard ack failed: %v", err))
	}
	if _, err := c.ScreenStop(ctx, ${JSON.stringify(deviceId)}, sid, "go-on-py-scr-stop-1", 5*time.Second); err != nil {
		panic(fmt.Sprintf("screen.stop failed: %v", err))
	}
}
`,
      "go-on-py",
    );
    expect(new Uint8Array(readFileSync(goPullDst))).toEqual(goPayload);
    expect(phone.receivedScreenClipboards.some((c) => c.sequence === 77n && c.text === "go-screen-on-py")).toBe(true);
  }

  expect(phone.protocolErrors).toEqual([]);
  await pyGw.stop();
  await expect(fetch(`${baseUrl}/stats`, { signal: AbortSignal.timeout(1500) })).rejects.toThrow();
}, 45_000);

// ============================================================================
// 2. Live Go Gateway (sdk/go) <- JS CLI + JS ScreenClient + Python Client + Python ScreenClient
// ============================================================================
test.skipIf(SKIP_WITHOUT_GO)("cross-SDK: JS CLI, JS ScreenClient, Python Client & Python ScreenClient interoperate with live Go gateway (sdk/go)", async () => {
  const secret = "interop-go-secret";
  const tmp = mkdtempSync(join(tmpdir(), "simp-interop-go-"));
  cleanupFns.push(() => rmSync(tmp, { recursive: true, force: true }));

  const goGw = await startGoGateway(secret);
  const baseUrl = goGw.baseUrl;
  const enrolled = await runCliJson(baseUrl, secret, [
    "enroll",
    "--scopes", "sms",
    "--scopes", "ui",
    "--scopes", "screen",
    "--scopes", "data",
  ]);

  const regRes = await fetch(`${baseUrl}/gateway/devices`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-enrollment-token": enrolled.token },
    body: JSON.stringify({ fcmToken: "fake-fcm-token", model: "GoInteropPhone" }),
  });
  expect(regRes.status).toBe(201);
  const regBody: any = await regRes.json();
  const deviceId = regBody.data.id as string;
  const apiKey = regBody.data.apiKey as string;

  const phone = await attachSimulatedPhone(baseUrl, deviceId, apiKey);

  // 2a. JS CLI -> Go Gateway -> Phone
  const srcFile = join(tmp, "go-payload.bin");
  const pulledFile = join(tmp, "go-pulled.bin");
  const rawPayload = new TextEncoder().encode("Cross-SDK payload TS -> Go -> Phone -> Go -> TS!\n".repeat(64));
  writeFileSync(srcFile, rawPayload);

  const pushOut = await runCliJson(baseUrl, secret, [
    "files", "push", deviceId, "--in", srcFile, "--path", "/sdcard/go-interop.txt", "--idempotency-key", "interop-go-push-1",
  ]);
  expect(pushOut.status).toBe("succeeded");

  const pullOut = await runCliJson(baseUrl, secret, [
    "files", "pull", deviceId, "--path", "/sdcard/go-interop.txt", "--out", pulledFile, "--idempotency-key", "interop-go-pull-1",
  ]);
  expect(pullOut.bytes).toBe(rawPayload.byteLength);
  expect(new Uint8Array(readFileSync(pulledFile))).toEqual(rawPayload);

  const h264Out = join(tmp, "go-clip.h264");
  const recOut = await runCliJson(baseUrl, secret, [
    "screen", "record", deviceId, "--out", h264Out, "--duration-ms", "600",
  ]);
  expect(recOut.codec).toBe("h264");
  expect(recOut.frames).toBeGreaterThanOrEqual(1);

  // 2b. JS @brokeboiflex/simp/screen -> Go Gateway: 0x01 video + 0x02 setClipboard(seq=77) + TYPE_ACK_CLIPBOARD
  await exerciseJsScreenBidirectional(baseUrl, secret, deviceId, "js-screen-on-go", 77n);
  expect(phone.receivedScreenClipboards.some((c) => c.sequence === 77n && c.text === "js-screen-on-go")).toBe(true);

  // 2c. Python AsyncSimpClient + simp.screen.ScreenClient -> Go Gateway -> Phone
  if (HAS_PYTHON || REQUIRE_ALL_SDKS) {
    const pyPulled = join(tmp, "py-from-go.txt");
    await runPythonScript(`
import asyncio, json
from simp import AsyncSimpClient

async def main():
    async with AsyncSimpClient(${JSON.stringify(baseUrl)}, server_secret=${JSON.stringify(secret)}) as client:
        caps = await client.get_capabilities(${JSON.stringify(deviceId)})
        assert caps["online"] is True
        clip = await client.clipboard_set(${JSON.stringify(deviceId)}, "Hello Go from Python 🚀", idempotency_key="py-to-go-clip-1", wait_ms=5000)
        assert clip["status"] == "succeeded" and clip["result"]["length"] == 22
        pulled = await client.files_pull(${JSON.stringify(deviceId)}, "/sdcard/go-interop.txt", ${JSON.stringify(pyPulled)}, idempotency_key="py-to-go-pull-1")
        assert pulled["bytes"] == ${rawPayload.byteLength}

        # Bidirectional screen (0x01 video + 0x02 set_clipboard seq=77 + TYPE_ACK_CLIPBOARD)
        started = await client.screen_start(${JSON.stringify(deviceId)}, codec="h264", control=True, wait_ms=5000)
        sid = started["sessionId"]
        async with await client.screen_connect(${JSON.stringify(deviceId)}, sid, control=True) as sc:
            meta = await sc.wait_video_metadata(timeout_s=5.0)
            assert meta.codec == "h264" and meta.width == 320 and meta.height == 640
            pkt = await asyncio.wait_for(sc.next_packet(), timeout=5.0)
            assert pkt is not None and len(pkt.data) > 0
            await sc.set_clipboard("py-screen-on-go", sequence=77, timeout_ms=5000)
        await client.screen_stop(${JSON.stringify(deviceId)}, sid, wait_ms=5000)

asyncio.run(main())
`);
    expect(new Uint8Array(readFileSync(pyPulled))).toEqual(rawPayload);
    expect(phone.receivedScreenClipboards.some((c) => c.sequence === 77n && c.text === "py-screen-on-go")).toBe(true);
  }

  expect(phone.protocolErrors).toEqual([]);
  await goGw.stop();
  await expect(fetch(`${baseUrl}/stats`, { signal: AbortSignal.timeout(1500) })).rejects.toThrow();
}, 45_000);

// ============================================================================
// 3. Live TypeScript Bun Gateway (sdk/js) <- Python Client/ScreenClient + Go Client/ScreenClient
// ============================================================================
test.skipIf(SKIP_WITHOUT_UV || SKIP_WITHOUT_GO)("cross-SDK: Python & Go typed clients + ScreenClients interoperate with live TypeScript Bun gateway (sdk/js)", async () => {
  const secret = "interop-js-secret";
  const tmp = mkdtempSync(join(tmpdir(), "simp-interop-js-"));
  cleanupFns.push(() => rmSync(tmp, { recursive: true, force: true }));

  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  await gateway.control.grant(f.id, ["sms", "ui", "screen", "data"]);
  const server = Bun.serve({ port: 0, hostname: "127.0.0.1", fetch: gateway.fetch, websocket: gateway.websocket });
  cleanupFns.push(() => {
    gateway.stop();
    void server.stop(true);
  });

  const baseUrl = server.url.toString();
  const phone = await attachSimulatedPhone(baseUrl, f.id, f.key);
  const sampleBytes = new TextEncoder().encode("Payload stored via Python & pulled via Go through Bun gateway!");
  const srcPath = join(tmp, "py-push.bin");
  const goOutPath = join(tmp, "go-pull.bin");
  writeFileSync(srcPath, sampleBytes);

  // 3a. Python client + ScreenClient -> JS Bun gateway
  await runPythonScript(`
import asyncio
from simp import AsyncSimpClient

async def main():
    async with AsyncSimpClient(${JSON.stringify(baseUrl)}, server_secret=${JSON.stringify(secret)}) as client:
        tree = await client.ui_tree(${JSON.stringify(f.id)}, idempotency_key="py-on-js-tree-1", wait_ms=5000)
        assert tree["status"] == "succeeded" and tree["result"]["snapshotId"] == "snap_interop_1"
        pushed = await client.files_push(${JSON.stringify(f.id)}, ${JSON.stringify(srcPath)}, "/sdcard/shared.bin", idempotency_key="py-on-js-push-1")
        assert pushed["status"] == "succeeded"

        started = await client.screen_start(${JSON.stringify(f.id)}, codec="h264", control=True, wait_ms=5000)
        sid = started["sessionId"]
        async with await client.screen_connect(${JSON.stringify(f.id)}, sid, control=True) as sc:
            meta = await sc.wait_video_metadata(timeout_s=5.0)
            assert meta.codec == "h264" and meta.width == 320 and meta.height == 640
            pkt = await asyncio.wait_for(sc.next_packet(), timeout=5.0)
            assert pkt is not None and len(pkt.data) > 0
            await sc.set_clipboard("py-screen-on-js", sequence=77, timeout_ms=5000)
        await client.screen_stop(${JSON.stringify(f.id)}, sid, wait_ms=5000)

asyncio.run(main())
`);
  expect(phone.virtualFs.get("/sdcard/shared.bin")).toEqual(sampleBytes);
  expect(phone.receivedScreenClipboards.some((c) => c.sequence === 77n && c.text === "py-screen-on-js")).toBe(true);

  // 3b. Go client + ScreenClient -> JS Bun gateway
  await runGoScript(
    `package main

import (
	"context"
	"fmt"
	"time"

	"github.com/brokeboiflex/simp/sdk/go/client"
	"github.com/brokeboiflex/simp/sdk/go/screen"
)

func main() {
	c, err := client.New(client.Options{
		URL:    ${JSON.stringify(baseUrl)},
		Secret: ${JSON.stringify(secret)},
	})
	if err != nil {
		panic(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	rec, err := c.UITree(ctx, ${JSON.stringify(f.id)}, map[string]any{}, "go-on-js-tree-1", 5*time.Second)
	if err != nil || rec.Status != "succeeded" {
		panic(fmt.Sprintf("ui.tree failed: %v %+v", err, rec))
	}
	pulled, err := c.FilesPull(ctx, ${JSON.stringify(f.id)}, client.FilesPullInput{
		RemotePath:     "/sdcard/shared.bin",
		OutPath:        ${JSON.stringify(goOutPath)},
		IdempotencyKey: "go-on-js-pull-1",
		WaitTimeout:    10 * time.Second,
	})
	if err != nil || pulled.Bytes != ${sampleBytes.byteLength} {
		panic(fmt.Sprintf("files.pull failed: %v %+v", err, pulled))
	}

	_, sid, err := c.ScreenStart(ctx, ${JSON.stringify(f.id)}, map[string]any{"codec": "h264", "control": true}, "go-on-js-scr-1", 5*time.Second)
	if err != nil {
		panic(fmt.Sprintf("screen.start failed: %v", err))
	}
	sc, err := c.ScreenConnect(ctx, ${JSON.stringify(f.id)}, sid, screen.ClientOptions{})
	if err != nil {
		panic(fmt.Sprintf("screen.connect failed: %v", err))
	}
	defer sc.Close(1000, "done")
	meta, pkts, err := sc.WaitVideo(ctx)
	if err != nil || meta.Codec != "h264" || meta.Width != 320 || meta.Height != 640 {
		panic(fmt.Sprintf("wait video failed: %v %+v", err, meta))
	}
	select {
	case pkt := <-pkts:
		if len(pkt.Data) == 0 {
			panic("empty video packet")
		}
	case <-ctx.Done():
		panic("timed out waiting for video packet")
	}
	if err := sc.SetClipboard(ctx, "go-screen-on-js", false, 77); err != nil {
		panic(fmt.Sprintf("SetClipboard ack failed: %v", err))
	}
	if _, err := c.ScreenStop(ctx, ${JSON.stringify(f.id)}, sid, "go-on-js-scr-stop-1", 5*time.Second); err != nil {
		panic(fmt.Sprintf("screen.stop failed: %v", err))
	}
}
`,
    "goclient-on-js",
  );
  expect(new Uint8Array(readFileSync(goOutPath))).toEqual(sampleBytes);
  expect(phone.receivedScreenClipboards.some((c) => c.sequence === 77n && c.text === "go-screen-on-js")).toBe(true);
  expect(phone.protocolErrors).toEqual([]);
}, 45_000);

// ============================================================================
// 4. Cross-SDK Command Signature, Canonical JSON & Webhook HMAC Parity
// ============================================================================
test.skipIf(SKIP_WITHOUT_UV || SKIP_WITHOUT_GO)("cross-SDK: command HMAC signatures, canonical JSON (HTML/Unicode/nested keys) & webhook X-Anytech-Signature parity across JS, Python & Go", async () => {
  const specialText = '<tag>&"quote"—Żółć 🚀';
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: "sig-parity-secret",
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  await gateway.control.grant(f.id, ["sms", "ui", "data"]);
  const apiKeyHash = createHash("sha256").update(f.key, "utf8").digest("hex");

  // JS signs a command containing special HTML/Unicode chars and nested out-of-order object keys.
  const submitted = await gateway.control.submit(f.id, {
    type: "data.contacts.upsert",
    params: {
      displayName: specialText,
      phones: [{ number: "+15550199", type: "mobile" }],
      emails: [{ address: "interop@example.com", type: "work" }],
    },
    idempotencyKey: "sig-parity-js-1",
  });
  const pending = await gateway.control.pending(f.id);
  expect(pending.length).toBe(1);
  const jsDelivery = pending[0];

  // Webhook X-Anytech-Signature parity payload with special HTML/Unicode chars.
  const webhookSecret = "whsec_cross_sdk_parity_2026";
  const webhookBody = JSON.stringify({
    event: "notifications.posted",
    deviceId: f.id,
    data: { title: specialText, nested: { b: 2, a: 1 } },
  });
  const jsWebhookSig = createHmac("sha256", webhookSecret).update(webhookBody, "utf8").digest("hex");

  // Python verifies JS delivery + webhook signature, and produces Python-signed delivery + webhook signature.
  const pyOutRaw = await runPythonScript(`
import json
from simp import sign_command_envelope, verify_command_delivery
from simp.webhooks import sign_webhook_payload, verify_webhook_signature

special = ${JSON.stringify(specialText)}
api_key_hash = ${JSON.stringify(apiKeyHash)}
js_delivery = ${JSON.stringify(jsDelivery)}

decoded = verify_command_delivery(js_delivery, api_key_hash)
assert decoded["id"] == ${JSON.stringify(submitted.id)}
assert decoded["params"]["displayName"] == special
assert decoded["params"]["phones"][0]["number"] == "+15550199"

# Tampered signature must fail verification
try:
    verify_command_delivery({**js_delivery, "signature": "0" * 64}, api_key_hash)
    raise AssertionError("expected tampered signature failure")
except ValueError:
    pass

# Python signs a command with special HTML/Unicode + nested keys
py_env = {
    "version": 1,
    "id": "11111111-2222-4333-8444-555555555555",
    "deviceId": ${JSON.stringify(f.id)},
    "type": "data.contacts.upsert",
    "scope": "data",
    "params": {
        "phones": [{"type": "mobile", "number": "+15550199"}],
        "emails": [{"type": "work", "address": "interop@example.com"}],
        "displayName": special,
    },
    "idempotencyKey": "sig-parity-py-1",
    "createdAt": 1700000000000,
    "expiresAt": 1700000060000,
}
py_delivery = sign_command_envelope(py_env, api_key_hash)

# Webhook HMAC parity
wh_secret = ${JSON.stringify(webhookSecret)}
wh_body = ${JSON.stringify(webhookBody)}
js_wh_sig = ${JSON.stringify(jsWebhookSig)}
assert verify_webhook_signature(wh_secret, wh_body, js_wh_sig) is True
assert verify_webhook_signature(wh_secret, wh_body + " ", js_wh_sig) is False
assert verify_webhook_signature("wrong-secret", wh_body, js_wh_sig) is False
py_wh_sig = sign_webhook_payload(wh_secret, wh_body)
assert py_wh_sig == js_wh_sig

print(json.dumps({"pyDelivery": py_delivery, "pyWebhookSig": py_wh_sig}))
`);
  const pyOut = JSON.parse(pyOutRaw.trim());
  const pyDelivery = pyOut.pyDelivery as { kind: string; payload: string; signature: string };
  expect(pyOut.pyWebhookSig).toBe(jsWebhookSig);

  // Verify Python delivery in JS
  const jsVerifyPySig = createHmac("sha256", apiKeyHash).update(pyDelivery.payload, "ascii").digest("hex");
  expect(jsVerifyPySig).toBe(pyDelivery.signature);
  const decodedPyInJs = JSON.parse(Buffer.from(pyDelivery.payload, "base64url").toString("utf8"));
  expect(decodedPyInJs.params.displayName).toBe(specialText);

  // Go verifies JS & Python deliveries + webhook signature, and produces Go-signed delivery + webhook signature.
  const goOutRaw = await runGoScript(
    `package main

import (
	"encoding/json"
	"fmt"

	simp "github.com/brokeboiflex/simp/sdk/go"
)

func main() {
	special := ${JSON.stringify(specialText)}
	apiKeyHash := ${JSON.stringify(apiKeyHash)}

	// 1. Verify JS delivery in Go
	var jsDel simp.CommandDelivery
	if err := json.Unmarshal([]byte(${JSON.stringify(JSON.stringify(jsDelivery))}), &jsDel); err != nil {
		panic(err)
	}
	jsCmd, err := simp.VerifyCommandDelivery(jsDel, apiKeyHash)
	if err != nil {
		panic(fmt.Sprintf("Go failed to verify JS delivery: %v", err))
	}
	if jsCmd.Params["displayName"] != special {
		panic(fmt.Sprintf("JS displayName mismatch: %q", jsCmd.Params["displayName"]))
	}

	// 2. Verify Python delivery in Go
	var pyDel simp.CommandDelivery
	if err := json.Unmarshal([]byte(${JSON.stringify(JSON.stringify(pyDelivery))}), &pyDel); err != nil {
		panic(err)
	}
	pyCmd, err := simp.VerifyCommandDelivery(pyDel, apiKeyHash)
	if err != nil {
		panic(fmt.Sprintf("Go failed to verify Python delivery: %v", err))
	}
	if pyCmd.Params["displayName"] != special {
		panic(fmt.Sprintf("Python displayName mismatch: %q", pyCmd.Params["displayName"]))
	}

	// 3. CanonicalJSON key-order independence with HTML/Unicode chars
	c1 := simp.CanonicalJSON(map[string]any{
		"displayName": special,
		"phones":      []any{map[string]any{"number": "+15550199", "type": "mobile"}},
	})
	c2 := simp.CanonicalJSON(map[string]any{
		"phones":      []any{map[string]any{"type": "mobile", "number": "+15550199"}},
		"displayName": special,
	})
	if c1 != c2 {
		panic(fmt.Sprintf("CanonicalJSON order mismatch: %s vs %s", c1, c2))
	}

	// 4. Go signs a command containing special HTML/Unicode chars
	goCmd := simp.Command{
		Version:  1,
		ID:       "22222222-3333-4444-8555-666666666666",
		DeviceID: ${JSON.stringify(f.id)},
		Type:     "data.contacts.upsert",
		Scope:    simp.ScopeData,
		Params: map[string]any{
			"displayName": special,
			"phones":      []any{map[string]any{"number": "+15550199", "type": "mobile"}},
		},
		IdempotencyKey: "sig-parity-go-1",
		CreatedAt:      1700000000000,
		ExpiresAt:      1700000060000,
	}
	goDel, err := simp.SignCommandDelivery(goCmd, apiKeyHash)
	if err != nil {
		panic(err)
	}

	// 5. Webhook X-Anytech-Signature parity
	whSecret := ${JSON.stringify(webhookSecret)}
	whBody := []byte(${JSON.stringify(webhookBody)})
	jsSig := ${JSON.stringify(jsWebhookSig)}
	if !simp.VerifyWebhookSignature(whSecret, whBody, jsSig) {
		panic("Go failed to verify JS/Python webhook signature")
	}
	if simp.VerifyWebhookSignature(whSecret, append(whBody, ' '), jsSig) {
		panic("Go accepted tampered webhook body")
	}
	if simp.VerifyWebhookSignature("wrong-secret", whBody, jsSig) {
		panic("Go accepted wrong webhook secret")
	}
	goSig := simp.ComputeWebhookSignature(whSecret, whBody)
	if goSig != jsSig {
		panic(fmt.Sprintf("Go webhook signature mismatch: %s vs %s", goSig, jsSig))
	}

	out, _ := json.Marshal(map[string]any{"goDelivery": goDel, "goWebhookSig": goSig})
	fmt.Println(string(out))
}
`,
    "sig-parity-go",
  );
  const goOut = JSON.parse(goOutRaw.trim());
  const goDelivery = goOut.goDelivery as { kind: string; payload: string; signature: string };
  expect(goOut.goWebhookSig).toBe(jsWebhookSig);

  // Verify Go delivery in JS AND in Python!
  const jsVerifyGoSig = createHmac("sha256", apiKeyHash).update(goDelivery.payload, "ascii").digest("hex");
  expect(jsVerifyGoSig).toBe(goDelivery.signature);
  const decodedGoInJs = JSON.parse(Buffer.from(goDelivery.payload, "base64url").toString("utf8"));
  expect(decodedGoInJs.params.displayName).toBe(specialText);

  await runPythonScript(`
from simp import verify_command_delivery
decoded = verify_command_delivery(${JSON.stringify(goDelivery)}, ${JSON.stringify(apiKeyHash)})
assert decoded["id"] == "22222222-3333-4444-8555-666666666666"
assert decoded["params"]["displayName"] == ${JSON.stringify(specialText)}
`);
}, 45_000);

// ============================================================================
// 5. Cross-SDK Negative / Error / Idempotency / Burned-Stream / Truncation Interop
// ============================================================================
async function drainBody(res: Response): Promise<Uint8Array> {
  const reader = res.body?.getReader();
  if (!reader) return new Uint8Array(0);
  const chunks: Uint8Array[] = [];
  let total = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    chunks.push(value);
    total += value.byteLength;
  }
  const out = new Uint8Array(total);
  let off = 0;
  for (const c of chunks) {
    out.set(c, off);
    off += c.byteLength;
  }
  return out;
}

async function assertNegativeContract(label: string, baseUrl: string, secret: string): Promise<void> {
  const parsedUrl = new URL(baseUrl);
  const port = Number(parsedUrl.port);
  const specialName = '<tag>&"quote"—Żółć 🚀';

  // 1. 401 invalid server secret
  const unauthRes = await fetch(`${baseUrl}/enrollments`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-server-secret": "wrong-secret" },
    body: JSON.stringify({ scopes: ["sms", "data"] }),
  });
  expect(unauthRes.status, `${label}: invalid secret`).toBe(401);

  // 2. One-use enrollment token: first registration 201, second reuse 403
  const enrollRes = await fetch(`${baseUrl}/enrollments`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-server-secret": secret },
    body: JSON.stringify({ scopes: ["sms", "data"] }),
  });
  expect(enrollRes.status, `${label}: enroll`).toBe(200);
  const enrollJson: any = await enrollRes.json();
  const token = enrollJson.data.token as string;

  const reg1 = await fetch(`${baseUrl}/devices`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-enrollment-token": token },
    body: JSON.stringify({ fcmToken: "fake-fcm-neg-1", model: `NegPhone-${label}` }),
  });
  expect(reg1.status, `${label}: first register`).toBe(201);
  const reg1Json: any = await reg1.json();
  const deviceId = reg1Json.data.id as string;
  const apiKey = reg1Json.data.apiKey as string;

  const reg2 = await fetch(`${baseUrl}/devices`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-enrollment-token": token },
    body: JSON.stringify({ fcmToken: "fake-fcm-neg-2", model: `NegPhone-${label}` }),
  });
  expect(reg2.status, `${label}: reused enrollment token`).toBe(403);

  // 3. 403 ungranted scope (device only has ["sms", "data"], NOT "ui")
  const ungrantedRes = await fetch(`${baseUrl}/devices/${deviceId}/commands`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-server-secret": secret },
    body: JSON.stringify({
      type: "ui.tree",
      params: {},
      idempotencyKey: `neg-ungranted-${label}`,
    }),
  });
  expect(ungrantedRes.status, `${label}: ungranted scope`).toBe(403);

  // 4. Idempotency: reordered JSON object keys (incl. nested keys + HTML/Unicode) replay with identical commandId;
  //    different params on the same idempotencyKey return 409!
  const idemKey = `neg-idem-${label}`;
  const firstCmdRaw = JSON.stringify({
    type: "data.contacts.upsert",
    params: {
      displayName: specialName,
      phones: [{ number: "+15550199", type: "mobile" }],
    },
    idempotencyKey: idemKey,
  });
  const reorderedCmdRaw = JSON.stringify({
    idempotencyKey: idemKey,
    params: {
      phones: [{ type: "mobile", number: "+15550199" }],
      displayName: specialName,
    },
    type: "data.contacts.upsert",
  });
  const conflictCmdRaw = JSON.stringify({
    type: "data.contacts.upsert",
    params: {
      displayName: "Different Contact",
      phones: [{ number: "+15550199", type: "mobile" }],
    },
    idempotencyKey: idemKey,
  });

  const cmd1 = await fetch(`${baseUrl}/devices/${deviceId}/commands`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-server-secret": secret },
    body: firstCmdRaw,
  });
  expect(cmd1.status, `${label}: first command`).toBe(202);
  const cmd1Id = ((await cmd1.json()) as any).data.id as string;

  const cmdReplay = await fetch(`${baseUrl}/devices/${deviceId}/commands`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-server-secret": secret },
    body: reorderedCmdRaw,
  });
  expect(cmdReplay.status, `${label}: reordered-key idempotent replay`).toBe(202);
  const cmdReplayId = ((await cmdReplay.json()) as any).data.id as string;
  expect(cmdReplayId, `${label}: replayed commandId`).toBe(cmd1Id);

  const cmdConflict = await fetch(`${baseUrl}/devices/${deviceId}/commands`, {
    method: "POST",
    headers: { "Content-Type": "application/json", "x-server-secret": secret },
    body: conflictCmdRaw,
  });
  expect(cmdConflict.status, `${label}: idempotency conflict`).toBe(409);

  // 5. 409 burned streamId reuse
  const burnedSid = `neg_burned_${label}_000001`;
  const [putDone, getDone] = await Promise.all([
    fetch(`${baseUrl}/devices/${deviceId}/streams/${burnedSid}`, {
      method: "PUT",
      headers: {
        "x-api-key": apiKey,
        "Content-Type": "application/octet-stream",
        "Content-Length": "4",
        Connection: "close",
      },
      body: new Uint8Array([1, 2, 3, 4]),
    }),
    fetch(`${baseUrl}/devices/${deviceId}/streams/${burnedSid}`, {
      method: "GET",
      headers: { "x-server-secret": secret, Connection: "close" },
    }).then(async (r) => ({ status: r.status, body: await drainBody(r) })),
  ]);
  expect(putDone.status, `${label}: initial stream PUT`).toBe(200);
  expect(getDone.status, `${label}: initial stream GET`).toBe(200);
  expect(getDone.body).toEqual(new Uint8Array([1, 2, 3, 4]));

  const replayGet = await fetch(`${baseUrl}/devices/${deviceId}/streams/${burnedSid}`, {
    method: "GET",
    headers: { "x-server-secret": secret, Connection: "close" },
  });
  expect(replayGet.status, `${label}: burned streamId GET reuse`).toBe(409);

  const replayPut = await fetch(`${baseUrl}/devices/${deviceId}/streams/${burnedSid}`, {
    method: "PUT",
    headers: {
      "x-api-key": apiKey,
      "Content-Type": "application/octet-stream",
      "Content-Length": "4",
      Connection: "close",
    },
    body: new Uint8Array([1, 2, 3, 4]),
  });
  expect(replayPut.status, `${label}: burned streamId PUT reuse`).toBe(409);

  // 6. Mid-stream PUT truncation (chunked upload destroyed mid-flight) -> GET reader MUST detect truncation!
  const truncSid = `neg_trunc_${label}_000001`;
  const getTruncPromise = fetch(`${baseUrl}/devices/${deviceId}/streams/${truncSid}`, {
    method: "GET",
    headers: { "x-server-secret": secret, Connection: "close" },
  });
  await new Promise((r) => setTimeout(r, 40));

  await new Promise<void>((resolveSock, rejectSock) => {
    const sock = net.connect(port, "127.0.0.1", () => {
      sock.write(
        `PUT /devices/${deviceId}/streams/${truncSid} HTTP/1.1\r\n` +
          `Host: 127.0.0.1:${port}\r\n` +
          `x-api-key: ${apiKey}\r\n` +
          `Content-Type: application/octet-stream\r\n` +
          `Transfer-Encoding: chunked\r\n\r\n` +
          `10\r\n0123456789abcdef\r\n`,
      );
      setTimeout(() => {
        sock.destroy();
        resolveSock();
      }, 60);
    });
    sock.on("error", (err) => rejectSock(err));
  });

  let truncationDetected = false;
  try {
    const getTruncRes = await getTruncPromise;
    if (!getTruncRes.ok) {
      truncationDetected = true;
    } else {
      await drainBody(getTruncRes);
    }
  } catch {
    truncationDetected = true;
  }
  expect(truncationDetected, `${label}: mid-stream PUT truncation must never yield clean 200 EOF`).toBe(true);
}

test("cross-SDK negative contract: 401/403/409, reordered-key idempotency replay, burned streamId, and mid-stream PUT truncation across JS, Python & Go gateways", async () => {
  const secret = "interop-neg-secret";

  // JS Bun Gateway
  const f = devicesFixture();
  const gateway = createGateway({
    stores: { devices: f.devices } as Stores,
    state: memoryState(),
    serverSecret: secret,
    fcm: { projectId: "test", clientEmail: "test", privateKey: "test" },
  });
  const server = Bun.serve({ port: 0, hostname: "127.0.0.1", fetch: gateway.fetch, websocket: gateway.websocket });
  cleanupFns.push(() => {
    gateway.stop();
    void server.stop(true);
  });
  await assertNegativeContract("js", server.url.toString().replace(/\/$/, ""), secret);

  // Python ASGI Gateway
  if (HAS_PYTHON || REQUIRE_ALL_SDKS) {
    const pyGw = await startPythonGateway(secret);
    await assertNegativeContract("py", pyGw.baseUrl, secret);
    await pyGw.stop();
    await expect(fetch(`${pyGw.baseUrl}/stats`, { signal: AbortSignal.timeout(1500) })).rejects.toThrow();
  }

  // Go net/http Gateway
  if (HAS_GO || REQUIRE_ALL_SDKS) {
    const goGw = await startGoGateway(secret);
    await assertNegativeContract("go", goGw.baseUrl, secret);
    await goGw.stop();
    await expect(fetch(`${goGw.baseUrl}/stats`, { signal: AbortSignal.timeout(1500) })).rejects.toThrow();
  }
}, 45_000);
