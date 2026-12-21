// prism.dll  --  injected into the live Minecraft JVM (javaw.exe).
//
// Phase 0b/0c milestone: once loaded inside the target, locate the running JVM,
// attach a native thread to it, obtain a JNIEnv, and prove the bridge works by
// reading the JNI version and resolving a core class. All output goes to a log
// file (the host process has no console), so we can confirm from outside.
//
// We do NOT link against jvm.dll. JNI_GetCreatedJavaVMs is resolved at runtime
// from the jvm.dll the target already loaded -- that keeps the DLL portable
// across JRE versions/paths (Lunar ships its own zulu JRE).
#include <windows.h>
#include <jni.h>
#include <cstdio>
#include <cstdarg>
#include <vector>

static const char* LOG_PATH = "C:\\Users\\user\\prism\\prism_native.log";

// install the in-game GL box ESP (gl_overlay.cpp)
bool gl_overlay_install(JNIEnv* env, jclass bridgeCls);
// install the JVMTI agent for bytecode render-loop hooking (jvmti_hook.cpp)
void jvmti_install(JavaVM* vm);
// retransform the already-loaded target render class to apply the hook (jvmti_hook.cpp)
void jvmti_retransform_target(JNIEnv* env);

void plog(const char* fmt, ...) {
    FILE* f = fopen(LOG_PATH, "a");
    if (!f) return;
    SYSTEMTIME t; GetLocalTime(&t);
    fprintf(f, "[%02d:%02d:%02d] ", t.wHour, t.wMinute, t.wSecond);
    va_list ap; va_start(ap, fmt); vfprintf(f, fmt, ap); va_end(ap);
    fputc('\n', f);
    fclose(f);
}

typedef jint (JNICALL *GetCreatedJavaVMs_t)(JavaVM**, jsize, jsize*);

// Load "<name>.class" sitting next to prism.dll and DefineClass it into the
// system classloader -- or reuse it if a prior injection already defined it
// (avoids LinkageError "duplicate class definition" on re-inject). Returns the
// jclass or nullptr.
static jclass define_or_find(JNIEnv* env, const char* name) {
    jclass existing = env->FindClass(name);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (existing) return existing;

    char path[MAX_PATH] = {0};
    HMODULE self = nullptr;
    GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS |
                       GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                       (LPCSTR)&define_or_find, &self);
    GetModuleFileNameA(self, path, MAX_PATH);
    char* slash = strrchr(path, '\\');
    char file[64]; snprintf(file, sizeof(file), "%s.class", name);
    if (slash) strcpy(slash + 1, file); else strcpy(path, file);

    FILE* f = fopen(path, "rb");
    if (!f) { plog("[prism] %s not found (%s)", file, path); return nullptr; }
    fseek(f, 0, SEEK_END); long n = ftell(f); fseek(f, 0, SEEK_SET);
    std::vector<char> buf(n > 0 ? n : 0);
    size_t rd = (n > 0) ? fread(buf.data(), 1, (size_t)n, f) : 0;
    fclose(f);
    if (rd == 0) { plog("[prism] %s empty", file); return nullptr; }

    jclass clCls = env->FindClass("java/lang/ClassLoader");
    jmethodID getSys = clCls ? env->GetStaticMethodID(clCls, "getSystemClassLoader",
                                   "()Ljava/lang/ClassLoader;") : nullptr;
    jobject loader = getSys ? env->CallStaticObjectMethod(clCls, getSys) : nullptr;

    jclass c = env->DefineClass(name, loader, (const jbyte*)buf.data(), (jsize)rd);
    if (!c) {
        if (env->ExceptionCheck()) {
            jthrowable ex = env->ExceptionOccurred(); env->ExceptionClear();
            jclass exCls = env->GetObjectClass(ex);
            jmethodID ts = env->GetMethodID(exCls, "toString", "()Ljava/lang/String;");
            jstring s = ts ? (jstring)env->CallObjectMethod(ex, ts) : nullptr;
            if (s) {
                const char* cs = env->GetStringUTFChars(s, nullptr);
                plog("[prism] DefineClass(%s) failed: %s", name, cs ? cs : "?");
                env->ReleaseStringUTFChars(s, cs);
            } else plog("[prism] DefineClass(%s) failed", name);
            if (env->ExceptionCheck()) env->ExceptionClear();
        } else plog("[prism] DefineClass(%s) failed (no exception)", name);
    }
    return c;
}

// Phase 1a: DefineClass-load Payload.class (sitting next to prism.dll) into the
// live JVM via the system classloader, then call Payload.run(). This is "run our
// own Java in-process" -- the foundation for the Java-side client.
static void run_payload(JNIEnv* env) {
    jclass payload = define_or_find(env, "Payload");
    if (!payload) { plog("[prism] no Payload -- skip 1a"); return; }

    jmethodID run = env->GetStaticMethodID(payload, "run", "()I");
    if (!run) { if (env->ExceptionCheck()) env->ExceptionClear();
        plog("[prism] Payload.run()I not found"); return; }

    jint r = env->CallStaticIntMethod(payload, run);
    if (env->ExceptionCheck()) { env->ExceptionClear(); plog("[prism] Payload.run threw"); return; }
    plog("[prism] Payload.run() returned %d -- our Java executed in-process", r);
}

