#
# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
#

# Inherit from those products. Most specific first.
$(call inherit-product, $(SRC_TARGET_DIR)/product/core_64_bit.mk)
TARGET_SUPPORTS_OMX_SERVICE := false
$(call inherit-product, $(SRC_TARGET_DIR)/product/full_base_telephony.mk)
$(call inherit-product, $(SRC_TARGET_DIR)/product/non_ab_device.mk)

# Inherit some common Lineage / RisingOS stuff.
# miatoll ships proprietary Qualcomm WfdService/WfdCommon.jar
TARGET_PROVIDES_WFD := true

$(call inherit-product, vendor/lineage/config/common_full_phone.mk)

# Inherit from miatoll device
$(call inherit-product, device/xiaomi/miatoll/atoll.mk)

# Inherit private signing keys (releasekey) if present
$(call inherit-product-if-exists, vendor/lineage-priv/keys/keys.mk)

# Boot animation resolution
TARGET_SCREEN_HEIGHT := 2400
TARGET_SCREEN_WIDTH := 1080

# Device identifiers
PRODUCT_NAME := lineage_miatoll
PRODUCT_DEVICE := miatoll
PRODUCT_MANUFACTURER := Xiaomi
PRODUCT_BRAND := Redmi
PRODUCT_MODEL := SM6250

PRODUCT_GMS_CLIENTID_BASE := android-google

# Fix missing ro.build.product for non-AB OTA package generation
PRODUCT_SYSTEM_PROPERTIES += \
    ro.build.product=miatoll

# ==============================================================================
# RisingOS Maintainer & Device Info
# ==============================================================================

# Lunch banner & version control maintainer variable
RISING_MAINTAINER := AbdoElbanaa

# Chipset, Maintainer, and Fingerprint overrides (ro.rising.chipset / ro.rising.maintainer)
PRODUCT_BUILD_PROP_OVERRIDES += \
    BuildDesc="miatoll_global-user 12 SKQ1.211019.001 V14.0.3.0.SJZMIXM release-keys" \
    BuildFingerprint=Redmi/miatoll_global/miatoll:12/RKQ1.211019.001/V14.0.3.0.SJZMIXM:user/release-keys \
    RisingChipset="Snapdragon 720G" \
    RisingMaintainer="${RISING_MAINTAINER}"

# Hardware fallback properties in vendor/rising/config/version.mk
# (RAM & Storage are auto-detected dynamically by DeviceInfoUtil across 4/6/8GB & 64/128GB variants)
RISING_BATTERY := 5020mAh
RISING_DISPLAY := 1080x2400

# ==============================================================================
# RisingOS GMS / Package Type Flags
# ==============================================================================

# Ship Google Mobile Services (true = GAPPS, false = VANILLA)
WITH_GMS := true

# Ship Mini GAPPS instead of Full GAPPS (only used when WITH_GMS := true)
# TARGET_USES_MINI_GAPPS := true

# Ship Core/Pico GAPPS instead of Full GAPPS (sets RISING_PACKAGE_TYPE=CORE)
# TARGET_USES_PICO_GAPPS := true

# Ship MicroG instead of GMS (automatically forces WITH_GMS := false)
# WITH_MICROG := true

# GMS Full extras (only used when WITH_GMS := true and Full/Mini GAPPS is active)
# Ship Google Pixel Live Wallpapers
TARGET_INCLUDE_LIVE_WALLPAPERS := true

# Ship Google Photos
TARGET_INCLUDE_PHOTOS := true

# Ship Google Play Services for AR (ARCore)
TARGET_INCLUDE_STOCK_ARCORE := true

# Ship Mosey (Pixel Quick Share <-> AirDrop daemon; nopauth for ARMv8.2 SM6250)
TARGET_INCLUDE_MOSEY := true
TARGET_USES_MOSEY_NOPAUTH := true

# ==============================================================================
# RisingOS UI, Launchers & Camera Flags
# ==============================================================================

# Enable system & SurfaceFlinger background blur
TARGET_ENABLE_BLUR := true

# Ship Lineage Aperture camera (false = include Aperture, true = exclude Aperture)
PRODUCT_NO_CAMERA := true

# Use Pixel Launcher as default launcher instead of Launcher3 (requires WITH_GMS := true)
TARGET_DEFAULT_PIXEL_LAUNCHER := true

# Ship Lawnchair + Lawnicons for QuickSwitch (requires WITH_GMS := true)
TARGET_PREBUILT_LAWNCHAIR_LAUNCHER := true

# Ship legacy static Rising bootanimation instead of the selectable modern bootanimations
TARGET_SHIP_LEGACY_BOOT_ANIMATION := false

# Optional GBoard keyboard height scale ratio (float, e.g. 1.0 - 1.2; unset = default)
# TARGET_GBOARD_KEY_HEIGHT := 1.0

# ==============================================================================
# RisingOS Features & Addons Flags
# ==============================================================================

# Enable Quick Tap (back double-tap / ColumbusService + quick_tap)
TARGET_SUPPORTS_QUICK_TAP := true

# Enable generic Face Unlock (Sense/Megvii)
TARGET_FACE_UNLOCK_SUPPORTED := true

# Ship Basic Call Recorder (BCR)
TARGET_INCLUDE_BCR := true

# Ship Gramophone music player
TARGET_INCLUDE_GRAMOPHONE := true

# Exclude Lineage AudioFX equalizer (only applies to Vanilla builds where WITH_GMS := false)
TARGET_EXCLUDES_AUDIOFX := false

# ==============================================================================
# RisingOS Performance & System Flags
# ==============================================================================

# Enable activity animation performance override (sets persist.sys.activity_anim_perf_override=true
# and debug.sf.predict_hwc_composition_strategy=0)
PERF_ANIM_OVERRIDE := true

# SurfaceFlinger uclamp boost (sets ro.surface_flinger.uclamp.min=135)
# Kept false because device/xiaomi/miatoll/vendor.prop already sets uclamp.min=165 for miatoll
SURFACE_FLINGER_BOOST := false
