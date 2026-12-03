package com.example.cameraapp.inference;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.util.Log;

import org.tensorflow.lite.Interpreter;

import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.List;
import java.util.Locale;

/**
 * ピーマンの1フレームの「病気の確率」を出す。
 *
 *   1. LeafCropper で葉を最大 MAX_LEAVES 枚、輪郭で切り抜く（輪郭の外は黒）
 *   2. 切り抜いた葉で学習し直したモデル（assets/pepper_leaf_model.tflite）で、葉ごとに判定する
 *   3. 左右反転した葉も判定して平均する（テスト時の拡張）
 *   4. 葉ごとの確率を平均して、そのフレームの確率にする。葉が見つからなければ写真全体を判定する
 *
 * tools/train_pepper_seg_classifier.py の S1f（subject_mask、平均、左右反転あり）と同じ手順。
 * モデルは同スクリプトの train --final が書き出す final_subject_mask.tflite を pepper_leaf_model.tflite として置く。
 * モデルの出力は [病気(Bacterial spot), 健康] の2つ。入力は 0〜255 のまま（モデル内で 1/255 する）。
 */
public class PepperLeafJudge implements AutoCloseable {

    public static final String MODEL_ASSET = "pepper_leaf_model.tflite";
    public static final int MAX_LEAVES = 5;
    public static final int NUM_THREADS = 4;
    /**
     * 左右反転した葉も判定して平均するか。実機で分類が葉1枚あたり 0.5〜0.9 秒かかったため、2026-12-03 に止めた。
     * PlantDoc 132枚の評価（しきい値 0.3）では、反転あり 76.5%（見逃し12、誤検出19）、なし 75.8%（見逃し10、誤検出22）で差は小さい。
     */
    public static final boolean USE_FLIP = false;

    /** 1フレームの判定結果。 */
    public static class FrameResult {
        public final float diseaseProb;  // 病気の確率（0〜1）
        public final int leaves;         // 判定に使った葉の数（0 なら写真全体で判定）
        public final long millis;        // 処理にかかった時間
        public final long cropMillis;    // そのうち葉の検出・切り抜きにかかった時間

        FrameResult(float diseaseProb, int leaves, long millis, long cropMillis) {
            this.diseaseProb = diseaseProb; this.leaves = leaves; this.millis = millis; this.cropMillis = cropMillis;
        }
    }

    private final LeafCropper cropper;
    private final Interpreter tflite;
    private final int inputSize;

    /** モデルが assets にない場合などは例外を投げる（呼び出し側は今までの判定に戻す）。 */
    public PepperLeafJudge(Context context) throws Exception {
        AssetFileDescriptor fd = context.getAssets().openFd(MODEL_ASSET);
        try (FileInputStream in = new FileInputStream(fd.getFileDescriptor())) {
            // 実機で1枚約1.1秒かかったため、CPU の複数コアを使う（判定結果は変わらない）
            Interpreter.Options opt = new Interpreter.Options().setNumThreads(NUM_THREADS);
            tflite = new Interpreter(in.getChannel().map(FileChannel.MapMode.READ_ONLY, fd.getStartOffset(), fd.getDeclaredLength()), opt);
        }
        inputSize = tflite.getInputTensor(0).shape()[1];
        cropper = new LeafCropper(context);
    }

    /** 1フレームを判定する。バックグラウンドのスレッドで呼ぶこと。 */
    public synchronized FrameResult judge(Bitmap frame) {
        long t0 = System.currentTimeMillis();
        Bitmap src = LeafCropper.prepare(frame);
        List<LeafCropper.Crop> crops = cropper.process(src, MAX_LEAVES);
        long cropMs = System.currentTimeMillis() - t0;
        float sum = 0f;
        if (crops.isEmpty()) {
            sum = probLeaf(src);
        } else {
            for (LeafCropper.Crop c : crops) sum += probLeaf(c.masked);
            sum /= crops.size();
        }
        long ms = System.currentTimeMillis() - t0;
        Log.d("PEPPER_JUDGE", String.format(Locale.US, "p=%.3f leaves=%d %dms (crop %dms, classify %dms)",
                sum, crops.size(), ms, cropMs, ms - cropMs));
        return new FrameResult(sum, crops.size(), ms, cropMs);
    }

    private float probLeaf(Bitmap bm) {
        return USE_FLIP ? probWithFlip(bm) : prob(bm);
    }

    private float probWithFlip(Bitmap bm) {
        Matrix m = new Matrix();
        m.preScale(-1f, 1f);
        Bitmap flipped = Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
        return (prob(bm) + prob(flipped)) / 2f;
    }

    /** 病気（出力0）の確率。温度スケーリングはかけない（しきい値は学習スクリプトの評価と同じ値で使う）。 */
    private float prob(Bitmap bm) {
        Bitmap r = Bitmap.createScaledBitmap(bm, inputSize, inputSize, true);
        ByteBuffer buf = ByteBuffer.allocateDirect(4 * inputSize * inputSize * 3).order(ByteOrder.nativeOrder());
        int[] px = new int[inputSize * inputSize];
        r.getPixels(px, 0, inputSize, 0, 0, inputSize, inputSize);
        for (int p : px) {
            buf.putFloat((p >> 16) & 0xFF);
            buf.putFloat((p >> 8) & 0xFF);
            buf.putFloat(p & 0xFF);
        }
        buf.rewind();
        float[][] out = new float[1][tflite.getOutputTensor(0).shape()[1]];
        tflite.run(buf, out);
        return out[0][0];
    }

    @Override
    public synchronized void close() {
        cropper.close();
        tflite.close();
    }
}
