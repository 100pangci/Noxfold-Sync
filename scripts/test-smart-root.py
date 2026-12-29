#!/usr/bin/env python3
"""Isolated, *already authorized* Android shell + Windows/Linux peer. Native core only.

For the operator of a disposable ARM64 test device with a previously verified, permanent
Magisk shell allow rule, Enforcing SELinux and no other workload. Never run to request su.
No app data, app UID, storage permissions or persistent Android settings are used.

    python scripts/test-smart-root.py --transport <ID> --isolated-preauthorized-shell

Requires the locally built Android ARM64 core and build/test-peer.exe. During the test keep
ADB attached. Stop with Ctrl+C and wait for the cleanup report before disconnecting.
"""
import argparse
from contextlib import ExitStack
import copy
import hashlib
import http.client
import os
from pathlib import Path
import queue
import re
import runpy
import secrets
import shlex
import subprocess
import tempfile
import threading
import xml.etree.ElementTree as ET


REPO = Path(__file__).resolve().parents[1]
BASE = runpy.run_path(str(Path(__file__).with_name("test-smart-peers.py")))
CORE = REPO / "app/src/main/jniLibs/arm64-v8a/libsyncthingnative.so"
HIDDEN = getattr(subprocess, "CREATE_NO_WINDOW", 0)
FOLDERS = {"root": BASE["FOLDER"], "plain": "ordinary-fixture"}
INITIAL = {"root": {"empty": b"", "first": b"root-first"}, "plain": {"ordinary": b"shell-first"}}
INCOMING = {name: {**files, "from-peer": b"peer-only"} for name, files in INITIAL.items()}
EDITED = {"root": {"renamed": b"root-changed", "from-peer": b"peer-only"},
          "plain": {"ordinary": b"shell-first"}}
RECOVERED = {"root": {**EDITED["root"], "queued": b"while-offline"},
             "plain": {**EDITED["plain"], "new": b"nas-offline"}}
STAGES = (INITIAL, INCOMING, EDITED, RECOVERED)


def hashes(data):
    return {name: hashlib.sha256(payload).hexdigest() for name, payload in data.items()}


def sentinel(path, token):
    if not re.fullmatch("[0-9a-f]{32}", token) or path != "/data/local/tmp/noxfold-" + token:
        raise ValueError("Unexpected fixture location")
    return (f'[ ! -L {path} ] && [ -d {path} ] && [ "$(readlink -f {path})" = {path} ] '
            f'&& [ ! -L {path}/.fixture ] && [ "$(cat {path}/.fixture)" = {token} ]')


def check_files(snapshot):
    commands = []
    for folder, files in snapshot.items():
        commands.append(f"count_files {folder} {len(files)}")
        for name, digest in hashes(files).items():
            if not re.fullmatch("[a-z-]+", name):
                raise ValueError("Unexpected fixture name")
            commands.append(f"matches {folder}/{name} {digest}")
    return " && ".join(commands)


