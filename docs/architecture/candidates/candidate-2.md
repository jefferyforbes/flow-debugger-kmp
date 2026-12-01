# Architect Candidate 2 — Posture B: Decoupled Reactive / Clean Architecture

## 1. Executive Summary

This architecture addresses the 5 emulator debugging speedups in `/Users/jefferyforbes/Development/flow-debugger-kmp` through **Posture B (Decoupled Reactive / Clean Architecture)**: strict separation of concerns, pure domain contracts and state machines in `commonMain`, unidirectional `StateFlow`/event streaming, and hard boundary isolation across **Syntactic**, **Semantic**, and **Pragmatic** semiotic layers.

Rather than embedding ADB discovery, bitmap scaling, HTTP keep-alive pooling, or diffing heuristics directly inside imperative handlers (`FlowDebugger.init()`, `DevServerRouter`, `FlowDebuggerMcpServer`, `AdbAuditClient`, `AutonomousCrawlerEngine`), Posture B isolates each capability behind a pure domain contract:
1. **Lifecycle-Bound DevServer State**: `FlowDebugger` (`androidMain`) delegates DevServer ownership to an isolated, generation-guarded `DevServerLifecycleController` exposing `StateFlow<DevServerHandleState>`, while `DevServerClient` (`cli`) resolves ADB-forwarded endpoints through a pure `EndpointDiscoveryPipeline` with an injected `AdbForwardPort` boundary.
2. **Pure Capture Spec & Router Routing**: `PlatformScreenCapture` (`commonMain` expect/actual) accepts an immutable `CaptureOptions(scale, format, quality)` value object; `FlowDebuggerMcpServer.executeCaptureTool` routes through `CliDevServerBridge` -> `DevServerClient.captureImage(...)` -> `DevServerRouter` (`GET /v1/capture`) with `Adb` fallback only when no DevServer endpoint is reachable.
3. **Reactive Batch Reducer & Persistent Transport Pool**: `DevServerRouter` adds `POST /v1/act/batch` backed by a pure `BatchActReducer` state machine (`commonMain`) that sequences steps, short-circuits on failure, and emits a single `BatchActResult`; `LoopbackSocketClient` (`jvmMain` / `nativeMain`) delegates connection reuse to a bounded `KeepAliveConnectionPool` keyed by `(host, port)` with `Content-Length` framing.
4. **Pure Session Cache & Adaptive Settlement**: `AdbAuditClient` isolates `wm density` / `wm size` into an immutable `DisplayMetricsCache` (session-scoped, invalidated on device/config change) and defers `captureLogcatCursor()` / `clearAuditArtifacts()` lazily until ordered broadcast fallback is actually needed. `AutonomousCrawlerEngine` replaces blind `delayMs` sleeps with a reactive `SettlementStrategy` (`EventDriven` when DevServer/frame-settlement is active vs `BoundedPoll` fallback).
5. **Unidirectional Snapshot Cache & Diff Projection**: `FlowDebuggerController` maintains a `StateFlow<CachedScreenSnapshot?>` keyed by `LayoutSignature` (derived from activity, viewport, and node tree digest) and invalidated on `updateLastAuditReport` / `loadManifestJson` / `clearScenarioState`. `DevServerRouter` (`GET /v1/screen`, `POST /v1/act`) and `FlowDebuggerMcpServer` (`fd_screen`, `fd_act`) project compact `interactive_only=true` and `diff_only=true` views via a pure `SemanticSnapshotProjector`.

---

## 2. 3D Concurrency Scope (Files, Modules, Layers)

