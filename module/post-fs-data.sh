#!/system/bin/sh
# Boot-state property spoofing + manually imported PIF (runs before Zygote)

MODDIR="${0%/*}"
CONFIG_DIR="/data/adb/tricky_store"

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
  if command -v resetprop >/dev/null 2>&1; then
    command -v resetprop
    return 0
  fi
  return 1
}

if [ ! -f "$CONFIG_DIR/.no_prop_spoof" ]; then
  RESETPROP="$(find_resetprop)" || RESETPROP=""
  if [ -n "$RESETPROP" ]; then
    spoof_prop() {
      key="$1"
      val="$2"
      cur="$(getprop "$key" 2>/dev/null)"
      [ "$cur" = "$val" ] && return 0
      "$RESETPROP" -n "$key" "$val" 2>/dev/null || "$RESETPROP" "$key" "$val" 2>/dev/null
    }

    spoof_if_exists() {
      key="$1"
      val="$2"
      cur="$(getprop "$key" 2>/dev/null)"
      [ -z "$cur" ] && return 0
      [ "$cur" = "$val" ] && return 0
      "$RESETPROP" -n "$key" "$val" 2>/dev/null || "$RESETPROP" "$key" "$val" 2>/dev/null
    }

    # Core Verified Boot / Lock State properties
    spoof_prop ro.boot.verifiedbootstate green
    spoof_prop ro.boot.flash.locked 1
    spoof_prop ro.boot.vbmeta.device_state locked
    spoof_prop ro.boot.veritymode enforcing

    # Vendor / OEM properties (only if present on device)
    spoof_if_exists vendor.boot.verifiedbootstate green
    spoof_if_exists vendor.boot.vbmeta.device_state locked
    spoof_if_exists ro.boot.warranty_bit 0
    spoof_if_exists ro.warranty_bit 0
    spoof_if_exists sys.oem_unlock_allowed 0
    spoof_if_exists ro.secureboot.lockstate locked
    spoof_if_exists ro.boot.vbmeta.avb_version 1.2
  fi
fi

# Apply manually imported PIF before Zygote starts (if present)
if [ -f "$MODDIR/apply_pif.sh" ]; then
  sh "$MODDIR/apply_pif.sh"
fi
