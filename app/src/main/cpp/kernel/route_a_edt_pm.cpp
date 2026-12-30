#include "omniink_core.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <mutex>
#include <thread>
#include <vector>

#if defined(__AVX512F__) && defined(__AVX512BW__)
#include <immintrin.h>
#endif
#if defined(__GLIBC__)
#include <malloc.h>
__attribute__((constructor)) static void omniink_tune_glibc_malloc() {
    mallopt(M_MMAP_THRESHOLD, 16 * 1024 * 1024);
}
#endif

namespace {

constexpr float kPi = 3.14159265358979323846f;
constexpr float kInfDist2 = 1e12f;

void compute_luma_strip(const uint8_t* data, int w, int y0, int y1, int ch, uint8_t* luma) {
    const int start = y0 * w;
    const int end = y1 * w;
    int i = start;
#if defined(__AVX512F__) && defined(__AVX512BW__)
    if (ch == 4) {
        const __m512i vmask = _mm512_set1_epi32(0xFF);
        const __m512i c_r = _mm512_set1_epi32(77);
        const __m512i c_g = _mm512_set1_epi32(150);
        const __m512i c_b = _mm512_set1_epi32(29);
        for (; i + 16 <= end; i += 16) {
            __m512i px = _mm512_loadu_si512(reinterpret_cast<const void*>(data + i * 4));
            __m512i r = _mm512_and_si512(px, vmask);
            __m512i g = _mm512_and_si512(_mm512_srli_epi32(px, 8), vmask);
            __m512i b = _mm512_and_si512(_mm512_srli_epi32(px, 16), vmask);
            __m512i sum32 = _mm512_add_epi32(
                _mm512_add_epi32(_mm512_mullo_epi32(r, c_r), _mm512_mullo_epi32(g, c_g)),
                _mm512_mullo_epi32(b, c_b));
            __m512i shr = _mm512_srli_epi32(sum32, 8);
            __m128i packed = _mm512_cvtepi32_epi8(shr);
            _mm_storeu_si128(reinterpret_cast<__m128i*>(luma + i), packed);
        }
    }
#endif
    if (ch == 3) {
        for (; i + 4 <= end; i += 4) {
            const uint8_t* p = data + i * 3;
            luma[i + 0] = static_cast<uint8_t>((77u * p[0] + 150u * p[1] + 29u * p[2]) >> 8);
            luma[i + 1] = static_cast<uint8_t>((77u * p[3] + 150u * p[4] + 29u * p[5]) >> 8);
            luma[i + 2] = static_cast<uint8_t>((77u * p[6] + 150u * p[7] + 29u * p[8]) >> 8);
            luma[i + 3] = static_cast<uint8_t>((77u * p[9] + 150u * p[10] + 29u * p[11]) >> 8);
        }
    }
    for (; i < end; ++i) {
        const uint8_t* p = data + i * ch;
        luma[i] = static_cast<uint8_t>((77u * p[0] + 150u * p[1] + 29u * p[2]) >> 8);
    }
}

void compute_luma(const uint8_t* data, int w, int h, int ch, uint8_t* luma) {
    compute_luma_strip(data, w, 0, h, ch, luma);
}

struct Run {
    int16_t y;
    int16_t x0;
    int16_t x1;
    int32_t root;
};

struct CompStats {
    int area = 0;
    int min_x = 1 << 20, max_x = -1, min_y = 1 << 20, max_y = -1;
    bool touches_border = false;
    int dark_luma_est = 0;
    int bright_luma_est = 0;
    int samples_est = 0;
};

struct PageWorkspace {
    std::vector<uint8_t> luma;
    std::vector<uint8_t> dark_barrier;
    std::vector<uint8_t> light_barrier;
    std::vector<uint8_t> closed_dark;
    std::vector<uint8_t> closed_light;
    std::vector<uint64_t> bits;
    std::vector<uint64_t> dil_bits;
    std::vector<uint64_t> hd2, hd3, hd4, hd5;
    // RLE scratch buffers
    std::vector<Run> runs;
    std::vector<int32_t> row_start, parent, root_to_cand;
    std::vector<CompStats> stats;
    std::vector<uint8_t> is_root;
    // ROI / Crop scratch buffers to avoid per-bubble mmap/page-faults
    std::vector<uint8_t> strip_bar, strip_closed;
    std::vector<uint8_t> roi_seed, roi_ext, roi_out_hole, roi_hole_vis;
    std::vector<int> roi_q, roi_hole_px, roi_small_px;
    std::vector<uint8_t> work, orig, work_l, orig_l, valid, available, queued, off_is_int, valid_2x2;
    std::vector<float> off_fx, off_fy, best_ssd, harm_buf, orig_lf, work_lf;
};

PageWorkspace& get_workspace() {
    thread_local PageWorkspace ws;
    return ws;
}

bool has_dark_regions_4x(const uint8_t* luma, int w, int h) {
    const int dw = w / 4, dh = h / 4;
    if (dw < 8 || dh < 8) return true;
    int dark_blocks = 0;
    int dense_2x2 = 0;
    for (int y = 0; y < dh; ++y) {
        const uint8_t* row = luma + (y * 4 + 2) * w;
        const uint8_t* row_next = (y + 1 < dh) ? (luma + ((y + 1) * 4 + 2) * w) : nullptr;
        for (int x = 0; x < dw; ++x) {
            const uint8_t v00 = row[x * 4 + 2];
            if (v00 < 55) {
                dark_blocks++;
                if (row_next && x + 1 < dw &&
                    row[(x + 1) * 4 + 2] < 60 &&
                    row_next[x * 4 + 2] < 60 &&
                    row_next[(x + 1) * 4 + 2] < 60) {
                    dense_2x2++;
                }
            }
        }
    }
    return dark_blocks >= 240 && dense_2x2 >= 16;
}

// Strip helpers for bitpacked 64-pixels-per-word exact Euclidean closing R=5.5 (R^2 = 30.25)
void morph_close_pack_strip(const uint8_t* barrier, int w, int y0, int y1, int words_per_row, uint64_t* bits) {
    for (int y = y0; y < y1; ++y) {
        const uint8_t* brow = barrier + y * w;
        uint64_t* wrow = bits + static_cast<size_t>(y) * words_per_row;
        int x = 0;
        int wi = 0;
#if defined(__AVX512F__) && defined(__AVX512BW__)
        const __m512i vzero = _mm512_setzero_si512();
        for (; x + 64 <= w; x += 64, ++wi) {
            __m512i v = _mm512_loadu_si512(reinterpret_cast<const void*>(brow + x));
            wrow[wi] = static_cast<uint64_t>(_mm512_cmpneq_epi8_mask(v, vzero));
        }
#endif
        for (; x < w; x += 64, ++wi) {
            uint64_t m = 0;
            const int lim = std::min(64, w - x);
            for (int b = 0; b < lim; ++b) {
                if (brow[x + b] != 0) m |= (1ULL << b);
            }
            wrow[wi] = m;
        }
    }
}

void morph_close_dilate_h_strip(const uint64_t* src, int w, int y0, int y1, int words_per_row,
                                bool invert_src, uint64_t* hd2, uint64_t* hd3, uint64_t* hd4, uint64_t* hd5) {
    const int tail_bits = w & 63;
    const uint64_t last_mask = (tail_bits == 0) ? ~0ULL : ((1ULL << tail_bits) - 1ULL);
    for (int y = y0; y < y1; ++y) {
        const uint64_t* srow = src + static_cast<size_t>(y) * words_per_row;
        uint64_t* r2 = hd2 + static_cast<size_t>(y) * words_per_row;
        uint64_t* r3 = hd3 + static_cast<size_t>(y) * words_per_row;
        uint64_t* r4 = hd4 + static_cast<size_t>(y) * words_per_row;
        uint64_t* r5 = hd5 + static_cast<size_t>(y) * words_per_row;
        for (int wi = 0; wi < words_per_row; ++wi) {
            uint64_t c = invert_src ? ~srow[wi] : srow[wi];
            if (wi == words_per_row - 1) c &= last_mask;
            uint64_t prev = (wi > 0) ? (invert_src ? ~srow[wi - 1] : srow[wi - 1]) : 0ULL;
            uint64_t next = (wi + 1 < words_per_row) ? (invert_src ? ~srow[wi + 1] : srow[wi + 1]) : 0ULL;
            if (wi + 1 == words_per_row - 1) next &= last_mask;

            const uint64_t d1 = c | ((c << 1) | (prev >> 63)) | ((c >> 1) | (next << 63));
            const uint64_t d2 = d1 | ((c << 2) | (prev >> 62)) | ((c >> 2) | (next << 62));
            const uint64_t d3 = d2 | ((d1 << 2) | (prev >> 61)) | ((d1 >> 2) | (next << 61));
            const uint64_t d4 = d3 | ((c << 4) | (prev >> 60)) | ((c >> 4) | (next << 60));
            const uint64_t d5 = d4 | ((c << 5) | (prev >> 59)) | ((c >> 5) | (next << 59));
            r2[wi] = d2;
            r3[wi] = d3;
            r4[wi] = d4;
            r5[wi] = d5;
        }
    }
}

void morph_close_dilate_v_strip(int h, int y0, int y1, int words_per_row,
                                const uint64_t* hd2, const uint64_t* hd3, const uint64_t* hd4, const uint64_t* hd5,
                                uint64_t* dst) {
    for (int y = y0; y < y1; ++y) {
        const uint64_t* rows[11] = {
            hd2 + static_cast<size_t>(std::max(0, y - 5)) * words_per_row,
            hd3 + static_cast<size_t>(std::max(0, y - 4)) * words_per_row,
            hd4 + static_cast<size_t>(std::max(0, y - 3)) * words_per_row,
            hd5 + static_cast<size_t>(std::max(0, y - 2)) * words_per_row,
            hd5 + static_cast<size_t>(std::max(0, y - 1)) * words_per_row,
            hd5 + static_cast<size_t>(y) * words_per_row,
            hd5 + static_cast<size_t>(std::min(h - 1, y + 1)) * words_per_row,
            hd5 + static_cast<size_t>(std::min(h - 1, y + 2)) * words_per_row,
            hd4 + static_cast<size_t>(std::min(h - 1, y + 3)) * words_per_row,
            hd3 + static_cast<size_t>(std::min(h - 1, y + 4)) * words_per_row,
            hd2 + static_cast<size_t>(std::min(h - 1, y + 5)) * words_per_row
        };
        uint64_t* drow = dst + static_cast<size_t>(y) * words_per_row;
        for (int wi = 0; wi < words_per_row; ++wi) {
            drow[wi] = rows[0][wi] | rows[1][wi] | rows[2][wi] | rows[3][wi] |
                       rows[4][wi] | rows[5][wi] | rows[6][wi] | rows[7][wi] |
                       rows[8][wi] | rows[9][wi] | rows[10][wi];
        }
    }
}

void morph_close_unpack_strip(const uint64_t* bits, int w, int y0, int y1, int words_per_row, uint8_t* out_closed) {
    for (int y = y0; y < y1; ++y) {
        const uint64_t* srow = bits + static_cast<size_t>(y) * words_per_row;
        uint8_t* dst = out_closed + y * w;
        int x = 0;
        int wi = 0;
#if defined(__AVX512F__) && defined(__AVX512BW__)
        const __m512i vones = _mm512_set1_epi8(1);
        const __m512i vzero = _mm512_setzero_si512();
        for (; x + 64 <= w; x += 64, ++wi) {
            __mmask64 m = static_cast<__mmask64>(~srow[wi]);
            _mm512_storeu_si512(dst + x, _mm512_mask_blend_epi8(m, vzero, vones));
        }
#endif
        for (; x < w; x += 64, ++wi) {
            uint64_t v = ~srow[wi];
            const int lim = std::min(64, w - x);
            for (int b = 0; b < lim; ++b) {
                dst[x + b] = static_cast<uint8_t>((v >> b) & 1ULL);
            }
        }
    }
}

void morph_close_exact_r55(const uint8_t* barrier, int w, int h, std::vector<uint8_t>& out_closed) {
    const int n = w * h;
    const int words_per_row = (w + 63) >> 6;
    auto& ws = get_workspace();
    const size_t w_total = static_cast<size_t>(h) * words_per_row;
    ws.bits.resize(w_total);
    ws.dil_bits.resize(w_total);
    ws.hd2.resize(w_total);
    ws.hd3.resize(w_total);
    ws.hd4.resize(w_total);
    ws.hd5.resize(w_total);
    morph_close_pack_strip(barrier, w, 0, h, words_per_row, ws.bits.data());
    morph_close_dilate_h_strip(ws.bits.data(), w, 0, h, words_per_row, false,
                               ws.hd2.data(), ws.hd3.data(), ws.hd4.data(), ws.hd5.data());
    morph_close_dilate_v_strip(h, 0, h, words_per_row,
                               ws.hd2.data(), ws.hd3.data(), ws.hd4.data(), ws.hd5.data(), ws.dil_bits.data());
    morph_close_dilate_h_strip(ws.dil_bits.data(), w, 0, h, words_per_row, true,
                               ws.hd2.data(), ws.hd3.data(), ws.hd4.data(), ws.hd5.data());
    morph_close_dilate_v_strip(h, 0, h, words_per_row,
                               ws.hd2.data(), ws.hd3.data(), ws.hd4.data(), ws.hd5.data(), ws.bits.data());
    out_closed.resize(n);
    morph_close_unpack_strip(ws.bits.data(), w, 0, h, words_per_row, out_closed.data());
}

void fh_edt_1d(const float* f, int n, float* d, int* v, float* z) {
    int k = 0;
    v[0] = 0;
    z[0] = -kInfDist2;
    z[1] = kInfDist2;
    for (int q = 1; q < n; ++q) {
        const float fq = f[q] + static_cast<float>(q * q);
        float s = 0.0f;
        while (true) {
            const int r = v[k];
            s = (fq - (f[r] + static_cast<float>(r * r))) / static_cast<float>(2 * (q - r));
            if (s <= z[k]) {
                if (k == 0) break;
                --k;
            } else {
                break;
            }
        }
        ++k;
        v[k] = q;
        z[k] = s;
        z[k + 1] = kInfDist2;
    }
    k = 0;
    for (int q = 0; q < n; ++q) {
        while (z[k + 1] < static_cast<float>(q)) ++k;
        const int r = v[k];
        const float diff = static_cast<float>(q - r);
        d[q] = diff * diff + f[r];
    }
}

float fh_edt_max_dist2_roi(const uint8_t* inside_mask, int w, int h) {
    const int n = w * h;
    std::vector<float> tmp(n);
    for (int y = 0; y < h; ++y) {
        const uint8_t* mrow = inside_mask + y * w;
        float* drow = tmp.data() + y * w;
        float d = 0.0f;
        for (int x = 0; x < w; ++x) {
            d = (mrow[x] == 0) ? 0.0f : (d + 1.0f);
            drow[x] = d * d;
        }
        d = 0.0f;
        for (int x = w - 1; x >= 0; --x) {
            d = (mrow[x] == 0) ? 0.0f : (d + 1.0f);
            const float d2 = d * d;
            if (d2 < drow[x]) drow[x] = d2;
        }
    }
    std::vector<float> col(h), d_buf(h);
    std::vector<int> v(h);
    std::vector<float> z(h + 1);
    float max_d2 = 0.0f;
    for (int x = 0; x < w; ++x) {
        for (int y = 0; y < h; ++y) col[y] = tmp[y * w + x];
        fh_edt_1d(col.data(), h, d_buf.data(), v.data(), z.data());
        for (int y = 0; y < h; ++y) {
            if (inside_mask[y * w + x] != 0 && d_buf[y] > max_d2) max_d2 = d_buf[y];
        }
    }
    return max_d2;
}

// Fast isolated-dot pruner:
// - When preserve_thin_lines == false (full-page pass), cnt <= 2 prunes both halftone dots and 1-px speedlines.
// - When preserve_thin_lines == true (single-crop clean_crop), only strictly isolated <= 3-px dots are pruned
//   so 1-px bubble outlines around open gaps are never unzipped.
void prune_tiny_barrier_range(uint8_t* barrier, int w, int y_start, int y_end, bool preserve_thin_lines = false) {
    for (int y = y_start; y < y_end; ++y) {
        uint8_t* row = barrier + y * w;
        const uint8_t* row_m1 = row - w;
        const uint8_t* row_p1 = row + w;
        const bool can_5x5 = preserve_thin_lines && (y > y_start && y + 1 < y_end);
        const uint8_t* row_m2 = can_5x5 ? (row - 2 * w) : nullptr;
        const uint8_t* row_p2 = can_5x5 ? (row + 2 * w) : nullptr;
        auto should_prune = [&](int cx) -> bool {
            int cnt = row_m1[cx - 1] + row_m1[cx] + row_m1[cx + 1] +
                      row[cx - 1] + row[cx + 1] +
                      row_p1[cx - 1] + row_p1[cx] + row_p1[cx + 1];
            if (!preserve_thin_lines) return cnt <= 2;
            if (cnt == 0) return true;
            if (cnt > 2 || !can_5x5 || cx < 2 || cx + 2 >= w) return false;
            int ring = row_m2[cx - 2] + row_m2[cx - 1] + row_m2[cx] + row_m2[cx + 1] + row_m2[cx + 2] +
                       row_m1[cx - 2] + row_m1[cx + 2] +
                       row[cx - 2] + row[cx + 2] +
                       row_p1[cx - 2] + row_p1[cx + 2] +
                       row_p2[cx - 2] + row_p2[cx - 1] + row_p2[cx] + row_p2[cx + 1] + row_p2[cx + 2];
            return ring == 0;
        };
        int x = 1;
#if defined(__AVX512F__) && defined(__AVX512BW__)
        const __m512i vzero = _mm512_setzero_si512();
        for (; x + 64 <= w - 1; x += 64) {
            __mmask64 m = _mm512_cmpneq_epi8_mask(_mm512_loadu_si512(row + x), vzero);
            if (!m) continue;
            uint64_t rem = m;
            while (rem) {
                int bit = __builtin_ctzll(rem);
                rem &= rem - 1;
                int cx = x + bit;
                if (should_prune(cx)) row[cx] = 0;
            }
        }
#endif
        for (; x + 1 < w; ++x) {
            if (row[x] == 0) continue;
            if (should_prune(x)) row[x] = 0;
        }
    }
}

void build_dark_barrier_strip(const uint8_t* luma, int w, int h, int hy0, int hy1, uint8_t* dst_bar) {
    std::memset(dst_bar, 0, static_cast<size_t>(hy1 - hy0) * w);
    for (int y = hy0; y < hy1; ++y) {
        const uint8_t* lrow = luma + y * w;
        uint8_t* drow = dst_bar + static_cast<size_t>(y - hy0) * w;
        int x = 0;
#if defined(__AVX512F__) && defined(__AVX512BW__)
        const __m512i v96 = _mm512_set1_epi8(96);
        for (; x + 64 <= w; x += 64) {
            __m512i v = _mm512_loadu_si512(reinterpret_cast<const void*>(lrow + x));
            __mmask64 m96 = _mm512_cmplt_epu8_mask(v, v96);
            if (!m96) continue;
            uint64_t rem = m96;
            while (rem) {
                int bit = __builtin_ctzll(rem);
                rem &= rem - 1;
                const int cx = x + bit;
                const uint8_t lv = lrow[cx];
                if (lv < 50) {
                    drow[cx] = 1;
                } else if (cx >= 8 && cx + 8 < w && y >= 8 && y + 8 < h) {
                    int s3 = lrow[cx - 1] + lv + lrow[cx + 1] +
                             luma[(y - 1) * w + cx] + luma[(y + 1) * w + cx];
                    if (s3 < 118 * 5) {
                        int bg = lrow[cx - 8] + lrow[cx + 8] + luma[(y - 8) * w + cx] + luma[(y + 8) * w + cx];
                        if (lv * 4 * 100 < bg * 58) drow[cx] = 1;
                    }
                }
            }
        }
#endif
        for (; x < w; ++x) {
            const uint8_t lv = lrow[x];
            if (lv < 50) {
                drow[x] = 1;
            } else if (lv < 96 && x >= 8 && x + 8 < w && y >= 8 && y + 8 < h) {
                int s3 = lrow[x - 1] + lv + lrow[x + 1] +
                         luma[(y - 1) * w + x] + luma[(y + 1) * w + x];
                if (s3 < 118 * 5) {
                    int bg = lrow[x - 8] + lrow[x + 8] + luma[(y - 8) * w + x] + luma[(y + 8) * w + x];
                    if (lv * 4 * 100 < bg * 58) drow[x] = 1;
                }
            }
        }
    }
}

void build_dark_barrier_fast(const uint8_t* luma, int w, int h, std::vector<uint8_t>& dark_barrier,
                             bool preserve_thin_lines = false) {
    dark_barrier.resize(static_cast<size_t>(w) * h);
    build_dark_barrier_strip(luma, w, h, 0, h, dark_barrier.data());
    prune_tiny_barrier_range(dark_barrier.data(), w, 1, h - 1, preserve_thin_lines);
}

void build_light_barrier_strip(const uint8_t* luma, int w, int hy0, int hy1, uint8_t* dst_bar) {
    for (int y = hy0; y < hy1; ++y) {
        const uint8_t* lrow = luma + y * w;
        uint8_t* lgt = dst_bar + static_cast<size_t>(y - hy0) * w;
        int x = 0;
#if defined(__AVX512F__) && defined(__AVX512BW__)
        const __m512i v165 = _mm512_set1_epi8(static_cast<char>(165));
        const __m512i vones = _mm512_set1_epi8(1);
        const __m512i vzero = _mm512_setzero_si512();
        for (; x + 64 <= w; x += 64) {
            __m512i v = _mm512_loadu_si512(reinterpret_cast<const void*>(lrow + x));
            __mmask64 m = _mm512_cmpgt_epu8_mask(v, v165);
            _mm512_storeu_si512(lgt + x, _mm512_mask_blend_epi8(m, vzero, vones));
        }
#endif
        for (; x < w; ++x) {
            lgt[x] = (lrow[x] > 165) ? 1 : 0;
        }
    }
}

void build_light_barrier_fast(const uint8_t* luma, int w, int h, std::vector<uint8_t>& light_barrier) {
    light_barrier.resize(static_cast<size_t>(w) * h);
    build_light_barrier_strip(luma, w, 0, h, light_barrier.data());
}

void build_barriers_fast(const uint8_t* luma, int w, int h, bool build_light,
                         std::vector<uint8_t>& dark_barrier, std::vector<uint8_t>& light_barrier,
                         bool preserve_thin_lines = false) {
    build_dark_barrier_fast(luma, w, h, dark_barrier, preserve_thin_lines);
    if (build_light) build_light_barrier_fast(luma, w, h, light_barrier);
}

struct RawBubbleCandidate {
    int x0, y0, x1, y1;
    int area;
    int is_inverted;
    std::vector<int> pixels;
};

// Ultra-fast Scanline Run-Length Union-Find connected components (< 1 ms on 1200x1600!)
void extract_bubble_candidates_rle(
    const uint8_t* sealed_barrier,
    const uint8_t* luma,
    int w,
    int h,
    int is_inverted_pass,
    std::vector<RawBubbleCandidate>& out_cands) {

    out_cands.clear();
    const int n = w * h;

    auto& ws = get_workspace();
    auto& runs = ws.runs;
    runs.clear();
    if (runs.capacity() < 16384) runs.reserve(16384);
    auto& row_start = ws.row_start;
    row_start.assign(h + 1, 0);

    // 1. Extract horizontal zero-runs of sealed_barrier
    for (int y = 0; y < h; ++y) {
        row_start[y] = static_cast<int32_t>(runs.size());
        const uint8_t* row = sealed_barrier + y * w;
        int x = 0;
        while (x < w) {
#if defined(__AVX512F__) && defined(__AVX512BW__)
            while (x + 64 <= w) {
                __mmask64 m = _mm512_test_epi8_mask(
                    _mm512_loadu_si512(reinterpret_cast<const void*>(row + x)),
                    _mm512_set1_epi8(1));
                if (m == ~0ULL) { x += 64; continue; }
                break;
            }
#endif
            while (x < w && row[x] != 0) ++x;
            if (x >= w) break;
            const int x0 = x;
            bool found_end = false;
#if defined(__AVX512F__) && defined(__AVX512BW__)
            while (x + 64 <= w) {
                __mmask64 m = _mm512_test_epi8_mask(
                    _mm512_loadu_si512(reinterpret_cast<const void*>(row + x)),
                    _mm512_set1_epi8(1));
                if (m == 0) { x += 64; continue; }
                x += __builtin_ctzll(m);
                found_end = true;
                break;
            }
#endif
            if (!found_end) {
                while (x < w && row[x] == 0) ++x;
            }
            runs.push_back({static_cast<int16_t>(y), static_cast<int16_t>(x0), static_cast<int16_t>(x),
                            static_cast<int32_t>(runs.size())});
        }
    }
    row_start[h] = static_cast<int32_t>(runs.size());

    const int num_runs = static_cast<int>(runs.size());
    if (num_runs == 0) return;

    auto& parent = ws.parent;
    parent.resize(num_runs);
    for (int i = 0; i < num_runs; ++i) parent[i] = i;

    auto find_root = [&](int x) -> int {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    };
    auto unite = [&](int a, int b) {
        int ra = find_root(a);
        int rb = find_root(b);
        if (ra != rb) {
            if (ra < rb) parent[rb] = ra;
            else parent[ra] = rb;
        }
    };

    // 2. Two-pointer merge across adjacent rows (4-connected)
    for (int y = 1; y < h; ++y) {
        int i = row_start[y - 1];
        const int i_end = row_start[y];
        int j = row_start[y];
        const int j_end = row_start[y + 1];
        while (i < i_end && j < j_end) {
            if (runs[i].x1 <= runs[j].x0) {
                ++i;
            } else if (runs[j].x1 <= runs[i].x0) {
                ++j;
            } else {
                unite(i, j);
                if (runs[i].x1 < runs[j].x1) ++i;
                else ++j;
            }
        }
    }

    // 3. Aggregate stats per root
    auto& stats = ws.stats;
    stats.assign(num_runs, CompStats{});
    auto& is_root = ws.is_root;
    is_root.assign(num_runs, 0);

    for (int i = 0; i < num_runs; ++i) {
        const int r = find_root(i);
        runs[i].root = r;
        is_root[r] = 1;
        auto& st = stats[r];
        const int len = runs[i].x1 - runs[i].x0;
        st.area += len;
        if (runs[i].x0 < st.min_x) st.min_x = runs[i].x0;
        if (runs[i].x1 - 1 > st.max_x) st.max_x = runs[i].x1 - 1;
        if (runs[i].y < st.min_y) st.min_y = runs[i].y;
        if (runs[i].y > st.max_y) st.max_y = runs[i].y;
        if (runs[i].y == 0 || runs[i].y == h - 1 || runs[i].x0 == 0 || runs[i].x1 == w) {
            st.touches_border = true;
        }
        if ((runs[i].y & 3) == 0) {
            const uint8_t* lrow = luma + runs[i].y * w;
            for (int x = runs[i].x0; x < runs[i].x1; x += 4) {
                const uint8_t lv = lrow[x];
                if (lv < 75) st.dark_luma_est++;
                if (lv >= 120) st.bright_luma_est++;
                st.samples_est++;
            }
        }
    }

    // 4. Filter valid bubble roots and materialize pixels ONLY for accepted candidates
    auto& root_to_cand = ws.root_to_cand;
    root_to_cand.assign(num_runs, -1);
    const float page_area = static_cast<float>(n);

    for (int r = 0; r < num_runs; ++r) {
        if (!is_root[r]) continue;
        const auto& st = stats[r];
        const int bw = st.max_x - st.min_x + 1;
        const int bh = st.max_y - st.min_y + 1;
        const float fill_ratio = static_cast<float>(st.area) / static_cast<float>(std::max(1, bw * bh));

        if (st.area > static_cast<int>(0.22f * page_area)) continue;
        if (st.touches_border && st.area > static_cast<int>(0.15f * page_area)) continue;
        if (bw > static_cast<int>(0.62f * w) || bh > static_cast<int>(0.62f * h)) continue;
        if ((bw > static_cast<int>(0.45f * w) || bh > static_cast<int>(0.45f * h)) && fill_ratio < 0.45f) continue;
        if (st.area > static_cast<int>(0.15f * page_area) && fill_ratio > 0.88f) continue;
        if (st.area < 1500 || bw < 32 || bh < 32) continue;
        if (bw >= bh * 7.5f || bh >= bw * 7.5f) continue;

        if (is_inverted_pass) {
            if (st.area > static_cast<int>(0.085f * page_area)) continue;
            if (fill_ratio > 0.88f && st.area > static_cast<int>(0.05f * page_area)) continue;
            if (st.samples_est > 0 && st.dark_luma_est * 100 < st.samples_est * 65) continue;
        } else {
            if (st.samples_est > 0 && st.bright_luma_est * 100 < st.samples_est * 55) continue;
        }

        root_to_cand[r] = static_cast<int32_t>(out_cands.size());
        RawBubbleCandidate c;
        c.x0 = st.min_x;
        c.y0 = st.min_y;
        c.x1 = st.max_x + 1;
        c.y1 = st.max_y + 1;
        c.area = st.area;
        c.is_inverted = is_inverted_pass;
        c.pixels.reserve(st.area);
        out_cands.push_back(std::move(c));
    }

    if (out_cands.empty()) return;

    for (const auto& run : runs) {
        const int32_t ci = root_to_cand[run.root];
        if (ci < 0) continue;
        auto& pix = out_cands[ci].pixels;
        const int row_off = run.y * w;
        for (int x = run.x0; x < run.x1; ++x) {
            pix.push_back(row_off + x);
        }
    }

    // Verify inscribed radius >= 16 px via 2x downsampled exact FH-EDT on candidate bbox (4x faster!)
    std::vector<RawBubbleCandidate> verified;
    verified.reserve(out_cands.size());
    for (auto& c : out_cands) {
        const int bw = c.x1 - c.x0;
        const int bh = c.y1 - c.y0;
        const int dw = std::max(1, (bw + 1) / 2);
        const int dh = std::max(1, (bh + 1) / 2);
        std::vector<uint8_t> roi_in(static_cast<size_t>(dw) * dh, 0);
        for (int idx : c.pixels) {
            const int lx = ((idx % w) - c.x0) >> 1;
            const int ly = ((idx / w) - c.y0) >> 1;
            roi_in[ly * dw + lx] = 1;
        }
        if (fh_edt_max_dist2_roi(roi_in.data(), dw, dh) >= 64.0f) {
            verified.push_back(std::move(c));
        }
    }
    out_cands.swap(verified);
}

void recover_bubble_interior_roi(
    const RawBubbleCandidate& cand,
    const uint8_t* raw_barrier,
    const uint8_t* sealed_barrier,
    const uint8_t* luma,
    int page_w,
    int page_h,
    int& out_rx0,
    int& out_ry0,
    int& out_rw,
    int& out_rh,
    std::vector<uint8_t>& out_mask) {

    const int pad = 12;
    out_rx0 = std::max(0, cand.x0 - pad);
    out_ry0 = std::max(0, cand.y0 - pad);
    const int rx1 = std::min(page_w, cand.x1 + pad);
    const int ry1 = std::min(page_h, cand.y1 + pad);
    out_rw = rx1 - out_rx0;
    out_rh = ry1 - out_ry0;
    const int rn = out_rw * out_rh;

    auto& rws = get_workspace();
    rws.roi_seed.assign(rn, 0);
    auto& seed_mask = rws.roi_seed;
    for (int idx : cand.pixels) {
        const int gx = idx % page_w;
        const int gy = idx / page_w;
        seed_mask[(gy - out_ry0) * out_rw + (gx - out_rx0)] = 1;
    }

    rws.roi_ext.assign(rn, 0);
    auto& ext_visited = rws.roi_ext;
    auto& q = rws.roi_q;
    q.clear();

    auto can_ext_visit = [&](int lx, int ly) -> bool {
        const int lidx = ly * out_rw + lx;
        if (ext_visited[lidx] || seed_mask[lidx]) return false;
        const int gidx = (out_ry0 + ly) * page_w + (out_rx0 + lx);
        if (raw_barrier[gidx] != 0 || sealed_barrier[gidx] != 0) return false;
        return true;
    };

    for (int lx = 0; lx < out_rw; ++lx) {
        if (can_ext_visit(lx, 0)) { ext_visited[lx] = 1; q.push_back(lx); }
        if (can_ext_visit(lx, out_rh - 1)) {
            int idx = (out_rh - 1) * out_rw + lx;
            ext_visited[idx] = 1; q.push_back(idx);
        }
    }
    for (int ly = 1; ly + 1 < out_rh; ++ly) {
        if (can_ext_visit(0, ly)) { int idx = ly * out_rw; ext_visited[idx] = 1; q.push_back(idx); }
        if (can_ext_visit(out_rw - 1, ly)) {
            int idx = ly * out_rw + (out_rw - 1);
            ext_visited[idx] = 1; q.push_back(idx);
        }
    }

    size_t head = 0;
    while (head < q.size()) {
        const int idx = q[head++];
        const int lx = idx % out_rw;
        const int ly = idx / out_rw;
        if (lx > 0 && can_ext_visit(lx - 1, ly)) { ext_visited[idx - 1] = 1; q.push_back(idx - 1); }
        if (lx + 1 < out_rw && can_ext_visit(lx + 1, ly)) { ext_visited[idx + 1] = 1; q.push_back(idx + 1); }
        if (ly > 0 && can_ext_visit(lx, ly - 1)) { ext_visited[idx - out_rw] = 1; q.push_back(idx - out_rw); }
        if (ly + 1 < out_rh && can_ext_visit(lx, ly + 1)) { ext_visited[idx + out_rw] = 1; q.push_back(idx + out_rw); }
    }

    out_mask.assign(rn, 0);
    for (int i = 0; i < rn; ++i) {
        const int lx = i % out_rw;
        const int ly = i / out_rw;
        const int gidx = (out_ry0 + ly) * page_w + (out_rx0 + lx);
        if (!ext_visited[i] && raw_barrier[gidx] == 0) {
            out_mask[i] = 255;
        }
    }

    rws.roi_out_hole.assign(rn, 0);
    auto& outside_hole = rws.roi_out_hole;
    q.clear();
    for (int lx = 0; lx < out_rw; ++lx) {
        if (out_mask[lx] == 0) { outside_hole[lx] = 1; q.push_back(lx); }
        int bidx = (out_rh - 1) * out_rw + lx;
        if (out_mask[bidx] == 0 && !outside_hole[bidx]) { outside_hole[bidx] = 1; q.push_back(bidx); }
    }
    for (int ly = 1; ly + 1 < out_rh; ++ly) {
        int lidx = ly * out_rw;
        if (out_mask[lidx] == 0 && !outside_hole[lidx]) { outside_hole[lidx] = 1; q.push_back(lidx); }
        int ridx = ly * out_rw + out_rw - 1;
        if (out_mask[ridx] == 0 && !outside_hole[ridx]) { outside_hole[ridx] = 1; q.push_back(ridx); }
    }
    head = 0;
    while (head < q.size()) {
        const int idx = q[head++];
        const int lx = idx % out_rw;
        const int ly = idx / out_rw;
        if (lx > 0 && out_mask[idx - 1] == 0 && !outside_hole[idx - 1]) {
            outside_hole[idx - 1] = 1; q.push_back(idx - 1);
        }
        if (lx + 1 < out_rw && out_mask[idx + 1] == 0 && !outside_hole[idx + 1]) {
            outside_hole[idx + 1] = 1; q.push_back(idx + 1);
        }
        if (ly > 0 && out_mask[idx - out_rw] == 0 && !outside_hole[idx - out_rw]) {
            outside_hole[idx - out_rw] = 1; q.push_back(idx - out_rw);
        }
        if (ly + 1 < out_rh && out_mask[idx + out_rw] == 0 && !outside_hole[idx + out_rw]) {
            outside_hole[idx + out_rw] = 1; q.push_back(idx + out_rw);
        }
    }
    rws.roi_hole_vis.assign(rn, 0);
    auto& hole_visited = rws.roi_hole_vis;
    auto& hole_pixels = rws.roi_hole_px;
    hole_pixels.clear();
    auto& small_hole_pixels = rws.roi_small_px;
    small_hole_pixels.clear();
    bool has_large_hole = false;
    for (int seed = 0; seed < rn; ++seed) {
        if (outside_hole[seed] || out_mask[seed] != 0 || hole_visited[seed]) continue;
        hole_pixels.clear();
        hole_visited[seed] = 1;
        hole_pixels.push_back(seed);
        int hx0 = seed % out_rw, hx1 = hx0 + 1;
        int hy0 = seed / out_rw, hy1 = hy0 + 1;
        size_t hhead = 0;
        while (hhead < hole_pixels.size()) {
            const int idx = hole_pixels[hhead++];
            const int lx = idx % out_rw;
            const int ly = idx / out_rw;
            if (lx < hx0) hx0 = lx;
            if (lx + 1 > hx1) hx1 = lx + 1;
            if (ly < hy0) hy0 = ly;
            if (ly + 1 > hy1) hy1 = ly + 1;
            if (lx > 0 && !outside_hole[idx - 1] && out_mask[idx - 1] == 0 && !hole_visited[idx - 1]) {
                hole_visited[idx - 1] = 1; hole_pixels.push_back(idx - 1);
            }
            if (lx + 1 < out_rw && !outside_hole[idx + 1] && out_mask[idx + 1] == 0 && !hole_visited[idx + 1]) {
                hole_visited[idx + 1] = 1; hole_pixels.push_back(idx + 1);
            }
            if (ly > 0 && !outside_hole[idx - out_rw] && out_mask[idx - out_rw] == 0 && !hole_visited[idx - out_rw]) {
                hole_visited[idx - out_rw] = 1; hole_pixels.push_back(idx - out_rw);
            }
            if (ly + 1 < out_rh && !outside_hole[idx + out_rw] && out_mask[idx + out_rw] == 0 && !hole_visited[idx + out_rw]) {
                hole_visited[idx + out_rw] = 1; hole_pixels.push_back(idx + out_rw);
            }
        }
        const int h_area = static_cast<int>(hole_pixels.size());
        bool is_large = (h_area > 4000) || (h_area * 8 > cand.area);
        if (!is_large && (hx1 - hx0) >= 18 && (hy1 - hy0) >= 18) {
            const int hdw = std::max(1, (hx1 - hx0 + 1) / 2);
            const int hdh = std::max(1, (hy1 - hy0 + 1) / 2);
            std::vector<uint8_t> hroi(static_cast<size_t>(hdw) * hdh, 0);
            for (int pidx : hole_pixels) {
                const int lx = ((pidx % out_rw) - hx0) >> 1;
                const int ly = ((pidx / out_rw) - hy0) >> 1;
                hroi[ly * hdw + lx] = 1;
            }
            if (fh_edt_max_dist2_roi(hroi.data(), hdw, hdh) >= 16.0f) {
                is_large = true;
            }
        }
        if (is_large) {
            has_large_hole = true;
            break;
        }
        small_hole_pixels.insert(small_hole_pixels.end(), hole_pixels.begin(), hole_pixels.end());
    }
    if (has_large_hole) {
        out_mask.assign(rn, 0);
        return;
    }
    for (int pidx : small_hole_pixels) {
        out_mask[pidx] = 255;
    }

    if (cand.is_inverted) {
        int bright_outer = 0;
        int dark_outer = 0;
        for (int ly = 2; ly + 2 < out_rh; ly += 3) {
            for (int lx = 2; lx + 2 < out_rw; lx += 3) {
                const int idx = ly * out_rw + lx;
                if (out_mask[idx] != 0) continue;
                bool near = false;
                if (lx >= 5 && out_mask[idx - 5] != 0) near = true;
                else if (lx + 5 < out_rw && out_mask[idx + 5] != 0) near = true;
                else if (ly >= 5 && out_mask[idx - 5 * out_rw] != 0) near = true;
                else if (ly + 5 < out_rh && out_mask[idx + 5 * out_rw] != 0) near = true;
                if (near) {
                    const uint8_t lv = luma[(out_ry0 + ly) * page_w + (out_rx0 + lx)];
                    if (lv > 150) bright_outer++;
                    else if (lv < 110) dark_outer++;
                }
            }
        }
        if (bright_outer > dark_outer * 2) {
            for (int pass = 0; pass < 5; ++pass) {
                std::vector<uint8_t> eroded = out_mask;
                for (int ly = 0; ly < out_rh; ++ly) {
                    for (int lx = 0; lx < out_rw; ++lx) {
                        const int idx = ly * out_rw + lx;
                        if (out_mask[idx] == 0) continue;
                        if (lx == 0 || lx + 1 == out_rw || ly == 0 || ly + 1 == out_rh) {
                            eroded[idx] = 0;
                            continue;
                        }
                        if (out_mask[idx - 1] == 0 || out_mask[idx + 1] == 0 ||
                            out_mask[idx - out_rw] == 0 || out_mask[idx + out_rw] == 0 ||
                            out_mask[idx - out_rw - 1] == 0 || out_mask[idx - out_rw + 1] == 0 ||
                            out_mask[idx + out_rw - 1] == 0 || out_mask[idx + out_rw + 1] == 0) {
                            eroded[idx] = 0;
                        }
                    }
                }
                out_mask.swap(eroded);
            }
        }
    }
}

void dilate_masked(const uint8_t* src, const uint8_t* interior, int w, int h, int r, std::vector<uint8_t>& out) {
    const int n = w * h;
    out.assign(n, 0);
    std::vector<uint8_t> hdist(n, 15);
    for (int y = 0; y < h; ++y) {
        const uint8_t* srow = src + y * w;
        uint8_t* drow = hdist.data() + y * w;
        int d = 15;
        for (int x = 0; x < w; ++x) {
            d = (srow[x] != 0) ? 0 : std::min(15, d + 1);
            drow[x] = static_cast<uint8_t>(d);
        }
        d = 15;
        for (int x = w - 1; x >= 0; --x) {
            d = (srow[x] != 0) ? 0 : std::min(15, d + 1);
            if (d < drow[x]) drow[x] = static_cast<uint8_t>(d);
        }
    }
    const int r2 = r * r;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const int idx = y * w + x;
            if (interior && interior[idx] == 0) continue;
            for (int dy = -r; dy <= r; ++dy) {
                const int ny = y + dy;
                if (ny < 0 || ny >= h) continue;
                const int dx = hdist[ny * w + x];
                if (dx * dx + dy * dy <= r2) {
                    out[idx] = 255;
                    break;
                }
            }
        }
    }
}

