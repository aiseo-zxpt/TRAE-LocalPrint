/*
 * zjs_jni.c -- Zenographics ZjStream encoder for HP LaserJet Pro P1106
 *
 * The wire format implemented here follows foo2zjs (GPLv2) model
 * MODEL_HP_PRO, i.e. the `-P -z2 -L0` option set used by every
 * P1102/P1106/P1566/P1606dn CUPS queue:
 *
 *   - PJL job wrapper (DENSITY / ECONOMODE / RET)
 *   - "JZJZ" magic + START_DOC (DMCOLLATE, DMDUPLEX)
 *   - per page: START_PAGE (13/14 uint32 items), JBIG_BIH + JBIG_BID*,
 *     END_JBIG, END_PAGE
 *   - END_DOC + PJL EOJ
 *
 * No START_PLANE chunks are emitted (that is what -P means) because the
 * P1106 is a monochrome engine and chokes on them.
 *
 * Bitmap data is compressed with Markus Kuhn's JBIG-KIT (jbig.c /
 * jbig_ar.c, GPLv2) using exactly the same encoder options as foo2zjs.
 */

#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <time.h>

#include "jbig.h"

/* ------------------------------------------------------------------ */
/* ZjStream constants (see zjs.h in foo2zjs)                          */
/* ------------------------------------------------------------------ */

#define ZJT_START_DOC   0
#define ZJT_END_DOC     1
#define ZJT_START_PAGE  2
#define ZJT_END_PAGE    3
#define ZJT_JBIG_BIH    4
#define ZJT_JBIG_BID    5
#define ZJT_END_JBIG    6

#define ZJI_DMCOLLATE        1
#define ZJI_DMDUPLEX         2
#define ZJI_DMPAPER          3
#define ZJI_DMCOPIES         4
#define ZJI_DMDEFAULTSOURCE  5
#define ZJI_DMMEDIATYPE      6
#define ZJI_NBIE             7
#define ZJI_RESOLUTION_X     8
#define ZJI_RESOLUTION_Y     9
#define ZJI_RASTER_X        12
#define ZJI_RASTER_Y        13
#define ZJI_VIDEO_BPP       16
#define ZJI_VIDEO_X         17
#define ZJI_VIDEO_Y         18
#define ZJI_RET             22
#define ZJI_ECONOMODE       23

#define EXTRA_PAD 16
#define BID_BLOCK 65536

/* ------------------------------------------------------------------ */
/* Growable byte buffer                                               */
/* ------------------------------------------------------------------ */

typedef struct {
    unsigned char *p;
    size_t len;
    size_t cap;
} BUF;

static void buf_init(BUF *b) { b->p = NULL; b->len = 0; b->cap = 0; }

static void buf_free(BUF *b) {
    if (b->p) free(b->p);
    b->p = NULL;
    b->len = b->cap = 0;
}

static int buf_need(BUF *b, size_t n) {
    size_t nc;
    unsigned char *np;
    if (b->len + n <= b->cap) return 1;
    nc = b->cap ? b->cap : 8192;
    while (nc < b->len + n) nc <<= 1;
    np = (unsigned char *) realloc(b->p, nc);
    if (!np) return 0;
    b->p = np;
    b->cap = nc;
    return 1;
}

static void buf_bytes(BUF *b, const void *d, size_t n) {
    if (n == 0) return;
    if (!buf_need(b, n)) return;
    memcpy(b->p + b->len, d, n);
    b->len += n;
}

static void buf_str(BUF *b, const char *s) { buf_bytes(b, s, strlen(s)); }

static void buf_u8(BUF *b, unsigned v) {
    unsigned char c = (unsigned char) (v & 0xff);
    buf_bytes(b, &c, 1);
}

static void buf_be16(BUF *b, unsigned v) {
    unsigned char c[2];
    c[0] = (unsigned char) ((v >> 8) & 0xff);
    c[1] = (unsigned char) (v & 0xff);
    buf_bytes(b, c, 2);
}

static void buf_be32(BUF *b, unsigned long v) {
    unsigned char c[4];
    c[0] = (unsigned char) ((v >> 24) & 0xff);
    c[1] = (unsigned char) ((v >> 16) & 0xff);
    c[2] = (unsigned char) ((v >> 8) & 0xff);
    c[3] = (unsigned char) (v & 0xff);
    buf_bytes(b, c, 4);
}

