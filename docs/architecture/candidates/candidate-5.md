# Candidate 5: Extensible Platform / Polyglot SPI (Posture E)

## 1. Executive Summary

**Posture E (Extensible Platform / Polyglot SPI)** treats the five emulator debugging speedups not as isolated one-off patches, but as cohesive extensions to `flow-debugger-kmp`'s existing KMP Service Provider Interfaces (`expect/actual` platform bridges, `DevServerRouter` `/v1` HTTP contract, `DevServerClient` discovery pipeline, and `FlowDebuggerMcpServer` schema).

### Architectural Imperatives
1. **Open-Closed Extensibility**: Introduce small, composable SPI contracts (`DevServerDiscoveryProvider`, `ImageEncodingOptions` / `ScreenCaptureCodec`, `SocketConnectionPool`, `DisplayMetricsCache`, `SnapshotProjection`) so new transports, image codecs, or payload projections plug in without modifying core orchestration loops.
2. **Uniform KMP Parity**: Every capability works identically across **Android**, **iOS**, **Desktop JVM**, and **Native CLI (`macosArm64`)**. Android `FlowDebugger.init()` mirrors `DesktopFlowDebugger.init()` and `IosFlowDebugger.init()` (`enableDevServer`, `devServerPort`, `startDevServer()`, `stopDevServer()`).
3. **Backward-Compatible Protocol Evolution (`/v1` + MCP)**: All HTTP changes are strictly additive—new optional query parameters (`scale`, `format`, `quality`, `interactive_only`, `diff_only`), a new additive route (`POST /v1/act/batch`), and optional MCP tool arguments (`steps_json`, `scale`, `format`, `interactive_only`, `diff_only`)—preserving 100% compatibility with existing `/v1` clients.
4. **Phased Multi-PR DAG Progression**: Decompose into 5 bounded, independently testable PRs ($\le 300\text{–}400$ LoC each) with clear merge dependencies.

### Phased Multi-PR DAG

```
PR-1 (Android DevServer + ADB Auto-Forward Discovery)
  ├──► PR-2 (DevServer Capture Routing + PlatformScreenCapture Scale/WebP/JPEG)
  ├──► PR-3 (HTTP/1.1 Keep-Alive Pool + POST /v1/act/batch + fd_act steps_json)
  └──► PR-5 (Controller Pre-Action Snapshot Cache + interactive_only / diff_only)

PR-4 (AdbAuditClient Metrics/Cursor/Clear Optimization + AutonomousCrawlerEngine Adaptive Settle)
  [Independent of PR-1..3, merges cleanly in parallel]
```

---

## 2. 3D Concurrency Scope (Files, Modules, Layers)

| Dimension | Scope |
|---|---|
| **Dimension 1: Files** | **`:flow-debugger` (`commonMain`)**: `FlowDebuggerDevServer.kt`, `DevServerRouter.kt`, `HttpFrameCodec.kt`, `PlatformScreenCapture.kt`, `ScreenCaptureOutcome.kt`, `SemanticScreenSnapshotBuilder.kt`, `FlowDebuggerController.kt`, `ActAndSettleResult.kt`, `SemanticScreenSnapshot.kt`<br>**`:flow-debugger` (`jvmCommonMain`)**: `JvmLoopbackDevServer.kt`<br>**`:flow-debugger` (`androidMain`)**: `FlowDebugger.kt`, `FlowDebuggerDevServer.android.kt`, `PlatformScreenCapture.android.kt`<br>**`:flow-debugger` (`iosMain` / `desktopMain`)**: `PlatformScreenCapture.ios.kt`, `PlatformScreenCapture.desktop.kt`<br>**`:cli` (`commonMain`)**: `DevServerClient.kt`, `CliDevServerBridge.kt`, `LoopbackSocketClient.kt`, `FlowDebuggerCli.kt`, `FlowDebuggerMcpServer.kt`, `AdbAuditClient.kt`, `AutonomousCrawlerEngine.kt`<br>**`:cli` (`jvmMain` / `nativeMain`)**: `LoopbackSocketClient.jvm.kt`, `LoopbackSocketClient.native.kt` |
| **Dimension 2: Modules** | Strictly `:flow-debugger` (SDK runtime + embedded server) and `:cli` (host CLI + MCP stdio server + ADB/DevServer transport). Zero new Gradle modules required; `:cli` consumes `:flow-debugger` models/contracts only via existing shared boundaries or JSON wire contracts. |
| **Dimension 3: Layers** | **Domain (`:flow-debugger` `commonMain`)**: `FlowDebuggerController`, `SemanticScreenSnapshotBuilder`, `DevServerRouter`, `HttpFrameCodec` — pure state, routing, and serialization.<br>**Platform Infrastructure (`:flow-debugger` `androidMain`/`iosMain`/`desktopMain`/`jvmCommonMain`)**: `FlowDebugger`, `JvmLoopbackDevServer`, `PlatformScreenCapture` — OS sockets, bitmaps, lifecycle.<br>**Transport & Presentation (`:cli`)**: `LoopbackSocketClient`, `DevServerClient`, `CliDevServerBridge`, `AdbAuditClient`, `AutonomousCrawlerEngine`, `FlowDebuggerMcpServer` — host discovery, ADB, MCP JSON-RPC. |

