# Agent and contributor rules

These rules apply to every human or AI-assisted change in this repository.

## Coordination
- A single coordinator owns scope, architecture decisions, integration, and final reporting.
- Work can be divided into independent streams: source audit, implementation, graphics/runtime debugging, performance review, and QA.
- Do not claim independent agents ran unless separate agent execution actually occurred; distinguish parallel analysis from direct implementation.
- Inspect the active branch, recent commits, relevant code, build scripts, submodules, and current CI before editing.
- Assign disjoint files/directories to contributors. Serialize overlapping changes and re-read the latest content before writing.
- Work on a task branch and integrate through a pull request; do not push unreviewed changes directly to main.

## WinNative technical boundaries
- Preserve existing project architecture, build flavors, package IDs, native submodules, and upstream attribution.
- Review GPL and component-specific licenses before importing or adapting code.
- For graphics changes, trace the full frame path: source image, render target, upscaler, post-processing, frame generation, presentation, and synchronization.
- Do not silently change render scale, color space, image layout, queue ownership, frame pacing, or shader precision assumptions.
- Treat X11 and Wayland as separate validation targets when a change touches display/compositor behavior.
- Keep FSR/upscaling, sharpening, and frame generation ordered explicitly; avoid hidden in-place mutation or undefined resource reuse.

## Required verification
- Run focused tests/static checks first, then the repository CI-equivalent build.
- Preserve the workflow's submodule/LFS/Rust/NDK/Gradle requirements and existing build flavors.
- For native/graphics changes, record ABI, shader compilation, Vulkan validation/logs, synchronization assumptions, and device/driver used.
- Build all affected APK flavors when the change touches shared app/native code; do not infer one flavor's success from another.
- Never claim a physical-device, X11, Wayland, performance, or visual test passed unless it was actually performed.
- Inspect artifact existence, size, and CI run status before reporting an APK as ready.
- Update relevant docs and credits/provenance for imported code.

## Change handoff
Every contributor handoff must include:
1. Files changed and purpose.
2. Frame/runtime path affected and design decisions.
3. Commands actually run and exit status.
4. Tests not run and why.
5. Device, Android version, GPU/driver, display backend, and logs when available.
6. Risks, regressions, provenance, and follow-up work.

## Final review checklist
- [ ] No unrelated refactors or accidental submodule changes.
- [ ] All touched build flavors/configurations considered.
- [ ] Vulkan resource lifetime, layouts, synchronization, and color handling reviewed where relevant.
- [ ] X11/Wayland impact explicitly assessed.
- [ ] Upstream license/credit requirements preserved.
- [ ] Build/test evidence and limitations recorded accurately.
- [ ] Documentation and continuation records updated.
