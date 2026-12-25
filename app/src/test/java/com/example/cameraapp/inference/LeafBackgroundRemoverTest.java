package com.example.cameraapp.inference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LeafBackgroundRemoverTest {

    private static final int LEAF = 0xFF2E9A3A;   // 葉の緑
    private static final int SOIL = 0xFF6B4F35;   // 土の茶色

    @Test
    public void leafGreenIsLeaf_soilAndGrayAreNot() {
        assertTrue(LeafBackgroundRemover.isLeafPixel(0x2E, 0x9A, 0x3A));
        assertFalse(LeafBackgroundRemover.isLeafPixel(0x6B, 0x4F, 0x35));
        assertFalse(LeafBackgroundRemover.isLeafPixel(120, 120, 120));
        assertFalse(LeafBackgroundRemover.isLeafPixel(10, 30, 10)); // 暗すぎる
    }

    @Test
    public void backgroundBecomesTransparent_andBoxFitsLeaf() {
        int w = 40, h = 30;
        int[] px = new int[w * h];
        for (int i = 0; i < px.length; i++) px[i] = SOIL;
        // 葉: x 10..24, y 5..19
        for (int y = 5; y < 20; y++) for (int x = 10; x < 25; x++) px[y * w + x] = LEAF;

        int[] box = LeafBackgroundRemover.maskAndFindBox(px, w, h);
        assertArrayEquals(new int[]{10, 5, 25, 20}, box);
        assertEquals(0, px[0]);
        assertEquals(LEAF, px[5 * w + 10]);
    }

    @Test
    public void noLeaf_returnsNull() {
        int w = 20, h = 20;
        int[] px = new int[w * h];
        for (int i = 0; i < px.length; i++) px[i] = SOIL;
        assertNull(LeafBackgroundRemover.maskAndFindBox(px, w, h));
    }

    @Test
    public void strayGreenDotAtEdgeIsIgnored() {
        int w = 100, h = 100;
        int[] px = new int[w * h];
        for (int i = 0; i < px.length; i++) px[i] = SOIL;
        for (int y = 30; y < 70; y++) for (int x = 30; x < 70; x++) px[y * w + x] = LEAF;
        px[0] = LEAF; // 端の 1 画素だけの緑
        int[] box = LeafBackgroundRemover.maskAndFindBox(px, w, h);
        assertArrayEquals(new int[]{30, 30, 70, 70}, box);
    }

    @Test
    public void brownSpotInsideLeafIsKept_andSeparateGreenIsRemoved() {
        int w = 60, h = 60;
        int[] px = new int[w * h];
        for (int i = 0; i < px.length; i++) px[i] = SOIL;
        for (int y = 10; y < 40; y++) for (int x = 10; x < 40; x++) px[y * w + x] = LEAF;
        for (int y = 20; y < 26; y++) for (int x = 20; x < 26; x++) px[y * w + x] = SOIL; // 葉の中の病斑
        for (int y = 50; y < 56; y++) for (int x = 50; x < 56; x++) px[y * w + x] = LEAF; // 離れた緑

        int[] box = LeafBackgroundRemover.maskAndFindBox(px, w, h);
        assertArrayEquals(new int[]{10, 10, 40, 40}, box);
        assertEquals(SOIL, px[22 * w + 22]);
        assertEquals(0, px[52 * w + 52]);
    }
}
