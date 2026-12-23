package com.example.cameraapp.usb;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

/**
 * USB ケーブルでつないだ装着カメラ（Raspberry Pi 版 tether_camera.py。ESP32 版 Sketch_08 も同じ形式）
 * から画像などを受け取り、コマンドを送る。
 *
 * Pi は USB ガジェット（g_serial）、ESP32-S3 はネイティブ USB で、どちらもスマホからは
 * USB シリアル（CDC-ACM）に見える。Android の USB ホスト API でデータ用インターフェースの
 * バルク IN を読み続け、{@link TetherPacketParser} でパケットに分ける。コマンドはバルク OUT に
 * 1 行のテキスト（改行で終わり）で送る。
 *
 * 外部ライブラリは使っていない。CH340 / CP210x などの USB-シリアル変換チップには対応しない。
 */
public class UsbCameraReceiver {

    public interface Callback {
        /** 画像を 1 枚受け取ったとき（受信スレッドから呼ばれる）。row, col はカメラ側の区画（0 始まり） */
        void onFrame(Bitmap bitmap, int row, int col);

        /** カメラ側で区画が切り替わったとき（受信スレッド） */
        default void onArea(int row, int col) {}

        /** カメラ側の撮影状態（緑不足で停止中なら capturing=false）（受信スレッド） */
        default void onDeviceStatus(boolean capturing, float greenRatio) {}

        /** カメラ側のログ（受信スレッド） */
        default void onDeviceLog(String text) {}

        /** SD の控えの取り込み（PiCaptureFetcher に渡す）。USB の受信スレッドで呼ばれる */
        default void onRunList(String text) {}
        default void onFile(String path, byte[] data) {}
        default void onFetchDone(String text) {}

        /** USB 機器を開いて受信を始めたとき（UI スレッド） */
        default void onConnected() {}

        /** 接続状態が変わったとき（受信スレッドや UI スレッドから呼ばれる） */
        void onStatus(String message, boolean connected);
    }

    private static final String TAG = "UsbCamera";
    private static final String ACTION_USB_PERMISSION = "com.example.cameraapp.USB_PERMISSION";
    /** Linux の USB ガジェット（Raspberry Pi の g_serial）のベンダー ID */
    private static final int VENDOR_LINUX_GADGET = 0x0525;
    /** Espressif の USB ベンダー ID（ESP32-S3 のネイティブ USB） */
    private static final int VENDOR_ESPRESSIF = 0x303A;

    private static final int USB_CLASS_CDC_DATA = 0x0A;
    private static final int USB_CLASS_COMM = 0x02;
    // CDC のクラスリクエスト
    private static final int REQ_TYPE_CLASS_OUT = 0x21;
    private static final int SET_LINE_CODING = 0x20;
    private static final int SET_CONTROL_LINE_STATE = 0x22;

    private final Context context;
    private final UsbManager usbManager;
    private final Callback callback;

    private boolean started = false;
    private boolean permissionRequested = false;

    private UsbDevice device;
    private UsbDeviceConnection connection;
    private UsbInterface dataInterface;
    private UsbInterface commInterface;
    private volatile UsbEndpoint outEndpoint;
    private final java.util.concurrent.ExecutorService sendExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();
    private Thread readThread;
    private volatile boolean reading = false;

    public UsbCameraReceiver(Context context, Callback callback) {
        this.context = context.getApplicationContext();
        this.usbManager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        this.callback = callback;
    }