void inpaint_harmonic_crop(uint8_t* img, int w, int h, int ch, int stride_px,
                           const uint8_t* interior, const uint8_t* inpaint_mask) {
    const int n = w * h;
    std::vector<int> active;
    active.reserve(n / 8);
    std::vector<uint8_t> filled(n, 0);
    std::vector<int> q;
    q.reserve(n / 8);

    for (int i = 0; i < n; ++i) {
        if (interior[i] == 0) continue;
        if (inpaint_mask[i] == 0) {
            filled[i] = 1;
        } else {
            active.push_back(i);
        }
    }
    if (active.empty()) return;

    for (int idx : active) {
        const int x = idx % w;
        const int y = idx / w;
        const int nbs[4] = {
            x > 0 ? idx - 1 : -1,
            x + 1 < w ? idx + 1 : -1,
            y > 0 ? idx - w : -1,
            y + w < h ? idx + w : -1
        };
        for (int nb : nbs) {
            if (nb >= 0 && filled[nb] == 1) {
                filled[idx] = 2;
                const int nx = nb % w, ny = nb / w;
                uint8_t* dst = img + (y * stride_px + x) * ch;
                const uint8_t* src = img + (ny * stride_px + nx) * ch;
                dst[0] = src[0];
                dst[1] = src[1];
                dst[2] = src[2];
                q.push_back(idx);
                break;
            }
        }
    }
    size_t head = 0;
    while (head < q.size()) {
        const int idx = q[head++];
        const int x = idx % w;
        const int y = idx / w;
        const int nbs[4] = {
            x > 0 ? idx - 1 : -1,
            x + 1 < w ? idx + 1 : -1,
            y > 0 ? idx - w : -1,
            y + w < h ? idx + w : -1
        };
        const uint8_t* src = img + (y * stride_px + x) * ch;
        for (int nb : nbs) {
            if (nb >= 0 && interior[nb] != 0 && inpaint_mask[nb] != 0 && filled[nb] == 0) {
                filled[nb] = 2;
                const int nx = nb % w, ny = nb / w;
                uint8_t* dst = img + (ny * stride_px + nx) * ch;
                dst[0] = src[0];
                dst[1] = src[1];
                dst[2] = src[2];
                q.push_back(nb);
            }
        }
    }

    auto& ws_harm = get_workspace();
    ws_harm.harm_buf.resize(static_cast<size_t>(n) * 3);
    auto& buf = ws_harm.harm_buf;
    for (int y = 0; y < h; ++y) {
        const uint8_t* row = img + y * stride_px * ch;
        for (int x = 0; x < w; ++x) {
            const int i = y * w + x;
            buf[i * 3 + 0] = static_cast<float>(row[x * ch + 0]);
            buf[i * 3 + 1] = static_cast<float>(row[x * ch + 1]);
            buf[i * 3 + 2] = static_cast<float>(row[x * ch + 2]);
        }
    }

    for (int iter = 0; iter < 12; ++iter) {
        for (int idx : active) {
            const int x = idx % w;
            const int y = idx / w;
            float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f;
            int cnt = 0;
            if (x > 0 && interior[idx - 1] != 0) {
                s0 += buf[(idx - 1) * 3 + 0]; s1 += buf[(idx - 1) * 3 + 1]; s2 += buf[(idx - 1) * 3 + 2]; cnt++;
            }
            if (x + 1 < w && interior[idx + 1] != 0) {
                s0 += buf[(idx + 1) * 3 + 0]; s1 += buf[(idx + 1) * 3 + 1]; s2 += buf[(idx + 1) * 3 + 2]; cnt++;
            }
            if (y > 0 && interior[idx - w] != 0) {
                s0 += buf[(idx - w) * 3 + 0]; s1 += buf[(idx - w) * 3 + 1]; s2 += buf[(idx - w) * 3 + 2]; cnt++;
            }
            if (y + 1 < h && interior[idx + w] != 0) {
                s0 += buf[(idx + w) * 3 + 0]; s1 += buf[(idx + w) * 3 + 1]; s2 += buf[(idx + w) * 3 + 2]; cnt++;
            }
            if (cnt > 0) {
                const float inv = 1.0f / static_cast<float>(cnt);
                buf[idx * 3 + 0] = s0 * inv;
                buf[idx * 3 + 1] = s1 * inv;
                buf[idx * 3 + 2] = s2 * inv;
            }
        }
    }

    for (int idx : active) {
        const int x = idx % w;
        const int y = idx / w;
        uint8_t* dst = img + (y * stride_px + x) * ch;
        dst[0] = static_cast<uint8_t>(std::clamp(std::lround(buf[idx * 3 + 0]), 0L, 255L));
        dst[1] = static_cast<uint8_t>(std::clamp(std::lround(buf[idx * 3 + 1]), 0L, 255L));
        dst[2] = static_cast<uint8_t>(std::clamp(std::lround(buf[idx * 3 + 2]), 0L, 255L));
    }
}

