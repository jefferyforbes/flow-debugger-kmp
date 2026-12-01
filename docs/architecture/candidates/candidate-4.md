# Candidate 4: Defensive Resilience & Boundary Verification (Posture D)

**Project:** `flow-debugger-kmp` (`:flow-debugger` + `:cli`)  
**Posture:** **Posture D — Defensive Resilience & Boundary Verification**  
**Design Imperative:** Comprehensive sealed error hierarchies, fault-tolerant concurrency, graceful degradation to ADB/UIAutomator when DevServer or `adb forward` fails, stale-forward detection, token auth safety, and multi-gate verification.

---

## 1. Executive Summary

The 5 targeted emulator debugging speedups shift Flow Debugger's hot path from multi-process `adb shell` + `screencap` invocations to an in-process loopback HTTP/1.1 DevServer (`FlowDebuggerDevServer`), persistent TCP keep-alive sockets (`LoopbackSocketClient`), compressed/downscaled in-process captures (`PlatformScreenCapture`), batch micro-sequences (`POST /v1/act/batch`), and cached/compacted semantic snapshots (`FlowDebuggerController`, `DevServerRouter`).

Without defensive boundary guards, however, these speedups introduce new failure modes:
- **Bootstrap & Port-Forward Fragility:** Unhandled `BindException` or `run-as` failures during `FlowDebugger.init()`, or stale `adb forward` mappings pointing to dead app processes (`401 Unauthorized` / `ECONNREFUSED`).
- **Keep-Alive Framing & Idempotency Bugs:** Socket pool reuse causing `POST /v1/act` duplicate execution on mid-stream EOF, or unbounded `readAllBytes()` hanging on persistent connections.
- **Capture Memory Spikes & `FLAG_SECURE` Leaks:** Full-resolution `Bitmap.createBitmap` allocations before downscaling, or bypassing `FLAG_SECURE` / `Unsupported` boundaries.
- **Stale Cache & Over-Aggressive Sleep Removal:** Reusing an invalidated `SemanticScreenSnapshot` across Activity/scenario transitions, or skipping `delayMs` when ADB/UIAutomator hasn't settled.

**Posture D** resolves every speedup behind **fail-safe discovery**, **typed outcome hierarchies**, **strict invalidation epochs**, and **transparent `driver="auto"` fallback** to `AdbAuditClient` / `UiAutomatorDumpParser` / `screencap`—while failing closed when `driver="devserver"` is explicitly requested.

---

## 2. 3D Concurrency Scope

### Dimension 1: Files (Partitioned Ownership)

| Item | `:flow-debugger` Files | `:cli` Files |
|---|---|---|
| **1. Android DevServer & Auto `adb forward`** | `flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/FlowDebugger.kt`<br>`flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/server/FlowDebuggerDevServer.android.kt`<br>`flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/server/DevServerBootstrapOutcome.kt` *(new)* | `cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/DevServerClient.kt`<br>`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/AdbForwardResolver.kt` *(new)*<br>`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/CliDevServerBridge.kt` |
| **2. `GET /v1/capture` Routing & Scale/Format** | `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/inspector/PlatformScreenCapture.kt`<br>`flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/inspector/PlatformScreenCapture.android.kt`<br>`flow-debugger/src/desktopMain/kotlin/com/jefferyforbes/flowdebugger/inspector/PlatformScreenCapture.desktop.kt`<br>`flow-debugger/src/iosMain/kotlin/com/jefferyforbes/flowdebugger/inspector/PlatformScreenCapture.ios.kt`<br>`flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/server/DevServerRouter.kt` | `cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/mcp/FlowDebuggerMcpServer.kt`<br>`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/CliDevServerBridge.kt`<br>`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/DevServerClient.kt` |
| **3. Batch `act` & HTTP Keep-Alive** | `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/server/DevServerRouter.kt`<br>`flow-debugger/src/jvmCommonMain/kotlin/com/jefferyforbes/flowdebugger/server/JvmLoopbackDevServer.kt`<br>`flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/model/SemanticScreenSnapshot.kt` | `cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/LoopbackSocketClient.kt`<br>`cli/src/jvmMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/LoopbackSocketClient.jvm.kt`<br>`cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/LoopbackSocketClient.native.kt`<br>`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/mcp/FlowDebuggerMcpServer.kt`<br>`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/DevServerClient.kt` |
| **4. ADB Pruning & Adaptive Settlement** | *(none)* | `cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/adb/AdbAuditClient.kt`<br>`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngine.kt` |
| **5. Snapshot Cache & Compact Payloads** | `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/controller/FlowDebuggerController.kt`<br>`flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/inspector/SemanticScreenSnapshotBuilder.kt`<br>`flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/model/SemanticScreenSnapshot.kt`<br>`flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/server/DevServerRouter.kt` | `cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/mcp/FlowDebuggerMcpServer.kt`<br>`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/DevServerClient.kt` |

