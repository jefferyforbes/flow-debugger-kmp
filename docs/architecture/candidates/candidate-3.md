# Candidate 3: Zero-Cost / High-Performance Systems Architecture (Posture C)

**Architect Posture**: Zero unnecessary allocations, minimal lock contention, optimal algorithmic/I/O latency, persistent connections, and sub-15ms native CLI / loopback execution.

---

## 1. Executive Summary

Current emulator and loopback debugging latency in `flow-debugger-kmp` is dominated by **per-request TCP teardown**, **redundant out-of-process `adb` invocations**, **unbounded full-resolution PNG encoding**, **blind `delayMs` sleeps**, and **repeated full-tree `SemanticScreenSnapshot` serialization**.

Posture C eliminates every avoidable syscall, socket handshake, bitmap allocation, and JSON re-serialization on the hot path:
1. **Zero-Config Android Loopback + Memoized `adb forward`**: `FlowDebugger.init()` starts `FlowDebuggerDevServer` asynchronously on `ioDispatcher` in debuggable builds, exposing an atomic handle and writing a compact discovery file. `DevServerClient` auto-provisions `adb forward tcp:0 tcp:<port>` once per `(device, package)` and caches the endpoint in-memory.
2. **In-Process Scaled WebP/JPEG Capture**: `FlowDebuggerMcpServer.executeCaptureTool` routes directly through `CliDevServerBridge.captureScreenshot` -> `GET /v1/capture`, bypassing CLI subprocess/fallback overhead. `PlatformScreenCapture` adds native-level `scale` downsampling and `webp`/`jpeg` encoding before base64/binary framing, cutting payload size by 75–92%.
3. **HTTP/1.1 Keep-Alive + Single-Round-Trip Batching**: `HttpFrameCodec`, `JvmLoopbackDevServer`, and `LoopbackSocketClient` (`nativeMain` POSIX + `jvmMain` Socket) upgrade to persistent `Connection: keep-alive` with `TCP_NODELAY` and a 1-slot per-endpoint socket cache. `POST /v1/act/batch` (`steps_json` in `fd_act`) executes `N` steps in-process with 1 pre-snapshot and 1 post-snapshot.
4. **Zero-Redundancy ADB & Event-Driven Crawl**: `AdbAuditClient` caches `wm density`/`wm size` per device serial and defers `captureLogcatCursor()` / `clearAuditArtifacts()` until ordered-broadcast reply actually misses. `AutonomousCrawlerEngine` replaces blind `ctx.sleepFn(ctx.config.delayMs)` with settlement-driven gating.
5. **Lock-Free Snapshot Caching & Wire Projection**: `FlowDebuggerController` maintains a `@Volatile` `(layoutSignature, SemanticScreenSnapshot)` pair invalidated on `updateLastAuditReport` / step dispatch, eliminating redundant `SemanticScreenSnapshotBuilder.fromReport` passes in `handleAct`. `fd_screen` and `fd_act` support `interactive_only=true` and `diff_only=true` projections.

---

## 2. 3D Concurrency Scope (Files, Modules, Layers)

