package com.winlator.cmod.runtime.display.renderer;

import com.winlator.cmod.runtime.display.renderer.effects.Effect;
import java.util.ArrayList;
import java.util.List;

/**
 * Holds the active list of post-process effects in the order they should be applied.
 * The Vulkan renderer reads this list each frame and runs the corresponding shader pipelines.
 *
 * <p>Public API is unchanged from the previous OpenGL implementation so callers
 * (e.g. {@code XServerDisplayActivity}) continue to work without modification.
 */
public class EffectComposer {
    private final List<Effect> effects = new ArrayList<>();
    private final VulkanRenderer renderer;
    private Effect[] cachedSnapshot = new Effect[0];

    public EffectComposer(VulkanRenderer renderer) {
        this.renderer = renderer;
    }

    /**
     * Effects are singletons by type in the post-processing chain. Re-applying
     * settings often creates a fresh Java object; identity-only de-duplication
     * allowed two instances of the same shader to accumulate and be executed
     * repeatedly. Replace the existing type in-place instead.
     */
    public synchronized void addEffect(Effect effect) {
        if (effect == null) return;
        int existingIndex = indexOfType(effect.getClass());
        if (existingIndex >= 0) {
            if (effects.get(existingIndex) == effect) {
                requestRender();
                return;
            }
            effects.set(existingIndex, effect);
        } else {
            effects.add(effect);
        }
        cachedSnapshot = effects.toArray(new Effect[0]);
        requestRender();
    }

    public synchronized void addEffectFirst(Effect effect) {
        if (effect == null) return;
        int existingIndex = indexOfType(effect.getClass());
        if (existingIndex == 0 && effects.get(0) == effect) {
            requestRender();
            return;
        }
        if (existingIndex >= 0) effects.remove(existingIndex);
        effects.add(0, effect);
        cachedSnapshot = effects.toArray(new Effect[0]);
        requestRender();
    }

    private int indexOfType(Class<? extends Effect> effectClass) {
        for (int i = 0; i < effects.size(); i++) {
            if (effects.get(i).getClass() == effectClass) return i;
        }
        return -1;
    }

    public synchronized void removeEffect(Effect effect) {
        if (effect == null) return;
        if (effects.remove(effect)) {
            cachedSnapshot = effects.toArray(new Effect[0]);
        }
        requestRender();
    }

    @SuppressWarnings("unchecked")
    public synchronized <T extends Effect> T getEffect(Class<T> effectClass) {
        for (Effect e : effects) {
            if (e.getClass() == effectClass) return (T) e;
        }
        return null;
    }

    public synchronized boolean hasEffects() {
        return !effects.isEmpty();
    }

    /** Snapshot the active effects for the renderer's per-frame consumption. */
    public synchronized Effect[] snapshot() {
        return cachedSnapshot;
    }

    private void requestRender() {
        if (renderer != null && renderer.xServerView != null) {
            renderer.xServerView.requestRender();
        }
    }
}
