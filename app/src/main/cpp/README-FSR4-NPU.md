# WinNative INT8 / FP16 compute policy

## What is actually INT8 today

- **FSR 4.1.2 Lite — Adreno GPU:** an INT8 DP4a Vulkan path. It is the relevant INT8 candidate for Adreno 740, provided the required Vulkan integer-dot-product features and the FSR4 Lite asset pack are available.
- **FSR 4.1.2 Lite — Hexagon NPU:** an INT8 QNN/HTP path. The imported NPU graph and DSP skeleton support in this integration targets HTP v79/v81 (Snapdragon 8 Elite generations), not HTP v73 (Snapdragon 8 Gen 2).
- **FSR 4.1.1 Full:** deprecated/disabled in the dispatcher because of temporal ghosting; it must not be selected as a production path.
- **FSR 3.1, SGSR2, SnapFrame/WFG frame generation and the regular Vulkan post-effects:** these are not interchangeable INT8 neural graphs. Their current shaders/algorithms do not have compatible quantized model packs. Keep their existing floating-point paths until a validated quantized implementation exists.

## Runtime setting

`WINLATOR_FSR4_PRECISION` accepts:

- `auto`: preserve the selected backend and Smart Auto policy.
- `fp16`: select the FSR 3.1 floating-point GPU path. This is a path preference, not a forced cast of every shader operation to 16-bit; individual shaders retain their declared formats.
- `int8_gpu`: select FSR 4.1.2 Lite GPU DP4a INT8.
- `int8_npu`: request FSR 4.1.2 Lite NPU INT8. If the SoC is not in the supported HTP v79/v81 list, the dispatcher tries the GPU DP4a INT8 path instead.

If the selected backend, Vulkan feature set, or model assets are unavailable, the dispatcher falls back to FSR 3.1 GPU/blit rather than pretending INT8 is active. Check the Vulkan layer log for the selected backend and fallback reason.

## Why other stages are not forcibly quantized

Depth, motion vectors, temporal history, optical-flow frame generation, color conversion and final sharpening are not standalone neural inference models. Quantizing their working buffers or replacing FP16 shader arithmetic with integer arithmetic without redesigning the algorithms can introduce ghosting, flicker, banding and motion-vector errors. Neural SR, denoising, texture enhancement, HDR inference and neural frame generation can use INT8 only when their own calibrated INT8 model, tensor scales/zero-points, operator coverage and backend execution path are supplied and validated.

No Qualcomm proprietary QNN runtime or AMD model weights are redistributed by this repository.