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

A separate `VisualCandidateQualityTest` uses Robolectric native graphics and calls the production decode/hash and both ranking functions on generated PNGs, including cross-album/date identities, tie behavior, the 10/11 cutoff, and a SHA-256 negative control for exact-copy evidence. Its results are pending CI; the Pillow results above do not establish that it passes.
