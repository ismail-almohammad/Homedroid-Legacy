# Ultra-Lite Dedicated Server Optimization Script for Motorola Moto C XT1754 (Android 7.0 / API 24, No Root)
#
# Prepares a dedicated Moto C (1 GB RAM) exclusively for Homedroid Legacy:
#   - Switches system WebView to lightweight WebViewGoogle before removing Chrome.
#   - Tier 1 (-UninstallBloat): completely removes Google services/apps, OEM/Motorola/Wingtech bloat,
#     unused AOSP user apps, and SIM-applet/factory bloat for user 0 (reclaiming /data/app updates + data).
#   - Tier 2 (always disabled cleanly for user 0): optional MediaTek IMS/VoWiFi/GBA, ContactsProvider,
#     Location/MTP — reversible via `pm enable --user 0` if ever needed.
#   - Completely uninstalls all 3rd-party apps except dev.homedroid (-UninstallThirdParty).
#   - Applies headless 24/7 Wi-Fi server settings (Doze exemption, Wi-Fi never sleeps, BT/GPS/backup/animations off).
#
# Usage:
#   .\tools\optimize-motoc.ps1 -AdbPath adb -Serial ZW3228HJW9 -UninstallThirdParty -UninstallBloat
#   .\tools\optimize-motoc.ps1 -AdbPath adb -Serial ZW3228HJW9 -Restore
param(
    [string]$AdbPath = "adb",
    [string]$Serial = "",
    [switch]$UninstallThirdParty,
    [switch]$UninstallBloat,
    [switch]$Restore
)
$ErrorActionPreference = 'Stop'

function Invoke-Adb {
    param([string[]]$AdbArgs)
    if ($Serial) {
        & $AdbPath -s $Serial @AdbArgs
    } else {
        & $AdbPath @AdbArgs
    }
}

# Core Android OS / MediaTek framework packages that MUST NEVER be removed or disabled:
#   android, com.android.systemui, com.android.settings, com.android.shell,
#   com.android.keychain, com.android.certinstaller, com.android.defcontainer,
#   com.android.externalstorage, com.android.documentsui, com.android.providers.settings,
#   com.android.providers.media, com.android.providers.downloads, com.android.providers.downloads.ui,
#   com.android.phone, com.android.providers.telephony, com.android.server.telecom,
#   com.android.carrierconfig, com.android.captiveportallogin, com.android.inputdevices,
#   com.android.pacprocessor, com.android.proxyhandler, com.android.statementservice,
#   com.android.vpndialogs, com.google.android.packageinstaller, com.google.android.ext.services,
#   com.google.android.ext.shared, com.google.android.webview, com.google.android.inputmethod.latin,
#   com.motorola.launcher3, com.mediatek, com.mediatek.fwk.plugin, com.mediatek.connectivity,
#   com.mediatek.thermalmanager, com.mediatek.batterywarning, com.mtk.telephony,
#   com.mediatek.ims, com.mediatek.wfo.impl, com.mediatek.gba (MTK persistent radio processes), dev.homedroid.

