package com.example.cameraapp.inference;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 区画（1株）ごとに、フレームの病気の確率を集めてまとめる。
 *
 * 区画のスコア = 集めたフレームのうち、病気の確率が高い方から TOP_K 枚の平均（TOP_K 枚に満たなければ全部の平均）。
 *   - 全部の平均だと、病気の葉が一部にしか写っていない株で確率が薄まり、見逃しやすい
 *   - 一番高い1枚だけだと、誤検出が大きく増える（132枚の評価で確認）
 * 新しいフレームが来ても上位の平均は下がらないので、一度「病気」になった区画はその区画にいる間は病気のまま。
 *
 * しきい値 THRESHOLD は、132枚（PlantDoc）の評価の1フレームの値（0.3: 正答率 76.5%、見逃し 12/71、誤検出 19/61）を
 * 仮に使っている。複数フレームをまとめると値が上がりやすいので、ハウスで撮った動画で決め直すこと。
 */
public class CellAggregator {

    public static final int TOP_K = 3;
    public static final float THRESHOLD = 0.3f;

    private int cellIndex = -1;
    private final List<Float> probs = new ArrayList<>();

    /** フレームの確率を追加し、その区画の今のスコアを返す。区画が変わったら前の区画の分は捨てる。 */
    public synchronized float add(int cell, float diseaseProb) {
        if (cell != cellIndex) {
            cellIndex = cell;
            probs.clear();
        }
        probs.add(diseaseProb);
        return score();
    }

    /** 今の区画のスコア（フレームがなければ 0）。 */
    public synchronized float score() {
        if (probs.isEmpty()) return 0f;
        List<Float> s = new ArrayList<>(probs);
        Collections.sort(s, Collections.reverseOrder());
        int k = Math.min(TOP_K, s.size());
        float sum = 0f;
        for (int i = 0; i < k; i++) sum += s.get(i);
        return sum / k;
    }

    public synchronized int frameCount() { return probs.size(); }

    public static boolean isDiseased(float score) { return score >= THRESHOLD; }
}
