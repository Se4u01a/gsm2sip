/*
 * gsm2sip compile-time configuration for PJPROJECT 2.18 (bd4a7189).
 *
 * Deployed into pjlib/include/pj/config_site.h by native/build-pjsip.sh.
 * Do NOT edit downloaded pjproject sources manually.
 */
#ifndef GSM2SIP_CONFIG_SITE_H
#define GSM2SIP_CONFIG_SITE_H

#if defined(__ANDROID__)
#define PJ_CONFIG_ANDROID 1
#include <pj/config_site_sample.h>
#endif

/* MVP: no video, no TLS, no SRTP (explicitly deferred per TZ 29.11.2026). */
#undef PJMEDIA_HAS_VIDEO
#define PJMEDIA_HAS_VIDEO 0

#undef PJ_HAS_SSL_SOCK
#define PJ_HAS_SSL_SOCK 0

#undef PJMEDIA_HAS_SRTP
#define PJMEDIA_HAS_SRTP 0

/* MVP codecs: ONLY G.711 (PCMA/PCMU) and G.722 (+ RFC 4733 telephone-event). */
#undef PJMEDIA_HAS_G711_CODEC
#define PJMEDIA_HAS_G711_CODEC 1

#undef PJMEDIA_HAS_G722_CODEC
#define PJMEDIA_HAS_G722_CODEC 1

#undef PJMEDIA_HAS_L16_CODEC
#define PJMEDIA_HAS_L16_CODEC 0

#undef PJMEDIA_HAS_GSM_CODEC
#define PJMEDIA_HAS_GSM_CODEC 0

#undef PJMEDIA_HAS_SPEEX_CODEC
#define PJMEDIA_HAS_SPEEX_CODEC 0

/* The digital GSM path uses no acoustic echo canceller. PJMEDIA otherwise
 * references the Speex AEC even when configure omits the Speex objects. */
#undef PJMEDIA_HAS_SPEEX_AEC
#define PJMEDIA_HAS_SPEEX_AEC 0

#undef PJMEDIA_HAS_ILBC_CODEC
#define PJMEDIA_HAS_ILBC_CODEC 0

#undef PJMEDIA_HAS_G7221_CODEC
#define PJMEDIA_HAS_G7221_CODEC 0

#undef PJMEDIA_HAS_OPUS_CODEC
#define PJMEDIA_HAS_OPUS_CODEC 0

#undef PJMEDIA_HAS_BCG729
#define PJMEDIA_HAS_BCG729 0

#undef PJMEDIA_HAS_PASSTHROUGH_CODECS
#define PJMEDIA_HAS_PASSTHROUGH_CODECS 0

/* Resampling MUST stay enabled: 16 kHz bridge <-> 8 kHz G.711 fails with 488 without it. */
#undef PJMEDIA_RESAMPLE_IMP
#define PJMEDIA_RESAMPLE_IMP PJMEDIA_RESAMPLE_LIBRESAMPLE

/* Server decides codec order on incoming SDP offers (FreeSWITCH policy). */
#undef PJMEDIA_SDP_NEG_PREFER_REMOTE_CODEC_ORDER
#define PJMEDIA_SDP_NEG_PREFER_REMOTE_CODEC_ORDER 1

/* Allow enough concurrent transactions for rapid back-to-back 100-call acceptance tests. */
#undef PJSIP_MAX_TSX_COUNT
#define PJSIP_MAX_TSX_COUNT 63

#undef PJSIP_MAX_DIALOG_COUNT
#define PJSIP_MAX_DIALOG_COUNT 31

#endif /* GSM2SIP_CONFIG_SITE_H */
