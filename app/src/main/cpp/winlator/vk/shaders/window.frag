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
    int legacyProfile;
    float legacyProfileStrength;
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
    for(int y=-1;y<=2;y++)for(int x=-1;x<=2;x++){float w=legacyLanczos2(float(x)-f.x)*legacyLanczos2(float(y)-f.y);ivec2 qmin=clamp(ivec2(ceil(min(pc.uvRect.xy,pc.uvRect.zw)*vec2(z)-0.5)),ivec2(0),z-ivec2(1));ivec2 qmax=clamp(ivec2(floor(max(pc.uvRect.xy,pc.uvRect.zw)*vec2(z)-0.5)),qmin,z-ivec2(1));ivec2 q=clamp(b+ivec2(x,y),qmin,qmax);sum+=texelFetch(srcTexture,q,0).rgb*w;total+=w;}
    return clamp(sum/max(abs(total),1e-6),0.0,1.0);
}

vec4 profileTex(vec2 uv) {
    /* Profiles are the next stage after the per-drawable 5.0 FSR reconstruction.
     * When FSR is active, every profile tap must sample that reconstructed source,
     * not jump back to the untouched drawable and overwrite the FSR result. */
    if (pc.fsrStrength > 0.0) {
        return vec4(sampleLegacy50Edge(uv, pc.fsrStrength, 8.0/255.0,
                                      0.52, 0.86, 1.35, 2.75, 28.0, 64.0), 1.0);
    }
    ivec2 size = max(textureSize(srcTexture, 0), ivec2(1));
    return texture(srcTexture, clampSourceUv(uv, size));
}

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

vec3 acesTonemap(vec3 c) {
    c = max(c, vec3(0.0));
    const float a = 2.51;
    const float b = 0.03;
    const float d = 0.59;
    const float e = 0.14;
    const float f = 2.43;
    return clamp((c * (a * c + b)) / (c * (f * c + d) + e), 0.0, 1.0);
}

vec3 blurCross(vec2 uv, vec2 texel) {
    return (profileTex( uv + vec2( 0.0,    -texel.y)).rgb
          + profileTex( uv + vec2( 0.0,     texel.y)).rgb
          + profileTex( uv + vec2(-texel.x,  0.0   )).rgb
          + profileTex( uv + vec2( texel.x,  0.0   )).rgb) * 0.25;
}

vec3 adaptiveSharpen(vec2 uv, float amount) {
    vec2 texel = 1.0 / max(vec2(float(textureSize(srcTexture,0).x), float(textureSize(srcTexture,0).y)), vec2(1.0));
    vec3 c = profileTex( uv).rgb;
    vec3 n = profileTex( uv + vec2(0.0, -texel.y)).rgb;
    vec3 s = profileTex( uv + vec2(0.0,  texel.y)).rgb;
    vec3 w = profileTex( uv + vec2(-texel.x, 0.0)).rgb;
    vec3 e = profileTex( uv + vec2( texel.x, 0.0)).rgb;
    vec3 localMin = min(c, min(min(n, s), min(w, e)));
    vec3 localMax = max(c, max(max(n, s), max(w, e)));
    vec3 range = localMax - localMin;
    vec3 blur = (n + s + w + e) * 0.25;
    float edge = clamp(luma(range) * 2.4, 0.0, 1.0);
    float adaptive = mix(1.0, 0.38, edge);
    return clamp(c + (c - blur) * amount * adaptive, 0.0, 1.0);
}

vec3 clarity(vec2 uv, float amount) {
    vec2 texel = 1.0 / max(vec2(float(textureSize(srcTexture,0).x), float(textureSize(srcTexture,0).y)), vec2(1.0));
    vec3 c = profileTex( uv).rgb;
    vec3 blur = blurCross(uv, texel * 1.5);
    float y = luma(c);
    float midtoneMask = 1.0 - abs(y * 2.0 - 1.0);
    float gain = amount * mix(0.45, 1.0, midtoneMask);
    return clamp(c + (c - blur) * gain, 0.0, 1.0);
}

float profileCubicWeight(float x) {
    x = abs(x);
    if (x <= 1.0) return 1.5 * x * x * x - 2.5 * x * x + 1.0;
    if (x < 2.0) return -0.5 * x * x * x + 2.5 * x * x - 4.0 * x + 2.0;
    return 0.0;
}

