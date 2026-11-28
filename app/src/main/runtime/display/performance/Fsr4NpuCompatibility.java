package com.winlator.cmod.runtime.display.performance;

import android.content.Context;
import android.os.Build;
import android.util.Log;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.security.MessageDigest;
import java.util.Locale;

/** QNN/HTP compatibility gate. SM8550 is HTP v73; HTP v81 binaries are rejected. */
public final class Fsr4NpuCompatibility {
    private static final String MODEL_DIR="fsr4-npu";
    private static final String SR_MODEL="fsr4_sr_v73.bin";
    private static final String FG_MODEL="fsr4_mlfg_v73.bin";
    private Fsr4NpuCompatibility() {}
    public static final class Report {
        public final String soc,modelPath,reason,qnnProbe;
        public final boolean htpV73Target,qnnRuntimePresent,srModelPresent,fgModelPresent,modelManifestValid;
        Report(String s,boolean t,boolean q,boolean sr,boolean fg,boolean m,String p,String qp,String r){
            soc=s;htpV73Target=t;qnnRuntimePresent=q;srModelPresent=sr;fgModelPresent=fg;
            modelManifestValid=m;modelPath=p;qnnProbe=qp;reason=r;
        }
        public boolean canEnableFsr4Npu(){return htpV73Target&&qnnRuntimePresent&&srModelPresent&&fgModelPresent&&modelManifestValid;}
        public String toLogString(){return "FSR4-NPU capability: soc="+soc+" HTPv73Target="+htpV73Target
            +" QNNRuntime="+qnnRuntimePresent+" SRModel="+srModelPresent+" MLFGModel="+fgModelPresent
            +" manifest="+modelManifestValid+" enabled="+canEnableFsr4Npu()+" reason="+reason+" qnnProbe="+qnnProbe;}
    }
    public static Report inspect(Context context){
        String soc=Build.VERSION.SDK_INT>=31&&Build.SOC_MODEL!=null?Build.SOC_MODEL.trim().toUpperCase(Locale.ROOT):"";
        boolean target="SM8550".equals(soc);
        String probe=Fsr4NpuNative.probe();boolean qnn=false;
        try{
            JSONObject p=new JSONObject(probe);
            qnn=p.optBoolean("htp_library")&&p.optBoolean("system_library")&&p.optBoolean("htp_provider")&&p.optBoolean("system_provider");
            String[] v=p.optString("htp_api","0.0.0").split("\\\\.");
            if(v.length>=2){int major=Integer.parseInt(v[0]),minor=Integer.parseInt(v[1]);qnn&=major>2||(major==2&&minor>=23);}else qnn=false;
        }catch(Throwable ignored){qnn=false;}
        File dir=new File(context.getFilesDir(),MODEL_DIR),sr=new File(dir,SR_MODEL),fg=new File(dir,FG_MODEL),manifest=new File(dir,"manifest.json");
        boolean srOk=sr.isFile()&&sr.length()>0,fgOk=fg.isFile()&&fg.length()>0,manifestOk=false;
        if(srOk&&fgOk&&manifest.isFile())try(FileInputStream in=new FileInputStream(manifest)){
            byte[] b=new byte[(int)Math.min(manifest.length(),65536)];int n=in.read(b);
            JSONObject j=new JSONObject(new String(b,0,Math.max(0,n),java.nio.charset.StandardCharsets.UTF_8));
            manifestOk="QNN_HTP".equalsIgnoreCase(j.optString("backend"))
                &&"FSR4".equalsIgnoreCase(j.optString("technology"))&&"SM8550".equalsIgnoreCase(j.optString("soc"))
                &&j.optInt("htp_arch",-1)==73&&SR_MODEL.equals(j.optString("sr_model"))&&FG_MODEL.equals(j.optString("fg_model"))
                &&j.optString("sr_sha256").equalsIgnoreCase(sha256(sr))&&j.optString("fg_sha256").equalsIgnoreCase(sha256(fg));
        }catch(Throwable t){Log.w("WinNative-FSR4","FSR4 model manifest rejected",t);}
        String reason="";
        if(!target)reason+="target is not SM8550/HTP v73; ";
        if(!qnn)reason+="QNN HTP/System provider unavailable or too old; ";
        if(!srOk)reason+=SR_MODEL+" missing; ";
        if(!fgOk)reason+=FG_MODEL+" missing; ";
        if(!manifestOk)reason+="v73 model manifest/SHA-256 validation failed; ";
        if(reason.isEmpty())reason="v73 runtime and model assets validated";
        return new Report(soc,target,qnn,srOk,fgOk,manifestOk,dir.getAbsolutePath(),probe,reason);
    }
    private static String sha256(File f)throws Exception{
        MessageDigest d=MessageDigest.getInstance("SHA-256");
        try(FileInputStream in=new FileInputStream(f)){byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)d.update(b,0,n);}
        StringBuilder s=new StringBuilder();for(byte x:d.digest())s.append(String.format(Locale.ROOT,"%02x",x&255));return s.toString();
    }
}