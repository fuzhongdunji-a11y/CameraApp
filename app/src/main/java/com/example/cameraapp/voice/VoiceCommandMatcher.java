package com.example.cameraapp.voice;

import java.util.List;

/**
 * 音声認識の結果に「次へ」が含まれるかを判定する。Android に依存しないので単体テストできる。
 * 認識エンジンは「次へ」を「次え」「つぎへ」「ツギヘ」などと書くことがあるので、言い方の揺れも受け付ける。
 */
public final class VoiceCommandMatcher {

    private static final String[] NEXT_WORDS = {
            "次へ", "次え", "次に", "つぎへ", "つぎえ", "ツギヘ", "ツギエ", "次の区画", "ネクスト", "next"
    };

    private VoiceCommandMatcher() {}

    public static boolean isNext(String text) {
        if (text == null) return false;
        String t = text.replaceAll("[\\s　、。,.!！?？]", "").toLowerCase();
        if (t.isEmpty()) return false;
        for (String w : NEXT_WORDS) {
            if (t.contains(w.toLowerCase())) return true;
        }
        // 「次」だけで認識されることもある（短い発話）
        return t.equals("次") || t.equals("つぎ") || t.equals("ツギ");
    }

    public static boolean isNext(List<String> candidates) {
        if (candidates == null) return false;
        for (String c : candidates) {
            if (isNext(c)) return true;
        }
        return false;
    }
}