| Dimension | Scope Boundary | Included Artifacts | Excluded / Untouched |
|---|---|---|---|
| **Dimension 1: Files** | Explicit file ownership per workstream | **`:flow-debugger` (`commonMain`)**: `FlowDebuggerController.kt`, `DevServerRouter.kt`, `HttpFrameCodec.kt`, `PlatformScreenCapture.kt`, `ScreenCaptureOutcome.kt`, `SemanticScreenSnapshot.kt`, `SemanticScreenSnapshotBuilder.kt`, plus new pure contracts (`CaptureOptions.kt`, `BatchActModels.kt`, `SemanticSnapshotProjector.kt`).<br>**`:flow-debugger` (`androidMain`)**: `FlowDebugger.kt`, `FlowDebuggerDevServer.android.kt`, `PlatformScreenCapture.android.kt`.<br>**`:flow-debugger` (`jvmCommonMain`)**: `JvmLoopbackDevServer.kt`.<br>**`:flow-debugger` (`desktopMain`, `iosMain`)**: `PlatformScreenCapture.desktop.kt`, `PlatformScreenCapture.ios.kt` (signature alignment).<br>**`:cli` (`commonMain`, `jvmMain`, `nativeMain`)**: `DevServerClient.kt`, `CliDevServerBridge.kt`, `FlowDebuggerMcpServer.kt`, `LoopbackSocketClient.kt`, `LoopbackSocketClient.jvm.kt`, `LoopbackSocketClient.native.kt`, `AdbAuditClient.kt`, `AutonomousCrawlerEngine.kt`, `FlowDebuggerCli.kt`. | Compose UI drawer tabs (`FlowDebuggerDrawerTabs.kt`), `WindowCallbackWrapper.kt`, `UiAutomatorDumpParser.kt` XML parsing rules, `LayoutDefectDetector.kt` heuristics. |
| **Dimension 2: Modules** | `:flow-debugger` (SDK) & `:cli` (Host Tooling) | `:flow-debugger` owns in-process server, controller state, and platform capture/settlement.<br>`:cli` owns host-side transport, ADB orchestration, MCP server, and crawler. | No new Gradle modules; no `:flow-debugger` dependency on `:cli` or vice versa (wire contract via JSON/HTTP schemas). |
| **Dimension 3: Layers** | Clean Architecture + Semiotic Separation | **Domain (`commonMain` pure)**: State machines, snapshot cache keys, diff/projection reducers, capture/batch contracts.<br>**Infrastructure (`androidMain`, `jvmCommonMain`, `jvmMain`, `nativeMain`)**: `ServerSocket`, POSIX/JVM TCP pools, `Bitmap` encoding, `adb` process execution.<br>**Presentation/Adapter (`DevServerRouter`, `FlowDebuggerMcpServer`, `FlowDebuggerCli`)**: HTTP routing, MCP JSON-RPC tool adapters, CLI flags. | Domain layer never imports `java.net.*`, `android.graphics.*`, `platform.posix.*`, or `CliRuntime`. |

---

## 3. Semiotic Contract (Syntactic / Semantic / Pragmatic)

| Semiotic Layer | Responsibility | Concrete Boundaries in This Design |
|---|---|---|
| **Syntactic** *(Wire, Bytes, Framing, Process I/O)* | Serialization, HTTP/1.1 framing, socket lifecycle, bitmap compression, ADB command formatting. | • `HttpFrameCodec` (`flow-debugger/src/commonMain/.../server/HttpFrameCodec.kt`): parses `Content-Length` & `Connection: keep-alive` headers; emits persistent-connection responses.<br>• `LoopbackSocketClient.jvm.kt` & `LoopbackSocketClient.native.kt`: manages pooled TCP sockets and byte-exact `Content-Length` reads.<br>• `PlatformScreenCapture.android.kt`: encodes `Bitmap` to `PNG`, `WEBP_LOSSY`/`WEBP`, or `JPEG` at requested `scale`.<br>• `AdbAuditClient`: executes `adb shell` / `adb forward` subprocesses. |
| **Semantic** *(Pure Domain Models, State Machines, Invariants)* | Deterministic state transitions, cache keys, diffing, projection, and validation without side effects. | • `FlowDebuggerController` (`StateFlow<CachedScreenSnapshot?>`): stores `LayoutSignature`-keyed snapshots and invalidates monotonically on state/report mutations.<br>• `SemanticSnapshotProjector` (pure): filters `interactive_only` elements and computes `SemanticScreenDiff` (`added`, `removed`, `changed`, `unchanged_count`) for `diff_only=true`.<br>• `BatchActReducer` (pure): validates step sequence bounds (`1..MAX_BATCH_STEPS`), tracks per-step outcomes, and short-circuits on first `Failed`/`Unsupported` step.<br>• `DisplayMetricsCache` & `EndpointDiscoveryPolicy` (pure): deterministic TTL/invalidation and source precedence (`env` -> `simctl` -> `adb_forward` -> `desktop_instances`). |
| **Pragmatic** *(Orchestration, Platform Lifecycle, Agent/User Intent)* | Coordinating SDK init, HTTP endpoints, MCP tool schemas, and crawler loops. | • `FlowDebugger.init()` (`androidMain`): wires `FlowDebuggerDevServer` into debuggable lifecycle with generation-safe cleanup in `resetForTesting()`.<br>• `DevServerRouter` (`commonMain`): exposes `GET /v1/capture`, `POST /v1/act/batch`, and compact query/body flags on `GET /v1/screen` & `POST /v1/act`.<br>• `FlowDebuggerMcpServer` (`cli`): exposes `scale`, `format`, `steps_json`, `interactive_only`, `diff_only` on `fd_capture`, `fd_act`, `fd_screen`.<br>• `AutonomousCrawlerEngine` (`cli`): consumes `SettlementStrategy` to skip blind `delayMs` when DevServer settlement is active. |

