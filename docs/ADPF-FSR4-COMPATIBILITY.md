# ADPF and FSR Upscaling compatibility notes

## Thermal-aware frame generation

The `fg-fsr` branch already listens to Android's thermal-status callback and reduces the frame-generation Flow Scale without overwriting the user's saved quality setting. The effective Flow Scale must be applied identically by both presentation paths. X11 updates the Vulkan renderer; Wayland updates the compositor's LSFG, DIS and SnapFrame tuning state.

Do not use Android thermal status as a substitute for frame-time telemetry. The next ADPF stage should combine:
- actual CPU work duration and target work duration through a Performance Hint Session attached to the real game/compositor worker thread(s), not the Activity UI thread;
- the display's actual refresh rate and selected generated output target;
- GPU stage timings and generated-frame delivery/WSI timings already emitted by SnapFrame;
- thermal status and `PowerManager.getThermalHeadroom(30)` sampled no more frequently than once every 10 seconds.

ADPF Performance Hint sessions inform Android's CPU scheduler; they do not provide direct CPU/GPU/NPU clock control. The app must adapt its own workload (frame-generation quality/flow scale, render scale, and output target) and let Android manage DVFS.

## FSR 4 / NPU compatibility

AMD's official FSR Upscaling 4.x is an AMD FidelityFX SDK feature, not a generic ONNX/QNN model that can be dispatched to any mobile NPU. Its official supported hardware is AMD Radeon discrete GPUs and selected AMD Ryzen APUs; the SDK uses AMD's signed runtime/API distribution. A Qualcomm Adreno 740 + Qualcomm NPU device is not an officially supported FSR 4 target.

Therefore:
- Do not label a Qualcomm QNN/HTP model or a custom neural upscaler as "FSR 4".
- Do not enable an FSR 4 menu entry merely because an NPU or Vulkan is present.
- An actual FSR 4 integration must verify the AMD runtime/API, supported GPU architecture, required Vulkan/DX12 capability, and presence/version/hash of the corresponding model/runtime assets before exposing the feature.
- On unsupported hardware, keep the feature unavailable and retain the existing Vulkan upscalers / SnapFrame path. Any Qualcomm NPU reconstruction should be a separately named backend with its own model provenance, license, runtime compatibility and performance validation.

## Validation matrix

| Path | Required checks |
| --- | --- |
| X11 | Thermal status/headroom, CPU frame work duration, Vulkan GPU timestamps, generated frame delivery, target FPS vs panel refresh |
| Wayland | Same checks, plus compositor tuning propagation, acquire/submit/present counters and WSI timing |
| FSR 4 | Official AMD runtime/API + supported AMD hardware + model/runtime assets; otherwise report unsupported |
| Qualcomm NPU | Separate backend only; probe QNN/HTP availability and model metadata independently of FSR 4 |

## Build and device validation

A successful Android APK build validates compilation and packaging only. X11 and Wayland behavior, NPU delegate availability, and thermal adaptation require runtime tests on the target device. In particular, do not claim FSR 4 or NPU execution without a positive runtime probe and an inference result produced by the intended backend.