void inpaint_lattice_patchmatch_crop(
    uint8_t* img,
    int w,
    int h,
    int ch,
    int stride_px,
    const uint8_t* interior,
    const uint8_t* inpaint_mask,
    const OmniScreentoneInfo& st_info) {

    const int n = w * h;
    auto& ws_pm = get_workspace();
    ws_pm.work.resize(static_cast<size_t>(n) * 3);
    ws_pm.orig.resize(static_cast<size_t>(n) * 3);
    ws_pm.work_l.resize(n);
    ws_pm.orig_l.resize(n);
    ws_pm.work_lf.resize(n);
    ws_pm.orig_lf.resize(n);
    ws_pm.valid.assign(n, 0);
    ws_pm.available.assign(n, 0);
    ws_pm.valid_2x2.assign(n, 0);
    auto& work = ws_pm.work;
    auto& orig = ws_pm.orig;
    auto& work_l = ws_pm.work_l;
    auto& orig_l = ws_pm.orig_l;
    auto& work_lf = ws_pm.work_lf;
    auto& orig_lf = ws_pm.orig_lf;
    auto& valid = ws_pm.valid;
    auto& available = ws_pm.available;
    auto& valid_2x2 = ws_pm.valid_2x2;

    for (int y = 0; y < h; ++y) {
        const uint8_t* row = img + y * stride_px * ch;
        for (int x = 0; x < w; ++x) {
            const int i = y * w + x;
            const uint8_t r = row[x * ch + 0], g = row[x * ch + 1], b = row[x * ch + 2];
            orig[i * 3 + 0] = work[i * 3 + 0] = r;
            orig[i * 3 + 1] = work[i * 3 + 1] = g;
            orig[i * 3 + 2] = work[i * 3 + 2] = b;
            const uint8_t lv = static_cast<uint8_t>((77u * r + 150u * g + 29u * b) >> 8);
            orig_l[i] = work_l[i] = lv;
            orig_lf[i] = work_lf[i] = static_cast<float>(lv);
            if (interior[i] != 0 && inpaint_mask[i] == 0) {
                valid[i] = 1;
                available[i] = 1;
            }
        }
    }
    for (int y = 0; y + 1 < h; ++y) {
        const int off = y * w;
        for (int x = 0; x + 1 < w; ++x) {
            const int i = off + x;
            valid_2x2[i] = valid[i] & valid[i + 1] & valid[i + w] & valid[i + w + 1];
        }
    }

    std::vector<int> onion_order;
    onion_order.reserve(n / 8);
    ws_pm.queued.assign(n, 0);
    auto& queued = ws_pm.queued;
    for (int i = 0; i < n; ++i) {
        if (interior[i] != 0 && inpaint_mask[i] != 0) {
            const int x = i % w;
            const int y = i / w;
            if ((x > 0 && valid[i - 1]) || (x + 1 < w && valid[i + 1]) ||
                (y > 0 && valid[i - w]) || (y + 1 < h && valid[i + w])) {
                queued[i] = 1;
                onion_order.push_back(i);
            }
        }
    }
    size_t head = 0;
    while (head < onion_order.size()) {
        const int idx = onion_order[head++];
        const int x = idx % w;
        const int y = idx / w;
        const int nbs[4] = {
            x > 0 ? idx - 1 : -1,
            x + 1 < w ? idx + 1 : -1,
            y > 0 ? idx - w : -1,
            y + 1 < h ? idx + w : -1
        };
        for (int nb : nbs) {
            if (nb >= 0 && interior[nb] != 0 && inpaint_mask[nb] != 0 && !queued[nb]) {
                queued[nb] = 1;
                onion_order.push_back(nb);
            }
        }
    }
    for (int i = 0; i < n; ++i) {
        if (interior[i] != 0 && inpaint_mask[i] != 0 && !queued[i]) {
            onion_order.push_back(i);
        }
    }
    if (onion_order.empty()) return;

    // Stage 1: Sample up to 12 textured clean interior patches (5x5) to empirically verify
    // exact lattice shift vectors (< 0.4 ms)
    struct SamplePt { int x, y; };
    std::vector<SamplePt> samples;
    samples.reserve(12);
    const int step_y = std::max(8, h / 6);
    const int step_x = std::max(8, w / 6);
    for (int sy = 12; sy + 12 < h && samples.size() < 12; sy += step_y) {
        for (int sx = 12; sx + 12 < w && samples.size() < 12; sx += step_x) {
            bool all_ok = true;
            int min_l = 255, max_l = 0;
            for (int dy = -2; dy <= 2 && all_ok; ++dy) {
                for (int dx = -2; dx <= 2; ++dx) {
                    const int i = (sy + dy) * w + (sx + dx);
                    if (!valid[i]) { all_ok = false; break; }
                    int lv = orig_l[i];
                    if (lv < min_l) min_l = lv;
                    if (lv > max_l) max_l = lv;
                }
            }
            if (all_ok && (max_l - min_l) >= 25) {
                samples.push_back({sx, sy});
            }
        }
    }

    const float th = st_info.angle_deg * (kPi / 180.0f);
    const float period = std::clamp(st_info.period_px, 2.5f, 10.0f);
    const float p1x = period * std::cos(th);
    const float p1y = period * std::sin(th);
    const float p2x = -period * std::sin(th);
    const float p2y = period * std::cos(th);

    struct VerifiedShift {
        float fx, fy;
        int ix, iy;
        uint8_t is_int;
        float score;
    };
    std::vector<VerifiedShift> verified_shifts;
    verified_shifts.reserve(64);

    // Candidate integer offsets from k*p1 + m*p2 (k,m in [-6..6], +/-1 refinement for |k|+|m|<=3)
    std::vector<std::pair<int, int>> cand_ints;
    cand_ints.reserve(220);
    for (int m = -6; m <= 6; ++m) {
        for (int k = -6; k <= 6; ++k) {
            if (k == 0 && m == 0) continue;
            const float fx = static_cast<float>(k) * p1x + static_cast<float>(m) * p2x;
            const float fy = static_cast<float>(k) * p1y + static_cast<float>(m) * p2y;
            if (fx * fx + fy * fy > 38.0f * 38.0f) continue;
            const int ix = static_cast<int>(std::lround(fx));
            const int iy = static_cast<int>(std::lround(fy));
            if (std::abs(k) + std::abs(m) <= 3) {
                for (int ry = -1; ry <= 1; ++ry) {
                    for (int rx = -1; rx <= 1; ++rx) {
                        const int cx = ix + rx, cy = iy + ry;
                        if (cx * cx + cy * cy >= 9) cand_ints.emplace_back(cx, cy);
                    }
                }
            } else if (ix * ix + iy * iy >= 9) {
                cand_ints.emplace_back(ix, iy);
            }
        }
    }
    std::sort(cand_ints.begin(), cand_ints.end());
    cand_ints.erase(std::unique(cand_ints.begin(), cand_ints.end()), cand_ints.end());

    if (!samples.empty()) {
        float min_int_ssd = 1e9f;
        for (const auto& ci : cand_ints) {
            const int dx = ci.first, dy = ci.second;
            int total_sq = 0, total_cnt = 0;
            int valid_sp = 0;
            for (const auto& sp : samples) {
                const int qx = sp.x + dx, qy = sp.y + dy;
                if (qx < 3 || qx + 3 >= w || qy < 3 || qy + 3 >= h || !valid[qy * w + qx]) continue;
                bool ok = true;
                int sq = 0;
                for (int oy = -2; oy <= 2 && ok; ++oy) {
                    const uint8_t* p_row = orig_l.data() + (sp.y + oy) * w + sp.x;
                    const uint8_t* q_row = orig_l.data() + (qy + oy) * w + qx;
                    const uint8_t* v_row = valid.data() + (qy + oy) * w + qx;
                    if (v_row[-2] & v_row[-1] & v_row[0] & v_row[1] & v_row[2]) {
                        int d0 = static_cast<int>(p_row[-2]) - static_cast<int>(q_row[-2]);
                        int d1 = static_cast<int>(p_row[-1]) - static_cast<int>(q_row[-1]);
                        int d2 = static_cast<int>(p_row[0]) - static_cast<int>(q_row[0]);
                        int d3 = static_cast<int>(p_row[1]) - static_cast<int>(q_row[1]);
                        int d4 = static_cast<int>(p_row[2]) - static_cast<int>(q_row[2]);
                        sq += d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3 + d4 * d4;
                    } else {
                        ok = false;
                    }
                }
                if (ok) {
                    total_sq += sq;
                    total_cnt += 25;
                    valid_sp++;
                    if (valid_sp == 4 && total_sq > 240 * 100) break;
                }
            }
            if (total_cnt >= 75) {
                const float mean_ssd = static_cast<float>(total_sq) / static_cast<float>(total_cnt);
                const float dist2 = static_cast<float>(dx * dx + dy * dy);
                if (mean_ssd < min_int_ssd) min_int_ssd = mean_ssd;
                if (mean_ssd < 180.0f) {
                    verified_shifts.push_back({static_cast<float>(dx), static_cast<float>(dy), dx, dy, 1,
                                               mean_ssd + 0.005f * dist2});
                }
            }
        }
        if (min_int_ssd > 45.0f) {
            for (int m = -2; m <= 2; ++m) {
                for (int k = -2; k <= 2; ++k) {
                    if (k == 0 && m == 0) continue;
                    const float fx = static_cast<float>(k) * p1x + static_cast<float>(m) * p2x;
                    const float fy = static_cast<float>(k) * p1y + static_cast<float>(m) * p2y;
                    const float d2 = fx * fx + fy * fy;
                    if (d2 < 9.0f || d2 > 18.0f * 18.0f) continue;
                    const int ix = static_cast<int>(std::lround(fx));
                    const int iy = static_cast<int>(std::lround(fy));
                    if (std::abs(fx - ix) + std::abs(fy - iy) < 0.15f) continue;
                    float total_sq = 0.0f;
                    int total_cnt = 0;
                    for (const auto& sp : samples) {
                        const float tx = static_cast<float>(sp.x) + fx;
                        const float ty = static_cast<float>(sp.y) + fy;
                        const int x0 = static_cast<int>(std::floor(tx));
                        const int y0 = static_cast<int>(std::floor(ty));
                        if (x0 < 2 || x0 + 4 >= w || y0 < 2 || y0 + 4 >= h) continue;
                        const float ax = tx - static_cast<float>(x0);
                        const float ay = ty - static_cast<float>(y0);
                        const float w00 = (1.0f - ax) * (1.0f - ay), w10 = ax * (1.0f - ay);
                        const float w01 = (1.0f - ax) * ay, w11 = ax * ay;
                        bool ok = true;
                        float sq = 0.0f;
                        for (int oy = -2; oy <= 2 && ok; ++oy) {
                            for (int ox = -2; ox <= 2; ++ox) {
                                const int idx00 = (y0 + oy) * w + (x0 + ox);
                                if (!valid[idx00] || !valid[idx00 + 1] || !valid[idx00 + w] || !valid[idx00 + w + 1]) {
                                    ok = false; break;
                                }
                                const float bv = w00 * orig_l[idx00] + w10 * orig_l[idx00 + 1] +
                                                 w01 * orig_l[idx00 + w] + w11 * orig_l[idx00 + w + 1];
                                const float d = static_cast<float>(orig_l[(sp.y + oy) * w + (sp.x + ox)]) - bv;
                                sq += d * d;
                            }
                        }
                        if (ok) { total_sq += sq; total_cnt += 25; }
                    }
                    if (total_cnt >= 75) {
                        const float mean_ssd = total_sq / static_cast<float>(total_cnt);
                        if (mean_ssd < 150.0f) {
                            verified_shifts.push_back({fx, fy, ix, iy, 0, mean_ssd + 0.005f * d2});
                        }
                    }
                }
            }
        }
        std::sort(verified_shifts.begin(), verified_shifts.end(),
                  [](const VerifiedShift& a, const VerifiedShift& b) { return a.score < b.score; });
        if (verified_shifts.size() > 6) verified_shifts.resize(6);

        // 0.25-px sub-pixel refinement on top shifts only when integer SSD > 45
        if (min_int_ssd > 45.0f) {
            const int n_refine = std::min<int>(static_cast<int>(verified_shifts.size()), 3);
            for (int ri = 0; ri < n_refine; ++ri) {
                const float d2_r = verified_shifts[ri].fx * verified_shifts[ri].fx + verified_shifts[ri].fy * verified_shifts[ri].fy;
                if ((verified_shifts[ri].score - 0.005f * d2_r) <= 12.0f) continue;
                float best_fx = verified_shifts[ri].fx;
                float best_fy = verified_shifts[ri].fy;
                float best_sc = verified_shifts[ri].score;
                const float cx0 = best_fx, cy0 = best_fy;
                for (int ry = -2; ry <= 2; ++ry) {
                    for (int rx = -2; rx <= 2; ++rx) {
                        if (rx == 0 && ry == 0) continue;
                        const float tfx = cx0 + rx * 0.25f;
                        const float tfy = cy0 + ry * 0.25f;
                        float total_sq = 0.0f;
                        int total_cnt = 0;
                        for (const auto& sp : samples) {
                            const float tx = static_cast<float>(sp.x) + tfx;
                            const float ty = static_cast<float>(sp.y) + tfy;
                            const int x0 = static_cast<int>(std::floor(tx));
                            const int y0 = static_cast<int>(std::floor(ty));
                            if (x0 < 1 || x0 + 3 >= w || y0 < 1 || y0 + 3 >= h) continue;
                            const float ax = tx - static_cast<float>(x0);
                            const float ay = ty - static_cast<float>(y0);
                            const float w00 = (1.0f - ax) * (1.0f - ay), w10 = ax * (1.0f - ay);
                            const float w01 = (1.0f - ax) * ay, w11 = ax * ay;
                            bool ok = true;
                            float sq = 0.0f;
                            for (int oy = -1; oy <= 1 && ok; ++oy) {
                                for (int ox = -1; ox <= 1; ++ox) {
                                    const int idx00 = (y0 + oy) * w + (x0 + ox);
                                    if (!valid[idx00] || !valid[idx00 + 1] || !valid[idx00 + w] || !valid[idx00 + w + 1]) {
                                        ok = false; break;
                                    }
                                    const float bv = w00 * orig_l[idx00] + w10 * orig_l[idx00 + 1] +
                                                     w01 * orig_l[idx00 + w] + w11 * orig_l[idx00 + w + 1];
                                    const float d = static_cast<float>(orig_l[(sp.y + oy) * w + (sp.x + ox)]) - bv;
                                    sq += d * d;
                                }
                            }
                            if (ok) { total_sq += sq; total_cnt += 9; }
                        }
                        if (total_cnt >= 27) {
                            const float sc = total_sq / static_cast<float>(total_cnt) + 0.005f * (tfx * tfx + tfy * tfy);
                            if (sc < best_sc) {
                                best_sc = sc;
                                best_fx = tfx;
                                best_fy = tfy;
                            }
                        }
                    }
                }
                if (best_sc < verified_shifts[ri].score) {
                    verified_shifts[ri] = {best_fx, best_fy, static_cast<int>(std::lround(best_fx)),
                                           static_cast<int>(std::lround(best_fy)), 0, best_sc};
                }
            }
            std::sort(verified_shifts.begin(), verified_shifts.end(),
                      [](const VerifiedShift& a, const VerifiedShift& b) { return a.score < b.score; });
        }
    }

    if (verified_shifts.empty()) {
        for (int m = -4; m <= 4; ++m) {
            for (int k = -4; k <= 4; ++k) {
                if (k == 0 && m == 0) continue;
                const float fx = static_cast<float>(k) * p1x + static_cast<float>(m) * p2x;
                const float fy = static_cast<float>(k) * p1y + static_cast<float>(m) * p2y;
                const float d2 = fx * fx + fy * fy;
                if (d2 >= 9.0f && d2 <= 32.0f * 32.0f) {
                    verified_shifts.push_back({fx, fy, static_cast<int>(std::lround(fx)),
                                               static_cast<int>(std::lround(fy)), 0, d2});
                }
            }
        }
        std::sort(verified_shifts.begin(), verified_shifts.end(),
                  [](const VerifiedShift& a, const VerifiedShift& b) { return a.score < b.score; });
        if (verified_shifts.size() > 16) verified_shifts.resize(16);
    }

    constexpr int kPatchR = 2; // 5x5 luma patch
    auto eval_patch_ssd = [&](int x, int y, int sx, int sy, float& out_ssd) -> bool {
        if (sx < 0 || sx >= w || sy < 0 || sy >= h || valid[sy * w + sx] == 0) return false;
        if (x >= 2 && x + 2 < w && y >= 2 && y + 2 < h &&
            sx >= 2 && sx + 2 < w && sy >= 2 && sy + 2 < h) {
            int sum_sq = 0;
            int weight_sum = 0;
            for (int dy = -2; dy <= 2; ++dy) {
                const uint8_t* wrow = work_l.data() + (y + dy) * w + x;
                const uint8_t* orow = orig_l.data() + (sy + dy) * w + sx;
                const uint8_t* arow = available.data() + (y + dy) * w + x;
                const uint8_t* vp = valid.data() + (y + dy) * w + x;
                const uint8_t* vq = valid.data() + (sy + dy) * w + sx;
                if ((arow[-2] & arow[-1] & arow[0] & arow[1] & arow[2] &
                     vq[-2] & vq[-1] & vq[0] & vq[1] & vq[2]) != 0) {
                    const int w0 = vp[-2] ? 2 : 1;
                    const int w1 = vp[-1] ? 2 : 1;
                    const int w2 = vp[0] ? 2 : 1;
                    const int w3 = vp[1] ? 2 : 1;
                    const int w4 = vp[2] ? 2 : 1;
                    const int d0 = static_cast<int>(wrow[-2]) - static_cast<int>(orow[-2]);
                    const int d1 = static_cast<int>(wrow[-1]) - static_cast<int>(orow[-1]);
                    const int d2 = static_cast<int>(wrow[0]) - static_cast<int>(orow[0]);
                    const int d3 = static_cast<int>(wrow[1]) - static_cast<int>(orow[1]);
                    const int d4 = static_cast<int>(wrow[2]) - static_cast<int>(orow[2]);
                    sum_sq += w0 * d0 * d0 + w1 * d1 * d1 + w2 * d2 * d2 + w3 * d3 * d3 + w4 * d4 * d4;
                    weight_sum += w0 + w1 + w2 + w3 + w4;
                } else {
                    for (int dx = -2; dx <= 2; ++dx) {
                        if (arow[dx] == 0 || vq[dx] == 0) continue;
                        const int wgt = (vp[dx] != 0) ? 2 : 1;
                        const int d = static_cast<int>(wrow[dx]) - static_cast<int>(orow[dx]);
                        sum_sq += wgt * d * d;
                        weight_sum += wgt;
                    }
                }
            }
            if (weight_sum < 3) return false;
            out_ssd = static_cast<float>(sum_sq) / static_cast<float>(weight_sum);
            return true;
        }
        int sum_sq = 0;
        int weight_sum = 0;
        for (int dy = -kPatchR; dy <= kPatchR; ++dy) {
            const int py = y + dy, qy = sy + dy;
            if (py < 0 || py >= h || qy < 0 || qy >= h) continue;
            const uint8_t* wrow = work_l.data() + py * w;
            const uint8_t* orow = orig_l.data() + qy * w;
            const uint8_t* arow = available.data() + py * w;
            const uint8_t* vrow_p = valid.data() + py * w;
            const uint8_t* vrow_q = valid.data() + qy * w;
            for (int dx = -kPatchR; dx <= kPatchR; ++dx) {
                const int px = x + dx, qx = sx + dx;
                if (px < 0 || px >= w || qx < 0 || qx >= w) continue;
                if (arow[px] == 0 || vrow_q[qx] == 0) continue;
                const int wgt = (vrow_p[px] != 0) ? 2 : 1;
                const int d = static_cast<int>(wrow[px]) - static_cast<int>(orow[qx]);
                sum_sq += wgt * d * d;
                weight_sum += wgt;
            }
        }
        if (weight_sum < 3) return false;
        out_ssd = static_cast<float>(sum_sq) / static_cast<float>(weight_sum);
        return true;
    };

    auto eval_patch_ssd_fx = [&](int x, int y, float fx, float fy, uint8_t is_int, float& out_ssd) -> bool {
        if (is_int) {
            return eval_patch_ssd(x, y, x + static_cast<int>(std::lround(fx)),
                                  y + static_cast<int>(std::lround(fy)), out_ssd);
        }
        const float tx = static_cast<float>(x) + fx;
        const float ty = static_cast<float>(y) + fy;
        const int x0 = static_cast<int>(std::floor(tx));
        const int y0 = static_cast<int>(std::floor(ty));
        if (x0 < 0 || x0 + 1 >= w || y0 < 0 || y0 + 1 >= h) return false;
        const int cidx = y0 * w + x0;
        if (!valid[cidx] || !valid[cidx + 1] || !valid[cidx + w] || !valid[cidx + w + 1]) {
            return eval_patch_ssd(x, y, static_cast<int>(std::lround(tx)),
                                  static_cast<int>(std::lround(ty)), out_ssd);
        }
        const float ax = tx - static_cast<float>(x0);
        const float ay = ty - static_cast<float>(y0);
        const float w00 = (1.0f - ax) * (1.0f - ay), w10 = ax * (1.0f - ay);
        const float w01 = (1.0f - ax) * ay, w11 = ax * ay;
        float sum_sq = 0.0f;
        int weight_sum = 0;
        if (x >= 2 && x + 2 < w && y >= 2 && y + 2 < h &&
            x0 >= 2 && x0 + 3 < w && y0 >= 2 && y0 + 3 < h) {
            for (int dy = -2; dy <= 2; ++dy) {
                const float* wrow = work_lf.data() + (y + dy) * w + x;
                const float* orow0 = orig_lf.data() + (y0 + dy) * w + x0;
                const float* orow1 = orig_lf.data() + (y0 + dy + 1) * w + x0;
                const uint8_t* arow = available.data() + (y + dy) * w + x;
                const uint8_t* vp = valid.data() + (y + dy) * w + x;
                const uint8_t* vq = valid_2x2.data() + (y0 + dy) * w + x0;
                if ((arow[-2] & arow[-1] & arow[0] & arow[1] & arow[2] &
                     vq[-2] & vq[-1] & vq[0] & vq[1] & vq[2]) != 0) {
                    const float w0 = static_cast<float>(1 + vp[-2]);
                    const float w1 = static_cast<float>(1 + vp[-1]);
                    const float w2 = static_cast<float>(1 + vp[0]);
                    const float w3 = static_cast<float>(1 + vp[1]);
                    const float w4 = static_cast<float>(1 + vp[2]);
                    const float d0 = wrow[-2] - (w00 * orow0[-2] + w10 * orow0[-1] + w01 * orow1[-2] + w11 * orow1[-1]);
                    const float d1 = wrow[-1] - (w00 * orow0[-1] + w10 * orow0[0] + w01 * orow1[-1] + w11 * orow1[0]);
                    const float d2 = wrow[0] - (w00 * orow0[0] + w10 * orow0[1] + w01 * orow1[0] + w11 * orow1[1]);
                    const float d3 = wrow[1] - (w00 * orow0[1] + w10 * orow0[2] + w01 * orow1[1] + w11 * orow1[2]);
                    const float d4 = wrow[2] - (w00 * orow0[2] + w10 * orow0[3] + w01 * orow1[2] + w11 * orow1[3]);
                    sum_sq += w0 * d0 * d0 + w1 * d1 * d1 + w2 * d2 * d2 + w3 * d3 * d3 + w4 * d4 * d4;
                    weight_sum += (5 + vp[-2] + vp[-1] + vp[0] + vp[1] + vp[2]);
                } else {
                    for (int dx = -2; dx <= 2; ++dx) {
                        if (arow[dx] == 0 || vq[dx] == 0) continue;
                        const int wgt = vp[dx] ? 2 : 1;
                        const float bv = w00 * orow0[dx] + w10 * orow0[dx + 1] +
                                         w01 * orow1[dx] + w11 * orow1[dx + 1];
                        const float d = wrow[dx] - bv;
                        sum_sq += static_cast<float>(wgt) * d * d;
                        weight_sum += wgt;
                    }
                }
            }
        } else {
            for (int dy = -kPatchR; dy <= kPatchR; ++dy) {
                const int py = y + dy, qy = y0 + dy;
                if (py < 0 || py >= h || qy < 0 || qy + 1 >= h) continue;
                const float* wrow = work_lf.data() + py * w;
                const float* orow0 = orig_lf.data() + qy * w;
                const float* orow1 = orig_lf.data() + (qy + 1) * w;
                const uint8_t* arow = available.data() + py * w;
                const uint8_t* vrow_p = valid.data() + py * w;
                const uint8_t* vq = valid_2x2.data() + qy * w;
                for (int dx = -kPatchR; dx <= kPatchR; ++dx) {
                    const int px = x + dx, qx = x0 + dx;
                    if (px < 0 || px >= w || qx < 0 || qx + 1 >= w) continue;
                    if (arow[px] == 0 || vq[qx] == 0) continue;
                    const int wgt = (vrow_p[px] != 0) ? 2 : 1;
                    const float bv = w00 * orow0[qx] + w10 * orow0[qx + 1] +
                                     w01 * orow1[qx] + w11 * orow1[qx + 1];
                    const float d = wrow[px] - bv;
                    sum_sq += static_cast<float>(wgt) * d * d;
                    weight_sum += wgt;
                }
            }
        }
        if (weight_sum < 3) return false;
        out_ssd = sum_sq / static_cast<float>(weight_sum);
        return true;
    };

    auto assign_pixel = [&](int idx, int x, int y, float fx, float fy, uint8_t is_int) {
        if (is_int) {
            const int sx = std::clamp(x + static_cast<int>(std::lround(fx)), 0, w - 1);
            const int sy = std::clamp(y + static_cast<int>(std::lround(fy)), 0, h - 1);
            const int sidx = sy * w + sx;
            work[idx * 3 + 0] = orig[sidx * 3 + 0];
            work[idx * 3 + 1] = orig[sidx * 3 + 1];
            work[idx * 3 + 2] = orig[sidx * 3 + 2];
            work_l[idx] = orig_l[sidx];
            work_lf[idx] = orig_lf[sidx];
        } else {
            const float tx = static_cast<float>(x) + fx;
            const float ty = static_cast<float>(y) + fy;
            const int x0 = static_cast<int>(std::floor(tx));
            const int y0 = static_cast<int>(std::floor(ty));
            if (x0 >= 0 && x0 + 1 < w && y0 >= 0 && y0 + 1 < h) {
                const int i00 = y0 * w + x0, i10 = i00 + 1, i01 = i00 + w, i11 = i01 + 1;
                if (valid_2x2[i00]) {
                    const float ax = tx - static_cast<float>(x0);
                    const float ay = ty - static_cast<float>(y0);
                    const float w00 = (1.0f - ax) * (1.0f - ay), w10 = ax * (1.0f - ay);
                    const float w01 = (1.0f - ax) * ay, w11 = ax * ay;
                    for (int c = 0; c < 3; ++c) {
                        const float v = w00 * orig[i00 * 3 + c] + w10 * orig[i10 * 3 + c] +
                                        w01 * orig[i01 * 3 + c] + w11 * orig[i11 * 3 + c];
                        work[idx * 3 + c] = static_cast<uint8_t>(std::clamp(std::lround(v), 0L, 255L));
                    }
                    const uint8_t lv = static_cast<uint8_t>((77u * work[idx * 3] + 150u * work[idx * 3 + 1] + 29u * work[idx * 3 + 2]) >> 8);
                    work_l[idx] = lv;
                    work_lf[idx] = static_cast<float>(lv);
                    return;
                }
            }
            const int sx = std::clamp(static_cast<int>(std::lround(tx)), 0, w - 1);
            const int sy = std::clamp(static_cast<int>(std::lround(ty)), 0, h - 1);
            const int sidx = sy * w + sx;
            work[idx * 3 + 0] = orig[sidx * 3 + 0];
            work[idx * 3 + 1] = orig[sidx * 3 + 1];
            work[idx * 3 + 2] = orig[sidx * 3 + 2];
            work_l[idx] = orig_l[sidx];
            work_lf[idx] = orig_lf[sidx];
        }
    };

    ws_pm.off_fx.assign(n, 0.0f);
    ws_pm.off_fy.assign(n, 0.0f);
    ws_pm.off_is_int.assign(n, 0);
    ws_pm.best_ssd.assign(n, 1e12f);
    auto& off_fx = ws_pm.off_fx;
    auto& off_fy = ws_pm.off_fy;
    auto& off_is_int = ws_pm.off_is_int;
    auto& best_ssd = ws_pm.best_ssd;

    for (int idx : onion_order) {
        const int x = idx % w;
        const int y = idx / w;

        float b_fx = 0.0f, b_fy = 0.0f;
        uint8_t b_int = 0;
        float b_ssd = 1e12f;
        bool found = false;

        float tried_fx[4] = {};
        float tried_fy[4] = {};
        int tried_cnt = 0;

        const int nbs[4] = {
            x > 0 ? idx - 1 : -1,
            x + 1 < w ? idx + 1 : -1,
            y > 0 ? idx - w : -1,
            y + 1 < h ? idx + w : -1
        };
        for (int nb : nbs) {
            if (nb >= 0 && available[nb] != 0 && inpaint_mask[nb] != 0) {
                const float nfx = off_fx[nb];
                const float nfy = off_fy[nb];
                if (nfx == 0.0f && nfy == 0.0f) continue;
                bool seen = false;
                for (int ti = 0; ti < tried_cnt; ++ti) {
                    if (tried_fx[ti] == nfx && tried_fy[ti] == nfy) { seen = true; break; }
                }
                if (seen) continue;
                tried_fx[tried_cnt] = nfx;
                tried_fy[tried_cnt] = nfy;
                tried_cnt++;
                float ssd = 0.0f;
                if (eval_patch_ssd_fx(x, y, nfx, nfy, off_is_int[nb], ssd) && ssd < b_ssd) {
                    b_ssd = ssd;
                    b_fx = nfx;
                    b_fy = nfy;
                    b_int = off_is_int[nb];
                    found = true;
                }
            }
        }

        if (!found || b_ssd > 28.0f) {
            for (const auto& vs : verified_shifts) {
                bool seen = false;
                for (int ti = 0; ti < tried_cnt; ++ti) {
                    if (tried_fx[ti] == vs.fx && tried_fy[ti] == vs.fy) { seen = true; break; }
                }
                if (seen) continue;
                float ssd = 0.0f;
                if (eval_patch_ssd_fx(x, y, vs.fx, vs.fy, vs.is_int, ssd) && ssd < b_ssd) {
                    b_ssd = ssd;
                    b_fx = vs.fx;
                    b_fy = vs.fy;
                    b_int = vs.is_int;
                    found = true;
                    if (b_ssd < 20.0f) break;
                }
            }
        }

        if (!found) {
            for (int mul = 2; mul <= 4 && !found && !verified_shifts.empty(); ++mul) {
                for (size_t vi = 0; vi < std::min<size_t>(verified_shifts.size(), 4); ++vi) {
                    const float mfx = verified_shifts[vi].fx * mul;
                    const float mfy = verified_shifts[vi].fy * mul;
                    const int sx = x + static_cast<int>(std::lround(mfx));
                    const int sy = y + static_cast<int>(std::lround(mfy));
                    if (sx >= 0 && sx < w && sy >= 0 && sy < h && valid[sy * w + sx] != 0) {
                        b_fx = mfx;
                        b_fy = mfy;
                        b_int = verified_shifts[vi].is_int;
                        b_ssd = 1e5f;
                        found = true;
                        break;
                    }
                }
            }
            if (!found && verified_shifts.size() >= 2) {
                for (int b = -2; b <= 2 && !found; ++b) {
                    for (int a = -2; a <= 2 && !found; ++a) {
                        if (std::abs(a) + std::abs(b) < 2) continue;
                        const float mfx = a * verified_shifts[0].fx + b * verified_shifts[1].fx;
                        const float mfy = a * verified_shifts[0].fy + b * verified_shifts[1].fy;
                        const int sx = x + static_cast<int>(std::lround(mfx));
                        const int sy = y + static_cast<int>(std::lround(mfy));
                        if (sx >= 0 && sx < w && sy >= 0 && sy < h && valid[sy * w + sx] != 0) {
                            b_fx = mfx;
                            b_fy = mfy;
                            b_int = (verified_shifts[0].is_int && verified_shifts[1].is_int) ? 1 : 0;
                            b_ssd = 1e5f;
                            found = true;
                            break;
                        }
                    }
                }
            }
            for (int rad = 4; rad <= 20 && !found; rad += 4) {
                const int dirs[4][2] = {{rad, 0}, {-rad, 0}, {0, rad}, {0, -rad}};
                for (int d = 0; d < 4; ++d) {
                    const int sx = x + dirs[d][0], sy = y + dirs[d][1];
                    if (sx >= 0 && sx < w && sy >= 0 && sy < h && valid[sy * w + sx] != 0) {
                        b_fx = static_cast<float>(dirs[d][0]);
                        b_fy = static_cast<float>(dirs[d][1]);
                        b_int = 1;
                        b_ssd = 1e6f;
                        found = true;
                        break;
                    }
                }
            }
        }

        if (found) {
            off_fx[idx] = b_fx;
            off_fy[idx] = b_fy;
            off_is_int[idx] = b_int;
            best_ssd[idx] = b_ssd;
            assign_pixel(idx, x, y, b_fx, b_fy, b_int);
        }
        available[idx] = 1;
    }

    {
        const int count = static_cast<int>(onion_order.size());
        for (int k = count - 1; k >= 0; --k) {
            const int idx = onion_order[k];
            if (best_ssd[idx] <= 36.0f) continue;
            const int x = idx % w;
            const int y = idx / w;

            const int nbs[2] = {
                x + 1 < w ? idx + 1 : -1,
                y + 1 < h ? idx + w : -1
            };
            float last_fx = -1e9f, last_fy = -1e9f;
            for (int nb : nbs) {
                if (nb < 0 || inpaint_mask[nb] == 0) continue;
                const float nfx = off_fx[nb];
                const float nfy = off_fy[nb];
                if ((nfx == 0.0f && nfy == 0.0f) || (nfx == last_fx && nfy == last_fy)) continue;
                last_fx = nfx;
                last_fy = nfy;
                float ssd = 0.0f;
                if (eval_patch_ssd_fx(x, y, nfx, nfy, off_is_int[nb], ssd) && ssd < best_ssd[idx]) {
                    best_ssd[idx] = ssd;
                    off_fx[idx] = nfx;
                    off_fy[idx] = nfy;
                    off_is_int[idx] = off_is_int[nb];
                }
            }
            if (best_ssd[idx] > 45.0f && !verified_shifts.empty()) {
                for (size_t p = 0; p < std::min<size_t>(verified_shifts.size(), 2); ++p) {
                    float ssd = 0.0f;
                    if (eval_patch_ssd_fx(x, y, verified_shifts[p].fx, verified_shifts[p].fy,
                                          verified_shifts[p].is_int, ssd) && ssd < best_ssd[idx]) {
                        best_ssd[idx] = ssd;
                        off_fx[idx] = verified_shifts[p].fx;
                        off_fy[idx] = verified_shifts[p].fy;
                        off_is_int[idx] = verified_shifts[p].is_int;
                    }
                }
            }
            assign_pixel(idx, x, y, off_fx[idx], off_fy[idx], off_is_int[idx]);
        }
    }

    for (int idx : onion_order) {
        const int x = idx % w;
        const int y = idx / w;
        uint8_t* dst = img + (y * stride_px + x) * ch;
        dst[0] = work[idx * 3 + 0];
        dst[1] = work[idx * 3 + 1];
        dst[2] = work[idx * 3 + 2];
    }
}

