# cross86 backend investigation and integration plan

## Status

This branch is an integration spike. It deliberately keeps Box64 and FEXCore as the production defaults. No container is switched to cross86 and no cross86 binary is loaded into Wine yet.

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

A real integration should be introduced as a separate backend implementation behind the existing per-container emulator selection, with Box64 remaining the fallback. Do not change the serialized defaults until a working cross86 runtime package is installed and its Wine ABI is verified.

## Staged implementation

1. **Reproducible upstream build (this branch):** pin cross86 to the immutable commit above; build the AArch64 Linux frontend on an ARM64 Linux runner; build and archive the ARM64EC/WoW64 Wine package; retain test artifacts.
2. **Android feasibility port:** make a dedicated Android target for the Linux frontend, audit every Linux syscall/feature against Android 15 and the target kernel, then add Android-specific host operations. Do not simply remove the `compile_error!` guard.
3. **Wine ABI proof:** identify the matching Wine/ntdll integration expected by the Windows frontends and prove loading, guest-thread setup, exceptions, context switching, memory events and shutdown in an isolated test prefix.
4. **Runtime packaging:** install only verified artifacts into a versioned, checksummed runtime location; support rollback and preserve Box64/FEXCore.
5. **Container integration:** add a per-container experimental backend option, compatibility validation and diagnostic reporting. Keep Box64 as automatic fallback.
6. **Device testing:** compare correctness and performance on Snapdragon 8 Gen 2 / Adreno 740 before enabling it by default.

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
