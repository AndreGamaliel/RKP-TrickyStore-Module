#!/system/bin/sh
# 1-tap Action button for KernelSU-Next / KernelSU / APatch / Magisk Manager

MODDIR="${0%/*}"
CONFIG_DIR="/data/adb/tricky_store"
KEYBOX="$CONFIG_DIR/keybox.xml"
RKP_TA="$MODDIR/bin/rkp_ta"
RKP_DEX="$MODDIR/rkp_provisioner.dex"
LOG_FILE="$CONFIG_DIR/rkp.log"

mkdir -p "$CONFIG_DIR"

echo "========================================="
echo "  RKP TrickyStore All-in-One"
echo "  1-Click Google RKP Keybox Generator"
echo "========================================="
echo ""

if [ ! -x "$RKP_TA" ]; then
  echo "ERROR: $RKP_TA not found or not executable."
  echo "Make sure you are on an arm64 Qualcomm device."
  exit 1
fi

if [ ! -f "$RKP_DEX" ]; then
  echo "ERROR: $RKP_DEX not found."
  exit 1
fi

# Re-apply boot-state props if enabled
if [ ! -f "$CONFIG_DIR/.no_prop_spoof" ] && [ -f "$MODDIR/post-fs-data.sh" ]; then
  sh "$MODDIR/post-fs-data.sh"
fi

echo "- Running Qualcomm KeyMint TA CSR v2 + Google RKP..."
echo ""

OUT=$(/system/bin/app_process64 -Djava.class.path="$RKP_DEX" "$MODDIR" RkpProvisioner force "$RKP_TA" "$KEYBOX" 2>&1)
RC=$?

echo "$OUT"
printf '[%s] action (rc=%s): %s\n' "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo action)" "$RC" "$OUT" >> "$LOG_FILE"
echo ""

if [ "$RC" -eq 0 ]; then
  rm -f "$CONFIG_DIR/.rkp_ta_rejected"
  if pgrep -f "TrickyStoreOSS" >/dev/null 2>&1; then
    echo "- TrickyStoreOSS daemon: RUNNING (hot-reloads keybox automatically)"
  else
    echo "! TrickyStoreOSS daemon: NOT RUNNING (reboot if you just installed)"
  fi
  echo ""
  echo "Done! Test Play Integrity now."
elif [ "$RC" -eq 10 ]; then
  touch "$CONFIG_DIR/.rkp_ta_rejected"
  echo "! Your device's KeyMint TA rejected the CSR (status -100)."
  echo "! You can still place a custom keybox at $KEYBOX."
fi

exit "$RC"