---

## 3. Semiotic Contract

| Layer | Contract Invariants |
|---|---|
| **Syntactic** | • `GET /v1/capture?scale=<0.25..1.0>&format=<png\|webp\|jpeg>&quality=<1..100>` returns JSON `{ "format", "encoding": "base64", "width_px", "height_px", "byte_count", "data" }` (default `scale=1.0`, `format=png`).<br>• `POST /v1/act/batch` accepts `{ "steps": [FlowStep...], "timeout_ms": 1500, "min_quiet_frames": 2, "min_touch": 48, "stop_on_error": true, "diff_only": false }` and returns `BatchActResult` (`steps_executed`, `results`, `final_snapshot`, `settled`).<br>• `GET /v1/screen?interactive_only=<bool>&diff_only=<bool>&baseline_fingerprint=<hex>` and `POST /v1/act` (`interactive_only`, `diff_only`) filter `elements` / `defects` deterministically.<br>• MCP `fd_act` accepts optional `steps_json`, `interactive_only`, `diff_only`; `fd_screen` accepts `interactive_only`, `diff_only`; `fd_capture` accepts `scale`, `format`, `quality`. |
| **Semantic** | • `FlowDebuggerDevServer` binds strictly to `127.0.0.1` with a 24-byte CSPRNG `X-FlowDebugger-Token`; Android `FlowDebugger.init()` writes a discovery file in `application.filesDir` (`flow_debugger_devserver.json`) containing `{ "port", "token", "platform": "android", "package": "<pkg>" }` (mode `0600`) and exposes an authenticated `STATUS` / `DEVSERVER_INFO` ordered reply.<br>• `FlowDebuggerController` caches `SemanticScreenSnapshot` keyed by `(layoutSignature, minTouchTargetDp)` and invalidates on any `updateLastAuditReport`, `loadManifest`, `resetForTesting`, or step dispatch.<br>• `PlatformScreenCapture` applies downscaling and lossy encoding *in-process* before Base64 serialization, guaranteeing `width_px`/`height_px` reflect the encoded dimensions. |
| **Pragmatic** | • Agents using `fd_capture`, `fd_screen`, and `fd_act` over an Android emulator automatically upgrade from `adb shell screencap` / `am broadcast` to `adb forward tcp:<hostPort> tcp:<devicePort>` + persistent HTTP/1.1 keep-alive without changing any CLI flags.<br>• Legacy CLI flags and `adb` fallback remain intact when DevServer is disabled or unreachable. |

---

## 4. Detailed Design

### Item 1: Wire `FlowDebuggerDevServer` into Android `FlowDebugger.init()` + Auto `adb forward` Discovery

