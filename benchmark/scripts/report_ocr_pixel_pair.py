"""Evaluate same-device OCR quality and performance evidence."""

import argparse
from collections import Counter
import json
from pathlib import Path
import unicodedata


SIDES = ("baseline", "experiment")
HIGH_SOURCE = (1440, 2560)
HIGH_EXPERIMENT = (1080, 1920)


def marker(path, tag):
    with path.open(encoding="utf-8") as stream:
        return [json.loads(line.split(tag + " ", 1)[1])
                for line in stream if tag + " " in line]


def canonical(value):
    return "".join(c for c in unicodedata.normalize("NFKC", value).casefold()
                   if c.isalnum())


def matched_lines(row):
    text = canonical("".join(row["ocrLines"]))
    return {line for line in row["goldenLines"] if canonical(line) and canonical(line) in text}


def phase(rows, name, state_key=None):
    entries = [row for row in rows if row["phase"] == name]
    if state_key:
        assert len(entries) == 2, (name, entries)
        result = {row[state_key]: row for row in entries}
        assert result.keys() == {"cold", "warm"}, result
        return result
    assert len(entries) == 1, (name, entries)
    return entries[0]


def read_quality(path, large_count):
    quality = marker(path / "quality/stdout.txt", "[ocr-pixel-quality]")
    assert [row["phase"] for row in quality] == (
        ["setup"] + ["item"] * (large_count + 7) + ["complete"]
    ), (path, "quality phases")
    for row in (quality[0], quality[-1]):
        assert (row["largeCount"], row["miniCount"]) == (large_count, 7), (path, row)
    items = {(row["suite"], row["id"]): row for row in quality[1:-1]}
    assert len(items) == len(quality) - 2
    expected = {"large": large_count, "mini": 7} if large_count else {"mini": 7}
    assert Counter(suite for suite, _ in items) == expected, (path, "quality suites")
    return items


def read_performance(path):
    entry = marker(path / "entry/stdout.txt", "[ocr-large-ui-benchmark]")
    bulk = marker(path / "bulk/stdout.txt", "[ocr-large-benchmark]")
    assert [row["phase"] for row in entry] == ["setup", "measure", "measure"], entry
    assert [row["phase"] for row in bulk] == ["setup", "measure", "measure"], bulk
    entry = phase(entry, "measure", "cacheState")
    bulk = phase(bulk, "measure", "pass")
    for measurements in (entry, bulk):
        for state, expected in (("cold", (96, 0)), ("warm", (0, 96))):
            row = measurements[state]
            assert (row["ocrAttempts"], row["cacheHits"]) == expected, row
    assert entry["cold"]["pageElapsedMs"] > 0 and entry["warm"]["pageElapsedMs"] > 0
    assert bulk["cold"]["decodedCount"] == 96
    assert bulk["cold"]["hiResDecodedCount"] == 46
    assert bulk["warm"]["decodedCount"] == bulk["warm"]["hiResDecodedCount"] == 0
    for state, expected_positive in (("cold", True), ("warm", False)):
        for field in ("decodeMs", "nativeRecognitionMs"):
            value = bulk[state][field]
            assert (value > 0 if expected_positive else value == 0), (path, state, field, value)
    return entry, bulk


def load_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def load_pair(root, label, order, mode):
    path = root / f"OcrPixelPair-raw-{label}"
    device_gate = load_json(path / "gate.json")
    assert device_gate["passed"] is True, (label, device_gate.get("errors"))
    job = load_json(path / "job.json")
    assert (job["order"], job["mode"]) == (order, mode), (label, job)
    builds = load_json(path / "build.json")
    fixtures = load_json(path / "fixture-sha256.json")
    provenance = {
        "runId": job["runId"],
        "runAttempt": job["runAttempt"],
        "builds": builds,
        "fixtures": fixtures,
    }
    return path, provenance