# Tier 1: Safe to completely remove for user 0 (all Google services/apps, OEM bloat, unused user apps).
$Tier1BloatPackages = @(
    # Google Play Services, Store, Search, Chrome & Google Apps
    'com.google.android.gms',
    'com.google.android.gsf',
    'com.google.android.gsf.login',
    'com.android.vending',
    'com.google.android.googlequicksearchbox',
    'com.google.android.youtube',
    'com.google.android.gm',
    'com.google.android.apps.photos',
    'com.google.android.apps.maps',
    'com.google.android.apps.docs',
    'com.google.android.music',
    'com.google.android.videos',
    'com.google.android.apps.tachyon',
    'com.google.android.apps.messaging',
    'com.google.android.apps.cloudprint',
    'com.google.android.calendar',
    'com.google.android.backuptransport',
    'com.google.android.configupdater',
    'com.google.android.feedback',
    'com.google.android.ims',
    'com.google.android.onetimeinitializer',
    'com.google.android.partnersetup',
    'com.google.android.printservice.recommendation',
    'com.google.android.setupwizard',
    'com.google.android.tts',
    'com.google.android.calculator',
    'com.google.android.deskclock',
    'com.google.android.launcher.layouts.gms',
    'com.google.android.syncadapters.calendar',
    'com.google.android.syncadapters.contacts',
    'com.android.chrome',

    # Motorola / Lenovo / Wingtech OEM Bloat & Telemetry
    'com.motorola.ccc.core',
    'com.motorola.ccc.ota',
    'com.motorola.genie',
    'com.motorola.motocare',
    'com.motorola.motocare.internal',
    'com.motorola.motocit',
    'com.motorola.setup',
    'com.motorola.timeweatherwidget',
    'com.lenovo.lsf.user',
    'com.lmi.motorola.rescuesecurity',
    'com.android.Wunzinnebooks',
    'com.android.WtSettingsWeb',
    'com.wt.secret_code_manager',
    'com.wingtech.stability',
    'com.wingtech.versionswitch',
    'com.stability.camerastability',
    'com.example',

    # Unused MediaTek / SIM-Applet / Factory Packages
    'com.mediatek.calendarimporter',
    'com.mediatek.omacp',
    'com.mediatek.atci.service',
    'com.mediatek.engineermode',
    'com.mediatek.engineermodecmas',
    'com.mediatek.factorymode',
    'com.mediatek.lbs.em2.ui',
    'com.mediatek.miravision.ui',
    'com.mediatek.providers.drm',
    'com.mediatek.schpwronoff',
    'com.mediatek.sensorhub.ui',
    'com.mediatek.simprocessor',
    'com.mediatek.ygps',
    'org.simalliance.openmobileapi.service',
    'org.simalliance.openmobileapi.eseterminal',
    'org.simalliance.openmobileapi.uicc1terminal',
    'org.simalliance.openmobileapi.uicc2terminal',

    # Unused AOSP Apps
    'com.android.camera3',
    'com.android.bluetooth',
    'com.android.bluetoothmidiservice',
    'com.android.fmradio',
    'com.android.musicfx',
    'com.android.printspooler',
    'com.android.dreams.basic',
    'com.android.egg',
    'com.android.facelock',
    'com.android.wallpaper.livepicker',
    'com.android.wallpapercropper',
    'com.android.wallpaperpicker',
    'com.android.bookmarkprovider',
    'com.android.providers.partnerbookmarks',
    'com.android.providers.calendar',
    'com.android.cellbroadcastreceiver',
    'com.android.calllogbackup',
    'com.android.sharedstoragebackup',
    'com.android.wallpaperbackup',
    'com.android.backupconfirm',
    'com.android.managedprovisioning',
    'com.android.contacts',
    'com.android.dialer',
    'com.android.mms.service',
    'com.android.stk',
    'com.android.emergency',
    'com.android.htmlviewer'
)

# Tier 2: Disabled (reversible) — optional providers/location/MTP that waste RAM on a Wi-Fi-only server.
# Note: com.mediatek.ims / wfo.impl / gba are android:persistent="true" on MT6737M and must stay enabled to avoid boot crash dialogs.
$Tier2DisablePackages = @(
    'com.android.providers.contacts',
    'com.android.providers.blockednumber',
    'com.android.providers.userdictionary',
    'com.android.providers.applications',
    'com.android.mtp'
)

if ($Restore) {
    Write-Host "=== Re-enabling disabled packages ==="
    $all = $Tier1BloatPackages + $Tier2DisablePackages
    $restoreCmd = ($all | ForEach-Object { "pm enable $_ >/dev/null 2>&1" }) -join "; "
    Invoke-Adb @("shell", $restoreCmd)
    Write-Host "Restore complete (note: packages removed with -UninstallBloat on Android 7 require factory reset to restore)."
    exit 0
}

Write-Host "=== 1. Switch system WebView to lightweight WebViewGoogle before removing Chrome ==="
Invoke-Adb @("shell", "pm enable --user 0 com.google.android.webview >/dev/null 2>&1 || true")

if ($UninstallThirdParty) {
    Write-Host "=== 2. Uninstall all 3rd-party apps except dev.homedroid ==="
    $thirdParty = Invoke-Adb @("shell", "pm list packages -3") | ForEach-Object {
        ($_ -replace '^package:', '').Trim()
    } | Where-Object { $_ -and $_ -ne 'dev.homedroid' }
    foreach ($pkg in $thirdParty) {
        Write-Host "  Uninstalling $pkg ..."
        Invoke-Adb @("uninstall", $pkg) | Out-Host
    }
}

$t1List = $Tier1BloatPackages -join " "
$t2List = $Tier2DisablePackages -join " "
$t1Action = if ($UninstallBloat) { "uninstall" } else { "disable" }

