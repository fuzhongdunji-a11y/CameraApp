package com.example.cameraapp.usb;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

public class JpegFrameParserTest {

    private static byte[] jpeg(int size, int seed) {
        byte[] b = new byte[size];
        for (int i = 0; i < size; i++) b[i] = (byte) (i * 31 + seed);
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8;
        b[size - 2] = (byte) 0xFF; b[size - 1] = (byte) 0xD9;
        return b;
    }

    private static byte[] packet(byte[] jpeg) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('E'); out.write('S'); out.write('P'); out.write('J');
        int n = jpeg.length;
        out.write(n & 0xFF); out.write((n >> 8) & 0xFF); out.write((n >> 16) & 0xFF); out.write((n >> 24) & 0xFF);
        out.write(jpeg, 0, n);
        return out.toByteArray();
    }

    @Test
    public void framesSplitAcrossReadsAndNoise() throws Exception {
        byte[] a = jpeg(30000, 1);
        byte[] b = jpeg(5000, 2);
        ByteArrayOutputStream s = new ByteArrayOutputStream();
        s.write("ESP-ROM boot log EESP\r\n".getBytes("US-ASCII"));
        s.write(packet(a));
        s.write(packet(a), 0, 100);            // 途中で切れたフレーム
        s.write(packet(b));
        s.write(packet(a));
        byte[] stream = s.toByteArray();

        List<byte[]> got = new ArrayList<>();
        JpegFrameParser p = new JpegFrameParser(got::add);
        for (int i = 0; i < stream.length; i += 777) {
            p.feed(stream, i, Math.min(777, stream.length - i));
        }
        // 欠けたフレームだけを捨て、その後ろの b と a は受け取れる
        assertEquals(3, got.size());
        assertArrayEquals(a, got.get(0));
        assertArrayEquals(b, got.get(1));
        assertArrayEquals(a, got.get(2));
    }

    @Test
    public void rejectsBrokenLength() {
        List<byte[]> got = new ArrayList<>();
        JpegFrameParser p = new JpegFrameParser(got::add);
        byte[] bad = {'E', 'S', 'P', 'J', (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x7F};
        p.feed(bad, 0, bad.length);
        byte[] ok = packet(jpeg(100, 3));
        p.feed(ok, 0, ok.length);
        assertEquals(1, got.size());
        assertEquals(1, p.getFramesDropped());
    }
}
