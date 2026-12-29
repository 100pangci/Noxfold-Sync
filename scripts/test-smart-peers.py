#!/usr/bin/env python3
"""Loopback-only Syncthing v2 peer fixture. No Android app or user profile is touched.

Run with Python 3.10+ and the repository version of the host Syncthing executable:
    python scripts/test-smart-peers.py --binary build/test-peer.exe

Create that executable from the pinned Go submodule in its own directory with:
    go run build.go -no-upgrade build syncthing
Pass its full path to --binary if it is not in build/. All output is synthetic.
"""
import argparse
from contextlib import ExitStack
import copy
from datetime import datetime
import hashlib
import http.client
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import time
from urllib.parse import urlencode
import xml.etree.ElementTree as ET


FOLDER = "smart-fixture"
LOOPBACK = "127.0.0.1"
TIMEOUT_S = 90
# Explicit homes and generated API keys only. Disable host proxy and ST* overrides.
ENV = {k: v for k, v in os.environ.items()
       if not k.upper().startswith("ST") and not k.upper().endswith("_PROXY")}
# Run the core directly so even an interrupted test can stop exactly its own processes.
ENV.update(STMONITORED="yes", STNOUPGRADE="1")
QUIET = dict(stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
             stderr=subprocess.DEVNULL, env=ENV,
             creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))


def wait_for(stage, predicate):
    deadline = time.monotonic() + TIMEOUT_S
    while time.monotonic() < deadline:
        try:
            if predicate():
                return
        except (OSError, http.client.HTTPException):
            pass
        time.sleep(0.5)
    raise TimeoutError(f"{stage} did not converge within {TIMEOUT_S}s")


def reserve(sockets):
    sock = sockets.enter_context(socket.socket())
    sock.bind((LOOPBACK, 0))
    return sock.getsockname()[1]


def manifest(folder):
    paths = (p for p in folder.rglob("*") if p.is_file())
    return {p.relative_to(folder).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in paths if ".stfolder" not in p.relative_to(folder).parts}


def digest(entries):
    return hashlib.sha256(json.dumps(entries, sort_keys=True).encode()).hexdigest()


class Peer:
    def __init__(self, root, label, binary, sockets):
        self.binary = binary
        self.home = root / label
        self.home.mkdir()
        self.folder = self.home / "fixture"
        self.folder.mkdir()
        self.gui = reserve(sockets)
        self.listen = f"tcp://{LOOPBACK}:{reserve(sockets)}"
        self.process = None
        subprocess.run([binary, "generate", "--home", self.home, "--no-port-probing"],
                       cwd=self.home, check=True, timeout=30, **QUIET)
        self.config = ET.parse(self.home / "config.xml")
        self.device = self.config.find("device").attrib["id"]
        self.key = self.config.findtext("gui/apikey")
        if not self.device or not self.key:
            raise RuntimeError("Missing generated identity")

    def pair(self, other):
        self.other = other
        config = self.config.getroot()
        for old in config.findall("folder"):
            config.remove(old)
        config.find("gui/address").text = f"{LOOPBACK}:{self.gui}"
        config.find("gui").set("tls", "false")
        options = dict(listenAddress=self.listen, reconnectionIntervalS="5",
                       urAccepted="-1", autoUpgradeIntervalH="0", stunKeepaliveStartS="0")
        for name in ("globalAnnounceEnabled", "localAnnounceEnabled", "relaysEnabled",
                     "natEnabled", "startBrowser", "crashReportingEnabled", "announceLANAddresses"):
            options[name] = "false"
        for name, value in options.items():
            config.find("options/" + name).text = value

        device = ET.SubElement(config, "device", id=other.device, name="test-peer")
        ET.SubElement(device, "address").text = other.listen
        folder = copy.deepcopy(config.find("defaults/folder"))
        folder.attrib.update(id=FOLDER, label=FOLDER, path=str(self.folder), type="sendreceive",
                             rescanIntervalS="30", fsWatcherEnabled="true", fsWatcherDelayS="1")
        for old in folder.findall("device"):
            folder.remove(old)
        for device_id in (self.device, other.device):
            ET.SubElement(folder, "device", id=device_id)
        config.append(folder)
        self.config.write(self.home / "config.xml", encoding="utf-8")

    def request(self, path, method="GET", **query):
        if self.process is None or self.process.poll() is not None:
            raise RuntimeError("Fixture core stopped unexpectedly")
        conn = http.client.HTTPConnection(LOOPBACK, self.gui, timeout=4)
        try:
            suffix = "?" + urlencode(query) if query else ""
            conn.request(method, "/rest/" + path + suffix, headers={"X-API-Key": self.key})
            response = conn.getresponse()
            if response.status != 200:
                raise OSError(f"REST {path} returned {response.status}")
            body = response.read()
            if method == "GET":
                return json.loads(body)
        finally:
            conn.close()

    def start(self):
        if self.process is not None:
            raise RuntimeError("Duplicate fixture core")
        self.process = subprocess.Popen(
            [self.binary, "serve", "--home", self.home, "--no-browser", "--no-upgrade",
             "--no-restart", "--no-port-probing", "--log-file=-"], cwd=self.home, **QUIET)
        wait_for("API startup", lambda: self.request("system/status")["myID"] == self.device)

    def stop(self):
        if self.process is None:
            return
        try:
            if self.process.poll() is None:
                try:
                    self.request("system/shutdown", method="POST")
                except (OSError, http.client.HTTPException):
                    pass
                self.process.wait(timeout=15)
        finally:
            if self.process.poll() is None:
                self.process.kill()
                self.process.wait(timeout=10)
            self.process = None

    def indexed(self, size):
        status = self.request("db/status", folder=FOLDER)
        return (status["state"] == "idle" and status["localFiles"] == size and
                status["error"] == "" and status["errors"] == 0 and
                all(status[k] == 0 for k in ("needTotalItems", "needDeletes", "needBytes")))

    def confirmed(self, size):
        connections = self.request("system/connections")["connections"]
        if not connections.get(self.other.device, {}).get("connected") or not self.indexed(size):
            return False
        peer = self.request("db/completion", folder=FOLDER, device=self.other.device)
        link = connections[self.other.device]
        connected_at = (link.get("primary") or link)["startedAt"]
        observed = self.request("db/status", folder=FOLDER)["remoteSequence"]
        scanned = self.request("stats/folder")[FOLDER]["lastScan"]
        started = self.request("system/status")["startTime"]

        def instant(value):
            # The Go stats API uses second precision, the status API can include fractions.
            return datetime.fromisoformat(value.replace("Z", "+00:00")).replace(microsecond=0)

        return (peer["remoteState"] == "valid" and not link["paused"] and connected_at and
                not connected_at.startswith("0001-") and instant(scanned) >= instant(started) and
                observed.get(self.other.device) == peer["sequence"] >= 0 and
                all(peer[k] == 0 for k in ("needItems", "needDeletes", "needBytes")))


