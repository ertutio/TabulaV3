import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


VERIFIER = Path(__file__).resolve().parents[1] / "verify-submit-undo-evidence.py"
SPEC = importlib.util.spec_from_file_location("verify_submit_undo_evidence", VERIFIER)
EVIDENCE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(EVIDENCE)
KEYS = [f"external_primary|{i}" for i in range(101, 113)]


class SubmitUndoEvidenceTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)

    def events(self, mode, size):
        yield dict(phase="setup", mode=mode, librarySize=size, initialLibraryRows=0, initialBinRows=0)
        yield dict(phase="fixtures", librarySize=size, background=size - 12, libraryRows=size,
                   indexedRows=size, expectedRows=size, binRows=0, candidateIdentityKeys=KEYS,
                   candidateNames=[f"bench-candidate-{i:02}.png" for i in range(1, 13)])
        cases = ([(10, 1), (10, 2)] if mode == "probe"
                 else [(select, index) for select in (1, 10) for index in (1, 2, 3)])
        for i, (select, index) in enumerate(cases):
            start = i * 1000 + 100
            negative = mode == "probe" and index == 2
            selected = KEYS[:select]
            restored = selected[:-1] if negative else selected
            missing = selected[-1:] if negative else []
            yield dict(phase="submit-review", atElapsedMs=start + 10, selectedIdentityKeys=selected,
                       loadAllDataMs=2, loadRecycleBinMs=1)
            yield dict(phase="submit-bin-write", atElapsedMs=start + 20, addedIdentityKeys=selected, binWriteMs=8)
            yield dict(phase="undo-in-call", atElapsedMs=start + 45, verifyDeletionStateMs=4,
                       restoreVisibilityQueryMs=6)
            yield dict(phase="undo-record-removal", atElapsedMs=start + 50, recordRemovalMs=5,
                       removedIdentityKeys=selected, restoredIdentityKeys=restored, missingIdentityKeys=missing)
            row = dict(phase="round", librarySize=size, select=select, round=index, valid=not negative,
                       negativeProbe=negative, libraryRows=size - int(negative), selectedIdentityKeys=selected,
                       addedToBinIdentityKeys=selected, removedFromBinIdentityKeys=selected,
                       restoredIdentityKeys=restored, galleryVisibleIdentityKeys=restored, missingIdentityKeys=missing,
                       binRowsBefore=0, binRowsAfterSubmit=select, binRowsAfterUndo=0, submitBinWriteMs=22,
                       submitUndoReadyMs=30, undoRecordRemovalMs=29, undoGalleryQueryVisibleMs=37,
                       undoPageRestoreMs=-1, postTestSubmitReviewQueryMs=11, postTestRestoreGalleryQueryMs=12,
                       postTestVerifyDeletionStateMs=13, submitStartElapsedMs=start, undoStartElapsedMs=start + 32,
                       measurementEndElapsedMs=start + 80)
            if negative:
                row.update(undoGalleryQueryVisibleMs=-1, negativeVictimIdentityKey=missing[0],
                           invalidStep="undo-gallery-query-visible",
                           invalidReason="expected 10 restored identities, observed 9")
            elif mode == "probe":
                row.update(itemSevenVisible=True, selectionScrolls=[
                    dict(before=["bench-candidate-01.png"], after=["bench-candidate-07.png"], target="bench-candidate-07.png")
                ])
            yield row

    def run_verifier(self, mode, size, events, status=0, test_status=0):
        (self.directory / "logcat-submit-undo.txt").write_text(
            "".join(f"I SubmitUndoBenchmark: {json.dumps(event)}\n" for event in events), encoding="utf-8",
        )
        (self.directory / "instrumentation-exit-code.txt").write_text(f"{status}\n", encoding="utf-8")
        (self.directory / "instrumentation.txt").write_text(
            f"INSTRUMENTATION_STATUS: test=measuresSubmitAndUndoOn{size}RowLibrary\n"
            f"INSTRUMENTATION_STATUS_CODE: 1\nINSTRUMENTATION_STATUS_CODE: {test_status}\n"
            "OK (1 test)\nINSTRUMENTATION_CODE: -1\n", encoding="utf-8",
        )
        return subprocess.run([sys.executable, str(VERIFIER), mode, str(self.directory), "--size", str(size)],
                              capture_output=True, encoding="utf-8", check=False)

    def report_rows(self):
        return [json.loads(line) for line in (self.directory / "report-input.jsonl").read_text(
            encoding="utf-8").splitlines()]

    def test_matrix_keeps_attempts_and_correlates_identical_candidates_across_rounds(self):
        for size in (100, 1000):
            with self.subTest(size=size):
                events = list(self.events("matrix", size))
                events.insert(2, dict(phase="round", librarySize=size, select=1, round=1, valid=False,
                                      invalidStep="select", attemptNo=1))
                result = self.run_verifier("matrix", size, events)
                self.assertEqual(result.returncode, 0, result.stderr)
                rows = self.report_rows()
                self.assertEqual(len(rows), 7)
                self.assertFalse(rows[0]["includedInNewMedians"])
                self.assertTrue(all(row["includedInNewMedians"] for row in rows[1:]))
                self.assertEqual(rows[1]["rebuildAfterUndoMs"], -1)
                self.assertIn("| 10 | test | undoGalleryQueryVisibleMs | 37, 37, 37 | 37 |", result.stdout)

    def test_matrix_keeps_valid_touch_out_of_first_attempt_medians(self):
        events = list(self.events("matrix", 1000))
        row = events[-1]
        actual = row["undoStartElapsedMs"]
        row.update(undoInput="touch", undoActionClickReturned=False,
                   undoFirstAttemptElapsedMs=actual - 2, undoTouchElapsedMs=actual,
                   undoProductionObservedElapsedMs=actual + 13,
                   undoProductionStartLatestElapsedMs=actual + 3)
        events.append(dict(phase="undo-input", librarySize=1000, select=10, round=3,
                           firstAttemptElapsedMs=actual - 2, firstActionClickReturned=False,
                           receiptVisible=True, touchElapsedMs=actual,
                           touchDownAccepted=True, touchUpAccepted=True))
        result = self.run_verifier("matrix", 1000, events)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.report_rows()[-1]["valid"])
        self.assertFalse(self.report_rows()[-1]["includedInNewMedians"])
        self.assertIn("Supplemental touch (1000, 10, 3)", result.stdout)
        self.assertIn("| 10 | test | undoGalleryQueryVisibleMs | 37, 37 | 37 |", result.stdout)

        events[-1]["touchUpAccepted"] = False
        result = self.run_verifier("matrix", 1000, events)
        self.assertEqual(result.returncode, 1)
        self.assertIn("complete gesture", result.stderr)

    def test_probe_requires_scroll_and_proves_exact_victim(self):
        events = list(self.events("probe", 100))
        result = self.run_verifier("probe", 100, events)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(any(row["includedInNewMedians"] for row in self.report_rows()))
        self.assertEqual(len(self.report_rows()[-1]["restoredIdentityKeys"]), 9)
        events[-1]["galleryVisibleIdentityKeys"] = events[-1]["selectedIdentityKeys"]
        result = self.run_verifier("probe", 100, events)
        self.assertEqual(result.returncode, 1)
        self.assertIn("identity sets differ", result.stderr)

    def test_timeout_and_junit_failure_cannot_become_green(self):
        events = list(self.events("probe", 100))
        with self.subTest(failure="timeout"):
            result = self.run_verifier("probe", 100, events, status=124)
            self.assertEqual(result.returncode, 1)
            self.assertIn("status '124'", result.stderr)
        with self.subTest(failure="android-junit"):
            result = self.run_verifier("probe", 100, events, test_status=-2)
            self.assertEqual(result.returncode, 1)
            self.assertIn("unexpected AndroidJUnit test status sequence", result.stderr)

    def test_viewport_reads_the_complete_test_rows_and_production_from_their_own_files(self):
        production = {"phase": "undo-record-removal", "restoredIdentityKeys": KEYS[:10]}
        rows = [
            {"phase": "round", "select": count, "viewportObservations": [
                {"identityKey": key, "visibleBounds": "[42,876][366,1200]"} for key in KEYS[:count]
            ], "scrollDiagnostics": "diagnostic" * (500 if count == 10 else 0)}
            for count in (1, 10)
        ]
        self.assertGreater(len(json.dumps(rows[1]).encode()), 4130)
        log = self.directory / "logcat-submit-undo.txt"
        log.write_text(f"{EVIDENCE.TAG}{json.dumps(production)}\n", encoding="utf-8")
        sidecar = self.directory / EVIDENCE.TEST_EVENT_FILE
        EVIDENCE.write_jsonl(sidecar, rows)
        events, problems = EVIDENCE.read_evidence(self.directory, "viewport-matrix")
        self.assertFalse(problems)
        self.assertEqual(events, [production, *rows])

        EVIDENCE.write_jsonl(sidecar, [*rows, production])
        events, problems = EVIDENCE.read_evidence(self.directory, "viewport-matrix")
        self.assertIn("Unexpected phase in instrumentation evidence", problems[0])
        self.assertEqual(events, [production, *rows])

    def test_viewport_matrix_requires_sidecar_and_historical_probe_still_reads_logcat(self):
        row = {"phase": "round", "select": 1}
        log = self.directory / "logcat-submit-undo.txt"
        log.write_text(f"{EVIDENCE.TAG}{json.dumps(row)}\n", encoding="utf-8")
        events, problems = EVIDENCE.read_evidence(self.directory, "viewport-matrix")
        self.assertEqual(events, [row])
        self.assertTrue(any(EVIDENCE.TEST_EVENT_FILE in problem for problem in problems))

        self.assertEqual(EVIDENCE.read_evidence(self.directory, "viewport-probe"), ([row], []))
        _, problems = EVIDENCE.read_evidence(self.directory, "viewport-probe", require_test_events=True)
        self.assertTrue(any(EVIDENCE.TEST_EVENT_FILE in problem for problem in problems))

    def test_backward_scroll_requires_an_unseen_earlier_identity_and_upward_search(self):
        ranks = {key: index for index, key in enumerate(KEYS)}
        before = {KEYS[1]: "[42,876][366,1200]", KEYS[2]: "[42,1349][366,1673]"}
        after = {KEYS[0]: "[42,876][366,1200]", KEYS[1]: "[42,1349][366,1673]"}
        scroll = dict(direction="backward", actionReturned=True,
                      beforeBoundsByIdentity=before, afterBoundsByIdentity=after)
        EVIDENCE.verify_scroll_direction(scroll, ranks, {KEYS[0]})
        with self.assertRaisesRegex(ValueError, "no unobserved fixture above"):
            EVIDENCE.verify_scroll_direction(scroll, ranks, {KEYS[3]})
        with self.assertRaisesRegex(ValueError, "moved against the input direction"):
            EVIDENCE.verify_scroll_direction({**scroll, "direction": "forward"}, ranks, {KEYS[0]})
        EVIDENCE.verify_scroll_direction(
            {**scroll, "actionReturned": False, "afterBoundsByIdentity": before}, ranks, {KEYS[0]}
        )
        with self.assertRaisesRegex(ValueError, "rejected viewport input reports movement"):
            EVIDENCE.verify_scroll_direction({**scroll, "actionReturned": False}, ranks, {KEYS[0]})

    def test_exact_position_requires_actual_membership_reached_layout_and_target_draw(self):
        def snapshot(at, identity_slots, shown):
            slots = [{"index": index, "key": key, "identityKeys": photos}
                     for index, (key, photos) in enumerate(identity_slots)]
            return {"atElapsedMs": at, "measuredItemCount": len(slots), "items": slots,
                    "firstVisibleIndex": shown, "firstVisibleOffset": 0, "visibleItems": [
                        {"index": shown, "key": slots[shown]["key"], "size": 144, "offset": 0}
                    ]}

        target, sibling = KEYS[:2]
        before = snapshot(118, [("header", []), ("day2", [sibling])], 1)
        stationary = snapshot(2100, [("header", []), ("day1", [target]), ("day2", [sibling])], 2)
        after = {**snapshot(2180, [("header", []), ("day1", [target]), ("day2", [sibling])], 1)}
        observation = {"identityKey": target, "atElapsedMs": 2180, "scrollsIssued": 1,
                       "listItemIndex": 1, "listItemKey": "day1", "firstVisibleIndex": 1}
        action = {"identityKey": target, "requestedIndex": 1, "requestedKey": "day1",
                  "atElapsedMs": 2120, "endElapsedMs": 2184, "beforeList": stationary,
                  "afterList": after, "requestAccepted": True, "targetPositionReached": True,
                  "targetThumbnailObserved": True}
        row = {"viewportNavigationStartElapsedMs": 110, "undoStartElapsedMs": 125,
               "viewportPreUndoList": before, "viewportStationaryList": stationary,
               "viewportFinalList": after, "viewportExactPositionActions": [action], "viewportScrolls": [],
               "viewportUnobservedDiagnosis": {}}
        self.assertEqual(EVIDENCE.verify_exact_position(row, {target}, [observation], 2100, 2200), [2120])

        with self.assertRaisesRegex(ValueError, "input omits"):
            EVIDENCE.verify_exact_position({**row, "viewportFinalList": {**before, "atElapsedMs": 2190}},
                                           {target}, [observation], 2100, 2200)
        with self.assertRaisesRegex(ValueError, "did not reach"):
            EVIDENCE.verify_exact_position({**row, "viewportExactPositionActions": [
                {**action, "afterList": {**stationary, "atElapsedMs": 2180}}
            ]}, {target}, [observation], 2100, 2200)
        with self.assertRaisesRegex(ValueError, "did not draw"):
            EVIDENCE.verify_exact_position(row, {target}, [{**observation, "identityKey": sibling}], 2100, 2200)


if __name__ == "__main__":
    unittest.main()