/* ZJ_HEADER: size(4) type(4) items(4) reserved(2) signature(2) = 16 bytes */
static void chunk(BUF *b, unsigned type, unsigned rsvd, unsigned items, unsigned size) {
    buf_be32(b, 16u + size);
    buf_be32(b, type);
    buf_be32(b, items);
    buf_be16(b, rsvd);
    buf_be16(b, 0x5a5a);
}

/* ZJ_ITEM_UINT32: size(4)=12 item(2) type(1)=1 param(1)=0 value(4) */
static void item_u32(BUF *b, unsigned id, unsigned long value) {
    buf_be32(b, 12);
    buf_be16(b, id);
    buf_u8(b, 1);
    buf_u8(b, 0);
    buf_be32(b, value);
}

/* ------------------------------------------------------------------ */
/* Page raster                                                        */
/* ------------------------------------------------------------------ */

typedef struct {
    int width;       /* visible raster width in dots (RealWidth)  */
    int jw;          /* width padded to a multiple of 128         */
    int height;
    int stride;      /* jw / 8, matches JBIG-KIT's row pitch      */
    unsigned char *bits;
    int *err0;
    int *err1;
    int y;           /* next row expected by blit()               */
} PAGE;

/* ------------------------------------------------------------------ */
/* JBIG output callback: repacks the stream into 65536-byte BID chunks */
/* ------------------------------------------------------------------ */

typedef struct {
    BUF *out;
    int first;
    unsigned char blk[BID_BLOCK];
    size_t blklen;
} JENC;

static void jenc_flush(JENC *e, int last) {
    size_t len = e->blklen;
    size_t pad = 0;
    size_t i;
    if (len == 0) return;
    if (last) {
        size_t padded = 4 * ((len + 3) / 4);
        pad = EXTRA_PAD + padded - len;
    }
    chunk(e->out, ZJT_JBIG_BID, 0, 0, (unsigned) (len + pad));
    buf_bytes(e->out, e->blk, len);
    for (i = 0; i < pad; i++) buf_u8(e->out, 0);
    e->blklen = 0;
}

static void jenc_cb(unsigned char *start, size_t len, void *file) {
    JENC *e = (JENC *) file;

    if (e->first) {
        e->first = 0;
        /* The very first emission is always the 20-byte BIH. */
        chunk(e->out, ZJT_JBIG_BIH, 0, 0, (unsigned) len);
        buf_bytes(e->out, start, len);
        return;
    }

    while (len > 0) {
        size_t space = BID_BLOCK - e->blklen;
        size_t amt = len < space ? len : space;
        memcpy(e->blk + e->blklen, start, amt);
        e->blklen += amt;
        start += amt;
        len -= amt;
        if (e->blklen == BID_BLOCK) {
            /* Only flush once we know more data follows: the final
             * block must carry the tail padding. */
            if (len > 0) jenc_flush(e, 0);
        }
    }
}

/* ------------------------------------------------------------------ */
/* Helpers                                                            */
/* ------------------------------------------------------------------ */

static int align128(int w) { return (w + 127) & ~127; }

static void put_bit(unsigned char *row, int x, int black) {
    unsigned char mask = (unsigned char) (0x80 >> (x & 7));
    if (black)
        row[x >> 3] |= mask;
    else
        row[x >> 3] &= (unsigned char) ~mask;
}

static int clamp255(int v) {
    if (v < 0) return 0;
    if (v > 255) return 255;
    return v;
}

/* ------------------------------------------------------------------ */
/* JNI: job envelope                                                  */
/* ------------------------------------------------------------------ */

