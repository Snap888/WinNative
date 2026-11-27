#version 450
layout(location = 0) in vec2 vUV;
layout(location = 0) out vec4 outColor;
layout(set = 0, binding = 0) uniform sampler2D screenTexture;
layout(push_constant) uniform PC { vec2 resolution; float strength; float p1; float p2; float mode; } pc;

float luma709(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
float luma601(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

struct Neighborhood {
    vec3 center;
    vec3 lo;
    vec3 hi;
    vec3 blur;
    float edge;
};
Neighborhood gatherNeighborhood(vec2 uv, vec2 t) {
    Neighborhood n;
    vec3 c  = texture(screenTexture, uv).rgb;
    vec3 n0 = texture(screenTexture, uv + vec2(0.0, -t.y)).rgb;
    vec3 s0 = texture(screenTexture, uv + vec2(0.0,  t.y)).rgb;
    vec3 w0 = texture(screenTexture, uv + vec2(-t.x, 0.0)).rgb;
    vec3 e0 = texture(screenTexture, uv + vec2( t.x, 0.0)).rgb;
    vec3 nw = texture(screenTexture, uv + vec2(-t.x, -t.y)).rgb;
    vec3 ne = texture(screenTexture, uv + vec2( t.x, -t.y)).rgb;
    vec3 sw = texture(screenTexture, uv + vec2(-t.x,  t.y)).rgb;
    vec3 se = texture(screenTexture, uv + vec2( t.x,  t.y)).rgb;

    n.center = c;
    n.lo = min(c, min(min(n0, s0), min(min(w0, e0), min(min(nw, ne), min(sw, se)))));
    n.hi = max(c, max(max(n0, s0), max(max(w0, e0), max(max(nw, ne), max(sw, se)))));
    // 3x3 tent-like kernel: more weight on axial samples, less on diagonals.
    n.blur = (n0 + s0 + w0 + e0) * 0.18 + (nw + ne + sw + se) * 0.07;
    float gx = abs(luma709(e0) - luma709(w0));
    float gy = abs(luma709(s0) - luma709(n0));
    float range = luma709(n.hi - n.lo);
    n.edge = clamp(max(gx, gy) * 2.8 + range * 0.35, 0.0, 1.0);
    return n;
}

vec3 antiRinging(vec3 value, Neighborhood n, float strength) {
    // Keep a small overshoot allowance so sharpening remains visible without bright/dark halos.
    float margin = 0.006 + 0.018 * clamp(strength, 0.0, 1.0);
    return clamp(value, max(vec3(0.0), n.lo - margin), min(vec3(1.0), n.hi + margin));
}

vec3 applyDLS(vec2 uv, float strength, vec2 texel) {
    Neighborhood n = gatherNeighborhood(uv, texel);
    float s = clamp(strength, 0.0, 1.0);
    // Keep Wint 5.0's contrast/saturation/detail response, with edge-aware gain and
    // local anti-ringing protection added around the original DLS reconstruction.
    float saturation = 1.0 + s * 0.20;
    float contrast = 1.0 + s * 0.12;
    float sharp = s * 1.2;
    vec3 graded = clamp((n.center - 0.5) * contrast + 0.5, 0.0, 1.0);
    graded = mix(vec3(luma601(graded)), graded, saturation);
    float edgeProtection = mix(1.0, 0.78, n.edge);
    vec3 result = graded + (n.center - n.blur) * sharp * edgeProtection;
    return antiRinging(clamp(result, 0.0, 1.0), n, s);
}

vec3 applyCASLite(vec2 uv, float strength, vec2 texel) {
    Neighborhood n = gatherNeighborhood(uv, texel);
    float s = clamp(strength, 0.0, 1.0);
    float amount = mix(0.22, 0.90, s);
    // Protect strong silhouettes while retaining more mid-frequency texture than a
    // plain cross blur. The local range clamp prevents overshoot around UI/text edges.
    float adaptive = mix(1.0, 0.42, n.edge);
    vec3 result = n.center + (n.center - n.blur) * amount * adaptive;
    return antiRinging(clamp(result, 0.0, 1.0), n, s);
}

void main() {
    vec2 texel = 1.0 / max(pc.resolution, vec2(1.0));
    float strength = clamp(pc.strength, 0.0, 1.0);
    vec3 result;
    if (pc.mode < 1.5) result = applyDLS(vUV, strength, texel);
    else result = applyCASLite(vUV, strength, texel);
    outColor = vec4(result, 1.0);
}