    /** USB 受信を始める（つながっている機器を探し、なければ接続を待つ） */
    public void start() {
        if (started) return;
        started = true;
        permissionRequested = false;
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        ContextCompat.registerReceiver(context, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        connectToAvailableDevice();
    }

    /** USB 受信を止める */
    public void stop() {
        if (!started) return;
        started = false;
        try {
            context.unregisterReceiver(usbReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        closeConnection();
    }

    public boolean isStarted() { return started; }

    /** 接続中なら、カメラにコマンドを 1 行送る（例: "A 0 2"、"P"、"SHUTDOWN"）。改行は自動で付ける */
    public void sendCommand(String line) {
        sendExecutor.execute(() -> {
            UsbDeviceConnection conn = connection;
            UsbEndpoint out = outEndpoint;
            if (conn == null || out == null || !reading) return;
            byte[] data = (line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            int n = conn.bulkTransfer(out, data, data.length, 500);
            Log.i(TAG, "command \"" + line + "\" -> " + n);
        });
    }

    /** ESP32 らしい機器（CDC のデータ用インターフェースを持つ機器）がつながっているか */
    public boolean hasCandidateDevice() {
        return findDevice() != null;
    }

    @Nullable
    private UsbDevice findDevice() {
        if (usbManager == null) return null;
        UsbDevice fallback = null;
        for (UsbDevice d : usbManager.getDeviceList().values()) {
            if (findDataInterface(d) == null) continue;
            if (d.getVendorId() == VENDOR_LINUX_GADGET || d.getVendorId() == VENDOR_ESPRESSIF) return d;
            if (fallback == null) fallback = d;
        }
        return fallback;
    }

    @Nullable
    private static UsbInterface findDataInterface(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface intf = d.getInterface(i);
            if (intf.getInterfaceClass() == USB_CLASS_CDC_DATA && findBulkIn(intf) != null) return intf;
        }
        return null;
    }

    @Nullable
    private static UsbInterface findCommInterface(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface intf = d.getInterface(i);
            if (intf.getInterfaceClass() == USB_CLASS_COMM) return intf;
        }
        return null;
    }

    @Nullable
    private static UsbEndpoint findBulkIn(UsbInterface intf) {
        return findBulk(intf, UsbConstants.USB_DIR_IN);
    }

    @Nullable
    private static UsbEndpoint findBulk(UsbInterface intf, int direction) {
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint ep = intf.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK
                    && ep.getDirection() == direction) return ep;
        }
        return null;
    }

    private void connectToAvailableDevice() {
        if (!started || reading) return;
        UsbDevice d = findDevice();
        if (d == null) {
            callback.onStatus("USB機器が見つかりません（装着カメラをつないでください）", false);
            return;
        }
        if (usbManager.hasPermission(d)) {
            openDevice(d);
        } else if (!permissionRequested) {
            permissionRequested = true;
            callback.onStatus("USBの使用を許可してください", false);
            requestPermission(d);
        }
    }

    private void requestPermission(UsbDevice d) {
        Intent intent = new Intent(ACTION_USB_PERMISSION).setPackage(context.getPackageName());
        int flags = 0;
        // 許可の結果（EXTRA_PERMISSION_GRANTED）をシステムが書き込めるよう、Android 12 以降は MUTABLE が必要
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags |= PendingIntent.FLAG_MUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(context, 0, intent, flags);
        usbManager.requestPermission(d, pi);
    }

    private void openDevice(UsbDevice d) {
        UsbInterface data = findDataInterface(d);
        UsbEndpoint in = data != null ? findBulkIn(data) : null;
        if (in == null) {
            callback.onStatus("この機器からは画像を受け取れません", false);
            return;
        }
        UsbDeviceConnection conn = usbManager.openDevice(d);
        if (conn == null) {
            callback.onStatus("USB機器を開けませんでした", false);
            return;
        }
        UsbInterface comm = findCommInterface(d);
        if (comm != null) conn.claimInterface(comm, true);
        if (!conn.claimInterface(data, true)) {
            conn.close();
            callback.onStatus("USB機器を使用できませんでした", false);
            return;
        }
        if (comm != null) {
            // 115200bps 8N1（ネイティブ USB では速度は関係ないが、送っておくと安定する機器がある）
            byte[] lineCoding = {0x00, (byte) 0xC2, 0x01, 0x00, 0x00, 0x00, 0x08};
            conn.controlTransfer(REQ_TYPE_CLASS_OUT, SET_LINE_CODING, 0, comm.getId(), lineCoding, lineCoding.length, 500);
            // DTR=1, RTS=0（ポートを開いたことを ESP32 に知らせる。RTS を立てると ESP32 がリセットされるので立てない）
            conn.controlTransfer(REQ_TYPE_CLASS_OUT, SET_CONTROL_LINE_STATE, 0x01, comm.getId(), null, 0, 500);
        }

        device = d;
        connection = conn;
        dataInterface = data;
        commInterface = comm;
        outEndpoint = findBulk(data, UsbConstants.USB_DIR_OUT);
        reading = true;
        readThread = new Thread(() -> readLoop(conn, in), "UsbCameraRead");
        readThread.start();
        callback.onStatus("USB接続: 受信待ち", true);
        callback.onConnected();
        Log.i(TAG, String.format("opened VID=%04X PID=%04X", d.getVendorId(), d.getProductId()));
    }

