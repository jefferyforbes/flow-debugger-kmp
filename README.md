# Flow Debugger (KMP)

[![Kotlin](https://img.shields.io/badge/Kotlin-2.3.21-blue.svg?logo=kotlin)](https://kotlinlang.org)
[![Compose Multiplatform](https://img.shields.io/badge/Compose_Multiplatform-1.10.3-4285F4.svg?logo=jetpackcompose)](https://www.jetbrains.com/lp/compose-multiplatform/)
[![Platform](https://img.shields.io/badge/Platform-Android%20%7C%20iOS%20%7C%20Desktop%20%7C%20Native%20CLI-green.svg)](https://kotlinlang.org/docs/multiplatform.html)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

A developer and autonomous agent debugging suite built with **Kotlin Multiplatform (KMP)** and **Compose Multiplatform**. Provides live journey playback, dynamic flow hot-reloading, $48\times 48\text{dp}$ touch target accessibility auditing, and visual layout geometry overlays (cyan bounds, blue padding, orange sibling spacing with exact dp badges).

---

## 🎬 Visual Showcase & Demo

> 🎥 **Interactive Tour**: Live journey playback, dynamic ADB hot-reloading, on-device $48\times 48\text{dp}$ touch target & spacing inspection, and sub-15ms headless CLI assertions.

<p align="center">
  <a href="#-headless-agent-automation--native-cli">
    <img src="docs/media/demo_showcase.svg" alt="Flow Debugger Architecture & Feature Walkthrough Demo" width="850" style="max-width: 100%; border-radius: 8px; box-shadow: 0 4px 16px rgba(0,0,0,0.18);" />
  </a>
</p>

| 🎮 In-App 3-Tab Compose Drawer | 📐 Real-Time Layout & 48dp Overlays | 🤖 Sub-15ms Kotlin/Native CLI |
|:---:|:---:|:---:|
| Slide-out Player, Presets catalog, and live Inspector summary | Cyan bounds (`#00BCD4`), blue padding, orange sibling spacing, and green/red touch badges | Zero-dependency ADB runner with `--assert-touch` exit-code gates for CI |

---

## 💡 Why Flow Debugger?

Modern mobile teams and autonomous AI agents face two pervasive workflow bottlenecks: **The 5-Minute Rebuild Tax** and **Late-Breaking Accessibility Regressions**. Flow Debugger unifies interactive developer ergonomics with deterministic agentic CI pipelines:

| Persona | Friction Eliminated | Flow Debugger Capability |
|---|---|---|
| 📱 **For Mobile Engineers & QA** | • Recompiling the app (3–5 min) just to test a screen 5 steps deep into an onboarding or checkout flow.<br>• Uncaught $<48\times 48\text{dp}$ touch target defects surfaced late during QA or Google Play accessibility pre-launch audits.<br>• Invasive debug code cluttering production architectures or leaking Activity lifecycles. | **Instant Hot-Reload Replay**<br>Push updated journeys directly via `adb push` in $<1\text{s}$ without rebuilding.<br><br>**Live In-App Geometry Overlays**<br>Instant visual audit of cyan bounds, padding insets, and green/red touch badges with exact dp chips.<br><br>**Zero Production Footprint**<br>Isolated `debugImplementation`, Android 15 edge-to-edge support, and smooth Predictive Back dismiss. |
| 🤖 **For Autonomous AI Agents & CI** | • Brittle UI automation scripts relying on flaky coordinate taps and arbitrary sleeps.<br>• Inability to inspect Compose semantics trees headlessly during autonomous coding loops.<br>• Heavy JVM cold starts slowing down agent execution loops. | **Deterministic Broadcast Protocol**<br>Atomic ADB state actions (`play`, `pause`, `stop`, `preset`, `audit`) with structured settlement.<br><br>**Sub-15ms Native Host CLI**<br>Standalone AOT-compiled binary with `--assert-touch` CI exit-code gating.<br><br>**Structured JSON Audit Reports**<br>Machine-readable geometry and violation deficit breakdown for regression assertions. |

---

## 🌟 Key Features

### 1. 🕹️ Universal Journey Runner & Dynamic Hot-Reload
* **Interactive State Machine**: Full playback lifecycle management (`IDLE`, `PLAYING`, `PAUSED`, `COMPLETED`) with configurable countdown intervals, real-time timer updates, and dedicated stop/rewind.
* **Dynamic ADB Hot-Reloading**: Ingest journeys from bundled `assets/flows.json` or hot-reload on-the-fly via `/data/local/tmp/flows.json` without recompiling or reinstalling (with path traversal security checks and debounced disk reads).
* **Multi-Target Dispatch Engine**: Seamlessly navigates to arbitrary Activity class names (with Intent extras), Jetpack Compose / Navigation routes, deep link URIs, or custom system broadcasts.

### 2. 📐 Real-Time Layout & 48dp Accessibility Auditing
* **Compose Semantics Reflection Engine**: Directly traverses both traditional Android View hierarchies and modern Jetpack Compose `SemanticsOwner` / `SemanticsNode` trees via reflection, capturing exact Compose bounding boxes, touch target coordinates, accessibility labels, and clickable nodes without code changes.
* **48dp Touch Target Gate**: Programmatically enforces Google Material ($48\times 48\text{dp}$) and Apple HIG ($44\text{pt}$) minimum hit targets, featuring subpixel density rounding on fractional displays (e.g. 2.625 on Google Pixel) to eliminate false positives.
* **Multi-Layer Geometry Overlays**:
  * 🟦 **Cyan Bounding Boxes (`#00BCD4`)**: Outer component boundaries.
  * 🔷 **Blue Padding Insets (`#222196F3`)**: Internal element padding.
  * 🟧 **Orange Sibling Spacing Lines (`#FF9800`)**: Dashed measurement guides with live dp distance chips.
  * 🏷️ **Interactive Dimension Badges**: Live `$W \times H\text{ dp}$` labels and deficit counters on touch targets.

### 3. 📱 Production-Grade In-App Compose Drawer
* **3-Tab Slide-Out UI**:
  * 🎮 **Player Tab**: Flow title/description, countdown timer, stepper controls (`Prev`, `Play / Pause`, `Stop`, `Next`), active step index indicator, and delay slider (1s–10s+).
  * 📑 **Presets Tab**: Journey flow catalog selector, search filtering, quick loading with auto-play or manual inspection, and instant hot-reloaded flow manifests.
  * 🔍 **Inspector Tab**: Real-time layout audit summary card (Activity name, display density, dp resolution, total views inspected, interactive element count, touch target violation count), violation deficit breakdown chips, and quick toggles for visual overlays.
* **Android 15 Edge-to-Edge & System Insets**: Built with Compose `WindowInsets.statusBars` and `WindowInsets.navigationBars` padding so the drawer and floating pull-tab seamlessly adapt to camera cutouts, display notches, and gesture navigation bars.
* **Predictive Back Navigation (Android 13+ to 15)**: Integrated with Android's `OnBackInvokedDispatcher` to smoothly dismiss the drawer on back swipe or `Esc` without popping host Activities.
* **StrictMode Disk I/O Offloading**: Flow manifests and hot-reload file operations run strictly on `Dispatchers.IO`, eliminating main-thread StrictMode disk read violations.
* **Zero-Mouse Developer Shortcuts**: Slide-out Compose drawer dismissable with `Back` / gesture and toggleable via `Cmd+M` / `Ctrl+M` (`KEYCODE_MENU`), `F12`, or `F2`.

### 4. 🤖 Autonomous Agent & Headless Native CLI
* **Standalone Native Host CLI (`tools/flow_debugger`)**: High-performance Kotlin/Native binary compiled ahead-of-time for POSIX hosts — macOS (ARM64/x64) and Linux (ARM64/x64) — providing sub-15ms startup and zero-dependency execution.
* **Headless CI Assertion Gate**: Run `./tools/flow_debugger audit --assert-touch` in CI pipelines to automatically fail builds with exit code 1 if $<48\times 48\text{dp}$ touch target violations exist on the active screen.
* **Automated Screen Capture**: `./tools/flow_debugger capture -o screen.png` automatically turns on overlays, captures an annotated screenshot, and cleanly reverts the overlay state.
* **Companion Agent Skill**: Pre-integrated with the Antigravity Agent Skill `flow-debugger` for autonomous agent visual regression testing, $48\times 48\text{dp}$ touch target gating, and mobile UI journey playback.

---

## 🏗️ Architecture & Platform Support

```
flow-debugger-kmp/
├── flow-debugger/                 # Core Multiplatform Library Module
│   ├── src/commonMain/            # Flow Models, Playback State Machine, Compose Multiplatform 3-Tab Drawer
│   ├── src/commonTest/            # Cross-platform controller, state, and serialization unit tests
│   ├── src/androidMain/           # DecorView Auditor, Compose Semantics, Overlays, Shortcuts, ADB Receiver, Predictive Back
│   ├── src/androidHostTest/       # Robolectric-free fast JVM host tests (MockK & AssertJ)
│   ├── src/iosMain/               # IosFlowDebugger, UIKit 44pt HIG IosLayoutAuditor, NSURL/NSNotificationCenter IosPlatformDispatcher
│   ├── src/iosTest/               # iOS Simulator UIKit layout auditor & dispatcher unit tests
│   ├── src/desktopMain/           # DesktopFlowDebugger, Swing/AWT 24dp DesktopLayoutAuditor, FlowDebuggerDesktopOverlay
│   └── src/desktopTest/           # Desktop Compose UI, layout auditor, and dispatcher tests
├── cli/                           # Kotlin Multiplatform & Native CLI Module
│   ├── src/commonMain/            # Shared CLI parser, SafeJson, ADB bridge, capture, compare, FFmpeg helpers, and crawler engine
│   ├── src/commonTest/            # Shared CLI unit tests (executed on both JVM & Native)
│   ├── src/jvmMain/               # JVM CliRuntime implementation (Kover & Pitest target)
│   ├── src/jvmTest/               # JVM-specific output & CLI tests
│   ├── src/nativeInterop/cinterop/# POSIX fd_proc_spawn process launcher interop
│   ├── src/nativeMain/            # Kotlin/Native entry point and POSIX runtime / process launcher
│   └── src/nativeTest/            # Native CLI unit tests
└── tools/                           # Local macOS ARM64 host binaries (built via ./gradlew :cli:assemble)
    ├── flow_debugger              # Standalone native CLI binary
    └── audit_layout -> flow_debugger
```

| Capability | Android (`androidMain`) | iOS (`iosMain`) | Desktop (`desktopMain`) |
|---|---|---|---|
| **Status** | **Production (GA)** | **Phase 2 (GA)** | **Phase 2 (GA)** |
| **Core State & Playback** | ✅ Shared (`commonMain`) | ✅ Shared (`commonMain`) | ✅ Shared (`commonMain`) |
| **Drawer UI (Compose)** | ✅ Shared (`commonMain`) | ✅ Shared (`commonMain`) | ✅ Shared (`commonMain`) |
| **Screen Navigation** | ✅ Activity Intent, Routes, DeepLinks | ✅ `NSURL` DeepLinks, `NSNotificationCenter`, Step Handler | ✅ Browser `URI` DeepLinks, Broadcast/Step Handlers |
| **Touch Target Standard** | ✅ Google Material $\ge 48\times 48\text{dp}$ | ✅ Apple HIG $\ge 44\times 44\text{pt}$ (`IosLayoutAuditor`) | ✅ Mouse pointer $\ge 24\text{dp}$ (`DesktopLayoutAuditor`) |
| **Layout Bounding Overlays** | ✅ Live Custom View & Compose Overlays | ⏳ Transparent UIWindow Overlay *(audit JSON ready)* | ✅ Compose Canvas Overlay (`FlowDebuggerDesktopOverlay`) |
| **Automation Interface** | ✅ ADB Broadcasts (`am broadcast`) | ✅ `flowdebugger://` URL Scheme (`xcrun simctl openurl`) | ✅ Hotkeys (`F12`, `F2`, `Cmd+M`/`Ctrl+M`, `Esc`) |

---

## 🚀 Quick Start

### 1. Add Repository & Dependency (Gradle)

Artifacts are published to a **public, zero-auth Maven repository on GitHub Pages** (`com.jefferyforbes.flowdebugger:flow-debugger`) with no GitHub token required (also mirrored to GitHub Packages):

```kotlin
// settings.gradle.kts (Host App)
dependencyResolutionManagement {
    repositories {
        maven {
            url = uri("https://jefferyforbes.github.io/flow-debugger-kmp/maven")
            mavenContent {
                includeGroup("com.jefferyforbes.flowdebugger")
            }
        }
        google()
        mavenCentral()
    }
}
```

```kotlin
// build.gradle.kts (Host App)
dependencies {
    // Include in debug builds only
    debugImplementation("com.jefferyforbes.flowdebugger:flow-debugger:1.2.0")

    // Optional HTTP fault injection & telemetry adapters
    debugImplementation("com.jefferyforbes.flowdebugger:flow-debugger-okhttp:1.2.0")
    debugImplementation("com.jefferyforbes.flowdebugger:flow-debugger-ktor:1.2.0")
}
```

```kotlin
// Optional: Wire HTTP fault injection & telemetry into OkHttp or Ktor
val okHttpClient = OkHttpClient.Builder()
    .addInterceptor(FlowDebuggerOkHttpInterceptor())
    .build()

val ktorClient = HttpClient(FlowDebuggerKtorEngine(baseKtorEngine))
```

> **Note**: Consumer ProGuard/R8 rules (`consumer-rules.pro`) are automatically packaged with the library.

### 2. Initialize in Application Class (Android) or Register Step Listener (KMP)

```kotlin
// Android Application
class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            FlowDebugger.init(this)
        }
        // For non-debuggable internal UAT/staging builds (or debug builds with allowExternalBroadcastsInDebug = false):
        // - Receiver is dynamically registered as RECEIVER_NOT_EXPORTED unless allowExternalBroadcastsInRelease = true.
        // - Pass a non-blank broadcastAuthToken to require `--es auth_token <token>` on incoming broadcasts
        //   (required on API 1-33 for release builds or when allowExternalBroadcastsInDebug = false; API 34+ also verifies sentFromUid).
        // FlowDebugger.init(
        //     application = this,
        //     enableInRelease = true,
        //     allowExternalBroadcastsInRelease = true,
        //     broadcastAuthToken = BuildConfig.FLOW_DEBUGGER_TOKEN,
        //     allowExternalBroadcastsInDebug = true
        // )
    }
}

// Optional: Cross-platform Compose Navigation / Desktop / iOS step listener
FlowDebuggerController.setOnStepDispatchedListener { step ->
    if (step.type == StepType.ROUTE) {
        navController.navigate(step.target)
    }
}

// Desktop JVM setup + Compose Canvas overlay & shortcuts (F12 / F2 / Cmd+M / Ctrl+M / Esc)
DesktopFlowDebugger.init(manifestJson = flowsJson, rootComponent = swingRoot, minTouchTargetDp = 24)
// Inside Compose Desktop Window:
FlowDebuggerDesktopOverlay {
    MyDesktopAppContent()
}

// iOS setup + simctl URL automation (`xcrun simctl openurl booted "flowdebugger://play"`)
IosFlowDebugger.init(manifestJson = flowsJson, rootView = keyWindow, minTouchTargetDp = 44)
// In UIApplicationDelegate / SceneDelegate openURL:
IosFlowDebugger.handleIncomingUrl(url.absoluteString)
```

> **Security note**: `FlowDebuggerBroadcastReceiver` is registered dynamically at runtime (no static manifest `<receiver>`). External hot-reload manifests (`/data/local/tmp/flows.json`) must declare `"app_id"` matching the host application's package name.

### 3. (Optional) Provide Default `assets/flows.json`

Place a `flows.json` manifest in your app's `src/main/assets/` directory:

```json
{
  "version": 1,
  "app_id": "com.example.app",
  "flows": [
    {
      "id": "checkout_flow",
      "name": "Customer Checkout Flow",
      "description": "Standard retail self-checkout journey",
      "steps": [
        {
          "name": "Scan Loyalty Card",
          "type": "broadcast",
          "target": "com.example.app.ACTION_BARCODE",
          "extras": { "barcode": "978020137962" },
          "scenario_id": "vip_member",
          "state_toggles": { "mock_network": "true", "promo_active": "true" },
          "delay_sec": 2
        },
        {
          "name": "Basket Summary",
          "type": "activity",
          "target": "com.example.app.basket.BasketActivity",
          "delay_sec": 3
        },
        {
          "name": "Payment Route",
          "type": "route",
          "target": "checkout/payment"
        }
      ]
    }
  ]
}
```

Supported step types (`type`):
* `"activity"`: Starts target Activity class name with optional extras.
* `"route"`: Emits navigation route string via broadcast or registered step listener.
* `"deeplink"` / `"deep_link"`: Launches URI intent (`ACTION_VIEW`).
* `"broadcast"` / `"action"` / `"scenario"` / `"state_toggle"`: Sends custom broadcast Intent with optional `extras`, `scenario_id` (`scenarioId`), and `state_toggles` (`stateToggles`), which are also surfaced as interactive badges in the Player tab.

---

## ⚡ Dynamic Flow Hot-Reloading via ADB

Agents and engineers can push new flows or override existing ones **without recompiling or reinstalling the application**:

```bash
# Push updated flow definitions directly to device storage
adb push my_test_flows.json /data/local/tmp/flows.json

# Instantly trigger hot-reload in the active app
adb shell am broadcast -a com.jefferyforbes.flowdebugger.HOT_RELOAD -p <package>

# Or hot-reload an alternate file path inside /data/local/tmp
adb shell am broadcast -a com.jefferyforbes.flowdebugger.HOT_RELOAD --es file /data/local/tmp/edge_cases.json -p <package>
```

---

## 🤖 Headless Agent Automation & Native CLI

The repository builds a compiled Kotlin/Native CLI binary (`tools/flow_debugger` and symlink `tools/audit_layout` via `./gradlew :cli:assemble`) that interfaces with connected Android devices/emulators via ADB, iOS Simulators via `simctl`/DevServer, and Desktop JVM apps via loopback DevServer. It pairs natively with the Antigravity Agent Skill `flow-debugger` and exposes an MCP stdio server (`flow_debugger mcp`) for CI gating, autonomous UI crawling, and automated visual regression testing.

### Command Reference

| Command | Syntax | Description |
|---|---|---|
| **Audit Layout** | `audit [--json] [--format <text\|json\|sarif\|junit\|markdown>] [--baseline <path>] [-o, --output <path>] [--assert-touch] [--assert-defects] [--min-touch-target <dp>\|--target-dp <dp>] [-P, --platform <name>]` | Run full layout, defect, & touch target audit on the active screen (`android` 48dp, `ios` 44dp, `desktop`/`web` 24dp) |
| **Semantic Screen** | `screen [--min-touch-target <dp>\|--target-dp <dp>] [-P, --platform <name>]` | Fetch compact semantic screen tree with actionable selectors |
| **Act & Settle** | `act <step-json> [-t, --timeout-ms <ms>] [-q, --min-quiet-frames <n>] [--min-touch-target <dp>\|--target-dp <dp>] [-P, --platform <name>]` | Dispatch step, await frame settlement, and return screen diff |
| **Set Overlays** | `overlay <on\|off> [-t, --type <bounds\|touch\|all>] [--min-touch-target <dp>\|--target-dp <dp>] [-P, --platform <name>]` | Programmatically toggle visual bounding box and touch target overlays |
| **Capture Screen** | `capture [-o, --output <path>] [--keep-overlays] [--no-bounds] [--no-touch] [--no-overlays\|--clean] [--min-touch-target <dp>\|--target-dp <dp>] [-P, --platform <name>] [-b, --banner <spec>] [--highlight <spec>] [--callout <spec>] [-a, --annotations <file>]` | Auto-enable overlays, capture annotated PNG screenshot with optional banners/highlights/callouts, and revert overlays |
| **Flow Status** | `status [--json]` | Query flow debugger status and active journey state |
| **Push Manifest** | `push <manifest-path>` | Push flow manifest JSON to device via ADB file transfer |
| **Play Flow** | `play` | Start or resume automated journey playback |
| **Pause Flow** | `pause` | Pause automated playback |
| **Stop Flow** | `stop` | Stop playback and rewind active flow to Step 0 (IDLE) |
| **Next Step** | `next` | Step forward to the next flow step |
| **Previous Step** | `prev` | Step backward to the previous flow step |
| **Toggle Drawer** | `toggle` | Toggle in-app Compose debugger drawer open / closed |
| **Load Preset** | `preset <flow_id> [--play]` | Load specific flow preset by ID (optionally begin playback immediately) |
| **Set Delay** | `delay <seconds>` | Set playback interval countdown in seconds |
| **State Toggle** | `state-toggle <key> <value> [--reset]` *(also `key=value`, `-k`/`--key`, `-v`/`--value`, `--es`/`--ez`/`--ei`)* | Set scenario boolean toggle or extra state |
| **Set Scenario** | `scenario <scenario_id> [--reset]` *(also `-s, --scenario <id>`)* | Set active flow scenario |
| **Dispatch Step** | `dispatch-step <json>` *(or `--step <json>`, `--type`, `--target`, `--name`)* | Dispatch a single step action directly to the runtime |
| **Clear Toggles** | `clear-toggles` | Clear active scenario and all state toggles |
| **Visual Comparison** | `compare <stage> -c, --config <spec.json> [--skip-record] [-s, --serial <serial>] [--assert-touch] [--min-touch-target <dp>\|--target-dp <dp>] [-P, --platform <name>]` | Side-by-side UI video comparison pipeline (`record`, `render`, `compose`, `all`) |
| **UI Crawler** | `crawl\|explore [--max-depth <n>] [--max-states <n>] [--t-way\|--strength <1\|2\|3>] [--delay\|--delay-ms <ms>] [--matrix <path>] [--fault-matrix <spec>] [--config-matrix <spec>] [--baseline <path>] [--format <text\|json\|sarif\|junit\|markdown>] [--assert-touch] [--assert-regressions] [--transition-retries <n>] [--min-touch-target <dp>\|--target-dp <dp>] [-P, --platform <name>] [-o, --output <path>] [--summary-out <path>] [--sarif-out <path>] [--bundle-dir <path>]` | Autonomous UI semantics crawler, baseline state-graph differ, chaos/config matrix runner, flake retry/quarantine runner, and reproducer bundle generator |
| **Fault Injection** | `faults [--offline <true\|false>] [--clock-offset-ms <ms>] [--override <path=status[:delay[:body]]>] [--reset]` | Mutate or reset DevServer runtime network/clock fault injection rules (`FaultRegistry`) |
| **Telemetry Events** | `events [--kind <http\|exception\|navigation\|frame_metrics\|breadcrumb>] [--since-seq <n>] [--limit <n>] [--clear]` | Query or clear in-process causal telemetry ring buffer events from DevServer |
| **Runtime Env** | `env [--font-scale <f>] [--dark-mode <true\|false>] [--rtl <true\|false>] [--orientation <portrait\|landscape>] [--recreate] [--reset]` | Query or mutate live runtime environment overrides (`FlowDebuggerEnvOverride`) |
| **Platform Parity** | `parity --port-a <p> --port-b <p> [--token-a <t>] [--token-b <t>] [--manifest <path>] [--min-touch-a <dp>] [--min-touch-b <dp>] [--assert]` | Compare two live DevServer endpoints statically or via lockstep journey replay across Android, iOS, and Desktop |
| **Visual Diff** | `visual-diff <baseline.png> <candidate.png> [--threshold <0..1>] [--diff-out <path>]` | Compute structural SSIM visual similarity between two PNG captures and emit optional diff heatmap |
| **Scroll To Target** | `scroll-to [--text <t>\|--test-tag <id>\|--content-desc <d>] [--max-scrolls <n>]` | Iteratively scroll a container via DevServer until the target semantic node becomes visible |
| **Export Test** | `export-test --manifest <flows.json> --format <compose\|flow_manifest> [-o, --output <path>]` | Graduate a recorded session or manifest into an executable Compose UI test or `FlowManifest` |
| **MCP Server** | `mcp` | Run native MCP (Model Context Protocol) JSON-RPC 2.0 stdio server |

### MCP Tool Catalog (15 Tools)

`flow_debugger mcp` exposes a bounded 15-tool JSON-RPC 2.0 catalog (`McpToolCatalog`):

| Tool | Purpose |
|---|---|
| `fd_status` | Query active screen, preset, overlays, and scenario state |
| `fd_screen` | Fetch compact semantic screen snapshot with actionable `UiSelector` refs |
| `fd_wait_for_idle` | Deterministically wait for frame settlement or element/screen conditions |
| `fd_events` | Query or clear in-process causal telemetry (`http`, `exception`, `navigation`, `frame_metrics`, `breadcrumb`) |
| `fd_env` | Query or mutate runtime environment overrides (`font_scale`, `dark_mode`, `rtl`, `orientation`, `recreate`, `reset`) |
| `fd_parity` | Compare two DevServer endpoints (static screen or lockstep journey replay) |
| `fd_act` | Execute single (`step_json` / `ref`) or batch (`steps_json`) UI actions with settlement & screen diff |
| `fd_audit` | Run layout, touch-target, accessibility, baseline diff, and optional SSIM visual diff audit |
| `fd_overlay` | Toggle layout bounds or touch-target visual overlays |
| `fd_capture` | Capture annotated screenshot (`inline_image`, `scale`, `format=png\|webp\|jpeg`, `banner`) |
| `fd_push_manifest` | Hot-reload `FlowManifest` JSON onto a running target |
| `fd_dispatch_step` | Dispatch a single `FlowStep` JSON action (`tap`, `input`, `scroll`, `assert`) |
| `fd_playback` | Control journey playback and session recording/export (`play`, `pause`, `stop`, `next`, `prev`, `toggle`, `preset`, `delay`, `record_start`, `record_stop`, `export_test`) |
| `fd_scenario` | Set/clear scenario, state toggles, and DevServer faults (`offline`, `clock_offset_ms`, `http_overrides_json`) |
| `fd_crawl` | Run autonomous crawler with baseline diff, `--fault-matrix`, `--config-matrix`, and transition retries |

### CLI Usage Examples

```bash
# 1. Run full screen layout & 48dp touch audit (formatted human summary)
./tools/flow_debugger audit

# 2. Programmatic assertion in agent loops (exits with code 1 if violations exist)
./tools/flow_debugger audit --assert-touch

# 3. Platform-specific threshold assertions (e.g. Apple HIG 44pt or Desktop 24dp)
./tools/flow_debugger audit --platform ios --assert-touch
./tools/flow_debugger audit --min-touch-target 44 --assert-touch

# 4. Export structured JSON audit report
./tools/flow_debugger audit --json -o /tmp/layout_report.json

# 5. Toggle visual overlay states directly from the command line (with optional custom threshold)
./tools/flow_debugger overlay on -t bounds
./tools/flow_debugger overlay on -t touch --min-touch-target 44
./tools/flow_debugger overlay off

# 6. Capture annotated layout bounding box screenshot (auto-enables overlays, captures, reverts)
./tools/flow_debugger capture -o /tmp/screen_audit.png

# 7. Journey Playback & Hot-Reload Automation via CLI
./tools/flow_debugger push sample_flows.json  # Push updated flow manifest to device via ADB
./tools/flow_debugger status                 # Query live debugger state and active preset
./tools/flow_debugger status --json          # Query debugger state as raw JSON
./tools/flow_debugger play                   # Start automated journey playback
./tools/flow_debugger pause                  # Pause automated journey playback
./tools/flow_debugger stop                   # Stop playback and rewind to Step 0
./tools/flow_debugger next                   # Advance to next step
./tools/flow_debugger prev                   # Return to previous step
./tools/flow_debugger toggle                 # Toggle in-app drawer
./tools/flow_debugger preset checkout --play # Load preset and start playback
./tools/flow_debugger delay 2                # Update playback delay to 2 seconds

# 8. Side-by-side UI Verification & Comparison Video Pipeline
./tools/flow_debugger compare all --config spec.json          # Run full record, render, compose pipeline
./tools/flow_debugger compare render --config spec.json       # Re-render canvas and overlays only
./tools/flow_debugger compare compose --config spec.json      # Compose side-by-side MP4 video only
./tools/flow_debugger compare all --config spec.json --skip-record  # Re-compose without re-recording
```

### CLI Global Options

Pass global flags **before** `<command>`:

* `-s, --device <serial>`: Target specific ADB device, emulator, or iOS Simulator UDID.
* `-p, --package <pkg>`: Target application package or iOS bundle ID (auto-detected if omitted).
* `--driver <mode>`: Transport/driver mode (`auto`, `sdk`, `uiautomator`, `simctl`, `devserver`).
* `--allow-logcat-fallback`: Enable cursor-bounded logcat fallback (default).
* `--no-logcat-fallback`: Disable logcat fallback for strict isolated polling.
* `-v, --version`: Print CLI version (`flow_debugger 1.2.0`) and exit.
* `-h, --help`: Print CLI usage summary and exit.

### GitHub Actions CI Accessibility Gate

Add a zero-dependency touch target assertion gate to your CI workflow:

```yaml
- name: Build Native Flow Debugger CLI
  run: ./gradlew :cli:assemble --no-daemon

- name: Run 48dp Touch Target Accessibility Gate
  run: ./tools/flow_debugger -p com.example.app audit --assert-touch --output build/reports/layout_audit.json
```

---

## 📡 Raw ADB Broadcast Reference

Control the debugger programmatically from shell scripts, CI runners, or agent loops:

| Action | ADB Command | Description |
|---|---|---|
| **Toggle Drawer** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.TOGGLE -p <package>` | Toggle slide-out drawer open / closed |
| **Play Flow** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.PLAY -p <package>` | Start automated journey playback |
| **Pause Flow** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.PAUSE -p <package>` | Pause automated journey playback |
| **Stop Flow** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.STOP -p <package>` | Stop playback and rewind to Step 0 |
| **Next Step** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.STEP_NEXT -p <package>` | Advance to next journey step |
| **Previous Step** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.STEP_PREV -p <package>` | Step back to previous journey step |
| **Set Delay** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.SET_DELAY --ei delay 3 -p <package>` | Set playback interval in seconds |
| **Enable Layout Bounds** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_ON -p <package>` | Show cyan bounding boxes & spacing |
| **Disable Layout Bounds** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_OFF -p <package>` | Hide cyan bounding boxes |
| **Toggle Layout Bounds** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.TOGGLE_LAYOUT_BOUNDS -p <package>` | Toggle layout bounds overlay |
| **Enable Touch Bounds** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON [--ei min_touch_target 44 \| --es target_platform ios] -p <package>` | Show green/red touch target badges (with optional dp/platform threshold) |
| **Disable Touch Bounds** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_OFF -p <package>` | Hide touch target badges |
| **Toggle Touch Bounds** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.TOGGLE_TOUCH_BOUNDS -p <package>` | Toggle touch bounds overlay |
| **Run Layout Audit** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.AUDIT_LAYOUT [--ei min_touch_target 44 \| --es target_platform ios] -p <package>` | Run audit (with optional dp/platform threshold) & write report to storage / Logcat |
| **Query Status** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.STATUS -p <package>` | Emit current state JSON to Logcat (`FLOW_DEBUGGER_STATUS`) |
| **Hot Reload Flows** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.HOT_RELOAD -p <package>` | Reload `/data/local/tmp/flows.json` |
| **State Toggle / Scenario** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.STATE_TOGGLE --es scenario <id> --es state_key <k> --es state_value <true\|false> -p <package>` | Update scenario ID and runtime state toggles/extras (`toggle_key`/`toggle_value`, `state_toggles` also supported) |
| **Set Scenario** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.SCENARIO --es scenario <id> -p <package>` | Set active scenario ID (and optional `--ez reset_existing true`) |
| **Dispatch Single Step** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.DISPATCH_STEP --es step_type route --es target <dest> -p <package>` | Dispatch a single step action directly |
| **Clear Toggles** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.CLEAR_TOGGLES -p <package>` | Clear active scenario and all state toggles |
| **Atomic Action Dispatch** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.ACTION --es action play --es preset checkout_flow --ei delay 2 -p <package>` | Unified parameter dispatch |
| **Pull Audit JSON** | `adb shell run-as <package> cat files/layout_audit.json` | Read audit JSON from internal storage |

> Append `--es auth_token <token>` to broadcasts when `FlowDebugger.init(..., broadcastAuthToken = ...)` is configured.

### Atomic `ACTION` Parameters

* `--es action <play|pause|stop|step_next|next|step_prev|prev|open|open_drawer|close|close_drawer|toggle|touch_bounds_on|touch_bounds_off|toggle_touch_bounds|layout_bounds_on|layout_bounds_off|toggle_layout_bounds|audit_layout|state_toggle|scenario|dispatch_step|clear_toggles|reset_toggles>`
* `--es preset <flow_id>`: Loads specified flow by ID before executing action.
* `--ei delay <seconds>`: Updates playback interval in seconds.
* `--ez touch_bounds <true|false>`: Explicitly enables or disables touch target overlay.
* `--ez layout_bounds <true|false>`: Explicitly enables or disables layout bounds overlay.
* `--ei min_touch_target <dp>` / `--es target_platform <android|ios|desktop|web>`: Overrides minimum touch target threshold for overlay/audit commands.

---

## 📄 Structured Audit JSON Schema

The `AUDIT_LAYOUT` action outputs structured JSON to Logcat (`FLOW_DEBUGGER_AUDIT`), internal app storage (`files/layout_audit.json`), and external storage:

```json
{
  "activity": "BasketActivity",
  "density": 2.625,
  "screen_width_dp": 412,
  "screen_height_dp": 892,
  "target_threshold_dp": 48,
  "touch_target_violations_count": 2,
  "total_interactive_elements": 12,
  "total_views_inspected": 62,
  "interactive_elements": [
    {
      "id": "search_button",
      "class": "MaterialButton",
      "width_dp": 139,
      "height_dp": 48,
      "passes_48dp": true,
      "target_threshold_dp": 48,
      "bounds_dp": { "left": 16, "top": 64, "right": 155, "bottom": 112, "width": 139, "height": 48 },
      "is_editable": false,
      "actions": ["click"]
    },
    {
      "id": "dismiss_icon",
      "class": "ImageView",
      "width_dp": 32,
      "height_dp": 32,
      "passes_48dp": false,
      "target_threshold_dp": 48,
      "deficit_dp": {
        "width_deficit": 16,
        "height_deficit": 16
      },
      "suggested_remediation": "android:minWidth=\"48dp\" android:minHeight=\"48dp\"",
      "bounds_dp": { "left": 364, "top": 64, "right": 396, "bottom": 96, "width": 32, "height": 32 },
      "is_editable": false,
      "actions": ["click"]
    },
    {
      "id": "filter_chip",
      "class": "ComposeSemanticsNode(Button)",
      "width_dp": 36,
      "height_dp": 32,
      "passes_48dp": false,
      "target_threshold_dp": 48,
      "deficit_dp": {
        "width_deficit": 12,
        "height_deficit": 16
      },
      "suggested_remediation": "Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)",
      "bounds_dp": { "left": 16, "top": 124, "right": 52, "bottom": 156, "width": 36, "height": 32 },
      "is_editable": false,
      "actions": ["OnClick"]
    }
  ],
  "views": [
    {
      "id": "item_container",
      "class": "LinearLayout",
      "bounds_dp": { "left": 0, "top": 54, "right": 412, "bottom": 138, "width": 412, "height": 84 },
      "padding_dp": { "left": 16, "top": 8, "right": 16, "bottom": 8 },
      "margin_dp": { "left": 0, "top": 0, "right": 0, "bottom": 8 }
    }
  ]
}
```

---

## ⌨️ Emulator Keyboard Shortcuts

When the Android emulator window is focused, use standard developer keyboard shortcuts:
* **`Cmd+M` / `Ctrl+M` / `Ctrl+D`**: Toggle debugger drawer open / closed.
* **`F12` / `F2` / `Menu`**: Toggle debugger drawer open / closed.
* **`Back Button` (`Esc`)**: Automatically dismisses the drawer if open without exiting the host activity.

---

## 📦 Building & Testing the Library

```bash
# Run Android host unit tests (Robolectric-free host tests with mockk & assertj)
./gradlew :flow-debugger:testAndroidHostTest

# Run Desktop Compose UI & common tests
./gradlew :flow-debugger:desktopTest

# Run CLI tests (JVM + Kotlin/Native host tests)
./gradlew :cli:jvmTest :cli:hostTest

# Run full verification, coverage (>= 80% Kover), and mutation testing gates
./gradlew check test :cli:assemble koverVerify --no-daemon
./gradlew pitestVerify --no-daemon

# Build Native CLI binaries (outputs to ./tools/flow_debugger and ./tools/audit_layout symlink)
./gradlew :cli:assemble

# Run Atlas architectural integrity and single declaration audit
atlas audit --project flow-debugger-kmp

# Publish to Maven Local
./gradlew :flow-debugger:publishToMavenLocal

# Publish to a local GitHub Pages Maven staging directory
./gradlew :flow-debugger:publishAllPublicationsToPagesRepoRepository :flow-debugger-okhttp:publishAllPublicationsToPagesRepoRepository :flow-debugger-ktor:publishAllPublicationsToPagesRepoRepository

# Publish to GitHub Packages mirror (requires gpr.user/gpr.key or GITHUB_ACTOR/GITHUB_TOKEN)
./gradlew :flow-debugger:publishAllPublicationsToGitHubPackagesRepository :flow-debugger-okhttp:publishAllPublicationsToGitHubPackagesRepository :flow-debugger-ktor:publishAllPublicationsToGitHubPackagesRepository
```

### Standard Release Flow

1. Update `VERSION_NAME` in `gradle.properties` (single source of truth for `:flow-debugger`, `:cli`, and `flow_debugger --version`) and update the dependency snippet above, then merge to `main`.
2. Tag `main` with `v<VERSION_NAME>` (for example `git tag -a v1.2.1 -m "Release 1.2.1" && git push origin v1.2.1`).
3. [Release Workflow](.github/workflows/release.yml) verifies tag parity, runs `./gradlew check test :cli:assemble koverVerify pitestVerify --no-daemon`, publishes all KMP publications to both GitHub Packages and the public GitHub Pages Maven repo (`gh-pages`), and creates the GitHub Release with the macOS ARM64 `flow_debugger` tarball + SHA-256 checksum.

---

## ⚖️ License

Copyright &copy; 2026 Jeffery Forbes. All rights reserved.  
Licensed under the Apache License, Version 2.0.
