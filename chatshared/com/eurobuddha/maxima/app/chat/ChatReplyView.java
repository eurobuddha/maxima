package com.eurobuddha.maxima.app.chat;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

import com.eurobuddha.maxima.app.R;
import com.eurobuddha.maxima.app.i18n.Language;
import com.eurobuddha.maxima.core.chat.ChatEngine;

import java.util.function.IntFunction;

/** Shared presentation for the direct/group reply composer and quoted message. */
public final class ChatReplyView {
    private ChatReplyView() { }

    /** Above the composer while replying, as chat apps show it: the quoted message, then an ✕. */
    public static View composer(View inputRow) {
        ViewGroup parent = (ViewGroup) inputRow.getParent();
        Context context = parent.getContext();
        float density = context.getResources().getDisplayMetrics().density;
        LinearLayout strip = new LinearLayout(context);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setBackgroundColor(context.getColor(R.color.ux_bg));
        strip.setPaddingRelative(Math.round(12 * density), Math.round(8 * density), Math.round(4 * density), Math.round(2 * density));
        strip.setVisibility(View.GONE);
        View quote = block(context);
        strip.addView(quote, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ImageButton close = new ImageButton(context);
        close.setImageResource(R.drawable.ic_close);
        close.setColorFilter(context.getColor(R.color.ux_subtext));
        close.setBackground(null);
        int pad = Math.round(10 * density);
        close.setPadding(pad, pad, pad, pad);
        Language.description(close, Language.msg(R.string.l10n_board_cancel_reply));
        strip.addView(close, new LinearLayout.LayoutParams(Math.round(44 * density), Math.round(44 * density)));
        strip.setTag(new View[]{quote, close});
        parent.addView(strip, parent.indexOfChild(inputRow));
        return strip;
    }

    public static void compose(View strip, String who, String body, Runnable cancel) {
        if (who == null) {
            strip.setVisibility(View.GONE);
            return;
        }
        View[] parts = (View[]) strip.getTag();
        show(parts[0], "reply", who, body, strip.getContext().getColor(R.color.ux_text), null);
        parts[1].setOnClickListener(v -> cancel.run());
        strip.setVisibility(View.VISIBLE);
    }

    /** Swipe a message sideways to reply to it, as chat apps do. {@code replyAt} gives null for rows that take no reply. */
    public static void swipeToReply(RecyclerView list, IntFunction<Runnable> replyAt) {
        float density = list.getResources().getDisplayMetrics().density;
        final float trigger = 64 * density, limit = 88 * density;
        new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(0, 0) {
            private RecyclerView.ViewHolder mArmed;

            @Override public int getSwipeDirs(RecyclerView rv, RecyclerView.ViewHolder holder) {
                int position = holder.getAdapterPosition();
                if (position == RecyclerView.NO_POSITION || replyAt.apply(position) == null) return 0;
                return rv.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? ItemTouchHelper.LEFT : ItemTouchHelper.RIGHT;
            }

            @Override public boolean onMove(RecyclerView rv, RecyclerView.ViewHolder a, RecyclerView.ViewHolder b) { return false; }

            @Override public void onSwiped(RecyclerView.ViewHolder holder, int direction) { }

            // Never let the row fly off: it follows the finger a little way, then springs back.
            @Override public float getSwipeThreshold(RecyclerView.ViewHolder holder) { return Float.MAX_VALUE; }

            @Override public float getSwipeEscapeVelocity(float defaultValue) { return Float.MAX_VALUE; }

            @Override public void onChildDraw(Canvas c, RecyclerView rv, RecyclerView.ViewHolder holder,
                                              float dX, float dY, int state, boolean active) {
                if (active && Math.abs(dX) >= trigger && mArmed != holder) {
                    mArmed = holder;
                    holder.itemView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                } else if (active && Math.abs(dX) < trigger && mArmed == holder) {
                    mArmed = null;
                }
                super.onChildDraw(c, rv, holder, Math.signum(dX) * Math.min(Math.abs(dX), limit), dY, state, active);
            }

            @Override public void clearView(RecyclerView rv, RecyclerView.ViewHolder holder) {
                super.clearView(rv, holder);
                if (mArmed != holder) return;
                mArmed = null;
                int position = holder.getAdapterPosition();
                Runnable reply = position == RecyclerView.NO_POSITION ? null : replyAt.apply(position);
                if (reply != null) reply.run();
            }
        }).attachToRecyclerView(list);
    }

    /** Tap a quote: scroll to the message it answers and pulse it. */
    public static void jumpTo(RecyclerView list, int index) {
        if (index < 0) return;
        list.scrollToPosition(index);
        list.postDelayed(() -> {
            RecyclerView.ViewHolder holder = list.findViewHolderForAdapterPosition(index);
            if (holder == null) return;
            holder.itemView.setAlpha(0.25f);
            holder.itemView.animate().alpha(1f).setDuration(650).start();
        }, 120);
    }

    /**
     * The quoted message at the top of a reply bubble: a coloured bar, the author's name, then up to
     * three lines of the message being answered. At least 200dp wide, so a one-word reply still shows
     * what it answers instead of squeezing the quote down to "Re…".
     */
    public static View quote(ViewGroup bubble) {
        View box = block(bubble.getContext());
        float density = bubble.getResources().getDisplayMetrics().density;
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = Math.round(6 * density);
        bubble.addView(box, 1, params);
        return box;
    }

    private static View block(Context context) {
        float density = context.getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setMinimumWidth(Math.round(200 * density));
        box.setVisibility(View.GONE);
        View bar = new View(context);
        box.addView(bar, new LinearLayout.LayoutParams(Math.round(3 * density), ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(8 * density);
        column.setPaddingRelative(pad, Math.round(4 * density), pad, Math.round(5 * density));
        TextView name = new TextView(context);
        name.setTextSize(13);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        TextView text = new TextView(context);
        text.setTextSize(14);
        text.setMaxLines(3);
        text.setEllipsize(TextUtils.TruncateAt.END);
        column.addView(name);
        column.addView(text);
        box.addView(column, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.setTag(new View[]{bar, name, text});
        return box;
    }

    public static void show(View quote, String replyTo, String who, String body, int ink, Runnable jump) {
        if (replyTo.isEmpty()) {
            quote.setVisibility(View.GONE);
            quote.setOnClickListener(null);
            quote.setClickable(false);
            return;
        }
        View[] parts = (View[]) quote.getTag();
        TextView name = (TextView) parts[1], text = (TextView) parts[2];
        float density = quote.getResources().getDisplayMetrics().density;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(6 * density);
        bg.setColor((ink & 0x00FFFFFF) | 0x1F000000);
        quote.setBackground(bg);
        parts[0].setBackgroundColor(ink);
        name.setTextColor(ink);
        text.setTextColor((ink & 0x00FFFFFF) | 0xCC000000);
        if (who == null) {
            // The message it answers is not on this device (older than what is loaded, or deleted).
            Language.setText(name, Language.msg(R.string.l10n_board_reply));
            text.setVisibility(View.GONE);
        } else {
            Language.setText(name, who);
            String preview = ChatEngine.replyPreview(body);
            text.setVisibility(preview.isEmpty() ? View.GONE : View.VISIBLE);
            text.setText(preview);
        }
        quote.setVisibility(View.VISIBLE);
        quote.setOnClickListener(jump == null || who == null ? null : v -> jump.run());
        quote.setClickable(jump != null && who != null);
    }
}
