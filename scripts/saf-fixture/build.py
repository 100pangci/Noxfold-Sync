#!/usr/bin/env python3
"""Build the unsigned, test-only SAF fixture independently of Gradle. Never sign or install it."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
from zipfile import ZipFile

SOURCE = Path(__file__).resolve().parent
OUTPUT = SOURCE.parents[1] / "build" / "saf-fixture-unsigned.apk"


def run(*args):
    # Invoke Java directly, without a daemon or a shell wrapper, and wait for its actual exit.
    with subprocess.Popen(args, stdin=subprocess.DEVNULL,
                          creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0)) as process:
        try:
            code = process.wait(timeout=120)
        except BaseException:
            if process.poll() is None:
                process.kill()
                process.wait()
            raise
        print(f"{args[0].name} exited with code {code}", flush=True)
        if code:
            raise SystemExit(code)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-tools", default="37.0.0")
    parser.add_argument("--platform", default="android-37.0")
    args = parser.parse_args()
    sdk = Path(os.environ["ANDROID_HOME"])
    tools = sdk / "build-tools" / args.build_tools
    platform = sdk / "platforms" / args.platform / "android.jar"
    jdk = Path(os.environ["JAVA_HOME"]) / "bin"
    suffix = ".exe" if os.name == "nt" else ""
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="saf-fixture-", dir=OUTPUT.parent) as temporary:
        work = Path(temporary)
        apk = work / "base.apk"
        run(tools / ("aapt2" + suffix), "link", "--manifest", SOURCE / "AndroidManifest.xml",
            "-I", platform, "-o", apk)
        classes = work / "classes"
        classes.mkdir()
        run(jdk / ("javac" + suffix), "-encoding", "UTF-8", "-source", "8", "-target", "8",
            "-bootclasspath", platform, "-g:none", "-d", classes, *sorted(SOURCE.glob("*.java")))
        jar = work / "fixture.jar"
        with ZipFile(jar, "w") as output:
            for path in sorted(classes.rglob("*.class")):
                output.write(path, path.relative_to(classes).as_posix())
        run(jdk / ("java" + suffix), "-cp", tools / "lib" / "d8.jar", "com.android.tools.r8.D8",
            "--min-api", "26", "--lib", platform, "--output", work, jar)
        with ZipFile(apk, "a") as output:
            output.write(work / "classes.dex", "classes.dex")
        run(tools / ("zipalign" + suffix), "4", apk, work / "aligned.apk")
        (work / "aligned.apk").replace(OUTPUT)
    print("Ready: build/saf-fixture-unsigned.apk")


if __name__ == "__main__":
    main()
