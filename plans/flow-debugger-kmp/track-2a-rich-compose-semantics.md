---
contract:
  id: flow-debugger-kmp-track-2a-rich-compose-semantics
  version: 1
  project: flow-debugger-kmp
  task: track-2a-rich-compose-semantics
  objective: Emit bounds_dp and is_editable on TouchTargetViolation interactive elements, add Compose editable detection and recursive-DFS descendant label resolution with IdentityHashMap cycle guards and interactive barriers, and detect editable Android View subclasses safely.

status: review_pending

size:
  complexity: medium
  expected_files: 7
  expected_loc: 320
  expected_modules: 1
  expected_tests: 12

predictability:
  confidence: high
  unknowns: []

risk:
  architectural: low
  regression: low
  external_dependencies: low

dependencies:
  prerequisites:
    - flow-debugger-kmp-track-1-release-pitest-git-hygiene
  blockers: []

parallelizable: true

scope:
  files:
    - flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/model/TouchTargetViolation.kt
    - flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/inspector/LayoutAuditor.kt
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/LayoutAuditorTest.kt
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/fixtures/AppCompatEditText.kt
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/fixtures/CustomStoreField.kt
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/fixtures/TextInputEditText.kt
    - plans/flow-debugger-kmp/track-2a-rich-compose-semantics.md
  modules:
    - :flow-debugger
  architecture:
    - Layout Audit Serializable Model (:flow-debugger/model)
    - Android & Compose Window Layout Inspector (:flow-debugger/inspector)

acceptance_criteria:
  - TouchTargetViolation declares @SerialName("bounds_dp") val boundsDp: ComponentBounds? = null and @SerialName("is_editable") val isEditable: Boolean = false while maintaining 100.0/100 Compose stability
  - LayoutAuditor.extractComposeNodes preserves pre-order recursive DFS traversal using IdentityHashMap<Any, Boolean> plus positive-ID tracking (rawId > 0) so unkeyed id == 0 siblings are never dropped and views index ordering remains unchanged
  - resolveDescendantLabel stops at interactive child barriers and hidden nodes (InvisibleToUser / HideFromAccessibility), excludes EditableText so field IDs stay invariant across text input, and caps traversal at depth 6, 32 nodes, and 128 chars
  - Android views populate TouchTargetViolation.boundsDp and isEditable via view is EditText || hasEditableClassAncestor(view.javaClass) without invoking unstubbed View methods that throw on strict MockK View mocks
  - ./gradlew :flow-debugger:testAndroidHostTest :flow-debugger:desktopTest --no-daemon pass and atlas audit reports 0 BOOST-003 or complexity violations

tests:
  required:
    - LayoutAuditorTest
  commands:
    - run-summary ./gradlew :flow-debugger:testAndroidHostTest :flow-debugger:desktopTest --no-daemon
    - python3 -c "print('Verify atlas audit & compose audit after changes')"

execution:
  branch: feature/flow-debugger-kmp/track-2a/rich-compose-semantics
  pull_request: null
  commit: null
  agent: teamwork-orchestrator
---

# Plan: Track 2A — Rich Compose Semantics, Descendant Labels & Bounds Propagation

## 1. Context & Rationale
`LayoutAuditor` currently inspects Compose `SemanticsNode` properties via direct node lookups only, leaving container buttons whose visible `Text`/`ContentDescription` lives on child nodes with synthetic `"no-id"` labels, omitting `EditableText` / `InsertTextAtCursor` from interactive keys, and dropping `bounds_dp` and `is_editable` from `TouchTargetViolation` (`interactive_elements[]`). As a result, downstream UI consumers and the autonomous crawler cannot identify Compose text fields, cannot distinguish duplicate unnamed nodes cleanly, and rely on brittle fallback heuristics. Meanwhile, naive `HashSet<Int>` cycle tracking drops sibling nodes when `getId()` returns `0` or `null`.

## 2. Acceptance Criteria
- [x] `TouchTargetViolation` adds immutable defaulted properties `@SerialName("bounds_dp") val boundsDp: ComponentBounds? = null` and `@SerialName("is_editable") val isEditable: Boolean = false`, preserving existing positional/named callers and `100.0/100` Compose stability.
- [x] `LayoutAuditor` treats `SetText`, `EditableText`, `InsertTextAtCursor`, `OnImeAction`, and `IsEditable == true` as `isEditable = true`, and includes `EditableText` and `InsertTextAtCursor` in `INTERACTIVE_SEMANTICS_KEYS`.
- [x] `LayoutAuditor` preserves exact pre-order recursive DFS traversal order in `extractComposeNodes`, replacing bare `visitedIds: MutableSet<Int>` gating with `IdentityHashMap<Any, Boolean>` reference identity tracking paired with positive-ID gating (`rawId > 0`) so unkeyed `id == 0` siblings never collide.
- [x] `resolveDescendantLabel` scans child semantics nodes only when `TestTag`, `ContentDescription`, and `Text` on an interactive node are empty/null, stops descending at interactive child barriers or invisible/hidden nodes (`InvisibleToUser`, `HideFromAccessibility`), excludes `EditableText` so typed content never alters node IDs, and bounds traversal at `MAX_LABEL_DEPTH = 6`, `MAX_LABEL_NODES = 32`, `MAX_LABEL_CHARS = 128`.
- [x] Android `View` interactive recording populates `TouchTargetViolation.boundsDp` and `isEditable` using `view is EditText || hasEditableClassAncestor(view.javaClass)` without calling `onCheckIsTextEditor()` on strict `mockk<View>()` instances, while keeping `views[]` visual `ViewInspection.boundsDp` unchanged.

