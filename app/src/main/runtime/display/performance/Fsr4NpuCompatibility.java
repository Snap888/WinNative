package com.winlator.cmod.runtime.display.performance;

import android.content.Context;
import android.os.Build;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Conservative FSR4 gate. AMD's official FSR Upscaling 4 runtime is GPU/driver gated for AMD
 * Radeon hardware; QNN availability alone does not turn an AMD model into a Qualcomm NPU model.
 */
public final class Fsr4NpuCompatibility {
    private static final String MODEL_DIR = "fsr4-npu";
    private Fsr4NpuCompatibility() {}

    public static final class Report {
        public final String soc, modelPath, reason;
        public final boolean qualcommNpuFamily, qnnRuntimePresent, modelPresent,
                modelManifestValid, amdRuntimeHardwareSupported;
        Report(String soc, boolean qnnFamily, boolean qnn, boolean model, boolean manifest,
               boolean amd, String path, String reason) {
            this.soc=soc; qualcommNpuFamily=qnnFamily; qnnRuntimePresent=qnn;
            modelPresent=model; modelManifestValid=manifest; amdRuntimeHardwareSupported=amd;
            modelPath=path; this.reason=reason;
        }
        public boolean canEnableFsr4Npu() {
            return amdRuntimeHardwareSupported && modelPresent && modelManifestValid;
        }
        public String toLogString() {
            return "FSR4-NPU capability: soc=" + soc + " QualcommNPU=" + qualcommNpuFamily
                    + " QNNRuntime=" + qnnRuntimePresent + " model=" + modelPresent
                    + " manifest=" + modelManifestValid + " AMDHardware=" + amdRuntimeHardwareSupported
                    + " enabled=" + canEnableFsr4Npu() + " reason=" + reason;
        }
    }

    public static Report inspect(Context context) {
        String soc = Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null ? Build.SOC_MODEL.trim() : "";
        String maker = (Build.MANUFACTURER == null ? "" : Build.MANUFACTURER).toLowerCase(Locale.ROOT);
        boolean qualcomm = maker.contains("qualcomm") || soc.toUpperCase(Locale.ROOT).startsWith("SM");
        File lib = new File(context.getApplicationInfo().nativeLibraryDir);
        boolean qnn = new File(lib, "libQnnHtp.so").isFile() && new File(lib, "libQnnSystem.so").isFile();
        File dir = new File(context.getFilesDir(), MODEL_DIR);
        File model = new File(dir, "fsr4_qnn.bin");
        File manifest = new File(dir, "manifest.json");
        boolean modelPresent = model.isFile() && model.length() > 0;
        boolean manifestValid = false;
        if (modelPresent && manifest.isFile()) {
            try (FileInputStream in = new FileInputStream(manifest)) {
                byte[] bytes = new byte[(int)Math.min(manifest.length(), 64 * 1024)];
                int n = in.read(bytes);
                JSONObject json = new JSONObject(new String(bytes, 0, Math.max(0, n), java.nio.charset.StandardCharsets.UTF_8));
                String backend=json.optString("backend", ""), technology=json.optString("technology", "");
                String expectedSoc=json.optString("soc", ""), expectedSha=json.optString("sha256", "");
                manifestValid = "QNN_HTP".equalsIgnoreCase(backend) && "FSR4".equalsIgnoreCase(technology)
                        && !expectedSoc.isEmpty() && expectedSoc.equalsIgnoreCase(soc)
                        && !expectedSha.isEmpty() && expectedSha.equalsIgnoreCase(sha256(model));
            } catch (Throwable ignored) { manifestValid = false; }
        }
        // Snapdragon/Adreno is not in AMD's supported FSR4 hardware list. Diagnostic-only
        // until AMD publishes a supported mobile runtime or a separately licensed QNN port exists.
        boolean amdSupported = maker.contains("amd") && !qualcomm;
        String reason = amdSupported ? "AMD runtime requires official signed SDK libraries"
                : "Snapdragon/Adreno is not an AMD FSR4 supported GPU; no official FSR4 QNN backend/model";
        if (!qnn) reason += "; QNN HTP runtime libraries missing";
        if (!modelPresent) reason += "; fsr4-npu/fsr4_qnn.bin missing";
        if (!manifestValid) reason += "; model manifest/SOC/SHA-256 validation failed";
        return new Report(soc, qualcomm, qnn, modelPresent, manifestValid, amdSupported,
                model.getAbsolutePath(), reason);
    }

    private static String sha256(File file) throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        try (FileInputStream in=new FileInputStream(file)) {
            byte[] buffer=new byte[65536]; int read;
            while ((read=in.read(buffer))!=-1) digest.update(buffer,0,read);
        }
        StringBuilder out=new StringBuilder();
        for (byte b:digest.digest()) out.append(String.format(Locale.ROOT,"%02x",b & 0xff));
        return out.toString();
    }
}
