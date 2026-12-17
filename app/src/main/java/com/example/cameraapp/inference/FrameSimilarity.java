package com.example.cameraapp.inference;

import android.graphics.Bitmap;

/**
 * 前に判定した写真と今の写真がどれだけ似ているかを調べ、ほぼ同じなら判定を省くために使う。
 *
 * 写真を 32x24 の白黒に縮め、明るさの平均をそろえたうえで、画素ごとの差の平均（0〜255）を求める。
 *   - 差の平均が DIFF_THRESHOLD 未満なら「同じ写真」とみなす
 *   - 明るさの平均をそろえるので、露出が少し変わっただけでは「違う写真」にならない
 * 比べる相手は「最後に判定した写真」。少しずつ動いたときも、差がたまればいつか判定し直す。
 * 似ていても MAX_SKIP_MS より長く判定していなければ、念のため判定し直す。
 *
 * DIFF_THRESHOLD は仮の値。ハウスで止まっているとき・歩いているときの差の値を画面で見て決め直すこと。
 */
public class FrameSimilarity {

    public static final int W = 32;
    public static final int H = 24;
    public static final float DIFF_THRESHOLD = 8f;
    public static final long MAX_SKIP_MS = 5000;

    private float[] reference;     // 最後に判定した写真の縮小画像
    private long referenceTime;
    private int referenceCell = -1;
    private float lastDiff = -1f;

    /** 写真を縮小した白黒画像（平均を引いたもの）にする。 */
    public static float[] thumbnail(Bitmap bmp) {
        Bitmap small = Bitmap.createScaledBitmap(bmp, W, H, true);
        int[] px = new int[W * H];
        small.getPixels(px, 0, W, 0, 0, W, H);
        if (small != bmp) small.recycle();
        return thumbnailFromArgb(px);
    }

    /** ARGB の画素（W*H 個）から、平均を引いた白黒の値を作る。 */
    public static float[] thumbnailFromArgb(int[] argb) {
        float[] g = new float[argb.length];
        float sum = 0;
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i];
            int r = (p >> 16) & 0xFF, gr = (p >> 8) & 0xFF, b = p & 0xFF;
            g[i] = 0.299f * r + 0.587f * gr + 0.114f * b;
            sum += g[i];
        }
        float mean = argb.length == 0 ? 0 : sum / argb.length;
        for (int i = 0; i < g.length; i++) g[i] -= mean;
        return g;
    }

    /** 2枚の縮小画像の、画素ごとの差の平均（0〜255）。 */
    public static float meanAbsDiff(float[] a, float[] b) {
        float s = 0;
        for (int i = 0; i < a.length; i++) s += Math.abs(a[i] - b[i]);
        return a.length == 0 ? 0 : s / a.length;
    }

    /**
     * 判定を省いてよいか。前に判定した写真と同じ区画で、差が小さく、前の判定から MAX_SKIP_MS 以内なら true。
     * 省かない（false の）ときは、この写真を次に比べる相手として覚える。
     */
    public synchronized boolean shouldSkip(float[] thumb, int cell, long nowMs) {
        if (reference != null && cell == referenceCell) {
            lastDiff = meanAbsDiff(reference, thumb);
            if (lastDiff < DIFF_THRESHOLD && nowMs - referenceTime < MAX_SKIP_MS) {
                return true;
            }
        } else {
            lastDiff = -1f;
        }
        reference = thumb;
        referenceTime = nowMs;
        referenceCell = cell;
        return false;
    }

    /** 直前に比べたときの差（比べる相手がなかったときは -1）。画面表示用。 */
    public synchronized float lastDiff() {
        return lastDiff;
    }

    /** 区画の切り替えや異常記録の開始などで、比べる相手を忘れる。 */
    public synchronized void reset() {
        reference = null;
        referenceCell = -1;
        lastDiff = -1f;
    }
}
