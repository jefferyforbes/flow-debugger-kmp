# Candidate 1: Emulator-Debugging Speedups (Posture A: Minimalist Pragmatism)

**Posture**: Lowest blast radius, maximal reuse of existing patterns and code, zero speculative abstractions, and the smallest diff satisfying all 5 emulator-debugging speedup requirements.

---

## 1. Executive Summary

Every emulator interaction in `flow-debugger-kmp` currently pays three compounding taxes: (1) Android `FlowDebugger.init()` does not start `FlowDebuggerDevServer`, forcing `:cli` and MCP tools onto cold `adb shell am broadcast` / `screencap` / `uiautomator dump` subprocesses; (2) each HTTP loopback call opens a fresh TCP connection with `Connection: close`, and `fd_capture` transfers full-resolution PNGs over `adb pull` or uncompressed base64; (3) `fd_act` runs two full layout audits per step (pre- and post-action) and returns full `SemanticScreenSnapshot` payloads even when only a diff or batch sequence is needed.

This design eliminates those bottlenecks with **zero new architectural layers or third-party dependencies** by reusing:
- `JvmLoopbackDevServer.start(discoveryWriter, onStop)` for Android discovery + lifecycle.
- `DevServerClient` / `CliDevServerBridge` for `adb forward` auto-discovery and direct `GET /v1/capture` routing.
- `PlatformScreenCapture` + `DevServerRouter` for in-process `scale` and `format` (`png` / `webp` / `jpeg`) encoding.
- `HttpFrameCodec` + `JvmLoopbackDevServer` + `LoopbackSocketClient` for HTTP/1.1 `Connection: keep-alive` socket reuse and `POST /v1/act/batch`.
- `AdbAuditClient` + `AutonomousCrawlerEngine` for `wm density`/`wm size` caching, deferred `captureLogcatCursor`/`clearAuditArtifacts`, and settlement-gated crawl steps.
- `FlowDebuggerController` + `SemanticScreenSnapshotBuilder` for pre-action snapshot caching and `interactive_only=true` / `diff_only=true` compact payloads.

---

## 2. 3D Concurrency Scope

| Dimension | Scope Boundary |
|---|---|
| **Dimension 1: Files** | **`:flow-debugger` (`commonMain`)**: `FlowDebuggerController.kt`, `DevServerRouter.kt`, `HttpFrameCodec.kt`, `PlatformScreenCapture.kt`, `ScreenCaptureOutcome.kt`, `SemanticScreenSnapshotBuilder.kt`, `ActAndSettleResult.kt`<br>**`:flow-debugger` (`jvmCommonMain`)**: `JvmLoopbackDevServer.kt`<br>**`:flow-debugger` (`androidMain`)**: `FlowDebugger.kt`, `FlowDebuggerDevServer.android.kt`, `PlatformScreenCapture.android.kt`<br>**`:flow-debugger` (`desktopMain`)**: `PlatformScreenCapture.desktop.kt`<br>**`:flow-debugger` (`iosMain`)**: `PlatformScreenCapture.ios.kt`<br>**`:cli` (`commonMain`)**: `DevServerClient.kt`, `CliDevServerBridge.kt`, `FlowDebuggerMcpServer.kt`, `AdbAuditClient.kt`, `AutonomousCrawlerEngine.kt`, `CaptureCommandOptions.kt`<br>**`:cli` (`jvmMain`)**: `LoopbackSocketClient.jvm.kt`<br>**`:cli` (`nativeMain`)**: `LoopbackSocketClient.native.kt` |
| **Dimension 2: Modules** | Strictly confined to `:flow-debugger` and `:cli`. Zero new Gradle modules, zero new external dependencies. `:cli` communicates with `:flow-debugger` only over the existing loopback HTTP/JSON contract (`DevServerClient` <-> `DevServerRouter`) or ADB. |
| **Dimension 3: Layers** | **Domain (`:flow-debugger`)**: `FlowDebuggerController`, `DevServerRouter`, `PlatformScreenCapture`, `SemanticScreenSnapshotBuilder`, `ActAndSettleResult`, `ScreenCaptureOutcome`.<br>**Infrastructure/Socket (`:flow-debugger`)**: `JvmLoopbackDevServer`, `HttpFrameCodec`.<br>**Presentation/Transport (`:cli`)**: `DevServerClient`, `CliDevServerBridge`, `LoopbackSocketClient`, `FlowDebuggerMcpServer`, `AdbAuditClient`, `AutonomousCrawlerEngine`.<br>Direction preserved: `:cli` (`presentation`) -> `:flow-debugger` (`domain` HTTP/JSON wire contract). No reverse dependencies. |

