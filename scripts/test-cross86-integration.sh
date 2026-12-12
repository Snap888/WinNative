#!/usr/bin/env bash
set -euo pipefail

launcher="app/src/main/runtime/display/environment/components/GuestProgramLauncherComponent.java"
process="app/src/main/runtime/system/ProcessHelper.java"
hud="app/src/main/runtime/display/ui/MangoHudView.java"

# x86-64 Linux frontend must never be selected for an ARM64EC prefix.
grep -Fq 'if (wineInfo != null && wineInfo.isArm64EC()) return false;' "$launcher"
grep -Fq 'basename.equals("wineboot")' "$launcher"
grep -Fq 'basename.equals("wineserver")' "$launcher"
grep -Fq 'Cross86 could not resolve a native x86-64 Wine executable' "$launcher"
grep -Fq 'CROSS86_REGISTRY_KEY = "Software\\Microsoft\\Wow64\\amd64"' "$launcher"
grep -Fq 'CROSS86_WOW64_DLL_NAME = "cross86-wow64.dll"' "$launcher"
grep -Fq 'CROSS86_WOW64_REGISTRY_KEY = "Software\\Microsoft\\Wow64\\x86"' "$launcher"
grep -Fq 'configureCross86Wow64Backend(system32dir, cross86Wow64Requested)' "$launcher"
grep -Fq 'cross86Wow64PreflightFailed' "$launcher"
grep -Fq 'cross86Wow64Enabled' "$launcher"
grep -Fq 'Cross86 WoW64: temporarily selected previous x86 emulator for prefix update' "$launcher"
grep -Fq 'Cross86 WoW64: restored x86 module after prefix update' "$launcher"
grep -Fq 'restoreCross86Wow64Registry(registryFile)' "$launcher"
grep -Fq 'hasPeExport(ntdll, symbol)' "$launcher"
# PE/COFF integers must be decoded little-endian (RandomAccessFile defaults to big-endian).
grep -Fq 'readPeU16(file, 0)' "$launcher"
grep -Fq 'return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);' "$launcher"
grep -Fq 'restoreCross86Registry(registryFile)' "$launcher"
grep -Fq 'cross86Arm64ecActive' "$launcher"
grep -Fq 'boolean cross86Requested = arm64ecWine && storedCross86Requested;' "$launcher"
grep -Fq 'installCross86CacheService(system32dir)' "$launcher"
grep -Fq 'CROSS86_CACHE_SERVICE_NAME = "cross86-cache-service.exe"' "$launcher"
grep -Fq 'CROSS86_CACHE_SERVICE_NAME + ".sha256"' "$launcher"
grep -Fq 'Cross86 ARM64EC: temporarily selected previous Wine emulator for prefix update' "$launcher"
grep -Fq 'Cross86 ARM64EC: restored Cross86 module after prefix update' "$launcher"
grep -Fq 'Cross86 ARM64EC registry restoration failed during prefix update; refusing to launch' "$launcher"
grep -Fq 'CROSS86_SHARED_CODE_CACHE", "0"' "$launcher"
! grep -Fq 'CROSS86_SHARED_CODE_CACHE", "1"' "$launcher"
grep -Fq 'replaceCross86Asset(staged, dll)' "$launcher"
grep -Fq 'replaceCross86Asset(staged, service)' "$launcher"
grep -Fq 'replaceCross86Asset(staged, loader)' "$launcher"

# The game shortcut exposes independent 64-bit and 32-bit Cross86 switches.
grep -Fq 'cross86Wow64Enabled' app/src/main/feature/library/GameSettings.kt
grep -Fq 'container_cross86_enable_x86' app/src/main/feature/library/GameSettings.kt
grep -Fq 'cross86-wow64.dll' app/src/main/feature/shortcuts/ShortcutSettingsComposeDialog.kt

# Launch-time diagnostics must report backend, both ELF identities, PID and failures.
grep -Fq 'CROSS86_LAUNCH backend=' "$process"
grep -Fq 'CROSS86_STARTED backend=' "$process"
grep -Fq 'CROSS86_LOAD_ERROR backend=' "$process"
grep -Fq 'describeElfMachine' "$process"
grep -Fq 'setCross86RuntimeDiagnostics' "$hud"
grep -Fq 'setCross86Diagnostics(cross86Requested, cross86Prepared, cross86Wow64Requested, cross86Wow64Prepared)' "$launcher"
grep -Fq 'cross86Wow64Requested' app/src/main/runtime/display/ui/MangoHudView.java
grep -Fq 'Cross86: x64 ' app/src/main/runtime/display/ui/MangoHudView.java

python3 - <<'PY'
import glob
import os
import xml.etree.ElementTree as ET

required = {
    "container_config_emulator_wine_hint",
    "container_cross86_title",
    "container_cross86_enable",
    "container_cross86_unavailable",
    "container_cross86_enable_x86",
}
base_path = "app/src/main/res/values/strings.xml"
base = {e.attrib.get("name"): (e.text or "") for e in ET.parse(base_path).getroot()}
english_hint = base["container_config_emulator_wine_hint"]
localized = 0
bad_unicode_escapes = []
for path in sorted(glob.glob("app/src/main/res/values*/strings.xml")):
    locale = os.path.basename(os.path.dirname(path))
    if locale == "values":
        continue
    raw = open(path, encoding="utf-8").read()
    # Validate Android's \uXXXX escape syntax in every localized resource file.
    for match in __import__("re").finditer(r"\\u", raw):
        digits = raw[match.end():match.end() + 4]
        if len(digits) != 4 or any(ch not in "0123456789abcdefABCDEF" for ch in digits):
            raise SystemExit(f"{locale}: malformed Android Unicode escape near offset {match.start()}")
    if "\\u2192" in raw:
        bad_unicode_escapes.append(locale)
    values = {e.attrib.get("name"): (e.text or "") for e in ET.parse(path).getroot()}
    if locale == "values-tr" and "→" not in values.get("retro_gpu_driver_hint", ""):
        raise SystemExit("values-tr: expected literal Unicode arrow in retro_gpu_driver_hint")
    missing = required - values.keys()
    if missing:
        raise SystemExit(f"{locale}: missing Cross86 strings: {sorted(missing)}")
    if values["container_config_emulator_wine_hint"] == english_hint:
        raise SystemExit(f"{locale}: Cross86 Wine hint is still English")
    localized += 1
if bad_unicode_escapes:
    raise SystemExit(f"Replace escaped arrow \\u2192 with literal Unicode in: {bad_unicode_escapes}")
if localized < 20:
    raise SystemExit(f"Expected all locale packages; only checked {localized}")
print(f"Cross86 architecture and localization checks passed ({localized} locale packages)")
PY
