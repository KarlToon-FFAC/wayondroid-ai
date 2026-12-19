#include <jni.h>
#include <stdint.h>
#include <dlfcn.h>

#define JNI(name) Java_ai_agentos_console_MandarinStream_##name
static void *(*model_new)(const char*);
static void *(*recognizer_new)(void*,float);
static void *(*recognizer_new_grm)(void*,float,const char*);
static void (*release_recognizer)(void*);
static int (*feed)(void*,const short*,int);
static const char *(*result)(void*), *(*partial)(void*), *(*last_result)(void*);

JNIEXPORT jlong JNICALL JNI(load)(JNIEnv *e,jclass c,jstring path) {
    void *lib=dlopen("libvosk.so",RTLD_NOW|RTLD_LOCAL);
    if (!lib) return 0;
    model_new=dlsym(lib,"vosk_model_new");
    recognizer_new=dlsym(lib,"vosk_recognizer_new");
    recognizer_new_grm=dlsym(lib,"vosk_recognizer_new_grm");
    release_recognizer=dlsym(lib,"vosk_recognizer_free");
    feed=dlsym(lib,"vosk_recognizer_accept_waveform_s");
    result=dlsym(lib,"vosk_recognizer_result");
    partial=dlsym(lib,"vosk_recognizer_partial_result");
    last_result=dlsym(lib,"vosk_recognizer_final_result");
    if (!model_new||!recognizer_new||!release_recognizer||!feed||!result||!partial||!last_result) return 0;
    void (*set_log)(int)=dlsym(lib,"vosk_set_log_level");
    if (set_log) set_log(-1);
    const char *p=(*e)->GetStringUTFChars(e,path,0);
    if (!p) return 0;
    void *m=model_new(p);
    (*e)->ReleaseStringUTFChars(e,path,p);
    return (jlong)(intptr_t)m;
}
JNIEXPORT jlong JNICALL JNI(open)(JNIEnv *e,jclass c,jlong m) {
    return (jlong)(intptr_t)recognizer_new((void*)(intptr_t)m,16000.f);
}
JNIEXPORT jlong JNICALL JNI(openWake)(JNIEnv *e,jclass c,jlong m) {
    // Keep an unknown-word alternative so arbitrary speech can be rejected.
    const char *grammar = "[\"你好 多多\",\"你好 多 多\",\"[unk]\"]";
    return recognizer_new_grm
        ? (jlong)(intptr_t)recognizer_new_grm((void*)(intptr_t)m,16000.f,grammar)
        : 0;
}
JNIEXPORT jstring JNICALL JNI(decode)(JNIEnv *e,jclass c,jlong handle,jshortArray a,jint n) {
    void *r=(void*)(intptr_t)handle;
    if (!r) return 0;
    if (n==0) return (*e)->NewStringUTF(e,last_result(r));
    if (n<0 || n>(*e)->GetArrayLength(e,a)) return 0;
    jshort *data=(*e)->GetShortArrayElements(e,a,0);
    if (!data) return 0;
    int done=feed(r,data,n);
    (*e)->ReleaseShortArrayElements(e,a,data,JNI_ABORT);
    if (done<0) return 0;
    const char *s=done ? result(r) : partial(r);
    return s ? (*e)->NewStringUTF(e,s) : 0;
}
JNIEXPORT void JNICALL JNI(release)(JNIEnv *e,jclass c,jlong h) {
    if (h) release_recognizer((void*)(intptr_t)h);
}
