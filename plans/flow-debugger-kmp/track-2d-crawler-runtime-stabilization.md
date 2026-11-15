---
contract:
  id: flow-debugger-kmp-track-2d-crawler-runtime-stabilization
  version: 1
  project: flow-debugger-kmp
  task: track-2d-crawler-runtime-stabilization
  objective: Resolve all 5 AutonomousCrawlerEngine runtime bugs (Compose is_editable detection, bounds_dp + consumed fallback pool + coordinate clamping, backtrack ping-pong/maxDepth/post-exit transition resolution, IPOG matrix dispatch/try-finally teardown/env hashing, and logcat -c + safe fuzzer injection).

status: review_pending

size:
  complexity: medium
  expected_files: 7
  expected_loc: 380
  expected_modules: 1
  expected_tests: 12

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
    - flow-debugger-kmp-track-2b-state-toggles-controller-wiring
    - flow-debugger-kmp-track-2c-shared-adb-audit-client
  blockers: []

parallelizable: false

scope:
  files:
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlCommand.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlElement.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlStateNode.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngine.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/StateGraphTest.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngineTest.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerIntegrationTest.kt
    - plans/flow-debugger-kmp/track-2d-crawler-runtime-stabilization.md
  modules:
    - :cli
  architecture:
    - Crawler State Graph Models (:cli/crawl)
    - Autonomous DFS Crawler & IPOG Matrix Orchestrator (:cli/crawl)

acceptance_criteria:
  - CrawlElement adds val isEditable: Boolean = false plus fun uniqueKey(): String, and extractInteractiveElements prioritizes elemObj["is_editable"] while falling back cleanly for legacy JSON
  - Bounds resolution prioritizes direct bounds_dp on interactive_elements[], consumes matched entries from an ordered fallback views[] list so duplicate unnamed elements retain distinct coordinates, and guards centerX/centerY with positive/NaN density checks, zero-area skipping, and optional screen clamping
  - CrawlDFS tracks lastActionType, deadBacktrackStates, and maxDepth limit (historyStack.size < config.maxDepth), pushes historyStack only on distinct forward transitions, unwinds cycle entries, resolves pendingTransition (both Forward and Backtrack) using actual post-action captures including one post-loop observation audit without fabricating self-loop edges on exit
  - CrawlStateNode.computeStateHash accepts defaulted environment: Map<String, String> = emptyMap() preserving exact 4-arg hashes when empty and hashing sorted env:k=v when present; matrix exploration dispatches scenario/state_toggle broadcasts per row, snapshots display baseline, and restores baseline + clear_toggles inside try/finally
  - Audit snapshots delegate to AdbAuditClient (executing logcat -c prior to broadcast) and input injection dispatches all 7 InputPartitions safely via AdbAuditClient.sendInputText
  - ./gradlew check test :cli:assemble --no-daemon pass and atlas audit reports 0 BOOST-003 violations

tests:
  required:
    - StateGraphTest
    - AutonomousCrawlerEngineTest
    - AutonomousCrawlerIntegrationTest
  commands:
    - run-summary ./gradlew :cli:hostTest --no-daemon
    - run-summary ./gradlew :cli:assemble --no-daemon
    - run-summary ./gradlew check test --no-daemon

execution:
  branch: feature/flow-debugger-kmp/track-2d/crawler-runtime-stabilization
  pull_request: null
  commit: null
  agent: teamwork-orchestrator
---

# Plan: Track 2D — `AutonomousCrawlerEngine` 5 Runtime Bug Fixes

## 1. Context & Rationale
Auditing `AutonomousCrawlerEngine` against live Android/Compose runs identified five runtime defects:
1. Compose text fields lack `"Edit"` in `class_name`, causing `extractInteractiveElements` to treat editable Compose nodes as tap buttons instead of input targets.
2. Lookup via `viewsById[elementId]` collides all `"no-id"` / duplicate elements onto the first matching rectangle, lacks zero-area/clamping guards, and ignores `exploredKeys` bounds uniqueness.
3. Unconditional `historyStack.push`, lack of `deadBacktrackStates`/`maxDepth` enforcement, missing post-backtrack edge resolution, and synthetic `previousStateHash -> previousStateHash` fallback self-loops corrupt the explored transition graph on modal dialogs or app exits.
4. `resolveAndApplyMatrixEnvironment` leaves scenario/toggle pairs in debug logs without dispatching them via ADB, omits `try/finally` restoration of display baseline/`clear_toggles`, and omits environment parameters from `computeStateHash`.
5. Direct inline audit commands omit `logcat -c` and crash/truncate on unescaped spaces, `mksh` shell metacharacters, `Empty` clearing, and non-ASCII strings.