### Dimension 1: Files (Partitioned Ownership Globs)
| Component | Module | Owned File Paths |
| :--- | :--- | :--- |
| Android Server & Init | `flow-debugger` | `flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/FlowDebugger.kt`<br>`flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/server/FlowDebuggerDevServer.android.kt` |
| Loopback HTTP & Keep-Alive | `flow-debugger` | `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/server/HttpFrameCodec.kt`<br>`flow-debugger/src/jvmCommonMain/kotlin/com/jefferyforbes/flowdebugger/server/JvmLoopbackDevServer.kt`<br>`flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/server/DevServerRouter.kt` |
| Scaled Capture | `flow-debugger` | `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/inspector/PlatformScreenCapture.kt`<br>`flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/inspector/PlatformScreenCapture.android.kt`<br>`flow-debugger/src/iosMain/kotlin/com/jefferyforbes/flowdebugger/inspector/PlatformScreenCapture.ios.kt`<br>`flow-debugger/src/desktopMain/kotlin/com/jefferyforbes/flowdebugger/inspector/PlatformScreenCapture.desktop.kt` |
| Snapshot Cache & Projection | `flow-debugger` | `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/controller/FlowDebuggerController.kt`<br>`flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/inspector/SemanticScreenSnapshotBuilder.kt` |
| CLI Transport & Keep-Alive | `cli` | `cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/LoopbackSocketClient.kt`<br>`cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/LoopbackSocketClient.native.kt`<br>`cli/src/jvmMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/LoopbackSocketClient.jvm.kt`<br>`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/DevServerClient.kt`<br>`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/CliDevServerBridge.kt` |
| ADB & Crawler | `cli` | `cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/adb/AdbAuditClient.kt`<br>`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngine.kt` |
| MCP Server Surface | `cli` | `cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/mcp/FlowDebuggerMcpServer.kt` |

### Dimension 2: Modules
- **`flow-debugger` (In-App KMP SDK)**: Owns HTTP server socket lifecycle, request routing, `PlatformScreenCapture`, `FlowDebuggerController` snapshot cache, and `SemanticScreenSnapshotBuilder`. Must never depend on `cli`.
- **`cli` (Host Native/JVM CLI & MCP Server)**: Owns `LoopbackSocketClient` connection pooling, `DevServerClient` ADB forward discovery, `AdbAuditClient`, `AutonomousCrawlerEngine`, and `FlowDebuggerMcpServer`. Communicates with `flow-debugger` strictly over loopback HTTP/1.1 or ADB ordered broadcasts.

### Dimension 3: Clean Architecture Layers
- **Transport Layer** (`HttpFrameCodec`, `JvmLoopbackDevServer`, `LoopbackSocketClient`, `DevServerClient`): Framing, `Connection: keep-alive` socket reuse, `TCP_NODELAY`, `adb forward` resolution. Zero domain/UI state.
- **Application / Routing Layer** (`DevServerRouter`, `CliDevServerBridge`, `FlowDebuggerMcpServer`): Request validation, batch orchestration, query-flag projection (`interactive_only`, `diff_only`, `scale`, `format`).
- **Controller / Inspector Layer** (`FlowDebugger`, `FlowDebuggerController`, `PlatformScreenCapture`, `SemanticScreenSnapshotBuilder`): Lock-free snapshot memoization, bitmap scaling/encoding, layout audit.
- **External / Device Driver Layer** (`AdbAuditClient`, `AutonomousCrawlerEngine`): Cached display metrics, lazy logcat cursors, settlement-gated crawl loop.

---

## 3. Semiotic Contract

### Syntactic (Wire & CLI/MCP Schemas)
- `GET /v1/capture?bounds=<bool>&touch=<bool>&keep_overlays=<bool>&keep_pull_tab=<bool>&min_touch=<int>&scale=<float>&format=<png|webp|jpeg>&quality=<1..100>`
  - `scale`: clamped to `[0.25f, 1.0f]` (default `1.0f`).
  - `format`: `png` (default), `webp`, `jpeg`.
  - Response JSON preserves `width_px`, `height_px`, `byte_count`, `data` (base64), and sets `"format"` to the actual encoded format.
- `POST /v1/act/batch`
  - Request: `{"steps": [FlowStep, ...], "timeout_ms": 1500, "min_quiet_frames": 2, "min_touch": 48, "stop_on_error": true, "diff_only": false}`
  - Response: `{"dispatched": true, "completed_steps": N, "total_steps": M, "settled": true, "results": [StepOutcome...], "diff": ActAndSettleResult}`
- `GET /v1/screen?min_touch=<int>&interactive_only=<bool>` and `POST /v1/act` (`diff_only=<bool>`):
  - `interactive_only=true`: omits non-actionable `views` / `defects` noise where inapplicable, returning minimal actionable `elements` + `screenFingerprint`.
  - `diff_only=true`: omits full `screen` object in `ActAndSettleResult` when `screenChanged == false` or when caller only needs `addedElementIds`, `removedElementIds`, `currentFingerprint`, and delta defect counts.
