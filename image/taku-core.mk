TAKU_RELEASE_HARDENED ?= true

$(call inherit-product, vendor/taku/image/product-branding.mk)
TAKU_INCLUDE_GOOGLE_APPS ?= true
ifeq ($(TAKU_INCLUDE_GOOGLE_APPS),true)
$(call inherit-product, vendor/taku/image/google-services.mk)
ifneq ($(wildcard vendor/taku/image/google-apps.mk),)
$(call inherit-product, vendor/taku/image/google-apps.mk)
endif
endif

$(eval PRODUCT_PACKAGES += $(_taku_device_debug_packages))
# Optional native preview; stage the checksum-pinned AARs before opting in.
ifeq ($(TAKU_PREINSTALL_TRYON),true)
$(call soong_config_set,taku_tryon,preinstall,true)
PRODUCT_PACKAGES_DEBUG += TakuTryOn
endif

_taku_core_packages := \
    TakuSurfaces \
    TakuArrival \
    TakuNotebook \
    TakuSurf \
    TakuSurfBrowserOverlay \
    TakuMemory \
    TakuAssistant \
    TakuAgent \
    TakuClock \
    TakuWeather \
    TakuAudioEngine \
    agentos-task-broker \
    agentos-virtual-display \
    agentos-resolver-bridge \
    taku-device \
    taku-device-probe \
    phone-display \
    taku-display-lock \
    taku-display-migrate \
    taku-runtime-start \
    taku-netguard \
    taku-codex-launcher \
    taku-codex-runtime \
    taku-code-mode-host \
    taku-plugin \
    taku-magpie-launcher \
    taku-magpie-gate \
    taku-magpie-runtime \
    taku-codex-license \
    taku-codex-notice \
    taku-magpie-license \
    taku-task-result-schema \
    taku-runtime-ca-bundle

_taku_debug_packages :=
ifneq ($(TAKU_RELEASE_HARDENED),true)
_taku_debug_packages += \
    taku-godmode-plugin-sdk \
    taku-godmode-host \
    taku-godmode-host-launcher \
    taku-adb \
    taku-rea-pack \
    taku-rea-provision \
    taku-rea-mcp \
    taku-rea-pack-config \
    TakuGodMode \
    taku-codex-runtime-archive \
    taku-code-mode-runtime-archive
PRODUCT_COPY_FILES += $(call find-copy-subdir-files,*,vendor/taku/system/plugins/rea-provider,$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/taku/rea-provider)
endif

# These modules ship locked ARM64-only native code (JNI or executables). Custom
# Goldfish x86_64 images have no ARM translation, so x86_64 products set
# TAKU_NATIVE_ABI := x86_64 and leave them out instead of installing dead bytes.
# image/emulator/build.sh records the omitted modules in images.json.
TAKU_NATIVE_ABI ?= arm64
TAKU_ARM64_ONLY_PACKAGES := \
    TakuAudioEngine \
    taku-magpie-runtime \
    taku-codex-runtime \
    taku-code-mode-host \
    taku-codex-runtime-archive \
    taku-code-mode-runtime-archive
ifeq ($(TAKU_NATIVE_ABI),arm64)
PRODUCT_PACKAGES += $(_taku_core_packages)
PRODUCT_PACKAGES_DEBUG += $(_taku_debug_packages)
else ifeq ($(TAKU_NATIVE_ABI),x86_64)
PRODUCT_PACKAGES += $(filter-out $(TAKU_ARM64_ONLY_PACKAGES),$(_taku_core_packages))
PRODUCT_PACKAGES_DEBUG += $(filter-out $(TAKU_ARM64_ONLY_PACKAGES),$(_taku_debug_packages))
else
$(error Unsupported TAKU_NATIVE_ABI=$(TAKU_NATIVE_ABI) (expected arm64 or x86_64))
endif
PRODUCT_SYSTEM_EXT_PROPERTIES += ro.taku.image.channel=development
PRODUCT_SYSTEM_EXT_PROPERTIES += ro.taku.home.package=org.agentos.agent
SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += vendor/taku/image/home/sepolicy vendor/taku/image/sepolicy
$(eval PRODUCT_SYSTEM_EXT_PROPERTIES += $(_taku_device_system_ext_properties))

