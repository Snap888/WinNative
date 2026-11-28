#version 450

layout(location = 0) in vec2 vUV;
layout(location = 0) out vec4 outColor;

layout(set = 0, binding = 0) uniform sampler2D screenTexture;

layout(push_constant) uniform PC { vec2 resolution; float strength; float p1; float p2; float mode; } pc;
float luma(vec3 c){return dot(c,vec3(0.299,0.587,0.114));}
vec3 blurCross(vec2 uv,vec2 t){return (texture(screenTexture,uv+vec2(0,-t.y)).rgb+texture(screenTexture,uv+vec2(0,t.y)).rgb+texture(screenTexture,uv+vec2(-t.x,0)).rgb+texture(screenTexture,uv+vec2(t.x,0)).rgb)*0.25;}
vec3 adaptiveSharpen(vec2 uv,float amount,vec2 t){
 vec3 c=texture(screenTexture,uv).rgb,n=texture(screenTexture,uv+vec2(0,-t.y)).rgb,s=texture(screenTexture,uv+vec2(0,t.y)).rgb;
 vec3 w=texture(screenTexture,uv+vec2(-t.x,0)).rgb,e=texture(screenTexture,uv+vec2(t.x,0)).rgb;
 vec3 lo=min(c,min(min(n,s),min(w,e))),hi=max(c,max(max(n,s),max(w,e)));
 float edge=clamp(luma(hi-lo)*2.4,0,1);return clamp(c+(c-(n+s+w+e)*0.25)*amount*mix(1.0,0.38,edge),0,1);
}

void main(){
 vec2 res=pc.resolution.x>0?pc.resolution:vec2(1280,720),t=1.0/max(res,vec2(1));
 float strength=clamp(pc.strength,0,1);vec3 original=texture(screenTexture,vUV).rgb,result=original;
 if(pc.mode>0.5&&pc.mode<1.5){float sat=1+strength*0.20,con=1+strength*0.12,sharp=strength*1.2;
 vec3 graded=clamp((original-0.5)*con+0.5,0,1);graded=mix(vec3(luma(graded)),graded,sat);
 result=clamp(graded+(original-blurCross(vUV,t))*sharp,0,1);}
 else if(pc.mode>=1.5&&pc.mode<2.5)result=adaptiveSharpen(vUV,mix(0.22,0.90,strength),t);
 else result=clamp(original+(original-blurCross(vUV,t))*(strength*1.5),0,1);
 outColor=vec4(result,1);
}
