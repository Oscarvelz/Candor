// Candor's RAW developer. LibRaw reads the file; everything after that is
// done here in floating point, in strips, on all cores.
#pragma once
#include "libraw/libraw.h"
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <functional>
#include <memory>
#include <string>
#include <thread>
#include <vector>

namespace candor {

inline int cores() { int n = (int)std::thread::hardware_concurrency(); return std::clamp(n, 1, 8); }

inline void parallel(int n, const std::function<void(int)> &f) {
    std::atomic<int> next{0}; std::vector<std::thread> t; int k = std::min(cores(), n);
    for (int i = 0; i < k; i++) t.emplace_back([&] { for (int j; (j = next++) < n;) f(j); });
    for (auto &x : t) x.join();
}

inline float smooth(float a, float b, float x) { float t = std::clamp((x - a) / (b - a), 0.f, 1.f); return t * t * (3 - 2 * t); }

inline uint16_t half(float v) {
    if (!(v > 0)) return 0; if (v > 65504) return 0x7BFF;
    uint32_t b; memcpy(&b, &v, 4); int e = (int)((b >> 23) & 255) - 112; uint32_t m = b & 0x7FFFFF;
    if (e <= 0) { if (e < -10) return 0; m |= 0x800000; int s = 14 - e; return (uint16_t)((m + (1u << (s - 1))) >> s); }
    return (uint16_t)(((uint32_t)e << 10) + ((m + 0x1000) >> 13));
}

/** How a photo is developed. Every number can be changed later: the file itself never is. */
struct Look {
    float ev = 0;                 // stops
    float mul[3] = {1, 1, 1};     // white balance, camera channels, green = 1
    float curve[65] = {};         // output 0..1 for linear light at stops -12 .. +4 around white, a quarter stop apart
    float sat = 1;                // color strength
    float recover = 1;            // rebuild clipped channels, 0..1
    float calm = 0;               // color noise, 0..1
};

class Raw {
public:
    std::unique_ptr<LibRaw> lib{new LibRaw}; int w = 0, h = 0, flip = 0; float asShot[3] = {1, 1, 1}, daylight[3] = {1, 1, 1}, cam[3][3] = {}, camXyz[3][3] = {}; float iso = 0; int bits = 0, packing = 0; std::string error, model;
    /** Demosaiced camera light, balanced as shot, 65535 = scale. */
    std::vector<uint16_t> own; uint16_t *rgb = nullptr; int rw = 0, rh = 0; float scale = 1;

    bool open(const char *path) {
        auto &p = lib->imgdata.params; p.use_camera_wb = 1;
        int e = lib->open_file(path); if (e) { error = libraw_strerror(e); return false; }
        auto &d = lib->imgdata; w = d.sizes.width; h = d.sizes.height; flip = d.sizes.flip; iso = d.other.iso_speed; bits = d.color.raw_bps; packing = d.makernotes.nikon.NEFCompression; model = std::string(d.idata.make) + " " + d.idata.model;
        float *c = d.color.cam_mul; bool ok = c[0] > 0 && c[1] > 0 && c[2] > 0; const float *q = ok ? c : d.color.pre_mul; for (int i = 0; i < 3; i++) asShot[i] = q[i] / q[1];
        for (int i = 0; i < 3; i++) { daylight[i] = d.color.pre_mul[i] / d.color.pre_mul[1]; for (int j = 0; j < 3; j++) { cam[i][j] = d.color.rgb_cam[i][j]; camXyz[i][j] = d.color.cam_xyz[i][j]; } }
        return true;
    }

    bool unpack() { int e = lib->unpack(); if (e) { error = libraw_strerror(e); return false; }
        if (!lib->imgdata.rawdata.raw_image) { error = "this kind of RAW file is not read yet"; return false; } return true; }

    /** The camera's own small JPEG. */
    bool thumb(std::vector<uint8_t> &o) { if (lib->unpack_thumb() || lib->imgdata.thumbnail.tformat != LIBRAW_THUMBNAIL_JPEG) return false;
        auto &t = lib->imgdata.thumbnail; o.assign((uint8_t *)t.thumb, (uint8_t *)t.thumb + t.tlength); return true; }

    size_t need(bool small) const { return size_t(small ? w / 2 : w) * (small ? h / 2 : h) * 3 * 2; }

