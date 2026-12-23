#include <jni.h>
#include <android/bitmap.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <new>
#include <vector>

namespace {

constexpr size_t kMaxPointsPerStroke = 16000;
constexpr size_t kMaxTotalLivePoints = 400000;
constexpr size_t kMaxUndoSteps = 50;
constexpr float kMaxRadiusPx = 640.0f;

struct InkPoint {
    float wx; // world X in [0, pageW]
    float wy; // world Y in [0, pageH]
    float wr; // exact world radius (scales proportionally with zoom!)
};

struct InkStroke {
    uint64_t id = 0;
    int type = 0;          // 0 = pen, 1 = area eraser
    uint32_t color = 0u;   // 0xAARRGGBB
    float wetness = 0.7f;
    std::vector<InkPoint> pts;
    float minX = 0.0f, minY = 0.0f, maxX = 0.0f, maxY = 0.0f;
};

struct RemovedStroke {
    size_t index = 0;
    InkStroke stroke;
};

enum class UndoKind : uint8_t { ADD_STROKE, ERASE_STROKE, CLEAR_ALL };

struct UndoEntry {
    UndoKind kind = UndoKind::ADD_STROKE;
    uint64_t strokeId = 0;
    std::vector<RemovedStroke> removed;
    std::vector<InkStroke> cleared;
};

struct ClipRect {
    int minX = 0, minY = 0, maxX = -1, maxY = -1;
    bool empty() const { return minX > maxX || minY > maxY; }
};

static inline bool isFin(float v) { return std::isfinite(v); }

static inline float clampf(float v, float lo, float hi) {
    if (!isFin(v)) return lo;
    return std::max(lo, std::min(hi, v));
}

static inline float safeScaleVal(float s) {
    return isFin(s) ? clampf(s, 0.08f, 16.0f) : 1.0f;
}

static inline uint32_t packRGBA(float r, float g, float b, float a) {
    const int ia = std::clamp(static_cast<int>(a * 255.0f + 0.5f), 0, 255);
    const int ir = std::clamp(static_cast<int>(r * 255.0f + 0.5f), 0, ia);
    const int ig = std::clamp(static_cast<int>(g * 255.0f + 0.5f), 0, ia);
    const int ib = std::clamp(static_cast<int>(b * 255.0f + 0.5f), 0, ia);
    return static_cast<uint32_t>(ir | (ig << 8) | (ib << 16) | (ia << 24));
}

static inline void unpackRGBA(uint32_t p, float& r, float& g, float& b, float& a) {
    constexpr float kInv = 1.0f / 255.0f;
    r = static_cast<float>(p & 0xFFu) * kInv;
    g = static_cast<float>((p >> 8) & 0xFFu) * kInv;
    b = static_cast<float>((p >> 16) & 0xFFu) * kInv;
    a = static_cast<float>((p >> 24) & 0xFFu) * kInv;
}

static inline void expandBounds(InkStroke& s, float wx, float wy, float wr) {
    if (s.pts.size() == 1) {
        s.minX = wx - wr; s.maxX = wx + wr;
        s.minY = wy - wr; s.maxY = wy + wr;
    } else {
        s.minX = std::min(s.minX, wx - wr); s.maxX = std::max(s.maxX, wx + wr);
        s.minY = std::min(s.minY, wy - wr); s.maxY = std::max(s.maxY, wy + wr);
    }
}

static ClipRect computePageClip(
        const AndroidBitmapInfo& info,
        float pageW, float pageH,
        float safeScale, float ox, float oy) {
    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    if (w <= 0 || h <= 0) return {};

    const float pL = ox;
    const float pR = pageW * safeScale + ox;
    const float pT = oy;
    const float pB = pageH * safeScale + oy;
    if (!isFin(pL) || !isFin(pR) || !isFin(pT) || !isFin(pB)) return {};

    ClipRect c;
    c.minX = std::max(0, static_cast<int>(std::floor(clampf(pL, 0.0f, static_cast<float>(w)))));
    c.maxX = std::min(w - 1, static_cast<int>(std::ceil(clampf(pR, 0.0f, static_cast<float>(w)))));
    c.minY = std::max(0, static_cast<int>(std::floor(clampf(pT, 0.0f, static_cast<float>(h)))));
    c.maxY = std::min(h - 1, static_cast<int>(std::ceil(clampf(pB, 0.0f, static_cast<float>(h)))));
    return c;
}

static void drawCapsule(
        uint8_t* base,
        const AndroidBitmapInfo& info,
        const ClipRect& clip,
        float x0, float y0, float r0,
        float x1, float y1, float r1,
        uint32_t argbColor,
        bool isEraser,
        float aaWidth) {

    if (!base || clip.empty()) return;
    if (!isFin(x0) || !isFin(y0) || !isFin(r0) || !isFin(x1) || !isFin(y1) || !isFin(r1)) return;

    const float cr0 = clampf(r0, 0.4f, kMaxRadiusPx);
    const float cr1 = clampf(r1, 0.4f, kMaxRadiusPx);
    const float safeAA = clampf(aaWidth, 0.8f, 3.5f);
    const float halfAA = safeAA * 0.5f;
    const float maxR = std::max(cr0, cr1) + halfAA + 1.0f;

    const float fMinX = static_cast<float>(clip.minX);
    const float fMaxX = static_cast<float>(clip.maxX);
    const float fMinY = static_cast<float>(clip.minY);
    const float fMaxY = static_cast<float>(clip.maxY);

    const float segMinX = std::min(x0, x1) - maxR;
    const float segMaxX = std::max(x0, x1) + maxR;
    const float segMinY = std::min(y0, y1) - maxR;
    const float segMaxY = std::max(y0, y1) + maxR;

    if (segMaxX < fMinX || segMinX > fMaxX + 1.0f ||
        segMaxY < fMinY || segMinY > fMaxY + 1.0f) return;

    const int minX = std::max(clip.minX, static_cast<int>(std::floor(clampf(segMinX, fMinX, fMaxX))));
    const int maxX = std::min(clip.maxX, static_cast<int>(std::ceil(clampf(segMaxX, fMinX, fMaxX))));
    const int minY = std::max(clip.minY, static_cast<int>(std::floor(clampf(segMinY, fMinY, fMaxY))));
    const int maxY = std::min(clip.maxY, static_cast<int>(std::ceil(clampf(segMaxY, fMinY, fMaxY))));
    if (minX > maxX || minY > maxY) return;

    const float dx = x1 - x0;
    const float dy = y1 - y0;
    const float lenSq = dx * dx + dy * dy;
    const float invLenSq = (lenSq > 1e-6f && isFin(lenSq)) ? (1.0f / lenSq) : 0.0f;
    const float invAA = 1.0f / safeAA;

    constexpr float kInv255 = 1.0f / 255.0f;
    const float sr = static_cast<float>((argbColor >> 16) & 0xFFu) * kInv255;
    const float sg = static_cast<float>((argbColor >> 8) & 0xFFu) * kInv255;
    const float sb = static_cast<float>(argbColor & 0xFFu) * kInv255;
    const uint32_t solidPixel = packRGBA(sr, sg, sb, 1.0f);

    for (int y = minY; y <= maxY; ++y) {
        auto* row = reinterpret_cast<uint32_t*>(base + static_cast<size_t>(y) * info.stride);
        const float py = static_cast<float>(y) + 0.5f;

        for (int x = minX; x <= maxX; ++x) {
            const uint32_t dstPx = row[x];
            if (isEraser && dstPx == 0u) continue;
            if (!isEraser && dstPx == solidPixel) continue;

            const float px = static_cast<float>(x) + 0.5f;
            float t = 0.0f;
            if (invLenSq > 0.0f) {
                t = clampf(((px - x0) * dx + (py - y0) * dy) * invLenSq, 0.0f, 1.0f);
            }
            const float cx = x0 + dx * t;
            const float cy = y0 + dy * t;
            const float cr = cr0 + (cr1 - cr0) * t;
            const float ddx = px - cx;
            const float ddy = py - cy;
            const float distSq = ddx * ddx + ddy * ddy;

            const float outer = cr + halfAA;
            if (distSq >= outer * outer) continue;

            const float inner = cr - halfAA;
            float cov;
            if (inner > 0.0f && distSq <= inner * inner) {
                cov = 1.0f;
            } else {
                const float dist = std::sqrt(distSq) - cr;
                const float u = clampf(0.5f - dist * invAA, 0.0f, 1.0f);
                if (u <= 0.0f) continue;
                cov = u * u * (3.0f - 2.0f * u);
            }

            if (isEraser) {
                if (cov >= 0.996f) {
                    row[x] = 0u;
                } else {
                    float dr, dg, db, da;
                    unpackRGBA(dstPx, dr, dg, db, da);
                    const float inv = 1.0f - cov;
                    row[x] = packRGBA(dr * inv, dg * inv, db * inv, da * inv);
                }
            } else {
                if (cov >= 0.996f) {
                    row[x] = solidPixel;
                } else {
                    float dr, dg, db, da;
                    unpackRGBA(dstPx, dr, dg, db, da);
                    const float inv = 1.0f - cov;
                    row[x] = packRGBA(
                        sr * cov + dr * inv,
                        sg * cov + dg * inv,
                        sb * cov + db * inv,
                        cov + da * inv
                    );
                }
            }
        }
    }
}

static void clearBitmap(uint8_t* base, const AndroidBitmapInfo& info) {
    if (!base || info.width == 0 || info.height == 0) return;
    const size_t rowBytes = static_cast<size_t>(info.width) * 4u;
    for (uint32_t y = 0; y < info.height; ++y) {
        std::memset(base + static_cast<size_t>(y) * info.stride, 0, rowBytes);
    }
}

static float distPointToSegmentSq(float px, float py, float x0, float y0, float x1, float y1) {
    const float dx = x1 - x0;
    const float dy = y1 - y0;
    const float lenSq = dx * dx + dy * dy;
    float t = 0.0f;
    if (lenSq > 1e-8f && isFin(lenSq)) {
        t = clampf(((px - x0) * dx + (py - y0) * dy) / lenSq, 0.0f, 1.0f);
    }
    const float ex = px - (x0 + dx * t);
    const float ey = py - (y0 + dy * t);
    return ex * ex + ey * ey;
}

class InkEngine {
public:
    std::mutex mtx;
    float pageW = 1000.0f;
    float pageH = 1414.21356f;

