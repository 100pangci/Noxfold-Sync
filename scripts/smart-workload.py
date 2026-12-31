#!/usr/bin/env python3
"""Create or verify a deterministic throwaway workload. Writes only into a new subdirectory."""
import argparse
import csv
import hashlib
from pathlib import Path
import time


# Files, KiB per file. Generate unrelated blocks to avoid accidental deduplication.
CASES = {
    "burst": (300, 256),
    "continuous": (60, 4),
    "remote": (10, 1024),
    "offline": (5, 32),
    "wifi": (5, 32),
    "slow": (1, 65536),
    "initial": (1000, 4),
}


def chunks(case, i, kib):
    for j in range(0, kib, 256):
        seed = f"Noxfold fixture v1 {case} {i} {j}".encode()
        yield hashlib.shake_256(seed).digest(min(kib - j, 256) * 1024)


def generate(folder, case, gap):
    count, kib = CASES[case]
    folder.mkdir(parents=True, exist_ok=False)
    for i in range(count):
        if gap and i:
            time.sleep(gap)
        with (folder / f"{i:04}.bin").open("xb") as file:
            file.writelines(chunks(case, i, kib))


def verify(folder, case, wait):
    count, kib = CASES[case]
    limit = time.monotonic() + wait
    expected = {f"{i:04}.bin" for i in range(count)}
    while True:
        if folder.is_symlink():
            return "failed"
        files = list(folder.iterdir()) if folder.is_dir() else []
        if {p.name for p in files} == expected and all(
                not p.is_symlink() and p.is_file() and p.stat().st_size == kib * 1024 for p in files):
            break
        if time.monotonic() >= limit:
            return "missed"
        time.sleep(min(5, max(0, limit - time.monotonic())))
    for i in range(count):
        expected_hash = hashlib.sha256()
        for chunk in chunks(case, i, kib):
            expected_hash.update(chunk)
        actual = hashlib.sha256()
        with (folder / f"{i:04}.bin").open("rb") as file:
            for block in iter(lambda: file.read(256 * 1024), b""):
                actual.update(block)
        if actual.digest() != expected_hash.digest():
            return "failed"
    return "ok"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("generate", "verify"))
    parser.add_argument("case", choices=CASES.keys())
    parser.add_argument("parent", type=Path, help="Isolated local staging or test share directory")
    parser.add_argument("--gap", type=int, default=0, help="Delay between file creations in seconds")
    parser.add_argument("--wait", type=int, default=0, help="Maximum receiver wait in seconds")
    parser.add_argument("--checks", type=Path, help="Append timed host-side checks to this CSV")
    args = parser.parse_args()
    folder = args.parent / args.case
    if args.gap < 0 or args.wait < 0:
        parser.error("Durations must not be negative")
    if args.checks and (args.action != "verify" or not args.wait or folder.exists()):
        parser.error("Start a timed check before creating the source files. Use verify and --wait.")
    if args.checks and (args.checks.suffix != ".csv" or args.checks.is_symlink()):
        parser.error("Use a dedicated results CSV outside the share")
    try:
        if args.action == "generate":
            generate(folder, args.case, args.gap)
            print(f"Generated {CASES[args.case][0]} files")
            return
        start = time.monotonic()
        status = verify(folder, args.case, args.wait)
        seconds = round(time.monotonic() - start, 2)
        if args.checks:
            if args.checks.exists():
                with args.checks.open(encoding="utf-8") as handle:
                    if handle.readline().strip() != "case,status,seconds":
                        parser.error("Refusing to append to an unrelated file")
            with args.checks.open("a", newline="", encoding="utf-8") as handle:
                writer = csv.writer(handle)
                if handle.tell() == 0:
                    writer.writerow(["case", "status", "seconds"])
                writer.writerow([args.case, status, seconds if status == "ok" else ""])
        print(f"{status} after {seconds:.2f}s")
        if status != "ok":
            raise SystemExit(1)
    except FileExistsError:
        parser.exit(1, "Case directory exists. Use a new isolated staging directory.\n")
    except OSError:
        parser.exit(1, "Unable to access the isolated workload or results CSV.\n")


if __name__ == "__main__":
    main()