    /** Bayer to full color. [small] averages each group of four: instant, for the first look. [room] is memory of need() bytes, or null. */
    bool mosaic(bool small, uint16_t *room, const std::function<bool(float)> &tell) {
        auto &d = lib->imgdata; const uint16_t *raw = d.rawdata.raw_image; const int pitch = d.sizes.raw_pitch / 2, top = d.sizes.top_margin, left = d.sizes.left_margin;
        if (d.idata.filters == 9 || d.idata.filters < 1000 || d.idata.colors != 3) { error = "this sensor pattern is not read yet"; return false; }
        float black[4]; for (int c = 0; c < 4; c++) black[c] = d.color.black + d.color.cblack[c]; const int bw = d.color.cblack[4], bh = d.color.cblack[5];
        const float white = d.color.maximum; float m[4] = {asShot[0], 1, asShot[2], 1}; const float most = std::max(1.f, std::max(m[0], m[2]));
        for (int c = 0; c < 4; c++) m[c] *= 65535.f / ((white - black[c]) * most);
        scale = 65535.f / most;   // one = where the first channel clips
        rw = small ? w / 2 : w; rh = small ? h / 2 : h; if (room) rgb = room; else { own.resize(size_t(rw) * rh * 3); rgb = own.data(); }
        auto light = [&](int y, int x) { int c = lib->COLOR(y, x); float b = black[c]; if (bw && bh) b += d.color.cblack[6 + (y % bw) * bh + x % bh]; return std::clamp((raw[(y + top) * pitch + x + left] - b) * m[c], 0.f, 65535.f); };
        std::atomic<bool> stop{false}, bad{false}; std::atomic<int> done{0};
        if (small) { parallel(rh / 32 + 1, [&](int k) { for (int y = k * 32; y < std::min(rh, k * 32 + 32); y++) for (int x = 0; x < rw; x++) { float s[4] = {}; int n[4] = {}; for (int j = 0; j < 2; j++) for (int i = 0; i < 2; i++) { int c = lib->COLOR(y * 2 + j, x * 2 + i) % 4; if (c == 3) c = 1; s[c] += light(y * 2 + j, x * 2 + i); n[c]++; }
                    for (int c = 0; c < 3; c++) rgb[(size_t(y) * rw + x) * 3 + c] = (uint16_t)(s[c] / std::max(1, n[c]) + .5f); } }); return true; }
        const int rows = 256, lap = 24, all = (h + rows - 1) / rows;
        parallel(all, [&](int k) {
            if (stop || bad) return;
            int y0 = std::max(0, k * rows - lap) & ~1, y1 = std::min(h, (k + 1) * rows + lap), n = y1 - y0; std::vector<uint16_t> cfa(size_t(w) * n);
            for (int y = y0; y < y1; y++) for (int x = 0; x < w; x++) cfa[size_t(y - y0) * w + x] = (uint16_t)(light(y, x) + .5f);
            int a = lib->COLOR(0, 0), b = lib->COLOR(0, 1); int pat = a == 0 ? LIBRAW_OPENBAYER_RGGB : a == 2 ? LIBRAW_OPENBAYER_BGGR : b == 0 ? LIBRAW_OPENBAYER_GRBG : LIBRAW_OPENBAYER_GBRG;
            LibRaw r; auto &p = r.imgdata.params; p.output_bps = 16; p.gamm[0] = p.gamm[1] = 1; p.no_auto_bright = 1; p.user_mul[0] = p.user_mul[1] = p.user_mul[2] = p.user_mul[3] = 1; p.output_color = 0; p.user_qual = 11; p.user_sat = 65535; p.user_black = 0; p.highlight = 1;
            int e = r.open_bayer((unsigned char *)cfa.data(), cfa.size() * 2, w, n, 0, 0, 0, 0, 0, pat, 0, 0, 0); if (!e) e = r.unpack(); std::vector<uint16_t>().swap(cfa); if (!e) e = r.dcraw_process();
            if (e || r.imgdata.sizes.width != w || r.imgdata.sizes.height != n) { bad = true; return; }
            for (int y = k * rows; y < std::min(h, (k + 1) * rows); y++) { uint16_t *o = rgb + size_t(y) * w * 3; ushort(*i)[4] = r.imgdata.image + size_t(y - y0) * w; for (int x = 0; x < w; x++) for (int c = 0; c < 3; c++) o[x * 3 + c] = i[x][c]; }
            if (tell && !tell(++done / (float)all)) stop = true;
        });
        if (bad) error = "the colors could not be worked out"; return !bad && !stop;
    }

    // ---- light to picture ----