JNIEXPORT jbyteArray JNICALL
Java_com_localprint_core_Zjs_nativeBeginJob(JNIEnv *env, jclass cls,
                                           jint density, jint econoMode, jint startPage,
                                           jint collate) {
    BUF b;
    char tmp[64];
    time_t now;
    struct tm tmv;
    char stamp[32];
    jbyteArray ret;

    (void) cls;
    buf_init(&b);

    now = time(NULL);
#ifdef _WIN32
    localtime_s(&tmv, &now);
#else
    localtime_r(&now, &tmv);
#endif
    strftime(stamp, sizeof(stamp), "%Y%m%d%H%M%S", &tmv);

    /* --- PJL prefix, byte-for-byte identical to foo2zjs start_doc() ---
       startPage > 0 时按 HP PJL Job Recovery 输出 @PJL JOB START=n，
       表示续接被 USB 断开打断的作业，而不是另起一份新作业。 */
    if (startPage > 0) {
        snprintf(tmp, sizeof(tmp), "\033%%-12345X@PJL JOB START=%d\n", (int) startPage);
        buf_str(&b, tmp);
    } else {
        buf_str(&b, "\033%-12345X@PJL JOB\n");
    }
    buf_str(&b, "@PJL SET JAMRECOVERY=OFF\n");
    snprintf(tmp, sizeof(tmp), "@PJL SET DENSITY=%d\n", (int) density);
    buf_str(&b, tmp);
    snprintf(tmp, sizeof(tmp), "@PJL SET ECONOMODE=%s\n", econoMode ? "ON" : "OFF");
    buf_str(&b, tmp);
    buf_str(&b, "@PJL SET RET=MEDIUM\n");
    buf_str(&b, "@PJL INFO STATUS\n");
    buf_str(&b, "@PJL USTATUS DEVICE = ON\n");
    buf_str(&b, "@PJL USTATUS JOB = ON\n");
    buf_str(&b, "@PJL USTATUS PAGE = ON\n");
    buf_str(&b, "@PJL USTATUS TIMED = 30\n");
    snprintf(tmp, sizeof(tmp), "@PJL SET JOBATTR=\"JobAttr4=%s\"", stamp);
    buf_str(&b, tmp);
    buf_u8(&b, 0);
    buf_str(&b, "\033%-12345X");

    /* --- "JZJZ" + START_DOC ------------------------------------------ */
    buf_bytes(&b, "JZJZ", 4);
    chunk(&b, ZJT_START_DOC, 2 * 12, 2, 2 * 12);
    item_u32(&b, ZJI_DMCOLLATE, collate ? 1 : 0);
    item_u32(&b, ZJI_DMDUPLEX, 1);      /* DMDUPLEX_OFF */

    ret = (*env)->NewByteArray(env, (jsize) b.len);
    if (ret) (*env)->SetByteArrayRegion(env, ret, 0, (jsize) b.len, (const jbyte *) b.p);
    buf_free(&b);
    return ret;
}

JNIEXPORT jbyteArray JNICALL
Java_com_localprint_core_Zjs_nativeEndJob(JNIEnv *env, jclass cls) {
    BUF b;
    jbyteArray ret;
    (void) cls;
    buf_init(&b);
    chunk(&b, ZJT_END_DOC, 0, 0, 0);
    buf_str(&b, "\033%-12345X@PJL EOJ\n");
    buf_str(&b, "\033%-12345X");
    ret = (*env)->NewByteArray(env, (jsize) b.len);
    if (ret) (*env)->SetByteArrayRegion(env, ret, 0, (jsize) b.len, (const jbyte *) b.p);
    buf_free(&b);
    return ret;
}

/* ------------------------------------------------------------------ */
/* JNI: page raster                                                   */
/* ------------------------------------------------------------------ */

JNIEXPORT jint JNICALL
Java_com_localprint_core_Zjs_nativePageStride(JNIEnv *env, jclass cls, jint width) {
    (void) env;
    (void) cls;
    return align128(width) / 8;
}

JNIEXPORT jlong JNICALL
Java_com_localprint_core_Zjs_nativePageCreate(JNIEnv *env, jclass cls, jint width, jint height) {
    PAGE *p;
    size_t bytes;
    (void) env;
    (void) cls;
    if (width <= 0 || height <= 0 || width > 40000 || height > 40000) return 0;

    p = (PAGE *) calloc(1, sizeof(PAGE));
    if (!p) return 0;
    p->width = width;
    p->jw = align128(width);
    p->height = height;
    p->stride = p->jw / 8;
    bytes = (size_t) p->stride * (size_t) height;
    p->bits = (unsigned char *) calloc(1, bytes);       /* 0 = white */
    p->err0 = (int *) calloc((size_t) width, sizeof(int));
    p->err1 = (int *) calloc((size_t) width, sizeof(int));
    p->y = 0;
    if (!p->bits || !p->err0 || !p->err1) {
        if (p->bits) free(p->bits);
        if (p->err0) free(p->err0);
        if (p->err1) free(p->err1);
        free(p);
        return 0;
    }
    return (jlong) (intptr_t) p;
}

/*
 * Convert one horizontal band of ARGB pixels into 1-bit raster data.
 *   mode 0 = Floyd-Steinberg error diffusion
 *   mode 1 = hard threshold at `threshold`
 * Error rows persist between calls so the dithering is seamless across
 * band boundaries.
 */
