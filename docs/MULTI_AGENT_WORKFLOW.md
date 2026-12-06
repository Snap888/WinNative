# Coordinated parallel development

## Operating model

One coordinator owns each task from initial inspection through integration and verification. Analysis and implementation can be split into independent workstreams. This process does not imply that separate autonomous model instances are available in every ChatGPT session.

| Workstream | Responsibility | Typical output |
|---|---|---|
| Source auditor | Trace Kotlin/Java, JNI, native modules, build flavors, submodules and upstream provenance | Findings with file/line references |
| Implementation | Deliver a narrow, reviewable patch | Patch plus handoff |
| Graphics/runtime debugger | Trace Vulkan, Wine/Box64, display backend, shaders, frame generation and lifecycle | Root cause and reproduction |
| Performance reviewer | Examine CPU/GPU/NPU utilization, memory bandwidth, frame pacing and thermal behavior | Measurements and bottleneck analysis |
| QA/release reviewer | Run checks, build affected flavors, inspect artifacts and review CI | Pass/fail evidence and regression list |

## Parallelization rules

1. Begin with parallel read-only audits.
2. Turn findings into acceptance criteria and a dependency-aware task plan.
3. Give implementation streams disjoint files/directories.
4. Serialize shared graphics pipeline and build-system edits; re-read the current source before applying patches.
5. Have a reviewer other than the implementer inspect the final diff.
6. Merge only after required CI checks pass. CI does not replace visual or physical-device testing.

## Graphics change gates

For changes to upscaling, sharpening, frame generation, or presentation, document:
- Input and output image formats, dimensions, color space, and Vulkan layouts.
- Exact pass order and intermediate render targets.
- Queue/fence/semaphore ownership and resource lifetime.
- Render scale and sharpening parameters.
- X11 and Wayland behavior.
- Frame pacing, latency, and thermal/performance impact.
- Driver/device used and whether results are CI-only or device-tested.

## Verification and reporting

Run focused tests first, then the relevant full CI workflow and every affected APK flavor. Record exact commands, exit status, Actions run, artifact, and any tests not performed.

Use: **Goal / Findings / Changes / Tests run / Tests not run / Risks / Next action**.

Never claim visual quality, stable gameplay, performance improvement, or a successful APK build without direct evidence.