vec3 profileSampleCatmullRom(vec2 uv) {
    vec2 size = max(vec2(float(textureSize(srcTexture,0).x), float(textureSize(srcTexture,0).y)), vec2(1.0));
    vec2 clampedUv = clampSourceUv(uv, textureSize(srcTexture, 0));
    vec2 p = clampedUv * size - 0.5;
    vec2 base = floor(p);
    vec2 f = p - base;
    ivec2 minPixel = ivec2(ceil(min(pc.uvRect.xy, pc.uvRect.zw) * size - 0.5));
    ivec2 maxPixel = ivec2(floor(max(pc.uvRect.xy, pc.uvRect.zw) * size - 0.5));
    minPixel = clamp(minPixel, ivec2(0), ivec2(size) - ivec2(1));
    maxPixel = clamp(max(maxPixel, minPixel), ivec2(0), ivec2(size) - ivec2(1));
    vec3 sum = vec3(0.0);
    float weightSum = 0.0;
    for (int y = -1; y <= 2; y++) {
        for (int x = -1; x <= 2; x++) {
            float w = profileCubicWeight(float(x) - f.x) * profileCubicWeight(float(y) - f.y);
            vec2 suv = (base + vec2(float(x), float(y)) + 0.5) / size;
            sum += profileTex( clamp(suv, vec2(0.0), vec2(1.0))).rgb * w;
            weightSum += w;
        }
    }
    return clamp(sum / max(weightSum, 1e-5), 0.0, 1.0);
}


vec3 applyDLS(vec2 uv, float sharp) {
    vec2 texel  = 1.0 / max(vec2(float(textureSize(srcTexture,0).x), float(textureSize(srcTexture,0).y)), vec2(1.0));
    float SAT   = 1.0 + sharp * 0.20;
    float CON   = 1.0 + sharp * 0.12;
    float SHARP = sharp * 1.2;
    vec3 orig = profileTex( uv).rgb;
    vec3 c    = clamp((orig - 0.5) * CON + 0.5, 0.0, 1.0);
    float gray = dot(c, vec3(0.299, 0.587, 0.114));
    c = mix(vec3(gray), c, SAT);
    vec3 blur = blurCross(uv, texel);
    return clamp(c + (orig - blur) * SHARP, 0.0, 1.0);
}

vec3 applyCRT(vec2 uv) {
    const float CA = 1.0025;
    vec4 fc = profileTex( uv);
    fc.r = profileTex( (uv - 0.5) * CA + 0.5).r;
    fc.b = profileTex( (uv - 0.5) / CA + 0.5).b;
    float sx = abs(sin(uv.x * 1024.0) * 0.5 * 0.125);
    float sy = abs(sin(uv.y * 1024.0) * 0.5 * 0.375);
    return mix(fc.rgb, vec3(0.0), sx + sy);
}

vec3 applyHDR(vec2 uv) {
    vec2 texel = 1.0 / max(vec2(float(textureSize(srcTexture,0).x), float(textureSize(srcTexture,0).y)), vec2(1.0));
    vec3 c     = profileTex( uv).rgb;
    const float r1 = 0.793, r2 = 0.870;
    vec3 b1 = vec3(0.0), b2 = vec3(0.0);
    vec2 offs[8] = vec2[](
        vec2( 1.5, -1.5), vec2(-1.5, -1.5), vec2( 1.5,  1.5), vec2(-1.5,  1.5),
        vec2( 0.0, -2.5), vec2( 0.0,  2.5), vec2(-2.5,  0.0), vec2( 2.5,  0.0)
    );
    for (int i = 0; i < 8; i++) {
        b1 += profileTex( uv + offs[i] * r1 * texel).rgb;
        b2 += profileTex( uv + offs[i] * r2 * texel).rgb;
    }
    b1 *= 0.005; b2 *= 0.010;
    vec3 hdr = (c + (b2 - b1)) * (r2 - r1);
    return clamp(pow(abs(hdr + c), vec3(1.30)) + hdr, 0.0, 1.0);
}

vec3 applyNatural(vec2 uv) {
    mat3 toYIQ = mat3( 0.299,  0.596,  0.212,
                       0.587, -0.275, -0.523,
                       0.114, -0.321,  0.311);
    mat3 toRGB = mat3( 1.0,         1.0,         1.0,
                       0.95568806, -0.27158179, -1.10817732,
                       0.61985809, -0.64687381,  1.70506455);
    vec3 c = profileTex( uv).rgb;
    vec3 t = c * toYIQ;
    t = vec3(pow(max(t.r, 0.0), 1.12), t.g * 1.2, t.b * 1.2);
    return clamp(t * toRGB, 0.0, 1.0);
}