void estimate_paper_ink_rgb(const uint8_t* data, int stride_px, int ch,
                            const uint8_t* interior, const uint8_t* text_mask,
                            int rw, int rh, int rx0, int ry0, int is_inverted,
                            uint8_t& pr, uint8_t& pg, uint8_t& pb,
                            uint8_t& ir, uint8_t& ig, uint8_t& ib) {
    uint64_t p_r = 0, p_g = 0, p_b = 0, p_cnt = 0;
    uint64_t i_r = 0, i_g = 0, i_b = 0, i_cnt = 0;
    for (int ly = 0; ly < rh; ++ly) {
        const uint8_t* row = data + ((ry0 + ly) * stride_px + rx0) * ch;
        for (int lx = 0; lx < rw; ++lx) {
            const int idx = ly * rw + lx;
            if (interior[idx] == 0) continue;
            const uint8_t* px = row + lx * ch;
            if (text_mask && text_mask[idx] != 0) {
                i_r += px[0]; i_g += px[1]; i_b += px[2]; i_cnt++;
            } else {
                p_r += px[0]; p_g += px[1]; p_b += px[2]; p_cnt++;
            }
        }
    }
    if (p_cnt > 0) {
        pr = static_cast<uint8_t>(p_r / p_cnt);
        pg = static_cast<uint8_t>(p_g / p_cnt);
        pb = static_cast<uint8_t>(p_b / p_cnt);
    } else {
        pr = pg = pb = is_inverted ? 24 : 245;
    }
    if (i_cnt > 0) {
        ir = static_cast<uint8_t>(i_r / i_cnt);
        ig = static_cast<uint8_t>(i_g / i_cnt);
        ib = static_cast<uint8_t>(i_b / i_cnt);
    } else {
        ir = ig = ib = is_inverted ? 245 : 20;
    }
}

} // namespace

