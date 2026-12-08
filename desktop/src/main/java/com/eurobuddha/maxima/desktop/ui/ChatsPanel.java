package com.eurobuddha.maxima.desktop.ui;

import com.eurobuddha.maxima.core.chat.ChatEngine;
import com.eurobuddha.maxima.core.chat.ChatMedia;
import com.eurobuddha.maxima.core.chat.ChatPay;
import com.eurobuddha.maxima.core.contacts.Contact;
import com.eurobuddha.maxima.core.media.MediaManifest;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.List;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.ScrollPaneConstants;
import javax.swing.border.EmptyBorder;

/**
 * The Chats tab — a faithful desktop recreation of the phone's chat list + chat
 * screen. Responsive: a two-pane list+conversation when the window is wide,
 * collapsing to a single phone-style column (list → open conversation → back)
 * when narrow. The conversation carries the phone's message bubbles (reflowing,
 * payment + media aware, delivery/read ticks) and the phone's input bar: an
 * attach button, an emoji picker, a wrapping text field, and a circular send FAB.
 */
public final class ChatsPanel extends JPanel implements MaximaWindow.Tab, MaximaWindow.Responsive {

    private static final int NARROW = 640;   // below this, single-column phone mode
    private static final int HEADER_H = 58;  // list search band == conversation header band (alignment)

    private final DesktopNode node;
    private final Theme t;
    private final DKit k;
    private MaximaWindow mHost;   // set after construction; lets the chat borrow the single wallet

    private final JPanel mListPane = new JPanel(new BorderLayout());
    private final JPanel mList = new JPanel();
    private final JScrollPane mListScroll;

    private final JPanel mConvPane = new JPanel(new BorderLayout());
    private final JPanel mThread = new JPanel();
    private final JScrollPane mThreadScroll;
    private JComponent mScrollFab;
    private final JLabel mThreadTitle;
    private final JLabel mThreadSub;
    private final JTextArea mInput;
    private final Icons.Btn mBack;

    private JTextField mSearch;
    private String mQuery = "";
    private java.util.List<Hit> mHits = new java.util.ArrayList<>();
    private String mSearchKey = "";      // query + store signature the cached mHits were built from
    private String mScrollToId;          // pending scroll-to-bubble after a search hit

    /** A cross-chat message search hit — mirrors the phone's SearchActivity.Hit. */
    private static final class Hit {
        final String conversation;
        final String title;
        final String snippet;
        final long time;
        final String entryId;
        Hit(String zConv, String zTitle, String zSnippet, long zTime, String zEntryId) {
            conversation = zConv; title = zTitle; snippet = zSnippet;
            time = zTime; entryId = zEntryId;
        }
    }

    private String mOpen;
    private boolean mOpenGroup;
    /** The open board (mOpen is null then). Boards share the pane, not the chat engine. */
    private String mBoard;
    private com.eurobuddha.maxima.core.board.BoardEngine.Entry mReplyTo;
    private ChatEngine.Entry mChatReplyTo;
    private JPanel mReplyStrip;
    private long mBoardPulled;
    private boolean mNarrow;
    private boolean mLaidOut;
    private boolean mShowList = true;   // narrow-mode: list vs conversation
    private int mPaneWidth = 700;
    private String mLastSig = "";
    private String mThreadSig = "";
    private boolean mComposing;

