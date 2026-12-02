#!/usr/bin/env python3
"""Measure the launcher, foreground refresh and source picker on one fresh emulator."""

import argparse
import hashlib
from io import BytesIO
import json
from pathlib import Path
import re
import shlex
import subprocess
import time
import xml.etree.ElementTree as ET
from zipfile import ZIP_STORED, ZipFile

from PIL import Image, ImageDraw


PACKAGE = "com.tabula.v3.recyclebin.test"
FIXTURE_TEST = "com.tabula.v3.GalleryEntryFixturePreflightTest"
PREFLIGHT_REPORT = "gallery-entry-fixture-preflight.json"
FIXTURE_ARCHIVE = "gallery-entry-fixtures.zip"
PRIMARY_IMAGES = "content://media/external_primary/images/media"
SOURCE_A, SOURCE_B, BULK = "TabulaBenchA", "TabulaBenchB", "TabulaBenchBulk"
OBSERVATION_TIMEOUT_MS = 40_000
COMMAND_TIMEOUT_S = 8
PALETTE = (
    (220, 40, 40), (40, 220, 40), (40, 40, 220), (220, 220, 40),
    (220, 40, 220), (40, 220, 220), (220, 130, 40), (130, 40, 220),
    (40, 130, 220), (130, 220, 40), (220, 40, 130),
)
ROW_PATTERN = re.compile(
    r"^Row: \d+ _id=(\d+), _display_name=([^,]+), relative_path=([^,]+),"
    r" volume_name=([^,]+), date_added=(\d+)$", re.MULTILINE
)
APP_ACTIVITY = f"{PACKAGE}/com.tabula.v3.MainActivity"
SENTINEL_PATTERN = re.compile(
    r"^Row: 0 _id=(\d+), _display_name=([^,]+), relative_path=([^,]+), volume_name=([^,]+),"
    r" owner_package_name=([^,]+), is_pending=([01]), _data=([^\n]+)$"
)


def tick():
    return time.monotonic_ns() // 1_000_000


def adb(*args, timeout=COMMAND_TIMEOUT_S, raw=False):
    result = subprocess.run(["adb", *args], capture_output=True, timeout=timeout, check=True)
    return result.stdout if raw else result.stdout.decode("utf-8", errors="replace").strip()


def shell(*args, timeout=COMMAND_TIMEOUT_S):
    return adb("shell", shlex.join(args), timeout=timeout)


