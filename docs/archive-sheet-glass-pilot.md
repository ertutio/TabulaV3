# Archive sheet glass surface pilot

The existing Deck LIST_POPUP entry opens `AlbumSelectionSheet`. With the laboratory switch enabled on Android 15+, the sheet uses the existing physical glass surface over its opaque container. The handle and archive callbacks are unchanged. The sheet has no backdrop host or live Deck background sampling. The Android 12 path uses the original surface.

In the enabled theme, secondary text against the unmodified base calculates to 5.99:1 in light mode and 7.69:1 in dark mode. Composited screenshots are retained separately for inspection. The device assertion checks that the title has substantial visible light-to-dark separation, not a contrast ratio for every text or the icon.

## Device validation

The workflow's `probe` mode uses one API 35 Pixel 6 emulator. It opens the real Deck and swipes down using the existing archive gesture. The test requires an active or focused Tabula-owned modal window, the modal title, and visible fixture albums. It sends a physical upward swipe between visible album rows. On API 35, a Debug-only probe reads the actual Compose list state in the same attached, focused modal view. The first list index and first visible fixture album must both advance. The native window token must stay the same and differ from the Deck token. On API 31, the test uses a fresh accessibility tree of the original modal. Before and after screenshots and a nonempty valid raw gfxinfo profile are required. The test does not use a semantic scroll action to move the list.

Only after the probe succeeds, use `paired` on API 31 and 35. A given emulator runs the same light Deck scene with the laboratory preference off and on, using the same 25 albums and three verified swipes per state. The test uses the real production preference gate after activity recreation. It captures a separate dark sheet and checks selection, dismissal and undo. The four component tests separately cover both themes and requests and the 48dp album target. The scope does not include driving the Settings toggle itself.

The default frame report fails if either paired raw capture is missing or has zero valid profile rows. A valid frame has Flags=0 and a positive duration. Reset happens immediately before the first swipe. The package-wide capture includes any subsequent sheet reopening between swipes, so P95 is descriptive for the same sequence, not isolated shader or sheet time.

## Earlier runs

- [46904723661](https://github.com/ertutio/TabulaV3/actions/runs/46904723661) failed before the enabled-state capture. The old direct fixture lost the title before the second pass; the title is outside the scrollable rows.
- [46907491060](https://github.com/ertutio/TabulaV3/actions/runs/46907491060) observed no movement on either API. API 35 captured a launcher ANR over the sheet. The API 31 screenshot did not show that dialog.
- [46910572972](https://github.com/ertutio/TabulaV3/actions/runs/46910572972) returned a null active-window owner on both APIs before timing. It produced no comparable frames.
- [46928242285](https://github.com/ertutio/TabulaV3/actions/runs/46928242285) reached the real API 35 modal. The screenshots captured before and after the physical swipe show the list move from albums 01–09 to 05–15, while the cached accessibility tree continued to report 01–09 at their old coordinates. The run failed the scroll check and produced no paired comparison.
- [46933331598](https://github.com/ertutio/TabulaV3/actions/runs/46933331598) first attempt stopped at a Pixel Launcher ANR covering the Deck. It produced no scroll or frame samples.
- [46934958634](https://github.com/ertutio/TabulaV3/actions/runs/46934958634) on `df00e804` passed the API 31 fallback. All six physical swipes advanced the first fixture from 01 to 06. Light title pixels were identical for both preference settings. The test also captured the dark sheet, verified archive selection and Undo, and passed four component cases. The 31/32 valid package-wide frame rows describe two passes through the same fallback. On API 35, screenshots again showed physical movement from 01–09 to 05–15, but the refreshed accessibility observer returned no matching post-swipe rows. Only the first off-state swipe ran. The 18 off-state profile rows are incomplete and no on-state profile exists.
