import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


spec = importlib.util.spec_from_file_location("gate", Path(__file__).parents[1] / "gate-intent-ocr-dual.py")
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)


class DualOcrGateTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.fingerprint = gate.REFERENCE_FINGERPRINT
        self.boot = "87654321-1000-2000-3000-abcdeffedcba"
        self.write_device_identity(self.root)
        (self.root / "apk-sha256.txt").write_text(f'{"a"*64}  app.apk\n{"b"*64}  test.apk\n')

    def write_device_identity(self, folder):
        folder.mkdir(parents=True, exist_ok=True)
        for name, value in (("build-fingerprint", self.fingerprint), ("boot-id", self.boot),
                            ("boot-id-after", self.boot), ("sdk", "36"), ("abi", "x86_64")):
            (folder / f"{name}.txt").write_text(value + "\n")

    def stage(self, count, change=None):
        for label in gate.TRIALS:
            is_dual = label[0] == "B"
            folder = self.root / str(count) / label
            self.write_device_identity(folder)
            (folder / "instrumentation.txt").write_text("OK (1 test)\n")
            (folder / "instrumentation-exit.txt").write_text("0\n")
            # Instrumentation keeps manifest positions for the 24-image subset.
            ids = (["fixture-007", "fixture-008", "fixture-011", "fixture-015", "fixture-019", "fixture-021",
                    "fixture-025", "fixture-027", "fixture-034", "fixture-037", "fixture-042", "fixture-048",
                    "fixture-051", "fixture-052", "fixture-055", "fixture-057", "fixture-058", "fixture-059",
                    "fixture-066", "fixture-074", "fixture-079", "fixture-085", "fixture-087", "fixture-093"]
                   if count == 24 else [f"fixture-{index:03}" for index in range(1, 97)])
            protected = 20 if count == 96 else 8
            first = 1500
            full = 8000 if is_dual else 10000
            candidates = [
                dict(id=fixture_id, category="COUPON", expiry="EXPIRED", deadlineMillis=None,
                     isProtectionExclusion=index < protected, isCleanable=index >= protected,
                     recommendation="IGNORE" if index < protected else "CLEAN", ocrConfidence=96,
                     expectedProtected=index < protected)
                for index, fixture_id in enumerate(ids)
            ]
            samples = []
            for index, fixture_id in enumerate(ids):
                worker = index % 2 + 1 if is_dual else 1
                start = (index // 2 if is_dual else index) * 100 + worker
                samples.append(dict(id=fixture_id, worker=worker, decodedWidth=10, decodedHeight=20,
                                    decodeNanos=100, nativeStartNanos=start, nativeEndNanos=start + 50,
                                    textSha256="a" * 64, confidence=96))
            result = dict(status="ok", mode=label[0], parallelism=2 if is_dual else 1, candidateCount=count,
                          textAssist=False, fixtureDigest="d" * 64, frozenNowMillis=1, timeZone="Asia/Shanghai",
                          ocrAttempts=count, cacheHits=0, entryElapsedRealtimeMs=100,
                          firstEligibleElapsedRealtimeMs=100 + first, completionElapsedRealtimeMs=100 + full,
                          pageElapsedMs=first, fullScanMs=full, processPeakBeforeClickKiB=1000,
                          processPeakAtCompletionKiB=1100, continuePollIntervalMs=50,
                          continueClicks=[dict(checked=i, elapsedMs=i * 40) for i in range(24, count, 24)],
                          candidates=candidates, samples=samples,
                          finalLists=dict(ordered=ids[protected:], recommended=ids[protected:], lowerPriority=[],
                                          uncertain=[], excluded=ids[:protected]))
            if change:
                change(label, result)
            (folder / "result.json").write_text(json.dumps(result))

    def test_both_stages_pass_and_text_changes_are_reported_separately(self):
        def change(label, result):
            if label == "B1":
                result["samples"][0]["textSha256"] = "b" * 64
                result["samples"][0]["confidence"] = 95
                result["candidates"][0]["ocrConfidence"] = 95

        self.stage(24, change)
        self.stage(96, change)
        for count in (24, 96):
            result = gate.gate(self.root, count)
            self.assertEqual("pass", result["status"])
            for field in ("normalizedTextHashChanges", "nativeConfidenceChanges", "analyzedConfidenceChanges"):
                expected = "fixture-007" if count == 24 else "fixture-001"
                self.assertEqual([expected], result["comparisonsToA1"]["B1"][field])
        self.assertEqual(0, gate.main(self.root, 24))
        self.assertEqual("pending_96", json.loads((self.root / "outcome.json").read_text())["status"])
        self.assertEqual(0, gate.main(self.root, 96))
        self.assertEqual("pass", json.loads((self.root / "outcome.json").read_text())["status"])

    def test_treatment_without_parallel_calls_is_invalid(self):
        def change(label, result):
            if label == "B2":
                for index, sample in enumerate(result["samples"]):
                    sample["nativeStartNanos"] = 1 + index * 100
                    sample["nativeEndNanos"] = 50 + index * 100

        self.stage(24, change)
        self.assertEqual(1, gate.main(self.root, 24))
        outcome = json.loads((self.root / "outcome.json").read_text())
        self.assertEqual("invalid", outcome["status"])
        self.assertIn("B2: Dual workers never overlapped", outcome["reason"])

    def test_a_regressing_pair_cannot_be_hidden_by_the_24_image_median(self):
        def change(label, result):
            if label == "B1":
                result["fullScanMs"] = 6000
                result["completionElapsedRealtimeMs"] = 6100
            if label == "B2":
                result["fullScanMs"] = 10100
                result["completionElapsedRealtimeMs"] = 10200

        self.stage(24, change)
        result = gate.gate(self.root, 24)
        self.assertEqual("negative", result["status"])
        self.assertEqual(["A2/B2: dual was slower"], result["failures"])
        self.assertGreater(result["medianFullPageImprovementPct"], 15)

    def test_96_requires_each_pair_and_quality_protection_order_and_rss(self):
        def change(label, result):
            if label == "B2":
                result["fullScanMs"] = 9200
                result["completionElapsedRealtimeMs"] = 9300
                result["pageElapsedMs"] = 2001
                result["firstEligibleElapsedRealtimeMs"] = 2101
                result["processPeakAtCompletionKiB"] = 1266
                result["candidates"][0]["recommendation"] = "CLEAN"
                result["finalLists"]["excluded"] = result["finalLists"]["excluded"][1:]
                result["finalLists"]["recommended"].reverse()
                result["finalLists"]["ordered"].reverse()

        self.stage(96, change)
        result = gate.gate(self.root, 96)
        self.assertEqual("negative", result["status"])
        self.assertEqual(5, len(result["failures"]))
        self.assertEqual(["fixture-001"], result["trials"]["B2"]["protectionFailures"])

    def test_96_requires_three_continue_clicks_at_original_checkpoints(self):
        def change(label, result):
            if label == "A2":
                result["continueClicks"].pop()

        self.stage(96, change)
        with self.assertRaisesRegex(ValueError, "A2: Wrong Continue protocol"):
            gate.gate(self.root, 96)

    def test_gate_rejects_reordered_sample_evidence(self):
        def change(label, result):
            if label == "B1":
                result["samples"][0], result["samples"][1] = result["samples"][1], result["samples"][0]

        self.stage(24, change)
        with self.assertRaisesRegex(ValueError, "B1: OCR sample order differs"):
            gate.gate(self.root, 24)

    def test_trial_must_keep_same_boot_identity(self):
        self.stage(24)
        (self.root / "24" / "B2" / "boot-id-after.txt").write_text("other boot\n")
        with self.assertRaisesRegex(ValueError, "B2: Emulator identity changed"):
            gate.gate(self.root, 24)


if __name__ == "__main__":
    unittest.main()