---

## 4. Detailed Design for All 5 Items

### Item 1: Wire `FlowDebuggerDevServer` into Android `FlowDebugger.init()` + Auto `adb forward` Discovery in `DevServerClient`

**Current State (Grounded)**:
- `FlowDebugger.init()` (`flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/FlowDebugger.kt:201-232`) registers `lifecycleBridge` and `FlowDebuggerBroadcastReceiver` via `completePlatformRegistrationsLocked` (`L252-261`), but never starts `FlowDebuggerDevServer` (`flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/server/FlowDebuggerDevServer.android.kt:20-29`).
- `FlowDebuggerDevServer.android.kt:25-28` delegates to `JvmLoopbackDevServer.start(port, dispatcher)` without passing a `discoveryWriter` or `onStop` hook.
- `DevServerClient.resolveEndpoint` (`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/DevServerClient.kt:25-29`) checks `resolveFromEnvironment()`, `resolveFromSimctlContainer()`, and `resolveFromDesktopInstances()`; `resolveAutoEndpoint` (`L31-40`) explicitly returns `null` when `!device.isNullOrBlank() || hasAdbDevice()`.

**Posture B Design**:
1. **Android `DevServerLifecycleHolder` (`androidMain`)**:
   - Introduce an internal state-machine holder inside `FlowDebugger` (or package-internal `AndroidDevServerHost`) holding `MutableStateFlow<FlowDebuggerDevServer.Handle?>(null)` guarded by `initLock` and `initGeneration`.
   - Extend `FlowDebugger.init(...)` with `@JvmOverloads` parameter `enableDevServer: Boolean = true` (effective only when `isAppDebuggable(application)` is true, or `enableInRelease && enableDevServer`).
   - Inside `completePlatformRegistrationsLocked` (`FlowDebugger.kt:252`), if `enableDevServer && devServerHandle == null`, start `FlowDebuggerDevServer.start(port = 0, discoveryId = application.packageName, dispatcher = ioDispatcher)`.
   - **Discovery File & Security**: `FlowDebuggerDevServer.android.kt` passes a `discoveryWriter` to `JvmLoopbackDevServer.start` that writes `flow_debugger_devserver.json` (`{"port": <boundPort>, "token": "<hex>", "platform": "android", "package": "<pkg>"}`) into `application.filesDir` (mode `MODE_PRIVATE`, readable via `adb shell run-as <pkg> cat files/flow_debugger_devserver.json` on debuggable builds—never world-readable `/sdcard`).
   - `FlowDebugger.resetForTesting()` (`FlowDebugger.kt:156-197`) stops and clears `devServerHandle` outside `initLock` alongside `jobToCancel?.cancel()`.