#### Current State (Grounded)
- `FlowDebugger.init()` (`flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/FlowDebugger.kt#L201-L232`) registers `lifecycleBridge` and `FlowDebuggerBroadcastReceiver`, but unlike `DesktopFlowDebugger.init()` (`DesktopFlowDebugger.kt#L27-L44`) and `IosFlowDebugger.init()` (`IosFlowDebugger.kt#L29-L46`), it never starts `FlowDebuggerDevServer`.
- `FlowDebuggerDevServer.android.kt` (`flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/server/FlowDebuggerDevServer.android.kt#L5-L30`) already delegates to `JvmLoopbackDevServer.start(port, dispatcher)` (`JvmLoopbackDevServer.kt#L54-L90`), which binds `127.0.0.1` and generates a 24-byte hex token.
- `DevServerClient.resolveEndpoint()` (`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/DevServerClient.kt#L25-L29`) and `resolveAutoEndpoint()` (`#L31-L40`) check environment variables, `IosSimctlClient`, and `~/.flow-debugger/instances`, returning `null` when an ADB device is present (`if (!device.isNullOrBlank() || hasAdbDevice()) return null` at line 38).

#### Proposed SPI & Implementation
1. **Android `FlowDebugger` parity (`FlowDebugger.kt`)**:
   - Add optional parameters with backward-compatible defaults to `FlowDebugger.init(...)`:
     - `enableDevServer: Boolean = isDebuggable` (auto-enabled in debuggable builds, `false` in release unless explicitly enabled)
     - `devServerPort: Int = 0`
   - Inside `completePlatformRegistrationsLocked(application, isDebuggable)` (`FlowDebugger.kt#L252-L261`), start `FlowDebuggerDevServer` if `enableDevServer && devServerHandle?.isRunning != true`, storing `devServerHandle` alongside `initGeneration`.
   - Write an app-private discovery descriptor (`${application.filesDir}/flow_debugger_devserver.json`) with `{ "port", "token", "platform": "android", "package": application.packageName }` and expose `startDevServer()` / `stopDevServer()` (also invoked in `resetForTesting()` at `FlowDebugger.kt#L156-L195`).
   - Include `"devserver": { "port": ..., "token": ... }` in `FlowDebuggerBroadcastReceiver` `STATUS` ordered reply when `FlowDebuggerDevServer` is running (only in debuggable/authorized contexts).
2. **Extensible Discovery Chain in `DevServerClient.kt`**:
   - Define an internal `DevServerDiscoveryProvider` SPI (`fun interface` / sealed chain) ordered by specificity:
     1. `EnvDiscoveryProvider` (`FLOW_DEBUGGER_DEVSERVER_PORT` / `TOKEN`)
     2. `IosSimctlDiscoveryProvider` (`resolveFromSimctlContainer`)
     3. `AdbForwardDiscoveryProvider` (new!)
     4. `DesktopInstanceDiscoveryProvider` (`resolveFromDesktopInstances`)
   - **`AdbForwardDiscoveryProvider`**:
     - Queries `adb [-s <device>] forward --list` for an existing `tcp:<hostPort> tcp:<devicePort>` mapping matching the target device/package, or reads `run-as <pkg> cat files/flow_debugger_devserver.json` (falling back to `AdbAuditClient.fetchStatusJson` `devserver` block).
     - Runs `adb [-s <device>] forward tcp:0 tcp:<devicePort>` (ephemeral host port) and caches the `(device, pkg) -> EndpointConfig(hostPort, token, "android")` in-memory with a `/v1/health` liveness check.
   - Update `DevServerClient.resolveAutoEndpoint()` (`#L31-L40`) so `hasAdbDevice()` invokes `AdbForwardDiscoveryProvider` instead of short-circuiting to `null`.

---

### Item 2: Route `fd_capture` / `capture` via `DevServerRouter` (`GET /v1/capture`) + Scale & WebP/JPEG in `PlatformScreenCapture`

#### Current State (Grounded)
- `FlowDebuggerCli.dispatchRemoteCapture()` (`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/FlowDebuggerCli.kt#L474-L494`) routes `devserver` or `auto` (non-iOS) to `CliDevServerBridge.captureScreenshot(endpoint, options)` (`CliDevServerBridge.kt#L154-L191`), which calls `DevServerClient.capturePng(...)` (`GET /v1/capture`). However, on Android, because `DevServerClient` didn't discover Android DevServer (Item 1), `fd_capture` (`FlowDebuggerMcpServer.kt#L393-L414`) fell back to `executeAdbCaptureAndFinalize()` (`adb shell screencap -p` + `adb pull`, `FlowDebuggerCli.kt#L496-L505`).
- `PlatformScreenCapture` (`flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/inspector/PlatformScreenCapture.kt#L6-L9`) only exposes `fun capturePng(): ScreenCaptureOutcome`.
- `DevServerRouter.encodeCaptureOutcome()` (`DevServerRouter.kt#L395-L408`) hardcodes `put("format", "png")`.

