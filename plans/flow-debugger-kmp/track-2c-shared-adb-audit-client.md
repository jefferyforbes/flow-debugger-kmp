---
contract:
  id: flow-debugger-kmp-track-2c-shared-adb-audit-client
  version: 1
  project: flow-debugger-kmp
  task: track-2c-shared-adb-audit-client
  objective: Extract a shared AdbAuditClient in :cli owning validated package resolution, logcat clearing and audit capture, status fetching, display baseline snapshot/restoration, and safe text injection with InputPartition.Empty clearing, migrating Main.kt and LayoutEvidence.kt to reuse it.

status: review_pending

size:
  complexity: medium
  expected_files: 7
  expected_loc: 380
  expected_modules: 1
  expected_tests: 10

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

parallelizable: true

scope:
  files:
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/compare/record/AdbAuditClient.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/Main.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/compare/evidence/LayoutEvidence.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/compare/AdbAuditClientTest.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/compare/CompareTest.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/CliTest.kt
    - plans/flow-debugger-kmp/track-2c-shared-adb-audit-client.md
  modules:
    - :cli
  architecture:
    - Shared CLI ADB Audit & Control Client (:cli/compare/record)
    - Compare Evidence Capture (:cli/compare/evidence)
    - CLI Entrypoint Delegation (:cli)

acceptance_criteria:
  - AdbAuditClient.kt declares exactly one top-level internal class AdbAuditClient(private val adb: AdbRunner, private val sleepFn: (Long) -> Unit) conforming to BOOST-003 and parameter count <= 4
  - clearAuditArtifacts validates package name via CliPlatformUtils.isValidPackageName, invokes adb.run(listOf("logcat", "-c")) before triggerAudit, and clears run-as, /sdcard, and /data/local/tmp files
  - sendInputText(text, clearFirst) clears active text fields on empty input (KEYCODE_MOVE_END + KEYCODE_DEL), chunks printable ASCII <= 64 chars with mksh metacharacter escaping and %s space encoding, and probes ADBKeyboard ADB_INPUT_B64 for non-ASCII strings with a logged non-crashing stock-IME fallback
  - Main.kt and LayoutEvidence.kt delegate audit triggering/polling/status/package lookup cleanly to AdbAuditClient, and LayoutEvidence preserves full public API plus captureWithClient seam covered by FakeAdbRunner tests
  - ./gradlew :cli:hostTest :cli:assemble --no-daemon pass with zero new Atlas complexity or layer violations

tests:
  required:
    - AdbAuditClientTest
    - CompareTest
    - CliTest
  commands:
    - run-summary ./gradlew :cli:hostTest --no-daemon
    - run-summary ./gradlew :cli:assemble --no-daemon

execution:
  branch: feature/flow-debugger-kmp/track-2c/shared-adb-audit-client
  pull_request: null
  commit: null
  agent: teamwork-orchestrator
---

# Plan: Track 2C — Shared `AdbAuditClient` & CLI/Compare Evidence Consolidation

## 1. Context & Rationale
ADB layout audit logic (active window package resolution via `dumpsys`, stale file deletion, broadcast triggering, `run-as`/`/sdcard`/`/data/local/tmp`/`logcat` polling, and status querying) is duplicated between `Main.kt` and `LayoutEvidence.kt`. Neither path clears the logcat ring buffer via `logcat -c` before triggering an audit, allowing stale `FLOW_DEBUGGER_AUDIT` lines from prior runs to bleed into subsequent reads. Meanwhile, `AutonomousCrawlerEngine` needs safe input injection (handling `InputPartition.Empty` clearing, `mksh` shell metacharacters, spaces, newlines/tabs, and non-ASCII fallback) plus display baseline capture/restoration. Consolidating these capabilities into `AdbAuditClient` backed by `AdbRunner` eliminates duplication and enables unit testing via `FakeAdbRunner`.

