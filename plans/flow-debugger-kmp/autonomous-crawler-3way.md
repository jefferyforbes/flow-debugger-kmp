---
contract:
  id: flow-debugger-kmp-autonomous-crawler
  version: 1
  project: flow-debugger-kmp
  task: autonomous-crawler-3way
  objective: Implement an autonomous UI semantics crawler with 3-way combinatorial interaction testing (IPOG) and dynamic state graph extraction in the Kotlin/Native CLI.

status: completed

size:
  complexity: medium
  expected_files: 8
  expected_modules: 1
  expected_tests: 40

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
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/ParameterDefinition.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CombinatorialCoverageEngine.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlElement.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlStateNode.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlTransition.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlStateGraph.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/InputPartition.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/InputMutationGenerator.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlCommandConfig.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlResult.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngine.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CrawlCommand.kt
    - cli/src/nativeMain/kotlin/com/jefferyforbes/flowdebugger/cli/Main.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/CombinatorialCoverageEngineTest.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/StateGraphTest.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/InputMutationGeneratorTest.kt
    - cli/src/nativeTest/kotlin/com/jefferyforbes/flowdebugger/cli/crawl/AutonomousCrawlerEngineTest.kt
    - plans/flow-debugger-kmp/autonomous-crawler-3way.md
  modules:
    - :cli
  architecture:
    - Combinatorial IPOG 3-Way Engine
    - State Graph & Fingerprint Engine
    - Input Mutation Fuzzer
    - Autonomous Semantics Crawler
    - CLI Command Interface

acceptance_criteria:
  - CombinatorialCoverageEngine generates 100% 3-way (t=3) parameter coverage for arbitrary parameter matrices with 0 uncovered triples
  - StateGraph correctly records states, transitions, prevents cycles, and serializes to JSON and Mermaid diagram format
  - InputMutationGenerator generates equivalence boundary values (empty, boundary max, RTL, emoji)
  - AutonomousCrawlerEngine explores UI semantics, executes tap/text actions, backtracks upon exhaustion, and asserts 48dp touch targets at every visited state
  - Native CLI exposes ./tools/flow_debugger crawl [options] with sub-15ms startup and automated exit-code gating
  - All new and existing unit tests pass cleanly via ./gradlew :cli:hostTest
  - atlas audit --project flow-debugger-kmp confirms zero single-declaration or cognitive complexity violations

tests:
  required:
    - CombinatorialCoverageEngineTest
    - StateGraphTest
    - InputMutationGeneratorTest
    - AutonomousCrawlerEngineTest
    - CliTest
  commands:
    - ./gradlew :cli:hostTest
    - atlas audit --project flow-debugger-kmp
    - ./gradlew check

execution:
  branch: feature/crawler/pr-3-crawler-engine-cli
  pull_request: null
  commit: 47da944
  agent: Antigravity
---

# Plan: Autonomous UI Semantics Crawler with 3-Way Combinatorial Testing

## 1. Context & Motivation
Following the architectural decisions:
1. **Autonomous UI Crawler**: Dynamically explores running apps by reflecting over Compose and View semantics hierarchies via Flow Debugger's `LayoutAuditor`.
2. **3-Way Interaction Coverage ($t=3$)**: Implements the NIST-backed In-Parameter-Order-General (IPOG) covering array algorithm to mathematically guarantee that every 3-way interaction between parameters (feature flags, device configurations, input partitions) is tested, covering $\ge 95\%$ of real-world bugs in a minimal test budget.
3. **Kotlin/Native Host CLI**: Hosted natively in `:cli` (`tools/flow_debugger`), driving ADB commands with sub-15ms startup and zero runtime overhead in production.

---

## 2. Stacked PR Sequence

| PR # & Branch | Target Scope | Dependencies & Base | Verification Gates |
| :--- | :--- | :--- | :--- |
| **PR 1**: `feature/crawler/pr-1-ipog-combinatorial-engine`<br>3-Way IPOG Covering Array Engine | `CombinatorialCoverageEngine.kt`<br>`CombinatorialCoverageEngineTest.kt` | Base: `main`<br>Deps: None | `./gradlew :cli:hostTest`<br>Triple coverage assertion = 100% |
| **PR 2**: `feature/crawler/pr-2-state-graph-input-mutation`<br>State Graph & Input Mutation Models | `StateGraph.kt`<br>`InputMutationGenerator.kt`<br>`StateGraphTest.kt`<br>`InputMutationGeneratorTest.kt` | Base: `pr-1`<br>Deps: PR 1 | `./gradlew :cli:hostTest`<br>Cycle detection & partition tests |
| **PR 3**: `feature/crawler/pr-3-crawler-engine-cli`<br>Autonomous Crawler Engine & CLI Integration | `AutonomousCrawlerEngine.kt`<br>`CrawlCommand.kt`<br>`Main.kt`<br>`CliTest.kt` | Base: `pr-2`<br>Deps: PR 2 | `./gradlew :cli:hostTest`<br>`./gradlew :cli:assemble`<br>`atlas audit --project flow-debugger-kmp` |

---

## 3. Mathematical & Algorithmic Specifications

### 3.1 3-Way IPOG Covering Array Algorithm
For parameters $P = \{P_1, P_2, \dots, P_k\}$ where each parameter $P_i$ has domain $D(P_i)$:
1. **Initialize Base Test Suite ($t=3$)**: Compute Cartesian product of the first 3 parameters:
   $$T_3 = D(P_1) \times D(P_2) \times D(P_3)$$
