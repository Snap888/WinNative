package com.winlator.cmod.runtime.display.environment.components;

import android.app.Service;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.os.Process;
import android.util.Log;
import androidx.preference.PreferenceManager;
import com.winlator.cmod.runtime.compat.box64.Box64Preset;
import com.winlator.cmod.runtime.compat.box64.Box64PresetManager;
import com.winlator.cmod.runtime.compat.fexcore.FEXCorePreset;
import com.winlator.cmod.runtime.compat.fexcore.FEXCorePresetManager;
import com.winlator.cmod.runtime.audio.directaudio.DirectAudioDriver;
import com.winlator.cmod.runtime.container.Container;
import com.winlator.cmod.runtime.container.Shortcut;
import com.winlator.cmod.runtime.content.ContentProfile;
import com.winlator.cmod.runtime.content.ContentsManager;
import com.winlator.cmod.runtime.display.connector.UnixSocketConfig;
import com.winlator.cmod.runtime.display.ui.MangoHudView;
import com.winlator.cmod.runtime.display.environment.EnvironmentComponent;
import com.winlator.cmod.runtime.display.environment.ImageFs;
import com.winlator.cmod.runtime.display.wayland.WineWaylandSupport;
import com.winlator.cmod.runtime.input.controls.FakeInputWriter;
import com.winlator.cmod.runtime.input.controls.GamepadIdentityStore;
import com.winlator.cmod.runtime.system.GPUInformation;
import com.winlator.cmod.runtime.system.LogManager;
import com.winlator.cmod.runtime.system.ProcessHelper;
import com.winlator.cmod.runtime.wine.EnvVars;
import com.winlator.cmod.runtime.wine.WineInfo;
import com.winlator.cmod.runtime.wine.WineRegistryEditor;
import com.winlator.cmod.shared.io.FileUtils;
import com.winlator.cmod.shared.util.Callback;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

public class GuestProgramLauncherComponent extends EnvironmentComponent {
  private static final String TAG = "GuestLauncher";
  private static final String DEPENDENCY_LOG_TAG = "CurlDeps";
  private static final long DEPENDENCY_CHECK_TIMEOUT_MS = 1500L;
  private static final Object lock = new Object();
  private static final AtomicBoolean dependencyCheckScheduled = new AtomicBoolean(false);
  private String guestExecutable;
  private int pid = -1;
  private int launchGeneration = 0;
  private String[] bindingPaths;
  private EnvVars envVars;
  private WineInfo wineInfo;
  private String box64Preset = Box64Preset.PERFORMANCE;
  private String fexcorePreset = FEXCorePreset.PERFORMANCE_TSO;
  private Callback<Integer> terminationCallback;
  private final ContentsManager contentsManager;
  private final ContentProfile wineProfile;
  private Container container;
  private final Shortcut shortcut;
  private File workingDir;
  private Runnable preUnpackCallback;
  private boolean fexUnixLibsActive = false;
  private boolean cross86Arm64ecPreflightFailed = false;
  private boolean cross86Arm64ecActive = false;
  private boolean cross86Wow64PreflightFailed = false;
  private boolean cross86Wow64Active = false;
  private boolean cross86CacheServiceReady = false;

  // The session runs through winewayland.drv into the embedded compositor instead of the X server.
  private boolean waylandMode = false;

  public void setWaylandMode(boolean waylandMode) {
    this.waylandMode = waylandMode;
  }

  public boolean isWaylandMode() {
    return waylandMode;
  }

  private static final String GUEST_WAYLAND_LIB_DIR = "wayland-x86_64";

  /** Directory holding the compositor's wayland-0 socket; the compositor and the guest share it. */
  public static File getWaylandRuntimeDir(Context context) {
    return new File(context.getFilesDir(), ".wayland-rt");
  }

