package com.example.cameraapp;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.example.cameraapp.data.ResultRepository;

import java.util.List;
import java.util.Locale;

public class FieldAdapter extends RecyclerView.Adapter<FieldAdapter.VH> {

    public interface OnItemClickListener {
        void onItemClick(FieldCell item);
    }

    /** item_field_cell.xml のマスの余白 */
    public static final int CELL_MARGIN_DP = 3;

    private int cellHeightPx = 0; // 0 ならレイアウトの高さのまま

    private final List<FieldCell> items;
    private final OnItemClickListener onClick;
    private final ResultRepository repository;

    public FieldAdapter(List<FieldCell> items, OnItemClickListener onClick) {
        this(items, ResultRepository.INSTANCE, onClick);
    }

    /** 平均・集計を表示する記録のリポジトリを指定する（バックナンバーのその日のマップ用） */
    public FieldAdapter(List<FieldCell> items, ResultRepository repository, OnItemClickListener onClick) {
        this.items = items;
        this.repository = repository;
        this.onClick = onClick;
    }

    /** マスの高さ（px）をそろえて変える */
    public void setCellHeight(int px) {
        if (px == cellHeightPx) return;
        cellHeightPx = px;
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_field_cell, parent, false);
        return new VH(view);
    }

    @Override
    public void onBindViewHolder(@NonNull VH holder, int position) {
        FieldCell item = items.get(position);
        if (cellHeightPx > 0 && holder.itemView.getLayoutParams().height != cellHeightPx) {
            holder.itemView.getLayoutParams().height = cellHeightPx;
            holder.itemView.requestLayout();
        }
        holder.bind(item, repository, onClick);
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    public static class VH extends RecyclerView.ViewHolder {
        private final TextView txtCellIndex;
        private final TextView txtScore;
        private final TextView txtStatus;

        public VH(@NonNull View itemView) {
            super(itemView);
            txtCellIndex = itemView.findViewById(R.id.txtCellIndex);
            txtScore = itemView.findViewById(R.id.txtScore);
            txtStatus = itemView.findViewById(R.id.txtStatus);
        }

        public void bind(final FieldCell item, final ResultRepository repository, final OnItemClickListener onClick) {
            int cellId = item.getIndex();
            FieldStatus status = item.getStatus();
            boolean ok = status == FieldStatus.OK || status == FieldStatus.NORMAL;
            boolean ng = status == FieldStatus.NG || status == FieldStatus.ABNORMAL;

            // 色だけに頼らず、状態を文字でも出す
            String statusName = ok ? "正常" : ng ? "異常" : "未撮影";
            String score = ok || ng
                    ? String.format(Locale.getDefault(), "%.0f%%", repository.getAverageScore(cellId)) : "";
            txtCellIndex.setText(String.valueOf(cellId));
            txtScore.setText(score);
            txtStatus.setText(statusName);

            Context context = itemView.getContext();
            int text = ContextCompat.getColor(context,
                    ok ? R.color.status_ok_text : ng ? R.color.status_ng_text : R.color.app_text_sub);
            txtCellIndex.setTextColor(text);
            txtScore.setTextColor(text);
            txtStatus.setTextColor(text);

            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(9f * itemView.getResources().getDisplayMetrics().density);
            bg.setColor(ContextCompat.getColor(context,
                    ok ? R.color.status_ok_bg : ng ? R.color.status_ng_bg : R.color.status_none_bg));
            itemView.setBackground(bg);
            itemView.setContentDescription("区画" + cellId + " " + statusName + (score.isEmpty() ? "" : " 平均" + score));

            itemView.setOnClickListener(v -> {
                if (onClick != null) onClick.onItemClick(item);
            });
        }
    }
}
