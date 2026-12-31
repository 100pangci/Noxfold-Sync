#!/usr/bin/env python3
"""Read-only ADB sampler. See docs/smart-sync-power.md for the controlled workload."""
import argparse
import csv
import json
import math
import os
from pathlib import Path
import re
import statistics
import subprocess
import time
from collections import Counter

PACKAGE = "com.github.ywpc05.syncthingfork"
CASES = {"idle", "burst", "continuous", "remote", "offline", "wifi", "slow", "initial"}
DEFAULTS = {
    "smart_enabled": False, "run_on_time_schedule": False,
    "sync_duration_minutes": 5, "sleep_interval_minutes": 60,
    "smart_debounce_seconds": 15, "smart_idle_seconds": 60,
    "smart_interval_minutes": 30, "smart_offline_minutes": 2, "smart_min_battery": 20,
    "smart_on_wifi": True, "smart_allow_charging": True, "btnStateForceStartStop": 0,
}
LOG = re.compile(r"^(\d+\.\d+)\s+\d+\s+\d+\s+I\s+(SmartSync|SafBridge)\s*:\s*(.*)$")
# Reject unrecognized messages before persisting anything. In particular, SAF errors can contain URIs.
METRIC = re.compile(
    r"start(?: gen=\d+)?|ready ms=\d+|exit(?: code=-?\d+)?|(?:lock|multicast) (?:acquired|released)"
    r"|firstIndexed ms=\d+ files=\d+"
    r"|milestone name=(?:firstProbe|handshake|index|available|candidate|final) ms=\d+"
    r"|job|scan scope=(?:folder|sub)|probe begin"
    r"|probe state=(?:EMPTY|ACTIVE|WAITING|OFFLINE|PARTIAL|COMPLETE|FAILED) files=\d+"
    r"|finish reason=(?:SUCCESS|PARTIAL|OFFLINE|BLOCKED|FAILED|CANCELLED) gen=\d+"
    r"|watch count=\d+ periodic=true limited=(?:true|false)|metrics full=\d+ scoped=\d+ hashes=\d+"
)


def duration(text):
    match = re.fullmatch(r"([1-9]\d*)([smh]?)", text)
    if not match:
        raise argparse.ArgumentTypeError("Use a positive duration, e.g. 30m or 24h")
    return int(match[1]) * {"": 1, "s": 1, "m": 60, "h": 3600}[match[2]]


def parse_settings(xml):
    if "<map" not in xml:
        return None
    result = {}
    for key, default in DEFAULTS.items():
        m = re.search(r'name="' + key + r'"(?:\s+value="|>)(true|false|\d+)(?=[<"])', xml)
        result[key] = default if not m else (
            m[1] == "true" if isinstance(default, bool) else int(m[1])
        )
    return result


def parse_logs(raw, since, until):
    if raw is None:
        return None
    events = []
    for line in raw.splitlines():
        match = LOG.fullmatch(line.strip())
        if match and since <= float(match[1]) < until and METRIC.fullmatch(match[3]):
            events.append([float(match[1]), match[3]])
    return events


def extract(pattern, raw, convert=int):
    match = re.search(pattern, raw or "", re.M)
    return convert(match[1]) if match else None


def battery(raw):
    level = extract(r"^\s*level:\s*(\d+)", raw)
    scale = extract(r"^\s*scale:\s*(\d+)", raw)
    sources = re.findall(r"^\s*\w+ powered:\s*(true|false)", raw, re.M)
    return {
        "level_pct": 100 * level / scale if scale and level is not None else None,
        "powered": "true" in sources if sources else None,
        "charge_uah": extract(r"^\s*Charge counter:\s*([1-9]\d*)", raw),
        "temperature_deci_c": extract(r"^\s*temperature:\s*(\d+)", raw),
    }


def parse_batterystats(raw, uid):
    """Only app UID estimates. Never attribute unrelated UID 0 work to the core."""
    user, app = divmod(uid, 100000)
    label = rf"(?:{uid}|u{user}a{app-10000})"
    mah = extract(r"^\s*Uid " + label + r":\s*([\d.]+)", raw, float)
    section = extract(r"^  " + label + r":\s*\n((?:    .*\n)*)", raw, str)
    locks = re.findall(r"Wake lock .*?: ((?:\d+(?:ms|[dhms])\s*)+)partial \((\d+) times?\)", section or "")
    milliseconds = {"d": 86400000, "h": 3600000, "m": 60000, "s": 1000, "ms": 1}
    hold = sum(int(num) * milliseconds[unit] for dur, _ in locks
               for num, unit in re.findall(r"(\d+)(ms|[dhms])", dur))
    return {
        "uid_mah": mah,
        "partial_ms": hold if locks else None,
        "partial_count": sum(int(count) for _, count in locks) if locks else None,
    }