def mini_failures(row, side):
    failures = []
    for field, expected in (
        ("category", row["expectedCategory"]),
        ("rawDate", row["expectedRawDate"]),
        ("tier", row["expectedTier"].upper()),
        ("expiry", row["expectedExpiry"].upper()),
        ("deadlineDate", row["expectedDeadlineDate"]),
    ):
        if row[field] != expected:
            failures.append(f"mini-{side}-{field}")
    # Exact tiny text is an absolute requirement. Other lines are checked for loss
    # against the same-run baseline, which can already misread non-deadline text.
    if row["id"].startswith("native-tiny-") and set(row["goldenLines"]) - matched_lines(row):
        failures.append(f"mini-{side}-key-text")
    if row["ocrStatus"] != "success":
        failures.append(f"mini-{side}-ocr-status")
    return failures


def compare_quality(path, order, large_count):
    problems = []
    base = read_quality(path / "baseline", large_count)
    test = read_quality(path / "experiment", large_count)
    assert base.keys() == test.keys(), (order, "baseline and experiment fixture IDs differ")
    comparisons = []
    source_counts = Counter()
    for key in sorted(base):
        before, after = base[key], test[key]
        for field in ("source", "sha256", "sourceWidth", "sourceHeight", "kind", "savedDaysAgo",
                      "expectedCategory", "expectedTier", "expectedDeadlineDate", "expectedRawDate",
                      "expectedExpiry", "mustKeepProtected", "goldenLines"):
            assert before[field] == after[field], (order, key, field)
        source = (before["sourceWidth"], before["sourceHeight"])
        source_counts[(key[0], source)] += 1
        expected = HIGH_EXPERIMENT if source == HIGH_SOURCE else source
        for row in (before, after):
            assert row["nativeNanos"] > 0 and row["decodeNanos"] > 0, (order, key)
        baseline_unmatched = set(before["goldenLines"]) - matched_lines(before)
        experiment_unmatched = set(after["goldenLines"]) - matched_lines(after)
        lost = sorted(experiment_unmatched - baseline_unmatched)
        failures = []
        if (before["decodedWidth"], before["decodedHeight"]) != source:
            failures.append("baseline-decode-dimensions")
        if (after["decodedWidth"], after["decodedHeight"]) != expected:
            failures.append("experiment-decode-dimensions")
        if lost:
            failures.append("lost-golden-lines")
        if before["ocrStatus"] == "success" and after["ocrStatus"] != "success":
            failures.append("lost-ocr")
        for field, failure in (
            ("category", "category-changed"), ("tier", "tier-changed"),
            ("expiry", "expiry-changed"), ("deadlineMillis", "deadline-time-changed"),
            ("deadlineDate", "deadline-date-changed"),
        ):
            if before[field] != after[field]:
                failures.append(failure)
        if before["rawDate"] and before["rawDate"] != after["rawDate"]:
            failures.append("recognized-date-changed")
        if after["mustKeepProtected"]:
            if before["tier"] != "KEEP" or after["tier"] != "KEEP":
                failures.append("protected-not-keep")
            if set(before["signals"]) - set(after["signals"]):
                failures.append("protected-signal-lost")
        if after["expectedTier"].upper() != "RECOMMEND" and after["tier"] == "RECOMMEND":
            failures.append("unexpected-recommend")
        if key[0] == "mini":
            failures.extend(mini_failures(before, "baseline"))
            failures.extend(mini_failures(after, "experiment"))
        if failures:
            problems.append({"order": order, "suite": key[0], "id": key[1], "failures": failures})
        comparisons.append({
            "baseline": before,
            "experiment": after,
            "lostGoldenLines": lost,
            "baselineUnmatchedGoldenLines": sorted(baseline_unmatched),
            "experimentUnmatchedGoldenLines": sorted(experiment_unmatched),
            "failures": failures,
        })
    expected_counts = {("mini", HIGH_SOURCE): 7}
    if large_count:
        expected_counts.update({("large", HIGH_SOURCE): 46, ("large", (720, 1280)): 50})
    assert source_counts == expected_counts, (order, source_counts)
    return {"order": order, "items": comparisons}, problems


