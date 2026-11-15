---
contract:
  id: flow-debugger-kmp-track-1-release-pitest-git-hygiene
  version: 1
  project: flow-debugger-kmp
  task: track-1-release-pitest-git-hygiene
  objective: Retain DefaultFlowDebuggerLifecycleBridge in consumer ProGuard rules, target Pitest mutations strictly at production androidMain/commonMain classes instead of host tests, and untrack/ignore .tmp and .artifacts files.

status: review_pending

size:
  complexity: small
  expected_files: 6
  expected_loc: 110
  expected_modules: 1
  expected_tests: 2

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
    - flow-debugger/consumer-rules.pro
    - flow-debugger/build.gradle.kts
    - .gitignore
    - .tmp/
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerTest.kt
    - plans/flow-debugger-kmp/track-1-release-pitest-git-hygiene.md
  modules:
    - :flow-debugger
  architecture:
    - Consumer ProGuard Keep Configuration
    - Pitest Gradle Verification Configuration
    - Git Hygiene & Artifact Ignoring

acceptance_criteria:
  - flow-debugger/consumer-rules.pro contains an explicit -keep rule for com.jefferyforbes.flowdebugger.ui.lifecycle.DefaultFlowDebuggerLifecycleBridge { <init>(); }
  - ./gradlew :flow-debugger:pitest --no-daemon generates flow-debugger/build/reports/pitest/mutations.xml containing production mutations (FlowDebuggerController, LayoutAuditor, FlowDebuggerBroadcastReceiver) and zero *Test or fixtures.* mutations
  - .gitignore excludes .tmp/ and .artifacts/, and git ls-files .tmp returns empty output
  - FlowDebuggerTest verifies FlowDebuggerLifecycleBridge reflection lookup and consumer keep rule coverage, and ./gradlew :flow-debugger:testAndroidHostTest --no-daemon passes

tests:
  required:
    - FlowDebuggerTest
  commands:
    - run-summary ./gradlew :flow-debugger:testAndroidHostTest --no-daemon
    - run-summary ./gradlew :flow-debugger:pitest --no-daemon
    - git ls-files .tmp

execution:
  branch: feature/flow-debugger-kmp/track-1/release-pitest-git-hygiene
  pull_request: null
  commit: null
  agent: teamwork-orchestrator
---

# Plan: Track 1 — Release ProGuard Keep Rules, Pitest Production Config & `.tmp/` Git Hygiene

## 1. Context & Rationale
Under R8 release builds (`enableInRelease = true`), `FlowDebuggerLifecycleBridge` resolves `com.jefferyforbes.flowdebugger.ui.lifecycle.DefaultFlowDebuggerLifecycleBridge` via `Class.forName(...)` and silently falls back to a no-op stub when missing. `flow-debugger/consumer-rules.pro` keeps `FlowDebuggerLifecycleCallbacks` but omits `DefaultFlowDebuggerLifecycleBridge`. Additionally, `:flow-debugger:pitest` resolves the runtime JAR rather than compiled `classes/kotlin/android/main` classes without `--mutableCodePaths` or `--excludedClasses`, causing Pitest to mutate `*Test.kt` files (`392/2010` mutations in `LayoutAuditorTest.kt`) while skipping production code. Finally, 5 JSON files under `.tmp/` are tracked in git because `.gitignore` omits `.tmp/` and `.artifacts/`.

## 2. Acceptance Criteria
- [x] `flow-debugger/consumer-rules.pro` keeps `com.jefferyforbes.flowdebugger.ui.lifecycle.DefaultFlowDebuggerLifecycleBridge { <init>(); }` so reflection fallback error conditions are eliminated in release APK builds.
- [x] `flow-debugger/build.gradle.kts` passes `files(androidMainClassesDir)` on the `pitest` classpath plus `--mutableCodePaths` pointing to `build/classes/kotlin/android/main` and `--excludedClasses` filtering `*Test,*Test$*,com.jefferyforbes.flowdebugger.fixtures.*,*.ComposableSingletons*`.
- [x] `./gradlew :flow-debugger:pitest --no-daemon` completes with exit code `0` and `flow-debugger/build/reports/pitest/mutations.xml` contains zero `<sourceFile>` entries ending in `Test.kt`.
- [x] `.gitignore` ignores `.tmp/` and `.artifacts/`, and `git ls-files .tmp` emits empty output after index untracking (failing loudly if tracked `.tmp/` entries remain).
- [x] `FlowDebuggerTest.kt` adds explicit regression coverage verifying `DefaultFlowDebuggerLifecycleBridge` reflection loading and non-empty keep rule definition with zero unhandled null or missing-file failures.

## 3. Scope
- **Allowed Files**:
  - `flow-debugger/consumer-rules.pro`
  - `flow-debugger/build.gradle.kts`
  - `.gitignore`
  - `.tmp/` (index removal only via `git rm -r --cached .tmp`)
  - `flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerTest.kt`
  - `plans/flow-debugger-kmp/track-1-release-pitest-git-hygiene.md`
- **Forbidden Files**:
  - `cli/**`, `flow-debugger/src/commonMain/**`, `flow-debugger/src/androidMain/**`

## 4. Architecture
- Build & obfuscation boundary only: no runtime API changes in `:flow-debugger` or `:cli`.
- **Failure Mode Boundaries**:
  - If `androidMainClassesDir` is missing prior to execution, `dependsOn("compileAndroidMain", "compileAndroidHostTest")` guarantees directory materialization before Pitest launches (no null or empty classpath failures).
  - If `--excludedClasses` uses `*Test`, verify no production class in `commonMain`/`androidMain` has a `*Test` suffix so valid classes are never skipped.
  - Guard test verification reading `consumer-rules.pro` with fallback path lookup (`File("consumer-rules.pro")` vs `File("flow-debugger/consumer-rules.pro")`) so Gradle working-directory differences never cause spurious file-not-found errors.

## 5. Implementation
1. Edit `flow-debugger/consumer-rules.pro` to add `-keep class com.jefferyforbes.flowdebugger.ui.lifecycle.DefaultFlowDebuggerLifecycleBridge { <init>(); }`.
2. Edit `flow-debugger/build.gradle.kts` `pitest` task: resolve `val androidMainClassesDir = layout.buildDirectory.dir("classes/kotlin/android/main").get().asFile`, append `files(androidMainClassesDir)` to `classpath`, and pass `--mutableCodePaths` and `--excludedClasses` arguments.
3. Edit `.gitignore` to append `.tmp/` and `.artifacts/`, and run `git rm -r --cached .tmp`.
4. Add unit test cases to `FlowDebuggerTest.kt` asserting `DefaultFlowDebuggerLifecycleBridge` reflection resolution and verifying `consumer-rules.pro` retains the keep directive.

## 6. Testing Strategy
- Run `run-summary ./gradlew :flow-debugger:testAndroidHostTest --no-daemon`.
- Run `run-summary ./gradlew :flow-debugger:pitest --no-daemon` and inspect `flow-debugger/build/reports/pitest/mutations.xml` to verify production class mutations and zero test-file mutations.
- Run `git ls-files .tmp` and verify zero stdout lines.

## 7. Execution State Log
| Timestamp | State | Actor | Notes |
| :--- | :--- | :--- | :--- |
| 2026-11-14T21:57:00Z | planned | teamwork-orchestrator | Validated 100/100 via plan_validator |
| 2026-11-14T22:06:35Z | review_pending | teamwork-orchestrator | Executed by Worker-Track1, reviewed APPROVED (108/108 host tests, 4124 Pitest production mutations, 0 *Test mutations, 0 tracked .tmp files) |