Write-Host "=== 3. Processing Tier 1 ($($Tier1BloatPackages.Count) pkgs, mode=$t1Action) & Tier 2 ($($Tier2DisablePackages.Count) pkgs, mode=disable) ==="
$sh = @"
#!/system/bin/sh
T1_MODE="$t1Action"
OK1=0
OK2=0
for p in $t1List; do
  am force-stop "`$p" </dev/null >/dev/null 2>&1
  pm clear "`$p" </dev/null >/dev/null 2>&1
  if [ "`$T1_MODE" = "uninstall" ]; then
    cmd package uninstall "`$p" </dev/null >/dev/null 2>&1
    if cmd package uninstall --user 0 "`$p" </dev/null >/dev/null 2>&1; then
      OK1=`$((OK1 + 1))
    else
      pm disable-user --user 0 "`$p" </dev/null >/dev/null 2>&1 && OK1=`$((OK1 + 1))
    fi
  else
    pm disable-user --user 0 "`$p" </dev/null >/dev/null 2>&1 && OK1=`$((OK1 + 1))
  fi
done
for p in $t2List; do
  am force-stop "`$p" </dev/null >/dev/null 2>&1
  pm clear "`$p" </dev/null >/dev/null 2>&1
  pm disable-user --user 0 "`$p" </dev/null >/dev/null 2>&1 && OK2=`$((OK2 + 1))
done
echo "Tier1 processed: `$OK1, Tier2 disabled: `$OK2"
"@
$tmpDir = if ($env:TEMP -and (Test-Path $env:TEMP)) { $env:TEMP } else { [System.IO.Path]::GetTempPath() }
$tmpOpt = Join-Path $tmpDir "motoc-opt.sh"
$tmpSet = Join-Path $tmpDir "motoc-set.sh"
[System.IO.File]::WriteAllText($tmpOpt, $sh.Replace("`r`n", "`n"), (New-Object System.Text.UTF8Encoding($false)))

Write-Host "=== 4. Apply dedicated Wi-Fi server system settings & Doze exemption ==="
$settingsSh = @"
#!/system/bin/sh
svc bluetooth disable 2>/dev/null || true
svc data disable 2>/dev/null || true
bmgr enable false 2>/dev/null || true
locksettings set-disabled true 2>/dev/null || true
settings delete secure enabled_accessibility_services >/dev/null 2>&1 || true
settings put secure accessibility_enabled 0
settings put secure location_mode 0
settings put global wifi_sleep_policy 2
settings put global wifi_suspend_optimizations_enabled 0
settings put global wifi_scan_always_enabled 0
settings put global ble_scan_always_enabled 0
settings put global wifi_networks_available_notification_on 0
settings put global assisted_gps_enabled 0
settings put global volte_vt_enabled 0
settings put global wfc_ims_enabled 0
settings put global window_animation_scale 0
settings put global transition_animation_scale 0
settings put global animator_duration_scale 0
settings put global verifier_verify_adb_installs 0
settings put global package_verifier_enable 0
settings put global ota_disable_automatic_update 1
settings put system screen_off_timeout 30000
settings put system haptic_feedback_enabled 0
settings put system sound_effects_enabled 0
settings put system lockscreen_sounds_enabled 0
dumpsys deviceidle whitelist +dev.homedroid >/dev/null 2>&1 || true
cmd appops set dev.homedroid RUN_IN_BACKGROUND allow 2>/dev/null || true
for p in com.google.android.webview com.google.android.inputmethod.latin com.android.providers.media com.android.providers.downloads; do
  cmd appops set "`$p" RUN_IN_BACKGROUND ignore 2>/dev/null || true
done
am kill-all
echo "Settings applied."
"@
[System.IO.File]::WriteAllText($tmpSet, $settingsSh.Replace("`r`n", "`n"), (New-Object System.Text.UTF8Encoding($false)))
try {
    Invoke-Adb @("push", $tmpOpt, "/data/local/tmp/motoc-opt.sh") | Out-Null
    Invoke-Adb @("push", $tmpSet, "/data/local/tmp/motoc-set.sh") | Out-Null
    Invoke-Adb @("shell", "sh /data/local/tmp/motoc-opt.sh </dev/null; sh /data/local/tmp/motoc-set.sh </dev/null; rm -f /data/local/tmp/motoc-opt.sh /data/local/tmp/motoc-set.sh")
} finally {
    Remove-Item -Force -ErrorAction SilentlyContinue $tmpOpt, $tmpSet
}

Write-Host "=== 5. Post-optimization summary ==="
Invoke-Adb @("shell", "echo 'Enabled packages:'; pm list packages -e | wc -l; echo 'Disabled packages:'; pm list packages -d | wc -l; echo '3rd-party packages:'; pm list packages -3; echo 'Storage (/data):'; df -h /data 2>/dev/null || df /data; echo 'Memory:'; head -n 6 /proc/meminfo")
