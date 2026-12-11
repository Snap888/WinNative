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
- expose a non-functional cross86 selector in container settings.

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
