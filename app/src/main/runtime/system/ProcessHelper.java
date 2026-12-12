package com.winlator.cmod.runtime.system;

import android.os.Process;
import android.util.Log;
import com.winlator.cmod.shared.util.Callback;
import com.winlator.cmod.runtime.display.ui.MangoHudView;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilenameFilter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import timber.log.Timber;

public abstract class ProcessHelper {
  private static final String TAG = "ProcessHelper";
  private static final int MAX_PROCESS_DETAIL_LENGTH = 240;
  public static final boolean PRINT_DEBUG = false;
  private static final ArrayList<Callback<String>> debugCallbacks = new ArrayList<>();
  private static final String[] SESSION_PROCESS_FILTERS = {
    "wine",
    "wine64",
    "wineserver",
    "winedevice",
    "services.exe",
    "start.exe",
    "rpcss.exe",
    "conhost.exe",
    "box64",
    "box86",
    "fexcore",
    "wowbox64",
    "winhandler",
    "wfm.exe",
    "explorer.exe",
    "steam.exe",
    "gameoverlayui",
    ".exe"
  };
  /* Matched against the process name when the filters above cannot see a process at all. A Chromium
   * helper (Steam's web helper is one) clears its own argv, so /proc/<pid>/cmdline is empty and every
   * filter above - all of them Windows executable names - misses it. Two such processes were found
   * orphaned to init with three threads spinning at 100%, having survived every session teardown for
   * the better part of seven hours. Only ever acted on for a process of this app's own uid. */
  private static final String[] SESSION_COMM_FILTERS = {
    "crbrowsermain",
    "crrenderermain",
    "crgpumain",
    "crutilitymain",
    "crashpad_handle"
  };
  private static final byte SIGCONT = 18;
  private static final byte SIGSTOP = 19;
  private static final byte SIGTERM = 15;
  private static final byte SIGKILL = 9;

  static {
    try {
      System.loadLibrary("winlator");
    } catch (UnsatisfiedLinkError e) {
      Log.w(
          "ProcessHelper",
          "winlator native library not available for explicit child reaping yet",
          e);
    }
  }

  public enum BackgroundPauseMode {
    ALL("all"),
    GAME_ONLY("game_only");

    private final String prefValue;

    BackgroundPauseMode(String prefValue) { this.prefValue = prefValue; }
    public String getPrefValue() { return prefValue; }

    public static BackgroundPauseMode fromPrefValue(String value) {
      if (value == null) return GAME_ONLY;
      for (BackgroundPauseMode m : values()) {
        if (m.prefValue.equals(value)) return m;
      }
      return GAME_ONLY;
    }
  }

  private static volatile BackgroundPauseMode backgroundPauseMode = BackgroundPauseMode.GAME_ONLY;
  private static volatile boolean areProcessesPaused = false;
  private static final String OOM_TAG = "OomProtectCheck";

  public static native int reapDeadChildrenNow();

  public static native void startNativeReaperWindow(int durationMs);

  public static void drainDeadChildren(String reason) {
    try {
      int reaped = reapDeadChildrenNow();
      if (reaped > 0) {
        Log.i("ProcessHelper", "Reaped " + reaped + " dead child processes after " + reason);
      }
    } catch (UnsatisfiedLinkError e) {
      Log.w("ProcessHelper", "Failed to explicitly reap dead children after " + reason, e);
    }
  }

  public static void scheduleDeadChildReapSweep(String reason, long durationMs, long intervalMs) {
    if (durationMs <= 0) return;
    try {
      startNativeReaperWindow((int) durationMs);
      Log.d(
          "ProcessHelper",
          "Started native reaper window after " + reason + " for " + durationMs + "ms");
    } catch (UnsatisfiedLinkError e) {
      Log.w("ProcessHelper", "Failed to start native reaper window after " + reason, e);
    }
  }

  public static void suspendProcess(int pid) {
    Process.sendSignal(pid, SIGSTOP);
    if (PRINT_DEBUG) Log.d("ProcessHelper", "Process suspended with pid: " + pid);
  }

  public static void resumeProcess(int pid) {
    Process.sendSignal(pid, SIGCONT);
    if (PRINT_DEBUG) Log.d("ProcessHelper", "Process resumed with pid: " + pid);
  }