    std::vector<InkStroke> strokes;
    std::vector<UndoEntry> undoStack;
    std::vector<RemovedStroke> pendingErase;
    bool eraseGestureActive = false;

    uint64_t nextStrokeId = 1;
    uint64_t activeStrokeId = 0;
    bool active = false;
    float smoothX = 0.0f, smoothY = 0.0f;
    float prevMidX = 0.0f, prevMidY = 0.0f, prevMidR = 0.0f;
    float lastRadius = 0.0f;
    int64_t lastTimeMs = 0;

    static bool lock(JNIEnv* env, jobject bitmap, AndroidBitmapInfo& info, uint8_t*& base) {
        if (!env || !bitmap) return false;
        if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return false;
        if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return false;
        if (info.width == 0 || info.height == 0 || info.stride < info.width * 4u) return false;
        void* raw = nullptr;
        if (AndroidBitmap_lockPixels(env, bitmap, &raw) != ANDROID_BITMAP_RESULT_SUCCESS) return false;
        if (!raw) {
            AndroidBitmap_unlockPixels(env, bitmap);
            return false;
        }
        base = static_cast<uint8_t*>(raw);
        return true;
    }

    size_t totalLivePointsUnlocked() const {
        size_t total = 0;
        for (const auto& s : strokes) total += s.pts.size();
        return total;
    }

