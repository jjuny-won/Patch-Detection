package com.example.patch_detection_camera.processing.detection.shape;

import android.util.Log;

import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfPoint;
import org.opencv.core.Rect;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Samples the colour of the hydrogel film itself, not of whatever the detected contour covers.
 *
 * Problem (0828 app photos): on a dark film the detected contour often lands on the white gap /
 * halo next to the film, or includes the white border, so the same film gives R = 16..73.
 *
 * Method:
 *  1. Search window = detected bbox expanded by {@link #expandRatio} on every side.
 *  2. "Non-paper" score per pixel = (255 - V) + S. Paper, the light-grey disc texture, white gaps
 *     and specular glare are bright and unsaturated (low score); films and printed shapes are dark
 *     and/or saturated (high score). Otsu on this score inside the window separates them.
 *  3. Connected components of the non-paper mask; keep the one that overlaps the (slightly dilated)
 *     detected convex-hull region most, ties broken by distance to the bbox centre. The detected
 *     region can be a glare sliver inside the film, so a component may be much larger than it.
 *  4. Erode that component a little and average RGB over it.
 * Returns null (caller falls back to the old hull mean) when the window has no contrast or the
 * chosen component is implausibly small/large compared with the detected shape.
 */
public final class FilmRegionSampler {

    private static final String TAG = "FilmSampler";

    /** Global switch (lets the desktop batch tool compare old vs new sampling). */
    public static boolean enabled = true;

    /**
     * Shape types sampled this way. Only the pH triangle (dark hydrogel) for now: on the pale
     * temperature film (1202 photos, square) the dark printed border was picked instead of the film,
     * while the old hull mean was already correct there.
     */
    public static final java.util.EnumSet<ShapeDetector.ShapeType> TYPES =
            java.util.EnumSet.of(ShapeDetector.ShapeType.TRIANGLE);

    public static boolean appliesTo(ShapeDetector.ShapeType type) {
        return enabled && type != null && TYPES.contains(type);
    }

    public static double expandRatio = 0.25;
    /** Minimum Otsu threshold on the non-paper score; below this the window has no real contrast. */
    public static double minOtsu = 60.0;
    /** Accepted component area relative to the detected hull area. */
    public static double minAreaRatio = 0.25;
    public static double maxAreaRatio = 3.0;
    /** ...or up to this fraction of the search window (detected region may be a glare sliver inside the film). */
    public static double maxWindowRatio = 0.6;
    /** The detected region is dilated by this fraction of its size before measuring overlap. */
    public static double overlapDilateRatio = 0.15;
    public static double erodeRatio = 0.08;

    private FilmRegionSampler() {}

    /**
     * @param rgba    full RGBA frame
     * @param hullMask CV_8UC1 mask of the detected shape (convex hull, full-frame size), may be null
     * @param bbox    detected bounding box (full-frame coordinates)
     * @return {r, g, b} or null to fall back
     */
    public static double[] sample(Mat rgba, Mat hullMask, Rect bbox) {
        if (!enabled || rgba == null || rgba.empty() || bbox == null) return null;
        int W = rgba.cols(), H = rgba.rows();
        int mx = (int) Math.round(bbox.width * expandRatio);
        int my = (int) Math.round(bbox.height * expandRatio);
        int x0 = Math.max(0, bbox.x - mx), y0 = Math.max(0, bbox.y - my);
        int x1 = Math.min(W, bbox.x + bbox.width + mx), y1 = Math.min(H, bbox.y + bbox.height + my);
        if (x1 - x0 < 8 || y1 - y0 < 8) return null;
        Rect win = new Rect(x0, y0, x1 - x0, y1 - y0);

        Mat roi = rgba.submat(win);
        Mat rgb = new Mat(), hsv = new Mat(), score = new Mat(), bin = new Mat();
        Mat labels = new Mat(), stats = new Mat(), cents = new Mat();
        Mat hull = null, comp = new Mat();
        try {
            Imgproc.cvtColor(roi, rgb, Imgproc.COLOR_RGBA2RGB);
            Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV);
            List<Mat> ch = new ArrayList<>();
            Core.split(hsv, ch);
            Mat s = ch.get(1), v = ch.get(2);
            // score = (255 - V) + S, scaled into 8 bit
            Mat s16 = new Mat(), v16 = new Mat();
            s.convertTo(s16, CvType.CV_32F);
            v.convertTo(v16, CvType.CV_32F);
            Core.subtract(new Mat(v16.size(), CvType.CV_32F, new Scalar(255)), v16, v16);
            Core.add(v16, s16, s16);
            s16.convertTo(score, CvType.CV_8U, 0.5);
            s16.release(); v16.release();
            for (Mat m : ch) m.release();

            double t = Imgproc.threshold(score, bin, 0, 255, Imgproc.THRESH_BINARY | Imgproc.THRESH_OTSU);
            if (t * 2.0 < minOtsu) return null;  // score was scaled by 0.5
            Mat k = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, new Size(3, 3));
            Imgproc.morphologyEx(bin, bin, Imgproc.MORPH_OPEN, k);
            k.release();

            int n = Imgproc.connectedComponentsWithStats(bin, labels, stats, cents, 8, CvType.CV_32S);
            if (n <= 1) return null;

            hull = (hullMask != null && !hullMask.empty()) ? hullMask.submat(win).clone()
                    : Mat.zeros(win.height, win.width, CvType.CV_8UC1);
            if (hullMask == null || hullMask.empty()) {
                Imgproc.rectangle(hull, new org.opencv.core.Point(bbox.x - x0, bbox.y - y0),
                        new org.opencv.core.Point(bbox.x - x0 + bbox.width, bbox.y - y0 + bbox.height), new Scalar(255), -1);
            }
            double hullArea = Math.max(1, Core.countNonZero(hull));
            int dil = Math.max(2, (int) Math.round(Math.min(bbox.width, bbox.height) * overlapDilateRatio));
            Mat dk = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, new Size(2 * dil + 1, 2 * dil + 1));
            Imgproc.dilate(hull, hull, dk);
            dk.release();
            double maxArea = Math.max(hullArea * maxAreaRatio, (double) win.area() * maxWindowRatio);

            // overlap of every component with the detected hull
            double[] overlap = new double[n];
            int[] lab = new int[win.width * win.height];
            labels.get(0, 0, lab);
            byte[] hb = new byte[win.width * win.height];
            hull.get(0, 0, hb);
            for (int i = 0; i < lab.length; i++) if (hb[i] != 0 && lab[i] > 0) overlap[lab[i]]++;

            double bcx = bbox.x - x0 + bbox.width / 2.0, bcy = bbox.y - y0 + bbox.height / 2.0;
            int best = -1;
            double bestOv = -1, bestDist = Double.MAX_VALUE;
            for (int i = 1; i < n; i++) {
                double area = stats.get(i, Imgproc.CC_STAT_AREA)[0];
                if (area < hullArea * minAreaRatio || area > maxArea) continue;
                double dx = cents.get(i, 0)[0] - bcx, dy = cents.get(i, 1)[0] - bcy;
                double dist = dx * dx + dy * dy;
                if (overlap[i] > bestOv || (overlap[i] == bestOv && dist < bestDist)) {
                    best = i; bestOv = overlap[i]; bestDist = dist;
                }
            }
            if (best < 0 || bestOv <= 0) return null;

            Core.compare(labels, new Scalar(best), comp, Core.CMP_EQ);
            Rect cr = new Rect(
                    (int) stats.get(best, Imgproc.CC_STAT_LEFT)[0], (int) stats.get(best, Imgproc.CC_STAT_TOP)[0],
                    (int) stats.get(best, Imgproc.CC_STAT_WIDTH)[0], (int) stats.get(best, Imgproc.CC_STAT_HEIGHT)[0]);
            int e = Math.max(1, (int) Math.round(Math.min(cr.width, cr.height) * erodeRatio));
            Mat ek = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, new Size(2 * e + 1, 2 * e + 1));
            Mat eroded = new Mat();
            Imgproc.erode(comp, eroded, ek);
            ek.release();
            if (Core.countNonZero(eroded) < 9) { eroded.release(); eroded = comp.clone(); }
            Scalar mean = Core.mean(rgb, eroded);
            int used = Core.countNonZero(eroded);
            eroded.release();
            Log.d(TAG, String.format(Locale.US,
                    "film sample bbox=%s otsu=%.0f comp=%d area=%.0f hull=%.0f overlap=%.0f px=%d rgb=(%.0f,%.0f,%.0f)",
                    bbox, t * 2.0, best, stats.get(best, Imgproc.CC_STAT_AREA)[0], hullArea, bestOv, used,
                    mean.val[0], mean.val[1], mean.val[2]));
            return new double[]{mean.val[0], mean.val[1], mean.val[2]};
        } catch (RuntimeException ex) {
            Log.w(TAG, "film sampling failed, falling back: " + ex);
            return null;
        } finally {
            roi.release(); rgb.release(); hsv.release(); score.release(); bin.release();
            labels.release(); stats.release(); cents.release(); comp.release();
            if (hull != null) hull.release();
        }
    }
}