## 2. Acceptance Criteria
- [x] `CrawlElement` preserves 7-arg construction (`isEditable: Boolean = false` appended) and implements `uniqueKey()` (`"$id@$leftDp,$topDp,${widthDp}x${heightDp}"`); `exploredKeys` keys on `"$stateHash|${action.element.uniqueKey()}"`.
- [x] `extractInteractiveElements` checks `elemObj["is_editable"]?.jsonPrimitive?.booleanOrNull == true` first and preserves legacy substring heuristics only when absent; resolves `bounds_dp` directly on interactive items or consumes unique entries from an ordered fallback `views[]` pool, skipping `<= 0dp` elements and clamping screen coordinates when density/screen bounds exist.
- [x] DFS crawl loop prevents backtrack ping-pong (`lastActionType`, `deadBacktrackStates` blacklist on repeated backtrack no-ops, `historyStack` unwind on revisited hashes, `historyStack.size < config.maxDepth`), resolves forward and backtrack `pendingTransition` edges from observed audits, and executes one post-loop final audit if `pendingTransition != null` (dropping unresolved exit transitions rather than fabricating self-loops).
- [x] `CrawlStateNode.computeStateHash` preserves exact 4-argument 16-char hash output when `environment.isEmpty()` and mixes sorted `env:k=v` entries when non-empty.
- [x] Matrix runner resets prior toggles, dispatches `scenario` and `state_toggle` parameters via `AdbAuditClient`, snapshots/restores display baseline (`font_scale`, `uimode night`) + `clear_toggles` unconditionally inside `try/finally`, captures snapshots via `AdbAuditClient`, and injects all 7 `InputPartition` vectors via `AdbAuditClient.sendInputText`.

## 3. Scope
- **Allowed Files**:
  - `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlCommand.kt`
  - `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlElement.kt`
  - `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlStateNode.kt`
  - `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngine.kt`
  - `cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/StateGraphTest.kt`
  - `cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngineTest.kt`
  - `cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerIntegrationTest.kt`
  - `plans/flow-debugger-kmp/track-2d-crawler-runtime-stabilization.md`
- **Forbidden Files**:
  - `flow-debugger/**`, `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/compare/**`, `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/Main.kt`

## 4. Architecture
- `:cli/crawl` orchestration layer consuming `AdbAuditClient` from `:cli/compare/record` (`track-2c`), matching JSON fields from `:flow-debugger/inspector` (`track-2a`), and targeting broadcast endpoints in `:flow-debugger/receiver` (`track-2b`).
- **Failure Mode Boundaries**:
  - If `captureAuditSnapshot` returns null after an action (app exited, backgrounded, or timeout), loop terminates safely, drops any unconfirmed transition instead of adding corrupt edges, and runs the `finally` restoration block cleanly.
  - If `KEYCODE_BACK` is swallowed twice from the same state, `deadBacktrackStates` prevents infinite backtrack retries.
  - Zero or invalid display density (`<= 0f` or NaN) falls back safely to `1.0f` density / unscaled coordinate bounds without division errors.
  - Empty `maxDepth <= 0` or `maxStates <= 0` boundaries terminate immediately after capturing the initial root state.

## 5. Implementation
1. Update `CrawlElement.kt` (`val isEditable: Boolean = false`, `fun uniqueKey()`) and `CrawlStateNode.kt` (`environment: Map<String, String> = emptyMap()`).
2. Refactor `AutonomousCrawlerEngine.kt` to delegate ADB calls to `AdbAuditClient`, apply all 5 bug fixes with `<= 4` parameters per helper (`BOOST-003` compliant), and guarantee `try/finally` restoration.
3. Expand `StateGraphTest.kt`, author/update `AutonomousCrawlerEngineTest.kt`, and extend `AutonomousCrawlerIntegrationTest.kt` using `FakeAdbRunner` to test duplicate `"no-id"` elements, Compose `is_editable`, modal backtrack blacklisting, `maxDepth`, post-exit observation drop, matrix `try/finally` restore on exception/failure, and 7 `InputPartition` vectors.

## 6. Testing Strategy
- Run `run-summary ./gradlew :cli:hostTest --no-daemon`.
- Run `run-summary ./gradlew :cli:assemble --no-daemon`.
- Run `run-summary ./gradlew check test --no-daemon`.

## 7. Execution State Log
| Timestamp | State | Actor | Notes |
| :--- | :--- | :--- | :--- |
| 2026-11-14T21:57:00Z | planned | teamwork-orchestrator | Validated 100/100 via plan_validator |
| 2026-11-14T22:59:45Z | review_pending | teamwork-orchestrator | Executed by Worker-Track2D, reviewed APPROVED (96/96 :cli:hostTest, tools/flow_debugger 1.0.2, review-engine 100/100, 0 BOOST-003 violations) |
