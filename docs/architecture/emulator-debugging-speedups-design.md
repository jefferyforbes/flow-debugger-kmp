# Unified Technical Design: Emulator Debugging Speedups (5 High-Leverage Optimizations)

- **Status**: Proposed (Ready for `/plan`)
- **ACI**: $\text{ACI}_{\text{unified}} = 22$ (`flow-debugger` + `cli`, depth 2, 5-Architect Swarm)
- **Champion Spine**: Candidate 4 (Posture D — Defensive Resilience & Boundary Verification, **94/100**)
- **Grafted Innovations**: Candidate 3 (signature-keyed snapshot cache, single-call `wm density && wm size`, `TCP_NODELAY`), Candidate 5 (5-PR phased DAG, KMP `ScreenCaptureOptions`), Candidate 1 (`@JvmOverloads` `enableDevServer`, zero-disk `inline_image` path)

---

## 1. Executive Comparative Scorecard

| Candidate | Posture | Simplicity (35) | Quality & Integrity (35) | Security & Robustness (30) | Total (100) | Status |
|---|---|---|---|---|---|---|
| **Candidate 1** | A: Minimalist Pragmatism | 33 | 33 | 22 | **88** | Challenger |
| **Candidate 2** | B: Decoupled Reactive | 30 | 34 | 27 | **91** | Challenger |
| **Candidate 3** | C: High-Performance Systems | 32 | 32 | 26 | **90** | Challenger (Grafted) |
| **Candidate 4** | D: Defensive Resilience | 32 | 34 | 28 | **94** | **Champion Spine** |
| **Candidate 5** | E: Extensible Platform / SPI | 31 | 33 | 26 | **90** | Challenger (Grafted) |

---

## 2. Executive Summary & Target Outcomes

Today, `FlowDebuggerDevServer` (`JvmLoopbackDevServer` + `DevServerRouter`) is compiled for Android but never started in `FlowDebugger.init()`, and `DevServerClient.resolveAutoEndpoint()` short-circuits to `null` whenever an ADB device is present. Consequently, every Android emulator agent turn (`fd_screen`, `fd_act`, `fd_audit`, `fd_capture`, `fd_crawl`) pays a multi-process `adb` + `am broadcast` + `screencap -p` tax (400ms–2000ms per call).

This design unifies **5 high-leverage optimizations** across a **5-PR DAG**:
1. **PR-1 — Android `FlowDebuggerDevServer` + Auto `adb forward`**: Start `FlowDebuggerDevServer` in debuggable `FlowDebugger.init()`, write `0600` discovery metadata to app-private `filesDir`, and resolve/cache `adb forward tcp:0 tcp:<port>` in `DevServerClient` with stale-forward recovery and graceful `driver="auto"` fallback.
2. **PR-2 — `fd_capture` DevServer Routing + `scale` / `format`**: Route `FlowDebuggerMcpServer.executeCaptureTool()` through `GET /v1/capture` with `ScreenCaptureOptions(scale, format, quality)` using direct `canvas.scale` rendering (zero intermediate full-res bitmap) and `WEBP_LOSSY`/`JPEG` encoding.
3. **PR-3 — `POST /v1/act/batch` + HTTP/1.1 Keep-Alive**: Add bounded batch execution (`steps_json` in `fd_act`, max 20 steps, 1 post-batch audit) and `Content-Length`-framed HTTP/1.1 keep-alive (`TCP_NODELAY`, `MAX_REQUESTS_PER_CONN = 100`, idempotency-safe retry) in `LoopbackSocketClient` and `JvmLoopbackDevServer`.
4. **PR-4 — `AdbAuditClient` Pruning & Settlement-Gated Crawl**: Cache `wm density && wm size` per device (60s TTL + rotation invalidation), defer `captureLogcatCursor()` / `clearAuditArtifacts()` until ordered-broadcast reply misses, and skip blind `delayMs` sleeps in `AutonomousCrawlerEngine` when settlement is confirmed.
5. **PR-5 — Snapshot Cache & Compact Projections**: Cache `SemanticScreenSnapshot` in `FlowDebuggerController` keyed by `(layoutSignature, manifestEpoch, minTouchTargetDp)` to eliminate duplicate pre-action audits in `DevServerRouter.handleAct()`, and add `interactive_only=true` / `diff_only=true` to `fd_screen` / `fd_act`.

---

## 3. 3D Concurrency Scope & Semiotic Contract

