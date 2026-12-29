#!/usr/bin/env python3
"""Signed debug APK on an empty AVD paired with one isolated Syncthing host."""

import argparse
import base64
import contextlib
import hashlib
import http.client
import os
from pathlib import Path
import re
import runpy
import secrets
import shlex
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
import zipfile


PACKAGE = "com.github.ywpc05.syncthingfork.debug"
LAUNCHER = PACKAGE + "/com.nutomic.syncthingandroid.activities.OnboardingActivity"
FIXTURE = runpy.run_path(str(Path(__file__).with_name("test-smart-peers.py")))
HIDDEN = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def wait_for(label, predicate, timeout=90):
    start = time.monotonic()
    while time.monotonic() - start < timeout:
        try:
            if predicate():
                print(f"{label}: OK ({time.monotonic()-start:.1f}s)", flush=True)
                return
        except (OSError, http.client.HTTPException):
            pass
        time.sleep(1)
    raise RuntimeError(f"Timed out during {label}")


class Android:
    """Only an empty, explicitly selected AVD. The supplied debug APK must already be signed."""
    def __init__(self, serial):
        if not re.fullmatch(r"emulator-\d+", serial):
            raise ValueError("An isolated Android emulator serial is required")
        self.command = ["adb", "-s", serial]
        self.folder = f"/data/user/0/{PACKAGE}/files/fixture-{secrets.token_hex(8)}"
        self.installed = False

    def adb(self, *args, data=None, timeout=90):
        result = subprocess.run([*self.command, *args], input=data, capture_output=True,
                                check=True, timeout=timeout, creationflags=HIDDEN)
        return result.stdout.decode(errors="replace").strip()

    def shell(self, *args, data=None):
        return self.adb("shell", "-T", shlex.join(args), data=data)

    def setup(self, apk, phone, measure, defaults=False):
        if self.shell("getprop", "ro.kernel.qemu") != "1":
            raise RuntimeError("Refusing non-emulator target")
        if self.shell("getprop", "sys.boot_completed") != "1" or self.shell("am", "get-current-user") != "0":
            raise RuntimeError("The test AVD must be booted into its primary user")
        packages = self.shell("pm", "list", "packages", "-u", PACKAGE).splitlines()
        if "package:" + PACKAGE in packages:
            raise RuntimeError("Debug package already present, use a fresh emulator")
        sdk_home = Path(os.environ["ANDROID_HOME"])
        aapt = max((sdk_home / "build-tools").glob("*/aapt*"), key=lambda x: (x.parent.name, x.name))
        info = subprocess.check_output([aapt, "dump", "badging", apk], timeout=20).decode(errors="replace")
        if f"package: name='{PACKAGE}'" not in info or "application-debuggable" not in info:
            raise RuntimeError("Only the signed project debug APK can be installed")
        if "Success" not in self.adb("install", str(apk), timeout=180):
            raise RuntimeError("APK installation failed")
        self.installed = True
        sdk = int(self.shell("getprop", "ro.build.version.sdk"))
        print(f"Android API {sdk} disposable test install", flush=True)
        if sdk < 30:
            self.shell("pm", "grant", PACKAGE, "android.permission.WRITE_EXTERNAL_STORAGE")
        else:
            self.shell("appops", "set", PACKAGE, "MANAGE_EXTERNAL_STORAGE", "allow")
        if sdk >= 33:
            self.shell("pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
        if sdk >= 37:
            self.shell("pm", "grant", PACKAGE, "android.permission.ACCESS_LOCAL_NETWORK")
        self.shell("run-as", PACKAGE, "mkdir", "-p", "files", "shared_prefs")
        if measure:
            self.shell("run-as", PACKAGE, "touch", "files/power-fixture.tmp")
        self.shell("run-as", PACKAGE, "mkdir", "-p", self.folder + "/.stfolder")
        for name in ("cert.pem", "key.pem", "config.xml"):
            self.shell("run-as", PACKAGE, "sh", "-c", "umask 077; cat > files/" + name,
                       data=(phone.home / name).read_bytes())
        prefs = ET.Element("map")
        ET.SubElement(prefs, "string", name="localDeviceID").text = phone.device
        for key in ("smart_enabled", "run_on_wifi", "run_on_metered_wifi", "run_on_mobile_data"):
            ET.SubElement(prefs, "boolean", name=key, value="true")
        if not defaults:
            for key, value in (("smart_idle_seconds", "15"), ("smart_interval_minutes", "15"),
                               ("smart_debounce_seconds", "3")):
                ET.SubElement(prefs, "int", name=key, value=value)
        self.shell("run-as", PACKAGE, "sh", "-c",
                   f"cat > shared_prefs/{PACKAGE}_preferences.xml", data=ET.tostring(prefs))

    def start(self):
        self.shell("am", "start", "-n", LAUNCHER)

    def sleeping(self):
        names = self.shell("ps", "-A", "-o", "ARGS").splitlines()
        return any(name.strip() == PACKAGE for name in names) and not any(
            "libsyncthingnative.so" in name for name in names
        )

    def stop(self):
        if self.installed and "Success" not in self.adb("uninstall", PACKAGE):
            raise RuntimeError("Could not uninstall the temporary test APK")

    def hashes(self):
        rows = self.shell("run-as", PACKAGE, "sh", "-c",
                          f"cd {self.folder} && sha256sum *")
        return {row.split()[-1].removeprefix("./"): row.split()[0] for row in rows.splitlines()}

    def write(self, name, payload):
        # Some Windows ADB builds truncate stdin at byte 0x1a even with shell -T.
        self.shell("run-as", PACKAGE, "sh", "-c", f"base64 -d > {self.folder}/{name}",
                   data=base64.b64encode(payload))

    def rename(self, before, after):
        self.shell("run-as", PACKAGE, "mv", self.folder + "/" + before, self.folder + "/" + after)

    def delete(self, name):
        self.shell("run-as", PACKAGE, "rm", self.folder + "/" + name)


class Native(Android):
    """Exercise the packaged Go binary on an ADB-only AVD. This does not test the wrapper."""
    def __init__(self, serial):
        super().__init__(serial)
        self.tmp = "/data/local/tmp/noxfold-" + secrets.token_hex(10)
        self.folder = self.tmp + "/share"
        self.process = None
        self.reverse = None

    def shell(self, *args, data=None):
        if args[:2] == ("run-as", PACKAGE):
            args = args[2:]
        return super().shell(*args, data=data)

    def setup(self, apk, phone, measure, defaults=False):
        if self.shell("getprop", "ro.kernel.qemu") != "1":
            raise RuntimeError("Refusing non-emulator target")
        abi = self.shell("getprop", "ro.product.cpu.abi")
        if abi not in ("arm64-v8a", "x86_64"):
            raise RuntimeError("Unsupported debug ABI")
        print(f"Android native-only {abi}, no app scheduling", flush=True)
        self.shell("mkdir", "-m", "700", self.tmp)
        self.installed = True
        self.shell("mkdir", "-p", self.folder + "/.stfolder")
        binary = phone.home / "st-core"
        with zipfile.ZipFile(apk) as archive:
            binary.write_bytes(archive.read(f"lib/{abi}/libsyncthingnative.so"))
        self.adb("push", *(str(phone.home / name) for name in
                          ("cert.pem", "key.pem", "config.xml", "st-core")), self.tmp + "/")
        self.shell("chmod", "700", self.tmp + "/st-core")
        endpoint = "tcp:" + phone.other.listen.rsplit(":", 1)[1]
        self.adb("reverse", "--no-rebind", endpoint, endpoint)
        self.reverse = endpoint

    def start(self):
        command = (f"cd {self.tmp} && echo $$ > pid && export HOME={self.tmp} STMONITORED=yes && "
                   f"exec {self.tmp}/st-core serve --home {self.tmp} --no-restart --no-browser "
                   "--no-port-probing --no-upgrade --log-file=-")
        self.process = subprocess.Popen([*self.command, "shell", "-T", command],
                                        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                        stderr=subprocess.DEVNULL, creationflags=HIDDEN)

    def stop_core(self):
        if not self.process:
            return
        if self.process.poll() is None:
            command = (f"p=$(cat {self.tmp}/pid); "
                       f"test \"$(readlink /proc/$p/exe)\" = {self.tmp}/st-core && kill -INT $p")
            self.shell("sh", "-c", command)
        self.process.wait(timeout=30)
        self.process = None

    def stop(self):
        try:
            self.stop_core()
        finally:
            if self.reverse:
                self.adb("reverse", "--remove", self.reverse)
        if self.installed and re.fullmatch("/data/local/tmp/noxfold-[a-f0-9]{20}", self.tmp):
            self.shell("rm", "-rf", self.tmp)


def exercise(args):
    with tempfile.TemporaryDirectory(prefix="noxfold-test-") as directory, contextlib.ExitStack() as stack:
        root = Path(directory)
        mobile = (Native if args.native_only else Android)(args.emulator)
        with contextlib.ExitStack() as sockets:
            nas = FIXTURE["Peer"](root, "nas", args.binary, sockets)
            phone = FIXTURE["Peer"](root, "phone", args.binary, sockets)
            for peer, other in ((nas, phone), (phone, nas)):
                peer.pair(other)
                remote = peer.config.find(f"device[@id='{other.device}']/address")
                host = "127.0.0.1" if args.native_only else "10.0.2.2"
                remote.text = "dynamic" if peer is nas else nas.listen.replace("127.0.0.1", host)
                if peer is phone:
                    peer.config.find("folder").set("path", mobile.folder)
                    if not args.native_only:
                        # Keep the fixture's own rescan independent of the Android trigger.
                        peer.config.find("folder").set("rescanIntervalS", "3600")
                peer.config.write(peer.home / "config.xml", encoding="utf-8")
        stack.callback(nas.stop)
        stack.callback(mobile.stop)
        mobile.setup(args.apk, phone, args.measure, args.defaults)
        expected = {}

        def write(peer, name, payload):
            if peer is nas:
                (nas.folder / name).write_bytes(payload)
            else:
                mobile.write(name, payload)
            expected[name] = hashlib.sha256(payload).hexdigest()

        def verify(label, timeout=240):
            def matched():
                return (nas.confirmed(len(expected)) and FIXTURE["manifest"](nas.folder) == expected
                        and mobile.hashes() == expected)
            wait_for(f"{label} ({len(expected)} files, SHA-256)", matched, timeout)

        nas.start()
        for name, payload in (("empty", b""), ("one", b"hello"), ("two", secrets.token_bytes(8192))):
            write(mobile, name, payload)
        mobile.start()
        verify("upload")
        if not args.native_only:
            mobile.shell("input", "keyevent", "KEYCODE_HOME")
        write(nas, "three", b"from NAS")
        verify("download")
        mobile.rename("one", "rename1")
        expected["rename1"] = expected.pop("one")
        (nas.folder / "three").rename(nas.folder / "rename3")
        expected["rename3"] = expected.pop("three")
        verify("both rename")
        mobile.delete("empty")
        del expected["empty"]
        (nas.folder / "two").unlink()
        del expected["two"]
        verify("both delete")
        nas.stop()
        write(nas, "four", b"offline")
        write(mobile, "five", b"queued")
        nas.start()
        verify("reconnect")
        if args.native_only:
            mobile.stop_core()
            write(nas, "six", b"remote only")
            wait_for("remote index", lambda: nas.indexed(len(expected)))
            mobile.start()
            verify("native restart, remote-only change")
            return
        def asleep():
            link = nas.request("system/connections")["connections"][phone.device]
            return not link["connected"] and mobile.sleeping()

        wait_for("core sleeping", asleep, 420)
        if args.burst:
            # This folder was just created by setup. Never overwrite any existing names.
            mobile.shell("run-as", PACKAGE, "sh", "-c",
                         f'set -Ce; cd {mobile.folder}; i=0; while [ "$i" -lt 300 ]; do '
                         'printf "burst-%s" "$i" > "burst-$i"; i=$((i+1)); done')
            for i in range(300):
                name = f"burst-{i}"
                expected[name] = hashlib.sha256(name.encode()).hexdigest()
            verify("batch of 300")
            write(mobile, "burst-0", b"rewrite")
            verify("same-size overwrite")
        write(mobile, "wake", b"phone only during sleep")
        verify("local wake from background")
        wait_for("sleep after local wake", asleep, 420)
        if args.periodic:
            write(nas, "six", b"remote only")
            minutes = 30 if args.defaults else 15
            # Only query the independent host during the quiet period. Do not
            # force a job, change the device clock or touch the app's checkpoint.
            wait_for(f"{minutes} min scheduled connection", lambda: nas.request(
                "system/connections")["connections"][phone.device]["connected"], minutes * 60 + 600)
            verify("remote-only download")
            wait_for("sleep after scheduled check", asleep, 420)
        if args.measure:
            subprocess.run([sys.executable, Path(__file__).with_name("short-avd-power.py"),
                            "--serial", args.emulator], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--binary", required=True, type=lambda path: Path(path).resolve(strict=True))
    parser.add_argument("--emulator", required=True, help="empty disposable AVD serial, e.g. emulator-5582")
    parser.add_argument("--apk", required=True, type=lambda path: Path(path).resolve(strict=True),
                        help="signed project debug APK")
    parser.add_argument("--periodic", action="store_true", help="wait for Android to check the peer")
    parser.add_argument("--defaults", action="store_true", help="use real defaults including 30 min checks")
    parser.add_argument("--burst", action="store_true", help="send 300 files after the first sleep")
    parser.add_argument("--measure", action="store_true", help="also run the short ADB comparison")
    parser.add_argument("--native-only", action="store_true",
                        help="test the packaged binary on a disposable ADB-only emulator")
    args = parser.parse_args()
    if args.native_only and (args.periodic or args.measure or args.defaults or args.burst):
        parser.error("Android app mode is required to test scheduling or energy")
    exercise(args)