---

## 3. Semiotic Contract

| Layer | Contract |
|---|---|
| **Syntactic** | • `FlowDebugger.init(..., enableDevServer: Boolean = true)` preserves `@JvmOverloads` binary/source compatibility.<br>• `PlatformScreenCapture.capture(format: String = "png", scale: Float = 1.0f): ScreenCaptureOutcome` preserves `capturePng()` as a delegating wrapper.<br>• `ScreenCaptureOutcome.Captured` adds `val format: String = "png"` while keeping `pngBytes` property compatibility.<br>• `ActAndSettleResult.screen: SemanticScreenSnapshot? = null` allows omitting `screen` when `diff_only=true`.<br>• HTTP wire endpoints: `GET /v1/capture?scale=&format=`, `GET /v1/screen?interactive_only=`, `POST /v1/act` (`diff_only`, `interactive_only`), `POST /v1/act/batch` (`steps`, `stop_on_error`, `diff_only`, `interactive_only`).<br>• MCP tools: `fd_capture` adds `scale`, `format`; `fd_screen` adds `interactive_only`; `fd_act` adds `steps_json`, `interactive_only`, `diff_only`. |
| **Semantic** | • **Pre-action snapshot cache**: `FlowDebuggerController` caches the latest `SemanticScreenSnapshot` alongside `_lastAuditReport` (L157-158, L296-300), valid only when `targetThresholdDp == minTouch` and `activityName == activeScreenName.value`; invalidated on `resetForTesting()` and screen transitions.<br>• **Deferred ADB artifacts**: `AdbAuditClient.captureViaSdkWithFallback` (L112-135) runs ordered `AUDIT_LAYOUT` first; `captureLogcatCursor()` and `clearAuditArtifacts(pkg)` execute only if inline ordered reply is absent.<br>• **Keep-alive framing**: `LoopbackSocketClient` reads exact `Content-Length` bytes when `Connection: keep-alive` is negotiated, never blocking on EOF.<br>• **Scaled capture**: `scale` is clamped to `[0.1f, 1.0f]`; `format` supports `"png"`, `"webp"`, `"jpeg"` (falling back gracefully to `"jpeg"`/`"png"` if a platform encoder is unavailable). |
| **Pragmatic** | • Android debug builds automatically expose `FlowDebuggerDevServer` on `127.0.0.1:0` with `0600` discovery metadata in `filesDir/flow_debugger_devserver.json`; `DevServerClient` auto-discovers via `adb forward tcp:0 tcp:<port>` in `driver="auto"` mode before falling back to ADB broadcasts.<br>• Repeated `fd_screen` -> `fd_act` -> `fd_capture` loops reuse a single TCP connection, skip redundant `adb` subprocesses, cut `fd_act` layout audits from 2 to 1, and shrink image/JSON payloads by 60–85%. |

---

## 4. Detailed Design

### Item 1: Wire `FlowDebuggerDevServer` into Android `FlowDebugger.init()` + Auto `adb forward` Discovery