### 3D Concurrency Boundaries
- **Dimension 1 (Files)**:
  - `flow-debugger/src/androidMain/.../FlowDebugger.kt`, `server/FlowDebuggerDevServer.android.kt`, `inspector/PlatformScreenCapture.android.kt`
  - `flow-debugger/src/jvmCommonMain/.../server/JvmLoopbackDevServer.kt`
  - `flow-debugger/src/commonMain/.../controller/FlowDebuggerController.kt`, `server/DevServerRouter.kt`, `server/HttpFrameCodec.kt`, `inspector/PlatformScreenCapture.kt`, `inspector/SemanticScreenSnapshotBuilder.kt`, `model/ActAndSettleResult.kt`
  - `flow-debugger/src/desktopMain/.../inspector/PlatformScreenCapture.desktop.kt`
  - `flow-debugger/src/iosMain/.../inspector/PlatformScreenCapture.ios.kt`
  - `cli/src/commonMain/.../cli/transport/DevServerClient.kt`, `CliDevServerBridge.kt`, `LoopbackSocketClient.kt` (+ `jvmMain`/`nativeMain` actuals)
  - `cli/src/commonMain/.../cli/mcp/FlowDebuggerMcpServer.kt`, `adb/AdbAuditClient.kt`, `crawl/AutonomousCrawlerEngine.kt`
- **Dimension 2 (Modules)**: `:flow-debugger` (SDK + embedded loopback server) and `:cli` (host CLI + MCP server + ADB/DevServer transport). Zero new Gradle modules.
- **Dimension 3 (Layers)**:
  - **Syntactic**: `HttpFrameCodec`, `LoopbackSocketClient`, `JvmLoopbackDevServer`, `PlatformScreenCapture` bitmap/codec encoding, `AdbAuditClient` shell commands.
  - **Semantic**: `FlowDebuggerController` snapshot cache & invalidation, `SemanticScreenSnapshotBuilder` projections (`interactive_only`, `diff_only`), `BatchActResult` / `DiscoveryOutcome` models.
  - **Pragmatic**: `FlowDebugger.init()` lifecycle, `DevServerRouter` HTTP routes, `DevServerClient` ADB forward resolution, `FlowDebuggerMcpServer` tool handlers, `AutonomousCrawlerEngine` loop.

### Semiotic Contract
- **Syntactic Layer**: HTTP/1.1 `Content-Length` framing (`<= 16 MB`), `Connection: keep-alive` / `close`, `ScreenCaptureOptions(scale: Float, format: CaptureFormat, quality: Int)`, `flow_debugger_devserver.json` (`port`, `token`, `package`, `pid`) in `MODE_PRIVATE` `filesDir`.
- **Semantic Layer**: `CachedSemanticSnapshot(layoutSignature, manifestEpoch, minTouchTargetDp, snapshot)`, `BatchActRequest(steps, stopOnError, settleBetweenSteps, timeoutMs, minQuietFrames, minTouchTargetDp)`, `SemanticScreenSnapshot` projection flags (`interactiveOnly`, `diffOnly`).
- **Pragmatic Layer**: `driver="auto"` degrades cleanly from DevServer to `AdbAuditClient` / `UiAutomatorDumpParser`; `driver="devserver"` fails closed with actionable error.

---

## 4. Detailed Design (5-PR Phased DAG)

### PR-1: Android `FlowDebuggerDevServer` + Auto `adb forward` Discovery
- **SDK (`FlowDebugger.kt`, `FlowDebuggerDevServer.android.kt`, `JvmLoopbackDevServer.kt`)**:
  - Add `@JvmOverloads` parameter `enableDevServer: Boolean = true` to `FlowDebugger.init(...)`.
  - When `isAppDebuggable(application) && enableDevServer`, start `FlowDebuggerDevServer.start(port = 0)` on `ioDispatcher` inside `startDevServerSafely()` (failures logged, never crash host app).
  - Write `{"port":<port>,"token":"<hex>","package":"<pkg>","pid":<pid>,"platform":"android"}` to `File(application.filesDir, "flow_debugger_devserver.json")` with `0600` permissions; delete on `stop()` and `resetForTesting()`.
  - Never write tokens to `/sdcard` or `/data/local/tmp`.