### Dimension 2: Modules
- **`:flow-debugger`** (Domain / Runtime SDK): Owns `FlowDebugger`, `FlowDebuggerController`, `FlowDebuggerDevServer`, `JvmLoopbackDevServer`, `DevServerRouter`, `PlatformScreenCapture`, `SemanticScreenSnapshotBuilder`, and `SemanticScreenSnapshot`. Must never depend on `:cli` or ADB.
- **`:cli`** (Presentation / Host Tooling): Owns `DevServerClient`, `AdbForwardResolver`, `CliDevServerBridge`, `LoopbackSocketClient`, `AdbAuditClient`, `AutonomousCrawlerEngine`, and `FlowDebuggerMcpServer`. Consumes `:flow-debugger` models/contracts over HTTP/JSON or ADB without coupling to Android runtime internals.

### Dimension 3: Layers (Clean Architecture Direction)
1. **Syntactic / Model Layer** (`model/`): Immutable `@Serializable` DTOs (`SemanticScreenSnapshot`, `ActAndSettleResult`, `BatchActResult`, `ScreenCaptureOptions`). Zero I/O or mutable state.
2. **Semantic / Domain Layer** (`controller/`, `inspector/`, `server/`): Pure state transitions (`FlowDebuggerController`), snapshot diffing (`SemanticScreenSnapshotBuilder`), and request routing (`DevServerRouter`). Protected by `Mutex` / `@Volatile` epoch counters.
3. **Pragmatic / Transport & Presentation Layer** (`cli/transport/`, `cli/adb/`, `cli/crawl/`, `cli/mcp/`): Socket pooling (`LoopbackSocketClient`), ADB forwarding (`AdbForwardResolver`), fallback orchestration (`CliDevServerBridge`), and bounded MCP responses (`FlowDebuggerMcpServer`).

---

## 3. Semiotic Contract

| Layer | Contract Invariants |
|---|---|
| **Syntactic** | • All new/extended DTOs (`ScreenCaptureOptions`, `BatchActRequest`, `BatchActResult`, `ActAndSettleResult.screen: SemanticScreenSnapshot? = null`) preserve backwards-compatible JSON keys via `@Serializable` defaults.<br>• Error responses from `DevServerRouter` use uniform `{ "error": "...", "code": "..." }` JSON with exact HTTP status codes (`400`, `401`, `404`, `413`, `422`, `500`, `501`).<br>• Sealed outcome hierarchies (`DiscoveryOutcome`, `ScreenCaptureOutcome`, `LoopbackTransportError`) eliminate sentinel nulls and ambiguous `-1` codes at internal boundaries. |
| **Semantic** | • `FlowDebuggerController` owns a monotonic `auditCacheEpoch: Long` bumped on `updateLastAuditReport`, `updateScenarioState`, `loadPreset`, `loadManifestJson`, and `resetForTesting`.<br>• `PlatformScreenCapture` enforces `scale in 0.25f..1.0f`, `quality in 10..100`, and `FLAG_SECURE` refusal.<br>• `DevServerRouter` enforces `MAX_BATCH_STEPS = 20`, constant-time token verification (`constantTimeEquals`), and `try/finally` overlay restoration on `GET /v1/capture`. |
| **Pragmatic** | • `driver="auto"` guarantees **graceful degradation**: DevServer / `adb forward` / `run-as` / `501` capture failures transparently fall back to `AdbAuditClient` + `UiAutomatorDumpParser` + `adb exec-out screencap -p`.<br>• `driver="devserver"` **fails closed** with actionable diagnostics when no healthy, token-verified DevServer is reachable.<br>• MCP tool outputs remain strictly bounded (`<= 4 KB` text with `.artifacts/flow-debugger/` spillover; `inline_image` bounded by `MAX_INLINE_IMAGE_BYTES`). |

---

## 4. Detailed Design