def supervisor(path, token, inputs):
    """The one preauthorized shell supervises exactly one child. No dynamic command evaluation."""
    guard = sentinel(path, token)
    cases = "\n".join(
        f"check{i}) if {check_files(stage)}; then say MATCH; else say WAIT; fi ;;"
        for i, stage in enumerate(STAGES)
    )
    checks = "\n".join(f"matches {name} {digest} || exit 21" for name, digest in inputs.items())
    return r"""
set -u
PATH=/system/bin
export PATH
umask 077
say() { echo "FIXTURE $*"; }
[ "$(id -u)" = 0 ] && [ "$(getenforce)" = Enforcing ] || exit 20
@GUARD@ || exit 20
cd @BASE@ || exit 20
bin=@BASE@/libsyncthingnative.so
matches() {
    [ -f "$1" ] && [ ! -L "$1" ] && [ "$(sha256sum "$1" | cut -d ' ' -f 1)" = "$2" ]
}
count_files() {
    [ -d "$1/.stfolder" ] && [ ! -L "$1" ] || return 1
    n=0
    for item in "$1"/* "$1"/.[!.]* "$1"/..?*; do
        [ ! -L "$item" ] || return 1
        [ -e "$item" ] || continue
        [ "$item" = "$1/.stfolder" ] && continue
        [ -f "$item" ] || return 1
        n=$((n + 1))
    done
    [ "$n" = "$2" ]
}
@CHECKS@
pid=
owned_child() {
    [ -n "$pid" ] && [ "$(readlink "/proc/$pid/exe")" = "$bin" ] &&
    grep -qE "^PPid:[[:space:]]+$$[[:space:]]*$" "/proc/$pid/status"
}
exact_child() {
    owned_child &&
    grep -qE '^Uid:[[:space:]]+0[[:space:]]+0[[:space:]]+0[[:space:]]+0[[:space:]]*$' "/proc/$pid/status"
}
finish() {
    trap - EXIT HUP TERM INT PIPE
    result=0
    if [ -n "$pid" ]; then
        if owned_child; then
            kill -TERM "$pid"
            i=0
            while owned_child && [ "$i" -lt 20 ]; do sleep 1; i=$((i + 1)); done
            if owned_child; then
                kill -KILL "$pid"
                result=1
            fi
        else
            result=1
        fi
        # A changed executable or parent can never authorize a wider kill or deletion.
        if [ -e "/proc/$pid" ] && ! grep -q '^State:[[:space:]]*Z' "/proc/$pid/status"; then
            sleep 1
            if [ -e "/proc/$pid" ] && ! grep -q '^State:[[:space:]]*Z' "/proc/$pid/status"; then
                exit 32
            fi
        fi
        wait "$pid" || result=1
        [ ! -e "/proc/$pid" ] || exit 32
    else
        result=1
    fi
    [ "$(getenforce)" = Enforcing ] || result=1
    cd / || exit 30
    @GUARD@ || exit 30
    # Only the two newly created root-owned subdirectories. The shell removes its own files.
    rm -rf @BASE@/home @BASE@/root || exit 30
    if [ "$result" = 0 ]; then say EXITED; fi
    exit "$result"
}
[ ! -e home ] && [ ! -e root ] && [ ! -L home ] && [ ! -L root ] || exit 22
[ -n "$(readlink /proc/$$/exe)" ] && grep -q '^PPid:' /proc/$$/status || exit 22
trap finish EXIT
trap 'exit 31' HUP INT TERM PIPE
mkdir home root root/.stfolder || exit 23
[ "$(stat -c '%u:%a' root)" = "0:700" ] || exit 23
cp cert.pem key.pem config.xml home/ || exit 23
printf %s root-first > root/first || exit 23
: > root/empty
env -i PATH=/system/bin HOME=@BASE@/home TMPDIR=@BASE@/home STMONITORED=yes STNOUPGRADE=1 \
    "$bin" serve --home @BASE@/home --no-restart --no-upgrade --no-port-probing \
    --no-browser --log-file=- </dev/null >/dev/null 2>&1 &
pid=$!
i=0
while ! exact_child && [ "$i" -lt 5 ]; do sleep 1; i=$((i + 1)); done
exact_child || exit 24
say "READY $pid 0"
while IFS= read -r -t 180 action; do
    exact_child || exit 25
    case "$action" in
        @CASES@
        edit)
            mv root/first root/renamed && rm root/empty &&
                printf %s root-changed > root/renamed || exit 26
            say EDITED ;;
        queue)
            printf %s while-offline > root/queued || exit 26
            say QUEUED ;;
        quit) exit 0 ;;
        *) exit 27 ;;
    esac
done
exit 28
""".replace("@GUARD@", guard).replace("@BASE@", path).replace("@CHECKS@", checks).replace("@CASES@", cases)


