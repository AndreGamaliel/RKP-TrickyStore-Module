#!/system/bin/sh
# Apply manually imported PIF (/data/adb/tricky_store/pif.json or pif.prop)
# No PlayIntegrityFork bundled, no auto-fetcher — strictly uses user's imported PIF.

CONFIG_DIR="/data/adb/tricky_store"
PIF_FILE=""
if [ -f "$CONFIG_DIR/pif.json" ]; then
  PIF_FILE="$CONFIG_DIR/pif.json"
elif [ -f "$CONFIG_DIR/pif.prop" ]; then
  PIF_FILE="$CONFIG_DIR/pif.prop"
fi

[ -n "$PIF_FILE" ] || exit 0

find_resetprop() {
  for p in \
    /data/adb/ksu/bin/resetprop \
    /data/adb/ap/bin/resetprop \
    /data/adb/magisk/resetprop \
    /sbin/resetprop \
    /system/bin/resetprop; do
    if [ -x "$p" ]; then
      echo "$p"
      return 0
    fi
  done
  command -v resetprop 2>/dev/null && return 0
  return 1
}

# Read a field from either JSON ("KEY": "VAL") or .prop (KEY=VAL)
pif_get() {
  key="$1"
  val=""
  # Try JSON format first
  val=$(grep -E "\"${key}\"[[:space:]]*:" "$PIF_FILE" 2>/dev/null | head -n 1 \
    | sed -E 's/^[^:]*:[[:space:]]*"?([^",}]*)"?.*$/\1/' | tr -d '\r')
  if [ -z "$val" ]; then
    # Try KEY=VAL (.prop) format
    val=$(grep -E "^[[:space:]]*${key}[[:space:]]*=" "$PIF_FILE" 2>/dev/null | head -n 1 \
      | sed -E 's/^[^=]*=[[:space:]]*"?([^"]*)"?[[:space:]]*$/\1/' | tr -d '\r')
  fi
  printf '%s' "$val"
}

FINGERPRINT="$(pif_get FINGERPRINT)"
MANUFACTURER="$(pif_get MANUFACTURER)"
MODEL="$(pif_get MODEL)"
BRAND="$(pif_get BRAND)"
PRODUCT="$(pif_get PRODUCT)"
DEVICE="$(pif_get DEVICE)"
BUILD_ID="$(pif_get ID)"
SECURITY_PATCH="$(pif_get SECURITY_PATCH)"
FIRST_API="$(pif_get DEVICE_INITIAL_SDK_INT)"
[ -z "$FIRST_API" ] && FIRST_API="$(pif_get FIRST_API_LEVEL)"
RELEASE="$(pif_get RELEASE)"
INCREMENTAL="$(pif_get INCREMENTAL)"
TAGS="$(pif_get TAGS)"
TYPE="$(pif_get TYPE)"

# If FINGERPRINT is set, derive missing BRAND/PRODUCT/DEVICE/RELEASE/ID/INCREMENTAL/TYPE/TAGS
if [ -n "$FINGERPRINT" ]; then
  fp_brand=$(printf '%s' "$FINGERPRINT" | cut -d/ -f1)
  fp_product=$(printf '%s' "$FINGERPRINT" | cut -d/ -f2)
  fp_dev_rel=$(printf '%s' "$FINGERPRINT" | cut -d/ -f3)
  fp_device=$(printf '%s' "$fp_dev_rel" | cut -d: -f1)
  fp_release=$(printf '%s' "$fp_dev_rel" | cut -d: -f2)
  fp_id=$(printf '%s' "$FINGERPRINT" | cut -d/ -f4)
  fp_inc_type=$(printf '%s' "$FINGERPRINT" | cut -d/ -f5)
  fp_inc=$(printf '%s' "$fp_inc_type" | cut -d: -f1)
  fp_type=$(printf '%s' "$fp_inc_type" | cut -d: -f2)
  fp_tags=$(printf '%s' "$FINGERPRINT" | cut -d/ -f6)

  [ -z "$BRAND" ] && BRAND="$fp_brand"
  [ -z "$PRODUCT" ] && PRODUCT="$fp_product"
  [ -z "$DEVICE" ] && DEVICE="$fp_device"
  [ -z "$RELEASE" ] && RELEASE="$fp_release"
  [ -z "$BUILD_ID" ] && BUILD_ID="$fp_id"
  [ -z "$INCREMENTAL" ] && INCREMENTAL="$fp_inc"
  [ -z "$TYPE" ] && TYPE="$fp_type"
  [ -z "$TAGS" ] && TAGS="$fp_tags"
fi

# Sync to standalone PIF module path if user already has one installed
if [ -d /data/adb/modules/playintegrityfix ] && [ "$PIF_FILE" = "$CONFIG_DIR/pif.json" ]; then
  cp -f "$PIF_FILE" /data/adb/modules/playintegrityfix/custom.pif.json 2>/dev/null || true
fi

# Apply via resetprop unless disabled by .no_pif_resetprop
if [ ! -f "$CONFIG_DIR/.no_pif_resetprop" ]; then
  RESETPROP="$(find_resetprop)" || exit 0

  set_p() {
    [ -n "$2" ] || return 0
    "$RESETPROP" -n "$1" "$2" 2>/dev/null || "$RESETPROP" "$1" "$2" 2>/dev/null
  }

  set_p ro.build.fingerprint "$FINGERPRINT"
  set_p ro.system.build.fingerprint "$FINGERPRINT"
  set_p ro.vendor.build.fingerprint "$FINGERPRINT"
  set_p ro.odm.build.fingerprint "$FINGERPRINT"
  set_p ro.product.build.fingerprint "$FINGERPRINT"
  set_p ro.system_ext.build.fingerprint "$FINGERPRINT"
  set_p ro.bootimage.build.fingerprint "$FINGERPRINT"

  set_p ro.product.brand "$BRAND"
  set_p ro.product.system.brand "$BRAND"
  set_p ro.product.product.brand "$BRAND"

  set_p ro.product.manufacturer "$MANUFACTURER"
  set_p ro.product.system.manufacturer "$MANUFACTURER"
  set_p ro.product.product.manufacturer "$MANUFACTURER"

  set_p ro.product.model "$MODEL"
  set_p ro.product.system.model "$MODEL"
  set_p ro.product.product.model "$MODEL"

  set_p ro.product.name "$PRODUCT"
  set_p ro.product.system.name "$PRODUCT"
  set_p ro.product.product.name "$PRODUCT"

  set_p ro.product.device "$DEVICE"
  set_p ro.product.system.device "$DEVICE"
  set_p ro.product.product.device "$DEVICE"

  set_p ro.build.id "$BUILD_ID"
  set_p ro.build.version.security_patch "$SECURITY_PATCH"
  set_p ro.product.first_api_level "$FIRST_API"
  set_p ro.build.version.release "$RELEASE"
  set_p ro.build.version.incremental "$INCREMENTAL"
  set_p ro.build.type "${TYPE:-user}"
  set_p ro.build.tags "${TAGS:-release-keys}"
fi

# If no security_patch.txt exists yet and PIF has SECURITY_PATCH, initialize it
if [ -n "$SECURITY_PATCH" ] && [ ! -f "$CONFIG_DIR/security_patch.txt" ]; then
  printf 'all=%s\n' "$SECURITY_PATCH" > "$CONFIG_DIR/security_patch.txt"
fi
