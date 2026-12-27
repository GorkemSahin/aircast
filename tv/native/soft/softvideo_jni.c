// Decodes HEVC on the processor with FFmpeg and draws the pictures turned, for SoftVideo.java.
// The TV's own decoder gives 10-bit pictures only to a video layer that cannot turn them.
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#ifdef __ARM_NEON
#include <arm_neon.h>
#endif
#include "libavcodec/avcodec.h"

#define F(type, name) JNIEXPORT type JNICALL Java_local_aircast_SoftVideo_##name
#define DEC ((AVCodecContext *)(intptr_t) d)
#define PIC ((Pic *)(intptr_t) f)

F(jlong, open)(JNIEnv *env, jclass c, jbyteArray csd, jint threads) {
    (void) c;
    const AVCodec *k = avcodec_find_decoder(AV_CODEC_ID_HEVC);
    AVCodecContext *x = k ? avcodec_alloc_context3(k) : NULL;
    if (!x) return 0;
    jsize n = (*env)->GetArrayLength(env, csd);
    x->extradata = av_mallocz(n + AV_INPUT_BUFFER_PADDING_SIZE);
    if (!x->extradata) { avcodec_free_context(&x); return 0; }
    (*env)->GetByteArrayRegion(env, csd, 0, n, (jbyte *) x->extradata);
    x->extradata_size = n;
    x->thread_count = threads;
    x->pkt_timebase = (AVRational) {1, 1000000};
    if (avcodec_open2(x, k, NULL) < 0) avcodec_free_context(&x);
    return (jlong)(intptr_t) x;
}

// level 0: everything, 1: no smoothing filter in pictures no other picture needs, 2: in no picture, 3: also without those pictures.
// 0: taken, 1: receive() first, -1: broken data. size < 0: no more data comes.
F(jint, send)(JNIEnv *env, jclass c, jlong d, jobject data, jint size, jlong pts, jint level) {
    (void) c;
    DEC->skip_loop_filter = level > 1 ? AVDISCARD_ALL : level > 0 ? AVDISCARD_NONREF : AVDISCARD_DEFAULT;
    DEC->skip_frame = level > 2 ? AVDISCARD_NONREF : AVDISCARD_DEFAULT;
    int r;
    if (size < 0) r = avcodec_send_packet(DEC, NULL);
    else {
        AVPacket *p = av_packet_alloc();
        if (!p || av_new_packet(p, size) < 0) { av_packet_free(&p); return -1; }
        memcpy(p->data, (*env)->GetDirectBufferAddress(env, data), size);
        p->pts = pts;
        r = avcodec_send_packet(DEC, p);
        av_packet_free(&p);
    }
    return r == AVERROR(EAGAIN) ? 1 : r < 0 ? -1 : 0;
}

// 10 bits to 8, with a small pattern added so that skies do not get steps
static void narrow(uint8_t *to, const uint8_t *from, int stride, int w, int h) {
    static const uint16_t pat[2][8] = {{0, 2, 0, 2, 0, 2, 0, 2}, {3, 1, 3, 1, 3, 1, 3, 1}};
    for (int y = 0; y < h; y++, to += w, from += stride) {
        const uint16_t *s = (const uint16_t *) from, *a = pat[y & 1];
        int x = 0;
#ifdef __ARM_NEON
        uint16x8_t add = vld1q_u16(a);
        for (; x + 16 <= w; x += 16)
            vst1q_u8(to + x, vcombine_u8(vqshrn_n_u16(vaddq_u16(vld1q_u16(s + x), add), 2), vqshrn_n_u16(vaddq_u16(vld1q_u16(s + x + 8), add), 2)));
#endif
        for (; x < w; x++) { int v = (s[x] + a[x & 7]) >> 2; to[x] = v > 255 ? 255 : v; }
    }
}

