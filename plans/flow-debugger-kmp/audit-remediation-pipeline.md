---
contract:
  id: flow-debugger-kmp-audit-remediation
  version: 1
  project: flow-debugger-kmp
  task: audit-remediation
  objective: Remediate advisory complexity, Compose stability cascades, and test double isolation identified in full project audit.

status: planned

size:
  complexity: small
  expected_files: 7
  expected_modules: 2
  expected_tests: 194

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
    - flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/inspector/LayoutBoundsOverlayView.kt
    - flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/inspector/TouchTargetOverlayView.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/Main.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/compare/evidence/LayoutEvidence.kt
    - flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/ui/FlowDebuggerDrawer.kt
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/LayoutAuditorTest.kt
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/fixtures/FakeComposeBaseView.kt
  modules:
    - :flow-debugger
    - :cli
  architecture:
    - Inspector Overlays
    - CLI Command Dispatchers
    - Compose UI Drawer
    - Test Fixtures

acceptance_criteria:
  - atlas audit --project flow-debugger-kmp --complexity exits with code 0 and 0 parameter count violations
  - atlas compose audit --project flow-debugger-kmp achieves 100.0/100 stability score with 0 COMPOSE-STAB-003 violations
  - FakeComposeBaseView is extracted to standalone reusable fixture package com.jefferyforbes.flowdebugger.fixtures
  - All 194 existing unit and integration tests pass without regression via ./gradlew check

tests:
  required:
    - CliTest
    - CompareTest
    - LayoutAuditorTest
    - FlowDebuggerOverlayTest
  commands:
    - ./gradlew check
    - atlas audit --project flow-debugger-kmp --complexity
    - atlas compose audit --project flow-debugger-kmp

execution:
  branch: feature/flow-debugger/audit-remediation/pr-1-overlay-param-objects
  pull_request: null
  commit: null
  agent: Antigravity
---

# Plan: Flow Debugger Audit Remediation Pipeline

## 1. Context & Objective
Following the full project audit of `flow-debugger-kmp` (Score: 92/100, Tier A), four specific advisory and code hygiene opportunities were identified:
1. **Parameter Count Violations (`COMPLEXITY-002-PARAMS`)**: `drawGapIfOrthogonal` (10 params) and `drawTouchTargetBox` (8 params) exceed the 7-parameter error threshold.
2. **CLI Dispatch Complexity (`COMPLEXITY-001`)**: `dispatchOverlayCommand` (Cognitive 15/10), `dispatchAuditCommand` (Cognitive 11/10), and `pullAuditJson` (Cognitive 11/10) have duplicated flag parsing and branch nesting.
3. **Compose Stability Cascades (`COMPOSE-STAB-003`)**: 5 sub-composables in `FlowDebuggerDrawer.kt` forward entire composite models rather than primitive/stable slices, causing an 85.0/100 score instead of 100/100.
4. **Test Double Isolation (`TEST-DOUBLE-PRIVATE-INNER`)**: Inner test doubles `FakeComposeBaseView` and `CustomStoreSubclassView` in `LayoutAuditorTest.kt` violate Rule 6 reusable fixture standards.

This plan details a stacked 4-PR execution sequence to resolve all four items with zero behavioral drift and $<400$ LoC across the entire pipeline.

---

## 2. Stacked PR Partitioning Matrix

| PR # & Branch | Target Scope | Dependencies & Base | Verification Gates |
| :--- | :--- | :--- | :--- |
| **PR 1**: `feature/audit-remediation/pr-1-overlay-params`<br>Overlay Parameter Objects | `LayoutBoundsOverlayView.kt`<br>`TouchTargetOverlayView.kt` | Base: `main`<br>Deps: None | `./gradlew :flow-debugger:testAndroidHostTest`<br>`atlas audit --project flow-debugger-kmp --complexity` (0 param errors) |
| **PR 2**: `feature/audit-remediation/pr-2-cli-decomposition`<br>CLI Parser Decomposition | `Main.kt`<br>`LayoutEvidence.kt` | Base: `pr-1`<br>Deps: PR 1 | `./gradlew :cli:hostTest`<br>`atlas audit --project flow-debugger-kmp --complexity` (Cognitive $\le 10$) |
| **PR 3**: `feature/audit-remediation/pr-3-compose-stability`<br>Compose Stability Elevation | `FlowDebuggerDrawer.kt` | Base: `pr-2`<br>Deps: PR 2 | `./gradlew :flow-debugger:desktopTest`<br>`atlas compose audit --project flow-debugger-kmp` (100.0/100) |
| **PR 4**: `feature/audit-remediation/pr-4-test-fixtures`<br>Standalone Test Doubles | `LayoutAuditorTest.kt`<br>`fixtures/FakeComposeBaseView.kt` | Base: `pr-3`<br>Deps: PR 3 | `./gradlew check`<br>`review-engine --git-range main HEAD` (Score: 100/100) |

---

## 3. Out of Scope
- No changes to public API signatures in `FlowDebugger.kt` or `PlatformDispatcher.kt`.
- No modification of Compose Drawer visual layout, colors, typography, or interaction behavior.
- No changes to ADB wire protocols or CLI argument names/flags.