- MCP `fd_act` accepts `steps_json` (JSON array string) in addition to `step_json`, plus `diff_only`; `fd_screen` accepts `interactive_only`; `fd_capture` accepts `scale`, `format`, `quality`.

### Semantic (Invariants)
1. **Cache Coherence**: A cached `SemanticScreenSnapshot` in `FlowDebuggerController` is valid **iff** `cached.layoutSignature == currentLayoutSignature` AND `cached.minTouchTargetDp == requestedMinTouch` AND `cached.manifestEpoch == FlowDebuggerController.snapshotManifestEpoch()`. Any state mutation (`updateLastAuditReport`, `dispatchStepOutcome`, `setMinTouchTargetDp`, `applyManifest`) invalidates or advances the epoch.
2. **Keep-Alive Framing**: Every HTTP/1.1 keep-alive response MUST include an exact `Content-Length` header. If `Connection: close` is requested or an error occurs mid-stream, the socket is closed immediately and evicted from the client pool.
3. **ADB Display Cache Validity**: `DisplayMetricsCache` (`density`, `screenWidthDp`, `screenHeightDp`) is keyed by `(deviceSerial ?: "default")` and invalidated on `DeviceSetup` mutations (`wm size` / `wm density` / `reset`).

### Pragmatic (Latency & Throughput Budgets)
- Native CLI (`macosArm64`) cold loopback `fd_screen` / `fd_act` over warm keep-alive socket: **< 5 ms** transport overhead (eliminating 3-way handshake + `adb` fork).
- `fd_capture` with `scale=0.5&format=webp`: **4x–10x smaller** payload than full-res PNG, encoding in **< 12 ms** on Android/iOS/Desktop.
- `AutonomousCrawlerEngine` per-step overhead: **0 ms** blind sleep when `PlatformSettlementMonitor` or `DevServer` confirms quiet frames.

---

## 4. Detailed Design

### Item 1: Wire `FlowDebuggerDevServer` into Android `FlowDebugger.init()` + Auto `adb forward` Discovery

1. **Android `FlowDebugger.kt` (`flow-debugger/.../FlowDebugger.kt`)**:
   - Add `@Volatile internal var devServerHandle: FlowDebuggerDevServer.Handle? = null` and `internal var enableDevServerInDebug: Boolean = true`.
   - Extend `init(...)` (lines 201–232) with `enableDevServer: Boolean = isAppDebuggable(application)` (defaulting to `true` for debuggable builds, `false` for release unless explicitly enabled).
   - Inside `completePlatformRegistrationsLocked` or immediately after `initLock` (off the main thread via `scope.launch(ioDispatcher)`), start `FlowDebuggerDevServer.start(port = 0, discoveryId = application.packageName, dispatcher = ioDispatcher)` if `devServerHandle?.isRunning != true`.
   - In `resetForTesting()` (lines 156–197), capture `val serverToStop = devServerHandle; devServerHandle = null` inside `initLock`, then call `serverToStop?.stop()` outside the lock to prevent lock-order inversion.
   - **Zero-Allocation / Security**: Bind strictly to `127.0.0.1:0` (ephemeral port). In `FlowDebuggerDevServer.android.kt` (lines 20–29), pass a `discoveryWriter` to `JvmLoopbackDevServer.start(...)` that writes `{"port":<p>,"token":"<t>","platform":"android","package":"<id>"}` to `File(app.cacheDir, "flow_debugger_devserver.json")` (or `noBackupFilesDir`) with `0600` permissions, and removes it in `onStop`.