class Device:
    def __init__(self, args):
        self.adb = [args.adb, "-t", str(args.transport)]
        self.token = secrets.token_hex(16)
        self.path = "/data/local/tmp/noxfold-" + self.token
        self.guard = sentinel(self.path, self.token)
        self.messages = queue.Queue()

    def run(self, *args):
        p = subprocess.run([*self.adb, *args], capture_output=True, timeout=60, creationflags=HIDDEN)
        if p.returncode:
            raise RuntimeError("ADB fixture operation failed: " + args[0])
        return p.stdout.decode(errors="replace").strip()

    def shell(self, script):
        return self.run("shell", "-T", script)

    def setup(self, cleanup, phone, endpoint):
        if self.shell("id -u; getprop ro.product.cpu.abi; getenforce").splitlines() != [
                "2000", "arm64-v8a", "Enforcing"]:
            raise RuntimeError("Expected a normal ADB shell on an Enforcing ARM64 test device")
        base = self.path
        self.shell(f"umask 077; mkdir {base} && cd {base} && echo {self.token} > .fixture")
        cleanup.callback(self.remove)
        self.shell(f"{self.guard} && cd {base} && umask 077 && mkdir plain plain/.stfolder "
                   "&& printf %s shell-first > plain/ordinary")
        inputs = {}
        for file in (CORE, phone.home / "cert.pem", phone.home / "key.pem", phone.home / "config.xml"):
            inputs[file.name] = hashlib.sha256(file.read_bytes()).hexdigest()
            self.run("push", str(file), base + "/" + file.name)
        self.shell(f"{self.guard} && chmod 700 {base}/libsyncthingnative.so")
        self.run("reverse", "--no-rebind", endpoint, endpoint)
        cleanup.callback(self.unreverse, endpoint)
        script = supervisor(base, self.token, inputs)
        # No su probe, daemon, repeated requests, production binary or package management.
        self.proc = subprocess.Popen([*self.adb, "shell", "-T", shlex.join(["su", "-c", script])],
                                     stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     stderr=subprocess.DEVNULL, creationflags=HIDDEN)
        cleanup.callback(self.stop)
        threading.Thread(target=self.read, daemon=True).start()
        ready = self.get(20)
        if not re.fullmatch(r"READY [1-9][0-9]* 0", ready):
            raise RuntimeError("Native child UID or executable verification failed")
        self.shell(f"{self.guard} && cd {base} && test -r plain/ordinary && test ! -r root/first")
        print("Verified child PID, parent, executable, UID 0 and shell access boundary", flush=True)

    def read(self):
        try:
            for line in self.proc.stdout:
                if line.startswith(b"FIXTURE "):
                    self.messages.put(line[8:].decode(errors="replace").strip())
        finally:
            self.messages.put(None)

    def get(self, timeout):
        try:
            msg = self.messages.get(timeout=timeout)
        except queue.Empty:
            raise RuntimeError("Supervisor timed out") from None
        if msg is None:
            raise RuntimeError("Supervisor exited unexpectedly")
        return msg

    def exchange(self, op, timeout=10):
        self.proc.stdin.write((op + "\n").encode())
        self.proc.stdin.flush()
        return self.get(timeout)

    def stop(self):
        try:
            code = self.proc.poll()
            if code is not None:
                raise RuntimeError(f"Supervisor stopped early with status {code}")
            if self.exchange("quit", 35) != "EXITED":
                raise RuntimeError("Could not verify a normal native exit")
        finally:
            try:
                self.proc.stdin.close()
            finally:
                self.proc.wait(timeout=45)
                self.proc.stdout.close()
        if self.proc.returncode:
            raise RuntimeError("Supervisor cleanup failed")
        print("Native TERM, exit 0 and PID retirement verified", flush=True)

    def unreverse(self, endpoint):
        rows = self.run("reverse", "--list").splitlines()
        if any(line.split()[-2:] == [endpoint, endpoint] for line in rows):
            self.run("reverse", "--remove", endpoint)
        if any(line.split()[-2:] == [endpoint, endpoint]
               for line in self.run("reverse", "--list").splitlines()):
            raise RuntimeError("Fixture mapping still present")

    def remove(self):
        # Do not delete a live core's workspace on an incomplete or interrupted shutdown.
        base = self.path
        self.shell(f"{self.guard} && test ! -e {base}/home && test ! -e {base}/root "
                   f"&& rm -rf {base} && test ! -e {base} && test \"$(getenforce)\" = Enforcing")
        print("Isolated device directory removed, SELinux still Enforcing", flush=True)


