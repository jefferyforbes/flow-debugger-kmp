---
contract:
  id: flow-debugger-kmp-crawler-scroll-execution
  version: 1
  project: flow-debugger-kmp
  task: crawler-scroll-execution
  objective: Implement autonomous crawler scroll and swipe execution for Compose nodes containing ScrollBy semantics, bounded per state hash to prevent infinite loops, re-evaluating screen hierarchy and accessibility touch targets post-scroll.

status: approved

size:
  complexity: medium
  expected_files: 6
  expected_loc: 250
  expected_modules: 2
  expected_tests: 6

predictability:
  confidence: high
  unknowns: []

risk:
  architectural: low
  regression: low
  external_dependencies: low

dependencies:
  prerequisites:
    - flow-debugger-kmp-touch-bounds-overlay-cli-fixes
  blockers: []

parallelizable: false

scope:
  files:
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlElement.kt
    - flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/model/TouchTargetViolation.kt
    - flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/inspector/LayoutAuditor.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngine.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngineTest.kt
    - plans/flow-debugger-kmp/crawler-scroll-execution.md
  modules:
    - :cli
    - :flow-debugger
  architecture:
    - Autonomous UI Crawler & State Space Exploration (:cli/crawl)
    - Compose Semantics & Accessibility Auditor (:flow-debugger/inspector)
    - Touch Target Violation Data Model (:flow-debugger/model)

acceptance_criteria:
  - AutonomousCrawlerEngine dispatches scroll/swipe gestures when encountering ScrollBy semantics nodes.
  - Scroll execution is bounded per state hash (does not loop indefinitely on scrollable containers).
  - Below-the-fold UI elements revealed via scrolling are added to the crawler state graph and audited for touch target violations.
  - Existing crawler navigation and tap tests pass; new unit tests verify scroll action generation and bounds limit.
  - ./gradlew test and ./gradlew macosArm64Test pass with zero failures.

tests:
  required:
    - AutonomousCrawlerEngineTest
  commands:
    - run-summary ./gradlew test
    - run-summary ./gradlew macosArm64Test
    - run-summary ./gradlew check

execution:
  branch: feature/flow-debugger-kmp/pr-2-crawler-scroll-execution
  pull_request: 57
  commit: 8fd0259
  agent: teamwork_worker
---

# Plan: PR 2 — Autonomous Crawler Scroll and Swipe Execution

## 1. Context & Rationale
`AutonomousCrawlerEngine` conducts autonomous DFS state exploration and accessibility auditing across Android Jetpack Compose hierarchies.
Currently, it only executes `ACTION_TAP` (via `input tap`) and `ACTION_INPUT` (via `input text` for editable nodes).
When encountering scrollable containers (`LazyColumn`, `LazyRow`, `Modifier.verticalScroll()`) which expose the `ScrollBy` semantics action:
1. `CrawlElement` and `TouchTargetViolation` lack an `actions` property to reflect interactive semantics actions like `"ScrollBy"`.
2. `LayoutAuditor` recognizes `"ScrollBy"` as an interactive semantics key in `NON_EDITABLE_INTERACTIVE_SEMANTICS_KEYS`, but does not serialize the semantics actions into `TouchTargetViolation`.
3. `AutonomousCrawlerEngine` does not parse `actions` array from the audit JSON, nor does it recognize scrollable nodes or dispatch swipe gestures.
4. Without gesture execution for scrollable nodes, below-the-fold elements remain undiscovered and inaccessible to the crawler.
5. If scrolling is executed without per-state bounds, infinite lists or repeating scroll containers would cause the crawler to loop indefinitely.

## 2. Acceptance Criteria
- [x] `AutonomousCrawlerEngine` dispatches scroll/swipe gestures when encountering `ScrollBy` semantics nodes.
- [x] Scroll execution is bounded per state hash (does not loop indefinitely on scrollable containers).
- [x] Below-the-fold UI elements revealed via scrolling are added to the crawler state graph and audited for touch target violations.
- [x] Existing crawler navigation and tap tests pass; new unit tests verify scroll action generation and bounds limit.
- [x] `./gradlew test` and `./gradlew macosArm64Test` pass with zero failures.

## 3. Scope
- **Allowed Files**:
  - `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlElement.kt`
  - `flow-debugger/src/commonMain/kotlin/com/jefferyforbes/flowdebugger/model/TouchTargetViolation.kt`
  - `flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/inspector/LayoutAuditor.kt`
  - `cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngine.kt`
  - `cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngineTest.kt`
  - `plans/flow-debugger-kmp/crawler-scroll-execution.md`

## 4. Implementation Steps
1. **TouchTargetViolation.kt**:
   - Add `@SerialName("actions") val actions: List<String> = emptyList()` to `TouchTargetViolation` data class with default empty list.
2. **CrawlElement.kt**:
   - Add `@SerialName("actions") val actions: List<String> = emptyList()` to `CrawlElement` data class.
   - Add helper property `val hasScrollBy: Boolean get() = actions.contains("ScrollBy")`.
3. **LayoutAuditor.kt**:
   - In `buildComposeNodeSnapshot` and `recordSingleComposeNode`, extract matching semantics keys from `semanticsProps.keys.filter { it in INTERACTIVE_SEMANTICS_KEYS }` (or matching non-editable interactive semantics) and populate `actions` on `TouchTargetViolation`.
4. **AutonomousCrawlerEngine.kt**:
   - In `parseElementFromJson`, parse `actions` array from JSON object if present.
   - Define constants `ACTION_SCROLL = "scroll"` and `ACTION_SCROLL_FAILED = "scroll_failed"`.
   - In `CrawlSessionState`, add `val scrollAttemptsPerState: MutableMap<String, Int> = mutableMapOf()` and `val scrollNoOpStates: MutableSet<String> = mutableSetOf()`.
   - In `selectStepAction`:
     - Prioritize non-scroll actionable elements before scroll elements so visible content is interacted with first.
     - Allow scroll candidate only when `(session.scrollAttemptsPerState[session.currentStateHash] ?: 0) < MAX_SCROLLS_PER_STATE` and state is not in `scrollNoOpStates`.
   - In `executeElementAction`:
     - If `element.hasScrollBy`, calculate container center and bounded swipe coordinates within the element bounds (e.g., swipe from 80% height to 20% height over 300ms) and dispatch `listOf("shell", "input", "swipe", cx, startY, cx, endY, "300")`.
     - Record `PendingAction` with `ACTION_SCROLL` / `ACTION_SCROLL_FAILED`.
     - Increment `scrollAttemptsPerState[session.currentStateHash]`.
   - In `resolvePendingTransition` / `resolveForwardOutcome`:
     - Detect no-op scroll when `currentHash == pending.fromHash` and mark state to prevent further useless scrolls.
   - Snapshot capture automatically runs at each exploration loop step, pulling the updated layout and discovering below-the-fold nodes.
5. **AutonomousCrawlerEngineTest.kt**:
   - Add unit tests verifying:
     - `ScrollBy` action parsing in `CrawlElement`.
     - Scroll gesture command generation with proper swipe coordinates.
     - Scroll attempt bounding (`MAX_SCROLLS_PER_STATE`).
     - Below-the-fold interactive element discovery and auditing post-scroll.
