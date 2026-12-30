#include "omniink_core.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <functional>
#include <vector>

#if defined(__AVX512F__)
#include <immintrin.h>
#endif

namespace {

constexpr float kPi = 3.14159265358979323846f;

struct Complex {
    float re;
    float im;
};

struct FftTables {
    Complex tw_fwd[64];
    Complex tw_inv[64];
    float win16[16 * 16];
    float win32[32 * 32];
    float win64[64 * 64];
    int bitrev64[64];

    FftTables() {
        for (int len = 2; len <= 64; len <<= 1) {
            const int half = len >> 1;
            for (int k = 0; k < half; ++k) {
                const float ang = 2.0f * kPi * static_cast<float>(k) / static_cast<float>(len);
                const float c = std::cos(ang);
                const float s = std::sin(ang);
                tw_fwd[half + k] = {c, -s};
                tw_inv[half + k] = {c, s};
            }
        }
        for (int i = 0; i < 64; ++i) {
            int r = 0;
            for (int b = 0; b < 6; ++b) {
                if (i & (1 << b)) r |= 1 << (5 - b);
            }
            bitrev64[i] = r;
        }
        auto fill_hann = [](float* dst, int n) {
            std::vector<float> w1(n);
            for (int i = 0; i < n; ++i) {
                w1[i] = 0.5f * (1.0f - std::cos(2.0f * kPi * (static_cast<float>(i) + 0.5f) / static_cast<float>(n)));
            }
            for (int y = 0; y < n; ++y) {
                for (int x = 0; x < n; ++x) {
                    dst[y * n + x] = w1[y] * w1[x];
                }
            }
        };
        fill_hann(win16, 16);
        fill_hann(win32, 32);
        fill_hann(win64, 64);
    }
};

struct BraggScratch {
    std::vector<float> luma;
    std::vector<float> filtered;
    std::vector<float> bg;
    std::vector<float> contrast;
    std::vector<uint8_t> core_mask;
    std::vector<uint8_t> safe_mask;
    std::vector<float> tmp;
    std::vector<float> env;
    std::vector<float> v_pref;
    std::vector<float> v_suff;
    std::vector<float> col_sum;
    std::vector<float> row_in;
    std::vector<float> pref;
    std::vector<float> suff;
    std::vector<float> accum;
    std::vector<float> weight_sum;
    std::vector<uint8_t> visited;
    std::vector<int> queue;
};

BraggScratch& get_bragg_scratch() {
    thread_local BraggScratch s;
    return s;
}
const FftTables& get_tables() {
    static const FftTables tables;
    return tables;
}

void fft_1d(Complex* data, int n, bool inverse) {
    int j = 0;
    for (int i = 1; i < n; ++i) {
        int bit = n >> 1;
        while (j & bit) {
            j ^= bit;
            bit >>= 1;
        }
        j ^= bit;
        if (i < j) std::swap(data[i], data[j]);
    }

    const Complex* tw_all = inverse ? get_tables().tw_inv : get_tables().tw_fwd;
    for (int len = 2; len <= n; len <<= 1) {
        const int half = len >> 1;
        const Complex* tw = tw_all + half;
        for (int i = 0; i < n; i += len) {
            for (int k = 0; k < half; ++k) {
                const Complex u = data[i + k];
                const Complex t = data[i + k + half];
                const Complex w = tw[k];
                const float v_re = t.re * w.re - t.im * w.im;
                const float v_im = t.re * w.im + t.im * w.re;
                data[i + k] = {u.re + v_re, u.im + v_im};
                data[i + k + half] = {u.re - v_re, u.im - v_im};
            }
        }
    }

    if (inverse) {
        const float inv_n = 1.0f / static_cast<float>(n);
        for (int i = 0; i < n; ++i) {
            data[i].re *= inv_n;
            data[i].im *= inv_n;
        }
    }
}

void fft_2d(Complex* buf, int n, bool inverse, Complex* col_scratch) {
    for (int y = 0; y < n; ++y) {
        fft_1d(buf + y * n, n, inverse);
    }
    for (int x = 0; x < n; ++x) {
        for (int y = 0; y < n; ++y) {
            col_scratch[y] = buf[y * n + x];
        }
        fft_1d(col_scratch, n, inverse);
        for (int y = 0; y < n; ++y) {
            buf[y * n + x] = col_scratch[y];
        }
    }
}

// Ultra-fast 64x64 2D FFT in SoA layout (re[64*64], im[64*64]) with AVX-512 column butterflies
void fft_2d_64_soa(float* re, float* im, bool inverse) {
    const auto& tbl = get_tables();
    const Complex* tw_all = inverse ? tbl.tw_inv : tbl.tw_fwd;

    // 1. Row 1D FFTs
    for (int y = 0; y < 64; ++y) {
        float* r = re + y * 64;
        float* m = im + y * 64;
        for (int i = 0; i < 64; ++i) {
            const int j = tbl.bitrev64[i];
            if (i < j) {
                std::swap(r[i], r[j]);
                std::swap(m[i], m[j]);
            }
        }
        for (int len = 2; len <= 64; len <<= 1) {
            const int half = len >> 1;
            const Complex* tw = tw_all + half;
            for (int i = 0; i < 64; i += len) {
                for (int k = 0; k < half; ++k) {
                    const float ur = r[i + k], ui = m[i + k];
                    const float tr = r[i + k + half], ti = m[i + k + half];
                    const float wr = tw[k].re, wi = tw[k].im;
                    const float vr = tr * wr - ti * wi;
                    const float vi = tr * wi + ti * wr;
                    r[i + k] = ur + vr;
                    m[i + k] = ui + vi;
                    r[i + k + half] = ur - vr;
                    m[i + k + half] = ui - vi;
                }
            }
        }
    }

    // 2. Column 1D FFTs (64 columns in parallel, zero transpose!)
    for (int i = 0; i < 64; ++i) {
        const int j = tbl.bitrev64[i];
        if (i < j) {
            float* ri = re + i * 64;
            float* rj = re + j * 64;
            float* mi = im + i * 64;
            float* mj = im + j * 64;
            for (int x = 0; x < 64; ++x) {
                std::swap(ri[x], rj[x]);
                std::swap(mi[x], mj[x]);
            }
        }
    }
    for (int len = 2; len <= 64; len <<= 1) {
        const int half = len >> 1;
        const Complex* tw = tw_all + half;
        for (int i = 0; i < 64; i += len) {
            for (int k = 0; k < half; ++k) {
                float* r0 = re + (i + k) * 64;
                float* m0 = im + (i + k) * 64;
                float* r1 = re + (i + k + half) * 64;
                float* m1 = im + (i + k + half) * 64;
                const float wr = tw[k].re, wi = tw[k].im;
#if defined(__AVX512F__)
                const __m512 vwr = _mm512_set1_ps(wr);
                const __m512 vwi = _mm512_set1_ps(wi);
                for (int x = 0; x < 64; x += 16) {
                    __m512 ur = _mm512_loadu_ps(r0 + x);
                    __m512 ui = _mm512_loadu_ps(m0 + x);
                    __m512 tr = _mm512_loadu_ps(r1 + x);
                    __m512 ti = _mm512_loadu_ps(m1 + x);
                    __m512 vr = _mm512_fmsub_ps(tr, vwr, _mm512_mul_ps(ti, vwi));
                    __m512 vi = _mm512_fmadd_ps(tr, vwi, _mm512_mul_ps(ti, vwr));
                    _mm512_storeu_ps(r0 + x, _mm512_add_ps(ur, vr));
                    _mm512_storeu_ps(m0 + x, _mm512_add_ps(ui, vi));
                    _mm512_storeu_ps(r1 + x, _mm512_sub_ps(ur, vr));
                    _mm512_storeu_ps(m1 + x, _mm512_sub_ps(ui, vi));
                }
#else
                for (int x = 0; x < 64; ++x) {
                    const float ur = r0[x], ui = m0[x];
                    const float tr = r1[x], ti = m1[x];
                    const float vr = tr * wr - ti * wi;
                    const float vi = tr * wi + ti * wr;
                    r0[x] = ur + vr;
                    m0[x] = ui + vi;
                    r1[x] = ur - vr;
                    m1[x] = ui - vi;
                }
#endif
            }
        }
    }

    if (inverse) {
        const float inv_n2 = 1.0f / 4096.0f;
#if defined(__AVX512F__)
        const __m512 vs = _mm512_set1_ps(inv_n2);
        for (int idx = 0; idx < 4096; idx += 16) {
            _mm512_storeu_ps(re + idx, _mm512_mul_ps(_mm512_loadu_ps(re + idx), vs));
        }
#else
        for (int idx = 0; idx < 4096; ++idx) {
            re[idx] *= inv_n2;
        }
#endif
    }
}

inline float rgb_luma(const uint8_t* p) {
    return static_cast<float>((77u * p[0] + 150u * p[1] + 29u * p[2]) >> 8);
}

int detect_polarity(const float* luma, const uint8_t* mask, int total_px) {
    int hist[16] = {};
    int count = 0;
    for (int i = 0; i < total_px; ++i) {
        if (mask && mask[i] < 128) continue;
        int b = std::clamp(static_cast<int>(luma[i]) >> 4, 0, 15);
        hist[b]++;
        count++;
    }
    if (count == 0) return 0;

    int mode_bin = 0;
    for (int b = 1; b < 16; ++b) {
        if (hist[b] > hist[mode_bin]) mode_bin = b;
    }
    int cum = 0;
    int p55_bin = 15;
    const int target = (count * 55) / 100;
    for (int b = 0; b < 16; ++b) {
        cum += hist[b];
        if (cum >= target) {
            p55_bin = b;
            break;
        }
    }
    return ((mode_bin + 0.5f) * 16.0f < 112.0f && (p55_bin + 0.5f) * 16.0f < 128.0f) ? 1 : 0;
}

struct Subblock {
    int x0;
    int y0;
    float mean;
    float var;
    float quad_u;
    std::vector<float> norm_power;
};

struct BraggPeak {
    float kx;
    float ky;
    float angle_deg;
    float period_px;
    float coherence;
    float score;
};

void eval_global_dft_blocks(const float* blk_win, const int* blk_x0, const int* blk_y0,
                            int num_blocks, int n, float kx, float ky, Complex* out_z) {
    const float wx = 2.0f * kPi * kx / static_cast<float>(n);
    const float wy = 2.0f * kPi * ky / static_cast<float>(n);

    alignas(64) float cx_re[32];
    alignas(64) float cx_im[32];
    float cy_re[32], cy_im[32];
    const float dcx_re = std::cos(wx), dcx_im = -std::sin(wx);
    const float dcy_re = std::cos(wy), dcy_im = -std::sin(wy);

    cx_re[0] = 1.0f;
    cx_im[0] = 0.0f;
    for (int lx = 1; lx < n; ++lx) {
        cx_re[lx] = cx_re[lx - 1] * dcx_re - cx_im[lx - 1] * dcx_im;
        cx_im[lx] = cx_re[lx - 1] * dcx_im + cx_im[lx - 1] * dcx_re;
    }

    cy_re[0] = 1.0f;
    cy_im[0] = 0.0f;
    for (int ly = 1; ly < n; ++ly) {
        cy_re[ly] = cy_re[ly - 1] * dcy_re - cy_im[ly - 1] * dcy_im;
        cy_im[ly] = cy_re[ly - 1] * dcy_im + cy_im[ly - 1] * dcy_re;
    }

    const int n2 = n * n;
    for (int bi = 0; bi < num_blocks; ++bi) {
        const float* bw = blk_win + bi * n2;
        float sum_re = 0.0f;
        float sum_im = 0.0f;
#if defined(__AVX512F__)
        if (n == 32) {
            const __m512 vcxr0 = _mm512_load_ps(cx_re);
            const __m512 vcxi0 = _mm512_load_ps(cx_im);
            const __m512 vcxr1 = _mm512_load_ps(cx_re + 16);
            const __m512 vcxi1 = _mm512_load_ps(cx_im + 16);
            for (int ly = 0; ly < 32; ++ly) {
                const float* row = bw + ly * 32;
                const __m512 v0 = _mm512_loadu_ps(row);
                const __m512 v1 = _mm512_loadu_ps(row + 16);
                const float row_re = _mm512_reduce_add_ps(_mm512_fmadd_ps(v0, vcxr0, _mm512_mul_ps(v1, vcxr1)));
                const float row_im = _mm512_reduce_add_ps(_mm512_fmadd_ps(v0, vcxi0, _mm512_mul_ps(v1, vcxi1)));
                sum_re += row_re * cy_re[ly] - row_im * cy_im[ly];
                sum_im += row_re * cy_im[ly] + row_im * cy_re[ly];
            }
        } else {
            const __m512 vcxr0 = _mm512_load_ps(cx_re);
            const __m512 vcxi0 = _mm512_load_ps(cx_im);
            for (int ly = 0; ly < 16; ++ly) {
                const __m512 v0 = _mm512_loadu_ps(bw + ly * 16);
                const float row_re = _mm512_reduce_add_ps(_mm512_mul_ps(v0, vcxr0));
                const float row_im = _mm512_reduce_add_ps(_mm512_mul_ps(v0, vcxi0));
                sum_re += row_re * cy_re[ly] - row_im * cy_im[ly];
                sum_im += row_re * cy_im[ly] + row_im * cy_re[ly];
            }
        }
#else
        for (int ly = 0; ly < n; ++ly) {
            const float* row = bw + ly * n;
            float row_re = 0.0f;
            float row_im = 0.0f;
            for (int lx = 0; lx < n; ++lx) {
                const float v = row[lx];
                row_re += v * cx_re[lx];
                row_im += v * cx_im[lx];
            }
            sum_re += row_re * cy_re[ly] - row_im * cy_im[ly];
            sum_im += row_re * cy_im[ly] + row_im * cy_re[ly];
        }
#endif
        const float phi = -(wx * static_cast<float>(blk_x0[bi]) + wy * static_cast<float>(blk_y0[bi]));
        const float pr = std::cos(phi);
        const float pi = std::sin(phi);
        out_z[bi] = {sum_re * pr - sum_im * pi, sum_re * pi + sum_im * pr};
    }
}

float quadrant_uniformity(const float* luma, int width, int x0, int y0, int n) {
    const int h = n / 2;
    float q_var[4] = {};
    const float inv_cnt = 1.0f / static_cast<float>(h * h);
    for (int q = 0; q < 4; ++q) {
        const int qx = x0 + (q & 1) * h;
        const int qy = y0 + (q >> 1) * h;
        float sum = 0.0f, sum2 = 0.0f;
        for (int y = 0; y < h; ++y) {
            const float* row = luma + (qy + y) * width + qx;
            for (int x = 0; x < h; ++x) {
                const float v = row[x];
                sum += v;
                sum2 += v * v;
            }
        }
        const float m = sum * inv_cnt;
        q_var[q] = std::max(0.0f, sum2 * inv_cnt - m * m);
    }
    std::sort(q_var, q_var + 4);
    if (q_var[3] < 1e-3f) return 0.0f;
    return std::sqrt(q_var[1] / (q_var[3] + 1e-5f));
}

void sliding_extrema_1d(const float* src, float* dst, int n, int r, bool is_max,
                        std::vector<float>& pref, std::vector<float>& suff) {
    const int w = 2 * r + 1;
    if (n <= w) {
        for (int i = 0; i < n; ++i) {
            float b = src[i];
            int lo = std::max(0, i - r), hi = std::min(n - 1, i + r);
            for (int j = lo; j <= hi; ++j) b = is_max ? std::max(b, src[j]) : std::min(b, src[j]);
            dst[i] = b;
        }
        return;
    }
    pref.resize(n);
    suff.resize(n);
    for (int b0 = 0; b0 < n; b0 += w) {
        const int b1 = std::min(n, b0 + w);
        pref[b0] = src[b0];
        for (int i = b0 + 1; i < b1; ++i) {
            pref[i] = is_max ? std::max(pref[i - 1], src[i]) : std::min(pref[i - 1], src[i]);
        }
        suff[b1 - 1] = src[b1 - 1];
        for (int i = b1 - 2; i >= b0; --i) {
            suff[i] = is_max ? std::max(suff[i + 1], src[i]) : std::min(suff[i + 1], src[i]);
        }
    }
    for (int i = 0; i < n; ++i) {
        const int lo = std::max(0, i - r);
        const int hi = std::min(n - 1, i + r);
        if ((lo / w) == (hi / w)) {
            float b = src[lo];
            for (int j = lo + 1; j <= hi; ++j) b = is_max ? std::max(b, src[j]) : std::min(b, src[j]);
            dst[i] = b;
        } else {
            dst[i] = is_max ? std::max(suff[lo], pref[hi]) : std::min(suff[lo], pref[hi]);
        }
    }
}

void estimate_local_background(const float* img, const uint8_t* mask, int w, int h,
                               int radius, int is_inverted, float global_paper,
                               std::vector<float>& out_bg) {
    const int total = w * h;
    auto& bs = get_bragg_scratch();
    bs.tmp.assign(total, global_paper);
    bs.env.assign(total, global_paper);
    auto& tmp = bs.tmp;
    auto& env = bs.env;
    bs.row_in.resize(w);
    auto& row_in = bs.row_in;
    auto& pref = bs.pref;
    auto& suff = bs.suff;

    const bool want_max = (is_inverted == 0);
    for (int y = 0; y < h; ++y) {
        const int off = y * w;
        for (int x = 0; x < w; ++x) {
            row_in[x] = (!mask || mask[off + x] >= 128) ? img[off + x] : global_paper;
        }
        sliding_extrema_1d(row_in.data(), tmp.data() + off, w, radius, want_max, pref, suff);
    }

    const int win = 2 * radius + 1;
    bs.v_pref.resize(total);
    bs.v_suff.resize(total);
    auto& v_pref = bs.v_pref;
    auto& v_suff = bs.v_suff;
    for (int b0 = 0; b0 < h; b0 += win) {
        const int b1 = std::min(h, b0 + win);
        std::memcpy(v_pref.data() + b0 * w, tmp.data() + b0 * w, static_cast<size_t>(w) * sizeof(float));
        for (int y = b0 + 1; y < b1; ++y) {
            const float* prev = v_pref.data() + (y - 1) * w;
            const float* src = tmp.data() + y * w;
            float* dst = v_pref.data() + y * w;
            if (want_max) {
                for (int x = 0; x < w; ++x) dst[x] = std::max(prev[x], src[x]);
            } else {
                for (int x = 0; x < w; ++x) dst[x] = std::min(prev[x], src[x]);
            }
        }
        std::memcpy(v_suff.data() + (b1 - 1) * w, tmp.data() + (b1 - 1) * w, static_cast<size_t>(w) * sizeof(float));
        for (int y = b1 - 2; y >= b0; --y) {
            const float* nxt = v_suff.data() + (y + 1) * w;
            const float* src = tmp.data() + y * w;
            float* dst = v_suff.data() + y * w;
            if (want_max) {
                for (int x = 0; x < w; ++x) dst[x] = std::max(nxt[x], src[x]);
            } else {
                for (int x = 0; x < w; ++x) dst[x] = std::min(nxt[x], src[x]);
            }
        }
    }
    for (int y = 0; y < h; ++y) {
        const int lo = std::max(0, y - radius);
        const int hi = std::min(h - 1, y + radius);
        float* erow = env.data() + y * w;
        if ((lo / win) == (hi / win)) {
            std::memcpy(erow, tmp.data() + lo * w, static_cast<size_t>(w) * sizeof(float));
            for (int r = lo + 1; r <= hi; ++r) {
                const float* srow = tmp.data() + r * w;
                if (want_max) {
                    for (int x = 0; x < w; ++x) erow[x] = std::max(erow[x], srow[x]);
                } else {
                    for (int x = 0; x < w; ++x) erow[x] = std::min(erow[x], srow[x]);
                }
            }
        } else {
            const float* s_lo = v_suff.data() + lo * w;
            const float* p_hi = v_pref.data() + hi * w;
            if (want_max) {
                for (int x = 0; x < w; ++x) erow[x] = std::max(s_lo[x], p_hi[x]);
            } else {
                for (int x = 0; x < w; ++x) erow[x] = std::min(s_lo[x], p_hi[x]);
            }
        }
    }

    // 3. Separable box smooth (horizontal then row-major vertical via running row-sum!)
    const int sr = std::max(2, radius / 3);
    for (int y = 0; y < h; ++y) {
        const float* erow = env.data() + y * w;
        float* trow = tmp.data() + y * w;
        float sum = 0.0f;
        int cnt = 0;
        for (int x = 0; x < std::min(w, sr); ++x) { sum += erow[x]; cnt++; }
        for (int x = 0; x < w; ++x) {
            if (x + sr < w) { sum += erow[x + sr]; cnt++; }
            if (x - sr - 1 >= 0) { sum -= erow[x - sr - 1]; cnt--; }
            trow[x] = sum / static_cast<float>(cnt);
        }
    }
    out_bg.resize(total);
    bs.col_sum.assign(w, 0.0f);
    auto& col_sum = bs.col_sum;
    int vcnt = 0;
    for (int y = 0; y < std::min(h, sr); ++y) {
        const float* trow = tmp.data() + y * w;
        for (int x = 0; x < w; ++x) col_sum[x] += trow[x];
        vcnt++;
    }
    for (int y = 0; y < h; ++y) {
        if (y + sr < h) {
            const float* add_r = tmp.data() + (y + sr) * w;
            for (int x = 0; x < w; ++x) col_sum[x] += add_r[x];
            vcnt++;
        }
        if (y - sr - 1 >= 0) {
            const float* sub_r = tmp.data() + (y - sr - 1) * w;
            for (int x = 0; x < w; ++x) col_sum[x] -= sub_r[x];
            vcnt--;
        }
        const float inv = 1.0f / static_cast<float>(vcnt);
        float* dst = out_bg.data() + y * w;
        for (int x = 0; x < w; ++x) dst[x] = col_sum[x] * inv;
    }
}

void detect_bragg_peaks(const float* luma, const uint8_t* mask, int w, int h,
                        int inv, float global_paper,
                        std::vector<BraggPeak>& out_peaks, int& out_patch_n) {
    out_peaks.clear();
    out_patch_n = 32;
    if (w < 16 || h < 16) return;

    auto& bs = get_bragg_scratch();
    bs.safe_mask.assign(w * h, 255);
    auto& safe_mask = bs.safe_mask;
    if (mask) {
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                if (x < 2 || x + 2 >= w || y < 2 || y + 2 >= h ||
                    mask[y * w + x] < 128 || mask[y * w + x - 2] < 128 || mask[y * w + x + 2] < 128 ||
                    mask[(y - 2) * w + x] < 128 || mask[(y + 2) * w + x] < 128) {
                    safe_mask[y * w + x] = 0;
                }
            }
        }
    }

    auto collect_blocks = [&](int n) -> std::vector<Subblock> {
        std::vector<Subblock> blocks;
        if (w < n || h < n) return blocks;
        const int min_mask_px = (n * n * 85) / 100;
        for (int y0 = 0; y0 + n <= h; y0 += n) {
            for (int x0 = 0; x0 + n <= w; x0 += n) {
                int inside = 0;
                float sum = 0.0f, sum2 = 0.0f;
                int non_stroke_cnt = 0;
                int non_paper_mid = 0;
                float ns_sum = 0.0f, ns_sum2 = 0.0f;
                for (int ly = 0; ly < n; ++ly) {
                    const int gy = y0 + ly;
                    const uint8_t* mrow = safe_mask.data() + gy * w + x0;
                    const float* lrow = luma + gy * w + x0;
                    for (int lx = 0; lx < n; ++lx) {
                        if (mrow[lx] >= 128) {
                            inside++;
                            const float v = lrow[lx];
                            sum += v;
                            sum2 += v * v;
                            // Exclude solid ink strokes AND their 1-px anti-aliased halo via 3x3 extreme
                            bool near_stroke = false;
                            const int gx = x0 + lx;
                            if (gx > 0 && gx + 1 < w && gy > 0 && gy + 1 < h) {
                                if (inv == 0) {
                                    float mn = v;
                                    for (int dy = -1; dy <= 1; ++dy) {
                                        const float* r = luma + (gy + dy) * w + gx;
                                        mn = std::min({mn, r[-1], r[0], r[1]});
                                    }
                                    if (mn < 80.0f) near_stroke = true;
                                } else {
                                    float mx = v;
                                    for (int dy = -1; dy <= 1; ++dy) {
                                        const float* r = luma + (gy + dy) * w + gx;
                                        mx = std::max({mx, r[-1], r[0], r[1]});
                                    }
                                    if (mx > 175.0f) near_stroke = true;
                                }
                            }
                            if (!near_stroke) {
                                non_stroke_cnt++;
                                ns_sum += v;
                                ns_sum2 += v * v;
                                if (std::abs(v - global_paper) > 16.0f) non_paper_mid++;
                            }
                        }
                    }
                }
                if (inside < min_mask_px) continue;
                const float mean = sum / static_cast<float>(inside);
                const float var = std::max(0.0f, sum2 / static_cast<float>(inside) - mean * mean);
                if (var < 25.0f) continue;
                if (non_stroke_cnt < (inside / 3)) continue; // mostly solid ink, not screentone
                const float ns_mean = ns_sum / static_cast<float>(non_stroke_cnt);
                const float ns_var = std::max(0.0f, ns_sum2 / static_cast<float>(non_stroke_cnt) - ns_mean * ns_mean);
                if (ns_var < 35.0f || non_paper_mid * 100 < non_stroke_cnt * 8) {
                    continue; // flat clean paper once strokes + 1px AA halo are excluded!
                }
                Subblock sb;
                sb.x0 = x0;
                sb.y0 = y0;
                sb.mean = mean;
                sb.var = var;
                sb.quad_u = 1.0f;
                blocks.push_back(std::move(sb));
            }
        }
        return blocks;
    };

    int n = 32;
    std::vector<Subblock> blocks = collect_blocks(32);
    if (blocks.size() < 3) {
        n = 16;
        blocks = collect_blocks(16);
    }
    out_patch_n = n;
    if (blocks.size() < 3) return;

    // Sample up to 6 evenly distributed disjoint active subblocks (satisfies >= 3)
    if (blocks.size() > 6) {
        std::vector<Subblock> sampled;
        sampled.reserve(6);
        for (int i = 0; i < 6; ++i) {
            size_t idx = (static_cast<size_t>(i) * blocks.size()) / 6;
            sampled.push_back(std::move(blocks[idx]));
        }
        blocks.swap(sampled);
    }
    for (auto& sb : blocks) {
        sb.quad_u = quadrant_uniformity(luma, w, sb.x0, sb.y0, n);
    }

    const float* win2d = (n == 32) ? get_tables().win32 : get_tables().win16;
    std::vector<Complex> spec(n * n);
    std::vector<Complex> col_scratch(n);
    const int num_blocks = static_cast<int>(blocks.size());
    std::vector<float> blk_win(static_cast<size_t>(num_blocks) * n * n);
    int blk_x0[6] = {};
    int blk_y0[6] = {};

    for (int bi = 0; bi < num_blocks; ++bi) {
        auto& sb = blocks[bi];
        blk_x0[bi] = sb.x0;
        blk_y0[bi] = sb.y0;
        float* dst_bw = blk_win.data() + static_cast<size_t>(bi) * n * n;
        for (int ly = 0; ly < n; ++ly) {
            const uint8_t* mrow = safe_mask.data() + (sb.y0 + ly) * w + sb.x0;
            const float* lrow = luma + (sb.y0 + ly) * w + sb.x0;
            const float* wrow = win2d + ly * n;
            float* bw_row = dst_bw + ly * n;
            for (int lx = 0; lx < n; ++lx) {
                const float raw_v = (lrow[lx] - sb.mean) * wrow[lx];
                bw_row[lx] = raw_v;
                const float v = (mrow[lx] >= 128) ? raw_v : 0.0f;
                spec[ly * n + lx] = {v, 0.0f};
            }
        }
        fft_2d(spec.data(), n, false, col_scratch.data());

        sb.norm_power.assign(n * n, 0.0f);
        float total_ac = 1e-6f;
        for (int idx = 1; idx < n * n; ++idx) {
            const float p = spec[idx].re * spec[idx].re + spec[idx].im * spec[idx].im;
            sb.norm_power[idx] = p;
            total_ac += p;
        }
        const float inv_ac = 1.0f / total_ac;
        for (int idx = 1; idx < n * n; ++idx) {
            sb.norm_power[idx] *= inv_ac;
        }
    }

    const float r_min = static_cast<float>(n) / 10.5f;
    const float r_max = static_cast<float>(n) / 2.3f;
    const int half_n = n / 2;

    struct BinCand {
        int u_signed;
        int v_signed;
        float score;
    };
    std::vector<BinCand> candidates;

    for (int v = 0; v <= half_n; ++v) {
        for (int u = -half_n + 1; u < half_n; ++u) {
            if (v == 0 && u <= 0) continue;
            if (v == half_n && u < 0) continue;
            const float r = std::sqrt(static_cast<float>(u * u + v * v));
            if (r < r_min || r > r_max) continue;

            const int uu = (u + n) % n;
            const int vv = (v + n) % n;

            float block_p[6];
            int support = 0;
            for (size_t bi = 0; bi < blocks.size(); ++bi) {
                float p_local = 0.0f;
                for (int dv = -1; dv <= 1; ++dv) {
                    const int nv = (vv + dv + n) % n;
                    for (int du = -1; du <= 1; ++du) {
                        const int nu = (uu + du + n) % n;
                        p_local = std::max(p_local, blocks[bi].norm_power[nv * n + nu]);
                    }
                }
                block_p[bi] = p_local;
                if (p_local >= 0.015f) support++;
            }
            if (support < 3) continue;

            std::sort(block_p, block_p + blocks.size(), std::greater<float>());
            const float p3 = block_p[2];
            if (p3 < 0.015f) continue;

            float center_sum = 0.0f, ring_sum = 0.0f;
            int ring_cnt = 0;
            for (const auto& sb : blocks) {
                center_sum += sb.norm_power[vv * n + uu];
                for (int dv = -2; dv <= 2; ++dv) {
                    for (int du = -2; du <= 2; ++du) {
                        if (std::abs(du) <= 1 && std::abs(dv) <= 1) continue;
                        const int nu = (uu + du + n) % n;
                        const int nv = (vv + dv + n) % n;
                        ring_sum += sb.norm_power[nv * n + nu];
                        ring_cnt++;
                    }
                }
            }
            if (center_sum * static_cast<float>(ring_cnt) < 2.2f * ring_sum * static_cast<float>(blocks.size())) {
                continue;
            }
            candidates.push_back({u, v, p3 * static_cast<float>(support)});
        }
    }

    std::sort(candidates.begin(), candidates.end(),
              [](const BinCand& a, const BinCand& b) { return a.score > b.score; });

    const size_t max_cands = std::min<size_t>(candidates.size(), 12);
    float quad_u_mean = 0.0f;
    for (const auto& sb : blocks) quad_u_mean += sb.quad_u;
    quad_u_mean /= static_cast<float>(num_blocks);

    for (size_t ci = 0; ci < max_cands; ++ci) {
        const auto& cand = candidates[ci];
        bool duplicate = false;
        for (const auto& acc : out_peaks) {
            const float dx = static_cast<float>(cand.u_signed) - acc.kx;
            const float dy = static_cast<float>(cand.v_signed) - acc.ky;
            const float dx2 = static_cast<float>(cand.u_signed) + acc.kx;
            const float dy2 = static_cast<float>(cand.v_signed) + acc.ky;
            if (dx * dx + dy * dy < 3.0f || dx2 * dx2 + dy2 * dy2 < 3.0f) {
                duplicate = true;
                break;
            }
        }
        if (duplicate) continue;

        const int uu = (cand.u_signed + n) % n;
        const int vv = (cand.v_signed + n) % n;
        int best_bi = 0;
        float best_bp = blocks[0].norm_power[vv * n + uu];
        for (int bi = 1; bi < num_blocks; ++bi) {
            if (blocks[bi].norm_power[vv * n + uu] > best_bp) {
                best_bp = blocks[bi].norm_power[vv * n + uu];
                best_bi = bi;
            }
        }

        float init_kx = static_cast<float>(cand.u_signed);
        float init_ky = static_cast<float>(cand.v_signed);
        {
            const auto& sb0 = blocks[best_bi];
            float wsum = 0.0f, dx_w = 0.0f, dy_w = 0.0f;
            for (int dv = -1; dv <= 1; ++dv) {
                for (int du = -1; du <= 1; ++du) {
                    const int nu = (uu + du + n) % n;
                    const int nv = (vv + dv + n) % n;
                    const float pw = sb0.norm_power[nv * n + nu];
                    wsum += pw;
                    dx_w += pw * static_cast<float>(du);
                    dy_w += pw * static_cast<float>(dv);
                }
            }
            if (wsum > 1e-6f) {
                init_kx += dx_w / wsum;
                init_ky += dy_w / wsum;
            }
        }

        auto eval_coh_fast = [&](float kx, float ky) -> float {
            Complex zs[6];
            eval_global_dft_blocks(blk_win.data(), blk_x0, blk_y0, num_blocks, n, kx, ky, zs);
            float sum_re = 0.0f, sum_im = 0.0f, sum_mag = 0.0f;
            for (int i = 0; i < num_blocks; ++i) {
                sum_re += zs[i].re;
                sum_im += zs[i].im;
                sum_mag += std::hypot(zs[i].re, zs[i].im);
            }
            return (sum_mag > 1e-5f) ? (std::hypot(sum_re, sum_im) / sum_mag) : 0.0f;
        };

        float search_kx = init_kx, search_ky = init_ky, best_coh = 0.0f;
        for (int pass = 0; pass < 2; ++pass) {
            const float step = (pass == 0) ? 0.18f : 0.04f;
            const float cx0 = search_kx, cy0 = search_ky;
            for (int dy = -1; dy <= 1; ++dy) {
                for (int dx = -1; dx <= 1; ++dx) {
                    if (pass == 1 && dx == 0 && dy == 0) continue;
                    const float coh = eval_coh_fast(cx0 + dx * step, cy0 + dy * step);
                    if (coh > best_coh) {
                        best_coh = coh;
                        search_kx = cx0 + dx * step;
                        search_ky = cy0 + dy * step;
                    }
                }
            }
        }

        Complex final_zs[6];
        eval_global_dft_blocks(blk_win.data(), blk_x0, blk_y0, num_blocks, n, search_kx, search_ky, final_zs);
        float sum_re = 0.0f, sum_im = 0.0f, sum_mag = 0.0f;
        for (int i = 0; i < num_blocks; ++i) {
            sum_re += final_zs[i].re;
            sum_im += final_zs[i].im;
            sum_mag += std::hypot(final_zs[i].re, final_zs[i].im);
        }
        const float final_coh = (sum_mag > 1e-5f) ? (std::hypot(sum_re, sum_im) / sum_mag) : 0.0f;
        const float ref_ang = std::atan2(sum_im, sum_re);
        int aligned_cnt = 0;
        for (int i = 0; i < num_blocks; ++i) {
            if (std::hypot(final_zs[i].re, final_zs[i].im) < 1e-3f) continue;
            float diff = std::atan2(final_zs[i].im, final_zs[i].re) - ref_ang;
            while (diff > kPi) diff -= 2.0f * kPi;
            while (diff < -kPi) diff += 2.0f * kPi;
            if (std::abs(diff) < 0.65f) aligned_cnt++;
        }
        const float quad_u = quad_u_mean;

        if (final_coh >= 0.72f && aligned_cnt >= 3 && quad_u >= 0.25f) {
            const float r = std::hypot(search_kx, search_ky);
            const float period_px = (r > 1e-4f) ? (static_cast<float>(n) / r) : 0.0f;
            if (period_px >= 2.2f && period_px <= 11.0f) {
                // Verify true spatial periodicity on detrended active blocks:
                // Full-period shift (+P) correlates strongly positive while half-period (+0.5P)
                // anti-correlates (rejects gradients and jittered/fanned radial speedlines).
                const float px_s = period_px * (search_kx / r);
                const float py_s = period_px * (search_ky / r);
                auto sample_bil = [&](float fx, float fy) -> float {
                    const int ix = static_cast<int>(std::floor(fx));
                    const int iy = static_cast<int>(std::floor(fy));
                    if (ix < 0 || ix + 1 >= w || iy < 0 || iy + 1 >= h) return -1.0f;
                    const float ax = fx - static_cast<float>(ix);
                    const float ay = fy - static_cast<float>(iy);
                    const int i00 = iy * w + ix;
                    return (1.0f - ax) * (1.0f - ay) * luma[i00] +
                           ax * (1.0f - ay) * luma[i00 + 1] +
                           (1.0f - ax) * ay * luma[i00 + w] +
                           ax * ay * luma[i00 + w + 1];
                };
                int valid_b = 0, good_b = 0;
                float sum_c1 = 0.0f, sum_ch = 0.0f;
                for (const auto& sb : blocks) {
                    double sx = 0, sy = 0, sv = 0, sxx = 0, syy = 0, sxv = 0, syv = 0;
                    int cnt = 0;
                    for (int ly = 0; ly < n; ++ly) {
                        for (int lx = 0; lx < n; ++lx) {
                            const int idx = (sb.y0 + ly) * w + (sb.x0 + lx);
                            if (mask && mask[idx] < 128) continue;
                            const float v = luma[idx];
                            if ((inv == 0 && v < 80.0f) || (inv == 1 && v > 175.0f)) continue;
                            const float dx = static_cast<float>(lx);
                            const float dy = static_cast<float>(ly);
                            sx += dx; sy += dy; sv += v;
                            sxx += dx * dx; syy += dy * dy;
                            sxv += dx * v; syv += dy * v;
                            cnt++;
                        }
                    }
                    if (cnt < (n * n) / 4) continue;
                    const float mx = static_cast<float>(sx / cnt);
                    const float my = static_cast<float>(sy / cnt);
                    const float mv = static_cast<float>(sv / cnt);
                    const float gx_sl = static_cast<float>((sxv - cnt * mx * mv) / std::max(1.0, sxx - cnt * mx * mx));
                    const float gy_sl = static_cast<float>((syv - cnt * my * mv) / std::max(1.0, syy - cnt * my * my));

                    double num1 = 0, numh = 0, d0 = 0, d1 = 0, dh = 0;
                    const int step_l = (n >= 32) ? 2 : 1;
                    for (int ly = 2; ly < n - 2; ly += step_l) {
                        for (int lx = 2; lx < n - 2; lx += step_l) {
                            const int gxi = sb.x0 + lx, gyi = sb.y0 + ly;
                            const int idx = gyi * w + gxi;
                            if (mask && mask[idx] < 128) continue;
                            const float v0 = luma[idx];
                            if ((inv == 0 && v0 < 80.0f) || (inv == 1 && v0 > 175.0f)) continue;

                            float sgn = 1.0f;
                            float fx1 = static_cast<float>(gxi) + px_s;
                            float fy1 = static_cast<float>(gyi) + py_s;
                            int rx1 = static_cast<int>(std::lround(fx1));
                            int ry1 = static_cast<int>(std::lround(fy1));
                            if (rx1 < 0 || rx1 + 1 >= w || ry1 < 0 || ry1 + 1 >= h ||
                                (mask && mask[ry1 * w + rx1] < 128)) {
                                sgn = -1.0f;
                                fx1 = static_cast<float>(gxi) - px_s;
                                fy1 = static_cast<float>(gyi) - py_s;
                                rx1 = static_cast<int>(std::lround(fx1));
                                ry1 = static_cast<int>(std::lround(fy1));
                                if (rx1 < 0 || rx1 + 1 >= w || ry1 < 0 || ry1 + 1 >= h ||
                                    (mask && mask[ry1 * w + rx1] < 128)) {
                                    continue;
                                }
                            }
                            const float fxh = static_cast<float>(gxi) + 0.5f * sgn * px_s;
                            const float fyh = static_cast<float>(gyi) + 0.5f * sgn * py_s;
                            const float v1 = sample_bil(fx1, fy1);
                            const float vh = sample_bil(fxh, fyh);
                            if (v1 < 0.0f || vh < 0.0f) continue;
                            if ((inv == 0 && (v1 < 80.0f || vh < 80.0f)) ||
                                (inv == 1 && (v1 > 175.0f || vh > 175.0f))) {
                                continue;
                            }
                            const float dv0 = v0 - (mv + gx_sl * (lx - mx) + gy_sl * (ly - my));
                            const float dv1 = v1 - (mv + gx_sl * (lx + sgn * px_s - mx) + gy_sl * (ly + sgn * py_s - my));
                            const float dvh = vh - (mv + gx_sl * (lx + 0.5f * sgn * px_s - mx) + gy_sl * (ly + 0.5f * sgn * py_s - my));
                            d0 += dv0 * dv0; d1 += dv1 * dv1; dh += dvh * dvh;
                            num1 += dv0 * dv1; numh += dv0 * dvh;
                        }
                    }
                    if (d0 > 40.0 && d1 > 40.0 && dh > 40.0) {
                        const float c1 = static_cast<float>(num1 / std::sqrt(d0 * d1));
                        const float ch = static_cast<float>(numh / std::sqrt(d0 * dh));
                        sum_c1 += c1;
                        sum_ch += ch;
                        valid_b++;
                        if (c1 > 0.30f && (c1 - ch) > 0.45f) good_b++;
                    }
                }
                const bool spatial_ok = (valid_b >= 2 &&
                                         (sum_c1 / static_cast<float>(valid_b)) >= 0.35f &&
                                         ((sum_c1 - sum_ch) / static_cast<float>(valid_b)) >= 0.40f &&
                                         good_b * 2 >= valid_b);
                if (!spatial_ok) continue;

                float deg = std::atan2(search_ky, search_kx) * (180.0f / kPi);
                if (deg < 0.0f) deg += 180.0f;
                if (deg >= 180.0f) deg -= 180.0f;
                out_peaks.push_back({search_kx, search_ky, deg, period_px, final_coh, cand.score});
                if (out_peaks.size() >= 2) break;
            }
        }
    }

    // If exactly 1 fundamental peak was found, check its 90-deg orthogonal partner (for 2D square dot screens)
    if (out_peaks.size() == 1) {
        const float okx = -out_peaks[0].ky;
        const float oky = out_peaks[0].kx;
        const int uo = (static_cast<int>(std::lround(okx)) % n + n) % n;
        const int vo = (static_cast<int>(std::lround(oky)) % n + n) % n;
        float p_ortho = 0.0f;
        for (const auto& sb : blocks) {
            for (int dv = -1; dv <= 1; ++dv) {
                for (int du = -1; du <= 1; ++du) {
                    p_ortho = std::max(p_ortho, sb.norm_power[((vo + dv + n) % n) * n + ((uo + du + n) % n)]);
                }
            }
        }
        if (p_ortho >= 0.012f) {
            Complex ozs[6];
            eval_global_dft_blocks(blk_win.data(), blk_x0, blk_y0, num_blocks, n, okx, oky, ozs);
            float sum_re = 0.0f, sum_im = 0.0f, sum_mag = 0.0f;
            for (int i = 0; i < num_blocks; ++i) {
                sum_re += ozs[i].re;
                sum_im += ozs[i].im;
                sum_mag += std::hypot(ozs[i].re, ozs[i].im);
            }
            const float ocoh = (sum_mag > 1e-5f) ? (std::hypot(sum_re, sum_im) / sum_mag) : 0.0f;
            if (ocoh >= 0.65f) {
                float deg = std::atan2(oky, okx) * (180.0f / kPi);
                if (deg < 0.0f) deg += 180.0f;
                if (deg >= 180.0f) deg -= 180.0f;
                out_peaks.push_back({okx, oky, deg, out_peaks[0].period_px, ocoh, p_ortho});
            }
        }
    }
}

