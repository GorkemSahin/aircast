// Connects UxPlay's protocol library to Receiver.java. Nothing is decoded or timed here.
#include <android/log.h>
#include <jni.h>
#include <pthread.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include "dnssd.h"
#include "logger.h"
#include "raop.h"

#define TAG "AirCastNet"

static JavaVM *vm;
static pthread_key_t attached;
static jobject target;
static jmethodID onVideo, onSize, onAudio, onAudioFormat, onVolume, onMirror, onLost, onAlive, onAnnounce, onClient;
static raop_t *raop;
static dnssd_t *dnssd;

static void detach(void *unused) { (void) unused; (*vm)->DetachCurrentThread(vm); }

/** UxPlay makes its own threads. Each is attached on first use and detached when it ends. */
static JNIEnv *env(void) {
    JNIEnv *e = NULL;
    if ((*vm)->GetEnv(vm, (void **) &e, JNI_VERSION_1_6) == JNI_OK) return e;
    JavaVMAttachArgs a = {JNI_VERSION_1_6, "airplay", NULL};
    if ((*vm)->AttachCurrentThread(vm, &e, &a) != JNI_OK) return NULL;
    pthread_setspecific(attached, e);
    return e;
}

static void check(JNIEnv *e) { if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionDescribe(e); (*e)->ExceptionClear(e); } }

static jlong now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);   // the same clock as System.nanoTime()
    return t.tv_sec * 1000000LL + t.tv_nsec / 1000;
}

static jbyteArray bytes(JNIEnv *e, const void *p, int n) {
    jbyteArray a = (*e)->NewByteArray(e, n);
    if (a) (*e)->SetByteArrayRegion(e, a, 0, n, p); else check(e);
    return a;
}

static void video(void *cls, raop_ntp_t *ntp, video_decode_struct *d) {
    (void) cls; (void) ntp;
    jlong at = now();
    if (d->data_len < 5 || d->data[0]) return;   // UxPlay marks data it could not decrypt with a 1 here
    JNIEnv *e = env();
    if (!e) return;
    jbyteArray a = bytes(e, d->data, d->data_len);
    if (!a) return;
    (*e)->CallVoidMethod(e, target, onVideo, a, (jlong) (d->ntp_time_remote / 1000), at, (jboolean) d->is_h265);
    check(e);
    (*e)->DeleteLocalRef(e, a);
}

static void audio(void *cls, raop_ntp_t *ntp, audio_decode_struct *d) {
    (void) cls; (void) ntp;
    jlong at = now();
    JNIEnv *e = env();
    if (!e || d->data_len <= 0) return;
    jbyteArray a = bytes(e, d->data, d->data_len);
    if (!a) return;
    (*e)->CallVoidMethod(e, target, onAudio, a, (jlong) (d->ntp_time_remote / 1000), at, (jint) d->ct);
    check(e);
    (*e)->DeleteLocalRef(e, a);
}

static void size(void *cls, float *sw, float *sh, float *w, float *h) {
    (void) cls;
    JNIEnv *e = env();
    if (e) { (*e)->CallVoidMethod(e, target, onSize, (jint) *sw, (jint) *sh, (jint) *w, (jint) *h); check(e); }
}

static void audioFormat(void *cls, unsigned char *ct, unsigned short *spf, bool *screen, bool *media, uint64_t *format) {
    (void) cls; (void) screen; (void) media;
    JNIEnv *e = env();
    if (e) { (*e)->CallVoidMethod(e, target, onAudioFormat, (jint) *ct, (jint) *spf, (jlong) *format); check(e); }
}

static void volume(void *cls, float db) {
    (void) cls;
    JNIEnv *e = env();
    if (e) { (*e)->CallVoidMethod(e, target, onVolume, (jfloat) db); check(e); }
}

static void mirror(void *cls, bool on) {
    (void) cls;
    JNIEnv *e = env();
    if (e) { (*e)->CallVoidMethod(e, target, onMirror, (jboolean) on); check(e); }
}

static void simple(jmethodID m) {
    JNIEnv *e = env();
    if (e) { (*e)->CallVoidMethod(e, target, m); check(e); }
}

static void client(void *cls, char *id, char *model, char *name, bool *admit) {
    (void) cls; (void) id; (void) name;
    *admit = true;
    JNIEnv *e = env();
    if (!e) return;
    jstring s = (*e)->NewStringUTF(e, model ? model : "");
    (*e)->CallVoidMethod(e, target, onClient, s);
    check(e);
    (*e)->DeleteLocalRef(e, s);
}

static void feedback(void *cls) { (void) cls; simple(onAlive); }
static void lost(void *cls, int reason) { (void) cls; (void) reason; simple(onLost); }
static void reset(void *cls, reset_type_t type) { (void) cls; __android_log_print(ANDROID_LOG_INFO, TAG, "reset %d", type); }
static void nothing(void *cls) { (void) cls; }
/** Full volume at the start, because the TV has its own volume control. */
static double startVolume(void *cls) { (void) cls; return 0; }
static int codec(void *cls, video_codec_t c) { (void) cls; __android_log_print(ANDROID_LOG_INFO, TAG, "codec %s", c == VIDEO_CODEC_H265 ? "hevc" : "avc"); return 0; }

static void onLog(void *cls, int level, const char *msg) {
    (void) cls;
    __android_log_write(level <= LOGGER_ERR ? ANDROID_LOG_ERROR : level <= LOGGER_WARNING ? ANDROID_LOG_WARN : level <= LOGGER_INFO ? ANDROID_LOG_INFO : ANDROID_LOG_DEBUG, TAG, msg);
}