## 2. Acceptance Criteria
- [x] `AdbAuditClient` implements `resolveActivePackage()`, `clearAuditArtifacts(pkg)`, `triggerAudit(pkg, minTouchTargetDp)`, `pullAuditJsonOnce(pkg)`, `captureAuditJson(pkg, minTouchTargetDp, maxAttempts, intervalMs)`, `fetchStatusJson(pkg)`, `sendActionBroadcast(pkg, action, extras)`, `captureDisplayBaseline()`, `restoreDisplayBaseline(pkg, baseline)`, and `sendInputText(text, clearFirst)`.
- [x] Every ADB command accepting `pkg` rejects blank strings or invalid package identifiers via `CliPlatformUtils.isValidPackageName` (returning `null` / empty / throwing `IllegalArgumentException` explicitly without executing raw shell fragments).
- [x] `clearAuditArtifacts` runs `logcat -c` prior to broadcast trigger so `pullAuditJsonOnce` never consumes stale audit logs.
- [x] `sendInputText` handles `InputPartition.Empty` (emits field-clear keyevents `KEYCODE_MOVE_END` + `KEYCODE_DEL`), chunks printable ASCII (`<= 64` chars) with `mksh` metacharacter escaping (`$`, `` ` ``, `"`, `\`, `'`, `;`, `&`, `|`, `<`, `>`, `(`, `)`, `*`, `?`) and `%s`, emits keyevents `KEYCODE_TAB` / `KEYCODE_ENTER` cleanly, and probes `ime list -s` for `ADBKeyboard` (`ADB_INPUT_B64` broadcast) on non-ASCII inputs (`RtlArabic`, `EmojiUnicode`) logging a non-fatal fallback notice if running on a stock IME.
- [x] `Main.kt` and `LayoutEvidence.kt` reuse `AdbAuditClient`, preserving all existing CLI output formatting, JSON error payloads, and `LayoutEvidence.captureWithClient(...)` testability via `FakeAdbRunner`.

## 3. Scope
- **Allowed Files**:
  - `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/compare/record/AdbAuditClient.kt`
  - `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/Main.kt`
  - `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/compare/evidence/LayoutEvidence.kt`
  - `cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/compare/AdbAuditClientTest.kt`
  - `cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/compare/CompareTest.kt`
  - `cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/CliTest.kt`
  - `plans/flow-debugger-kmp/track-2c-shared-adb-audit-client.md`
- **Forbidden Files**:
  - `flow-debugger/**`, `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/**`

## 4. Architecture
- `:cli` infrastructure layer (`compare.record` + `compare.evidence` + `Main.kt` entrypoint), depending purely on existing `AdbRunner`, `Adb`, `CliPlatformUtils`, and `Proc`. Zero Android library dependencies.
- **Failure Mode Boundaries**:
  - If all pull channels (`run-as`, `/sdcard`, `/data/local/tmp`, `logcat`) return invalid, truncated, or empty JSON within `maxAttempts`, `captureAuditJson` returns `null` rather than throwing a serialization error.
  - If `dumpsys window` has null/blank `mCurrentFocus`, `resolveActivePackage()` falls back to `dumpsys activity activities` and returns `null` on offline/no-focus failure.
  - If `ADBKeyboard` is not installed (`ime list -s` check returns negative), non-ASCII vectors log a structured fallback skip/safe ASCII behavior rather than aborting the crawl run with non-zero shell failures.
  - Display baseline restoration clamps parsed `font_scale` (`0.5f..2.0f`) and `uimode night` failures gracefully inside `restoreDisplayBaseline`.

## 5. Implementation
1. Author `AdbAuditClient.kt` with cohesive private helpers (`<= 4` parameters per method/function) reusing `CliPlatformUtils.parseLogcatAuditOutput` and `CliPlatformUtils.isValidPackageName`.
2. Update `LayoutEvidence.kt` (`capture` delegating to `internal fun captureWithClient`) and `Main.kt` (`audit`, `status`, package resolution, and shared broadcast helpers) to delegate to `AdbAuditClient`.
3. Add `AdbAuditClientTest.kt` using `FakeAdbRunner` covering package validation failures, `logcat -c` ordering before broadcast, pull channel fallbacks, `InputPartition.Empty` clearing, ASCII `mksh` escaping, `ADBKeyboard` fallback, display baseline snapshot/restore, and `LayoutEvidence.captureWithClient`.
4. Verify and extend `CompareTest.kt` and `CliTest.kt` to ensure CLI parity.

## 6. Testing Strategy
- Run `run-summary ./gradlew :cli:hostTest --no-daemon`.
- Run `run-summary ./gradlew :cli:assemble --no-daemon` to build updated `tools/flow_debugger`.

## 7. Execution State Log
| Timestamp | State | Actor | Notes |
| :--- | :--- | :--- | :--- |
| 2026-11-14T21:57:00Z | planned | teamwork-orchestrator | Validated 100/100 via plan_validator |
| 2026-11-14T22:19:45Z | review_pending | teamwork-orchestrator | Executed by Worker-Track2C, reviewed APPROVED (82/82 CLI tests, flow_debugger.kexe assembled, 0 BOOST-003/complexity violations) |
