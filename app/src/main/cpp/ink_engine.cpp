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

constexpr size_t kMaxPointsPerStroke = 12000;
constexpr size_t kMaxTotalLivePoints = 250000;
constexpr size_t kMaxUndoSteps = 50;
constexpr float kMaxRadiusPx = 220.0f;

struct InkPoint {
    float wx;
    float wy;
    float wr;
};

struct InkStroke {
    uint64_t id = 0;
    int type = 0;          // 0 = wet ink pen, 1 = area eraser
    uint32_t color = 0u;   // 0xAARRGGBB
    float wetness = 0.85f; // 0.0 - 1.0
    std::vector<InkPoint> pts;
    float minX = 0.0f, minY = 0.0f, maxX = 0.0f, maxY = 0.0f;
};

enum class UndoKind : uint8_t {
    ADD_STROKE,
    ERASE_STROKE,
    CLEAR_ALL
};

struct RemovedStroke {
    size_t index = 0;
    InkStroke stroke;
};

struct UndoEntry {
    UndoKind kind = UndoKind::ADD_STROKE;
    uint64_t strokeId = 0;
    std::vector<RemovedStroke> removed;
    std::vector<InkStroke> cleared;
};

static inline bool isFin(float v) {
    return std::isfinite(v);
}

static inline float clampf(float v, float lo, float hi) {
    if (!isFin(v)) return lo;
    return std::max(lo, std::min(hi, v));
}

static inline float safeScaleVal(float s) {
    return isFin(s) ? clampf(s, 0.10f, 16.0f) : 1.0f;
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
        s.minX = wx - wr;
        s.maxX = wx + wr;
        s.minY = wy - wr;
        s.maxY = wy + wr;
    } else {
        s.minX = std::min(s.minX, wx - wr);
        s.maxX = std::max(s.maxX, wx + wr);
        s.minY = std::min(s.minY, wy - wr);
        s.maxY = std::max(s.maxY, wy + wr);
    }
}

