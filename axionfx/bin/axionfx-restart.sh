#!/system/bin/sh
# Re-attach AxionFx cleanly whenever audioserver restarts
PKG="com.android.axion.axionfx"
SVC="$PKG/.service.AxionFxService"

# Wait for audioserver to finish restarting
i=0
while [ $i -lt 15 ]; do
    [ "$(getprop init.svc.audioserver)" = "running" ] && break
    sleep 1
    i=$((i + 1))
done
sleep 2

if pm path "$PKG" >/dev/null 2>&1; then
    am force-stop "$PKG" >/dev/null 2>&1 || true
    sleep 1
    am start-foreground-service -n "$SVC" >/dev/null 2>&1 || am startservice -n "$SVC" >/dev/null 2>&1 || true
fi
exit 0