static void pair(uint8_t *to, const uint8_t *a, const uint8_t *b, int sa, int sb, int w, int h) {
    for (int y = 0; y < h; y++, to += 2 * w, a += sa, b += sb) {
        const uint16_t *p = (const uint16_t *) a, *q = (const uint16_t *) b;
        int x = 0;
#ifdef __ARM_NEON
        for (; x + 8 <= w; x += 8) {
            uint8x8x2_t v = {{vqrshrn_n_u16(vld1q_u16(p + x), 2), vqrshrn_n_u16(vld1q_u16(q + x), 2)}};
            vst2_u8(to + 2 * x, v);
        }
#endif
        for (; x < w; x++) { int m = (p[x] + 2) >> 2, n = (q[x] + 2) >> 2; to[2 * x] = m > 255 ? 255 : m; to[2 * x + 1] = n > 255 ? 255 : n; }
    }
}

// A finished picture in 8 bits: half the memory, so that many can wait. First all of Y, then U and V in turn.
typedef struct Pic { struct Pic *next; int64_t pts; int w, h, trc, wide; size_t room; uint8_t data[]; } Pic;
static Pic *spare;   // used again, because new memory costs the system time
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

static Pic *room(size_t n) {
    pthread_mutex_lock(&lock);
    Pic *p = spare;
    if (p) spare = p->next;
    pthread_mutex_unlock(&lock);
    if (p && p->room < n) { free(p); p = NULL; }
    if (!p && (p = malloc(sizeof *p + n))) p->room = n;
    return p;
}

// A picture, 0: send() more, -1: that was the last one, -2: cannot be used
F(jlong, receive)(JNIEnv *env, jclass c, jlong d) {
    (void) env; (void) c;
    AVFrame *f = av_frame_alloc();
    int r = f ? avcodec_receive_frame(DEC, f) : AVERROR(ENOMEM);
    jlong out = r == AVERROR_EOF ? -1 : 0;
    if (r >= 0) {
        int cw = (f->width + 1) / 2, ch = (f->height + 1) / 2;
        size_t y = (size_t) f->width * f->height;
        Pic *p = f->format == AV_PIX_FMT_YUV420P10 ? room(y + (size_t) 2 * cw * ch) : NULL;
        if (p) {
            p->pts = f->pts; p->w = f->width; p->h = f->height; p->trc = f->color_trc;
            p->wide = f->colorspace == AVCOL_SPC_BT2020_NCL || f->colorspace == AVCOL_SPC_BT2020_CL;
            narrow(p->data, f->data[0], f->linesize[0], f->width, f->height);
            pair(p->data + y, f->data[1], f->data[2], f->linesize[1], f->linesize[2], cw, ch);
        }
        out = p ? (jlong)(intptr_t) p : -2;
    }
    av_frame_free(&f);
    return out;
}
F(jlong, pts)(JNIEnv *env, jclass c, jlong f) { (void) env; (void) c; return PIC->pts; }
F(void, free)(JNIEnv *env, jclass c, jlong f) {
    (void) env; (void) c;
    pthread_mutex_lock(&lock);
    PIC->next = spare;
    spare = PIC;
    pthread_mutex_unlock(&lock);
}
// After the last picture was freed
F(void, tidy)(JNIEnv *env, jclass c) {
    (void) env; (void) c;
    pthread_mutex_lock(&lock);
    while (spare) { Pic *p = spare; spare = p->next; free(p); }
    pthread_mutex_unlock(&lock);
}
F(void, flush)(JNIEnv *env, jclass c, jlong d) { (void) env; (void) c; avcodec_flush_buffers(DEC); }
F(void, close)(JNIEnv *env, jclass c, jlong d) { (void) env; (void) c; AVCodecContext *x = DEC; avcodec_free_context(&x); }

typedef struct {
    ANativeWindow *win;
    EGLDisplay dpy;
    EGLContext ctx;
    EGLSurface srf;
    GLuint tex[2], prog;
    int turn, w, h, trc;
    PFNEGLPRESENTATIONTIMEANDROIDPROC showAt;
} Gl;

