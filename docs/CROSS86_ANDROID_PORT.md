# cross86 Android port: feasibility and ABI audit

## Current milestone

Pinned upstream: `Snap888/cross86` commit `28bf326eadd09805d5e8c3311b0ea1bea2797208`.

The Linux AArch64 loader and Windows/Wine frontends build successfully in CI. Artifacts from run `48811477526` were downloaded and inspected:

- `loader-linux`: ELF64, AArch64, statically linked, 4,123,392 bytes.
- `cross86-arm64ec.dll`: PE32+, ARM64X, 2,945,536 bytes.
- `cross86-wow64.dll`: PE32+, ARM64, 2,432,000 bytes.
- `cross86-cache-service.exe`: PE32+, ARM64, 627,200 bytes.
- Wine package SHA-256: `a7d264b48550b48a368553297ee79d495500b1a1d65dd5bef72e2f579e5e5f55`.

The WoW64 DLL exposes the expected `BTCpu*` entry points (including process/thread init/term, simulate, context, memory notifications and processor feature queries). The ARM64EC image is ARM64X and is deliberately linked as a Wine builtin DLL (the build script stamps the `Wine builtin DLL` marker); it does not use the same conventional PE export table as the WoW64 frontend. It imports ntdll and must be loaded through Wine's builtin-module path. It must not be treated as a drop-in WoW64 DLL.

## Android frontend blocker

The upstream `frontend-linux` is explicitly Linux-only:

```rust
#[cfg(not(all(target_arch = "aarch64", target_os = "linux")))]
compile_error!("frontend-linux only supports aarch64 Linux hosts");
```

It is a `no_std`, statically linked ELF loader, not a JNI library. It depends on `rawsys-linux` and directly implements Linux process, thread, signal, memory, seccomp, syscall, procfs and ELF behavior. Removing the compile guard or changing the Cargo target is not a valid Android port.

Android uses the Linux kernel syscall ABI, but application processes are additionally constrained by Android SELinux, seccomp policy, linker/runtime conventions, executable-memory policy and app sandboxing. The cross86 host-call paths must be audited against those constraints. In particular, validate thread creation/clone, signal delivery and return, futexes, mmap/mprotect/mremap, executable mappings/JIT, memfd, process_vm/ptrace, seccomp/prctl, procfs access and guest process lifecycle on the target Android version.

## Windows/Wine frontend contract

The Windows frontends are built as static libraries and packaged into Windows PE DLLs. The WoW64 frontend exports the `BTCpu*` interface and imports Wine/Windows ntdll and wow64 interfaces, including context management, virtual memory, thread and syscall dispatch functions. The ARM64EC frontend is linked as a Wine builtin DLL and imports ntdll; its build script stamps the Wine builtin marker. It also depends on Wine ntdll internals, TEB/CPU-area layout, exception dispatch, memory notifications and process/thread lifecycle callbacks.

WinNative uses an Android/Bionic Wine runtime, so the Windows-targeted DLLs cannot be loaded by Android's Bionic linker. They must be installed into the Wine prefix/runtime and loaded by a Wine build that implements the matching CPU-emulator/ARM64EC integration contract. Before packaging, compare the frontend imports, exported entry points, structure layouts and required Wine patches against the exact Wine source/revision shipped by WinNative.

The upstream ARM64EC build script links the frontend with the Wine builtin DLL marker and builds the ARM64EC cache service. This is a much closer integration contract than a generic Windows DLL, but it still does not prove that WinNative's selected Wine/Proton build contains the matching builtin-module loader hooks and ntdll layout. The upstream README documents build commands and supported target families, but does not document a complete Wine patch series or a standalone Android integration procedure. Do not infer that a successful DLL build proves Wine compatibility.

## WinNative integration points

A key finding from the current `fg-fsr` branch is that WinNative already bundles an ARM64EC runtime: `app/src/main/assets/proton-9.0-arm64ec.txz` and its matching `proton-9.0-arm64ec_container_pattern.tzst`. The repository also contains ARM64EC-specific DirectAudio runtime assets. This means the first test can use an existing ARM64EC prefix rather than requiring a new Wine build from scratch.

WinNative already distinguishes two Wine prefix architectures:

- Standard `x86_64` Wine prefixes use Box64.
- `arm64ec` Wine prefixes use FEXCore for the 64-bit CPU backend; the 32-bit side allows FEXCore or WoWBox64.