PRODUCT_COPY_FILES += \
    vendor/taku/image/runtime/resolv.conf:$(TARGET_COPY_OUT_SYSTEM)/etc/resolv.conf
PRODUCT_COPY_FILES += $(foreach file,$(shell cat vendor/taku/image/app-kit-files.txt), \
    vendor/taku/tooling/app-kit/$(file):$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/taku/app-kit/$(file))
PRODUCT_ARTIFACT_PATH_REQUIREMENT_ALLOWED_LIST += system/etc/resolv.conf

# Pixel Launcher/Gemini are absent from the selected Lineage package set.
# Keep the upstream recents provider until Taku implements the Quickstep contract.

# Gesture navigation (Figma 1-6): one horizontal handle instead of back/home/recents.
# OverlayManager enables this default overlay at boot only while no navigation-bar overlay
# is enabled in its category, so a mode the user picks in Settings is kept. Swipe-up
# home/recents uses the upstream recents provider kept above.
PRODUCT_PACKAGES += NavigationBarModeGesturalOverlay
PRODUCT_PRODUCT_PROPERTIES += ro.boot.vendor.overlay.theme=com.android.internal.systemui.navbar.gestural

# Assistant gesture: double tap on the handle (image/launcher/, applied by
# apply-launcher-patches.py) replaces the bottom-corner swipe, whose default this
# overlay turns off. Settings.Secure.assist_touch_gesture_enabled=1 still restores it.
PRODUCT_PACKAGES += TakuGestureOverlay

# Taku lock screen (docs/lock-screen.md). The SystemUI code is applied by
# apply-lockscreen-patches.py; these overlays set the default shortcuts (Flashlight,
# Camera), their geometry, and keep face unlock on the lock screen. The design's fonts
# and default lock wallpaper are product files; WallpaperManager reads the default
# lock wallpaper from ro.config.lock_wallpaper until the user picks another.
PRODUCT_PACKAGES += TakuLockscreenSystemUIOverlay TakuLockscreenFrameworkOverlay
PRODUCT_COPY_FILES += \
    vendor/taku/system/assistant/res/font/space_grotesk_regular.ttf:$(TARGET_COPY_OUT_PRODUCT)/fonts/taku/SpaceGrotesk-Regular.ttf \
    vendor/taku/system/assistant/res/font/hanken_grotesk_regular.ttf:$(TARGET_COPY_OUT_PRODUCT)/fonts/taku/HankenGrotesk-Regular.ttf \
    vendor/taku/system/assistant/res/font/hanken_grotesk_medium.ttf:$(TARGET_COPY_OUT_PRODUCT)/fonts/taku/HankenGrotesk-Medium.ttf \
    vendor/taku/system/assistant/design-system/licenses/SpaceGrotesk-OFL.txt:$(TARGET_COPY_OUT_PRODUCT)/fonts/taku/SpaceGrotesk-OFL.txt \
    vendor/taku/system/assistant/design-system/licenses/HankenGrotesk-OFL.txt:$(TARGET_COPY_OUT_PRODUCT)/fonts/taku/HankenGrotesk-OFL.txt \
    vendor/taku/system/lockscreen/media/default_lock_wallpaper.jpg:$(TARGET_COPY_OUT_PRODUCT)/media/taku/lockscreen/default_lock_wallpaper.jpg
PRODUCT_PRODUCT_PROPERTIES += ro.config.lock_wallpaper=/product/media/taku/lockscreen/default_lock_wallpaper.jpg

# Locked, read-only ASR/TTS resources; no first-boot download or data seeding.
ifeq ($(TAKU_NATIVE_ABI),arm64)
include vendor/taku/system/audio-engine/models/rom-files.mk
endif
