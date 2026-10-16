#!/usr/bin/env python3
"""
Android Layout Auditor & Flow Inspector CLI
Autonomous agent helper to audit component sizes, sibling spacing, padding,
and 48dp touch target accessibility compliance across connected Android devices/emulators.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import time
from typing import Dict, Any, Optional, Tuple


def run_adb(args: list[str], device: Optional[str] = None) -> Tuple[int, str, str]:
    cmd = ["adb"]
    if device:
        cmd.extend(["-s", device])
    cmd.extend(args)
    proc = subprocess.run(cmd, capture_output=True, text=True)
    return proc.returncode, proc.stdout.strip(), proc.stderr.strip()


def get_active_package(device: Optional[str] = None) -> Optional[str]:
    # Check focused window/app
    code, out, _ = run_adb(["shell", "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'"], device)
    if code == 0 and out:
        match = re.search(r'([a-zA-Z0-9_\.]+)[\/\.][a-zA-Z0-9_\.]+', out)
        if match:
            pkg = match.group(1)
            if not pkg.startswith("com.android.") and not pkg.startswith("com.google.android."):
                return pkg

    # Fallback to top resumed activity in activity stack
    code, out, _ = run_adb(["shell", "dumpsys activity activities | grep ResumedActivity"], device)
    if code == 0 and out:
        match = re.search(r'([a-zA-Z0-9_\.]+)[\/\.][a-zA-Z0-9_\.]+', out)
        if match:
            return match.group(1)

    return "com.tesco.says.personalshopper.nonscanner.debug"


def trigger_audit(pkg: str, device: Optional[str] = None) -> bool:
    # Clear existing logcat buffer for FLOW_DEBUGGER_AUDIT
    run_adb(["logcat", "-c"], device)

    # Broadcast AUDIT_LAYOUT to package
    actions = [
        "com.tesco.says.flowdebugger.AUDIT_LAYOUT",
        "com.tesco.says.action.AUDIT_LAYOUT",
        "com.tesco.says.action.FLOW_DEBUGGER"
    ]
    for action in actions:
        if action == "com.tesco.says.action.FLOW_DEBUGGER":
            run_adb(["shell", "am", "broadcast", "-a", action, "--es", "action", "audit_layout", "-p", pkg], device)
        else:
            run_adb(["shell", "am", "broadcast", "-a", action, "-p", pkg], device)

    time.sleep(0.5)
    return True


def pull_audit_json(pkg: str, device: Optional[str] = None) -> Optional[Dict[str, Any]]:
    # Strategy 1: Pull from internal app storage via run-as
    code, out, _ = run_adb(["shell", f"run-as {pkg} cat files/layout_audit.json"], device)
    if code == 0 and out and out.startswith("{"):
        try:
            return json.loads(out)
        except Exception:
            pass

    # Strategy 2: Pull from external storage
    code, out, _ = run_adb(["shell", f"cat /sdcard/Android/data/{pkg}/files/layout_audit.json"], device)
    if code == 0 and out and out.startswith("{"):
        try:
            return json.loads(out)
        except Exception:
            pass

    # Strategy 3: Pull from /data/local/tmp/layout_audit.json
    code, out, _ = run_adb(["shell", "cat /data/local/tmp/layout_audit.json"], device)
    if code == 0 and out and out.startswith("{"):
        try:
            return json.loads(out)
        except Exception:
            pass

    # Strategy 4: Extract from logcat tag FLOW_DEBUGGER_AUDIT
    code, out, _ = run_adb(["logcat", "-d", "-s", "FLOW_DEBUGGER_AUDIT:I"], device)
    if code == 0 and out:
        lines = []
        for line in out.splitlines():
            if "FLOW_DEBUGGER_AUDIT:" in line:
                lines.append(line.split("FLOW_DEBUGGER_AUDIT:", 1)[1])
        raw_json = "\n".join(lines).strip()
        first_brace = raw_json.find("{")
        last_brace = raw_json.rfind("}")
        if first_brace != -1 and last_brace != -1:
            try:
                return json.loads(raw_json[first_brace:last_brace + 1])
            except Exception:
                pass

    return None


def cmd_audit(args: argparse.Namespace) -> int:
    pkg = args.package or get_active_package(args.device)
    if not pkg:
        print("[-] Error: Unable to detect active application package. Please specify --package.", file=sys.stderr)
        return 1

    trigger_audit(pkg, args.device)
    data = pull_audit_json(pkg, args.device)

    if not data:
        print("[-] Error: Failed to retrieve layout audit JSON from device.", file=sys.stderr)
        return 1

    if args.json:
        print(json.dumps(data, indent=2))
    else:
        print("================================================================================")
        print(f" SCREEN LAYOUT AUDIT: {data.get('activity', 'Unknown Activity')}")
        print("================================================================================")
        print(f"Density: {data.get('density')}x | Screen: {data.get('screen_width_dp')}x{data.get('screen_height_dp')} dp")
        print(f"Total Views Inspected:       {data.get('total_views_inspected')}")
        print(f"Interactive Elements Found:  {data.get('total_interactive_elements')}")
        violations = data.get('touch_target_violations_count', 0)
        status_color = "\033[92m" if violations == 0 else "\033[91m"
        print(f"Touch Target (<48dp) Issues: {status_color}{violations}\033[0m")
        print("--------------------------------------------------------------------------------")

        if violations > 0:
            print("VIOLATING TOUCH TARGETS (<48dp):")
            for elem in data.get('interactive_elements', []):
                if not elem.get('passes_48dp', True):
                    deficit = elem.get('deficit_dp', {})
                    w_def = deficit.get('width_deficit', 0)
                    h_def = deficit.get('height_deficit', 0)
                    print(f" [FAIL] ID: {elem.get('id')} ({elem.get('class')})")
                    print(f"        Dimensions: {elem.get('width_dp')}x{elem.get('height_dp')} dp  |  Deficit: W={w_def}dp, H={h_def}dp")
            print("--------------------------------------------------------------------------------")
        else:
            print("All interactive components satisfy the 48x48dp minimum touch target boundary!")
            print("--------------------------------------------------------------------------------")

    if args.output:
        with open(args.output, "w") as f:
            json.dump(data, f, indent=2)
        print(f"[+] Audit JSON saved to: {args.output}")

    if args.assert_touch and data.get('touch_target_violations_count', 0) > 0:
        return 1

    return 0


def cmd_overlay(args: argparse.Namespace) -> int:
    pkg = args.package or get_active_package(args.device)
    action_type = args.type.lower()
    state = args.state.lower()

    if action_type in ("bounds", "all"):
        act = f"com.tesco.says.flowdebugger.LAYOUT_BOUNDS_{state.upper()}"
        run_adb(["shell", "am", "broadcast", "-a", act, "-p", pkg], args.device)

    if action_type in ("touch", "all"):
        act = f"com.tesco.says.flowdebugger.TOUCH_BOUNDS_{state.upper()}"
        run_adb(["shell", "am", "broadcast", "-a", act, "-p", pkg], args.device)

    print(f"[+] Overlay '{action_type}' set to '{state}' for {pkg}.")
    return 0


def cmd_capture(args: argparse.Namespace) -> int:
    pkg = args.package or get_active_package(args.device)
    output_path = args.output or "screen_layout_audit.png"

    # Turn overlays ON
    run_adb(["shell", "am", "broadcast", "-a", "com.tesco.says.flowdebugger.LAYOUT_BOUNDS_ON", "-p", pkg], args.device)
    run_adb(["shell", "am", "broadcast", "-a", "com.tesco.says.flowdebugger.TOUCH_BOUNDS_ON", "-p", pkg], args.device)
    time.sleep(0.5)

    # Take screenshot
    cmd = ["adb"]
    if args.device:
        cmd.extend(["-s", args.device])
    cmd.extend(["exec-out", "screencap", "-p"])
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if proc.returncode == 0:
        with open(output_path, "wb") as f:
            f.write(proc.stdout)
        print(f"[+] Annotated layout screenshot captured: {output_path}")
    else:
        print(f"[-] Error capturing screenshot: {proc.stderr.decode('utf-8', errors='replace')}", file=sys.stderr)
        return 1

    # Revert overlays if not keeping
    if not args.keep_overlays:
        run_adb(["shell", "am", "broadcast", "-a", "com.tesco.says.flowdebugger.LAYOUT_BOUNDS_OFF", "-p", pkg], args.device)
        run_adb(["shell", "am", "broadcast", "-a", "com.tesco.says.flowdebugger.TOUCH_BOUNDS_OFF", "-p", pkg], args.device)

    return 0


def main():
    parser = argparse.ArgumentParser(description="Android Layout Auditor & Flow Debugger CLI")
    parser.add_argument("-s", "--device", help="Specific adb device serial")
    parser.add_argument("-p", "--package", help="Target package name (auto-detected if omitted)")

    subparsers = parser.add_subparsers(dest="command", required=True)

    # Audit command
    p_audit = subparsers.add_parser("audit", help="Run layout & touch target audit on current screen")
    p_audit.add_argument("--json", action="store_true", help="Print raw JSON format")
    p_audit.add_argument("-o", "--output", help="Save JSON report to file")
    p_audit.add_argument("--assert-touch", action="store_true", help="Exit with code 1 if any touch target violations exist")

    # Overlay command
    p_overlay = subparsers.add_parser("overlay", help="Toggle or set visual inspection overlays")
    p_overlay.add_argument("state", choices=["on", "off"], help="Overlay state")
    p_overlay.add_argument("-t", "--type", choices=["bounds", "touch", "all"], default="all", help="Overlay type")

    # Capture command
    p_capture = subparsers.add_parser("capture", help="Enable overlays, capture screenshot, and revert")
    p_capture.add_argument("-o", "--output", default="screen_layout_audit.png", help="Output PNG path")
    p_capture.add_argument("--keep-overlays", action="store_true", help="Keep overlays visible after capture")

    args = parser.parse_args()

    if args.command == "audit":
        sys.exit(cmd_audit(args))
    elif args.command == "overlay":
        sys.exit(cmd_overlay(args))
    elif args.command == "capture":
        sys.exit(cmd_capture(args))


if __name__ == "__main__":
    main()
