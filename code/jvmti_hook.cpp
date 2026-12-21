// jvmti_hook.cpp -- the robust path. Turn prism's DLL into a JVMTI agent so we can
// instrument Minecraft's own bytecode at runtime (the "Vape way"): hook a render
// method from INSIDE the render pipeline, where MC manages all GL state, instead
// of drawing raw GL at SwapBuffers.
//
// Step 1 (this file): acquire a jvmtiEnv, take the retransform capability, and
// enable ClassFileLoadHook -- logging the classes we see proves the agent works.
// Next steps: RetransformClasses on the target render class + rewrite its bytecode
// (via a Java/ASM transformer) to call back into prism each frame.
#include <jvmti.h>
#include <cstring>

extern void plog(const char* fmt, ...);

static jvmtiEnv* g_jvmti = nullptr;
static int g_cflhSeen = 0;

// the target class internal name (e.g. "net/minecraft/client/gui/Gui" on Lunar, or
// the obf "giq" on vanilla), read from GlBridge.hookClass at retransform time.
static char g_hookClass[256] = {0};

// fires as classes load and on RetransformClasses. For the target render class we
// hand the bytecode to the Java/ASM transformer (prism.GlBridge.transformClass) and
// install the rewritten bytes; everything else is logged (early) and passed through.
static void JNICALL onClassFileLoad(jvmtiEnv*, JNIEnv* env, jclass /*beingRedefined*/,
        jobject /*loader*/, const char* name, jobject, jint dataLen, const unsigned char* data,
        jint* newLen, unsigned char** newData) {
    if (!name) return;
    bool isTarget = (g_hookClass[0] && strcmp(name, g_hookClass) == 0);
    if (!isTarget) {
        if (g_cflhSeen < 15) { plog("[jvmti] class load: %s (%d b)", name, dataLen); g_cflhSeen++; }
        return;
    }
    if (!env || !g_jvmti) return;

    jclass br = env->FindClass("prism/GlBridge");
    if (!br) { env->ExceptionClear(); plog("[jvmti] GlBridge not found for transform"); return; }
    jmethodID m = env->GetStaticMethodID(br, "transformClass", "(Ljava/lang/String;[B)[B");
    if (!m) { env->ExceptionClear(); plog("[jvmti] GlBridge.transformClass missing"); return; }

    jstring jn = env->NewStringUTF(name);
    jbyteArray jin = env->NewByteArray(dataLen);
    env->SetByteArrayRegion(jin, 0, dataLen, (const jbyte*)data);
    jbyteArray jout = (jbyteArray)env->CallStaticObjectMethod(br, m, jn, jin);
    if (env->ExceptionCheck()) { env->ExceptionClear(); plog("[jvmti] transformClass threw"); return; }
    if (!jout) { plog("[jvmti] transform returned null (unchanged)"); return; }

    jsize outN = env->GetArrayLength(jout);
    unsigned char* buf = nullptr;
    if (g_jvmti->Allocate(outN, &buf) != JVMTI_ERROR_NONE || !buf) return;
    env->GetByteArrayRegion(jout, 0, outN, (jbyte*)buf);
    *newData = buf; *newLen = outN;
    plog("[jvmti] transformed %s: %d -> %d bytes", name, dataLen, (int)outN);
}

// Read GlBridge.hookClass (set by the Java payload) into g_hookClass. Returns true
// if a non-empty target is available.
static bool load_hook_class(JNIEnv* env) {
    g_hookClass[0] = 0;
    if (!env) return false;
    jclass br = env->FindClass("prism/GlBridge");
    if (!br) { env->ExceptionClear(); plog("[jvmti] GlBridge not found for hookClass"); return false; }
    jfieldID fid = env->GetStaticFieldID(br, "hookClass", "Ljava/lang/String;");
    if (!fid) { env->ExceptionClear(); plog("[jvmti] GlBridge.hookClass field missing"); return false; }
    jstring s = (jstring)env->GetStaticObjectField(br, fid);
    if (!s) { plog("[jvmti] hookClass not set (no HUD hook this run)"); return false; }
    const char* cs = env->GetStringUTFChars(s, nullptr);
    if (cs) { strncpy(g_hookClass, cs, sizeof(g_hookClass) - 1); env->ReleaseStringUTFChars(s, cs); }
    plog("[jvmti] hook target class = %s", g_hookClass);
    return g_hookClass[0] != 0;
}

// Find the already-loaded target class and retransform it so our hook applies
// without a game restart. Called once the Java payload (and thus the transformer
// delegate + hookClass) is up. Safe to call repeatedly.
void jvmti_retransform_target(JNIEnv* env) {
    if (!g_jvmti) return;
    if (!load_hook_class(env)) return;

    char sigWant[260];
    snprintf(sigWant, sizeof(sigWant), "L%s;", g_hookClass);

    jint n = 0; jclass* classes = nullptr;
    if (g_jvmti->GetLoadedClasses(&n, &classes) != JVMTI_ERROR_NONE) { plog("[jvmti] GetLoadedClasses failed"); return; }
    bool found = false;
    for (jint i = 0; i < n; i++) {
        char* sig = nullptr;
        if (g_jvmti->GetClassSignature(classes[i], &sig, nullptr) == JVMTI_ERROR_NONE && sig) {
            if (strcmp(sig, sigWant) == 0) {
                found = true;
                jvmtiError e = g_jvmti->RetransformClasses(1, &classes[i]);
                plog("[jvmti] RetransformClasses(%s) -> err=%d", g_hookClass, e);
            }
            g_jvmti->Deallocate((unsigned char*)sig);
        }
    }
    g_jvmti->Deallocate((unsigned char*)classes);
    if (!found) plog("[jvmti] target %s not loaded yet (CFLH will catch a fresh load)", sigWant);
}

// called from prism.cpp after we have the JavaVM.
void jvmti_install(JavaVM* vm) {
    static bool done = false;
    if (done) return;

    if (vm->GetEnv((void**)&g_jvmti, JVMTI_VERSION_1_2) != JNI_OK || !g_jvmti) {
        plog("[jvmti] GetEnv(JVMTI) failed -- agent unavailable"); return;
    }
    jvmtiCapabilities caps; memset(&caps, 0, sizeof(caps));
    caps.can_retransform_classes = 1;
    caps.can_retransform_any_class = 1;
    jvmtiError e = g_jvmti->AddCapabilities(&caps);
    if (e != JVMTI_ERROR_NONE) { plog("[jvmti] AddCapabilities failed (err=%d)", e); return; }

    jvmtiEventCallbacks cb; memset(&cb, 0, sizeof(cb));
    cb.ClassFileLoadHook = onClassFileLoad;
    if (g_jvmti->SetEventCallbacks(&cb, sizeof(cb)) != JVMTI_ERROR_NONE) {
        plog("[jvmti] SetEventCallbacks failed"); return;
    }
    g_jvmti->SetEventNotificationMode(JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, nullptr);
    done = true;
    plog("[jvmti] agent installed, ClassFileLoadHook enabled");
}