    /** Color around burnt spots, measured on a coarse grid: how much red and blue go with green where nothing is clipped. */
    struct Around { int w = 0, h = 0, cell = 1; std::vector<float> r, b; } around;

    void measure() {
        const int cell = std::max(4, std::max(rw, rh) / 256); auto &a = around; a.cell = cell; a.w = (rw + cell - 1) / cell; a.h = (rh + cell - 1) / cell; const int n = a.w * a.h; std::vector<float> R(n), B(n), W(n);
        const float clip[3] = {asShot[0] * scale * .97f, scale * .97f, asShot[2] * scale * .97f};
        parallel(a.h, [&](int j) { for (int y = j * cell; y < std::min(rh, (j + 1) * cell); y += 2) for (int x = 0; x < rw; x += 2) { const uint16_t *p = rgb + (size_t(y) * rw + x) * 3; if (p[0] >= clip[0] || p[1] >= clip[1] || p[2] >= clip[2]) continue;
                    float g = p[1] / scale; float t = g * g * g; int i = j * a.w + x / cell; if (p[1] > 0) { R[i] += t * p[0] / p[1]; B[i] += t * p[2] / p[1]; W[i] += t; } } });
        // Spread into places with no answer of their own, near ones first.
        for (int s = 1; s < std::max(a.w, a.h); s *= 2) { auto r = R, b = B, w0 = W; for (int y = 0; y < a.h; y++) for (int x = 0; x < a.w; x++) { float t = 0, u = 0, v = 0; for (int q = -1; q <= 1; q++) for (int k = -1; k <= 1; k++) { int yy = y + q * s, xx = x + k * s; if (yy < 0 || xx < 0 || yy >= a.h || xx >= a.w) continue; int i = yy * a.w + xx; t += w0[i]; u += r[i]; v += b[i]; } int i = y * a.w + x; float f = .12f; W[i] += t * f; R[i] += u * f; B[i] += v * f; } }
        a.r.resize(n); a.b.resize(n); for (int i = 0; i < n; i++) { a.r[i] = W[i] > 1e-9f ? R[i] / W[i] : 1; a.b[i] = W[i] > 1e-9f ? B[i] / W[i] : 1; }
    }

    /** One pixel: camera light in, linear sRGB light out, 1 = white as metered. */
    inline void light(const uint16_t *p, int x, int y, const Look &k, const float g[3], float o[3]) const {
        float v[3] = {p[0] / scale, p[1] / scale, p[2] / scale}; const float c0 = asShot[0], c2 = asShot[2];
        float t0 = smooth(.90f, .985f, v[0] / c0), t1 = smooth(.90f, .985f, v[1]), t2 = smooth(.90f, .985f, v[2] / c2);
        if (k.recover > 0 && (t0 > 0 || t1 > 0 || t2 > 0)) {
            auto &a = around; float fx = std::clamp((x + .5f) / a.cell - .5f, 0.f, a.w - 1.f), fy = std::clamp((y + .5f) / a.cell - .5f, 0.f, a.h - 1.f); int ix = (int)fx, iy = (int)fy, jx = std::min(ix + 1, a.w - 1), jy = std::min(iy + 1, a.h - 1); float dx = fx - ix, dy = fy - iy;
            auto at = [&](const std::vector<float> &m) { return (m[iy * a.w + ix] * (1 - dx) + m[iy * a.w + jx] * dx) * (1 - dy) + (m[jy * a.w + ix] * (1 - dx) + m[jy * a.w + jx] * dx) * dy; };
            float rg = std::max(.05f, at(a.r)), bg = std::max(.05f, at(a.b));
            // The brightness each channel would mean on its own, trusted as far as it is not clipped.
            float w0 = 1 - t0, w1 = 1 - t1, w2 = 1 - t2, s = w0 + w1 + w2, y0 = v[0] / rg, y1 = v[1], y2 = v[2] / bg, lum = s > 1e-3f ? (y0 * w0 + y1 * w1 + y2 * w2) / s : 0, top = std::max(y0, std::max(y1, y2));
            float all = 1 - std::min(1.f, s); lum = lum * (1 - all) + top * all;
            float n[3] = {std::max(v[0], lum * rg), std::max(v[1], lum), std::max(v[2], lum * bg)}; float t[3] = {t0, t1, t2};
            for (int i = 0; i < 3; i++) v[i] += (n[i] - v[i]) * t[i] * k.recover;
            // Where nothing is left to go by, white stays white.
            float m = std::max(v[0], std::max(v[1], v[2])), f = all * all; for (int i = 0; i < 3; i++) v[i] += (m - v[i]) * f;
        }
        for (int i = 0; i < 3; i++) v[i] *= g[i];
        for (int i = 0; i < 3; i++) o[i] = cam[i][0] * v[0] + cam[i][1] * v[1] + cam[i][2] * v[2];
        float Y = .2126f * o[0] + .7152f * o[1] + .0722f * o[2]; if (Y <= 0) { o[0] = o[1] = o[2] = std::max(0.f, Y); return; }
        if (k.sat != 1) for (int i = 0; i < 3; i++) o[i] = Y + (o[i] - Y) * k.sat;
        // Colors no screen can show move toward gray of the same brightness, not into a wrong hue.
        float lo = std::min(o[0], std::min(o[1], o[2])); if (lo < 0) { float s = Y / (Y - lo); for (int i = 0; i < 3; i++) o[i] = Y + (o[i] - Y) * s; }
    }

