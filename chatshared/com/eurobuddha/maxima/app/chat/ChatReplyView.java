package com.eurobuddha.maxima.app.chat;

import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.eurobuddha.maxima.app.R;
import com.eurobuddha.maxima.app.i18n.Language;
import com.eurobuddha.maxima.core.chat.ChatEngine;

/** Shared presentation for the direct/group reply composer and quoted message. */
public final class ChatReplyView {
    private ChatReplyView() { }

    private static TextView insert(ViewGroup parent, int position) {
        TextView view = new TextView(parent.getContext());
        view.setTextSize(13);
        view.setMaxLines(1);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setVisibility(View.GONE);
        parent.addView(view, position);
        return view;
    }

    public static TextView composer(View inputRow) {
        ViewGroup parent = (ViewGroup) inputRow.getParent();
        TextView view = insert(parent, parent.indexOfChild(inputRow));
        int padding = Math.round(12 * view.getResources().getDisplayMetrics().density);
        view.setPaddingRelative(padding, padding, padding, padding / 2);
        view.setTextColor(view.getContext().getColor(R.color.ux_text));
        view.setBackgroundColor(view.getContext().getColor(R.color.ux_bg));
        return view;
    }

    public static TextView quote(ViewGroup bubble) {
        TextView view = insert(bubble, 1);
        view.setMaxWidth(Math.round(240 * view.getResources().getDisplayMetrics().density));
        return view;
    }

    public static void compose(TextView view, String who, String body, Runnable cancel) {
        if (who == null) {
            bind(view, null, null);
            return;
        }
        bind(view, Language.join(Language.msg(R.string.l10n_board_replying_to, who), " · ",
                Language.msg(R.string.l10n_board_cancel_reply), excerpt(body)), cancel);
    }

    public static void show(TextView view, String replyTo, String who, String body, int ink, Runnable jump) {
        view.setTextColor(ink);
        if (replyTo.isEmpty()) {
            bind(view, null, null);
        } else if (who == null) {
            bind(view, Language.msg(R.string.l10n_board_reply), null);
        } else {
            bind(view, Language.join(Language.msg(R.string.l10n_board_replying_to, who), excerpt(body)), jump);
        }
    }

    private static String excerpt(String body) {
        String preview = ChatEngine.replyPreview(body);
        return preview.isEmpty() ? "" : " · " + preview;
    }

    private static void bind(TextView view, CharSequence text, Runnable action) {
        view.setVisibility(text == null ? View.GONE : View.VISIBLE);
        if (text != null) Language.setText(view, text);
        view.setOnClickListener(action == null ? null : v -> action.run());
        view.setClickable(action != null);
        view.setFocusable(action != null);
    }
}