void notch_filter_screentone(const float* luma, const uint8_t* mask, int w, int h,
                             float global_paper, const std::vector<BraggPeak>& peaks,
                             int patch_n, std::vector<float>& out_filtered) {
    const int total = w * h;
    out_filtered.assign(total, global_paper);

    constexpr int kTile = 64;
    constexpr int kStride = 54;
    const float scale = static_cast<float>(kTile) / static_cast<float>(patch_n);

    struct Notch {
        float u, v, inv_s2;
    };
    std::vector<Notch> notches;
    auto add_notch = [&](float kx, float ky, float sigma) {
        if (std::hypot(kx, ky) < 3.5f) return;
        if (std::abs(kx) > kTile * 0.52f || std::abs(ky) > kTile * 0.52f) return;
        const float inv_s2 = 1.0f / (2.0f * sigma * sigma);
        notches.push_back({kx, ky, inv_s2});
        notches.push_back({-kx, -ky, inv_s2});
    };

    const int n_fund = std::min(static_cast<int>(peaks.size()), 2);
    for (int i = 0; i < n_fund; ++i) {
        const float kx = peaks[i].kx * scale;
        const float ky = peaks[i].ky * scale;
        add_notch(kx, ky, 1.85f);
        add_notch(2.0f * kx, 2.0f * ky, 1.75f);
        add_notch(3.0f * kx, 3.0f * ky, 1.5f);
    }
    if (n_fund == 2) {
        const float k1x = peaks[0].kx * scale, k1y = peaks[0].ky * scale;
        const float k2x = peaks[1].kx * scale, k2y = peaks[1].ky * scale;
        add_notch(k1x + k2x, k1y + k2y, 1.75f);
        add_notch(k1x - k2x, k1y - k2y, 1.75f);
    }

    std::vector<float> H(kTile * kTile, 1.0f);
    for (const auto& nt : notches) {
        const int uc = static_cast<int>(std::lround(nt.u));
        const int vc = static_cast<int>(std::lround(nt.v));
        for (int dv = -5; dv <= 5; ++dv) {
            const int vs = vc + dv;
            const int v = (vs % kTile + kTile) % kTile;
            for (int du = -5; du <= 5; ++du) {
                const int us = uc + du;
                const int u = (us % kTile + kTile) % kTile;
                if (u == 0 && v == 0) continue;
                const float dfu = static_cast<float>(us) - nt.u;
                const float dfv = static_cast<float>(vs) - nt.v;
                const float d2 = dfu * dfu + dfv * dfv;
                if (d2 < 25.0f) {
                    H[v * kTile + u] *= (1.0f - std::exp(-d2 * nt.inv_s2));
                }
            }
        }
    }

    const float* win2d = get_tables().win64;
    auto& bs = get_bragg_scratch();
    bs.accum.assign(total, 0.0f);
    bs.weight_sum.assign(total, 0.0f);
    auto& accum = bs.accum;
    auto& weight_sum = bs.weight_sum;
    alignas(64) float tile_re[kTile * kTile];
    alignas(64) float tile_im[kTile * kTile];

    for (int y0 = -16; y0 < h; y0 += kStride) {
        for (int x0 = -16; x0 < w; x0 += kStride) {
            float sum = 0.0f;
            int cnt = 0;
            const int gy_lo = std::max(0, y0), gy_hi = std::min(h, y0 + kTile);
            const int gx_lo = std::max(0, x0), gx_hi = std::min(w, x0 + kTile);
            for (int gy = gy_lo; gy < gy_hi; ++gy) {
                const int row_off = gy * w;
                for (int gx = gx_lo; gx < gx_hi; ++gx) {
                    if (!mask || mask[row_off + gx] >= 128) {
                        sum += luma[row_off + gx];
                        cnt++;
                    }
                }
            }
            if (cnt == 0) continue;
            const float tile_mean = sum / static_cast<float>(cnt);

            if (y0 >= 0 && y0 + kTile <= h && x0 >= 0 && x0 + kTile <= w) {
                for (int ly = 0; ly < kTile; ++ly) {
                    const int row_off = (y0 + ly) * w + x0;
                    const float* lrow = luma + row_off;
                    const uint8_t* mrow = mask ? (mask + row_off) : nullptr;
                    float* r_dst = tile_re + ly * kTile;
                    float* i_dst = tile_im + ly * kTile;
                    if (!mrow) {
                        for (int lx = 0; lx < kTile; ++lx) {
                            r_dst[lx] = lrow[lx] - tile_mean;
                            i_dst[lx] = 0.0f;
                        }
                    } else {
                        for (int lx = 0; lx < kTile; ++lx) {
                            r_dst[lx] = (mrow[lx] >= 128) ? (lrow[lx] - tile_mean) : 0.0f;
                            i_dst[lx] = 0.0f;
                        }
                    }
                }
            } else {
                for (int ly = 0; ly < kTile; ++ly) {
                    const int gy = std::clamp(y0 + ly, 0, h - 1);
                    const int row_off = gy * w;
                    float* r_dst = tile_re + ly * kTile;
                    float* i_dst = tile_im + ly * kTile;
                    for (int lx = 0; lx < kTile; ++lx) {
                        const int gx = std::clamp(x0 + lx, 0, w - 1);
                        const float val = (!mask || mask[row_off + gx] >= 128) ? luma[row_off + gx] : tile_mean;
                        r_dst[lx] = val - tile_mean;
                        i_dst[lx] = 0.0f;
                    }
                }
            }

            fft_2d_64_soa(tile_re, tile_im, false);
#if defined(__AVX512F__)
            for (int i = 0; i < 4096; i += 16) {
                __m512 hv = _mm512_loadu_ps(H.data() + i);
                _mm512_store_ps(tile_re + i, _mm512_mul_ps(_mm512_load_ps(tile_re + i), hv));
                _mm512_store_ps(tile_im + i, _mm512_mul_ps(_mm512_load_ps(tile_im + i), hv));
            }
#else
            for (int i = 0; i < 4096; ++i) {
                tile_re[i] *= H[i];
                tile_im[i] *= H[i];
            }
#endif
            fft_2d_64_soa(tile_re, tile_im, true);

            for (int gy = gy_lo; gy < gy_hi; ++gy) {
                const int ly = gy - y0;
                for (int gx = gx_lo; gx < gx_hi; ++gx) {
                    const int idx = gy * w + gx;
                    if (mask && mask[idx] < 128) continue;
                    const int lx = gx - x0;
                    const float wgt = win2d[ly * kTile + lx];
                    accum[idx] += (tile_re[ly * kTile + lx] + tile_mean) * wgt;
                    weight_sum[idx] += wgt;
                }
            }
        }
    }

    for (int i = 0; i < total; ++i) {
        if (mask && mask[i] < 128) {
            out_filtered[i] = luma[i];
        } else if (weight_sum[i] > 1e-5f) {
            out_filtered[i] = std::clamp(accum[i] / weight_sum[i], 0.0f, 255.0f);
        } else {
            out_filtered[i] = luma[i];
        }
    }
}

