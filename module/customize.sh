# shellcheck disable=SC2034
SKIPUNZIP=1
MIN_SDK=29
CONFIG_DIR=/data/adb/tricky_store

# --- Installation Context Check ---
if [ "$BOOTMODE" != true ]; then
  ui_print "! Please install in KernelSU-Next, KernelSU, APatch, or Magisk Manager"
  abort "! Install from recovery is NOT supported"
fi

if [ "$KSU" = true ] && [ "$KSU_VER_CODE" -lt 10670 ]; then
  abort "! Please update your KernelSU and KernelSU Manager"
fi

# --- Version Info ---
ui_print "***********************************************"
ui_print "  RKP TrickyStore All-in-One $(grep_prop version "$TMPDIR/module.prop")"
ui_print "  TrickyStoreOSS v3.1.0 + Yasvara RKP CSR v2"
ui_print "***********************************************"
ui_print ""

# --- Architecture Handling ---
case "$ARCH" in
  arm64) ABI_DIR="arm64-v8a" ;;
  arm)   ABI_DIR="armeabi-v7a" ;;
  x64)   ABI_DIR="x86_64" ;;
  x86)   ABI_DIR="x86" ;;
  *)     abort "! Unsupported architecture: $ARCH" ;;
esac

ui_print "- Device platform: $ARCH ($ABI_DIR)"

# --- SDK Check ---
if [ "$API" -lt "$MIN_SDK" ]; then
  abort "! Unsupported SDK: $API. Minimum required is $MIN_SDK"
fi
ui_print "- Device SDK: $API"
ui_print ""

# --- Helper to install files ---
install_file() {
  if ! unzip -qqjo "$ZIPFILE" "$1" -d "$2"; then
    abort "! Failed to extract $1"
  fi
  ui_print "- Extracted $1"
}

# --- Remove conflicting keymint/tee modules ---
for remove_id in oh_my_keymint teesim; do
  if [ -d "/data/adb/modules/$remove_id" ]; then
    touch "/data/adb/modules/$remove_id/remove"
    ui_print "! Conflicting module $(grep_prop name "/data/adb/modules/$remove_id/module.prop") marked for removal"
  fi
done

# --- Core Module Files ---
ui_print "- Extracting core module files"
for file in customize.sh module.prop post-fs-data.sh service.sh action.sh apply_pif.sh sepolicy.rule daemon rkp_provisioner.dex LICENSE; do
  install_file "$file" "$MODPATH"
done

if unzip -l "$ZIPFILE" | grep -q "service.apk"; then
  install_file "service.apk" "$MODPATH"
elif unzip -l "$ZIPFILE" | grep -q "classes.dex"; then
  install_file "classes.dex" "$MODPATH"
else
  abort "! Neither service.apk nor classes.dex found"
fi

chmod 755 "$MODPATH/daemon" "$MODPATH/action.sh" "$MODPATH/apply_pif.sh" "$MODPATH/post-fs-data.sh" "$MODPATH/service.sh"
ui_print ""

# --- TrickyStoreOSS Native Libraries ---
ui_print "- Extracting TrickyStoreOSS ($ABI_DIR) libraries"
install_file "lib/$ABI_DIR/libTrickyStoreOSS.so" "$MODPATH"
install_file "lib/$ABI_DIR/libinject.so" "$MODPATH"
mv "$MODPATH/libinject.so" "$MODPATH/inject"
chmod 755 "$MODPATH/inject"
ui_print ""

# --- Qualcomm RKP TA Binary (arm64) ---
if [ "$ARCH" = "arm64" ]; then
  ui_print "- Extracting Qualcomm KeyMint RKP helper (bin/rkp_ta)"
  mkdir -p "$MODPATH/bin"
  install_file "bin/rkp_ta" "$MODPATH/bin"
  chmod 755 "$MODPATH/bin/rkp_ta"
else
  ui_print "! Warning: bin/rkp_ta is arm64-only; RKP auto-provisioning disabled on $ARCH"
fi

# --- KSU WebUI ---
ui_print "- Extracting WebUI"
mkdir -p "$MODPATH/webroot"
install_file "webroot/index.html" "$MODPATH/webroot"
ui_print ""

# --- Configuration Directory ---
if [ ! -d "$CONFIG_DIR" ]; then
  ui_print "- Creating $CONFIG_DIR"
  mkdir -p "$CONFIG_DIR"
fi

if [ ! -f "$CONFIG_DIR/keybox.xml" ]; then
  ui_print "- Installing AOSP fallback keybox (will auto-upgrade to Google RKP after boot)"
  install_file "keybox.xml" "$CONFIG_DIR"
else
  ui_print "- Preserving existing $CONFIG_DIR/keybox.xml"
fi

if [ ! -f "$CONFIG_DIR/target.txt" ]; then
  ui_print "- Installing default target.txt (generate mode for GMS/Play Store)"
  install_file "target.txt" "$CONFIG_DIR"
else
  ui_print "- Preserving existing $CONFIG_DIR/target.txt"
fi

ui_print ""
ui_print "- Installation complete!"
ui_print "- Reboot to start TrickyStoreOSS + auto RKP provisioning."
ui_print "- You can also tap 'Action' or open 'WebUI' anytime for 1-click RKP renewal."