JNIEXPORT void JNICALL
Java_com_localprint_core_Zjs_nativePageBlit(JNIEnv *env, jclass cls, jlong handle,
                                           jintArray argb, jint top, jint rows,
                                           jint mode, jint threshold) {
    PAGE *p = (PAGE *) (intptr_t) handle;
    jint *px;
    int x, j;
    int w;
    (void) cls;

    if (!p || !argb) return;
    w = p->width;

    px = (jint *) (*env)->GetPrimitiveArrayCritical(env, argb, NULL);
    if (!px) return;

    for (j = 0; j < rows; j++) {
        int y = top + j;
        unsigned char *row;
        if (y < 0 || y >= p->height) continue;
        row = p->bits + (size_t) y * p->stride;

        if (mode == 1) {
            int t = threshold;
            for (x = 0; x < w; x++) {
                jint c = px[(size_t) j * w + x];
                int a = (c >> 24) & 0xff;
                int r = (c >> 16) & 0xff;
                int g = (c >> 8) & 0xff;
                int b = c & 0xff;
                int gray = (r * 77 + g * 151 + b * 28) >> 8;
                /* composite over white so transparent areas print as paper */
                gray = (gray * a + 255 * (255 - a)) / 255;
                put_bit(row, x, gray < t);
            }
        } else {
            int *cur = p->err0;
            int *nxt = p->err1;
            int *tmp;
            for (x = 0; x < w; x++) {
                jint c = px[(size_t) j * w + x];
                int a = (c >> 24) & 0xff;
                int r = (c >> 16) & 0xff;
                int g = (c >> 8) & 0xff;
                int b = c & 0xff;
                int gray = (r * 77 + g * 151 + b * 28) >> 8;
                int v;
                int black;
                int err;

                gray = (gray * a + 255 * (255 - a)) / 255;
                v = gray + cur[x];
                if (v < 0) v = 0;
                if (v > 255) v = 255;
                /* bit=1 表示黑点（打印），与 mode 1 / foo2zjs / PBM 约定一致：
                 * 暗像素才打点。这里必须用 v < threshold，写成 v >= 会让白纸
                 * 全部变成黑点，整页全黑。 */
                black = (v < threshold);
                put_bit(row, x, black);
                err = v - (black ? 0 : 255);
                if (err < -512) err = -512;
                if (err > 512) err = 512;

                if (x + 1 < w) cur[x + 1] += err * 7 / 16;
                if (x > 0) nxt[x - 1] += err * 3 / 16;
                nxt[x] += err * 5 / 16;
                if (x + 1 < w) nxt[x + 1] += err * 1 / 16;
            }
            memset(cur, 0, (size_t) w * sizeof(int));
            tmp = cur;
            cur = nxt;
            nxt = tmp;
            p->err0 = cur;
            p->err1 = nxt;
        }
    }

    (*env)->ReleasePrimitiveArrayCritical(env, argb, px, JNI_ABORT);
}

/* Encode the accumulated raster as one ZjStream page. */
JNIEXPORT jbyteArray JNICALL
Java_com_localprint_core_Zjs_nativePageEncode(JNIEnv *env, jclass cls, jlong handle,
                                              jint bpp, jint paper, jint source,
                                              jint media, jint copies, jint econoMode) {
    PAGE *p = (PAGE *) (intptr_t) handle;
    struct jbg_enc_state se;
    unsigned char *planes[1];
    JENC enc;
    BUF b;
    int nitems;
    jbyteArray ret;
    (void) cls;

    if (!p) return NULL;

    buf_init(&b);

    /* ---- START_PAGE (MODEL_HP_PRO layout) ---- */
    nitems = 13;
    if (econoMode) nitems++;
    chunk(&b, ZJT_START_PAGE, (unsigned) (nitems * 12), (unsigned) nitems,
          (unsigned) (nitems * 12));

    if (econoMode) item_u32(&b, ZJI_ECONOMODE, 1);
    item_u32(&b, ZJI_VIDEO_X, (unsigned long) (p->width / bpp));
    item_u32(&b, ZJI_VIDEO_Y, (unsigned long) p->height);
    item_u32(&b, ZJI_VIDEO_BPP, (unsigned long) bpp);
    item_u32(&b, ZJI_RASTER_X, (unsigned long) p->width);
    item_u32(&b, ZJI_RASTER_Y, (unsigned long) p->height);
    item_u32(&b, ZJI_NBIE, 1);
    item_u32(&b, ZJI_RESOLUTION_X, 600);
    item_u32(&b, ZJI_RESOLUTION_Y, 600);
    item_u32(&b, ZJI_RET, 1);
    item_u32(&b, ZJI_DMDEFAULTSOURCE, (unsigned long) source);
    item_u32(&b, ZJI_DMCOPIES, (unsigned long) copies);
    item_u32(&b, ZJI_DMPAPER, (unsigned long) paper);
    item_u32(&b, ZJI_DMMEDIATYPE, (unsigned long) media);

    /* ---- JBIG image ---- */
    enc.out = &b;
    enc.first = 1;
    enc.blklen = 0;
    memset(enc.blk, 0, sizeof(enc.blk));

    planes[0] = p->bits;
    jbg_enc_init(&se, (unsigned long) p->jw, (unsigned long) p->height,
                 1, planes, jenc_cb, &enc);
    /* Identical to foo2zjs JbgOptions with MODEL_HP_PRO (mx == 0). */
    jbg_enc_options(&se,
                    JBG_ILEAVE | JBG_SMID,
                    JBG_DELAY_AT | JBG_LRLTWO | JBG_TPDON | JBG_TPBON | JBG_DPON,
                    128, 0, 0);
    jbg_enc_out(&se);
    jbg_enc_free(&se);

    jenc_flush(&enc, 1);

    chunk(&b, ZJT_END_JBIG, 0, 0, 0);
    chunk(&b, ZJT_END_PAGE, 0, 0, 0);

    ret = (*env)->NewByteArray(env, (jsize) b.len);
    if (ret) (*env)->SetByteArrayRegion(env, ret, 0, (jsize) b.len, (const jbyte *) b.p);
    buf_free(&b);
    return ret;
}

