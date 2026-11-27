package com.winlator.cmod.runtime.display.renderer.effects;

/** Wint/5.0 CASLite adaptive edge-aware sharpening (not AMD FidelityFX CAS). */
public final class CASLiteEffect extends Effect {
    private float strength = 0.5f;
    public void setStrength(float value) { strength = Math.max(0.0f, Math.min(1.0f, value)); }
    @Override public int getNativeType() { return TYPE_CASLITE; }
    @Override public void writeParams(float[] out, int offset) {
        out[offset] = 2.0f; out[offset + 1] = strength;
        out[offset + 2] = 0.0f; out[offset + 3] = 0.0f;
    }
}
