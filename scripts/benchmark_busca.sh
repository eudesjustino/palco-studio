#!/usr/bin/env bash
# Mede o tempo da busca do Palco Studio (yt-dlp, flat playlist) para termos variados.
# Uso: scripts/benchmark_busca.sh [quantidade] [termo1] [termo2] ...
set -euo pipefail
QTD="${1:-12}"; shift || true
TERMOS=("$@")
if [ ${#TERMOS[@]} -eq 0 ]; then
  TERMOS=("lofi hip hop radio" "jazz relaxante" "documentário sobre natureza" "gatos engraçados")
fi
YTDLP="${PALCO_YTDLP:-$(command -v yt-dlp || true)}"
if [ -z "$YTDLP" ]; then echo "yt-dlp não encontrado; defina PALCO_YTDLP"; exit 1; fi
echo "yt-dlp: $($YTDLP --version) | resultados: $QTD"
for termo in "${TERMOS[@]}"; do
  inicio=$(date +%s%3N)
  total=$("$YTDLP" --flat-playlist --dump-single-json --skip-download "ytsearch${QTD}:${termo}" 2>/dev/null | python3 -c 'import json,sys; d=json.load(sys.stdin); print(len(d.get("entries") or []))')
  fim=$(date +%s%3N)
  echo "$((fim-inicio)) ms | $total resultados | $termo"
done