#### Proposed SPI & Implementation
1. **Extensible Capture Options (`PlatformScreenCapture.kt` + `ScreenCaptureOutcome.kt`)**:
   - Add `enum class CaptureImageFormat { PNG, WEBP, JPEG }` and `data class ScreenCaptureOptions(val scale: Float = 1.0f, val format: CaptureImageFormat = CaptureImageFormat.PNG, val quality: Int = 85)`.
   - Keep `fun capturePng(): ScreenCaptureOutcome = capture(ScreenCaptureOptions())` for binary/source backward compatibility, and add `fun capture(options: ScreenCaptureOptions = ScreenCaptureOptions()): ScreenCaptureOutcome` to `expect object PlatformScreenCapture`.
   - Extend `ScreenCaptureOutcome.Captured` with `val format: String = "png"` (default `"png"` for existing callers).
2. **Platform Actuals**:
   - **Android (`PlatformScreenCapture.android.kt`)**: Capture `decorView` / `PixelCopy` bitmap; if `options.scale < 1.0f` (clamped `0.25f..1.0f`), scale via `Bitmap.createScaledBitmap(..., filter = true)`; compress with `Bitmap.CompressFormat.PNG`, `WEBP_LOSSY` (API 30+ / `WEBP` < 30), or `JPEG` at `options.quality`. Recycle intermediate scaled bitmap in `finally`.
   - **iOS (`PlatformScreenCapture.ios.kt`)**: Render `UIGraphicsImageRenderer` at `scale * UIScreen.mainScreen.scale`; encode PNG via `UIImagePNGRepresentation` or JPEG via `UIImageJPEGRepresentation(image, quality / 100.0)` (if WebP requested on iOS without libwebp, fall back cleanly to JPEG or PNG and report actual `format` in response).
   - **Desktop (`PlatformScreenCapture.desktop.kt`)**: Scale `BufferedImage` via `AffineTransformOp` / `Graphics2D`; encode via `ImageIO.write` (`"png"` or `"jpg"`; `"webp"` falls back to `"png"` or `"jpg"` if no ImageIO WebP plugin is registered, reporting actual `format`).
3. **`DevServerRouter` + `DevServerClient` + `FlowDebuggerMcpServer`**:
   - `DevServerRouter.handleCapture()` (`DevServerRouter.kt#L324-L338`) parses `scale` (`0.25f..1.0f`), `format` (`png|webp|jpeg`), `quality` (`1..100`) from `request.query` and passes `ScreenCaptureOptions` to `PlatformScreenCapture.capture(options)`. `encodeCaptureOutcome()` emits `put("format", outcome.format)`.
   - `FlowDebuggerMcpServer.executeCaptureTool()` (`FlowDebuggerMcpServer.kt#L393-L414`) accepts optional `scale`, `format`, `quality` MCP parameters and forwards them to `CliDevServerBridge.captureScreenshot` / `DevServerClient.captureImage(...)`.

---

### Item 3: Batch Micro-Sequences (`POST /v1/act/batch` + `steps_json` in `fd_act`) & HTTP/1.1 Keep-Alive in `LoopbackSocketClient`

#### Current State (Grounded)
- `DevServerRouter` (`DevServerRouter.kt#L94-L98`) only supports single-step `POST /v1/act`.
- `LoopbackSocketClient.jvm.kt` (`#L19-L26, #L50`) and `LoopbackSocketClient.native.kt` (`#L30-L157`) open a fresh TCP socket per request and send `Connection: close`.
- `JvmLoopbackDevServer.handleClientSocket()` (`JvmLoopbackDevServer.kt#L157-L175`) reads one request per accepted socket and exits `socket.use {}`.