    void pushUndoUnlocked(UndoEntry&& e) {
        try {
            if (undoStack.size() >= kMaxUndoSteps) undoStack.erase(undoStack.begin());
            undoStack.push_back(std::move(e));
        } catch (...) {
            undoStack.clear();
        }
    }

    void commitPendingEraseUnlocked() {
        if (!pendingErase.empty()) {
            UndoEntry e;
            e.kind = UndoKind::ERASE_STROKE;
            e.removed = std::move(pendingErase);
            pendingErase.clear();
            pushUndoUnlocked(std::move(e));
        }
    }

    void configureLayout(float w, float h, float, int) {
        std::lock_guard<std::mutex> guard(mtx);
        if (isFin(w) && w >= 200.0f) pageW = clampf(w, 200.0f, 4000.0f);
        if (isFin(h) && h >= 200.0f) pageH = clampf(h, 200.0f, 6000.0f);
    }

    void renderAllUnlocked(JNIEnv* env, jobject bitmap, float viewScale, float offsetX, float offsetY) {
        AndroidBitmapInfo info{};
        uint8_t* base = nullptr;
        if (!lock(env, bitmap, info, base)) return;

        clearBitmap(base, info);

        const float safeScale = safeScaleVal(viewScale);
        const float ox = isFin(offsetX) ? offsetX : 0.0f;
        const float oy = isFin(offsetY) ? offsetY : 0.0f;
        const ClipRect clip = computePageClip(info, pageW, pageH, safeScale, ox, oy);
        if (clip.empty()) {
            AndroidBitmap_unlockPixels(env, bitmap);
            return;
        }

        for (const auto& s : strokes) {
            if (s.pts.empty()) continue;
            const bool isEraser = (s.type == 1);
            const float aa = isEraser ? 1.05f : (1.0f + clampf(s.wetness, 0.0f, 1.0f) * 0.4f);

            float lx = s.pts[0].wx * safeScale + ox;
            float ly = s.pts[0].wy * safeScale + oy;
            float lr = s.pts[0].wr * safeScale;
            bool drewAny = false;
            const size_t lastIdx = s.pts.size() - 1;

            for (size_t i = 1; i < s.pts.size(); ++i) {
                const InkPoint& b = s.pts[i];
                const float bx = b.wx * safeScale + ox;
                const float by = b.wy * safeScale + oy;
                const float br = b.wr * safeScale;
                if (i == lastIdx || std::hypot(bx - lx, by - ly) >= 0.7f || std::fabs(br - lr) >= 0.3f) {
                    drawCapsule(base, info, clip, lx, ly, lr, bx, by, br, s.color, isEraser, aa);
                    lx = bx; ly = by; lr = br;
                    drewAny = true;
                }
            }
            if (!drewAny) {
                drawCapsule(base, info, clip, lx, ly, lr, lx, ly, lr, s.color, isEraser, aa);
            }
        }

        AndroidBitmap_unlockPixels(env, bitmap);
    }