static const char *VERT = "attribute vec2 p; attribute vec2 t; varying vec2 v; void main() { v = t; gl_Position = vec4(p, 0., 1.); }";
// Few steps, because this TV's graphics chip needed 43 ms for the exact version. The curves are fitted: "curve" takes an HDR
// signal to the square root of the light, with the brightest parts bent so that they still fit on a normal screen.
static const char *FRAG =
    "precision mediump float; varying vec2 v; uniform sampler2D y, u;\n"
    "void main() {\n"
    "  float l = texture2D(y, v).r * 1.1644 - .0730; vec2 q = texture2D(u, v).ra * 1.1384 - .5715;\n"
    "#ifdef WIDE\n"
    "  vec3 c = vec3(l + 1.4746 * q.y, l - .1646 * q.x - .5714 * q.y, l + 1.8814 * q.x);\n"
    "#else\n"
    "  vec3 c = vec3(l + 1.5748 * q.y, l - .1873 * q.x - .4681 * q.y, l + 1.8556 * q.x);\n"
    "#endif\n"
    "#ifdef CURVE\n"
    "  c = clamp(c, 0., 1.); c = max(c * (CURVE), 0.); c *= c;\n"
    "  c = clamp(mat3(1.6605, -.1246, -.0182, -.5876, 1.1329, -.1006, -.0728, -.0083, 1.1187) * c, 0., 1.);\n"
    "  c = sqrt(c); c *= 1.2256 + c * (c * .186 - .408);\n"
    "#endif\n"
    "  gl_FragColor = vec4(c, 1.);\n"
    "}\n";
static const char *HLG = "#define CURVE 1.0048 + c * (c * (5.9188 - 4.0506 * c) - 1.9057)\n";
static const char *PQ = "#define CURVE c * (8.2621 + c * (2.1966 * c - 8.6488)) - .8886\n";

static GLuint shader(GLenum type, const char *a, const char *b, const char *c) {
    GLuint s = glCreateShader(type);
    const char *text[] = {a, b, c};
    glShaderSource(s, 3, text, NULL);
    glCompileShader(s);
    return s;
}

static void shut(Gl *g) {
    if (g->dpy != EGL_NO_DISPLAY) {
        eglMakeCurrent(g->dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (g->srf != EGL_NO_SURFACE) eglDestroySurface(g->dpy, g->srf);
        if (g->ctx != EGL_NO_CONTEXT) eglDestroyContext(g->dpy, g->ctx);
    }
    if (g->win) ANativeWindow_release(g->win);
    free(g);
}

// The thread that calls this must also be the one that draws and closes.
F(jlong, glOpen)(JNIEnv *env, jclass c, jobject surface, jint turn) {
    (void) c;
    Gl *g = calloc(1, sizeof *g);
    if (!g) return 0;
    g->turn = turn;
    g->trc = -1;
    g->win = ANativeWindow_fromSurface(env, surface);
    g->dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    eglInitialize(g->dpy, NULL, NULL);
    EGLint want[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_NONE};
    EGLint two[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE}, n = 0;
    EGLConfig cfg;
    if (!g->win || !eglChooseConfig(g->dpy, want, &cfg, 1, &n) || n < 1) { shut(g); return 0; }
    g->srf = eglCreateWindowSurface(g->dpy, cfg, g->win, NULL);
    g->ctx = eglCreateContext(g->dpy, cfg, EGL_NO_CONTEXT, two);
    if (g->srf == EGL_NO_SURFACE || !eglMakeCurrent(g->dpy, g->srf, g->srf, g->ctx)) { shut(g); return 0; }
    g->showAt = (PFNEGLPRESENTATIONTIMEANDROIDPROC) eglGetProcAddress("eglPresentationTimeANDROID");
    glGenTextures(2, g->tex);
    for (int i = 0; i < 2; i++) {
        glActiveTexture(GL_TEXTURE0 + i);
        glBindTexture(GL_TEXTURE_2D, g->tex[i]);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    return (jlong)(intptr_t) g;
}

static int prepare(Gl *g, const Pic *f) {
    int cw = (f->w + 1) / 2, ch = (f->h + 1) / 2;
    g->w = f->w; g->h = f->h; g->trc = f->trc;
    glActiveTexture(GL_TEXTURE0);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, f->w, f->h, 0, GL_LUMINANCE, GL_UNSIGNED_BYTE, NULL);
    glActiveTexture(GL_TEXTURE1);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE_ALPHA, cw, ch, 0, GL_LUMINANCE_ALPHA, GL_UNSIGNED_BYTE, NULL);
    if (g->prog) glDeleteProgram(g->prog);
    g->prog = glCreateProgram();
    glAttachShader(g->prog, shader(GL_VERTEX_SHADER, VERT, "", ""));
    glAttachShader(g->prog, shader(GL_FRAGMENT_SHADER, f->wide ? "#define WIDE\n" : "",
        f->trc == AVCOL_TRC_ARIB_STD_B67 ? HLG : f->trc == AVCOL_TRC_SMPTE2084 ? PQ : "", FRAG));
    glBindAttribLocation(g->prog, 0, "p");
    glBindAttribLocation(g->prog, 1, "t");
    glLinkProgram(g->prog);
    GLint ok = 0;
    glGetProgramiv(g->prog, GL_LINK_STATUS, &ok);
    if (!ok) return 0;
    glUseProgram(g->prog);
    glUniform1i(glGetUniformLocation(g->prog, "y"), 0);
    glUniform1i(glGetUniformLocation(g->prog, "u"), 1);
    // the screen's own layer enlarges it, which costs the graphics chip less than drawing it large
    int side = g->turn / 90 & 1;
    ANativeWindow_setBuffersGeometry(g->win, side ? g->h : g->w, side ? g->w : g->h, 0);
    return 1;
}