#### Proposed SPI & Implementation
1. **HTTP/1.1 Keep-Alive (`HttpFrameCodec.kt`, `JvmLoopbackDevServer.kt`, `LoopbackSocketClient`)**:
   - **Server side**:
     - `HttpFrameCodec.formatResponse()` inspects `request.headers["connection"]` (defaulting to `keep-alive` for HTTP/1.1 unless `Connection: close` is sent) and includes `Content-Length` + `Connection: keep-alive` (or `close`).
     - `JvmLoopbackDevServer.handleClientSocket()` loops on `socket` (`while (isRunning && !socket.isClosed)`) with an idle `soTimeout = 15_000`, breaking on EOF (`-1`), `Connection: close`, or parse error.
     - Note: `IosLoopbackDevServer` / native POSIX server can use the exact same `HttpFrameCodec` keep-alive loop.
   - **Client side (`LoopbackSocketClient.jvm.kt` & `LoopbackSocketClient.native.kt`)**:
     - Introduce a thread-safe `KeepAliveConnectionPool` (keyed by `port: Int`, holding 1–2 idle sockets with max idle TTL 10s, synchronized/mutex-protected).
     - Send `Connection: keep-alive` instead of `Connection: close`.
     - Read response headers up to `\r\n\r\n`, parse `Content-Length`, and read exact body bytes (falling back to EOF-read only if `Connection: close` or no `Content-Length`).
     - On stale socket / `IOException` / `EPIPE` during write or header read, transparently evict the pooled socket and retry once on a fresh connection.
2. **Batch Micro-Sequences (`POST /v1/act/batch`)**:
   - Add `BatchActRequest` / `BatchActResult` models in `:flow-debugger` `commonMain` (`ActAndSettleResult.kt` or `BatchActResult.kt`):
     - Input: `steps: List<FlowStep>` (bounded, e.g. `1..20`), `timeout_ms: Long = 1500L`, `min_quiet_frames: Int = 2`, `min_touch: Int`, `stop_on_error: Boolean = true`, `diff_only: Boolean = false`.
     - Execution in `DevServerRouter.handleActBatch()`: captures **one** `preSnapshot` (reusing Item 5 cache), executes steps sequentially, awaits `PlatformSettlementMonitor.awaitSettled(timeoutMs, minQuietFrames)` after each step (or final step if `settle_each = false`), and captures **one** `postOutcome` at the end (plus per-step dispatch status), returning `BatchActResult`.
   - **`fd_act` & `DevServerClient`**:
     - `DevServerClient.dispatchActBatchJson(...)` calls `POST /v1/act/batch`.
     - `FlowDebuggerMcpServer.executeActTool()` (`FlowDebuggerMcpServer.kt#L263-L283`) supports `steps_json` (JSON array of `FlowStep`) alongside existing `step_json` (single `FlowStep`). If `steps_json` is provided, route to `POST /v1/act/batch` (or sequential CLI fallback if DevServer is unavailable).

---

### Item 4: Eliminate Redundant `adb` Calls & Blind `delayMs` Sleeps in `AdbAuditClient` and `AutonomousCrawlerEngine`

#### Current State (Grounded)
- `AdbAuditClient.kt`:
  - `captureViaSdkWithFallback()` (`#L119-L121`) unconditionally runs `captureLogcatCursor()` (`adb shell date ...`, `#L293-L297`) and `clearAuditArtifacts(pkg)` (`#L50-L55`) **before** `triggerAudit(..., ordered = true)`—even though `OrderedBroadcastResult.parse()` (`#L124-L126`) succeeds inline on the vast majority of calls without touching logcat or files!
  - `fetchStatusJson()` (`#L267-L275`) similarly calls `captureLogcatCursor()` unconditionally before the ordered broadcast.
  - `queryDisplayDensity()` (`#L235-L243`) and `queryScreenSizeDp()` (`#L245-L255`) invoke `adb shell wm density` and `adb shell wm size` on every `uiautomator` fallback dump.
- `AutonomousCrawlerEngine.kt`:
  - Uses blind `ctx.sleepFn(ctx.config.delayMs)` at lines `352, 358, 365, 469, 475`, `ENVIRONMENT_SETTLE_DELAY_MS` at `201`, and `INPUT_FOCUS_DELAY_MS` at `559` instead of adaptive UI settlement.

