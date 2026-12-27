// The small part of Apple's DNS-SD interface that UxPlay's dnssd.c needs. discovery.c implements it with Android's NsdManager.
#pragma once
#include <stdint.h>

typedef struct { uint8_t *data; uint16_t len; } TXTRecordRef;
typedef struct service *DNSServiceRef;
typedef uint32_t DNSServiceFlags;
typedef int32_t DNSServiceErrorType;
typedef void (*DNSServiceRegisterReply)(DNSServiceRef, DNSServiceFlags, DNSServiceErrorType, const char *, const char *, const char *, void *);

DNSServiceErrorType DNSServiceRegister(DNSServiceRef *ref, DNSServiceFlags flags, uint32_t interface, const char *name, const char *type,
                                       const char *domain, const char *host, uint16_t port, uint16_t txtLen, const void *txt,
                                       DNSServiceRegisterReply reply, void *context);
void DNSServiceRefDeallocate(DNSServiceRef ref);
void TXTRecordCreate(TXTRecordRef *r, uint16_t len, void *buffer);
void TXTRecordDeallocate(TXTRecordRef *r);
DNSServiceErrorType TXTRecordSetValue(TXTRecordRef *r, const char *key, uint8_t size, const void *value);
uint16_t TXTRecordGetLength(const TXTRecordRef *r);
const void *TXTRecordGetBytesPtr(const TXTRecordRef *r);
