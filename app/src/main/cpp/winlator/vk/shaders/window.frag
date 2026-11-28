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
    float fsrStrength;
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

// Apply the selected reconstruction filter before sharpening. Wint's DLS/CAS
// operates on the original drawable texture; the filter must therefore sample
// in source-texel space rather than sharpening the already enlarged framebuffer.
vec3 sampleFilteredSource(vec2 uv) {
    return pc.scaleFilter == 3 ? sampleCatmullRom(uv) : sampleSource(uv);
}


// Legacy WinNative 5.0 edge-adaptive FSR filter. The descriptor is the
// original drawable buffer (not the composed/offscreen render target).
vec3 sampleLegacyFSR(vec2 uv, float sharp) {
    vec2 texel = 1.0 / vec2(max(textureSize(srcTexture, 0), ivec2(1)));
    vec3 c = sampleSource(uv);
    vec3 t = sampleSource(uv + vec2(0.0, -texel.y));
    vec3 b = sampleSource(uv + vec2(0.0,  texel.y));
    vec3 l = sampleSource(uv + vec2(-texel.x, 0.0));
    vec3 r = sampleSource(uv + vec2( texel.x, 0.0));

    vec3 mnRGB = min(c, min(min(t, b), min(l, r)));
    vec3 mxRGB = max(c, max(max(t, b), max(l, r)));
    vec3 num = min(mnRGB, 1.0 - mxRGB);
    vec3 denom = mxRGB;
    vec3 wRGB = sqrt(clamp(num / max(denom, vec3(1.0e-4)), 0.0, 1.0));
    float w = (wRGB.r + wRGB.g + wRGB.b) * (1.0 / 3.0);
    float lobe = w * mix(-0.125, -0.200, clamp(sharp, 0.0, 1.0));
    return clamp((lobe * (t + b + l + r) + c) / (1.0 + 4.0 * lobe), 0.0, 1.0);
}


float legacyFastLanczos2(float x){float a=x-4.0;float b=x*a-a;a*=a;return b*a;}
vec2 legacyWeightY(float dx,float dy,float c,float std,float sf){float x=(dx*dx+dy*dy)*sf+clamp(abs(c)*std,0.0,1.0);float w=legacyFastLanczos2(x);return vec2(w,w*c);}

vec3 sampleLegacy50Edge(vec2 uv,float sharp,float threshold,float sf0,float sf1,float edge0,float edge1,float delta0,float delta1) {
    ivec2 iz=max(textureSize(srcTexture,0),ivec2(1)); vec2 sz=vec2(iz), st=1.0/sz;
    vec4 c=texture(srcTexture,clampSourceUv(uv,iz));
    vec2 p=uv*sz+vec2(-0.5,0.5), fl=floor(p), base=fl*st, f=p-fl;
    vec4 l=textureGather(srcTexture,clampSourceUv(base,iz),1);
    float vote=abs(l.z-l.y)+abs(c.g-l.y)+abs(c.g-l.z);
    if(vote<=threshold) return c.rgb;
    vec4 r=textureGather(srcTexture,clampSourceUv(base+vec2(2.0*st.x,0.0),iz),1), ud;
    ud.xy=textureGather(srcTexture,clampSourceUv(base+vec2(0.0,-st.y),iz),1).wz;
    ud.zw=textureGather(srcTexture,clampSourceUv(base+vec2(0.0, st.y),iz),1).yx;
    float mean=(l.y+l.z+r.x+r.w)*0.25;
    l-=vec4(mean); r-=vec4(mean); ud-=vec4(mean);
    float sum=abs(l.x)+abs(l.y)+abs(l.z)+abs(l.w)+abs(r.x)+abs(r.y)+abs(r.z)+abs(r.w)+abs(ud.x)+abs(ud.y)+abs(ud.z)+abs(ud.w);
    float std=2.181818/max(sum,1e-6), sf=mix(sf0,sf1,clamp(sharp,0.0,1.0));
    vec2 w;
    w=legacyWeightY(f.x,f.y+1.0,ud.x,std,sf)+legacyWeightY(f.x-1.0,f.y+1.0,ud.y,std,sf);
    w+=legacyWeightY(f.x-1.0,f.y-2.0,ud.z,std,sf)+legacyWeightY(f.x,f.y-2.0,ud.w,std,sf);
    w+=legacyWeightY(f.x+1.0,f.y-1.0,l.x,std,sf)+legacyWeightY(f.x,f.y-1.0,l.y,std,sf);
    w+=legacyWeightY(f.x,f.y,l.z,std,sf)+legacyWeightY(f.x+1.0,f.y,l.w,std,sf);
    w+=legacyWeightY(f.x-1.0,f.y-1.0,r.x,std,sf)+legacyWeightY(f.x-2.0,f.y-1.0,r.y,std,sf);
    w+=legacyWeightY(f.x-2.0,f.y,r.z,std,sf)+legacyWeightY(f.x-1.0,f.y,r.w,std,sf);
    float y=w.y/max(w.x,1e-6), hi=max(max(l.y,l.z),max(r.x,r.w))+mean, lo=min(min(l.y,l.z),min(r.x,r.w))+mean;
    float es=mix(edge0,edge1,clamp(sharp,0.0,1.0)); y=clamp(es*y+(1.0-es)*mean+mean,lo,hi);
    float md=mix(delta0,delta1,clamp(sharp,0.0,1.0))/255.0;
    return clamp(c.rgb+vec3(clamp(y-c.g,-md,md)),0.0,1.0);
}
float legacySinc(float x){x=abs(x);if(x<1e-5)return 1.0;float p=3.141592653589793*x;return sin(p)/p;}
float legacyLanczos2(float x){x=abs(x);return x>=2.0?0.0:legacySinc(x)*legacySinc(x*0.5);}
vec3 sampleLegacyLanczos2(vec2 uv){
    ivec2 z=max(textureSize(srcTexture,0),ivec2(1));vec2 p=uv*vec2(z)-0.5;ivec2 b=ivec2(floor(p));vec2 f=fract(p);
    vec3 sum=vec3(0.0);float total=0.0;
    for(int y=-1;y<=2;y++)for(int x=-1;x<=2;x++){float w=legacyLanczos2(float(x)-f.x)*legacyLanczos2(float(y)-f.y);ivec2 q=clamp(b+ivec2(x,y),ivec2(0),z-ivec2(1));sum+=texelFetch(srcTexture,q,0).rgb*w;total+=w;}
    return clamp(sum/max(abs(total),1e-6),0.0,1.0);
}