#### Proposed SPI & Implementation
1. **Lazy / Deferred Diagnostics & Display Metrics Cache in `AdbAuditClient.kt`**:
   - **Display Metrics Cache**: Cache `(density, widthDp, heightDp)` per `device` (or `AdbAuditClient` instance) with a `invalidateDisplayMetricsCache()` hook (called on rotation/display-config change or `applyFontScale`). Combine `wm density` and `wm size` into a single `adb shell "wm density; wm size"` invocation on cache miss.
   - **Deferred `captureLogcatCursor()` & `clearAuditArtifacts()`**:
     - Remove `captureLogcatCursor()` and `clearAuditArtifacts(pkg)` from the hot path *before* `triggerAudit(..., ordered = true)` and `fetchStatusJson()` ordered broadcast.
     - Only invoke `captureLogcatCursor()` / `clearAuditArtifacts(pkg)` if the ordered broadcast returns neither an inline result nor an explicit unhandled result (`result=0` without data), i.e., only when entering the file-pull or logcat-polling fallback path! (Pass `req_id` in the broadcast so stale files/logs are already disambiguated by `req_id`.)
2. **Adaptive Settlement Strategy (`SettleStrategy`) in `AutonomousCrawlerEngine.kt`**:
   - Introduce a `SettleStrategy` interface inside `AutonomousCrawlerEngine`:
     - `FixedDelaySettle(delayMs)` (legacy fallback when `--delay-ms > 0` and no DevServer/fast-poll is active).
     - `AdaptiveSettle(maxWaitMs = config.delayMs, pollIntervalMs = 50L)`: After dispatching an action, polls layout signature (via `DevServerClient` `/v1/screen` if available, or fast ordered `AUDIT_LAYOUT`) until 2 consecutive frames match or `maxWaitMs` expires, replacing blind `ctx.sleepFn(ctx.config.delayMs)` and `ENVIRONMENT_SETTLE_DELAY_MS` / `INPUT_FOCUS_DELAY_MS` sleeps.

---

### Item 5: Cache Pre-Action `SemanticScreenSnapshot` in `FlowDebuggerController` + `interactive_only` / `diff_only` Compact Payloads

#### Current State (Grounded)
- `DevServerRouter.handleAct()` (`DevServerRouter.kt#L248-L258`) and `executeAct()` (`#L264-L270`) call `captureSnapshotOrEmpty(parsed.minTouch)` (`#L298-L312`), which runs a full `PlatformDispatcher.auditLayoutOutcome(minTouch)` **before** dispatching the step, and then runs `PlatformDispatcher.auditLayoutOutcome(minTouch)` a **second time** after settlement.
- `FlowDebuggerController` (`FlowDebuggerController.kt#L157-L158, #L296-L298`) already holds `_lastAuditReport: MutableStateFlow<LayoutAuditReport?>`, updated via `updateLastAuditReport(report)`.
- `SemanticScreenSnapshot` (`SemanticScreenSnapshot.kt#L11-L47`) always serializes the full `elements` and `defects` lists on `GET /v1/screen` and `POST /v1/act`.

#### Proposed SPI & Implementation
1. **Pre-Action Snapshot Cache in `FlowDebuggerController.kt`**:
   - Add a `CachedSemanticSnapshot(val layoutSignature: String, val minTouchDp: Int, val snapshot: SemanticScreenSnapshot)` field (guarded by `snapshotCacheLock` or `@Volatile` atomic reference).
   - Whenever `updateLastAuditReport(report)` is called (by `/v1/audit`, `/v1/screen`, `/v1/act`, or UI overlay), compute/store `CachedSemanticSnapshot(layoutSignature = currentLayoutSignature(), minTouchDp = report.minTouchTargetDp, snapshot = SemanticScreenSnapshotBuilder.fromReport(report))`.
   - Invalidate (`cachedSemanticSnapshot = null`) in `resetForTesting()`, `loadManifest*()`, and when `activeScreenName` changes.
   - In `DevServerRouter.handleAct()` / `handleActBatch()`: check `FlowDebuggerController.getCachedSnapshotIfFresh(currentSignature, parsed.minTouch)`. On cache hit, skip the pre-action `PlatformDispatcher.auditLayoutOutcome()` entirely (saving 50% of audit work per `act` call!).
