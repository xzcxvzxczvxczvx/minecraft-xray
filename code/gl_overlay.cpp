// gl_overlay.cpp -- in-game ESP box renderer for prism.
//
// Hooks gdi32!SwapBuffers (what GLFW/LWJGL calls each frame on the render
// thread, context current) and draws line geometry pushed from Java into the
// game's own framebuffer. Because we draw INSIDE the frame, this works in true
// exclusive fullscreen and adapts to any resolution -- unlike a separate window.
//
// MC 1.21 uses an OpenGL 3.2 CORE context (no fixed-function / immediate mode),
// so we set up a tiny GLSL-150 shader + VAO/VBO and draw GL_LINES.
//
// Java side pushes per-vertex (a, b, r, g, bl, alpha) where (a,b) are camera
// tangent-space coords (camRight/camFwd, camUp/camFwd). The vertex shader turns
// those into NDC using uScale = (1/tanHalfFovX, 1/tanHalfFovY); we compute the
// aspect here for free from the GL viewport. Depth test off => wallhack boxes.
#include <windows.h>
#include <jni.h>
#include <GL/gl.h>
#include "MinHook.h"
#include <cstdint>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <unordered_map>

extern void plog(const char* fmt, ...);   // from prism.cpp

// ---- GL enums not in the 1.1 gl.h ----
#define GL_FRAGMENT_SHADER 0x8B30
#define GL_VERTEX_SHADER   0x8B31
#define GL_COMPILE_STATUS  0x8B81
#define GL_LINK_STATUS     0x8B82
#define GL_ARRAY_BUFFER    0x8892
#define GL_DYNAMIC_DRAW    0x88E8
#define GL_STATIC_DRAW     0x88E4
#define GL_CURRENT_PROGRAM        0x8B8D
#define GL_ARRAY_BUFFER_BINDING   0x8894
#define GL_VERTEX_ARRAY_BINDING   0x85B5
#define GL_BGRA                          0x80E1
#define GL_UNSIGNED_INT_8_8_8_8_REV      0x8367
#define GL_CLAMP_TO_EDGE                 0x812F
#define GL_TEXTURE0                      0x84C0
#define GL_ACTIVE_TEXTURE                0x84E0
#define GL_TEXTURE_BINDING_2D            0x8069
#define GL_SAMPLER_BINDING               0x8919
#define GL_BLEND_SRC                     0x0BE1
#define GL_BLEND_DST                     0x0BE0

// ---- modern GL function pointer types ----
typedef GLuint (APIENTRY *PFNglCreateShader)(GLenum);
typedef void   (APIENTRY *PFNglShaderSource)(GLuint, GLsizei, const char* const*, const GLint*);
typedef void   (APIENTRY *PFNglCompileShader)(GLuint);
typedef void   (APIENTRY *PFNglGetShaderiv)(GLuint, GLenum, GLint*);
typedef void   (APIENTRY *PFNglGetShaderInfoLog)(GLuint, GLsizei, GLsizei*, char*);
typedef GLuint (APIENTRY *PFNglCreateProgram)(void);
typedef void   (APIENTRY *PFNglAttachShader)(GLuint, GLuint);
typedef void   (APIENTRY *PFNglLinkProgram)(GLuint);
typedef void   (APIENTRY *PFNglGetProgramiv)(GLuint, GLenum, GLint*);
typedef void   (APIENTRY *PFNglUseProgram)(GLuint);
typedef void   (APIENTRY *PFNglDeleteShader)(GLuint);
typedef void   (APIENTRY *PFNglGenVertexArrays)(GLsizei, GLuint*);
typedef void   (APIENTRY *PFNglBindVertexArray)(GLuint);
typedef void   (APIENTRY *PFNglGenBuffers)(GLsizei, GLuint*);
typedef void   (APIENTRY *PFNglBindBuffer)(GLenum, GLuint);
typedef void   (APIENTRY *PFNglDeleteBuffers)(GLsizei, const GLuint*);
static PFNglDeleteBuffers p_glDeleteBuffers;
typedef void   (APIENTRY *PFNglBufferData)(GLenum, ptrdiff_t, const void*, GLenum);
typedef void   (APIENTRY *PFNglVertexAttribPointer)(GLuint, GLint, GLenum, GLboolean, GLsizei, const void*);
typedef void   (APIENTRY *PFNglEnableVertexAttribArray)(GLuint);
typedef GLint  (APIENTRY *PFNglGetAttribLocation)(GLuint, const char*);
typedef GLint  (APIENTRY *PFNglGetUniformLocation)(GLuint, const char*);
typedef void   (APIENTRY *PFNglUniform2f)(GLint, GLfloat, GLfloat);
typedef void   (APIENTRY *PFNglUniformMatrix4fv)(GLint, GLsizei, GLboolean, const GLfloat*);
static PFNglUniformMatrix4fv p_glUniformMatrix4fv;
typedef void   (APIENTRY *PFNglActiveTexture)(GLenum);
typedef void   (APIENTRY *PFNglUniform1i)(GLint, GLint);
typedef void   (APIENTRY *PFNglBindSampler)(GLuint, GLuint);
static PFNglActiveTexture p_glActiveTexture;
static PFNglUniform1i     p_glUniform1i;
static PFNglBindSampler   p_glBindSampler;