    // Bounded LRU: scaled ImageIcons accumulate over a long session viewing many
    // images. Cap so heap can't grow without bound (full-res bytes aren't held).
    private static final int MEDIA_CACHE_MAX = 80;
    private final java.util.Map<String, javax.swing.ImageIcon> mMediaCache =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<String, javax.swing.ImageIcon>(128, 0.75f, true) {
                        protected boolean removeEldestEntry(
                                java.util.Map.Entry<String, javax.swing.ImageIcon> e) {
                            return size() > MEDIA_CACHE_MAX;
                        }
                    });

    public ChatsPanel(DesktopNode zNode, Theme zTheme) {
        node = zNode;
        t = zTheme;
        k = new DKit(zTheme);
        setLayout(new BorderLayout());
        setBackground(t.bg);

        // ---- conversation list (search bar + list + floating new-chat FAB) ----
        mList.setLayout(new BoxLayout(mList, BoxLayout.Y_AXIS));
        mList.setBackground(t.card);
        mListScroll = scroll(mList, t.card);
        mListScroll.setBorder(null);
        mListPane.setBackground(t.card);
        mListPane.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, t.divider));

        // The list's top band — the SAME dark header colour and height as the
        // conversation header in the other pane, so the two form one continuous
        // top bar (no step). A translucent pill floats in it, phone header-style.
        JPanel searchWrap = new JPanel(new java.awt.GridBagLayout());
        searchWrap.setBackground(t.header);
        searchWrap.setPreferredSize(new Dimension(10, HEADER_H));
        searchWrap.setBorder(new EmptyBorder(0, 12, 0, 12));
        DKit.RoundPanel searchPill = k.round(DKit.alpha(t.onHeader, 26), 16);
        searchPill.setLayout(new BoxLayout(searchPill, BoxLayout.X_AXIS));
        searchPill.setBorder(new EmptyBorder(6, 12, 6, 12));
        searchPill.add(new Icons.Btn(Icons.SEARCH, DKit.alpha(t.onHeader, 170), null, 20, 14, 1.8f));
        searchPill.add(Box.createRigidArea(new Dimension(8, 0)));
        mSearch = new JTextField() {   // paints a "Search chats" hint when empty
            protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                if (getText().isEmpty() && !isFocusOwner()) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                            RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                    g2.setColor(DKit.alpha(t.onHeader, 150));
                    g2.setFont(getFont());
                    java.awt.FontMetrics fm = g2.getFontMetrics();
                    g2.drawString(Language.text("chat.search"), 1,
                            (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
                    g2.dispose();
                }
            }
        };
        mSearch.setOpaque(false);
        mSearch.setBorder(new EmptyBorder(4, 0, 4, 0));
        Language.font(mSearch, t.font(13f));
        mSearch.setForeground(t.onHeader);
        mSearch.setCaretColor(t.onHeader);
        mSearch.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { onSearch(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { onSearch(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { onSearch(); }
        });
        mSearch.addFocusListener(new java.awt.event.FocusAdapter() {
            public void focusGained(java.awt.event.FocusEvent e) { mSearch.repaint(); }
            public void focusLost(java.awt.event.FocusEvent e) { mSearch.repaint(); }
        });
        searchPill.add(mSearch);
        java.awt.GridBagConstraints gc = new java.awt.GridBagConstraints();
        gc.fill = java.awt.GridBagConstraints.HORIZONTAL;
        gc.weightx = 1;
        searchWrap.add(searchPill, gc);
        mListPane.add(searchWrap, BorderLayout.NORTH);

        // Floating new-chat FAB over the list. A JLayeredPane with a null layout does
        // NOT size its children on its own — it only worked when a resize event
        // happened to fire, which it didn't in two-pane/WEST mode, leaving the list
        // 0x0 and invisible. Override doLayout() so children are sized on EVERY layout
        // pass (reliable), full-bleed list + bottom-right FAB.
        final SendFabLike fab = new SendFabLike(t);
        Language.tooltip(fab, Language.msg("chat.newChat"));
        fab.onClick(this::showNewChat);
        javax.swing.JLayeredPane layered = new javax.swing.JLayeredPane() {
            public void doLayout() {
                int w = getWidth(), h = getHeight();
                mListScroll.setBounds(0, 0, w, h);
                fab.setBounds(w - 62, h - 62, 52, 52);
            }
        };
        layered.add(mListScroll, Integer.valueOf(javax.swing.JLayeredPane.DEFAULT_LAYER));
        layered.add(fab, Integer.valueOf(javax.swing.JLayeredPane.PALETTE_LAYER));
        mListPane.add(layered, BorderLayout.CENTER);

        // ---- open conversation ----
        mConvPane.setBackground(t.chatBg);
        JPanel head = new JPanel();
        head.setLayout(new BoxLayout(head, BoxLayout.X_AXIS));
        head.setBackground(t.header);
        head.setBorder(new EmptyBorder(0, 12, 0, 16));
        head.setPreferredSize(new Dimension(10, HEADER_H));   // == list search band
        head.setMaximumSize(new Dimension(Integer.MAX_VALUE, HEADER_H));
        mBack = new Icons.Btn(Icons.CHEVRON_LEFT, t.onHeader, DKit.alpha(t.onHeader, 24), 32, 20, 2.2f);
        Language.tooltip(mBack, Language.msg("chat.back"));
        mBack.onClick(() -> { mShowList = true; applyLayout(); });
        head.add(mBack);
        head.add(Box.createRigidArea(new Dimension(6, 0)));
        JPanel titleCol = new JPanel();
        titleCol.setOpaque(false);
        titleCol.setLayout(new BoxLayout(titleCol, BoxLayout.Y_AXIS));
        mThreadTitle = Language.bind(new JLabel(), Language.msg("desktopChat.pickConversation"));
        Language.font(mThreadTitle, t.semibold(15f), mThreadTitle.getText());
        mThreadTitle.setForeground(t.onHeader);
        mThreadTitle.setAlignmentX(Component.LEFT_ALIGNMENT);
        mThreadSub = new JLabel(" ");
        Language.font(mThreadSub, t.font(11.5f), mThreadSub.getText());
        mThreadSub.setForeground(DKit.alpha(t.onHeader, 175));
        mThreadSub.setAlignmentX(Component.LEFT_ALIGNMENT);
        titleCol.add(mThreadTitle);
        titleCol.add(mThreadSub);
        titleCol.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
        titleCol.addMouseListener(new MouseAdapter() {
            public void mouseClicked(MouseEvent e) { showConversationInfo(); }
        });
        head.add(titleCol);
        head.add(Box.createHorizontalGlue());
        // Call buttons (phone parity). Desktop is signaling-only, so these
        // explain that calls run on the phone; incoming calls are declined
        // gracefully by DesktopCalls.
        Icons.Btn videoCall = new Icons.Btn(Icons.VIDEO, t.onHeader, DKit.alpha(t.onHeader, 24), 34, 20, 1.8f);
        Language.tooltip(videoCall, Language.msg("call.video"));
        videoCall.onClick(() -> DesktopCalls.explainPlacingCalls(this));
        Icons.Btn voiceCall = new Icons.Btn(Icons.CALL, t.onHeader, DKit.alpha(t.onHeader, 24), 34, 18, 1.8f);
        Language.tooltip(voiceCall, Language.msg("call.voice"));
        voiceCall.onClick(() -> DesktopCalls.explainPlacingCalls(this));
        head.add(videoCall);
        head.add(Box.createRigidArea(new Dimension(2, 0)));
        head.add(voiceCall);
        mConvPane.add(head, BorderLayout.NORTH);

        mThread.setLayout(new BoxLayout(mThread, BoxLayout.Y_AXIS));
        mThread.setBackground(t.chatBg);
        mThread.setBorder(new EmptyBorder(16, 18, 12, 18));
        mThreadScroll = scroll(mThread, t.chatBg);
        mThreadScroll.setBorder(null);
        // Jump-to-latest FAB, shown only when scrolled up (phone parity).
        final DownFab downFab = new DownFab(t);
        Language.tooltip(downFab, Language.msg("chat.latest"));
        downFab.onClick(this::jumpToLatest);
        downFab.setVisible(false);
        mScrollFab = downFab;
        javax.swing.JLayeredPane threadLayer = new javax.swing.JLayeredPane() {
            public void doLayout() {
                int w = getWidth(), h = getHeight();
                mThreadScroll.setBounds(0, 0, w, h);
                mScrollFab.setBounds(w - 54, h - 54, 40, 40);
            }
        };
        threadLayer.add(mThreadScroll, Integer.valueOf(javax.swing.JLayeredPane.DEFAULT_LAYER));
        threadLayer.add(mScrollFab, Integer.valueOf(javax.swing.JLayeredPane.PALETTE_LAYER));
        mThreadScroll.getVerticalScrollBar().addAdjustmentListener(e -> updateScrollFab());
        mConvPane.add(threadLayer, BorderLayout.CENTER);

        mInput = new JTextArea(1, 10);
        mInput.setLineWrap(true);
        mInput.setWrapStyleWord(true);
        // Swing's input method handles candidate selection before key bindings.
        // Do not send uncommitted text if a binding/button is invoked during composition.
        mInput.addInputMethodListener(new java.awt.event.InputMethodListener() {
            public void inputMethodTextChanged(java.awt.event.InputMethodEvent event) {
                java.text.AttributedCharacterIterator text = event.getText();
                mComposing = text != null && text.getEndIndex() - text.getBeginIndex() > event.getCommittedCharacterCount();
            }
            public void caretPositionChanged(java.awt.event.InputMethodEvent event) { }
        });
        mConvPane.add(buildInputBar(), BorderLayout.SOUTH);

        ChatDropSupport.installTree(mConvPane, () -> mOpen != null && (!mNarrow || !mShowList), this::dropFiles);
        applyLayout();   // default two-pane; onWidth() adjusts on first resize
    }

    public String label() { return Language.text("nav.chats"); }
    public JComponent view() { return this; }

    @Override public void languageChanged() {
        // One pane is detached at phone widths. Refresh both, without rebuilding media widgets.
        Language.refresh(mListPane);
        Language.refresh(mConvPane);
        updateBubbleWidths();
    }

    public void onWidth(int contentWidth) {
        boolean narrow = contentWidth < NARROW;
        mPaneWidth = narrow ? contentWidth : Math.max(320, contentWidth - 320);
        if (narrow != mNarrow || !mLaidOut) {
            mNarrow = narrow;
            mLaidOut = true;
            applyLayout();
        }
        // Reflow bubbles to the new pane width.
        updateBubbleWidths();
    }

    // ---- responsive layout ----

    private void applyLayout() {
        removeAll();
        if (mNarrow) {
            mBack.setVisible(true);
            add(mShowList || (mOpen == null && mBoard == null) ? mListPane : mConvPane, BorderLayout.CENTER);
        } else {
            mBack.setVisible(false);
            mListPane.setPreferredSize(new Dimension(320, 10));
            add(mListPane, BorderLayout.WEST);
            add(mConvPane, BorderLayout.CENTER);
        }
        revalidate();
        repaint();
    }

    // ---- refresh ----

    private void onSearch() {
        mQuery = mSearch.getText();
        mLastSig = "";
        refresh();
    }

    private boolean matches(ChatEngine.Summary s) {
        String q = mQuery.trim();
        if (q.isEmpty()) return true;
        String title = titleFor(s.conversation, node.chat().group(s.conversation) != null);
        return com.eurobuddha.maxima.app.i18n.SearchText.indexOf(title, q) >= 0
                || (s.lastBody != null && com.eurobuddha.maxima.app.i18n.SearchText.indexOf(s.lastBody, q) >= 0);
    }

    private static final int MAX_HITS = 50;

    /** Substring scan of every message across every chat — bodies, media captions
     *  and payment memos, newest hits first, capped. Empty query → no hits (the
     *  chat list already shows conversations). Mirrors the phone's SearchActivity. */
    private List<Hit> searchMessages(String zQuery) {
        List<Hit> hits = new java.util.ArrayList<>();
        String q = zQuery;
        if (q.isEmpty()) return hits;
        ChatEngine ce = node.chat();
        outer:
        for (ChatEngine.Summary s : ce.summaries()) {
            String conv = s.conversation;
            boolean group = ce.group(conv) != null;
            String title = titleFor(conv, group);
            for (ChatEngine.Entry e : ce.conversation(conv)) {
                String text = searchable(e.body);
                int at = com.eurobuddha.maxima.app.i18n.SearchText.indexOf(text, q);
                if (at < 0) continue;
                hits.add(new Hit(conv, title, snippet(text, at, q.length()), e.time, e.id));
                if (hits.size() >= MAX_HITS) break outer;
            }
        }
        hits.sort((a, b) -> Long.compare(b.time, a.time));
        return hits;
    }

    /** The human-readable text of a message body — never wire artefacts. */
    private static String searchable(String zBody) {
        if (zBody == null) return "";
        if (ChatPay.isPayment(zBody)) return ChatPay.preview(zBody);
        if (com.eurobuddha.maxima.core.chat.ChatContact.isCard(zBody)) return com.eurobuddha.maxima.core.chat.ChatContact.preview(zBody);
        if (ChatMedia.isMedia(zBody)) {
            String cap = ChatMedia.caption(zBody);
            int bar = cap.indexOf('|');    // voice notes: "duration|waveformhex"
            return bar >= 0 ? cap.substring(0, bar) : cap;
        }
        return zBody;
    }

    private static String snippet(String zText, int zAt, int zLen) {
        int from = Math.max(0, zAt - 28);
        int to = Math.min(zText.length(), zAt + zLen + 60);
        if (from > 0 && Character.isLowSurrogate(zText.charAt(from))) from--;
        if (to < zText.length() && Character.isLowSurrogate(zText.charAt(to))) to++;
        return (from > 0 ? "…" : "") + zText.substring(from, to)
                + (to < zText.length() ? "…" : "");
    }

    public void refresh() {
        ChatEngine ce = node.chat();
        List<ChatEngine.Summary> all = ce.summaries();
        List<ChatEngine.Summary> sums = new java.util.ArrayList<>();
        for (ChatEngine.Summary s : all) if (matches(s)) sums.add(s);
        // Cross-chat message search: when there's a query, also scan message
        // bodies / captions / payment memos across every conversation — the
        // phone's SearchActivity, folded into the same left pane. The scan is
        // O(all messages), so it must NOT run on every 2 s heartbeat: cache it
        // keyed by query + a store signature, and rescan only when one changes.
        String q = mQuery.trim();
        List<Hit> hits;
        if (q.isEmpty()) {
            hits = new java.util.ArrayList<>();
            mSearchKey = "";
        } else {
            StringBuilder sk = new StringBuilder(q).append('#');
            for (ChatEngine.Summary s : all) sk.append(s.conversation).append(s.lastTime).append('|');
            String key = sk.toString();
            if (key.equals(mSearchKey)) {
                hits = mHits;                 // nothing changed — reuse last results
            } else {
                hits = searchMessages(q);
                mSearchKey = key;
            }
        }
        StringBuilder sig = new StringBuilder(mQuery).append('#');
        List<com.eurobuddha.maxima.core.board.BoardEngine.Board> boards = boardRows();
        for (com.eurobuddha.maxima.core.board.BoardEngine.Board b : boards) {
            sig.append('B').append(b.id).append(b.name).append(b.lastActivity).append(b.joining).append(b.removed)
                    .append(node.boards().unread(b)).append('|');
        }
        for (ChatEngine.Summary s : sums) {
            sig.append(s.conversation).append(s.lastTime).append(s.unread).append('|');
        }
        sig.append("~H").append(hits.size());
        for (Hit h : hits) sig.append(h.entryId).append('|');
        if (!sig.toString().equals(mLastSig)) {
            mLastSig = sig.toString();
            mHits = hits;
            rebuildList(sums, boards);
        }
        if (mBoard != null) {
            refreshBoard();
        } else if (mOpen != null) {
            List<ChatEngine.Entry> conv = ce.conversation(mOpen);
            // The engine returns messages in HashMap order ("every reader sorts
            // explicitly"). Sort chronologically like the phone, else photos/voice
            // notes land wherever their id hashes instead of by time.
            conv.sort(java.util.Comparator
                    .comparingLong((ChatEngine.Entry e) -> e.time)
                    .thenComparing(e -> e.id));
            StringBuilder ts = new StringBuilder();
            for (ChatEngine.Entry e : conv) {
                ts.append(e.id).append(e.state).append(e.deliveredBy().size()).append('|');
            }
            if (!ts.toString().equals(mThreadSig)) {
                mThreadSig = ts.toString();
                rebuildThread(conv);
            }
        }
    }

    private void rebuildList(List<ChatEngine.Summary> sums,
                             List<com.eurobuddha.maxima.core.board.BoardEngine.Board> boards) {
        mList.removeAll();
        boolean searching = !mQuery.trim().isEmpty();
        if (!boards.isEmpty()) {   // boards sit above the chats, as on the phone
            mList.add(sectionLabel(Language.msg("board.title")));
            for (com.eurobuddha.maxima.core.board.BoardEngine.Board b : boards) mList.add(boardRow(b));
        }
        if (sums.isEmpty() && mHits.isEmpty() && boards.isEmpty()) {
            JPanel empty = new JPanel();
            empty.setOpaque(false);
            empty.setBorder(new EmptyBorder(40, 20, 20, 20));
            empty.setLayout(new BoxLayout(empty, BoxLayout.Y_AXIS));
            empty.add(k.sub(searching ? Language.msg("desktopChat.noMatches")
                    : Language.msg("desktopChat.emptyChats")));
            mList.add(empty);
        }
        if (!sums.isEmpty()) {
            if (searching || !boards.isEmpty()) mList.add(sectionLabel(Language.msg("nav.chats")));
            for (ChatEngine.Summary s : sums) mList.add(row(s));
        }
        if (!mHits.isEmpty()) {
            mList.add(sectionLabel(Language.msg("notification.messages")));
            for (Hit h : mHits) mList.add(hitRow(h));
        }
        mList.add(Box.createVerticalGlue());
        mList.revalidate();
        mList.repaint();
    }

    private JComponent sectionLabel(CharSequence zText) {
        JLabel l = Language.bind(new JLabel(), zText, text -> text.toUpperCase(Language.locale()));
        Language.font(l, t.semibold(10.5f));
        l.setForeground(t.subtext);
        l.setBorder(new EmptyBorder(14, 16, 5, 16));
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setOpaque(true);
        wrap.setBackground(t.card);
        wrap.setMaximumSize(new Dimension(Integer.MAX_VALUE, 34));
        wrap.add(l, BorderLayout.WEST);
        return wrap;
    }

    /** A message-search hit row: avatar, chat title + date, bold-free snippet.
     *  Clicking it opens the thread scrolled to that bubble, which then pulses. */
    private JComponent hitRow(Hit h) {
        JPanel row = new JPanel(new BorderLayout(12, 0));
        row.setOpaque(true);
        row.setBackground(t.card);
        row.setBorder(new EmptyBorder(9, 16, 9, 16));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 64));
        row.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
        row.add(k.avatar(h.conversation, h.title, 40), BorderLayout.WEST);

        JPanel col = new JPanel();
        col.setOpaque(false);
        col.setLayout(new BoxLayout(col, BoxLayout.Y_AXIS));
        JPanel head = new JPanel(new BorderLayout());
        head.setOpaque(false);
        head.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel title = new JLabel(h.title);
        Language.font(title, t.semibold(13.5f), title.getText());
        title.setForeground(t.text);
        head.add(title, BorderLayout.CENTER);
        if (h.time > 0) {
            JLabel when = Language.render(new JLabel(), () -> shortDate(h.time));
            Language.font(when, t.font(11f));
            when.setForeground(t.subtext);
            head.add(when, BorderLayout.EAST);
        }
        col.add(head);
        JLabel sn = new JLabel(h.snippet);
        Language.font(sn, t.font(12f), sn.getText());
        sn.setForeground(t.subtext);
        sn.setAlignmentX(Component.LEFT_ALIGNMENT);
        col.add(sn);
        row.add(col, BorderLayout.CENTER);

        row.addMouseListener(new MouseAdapter() {
            public void mouseClicked(MouseEvent e) { jumpToMessage(h.conversation, h.entryId); }
        });
        return row;
    }

    private String shortDate(long zMs) {
        return Language.date(zMs, "zh-Hans".equals(Language.code()) ? "M月d日" : "d MMM");
    }

    /** Open a conversation and scroll to a specific message, which then pulses. */
    private void jumpToMessage(String zConv, String zEntryId) {
        mScrollToId = zEntryId;
        openConversation(zConv, node.chat().group(zConv) != null);
        // If the thread was already built (no rebuild fires), scroll now anyway.
        javax.swing.SwingUtilities.invokeLater(this::applyScrollTo);
    }

    /** Find the pending scroll-to bubble in the current thread, reveal + pulse it. */
    private void applyScrollTo() {
        if (mScrollToId == null) return;
        JComponent target = null;
        for (Component c : mThread.getComponents()) {
            if (c instanceof JComponent
                    && mScrollToId.equals(((JComponent) c).getClientProperty("entryId"))) {
                target = (JComponent) c;
                break;
            }
        }
        if (target == null) return;
        mScrollToId = null;
        final JComponent ft = target;
        java.awt.Rectangle r = ft.getBounds();
        mThread.scrollRectToVisible(new java.awt.Rectangle(
                r.x, Math.max(0, r.y - 40), r.width, r.height + 80));
        pulse(ft);
    }

    /** A brief highlight flash so the located message is obvious. */
    private void pulse(JComponent zRow) {
        final Color hi = blend(t.chatBg, t.accent, 0.32f);
        final Color lo = t.chatBg;
        zRow.setOpaque(true);
        zRow.setBackground(hi);
        zRow.repaint();
        final int[] n = {0};
        javax.swing.Timer tm = new javax.swing.Timer(230, null);
        tm.addActionListener(ev -> {
            n[0]++;
            if (n[0] >= 5) {
                tm.stop();
                zRow.setOpaque(false);
                zRow.setBackground(null);
            } else {
                zRow.setBackground((n[0] % 2 == 0) ? hi : lo);
            }
            zRow.repaint();
        });
        tm.setInitialDelay(230);
        tm.start();
    }

    private static Color blend(Color a, Color b, float f) {
        return new Color(
                Math.round(a.getRed() * (1 - f) + b.getRed() * f),
                Math.round(a.getGreen() * (1 - f) + b.getGreen() * f),
                Math.round(a.getBlue() * (1 - f) + b.getBlue() * f));
    }

    private JComponent row(ChatEngine.Summary s) {
        boolean group = node.chat().group(s.conversation) != null;
        String title = titleFor(s.conversation, group);
        JPanel row = new JPanel(new BorderLayout(12, 0));
        row.setOpaque(true);
        row.setBackground(s.conversation.equals(mOpen) && !mShowList ? t.selected : t.card);
        row.setBorder(new EmptyBorder(11, 16, 11, 16));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 66));
        row.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
        row.add(k.avatar(s.conversation, title, 42), BorderLayout.WEST);

        JPanel mid = new JPanel();
        mid.setOpaque(false);
        mid.setLayout(new BoxLayout(mid, BoxLayout.Y_AXIS));
        JLabel name = new JLabel(title);
        Language.font(name, t.semibold(13.5f), name.getText());
        name.setForeground(t.text);
        name.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel last = Language.render(new JLabel(), () -> clip(s.lastMine
                ? Language.text("chat.youPrefix", "message", previewBody(s.lastBody)) : previewBody(s.lastBody), 42));
        Language.font(last, t.font(12f), last.getText());
        last.setForeground(t.subtext);
        last.setAlignmentX(Component.LEFT_ALIGNMENT);
        mid.add(name);
        mid.add(last);
        row.add(mid, BorderLayout.CENTER);

        JPanel right = new JPanel();
        right.setOpaque(false);
        right.setLayout(new BoxLayout(right, BoxLayout.Y_AXIS));
        JLabel time = Language.render(new JLabel(), () -> shortTime(s.lastTime));
        Language.font(time, t.font(10.5f));
        time.setForeground(t.subtext);
        time.setAlignmentX(Component.RIGHT_ALIGNMENT);
        right.add(time);
        if (s.unread > 0) {
            right.add(Box.createRigidArea(new Dimension(0, 4)));
            right.add(unreadBadge(s.unread));
        }
        row.add(right, BorderLayout.EAST);

        final String rowTitle = title;
        row.addMouseListener(new MouseAdapter() {
            public void mouseClicked(MouseEvent e) {
                if (javax.swing.SwingUtilities.isLeftMouseButton(e)) open(s.conversation, group);
            }
            public void mousePressed(MouseEvent e) { if (e.isPopupTrigger()) rowMenu(s, rowTitle, e); }
            public void mouseReleased(MouseEvent e) { if (e.isPopupTrigger()) rowMenu(s, rowTitle, e); }
        });
        return row;
    }

    /** Right-click a conversation: mark read, or clear its history on this machine
     *  — the phone's ChatsPage long-press menu. */
    private void rowMenu(ChatEngine.Summary s, String zTitle, MouseEvent ev) {
        javax.swing.JPopupMenu m = new javax.swing.JPopupMenu();
        if (s.unread > 0) {
            javax.swing.JMenuItem read = Language.bind(new javax.swing.JMenuItem(), Language.msg("nativeChat.markRead"));
            read.addActionListener(a -> { node.chat().markRead(s.conversation); mLastSig = ""; refresh(); });
            m.add(read);
        }
        javax.swing.JMenuItem clear = Language.bind(new javax.swing.JMenuItem(), Language.msg("nativeChat.clearMessages"));
        clear.addActionListener(a -> confirmClear(s.conversation, zTitle));
        m.add(clear);
        m.show(ev.getComponent(), ev.getX(), ev.getY());
    }

    private void confirmClear(String zConv, String zTitle) {
        int r = javax.swing.JOptionPane.showConfirmDialog(this,
                Language.text("desktopChat.clearQuestion", "name", zTitle),
                Language.text("nativeChat.clearTitle"), javax.swing.JOptionPane.OK_CANCEL_OPTION,
                javax.swing.JOptionPane.WARNING_MESSAGE);
        if (r == javax.swing.JOptionPane.OK_OPTION) {
            node.chat().clearConversation(zConv);
            if (zConv.equals(mOpen)) mThreadSig = "";
            mLastSig = "";
            refresh();
        }
    }

    private JComponent unreadBadge(int n) {
        JLabel badge = new JLabel(String.valueOf(n), javax.swing.SwingConstants.CENTER);
        Language.font(badge, t.bold(10.5f));
        badge.setForeground(Color.WHITE);
        DKit.RoundPanel b = new DKit.RoundPanel(t.error, 999);
        b.setLayout(new BorderLayout());
        b.setBorder(new EmptyBorder(1, 6, 1, 6));
        b.add(badge);
        b.setAlignmentX(Component.RIGHT_ALIGNMENT);
        b.setMaximumSize(new Dimension(40, 18));
        return b;
    }

    /** Open a conversation from another tab (e.g. Contacts → Message). */
    public void openConversation(String conversation, boolean group) {
        open(conversation, group);
    }

    /** True when this exact conversation is open on screen (not the list). Used
     *  to suppress the inbound chirp for the thread you're already reading. */
    public boolean isViewing(String conversation) {
        return !mShowList && conversation != null && conversation.equals(mOpen);
    }

    /** Focus the conversation search field (top-bar magnifying glass). */
    public void focusSearch() {
        if (mSearch != null) {
            mSearch.requestFocusInWindow();
        }
    }

    private void open(String conversation, boolean group) {
        mOpen = conversation;
        mOpenGroup = group;
        mBoard = null;
        mReplyTo = null;
        setChatReply(null);
        mShowList = false;
        node.chat().markRead(conversation);
        Language.render(mThreadTitle, () -> titleFor(conversation, group));
        Language.render(mThreadSub, () -> group ? groupSub(conversation) : peerSub(conversation));
        mLastSig = "";
        mThreadSig = "";
        if (mNarrow) applyLayout();
        refresh();
        mInput.requestFocusInWindow();
    }

    private static final long CLUSTER_GAP_MS = 5 * 60 * 1000L;   // phone: 5-min clustering

    private void rebuildThread(List<ChatEngine.Entry> conv) {
        // Follow the bottom ONLY if you're already there; otherwise keep your
        // scroll position so a background refresh never yanks you out of history.
        javax.swing.JScrollBar vbar = mThreadScroll.getVerticalScrollBar();
        final boolean atBottom = vbar.getValue() + vbar.getVisibleAmount() >= vbar.getMaximum() - 48;
        final int keepVal = vbar.getValue();
        mThread.removeAll();
        String lastDay = null;
        for (int i = 0; i < conv.size(); i++) {
            ChatEngine.Entry e = conv.get(i);
            ChatEngine.Entry prev = i > 0 ? conv.get(i - 1) : null;
            ChatEngine.Entry next = i < conv.size() - 1 ? conv.get(i + 1) : null;

            // Date separator when the calendar day changes (Today / Yesterday / date).
            String day = dayKey(e.time);
            if (!day.equals(lastDay)) {
                mThread.add(dateSeparator(e.time));
                mThread.add(k.vgap(4));
                lastDay = day;
            }

            // iMessage-style clustering: same sender within 5 min on the same day.
            boolean first = prev == null || !sameCluster(prev, e);
            boolean last = next == null || !sameCluster(e, next);

            mThread.add(bubble(e, first, last));
            mThread.add(k.vgap(last ? 6 : 1));   // roomy between clusters, tight within
        }
        mThread.add(Box.createVerticalGlue());
        ChatDropSupport.installTree(mThread, () -> mOpen != null && (!mNarrow || !mShowList), this::dropFiles);
        mThread.revalidate();
        mThread.repaint();
        javax.swing.SwingUtilities.invokeLater(() -> {
            javax.swing.JScrollBar v = mThreadScroll.getVerticalScrollBar();
            v.setValue(atBottom ? v.getMaximum() : Math.min(keepVal, v.getMaximum()));
            updateScrollFab();
            applyScrollTo();   // honour a pending search jump once the thread exists
        });
    }

    /** Show the jump-to-latest FAB only when scrolled up away from the bottom. */
    private void updateScrollFab() {
        if (mScrollFab == null) return;
        javax.swing.JScrollBar v = mThreadScroll.getVerticalScrollBar();
        boolean atBottom = v.getValue() + v.getVisibleAmount() >= v.getMaximum() - 48;
        mScrollFab.setVisible(!atBottom && (mOpen != null || mBoard != null) && !mShowList);
    }

    private void jumpToLatest() {
        javax.swing.JScrollBar v = mThreadScroll.getVerticalScrollBar();
        v.setValue(v.getMaximum());
        updateScrollFab();
    }

    /**
     * The quoted message on top of a reply, as chat apps draw it: a bar, the author's name, then up to
     * three lines of the message being answered. At least 200px wide so a one-word reply still shows
     * what it answers. Clicking it jumps to the original when {@code jump} is given.
     */
    private JPanel quoteBlock(String name, String text, Color fg, Runnable jump) {
        final int bar = 3, pad = 8;
        JPanel quote = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(java.awt.Graphics g) {
                java.awt.Graphics2D g2 = (java.awt.Graphics2D) g.create();
                g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(DKit.alpha(fg, 34));
                g2.fillRoundRect(0, 0, getWidth(), getHeight(), 10, 10);
                g2.setColor(fg);
                g2.fillRect(0, 0, bar, getHeight());
                g2.dispose();
            }
        };
        quote.setOpaque(false);
        quote.setBorder(new EmptyBorder(4, bar + pad, 5, pad));
        quote.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel who = new JLabel(name);
        who.putClientProperty("html.disable", Boolean.TRUE);
        Language.font(who, t.semibold(11f), name);
        who.setForeground(fg);
        quote.add(who, BorderLayout.NORTH);
        int minInner = 200 - bar - 2 * pad;
        int maxInner = Math.max(minInner, bubbleMax() - 26 - bar - 2 * pad);
        if (!text.isEmpty()) {
            JTextArea body = new JTextArea(text);
            body.setEditable(false);
            body.setFocusable(false);
            body.setOpaque(false);
            body.setLineWrap(true);
            body.setWrapStyleWord(true);
            body.setBorder(null);
            Language.font(body, t.font(12f), text);
            body.setForeground(DKit.alpha(fg, 215));
            java.awt.FontMetrics fm = body.getFontMetrics(body.getFont());
            int width = Math.min(maxInner, Math.max(minInner, fm.stringWidth(text) + 2));
            body.setSize(width, Short.MAX_VALUE);
            int height = Math.min(body.getPreferredSize().height, 3 * fm.getHeight());
            body.setPreferredSize(new Dimension(width, height));
            quote.add(body, BorderLayout.CENTER);
        } else {
            quote.add(Box.createHorizontalStrut(minInner), BorderLayout.SOUTH);
        }
        if (jump != null) {
            quote.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
            java.awt.event.MouseAdapter click = new java.awt.event.MouseAdapter() {
                @Override public void mouseClicked(java.awt.event.MouseEvent event) { jump.run(); }
            };
            quote.addMouseListener(click);
            for (Component c : quote.getComponents()) c.addMouseListener(click);
        }
        Dimension preferred = quote.getPreferredSize();
        quote.setMaximumSize(new Dimension(Integer.MAX_VALUE, preferred.height));
        return quote;
    }

    private int bubbleMax() {
        return Math.max(180, (int) (mPaneWidth * 0.72));
    }

    private void updateBubbleWidths() {
        int max = bubbleMax();
        for (Component row : mThread.getComponents()) {
            if (row instanceof JPanel) {
                for (Component c : ((JPanel) row).getComponents()) {
                    if (c instanceof Bubble) {
                        fitBubble((Bubble) c, max);
                    }
                }
            }
        }
        ChatDropSupport.installTree(mThread, () -> mOpen != null && (!mNarrow || !mShowList), this::dropFiles);
        mThread.revalidate();
    }

    /** Measure wrapping text at the available width before BoxLayout sizes the row. */
    private void fitBubble(Bubble bubble, int maxWidth) {
        int textWidth = Math.max(40, maxWidth - bubble.getInsets().left - bubble.getInsets().right);
        for (Component child : bubble.getComponents()) {
            if (child instanceof JTextArea) {
                JTextArea text = (JTextArea) child;
                int natural = 1;
                for (String line : text.getText().split("\\n", -1)) {
                    natural = Math.max(natural, text.getFontMetrics(text.getFont()).stringWidth(line) + 2);
                }
                text.setSize(Math.min(textWidth, natural), Short.MAX_VALUE);
                text.setMinimumSize(new Dimension(1, 1));
            } else if (child instanceof javax.swing.JEditorPane) {
                child.setSize(textWidth, Short.MAX_VALUE);
            }
        }
        bubble.invalidate();
        Dimension preferred = bubble.getPreferredSize();
        bubble.setMinimumSize(new Dimension(1, preferred.height));
        bubble.setMaximumSize(new Dimension(Math.min(maxWidth, preferred.width), preferred.height));
    }

    /** Two messages cluster if same author, same day, within the 5-min window. */
    private static boolean sameCluster(ChatEngine.Entry a, ChatEngine.Entry b) {
        return a.mine == b.mine
                && a.sender.equals(b.sender)
                && dayKey(a.time).equals(dayKey(b.time))
                && Math.abs(b.time - a.time) <= CLUSTER_GAP_MS;
    }

    private static String dayKey(long ms) {
        return new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.ROOT).format(new java.util.Date(ms));
    }

    /** "Today" / "Yesterday" / weekday-in-the-last-week / "d MMM yyyy". */
    private static String dateLabel(long ms) {
        java.util.Calendar day = java.util.Calendar.getInstance();
        day.setTimeInMillis(ms);
        java.util.Calendar now = java.util.Calendar.getInstance();
        String key = dayKey(ms);
        if (key.equals(dayKey(now.getTimeInMillis()))) return Language.text("date.today");
        now.add(java.util.Calendar.DAY_OF_YEAR, -1);
        if (key.equals(dayKey(now.getTimeInMillis()))) return Language.text("date.yesterday");
        long ageDays = (System.currentTimeMillis() - ms) / (24L * 3600 * 1000);
        if (ageDays < 7) {
            return Language.date(ms, "EEEE");
        }
        return Language.date(ms, "zh-Hans".equals(Language.code()) ? "yyyy年M月d日" : "d MMM yyyy");
    }

    /** Centered date pill, phone-style. */
    private JComponent dateSeparator(long ms) {
        JPanel line = new JPanel();
        line.setOpaque(false);
        line.setLayout(new BoxLayout(line, BoxLayout.X_AXIS));
        line.setAlignmentX(Component.LEFT_ALIGNMENT);
        DKit.RoundPanel pill = k.round(t.input, 12);
        pill.setLayout(new BoxLayout(pill, BoxLayout.X_AXIS));
        pill.setBorder(new EmptyBorder(3, 12, 3, 12));
        JLabel lbl = Language.render(new JLabel(), () -> dateLabel(ms));
        Language.font(lbl, t.font(10.5f));
        lbl.setForeground(t.subtext);
        pill.add(lbl);
        pill.setMaximumSize(pill.getPreferredSize());
        line.add(Box.createHorizontalGlue());
        line.add(pill);
        line.add(Box.createHorizontalGlue());
        return line;
    }

    /** A message bubble with independent corner radii, so the first bubble of a
     *  cluster can carry a small 3px "tail" corner exactly like the phone. */
    static final class Bubble extends JPanel {
        private final Color bg;
        private final int tl, tr, br, bl;

        Bubble(Color bg, int tl, int tr, int br, int bl) {
            this.bg = bg;
            this.tl = tl;
            this.tr = tr;
            this.br = br;
            this.bl = bl;
            setOpaque(false);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            java.awt.geom.Path2D.Float p = new java.awt.geom.Path2D.Float();
            p.moveTo(tl, 0);
            p.lineTo(w - tr, 0);
            p.quadTo(w, 0, w, tr);
            p.lineTo(w, h - br);
            p.quadTo(w, h, w - br, h);
            p.lineTo(bl, h);
            p.quadTo(0, h, 0, h - bl);
            p.lineTo(0, tl);
            p.quadTo(0, 0, tl, 0);
            p.closePath();
            g2.setColor(bg);
            g2.fill(p);
            g2.dispose();
            super.paintComponent(g);
        }
    }

    private JComponent bubble(ChatEngine.Entry e, boolean first, boolean last) {
        boolean mine = e.mine;
        boolean media = ChatMedia.isMedia(e.body) && !com.eurobuddha.maxima.core.chat.ChatFile.isFile(e.body);
        boolean pay = ChatPay.isPayment(e.body);

        JPanel line = new JPanel();
        line.setOpaque(false);
        line.setLayout(new BoxLayout(line, BoxLayout.X_AXIS));
        line.setAlignmentX(Component.LEFT_ALIGNMENT);

        Color fg = mine ? t.bubbleOutText : t.bubbleInText;
        // Phone geometry: 8px corners, a 3px "tail" on the first bubble of a
        // cluster (top-outer corner), payment cards a uniform 16px accent.
        Bubble b;
        if (pay) {
            b = new Bubble(t.accent, 16, 16, 16, 16);
            fg = t.onAccent;
        } else {
            Color bg = mine ? t.bubbleOut : t.bubbleIn;
            int R = 8, tail = 3;
            if (!first) {
                b = new Bubble(bg, R, R, R, R);
            } else if (mine) {
                b = new Bubble(bg, R, tail, R, R);   // tail top-right
            } else {
                b = new Bubble(bg, tail, R, R, R);   // tail top-left
            }
        }
        b.setLayout(new BoxLayout(b, BoxLayout.Y_AXIS));
        b.setBorder(new EmptyBorder(8, 13, 7, 13));

        if (mOpenGroup && !mine && first) {
            JLabel who = new JLabel(nameFor(e.sender));
            Language.font(who, t.semibold(11f), who.getText());
            who.setForeground(DKit.alpha(fg, 200));
            who.setAlignmentX(Component.LEFT_ALIGNMENT);
            b.add(who);
        }

        if (!e.replyTo.isEmpty()) {
            ChatEngine.Entry parent = node.chat().replyTarget(mOpen, e.replyTo);
            b.add(parent == null ? quoteBlock(Language.text("board.reply"), "", fg, null)
                    : quoteBlock(parent.mine ? Language.text("notification.you") : nameFor(parent.sender),
                    ChatEngine.replyPreview(parent.body), fg, () -> { mScrollToId = parent.id; applyScrollTo(); }));
            b.add(Box.createVerticalStrut(5));
        }

        if (media) {
            addMediaTo(b, e.body, e.id, fg);
        } else if (pay) {
            JLabel dir = Language.bind(new JLabel(), mine ? Language.msg("desktopChat.sentPayment") : Language.msg("desktopChat.receivedPayment"));
            Language.font(dir, t.font(11f), dir.getText());
            dir.setForeground(DKit.alpha(fg, 200));
            dir.setAlignmentX(Component.LEFT_ALIGNMENT);
            b.add(dir);
            JLabel body = new JLabel(ChatPay.amount(e.body) + " " + ChatPay.tokenName(e.body));
            Language.font(body, t.semibold(16f), body.getText());
            body.setForeground(fg);
            body.setAlignmentX(Component.LEFT_ALIGNMENT);
            b.add(body);
            String memo = ChatPay.memo(e.body);
            if (memo != null && !memo.isEmpty()) {
                JLabel mm = new JLabel(memo);
                Language.font(mm, t.font(12.5f), mm.getText());
                mm.setForeground(DKit.alpha(fg, 210));
                mm.setAlignmentX(Component.LEFT_ALIGNMENT);
                b.add(mm);
            }
            // RULE 1: the transaction id must be recoverable in FULL. Click the
            // card to copy the complete txid to the clipboard (never truncated).
            final String txid = ChatPay.txid(e.body);
            if (txid != null && !txid.isEmpty()) {
                b.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
                b.addMouseListener(new MouseAdapter() {
                    public void mouseClicked(MouseEvent ev) {
                        java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                                .setContents(new java.awt.datatransfer.StringSelection(txid), null);
                        info(Language.text("desktopChat.txCopied", "txid", txid));
                    }
                });
            }
        } else if (com.eurobuddha.maxima.core.chat.ChatFile.isFile(e.body)) {
            String filename = ChatMedia.caption(e.body);
            DKit.WrapText fileName = new DKit.WrapText(filename);
            Language.font(fileName, t.semibold(13f), filename);
            fileName.setForeground(fg);
            b.add(fileName);
            javax.swing.JButton file = Language.bind(new javax.swing.JButton(), Language.msg("desktopChat.transferAction"));
            file.setForeground(fg); file.setContentAreaFilled(false); file.setAlignmentX(Component.LEFT_ALIGNMENT);
            final String conversation = mOpen; final boolean isGroup = mOpenGroup;
            file.addActionListener(event -> PrivateFileDialog.showBody(this, node, e.body, conversation, isGroup));
            b.add(file);
        } else if (com.eurobuddha.maxima.core.chat.ChatContact.isCard(e.body)) {
            // A shared contact: who, their full address, one action.
            final String cname = com.eurobuddha.maxima.core.chat.ChatContact.name(e.body);
            final String caddr = com.eurobuddha.maxima.core.chat.ChatContact.address(e.body);
            JLabel head = Language.render(new JLabel(), () -> "👤 " + (cname.isEmpty() ? Language.text("contacts.unnamed") : cname));
            Language.font(head, t.semibold(14f), head.getText());
            head.setForeground(fg);
            head.setAlignmentX(Component.LEFT_ALIGNMENT);
            b.add(head);
            JLabel kind = Language.bind(new JLabel(), Language.msg("contacts.shared"));
            Language.font(kind, t.font(11f), kind.getText());
            kind.setForeground(DKit.alpha(fg, 200));
            kind.setAlignmentX(Component.LEFT_ALIGNMENT);
            b.add(kind);
            JTextArea addrA = new JTextArea(caddr);
            addrA.setFont(new java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 11));
            addrA.setForeground(DKit.alpha(fg, 220));
            addrA.setOpaque(false);
            addrA.setEditable(false);
            addrA.setLineWrap(true);
            addrA.setAlignmentX(Component.LEFT_ALIGNMENT);
            b.add(addrA);
            DKit.HoverButton add = k.ghostButton(Language.msg("contacts.add"));
            add.setAlignmentX(Component.LEFT_ALIGNMENT);
            add.onClick(() -> new Thread(() -> {
                com.eurobuddha.maxima.core.MaximaNode n = node.node();
                try { if (n != null) n.introduce(caddr, true); } catch (Exception ignored) { }
            }, "add-shared-contact").start());
            b.add(add);
        } else {
            b.add(linkedText(e.body, fg));
        }

        if (last) {   // phone: timestamp + ticks only on the last bubble of a cluster
            JLabel meta = Language.render(new JLabel(), () -> messageMeta(e));
            meta.setFont(new java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 10)
                    .deriveFont(10f * t.textPercent() / 100f));
            meta.setForeground(DKit.alpha(fg, 160));
            meta.setAlignmentX(Component.LEFT_ALIGNMENT);
            b.add(meta);
        }

        // Right-click a bubble for the message menu (copy / copy txid / open image / info).
        final ChatEngine.Entry fe = e;
        installMessageMenu(b, fe);

        fitBubble(b, bubbleMax());

        if (mine) {
            line.add(Box.createHorizontalGlue());
            line.add(b);
        } else {
            line.add(b);
            line.add(Box.createHorizontalGlue());
        }
        line.putClientProperty("entryId", e.id);   // for search scroll-to-bubble
        return line;
    }

    private String messageMeta(ChatEngine.Entry e) {
        if (e.mine) return time(e.time) + "  " + stateGlyph(e);
        if (e.arrived > 0 && e.arrived - e.time >= 60_000)
            return Language.text("desktopChat.lateDelivery", "sent", time(e.time), "arrived", time(e.arrived));
        return time(e.time);
    }

    private void installMessageMenu(Component component, ChatEngine.Entry entry) {
        component.addMouseListener(new MouseAdapter() {
            private void popup(MouseEvent event) {
                if (!event.isPopupTrigger()) return;
                String url = null;
                if (component instanceof javax.swing.JEditorPane) {
                    javax.swing.JEditorPane editor = (javax.swing.JEditorPane) component;
                    if (editor.getDocument() instanceof javax.swing.text.html.HTMLDocument) {
                        int at = editor.viewToModel2D(event.getPoint());
                        if (at >= 0) {
                            javax.swing.text.AttributeSet attrs = ((javax.swing.text.html.HTMLDocument) editor.getDocument())
                                    .getCharacterElement(at).getAttributes();
                            Object anchor = attrs.getAttribute(javax.swing.text.html.HTML.Tag.A);
                            if (anchor instanceof javax.swing.text.AttributeSet) {
                                Object href = ((javax.swing.text.AttributeSet) anchor).getAttribute(javax.swing.text.html.HTML.Attribute.HREF);
                                if (href != null) url = href.toString();
                            }
                        }
                    }
                }
                if (url != null) {
                    javax.swing.JPopupMenu menu = new javax.swing.JPopupMenu();
                    addLinkActions(menu, url);
                    menu.show(component, event.getX(), event.getY());
                } else showMessageMenu(component, entry, event.getX(), event.getY());
            }
            public void mousePressed(MouseEvent event) { popup(event); }
            public void mouseReleased(MouseEvent event) { popup(event); }
        });
        if (component instanceof java.awt.Container)
            for (Component child : ((java.awt.Container) component).getComponents()) installMessageMenu(child, entry);
    }

    private void addLinkActions(javax.swing.JComponent menu, String url) {
        javax.swing.JMenuItem open = Language.bind(new javax.swing.JMenuItem(), Language.msg("link.open"));
        open.addActionListener(a -> openLink(url)); menu.add(open);
        javax.swing.JMenuItem copy = Language.bind(new javax.swing.JMenuItem(), Language.msg("link.copy"));
        copy.addActionListener(a -> clip(url)); menu.add(copy);
        // Swing has no portable OS share sheet. Copying supplies the URL to any app.
        javax.swing.JMenuItem share = Language.bind(new javax.swing.JMenuItem(), Language.msg("link.copyToShare"));
        share.addActionListener(a -> { clip(url); info(Language.text("desktopChat.linkCopied")); });
        menu.add(share);
    }

    private void openLink(String url) {
        if (!url.regionMatches(true, 0, "http://", 0, 7) && !url.regionMatches(true, 0, "https://", 0, 8)) return;
        new Thread(() -> {
            try { java.awt.Desktop.getDesktop().browse(java.net.URI.create(url)); }
            catch (Exception ex) { javax.swing.SwingUtilities.invokeLater(() -> info(Language.text("desktopChat.browserFailed"))); }
        }, "chat-open-link").start();
    }

    private void showMessageMenu(Component anchor, ChatEngine.Entry e, int x, int y) {
        javax.swing.JPopupMenu m = new javax.swing.JPopupMenu();
        javax.swing.JMenuItem reply = Language.bind(new javax.swing.JMenuItem(), Language.msg("board.reply"));
        reply.addActionListener(event -> setChatReply(e));
        m.add(reply);
        boolean media = ChatMedia.isMedia(e.body);
        boolean pay = ChatPay.isPayment(e.body);
        boolean card = com.eurobuddha.maxima.core.chat.ChatContact.isCard(e.body);
        if (card) {
            javax.swing.JMenuItem ca = Language.bind(new javax.swing.JMenuItem(), Language.msg("chat.copyContact"));
            ca.addActionListener(a -> clip(com.eurobuddha.maxima.core.chat.ChatContact.address(e.body)));
            m.add(ca);
        }
        String text = media ? (ChatMedia.mime(e.body).startsWith("audio/") ? "" : ChatMedia.caption(e.body))
                : pay ? ChatPay.preview(e.body) : card ? "" : e.body;
        if (text != null && !text.isEmpty()) {
            javax.swing.JMenuItem copy = new javax.swing.JMenuItem(media ? Language.text("chat.copyCaption") : Language.text("chat.copyMessage"));
            copy.addActionListener(a -> clip(text)); m.add(copy);
            for (com.eurobuddha.maxima.core.chat.ChatLinks.Link link : com.eurobuddha.maxima.core.chat.ChatLinks.find(text)) {
                javax.swing.JMenu linkMenu = new javax.swing.JMenu(link.url);
                addLinkActions(linkMenu, link.url); m.add(linkMenu);
            }
        }
        if (pay) {
            String txid = ChatPay.txid(e.body);
            if (txid != null && !txid.isEmpty()) {
                javax.swing.JMenuItem ct = Language.bind(new javax.swing.JMenuItem(), Language.msg("desktopChat.copyTx"));
                ct.addActionListener(a -> { clip(txid); info(Language.text("desktopChat.txCopied", "txid", txid)); });
                m.add(ct);
            }
        }
        if (media) {
            String mime = ChatMedia.mime(e.body), ref = ChatMedia.ref(e.body);
            if (mime != null && mime.startsWith("image/") && ref != null) {
                javax.swing.JMenuItem open = Language.bind(new javax.swing.JMenuItem(), Language.msg("desktopChat.openImage"));
                open.addActionListener(a -> openImage(e.id));
                m.add(open);
            }
        }
        javax.swing.JMenuItem info = Language.bind(new javax.swing.JMenuItem(), Language.msg("desktopChat.info"));
        info.addActionListener(a -> showMessageInfo(e));
        m.add(info);
        m.show(anchor, x, y);
    }

    private void clip(String s) {
        java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                .setContents(new java.awt.datatransfer.StringSelection(s == null ? "" : s), null);
    }

    private void showMessageInfo(ChatEngine.Entry e) {
        StringBuilder sb = new StringBuilder();
        sb.append(Language.text("desktopChat.from", "name", e.mine ? Language.text("desktopChat.you") : nameFor(e.sender))).append('\n');
        sb.append(Language.text("desktopChat.sentAt", "time", fullDate(e.time))).append('\n');
        if (e.arrived > 0) sb.append(Language.text("desktopChat.arrivedAt", "time", fullDate(e.arrived))).append('\n');
        sb.append(Language.text("desktopChat.status", "state", stateText(e.state)));
        if (ChatPay.isPayment(e.body)) {
            sb.append('\n').append(Language.text("desktopChat.amount", "amount", ChatPay.amount(e.body), "token", ChatPay.tokenName(e.body)));
            sb.append('\n').append(Language.text("desktopChat.transaction", "txid", ChatPay.txid(e.body)));
        }
        info(sb.toString());
    }

    // ---- input bar (phone: attach + emoji + field + send FAB) ----

    private JComponent buildInputBar() {
        JPanel bar = new JPanel(new BorderLayout(8, 0));
        bar.setBackground(t.header);
        bar.setBorder(new EmptyBorder(9, 12, 11, 12));

        DKit.RoundPanel pill = new DKit.RoundPanel(t.input, 22);
        pill.setLayout(new BoxLayout(pill, BoxLayout.X_AXIS));
        pill.setBorder(new EmptyBorder(4, 10, 4, 8));

        Icons.Btn attach = new Icons.Btn(Icons.PLUS, t.subtext, null, 30, 19, 2f);
        Language.tooltip(attach, Language.msg("chat.attach"));
        attach.onClick(() -> showAttachMenu(attach));
        pill.add(attach);
        pill.add(Box.createRigidArea(new Dimension(2, 0)));
        Icons.Btn emoji = new Icons.Btn(Icons.SMILE, t.subtext, null, 30, 19, 1.6f);
        Language.tooltip(emoji, Language.msg("chat.emoji"));
        emoji.onClick(() -> showEmojiPicker(emoji));
        pill.add(emoji);
        pill.add(Box.createRigidArea(new Dimension(8, 0)));

        Language.font(mInput, t.font(13.5f));
        mInput.setForeground(t.text);
        mInput.setCaretColor(t.text);
        mInput.setOpaque(false);
        mInput.setBorder(new EmptyBorder(7, 0, 7, 0));
        JScrollPane inScroll = new JScrollPane(mInput,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        inScroll.setOpaque(false);
        inScroll.getViewport().setOpaque(false);
        inScroll.setBorder(null);
        inScroll.setMaximumSize(new Dimension(Integer.MAX_VALUE, 96));
        pill.add(inScroll);

        bar.add(pill, BorderLayout.CENTER);

        SendFab fab = new SendFab(t);
        Language.tooltip(fab, Language.msg("chat.send"));
        fab.onClick(this::sendCurrent);
        JPanel fabWrap = new JPanel(new BorderLayout());
        fabWrap.setOpaque(false);
        fabWrap.setBorder(new EmptyBorder(0, 8, 0, 0));
        fabWrap.add(fab, BorderLayout.CENTER);
        bar.add(fabWrap, BorderLayout.EAST);

        // Enter sends; Shift+Enter newline.
        mInput.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "send");
        mInput.getActionMap().put("send", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { sendCurrent(); }
        });
        mInput.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER,
                java.awt.event.InputEvent.SHIFT_DOWN_MASK), "newline");
        mInput.getActionMap().put("newline", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { if (!mComposing) mInput.replaceSelection("\n"); }
        });
        ImagePasteSupport.install(mInput, () -> mOpen != null && !mShowList,
                this::pasteImage);
        Language.tooltip(mInput, Language.msg("desktopChat.pasteHint"));
        for (String shortcut : new String[]{"control V", "meta V"}) {
            mConvPane.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
                    .put(KeyStroke.getKeyStroke(shortcut), "paste-image-or-text");
        }
        mConvPane.getActionMap().put("paste-image-or-text", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { mInput.paste(); }
        });
        JPanel composer = new JPanel(new BorderLayout());
        composer.setBackground(t.header);
        mReplyStrip = new JPanel(new BorderLayout(8, 0));
        mReplyStrip.setOpaque(false);
        mReplyStrip.setBorder(new EmptyBorder(6, 12, 0, 8));
        mReplyStrip.setVisible(false);
        composer.add(mReplyStrip, BorderLayout.NORTH);
        composer.add(bar, BorderLayout.CENTER);
        return composer;
    }

    /** Above the composer while replying: the message being answered, quoted, with an ✕ to cancel. */
    private void showReplyStrip(String name, String text, Runnable cancel) {
        mReplyStrip.removeAll();
        if (name != null) {
            mReplyStrip.add(quoteBlock(name, text, t.text, null), BorderLayout.CENTER);
            javax.swing.JButton x = new javax.swing.JButton("✕");
            x.setContentAreaFilled(false);
            x.setBorder(new EmptyBorder(4, 8, 4, 8));
            x.setForeground(t.subtext);
            x.setToolTipText(Language.text("board.cancelReply"));
            x.getAccessibleContext().setAccessibleName(Language.text("board.cancelReply"));
            x.addActionListener(event -> cancel.run());
            mReplyStrip.add(x, BorderLayout.EAST);
            mInput.requestFocusInWindow();
        }
        mReplyStrip.setVisible(name != null);
        mReplyStrip.revalidate();
        mReplyStrip.repaint();
    }

    private void setChatReply(ChatEngine.Entry entry) {
        mChatReplyTo = entry;
        showReplyStrip(entry == null ? null : entry.mine ? Language.text("notification.you") : nameFor(entry.sender),
                entry == null ? "" : ChatEngine.replyPreview(entry.body), () -> setChatReply(null));
    }

    void textSizeChanged(float ratio) {
        // Phone-width layout detaches one pane; it still needs the same update.
        if (mListPane.getParent() == null) Theme.resizeFonts(mListPane, ratio);
        if (mConvPane.getParent() == null) Theme.resizeFonts(mConvPane, ratio);
        mLastSig = "";
        mThreadSig = "";
        mSearchKey = "";
        refresh();
    }

    // Same six labelled categories as the phone's emoji panel.
    private static final String[][] EMOJI = {
        {"emoji.smileys", "😀 😂 🤣 😊 😇 😉 😍 🥰 😘 😜 🤪 🤔 🤐 😐 🙄 😬 😴 🥵 🥶 🤯 😳 🥺 😢 😭 😡 🤬 🤢 🥳 😎 🤓 🙈 🙉 🙊 💀 🤡 💩"},
        {"emoji.gestures", "👍 👎 👌 ✌️ 🤞 🤟 🤘 👊 ✊ 👏 🙌 👐 🤲 🤝 🙏 💪 ☝️ 👆 👇 👈 👉 🖐️ 🤙 👋"},
        {"emoji.hearts", "❤️ 🧡 💛 💚 💙 💜 🖤 🤍 🤎 💔 ❣️ 💕 💞 💓 💗 💖 💘 💝 💋 💌"},
        {"emoji.nature", "🐶 🐱 🐭 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐷 🐵 🐔 🐧 🦆 🦅 🦉 🦋 🐝 🐢 🐙 🐳 🐬 🌵 🌲 🌻 🌹 🍂 ☀️ 🌙 ⭐ 🌈 ⚡ 🔥 ❄️ 🌊"},
        {"emoji.food", "🍎 🍌 🍇 🍓 🍋 🥑 🍕 🍔 🍟 🌭 🌮 🍜 🍣 🍦 🍰 🍫 🍿 ☕ 🍺 🍷 🥂 🍵"},
        {"emoji.objects", "🎉 🎁 🎈 ⚽ 🏀 🎸 🎮 🎲 🚗 ✈️ 🚀 ⛵ 🏠 💡 🔑 💰 💎 ⏰ 📱 💻 🎧 📷 ✅ ❌ ❗ ❓ 💯 🎖️ 🏆 🚩"},
    };

    private void showEmojiPicker(JComponent anchor) {
        final javax.swing.JPopupMenu pop = new javax.swing.JPopupMenu();
        pop.setBackground(t.card);
        pop.setBorder(new EmptyBorder(6, 6, 6, 6));

        JPanel box = new JPanel();
        box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
        box.setBackground(t.card);
        for (String[] cat : EMOJI) {
            JLabel label = Language.bind(new JLabel(), Language.msg(cat[0]), text -> text.toUpperCase(Language.locale()));
            Language.font(label, t.semibold(10f));
            label.setForeground(t.subtext);
            label.setAlignmentX(Component.LEFT_ALIGNMENT);
            label.setBorder(new EmptyBorder(8, 4, 3, 0));
            box.add(label);
            JPanel grid = new JPanel(new java.awt.GridLayout(0, 8, 2, 2));
            grid.setBackground(t.card);
            grid.setAlignmentX(Component.LEFT_ALIGNMENT);
            for (String em : cat[1].split(" ")) {
                final String glyph = em;
                JLabel l = new JLabel(glyph, javax.swing.SwingConstants.CENTER);
                l.setFont(new java.awt.Font("Apple Color Emoji", java.awt.Font.PLAIN, 20));
                l.setPreferredSize(new Dimension(30, 30));
                l.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
                l.addMouseListener(new MouseAdapter() {
                    public void mouseClicked(MouseEvent e) {
                        // Insert at the cursor; the panel stays open (phone parity).
                        mInput.insert(glyph, mInput.getCaretPosition());
                        mInput.requestFocusInWindow();
                    }
                    public void mouseEntered(MouseEvent e) { l.setOpaque(true); l.setBackground(t.selected); l.repaint(); }
                    public void mouseExited(MouseEvent e) { l.setOpaque(false); l.repaint(); }
                });
                grid.add(l);
            }
            grid.setMaximumSize(new Dimension(Integer.MAX_VALUE, grid.getPreferredSize().height));
            box.add(grid);
        }
        JScrollPane sp = new JScrollPane(box,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.getViewport().setBackground(t.card);
        sp.setPreferredSize(new Dimension(300, 320));
        sp.getVerticalScrollBar().setUnitIncrement(16);
        pop.add(sp);
        pop.show(anchor, 0, -320 - 6);
    }

    private void sendCurrent() {
        if (mComposing) return;
        String txt = mInput.getText().trim();
        if (mBoard != null) { postToBoard(txt); return; }
        if (txt.isEmpty() || mOpen == null) return;
        final String conversation = mOpen;
        final boolean group = mOpenGroup;
        final String parent = mChatReplyTo == null ? "" : mChatReplyTo.id;
        mInput.setText("");
        setChatReply(null);
        new Thread(() -> {
            try {
                if (group) {
                    node.chat().sendGroup(conversation, txt, parent);
                } else {
                    Contact c = node.port().contact(conversation);
                    if (c != null) node.chat().send(c, txt, parent);
                }
            } catch (Exception e) {
                javax.swing.SwingUtilities.invokeLater(() -> {
                    if (conversation.equals(mOpen) && mInput.getText().isEmpty()) mInput.setText(txt);
                    info(Language.text("nativeChat.operationFailed", "error", e.getMessage()));
                });
            }
            javax.swing.SwingUtilities.invokeLater(() -> { mThreadSig = ""; refresh(); });
        }, "chat-send").start();
    }

    /** The new-chat FAB: pick a contact to open (or start) a conversation. */
    private void showNewChat() {
        List<Contact> cs = node.port().contacts();
        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBackground(t.card);
        JDialogRef ref = new JDialogRef();
        if (node.boards() != null) {   // boards need no contacts: a link is enough
            body.add(sheetRow(Language.msg("board.new"), () -> { if (ref.d != null) ref.d.dispose(); newBoard(); }));
            body.add(sheetRow(Language.msg("board.joinTitle"), () -> { if (ref.d != null) ref.d.dispose(); joinBoard(); }));
            JPanel sep = new JPanel();
            sep.setBackground(t.divider);
            sep.setMaximumSize(new Dimension(Integer.MAX_VALUE, 1));
            body.add(sep);
        }
        if (cs.isEmpty()) {
            body.add(k.sub(Language.msg("desktopChat.addContacts")));
        } else {
            // A group starts here too, exactly like the phone's overflow "New group".
            JPanel grp = new JPanel(new BorderLayout(12, 0));
            grp.setOpaque(false);
            grp.setBorder(new EmptyBorder(9, 8, 9, 8));
            grp.setMaximumSize(new Dimension(Integer.MAX_VALUE, 56));
            grp.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
            grp.add(new Icons.Btn(Icons.CONTACTS, t.accent, DKit.alpha(t.accent, 30), 38, 22, 1.8f),
                    BorderLayout.WEST);
            JLabel gl = Language.bind(new JLabel(), Language.msg("chat.newGroup"));
            Language.font(gl, t.semibold(13.5f), gl.getText());
            gl.setForeground(t.text);
            grp.add(gl, BorderLayout.CENTER);
            grp.addMouseListener(new MouseAdapter() {
                public void mouseClicked(MouseEvent e) {
                    if (ref.d != null) ref.d.dispose();
                    newGroup();
                }
            });
            body.add(grp);
            JPanel sep = new JPanel();
            sep.setBackground(t.divider);
            sep.setMaximumSize(new Dimension(Integer.MAX_VALUE, 1));
            body.add(sep);
            for (Contact c : cs) {
                String name = nameFor(c.publicKey);
                JPanel row = new JPanel(new BorderLayout(12, 0));
                row.setOpaque(false);
                row.setBorder(new EmptyBorder(9, 8, 9, 8));
                row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 56));
                row.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
                row.add(k.avatar(c.publicKey, name, 38), BorderLayout.WEST);
                JLabel nm = new JLabel(name);
                Language.font(nm, t.semibold(13.5f), nm.getText());
                nm.setForeground(t.text);
                row.add(nm, BorderLayout.CENTER);
                row.addMouseListener(new MouseAdapter() {
                    public void mouseClicked(MouseEvent e) {
                        if (ref.d != null) ref.d.dispose();
                        open(c.publicKey, false);
                    }
                });
                body.add(row);
            }
        }
        JScrollPane sp = new JScrollPane(body,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.getViewport().setBackground(t.card);
        JDialog d = new JDialog(javax.swing.SwingUtilities.getWindowAncestor(this),
                Language.text("chat.newChat"), java.awt.Dialog.ModalityType.MODELESS);
        Language.title(d, Language.msg("chat.newChat"));
        ref.d = d;
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setBackground(t.card);
        wrap.setBorder(new EmptyBorder(14, 14, 14, 14));
        wrap.add(sp, BorderLayout.CENTER);
        d.setContentPane(wrap);
        d.setSize(340, Math.min(520, 120 + (cs.size() + (node.boards() != null ? 2 : 0)) * 58));
        d.setLocationRelativeTo(this);
        d.setVisible(true);
    }

    private static final class JDialogRef { JDialog d; }

    /** One tappable line in the new-chat sheet (the phone's overflow items). */
    private JComponent sheetRow(CharSequence zLabel, Runnable zAction) {
        JPanel row = new JPanel(new BorderLayout(12, 0));
        row.setOpaque(false);
        row.setBorder(new EmptyBorder(9, 8, 9, 8));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 56));
        row.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
        row.add(new Icons.Btn(Icons.CONTACTS, t.accent, DKit.alpha(t.accent, 30), 38, 22, 1.8f), BorderLayout.WEST);
        JLabel l = Language.bind(new JLabel(), zLabel);
        Language.font(l, t.semibold(13.5f), l.getText());
        l.setForeground(t.text);
        row.add(l, BorderLayout.CENTER);
        row.addMouseListener(new MouseAdapter() {
            public void mouseClicked(MouseEvent e) { zAction.run(); }
        });
        return row;
    }

    /** Create a group — the phone's newGroup flow: pick members + name, then
     *  chat.createGroup fans the roster out (a network op, off the EDT). We are
     *  the sole admin. */
    private void newGroup() {
        List<Contact> cs = node.port().contacts();
        if (cs.isEmpty()) { info(Language.text("desktopChat.contactsFirst")); return; }

        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBackground(t.card);
        body.setBorder(new EmptyBorder(2, 2, 2, 2));

        final JTextField nameField = k.field(Language.msg("chat.groupName"));
        nameField.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(nameField);
        body.add(k.vgap(10));
        JLabel prompt = k.sub(Language.msg("nativeChat.pickMembers"));
        prompt.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(prompt);
        body.add(k.vgap(4));

        final java.util.List<javax.swing.JCheckBox> boxes = new java.util.ArrayList<>();
        for (Contact c : cs) {
            javax.swing.JCheckBox cb = new javax.swing.JCheckBox(nameFor(c.publicKey));
            cb.setOpaque(false);
            cb.setForeground(t.text);
            Language.font(cb, t.font(13f), cb.getText());
            cb.setAlignmentX(Component.LEFT_ALIGNMENT);
            cb.putClientProperty("pk", c.publicKey);
            boxes.add(cb);
            body.add(cb);
        }

        JScrollPane sp = new JScrollPane(body,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.getViewport().setBackground(t.card);

        final JDialog d = new JDialog(javax.swing.SwingUtilities.getWindowAncestor(this),
                Language.text("chat.newGroup"), java.awt.Dialog.ModalityType.APPLICATION_MODAL);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setBackground(t.card);
        wrap.setBorder(new EmptyBorder(14, 14, 14, 14));
        wrap.add(sp, BorderLayout.CENTER);

        JPanel buttons = new JPanel();
        buttons.setOpaque(false);
        buttons.setLayout(new BoxLayout(buttons, BoxLayout.X_AXIS));
        buttons.setBorder(new EmptyBorder(12, 0, 0, 0));
        DKit.HoverButton how = k.ghostButton(Language.msg("nativeChat.groupHelp"));
        how.onClick(() -> DesktopExplain.show(this, "groups", t));
        DKit.HoverButton cancel = k.ghostButton(Language.msg("common.cancel"));
        cancel.onClick(() -> d.dispose());
        DKit.HoverButton create = k.primaryButton(Language.msg("common.create"));
        create.onClick(() -> {
            java.util.List<String> members = new java.util.ArrayList<>();
            for (javax.swing.JCheckBox cb : boxes) {
                if (cb.isSelected()) members.add((String) cb.getClientProperty("pk"));
            }
            if (members.isEmpty()) { info(Language.text("desktopChat.pickPerson")); return; }
            String n = nameField.getText().trim();
            final String name = n.isEmpty() ? Language.text("chat.group") : n;
            d.dispose();
            new Thread(() -> {
                try {
                    com.eurobuddha.maxima.core.chat.Group g =
                            node.chat().createGroup(name, members);
                    javax.swing.SwingUtilities.invokeLater(() -> {
                        mLastSig = "";
                        refresh();
                        open(g.id, true);
                    });
                } catch (Exception ex) {
                    javax.swing.SwingUtilities.invokeLater(() ->
                            info(Language.text("desktopChat.createFailed", "error", Language.system(ex.getMessage()))));
                }
            }, "create-group").start();
        });
        buttons.add(Box.createHorizontalGlue());
        buttons.add(cancel);
        buttons.add(Box.createRigidArea(new Dimension(8, 0)));
        buttons.add(create);
        wrap.add(buttons, BorderLayout.SOUTH);

        d.setContentPane(wrap);
        d.setSize(360, Math.min(560, 200 + cs.size() * 30));
        d.setLocationRelativeTo(this);
        d.setVisible(true);
    }

    /** Tap the conversation title: group roster (+ Edit members for the admin),
     *  or a contact's full key + addresses — the phone's showInfo. */
    private void showConversationInfo() {
        if (mBoard != null) {
            if (mReplyTo != null) setReply(null); else showBoardInfo();
            return;
        }
        if (mOpen == null) return;
        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBackground(t.card);

        com.eurobuddha.maxima.core.chat.Group g = node.chat().group(mOpen);
        boolean iAmAdmin = false;
        if (g != null) {
            String me = node.port().publicKeyHex();
            iAmAdmin = g.isAdmin(me);
            JLabel h = k.sub(Language.msg("desktopChat.members"));
            h.setAlignmentX(Component.LEFT_ALIGNMENT);
            body.add(h);
            body.add(k.vgap(4));
            for (String m : g.members()) {
                CharSequence label = g.isAdmin(m) ? Language.msg("desktopChat.adminName", "name", nameFor(m)) : nameFor(m);
                // RULE 1: the member's full public key is one click away (copyField).
                body.add(k.copyField(label, m, false));
                body.add(k.vgap(6));
            }
            body.add(k.vgap(4));
            JLabel note = k.sub(Language.msg("desktopChat.groupHelp"));
            note.setAlignmentX(Component.LEFT_ALIGNMENT);
            body.add(note);
        } else {
            Contact c = node.port().contact(mOpen);
            if (c == null) {
                body.add(k.sub(Language.msg("desktopChat.notContact")));
            } else {
                JLabel nm = new JLabel(c.name == null ? Language.text("notification.contact") : c.name);
                Language.font(nm, t.semibold(15f), nm.getText());
                nm.setForeground(t.text);
                nm.setAlignmentX(Component.LEFT_ALIGNMENT);
                body.add(nm);
                body.add(k.vgap(8));
                body.add(k.copyField(Language.msg("desktop.publicKey"), c.publicKey, false));
                if (c.addresses != null) {
                    int i = 0;
                    for (String a : c.addresses) {
                        if (a == null || a.isEmpty()) continue;
                        body.add(k.vgap(6));
                        body.add(k.copyField(Language.msg("nativeContacts.hostNumber", "number", ++i), a, false));
                    }
                }
            }
        }

        JScrollPane sp = new JScrollPane(body,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.getViewport().setBackground(t.card);

        final JDialog d = new JDialog(javax.swing.SwingUtilities.getWindowAncestor(this),
                titleFor(mOpen, g != null), java.awt.Dialog.ModalityType.APPLICATION_MODAL);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setBackground(t.card);
        wrap.setBorder(new EmptyBorder(14, 14, 14, 14));
        wrap.add(sp, BorderLayout.CENTER);
        if (iAmAdmin) {
            final com.eurobuddha.maxima.core.chat.Group fg = g;
            JPanel bar = new JPanel();
            bar.setOpaque(false);
            bar.setLayout(new BoxLayout(bar, BoxLayout.X_AXIS));
            bar.setBorder(new EmptyBorder(12, 0, 0, 0));
            DKit.HoverButton edit = k.primaryButton(Language.msg("desktopChat.editMembers"));
            edit.onClick(() -> { d.dispose(); editMembers(fg); });
            bar.add(Box.createHorizontalGlue());
            bar.add(edit);
            wrap.add(bar, BorderLayout.SOUTH);
        }
        d.setContentPane(wrap);
        d.setSize(400, 460);
        d.setLocationRelativeTo(this);
        d.setVisible(true);
    }

    /** Admin-only: add/remove members, then fan the updated roster out. */
    private void editMembers(final com.eurobuddha.maxima.core.chat.Group zGroup) {
        List<Contact> cs = node.port().contacts();
        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBackground(t.card);
        final java.util.List<javax.swing.JCheckBox> boxes = new java.util.ArrayList<>();
        for (Contact c : cs) {
            javax.swing.JCheckBox cb = new javax.swing.JCheckBox(nameFor(c.publicKey));
            cb.setOpaque(false);
            cb.setForeground(t.text);
            Language.font(cb, t.font(13f), cb.getText());
            cb.setSelected(zGroup.isMember(c.publicKey));
            cb.setAlignmentX(Component.LEFT_ALIGNMENT);
            cb.putClientProperty("pk", c.publicKey);
            boxes.add(cb);
            body.add(cb);
        }
        JScrollPane sp = new JScrollPane(body,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.getViewport().setBackground(t.card);

        final JDialog d = new JDialog(javax.swing.SwingUtilities.getWindowAncestor(this),
                Language.text("desktopChat.members"), java.awt.Dialog.ModalityType.APPLICATION_MODAL);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setBackground(t.card);
        wrap.setBorder(new EmptyBorder(14, 14, 14, 14));
        wrap.add(sp, BorderLayout.CENTER);
        JPanel bar = new JPanel();
        bar.setOpaque(false);
        bar.setLayout(new BoxLayout(bar, BoxLayout.X_AXIS));
        bar.setBorder(new EmptyBorder(12, 0, 0, 0));
        DKit.HoverButton cancel = k.ghostButton(Language.msg("common.cancel"));
        cancel.onClick(() -> d.dispose());
        DKit.HoverButton save = k.primaryButton(Language.msg("common.save"));
        save.onClick(() -> {
            for (javax.swing.JCheckBox cb : boxes) {
                String pk = (String) cb.getClientProperty("pk");
                if (cb.isSelected()) zGroup.addMember(pk); else zGroup.removeMember(pk);
            }
            zGroup.addAdmin(node.port().publicKeyHex());   // we stay in, and stay admin
            d.dispose();
            new Thread(() -> {
                try {
                    node.chat().updateGroup(zGroup);
                    javax.swing.SwingUtilities.invokeLater(() -> { mThreadSig = ""; refresh(); });
                } catch (Exception ex) {
                    javax.swing.SwingUtilities.invokeLater(() -> info(Language.text("desktopChat.failed", "error", Language.system(ex.getMessage()))));
                }
            }, "update-group").start();
        });
        bar.add(Box.createHorizontalGlue());
        bar.add(cancel);
        bar.add(Box.createRigidArea(new Dimension(8, 0)));
        bar.add(save);
        wrap.add(bar, BorderLayout.SOUTH);
        d.setContentPane(wrap);
        d.setSize(360, Math.min(560, 160 + cs.size() * 30));
        d.setLocationRelativeTo(this);
        d.setVisible(true);
    }

    private javax.swing.JComponent linkedText(String text, Color fg) {
        if (com.eurobuddha.maxima.core.chat.ChatLinks.find(text).isEmpty()) {
            DKit.WrapText body = new DKit.WrapText(text);
            Language.font(body, t.font(13.5f), text); body.setForeground(fg); body.setOpaque(false);
            body.setEditable(false); body.setFocusable(false);
            body.setLineWrap(true); body.setWrapStyleWord(true);
            body.setAlignmentX(Component.LEFT_ALIGNMENT);
            return body;
        }
        StringBuilder html = new StringBuilder();
        String colour = String.format("#%06x", fg.getRGB() & 0xffffff);
        String linkColour = fg.getRed() + fg.getGreen() + fg.getBlue() > 450 ? "#87ceff" : "#0058a6";
        int offset = 0;
        for (com.eurobuddha.maxima.core.chat.ChatLinks.Link link : com.eurobuddha.maxima.core.chat.ChatLinks.find(text)) {
            html.append(escHtml(text.substring(offset, link.start)));
            html.append("<a style='color:").append(linkColour).append("' href=\"").append(escHtml(link.url))
                    .append("\">").append(escHtml(text.substring(link.start, link.end))).append("</a>");
            offset = link.end;
        }
        html.append(escHtml(text.substring(offset)));
        javax.swing.JEditorPane view = new javax.swing.JEditorPane() {
            @Override public Dimension getMinimumSize() { return new Dimension(1, 1); }
            @Override public Dimension getPreferredSize() {
                int width = Math.max(40, getWidth());
                javax.swing.text.View root = getUI().getRootView(this);
                root.setSize(width, Integer.MAX_VALUE);
                return new Dimension(width, (int) Math.ceil(root.getPreferredSpan(javax.swing.text.View.Y_AXIS)));
            }
        };
        view.putClientProperty(javax.swing.JEditorPane.HONOR_DISPLAY_PROPERTIES, Boolean.TRUE);
        view.setContentType("text/html");
        Language.font(view, t.font(13.5f), text); view.setForeground(fg);
        view.setOpaque(false); view.setEditable(false); view.setBorder(null);
        view.setText("<html><body style='color:" + colour + ";margin:0'>"
                + html.toString().replace("\n", "<br>") + "</body></html>");
        view.setAlignmentX(Component.LEFT_ALIGNMENT);
        view.addHyperlinkListener(event -> {
            if (event.getEventType() != javax.swing.event.HyperlinkEvent.EventType.ACTIVATED) return;
            openLink(event.getDescription());
        });
        return view;
    }

    // ---- media ----

    private void addMediaTo(JPanel b, String body, String id, Color fg) {
        String caption = ChatMedia.caption(body);
        String mime = ChatMedia.mime(body);
        final String ref = ChatMedia.ref(body);
        if (mime != null && mime.startsWith("audio/") && ref != null) {
            addVoiceNoteTo(b, ref, mime, caption, fg);   // voice note: waveform + play
            return;
        }
        JLabel img = new JLabel();
        img.setAlignmentX(Component.LEFT_ALIGNMENT);
        javax.swing.ImageIcon cached = ref == null ? null : mMediaCache.get(ref);
        boolean isImage = mime != null && mime.startsWith("image/");
        if (isImage && ref != null) {
            // Click the thumbnail to open the full-screen viewer (phone parity).
            img.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
            img.addMouseListener(new MouseAdapter() {
                public void mouseClicked(MouseEvent ev) { openImage(id); }
            });
        }
        if (cached != null) {
            img.setIcon(cached);
        } else if (isImage) {
            Language.bind(img, Language.msg("desktopChat.loadingImage"));
            Language.font(img, t.font(12f));
            img.setForeground(DKit.alpha(fg, 170));
            fetchThumb(ref, img);
        } else {
            Language.render(img, () -> "📎 " + (mime == null ? Language.text("desktopChat.attachment") : mime));
            Language.font(img, t.font(12.5f));
            img.setForeground(fg);
        }
        b.add(img);
        if (caption != null && !caption.isEmpty()) {
            javax.swing.JComponent cap = linkedText(caption, fg);
            cap.setBorder(new EmptyBorder(5, 0, 0, 0));
            b.add(cap);
        }
    }

    private void fetchThumb(String ref, JLabel target) {
        if (ref == null || !ref.startsWith("mx1:")) return;
        new Thread(() -> {
            try {
                String json = new String(java.util.Base64.getUrlDecoder()
                        .decode(ref.substring(4)), java.nio.charset.StandardCharsets.UTF_8);
                MediaManifest mf = MediaManifest.decode(json);
                byte[] bytes = node.media().fetch(mf);
                java.awt.image.BufferedImage bi =
                        javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes));
                if (bi == null) return;
                int max = 260;
                int w = bi.getWidth(), h = bi.getHeight();
                double s = Math.min(1.0, (double) max / Math.max(w, h));
                java.awt.Image scaled = bi.getScaledInstance((int) (w * s), (int) (h * s),
                        java.awt.Image.SCALE_SMOOTH);
                javax.swing.ImageIcon icon = new javax.swing.ImageIcon(scaled);
                mMediaCache.put(ref, icon);
                javax.swing.SwingUtilities.invokeLater(() -> {
                    target.setText(null);
                    target.setIcon(icon);
                    target.revalidate();
                });
            } catch (Exception e) {
                javax.swing.SwingUtilities.invokeLater(() -> Language.bind(target, Language.msg("desktopChat.imageUnavailable")));
            }
        }, "media-fetch").start();
    }

    /** Reuse the conversation store and encrypted loader for every page, without loading all bitmaps. */
    private void openImage(String id) {
        if (mOpen == null && mBoard == null) return;
        java.util.List<com.eurobuddha.maxima.core.chat.ChatImages.Photo> photos = new java.util.ArrayList<>();
        if (mBoard != null) {
            for (com.eurobuddha.maxima.core.board.BoardEngine.Entry e : node.boards().posts(mBoard, 0)) {
                photos.add(new com.eurobuddha.maxima.core.chat.ChatImages.Photo(e.id, e.body(), e.ts));
            }
        } else {
            for (ChatEngine.Entry e : node.chat().conversation(mOpen)) {
                photos.add(new com.eurobuddha.maxima.core.chat.ChatImages.Photo(e.id, e.body, e.time));
            }
        }
        ImageViewer.open(javax.swing.SwingUtilities.getWindowAncestor(this),
                new com.eurobuddha.maxima.core.chat.ChatImages(photos, id), photo -> {
            String ref = ChatMedia.ref(photo.body);
            byte[] bytes;
            if (ref.startsWith("mx1:")) {
                String json = new String(java.util.Base64.getUrlDecoder()
                        .decode(ref.substring(4)), java.nio.charset.StandardCharsets.UTF_8);
                bytes = node.media().fetch(MediaManifest.decode(json));
            } else if (ref.startsWith("data:")) {
                int comma = ref.indexOf(',');
                if (comma < 0) throw new IllegalArgumentException("Invalid photo");
                bytes = java.util.Base64.getDecoder().decode(ref.substring(comma + 1));
            } else throw new IllegalArgumentException("Image unavailable");
            return javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes));
        });
    }

    /** Host window, so the chat's "Send payment" can use the ONE wallet instance. */
    public void setHost(MaximaWindow h) { mHost = h; }

    /** Attach sheet: Photo, and (1:1 only) Send payment — mirrors the phone. */
    private void showAttachMenu(Component anchor) {
        if (mBoard != null) {   // a board takes photos (shrunk here, published once) and nothing else yet
            javax.swing.JPopupMenu bm = new javax.swing.JPopupMenu();
            javax.swing.JMenuItem bphoto = Language.bind(new javax.swing.JMenuItem(), Language.msg("desktopChat.photoPick"));
            bphoto.addActionListener(e -> attachFile());
            bm.add(bphoto);
            bm.show(anchor, 0, -bm.getPreferredSize().height);
            return;
        }
        if (mOpen == null) return;
        javax.swing.JPopupMenu m = new javax.swing.JPopupMenu();
        javax.swing.JMenuItem photo = Language.bind(new javax.swing.JMenuItem(), Language.msg("desktopChat.photoPick"));
        photo.addActionListener(e -> attachFile());
        m.add(photo);
        javax.swing.JMenuItem privateFile = Language.bind(new javax.swing.JMenuItem(), Language.msg("files.privatePick"));
        privateFile.addActionListener(e -> PrivateFileDialog.choose(this, node, mOpen, mOpenGroup)); m.add(privateFile);
        javax.swing.JMenuItem transfers = Language.bind(new javax.swing.JMenuItem(), Language.msg("files.title"));
        transfers.addActionListener(e -> PrivateFileDialog.list(this, node)); m.add(transfers);
        javax.swing.JMenuItem voice = Language.bind(new javax.swing.JMenuItem(), Language.msg("desktopChat.voiceNote"));
        voice.addActionListener(e -> VoiceNotes.record(
                javax.swing.SwingUtilities.getWindowAncestor(this), t, this::sendVoice));
        m.add(voice);
        if (!mOpenGroup) {
            javax.swing.JMenuItem pay = Language.bind(new javax.swing.JMenuItem(), Language.msg("desktopChat.sendPayment"));
            pay.addActionListener(e -> showPaymentDialog());
            m.add(pay);
        }
        m.show(anchor, 0, -m.getPreferredSize().height);
    }

    /** In-chat MINIMA payment. Signs through the SINGLE wallet the Wallet screen
     *  owns (never a second instance — WOTS key-reuse hazard), then posts the
     *  payment bubble with the resulting txid. */
    private void showPaymentDialog() {
        if (mOpen == null || mOpenGroup) return;
        final Contact contact = node.port().contact(mOpen);
        final String addr = node.chat().walletAddress(mOpen);
        if (contact == null) { info(Language.text("desktopChat.knownContact")); return; }
        if (addr == null || addr.isEmpty() || addr.startsWith("Mx00")) {
            info(Language.text("desktopChat.noWalletAddress"));
            return;
        }
        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBackground(t.card);
        body.setBorder(new EmptyBorder(14, 14, 14, 14));
        JLabel to = Language.bind(new JLabel(), Language.msg("desktopChat.to", "name", nameFor(mOpen)));
        Language.font(to, t.semibold(13.5f), to.getText()); to.setForeground(t.text); to.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(to);
        body.add(Box.createVerticalStrut(10));
        javax.swing.JRadioButton usd = WalletPanel.currencyChoice(body);
        JTextField amt = k.field(Language.msg("wallet.amountHint"));
        amt.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42)); amt.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(amt); body.add(Box.createVerticalStrut(8));
        JTextField memo = k.field(Language.msg("desktopChat.noteHint"));
        memo.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42)); memo.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(memo); body.add(Box.createVerticalStrut(12));
        JLabel status = k.sub(" ");
        Language.font(status, t.font(12f)); status.setForeground(t.subtext); status.setAlignmentX(Component.LEFT_ALIGNMENT);
        DKit.HoverButton send = k.primaryButton(Language.msg("desktopChat.signSend"));
        send.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(send); body.add(Box.createVerticalStrut(6)); body.add(status);

        JDialog d = new JDialog(javax.swing.SwingUtilities.getWindowAncestor(this),
                Language.text("desktopChat.sendPayment"), java.awt.Dialog.ModalityType.MODELESS);
        Language.title(d, Language.msg("desktopChat.sendPayment"));
        JScrollPane scroll = new JScrollPane(new DKit.ScrollableColumn(body),
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(null); scroll.getViewport().setBackground(t.card);
        d.setContentPane(scroll);
        d.setSize(490, Math.min(java.awt.Toolkit.getDefaultToolkit().getScreenSize().height - 80, 300 * t.textPercent() / 100));
        d.setLocationRelativeTo(this);

        send.onClick(() -> {
            String a = amt.getText().trim();
            final org.minima.objects.base.MiniNumber amount;
            try { amount = new org.minima.objects.base.MiniNumber(a); }
            catch (Exception ex) { Language.bind(status, Language.msg("desktopChat.badAmount")); return; }
            if (!amount.isMore(org.minima.objects.base.MiniNumber.ZERO)) {
                Language.bind(status, Language.msg("desktopChat.positiveAmount")); return;
            }
            WalletPanel wallet = mHost == null ? null : mHost.wallet();
            if (wallet == null) { Language.bind(status, Language.msg("desktopChat.walletUnavailable")); return; }
            final String memoText = memo.getText().trim();
            final String tokenId = usd.isSelected() ? com.eurobuddha.wallet.TokenInputs.MXUSD_TOKENID : "0x00";
            final String tokenName = usd.isSelected() ? com.eurobuddha.wallet.TokenInputs.MXUSD_NAME : "MINIMA";
            send.setButtonEnabled(false);
            Language.bind(status, Language.msg("nativeFiles.preparing"));
            new Thread(() -> wallet.requestPayment(addr, amount, tokenId, new WalletPanel.PayResult() {
                public void onStatus(String s) {
                    javax.swing.SwingUtilities.invokeLater(() -> k.renderSub(status, () -> WalletPanel.systemText(s)));
                }
                public void onTxid(String txid) {
                    // This callback arrives on the EDT (publish delivers via invokeLater),
                    // so post the payment bubble — a Maxima NETWORK send — off the EDT,
                    // then marshal only the UI refresh back.
                    new Thread(() -> {
                        try { node.chat().sendPayment(contact, amount.toString(), tokenId,
                                tokenName, memoText, txid); } catch (Exception ignored) { }
                        javax.swing.SwingUtilities.invokeLater(() -> {
                            mThreadSig = ""; refresh(); d.dispose();
                        });
                    }, "chat-pay-bubble").start();
                }
                public void onError(String e) {
                    javax.swing.SwingUtilities.invokeLater(() -> {
                        k.renderSub(status, () -> e == null ? Language.text("desktopChat.sendFailed") : WalletPanel.systemText(e));
                        send.setButtonEnabled(true);
                    });
                }
            }), "chat-pay").start();
        });
        d.setVisible(true);
    }

    private void info(String msg) {
        javax.swing.JOptionPane.showMessageDialog(this, msg);
    }

    /** Send a recorded voice note (WAV) with its "M:SS|hex" waveform caption. */
    private void sendVoice(byte[] wav, String caption) {
        if (mOpen == null) return;
        final String conv = mOpen;
        final boolean group = mOpenGroup;
        new Thread(() -> {
            try {
                if (group) {
                    node.chat().sendGroupMedia(conv, wav, "audio/wav", caption);
                } else {
                    Contact c = node.port().contact(conv);
                    if (c != null) node.chat().sendMedia(c, wav, "audio/wav", caption);
                }
                javax.swing.SwingUtilities.invokeLater(() -> { mThreadSig = ""; refresh(); });
            } catch (Exception ex) {
                javax.swing.SwingUtilities.invokeLater(() ->
                        javax.swing.JOptionPane.showMessageDialog(this, Language.text("desktopChat.sendError", "error", Language.system(ex.getMessage()))));
            }
        }, "chat-voice").start();
    }

    /** Blocking fetch of the bytes behind a media ref (mx1: manifest or data:). */
    private byte[] fetchMediaBytes(String ref) throws Exception {
        if (ref.startsWith("mx1:")) {
            String json = new String(java.util.Base64.getUrlDecoder()
                    .decode(ref.substring(4)), java.nio.charset.StandardCharsets.UTF_8);
            return node.media().fetch(MediaManifest.decode(json));
        }
        if (ref.startsWith("data:")) {
            int comma = ref.indexOf(',');
            return java.util.Base64.getDecoder().decode(ref.substring(comma + 1));
        }
        throw new IllegalArgumentException("unknown ref");
    }

    /** A voice-note bubble: play/stop control + waveform + duration (phone shape). */
    private void addVoiceNoteTo(JPanel b, String ref, String mime, String caption, Color fg) {
        String[] parts = Waveform.splitCaption(caption);
        int[] levels = Waveform.decode(parts[1]);
        if (levels == null) levels = new int[Waveform.BAR_COUNT];
        JPanel row = new JPanel();
        row.setOpaque(false);
        row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
        row.setAlignmentX(Component.LEFT_ALIGNMENT);

        final Waveform.Bars bars = new Waveform.Bars(levels, fg);
        bars.setPreferredSize(new Dimension(150, 26));
        bars.setMaximumSize(new Dimension(150, 26));

        final PlayButton play = new PlayButton(fg);
        Language.tooltip(play, Language.msg("media.play"));
        play.onToggle(playing -> {
            if (!playing) { VoiceNotes.stop(); return; }
            new Thread(() -> {
                try {
                    byte[] bytes = fetchMediaBytes(ref);
                    javax.swing.SwingUtilities.invokeLater(() -> {
                        boolean inline = VoiceNotes.play(bytes, mime, bars);
                        if (!inline) play.setPlaying(false);   // handed to the OS app
                    });
                } catch (Exception ex) {
                    javax.swing.SwingUtilities.invokeLater(() -> play.setPlaying(false));
                }
            }, "voice-fetch").start();
        });

        JLabel dur = new JLabel(parts[0].isEmpty() ? "0:00" : parts[0]);
        dur.setFont(new java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 11));
        dur.setForeground(DKit.alpha(fg, 190));

        row.add(play);
        row.add(Box.createRigidArea(new Dimension(8, 0)));
        row.add(bars);
        row.add(Box.createRigidArea(new Dimension(8, 0)));
        row.add(dur);
        b.add(row);
    }

    /** Minimal play/stop control (drawn triangle / square, no icon font). */
    private static final class PlayButton extends JComponent {
        private final Color ink;
        private boolean playing;
        private java.util.function.Consumer<Boolean> cb;

        PlayButton(Color ink) {
            this.ink = ink;
            setPreferredSize(new Dimension(30, 30));
            setMaximumSize(new Dimension(30, 30));
            setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                public void mouseClicked(MouseEvent e) {
                    setPlaying(!playing);
                    if (cb != null) cb.accept(playing);
                }
            });
        }

        void onToggle(java.util.function.Consumer<Boolean> c) { cb = c; }

        void setPlaying(boolean p) { playing = p; Language.tooltip(this, Language.msg(p ? "desktopChat.stop" : "media.play")); repaint(); }

        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            g2.setColor(DKit.alpha(ink, 40));
            g2.fillOval(1, 1, w - 2, h - 2);
            g2.setColor(ink);
            if (playing) {
                int bw = 3, bh = 10, gap = 4, x = (w - (bw * 2 + gap)) / 2, y = (h - bh) / 2;
                g2.fillRect(x, y, bw, bh);
                g2.fillRect(x + bw + gap, y, bw, bh);
            } else {
                java.awt.geom.Path2D.Float tri = new java.awt.geom.Path2D.Float();
                int cx = w / 2 + 1, cy = h / 2;
                tri.moveTo(cx - 4, cy - 6);
                tri.lineTo(cx + 6, cy);
                tri.lineTo(cx - 4, cy + 6);
                tri.closePath();
                g2.fill(tri);
            }
            g2.dispose();
        }
    }

    private void dropFiles(java.util.List<java.io.File> files) {
        final String conversation = mOpen;
        final boolean group = mOpenGroup;
        final String recipient = titleFor(conversation, group);
        // Finish the OS drag before opening a modal confirmation. Keep its recipient.
        javax.swing.SwingUtilities.invokeLater(() -> {
            if (!isDisplayable()) return;
            if (files.size() > 32) { attachmentError(new java.io.IOException(Language.text("share.invalid"))); return; }
            if (files.size() == 1 && files.get(0).isFile() && files.get(0).length() <= 32L * 1024 * 1024
                    && files.get(0).getName().toLowerCase(java.util.Locale.ROOT).matches(".*\\.(png|jpe?g|gif|bmp)")) {
                java.awt.datatransfer.Transferable image = new java.awt.datatransfer.Transferable() {
                    public java.awt.datatransfer.DataFlavor[] getTransferDataFlavors() { return new java.awt.datatransfer.DataFlavor[]{java.awt.datatransfer.DataFlavor.javaFileListFlavor}; }
                    public boolean isDataFlavorSupported(java.awt.datatransfer.DataFlavor f) { return java.awt.datatransfer.DataFlavor.javaFileListFlavor.equals(f); }
                    public Object getTransferData(java.awt.datatransfer.DataFlavor f) throws java.awt.datatransfer.UnsupportedFlavorException {
                        if (!isDataFlavorSupported(f)) throw new java.awt.datatransfer.UnsupportedFlavorException(f);
                        return files;
                    }
                };
                pasteImage(image, conversation, group);
                return;
            }
            StringBuilder names = new StringBuilder();
            for (java.io.File file : files) {
                if (!file.isFile() || !file.canRead() || file.length() > com.eurobuddha.maxima.core.chat.ChatFile.TRANSFER_MAX_BYTES) {
                    attachmentError(new java.io.IOException("Choose a local file up to 100 MB")); return;
                }
                names.append(file.getName()).append("\n");
            }
            JTextArea summary = new JTextArea(names.toString(), Math.min(10, files.size()), 36);
            summary.setEditable(false);
            if (javax.swing.JOptionPane.showOptionDialog(this, new JScrollPane(summary),
                    Language.text("share.to", "name", recipient), javax.swing.JOptionPane.OK_CANCEL_OPTION,
                    javax.swing.JOptionPane.PLAIN_MESSAGE, null,
                    new String[]{Language.text("chat.send"), Language.text("common.cancel")}, Language.text("chat.send")) != 0) return;
            PrivateFileDialog.sendAll(this, node, files, conversation, group);
        });
    }

    private void attachFile() {
        final String board = mBoard;
        if (mOpen == null && board == null) return;
        final String conversation = mOpen;
        final boolean group = mOpenGroup;
        javax.swing.JFileChooser fc = Language.fileChooser();
        fc.setDialogTitle(Language.text("desktopChat.photoTitle"));
        if (fc.showOpenDialog(this) != javax.swing.JFileChooser.APPROVE_OPTION) return;
        java.io.File f = fc.getSelectedFile();
        new Thread(() -> {
            try {
                byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
                String mime = java.nio.file.Files.probeContentType(f.toPath());
                if (mime == null) mime = "application/octet-stream";
                if (board != null) sendBoardAttachment(board, bytes, mime, "");
                else sendAttachment(conversation, group, bytes, mime, "");
            } catch (Exception ex) { attachmentError(ex); }
        }, "chat-attach").start();
    }

    /** A photo on a board: shrunk here (DesktopImagePrep), published ONCE to the media mesh,
     *  then one sealed post carries the ref for every member. Only images are accepted. */
    private void sendBoardAttachment(String board, byte[] bytes, String mime, String caption) throws Exception {
        if (!mime.startsWith("image/")) throw new IllegalArgumentException(Language.text("desktopChat.photoTitle"));
        DesktopImagePrep.Result prepared = DesktopImagePrep.prepare(bytes, mime);
        bytes = prepared.bytes;
        if (prepared.jpeg) mime = "image/jpeg";
        com.eurobuddha.maxima.core.board.BoardEngine.Entry re = mReplyTo;
        node.boards().postMedia(board, bytes, mime, caption, re == null ? "" : re.id);
        javax.swing.SwingUtilities.invokeLater(() -> { setReply(null); mThreadSig = ""; mLastSig = ""; refresh(); });
    }

    private void pasteImage(java.awt.datatransfer.Transferable contents) {
        // Capture the recipient on the EDT before decoding; switching chats must
        // never redirect an attachment to somebody else.
        final String conversation = mOpen;
        final boolean group = mOpenGroup;
        final String board = mBoard;
        if (mShowList) return;
        if (board != null) {
            com.eurobuddha.maxima.core.board.BoardEngine.Board b = node.boards() == null ? null : node.boards().board(board);
            if (b != null) pasteImage(contents, boardTitle(b), (png, mime, text) -> sendBoardAttachment(board, png, mime, text));
            return;
        }
        if (conversation == null) return;
        pasteImage(contents, conversation, group);
    }

    private interface MediaSink { void send(byte[] bytes, String mime, String caption) throws Exception; }

    private void pasteImage(java.awt.datatransfer.Transferable contents, String conversation, boolean group) {
        pasteImage(contents, titleFor(conversation, group), (png, mime, text) -> sendAttachment(conversation, group, png, mime, text));
    }

    private void pasteImage(java.awt.datatransfer.Transferable contents, String recipient, MediaSink sink) {
        new Thread(() -> {
            try {
                java.awt.image.BufferedImage image = ImagePasteSupport.readImage(contents);
                byte[] png = ImagePasteSupport.png(image);
                double scale = Math.min(1, Math.min(480d / image.getWidth(), 320d / image.getHeight()));
                javax.swing.ImageIcon icon = new javax.swing.ImageIcon(image.getScaledInstance(
                        Math.max(1, (int) (image.getWidth() * scale)),
                        Math.max(1, (int) (image.getHeight() * scale)), java.awt.Image.SCALE_SMOOTH));
                javax.swing.SwingUtilities.invokeLater(() -> {
                    if (!isDisplayable()) return;
                    JTextArea caption = new JTextArea(3, 28);
                    caption.setLineWrap(true); caption.setWrapStyleWord(true);
                    Language.font(caption, t.font(13.5f));
                    JPanel preview = new JPanel(new BorderLayout(0, 12));
                    preview.add(new JLabel(icon), BorderLayout.CENTER);
                    JPanel bottom = new JPanel(new BorderLayout(0, 4));
                    bottom.add(Language.bind(new JLabel(), Language.msg("desktopChat.caption")), BorderLayout.NORTH);
                    bottom.add(new JScrollPane(caption), BorderLayout.CENTER);
                    preview.add(bottom, BorderLayout.SOUTH);
                    int choice = javax.swing.JOptionPane.showOptionDialog(this, preview,
                            Language.text("desktopChat.imageTo", "name", recipient), javax.swing.JOptionPane.OK_CANCEL_OPTION,
                            javax.swing.JOptionPane.PLAIN_MESSAGE, null,
                            new String[]{Language.text("chat.send"), Language.text("common.cancel")}, Language.text("chat.send"));
                    if (choice != 0) return;
                    final String text = caption.getText();
                    new Thread(() -> {
                        try { sink.send(png, "image/png", text); }
                        catch (Exception ex) { attachmentError(ex); }
                    }, "chat-paste-send").start();
                });
            } catch (Exception ex) { attachmentError(ex); }
        }, "chat-paste-image").start();
    }

    /** Both file picking and clipboard images keep the existing media transport. */
    private void sendAttachment(String conversation, boolean group, byte[] bytes,
                                String mime, String caption) throws Exception {
        if (mime.startsWith("image/")) {
            DesktopImagePrep.Result prepared = DesktopImagePrep.prepare(bytes, mime);
            bytes = prepared.bytes;
            if (prepared.jpeg) mime = "image/jpeg";
        }
        if (group) node.chat().sendGroupMedia(conversation, bytes, mime, caption);
        else {
            Contact contact = node.port().contact(conversation);
            if (contact == null) throw new IllegalStateException("This contact is no longer available.");
            node.chat().sendMedia(contact, bytes, mime, caption);
        }
        javax.swing.SwingUtilities.invokeLater(() -> { mThreadSig = ""; refresh(); });
    }

    private void attachmentError(Exception ex) {
        javax.swing.SwingUtilities.invokeLater(() -> javax.swing.JOptionPane.showMessageDialog(
                this, Language.text("desktopChat.imageError", "error", Language.system(ex.getMessage())), Language.text("desktopChat.image"), javax.swing.JOptionPane.ERROR_MESSAGE));
    }

    // ---- helpers ----

    private String titleFor(String conversation, boolean group) {
        if (group) {
            com.eurobuddha.maxima.core.chat.Group g = node.chat().group(conversation);
            return g != null ? g.name : Language.text("chat.group");
        }
        return nameFor(conversation);
    }

    private String nameFor(String pubkey) {
        Contact c = node.port().contact(pubkey);
        if (c != null && c.name != null && !c.name.isEmpty() && !"noname".equals(c.name)) return c.name;
        return shortKey(pubkey);
    }

    private String peerSub(String pubkey) {
        Contact c = node.port().contact(pubkey);
        if (c == null) return Language.text("desktopChat.unknownContact");
        long ls = c.lastSeen;
        if (ls <= 0) return Language.text("nativeContacts.offline");
        long d = System.currentTimeMillis() - ls;
        return d < 30 * 60 * 1000L ? Language.text("presence.online") : Language.text("presence.lastSeen", "time", Language.relative(d));
    }

    private String groupSub(String id) {
        com.eurobuddha.maxima.core.chat.Group g = node.chat().group(id);
        return g == null ? "" : Language.text("chat.members", "count", g.size());
    }

    private static String previewBody(String body) {
        if (com.eurobuddha.maxima.core.chat.ChatFile.isFile(body))
            return Language.text("desktopChat.filePreview", "name", ChatMedia.caption(body));
        if (ChatMedia.isMedia(body)) {
            String mime = ChatMedia.mime(body);
            if (mime != null && mime.startsWith("audio/")) return Language.text("media.voice");
            if (mime != null && mime.startsWith("video/")) return Language.text("media.video");
            return Language.text("media.photo");
        }
        if (com.eurobuddha.maxima.core.chat.ChatContact.isCard(body)) {
            String name = com.eurobuddha.maxima.core.chat.ChatContact.name(body);
            return name.isEmpty() ? Language.text("media.unnamedContact") : Language.text("media.contact", "name", name);
        }
        if (ChatPay.isPayment(body)) return "💸 " + ChatPay.amount(body) + " " + ChatPay.tokenName(body);
        return body == null ? "" : body;
    }

    private String stateGlyph(ChatEngine.Entry e) {
        String st = e.state == null ? "" : e.state;
        if (st.contains("fail")) return "✗";                       // phone: ic_error ✗
        if (st.contains("read")) return "✓✓";
        if (st.contains("deliver") || !e.deliveredBy().isEmpty()) return "✓✓";
        if (st.contains("sent")) return "✓";
        return "⋯";                                                // sending (phone: ⋯)
    }

    private static String shortKey(String kk) {
        if (kk == null) return "?";
        return kk.length() > 12 ? kk.substring(0, 10) + "…" : kk;
    }

    private static String time(long ms) {
        return Language.date(ms, "HH:mm");
    }

    private static String shortTime(long ms) {
        if (ms <= 0) return "";
        long d = System.currentTimeMillis() - ms;
        if (d < 24 * 3600_000L) return time(ms);
        return Language.date(ms, "zh-Hans".equals(Language.code()) ? "M月d日" : "d MMM");
    }

    private static String fullDate(long ms) {
        return java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,
                java.text.DateFormat.MEDIUM, Language.locale()).format(new java.util.Date(ms));
    }

    private static String stateText(String state) {
        if (state == null) return "—";
        switch (state) {
            case "sent": return Language.text("desktopChat.stateSent");
            case "delivered": return Language.text("desktopChat.stateDelivered");
            case "read": return Language.text("desktopChat.stateRead");
            case "sending": return Language.text("desktopChat.stateSending");
            case "queued": return Language.text("desktopChat.stateQueued");
            case "failed": return Language.text("desktopChat.stateFailed");
            default: return state;
        }
    }

    private static String clip(String s, int n) {
        if (s == null) return "";
        return s.codePointCount(0, s.length()) > n ? s.substring(0, s.offsetByCodePoints(0, n - 1)) + "…" : s;
    }

    private static String escHtml(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\n", "<br>");
    }

    private JScrollPane scroll(JComponent c, Color bg) {
        JPanel holder = new JPanel(new BorderLayout());
        holder.setOpaque(false);
        holder.add(c, BorderLayout.NORTH);
        JScrollPane sp = new JScrollPane(holder,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.getViewport().setBackground(bg);
        sp.setBorder(null);
        sp.getVerticalScrollBar().setUnitIncrement(16);
        return sp;
    }

    // ---- small drawn buttons ----

    /** The circular accent send button with a paper-plane glyph. */
    private static final class SendFab extends JComponent {
        private final Theme theme;
        private boolean hover;
        private Runnable action;
        SendFab(Theme t) {
            theme = t;
            setPreferredSize(new Dimension(44, 44));
            setMaximumSize(new Dimension(44, 44));
            setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                public void mouseExited(MouseEvent e) { hover = false; repaint(); }
                public void mouseClicked(MouseEvent e) { if (action != null) action.run(); }
            });
        }
        SendFab onClick(Runnable r) { action = r; return this; }
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            Color c = hover ? DKit.mix(theme.accent, theme.mode == Theme.Mode.DARK ? Color.WHITE : Color.BLACK, 0.08f) : theme.accent;
            g2.setColor(c);
            g2.fillOval(2, 2, 40, 40);
            Icons.paint(g2, Icons.SEND, 12, 12, 20, theme.onAccent, 1.6f);
            g2.dispose();
        }
    }

    /** The floating new-chat FAB: an accent disc with a compose (plus) icon. */
    private static final class SendFabLike extends JComponent {
        private final Theme theme;
        private boolean hover;
        private Runnable action;
        SendFabLike(Theme t) {
            theme = t;
            setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                public void mouseExited(MouseEvent e) { hover = false; repaint(); }
                public void mouseClicked(MouseEvent e) { if (action != null) action.run(); }
            });
        }
        SendFabLike onClick(Runnable r) { action = r; return this; }
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            Color c = hover ? DKit.mix(theme.accent, theme.mode == Theme.Mode.DARK ? Color.WHITE : Color.BLACK, 0.08f) : theme.accent;
            int d = Math.min(getWidth(), getHeight());
            g2.setColor(DKit.alpha(Color.BLACK, 40));
            g2.fillOval(3, 5, d - 6, d - 6);
            g2.setColor(c);
            g2.fillOval(2, 2, d - 6, d - 6);
            Icons.paint(g2, Icons.PLUS, (d - 20) / 2 - 2, (d - 20) / 2 - 2, 20, theme.onAccent, 2.2f);
            g2.dispose();
        }
    }

    /** Jump-to-latest button: a small card disc with a down chevron. */
    private static final class DownFab extends JComponent {
        private final Theme theme;
        private Runnable action;
        DownFab(Theme t) {
            theme = t;
            setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                public void mouseClicked(MouseEvent e) { if (action != null) action.run(); }
            });
        }
        DownFab onClick(Runnable r) { action = r; return this; }
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int d = Math.min(getWidth(), getHeight());
            g2.setColor(DKit.alpha(Color.BLACK, 45));
            g2.fillOval(3, 5, d - 6, d - 6);
            g2.setColor(theme.card);
            g2.fillOval(2, 2, d - 6, d - 6);
            g2.setColor(theme.divider);
            g2.setStroke(new java.awt.BasicStroke(1f));
            g2.drawOval(2, 2, d - 7, d - 7);
            g2.setColor(theme.subtext);
            g2.setStroke(new java.awt.BasicStroke(2f, java.awt.BasicStroke.CAP_ROUND,
                    java.awt.BasicStroke.JOIN_ROUND));
            int cx = d / 2, cy = d / 2;
            g2.drawLine(cx - 5, cy - 2, cx, cy + 3);
            g2.drawLine(cx, cy + 3, cx + 5, cy - 2);
            g2.dispose();
        }
    }

    // ---- boards: post once, read by many (core/board/BoardEngine) ----

    private List<com.eurobuddha.maxima.core.board.BoardEngine.Board> boardRows() {
        List<com.eurobuddha.maxima.core.board.BoardEngine.Board> out = new java.util.ArrayList<>();
        com.eurobuddha.maxima.core.board.BoardEngine be = node.boards();
        if (be == null) return out;
        String q = mQuery.trim();
        for (com.eurobuddha.maxima.core.board.BoardEngine.Board b : be.boards()) {
            if (q.isEmpty() || com.eurobuddha.maxima.app.i18n.SearchText.indexOf(boardTitle(b), q) >= 0) out.add(b);
        }
        return out;
    }

    private String boardTitle(com.eurobuddha.maxima.core.board.BoardEngine.Board b) {
        return b.name.isEmpty() ? Language.text("board.untitled") : b.name;
    }

    private String boardSub(com.eurobuddha.maxima.core.board.BoardEngine.Board b) {
        if (b.joining) return Language.text("board.waiting");
        if (b.removed) return Language.text("board.removedYou");
        return Language.text(b.open ? "board.openMembers" : "board.inviteMembers", "count", b.memberCount());
    }

    private JComponent boardRow(com.eurobuddha.maxima.core.board.BoardEngine.Board b) {
        com.eurobuddha.maxima.core.board.BoardEngine be = node.boards();
        String title = boardTitle(b);
        JPanel row = new JPanel(new BorderLayout(12, 0));
        row.setOpaque(true);
        row.setBackground(b.id.equals(mBoard) && !mShowList ? t.selected : t.card);
        row.setBorder(new EmptyBorder(11, 16, 11, 16));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 66));
        row.setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR));
        row.add(k.avatar(b.id, title, 42), BorderLayout.WEST);

        JPanel mid = new JPanel();
        mid.setOpaque(false);
        mid.setLayout(new BoxLayout(mid, BoxLayout.Y_AXIS));
        JLabel name = new JLabel(title);
        Language.font(name, t.semibold(13.5f), name.getText());
        name.setForeground(t.text);
        name.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel last = Language.render(new JLabel(), () -> b.lastText.isEmpty() ? boardSub(b) : clip(previewBody(b.lastText), 42));
        Language.font(last, t.font(12f), last.getText());
        last.setForeground(t.subtext);
        last.setAlignmentX(Component.LEFT_ALIGNMENT);
        mid.add(name);
        mid.add(last);
        row.add(mid, BorderLayout.CENTER);

        JPanel right = new JPanel();
        right.setOpaque(false);
        right.setLayout(new BoxLayout(right, BoxLayout.Y_AXIS));
        JLabel time = Language.render(new JLabel(), () -> shortTime(b.lastActivity));
        Language.font(time, t.font(10.5f));
        time.setForeground(t.subtext);
        time.setAlignmentX(Component.RIGHT_ALIGNMENT);
        right.add(time);
        int unread = be.unread(b);
        if (unread > 0) {
            right.add(Box.createRigidArea(new Dimension(0, 4)));
            right.add(unreadBadge(unread));
        }
        row.add(right, BorderLayout.EAST);
        row.addMouseListener(new MouseAdapter() {
            public void mouseClicked(MouseEvent e) {
                if (javax.swing.SwingUtilities.isLeftMouseButton(e)) openBoard(b.id);
            }
        });
        return row;
    }

    /** Open a board in the conversation pane (also from a created/joined board). */
    public void openBoard(String zId) {
        com.eurobuddha.maxima.core.board.BoardEngine be = node.boards();
        if (be == null || be.board(zId) == null) return;
        mOpen = null;
        mOpenGroup = false;
        mBoard = zId;
        mReplyTo = null;
        setChatReply(null);
        mShowList = false;
        be.markRead(zId);
        Language.render(mThreadTitle, () -> boardTitle(be.board(zId)));
        Language.render(mThreadSub, () -> boardSub(be.board(zId)));
        mLastSig = "";
        mThreadSig = "";
        mBoardPulled = 0;
        if (mNarrow) applyLayout();
        refresh();
        mInput.requestFocusInWindow();
    }

    private void refreshBoard() {
        com.eurobuddha.maxima.core.board.BoardEngine be = node.boards();
        com.eurobuddha.maxima.core.board.BoardEngine.Board b = be == null ? null : be.board(mBoard);
        if (b == null) {   // left, or gone
            mBoard = null;
            mShowList = true;
            Language.bind(mThreadTitle, Language.msg("desktopChat.pickConversation"));
            mThreadSub.setText(" ");
            mThread.removeAll();
            mThread.revalidate();
            mThread.repaint();
            applyLayout();
            return;
        }
        // The screen-open board pulls faster than the 45 s heartbeat (phone: 8 s).
        long now = System.currentTimeMillis();
        if (now - mBoardPulled > 10_000) {
            mBoardPulled = now;
            be.tick();
        }
        List<com.eurobuddha.maxima.core.board.BoardEngine.Entry> posts = be.posts(mBoard, 500);
        StringBuilder ts = new StringBuilder("board|").append(b.epoch).append(b.joining).append(b.canPost()).append('|');
        for (com.eurobuddha.maxima.core.board.BoardEngine.Entry e : posts) ts.append(e.id).append('|');
        if (!ts.toString().equals(mThreadSig)) {
            mThreadSig = ts.toString();
            be.markRead(mBoard);
            rebuildBoardThread(b, posts);
        }
    }

    private void rebuildBoardThread(com.eurobuddha.maxima.core.board.BoardEngine.Board b,
                                    List<com.eurobuddha.maxima.core.board.BoardEngine.Entry> posts) {
        javax.swing.JScrollBar vbar = mThreadScroll.getVerticalScrollBar();
        final boolean atBottom = vbar.getValue() + vbar.getVisibleAmount() >= vbar.getMaximum() - 48;
        final int keepVal = vbar.getValue();
        mThread.removeAll();
        boolean can = b.canPost() && !b.joining;
        mInput.setEnabled(can);
        if (b.joining || posts.isEmpty()) {
            JLabel empty = Language.bind(new JLabel(), Language.msg(b.joining ? "board.waitingLong" : "board.noPosts"));
            Language.font(empty, t.font(13f), empty.getText());
            empty.setForeground(t.subtext);
            empty.setAlignmentX(Component.LEFT_ALIGNMENT);
            mThread.add(empty);
        }
        final String[] lastDay = {null};
        final String[] lastSender = {null};
        com.eurobuddha.maxima.core.board.BoardThreads.visit(posts, post -> post.id, post -> post.re, (post, parent) -> {
            String day = dayKey(post.ts);
            if (!day.equals(lastDay[0])) {
                mThread.add(dateSeparator(post.ts));
                mThread.add(k.vgap(4));
                lastDay[0] = day;
                lastSender[0] = null;
            }
            boolean first = parent != null || !post.from.equals(lastSender[0]);
            lastSender[0] = post.from;
            mThread.add(boardBubble(b, post, parent, first, can));
            mThread.add(k.vgap(6));
        });
        mThread.add(Box.createVerticalGlue());
        mThread.revalidate();
        mThread.repaint();
        javax.swing.SwingUtilities.invokeLater(() -> {
            javax.swing.JScrollBar v = mThreadScroll.getVerticalScrollBar();
            v.setValue(atBottom ? v.getMaximum() : Math.min(keepVal, v.getMaximum()));
            updateScrollFab();
        });
    }

    private JComponent boardBubble(com.eurobuddha.maxima.core.board.BoardEngine.Board b,
                                   com.eurobuddha.maxima.core.board.BoardEngine.Entry e,
                                   com.eurobuddha.maxima.core.board.BoardEngine.Entry parent,
                                   boolean first, boolean canReply) {
        boolean mine = e.mine;
        JPanel line = new JPanel();
        line.setOpaque(false);
        line.setLayout(new BoxLayout(line, BoxLayout.X_AXIS));
        line.setAlignmentX(Component.LEFT_ALIGNMENT);
        Color fg = mine ? t.bubbleOutText : t.bubbleInText;
        Color bg = mine ? t.bubbleOut : t.bubbleIn;
        int R = 8, tail = 3;
        Bubble bub = !first ? new Bubble(bg, R, R, R, R)
                : mine ? new Bubble(bg, R, tail, R, R) : new Bubble(bg, tail, R, R, R);
        bub.setLayout(new BoxLayout(bub, BoxLayout.Y_AXIS));
        bub.setBorder(new EmptyBorder(8, 13, 7, 13));
        if (!mine && first) {
            // RULE 1: an unnamed member shows as their full fingerprint, never shortened.
            JLabel who = new JLabel(b.nameOf(e.from));
            Language.font(who, t.semibold(11f), who.getText());
            who.setForeground(DKit.alpha(fg, 200));
            who.setAlignmentX(Component.LEFT_ALIGNMENT);
            bub.add(who);
        }
        if (!e.re.isEmpty()) {
            bub.add(parent == null ? quoteBlock(Language.text("board.reply"), "", fg, null)
                    : quoteBlock(parent.mine ? Language.text("notification.you") : b.nameOf(parent.from),
                    ChatEngine.replyPreview(parent.body()), fg, null));
            bub.add(Box.createVerticalStrut(5));
        }
        if (ChatMedia.isMedia(e.body())) addMediaTo(bub, e.body(), e.id, fg);
        else bub.add(linkedText(e.body(), fg));
        JLabel meta = Language.render(new JLabel(), () -> time(e.ts));
        meta.setFont(new java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 10)
                .deriveFont(10f * t.textPercent() / 100f));
        meta.setForeground(DKit.alpha(fg, 160));
        meta.setAlignmentX(Component.LEFT_ALIGNMENT);
        bub.add(meta);
        installBoardMenu(bub, e, canReply);
        fitBubble(bub, bubbleMax());
        if (mine) {
            line.add(Box.createHorizontalGlue());
            line.add(bub);
        } else {
            line.add(bub);
            line.add(Box.createHorizontalGlue());
        }
        return line;
    }

    /** Right-click a post: reply to it, copy it. */
    private void installBoardMenu(Component c, com.eurobuddha.maxima.core.board.BoardEngine.Entry e, boolean canReply) {
        c.addMouseListener(new MouseAdapter() {
            private void popup(MouseEvent ev) {
                if (!ev.isPopupTrigger()) return;
                javax.swing.JPopupMenu m = new javax.swing.JPopupMenu();
                if (canReply) {
                    javax.swing.JMenuItem reply = Language.bind(new javax.swing.JMenuItem(), Language.msg("board.reply"));
                    reply.addActionListener(a -> setReply(e));
                    m.add(reply);
                }
                javax.swing.JMenuItem copy = Language.bind(new javax.swing.JMenuItem(), Language.msg("chat.copyMessage"));
                copy.addActionListener(a -> clip(e.body()));
                m.add(copy);
                m.show(c, ev.getX(), ev.getY());
            }
            public void mousePressed(MouseEvent ev) { popup(ev); }
            public void mouseReleased(MouseEvent ev) { popup(ev); }
        });
        if (c instanceof java.awt.Container)
            for (Component child : ((java.awt.Container) c).getComponents()) installBoardMenu(child, e, canReply);
    }

    private void setReply(com.eurobuddha.maxima.core.board.BoardEngine.Entry zPost) {
        mReplyTo = zPost;
        com.eurobuddha.maxima.core.board.BoardEngine be = node.boards();
        com.eurobuddha.maxima.core.board.BoardEngine.Board b = be == null || mBoard == null ? null : be.board(mBoard);
        if (zPost == null || b == null) {
            showReplyStrip(null, "", null);
            return;
        }
        showReplyStrip(zPost.mine ? Language.text("notification.you") : b.nameOf(zPost.from),
                ChatEngine.replyPreview(zPost.body()), () -> setReply(null));
    }

    private void postToBoard(String zBody) {
        com.eurobuddha.maxima.core.board.BoardEngine be = node.boards();
        if (zBody.isEmpty() || be == null || mBoard == null) return;
        final String board = mBoard;
        final com.eurobuddha.maxima.core.board.BoardEngine.Entry parent = mReplyTo;
        mInput.setText("");
        setReply(null);
        new Thread(() -> {
            try {
                be.post(board, zBody, parent == null ? "" : parent.id);
                javax.swing.SwingUtilities.invokeLater(() -> { mThreadSig = ""; mLastSig = ""; refresh(); });
            } catch (Exception ex) {
                javax.swing.SwingUtilities.invokeLater(() -> {
                    if (!board.equals(mBoard)) return;
                    if (mInput.getText().isEmpty() && mReplyTo == null) {
                        mInput.setText(zBody);
                        setReply(parent);
                    }
                    info(Language.text("nativeChat.operationFailed", "error", Language.system(ex.getMessage())));
                });
            }
        }, "board-post").start();
    }

    /** Title tap on a board: members, knocks (admin), link, rename (admin), leave. */
    private void showBoardInfo() {
        final com.eurobuddha.maxima.core.board.BoardEngine be = node.boards();
        final com.eurobuddha.maxima.core.board.BoardEngine.Board b = be == null || mBoard == null ? null : be.board(mBoard);
        if (b == null) return;
        final String id = b.id;
        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBackground(t.card);
        JLabel sub = k.sub(boardSub(b));
        sub.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(sub);
        if (b.iAmAdmin()) {
            JLabel adm = k.sub(Language.msg("board.admin"));
            adm.setAlignmentX(Component.LEFT_ALIGNMENT);
            body.add(adm);
        }
        body.add(k.vgap(10));
        final JDialog d = new JDialog(javax.swing.SwingUtilities.getWindowAncestor(this),
                boardTitle(b), java.awt.Dialog.ModalityType.APPLICATION_MODAL);
        if (b.iAmAdmin()) {
            List<com.eurobuddha.maxima.core.board.BoardEngine.Knock> knocks = be.knocks(id);
            if (!knocks.isEmpty()) {
                JLabel h = k.sub(Language.msg("board.knocks"));
                h.setAlignmentX(Component.LEFT_ALIGNMENT);
                body.add(h);
                for (com.eurobuddha.maxima.core.board.BoardEngine.Knock kn : knocks) {
                    JPanel row = new JPanel(new BorderLayout(8, 0));
                    row.setOpaque(false);
                    row.setAlignmentX(Component.LEFT_ALIGNMENT);
                    row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
                    // RULE 1: an unnamed knocker shows as the full fingerprint.
                    JLabel who = new JLabel(kn.name.isEmpty() ? kn.fp : kn.name);
                    Language.font(who, t.font(13f), who.getText());
                    who.setForeground(t.text);
                    row.add(who, BorderLayout.CENTER);
                    DKit.HoverButton ok = k.primaryButton(Language.msg("board.approve"));
                    ok.onClick(() -> { d.dispose(); boardAct(() -> be.approve(id, kn.fp), "board.approved"); });
                    row.add(ok, BorderLayout.EAST);
                    body.add(row);
                }
                body.add(k.vgap(10));
            }
        }
        JLabel mh = k.sub(Language.msg("board.members"));
        mh.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(mh);
        java.util.List<String> fps = new java.util.ArrayList<>();
        for (com.eurobuddha.maxima.core.board.BoardEngine.Member m : be.members(id)) fps.add(m.fp);
        if (fps.isEmpty()) {
            JLabel q = k.sub(Language.msg("board.membersQuiet"));
            q.setAlignmentX(Component.LEFT_ALIGNMENT);
            body.add(q);
        }
        for (String fp : fps) {
            JPanel row = new JPanel(new BorderLayout(8, 0));
            row.setOpaque(false);
            row.setAlignmentX(Component.LEFT_ALIGNMENT);
            row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
            boolean me = fp.equals(b.myFingerprint());
            JLabel who = new JLabel(b.nameOf(fp) + (me ? " " + Language.text("chat.you") : ""));
            Language.font(who, t.font(13f), who.getText());
            who.setForeground(t.text);
            row.add(who, BorderLayout.CENTER);
            if (b.iAmAdmin() && !me && !b.open) {
                DKit.HoverButton rm = k.dangerButton(Language.msg("board.remove"));
                rm.onClick(() -> {
                    int r = javax.swing.JOptionPane.showConfirmDialog(d, Language.text("board.removeConfirm"),
                            Language.text("board.remove"), javax.swing.JOptionPane.OK_CANCEL_OPTION,
                            javax.swing.JOptionPane.WARNING_MESSAGE);
                    if (r == javax.swing.JOptionPane.OK_OPTION) { d.dispose(); boardAct(() -> be.remove(id, fp), "board.removed"); }
                });
                row.add(rm, BorderLayout.EAST);
            }
            body.add(row);
        }
        JScrollPane sp = new JScrollPane(body,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.getViewport().setBackground(t.card);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setBackground(t.card);
        wrap.setBorder(new EmptyBorder(14, 14, 14, 14));
        wrap.add(sp, BorderLayout.CENTER);
        JPanel bar = new JPanel();
        bar.setOpaque(false);
        bar.setLayout(new BoxLayout(bar, BoxLayout.X_AXIS));
        bar.setBorder(new EmptyBorder(12, 0, 0, 0));
        DKit.HoverButton leave = k.dangerButton(Language.msg("board.leave"));
        leave.onClick(() -> {
            int r = javax.swing.JOptionPane.showConfirmDialog(d, Language.text("board.leaveConfirm"),
                    Language.text("board.leave"), javax.swing.JOptionPane.OK_CANCEL_OPTION,
                    javax.swing.JOptionPane.WARNING_MESSAGE);
            if (r == javax.swing.JOptionPane.OK_OPTION) { d.dispose(); boardAct(() -> be.leave(id), "board.left"); }
        });
        bar.add(leave);
        bar.add(Box.createHorizontalGlue());
        if (b.iAmAdmin()) {
            DKit.HoverButton rename = k.ghostButton(Language.msg("board.name"));
            rename.onClick(() -> {
                String n = javax.swing.JOptionPane.showInputDialog(d, Language.text("board.name"), b.name);
                if (n != null && !n.trim().isEmpty()) { d.dispose(); boardAct(() -> be.rename(id, n.trim()), null); }
            });
            bar.add(rename);
            bar.add(Box.createRigidArea(new Dimension(8, 0)));
        }
        DKit.HoverButton link = k.primaryButton(Language.msg("board.link"));
        link.onClick(() -> { d.dispose(); showBoardLink(b); });
        bar.add(link);
        wrap.add(bar, BorderLayout.SOUTH);
        d.setContentPane(wrap);
        d.setSize(420, 460);
        d.setLocationRelativeTo(this);
        d.setVisible(true);
    }

    private interface BoardWork { void run() throws Exception; }

    /** A board operation off the EDT, then a refresh and an optional message. */
    private void boardAct(BoardWork zWork, String zOkKey) {
        new Thread(() -> {
            try {
                zWork.run();
                javax.swing.SwingUtilities.invokeLater(() -> {
                    mThreadSig = ""; mLastSig = "";
                    refresh();
                    if (zOkKey != null) info(Language.text(zOkKey));
                });
            } catch (Exception ex) {
                javax.swing.SwingUtilities.invokeLater(() ->
                        info(Language.text("nativeChat.operationFailed", "error", Language.system(ex.getMessage()))));
            }
        }, "board-act").start();
    }

    /** The link as QR + full text (RULE 1: the whole link, copy in one click). */
    private void showBoardLink(com.eurobuddha.maxima.core.board.BoardEngine.Board b) {
        final String link;
        try { link = node.boards().link(b.id); } catch (Exception ex) { info(Language.system(ex.getMessage())); return; }
        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBackground(t.card);
        JLabel help = k.sub(Language.msg(b.open ? "board.linkOpenHelp" : "board.linkInviteHelp"));
        help.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(help);
        body.add(k.vgap(10));
        java.awt.image.BufferedImage qr = DesktopQr.encode(link, 260, 0xFF000000, 0xFFFFFFFF);
        if (qr != null) {
            JLabel img = new JLabel(new javax.swing.ImageIcon(qr));
            img.setAlignmentX(Component.LEFT_ALIGNMENT);
            body.add(img);
            body.add(k.vgap(10));
        }
        // RULE 1: the whole link on screen, wrapped, never cut; Copy puts the whole of it on the clipboard.
        JTextArea linkText = new JTextArea(link);
        linkText.setFont(new java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 11));
        linkText.setForeground(t.text);
        linkText.setBackground(t.input);
        linkText.setBorder(new EmptyBorder(8, 10, 8, 10));
        linkText.setEditable(false);
        linkText.setLineWrap(true);
        linkText.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(linkText);
        final JDialog d = new JDialog(javax.swing.SwingUtilities.getWindowAncestor(this),
                boardTitle(b), java.awt.Dialog.ModalityType.MODELESS);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setBackground(t.card);
        wrap.setBorder(new EmptyBorder(14, 14, 14, 14));
        wrap.add(body, BorderLayout.CENTER);
        JPanel bar = new JPanel();
        bar.setOpaque(false);
        bar.setLayout(new BoxLayout(bar, BoxLayout.X_AXIS));
        bar.setBorder(new EmptyBorder(12, 0, 0, 0));
        DKit.HoverButton close = k.ghostButton(Language.msg("language.close"));
        close.onClick(d::dispose);
        DKit.HoverButton copy = k.primaryButton(Language.msg("board.copyLink"));
        copy.onClick(() -> { clip(link); info(Language.text("common.copied")); });
        bar.add(Box.createHorizontalGlue());
        bar.add(close);
        bar.add(Box.createRigidArea(new Dimension(8, 0)));
        bar.add(copy);
        wrap.add(bar, BorderLayout.SOUTH);
        d.setContentPane(wrap);
        d.setSize(380, 600);
        d.setLocationRelativeTo(this);
        d.setVisible(true);
    }

    /** New board: a name and open/invite-only, then the link to hand out. */
    private void newBoard() {
        final com.eurobuddha.maxima.core.board.BoardEngine be = node.boards();
        if (be == null) return;
        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBackground(t.card);
        JLabel help = k.sub(Language.msg("board.newHelp"));
        help.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(help);
        body.add(k.vgap(10));
        final JTextField nameField = k.field(Language.msg("board.name"));
        nameField.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(nameField);
        body.add(k.vgap(10));
        final javax.swing.JCheckBox open = Language.bind(new javax.swing.JCheckBox(), Language.msg("board.openLabel"));
        open.setOpaque(false);
        open.setForeground(t.text);
        Language.font(open, t.font(13f), open.getText());
        open.setSelected(true);
        open.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(open);
        JLabel openHelp = k.sub(Language.msg("board.openHelp"));
        openHelp.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(openHelp);
        final JDialog d = new JDialog(javax.swing.SwingUtilities.getWindowAncestor(this),
                Language.text("board.new"), java.awt.Dialog.ModalityType.APPLICATION_MODAL);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setBackground(t.card);
        wrap.setBorder(new EmptyBorder(14, 14, 14, 14));
        wrap.add(body, BorderLayout.CENTER);
        JPanel bar = new JPanel();
        bar.setOpaque(false);
        bar.setLayout(new BoxLayout(bar, BoxLayout.X_AXIS));
        bar.setBorder(new EmptyBorder(12, 0, 0, 0));
        DKit.HoverButton cancel = k.ghostButton(Language.msg("common.cancel"));
        cancel.onClick(d::dispose);
        DKit.HoverButton create = k.primaryButton(Language.msg("board.create"));
        create.onClick(() -> {
            final String n = nameField.getText().trim();
            if (n.isEmpty()) { info(Language.text("board.nameRequired")); return; }
            final boolean isOpen = open.isSelected();
            d.dispose();
            new Thread(() -> {
                try {
                    com.eurobuddha.maxima.core.board.BoardEngine.Board b = be.create(n, isOpen);
                    javax.swing.SwingUtilities.invokeLater(() -> { openBoard(b.id); showBoardLink(b); });
                } catch (Exception ex) {
                    javax.swing.SwingUtilities.invokeLater(() ->
                            info(Language.text("nativeChat.operationFailed", "error", Language.system(ex.getMessage()))));
                }
            }, "board-create").start();
        });
        bar.add(Box.createHorizontalGlue());
        bar.add(cancel);
        bar.add(Box.createRigidArea(new Dimension(8, 0)));
        bar.add(create);
        wrap.add(bar, BorderLayout.SOUTH);
        d.setContentPane(wrap);
        d.setSize(380, 300);
        d.setLocationRelativeTo(this);
        d.setVisible(true);
        nameField.requestFocusInWindow();
    }

    /** Join a board from a pasted link. */
    private void joinBoard() {
        if (node.boards() == null) return;
        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBackground(t.card);
        JLabel help = k.sub(Language.msg("board.joinHelp"));
        help.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(help);
        body.add(k.vgap(10));
        final JTextField linkField = k.field(com.eurobuddha.maxima.core.board.BoardLink.PREFIX + "…");
        linkField.setAlignmentX(Component.LEFT_ALIGNMENT);
        body.add(linkField);
        final JDialog d = new JDialog(javax.swing.SwingUtilities.getWindowAncestor(this),
                Language.text("board.joinTitle"), java.awt.Dialog.ModalityType.APPLICATION_MODAL);
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setBackground(t.card);
        wrap.setBorder(new EmptyBorder(14, 14, 14, 14));
        wrap.add(body, BorderLayout.CENTER);
        JPanel bar = new JPanel();
        bar.setOpaque(false);
        bar.setLayout(new BoxLayout(bar, BoxLayout.X_AXIS));
        bar.setBorder(new EmptyBorder(12, 0, 0, 0));
        DKit.HoverButton cancel = k.ghostButton(Language.msg("common.cancel"));
        cancel.onClick(d::dispose);
        DKit.HoverButton join = k.primaryButton(Language.msg("board.joinButton"));
        join.onClick(() -> { String s = linkField.getText(); d.dispose(); joinBoardLink(s); });
        bar.add(Box.createHorizontalGlue());
        bar.add(cancel);
        bar.add(Box.createRigidArea(new Dimension(8, 0)));
        bar.add(join);
        wrap.add(bar, BorderLayout.SOUTH);
        d.setContentPane(wrap);
        d.setSize(380, 240);
        d.setLocationRelativeTo(this);
        d.setVisible(true);
        linkField.requestFocusInWindow();
    }

    /** Join from link text; false when the text is not a board link (callers fall through). */
    public boolean joinBoardLink(String zText) {
        final com.eurobuddha.maxima.core.board.BoardEngine be = node.boards();
        if (be == null || !com.eurobuddha.maxima.core.board.BoardLink.isLink(zText)) {
            if (be != null) info(Language.text("board.invalidLink"));
            return false;
        }
        final String link = zText.trim();
        new Thread(() -> {
            try {
                com.eurobuddha.maxima.core.board.BoardEngine.Board b = be.join(link);
                javax.swing.SwingUtilities.invokeLater(() -> {
                    openBoard(b.id);
                    info(Language.text(b.joining ? "board.knocked" : "board.joined"));
                });
            } catch (Exception ex) {
                javax.swing.SwingUtilities.invokeLater(() ->
                        info(Language.text("nativeChat.operationFailed", "error", Language.system(ex.getMessage()))));
            }
        }, "board-join").start();
        return true;
    }
}