2. **Compact Payload Projections (`interactive_only=true`, `diff_only=true`)**:
   - Add `SnapshotProjectionOptions(val interactiveOnly: Boolean = false, val diffOnly: Boolean = false, val baselineFingerprint: String? = null)` in `SemanticScreenSnapshotBuilder.kt`.
   - **`interactive_only=true`**: Filters `SemanticScreenSnapshot.elements` to elements with `actions.isNotEmpty() || isEditable || isScrollable` and omits verbose `nodePath` / non-interactive metadata.
   - **`diff_only=true`**:
     - In `ActAndSettleResult`: omits unchanged `elements` (or returns only `added_elements`, `removed_element_ids`, `changed_elements`, and `defects` delta relative to `before`).
     - In `GET /v1/screen?diff_only=true&baseline_fingerprint=<fp>`: if `snapshot.screenFingerprint == baselineFingerprint`, returns `{ "unchanged": true, "screen_fingerprint": ..., "touch_target_violations_count": ..., "layout_issues_count": ... }` (~150 bytes instead of 10–30 KB).
   - Expose `interactive_only` and `diff_only` on `GET /v1/screen`, `POST /v1/act`, `POST /v1/act/batch`, `DevServerClient`, and MCP `fd_screen` / `fd_act` (`FlowDebuggerMcpServer.kt#L250-L283`).

---

## 5. Security & Concurrency Pre-Mortem (5-Vector)

| # | Threat / Failure Vector | Mitigation |
|---|---|---|
| **1** | **Loopback Token & Discovery File Leakage on Android** (`flow_debugger_devserver.json` readable by other apps or leaked in release builds) | Write `flow_debugger_devserver.json` strictly to `application.filesDir` with `Context.MODE_PRIVATE` (`0600`), never `/sdcard/` or `/data/local/tmp/`. Gate auto-start behind `isAppDebuggable(application)` (`enableDevServer = isDebuggable`), and require `X-FlowDebugger-Token` (constant-time comparison in `DevServerRouter.authorizeRequest`) on all non-health routes. |
| **2** | **HTTP/1.1 Keep-Alive Desynchronization / Slowloris Socket Exhaustion** (partial body reads or leaked idle sockets exhausting `JvmLoopbackDevServer` `clientGate`) | Enforce strict `Content-Length` framing (existing `HttpFrameCodec` cap) and `soTimeout = 15_000` on keep-alive loops; close socket immediately on any framing error or `Connection: close`. In `LoopbackSocketClient`, pool at most 2 idle sockets per port with 10s max age and 1-shot transparent retry on `EOF`/broken pipe. |
| **3** | **Stale Pre-Action Snapshot Cache False Hit** (UI mutates between `fd_screen` and `fd_act` without `FlowDebuggerController` noticing, corrupting `ActAndSettleResult` diff) | Key `CachedSemanticSnapshot` by `(layoutSignature, minTouchTargetDp)` where `layoutSignature` is recomputed cheaply from the live Compose/View root (or tree generation counter) before accepting a cache hit; invalidate on any step dispatch, manifest reload, or screen transition. |
| **4** | **Bitmap / Encoding OOM on High-DPI Emulators** (`PlatformScreenCapture` allocating full-res + scaled `Bitmap` + Base64 string simultaneously) | Clamp `scale` to `[0.25f, 1.0f]`, recycle the source/intermediate `Bitmap` inside `try/finally` immediately after `compress()`, and stream into a bounded `ByteArrayOutputStream`. |
| **5** | **Deferred `clearAuditArtifacts` / `logcat` Cursor Race** (omitting pre-broadcast cleanup causes `pullAuditJsonOnce` to read a stale file from a previous run) | Tag every `AUDIT_LAYOUT` and `STATUS` broadcast with a monotonic `req_id`; `OrderedBroadcastResult` and file/logcat fallback parsers verify `req_id` match before accepting any payload. |

---

## 6. Exact Verification Commands

Run all unit, integration, and native CLI suites after each PR in the DAG:

```bash
# 1. Shared KMP + Android Host + Desktop JVM tests in :flow-debugger
./gradlew :flow-debugger:testDebugUnitTest :flow-debugger:desktopTest

# 2. iOS Simulator tests (on macOS with Xcode)
./gradlew :flow-debugger:iosSimulatorArm64Test

# 3. CLI JVM + Native (macosArm64) tests and binary assembly
./gradlew :cli:jvmTest :cli:macosArm64Test :cli:assemble

# 4. Full verification gate across both modules
./gradlew :flow-debugger:check :cli:check
```