// Match the Wint 5.0 source-space DLS kernel.
vec3 sampleDLS(vec2 uv) {
    vec2 texel = 1.0 / vec2(max(textureSize(srcTexture, 0), ivec2(1)));
    vec3 orig = sampleFilteredSource(uv);
    float sharp = clamp(pc.dlsStrength, 0.0, 1.0);
    float saturation = 1.0 + sharp * 0.20;
    float contrast = 1.0 + sharp * 0.12;
    float amount = sharp * 1.2;

    vec3 graded = clamp((orig - 0.5) * contrast + 0.5, 0.0, 1.0);
    float gray = dot(graded, vec3(0.299, 0.587, 0.114));
    graded = mix(vec3(gray), graded, saturation);

    vec3 blur = (
        sampleFilteredSource(uv + vec2(0.0, -texel.y)) +
        sampleFilteredSource(uv + vec2(0.0,  texel.y)) +
        sampleFilteredSource(uv + vec2(-texel.x, 0.0)) +
        sampleFilteredSource(uv + vec2( texel.x, 0.0))
    ) * 0.25;
    return clamp(graded + (orig - blur) * amount, 0.0, 1.0);
}

// CASLite is a separate Wint post-FX mode, not a second pass stacked on DLS.
// Keep its original input and kernel independent when both UI toggles are set.
vec3 sampleCASLite(vec2 uv) {
    vec2 texel = 1.0 / vec2(max(textureSize(srcTexture, 0), ivec2(1)));
    vec3 center = sampleFilteredSource(uv);
    vec3 n = sampleFilteredSource(uv + vec2(0.0, -texel.y));
    vec3 s = sampleFilteredSource(uv + vec2(0.0,  texel.y));
    vec3 w = sampleFilteredSource(uv + vec2(-texel.x, 0.0));
    vec3 e = sampleFilteredSource(uv + vec2( texel.x, 0.0));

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
    if (pc.fsrStrength > 0.0) {
        color = sampleLegacyFSR(vUV, pc.fsrStrength);
    } else if (pc.dlsEnabled != 0 || pc.casLiteEnabled != 0) {
        color = pc.casLiteEnabled != 0 ? sampleCASLite(vUV) : sampleDLS(vUV);
    } else if (pc.scaleFilter == 4) {
        color = sampleLegacy50Edge(vUV, 0.5, 12.0/255.0, 0.40, 0.65, 1.0, 2.0, 16.0, 40.0);
    } else if (pc.scaleFilter == 5) {
        color = sampleLegacy50Edge(vUV, 0.5, 8.0/255.0, 0.52, 0.86, 1.35, 2.75, 28.0, 64.0);
    } else if (pc.scaleFilter == 6) {
        color = sampleLegacyLanczos2(vUV);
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
