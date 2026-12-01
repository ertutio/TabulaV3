"""Render the quality JSONL into a readable evidence artifact."""
import json
import sys
from collections import defaultdict
from pathlib import Path

source, expected = sys.argv[1], int(sys.argv[2])
rows = [json.loads(line) for line in Path(source).read_text(encoding="utf-8").splitlines()]
assert rows[0]["phase"] == "setup" and rows[0]["count"] == expected, rows[:1]
assert rows[-1]["phase"] == "complete", rows[-1:]
paired = defaultdict(list)
for row in rows[1:-1]:
    assert row["phase"] == "item", row
    paired[row["id"]].append(row)
assert len(paired) == expected
print("# Offline OCR classification comparison\n")
print(f"Reference clock {rows[0]['referenceMillis']} ({rows[0]['timeZone']}).\n")
def fence(text):
    return text.replace("|", "\\|").replace("\n", " ")

def verdict(row):
    return " / ".join(str(row[key] or "—") for key in
                      ("category", "recommendation", "expiry", "deadlineDate"))
for fixture, (a, b) in paired.items():
    assert a["engineId"].startswith("tesseract4android-") and b["engineId"].startswith("pp-ocrv5-")
    for field in ("sha256", "decodedWidth", "decodedHeight", "decodeNanos"):
        assert a[field] == b[field], (fixture, field)
    print(f"## {fixture}\n")
    print(f"- Gold {a['expectedTier']}; deadline {a['expectedDeadlineDate'] or '—'}.")
    print(f"- A {verdict(a)}; read date {a['rawDate'] or '—'}.")
    print(f"- B {verdict(b)}; read date {b['rawDate'] or '—'}.")
    if a["lines"] != b["lines"]:
        print("- Reference text")
        for line in a["goldenLines"]:
            print(f"  - {fence(line)}")
        for label, row in (("A", a), ("B", b)):
            print(f"- {label} OCR ({row['confidence']:.3f}; {row['status']})")
            for line in row["lines"]:
                print(f"  - {fence(line)}")
    print()
print("## Gate findings\n")
for risk in rows[-1]["risks"]:
    print(f"- {risk}")
if not rows[-1]["risks"]:
    print("No automatic protection or unsafe-cleanup flags.")
