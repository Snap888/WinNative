package com.winlator.cmod.runtime.display.performance;

import android.os.PowerManager;

/**
 * Conservative thermal budgets shared by X11 and Wayland.
 *
 * Percentages are workload budgets, not clock controls: Android does not expose a public
 * per-app API for setting GPU/NPU frequencies. GPU budget is consumed by frame-generation
 * flow quality; CPU budget selects ADPF power-efficiency preference; NPU budget is diagnostic
 * and is consumed only by a separately supported NPU backend.
 */
public final class ThermalPerformancePolicy {
    private ThermalPerformancePolicy() {}

    public static final class Budget {
        public final int cpuPercent, gpuPercent, npuPercent;
        public final boolean preferPowerEfficiency;
        private Budget(int cpu, int gpu, int npu, boolean efficient) {
            cpuPercent=cpu; gpuPercent=gpu; npuPercent=npu;
            preferPowerEfficiency=efficient;
        }
        @Override public String toString() {
            return "CPU="+cpuPercent+"% GPU="+gpuPercent+"% NPU="+npuPercent
                    +"% powerEfficiency="+preferPowerEfficiency;
        }
    }

    public static Budget forStatus(int status) {
        if (status >= PowerManager.THERMAL_STATUS_SHUTDOWN)
            return new Budget(0, 0, 0, true);
        if (status >= PowerManager.THERMAL_STATUS_EMERGENCY)
            return new Budget(35, 25, 25, true);
        if (status >= PowerManager.THERMAL_STATUS_CRITICAL)
            return new Budget(55, 45, 50, true);
        if (status >= PowerManager.THERMAL_STATUS_SEVERE)
            return new Budget(75, 65, 70, true);
        if (status >= PowerManager.THERMAL_STATUS_MODERATE)
            return new Budget(90, 85, 90, true);
        if (status >= PowerManager.THERMAL_STATUS_LIGHT)
            return new Budget(95, 92, 95, false);
        return new Budget(100, 100, 100, false);
    }
}