    private void readLoop(UsbDeviceConnection conn, UsbEndpoint in) {
        final long[] lastReport = {SystemClock.elapsedRealtime()};
        final int[] framesSinceReport = {0};
        TetherPacketParser parser = new TetherPacketParser(new TetherPacketParser.Listener() {
            @Override
            public void onImage(long seq, int row, int col, byte[] jpeg) {
                Bitmap bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
                if (bmp == null) return;
                framesSinceReport[0]++;
                long now = SystemClock.elapsedRealtime();
                if (now - lastReport[0] >= 1000) {
                    float fps = framesSinceReport[0] * 1000f / (now - lastReport[0]);
                    callback.onStatus(String.format(java.util.Locale.getDefault(),
                            "USB受信中 %.1f枚/秒 %dx%d", fps, bmp.getWidth(), bmp.getHeight()), true);
                    lastReport[0] = now;
                    framesSinceReport[0] = 0;
                }
                callback.onFrame(bmp, row, col);
            }

            @Override
            public void onLog(String text) {
                Log.i(TAG, "device: " + text);
                callback.onDeviceLog(text);
            }

            @Override
            public void onArea(int row, int col) {
                callback.onArea(row, col);
            }

            @Override
            public void onRunList(String text) {
                callback.onRunList(text);
            }

            @Override
            public void onFile(String path, byte[] data) {
                callback.onFile(path, data);
            }

            @Override
            public void onFetchDone(String text) {
                callback.onFetchDone(text);
            }

            @Override
            public void onDeviceStatus(boolean capturing, float greenRatio) {
                callback.onDeviceStatus(capturing, greenRatio);
            }
        });
        // Android 8.1 以前は 1 回の転送が 16KB までなので 16KB ずつ読む
        byte[] buf = new byte[16 * 1024];
        while (reading) {
            int n = conn.bulkTransfer(in, buf, buf.length, 500);
            if (n > 0) parser.feed(buf, 0, n);
            // n < 0 はタイムアウトか切断。切断は ACTION_USB_DEVICE_DETACHED で止める
        }
        Log.i(TAG, "read loop end: ok=" + parser.getPacketsOk() + " dropped=" + parser.getPacketsDropped());
    }

    private void closeConnection() {
        reading = false;
        Thread t = readThread;
        readThread = null;
        if (t != null) {
            try {
                t.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        UsbDeviceConnection conn = connection;
        connection = null;
        if (conn != null) {
            if (dataInterface != null) conn.releaseInterface(dataInterface);
            if (commInterface != null) conn.releaseInterface(commInterface);
            conn.close();
        }
        dataInterface = null;
        commInterface = null;
        outEndpoint = null;
        device = null;
    }

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent.getAction();
            UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (ACTION_USB_PERMISSION.equals(action)) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (granted && d != null && started && !reading) {
                    openDevice(d);
                } else if (started) {
                    callback.onStatus("USBの使用が許可されませんでした", false);
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                permissionRequested = false;
                connectToAvailableDevice();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                if (d != null && device != null && d.getDeviceName().equals(device.getDeviceName())) {
                    closeConnection();
                    callback.onStatus("USB機器が外れました（つなぎ直すと再開します）", false);
                }
            }
        }
    };
}