static PFNglCreateShader            p_glCreateShader;
static PFNglShaderSource            p_glShaderSource;
static PFNglCompileShader           p_glCompileShader;
static PFNglGetShaderiv             p_glGetShaderiv;
static PFNglGetShaderInfoLog        p_glGetShaderInfoLog;
static PFNglCreateProgram           p_glCreateProgram;
static PFNglAttachShader            p_glAttachShader;
static PFNglLinkProgram             p_glLinkProgram;
static PFNglGetProgramiv            p_glGetProgramiv;
static PFNglUseProgram              p_glUseProgram;
static PFNglDeleteShader            p_glDeleteShader;
static PFNglGenVertexArrays         p_glGenVertexArrays;
static PFNglBindVertexArray         p_glBindVertexArray;
static PFNglGenBuffers              p_glGenBuffers;
static PFNglBindBuffer              p_glBindBuffer;
static PFNglBufferData              p_glBufferData;
static PFNglVertexAttribPointer     p_glVertexAttribPointer;
static PFNglEnableVertexAttribArray p_glEnableVertexAttribArray;
static PFNglGetAttribLocation       p_glGetAttribLocation;
static PFNglGetUniformLocation      p_glGetUniformLocation;
static PFNglUniform2f               p_glUniform2f;

template <typename T> static void glload(T& fn, const char* name) {
    fn = (T)wglGetProcAddress(name);
}

// ---- shared vertex buffer (Java pushes, hook draws) ----
static CRITICAL_SECTION g_cs;
static float* g_verts = nullptr;   // [a,b,r,g,bl,alpha] * g_count
static int    g_count = 0;         // vertex count
static int    g_cap   = 0;         // capacity in floats
static bool   g_csInit = false;
static const int STRIDE = 6;

// ---- GL objects (created lazily on the render thread) ----
static bool   g_glReady = false;
static GLuint g_prog = 0, g_vao = 0, g_vbo = 0;
static GLint  g_uScale = -1;
static float  g_fovDeg = 70.0f;    // vertical FOV (MC default); TODO read live

static const char* VS =
    "#version 150\n"
    "in vec2 ab; in vec4 col; out vec4 vc; uniform vec2 uScale;\n"
    "void main(){ vc = col; gl_Position = vec4(ab.x*uScale.x, ab.y*uScale.y, 0.0, 1.0); }\n";
static const char* FS =
    "#version 150\n"
    "in vec4 vc; out vec4 o; void main(){ o = vc; }\n";

static GLuint compile(GLenum type, const char* src) {
    GLuint s = p_glCreateShader(type);
    p_glShaderSource(s, 1, &src, nullptr);
    p_glCompileShader(s);
    GLint ok = 0; p_glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[512]; GLsizei n = 0; p_glGetShaderInfoLog(s, sizeof(log), &n, log);
        plog("[prism gl] shader compile failed: %.*s", (int)n, log);
    }
    return s;
}