def processes(raw, pkg, uid):
    """Identify the exact APK's native executable, including a su-launched serve process."""
    binary = re.compile(r"/data/app/(?:[^/]+/)?" + re.escape(pkg)
                        + r"-[^/]+/lib/[^/]+/libsyncthingnative\.so\s+serve(?:\s|$)")
    for line in (raw or "").splitlines():
        fields = line.split(None, 3)
        if len(fields) != 4 or not fields[0].isdigit() or not fields[1].isdigit():
            continue
        owner, pid, cpu, args = fields
        args = args.rstrip()
        if args == pkg and int(owner) == uid:
            role = "wrapper"
        elif uid != 0 and int(owner) == uid and re.fullmatch(
                r"libsyncthingnative\.so(?:\s+serve(?:\s+.*)?)?", args):
            # Android 17 can redact ARGS to the basename. UID 0 is shared by
            # unrelated processes, so a root core still needs the full APK path.
            role = "native"
        elif int(owner) in (0, uid) and binary.match(args):
            role = "root" if int(owner) == 0 else "native"
        else:
            continue
        parts = cpu.split(":")
        total = (sum(int(n) * 60**i for i, n in enumerate(reversed(parts)))
                 if all(n.isdigit() for n in parts) else None)
        yield role, int(pid), total


class Device:
    def __init__(self, args):
        self.command = [args.adb] + (["-s", args.serial] if args.serial else []) + ["shell"]
        self.pkg = args.package
        self.api = int(self.shell("getprop ro.build.version.sdk"))
        packages = self.shell(f"pm list packages -U {self.pkg}")
        self.uid = extract(r"^package:" + re.escape(self.pkg) + r"\s+uid:(\d+)", packages)
        if not self.uid:
            raise ValueError("Target package unavailable. Select exactly one isolated device and installed APK.")

    def shell(self, command, required=True):
        try:
            result = subprocess.run([*self.command, command], capture_output=True,
                                    timeout=45, encoding="utf-8", errors="replace")
            if result.returncode == 0:
                return result.stdout.strip()
        except (OSError, subprocess.TimeoutExpired):
            pass
        if required:
            raise ValueError("ADB unavailable. Reconnect to the same test device and use --resume.")
        return None

    def metadata(self):
        # Whitelist the exact keys on the device. The preferences file can contain credentials.
        keys = "|".join(DEFAULTS)
        prefs = self.shell(
            f"""run-as {self.pkg} grep -E '<map|name="({keys})"' """
            f"shared_prefs/{self.pkg}_preferences.xml", False)
        package = self.shell(f"dumpsys package {self.pkg} | grep -m 1 versionName=")
        return {
            "api": self.api,
            "version": extract(r"versionName=([0-9.]+)", package, str),
            "boot": extract(r"(\d+)", self.shell("settings get global boot_count")),
            "debug": self.pkg.endswith(".debug"), "settings": parse_settings(prefs or ""),
        }

    def sample(self, previous, target):
        raw = self.shell("cat /proc/uptime; date +%s; dumpsys battery")
        up, epoch, info = raw.split("\n", 2)
        uptime, end = float(up.split()[0]), int(epoch)
        record = {"uptime": uptime, "epoch": end, **battery(info), "processes": []}
        if not previous or uptime >= target:
            stats = self.shell(f"dumpsys batterystats --charged {self.pkg}", False)
            record.update(parse_batterystats(stats, self.uid))
        # Limit output on-device, including the redacted form only for the target UID.
        names = (re.escape(self.pkg) + rf"|^[[:space:]]*{self.uid}[[:space:]]+[0-9]+"
                 r"[[:space:]]+[0-9:]+[[:space:]]+libsyncthingnative[.]so"
                 r"([[:space:]]+serve([[:space:]]+.*)?)?[[:space:]]*$")
        ps = self.shell(f"ps -A -w -o UID,PID,TIME,ARGS | grep -E '{names}'", False)
        record["ps_available"] = bool(ps)
        wrapper = None
        for role, pid, cpu in processes(ps, self.pkg, self.uid):
            io = self.shell(f"cat /proc/{pid}/io", False)
            if role == "wrapper":
                wrapper = pid
            if not io and role != "root" and self.pkg.endswith(".debug"):
                io = self.shell(f"run-as {self.pkg} cat /proc/{pid}/io", False)
            record["processes"].append({
                "role": role, "pid": pid, "cpu_s": cpu,
                "read_bytes": extract(r"^read_bytes:\s*(\d+)", io),
                "write_bytes": extract(r"^write_bytes:\s*(\d+)", io),
            })
        since = previous["epoch"] if previous else max(0, end - 3600)
        if previous and (uptime < previous["uptime"] or
                         abs(end - since - (uptime - previous["uptime"])) > 5):
            raise ValueError("Clock changed or device rebooted. Start a new comparison.")
        # Half-open whole-second ranges avoid duplicate records across samples. Avoid a long-lived stream.
        selector = f"--uid={self.uid}" if self.api >= 30 else f"--pid={wrapper}" if wrapper else None
        logs = self.shell(
            f"logcat -d {selector} -T '{since}.000' -v epoch SmartSync:I SafBridge:I '*:S'", False
        ) if selector else None
        events = parse_logs(logs, since, end)
        if not previous and events:
            # Pre-existing counters only establish a baseline. Exclude earlier launches.
            events = [e for e in events if e[1].startswith(("metrics ", "lock ", "multicast "))][-12:]
        record["events"] = events
        return record