    bool beginStroke(
            JNIEnv* env, jobject bitmap,
            int type, uint32_t color,
            float sx, float sy, int64_t timeMs,
            float baseWidthWorld, float wetness,
            float viewScale, float offsetX, float offsetY) {

        if (!isFin(sx) || !isFin(sy)) return false;
        std::lock_guard<std::mutex> guard(mtx);
        if (totalLivePointsUnlocked() >= kMaxTotalLivePoints) return false;

        commitPendingEraseUnlocked();
        eraseGestureActive = false;

        const float safeScale = safeScaleVal(viewScale);
        const float ox = isFin(offsetX) ? offsetX : 0.0f;
        const float oy = isFin(offsetY) ? offsetY : 0.0f;
        const float invScale = 1.0f / safeScale;

        // Always clamp cleanly into A4 page so pen works on every single touch
        const float wx = clampf((sx - ox) * invScale, 0.0f, pageW);
        const float wy = clampf((sy - oy) * invScale, 0.0f, pageH);

        const float safeWidthW = clampf(baseWidthWorld, 1.0f, 160.0f);
        const float safeWet = clampf(wetness, 0.0f, 1.0f);
        const int normType = (type == 1) ? 1 : 0;

        // True world radius — exact proportional scaling with zoom!
        const float startWorldR = (normType == 1)
            ? std::max(1.0f, safeWidthW * 0.5f)
            : std::max(0.6f, safeWidthW * 0.5f);

        const uint64_t strokeId = nextStrokeId++;
        try {
            InkStroke s;
            s.id = strokeId;
            s.type = normType;
            s.color = color;
            s.wetness = safeWet;
            s.pts.reserve(128);
            s.pts.push_back({wx, wy, startWorldR});
            expandBounds(s, wx, wy, startWorldR);
            strokes.push_back(std::move(s));
        } catch (...) {
            active = false;
            return false;
        }

        UndoEntry u;
        u.kind = UndoKind::ADD_STROKE;
        u.strokeId = strokeId;
        pushUndoUnlocked(std::move(u));

        active = true;
        activeStrokeId = strokeId;
        smoothX = wx; smoothY = wy;
        prevMidX = wx; prevMidY = wy; prevMidR = startWorldR;
        lastRadius = startWorldR;
        lastTimeMs = timeMs;

        AndroidBitmapInfo info{};
        uint8_t* base = nullptr;
        if (lock(env, bitmap, info, base)) {
            const ClipRect clip = computePageClip(info, pageW, pageH, safeScale, ox, oy);
            const float drawX = wx * safeScale + ox;
            const float drawY = wy * safeScale + oy;
            const float drawR = startWorldR * safeScale;
            const float aa = (normType == 1) ? 1.05f : (1.0f + safeWet * 0.4f);
            drawCapsule(base, info, clip, drawX, drawY, drawR, drawX, drawY, drawR, color, normType == 1, aa);
            AndroidBitmap_unlockPixels(env, bitmap);
        }
        return true;
    }