static bool initGL() {
    glload(p_glCreateShader, "glCreateShader");
    glload(p_glShaderSource, "glShaderSource");
    glload(p_glCompileShader, "glCompileShader");
    glload(p_glGetShaderiv, "glGetShaderiv");
    glload(p_glGetShaderInfoLog, "glGetShaderInfoLog");
    glload(p_glCreateProgram, "glCreateProgram");
    glload(p_glAttachShader, "glAttachShader");
    glload(p_glLinkProgram, "glLinkProgram");
    glload(p_glGetProgramiv, "glGetProgramiv");
    glload(p_glUseProgram, "glUseProgram");
    glload(p_glDeleteShader, "glDeleteShader");
    glload(p_glGenVertexArrays, "glGenVertexArrays");
    glload(p_glBindVertexArray, "glBindVertexArray");
    glload(p_glGenBuffers, "glGenBuffers");
    glload(p_glBindBuffer, "glBindBuffer");
    glload(p_glBufferData, "glBufferData");
    glload(p_glVertexAttribPointer, "glVertexAttribPointer");
    glload(p_glEnableVertexAttribArray, "glEnableVertexAttribArray");
    glload(p_glGetAttribLocation, "glGetAttribLocation");
    glload(p_glGetUniformLocation, "glGetUniformLocation");
    glload(p_glUniform2f, "glUniform2f");
    if (!p_glCreateShader || !p_glGenVertexArrays || !p_glUseProgram) {
        plog("[prism gl] failed to load modern GL entry points"); return false;
    }

    GLuint vs = compile(GL_VERTEX_SHADER, VS), fs = compile(GL_FRAGMENT_SHADER, FS);
    g_prog = p_glCreateProgram();
    p_glAttachShader(g_prog, vs); p_glAttachShader(g_prog, fs);
    p_glLinkProgram(g_prog);
    GLint ok = 0; p_glGetProgramiv(g_prog, GL_LINK_STATUS, &ok);
    if (!ok) { plog("[prism gl] program link failed"); return false; }
    p_glDeleteShader(vs); p_glDeleteShader(fs);

    p_glGenVertexArrays(1, &g_vao);
    p_glGenBuffers(1, &g_vbo);
    p_glBindVertexArray(g_vao);
    p_glBindBuffer(GL_ARRAY_BUFFER, g_vbo);
    GLint locAB  = p_glGetAttribLocation(g_prog, "ab");
    GLint locCol = p_glGetAttribLocation(g_prog, "col");
    p_glEnableVertexAttribArray(locAB);
    p_glVertexAttribPointer(locAB, 2, GL_FLOAT, GL_FALSE, STRIDE * sizeof(float), (void*)0);
    p_glEnableVertexAttribArray(locCol);
    p_glVertexAttribPointer(locCol, 4, GL_FLOAT, GL_FALSE, STRIDE * sizeof(float), (void*)(2 * sizeof(float)));
    g_uScale = p_glGetUniformLocation(g_prog, "uScale");
    p_glBindVertexArray(0);

    plog("[prism gl] GL resources ready (prog=%u vao=%u vbo=%u)", g_prog, g_vao, g_vbo);
    return true;
}

static void drawOverlay() {
    if (!wglGetCurrentContext()) return;
    if (!g_glReady) { g_glReady = initGL(); if (!g_glReady) return; }

    int count; static float* local = nullptr; static int localCap = 0;
    EnterCriticalSection(&g_cs);
    count = g_count;
    if (count > 0) {
        int floats = count * STRIDE;
        if (floats > localCap) { local = (float*)realloc(local, floats * sizeof(float)); localCap = floats; }
        memcpy(local, g_verts, floats * sizeof(float));
    }
    LeaveCriticalSection(&g_cs);
    if (count <= 0) return;

    // Java already projected to NDC using the game's live projection matrix
    // (adapts to FOV/aspect/dynamic FOV), so the shader scale is identity.

    // save state
    GLint prevProg = 0, prevVAO = 0, prevBuf = 0;
    glGetIntegerv(GL_CURRENT_PROGRAM, &prevProg);
    glGetIntegerv(GL_VERTEX_ARRAY_BINDING, &prevVAO);
    glGetIntegerv(GL_ARRAY_BUFFER_BINDING, &prevBuf);
    GLboolean depthOn = glIsEnabled(GL_DEPTH_TEST);
    GLboolean blendOn = glIsEnabled(GL_BLEND);

    glDisable(GL_DEPTH_TEST);
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    glLineWidth(1.5f);

    p_glUseProgram(g_prog);
    p_glBindVertexArray(g_vao);
    p_glBindBuffer(GL_ARRAY_BUFFER, g_vbo);
    p_glBufferData(GL_ARRAY_BUFFER, (ptrdiff_t)count * STRIDE * sizeof(float), local, GL_DYNAMIC_DRAW);
    if (g_uScale >= 0) p_glUniform2f(g_uScale, 1.0f, 1.0f);
    glDrawArrays(GL_LINES, 0, count);

    // restore
    p_glUseProgram((GLuint)prevProg);
    p_glBindVertexArray((GLuint)prevVAO);
    p_glBindBuffer(GL_ARRAY_BUFFER, (GLuint)prevBuf);
    if (depthOn) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
    if (!blendOn) glDisable(GL_BLEND);
}

