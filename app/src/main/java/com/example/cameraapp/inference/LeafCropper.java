package com.example.cameraapp.inference;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.ByteBufferExtractor;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Detection;
import com.google.mediapipe.tasks.components.containers.NormalizedKeypoint;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenterResult;
import com.google.mediapipe.tasks.vision.interactivesegmenter.InteractiveSegmenter;
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 写真から葉を1枚ずつ切り抜く（MediaPipe、Apache 2.0。モデルはアプリに同梱し CPU で動かす）。
 *
 *   1. 葉の検出モデル（assets/leaf_detector.tflite）で葉の枠を見つける（スコアの高い順に最大 maxLeaves 枚）
 *   2. 枠の中心を「タップ位置」として Interactive Segmenter（assets/magic_touch.tflite）で葉の輪郭を取る
 *   3. 輪郭は枠の中だけを使い、輪郭の外を黒で塗る。枠の中の葉の割合が MIN_MASK_IN_BOX 未満なら枠だけを使う
 *
 * 学習スクリプト tools/train_pepper_seg_classifier.py の crop（leaf_crops）と同じ手順・同じ値にすること。
 * 以前は ML Kit の Subject Segmentation を使っていたが、Nothing Phone (3a) で Google Play 開発者サービス側の
 * モジュールが落ちた（2026-11-25）ため置き換えた。
 */
public class LeafCropper implements AutoCloseable {

    public static final float DET_SCORE = 0.3f;
    public static final float MIN_MASK_IN_BOX = 0.2f;
    public static final int MAX_SIDE = 1024;

    /** 1枚の葉の切り抜き結果。 */
    public static class Crop {
        public final int index;        // スコアの高い順の番号
        public final Rect box;         // 元の写真での枠
        public final float score;      // 葉の検出のスコア
        public final float maskFrac;   // 枠の中で葉と判定された割合
        public final Bitmap masked;    // 輪郭の外を黒で塗ったもの（枠の大きさ）
        public final Bitmap boxed;     // 枠で切り出しただけのもの

        Crop(int index, Rect box, float score, float maskFrac, Bitmap masked, Bitmap boxed) {
            this.index = index; this.box = box; this.score = score; this.maskFrac = maskFrac;
            this.masked = masked; this.boxed = boxed;
        }
    }

    private final ObjectDetector detector;
    private final InteractiveSegmenter segmenter;

    public LeafCropper(Context context) {
        detector = ObjectDetector.createFromOptions(context, ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("leaf_detector.tflite")
                        .setDelegate(Delegate.CPU).build())
                .setRunningMode(RunningMode.IMAGE)
                .setMaxResults(10)
                .setScoreThreshold(0.05f)
                .build());
        segmenter = InteractiveSegmenter.createFromOptions(context, InteractiveSegmenter.InteractiveSegmenterOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("magic_touch.tflite")
                        .setDelegate(Delegate.CPU).build())
                .setOutputCategoryMask(true)
                .setOutputConfidenceMasks(false)
                .build());
    }

    /** 長い辺を MAX_SIDE までに縮めた ARGB_8888 の画像にする（学習スクリプトと同じ前処理）。 */
    public static Bitmap prepare(Bitmap src) {
        Bitmap bm = src.getConfig() == Bitmap.Config.ARGB_8888 ? src : src.copy(Bitmap.Config.ARGB_8888, false);
        int m = Math.max(bm.getWidth(), bm.getHeight());
        if (m <= MAX_SIDE) return bm;
        float sc = (float) MAX_SIDE / m;
        return Bitmap.createScaledBitmap(bm, Math.round(bm.getWidth() * sc), Math.round(bm.getHeight() * sc), true);
    }

    /** 葉を切り抜く。src は prepare() を通したもの。葉が見つからなければ空のリスト。 */
    public List<Crop> process(Bitmap src, int maxLeaves) {
        int W = src.getWidth(), H = src.getHeight();
        MPImage image = new BitmapImageBuilder(src).build();
        List<Detection> dets = new ArrayList<>();
        for (Detection d : detector.detect(image).detections()) {
            if (!d.categories().isEmpty() && d.categories().get(0).score() >= DET_SCORE) dets.add(d);
        }
        Collections.sort(dets, (a, b) -> Float.compare(b.categories().get(0).score(), a.categories().get(0).score()));

        List<Crop> out = new ArrayList<>();
        for (Detection d : dets) {
            if (out.size() >= maxLeaves) break;
            RectF r = d.boundingBox();
            int x0 = Math.max(0, (int) r.left), y0 = Math.max(0, (int) r.top);
            int x1 = Math.min(W, (int) r.right), y1 = Math.min(H, (int) r.bottom);
            if (x1 - x0 < 16 || y1 - y0 < 16) continue;

            InteractiveSegmenter.RegionOfInterest roi = InteractiveSegmenter.RegionOfInterest.create(
                    NormalizedKeypoint.create((x0 + x1) / 2f / W, (y0 + y1) / 2f / H));
            ImageSegmenterResult res = segmenter.segment(image, roi);
            Bitmap boxed = Bitmap.createBitmap(src, x0, y0, x1 - x0, y1 - y0);
            Bitmap masked = boxed.copy(Bitmap.Config.ARGB_8888, true);
            float frac = 0f;
            if (res.categoryMask().isPresent()) {
                MPImage maskImg = res.categoryMask().get();
                ByteBuffer buf = ByteBufferExtractor.extract(maskImg);
                int mw = maskImg.getWidth();
                int bw = x1 - x0, bh = y1 - y0;
                int[] px = new int[bw * bh];
                masked.getPixels(px, 0, bw, 0, 0, bw, bh);
                int inside = 0;
                for (int y = 0; y < bh; y++) {
                    for (int x = 0; x < bw; x++) {
                        boolean leaf = buf.get((y0 + y) * mw + (x0 + x)) == 0;  // 0 = タップ位置の物
                        if (leaf) inside++;
                        else px[y * bw + x] = 0xFF000000;
                    }
                }
                frac = (float) inside / (bw * bh);
                if (frac >= MIN_MASK_IN_BOX) masked.setPixels(px, 0, bw, 0, 0, bw, bh);
                else masked = boxed;  // 切り抜き失敗。枠だけを使う
            } else {
                masked = boxed;
            }
            out.add(new Crop(out.size(), new Rect(x0, y0, x1, y1), d.categories().get(0).score(), frac, masked, boxed));
        }
        return out;
    }

    @Override
    public void close() {
        detector.close();
        segmenter.close();
    }
}