    static inline float bend(const float c[65], float v) { if (v <= 0) return 0; float s = (std::log2(v) + 12) * 4; if (s <= 0) return c[0] * v * 4096; if (s >= 64) return c[64]; int i = (int)s; float f = s - i; return c[i] + (c[i + 1] - c[i]) * f; }

    void gains(const Look &k, float g[3]) const { float e = std::exp2(k.ev); for (int i = 0; i < 3; i++) g[i] = e * k.mul[i] / asShot[i]; }

    static inline void tone(const Look &k, float o[3]) {
        // The curve goes on the brightest and darkest channel; the one between keeps its place, so hues hold.
        int a = 0, b = 1, c = 2; if (o[a] < o[b]) std::swap(a, b); if (o[b] < o[c]) std::swap(b, c); if (o[a] < o[b]) std::swap(a, b);
        float hi = o[a], mid = o[b], lo = o[c], H = bend(k.curve, hi), L = bend(k.curve, lo); o[a] = H; o[c] = L; o[b] = hi - lo > 1e-9f ? L + (H - L) * (mid - lo) / (hi - lo) : H;
    }

    /** Size after turning the photo upright. */
    void upright(int &W, int &H) const { if (flip == 5 || flip == 6) { W = rh; H = rw; } else { W = rw; H = rh; } }

    /** Upright rows y0..y1 as half floats, 4 a pixel, [line] shorts apart. */
    void develop(const Look &k, int y0, int y1, uint16_t *out, size_t line) const {
        float g[3]; gains(k, g); int W, H; upright(W, H);
        std::vector<float> row(size_t(W) * 3); const int R = k.calm > 0 ? std::max(1, (int)(k.calm * 5 + .5f)) : 0;
        auto src = [&](int x, int y, int &sx, int &sy) { switch (flip) { case 3: sx = rw - 1 - x; sy = rh - 1 - y; break; case 5: sx = rw - 1 - y; sy = x; break; case 6: sx = y; sy = rh - 1 - x; break; default: sx = x; sy = y; } };
        for (int y = y0; y < y1; y++) {
            uint16_t *o = out + size_t(y - y0) * line;
            for (int x = 0; x < W; x++) { int sx, sy; src(x, y, sx, sy); const uint16_t *p = rgb + (size_t(sy) * rw + sx) * 3; uint16_t q[3];
                if (R) { quiet(sx, sy, R, k.calm, q); p = q; }
                float v[3]; light(p, sx, sy, k, g, v); tone(k, v); for (int c = 0; c < 3; c++) o[x * 4 + c] = half(std::clamp(v[c], 0.f, 1.f)); o[x * 4 + 3] = 0x3C00; }
        }
    }

    /** Color noise: red and blue against green, averaged over neighbors that look alike. Brightness is not touched. */
    inline void quiet(int x, int y, int R, float s, uint16_t q[3]) const {
        const uint16_t *p = rgb + (size_t(y) * rw + x) * 3; float g = p[1], dr = 0, db = 0, w = 0; const float n = 1.f / (s * (900 + 26 * std::sqrt(g + 1)) + 1);
        for (int j = -R; j <= R; j++) for (int i = -R; i <= R; i++) { int xx = std::clamp(x + i * 2, 0, rw - 1), yy = std::clamp(y + j * 2, 0, rh - 1); const uint16_t *t = rgb + (size_t(yy) * rw + xx) * 3; float d = (t[1] - g) * n; float u = 1 / (1 + d * d); dr += u * ((float)t[0] - t[1]); db += u * ((float)t[2] - t[1]); w += u; }
        q[1] = p[1]; q[0] = (uint16_t)std::clamp(g + dr / w, 0.f, 65535.f); q[2] = (uint16_t)std::clamp(g + db / w, 0.f, 65535.f);
    }

