package com.example.cameraapp.inference;

import android.graphics.Bitmap;

import androidx.annotation.Nullable;

/**
 * 撮影画面の「検出箇所」に出す、背景を除いた葉の写真を作る。
 *
 * 緑比率（InferencePipeline の calculateGreenRatioFast）と同じ「葉の緑」の条件で画素を分け、
 * 葉以外を透明にしたうえで、葉のある範囲だけを切り出す。毎フレーム動かすため、
 * 長い辺を MAX_SIDE までに縮めてから処理する（表示用で、判定や保存には使わない）。
 *
 * 判定・保存の処理は変えていない。PR #4 の MediaPipe による葉の切り抜き（LeafCropper）を取り込んだら、
 * その masked（葉の輪郭の外を塗ったもの）を表示する形に置き換えられる。
 */
public final class LeafBackgroundRemover {

    /** 表示用に縮める長い辺の画素数 */
    public static final int MAX_SIDE = 320;
    /** 葉の範囲を決めるとき、行・列ごとの葉の画素がこの割合未満なら端の点々（ノイズ）として外す */
    static final float EDGE_MIN_FRAC = 0.02f;
    /** 葉の画素が全体のこの割合未満なら、葉が写っていないとみなす */
    static final float MIN_LEAF_FRAC = 0.01f;

    private LeafBackgroundRemover() {}

    /**
     * 背景を除いた写真を返す。葉がほとんど写っていなければ null。
     */
    @Nullable
    public static Bitmap removeBackground(Bitmap src) {
        if (src == null || src.getWidth() == 0 || src.getHeight() == 0) return null;
        Bitmap small = src;
        int m = Math.max(src.getWidth(), src.getHeight());
        if (m > MAX_SIDE) {
            float sc = (float) MAX_SIDE / m;
            small = Bitmap.createScaledBitmap(src, Math.max(1, Math.round(src.getWidth() * sc)),
                    Math.max(1, Math.round(src.getHeight() * sc)), true);
        }
        int w = small.getWidth(), h = small.getHeight();
        int[] px = new int[w * h];
        small.getPixels(px, 0, w, 0, 0, w, h);

        int[] box = maskAndFindBox(px, w, h);
        if (box == null) return null;
        int bw = box[2] - box[0], bh = box[3] - box[1];
        int[] out = new int[bw * bh];
        for (int y = 0; y < bh; y++) {
            System.arraycopy(px, (box[1] + y) * w + box[0], out, y * bw, bw);
        }
        return Bitmap.createBitmap(out, bw, bh, Bitmap.Config.ARGB_8888);
    }

    /**
     * px の葉以外の画素を透明（0）にし、葉のある範囲 {left, top, right, bottom}（right・bottom は含まない）を返す。
     * 葉が少なすぎれば null。Android に依存しないので JVM のテストで確かめられる。
     */
    @Nullable
    static int[] maskAndFindBox(int[] px, int w, int h) {
        int[] rowCount = new int[h];
        int[] colCount = new int[w];
        int leaf = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                int p = px[i];
                if (isLeafPixel((p >> 16) & 0xFF, (p >> 8) & 0xFF, p & 0xFF)) {
                    rowCount[y]++;
                    colCount[x]++;
                    leaf++;
                } else {
                    px[i] = 0;
                }
            }
        }
        if (leaf < Math.max(1, MIN_LEAF_FRAC * w * h)) return null;

        int minRow = Math.max(1, Math.round(EDGE_MIN_FRAC * w));
        int minCol = Math.max(1, Math.round(EDGE_MIN_FRAC * h));
        int top = 0, bottom = h, left = 0, right = w;
        while (top < h && rowCount[top] < minRow) top++;
        while (bottom > top && rowCount[bottom - 1] < minRow) bottom--;
        while (left < w && colCount[left] < minCol) left++;
        while (right > left && colCount[right - 1] < minCol) right--;
        if (right - left < 2 || bottom - top < 2) return null;
        return new int[]{left, top, right, bottom};
    }

    /** InferencePipeline の緑比率と同じ条件（G が R・B より強く、色相 80〜160°、彩度 0.5 以上、明度 0.25 以上） */
    static boolean isLeafPixel(int r, int g, int b) {
        if (!(g > r * 1.25f && g > b * 1.15f && g > 45)) return false;
        // ここに来るのは G が最大のときだけ
        int max = g;
        int min = Math.min(r, b);
        float delta = max - min;
        if (delta <= 0) return false;
        float hue = 60f * (((float) (b - r)) / delta + 2f);
        if (hue < 0) hue += 360f;
        float sat = delta / max;
        float val = max / 255f;
        return hue >= 80f && hue <= 160f && sat >= 0.50f && val >= 0.25f;
    }
}
