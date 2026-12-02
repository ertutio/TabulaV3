# Archive sheet glass surface pilot

Base: 02a9cd51de2e1f8631768372c2b23e9dcafee60b. The existing LIST_POPUP archive entry uses `AlbumSelectionSheet`. With the existing laboratory switch enabled on Android 15+, it now wraps the existing content in the existing physical glass surface; the modal retains its opaque container and original drag handle. The switch-off and production Android 12 path retain the original sheet. This is a surface effect: the sheet does not supply a backdrop host and **does not sample or refract the live Deck background**. It is an experiment, not completion of #93's backdrop-sampling goal.

The enabled surface uses secondary text #636366 on white or #AEAEB2 on #1C1C1E. Against the unmodified opaque base these calculate to 5.99:1 and 7.69:1 respectively; the rendered surface overlay can affect actual pixels, so rendered contrast remains unverified. The add icon and its background retain their existing design; icon edges, light/dark appearance, and scrolling require screenshot inspection. No UI strings, archive selection callbacks, recent albums, cards, or cleanup behavior were changed.

`ArchiveSheetGlassDeviceTest` exercises light/dark, enabled/disabled subject to the production API 35 gate, album selection and a 48dp selection row. It has not yet been run. Build and install debug + androidTest APKs, then execute:

```
adb shell am instrument -w -r -e class com.tabula.v3.ArchiveSheetGlassDeviceTest com.tabula.v3.recyclebin.test.test/androidx.test.runner.AndroidJUnitRunner
```

Run on API 35+ and API 31, verify all four tests execute, and obtain light/dark screenshots in each enabled and disabled state. The direct-composable test models the SDK gate but does not test changing the actual settings switch or the Deck-to-sheet transition. Also exercise the real Deck entry, create, select, dismiss, recent shortcut and scrolling; inspect icon outlines and text against real imagery. These checks remain unmeasured.

For frame comparison, `tools/run-liquid-glass-preview-probe.py` contains a `gfxinfo` capture method but drives the debug preview and cannot be presented as an archive-sheet measurement. On the same device and same fixture, reset `dumpsys gfxinfo` immediately before the same sequence of sheet opens and scrolls with the switch off and on; save raw `framestats` plus frame counts and jank summaries, reject empty or interrupted captures, repeat and report conditions. No frame data has been collected; there is no performance conclusion. Test device is required to confirm shader appearance and fallback.

## Paired test and dispatchable workflow

`verify-archive-sheet-glass.yml` builds debug and test APKs and runs the five-test class on API 31 and 35 emulators. The paired test switches the effective theme in the same direct-composable activity, uses the same 25-row fixture, resets package gfxinfo, performs three up/down scroll pairs, and preserves screenshots, conditions and raw framestats. API 31 intentionally applies the off path for both requests. The parser reports valid (Flags=0, positive completed minus intended) profile-row count and P95 duration, or UNMEASURED for zero/missing rows. Package-wide rows may contain activity and dialog windows and are not isolated sheet-only samples; P95 is descriptive and is not a pass/fail performance claim. The workflow and measurements have not yet run. Screenshots require human review; no automatic rendered contrast or icon-boundary verdict is implied. The fixture models the SDK gate directly and does not drive the real settings switch or LIST_POPUP Deck entry; these remain separate acceptance gaps.
