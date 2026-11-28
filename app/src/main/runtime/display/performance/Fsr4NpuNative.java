package com.winlator.cmod.runtime.display.performance;

public final class Fsr4NpuNative {
    private static final boolean AVAILABLE;
    static {
        boolean loaded;
        try { System.loadLibrary("fsr4qnn"); loaded=true; }
        catch (Throwable ignored) { loaded=false; }
        AVAILABLE=loaded;
    }
    private Fsr4NpuNative() {}
    public static String probe() {
        if(!AVAILABLE)return "{\"native_probe\":false}";
        try { String s=nativeProbe(); return s!=null?s:"{\"native_probe\":false}"; }
        catch(Throwable ignored){return "{\"native_probe\":false}";}
    }
    private static native String nativeProbe();
}