  /**
   * Brings a stale prefix up to date before the session starts, with no display driver attached.
   *
   * Wine's ntdll runs {@code wineboot --init} from the session's first process when the prefix's
   * .update-timestamp no longer matches the layer's wine.inf. That blocks explorer before main()
   * while wineboot installs wine.inf, and wineboot's wait dialog needs a desktop that does not
   * exist yet, so win32u spawns its own explorer for it. Doing the update here keeps it off the
   * session's critical path. Wine Mono's download prompt is switched off for this step only.
   */
  private void updatePrefixBeforeSession(EnvVars guestEnv, String wineLauncher, String explicitUpdateCommand, File rootDir, ImageFs imageFs) {
    // The eager prefix migration must run with the previously working ARM64EC module.
    // Running wineboot through a just-enabled Cross86 frontend can deadlock before the
    // game session is created; switch only for this pre-session maintenance window.
    boolean restoreCross86AfterUpdate = false;
    boolean restoreCross86Wow64AfterUpdate = false;
    File prefixRegistry = new File(rootDir, ImageFs.WINEPREFIX + "/system.reg");
    try {
    if (cross86Arm64ecActive) {
      String previousModule = container.getExtra("cross86PreviousModule", "");
      if (!previousModule.isEmpty()) {
        try (WineRegistryEditor registry = new WineRegistryEditor(prefixRegistry)) {
          restoreCross86AfterUpdate = true;
          if (CROSS86_BACKUP_ABSENT.equals(previousModule)) {
            registry.removeValue(CROSS86_REGISTRY_KEY, null);
          } else {
            registry.setStringValue(CROSS86_REGISTRY_KEY, null, previousModule);
          }
          Log.i(TAG, "Cross86 ARM64EC: temporarily selected previous Wine emulator for prefix update: " + previousModule);
        } catch (Throwable error) {
          Log.e(TAG, "Cross86 ARM64EC: cannot switch to previous emulator for prefix update; aborting launch", error);
          cross86Arm64ecPreflightFailed = true;
          return;
        }
      } else {
        Log.w(TAG, "Cross86 ARM64EC: previous emulator journal missing; skipping eager prefix update");
        return;
      }
    }
    if (cross86Wow64Active) {
      String previousWow64Module = container.getExtra("cross86PreviousWow64Module", "");
      if (previousWow64Module.isEmpty()) {
        Log.w(TAG, "Cross86 WoW64: previous x86 emulator journal missing; skipping eager prefix update");
        return;
      }
      try (WineRegistryEditor registry = new WineRegistryEditor(prefixRegistry)) {
        restoreCross86Wow64AfterUpdate = true;
        if (CROSS86_BACKUP_ABSENT.equals(previousWow64Module)) {
          registry.removeValue(CROSS86_WOW64_REGISTRY_KEY, null);
        } else {
          registry.setStringValue(CROSS86_WOW64_REGISTRY_KEY, null, previousWow64Module);
        }
        Log.i(TAG, "Cross86 WoW64: temporarily selected previous x86 emulator for prefix update");
      } catch (Throwable error) {
        Log.e(TAG, "Cross86 WoW64: cannot switch to previous emulator for prefix update; aborting launch", error);
        cross86Wow64PreflightFailed = true;
        return;
      }
    }
      File wineInf = new File(imageFs.getWinePath(), "share/wine/wine.inf");
      File stamp = new File(rootDir, ImageFs.WINEPREFIX + "/.update-timestamp");
      if (!wineInf.isFile()) return;
      long infMtime = wineInf.lastModified() / 1000L;
      String current = stamp.isFile() ? FileUtils.readString(stamp) : "";
      if (current == null) current = "";
      current = current.trim();
      if (current.startsWith("disable")) return;
      int digits = 0;
      while (digits < current.length() && Character.isDigit(current.charAt(digits))) digits++;
      if (digits > 0) {
        try {
          if (Long.parseLong(current.substring(0, digits)) == infMtime) return;
        } catch (NumberFormatException ignored) {
        }
      }

      EnvVars env = new EnvVars();
      env.putAll(guestEnv);
      if (waylandMode) {
        env.remove("WAYLAND_DISPLAY");
        env.remove("XDG_RUNTIME_DIR");
        env.remove("DISPLAY");
      }
      env.put("WINEDLLOVERRIDES", withMscoreeDisabled(env.get("WINEDLLOVERRIDES")));
      Log.i(TAG, "prefix update: .update-timestamp \"" + current + "\" != wine.inf mtime " + infMtime
              + "; updating the prefix before the " + (waylandMode ? "Wayland" : "X11") + " session");
      long started = System.currentTimeMillis();
      if (explicitUpdateCommand != null && explicitUpdateCommand.isEmpty()) {
        Log.w(TAG, "Cross86: wineboot.exe not found; skipping eager prefix update and leaving first-boot update to Wine");
        return;
      }
      String updateCommand = explicitUpdateCommand != null ? explicitUpdateCommand : wineLauncher + " wineboot -h";
      ProcessHelper.exec(updateCommand, env.toStringArray(), rootDir);
      long deadline = started + 180_000;
      while (System.currentTimeMillis() < deadline) {
        String stamped = stamp.isFile() ? FileUtils.readString(stamp) : "";
        if (stamped != null && stamped.trim().startsWith(String.valueOf(infMtime))) break;
        try {
          Thread.sleep(200);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
      deadline = System.currentTimeMillis() + 30_000;
      while (!ProcessHelper.listRunningWineProcesses().isEmpty() && System.currentTimeMillis() < deadline) {
        try {
          Thread.sleep(200);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
      if (!ProcessHelper.listRunningWineProcesses().isEmpty()) {
        Log.w(TAG, "prefix update: wine processes still alive; terminating them");
        ProcessHelper.terminateAllWineProcesses();
      }
      Log.i(TAG, "prefix update: finished in " + (System.currentTimeMillis() - started) + " ms");
    } catch (Throwable t) {
      Log.w(TAG, "prefix update: the step before the session failed; launching anyway", t);
    } finally {
      if (restoreCross86AfterUpdate) {
        try (WineRegistryEditor registry = new WineRegistryEditor(prefixRegistry)) {
          registry.setStringValue(CROSS86_REGISTRY_KEY, null, CROSS86_DLL_NAME);
          String selected = registry.getStringValue(CROSS86_REGISTRY_KEY, null, null);
          if (!CROSS86_DLL_NAME.equalsIgnoreCase(selected)) {
            throw new IOException("Cross86 ARM64EC registry override was not restored after prefix update");
          }
          Log.i(TAG, "Cross86 ARM64EC: restored Cross86 module after prefix update");
        } catch (Throwable error) {
          Log.e(TAG, "Cross86 ARM64EC: failed to restore module after prefix update; refusing unsafe launch", error);
          cross86Arm64ecPreflightFailed = true;
        }
      }
      if (restoreCross86Wow64AfterUpdate) {
        try (WineRegistryEditor registry = new WineRegistryEditor(prefixRegistry)) {
          registry.setStringValue(CROSS86_WOW64_REGISTRY_KEY, null, CROSS86_WOW64_DLL_NAME);
          String selected = registry.getStringValue(CROSS86_WOW64_REGISTRY_KEY, null, null);
          if (!CROSS86_WOW64_DLL_NAME.equalsIgnoreCase(selected)) {
            throw new IOException("Cross86 WoW64 registry override was not restored after prefix update");
          }
          Log.i(TAG, "Cross86 WoW64: restored x86 module after prefix update");
        } catch (Throwable error) {
          Log.e(TAG, "Cross86 WoW64: failed to restore x86 module after prefix update; refusing unsafe launch", error);
          cross86Wow64PreflightFailed = true;
        }
      }
    }
  }

  /** A WINEDLLOVERRIDES value with mscoree disabled appended, so Wine Mono never prompts. */
  static String withMscoreeDisabled(String overrides) {
    String value = overrides == null ? "" : overrides.trim();
    while (value.endsWith(";")) value = value.substring(0, value.length() - 1).trim();
    return value.isEmpty() ? "mscoree=d" : value + ";mscoree=d";
  }

  /**
   * The compositor hands wl_keyboard clients the xkb keymap from this directory, and Wine only
   * connects once wayland-0 exists; the socket is bound on the compositor thread, so the guest
   * launch waits for it briefly instead of racing it.
   */
  private void prepareWaylandRuntime() {
    Context context = environment.getContext();
    File runtimeDir = getWaylandRuntimeDir(context);
    if (!runtimeDir.isDirectory() && !runtimeDir.mkdirs()) {
      Log.e(TAG, "wayland: cannot create " + runtimeDir);
      return;
    }
    File keymap = new File(runtimeDir, "keymap.xkb");
    if (!keymap.isFile()) {
      File tmp = new File(runtimeDir, "keymap.xkb.part");
      try (InputStream in = context.getAssets().open("wayland/keymap.xkb")) {
        java.nio.file.Files.copy(in, tmp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        if (!tmp.renameTo(keymap)) tmp.delete();
      } catch (IOException e) {
        Log.e(TAG, "wayland: keymap extract failed", e);
        tmp.delete();
      }
    }
    String winePath = environment.getImageFs().getWinePath();
    if (!WineWaylandSupport.writeManifests(new File(winePath))) {
      Log.w(TAG, "wayland: no Turnip manifests written under " + winePath);
    }
    File socket = new File(runtimeDir, "wayland-0");
    long deadline = System.currentTimeMillis() + 8000;
    while (!socket.exists() && System.currentTimeMillis() < deadline) {
      try {
        Thread.sleep(25);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    if (!socket.exists()) Log.w(TAG, "wayland: " + socket + " not present after 8 s; Wine may not find the compositor");
  }

  /**
   * Points Wine at the compositor's socket. winewayland.so's Wayland client libraries ship inside
   * the Proton with unversioned sonames, so the Proton's lib dir is put ahead of the image
   * libraries; their own dependencies still resolve from the image.
   *
   * An x86_64 Proton cannot fall back on the image for those dependencies, whose copies there are
   * aarch64, so it vendors its own in {@link #GUEST_WAYLAND_LIB_DIR}. That directory is kept off
   * LD_LIBRARY_PATH and given to Box64 alone: some of its sonames (libc++_shared.so, libz.so.1)
   * are also needed by the native box64 binary, which refuses to start if it links the x86_64 one.
   */
  private static void applyWaylandEnv(Context context, ImageFs imageFs, EnvVars envVars, String imageLibPath) {
    envVars.remove("DISPLAY");
    envVars.put("WAYLAND_DISPLAY", "wayland-0");
    envVars.put("XDG_RUNTIME_DIR", getWaylandRuntimeDir(context).getPath());
    String wineLibPath = imageFs.getWinePath() + "/lib";
    envVars.put("LD_LIBRARY_PATH", wineLibPath + ":" + imageLibPath);

    File guestDeps = new File(wineLibPath, GUEST_WAYLAND_LIB_DIR);
    if (guestDeps.isDirectory()) {
      String current = envVars.get("BOX64_LD_LIBRARY_PATH");
      envVars.put(
          "BOX64_LD_LIBRARY_PATH",
          current == null || current.isEmpty()
              ? guestDeps.getPath()
              : guestDeps.getPath() + ":" + current);
    }
  }

  public static File ensureImageFsNativeLibrary(
      Context context, ImageFs imageFs, String libraryName) {
    File destFile = new File(imageFs.getLibDir(), libraryName);
    String nativeLibDir = context.getApplicationInfo().nativeLibraryDir;
    File sourceFile = new File(nativeLibDir, libraryName);

    long apkInstalledAt = new File(context.getApplicationInfo().sourceDir).lastModified();
    boolean destIsStale =
        destFile.exists()
            && (destFile.length() != sourceFile.length()
                || destFile.lastModified() < apkInstalledAt);

    if (sourceFile.exists() && (!destFile.exists() || destIsStale)) {
      Log.d(
          "GuestLauncher",
          "Copying "
              + libraryName
              + " from nativeLibDir to imagefs (dest exists="
              + destFile.exists()
              + ")");
      try {
        FileUtils.copy(sourceFile, destFile);
        Log.d(
            "GuestLauncher",
            "Successfully copied " + libraryName + " to " + destFile.getAbsolutePath());
      } catch (Exception e) {
        Log.e("GuestLauncher", "Failed to copy " + libraryName, e);
      }
    } else if (!destFile.exists()) {
      Log.d(
          "GuestLauncher",
          "Extracting " + libraryName + " from APK (not found in nativeLibDir or imagefs)");
      try (java.util.zip.ZipFile apk =
          new java.util.zip.ZipFile(context.getApplicationInfo().sourceDir)) {
        String abi = android.os.Build.SUPPORTED_ABIS[0];
        String entryName = "lib/" + abi + "/" + libraryName;
        java.util.zip.ZipEntry entry = apk.getEntry(entryName);
        if (entry != null) {
          try (InputStream is = apk.getInputStream(entry);
              java.io.FileOutputStream fos = new java.io.FileOutputStream(destFile)) {
            byte[] buf = new byte[8192];
            int len;
            while ((len = is.read(buf)) != -1) {
              fos.write(buf, 0, len);
            }
          }
          destFile.setExecutable(true, false);
          Log.d(
              "GuestLauncher",
              "Successfully extracted "
                  + libraryName
                  + " from APK to "
                  + destFile.getAbsolutePath());
        } else {
          Log.w("GuestLauncher", libraryName + " not found in APK at " + entryName);
        }
      } catch (Exception e) {
        Log.e("GuestLauncher", "Failed to extract " + libraryName, e);
      }
    } else {
      Log.d(
          "GuestLauncher",
          libraryName
              + " already exists at "
              + destFile.getAbsolutePath()
              + " (size="
              + destFile.length()
              + ")");
    }

    boolean result = destFile.exists();
    if (!result) {
      Log.e(
          "GuestLauncher",
          libraryName + " is NOT available after ensure - this will cause issues!");
    }
    return result ? destFile : null;
  }

  public void setWorkingDir(File workingDir) {
    this.workingDir = workingDir;
  }

  public void setWineInfo(WineInfo wineInfo) {
    this.wineInfo = wineInfo;
  }

  public WineInfo getWineInfo() {
    return this.wineInfo;
  }

  public Container getContainer() {
    return this.container;
  }

  public void setContainer(Container container) {
    this.container = container;
  }

  public String execShellCommand(String command) {
    return execShellCommand(command, true);
  }

  public String execShellCommand(String command, boolean includeStderr) {
    if (environment == null || command == null) return "";

    // Several installer flows use shell-style "&&". Runtime.exec does not invoke a
    // shell, so execute each command explicitly and in order instead of passing
    // the operator as a literal Wine argument.
    if (command.contains(" && ")) {
      StringBuilder sequenceOutput = new StringBuilder();
      for (String part : command.split("\\s+&&\\s+")) {
        String result = execShellCommand(part.trim(), includeStderr);
        if (result != null && !result.isEmpty()) sequenceOutput.append(result);
      }
      return sequenceOutput.toString();
    }

    Context context = environment.getContext();
    ImageFs imageFs = ImageFs.find(context);
    File rootDir = imageFs.getRootDir();
    StringBuilder output = new StringBuilder();

    // Clone the instance envVars by copying the map directly. Using
    // new EnvVars(this.envVars.toString()) would fail because toString() joins
    // with spaces and putAll(String) splits on spaces, destroying values that
    // contain spaces (e.g., driver paths like "Turnip MTR v3.2.2-p Axxx/").
    EnvVars envVars = new EnvVars();
    if (this.envVars != null) {
      envVars.putAll(this.envVars);
    }

    envVars.put("HOME", imageFs.home_path);
    envVars.put("USER", ImageFs.USER);
    envVars.put("TMPDIR", imageFs.getRootDir().getPath() + "/tmp");
    envVars.put("DISPLAY", ":0");

    String winePath =
        wineProfile == null
            ? imageFs.getWinePath() + "/bin"
            : ContentsManager.getSourceFile(context, wineProfile, wineProfile.wineBinPath)
                .getAbsolutePath();
    envVars.put(
        "PATH",
        winePath
            + ":"
            + imageFs.getRootDir().getPath()
            + "/usr/bin:"
            + imageFs.getRootDir().getPath()
            + "/usr/local/bin");
    envVars.put("LD_LIBRARY_PATH", imageFs.getRootDir().getPath() + "/usr/lib");
    envVars.put(
        "BOX64_LD_LIBRARY_PATH", imageFs.getRootDir().getPath() + "/usr/lib/x86_64-linux-gnu");
    // After the two library paths above, which would otherwise drop the Proton's own lib dir.
    if (waylandMode)
      applyWaylandEnv(context, imageFs, envVars, imageFs.getRootDir().getPath() + "/usr/lib");
    envVars.put(
        "ANDROID_SYSVSHM_SERVER",
        imageFs.getRootDir().getPath() + UnixSocketConfig.SYSVSHM_SERVER_PATH);
    envVars.put("FONTCONFIG_PATH", imageFs.getRootDir().getPath() + "/usr/etc/fonts");
    // Env vars required for shell commands under the Bionic program launcher
    envVars.put("WINE_NO_DUPLICATE_EXPLORER", "1");
    envVars.put("PREFIX", imageFs.getRootDir().getPath() + "/usr");
    envVars.put("WINE_DISABLE_FULLSCREEN_HACK", "1");
    envVars.put("SteamGameId", "0");

    File libDir = imageFs.getLibDir();
    File sysvshm64 = ensureImageFsNativeLibrary(context, imageFs, "libandroid-sysvshm.so");
    File libredirect64 = new File(libDir, "libredirect.so");
    Log.d(
        "GuestLauncher",
        "execShellCommand LD_PRELOAD setup: sysvshm="
            + (sysvshm64 != null)
            + " libredirect="
            + libredirect64.exists());
    if ((sysvshm64 != null && sysvshm64.exists()) || libredirect64.exists()) {
      StringBuilder ldPreload = new StringBuilder();
      if (libredirect64.exists()) ldPreload.append(libredirect64.getPath());
      if (sysvshm64 != null && sysvshm64.exists()) {
        if (ldPreload.length() > 0) ldPreload.append(" ");
        ldPreload.append(sysvshm64.getPath());
      }
      envVars.put("LD_PRELOAD", ldPreload.toString());
      Log.d("GuestLauncher", "execShellCommand LD_PRELOAD=" + ldPreload.toString());
    }
    if (!"1".equals(envVars.get("PROTON_NO_ESYNC"))) envVars.put("WINEESYNC_WINLATOR", "1");
    mergeExternalEnvVars(
        envVars,
        envVars.get("LD_PRELOAD"),
        envVars.get("FAKE_EVDEV_DIR"),
        envVars.get("FAKE_EVDEV_MEMFD_PATHS"),
        envVars.get("FAKE_UDEV_DATA_DIR"));
    FEXCorePresetManager.normalizeSmcChecksEnvVars(envVars, this.envVars);
    if (isCross86LinuxSelected()
        && !prepareCross86LinuxEnvironment(envVars, rootDir, new File(winePath).getParentFile(), new File(winePath))) {
      return "Cross86 Linux rootfs is missing x86-64 runtime libraries; Box64 fallback is disabled.";
    }

    // ARM64EC Wine is native ARM64 and is called directly. For x86-64 Proton,
    // the selected backend (Cross86 or Box64) wraps the guest command below.
    String finalCommand;
    if (wineInfo != null && wineInfo.isArm64EC()) {
      // Resolve bare "wine" or "wineserver" to full path under the Wine bin directory
      if (command.startsWith("wine ") || command.equals("wine")) {
        finalCommand = winePath + "/wine" + command.substring(4);
      } else if (command.startsWith("wineserver ") || command.equals("wineserver")) {
        finalCommand = winePath + "/wineserver" + command.substring(10);
      } else {
        finalCommand = command;
      }
    } else if (isCross86LinuxSelected()) {
      File cross86Loader = ensureCross86LinuxLoader(context, rootDir);
      if (cross86Loader == null) return "Cross86 Linux selected but loader is unavailable; Box64 fallback is disabled.";
      finalCommand = buildCross86WineCommand(cross86Loader, new File(winePath), command);
      if (finalCommand == null) return "Cross86 could not resolve a native x86-64 Wine executable for command: " + command;
    } else {
      String box64Path = rootDir.getPath() + "/usr/bin/box64";
      if (!new File(box64Path).exists()) box64Path = rootDir.getPath() + "/usr/local/bin/box64";
      finalCommand = box64Path + " " + command;
    }
    try {
      Log.d(TAG, "Shell command is " + finalCommand);
      final java.lang.Process process =
          Runtime.getRuntime()
              .exec(
                  ProcessHelper.splitCommand(finalCommand),
                  envVars.toStringArray(),
                  workingDir != null ? workingDir : imageFs.getRootDir());

      // stderr MUST be drained concurrently with stdout. Wine emits a steady
      // stream of `fixme:`/`err:` lines; if nothing reads stderr, the kernel
      // pipe buffer (64 KiB) fills and the child blocks forever on its next
      // stderr write — even if we're only interested in stdout. Sequential
      // "drain stdout, then stderr" deadlocks the same way, just less often.
      final boolean captureStderr = includeStderr;
      Thread stderrPump =
          new Thread(
              () -> {
                try (BufferedReader er =
                    new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
                  String l;
                  while ((l = er.readLine()) != null) {
                    if (captureStderr) {
                      synchronized (output) {
                        output.append(l).append('\n');
                      }
                    }
                  }
                } catch (IOException ignored) {
                  // child closed stderr or we were interrupted — both are fine
                }
              },
              "execShellCommand-stderr-pump");
      stderrPump.setDaemon(true);
      stderrPump.start();

      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(process.getInputStream()))) {
        String line;
        while ((line = reader.readLine()) != null) {
          synchronized (output) {
            output.append(line).append('\n');
          }
        }
      }
      process.waitFor();
      // Stderr pump exits on its own when the child closes its stderr fd
      // (which happens at process exit). Give it a brief grace period to
      // append any tail lines before we return.
      stderrPump.join(200);
    } catch (Exception e) {
      output.append("Error: ").append(e.getMessage());
    }

    return output.toString().trim();
  }

  private void extractBox64Files() {
    ImageFs imageFs = environment.getImageFs();

    // Use the configured runtime version; legacy containers may only have the app default.
    String box64Version = container.getBox64Version();
    if (box64Version == null) box64Version = "";

    if (shortcut != null) box64Version = shortcut.getSettingExtra("box64Version", box64Version);

    Log.i(
        TAG,
        "Launch runtime selected: Box64 version=" + box64Version);

    File rootDir = imageFs.getRootDir();
    boolean box64Missing = !new File(rootDir, "usr/bin/box64").exists();

    if (box64Missing || !box64Version.equals(container.getExtra("box64Version"))) {
      if (box64Version.isEmpty()) {
        Log.w(TAG, "No Box64 version selected; skipping content extraction");
      } else {
        ContentProfile profile = contentsManager.getProfileByEntryName("box64-" + box64Version);
        if (profile != null) {
          Log.i(
              TAG,
              "Loading Box64 content profile: version=" + box64Version);
          contentsManager.applyContent(profile);
        } else {
          Log.w(
              TAG,
              "Box64 content profile not installed; no bundled Box64 archive will be loaded: version="
                  + box64Version);
        }
      }
      container.putExtra("box64Version", box64Version);
      container.saveData();
    } else {
      Log.i(
          TAG,
          "Box64 already loaded for launch: version=" + box64Version);
    }

    // Set execute permissions for box64 just in case
    File box64File = new File(rootDir, "usr/bin/box64");
    if (box64File.exists()) {
      FileUtils.chmod(box64File, 0755);
    }
  }

  private void extractEmulatorsDlls() {
    File rootDir = environment.getImageFs().getRootDir();
    File system32dir = new File(rootDir + "/home/xuser/.wine/drive_c/windows/system32");
    boolean containerDataChanged = false;

    String emulator = container.getEmulator();
    String emulator64 = container.getEmulator64();
    String wowbox64Version = container.getBox64Version();
    String fexcoreVersion = container.getFEXCoreVersion();

    // Use configured runtime versions; legacy containers may only have app defaults.
    if (emulator == null) emulator = "";
    if (emulator64 == null) emulator64 = "";
    if (wowbox64Version == null) wowbox64Version = "";
    if (fexcoreVersion == null) fexcoreVersion = "";

    boolean unixLibsPref = container.isUseUnixLibs();
    if (shortcut != null) {
      emulator = shortcut.getSettingExtra("emulator", emulator);
      emulator64 = shortcut.getSettingExtra("emulator64", emulator64);
      wowbox64Version = shortcut.getSettingExtra("box64Version", wowbox64Version);
      fexcoreVersion = shortcut.getSettingExtra("fexcoreVersion", fexcoreVersion);
      unixLibsPref = "1".equals(shortcut.getSettingExtra("useUnixLibs", unixLibsPref ? "1" : "0"));
    }

    boolean usesWowbox64 = emulator.equalsIgnoreCase("wowbox64");
    boolean usesFexcore =
        emulator.equalsIgnoreCase("fexcore")
            || emulator64.equalsIgnoreCase("fexcore")
            || !usesWowbox64;

    fexUnixLibsActive =
        usesFexcore && unixLibsPref && contentsManager.fexcoreVersionHasUnixLibs(fexcoreVersion);

    Log.i(
        TAG,
        "Launch runtime selected: emulator="
            + emulator
            + " emulator64="
            + emulator64
            + " WowBox64 version="
            + wowbox64Version
            + " FEXCore version="
            + fexcoreVersion);

    // Check if critical FEXCore DLLs actually exist on disk (they may be missing even if version
    // matches)
    boolean fexcoreDllsMissing =
        !new File(system32dir, "libwow64fex.dll").exists()
            || !new File(system32dir, "libarm64ecfex.dll").exists();
    boolean wowbox64DllMissing = !new File(system32dir, "wowbox64.dll").exists();

    if (usesFexcore && fexcoreDllsMissing) {
      Log.w(
          TAG,
          "FEXCore DLLs missing from system32 (libwow64fex.dll or libarm64ecfex.dll), forcing re-extraction");
    }
    if (usesWowbox64 && wowbox64DllMissing) {
      Log.w(
          TAG,
          "wowbox64.dll missing from system32, forcing re-extraction");
    }

    if (usesWowbox64
        && (wowbox64DllMissing || !wowbox64Version.equals(container.getExtra("box64Version")))) {
      if (wowbox64Version.isEmpty()) {
        Log.w(TAG, "No WowBox64 version selected; skipping content extraction");
      } else {
        ContentProfile profile = contentsManager.getProfileByEntryName("wowbox64-" + wowbox64Version);
        if (profile != null) {
          Log.i(
              TAG,
              "Loading WowBox64 content profile: version=" + wowbox64Version);
          contentsManager.applyContent(profile);
        } else {
          Log.w(
              TAG,
              "WowBox64 content profile not installed; no bundled WowBox64 archive will be loaded: version="
                  + wowbox64Version);
        }
      }
      container.putExtra("box64Version", wowbox64Version);
      containerDataChanged = true;
    } else if (usesWowbox64) {
      Log.i(
          TAG,
          "WowBox64 already loaded for launch: version=" + wowbox64Version);
    }

    if (usesFexcore) {
      ContentProfile profile =
          fexcoreVersion.isEmpty() ? null : contentsManager.getProfileByEntryName("fexcore-" + fexcoreVersion);
      String wantMode = fexUnixLibsActive ? "unixlibs" : "dll";
      boolean modeChanged = !wantMode.equals(container.getExtra("fexcoreMode"));
      boolean versionChanged = !fexcoreVersion.equals(container.getExtra("fexcoreVersion"));
      boolean needsExtraction =
          versionChanged || modeChanged || (!fexUnixLibsActive && fexcoreDllsMissing);

      if (needsExtraction) {
        if (fexcoreVersion.isEmpty()) {
          Log.w(TAG, "No FEXCore version selected; skipping content extraction");
        } else if (profile != null) {
          Log.i(
              TAG,
              "Loading FEXCore content profile: version=" + fexcoreVersion + " mode=" + wantMode);
          contentsManager.applyContent(profile);
          if (!fexUnixLibsActive) contentsManager.removeAppliedUnixLibs(profile);
        } else {
          Log.w(
              TAG,
              "FEXCore content profile not installed; no bundled FEXCore archive will be loaded: version="
                  + fexcoreVersion);
        }
        container.putExtra("fexcoreVersion", fexcoreVersion);
        container.putExtra("fexcoreMode", wantMode);
        containerDataChanged = true;
      } else {
        Log.i(
            TAG,
            "FEXCore already loaded for launch: version=" + fexcoreVersion + " mode=" + wantMode);
      }

      if (profile != null) {
        File wineUnixDir = new File(environment.getImageFs().getWinePath(), "lib/wine/aarch64-unix");
        if (fexUnixLibsActive) contentsManager.copyUnixLibsToDir(profile, wineUnixDir);
        else contentsManager.deleteUnixLibsFromDir(profile, wineUnixDir);
      }
    }

    // Resolve the ARM64EC 64-bit backend per shortcut. The registry override is
    // prefix-scoped, so it is applied immediately before this Wine session starts.
    // FEXCore remains provisioned above for the independent 32-bit WoW64 path.
    boolean arm64ecWine = wineInfo != null && wineInfo.isArm64EC();
    boolean storedCross86Requested = "1".equals(container.getExtra("cross86Enabled"));
    boolean cross86Requested = arm64ecWine && storedCross86Requested;
    boolean cross86Wow64Requested = arm64ecWine && "1".equals(container.getExtra("cross86Wow64Enabled"));
    if (shortcut != null && arm64ecWine) {
      // Explicit per-game choices must not be masked by use_container_defaults.
      cross86Requested = "1".equals(shortcut.getExtra("cross86Enabled", cross86Requested ? "1" : "0"));
      cross86Wow64Requested = "1".equals(shortcut.getExtra("cross86Wow64Enabled", cross86Wow64Requested ? "1" : "0"));
    } else if (!arm64ecWine && (storedCross86Requested || cross86Wow64Requested)) {
      Log.w(TAG, "Ignoring stale ARM64EC Cross86 settings for a non-ARM64EC Wine runtime");
    }
    boolean cross86StateWasApplied = "1".equals(container.getExtra("cross86Applied"))
        || !container.getExtra("cross86PreviousModule", "").isEmpty();
    boolean cross86Prepared = configureCross86Backend(system32dir, cross86Requested);
    boolean cross86StateStillApplied = "1".equals(container.getExtra("cross86Applied"))
        || !container.getExtra("cross86PreviousModule", "").isEmpty();
    cross86Arm64ecActive = cross86Requested && cross86Prepared;
    cross86Arm64ecPreflightFailed = (cross86Requested && !cross86Prepared)
        || (!cross86Requested && cross86StateWasApplied && cross86StateStillApplied);
    boolean cross86Wow64StateWasApplied = "1".equals(container.getExtra("cross86Wow64Applied"))
        || !container.getExtra("cross86PreviousWow64Module", "").isEmpty();
    boolean cross86Wow64Prepared = configureCross86Wow64Backend(system32dir, cross86Wow64Requested);
    boolean cross86Wow64StateStillApplied = "1".equals(container.getExtra("cross86Wow64Applied"))
        || !container.getExtra("cross86PreviousWow64Module", "").isEmpty();
    cross86Wow64Active = cross86Wow64Requested && cross86Wow64Prepared;
    cross86Wow64PreflightFailed = (cross86Wow64Requested && !cross86Wow64Prepared)
        || (!cross86Wow64Requested && cross86Wow64StateWasApplied && cross86Wow64StateStillApplied);
    boolean cross86LinuxRequested = isCross86LinuxSelected();
    File cross86LinuxLoader = cross86LinuxRequested
        ? ensureCross86LinuxLoader(environment.getContext(), environment.getImageFs().getRootDir())
        : null;
    MangoHudView.setCross86Diagnostics(cross86Requested, cross86Prepared, cross86Wow64Requested, cross86Wow64Prepared);
    MangoHudView.setCross86LinuxDiagnostics(cross86LinuxRequested, cross86LinuxLoader != null);
    Log.i(TAG, "Cross86 diagnostics: arm64ecRequested=" + cross86Requested
        + " arm64ecPrepared=" + cross86Prepared
        + " wow64Requested=" + cross86Wow64Requested
        + " wow64Prepared=" + cross86Wow64Prepared
        + " linuxRequested=" + cross86LinuxRequested
        + " linuxLoaderPrepared=" + (cross86LinuxLoader != null)
        + " loader=UNKNOWN translation=UNKNOWN");
    if (cross86Prepared || cross86Wow64Prepared) containerDataChanged = true;
    if (containerDataChanged) container.saveData();
  }

  private static final String CROSS86_DLL_NAME = "cross86-arm64ec.dll";
  private static final String CROSS86_WOW64_DLL_NAME = "cross86-wow64.dll";
  private static final String CROSS86_CACHE_SERVICE_NAME = "cross86-cache-service.exe";
  private static final String CROSS86_REGISTRY_KEY = "Software\\Microsoft\\Wow64\\amd64";
  private static final String CROSS86_WOW64_REGISTRY_KEY = "Software\\Microsoft\\Wow64\\x86";
  private static final String CROSS86_BACKUP_ABSENT = "__WINNATIVE_ABSENT__";

  /**
   * Replace a staged Cross86 payload without deleting the last known-good copy first.
   * A backup left by process death is restored on the next attempt.
   */
  private static void replaceCross86Asset(File staged, File destination) throws IOException {
    File backup = new File(destination.getParentFile(), destination.getName() + ".bak");
    if (backup.exists()) {
      if (!destination.exists()) {
        if (!backup.renameTo(destination)) {
          throw new IOException("Unable to recover previous Cross86 payload: " + destination);
        }
      } else if (!backup.delete()) {
        throw new IOException("Unable to remove stale Cross86 payload backup: " + backup);
      }
    }
    boolean hadPrevious = destination.exists();
    if (hadPrevious && !destination.renameTo(backup)) {
      throw new IOException("Unable to stage previous Cross86 payload: " + destination);
    }
    if (!staged.renameTo(destination)) {
      if (hadPrevious && !backup.renameTo(destination)) {
        throw new IOException("Cross86 payload replacement failed and previous copy could not be restored: " + destination);
      }
      throw new IOException("Unable to atomically install Cross86 payload: " + destination);
    }
    if (hadPrevious && backup.exists() && !backup.delete()) {
      Log.w(TAG, "Installed Cross86 payload but could not remove backup: " + backup);
    }
  }

  private boolean configureCross86Wow64Backend(File system32dir, boolean requested) {
    boolean applied = "1".equals(container.getExtra("cross86Wow64Applied"));
    String savedPrevious = container.getExtra("cross86PreviousWow64Module", "");
    if (applied && savedPrevious.isEmpty()) {
      Log.e(TAG, "Cross86 WoW64 was previously applied but its rollback journal is missing");
      return false;
    }
    File prefixDir = new File(environment.getImageFs().getRootDir(), "home/xuser/.wine");
    File registryFile = new File(prefixDir, "system.reg");
    if (!requested) {
      if (!applied && savedPrevious.isEmpty()) return false;
      return restoreCross86Wow64Registry(registryFile);
    }
    File dll = new File(system32dir, CROSS86_WOW64_DLL_NAME);
    try {
      String expectedHash;
      try (BufferedReader reader = new BufferedReader(new InputStreamReader(
          environment.getContext().getAssets().open("cross86/" + CROSS86_WOW64_DLL_NAME + ".sha256"),
          java.nio.charset.StandardCharsets.US_ASCII))) {
        expectedHash = reader.readLine();
      }
      if (expectedHash == null || !expectedHash.trim().matches("(?i)[0-9a-f]{64}"))
        throw new IOException("Invalid Cross86 WoW64 SHA-256 manifest");
      expectedHash = expectedHash.trim().toLowerCase(java.util.Locale.ROOT);
      if (!dll.isFile() || !expectedHash.equals(sha256(dll))) {
        if (!system32dir.isDirectory() && !system32dir.mkdirs())
          throw new IOException("Unable to create Wine system32 directory for Cross86 WoW64");
        File staged = new File(system32dir, CROSS86_WOW64_DLL_NAME + ".part");
        staged.delete();
        try (InputStream input = environment.getContext().getAssets().open("cross86/" + CROSS86_WOW64_DLL_NAME);
             java.io.FileOutputStream output = new java.io.FileOutputStream(staged)) {
          byte[] buffer = new byte[64 * 1024];
          int read;
          while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
          output.getFD().sync();
        }
        if (staged.length() < 64 * 1024 || !expectedHash.equals(sha256(staged))) {
          staged.delete();
          throw new IOException("Cross86 WoW64 DLL failed size/SHA-256 validation");
        }
        replaceCross86Asset(staged, dll);
      }
      if (!registryFile.isFile()) throw new IOException("Wine system.reg is missing; refusing to change x86 emulator selection");
      try (WineRegistryEditor registry = new WineRegistryEditor(registryFile)) {
        String previous = registry.getStringValue(CROSS86_WOW64_REGISTRY_KEY, null, null);
        if (!applied && savedPrevious.isEmpty()) {
          container.putExtra("cross86PreviousWow64Module", previous == null ? CROSS86_BACKUP_ABSENT : previous);
          container.saveData();
        }
        registry.setStringValue(CROSS86_WOW64_REGISTRY_KEY, null, CROSS86_WOW64_DLL_NAME);
        String selected = registry.getStringValue(CROSS86_WOW64_REGISTRY_KEY, null, null);
        if (!CROSS86_WOW64_DLL_NAME.equalsIgnoreCase(selected))
          throw new IOException("Wine registry did not retain the Cross86 x86 emulator override");
      }
      container.putExtra("cross86Wow64Applied", "1");
      Log.i(TAG, "Cross86 WoW64 backend enabled for 32-bit x86 processes: " + dll.getAbsolutePath());
      return true;
    } catch (Throwable error) {
      Log.e(TAG, "Cross86 WoW64 preflight failed; leaving previous x86 emulator selected", error);
      restoreCross86Wow64Registry(registryFile);
      return false;
    }
  }

  private boolean restoreCross86Wow64Registry(File registryFile) {
    String backup = container.getExtra("cross86PreviousWow64Module", "");
    boolean applied = "1".equals(container.getExtra("cross86Wow64Applied"));
    if (!applied && backup.isEmpty()) return false;
    if (!registryFile.isFile()) return false;
    try (WineRegistryEditor registry = new WineRegistryEditor(registryFile)) {
      if (backup.isEmpty() || CROSS86_BACKUP_ABSENT.equals(backup)) {
        registry.removeValue(CROSS86_WOW64_REGISTRY_KEY, null);
        if (registry.getStringValue(CROSS86_WOW64_REGISTRY_KEY, null, null) != null)
          throw new IOException("Previous x86 WoW64 emulator value was not removed");
      } else {
        registry.setStringValue(CROSS86_WOW64_REGISTRY_KEY, null, backup);
        String restored = registry.getStringValue(CROSS86_WOW64_REGISTRY_KEY, null, null);
        if (!backup.equalsIgnoreCase(restored))
          throw new IOException("Previous x86 WoW64 emulator value was not restored");
      }
    } catch (Throwable error) {
      Log.e(TAG, "Failed to restore previous x86 WoW64 emulator selection", error);
      return false;
    }
    container.putExtra("cross86Wow64Applied", null);
    container.putExtra("cross86PreviousWow64Module", null);
    container.saveData();
    Log.i(TAG, "Restored previous Wine x86 WoW64 emulator selection");
    return true;
  }

  private boolean configureCross86Backend(File system32dir, boolean requested) {
    boolean applied = "1".equals(container.getExtra("cross86Applied"));
    String savedPrevious = container.getExtra("cross86PreviousModule", "");
    File prefixDir = new File(environment.getImageFs().getRootDir(), "home/xuser/.wine");
    File registryFile = new File(prefixDir, "system.reg");

    if (!requested) {
      cross86CacheServiceReady = false;
      if (!applied && savedPrevious.isEmpty()) return false;
      return restoreCross86Registry(registryFile);
    }

    File dll = new File(system32dir, CROSS86_DLL_NAME);
    try {
      String expectedHash;
      try (java.io.BufferedReader reader = new java.io.BufferedReader(
          new java.io.InputStreamReader(
              environment.getContext().getAssets().open("cross86/cross86-arm64ec.dll.sha256"),
              java.nio.charset.StandardCharsets.US_ASCII))) {
        expectedHash = reader.readLine();
      }
      if (expectedHash == null || !expectedHash.trim().matches("(?i)[0-9a-f]{64}")) {
        throw new IOException("Invalid bundled cross86 SHA-256 manifest");
      }
      expectedHash = expectedHash.trim().toLowerCase(java.util.Locale.ROOT);

      if (!dll.isFile() || !expectedHash.equals(sha256(dll))) {
        if (!system32dir.isDirectory() && !system32dir.mkdirs()) {
          throw new IOException("Unable to create Wine system32 directory: " + system32dir);
        }
        File staged = new File(system32dir, CROSS86_DLL_NAME + ".part");
        staged.delete();
        try (InputStream input = environment.getContext().getAssets().open("cross86/cross86-arm64ec.dll");
             java.io.FileOutputStream output = new java.io.FileOutputStream(staged)) {
          byte[] buffer = new byte[64 * 1024];
          int read;
          while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
          output.getFD().sync();
        }
        if (staged.length() < 1024 * 1024 || !expectedHash.equals(sha256(staged))) {
          staged.delete();
          throw new IOException("Bundled cross86 DLL failed size/SHA-256 validation");
        }
        replaceCross86Asset(staged, dll);
      }

      // The frontend discovers this optional native ARM64 service beside its own DLL.
      // Without it translation still works, but the shared translated-code cache is unavailable.
      cross86CacheServiceReady = installCross86CacheService(system32dir);

      if (!registryFile.isFile()) {
        throw new IOException("Wine system.reg is missing; refusing to change ARM64EC module selection");
      }
      File ntdll = new File(system32dir, "ntdll.dll");
      String[] requiredExports = new String[] {
          "ProcessPendingCrossProcessEmulatorWork",
          "KiUserEmulationDispatcher",
          "__wine_unix_call_dispatcher_arm64ec"
      };
      for (String symbol : requiredExports) {
        if (!hasPeExport(ntdll, symbol)) {
          throw new IOException("Selected Proton ARM64EC runtime is not Cross86 ABI-compatible: ntdll.dll lacks export " + symbol);
        }
      }
      Log.i(TAG, "Cross86 ARM64EC runtime ABI gate passed: " + ntdll.getAbsolutePath());

      // Persist the rollback value before changing Wine's registry. If the process
      // dies between the registry write and the next save, the previous selection
      // is still recoverable on the next launch.
      try (WineRegistryEditor registry = new WineRegistryEditor(registryFile)) {
        String previous = registry.getStringValue(CROSS86_REGISTRY_KEY, null, null);
        if (!applied && savedPrevious.isEmpty()) {
          container.putExtra("cross86PreviousModule",
              previous == null ? CROSS86_BACKUP_ABSENT : previous);
          container.saveData();
        }
        registry.setStringValue(CROSS86_REGISTRY_KEY, null, CROSS86_DLL_NAME);
        String selected = registry.getStringValue(CROSS86_REGISTRY_KEY, null, null);
        if (!CROSS86_DLL_NAME.equalsIgnoreCase(selected)) {
          throw new IOException("Wine registry did not retain the cross86 module override");
        }
      }

      container.putExtra("cross86Applied", "1");
      Log.i(TAG, "Cross86 ARM64EC backend enabled; cacheService=" + (cross86CacheServiceReady ? "ready" : "unavailable")
          + "; 32-bit WoW64 remains on its configured backend");
      return true;
    } catch (Throwable error) {
      cross86CacheServiceReady = false;
      Log.e(TAG, "Cross86 preflight failed; leaving Wine's previous ARM64EC backend selected", error);
      // If this was a retry after a partial install, restore the journaled value.
      restoreCross86Registry(registryFile);
      return false;
    }
  }

  private boolean installCross86CacheService(File system32dir) {
    File service = new File(system32dir, CROSS86_CACHE_SERVICE_NAME);
    try {
      String expectedHash;
      try (BufferedReader reader = new BufferedReader(new InputStreamReader(
          environment.getContext().getAssets().open("cross86/" + CROSS86_CACHE_SERVICE_NAME + ".sha256"),
          java.nio.charset.StandardCharsets.US_ASCII))) {
        expectedHash = reader.readLine();
      }
      if (expectedHash == null || !expectedHash.trim().matches("(?i)[0-9a-f]{64}")) {
        throw new IOException("Invalid Cross86 cache-service SHA-256 manifest");
      }
      expectedHash = expectedHash.trim().toLowerCase(java.util.Locale.ROOT);
      if (!service.isFile() || !expectedHash.equals(sha256(service))) {
        if (!system32dir.isDirectory() && !system32dir.mkdirs()) {
          throw new IOException("Unable to create Wine system32 directory for Cross86 cache service");
        }
        File staged = new File(system32dir, CROSS86_CACHE_SERVICE_NAME + ".part");
        staged.delete();
        try (InputStream input = environment.getContext().getAssets().open("cross86/" + CROSS86_CACHE_SERVICE_NAME);
             java.io.FileOutputStream output = new java.io.FileOutputStream(staged)) {
          byte[] buffer = new byte[64 * 1024];
          int read;
          while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
          output.getFD().sync();
        }
        if (staged.length() < 64 * 1024 || !expectedHash.equals(sha256(staged))) {
          staged.delete();
          throw new IOException("Cross86 cache service failed size/SHA-256 validation");
        }
        replaceCross86Asset(staged, service);
      }
      FileUtils.chmod(service, 0755);
      Log.i(TAG, "Cross86 ARM64EC shared code-cache service ready: " + service.getAbsolutePath());
      return true;
    } catch (Throwable error) {
      Log.w(TAG, "Cross86 shared code-cache service unavailable; translation will continue without shared cache", error);
      return false;
    }
  }

  private boolean restoreCross86Registry(File registryFile) {
    String backup = container.getExtra("cross86PreviousModule", "");
    boolean applied = "1".equals(container.getExtra("cross86Applied"));
    if (!applied && backup.isEmpty()) return false;
    if (!registryFile.isFile()) {
      Log.w(TAG, "Cannot restore previous ARM64EC module: Wine system.reg is missing");
      return false;
    }
    try (WineRegistryEditor registry = new WineRegistryEditor(registryFile)) {
      if (backup.isEmpty() || CROSS86_BACKUP_ABSENT.equals(backup)) {
        registry.removeValue(CROSS86_REGISTRY_KEY, null);
      } else {
        registry.setStringValue(CROSS86_REGISTRY_KEY, null, backup);
      }
    } catch (Throwable error) {
      Log.e(TAG, "Failed to restore previous ARM64EC module selection", error);
      return false;
    }
    container.putExtra("cross86Applied", null);
    container.putExtra("cross86PreviousModule", null);
    container.saveData();
    Log.i(TAG, "Restored previous ARM64EC Wine module selection");
    return true;
  }

  /** Inspect named exports in the actual installed PE image, not only candidate source files. */
  private static boolean hasPeExport(File image, String expectedName) {
    if (image == null || !image.isFile()) return false;
    try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(image, "r")) {
      if (readPeU16(file, 0) != 0x5a4d) return false;
      long peOffset = readPeU32(file, 0x3c);
      if (peOffset > file.length() - 24) return false;
      if (readPeU32(file, peOffset) != 0x00004550) return false;
      int sectionCount = readPeU16(file, peOffset + 6);
      int optionalSize = readPeU16(file, peOffset + 20);
      long optionalOffset = peOffset + 24;
      if (optionalOffset > file.length() - optionalSize) return false;
      int magic = readPeU16(file, optionalOffset);
      long directoryOffset = magic == 0x20b ? 112 : magic == 0x10b ? 96 : -1;
      if (directoryOffset < 0 || optionalSize < directoryOffset + 8) return false;
      long exportRva = readPeU32(file, optionalOffset + directoryOffset);
      if (exportRva == 0) return false;
      long sectionTable = optionalOffset + optionalSize;
      long exportOffset = peRvaToOffset(file, sectionTable, sectionCount, exportRva);
      if (exportOffset < 0 || exportOffset + 40 > file.length()) return false;
      long nameCount = readPeU32(file, exportOffset + 24);
      long namesRva = readPeU32(file, exportOffset + 32);
      if (nameCount > 200000) return false;
      long namesOffset = peRvaToOffset(file, sectionTable, sectionCount, namesRva);
      if (namesOffset < 0 || namesOffset + nameCount * 4 > file.length()) return false;
      for (long i = 0; i < nameCount; i++) {
        long nameRva = readPeU32(file, namesOffset + i * 4);
        long nameOffset = peRvaToOffset(file, sectionTable, sectionCount, nameRva);
        if (nameOffset < 0 || nameOffset >= file.length()) continue;
        file.seek(nameOffset);
        StringBuilder name = new StringBuilder();
        for (int n = 0; n < 512 && file.getFilePointer() < file.length(); n++) {
          int value = file.read();
          if (value <= 0) break;
          name.append((char) value);
        }
        if (expectedName.contentEquals(name)) return true;
      }
    } catch (Throwable ignored) {
      return false;
    }
    return false;
  }

  /** PE/COFF fields are little-endian; RandomAccessFile's primitive readers are big-endian. */
  private static int readPeU16(java.io.RandomAccessFile file, long offset) throws IOException {
    file.seek(offset);
    int b0 = file.read();
    int b1 = file.read();
    if (b0 < 0 || b1 < 0) throw new java.io.EOFException("Truncated PE header");
    return b0 | (b1 << 8);
  }

  private static long readPeU32(java.io.RandomAccessFile file, long offset) throws IOException {
    file.seek(offset);
    long b0 = file.read();
    long b1 = file.read();
    long b2 = file.read();
    long b3 = file.read();
    if ((b0 | b1 | b2 | b3) < 0) throw new java.io.EOFException("Truncated PE header");
    return b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
  }

  private static long peRvaToOffset(java.io.RandomAccessFile file, long sectionTable,
      int sectionCount, long rva) throws IOException {
    if (sectionCount < 0 || sectionCount > 4096) return -1;
    for (int i = 0; i < sectionCount; i++) {
      long section = sectionTable + (long) i * 40;
      if (section > file.length() - 40) return -1;
      long virtualAddress = readPeU32(file, section + 12);
      long rawSize = readPeU32(file, section + 16);
      long rawPointer = readPeU32(file, section + 20);
      // An RVA in the zero-filled virtual tail has no corresponding file bytes.
      if (rva >= virtualAddress && rva - virtualAddress < rawSize) {
        long delta = rva - virtualAddress;
        if (rawPointer > file.length() || delta > file.length() - rawPointer) return -1;
        long offset = rawPointer + delta;
        return offset < file.length() ? offset : -1;
      }
    }
    return -1;
  }

  private static String sha256(File file) throws Exception {
    java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
    try (java.io.InputStream input = new java.io.FileInputStream(file)) {
      byte[] buffer = new byte[64 * 1024];
      int read;
      while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
    }
    StringBuilder result = new StringBuilder(64);
    for (byte value : digest.digest()) result.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
    return result.toString();
  }

  private static File ensureCross86LinuxLoader(Context context, File rootDir) {
    File binDir = new File(rootDir, "usr/bin");
    File loader = new File(binDir, "cross86-loader-linux");
    try {
      String expectedHash;
      try (java.io.BufferedReader reader = new java.io.BufferedReader(
          new java.io.InputStreamReader(
              context.getAssets().open("cross86/linux/loader-linux.sha256"),
              java.nio.charset.StandardCharsets.US_ASCII))) {
        expectedHash = reader.readLine();
      }
      if (expectedHash == null || !expectedHash.trim().matches("(?i)[0-9a-f]{64}")) {
        throw new IOException("Invalid Cross86 Linux loader SHA-256 manifest");
      }
      expectedHash = expectedHash.trim().toLowerCase(java.util.Locale.ROOT);
      if (!loader.isFile() || !expectedHash.equals(sha256(loader))) {
        if (!binDir.isDirectory() && !binDir.mkdirs()) {
          throw new IOException("Unable to create imagefs usr/bin for Cross86");
        }
        File staged = new File(binDir, "cross86-loader-linux.part");
        staged.delete();
        try (InputStream input = context.getAssets().open("cross86/linux/loader-linux");
             java.io.FileOutputStream output = new java.io.FileOutputStream(staged)) {
          byte[] buffer = new byte[64 * 1024];
          int read;
          while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
          output.getFD().sync();
        }
        if (staged.length() < 1024 || !expectedHash.equals(sha256(staged))) {
          staged.delete();
          throw new IOException("Cross86 Linux loader failed size/SHA-256 validation");
        }
        // Keep the last known-good loader recoverable if the process is interrupted
        // or the staged replacement cannot be renamed into place.
        replaceCross86Asset(staged, loader);
      }
      FileUtils.chmod(loader, 0755);
      Log.i(TAG, "Cross86 Linux loader ready: " + loader + " sha256=" + expectedHash);
      return loader;
    } catch (Throwable error) {
      Log.e(TAG, "Cross86 Linux loader preparation failed", error);
      return null;
    }
  }

  private boolean isCross86LinuxSelected() {
    // The Linux ELF loader is only for x86-64 Proton. ARM64EC uses the
    // separate Wine builtin DLL selection path and must never enter this branch.
    if (wineInfo != null && wineInfo.isArm64EC()) return false;
    String selected = container == null ? "" : container.getEmulator64();
    if (shortcut != null) selected = shortcut.getSettingExtra("emulator64", selected);
    return "cross86".equalsIgnoreCase(selected == null ? "" : selected.trim());
  }

  private static File resolveCross86WineBinary(File wineBinDir) {
    if (wineBinDir == null) return null;
    File wineRoot = wineBinDir.getParentFile();
    File[] candidates = new File[] {
        new File(wineBinDir, "wine64"),
        new File(wineBinDir, "wine"),
        new File(wineBinDir, "wine64-preloader"),
        new File(wineBinDir, "wine-preloader"),
        wineRoot == null ? null : new File(wineRoot, "lib/wine/x86_64-unix/wine64"),
        wineRoot == null ? null : new File(wineRoot, "lib64/wine/x86_64-unix/wine64"),
        wineRoot == null ? null : new File(wineRoot, "lib/wine/x86_64-unix/wine64-preloader"),
        wineRoot == null ? null : new File(wineRoot, "lib64/wine/x86_64-unix/wine64-preloader")
    };
    for (File candidate : candidates) {
      if (isX86_64Elf(candidate)) {
        FileUtils.chmod(candidate, 0755);
        Log.i(TAG, "Cross86 resolved native x86-64 Wine ELF: " + candidate.getAbsolutePath());
        return candidate;
      }
    }
    Log.e(TAG, "Cross86 could not find an x86-64 ELF Wine loader under " + wineBinDir.getAbsolutePath());
    return null;
  }

  private static File resolveCross86WineServer(File wineBinDir) {
    if (wineBinDir == null) return null;
    File wineRoot = wineBinDir.getParentFile();
    File[] candidates = new File[] {
        new File(wineBinDir, "wineserver"),
        wineRoot == null ? null : new File(wineRoot, "lib/wine/x86_64-unix/wineserver"),
        wineRoot == null ? null : new File(wineRoot, "lib64/wine/x86_64-unix/wineserver")
    };
    for (File candidate : candidates) {
      if (isX86_64Elf(candidate)) {
        FileUtils.chmod(candidate, 0755);
        return candidate;
      }
    }
    return null;
  }

  private static File resolveCross86WinebootExe(File wineBinDir) {
    if (wineBinDir == null) return null;
    File wineRoot = wineBinDir.getParentFile();
    File[] candidates = new File[] {
        wineRoot == null ? null : new File(wineRoot, "share/wine/wineboot.exe"),
        wineRoot == null ? null : new File(wineRoot, "share/wine/wineboot/wineboot.exe"),
        new File(wineBinDir, "wineboot.exe"),
        wineRoot == null ? null : new File(wineRoot, "lib/wine/wineboot.exe")
    };
    for (File candidate : candidates) {
      if (isPeImage(candidate)) return candidate;
    }
    return null;
  }

  private static boolean isPeImage(File file) {
    if (file == null || !file.isFile()) return false;
    try (java.io.RandomAccessFile input = new java.io.RandomAccessFile(file, "r")) {
      if (input.readUnsignedShort() != 0x5a4d) return false;
      input.seek(0x3c);
      long peOffset = Integer.toUnsignedLong(input.readInt());
      if (peOffset + 4 > input.length()) return false;
      input.seek(peOffset);
      if (input.readInt() != 0x00004550) return false;
      int machine = input.readUnsignedShort();
      return machine == 0x8664;
    } catch (IOException ignored) {
      return false;
    }
  }

  /** Convert Wine wrapper commands to the actual x86-64 ELF/PE payload before entering Cross86. */
  private static String buildCross86WineCommand(File loader, File wineBinDir, String command) {
    if (loader == null || command == null || command.trim().isEmpty()) return null;
    String trimmed = command.trim();
    int separator = trimmed.indexOf(' ');
    String first = separator < 0 ? trimmed : trimmed.substring(0, separator);
    String args = separator < 0 ? "" : trimmed.substring(separator);
    String basename = new File(first).getName().toLowerCase(java.util.Locale.ROOT);
    File wineBinary = null;
    if (basename.equals("wine") || basename.equals("wine64")) {
      wineBinary = resolveCross86WineBinary(wineBinDir);
      return wineBinary == null ? null : loader.getAbsolutePath() + " " + wineBinary.getAbsolutePath() + args;
    }
    if (basename.equals("wineboot")) {
      wineBinary = resolveCross86WineBinary(wineBinDir);
      File winebootExe = resolveCross86WinebootExe(wineBinDir);
      return wineBinary == null || winebootExe == null ? null
          : loader.getAbsolutePath() + " " + wineBinary.getAbsolutePath() + " " + winebootExe.getAbsolutePath() + args;
    }
    if (basename.equals("wineserver")) {
      File server = resolveCross86WineServer(wineBinDir);
      return server == null ? null : loader.getAbsolutePath() + " " + server.getAbsolutePath() + args;
    }
    File direct = new File(first);
    if (!direct.isFile()) direct = new File(wineBinDir, first);
    if (isX86_64Elf(direct)) {
      FileUtils.chmod(direct, 0755);
      return loader.getAbsolutePath() + " " + direct.getAbsolutePath() + args;
    }
    return loader.getAbsolutePath() + " " + trimmed;
  }

  /** Prepare the Linux guest environment consumed by Cross86's rootfs-aware path resolver. */
  private static boolean prepareCross86LinuxEnvironment(EnvVars envVars, File rootDir, File protonRoot, File wineBinDir) {
    String rootPath;
    try {
      rootPath = rootDir.getCanonicalPath();
    } catch (IOException ignored) {
      rootPath = rootDir.getAbsolutePath();
    }
    envVars.put("CROSS86_ROOTFS", rootPath);

    // The Cross86 frontend resolves the x86-64 interpreter through Debian-style multiarch
    // aliases (/usr/x86_64-linux-gnu/lib{,64}). WinNative's imagefs commonly stores the same
    // files under /usr/lib/x86_64-linux-gnu, so expose both layouts without copying libraries.
    try {
      File multiarchRoot = new File(rootDir, "usr/x86_64-linux-gnu");
      if (!multiarchRoot.isDirectory() && !multiarchRoot.mkdirs()) {
        Log.e(TAG, "Cross86 could not create x86-64 multiarch compatibility directory: " + multiarchRoot);
        return false;
      }
      File[] libraryCandidates = new File[] {
          new File(rootDir, "usr/lib/x86_64-linux-gnu"),
          new File(rootDir, "lib/x86_64-linux-gnu"),
          protonRoot == null ? null : new File(protonRoot, "lib"),
          protonRoot == null ? null : new File(protonRoot, "lib64")
      };
      ensureCross86MultiarchLink(new File(multiarchRoot, "lib"), multiarchRoot, libraryCandidates);
      ensureCross86MultiarchLink(new File(multiarchRoot, "lib64"), multiarchRoot, libraryCandidates);
    } catch (Exception error) {
      Log.e(TAG, "Cross86 could not prepare x86-64 multiarch library aliases", error);
      return false;
    }

    // Cross86 interprets absolute guest paths relative to CROSS86_ROOTFS. These must be Linux
    // guest paths, never Android host paths.
    java.util.ArrayList<String> paths = new java.util.ArrayList<>();
    addExistingGuestLibraryPath(paths, rootDir, new File(rootDir, "usr/lib/x86_64-linux-gnu"));
    addExistingGuestLibraryPath(paths, rootDir, new File(rootDir, "lib/x86_64-linux-gnu"));
    if (protonRoot != null) {
      addExistingGuestLibraryPath(paths, rootDir, new File(protonRoot, "lib"));
      addExistingGuestLibraryPath(paths, rootDir, new File(protonRoot, "lib64"));
      addExistingGuestLibraryPath(paths, rootDir, new File(protonRoot, "lib/x86_64-linux-gnu"));
      addExistingGuestLibraryPath(paths, rootDir, new File(protonRoot, "lib/wine/x86_64-unix"));
      addExistingGuestLibraryPath(paths, rootDir, new File(protonRoot, "lib64/wine/x86_64-unix"));
    }
    envVars.put("LD_LIBRARY_PATH", String.join(":", paths));

    // The 32-bit WoW64 path still belongs to Box64. Do not feed its AArch64 preload libraries
    // to the x86-64 guest loader; retain them only in BOX64_LD_PRELOAD.
    envVars.remove("WINELOADER");
    envVars.remove("WINESERVER");
    File wineBinary = resolveCross86WineBinary(wineBinDir);
    if (wineBinary != null) envVars.put("WINELOADER", toCross86GuestPath(rootDir, wineBinary));
    File wineServer = resolveCross86WineServer(wineBinDir);
    if (wineServer != null) envVars.put("WINESERVER", toCross86GuestPath(rootDir, wineServer));

    String preload = envVars.get("LD_PRELOAD");
    String guestPreload = toCross86GuestPreload(rootDir, filterPreloadForElfMachine(preload, 62));
    String box64Preload = filterPreloadForElfMachine(preload, 183);
    if (guestPreload.isEmpty()) envVars.remove("LD_PRELOAD");
    else envVars.put("LD_PRELOAD", guestPreload);
    if (!box64Preload.isEmpty()) {
      String existingBox64Preload = envVars.get("BOX64_LD_PRELOAD");
      envVars.put("BOX64_LD_PRELOAD", existingBox64Preload == null || existingBox64Preload.isEmpty()
          ? box64Preload : existingBox64Preload + ":" + box64Preload);
    }
    boolean librariesReady = !paths.isEmpty();
    if (!librariesReady) {
      Log.e(TAG, "Cross86 preflight failed: no x86-64 ELF libraries found in imagefs or Proton runtime");
    }
    Log.i(TAG, "Cross86 Linux launch environment: rootfs=" + rootPath
        + " libraryPath=" + envVars.get("LD_LIBRARY_PATH")
        + " wineLoader=" + envVars.get("WINELOADER")
        + " wineServer=" + envVars.get("WINESERVER")
        + " guestPreload=" + guestPreload
        + " box64Preload=" + envVars.get("BOX64_LD_PRELOAD")
        + " librariesReady=" + librariesReady);
    return librariesReady;
  }

  private static void ensureCross86MultiarchLink(File link, File linkDirectory, File[] candidates) throws Exception {
    if (link.exists() && link.isDirectory()) return;
    if (java.nio.file.Files.isSymbolicLink(link.toPath())) {
      if (link.exists()) return;
      java.nio.file.Files.deleteIfExists(link.toPath());
    } else if (link.exists()) {
      return;
    }
    for (File candidate : candidates) {
      if (candidate == null || !candidate.isDirectory() || !containsX86_64Elf(candidate)) continue;
      String relativeTarget = linkDirectory.toPath().relativize(candidate.toPath()).toString();
      android.system.Os.symlink(relativeTarget, link.getAbsolutePath());
      Log.i(TAG, "Cross86 multiarch alias " + link + " -> " + relativeTarget);
      return;
    }
  }

  private static void addExistingGuestLibraryPath(java.util.List<String> paths, File rootDir, File directory) {
    if (directory == null || !directory.isDirectory() || !containsX86_64Elf(directory)) return;
    String guestPath = toCross86GuestPath(rootDir, directory);
    if (!paths.contains(guestPath)) paths.add(guestPath);
  }

  private static String toCross86GuestPreload(File rootDir, String preload) {
    if (preload == null || preload.isEmpty()) return "";
    java.util.ArrayList<String> guestPaths = new java.util.ArrayList<>();
    for (String path : preload.split(":")) {
      if (path.isEmpty()) continue;
      String guestPath = toCross86GuestPath(rootDir, new File(path));
      if (!guestPaths.contains(guestPath)) guestPaths.add(guestPath);
    }
    return String.join(":", guestPaths);
  }

  private static String toCross86GuestPath(File rootDir, File file) {
    String root = rootDir.getAbsolutePath();
    String path = file.getAbsolutePath();
    if (path.startsWith(root + File.separator)) {
      return path.substring(root.length()).replace(File.separatorChar, '/');
    }
    return path;
  }

  private static void addExistingGuestLibraryPath(java.util.List<String> paths, File dir) {
    if (dir != null && dir.isDirectory() && containsX86_64Elf(dir)
        && !paths.contains(dir.getAbsolutePath())) paths.add(dir.getAbsolutePath());
  }

  private static boolean containsX86_64Elf(File directory) {
    File[] entries = directory.listFiles();
    if (entries == null) return false;
    int limit = Math.min(entries.length, 2048);
    for (int i = 0; i < limit; i++) {
      if (isX86_64Elf(entries[i])) return true;
    }
    return false;
  }

  private static String filterPreloadForElfMachine(String preload, int expectedMachine) {
    if (preload == null || preload.trim().isEmpty()) return "";
    java.util.ArrayList<String> accepted = new java.util.ArrayList<>();
    for (String candidate : preload.trim().split("[:\\s]+")) {
      if (candidate.isEmpty()) continue;
      if (isElfMachine(new File(candidate), expectedMachine)) accepted.add(candidate);
    }
    return String.join(":", accepted);
  }

  private static boolean isX86_64Elf(File file) {
    return isElfMachine(file, 62);
  }

  private static boolean isElfMachine(File file, int expectedMachine) {
    if (file == null || !file.isFile()) return false;
    try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
      byte[] h = new byte[20];
      if (input.read(h) != h.length) return false;
      int machine = (h[18] & 0xff) | ((h[19] & 0xff) << 8);
      return h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F'
          && h[4] == 2 && h[5] == 1 && machine == expectedMachine;
    } catch (IOException ignored) { return false; }
  }

  public GuestProgramLauncherComponent(
      ContentsManager contentsManager, ContentProfile wineProfile, Shortcut shortcut) {
    this.contentsManager = contentsManager;
    this.wineProfile = wineProfile;
    this.shortcut = shortcut;
  }

  private int getConfiguredControllerCount() {
    int numControllers = 1;
    if (shortcut != null) {
      try {
        numControllers = Integer.parseInt(shortcut.getExtra("numControllers", "1"));
      } catch (NumberFormatException e) {
        numControllers = 1;
      }
    }
    return Math.max(1, Math.min(numControllers, 4));
  }

  @Override
  public void start() {
    synchronized (lock) {
      long startTime = System.currentTimeMillis();
      if (wineInfo.isArm64EC()) {
        extractEmulatorsDlls();
      } else extractBox64Files();
      copyDefaultBox64RCFile();
      scheduleDependencyCheck();

      // Run Steamless DRM stripping if configured (must happen after box64 is ready
      // but before the game exe is launched)
      if (preUnpackCallback != null) {
        try {
          Log.d(TAG, "Running preUnpack callback (Steamless DRM stripping)");
          preUnpackCallback.run();
        } catch (Exception e) {
          Log.e(TAG, "preUnpack callback failed", e);
        }
      }

      if (waylandMode) prepareWaylandRuntime();
      launchGeneration++;
      pid = execGuestProgram();
      Log.d(
          TAG,
          "Guest process started with pid="
              + pid
              + " after launch prep "
              + (System.currentTimeMillis() - startTime)
              + "ms");
    }
  }

  private void scheduleDependencyCheck() {
    if (!dependencyCheckScheduled.compareAndSet(false, true)) return;

    Thread thread =
        new Thread(
            () -> Log.d(DEPENDENCY_LOG_TAG, checkDependencies()),
            "GuestDependencyCheck");
    thread.setDaemon(true);
    thread.start();
  }

  private void copyDefaultBox64RCFile() {
    Context context = environment.getContext();
    ImageFs imageFs = ImageFs.find(context);
    File rootDir = imageFs.getRootDir();
    String assetPath = "box86_64/default.box64rc";
    FileUtils.copy(context, assetPath, new File(rootDir, "/etc/config.box64rc"));
  }

  private String checkDependencies() {
    String curlPath = environment.getImageFs().getRootDir().getPath() + "/usr/lib/libXau.so";
    StringBuilder output = new StringBuilder("Checking Curl dependencies...\n");
    java.lang.Process process = null;
    Thread stdoutPump = null;
    Thread stderrPump = null;

    try {
      process = Runtime.getRuntime().exec(new String[] {"ldd", curlPath});
      stdoutPump = createDependencyPump(process.getInputStream(), output);
      stderrPump = createDependencyPump(process.getErrorStream(), output);

      stdoutPump.start();
      stderrPump.start();

      long deadline = System.currentTimeMillis() + DEPENDENCY_CHECK_TIMEOUT_MS;
      while (true) {
        try {
          int exitCode = process.exitValue();
          synchronized (output) {
            output.append("ldd exit code: ").append(exitCode).append("\n");
          }
          break;
        } catch (IllegalThreadStateException ignored) {
          if (System.currentTimeMillis() >= deadline) {
            synchronized (output) {
              output
                  .append("Timed out after ")
                  .append(DEPENDENCY_CHECK_TIMEOUT_MS)
                  .append("ms; skipping blocking dependency probe\n");
            }
            process.destroy();
            break;
          }

          try {
            Thread.sleep(50L);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            synchronized (output) {
              output.append("Dependency probe interrupted\n");
            }
            process.destroy();
            break;
          }
        }
      }
    } catch (Exception e) {
      output.append("Error running ldd: ").append(e.getMessage());
    } finally {
      joinDependencyPump(stdoutPump);
      joinDependencyPump(stderrPump);
    }

    return output.toString();
  }

  private Thread createDependencyPump(InputStream stream, StringBuilder output) {
    Thread pump =
        new Thread(
            () -> {
              try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream))) {
                String line;
                while ((line = reader.readLine()) != null) {
                  synchronized (output) {
                    output.append(line).append("\n");
                  }
                }
              } catch (IOException e) {
                synchronized (output) {
                  output.append("Error reading dependency output: ").append(e.getMessage()).append("\n");
                }
              }
            },
            "GuestDependencyPump");
    pump.setDaemon(true);
    return pump;
  }

