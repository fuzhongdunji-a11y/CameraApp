package com.example.cameraapp;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.usb.UsbManager;
import android.location.Location;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.example.cameraapp.cloud.CloudUploader;
import com.example.cameraapp.R;
import com.example.cameraapp.data.CellResult;
import com.example.cameraapp.data.ResultRepository;
import com.example.cameraapp.inference.BestFrameSelector;
import com.example.cameraapp.inference.InferencePipeline;
import com.example.cameraapp.inference.LeafBackgroundRemover;
import com.example.cameraapp.PlantClassifier;
import com.example.cameraapp.ui.AppUi;
import com.google.android.gms.location.FusedLocationProviderClient;
import com.google.android.gms.location.LocationServices;
import com.google.common.util.concurrent.ListenableFuture;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.example.cameraapp.model.AbnormalRecord;
import com.example.cameraapp.usb.PiCaptureFetcher;
import com.example.cameraapp.usb.UsbCameraReceiver;
import com.example.cameraapp.voice.NextVoiceListener;
import com.example.cameraapp.model.AbnormalRepository;
import com.example.cameraapp.yolo.YoloDetector;

public class MainActivity extends AppCompatActivity {

    private static final int CAMERA_PERMISSION_CODE = 100;
    private static final int AUDIO_PERMISSION_CODE = 101;

    // 音声「次へ」で次の区画へ（装着カメラにつないでいれば区画も送る）
    private NextVoiceListener voiceListener;
    private PreviewView previewView;
    // 判定結果（大きい文字）と、保存の状態・スコアなどの詳細
    private TextView resultTitle;
    private TextView resultTextView;
    // 検出箇所（背景を除いた葉の写真）と今の区画の表示
    private ImageView croppedImageView;
    private TextView txtCurrentCell;
    private ExecutorService cameraExecutor;
    private FusedLocationProviderClient fusedLocationClient;

    private YoloDetector yoloDetector;
    private PlantClassifier plantClassifier;
    private InferencePipeline pipeline;

    private Bitmap latestBitmap;
    private String selectedPlant = "ピーマン";
    private int currentCellIndex = 1;
    private int gridCols = 5;
    private int gridRows = 3;
    // 装着カメラのプログラムが再起動した直後に送ってくる区画 (0,0) で、アプリの区画が戻らないようにする（UI スレッドのみ）
    private long ignoreCameraAreaUntil = 0;

    // 装着カメラの SD の控えをスマホに取り込む（PC の pi_fetch と同じ）
    private PiCaptureFetcher piFetcher;
    private volatile long piFetchLastActivity = 0;
    private static final long PI_FETCH_TIMEOUT_MS = 30000;
    private final android.os.Handler fetchHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private int totalCells = 15;

    private volatile boolean isProcessingFrame = false;

    // 最初のフレームを保存済みの区画番号（区画が変わると再び最初のフレームを保存する）
    private volatile int firstFrameSavedCell = -1;
    // 区画の最初に保存した写真の記録（異常記録・病気判別時に破棄する。UIスレッドでのみ操作）
    private CellResult firstFrameRecord;

    // 「異常あり」ボタンで開始し、もう一度押すまで2秒ごとに1枚保存する
    private volatile boolean abnormalRecording = false;
    private int abnormalSavedCount = 0;

    // 病気のフレーム・異常記録のフレームは、2秒ごとにその間で最もブレの少ない1枚を保存する
    // （候補の追加・保存は cameraExecutor 上でのみ行う）
    private static final long BEST_FRAME_WINDOW_MS = 2000;
    private final BestFrameSelector diseaseSelector = new BestFrameSelector(BEST_FRAME_WINDOW_MS);
    private final BestFrameSelector abnormalSelector = new BestFrameSelector(BEST_FRAME_WINDOW_MS);

    // USB でつないだ装着カメラ（Raspberry Pi）からの画像入力。ON の間はスマホのカメラの代わりに USB の画像を判別する
    private UsbCameraReceiver usbReceiver;
    private volatile boolean usbInputEnabled = false;
    private ImageView usbPreviewView;
    private TextView usbStatusText;
    // 受信状態（枚/秒など）とカメラ側の撮影状態（緑不足で停止中など）。UI スレッドでのみ操作
    private String usbLinkText = "";
    private String usbDeviceText = "";
    // 表示待ちの USB 画像（UI スレッドの処理が追いつかないときは最新の 1 枚だけ表示する）
    private final java.util.concurrent.atomic.AtomicReference<Bitmap> pendingUsbPreview = new java.util.concurrent.atomic.AtomicReference<>();

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        AppUi.applySystemBars(this, true);

