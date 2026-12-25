package com.example.cameraapp.ui;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.example.cameraapp.R;

/** 画面の見た目に共通の処理 */
public final class AppUi {

    private AppUi() {}

    /**
     * 画面の中身がステータスバーやナビゲーションバーの下に隠れないよう余白を付ける
     * （Android 15 以降は、アプリの画面が常に端まで広がるため必要）。setContentView の後に呼ぶ。
     *
     * @param darkScreen 黒い画面なら true（バーの文字を白にする）
     */
    public static void applySystemBars(Activity activity, boolean darkScreen) {
        View content = activity.findViewById(android.R.id.content);
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(activity.getWindow(), content);
        bars.setAppearanceLightStatusBars(!darkScreen);
        ViewCompat.setOnApplyWindowInsetsListener(content, (v, insets) -> {
            Insets i = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return insets;
        });
    }

    /** 戻るボタン（btnBack）を、端末の戻る操作と同じ動きにする */
    public static void setupBackButton(androidx.activity.ComponentActivity activity) {
        View back = activity.findViewById(R.id.btnBack);
        if (back != null) back.setOnClickListener(v -> activity.getOnBackPressedDispatcher().onBackPressed());
    }

    /** 白い面の角丸に合わせて中身を切り取り、行の間に細い線を引く */
    public static void setupGroupedList(RecyclerView list, int dividerStartDp) {
        list.setClipToOutline(true);
        float dp = list.getResources().getDisplayMetrics().density;
        Paint line = new Paint();
        line.setColor(ContextCompat.getColor(list.getContext(), R.color.app_separator));
        int height = Math.max(1, Math.round(0.5f * dp));
        float start = dividerStartDp * dp;
        list.addItemDecoration(new RecyclerView.ItemDecoration() {
            @Override
            public void getItemOffsets(@NonNull Rect out, @NonNull View view, @NonNull RecyclerView parent,
                                       @NonNull RecyclerView.State state) {
                if (parent.getChildAdapterPosition(view) > 0) out.top = height;
            }

            @Override
            public void onDraw(@NonNull Canvas c, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
                for (int i = 0; i < parent.getChildCount(); i++) {
                    View child = parent.getChildAt(i);
                    if (parent.getChildAdapterPosition(child) <= 0) continue;
                    c.drawRect(child.getLeft() + start, child.getTop() - height, child.getRight(), child.getTop(), line);
                }
            }
        });
    }

    /** 判定結果のラベルを画面に出す言葉にする（知らないラベルはそのまま返す） */
    public static String resultName(String label) {
        if (label == null) return "";
        switch (label.toLowerCase(java.util.Locale.ROOT)) {
            case "healthy": return "正常";
            case "diseased": return "病気の疑い";
            case "early_blight": return "夏疫病の疑い";
            case "late_blight": return "疫病の疑い";
            case "low green": return "葉が写っていません";
            case "manual_capture": return "異常あり（手動）";
            case "report": return "報告";
            default: return label;
        }
    }
}