This is implemented in `ContainerManager.createContainer()` and enforced by `Container.normalizeEmulatorFieldsForArch()`. The latter currently forces `emulator64 = fexcore` for ARM64EC prefixes. WinNative also has ARM64EC-aware Wine metadata, prefix-pack extraction and checks for ARM64/ARM64EC PE machine types.

### Runtime launch path audit (source-level)

The current launcher path is more restrictive than the container model alone suggests:

- `GuestProgramLauncherComponent.execShellCommand()` launches ARM64EC Wine binaries directly from the Wine `bin` directory; the standard x86_64 Wine command is wrapped with `/usr/bin/box64`.
- `extractEmulatorsDlls()` installs FEXCore's `libwow64fex.dll` and `libarm64ecfex.dll` into the prefix's `system32` directory. It selects FEXCore content profiles and tracks the installed FEXCore version/mode in container metadata.
- The ARM64EC prefix normalization currently forces `emulator64=fexcore`; the 32-bit field accepts only `fexcore` or `wowbox64`.
- FEXCore's app-config override layer writes `.fex-emu/AppConfig/*.json`; these configuration semantics are FEX-specific and cannot be reused as a cross86 configuration mechanism without an adapter.

This identifies the integration seam: cross86 cannot be wired only by changing the saved `emulator64` string. The launcher must gain a backend-specific provisioning branch, install cross86's ARM64EC builtin DLL into the prefix `system32` directory: the pinned Proton loader's `load_arm64ec_module()` constructs `C:\\windows\\system32\\` plus the registry value, preserve FEXCore's 32-bit WoW64 path where needed, and report/rollback failed initialization. The exact builtin-module registration and ntdll hand-off still need proof against the bundled Proton source. Current branch status: an opt-in Cross86 Linux selector is exposed for standard x86-64 Proton; ARM64EC uses a separate opt-in builtin-DLL switch. The Linux loader is packaged as a static AArch64 ELF, while the ARM64EC DLL is installed into the Wine prefix and selected through Wine's registry seam. Neither path is considered device-validated.

The pinned ARM64EC frontend source also exposes concrete ABI dependencies that need version-by-version verification:

- `ProcessInit()` installs the call checker, initializes the translator process state, requires a non-null exception dispatcher, allocates an executable return stub through ntdll, and negotiates an EFLAGS sideband through the current CPU area.
- The frontend reads the current TEB CPU-area pointer at offset `0x1788` and uses additional fixed TEB offsets (including thread identity / ARM64EC state). A mismatch in Proton's TEB layout can corrupt thread state before guest code starts.
- The ntdll bridge discovers Wine's syscall and `__wine_unix_call_dispatcher` entry points. Memory-notification behavior changes depending on whether Wine's synchronous unix-call dispatcher is present.
- Thread initialization, guest context save/restore, exception dispatch/resume, suspend/resume and memory-event notifications are part of the required contract; matching DLL imports alone is insufficient.
- The optional shared code cache connects through a Wine named pipe and starts `cross86-cache-service.exe`. It must be disabled or separately validated in the first Android smoke test so cache-service process startup does not obscure CPU-backend initialization.

These are hard runtime compatibility gates, not packaging details. The exact Proton build must be checked for TEB offsets, dispatcher discovery, builtin registration and memory-notification semantics before enabling cross86.



Therefore there are three distinct integration targets: **Cross86 Linux frontend for standard x86-64 Proton**, **Cross86 ARM64EC builtin frontend for Windows x86-64**, and **Cross86 WoW64 builtin frontend for Windows x86 (32-bit)**. The Linux frontend is not a Wine builtin DLL; the two Windows frontends are separate native AArch64 Wine modules and use different registry selectors.

The experimental backend identifier `cross86` remains for the x86-64 Linux-loader path. ARM64EC keeps FEXCore as the fallback and exposes independent per-shortcut `cross86Enabled` (x86-64) and `cross86Wow64Enabled` (x86) choices. The Linux ELF loader is never selected for ARM64EC Wine.

The WinNative content manager currently has explicit content types only for Wine, Proton, graphics drivers, Box64, WoWBox64 and FEXCore. The eventual isolated implementation therefore needs a dedicated cross86 content profile (or a deliberately versioned extension of the ARM64EC Proton package), with trusted-file validation and install/remove semantics. It must not reuse FEXCore's trusted-file list or overwrite its DLLs.