  /**
   * Best-effort write of /proc/[pid]/oom_score_adj for one of our own
   * children. SIGSTOP'd processes are otherwise prime OOM-kill targets during
   * long screen-locked windows; this lowers their kill priority so the OS
   * leaves a manually-paused wine session alone over multi-minute windows.
   * Note: On Android 7.0+ this is often blocked by the OS for non-root users.
   */
  public static void setOomScoreAdj(int pid, int score) {
    if (pid <= 0) return;
    java.io.File f = new java.io.File("/proc/" + pid + "/oom_score_adj");
    try (java.io.FileWriter w = new java.io.FileWriter(f, false)) {
      w.write(Integer.toString(score));
      if (PRINT_DEBUG) Log.d(TAG, "Successfully set oom_score_adj to " + score + " for pid " + pid);
    } catch (Throwable t) {
      // Some Android versions deny writes even for our own children.
      if (PRINT_DEBUG) Log.d(TAG, "oom_score_adj write failed for pid " + pid + ": " + t.getMessage());
    }
  }

  public static void terminateProcess(int pid) {
    Process.sendSignal(pid, SIGTERM);
    if (PRINT_DEBUG) Log.d("ProcessHelper", "Process terminated with pid: " + pid);
  }

  public static void killProcess(int pid) {
    Process.sendSignal(pid, SIGKILL);
    if (PRINT_DEBUG) Log.d("ProcessHelper", "Process killed with pid: " + pid);
  }

  public static void terminateAllWineProcesses() {
    for (String process : listRunningWineProcesses()) {
      terminateProcess(Integer.parseInt(process));
    }
  }

  public static void forceKillAllWineProcesses() {
    for (String process : listRunningWineProcesses()) {
      killProcess(Integer.parseInt(process));
    }
  }

