# cross86 Android port: feasibility and ABI audit

## Current milestone

Pinned upstream: `Snap888/cross86` commit `28bf326eadd09805d5e8c3311b0ea1bea2797208`.

The Linux AArch64 loader and Windows/Wine frontends build successfully in CI. Artifacts from run `48811477526` were downloaded and inspected:

- `loader-linux`: ELF64, AArch64, statically linked, 4,123,392 bytes.
- `cross86-arm64ec.dll`: PE32+, ARM64X, 2,945,536 bytes.
- `cross86-wow64.dll`: PE32+, ARM64, 2,432,000 bytes.
- `cross86-cache-service.exe`: PE32+, ARM64, 627,200 bytes.
- Wine package SHA-256: `a7d264b48550b48a368553297ee79d495500b1a1d65dd5bef72e2f579e5e5f55`.

The WoW64 DLL exposes the expected `BTCpu*` entry points (including process/thread init/term, simulate, context, memory notifications and processor feature queries). The ARM64EC image is ARM64X and does not expose a conventional PE export directory in the inspected artifact. It must be integrated according to the exact ARM64EC/Wine contract, not treated as a drop-in WoW64 DLL.

## Android frontend blocker

The upstream `frontend-linux` is explicitly Linux-only:

```rust
#[cfg(not(all(target_arch = "aarch64", target_os = "linux")))]
compile_error!("frontend-linux only supports aarch64 Linux hosts");
```

It is a `no_std`, statically linked ELF loader, not a JNI library. It depends on `rawsys-linux` and directly implements Linux process, thread, signal, memory, seccomp, syscall, procfs and ELF behavior. Removing the compile guard or changing the Cargo target is not a valid Android port.

Android uses the Linux kernel syscall ABI, but application processes are additionally constrained by Android SELinux, seccomp policy, linker/runtime conventions, executable-memory policy and app sandboxing. The cross86 host-call paths must be audited against those constraints. In particular, validate thread creation/clone, signal delivery and return, futexes, mmap/mprotect/mremap, executable mappings/JIT, memfd, process_vm/ptrace, seccomp/prctl, procfs access and guest process lifecycle on the target Android version.

## Windows/Wine frontend contract

The Windows frontends are built as static libraries and packaged into Windows PE DLLs. The WoW64 frontend imports and calls Wine/Windows ntdll and wow64 interfaces, including context management, virtual memory, thread and syscall dispatch functions. The ARM64EC frontend also depends on Wine ntdll internals, TEB/CPU-area layout, exception dispatch, memory notifications and process/thread lifecycle callbacks.

WinNative uses an Android/Bionic Wine runtime, so the Windows-targeted DLLs cannot be loaded by Android's Bionic linker. They must be installed into the Wine prefix/runtime and loaded by a Wine build that implements the matching CPU-emulator/ARM64EC integration contract. Before packaging, compare the frontend imports, exported entry points, structure layouts and required Wine patches against the exact Wine source/revision shipped by WinNative.

The upstream README documents build commands and supported target families, but does not document a complete Wine patch series or a standalone Android integration procedure. Do not infer that a successful DLL build proves Wine compatibility.

## WinNative integration points

WinNative's container model already stores separate `emulator` and `emulator64` values, with Box64 defaults, and has FEXCore/Box64 managers and per-container settings. This gives a future location for a cross86 backend selection, but the option must remain hidden/disabled until the backend is installed and runtime-validated.

The Linux loader is not a substitute for Windows PE execution. Windows games require Wine's PE loader, ntdll integration and the correct WoW64/ARM64EC CPU backend. Graphics remain on the existing DXVK/VKD3D -> Vulkan -> Turnip path.

## Required next engineering steps

1. Pin and inspect the exact Wine source/revision and patches used by WinNative.
2. Build a symbol/import/ABI compatibility report for `cross86-wow64.dll` and `cross86-arm64ec.dll` against that Wine build.
3. Establish a minimal Wine prefix test with a trivial x86-64 PE console program; validate CPU backend initialization, one guest thread, exception/context handling, memory notifications and clean shutdown.
4. Separately create an Android-specific host-call layer for the Linux frontend. Keep Linux-only process-launch code separate from reusable translator/runtime components.
5. Cross-compile the Android layer for `aarch64-linux-android`, then run on Android 15. Compile success alone is insufficient: run syscall/JIT/thread/signal smoke tests on-device.
6. Only after those tests pass, add an experimental per-container cross86 option and retain automatic Box64 fallback.

## Acceptance criteria

- Existing Box64/FEXCore containers launch unchanged.
- cross86 is opt-in and isolated per container.
- No Windows PE frontend is installed into Android `jniLibs`.
- Wine loads the intended backend and initializes guest x86-64 code.
- x86-64 test program passes integer, x87/SSE/AVX2 feature-gating, TLS, multithread, exception and file-I/O tests.
- Android 15 SELinux/seccomp restrictions are handled without weakening the app sandbox.
- DXVK/VKD3D and Turnip remain independent of CPU backend selection.
- Backend failure returns to Box64 without corrupting the prefix or container state.
