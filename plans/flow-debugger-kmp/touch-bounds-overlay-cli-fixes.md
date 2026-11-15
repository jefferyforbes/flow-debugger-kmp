---
contract:
  id: flow-debugger-kmp-touch-bounds-overlay-cli-fixes
  version: 1
  project: flow-debugger-kmp
  task: touch-bounds-overlay-cli-fixes
  objective: Fix TOUCH_BOUNDS_ON threshold resolution in FlowDebuggerBroadcastReceiver, active overlay restoration in Main.kt, hot-reload manifest guard in FlowDebugger.kt, rich status output and CLI command dispatch for state and scenario execution in Main.kt, and register macosArm64Test Gradle alias.

status: approved

size:
  complexity: medium
  expected_files: 8
  expected_loc: 280
  expected_modules: 2
  expected_tests: 8

predictability:
  confidence: high
  unknowns: []

risk:
  architectural: low
  regression: low
  external_dependencies: low

dependencies:
  prerequisites: []
  blockers: []

parallelizable: false

scope:
  files:
    - flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/receiver/FlowDebuggerBroadcastReceiver.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/Main.kt
    - flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/FlowDebugger.kt
    - build.gradle.kts
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerBroadcastReceiverTest.kt
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerTest.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/CliTest.kt
    - plans/flow-debugger-kmp/touch-bounds-overlay-cli-fixes.md
  modules:
    - :flow-debugger
    - :cli
  architecture:
    - ADB Broadcast Command Receiver (:flow-debugger/receiver)
    - Runtime Initialization & Manifest Loader (:flow-debugger)
    - Native CLI Command Dispatcher & Status Formatter (:cli)
    - Root Build Configuration

acceptance_criteria:
  - TOUCH_BOUNDS_ON broadcast action parses and updates the touch target overlay threshold from min_touch_target intent extra via resolveMinTouchTarget(intent) without requiring a separate threshold intent.
  - flow_debugger capture --clean, --no-bounds, and --no-touch restore prior active overlay states to ON upon completion when they were previously active.
  - FlowDebugger.initJob checks FlowDebuggerController.hasExplicitHotReload before applying bundled manifests.
  - flow_debugger status displays activeScenario, activeStateToggles, activeStateExtras, and lastError when present.
  - CLI dispatches STATE_TOGGLE, SCENARIO, DISPATCH_STEP, and clear_toggles via ad-hoc command invocations.
  - ./gradlew test and ./gradlew macosArm64Test pass with zero failures.

tests:
  required:
    - FlowDebuggerBroadcastReceiverTest
    - FlowDebuggerTest
    - CliTest
  commands:
    - run-summary ./gradlew test
    - run-summary ./gradlew macosArm64Test
    - run-summary ./gradlew check

execution:
  branch: feature/flow-debugger-kmp/pr-1-touch-bounds-cli-fixes
  pull_request: null
  commit: null
  agent: teamwork_worker
---

# Plan: PR 1 — Broadcast Receiver and CLI Enhancements

## 1. Context & Rationale
Several key integration points between the CLI and Android runtime require fixes:
1. `TOUCH_BOUNDS_ON` broadcast handling in `FlowDebuggerBroadcastReceiver.kt` uses a parameterless simple action closure, ignoring `min_touch_target` intent extra and always defaulting to 48dp unless a separate intent is sent.
2. In `Main.kt`, `restoreOverlayStates` incorrectly checks `!priorLayoutOn` and `!priorTouchOn` to send `OFF`, but fails to broadcast `LAYOUT_BOUNDS_ON` and `TOUCH_BOUNDS_ON` when the overlays were previously active prior to a clean/no-overlay capture.
3. In `FlowDebugger.kt`, asynchronous `loadInitialManifestAsync` does not check `FlowDebuggerController.hasExplicitHotReload`, risking clobbering hot-reloaded manifests if hot-reload occurs during initial manifest loading.
4. `printParsedStatusFields` in `Main.kt` omits `activeScenario`, `activeStateToggles`, `activeStateExtras`, and `lastError` emitted in `StatusPayload`.
5. CLI `dispatchCommand` in `Main.kt` lacks dispatch routing for `state-toggle` / `STATE_TOGGLE`, `scenario` / `SCENARIO`, `dispatch-step` / `DISPATCH_STEP`, and `clear-toggles` / `clear_toggles`.
6. Root `build.gradle.kts` lacks `macosArm64Test` alias pointing to `:cli:hostTest`.

## 2. Acceptance Criteria
- [x] `TOUCH_BOUNDS_ON` broadcast action parses and updates the touch target overlay threshold from `min_touch_target` intent extra without requiring a separate threshold intent.
- [x] `flow_debugger capture --clean`, `--no-bounds`, and `--no-touch` restore prior active overlay states to `ON` upon completion when they were previously active.
- [x] `FlowDebugger.initJob` checks `FlowDebuggerController.hasExplicitHotReload` before applying bundled manifests.
- [x] `flow_debugger status` displays `activeScenario`, `activeStateToggles`, `activeStateExtras`, and `lastError` when present.
- [x] CLI dispatches `STATE_TOGGLE`, `SCENARIO`, `DISPATCH_STEP`, and `clear_toggles` via ad-hoc command invocations.
- [x] `./gradlew test` and `./gradlew macosArm64Test` pass with zero failures.

## 3. Scope
- **Allowed Files**:
  - `flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/receiver/FlowDebuggerBroadcastReceiver.kt`
  - `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/Main.kt`
  - `flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/FlowDebugger.kt`
  - `build.gradle.kts`
  - `flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerBroadcastReceiverTest.kt`
  - `flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerTest.kt`
  - `cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/CliTest.kt`
  - `plans/flow-debugger-kmp/touch-bounds-overlay-cli-fixes.md`

## 4. Architecture & Design
- **Single Declaration (`BOOST-003`)**: All modifications reside within existing files and modify existing functions or add private/internal helpers.
- **Pure Helpers for CLI Logic**: In `Main.kt`, expose internal pure formatting/resolution helpers (`formatParsedStatusLines`, `determineOverlayRestorationActions`, `buildCommandBroadcastArgs`) to allow comprehensive unit testing in `CliTest.kt` without requiring live ADB connections.
- **Fail-Safe Dispatching**: All CLI command dispatch branches properly validate argument bounds and provide helpful error output and exit codes.

## 5. Implementation Steps
1. Checkout `feature/flow-debugger-kmp/pr-1-touch-bounds-cli-fixes` from `main`.
2. Commit approved plan contract `plans/flow-debugger-kmp/touch-bounds-overlay-cli-fixes.md`.
3. In `build.gradle.kts`, register `tasks.register("macosArm64Test") { dependsOn(":cli:hostTest") }`.
4. In `FlowDebuggerBroadcastReceiver.kt`, update `onReceive` and `handleCompositeAction` to pass `resolveMinTouchTarget(intent)` to `FlowDebuggerController.setTouchTargetOverlayEnabled(true, ...)`.
5. In `Main.kt`, fix `restoreOverlayStates` logic, enrich `printParsedStatusFields`, and add command routing for state/scenario actions.
6. In `FlowDebugger.kt`, add `hasExplicitHotReload` check to `loadInitialManifestAsync`.
7. Add unit tests in `FlowDebuggerBroadcastReceiverTest.kt`, `FlowDebuggerTest.kt`, and `CliTest.kt`.
8. Verify with `./gradlew test`, `./gradlew macosArm64Test`, and `./gradlew check`.
9. Publish PR on isolated branch.