def palette_for(index):
    return [PALETTE[(index // (len(PALETTE) ** n)) % len(PALETTE)] for n in range(3)]


def save_fixture(directory, source, index):
    path = directory / source / f"tabula-gallery-{index:04d}.jpg"
    path.parent.mkdir(parents=True, exist_ok=True)
    with Image.new("RGB", (720, 1080)) as image:
        draw = ImageDraw.Draw(image)
        for n, color in enumerate(palette_for(index)):
            draw.rectangle((n * 240, 0, (n + 1) * 240 - 1, 1079), fill=color)
        image.save(path, "JPEG", quality=92, optimize=False)
    return {
        "name": path.name, "source": source, "relativePath": f"Pictures/{source}/",
        "signature": palette_for(index), "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
    }


def media_store():
    rows = shell(
        "content", "query", "--uri", "content://media/external/images/media",
        "--projection", "_id:_display_name:relative_path:volume_name:date_added", timeout=20,
    )
    parsed = {
        name: {"identity": f"{volume}|{media_id}", "relativePath": path,
               "order": (int(date), int(media_id))}
        for media_id, name, path, volume, date in ROW_PATTERN.findall(rows)
    }
    if not rows.startswith("No result found") and rows.count("Row: ") != len(parsed):
        raise RuntimeError(f"Cannot verify complete MediaStore inventory:\n{rows[:2000]}")
    return parsed


def exact_inventory(fixtures):
    deadline = tick() + 120_000
    while tick() < deadline:
        rows = media_store()
        if rows.keys() == fixtures.keys():
            for name, row in rows.items():
                assert row["relativePath"] == fixtures[name]["relativePath"], (name, row)
                assert row["identity"].startswith("external_primary|"), row
            assert len({row["identity"] for row in rows.values()}) == len(rows)
            return rows
        time.sleep(1)
    raise RuntimeError(f"Expected {len(fixtures)} indexed fixtures, got {len(rows)}. "
                       f"Missing: {sorted(fixtures.keys() - rows.keys())[:15]}")


def pid():
    return shell("sh", "-c", f"pidof {PACKAGE} || true")


def resumed_activity():
    return next((line.strip() for line in shell("dumpsys", "activity", "activities").splitlines()
                 if "topResumedActivity" in line and "ActivityRecord" in line), "")


def wait_background(live):
    deadline = tick() + 5000
    while tick() < deadline:
        resumed = resumed_activity()
        if resumed and PACKAGE not in resumed:
            assert pid() == live, "target process changed while backgrounding"
            return resumed
        time.sleep(0.1)
    raise TimeoutError("target did not leave the foreground")


def launch():
    out = shell(
        "am", "start", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
        "-f", "0x10200000", "-n", APP_ACTIVITY,
    )
    assert "Starting:" in out and "Error" not in out, out
    return out


def ui_tree():
    xml = adb("exec-out", "uiautomator", "dump", "/dev/tty", raw=True)
    start = xml.index(b"<?xml")
    end = xml.index(b"</hierarchy>", start) + len(b"</hierarchy>")
    return xml[start:end]


def bounds(node):
    return tuple(map(int, re.findall(r"-?\d+", node.get("bounds", ""))))


def names(tree):
    return {node.get("content-desc") for node in tree.iter("node")
            if node.get("package") == PACKAGE and node.get("content-desc")}


def control(tree, label):
    by_child = {child: parent for parent in tree.iter() for child in parent}
    for node in tree.iter("node"):
        if node.get("package") != PACKAGE or label not in (node.get("text"), node.get("content-desc")):
            continue
        while node is not None and node.get("clickable") != "true":
            node = by_child.get(node)
        if node is not None and node.get("enabled") == "true":
            x1, y1, x2, y2 = bounds(node)
            if x1 < x2 and y1 < y2:
                return (x1 + x2) // 2, (y1 + y2) // 2
    return None


def wait_control(out, label):
    deadline = tick() + OBSERVATION_TIMEOUT_MS
    while tick() < deadline:
        try:
            xml = ui_tree()
        except (subprocess.TimeoutExpired, subprocess.CalledProcessError, ValueError):
            continue
        (out / "last.xml").write_bytes(xml)
        coords = control(ET.fromstring(xml), label)
        if coords:
            return coords
    raise TimeoutError(f"control never became actionable: {label}")


def tap(coords):
    shell("input", "tap", *map(str, coords))


def verify_colors(image, rect, signature):
    x1, y1, x2, y2 = rect
    scores = []
    for x, expected in zip((0.17, 0.50, 0.83), signature):
        hits = 0
        for y in (0.33, 0.50, 0.67):
            actual = image.getpixel((x1 + int((x2 - x1) * x), y1 + int((y2 - y1) * y)))
            hits += max(abs(a - b) for a, b in zip(actual, expected)) <= 25
        scores.append(hits)
    return scores


def observe(out, label, start, fixtures, accepted, action, *, cold=False, forbidden=()):
    trace = out / f"{label}-observations.jsonl"
    (out / f"{label}-start.json").write_text(json.dumps(
        {"startedMs": start, "timeoutMs": OBSERVATION_TIMEOUT_MS, "action": action},
        ensure_ascii=False), encoding="utf-8")
    while tick() < start + OBSERVATION_TIMEOUT_MS:
        observation = {"treeStartedMs": tick()}
        try:
            xml = ui_tree()
            tree = ET.fromstring(xml)
            observation["treeFinishedMs"] = tick()
            (out / f"{label}-last.xml").write_bytes(xml)
            description_set = names(tree)
            observation["visibleFixtureNames"] = sorted(description_set & fixtures.keys())
            candidates = [
                (node.get("content-desc"), bounds(node)) for node in tree.iter("node")
                if node.get("package") == PACKAGE and node.get("content-desc") in accepted
            ]
            if not candidates or description_set.intersection(forbidden):
                continue
            observation["screenshotStartedMs"] = tick()
            screenshot = adb("exec-out", "screencap", "-p", raw=True)
            observed = tick()
            observation["screenshotFinishedMs"] = observed
            (out / f"{label}-last.png").write_bytes(screenshot)
            with Image.open(BytesIO(screenshot)) as bitmap, bitmap.convert("RGB") as image:
                for name, rect in candidates:
                    x1, y1, x2, y2 = rect
                    min_width = image.width * 0.60 if cold else 100
                    if not (0 <= x1 < x2 <= image.width and 0 <= y1 < y2 <= image.height
                            and x2 - x1 >= min_width and y2 - y1 >= 100):
                        continue
                    scores = verify_colors(image, rect, fixtures[name]["signature"])
                    sample = {"name": name, "bounds": rect, "colorMatches": scores}
                    observation.setdefault("samples", []).append(sample)
                    if min(scores) >= 2 and observed <= start + OBSERVATION_TIMEOUT_MS:
                        return {**sample, "startedMs": start, "observedMs": observed,
                                "upperBoundMs": observed - start, "action": action,
                                "treeStartedMs": observation["treeStartedMs"],
                                "treeFinishedMs": observation["treeFinishedMs"],
                                "screenshotStartedMs": observation["screenshotStartedMs"]}
        except (subprocess.TimeoutExpired, subprocess.CalledProcessError, ValueError) as error:
            observation["error"] = str(error)
        finally:
            with trace.open("a", encoding="utf-8") as stream:
                stream.write(json.dumps(observation) + "\n")
    raise TimeoutError(f"{label}: no matching decoded visible fixture within {OBSERVATION_TIMEOUT_MS} ms")


def write_prefs(path):
    path.write_text(
        """<?xml version="1.0" encoding="utf-8" standalone="yes" ?>
<map>
  <boolean name="has_completed_onboarding" value="true" />
  <boolean name="has_acknowledged_disclaimer" value="true" />
  <boolean name="fluid_cloud_enabled" value="false" />
  <boolean name="staged_cleanup_source_chosen" value="true" />
  <set name="staged_cleanup_sources"><string>external_primary|pictures/tabulabencha</string></set>
</map>""", encoding="utf-8")


def initialize_fresh_prefs(path, out):
    assert not pid(), "freshly installed target must not be running"
    # Never issue pm clear: asynchronous MediaProvider cleanup races fixture publication.
    app_state = shell("run-as", PACKAGE, "sh", "-c",
                      "for d in files shared_prefs databases; do if [ -d \"$d\" ]; then find \"$d\" -mindepth 1 -print; fi; done")
    (out / "fresh-app-state.txt").write_text(app_state, encoding="utf-8")
    assert not app_state, f"target private state is not empty: {app_state}"
    assert not media_store(), "fresh emulator MediaStore must be empty before initialization"
    for permission in ("READ_MEDIA_IMAGES", "READ_MEDIA_VISUAL_USER_SELECTED"):
        shell("pm", "grant", PACKAGE, "android.permission." + permission)
    shell("run-as", PACKAGE, "mkdir", "-p", "shared_prefs")
    subprocess.run(["adb", "shell", "-T", "run-as", PACKAGE, "tee", "shared_prefs/tabula_prefs.xml"],
                   input=path.read_bytes(), stdout=subprocess.DEVNULL, timeout=8, check=True)


def write_device_file(source, command, timeout=60):
    with source.open("rb") as stream:
        subprocess.run(["adb", "shell", "-T", command], stdin=stream, stdout=subprocess.DEVNULL,
                       timeout=timeout, check=True)


def seed_and_verify_preflight(out, fixtures, archive):
    shell_inventory = media_store()
    (out / "shell-inventory-after-reset.json").write_text(
        json.dumps(shell_inventory, indent=2), encoding="utf-8",
    )
    assert not shell_inventory, "each round requires an empty MediaStore before fixture insertion"
    (out / "media-appops.txt").write_text(
        shell("cmd", "appops", "get", PACKAGE, "READ_MEDIA_IMAGES"), encoding="utf-8",
    )
    shell("run-as", PACKAGE, "mkdir", "-p", "files")
    write_device_file(archive, shlex.join(("run-as", PACKAGE, "tee", f"files/{FIXTURE_ARCHIVE}")))
    status = shell(
        "am", "instrument", "-w", "-r", "-e", "class", f"{FIXTURE_TEST}#captureProductionInventory",
        f"{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner", timeout=300,
    )
    (out / "fixture-preflight-instrumentation.txt").write_text(status, encoding="utf-8")
    raw = adb("exec-out", "run-as", PACKAGE, "cat", f"files/{PREFLIGHT_REPORT}", raw=True)
    (out / PREFLIGHT_REPORT).write_bytes(raw)
    report = json.loads(raw)
    assert (
        "OK (1 test)" in status and "INSTRUMENTATION_STATUS_CODE: 0" in status
        and "captureProductionInventory" in status
    ), f"production-query preflight failed: {report.get('queryError', 'see instrumentation')}"
    assert report["package"] == PACKAGE and report["processUid"] == report["appUid"], report
    assert report["permission"] == "FULL", f"preflight media permission is {report['permission']}"
    inventory = exact_inventory(fixtures)
    expected_rows = {}
    for name, fixture in inventory.items():
        volume, media_id = fixture["identity"].split("|")
        expected_rows[name] = {
            "name": name, "identity": fixture["identity"], "relativePath": fixture["relativePath"],
            "uri": f"content://media/{volume}/images/media/{media_id}",
        }
    observed_rows = {item["name"]: item for item in report["rows"]}
    mismatch = [name for name in expected_rows.keys() & observed_rows.keys()
                if expected_rows[name] != observed_rows[name]]
    assert len(observed_rows) == len(report["rows"]) and observed_rows == expected_rows, (
        f"production query saw {len(report['rows'])}/{len(expected_rows)} rows. "
        f"Missing names: {sorted(expected_rows.keys() - observed_rows.keys())[:10]}. "
        f"Wrong identities or paths: {sorted(mismatch)[:10]}."
    )
    assert sorted(report["seedUris"]) == sorted(row["uri"] for row in expected_rows.values()), (
        "published fixture URIs differ from the production and shell inventory"
    )
    (out / "fixture-inventory.json").write_text(json.dumps(
        {name: {**entry, **inventory[name]} for name, entry in fixtures.items()}, indent=2), encoding="utf-8")
    return inventory, {"shellRows": len(inventory), "appRows": len(observed_rows), "permission": report["permission"]}


def sentinel_state(out, name, pending):
    uri = f"{PRIMARY_IMAGES}?includePending=1" if pending else PRIMARY_IMAGES
    data = shell("content", "query", "--uri", uri,
                 "--projection", "_id:_display_name:relative_path:volume_name:owner_package_name:is_pending:_data",
                 "--where", f"_display_name='{name}'")
    (out / f"sentinel-{'pending' if pending else 'published'}-row.txt").write_text(data, encoding="utf-8")
    match = SENTINEL_PATTERN.fullmatch(data)
    assert match, f"expected exactly one explicit-owner sentinel row: {data}"
    media_id, display_name, path, volume, owner, is_pending, file = match.groups()
    assert (display_name, path, volume, owner, int(is_pending)) == (
        name, f"Pictures/{SOURCE_A}/", "external_primary", "com.tabula.fixturepublisher", int(pending)
    ), f"sentinel owner, path, identity or publish state did not match: {data}"
    assert Path(file).parent.as_posix().endswith(f"/Pictures/{SOURCE_A}"), data
    return {"uri": f"{PRIMARY_IMAGES}/{media_id}", "owner": owner, "path": file}


def insert_sentinel(out, jpeg, fixture, trace):
    name = fixture["name"]
    helper = "com.tabula.fixturepublisher"
    shell("run-as", helper, "mkdir", "-p", "files")
    write_device_file(jpeg, shlex.join(("run-as", helper, "tee", "files/sentinel.jpg")))
    shell("run-as", helper, "rm", "-f", "files/result.json")
    response = shell("am", "broadcast", "-n", helper + "/.PublishReceiver", "--es", "name", name)
    (out / "sentinel-broadcast.txt").write_text(response, encoding="utf-8")
    raw = adb("exec-out", "run-as", helper, "cat", "files/result.json", raw=True)
    (out / "sentinel-publisher.json").write_bytes(raw)
    result = json.loads(raw)
    uid_lines = {}
    for package in (helper, PACKAGE):
        line = shell("cmd", "package", "list", "packages", "-U", package)
        uid_lines[package] = line
    (out / "sentinel-package-uids.json").write_text(json.dumps(uid_lines, indent=2), encoding="utf-8")
    def package_uid(package):
        matches = re.findall(r"^package:" + re.escape(package) + r"\s+uid:(\d+)\s*$", uid_lines[package], re.MULTILINE)
        assert len(matches) == 1, uid_lines[package]
        return int(matches[0])
    helper_uid, target_uid = package_uid(helper), package_uid(PACKAGE)
    assert result.get("uid") == helper_uid and result.get("owner") == helper and helper_uid != target_uid, uid_lines
    trace["packageUids"] = {helper: helper_uid, PACKAGE: target_uid}
    trace["publisher"] = result
    assert result.get("ok") and result.get("bytesWritten") == jpeg.stat().st_size, result
    published = sentinel_state(out, name, pending=False)
    assert published["uri"] == result["uri"], "publisher and MediaStore identity differ"
    digest = shell("sha256sum", published["path"]).split()[0]
    assert digest == fixture["sha256"], "published sentinel bytes differ"
    trace["writeSha256"] = digest
    trace["published"] = published


def clean_round(out, sentinel):
    status = shell("am", "instrument", "-w", "-r", "-e", "class", f"{FIXTURE_TEST}#cleanPublishedFixtures",
                   "-e", "sentinelName", sentinel, f"{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner",
                   timeout=120)
    (out / "fixture-cleanup-instrumentation.txt").write_text(status, encoding="utf-8")
    assert "OK (1 test)" in status and "INSTRUMENTATION_STATUS_CODE: 0" in status, status
    assert not media_store(), "fixture cleanup left MediaStore rows"


def run_round(out, fixtures, archive, fixture_root, late, pref_file, row):
    a = next(name for name, entry in fixtures.items() if entry["source"] == SOURCE_A)
    b = next(name for name, entry in fixtures.items() if entry["source"] == SOURCE_B)
    sentinel = late["name"]
    row["step"] = "fixture-preflight"
    initialize_fresh_prefs(pref_file, out)
    inventory, row["fixturePreflight"] = seed_and_verify_preflight(out, fixtures, archive)
    row["step"] = "cold-launch"
    shell("input", "keyevent", "KEYCODE_HOME")
    shell("am", "force-stop", PACKAGE)
    row["pidBeforeCold"] = pid()
    assert not row["pidBeforeCold"], row
    start = tick()
    cold = observe(out, "cold", start, fixtures, fixtures.keys(), launch(), cold=True)
    row["cold"] = {**cold, **inventory[cold["name"]], "libraryRows": len(inventory)}
    live = pid()
    assert live.isdigit(), live
    row["pidAfterCold"] = live

    row["step"] = "navigate-to-staging"
    settings = wait_control(out, "设置")
    settings_started = tick()
    tap(settings)
    nav = wait_control(out, "暂存清理")
    row["settingsNavigationMs"] = tick() - settings_started
    start = tick()
    tap(nav)
    before = observe(out, "staging-a", start, fixtures, {a}, "暂存清理", forbidden={b})
    row["navigation"] = {**before, **inventory[a]}

    row["step"] = "foreground-refresh-setup"
    setup_started = tick()
    shell("input", "keyevent", "KEYCODE_HOME")
    row["foregroundWhileInserting"] = wait_background(live)
    row["externalSentinel"] = {}
    insert_sentinel(out, fixture_root / SOURCE_A / sentinel, late, row["externalSentinel"])
    warm_fixtures = {**fixtures, sentinel: late}
    warm_inventory = exact_inventory(warm_fixtures)
    assert all(warm_inventory[name] == order for name, order in inventory.items()), "baseline MediaStore rows changed"
    warm_volume, warm_id = warm_inventory[sentinel]["identity"].split("|")
    assert warm_volume == "external_primary" and f"{PRIMARY_IMAGES}/{warm_id}" == row["externalSentinel"]["published"]["uri"]
    assert warm_inventory[sentinel]["order"] > warm_inventory[a]["order"], "sentinel must lead source A"
    row["sentinelIndexedMs"] = tick()
    row["foregroundFixtureSetupMs"] = row["sentinelIndexedMs"] - setup_started
    row["sentinelFixture"] = {**late, **warm_inventory[sentinel]}
    assert PACKAGE not in resumed_activity() and pid() == live

    row["step"] = "foreground-refresh"
    start = tick()
    warm = observe(out, "foreground", start, warm_fixtures, {sentinel}, launch(), forbidden={b})
    row["foreground"] = {**warm, **warm_inventory[sentinel], "libraryRows": len(warm_inventory)}
    row["pidAfterResume"] = pid()
    assert row["pidAfterResume"] == live, "resume restarted the process"

    row["step"] = "navigate-source-picker"
    swap = wait_control(out, "换来源")
    start = tick()
    tap(swap)
    pick = wait_control(out, SOURCE_B)
    row["sourcePickerNavigationMs"] = tick() - start
    pick_started = tick()
    tap(pick)
    confirm = wait_control(out, "查看 1 个来源的旧图")
    row["pickSourceMs"] = tick() - pick_started

    row["step"] = "switch-source"
    start = tick()
    tap(confirm)
    switched = observe(out, "switch", start, warm_fixtures, {b}, "查看 1 个来源的旧图",
                       forbidden={a, sentinel})
    saved = ET.fromstring(adb("exec-out", "run-as", PACKAGE, "cat", "shared_prefs/tabula_prefs.xml"))
    selection = [node.text for node in saved.findall("./set[@name='staged_cleanup_sources']/string")]
    assert selection == ["external_primary|pictures/tabulabenchb"], selection
    row["switch"] = {**switched, **warm_inventory[b], "libraryRows": len(warm_inventory),
                     "selectedSourceKeys": selection, "sourceProofReadMs": tick()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("size", type=int, choices=(100, 1000))
    parser.add_argument("rounds", type=int, choices=(1, 3))
    parser.add_argument("output", type=Path)
    parser.add_argument("--preflight-only", action="store_true")
    args = parser.parse_args()
    assert args.rounds == 1, "each round requires a fresh emulator; multi-round reuse is unsupported"
    out = args.output
    out.mkdir(parents=True, exist_ok=True)
    assert shell("getprop", "ro.kernel.qemu") == "1", "this measurement needs a fresh emulator"
    assert not media_store(), "emulator MediaStore must be empty"
    assert shell("pm", "path", PACKAGE).startswith("package:"), "debug APK must be installed"
    for key in ("ro.product.model", "ro.build.fingerprint", "ro.build.version.sdk", "ro.hardware"):
        (out / f"{key}.txt").write_text(shell("getprop", key), encoding="utf-8")
    for setting in ("size", "density"):
        (out / f"display-{setting}.txt").write_text(shell("wm", setting), encoding="utf-8")
    (out / "protocol.json").write_text(json.dumps(
        {"clock": "runner time.monotonic_ns, ms", "timeoutMs": OBSERVATION_TIMEOUT_MS,
         "commandTimeoutSeconds": COMMAND_TIMEOUT_S, "libraryRows": args.size,
         "roundsExpected": args.rounds, "apk": PACKAGE, "launchActivity": APP_ACTIVITY,
         "uiObservation": "sequential UiAutomator XML and screenshot; variable interval; timestamp at screenshot completion"},
        indent=2), encoding="utf-8")

    fixture_root = out / "fixture-files"
    fixtures = {entry["name"]: entry for entry in (
        save_fixture(fixture_root, SOURCE_A if i == 0 else SOURCE_B if i == 1 else BULK, i)
        for i in range(args.size)
    )}
    archive = fixture_root / FIXTURE_ARCHIVE
    with ZipFile(archive, "w", compression=ZIP_STORED) as bundle:
        for name, fixture in fixtures.items():
            path = f"{fixture['source']}/{name}"
            bundle.write(fixture_root / path, path)
    for index in range(1, args.rounds + 1):
        folder = out / f"round-{index}"
        folder.mkdir()
        prefs = folder / "initial-prefs.xml"
        write_prefs(prefs)
        late = save_fixture(fixture_root, SOURCE_A, args.size + index)
        row = {"round": index, "baselineLibraryRows": args.size, "valid": False}
        try:
            if args.preflight_only:
                initialize_fresh_prefs(prefs, folder)
                row["step"] = "fixture-preflight"
                _, row["fixturePreflight"] = seed_and_verify_preflight(folder, fixtures, archive)
            else:
                run_round(folder, fixtures, archive, fixture_root, late, prefs, row)
            row["valid"] = True
        except Exception as error:
            row["invalidReason"] = f"{type(error).__name__}: {error}"
            try:
                (folder / "failure.png").write_bytes(adb("exec-out", "screencap", "-p", raw=True))
            except (subprocess.TimeoutExpired, subprocess.CalledProcessError):
                pass
        finally:
            with (out / "rounds.jsonl").open("a", encoding="utf-8") as stream:
                stream.write(json.dumps(row, ensure_ascii=False) + "\n")
            print(json.dumps(row, ensure_ascii=False), flush=True)
            if index < args.rounds and row["valid"]:
                clean_round(folder, late["name"])
        if not row["valid"]:
            break
    return any(not json.loads(line)["valid"] for line in (out / "rounds.jsonl").read_text().splitlines())


if __name__ == "__main__":
    raise SystemExit(main())