static void drawCapsule(
        uint8_t* base,
        const AndroidBitmapInfo& info,
        float x0, float y0, float r0,
        float x1, float y1, float r1,
        uint32_t argbColor,
        bool isEraser,
        float aaWidth) {

    if (!base) return;
    if (!isFin(x0) || !isFin(y0) || !isFin(r0) || !isFin(x1) || !isFin(y1) || !isFin(r1)) return;

    const float cr0 = clampf(r0, 0.15f, kMaxRadiusPx);
    const float cr1 = clampf(r1, 0.15f, kMaxRadiusPx);
    const float safeAA = clampf(aaWidth, 0.75f, 4.0f);
    const float halfAA = safeAA * 0.5f;
    const float maxR = std::max(cr0, cr1) + halfAA + 0.75f;

    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    if (w <= 0 || h <= 0) return;

    const float segMinX = std::min(x0, x1) - maxR;
    const float segMaxX = std::max(x0, x1) + maxR;
    const float segMinY = std::min(y0, y1) - maxR;
    const float segMaxY = std::max(y0, y1) + maxR;

    if (segMaxX < 0.0f || segMinX >= static_cast<float>(w) ||
        segMaxY < 0.0f || segMinY >= static_cast<float>(h)) {
        return;
    }

    const int minX = std::max(0, static_cast<int>(std::floor(segMinX)));
    const int maxX = std::min(w - 1, static_cast<int>(std::ceil(segMaxX)));
    const int minY = std::max(0, static_cast<int>(std::floor(segMinY)));
    const int maxY = std::min(h - 1, static_cast<int>(std::ceil(segMaxY)));
    if (minX > maxX || minY > maxY) return;

    const float dx = x1 - x0;
    const float dy = y1 - y0;
    const float lenSq = dx * dx + dy * dy;
    const float invLenSq = (lenSq > 1e-6f && isFin(lenSq)) ? (1.0f / lenSq) : 0.0f;
    const float invAA = 1.0f / safeAA;

    constexpr float kInv255 = 1.0f / 255.0f;
    const float sa = static_cast<float>((argbColor >> 24) & 0xFFu) * kInv255;
    if (!isEraser && sa <= 0.002f) return;

    const float sr = static_cast<float>((argbColor >> 16) & 0xFFu) * kInv255;
    const float sg = static_cast<float>((argbColor >> 8) & 0xFFu) * kInv255;
    const float sb = static_cast<float>(argbColor & 0xFFu) * kInv255;
    const bool opaqueSource = (!isEraser && sa >= 0.996f);
    const uint32_t solidPixel = packRGBA(sr, sg, sb, 1.0f);

    for (int y = minY; y <= maxY; ++y) {
        auto* row = reinterpret_cast<uint32_t*>(base + static_cast<size_t>(y) * info.stride);
        const float py = static_cast<float>(y) + 0.5f;

        for (int x = minX; x <= maxX; ++x) {
            const uint32_t dstPx = row[x];
            if (isEraser && dstPx == 0u) continue;
            if (opaqueSource && dstPx == solidPixel) continue;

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
                cov = isEraser ? 1.0f : sa;
            } else {
                const float dist = std::sqrt(distSq) - cr;
                const float u = clampf(0.5f - dist * invAA, 0.0f, 1.0f);
                if (u <= 0.0f) continue;
                // Cubic smoothstep for glossy, round ink edge
                const float sm = u * u * (3.0f - 2.0f * u);
                cov = isEraser ? sm : (sm * sa);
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
    if (info.stride < rowBytes) return;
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

    size_t livePointCount() const {
        size_t total = 0;
        for (const auto& s : strokes) {
            total += s.pts.size();
        }
        return total;
    }

    void pushUndo(UndoEntry&& entry) {
        try {
            if (undoStack.size() >= kMaxUndoSteps) {
                undoStack.erase(undoStack.begin());
            }
            undoStack.push_back(std::move(entry));
        } catch (const std::bad_alloc&) {
            if (!undoStack.empty()) {
                undoStack.clear();
            }
        }
    }

    void commitPendingEraseUnlocked() {
        if (!pendingErase.empty()) {
            UndoEntry e;
            e.kind = UndoKind::ERASE_STROKE;
            e.removed = std::move(pendingErase);
            pendingErase.clear();
            pushUndo(std::move(e));
        }
    }

    void renderAllUnlocked(JNIEnv* env, jobject bitmap, float viewScale, float offsetX, float offsetY) {
        AndroidBitmapInfo info{};
        uint8_t* base = nullptr;
        if (!lock(env, bitmap, info, base)) return;

        clearBitmap(base, info);

        const float safeScale = safeScaleVal(viewScale);
        const float ox = isFin(offsetX) ? offsetX : 0.0f;
        const float oy = isFin(offsetY) ? offsetY : 0.0f;
        const float invScale = 1.0f / safeScale;

        const float vMinX = (-ox) * invScale - 6.0f * invScale;
        const float vMaxX = (static_cast<float>(info.width) - ox) * invScale + 6.0f * invScale;
        const float vMinY = (-oy) * invScale - 6.0f * invScale;
        const float vMaxY = (static_cast<float>(info.height) - oy) * invScale + 6.0f * invScale;

        for (const auto& s : strokes) {
            if (s.pts.empty()) continue;
            if (s.maxX < vMinX || s.minX > vMaxX || s.maxY < vMinY || s.minY > vMaxY) continue;

            const bool isEraser = (s.type == 1);
            const float aa = isEraser ? 1.05f : (0.95f + clampf(s.wetness, 0.0f, 1.0f) * 0.45f);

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
                const float d = std::hypot(bx - lx, by - ly);
                // Decimate dense zoomed-out segments while keeping endpoints intact
                if (i == lastIdx || d >= 0.75f || std::fabs(br - lr) >= 0.35f) {
                    drawCapsule(base, info, lx, ly, lr, bx, by, br, s.color, isEraser, aa);
                    lx = bx;
                    ly = by;
                    lr = br;
                    drewAny = true;
                }
            }
            if (!drewAny) {
                drawCapsule(base, info, lx, ly, lr, lx, ly, lr, s.color, isEraser, aa);
            }
        }

        AndroidBitmap_unlockPixels(env, bitmap);
    }

    void beginStroke(
            JNIEnv* env, jobject bitmap,
            int type, uint32_t color,
            float sx, float sy, int64_t timeMs,
            float baseWidthPx, float wetness,
            float viewScale, float offsetX, float offsetY) {

        if (!isFin(sx) || !isFin(sy)) return;
        std::lock_guard<std::mutex> guard(mtx);
        if (livePointCount() >= kMaxTotalLivePoints) return;

        commitPendingEraseUnlocked();
        eraseGestureActive = false;

        const float safeScale = safeScaleVal(viewScale);
        const float ox = isFin(offsetX) ? offsetX : 0.0f;
        const float oy = isFin(offsetY) ? offsetY : 0.0f;
        const float invScale = 1.0f / safeScale;
        const float safeWidth = clampf(baseWidthPx, 1.5f, 120.0f);
        const float safeWet = clampf(wetness, 0.0f, 1.0f);

        const float wx = (sx - ox) * invScale;
        const float wy = (sy - oy) * invScale;
        const float startScreenR = std::max(0.75f, safeWidth * 0.5f * (1.0f + 0.14f * safeWet));
        const float startWorldR = startScreenR * invScale;
        const int normType = (type == 1) ? 1 : 0;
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
        } catch (const std::bad_alloc&) {
            active = false;
            activeStrokeId = 0;
            return;
        }

        UndoEntry u;
        u.kind = UndoKind::ADD_STROKE;
        u.strokeId = strokeId;
        pushUndo(std::move(u));

        active = true;
        activeStrokeId = strokeId;
        smoothX = wx;
        smoothY = wy;
        prevMidX = wx;
        prevMidY = wy;
        prevMidR = startWorldR;
        lastRadius = startWorldR;
        lastTimeMs = timeMs;

        AndroidBitmapInfo info{};
        uint8_t* base = nullptr;
        if (lock(env, bitmap, info, base)) {
            const float aa = (normType == 1) ? 1.05f : (0.95f + safeWet * 0.45f);
            drawCapsule(base, info, sx, sy, startScreenR, sx, sy, startScreenR, color, normType == 1, aa);
            AndroidBitmap_unlockPixels(env, bitmap);
        }
    }

    void moveStroke(
            JNIEnv* env, jobject bitmap,
            float sx, float sy, int64_t timeMs,
            float baseWidthPx, float wetness,
            float viewScale, float offsetX, float offsetY) {

        if (!isFin(sx) || !isFin(sy)) return;
        std::lock_guard<std::mutex> guard(mtx);
        if (!active || strokes.empty()) return;

        InkStroke& s = strokes.back();
        if (s.pts.size() >= kMaxPointsPerStroke) return;

        const float safeScale = safeScaleVal(viewScale);
        const float ox = isFin(offsetX) ? offsetX : 0.0f;
        const float oy = isFin(offsetY) ? offsetY : 0.0f;
        const float invScale = 1.0f / safeScale;
        const float safeWidth = clampf(baseWidthPx, 1.5f, 120.0f);
        const float safeWet = clampf(wetness, 0.0f, 1.0f);

        const float wx = (sx - ox) * invScale;
        const float wy = (sy - oy) * invScale;

        const float moveScreen = std::hypot((wx - smoothX) * safeScale, (wy - smoothY) * safeScale);
        if (!isFin(moveScreen) || moveScreen < 0.75f) return;

        const float nx = smoothX * 0.40f + wx * 0.60f;
        const float ny = smoothY * 0.40f + wy * 0.60f;

        const float dt = std::max(1.0f, static_cast<float>(timeMs - lastTimeMs));
        const float velPxPerMs = std::hypot((nx - smoothX) * safeScale, (ny - smoothY) * safeScale) / dt;

        const bool isEraser = (s.type == 1);
        float nr = lastRadius;
        if (isEraser) {
            nr = std::max(1.0f, safeWidth * 0.5f) * invScale;
        } else {
            // Wetness 0 = crisp uniform rounded gel-ink; high wetness = glossy fuller slow-ink flow
            const float speedMod = clampf(1.20f - velPxPerMs * 0.14f, 0.78f, 1.20f);
            const float flowMult = 1.0f + (speedMod - 1.0f) * safeWet;
            const float targetWorldR = std::max(0.75f, safeWidth * 0.5f * flowMult) * invScale;
            nr = lastRadius * 0.46f + targetWorldR * 0.54f;
        }

        const float ax = prevMidX, ay = prevMidY, ar = prevMidR;
        const float cx = smoothX, cy = smoothY, cr = lastRadius;
        const float bx = 0.5f * (smoothX + nx);
        const float by = 0.5f * (smoothY + ny);
        const float br = 0.5f * (lastRadius + nr);

        const float chordPx = std::hypot((bx - ax) * safeScale, (by - ay) * safeScale);
        const int steps = std::clamp(static_cast<int>(std::ceil(chordPx / 3.5f)), 2, 10);

        AndroidBitmapInfo info{};
        uint8_t* base = nullptr;
        const bool locked = lock(env, bitmap, info, base);
        const float aa = isEraser ? 1.05f : (0.95f + safeWet * 0.45f);

        try {
            for (int k = 1; k <= steps; ++k) {
                if (s.pts.size() >= kMaxPointsPerStroke) break;
                const float t = static_cast<float>(k) / static_cast<float>(steps);
                const float mt = 1.0f - t;
                const float px = mt * mt * ax + 2.0f * mt * t * cx + t * t * bx;
                const float py = mt * mt * ay + 2.0f * mt * t * cy + t * t * by;
                const float pr = mt * mt * ar + 2.0f * mt * t * cr + t * t * br;

                const InkPoint prev = s.pts.back();
                s.pts.push_back({px, py, pr});
                expandBounds(s, px, py, pr);

                if (locked) {
                    drawCapsule(
                        base, info,
                        prev.wx * safeScale + ox, prev.wy * safeScale + oy, prev.wr * safeScale,
                        px * safeScale + ox, py * safeScale + oy, pr * safeScale,
                        s.color, isEraser, aa
                    );
                }
            }
        } catch (const std::bad_alloc&) {
            // Stop adding points safely without crashing
        }

        if (locked) {
            AndroidBitmap_unlockPixels(env, bitmap);
        }

        prevMidX = bx;
        prevMidY = by;
        prevMidR = br;
        smoothX = nx;
        smoothY = ny;
        lastRadius = nr;
        lastTimeMs = timeMs;
    }

    void endStroke(JNIEnv* env, jobject bitmap, float viewScale, float offsetX, float offsetY) {
        std::lock_guard<std::mutex> guard(mtx);
        if (!active || strokes.empty()) return;
        active = false;
        activeStrokeId = 0;

        InkStroke& s = strokes.back();
        if (s.pts.empty()) return;

        // Avoid adding a duplicate endpoint for single-tap dots
        const InkPoint prev = s.pts.back();
        const float distFromPrev = std::hypot(smoothX - prev.wx, smoothY - prev.wy);
        if (s.pts.size() == 1 && distFromPrev < 0.05f) {
            return;
        }

        const bool isEraser = (s.type == 1);
        const float safeScale = safeScaleVal(viewScale);
        const float ox = isFin(offsetX) ? offsetX : 0.0f;
        const float oy = isFin(offsetY) ? offsetY : 0.0f;
        const float endR = isEraser ? lastRadius : (lastRadius * (1.0f - 0.08f * clampf(s.wetness, 0.0f, 1.0f)));

        try {
            if (s.pts.size() < kMaxPointsPerStroke) {
                s.pts.push_back({smoothX, smoothY, endR});
                expandBounds(s, smoothX, smoothY, endR);
            }
        } catch (const std::bad_alloc&) {
            // Keep existing stroke safely
        }

        AndroidBitmapInfo info{};
        uint8_t* base = nullptr;
        if (lock(env, bitmap, info, base)) {
            const float aa = isEraser ? 1.05f : (0.95f + clampf(s.wetness, 0.0f, 1.0f) * 0.45f);
            drawCapsule(
                base, info,
                prev.wx * safeScale + ox, prev.wy * safeScale + oy, prev.wr * safeScale,
                smoothX * safeScale + ox, smoothY * safeScale + oy, endR * safeScale,
                s.color, isEraser, aa
            );
            AndroidBitmap_unlockPixels(env, bitmap);
        }
    }

    void cancelStroke(JNIEnv* env, jobject bitmap, float viewScale, float offsetX, float offsetY) {
        std::lock_guard<std::mutex> guard(mtx);
        if (active && !strokes.empty()) {
            const uint64_t poppedId = strokes.back().id;
            strokes.pop_back();
            if (!undoStack.empty() &&
                undoStack.back().kind == UndoKind::ADD_STROKE &&
                undoStack.back().strokeId == poppedId) {
                undoStack.pop_back();
            }
        }
        active = false;
        activeStrokeId = 0;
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

    bool eraseStrokeAt(
            JNIEnv* env, jobject bitmap,
            float sx, float sy, float eraserWidthPx,
            float viewScale, float offsetX, float offsetY) {

        if (!isFin(sx) || !isFin(sy)) return false;
        std::lock_guard<std::mutex> guard(mtx);

        const float safeScale = safeScaleVal(viewScale);
        const float ox = isFin(offsetX) ? offsetX : 0.0f;
        const float oy = isFin(offsetY) ? offsetY : 0.0f;
        const float invScale = 1.0f / safeScale;
        const float wx = (sx - ox) * invScale;
        const float wy = (sy - oy) * invScale;
        const float hitR = clampf(eraserWidthPx * 0.5f, 6.0f, 120.0f) * invScale;

        bool removed = false;
        for (int i = static_cast<int>(strokes.size()) - 1; i >= 0; --i) {
            const InkStroke& s = strokes[i];
            if (s.type != 0 || s.pts.empty()) continue;

            if (wx < s.minX - hitR || wx > s.maxX + hitR ||
                wy < s.minY - hitR || wy > s.maxY + hitR) {
                continue;
            }

            bool hit = false;
            if (s.pts.size() == 1) {
                const InkPoint& p = s.pts[0];
                const float r = hitR + p.wr;
                const float dx = wx - p.wx;
                const float dy = wy - p.wy;
                hit = (dx * dx + dy * dy <= r * r);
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
                    RemovedStroke rec;
                    rec.index = static_cast<size_t>(i);
                    rec.stroke = std::move(strokes[i]);
                    pendingErase.push_back(std::move(rec));
                } catch (const std::bad_alloc&) {
                    // Proceed erasing cleanly without undo record if OOM
                }
                strokes.erase(strokes.begin() + i);
                removed = true;
            }
        }

        if (removed) {
            bool hasPen = false;
            for (const auto& s : strokes) {
                if (s.type == 0) { hasPen = true; break; }
            }
            if (!hasPen && !strokes.empty()) {
                for (int i = static_cast<int>(strokes.size()) - 1; i >= 0; --i) {
                    try {
                        RemovedStroke rec;
                        rec.index = static_cast<size_t>(i);
                        rec.stroke = std::move(strokes[i]);
                        pendingErase.push_back(std::move(rec));
                    } catch (const std::bad_alloc&) {
                        break;
                    }
                }
                strokes.clear();
            }
            if (!eraseGestureActive) {
                commitPendingEraseUnlocked();
            }
            renderAllUnlocked(env, bitmap, viewScale, offsetX, offsetY);
        }
        return removed;
    }

    bool undo(JNIEnv* env, jobject bitmap, float viewScale, float offsetX, float offsetY) {
        std::lock_guard<std::mutex> guard(mtx);
        commitPendingEraseUnlocked();
        eraseGestureActive = false;
        active = false;
        activeStrokeId = 0;

        if (undoStack.empty()) return false;

        UndoEntry entry = std::move(undoStack.back());
        undoStack.pop_back();

        switch (entry.kind) {
            case UndoKind::ADD_STROKE: {
                for (int i = static_cast<int>(strokes.size()) - 1; i >= 0; --i) {
                    if (strokes[i].id == entry.strokeId) {
                        strokes.erase(strokes.begin() + i);
                        break;
                    }
                }
                break;
            }
            case UndoKind::ERASE_STROKE: {
                for (auto it = entry.removed.rbegin(); it != entry.removed.rend(); ++it) {
                    try {
                        const size_t pos = std::min(it->index, strokes.size());
                        strokes.insert(strokes.begin() + static_cast<std::ptrdiff_t>(pos), std::move(it->stroke));
                    } catch (const std::bad_alloc&) {
                        break;
                    }
                }
                break;
            }
            case UndoKind::CLEAR_ALL: {
                strokes = std::move(entry.cleared);
                break;
            }
        }

        renderAllUnlocked(env, bitmap, viewScale, offsetX, offsetY);
        return true;
    }

    bool canUndo() {
        std::lock_guard<std::mutex> guard(mtx);
        return !undoStack.empty() || !pendingErase.empty();
    }

    int getStrokeCount() {
        std::lock_guard<std::mutex> guard(mtx);
        return static_cast<int>(strokes.size());
    }

    void renderAll(JNIEnv* env, jobject bitmap, float viewScale, float offsetX, float offsetY) {
        std::lock_guard<std::mutex> guard(mtx);
        renderAllUnlocked(env, bitmap, viewScale, offsetX, offsetY);
    }

    void clearAll(JNIEnv* env, jobject bitmap) {
        std::lock_guard<std::mutex> guard(mtx);
        commitPendingEraseUnlocked();
        eraseGestureActive = false;
        active = false;
        activeStrokeId = 0;

        if (!strokes.empty()) {
            UndoEntry e;
            e.kind = UndoKind::CLEAR_ALL;
            e.cleared = std::move(strokes);
            strokes.clear();
            pushUndo(std::move(e));
        }

        AndroidBitmapInfo info{};
        uint8_t* base = nullptr;
        if (lock(env, bitmap, info, base)) {
            clearBitmap(base, info);
            AndroidBitmap_unlockPixels(env, bitmap);
        }
    }

    bool getInkBounds(float viewScale, float offsetX, float offsetY, bool worldSpace, float out[4]) {
        std::lock_guard<std::mutex> guard(mtx);
        bool found = false;
        float minX = 0.0f, minY = 0.0f, maxX = 0.0f, maxY = 0.0f;

        for (const auto& s : strokes) {
            if (s.type != 0 || s.pts.empty()) continue;
            if (!found) {
                minX = s.minX;
                minY = s.minY;
                maxX = s.maxX;
                maxY = s.maxY;
                found = true;
            } else {
                minX = std::min(minX, s.minX);
                minY = std::min(minY, s.minY);
                maxX = std::max(maxX, s.maxX);
                maxY = std::max(maxY, s.maxY);
            }
        }

        if (!found) return false;
        if (worldSpace) {
            out[0] = minX;
            out[1] = minY;
            out[2] = maxX;
            out[3] = maxY;
        } else {
            const float safeScale = safeScaleVal(viewScale);
            const float ox = isFin(offsetX) ? offsetX : 0.0f;
            const float oy = isFin(offsetY) ? offsetY : 0.0f;
            out[0] = minX * safeScale + ox;
            out[1] = minY * safeScale + oy;
            out[2] = maxX * safeScale + ox;
            out[3] = maxY * safeScale + oy;
        }
        return true;
    }
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_floatink_pro_InkNative_nativeCreate(JNIEnv*, jobject) {
    try {
        return reinterpret_cast<jlong>(new InkEngine());
    } catch (...) {
        return 0L;
    }
}

JNIEXPORT void JNICALL
Java_com_floatink_pro_InkNative_nativeDestroy(JNIEnv*, jobject, jlong ptr) {
    if (ptr == 0L) return;
    delete reinterpret_cast<InkEngine*>(ptr);
}

JNIEXPORT void JNICALL
Java_com_floatink_pro_InkNative_nativeBeginStroke(
        JNIEnv* env, jobject, jlong ptr, jobject bitmap,
        jint type, jint color, jfloat sx, jfloat sy, jlong timeMs,
        jfloat baseWidthPx, jfloat wetness, jfloat viewScale, jfloat offsetX, jfloat offsetY) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->beginStroke(env, bitmap, type, static_cast<uint32_t>(color), sx, sy, timeMs, baseWidthPx, wetness, viewScale, offsetX, offsetY);
}

