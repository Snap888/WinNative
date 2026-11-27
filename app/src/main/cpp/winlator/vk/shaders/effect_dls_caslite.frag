#version 450
layout(location = 0) in vec2 vUV;
layout(location = 0) out vec4 outColor;
layout(set = 0, binding = 0) uniform sampler2D screenTexture;
layout(push_constant) uniform PC { vec2 resolution; float strength; float p1; float p2; float mode; } pc;
/* Wint 5.0 uses Rec.709 for adaptive edge detection (CASLite), but BT.601 for DLS saturation. */
float luma709(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
float luma601(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
vec3 blurCross(vec2 uv, vec2 t) {
    return (texture(screenTexture,uv+vec2(0.0,-t.y)).rgb+texture(screenTexture,uv+vec2(0.0,t.y)).rgb
          +texture(screenTexture,uv+vec2(-t.x,0.0)).rgb+texture(screenTexture,uv+vec2(t.x,0.0)).rgb)*0.25;
}
vec3 adaptiveSharpen(vec2 uv,float amount,vec2 t) {
    vec3 c=texture(screenTexture,uv).rgb;
    vec3 n=texture(screenTexture,uv+vec2(0.0,-t.y)).rgb,s=texture(screenTexture,uv+vec2(0.0,t.y)).rgb;
    vec3 w=texture(screenTexture,uv+vec2(-t.x,0.0)).rgb,e=texture(screenTexture,uv+vec2(t.x,0.0)).rgb;
    vec3 lo=min(c,min(min(n,s),min(w,e))),hi=max(c,max(max(n,s),max(w,e)));
    float edge=clamp(luma709(hi-lo)*2.4,0.0,1.0);
    return clamp(c+(c-(n+s+w+e)*0.25)*amount*mix(1.0,0.38,edge),0.0,1.0);
}
void main() {
    vec2 t=1.0/max(pc.resolution,vec2(1.0));
    vec3 original=texture(screenTexture,vUV).rgb,result=original;
    float strength=clamp(pc.strength,0.0,1.0);
    if(pc.mode<1.5) {
        vec3 graded=clamp((original-0.5)*(1.0+strength*0.12)+0.5,0.0,1.0);
        graded=mix(vec3(luma601(graded)),graded,1.0+strength*0.20);
        result=clamp(graded+(original-blurCross(vUV,t))*(strength*1.2),0.0,1.0);
    } else result=adaptiveSharpen(vUV,mix(0.22,0.90,strength),t);
    outColor=vec4(result,1.0);
}