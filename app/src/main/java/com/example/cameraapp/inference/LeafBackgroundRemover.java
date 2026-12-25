package com.example.cameraapp.inference;

import android.graphics.Bitmap;

import androidx.annotation.Nullable;

/**
 * 撮影画面の「検出箇所」に出す、背景を除いた葉の写真を作る。
 *
 * いちばん大きい緑のかたまりを葉とみなし、その外側を透明にしたうえで、葉のある範囲だけを切り出す。
 * 葉に囲まれた病斑（茶色など）は残す。毎フレーム動かすため、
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
        int n = w * h;
        boolean[] green = new boolean[n];
        for (int i = 0; i < n; i++) {
            int p = px[i];
            green[i] = isLeafPixel((p >> 16) & 0xFF, (p >> 8) & 0xFF, p & 0xFF);
        }

        // いちばん大きい緑のかたまりだけを葉とする（離れた小さな緑は背景）
        int[] group = new int[n];
        int[] queue = new int[n];
        int groups = 0, best = 0, bestSize = 0;
        for (int i = 0; i < n; i++) {
            if (!green[i] || group[i] != 0) continue;
            int size = flood(i, green, true, group, ++groups, queue, w, h);
            if (size > bestSize) {
                bestSize = size;
                best = groups;
            }
        }
        if (bestSize < Math.max(1, MIN_LEAF_FRAC * n)) return null;

        // 画像の端からたどれる「葉でない所」だけを背景とする。葉に囲まれた茶色の病斑などは消さずに残す
        boolean[] leafMask = new boolean[n];
        for (int i = 0; i < n; i++) leafMask[i] = group[i] == best;
        int[] outside = new int[n];
        for (int x = 0; x < w; x++) {
            floodOutside(x, leafMask, outside, queue, w, h);
            floodOutside((h - 1) * w + x, leafMask, outside, queue, w, h);
        }
        for (int y = 0; y < h; y++) {
            floodOutside(y * w, leafMask, outside, queue, w, h);
            floodOutside(y * w + w - 1, leafMask, outside, queue, w, h);
        }

        int[] rowCount = new int[h];
        int[] colCount = new int[w];
        for (int i = 0; i < n; i++) {
            if (outside[i] != 0) {
                px[i] = 0;
            } else {
                rowCount[i / w]++;
                colCount[i % w]++;
            }
        }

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

    private static void floodOutside(int start, boolean[] leafMask, int[] outside, int[] queue, int w, int h) {
        if (!leafMask[start] && outside[start] == 0) flood(start, leafMask, false, outside, 1, queue, w, h);
    }

    /** start から上下左右につながる mask == value の画素に印 id を付け、その数を返す */
    private static int flood(int start, boolean[] mask, boolean value, int[] mark, int id, int[] queue, int w, int h) {
        int head = 0, tail = 0;
        queue[tail++] = start;
        mark[start] = id;
        while (head < tail) {
            int i = queue[head++];
            int x = i % w, y = i / w;
            for (int k = 0; k < 4; k++) {
                int nx = x + (k == 0 ? 1 : k == 1 ? -1 : 0), ny = y + (k == 2 ? 1 : k == 3 ? -1 : 0);
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;
                int j = ny * w + nx;
                if (mask[j] != value || mark[j] != 0) continue;
                mark[j] = id;
                queue[tail++] = j;
            }
        }
        return tail;
    }

    /** 葉らしい緑〜黄緑。黄色くなった部分も残すため、緑比率の条件より広くしている（色相 50〜165°、彩度 0.25 以上、明度 0.2 以上） */
    static boolean isLeafPixel(int r, int g, int b) {
        int max = Math.max(r, Math.max(g, b));
        float delta = max - Math.min(r, Math.min(g, b));
        if (delta <= 0 || max == b) return false;
        float hue = max == g ? 60f * ((b - r) / delta + 2f) : 60f * ((g - b) / delta);
        return hue >= 50f && hue <= 165f && delta / max >= 0.25f && max >= 51;
    }
}