1. **`flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/server/FlowDebuggerDevServer.android.kt` (L5-30)**:
   - Add an internal overload or optional `discoveryFile: java.io.File? = null` parameter to `start(...)` (preserving `actual fun start(port, discoveryId, dispatcher)`).
   - When `discoveryFile != null`, pass `discoveryWriter` and `onStop` to `JvmLoopbackDevServer.start(...)` (`JvmLoopbackDevServer.kt:54-90`), mirroring `writeDesktopDiscoveryFile` (`FlowDebuggerDevServer.desktop.kt:43-76`): write `{"port":<boundPort>,"token":"<token>","platform":"android"}` atomically with owner-only permissions (`0600`) and delete on `stop()`.
2. **`flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/FlowDebugger.kt` (L201-232, L156-197)**:
   - Add `enableDevServer: Boolean = true` to `FlowDebugger.init(...)` (with `@JvmOverloads`).
   - Hold `@Volatile private var devServerHandle: FlowDebuggerDevServer.Handle? = null` guarded by `initLock`.
   - Inside `completePlatformRegistrationsLocked(application, isDebuggable)` (L252-261), if `enableDevServer && devServerHandle?.isRunning != true`, start `FlowDebuggerDevServer` on `port = 0` with `discoveryFile = File(application.filesDir, "flow_debugger_devserver.json")`.
   - In `resetForTesting()` (L156-197), call `devServerHandle?.stop(); devServerHandle = null` outside `initLock` alongside `jobToCancel?.cancel()`.
3. **`cli/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/cli/transport/DevServerClient.kt` (L25-81) & `CliDevServerBridge.kt` (L32-54)**:
   - Extract `internal fun parseEndpointJson(text: String): EndpointConfig?` from `parseEndpointFile` (L69-76).
   - Add `private fun resolveFromAdbForward(device: String?, targetPackage: String?): EndpointConfig?`:
     1. Build `adb` prefix (`listOf("adb")` + `device?.let { listOf("-s", it) }`).
     2. Resolve package (`targetPackage?.takeIf { it.isNotBlank() }` or `AdbAuditClient(AdbRunner(device)).resolveActivePackage()`).
     3. Read discovery JSON via `adb [-s <dev>] shell run-as <pkg> cat files/flow_debugger_devserver.json` using `CliRuntime.captureProcess(...)`.
     4. Parse device-side `port` and `token` via `parseEndpointJson`.
     5. Check `adb [-s <dev>] forward --list` for an existing `tcp:<localPort> tcp:<devicePort>` rule; if none, run `adb [-s <dev>] forward tcp:0 tcp:<devicePort>` and parse the allocated local port from stdout.
     6. Return `EndpointConfig(port = localPort, token = token, platform = "android")` if `isHealthy(...)` returns true.
   - Update `resolveEndpoint(device, targetPackage)` (L25-29) and `resolveAutoEndpoint(device, targetPackage, hasAdbDevice)` (L31-40): when `hasAdbDevice()` is true (or `device` is non-blank), try `resolveFromAdbForward(device, targetPackage)` before returning `null` for ADB fallback.

---

### Item 2: Route `fd_capture` (and `capture`) through `DevServerRouter` + `scale` & `format` in `PlatformScreenCapture`

1. **`PlatformScreenCapture.kt` (L6-9) & `ScreenCaptureOutcome.kt` (L8-12)**:
   - Add `fun capture(format: String = "png", scale: Float = 1.0f): ScreenCaptureOutcome` to `expect object PlatformScreenCapture`, with `capturePng(): ScreenCaptureOutcome = capture("png", 1.0f)` preserved for existing callers.
   - Add `val format: String = "png"` to `ScreenCaptureOutcome.Captured(val pngBytes: ByteArray, val widthPx: Int, val heightPx: Int, val format: String = "png")` (keeping `pngBytes` field name so zero existing callers break).
