Topic: Slotify rules — host/phone platform, privacy, and external-system constraints (spillover from MEMORY.md ## Rules)

# Platform / privacy rules
_Extracted from MEMORY.md ## Rules (stable; not S8-focus). Full wording preserved._

1. **No sudo by default** — prefer user-space (`~/tools/`, pip `--user`). **Exception (user, 2026-11-22):** user will install system packages themselves or grant sudo manually for anything normal for the system to have (e.g. full `vlc`, typical build deps). Ask first; never assume root.
2. **Ask permission before any screen capture** (Spectacle, ffmpeg, …).
10. **No niri/window-manager config rules** to fix Slotify sizing — make the app open like a normal program that follows the compositor (user, 2026-11-22). Do **not** research niri window-rules as the solution either (user re-confirmed after agent fetched rule docs).
12. **Ask before touching the user's phone via `adb`** — logcat, `run-as`, file pulls, installs all need explicit permission first (user, 2026-11-23: "I didn't give permission"). A device already listed in `adb devices` is NOT consent.
16. **Stay anonymous** (user, 2026-11-29: "I want it to stay anonymous") — no personal name/email/handle in the **app source, APK, or APK-repo README**. Verified clean 2026-11-29 (APK cert = `CN=Android Debug`; package `com.slotify.app`, label `Slotify`). Identity still exists in git **author metadata** (`MichaelPNolan <ngawang.sangye@gmail.com>`) and the main `README.md`/`HANDOFF.md` GitHub URL (`github.com/MichaelPNolan/slotify`) — keep those out of anything shared; git-history rewrite offered, user undecided. APK share repo = `release/README.md` + `slotify.apk` only.
21. **Silent app ≠ broken dynamics** (user, 2026-11-30): phone silent while other apps audible after zip import — T45/T46 **user error: app volume slider was 0**. Check Settings volume first; zip import does not change `settings.volume` or Android dynamics. Do not re-open as a dynamics bug without `SlotifyDyn` evidence.
25. **No root / `su` on the user's phone** (user 2026-12-02): "every time you do that it wastes my time reconnecting the adb ... don't use root". `run-as` is SELinux-blocked for targetSdk 35 anyway. Device work = install + logcat only; do not churn adb reconnects.