vec3 applyVibrance(vec2 uv, float strength) {
    vec3 c = profileTex( uv).rgb;
    float hi = max(c.r, max(c.g, c.b));
    float lo = min(c.r, min(c.g, c.b));
    float saturation = hi - lo;
    float amount = mix(0.08, 0.42, clamp(strength, 0.0, 1.0));
    float gain = 1.0 + amount * (1.0 - saturation);
    return adjustSaturation(c, gain);
}

vec3 applyCurves(vec2 uv, float strength) {
    vec3 c = profileTex( uv).rgb;
    vec3 sCurve = c * c * (3.0 - 2.0 * c);
    float amount = mix(0.18, 0.78, clamp(strength, 0.0, 1.0));
    return clamp(mix(c, sCurve, amount), 0.0, 1.0);
}

vec3 applyCASLite(vec2 uv, float strength) {
    return adaptiveSharpen(uv, mix(0.22, 0.90, clamp(strength, 0.0, 1.0)));
}

vec3 applyTechnicolor(vec2 uv, float strength) {
    vec3 c = profileTex( uv).rgb;
    vec3 warm = vec3(
        c.r * 1.10 + c.g * 0.04 - c.b * 0.03,
        c.g * 1.04 + c.r * 0.02,
        c.b * 0.92 + c.g * 0.05
    );
    warm = clamp((warm - 0.5) * 1.06 + 0.5, 0.0, 1.0);
    float amount = mix(0.20, 0.72, clamp(strength, 0.0, 1.0));
    return mix(c, warm, amount);
}

vec3 applyLevels(vec2 uv, float strength) {
    vec3 c = profileTex( uv).rgb;
    float s = clamp(strength, 0.0, 1.0);
    float blackPoint = mix(0.012, 0.055, s);
    float whitePoint = mix(0.992, 0.955, s);
    vec3 leveled = clamp((c - blackPoint) / max(whitePoint - blackPoint, 1e-3), 0.0, 1.0);
    float gamma = mix(1.0, 0.94, s);
    return pow(leveled, vec3(gamma));
}

vec3 applyGameClarity(vec2 uv, float strength) {
    float s = clamp(strength, 0.0, 1.0);
    vec3 base = profileTex( uv).rgb;
    vec3 local = clarity(uv, mix(0.45, 1.15, s));
    vec3 sharp = adaptiveSharpen(uv, mix(0.30, 0.95, s));
    vec3 c = mix(base, local, mix(0.58, 0.86, s));
    c = mix(c, sharp, mix(0.38, 0.68, s));
    c = adjustContrast(c, mix(1.035, 1.105, s));
    c = adjustSaturation(c, mix(1.05, 1.18, s));
    return c;
}

vec3 applyCinematicProfile(vec2 uv, float strength) {
    float s = clamp(strength, 0.0, 1.0);
    vec3 base = profileTex( uv).rgb;
    vec3 film = acesTonemap(base * mix(1.03, 1.22, s));
    vec3 c = mix(base, film, mix(0.40, 0.78, s));
    float y = luma(c);
    float shadows = 1.0 - smoothstep(0.12, 0.55, y);
    float highlights = smoothstep(0.45, 0.90, y);
    c += vec3(-0.018, 0.007, 0.025) * shadows * s;
    c += vec3(0.028, 0.010, -0.014) * highlights * s;
    c = adjustSaturation(c, mix(0.98, 1.10, s));
    c = adjustContrast(c, mix(1.02, 1.09, s));
    return clamp(c, 0.0, 1.0);
}

vec3 applyVividProfile(vec2 uv, float strength) {
    float s = clamp(strength, 0.0, 1.0);
    vec3 c = profileTex( uv).rgb;
    float blackPoint = mix(0.008, 0.030, s);
    float whitePoint = mix(0.995, 0.970, s);
    c = clamp((c - blackPoint) / max(whitePoint - blackPoint, 1e-3), 0.0, 1.0);
    c = adjustContrast(c, mix(1.05, 1.16, s));
    c = adjustSaturation(c, mix(1.13, 1.34, s));
    c = pow(c, vec3(mix(0.98, 0.91, s)));
    return clamp(c, 0.0, 1.0);
}