- **Host (`DevServerClient.kt`)**:
  - In `resolveEndpoint` / `resolveAutoEndpoint`, when an ADB device is present (or `device != null`), invoke `resolveFromAdbForward(device, targetPackage)`:
    1. Check in-memory cache `(device, pkg) -> EndpointConfig`. Validate with `GET /v1/health` or `GET /v1/status`; if `-1` or `401`, evict, run `adb forward --remove tcp:<hostPort>`, and re-discover.
    2. Read `files/flow_debugger_devserver.json` via `adb [-s device] shell run-as <pkg> cat files/flow_debugger_devserver.json`.
    3. Run `adb [-s device] forward tcp:0 tcp:<devicePort>` and cache `EndpointConfig(port = hostPort, token = token, platform = "android")`.
  - If `run-as` or `adb forward` fails under `driver="auto"`, return `null` so callers fall back to `AdbAuditClient`.

### PR-2: `fd_capture` DevServer Routing + Direct Scaled WebP/JPEG Encoding
- **SDK (`PlatformScreenCapture.kt` + Android/Desktop/iOS actuals, `DevServerRouter.kt`)**:
  - Add `ScreenCaptureOptions(val scale: Float = 1.0f, val format: CaptureFormat = CaptureFormat.PNG, val quality: Int = 85)` with `scale.coerceIn(0.25f, 1.0f)` and `quality.coerceIn(10, 100)`.
  - **Android (`PlatformScreenCapture.android.kt`)**: Allocate `Bitmap.createBitmap(targetW, targetH, ARGB_8888)` directly and call `canvas.scale(scale, scale)` before `decorView.draw(canvas)` (cuts peak memory by $1/\text{scale}^2$ with zero intermediate full-res bitmap). Compress via `WEBP_LOSSY` (API 30+, fallback `WEBP` / `JPEG`), `JPEG`, or `PNG`. Preserve `FLAG_SECURE` check.
  - **`DevServerRouter.handleCapture`**: Parse `?scale=0.5&format=webp&quality=80`, pass `ScreenCaptureOptions` to `PlatformScreenCapture.capturePng(options)`, and include `"format"` + `"mime_type"` in JSON response.
- **Host (`FlowDebuggerMcpServer.kt`, `CliDevServerBridge.kt`, `DevServerClient.kt`)**:
  - In `FlowDebuggerMcpServer.executeCaptureTool()`, resolve `CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)` first. When available, call `DevServerClient.capture(endpoint, options)` directly; if `inline_image=true` and `output_path` is omitted, return base64 directly without touching disk. Fall back to `executeCliTool("capture", ...)` only when DevServer is unreachable (`driver="auto"`).

### PR-3: `POST /v1/act/batch` + HTTP/1.1 Keep-Alive Connection Reuse
- **Transport (`HttpFrameCodec.kt`, `JvmLoopbackDevServer.kt`, `LoopbackSocketClient.kt`)**:
  - Replace EOF-based reads with strict `Content-Length` framing (capped at `16 MB`, `413 Payload Too Large` on exceed).
  - Add keep-alive read loop in `JvmLoopbackDevServer.handleClientSocket` (`MAX_REQUESTS_PER_CONN = 100`, `soTimeout = 5_000ms`, `TCP_NODELAY = true`, `Connection: keep-alive` unless client sends `Connection: close`).
  - Add bounded single-slot/per-port keep-alive pool in `LoopbackSocketClient` (`jvmMain` + `nativeMain`) with idempotency-safe retry: auto-retry `GET` once on stale EOF; never auto-retry `POST` after request bytes are flushed.
- **Batch Endpoint (`DevServerRouter.kt`, `FlowDebuggerMcpServer.kt`, `DevServerClient.kt`)**:
  - Add `POST /v1/act/batch` accepting `steps` (capped at `MAX_BATCH_STEPS = 20`), `stop_on_failure: Boolean = true`, `settle_between_steps: Boolean = true`, `timeout_ms`, `min_quiet_frames`, `min_touch`.
  - Executes 1 pre-batch snapshot (cached), dispatches each step + `PlatformSettlementMonitor.awaitSettled()`, stops on first failure if `stop_on_failure`, and performs 1 final `auditLayoutOutcome` + diff.
  - Expose optional `steps_json` parameter on `fd_act` in `FlowDebuggerMcpServer`.

### PR-4: `AdbAuditClient` Pruning & Settlement-Gated `AutonomousCrawlerEngine`
- **`AdbAuditClient.kt`**:
  - Cache `DisplayMetrics(density, screenWidthDp, screenHeightDp)` per device serial with `60_000L` ms TTL (and explicit `invalidateDisplayCache()` on matrix environment changes). On cache miss, fetch both in a single `adb shell "wm density && wm size"` call.
  - In `captureViaSdkWithFallback()`, run `triggerAudit(pkg, minTouchTargetDp, reqId = nextReqId(), ordered = true)` **first**. Only call `captureLogcatCursor()` and `clearAuditArtifacts(pkg)` if `resolveOrderedAuditReply()` returns `null`.
