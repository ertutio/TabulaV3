# Archive sheet glass surface pilot

The existing Deck LIST_POPUP entry opens `AlbumSelectionSheet`. With the laboratory switch enabled on Android 15+, the sheet uses the existing physical glass surface over its opaque container. The handle and archive callbacks are unchanged. The sheet has no backdrop host or live Deck background sampling. The Android 12 path uses the original surface.

In the enabled theme, secondary text against the unmodified base calculates to 5.99:1 in light mode and 7.69:1 in dark mode. Composited screenshots are retained separately for inspection. The device assertion checks that the title has substantial visible light-to-dark separation, not a contrast ratio for every text or the icon.

## Device validation

The workflow's `probe` mode uses one API 35 Pixel 6 emulator. It opens the real Deck and swipes down using the existing archive gesture. The test requires an active or focused Tabula-owned modal window, the same title, and visible fixture albums. It sends an upward swipe between visible album rows and verifies that the first visible album advances. It requires at least one valid raw gfxinfo row.

Only after the probe succeeds, use `paired` on API 31 and 35. A given emulator runs the same light Deck scene with the laboratory preference off and on, using the same 25 albums and three verified swipes per state. The test uses the real production preference gate after activity recreation. It captures a separate dark sheet and checks selection, dismissal and undo. The four component tests separately cover both themes and requests and the 48dp album target. The scope does not include driving the Settings toggle itself.

The default frame report fails if either paired raw capture is missing or has zero valid profile rows. A valid frame has Flags=0 and a positive duration. Reset happens immediately before the first swipe. The package-wide capture includes any subsequent sheet reopening between swipes, so P95 is descriptive for the same sequence, not isolated shader or sheet time.

## Earlier runs

- [46904723661](https://github.com/ertutio/TabulaV3/actions/runs/46904723661) failed before the enabled-state capture. The old direct fixture lost the title before the second pass; the title is outside the scrollable rows.
- [46907491060](https://github.com/ertutio/TabulaV3/actions/runs/46907491060) observed no movement on either API. API 35 captured a launcher ANR over the sheet. The API 31 screenshot did not show that dialog.
- [46910572972](https://github.com/ertutio/TabulaV3/actions/runs/46910572972) returned a null active-window owner on both APIs before timing. It produced no comparable frames.