    /** A sound curve for a photo with nothing to compare with: sRGB, a little contrast, a soft shoulder. */
    static void plain(Look &k, float top = 1) {
        for (int i = 0; i < 65; i++) { double x = std::exp2(i / 4. - 12) * 1.35, v = x <= .0031308 ? 12.92 * x : 1.055 * std::pow(x, 1 / 2.4) - .055; v = v < 1 ? v + .10 * v * (1 - v) * (2 * v - .75) : v; k.curve[i] = (float)v; }
        shoulder(k, top); k.sat = 1.12f;
    }

    /** Let the lightest tones bend toward white instead of hitting it, up to the brightest light there is. */
    static void shoulder(Look &k, float top) {
        const float knee = .88f; int i = 0; while (i < 64 && k.curve[i] < knee) i++; if (i >= 64 || i == 0) return;
        float s0 = i - 1 + (knee - k.curve[i - 1]) / std::max(1e-5f, k.curve[i] - k.curve[i - 1]), s1 = std::clamp((std::log2(std::max(1.02f, top)) + 12) * 4, s0 + 1.5f, 64.f), slope = std::max(.004f, k.curve[i] - k.curve[i - 1]), p = std::max(1.f, slope * (s1 - s0) / (1 - knee));
        for (; i < 65; i++) { float t = std::min(1.f, (i - s0) / (s1 - s0)); k.curve[i] = knee + (1 - knee) * (1 - std::pow(1 - t, p)); }
    }

    /** Brightest light in the photo, burnt channels rebuilt; 1 = where the meter's white is. */
    float brightest(const Look &k0) const { Look k = k0; float g[3]; gains(k, g); std::vector<float> v; int st = std::max(1, std::max(rw, rh) / 700); for (int y = st / 2; y < rh; y += st) for (int x = st / 2; x < rw; x += st) { float o[3]; light(rgb + (size_t(y) * rw + x) * 3, x, y, k, g, o); v.push_back(std::max(o[0], std::max(o[1], o[2]))); }
        size_t q = v.size() - 1 - v.size() / 2000; std::nth_element(v.begin(), v.begin() + q, v.end()); return v[q]; }

