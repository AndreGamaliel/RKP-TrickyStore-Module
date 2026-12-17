# RKP TrickyStore All-in-One

All-in-one **KernelSU-Next / KernelSU / APatch / Magisk** module that combines:

1. **Qualcomm KeyMint TA CSR v2 RKP Provisioner** (`rkp_ta` + `rkp_provisioner.dex`) — automatically requests a real Google Remote Key Provisioning (RKP) hardware-backed attestation certificate chain from `remoteprovisioning.googleapis.com` and writes `/data/adb/tricky_store/keybox.xml`.
2. **[TrickyStoreOSS v3.1.0](https://github.com/beakthoven/TrickyStoreOSS)** — open-source `keystore2` attestation interceptor that hot-reloads `keybox.xml` and signs hardware attestation chains for apps in `target.txt`.
3. **Built-in Boot-State Property Spoofing** (`post-fs-data.sh`) — spoofs `ro.boot.verifiedbootstate=green`, `ro.boot.flash.locked=1`, `ro.boot.vbmeta.device_state=locked`, and related verified-boot props without requiring a separate prop-spoof module.
4. **1-Click Action Button & KernelSU WebUI** — tap **Action** in your root manager or open the module **WebUI** to check certificate expiry, **Generate / Import / Backup / Delete** `keybox.xml`, pick **User & System apps** visually for `target.txt`, set **Today / Dynamic Today** `security_patch.txt`, restart GMS/Play Store, or toggle options.

## Requirements

- **arm64 Qualcomm device** with a KeyMint TA supporting `libkeymasterdeviceutils.so` CSR v2 (`0x3122`) (tested on **POCO F7 / `onyx` SM8735**).
- **Android 10+ (API 29+)**, recommended Android 13–17.
- **KernelSU-Next** (recommended), KernelSU (`>= 10670`), APatch, or Magisk.
- Remove any separate TrickyStore / TrickyStoreOSS module before flashing (this module uses `id=tricky_store` so it cleanly replaces it and preserves your existing `/data/adb/tricky_store/` directory).

## Usage

1. Flash `RKP-TrickyStore-AllInOne-v1.0.0.zip` in KernelSU-Next / Magisk Manager and **reboot**.
2. On boot, the module automatically:
   - Starts `TrickyStoreOSS`
   - Spoofs locked/green boot-state properties
   - Requests a Google RKP keybox if missing or expiring within 48 hours, and re-checks every 6 hours
3. Want to generate/renew manually anytime?
   - Tap the **Action** button on the module card in KernelSU-Next / Magisk Manager, **or**
   - Open the module's **WebUI** and tap **Generate Google RKP Keybox**.

### Optional Flags (`/data/adb/tricky_store/`)

| File | Effect |
|---|---|
| `.no_prop_spoof` | Disables built-in boot-state `resetprop` spoofing (if you use another module for props). |
| `.manual_keybox` | Pauses automatic 6-hour RKP renewal so a custom `keybox.xml` is never overwritten. |
| `target.txt` | Apps to intercept (`!` = generate cert mode, default for GMS / Play Store / GSF). |
| `security_patch.txt` | Optional TrickyStoreOSS security patch override (e.g. `all=prop`). |
| `rkp.log` | Activity log for boot auto-provisioning and manual Action/WebUI runs. |

## Important Notes

- Some OEMs / newer firmware updates patch the KeyMint TA so CSR v2 requests from userspace return status `-100` (`ta_rejected`). If that happens, the module automatically pauses background retries until the next reboot, and you can still use TrickyStoreOSS with any manual `keybox.xml`.
- For **Device/Strong Play Integrity** on custom ROMs or modified fingerprints, you may still want Play Integrity Fix / `pif.json` if your ROM's fingerprint itself is banned by Google.

## Credits & Licenses

- **The Yasvara Project** — [`rkp-ta`](https://github.com/Yasvara/android_vendor_yasvara/tree/yasvara-17.0/integrity/crates/rkp-ta) (GPL-3.0-or-later) and [`RkpProvisioner.kt`](https://github.com/Yasvara/android_packages_apps_Laras/blob/main/src/org/yasvara/laras/data/integrity/RkpProvisioner.kt) (Apache-2.0)
- **Duck-ToolBox** — RKP V2 CSR protocol reference (MIT)
- **beakthoven** — [TrickyStoreOSS](https://github.com/beakthoven/TrickyStoreOSS)

This repository is licensed under **GPL-3.0-or-later** — see [LICENSE](LICENSE).
