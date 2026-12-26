#!/usr/bin/env bash
# Gera o pacote distribuível do plugin e o coloca junto aos pacotes do Palco Studio.
#
#   plugin/build.sh
#
# Saídas:
#   dist/plugin/PalcoStudio-Plugin-<versão>.zip   (manifest.json na raiz — pronto para
#                                                  "Carregar sem compactação" depois de extrair)
#   dist/PalcoStudio-Windows-x64/plugin/          (pasta pronta ao lado do executável)
#   dist/PalcoStudio-Linux-x64/plugin/            (idem, no pacote Linux)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
VERSION="$(python3 -c "import json,sys; print(json.load(open(sys.argv[1]))['version'])" "$HERE/manifest.json")"
NAME="PalcoStudio-Plugin-${VERSION}"
DIST="$ROOT/dist"
STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT

echo "== Plugin Palco Studio v${VERSION} =="

# 1) Verificação de sintaxe dos scripts (precisa de Node.js; se não houver, avisa e segue).
if command -v node >/dev/null 2>&1; then
  for f in background.js content.js popup.js; do
    node --check "$HERE/$f"
  done
  echo "sintaxe OK (background.js, content.js, popup.js)"
else
  echo "aviso: Node.js não encontrado — pulei a verificação de sintaxe"
fi

# 2) Validação básica do manifest.
python3 - "$HERE/manifest.json" <<'PY'
import json, sys
m = json.load(open(sys.argv[1], encoding="utf-8"))
for key in ("manifest_version", "name", "version", "action", "background", "content_scripts"):
    assert key in m, f"manifest.json sem '{key}'"
assert m["manifest_version"] == 3
print("manifest OK:", m["name"], m["version"])
PY

# 3) Pacote ZIP: conteúdo da extensão (sem arquivos de desenvolvimento).
mkdir -p "$DIST/plugin"
rm -f "$DIST/plugin/${NAME}.zip"
cp -r "$HERE" "$STAGE/plugin"
rm -f "$STAGE/plugin/build.sh" "$STAGE/plugin/package.json" "$STAGE/plugin/README.md"
(cd "$STAGE/plugin" && zip -qr "$DIST/plugin/${NAME}.zip" .)
unzip -tq "$DIST/plugin/${NAME}.zip" >/dev/null
echo "ZIP: dist/plugin/${NAME}.zip ($(stat -c%s "$DIST/plugin/${NAME}.zip") bytes)"

# 4) Pasta plugin/ ao lado dos executáveis, nos pacotes já montados.
for pkg in PalcoStudio-Windows-x64 PalcoStudio-Linux-x64; do
  if [ -d "$ROOT/dist/$pkg" ]; then
    rm -rf "$ROOT/dist/$pkg/plugin"
    cp -r "$STAGE/plugin" "$ROOT/dist/$pkg/plugin"
    echo "copiado para dist/$pkg/plugin"
  fi
done