### Item 1: Wire `FlowDebuggerDevServer` into Android `FlowDebugger.init()` + Auto `adb forward` Discovery

#### 1.1 Android `FlowDebugger.init()` & `FlowDebuggerDevServer.android.kt`
- **Public API Guard (`checkKotlinAbi` safe):**
  - Add `enableDevServer: Boolean = true` and `devServerPort: Int = 0` via a new `@JvmOverloads` overload or default-parameterized `init(...)` only if binary compatibility is preserved (verify with `./gradlew :flow-debugger:checkKotlinAbi`; if needed, expose `internal fun startDevServerIfAllowed(...)` + `@JvmOverloads` wrapper).
  - **Security Gate:** Never start `FlowDebuggerDevServer` in non-debuggable release builds unless `isInitializationAllowed(application, enableInRelease)` is `true` AND `isAppDebuggable(application)` (or explicit opt-in).
- **Failure-Isolated Bootstrap:**
  - Inside `FlowDebugger.completePlatformRegistrationsLocked(...)` (`FlowDebugger.kt#L252-L261`), invoke `startDevServerSafely(application)` **after** `registerLifecycleBridgeSafely` and `registerBroadcastReceiverSafely`.
  - Wrap `FlowDebuggerDevServer.start(port, discoveryId = application.packageName, dispatcher = ioDispatcher)` in `try/catch` (rethrowing `CancellationException`). On `BindException` or `SecurityException`, record `DevServerBootstrapOutcome.Failed(reason)` in `FlowDebuggerController.reportError(...)` without aborting `FlowDebugger.init()`.
- **App-Private Discovery File (`0600`):**
  - Extend `FlowDebuggerDevServer.android.kt#L20-L29` to accept `filesDirPath: String?` (passed from `application.filesDir.absolutePath` via an internal Android helper) and write `flow_debugger_devserver.json` containing `{ "port": <boundPort>, "token": "<hex>", "platform": "android", "package": "<pkg>", "pid": <pid> }` into `application.filesDir`.
  - **Zero World-Readable Token Leakage:** Never write the auth token to `/sdcard` or `/data/local/tmp`. Only app-private `filesDir` (accessible via `adb shell run-as <pkg> cat files/flow_debugger_devserver.json` on debuggable builds) is used.
  - On `Handle.stop()` and `FlowDebugger.resetForTesting()` (`FlowDebugger.kt#L156-L197`), stop the server handle and delete `files/flow_debugger_devserver.json`.

#### 1.2 Auto `adb forward` & Stale-Forward Detection in `DevServerClient`
Introduce `AdbForwardResolver` in `:cli` (`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/AdbForwardResolver.kt`) and wire it into `DevServerClient.resolveAutoEndpoint()` (`DevServerClient.kt#L31-L40`):
1. **Discovery Outcome Hierarchy:**
   ```kotlin
   internal sealed interface DiscoveryOutcome {
       data class Ready(val endpoint: EndpointConfig, val forwardedLocalPort: Int? = null) : DiscoveryOutcome
       data class Degraded(val reason: String, val cause: Throwable? = null) : DiscoveryOutcome
   }
   ```
2. **Resolution Sequence (`resolveAndroidEndpoint(device, targetPackage)`):**
   - Resolve target package (explicit `targetPackage` or `AdbAuditClient.resolveActivePackage()`).
   - Read `files/flow_debugger_devserver.json` via `adb [-s device] shell run-as <pkg> cat files/flow_debugger_devserver.json`. If `run-as` fails or JSON is malformed, return `DiscoveryOutcome.Degraded("run-as discovery unavailable")`.
   - Parse `devicePort` and `token`.
   - Inspect `adb [-s device] forward --list` for an existing `<serial> tcp:<localPort> tcp:<devicePort>` entry.
3. **Stale-Forward Detection & Self-Healing:**
   - If an existing `localPort` is found, probe `GET /v1/status` with `X-FlowDebugger-Token: <token>`.
   - If the probe returns `200 OK`, reuse `EndpointConfig(localPort, token, "android")` (zero extra `adb forward` calls!).
   - If the probe returns `-1` (connection refused/EOF — dead process) or `401 Unauthorized` (stale forward pointing to a previous app instance with a different token), **remove the stale mapping** (`adb [-s device] forward --remove tcp:<localPort>`) and allocate a fresh ephemeral forward: `adb [-s device] forward tcp:0 tcp:<devicePort>`, parsing the assigned `localPort` from stdout.
   - Re-probe `GET /v1/status` once on the newly forwarded port. If it still fails, remove the forward and return `DiscoveryOutcome.Degraded(...)`.
