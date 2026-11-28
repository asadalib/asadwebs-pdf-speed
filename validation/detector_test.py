#!/usr/bin/env python3
"""Offline validation of the PDF Speed OpenCV document detector pipeline.

Generates synthetic 'photographed document' scenes with known ground-truth
corners, runs the exact pipeline that DocDetector.kt implements, and checks:
 - the right quad is found (IoU vs ground truth)
 - clutter rectangles (keyboard etc.) are NOT picked
 - a far/small document is found but flagged by the coverage gate (CLOSER)
 - a scene with no document returns None
"""
import cv2
import numpy as np

rng = np.random.default_rng(42)
W, H = 960, 720


def make_page(w=620, h=800, shade=245, lines=True):
    page = np.full((h, w, 3), shade, np.uint8)
    if lines:
        y = 70
        cv2.rectangle(page, (50, 40), (w - 50, 78), (60, 60, 60), -1)  # title bar
        while y < h - 60:
            n = rng.integers(300, w - 110)
            cv2.rectangle(page, (50, y), (50 + int(n), y + 13), (110, 110, 110), -1)
            y += 42
        # a printed table — classic false-quad bait INSIDE the page
        cv2.rectangle(page, (50, h - 260), (w - 50, h - 80), (90, 90, 90), 3)
        cv2.line(page, (50, h - 170), (w - 50, h - 170), (90, 90, 90), 3)
        cv2.line(page, (w // 2, h - 260), (w // 2, h - 80), (90, 90, 90), 3)
    return page


def desk(color=(88, 66, 48)):
    img = np.zeros((H, W, 3), np.uint8)
    img[:] = color
    noise = rng.normal(0, 7, (H, W, 1)).astype(np.int16)
    img = np.clip(img.astype(np.int16) + noise, 0, 255).astype(np.uint8)
    return img


def place(img, page, dst):
    """Perspective-warp page onto img at dst corners (TL,TR,BR,BL)."""
    ph, pw = page.shape[:2]
    src = np.float32([[0, 0], [pw, 0], [pw, ph], [0, ph]])
    dst = np.float32(dst)
    M = cv2.getPerspectiveTransform(src, dst)
    warped = cv2.warpPerspective(page, M, (W, H))
    mask = cv2.warpPerspective(np.full((ph, pw), 255, np.uint8), M, (W, H))
    img[mask > 0] = warped[mask > 0]
    return img


def keyboard(img, x, y, w=330, h=120, ang=4):
    kb = np.full((h, w, 3), (38, 36, 40), np.uint8)
    for r in range(4):
        for c in range(12):
            cv2.rectangle(kb, (12 + c * 26, 12 + r * 26), (32 + c * 26, 32 + r * 26), (74, 72, 78), -1)
    M = cv2.getRotationMatrix2D((w / 2, h / 2), ang, 1.0)
    kb = cv2.warpAffine(kb, M, (w, h), borderValue=(88, 66, 48))
    roi = img[y:y + h, x:x + w]
    m = np.any(kb != (88, 66, 48), axis=2)
    roi[m] = kb[m]
    img[y:y + h, x:x + w] = roi
    return img


def finish(img, blur=1.1, noise=5.0, shadow=False):
    if shadow:
        grad = np.linspace(1.0, 0.72, W, dtype=np.float32)[None, :, None]
        img = np.clip(img.astype(np.float32) * grad, 0, 255).astype(np.uint8)
    img = cv2.GaussianBlur(img, (0, 0), blur)
    n = rng.normal(0, noise, img.shape).astype(np.int16)
    return np.clip(img.astype(np.int16) + n, 0, 255).astype(np.uint8)


# ---------------- scenes ----------------
def scene_clean():
    img = desk()
    gt = [(250, 60), (720, 95), (760, 665), (205, 630)]
    return finish(place(img, make_page(), gt)), gt


def scene_clutter():
    img = desk()
    img = keyboard(img, 40, 560)
    cv2.circle(img, (880, 110), 46, (200, 200, 205), -1)  # mug
    cv2.circle(img, (880, 110), 38, (120, 80, 40), -1)
    gt = [(215, 45), (690, 70), (725, 545), (185, 520)]
    return finish(place(img, make_page(), gt)), gt


def scene_small():
    img = desk((70, 70, 74))
    gt = [(360, 210), (590, 225), (600, 480), (350, 465)]
    return finish(place(img, make_page(), gt)), gt


def scene_lowcontrast():
    img = desk((196, 192, 186))
    gt = [(235, 70), (715, 100), (745, 650), (200, 625)]
    return finish(place(img, make_page(shade=228), gt), noise=4.0), gt


def scene_book():
    left = make_page(440, 760, shade=240)
    right = make_page(440, 760, shade=236)
    spread = np.hstack([left, right])
    cv2.rectangle(spread, (432, 0), (448, 760), (170, 168, 165), -1)  # seam
    img = desk((60, 52, 44))
    gt = [(120, 90), (845, 70), (870, 620), (100, 645)]
    return finish(place(img, spread, gt), blur=1.3), gt


def scene_shadow():
    img = desk()
    gt = [(255, 55), (730, 90), (770, 660), (210, 640)]
    return finish(place(img, make_page(), gt), shadow=True, noise=6.0), gt


def scene_none():
    img = desk()
    img = keyboard(img, 300, 280)
    cv2.circle(img, (150, 130), 40, (200, 200, 205), -1)
    return finish(img), None


# ---------------- detector (mirror of DocDetector.kt) ----------------
def order_pts(pts):
    pts = np.array(pts, np.float32)
    c = pts.mean(axis=0)
    tl = pts[np.argmin(pts.sum(axis=1))]
    br = pts[np.argmax(pts.sum(axis=1))]
    tr = pts[np.argmax(pts[:, 0] - pts[:, 1])]
    bl = pts[np.argmin(pts[:, 0] - pts[:, 1])]
    return np.array([tl, tr, br, bl], np.float32)


def quad_area(q):
    return abs(cv2.contourArea(q.reshape(-1, 1, 2).astype(np.float32)))


def valid_quad(q, w, h):
    """Returns (ok, area_frac, coverage). q in pixels, ordered TL TR BR BL."""
    af = quad_area(q) / (w * h)
    if af < 0.08 or af > 0.99:
        return False, af, 0.0
    if not cv2.isContourConvex(q.reshape(-1, 1, 2).astype(np.int32)):
        return False, af, 0.0
    for i in range(4):
        a, b, c = q[i], q[(i + 1) % 4], q[(i + 2) % 4]
        v1, v2 = a - b, c - b
        cos = np.dot(v1, v2) / (np.linalg.norm(v1) * np.linalg.norm(v2) + 1e-6)
        ang = np.degrees(np.arccos(np.clip(cos, -1, 1)))
        if ang < 50 or ang > 130:
            return False, af, 0.0
    xs, ys = q[:, 0], q[:, 1]
    cov = max((xs.max() - xs.min()) / w, (ys.max() - ys.min()) / h)
    return True, af, cov


def candidates_from_edges(edges, w, h):
    edges = cv2.morphologyEx(edges, cv2.MORPH_CLOSE, np.ones((3, 3), np.uint8), iterations=2)
    edges = cv2.dilate(edges, np.ones((3, 3), np.uint8), iterations=1)
    cnts, _ = cv2.findContours(edges, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    cnts = sorted(cnts, key=cv2.contourArea, reverse=True)[:6]
    out = []
    for c in cnts:
        peri = cv2.arcLength(c, True)
        approx = cv2.approxPolyDP(c, 0.02 * peri, True)
        if len(approx) != 4:
            continue
        q = order_pts(approx.reshape(4, 2).astype(np.float32))
        ok, af, cov = valid_quad(q, w, h)
        if not ok:
            continue
        rect_area = quad_area(q)
        rectangularity = min(1.0, cv2.contourArea(c) / max(rect_area, 1.0))
        score = af * (0.65 + 0.35 * rectangularity)
        out.append((score, q, af, cov))
    return out


def detect(img):
    h0, w0 = img.shape[:2]
    scale = min(1.0, 800 / max(w0, h0))
    small = cv2.resize(img, (int(w0 * scale), int(h0 * scale))) if scale < 1.0 else img
    h, w = small.shape[:2]
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)
    blur = cv2.GaussianBlur(gray, (5, 5), 0)
    med = np.median(blur)
    lo, hi = max(0, 0.67 * med), min(255, 1.33 * med)
    if hi - lo < 30:
        lo, hi = 50.0, 150.0
    # Three edge sources, candidates merged: median-adaptive Canny (normal
    # light), fixed low Canny (weak/low-contrast edges), adaptive threshold
    # (uneven light). Scoring + validity gates arbitrate between them.
    cands = candidates_from_edges(cv2.Canny(blur, lo, hi), w, h)
    cands += candidates_from_edges(cv2.Canny(blur, 25, 75), w, h)
    th = cv2.adaptiveThreshold(blur, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C,
                               cv2.THRESH_BINARY_INV, 51, 10)
    cands += candidates_from_edges(th, w, h)
    if not cands:
        return None
    cands.sort(key=lambda t: -t[0])
    _, q, af, cov = cands[0]
    q = q / scale
    return q, af, cov


def iou(q1, q2):
    m1 = np.zeros((H, W), np.uint8)
    m2 = np.zeros((H, W), np.uint8)
    cv2.fillPoly(m1, [np.int32(q1)], 1)
    cv2.fillPoly(m2, [np.int32(q2)], 1)
    inter = np.logical_and(m1, m2).sum()
    union = np.logical_or(m1, m2).sum()
    return inter / union


# ---------------- run ----------------
def main():
    cases = [
        ("clean page on desk", scene_clean, "detect"),
        ("clutter: keyboard + mug", scene_clutter, "detect"),
        ("small/far page -> CLOSER gate", scene_small, "closer"),
        ("low contrast page", scene_lowcontrast, "detect"),
        ("open book spread", scene_book, "detect"),
        ("shadow + noise", scene_shadow, "detect"),
        ("no document (keyboard only)", scene_none, "none"),
    ]
    passed = 0
    for name, fn, expect in cases:
        img, gt = fn()
        r = detect(img)
        if expect == "none":
            ok = r is None
            print(f"{'PASS' if ok else 'FAIL'} {name}: expected None, got {'None' if r is None else 'quad'}")
        else:
            if r is None:
                ok = False
                print(f"FAIL {name}: detector found nothing")
            else:
                q, af, cov = r
                v = iou(q, np.float32(gt))
                if expect == "closer":
                    ok = v >= 0.80 and cov <= 0.5
                    print(f"{'PASS' if ok else 'FAIL'} {name}: IoU={v:.2f} coverage={cov:.2f} (need IoU>=0.80, cov<=0.5)")
                else:
                    ok = v >= 0.85
                    print(f"{'PASS' if ok else 'FAIL'} {name}: IoU={v:.2f} area={af:.2f} coverage={cov:.2f}")
        passed += ok
    print(f"\n== {passed}/{len(cases)} passed ==")


if __name__ == "__main__":
    main()
