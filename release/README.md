# Slotify — your playlists, finally free

**Your music. Your files. Your rules.**

Slotify takes the playlists you love and turns them into something a subscription can never take away: files on your own device, played your way. Import a Spotify playlist, point Slotify at your library, and watch it find the songs you already own — then quietly source the rest from YouTube in one batch. No accounts. No cloud lock-in. No "this track is unavailable in your region."

Just music. Exactly where you left it.

---

## Why Slotify?

Streaming services own your playlists. Cancel, and they walk out the door with them.

Slotify is built on one stubborn idea: **your taste should outlive your subscription.** So it treats a playlist as a *recipe*, not a hostage. Slotify reads the track list from Spotify (metadata only — never audio), fuzzy-matches it against the files on your disk, and fills the gaps with YouTube downloads you can actually keep. The result: the same playlist, except now it's yours forever.

---

## The good stuff

### 🎚️ Loudness balance — the feature you didn't know you needed
Analyzed your whole playlist? Slotify knows exactly how loud each song really is, then quietly brings them into line — **boost the quiet ones, tame the loud ones, and limit the peaks** so nothing blows out your ears. Every song at the same perceived volume, no heavy-handed compression. And you can dial any track's correction by hand. Your ears will thank you.

### 🎲 Four ways to shuffle
Linear. Shuffle. **Artist blocks** (2 songs per artist, then move on — no same-artist fatigue). **Artist ALL** (one full run per artist). Cycle through them from the player bar and find the one that fits your mood.

### 📥 Batch sourcing
Unmatched rows? Hit one button. Slotify searches YouTube for every missing track, ranks the results by how well they match, and downloads the winners — named properly, tagged properly, auto-pinned to the right row. Quality threshold adjustable. One button to stop it mid-run.

### 🧰 It fixes what breaks
Corrupt files get quarantined instead of crashing your night. Broken rows show up as "To be sourced" instead of disappearing. Renaming, healing, re-linking — the boring rescue work, handled.

### 🎧 It listens to your hardware
Playback controls on your **lock screen**. Pauses itself when your **Bluetooth headphones disconnect** (goodbye, surprise speaker blasts). An **Up Next** queue you can reorder and trim. Playback resumes exactly where you stopped it — even after a full app restart.

### 🖼️ And it looks good doing it
Album art from your own files becomes the backdrop behind the playlists. Cover art that breathes, instead of generic gradients.

---

## How it works (three steps, no magic)

1. **Paste a Spotify playlist link** (or search public playlists) — Slotify reads the track list.
2. **Point it at your music** — the library on your device (or your NAS folder). Slotify matches what it can find, by tags *and* filenames.
3. **Fill the gaps** — unmatched rows get a **Find on YouTube** button (one at a time) or a **batch run** that sources the whole list. Files land in your music folder, properly named, ready to go.

Then you just play. Linearly, shuffled, or artist-by-artist. Your call.

---

## Install

Grab the latest **[slotify.apk](./slotify.apk)** and sideload it:

1. Download `slotify.apk` on your Android device (8.0+)
2. Open the file and allow installs from your browser/file manager when prompted
3. Launch Slotify, grant music access, point it at your library
4. Paste a playlist link and go

> **A note on how this works:** Spotify is used only to *read* playlist metadata — never to fetch audio. Slotify plays **your files** (and files you acquire yourself). It's a personal library manager, not a streaming service. Your collection stays on your device; nothing phones home.

---

## Under the hood (for the curious)

Kotlin Multiplatform + Compose Multiplatform — desktop-first (Linux/macOS/Windows), Android shares the same brain. Pure-Kotlin EBU R128 loudness analysis. Android `DynamicsProcessing` limiter. yt-dlp batch sourcing. The whole thing is one clean, hackable codebase.

---

**Stop renting your playlists.** Download Slotify and take them home.