def latency(path):
    latencies, counts = [], Counter()
    with path.open(newline="", encoding="utf-8-sig") as handle:
        for row in csv.DictReader(handle):
            case, status = row["case"], row["status"]
            if case not in CASES or status not in ("ok", "missed", "failed"):
                raise ValueError("Invalid workload case or status")
            counts[status] += 1
            if status == "ok":
                n = float(row["seconds"])
                if n < 0 or not math.isfinite(n):
                    raise ValueError("Invalid latency")
                latencies.append(n)
    if not counts:
        raise ValueError("No workload results")
    return {
        "ok": counts["ok"], "missed": counts["missed"], "failed": counts["failed"],
        "median_s": statistics.median(latencies) if latencies else None,
        "p95_s": sorted(latencies)[math.ceil(len(latencies) * .95) - 1] if latencies else None,
    }


def delta(first, last, key):
    a, b = first.get(key), last.get(key)
    return b - a if None not in (a, b) and b >= a else None


def session_traces(events, origin):
    """Use log event timestamps, never PID samples or a stop decision as evidence of exit.

    Milestones are elapsed time since API readiness, as reported by Android. In older
    builds a probe log can date the *observation* but cannot reveal the handshake time.
    """
    sessions = []
    current = None
    for stamp, message in events:
        if message.startswith("start"):
            start = stamp
            current = {
                "start_ms": round(1000 * (stamp - origin)), "ready_ms": None,
                "after_ready_ms": {}, "probe_count": 0, "probe_results": 0, "first_probe_state": None,
                "first_probe_ms": None, "first_complete_probe_ms": None, "last_probe_ms": None,
                "outcome": None, "finish_ms": None, "exit_ms": None, "exit_code": None,
            }
            sessions.append(current)
            continue
        if current is None:
            # A left-truncated session cannot be paired with the next start.
            continue
        elapsed = round(1000 * (stamp - start))
        if elapsed < 0:
            raise ValueError("Out-of-order session events. Check the test clock.")
        if message.startswith("ready ms="):
            current["ready_ms"] = int(message[9:])
        elif message.startswith("milestone "):
            _, label, value = message.split()
            field = label.removeprefix("name=")
            after = current["after_ready_ms"]
            if field == "final" or field not in after:
                after[field] = int(value.removeprefix("ms="))
        elif message == "probe begin":
            current["probe_count"] += 1
        elif message.startswith("probe state="):
            state = message.split()[1].removeprefix("state=")
            if current["probe_results"] == 0:
                current["first_probe_ms"] = elapsed
                current["first_probe_state"] = state
            if state == "COMPLETE" and current["first_complete_probe_ms"] is None:
                current["first_complete_probe_ms"] = elapsed
            current["probe_results"] += 1
            current["last_probe_ms"] = elapsed
        elif message.startswith("finish "):
            current["outcome"] = message.split()[1].removeprefix("reason=")
            current["finish_ms"] = elapsed
        elif message.startswith("exit"):
            current["exit_ms"] = elapsed
            current["exit_code"] = extract(r"code=(-?\d+)", message)
            current = None
    # The baseline only logged accepted results, so it can supply a lower bound.
    for row in sessions:
        row["probe_source"] = "begin" if row["probe_count"] else "results"
        if not row["probe_count"]:
            row["probe_count"] = row["probe_results"]
    return sessions