vec3 applyCompetitiveProfile(vec2 uv, float strength) {
    float s = clamp(strength, 0.0, 1.0);
    vec3 base = profileTex( uv).rgb;
    vec3 lifted = pow(max(base, vec3(0.0)), vec3(mix(0.94, 0.82, s)));
    lifted = mix(lifted, acesTonemap(lifted * 1.08), 0.25 + 0.20 * s);
    vec3 sharp = adaptiveSharpen(uv, mix(0.38, 1.05, s));
    vec3 c = mix(lifted, sharp, mix(0.42, 0.70, s));
    c = adjustSaturation(c, mix(1.03, 1.13, s));
    c = adjustContrast(c, mix(1.01, 1.06, s));
    return clamp(c, 0.0, 1.0);
}

vec3 applyAdaptiveSharpenProfile(vec2 uv, float strength) {
    float s = clamp(strength, 0.0, 1.0);
    return adaptiveSharpen(uv, mix(0.42, 1.40, s));
}

vec3 applyFilmicProfile(vec2 uv, float strength) {
    float s = clamp(strength, 0.0, 1.0);
    vec3 base = profileTex( uv).rgb;
    vec3 film = acesTonemap(base * mix(1.02, 1.28, s));
    film = adjustContrast(film, mix(1.01, 1.08, s));
    film = adjustSaturation(film, mix(1.00, 1.08, s));
    return clamp(mix(base, film, mix(0.42, 0.86, s)), 0.0, 1.0);
}

vec3 applyArcadeProfile(vec2 uv, float strength) {
    float s = clamp(strength, 0.0, 1.0);
    vec3 c = profileTex( uv).rgb;
    c = pow(max(c, vec3(0.0)), vec3(mix(0.97, 0.88, s)));
    c = adjustContrast(c, mix(1.06, 1.18, s));
    c = adjustSaturation(c, mix(1.18, 1.42, s));
    c.r *= mix(1.01, 1.055, s);
    c.b *= mix(1.00, 0.965, s);
    vec3 sharp = adaptiveSharpen(uv, mix(0.22, 0.65, s));
    c = mix(c, sharp, mix(0.18, 0.42, s));
    return clamp(c, 0.0, 1.0);
}

vec3 applyRetroCRTProfile(vec2 uv, float strength) {
    float s = clamp(strength, 0.0, 1.0);
    vec2 texel = 1.0 / max(vec2(float(textureSize(srcTexture,0).x), float(textureSize(srcTexture,0).y)), vec2(1.0));
    float ca = mix(0.35, 1.55, s);
    vec3 c;
    c.r = profileTex( uv + vec2(texel.x * ca, 0.0)).r;
    c.g = profileTex( uv).g;
    c.b = profileTex( uv - vec2(texel.x * ca, 0.0)).b;
    float scan = sin(uv.y * max(float(textureSize(srcTexture,0).y), 1.0) * 3.14159265);
    float scanStrength = mix(0.035, 0.16, s);
    c *= 1.0 - scanStrength * (0.5 + 0.5 * scan);
    float mask = 0.965 + 0.035 * sin(uv.x * max(float(textureSize(srcTexture,0).x), 1.0) * 3.14159265 * 0.6667);
    c *= mix(1.0, mask, 0.35 + 0.45 * s);
    vec2 p = uv * 2.0 - 1.0;
    float vignette = clamp(1.0 - dot(p, p) * mix(0.035, 0.12, s), 0.72, 1.0);
    c *= vignette;
    c = adjustSaturation(c, mix(1.02, 1.12, s));
    return clamp(c, 0.0, 1.0);
}

// Experimental upscale-inspired profiles. These are original implementations
// and do not include Pilzprinz Upscale code.
vec3 applyUpscaleSharp(vec2 uv, float strength) {
    float s = clamp(strength, 0.0, 1.0);
    vec2 texel = 1.0 / max(vec2(float(textureSize(srcTexture,0).x), float(textureSize(srcTexture,0).y)), vec2(1.0));
    vec3 c = profileSampleCatmullRom(uv);
    vec3 blur = blurCross(uv, texel);
    return clamp(c + (c - blur) * mix(0.12, 0.55, s), 0.0, 1.0);
}

