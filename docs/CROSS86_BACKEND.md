# cross86 backend investigation and integration plan

## Status

This branch contains an opt-in experimental integration. Box64 and FEXCore remain the defaults. Standard x86-64 Proton can select the standalone Cross86 Linux loader through emulator64; ARM64EC Proton uses a separate Cross86 Wine-builtin DLL toggle. Neither path is yet verified on a physical Android device.

Pinned source: [Snap888/cross86](https://github.com/Snap888/cross86), commit `28bf326eadd09805d5e8c3311b0ea1bea2797208` (upstream project: [asLody/cross86](https://github.com/asLody/cross86)).

## What the repository actually provides

cross86 is a Rust x86/x86-64 to AArch64 dynamic binary translator. Its current workspace has three materially different frontends:

- `frontend-linux`: a no_std, statically linked AArch64 Linux ELF loader for Linux x86-64 programs.
- `frontend-arm64ec`: a Windows ARM64EC translation frontend built as a Windows static library and packaged as `cross86-arm64ec.dll`.
- `frontend-wow64`: a Windows AArch64 WoW64 translation frontend packaged as `cross86-wow64.dll`.

The Windows package script creates a `.tzst` containing the two DLLs and optionally `cross86-cache-service.exe`. These are not Android shared libraries.

## Important Android blockers

The Linux frontend currently contains an explicit compile-time guard requiring `target_arch = "aarch64"` **and** `target_os = "linux"`. Its package is a standalone ELF loader, not a JNI-loadable `.so`. The crate uses Linux-specific raw syscalls, process/thread setup, signal handling, memory mapping, seccomp and ELF loading. Building it for `aarch64-linux-android` is therefore not currently supported by the source as-is.

The ARM64EC/WoW64 DLLs target Windows ABIs. Producing them successfully does not prove that the Wine build shipped by WinNative knows how to load and call these frontends. We must establish the exact Wine/ntdll hand-off, exception/context ABI, memory manager contract, and cache-service lifecycle before enabling them in a user container.

Accordingly, this spike does **not**:
- replace Box64 or FEXCore;
- claim direct Windows EXE support from the Linux loader;
- copy Windows DLLs into an Android `jniLibs` directory;
- expose a selector that silently falls back to Box64 when Cross86 is selected.

## WinNative integration points

The current code already has:
- per-container `emulator` and `emulator64` fields in `Container`;
- Box64 and FEXCore preset/version managers;
- container settings UI in `ContainerSettingsComposeDialog`;
- Wine/container launch infrastructure and the existing Android ARM64 native build.

The launcher now routes x86-64 Proton through the Cross86 Linux ELF loader when selected, supplies an explicit CROSS86_ROOTFS, filters LD_LIBRARY_PATH and LD_PRELOAD to x86-64 guest libraries, and refuses a silent Box64 fallback if the loader is missing. ARM64EC is separate: the app stages the Cross86 builtin DLL, verifies required exports in the installed prefix ntdll.dll, and only then writes the Wine registry override. The standard defaults remain Box64/FEXCore.

## Staged implementation

1. **Reproducible upstream build (this branch):** pin cross86 to the immutable commit above; build the AArch64 Linux frontend on an ARM64 Linux runner; build and archive the ARM64EC/WoW64 Wine package; retain test artifacts.
2. **Android runtime validation:** run the Linux AArch64 static loader on Android 15 and test syscall, clone/thread, signal, futex, mmap/mprotect, JIT and procfs behavior. The current artifact is a Linux AArch64 ELF, not an Android-targeted JNI library.
3. **Wine ABI proof:** identify the matching Wine/ntdll integration expected by the Windows frontends and prove loading, guest-thread setup, exceptions, context switching, memory events and shutdown in an isolated test prefix.
4. **Runtime packaging:** install checksummed assets, expose actual launch routing in HUD/logs, and preserve Box64/FEXCore rollback paths.
5. **Container integration:** keep the experimental selector opt-in; reject incompatible ARM64EC ntdll builds and do not silently route a selected Cross86 launch back to Box64.
6. **Device testing:** validate x86-64 Proton and ARM64EC Proton separately on Snapdragon 8 Gen 2 / Adreno 740. Confirm guest ELF startup, Wine boot, thread/signal behavior, input/audio shims and clean shutdown.

## Build locally

The upstream project documents these commands:

```sh
cargo test -p runtime --lib
cargo check -p frontend-linux --lib --tests
cargo build --release -p frontend-linux
```

For Windows/Wine frontend packaging, use the upstream LLVM-MinGW ARM64X toolchain and:

```sh
LLVM_MINGW_ROOT=/path/to/llvm-mingw PROFILE=release bash scripts/package-winemu-tzst.sh
```

The CI workflow added on this branch performs these reproducible build checks and uploads the outputs. A successful CI build is a build-artifact milestone, not yet proof of Android/Wine runtime compatibility.


## Current launcher implementation (2026-12-11)

### Standard x86-64 Proton

- The 64-bit emulator selector can choose Cross86 Linux; 32-bit remains Box64.
- The launcher now resolves an actual x86-64 ELF Wine loader (preferring bin/wine64 and checking ELF class/machine) instead of passing the bin/wine shell wrapper to Cross86. wineboot is invoked as the x86-64 Wine loader plus the x86-64 wineboot.exe PE; wineserver is resolved to its x86-64 ELF.
- CROSS86_ROOTFS is set explicitly to the imagefs root. LD_LIBRARY_PATH is rebuilt from directories containing x86-64 ELF libraries, and LD_PRELOAD entries are retained only when they are x86-64 ELF files. This prevents Android/AArch64 shims and /system/lib64 from being presented as guest x86-64 libraries. AArch64 preload modules are moved to BOX64_LD_PRELOAD and BOX64_LD_LIBRARY_PATH is retained so the independent 32-bit Box64/WoW64 path can still use its host shims.
- A selected Cross86 launch fails closed if the loader or native Wine ELF cannot be found; it no longer silently falls back to Box64. The HUD reports the selected launch route, not proof of successful translation.
- Cross86 stdout/stderr is captured in imagefs/tmp/cross86-loader.log when the normal debug drawer is not attached.

Known limitation: the current fake-input, netshim, sysvshm, OEM Vulkan and DirectAudio preload libraries are Android/AArch64 binaries. They are excluded from the x86-64 guest LD_PRELOAD and forwarded through BOX64_LD_PRELOAD for Box64 child processes. Equivalent x86-64 guest shims or a dedicated Cross86 host-hook interface are still required to restore those integrations inside the Cross86-translated Wine process. The 32-bit Box64/WoW64 path retains its native preload hooks.

### ARM64EC Proton

- ARM64EC remains a separate path: Wine is launched natively and Cross86 is selected through the Wine builtin-module registry setting, not through the Linux ELF loader.
- Before changing the registry, the app inspects the actual prefix system32/ntdll.dll PE export table and requires ProcessPendingCrossProcessEmulatorWork, KiUserEmulationDispatcher and __wine_unix_call_dispatcher_arm64ec. A candidate-source check alone is not treated as runtime compatibility.
- The ARM64EC package may install `cross86-cache-service.exe` beside `cross86-arm64ec.dll` and validates its SHA-256, but WinNative now explicitly sets `CROSS86_SHARED_CODE_CACHE=0`. A valid checksum proves only that the payload was packaged correctly; it does not prove that the service starts and completes its handshake on Android. Keep the shared cache disabled until on-device Proton ARM64EC lifecycle tests pass.
- Before eager `wineboot` prefix migration, WinNative temporarily restores the previously selected ARM64EC emulator (normally FEXCore), runs the migration using that known-working backend, then restores the Cross86 registry override. If the previous backend cannot be restored, launch is aborted rather than starting Wine with an unknown module selection. This prevents a newly selected Cross86 frontend from deadlocking the prefix-maintenance stage before the game session is created.
- The service is verified as a native AArch64 PE32+ image in CI; it is not an ARM64EC guest DLL and must not be installed in the x86-64 Linux loader path.
- Failed preflight restores the prior registry value and persists the rollback journal. FEXCore remains the default; the 32-bit WoW64 path is unchanged.

### Validation boundary

CI builds the Android APK and the upstream frontend artifacts. It does not execute Proton on an Android device. Still required on-device: x86-64 wine64 startup, wineboot/prefix update, wineserver lifecycle, guest thread/signal/JIT tests, then the ARM64EC builtin initialization and exception/context tests. Do not interpret LOADER READY or BACKEND SELECTED as proof that the guest process reached main().


### Proton 11.0-2 ARM64EC source target

The compatibility gate now checks The412Banner's actual Proton 11.0-2 ARM64EC source, rather than relying only on the earlier Proton 9 candidate tree. It checks both the v19 release commit `15543bb7c465081cd2e537a91bfe020f86f57400` and the current `proton_11.0-2` branch head `75b6aedf61358a6009c1c603e85c0069ab6bc563`. The inspected source contains the three required ntdll symbols and the `load_arm64ec_module()` registry lookup at `HKLM\\Software\\Microsoft\\Wow64\\amd64`, which resolves the selected DLL from prefix `C:\\windows\\system32`.

This is a source-level compatibility check only. The app additionally checks the actual installed prefix `system32/ntdll.dll` exports at launch before applying the registry override. That binary preflight is the deciding gate for a user's installed Proton layer.

### Architecture naming

The WineInfo implementation in this branch recognizes `x86`, `x86_64`, and `arm64ec`; it does not define a separate `arm64es` ABI/frontend. The Cross86 Windows builtin path is specifically ARM64EC. If a Proton package is displayed as “ARM64ES” in a UI, its actual profile identifier and Wine prefix metadata must still resolve to `arm64ec` before this path is enabled; the label alone is not sufficient.

## ARM64EC x86 and x86-64 selection

The ARM64EC shortcut settings expose two independent per-game switches:

- **Windows x86-64** installs and selects `cross86-arm64ec.dll` through
  `HKLM\\Software\\Microsoft\\Wow64\\amd64`.
- **Windows x86 (32-bit)** installs and selects `cross86-wow64.dll` through
  `HKLM\\Software\\Microsoft\\Wow64\\x86`.

Both can be enabled for the same game. The selected DLLs are staged into the Wine
`system32` directory and checked against their bundled SHA-256 manifests before
the corresponding registry value is changed. Each registry override has its own
rollback journal, so enabling or disabling one architecture does not overwrite
the other architecture's previous emulator selection. Prefix maintenance
temporarily restores both previous selections and reinstates the selected
Cross86 modules afterwards.

The x86 and x86-64 choices are stored on the game shortcut, not as a global
container toggle. This lets two games in the same ARM64EC prefix select different
translation paths. The HUD reports the preparation state for both architectures.
