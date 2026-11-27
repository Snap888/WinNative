package com.winlator.cmod.runtime.display.renderer.effects;

/** Wint/5.0 Dynamic Luma Sharpening post effect. */
public final class DLSEffect extends Effect {
    private float strength = 0.5f;
    public void setStrength(float value) { strength = Math.max(0.0f, Math.min(1.0f, value)); }
    @Override public int getNativeType() { return TYPE_DLS; }
    @Override public void writeParams(float[] out, int offset) {
        out[offset] = 1.0f; out[offset + 1] = strength;
        out[offset + 2] = 0.0f; out[offset + 3] = 0.0f;
    }
}
