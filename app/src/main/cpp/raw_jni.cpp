#include "rawcore.h"
#include <android/bitmap.h>
#include <fcntl.h>
#include <jni.h>
#include <sys/mman.h>
#include <unistd.h>

using namespace candor;

/** A RAW file and the memory its colors lie in: a file in the app's own cache, so the system may page it out. */
struct Held { Raw raw; void *map = nullptr; size_t size = 0; ~Held() { if (map) munmap(map, size); } };

static std::string text(JNIEnv *e, jstring s) { const char *c = e->GetStringUTFChars(s, nullptr); std::string o(c); e->ReleaseStringUTFChars(s, c); return o; }
static void fail(JNIEnv *e, const std::string &s) { e->ThrowNew(e->FindClass("java/io/IOException"), s.c_str()); }

/** The numbers of a Look in the order Kotlin sends them: ev, wb x3, sat, recover, calm, 65 of curve. */
static Look look(JNIEnv *e, jfloatArray a) { Look k; jfloat v[72]; e->GetFloatArrayRegion(a, 0, 72, v); k.ev = v[0]; for (int i = 0; i < 3; i++) k.mul[i] = v[1 + i]; k.sat = v[4]; k.recover = v[5]; k.calm = v[6]; for (int i = 0; i < 65; i++) k.curve[i] = v[7 + i]; return k; }

extern "C" {

JNIEXPORT jlong JNICALL Java_com_oscarvelz_candor_Raw_open(JNIEnv *e, jobject, jstring path) {
    auto h = std::make_unique<Held>(); if (!h->raw.open(text(e, path).c_str())) return 0; return (jlong)h.release();
}
JNIEXPORT void JNICALL Java_com_oscarvelz_candor_Raw_close(JNIEnv *, jobject, jlong h) { delete (Held *)h; }

/** w, h upright; iso; as-shot r, g, b; kelvin; tint; bits; compression as the maker numbers it. */
JNIEXPORT jfloatArray JNICALL Java_com_oscarvelz_candor_Raw_info(JNIEnv *e, jobject, jlong h) {
    Raw &r = ((Held *)h)->raw; bool turn = r.flip == 5 || r.flip == 6; float k, t; r.kelvin(r.asShot, k, t);
    jfloat v[10] = {(float)(turn ? r.h : r.w), (float)(turn ? r.w : r.h), r.iso, r.asShot[0], r.asShot[1], r.asShot[2], k, t, (float)r.bits, (float)r.packing};
    jfloatArray o = e->NewFloatArray(10); e->SetFloatArrayRegion(o, 0, 10, v); return o;
}
JNIEXPORT jstring JNICALL Java_com_oscarvelz_candor_Raw_model(JNIEnv *e, jobject, jlong h) { return e->NewStringUTF(((Held *)h)->raw.model.c_str()); }
JNIEXPORT jint JNICALL Java_com_oscarvelz_candor_Raw_turned(JNIEnv *, jobject, jlong h) { return ((Held *)h)->raw.flip; }

JNIEXPORT jbyteArray JNICALL Java_com_oscarvelz_candor_Raw_thumb(JNIEnv *e, jobject, jlong h) {
    std::vector<uint8_t> v; if (!((Held *)h)->raw.lib || !((Held *)h)->raw.thumb(v)) return nullptr; jbyteArray o = e->NewByteArray((jsize)v.size()); if (o) e->SetByteArrayRegion(o, 0, (jsize)v.size(), (const jbyte *)v.data()); return o;
}

/** Work out the colors. [room] is where a file may be made for them, or null to keep them in memory. False when stopped. */
JNIEXPORT jboolean JNICALL Java_com_oscarvelz_candor_Raw_read(JNIEnv *e, jobject, jlong hh, jboolean small, jstring room) {
    Held *h = (Held *)hh; Raw &r = h->raw; if (!r.lib || !r.unpack()) { fail(e, r.error); return false; }
    uint16_t *at = nullptr;
    if (room) { std::string p = text(e, room); int f = ::open(p.c_str(), O_RDWR | O_CREAT | O_TRUNC, 0600); size_t n = r.need(small);
        if (f >= 0) { if (posix_fallocate(f, 0, (off_t)n) == 0) { void *m = mmap(nullptr, n, PROT_READ | PROT_WRITE, MAP_SHARED, f, 0); if (m != MAP_FAILED) { if (h->map) munmap(h->map, h->size); h->map = m; h->size = n; at = (uint16_t *)m; } } ::close(f); ::unlink(p.c_str()); } }
    bool ok; try { ok = r.mosaic(small, at, nullptr); if (ok) r.measure(); } catch (const std::bad_alloc &) { ok = false; r.error = "not enough memory for this RAW photo"; }
    if (!ok) { fail(e, r.error); return false; }
    // The file itself is done with: its forty megabytes go back.
    r.lib.reset(); return true;
}

/** Curve and color strength to start from, 66 numbers: like the camera's own [jpeg], or a plain one. */
JNIEXPORT jfloatArray JNICALL Java_com_oscarvelz_candor_Raw_start(JNIEnv *e, jobject, jlong hh, jintArray jpeg, jint w, jint h) {
    Raw &r = ((Held *)hh)->raw; Look k; for (int i = 0; i < 3; i++) k.mul[i] = r.asShot[i];
    if (jpeg) { jint *p = e->GetIntArrayElements(jpeg, nullptr); r.match((const uint32_t *)p, w, h, k); e->ReleaseIntArrayElements(jpeg, p, JNI_ABORT); } else Raw::plain(k, r.brightest(k));
    jfloatArray o = e->NewFloatArray(66); e->SetFloatArrayRegion(o, 0, 65, k.curve); e->SetFloatArrayRegion(o, 65, 1, &k.sat); return o;
}

JNIEXPORT jfloatArray JNICALL Java_com_oscarvelz_candor_Raw_balance(JNIEnv *e, jobject, jlong h, jfloat kelvin, jfloat tint) {
    float m[3]; ((Held *)h)->raw.balance(kelvin, tint, m); jfloatArray o = e->NewFloatArray(3); e->SetFloatArrayRegion(o, 0, 3, m); return o;
}

/** Develop into a deep bitmap of exactly the upright size read. */
JNIEXPORT void JNICALL Java_com_oscarvelz_candor_Raw_develop(JNIEnv *e, jobject, jlong hh, jfloatArray how, jobject bmp) {
    Raw &r = ((Held *)hh)->raw; Look k = look(e, how); int W, H; r.upright(W, H); AndroidBitmapInfo i; void *px;
    if (!r.rgb || AndroidBitmap_getInfo(e, bmp, &i) || i.format != ANDROID_BITMAP_FORMAT_RGBA_F16 || (int)i.width != W || (int)i.height != H || AndroidBitmap_lockPixels(e, bmp, &px)) { fail(e, "the RAW picture does not fit"); return; }
    parallel((H + 63) / 64, [&](int q) { int a = q * 64, b = std::min(H, a + 64); r.develop(k, a, b, (uint16_t *)px + size_t(a) * (i.stride / 2), i.stride / 2); });
    AndroidBitmap_unlockPixels(e, bmp);
}
}