2. **CLI `AdbDevServerDiscovery` (`cli/commonMain`)**:
   - Decouple ADB port-forwarding from `DevServerClient` via a pure `EndpointDiscoveryPort` interface with an `AdbForwardAdapter` implementation:
     1. Read `files/flow_debugger_devserver.json` from target `pkg` (resolved via `targetPackage ?: adbClient.resolveActivePackage()`) using `adb -s <device> shell run-as <pkg> cat files/flow_debugger_devserver.json`.
     2. Parse `remotePort` and `token` via `DevServerClient.parseEndpointFile` (`DevServerClient.kt:69-76`).
     3. Reuse an existing `adb forward --list` mapping `tcp:<localPort> tcp:<remotePort>` if present; otherwise run `adb -s <device> forward tcp:0 tcp:<remotePort>` to allocate an ephemeral host port without collisions.
     4. Return `EndpointConfig(port = localPort, token = token, platform = "android")` and verify via `isHealthy(endpoint)` (`DevServerClient.kt:78-81`).
   - Update `DevServerClient.resolveAutoEndpoint` (`L31-40`) so when `hasAdbDevice()` is true, it invokes `resolveFromAdbForward(device, targetPackage)` before returning `null`.

---

### Item 2: Route `fd_capture` (and `capture`) through `DevServerRouter` (`GET /v1/capture`) + Downscaling (`scale`) and WebP/JPEG `format` in `PlatformScreenCapture`

**Current State (Grounded)**:
- `DevServerRouter.handleCapture` / `handleCaptureSync` (`DevServerRouter.kt:96, 162, 353-408`) already exists and `DevServerClient.capturePng` (`DevServerClient.kt:101-117`) calls `GET /v1/capture`.
- However, `FlowDebuggerMcpServer.executeCaptureTool` (`FlowDebuggerMcpServer.kt:393-414`) bypasses `CliDevServerBridge` and always shells out to `executeCliTool("capture", driver, device, pkg, cmdArgs)`.
- `PlatformScreenCapture` (`flow-debugger/src/commonMain/.../inspector/PlatformScreenCapture.kt:6-9`) only defines `fun capturePng(): ScreenCaptureOutcome`, and `PlatformScreenCapture.android.kt:62-82` (`drawViewToPng`) hardcodes `Bitmap.CompressFormat.PNG` at full `decorView.width x decorView.height`.

**Posture B Design**:
1. **Pure `CaptureOptions` Contract (`commonMain`)**:
   - Define `enum class CaptureFormat { PNG, WEBP, JPEG }` and `data class CaptureOptions(val scale: Float = 1.0f, val format: CaptureFormat = CaptureFormat.PNG, val quality: Int = 85)` with `init` invariants (`scale in 0.1f..1.0f`, `quality in 1..100`).
   - Update `ScreenCaptureOutcome.Captured` (and `PlatformScreenCapture`) to carry `format: CaptureFormat` alongside `bytes: ByteArray, widthPx: Int, heightPx: Int` (retaining `capturePng()` as a default-arg / convenience wrapper for source compatibility).
2. **Platform Implementation (`androidMain`, `desktopMain`, `iosMain`)**:
   - In `PlatformScreenCapture.android.kt`, compute target dimensions `targetW = (width * options.scale).roundToInt().coerceAtLeast(1)` and `targetH = (height * options.scale).roundToInt().coerceAtLeast(1)`. When `scale < 1.0f`, scale using `Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)` (recycling the unscaled bitmap in `finally`).
   - Map `CaptureFormat.PNG -> Bitmap.CompressFormat.PNG (100)`, `WEBP -> Bitmap.CompressFormat.WEBP_LOSSY` (API 30+, fallback `WEBP` on older APIs), `JPEG -> Bitmap.CompressFormat.JPEG`.
3. **Router, Client, Bridge, and MCP Wiring**:
   - `DevServerRouter.handleCapture` parses `scale` (`Float`, clamped `0.1f..1.0f`), `format` (`png|webp|jpeg`), and `quality` (`1..100`) from `request.query`, passing `CaptureOptions` to `PlatformScreenCapture.capture(options)` and returning `"format": options.format.name.lowercase()` in `encodeCaptureOutcome` (`DevServerRouter.kt:395-408`).
   - `DevServerClient.captureImage(endpoint, ..., options: CaptureOptions)` appends `scale`, `format`, `quality` query params.
   - `CliDevServerBridge.capture(...)` resolves DevServer endpoint when `driver` is `"devserver"` or `"auto"` (with ADB forward), fetches base64 bytes from `GET /v1/capture`, applies optional `CaptureAnnotationRenderer` banner if requested, and writes to `outPath` (falling back to `adb screencap` only when DevServer is unavailable and `driver != "devserver"`).
   - `FlowDebuggerMcpServer.executeCaptureTool` (`L393-414`) adds `scale` and `format` to `fd_capture` tool schema (`L162`) and delegates to `CliDevServerBridge.capture(...)` first, eliminating `adb exec-out screencap` round-trips when DevServer is active.