def isolated_pair(phone, nas, device):
    for peer, other in ((nas, phone), (phone, nas)):
        peer.pair(other)
        config = peer.config
        options = config.find("options")
        for extra in options.findall("listenAddress")[1:]:
            options.remove(extra)
        if not re.fullmatch(r"tcp://127[.]0[.]0[.]1:[0-9]+", options.findtext("listenAddress", "")):
            raise RuntimeError("Fixture requires a single loopback listener")
        share = config.find("folder")
        share.set("ignorePerms", "true")
        regular = copy.deepcopy(share)
        regular.attrib.update(id=FOLDERS["plain"], label=FOLDERS["plain"])
        if peer is phone:
            # No privileged REST or GUI endpoint. Only the generated peer can exchange files.
            config.find("gui").set("enabled", "false")
            share.set("path", device.path + "/root")
            regular.set("path", device.path + "/plain")
        else:
            config.find(f"device[@id='{other.device}']/address").text = "dynamic"
            normal = peer.home / "ordinary"
            normal.mkdir()
            regular.set("path", str(normal))
        config.getroot().append(regular)
        config.write(peer.home / "config.xml", encoding="utf-8")
    # Require authentication even on the host loopback GUI. REST uses the generated API key.
    quiet = {k: v for k, v in BASE["QUIET"].items() if k != "stdin"}
    subprocess.run([nas.binary, "generate", "--home", nas.home, "--no-port-probing",
                    "--gui-user=test", "--gui-password=-"], cwd=nas.home, check=True, timeout=30,
                   input=secrets.token_hex(24).encode() + b"\n", **quiet)
    verified = ET.parse(nas.home / "config.xml")
    if not verified.findtext("gui/password") or verified.findtext("gui/apikey") != nas.key:
        raise RuntimeError("Host fixture isolation failure")


def confirm(nas, device, index):
    expected = STAGES[index]
    paths = {"root": nas.folder, "plain": nas.home / "ordinary"}

    def check():
        if not nas.confirmed(len(expected["root"])):
            return False
        for name, folder in FOLDERS.items():
            local = nas.request("db/status", folder=folder)
            remote = nas.request("db/completion", folder=folder, device=nas.other.device)
            if (local["state"] != "idle" or local["error"] or local["errors"] or
                    local["localFiles"] != len(expected[name]) or
                    any(local[k] for k in ("needTotalItems", "needBytes", "needDeletes")) or
                    remote["remoteState"] != "valid" or
                    any(remote[k] for k in ("needItems", "needBytes", "needDeletes")) or
                    (local["remoteSequence"] or {}).get(nas.other.device) != remote["sequence"] or
                    BASE["manifest"](paths[name]) != hashes(expected[name])):
                return False
        return device.exchange(f"check{index}") == "MATCH"

    BASE["wait_for"](f"stage {index}", check)
    summary = {f"{folder}/{k}": v for folder, data in expected.items() for k, v in hashes(data).items()}
    print(f"Stage {index} files={len(summary)} manifest_sha256={BASE['digest'](summary)}", flush=True)


def exercise(args):
    device = Device(args)
    with tempfile.TemporaryDirectory(prefix="noxfold-native-") as tmp, ExitStack() as cleanup:
        root = Path(tmp)
        with ExitStack() as ports:
            nas = BASE["Peer"](root, "nas", args.binary, ports)
            phone = BASE["Peer"](root, "mobile", args.binary, ports)
            if nas.device == phone.device:
                raise RuntimeError("Duplicate identity")
            isolated_pair(phone, nas, device)
        cleanup.callback(nas.stop)
        nas.start()
        device.setup(cleanup, phone, "tcp:" + nas.listen.rsplit(":", 1)[1])
        confirm(nas, device, 0)
        for path in (nas.folder, nas.home / "ordinary"):
            (path / "from-peer").write_bytes(b"peer-only")
        confirm(nas, device, 1)
        (nas.home / "ordinary" / "from-peer").unlink()
        if device.exchange("edit") != "EDITED":
            raise RuntimeError("Synthetic edit failed")
        confirm(nas, device, 2)
        nas.stop()
        if device.exchange("queue") != "QUEUED":
            raise RuntimeError("Offline write failed")
        (nas.home / "ordinary" / "new").write_bytes(b"nas-offline")
        nas.start()
        confirm(nas, device, 3)
    print("Host exited, temporary homes and reverse removed", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--transport", type=int, required=True)
    parser.add_argument("--isolated-preauthorized-shell", action="store_true", required=True)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--binary", type=Path, default=REPO / "build/test-peer.exe")
    args = parser.parse_args()
    if args.transport <= 0 or not CORE.is_file() or CORE.is_symlink() or not args.binary.is_file():
        parser.error("Select the isolated transport and build both cores first")
    args.binary = args.binary.resolve(strict=True)
    try:
        exercise(args)
    except (RuntimeError, OSError, subprocess.TimeoutExpired, http.client.HTTPException) as exc:
        reason = str(exc) if type(exc) is RuntimeError else type(exc).__name__
        parser.exit(1, f"Fixture failed ({reason}). Verify cleanup before retrying.\n")