2. **Platform Actuals**:
   - **`PlatformScreenCapture.android.kt` (L62-82)**: In `drawViewToPng` (renamed `drawViewEncoded(decorView, format, scale)`), clamp `scale` to `0.1f..1.0f`. If `scale < 0.99f`, scale via `Bitmap.createScaledBitmap(bitmap, (width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1), true)` and recycle the unscaled bitmap in `finally`. Map `"webp"` -> `Bitmap.CompressFormat.WEBP_LOSSY` (API 30+, else `WEBP` at quality 80), `"jpeg"`/`"jpg"` -> `Bitmap.CompressFormat.JPEG` (quality 85), default `"png"` -> `Bitmap.CompressFormat.PNG` (quality 100).
   - **`PlatformScreenCapture.desktop.kt` (L15-53)**: If `scale < 0.99f`, draw into a scaled `BufferedImage` with `RenderingHints.VALUE_INTERPOLATION_BILINEAR`. Encode via `ImageIO.write(target, resolvedFormat, baos)` where `"webp"` checks `ImageIO.getImageWritersByFormatName("webp").hasNext()` and falls back to `"jpeg"` if unavailable.
   - **`PlatformScreenCapture.ios.kt` (L42-62)**: Configure `UIGraphicsImageRendererFormat` with `format.scale = (view.contentScaleFactor.takeIf { it > 0.0 } ?: 1.0) * clampedScale`. Use `UIImageJPEGRepresentation(image, 0.85)` for `"jpeg"`/`"webp"` (UIKit lacks native WebP encoding; report actual `"jpeg"` format in `Captured`), else `UIImagePNGRepresentation(image)`.
3. **`DevServerRouter.kt` (L321-338, L394-408)**:
   - Parse `val scale = query["scale"]?.toFloatOrNull()?.coerceIn(0.1f, 1.0f) ?: 1.0f` and `val format = query["format"]?.trim()?.lowercase() ?: "png"` in `handleCapture` and `handleCaptureSync`.
   - Pass to `PlatformScreenCapture.capture(format, scale)`.
   - In `encodeCaptureOutcome` (L395-408), emit `put("format", outcome.format)` instead of hardcoded `"png"`.
4. **`DevServerClient.kt` (L101-117), `CliDevServerBridge.kt` (L154-191), `FlowDebuggerMcpServer.kt` (L162, L393-414)**:
   - Add `scale: Float = 1.0f` and `format: String = "png"` to `DevServerClient.capturePng(...)` (passing `scale=$scale&format=$format` when non-default) and `CaptureCommandOptions`.
   - In `FlowDebuggerMcpServer.kt`, add `"scale"` and `"format"` to `fd_capture` `toolDef` (L162). In `executeCaptureTool` (L393-414), when `CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)` returns a non-iOS `endpoint` (and no CLI-only annotations are requested), call `DevServerClient.capturePng(...)` directly: decode base64 once, write `output_path` if explicitly provided or non-inline, and return `base64` directly for `inline_image=true` without a disk read-back round-trip. Otherwise fall back to `executeCliTool("capture", ...)`.

---

### Item 3: Batch Micro-Sequences (`POST /v1/act/batch`) & HTTP/1.1 Keep-Alive in `LoopbackSocketClient`

