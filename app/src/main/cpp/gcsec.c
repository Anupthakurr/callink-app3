#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <unistd.h>
#include <ctype.h>
#include "gcsec_strings.h"

#define GC_MAGIC_OK 0x5A3C91E7u
#define GC_FLAG_DEBUGGABLE 0x00000002
#define GC_GET_SIGNING_CERTIFICATES 0x08000000

static void gc_wipe(void *ptr, size_t n) {
    volatile uint8_t *p = (volatile uint8_t *)ptr;
    while (n--) *p++ = 0;
}

static __attribute__((noinline)) uint8_t *gc_decode(uint32_t id, size_t *out_len) {
    volatile uint32_t vid = id;
    uint32_t tid = vid;
    for (size_t idx = 0; idx < GC_TABLE_COUNT; idx++) {
        if (GC_TABLE[idx].id != tid) continue;
        size_t len = GC_TABLE[idx].len;
        uint8_t *buf = (uint8_t *)malloc(len + 1);
        if (!buf) return NULL;
        uint32_t state = (0xA7C3u + tid * 0x1F3Du) & 0xFFFFFFFFu;
        const volatile uint8_t *src = GC_TABLE[idx].data;
        for (size_t i = 0; i < len; i++) {
            state = (state * 1664525u + 1013904223u) & 0xFFFFFFFFu;
            uint8_t k = (uint8_t)(((state >> 16) ^ ((i * 37u + tid * 13u) & 0xFFu)) & 0xFFu);
            uint8_t sub = (uint8_t)((tid * 7u + i) & 0xFFu);
            buf[i] = (uint8_t)(((src[i] - sub) & 0xFFu) ^ k);
        }
        buf[len] = 0;
        if (out_len) *out_len = len;
        return buf;
    }
    return NULL;
}

/* ---- Compact SHA-256 (no Java MessageDigest hook surface) ---- */
typedef struct {
    uint8_t data[64];
    uint32_t datalen;
    uint64_t bitlen;
    uint32_t state[8];
} gc_sha256_ctx;

static const uint32_t GC_K[64] = {
    0x428a2f98u,0x71374491u,0xb5c0fbcfu,0xe9b5dba5u,0x3956c25bu,0x59f111f1u,0x923f82a4u,0xab1c5ed5u,
    0xd807aa98u,0x12835b01u,0x243185beu,0x550c7dc3u,0x72be5d74u,0x80deb1feu,0x9bdc06a7u,0xc19bf174u,
    0xe49b69c1u,0xefbe4786u,0x0fc19dc6u,0x240ca1ccu,0x2de92c6fu,0x4a7484aau,0x5cb0a9dcu,0x76f988dau,
    0x983e5152u,0xa831c66du,0xb00327c8u,0xbf597fc7u,0xc6e00bf3u,0xd5a79147u,0x06ca6351u,0x14292967u,
    0x27b70a85u,0x2e1b2138u,0x4d2c6dfcu,0x53380d13u,0x650a7354u,0x766a0abbu,0x81c2c92eu,0x92722c85u,
    0xa2bfe8a1u,0xa81a664bu,0xc24b8b70u,0xc76c51a3u,0xd192e819u,0xd6990624u,0xf40e3585u,0x106aa070u,
    0x19a4c116u,0x1e376c08u,0x2748774cu,0x34b0bcb5u,0x391c0cb3u,0x4ed8aa4au,0x5b9cca4fu,0x682e6ff3u,
    0x748f82eeu,0x78a5636fu,0x84c87814u,0x8cc70208u,0x90befffau,0xa4506cebu,0xbef9a3f7u,0xc67178f2u
};

static inline uint32_t rotr(uint32_t x, uint32_t n) { return (x >> n) | (x << (32 - n)); }

static void sha256_transform(gc_sha256_ctx *ctx, const uint8_t d[]) {
    uint32_t m[64];
    for (int i = 0, j = 0; i < 16; ++i, j += 4)
        m[i] = ((uint32_t)d[j] << 24) | ((uint32_t)d[j+1] << 16) | ((uint32_t)d[j+2] << 8) | d[j+3];
    for (int i = 16; i < 64; ++i) {
        uint32_t s0 = rotr(m[i-15], 7) ^ rotr(m[i-15], 18) ^ (m[i-15] >> 3);
        uint32_t s1 = rotr(m[i-2], 17) ^ rotr(m[i-2], 19) ^ (m[i-2] >> 10);
        m[i] = m[i-16] + s0 + m[i-7] + s1;
    }
    uint32_t a=ctx->state[0], b=ctx->state[1], c=ctx->state[2], d0=ctx->state[3];
    uint32_t e=ctx->state[4], f=ctx->state[5], g=ctx->state[6], h=ctx->state[7];
    for (int i = 0; i < 64; ++i) {
        uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t t1 = h + S1 + ch + GC_K[i] + m[i];
        uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t t2 = S0 + maj;
        h=g; g=f; f=e; e=d0+t1; d0=c; c=b; b=a; a=t1+t2;
    }
    ctx->state[0]+=a; ctx->state[1]+=b; ctx->state[2]+=c; ctx->state[3]+=d0;
    ctx->state[4]+=e; ctx->state[5]+=f; ctx->state[6]+=g; ctx->state[7]+=h;
}