4. **Graceful Degradation:**
   - `CliDevServerBridge.tryResolveForSimctlOrDevServer("auto", ...)` attempts `DevServerClient.resolveAutoEndpoint(...)` (which now includes `AdbForwardResolver` when `hasAdbDevice()` is true). On `DiscoveryOutcome.Degraded`, it returns `null` so `FlowDebuggerMcpServer` and `FlowDebuggerCli` seamlessly fall back to `AdbAuditClient` / `UiAutomatorDumpParser`.

---

### Item 2: Route `fd_capture` & `capture` via `GET /v1/capture` + Scale & WebP/JPEG Options

#### 2.1 `PlatformScreenCapture` & `ScreenCaptureOptions`
- In `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/inspector/PlatformScreenCapture.kt`:
  ```kotlin
  enum class CaptureImageFormat(val wireName: String, val mimeType: String) {
      PNG("png", "image/png"),
      JPEG("jpeg", "image/jpeg"),
      WEBP("webp", "image/webp")
  }

  data class ScreenCaptureOptions(
      val scale: Float = 1.0f,
      val format: CaptureImageFormat = CaptureImageFormat.PNG,
      val quality: Int = 85
  )
  ```
  - Keep `expect fun capturePng(): ScreenCaptureOutcome` intact for backwards compatibility, and add `expect fun capture(options: ScreenCaptureOptions = ScreenCaptureOptions()): ScreenCaptureOutcome`.
  - Extend `ScreenCaptureOutcome.Captured` (or add `format: CaptureImageFormat = CaptureImageFormat.PNG` with default) so callers know the actual encoded format.
- **Android OOM & Boundary Guard (`PlatformScreenCapture.android.kt#L62-L82`):**
  - Clamp `scale` to `[0.25f, 1.0f]` and `quality` to `[10, 100]`.
  - Compute `targetW = (width * clampedScale).roundToInt().coerceAtLeast(1)` and `targetH = (height * clampedScale).roundToInt().coerceAtLeast(1)`.
  - Allocate `Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)` directly and apply `canvas.scale(clampedScale, clampedScale)` before `decorView.draw(canvas)`. This avoids allocating a full-resolution bitmap followed by `createScaledBitmap`, reducing peak heap usage by $1/\text{scale}^2$ (4× savings at `scale = 0.5f`).
  - Map `CaptureImageFormat.WEBP` to `Bitmap.CompressFormat.WEBP_LOSSY` on API $\ge 30$ (`Build.VERSION_CODES.R`) and `Bitmap.CompressFormat.WEBP` on older APIs.
  - Preserve `WindowManager.LayoutParams.FLAG_SECURE` check (`PlatformScreenCapture.android.kt#L29-L31`) and `bitmap.recycle()` in `finally`.
- **Desktop & iOS Parity:**
  - `PlatformScreenCapture.desktop.kt` & `.ios.kt`: Support `PNG` and `JPEG` with `scale` downsampling; if `WEBP` is requested on a platform without a native WebP encoder, return `ScreenCaptureOutcome.Unsupported("WebP capture not supported on <platform>")` (explicitly, never silently corrupting bytes) or allow `DevServerRouter` to fall back only if `fallback=true`.

#### 2.2 `DevServerRouter` (`GET /v1/capture`)
- Validate query parameters in `DevServerRouter.handleCapture()` (`DevServerRouter.kt#L324-L338`):
  - `scale`: parse `Float`; reject `NaN`, `Infinite`, `<= 0f`, or `> 1.0f` with `400 Bad Request` (`"Invalid 'scale'; expected 0.25..1.0"`).
  - `format`: parse `"png" | "jpeg" | "jpg" | "webp"` (case-insensitive); reject unknown formats with `400 Bad Request`.
  - `quality`: parse `Int` in `10..100`; reject out-of-range with `400 Bad Request`.
- Include `"format": outcome.format.wireName`, `"mime_type": outcome.format.mimeType`, `"scale": clampedScale` in `encodeCaptureOutcome()` (`DevServerRouter.kt#L395-L408`).