Recommended implementation sequence once the Proton ABI audit is complete:

1. Add a cross86 content profile for the ARM64EC builtin module and optional cache service; validate architecture, builtin marker, required ntdll imports and package checksum before extraction.
2. Add an ARM64EC-only backend field with explicit values `fexcore` and `cross86`; update `Container.normalizeEmulatorFieldsForArch()` and shortcut overrides without changing x86_64 normalization.
3. In `GuestProgramLauncherComponent.extractEmulatorsDlls()`, provision cross86 separately from FEXCore, retain the existing 32-bit FEXCore/WoWBox64 selection, and place the ARM64EC builtin DLL in prefix `system32`, as the inspected Proton `load_arm64ec_module()` explicitly resolves `C:\\windows\\system32\\` plus the `HKLM\\Software\\Microsoft\\Wow64\\amd64` value.
4. Add a launch-time capability/ABI check and a rollback path that restores the previous FEXCore configuration if cross86 initialization fails. Keep the shared cache service disabled by default for the first smoke test.
5. Only then expose the setting in the ARM64EC container UI and add localized strings for every shipped locale.


The Windows frontends are Wine-side PE modules. They are not Android JNI libraries and must never be copied into `jniLibs`.

The Linux loader is not a substitute for Windows PE execution. Windows games require Wine's PE loader, ntdll integration and the correct WoW64/ARM64EC CPU backend. Graphics remain on the existing DXVK/VKD3D -> Vulkan -> Turnip path.

## Required next engineering steps

1. Unpack and inspect the bundled `proton-9.0-arm64ec.txz` runtime and prefix pattern; identify the exact Wine/Proton source revision and the location/registration path for Wine builtin modules. Distinguish this runtime from the default `proton-9.0-x86_64`.
2. Build a symbol/import/ABI compatibility report for `cross86-wow64.dll` and `cross86-arm64ec.dll` against that ARM64EC Wine build, including required ntdll patches and CPU-emulator loader registration.
3. Establish a minimal ARM64EC Wine prefix test with a trivial x86-64 PE console program; validate CPU backend initialization, one guest thread, exception/context handling, memory notifications and clean shutdown. Compare the exact contract currently used by FEXCore.
4. Compile the reusable `runtime`, `backend-aarch64` and `translator-config` crates for `aarch64-linux-android` as an initial portability probe. This does not compile the Linux frontend or prove runtime compatibility.
5. Separately create an Android-specific host-call layer for the Linux frontend. Keep Linux-only process-launch code separate from reusable translator/runtime components.
6. Cross-compile the Android layer for `aarch64-linux-android`, then run on Android 15. Compile success alone is insufficient: run syscall/JIT/thread/signal smoke tests on-device.
7. Only after those tests pass, add an experimental `cross86` alternative for the ARM64EC 64-bit backend, retain FEXCore fallback, and leave standard x86_64/Box64 containers unchanged.

## Acceptance criteria

- Existing Box64/FEXCore containers launch unchanged.
- cross86 is opt-in and isolated per container.
- No Windows PE frontend is installed into Android `jniLibs`.
- Wine loads the intended backend and initializes guest x86-64 code.
- x86-64 test program passes integer, x87/SSE/AVX2 feature-gating, TLS, multithread, exception and file-I/O tests.
- Android 15 SELinux/seccomp restrictions are handled without weakening the app sandbox.
- DXVK/VKD3D and Turnip remain independent of CPU backend selection.
- Backend failure returns to Box64 without corrupting the prefix or container state.


## Upstream packaging and Wine hand-off audit (pinned cross86 revision)

The pinned upstream build scripts narrow the integration contract further:

- `build-arm64ec.sh` builds the ARM64EC frontend for `arm64ec-pc-windows-msvc`, separately builds the native ARM64 cache-service executable, and links the DLL as `/machine:arm64x`.
- The ARM64EC link step generates an import library from `ntdll-cross86.def`. At this revision that definition imports the single ntdll entry `ProcessPendingCrossProcessEmulatorWork`; the final image also links the toolchain's ntdll and kernel32 import libraries.
- The build script stamps the output with Wine's `Wine builtin DLL` marker. This is a Wine module-format marker, not proof that an arbitrary Wine build will discover or register the module.
- `package-winemu-tzst.sh` packages `cross86-arm64ec.dll`, `cross86-wow64.dll`, and optionally `cross86-cache-service.exe`. It does not package a Wine source patch, a Proton build, an Android JNI library, or a standalone registration manifest.
- The upstream README documents target support and build commands, but does not provide a complete Wine patch series or instructions for injecting the module into an existing Proton build.

