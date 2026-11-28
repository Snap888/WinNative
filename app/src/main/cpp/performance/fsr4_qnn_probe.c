#include <jni.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <android/log.h>
#define TAG "WinNative-FSR4"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
typedef struct { uint32_t major, minor, patch; } QnnVersion;
typedef struct { QnnVersion coreApiVersion; QnnVersion backendApiVersion; } QnnApiVersion;
typedef struct { uint32_t backendId; const char *providerName; QnnApiVersion apiVersion; const void *implementation; } QnnInterfacePrefix;
typedef struct { uint32_t backendId; const char *providerName; QnnVersion systemApiVersion; const void *implementation; } QnnSystemInterfacePrefix;
typedef uint64_t (*QnnGetProvidersFn)(const QnnInterfacePrefix ***providers, uint32_t *count);
typedef uint64_t (*QnnSystemGetProvidersFn)(const QnnSystemInterfacePrefix ***providers, uint32_t *count);
static void *open_first(const char *const *names) {
    for (size_t i=0; names[i]; ++i) { void *h=dlopen(names[i],RTLD_NOW|RTLD_LOCAL); if(h){LOGI("loaded %s",names[i]);return h;} }
    return NULL;
}
JNIEXPORT jstring JNICALL Java_com_winlator_cmod_runtime_display_performance_Fsr4NpuNative_nativeProbe(JNIEnv *env,jclass clazz) {
    (void)clazz;
    static const char *const hn[]={"libQnnHtp.so","/vendor/lib64/libQnnHtp.so","/system/lib64/libQnnHtp.so",NULL};
    static const char *const sn[]={"libQnnSystem.so","/vendor/lib64/libQnnSystem.so","/system/lib64/libQnnSystem.so",NULL};
    void *h= open_first(hn), *s=open_first(sn);
    uint32_t hc=0,sc=0,hm=0,hnn=0,hp=0,sm=0,sn2=0,sp=0;
    int hpv=0,spv=0; char provider[96]="none";
    if(h){QnnGetProvidersFn f=(QnnGetProvidersFn)dlsym(h,"QnnInterface_getProviders"); if(f){
        const QnnInterfacePrefix **list=NULL;
        if(f(&list,&hc)==0&&list) for(uint32_t i=0;i<hc;i++){const QnnInterfacePrefix *p=list[i];if(!p)continue;
            const char *n=p->providerName?p->providerName:"";
            if(strstr(n,"HTP")||strstr(n,"Htp")||hc==1){hpv=1;hm=p->apiVersion.backendApiVersion.major;hnn=p->apiVersion.backendApiVersion.minor;hp=p->apiVersion.backendApiVersion.patch;snprintf(provider,sizeof(provider),"%s",n);break;}
        }
    }}
    if(s){QnnSystemGetProvidersFn f=(QnnSystemGetProvidersFn)dlsym(s,"QnnSystemInterface_getProviders");if(f){
        const QnnSystemInterfacePrefix **list=NULL;
        if(f(&list,&sc)==0&&list&&sc&&list[0]){spv=1;sm=list[0]->systemApiVersion.major;sn2=list[0]->systemApiVersion.minor;sp=list[0]->systemApiVersion.patch;}
    }}
    char json[512];snprintf(json,sizeof(json),
      "{\"htp_library\":%s,\"system_library\":%s,\"htp_provider\":%s,\"system_provider\":%s,\"htp_provider_count\":%u,\"system_provider_count\":%u,\"htp_api\":\"%u.%u.%u\",\"system_api\":\"%u.%u.%u\",\"provider\":\"%s\"}",
      h?"true":"false",s?"true":"false",hpv?"true":"false",spv?"true":"false",hc,sc,hm,hnn,hp,sm,sn2,sp,provider);
    LOGI("QNN probe: %s",json);if(h)dlclose(h);if(s)dlclose(s);return (*env)->NewStringUTF(env,json);
}