// Persistent 3-worker pool (spawned once per process, zero per-page thread creation overhead)
namespace {
class PersistentPool {
public:
    static PersistentPool& instance() {
        static PersistentPool pool;
        return pool;
    }

    template <typename Fn>
    void parallel_for(size_t count, Fn&& fn) {
        if (count <= 1) {
            if (count == 1) fn(0);
            return;
        }
        std::unique_lock<std::mutex> run_lk(run_mu_, std::try_to_lock);
        if (!run_lk.owns_lock()) {
            for (size_t i = 0; i < count; ++i) fn(i);
            return;
        }
        std::unique_lock<std::mutex> lk(mu_);
        task_fn_ = [&](size_t i) { fn(i); };
        total_ = count;
        next_idx_ = 0;
        active_workers_ = kWorkers;
        gen_++;
        cv_start_.notify_all();
        lk.unlock();

        // Main thread also processes work items
        while (true) {
            size_t idx = 0;
            {
                std::lock_guard<std::mutex> g(mu_);
                if (next_idx_ >= total_) break;
                idx = next_idx_++;
            }
            fn(idx);
        }

        std::unique_lock<std::mutex> lk2(mu_);
        cv_done_.wait(lk2, [&]() { return active_workers_ == 0; });
    }

private:
    static constexpr int kWorkers = 3;
    std::mutex run_mu_;
    std::mutex mu_;
    std::condition_variable cv_start_;
    std::condition_variable cv_done_;
    std::vector<std::thread> threads_;
    std::function<void(size_t)> task_fn_;
    size_t total_ = 0;
    size_t next_idx_ = 0;
    uint64_t gen_ = 0;
    int active_workers_ = 0;
    bool stop_ = false;