void gate_text_components(uint8_t* mask, const float* contrast, int w, int h) {
    const int total = w * h;
    auto& bs = get_bragg_scratch();
    bs.visited.assign(total, 0);
    auto& visited = bs.visited;
    auto& queue = bs.queue;
    queue.reserve(512);

    for (int seed = 0; seed < total; ++seed) {
        if (mask[seed] == 0 || visited[seed]) continue;
        queue.clear();
        queue.push_back(seed);
        visited[seed] = 1;
        size_t head = 0;
        float max_c = 0.0f;
        while (head < queue.size()) {
            const int idx = queue[head++];
            const int x = idx % w;
            const int y = idx / w;
            if (contrast[idx] > max_c) max_c = contrast[idx];
            for (int dy = -1; dy <= 1; ++dy) {
                const int ny = y + dy;
                if (ny < 0 || ny >= h) continue;
                for (int dx = -1; dx <= 1; ++dx) {
                    if (dx == 0 && dy == 0) continue;
                    const int nx = x + dx;
                    if (nx < 0 || nx >= w) continue;
                    const int nidx = ny * w + nx;
                    if (mask[nidx] != 0 && !visited[nidx]) {
                        visited[nidx] = 1;
                        queue.push_back(nidx);
                    }
                }
            }
        }
        const int area = static_cast<int>(queue.size());
        if ((area < 4 && max_c < 75.0f) || (area < 7 && max_c < 52.0f)) {
            for (int idx : queue) mask[idx] = 0;
        }
    }
}

} // namespace