2. **Horizontal Extension**: For each parameter $P_i$ ($i = 4, \dots, k$):
   - Enumerate all uncurried triples $U$ involving $P_i$ and any 2 parameters from $\{P_1, \dots, P_{i-1}\}$.
   - For each test case $t \in T$: select $v \in D(P_i)$ maximizing newly covered triples in $U$.
   - Remove covered triples from $U$.
3. **Vertical Extension**: If $U$ is not empty:
   - For each remaining triple $u \in U$: generate a new test row in $T$ satisfying $u$, filling remaining parameters with greedy or wildcard assignments.
4. **Invariant**:
   $$\forall (i, j, m) \in \binom{k}{3}, \forall (v_i, v_j, v_m) \in D(P_i) \times D(P_j) \times D(P_m): \exists t \in T \text{ s.t. } t[i]=v_i \land t[j]=v_j \land t[m]=v_m$$

### 3.2 State Fingerprint & Cycle Prevention
To uniquely identify states without relying on transient view addresses:
$$\text{StateHash} = \text{SHA256}(\text{ActivityName} \parallel \text{Sorted}(\text{NodeSignatures}) \parallel \text{ScreenDimensions})$$
where $\text{NodeSignature} = \text{id} \mathbin{\Vert} \text{class} \mathbin{\Vert} \text{boundsDp}$.

When navigating, if $\text{StateHash} \in \text{VisitedStates}$, the crawler records an edge to the existing node rather than branching infinitely, and issues a back-navigation to retreat.

---

## 4. Implementation Steps

### Phase 1: Combinatorial Coverage Engine (PR 1)
- Author `CombinatorialCoverageEngine.kt`:
  - `ParameterDefinition(name: String, values: List<String>)`
  - `generateCoveringArray(parameters: List<ParameterDefinition>, strength: Int = 3): List<Map<String, String>>`
  - Fast combinatorial triple indexing and greedy assignment.
- Author unit tests verifying 100% triple coverage across varying parameter counts ($k = 3, 4, 5, 6$).

### Phase 2: State Graph & Input Mutation (PR 2)
- Author `StateGraph.kt`:
  - `CrawlStateNode(id: String, hash: String, activity: String, interactiveElements: List<CrawlElement>, violationsCount: Int)`
  - `CrawlTransition(fromHash: String, toHash: String, action: String, targetId: String)`
  - `CrawlStateGraph(nodes: Map<String, CrawlStateNode>, transitions: List<CrawlTransition>)`
  - Export to JSON and Mermaid diagram (`stateDiagram-v2`).
- Author `InputMutationGenerator.kt`:
  - Equivalence partitions: `EMPTY`, `STANDARD`, `MAX_BOUNDARY`, `RTL_ARABIC`, `EMOJI_UNICODE`.
- Author comprehensive unit tests.

### Phase 3: Autonomous Crawler Engine & CLI (PR 3)
- Author `AutonomousCrawlerEngine.kt`:
  - Dispatches `triggerAudit` and reads layout JSON from device.
  - Computes fingerprint and tracks visited state nodes.
  - Chooses next unvisited interactive element, calculates center tap coordinates, and issues `adb shell input tap x y`.
  - Dispatches `KEYCODE_BACK` when elements on the active state are exhausted.
  - Runs continuous invariant assertions (touch target $\ge 48\text{dp}$, uncaught crashes).
- Author `CrawlCommand.kt` & update `Main.kt`:
  - Adds `./tools/flow_debugger crawl [options]`.
  - Flags: `--max-depth <n>`, `--max-states <n>`, `--t-way <2|3>`, `--matrix <path>`, `--assert-touch`, `-o, --output <path>`.
- Wire into CLI help, options parser, and test suite.

---

## 5. Verification Checklist
- [x] `./gradlew :cli:hostTest` passes 100% of native CLI tests including IPOG, StateGraph, and InputMutation.
- [x] `CombinatorialCoverageEngineTest` asserts 0 uncovered triples across all $\binom{k}{3}$ parameter tuples.
- [x] CLI compiles to native executable via `./gradlew :cli:assemble`.
- [x] `atlas audit --project flow-debugger-kmp` verifies Clean Architecture & Single Declaration invariants.
- [x] Full multiplatform test suite `./gradlew check` passes 100% across all 58 actionable tasks.

---

## 6. Execution State Log
| Timestamp | State | Actor | Notes |
| :--- | :--- | :--- | :--- |
| 2026-11-10T08:19:30Z | planned | Antigravity | Formulated autonomous crawler & 3-way combinatorial plan. |
| 2026-11-10T08:20:56Z | committed | Antigravity | PR 1 (6685cdd): Implemented 3-way IPOG combinatorial coverage engine. |
| 2026-11-10T08:22:04Z | committed | Antigravity | PR 2 (2cb7ff2): Implemented state graph models and input mutation fuzzer. |
| 2026-11-10T08:24:53Z | committed | Antigravity | PR 3 (47da944): Implemented autonomous crawler engine and CLI command. |
| 2026-11-10T08:25:00Z | verified | Antigravity | Verified with `atlas audit` (0 errors) and `./gradlew check` (100% pass). |
| 2026-11-10T10:15:00Z | audited | Antigravity | Audited crawler engine & CLI: resolved pending transition hashes, eliminated stale layout audit race condition, escaped ADB text input spaces, eliminated stdlib apply shadowing, refactored 5 cognitive complexity hotspots. |