JNIEXPORT void JNICALL
Java_com_floatink_pro_InkNative_nativeMoveStroke(
        JNIEnv* env, jobject, jlong ptr, jobject bitmap,
        jfloat sx, jfloat sy, jlong timeMs,
        jfloat baseWidthPx, jfloat wetness, jfloat viewScale, jfloat offsetX, jfloat offsetY) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->moveStroke(env, bitmap, sx, sy, timeMs, baseWidthPx, wetness, viewScale, offsetX, offsetY);
}

JNIEXPORT void JNICALL
Java_com_floatink_pro_InkNative_nativeEndStroke(
        JNIEnv* env, jobject, jlong ptr, jobject bitmap,
        jfloat viewScale, jfloat offsetX, jfloat offsetY) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->endStroke(env, bitmap, viewScale, offsetX, offsetY);
}

JNIEXPORT void JNICALL
Java_com_floatink_pro_InkNative_nativeCancelStroke(
        JNIEnv* env, jobject, jlong ptr, jobject bitmap,
        jfloat viewScale, jfloat offsetX, jfloat offsetY) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->cancelStroke(env, bitmap, viewScale, offsetX, offsetY);
}

JNIEXPORT void JNICALL
Java_com_floatink_pro_InkNative_nativeBeginEraseGesture(JNIEnv*, jobject, jlong ptr) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->beginEraseGesture();
}

