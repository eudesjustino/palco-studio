#!/usr/bin/env bash
# Palco Studio - iniciador para Linux (usa o Java 21 e o VLC instalados no sistema).
# Variaveis opcionais: PALCO_JAVA_OPTS (ex.: "-Dpalco.dataDir=/tmp/palco"), PALCO_DATA_DIR.
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
# shellcheck disable=SC2086
exec "$JAVA_BIN" -Dpalco.home="$DIR" -Dfile.encoding=UTF-8 -Xms128m -Xmx768m -XX:+UseG1GC -XX:MaxGCPauseMillis=40 -XX:ReservedCodeCacheSize=128m ${PALCO_JAVA_OPTS:-} \
  -cp "$DIR/app/*:$DIR/app/lib/*" br.com.palco.Launcher "$@"
