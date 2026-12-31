"""Offline parser/interrupt tests for the ADB power sampler. No hardware is accessed."""
from importlib.util import module_from_spec, spec_from_file_location
import json
from pathlib import Path
import re
import runpy
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

spec = spec_from_file_location("sampler", Path(__file__).with_name("measure-smart-sync.py"))
sampler = module_from_spec(spec)
spec.loader.exec_module(sampler)


class Replay:
    def __init__(self):
        self.now = 0

    def metadata(self):
        return {"settings": {"smart_enabled": True, "btnStateForceStartStop": 0}}

    def sample(self, previous, target):
        t = self.now
        self.now += 60
        return {
            "epoch": t + 100, "uptime": t, "powered": False, "charge_uah": 30000 - t,
            "processes": [{"role": "wrapper", "pid": 38, "cpu_s": t/10}],
            "ps_available": True,
            "events": ([[102, "start gen=8"], [102, "lock acquired"], [107, "ready ms=5000"],
                        [112, "firstIndexed ms=5100 files=301"],
                        [115, "job"], [120, "scan scope=sub"], [128, "probe state=COMPLETE files=301"],
                        [137, "finish reason=SUCCESS gen=8"], [141, "exit code=0"], [142, "lock released"],
                        [143, "metrics full=5 scoped=7 hashes=46"]] if previous else
                       [[95, "metrics full=2 scoped=3 hashes=27"]]),
        }