JNIEXPORT void JNICALL
Java_com_localprint_core_Zjs_nativePageFree(JNIEnv *env, jclass cls, jlong handle) {
    PAGE *p = (PAGE *) (intptr_t) handle;
    (void) env;
    (void) cls;
    if (!p) return;
    if (p->bits) free(p->bits);
    if (p->err0) free(p->err0);
    if (p->err1) free(p->err1);
    free(p);
}

/* ------------------------------------------------------------------ */
/* JNI: unsharp mask for source photographs                           */
/* ------------------------------------------------------------------ */

JNIEXPORT void JNICALL
Java_com_localprint_core_Zjs_nativeSharpen(JNIEnv *env, jclass cls,
                                           jintArray argb, jint w, jint h, jint amount) {
    jint *src;
    jint *tmp;
    int x, y;
    size_t n;
    (void) cls;

    if (!argb || w <= 2 || h <= 2 || amount <= 0) return;

    src = (jint *) (*env)->GetPrimitiveArrayCritical(env, argb, NULL);
    if (!src) return;

    n = (size_t) w * (size_t) h;
    tmp = (jint *) malloc(n * sizeof(jint));
    if (!tmp) {
        (*env)->ReleasePrimitiveArrayCritical(env, argb, src, JNI_ABORT);
        return;
    }
    memcpy(tmp, src, n * sizeof(jint));

    /* 5-point Laplacian unsharp mask, amount in 0..100 */
    for (y = 1; y < h - 1; y++) {
        for (x = 1; x < w - 1; x++) {
            size_t i = (size_t) y * w + x;
            jint c = tmp[i];
            jint up = tmp[i - w], dn = tmp[i + w];
            jint lf = tmp[i - 1], rt = tmp[i + 1];
            int r, g, b, nr, ng, nb;

            r = (c >> 16) & 0xff;
            g = (c >> 8) & 0xff;
            b = c & 0xff;

            nr = r + (((r * 4 - ((up >> 16) & 0xff) - ((dn >> 16) & 0xff)
                        - ((lf >> 16) & 0xff) - ((rt >> 16) & 0xff)) * amount) / 400);
            ng = g + (((g * 4 - ((up >> 8) & 0xff) - ((dn >> 8) & 0xff)
                        - ((lf >> 8) & 0xff) - ((rt >> 8) & 0xff)) * amount) / 400);
            nb = b + (((b * 4 - (up & 0xff) - (dn & 0xff)
                        - (lf & 0xff) - (rt & 0xff)) * amount) / 400);

            nr = clamp255(nr);
            ng = clamp255(ng);
            nb = clamp255(nb);
            src[i] = (jint) (0xff000000u | ((unsigned) nr << 16)
                             | ((unsigned) ng << 8) | (unsigned) nb);
        }
    }

    free(tmp);
    (*env)->ReleasePrimitiveArrayCritical(env, argb, src, 0);
}

JNIEXPORT jstring JNICALL
Java_com_localprint_core_Zjs_nativeVersion(JNIEnv *env, jclass cls) {
    (void) cls;
    return (*env)->NewStringUTF(env, "zjs-1.0 (foo2zjs MODEL_HP_PRO, JBIG-KIT "
                                    JBG_VERSION ")");
}
