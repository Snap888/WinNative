#version 450

layout(location = 0) in vec2 vUV;
layout(location = 0) out vec4 outColor;

layout(set = 0, binding = 0) uniform sampler2D srcTexture;
layout(push_constant) uniform PC {
    float xform[6];
    vec2 viewSize;
    vec4 uvRect;
    int swapRB;
    int scaleFilter;
    int dlsEnabled;
    float dlsStrength;
    int casLiteEnabled;
    float casLiteStrength;
} pc;

float luma709(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

vec2 clampSourceUv(vec2 uv, ivec2 size) {
    vec2 halfTexel = 0.5 / vec2(size);
    vec2 lo = min(pc.uvRect.xy, pc.uvRect.zw) + halfTexel;
    vec2 hi = max(pc.uvRect.xy, pc.uvRect.zw) - halfTexel;
    hi = max(hi, lo);
    return clamp(uv, lo, hi);
}

vec3 sampleSource(vec2 uv) {
    ivec2 size = max(textureSize(srcTexture, 0), ivec2(1));
    return texture(srcTexture, clampSourceUv(uv, size)).rgb;
}

float cubicWeight(float x) {
    x = abs(x);
    if (x <= 1.0) return 1.5 * x * x * x - 2.5 * x * x + 1.0;
    if (x < 2.0) return -0.5 * x * x * x + 2.5 * x * x - 4.0 * x + 2.0;
    return 0.0;
}

// Software Catmull-Rom makes the bicubic option independent of
// VK_EXT_filter_cubic support on the selected Turnip driver.
vec3 sampleCatmullRom(vec2 uv) {
    ivec2 size = max(textureSize(srcTexture, 0), ivec2(1));
    vec2 clampedUv = clampSourceUv(uv, size);
    vec2 p = clampedUv * vec2(size) - 0.5;
    ivec2 base = ivec2(floor(p));
    vec2 f = fract(p);
    ivec2 minPixel = ivec2(ceil(min(pc.uvRect.xy, pc.uvRect.zw) * vec2(size) - 0.5));
    ivec2 maxPixel = ivec2(floor(max(pc.uvRect.xy, pc.uvRect.zw) * vec2(size) - 0.5));
    minPixel = clamp(minPixel, ivec2(0), size - ivec2(1));
    maxPixel = clamp(max(maxPixel, minPixel), ivec2(0), size - ivec2(1));

    vec3 sum = vec3(0.0);
    float total = 0.0;
    for (int y = -1; y <= 2; ++y) {
        float wy = cubicWeight(float(y) - f.y);
        for (int x = -1; x <= 2; ++x) {
            float weight = wy * cubicWeight(float(x) - f.x);
            ivec2 coord = clamp(base + ivec2(x, y), minPixel, maxPixel);
            sum += texture(srcTexture, (vec2(coord) + 0.5) / vec2(size)).rgb * weight;
            total += weight;
        }
    }
    return clamp(sum / max(abs(total), 1.0e-5), 0.0, 1.0);
}

// Match the Wint 5.0 source-space DLS kernel. This runs while the original
// X11 texture is being drawn, before its pixels are stretched to the output.
vec3 sampleDLS(vec2 uv) {
    vec2 texel = 1.0 / vec2(max(textureSize(srcTexture, 0), ivec2(1)));
    vec3 orig = sampleSource(uv);
    float sharp = clamp(pc.dlsStrength, 0.0, 1.0);
    float saturation = 1.0 + sharp * 0.20;
    float contrast = 1.0 + sharp * 0.12;
    float amount = sharp * 1.2;

    vec3 graded = clamp((orig - 0.5) * contrast + 0.5, 0.0, 1.0);
    float gray = dot(graded, vec3(0.299, 0.587, 0.114));
    graded = mix(vec3(gray), graded, saturation);

    vec3 blur = (
        sampleSource(uv + vec2(0.0, -texel.y)) +
        sampleSource(uv + vec2(0.0,  texel.y)) +
        sampleSource(uv + vec2(-texel.x, 0.0)) +
        sampleSource(uv + vec2( texel.x, 0.0))
    ) * 0.25;
    return clamp(graded + (orig - blur) * amount, 0.0, 1.0);
}

vec3 sampleAfterDLS(vec2 uv) {
    return pc.dlsEnabled != 0 ? sampleDLS(uv) : sampleSource(uv);
}

// Wint 5.0 CASLite adaptive sharpen, evaluated on source-texel spacing.
// When DLS is also enabled, its result is fed into this neighbourhood so
// the two enabled effects keep their intended order without a full-screen
// post-upscale sharpening pass.
vec3 sampleCASLite(vec2 uv) {
    vec2 texel = 1.0 / vec2(max(textureSize(srcTexture, 0), ivec2(1)));
    vec3 center = sampleAfterDLS(uv);
    vec3 n = sampleAfterDLS(uv + vec2(0.0, -texel.y));
    vec3 s = sampleAfterDLS(uv + vec2(0.0,  texel.y));
    vec3 w = sampleAfterDLS(uv + vec2(-texel.x, 0.0));
    vec3 e = sampleAfterDLS(uv + vec2( texel.x, 0.0));

    vec3 localMin = min(center, min(min(n, s), min(w, e)));
    vec3 localMax = max(center, max(max(n, s), max(w, e)));
    vec3 blur = (n + s + w + e) * 0.25;
    float edge = clamp(luma709(localMax - localMin) * 2.4, 0.0, 1.0);
    float adaptive = mix(1.0, 0.38, edge);
    float amount = mix(0.22, 0.90, clamp(pc.casLiteStrength, 0.0, 1.0));
    return clamp(center + (center - blur) * amount * adaptive, 0.0, 1.0);
}

void main() {
    vec3 color;
    if (pc.dlsEnabled != 0 || pc.casLiteEnabled != 0) {
        color = pc.casLiteEnabled != 0 ? sampleCASLite(vUV) : sampleDLS(vUV);
    } else if (pc.scaleFilter == 3) {
        color = sampleCatmullRom(vUV);
    } else {
        // Modes 1 and 2 are nearest and linear via the bound sampler.
        // Mode 0 keeps the renderer's default linear reconstruction.
        color = sampleSource(vUV);
    }

    if (pc.swapRB != 0) color = color.bgr;
    outColor = vec4(color, 1.0);
}