def run(binary, root):
    started = time.monotonic()
    expected = {}
    with ExitStack() as cleanup:
        with ExitStack() as sockets:
            local = Peer(root, "local", binary, sockets)
            nas = Peer(root, "nas", binary, sockets)
            if local.device == nas.device:
                raise RuntimeError("Identities must be distinct")
            for peer, other in ((local, nas), (nas, local)):
                peer.pair(other)
                cleanup.callback(peer.stop)

        def add(peer, name, data):
            path = peer.folder / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
            expected[name] = hashlib.sha256(data).hexdigest()

        def check(stage):
            wait_for(stage, lambda: all(
                peer.confirmed(len(expected)) and manifest(peer.folder) == expected
                for peer in (local, nas)))
            print(f"{time.monotonic()-started:.1f}s {stage} files={len(expected)} "
                  f"manifest_sha256={digest(expected)}", flush=True)

        for i in range(300):
            add(local, f"camera/{i:03}.bin", hashlib.sha256(str(i).encode()).digest() * 32)
        add(local, "empty.bin", b"")
        nas.start()
        local.start()
        check("local-to-peer")

        # A host restart models a later wake. It does not exercise Android jobs or Doze.
        local.stop()
        add(nas, "remote-only.bin", b"peer-only")
        wait_for("remote index", lambda: nas.indexed(len(expected)))
        local.start()
        check("peer-only-after-restart")

        for peer, old, new, deleted in (
            (local, "camera/000.bin", "camera/local.bin", "empty.bin"),
            (nas, "remote-only.bin", "remote-renamed.bin", "camera/001.bin"),
        ):
            (peer.folder / old).rename(peer.folder / new)
            expected[new] = expected.pop(old)
            (peer.folder / deleted).unlink()
            del expected[deleted]
            check("local-rename-delete" if peer is local else "peer-rename-delete")

        nas.stop()
        add(local, "camera/new.bin", b"while offline")
        wait_for("offline local index", lambda: local.indexed(len(expected)))
        nas.start()
        check("offline-reconnect")
    print("Both isolated processes stopped.", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--binary", required=True, type=Path)
    args = parser.parse_args()
    binary = args.binary.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="noxfold-fixture-") as tmp:
        version = subprocess.check_output([binary, "version"], env=ENV, text=True, cwd=tmp,
                                          timeout=15).split()[1]
        print(f"Syncthing {version} / two host cores / loopback", flush=True)
        run(binary, Path(tmp))
    print("Temporary homes removed.", flush=True)


if __name__ == "__main__":
    main()
