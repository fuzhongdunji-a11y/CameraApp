package com.example.cameraapp.usb;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public class TetherPacketParserTest {

    private static byte[] jpeg(int size, int seed) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) b[i] = (byte) (i * 31 + seed);
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8;
        b[size - 2] = (byte) 0xFF; b[size - 1] = (byte) 0xD9;
        return b;
    }

    /** tether_camera.py の Link.send と同じ形式 */
    private static byte[] packet(int type, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xA5); out.write(0x5A); out.write(type);
        int n = body.length;
        out.write(n & 0xFF); out.write((n >> 8) & 0xFF); out.write((n >> 16) & 0xFF); out.write((n >> 24) & 0xFF);
        out.write(body, 0, n);
        return out.toByteArray();
    }

    private static byte[] image(long seq, int row, int col, byte[] jpeg) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int k = 0; k < 4; k++) out.write((int) (seq >> (8 * k)) & 0xFF);
        out.write(row); out.write(col);
        out.write(jpeg, 0, jpeg.length);
        return packet(1, out.toByteArray());
    }

    private static class Recorder implements TetherPacketParser.Listener {
        final List<byte[]> images = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        @Override public void onImage(long seq, int row, int col, byte[] jpeg) {
            images.add(jpeg);
            events.add("image " + seq + " " + row + " " + col);
        }
        @Override public void onLog(String text) { events.add("log " + text); }
        @Override public void onArea(int row, int col) { events.add("area " + row + " " + col); }
        @Override public void onDeviceStatus(boolean capturing, float green) {
            events.add(String.format(Locale.ROOT, "status %b %.3f", capturing, green));
        }
    }

    @Test
    public void allPacketTypesSplitAcrossReads() throws Exception {
        byte[] a = jpeg(30000, 1);
        byte[] b = jpeg(5000, 2);
        ByteArrayOutputStream s = new ByteArrayOutputStream();
        s.write("noise".getBytes(StandardCharsets.US_ASCII));
        s.write(packet(2, "camera ready".getBytes(StandardCharsets.UTF_8)));
        s.write(image(7, 1, 2, a));
        s.write(packet(3, new byte[]{0, 3}));
        s.write(packet(4, new byte[]{0, (byte) 0x6E, 0x00}));   // 停止中、緑 0.110
        s.write(packet(5, jpeg(8000, 4)));                       // 確認用の映像（読み飛ばす）
        s.write(image(8, 0, 3, b));
        byte[] stream = s.toByteArray();

        Recorder r = new Recorder();
        TetherPacketParser p = new TetherPacketParser(r);
        for (int i = 0; i < stream.length; i += 513) p.feed(stream, i, Math.min(513, stream.length - i));

        assertEquals(Arrays.asList("log camera ready", "image 7 1 2", "area 0 3", "status false 0.110", "image 8 0 3"), r.events);
        assertArrayEquals(a, r.images.get(0));
        assertArrayEquals(b, r.images.get(1));
    }

    @Test
    public void recoversAfterTruncatedPacket() throws Exception {
        byte[] a = jpeg(30000, 1);
        byte[] b = jpeg(5000, 2);
        ByteArrayOutputStream s = new ByteArrayOutputStream();
        s.write(image(1, 0, 0, a), 0, 200);   // 送信側が途中で捨てたパケット
        s.write(image(2, 0, 0, b));
        s.write(image(3, 0, 0, a));
        byte[] stream = s.toByteArray();

        Recorder r = new Recorder();
        TetherPacketParser p = new TetherPacketParser(r);
        p.feed(stream, 0, stream.length);
        assertEquals(Arrays.asList("image 2 0 0", "image 3 0 0"), r.events);
        assertArrayEquals(b, r.images.get(0));
        assertArrayEquals(a, r.images.get(1));
    }

    @Test
    public void rejectsBrokenLength() {
        Recorder r = new Recorder();
        TetherPacketParser p = new TetherPacketParser(r);
        byte[] bad = {(byte) 0xA5, 0x5A, 1, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x7F};
        p.feed(bad, 0, bad.length);
        byte[] ok = image(5, 0, 0, jpeg(100, 3));
        p.feed(ok, 0, ok.length);
        assertEquals(Arrays.asList("image 5 0 0"), r.events);
        assertEquals(1, p.getPacketsDropped());
    }
}
