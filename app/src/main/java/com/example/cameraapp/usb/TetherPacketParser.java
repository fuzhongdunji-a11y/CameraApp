package com.example.cameraapp.usb;

import java.nio.charset.StandardCharsets;

/**
 * USB で装着カメラ（Raspberry Pi 版 tether_camera.py / ESP32 版 Sketch_08）から届くバイト列を
 * パケットに分ける。Android に依存しないので、PC の単体テストで確認できる。
 *
 * 1 パケット = 0xA5 0x5A | 種類(1B) | 長さ(4B, リトルエンディアン) | 中身
 * <pre>
 *   種類 1: 画像  中身 = 連番(4B LE) 行(1B) 列(1B) JPEG本体
 *   種類 2: 文字  中身 = UTF-8 のログ文字列
 *   種類 3: 区画  中身 = 行(1B) 列(1B)
 *   種類 4: 状態  中身 = 撮影中なら1・停止中なら0(1B) 緑の割合×1000(2B LE)
 *   種類 5: 確認用の映像  中身 = JPEG本体（"V 1" のときだけ送られる。判別には使わないので読み飛ばす）
 *   種類 6: SD の控えの一覧（"L" への返事）  中身 = UTF-8 で 1 行に 1 つ "runNNNN 枚数 バイト数"
 *   種類 7: SD の控えのファイル（"F runNNNN" への返事）  中身 = パスの長さ(1B) パス(UTF-8, 例 run0013/12.jpg) ファイル本体
 *   種類 8: 取り込みの終わり  中身 = UTF-8 "runNNNN 送ったファイル数" または "runNNNN ERR 理由"
 * </pre>
 * 送信側は送れなかったパケットを途中で捨てることがあるので、壊れたパケットは捨てて
 * 次の 0xA5 0x5A から読み直す（前のパケットの中に次の先頭があれば、そこから読み直す）。
 */
public final class TetherPacketParser {

    public interface Listener {
        /** 画像（row, col は 0 始まり） */
        void onImage(long seq, int row, int col, byte[] jpeg);

        /** カメラ側のログ */
        default void onLog(String text) {}

        /** 区画が切り替わった（0 始まり） */
        default void onArea(int row, int col) {}

        /** 撮影中か（緑不足で停止中なら false）と緑の割合 */
        default void onDeviceStatus(boolean capturing, float greenRatio) {}

        /** SD の控えの一覧（種類 6） */
        default void onRunList(String text) {}

        /** SD の控えのファイル 1 つ（種類 7）。path は "run0013/12.jpg" の形だけが届く */
        default void onFile(String path, byte[] data) {}

        /** 1 つの run の取り込みが終わった（種類 8） */
        default void onFetchDone(String text) {}
    }

    static final int SYNC1 = 0xA5;
    static final int SYNC2 = 0x5A;
    static final int TYPE_IMAGE = 1;
    static final int TYPE_LOG = 2;
    static final int TYPE_AREA = 3;
    static final int TYPE_STATUS = 4;
    static final int TYPE_PREVIEW = 5;
    static final int TYPE_RUN_LIST = 6;
    static final int TYPE_FILE = 7;
    static final int TYPE_FETCH_DONE = 8;
    /** 種類 7 のパスとして受け付ける形（フォルダの外に書き込まれないように） */
    private static final java.util.regex.Pattern FILE_PATH =
            java.util.regex.Pattern.compile("run\\d{4,}/[A-Za-z0-9_\\-]+\\.(jpg|csv)");
    /** 1 パケットの上限（これを超える長さは壊れたデータとして捨てる） */
    static final int MAX_PACKET_BYTES = 4 * 1024 * 1024;

    private static final int ST_SYNC1 = 0;
    private static final int ST_SYNC2 = 1;
    private static final int ST_TYPE = 2;
    private static final int ST_LENGTH = 3;
    private static final int ST_BODY = 4;

    private final Listener listener;
    private int state = ST_SYNC1;
    private int type;
    private int lengthPos;
    private long length;
    private byte[] body;
    private int bodyPos;

    private long packetsOk = 0;
    private long packetsDropped = 0;

    public TetherPacketParser(Listener listener) {
        this.listener = listener;
    }

    public void feed(byte[] data, int offset, int len) {
        int i = offset;
        int end = offset + len;
        while (i < end) {
            switch (state) {
                case ST_SYNC1:
                    if ((data[i++] & 0xFF) == SYNC1) state = ST_SYNC2;
                    break;
                case ST_SYNC2: {
                    int b = data[i++] & 0xFF;
                    if (b == SYNC2) state = ST_TYPE;
                    else if (b != SYNC1) state = ST_SYNC1;   // A5 A5 5A にも対応
                    break;
                }
                case ST_TYPE:
                    type = data[i++] & 0xFF;
                    if (type >= TYPE_IMAGE && type <= TYPE_FETCH_DONE) {
                        lengthPos = 0;
                        length = 0;
                        state = ST_LENGTH;
                    } else {
                        packetsDropped++;
                        state = ST_SYNC1;
                    }
                    break;
                case ST_LENGTH:
                    length |= (long) (data[i++] & 0xFF) << (8 * lengthPos);
                    if (++lengthPos == 4) {
                        if (length > MAX_PACKET_BYTES || !plausibleLength(type, length)) {
                            packetsDropped++;
                            state = ST_SYNC1;
                        } else {
                            body = new byte[(int) length];
                            bodyPos = 0;
                            state = ST_BODY;
                            if (length == 0) finishPacket();
                        }
                    }
                    break;
                case ST_BODY: {
                    int n = Math.min(end - i, body.length - bodyPos);
                    System.arraycopy(data, i, body, bodyPos, n);
                    bodyPos += n;
                    i += n;
                    if (bodyPos == body.length) finishPacket();
                    break;
                }
                default:
                    state = ST_SYNC1;
            }
        }
    }

