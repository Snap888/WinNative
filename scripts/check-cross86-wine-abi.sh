#!/usr/bin/env bash
set -euo pipefail

CROSS86_DIR="${1:?usage: check-cross86-wine-abi.sh CROSS86_DIR PROTON_WINE_DIR}"
PROTON_WINE_DIR="${2:?usage: check-cross86-wine-abi.sh CROSS86_DIR PROTON_WINE_DIR}"

cross86_def="$CROSS86_DIR/frontends/frontend-arm64ec/ntdll-cross86.def"
wine_spec="$PROTON_WINE_DIR/dlls/ntdll/ntdll.spec"
wine_signal="$PROTON_WINE_DIR/dlls/ntdll/signal_arm64ec.c"

for file in "$cross86_def" "$wine_spec" "$wine_signal"; do
  test -s "$file" || { echo "Missing ABI source file: $file" >&2; exit 1; }
done

# Every ntdll import declared by cross86's ARM64EC frontend must exist in the
# candidate Wine ARM64EC ntdll export specification.
while IFS= read -r symbol; do
  [[ -z "$symbol" || "$symbol" == EXPORTS || "$symbol" == LIBRARY* ]] && continue
  grep -Eq "^[[:space:]]*@[^#]*[[:space:]]${symbol}([[:space:]]|\(|$)" "$wine_spec" || {
    echo "Wine ntdll.spec is missing cross86 import: $symbol" >&2
    exit 1
  }
done < <(sed -n '/^EXPORTS$/,$p' "$cross86_def" | tail -n +2 | awk '{print $1}')

# Cross-process work and the ARM64EC dispatcher are mandatory ABI pieces,
# not optional helper exports.
for symbol in \
  ProcessPendingCrossProcessEmulatorWork \
  KiUserEmulationDispatcher \
  __wine_unix_call_dispatcher_arm64ec; do
  grep -Fq "$symbol" "$wine_spec" || {
    echo "Wine ntdll.spec lacks required ARM64EC symbol: $symbol" >&2
    exit 1
  }
done

# Verify the candidate ntdll implementation has the corresponding runtime
# mechanisms, not just symbol declarations.
for marker in \
  'ChpeV2CpuAreaInfo' \
  'create_cross_process_work_list' \
  'arm64ec_process_init' \
  'arm64ec_thread_init' \
  'ProcessPendingCrossProcessEmulatorWork' \
  'KiUserEmulationDispatcher' \
  'Software\\Microsoft\\Wow64\\amd64' \
  'libarm64ecfex.dll' \
  'arm64ec_process_init( wm->ldr.DllBase )'; do
  grep -Fq "$marker" "$wine_signal" || {
    echo "Wine ARM64EC implementation is missing: $marker" >&2
    exit 1
  }
done


# Wine chooses the ARM64EC emulator module through this registry value. Ensure
# the source has an explicit module override path and then hands the resolved
# module to arm64ec_process_init(); the integration must set this value to the
# cross86 module basename in the prefix registry.
wine_loader="$PROTON_WINE_DIR/dlls/ntdll/loader.c"
for marker in \
  'Software\\Microsoft\\Wow64\\amd64' \
  'libarm64ecfex.dll' \
  'arm64ec_process_init( wm->ldr.DllBase )'; do
  grep -Fq "$marker" "$wine_loader" || {
    echo "Wine ARM64EC module selection path is missing: $marker" >&2
    exit 1
  }
done

# Wine resolves these callbacks from the selected ARM64EC module. The cross86
# frontend must export each one with the exact ABI spelling expected by ntdll.
cross86_exports="$CROSS86_DIR/frontends/frontend-arm64ec/exports-arm64ec.S"
for symbol in \
  BTCpu64FlushInstructionCache \
  BTCpu64IsProcessorFeaturePresent \
  BTCpu64NotifyMemoryDirty \
  BTCpu64NotifyReadFile \
  BeginSimulation \
  FlushInstructionCacheHeavy \
  NotifyMapViewOfSection \
  NotifyMemoryAlloc \
  NotifyMemoryFree \
  NotifyMemoryProtect \
  NotifyUnmapViewOfSection \
  ProcessInit \
  ProcessTerm \
  ResetToConsistentState \
  ThreadInit \
  ThreadTerm \
  UpdateProcessorInformation; do
  grep -Fq -- "-export:$symbol" "$cross86_exports" || {
    echo "cross86 ARM64EC frontend does not export Wine callback: $symbol" >&2
    exit 1
  }
  grep -Fq "GET_PTR( $symbol )" "$wine_signal" || {
    echo "Wine ARM64EC ntdll does not resolve callback: $symbol" >&2
    exit 1
  }
done

echo "PASS: cross86 ARM64EC import and candidate Wine ntdll source ABI markers match."
echo "NOTE: static source gate only; it does not prove binary/package provenance or runtime compatibility."