Consequently, placing the DLL in the Proton tree is not a valid integration test by itself. Before implementation, inspect the exact Proton runtime's Wine loader and ntdll build to determine whether it has the corresponding builtin-module discovery path and the required ntdll export/dispatch behavior. If the required Wine-side hook is absent, the next deliverable is a compatible Wine/Proton rebuild or a documented patch set—not an Android-side path workaround.

### WinNative launcher consequences

The current launcher has two separate phases: `execShellCommand()` starts native ARM64EC Wine executables directly, while `extractEmulatorsDlls()` provisions CPU-emulator DLLs into the prefix's `system32`. cross86's ARM64EC frontend is a Wine builtin DLL, so the latter FEXCore copy operation is not an appropriate install mechanism. The future backend integration must explicitly separate:

1. Wine builtin module deployment/registration (Wine runtime scope, version-coupled to Proton);
2. the ARM64EC CPU backend's per-prefix selection and health check;
3. the independent 32-bit WoW64 backend, which may remain FEXCore/WoWBox64;
4. optional cache-service deployment and startup, disabled for the first smoke test.

No source change to `Container.normalizeEmulatorFieldsForArch()` or the settings UI is justified until item 1 is resolved. Otherwise a saved `cross86` selection could be normalized away or leave a prefix with no functioning ARM64EC CPU backend.


## Wine ntdll minimum-version gate

A direct tag-to-tag check of `dlls/ntdll/ntdll.spec` in `wine-mirror/wine` found:

| Wine tag | `ProcessPendingCrossProcessEmulatorWork` export |
|---|---|
| `wine-9.0` | absent |
| `wine-9.12` | absent |
| `wine-9.13` | present |
| `wine-9.15` | present |
| `wine-9.22` | present |
| `wine-10.0` | present |