---

### Item 3: Batch Micro-Sequences (`POST /v1/act/batch` + `steps_json` in `fd_act`) and HTTP/1.1 Keep-Alive / Connection Reuse in `LoopbackSocketClient`

**Current State (Grounded)**:
- `DevServerRouter` (`DevServerRouter.kt:95, 242-262`) handles single-step `POST /v1/act` via `handleAct(request, awaitSettlement = true)`.
- `FlowDebuggerMcpServer.executeActTool` (`FlowDebuggerMcpServer.kt:159, 263-283`) accepts only a single `step_json`.
- `LoopbackSocketClient.jvm.kt:19-26, 50` and `LoopbackSocketClient.native.kt:41-73, 94` open a fresh TCP socket per request, send `Connection: close`, and read until EOF (`readAllBytes()` / `recvAll()`).
- `JvmLoopbackDevServer.handleClientSocket` (`JvmLoopbackDevServer.kt:157-175`) handles exactly one request per accepted socket and closes it via `socket.use`.

**Posture B Design**:
1. **Pure `BatchActReducer` & `POST /v1/act/batch` (`commonMain`)**:
   - Define `BatchActRequest(steps: List<FlowStep>, timeoutMs: Long, minQuietFrames: Int, minTouch: Int, stopOnFailure: Boolean = true, interactiveOnly: Boolean = false, diffOnly: Boolean = false)` and `BatchActResult(executedSteps: Int, totalSteps: Int, allSettled: Boolean, failedStepIndex: Int?, stepResults: List<BatchStepSummary>, before: SemanticScreenSnapshot?, after: SemanticScreenSnapshot?, diff: SemanticScreenDiff?)`.
   - Enforce a hard upper bound (`MAX_BATCH_STEPS = 16`) in `BatchActReducer` to prevent unbounded request execution.
   - `DevServerRouter` routes `POST /v1/act/batch` -> `handleActBatch(request)`:
     - Captures `preSnapshot` once (using the cached snapshot from Item 5 if valid!).
     - Loops over `steps`: dispatches via `PlatformDispatcher.dispatchStepOutcome(step)`, awaits `PlatformSettlementMonitor.awaitSettled(timeoutMs, minQuietFrames)` after each dispatched step, and short-circuits immediately if `stopOnFailure` is true and a step returns `Failed` or `Unsupported` (or fails to settle if strict).
     - Performs **one** final `PlatformDispatcher.auditLayoutOutcome(minTouch)` after the batch completes, avoiding $N$ redundant layout tree traversals.
   - `FlowDebuggerMcpServer.executeActTool` (`L159, 263-283`) accepts optional `steps_json` (JSON array of `FlowStep` objects) mutually exclusive with `step_json`, routing to `DevServerClient.dispatchActBatchJson(...)` (`POST /v1/act/batch`).
2. **HTTP/1.1 Keep-Alive & `Content-Length` Framing (`HttpFrameCodec`, `JvmLoopbackDevServer`, `LoopbackSocketClient`)**:
   - **Server side (`JvmLoopbackDevServer.handleClientSocket`, `L157-175`)**: Loop while `isActive && running.get() && !client.isClosed` reading requests with `HttpFrameCodec.readRequest`. Respect `Connection: close` header; otherwise emit `Connection: keep-alive` and `Keep-Alive: timeout=30, max=100` in `HttpFrameCodec.formatResponse` with explicit `Content-Length`.
   - **Client side (`LoopbackSocketClient.jvm.kt` & `LoopbackSocketClient.native.kt`)**:
     - Introduce a thread-safe/mutex-guarded `KeepAliveConnectionPool` (bounded, e.g., max 4 idle connections per `(port)`, idle TTL 30s).
     - Send `Connection: keep-alive` instead of `Connection: close`.
     - Replace EOF-based `readAllBytes()` / `recvAll()` with a deterministic HTTP/1.1 response frame reader: read until `\r\n\r\n`, parse `Content-Length` (or `Connection: close` fallback), and read exact body bytes.
     - If a pooled socket fails on write or returns EOF before headers (stale server close), evict it and retry **once** on a fresh socket (safe for idempotent `GET`s and pre-write failures; for `POST` mid-read failures, return transport error without blind retry).