def summarize(data):
    samples = data["samples"]
    first, last = samples[0], samples[-1]
    span = last["uptime"] - first["uptime"]
    gaps = [b["uptime"] - a["uptime"] for a, b in zip(samples, samples[1:])]
    directly_powered = any(s["powered"] is not False for s in samples)
    report = {
        "group": data["group"], "layout": data["layout"], "elapsed_s": round(span, 2),
        "target_s": data["duration"], "completed": span >= data["duration"],
        "samples": len(samples), "max_gap_s": round(max(gaps, default=0), 2),
        "power_connected_or_unknown": directly_powered,
        "charge_drop_uah": delta(last, first, "charge_uah") if not directly_powered else None,
        "level_drop_pct_points": delta(last, first, "level_pct") if not directly_powered else None,
        "uid_mah": delta(first, last, "uid_mah"),
        "partial_ms": delta(first, last, "partial_ms"),
        "partial_count": delta(first, last, "partial_count"),
        "logs_readable": all(s["events"] is not None for s in samples),
        "metadata": data["metadata"],
    }
    # Count only deltas for processes that were observed. Unsampled CPU and I/O stay unknown.
    for role in ("wrapper", "native", "root"):
        counters = Counter()
        seen = {}
        for sample in samples:
            for proc in sample["processes"]:
                if proc["role"] != role:
                    continue
                prior = seen.get(proc["pid"])
                if prior is not None:
                    for key in ("cpu_s", "read_bytes", "write_bytes"):
                        change = delta(prior, proc, key)
                        if change is not None:
                            counters[key] += change
                seen[proc["pid"]] = proc
        report[role + "_sampled"] = dict(counters) or None
    report["peak_observed_cores"] = max((sum(p["role"] != "wrapper" for p in s["processes"])
                                          for s in samples if s["ps_available"]), default=None)
    base = first["events"] or []
    events = [e for s in samples[1:] for e in (s["events"] or [])]
    sessions = session_traces(events, first["epoch"])
    durations = [s["exit_ms"] for s in sessions if s["exit_ms"] is not None]
    begins = sum(msg == "probe begin" for _, msg in events)
    results = sum(msg.startswith("probe state=") for _, msg in events)
    ready = [int(msg[9:]) for _, msg in events if msg.startswith("ready ms=")]
    first_indexes = [
        {"after_ready_ms": int(msg.split()[1][3:]), "files": int(msg.split()[2][6:])}
        for _, msg in events if msg.startswith("firstIndexed ")
    ]
    report.update({
        "sessions": sessions,
        "paired_start_exit_ms": sum(durations) if durations else None,
        "paired_start_exit_median_ms": statistics.median(durations) if durations else None,
        "rest_probe_count": begins or results,
        "rest_probe_results": results,
        "rest_probe_source": "begin" if begins else "results",
        "first_index_samples": first_indexes or None,
        "observed_starts": sum(msg.startswith("start") for _, msg in events),
        "observed_exits": sum(msg.startswith("exit") for _, msg in events),
        "ready_median_ms": statistics.median(ready) if ready else None,
        "jobs": sum(msg == "job" for _, msg in events),
        "scan_requests": dict(Counter(msg.split("=")[1] for _, msg in events if msg.startswith("scan "))),
        "outcomes": dict(Counter(msg.split()[1][7:] for _, msg in events if msg.startswith("finish "))),
        "limited_watch": any("limited=true" in msg for _, msg in events),
    })
    for key in ("full", "scoped", "hashes"):
        values = [(ts, int(re.search(key + r"=(\d+)", msg)[1])) for ts, msg in base + events
                  if msg.startswith("metrics ")]
        changes = [v - u for (_, u), (t, v) in zip(values, values[1:]) if t >= first["epoch"] and v >= u]
        report["saf_" + key + "_observed"] = sum(changes) if changes else None
    for key, start, stop in (("native", "start", "exit"), ("multicast", "acquired", "released")):
        initial = (any(p["role"] != "wrapper" for p in first["processes"]) if key == "native"
                   else next((msg.endswith(start) for _, msg in reversed(base)
                              if msg.startswith(("lock ", "multicast "))), False))
        held_from = first["epoch"] if initial else None
        elapsed = 0.0
        observed = initial
        for ts, msg in events:
            action = msg.split()[0] if key == "native" else msg.split()[-1]
            if action == start:
                held_from = ts if held_from is None else held_from
                observed = True
            elif action == stop and held_from is not None:
                elapsed += ts - held_from
                held_from = None
        if held_from is not None:
            elapsed += last["epoch"] - held_from
        report[key + "_estimated_s"] = round(elapsed, 3) if observed else None
    return report


