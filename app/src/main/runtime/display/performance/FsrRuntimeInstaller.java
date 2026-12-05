package com.winlator.cmod.runtime.display.performance;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;
import com.winlator.cmod.runtime.display.environment.ImageFs;
import com.winlator.cmod.runtime.wine.EnvVars;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Installs the opt-in game-facing FSR API bridge and Vulkan layer into an ImageFs/Wine prefix. */
public final class FsrRuntimeInstaller {
    private static final String TAG = "WinNative-FSR";
    private static final String LAYER_NAME = "VK_LAYER_WINLATOR_fsr4_npu";
    private static final String LAYER_SO = "libVkLayer_winlator_fsr4_npu.so";
    private static final String[] BRIDGE_DLLS = {
        "amd_fidelityfx_vk.dll", "amd_fidelityfx_dx12.dll",
        "amd_fidelityfx_upscaler_vk.dll", "amd_fidelityfx_upscaler_dx12.dll",
        "amd_fidelityfx_loader_dx12.dll", "ffx_fsr3upscaler_x64.dll", "ffx_fsr2_api_x64.dll"
    };

    private FsrRuntimeInstaller() {}

    /**
     * Enables the native FSR API bridge when a backend or explicit precision preference is selected.
     * FSR 3.1 GPU is the safe default on Adreno 740; FSR 4 Lite GPU needs a separately supplied
     * AMD shader/weight pack and safely falls back to FSR 3.1 when that pack is absent.
     */
    public static boolean configure(Context context, ImageFs imageFs, String winePrefix, EnvVars env) {
        String backend = env.get("WINLATOR_FSR4_BACKEND").trim().toLowerCase(java.util.Locale.ROOT);
        String precision = env.get("WINLATOR_FSR4_PRECISION").trim().toLowerCase(java.util.Locale.ROOT);
        if (!"fp16".equals(precision) && !"int8_gpu".equals(precision) && !"int8_npu".equals(precision)) precision = "auto";
        // A precision override is an explicit request to use the NeuralScale layer even if the
        // backend selector was left Off. The native layer resolves the request and its fallbacks.
        if ((backend.isEmpty() || "off".equals(backend)) && !"auto".equals(precision)) backend = "auto";
        if (backend.isEmpty() || "off".equals(backend)) return false;

        File nativeLayer = new File(context.getApplicationInfo().nativeLibraryDir, LAYER_SO);
        if (!nativeLayer.isFile()) {
            Log.w(TAG, "FSR layer is not packaged; skipping installation: " + nativeLayer);
            return false;
        }

        File libDir = imageFs.getLibDir();
        File installedLayer = new File(libDir, LAYER_SO);
        File manifest = new File(imageFs.getShareDir(), "vulkan/implicit_layer.d/" + LAYER_NAME + ".json");
        try {
            libDir.mkdirs();
            copyFile(nativeLayer, installedLayer);
            installedLayer.setExecutable(true, false);
            manifest.getParentFile().mkdirs();
            String json = "{\n"
                + "  \"file_format_version\": \"1.0.0\",\n"
                + "  \"layer\": {\n"
                + "    \"name\": \"" + LAYER_NAME + "\",\n"
                + "    \"type\": \"GLOBAL\",\n"
                + "    \"library_path\": \"" + installedLayer.getAbsolutePath() + "\",\n"
                + "    \"api_version\": \"1.3.275\",\n"
                + "    \"implementation_version\": \"1\",\n"
                + "    \"description\": \"WinNative FSR 3.1 / FSR 4 upscaling layer\",\n"
                + "    \"disable_environment\": { \"WINLATOR_FSR4_DISABLE_LAYER\": \"1\" }\n"
                + "  }\n}\n";
            Files.write(manifest.toPath(), json.getBytes(StandardCharsets.UTF_8));

            File prefix = new File(winePrefix);
            File sys32 = new File(prefix, "drive_c/windows/system32");
            sys32.mkdirs();
            AssetManager assets = context.getAssets();
            for (String dll : BRIDGE_DLLS) {
                File destination = new File(sys32, dll);
                File backup = new File(sys32, dll + ".winnative-original");
                if (destination.isFile() && !backup.exists()) copyFile(destination, backup);
                copyAsset(assets, "fsr4_bridge/" + dll, destination);
            }

            File runtimeDir = new File(context.getFilesDir(), "fsr4");
            runtimeDir.mkdirs();
            File externalPack = context.getExternalFilesDir(null) != null
                    ? new File(context.getExternalFilesDir(null), "fsr4_npu") : null;
            if (externalPack != null && externalPack.isDirectory()) {
                copyRuntimePack(externalPack, runtimeDir);
            }
            env.put("WINLATOR_FSR4_DIR", runtimeDir.getAbsolutePath());
            env.put("WINLATOR_FSR4_BACKEND", backend);
            env.put("WINLATOR_FSR4_PRECISION", precision);
            if (!env.has("WINLATOR_FSR4_SHARPNESS")) env.put("WINLATOR_FSR4_SHARPNESS", "55");
            appendPathEnv(env, "VK_LAYER_PATH", new File(imageFs.getShareDir(), "vulkan/implicit_layer.d").getAbsolutePath());
            appendPathEnv(env, "VK_INSTANCE_LAYERS", LAYER_NAME);
            appendDllOverrides(env, "amd_fidelityfx_vk=b,n;amd_fidelityfx_dx12=b,n;ffx_fsr3upscaler_x64=b,n;ffx_fsr2_api_x64=b,n");
            Log.i(TAG, "Installed FSR bridge: backend=" + backend + " layer=" + installedLayer);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Unable to install FSR bridge", e);
            return false;
        }
    }

    private static void copyAsset(AssetManager assets, String name, File target) throws IOException {
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        File temporary = new File(parent, target.getName() + ".tmp");
        try (InputStream input = assets.open(name); FileOutputStream output = new FileOutputStream(temporary)) {
            byte[] buffer = new byte[32768];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
        if (!temporary.renameTo(target)) {
            temporary.delete();
            throw new IOException("Unable to replace " + target);
        }
    }

    private static void copyFile(File source, File target) throws IOException {
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    private static void copyRuntimePack(File source, File destination) throws IOException {
        File[] children = source.listFiles();
        if (children == null) return;
        for (File child : children) {
            File target = new File(destination, child.getName());
            if (child.isDirectory()) {
                target.mkdirs();
                copyRuntimePack(child, target);
            } else {
                String name = child.getName().toLowerCase(java.util.Locale.ROOT);
                if (!(name.endsWith(".spv") || name.endsWith(".bin") || name.endsWith(".wpack"))) continue;
                copyFile(child, target);
            }
        }
    }

    private static void appendPathEnv(EnvVars env, String key, String value) {
        String current = env.get(key);
        for (String item : current.split(":")) if (item.equals(value)) return;
        env.put(key, current.isEmpty() ? value : current + ":" + value);
    }

    private static void appendDllOverrides(EnvVars env, String additions) {
        String current = env.get("WINEDLLOVERRIDES");
        env.put("WINEDLLOVERRIDES", current.isEmpty() ? additions : current + ";" + additions);
    }
}