    PersistentPool() {
        threads_.reserve(kWorkers);
        for (int w = 0; w < kWorkers; ++w) {
            threads_.emplace_back([this]() {
                uint64_t my_gen = 0;
                while (true) {
                    std::function<void(size_t)> local_fn;
                    {
                        std::unique_lock<std::mutex> lk(mu_);
                        cv_start_.wait(lk, [&]() { return stop_ || gen_ != my_gen; });
                        if (stop_) return;
                        my_gen = gen_;
                        local_fn = task_fn_;
                    }
                    while (true) {
                        size_t idx = 0;
                        {
                            std::lock_guard<std::mutex> g(mu_);
                            if (next_idx_ >= total_) break;
                            idx = next_idx_++;
                        }
                        local_fn(idx);
                    }
                    {
                        std::lock_guard<std::mutex> g(mu_);
                        if (--active_workers_ == 0) {
                            cv_done_.notify_one();
                        }
                    }
                }
            });
        }
    }

    ~PersistentPool() {
        {
            std::lock_guard<std::mutex> g(mu_);
            stop_ = true;
            cv_start_.notify_all();
        }
        for (auto& t : threads_) {
            if (t.joinable()) t.join();
        }
    }
};
} // namespace

extern "C" int32_t omniink_route_a_process_page(
    const OmniImageView* page,
    int32_t run_inpaint,
    OmniSegmentResult* out_seg,
    OmniInpaintResult* out_inpaint) {

    if (!page || !page->data || page->width <= 0 || page->height <= 0 ||
        (page->channels != 3 && page->channels != 4) || !out_seg) {
        return OMNI_STATUS_ERROR;
    }

    const auto t0 = std::chrono::steady_clock::now();
    std::memset(out_seg, 0, sizeof(OmniSegmentResult));
    if (out_inpaint) {
        std::memset(out_inpaint, 0, sizeof(OmniInpaintResult));
    }

    const int w = page->width;
    const int h = page->height;
    const int ch = page->channels;
    const int n = w * h;

    auto& ws = get_workspace();
    ws.luma.resize(n);
    auto& luma = ws.luma;
    if (n >= 200000 && h >= 16) {
        PersistentPool::instance().parallel_for(4, [&](size_t s) {
            int y0 = (static_cast<int>(s) * h) / 4;
            int y1 = (static_cast<int>(s + 1) * h) / 4;
            compute_luma_strip(page->data, w, y0, y1, ch, luma.data());
        });
    } else {
        compute_luma(page->data, w, h, ch, luma.data());
    }

    const bool need_inv = has_dark_regions_4x(luma.data(), w, h);

    auto& dark_barrier = ws.dark_barrier;
    auto& light_barrier = ws.light_barrier;
    auto& closed_dark = ws.closed_dark;
    auto& closed_light = ws.closed_light;
    std::vector<RawBubbleCandidate> cands_bright;
    std::vector<RawBubbleCandidate> cands_inv;

    uint8_t* out_bmask = static_cast<uint8_t*>(std::malloc(static_cast<size_t>(n)));
    int32_t* out_lmap = static_cast<int32_t*>(std::malloc(static_cast<size_t>(n) * sizeof(int32_t)));
    uint8_t* out_tmask = static_cast<uint8_t*>(std::malloc(static_cast<size_t>(n)));
    uint8_t* cleaned = (run_inpaint && out_inpaint)
                           ? static_cast<uint8_t*>(std::malloc(static_cast<size_t>(n) * ch))
                           : nullptr;
    if (!out_bmask || !out_lmap || !out_tmask || (run_inpaint && out_inpaint && !cleaned)) {
        std::free(out_bmask);
        std::free(out_lmap);
        std::free(out_tmask);
        std::free(cleaned);
        return OMNI_STATUS_ERROR;
    }

    if (n >= 200000 && h >= 48) {
        dark_barrier.resize(n);
        closed_dark.resize(n);
        if (need_inv) {
            light_barrier.resize(n);
            closed_light.resize(n);
        }

        auto& pool = PersistentPool::instance();
        pool.parallel_for(4, [&](size_t s) {
            const int y0 = (static_cast<int>(s) * h) / 4;
            const int y1 = (static_cast<int>(s + 1) * h) / 4;
            const int hy0 = std::max(0, y0 - 11);
            const int hy1 = std::min(h, y1 + 11);
            const int hh = hy1 - hy0;
            const size_t px0 = static_cast<size_t>(y0) * w;
            const size_t px_cnt = static_cast<size_t>(y1 - y0) * w;

            auto& tws = get_workspace();
            tws.strip_bar.resize(static_cast<size_t>(hh) * w);
            build_dark_barrier_strip(luma.data(), w, h, hy0, hy1, tws.strip_bar.data());
            prune_tiny_barrier_range(tws.strip_bar.data(), w, 1, hh - 1);
            std::memcpy(dark_barrier.data() + px0,
                        tws.strip_bar.data() + static_cast<size_t>(y0 - hy0) * w, px_cnt);
            morph_close_exact_r55(tws.strip_bar.data(), w, hh, tws.strip_closed);
            std::memcpy(closed_dark.data() + px0,
                        tws.strip_closed.data() + static_cast<size_t>(y0 - hy0) * w, px_cnt);

            if (need_inv) {
                build_light_barrier_strip(luma.data(), w, hy0, hy1, tws.strip_bar.data());
                std::memcpy(light_barrier.data() + px0,
                            tws.strip_bar.data() + static_cast<size_t>(y0 - hy0) * w, px_cnt);
                morph_close_exact_r55(tws.strip_bar.data(), w, hh, tws.strip_closed);
                std::memcpy(closed_light.data() + px0,
                            tws.strip_closed.data() + static_cast<size_t>(y0 - hy0) * w, px_cnt);
            }

            std::memset(out_bmask + px0, 0, px_cnt);
            std::memset(out_tmask + px0, 0, px_cnt);
            std::memset(out_lmap + px0, 0xFF, px_cnt * sizeof(int32_t));
            if (cleaned) std::memcpy(cleaned + px0 * ch, page->data + px0 * ch, px_cnt * ch);
        });

        if (need_inv) {
            pool.parallel_for(2, [&](size_t ti) {
                if (ti == 0) extract_bubble_candidates_rle(closed_dark.data(), luma.data(), w, h, 0, cands_bright);
                else extract_bubble_candidates_rle(closed_light.data(), luma.data(), w, h, 1, cands_inv);
            });
        } else {
            extract_bubble_candidates_rle(closed_dark.data(), luma.data(), w, h, 0, cands_bright);
        }
    } else {
        std::memset(out_bmask, 0, static_cast<size_t>(n));
        std::memset(out_tmask, 0, static_cast<size_t>(n));
        std::memset(out_lmap, 0xFF, static_cast<size_t>(n) * sizeof(int32_t));
        if (cleaned) std::memcpy(cleaned, page->data, static_cast<size_t>(n) * ch);
        build_dark_barrier_fast(luma.data(), w, h, dark_barrier);
        morph_close_exact_r55(dark_barrier.data(), w, h, closed_dark);
        extract_bubble_candidates_rle(closed_dark.data(), luma.data(), w, h, 0, cands_bright);
        if (need_inv) {
            build_light_barrier_fast(luma.data(), w, h, light_barrier);
            morph_close_exact_r55(light_barrier.data(), w, h, closed_light);
            extract_bubble_candidates_rle(closed_light.data(), luma.data(), w, h, 1, cands_inv);
        }
    }

    struct ProcessedBubble {
        bool valid = false;
        int gx0 = 0, gy0 = 0, cw = 0, ch_h = 0;
        std::vector<uint8_t> crop_mask;
        std::vector<uint8_t> crop_text;
        std::vector<uint8_t> crop_inpainted;
        OmniBubbleBox box{};
    };

    struct CandTask {
        const RawBubbleCandidate* cand;
        const uint8_t* raw_bar;
        const uint8_t* sealed_bar;
    };
    std::vector<CandTask> tasks;
    tasks.reserve(cands_bright.size() + cands_inv.size());
    for (const auto& c : cands_bright) tasks.push_back({&c, dark_barrier.data(), closed_dark.data()});
    for (const auto& c : cands_inv) tasks.push_back({&c, light_barrier.data(), closed_light.data()});
    std::stable_sort(tasks.begin(), tasks.end(), [](const CandTask& a, const CandTask& b) {
        return a.cand->area < b.cand->area;
    });

    const size_t total_cands = tasks.size();
    std::vector<ProcessedBubble> results(total_cands);

    auto run_task = [&](size_t ti) {
        const auto& cand = *tasks[ti].cand;
        const uint8_t* raw_bar = tasks[ti].raw_bar;
        const uint8_t* sealed_bar = tasks[ti].sealed_bar;

        int rx0 = 0, ry0 = 0, rw = 0, rh = 0;
        std::vector<uint8_t> roi_mask;
        recover_bubble_interior_roi(
            cand, raw_bar, sealed_bar, luma.data(), w, h,
            rx0, ry0, rw, rh, roi_mask);

        int tx0 = rw, ty0 = rh, tx1 = 0, ty1 = 0, interior_cnt = 0;
        for (int ly = 0; ly < rh; ++ly) {
            for (int lx = 0; lx < rw; ++lx) {
                if (roi_mask[ly * rw + lx] != 0) {
                    tx0 = std::min(tx0, lx);
                    ty0 = std::min(ty0, ly);
                    tx1 = std::max(tx1, lx + 1);
                    ty1 = std::max(ty1, ly + 1);
                    interior_cnt++;
                }
            }
        }
        if (interior_cnt < 1200 || tx1 <= tx0 || ty1 <= ty0) return;

        const int cw = tx1 - tx0;
        const int ch_h = ty1 - ty0;
        const int gx0 = rx0 + tx0;
        const int gy0 = ry0 + ty0;

        std::vector<uint8_t> crop_rgb(static_cast<size_t>(cw) * ch_h * ch);
        std::vector<uint8_t> crop_mask(static_cast<size_t>(cw) * ch_h);
        for (int ly = 0; ly < ch_h; ++ly) {
            const int gy = gy0 + ly;
            std::memcpy(
                crop_rgb.data() + static_cast<size_t>(ly) * cw * ch,
                page->data + (static_cast<size_t>(gy) * w + gx0) * ch,
                static_cast<size_t>(cw) * ch);
            std::memcpy(
                crop_mask.data() + static_cast<size_t>(ly) * cw,
                roi_mask.data() + (ty0 + ly) * rw + tx0,
                static_cast<size_t>(cw));
        }

        std::vector<uint8_t> crop_text(static_cast<size_t>(cw) * ch_h, 0);
        OmniScreentoneInfo st_info{};
        OmniImageView crop_view{crop_rgb.data(), cw, ch_h, ch};
        omniink_classify_text_and_screentone(
            &crop_view, crop_mask.data(), cand.is_inverted, crop_text.data(), &st_info);

        // Reject empty background pockets or dense speedline pockets trapped between panel borders on multi-candidate pages
        int text_cnt = 0;
        for (uint8_t v : crop_text) if (v != 0) text_cnt++;
        if (total_cands > 1 && text_cnt < 60 && interior_cnt < 50000) {
            return;
        }
        if (total_cands > 1 && interior_cnt > 80000 && text_cnt * 100 > interior_cnt * 42) {
            return;
        }

        uint8_t pr = 245, pg = 245, pb = 245, ir = 20, ig = 20, ib = 20;
        estimate_paper_ink_rgb(
            page->data, w, ch, crop_mask.data(), crop_text.data(),
            cw, ch_h, gx0, gy0, cand.is_inverted,
            pr, pg, pb, ir, ig, ib);

        if (cleaned) {
            std::vector<uint8_t> inpaint_mask;
            dilate_masked(crop_text.data(), crop_mask.data(), cw, ch_h, 3, inpaint_mask);
            if (st_info.has_screentone) {
                inpaint_lattice_patchmatch_crop(
                    crop_rgb.data(), cw, ch_h, ch, cw, crop_mask.data(), inpaint_mask.data(), st_info);
            } else {
                inpaint_harmonic_crop(
                    crop_rgb.data(), cw, ch_h, ch, cw, crop_mask.data(), inpaint_mask.data());
            }
            results[ti].crop_inpainted = std::move(crop_rgb);
        }

        auto& out = results[ti];
        out.valid = true;
        out.gx0 = gx0;
        out.gy0 = gy0;
        out.cw = cw;
        out.ch_h = ch_h;
        out.crop_mask = std::move(crop_mask);
        out.crop_text = std::move(crop_text);
        out.box.x0 = gx0;
        out.box.y0 = gy0;
        out.box.x1 = gx0 + cw;
        out.box.y1 = gy0 + ch_h;
        out.box.score = 1.0f;
        out.box.is_inverted = cand.is_inverted;
        out.box.paper_r = pr; out.box.paper_g = pg; out.box.paper_b = pb;
        out.box.ink_r = ir; out.box.ink_g = ig; out.box.ink_b = ib;
    };

    if (total_cands >= 2) {
        PersistentPool::instance().parallel_for(total_cands, run_task);
    } else if (total_cands == 1) {
        run_task(0);
    }

    std::vector<OmniBubbleBox> final_boxes;
    final_boxes.reserve(total_cands);
    for (size_t ti = 0; ti < total_cands; ++ti) {
        auto& res = results[ti];
        if (!res.valid) continue;

        int interior_cnt = 0;
        int overlap = 0;
        for (int ly = 0; ly < res.ch_h; ++ly) {
            const int gy = res.gy0 + ly;
            for (int lx = 0; lx < res.cw; ++lx) {
                if (res.crop_mask[ly * res.cw + lx] != 0) {
                    interior_cnt++;
                    if (out_lmap[gy * w + (res.gx0 + lx)] >= 0) overlap++;
                }
            }
        }
        if (overlap * 3 > interior_cnt) continue;

        const int32_t bid = static_cast<int32_t>(final_boxes.size());
        for (int ly = 0; ly < res.ch_h; ++ly) {
            const int gy = res.gy0 + ly;
            for (int lx = 0; lx < res.cw; ++lx) {
                const int cidx = ly * res.cw + lx;
                if (res.crop_mask[cidx] != 0) {
                    const int pidx = gy * w + (res.gx0 + lx);
                    out_bmask[pidx] = 255;
                    out_lmap[pidx] = bid;
                    if (res.crop_text[cidx] != 0) {
                        out_tmask[pidx] = 255;
                    }
                    if (cleaned && !res.crop_inpainted.empty()) {
                        for (int c = 0; c < ch; ++c) {
                            cleaned[pidx * ch + c] = res.crop_inpainted[cidx * ch + c];
                        }
                    }
                }
            }
        }
        final_boxes.push_back(res.box);
    }

    OmniBubbleBox* boxes_mem = nullptr;
    if (!final_boxes.empty()) {
        boxes_mem = static_cast<OmniBubbleBox*>(std::malloc(final_boxes.size() * sizeof(OmniBubbleBox)));
        if (!boxes_mem) {
            std::free(out_bmask);
            std::free(out_lmap);
            std::free(out_tmask);
            std::free(cleaned);
            return OMNI_STATUS_ERROR;
        }
        std::memcpy(boxes_mem, final_boxes.data(), final_boxes.size() * sizeof(OmniBubbleBox));
    }

    const auto t1 = std::chrono::steady_clock::now();
    const double elapsed_ms = std::chrono::duration<double, std::milli>(t1 - t0).count();

    out_seg->num_bubbles = static_cast<int32_t>(final_boxes.size());
    out_seg->bubbles = boxes_mem;
    out_seg->bubble_mask = out_bmask;
    out_seg->label_map = out_lmap;
    out_seg->text_mask = out_tmask;
    out_seg->elapsed_ms = elapsed_ms;

    if (out_inpaint) {
        out_inpaint->cleaned_data = cleaned;
        out_inpaint->width = w;
        out_inpaint->height = h;
        out_inpaint->channels = ch;
        out_inpaint->elapsed_ms = elapsed_ms;
    }

    return OMNI_STATUS_OK;
}

