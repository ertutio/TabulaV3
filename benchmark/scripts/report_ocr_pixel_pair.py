"""Evaluate the two same-device OCR pairs and emit the complete review record."""

import argparse
import json
from pathlib import Path
import re
import unicodedata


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


def read_side(path):
    entry = marker(path / "entry/stdout.txt", "[ocr-large-ui-benchmark]")
    bulk = marker(path / "bulk/stdout.txt", "[ocr-large-benchmark]")
    quality = marker(path / "quality/stdout.txt", "[ocr-pixel-quality]")
    assert [row["phase"] for row in entry] == ["setup", "measure", "measure"], entry
    assert [row["phase"] for row in bulk] == ["setup", "measure", "measure"], bulk
    assert len(quality) == 105, len(quality)
    assert quality[0]["phase"] == "setup" and quality[-1]["phase"] == "complete", quality[:1]
    items = {(row["suite"], row["id"]): row for row in quality[1:-1]}
    assert len(items) == len(quality) - 2
    assert sum(suite == "large" for suite, _ in items) == 96
    assert sum(suite == "mini" for suite, _ in items) == 7
    assert all(row["phase"] == "item" for row in items.values())
    entry = phase(entry, "measure", "cacheState")
    bulk = phase(bulk, "measure", "pass")
    for measurements in (entry, bulk):
        for state, expected in (("cold", (96, 0)), ("warm", (0, 96))):
            row = measurements[state]
            assert (row["ocrAttempts"], row["cacheHits"]) == expected, row
    assert entry["cold"]["pageElapsedMs"] > 0 and entry["warm"]["pageElapsedMs"] > 0
    assert bulk["cold"]["decodedCount"] == 96
    return entry, bulk, items