    /**
     * Start from what the camera showed: the curve and the color strength
     * that take this photo's light to the tones of its own small JPEG. Only
     * the start is copied; the light above the camera's white stays usable.
     */
    void match(const uint32_t *jpg, int tw, int th, Look &k) const {
        float g[3]; gains(k, g); k.sat = 1; const int st = std::max(1, std::max(rw, rh) / 600); std::vector<float> a, b; std::vector<float> px; float top = brightest(k);
        for (int y = st / 2; y < rh; y += st) for (int x = st / 2; x < rw; x += st) { float o[3]; light(rgb + (size_t(y) * rw + x) * 3, x, y, k, g, o); px.insert(px.end(), o, o + 3); a.push_back(.2126f * o[0] + .7152f * o[1] + .0722f * o[2]); }
        double want = 0; int cnt = 0; const int s2 = std::max(1, std::max(tw, th) / 600);
        auto lin = [](float v) { return v <= .04045f ? v / 12.92f : std::pow((v + .055f) / 1.055f, 2.4f); }; auto gam = [](float v) { return v <= .0031308f ? v * 12.92f : 1.055f * std::pow(v, 1 / 2.4f) - .055f; };
        for (int y = s2 / 2; y < th; y += s2) for (int x = s2 / 2; x < tw; x += s2) { uint32_t p = jpg[size_t(y) * tw + x]; float r = ((p >> 16) & 255) / 255.f, e = ((p >> 8) & 255) / 255.f, l = (p & 255) / 255.f; b.push_back(gam(.2126f * lin(r) + .7152f * lin(e) + .0722f * lin(l))); float hi = std::max(r, std::max(e, l)), lo = std::min(r, std::min(e, l)); if (hi > .12f && hi < .97f) { want += hi - lo; cnt++; } }
        std::sort(a.begin(), a.end()); std::sort(b.begin(), b.end()); Look d; plain(d, 1); 
        // Matching ranks give points of the curve, gathered on its own grid.
        std::vector<float> sum(65), n(65); const int Q = 1500; for (int i = 0; i < Q; i++) { float q = (i + .5f) / Q; float x = a[(size_t)(q * a.size())], y = b[(size_t)(q * b.size())]; if (x <= 0 || y > .985f) continue; float s = (std::log2(x) + 12) * 4; if (s < 0 || s > 64) continue; int j = (int)(s + .5f); sum[j] += y; n[j]++; }
        int lo = -1, hi = -1; for (int i = 0; i < 65; i++) if (n[i] >= 3) { sum[i] /= n[i]; if (lo < 0) lo = i; hi = i; } else n[i] = 0;
        if (lo < 0 || hi - lo < 8) { plain(k, top); return; }
        for (int i = lo, last = lo; i <= hi; i++) if (n[i]) { for (int j = last + 1; j < i; j++) sum[j] = sum[last] + (sum[i] - sum[last]) * (j - last) / (i - last); last = i; }
        for (int i = lo - 1; i >= 0; i--) sum[i] = sum[lo] * d.curve[i] / std::max(1e-6f, d.curve[lo]);
        for (int i = hi + 1; i < 65; i++) sum[i] = std::min(1.f, sum[i - 1] + std::max(.012f, d.curve[i] - d.curve[i - 1]));
        for (int r = 0; r < 3; r++) { auto c = sum; for (int i = 1; i < 64; i++) sum[i] = (c[i - 1] + 2 * c[i] + c[i + 1]) / 4; }
        for (int i = 1; i < 65; i++) sum[i] = std::max(sum[i], sum[i - 1] + 1e-5f); for (int i = 0; i < 65; i++) k.curve[i] = sum[i];
        shoulder(k, std::max(1.f, top));
        if (cnt > 200) { want /= cnt; float best = 1, off = 1e9; for (float t = .85f; t <= 1.6f; t += .05f) { double c = 0; int m = 0; for (size_t i = 0; i < px.size(); i += 3) { float o[3] = {px[i], px[i + 1], px[i + 2]}, Y = .2126f * o[0] + .7152f * o[1] + .0722f * o[2]; for (float &v : o) v = std::max(0.f, Y + (v - Y) * t); tone(k, o); float H = std::max(o[0], std::max(o[1], o[2])), L = std::min(o[0], std::min(o[1], o[2])); if (H > .12f && H < .97f) { c += H - L; m++; } } float e = std::fabs((float)(c / std::max(1, m) - want)); if (e < off) { off = e; best = t; } } k.sat = best; }
    }

    // ---- white balance in kelvin ----

    /** Camera multipliers for light of [kelvin], and [tint] toward green (-) or magenta (+). */
    void balance(float kelvin, float tint, float m[3]) const {
        double t = kelvin, x = t <= 4000 ? -.2661239e9 / (t * t * t) - .2343589e6 / (t * t) + .8776956e3 / t + .179910 : t <= 7000 ? -4.6070e9 / (t * t * t) + 2.9678e6 / (t * t) + .09911e3 / t + .244063 : -2.0064e9 / (t * t * t) + 1.9018e6 / (t * t) + .24748e3 / t + .237040;
        double y = t <= 4000 ? (t <= 2222 ? -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - .20219683 : -.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - .16748867) : -3 * x * x + 2.87 * x - .275;
        double u = 4 * x / (-2 * x + 12 * y + 3), v = 6 * y / (-2 * x + 12 * y + 3); v -= tint / 3000.; x = 3 * u / (2 * u - 8 * v + 4); y = 2 * v / (2 * u - 8 * v + 4);
        double X = x / y, Z = (1 - x - y) / y, c[3]; for (int i = 0; i < 3; i++) c[i] = std::max(1e-4, camXyz[i][0] * X + camXyz[i][1] + camXyz[i][2] * Z); for (int i = 0; i < 3; i++) m[i] = (float)(c[1] / c[i]);
    }

    /** The kelvin and tint nearest to a pair of multipliers. */
    void kelvin(const float m[3], float &k, float &tint) const { double best = 1e9; k = 5500; tint = 0; float step = 1.03f; for (float a = 2000; a < 25000; a *= step) for (float t = -150; t <= 150; t += 5) { float q[3]; balance(a, t, q); double d = std::pow(std::log(q[0] / m[0]), 2) + std::pow(std::log(q[2] / m[2]), 2); if (d < best) { best = d; k = a; tint = t; } } }
};

} // namespace candor