// ============ cap-free 3D world boxes: ONE VBO PER CHUNK (Wurst/Meteor-style) ============
// Each loaded chunk gets its own small GPU buffer of world-space box geometry. When a
// chunk's ore set changes we re-upload only THAT chunk (a few KB) via setChunkGeom;
// when it leaves range we delete it via removeChunk. So walking into new chunks costs a
// handful of tiny uploads instead of re-uploading every box. Each frame sets one view-
// projection matrix (setView) and draws every chunk buffer. All GL here runs on the
// render thread (setChunkGeom/removeChunk are called from the per-frame callback).
static const int STRIDE3 = 7;          // x,y,z, r,g,b,a (world-space pos + color)
static GLuint g_prog3 = 0, g_vao3 = 0;
static GLint  g_uMVP = -1, g_locWp3 = -1, g_locCol3 = -1;
static bool   g_gl3Ready = false;
static float  g_mvp[16] = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};

struct ChunkBuf { GLuint vbo; int count; };
static std::unordered_map<long long, ChunkBuf> g_chunks;

static const char* VS3 =
    "#version 150\n"
    "in vec3 wp; in vec4 col; out vec4 vc; uniform mat4 uMVP;\n"
    "void main(){ vc = col; gl_Position = uMVP * vec4(wp, 1.0); }\n";
static const char* FS3 =
    "#version 150\n"
    "in vec4 vc; out vec4 o; void main(){ o = vc; }\n";

static bool initGL3() {
    glload(p_glUniformMatrix4fv, "glUniformMatrix4fv");
    glload(p_glDeleteBuffers, "glDeleteBuffers");
    if (!p_glUniformMatrix4fv) { plog("[prism gl] no glUniformMatrix4fv"); return false; }
    GLuint vs = compile(GL_VERTEX_SHADER, VS3), fs = compile(GL_FRAGMENT_SHADER, FS3);
    g_prog3 = p_glCreateProgram();
    p_glAttachShader(g_prog3, vs); p_glAttachShader(g_prog3, fs);
    p_glLinkProgram(g_prog3);
    GLint ok = 0; p_glGetProgramiv(g_prog3, GL_LINK_STATUS, &ok);
    if (!ok) { plog("[prism gl] 3d program link failed"); return false; }
    p_glDeleteShader(vs); p_glDeleteShader(fs);

    p_glGenVertexArrays(1, &g_vao3);
    g_locWp3  = p_glGetAttribLocation(g_prog3, "wp");
    g_locCol3 = p_glGetAttribLocation(g_prog3, "col");
    p_glBindVertexArray(g_vao3);
    p_glEnableVertexAttribArray(g_locWp3);
    p_glEnableVertexAttribArray(g_locCol3);
    p_glBindVertexArray(0);
    g_uMVP = p_glGetUniformLocation(g_prog3, "uMVP");
    plog("[prism gl] per-chunk 3d box resources ready (prog=%u)", g_prog3);
    return true;
}

static void drawWorld() {
    if (g_chunks.empty()) return;
    if (!wglGetCurrentContext()) return;
    if (!g_gl3Ready) { g_gl3Ready = initGL3(); if (!g_gl3Ready) return; }

    GLint prevProg = 0, prevVAO = 0, prevBuf = 0;
    glGetIntegerv(GL_CURRENT_PROGRAM, &prevProg);
    glGetIntegerv(GL_VERTEX_ARRAY_BINDING, &prevVAO);
    glGetIntegerv(GL_ARRAY_BUFFER_BINDING, &prevBuf);
    GLboolean depthOn = glIsEnabled(GL_DEPTH_TEST), blendOn = glIsEnabled(GL_BLEND);

    glDisable(GL_DEPTH_TEST);
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    glLineWidth(1.5f);

    p_glUseProgram(g_prog3);
    p_glBindVertexArray(g_vao3);
    if (g_uMVP >= 0) p_glUniformMatrix4fv(g_uMVP, 1, GL_FALSE, g_mvp);
    for (auto& kv : g_chunks) {
        ChunkBuf& cb = kv.second;
        if (!cb.vbo || cb.count <= 0) continue;
        p_glBindBuffer(GL_ARRAY_BUFFER, cb.vbo);
        p_glVertexAttribPointer(g_locWp3, 3, GL_FLOAT, GL_FALSE, STRIDE3 * sizeof(float), (void*)0);
        p_glVertexAttribPointer(g_locCol3, 4, GL_FLOAT, GL_FALSE, STRIDE3 * sizeof(float), (void*)(3 * sizeof(float)));
        glDrawArrays(GL_LINES, 0, cb.count);
    }

    p_glUseProgram((GLuint)prevProg);
    p_glBindVertexArray((GLuint)prevVAO);
    p_glBindBuffer(GL_ARRAY_BUFFER, (GLuint)prevBuf);
    if (depthOn) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
    if (!blendOn) glDisable(GL_BLEND);
}

