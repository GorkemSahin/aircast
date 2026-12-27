// Keeps the TXT records that UxPlay writes, and passes each service to Java, which announces it.
#include "dns_sd.h"
#include <arpa/inet.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

void announce(const char *name, const char *type, int port, const void *txt, int len);

void TXTRecordCreate(TXTRecordRef *r, uint16_t len, void *buffer) { (void) len; (void) buffer; r->data = NULL; r->len = 0; }
void TXTRecordDeallocate(TXTRecordRef *r) { free(r->data); r->data = NULL; r->len = 0; }
uint16_t TXTRecordGetLength(const TXTRecordRef *r) { return r->len; }
const void *TXTRecordGetBytesPtr(const TXTRecordRef *r) { return r->data; }

/** A key that is set twice keeps only the last value, as in Apple's version. */
static void drop(TXTRecordRef *r, const char *key) {
    size_t k = strlen(key);
    for (int i = 0; i < r->len; i += r->data[i] + 1) {
        int n = r->data[i] + 1;
        if ((size_t) n > k + 1 && r->data[i + 1 + k] == '=' && !strncasecmp((char *) r->data + i + 1, key, k)) {
            memmove(r->data + i, r->data + i + n, r->len - i - n);
            r->len -= n;
            return;
        }
    }
}

DNSServiceErrorType TXTRecordSetValue(TXTRecordRef *r, const char *key, uint8_t size, const void *value) {
    size_t k = strlen(key), n = k + 1 + size;
    if (n > 255) return -65540;
    drop(r, key);
    uint8_t *d = realloc(r->data, r->len + n + 1);
    if (!d) return -65539;
    r->data = d;
    d += r->len;
    *d++ = (uint8_t) n;
    memcpy(d, key, k);
    d[k] = '=';
    memcpy(d + k + 1, value, size);
    r->len += n + 1;
    return 0;
}

DNSServiceErrorType DNSServiceRegister(DNSServiceRef *ref, DNSServiceFlags flags, uint32_t interface, const char *name, const char *type,
                                       const char *domain, const char *host, uint16_t port, uint16_t txtLen, const void *txt,
                                       DNSServiceRegisterReply reply, void *context) {
    (void) flags; (void) interface; (void) domain; (void) host; (void) reply; (void) context;
    *ref = NULL;
    announce(name, type, ntohs(port), txt, txtLen);
    return 0;
}

/** Java stops all announcements itself. */
void DNSServiceRefDeallocate(DNSServiceRef ref) { (void) ref; }