## 3. Scope
- **Allowed Files**:
  - `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/model/TouchTargetViolation.kt`
  - `flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/inspector/LayoutAuditor.kt`
  - `flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/LayoutAuditorTest.kt`
  - `flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/fixtures/AppCompatEditText.kt`
  - `flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/fixtures/CustomStoreField.kt`
  - `flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/fixtures/TextInputEditText.kt`
  - `plans/flow-debugger-kmp/track-2a-rich-compose-semantics.md`
- **Forbidden Files**:
  - `cli/**`, `flow-debugger/build.gradle.kts`, `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/controller/**`, `flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/receiver/**`

## 4. Architecture
- Pure model + Android inspector layer boundary (`:flow-debugger/model` + `:flow-debugger/inspector`). `BOOST-003` compliant: any helper types inside `LayoutAuditor.kt` are `private` or `internal` nested helpers; no new public top-level declarations added to `LayoutAuditor.kt`.
- **Failure Mode Boundaries**:
  - If reflection on `getReplacedChildren`/`getChildren` throws, returns `null`, or returns empty, `resolveDescendantLabel` gracefully returns `null` without throwing or mutating other nodes.
  - If Compose nodes form a cyclic object graph or lack distinct `id`s (`id == 0`), `IdentityHashMap<Any, Boolean>` prevents infinite recursion within depth/node boundaries (`MAX_LABEL_DEPTH = 6`, `MAX_LABEL_NODES = 32`).
  - If `touchBounds` spans `<= 0` width or height on an offscreen/degenerate Compose node, `TouchTargetViolation.boundsDp` falls back to visual bounds or clamps safely without division errors.
  - Strict unrelaxed `mockk<View>()` test doubles throw `MockKException` if unstubbed methods like `onCheckIsTextEditor()` are called; checking `view is EditText || hasEditableClassAncestor(view.javaClass)` prevents any error in unit tests.

## 5. Implementation
1. Update `TouchTargetViolation.kt` with `boundsDp: ComponentBounds? = null` (`@SerialName("bounds_dp")`) and `isEditable: Boolean = false` (`@SerialName("is_editable")`).
2. Update `LayoutAuditor.kt` (`<= 4` parameters per function per Atlas complexity rules; avoid `.apply { ... }`):
   - Extend `INTERACTIVE_SEMANTICS_KEYS` + add `EDITABLE_SEMANTICS_KEYS` and `val isEditable: Boolean` on `ComposeNodeSnapshot`.
   - Switch `extractComposeNodes` cycle detection to `IdentityHashMap<Any, Boolean>` + `rawId > 0`, keeping pre-order recursive DFS intact.
   - Implement `resolveDescendantLabel(node)` with interactive/hidden child barrier checks and bounded DFS excluding `EditableText`.
   - Implement `hasEditableClassAncestor(clazz)` for Android `View`s and populate `boundsDp` + `isEditable` inside `recordInteractiveElement` for both Views and Compose nodes.
3. Expand `LayoutAuditorTest.kt` to cover Compose `isEditable`, descendant label extraction, interactive barrier isolation, `EditableText` ID stability, `id == 0` sibling preservation, and `EditText`/`bounds_dp` propagation while keeping all existing strict MockK tests green.

## 6. Testing Strategy
- Run `run-summary ./gradlew :flow-debugger:testAndroidHostTest :flow-debugger:desktopTest --no-daemon`.
- Run `atlas sync` and `atlas_audit` on `:flow-debugger` (`verify_architecture`, `audit_complexity`, `audit_compose`).

## 7. Execution State Log
| Timestamp | State | Actor | Notes |
| :--- | :--- | :--- | :--- |
| 2026-11-14T21:57:00Z | planned | teamwork-orchestrator | Validated 100/100 via plan_validator |
| 2026-11-14T22:19:30Z | review_pending | teamwork-orchestrator | Executed by Worker-Track2A, reviewed APPROVED (115/115 Android + 27/27 desktop tests, 100.0/100 Compose stability, review-engine 100/100) |
