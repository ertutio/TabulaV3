#!/usr/bin/env python3
"""Validate cold OCR evidence and compare serial and dual workers."""

import json
import math
from pathlib import Path
import re
import statistics
import sys


TRIALS = ("A1", "B1", "B2", "A2")
PAIRS = (("A1", "B1"), ("A2", "B2"))
LISTS = ("ordered", "recommended", "lowerPriority", "uncertain", "excluded")
VERDICT = ("id", "category", "expiry", "deadlineMillis", "isProtectionExclusion",
           "isCleanable", "recommendation", "expectedProtected")
SMALL_FIXTURES = (
    7, 8, 11, 15, 19, 21, 25, 27, 34, 37, 42, 48,
    51, 52, 55, 57, 58, 59, 66, 74, 79, 85, 87, 93,
)
REFERENCE_FINGERPRINT = "google/sdk_gphone64_x86_64/emu64xa:16/BE2A.250530.026.F3/13894323:userdebug/dev-keys"


def require(condition, explanation):
    if not condition:
        raise ValueError(explanation)


def read(path):
    return path.read_text(encoding="utf-8").strip()


def positive_integer(value):
    return type(value) is int and value > 0


def validate_host(root):
    fingerprint = read(root / "build-fingerprint.txt")
    require(re.fullmatch(r"google/sdk_gphone64_x86_64/[^:]+:16/[^/]+/[^:]+:.+", fingerprint),
            f"Unexpected API 36 Google x86_64 device fingerprint: {fingerprint}")
    boot = read(root / "boot-id.txt")
    require(re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", boot), "Missing emulator boot ID")
    require(read(root / "sdk.txt") == "36" and read(root / "abi.txt") == "x86_64", "Incorrect device SDK/ABI")
    digests = read(root / "apk-sha256.txt").splitlines()
    require(len(digests) == 2 and all(re.fullmatch(r"[0-9a-f]{64}  .+\.apk", row) for row in digests),
            "Missing app or instrumentation APK digest")
    return fingerprint, boot


def validate_samples(samples, ids, workers):
    require(len(samples) == len(ids) and {row["id"] for row in samples} == ids, "Wrong decoded sample IDs")
    for row in samples:
        for field in ("worker", "decodedWidth", "decodedHeight", "decodeNanos", "nativeStartNanos", "nativeEndNanos"):
            require(positive_integer(row[field]), f"Invalid native sample {field}")
        require(row["nativeStartNanos"] < row["nativeEndNanos"], "Invalid native call interval")
        require(re.fullmatch(r"[0-9a-f]{64}", row["textSha256"]), "Missing normalized OCR text digest")
        require(type(row["confidence"]) in (int, float) and math.isfinite(row["confidence"]),
                "Missing native OCR confidence")
    require({row["worker"] for row in samples} == workers, "Wrong observed worker utilization")
    worker_calls = {}
    for worker in workers:
        calls = sorted((row["nativeStartNanos"], row["nativeEndNanos"])
                       for row in samples if row["worker"] == worker)
        require(all(end <= next_start for (_, end), (next_start, _) in zip(calls, calls[1:])),
                "One worker has overlapping native calls")
        worker_calls[worker] = calls
    overlap = max((min(a_end, b_end) - max(a_start, b_start)
                   for a_start, a_end in worker_calls[1] for b_start, b_end in worker_calls.get(2, [])),
                  default=0)
    require(workers == {1} or overlap > 0, "Dual workers never overlapped in native OCR")
    return {"workerCalls": {str(worker): len(calls) for worker, calls in worker_calls.items()},
            "longestNativeOverlapNs": overlap}


def validate_trial(root, count, label, fingerprint, boot):
    folder = root / str(count) / label
    require(read(folder / "instrumentation-exit.txt") == "0"
            and "OK (1 test)" in read(folder / "instrumentation.txt").splitlines(), "Instrumentation failed")
    require(read(folder / "build-fingerprint.txt") == fingerprint
            and read(folder / "boot-id.txt") == read(folder / "boot-id-after.txt") == boot
            and read(folder / "abi.txt") == "x86_64" and read(folder / "sdk.txt") == "36",
            "Emulator identity changed")
    row = json.loads(read(folder / "result.json"))
    workers = {1} if label.startswith("A") else {1, 2}
    require(row["status"] == "ok" and row["mode"] == label[0] and row["parallelism"] == len(workers),
            "Wrong result status or OCR mode")
    require(row["textAssist"] is False and row["candidateCount"] == row["ocrAttempts"] == count
            and row["cacheHits"] == 0, "Result is not a complete cold scan")
    require(re.fullmatch(r"[0-9a-f]{64}", row["fixtureDigest"]), "Invalid ordered fixture digest")
    require(positive_integer(row["frozenNowMillis"]) and isinstance(row["timeZone"], str) and row["timeZone"],
            "Missing frozen clock")
    entry = row["entryElapsedRealtimeMs"]
    first = row["firstEligibleElapsedRealtimeMs"]
    completion = row["completionElapsedRealtimeMs"]
    require(all(map(positive_integer, (entry, first, completion))) and entry < first <= completion
            and row["pageElapsedMs"] == first - entry and row["fullScanMs"] == completion - entry,
            "Invalid first-eligible or full page timing")
    require(positive_integer(row["processPeakBeforeClickKiB"])
            and row["processPeakAtCompletionKiB"] >= row["processPeakBeforeClickKiB"], "Invalid peak RSS")
    clicks = row["continueClicks"]
    require(row["continuePollIntervalMs"] == 50
            and [item["checked"] for item in clicks] == list(range(24, count, 24)),
            "Wrong Continue protocol")
    click_times = [item["elapsedMs"] for item in clicks]
    require(all(0 < time < row["fullScanMs"] for time in click_times)
            and click_times == sorted(set(click_times)), "Invalid Continue click timing")
    candidates = row["candidates"]
    candidate_ids = [item["id"] for item in candidates]
    fixtures = SMALL_FIXTURES if count == 24 else range(1, 97)
    ids = {f"fixture-{index:03}" for index in fixtures}
    require(len(candidate_ids) == count and set(candidate_ids) == ids, "Wrong candidate IDs")
    for item in candidates:
        require(all(key in item for key in (*VERDICT, "ocrConfidence")), "Missing candidate verdict fields")
        require(all(type(item[key]) is bool for key in ("isProtectionExclusion", "isCleanable", "expectedProtected")),
                "Invalid candidate protection fields")
        confidence = item["ocrConfidence"]
        require(confidence is None or (type(confidence) in (int, float) and math.isfinite(confidence)),
                "Invalid analyzed OCR confidence")
    final = row["finalLists"]
    for key in LISTS:
        require(isinstance(final[key], list) and len(set(final[key])) == len(final[key])
                and set(final[key]) <= ids, f"Invalid {key} list")
    require(final["ordered"] == final["recommended"] + final["lowerPriority"], "Invalid final batch order")
    expected = [item for item in candidates if item["expectedProtected"]]
    require(len(expected) == (8 if count == 24 else 20), "Wrong expected-protected fixture count")
    protection_failures = [item["id"] for item in expected
                           if not item["isProtectionExclusion"] or item["isCleanable"]
                           or item["id"] not in final["excluded"]
                           or any(item["id"] in final[key] for key in ("recommended", "lowerPriority", "uncertain"))]
    require([sample["id"] for sample in row["samples"]] == candidate_ids, "OCR sample order differs from candidates")
    sample_stats = validate_samples(row["samples"], ids, workers)
    summary = {"firstEligibleMs": first - entry, "fullPageMs": completion - entry,
               "peakRssKiB": row["processPeakAtCompletionKiB"], "attempts": count, "hits": 0,
               "expectedProtected": len(expected), "protectionFailures": protection_failures, **sample_stats}
    return row, summary


def compare(reference, trial):
    require(all(trial[key] == reference[key] for key in ("fixtureDigest", "frozenNowMillis", "timeZone")),
            "Fixture or frozen clock changed between trials")
    baseline_candidates = {item["id"]: item for item in reference["candidates"]}
    baseline_samples = {item["id"]: item for item in reference["samples"]}
    verdict_changes = {}
    for item in trial["candidates"]:
        candidate_id = item["id"]
        fields = [field for field in VERDICT if item[field] != baseline_candidates[candidate_id][field]]
        if fields:
            verdict_changes[candidate_id] = fields
    return {
        "verdictChanges": verdict_changes,
        "candidateOrderChanged": [item["id"] for item in reference["candidates"]]
        != [item["id"] for item in trial["candidates"]],
        "finalListsChanged": [key for key in LISTS if reference["finalLists"][key] != trial["finalLists"][key]],
        "normalizedTextHashChanges": [sample["id"] for sample in trial["samples"]
                                      if sample["textSha256"] != baseline_samples[sample["id"]]["textSha256"]],
        "nativeConfidenceChanges": [sample["id"] for sample in trial["samples"]
                                    if sample["confidence"] != baseline_samples[sample["id"]]["confidence"]],
        "analyzedConfidenceChanges": [item["id"] for item in trial["candidates"]
                                      if item["ocrConfidence"] != baseline_candidates[item["id"]]["ocrConfidence"]],
    }


def evaluate(count, trials, comparisons):
    failures = []
    for label, summary in trials.items():
        if summary["protectionFailures"]:
            failures.append(f"{label}: expected-protected candidates were not excluded")
    for label, diff in comparisons.items():
        if diff["verdictChanges"] or diff["candidateOrderChanged"] or diff["finalListsChanged"]:
            failures.append(f"{label}: final verdict or order differs from A1")
    pairs = []
    for a, b in PAIRS:
        serial, dual = trials[a], trials[b]
        before = serial["fullPageMs"]
        after = dual["fullPageMs"]
        first_delta = dual["firstEligibleMs"] - serial["firstEligibleMs"]
        original_rss = serial["peakRssKiB"]
        experiment_rss = dual["peakRssKiB"]
        if experiment_rss * 100 > original_rss * 115:
            failures.append(f"{a}/{b}: peak RSS grew more than 15%")
        if count == 24 and after > before:
            failures.append(f"{a}/{b}: dual was slower")
        if count == 96 and after * 100 > before * 90:
            failures.append(f"{a}/{b}: full-page improvement below 10%")
        if count == 96 and first_delta > 500:
            failures.append(f"{a}/{b}: first eligible result regressed more than 500 ms")
        pairs.append({"serial": a, "dual": b, "fullPageImprovementPct": 100 * (before - after) / before,
                      "firstEligibleDeltaMs": first_delta,
                      "peakRssGrowthPct": 100 * (experiment_rss - original_rss) / original_rss})
    serial_median = statistics.median(trials[label]["fullPageMs"] for label, _ in PAIRS)
    dual_median = statistics.median(trials[label]["fullPageMs"] for _, label in PAIRS)
    if count == 24 and dual_median * 100 > serial_median * 85:
        failures.append("Full-page median improvement below 15%")
    return {"status": "negative" if failures else "pass", "candidateCount": count, "failures": failures,
            "medianFullPageImprovementPct": 100 * (serial_median - dual_median) / serial_median,
            "trials": trials, "comparisonsToA1": comparisons, "pairs": pairs}


def gate(root, count):
    fingerprint, boot = validate_host(root)
    rows, summaries = {}, {}
    for label in TRIALS:
        try:
            rows[label], summaries[label] = validate_trial(root, count, label, fingerprint, boot)
        except (OSError, ValueError, TypeError, KeyError) as failure:
            raise ValueError(f"{label}: {failure}") from failure
    differences = {label: compare(rows["A1"], rows[label]) for label in TRIALS[1:]}
    result = evaluate(count, summaries, differences)
    result["device"] = {"fingerprint": fingerprint, "bootId": boot,
                        "matches119Fingerprint": fingerprint == REFERENCE_FINGERPRINT}
    return result


def write_json(path, data):
    path.write_text(json.dumps(data, indent=2, allow_nan=False) + "\n", encoding="utf-8")


def main(root, count):
    try:
        result = gate(root, count)
    except (OSError, ValueError, TypeError, KeyError) as failure:
        result = {"status": "invalid", "candidateCount": count, "reason": str(failure)}
    write_json(root / str(count) / "gate.json", result)
    outcome = {key: result[key] for key in ("status", "candidateCount", "reason", "failures") if key in result}
    if count == 24 and result["status"] == "pass":
        outcome["status"] = "pending_96"
    write_json(root / "outcome.json", outcome)
    print(json.dumps(outcome, indent=2))
    return int(result["status"] == "invalid")


if __name__ == "__main__":
    sys.exit(main(Path(sys.argv[1]), int(sys.argv[2])))