---

### Item 4: Eliminate Redundant `adb` Calls (`wm density`/`wm size` Caching, Deferred `captureLogcatCursor`/`clearAuditArtifacts`) and Blind `delayMs` Sleeps in `AdbAuditClient` and `AutonomousCrawlerEngine`

**Current State (Grounded)**:
- `AdbAuditClient.captureViaUiAutomator` (`AdbAuditClient.kt:171-172, 236-254`) executes `adb shell wm density` and `adb shell wm size` on **every** fallback audit.
- `AdbAuditClient.captureViaSdkWithFallback` (`AdbAuditClient.kt:119-121`) unconditionally calls `captureLogcatCursor()` (`L293`) and `clearAuditArtifacts(pkg)` (`L50-55`, which runs 2 `adb shell rm` commands) **before** sending `triggerAudit(..., ordered = true)` (`L121`), even though `resolveOrderedAuditReply` (`L124-126, 149-160`) usually succeeds inline!
- `AutonomousCrawlerEngine` (`AutonomousCrawlerEngine.kt:201, 352, 358, 365, 469, 475, 559`) invokes `ctx.sleepFn(ctx.config.delayMs)` (and `ENVIRONMENT_SETTLE_DELAY_MS` / `INPUT_FOCUS_DELAY_MS`) even when running over DevServer where frame settlement is deterministic.

**Posture B Design**:
1. **Session-Scoped `DisplayMetricsCache` in `AdbAuditClient`**:
   - Extract a pure `DisplayMetricsCache(var density: Float? = null, var sizePx: Pair<Int, Int>? = null)` scoped to the `AdbAuditClient` instance (and keyed by active ADB device serial if multi-device).
   - `queryDisplayDensity()` and `queryScreenSizeDp(density)` return cached values immediately unless `invalidateDisplayMetrics()` is called (e.g., after `DeviceSetup.apply` / `reset` or an orientation change detected in `dumpsys` / audit report). Saves 2 `adb` subprocess spawns per UIAutomator audit.
2. **Lazy Fallback Artifact/Cursor Acquisition in `AdbAuditClient.captureViaSdkWithFallback` (`L112-141`)**:
   - Send `triggerAudit(pkg, minTouchTargetDp, reqId = reqId, ordered = true)` **first** with a unique `reqId` (`nextReqId()`).
   - If `resolveOrderedAuditReply(pkg, broadcastRes)` returns an inline JSON or valid `FilePointer` matching `reqId`, return `markSdkSuccess(...)` immediately—**0 `logcat` calls, 0 `rm -f` calls**.
   - Only when ordered reply is absent (async spill/logcat path) and not `explicitUnhandled`, capture `cursor` / poll `pullAuditJsonOnce(pkg, cursor)` (filtering by `reqId` so stale files from prior runs cannot collide without needing pre-emptive `rm -f`).
3. **Reactive `SettlementStrategy` in `AutonomousCrawlerEngine`**:
   - Introduce `sealed interface SettlementStrategy`:
     - `EventDriven`: When `DevServer` is active, actions execute via `POST /v1/act` (which awaits `PlatformSettlementMonitor.awaitSettled`), so `AutonomousCrawlerEngine` sets post-action `ctx.sleepFn` to a no-op (`0ms`) and skips blind `delayMs` / `INPUT_FOCUS_DELAY_MS` sleeps.
     - `BoundedPoll(delayMs: Long)`: Retained only for legacy `uiautomator` / `adb input` paths where no in-process choreographer signal exists.

---

### Item 5: Cache Pre-Action `SemanticScreenSnapshot` in `FlowDebuggerController` (Keyed by Layout Signature) and Support `interactive_only=true` / `diff_only=true` Compact Payloads in `fd_screen` / `fd_act`