vec3 applyPixelClean(vec2 uv, float strength) {
    vec2 size = max(vec2(float(textureSize(srcTexture,0).x), float(textureSize(srcTexture,0).y)), vec2(1.0));
    vec2 snapped = (floor(uv * size) + 0.5) / size;
    vec3 c = profileTex( clamp(snapped, vec2(0.0), vec2(1.0))).rgb;
    float s = clamp(strength, 0.0, 1.0);
    c = adjustContrast(c, mix(1.0, 1.08, s));
    return adjustSaturation(c, mix(1.0, 1.08, s));
}

vec3 applyAnimeEdge(vec2 uv, float strength) {
    float s = clamp(strength, 0.0, 1.0);
    vec2 texel = 1.0 / max(vec2(float(textureSize(srcTexture,0).x), float(textureSize(srcTexture,0).y)), vec2(1.0));
    vec3 c = profileTex( uv).rgb;
    vec3 n = profileTex( uv + vec2(0.0, -texel.y)).rgb;
    vec3 ss = profileTex( uv + vec2(0.0, texel.y)).rgb;
    vec3 w = profileTex( uv + vec2(-texel.x, 0.0)).rgb;
    vec3 e = profileTex( uv + vec2(texel.x, 0.0)).rgb;
    float edge = clamp(abs(luma(n) - luma(ss)) + abs(luma(w) - luma(e)), 0.0, 1.0);
    vec3 sharp = adaptiveSharpen(uv, mix(0.20, 0.72, s));
    c = mix(c, sharp, 0.45 + 0.35 * s);
    c *= 1.0 - edge * mix(0.04, 0.18, s);
    c = adjustSaturation(c, mix(1.02, 1.16, s));
    return clamp(c, 0.0, 1.0);
}