2. **Auto `adb forward` Discovery in `DevServerClient.kt` (`cli/.../DevServerClient.kt`)**:
   - Add an in-memory `@Volatile` endpoint cache `cachedAdbEndpoints: MutableMap<String, EndpointConfig>` keyed by `"${device ?: "default"}|$targetPackage"`.
   - In `resolveEndpoint` (lines 25–29) and `resolveAutoEndpoint` (lines 31–40): when `hasAdbDevice()` is true (or `driver == "adb"` / `"devserver"` with Android device), call `resolveFromAdbForward(device, targetPackage)`:
     1. Check `cachedAdbEndpoints[key]`; if present and `isHealthy(cached)` (via `GET /v1/health` over pooled keep-alive socket), return in **< 1 ms**.
     2. Otherwise, read the discovery JSON from the app's private cache via a single `adb shell run-as <pkg> cat cache/flow_debugger_devserver.json` (fallback: `adb shell dumpsys` / logcat marker if `run-as` is unavailable).
     3. Parse `remotePort` and `token`, run `adb [-s <device>] forward tcp:0 tcp:<remotePort>`, parse the allocated local host port from stdout, store `EndpointConfig(localPort, token, "android")` in `cachedAdbEndpoints`, and return it.

### Item 2: Route `fd_capture` through `DevServerRouter` + `scale` & WebP/JPEG in `PlatformScreenCapture`

1. **MCP Fast-Path (`FlowDebuggerMcpServer.kt`, lines 393–414)**:
   - Update `executeCaptureTool` to mirror `executeScreenTool` / `executeActTool`:
     - Call `CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)` first.
     - If `endpoint != null`, call `DevServerClient.captureImage(endpoint, ...)` with `scale`, `format`, `quality`, write bytes to `outPath` (only if `output_path` was requested or `!wantInline`), and encode inline base64 directly from the returned `ByteArray` without re-reading disk!
     - Only fall back to `executeCliTool("capture", ...)` when no DevServer endpoint is available (and `driver != "devserver"`).
2. **`PlatformScreenCapture` (`PlatformScreenCapture.kt` + `.android.kt`, `.ios.kt`, `.desktop.kt`)**:
   - Add `enum class CaptureFormat { PNG, WEBP, JPEG }` and `data class CaptureOptions(val scale: Float = 1.0f, val format: CaptureFormat = CaptureFormat.PNG, val quality: Int = 85)`.
   - Keep `fun capturePng(): ScreenCaptureOutcome` as a default inline/delegating call to `capture(CaptureOptions())` for binary/source compatibility.
   - **Android (`PlatformScreenCapture.android.kt`, lines 62–82)**:
     - Compute `targetW = (width * scale).roundToInt().coerceAtLeast(1)`, `targetH = (height * scale).roundToInt().coerceAtLeast(1)`.
     - If `scale < 1.0f`, render directly into a `targetW x targetH` `Bitmap` by calling `canvas.scale(scale, scale)` before `decorView.draw(canvas)`! **Zero intermediate full-res `Bitmap` allocation** and **zero `Bitmap.createScaledBitmap` copy**.
     - Compress using `Bitmap.CompressFormat.WEBP_LOSSY` (API 30+, fallback `WEBP` on <30), `JPEG`, or `PNG` into a pre-sized `ByteArrayOutputStream(64 * 1024)`.
   - **iOS (`PlatformScreenCapture.ios.kt`, lines 42–62)**:
     - Configure `UIGraphicsImageRendererFormat.defaultFormat().apply { this.scale = view.contentScaleFactor * options.scale }` so CoreGraphics rasterizes directly at the downscaled pixel dimensions.
     - Use `UIImageJPEGRepresentation(image, quality / 100.0)` for JPEG (and `UIImagePNGRepresentation` for PNG; WebP via ImageIO/CGImageDestination if available, else JPEG/PNG fallback).
   - **Desktop (`PlatformScreenCapture.desktop.kt`, lines 37–53)**:
     - Create `BufferedImage(targetW, targetH, if (format == JPEG) TYPE_INT_RGB else TYPE_INT_ARGB)`, apply `g2d.scale(scale.toDouble(), scale.toDouble())` before `root.paintAll(g2d)`. Encode via `ImageIO.write(image, formatName, baos)`.
