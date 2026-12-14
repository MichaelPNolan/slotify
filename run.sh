#!/usr/bin/env bash
# Launch Slotify (desktop) from the project root.
#   ./run.sh          — normal launch (real library per settings)
#   SLOTIFY_DEMO=1 ./run.sh — demo mode (fixture library + demo playlist)
set -euo pipefail
cd "$(dirname "$0")"

# Toolchain env (JDK 21, Android SDK, Gradle) — see env.sh
source ./env.sh

# User VLC plugins (slotify_dynamics). Must be in the process env before libvlc_new
# — JNA setenv is not visible to Java System.getenv that vlcj reads.
_vlc_plugs="$HOME/.local/lib/vlc/plugins"
export VLC_PLUGIN_PATH="${_vlc_plugs}:${_vlc_plugs}/audio_filter${VLC_PLUGIN_PATH:+:$VLC_PLUGIN_PATH}"

exec ./gradlew :composeApp:run --console=plain "$@"