**Current State (Grounded)**:
- `FlowDebuggerController` (`FlowDebuggerController.kt:157-158, 296-298`) stores `_lastAuditReport: MutableStateFlow<LayoutAuditReport?>`, but `DevServerRouter.handleAct` (`DevServerRouter.kt:248, 298-300`) calls `captureSnapshotOrEmpty(parsed.minTouch)` which unconditionally runs a full `PlatformDispatcher.auditLayoutOutcome(minTouch)` **before** dispatching the step, then runs a **second** full `PlatformDispatcher.auditLayoutOutcome(minTouch)` **after** settlement (`L256`).
- `DevServerRouter.handleScreen` (`L194-207`) and `buildActResponse` (`L276-296`) always serialize the full `SemanticScreenSnapshot` (`SemanticScreenSnapshot.kt:11-47`) with all elements and full `before`/`after` snapshots.

**Posture B Design**:
1. **Reactive Snapshot Cache in `FlowDebuggerController`**:
   - Add a pure `CachedScreenSnapshot(val signature: LayoutSignature, val minTouchDp: Int, val snapshot: SemanticScreenSnapshot, val timestampMs: Long)` and expose `val cachedScreenSnapshot: StateFlow<CachedScreenSnapshot?>` on `FlowDebuggerController`.
   - `LayoutSignature` is a lightweight value object `(activeScreen: String, elementCount: Int, rootBoundsHash: Int, manifestEpoch: Long)` computed deterministically from `LayoutAuditReport` + `FlowDebuggerController` state.
   - **Cache Population & Monotonic Invalidation**:
     - Whenever `updateLastAuditReport(report)` (`FlowDebuggerController.kt:296`) is called (e.g., from `GET /v1/screen`, `GET /v1/audit`, or post-`POST /v1/act`), `FlowDebuggerController` builds and caches `CachedScreenSnapshot` via `SemanticScreenSnapshotBuilder.fromReport(report)`.
     - Any state-mutating controller action (`loadManifestJson`, `clearScenarioState`, `setActivePreset`, `setLayoutBoundsEnabled`, `setTouchTargetOverlayEnabled`, `reset`) or `minTouchDp` mismatch atomically invalidates `_cachedScreenSnapshot.value = null`.
     - In `DevServerRouter.handleAct` / `handleActBatch`, `resolvePreSnapshot(minTouch)` checks `FlowDebuggerController.cachedScreenSnapshot.value`: if non-null, `minTouchDp == minTouch`, and `signature.activeScreen == activeScreenName.value` (within a configurable staleness window, e.g. `10_000ms`), reuse it directly—cutting layout audits per `act` from **2 to 1** (50% reduction).
2. **Pure `SemanticSnapshotProjector` for `interactive_only=true` & `diff_only=true`**:
   - Define `SemanticSnapshotProjector` (`commonMain`):
     - `project(snapshot: SemanticScreenSnapshot, interactiveOnly: Boolean): SemanticScreenSnapshot`: when `interactiveOnly == true`, retains only elements where `actions.isNotEmpty() || isEditable || isScrollable` and omits verbose `nodePath` / `boundsDp` if redundant, preserving `totalInteractiveElements` and `defects`.
     - `diff(before: SemanticScreenSnapshot, after: SemanticScreenSnapshot, interactiveOnly: Boolean): SemanticScreenDiff`: computes `added: List<ActionableElement>`, `removedIds: List<String>`, `changed: List<ActionableElement>`, `unchangedCount: Int`, and `screenChanged: Boolean`.
   - **Wire & MCP Integration**:
     - `GET /v1/screen?interactive_only=true` (`DevServerRouter.handleScreen`) and `fd_screen(interactive_only=true)` (`FlowDebuggerMcpServer.executeScreenTool`, `DevServerClient.fetchScreenJson`).
     - `POST /v1/act` / `POST /v1/act/batch` (`diff_only=true`, `interactive_only=true`) and `fd_act(diff_only=true, interactive_only=true)`: when `diff_only=true`, `ActAndSettleResult` omits full `before`/`after` element lists and emits the compact `SemanticScreenDiff` + `defects` delta, minimizing MCP token payload size.

---

## 5. Security & Concurrency Pre-Mortem (5-Vector)