// when: the moment the picture belongs on the screen, in System.nanoTime(); 0: at once
F(jboolean, draw)(JNIEnv *env, jclass c, jlong gl, jlong f, jlong when) {
    (void) env; (void) c;
    Gl *g = (Gl *)(intptr_t) gl;
    const Pic *p = PIC;
    if ((p->w != g->w || p->h != g->h || p->trc != g->trc) && !prepare(g, p)) return JNI_FALSE;
    glFinish();   // the picture before must be done: changing a texture in use costs this driver 20 ms
    glActiveTexture(GL_TEXTURE0);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, p->w, p->h, GL_LUMINANCE, GL_UNSIGNED_BYTE, p->data);
    glActiveTexture(GL_TEXTURE1);
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, (p->w + 1) / 2, (p->h + 1) / 2, GL_LUMINANCE_ALPHA, GL_UNSIGNED_BYTE, p->data + (size_t) p->w * p->h);
    // corners: top left, top right, bottom left, bottom right of the screen, in the stored picture
    static const GLfloat pos[] = {-1, 1, 1, 1, -1, -1, 1, -1};
    static const GLfloat at[4][8] = {{0, 0, 1, 0, 0, 1, 1, 1}, {0, 1, 0, 0, 1, 1, 1, 0}, {1, 1, 0, 1, 1, 0, 0, 0}, {1, 0, 1, 1, 0, 0, 0, 1}};
    EGLint sw = 0, sh = 0;
    eglQuerySurface(g->dpy, g->srf, EGL_WIDTH, &sw);
    eglQuerySurface(g->dpy, g->srf, EGL_HEIGHT, &sh);
    glViewport(0, 0, sw, sh);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, pos);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 0, at[g->turn / 90 & 3]);
    glEnableVertexAttribArray(0);
    glEnableVertexAttribArray(1);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (when && g->showAt) g->showAt(g->dpy, g->srf, when);
    return eglSwapBuffers(g->dpy, g->srf) ? JNI_TRUE : JNI_FALSE;
}
// Makes the surface black: it would show the last picture of the video before until the next one draws.
F(void, wipe)(JNIEnv *env, jclass c, jobject surface) {
    Gl *g = (Gl *)(intptr_t) Java_local_aircast_SoftVideo_glOpen(env, c, surface, 0);
    if (!g) return;
    glClearColor(0, 0, 0, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    eglSwapBuffers(g->dpy, g->srf);
    shut(g);
}
F(void, glClose)(JNIEnv *env, jclass c, jlong gl) { (void) env; (void) c; shut((Gl *)(intptr_t) gl); }
