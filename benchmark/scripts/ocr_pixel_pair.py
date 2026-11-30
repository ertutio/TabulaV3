"""Build provenance, emulator orchestration and raw OCR pair validation."""

import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import time
from datetime import datetime
from zoneinfo import ZoneInfo
from zipfile import ZipFile


TARGET = "com.tabula.v3.recyclebin.test"
TEST_PACKAGE = TARGET + ".test"
RUNNER = TEST_PACKAGE + "/androidx.test.runner.AndroidJUnitRunner"
BASELINE = "da503f52fd68bdc0dd74202acd4f9d46316a9aee"
APKS = Path("pair-apks")
RAW = Path("pair-raw")
ORDERS = {"AB": ("baseline", "experiment"), "BA": ("experiment", "baseline")}
SUITES = {
    "entry": (
        "IntentLargeBatchEntryUiTest#measuresFirstUsableBatchOn96Fixtures",
        "[ocr-large-ui-benchmark] ", {"setup": 1, "measure": 2}, 600,
    ),
    "bulk": (
        "IntentLargeBatchOcrBenchmarkTest#measuresColdAndWarmOnLargeBatch",
        "[ocr-large-benchmark] ", {"setup": 1, "measure": 2}, 900,
    ),
    "quality": (
        "IntentPixelQualityDeviceTest#measuresNativePixelsAndClassifiesEveryFixture",
        "[ocr-pixel-quality] ", {"setup": 1, "item": 103, "complete": 1}, 420,
    ),
}
MEDIA_PATHS = ("DCIM/LargeEntry-Bench/", "DCIM/Screenshots/")
MEDIA_TIMEOUT_SECONDS = 30
MEDIA_POLL_SECONDS = 2
TRANSIENT_PROVIDER_ERRORS = (
    "Could not find provider: media",
    "android.os.DeadObjectException",
    "Volume external_primary not found",
)


class MediaStoreUnavailable(RuntimeError):
    def __init__(self, details, transient=False):
        super().__init__(details)
        self.transient = transient


def pair_mode():
    mode = os.environ.get("OCR_PAIR_MODE", "full")
    require(mode in ("quality", "full"), f"Unknown OCR pair mode: {mode}")
    return mode