        // --- ★ここから追加：Amplifyの初期化 ---
        if (CloudUploader.ensureInitialized(this)) {
            uploadTestFile();
        }

        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this);
        previewView = findViewById(R.id.previewView);
        resultTitle = findViewById(R.id.resultTitle);
        resultTextView = findViewById(R.id.resultTextView);
        croppedImageView = findViewById(R.id.croppedImageView);
        txtCurrentCell = findViewById(R.id.txtCurrentCell);
        cameraExecutor = Executors.newSingleThreadExecutor();

        selectedPlant = getIntent().getStringExtra("plant_type");
        if (selectedPlant == null) selectedPlant = "ピーマン";
        currentCellIndex = getIntent().getIntExtra("cell_index", 1);

        try {
            yoloDetector = new YoloDetector(this);
            plantClassifier = new PlantClassifier(this, selectedPlant);
            // デフォルトで閾値 0.25f の Config が使用されるように InferencePipeline を修正済み
            pipeline = new InferencePipeline(yoloDetector, bmp -> plantClassifier.classifyImage(bmp));
            pipeline.setContext(this);
        } catch (Exception e) {
            Log.e("MainActivity", "Init error", e);
        }

        loadFieldSettings();
        updateCurrentCellText();
        setupButtons();
        setupUsbInput();
        setupVoice();
        checkPermissionsAndStart();
    }

    private void setupUsbInput() {
        usbPreviewView = findViewById(R.id.usbPreviewView);
        usbStatusText = findViewById(R.id.usbStatusText);
        usbReceiver = new UsbCameraReceiver(this, new UsbCameraReceiver.Callback() {
            @Override
            public void onFrame(Bitmap bitmap, int row, int col) {
                onUsbFrame(bitmap);
            }

            @Override
            public void onStatus(String message, boolean connected) {
                runOnUiThread(() -> {
                    usbLinkText = message;
                    if (!connected) usbDeviceText = "";
                    updateUsbStatusText();
                });
            }

            @Override
            public void onConnected() {
                // つないだときは、カメラの区画数（設定画面の行×列）と今の区画をアプリに合わせる
                runOnUiThread(() -> sendGridAndAreaToUsbCamera());
            }

            @Override
            public void onRunList(String text) {
                piFetchLastActivity = SystemClock.elapsedRealtime();
                if (piFetcher != null) piFetcher.onRunList(text);
            }

            @Override
            public void onFile(String path, byte[] data) {
                piFetchLastActivity = SystemClock.elapsedRealtime();
                if (piFetcher != null) piFetcher.onFile(path, data);
            }

            @Override
            public void onFetchDone(String text) {
                piFetchLastActivity = SystemClock.elapsedRealtime();
                if (piFetcher != null) piFetcher.onFetchDone(text);
            }

            @Override
            public void onDeviceLog(String text) {
                Log.i("UsbCamera", "カメラ: " + text);
                // カメラのプログラムが起動し直した（カメラが固まったときの自動再起動など）。
                // USB はつながったままなので onConnected は呼ばれない。起動直後の区画 (0,0) は無視し、
                // 準備ができたら区画数と今の区画を送り直す
                String t = text.trim();
                if (t.equals("boot") || t.equals("ready")) {
                    runOnUiThread(() -> {
                        ignoreCameraAreaUntil = SystemClock.elapsedRealtime() + 3000;
                        if (t.equals("ready")) sendGridAndAreaToUsbCamera();
                    });
                }
            }

            @Override
            public void onArea(int row, int col) {
                runOnUiThread(() -> onUsbAreaChanged(row, col));
            }

            @Override
            public void onDeviceStatus(boolean capturing, float greenRatio) {
                runOnUiThread(() -> {
                    usbDeviceText = String.format(Locale.getDefault(), "カメラ: %s（緑 %.3f）",
                            capturing ? "撮影中" : "停止中・緑不足", greenRatio);
                    updateUsbStatusText();
                });
            }
        });
        setupPiFetch();
        // 「USB入力」ボタンは廃止（2026-12-24）。装着カメラをつなぐと自動で USB 入力になり、外すとスマホのカメラに戻る。
        // 画面を開いたときにつながっていれば、すぐに USB 入力にする
        if (usbReceiver.hasCandidateDevice()) setUsbInputEnabled(true);
        IntentFilter filter = new IntentFilter();
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        ContextCompat.registerReceiver(this, usbAttachReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        usbAttachReceiverRegistered = true;
    }

    private boolean usbAttachReceiverRegistered = false;

    /** 装着カメラの抜き差しで、USB 入力とスマホのカメラを自動で切り替える */
    private final BroadcastReceiver usbAttachReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                if (!usbInputEnabled && usbReceiver.hasCandidateDevice()) {
                    setUsbInputEnabled(true);
                    Toast.makeText(MainActivity.this, "装着カメラにつなぎました", Toast.LENGTH_SHORT).show();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                if (usbInputEnabled && !usbReceiver.hasCandidateDevice()) {
                    setUsbInputEnabled(false);
                    Toast.makeText(MainActivity.this, "装着カメラが外れたので、スマホのカメラに戻しました", Toast.LENGTH_SHORT).show();
                }
            }
        }
    };

    // ===== 装着カメラの SD の控えを取り込む =====

    private void setupPiFetch() {
        // 保存先: Android/data/com.example.cameraapp/files/pi_captures/runNNNN/（PC と USB でつなぐと見られる）
        java.io.File base = getExternalFilesDir("pi_captures");
        if (base == null) base = new java.io.File(getFilesDir(), "pi_captures");
        piFetcher = new PiCaptureFetcher(base, line -> usbReceiver.sendCommand(line), new PiCaptureFetcher.Listener() {
            @Override
            public void onProgress(String message) {
                piFetchLastActivity = SystemClock.elapsedRealtime();
                runOnUiThread(() -> {
                    usbLinkText = "Pi写真取込: " + message;
                    updateUsbStatusText();
                });
            }

            @Override
            public void onFinished(boolean ok, String message) {
                runOnUiThread(() -> {
                    fetchHandler.removeCallbacksAndMessages(null);
                    usbLinkText = "Pi写真取込: " + message;
                    updateUsbStatusText();
                    Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
                    Button b = findViewById(R.id.btnPiFetch);
                    if (b != null) b.setText("Pi写真取込");
                });
            }
        });
        Button btn = findViewById(R.id.btnPiFetch);
        if (btn != null) btn.setOnClickListener(v -> onPiFetchClicked());
    }

    private void onPiFetchClicked() {
        if (piFetcher.isActive()) {
            piFetcher.cancel("取り込みを中止しました");
            return;
        }
        if (!usbInputEnabled) {
            Toast.makeText(this, "先に装着カメラを USB でつないでください", Toast.LENGTH_SHORT).show();
            return;
        }
        ((Button) findViewById(R.id.btnPiFetch)).setText("取込中止");
        piFetchLastActivity = SystemClock.elapsedRealtime();
        piFetcher.start();
        schedulePiFetchWatchdog();
    }

    /** Pi から返事が来なくなったら中止する（古い tether_camera.py は "L" / "F" に答えない） */
    private void schedulePiFetchWatchdog() {
        fetchHandler.postDelayed(() -> {
            if (!piFetcher.isActive()) return;
            if (SystemClock.elapsedRealtime() - piFetchLastActivity > PI_FETCH_TIMEOUT_MS) {
                piFetcher.cancel("Pi から返事がありません（Pi のプログラムが古い可能性があります。pi_deploy で更新してください）");
            } else {
                schedulePiFetchWatchdog();
            }
        }, 5000);
    }

    private void setUsbInputEnabled(boolean enabled) {
        usbInputEnabled = enabled;
        Button btnPiFetch = findViewById(R.id.btnPiFetch);
        if (btnPiFetch != null) btnPiFetch.setVisibility(enabled ? View.VISIBLE : View.GONE);
        usbStatusText.setVisibility(enabled ? View.VISIBLE : View.GONE);
        usbPreviewView.setVisibility(enabled ? View.VISIBLE : View.GONE);
        previewView.setVisibility(enabled ? View.INVISIBLE : View.VISIBLE);
        if (enabled) {
            usbLinkText = "USB入力: 接続中…";
            usbDeviceText = "";
            updateUsbStatusText();
            usbReceiver.start();
        } else {
            if (piFetcher != null) piFetcher.cancel("USB 入力をやめたので取り込みを中止しました");
            usbReceiver.stop();
            usbPreviewView.setImageDrawable(null);
        }
    }

    private void updateUsbStatusText() {
        if (!usbInputEnabled) return;
        usbStatusText.setText(usbDeviceText.isEmpty() ? usbLinkText : usbLinkText + "\n" + usbDeviceText);
    }

    /** 区画番号（1 始まり）を、カメラ側の行・列（0 始まり）に直す。行は cellIndex の並び方（gridCols 列ずつ）に合わせる */
    private int[] cellToRowCol(int cellIndex) {
        int zero = cellIndex - 1;
        return new int[]{zero / gridCols, zero % gridCols};
    }

    /** 装着カメラのボタンで区画が切り替わったとき（UI スレッド） */
    private void onUsbAreaChanged(int row, int col) {
        if (!usbInputEnabled) return;
        int cell = row * gridCols + col + 1;
        if (cell == currentCellIndex) return;
        // カメラの再起動直後の区画は、アプリが送り直す区画で上書きされるので無視する
        if (SystemClock.elapsedRealtime() < ignoreCameraAreaUntil) return;
        if (col >= gridCols || cell > totalCells) {
            Toast.makeText(this, "カメラの区画(行" + (row + 1) + ", 列" + (col + 1) + ")はフィールドの範囲外です", Toast.LENGTH_SHORT).show();
            return;
        }
        // アプリの「次の区画へ」と同じく、異常記録を止めて保存待ちのフレームを保存してから切り替える
        stopAbnormalRecording();
        currentCellIndex = cell;
        updateCurrentCellText();
        Toast.makeText(this, "区画: " + currentCellIndex + "（カメラのボタン）", Toast.LENGTH_SHORT).show();
    }

    /** アプリで区画を変えたことを装着カメラに知らせる */
    private void sendGridAndAreaToUsbCamera() {
        if (!usbInputEnabled || usbReceiver == null) return;
        usbReceiver.sendCommand(String.format(Locale.US, "S %d %d", gridRows, gridCols));
        sendAreaToUsbCamera();
    }

    private void sendAreaToUsbCamera() {
        if (!usbInputEnabled || usbReceiver == null) return;
        int[] rc = cellToRowCol(currentCellIndex);
        usbReceiver.sendCommand("A " + rc[0] + " " + rc[1]);
    }

    /** USB から画像を 1 枚受け取ったとき（USB の受信スレッド） */
    private void onUsbFrame(Bitmap bmp) {
        if (!usbInputEnabled) return;
        latestBitmap = bmp;
        if (pendingUsbPreview.getAndSet(bmp) == null) {
            runOnUiThread(() -> {
                Bitmap latest = pendingUsbPreview.getAndSet(null);
                if (latest != null && usbInputEnabled) usbPreviewView.setImageBitmap(latest);
            });
        }
        // カメラの映像と同じく、前のフレームの判別中でなければ判別に回す
        if (!isProcessingFrame) processIncomingBitmap(bmp, false);
    }

    private void uploadTestFile() {
        try {
            String dateTimeStr = new SimpleDateFormat("yyyy_MM_dd_HHmmss", Locale.getDefault()).format(new Date());
            String fileName = dateTimeStr + "_test.txt";
            File testFile = new File(getApplicationContext().getFilesDir(), fileName);

            String content = "======== Amplify Storage テスト ========\n" +
                    "初期化日時: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date()) + "\n" +
                    "西暦_日付ID: " + dateTimeStr + "\n" +
                    "ステータス: 初期化＆接続テスト成功\n" +
                    "========================================\n";

            FileOutputStream fos = new FileOutputStream(testFile);
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            fos.close();

            String s3Key = "public/captures/" + fileName;
            CloudUploader.uploadFile(testFile, s3Key);
        } catch (Exception e) {
            Log.e("AmplifyGen2", "テストファイル作成・アップロード失敗", e);
        }
    }

    /** 撮影画面の右上に今の区画を出す */
    private void updateCurrentCellText() {
        if (txtCurrentCell != null) {
            txtCurrentCell.setText(String.format(Locale.getDefault(), "区画 %d / %d", currentCellIndex, totalCells));
        }
    }

    /** 検出箇所に、背景を除いた葉の写真を出す（葉がほとんど写っていなければ空にする）。UI スレッドで呼ぶ */
    private void showLeafCutout(@Nullable Bitmap cutout) {
        if (croppedImageView == null) return;
        if (cutout != null) croppedImageView.setImageBitmap(cutout);
        else croppedImageView.setImageDrawable(null);
    }

    // 「画像選択」「検出実行」「判定履歴」「USB入力」ボタンは撮影画面から削除した（2026-12-24）
    private void setupButtons() {
        findViewById(R.id.btnReport).setOnClickListener(v -> {
            saveManualRecord("Report");
            finishWork();
        });

        findViewById(R.id.btnAbnormal).setOnClickListener(v -> {
            if (abnormalRecording) stopAbnormalRecording();
            else startAbnormalRecording();
        });

        findViewById(R.id.btnNextCell).setOnClickListener(v -> goToNextCell());
    }

    /** 記録中はボタンを赤く塗り、押すと止まることを示す */
    private void setAbnormalButton(boolean recording) {
        Button b = findViewById(R.id.btnAbnormal);
        b.setSelected(recording);
        b.setText(recording ? "記録を停止" : "異常あり");
    }

    private void startAbnormalRecording() {
        abnormalRecording = true;
        abnormalSavedCount = 0;
        // 最初の写真は破棄し、以降は最初のフレームとして保存しない
        discardFirstFrame(currentCellIndex);
        firstFrameSavedCell = currentCellIndex;
        setAbnormalButton(true);
        Toast.makeText(this, "異常記録を開始しました", Toast.LENGTH_SHORT).show();
    }

    private void stopAbnormalRecording() {
        stopAbnormalRecording(null);
    }

    /** 異常記録を停止し、保存待ちのフレームを保存してから onDone を UI スレッドで実行する */
    private void stopAbnormalRecording(@Nullable Runnable onDone) {
        boolean wasRecording = abnormalRecording;
        abnormalRecording = false;
        if (wasRecording) setAbnormalButton(false);
        flushPendingFrames(() -> {
            if (wasRecording) {
                Toast.makeText(this, "異常記録を停止しました（" + abnormalSavedCount + "枚保存）", Toast.LENGTH_SHORT).show();
            }
            if (onDone != null) onDone.run();
        });
    }

    /** 2秒経過前の保存待ちフレーム（病気・異常記録）を保存し、完了後に onDone を UI スレッドで実行する */
    private void flushPendingFrames(@Nullable Runnable onDone) {
        cameraExecutor.execute(() -> {
            BestFrameSelector.Candidate abnormal = abnormalSelector.flush();
            String abnormalPath = saveAbnormalCandidate(abnormal);
            BestFrameSelector.Candidate disease = diseaseSelector.flush();
            String diseasePath = saveDiseaseCandidate(disease);
            runOnUiThread(() -> {
                if (abnormalPath != null) onAbnormalFrameSaved(abnormal.cellIndex, abnormalPath, null);
                if (diseasePath != null) onDiseaseFrameSaved(disease, diseasePath);
                if (onDone != null) onDone.run();
            });
        });
    }

    /** 異常記録の候補フレームを保存する（候補がなければ null） */
    private String saveAbnormalCandidate(@Nullable BestFrameSelector.Candidate c) {
        if (c == null || pipeline == null) return null;
        String dateStr = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
        String nestedPath = "Cell_" + c.cellIndex + "/Manual/Manual_Capture/" + dateStr;
        return pipeline.saveToNestedFolder(c.bitmap, nestedPath, "manual_" + System.nanoTime() + ".jpg");
    }

    /** 病気と判別した候補フレームを保存する（候補がなければ null） */
    private String saveDiseaseCandidate(@Nullable BestFrameSelector.Candidate c) {
        if (c == null || pipeline == null) return null;
        return pipeline.saveClassified(c.bitmap, c.cellIndex, c.label, c.confidence);
    }

    /** 病気のフレームを保存した記録を登録する（UIスレッド） */
    private void onDiseaseFrameSaved(BestFrameSelector.Candidate c, String path) {
        // S3 へのアップロードはマップ画面の「クラウドに保存」ボタンで行う
        saveResultToMap(c.cellIndex, c.label, path, c.confidence);
        // 病気と判別したフレームを保存した場合、正常だった最初の写真は破棄
        CellResult first = firstFrameRecord;
        if (first != null && first.getIndex() == c.cellIndex && "healthy".equalsIgnoreCase(first.getResult())) {
            discardFirstFrame(c.cellIndex);
        }
    }

    /** 区画の最初に保存した写真を破棄する（ファイルと記録を削除） */
    private void discardFirstFrame(int cellIndex) {
        CellResult first = firstFrameRecord;
        if (first == null || first.getIndex() != cellIndex) return;
        firstFrameRecord = null;
        if (first.getImagePath() != null) new File(first.getImagePath()).delete();
        ResultRepository.INSTANCE.remove(first);
    }

    private void processIncomingBitmap(Bitmap bitmap, boolean manual) {
        if (isProcessingFrame) return;
        isProcessingFrame = true;

        cameraExecutor.execute(() -> {
            try {
                if (pipeline != null) {
                    int cellIndex = currentCellIndex;

                    long now = SystemClock.elapsedRealtime();

                    // 異常記録中は判別結果に関係なく、2秒ごとに最もブレの少ないフレームを保存する
                    if (abnormalRecording && !manual) {
                        InferencePipeline.Result result = pipeline.process(bitmap, cellIndex, false);
                        abnormalSelector.offer(bitmap, cellIndex, result.getLabel(), result.getConfidence(), now);
                        String path = saveAbnormalCandidate(abnormalSelector.pollIfExpired(now));
                        Bitmap cutout = LeafBackgroundRemover.removeBackground(bitmap);
                        runOnUiThread(() -> {
                            showLeafCutout(cutout);
                            onAbnormalFrameSaved(cellIndex, path, result);
                        });
                        return;
                    }

                    // この区画でまだ最初に判別したフレームを保存していなければ、結果に関係なく保存
                    boolean isFirstFrame = firstFrameSavedCell != cellIndex;
                    // 2フレーム目以降の自動保存では、正常(healthy)のフレームは保存せず、
                    // 病気のフレームは2秒ごとにその間で最もブレの少ない1枚を保存する
                    boolean autoDisease = !manual && !isFirstFrame;

                    // 緑不足のフレームは判別・保存されない
                    InferencePipeline.Result result = pipeline.process(bitmap, cellIndex, !autoDisease);
                    if (isFirstFrame && result != null && result.getSavedImagePath() != null) {
                        firstFrameSavedCell = cellIndex;
                    }

                    BestFrameSelector.Candidate diseaseFrame = null;
                    String diseasePath = null;
                    if (autoDisease && result != null) {
                        boolean diseased = result.getGreenRatio() >= pipeline.getConfig().getGreenThreshold()
                                && !"healthy".equalsIgnoreCase(result.getLabel());
                        if (diseased) {
                            diseaseSelector.offer(bitmap, cellIndex, result.getLabel(), result.getConfidence(), now);
                        }
                        diseaseFrame = diseaseSelector.pollIfExpired(now);
                        diseasePath = saveDiseaseCandidate(diseaseFrame);
                    }
                    boolean diseasePending = autoDisease && diseaseSelector.hasCandidate();
                    BestFrameSelector.Candidate savedDiseaseFrame = diseaseFrame;
                    String savedDiseasePath = diseasePath;
                    // 検出箇所に出す、背景を除いた写真（表示用。判定・保存には使わない）
                    Bitmap cutout = LeafBackgroundRemover.removeBackground(bitmap);

                    runOnUiThread(() -> {
                        showLeafCutout(cutout);
                        if (result != null) {
                            float threshold = 0.25f;
                            String savedPath = result.getSavedImagePath();
                            if (savedPath != null) {
                                // S3 へのアップロードはマップ画面の「クラウドに保存」ボタンで行う
                                CellResult saved = saveResultToMap(cellIndex, result.getLabel(), savedPath, result.getConfidence());


                                if (manual) {
                                    Toast.makeText(this, "手動保存しました", Toast.LENGTH_SHORT).show();
                                } else if (isFirstFrame) {
                                    firstFrameRecord = saved;
                                }
                            }
                            if (savedDiseasePath != null) onDiseaseFrameSaved(savedDiseaseFrame, savedDiseasePath);



                            String status;
                            if (savedPath != null) {
                                status = isFirstFrame && !manual ? "最初の1枚を保存しました" : "保存しました";
                            } else if (savedDiseasePath != null) {
                                status = "保存しました";
                            } else if (diseasePending) {
                                status = "保存する1枚を選んでいます";
                            } else if (result.getGreenRatio() < threshold) {
                                status = "葉にカメラを近づけてください";
                            } else {
                                status = "判定中";
                            }

                            resultTitle.setText(AppUi.resultName(result.getLabel()));
                            // 判定(Confidence)は小数第3位まで表示する
                            String info = String.format(Locale.getDefault(),
                                    "%s\nスコア %.3f%%\n緑比率 %.3f（しきい値 %.2f）",
                                    status, result.getConfidence(), result.getGreenRatio(), threshold);
                            resultTextView.setText(info);
                        }
                    });
                }
            } catch (Exception e) {
                Log.e("Process", "Error", e);
            } finally {
                isProcessingFrame = false;
            }
        });
    }

    private void onAbnormalFrameSaved(int cellIndex, String path, InferencePipeline.Result result) {
        if (path != null) {
            if (abnormalSavedCount == 0) {
                // 判定履歴には異常記録1回につき1件（最初のフレーム）のみ登録する
                AbnormalRecord record = new AbnormalRecord(cellIndex, selectedPlant, path, 1.0f, System.currentTimeMillis(), "Manual_Capture");
                AbnormalRepository.INSTANCE.add(record);
            }
            abnormalSavedCount++;
            saveResultToMap(cellIndex, "Manual_Capture", path, 100.0f);
        }
        if (result != null) {
            resultTitle.setText(AppUi.resultName(result.getLabel()));
            resultTextView.setText(String.format(Locale.getDefault(),
                    "異常を記録中（%d枚保存）\nスコア %.3f%%\n緑比率 %.3f",
                    abnormalSavedCount, result.getConfidence(), result.getGreenRatio()));
        }
    }

    private CellResult saveResultToMap(String label, String path, float confidence) {
        return saveResultToMap(currentCellIndex, label, path, confidence);
    }

    private CellResult saveResultToMap(int cellIndex, String label, String path, float confidence) {
        int zeroIndex = cellIndex - 1;
        CellResult res = new CellResult(cellIndex, zeroIndex / gridCols, zeroIndex % gridCols,
                label, System.currentTimeMillis(), path, 0.0, 0.0, 0f);
        res.setConfidence(confidence);
        ResultRepository.INSTANCE.add(res);
        return res;
    }

    private void saveManualRecord(String trigger) {
        Bitmap bmp = latestBitmap;
        if (bmp == null || pipeline == null) return;

        String dateStr = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(new Date());
        String nestedPath = "Cell_" + currentCellIndex + "/Manual/" + trigger + "/" + dateStr;
        String path = pipeline.saveToNestedFolder(bmp, nestedPath, "manual_" + System.currentTimeMillis() + ".jpg");

        if (path != null) {
            AbnormalRecord record = new AbnormalRecord(currentCellIndex, selectedPlant, path, 1.0f, System.currentTimeMillis(), trigger);
            AbnormalRepository.INSTANCE.add(record);
            // S3 へのアップロードはマップ画面の「クラウドに保存」ボタンで行う
            saveResultToMap(trigger, path, 100.0f);
        }
    }

    private void finishWork() {
        // 保存待ちのフレームを保存し終えてから記録をディスクに保存して戻る
        stopAbnormalRecording(() -> {
            saveData();
            Toast.makeText(this, "保存して戻ります", Toast.LENGTH_SHORT).show();
            startActivity(new Intent(this, com.example.cameraapp.MapActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
            finish();
        });
    }

    private void saveData() {
        new Thread(() -> ResultRepository.INSTANCE.saveToDisk(getSharedPreferences("cell_results", MODE_PRIVATE))).start();
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveData(); // 画面を離れる時に常に保存
        // 画面を離れたらマイクを止める（裏で聞き続けない）
        if (voiceListener != null && voiceListener.isActive()) stopVoice();
    }

    // ===== 音声「次へ」 =====

    private void setupVoice() {
        voiceListener = new NextVoiceListener(this, new NextVoiceListener.Callback() {
            @Override
            public void onNext(String heard) {
                Log.i("Voice", "次へ: " + heard);
                // ボタンと同じ。装着カメラにつないでいれば "A 行 列" も送られる
                goToNextCell();
            }

            @Override
            public void onStatus(String message) {
                Toast.makeText(MainActivity.this, "音声: " + message, Toast.LENGTH_SHORT).show();
            }
        });
        findViewById(R.id.btnVoice).setOnClickListener(v -> {
            if (voiceListener.isActive()) stopVoice();
            else startVoiceWithPermission();
        });
    }

    private void startVoiceWithPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startVoice();
        } else {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.RECORD_AUDIO}, AUDIO_PERMISSION_CODE);
        }
    }

    private void startVoice() {
        voiceListener.start();
        if (voiceListener.isActive()) {
            ((Button) findViewById(R.id.btnVoice)).setText("音声停止");
            // 画面が消えると聞き取りが止まるので、待ち受け中は画面をつけたままにする
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void stopVoice() {
        voiceListener.stop();
        ((Button) findViewById(R.id.btnVoice)).setText("音声開始");
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (requestCode == AUDIO_PERMISSION_CODE) {
            if (granted) startVoice();
            else Toast.makeText(this, "マイクの許可がないため音声入力を使えません", Toast.LENGTH_SHORT).show();
        } else if (requestCode == CAMERA_PERMISSION_CODE && granted) {
            startCamera();
        }
    }

    private void loadFieldSettings() {
        SharedPreferences prefs = getSharedPreferences("field_setting", MODE_PRIVATE);
        gridCols = Math.max(1, prefs.getInt("cols", 5));
        gridRows = Math.max(1, prefs.getInt("rows", 3));
        totalCells = gridRows * gridCols;
    }

    private void checkPermissionsAndStart() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION_CODE);
        }
    }

    private void startCamera() {
        ListenableFuture<ProcessCameraProvider> provider = ProcessCameraProvider.getInstance(this);
        provider.addListener(() -> {
            try {
                ProcessCameraProvider cameraProvider = provider.get();
                Preview preview = new Preview.Builder().build();
                preview.setSurfaceProvider(previewView.getSurfaceProvider());
                ImageAnalysis analysis = new ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build();
                analysis.setAnalyzer(cameraExecutor, this::analyzeFrame);
                cameraProvider.unbindAll();
                cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis);
            } catch (Exception e) { Log.e("Camera", "Error", e); }
        }, ContextCompat.getMainExecutor(this));
    }

    private void analyzeFrame(ImageProxy image) {
        try {
            // USB 入力中はスマホのカメラの映像を使わない
            if (usbInputEnabled) return;
            Bitmap bmp = imageProxyToBitmap(image);
            if (bmp != null) {
                latestBitmap = bmp;
                if (!isProcessingFrame) {
                    processIncomingBitmap(bmp, false);
                }
            }
        } finally { image.close(); }
    }

    private Bitmap imageProxyToBitmap(ImageProxy image) {
        if (image.getFormat() != ImageFormat.YUV_420_888) return null;
        int width = image.getWidth();
        int height = image.getHeight();
        ImageProxy.PlaneProxy[] planes = image.getPlanes();
        byte[] nv21 = new byte[width * height * 3 / 2];

        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();

        int yStride = planes[0].getRowStride();
        int uvStride = planes[1].getRowStride();
        int uvPixStride = planes[1].getPixelStride();

        for (int r = 0; r < height; r++) {
            yBuf.position(r * yStride);
            yBuf.get(nv21, r * width, width);
        }
        int pos = width * height;
        for (int r = 0; r < height / 2; r++) {
            for (int c = 0; c < width / 2; c++) {
                nv21[pos++] = vBuf.get(r * uvStride + c * uvPixStride);
                nv21[pos++] = uBuf.get(r * uvStride + c * uvPixStride);
            }
        }
        YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        yuv.compressToJpeg(new Rect(0, 0, width, height), 100, out);
        return BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size());
    }

    private void goToNextCell() {
        // 区画が変わる場合は異常記録を停止し、保存待ちのフレームを保存する
        stopAbnormalRecording();
        if (currentCellIndex < totalCells) {
            currentCellIndex++;
            updateCurrentCellText();
            sendAreaToUsbCamera();
            Toast.makeText(this, "区画: " + currentCellIndex, Toast.LENGTH_SHORT).show();
        } else {
            finishWork();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (usbAttachReceiverRegistered) {
            try {
                unregisterReceiver(usbAttachReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            usbAttachReceiverRegistered = false;
        }
        if (usbReceiver != null) usbReceiver.stop();
        if (voiceListener != null) voiceListener.stop();
        cameraExecutor.shutdown();
        if (plantClassifier != null) plantClassifier.close();
    }
}
