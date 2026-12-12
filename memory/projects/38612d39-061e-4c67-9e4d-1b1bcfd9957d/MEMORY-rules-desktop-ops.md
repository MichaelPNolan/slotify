Topic: Slotify — stable HANDOFF/ops rules extracted from MEMORY.md ## Rules (budget)

# Spillover: stable ops / platform rules
_Extracted from MEMORY.md ## Rules (over budget). Project-durable; not the current MetaPlay/MPRIS focus._

14. **Window-resize regressions are reversion bugs** (user, 2026-11-27): before touching `Main.kt` sizing, re-read **MEMORY-platform-youtube-loudness-zip.md → Window sizing**. Reintroducing progressive shrink / a poll that eats the tile = full reversion. Comment the constraint in code; never “simplify” dual-path back to event-only. No “skip if AWT larger by ≤N px” band (64px band was a regression). **Never pre-arm `ignoreXUntilMs` around map adopt** (2026-12-07: swallowed niri’s real ConfigureNotify → intermittent box-in-tile).

24. **landofoz deleted (DONE 2026-12-08, user-authorized):** vendored `com.landofoz/` (~150 files) and `third_party/musicmeta/{LICENSE,NOTICE}` removed after coverage report + green tests. **Do not restore landofoz.** Fix regressions only in `metadata/` (no fallback). TMT tests live in `commonTest/.../ThaiMusicTimelineJsonTest.kt`. **`org.json` kept** (Gradle `libs.org.json` — standard JSON our providers use; not landofoz).

29. **No ExoPlayer / no “out of scope implies future want” framing** (user 2026-12-06): the app does not use ExoPlayer and must not be described as wanting it. Do **not** list eliminated requirements (e.g. single metadata write path) under “Out of Scope” — that reintroduces them as possible future work. Prefer deleting such sections from plans rather than restating ruled-out items. (S8 plan §9 was removed on user request.)

30. **Desktop splash + T13 map-adopt order are frozen without express permission** (user 2026-12-06; **tightened 2026-12-07**): do not change `App.kt` cold-start gate (`storesReady && splashMinElapsed` ≥2s) or `Main.kt` first-open sequence (`XSelectInput` **before** map adopt; **do not pre-arm `ignoreXUntilMs`** — arm only inside `applyAwtSize` when it `setSize`s; then `noShrinkUntilMs` before adopt) unless the user says so. Protective comments live in both files — keep them. **Revisit T13** if the “soft-open box inside a larger window” sizing bug returns or is reported again.