3. **`DevServerRouter.kt` (lines 324–408)**:
   - Parse `scale`, `format`, `quality` in `handleCapture` / `handleCaptureSync`, pass `CaptureOptions` to `PlatformScreenCapture.capture(options)`, and emit `"format": format.name.lowercase()` in `encodeCaptureOutcome`.

### Item 3: Batch Micro-Sequences (`POST /v1/act/batch`) & HTTP/1.1 Keep-Alive in `LoopbackSocketClient`

1. **HTTP/1.1 Keep-Alive (`HttpFrameCodec.kt`, `JvmLoopbackDevServer.kt`, `LoopbackSocketClient`)**:
   - **Server (`HttpFrameCodec.kt` lines 205–215 & `JvmLoopbackDevServer.kt` lines 157–175)**:
     - In `HttpFrameCodec.formatResponse(response, keepAlive: Boolean)`: emit `Connection: keep-alive` when `keepAlive == true` (else `Connection: close`).
     - In `JvmLoopbackDevServer.handleClientSocket`: loop `while (isActive && !client.isClosed)` reading requests via `HttpFrameCodec.readRequest`. Check `request.headers["connection"]?.equals("close", ignoreCase = true) == true`; if not closing, write response with `keepAlive = true` and `out.flush()`, then wait for the next request on the same socket until `EOF` or `soTimeout` (idle keep-alive timeout, e.g. `15_000ms`). Set `client.tcpNoDelay = true`.
   - **Client (`LoopbackSocketClient.native.kt` & `.jvm.kt`)**:
     - Maintain a thread-safe 1-slot (or small bounded `LRUCache(4)`) persistent socket pool keyed by `port: Int`.
     - Enable `TCP_NODELAY` (`setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, ...)` in C-interop / `socket.tcpNoDelay = true` in JVM).
     - Send `Connection: keep-alive` instead of `Connection: close`.
     - Frame-read the response using `Content-Length` from headers (instead of `recvAll` until EOF!) so the socket remains open and reusable immediately after the last body byte arrives.
     - **Transparent Retry on Stale EOF**: If `sendAll` fails or `recv` returns 0 bytes (server closed idle socket), close the stale fd, open a fresh socket once, and retry the request idempotently (for `GET` or before body flush).
2. **Batch Micro-Sequences (`POST /v1/act/batch` & `fd_act` `steps_json`)**:
   - **Server (`DevServerRouter.kt`)**:
     - Add `"POST /v1/act/batch"` to `handleRequestSuspend` (lines 94–98).
     - Parse `steps: List<FlowStep>`, `timeout_ms`, `min_quiet_frames`, `min_touch`, `stop_on_error` (default `true`), `diff_only` (default `false`).
     - Capture **1** `preSnapshot` before step 0.
     - Loop over `steps`: dispatch each step via `PlatformDispatcher.dispatchStepOutcome(step)`. On success, await settlement (`PlatformSettlementMonitor.awaitSettled(timeoutMs, minQuietFrames)`). If `stop_on_error` and a step fails, abort remaining steps and return partial results.
     - Capture **1** `postOutcome` after the final step and build a single `ActAndSettleResult` diffing `preSnapshot` -> `afterSnapshot`. This eliminates `2 * (N - 1)` layout audits and `N - 1` HTTP round-trips.
   - **CLI & MCP (`DevServerClient.kt`, `FlowDebuggerMcpServer.kt`)**:
     - Add `DevServerClient.dispatchActBatchJson(...)` calling `POST /v1/act/batch`.
     - Update `fd_act` schema (line 159) to accept `steps_json` and `diff_only`; in `executeActTool` (lines 263–283), route `steps_json` to `dispatchActBatchJson`.

### Item 4: Eliminate Redundant `adb` Calls & Blind `delayMs` Sleeps

