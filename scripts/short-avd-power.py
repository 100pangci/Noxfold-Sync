#!/usr/bin/env python3
"""Short C/A/B comparison for a disposable test-smart-android.py emulator fixture only."""
import argparse
from pathlib import Path
import re
import shlex
import subprocess
import sys
import xml.etree.ElementTree as ET

PACKAGE = "com.github.ywpc05.syncthingfork.debug"
LAUNCHER = PACKAGE + "/com.nutomic.syncthingandroid.activities.OnboardingActivity"
PREFS = f"shared_prefs/{PACKAGE}_preferences.xml"
SAMPLER = Path(__file__).with_name("measure-smart-sync.py")


def mode_xml(raw, group):
    prefs = ET.fromstring(raw)
    for key, value in (("smart_enabled", group == "C"), ("run_on_time_schedule", group == "B")):
        entry = prefs.find(f"*[@name='{key}']")
        if entry is None:
            entry = ET.SubElement(prefs, "boolean", name=key)
        entry.set("value", str(value).lower())
    return ET.tostring(prefs, encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--out", type=Path, default=Path("build/power-short"))
    parser.add_argument("--duration", default="60s", choices=("60s", "90s", "120s"))
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("Only a disposable emulator is supported")
    if any((args.out / f"plain-{mode}.json").exists() for mode in "ABC"):
        parser.error("Choose a new output directory")

    def shell(*cmd, payload=None):
        result = subprocess.run(
            ["adb", "-s", args.serial, "shell", "-T", shlex.join(cmd)], timeout=90,
            capture_output=True, input=payload, check=True)
        return result.stdout.strip()

    def set_preferences(raw):
        shell("am", "force-stop", PACKAGE)
        shell("run-as", PACKAGE, "sh", "-c",
              f"umask 077; cat > {PREFS}.fixture && mv {PREFS}.fixture {PREFS}", payload=raw)

    if shell("getprop", "ro.kernel.qemu") != b"1":
        parser.error("Refusing non-emulator target")
    shell("run-as", PACKAGE, "sh", "-c", "test -f files/power-fixture.tmp")
    original = shell("run-as", PACKAGE, "cat", PREFS)
    if ET.fromstring(original).find("boolean[@name='smart_enabled'][@value='true']") is None:
        parser.error("Expected the isolated smart peer fixture")

    changed = False
    try:
        for group in "CAB":
            # Begin with the already indexed, sleeping C fixture. No data edits during sampling.
            if group != "C":
                changed = True
                set_preferences(mode_xml(original, group))
                shell("am", "start", "-W", "-n", LAUNCHER)
                shell("input", "keyevent", "KEYCODE_HOME")
            print(f"Sampling emulator mode {group}", flush=True)
            subprocess.run([
                sys.executable, str(SAMPLER), "--serial", args.serial, "--group", group,
                "--duration", args.duration, "--sample", "60s", "--layout", "plain",
                "--out", str(args.out),
            ], check=True, timeout=300)
    finally:
        if changed:
            set_preferences(original)
        # The owning peer fixture uninstalls the disposable APK.


if __name__ == "__main__":
    try:
        main()
    except (ET.ParseError, OSError, subprocess.SubprocessError):
        sys.exit("Short AVD comparison unavailable. Check fixture marker, ADB and device state.")
