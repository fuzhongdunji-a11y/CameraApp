package com.example.cameraapp.inference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class FrameSimilarityTest {

    private static int[] gradient(int offset, int brightness) {
        int[] px = new int[FrameSimilarity.W * FrameSimilarity.H];
        for (int y = 0; y < FrameSimilarity.H; y++) {
            for (int x = 0; x < FrameSimilarity.W; x++) {
                int v = Math.max(0, Math.min(255, ((x + offset) % FrameSimilarity.W) * 8 + brightness));
                px[y * FrameSimilarity.W + x] = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
        }
        return px;
    }

    @Test
    public void brightnessChangeOnlyIsSimilar() {
        float[] a = FrameSimilarity.thumbnailFromArgb(gradient(0, 0));
        float[] b = FrameSimilarity.thumbnailFromArgb(gradient(0, 5));
        assertTrue(FrameSimilarity.meanAbsDiff(a, b) < FrameSimilarity.DIFF_THRESHOLD);
    }

    @Test
    public void shiftedSceneIsDifferent() {
        float[] a = FrameSimilarity.thumbnailFromArgb(gradient(0, 0));
        float[] b = FrameSimilarity.thumbnailFromArgb(gradient(10, 0));
        assertTrue(FrameSimilarity.meanAbsDiff(a, b) >= FrameSimilarity.DIFF_THRESHOLD);
    }

    @Test
    public void skipsOnlySimilarFramesInSameCellAndWithinTime() {
        FrameSimilarity s = new FrameSimilarity();
        float[] a = FrameSimilarity.thumbnailFromArgb(gradient(0, 0));
        float[] moved = FrameSimilarity.thumbnailFromArgb(gradient(10, 0));
        assertFalse(s.shouldSkip(a, 1, 0));          // 最初は比べる相手がない
        assertEquals(-1f, s.lastDiff(), 0f);
        assertTrue(s.shouldSkip(a, 1, 1000));        // 同じ写真
        assertFalse(s.shouldSkip(a, 2, 1200));       // 区画が変わった
        assertFalse(s.shouldSkip(moved, 2, 1400));   // 写真が変わった
        assertTrue(s.shouldSkip(moved, 2, 1600));
        assertFalse(s.shouldSkip(moved, 2, 1400 + FrameSimilarity.MAX_SKIP_MS)); // 長く判定していない
    }
}