1. **Cached Display Metrics (`AdbAuditClient.kt`, lines 235–256)**:
   - Introduce `private val displayMetricsCache = mutableMapOf<String, CachedDisplayMetrics>()` storing `(density: Float, widthDp: Int, heightDp: Int)`.
   - `queryDisplayDensity()` and `queryScreenSizeDp()` check `displayMetricsCache[adb.deviceSerial ?: "default"]` first. If cached, return immediately with **0 `adb` subprocess spawns**.
   - Provide `invalidateDisplayCache()` called by `DeviceSetup` whenever `wm size` / `wm density` / `reset` is executed.
   - Also combine `wm density` + `wm size` into a single `adb shell "wm density && wm size"` call on cache miss, halving cold-start ADB forks from 2 to 1.
2. **Deferred `captureLogcatCursor()` & `clearAuditArtifacts()` (`AdbAuditClient.kt`, lines 118–140, 267–275)**:
   - Currently, `captureViaSdkWithFallback` (lines 119–120) unconditionally executes `captureLogcatCursor()` (1 ADB fork) and `clearAuditArtifacts(pkg)` (1 ADB fork) *before* `triggerAudit(..., ordered = true)` — even though `resolveOrderedAuditReply` succeeds synchronously >95% of the time without ever touching logcat or spill files!
   - **Fix**: Move `captureLogcatCursor()` and `clearAuditArtifacts(pkg)` *after* `resolveOrderedAuditReply(pkg, broadcastRes)` returns `null` (and only if not falling back directly to `uiautomator`). Note: capture a lightweight local monotonic timestamp or only invoke `captureLogcatCursor()` when entering the `pollUntil` fallback loop, eliminating **2 ADB forks per audit/status call** on the fast path.
3. **Eliminate Blind `delayMs` Sleeps (`AutonomousCrawlerEngine.kt`, lines 352, 358, 365, 469, 475)**:
   - When crawling via `DevServer` (`CliDevServerBridge.createCrawlRunnerIfRemoteDriver`), `POST /v1/act` already awaits `PlatformSettlementMonitor.awaitSettled(...)` in-process. Sleeping `ctx.config.delayMs` afterward is pure dead time.
   - Gate `ctx.sleepFn(ctx.config.delayMs)` behind `!ctx.isSettlementDriven` (or set effective post-act sleep to `0L` when `act` returns `settled == true`), and use adaptive short polling (`50ms` -> `100ms` -> `200ms` backoff) during `WAIT_ONLY` / recovery instead of full `delayMs` stalls.

### Item 5: Cache Pre-Action `SemanticScreenSnapshot` & Support Compact Payloads

1. **Snapshot Cache in `FlowDebuggerController.kt`**:
   - Add a lightweight immutable holder:
     ```kotlin
     internal data class CachedScreenSnapshot(
         val layoutSignature: Long,
         val minTouchTargetDp: Int,
         val manifestEpoch: ManifestEpoch,
         val snapshot: SemanticScreenSnapshot
     )
     @Volatile
     internal var cachedScreenSnapshot: CachedScreenSnapshot? = null
     ```
   - In `updateLastAuditReport(report)` (line 296) and `resetForTesting()` (line 309), clear `cachedScreenSnapshot = null` (or update it lazily).
   - Compute a fast `layoutSignature` (64-bit FNV-1a over `report.activityName`, `report.totalInteractiveElements`, `report.touchTargetViolationsCount`, `report.layoutIssuesCount`, and element bounds/ids) without allocating `ActionableElement` lists.
   - In `DevServerRouter.handleAct` (line 248) and `handleScreen` (line 194): check `FlowDebuggerController.cachedScreenSnapshot`; if `layoutSignature` and `minTouchTargetDp` match, reuse `cached.snapshot` in **O(1) with 0 allocations**.
