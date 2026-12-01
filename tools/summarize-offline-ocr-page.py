"""Extract and validate one cold UI measurement and its accepted scan segments."""
import json
import re
import sys
from pathlib import Path

folder = Path(sys.argv[1])
engine = sys.argv[2]
log = (folder / "metrics.txt").read_text()
rows = [
    json.loads(line.split("[ocr-large-ui-benchmark] ", 1)[1])
    for line in log.splitlines() if "[ocr-large-ui-benchmark] " in line
]
assert [row["phase"] for row in rows] == ["setup", "measure"], rows
sample = rows[1]
assert sample["cacheState"] == "cold" and sample["mode"] == "segmented"
assert sample["ocrAttempts"] == sample["decodedCount"] == sample["candidateCount"] == 96
assert sample["cacheHits"] == 0 and len(sample["continueClicks"]) == 3
assert not sample["textAssist"] and 0 < sample["pageElapsedMs"] <= sample["fullScanMs"]
assert 0 < sample["processPeakBeforeClickKiB"] <= sample["processPeakAtCompletionKiB"]
details = [
    dict(re.findall(r"(\w+)=([^\s]+)", line))
    for line in log.splitlines() if "OfflineOcrSegment" in line
]
assert [int(segment["checked"]) for segment in details] == [24, 48, 72, 96], details
expected_prefix = "tesseract4android-" if engine == "tesseract" else "pp-ocrv5-"
assert all(segment["engine"].lower().startswith(expected_prefix) for segment in details), details
if engine == "tesseract":
    assert [int(segment["tessTotalInstances"]) for segment in details] == [1, 1, 1, 1], details
    assert sum(int(segment["tessInitFailures"]) for segment in details) == 0, details
    assert sum(int(segment["tessExtractionFailures"]) for segment in details) == 0, details
if engine == "ppocr":
    init_events = [
        dict(re.findall(r"(\w+)=([^\s]+)", line))
        for line in log.splitlines() if "PpOcrExperiment" in line and "event=initialize" in line
    ]
    assert len(init_events) == 1 and init_events[0]["result"] == "ready", init_events
    extract_events = [
        dict(re.findall(r"(\w+)=([^\s]+)", line))
        for line in log.splitlines() if "PpOcrExperiment" in line and "event=extract" in line
    ]
    assert len(extract_events) == 96, len(extract_events)
    assert all(event["result"] in {"Success", "Empty"} for event in extract_events), extract_events
    sample["candidateInitialization"] = init_events[0]
    sample["candidateExtractCounts"] = {
        result: sum(event["result"] == result for event in extract_events)
        for result in ("Success", "Empty")
    }
sample["engineSegments"] = details
print(json.dumps(sample, indent=2, ensure_ascii=False))