  private void joinDependencyPump(Thread pump) {
    if (pump == null) return;
    try {
      pump.join(200L);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void stop() {
    synchronized (lock) {
      if (pid != -1) {
        Log.d(TAG, "Stopping guest process pid=" + pid);
        Process.killProcess(pid);
        pid = -1;
      } else {
        Log.d(TAG, "Stop requested with no tracked guest process");
      }
      dependencyCheckScheduled.set(false);
    }
  }

  public Callback<Integer> getTerminationCallback() {
    return terminationCallback;
  }

  public void setTerminationCallback(Callback<Integer> terminationCallback) {
    this.terminationCallback = terminationCallback;
  }

  public void setPreUnpack(Runnable callback) {
    this.preUnpackCallback = callback;
  }

  public String getGuestExecutable() {
    return guestExecutable;
  }

  public void setGuestExecutable(String guestExecutable) {
    this.guestExecutable = guestExecutable;
  }

  public String[] getBindingPaths() {
    return bindingPaths;
  }

  public void setBindingPaths(String[] bindingPaths) {
    this.bindingPaths = bindingPaths;
  }

  public EnvVars getEnvVars() {
    return envVars;
  }

  public void setEnvVars(EnvVars envVars) {
    this.envVars = envVars;
  }

  public String getBox64Preset() {
    return box64Preset;
  }

  public void setBox64Preset(String box64Preset) {
    this.box64Preset = box64Preset;
  }

  public void setFEXCorePreset(String fexcorePreset) {
    this.fexcorePreset = fexcorePreset;
  }

  private static String mergePreloadValue(String baseValue, String overrideValue) {
    if (overrideValue == null || overrideValue.isEmpty()) {
      return baseValue == null ? "" : baseValue;
    }
    if (baseValue == null || baseValue.isEmpty()) {
      return overrideValue;
    }
    if (overrideValue.equals(baseValue)) {
      return baseValue;
    }
    return baseValue + ":" + overrideValue;
  }

  private static String appendFirstExistingPreload(String ldPreload, File[] candidates) {
    for (File candidate : candidates) {
      if (candidate.exists()) {
        return mergePreloadValue(ldPreload, candidate.getAbsolutePath());
      }
    }
    return ldPreload;
  }

  private void mergeExternalEnvVars(
      EnvVars envVars,
      String protectedLdPreload,
      String protectedFakeEvdevDir,
      String protectedFakeEvdevMemfdPaths,
      String protectedFakeUdevDataDir) {
    if (this.envVars == null) {
      return;
    }

    if (this.envVars.has("MANGOHUD")) {
      this.envVars.remove("MANGOHUD");
    }

    if (this.envVars.has("MANGOHUD_CONFIG")) {
      this.envVars.remove("MANGOHUD_CONFIG");
    }

    String overrideLdPreload = this.envVars.get("LD_PRELOAD");
    String overrideFakeEvdevDir = this.envVars.get("FAKE_EVDEV_DIR");
    String overrideFakeEvdevMemfdPaths = this.envVars.get("FAKE_EVDEV_MEMFD_PATHS");
    String overrideFakeUdevDataDir = this.envVars.get("FAKE_UDEV_DATA_DIR");

    envVars.putAll(this.envVars);

    if (protectedLdPreload != null && !protectedLdPreload.isEmpty()) {
      envVars.put("LD_PRELOAD", mergePreloadValue(protectedLdPreload, overrideLdPreload));
    }

    if (protectedFakeEvdevDir != null && !protectedFakeEvdevDir.isEmpty()) {
      envVars.put("FAKE_EVDEV_DIR", protectedFakeEvdevDir);
    } else if (overrideFakeEvdevDir != null && !overrideFakeEvdevDir.isEmpty()) {
      envVars.put("FAKE_EVDEV_DIR", overrideFakeEvdevDir);
    }

    if (protectedFakeEvdevMemfdPaths != null && !protectedFakeEvdevMemfdPaths.isEmpty()) {
      envVars.put("FAKE_EVDEV_MEMFD_PATHS", protectedFakeEvdevMemfdPaths);
    } else if (overrideFakeEvdevMemfdPaths != null && !overrideFakeEvdevMemfdPaths.isEmpty()) {
      envVars.put("FAKE_EVDEV_MEMFD_PATHS", overrideFakeEvdevMemfdPaths);
    }

    if (protectedFakeUdevDataDir != null && !protectedFakeUdevDataDir.isEmpty()) {
      envVars.put("FAKE_UDEV_DATA_DIR", protectedFakeUdevDataDir);
    } else if (overrideFakeUdevDataDir != null && !overrideFakeUdevDataDir.isEmpty()) {
      envVars.put("FAKE_UDEV_DATA_DIR", overrideFakeUdevDataDir);
    }
  }

  private void prepareFakeInputUdevMetadata(ImageFs imageFs, File devInputDir, EnvVars envVars) {
    File rootDir = imageFs.getRootDir();
    File udevDataDir = new File(rootDir, "run/udev/data");
    if (!udevDataDir.exists() && !udevDataDir.mkdirs()) {
      Log.w("GuestLauncher", "Failed to create fake udev data directory: " + udevDataDir);
      return;
    }

    envVars.put("FAKE_UDEV_DATA_DIR", udevDataDir.getAbsolutePath());

    File byIdDir = new File(devInputDir, "by-id");
    if (!byIdDir.exists()) byIdDir.mkdirs();

    int numControllers = getConfiguredControllerCount();

    for (int slot = 0; slot < numControllers; slot++) {
      GamepadIdentityStore.configureSlot(slot, udevDataDir);

      File eventNode = new File(devInputDir, "event" + slot);
      if (!eventNode.exists()) {
        try {
          eventNode.createNewFile();
        } catch (Exception e) {
          Log.w("GuestLauncher", "Failed to create fake input node " + eventNode, e);
        }
      }

      File byIdLink = new File(byIdDir, "usb-WinNative_Generic_HID_Gamepad_" + slot + "-event-joystick");
      if (!byIdLink.exists()) {
        try {
          FileUtils.symlink("../event" + slot, byIdLink.getPath());
        } catch (Exception e) {
          Log.w("GuestLauncher", "Failed to create fake input by-id symlink " + byIdLink, e);
        }
      }
    }
  }

  private int execGuestProgram() {
    final int gen = launchGeneration;
    Context context = environment.getContext();
    ImageFs imageFs = environment.getImageFs();
    File rootDir = imageFs.getRootDir();

    // ARM64EC Cross86 changes prefix-scoped Wine builtin module selections. Never continue
    // silently with the previous emulator when the user explicitly requested Cross86.
    if (wineInfo != null && wineInfo.isArm64EC() && (cross86Arm64ecPreflightFailed || cross86Wow64PreflightFailed)) {
      Log.e(TAG, "ARM64EC Cross86 was requested but a DLL/registry preflight failed; refusing to launch with a silent emulator fallback"
          + " arm64ecFailed=" + cross86Arm64ecPreflightFailed + " wow64Failed=" + cross86Wow64PreflightFailed);
      return -1;
    }

    SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
    boolean emulatorLogs = preferences.getBoolean("enable_emulator_logs", false);
    boolean fexLogActive = wineInfo != null && wineInfo.isArm64EC() && !cross86Arm64ecActive
        && (container == null || !"wowbox64".equalsIgnoreCase(container.getEmulator()));
    boolean enableBox64Logs = emulatorLogs && !fexLogActive;
    boolean enableFexcoreLogs = emulatorLogs && fexLogActive;
    boolean openWithAndroidBrowser = preferences.getBoolean("open_with_android_browser", false);
    boolean shareAndroidClipboard = preferences.getBoolean("share_android_clipboard", false);

    if (openWithAndroidBrowser) envVars.put("WINE_OPEN_WITH_ANDROID_BROWSER", "1");
    if (shareAndroidClipboard) {
      envVars.put("WINE_FROM_ANDROID_CLIPBOARD", "1");
      envVars.put("WINE_TO_ANDROID_CLIPBOARD", "1");
    }

    EnvVars envVars = new EnvVars();

    addBox64EnvVars(envVars, enableBox64Logs);
    envVars.putAll(FEXCorePresetManager.getEnvVars(context, fexcorePreset));

    // Keep the optional shared-code cache disabled until its service lifecycle has
    // been validated on Android/Proton ARM64EC. A valid file hash only proves packaging,
    // not that the service can start and complete its handshake without blocking Wine.
    if (cross86Arm64ecActive) {
      envVars.put("CROSS86_SHARED_CODE_CACHE", "0");
      Log.i(TAG, "Cross86 ARM64EC shared code cache disabled pending on-device service validation"
          + "; servicePayload=" + (cross86CacheServiceReady ? "verified" : "unavailable"));
    }

    if ((cross86Arm64ecActive || cross86Wow64Active) && emulatorLogs) {
      // Capture Wine module-loader and exception diagnostics for the Cross86 builtin DLL.
      envVars.put("WINEDEBUG", "+loaddll,+seh,+tid");
    }

    if (enableFexcoreLogs) {
      // FEXCore is silent by default. Enable logging to stderr so its output is
      // captured by the in-game logs pane and the per-session fexcore_*.txt log.
      envVars.put("FEX_SILENTLOG", "0");
      envVars.put("FEX_OUTPUTLOG", "stderr");
    }

    String renderer = GPUInformation.getRenderer(null, null);

    if (renderer.contains("Mali")) envVars.put("BOX64_MMAP32", "0");

    if (envVars.get("BOX64_MMAP32").equals("1") && !wineInfo.isArm64EC()) {
      Log.d(TAG, "Disabling map memory placed");
      envVars.put("WRAPPER_DISABLE_PLACED", "1");
    }

    // Setting up essential environment variables for Wine
    envVars.put("HOME", imageFs.home_path);
    envVars.put("USER", ImageFs.USER);
    envVars.put("TMPDIR", rootDir.getPath() + "/usr/tmp");
    envVars.put("XDG_DATA_DIRS", rootDir.getPath() + "/usr/share");
    envVars.put("LD_LIBRARY_PATH", rootDir.getPath() + "/usr/lib" + ":" + "/system/lib64");
    envVars.put("XDG_CONFIG_DIRS", rootDir.getPath() + "/usr/etc/xdg");
    envVars.put("GST_PLUGIN_PATH", rootDir.getPath() + "/usr/lib/gstreamer-1.0");
    envVars.put("FONTCONFIG_PATH", rootDir.getPath() + "/usr/etc/fonts");
    envVars.put(
        "VK_LAYER_PATH",
        rootDir.getPath()
            + "/usr/share/vulkan/implicit_layer.d"
            + ":"
            + rootDir.getPath()
            + "/usr/share/vulkan/explicit_layer.d");
    envVars.put("WRAPPER_LAYER_PATH", rootDir.getPath() + "/usr/lib");
    envVars.put("WRAPPER_CACHE_PATH", rootDir.getPath() + "/usr/var/cache");
    envVars.put("WINE_NO_DUPLICATE_EXPLORER", "1");
    envVars.put("PREFIX", rootDir.getPath() + "/usr");
    envVars.put("DISPLAY", ":0");
    if (waylandMode) applyWaylandEnv(context, imageFs, envVars, rootDir.getPath() + "/usr/lib" + ":" + "/system/lib64");
    envVars.put("WINE_DISABLE_FULLSCREEN_HACK", "1");
    envVars.put("GST_PLUGIN_FEATURE_RANK", "ximagesink:3000");
    envVars.put(
        "ALSA_CONFIG_PATH",
        rootDir.getPath()
            + "/usr/share/alsa/alsa.conf"
            + ":"
            + rootDir.getPath()
            + "/usr/etc/alsa/conf.d/android_aserver.conf");
    envVars.put("ALSA_PLUGIN_DIR", rootDir.getPath() + "/usr/lib/alsa-lib");
    envVars.put("OPENSSL_CONF", rootDir.getPath() + "/usr/etc/tls/openssl.cnf");
    envVars.put("SSL_CERT_FILE", rootDir.getPath() + "/usr/etc/tls/cert.pem");
    envVars.put("SSL_CERT_DIR", rootDir.getPath() + "/usr/etc/tls/certs");
    envVars.put("WINE_X11FORCEGLX", "1");
    envVars.put("WINE_GST_NO_GL", "1");
    envVars.put("SteamGameId", "0");
    envVars.put("PROTON_AUDIO_CONVERT", "0");
    envVars.put("PROTON_VIDEO_CONVERT", "0");
    envVars.put("PROTON_DEMUX", "0");

    String winePath = imageFs.getWinePath() + "/bin";
    boolean cross86LinuxRequested = isCross86LinuxSelected();
    envVars.put("WINNATIVE_CROSS86_BACKEND", cross86Arm64ecActive && cross86Wow64Active ? "cross86-arm64ec+wow64"
        : cross86Arm64ecActive ? "cross86-arm64ec"
        : cross86Wow64Active ? "cross86-wow64"
        : cross86LinuxRequested ? "cross86-linux-x86_64"
        : wineInfo != null && wineInfo.isArm64EC() ? "fexcore-arm64ec" : "box64");
    File cross86LinuxLoader = cross86LinuxRequested ? ensureCross86LinuxLoader(context, rootDir) : null;
    File cross86WineBinary = cross86LinuxRequested ? resolveCross86WineBinary(new File(winePath)) : null;
    if (cross86LinuxRequested && (cross86LinuxLoader == null || cross86WineBinary == null)) {
      MangoHudView.setCross86LinuxDiagnostics(true, cross86LinuxLoader != null, false);
      Log.e(TAG, "Cross86 x86-64 launch preflight failed: loader or native Wine ELF unavailable; refusing Box64 fallback");
      return -1;
    }

    Log.d(TAG, "WinePath is " + winePath);

    envVars.put("PATH", winePath + ":" + rootDir.getPath() + "/usr/bin");

    envVars.put("ANDROID_SYSVSHM_SERVER", rootDir.getPath() + UnixSocketConfig.SYSVSHM_SERVER_PATH);

    String primaryDNS = "8.8.4.4";
    java.util.List<String> orderedDns = new java.util.ArrayList<>();
    try {
      ConnectivityManager connectivityManager =
          (ConnectivityManager) context.getSystemService(Service.CONNECTIVITY_SERVICE);
      android.net.Network activeNetwork =
          connectivityManager != null ? connectivityManager.getActiveNetwork() : null;
      android.net.LinkProperties linkProps =
          activeNetwork != null ? connectivityManager.getLinkProperties(activeNetwork) : null;
      java.util.List<InetAddress> dnsServers =
          linkProps != null ? linkProps.getDnsServers() : null;
      if (dnsServers != null && !dnsServers.isEmpty()) {
        for (InetAddress dns : dnsServers) {
          if (dns instanceof java.net.Inet4Address) {
            String a = dns.getHostAddress();
            if (a != null && !a.isEmpty()) orderedDns.add(a);
          }
        }
        for (InetAddress dns : dnsServers) {
          if (!(dns instanceof java.net.Inet4Address)) {
            String a = dns.getHostAddress();
            if (a != null && !a.isEmpty()) {
              int pct = a.indexOf('%');
              if (pct >= 0) a = a.substring(0, pct);
              orderedDns.add(a);
            }
          }
        }
        if (!orderedDns.isEmpty()) primaryDNS = orderedDns.get(0);
      }
    } catch (Exception e) {
      Log.w("GuestLauncher", "DNS capture failed, using fallback " + primaryDNS, e);
    }
    if (orderedDns.isEmpty()) {
      orderedDns.add("8.8.4.4");
      orderedDns.add("1.1.1.1");
    }
    envVars.put("ANDROID_RESOLV_DNS", primaryDNS);
    envVars.put("WINE_NEW_NDIS", "1");

    // Refresh /usr/etc/resolv.conf and /usr/etc/hosts on every launch.
    // The shipped imagefs ships stale DNS and a broken localhost mapping; rewrite
    // them here so Linux-side tools inside the prefix (curl, openssl, busybox) and
    // anything else that consults hosts/resolv.conf see the correct values.
    try {
      File etcDir = imageFs.getEtcDir();
      if (etcDir.isDirectory() || etcDir.mkdirs()) {
        StringBuilder resolv = new StringBuilder();
        resolv.append("# Generated at launch by WinNative from Android DNS.\n");
        for (String dns : orderedDns) {
          resolv.append("nameserver ").append(dns).append('\n');
        }
        resolv.append("options edns0 timeout:2 attempts:2\n");
        FileUtils.writeString(new File(etcDir, "resolv.conf"), resolv.toString());

        FileUtils.writeString(
            new File(etcDir, "hosts"),
            "127.0.0.1\tlocalhost\n"
                + "::1\t\tlocalhost ip6-localhost ip6-loopback\n"
                + "fe00::0\t\tip6-localnet\n"
                + "ff00::0\t\tip6-mcastprefix\n"
                + "ff02::1\t\tip6-allnodes\n"
                + "ff02::2\t\tip6-allrouters\n");
      }
    } catch (Exception e) {
      Log.w("GuestLauncher", "Failed to refresh resolv.conf/hosts in imagefs", e);
    }

    String ld_preload;
    if (!new File(imageFs.getLibDir(), "libandroid-sysvshm.so").exists()) {
      ld_preload = "";
    } else {
      ld_preload = imageFs.getLibDir() + "/libandroid-sysvshm.so";
    }
    File fakeinputDest = new File(imageFs.getLibDir(), "libfakeinput.so");
    String nativeLibDir = environment.getContext().getApplicationInfo().nativeLibraryDir;
    File fakeinputSrc = new File(nativeLibDir, "libfakeinput.so");
    Log.d("GuestLauncher", "nativeLibDir: " + nativeLibDir);
    Log.d("GuestLauncher", "fakeinputSrc exists: " + fakeinputSrc.exists());
    Log.d("GuestLauncher", "fakeinputDest: " + fakeinputDest.getAbsolutePath());
    try {
      if (fakeinputSrc.exists()) {
        // Refresh every launch so the guest reader can never skew from the
        // app-side ring writer (a same-size rebuild defeats length checks).
        FileUtils.copy(fakeinputSrc, fakeinputDest);
        Log.d("GuestLauncher", "Copied libfakeinput.so to imagefs");
      } else if (!fakeinputDest.exists()) {
        Log.e(
            "GuestLauncher",
            "libfakeinput.so NOT FOUND in APK: " + fakeinputSrc.getAbsolutePath());
      }
    } catch (Exception e) {
      Log.e("GuestLauncher", "Failed to copy libfakeinput.so: " + e.getMessage());
      e.printStackTrace();
    }
    Log.d("GuestLauncher", "fakeinputDest exists after copy: " + fakeinputDest.exists());

    // Some Proton builds dlopen "libSDL2-2.0.so.0" (standard SONAME on desktop Linux).
    // The imagefs ships "libSDL2-2.0.so" without the .0 suffix.  Create a symlink so
    // any winebus.so build can find SDL regardless of the exact name it tries.
    File sdlSo = new File(imageFs.getLibDir(), "libSDL2-2.0.so");
    File sdlSoLink = new File(imageFs.getLibDir(), "libSDL2-2.0.so.0");
    if (sdlSo.exists() && !sdlSoLink.exists()) {
      FileUtils.symlink(sdlSo.getName(), sdlSoLink.getPath());
      Log.d("GuestLauncher", "Created SDL symlink: " + sdlSoLink.getPath());
    }

    if (fakeinputDest.exists()) {
      if (!ld_preload.isEmpty()) {
        ld_preload = ld_preload + ":";
      }
      ld_preload = ld_preload + fakeinputDest.getAbsolutePath();
    }

    // Preload OEM Vulkan ICD deps that otherwise fail lazy symbol resolution.
    // Keep paths within default linker namespace permitted_paths.
    File[] jpegCandidates = new File[] {
        new File("/system/lib64/libjpeg.so"),
        new File("/system_ext/lib64/libjpeg.so"),
    };
    ld_preload = appendFirstExistingPreload(ld_preload, jpegCandidates);

    File[] cryptoCandidates = new File[] {
        new File("/system/lib64/libcrypto.so"),
        new File("/system_ext/lib64/libcrypto.so"),
        new File(imageFs.getLibDir(), "libcrypto.so.3"),
    };
    ld_preload = appendFirstExistingPreload(ld_preload, cryptoCandidates);


    File devInputDir = new File(imageFs.getRootDir(), "dev/input");
    devInputDir.mkdirs();
    FakeInputWriter.prepareRingSlots(devInputDir, 4);
    String fakeEvdevRingPaths = FakeInputWriter.getRingEnv(devInputDir);
    if (!fakeEvdevRingPaths.isEmpty()) {
      envVars.put("FAKE_EVDEV_MEMFD_PATHS", fakeEvdevRingPaths);
    }
    envVars.put("FAKE_EVDEV_DIR", devInputDir.getAbsolutePath());
    prepareFakeInputUdevMetadata(imageFs, devInputDir, envVars);
    envVars.put("FAKE_EVDEV_VIBRATION", "1");

    // Ensure Proton-flavoured winebus.sys uses the evdev/SDL path that
    // libfakeinput.so hooks, and does not filter out our fake gamepad.
    envVars.put("PROTON_ENABLE_HIDRAW", "0");
    envVars.put("SDL_GAMECONTROLLER_ALLOW_STEAM_VIRTUAL_GAMEPAD", "1");
    envVars.put("SDL_JOYSTICK_HIDAPI", "0");

    File netshimDest = ensureImageFsNativeLibrary(context, imageFs, "libnetshim.so");
    if (netshimDest != null && netshimDest.exists()) {
      ld_preload = ld_preload.isEmpty()
          ? netshimDest.getAbsolutePath()
          : netshimDest.getAbsolutePath() + ":" + ld_preload;
      String macSeed = android.provider.Settings.Secure.getString(
          context.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
      if (macSeed == null || macSeed.isEmpty()) macSeed = "winnative";
      envVars.put("WN_NET_MAC_SEED", macSeed);
      File netshimLog = new File(imageFs.getRootDir(), "tmp/wn-netshim.log");
      netshimLog.getParentFile().mkdirs();
      netshimLog.delete();
      envVars.put("WN_NET_LOG", netshimLog.getAbsolutePath());
      if (new File(imageFs.getRootDir(), "tmp/wn-net-tap.on").exists()) {
        envVars.put("WN_NET_TAP", "1");
      }
      Log.d("GuestLauncher", "netshim preloaded; synthetic adapter MAC seed installed");
    } else {
      Log.w("GuestLauncher", "libnetshim.so missing — GetAdaptersInfo will report no adapters "
          + "and titles that derive a hardware id from the MAC (e.g. Brawlhalla) will be rejected");
    }

    String effectiveAudioDriver = shortcut != null
        ? shortcut.getSettingExtra("audioDriver", container.getAudioDriver())
        : container.getAudioDriver();
    if (DirectAudioDriver.INSTANCE.isSelected(effectiveAudioDriver)) {
      File audioShimDest = ensureImageFsNativeLibrary(context, imageFs, "libwaudio.so");
      if (audioShimDest != null && audioShimDest.exists()) {
        if (!ld_preload.isEmpty()) {
          ld_preload = ld_preload + ":";
        }
        ld_preload = ld_preload + audioShimDest.getAbsolutePath();
        LogManager.log(TAG, "DirectAudio (" + DirectAudioDriver.IDENTIFIER + "): libwaudio.so staged in usr/lib and added to LD_PRELOAD");
      } else {
        LogManager.logW(TAG, "DirectAudio selected but libwaudio.so missing — audio may be silent");
      }
    }

    LogManager.log(TAG, "Final LD_PRELOAD: " + ld_preload);
    envVars.put("LD_PRELOAD", ld_preload);

    // Preserve the launcher-owned preload/input paths while restoring the
    // full env built upstream in XServerDisplayActivity (driver, DXVK, Vulkan, etc).
    mergeExternalEnvVars(
        envVars,
        envVars.get("LD_PRELOAD"),
        envVars.get("FAKE_EVDEV_DIR"),
        envVars.get("FAKE_EVDEV_MEMFD_PATHS"),
        envVars.get("FAKE_UDEV_DATA_DIR"));
    FEXCorePresetManager.normalizeSmcChecksEnvVars(envVars, this.envVars);
    if (cross86LinuxRequested
        && !prepareCross86LinuxEnvironment(envVars, rootDir, new File(winePath).getParentFile(), new File(winePath))) {
      Log.e(TAG, "Cross86 Linux preflight failed: no usable x86-64 runtime libraries; refusing Box64 fallback");
      return -1;
    }

    String emulator = container.getEmulator();
    String emulator64 = container.getEmulator64();
    if (shortcut != null) {
      emulator = shortcut.getSettingExtra("emulator", container.getEmulator());
      emulator64 = shortcut.getSettingExtra("emulator64", container.getEmulator64());
    }

    if (wineInfo.isArm64EC()) {
      emulator64 = container.getEmulator64();
      if (shortcut != null) {
        emulator64 = shortcut.getSettingExtra("emulator64", container.getEmulator64());
      }
    }

    repairRuntimeExecutablePermissions(context, imageFs);

    String command = "";
    boolean cross86LinuxActive = false;
    String overriddenCommand = envVars.get("GUEST_PROGRAM_LAUNCHER_COMMAND");
    if (overriddenCommand.isEmpty()) {
      if (wineInfo.isArm64EC()) {
        command = winePath + "/" + guestExecutable;
        // Normalize defensively in case a stale/legacy emulator value slipped past
        // Container.normalizeEmulatorFieldsForArch (e.g. external write to
        // .container JSON). Treat anything that isn't literally "wowbox64" — case
        // and whitespace insensitive — as fexcore.
        String emu32 = (emulator == null) ? "" : emulator.trim().toLowerCase(java.util.Locale.ROOT);
        if ("wowbox64".equals(emu32)) {
          envVars.put("HODLL", "wowbox64.dll");
        } else {
          if (!"fexcore".equals(emu32)) {
            Log.w(TAG,
                    "Unrecognized arm64ec 32-bit emulator='" + emulator
                            + "', defaulting HODLL=libwow64fex.dll");
          }
          envVars.put("HODLL", "libwow64fex.dll");
        }
      } else if (cross86LinuxRequested) {
        command = buildCross86WineCommand(cross86LinuxLoader, new File(winePath), guestExecutable);
        if (command == null) {
          Log.e(TAG, "Cross86 could not resolve Wine wrapper to an x86-64 ELF/PE payload: " + guestExecutable);
          return -1;
        }
        cross86LinuxActive = true;
        Log.i(TAG, "Cross86 Linux launch selected: command=" + command + " rootfs=" + rootDir.getAbsolutePath());
      } else {
        command = imageFs.getBinDir() + "/box64 " + guestExecutable;
      }
    } else {
      String[] parts = overriddenCommand.split(";");
      for (String part : parts) {
        command = command + part + " ";
      }
      command = command.trim();
      if (cross86LinuxRequested) {
        command = buildCross86WineCommand(cross86LinuxLoader, new File(winePath), command);
        if (command == null) {
          Log.e(TAG, "Cross86 could not resolve custom Wine launch command to an x86-64 ELF: " + overriddenCommand);
          return -1;
        }
        cross86LinuxActive = true;
        Log.i(TAG, "Cross86 Linux wrapped custom launch command: " + command);
      }
    }

    File box64File = new File(rootDir, "/usr/bin/box64");
    if (box64File.exists()) {
      FileUtils.chmod(box64File, 0755);
    }

    Log.d(
        TAG,
        "Launch env excerpt: "
            + "ADRENOTOOLS_DRIVER_PATH="
            + envVars.get("ADRENOTOOLS_DRIVER_PATH")
            + " "
            + "ADRENOTOOLS_DRIVER_NAME="
            + envVars.get("ADRENOTOOLS_DRIVER_NAME")
            + " "
            + "VK_ICD_FILENAMES="
            + envVars.get("VK_ICD_FILENAMES")
            + " "
            + "WRAPPER_VK_VERSION="
            + envVars.get("WRAPPER_VK_VERSION")
            + " "
            + "GALLIUM_DRIVER="
            + envVars.get("GALLIUM_DRIVER")
            + " "
            + "MESA_VK_WSI_DEBUG="
            + envVars.get("MESA_VK_WSI_DEBUG"));

    MangoHudView.setCross86LinuxDiagnostics(cross86LinuxRequested, cross86LinuxLoader != null, cross86LinuxActive);

    String wineLauncher;
    String explicitPrefixUpdateCommand = null;
    if (wineInfo != null && wineInfo.isArm64EC()) {
      wineLauncher = imageFs.getWinePath() + "/bin/wine";
    } else if (cross86LinuxRequested) {
      wineLauncher = cross86LinuxLoader.getAbsolutePath() + " " + cross86WineBinary.getAbsolutePath();
      File winebootExe = resolveCross86WinebootExe(new File(winePath));
      explicitPrefixUpdateCommand = winebootExe == null ? ""
          : cross86LinuxLoader.getAbsolutePath() + " " + cross86WineBinary.getAbsolutePath()
              + " " + winebootExe.getAbsolutePath() + " -h";
    } else {
      wineLauncher = imageFs.getBinDir() + "/box64 wine";
    }
    updatePrefixBeforeSession(envVars, wineLauncher, explicitPrefixUpdateCommand, rootDir, imageFs);
    if (cross86Arm64ecPreflightFailed) {
      Log.e(TAG, "Cross86 ARM64EC registry restoration failed during prefix update; refusing to launch");
      return -1;
    }

    return ProcessHelper.exec(
        command,
        envVars.toStringArray(),
        workingDir != null ? workingDir : rootDir,
        (status) -> {
          synchronized (lock) {
            if (gen == launchGeneration) pid = -1;
          }

          ProcessHelper.drainDeadChildren("guest process termination callback");
          ProcessHelper.scheduleDeadChildReapSweep("guest process termination callback", 3000, 200);

          if (terminationCallback != null) terminationCallback.call(status);
        });
  }

  private void addBox64EnvVars(EnvVars envVars, boolean enableLogs) {
    envVars.put("BOX64_NOBANNER", ProcessHelper.PRINT_DEBUG && enableLogs ? "0" : "1");
    envVars.put("BOX64_DYNAREC", "1");

    if (enableLogs) {
      envVars.put("BOX64_LOG", "1");
      envVars.put("BOX64_DYNAREC_MISSING", "1");
    }

    envVars.putAll(Box64PresetManager.getEnvVars("box64", environment.getContext(), box64Preset));
    envVars.put("BOX64_X11GLX", "1");
    // Load ONLY our custom rc file (per-game Steam overrides, ZINK_CONTEXT_THREADED, etc.)
    // BOX64_NORCFILES=1 skips default system rc files to avoid conflicts,
    // BOX64_RCFILE points to our custom file so it still gets loaded.
    envVars.put("BOX64_NORCFILES", "1");
    ImageFs imageFs = ImageFs.find(environment.getContext());
    envVars.put("BOX64_RCFILE", imageFs.getRootDir().getPath() + "/etc/config.box64rc");

    if (container != null) {
      String cpuList = container.getCPUList(true);
      if (cpuList != null && !cpuList.isEmpty()) {
        envVars.put("BOX64_CPULIST", cpuList);
        envVars.put("BOX86_CPULIST", cpuList);
      }
    }
  }

  private void repairRuntimeExecutablePermissions(Context context, ImageFs imageFs) {
    try {
      if (wineProfile != null) {
        ContentsManager.repairInstalledContentPermissions(context, wineProfile);
      } else {
        File wineBinDir = new File(imageFs.getWinePath(), "bin");
        if (wineBinDir.isDirectory()) {
          File[] binaries = wineBinDir.listFiles();
          if (binaries != null) {
            for (File file : binaries) {
              if (file.isFile()) FileUtils.chmod(file, 0755);
            }
          }
        }
      }
    } catch (Exception e) {
      Log.w(TAG, "Failed to repair runtime executable permissions", e);
    }
  }

  public void suspendProcess() {
    synchronized (lock) {
      if (pid != -1) ProcessHelper.suspendProcess(pid);
    }
  }

  public void resumeProcess() {
    synchronized (lock) {
      if (pid != -1) ProcessHelper.resumeProcess(pid);
    }
  }

  private String pinWineLoader(String command, String wineLoader) {
    if (command == null || command.isEmpty()) return command;
    if (command.equals("wine") || command.equals("wine64")) return wineLoader;
    if (command.startsWith("wine ")) return wineLoader + command.substring(4);
    if (command.startsWith("wine64 ")) return wineLoader + command.substring(6);
    return command;
  }
}