| # | Vector | Failure Mode | Posture B Mitigation |
|---|---|---|---|
| 1 | **Auth / Token & ADB Forward Exposure** | Writing `flow_debugger_devserver.json` to shared storage or exposing `127.0.0.1:<port>` on Android allows another local app or host process to read the bearer token or inject UI steps. | Write discovery JSON strictly to `application.filesDir` (`MODE_PRIVATE`, accessible only to the app UID and `adb shell run-as <pkg>` on `FLAG_DEBUGGABLE` builds). Keep `ServerSocket` bound to `InetAddress.getByName("127.0.0.1")` (`JvmLoopbackDevServer.kt:60`), enforce `constantTimeEquals` on `X-FlowDebugger-Token` (`DevServerRouter.kt:118-123`), and gate DevServer startup on `isAppDebuggable(application)` (`FlowDebugger.kt:274-277`). |
| 2 | **Keep-Alive Framing & Socket Pool Desync** | Reading until EOF on a persistent connection hangs until `soTimeout` (5000ms), or a half-closed pooled socket causes stale-data corruption across sequential CLI/MCP calls. | Require explicit `Content-Length` in `HttpFrameCodec.formatResponse` and `LoopbackSocketClient` frame reader (never read-until-EOF on keep-alive). Enforce single-owner checkout from `KeepAliveConnectionPool` (synchronized/mutex-guarded), evict on any framing mismatch or timeout, and allow at most 1 automatic retry only on pre-response socket errors for idempotent requests. |
| 3 | **Stale Snapshot Cache / Layout Signature Collisions** | Reusing a cached `SemanticScreenSnapshot` after an animation, dialog, or background state change produces a false `diff_only` result in `fd_act`. | Key `CachedScreenSnapshot` by `(activeScreen, manifestEpoch, minTouchDp, timestampMs)` and invalidate `_cachedScreenSnapshot` on every `FlowDebuggerController` state transition (`loadManifestJson`, `clearScenarioState`, `setActivePreset`, overlay toggles). Bound cache TTL (e.g., 10s) and allow `fresh=true` query override to bypass cache. |
| 4 | **Batch Action Partial Failure & Cancellation** | A 10-step `POST /v1/act/batch` fails at step 3 or client disconnects mid-batch, leaving the UI in an inconsistent state or leaking coroutine work. | `BatchActReducer` short-circuits on the first `Failed`/`Unsupported` step when `stopOnFailure=true`, records `failedStepIndex` and `executedSteps`, and still performs a single post-batch `auditLayoutOutcome` so the agent sees the exact resulting screen state. Bound batch size (`MAX_BATCH_STEPS = 16`) and propagate `CancellationException` cleanly. |
| 5 | **Thread / Looper & Main-Thread Capture Deadlock** | `PlatformScreenCapture.android.kt:44-58` posts to `Handler(mainLooper)` and blocks with `CountDownLatch.await(2000ms)`; if called synchronously from a coroutine holding a lock also needed by the main thread, deadlock occurs. | Never hold `FlowDebuggerController.mutex` or `FlowDebugger.initLock` across `PlatformScreenCapture.capture(...)` or `PlatformDispatcher.auditLayoutOutcome(...)`. Dispatch `JvmLoopbackDevServer` client handlers on `Dispatchers.IO` (`JvmLoopbackDevServer.kt:71`) and enforce `MAIN_CAPTURE_TIMEOUT_MS` (`2_000L`) with guaranteed `bitmap.recycle()` in `finally`. |

---

## 6. Exact Verification Commands

Run all module unit, host, desktop UI, and native CLI test suites after implementation:

```bash
# 1. Core KMP library: Android host unit tests (FlowDebugger.init, DevServer, Capture, Controller)
./gradlew :flow-debugger:testAndroidHostTest

# 2. Core KMP library: Desktop JVM tests (DevServerRouter, DesktopDevServerIntegrationTest, Overlay)
./gradlew :flow-debugger:desktopTest

# 3. CLI module: JVM unit & integration tests (DevServerClient, LoopbackSocketClient, MCP, Crawler, AdbAuditClient)
./gradlew :cli:jvmTest

# 4. CLI module: Kotlin/Native macosArm64 unit & integration tests (LoopbackSocketClient.native, CLI commands)
./gradlew :cli:macosArm64Test

# 5. Full verification gate (all host + JVM + Native tests across both modules)
./gradlew :flow-debugger:testAndroidHostTest :flow-debugger:desktopTest :cli:jvmTest :cli:macosArm64Test
```
