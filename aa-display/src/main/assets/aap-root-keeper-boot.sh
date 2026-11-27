#!/system/bin/sh
# Started by /data/adb/service.d at boot (Magisk / KernelSU style).
# The keeper itself waits for /data/data to become readable after first unlock.
if command -v setsid >/dev/null 2>&1; then
  (setsid sh /data/adb/aadisplay/aap-keeper.sh </dev/null >/dev/null 2>&1 &)
else
  (nohup sh /data/adb/aadisplay/aap-keeper.sh </dev/null >/dev/null 2>&1 &)
fi