class SamplerTests(unittest.TestCase):
    def test_short_comparison_only_changes_selected_flags_on_the_fixture(self):
        mode_xml = runpy.run_path(str(Path(__file__).with_name("short-avd-power.py")))["mode_xml"]
        raw = b'<map><boolean name="smart_enabled" value="true"/><int name="smart_idle_seconds" value="15"/></map>'
        for mode in "CAB":
            settings = sampler.parse_settings(mode_xml(raw, mode).decode())
            self.assertEqual(settings["smart_enabled"], mode == "C")
            self.assertEqual(settings["run_on_time_schedule"], mode == "B")
            self.assertEqual(settings["smart_idle_seconds"], 15)

    def test_legacy_adb_falls_back_to_wrapper_pid_and_filters_unrecognized_logs(self):
        device = object.__new__(sampler.Device)
        device.api = 26
        device.pkg = sampler.PACKAGE + ".debug"
        device.uid = 10123

        def replay(command, required=True):
            if command.startswith("cat /proc/uptime"):
                return "32.4 12.5\n85\nlevel: 40\nscale: 100"
            if command.startswith("ps "):
                return f"10123 42 00:01 {device.pkg}"
            if command.startswith("logcat "):
                self.assertIn("--pid=42", command)
                self.assertNotIn("--uid", command)
                return "81.100 42 42 I SmartSync: job\n82.200 42 42 I SafBridge: /private"
            return None

        device.shell = replay
        record = device.sample({"uptime": 30.4, "epoch": 83}, 600)
        self.assertEqual(record["events"], [])
        self.assertEqual(record["processes"][0]["role"], "wrapper")
        self.assertNotIn("private", str(record))

    def test_interruption_and_resume(self):
        device = Replay()
        with tempfile.TemporaryDirectory() as tmp:
            args = SimpleNamespace(path=Path(tmp) / "plain-C.json", resume=False,
                                   group="C", layout="plain", duration=60, sample=60)
            with patch("time.sleep", side_effect=KeyboardInterrupt):
                with self.assertRaises(KeyboardInterrupt):
                    sampler.collect(args, device)
            self.assertEqual(len(json.loads(args.path.read_text())["samples"]), 1)
            with self.assertRaises(ValueError):
                sampler.collect(args, device)
            args.resume = True
            report = sampler.summarize(sampler.collect(args, device))
        self.assertTrue(report["completed"])
        self.assertEqual(report["observed_starts"], 1)
        self.assertEqual(report["rest_probe_count"], 1)
        self.assertEqual(report["rest_probe_source"], "results")
        self.assertEqual(report["sessions"][0]["first_probe_ms"], 26000)
        self.assertEqual(report["sessions"][0]["exit_ms"], 39000)
        self.assertEqual(report["paired_start_exit_ms"], 39000)
        self.assertEqual(report["paired_start_exit_median_ms"], 39000)
        self.assertEqual(report["sessions"][0]["after_ready_ms"], {})
        self.assertEqual(report["native_estimated_s"], 39)
        self.assertEqual(report["multicast_estimated_s"], 40)
        self.assertEqual(report["ready_median_ms"], 5000)
        self.assertEqual(report["first_index_samples"], [{"after_ready_ms": 5100, "files": 301}])
        self.assertEqual(report["charge_drop_uah"], 60)
        self.assertEqual(report["jobs"], 1)
        self.assertEqual(report["outcomes"], {"SUCCESS": 1})
        self.assertEqual(report["scan_requests"], {"sub": 1})
        self.assertEqual(report["saf_full_observed"], 3)
        self.assertEqual(report["saf_hashes_observed"], 19)
        self.assertEqual(report["wrapper_sampled"], {"cpu_s": 6})
        self.assertIsNone(report["root_sampled"])

    def test_handshake_and_success_timeline_uses_exit_instead_of_finish(self):
        messages = [
            (1, "start gen=1"), (1.3, "ready ms=300"),
            (1.45, "milestone name=firstProbe ms=150"), (1.45, "probe state=OFFLINE files=304"),
            (3.3, "milestone name=handshake ms=2000"), (3.4, "milestone name=index ms=2100"),
            (3.5, "milestone name=available ms=2200"), (3.6, "probe state=COMPLETE files=304"),
            (3.6, "milestone name=candidate ms=2300"),
            (63.6, "probe state=COMPLETE files=304"), (63.6, "milestone name=final ms=62300"),
            (63.61, "finish reason=SUCCESS gen=1"), (63.78, "exit code=0"),
        ]
        # Logcat epoch output on Android 17 includes padding before the timestamp.
        logs = "\n".join(f"         {stamp:.3f} 1 2 I SmartSync: {msg}" for stamp, msg in messages)
        events = sampler.parse_logs(logs, 0, 65)
        self.assertEqual(sampler.session_traces(events, 0), [{
            "start_ms": 1000, "ready_ms": 300, "after_ready_ms": {
                "firstProbe": 150, "handshake": 2000, "index": 2100, "available": 2200,
                "candidate": 2300, "final": 62300,
            }, "probe_count": 3, "probe_source": "results", "probe_results": 3,
            "first_probe_state": "OFFLINE", "first_probe_ms": 450,
            "first_complete_probe_ms": 2600, "last_probe_ms": 62600,
            "outcome": "SUCCESS", "finish_ms": 62610, "exit_ms": 62780, "exit_code": 0,
        }])

    def test_probe_begins_count_discarded_responses_and_keep_last_final(self):
        raw = """105.000 1 2 I SmartSync: start gen=2
105.010 1 2 I SmartSync: ready ms=10
105.111 1 2 I SmartSync: probe begin
105.400 1 2 I SmartSync: probe begin
105.500 1 2 I SmartSync: probe state=OFFLINE files=304
116.000 1 2 I SmartSync: milestone name=final ms=10990
146.000 1 2 I SmartSync: milestone name=final ms=40990
146.010 1 2 I SmartSync: probe begin
146.200 1 2 I SmartSync: probe state=COMPLETE files=304"""
        device = Replay()
        first = device.sample(None, None)
        last = device.sample(first, 60)
        last["events"] = sampler.parse_logs(raw, 100, 160)
        report = sampler.summarize({"group": "C", "layout": "plain", "duration": 60,
                                    "metadata": {}, "samples": [first, last]})
        self.assertEqual(report["rest_probe_count"], 3)
        self.assertEqual(report["rest_probe_results"], 2)
        self.assertEqual(report["rest_probe_source"], "begin")
        session = report["sessions"][0]
        self.assertEqual(session["probe_count"], 3)
        self.assertEqual(session["probe_results"], 2)
        self.assertEqual(session["first_probe_state"], "OFFLINE")
        self.assertEqual(session["after_ready_ms"]["final"], 40990)

    def test_session_boundaries_keep_missing_or_repeated_milestones_honest(self):
        sessions = sampler.session_traces([
            [100, "exit code=0"], [101, "start"], [102, "milestone name=candidate ms=300"],
            [103, "milestone name=candidate ms=1300"], [110, "milestone name=final ms=8300"],
            [111, "milestone name=final ms=9300"], [112, "finish reason=OFFLINE gen=1"],
            [120, "start gen=2"], [121, "exit code=137"],
        ], 100)
        self.assertEqual(len(sessions), 2)
        self.assertEqual(sessions[0]["after_ready_ms"], {"candidate": 300, "final": 9300})
        self.assertIsNone(sessions[0]["exit_ms"])
        self.assertEqual(sessions[1]["exit_ms"], 1000)
        self.assertEqual(sessions[1]["exit_code"], 137)
        self.assertIsNone(sessions[1]["outcome"])
        self.assertFalse(sessions[1]["after_ready_ms"])

    def test_milestones_reject_unknown_states_and_private_fields(self):
        logs = """100.110 1 2 I SmartSync: milestone name=private ms=80
100.111 1 2 I SmartSync: milestone name=handshake ms=90 path=/private
100.112 1 2 I SmartSync: probe state=SECRET files=88
100.113 1 2 I SmartSync: milestone name=index ms=-10"""
        self.assertEqual(sampler.parse_logs(logs, 100, 101), [])

    def test_native_pid_sample_and_success_marker_cannot_imply_an_exit(self):
        device = Replay()
        first = device.sample(None, None)
        first["processes"].append({"role": "native", "pid": 48, "cpu_s": 0})
        last = device.sample(first, 60)
        last["events"] = [[105, "exit code=0"], [110, "start"], [145, "finish reason=SUCCESS gen=1"]]
        report = sampler.summarize({"group": "C", "layout": "plain", "duration": 60,
                                    "metadata": {}, "samples": [first, last]})
        self.assertIsNone(report["paired_start_exit_ms"])
        self.assertIsNone(report["paired_start_exit_median_ms"])
        self.assertIsNone(report["sessions"][0]["exit_ms"])
        self.assertEqual(report["sessions"][0]["finish_ms"], 35000)

    def test_filter_settings_and_log_boundaries(self):
        raw = """<map>
        <boolean name="smart_enabled" value="true" />
        <string name="sync_duration_minutes">10</string>
        <string name="token">private</string>
        </map>"""
        settings = sampler.parse_settings(raw)
        self.assertNotIn("private", str(settings))
        self.assertTrue(settings["smart_enabled"])
        self.assertEqual(settings["sync_duration_minutes"], 10)
        self.assertEqual(settings["smart_idle_seconds"], 60)
        logs = """143.310  900  996 I SmartSync: job
144.000 900 954 I SmartSync: start gen=1
145.001 900 954 I SafBridge: metrics full=1 scoped=0 hashes=17
145.888 900 955 I SafBridge: /private/folder
145.889 900 955 I SmartSync: ready ms=35 key=private
150.000 900 955 I SmartSync: exit code=0"""
        self.assertEqual(sampler.parse_logs(logs, 144, 150), [
            [144.0, "start gen=1"], [145.001, "metrics full=1 scoped=0 hashes=17"],
        ])
        self.assertIsNone(sampler.parse_logs(None, 144, 150))

    def test_index_log_rejects_sensitive_suffix(self):
        logs = """144.100 101 102 I SmartSync: firstIndexed ms=5510 files=300
144.900 101 102 I SmartSync: firstIndexed ms=7000 files=200 path=/private"""
        self.assertEqual(sampler.parse_logs(logs, 144, 145),
                         [[144.1, "firstIndexed ms=5510 files=300"]])

    def test_process_ownership(self):
        pkg = sampler.PACKAGE + ".debug"
        path = f"/data/app/~~abc/{pkg}-abc==/lib/arm64/libsyncthingnative.so"
        ps = f"""10123 12 0:01 {pkg}
0 13 0:01:14 {path} serve --no-browser
10123 14 0:26 {path} serve --no-browser
10044 15 0:05 {path} serve --no-browser
0 16 0:01 {path} generate
0 17 0:02 {path.replace('.debug', '')} serve --no-browser
0 18 0:01 su -c {path} serve --no-browser"""
        self.assertEqual(list(sampler.processes(ps, pkg, 10123)), [
            ("wrapper", 12, 1), ("root", 13, 74), ("native", 14, 26),
        ])

    def test_android_17_redacted_native_name_is_limited_to_app_uid(self):
        device = object.__new__(sampler.Device)
        device.api = 37
        device.pkg = sampler.PACKAGE + ".debug"
        device.uid = 10123
        ps = f"""10123 2101 00:00:04 {device.pkg}
  10123 2102 00:00:01 libsyncthingnative.so
0 2103 00:00:07 libsyncthingnative.so
10124 2104 00:00:09 libsyncthingnative.so
10123 2105 00:00:08 libsyncthingnative.so.other
10123 2106 00:00:02 /private/libsyncthingnative.so
0 2107 00:00:03 /data/app/{device.pkg}-abc/lib/arm64/libsyncthingnative.so serve
10123 2108 00:00:01 libsyncthingnative.so serve --no-browser
10123 2109 00:00:02 libsyncthingnative.so serve
10123 2110 00:00:01 libsyncthingnative.so generate
10123 2111 00:00:01 libsyncthingnative.so server
0 2112 00:00:01 libsyncthingnative.so serve --no-browser
10124 2113 00:00:01 libsyncthingnative.so serve --no-browser"""
        expected = [("wrapper", 2101, 4), ("native", 2102, 1), ("root", 2107, 3),
                    ("native", 2108, 1), ("native", 2109, 2)]
        self.assertEqual(list(sampler.processes(ps, device.pkg, device.uid)), expected)

        def replay(command, required=True):
            if command.startswith("cat /proc/uptime"):
                return "32.4 12.5\n85\nlevel: 40\nscale: 100"
            if command.startswith("ps "):
                # Replay the device-side ERE so a package-only grep cannot regress silently.
                pattern = command.split("grep -E '")[1].removesuffix("'").replace("[[:space:]]", r"\s")
                return "\n".join(line for line in ps.splitlines() if re.search(pattern, line))
            return None

        device.shell = replay
        record = device.sample({"uptime": 30.4, "epoch": 83}, 600)
        self.assertEqual([(p["role"], p["pid"], p["cpu_s"]) for p in record["processes"]], expected)
        self.assertNotIn("libsyncthingnative", str(record))
        self.assertNotIn("/data", str(record))
        self.assertNotIn("--no-browser", str(record))

    def test_per_uid_counters_and_power(self):
        stats = """    Uid u0a123: 3.35 ( cpu=1.12 )
  u0a123:
    Wake lock wrapper: 1m 2s 5ms partial (3 times)
  u0a456:
    Wake lock other: 1m 45s partial (11 times)
"""
        self.assertEqual(sampler.parse_batterystats(stats, 10123), {
            "uid_mah": 3.35, "partial_ms": 62005, "partial_count": 3,
        })
        self.assertIsNone(sampler.parse_batterystats(stats, 10999)["partial_ms"])
        bat = sampler.battery("AC powered: false\n  USB powered: true\n  level: 130\n  scale: 200")
        self.assertEqual(bat["level_pct"], 65)
        self.assertTrue(bat["powered"])

    def test_external_checks(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "checks.csv"
            path.write_text("case,status,seconds\nburst,ok,4\nremote,ok,24\nslow,missed,\nwifi,failed,\n")
            self.assertEqual(sampler.latency(path), {
                "ok": 2, "missed": 1, "failed": 1, "median_s": 14, "p95_s": 24,
            })
            path.write_text("case,status,seconds\nremote,ok,nan\n")
            with self.assertRaises(ValueError):
                sampler.latency(path)


if __name__ == "__main__":
    unittest.main()
