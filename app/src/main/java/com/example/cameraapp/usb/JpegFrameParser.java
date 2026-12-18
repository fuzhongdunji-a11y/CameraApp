package com.example.cameraapp.usb;

/**
 * USB で ESP32 から届くバイト列から JPEG 画像を 1 枚ずつ取り出す。
 *
 * 1 枚分のデータの形式（ESP32 側のスケッチ firmware/esp32s3_usb_camera と同じ）:
 * <pre>
 *   'E' 'S' 'P' 'J'   … 先頭の目印（4 バイト）
 *   長さ               … JPEG のバイト数（4 バイト、リトルエンディアン）
 *   JPEG 本体          … 長さ分のバイト（FF D8 で始まる）
 * </pre>
 * 目印以外のバイト（ESP32 の起動ログなど）は読み飛ばし、データが途中で欠けても
 * 次の目印から読み直す。Android に依存しないので、PC の単体テストで確認できる。
 */
public final class JpegFrameParser {

    public interface Listener {
        void onFrame(byte[] jpeg);
    }

    static final byte[] MAGIC = {'E', 'S', 'P', 'J'};
    /** 1 枚の上限（これを超える長さは壊れたデータとして捨てる） */
    static final int MAX_FRAME_BYTES = 2 * 1024 * 1024;

    private static final int STATE_MAGIC = 0;
    private static final int STATE_LENGTH = 1;
    private static final int STATE_BODY = 2;

    private final Listener listener;
    private int state = STATE_MAGIC;
    private int magicPos = 0;
    private int lengthPos = 0;
    private int frameLength = 0;
    private byte[] body;
    private int bodyPos = 0;

    private long framesOk = 0;
    private long framesDropped = 0;

    public JpegFrameParser(Listener listener) {
        this.listener = listener;
    }

    public void feed(byte[] data, int offset, int length) {
        int i = offset;
        int end = offset + length;
        while (i < end) {
            switch (state) {
                case STATE_MAGIC: {
                    byte b = data[i++];
                    if (b == MAGIC[magicPos]) {
                        magicPos++;
                        if (magicPos == MAGIC.length) {
                            magicPos = 0;
                            lengthPos = 0;
                            frameLength = 0;
                            state = STATE_LENGTH;
                        }
                    } else {
                        // 'E' から目印をやり直せるようにする（例: "EESPJ"）
                        magicPos = (b == MAGIC[0]) ? 1 : 0;
                    }
                    break;
                }
                case STATE_LENGTH: {
                    frameLength |= (data[i++] & 0xFF) << (8 * lengthPos);
                    lengthPos++;
                    if (lengthPos == 4) {
                        if (frameLength < 4 || frameLength > MAX_FRAME_BYTES) {
                            framesDropped++;
                            state = STATE_MAGIC;
                        } else {
                            body = new byte[frameLength];
                            bodyPos = 0;
                            state = STATE_BODY;
                        }
                    }
                    break;
                }
                case STATE_BODY: {
                    int n = Math.min(end - i, frameLength - bodyPos);
                    System.arraycopy(data, i, body, bodyPos, n);
                    bodyPos += n;
                    i += n;
                    if (bodyPos == frameLength) {
                        byte[] frame = body;
                        body = null;
                        state = STATE_MAGIC;
                        if (isJpeg(frame)) {
                            framesOk++;
                            listener.onFrame(frame);
                        } else {
                            framesDropped++;
                            // 前のフレームが途中で欠けていると、次のフレームを本体として読み込んでしまう。
                            // 本体の中に目印があれば、そこから読み直して次のフレームを取りこぼさないようにする
                            int next = indexOfMagic(frame, 1);
                            if (next >= 0) feed(frame, next, frame.length - next);
                        }
                    }
                    break;
                }
                default:
                    state = STATE_MAGIC;
            }
        }
    }

    /** 読みかけのデータを捨てる（再接続時など） */
    public void reset() {
        state = STATE_MAGIC;
        magicPos = 0;
        body = null;
    }

    public long getFramesOk() { return framesOk; }

    public long getFramesDropped() { return framesDropped; }

    private static int indexOfMagic(byte[] a, int from) {
        outer:
        for (int i = from; i <= a.length - MAGIC.length; i++) {
            for (int k = 0; k < MAGIC.length; k++) {
                if (a[i + k] != MAGIC[k]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /** JPEG の先頭 (FF D8) と末尾 (FF D9) を確認する */
    static boolean isJpeg(byte[] f) {
        int n = f.length;
        if (n < 4 || (f[0] & 0xFF) != 0xFF || (f[1] & 0xFF) != 0xD8) return false;
        // ESP32 のカメラは末尾に 0 を数バイト付けることがあるので、末尾から FF D9 を探す
        for (int i = n - 1; i >= Math.max(1, n - 64); i--) {
            if ((f[i - 1] & 0xFF) == 0xFF && (f[i] & 0xFF) == 0xD9) return true;
        }
        return false;
    }
}