#### 2.3 `FlowDebuggerMcpServer.executeCaptureTool()` & `CliDevServerBridge.captureScreenshot()`
- Update `FlowDebuggerMcpServer.executeCaptureTool()` (`FlowDebuggerMcpServer.kt#L393-L414`) and `FlowDebuggerCli` `capture` command to:
  1. Resolve endpoint via `CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)`.
  2. If `endpoint != null`, call `DevServerClient.capture(endpoint, bounds, touch, keepOverlays, minTouch, keepPullTab, scale, format, quality)`.
  3. On `200 OK`, decode Base64 bytes, write to `outPath`, and if `inline_image=true` & `bytes.size <= MAX_INLINE_IMAGE_BYTES`, return the matching `mimeType` (`image/png`, `image/jpeg`, or `image/webp`) in the MCP image block (`FlowDebuggerMcpServer.kt#L206-L214`).
  4. **Graceful Degradation:** If `driver == "auto"` and DevServer capture returns `501` (e.g., `FLAG_SECURE`, no `Activity`), `500`, or `-1`, log a diagnostic note and fall back to `executeCliTool("capture", "adb", device, pkg, cmdArgs)` (`adb exec-out screencap -p`).

---

### Item 3: Batch Micro-Sequences (`POST /v1/act/batch` + `steps_json`) & HTTP/1.1 Keep-Alive

#### 3.1 HTTP/1.1 Keep-Alive & Content-Length Framing (`LoopbackSocketClient` & `JvmLoopbackDevServer`)
- **Problem:** Currently, `LoopbackSocketClient.jvm.kt#L24` (`readAllBytes()`) and `LoopbackSocketClient.native.kt#L116` (`recvAll()`) read until TCP EOF, and `JvmLoopbackDevServer.handleClientSocket()` (`#L157-L175`) closes the socket after 1 request.
- **Keep-Alive Framing Protocol:**
  1. **Server (`JvmLoopbackDevServer.handleClientSocket`):**
     - Loop on the accepted `Socket` while `isActive && running.get() && requestsOnConn < MAX_REQUESTS_PER_CONN` (`100`).
     - Set `client.soTimeout = 5_000` (idle keep-alive timeout).
     - Inspect incoming `Connection` header in `HttpFrameCodec.HttpRequest`: if `"close"` (case-insensitive), respond with `Connection: close` and break; otherwise respond with `Connection: keep-alive` and `Content-Length: <bytes.size>`.
     - Release `clientGate` (`Semaphore`) in `finally` when the loop exits so a single client cannot starve other callers indefinitely.
  2. **Client (`LoopbackSocketClient.jvm.kt` & `.native.kt`):**
     - Maintain a thread-safe/synchronized bounded pool of idle sockets keyed by `port` (`MAX_IDLE_PER_PORT = 2`, `IDLE_TTL_MS = 10_000L`).
     - Send `Connection: keep-alive` instead of `Connection: close`.
     - Replace `readAllBytes()` / `recvAll()` with `readHttpResponse(stream/fd)`:
       - Read until `\r\n\r\n` (header cap: `16 KB`).
       - Parse `Content-Length` (cap: `MAX_RESPONSE_BYTES = 16 MB` to prevent OOM on malformed headers).
       - Read **exact** `Content-Length` bytes into a pre-sized buffer. If `Connection: close` and no `Content-Length`, read until EOF and do **not** return the socket to the pool.
     - **Idempotency-Safe Stale-Socket Retry:**
       - If a pooled socket encounters `EOF` or `ECONNRESET`/`Broken pipe` *before* any response status line is received:
         - Evict and close the dead socket.
         - If `method == "GET"` (idempotent), **retry once** on a fresh TCP connection.
         - If `method == "POST"` and `write` already succeeded, **do not retry** (prevents duplicate `POST /v1/act` tap/input execution!); return `LoopbackHttpReply(-1, "", "Connection reset after POST dispatch; state unknown")`. Only retry `POST` if the failure occurred during `connect` or *before* any bytes were flushed (e.g., immediate `EPIPE` on stale idle socket).