// JNI: GlBridge.setChunkGeom(long key, float[] verts, int vertCount) -- upload/replace
// ONE chunk's box geometry. Runs on the render thread (called from the frame callback),
// so GL is safe here. count<=0 just clears that chunk's buffer.
static void JNICALL GlBridge_setChunkGeom(JNIEnv* env, jclass, jlong key, jfloatArray arr, jint count) {
    if (!g_gl3Ready) { g_gl3Ready = initGL3(); if (!g_gl3Ready) return; }
    ChunkBuf& cb = g_chunks[(long long)key];
    if (!cb.vbo) p_glGenBuffers(1, &cb.vbo);
    cb.count = count;
    if (arr && count > 0) {
        jsize n = env->GetArrayLength(arr);
        static float* tmp = nullptr; static int tmpCap = 0;
        if (n > tmpCap) { tmp = (float*)realloc(tmp, n * sizeof(float)); tmpCap = n; }
        env->GetFloatArrayRegion(arr, 0, n, tmp);
        p_glBindBuffer(GL_ARRAY_BUFFER, cb.vbo);
        p_glBufferData(GL_ARRAY_BUFFER, (ptrdiff_t)n * sizeof(float), tmp, GL_DYNAMIC_DRAW);
    }
}

// JNI: GlBridge.removeChunk(long key) -- delete one chunk's buffer (left range).
static void JNICALL GlBridge_removeChunk(JNIEnv* env, jclass, jlong key) {
    auto it = g_chunks.find((long long)key);
    if (it != g_chunks.end()) {
        if (it->second.vbo && p_glDeleteBuffers) p_glDeleteBuffers(1, &it->second.vbo);
        g_chunks.erase(it);
    }
}

// JNI: GlBridge.clearChunks() -- drop all chunk buffers (hot-reload / world change).
static void JNICALL GlBridge_clearChunks(JNIEnv* env, jclass) {
    if (p_glDeleteBuffers) for (auto& kv : g_chunks) if (kv.second.vbo) p_glDeleteBuffers(1, &kv.second.vbo);
    g_chunks.clear();
}

// JNI: GlBridge.setView(float[16]) -- the per-frame column-major view-projection matrix.
static void JNICALL GlBridge_setView(JNIEnv* env, jclass, jfloatArray mat) {
    if (!mat) return;
    env->GetFloatArrayRegion(mat, 0, 16, g_mvp);
}

// ---- textured panel (Java2D image blitted in-game; the "real GUI") ----
static GLuint g_texProg = 0, g_texVao = 0, g_texVbo = 0, g_tex = 0;
static GLint  g_texSampler = -1;
static bool   g_texInit = false;
static int*   g_panelPx = nullptr; static int g_panelW = 0, g_panelH = 0, g_panelCap = 0;
static float  g_px0, g_py0, g_px1, g_py1;
static bool   g_panelVis = false, g_panelDirty = false;

static const char* TVS =
    "#version 150\n"
    "in vec2 pos; in vec2 uv; out vec2 vuv;\n"
    "void main(){ vuv = uv; gl_Position = vec4(pos, 0.0, 1.0); }\n";
static const char* TFS =
    "#version 150\n"
    "in vec2 vuv; out vec4 o; uniform sampler2D tex;\n"
    "void main(){ o = texture(tex, vuv); }\n";

