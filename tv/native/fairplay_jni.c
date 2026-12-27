#include <jni.h>
#include <string.h>
#include "fairplay.h"
#include "logger.h"

/** Java calls this from one thread at a time. */
JNIEXPORT jbyteArray JNICALL Java_local_aircast_FairPlay_answer(JNIEnv *e, jclass c, jbyteArray in) {
    (void) c;
    static fairplay_t *fp;
    if (!fp) fp = fairplay_init(logger_init());
    unsigned char req[164], res[142];
    int n = (*e)->GetArrayLength(e, in), out = n == 16 ? 142 : 32;
    if (!fp || (n != 16 && n != 164)) return NULL;
    (*e)->GetByteArrayRegion(e, in, 0, n, (jbyte *) req);
    if (req[4] != 3) return NULL;
    if (n == 16 ? fairplay_setup(fp, req, res) : fairplay_handshake(fp, req, res)) return NULL;
    jbyteArray a = (*e)->NewByteArray(e, out);
    if (a) (*e)->SetByteArrayRegion(e, a, 0, out, (jbyte *) res);
    return a;
}
