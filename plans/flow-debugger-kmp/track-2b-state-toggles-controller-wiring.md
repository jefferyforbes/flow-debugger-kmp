---
contract:
  id: flow-debugger-kmp-track-2b-state-toggles-controller-wiring
  version: 1
  project: flow-debugger-kmp
  task: track-2b-state-toggles-controller-wiring
  objective: Track activeScenario, boolean stateToggles, and categorical stateExtras in FlowDebuggerController with IDLE/stepNext/dynamic-dispatcher fixes, register STATE_TOGGLE/SCENARIO/DISPATCH_STEP in BroadcastReceiver and Manifest with strict sanitization, and prevent broadcast self-loops via APPLY_STATE.

status: review_pending

size:
  complexity: medium
  expected_files: 9
  expected_loc: 380
  expected_modules: 1
  expected_tests: 14

predictability:
  confidence: high
  unknowns: []

risk:
  architectural: medium
  regression: low
  external_dependencies: low

dependencies:
  prerequisites:
    - flow-debugger-kmp-track-2a-rich-compose-semantics
  blockers: []

parallelizable: false

scope:
  files:
    - flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/controller/FlowDebuggerController.kt
    - flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/dispatch/AndroidPlatformDispatcher.kt
    - flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/receiver/FlowDebuggerBroadcastReceiver.kt
    - flow-debugger/src/androidMain/AndroidManifest.xml
    - flow-debugger/src/commonTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerControllerTest.kt
    - flow-debugger/src/commonTest/kotlin/com/jefferyforbes/flowdebugger/FlowManifestTest.kt
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerBroadcastReceiverTest.kt
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerIntegrationTest.kt
    - plans/flow-debugger-kmp/track-2b-state-toggles-controller-wiring.md
  modules:
    - :flow-debugger
  architecture:
    - Flow Playback & State Machine Controller (:flow-debugger/controller)
    - Android Platform Dispatch Port (:flow-debugger/dispatch)
    - ADB Broadcast Command Receiver (:flow-debugger/receiver)

acceptance_criteria:
  - FlowDebuggerController exposes StateFlows activeScenario, stateToggles (Map<String, Boolean>), and stateExtras (Map<String, String>); resets them on resetForTesting(), applyManifest(), and clearScenarioState()
  - applyManifest resets stepDispatchedOnLoad = false and guards empty flows; loadPreset resets to PlaybackState.IDLE without intermediate PAUSED state while stepNext checks alreadyDispatchedOnLoad before resetting the flag
  - startPlaybackLoop resolves Dispatchers.Main dynamically per invocation via playbackDispatcherOverride or isDispatchNeeded probe falling back to Dispatchers.Default when Main is uninitialized
  - FlowDebuggerBroadcastReceiver registers and handles STATE_TOGGLE, SCENARIO, DISPATCH_STEP, clear_toggles, sanitizing keys/values/CRLFs cleanly, preserving dynamic defaultMainDispatcher (Unconfined fallback) and wiring hotReloadIoScope to instance ioDispatcher with finally pendingResult.finish()
  - AndroidPlatformDispatcher routes blank-target StepType.BROADCAST to com.jefferyforbes.flowdebugger.APPLY_STATE (preventing receiver self-loops) and merges active controller scenario/toggles/extras into putStepExtras across all step types
  - ./gradlew :flow-debugger:testAndroidHostTest :flow-debugger:desktopTest --no-daemon pass with zero new ATLAS ARCH-LAYER-INVERSION hits (.apply avoided)

tests:
  required:
    - FlowDebuggerControllerTest
    - FlowManifestTest
    - FlowDebuggerBroadcastReceiverTest
    - FlowDebuggerIntegrationTest
  commands:
    - run-summary ./gradlew :flow-debugger:testAndroidHostTest :flow-debugger:desktopTest --no-daemon
    - run-summary ./gradlew :flow-debugger:pitest --no-daemon

execution:
  branch: feature/flow-debugger-kmp/track-2b/state-toggles-controller-wiring
  pull_request: null
  commit: null
  agent: teamwork-orchestrator
---

# Plan: Track 2B — BroadcastReceiver `STATE_TOGGLE`/`SCENARIO` Wiring & `FlowDebuggerController` Hardening

## 1. Context & Rationale
Although `FlowStep` declares `scenarioId` and `stateToggles`, neither `FlowDebuggerBroadcastReceiver` nor `AndroidManifest.xml` registers or handles `STATE_TOGGLE`, `SCENARIO`, `DISPATCH_STEP`, or `clear_toggles` commands. Consequently, ADB broadcasts intended to toggle scenarios or feature flags during automated crawls or debugging are ignored silently, and `StatusPayload` omits active scenario/toggle state. Concurrently, `FlowDebuggerController` has three state-machine bugs: `applyManifest` fails to clear `stepDispatchedOnLoad` and guards empty flows poorly, `loadPreset` triggers a transient `PAUSED` emission via `pause()`, and `startPlaybackLoop` crashes on headless/uninitialized JVM dispatchers instead of falling back to `Dispatchers.Default`.

