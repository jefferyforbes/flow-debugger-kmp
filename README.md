# Flow Debugger (KMP)

[![Kotlin](https://img.shields.io/badge/Kotlin-2.1.0-blue.svg?logo=kotlin)](https://kotlinlang.org)
[![Compose Multiplatform](https://img.shields.io/badge/Compose_Multiplatform-1.7.1-4285F4.svg?logo=jetpackcompose)](https://www.jetbrains.com/lp/compose-multiplatform/)
[![Platform](https://img.shields.io/badge/Platform-Android%20%7C%20iOS%20%7C%20Desktop-green.svg)](https://kotlinlang.org/docs/multiplatform.html)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

A developer and autonomous agent debugging suite built with **Kotlin Multiplatform (KMP)** and **Compose Multiplatform**. Provides live journey playback, dynamic flow hot-reloading, $48\times 48\text{dp}$ touch target accessibility auditing, and visual layout geometry overlays (cyan bounds, blue padding, orange sibling spacing with exact dp badges).

---

## 🌟 Key Features

* **Universal Journey Runner**: Step forward, step backward, or auto-play through user flows with configurable countdown intervals.
* **Declarative Multi-Source Manifests**: Ingest journeys from bundled `assets/flows.json` or hot-reload on-the-fly via `/data/local/tmp/flows.json` without rebuilding the app (with secure path traversal validation).
* **Universal Dispatch Engine**: Supports navigating to arbitrary Activities (with extras), Jetpack Compose / Navigation routes, deep link URIs, and simulated hardware/broadcast events.
* **Jetpack Compose Semantics Inspection**: Directly traverses both traditional Android View hierarchies and modern Jetpack Compose `SemanticsOwner` / `SemanticsNode` trees, extracting exact Compose bounding boxes, touch target coordinates, accessibility labels, and clickable nodes.
* **48dp Touch Target Gate**: Visual green/red highlights and programmatic JSON auditing to enforce Google Material ($48\times 48\text{dp}$) and Apple HIG ($44\text{pt}$) minimum hit targets, featuring subpixel rounding on fractional display densities (e.g. 2.625 on modern Google Pixel devices) to prevent false positives.
* **Layout Bounds & Spacing Inspector**:
  * 🟦 **Cyan Bounding Boxes (`#00BCD4`)**: Outer component limits.
  * 🔷 **Blue Padding Insets (`#222196F3`)**: Internal view padding.
  * 🟧 **Orange Sibling Spacing Lines (`#FF9800`)**: Dashed measurement guides with exact dp chips.
  * 🏷️ **Dimension Badges**: Live `$W \times H\text{ dp}$` labels on interactive components.
* **In-App Inspector Tab & Drawer UI**: Slide-out Compose drawer featuring:
  * **Player Tab**: Flow selection, live playback state machine, delay adjustment slider, and stepper controls (Prev / Next / Play / Pause / Reset).
  * **Inspector Tab**: Real-time layout audit summary card (total views, touch violations, screen resolution in dp, density), interactive violation status badges, quick overlay toggles, and one-tap re-audit triggers.
* **Zero Mouse / Headless Ergonomics**: Slide-out Compose drawer dismissable with `Back` and toggleable via `Cmd+M` / `Ctrl+M` (`KEYCODE_MENU`), `F12`, or `F2`.
* **Standalone Native CLI (`audit_layout`)**: High-performance Kotlin/Native binary compiled for host architectures (macOS ARM64/x64, Linux ARM64/x64, Windows) providing zero-dependency CLI execution for headless CI and autonomous agent workflows.
* **Agent Automation Ready**: Full ADB broadcast interface and companion Antigravity Agent Skill (`android-layout-auditor`) for headless continuous integration checks.

---

## 🏗️ Architecture & Platform Support

```
flow-debugger-kmp/
├── commonMain/         # 100% Shared: Flow Models, Playback State Machine, Compose Multiplatform Drawer
├── androidMain/        # Android Production: DecorView Auditor, Compose Semantics, Overlays, Shortcuts, ADB Receiver
├── iosMain/            # iOS (Phase 2): UIKit UIView Auditor (44pt HIG), URL Scheme Dispatcher
└── desktopMain/        # Desktop (Phase 3): Compose Semantics Auditor, Window Navigation
```

| Capability | Android (`androidMain`) | iOS (`iosMain`) | Desktop (`desktopMain`) |
|---|---|---|---|
| **Core State & Playback** | Shared (`commonMain`) | Shared (`commonMain`) | Shared (`commonMain`) |
| **Drawer UI (Compose)** | Shared (`commonMain`) | Shared (`commonMain`) | Shared (`commonMain`) |
| **Screen Navigation** | Activity Intent, Routes, DeepLinks | URL Scheme / UIViewController | Compose NavHost |
| **Touch Target Standard** | Google Material $\ge 48\times 48\text{dp}$ | Apple HIG $\ge 44\times 44\text{pt}$ | Mouse pointer $\ge 24\text{dp}$ |
| **Layout Bounding Overlays** | Live Custom View Overlay | Transparent UIWindow Overlay | Compose Canvas Overlay |
| **Automation Interface** | ADB Broadcasts (`am broadcast`) | Simctl URL schemes | CLI Socket / Hotkeys |

---

## 🚀 Quick Start

### 1. Add Dependency (Gradle)

```kotlin
// build.gradle.kts (Host App)
dependencies {
    // Include in debug builds only
    debugImplementation("com.jefferyforbes.flowdebugger:flow-debugger:1.0.0")
}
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
        // For non-debuggable internal UAT/staging pre-production builds:
        // FlowDebugger.init(this, enableInRelease = true)
    }
}

// Optional: Cross-platform Compose Navigation / Desktop / iOS step listener
FlowDebuggerController.setOnStepDispatchedListener { step ->
    if (step.type == StepType.ROUTE) {
        navController.navigate(step.target)
    }
}
```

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
          "name": "Scan Clubcard",
          "type": "broadcast",
          "target": "com.example.app.ACTION_BARCODE",
          "extras": { "barcode": "634004027902318646" },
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
* `"deeplink"`: Launches URI intent (`ACTION_VIEW`).
* `"broadcast"`: Sends custom broadcast Intent with optional extras.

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

The repository includes a compiled Kotlin/Native CLI (`tools/audit_layout` or alias `tools/flow_debugger`) that interfaces with connected Android devices and emulators. It pairs natively with the Antigravity Agent Skill `android-layout-auditor`:

```bash
# 1. Run full screen layout & 48dp touch audit (formatted human summary)
./tools/flow_debugger audit

# 2. Programmatic assertion in agent loops (exits with code 1 if <48dp violations exist)
./tools/flow_debugger audit --assert-touch

# 3. Export structured JSON audit report
./tools/flow_debugger audit --json -o /tmp/layout_report.json

# 4. Toggle visual overlay states directly from the command line
./tools/flow_debugger overlay on -t bounds
./tools/flow_debugger overlay on -t touch
./tools/flow_debugger overlay off

# 5. Capture annotated layout bounding box screenshot (auto-enables overlays, captures, reverts)
./tools/flow_debugger capture -o /tmp/screen_audit.png

# 6. Journey Playback Automation via CLI
./tools/flow_debugger play               # Start automated journey playback
./tools/flow_debugger pause              # Pause automated journey playback
./tools/flow_debugger stop               # Stop playback and rewind to Step 0
./tools/flow_debugger next               # Advance to next step
./tools/flow_debugger prev               # Return to previous step
./tools/flow_debugger toggle             # Toggle in-app drawer
./tools/flow_debugger preset checkout --play # Load preset and start playback
./tools/flow_debugger delay 2            # Update playback delay to 2 seconds
```

### CLI Global Options

* `-s, --device <serial>`: Target specific ADB device or emulator.
* `-p, --package <pkg>`: Target application package (auto-detected from top resumed activity if omitted).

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
| **Enable Touch Bounds** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON -p <package>` | Show green/red touch target badges |
| **Disable Touch Bounds** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_OFF -p <package>` | Hide touch target badges |
| **Toggle Touch Bounds** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.TOGGLE_TOUCH_BOUNDS -p <package>` | Toggle touch bounds overlay |
| **Run Layout Audit** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.AUDIT_LAYOUT -p <package>` | Run audit & write report to storage / Logcat |
| **Hot Reload Flows** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.HOT_RELOAD -p <package>` | Reload `/data/local/tmp/flows.json` |
| **Atomic Action Dispatch** | `adb shell am broadcast -a com.jefferyforbes.flowdebugger.ACTION --es action play --es preset checkout_flow --ei delay 2 -p <package>` | Unified parameter dispatch |
| **Pull Audit JSON** | `adb shell run-as <package> cat files/layout_audit.json` | Read audit JSON from internal storage |

### Atomic `ACTION` Parameters

* `--es action <play|pause|stop|step_next|next|step_prev|prev|open|open_drawer|close|close_drawer|toggle|toggle_touch_bounds|toggle_layout_bounds|audit_layout>`
* `--es preset <flow_id>`: Loads specified flow by ID before executing action.
* `--ei delay <seconds>`: Updates playback interval in seconds.
* `--ez touch_bounds <true|false>`: Explicitly enables or disables touch target overlay.
* `--ez layout_bounds <true|false>`: Explicitly enables or disables layout bounds overlay.

---

## 📄 Structured Audit JSON Schema

The `AUDIT_LAYOUT` action outputs structured JSON to Logcat (`FLOW_DEBUGGER_AUDIT`), internal app storage (`files/layout_audit.json`), and external storage:

```json
{
  "activity": "BasketActivity",
  "density": 2.625,
  "screen_width_dp": 412,
  "screen_height_dp": 892,
  "touch_target_violations_count": 1,
  "total_interactive_elements": 12,
  "total_views_inspected": 62,
  "interactive_elements": [
    {
      "id": "search_button",
      "class": "MaterialButton",
      "width_dp": 139,
      "height_dp": 48,
      "passes_48dp": true
    },
    {
      "id": "dismiss_icon",
      "class": "ImageView",
      "width_dp": 32,
      "height_dp": 32,
      "passes_48dp": false,
      "deficit_dp": {
        "width_deficit": 16,
        "height_deficit": 16
      }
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
* **`Cmd+M` / `Ctrl+M`**: Toggle debugger drawer open / closed.
* **`F12` / `F2`**: Toggle debugger drawer open / closed.
* **`Back Button` (`Esc`)**: Automatically dismisses the drawer if open without exiting the host activity.

---

## 📦 Building & Testing the Library

```bash
# Run Android host unit tests (Robolectric-free host tests with mockk & assertj)
./gradlew :flow-debugger:testAndroidHostTest

# Run Desktop Compose UI & common tests
./gradlew :flow-debugger:desktopTest

# Run Kotlin/Native CLI unit tests
./gradlew :cli:hostTest

# Build Native CLI binary (outputs to ./tools/audit_layout)
./gradlew :cli:assemble

# Run Atlas architectural integrity and single declaration audit
atlas audit --project flow-debugger-kmp

# Publish to Maven Local
./gradlew :flow-debugger:publishToMavenLocal
```

---

## ⚖️ License

Copyright &copy; 2026 Jeffery Forbes. All rights reserved.  
Licensed under the Apache License, Version 2.0.