JNIEXPORT void JNICALL
Java_com_floatink_pro_InkNative_nativeEndEraseGesture(JNIEnv*, jobject, jlong ptr) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->endEraseGesture();
}

JNIEXPORT jboolean JNICALL
Java_com_floatink_pro_InkNative_nativeEraseStrokeAt(
        JNIEnv* env, jobject, jlong ptr, jobject bitmap,
        jfloat sx, jfloat sy, jfloat eraserWidthPx,
        jfloat viewScale, jfloat offsetX, jfloat offsetY) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (!eng) return JNI_FALSE;
    return eng->eraseStrokeAt(env, bitmap, sx, sy, eraserWidthPx, viewScale, offsetX, offsetY) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_floatink_pro_InkNative_nativeUndo(
        JNIEnv* env, jobject, jlong ptr, jobject bitmap,
        jfloat viewScale, jfloat offsetX, jfloat offsetY) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (!eng) return JNI_FALSE;
    return eng->undo(env, bitmap, viewScale, offsetX, offsetY) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_floatink_pro_InkNative_nativeCanUndo(JNIEnv*, jobject, jlong ptr) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    return (eng && eng->canUndo()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_floatink_pro_InkNative_nativeGetStrokeCount(JNIEnv*, jobject, jlong ptr) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    return eng ? static_cast<jint>(eng->getStrokeCount()) : 0;
}

