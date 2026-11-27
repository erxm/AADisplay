#!/system/bin/sh
# Started by /data/adb/service.d at boot (Magisk / KernelSU style).
# The keeper itself waits for /data/data to become readable after first unlock.
KEEPER=/data/adb/aadisplay/aap-keeper.sh
if [ ! -f "$KEEPER" ]; then
  # App was uninstalled (or the keeper dir was removed): drop the boot hook too.
  # Use the known absolute path, never "$0" (the runner may invoke via `sh -c`).
  rm -f /data/adb/service.d/aadisplay-aap-keeper.sh
  exit 0
fi
if command -v setsid >/dev/null 2>&1; then
  (setsid sh "$KEEPER" </dev/null >/dev/null 2>&1 &)
else
  (nohup sh "$KEEPER" </dev/null >/dev/null 2>&1 &)
fi