1. **Batch Micro-Sequences (`POST /v1/act/batch`)**:
   - **`DevServerRouter.kt` (L94-98, L242-296)**:
     - Add `"POST /v1/act/batch" -> handleActBatch(request)` in `handleRequestSuspend`.
     - Parse JSON body: `steps: List<FlowStep>`, `timeout_ms` (default `1_500L`), `min_quiet_frames` (default `2`), `min_touch`, `stop_on_error` (default `true`), `interactive_only` (default `false`), `diff_only` (default `false`).
     - Capture `preSnapshot` once (using Item 5's cache if hit), then loop over `steps`: dispatch via `PlatformDispatcher.dispatchStepOutcome(step)`, await `PlatformSettlementMonitor.awaitSettled(timeoutMs, minQuietFrames)`, record `{step, dispatched, settled}` per step. If dispatch fails and `stop_on_error=true`, break early. Capture `postOutcome` once after the loop and return `{completed_steps, total_steps, settled, results, final: ActAndSettleResult}`.
   - **`DevServerClient.kt` & `FlowDebuggerMcpServer.kt` (L159, L263-283)**:
     - Add `DevServerClient.dispatchActBatchJson(endpoint, stepsJson, timeoutMs, minQuietFrames, minTouchTargetDp, interactiveOnly, diffOnly)`.
     - Add `"steps_json"`, `"interactive_only"`, `"diff_only"` to `fd_act` `toolDef` (L159). In `executeActTool` (L263-283), if `steps_json` is provided, route to `DevServerClient.dispatchActBatchJson` when `endpoint != null` (or return a clear error if `driver == "devserver"` and no endpoint exists; for `adb`/`simctl` fallback, iterate parsed steps sequentially).

2. **HTTP/1.1 Keep-Alive / Connection Reuse**:
   - **`HttpFrameCodec.kt` (L205-215)**: Add `keepAlive: Boolean = false` to `formatResponse(response, keepAlive)`, writing `Connection: keep-alive` when `keepAlive` is true and `Connection: close` when false.
   - **`DevServerRouter.kt` (L79-85)**: Add `handleRawBytesKeepAlive(readChunk, expectedToken): Pair<ByteArray, Boolean>` returning `keepAlive = parsed.request.headers["connection"]?.equals("close", ignoreCase = true) != true` (HTTP/1.1 default keep-alive).
   - **`JvmLoopbackDevServer.kt` (L157-175)**: In `handleClientSocket`, set `client.soTimeout = 10_000` and loop `while (isActive && running.get() && !client.isClosed)` calling `handleRawBytesKeepAlive(...)`, writing the response, flushing, and breaking on `keepAlive == false` or EOF/timeout.
   - **`LoopbackSocketClient.jvm.kt` (L7-67)**:
     - Send `Connection: keep-alive` instead of `Connection: close` (L50).
     - Cache a single `Socket` + `BufferedInputStream` per `port` (in a small `@Synchronized` map/holder).
     - Replace `readAllBytes()` (L24) with an HTTP/1.1 `Content-Length` frame reader (read headers until `\r\n\r\n`, parse `Content-Length`, read exact body bytes; fall back to EOF if `Connection: close` or no `Content-Length`). On `IOException` or empty read from a pooled socket, close and retry once with a fresh `Socket`.
   - **`LoopbackSocketClient.native.kt` (L30-157)**:
     - Send `Connection: keep-alive` instead of `Connection: close` (L94).
     - Cache `(cachedPort, cachedFd)` in `LoopbackSocketClient` (single-threaded CLI).
     - Replace `recvAll(fd)` (L116-134) with `recvHttpResponse(fd)`: read into buffer until `\r\n\r\n`, parse `Content-Length` (case-insensitive), then `recv` until `bodyBytesRead >= contentLength`. On `EPIPE`/`ECONNRESET`/zero-byte read on a reused `fd`, `close(fd)`, reset `cachedFd = -1`, and retry once with a fresh `connect()`.

---

### Item 4: Eliminate Redundant `adb` Calls & Blind `delayMs` Sleeps

1. **Cache `wm density` and `wm size` in `AdbAuditClient.kt` (L235-256)**:
   - Add `private var cachedDisplayDensity: Float? = null` and `private var cachedScreenSizeDp: Pair<Int, Int>? = null` on `AdbAuditClient` (which is already instantiated per target device).
   - `queryDisplayDensity()` (L235-243) and `queryScreenSizeDp(density)` (L245-256) return cached values when present; add `fun invalidateDisplayCache()` called by `DeviceSetup` if `wm size`/`wm density` is mutated.
2. **Defer `captureLogcatCursor()` and `clearAuditArtifacts(pkg)` in `AdbAuditClient.kt` (L112-135)**:
   - In `captureViaSdkWithFallback` (L119-126), remove the eager `captureLogcatCursor()` and `clearAuditArtifacts(pkg)` calls before `triggerAudit(...)`.
   - Invoke `triggerAudit(pkg, minTouchTargetDp, reqId = nextReqId(), ordered = true)` immediately.
   - If `resolveOrderedAuditReply(pkg, broadcastRes)` succeeds (the common case), return `markSdkSuccess(it, pkg)` — saving **3 `adb` subprocesses** per audit (`date`, `run-as rm`, `rm`).
   - Only when `resolveOrderedAuditReply` returns `null` (and not `explicitUnhandled`), capture `val cursor = if (allowLogcatFallback) captureLogcatCursor() else null` and enter `pollUntil(...)` (clearing stale artifacts after consuming or before a retry).
3. **Eliminate Blind `delayMs` Sleeps in `AutonomousCrawlerEngine.kt` (L103-106, L352-366, L463-480)**:
   - When `AutonomousCrawlerEngine` has an active `DevServerClient.EndpointConfig` (resolved once at crawl start via `DevServerClient.resolveAutoEndpoint`), dispatch forward/backtrack steps via `DevServerClient.dispatchActJson` (which already awaits `PlatformSettlementMonitor.awaitSettled`) and skip `ctx.sleepFn(ctx.config.delayMs)` at L352, L358, L365, L469, L475.
   - When running in pure ADB mode without DevServer, keep `delayMs` only as an explicit user-configured override (`delayMs > 0`), and default `delayMs` in `CrawlConfig` to `0L` when DevServer settlement is active.

---

### Item 5: Pre-Action `SemanticScreenSnapshot` Cache + `interactive_only=true` / `diff_only=true` Compact Payloads

1. **Pre-Action `SemanticScreenSnapshot` Cache in `FlowDebuggerController.kt` (L157-158, L292-300, L309-340)**:
   - Add `private var cachedScreenSnapshot: SemanticScreenSnapshot? = null` guarded by `manifestLock`.
   - In `updateLastAuditReport(report)` (L296-300), clear `cachedScreenSnapshot = null` (or update it when `cacheScreenSnapshot(snapshot)` is called from `DevServerRouter.handleScreen` / `buildActResponse`).
   - In `updateActiveScreen(name)` (L292-294) and `resetForTesting()` (L309-340), clear `cachedScreenSnapshot = null`.
   - Add `internal fun cachedSnapshotFor(minTouchDp: Int): SemanticScreenSnapshot?` returning `cachedScreenSnapshot?.takeIf { it.targetThresholdDp == minTouchDp && it.activityName == _activeScreenName.value }`.
   - In `DevServerRouter.handleAct` (L248) and `executeAct` (L265), replace unconditional `captureSnapshotOrEmpty(parsed.minTouch)` with `FlowDebuggerController.cachedSnapshotFor(parsed.minTouch) ?: captureSnapshotOrEmpty(parsed.minTouch)`. Populate the cache in `handleScreen` (L199) and `buildActResponse` (L284). This eliminates the pre-action `auditLayoutOutcome` on every warm `fd_act` call.
2. **`interactive_only=true` and `diff_only=true` Compact Payloads**:
   - **`SemanticScreenSnapshotBuilder.kt` (L18-92)**:
     - Update `fromReport(report: LayoutAuditReport, interactiveOnly: Boolean = false)`: when `interactiveOnly` is true, filter `elements` to `it.actions.isNotEmpty() || it.isEditable || it.isScrollable` and set `defects = emptyList()` (counts `touchTargetViolationsCount` and `layoutIssuesCount` remain intact).
     - Update `buildActResult(..., diffOnly: Boolean = false)`: when `diffOnly` is true, pass `screen = null` into `ActAndSettleResult`.
   - **`ActAndSettleResult.kt` (L11-23)**: Change `val screen: SemanticScreenSnapshot` to `val screen: SemanticScreenSnapshot? = null`.
   - **`DevServerRouter.kt` (L194-207, L216-234, L276-296)**, **`DevServerClient.kt` (L98-142)**, **`FlowDebuggerMcpServer.kt` (L158-159, L245-283)**:
     - Thread `interactive_only` (Boolean, default `false`) on `GET /v1/screen`, `POST /v1/act`, `POST /v1/act/batch`, `fd_screen`, `fd_act`.
     - Thread `diff_only` (Boolean, default `false`) on `POST /v1/act`, `POST /v1/act/batch`, `fd_act`.

---

## 5. Security & Concurrency Pre-Mortem (5-Vector)

| # | Vector | Risk | Minimalist Mitigation |
|---|---|---|---|
| 1 | **Discovery File & `adb forward` Auth Exposure** | `flow_debugger_devserver.json` on Android could be read by other apps if placed on `/sdcard`, or `adb forward` could expose an unauthenticated port. | Store discovery file strictly in app-private `application.filesDir` with `0600` perms (readable only by app UID or `adb shell run-as <pkg>` on debuggable builds). Bind `ServerSocket` strictly to `127.0.0.1`, require `X-FlowDebugger-Token` (24-byte `SecureRandom` hex) with `constantTimeEquals`, and delete discovery file on `stop()`. |
| 2 | **Keep-Alive Framing Desync / Partial Read** | Reusing a TCP socket in `LoopbackSocketClient` with `readAllBytes()` would hang forever; a server crash mid-response could poison the pooled socket. | Always parse `Content-Length` and read exact byte count on both JVM and POSIX Native; set `soTimeout = 10_000` on `JvmLoopbackDevServer` and `5_000` on `LoopbackSocketClient`; on any `IOException`, `EPIPE`, `ECONNRESET`, or truncated body, close the socket, clear the cache slot, and retry once on a fresh connection. |
| 3 | **Stale Pre-Action Snapshot Cache** | If the app navigates externally (e.g., deep link, system dialog) between `fd_screen` and `fd_act`, a cached `SemanticScreenSnapshot` could produce a stale `previous_fingerprint` or `added_element_ids`. | Key cache validity on `(targetThresholdDp, activityName == _activeScreenName.value)`, invalidate on `updateActiveScreen()`, `loadPreset()`, `setStateToggle()`, `setScenario()`, and `resetForTesting()`, and always run a fresh post-action `auditLayoutOutcome` so `current_fingerprint` and `screen` are never stale. |
| 4 | **Main-Thread / Bitmap Memory Pressure on Scaled Capture** | `PlatformScreenCapture.android.kt` allocates a full-screen `ARGB_8888` `Bitmap` before scaling; retaining both bitmaps could spike heap on low-RAM emulators. | Recycle the full-size `Bitmap` immediately in a `finally` block right after `Bitmap.createScaledBitmap(...)` and before `compress(...)`, and clamp `scale` to `[0.1f, 1.0f]`. |
| 5 | **Batch Step Mid-Flight Failure & Partial Mutation** | A 5-step `POST /v1/act/batch` failing at step 3 leaves steps 1–2 applied on the UI; silent continuation could tap wrong coordinates. | Default `stop_on_error = true` in `POST /v1/act/batch`: abort remaining steps immediately on first `PlatformDispatchOutcome.Failed`/`Unsupported`, run post-action `auditLayoutOutcome` once so the caller sees the exact settled screen state, and return `completed_steps` + per-step `results`. |

---

## 6. Exact Verification Commands

```bash
# 1. :flow-debugger Android host unit tests (FlowDebugger.init, DevServerRouter, SemanticScreenSnapshotBuilder)
./gradlew :flow-debugger:testAndroidHostTest

# 2. :flow-debugger Desktop JVM tests (JvmLoopbackDevServer keep-alive, PlatformScreenCapture, DevServerRouter)
./gradlew :flow-debugger:desktopTest

# 3. :flow-debugger iOS compilation check (PlatformScreenCapture.ios.kt)
./gradlew :flow-debugger:compileKotlinIosSimulatorArm64

# 4. :cli JVM unit & integration tests (LoopbackSocketClient.jvm, DevServerClient, AdbAuditClient, Crawler, MCP)
./gradlew :cli:jvmTest

# 5. :cli Kotlin/Native host tests & binary link (LoopbackSocketClient.native, FlowDebuggerMcpServer)
./gradlew :cli:hostTest :cli:linkDebugExecutableHost
```