- **`AutonomousCrawlerEngine.kt`**:
  - Replace unconditional `ctx.sleepFn(ctx.config.delayMs)` after forward/backtrack steps with settlement-aware gating: skip blind `delayMs` sleep when running against `DevServerAdbRunner` (which settles in `POST /v1/act`) or when `AdbAuditClient.lastAuditSource == "flow-debugger-sdk"` and an ordered reply succeeded.
  - Skip the extra `resolveActivePackage()` (`dumpsys window`) call before every snapshot when the previous audit snapshot already confirmed the target package and the action was an in-app tap/input/scroll.

### PR-5: Pre-Action Snapshot Cache & Compact/Diff-Only Projections
- **`FlowDebuggerController.kt` & `DevServerRouter.kt`**:
  - Store `@Volatile var cachedSnapshot: CachedSemanticSnapshot?` keyed by `(layoutSignature: Long, manifestEpoch: Long, minTouchTargetDp: Int)`.
  - Invalidate on `updateLastAuditReport`, `updateScenarioState`, `loadPreset`, `loadManifestJson`, `setLayoutBoundsEnabled`, `setTouchTargetOverlayEnabled`, `setMinTouchTargetDp`, and `resetForTesting()`.
  - In `DevServerRouter.handleAct()`, compute fast `FrameSettlementMonitor.captureLayoutSignature()` (~1–2ms); if it matches `cachedSnapshot`, reuse `cachedSnapshot.snapshot` as `preSnapshot` instead of running a full pre-action `auditLayoutOutcome()`.
- **Compact Projections (`SemanticScreenSnapshotBuilder.kt`, `DevServerRouter.kt`, `FlowDebuggerMcpServer.kt`)**:
  - Add `interactive_only=true` query/MCP param on `fd_screen` / `GET /v1/screen` (filters out non-interactive passive nodes and verbose `nodePath` strings).
  - Add `diff_only=true` query/MCP param on `fd_act` / `POST /v1/act` (omits unchanged elements from `ActAndSettleResult.screen`, returning `addedElements`, `removedElementIds`, `fingerprintChanged`, and `touchTargetViolationsCount`).

---

## 5. Security & Concurrency Pre-Mortem (5-Vector Stress Test)

| Vector | Failure Mode | Mitigation |
|---|---|---|
| 1. **Credential / Token Leakage** | Token written to world-readable `/sdcard` or `/data/local/tmp` | Written strictly to `application.filesDir` (`0600`), read via `adb shell run-as <pkg>`, loopback `127.0.0.1` only, constant-time token compare |
| 2. **Stale `adb forward` / App Restart** | Host talks to dead port or wrong app PID after app restart | Cached `(device, pkg)` probes `GET /v1/health`; `-1`/`401` triggers `adb forward --remove` + fresh discovery; `driver="auto"` falls back to ADB |
| 3. **Keep-Alive Framing Desync** | `POST` body truncated or pipelined response corrupts next turn | Strict `Content-Length` framing (`16 MB` cap), `5s` socket timeout, `GET`-only retry on EOF, `POST` never auto-retried after flush |
| 4. **Stale Pre-Action Snapshot Cache** | Intra-screen dialog/state change serves outdated `preSnapshot` | Cache keyed by `(layoutSignature, manifestEpoch, minTouchTargetDp)` + explicit invalidation on controller state/overlay mutations |
| 5. **Bitmap OOM / `FLAG_SECURE` Bypass** | Large screen capture OOMs or leaks secure content | `PlatformScreenCapture` checks `FLAG_SECURE` before drawing; `scale in 0.25f..1.0f` allocates target-sized `Bitmap` directly with `finally { bitmap.recycle() }` |

---

## 6. Verification Strategy & Exact Commands

Run after each PR in the DAG:
```bash
# 1. Library unit tests & ABI check
./gradlew :flow-debugger:testAndroidHostTest :flow-debugger:desktopTest :flow-debugger:checkKotlinAbi

# 2. CLI JVM + Native macOS ARM64 tests & binary assembly
./gradlew :cli:jvmTest :cli:macosArm64Test :cli:assemble

# 3. Full verification & Atlas AST audit
./gradlew check
atlas audit
```