    void moveStroke(
            JNIEnv* env, jobject bitmap,
            float sx, float sy, int64_t timeMs,
            float baseWidthWorld, float wetness,
            float viewScale, float offsetX, float offsetY) {

        if (!isFin(sx) || !isFin(sy)) return;
        std::lock_guard<std::mutex> guard(mtx);
        if (!active || strokes.empty() || strokes.back().id != activeStrokeId) return;

        InkStroke& s = strokes.back();
        if (s.pts.size() >= kMaxPointsPerStroke) return;

        const float safeScale = safeScaleVal(viewScale);
        const float ox = isFin(offsetX) ? offsetX : 0.0f;
        const float oy = isFin(offsetY) ? offsetY : 0.0f;
        const float invScale = 1.0f / safeScale;

        const float wx = clampf((sx - ox) * invScale, 0.0f, pageW);
        const float wy = clampf((sy - oy) * invScale, 0.0f, pageH);

        if (std::hypot((wx - smoothX) * safeScale, (wy - smoothY) * safeScale) < 0.7f) return;

        const float nx = clampf(smoothX * 0.35f + wx * 0.65f, 0.0f, pageW);
        const float ny = clampf(smoothY * 0.35f + wy * 0.65f, 0.0f, pageH);

        const float safeWidthW = clampf(baseWidthWorld, 1.0f, 160.0f);
        const float safeWet = clampf(wetness, 0.0f, 1.0f);
        const bool isEraser = (s.type == 1);

        // Fixed world radius so annotation ratio stays exact at every zoom level
        const float targetWorldR = isEraser ? std::max(1.0f, safeWidthW * 0.5f) : std::max(0.6f, safeWidthW * 0.5f);
        const float nr = lastRadius * 0.5f + targetWorldR * 0.5f;

        const float ax = prevMidX, ay = prevMidY, ar = prevMidR;
        const float cx = smoothX, cy = smoothY, cr = lastRadius;
        const float bx = 0.5f * (smoothX + nx);
        const float by = 0.5f * (smoothY + ny);
        const float br = 0.5f * (lastRadius + nr);

        const float chordPx = std::hypot((bx - ax) * safeScale, (by - ay) * safeScale);
        const int steps = std::clamp(static_cast<int>(std::ceil(chordPx / 3.5f)), 2, 12);

        AndroidBitmapInfo info{};
        uint8_t* base = nullptr;
        const bool locked = lock(env, bitmap, info, base);
        const ClipRect clip = locked ? computePageClip(info, pageW, pageH, safeScale, ox, oy) : ClipRect{};
        const float aa = isEraser ? 1.05f : (1.0f + safeWet * 0.4f);

        try {
            for (int k = 1; k <= steps; ++k) {
                if (s.pts.size() >= kMaxPointsPerStroke) break;
                const float t = static_cast<float>(k) / static_cast<float>(steps);
                const float mt = 1.0f - t;
                const float px = clampf(mt * mt * ax + 2.0f * mt * t * cx + t * t * bx, 0.0f, pageW);
                const float py = clampf(mt * mt * ay + 2.0f * mt * t * cy + t * t * by, 0.0f, pageH);
                const float pr = mt * mt * ar + 2.0f * mt * t * cr + t * t * br;

                const InkPoint prev = s.pts.back();
                s.pts.push_back({px, py, pr});
                expandBounds(s, px, py, pr);

                if (locked && !clip.empty()) {
                    drawCapsule(
                        base, info, clip,
                        prev.wx * safeScale + ox, prev.wy * safeScale + oy, prev.wr * safeScale,
                        px * safeScale + ox, py * safeScale + oy, pr * safeScale,
                        s.color, isEraser, aa
                    );
                }
            }
        } catch (...) {}

        if (locked) AndroidBitmap_unlockPixels(env, bitmap);

        prevMidX = bx; prevMidY = by; prevMidR = br;
        smoothX = nx; smoothY = ny;
        lastRadius = nr;
        lastTimeMs = timeMs;
    }

