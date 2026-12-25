package com.example.cameraapp.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.example.cameraapp.R;
import com.example.cameraapp.data.CellResult;

import java.text.SimpleDateFormat;
import java.util.List;
import java.util.Locale;

public class ResultAdapter extends RecyclerView.Adapter<ResultAdapter.ViewHolder> {

    public interface OnItemClickListener {
        void onItemClick(CellResult item);
    }

    private final List<CellResult> records;
    private final OnItemClickListener onClick;

    public ResultAdapter(List<CellResult> records, OnItemClickListener onClick) {
        this.records = records;
        this.onClick = onClick;
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {
        public final ImageView image;
        public final TextView plant;
        public final TextView time;

        public ViewHolder(@NonNull View view) {
            super(view);
            image = view.findViewById(R.id.imageView);
            plant = view.findViewById(R.id.plantText);
            time = view.findViewById(R.id.timeText);
            image.setClipToOutline(true);
        }
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_abnormal, parent, false);
        return new ViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        CellResult record = records.get(position);

        // 結果とスコアを表示
        holder.plant.setText(AppUi.resultName(record.getResult()));

        String formattedTime = new SimpleDateFormat(
                "HH:mm:ss",
                Locale.getDefault()
        ).format(record.getTimestamp());
        holder.time.setText(String.format(Locale.getDefault(), "%s・スコア %.1f%%", formattedTime, record.getConfidence()));

        // 端末内のファイルと S3 の記録（バックナンバー）のどちらの写真も表示する
        RecordImages.load(holder.image, record.getImagePath());

        holder.itemView.setOnClickListener(v -> {
            if (onClick != null) {
                onClick.onItemClick(record);
            }
        });
    }

    @Override
    public int getItemCount() {
        return records.size();
    }
}