void announce(const char *name, const char *type, int port, const void *txt, int len) {
    JNIEnv *e = env();
    if (!e) return;
    jbyteArray n = bytes(e, name, (int) strlen(name)), t = bytes(e, txt, len);
    jstring k = (*e)->NewStringUTF(e, type);
    (*e)->CallVoidMethod(e, target, onAnnounce, n, k, (jint) port, t);
    check(e);
    (*e)->DeleteLocalRef(e, n); (*e)->DeleteLocalRef(e, t); (*e)->DeleteLocalRef(e, k);
}

/** Only one thread in Java calls start and stop. */
JNIEXPORT jint JNICALL Java_local_aircast_Receiver_start(JNIEnv *e, jobject self, jbyteArray name, jbyteArray hw, jstring keyFile, jint w, jint h, jint fps, jboolean debug) {
    target = (*e)->NewGlobalRef(e, self);
    char n[64] = {0}, mac[6], id[18];
    int len = (*e)->GetArrayLength(e, name);
    if (len > 63) len = 63;
    (*e)->GetByteArrayRegion(e, name, 0, len, (jbyte *) n);
    (*e)->GetByteArrayRegion(e, hw, 0, 6, (jbyte *) mac);
    snprintf(id, sizeof id, "%02x:%02x:%02x:%02x:%02x:%02x", mac[0] & 255, mac[1] & 255, mac[2] & 255, mac[3] & 255, mac[4] & 255, mac[5] & 255);
    int error = 0;
    dnssd = dnssd_init(n, len, mac, 6, &error, 0);
    if (!dnssd) return -1;
    dnssd_set_airplay_features(dnssd, 0, 0);    // no video links, only mirroring
    dnssd_set_airplay_features(dnssd, 4, 0);
    dnssd_set_airplay_features(dnssd, 42, 0);   // no HEVC
    dnssd_set_airplay_features(dnssd, 27, 1);   // the older pairing, the only one UxPlay has

    raop_callbacks_t c;
    memset(&c, 0, sizeof c);
    c.video_process = video;
    c.audio_process = audio;
    c.video_report_size = size;
    c.audio_get_format = audioFormat;
    c.audio_set_volume = volume;
    c.audio_set_client_volume = startVolume;
    c.mirror_video_running = mirror;
    c.report_client_request = client;
    c.conn_feedback = feedback;
    c.conn_reset = lost;
    c.video_reset = reset;
    c.video_set_codec = codec;
    c.video_pause = c.video_resume = nothing;
    raop = raop_init(&c);
    if (!raop) return -2;
    raop_set_log_callback(raop, onLog, NULL);
    raop_set_log_level(raop, debug ? LOGGER_DEBUG : LOGGER_INFO);
    const char *k = (*e)->GetStringUTFChars(e, keyFile, NULL);
    int bad = raop_init2(raop, 1, id, k);
    (*e)->ReleaseStringUTFChars(e, keyFile, k);
    if (bad) { free(raop); raop = NULL; return -3; }
    raop_set_plist(raop, "width", w);
    raop_set_plist(raop, "height", h);
    raop_set_plist(raop, "refreshRate", 60);
    raop_set_plist(raop, "maxFPS", fps);
    raop_set_plist(raop, "clientFPSdata", debug ? 1 : 0);
    unsigned short tcp[2] = {0, 0}, udp[3] = {0, 0, 0}, port = 0;
    raop_set_tcp_ports(raop, tcp);
    raop_set_udp_ports(raop, udp);
    if (raop_start_httpd(raop, &port) < 0) return -4;
    raop_set_port(raop, port);
    raop_set_dnssd(raop, dnssd);
    dnssd_register_raop(dnssd, port);
    dnssd_register_airplay(dnssd, port);
    return port;
}

JNIEXPORT void JNICALL Java_local_aircast_Receiver_stop(JNIEnv *e, jobject self) {
    (void) self;
    if (raop) raop_destroy(raop);
    raop = NULL;
    if (dnssd) dnssd_destroy(dnssd);
    dnssd = NULL;
    if (target) (*e)->DeleteGlobalRef(e, target);
    target = NULL;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *v, void *unused) {
    (void) unused;
    vm = v;
    signal(SIGPIPE, SIG_IGN);
    pthread_key_create(&attached, detach);
    JNIEnv *e;
    if ((*v)->GetEnv(v, (void **) &e, JNI_VERSION_1_6) != JNI_OK) return -1;
    jclass c = (*e)->FindClass(e, "local/aircast/Receiver");
    onVideo = (*e)->GetMethodID(e, c, "onVideo", "([BJJZ)V");
    onSize = (*e)->GetMethodID(e, c, "onSize", "(IIII)V");
    onAudio = (*e)->GetMethodID(e, c, "onAudio", "([BJJI)V");
    onAudioFormat = (*e)->GetMethodID(e, c, "onAudioFormat", "(IIJ)V");
    onVolume = (*e)->GetMethodID(e, c, "onVolume", "(F)V");
    onMirror = (*e)->GetMethodID(e, c, "onMirror", "(Z)V");
    onLost = (*e)->GetMethodID(e, c, "onLost", "()V");
    onAlive = (*e)->GetMethodID(e, c, "onAlive", "()V");
    onAnnounce = (*e)->GetMethodID(e, c, "onAnnounce", "([BLjava/lang/String;I[B)V");
    onClient = (*e)->GetMethodID(e, c, "onClient", "(Ljava/lang/String;)V");
    return JNI_VERSION_1_6;
}