    void endStroke(JNIEnv* env, jobject bitmap, float viewScale, float offsetX, float offsetY) {
        std::lock_guard<std::mutex> guard(mtx);
        if (!active) return;
        active = false;
        if (strokes.empty() || strokes.back().id != activeStrokeId) return;

        InkStroke& s = strokes.back();
        const InkPoint prev = s.pts.back();
        if (std::hypot(smoothX - prev.wx, smoothY - prev.wy) < 0.05f) return;

        const float safeScale = safeScaleVal(viewScale);
        const float ox = isFin(offsetX) ? offsetX : 0.0f;
        const float oy = isFin(offsetY) ? offsetY : 0.0f;

        try {
            if (s.pts.size() < kMaxPointsPerStroke) {
                s.pts.push_back({smoothX, smoothY, lastRadius});
                expandBounds(s, smoothX, smoothY, lastRadius);
            }
        } catch (...) {}

        AndroidBitmapInfo info{};
        uint8_t* base = nullptr;
        if (lock(env, bitmap, info, base)) {
            const ClipRect clip = computePageClip(info, pageW, pageH, safeScale, ox, oy);
            const float aa = (s.type == 1) ? 1.05f : (1.0f + clampf(s.wetness, 0.0f, 1.0f) * 0.4f);
            drawCapsule(
                base, info, clip,
                prev.wx * safeScale + ox, prev.wy * safeScale + oy, prev.wr * safeScale,
                smoothX * safeScale + ox, smoothY * safeScale + oy, lastRadius * safeScale,
                s.color, s.type == 1, aa
            );
            AndroidBitmap_unlockPixels(env, bitmap);
        }
    }

    void cancelStroke(JNIEnv* env, jobject bitmap, float viewScale, float offsetX, float offsetY) {
        std::lock_guard<std::mutex> guard(mtx);
        if (active && !strokes.empty() && strokes.back().id == activeStrokeId) {
            strokes.pop_back();
            if (!undoStack.empty() && undoStack.back().kind == UndoKind::ADD_STROKE && undoStack.back().strokeId == activeStrokeId) {
                undoStack.pop_back();
            }
        }
        active = false;
        renderAllUnlocked(env, bitmap, viewScale, offsetX, offsetY);
    }

    void beginEraseGesture() {
        std::lock_guard<std::mutex> guard(mtx);
        commitPendingEraseUnlocked();
        eraseGestureActive = true;
    }

    void endEraseGesture() {
        std::lock_guard<std::mutex> guard(mtx);
        commitPendingEraseUnlocked();
        eraseGestureActive = false;
    }

    bool eraseStrokeAt(JNIEnv* env, jobject bitmap, float sx, float sy, float eraserWidthWorld, float viewScale, float offsetX, float offsetY) {
        if (!isFin(sx) || !isFin(sy)) return false;
        std::lock_guard<std::mutex> guard(mtx);
        if (strokes.empty()) return false;

        const float safeScale = safeScaleVal(viewScale);
        const float ox = isFin(offsetX) ? offsetX : 0.0f;
        const float oy = isFin(offsetY) ? offsetY : 0.0f;
        const float invScale = 1.0f / safeScale;

        const float wx = clampf((sx - ox) * invScale, 0.0f, pageW);
        const float wy = clampf((sy - oy) * invScale, 0.0f, pageH);
        const float hitR = std::max(clampf(eraserWidthWorld * 0.5f, 4.0f, 120.0f), 8.0f * invScale);

        bool removed = false;
        for (int i = static_cast<int>(strokes.size()) - 1; i >= 0; --i) {
            const InkStroke& s = strokes[i];
            if (s.type != 0 || s.pts.empty()) continue;
            if (wx < s.minX - hitR || wx > s.maxX + hitR || wy < s.minY - hitR || wy > s.maxY + hitR) continue;

            bool hit = false;
            if (s.pts.size() == 1) {
                const InkPoint& p = s.pts[0];
                const float r = hitR + p.wr;
                hit = ((wx - p.wx) * (wx - p.wx) + (wy - p.wy) * (wy - p.wy) <= r * r);
            } else {
                for (size_t k = 1; k < s.pts.size(); ++k) {
                    const InkPoint& a = s.pts[k - 1];
                    const InkPoint& b = s.pts[k];
                    const float r = hitR + std::max(a.wr, b.wr);
                    if (distPointToSegmentSq(wx, wy, a.wx, a.wy, b.wx, b.wy) <= r * r) {
                        hit = true;
                        break;
                    }
                }
            }
            if (hit) {
                try {
                    RemovedStroke rec{static_cast<size_t>(i), std::move(strokes[i])};
                    pendingErase.push_back(std::move(rec));
                } catch (...) {}
                strokes.erase(strokes.begin() + i);
                removed = true;
            }
        }

        if (removed) {
            if (!eraseGestureActive) commitPendingEraseUnlocked();
            renderAllUnlocked(env, bitmap, viewScale, offsetX, offsetY);
        }
        return removed;
    }

