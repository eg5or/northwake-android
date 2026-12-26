#!/usr/bin/env bash
# Живой лог приложения: логи Kotlin/Compose + сообщения ядра veil-core.
#
#   ./Scripts/logcat.sh            # фильтр по процессу приложения
#   ./Scripts/logcat.sh all        # вообще всё (шумно)
#   ./Scripts/logcat.sh crash      # только падения
#   ./Scripts/logcat.sh core       # только строки veil-core
set -uo pipefail
ADB="${ADB:-adb}"
PKG="${PKG:-io.github.eg5or.northwake.android.debug}"

case "${1:-app}" in
  all)
    "$ADB" logcat -v color
    ;;
  crash)
    "$ADB" logcat -v color -b crash '*:E'
    ;;
  core)
    "$ADB" logcat -v color -s 'rynet:*' 'VeilCore:*'
    ;;
  *)
    PID=$("$ADB" shell pidof -s "$PKG" | tr -d '\r')
    if [ -z "$PID" ]; then
      echo "Сначала запустите $PKG на выбранном устройстве."
      exit 1
    fi
    echo "PID $PID — Ctrl+C чтобы выйти"
    "$ADB" logcat -v color --pid="$PID"
    ;;
esac
