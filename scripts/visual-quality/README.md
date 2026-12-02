# Visual candidate quality probe (2026-12-02)

Baseline: 02a9cd51de2e1f8631768372c2b23e9dcafee60b. Reproduce with `python scripts/visual-quality/probe.py` and Pillow 13.0.0. Generated images stay in memory. This uses Pillow bilinear resize to 9x8 followed by the same BT.601 integer grayscale and horizontal comparison as PerceptualHash; Android decode and scaling may differ. It is a synthetic probe, not an Android or real-photo measurement.

| Pair | Expected relation | dHash distance | Accepted at <=10 | SHA-256 bytes equal |
|---|---|---:|---|---|
| screenshot / duplicate in another album/date (metadata simulated) | exact copy | 0 | yes | yes |
| screenshot / JPEG q70 | possible variant | 0 | yes | no |
| screenshot / 5px crop | possible variant | 0 | yes | no |
| screenshot 100 / screenshot 900 | different content | 0 | yes | no |
| screenshot 100 / screenshot 101 | different content | 0 | yes | no |
| synthetic scene / second shifted capture | separate captures, similar scene | 5 | yes | no (different generated images) |

No misses occur in these small constructed pairs. Two screenshot pairs are false positives if interpreted as the same content, although acceptable as *possible* similarity leads. They tie the exact copy and compression variant at distance 0; distance alone cannot distinguish them. Different captures of a scene should not be assumed interchangeable either. These examples do not establish real-world false-positive or miss rates. Album/date are labels only; no media metadata pipeline was exercised.

`rankVisualCandidates` sorts accepted pairs by distance then media identity, while `visualCandidatesFor` sorts by distance and preserves input order on ties; the printed alphabetical order in this probe is not the production order. Neither function is called in `app/src/main` at this baseline. Static source inspection found `MainActivity.kt` invokes `findExactDuplicates`, based on content SHA-256 and size, for the duplicate evidence; this does not prove every runtime deletion path. No deletion UI or production behavior was changed. Device end-to-end hash and permanent-delete path testing remain outstanding.

`VisualCandidateQualityTest` independently runs the production Android decoder/dHash, `visualCandidatesFor` and `rankVisualCandidates` under Robolectric SDK 34 native graphics. On the local JDK 21 / SDK 34 run, both tests passed (zero skipped). Its generated 90×80 grayscale fixtures yielded: exact copy 0, JPEG recompression 0, 1px border crop 0, changed content cell 0, changed synthetic capture cell 0, reversed-gradient different scene 64. All five distance-0 pairs are candidates; the different scene is excluded at the cutoff. The changed-content pair differs in SHA-256 and nevertheless ties the exact copy: a concrete false positive if similarity is interpreted as proof of identical content. The exact-duplicate rule selects the byte-identical copy and excludes that changed file. The synthetic capture is a controlled altered image, not a pair of real camera captures; the changed cell stands in for screenshot content, not rendered human-readable text. These examples do not establish real-world error rates.

The Android test supplies different album and date metadata as candidate objects and passes measured distances into both production ranking functions. Ties preserve input order in `visualCandidatesFor`, whereas `rankVisualCandidates` orders by identity; the test also checks distances 10 and 11 via the distance callback. This does not test a time/size prefilter, which the caller is responsible for. Permanent deletion and a real-device decode remain unverified.

Local command (process-local environment): `$env:JAVA_HOME='C:\tools\jdk-21'; $env:ANDROID_HOME='D:\snh\.tools\android-sdk'; $env:ANDROID_SDK_ROOT=$env:ANDROID_HOME; .\gradlew.bat :app:testDebugUnitTest --tests com.tabula.v3.data.duplicate.VisualCandidateQualityTest --offline`.