// Color Boost ---------------------------------------------------------------
// A spatial color-and-detail enhancement pass: local contrast, contact-like
// shadow depth, material highlights, warm-color scattering, soft color bleed,
// adaptive vibrance and recovered micro-detail.
// v2: v1 gated almost every stage behind narrow smoothstep windows and then
// clamped the result back to within ~0.03-0.06 of the raw 3x3 neighborhood,
// which erased nearly all of it - net effect was "a bit brighter". This pass
// loosens the gating, roughly doubles-to-triples every stage's intensity,
// adds a wider-radius bleed ring, and widens the final clamp so the change
// actually survives to the output - aiming for the same order of visible
// difference as applyDLS / applyArcadeProfile, not a subtle tweak.
vec3 applyColorBoost(vec2 uv, float strength) {
    float s = clamp(strength, 0.0, 1.0);
    vec2 texel = 1.0 / max(vec2(float(textureSize(srcTexture,0).x), float(textureSize(srcTexture,0).y)), vec2(1.0));

    vec3 c  = profileTex( uv).rgb;
    vec3 n  = profileTex( uv + vec2(0.0, -texel.y)).rgb;
    vec3 so = profileTex( uv + vec2(0.0,  texel.y)).rgb;
    vec3 w  = profileTex( uv + vec2(-texel.x, 0.0)).rgb;
    vec3 e  = profileTex( uv + vec2( texel.x, 0.0)).rgb;
    vec3 nw = profileTex( uv + vec2(-texel.x, -texel.y)).rgb;
    vec3 ne = profileTex( uv + vec2( texel.x, -texel.y)).rgb;
    vec3 sw = profileTex( uv + vec2(-texel.x,  texel.y)).rgb;
    vec3 se = profileTex( uv + vec2( texel.x,  texel.y)).rgb;

    vec3 crossAvg = (n + so + w + e) * 0.25;
    vec3 diagAvg  = (nw + ne + sw + se) * 0.25;
    vec3 localBase = c * 0.36 + crossAvg * 0.44 + diagAvg * 0.20;

    float yc = luma(c);
    float yb = luma(localBase);
    float yn = luma(n), ys = luma(so), yw = luma(w), ye = luma(e);
    float ynw = luma(nw), yne = luma(ne), ysw = luma(sw), yse = luma(se);
    float minY = min(yc, min(min(yn, ys), min(min(yw, ye), min(min(ynw, yne), min(ysw, yse)))));
    float maxY = max(yc, max(max(yn, ys), max(max(yw, ye), max(max(ynw, yne), max(ysw, yse)))));
    float localRange = maxY - minY;
    // Loosened vs v1 (0.018-0.18): engages on almost any visible edge or
    // texture instead of only strong local contrast, so most of the frame
    // is actually affected rather than a handful of high-contrast spots.
    float structure = smoothstep(0.006, 0.09, localRange);
    float midtone = smoothstep(0.04, 0.20, yc) * (1.0 - smoothstep(0.80, 1.00, yc));

    vec3 result = c;

    // Local relight - roughly 3x stronger than v1.
    float localDetail = clamp(yc - yb, -0.28, 0.28);
    result += vec3(localDetail * structure * mix(0.55, 1.35, s));

    // Deeper, wider contact shadowing.
    float darkDelta = max(yb - yc, 0.0);
    float contact = smoothstep(0.010, 0.07, darkDelta)
                  * smoothstep(0.010, 0.12, localRange);
    result *= 1.0 - contact * mix(0.10, 0.26, s);

    // Material/specular response - wider band, much stronger push.
    float hi = max(c.r, max(c.g, c.b));
    float lo = min(c.r, min(c.g, c.b));
    float chroma = hi - lo;
    float relativeChroma = chroma / max(yc, 0.08);
    float neutralHighlight = 1.0 - smoothstep(0.32, 0.80, relativeChroma);
    float brightDelta = max(yc - yb, 0.0);
    float specular = smoothstep(0.010, 0.08, brightDelta)
                   * smoothstep(0.22, 0.80, yc)
                   * neutralHighlight * structure;
    vec3 specColor = max(c - localBase, vec3(0.0));
    result += specColor * specular * mix(0.9, 2.0, s);
    result += vec3(specular * mix(0.012, 0.045, s));

    // Warm-material / subsurface-style scattering - wider band, stronger mix.
    float warmRG = smoothstep(-0.03, 0.10, c.r - c.g);
    float warmRB = smoothstep(0.010, 0.16, c.r - c.b);
    float warmMask = warmRG * warmRB * midtone * (1.0 - specular);
    vec3 warmSoft = localBase * vec3(1.045, 1.010, 0.965);
    vec3 scattered = warmSoft + (result - localBase) * 0.80;
    result = mix(result, scattered, warmMask * mix(0.06, 0.18, s));

    // Wider-radius soft light/colour bleed - new in v2. Cheap 8-tap ring a
    // few texels out, so bright/saturated neighbourhoods visibly spill
    // colour and glow onto darker areas beside them - this reads as the
    // strongest single "relit" cue in real neural-rendering comparisons.
    vec2 ringOffs[8] = vec2[](
        vec2( 1.0, -1.0), vec2(-1.0, -1.0), vec2( 1.0,  1.0), vec2(-1.0,  1.0),
        vec2( 0.0, -1.4), vec2( 0.0,  1.4), vec2(-1.4,  0.0), vec2( 1.4,  0.0)
    );
    float ringRadius = mix(3.0, 7.0, s);
    vec3 bleed = vec3(0.0);
    for (int i = 0; i < 8; i++) {
        bleed += profileTex( uv + ringOffs[i] * ringRadius * texel).rgb;
    }
    bleed *= 0.125;
    float bleedLuma = luma(bleed);
    vec3 bleedChroma = bleed - vec3(bleedLuma);
    float sourceStrength = smoothstep(0.30, 0.80, bleedLuma);
    float receiveMask = 1.0 - smoothstep(0.60, 0.95, yc);
    float bleedAmount = mix(0.10, 0.30, s) * sourceStrength * receiveMask;
    result += bleedChroma * bleedAmount * 3.0;
    result += vec3(bleedLuma * bleedAmount * 0.5);

    // Recover high-frequency material detail - stronger and kept over a
    // wider contrast range than v1.
    vec3 detailRGB = c - localBase;
    float fineDetailMask = structure * (1.0 - smoothstep(0.45, 0.85, localRange));
    result += detailRGB * fineDetailMask * mix(0.20, 0.55, s);

    // Adaptive vibrance - wider band, stronger push.
    float resultY = luma(result);
    float resultHi = max(result.r, max(result.g, result.b));
    float resultLo = min(result.r, min(result.g, result.b));
    float resultChroma = resultHi - resultLo;
    float vibrance = (1.0 - smoothstep(0.22, 0.65, resultChroma))
                   * midtone * mix(0.06, 0.16, s);
    result = mix(vec3(resultY), result, 1.0 + vibrance);

    // Filmic highlight shoulder, blended in harder than v1.
    vec3 film = acesTonemap(max(result, vec3(0.0)) * mix(1.03, 1.14, s));
    result = mix(result, film, mix(0.10, 0.30, s));

    // Global punch pass - the piece v1 was missing entirely. applyDLS and
    // applyArcadeProfile read as "obviously different" largely because of a
    // global contrast/saturation push like this on top of local work; without
    // it, local-only relighting reads as barely-there.
    result = adjustContrast(result, mix(1.02, 1.10, s));
    result = adjustSaturation(result, mix(1.05, 1.20, s));

    // Structure guard, widened: v1 clamped almost back to the raw 3x3 range
    // (allowance 0.025-0.055), which is what was erasing most of the effect.
    // Widened here, and the bleed ring above is intentionally allowed to push
    // past this local 3x3 range rather than being clipped back to it.
    vec3 localMin = min(c, min(min(n, so), min(min(w, e), min(min(nw, ne), min(sw, se)))));
    vec3 localMax = max(c, max(max(n, so), max(max(w, e), max(max(nw, ne), max(sw, se)))));
    float allowance = mix(0.06, 0.16, s);
    result = clamp(result, localMin - vec3(allowance), localMax + vec3(allowance));

    return clamp(result, 0.0, 1.0);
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
        color = sampleLegacy50Edge(vUV, pc.fsrStrength, 8.0/255.0, 0.52, 0.86, 1.35, 2.75, 28.0, 64.0);
    } else if (pc.dlsEnabled != 0 || pc.casLiteEnabled != 0) {
        color = pc.casLiteEnabled != 0 ? sampleCASLite(vUV) : sampleDLS(vUV);
    } else if (pc.scaleFilter == 4) {
        color = sampleLegacy50Edge(vUV, 0.5, 12.0/255.0, 0.40, 0.65, 1.0, 2.0, 16.0, 40.0);
    } else if (pc.scaleFilter == 5) {
        color = sampleLegacy50Edge(vUV, 0.5, 8.0/255.0, 0.52, 0.86, 1.35, 2.75, 28.0, 64.0);
    } else if (pc.scaleFilter == 6) {
        color = sampleLegacyLanczos2(vUV);
    } else if (pc.scaleFilter == 7) {
        color = applyColorBoost(vUV, 0.5);
    } else if (pc.scaleFilter == 3) {
        color = sampleCatmullRom(vUV);
    } else {
        // Modes 1 and 2 are nearest and linear via the bound sampler.
        // Mode 0 keeps the renderer's default linear reconstruction.
        color = sampleSource(vUV);
    }


    if (pc.legacyProfile > 0) {
        float p = clamp(pc.legacyProfileStrength, 0.0, 1.0);
        if      (pc.legacyProfile == 1)  color = applyDLS(vUV, p);
        else if (pc.legacyProfile == 2)  color = applyCRT(vUV);
        else if (pc.legacyProfile == 3)  color = applyHDR(vUV);
        else if (pc.legacyProfile == 4)  color = applyNatural(vUV);
        else if (pc.legacyProfile == 5)  color = applyVibrance(vUV, p);
        else if (pc.legacyProfile == 6)  color = applyCurves(vUV, p);
        else if (pc.legacyProfile == 7)  color = applyCASLite(vUV, p);
        else if (pc.legacyProfile == 8)  color = applyTechnicolor(vUV, p);
        else if (pc.legacyProfile == 9)  color = applyLevels(vUV, p);
        else if (pc.legacyProfile == 10) color = applyGameClarity(vUV, p);
        else if (pc.legacyProfile == 11) color = applyCinematicProfile(vUV, p);
        else if (pc.legacyProfile == 12) color = applyVividProfile(vUV, p);
        else if (pc.legacyProfile == 13) color = applyCompetitiveProfile(vUV, p);
        else if (pc.legacyProfile == 14) color = applyAdaptiveSharpenProfile(vUV, p);
        else if (pc.legacyProfile == 15) color = applyFilmicProfile(vUV, p);
        else if (pc.legacyProfile == 16) color = applyArcadeProfile(vUV, p);
        else if (pc.legacyProfile == 17) color = applyRetroCRTProfile(vUV, p);
        else if (pc.legacyProfile == 18) color = applyUpscaleSharp(vUV, p);
        else if (pc.legacyProfile == 19) color = applyPixelClean(vUV, p);
        else if (pc.legacyProfile == 20) color = applyAnimeEdge(vUV, p);
        else if (pc.legacyProfile == 21) color = applyColorBoost(vUV, p);
    }

    if (pc.swapRB != 0) color = color.bgr;
    outColor = vec4(color, 1.0);
}
