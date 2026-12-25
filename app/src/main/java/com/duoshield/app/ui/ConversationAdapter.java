package com.duoshield.app.ui;

import android.graphics.Color;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import android.content.Context;
import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;
import com.duoshield.app.R;
import com.duoshield.app.models.Conversation;
import com.duoshield.app.security.SafetyNumberSendPolicy;
import com.duoshield.app.util.PresenceFormatter;
import com.duoshield.app.util.TimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ConversationAdapter
        extends RecyclerView.Adapter<ConversationAdapter.ViewHolder> {

    public interface OnConversationClickListener {
        void onClick(Conversation conv);
        void onLongClick(Conversation conv);
    }

    private List<Conversation> items = new ArrayList<>();
    private final Map<String, SafetyNumberSendPolicy.BadgeState> safetyBadges = new HashMap<>();
    private final OnConversationClickListener listener;

    /** Teal-palette shades for avatar initials when no photo is available. */
    private static final int[] AVATAR_COLORS = {
        0xFF3A2898, 0xFF4A38B0, 0xFF6654E8, 0xFF5040C0, 0xFF2A1880
    };

    public ConversationAdapter(OnConversationClickListener listener) {
        this.listener = listener;
        setHasStableIds(true);
    }

    public void setConversations(List<Conversation> newList) {
        if (newList == null) newList = new ArrayList<>();
        final List<Conversation> oldList = items;
        final List<Conversation> finalNew = newList;
        DiffUtil.DiffResult diff = DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override public int getOldListSize() { return oldList.size(); }
            @Override public int getNewListSize() { return finalNew.size(); }
            @Override public boolean areItemsTheSame(int o, int n) {
                String oid = oldList.get(o).id;
                String nid = finalNew.get(n).id;
                return oid != null && oid.equals(nid);
            }
            @Override public boolean areContentsTheSame(int o, int n) {
                Conversation a = oldList.get(o), b = finalNew.get(n);
                return safeEquals(a.lastMessage, b.lastMessage)
                    && a.lastMessageTs == b.lastMessageTs
                    && a.unreadCount == b.unreadCount
                    && a.isOnline == b.isOnline
                    && a.isTyping == b.isTyping
                    && a.isMuted == b.isMuted
                    && a.isGroup == b.isGroup
                    && a.lastSeen == b.lastSeen
                    && safeEquals(a.avatarUrl, b.avatarUrl)
                    && safeEquals(a.partnerName, b.partnerName);
            }
        });
        items = new ArrayList<>(newList);
        diff.dispatchUpdatesTo(this);
    }

    /**
     * Updates the per-partner Signal safety-number warning badge map and dispatches
     * targeted {@link #notifyItemChanged(int)} calls only for rows whose badge changed.
     */
    public void updateSafetyStates(Map<String, SafetyNumberSendPolicy.BadgeState> nextStates) {
        Map<String, SafetyNumberSendPolicy.BadgeState> safeNext =
                (nextStates != null) ? nextStates : new HashMap<>();
        List<Integer> changedPositions = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            Conversation c = items.get(i);
            if (c.isGroup || c.partnerUid == null) continue;
            SafetyNumberSendPolicy.BadgeState prev = safetyBadges.get(c.partnerUid);
            if (prev == null) prev = SafetyNumberSendPolicy.BadgeState.NONE;
            SafetyNumberSendPolicy.BadgeState next = safeNext.get(c.partnerUid);
            if (next == null) next = SafetyNumberSendPolicy.BadgeState.NONE;
            if (prev != next) {
                changedPositions.add(i);
            }
        }
        safetyBadges.clear();
        safetyBadges.putAll(safeNext);
        for (int pos : changedPositions) {
            notifyItemChanged(pos);
        }
    }

    @NonNull @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
            .inflate(R.layout.item_conversation, parent, false);
        return new ViewHolder(v);
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder h, int pos) {
        Conversation c = items.get(pos);

        // Name
        String name = c.partnerName != null ? c.partnerName : "Unknown";
        h.name.setText(name);

        // Signal safety-number warning badge (1:1 chats only)
        if (h.safetyBadge != null) {
            SafetyNumberSendPolicy.BadgeState badgeState =
                    (!c.isGroup && c.partnerUid != null)
                            ? safetyBadges.get(c.partnerUid)
                            : SafetyNumberSendPolicy.BadgeState.NONE;
            if (badgeState == null) badgeState = SafetyNumberSendPolicy.BadgeState.NONE;
            Context ctx = h.safetyBadge.getContext();
            if (badgeState == SafetyNumberSendPolicy.BadgeState.QR_MISMATCH) {
                h.safetyBadge.setVisibility(View.VISIBLE);
                h.safetyBadge.setText(R.string.safety_badge_qr_mismatch);
                h.safetyBadge.setTextColor(Color.WHITE);
                h.safetyBadge.setContentDescription(
                        ctx.getString(R.string.safety_badge_qr_mismatch_desc, name));
                if (h.safetyBadge.getBackground() != null) {
                    h.safetyBadge.getBackground().mutate().setTint(
                            ContextCompat.getColor(ctx, R.color.ds_danger));
                }
            } else if (badgeState == SafetyNumberSendPolicy.BadgeState.KEY_CHANGED) {
                h.safetyBadge.setVisibility(View.VISIBLE);
                h.safetyBadge.setText(R.string.safety_badge_key_changed);
                h.safetyBadge.setTextColor(0xFF1A1200);
                h.safetyBadge.setContentDescription(
                        ctx.getString(R.string.safety_badge_key_changed_desc, name));
                if (h.safetyBadge.getBackground() != null) {
                    h.safetyBadge.getBackground().mutate().setTint(
                            ContextCompat.getColor(ctx, R.color.ds_warning));
                }
            } else {
                h.safetyBadge.setVisibility(View.GONE);
                h.safetyBadge.setContentDescription(null);
            }
        }

        // Timestamp
        h.time.setText(TimeFormatter.format(c.lastMessageTs));

        // Preview vs typing
        if (c.isTyping) {
            h.preview.setVisibility(View.GONE);
            h.typing.setVisibility(View.VISIBLE);
        } else {
            h.preview.setVisibility(View.VISIBLE);
            h.typing.setVisibility(View.GONE);
            h.preview.setText(c.lastMessage != null ? c.lastMessage : "");
        }

        // Unread badge
        int unread = c.unreadCount;
        if (unread > 0 && !c.isMuted) {
            h.badge.setVisibility(View.VISIBLE);
            h.badge.setText(unread > 99 ? "99+" : String.valueOf(unread));
        } else {
            h.badge.setVisibility(View.GONE);
        }

        // Online dot
        h.onlineDot.setVisibility(c.isOnline ? View.VISIBLE : View.GONE);

        // Last seen / online subtitle
        if (h.tvLastSeen != null) {
            if (c.isOnline) {
                h.tvLastSeen.setVisibility(View.VISIBLE);
                h.tvLastSeen.setText("Online");
                h.tvLastSeen.setTextColor(0xFF6BBF8A);
            } else if (c.lastSeen > 0) {
                h.tvLastSeen.setVisibility(View.VISIBLE);
                h.tvLastSeen.setText(PresenceFormatter.format(c.lastSeen, false));
                h.tvLastSeen.setTextColor(0xFF9A8FB0);
            } else {
                h.tvLastSeen.setVisibility(View.GONE);
            }
        }

        // Avatar: photo → initials fallback
        String avatarUrl = c.avatarUrl;
        if (avatarUrl != null && !avatarUrl.isEmpty()) {
            h.initial.setVisibility(View.GONE);
            h.avatar.setVisibility(View.VISIBLE);
            com.duoshield.app.util.GlideHelper.loadAvatar(h.avatar.getContext(), avatarUrl, h.avatar);
        } else {
            h.avatar.setVisibility(View.INVISIBLE);
            h.initial.setVisibility(View.VISIBLE);
            String initial = name.isEmpty() ? "?" : String.valueOf(name.charAt(0)).toUpperCase();
            h.initial.setText(initial);
            int color = AVATAR_COLORS[Math.floorMod(name.hashCode(), AVATAR_COLORS.length)];
            if (h.initial.getBackground() != null) {
                h.initial.getBackground().mutate().setTint(color);
            }
        }

        // Tapping the avatar opens the full-screen photo viewer
        final String finalAvatarUrl = avatarUrl;
        if (avatarUrl != null && !avatarUrl.isEmpty()) {
            h.avatar.setOnClickListener(v -> {
                android.content.Intent i = new android.content.Intent(
                        h.avatar.getContext(), com.duoshield.app.FullScreenImageActivity.class);
                i.putExtra(com.duoshield.app.FullScreenImageActivity.EXTRA_URL, finalAvatarUrl);
                i.putExtra(com.duoshield.app.FullScreenImageActivity.EXTRA_IS_PROFILE_PHOTO, true);
                h.avatar.getContext().startActivity(i);
            });
        } else {
            h.avatar.setOnClickListener(null);
        }

        h.itemView.setOnClickListener(v -> { if (listener != null) listener.onClick(c); });
        h.itemView.setOnLongClickListener(v -> { if (listener != null) listener.onLongClick(c); return true; });
    }

    public Conversation getItemAt(int pos) {
        if (pos < 0 || pos >= items.size()) return null;
        return items.get(pos);
    }

    @Override public int getItemCount() { return items.size(); }

    @Override public long getItemId(int position) {
        String id = items.get(position).id;
        return id != null ? id.hashCode() & 0xFFFFFFFFL : position;
    }

    static class ViewHolder extends RecyclerView.ViewHolder {
        ImageView avatar;
        TextView  initial, name, preview, time, badge, tvLastSeen, safetyBadge;
        View      onlineDot, typing;

        ViewHolder(@NonNull View v) {
            super(v);
            avatar      = v.findViewById(R.id.iv_avatar);
            initial     = v.findViewById(R.id.tv_avatar_initial);
            name        = v.findViewById(R.id.tv_name);
            preview     = v.findViewById(R.id.tv_preview);
            time        = v.findViewById(R.id.tv_time);
            badge       = v.findViewById(R.id.tv_badge);
            safetyBadge = v.findViewById(R.id.tv_safety_badge);
            typing      = v.findViewById(R.id.tv_typing);
            onlineDot   = v.findViewById(R.id.online_dot);
            tvLastSeen  = v.findViewById(R.id.tv_last_seen);
        }
    }

    private static boolean safeEquals(String a, String b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        return a.equals(b);
    }
}
