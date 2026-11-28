# FSR4 QNN/HTP integration status

This build adds native QNN provider discovery and an SM8550 / HTP v73 model gate.

- Snapdragon 8 Gen 2 is SM8550 / HTP v73.
- HTP v81 context binaries from BananaNative PR #703 are not accepted.
- The app expects fsr4_sr_v73.bin and fsr4_mlfg_v73.bin in files/fsr4-npu/.
- manifest.json must specify backend=QNN_HTP, technology=FSR4, soc=SM8550, htp_arch=73,
  both model filenames, and their SHA-256 digests.
- libfsr4qnn.so discovers libQnnHtp.so and libQnnSystem.so dynamically.

No proprietary QAIRT libraries or model binaries are redistributed. This is the QNN runtime
discovery/compatibility stage, not yet the FSR4 inference implementation. FSR4 remains disabled
unless both compatible v73 contexts and a matching manifest are present. Vulkan AHardwareBuffer
sharing, QNN graph import/execution, and the SR/ML-FG render passes still require integration
and device validation before inference can be enabled.