def compare_performance(path, pair):
    pair["entry"], pair["bulk"] = {}, {}
    for side in SIDES:
        pair["entry"][side], pair["bulk"][side] = read_performance(path / side)
    pair["deltaMs"] = {}
    for state in ("cold", "warm"):
        pair["deltaMs"][state] = {
            field: pair[suite]["experiment"][state][field] - pair[suite]["baseline"][state][field]
            for suite, field in (
                ("bulk", "decodeMs"), ("bulk", "nativeRecognitionMs"), ("entry", "pageElapsedMs"),
            )
        }


def evaluate(root, quality_only=False):
    quality_path, provenance = load_pair(root, "quality", "AB", "quality")
    mini, quality_problems = compare_quality(quality_path, "quality", 0)
    timing_problems = []
    orders = []
    if not quality_only:
        for order in ("AB", "BA"):
            path, full_provenance = load_pair(root, order, order, "full")
            assert full_provenance == provenance, (order, "artifact provenance differs from quality stage")
            pair, problems = compare_quality(path, order, 96)
            quality_problems.extend(problems)
            compare_performance(path, pair)
            if pair["deltaMs"]["cold"]["nativeRecognitionMs"] >= 0:
                timing_problems.append({"order": order, "failures": ["no-cold-native-improvement"]})
            orders.append(pair)
    return {
        "passed": not quality_problems and not timing_problems,
        "qualityPassed": not quality_problems,
        "performancePassed": None if quality_only else not timing_problems,
        "provenance": provenance,
        "qualityStage": mini,
        "problems": quality_problems + timing_problems,
        "orders": orders,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("positional_input", nargs="?", type=Path)
    parser.add_argument("positional_output", nargs="?", type=Path)
    parser.add_argument("--input", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--quality-only", action="store_true")
    args = parser.parse_args()
    if (args.input or args.output) and (args.positional_input or args.positional_output):
        parser.error("provide input and output either as options or as positional arguments")
    source = args.input or args.positional_input
    destination = args.output or args.positional_output
    if source is None or destination is None:
        parser.error("input and output directories are required")
    destination.mkdir(parents=True, exist_ok=True)
    try:
        result = evaluate(source, args.quality_only)
    except (AssertionError, KeyError, TypeError, ValueError, OSError) as error:
        result = {"passed": False, "inputError": f"{type(error).__name__}: {error}"}
    (destination / "report.json").write_text(
        json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    lines = ["# OCR decode-pixel pairs", ""]
    if "inputError" in result:
        lines += ["Raw evidence did not pass validation.", "", result["inputError"]]
    else:
        lines.append(f"Quality gate {'passed' if result['qualityPassed'] else 'failed'}.")
        if result["orders"]:
            lines += [
                f"Cold native timing gate {'passed' if result['performancePassed'] else 'failed'}.",
                "",
                "| Order | Cache | Bulk decode ms A → B (Δ) | Bulk native ms A → B (Δ) | "
                "Real entry ms A → B (Δ) |",
                "| --- | --- | ---: | ---: | ---: |",
            ]
            for pair in result["orders"]:
                for state in ("cold", "warm"):
                    measurements = []
                    for suite, field in (
                        ("bulk", "decodeMs"), ("bulk", "nativeRecognitionMs"), ("entry", "pageElapsedMs"),
                    ):
                        before, after = (pair[suite][side][state][field] for side in SIDES)
                        delta = pair["deltaMs"][state][field]
                        measurements.append(f"{before:.2f} → {after:.2f} ({delta:+.2f})")
                    lines.append(f"| {pair['order']} | {state} | " + " | ".join(measurements) + " |")
            lines += ["", "Real entry timings describe these runs. Δ is experiment minus baseline."]
            for state in ("cold", "warm"):
                deltas = [pair["deltaMs"][state]["pageElapsedMs"] for pair in result["orders"]]
                if min(deltas) < 0 < max(deltas):
                    lines.append(f"The {state} real-entry runs moved in opposite directions.")
        lines += ["", "Per-image OCR, classification, quality differences and dimensions are in report.json."]
        for problem in result["problems"]:
            lines.append(f"- {problem['order']} {problem.get('id', '')} "
                         + ", ".join(problem["failures"]))
    summary = "\n".join(lines) + "\n"
    (destination / "README.md").write_text(summary, encoding="utf-8")
    print(summary)
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