JNIEXPORT void JNICALL
Java_com_floatink_pro_InkNative_nativeRenderAll(
        JNIEnv* env, jobject, jlong ptr, jobject bitmap,
        jfloat viewScale, jfloat offsetX, jfloat offsetY) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->renderAll(env, bitmap, viewScale, offsetX, offsetY);
}

JNIEXPORT void JNICALL
Java_com_floatink_pro_InkNative_nativeClearAll(
        JNIEnv* env, jobject, jlong ptr, jobject bitmap) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (eng) eng->clearAll(env, bitmap);
}

JNIEXPORT jboolean JNICALL
Java_com_floatink_pro_InkNative_nativeGetInkBounds(
        JNIEnv* env, jobject, jlong ptr,
        jfloat viewScale, jfloat offsetX, jfloat offsetY,
        jboolean worldSpace, jfloatArray outBounds) {
    auto* eng = reinterpret_cast<InkEngine*>(ptr);
    if (!eng || !outBounds || env->GetArrayLength(outBounds) < 4) return JNI_FALSE;
    float vals[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    if (!eng->getInkBounds(viewScale, offsetX, offsetY, worldSpace == JNI_TRUE, vals)) return JNI_FALSE;
    env->SetFloatArrayRegion(outBounds, 0, 4, vals);
    return JNI_TRUE;
}

} // extern "C"