    private static boolean plausibleLength(int type, long length) {
        switch (type) {
            case TYPE_IMAGE: return length >= 6 + 4;   // 連番・行・列 + JPEG の先頭と末尾
            case TYPE_AREA: return length == 2;
            case TYPE_STATUS: return length == 3;
            case TYPE_PREVIEW: return length >= 4;
            case TYPE_FILE: return length >= 2;
            default: return true;
        }
    }

    private void finishPacket() {
        byte[] b = body;
        int t = type;
        body = null;
        state = ST_SYNC1;
        if (dispatch(t, b)) {
            packetsOk++;
        } else {
            packetsDropped++;
            // 前のパケットが途中で欠けていると、次のパケットを中身として読み込んでしまう。
            // 中身の中に次の先頭があれば、そこから読み直して取りこぼさないようにする
            int next = indexOfSync(b, 1);
            if (next >= 0) feed(b, next, b.length - next);
        }
    }

    private boolean dispatch(int t, byte[] b) {
        switch (t) {
            case TYPE_IMAGE: {
                if (!isJpeg(b, 6)) return false;
                long seq = (b[0] & 0xFFL) | (b[1] & 0xFFL) << 8 | (b[2] & 0xFFL) << 16 | (b[3] & 0xFFL) << 24;
                byte[] jpeg = new byte[b.length - 6];
                System.arraycopy(b, 6, jpeg, 0, jpeg.length);
                listener.onImage(seq, b[4] & 0xFF, b[5] & 0xFF, jpeg);
                return true;
            }
            case TYPE_LOG:
                listener.onLog(new String(b, StandardCharsets.UTF_8));
                return true;
            case TYPE_AREA:
                listener.onArea(b[0] & 0xFF, b[1] & 0xFF);
                return true;
            case TYPE_STATUS: {
                int permille = (b[1] & 0xFF) | (b[2] & 0xFF) << 8;
                if (permille > 1000) return false;
                listener.onDeviceStatus(b[0] != 0, permille / 1000f);
                return true;
            }
            case TYPE_PREVIEW:
                // 確認用の映像（ピント合わせなど）は判別に使わない。壊れていたら次の先頭を探し直す
                return isJpeg(b, 0);
            case TYPE_RUN_LIST:
                listener.onRunList(new String(b, StandardCharsets.UTF_8));
                return true;
            case TYPE_FILE: {
                int n = b[0] & 0xFF;
                if (n == 0 || 1 + n > b.length) return false;
                String path = new String(b, 1, n, StandardCharsets.UTF_8);
                if (!FILE_PATH.matcher(path).matches()) return false;
                if (path.endsWith(".jpg") && !isJpeg(b, 1 + n)) return false;
                byte[] data = new byte[b.length - 1 - n];
                System.arraycopy(b, 1 + n, data, 0, data.length);
                listener.onFile(path, data);
                return true;
            }
            case TYPE_FETCH_DONE:
                listener.onFetchDone(new String(b, StandardCharsets.UTF_8).trim());
                return true;
            default:
                return false;
        }
    }

    /** 読みかけのデータを捨てる（再接続時など） */
    public void reset() {
        state = ST_SYNC1;
        body = null;
    }

    public long getPacketsOk() { return packetsOk; }

    public long getPacketsDropped() { return packetsDropped; }

    private static int indexOfSync(byte[] a, int from) {
        for (int i = from; i < a.length - 1; i++) {
            if ((a[i] & 0xFF) == SYNC1 && (a[i + 1] & 0xFF) == SYNC2) return i;
        }
        return -1;
    }

    /** JPEG の先頭 (FF D8) と末尾 (FF D9) を確認する */
    static boolean isJpeg(byte[] f, int start) {
        int n = f.length;
        if (n - start < 4 || (f[start] & 0xFF) != 0xFF || (f[start + 1] & 0xFF) != 0xD8) return false;
        // 末尾に 0 が数バイト付くことがあるので、末尾から FF D9 を探す
        for (int i = n - 1; i >= Math.max(start + 1, n - 64); i--) {
            if ((f[i - 1] & 0xFF) == 0xFF && (f[i] & 0xFF) == 0xD9) return true;
        }
        return false;
    }
}
