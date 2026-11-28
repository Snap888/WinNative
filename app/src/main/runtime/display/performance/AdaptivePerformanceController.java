package com.winlator.cmod.runtime.display.performance;

import android.app.Activity;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PerformanceHintManager;
import android.os.Process;
import android.util.Log;
import android.view.FrameMetrics;
import android.view.Window;

/** ADPF hints for the Android activity window workload; does not claim to measure guest GPU time. */
public final class AdaptivePerformanceController implements AutoCloseable {
    private static final String TAG = "WinNativeADPF";
    private final Activity activity;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private PerformanceHintManager hintManager;
    private PerformanceHintManager.Session hintSession;
    private Window.OnFrameMetricsAvailableListener metricsListener;
    private long targetDurationNs = 16_666_667L;
    private boolean running;

    public AdaptivePerformanceController(Activity activity) { this.activity = activity; }

    public void start() {
        if (running || Build.VERSION.SDK_INT < 31 || activity.isFinishing() || activity.isDestroyed()) return;
        try {
            hintManager = activity.getSystemService(PerformanceHintManager.class);
            if (hintManager == null) return;
            hintSession = hintManager.createHintSession(new int[]{Process.myTid()}, targetDurationNs);
            if (hintSession == null) return;
            metricsListener = (window, metrics, dropCount) -> {
                // Report measured app-thread work, not TOTAL_DURATION (which also includes
                // GPU/compositor waiting and would mislead the CPU scheduler).
                long actual = metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION)
                        + metrics.getMetric(FrameMetrics.ANIMATION_DURATION)
                        + metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
                        + metrics.getMetric(FrameMetrics.DRAW_DURATION)
                        + metrics.getMetric(FrameMetrics.SYNC_DURATION)
                        + metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION);
                PerformanceHintManager.Session session = hintSession;
                if (session != null && actual > 0L) {
                    try { session.reportActualWorkDuration(actual); }
                    catch (RuntimeException e) { Log.w(TAG, "ADPF report rejected", e); }
                }
            };
            activity.getWindow().addOnFrameMetricsAvailableListener(metricsListener, mainHandler);
            running = true;
            Log.i(TAG, "ADPF active: tid=" + Process.myTid() + " targetNs=" + targetDurationNs);
        } catch (Throwable t) {
            Log.w(TAG, "ADPF unavailable; thermal frame-generation policy remains active", t);
            stop();
        }
    }

    /** Input cadence is display refresh divided by generated multiplier (e.g. 120/2 = 60 Hz). */
    public void setTargetFrameRate(float displayHz, int generatedMultiplier) {
        if (displayHz <= 0f) return;
        int multiplier = Math.max(1, Math.min(4, generatedMultiplier));
        double inputHz = Math.max(1.0, displayHz / multiplier);
        long next = Math.max(1_000_000L, (long)(1_000_000_000.0 / inputHz));
        targetDurationNs = next;
        PerformanceHintManager.Session session = hintSession;
        if (session != null) {
            try { session.updateTargetWorkDuration(next); }
            catch (RuntimeException e) { Log.w(TAG, "ADPF target update rejected", e); }
        }
    }

    public void setThermalStatus(int status) {
        PerformanceHintManager.Session session = hintSession;
        if (session == null || Build.VERSION.SDK_INT < 35) return;
        try {
            session.setPreferPowerEfficiency(status >= android.os.PowerManager.THERMAL_STATUS_MODERATE);
        } catch (Throwable t) { Log.w(TAG, "ADPF power-efficiency hint unavailable", t); }
    }

    public void stop() {
        if (metricsListener != null) {
            try { activity.getWindow().removeOnFrameMetricsAvailableListener(metricsListener); }
            catch (Throwable ignored) {}
            metricsListener = null;
        }
        PerformanceHintManager.Session session = hintSession;
        hintSession = null;
        running = false;
        if (session != null) try { session.close(); } catch (Throwable ignored) {}
    }
    @Override public void close() { stop(); }
}
