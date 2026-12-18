package com.example.cameraapp.tether;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Raspberry Pi（tether_camera.py、USB ガジェットの CDC ACM = /dev/ttyGS0）との USB シリアル接続。
 * スマホが USB ホストになり、usb-serial-for-android で CDC ACM として開く。
 *
 * 送る:  sendCommand("N") → "N\n"（次の区画）など。コマンド一覧は tether_camera.py の先頭を参照。
 * 受け取る: TetherPacketParser で分けたパケットを Listener にメインスレッドで渡す
 *          （画像の受信・表示はまだアプリ側で使っていない。onImage で受け取れる）。
 *
 * ESP32 版（Sketch_08）も同じ形式なので、そのままつながる。
 */
public class PiTetherLink {

    private static final String TAG = "PiTetherLink";
    private static final String ACTION_USB_PERMISSION = "com.example.cameraapp.USB_PERMISSION";
    private static final int WRITE_TIMEOUT_MS = 1000;
    /** CDC ACM では速度は使われないが、設定しておく（Sketch_08 と同じ値） */
    private static final int BAUD = 921600;

    public enum State { DISCONNECTED, WAITING_PERMISSION, CONNECTED }

    public interface Listener extends TetherPacketParser.Listener {
        /** message は画面に出せる短い説明 */
        default void onStateChanged(State state, String message) {}
    }

    private final Context context;
    private final Listener listener;
    private final UsbManager usbManager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final TetherPacketParser parser;

    private UsbSerialPort port;
    private SerialInputOutputManager ioManager;
    private State state = State.DISCONNECTED;
    private boolean receiverRegistered = false;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    connect();
                } else {
                    setState(State.DISCONNECTED, "USB の使用が許可されませんでした");
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                if (state == State.DISCONNECTED) connect();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                disconnect("Pi が外れました");
            }
        }
    };

    public PiTetherLink(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.usbManager = (UsbManager) this.context.getSystemService(Context.USB_SERVICE);
        // パケットはメインスレッドで Listener に渡す
        this.parser = new TetherPacketParser(new TetherPacketParser.Listener() {
            @Override public void onImage(long seq, int row, int col, byte[] jpeg) { main.post(() -> listener.onImage(seq, row, col, jpeg)); }
            @Override public void onLog(String m) { main.post(() -> listener.onLog(m)); }
            @Override public void onArea(int row, int col) { main.post(() -> listener.onArea(row, col)); }
            @Override public void onStatus(boolean cap, float g) { main.post(() -> listener.onStatus(cap, g)); }
            @Override public void onPreview(byte[] jpeg) { main.post(() -> listener.onPreview(jpeg)); }
        });
    }

    /** USB の抜き差しの監視を始める（onStart などで呼ぶ） */
    public void start() {
        if (receiverRegistered) return;
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_USB_PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        ContextCompat.registerReceiver(context, usbReceiver, f, ContextCompat.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;
    }

    /** 切断して監視をやめる（onDestroy などで呼ぶ） */
    public void stop() {
        disconnect(null);
        if (receiverRegistered) {
            try { context.unregisterReceiver(usbReceiver); } catch (IllegalArgumentException ignored) {}
            receiverRegistered = false;
        }
    }

    public void shutdown() {
        stop();
        writer.shutdown();
    }

    public boolean isConnected() {
        return state == State.CONNECTED;
    }

    public State getState() {
        return state;
    }

    /** つながっている CDC ACM などのシリアル機器を探して開く。許可がなければ許可を求める。 */
    public void connect() {
        if (state == State.CONNECTED) return;
        List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
        if (drivers.isEmpty()) {
            setState(State.DISCONNECTED, "Pi が見つかりません（USB と書かれた方の端子につないでください）");
            return;
        }
        UsbSerialDriver driver = drivers.get(0);
        UsbDevice device = driver.getDevice();
        if (!usbManager.hasPermission(device)) {
            Intent intent = new Intent(ACTION_USB_PERMISSION).setPackage(context.getPackageName());
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
            PendingIntent pi = PendingIntent.getBroadcast(context, 0, intent, flags);
            setState(State.WAITING_PERMISSION, "USB の使用を許可してください");
            usbManager.requestPermission(device, pi);
            return;
        }
        UsbDeviceConnection connection = usbManager.openDevice(device);
        if (connection == null) {
            setState(State.DISCONNECTED, "USB を開けませんでした");
            return;
        }
        try {
            UsbSerialPort p = driver.getPorts().get(0);
            p.open(connection);
            try {
                p.setParameters(BAUD, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            } catch (UnsupportedOperationException ignored) {
                // CDC ACM の機器によっては設定できない。使わないので無視する
            }
            try { p.setDTR(true); } catch (IOException | UnsupportedOperationException ignored) {}
            port = p;
            parser.reset();
            ioManager = new SerialInputOutputManager(p, new SerialInputOutputManager.Listener() {
                @Override public void onNewData(byte[] data) { parser.feed(data); }
                @Override public void onRunError(Exception e) {
                    Log.w(TAG, "受信エラー", e);
                    main.post(() -> disconnect("Pi との通信が切れました"));
                }
            });
            ioManager.setReadBufferSize(16 * 1024);
            ioManager.start();
            setState(State.CONNECTED, "Pi に接続しました");
        } catch (Exception e) {
            Log.e(TAG, "接続失敗", e);
            try { connection.close(); } catch (Exception ignored) {}
            port = null;
            setState(State.DISCONNECTED, "Pi に接続できませんでした: " + e.getMessage());
        }
    }

    /**
     * 1 行のコマンドを送る（改行は自動で付ける）。例: "N"、"P"、"A 0 1"。
     * つながっていなければ false。
     */
    public boolean sendCommand(String command) {
        UsbSerialPort p = port;
        if (state != State.CONNECTED || p == null) return false;
        byte[] bytes = (command + "\n").getBytes(StandardCharsets.UTF_8);
        writer.execute(() -> {
            try {
                p.write(bytes, WRITE_TIMEOUT_MS);
            } catch (IOException e) {
                Log.w(TAG, "送信失敗: " + command, e);
                main.post(() -> disconnect("Pi へ送れませんでした"));
            }
        });
        return true;
    }

    private void disconnect(String message) {
        if (ioManager != null) {
            ioManager.setListener(null);
            ioManager.stop();
            ioManager = null;
        }
        if (port != null) {
            try { port.close(); } catch (IOException ignored) {}
            port = null;
        }
        if (state != State.DISCONNECTED) setState(State.DISCONNECTED, message);
    }

    private void setState(State s, String message) {
        state = s;
        Log.i(TAG, s + ": " + message);
        listener.onStateChanged(s, message);
    }
}