static bool initTexProgram() {
    glload(p_glActiveTexture, "glActiveTexture");
    glload(p_glUniform1i, "glUniform1i");
    glload(p_glBindSampler, "glBindSampler");   // may be null on a 3.2 context
    if (!p_glActiveTexture || !p_glUniform1i) { plog("[prism gl] no texture entry points"); return false; }

    GLuint vs = compile(GL_VERTEX_SHADER, TVS), fs = compile(GL_FRAGMENT_SHADER, TFS);
    g_texProg = p_glCreateProgram();
    p_glAttachShader(g_texProg, vs); p_glAttachShader(g_texProg, fs);
    p_glLinkProgram(g_texProg);
    GLint ok = 0; p_glGetProgramiv(g_texProg, GL_LINK_STATUS, &ok);
    if (!ok) { plog("[prism gl] tex program link failed"); return false; }
    p_glDeleteShader(vs); p_glDeleteShader(fs);

    p_glGenVertexArrays(1, &g_texVao);
    p_glGenBuffers(1, &g_texVbo);
    p_glBindVertexArray(g_texVao);
    p_glBindBuffer(GL_ARRAY_BUFFER, g_texVbo);
    GLint lp = p_glGetAttribLocation(g_texProg, "pos"), lu = p_glGetAttribLocation(g_texProg, "uv");
    plog("[prism gl] tex attribs pos=%d uv=%d", lp, lu);
    if (lp < 0 || lu < 0) { plog("[prism gl] bad tex attrib loc -> abort"); return false; }
    p_glEnableVertexAttribArray(lp);
    p_glVertexAttribPointer(lp, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), (void*)0);
    p_glEnableVertexAttribArray(lu);
    p_glVertexAttribPointer(lu, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), (void*)(2 * sizeof(float)));
    g_texSampler = p_glGetUniformLocation(g_texProg, "tex");
    p_glBindVertexArray(0);

    glGenTextures(1, &g_tex);
    glBindTexture(GL_TEXTURE_2D, g_tex);
    // NEAREST, not LINEAR: the panel blits ~1:1, and linear interpolation at a
    // sub-pixel offset blurs the thin (1px) anti-aliased text into the background
    // ("just colors"). Nearest keeps glyphs crisp; the AA is already baked in.
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glBindTexture(GL_TEXTURE_2D, 0);
    plog("[prism gl] panel texture ready (prog=%u tex=%u)", g_texProg, g_tex);
    g_texInit = true;
    return true;
}

