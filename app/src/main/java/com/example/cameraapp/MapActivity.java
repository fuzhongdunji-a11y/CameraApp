package com.example.cameraapp;

import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.example.cameraapp.cloud.CloudUploader;
import com.example.cameraapp.data.CellResult;
import com.example.cameraapp.data.ResultRepository;
import com.example.cameraapp.ui.AppUi;
import com.example.cameraapp.ui.BackNumberActivity;
import com.example.cameraapp.ui.DetailActivity;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.example.cameraapp.model.AbnormalRepository;

public class MapActivity extends AppCompatActivity {

    private RecyclerView recyclerView;
    private View btnFieldSettings;
    private Button btnOfflineImport;
    private Button btnCloudUpload;
    private boolean isUploading = false;

    private TextView txtCellSetting;

    private int rows = 3;
    private int cols = 5;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_map);
        AppUi.applySystemBars(this, false);

        // この画面がアプリの最初の画面。起動時に保存された解析結果を読み込む（以前は StartActivity で行っていた）
        ResultRepository.INSTANCE.loadAll(getSharedPreferences("cell_results", MODE_PRIVATE));

        recyclerView = findViewById(R.id.recyclerView);
        // 枠の高さが決まったとき・変わったときに、マスの高さを合わせる
        findViewById(R.id.mapArea).addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (b - t != ob - ot) v.post(this::fitCellHeight);
        });
        btnFieldSettings = findViewById(R.id.btnFieldSettings);
        btnOfflineImport = findViewById(R.id.btnOfflineImport);

        txtCellSetting = findViewById(R.id.txtCellSetting);

        // 区画の変更はこの画面のダイアログで行う（以前の圃場設定画面は廃止）
        if (btnFieldSettings != null) {
            btnFieldSettings.setOnClickListener(v -> showFieldSettingDialog());
        }

        // マップの下の「データを追加」からすぐに撮影を始める（区画 1 から）
        Button btnAddData = findViewById(R.id.btnAddData);
        if (btnAddData != null) {
            btnAddData.setOnClickListener(v -> startDataCapture());
        }

        if (btnOfflineImport != null) {
            btnOfflineImport.setOnClickListener(v -> {
                startActivity(new Intent(this, OfflineImportActivity.class));
            });
        }

        btnCloudUpload = findViewById(R.id.btnCloudUpload);
        if (btnCloudUpload != null) {
            btnCloudUpload.setOnClickListener(v -> uploadToCloud());
        }

        // クラウドにアップロードしたこれまでの結果を見る
        Button btnBackNumber = findViewById(R.id.btnBackNumber);
        if (btnBackNumber != null) {
            btnBackNumber.setOnClickListener(v -> startActivity(new Intent(this, BackNumberActivity.class)));
        }

        refreshData();
    }

    /** 撮影画面（MainActivity）を区画 1 から開く */
    private void startDataCapture() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.putExtra("plant_type", "ピーマン");
        intent.putExtra("work_mode", "manual");
        intent.putExtra("cell_index", 1);
        startActivity(intent);
    }

    /** 行数・列数・圃場の横の長さを入力するダイアログ。保存するとマップを描き直す */
    private void showFieldSettingDialog() {
        View view = getLayoutInflater().inflate(R.layout.dialog_field_setting, null);
        EditText etRows = view.findViewById(R.id.etRows);
        EditText etCols = view.findViewById(R.id.etCols);
        EditText etWidth = view.findViewById(R.id.etWidth);

        SharedPreferences prefs = getSharedPreferences("field_setting", MODE_PRIVATE);
        etRows.setText(String.valueOf(prefs.getInt("rows", 3)));
        etCols.setText(String.valueOf(prefs.getInt("cols", 5)));
        etWidth.setText(String.valueOf(prefs.getFloat("width", 10.0f)));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("区画の設定")
                .setView(view)
                .setPositiveButton("保存", null)
                .setNegativeButton("キャンセル", null)
                .create();
        // 入力が正しくないときはダイアログを閉じない
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (saveFieldSettings(etRows, etCols, etWidth)) {
                dialog.dismiss();
                refreshData();
            }
        }));
        dialog.show();
    }

    private boolean saveFieldSettings(EditText etRows, EditText etCols, EditText etWidth) {
        try {
            int r = Integer.parseInt(etRows.getText().toString().trim());
            int c = Integer.parseInt(etCols.getText().toString().trim());
            float width = Float.parseFloat(etWidth.getText().toString().trim());
            if (r <= 0 || c <= 0 || width <= 0f) {
                Toast.makeText(this, "正の値を入力してください", Toast.LENGTH_SHORT).show();
                return false;
            }
            getSharedPreferences("field_setting", MODE_PRIVATE).edit()
                    .putInt("rows", r)
                    .putInt("cols", c)
                    .putFloat("width", width)
                    .apply();
            return true;
        } catch (NumberFormatException e) {
            Toast.makeText(this, "数値を正しく入力してください", Toast.LENGTH_SHORT).show();
            return false;
        }
    }

    // 保存した写真と判定結果テキストを AWS(S3) にアップロードする
    private void uploadToCloud() {
        if (!CloudUploader.ensureInitialized(this)) {
            Toast.makeText(this, "クラウドの初期化に失敗しました", Toast.LENGTH_SHORT).show();
            return;
        }

        List<CellResult> records = ResultRepository.INSTANCE.getAll();
        btnCloudUpload.setEnabled(false);
        Toast.makeText(this, "アップロードを開始します", Toast.LENGTH_SHORT).show();

        isUploading = true;
        CloudUploader.uploadSavedResults(this, records, (success, failure) -> runOnUiThread(() -> {
            isUploading = false;
            btnCloudUpload.setEnabled(true);
            // アップロード済みの状態を保存し、次回のアップロード対象から除外する
            if (success > 0) {
                SharedPreferences prefs = getSharedPreferences("cell_results", MODE_PRIVATE);
                new Thread(() -> ResultRepository.INSTANCE.saveToDisk(prefs)).start();
            }
            String msg;
            if (success == 0 && failure == 0) {
                msg = "新しくアップロードする写真がありません";
            } else if (failure == 0) {
                msg = "クラウドに保存しました（" + success + "件）";
            } else {
                msg = "アップロード完了: 成功 " + success + "件 / 失敗 " + failure + "件";
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        }));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshData();
    }

    private void refreshData() {
        // 設定を読み込む
        SharedPreferences settingPrefs = getSharedPreferences("field_setting", MODE_PRIVATE);
        rows = settingPrefs.getInt("rows", 3);
        cols = settingPrefs.getInt("cols", 5);
        Log.d("MapActivity", "Config: rows=" + rows + ", cols=" + cols);
        if (txtCellSetting != null) {
            txtCellSetting.setText(String.format(Locale.getDefault(), "%d行 × %d列", rows, cols));
        }

        // 判定結果を読み込む
        // アップロード中に読み込み直すとアップロード済みの状態が失われるため、読み込まない
        if (!isUploading) {
            SharedPreferences resultPrefs = getSharedPreferences("cell_results", MODE_PRIVATE);
            ResultRepository.INSTANCE.loadAll(resultPrefs);
        }
        Log.d("MapActivity", "Results loaded. Abnormal Count: " + AbnormalRepository.INSTANCE.getAll().size());

        setupRecyclerView();
    }

    /** 行数が少ないときはマスを高くしてマップの枠に合わせる（多いときは最小の高さにしてスクロールする） */
    private void fitCellHeight() {
        RecyclerView.Adapter<?> adapter = recyclerView.getAdapter();
        int areaHeight = findViewById(R.id.mapArea).getHeight();
        if (!(adapter instanceof FieldAdapter) || areaHeight == 0) return;
        float dp = getResources().getDisplayMetrics().density;
        // 文字を大きくしている端末では、最小の高さも合わせて大きくする
        float fontScale = Math.max(1f, getResources().getConfiguration().fontScale);
        int space = areaHeight - recyclerView.getPaddingTop() - recyclerView.getPaddingBottom();
        int height = space / Math.max(1, rows) - Math.round(2 * FieldAdapter.CELL_MARGIN_DP * dp) - 1;
        int min = Math.round(72 * dp * fontScale);
        int max = Math.max(min, Math.round(132 * dp));
        ((FieldAdapter) adapter).setCellHeight(Math.max(min, Math.min(height, max)));
    }

    private void setupRecyclerView() {
        // 列数が0以下の場合はデフォルト5にする
        int spanCount = cols > 0 ? cols : 5;
        recyclerView.setLayoutManager(new GridLayoutManager(this, spanCount));

        int total = rows * cols;
        List<FieldCell> cells = new ArrayList<>();
        // 1始まりのインデックスでセルを生成 (1..total)
        for (int i = 1; i <= total; i++) {
            FieldStatus status = ResultRepository.INSTANCE.getStatus(i);
            cells.add(new FieldCell(i, "ピーマン", status));
        }

        Log.d("MapActivity", "Setting adapter with " + cells.size() + " cells (1-based)");
        FieldAdapter adapter = new FieldAdapter(cells, cell -> {
            Intent intent = new Intent(this, DetailActivity.class);
            intent.putExtra("cell_id", cell.getIndex());
            startActivity(intent);
        });
        recyclerView.setAdapter(adapter);
        fitCellHeight();
    }
}
