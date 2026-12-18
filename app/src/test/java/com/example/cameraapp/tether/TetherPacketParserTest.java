package com.example.cameraapp.tether;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class TetherPacketParserTest {

    private static byte[] packet(int type, byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0xA5); o.write(0x5A); o.write(type);
        int n = body.length;
        o.write(n & 0xFF); o.write((n >> 8) & 0xFF); o.write((n >> 16) & 0xFF); o.write((n >> 24) & 0xFF);
        o.write(body, 0, n);
        return o.toByteArray();
    }

    private static class Rec implements TetherPacketParser.Listener {
        final List<String> events = new ArrayList<>();
        byte[] lastJpeg;
        @Override public void onImage(long seq, int row, int col, byte[] jpeg) { events.add("img " + seq + " " + row + " " + col); lastJpeg = jpeg; }
        @Override public void onLog(String m) { events.add("log " + m); }
        @Override public void onArea(int r, int c) { events.add("area " + r + " " + c); }
        @Override public void onStatus(boolean cap, float g) { events.add("status " + cap + " " + Math.round(g * 1000)); }
        @Override public void onPreview(byte[] j) { events.add("preview " + j.length); }
    }

    @Test
    public void parsesAllTypesSplitIntoSingleBytes() {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
        byte[] img = new byte[6 + jpeg.length];
        img[0] = (byte) 0x2C; img[1] = 0x01; // 連番 300
        img[4] = 1; img[5] = 0;
        System.arraycopy(jpeg, 0, img, 6, jpeg.length);
        all.write(0x00); all.write(0xA5); all.write(0x13); // ゴミ（読み飛ばされる）
        byte[][] pkts = {
                packet(1, img),
                packet(2, "起動しました".getBytes(StandardCharsets.UTF_8)),
                packet(3, new byte[]{0, 1}),
                packet(4, new byte[]{1, (byte) 0x6E, 0x00}), // 0.110
                packet(5, new byte[]{9, 9, 9}),
                packet(9, new byte[]{7}),                     // 知らない種類
                packet(3, new byte[]{1, 1}),
        };
        for (byte[] p : pkts) all.write(p, 0, p.length);
        byte[] data = all.toByteArray();

        Rec rec = new Rec();
        TetherPacketParser parser = new TetherPacketParser(rec);
        for (byte b : data) parser.feed(new byte[]{b});

        assertEquals(List.of("img 300 1 0", "log 起動しました", "area 0 1", "status true 110", "preview 3", "area 1 1"), rec.events);
        assertArrayEquals(jpeg, rec.lastJpeg);
    }

    @Test
    public void parsesWholeBufferAtOnceAndResyncsAfterHugeLength() {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] bad = {(byte) 0xA5, 0x5A, 1, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x7F}; // 長さが大きすぎる
        all.write(bad, 0, bad.length);
        byte[] p = packet(4, new byte[]{0, 0, 0});
        all.write(p, 0, p.length);
        Rec rec = new Rec();
        new TetherPacketParser(rec).feed(all.toByteArray());
        assertEquals(List.of("status false 0"), rec.events);
    }

    @Test
    public void handlesRepeatedA5BeforeMagic() {
        byte[] p = packet(3, new byte[]{0, 0});
        byte[] data = new byte[p.length + 2];
        data[0] = (byte) 0xA5; data[1] = (byte) 0xA5;
        System.arraycopy(p, 1, data, 2, p.length - 1); // A5 A5 A5 5A ...
        Rec rec = new Rec();
        new TetherPacketParser(rec).feed(data);
        assertTrue(rec.events.contains("area 0 0"));
        assertFalse(rec.events.isEmpty());
    }
}
