#!/usr/bin/env python3
"""Verify one #117 emulator and preserve the evidence used by its report."""

import argparse
import json
from pathlib import Path
import re
from statistics import median
import sys


TAG = "SubmitUndoBenchmark: "
TEST_EVENT_FILE = "submit-undo-test-events.jsonl"
EXACT_POSITION_MODES = ("viewport-1000-one", "viewport-1000-ten")
TEST_PHASES = {"setup", "fixtures", "round", "selection-scroll", "undo-input", "intent-undo-observed"}
OCR_FIELDS = ("rebuildAfterSubmitMs", "rebuildAfterUndoMs")
TEST_FIELDS = (
    "submitUndoReadyMs",
    "submitBinWriteMs",
    "undoRecordRemovalMs",
    "undoGalleryQueryVisibleMs",
    "undoPageRestoreMs",
    "postTestSubmitReviewQueryMs",
    "postTestRestoreGalleryQueryMs",
    "postTestVerifyDeletionStateMs",
    *OCR_FIELDS,
)
PRODUCTION_FIELDS = {
    "submit-review": ("loadAllDataMs", "loadRecycleBinMs"),
    "submit-bin-write": ("binWriteMs",),
    "undo-in-call": ("verifyDeletionStateMs", "restoreVisibilityQueryMs"),
    "undo-record-removal": ("recordRemovalMs",),
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read_events(log, marker=TAG):
    events, problems = [], []
    if not log.is_file():
        return events, [f"Missing benchmark log: {log}"]
    for number, line in enumerate(log.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
        _, matched, payload = line.partition(marker) if marker else ("", True, line)
        if matched:
            try:
                event = json.loads(payload)
                require(isinstance(event, dict) and isinstance(event.get("phase"), str),
                        "expected an object with a phase")
                events.append(event)
            except ValueError as error:
                problems.append(f"Malformed benchmark event on line {number}: {error}")
    return events, problems


def read_evidence(directory, mode, require_test_events=False):
    events, problems = read_events(directory / "logcat-submit-undo.txt")
    if not mode.startswith("viewport-"):
        return events, problems

    sidecar = directory / TEST_EVENT_FILE
    if mode == "viewport-matrix" or mode in EXACT_POSITION_MODES or require_test_events or sidecar.is_file():
        test_events, test_problems = read_events(sidecar, marker=None)
        problems.extend(test_problems)
        if any(event["phase"] not in TEST_PHASES for event in test_events):
            problems.append(f"Unexpected phase in instrumentation evidence: {sidecar}")
        if any(event["phase"] in TEST_PHASES for event in events):
            problems.append("Unexpected instrumentation evidence in production logcat")
        events.extend(event for event in test_events if event["phase"] in TEST_PHASES)
    return events, problems


def write_jsonl(path, rows):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as output:
        for row in rows:
            print(json.dumps(row, ensure_ascii=False, separators=(",", ":")), file=output)


def is_integer(value, minimum=0):
    return type(value) is int and value >= minimum


def identities(row, field):
    value = row.get(field)
    require(isinstance(value, list) and all(
        isinstance(item, str) and re.fullmatch(r"[^|]+\|\d+", item) for item in value
    ), f"invalid identity array {field}")
    keys = set(value)
    require(len(keys) == len(value), f"duplicate identities in {field}")
    return keys


def valid_instrumentation(directory, size):
    status_file = directory / "instrumentation-exit-code.txt"
    stream_file = directory / "instrumentation.txt"
    require(status_file.is_file() and stream_file.is_file(), "missing instrumentation status or stream")
    status = status_file.read_text(encoding="utf-8").strip()
    require(status == "0", f"instrumentation exited with status {status!r}")
    stream = stream_file.read_text(encoding="utf-8", errors="replace")
    lines = [line.strip() for line in stream.splitlines()]
    expected_test = f"INSTRUMENTATION_STATUS: test=measuresSubmitAndUndoOn{size}RowLibrary"
    require(expected_test in lines and "OK (1 test)" in lines,
            "missing the expected AndroidJUnit test and success summary")
    require([line for line in lines if line.startswith("INSTRUMENTATION_STATUS_CODE:")] ==
            ["INSTRUMENTATION_STATUS_CODE: 1", "INSTRUMENTATION_STATUS_CODE: 0"],
            "unexpected AndroidJUnit test status sequence")
    require([line for line in lines if line.startswith("INSTRUMENTATION_CODE:")] ==
            ["INSTRUMENTATION_CODE: -1"], "missing successful AndroidJUnit completion")
    require(not re.search(r"FAILURES!!!|INSTRUMENTATION_FAILED|shortMsg=|Process crashed", stream),
            "AndroidJUnit stream reported a failure")


def correlate(row, production, selected, added, removed, restored, missing):
    marks = [row.get(field) for field in (
        "submitStartElapsedMs", "undoStartElapsedMs", "measurementEndElapsedMs"
    )]
    require(all(is_integer(mark) for mark in marks) and marks[0] <= marks[1] <= marks[2],
            "missing or unordered elapsed-time boundaries")
    submit_start, undo_start, end = marks
    matchers = {
        "submit-review": {"selectedIdentityKeys": selected},
        "submit-bin-write": {"addedIdentityKeys": added},
        "undo-in-call": {},
        "undo-record-removal": {"removedIdentityKeys": removed},
    }
    correlated = {}
    for phase, matcher in matchers.items():
        start, stop = ((submit_start, undo_start) if phase.startswith("submit-") else (undo_start, end))
        matches = [
            event for event in production[phase]
            if is_integer(event.get("atElapsedMs")) and start <= event["atElapsedMs"] <= stop
            and all(identities(event, field) == keys for field, keys in matcher.items())
        ]
        require(len(matches) == 1, f"expected one correlated {phase}, found {len(matches)}")
        event = matches[0]
        for field in PRODUCTION_FIELDS[phase]:
            require(is_integer(event.get(field), -1 if field == "restoreVisibilityQueryMs" else 0),
                    f"invalid production timing {field}")
        correlated[phase] = event
    removal = correlated["undo-record-removal"]
    require(identities(removal, "restoredIdentityKeys") == restored and
            identities(removal, "missingIdentityKeys") == missing,
            "correlated production restore identities disagree with the test")
    return correlated


def verify_readiness(row, events):
    start = row["submitStartElapsedMs"]
    observed = start + row["submitUndoReadyMs"]
    write = row["production"]["submit-bin-write"]
    receipt = write.get("receipt")
    require(is_integer(receipt), "missing receipt on persisted write")
    marks = {}
    for phase in ("intent-bin-persisted", "intent-undo-published", "intent-undo-enabled", "intent-undo-layout"):
        matches = [e for e in events if e["phase"] == phase and e.get("receipt") == receipt
                   and is_integer(e.get("atElapsedMs")) and start <= e["atElapsedMs"] <= observed]
        require(matches, f"missing {phase} before observation for receipt {receipt}")
        first = min(matches, key=lambda e: e["atElapsedMs"])
        marks[phase] = first["atElapsedMs"]
        if phase == "intent-undo-published":
            require(identities(first, "identityKeys") == identities(row, "selectedIdentityKeys"),
                    "published undo identities differ from selection")
    require(marks["intent-bin-persisted"] <= write["atElapsedMs"] <= marks["intent-undo-published"]
            <= min(marks["intent-undo-enabled"], marks["intent-undo-layout"]), "unordered readiness evidence")
    observations = [e for e in events if e["phase"] == "intent-undo-observed"
                    and e.get("submitStartElapsedMs") == start]
    require(len(observations) == 1 and observations[0].get("atElapsedMs") == observed,
            "missing or inconsistent first observation")


def verify_round(row, production, negative, viewport=False):
    size, count = row["librarySize"], row["select"]
    selected = identities(row, "selectedIdentityKeys")
    added = identities(row, "addedToBinIdentityKeys")
    removed = identities(row, "removedFromBinIdentityKeys")
    restored = identities(row, "restoredIdentityKeys")
    visible = identities(row, "galleryVisibleIdentityKeys")
    require(row.get("libraryRows") == size - int(negative), "indexed library size mismatch")
    require(len(selected) == count and selected == added == removed,
            "selected, added and removed identities differ")
    require([row.get(field) for field in ("binRowsBefore", "binRowsAfterSubmit", "binRowsAfterUndo")]
            == [0, count, 0], "recycle bin did not return to its original empty state")
    missing = set()
    if negative:
        victim = row.get("negativeVictimIdentityKey")
        require(row.get("negativeProbe") is True and row.get("valid") is False and
                row.get("invalidStep") == "undo-gallery-query-visible" and
                row.get("invalidReason") == "expected 10 restored identities, observed 9",
                "negative probe did not fail with the exact 10/9 restoration reason")
        require(isinstance(victim, str) and victim in selected, "negative victim was not submitted")
        missing.add(victim)
        require(row.get("undoPageRestoreMs") == -1 and row.get("undoGalleryQueryVisibleMs") == -1,
                "negative probe reported a complete restoration endpoint")
    else:
        require(row.get("valid") is True, "positive round was not valid")
        for field in TEST_FIELDS:
            minimum = -1 if field in (*OCR_FIELDS, "undoPageRestoreMs") else 0
            require(is_integer(row.get(field), minimum), f"invalid test timing {field}")
        require(row["submitUndoReadyMs"] >= row["submitBinWriteMs"],
                "undo-ready endpoint precedes submit bin write")
        if viewport:
            require(0 <= row["undoGalleryQueryVisibleMs"] <= row["undoRecordRemovalMs"]
                    <= row["undoPageRestoreMs"], "unordered exact query, record removal, or viewport")
        else:
            require(row["undoGalleryQueryVisibleMs"] >= row["undoRecordRemovalMs"],
                    "gallery query endpoint precedes undo record removal")
    require(restored == visible == selected - missing and identities(row, "missingIdentityKeys") == missing,
            "restored/gallery-visible/missing identity sets differ")
    return correlate(row, production, selected, added, removed, restored, missing)


def round_key(row):
    return row.get("librarySize"), row.get("select"), row.get("round")


def verify_undo_input(row, touches):
    if "undoInput" not in row:  # The original matrix used accessibility only.
        return
    first, actual, observed, latest = (row.get(field) for field in (
        "undoFirstAttemptElapsedMs", "undoStartElapsedMs",
        "undoProductionObservedElapsedMs", "undoProductionStartLatestElapsedMs",
    ))
    require(all(is_integer(mark) for mark in (first, actual, observed, latest)) and
            first <= actual <= latest <= observed <= row["measurementEndElapsedMs"],
            "missing or unordered undo input and production timestamps")
    in_call = row["production"]["undo-in-call"]
    require(observed == in_call["atElapsedMs"] and latest == observed -
            in_call["verifyDeletionStateMs"] - max(0, in_call["restoreVisibilityQueryMs"]),
            "undo timestamps disagree with the correlated production log")
    matching = [event for event in touches if round_key(event) == round_key(row)]
    if row["undoInput"] == "accessibility":
        require(first == actual and row.get("undoActionClickReturned") is True and not matching,
                "accessibility input must be the single recorded attempt")
        return
    require(row["undoInput"] == "touch" and row.get("undoActionClickReturned") is False
            and row.get("undoTouchElapsedMs") == actual and len(matching) == 1,
            "expected one diagnostic trace for the supplemental touch")
    touch = matching[0]
    require(touch.get("firstAttemptElapsedMs") == first and
            touch.get("firstActionClickReturned") is False and
            touch.get("receiptVisible") is True and
            touch.get("touchElapsedMs") == actual and
            touch.get("touchDownAccepted") is True and touch.get("touchUpAccepted") is True,
            "supplemental touch lacks a rejected click, live receipt, or a complete gesture")


def show_metrics(rows):
    print("| Selected | Source | Metric | Raw values (ms) | Median (ms) |")
    print("|---|---|---|---|---|")
    for count in sorted({row["select"] for row in rows}):
        group = [row for row in rows if row["select"] == count]
        for field in TEST_FIELDS:
            show_metric(count, "test", field, [row[field] for row in group])
        for phase, fields in PRODUCTION_FIELDS.items():
            for field in fields:
                values = [row["production"][phase][field] for row in group]
                show_metric(count, phase, field, values)


def show_metric(count, source, field, values):
    observed = [value for value in values if value >= 0]
    displayed = [str(value) if value >= 0 or field != "undoPageRestoreMs" else "n/a" for value in values]
    middle = f"{median(observed):g}" if observed else ""
    print(f"| {count} | {source} | {field} | {', '.join(displayed)} | {middle} |")


def verify_probe_scroll(row):
    events = row.get("selectionScrolls")
    require(row.get("itemSevenVisible") is True and isinstance(events, list) and len(events) > 0,
            "probe did not show candidate 07 and a candidate-list scroll")
    for event in events:
        require(isinstance(event, dict) and isinstance(event.get("before"), list)
                and isinstance(event.get("after"), list) and event["before"] and event["after"]
                and event["before"] != event["after"] and isinstance(event.get("target"), str),
                "probe did not log distinct filenames before and after moving the candidate list")


def contained_bounds(photo, viewport):
    pattern = r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]"
    pm = re.fullmatch(pattern, photo) if isinstance(photo, str) else None
    vm = re.fullmatch(pattern, viewport) if isinstance(viewport, str) else None
    if pm is None or vm is None:
        return False
    left, top, right, bottom = map(int, pm.groups())
    vl, vt, vr, vb = map(int, vm.groups())
    return vl <= left < right <= vr and vt <= top < bottom <= vb


def verify_scroll_direction(scroll, ranks, unobserved):
    before, after = scroll["beforeBoundsByIdentity"], scroll["afterBoundsByIdentity"]
    direction = scroll.get("direction")
    require(direction in ("forward", "backward"), "missing viewport scroll direction")
    require(all(key in ranks and contained_bounds(bounds, bounds)
                for window in (before, after) for key, bounds in window.items()),
            "invalid fixture identity or bounds in viewport scroll")
    if direction == "backward":
        require(before and any(ranks[key] < min(ranks[visible] for visible in before)
                               for key in unobserved), "backward scroll has no unobserved fixture above it")
    if scroll["actionReturned"] is False:
        require(before == after, "rejected viewport input reports movement")
        return
    require(before and after and before != after, "viewport scroll did not move the thumbnails")
    sign = 1 if direction == "backward" else -1
    common = before.keys() & after.keys()
    if common:
        def top(bounds):
            return int(bounds.split(",", 1)[1].split("]", 1)[0])

        require(any(sign * (top(after[key]) - top(before[key])) > 0 for key in common),
                "viewport bounds moved against the input direction")
    else:
        require(sign * (min(ranks[key] for key in before) - min(ranks[key] for key in after)) > 0,
                "viewport identities moved against the input direction")


def exact_list(snapshot):
    require(isinstance(snapshot, dict) and is_integer(snapshot.get("atElapsedMs")),
            "missing timestamped list input")
    slots, visible = snapshot.get("items"), snapshot.get("visibleItems")
    require(isinstance(slots, list) and isinstance(visible, list)
            and snapshot.get("measuredItemCount") == len(slots) and visible,
            "unmeasured or stale staged list input")
    keys, locations = set(), {}
    for index, slot in enumerate(slots):
        require(isinstance(slot, dict) and slot.get("index") == index and isinstance(slot.get("key"), str)
                and slot["key"] not in keys, "invalid staged list index or key")
        keys.add(slot["key"])
        photos = identities(slot, "identityKeys")
        require(not (locations.keys() & photos), "photo occurs in multiple staged list items")
        locations.update({photo: (index, slot["key"]) for photo in photos})
    visible_slots = set()
    for item in visible:
        require(isinstance(item, dict) and is_integer(item.get("index")) and item["index"] < len(slots)
                and item.get("key") == slots[item["index"]]["key"] and is_integer(item.get("size"), 1)
                and type(item.get("offset")) is int, "visible item disagrees with staged list input")
        visible_slots.add((item["index"], item["key"]))
    require(is_integer(snapshot.get("firstVisibleIndex")) and
            any(index == snapshot["firstVisibleIndex"] for index, _ in visible_slots) and
            is_integer(snapshot.get("firstVisibleOffset")), "missing measured first visible list item")
    return locations, visible_slots


def verify_exact_position(row, selected, observations, stationary_end, limit):
    before_undo = row.get("viewportPreUndoList")
    locations, _ = exact_list(before_undo)
    require(not (locations.keys() & selected) and
            row["viewportNavigationStartElapsedMs"] <= before_undo["atElapsedMs"] <= row["undoStartElapsedMs"],
            "selected identity was present in the actual list before Undo")
    stationary = row.get("viewportStationaryList")
    final = row.get("viewportFinalList")
    stationary_locations, _ = exact_list(stationary)
    final_locations, _ = exact_list(final)
    require(row["undoStartElapsedMs"] <= stationary["atElapsedMs"] <= stationary_end <= limit
            and stationary["atElapsedMs"] <= final["atElapsedMs"] <= limit, "invalid staged list observation order")
    require(selected <= final_locations.keys(), "final staged list input omits a restored identity")
    require(row.get("viewportUnobservedDiagnosis") == {}, "selected thumbnails have an unresolved viewport diagnosis")
    actions = row.get("viewportExactPositionActions")
    require(isinstance(actions, list) and not row.get("viewportScrolls"),
            "expected exact-position actions without viewport scroll gestures")
    attempted, starts = set(), []
    boundary = stationary_end
    for action in actions:
        require(isinstance(action, dict), "invalid exact-position action")
        target, start, end = (action.get(field) for field in ("identityKey", "atElapsedMs", "endElapsedMs"))
        require(target in selected - attempted and is_integer(start) and is_integer(end) and
                boundary <= start <= end <= limit, "invalid exact-position target or timing")
        before, after = action.get("beforeList"), action.get("afterList")
        before_locations, _ = exact_list(before)
        after_locations, visible = exact_list(after)
        location = (action.get("requestedIndex"), action.get("requestedKey"))
        require(boundary <= before["atElapsedMs"] <= start <= after["atElapsedMs"] <= end and
                before_locations.get(target) == after_locations.get(target) == location and location in visible and
                action.get("requestAccepted") is True and action.get("targetPositionReached") is True,
                "exact-position input did not reach the requested identity's actual list item")
        require(action.get("targetThumbnailObserved") is True and any(
            observation.get("identityKey") == target and observation.get("scrollsIssued") == len(starts) + 1
            and (observation.get("listItemIndex"), observation.get("listItemKey")) == location
            and is_integer(observation.get("atElapsedMs")) and start <= observation["atElapsedMs"] <= end
            for observation in observations
        ), "exact-position input did not draw the requested thumbnail inside the viewport")
        attempted.add(target)
        starts.append(start)
        boundary = end
    for observation in observations:
        location = (observation.get("listItemIndex"), observation.get("listItemKey"))
        identity = observation.get("identityKey")
        require(is_integer(observation.get("firstVisibleIndex")) and
                location == final_locations.get(identity) and
                (observation.get("scrollsIssued") != 0 or location == stationary_locations.get(identity)),
                "observed thumbnail disagrees with its staged list input")
    return starts


def verify_viewport(row, events, directory, ranks=None, exact_position=False):
    selected = identities(row, "selectedIdentityKeys")
    undo = row["undoStartElapsedMs"]
    first = row["undoFirstAttemptElapsedMs"]
    nav_start, nav_end, nav_ms = (row.get(field) for field in (
        "viewportNavigationStartElapsedMs", "viewportNavigationEndElapsedMs", "viewportNavigationMs"))
    ready = row["submitStartElapsedMs"] + row["submitUndoReadyMs"]
    back_bounds = row.get("viewportNavigationBounds")
    require(all(is_integer(mark) for mark in (nav_start, nav_end, nav_ms))
            and ready <= nav_start <= nav_end <= first and nav_end - nav_start == nav_ms
            and row.get("viewportNavigationInput") == "tap" and contained_bounds(back_bounds, back_bounds),
            "missing navigation marks for the staged-cleanup Undo")
    require(not identities(row, "viewportPreUndoSelectedVisible")
            and not (identities(row, "viewportPreUndoThumbnailKeys") & selected),
            "selected photos remained visible before Undo")
    screenshot = "submit-undo-viewport-{}-{}-{}.png".format(*round_key(row))
    screenshot_path = directory / screenshot
    require(row.get("viewportScreenshot") == screenshot and screenshot_path.is_file()
            and screenshot_path.read_bytes().startswith(b"\x89PNG\r\n\x1a\n"),
            "missing staged-cleanup viewport screenshot")
    receipt = row["production"]["submit-bin-write"]["receipt"]
    removal_at = row["production"]["undo-record-removal"]["atElapsedMs"]
    exact_at = row["production"]["undo-in-call"]["atElapsedMs"]
    accepted = [event for event in events if event["phase"] == "intent-undo-accepted"
                and event.get("receipt") == receipt]
    queries = [event for event in events if event["phase"] == "undo-exact-media-query"
               and event.get("receipt") == receipt]
    require(len(accepted) == len(queries) == 1
            and accepted[0].get("screen") == "STAGED_CLEANUP"
            and is_integer(accepted[0].get("atElapsedMs"))
            and undo <= accepted[0]["atElapsedMs"] <= exact_at <= removal_at,
            "receipt did not produce one accepted Undo on staged cleanup")
    require(queries[0].get("atElapsedMs") == exact_at == undo + row["undoGalleryQueryVisibleMs"]
            and identities(queries[0], "identityKeys") == selected,
            "production MediaStore query did not return the selected identities")
    require(removal_at == undo + row["undoRecordRemovalMs"], "record-removal clock disagrees")

    stationary_end = row.get("viewportStationaryEndElapsedMs")
    observations = row.get("viewportObservations")
    scrolls = row.get("viewportScrolls")
    require(isinstance(observations, list) and len(observations) == len(selected)
            and isinstance(scrolls, list) and is_integer(stationary_end),
            "missing exact thumbnail observations, stationary boundary, or scroll evidence")
    timeout = row.get("viewportTimeoutMs")
    require(is_integer(timeout, 1) and row.get("viewportTimedOut") is False
            and not identities(row, "viewportMissingIdentityKeys"), "viewport timed out or missed an identity")
    limit = min(undo + timeout, row["measurementEndElapsedMs"])
    scroll_times = verify_exact_position(row, selected, observations, stationary_end, limit) if exact_position else []
    boundary = stationary_end
    for scroll in scrolls:
        at, end = scroll.get("atElapsedMs"), scroll.get("endElapsedMs")
        require(is_integer(at) and is_integer(end) and boundary <= at <= end <= limit,
                "missing or unordered viewport scroll marks")
        before, after = scroll.get("beforeBoundsByIdentity"), scroll.get("afterBoundsByIdentity")
        require(type(scroll.get("actionReturned")) is bool and isinstance(before, dict) and isinstance(after, dict),
                "missing viewport scroll input or bounds")
        if ranks is None:
            require(scroll["actionReturned"] and before != after, "viewport scroll did not move the thumbnails")
        else:
            seen_before_scroll = {item.get("identityKey") for item in observations
                                  if is_integer(item.get("scrollsIssued")) and item["scrollsIssued"] <= len(scroll_times)}
            verify_scroll_direction(scroll, ranks, selected - seen_before_scroll)
        scroll_times.append(at)
        boundary = end
    seen, stationary = set(), []
    previous = removal_at
    for observation in observations:
        key, at, count = (observation.get(field) for field in ("identityKey", "atElapsedMs", "scrollsIssued"))
        require(key in selected - seen and is_integer(at) and previous <= at <= limit
                and is_integer(count) and count <= len(scroll_times), "invalid thumbnail identity or marks")
        require((count == 0 and at <= stationary_end or count > 0 and scroll_times[count - 1] <= at)
                and (count == len(scroll_times) or at <= scroll_times[count]),
                "thumbnail observation does not match the recorded scroll")
        require(contained_bounds(observation.get("visibleBounds"), observation.get("viewportBounds")),
                "thumbnail lacks positive visible area in the actual viewport")
        if count == 0:
            stationary.append(at)
        seen.add(key)
        previous = at
    require(seen == selected and observations[0]["atElapsedMs"] - undo == row.get("viewportFirstThumbnailMs")
            and previous - undo == row["undoPageRestoreMs"]
            and row.get("viewportAllStationaryThumbnailsMs")
            == (stationary[-1] - undo if len(stationary) == len(selected) else -1),
            "incorrect derived viewport endpoints")


def show_viewport_metrics(rows):
    print("| Selected | Round | Undo input | Navigation (ms) | Exact MediaStore (ms) | Records removed (ms) | First thumbnail (ms) | First thumbnail required scroll | All thumbnails (ms) | Scrolls |")
    print("|---|---|---|---|---|---|---|---|---|---|")
    for row in rows:
        values = [row[field] for field in (
            "select", "round", "undoInput", "viewportNavigationMs", "undoGalleryQueryVisibleMs",
            "undoRecordRemovalMs", "viewportFirstThumbnailMs")]
        values.extend(("yes" if row["viewportObservations"][0]["scrollsIssued"] else "no",
                       row["undoPageRestoreMs"],
                       len(row.get("viewportExactPositionActions", row["viewportScrolls"]))))
        print("| " + " | ".join(map(str, values)) + " |")


def verify(mode, size, directory, rounds, events, parse_problems, readiness=False):
    viewport = mode.startswith("viewport-")
    exact_position = mode in EXACT_POSITION_MODES
    print(f"## Submit and undo {mode}, {size} indexed rows\n")
    print("Fresh emulator: API 36, google_apis, x86_64, pixel_6. "
          "Timings can vary by runner. OCR rebuild -1 means unavailable.\n")
    problems, verified = [], []
    try:
        valid_instrumentation(directory, size)
        if exact_position:
            head = directory / "head.txt"
            apks = directory / "apk-sha256.txt"
            require(head.is_file() and re.fullmatch(r"[0-9a-f]{40}", head.read_text().strip()),
                    "missing exact checked-out commit")
            require(apks.is_file() and len(re.findall(
                r"(?m)^[0-9a-f]{64}  device-apks/app-debug(?:-androidTest)?\.apk$", apks.read_text())) == 2,
                "missing measured app and instrumentation APK hashes")
    except ValueError as error:
        problems.append(str(error))
    candidate_keys = set()
    ranks = None
    try:
        setups = [event for event in events if event["phase"] == "setup"]
        require(len(setups) == 1 and setups[0].get("librarySize") == size and
                setups[0].get("mode") == mode and
                setups[0].get("initialLibraryRows") == setups[0].get("initialBinRows") == 0,
                "missing empty emulator inventory at setup")
        fixtures = [event for event in events if event["phase"] == "fixtures"]
        require(len(fixtures) == 1 and fixtures[0].get("librarySize") == size and
                fixtures[0].get("indexedRows") == size and fixtures[0].get("expectedRows") == size and
                fixtures[0].get("libraryRows") == size and fixtures[0].get("binRows") == 0 and
                fixtures[0].get("background") == size - 12,
                "missing fixture proof for the requested library size and twelve candidates")
        require(fixtures[0].get("candidateNames") == [f"bench-candidate-{i:02}.png" for i in range(1, 13)],
                "fixture did not produce the expected candidate filenames")
        candidate_keys = identities(fixtures[0], "candidateIdentityKeys")
        require(len(candidate_keys) == 12, "fixture did not produce twelve candidate identities")
        if viewport and "candidateIdentityOrder" in fixtures[0]:
            require(identities(fixtures[0], "candidateIdentityOrder") == candidate_keys,
                    "viewport fixture order has different identities from the indexed candidates")
            ranks = {key: rank for rank, key in enumerate(fixtures[0]["candidateIdentityOrder"])}
    except ValueError as error:
        problems.append(str(error))
    production = {phase: [event for event in events if event["phase"] == phase]
                  for phase in PRODUCTION_FIELDS}
    if exact_position:
        count, repeat = (1, 1) if mode == "viewport-1000-one" else (10, 3)
        expects = {(1000, count, index): False for index in range(1, repeat + 1)}
    elif mode.endswith("matrix"):
        expects = {(size, count, index): False for count in (1, 10) for index in (1, 2, 3)}
    elif viewport:
        expects = {(100, 1, 1): False}
    else:
        expects = {(100, 10, 1): False, (100, 10, 2): True}
    complete = {}
    touches = [event for event in events if event["phase"] == "undo-input"]
    for row in rounds:
        key = round_key(row)
        try:
            require(all(is_integer(part, 1) for part in key) and key in expects, f"unexpected round {key}")
            require(type(row.get("valid")) is bool, f"missing valid flag for {key}")
            require((row.get("negativeProbe") is True) == expects[key], f"unexpected negative flag for {key}")
            if row["valid"] or expects[key]:
                require(key not in complete, f"duplicate complete round {key}")
                selected = identities(row, "selectedIdentityKeys")
                require(selected <= candidate_keys, "round selected identities outside the twelve candidates")
                if mode == "probe" and not expects[key]:
                    verify_probe_scroll(row)
                row["production"] = verify_round(row, production, expects[key], viewport)
                if readiness or viewport:
                    verify_readiness(row, events)
                verify_undo_input(row, touches)
                if viewport:
                    verify_viewport(row, events, directory, ranks, exact_position)
                complete[key] = row
                if row["valid"]:
                    verified.append(row)
        except ValueError as error:
            problems.append(f"{key}: {error}")
    for key in sorted(expects.keys() - complete.keys()):
        problems.append(f"missing proven {'negative' if expects[key] else 'valid'} round {key}")
    invalid_attempts = [row for row in rounds if row.get("valid") is False]
    print(f"Valid rounds: {len(verified)}. Invalid attempts retained: {len(invalid_attempts)}.")
    for attempt in invalid_attempts:
        print(f"- {round_key(attempt)} attempt {attempt.get('attemptNo', '?')}: "
              f"{attempt.get('invalidStep') or attempt.get('step', '?')} "
              f"{attempt.get('invalidReason') or attempt.get('reason', '')}")
    if not problems and not parse_problems and mode == "matrix":
        print()
        show_metrics([row for row in verified if row.get("undoInput") != "touch"])
    if viewport and verified:
        print()
        show_viewport_metrics(verified)
    for row in verified:
        if row.get("undoInput") == "touch":
            gap = row["undoTouchElapsedMs"] - row["undoFirstAttemptElapsedMs"]
            print(f"- Supplemental touch {round_key(row)}: first click to touch {gap} ms, "
                  f"touch to record removal {row['undoRecordRemovalMs']} ms, "
                  f"touch to gallery query visible {row['undoGalleryQueryVisibleMs']} ms. "
                  "Excluded from first-attempt medians.")
    return problems


def replay(rounds):
    print("## Historical benchmark replay (excluded from new medians)\n")
    keys = set()
    for row in rounds:
        row["includedInNewMedians"] = False
        if "undoPageRestoreMs" in row:
            row["legacyUndoPageRestoreMs"] = row["undoPageRestoreMs"]
            row["undoGalleryQueryVisibleMs"] = row["undoPageRestoreMs"]
            row["undoPageRestoreMs"] = -1
        if row.get("valid") is True and row.get("negativeCase") is not True:
            keys.add(round_key(row))
    print(f"Recovered {len(keys)} historical slots: {sorted(keys)}.")
    print(f"Retained {len(rounds) - len(keys)} other historical attempt rows.")
    expected = {(100, 1, 1), (100, 1, 2), (100, 1, 3), (100, 10, 1), (100, 10, 2)}
    return [] if keys == expected else ["historical replay did not recover the five expected round slots"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("probe", "matrix", "viewport-probe", "viewport-matrix",
                                         *EXACT_POSITION_MODES, "replay"))
    parser.add_argument("directory", type=Path, help="directory containing raw logcat/instrumentation")
    parser.add_argument("--size", type=int, choices=(100, 1000))
    parser.add_argument("--output", type=Path, help="destination for generated JSONL files")
    parser.add_argument("--readiness", action="store_true")
    parser.add_argument("--require-test-events", action="store_true")
    args = parser.parse_args()
    if args.mode != "replay" and (args.size is None or (args.mode.endswith("probe") and args.size != 100)):
        parser.error("matrix requires a size, and probe requires size 100")
    if args.mode in EXACT_POSITION_MODES and args.size != 1000:
        parser.error("exact-position diagnostics require size 1000")

    output = args.output or args.directory
    events, parse_problems = read_evidence(args.directory, args.mode, args.require_test_events)
    write_jsonl(output / "benchmark-raw.jsonl", events)
    rounds = [
        {**event, **{field: event.get(field, -1) for field in OCR_FIELDS}}
        for event in events if event["phase"] == "round"
    ]
    if args.mode == "replay":
        problems = replay(rounds)
    else:
        problems = verify(args.mode, args.size, args.directory, rounds, events, parse_problems, args.readiness)
        for row in rounds:
            row["includedInNewMedians"] = (
                args.mode == "matrix" and not (problems or parse_problems) and
                row.get("valid") is True and row.get("undoInput") != "touch"
            )
    write_jsonl(output / "report-input.jsonl", rounds)
    for problem in parse_problems + problems:
        print(f"Error: {problem}", file=sys.stderr)
    return bool(parse_problems or problems)


if __name__ == "__main__":
    sys.exit(main())
