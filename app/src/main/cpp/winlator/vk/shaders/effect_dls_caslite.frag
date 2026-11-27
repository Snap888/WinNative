#version 450
layout(location = 0) in vec2 vUV;
layout(location = 0) out vec4 outColor;
layout(set = 0, binding = 0) uniform sampler2D screenTexture;
layout(push_constant) uniform PC { vec2 resolution; float strength; float p1; float p2; float mode; } pc;

float luma(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

vec3 adjustSaturation(vec3 c, float amount) {
    float y = luma(c);
    return clamp(mix(vec3(y), c, amount), 0.0, 1.0);
}

vec3 adjustContrast(vec3 c, float amount) {
    return clamp((c - 0.5) * amount + 0.5, 0.0, 1.0);
}

vec3 blurCross(vec2 uv, vec2 texel) {
    return (texture(screenTexture, uv + vec2(0.0, -texel.y)).rgb
          + texture(screenTexture, uv + vec2(0.0,  texel.y)).rgb
          + texture(screenTexture, uv + vec2(-texel.x, 0.0)).rgb
          + texture(screenTexture, uv + vec2( texel.x, 0.0)).rgb) * 0.25;
}

// Wint 5.0 legacy CASLite reconstruction. Keep the original 4-tap cross,
// edge metric and adaptive response: the previous 3x3/anti-ringing variant
// suppressed mid-frequency detail and made individual source pixels stand out.
vec3 adaptiveSharpen(vec2 uv, float amount) {
    vec2 texel = 1.0 / max(pc.resolution, vec2(1.0));
    vec3 c = texture(screenTexture, uv).rgb;
    vec3 n = texture(screenTexture, uv + vec2(0.0, -texel.y)).rgb;
    vec3 s = texture(screenTexture, uv + vec2(0.0,  texel.y)).rgb;
    vec3 w = texture(screenTexture, uv + vec2(-texel.x, 0.0)).rgb;
    vec3 e = texture(screenTexture, uv + vec2( texel.x, 0.0)).rgb;
    vec3 localMin = min(c, min(min(n, s), min(w, e)));
    vec3 localMax = max(c, max(max(n, s), max(w, e)));
    vec3 range = localMax - localMin;
    vec3 blur = (n + s + w + e) * 0.25;
    float edge = clamp(luma(range) * 2.4, 0.0, 1.0);
    float adaptive = mix(1.0, 0.38, edge);
    return clamp(c + (c - blur) * amount * adaptive, 0.0, 1.0);
}

// Wint 5.0 DLS: original contrast/saturation/detail balance, without
// additional edge suppression or a local 3x3 clamp.
vec3 applyDLS(vec2 uv, float sharp) {
    vec2 texel = 1.0 / max(pc.resolution, vec2(1.0));
    float SAT = 1.0 + sharp * 0.20;
    float CON = 1.0 + sharp * 0.12;
    float SHARP = sharp * 1.2;
    vec3 orig = texture(screenTexture, uv).rgb;
    vec3 c = clamp((orig - 0.5) * CON + 0.5, 0.0, 1.0);
    float gray = dot(c, vec3(0.299, 0.587, 0.114));
    c = mix(vec3(gray), c, SAT);
    vec3 blur = blurCross(uv, texel);
    return clamp(c + (orig - blur) * SHARP, 0.0, 1.0);
}

// Wint 5.0 CASLite uses the same legacy adaptive-sharpen kernel and
// strength curve; this is intentionally not AMD FidelityFX CAS.
vec3 applyCASLite(vec2 uv, float strength) {
    return adaptiveSharpen(uv, mix(0.22, 0.90, clamp(strength, 0.0, 1.0)));
}

void main() {
    vec2 uv = vUV;
    float sharp = clamp(pc.strength, 0.0, 1.0);
    vec3 rgb = (pc.mode < 1.5)
        ? applyDLS(uv, sharp)
        : applyCASLite(uv, sharp);
    outColor = vec4(rgb, 1.0);
}
