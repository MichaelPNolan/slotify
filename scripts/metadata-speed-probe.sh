#!/usr/bin/env bash
# Probe metadata sources for speed / health. Safe: read-only GETs.
# Usage: ./scripts/metadata-speed-probe.sh
set -euo pipefail
UA='Slotify/0.3.8 (local metadata speed probe)'
probe() {
  local name="$1"; shift
  local out
  out=$(curl -sS -o /tmp/meta_probe_body -w 'http=%{http_code} t=%{time_total} ttfb=%{time_starttransfer} size=%{size_download}' \
    --max-time 12 -A "$UA" "$@" 2>/tmp/meta_probe_err) || out="ERR $(tr '\n' ' ' < /tmp/meta_probe_err)"
  echo "$name | $out"
}

echo '=== MusicBrainz (rate-limits bursts; 1 req/s policy) ==='
probe 'MB-recording' 'https://musicbrainz.org/ws/2/recording?query=artist:Radiohead%20AND%20recording:Creep&fmt=json&limit=3'
sleep 1.2
probe 'MB-artist' 'https://musicbrainz.org/ws/2/artist/a74b1b7f-71a5-4011-9441-d0b5e4122711?fmt=json'
sleep 1.2
probe 'MB-burst-x3' 'https://musicbrainz.org/ws/2/recording?query=recording:Creep%20AND%20artist:Radiohead&fmt=json&limit=1' &
probe 'MB-burst-x3b' 'https://musicbrainz.org/ws/2/recording?query=recording:Creep%20AND%20artist:Radiohead&fmt=json&limit=1' &
probe 'MB-burst-x3c' 'https://musicbrainz.org/ws/2/recording?query=recording:Creep%20AND%20artist:Radiohead&fmt=json&limit=1' &
wait

echo '=== Fast keyless sources ==='
probe 'Deezer' 'https://api.deezer.com/search?q=Radiohead%20Creep&limit=3'
probe 'LRCLIB-search' 'https://lrclib.net/api/search?track_name=Creep&artist_name=Radiohead'
probe 'LRCLIB-get' 'https://lrclib.net/api/get?artist_name=Radiohead&track_name=Creep'
probe 'iTunes' 'https://itunes.apple.com/search?term=radiohead+creep&entity=song&limit=3'
probe 'Wikipedia' 'https://en.wikipedia.org/api/rest_v1/page/summary/Radiohead'
probe 'CAA-front' 'https://coverartarchive.org/release-group/a1464297-b465-3f04-8b87-5776c8a3d1c2/front-250'