    bool undo(JNIEnv* env, jobject bitmap, float viewScale, float offsetX, float offsetY) {
        std::lock_guard<std::mutex> guard(mtx);
        commitPendingEraseUnlocked();
        eraseGestureActive = false;
        active = false;
        if (undoStack.empty()) return false;

        UndoEntry entry = std::move(undoStack.back());
        undoStack.pop_back();

        if (entry.kind == UndoKind::ADD_STROKE) {
            for (int i = static_cast<int>(strokes.size()) - 1; i >= 0; --i) {
                if (strokes[i].id == entry.strokeId) {
                    strokes.erase(strokes.begin() + i);
                    break;
                }
            }
        } else if (entry.kind == UndoKind::ERASE_STROKE) {
            for (auto it = entry.removed.rbegin(); it != entry.removed.rend(); ++it) {
                const size_t pos = std::min(it->index, strokes.size());
                strokes.insert(strokes.begin() + static_cast<std::ptrdiff_t>(pos), std::move(it->stroke));
            }
        } else if (entry.kind == UndoKind::CLEAR_ALL) {
            strokes = std::move(entry.cleared);
        }

        renderAllUnlocked(env, bitmap, viewScale, offsetX, offsetY);
        return true;
    }

    void clearAll(JNIEnv* env, jobject bitmap) {
        std::lock_guard<std::mutex> guard(mtx);
        commitPendingEraseUnlocked();
        eraseGestureActive = false;
        active = false;
        if (!strokes.empty()) {
            UndoEntry e;
            e.kind = UndoKind::CLEAR_ALL;
            e.cleared = std::move(strokes);
            strokes.clear();
            pushUndoUnlocked(std::move(e));
        }
        AndroidBitmapInfo info{};
        uint8_t* base = nullptr;
        if (lock(env, bitmap, info, base)) {
            clearBitmap(base, info);
            AndroidBitmap_unlockPixels(env, bitmap);
        }
    }

