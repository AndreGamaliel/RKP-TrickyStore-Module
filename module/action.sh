#!/system/bin/sh
# 1-tap Action button for KernelSU-Next / KernelSU / APatch / Magisk Manager
# Smart setup:
#  - If user imported/placed a manual keybox, uses it (never overwrites / skips rkp_ta).
#  - Otherwise generates a Google RKP keybox via Qualcomm KeyMint TA.
#  - Applies imported PIF (if present) + boot-state prop spoof + restarts GMS & Play Store.

MODDIR="${0%/*}"
CONFIG_DIR="/data/adb/tricky_store"
KEYBOX="$CONFIG_DIR/keybox.xml"
RKP_TA="$MODDIR/bin/rkp_ta"
RKP_DEX="$MODDIR/rkp_provisioner.dex"
LOG_FILE="$CONFIG_DIR/rkp.log"

mkdir -p "$CONFIG_DIR"

echo "========================================="
echo "  RKP TrickyStore All-in-One"
echo "  Keybox + Manual PIF Setup"
echo "========================================="
echo ""

# 1. Boot-state prop spoof (if enabled)
if [ ! -f "$CONFIG_DIR/.no_prop_spoof" ] && [ -f "$MODDIR/post-fs-data.sh" ]; then
  sh "$MODDIR/post-fs-data.sh"
  echo "- Boot-state props: applied (green / locked)"
fi

# 2. Detect whether user has a manual / imported keybox
USE_MANUAL=0
KB_DEVICE_ID=""
if [ -f "$KEYBOX" ]; then
  KB_DEVICE_ID=$(sed -n 's/.*DeviceID="\([^"]*\)".*/\1/p' "$KEYBOX" | head -n 1)
  if [ -f "$CONFIG_DIR/.manual_keybox" ]; then
    USE_MANUAL=1
  elif [ -n "$KB_DEVICE_ID" ] && [ "$KB_DEVICE_ID" != "sw" ] && [ "$KB_DEVICE_ID" != "RKP-TrickyStore" ]; then
    # User manually dropped a custom keybox (not AOSP 'sw' fallback, not our auto-RKP)
    USE_MANUAL=1
    touch "$CONFIG_DIR/.manual_keybox"
  fi
fi

RC=0
if [ "$USE_MANUAL" -eq 1 ]; then
  echo "- Manual / imported keybox detected (DeviceID=${KB_DEVICE_ID:-custom})."
  echo "- Skipping RKP generation and keeping your imported keybox."
  if [ -f "$RKP_DEX" ]; then
    echo ""
    /system/bin/app_process64 -Djava.class.path="$RKP_DEX" "$MODDIR" RkpProvisioner status "$RKP_TA" "$KEYBOX" 2>&1 || true
  fi
  printf '[%s] action: using manual keybox (DeviceID=%s)\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo action)" "${KB_DEVICE_ID:-custom}" >> "$LOG_FILE"
else
  if [ ! -x "$RKP_TA" ] || [ ! -f "$RKP_DEX" ]; then
    echo "! RKP binary/dex missing — import a manual keybox via WebUI."
    RC=1
  else
    echo "- No manual keybox found; generating Google RKP keybox..."
    echo ""
    OUT=$(/system/bin/app_process64 -Djava.class.path="$RKP_DEX" "$MODDIR" RkpProvisioner force "$RKP_TA" "$KEYBOX" 2>&1)
    RC=$?
    echo "$OUT"
    printf '[%s] action (rc=%s): %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo action)" "$RC" "$OUT" >> "$LOG_FILE"
    if [ "$RC" -eq 0 ]; then
      rm -f "$CONFIG_DIR/.rkp_ta_rejected"
    elif [ "$RC" -eq 10 ]; then
      touch "$CONFIG_DIR/.rkp_ta_rejected"
      echo ""
      echo "! Your device's KeyMint TA rejected RKP CSR v2 (status -100)."
      echo "! Import a manual keybox.xml in WebUI and tap Action again."
    fi
  fi
fi

# 3. Apply manually imported PIF (if present)
echo ""
if [ -f "$CONFIG_DIR/pif.json" ] || [ -f "$CONFIG_DIR/pif.prop" ]; then
  if [ -f "$MODDIR/apply_pif.sh" ]; then
    sh "$MODDIR/apply_pif.sh"
    echo "- Imported PIF: applied ($(basename "$([ -f "$CONFIG_DIR/pif.json" ] && echo "$CONFIG_DIR/pif.json" || echo "$CONFIG_DIR/pif.prop")"))"
    echo "  (Note: if you just imported a new PIF, reboot once so Zygote refreshes Build.*)"
  fi
else
  echo "- Imported PIF: none (optional — import pif.json / pif.prop in WebUI)"
fi

# 4. Verify TrickyStoreOSS daemon & restart GMS / Play Store
echo ""
if pgrep -f "TrickyStoreOSS" >/dev/null 2>&1; then
  echo "- TrickyStoreOSS daemon: RUNNING (keybox hot-reloaded)"
else
  echo "! TrickyStoreOSS daemon: NOT RUNNING (reboot if you just installed)"
fi

am force-stop com.google.android.gms com.google.android.gms.unstable com.android.vending 2>/dev/null || true
echo "- Restarted Google Play Services & Play Store"
echo ""
echo "Done! Check Play Integrity now."

exit "$RC"
