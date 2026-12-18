package com.example.cameraapp.voice;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;

public class VoiceCommandMatcherTest {

    @Test
    public void acceptsVariantsOfNext() {
        for (String s : new String[]{"次へ", "次え", "つぎへ", "ツギヘ", "次", "はい 次へ", "次へ。", "Next"}) {
            assertTrue(s, VoiceCommandMatcher.isNext(s));
        }
        assertTrue(VoiceCommandMatcher.isNext(Arrays.asList("月へ", "次へ")));
    }

    @Test
    public void rejectsOtherSpeech() {
        for (String s : new String[]{"", "こんにちは", "止まれ", "月", "次回の予定", null}) {
            assertFalse(String.valueOf(s), VoiceCommandMatcher.isNext(s));
        }
        assertFalse(VoiceCommandMatcher.isNext(Arrays.asList("前へ", "戻る")));
    }
}