static void sha256_bytes(const uint8_t *in, size_t len, uint8_t out[32]) {
    gc_sha256_ctx ctx;
    ctx.datalen = 0;
    ctx.bitlen = 0;
    ctx.state[0]=0x6a09e667u; ctx.state[1]=0xbb67ae85u; ctx.state[2]=0x3c6ef372u; ctx.state[3]=0xa54ff53au;
    ctx.state[4]=0x510e527fu; ctx.state[5]=0x9b05688cu; ctx.state[6]=0x1f83d9abu; ctx.state[7]=0x5be0cd19u;
    for (size_t i = 0; i < len; ++i) {
        ctx.data[ctx.datalen++] = in[i];
        if (ctx.datalen == 64) {
            sha256_transform(&ctx, ctx.data);
            ctx.bitlen += 512;
            ctx.datalen = 0;
        }
    }
    uint32_t i = ctx.datalen;
    ctx.data[i++] = 0x80;
    if (i > 56) {
        while (i < 64) ctx.data[i++] = 0;
        sha256_transform(&ctx, ctx.data);
        i = 0;
    }
    while (i < 56) ctx.data[i++] = 0;
    ctx.bitlen += (uint64_t)ctx.datalen * 8;
    for (int j = 7; j >= 0; --j) ctx.data[i++] = (uint8_t)((ctx.bitlen >> (j * 8)) & 0xFFu);
    sha256_transform(&ctx, ctx.data);
    for (int j = 0; j < 8; ++j) {
        out[j*4]   = (uint8_t)((ctx.state[j] >> 24) & 0xFFu);
        out[j*4+1] = (uint8_t)((ctx.state[j] >> 16) & 0xFFu);
        out[j*4+2] = (uint8_t)((ctx.state[j] >> 8) & 0xFFu);
        out[j*4+3] = (uint8_t)(ctx.state[j] & 0xFFu);
    }
}

static int ct_eq(const char *a, size_t alen, const char *b, size_t blen) {
    if (alen != blen) return 0;
    uint8_t diff = 0;
    for (size_t i = 0; i < alen; i++) diff |= (uint8_t)(a[i] ^ b[i]);
    return diff == 0;
}

/* ---- Direct Linux proc checks ---- */
static int check_tracer_pid(void) {
    int fd = open("/proc/self/status", O_RDONLY);
    if (fd < 0) return 0;
    char buf[4096];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return 0;
    buf[n] = '\0';
    const char *p = strstr(buf, "TracerPid:");
    if (!p) return 0;
    p += 10;
    while (*p == ' ' || *p == '\t') p++;
    return atoi(p) > 0;
}

static int contains_ci(const char *hay, size_t hlen, const char *needle, size_t nlen) {
    if (nlen == 0 || hlen < nlen) return 0;
    for (size_t i = 0; i <= hlen - nlen; i++) {
        size_t j = 0;
        while (j < nlen && tolower((unsigned char)hay[i + j]) == tolower((unsigned char)needle[j])) j++;
        if (j == nlen) return 1;
    }
    return 0;
}

static int check_maps_hooks(void) {
    int fd = open("/proc/self/maps", O_RDONLY);
    if (fd < 0) return 0;
    uint8_t *markers[6];
    size_t mlens[6];
    for (int i = 0; i < 6; i++) markers[i] = gc_decode((uint32_t)(12 + i), &mlens[i]);

    char buf[8192];
    size_t carry = 0;
    int hit = 0;
    while (!hit) {
        ssize_t n = read(fd, buf + carry, sizeof(buf) - 1 - carry);
        if (n <= 0) break;
        size_t total = carry + (size_t)n;
        buf[total] = '\0';
        for (int i = 0; i < 6; i++) {
            if (markers[i] && contains_ci(buf, total, (const char *)markers[i], mlens[i])) {
                hit = 1;
                break;
            }
        }
        carry = total > 64 ? 64 : total;
        memmove(buf, buf + total - carry, carry);
    }
    close(fd);
    for (int i = 0; i < 6; i++) {
        if (markers[i]) {
            gc_wipe(markers[i], mlens[i]);
            free(markers[i]);
        }
    }
    return hit;
}