extern "C" int32_t omniink_route_a_clean_crop(
    const OmniImageView* crop,
    int32_t is_inverted,
    uint8_t* out_interior_mask_crop,
    uint8_t* out_cleaned_crop,
    double* out_elapsed_ms) {

    if (!crop || !crop->data || crop->width <= 0 || crop->height <= 0 ||
        (crop->channels != 3 && crop->channels != 4) ||
        !out_interior_mask_crop || !out_cleaned_crop) {
        return OMNI_STATUS_ERROR;
    }

    const auto t0 = std::chrono::steady_clock::now();
    const int w = crop->width;
    const int h = crop->height;
    const int ch = crop->channels;
    const int n = w * h;

    std::memset(out_interior_mask_crop, 0, n);
    std::memset(out_cleaned_crop, 0, static_cast<size_t>(n) * 4);

    if (w < 8 || h < 8) {
        if (out_elapsed_ms) *out_elapsed_ms = 0.0;
        return OMNI_STATUS_NOT_BALLOON;
    }

    std::vector<uint8_t> luma(n);
    compute_luma(crop->data, w, h, ch, luma.data());

    int inv = is_inverted;
    if (inv != 0 && inv != 1) {
        int hist[16] = {};
        int cnt = 0;
        for (int y = h / 5; y < (h * 4) / 5; ++y) {
            for (int x = w / 5; x < (w * 4) / 5; ++x) {
                int b = std::clamp(static_cast<int>(luma[y * w + x]) >> 4, 0, 15);
                hist[b]++;
                cnt++;
            }
        }
        int mode_b = 0;
        for (int b = 1; b < 16; ++b) if (hist[b] > hist[mode_b]) mode_b = b;
        int cum = 0, p55_b = 15;
        for (int b = 0; b < 16; ++b) {
            cum += hist[b];
            if (cum >= (cnt * 55) / 100) { p55_b = b; break; }
        }
        inv = ((mode_b + 0.5f) * 16.0f < 112.0f && (p55_b + 0.5f) * 16.0f < 128.0f) ? 1 : 0;
    }

    std::vector<uint8_t> dark_bar, light_bar;
    build_barriers_fast(luma.data(), w, h, inv == 1, dark_bar, light_bar, true);

    std::vector<uint8_t> raw_bar = (inv == 1) ? light_bar : dark_bar;

    // Estimate dominant interior paper RGB to catch broad colored/midtone exterior artwork
    // (like PagePainter.clean()) without breaking halftone screentones.
    {
        int hist[16] = {};
        int ccnt = 0;
        for (int y = h / 5; y < (h * 4) / 5; ++y) {
            for (int x = w / 5; x < (w * 4) / 5; ++x) {
                hist[std::clamp(static_cast<int>(luma[y * w + x]) >> 4, 0, 15)]++;
                ccnt++;
            }
        }
        int target_bin = (inv == 1) ? 0 : 15;
        if (ccnt > 0) {
            if (inv == 0) {
                int cum = 0;
                for (int b = 15; b >= 0; --b) {
                    cum += hist[b];
                    if (cum * 5 >= ccnt) { target_bin = b; break; }
                }
            } else {
                int cum = 0;
                for (int b = 0; b < 16; ++b) {
                    cum += hist[b];
                    if (cum * 5 >= ccnt) { target_bin = b; break; }
                }
            }
        }
        uint64_t sr = 0, sg = 0, sb = 0, sc = 0;
        for (int y = h / 5; y < (h * 4) / 5; ++y) {
            for (int x = w / 5; x < (w * 4) / 5; ++x) {
                int b = std::clamp(static_cast<int>(luma[y * w + x]) >> 4, 0, 15);
                if (std::abs(b - target_bin) <= 1) {
                    const uint8_t* px = crop->data + (y * w + x) * ch;
                    sr += px[0];
                    sg += px[1];
                    sb += px[2];
                    sc++;
                }
            }
        }
        if (sc > 0) {
            const int pr = static_cast<int>(sr / sc);
            const int pg = static_cast<int>(sg / sc);
            const int pb = static_cast<int>(sb / sc);
            for (int y = 0; y < h; ++y) {
                const uint8_t* row = crop->data + y * w * ch;
                for (int x = 0; x < w; ++x) {
                    const int i = y * w + x;
                    if (raw_bar[i] != 0) continue;
                    const uint8_t* px = row + x * ch;
                    const int max_cdiff = std::max({std::abs(static_cast<int>(px[0]) - pr),
                                                    std::abs(static_cast<int>(px[1]) - pg),
                                                    std::abs(static_cast<int>(px[2]) - pb)});
                    if (max_cdiff > 45) {
                        uint8_t min_l = 255, max_l = 0;
                        const int y0 = std::max(0, y - 2), y1 = std::min(h - 1, y + 2);
                        const int x0 = std::max(0, x - 2), x1 = std::min(w - 1, x + 2);
                        for (int yy = y0; yy <= y1; ++yy) {
                            const uint8_t* lrow = luma.data() + yy * w;
                            for (int xx = x0; xx <= x1; ++xx) {
                                const uint8_t lv = lrow[xx];
                                if (lv < min_l) min_l = lv;
                                if (lv > max_l) max_l = lv;
                            }
                        }
                        if (static_cast<int>(max_l) - static_cast<int>(min_l) < 32) {
                            raw_bar[i] = 1;
                        }
                    }
                }
            }
        }
    }

    std::vector<uint8_t> sealed_bar;
    morph_close_exact_r55(raw_bar.data(), w, h, sealed_bar);

    std::vector<int32_t> comp(n, -1);
    std::vector<int> q;
    q.reserve(n);
    int best_cid = -1;
    int best_score = -1;
    int best_border_hits = 0;
    std::vector<int> best_pixels;
    bool best_touches_border = false;

    const int cx0 = w / 4, cx1 = (w * 3) / 4;
    const int cy0 = h / 4, cy1 = (h * 3) / 4;

    int cid = 0;
    for (int seed = 0; seed < n; ++seed) {
        if (sealed_bar[seed] != 0 || comp[seed] >= 0) continue;
        q.clear();
        q.push_back(seed);
        comp[seed] = cid;
        size_t head = 0;
        int border_hits = 0;
        int center_hits = 0;
        while (head < q.size()) {
            const int idx = q[head++];
            const int x = idx % w;
            const int y = idx / w;
            if (x == 0 || x == w - 1 || y == 0 || y == h - 1) border_hits++;
            if (x >= cx0 && x < cx1 && y >= cy0 && y < cy1) center_hits++;
            if (x > 0 && sealed_bar[idx - 1] == 0 && comp[idx - 1] < 0) { comp[idx - 1] = cid; q.push_back(idx - 1); }
            if (x + 1 < w && sealed_bar[idx + 1] == 0 && comp[idx + 1] < 0) { comp[idx + 1] = cid; q.push_back(idx + 1); }
            if (y > 0 && sealed_bar[idx - w] == 0 && comp[idx - w] < 0) { comp[idx - w] = cid; q.push_back(idx - w); }
            if (y + 1 < h && sealed_bar[idx + w] == 0 && comp[idx + w] < 0) { comp[idx + w] = cid; q.push_back(idx + w); }
        }
        const int area = static_cast<int>(q.size());
        const bool enclosed = (border_hits <= 4);
        const int score = center_hits * 4 + (enclosed ? area * 2 : area / 2);
        if (center_hits > 0 && area >= n / 8 && score > best_score) {
            best_score = score;
            best_cid = cid;
            best_border_hits = border_hits;
            best_touches_border = (border_hits > 4);
            best_pixels = q;
        }
        cid++;
    }

    if (best_cid < 0 || best_pixels.empty()) {
        if (out_elapsed_ms) {
            *out_elapsed_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        }
        return OMNI_STATUS_NOT_BALLOON;
    }

    std::vector<uint8_t> in_best(n, 0);
    for (int idx : best_pixels) in_best[idx] = 1;

    std::vector<uint8_t> outside_seen(n, 0);
    q.clear();
    auto push_edge = [&](int idx) {
        if (!outside_seen[idx] && !in_best[idx]) {
            outside_seen[idx] = 1;
            q.push_back(idx);
        }
    };
    for (int x = 0; x < w; ++x) {
        push_edge(x);
        push_edge((h - 1) * w + x);
    }
    for (int y = 1; y + 1 < h; ++y) {
        push_edge(y * w);
        push_edge(y * w + (w - 1));
    }
    size_t head = 0;
    while (head < q.size()) {
        const int idx = q[head++];
        const int x = idx % w;
        const int y = idx / w;
        auto try_step = [&](int nidx) {
            if (outside_seen[nidx] || in_best[nidx]) return;
            if (!best_touches_border && (raw_bar[nidx] != 0 || sealed_bar[nidx] != 0)) {
                outside_seen[nidx] = 1;
                return;
            }
            outside_seen[nidx] = 1;
            q.push_back(nidx);
        };
        if (x > 0) try_step(idx - 1);
        if (x + 1 < w) try_step(idx + 1);
        if (y > 0) try_step(idx - w);
        if (y + 1 < h) try_step(idx + w);
    }

    int outside_cnt = 0;
    int core_outside_cnt = 0;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const int idx = y * w + x;
            if (outside_seen[idx] && (raw_bar[idx] != 0 || best_touches_border)) {
                if (raw_bar[idx] != 0 || (!in_best[idx] && best_touches_border)) {
                    outside_cnt++;
                    if (x >= w / 5 && x <= (w * 4) / 5 && y >= h / 5 && y <= (h * 4) / 5) {
                        core_outside_cnt++;
                    }
                }
            }
        }
    }

    if (best_touches_border && static_cast<float>(best_pixels.size()) < 0.45f * static_cast<float>(n)) {
        if (out_elapsed_ms) {
            *out_elapsed_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        }
        return OMNI_STATUS_NOT_BALLOON;
    }
    if (best_touches_border && best_border_hits > (w + h) / 2) {
        int l_hist[256] = {};
        int bins[4096] = {};
        for (int idx : best_pixels) {
            l_hist[luma[idx]]++;
            const uint8_t* px = crop->data + idx * ch;
            const int b = ((px[0] >> 4) << 8) | ((px[1] >> 4) << 4) | (px[2] >> 4);
            bins[b]++;
        }
        const int bp_cnt = static_cast<int>(best_pixels.size());
        int p10 = 0, p90 = 255, cum = 0;
        const int t10 = bp_cnt / 10, t90 = (bp_cnt * 9) / 10;
        bool f10 = false;
        for (int i = 0; i < 256; ++i) {
            cum += l_hist[i];
            if (!f10 && cum >= t10) { p10 = i; f10 = true; }
            if (cum >= t90) { p90 = i; break; }
        }
        int mode_bin = 0;
        for (int b = 1; b < 4096; ++b) {
            if (bins[b] > bins[mode_bin]) mode_bin = b;
        }
        uint64_t sr = 0, sg = 0, sb = 0, sc = 0;
        for (int idx : best_pixels) {
            const uint8_t* px = crop->data + idx * ch;
            const int b = ((px[0] >> 4) << 8) | ((px[1] >> 4) << 4) | (px[2] >> 4);
            if (b == mode_bin) {
                sr += px[0]; sg += px[1]; sb += px[2]; sc++;
            }
        }
        const int mr = sc > 0 ? static_cast<int>(sr / sc) : 245;
        const int mg = sc > 0 ? static_cast<int>(sg / sc) : 245;
        const int mb = sc > 0 ? static_cast<int>(sb / sc) : 245;
        int dev_cnt = 0;
        for (int idx : best_pixels) {
            const uint8_t* px = crop->data + idx * ch;
            const int md = std::max({std::abs(static_cast<int>(px[0]) - mr),
                                     std::abs(static_cast<int>(px[1]) - mg),
                                     std::abs(static_cast<int>(px[2]) - mb)});
            if (md > 28) dev_cnt++;
        }
        if ((p90 - p10) > 42 || dev_cnt * 100 > bp_cnt * 20) {
            if (out_elapsed_ms) {
                *out_elapsed_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
            }
            return OMNI_STATUS_NOT_BALLOON;
        }
    }
    if (outside_cnt > static_cast<int>(0.42f * static_cast<float>(n)) ||
        (best_touches_border && core_outside_cnt > static_cast<int>(0.36f * 0.05f * static_cast<float>(n)))) {
        if (out_elapsed_ms) {
            *out_elapsed_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        }
        return OMNI_STATUS_NOT_BALLOON;
    }
    int inner_core_art = 0;
    for (int y = (h * 3) / 10; y < (h * 7) / 10; ++y) {
        for (int x = (w * 3) / 10; x < (w * 7) / 10; ++x) {
            if (outside_seen[y * w + x]) inner_core_art++;
        }
    }
    if (inner_core_art > static_cast<int>(0.12f * 0.16f * static_cast<float>(n))) {
        if (out_elapsed_ms) {
            *out_elapsed_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        }
        return OMNI_STATUS_NOT_BALLOON;
    }

    // Initialize interior strictly from the single detected balloon component in_best,
    // then grow outward up to 6 px through raw_bar == 0 to recover the rim eroded by morph_close.
    std::vector<int8_t> grow_dist(n, -1);
    q.clear();
    for (int idx : best_pixels) {
        out_interior_mask_crop[idx] = 255;
        grow_dist[idx] = 0;
        const int x = idx % w;
        const int y = idx / w;
        if ((x > 0 && !in_best[idx - 1]) || (x + 1 < w && !in_best[idx + 1]) ||
            (y > 0 && !in_best[idx - w]) || (y + 1 < h && !in_best[idx + w])) {
            q.push_back(idx);
        }
    }
    head = 0;
    while (head < q.size()) {
        const int idx = q[head++];
        const int8_t d = grow_dist[idx];
        if (d >= 6) continue;
        const int x = idx % w;
        const int y = idx / w;
        auto try_grow = [&](int nidx) {
            if (grow_dist[nidx] >= 0 || raw_bar[nidx] != 0) return;
            if (!best_touches_border && outside_seen[nidx]) return;
            grow_dist[nidx] = static_cast<int8_t>(d + 1);
            out_interior_mask_crop[nidx] = 255;
            q.push_back(nidx);
        };
        if (x > 0) try_grow(idx - 1);
        if (x + 1 < w) try_grow(idx + 1);
        if (y > 0) try_grow(idx - w);
        if (y + 1 < h) try_grow(idx + w);
    }

    std::vector<uint8_t> hole_ext(n, 0);
    q.clear();
    for (int x = 0; x < w; ++x) {
        if (out_interior_mask_crop[x] == 0) { hole_ext[x] = 1; q.push_back(x); }
        int bi = (h - 1) * w + x;
        if (out_interior_mask_crop[bi] == 0 && !hole_ext[bi]) { hole_ext[bi] = 1; q.push_back(bi); }
    }
    for (int y = 1; y + 1 < h; ++y) {
        int li = y * w;
        if (out_interior_mask_crop[li] == 0 && !hole_ext[li]) { hole_ext[li] = 1; q.push_back(li); }
        int ri = y * w + w - 1;
        if (out_interior_mask_crop[ri] == 0 && !hole_ext[ri]) { hole_ext[ri] = 1; q.push_back(ri); }
    }
    head = 0;
    while (head < q.size()) {
        const int idx = q[head++];
        const int x = idx % w;
        const int y = idx / w;
        if (x > 0 && out_interior_mask_crop[idx - 1] == 0 && !hole_ext[idx - 1]) { hole_ext[idx - 1] = 1; q.push_back(idx - 1); }
        if (x + 1 < w && out_interior_mask_crop[idx + 1] == 0 && !hole_ext[idx + 1]) { hole_ext[idx + 1] = 1; q.push_back(idx + 1); }
        if (y > 0 && out_interior_mask_crop[idx - w] == 0 && !hole_ext[idx - w]) { hole_ext[idx - w] = 1; q.push_back(idx - w); }
        if (y + 1 < h && out_interior_mask_crop[idx + w] == 0 && !hole_ext[idx + w]) { hole_ext[idx + w] = 1; q.push_back(idx + w); }
    }
    // Fill only small enclosed holes (text strokes / specks), never large pockets.
    std::vector<uint8_t> hole_seen(n, 0);
    std::vector<int> hcomp;
    hcomp.reserve(256);
    const size_t max_hole_area = std::max<size_t>(64, (best_pixels.size() * 15) / 100);
    for (int seed = 0; seed < n; ++seed) {
        if (hole_ext[seed] || out_interior_mask_crop[seed] != 0 || hole_seen[seed]) continue;
        hcomp.clear();
        hole_seen[seed] = 1;
        hcomp.push_back(seed);
        size_t hhead = 0;
        while (hhead < hcomp.size()) {
            const int idx = hcomp[hhead++];
            const int x = idx % w;
            const int y = idx / w;
            if (x > 0 && !hole_ext[idx - 1] && out_interior_mask_crop[idx - 1] == 0 && !hole_seen[idx - 1]) {
                hole_seen[idx - 1] = 1; hcomp.push_back(idx - 1);
            }
            if (x + 1 < w && !hole_ext[idx + 1] && out_interior_mask_crop[idx + 1] == 0 && !hole_seen[idx + 1]) {
                hole_seen[idx + 1] = 1; hcomp.push_back(idx + 1);
            }
            if (y > 0 && !hole_ext[idx - w] && out_interior_mask_crop[idx - w] == 0 && !hole_seen[idx - w]) {
                hole_seen[idx - w] = 1; hcomp.push_back(idx - w);
            }
            if (y + 1 < h && !hole_ext[idx + w] && out_interior_mask_crop[idx + w] == 0 && !hole_seen[idx + w]) {
                hole_seen[idx + w] = 1; hcomp.push_back(idx + w);
            }
        }
        if (hcomp.size() < max_hole_area) {
            for (int pidx : hcomp) out_interior_mask_crop[pidx] = 255;
        }
    }

    // Trim 1-px AA outline transition along exterior contour so drawBitmapMesh bilinear filtering
    // cannot bleed across the balloon outline into exterior artwork.
    {
        int p_hist[256] = {};
        int p_cnt = 0;
        for (int idx : best_pixels) {
            p_hist[luma[idx]]++;
            p_cnt++;
        }
        int paper_p50 = (inv == 0) ? 245 : 24;
        if (p_cnt > 0) {
            int cum = 0;
            const int target = p_cnt / 2;
            for (int b = 0; b < 256; ++b) {
                cum += p_hist[b];
                if (cum >= target) { paper_p50 = b; break; }
            }
        }
        const int thr_bright = std::max(175, paper_p50 - 22);
        const int thr_dark = std::min(80, paper_p50 + 22);
        for (int pass = 0; pass < 2; ++pass) {
            std::vector<int> trim_idx;
            for (int y = 0; y < h; ++y) {
                const int off = y * w;
                for (int x = 0; x < w; ++x) {
                    const int idx = off + x;
                    if (out_interior_mask_crop[idx] == 0) continue;
                    if ((inv == 0 && luma[idx] < thr_bright) || (inv == 1 && luma[idx] > thr_dark)) {
                        if (x == 0 || x + 1 == w || y == 0 || y + 1 == h) {
                            if ((inv == 0 && luma[idx] < thr_bright - 10) || (inv == 1 && luma[idx] > thr_dark + 10)) {
                                trim_idx.push_back(idx);
                            }
                        } else if (out_interior_mask_crop[idx - 1] == 0 || out_interior_mask_crop[idx + 1] == 0 ||
                                   out_interior_mask_crop[idx - w] == 0 || out_interior_mask_crop[idx + w] == 0 ||
                                   out_interior_mask_crop[idx - w - 1] == 0 || out_interior_mask_crop[idx - w + 1] == 0 ||
                                   out_interior_mask_crop[idx + w - 1] == 0 || out_interior_mask_crop[idx + w + 1] == 0) {
                            trim_idx.push_back(idx);
                        }
                    }
                }
            }
            if (trim_idx.empty()) break;
            for (int idx : trim_idx) out_interior_mask_crop[idx] = 0;
        }
    }

    for (int i = 0; i < n; ++i) {
        const uint8_t* src = crop->data + i * ch;
        uint8_t* dst = out_cleaned_crop + i * 4;
        if (out_interior_mask_crop[i] == 255) {
            dst[0] = src[0];
            dst[1] = src[1];
            dst[2] = src[2];
            dst[3] = 255;
        } else {
            dst[0] = 0;
            dst[1] = 0;
            dst[2] = 0;
            dst[3] = 0;
        }
    }

    std::vector<uint8_t> text_mask(n, 0);
    OmniScreentoneInfo st_info{};
    omniink_classify_text_and_screentone(crop, out_interior_mask_crop, inv, text_mask.data(), &st_info);

    std::vector<uint8_t> inpaint_mask;
    dilate_masked(text_mask.data(), out_interior_mask_crop, w, h, 3, inpaint_mask);

    if (!st_info.has_screentone) {
        int hist[256] = {};
        int p_cnt = 0;
        for (int i = 0; i < n; ++i) {
            if (out_interior_mask_crop[i] && !inpaint_mask[i]) {
                hist[luma[i]]++;
                p_cnt++;
            }
        }
        if (p_cnt > 64) {
            int p15 = 0, p50 = 0, p85 = 255, cum = 0;
            const int t15 = (p_cnt * 15) / 100, t50 = p_cnt / 2, t85 = (p_cnt * 85) / 100;
            bool f15 = false, f50 = false;
            for (int b = 0; b < 256; ++b) {
                cum += hist[b];
                if (!f15 && cum >= t15) { p15 = b; f15 = true; }
                if (!f50 && cum >= t50) { p50 = b; f50 = true; }
                if (cum >= t85) { p85 = b; break; }
            }
            if (p85 - p15 <= 14) {
                std::vector<uint8_t> ring_mask;
                dilate_masked(text_mask.data(), out_interior_mask_crop, w, h, 8, ring_mask);
                const int lo_thr = p50 - 5;
                const int hi_thr = p50 + 5;
                for (int i = 0; i < n; ++i) {
                    if (ring_mask[i] && !inpaint_mask[i]) {
                        const uint8_t* px = out_cleaned_crop + i * 4;
                        if (inv == 0) {
                            if (std::min({px[0], px[1], px[2]}) < lo_thr) inpaint_mask[i] = 255;
                        } else {
                            if (std::max({px[0], px[1], px[2]}) > hi_thr) inpaint_mask[i] = 255;
                        }
                    }
                }
            }
        }
    }

    if (st_info.has_screentone) {
        inpaint_lattice_patchmatch_crop(
            out_cleaned_crop, w, h, 4, w, out_interior_mask_crop, inpaint_mask.data(), st_info);
    } else {
        inpaint_harmonic_crop(
            out_cleaned_crop, w, h, 4, w, out_interior_mask_crop, inpaint_mask.data());
    }

    for (int i = 0; i < n; ++i) {
        if (out_interior_mask_crop[i] == 255) {
            out_cleaned_crop[i * 4 + 3] = 255;
        } else {
            out_cleaned_crop[i * 4 + 0] = 0;
            out_cleaned_crop[i * 4 + 1] = 0;
            out_cleaned_crop[i * 4 + 2] = 0;
            out_cleaned_crop[i * 4 + 3] = 0;
        }
    }

    if (out_elapsed_ms) {
        *out_elapsed_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    }
    return OMNI_STATUS_OK;
}
