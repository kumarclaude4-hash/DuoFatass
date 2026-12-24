package com.duoshield.app.call;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;

import com.duoshield.app.R;
import com.duoshield.app.db.CallRecord;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class CallHistoryAdapter extends RecyclerView.Adapter<CallHistoryAdapter.VH> {
    private static String fmt(String pattern, Date date) {
        return new SimpleDateFormat(pattern, Locale.getDefault()).format(date);
    }

    public interface OnItemLongClickListener {
        void onLongClick(CallRecord record);
    }

    public interface OnCallBackListener {
        void onCallBack(CallRecord record, boolean video);
    }

    private List<CallRecord> items = new ArrayList<>();
    private final OnItemLongClickListener longClickListener;
    private final OnCallBackListener callBackListener;

    public CallHistoryAdapter(OnItemLongClickListener longClickListener) {
        this(longClickListener, null);
    }

    public CallHistoryAdapter(OnItemLongClickListener longClickListener,
                              OnCallBackListener callBackListener) {
        this.longClickListener = longClickListener;
        this.callBackListener  = callBackListener;
    }

    public void setItems(List<CallRecord> newItems) {
        DiffUtil.DiffResult result = DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override public int getOldListSize() { return items.size(); }
            @Override public int getNewListSize() { return newItems.size(); }
            @Override public boolean areItemsTheSame(int oldIndex, int newIndex) {
                return java.util.Objects.equals(items.get(oldIndex).id, newItems.get(newIndex).id);
            }
            @Override public boolean areContentsTheSame(int oldIndex, int newIndex) {
                CallRecord a = items.get(oldIndex), b = newItems.get(newIndex);
                return java.util.Objects.equals(a.outcome, b.outcome)
                        && a.durationSeconds == b.durationSeconds
                        && a.isVideo == b.isVideo
                        && a.startedAt == b.startedAt
                        && java.util.Objects.equals(a.direction, b.direction)
                        && java.util.Objects.equals(a.partnerName, b.partnerName);
            }
        });
        items = new ArrayList<>(newItems);
        result.dispatchUpdatesTo(this);
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_call_history, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        CallRecord r = items.get(position);
        String displayName = android.text.TextUtils.isEmpty(r.partnerName)
                ? (r.partnerId != null ? r.partnerId : "")
                : r.partnerName;
        h.tvName.setText(displayName);
        if (h.tvAvatar != null) {
            String initial = displayName.isEmpty()
                    ? "?"
                    : displayName.substring(0, displayName.offsetByCodePoints(0, 1)).toUpperCase(Locale.ROOT);
            h.tvAvatar.setText(initial);
        }
        h.tvTime.setText(formatTime(r.startedAt));
        if (h.ivVideoFlag != null) {
            h.ivVideoFlag.setVisibility(r.isVideo ? View.VISIBLE : View.GONE);
        }

        String mediaLabel = r.isVideo ? "Video" : "Voice";
        if (CallRecord.OUTCOME_DECLINED.equals(r.outcome)) {
            h.ivType.setImageResource(R.drawable.ic_call_missed);
            h.tvDetail.setText("Declined · " + mediaLabel);
            h.tvDetail.setTextColor(0xFFEA4335);
        } else if (CallRecord.OUTCOME_MISSED.equals(r.outcome)) {
            h.ivType.setImageResource(R.drawable.ic_call_missed);
            h.tvDetail.setText("Missed · " + mediaLabel);
            h.tvDetail.setTextColor(0xFFEA4335);
        } else if (CallRecord.OUTCOME_FAILED.equals(r.outcome)) {
            h.ivType.setImageResource(R.drawable.ic_call_missed);
            h.tvDetail.setText("Failed · " + mediaLabel);
            h.tvDetail.setTextColor(0xFFEA4335);
        } else if (CallRecord.DIRECTION_INCOMING.equals(r.direction)) {
            h.ivType.setImageResource(R.drawable.ic_call_incoming);
            h.tvDetail.setText(mediaLabel + " · " + formatDuration(r.durationSeconds));
            h.tvDetail.setTextColor(0xFF9A8FB0);
        } else {
            h.ivType.setImageResource(R.drawable.ic_call_outgoing);
            h.tvDetail.setText(mediaLabel + " · " + formatDuration(r.durationSeconds));
            h.tvDetail.setTextColor(0xFF9A8FB0);
        }

        if (h.btnCallBack != null) {
            h.btnCallBack.setImageResource(r.isVideo ? R.drawable.ic_videocam : R.drawable.ic_call_phone);
            h.btnCallBack.setContentDescription(r.isVideo ? "Video call back" : "Voice call back");
            h.btnCallBack.setOnClickListener(v -> {
                if (callBackListener != null) callBackListener.onCallBack(r, r.isVideo);
            });
        }

        h.itemView.setOnClickListener(v -> {
            if (callBackListener != null) callBackListener.onCallBack(r, r.isVideo);
        });

        h.itemView.setOnLongClickListener(v -> {
            if (longClickListener != null) longClickListener.onLongClick(r);
            return true;
        });
    }

    @Override public int getItemCount() { return items.size(); }

    static class VH extends RecyclerView.ViewHolder {
        ImageView ivType, ivVideoFlag, btnCallBack;
        TextView tvAvatar, tvName, tvDetail, tvTime;

        VH(View v) {
            super(v);
            tvAvatar    = v.findViewById(R.id.tvCallHistoryAvatar);
            ivType      = v.findViewById(R.id.ivCallType);
            ivVideoFlag = v.findViewById(R.id.ivCallVideoFlag);
            tvName      = v.findViewById(R.id.tvCallHistoryName);
            tvDetail    = v.findViewById(R.id.tvCallHistoryDetail);
            tvTime      = v.findViewById(R.id.tvCallHistoryTime);
            btnCallBack = v.findViewById(R.id.btnCallBack);
        }
    }

    private String formatTime(long epochMs) {
        if (epochMs == 0) return "";
        Date date = new Date(epochMs);
        Calendar now = Calendar.getInstance();
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(epochMs);

        if (now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)) {
            return fmt("HH:mm", date);
        }
        Calendar yesterday = (Calendar) now.clone();
        yesterday.add(Calendar.DAY_OF_YEAR, -1);
        if (yesterday.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                && yesterday.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)) {
            return "Yesterday";
        }
        long diffMs = now.getTimeInMillis() - epochMs;
        if (diffMs >= 0 && diffMs < 7L * 24 * 60 * 60 * 1000) {
            return fmt("EEE", date);
        }
        return fmt("dd/MM/yy", date);
    }

    private String formatDuration(int seconds) {
        if (seconds <= 0) return "0:00";
        int minutes = seconds / 60, remaining = seconds % 60;
        if (minutes >= 60) {
            return String.format(Locale.US, "%d:%02d:%02d", minutes / 60, minutes % 60, remaining);
        }
        return String.format(Locale.US, "%d:%02d", minutes, remaining);
    }
}