static int check_cert_sha256(JNIEnv *env, jobject ctx, jstring pkg_jstr, jstring expected_jstr) {
    if (!expected_jstr) return 1;
    const char *exp_raw = (*env)->GetStringUTFChars(env, expected_jstr, NULL);
    if (!exp_raw) return 0;
    size_t exp_len = strlen(exp_raw);
    if (exp_len == 0) {
        (*env)->ReleaseStringUTFChars(env, expected_jstr, exp_raw);
        return 1;
    }
    char exp_up[128];
    if (exp_len >= sizeof(exp_up)) {
        (*env)->ReleaseStringUTFChars(env, expected_jstr, exp_raw);
        return 0;
    }
    for (size_t i = 0; i < exp_len; i++) exp_up[i] = (char)toupper((unsigned char)exp_raw[i]);
    exp_up[exp_len] = '\0';
    (*env)->ReleaseStringUTFChars(env, expected_jstr, exp_raw);

    jclass ctx_cls = (*env)->GetObjectClass(env, ctx);
    jmethodID get_pm = (*env)->GetMethodID(env, ctx_cls, "getPackageManager", "()Landroid/content/pm/PackageManager;");
    jobject pm = (*env)->CallObjectMethod(env, ctx, get_pm);
    if (!pm || (*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return 0; }

    jclass pm_cls = (*env)->GetObjectClass(env, pm);
    jmethodID get_pi = (*env)->GetMethodID(env, pm_cls, "getPackageInfo", "(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;");
    jobject pi = (*env)->CallObjectMethod(env, pm, get_pi, pkg_jstr, GC_GET_SIGNING_CERTIFICATES);
    if (!pi || (*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return 0; }

    jclass pi_cls = (*env)->GetObjectClass(env, pi);
    jfieldID si_fid = (*env)->GetFieldID(env, pi_cls, "signingInfo", "Landroid/content/pm/SigningInfo;");
    jobject si = (*env)->GetObjectField(env, pi, si_fid);
    if (!si || (*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return 0; }

    jclass si_cls = (*env)->GetObjectClass(env, si);
    jmethodID get_signers = (*env)->GetMethodID(env, si_cls, "getApkContentsSigners", "()[Landroid/content/pm/Signature;");
    jobjectArray signers = (jobjectArray)(*env)->CallObjectMethod(env, si, get_signers);
    if (!signers || (*env)->GetArrayLength(env, signers) <= 0 || (*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return 0;
    }
    jobject sig = (*env)->GetObjectArrayElement(env, signers, 0);
    if (!sig) return 0;
    jclass sig_cls = (*env)->GetObjectClass(env, sig);
    jmethodID to_bytes = (*env)->GetMethodID(env, sig_cls, "toByteArray", "()[B");
    jbyteArray sig_bytes = (jbyteArray)(*env)->CallObjectMethod(env, sig, to_bytes);
    if (!sig_bytes || (*env)->ExceptionCheck(env)) { (*env)->ExceptionClear(env); return 0; }

    jsize slen = (*env)->GetArrayLength(env, sig_bytes);
    jbyte *sdata = (*env)->GetByteArrayElements(env, sig_bytes, NULL);
    if (!sdata) return 0;
    uint8_t digest[32];
    sha256_bytes((const uint8_t *)sdata, (size_t)slen, digest);
    (*env)->ReleaseByteArrayElements(env, sig_bytes, sdata, JNI_ABORT);

    static const char HEX[] = "0123456789ABCDEF";
    char got_hex[65];
    for (int i = 0; i < 32; i++) {
        got_hex[i * 2] = HEX[(digest[i] >> 4) & 0xF];
        got_hex[i * 2 + 1] = HEX[digest[i] & 0xF];
    }
    got_hex[64] = '\0';
    return ct_eq(got_hex, 64, exp_up, exp_len);
}

static jbyteArray JNICALL gc_native_get_bytes(JNIEnv *env, jclass cls, jint id) {
    size_t len = 0;
    uint8_t *dec = gc_decode((uint32_t)id, &len);
    if (!dec) return NULL;
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)dec);
    }
    gc_wipe(dec, len);
    free(dec);
    return arr;
}

static jint JNICALL gc_native_verify(JNIEnv *env, jclass cls, jobject ctx, jstring expected_cert, jboolean is_debug) {
    uint32_t err = 0;
    if (!ctx) return (jint)(GC_MAGIC_OK ^ 0xFF00FF00u);

    jclass ctx_cls = (*env)->GetObjectClass(env, ctx);
    jmethodID get_pkg = (*env)->GetMethodID(env, ctx_cls, "getPackageName", "()Ljava/lang/String;");
    jstring pkg_jstr = (jstring)(*env)->CallObjectMethod(env, ctx, get_pkg);
    if (!pkg_jstr) return (jint)(GC_MAGIC_OK ^ 0x01010101u);

    size_t exp_pkg_len = 0;
    uint8_t *exp_pkg = gc_decode(10u, &exp_pkg_len);
    const char *pkg_c = (*env)->GetStringUTFChars(env, pkg_jstr, NULL);
    if (!exp_pkg || !pkg_c || !ct_eq(pkg_c, strlen(pkg_c), (const char *)exp_pkg, exp_pkg_len)) {
        err |= 0x01u;
    }
    if (pkg_c) (*env)->ReleaseStringUTFChars(env, pkg_jstr, pkg_c);
    if (exp_pkg) { gc_wipe(exp_pkg, exp_pkg_len); free(exp_pkg); }

    if (!is_debug) {
        /* Anti-rebrand label check */
        jmethodID get_ai = (*env)->GetMethodID(env, ctx_cls, "getApplicationInfo", "()Landroid/content/pm/ApplicationInfo;");
        jmethodID get_pm = (*env)->GetMethodID(env, ctx_cls, "getPackageManager", "()Landroid/content/pm/PackageManager;");
        jobject ai = (*env)->CallObjectMethod(env, ctx, get_ai);
        jobject pm = (*env)->CallObjectMethod(env, ctx, get_pm);
        if (ai && pm) {
            jclass ai_cls = (*env)->GetObjectClass(env, ai);
            jfieldID flags_fid = (*env)->GetFieldID(env, ai_cls, "flags", "I");
            jint flags = (*env)->GetIntField(env, ai, flags_fid);
            if ((flags & GC_FLAG_DEBUGGABLE) != 0) err |= 0x04u;

            jmethodID load_label = (*env)->GetMethodID(env, ai_cls, "loadLabel", "(Landroid/content/pm/PackageManager;)Ljava/lang/CharSequence;");
            jobject cs = (*env)->CallObjectMethod(env, ai, load_label, pm);
            if (cs && !(*env)->ExceptionCheck(env)) {
                jclass cs_cls = (*env)->GetObjectClass(env, cs);
                jmethodID to_str = (*env)->GetMethodID(env, cs_cls, "toString", "()Ljava/lang/String;");
                jstring label_j = (jstring)(*env)->CallObjectMethod(env, cs, to_str);
                if (label_j) {
                    size_t exp_lbl_len = 0;
                    uint8_t *exp_lbl = gc_decode(11u, &exp_lbl_len);
                    const char *lbl_c = (*env)->GetStringUTFChars(env, label_j, NULL);
                    if (!exp_lbl || !lbl_c || !ct_eq(lbl_c, strlen(lbl_c), (const char *)exp_lbl, exp_lbl_len)) {
                        err |= 0x02u;
                    }
                    if (lbl_c) (*env)->ReleaseStringUTFChars(env, label_j, lbl_c);
                    if (exp_lbl) { gc_wipe(exp_lbl, exp_lbl_len); free(exp_lbl); }
                } else {
                    err |= 0x02u;
                }
            } else {
                (*env)->ExceptionClear(env);
                err |= 0x02u;
            }
        } else {
            err |= 0x02u;
        }

        if (check_tracer_pid()) err |= 0x08u;
        if (check_maps_hooks()) err |= 0x10u;
        if (!check_cert_sha256(env, ctx, pkg_jstr, expected_cert)) err |= 0x20u;
    }

    if (err == 0u) return (jint)GC_MAGIC_OK;
    return (jint)(GC_MAGIC_OK ^ (err * 0x01010101u));
}

static const JNINativeMethod GC_METHODS[] = {
    { "b", "(I)[B", (void *)gc_native_get_bytes },
    { "v", "(Landroid/content/Context;Ljava/lang/String;Z)I", (void *)gc_native_verify },
};

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass cls = (*env)->FindClass(env, "com/callmind/ai/security/NativeVault");
    if (!cls) return JNI_ERR;
    if ((*env)->RegisterNatives(env, cls, GC_METHODS, (jint)(sizeof(GC_METHODS) / sizeof(GC_METHODS[0]))) != JNI_OK) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}
