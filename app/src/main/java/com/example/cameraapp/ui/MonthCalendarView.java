package com.example.cameraapp.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.example.cameraapp.R;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 1か月分のカレンダー。記録のある日は件数を表示し、マップと同じ色（緑: 正常のみ、赤: 病気・異常あり）で塗る。
 * 日付を押すとリスナーに yyyy_MM_dd 形式の日付を渡す。
 */
public class MonthCalendarView extends LinearLayout {

    public interface OnDateClickListener {
        void onDateClick(String day);
    }

    /** 1日分の記録の件数と、病気・異常ありを含むか */
    public static class DayMark {
        public int count;
        public boolean problem;
    }

    // 記録のある日はマップの区画と同じ色
    private final int colorOk, colorOkText, colorNg, colorNgText, colorText, colorMuted, colorTint;
    private static final String[] WEEKDAYS = {"日", "月", "火", "水", "木", "金", "土"};

    private final SimpleDateFormat dayKey = new SimpleDateFormat("yyyy_MM_dd", Locale.getDefault());
    private final TextView monthTitle;
    private final TextView[] dayCells = new TextView[42];
    private final Calendar month = Calendar.getInstance();
    private Map<String, DayMark> marks = new HashMap<>();
    private OnDateClickListener listener;
    private final float dp;

    public MonthCalendarView(Context context) {
        this(context, null);
    }

    public MonthCalendarView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        setOrientation(VERTICAL);
        dp = getResources().getDisplayMetrics().density;
        month.set(Calendar.DAY_OF_MONTH, 1);
        colorOk = ContextCompat.getColor(context, R.color.status_ok_bg);
        colorOkText = ContextCompat.getColor(context, R.color.status_ok_text);
        colorNg = ContextCompat.getColor(context, R.color.status_ng_bg);
        colorNgText = ContextCompat.getColor(context, R.color.status_ng_text);
        colorText = ContextCompat.getColor(context, R.color.app_text);
        colorMuted = ContextCompat.getColor(context, R.color.app_text_sub);
        colorTint = ContextCompat.getColor(context, R.color.app_tint);

        // 見出し（前の月・年月・次の月）
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageButton prev = navButton(R.drawable.ic_back, "前の月");
        prev.setOnClickListener(v -> moveMonth(-1));
        ImageButton next = navButton(R.drawable.ic_forward, "次の月");
        next.setOnClickListener(v -> moveMonth(1));
        monthTitle = new TextView(context);
        monthTitle.setGravity(Gravity.CENTER);
        monthTitle.setTextSize(17);
        monthTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        monthTitle.setTextColor(colorText);
        int navSize = (int) (44 * dp);
        header.addView(prev, new LayoutParams(navSize, navSize));
        header.addView(monthTitle, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        header.addView(next, new LayoutParams(navSize, navSize));
        addView(header, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 曜日
        LinearLayout weekRow = new LinearLayout(context);
        for (int i = 0; i < 7; i++) {
            TextView tv = new TextView(context);
            tv.setText(WEEKDAYS[i]);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(12);
            tv.setTextColor(colorMuted);
            weekRow.addView(tv, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
        addView(weekRow, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 日付（6週 x 7日）。残りの高さを6週で等分する
        int margin = (int) (1.5f * dp);
        for (int w = 0; w < 6; w++) {
            LinearLayout row = new LinearLayout(context);
            for (int d = 0; d < 7; d++) {
                TextView tv = new TextView(context);
                tv.setGravity(Gravity.CENTER);
                tv.setTextSize(16);
                tv.setIncludeFontPadding(false);
                LayoutParams lp = new LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
                lp.setMargins(margin, margin, margin, margin);
                row.addView(tv, lp);
                dayCells[w * 7 + d] = tv;
            }
            addView(row, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        }
        render();
    }

    public void setOnDateClickListener(OnDateClickListener listener) {
        this.listener = listener;
    }

    /** 日付（yyyy_MM_dd）ごとの記録を設定する */
    public void setMarks(Map<String, DayMark> marks) {
        this.marks = marks;
        render();
    }

    /** 表示する月を変える */
    public void showMonth(int year, int monthOfYear) {
        month.set(year, monthOfYear, 1);
        render();
    }

    private void moveMonth(int delta) {
        month.add(Calendar.MONTH, delta);
        render();
    }

    private ImageButton navButton(int icon, String description) {
        ImageButton b = new ImageButton(getContext());
        b.setImageResource(icon);
        b.setBackground(null);
        b.setContentDescription(description);
        return b;
    }

    /** 日付。記録のある日は下に小さく件数を付ける */
    private static CharSequence dayText(int day, @Nullable DayMark mark) {
        if (mark == null) return String.valueOf(day);
        String d = String.valueOf(day);
        SpannableString s = new SpannableString(d + "\n" + mark.count + "件");
        s.setSpan(new RelativeSizeSpan(0.65f), d.length(), s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return s;
    }

    private void render() {
        monthTitle.setText(new SimpleDateFormat("yyyy年M月", Locale.getDefault()).format(month.getTime()));

        String today = dayKey.format(Calendar.getInstance().getTime());
        Calendar cal = (Calendar) month.clone();
        int offset = cal.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY;
        int days = cal.getActualMaximum(Calendar.DAY_OF_MONTH);

        for (int i = 0; i < dayCells.length; i++) {
            TextView tv = dayCells[i];
            int day = i - offset + 1;
            if (day < 1 || day > days) {
                tv.setText("");
                tv.setBackground(null);
                tv.setOnClickListener(null);
                tv.setClickable(false);
                continue;
            }
            cal.set(Calendar.DAY_OF_MONTH, day);
            String key = dayKey.format(cal.getTime());
            DayMark mark = marks.get(key);

            boolean isToday = key.equals(today);
            tv.setText(dayText(day, mark));
            tv.setTextColor(mark != null ? (mark.problem ? colorNgText : colorOkText) : isToday ? colorTint : colorText);
            tv.setTypeface(isToday ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);

            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(8 * dp);
            if (mark != null) bg.setColor(mark.problem ? colorNg : colorOk);
            else bg.setColor(Color.TRANSPARENT);
            tv.setBackground(bg);
            tv.setOnClickListener(v -> {
                if (listener != null) listener.onDateClick(key);
            });
        }
    }
}