def pair_suites(mode):
    return ("quality",) if mode == "quality" else tuple(SUITES)


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def write_json(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def file_sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def output(*args, cwd=None, timeout=60):
    return subprocess.check_output(
        args, cwd=cwd, stderr=subprocess.STDOUT, text=True, encoding="utf-8", timeout=timeout,
    ).strip()


def fixture_hashes(test_apk):
    with ZipFile(test_apk) as archive:
        prefix = "assets/intent_samples/"
        manifest = "perf_large_manifest.json"
        rows = json.loads(archive.read(prefix + manifest))["files"]
        names = [row["file"] for row in rows]
        require(len(names) == len(set(names)) == 96, "Expected 96 distinct packaged fixtures")
        hashes = {
            prefix + name: hashlib.sha256(archive.read(prefix + name)).hexdigest()
            for name in sorted([manifest, "golden.json", *names])
        }
        for row in rows:
            name = row["file"]
            require(hashes[prefix + name] == row["sha256"], f"Packaged fixture differs from manifest: {name}")
        return hashes


def build():
    APKS.mkdir()
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
    evidence = {}
    commits = {"baseline": BASELINE, "experiment": os.environ["GITHUB_SHA"]}
    for label, commit in commits.items():
        actual = output("git", "rev-parse", "HEAD", cwd=label)
        require(actual == commit, f"Unexpected {label} source {actual}")
        evidence[label] = {
            "sourceCommit": actual,
            "sourceTree": output("git", "rev-parse", "HEAD^{tree}", cwd=label),
        }
        shutil.copyfile(f"{label}/app/build/outputs/apk/debug/app-debug.apk", APKS / f"{label}.apk")
    shutil.copyfile(
        "experiment/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk",
        APKS / "instrumentation.apk",
    )
    evidence["instrumentation"] = dict(evidence["experiment"])
    cert_digests = set()
    for label, package in (("baseline", TARGET), ("experiment", TARGET), ("instrumentation", TEST_PACKAGE)):
        apk = APKS / f"{label}.apk"
        badging = output(tools / "aapt", "dump", "badging", apk)
        require(f"package: name='{package}'" in badging, f"Unexpected package in {apk}")
        if label == "instrumentation":
            manifest = output(tools / "aapt", "dump", "xmltree", apk, "AndroidManifest.xml")
            require(f'="{TARGET}"' in manifest and '="androidx.test.runner.AndroidJUnitRunner"' in manifest,
                    "Common test APK must target the same debug package and runner")
        signing = output(tools / "apksigner", "verify", "--print-certs", apk)
        signatures = re.findall(r"certificate SHA-256 digest: ([a-f0-9]{64})", signing)
        require(len(signatures) == 1, f"Expected one APK signer in {apk}")
        cert_digests.update(signatures)
        evidence[label].update(package=package, apkSHA256=file_sha(apk), apkBytes=apk.stat().st_size,
                               signerSHA256=signatures[0])
        (APKS / f"{label}-badging.txt").write_text(badging + "\n", encoding="utf-8")
    require(len(cert_digests) == 1, "All APKs must use the same debug signer")
    require(evidence["baseline"]["apkSHA256"] != evidence["experiment"]["apkSHA256"],
            "Baseline and experiment APK hashes unexpectedly match")
    write_json(APKS / "build.json", evidence)
    write_json(APKS / "fixture-sha256.json", fixture_hashes(APKS / "instrumentation.apk"))


def adb_command():
    devices = output("adb", "devices").splitlines()[1:]
    active = [line for line in devices if line.strip()]
    require(len(active) == 1 and re.fullmatch(r"emulator-\d+\s+device", active[0]),
            f"Expected exactly one online emulator, got {active!r}")
    return ["adb", "-s", active[0].split()[0]]


def media_state(adb, deadline):
    where = "relative_path IN (" + ",".join(f"'{path}'" for path in MEDIA_PATHS) + ")"
    try:
        records = output(
            *adb, "shell",
            "content query --uri content://media/external_primary/images/media "
            "--projection _id:_display_name:relative_path --where " + shlex.quote(where),
            timeout=min(5, max(0.001, deadline - time.monotonic())),
        )
    except subprocess.TimeoutExpired as failure:
        raise MediaStoreUnavailable(str(failure), transient=True) from failure
    except subprocess.SubprocessError as failure:
        details = str(getattr(failure, "output", "") or failure)
        raise MediaStoreUnavailable(
            details, transient=any(signal in details for signal in TRANSIENT_PROVIDER_ERRORS),
        ) from failure
    if records != "No result found." and not (
        records and all(re.fullmatch(r"Row: \d+ _id=\d+, _display_name=.+, relative_path=.+",
                                     line) for line in records.splitlines())
    ):
        raise MediaStoreUnavailable(
            f"Unexpected content query response: {records!r}",
            transient=any(signal in records for signal in TRANSIENT_PROVIDER_ERRORS),
        )
    paths = " ".join(shlex.quote("/sdcard/" + path) for path in MEDIA_PATHS)
    try:
        files = output(
            *adb, "shell", f'for dir in {paths}; do if [ -d "$dir" ]; then find "$dir" -type f || exit; fi; done',
            timeout=min(5, max(0.001, deadline - time.monotonic())),
        )
    except subprocess.SubprocessError as failure:
        details = str(getattr(failure, "output", "") or failure)
        raise MediaStoreUnavailable(f"Could not verify shared fixture files: {details}") from failure
    return {"records": records, "files": files}


def clean_media(state):
    return state["records"] == "No result found." and state["files"] == ""


def wait_for_clean_media(adb, destination, phase):
    deadline = time.monotonic() + MEDIA_TIMEOUT_SECONDS
    samples = []
    while True:
        try:
            state = media_state(adb, deadline)
        except MediaStoreUnavailable as failure:
            state = {"status": "unavailable", "details": str(failure), "transient": failure.transient}
        else:
            state["status"] = "clean" if clean_media(state) else "residual"
        samples.append(state)
        write_json(destination / f"media-{phase}.json", {**state, "samples": samples})
        if state["status"] == "clean":
            return
        if state["status"] == "residual":
            raise RuntimeError(f"Residual fixture state ({phase}): {state['records']!r}; files={state['files']!r}")
        remaining = deadline - time.monotonic()
        if not state["transient"] or remaining <= 0:
            raise MediaStoreUnavailable(f"MediaStore unavailable ({phase}): {state['details']}")
        time.sleep(min(MEDIA_POLL_SECONDS, remaining))
        if time.monotonic() >= deadline:
            raise MediaStoreUnavailable(f"MediaStore unavailable ({phase}): {state['details']}")


def prepare_side(adb, label, destination, provenance):
    with (destination / "install.txt").open("w", encoding="utf-8") as log:
        installed = output(*adb, "shell", "pm", "list", "packages").splitlines()
        for package in (TEST_PACKAGE, TARGET):
            if f"package:{package}" in installed:
                log.write(output(*adb, "uninstall", package) + "\n")
        installed = output(*adb, "shell", "pm", "list", "packages").splitlines()
        require(not {f"package:{TARGET}", f"package:{TEST_PACKAGE}"} & set(installed),
                "Target and instrumentation packages must be absent before install")
        wait_for_clean_media(adb, destination, "before")
        installed_hashes = {}
        for apk_label in (label, "instrumentation"):
            package = provenance[apk_label]["package"]
            flags = ["-t"] if apk_label == "instrumentation" else []
            log.write(output(*adb, "install", *flags, str(APKS / f"{apk_label}.apk")) + "\n")
            path = output(*adb, "shell", "pm", "path", package)
            require(path.startswith("package:") and len(path.splitlines()) == 1,
                    f"Expected one installed APK for {package}: {path!r}")
            actual = output(*adb, "shell", "sha256sum", shlex.quote(path.removeprefix("package:"))).split()[0]
            require(actual == provenance[apk_label]["apkSHA256"], f"Installed {package} hash mismatch")
            installed_hashes[apk_label] = actual
        require(RUNNER in output(*adb, "shell", "pm", "list", "instrumentation"),
                "Common runner is unavailable")
        for permission in ("READ_MEDIA_IMAGES", "READ_MEDIA_VISUAL_USER_SELECTED"):
            log.write(output(*adb, "shell", "pm", "grant", TARGET, "android.permission." + permission) + "\n")
        write_json(destination / "installed-sha256.json", installed_hashes)


def capture(adb, path, args, timeout):
    with path.open("wb") as stream:
        command = subprocess.run([*adb, *args], stdout=stream, stderr=subprocess.STDOUT, timeout=timeout)
    return command.returncode


def instrument(adb, destination, suite, mode):
    method, _, _, timeout = SUITES[suite]
    destination.mkdir()
    output(*adb, "logcat", "-c")
    before = int(output(*adb, "shell", "date", "+%s"))
    args = ["shell", "am", "instrument", "-w", "-r", "-e", "class", f"com.tabula.v3.{method}"]
    if suite == "bulk":
        args.extend(["-e", "pixelPair", "true"])
    if suite == "quality" and mode == "quality":
        args.extend(["-e", "pixelQualityMiniOnly", "true"])
    args.append(RUNNER)
    started = time.monotonic()
    result = {"selectedTest": method, "deviceStartEpochSeconds": before}
    try:
        result["exitCode"] = capture(adb, destination / "instrumentation.txt", args, timeout)
    except subprocess.TimeoutExpired:
        result["timedOut"] = True
        for package in (TEST_PACKAGE, TARGET):
            output(*adb, "shell", "am", "force-stop", package)
    finally:
        result["hostElapsedSeconds"] = round(time.monotonic() - started, 3)
        write_json(destination / "result.json", result)
        result["stdoutExitCode"] = capture(
            adb, destination / "stdout.txt", ["logcat", "-d", "-v", "threadtime", "-s", "System.out"], 60)
        result["logcatExitCode"] = capture(
            adb, destination / "logcat.txt", ["logcat", "-d", "-b", "all", "-v", "threadtime"], 60)
        result["deviceEndEpochSeconds"] = int(output(*adb, "shell", "date", "+%s"))
        write_json(destination / "result.json", result)


def device():
    RAW.mkdir(exist_ok=True)
    order = os.environ["OCR_PAIR_ORDER"]
    mode = pair_mode()
    for file in ("build.json", "fixture-sha256.json"):
        shutil.copyfile(APKS / file, RAW / file)
    provenance = read_json(APKS / "build.json")
    for label in ("baseline", "experiment", "instrumentation"):
        apk = APKS / f"{label}.apk"
        require(file_sha(apk) == provenance[label]["apkSHA256"], f"Downloaded {label} APK hash mismatch")
    require(provenance["baseline"]["sourceCommit"] == BASELINE, "Unexpected baseline")
    require(provenance["experiment"]["sourceCommit"] == provenance["instrumentation"]["sourceCommit"]
            == os.environ["GITHUB_SHA"], "Unexpected experiment or instrumentation source")
    fixtures = read_json(APKS / "fixture-sha256.json")
    require(fixture_hashes(APKS / "instrumentation.apk") == fixtures, "Packaged fixture hashes differ")

    adb = adb_command()
    job = {
        "order": order, "mode": mode, "sides": ORDERS[order], "serial": adb[-1],
        "runId": os.environ["GITHUB_RUN_ID"], "runAttempt": os.environ["GITHUB_RUN_ATTEMPT"],
        "job": os.environ["GITHUB_JOB"], "runnerImageVersion": os.environ.get("ImageVersion"),
        "sdk": output(*adb, "shell", "getprop", "ro.build.version.sdk"),
        "imageFingerprint": output(*adb, "shell", "getprop", "ro.build.fingerprint"),
        "model": output(*adb, "shell", "getprop", "ro.product.model"),
        "abi": output(*adb, "shell", "getprop", "ro.product.cpu.abi"),
        "bootId": output(*adb, "shell", "cat", "/proc/sys/kernel/random/boot_id"),
        "emulatorPackageProperties": (
            Path(os.environ["ANDROID_HOME"]) / "emulator/source.properties"
        ).read_text(encoding="utf-8"),
        "systemImageProperties": (
            Path(os.environ["ANDROID_HOME"]) / "system-images/android-36/google_apis/x86_64/source.properties"
        ).read_text(encoding="utf-8"),
        "hostCpu": output("lscpu"),
    }
    write_json(RAW / "job.json", job)
    require(job["sdk"] == "36" and job["abi"] == "x86_64", f"Unexpected emulator: {job}")
    display = "\n".join(output(*adb, "shell", "wm", key) for key in ("size", "density"))
    (RAW / "display.txt").write_text(display + "\n", encoding="utf-8")
    capture(adb, RAW / "logcat-buffer.txt", ["logcat", "-G", "16M"], 60)

    for label in ORDERS[order]:
        destination = RAW / label
        destination.mkdir()
        try:
            boot = output(*adb, "shell", "cat", "/proc/sys/kernel/random/boot_id")
            write_json(destination / "boot.json", {"bootId": boot})
            require(boot == job["bootId"], "Side boot ID mismatch")
            prepare_side(adb, label, destination, provenance)
            for suite in pair_suites(mode):
                instrument(adb, destination / suite, suite, mode)
                result = gate_suite(destination / suite, suite, mode)
                require(result["passed"], f"Instrumentation failed ({suite}): {result['status']}")
        except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as failure:
            details = f"{failure}\n{getattr(failure, 'output', '') or ''}"
            (destination / "error.txt").write_text(details, encoding="utf-8")
            print(f"{label}: {details}", file=sys.stderr)
        finally:
            try:
                wait_for_clean_media(adb, destination, "after")
            except (OSError, RuntimeError, subprocess.SubprocessError) as failure:
                (destination / "media-after-error.txt").write_text(str(failure) + "\n", encoding="utf-8")
                print(f"{label}: {failure}", file=sys.stderr)
    job["bootIdAfter"] = output(*adb, "shell", "cat", "/proc/sys/kernel/random/boot_id")
    write_json(RAW / "job.json", job)


def gate_suite(destination, suite, mode):
    _, marker, expected, _ = SUITES[suite]
    if suite == "quality" and mode == "quality":
        expected = {**expected, "item": 7}
    result = read_json(destination / "result.json")
    instrumentation = (destination / "instrumentation.txt").read_text(encoding="utf-8", errors="replace")
    stdout = (destination / "stdout.txt").read_text(encoding="utf-8")
    cases = re.findall(r"^OK \((\d+) tests?\)$", instrumentation, re.MULTILINE)
    statuses = re.findall(r"^INSTRUMENTATION_CODE:\s*(-?\d+)$", instrumentation, re.MULTILINE)
    phases = {}
    for line in stdout.splitlines():
        if marker in line:
            phase = json.loads(line.split(marker, 1)[1])["phase"]
            phases[phase] = phases.get(phase, 0) + 1
    if result.get("timedOut"):
        status = "runner-timeout"
    elif re.search(r"^FAILURES!!!|^INSTRUMENTATION_STATUS_CODE: -2$", instrumentation, re.MULTILINE):
        status = "test-failure"
    elif result.get("exitCode") != 0 or cases != ["1"] or statuses != ["-1"]:
        status = "runner-failure"
    elif result.get("stdoutExitCode") != 0 or result.get("logcatExitCode") != 0 or phases != expected:
        status = "invalid-evidence"
    else:
        status = "passed"
    return {
        "passed": status == "passed", "status": status, "testCounts": cases, "instrumentationCodes": statuses,
        "phases": phases, "expectedPhases": expected, **result,
    }


def gate():
    RAW.mkdir(exist_ok=True)
    order = os.environ["OCR_PAIR_ORDER"]
    mode = pair_mode()
    report = {"order": order, "mode": mode, "sides": {}, "errors": []}
    days = set()
    try:
        job = read_json(RAW / "job.json")
        require(job.get("mode") == mode and job.get("order") == order, "Pair mode or order mismatch")
        require(job.get("bootId") == job.get("bootIdAfter") and job.get("bootId"),
                "Paired emulator rebooted or did not finish")
        require((RAW / "display.txt").stat().st_size > 0, "Display metadata missing")
    except (OSError, ValueError, RuntimeError) as failure:
        report["errors"].append(str(failure))
        job = {}
    for label in ORDERS[order]:
        root = RAW / label
        checks = report["sides"][label] = {}
        try:
            require(read_json(root / "boot.json")["bootId"] == job.get("bootId"), "Side boot ID mismatch")
            for name in ("error.txt", "media-after-error.txt"):
                error = root / name
                if error.exists():
                    raise RuntimeError(error.read_text(encoding="utf-8").strip())
            for phase in ("before", "after"):
                state = read_json(root / f"media-{phase}.json")
                require(state.get("status") == "clean" and clean_media(state), f"Shared media dirty ({phase})")
        except (OSError, ValueError, RuntimeError, KeyError) as failure:
            report["errors"].append(f"{label}: {failure}")
        for suite in pair_suites(mode):
            try:
                result = checks[suite] = gate_suite(root / suite, suite, mode)
                require(result["passed"], f"Unexpected test result or measurement counts: {result['status']}")
                if suite == "entry":
                    for key in ("deviceStartEpochSeconds", "deviceEndEpochSeconds"):
                        days.add(datetime.fromtimestamp(result[key], ZoneInfo("Asia/Shanghai")).date().isoformat())
            except (OSError, ValueError, KeyError, RuntimeError) as failure:
                report["errors"].append(f"{label}/{suite}: {failure}")
    report["entryCalendarDates"] = sorted(days)
    if mode == "full" and len(days) != 1:
        report["errors"].append("Both live page measurements need the same Asia/Shanghai calendar date")
    report["passed"] = not report["errors"]
    write_json(RAW / "gate.json", report)
    print(json.dumps(report, indent=2))
    require(report["passed"], "OCR pixel pair raw validation failed")


if __name__ == "__main__":
    {"build": build, "device": device, "gate": gate}[sys.argv[1]]()