    bool getInkBounds(float out[4]) {
        std::lock_guard<std::mutex> guard(mtx);
        bool found = false;
        float minX = 0, minY = 0, maxX = 0, maxY = 0;
        for (const auto& s : strokes) {
            if (s.type != 0 || s.pts.empty()) continue;
            if (!found) {
                minX = s.minX; maxX = s.maxX; minY = s.minY; maxY = s.maxY;
                found = true;
            } else {
                minX = std::min(minX, s.minX); maxX = std::max(maxX, s.maxX);
                minY = std::min(minY, s.minY); maxY = std::max(maxY, s.maxY);
            }
        }
        if (!found) return false;
        out[0] = minX; out[1] = minY; out[2] = maxX; out[3] = maxY;
        return true;
    }
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_com_floatink_pro_InkNative_nativeCreate(JNIEnv*, jobject) {
    try { return reinterpret_cast<jlong>(new InkEngine()); } catch (...) { return 0L; }
}
JNIEXPORT void JNICALL Java_com_floatink_pro_InkNative_nativeDestroy(JNIEnv*, jobject, jlong ptr) {
    delete reinterpret_cast<InkEngine*>(ptr);
}
JNIEXPORT void JNICALL Java_com_floatink_pro_InkNative_nativeConfigureLayout(JNIEnv*, jobject, jlong ptr, jfloat w, jfloat h, jfloat g, jint n) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->configureLayout(w, h, g, n);
}
JNIEXPORT jint JNICALL Java_com_floatink_pro_InkNative_nativeGetPageCount(JNIEnv*, jobject, jlong) { return 1; }
JNIEXPORT jint JNICALL Java_com_floatink_pro_InkNative_nativeAddPage(JNIEnv*, jobject, jlong, jint) { return -1; }
JNIEXPORT jboolean JNICALL Java_com_floatink_pro_InkNative_nativeDeletePage(JNIEnv*, jobject, jlong, jobject, jint, jfloat, jfloat, jfloat) { return JNI_FALSE; }
JNIEXPORT jboolean JNICALL Java_com_floatink_pro_InkNative_nativeClearPage(JNIEnv* env, jobject, jlong ptr, jobject bmp, jint, jfloat, jfloat, jfloat) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->clearAll(env, bmp);
    return JNI_TRUE;
}
JNIEXPORT jboolean JNICALL Java_com_floatink_pro_InkNative_nativeBeginStroke(
        JNIEnv* env, jobject, jlong ptr, jobject bmp, jint type, jint color,
        jfloat sx, jfloat sy, jlong timeMs, jfloat widthW, jfloat wet, jfloat scale, jfloat ox, jfloat oy) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    return (eng && eng->beginStroke(env, bmp, type, static_cast<uint32_t>(color), sx, sy, timeMs, widthW, wet, scale, ox, oy)) ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT void JNICALL Java_com_floatink_pro_InkNative_nativeMoveStroke(
        JNIEnv* env, jobject, jlong ptr, jobject bmp,
        jfloat sx, jfloat sy, jlong timeMs, jfloat widthW, jfloat wet, jfloat scale, jfloat ox, jfloat oy) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->moveStroke(env, bmp, sx, sy, timeMs, widthW, wet, scale, ox, oy);
}
JNIEXPORT void JNICALL Java_com_floatink_pro_InkNative_nativeEndStroke(
        JNIEnv* env, jobject, jlong ptr, jobject bmp, jfloat scale, jfloat ox, jfloat oy) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->endStroke(env, bmp, scale, ox, oy);
}
JNIEXPORT void JNICALL Java_com_floatink_pro_InkNative_nativeCancelStroke(
        JNIEnv* env, jobject, jlong ptr, jobject bmp, jfloat scale, jfloat ox, jfloat oy) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->cancelStroke(env, bmp, scale, ox, oy);
}
JNIEXPORT void JNICALL Java_com_floatink_pro_InkNative_nativeBeginEraseGesture(JNIEnv*, jobject, jlong ptr) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->beginEraseGesture();
}
JNIEXPORT void JNICALL Java_com_floatink_pro_InkNative_nativeEndEraseGesture(JNIEnv*, jobject, jlong ptr) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->endEraseGesture();
}
JNIEXPORT jboolean JNICALL Java_com_floatink_pro_InkNative_nativeEraseStrokeAt(
        JNIEnv* env, jobject, jlong ptr, jobject bmp, jfloat sx, jfloat sy, jfloat widthW, jfloat scale, jfloat ox, jfloat oy) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    return (eng && eng->eraseStrokeAt(env, bmp, sx, sy, widthW, scale, ox, oy)) ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT jboolean JNICALL Java_com_floatink_pro_InkNative_nativeUndo(
        JNIEnv* env, jobject, jlong ptr, jobject bmp, jfloat scale, jfloat ox, jfloat oy) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    return (eng && eng->undo(env, bmp, scale, ox, oy)) ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT jboolean JNICALL Java_com_floatink_pro_InkNative_nativeCanUndo(JNIEnv*, jobject, jlong ptr) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    return (eng && (!eng->undoStack.empty() || !eng->pendingErase.empty())) ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT jint JNICALL Java_com_floatink_pro_InkNative_nativeGetStrokeCount(JNIEnv*, jobject, jlong ptr, jint) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    return eng ? static_cast<jint>(eng->strokes.size()) : 0;
}
JNIEXPORT void JNICALL Java_com_floatink_pro_InkNative_nativeRenderAll(
        JNIEnv* env, jobject, jlong ptr, jobject bmp, jfloat scale, jfloat ox, jfloat oy) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->renderAllUnlocked(env, bmp, scale, ox, oy);
}
JNIEXPORT void JNICALL Java_com_floatink_pro_InkNative_nativeClearAll(JNIEnv* env, jobject, jlong ptr, jobject bmp) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->clearAll(env, bmp);
}
JNIEXPORT jboolean JNICALL Java_com_floatink_pro_InkNative_nativeGetInkBounds(
        JNIEnv* env, jobject, jlong ptr, jint, jfloat, jfloat, jfloat, jboolean, jfloatArray outBounds) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (!eng || !outBounds || env->GetArrayLength(outBounds) < 4) return JNI_FALSE;
    float vals[4] = {0, 0, 0, 0};
    if (!eng->getInkBounds(vals)) return JNI_FALSE;
    env->SetFloatArrayRegion(outBounds, 0, 4, vals);
    return JNI_TRUE;
}

} // extern "C"
