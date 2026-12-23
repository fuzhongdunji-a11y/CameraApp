package com.example.cameraapp.usb;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

public class PiCaptureFetcherTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static byte[] jpeg(int seed) {
        byte[] b = new byte[50];
        for (int i = 0; i < b.length; i++) b[i] = (byte) (i * 7 + seed);
        b[0] = (byte) 0xFF; b[1] = (byte) 0xD8; b[48] = (byte) 0xFF; b[49] = (byte) 0xD9;
        return b;
    }

    private static byte[] packet(int type, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xA5); out.write(0x5A); out.write(type);
        int n = body.length;
        out.write(n & 0xFF); out.write((n >> 8) & 0xFF); out.write((n >> 16) & 0xFF); out.write((n >> 24) & 0xFF);
        out.write(body, 0, n);
        return out.toByteArray();
    }

    private static byte[] filePacket(String path, byte[] data) {
        byte[] p = path.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(p.length);
        out.write(p, 0, p.length);
        out.write(data, 0, data.length);
        return packet(7, out.toByteArray());
    }

    private static byte[] text(int type, String s) {
        return packet(type, s.getBytes(StandardCharsets.UTF_8));
    }

    /** Pi の代わり: 届いたコマンドに一覧とファイルで答える */
    private static class FakePi {
        final List<String> commands = new ArrayList<>();
        TetherPacketParser parser;

        void handle(String cmd) {
            commands.add(cmd);
            if (cmd.equals("L")) {
                feed(text(6, "run0001 0 120\nrun0002 2 300\nrun0003 1 200\nbroken line\n"));
            } else if (cmd.equals("F run0002")) {
                feed(filePacket("run0002/0.jpg", jpeg(1)));
                feed(filePacket("run0002/1.jpg", jpeg(2)));
                feed(filePacket("run0002/log.csv", "image,row\n".getBytes(StandardCharsets.UTF_8)));
                feed(text(8, "run0002 3"));
            } else if (cmd.equals("F run0003")) {
                feed(filePacket("run0003/../../evil.jpg", jpeg(3))); // 受け付けない
                feed(filePacket("run0003/5.jpg", jpeg(4)));
                feed(text(8, "run0003 1"));
            }
        }

        void feed(byte[] b) {
            parser.feed(b, 0, b.length);
        }
    }

    private static class Result implements PiCaptureFetcher.Listener {
        Boolean ok;
        String message;
        @Override public void onProgress(String m) {}
        @Override public void onFinished(boolean ok, String m) { this.ok = ok; this.message = m; }
    }

    private PiCaptureFetcher setup(File base, FakePi pi, Result result) {
        PiCaptureFetcher f = new PiCaptureFetcher(base, pi::handle, result);
        pi.parser = new TetherPacketParser(new TetherPacketParser.Listener() {
            @Override public void onImage(long seq, int row, int col, byte[] jpeg) {}
            @Override public void onRunList(String t) { f.onRunList(t); }
            @Override public void onFile(String p, byte[] d) { f.onFile(p, d); }
            @Override public void onFetchDone(String t) { f.onFetchDone(t); }
        });
        return f;
    }

    @Test
    public void fetchesMissingRunsAndSkipsCompleteOnes() throws Exception {
        File base = tmp.newFolder("pi_captures");
        FakePi pi = new FakePi();
        Result result = new Result();
        PiCaptureFetcher f = setup(base, pi, result);

        f.start();
        assertEquals(List.of("L", "F run0002", "F run0003"), pi.commands);
        assertTrue(result.ok);
        assertFalse(f.isActive());
        assertArrayEquals(jpeg(1), Files.readAllBytes(new File(base, "run0002/0.jpg").toPath()));
        assertTrue(new File(base, "run0002/log.csv").exists());
        assertTrue(new File(base, "run0003/5.jpg").exists());
        assertFalse(new File(tmp.getRoot(), "evil.jpg").exists());
        assertEquals(2, f.countLocalJpg("run0002"));

        // 2 回目は揃っているので一覧を聞くだけ
        pi.commands.clear();
        f.start();
        assertEquals(List.of("L"), pi.commands);
        assertTrue(result.ok);
    }

    @Test
    public void piErrorStopsFetch() throws Exception {
        File base = tmp.newFolder("pi_captures");
        Result result = new Result();
        List<String> sent = new ArrayList<>();
        PiCaptureFetcher f = new PiCaptureFetcher(base, sent::add, result);
        f.start();
        f.onRunList("run0013 5 999");
        f.onFetchDone("run0013 ERR read failed");
        assertFalse(result.ok);
        assertFalse(f.isActive());
        assertEquals(List.of("L", "F run0013"), sent);
    }

    @Test
    public void parsesRunList() {
        List<PiCaptureFetcher.RunInfo> l = PiCaptureFetcher.parseRunList("run0013 247 25000000\r\nxx 1\nrun0014 0\n");
        assertEquals(2, l.size());
        assertEquals("run0013", l.get(0).name);
        assertEquals(247, l.get(0).jpgCount);
    }
}
