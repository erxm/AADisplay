#!/system/bin/sh
# AADisplay AAP root keeper.
# Keeps AapEgressService alive while route=aap + auto + AapRootKeepAlive.
# Runs as root; started by /data/adb/service.d at boot or by the app.
PKG=io.github.nitsuya.aa.display
PREF=/data/data/$PKG/shared_prefs/aadisplay_config.xml
AUDIT=/sdcard/Android/data/$PKG/files/route-audit.log
PIDFILE=/data/local/tmp/aadisplay-aap-keeper.pid
SERVICE=$PKG/.aap.AapEgressService
ACTION=$PKG.local.aap.action.START_WIRELESS

SELF=/data/adb/aadisplay/aap-keeper.sh

# Keep this startup path free of process-killing: the App's root job kills all
# `sh <keeper path>` processes *before* launching this script. A ps loop here
# would see its own pipeline shell and could kill the keeper it is starting
# (e10 regression). The PID-file ownership check in the loop below handles any
# keeper that survived.
echo $$ > "$PIDFILE"
chmod 600 "$PIDFILE" 2>/dev/null

audit=1
LOG() {
  [ "$audit" = "false" ] && return
  [ -f "$AUDIT" ] || return
  echo "$(date '+%m-%d %H:%M:%S') [root-keeper] $*" >> "$AUDIT" 2>/dev/null
}
LOG "keeper start pid=$$"

while true; do
  # Another keeper (app restart / new deployment) replaced the pid file:
  # let the newest one own the loop instead of two keepers racing.
  CUR=$(cat "$PIDFILE" 2>/dev/null)
  if [ "$CUR" != "$$" ]; then
    exit 0
  fi

  # At boot before first unlock, /data/data is not readable yet: wait.
  # If pm answers and the package is gone, the app was uninstalled: clean up the
  # root artifacts instead of leaving a keeper (and boot script) behind forever.
  if [ ! -r "$PREF" ]; then
    if pm list packages >/dev/null 2>&1; then
      if ! pm list packages 2>/dev/null | grep -q "package:$PKG$"; then
        LOG "package missing; removing keeper"
        cmd wifi network-requests-set-user-approved "$PKG" no >/dev/null 2>&1
        rm -f /data/adb/service.d/aadisplay-aap-keeper.sh "$SELF" "$PIDFILE"
        exit 0
      fi
    fi
    sleep 30
    continue
  fi

  audit=$(sed -n 's/.*name="RouteAudit" value="\([^"]*\)".*/\1/p' "$PREF" 2>/dev/null | head -1)
  route=$(sed -n 's/.*<string name="AapRoute">\([^<]*\)<.*/\1/p' "$PREF" 2>/dev/null | head -1)
  auto=$(sed -n 's/.*name="AapEnabled" value="\([^"]*\)".*/\1/p' "$PREF" 2>/dev/null | head -1)
  keep=$(sed -n 's/.*name="AapRootKeepAlive" value="\([^"]*\)".*/\1/p' "$PREF" 2>/dev/null | head -1)
  [ -z "$route" ] && route=legacy
  [ -z "$auto" ] && auto=true
  [ -z "$keep" ] && keep=true

  if [ "$route" != "aap" ] || [ "$auto" = "false" ] || [ "$keep" = "false" ]; then
    LOG "exit route=$route auto=$auto keep=$keep"
    # 撤销 AAP 会话期间设置的 Wi-Fi 网络请求批准；App 进程可能已经被杀，
    # 不能只依赖 AapEgressService.onDestroy()。
    cmd wifi network-requests-set-user-approved "$PKG" no >/dev/null 2>&1
    rm -f "$PIDFILE"
    exit 0
  fi

  if ! dumpsys activity services "$PKG" 2>/dev/null | grep -q "AapEgressService"; then
    LOG "AAP service missing; am start-foreground-service"
    am start-foreground-service -n "$SERVICE" -a "$ACTION" >/dev/null 2>&1
    LOG "am result=$?"
  fi
  sleep 30
done