static DWORD WINAPI prism_main(LPVOID) {
    plog("[prism] injected into pid %lu", GetCurrentProcessId());

    HMODULE jvm = GetModuleHandleA("jvm.dll");
    if (!jvm) { plog("[prism] jvm.dll not loaded in target"); return 1; }

    auto getVMs = (GetCreatedJavaVMs_t)GetProcAddress(jvm, "JNI_GetCreatedJavaVMs");
    if (!getVMs) { plog("[prism] JNI_GetCreatedJavaVMs not exported"); return 1; }

    JavaVM* vm = nullptr; jsize count = 0;
    jint rc = getVMs(&vm, 1, &count);
    if (rc != JNI_OK || count == 0 || !vm) { plog("[prism] no created JVM (rc=%d n=%d)", rc, count); return 1; }
    plog("[prism] found JavaVM* = %p", (void*)vm);

    JNIEnv* env = nullptr;
    rc = vm->AttachCurrentThread((void**)&env, nullptr);
    if (rc != JNI_OK || !env) { plog("[prism] AttachCurrentThread failed (rc=%d)", rc); return 1; }

    // ---- proof of life: the native code is now talking to the running game ----
    jint ver = env->GetVersion();
    plog("[prism] JNIEnv attached. JNI version = 0x%08x (%d.%d)",
         ver, (ver >> 16) & 0xffff, ver & 0xffff);

    jclass sys = env->FindClass("java/lang/System");
    plog("[prism] FindClass(java/lang/System) = %p", (void*)sys);
    if (sys) {
        // read a real value from the live VM: System.getProperty("java.version")
        jmethodID getProp = env->GetStaticMethodID(sys, "getProperty",
                                "(Ljava/lang/String;)Ljava/lang/String;");
        if (getProp) {
            jstring key = env->NewStringUTF("java.version");
            jstring val = (jstring)env->CallStaticObjectMethod(sys, getProp, key);
            if (val) {
                const char* s = env->GetStringUTFChars(val, nullptr);
                plog("[prism] live JVM java.version = %s", s ? s : "(null)");
                env->ReleaseStringUTFChars(val, s);
            }
        }
    }
    if (env->ExceptionCheck()) { env->ExceptionClear(); plog("[prism] (cleared a pending JNI exception)"); }

    // Phase 0c practice (headless): if the throwaway `Target` class is loaded,
    // read its live static X/Y/Z the same way we'll read the game's player.
    // In the real game this becomes: resolve the (obf/mapped) client+entity
    // classes and read the player position fields.
    jclass tgt = env->FindClass("Target");
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (tgt) {
        jfieldID fx = env->GetStaticFieldID(tgt, "x", "D");
        jfieldID fy = env->GetStaticFieldID(tgt, "y", "D");
        jfieldID fz = env->GetStaticFieldID(tgt, "z", "D");
        if (fx && fy && fz) {
            double x = env->GetStaticDoubleField(tgt, fx);
            double y = env->GetStaticDoubleField(tgt, fy);
            double z = env->GetStaticDoubleField(tgt, fz);
            plog("[prism] Target position  X=%.3f  Y=%.3f  Z=%.3f", x, y, z);
        } else {
            plog("[prism] Target found but x/y/z fields missing");
        }
        if (env->ExceptionCheck()) env->ExceptionClear();
    } else {
        plog("[prism] (no Target class -- real game or plain JVM)");
    }

    // Phase 1c: install the in-game GL box ESP + register its Java bridge,
    // BEFORE running the payload (so prism.* can call GlBridge.push safely).
    jclass bridge = define_or_find(env, "prism/GlBridge");
    gl_overlay_install(env, bridge);

    // robust path: install JVMTI agent (bytecode render-loop hook foundation)
    jvmti_install(vm);

    // Phase 1a: run our own Java payload in-process.
    run_payload(env);

    // robust path: payload (transformer delegate + RenderHook) is up -> retransform
    // the already-loaded Gui class so the bytecode HUD hook goes live, no restart.
    jvmti_retransform_target(env);

    vm->DetachCurrentThread();
    plog("[prism] detached cleanly. bridge OK.");
    return 0;
}

BOOL APIENTRY DllMain(HMODULE h, DWORD reason, LPVOID) {
    if (reason == DLL_PROCESS_ATTACH) {
        DisableThreadLibraryCalls(h);
        // never do real work on the loader lock -- hand off to our own thread
        HANDLE t = CreateThread(nullptr, 0, prism_main, nullptr, 0, nullptr);
        if (t) CloseHandle(t);
    }
    return TRUE;
}
