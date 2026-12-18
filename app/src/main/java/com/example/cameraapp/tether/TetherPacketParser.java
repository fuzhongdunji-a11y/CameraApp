package com.example.cameraapp.tether;

import java.nio.charset.StandardCharsets;

/**
 * Pi（tether_camera.py）/ ESP32（Sketch_08）から USB シリアルで届くバイト列をパケットに分ける。
 *
 * 1パケット = 0xA5 0x5A | 種類(1B) | 長さ(4B, little endian) | 中身
 *   種類 1: 画像  中身 = 連番(4B LE) 行(1B) 列(1B) JPEG本体
 *   種類 2: 文字  中身 = UTF-8 のログ文字列
 *   種類 3: 区画  中身 = 行(1B) 列(1B)
 *   種類 4: 状態  中身 = 撮影中なら1・停止中なら0(1B) 緑の割合×1000(2B LE)
 *   種類 5: 確認用の映像  中身 = JPEG 本体（読み飛ばしてよい）
 *
 * データは途中で切れて届くので、feed() に届いた分を順に渡す。Android に依存しないので単体テストできる。
 */
public class TetherPacketParser {

    public static final int TYPE_IMAGE = 1;
    public static final int TYPE_LOG = 2;
    public static final int TYPE_AREA = 3;
    public static final int TYPE_STATUS = 4;
    public static final int TYPE_PREVIEW = 5;

    /** これより大きい長さはヘッダの読み違いとみなして捨てる（画像は 1 枚およそ 60〜170KB） */
    public static final int MAX_BODY = 4 * 1024 * 1024;

    public interface Listener {
        /** 種類 1。jpeg は JPEG 本体だけ */
        default void onImage(long seq, int row, int col, byte[] jpeg) {}
        default void onLog(String message) {}
        default void onArea(int row, int col) {}
        /** greenRatio は 0〜1 */
        default void onStatus(boolean capturing, float greenRatio) {}
        default void onPreview(byte[] jpeg) {}
    }

    private static final int HEADER = 7;

    private final Listener listener;
    private final byte[] header = new byte[HEADER];
    private int headerLen = 0;
    private int type;
    private byte[] body;
    private int bodyLen = 0;

    public TetherPacketParser(Listener listener) {
        this.listener = listener;
    }

    public void reset() {
        headerLen = 0;
        body = null;
        bodyLen = 0;
    }

    public void feed(byte[] data) {
        feed(data, 0, data.length);
    }

    public void feed(byte[] data, int off, int len) {
        int i = off;
        int end = off + len;
        while (i < end) {
            if (body == null) {
                byte b = data[i++];
                // 先頭 2 バイトが合うまで 1 バイトずつずらして探す
                if (headerLen == 0 && b != (byte) 0xA5) continue;
                if (headerLen == 1 && b != (byte) 0x5A) {
                    headerLen = (b == (byte) 0xA5) ? 1 : 0;
                    continue;
                }
                header[headerLen++] = b;
                if (headerLen == HEADER) {
                    headerLen = 0;
                    type = header[2] & 0xFF;
                    long n = (header[3] & 0xFFL) | (header[4] & 0xFFL) << 8
                            | (header[5] & 0xFFL) << 16 | (header[6] & 0xFFL) << 24;
                    if (n > MAX_BODY) continue; // 読み違い。次の 0xA5 から探し直す
                    body = new byte[(int) n];
                    bodyLen = 0;
                    if (n == 0) deliver();
                }
            } else {
                int take = Math.min(end - i, body.length - bodyLen);
                System.arraycopy(data, i, body, bodyLen, take);
                bodyLen += take;
                i += take;
                if (bodyLen == body.length) deliver();
            }
        }
    }

    private void deliver() {
        byte[] b = body;
        body = null;
        bodyLen = 0;
        try {
            switch (type) {
                case TYPE_IMAGE:
                    if (b.length < 6) return;
                    long seq = (b[0] & 0xFFL) | (b[1] & 0xFFL) << 8 | (b[2] & 0xFFL) << 16 | (b[3] & 0xFFL) << 24;
                    byte[] jpeg = new byte[b.length - 6];
                    System.arraycopy(b, 6, jpeg, 0, jpeg.length);
                    listener.onImage(seq, b[4] & 0xFF, b[5] & 0xFF, jpeg);
                    break;
                case TYPE_LOG:
                    listener.onLog(new String(b, StandardCharsets.UTF_8));
                    break;
                case TYPE_AREA:
                    if (b.length >= 2) listener.onArea(b[0] & 0xFF, b[1] & 0xFF);
                    break;
                case TYPE_STATUS:
                    if (b.length >= 3) {
                        int g = (b[1] & 0xFF) | (b[2] & 0xFF) << 8;
                        listener.onStatus(b[0] != 0, g / 1000f);
                    }
                    break;
                case TYPE_PREVIEW:
                    listener.onPreview(b);
                    break;
                default:
                    break; // 知らない種類は読み飛ばす
            }
        } catch (RuntimeException ignored) {
            // 受け取り側の例外で受信を止めない
        }
    }
}