def evaluate(root):
    orders = []
    problems = []
    previous_provenance = None
    for order in ("AB", "BA"):
        path = root / f"OcrPixelPair-raw-{order}"
        device_gate = json.loads((path / "gate.json").read_text(encoding="utf-8"))
        assert device_gate["passed"] is True, (order, device_gate.get("errors"))
        job = json.loads((path / "job.json").read_text(encoding="utf-8"))
        builds = json.loads((path / "build.json").read_text(encoding="utf-8"))
        fixtures = json.loads((path / "fixture-sha256.json").read_text(encoding="utf-8"))
        assert job["order"] == order, job["order"]
        provenance = (job["runId"], job["runAttempt"], builds, fixtures)
        if previous_provenance is not None:
            assert provenance == previous_provenance, "AB and BA provenance differ"
        previous_provenance = provenance
        base_entry, base_bulk, base = read_side(path / "baseline")
        test_entry, test_bulk, test = read_side(path / "experiment")
        assert base.keys() == test.keys()
        assert base_bulk["cold"]["hiResDecodedCount"] == 46
        assert test_bulk["cold"]["hiResDecodedCount"] == 0
        comparisons = []
        for key in sorted(base):
            before, after = base[key], test[key]
            for field in ("source", "sha256", "sourceWidth", "sourceHeight",
                          "expectedCategory", "expectedTier", "expectedDeadlineDate", "expectedRawDate", "expectedExpiry",
                          "mustKeepProtected", "goldenLines"):
                assert before[field] == after[field], (key, field)
            source = (before["sourceWidth"], before["sourceHeight"])
            expected = tuple(value // 2 for value in source) if max(source) > 2400 else source
            assert (before["decodedWidth"], before["decodedHeight"]) == source, key
            assert (after["decodedWidth"], after["decodedHeight"]) == expected, key
            assert before["nativeNanos"] > 0 and after["nativeNanos"] > 0, key
            lost = sorted(matched_lines(before) - matched_lines(after))
            failures = []
            if lost:
                failures.append("lost-golden-lines")
            if before["ocrStatus"] == "success" and after["ocrStatus"] != "success":
                failures.append("lost-ocr")
            if before["category"] != after["category"]:
                failures.append("category-changed")
            if before["tier"] != after["tier"]:
                failures.append("tier-changed")
            if before["expiry"] != after["expiry"]:
                failures.append("expiry-changed")
            if before["deadlineMillis"] != after["deadlineMillis"]:
                failures.append("deadline-time-changed")
            if before["deadlineDate"] != after["deadlineDate"]:
                failures.append("deadline-date-changed")
            if before["rawDate"] and before["rawDate"] != after["rawDate"]:
                failures.append("recognized-date-changed")
            if after["mustKeepProtected"]:
                if before["tier"] != "KEEP" or after["tier"] != "KEEP":
                    failures.append("protected-not-keep")
                if set(before["signals"]) - set(after["signals"]):
                    failures.append("protected-signal-lost")
            if (after["expectedTier"].upper() != "RECOMMEND"
                    and after["tier"] == "RECOMMEND"):
                failures.append("unexpected-recommend")
            if after["suite"] == "mini":
                if after["category"] != after["expectedCategory"]:
                    failures.append("mini-category")
                if after["expectedRawDate"] and after["rawDate"] != after["expectedRawDate"]:
                    failures.append("mini-text-date")
                if after["tier"] != after["expectedTier"].upper():
                    failures.append("mini-tier")
                if after.get("expectedExpiry") and after["expiry"] != after["expectedExpiry"].upper():
                    failures.append("mini-expiry")
                if after["expectedDeadlineDate"] != after["deadlineDate"]:
                    failures.append("mini-deadline")
                if set(after["goldenLines"]) - matched_lines(after):
                    failures.append("mini-key-text")
            if failures:
                problems.append({"order": order, "suite": key[0], "id": key[1], "failures": failures})
            comparisons.append({
                "baseline": before,
                "experiment": after,
                "lostGoldenLines": lost,
                "baselineUnmatchedGoldenLines": sorted(set(before["goldenLines"]) - matched_lines(before)),
                "experimentUnmatchedGoldenLines": sorted(set(after["goldenLines"]) - matched_lines(after)),
                "failures": failures,
            })
        if test_bulk["cold"]["nativeRecognitionMs"] >= base_bulk["cold"]["nativeRecognitionMs"]:
            problems.append({"order": order, "failures": ["no-cold-native-improvement"]})
        orders.append({
            "order": order,
            "entry": {"baseline": base_entry, "experiment": test_entry},
            "bulk": {"baseline": base_bulk, "experiment": test_bulk},
            "items": comparisons,
        })
    return {"passed": not problems, "problems": problems, "orders": orders}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    try:
        result = evaluate(args.input)
    except (AssertionError, KeyError, ValueError, OSError) as error:
        result = {"passed": False, "inputError": f"{type(error).__name__}: {error}"}
    (args.output / "report.json").write_text(
        json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    lines = ["# OCR decode-pixel pairs", ""]
    if "inputError" in result:
        lines += ["Raw evidence did not pass validation.", "", result["inputError"]]
    else:
        lines += ["| Order | Cold native ms A → B | Cold page ms A → B | Reopen page ms A → B |",
                  "| --- | ---: | ---: | ---: |"]
        for pair in result["orders"]:
            bulk = [pair["bulk"][side]["cold"]["nativeRecognitionMs"]
                    for side in ("baseline", "experiment")]
            page = [[pair["entry"][side][state]["pageElapsedMs"] for side in ("baseline", "experiment")]
                    for state in ("cold", "warm")]
            lines.append(f"| {pair['order']} | {bulk[0]:.2f} → {bulk[1]:.2f} | "
                         f"{page[0][0]} → {page[0][1]} | {page[1][0]} → {page[1][1]} |")
        lines += ["", f"Gate {'passed' if result['passed'] else 'failed'}. "
                      "Per-image OCR, classification, quality differences and dimensions are in report.json."]
        for problem in result["problems"]:
            lines.append(f"- {problem['order']} {problem.get('id', '')} "
                         + ", ".join(problem["failures"]))
    summary = "\n".join(lines) + "\n"
    (args.output / "README.md").write_text(summary, encoding="utf-8")
    print(summary)
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