static void drawPanel() {
    if (!g_panelVis) return;
    if (!g_texInit && !initTexProgram()) return;

    static int* localpx = nullptr; static int localcap = 0;
    bool dirty; int w, h; float x0, y0, x1, y1;
    EnterCriticalSection(&g_cs);
    dirty = g_panelDirty; w = g_panelW; h = g_panelH;
    x0 = g_px0; y0 = g_py0; x1 = g_px1; y1 = g_py1;
    if (dirty && w > 0 && h > 0) {
        int n = w * h;
        if (n > localcap) { localpx = (int*)realloc(localpx, n * sizeof(int)); localcap = n; }
        memcpy(localpx, g_panelPx, n * sizeof(int));
        g_panelDirty = false;
    }
    LeaveCriticalSection(&g_cs);
    if (w <= 0 || h <= 0) return;

    // Size the panel from the ACTUAL GL viewport, not the Java-passed NDC: the Java
    // glfwGetFramebufferSize read is unreliable (returned 1920x991 while the real
    // viewport is 854x480), which downscaled the panel and smeared the text. Drawing
    // texture-pixel-exact (w x h px) at a top-left margin keeps glyphs crisp (1:1).
    {
        GLint vpq[4]; glGetIntegerv(GL_VIEWPORT, vpq);
        int vpW = vpq[2], vpH = vpq[3];
        if (vpW > 0 && vpH > 0) {
            const float M = 8.0f;   // margin px from top-left
            x0 = -1.0f + 2.0f * M / vpW;
            y1 =  1.0f - 2.0f * M / vpH;
            x1 = x0 + 2.0f * w / vpW;
            y0 = y1 - 2.0f * h / vpH;
        }
    }

    GLint prevProg = 0, prevVAO = 0, prevBuf = 0, prevTex = 0, prevActive = GL_TEXTURE0;
    GLint prevSampler = 0, prevBlendS = GL_SRC_ALPHA, prevBlendD = GL_ONE_MINUS_SRC_ALPHA;
    glGetIntegerv(GL_CURRENT_PROGRAM, &prevProg);
    glGetIntegerv(GL_VERTEX_ARRAY_BINDING, &prevVAO);
    glGetIntegerv(GL_ARRAY_BUFFER_BINDING, &prevBuf);
    glGetIntegerv(GL_ACTIVE_TEXTURE, &prevActive);
    glGetIntegerv(GL_BLEND_SRC, &prevBlendS);
    glGetIntegerv(GL_BLEND_DST, &prevBlendD);
    GLboolean depthOn = glIsEnabled(GL_DEPTH_TEST), blendOn = glIsEnabled(GL_BLEND);
    GLboolean cullOn = glIsEnabled(GL_CULL_FACE);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_CULL_FACE);                 // our quad winding must not be culled
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);

    static int pdbg = 0; bool trace = pdbg < 3; if (trace) pdbg++;
    if (trace) plog("[panel] draw vis w=%d h=%d dirty=%d px=%p", w, h, (int)dirty, localpx);

    p_glActiveTexture(GL_TEXTURE0);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prevTex);
    glGetIntegerv(GL_SAMPLER_BINDING, &prevSampler);
    if (p_glBindSampler) p_glBindSampler(0, 0);   // drop MC's sampler obj -> our tex params apply (fixes black)
    glBindTexture(GL_TEXTURE_2D, g_tex);
    if (dirty) {
        if (trace) plog("[panel] pre tex upload");
        // MC leaves pixel-store state set for its own atlas (e.g. UNPACK_ROW_LENGTH),
        // which our upload inherits -> rows get the wrong stride -> the image shears
        // diagonally and text smears into streaks. Reset to tight, width-based packing.
        glPixelStorei(0x0CF5 /*GL_UNPACK_ALIGNMENT*/, 1);
        glPixelStorei(0x0CF2 /*GL_UNPACK_ROW_LENGTH*/, 0);
        glPixelStorei(0x0CF3 /*GL_UNPACK_SKIP_ROWS*/, 0);
        glPixelStorei(0x0CF4 /*GL_UNPACK_SKIP_PIXELS*/, 0);
        // Allocate storage ONCE; thereafter update in place with glTexSubImage2D.
        // Reallocating (glTexImage2D) every cursor move makes the panel flicker.
        static int g_texAllocW = 0, g_texAllocH = 0;
        if (w == g_texAllocW && h == g_texAllocH) {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, localpx);
        } else {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, localpx);
            g_texAllocW = w; g_texAllocH = h;
        }
        if (trace) plog("[panel] post tex upload");
    }

    float quad[] = { x0,y1, 0,0,  x0,y0, 0,1,  x1,y1, 1,0,  x1,y0, 1,1 };
    p_glUseProgram(g_texProg);
    p_glBindVertexArray(g_texVao);
    p_glBindBuffer(GL_ARRAY_BUFFER, g_texVbo);
    p_glBufferData(GL_ARRAY_BUFFER, sizeof(quad), quad, GL_DYNAMIC_DRAW);
    if (g_texSampler >= 0) p_glUniform1i(g_texSampler, 0);
    if (trace) plog("[panel] pre draw");
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (trace) plog("[panel] post draw");

    if (p_glBindSampler) p_glBindSampler(0, (GLuint)prevSampler);   // restore MC's sampler (fixes terrain leak)
    glBindTexture(GL_TEXTURE_2D, (GLuint)prevTex);
    p_glActiveTexture((GLenum)prevActive);
    p_glUseProgram((GLuint)prevProg);
    p_glBindVertexArray((GLuint)prevVAO);
    p_glBindBuffer(GL_ARRAY_BUFFER, (GLuint)prevBuf);
    glBlendFunc((GLenum)prevBlendS, (GLenum)prevBlendD);
    if (depthOn) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
    if (cullOn) glEnable(GL_CULL_FACE);
    if (!blendOn) glDisable(GL_BLEND);
}

// ---- SwapBuffers hook ----
typedef BOOL (WINAPI *SwapBuffers_t)(HDC);
static SwapBuffers_t g_origSwap = nullptr;

// per-frame callback into Java (render thread is a Java thread, so GetEnv works):
// GlBridge.renderFrame() projects with the live interpolated camera then pushes.
static JavaVM*   g_vm = nullptr;
static jclass    g_bridge = nullptr;     // global ref
static jmethodID g_frame = nullptr;      // GlBridge.renderFrame ()V

static BOOL WINAPI hookSwap(HDC hdc) {
    if (g_vm && g_frame && g_bridge) {
        JNIEnv* e = nullptr;
        if (g_vm->GetEnv((void**)&e, JNI_VERSION_1_6) == JNI_OK && e) {
            e->CallStaticVoidMethod(g_bridge, g_frame);
            if (e->ExceptionCheck()) e->ExceptionClear();
        }
    }
    drawWorld();     // cap-free 3D boxes (static VBO, GPU matrix)
    drawOverlay();   // 2D radar (CPU-projected NDC, cheap)
    drawPanel();
    return g_origSwap(hdc);
}

// ---- JNI: GlBridge.push(float[] verts, int count) ----
static void JNICALL GlBridge_push(JNIEnv* env, jclass, jfloatArray arr, jint count) {
    if (!arr) { EnterCriticalSection(&g_cs); g_count = 0; LeaveCriticalSection(&g_cs); return; }
    jsize n = env->GetArrayLength(arr);
    EnterCriticalSection(&g_cs);
    if (n > g_cap) { g_verts = (float*)realloc(g_verts, n * sizeof(float)); g_cap = n; }
    env->GetFloatArrayRegion(arr, 0, n, g_verts);
    g_count = count;
    LeaveCriticalSection(&g_cs);
}

