package com.winlator.cmod.runtime.display;

public final class SGSRResolutionUtils {
    private SGSRResolutionUtils() {}

    public static float getUpscaleFactor(int mode) {
        switch (mode) {
            case 1: return 1.0f;
            case 2: return 1.25f;
            case 3: return 1.3333334f;
            case 4: return 1.5f;
            case 5: return 1.6666667f;
            case 6: return 2.0f;
            default: return 1.0f;
        }
    }

    public static int clampUpscaleMode(int mode) {
        return Math.max(1, Math.min(6, mode));
    }

    public static int normalizeShortcutUpscaleMode(int mode) {
        return clampUpscaleMode(mode);
    }

    public static boolean modeAdjustsScreenSize(int mode) {
        return mode >= 2 && mode <= 6;
    }

    public static int[] parseScreenSize(String value) {
        if (value == null || value.isEmpty()) return null;
        String[] parts = value.split("x");
        if (parts.length != 2) return null;
        try {
            int width = Integer.parseInt(parts[0].trim());
            int height = Integer.parseInt(parts[1].trim());
            if (width <= 0 || height <= 0) return null;
            return new int[]{width, height};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static String applyRenderScale(String baseScreenSize, boolean sgsrEnabled, int mode) {
        if (baseScreenSize == null || baseScreenSize.isEmpty()) return baseScreenSize;
        if (!sgsrEnabled) return baseScreenSize;
        if (!modeAdjustsScreenSize(mode)) return baseScreenSize;

        float factor = getUpscaleFactor(mode);
        if (factor <= 1.0f) return baseScreenSize;

        int[] base = parseScreenSize(baseScreenSize);
        if (base == null) return baseScreenSize;

        int scaledW = Math.max(320, Math.round((float) base[0] / factor));
        int scaledH = Math.max(180, Math.round((float) base[1] / factor));
        return evenDimension(scaledW) + "x" + evenDimension(scaledH);
    }

    public static String applyRenderScale(String baseScreenSize, float renderScale) {
        if (baseScreenSize == null || baseScreenSize.isEmpty()) return baseScreenSize;
        int[] base = parseScreenSize(baseScreenSize);
        if (base == null) return baseScreenSize;
        float scale = Math.max(0.25f, Math.min(6.0f, renderScale));
        int scaledW = Math.max(320, Math.round(base[0] * scale));
        int scaledH = Math.max(180, Math.round(base[1] * scale));

        // 600% is an optional ceiling, not permission to request unbounded guest framebuffers.
        // Keep the aspect ratio while limiting each side and the total pixel budget.
        final int maxDimension = 4096;
        final long maxPixels = 12_000_000L;
        double cap = Math.min(1.0, Math.min(
                (double) maxDimension / scaledW,
                (double) maxDimension / scaledH));
        long pixels = (long) scaledW * (long) scaledH;
        if (pixels > maxPixels) cap = Math.min(cap, Math.sqrt((double) maxPixels / pixels));
        scaledW = Math.max(320, (int) Math.floor(scaledW * cap));
        scaledH = Math.max(180, (int) Math.floor(scaledH * cap));
        return evenDimension(scaledW) + "x" + evenDimension(scaledH);
    }

    private static int evenDimension(int value) {
        return (value & 1) == 0 ? value : value + 1;
    }
}