2. **Compact Projections (`interactive_only=true`, `diff_only=true`)**:
   - In `DevServerRouter.handleScreen(query)` (line 194): if `query["interactive_only"]?.toBooleanStrictOrNull() == true`, project `SemanticScreenSnapshot` with `defects = emptyList()` (or only defects referencing interactive elements) and strip verbose `nodePath` strings when `selector` is already unique.
   - In `DevServerRouter.buildActResponse` (lines 276–295): if `diff_only=true` is passed in the `POST /v1/act` or `POST /v1/act/batch` body/query, serialize `ActAndSettleResult` with `screen = null` (make `screen: SemanticScreenSnapshot?` nullable with default `null` or omit via custom serializer) when `screenChanged == false` or `diff_only == true`, shrinking `fd_act` responses from ~15–40 KB to **< 500 bytes**.
   - Wire `interactive_only` into `fd_screen` and `diff_only` into `fd_act` in `FlowDebuggerMcpServer.kt` (lines 158–159, 245–283) and `DevServerClient.kt`.

---

## 5. Security & Concurrency Pre-Mortem (5-Vector)

| # | Threat / Failure Vector | Root Cause | Concrete Mitigation |
| :--- | :--- | :--- | :--- |
| 1 | **Keep-Alive Socket Desync / Half-Close Hang** | Server or client misreads `Content-Length`, leaving trailing bytes in the TCP stream or blocking `recv` indefinitely on a reused socket. | Strict `Content-Length` framing in `HttpFrameCodec` (reject `Transfer-Encoding: chunked` with `501` on loopback); `soTimeout = 5000ms` / `SO_RCVTIMEO`; on any parse error or partial read, immediately close socket and evict from `LoopbackSocketClient` pool. |
| 2 | **`adb forward` Port Hijacking & Token Exposure** | Another local process connects to the forwarded loopback port or reads discovery JSON. | Discovery JSON stored in app-private `cacheDir` (`0600`, `run-as` protected); `JvmLoopbackDevServer` binds strictly to `127.0.0.1` and enforces `constantTimeEquals(providedToken, expectedToken)` (`X-FlowDebugger-Token`, 192-bit `SecureRandom` hex) on every request. |
| 3 | **Stale `SemanticScreenSnapshot` Cache (ABA Collision)** | Screen mutates (e.g., text change or dialog overlay) without changing `totalInteractiveElements` or `minTouchTargetDp`. | Key cache by 64-bit FNV-1a hash of `(activityName, element ids, bounds, text, contentDesc, isEditable, passes48dp)` + `ManifestEpoch` + `minTouchTargetDp`, and explicitly invalidate `cachedScreenSnapshot = null` on every `dispatchStepOutcome` and `updateLastAuditReport`. |
| 4 | **Main-Thread Deadlock / OOM in `PlatformScreenCapture`** | Scaling a 4K decorView or compressing WebP on the Android/iOS main thread blocks UI or spikes heap. | Perform `decorView.draw(canvas)` at target `scale` directly into a single `targetW x targetH` `Bitmap` on main thread (fast GPU/Canvas blit), then immediately release main thread (`latch.countDown()`) and run `bitmap.compress(WEBP/JPEG)` on the calling `ioDispatcher` thread before `bitmap.recycle()`. |
| 5 | **Batch `POST /v1/act/batch` Unbounded DoS & Partial State** | Caller sends 10,000 steps in `steps_json`, starving the server coroutine pool or leaving UI in an unknown state on step 3 failure. | Cap `steps.size <= 32` (return `400 Bad Request` if exceeded) and cap total batch wall-clock budget (`<= 10_000ms`). With `stop_on_error = true` (default), halt at first failed step and still capture `postOutcome` so the caller receives an accurate `ActAndSettleResult` of the partial transition. |

---

## 6. Exact Verification Commands

```bash
# 1. Core SDK (Android host unit tests + Desktop JVM integration tests)
./gradlew :flow-debugger:testAndroidHostTest :flow-debugger:desktopTest

# 2. CLI & MCP Server (JVM + macOS Native macosArm64)
./gradlew :cli:jvmTest :cli:macosArm64Test

# 3. iOS Simulator integration tests (on macOS with Xcode Simulator)
./gradlew :flow-debugger:iosSimulatorArm64Test
```
