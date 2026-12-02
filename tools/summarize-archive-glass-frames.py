"""Summarize raw gfxinfo profile rows; zero rows are unmeasured, not zero jank."""
import argparse
import csv
import pathlib


parser = argparse.ArgumentParser()
parser.add_argument("measurements", type=pathlib.Path)
parser.add_argument("--probe", action="store_true", help="Require one real off-state sample")
args = parser.parse_args()
unmeasured = False
for label in ("off",) if args.probe else ("off", "on"):
    path = args.measurements / f"{label}-framestats.txt"
    if not path.exists():
        print(f"{label}: UNMEASURED (missing raw data)")
        unmeasured = True
        continue
    values = []
    header = None
    in_profile = False
    for line in path.read_text(errors="replace").splitlines():
        if line.strip() == "---PROFILEDATA---":
            in_profile = not in_profile
            header = None
            continue
        if not in_profile:
            continue
        row = next(csv.reader([line]))
        if row and row[0] == "Flags":
            header = {name: i for i, name in enumerate(row)}
            continue
        if not header or not row or not row[0].isdigit():
            continue
        try:
            flags = int(row[header["Flags"]])
            intended = int(row[header["IntendedVsync"]])
            completed = int(row[header["FrameCompleted"]])
            if flags == 0 and intended > 0 and completed > intended:
                values.append((completed - intended) / 1_000_000)
        except (KeyError, IndexError, ValueError):
            continue
    if not values:
        print(f"{label}: UNMEASURED (0 valid profile rows)")
        unmeasured = True
    else:
        values.sort()
        p95 = values[max(0, (95 * len(values) + 99) // 100 - 1)]
        print(f"{label}: valid_rows={len(values)} duration_ms_p95={p95:.2f}; package-wide raw rows, not isolated sheet frames")

raise SystemExit(1 if unmeasured else 0)