---

## 4. Phase-by-Phase Implementation Details

### Phase 1 (PR 1): Parameter Objects for Overlay Views
- **Goal**: Reduce parameter counts in `LayoutBoundsOverlayView` and `TouchTargetOverlayView` below 5.
- **Changes**:
  1. Define private/internal data class `OrthogonalGapBounds(val left: Float, val top: Float, val right: Float, val bottom: Float)` in `LayoutBoundsOverlayView.kt`.
  2. Refactor `drawGapIfOrthogonal(canvas: Canvas, r1: OrthogonalGapBounds, r2: OrthogonalGapBounds, density: Float)` (4 parameters).
  3. Define private/internal data class `TouchTargetBoxBounds(val left: Float, val top: Float, val right: Float, val bottom: Float, val widthPx: Float, val heightPx: Float)` in `TouchTargetOverlayView.kt`.
  4. Refactor `drawTouchTargetBox(canvas: Canvas, bounds: TouchTargetBoxBounds, density: Float)` (3 parameters).
- **Verification**:
  - `atlas audit --project flow-debugger-kmp --complexity` passes with 0 high-severity parameter count errors.
  - `./gradlew :flow-debugger:testAndroidHostTest` passes.

### Phase 2 (PR 2): CLI Parser & Evidence Extraction Decomposition
- **Goal**: Reduce cognitive complexity of CLI command dispatchers below 10.
- **Changes**:
  1. In `Main.kt`, extract shared flag parsing helper:
     `private fun parseMinTouchTargetOption(commandArgs: List<String>): Pair<Int?, String?>`
     Unifying `--target-dp`, `--min-touch-target`, `-P`, and `--platform` resolution across `dispatchAuditCommand` and `dispatchOverlayCommand`.
  2. In `LayoutEvidence.kt`, extract file retrieval iteration helper in `pullAuditJson`:
     `private fun pullFirstAvailableFile(adb: Adb, commands: List<List<String>>): String?`
- **Verification**:
  - `atlas audit --project flow-debugger-kmp --complexity` confirms cognitive complexity $\le 10$ on CLI functions.
  - `./gradlew :cli:hostTest` passes 44/44 tests.

### Phase 3 (PR 3): Jetpack Compose Gate 1 Stability 100/100
- **Goal**: Eliminate `COMPOSE-STAB-003` parameter cascade warnings in `FlowDebuggerDrawer.kt`.
- **Changes**:
  1. In `PlayerStepRow`: Hoist primitive/stable values (`name: String`, `type: String`, `targetSuffix: String`, `scenarioId: String?`, `stateToggles: Map<String, Boolean>`) or define stable UI model wrapper.
  2. In `PresetItemCard`: Pass primitive parameters `(name: String, description: String, isSelected: Boolean, onClick: () -> Unit)` rather than forwarding full `FlowDefinition`.
  3. In `AuditSummaryReportCard` & `FailingElementRow`: Hoist primitive properties `(id: String, className: String, widthDp: Int, heightDp: Int, widthDeficit: Int, heightDeficit: Int)`.
- **Verification**:
  - `atlas compose audit --project flow-debugger-kmp` achieves **100.0/100** score (0 violations).
  - `./gradlew :flow-debugger:desktopTest` passes.

### Phase 4 (PR 4): Reusable Test Double Fixtures
- **Goal**: Align test suite with Rule 6 standalone test doubles.
- **Changes**:
  1. Create `flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/fixtures/FakeComposeBaseView.kt`:
     ```kotlin
     package com.jefferyforbes.flowdebugger.fixtures
     
     import android.view.View
     import io.mockk.mockk
     
     open class FakeComposeBaseView : View(mockk(relaxed = true))
     class CustomStoreSubclassView : FakeComposeBaseView()
     ```
  2. Update `LayoutAuditorTest.kt` to import `FakeComposeBaseView` and `CustomStoreSubclassView` from the fixtures package.
- **Verification**:
  - `./gradlew check` passes 194/194 tests.
  - `review-engine --git-range main HEAD --summary` scores 100/100.

---

## 5. Testing & Verification Checklist
- [ ] `./gradlew :flow-debugger:testAndroidHostTest`
- [ ] `./gradlew :cli:hostTest`
- [ ] `./gradlew :flow-debugger:desktopTest`
- [ ] `./gradlew :flow-debugger:iosSimulatorArm64Test`
- [ ] `./gradlew check` (All 194 tests passing)
- [ ] `atlas audit --project flow-debugger-kmp --complexity` (Zero violations)
- [ ] `atlas compose audit --project flow-debugger-kmp` (100.0/100)
- [ ] `./gradlew assemble` (CLI binary compiles and installs cleanly)

---

## 6. Execution State Log
| Timestamp | State | Actor | Notes |
| :--- | :--- | :--- | :--- |
| 2026-10-24T21:58:00Z | planned | Antigravity | Formulated stacked 4-PR remediation contract. |