def save(path, obj):
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(obj, indent=2, allow_nan=False) + "\n", encoding="utf-8")
    os.replace(temp, path)


def collect(args, device):
    meta = device.metadata()
    settings = meta["settings"]
    if settings is not None:
        mode = "C" if settings["smart_enabled"] else ("B" if settings["run_on_time_schedule"] else "A")
        if (args.group != "baseline" and mode != args.group) or settings["btnStateForceStartStop"]:
            raise ValueError("Check the selected group, schedule and FOLLOW state on the test device.")
    else:
        print("Settings unavailable. Verify the mode, FOLLOW and effective parameters manually.")
    path = args.path
    if args.resume:
        data = json.loads(path.read_text(encoding="utf-8"))
        if data["metadata"] != meta:
            raise ValueError("Device settings, boot count or build changed. Use a new run directory.")
    else:
        if path.exists():
            raise ValueError("Run exists. Use --resume, --report or a different --out.")
        data = {"group": args.group, "layout": args.layout, "metadata": meta,
                "duration": args.duration, "sample": args.sample, "samples": []}
    samples = data["samples"]
    while not samples or samples[-1]["uptime"] - samples[0]["uptime"] < data["duration"]:
        target = samples[0]["uptime"] + data["duration"] if samples else None
        sample = device.sample(samples[-1] if samples else None, target)
        samples.append(sample)
        save(path, data)
        remaining = data["duration"] - (sample["uptime"] - samples[0]["uptime"])
        print(f"Samples {len(samples)}, remaining {max(0, math.ceil(remaining))} s", flush=True)
        if remaining > 0:
            time.sleep(min(remaining, data["sample"]))
    if device.metadata() != meta:
        raise ValueError("Configuration changed. Exclude this run from the comparison.")
    return data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--group", choices=("A", "B", "C", "baseline"), required=True)
    parser.add_argument("--layout", choices=("plain", "saf", "root", "mixed"), required=True)
    parser.add_argument("--out", type=Path, default=Path("build/power"))
    parser.add_argument("--duration", type=duration, default=86400)
    parser.add_argument("--sample", type=duration, default=900)
    parser.add_argument("--package", choices=(PACKAGE, PACKAGE + ".debug"), default=PACKAGE + ".debug")
    parser.add_argument("--serial")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--checks", type=Path, help="CSV with case,status,seconds from an isolated peer")
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--resume", action="store_true")
    modes.add_argument("--report", action="store_true")
    args = parser.parse_args()
    if args.sample < 60:
        parser.error("Minimum sampling interval is 60s")
    args.out.mkdir(parents=True, exist_ok=True)
    args.path = args.out / f"{args.layout}-{args.group}.json"
    try:
        data = (json.loads(args.path.read_text(encoding="utf-8")) if args.report
                else collect(args, Device(args)))
        report = summarize(data)
        report["peer_checks"] = latency(args.checks) if args.checks else None
        save(args.path.with_suffix(".summary.json"), report)
        print(json.dumps(report, indent=2))
    except KeyboardInterrupt:
        parser.exit(130, "Interrupted. Use --resume with the same group, layout and output directory.\n")
    except (OSError, ValueError, KeyError) as error:
        parser.exit(1, (str(error) if isinstance(error, ValueError) else "Invalid input or checkpoint") + "\n")


if __name__ == "__main__":
    main()