## 2. Acceptance Criteria
- [x] `FlowDebuggerController` exposes `activeScenario: StateFlow<String?>`, `stateToggles: StateFlow<Map<String, Boolean>>`, `stateExtras: StateFlow<Map<String, String>>`, `updateScenarioState(...)`, `clearScenarioState()`, and `dispatchStep(FlowStep)`, resetting scenario/toggle state cleanly on `resetForTesting()` and `applyManifest()`.
- [x] `applyManifest(manifest)` cancels `playbackJob`, clears `stepDispatchedOnLoad`, zeroes `_remainingCountdown`, guards `manifest.flows.isEmpty()` before indexing `[0]`, and lands directly on `PlaybackState.IDLE`.
- [x] `loadPreset(preset, autoExecuteFirstStep)` resets directly to `PlaybackState.IDLE` without emitting `PlaybackState.PAUSED`, and `stepNext()` reads `val alreadyDispatchedOnLoad = stepDispatchedOnLoad` before clearing it so `loadPreset` + `stepNext` advances to index `1` while idle `stepNext` executes index `0`.
- [x] `startPlaybackLoop` resolves dispatcher dynamically per call (`playbackDispatcherOverride ?: runCatching { Dispatchers.Main.also { it.isDispatchNeeded(EmptyCoroutineContext) } }.getOrElse { Dispatchers.Default }`) — never cached at object init — and marks `PlaybackState.COMPLETED` after completion only if still `PLAYING`.
- [x] `AndroidManifest.xml` and `FlowDebuggerBroadcastReceiver` handle `STATE_TOGGLE`, `SCENARIO`, `DISPATCH_STEP`, `clear_toggles` with regex/length/control-char sanitization (`reportError` on malformed inputs), include `activeScenario` / `activeStateToggles` / `activeStateExtras` in `StatusPayload`, bind `hotReloadIoScope` to instance `ioDispatcher`, and guard `goAsync()` with `finally { pendingResult?.finish() }`.
- [x] `AndroidPlatformDispatcher` routes blank-target `StepType.BROADCAST` steps to `"com.jefferyforbes.flowdebugger.APPLY_STATE"` (avoiding self-reentry into `FlowDebuggerBroadcastReceiver`), merges active controller scenario/toggles/extras into `Intent.putStepExtras` (`step` overrides controller), and avoids `.apply { ... }` to maintain zero new Atlas layer warnings.

## 3. Scope
- **Allowed Files**:
  - `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/controller/FlowDebuggerController.kt`
  - `flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/dispatch/AndroidPlatformDispatcher.kt`
  - `flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/receiver/FlowDebuggerBroadcastReceiver.kt`
  - `flow-debugger/src/androidMain/AndroidManifest.xml`
  - `flow-debugger/src/commonTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerControllerTest.kt`
  - `flow-debugger/src/commonTest/kotlin/com/jefferyforbes/flowdebugger/FlowManifestTest.kt`
  - `flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerBroadcastReceiverTest.kt`
  - `flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerIntegrationTest.kt`
  - `plans/flow-debugger-kmp/track-2b-state-toggles-controller-wiring.md`
- **Forbidden Files**:
  - `cli/**`, `flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/inspector/**`, `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/model/TouchTargetViolation.kt`, `flow-debugger/build.gradle.kts`

## 4. Architecture
- Strictly unidirectional flow: `FlowDebuggerBroadcastReceiver` (inbound transport & validation) -> `FlowDebuggerController` (commonMain state machine, zero Android imports) -> `PlatformDispatcher` port -> `AndroidPlatformDispatcher` (outbound Android Intents/broadcasts).
- **Failure Mode Boundaries**:
  - Malformed toggle keys, oversized payloads (`> 64` entries or `> 256` chars), or CRLF/control characters fail closed, invoke `FlowDebuggerController.reportError(...)`, and do not mutate state.
  - Strict MockK `Intent` test doubles fail on unstubbed `getBooleanExtra`; `optBooleanOrNull` probes safely (`hasExtra` / `runCatching` type-safe fallback on string/int extras).
  - Uninitialized `Dispatchers.Main` or null `Looper.getMainLooper()` falls back safely without unhandled exceptions (`Default` for playback loop; `Unconfined` inside `BroadcastReceiver`).
  - No self-loop: `FlowDebuggerBroadcastReceiver` intentionally never registers `APPLY_STATE`.

## 5. Implementation
1. Update `FlowDebuggerController.kt` with scenario/toggle/extra `StateFlow`s, `updateScenarioState`, `clearScenarioState`, `dispatchStep`, dynamic dispatcher probe in `startPlaybackLoop`, and `applyManifest` / `loadPreset` / `stepNext` state-machine fixes.
2. Update `AndroidPlatformDispatcher.kt` (`APPLY_STATE` default broadcast target, controller state merge inside `putStepExtras`, removing `.apply` blocks in touched sections).
3. Update `AndroidManifest.xml` and `FlowDebuggerBroadcastReceiver.kt` (actions, MockK-safe extra parsing, strict sanitization, `StatusPayload` fields, instance `ioDispatcher`, `finally` `pendingResult.finish()`).
4. Add targeted tests across `FlowDebuggerControllerTest.kt`, `FlowManifestTest.kt`, `FlowDebuggerBroadcastReceiverTest.kt`, and `FlowDebuggerIntegrationTest.kt` including negative sanitization/error boundary cases.

## 6. Testing Strategy
- Run `run-summary ./gradlew :flow-debugger:testAndroidHostTest :flow-debugger:desktopTest --no-daemon`.
- Run `run-summary ./gradlew :flow-debugger:pitest --no-daemon` and verify mutant coverage on updated controller/receiver logic.

## 7. Execution State Log
| Timestamp | State | Actor | Notes |
| :--- | :--- | :--- | :--- |
| 2026-11-14T21:57:00Z | planned | teamwork-orchestrator | Validated 100/100 via plan_validator |
| 2026-11-14T22:41:35Z | review_pending | teamwork-orchestrator | Executed by Worker-Track2B, reviewed APPROVED (129/129 Android + 33/33 desktop tests, 100.0/100 Compose stability, review-engine 100/100) |
