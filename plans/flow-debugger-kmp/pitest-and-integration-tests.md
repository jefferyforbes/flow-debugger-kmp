---
contract:
  id: flow-debugger-kmp-pitest-integration-tests
  version: 1
  project: flow-debugger-kmp
  task: pitest-and-integration-tests
  objective: Add automated Pitest mutation testing for the core multiplatform library and author end-to-end integration tests for FlowDebugger runtime and the autonomous UI crawler.

status: ready_for_review

size:
  complexity: medium
  expected_files: 7
  expected_modules: 2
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

parallelizable: false

scope:
  files:
    - gradle/libs.versions.toml
    - flow-debugger/build.gradle.kts
    - build.gradle.kts
    - flow-debugger/src/androidHostTest/kotlin/com/jefferyforbes/flowdebugger/FlowDebuggerIntegrationTest.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerIntegrationTest.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/compare/FakeAdbRunner.kt
    - plans/flow-debugger-kmp/pitest-and-integration-tests.md
  modules:
    - :flow-debugger
    - :cli
  architecture:
    - Mutation Testing Engine (Pitest)
    - FlowDebugger Runtime & LayoutAuditor Integration
    - Autonomous Crawler & 3-Way Combinatorial Integration

acceptance_criteria:
  - Pitest task is registered and executes mutation coverage reports via ./gradlew pitest
  - FlowDebuggerIntegrationTest verifies real interactions between broadcast receiver, state machine controller, dynamic hot-reload, and layout auditor
  - AutonomousCrawlerIntegrationTest verifies multi-screen navigation, input mutation fuzzing, and touch target assertion gating
  - All tests pass cleanly across ./gradlew check
  - atlas audit --project flow-debugger-kmp confirms zero single-declaration or architecture violations

tests:
  required:
    - FlowDebuggerIntegrationTest
    - AutonomousCrawlerIntegrationTest
  commands:
    - ./gradlew pitest
    - ./gradlew check
    - atlas audit --project flow-debugger-kmp

execution:
  branch: feature/pitest-and-integration-tests
  pull_request: null
  commit: null
  agent: Antigravity
---

# Plan: Pitest Mutation Testing & Integration Test Suite

## 1. Context & Motivation
To guarantee the highest standard of test reliability, resilience, and multi-component coverage:
1. **Pitest Mutation Testing**: Automated mutation engine evaluating test effectiveness by introducing synthetic bytecode mutations (condition inversions, boundary replacements, return values) into `com.jefferyforbes.flowdebugger.*` classes and measuring mutant kill rates.
2. **Runtime Integration Tests**: Comprehensive integration testing validating multi-component lifecycles across broadcast dispatching, dynamic hot-reloading, layout auditing, and the autonomous UI crawler with 3-way combinatorial parameter coverage.

---

## 2. Implementation Deliverables

### Deliverable 1: Pitest Gradle Integration
- Add `pitest = "1.17.4"` and `org.pitest:pitest-command-line` to `gradle/libs.versions.toml`.
- Configure `pitest` configuration and `tasks.register<JavaExec>("pitest")` in `flow-debugger/build.gradle.kts` dynamically resolving the Android host test classpath and target classes.
- Expose `./gradlew pitest` at root level.

### Deliverable 2: FlowDebugger Runtime Integration Tests
- Author `FlowDebuggerIntegrationTest.kt`:
  - E2E dispatch of `ACTION play` with step listener.
  - Dynamic disk file hot-reloading via `HOT_RELOAD`.
  - Live overlay bounds toggling (`LAYOUT_BOUNDS_ON`, `TOUCH_BOUNDS_ON`).
  - Real `LayoutAuditor` audit execution populating `FlowDebuggerController.lastAuditReport`.

### Deliverable 3: Autonomous Crawler Integration Tests
- Author `AutonomousCrawlerIntegrationTest.kt`:
  - Multi-screen state machine simulation (Home -> Form with input field -> Cart with $<48\text{dp}$ touch target violation).
  - Dynamic input mutation injection via `InputMutationGenerator`.
  - State graph extraction and Mermaid diagram formatting.
  - 3-way combinatorial parameter matrix exploration verifying full covering array execution.

---

## 3. Verification Checklist
- [ ] `./gradlew :flow-debugger:pitest` generates HTML/XML/CSV mutation reports in `build/reports/pitest/`.
- [ ] `./gradlew check` passes 100% across all subprojects.
- [ ] `atlas audit --project flow-debugger-kmp` verifies 0 violations.
