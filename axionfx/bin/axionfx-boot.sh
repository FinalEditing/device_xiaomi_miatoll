#!/system/bin/sh
# AxionFx Native System Boot Setup
PKG="com.android.axion.axionfx"

# Wait up to 30s for PackageManager to register AxionFx
i=0
while [ $i -lt 15 ]; do
    if pm path "$PKG" >/dev/null 2>&1; then
        break
    fi
    sleep 2
    i=$((i + 1))
done

if pm path "$PKG" >/dev/null 2>&1; then
    # Grant runtime permissions
    pm grant --all-permissions "$PKG" >/dev/null 2>&1 || true
    pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
    pm grant "$PKG" android.permission.BLUETOOTH_CONNECT >/dev/null 2>&1 || true

    # Configure AppOps (overlay + prevent auto-revoke)
    appops set "$PKG" SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1 || true
    appops set "$PKG" AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore >/dev/null 2>&1 || true

    # Ensure external app directories exist
    mkdir -p /storage/emulated/0/Android/data/"$PKG"/files /storage/emulated/0/Android/data/"$PKG"/cache 2>/dev/null || true
fi
exit 0