The export was implemented upstream by commit [81e680e87dd9](https://github.com/wine-mirror/wine/commit/81e680e87dd9e4d53728b4693ba56ed909fcd5bd) on 2024-07-10. It belongs to a wider ARM64EC ntdll integration series, including creation of the cross-process work list, emulator processor-feature and memory/file/section callbacks, and later the ARM64EC exception dispatcher. This is not a cosmetic export: cross86's ARM64EC frontend imports the function and invokes it to drain pending cross-process emulator work.

**Compatibility consequence:** the WinNative asset is named `proton-9.0-arm64ec`, and public package notes identify it as a Proton 9 ARM64EC package compiled by Xnick417x. That version label alone does not prove its exact Wine source base or exclude backports. However, stock Wine 9.0–9.12 does not satisfy cross86's import contract. The package's actual `ntdll.dll` must therefore be inspected (PE export table and file/build metadata) before it can be accepted. If the export is missing, that runtime is incompatible without a Wine-side backport; simply installing the cross86 DLL cannot fix it.

For a candidate Wine runtime, the first static gate is now explicit:

1. Confirm `ntdll.dll` exports `ProcessPendingCrossProcessEmulatorWork` for ARM64EC.
2. Confirm the ARM64EC ntdll callback/dispatcher series is present, not just the single export name.
3. Compare the TEB CPU-area layout and exception/context bridge against the cross86 pinned frontend.
4. Run the guest-thread, cross-process work-list, memory-notification and exception smoke tests before enabling the backend.

The presence of the export in Wine 9.13+ is a **minimum symbol gate only**, not a declaration that every Wine 9.13+ build is compatible. The custom Proton 9 package remains unverified until its binary is inspected.


### Provenance of WinNative's bundled Proton 9.0 ARM64EC asset

The repository's `proton-9.0-arm64ec.txz` is a Git LFS object (64,654,348 bytes; LFS SHA-256 `e9df3e74c4a4a17660902092e30b7ceaa5a91cb465f05f28035704808512e180`). Its first addition to WinNative history is commit [aea7fe14](https://github.com/Snap888/WinNative/commit/aea7fe14cde75214d4576509fb18e41cb9240bcc) from 2026-04-10. That commit adds the binary but no build manifest, source revision, patch list or Wine version metadata.

The public Nightlies package notes identify a related `proton-9.0-arm64ec.wcp` as compiled by Xnick417x and publish SHA-256 `f8a99fed387f1b097009129dc49368c8f500927640a9d4c7a192d850b1b2068c` (69,970,812 bytes). WinNative's TXZ object has a different size and digest, so it cannot be treated as the exact same archive; it may be a repack or a distinct build. Neither label nor public package note establishes whether the Wine 9.13 ARM64EC ntdll changes were backported into the WinNative object.

This leaves a concrete verification task: extract the LFS TXZ in a runtime with access to the asset, identify its `ntdll.dll` and build metadata, and inspect its ARM64EC export table for `ProcessPendingCrossProcessEmulatorWork` plus the related dispatcher/callback support. Until that binary-level check is completed, mark the bundled Proton runtime **ABI unknown**, not compatible or incompatible.


### A Proton 9 ARM64EC source tree with the required backport exists

Further source-level investigation found a public Proton 9 ARM64EC development tree at [The412Banner/proton-wine, branch `feat/p9-combined`](https://github.com/The412Banner/proton-wine/tree/feat/p9-combined). Its `dlls/ntdll/ntdll.spec` includes all of the following ARM64EC entries:

- `ProcessPendingCrossProcessEmulatorWork`;
- `KiUserEmulationDispatcher`;
- the private `__wine_unix_call_dispatcher_arm64ec` symbol.

Its `dlls/ntdll/signal_arm64ec.c` also contains the ARM64EC CPU-area access through `NtCurrentTeb()->ChpeV2CpuAreaInfo`, cross-process work-list setup, process/thread initialization, and syscall/memory-notification callbacks. The branch has a dedicated `build-proton-p9-arm64ec.yml` workflow and `build-step-arm64ec.sh` script; the workflow describes an installable Proton 9 ARM64EC package. This demonstrates that Proton 9 can be patched/built with the required symbol family and that the earlier stock Wine 9.0 symbol check does not rule out all Proton 9 ARM64EC builds.

Important provenance distinction: this is evidence for a compatible *candidate source tree*, not proof that WinNative's bundled LFS object or the separately published Xnick417x `.wcp` was built from this exact branch/commit. The build script itself notes that its Android patch paths are fail-soft and that key ARM64EC changes are baked into the source tree, so the exact source revision matters. The bundled archive remains ABI-unknown until its own ntdll binary is inspected or its build provenance is tied to a verified source revision.

Candidate source files for the next comparison are:

- `dlls/ntdll/ntdll.spec`
- `dlls/ntdll/signal_arm64ec.c`
- `build-scripts/build-step-arm64ec.sh`
- `.github/workflows/build-proton-p9-arm64ec.yml`

This narrows the path forward: compare the cross86 pinned frontend's expected Wine callbacks and TEB layout against this Proton 9 ARM64EC source tree, then determine whether the bundled package can be reproduced from the verified tree. Do not infer package compatibility from the shared `9.0-arm64ec` label.


### Reproducible source-level ABI gate

Added `scripts/check-cross86-wine-abi.sh` and a dedicated `wine-abi-source-gate` CI job. The job checks out both pinned sources (cross86 `28bf326eadd09805d5e8c3311b0ea1bea2797208` and Proton/Wine candidate `246039fcea1eac180e09e5d83092c463c6e372d4`) and verifies:

- every import in cross86's `ntdll-cross86.def` is declared by the candidate Wine `ntdll.spec`;
- the ARM64EC work-list, emulation dispatcher and private unix-call dispatcher symbols are declared;
- the candidate `signal_arm64ec.c` contains CPU-area access, cross-process work-list setup, process/thread initialization and dispatcher implementation markers.

This makes the source-level compatibility check repeatable in CI. It intentionally reports only a static ABI/source pass: it does not inspect the bundled LFS archive, prove that the archive came from this source revision, compile Wine, or establish Android runtime compatibility.


### ARM64EC module selection and deployment path

The Proton 9 source audit resolved the module-loading question. In `dlls/ntdll/loader.c`, `load_arm64ec_module()` reads the default string value from:

`HKLM\\Software\\Microsoft\\Wow64\\amd64`

If the value is absent, Wine falls back to `C:\\windows\\system32\\libarm64ecfex.dll`. It then calls `load_dll()` on the selected module and passes the loaded image to `arm64ec_process_init()`. This is the supported selection seam; WinNative does not need to replace or patch Wine's loader just to choose another ARM64EC module.

For an experimental cross86 prefix, the intended selection is therefore:

1. Deploy the built `cross86-arm64ec.dll` to the prefix's `C:\\windows\\system32` under its exact basename.
2. Set the default string value at `HKLM\\Software\\Microsoft\\Wow64\\amd64` to `cross86-arm64ec.dll`.
3. Keep the WoW64/32-bit emulator selection independent; do not remove `libwow64fex.dll` or `wowbox64.dll` as part of the 64-bit switch.
4. On failure, restore the prior registry value and the original `libarm64ecfex.dll` selection before launching the prefix again.

The cross86 DLL exports the callback family that this Wine source resolves dynamically: `BTCpu64FlushInstructionCache`, `BTCpu64IsProcessorFeaturePresent`, `BTCpu64NotifyMemoryDirty`, `BTCpu64NotifyReadFile`, `BeginSimulation`, memory notification callbacks, process/thread lifecycle callbacks and `UpdateProcessorInformation`. The candidate Wine source looks up the same callback names in `arm64ec_process_init()`.

This establishes a source-level module selection seam and matching callback names. It still does **not** establish that WinNative's bundled Proton archive contains this exact loader/ntdll implementation, nor that the cross86 module's import/export behavior has been validated in a running prefix. Before adding a user-facing backend selector, the next runtime gate is to build/reproduce a Proton package from the pinned candidate source, install the cross86 DLL, write the registry override, and boot a minimal ARM64EC/x64 PE test while capturing Wine logs. The registry change must be transactional and rolled back if preflight fails.


## Proton 11.0-2 ARM64EC target (current branch)

The current Cross86 implementation is no longer limited to the older Proton 9 investigation above. The source ABI gate now checks The412Banner's Proton 11.0-2 ARM64EC v19 release commit `15543bb7c465081cd2e537a91bfe020f86f57400` and the current branch head `75b6aedf61358a6009c1c603e85c0069ab6bc563`. Both source snapshots expose `ProcessPendingCrossProcessEmulatorWork`, `KiUserEmulationDispatcher` and `__wine_unix_call_dispatcher_arm64ec`; the loader selects its ARM64EC module through `HKLM\\Software\\Microsoft\\Wow64\\amd64` and resolves the module from prefix `C:\\windows\\system32`.

The app's runtime preflight independently inspects the actual installed prefix `system32/ntdll.dll` export table before writing the registry override. A source gate passing does not prove that a user's installed WCP binary contains those exports. The runtime gate must pass too.

## Current ARM64EC dual-frontend integration

The current `feature/cross86-backend` branch wires both Windows guest architectures independently:

- **Windows x86-64:** `cross86-arm64ec.dll` is installed in the Wine prefix `system32` directory and selected by `HKLM\\Software\\Microsoft\\Wow64\\amd64`.
- **Windows x86 (32-bit):** `cross86-wow64.dll` is installed in the same native `system32` directory and selected by `HKLM\\Software\\Microsoft\\Wow64\\x86`.

The game shortcut's Advanced settings show two separate switches on ARM64EC Wine. They are persisted independently in shortcut metadata, so a title can select x86-64 only, x86 only, both, or neither. The launcher validates each DLL against its own SHA-256 manifest, records separate rollback values for both registry selectors, and refuses to launch if a requested frontend cannot be installed or its registry state cannot be restored. During eager prefix maintenance it temporarily restores the previous module selections and reinstates the selected Cross86 modules afterwards.

The CI package step now extracts both Windows frontends from the upstream package, checks their PE machine types and Wine builtin marker, embeds both DLLs and SHA-256 manifests into the Android test APK, and verifies both assets in the final APK. The settings labels are included in all shipped locale resource packages.

This is source-level integration and packaging coverage, not yet proof of successful execution on an Android device. Runtime validation still needs to exercise a 32-bit x86 PE and a 64-bit x86-64 PE separately under the target Proton 11.0-2 ARM64EC build, then test both enabled together. The HUD reports the preparation status of each frontend separately.
