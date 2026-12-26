#!/system/bin/sh
# Clear AxionFx caches without wiping user EQ presets
PKG="com.android.axion.axionfx"
rm -rf /data/user*/0/"$PKG"/cache/* /data/user*/0/"$PKG"/code_cache/* 2>/dev/null || true
rm -rf /storage/emulated/0/Android/data/"$PKG"/cache/* 2>/dev/null || true
echo "AxionFx cache cleaned."
exit 0