#### 3.2 Batch Micro-Sequences (`POST /v1/act/batch` + `steps_json`)
- **Router (`DevServerRouter.kt`):**
  - Add `"POST /v1/act/batch" -> handleActBatch(request, awaitSettlement = true)` in `handleRequestSuspend()` (`DevServerRouter.kt#L94-L98`).
  - Request payload:
    ```kotlin
    @Serializable
    data class BatchActRequest(
        val steps: List<FlowStep>,
        val timeoutMs: Long = 1_500L,
        val minQuietFrames: Int = 2,
        val minTouch: Int? = null,
        val stopOnError: Boolean = true,
        val settleBetweenSteps: Boolean = false,
        val diffOnly: Boolean = false,
        val interactiveOnly: Boolean = false
    )
    ```
  - **Validation & Bounds:** Reject `steps.isEmpty()` or `steps.size > MAX_BATCH_STEPS` (`20`) with `400 Bad Request`. Clamp `timeoutMs` to `50L..3_500L` and `minQuietFrames` to `1..5`.
  - **Execution Semantics:**
    - Capture `preSnapshot` once before step `0` (using Item 5's snapshot cache if valid).
    - Dispatch each `FlowStep` sequentially via `PlatformDispatcher.dispatchStepOutcome(step)`.
    - If `settleBetweenSteps == true`, await `PlatformSettlementMonitor.awaitSettled(timeoutMs, minQuietFrames)` after each step; otherwise await settlement once after the final dispatched step.
    - If a step returns `PlatformDispatchOutcome.Failed` or `Unsupported` and `stopOnError == true`, halt immediately, await settlement if any prior step succeeded, and return `200 OK` (or `422` if step `0` failed) with `BatchActResult(totalSteps, completedSteps, failedStepIndex, stepOutcomes, settled, beforeFingerprint, afterFingerprint, screen)`.
- **MCP (`FlowDebuggerMcpServer.executeActTool`):**
  - Support `steps_json` (JSON array of `FlowStep` objects) alongside `step_json`. Reject if both or neither are provided.
  - Route to `DevServerClient.dispatchActBatchJson(...)` when DevServer is available; in `driver="auto"` without DevServer, fall back to sequential `adb` step execution honoring `stop_on_error`.

---

### Item 4: Eliminate Redundant `adb` Calls & Blind `delayMs` Sleeps

#### 4.1 `AdbAuditClient` Display Metrics Cache & Deferred Logcat/Cleanup
1. **TTL + Bounds-Invalidated Display Cache (`AdbAuditClient.kt#L235-L253`):**
   - Cache `CachedDisplayMetrics(density: Float, widthPx: Int, heightPx: Int, capturedAtMs: Long)` per `AdbAuditClient` instance (and `invalidateDisplayCache()` on device serial change or rotation).
   - On cache miss, execute a **single** combined command: `adb shell "wm density; wm size"` instead of 2 separate `adb` process spawns.
   - **Self-Healing Rotation Guard:** In `captureViaUiAutomator()` (`AdbAuditClient.kt#L169-L193`), if `UiAutomatorDumpParser` reports any root/element bound exceeding cached `widthPx` or `heightPx` (e.g., portrait $\to$ landscape rotation), invalidate the cache, re-query once, and re-parse with updated dimensions.
   - Expire cache after `DISPLAY_CACHE_TTL_MS = 60_000L`.
2. **Deferred `captureLogcatCursor()` & `clearAuditArtifacts()` (`AdbAuditClient.kt#L112-L141`):**
   - Currently, `captureViaSdkWithFallback()` unconditionally runs `captureLogcatCursor()` (1 `adb` call) and `clearAuditArtifacts(pkg)` (2 `adb` calls) *before* `triggerAudit(..., ordered = true)`—even though `resolveOrderedAuditReply()` succeeds inline on Android!
   - **New Order:**
     1. Run `triggerAudit(pkg, minTouchTargetDp, reqId = nextReqId(), ordered = true)` **immediately** (1 `adb` call).
     2. If `resolveOrderedAuditReply(pkg, broadcastRes)` returns non-null, return `markSdkSuccess(it, pkg)` (**0** wasted `rm` or `date` calls).
     3. If `normalizedDriver == DRIVER_AUTO && OrderedBroadcastResult.isExplicitUnhandledResultZero(broadcastRes.stdout)`, increment `sdkMissCountByPkg[pkg]` and jump directly to `captureViaUiAutomator(pkg, minTouchTargetDp)`.
     4. **Only** if ordered reply was null *and* not explicitly unhandled (legacy/file-fallback path), lazily invoke `captureLogcatCursor()` and `pollUntil(maxAttempts, intervalMs) { pullAuditJsonOnce(pkg, cursor) }` (filtering by `reqId` so stale files from prior runs are never accepted, eliminating the need for pre-broadcast `rm -f`).

#### 4.2 Adaptive Settlement in `AutonomousCrawlerEngine`
- In `AutonomousCrawlerEngine.kt#L335-L369` and `#L463-L480`:
  - Replace unconditional `ctx.sleepFn(ctx.config.delayMs)` after `StepAction.Forward` and `StepAction.Backtrack` with `settleAfterAction(ctx, actionResult)`:
    - **DevServer driver:** `POST /v1/act` already awaits `PlatformSettlementMonitor.awaitSettled(...)` in-process. Skip `ctx.sleepFn` completely (`0ms` blind sleep).
    - **ADB SDK driver:** `captureAuditSnapshot(ctx)` issues an ordered `AUDIT_LAYOUT` broadcast that executes on the app's main thread. Unless `config.forceDelayMs == true`, skip blind `delayMs` before the ordered audit probe (or cap pre-probe settle at `min(delayMs, 50L)`), reserving full `delayMs` only for `DeviceRecoveryPolicy.RecoveryAction.WAIT_ONLY` (`AutonomousCrawlerEngine.kt#L351-L354`) and `StepAction.Backtrack` when `adaptiveSettle == false`.

---

### Item 5: Pre-Action `SemanticScreenSnapshot` Cache & Compact Payloads (`interactive_only`, `diff_only`)

#### 5.1 Epoch-Keyed `SemanticScreenSnapshot` Cache in `FlowDebuggerController`
- Add to `FlowDebuggerController.kt`:
  ```kotlin
  internal data class CachedSemanticSnapshot(
      val snapshot: SemanticScreenSnapshot,
      val layoutSignature: String,
      val minTouchTargetDp: Int,
      val activityName: String?,
      val auditCacheEpoch: Long,
      val capturedAtMs: Long
  )
  ```
- **Deterministic Invalidation Invariants:**
  - Maintain `@Volatile private var auditCacheEpoch: Long = 0L` and `@Volatile private var cachedSnapshot: CachedSemanticSnapshot? = null`.
  - Bump `auditCacheEpoch++` and clear `cachedSnapshot = null` inside:
    - `updateLastAuditReport(...)` (which can simultaneously populate the new `CachedSemanticSnapshot` if built from the report!)
    - `updateScenarioState(...)` / `clearScenarioState()`
    - `loadPreset(...)` / `loadManifestJson(...)`
    - `setLayoutBoundsEnabled(...)` / `setTouchTargetOverlayEnabled(...)` / `setMinTouchTargetDp(...)`
    - `resetForTesting()` (`FlowDebuggerController.kt#L309-L345`)
  - Compute `layoutSignature = "${activeScreenName.value}|${manifestEpoch.generation}|${activeScenario.value}|${stateToggles.value.hashCode()}|$minTouchTargetDp"`.
  - **Cache Lookup (`getCachedSnapshotIfFresh(minTouchDp, nowMs, ttlMs = 5_000L)`):** Returns the cached `SemanticScreenSnapshot` **only if** `activityName == activeScreenName.value`, `minTouchTargetDp == minTouchDp`, `auditCacheEpoch == currentEpoch`, `layoutSignature == currentSignature`, and `(nowMs - capturedAtMs) <= ttlMs`. Otherwise returns `null` and `DevServerRouter.handleAct()` falls back to `captureSnapshotOrEmpty(parsed.minTouch)`.
  - After `DevServerRouter.handleAct()` / `handleActBatch()` completes its post-action `auditLayoutOutcome`, it stores the newly built `afterSnapshot` into `FlowDebuggerController` so the next `fd_act` or `fd_screen` gets an instant pre-snapshot hit (cutting layout traversals per `act` from 2 to 1).

#### 5.2 Compact Payloads (`interactive_only=true`, `diff_only=true`)
- **`SemanticScreenSnapshotBuilder.compact(snapshot, interactiveOnly)`:**
  - When `interactiveOnly == true`:
    - Filter `elements` to `it.isEditable || it.isScrollable || it.actions.isNotEmpty()`.
    - Omit redundant `nodePath` when `testTag` or `contentDesc` is non-blank (reduces JSON payload size by ~40–60% on deep Compose trees).
- **`ActAndSettleResult` (`SemanticScreenSnapshot.kt`):**
  - Change `val screen: SemanticScreenSnapshot` to `val screen: SemanticScreenSnapshot? = null` (backwards-compatible default) and add `val addedElements: List<SemanticScreenSnapshot.ActionableElement> = emptyList()`.
  - When `diff_only == true` on `POST /v1/act` or `POST /v1/act/batch`:
    - Set `screen = null` and populate `addedElements` with only the newly added `ActionableElement`s (matching `addedElementIds`), plus `screenChanged`, `previousFingerprint`, `currentFingerprint`, `removedElementIds`, `newTouchViolationsCount`, `newLayoutIssuesCount`.
    - **Safety Guard:** If `before.screenFingerprint == "0000000000000000"` (no valid pre-snapshot), include `addedElements` for all current interactive elements so the caller never receives an empty diff on first contact.
- **MCP & Client Exposure:**
  - Add `interactive_only` (boolean) to `fd_screen` and `fd_act` schemas in `FlowDebuggerMcpServer.kt`, and `diff_only` (boolean) to `fd_act`. Forward via query params (`?interactive_only=true`) and JSON body (`diff_only`, `interactive_only`) in `DevServerClient`.

---

## 5. Security & Concurrency Pre-Mortem (5-Vector)

| # | Threat / Failure Vector | Root Cause if Unmitigated | Posture D Mitigation |
|---|---|---|---|
| **1** | **Plaintext Token Leakage on Android Storage** | Writing `flow_debugger_devserver.json` to `/sdcard` or `/data/local/tmp` exposes the DevServer `X-FlowDebugger-Token` to any installed app on the device. | Write discovery JSON exclusively to `application.filesDir` (`0600` app-private), readable by the host only via `adb shell run-as <pkg> cat`. Never start DevServer in non-debuggable release builds unless explicitly opted in. |
| **2** | **Stale `adb forward` Hijack / 401 Loop** | Previous app process dies; `adb forward tcp:18080 tcp:18080` lingers or points to a restarted app with a new token, causing silent `401` or `ECONNREFUSED` failures. | `AdbForwardResolver` probes `GET /v1/status` with the discovered token; on `-1` or `401`, it runs `adb forward --remove tcp:<localPort>` and rebinds `tcp:0 tcp:<devicePort>`, degrading to `AdbAuditClient` on persistent failure. |
| **3** | **Duplicate `POST /v1/act` on Keep-Alive Reset** | Retrying a `POST` request blindly after a pooled keep-alive socket returns `EOF` can double-tap a checkout/submit button. | `LoopbackSocketClient` only auto-retries `GET` (idempotent) or `POST` if failure occurs *before* request bytes are flushed (`connect` / immediate `EPIPE`). Mid-response resets on `POST` fail closed with `ConnectionReset`. |
| **4** | **Keep-Alive Socket Starvation in `JvmLoopbackDevServer`** | A slow or hung keep-alive client holds one of `clientGate`'s `Semaphore` permits indefinitely, blocking `fd_capture` or `fd_act`. | Enforce `client.soTimeout = 5_000` ms per read, `MAX_REQUESTS_PER_CONN = 100`, and `clientGate.release()` in `finally`. `MAX_RESPONSE_BYTES = 16 MB` and `MAX_BATCH_STEPS = 20` bound memory and CPU per request. |
| **5** | **Stale `SemanticScreenSnapshot` Cache Masking UI Changes** | Reusing a cached pre-action snapshot after a background state toggle, dialog dismissal, or Activity change yields false `screenChanged = false` diffs. | `FlowDebuggerController` keys cache entries by `(activityName, minTouchTargetDp, auditCacheEpoch, layoutSignature)` with a `5_000L` ms TTL, and invalidates on every state/overlay/manifest/report mutation. |

---

## 6. Exact Verification Commands

Run all gates after implementation and verify zero failures and zero ABI regressions:

```bash
# 1. :flow-debugger Kotlin ABI compatibility check
./gradlew :flow-debugger:checkKotlinAbi

# 2. :flow-debugger unit & integration tests (Desktop + Android Host + Common)
./gradlew :flow-debugger:desktopTest :flow-debugger:testAndroidHostTest

# 3. :cli JVM & Kotlin/Native host unit tests
./gradlew :cli:jvmTest :cli:hostTest

# 4. Assemble native CLI binary (tools/flow_debugger)
./gradlew :cli:assemble

# 5. Full repository verification
./gradlew check

# 6. Atlas AST & architecture audit
~/.local/bin/atlas index --workspace /Users/jefferyforbes/Development/flow-debugger-kmp
~/.local/bin/atlas audit --workspace /Users/jefferyforbes/Development/flow-debugger-kmp
```
