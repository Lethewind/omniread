#pragma once
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef enum OmniStatus {
    OMNI_STATUS_OK = 0,
    OMNI_STATUS_NOT_BALLOON = 1, // non-balloon artwork / open scene -> caller falls back to PagePainter.slip()
    OMNI_STATUS_ERROR = -1,
} OmniStatus;

typedef enum OmniRoute {
    OMNI_ROUTE_A_EDT_PM = 0,
    OMNI_ROUTE_B_GC_CRIM = 1,
} OmniRoute;

typedef struct OmniImageView {
    const uint8_t* data; // tightly packed RGB (channels=3) or RGBA (channels=4)
    int32_t width;
    int32_t height;
    int32_t channels;
} OmniImageView;

typedef struct OmniBubbleBox {
    int32_t x0, y0, x1, y1; // [x0, x1) x [y0, y1)
    float score;
    int32_t is_inverted;    // 0 = bright/tinted paper, 1 = dark/inverted bubble
    uint8_t paper_r, paper_g, paper_b;
    uint8_t ink_r, ink_g, ink_b;
} OmniBubbleBox;

typedef struct OmniSegmentResult {
    int32_t num_bubbles;
    OmniBubbleBox* bubbles;
    uint8_t* bubble_mask;   // width * height, 0 or 255
    int32_t* label_map;     // width * height, -1 = outside, 0..num_bubbles-1 = bubble instance index
    uint8_t* text_mask;     // width * height, 0 or 255
    double elapsed_ms;
} OmniSegmentResult;

typedef struct OmniInpaintResult {
    uint8_t* cleaned_data;  // width * height * channels
    int32_t width;
    int32_t height;
    int32_t channels;
    double elapsed_ms;
} OmniInpaintResult;

typedef struct OmniScreentoneInfo {
    int32_t has_screentone;
    float angle_deg;
    float period_px;
    float bragg_coherence;
} OmniScreentoneInfo;

typedef struct OmniPlacedGlyph {
    uint32_t codepoint;
    float x;                // center X (vertical) or left X (horizontal)
    float y;                // baseline Y
    float advance;
    int32_t line_index;
} OmniPlacedGlyph;

typedef struct OmniLayoutResult {
    float font_size_px;
    float line_height_px;
    int32_t vertical;
    int32_t overflow_pixels;
    int32_t kinsoku_violations;
    int32_t num_glyphs;
    OmniPlacedGlyph* glyphs;
    char* lines_utf8;       // '\n'-joined laid-out lines
    double elapsed_ms;
} OmniLayoutResult;

// Shared cross-subblock 2D FFT Bragg-peak classifier [W2]
// is_inverted: 0 = bright/tinted paper, 1 = dark/inverted bubble, -1 = auto-detect from crop + mask
int32_t omniink_classify_text_and_screentone(
    const OmniImageView* crop,
    const uint8_t* bubble_mask_crop,
    int32_t is_inverted,
    uint8_t* out_text_mask_crop,
    OmniScreentoneInfo* out_info);

// Route A [W2]
int32_t omniink_route_a_process_page(
    const OmniImageView* page,
    int32_t run_inpaint,
    OmniSegmentResult* out_seg,
    OmniInpaintResult* out_inpaint);

// Single-bubble crop clean+inpaint contract:
// - crop->channels MUST be 4 (RGBA) or 3 (RGB); out_cleaned_crop MUST be RGBA (width * height * 4):
//   pixels with out_interior_mask_crop[i] == 0 MUST have alpha = 0 (transparent, preserving outline &
//   surrounding artwork verbatim under drawBitmap/drawBitmapMesh), and pixels with 255 MUST have alpha = 255.
// - Returns OMNI_STATUS_OK (0) on clean balloon, OMNI_STATUS_NOT_BALLOON (1) when box is non-balloon artwork
//   (so PagePainter falls back to slip()), or < 0 on error.
int32_t omniink_route_a_clean_crop(
    const OmniImageView* crop,
    int32_t is_inverted,
    uint8_t* out_interior_mask_crop,
    uint8_t* out_cleaned_crop,
    double* out_elapsed_ms);

// Route B [W3]
int32_t omniink_route_b_process_page(
    const OmniImageView* page,
    int32_t run_inpaint,
    OmniSegmentResult* out_seg,
    OmniInpaintResult* out_inpaint);

int32_t omniink_route_b_clean_crop(
    const OmniImageView* crop,
    int32_t is_inverted,
    uint8_t* out_interior_mask_crop,
    uint8_t* out_cleaned_crop,
    double* out_elapsed_ms);

// Dispatcher + JNI + Layout [W4]
int32_t omniink_process_bubble_crop(
    OmniRoute route,
    const OmniImageView* crop,
    int32_t is_inverted,
    uint8_t* out_interior_mask_crop,
    uint8_t* out_cleaned_crop,
    double* out_elapsed_ms);

int32_t omniink_load_glyph_lut(const char* lut_path);
int32_t omniink_load_glyph_lut_mem(const uint8_t* data, int32_t size_bytes);

int32_t omniink_layout_in_contour(
    const uint8_t* interior_mask,
    int32_t width,
    int32_t height,
    const uint32_t* utf32_text,
    int32_t text_len,
    int32_t vertical,
    float max_font_size_px,
    OmniLayoutResult* out_layout);

void omniink_free_segment_result(OmniSegmentResult* r);
void omniink_free_inpaint_result(OmniInpaintResult* r);
void omniink_free_layout_result(OmniLayoutResult* r);

#ifdef __cplusplus
}
#endif