  public static ArrayList<String> terminateSessionProcessesAndWait(
      long timeoutMs, boolean forceKillAfterTimeout) {
    drainDeadChildren("pre-terminate sweep");
    ArrayList<String> before = listRunningWineProcessDetails();
    if (before.isEmpty()) {
      Log.d(TAG, "No session processes found before termination");
    } else {
      Log.w(TAG, "Terminating session processes: " + before);
    }
    resumeAllWineProcesses();
    terminateAllWineProcesses();
    long start = System.currentTimeMillis();
    ArrayList<String> remaining = listRunningWineProcesses();
    while (!remaining.isEmpty() && System.currentTimeMillis() - start < timeoutMs) {
      drainDeadChildren("terminate wait loop");
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
      remaining = listRunningWineProcesses();
    }

    if (!remaining.isEmpty() && forceKillAfterTimeout) {
      Log.w(TAG, "Session processes still alive after SIGTERM: " + listRunningWineProcessDetails());
      forceKillAllWineProcesses();
      long forceKillStart = System.currentTimeMillis();
      while (!(remaining = listRunningWineProcesses()).isEmpty()
          && System.currentTimeMillis() - forceKillStart < 1000) {
        drainDeadChildren("force-kill wait loop");
        try {
          Thread.sleep(50);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }

    drainDeadChildren("post-terminate sweep");
    ArrayList<String> finalRemaining = listRunningWineProcesses();
    if (finalRemaining.isEmpty()) {
      Log.i(TAG, "Session process cleanup finished with no remaining Wine/session processes");
    } else {
      Log.e(TAG, "Session process cleanup left remaining processes: " + listRunningWineProcessDetails());
    }
    return finalRemaining;
  }

  // Aggressive OOM protection for paused wine processes. -1000 marks the
  // process as oom_score_adj OOM_SCORE_ADJ_MIN, telling the kernel never to
  // kill it on memory pressure. We restore to 0 (default) on resume so a
  // running wine process is back to normal priority.
  private static final int OOM_SCORE_ADJ_PROTECT = -1000;
  private static final int OOM_SCORE_ADJ_DEFAULT = 0;

  private static final String[] CORE_PROCESS_FILTERS = {
    "wineserver",
    "winhandler",
    "services.exe",
    "rpcss.exe",
    "explorer.exe",
    "winedevice.exe",
    "plugplay.exe",
    "wfm.exe",
    "conhost.exe",
    "steam.exe",
    "steamwebhelper.exe",
    "webhelper.exe"
  };

  private static boolean isCoreProcess(String normalizedData) {
    for (String filter : CORE_PROCESS_FILTERS) {
      if (normalizedData.contains(filter)) return true;
    }
    // A Chromium helper is the web helper above under the name it reports; keeping it out of
    // GAME_ONLY's SIGSTOP is the point of listing the web helper in the first place.
    for (String filter : SESSION_COMM_FILTERS) {
      if (normalizedData.contains(filter)) return true;
    }
    return false;
  }

  public static void protectAllWineProcesses() {
      ArrayList<String> processes = listRunningWineProcesses();
      boolean eventWatchActive = LogManager.isEventWatchEnabled();
      for (String process : processes) {
          if (eventWatchActive) {
            String actualAdj = readProcFile("/proc/" + process + "/oom_score_adj");
            LogManager.log(OOM_TAG, "pid=" + process +
                    " beforeSet=" + (actualAdj != null ? actualAdj.trim() : "unreadable"));
          }

          setOomScoreAdj(Integer.parseInt(process), OOM_SCORE_ADJ_PROTECT);

          // Check if the OOM Score is doing something, actually.
          if (eventWatchActive) {
            String actualAdj = readProcFile("/proc/" + process + "/oom_score_adj");
            LogManager.log(OOM_TAG,
                    "pid=" + process + " requested=" + OOM_SCORE_ADJ_PROTECT
                            + " actual=" + (actualAdj != null ? actualAdj.trim() : "unreadable"));
          }
      }
  }

  public static void pauseAllWineProcesses() {
    File proc = new File("/proc");
    ArrayList<String> processes = listRunningWineProcesses();
    if (!processes.isEmpty()) LogManager.log(TAG, "Pausing session processes: " + processes);
    for (String process : processes) {
      int pid = Integer.parseInt(process);

      // Check if this is a core infrastructure process
      String statData = readProcStat(proc, process);
      String cmdlineData = readProcCmdline(proc, process);
      String normalized = (statData + " " + cmdlineData).toLowerCase(Locale.ROOT);

      // Check which option the user has selected to pause processes
      switch (backgroundPauseMode) {
        case ALL:
          suspendProcess(pid);
          break;
        case GAME_ONLY:
          if (!isCoreProcess(normalized)) {
            suspendProcess(pid);
          } else if (PRINT_DEBUG) {
            Timber.tag(TAG).d("Skipping SIGSTOP (mode=GAME_ONLY, not game): %s", process);
          }
          break;
        default:
          break;
      }
    }
    areProcessesPaused = true;
  }

  public static void resumeAllWineProcesses() {
    ArrayList<String> processes = listRunningWineProcesses();
    if (!processes.isEmpty()) Log.d(TAG, "Resuming session processes: " + processes);
    for (String process : processes) {
      int pid = Integer.parseInt(process);
      resumeProcess(pid);
      setOomScoreAdj(pid, OOM_SCORE_ADJ_DEFAULT);
    }
    areProcessesPaused = false;
  }

  public static int exec(String command) {
    return exec(command, null);
  }

  public static int exec(String command, String[] envp) {
    return exec(command, envp, null);
  }

  public static int exec(String command, String[] envp, File workingDir) {
    return exec(command, envp, workingDir, null);
  }

  public static int exec(
      String command, String[] envp, File workingDir, Callback<Integer> terminationCallback) {
    if (PRINT_DEBUG) Log.d("ProcessHelper", "env: " + Arrays.toString(envp) + "\ncmd: " + command);

    // Store env vars for future use
    EnvironmentManager.setEnvVars(envp);

    int pid = -1;
    try {
      if (PRINT_DEBUG) Log.d("ProcessHelper", "Splitting command: " + command);
      String[] splitCommand = splitCommand(command);
      if (PRINT_DEBUG)
        Log.d("ProcessHelper", "Split command result: " + Arrays.toString(splitCommand));
      if (PRINT_DEBUG) Log.d("ProcessHelper", "Starting process...");
      String cross86Backend = EnvironmentManager.getEnvVars().get("WINNATIVE_CROSS86_BACKEND");
      boolean cross86Diagnostic = cross86Backend != null && cross86Backend.startsWith("cross86-");
      String loaderElf = splitCommand.length > 0 ? describeElfMachine(new File(splitCommand[0])) : "UNKNOWN";
      String guestElf = splitCommand.length > 1 ? describeElfMachine(new File(splitCommand[1])) : "UNKNOWN";
      if ("cross86-arm64ec".equals(cross86Backend) || "cross86-arm64ec+wow64".equals(cross86Backend)) guestElf = "ARM64EC PE guest; host=" + loaderElf;
      else if ("cross86-wow64".equals(cross86Backend)) guestElf = "WoW64 x86 PE guest; host=" + loaderElf;
      if (cross86Diagnostic) {
        MangoHudView.setCross86RuntimeDiagnostics("BACKEND: " + cross86Backend + " | ELF: " + guestElf + " | PID: starting");
        Log.i(TAG, "CROSS86_LAUNCH backend=" + cross86Backend + " loader_elf=" + loaderElf
            + " guest_elf=" + guestElf + " pid=starting command=" + command);
      }
      ProcessBuilder pb = new ProcessBuilder(splitCommand);
      pb.directory(workingDir);
      pb.environment().putAll(EnvironmentManager.getEnvVars());
      File tailCapture = null;
      if (debugCallbacks.isEmpty()) {
        String wineDebug = EnvironmentManager.getEnvVars().get("WINEDEBUG");
        boolean wineDebugActive = wineDebug != null
                && !wineDebug.isEmpty()
                && !wineDebug.equals("-all");
        Log.i("ProcessHelper",
                "exec wine-debug branch: WINEDEBUG='" + wineDebug + "' active=" + wineDebugActive
                        + " cmd=" + command.substring(0, Math.min(80, command.length())));
        File cross86Log = resolveCross86LoaderLog();
        File wineDebugLog = wineDebugActive ? resolveWineStderrLog() : null;
        if (cross86Log != null) {
          try {
            if (cross86Log.exists() && cross86Log.length() > 16 * 1024 * 1024) cross86Log.delete();
          } catch (Exception ignored) {}
          pb.redirectErrorStream(true);
          pb.redirectOutput(ProcessBuilder.Redirect.appendTo(cross86Log));
          Log.i(TAG, "Cross86 stdout/stderr capture enabled: " + cross86Log.getAbsolutePath());
        } else if (wineDebugLog != null) {
          try {
            if (wineDebugLog.exists() && wineDebugLog.length() > 16 * 1024 * 1024)
              wineDebugLog.delete();
          } catch (Exception ignored) {}
          pb.redirectErrorStream(true);
          pb.redirectOutput(ProcessBuilder.Redirect.appendTo(wineDebugLog));
          Log.i(
              "ProcessHelper",
              "exec wine-debug: redirecting stderr+stdout to " + wineDebugLog.getAbsolutePath());
        } else {
          File nullFile = new File("/dev/null");
          pb.redirectError(nullFile);
          pb.redirectOutput(nullFile);
        }
      } else {
        tailCapture = resolveWineTailCapture();
        if (tailCapture != null) {
          pb.redirectErrorStream(true);
          pb.redirectOutput(ProcessBuilder.Redirect.to(tailCapture));
          Log.i("ProcessHelper", "exec: debugCallbacks non-empty (" + debugCallbacks.size()
                  + "), capturing wine output to " + tailCapture.getAbsolutePath() + " and tailing to drawer");
        } else {
          Log.w("ProcessHelper", "exec: no capture file; falling back to piped debug reader");
        }
      }
      java.lang.Process process = pb.start();
      if (!debugCallbacks.isEmpty()) {
        if (tailCapture != null) {
          startDebugTailThread(tailCapture, process);
        } else {
          createDebugThread(process.getInputStream());
          createDebugThread(process.getErrorStream());
        }
      }

      // Accessing hidden field
      if (PRINT_DEBUG) Log.d("ProcessHelper", "Accessing hidden field to get PID");
      Field pidField = process.getClass().getDeclaredField("pid");
      pidField.setAccessible(true);
      pid = pidField.getInt(process);
      pidField.setAccessible(false);
      if (PRINT_DEBUG) Log.d("ProcessHelper", "Process started with pid: " + pid);
      if (cross86Diagnostic) {
        Log.i(TAG, "CROSS86_STARTED backend=" + cross86Backend + " pid=" + pid
            + " loader_elf=" + loaderElf + " guest_elf=" + guestElf);
        MangoHudView.setCross86RuntimeDiagnostics("BACKEND: " + cross86Backend
            + " | ELF: " + guestElf + " | PID: " + pid);
      }

      if (terminationCallback != null) createWaitForThread(process, terminationCallback);

    } catch (Exception e) {
      Log.e("ProcessHelper", "Error executing command: " + command, e);
      String failedBackend = EnvironmentManager.getEnvVars().get("WINNATIVE_CROSS86_BACKEND");
      if (failedBackend != null && failedBackend.startsWith("cross86-")) {
        Log.e(TAG, "CROSS86_LOAD_ERROR backend=" + failedBackend + " error=" + e.getClass().getSimpleName()
            + ": " + e.getMessage());
        MangoHudView.setCross86RuntimeDiagnostics("LOAD ERROR: " + e.getClass().getSimpleName()
            + " " + String.valueOf(e.getMessage()));
      }
    }
    return pid;
  }

  private static String describeElfMachine(File file) {
    if (file == null || !file.isFile()) return "UNKNOWN";
    try (FileInputStream input = new FileInputStream(file)) {
      byte[] header = new byte[20];
      if (input.read(header) != header.length || header[0] != 0x7f || header[1] != 'E'
          || header[2] != 'L' || header[3] != 'F') return "NOT_ELF";
      int elfClass = header[4] & 0xff;
      int data = header[5] & 0xff;
      if (data != 1) return "ELF_ENDIAN_" + data;
      int machine = (header[18] & 0xff) | ((header[19] & 0xff) << 8);
      String machineName = machine == 62 ? "x86-64" : machine == 183 ? "AArch64" : "machine-" + machine;
      return "ELF" + (elfClass == 2 ? "64" : elfClass == 1 ? "32" : "?") + "/" + machineName + "(" + machine + ")";
    } catch (Exception error) {
      return "UNKNOWN(" + error.getClass().getSimpleName() + ")";
    }
  }

  /** Wine debug log target in the app's own files dir so it works on every (rebranded) flavor; null if no app context. */
  private static File resolveCross86LoaderLog() {
    try {
      String rootfs = EnvironmentManager.getEnvVars().get("CROSS86_ROOTFS");
      if (rootfs == null || rootfs.isEmpty()) return null;
      File tmp = new File(rootfs, "tmp");
      if (!tmp.isDirectory() && !tmp.mkdirs()) return null;
      return new File(tmp, "cross86-loader.log");
    } catch (Throwable error) {
      Log.w(TAG, "Unable to resolve Cross86 loader log path", error);
      return null;
    }
  }

  private static File resolveWineStderrLog() {
    try {
      File filesDir = com.winlator.cmod.app.PluviaApp.Companion.getInstance().getFilesDir();
      if (filesDir != null) return new File(filesDir, "wine_stderr.log");
    } catch (Throwable t) {
      Log.w(TAG, "resolveWineStderrLog: app context unavailable; wine debug log disabled", t);
    }
    return null;
  }

  private static void createDebugThread(final InputStream inputStream) {
    new Thread(
            () -> {
              try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream))) {
                String line;
                while ((line = reader.readLine()) != null) {
                  synchronized (debugCallbacks) {
                    if (!debugCallbacks.isEmpty()) {
                      if (PRINT_DEBUG) System.out.println(line);
                      for (Callback<String> callback : debugCallbacks) callback.call(line);
                    }
                  }
                }
              } catch (IOException e) {
                Log.e("ProcessHelper", "Error in debug thread", e);
              }
            },
            "ProcessDebugReader")
        .start();
  }

  private static final AtomicLong tailSeq = new AtomicLong();

  private static File resolveWineTailCapture() {
    try {
      File cacheDir = com.winlator.cmod.app.PluviaApp.Companion.getInstance().getCacheDir();
      if (cacheDir != null) {
        File dir = new File(cacheDir, "wine_tail");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "wine_tail_" + tailSeq.incrementAndGet() + ".log");
      }
    } catch (Throwable t) {
      Log.w(TAG, "resolveWineTailCapture: app context unavailable; tail disabled", t);
    }
    return null;
  }

  private static void emitDebugLine(String line) {
    synchronized (debugCallbacks) {
      if (!debugCallbacks.isEmpty())
        for (Callback<String> callback : debugCallbacks) callback.call(line);
    }
  }

  private static void startDebugTailThread(final File file, final java.lang.Process process) {
    Thread thread =
        new Thread(
            () -> {
              try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
              } catch (Throwable ignored) {
              }
              try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                ByteArrayOutputStream line = new ByteArrayOutputStream(256);
                byte[] buf = new byte[8192];
                boolean finalPass = false;
                while (true) {
                  int n = raf.read(buf);
                  if (n > 0) {
                    for (int i = 0; i < n; i++) {
                      byte b = buf[i];
                      if (b == '\n') {
                        emitDebugLine(new String(line.toByteArray(), StandardCharsets.UTF_8));
                        line.reset();
                      } else if (b != '\r') {
                        line.write(b);
                      }
                    }
                  } else if (finalPass) {
                    if (line.size() > 0)
                      emitDebugLine(new String(line.toByteArray(), StandardCharsets.UTF_8));
                    break;
                  } else {
                    boolean alive;
                    try {
                      process.exitValue();
                      alive = false;
                    } catch (IllegalThreadStateException ex) {
                      alive = true;
                    }
                    if (alive) Thread.sleep(40);
                    else finalPass = true;
                  }
                }
              } catch (Exception e) {
                Log.e("ProcessHelper", "Error in debug tail thread", e);
              } finally {
                try {
                  file.delete();
                } catch (Exception ignored) {
                }
              }
            },
            "ProcessDebugTail");
    thread.setDaemon(true);
    thread.start();
  }

  private static void createWaitForThread(
      java.lang.Process process, final Callback<Integer> terminationCallback) {
    new Thread(
            () -> {
              try {
                int status = process.waitFor();
                drainDeadChildren("process waitFor");
                terminationCallback.call(status);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Log.e("ProcessHelper", "Error waiting for process termination", e);
              }
            },
            "ProcessWaitFor")
        .start();
  }

  public static void removeAllDebugCallbacks() {
    synchronized (debugCallbacks) {
      debugCallbacks.clear();
      if (PRINT_DEBUG) Log.d("ProcessHelper", "All debug callbacks removed");
    }
  }

  public static void addDebugCallback(Callback<String> callback) {
    synchronized (debugCallbacks) {
      if (!debugCallbacks.contains(callback)) debugCallbacks.add(callback);
      if (PRINT_DEBUG) Log.d("ProcessHelper", "Added debug callback: " + callback.toString());
    }
  }

  public static void removeDebugCallback(Callback<String> callback) {
    synchronized (debugCallbacks) {
      debugCallbacks.remove(callback);
      if (PRINT_DEBUG) Log.d("ProcessHelper", "Removed debug callback: " + callback.toString());
    }
  }

  /**
   * Splits a command into ProcessBuilder arguments. Quotes group a single argument and are
   * syntactic only: they must not be passed literally to the child process. Backslash escapes
   * whitespace and quote characters; shell expansion and operators are intentionally not run.
   */
  public static String[] splitCommand(String command) {
    ArrayList<String> result = new ArrayList<>();
    StringBuilder value = new StringBuilder();
    char quote = 0;
    boolean escaping = false;
    boolean tokenStarted = false;

    for (int i = 0; i < command.length(); i++) {
      char current = command.charAt(i);
      if (escaping) {
        value.append(current);
        escaping = false;
        tokenStarted = true;
        continue;
      }

      if (current == '\\' && quote != '\'') {
        char next = i + 1 < command.length() ? command.charAt(i + 1) : '\0';
        boolean escapesNext = quote == '"'
            ? (next == '"' || next == '\\')
            : (Character.isWhitespace(next) || next == '"' || next == '\'' || next == '\\');
        if (escapesNext) {
          escaping = true;
        } else {
          // Preserve Windows path separators such as C:\Program Files\game.exe.
          value.append(current);
        }
        tokenStarted = true;
        continue;
      }

      if (quote != 0) {
        if (current == quote) {
          quote = 0;
        } else {
          value.append(current);
        }
        tokenStarted = true;
        continue;
      }

      if (current == '"' || current == '\'') {
        quote = current;
        tokenStarted = true;
      } else if (Character.isWhitespace(current)) {
        if (tokenStarted) {
          result.add(value.toString());
          value.setLength(0);
          tokenStarted = false;
        }
      } else {
        value.append(current);
        tokenStarted = true;
      }
    }

    if (escaping) value.append('\\');
    if (quote != 0) throw new IllegalArgumentException("Unterminated quote in command");
    if (tokenStarted) result.add(value.toString());
    return result.toArray(new String[0]);
  }

  public static String getAffinityMaskAsHexString(String cpuList) {
    String[] values = cpuList.split(",");
    int affinityMask = 0;
    for (String value : values) {
      byte index = Byte.parseByte(value);
      if (index >= 0 && index < Integer.SIZE) affinityMask |= 1 << index;
    }
    return Integer.toHexString(affinityMask);
  }

  public static int getAffinityMask(String cpuList) {
    if (cpuList == null || cpuList.isEmpty()) return 0;
    String[] values = cpuList.split(",");
    int affinityMask = 0;
    for (String value : values) {
      String v = value.trim().replaceAll("[^0-9]", "");
      if (v.isEmpty()) continue;
      byte index = Byte.parseByte(v);
      if (index >= 0 && index < Integer.SIZE) affinityMask |= 1 << index;
    }
    return affinityMask;
  }

  public static int getAffinityMask(boolean[] cpuList) {
    int affinityMask = 0;
    for (int i = 0; i < cpuList.length; i++) {
      if (i >= Integer.SIZE) break;
      if (cpuList[i]) affinityMask |= 1 << i;
    }
    return affinityMask;
  }

  public static int getAffinityMask(int from, int to) {
    int affinityMask = 0;
    for (int i = Math.max(0, from); i < to && i < Integer.SIZE; i++) affinityMask |= 1 << i;
    return affinityMask;
  }

  private static final int EFFICIENCY_CORE_PERCENT = 70;
  private static volatile int[] cpuCapacities = null;

  private static int readCpuInt(String path) {
    try (BufferedReader reader = new BufferedReader(new java.io.FileReader(path))) {
      String line = reader.readLine();
      return line != null ? Integer.parseInt(line.trim()) : 0;
    } catch (Exception e) {
      return 0;
    }
  }

  private static int[] getCpuCapacities() {
    int[] cached = cpuCapacities;
    if (cached != null) return cached;
    int count = Math.min(Runtime.getRuntime().availableProcessors(), Integer.SIZE);
    int[] values = new int[count];
    boolean any = false;
    for (int i = 0; i < count; i++) {
      int value = readCpuInt("/sys/devices/system/cpu/cpu" + i + "/cpufreq/cpuinfo_max_freq");
      if (value <= 0) value = readCpuInt("/sys/devices/system/cpu/cpu" + i + "/cpu_capacity");
      values[i] = value;
      if (value > 0) any = true;
    }
    if (!any) values = new int[0];
    cpuCapacities = values;
    return values;
  }

  public static boolean[] getPerformanceCores() {
    int count = Math.min(Runtime.getRuntime().availableProcessors(), Integer.SIZE);
    boolean[] cores = new boolean[count];
    Arrays.fill(cores, true);
    int[] capacities = getCpuCapacities();
    if (capacities.length != count) return cores;

    int peak = 0;
    for (int capacity : capacities) peak = Math.max(peak, capacity);
    if (peak <= 0) return cores;

    int kept = 0;
    for (int i = 0; i < count; i++) {
      cores[i] = capacities[i] <= 0 || capacities[i] * 100L >= (long) peak * EFFICIENCY_CORE_PERCENT;
      if (cores[i]) kept++;
    }
    if (kept == 0) Arrays.fill(cores, true);
    return cores;
  }

  public static String getPerformanceCPUList() {
    boolean[] cores = getPerformanceCores();
    StringBuilder cpuList = new StringBuilder();
    for (int i = 0; i < cores.length; i++) {
      if (!cores[i]) continue;
      if (cpuList.length() > 0) cpuList.append(',');
      cpuList.append(i);
    }
    return cpuList.toString();
  }

  public static int getEfficiencyCoreMask() {
    boolean[] cores = getPerformanceCores();
    int mask = 0;
    for (int i = 0; i < cores.length; i++) if (!cores[i]) mask |= 1 << i;
    return mask;
  }

  public static ArrayList<String> listRunningWineProcesses() {
    File proc = new File("/proc");
    String[] allPids;
    ArrayList<String> filteredPids = new ArrayList<String>();
    allPids =
        proc.list(
            new FilenameFilter() {
              public boolean accept(File proc, String filename) {
                return new File(proc, filename).isDirectory() && filename.matches("[0-9]+");
              }
            });

    if (allPids == null) {
      return filteredPids;
    }

    for (String pid : allPids) {
      String statData = readProcStat(proc, pid);
      String cmdlineData = readProcCmdline(proc, pid);
      String normalized = (statData + " " + cmdlineData).toLowerCase(Locale.ROOT);
      if (isSessionProcess(proc, pid, normalized) && !filteredPids.contains(pid)) filteredPids.add(pid);
    }
    return filteredPids;
  }

  public static ArrayList<String> listRunningWineProcessDetails() {
    File proc = new File("/proc");
    String[] allPids =
        proc.list(
            new FilenameFilter() {
              public boolean accept(File proc, String filename) {
                return new File(proc, filename).isDirectory() && filename.matches("[0-9]+");
              }
            });
    ArrayList<String> details = new ArrayList<>();
    if (allPids == null) return details;

    for (String pid : allPids) {
      String statData = readProcStat(proc, pid);
      String cmdlineData = readProcCmdline(proc, pid);
      String normalized = (statData + " " + cmdlineData).toLowerCase(Locale.ROOT);
      if (!isSessionProcess(proc, pid, normalized)) continue;

      String name = getStatProcessName(statData);
      String command = cmdlineData.trim();
      String detail =
          pid
              + " "
              + (!name.isEmpty() ? name : "<unknown>")
              + (!command.isEmpty() ? " :: " + command : "");
      details.add(trimProcessDetail(detail));
    }
    return details;
  }

  private static boolean isSessionProcess(File proc, String pid, String normalizedProcessData) {
    for (String filter : SESSION_PROCESS_FILTERS) {
      if (normalizedProcessData.contains(filter)) return true;
    }
    for (String filter : SESSION_COMM_FILTERS) {
      if (normalizedProcessData.contains(filter)) return isSessionHelper(proc, pid);
    }
    return false;
  }

  /**
   * Whether {@code pid} is a helper of this app's own session: this app's uid, and not this process.
   * A process name matched on its own says nothing about who owns it, and a match the session cannot
   * signal would leave every teardown waiting out its timeout on a process that never goes away.
   * WebView's renderers carry Chromium's names too, but they run under an isolated uid of their own.
   */
  private static boolean isSessionHelper(File proc, String pid) {
    if (pid.equals(Integer.toString(Process.myPid()))) return false;
    try (FileInputStream fr = new FileInputStream(proc + "/" + pid + "/status");
        BufferedReader br = new BufferedReader(new InputStreamReader(fr))) {
      String line;
      while ((line = br.readLine()) != null) {
        if (!line.startsWith("Uid:")) continue;
        String[] fields = line.trim().split("\\s+");
        return fields.length > 1 && Integer.parseInt(fields[1]) == Process.myUid();
      }
    } catch (IOException | RuntimeException e) {
      // Another app's process, or one that exited while it was being read.
    }
    return false;
  }

  private static String readProcStat(File proc, String pid) {
    try (FileInputStream fr = new FileInputStream(proc + "/" + pid + "/stat");
        BufferedReader br = new BufferedReader(new InputStreamReader(fr))) {
      String line = br.readLine();
      return line != null ? line : "";
    } catch (IOException e) {
      return "";
    }
  }

  private static String readProcCmdline(File proc, String pid) {
    try (FileInputStream fr = new FileInputStream(proc + "/" + pid + "/cmdline")) {
      ByteArrayOutputStream buffer = new ByteArrayOutputStream();
      byte[] data = new byte[8192];
      int nRead;
      while ((nRead = fr.read(data)) != -1) buffer.write(data, 0, nRead);
      return new String(buffer.toByteArray(), StandardCharsets.UTF_8).replace('\0', ' ');
    } catch (IOException e) {
      return "";
    }
  }

  public static String readProcCmdline(String pid) {
    return readProcCmdline(new File("/proc"), pid);
  }

  private static String getStatProcessName(String statData) {
    int start = statData.indexOf('(');
    int end = statData.lastIndexOf(')');
    if (start < 0 || end <= start) return "";
    return statData.substring(start + 1, end);
  }

  private static String trimProcessDetail(String detail) {
    if (detail.length() <= MAX_PROCESS_DETAIL_LENGTH) return detail;
    return detail.substring(0, MAX_PROCESS_DETAIL_LENGTH - 3) + "...";
  }

  public static void setBackgroundPauseMode(BackgroundPauseMode mode) {
    backgroundPauseMode = mode != null ? mode : BackgroundPauseMode.GAME_ONLY;
  }

  public static BackgroundPauseMode getBackgroundPauseMode() {
    return backgroundPauseMode;
  }

  public static boolean areProcessesPaused() { return areProcessesPaused; }

  private static String readProcFile(String path) {
    try {
      return new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)));
    } catch (Exception e) {
      return null;
    }
  }
}
