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

# Only one keeper, and never kill a reused pid from an unrelated process.
if [ -f "$PIDFILE" ]; then
  OLD=$(cat "$PIDFILE" 2>/dev/null)
  if [ -n "$OLD" ] && tr '\0' ' ' < /proc/$OLD/cmdline 2>/dev/null | grep -q 'aap-keeper.sh'; then
    kill "$OLD" 2>/dev/null
  fi
fi
echo $$ > "$PIDFILE"

audit=1
LOG() {
  [ "$audit" = "false" ] && return
  [ -f "$AUDIT" ] || return
  echo "$(date '+%m-%d %H:%M:%S') [root-keeper] $*" >> "$AUDIT" 2>/dev/null
}
LOG "keeper start pid=$$"

while true; do
  # At boot before first unlock, /data/data is not readable yet: wait.
  if [ ! -r "$PREF" ]; then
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