extern "C" int32_t omniink_classify_text_and_screentone(
    const OmniImageView* crop,
    const uint8_t* bubble_mask_crop,
    int32_t is_inverted,
    uint8_t* out_text_mask_crop,
    OmniScreentoneInfo* out_info) {

    if (!crop || !crop->data || crop->width <= 0 || crop->height <= 0 ||
        (crop->channels != 3 && crop->channels != 4) || !out_text_mask_crop) {
        return OMNI_STATUS_ERROR;
    }

    const int w = crop->width;
    const int h = crop->height;
    const int ch = crop->channels;
    const int total = w * h;

    std::memset(out_text_mask_crop, 0, total);
    if (out_info) {
        out_info->has_screentone = 0;
        out_info->angle_deg = 0.0f;
        out_info->period_px = 0.0f;
        out_info->bragg_coherence = 0.0f;
    }

    auto& bs = get_bragg_scratch();
    bs.luma.resize(total);
    auto& luma = bs.luma;
    for (int i = 0; i < total; ++i) {
        luma[i] = rgb_luma(crop->data + i * ch);
    }

    const int inv = (is_inverted == 0 || is_inverted == 1)
                        ? is_inverted
                        : detect_polarity(luma.data(), bubble_mask_crop, total);

    int hist256[256] = {};
    int interior_cnt = 0;
    for (int i = 0; i < total; ++i) {
        if (!bubble_mask_crop || bubble_mask_crop[i] >= 128) {
            int bin = std::clamp(static_cast<int>(luma[i]), 0, 255);
            hist256[bin]++;
            interior_cnt++;
        }
    }
    if (interior_cnt == 0) return OMNI_STATUS_OK;

    const int q_target = (inv == 0) ? ((interior_cnt * 80) / 100) : ((interior_cnt * 20) / 100);
    int q_cum = 0;
    float global_paper = inv == 0 ? 245.0f : 24.0f;
    for (int b = 0; b < 256; ++b) {
        q_cum += hist256[b];
        if (q_cum >= q_target) {
            global_paper = static_cast<float>(b);
            break;
        }
    }

    std::vector<BraggPeak> peaks;
    int patch_n = 32;
    detect_bragg_peaks(luma.data(), bubble_mask_crop, w, h, inv, global_paper, peaks, patch_n);

    const bool has_screentone = !peaks.empty();
    if (out_info && has_screentone) {
        out_info->has_screentone = 1;
        out_info->angle_deg = peaks[0].angle_deg;
        out_info->period_px = peaks[0].period_px;
        out_info->bragg_coherence = peaks[0].coherence;
    }

    if (has_screentone) {
        auto& filtered = bs.filtered;
        notch_filter_screentone(luma.data(), bubble_mask_crop, w, h, global_paper, peaks, patch_n, filtered);

        auto& bg = bs.bg;
        bg.assign(total, global_paper);
        {
            const int sr = 12;
            bs.tmp.assign(total, global_paper);
            auto& tmp = bs.tmp;
            const float floor_val = (inv == 0) ? (global_paper * 0.55f) : 0.0f;
            const float ceil_val = (inv == 0) ? 255.0f : (global_paper + (255.0f - global_paper) * 0.45f);
            for (int y = 0; y < h; ++y) {
                const int off = y * w;
                float sum = 0.0f;
                int cnt = 0;
                auto sample_val = [&](int idx) -> float {
                    if (bubble_mask_crop && bubble_mask_crop[idx] < 128) return -1.0f;
                    float v = filtered[idx];
                    if (inv == 0 && v < floor_val) return -1.0f;
                    if (inv == 1 && v > ceil_val) return -1.0f;
                    return v;
                };
                for (int x = 0; x < std::min(w, sr); ++x) {
                    float v = sample_val(off + x);
                    if (v >= 0.0f) { sum += v; cnt++; }
                }
                for (int x = 0; x < w; ++x) {
                    if (x + sr < w) {
                        float v = sample_val(off + x + sr);
                        if (v >= 0.0f) { sum += v; cnt++; }
                    }
                    if (x - sr - 1 >= 0) {
                        float v = sample_val(off + x - sr - 1);
                        if (v >= 0.0f) { sum -= v; cnt--; }
                    }
                    tmp[off + x] = (cnt > 0) ? (sum / static_cast<float>(cnt)) : filtered[off + x];
                }
            }
            bs.col_sum.assign(w, 0.0f);
            auto& col_sum = bs.col_sum;
            int vcnt = 0;
            for (int y = 0; y < std::min(h, sr); ++y) {
                for (int x = 0; x < w; ++x) col_sum[x] += tmp[y * w + x];
                vcnt++;
            }
            for (int y = 0; y < h; ++y) {
                if (y + sr < h) {
                    for (int x = 0; x < w; ++x) col_sum[x] += tmp[(y + sr) * w + x];
                    vcnt++;
                }
                if (y - sr - 1 >= 0) {
                    for (int x = 0; x < w; ++x) col_sum[x] -= tmp[(y - sr - 1) * w + x];
                    vcnt--;
                }
                const float inv_c = 1.0f / static_cast<float>(std::max(1, vcnt));
                for (int x = 0; x < w; ++x) bg[y * w + x] = col_sum[x] * inv_c;
            }
        }

        bs.contrast.assign(total, 0.0f);
        bs.core_mask.assign(total, 0);
        auto& contrast = bs.contrast;
        auto& core_mask = bs.core_mask;
        for (int i = 0; i < total; ++i) {
            if (bubble_mask_crop && bubble_mask_crop[i] < 128) continue;
            const float diff_filt = (inv == 0) ? (bg[i] - filtered[i]) : (filtered[i] - bg[i]);
            const float diff_orig = (inv == 0) ? (bg[i] - luma[i]) : (luma[i] - bg[i]);
            contrast[i] = diff_filt;
            const float tau_core = (inv == 0) ? std::max(36.0f, bg[i] * 0.21f) : std::max(36.0f, (255.0f - bg[i]) * 0.21f);
            if (diff_filt > tau_core && diff_orig > 22.0f) {
                core_mask[i] = 255;
            }
        }

        gate_text_components(core_mask.data(), contrast.data(), w, h);

        std::memcpy(out_text_mask_crop, core_mask.data(), total);
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                const int idx = y * w + x;
                if (core_mask[idx] != 0) continue;
                if (bubble_mask_crop && bubble_mask_crop[idx] < 128) continue;

                bool near_core = false;
                for (int dy = -1; dy <= 1 && !near_core; ++dy) {
                    const int ny = y + dy;
                    if (ny < 0 || ny >= h) continue;
                    for (int dx = -1; dx <= 1; ++dx) {
                        const int nx = x + dx;
                        if (nx < 0 || nx >= w) continue;
                        if (core_mask[ny * w + nx] != 0) {
                            near_core = true;
                            break;
                        }
                    }
                }
                if (!near_core) continue;
                const float diff_filt = (inv == 0) ? (bg[idx] - filtered[idx]) : (filtered[idx] - bg[idx]);
                const float diff_orig = (inv == 0) ? (bg[idx] - luma[idx]) : (luma[idx] - bg[idx]);
                if (diff_filt > 18.0f && diff_orig > 26.0f) {
                    out_text_mask_crop[idx] = 255;
                }
            }
        }
    } else {
        auto& bg = bs.bg;
        estimate_local_background(luma.data(), bubble_mask_crop, w, h, 24, inv, global_paper, bg);

        bs.contrast.assign(total, 0.0f);
        auto& contrast = bs.contrast;
        for (int i = 0; i < total; ++i) {
            if (bubble_mask_crop && bubble_mask_crop[i] < 128) continue;
            const float bg_eff = (inv == 0)
                                     ? std::max(bg[i], global_paper * 0.72f)
                                     : std::min(bg[i], 255.0f - (255.0f - global_paper) * 0.72f);
            const float diff = (inv == 0) ? (bg_eff - luma[i]) : (luma[i] - bg_eff);
            contrast[i] = diff;
            const float tau = (inv == 0) ? std::max(28.0f, bg_eff * 0.16f)
                                         : std::max(28.0f, (255.0f - bg_eff) * 0.16f);
            if (diff > tau) {
                out_text_mask_crop[i] = 255;
            }
        }
        gate_text_components(out_text_mask_crop, contrast.data(), w, h);
    }

    return OMNI_STATUS_OK;
}