// JNI: GlBridge.uploadPanel(int[] argb, w, h, x0,y0,x1,y1, visible) -> store the
// Java2D-rendered GUI image + its NDC rect for drawPanel() to blit each frame.
static void JNICALL GlBridge_uploadPanel(JNIEnv* env, jclass, jintArray px, jint w, jint h,
                                         jfloat x0, jfloat y0, jfloat x1, jfloat y1, jboolean vis) {
    EnterCriticalSection(&g_cs);
    g_panelVis = (vis != 0);
    g_px0 = x0; g_py0 = y0; g_px1 = x1; g_py1 = y1;
    if (vis && px) {
        jsize n = env->GetArrayLength(px);
        if (n > g_panelCap) { g_panelPx = (int*)realloc(g_panelPx, n * sizeof(int)); g_panelCap = n; }
        env->GetIntArrayRegion(px, 0, n, (jint*)g_panelPx);
        g_panelW = w; g_panelH = h; g_panelDirty = true;
    }
    LeaveCriticalSection(&g_cs);
}

// install the SwapBuffers hook (idempotent process-wide via a named mutex) and
// register the GlBridge native method. Called from prism.cpp after attach.
bool gl_overlay_install(JNIEnv* env, jclass bridgeCls) {
    // Only ONE injected DLL owns the native machinery (hook + push buffer + frame
    // callback). Later injects skip ALL of it -- they only hot-reload Java code,
    // which talks to this first DLL's still-registered push()/renderFrame(). If a
    // later inject re-registered push, it would bind to ITS buffer while the first
    // DLL's hook keeps drawing the first buffer -> nothing shows. So bail early.
    HANDLE mtx = CreateMutexA(nullptr, FALSE, "Global\\prism_gl_hook");
    if (mtx && GetLastError() == ERROR_ALREADY_EXISTS) {
        plog("[prism gl] native already owned by a prior inject -- Java-only hot reload");
        return true;
    }

    if (!g_csInit) { InitializeCriticalSection(&g_cs); g_csInit = true; }

    // register Java -> native push + uploadPanel
    if (bridgeCls) {
        JNINativeMethod m[6] = {
            { (char*)"push", (char*)"([FI)V", (void*)GlBridge_push },
            { (char*)"uploadPanel", (char*)"([IIIFFFFZ)V", (void*)GlBridge_uploadPanel },
            { (char*)"setChunkGeom", (char*)"(J[FI)V", (void*)GlBridge_setChunkGeom },
            { (char*)"removeChunk", (char*)"(J)V", (void*)GlBridge_removeChunk },
            { (char*)"clearChunks", (char*)"()V", (void*)GlBridge_clearChunks },
            { (char*)"setView", (char*)"([F)V", (void*)GlBridge_setView },
        };
        if (env->RegisterNatives(bridgeCls, m, 6) != 0) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            plog("[prism gl] RegisterNatives(GlBridge) failed");
        } else plog("[prism gl] GlBridge natives registered");

        // cache the per-frame callback hook into Java
        env->GetJavaVM(&g_vm);
        g_bridge = (jclass)env->NewGlobalRef(bridgeCls);
        g_frame = env->GetStaticMethodID(bridgeCls, "renderFrame", "()V");
        if (!g_frame) { if (env->ExceptionCheck()) env->ExceptionClear();
            plog("[prism gl] renderFrame() not found"); }
        else plog("[prism gl] per-frame callback armed");
    }

    if (MH_Initialize() != MH_OK) { plog("[prism gl] MH_Initialize failed"); return false; }
    HMODULE gdi = GetModuleHandleA("gdi32.dll");
    void* target = gdi ? (void*)GetProcAddress(gdi, "SwapBuffers") : nullptr;
    if (!target) { plog("[prism gl] gdi32!SwapBuffers not found"); return false; }
    if (MH_CreateHook(target, (void*)hookSwap, (void**)&g_origSwap) != MH_OK) {
        plog("[prism gl] MH_CreateHook failed"); return false;
    }
    if (MH_EnableHook(target) != MH_OK) { plog("[prism gl] MH_EnableHook failed"); return false; }
    plog("[prism gl] SwapBuffers hook installed");
    return true;
}
