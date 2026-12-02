package com.eurobuddha.maxima.desktop.ui;

import com.eurobuddha.maxima.core.chat.ChatEngine;
import com.eurobuddha.maxima.core.chat.Group;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;

import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;

/**
 * The desktop chat window — a faithful recreation of the phone shell: a top app
 * bar ("Maxima" + version + live status pill + theme toggle) and a fixed 5-tab
 * strip over the five pages, all painted from the shared {@link Theme}. No left
 * rail. The window reflows from full-screen down to ~360px; panels that care about
 * width implement {@link Responsive} and are told the content width on every resize
 * and tab switch. A 2-second heartbeat refreshes the visible tab, like the phone's
 * {@code MainActivity}.
 */
public final class MaximaWindow {

    /** The Parlons app icon, loaded once from the classpath (null if absent). */
    private static java.awt.image.BufferedImage sAppIcon;
    private static java.awt.image.BufferedImage appIcon() {
        if (sAppIcon == null) {
            try (java.io.InputStream in =
                         MaximaWindow.class.getResourceAsStream("/app-icon.png")) {
                if (in != null) sAppIcon = javax.imageio.ImageIO.read(in);
            } catch (Exception ignored) { }
        }
        return sAppIcon;
    }

    /** Window / taskbar icon (Windows + Linux read this; harmless on macOS). */
    private static void applyAppIcon(javax.swing.JFrame f) {
        java.awt.image.BufferedImage img = appIcon();
        if (img != null) f.setIconImage(img);
    }

    /** macOS Dock icon — JFrame.setIconImage is ignored there; use Taskbar. */
    private static void applyDockIcon() {
        java.awt.image.BufferedImage img = appIcon();
        if (img == null) return;
        try {
            if (java.awt.Taskbar.isTaskbarSupported()) {
                java.awt.Taskbar.getTaskbar().setIconImage(img);
            }
        } catch (Throwable ignored) { }
    }


    /** Every tab is a page that can repaint itself from current node state. */
    public interface Tab {
        String label();
        JComponent view();
        void refresh();
        default void languageChanged() { }
    }

    /** Panels that reflow implement this to receive the live content width. */
    public interface Responsive {
        void onWidth(int contentWidth);
    }

    private final JFrame mFrame;
    private final Theme t;
    private final DKit k;
    private final DesktopNode mNode;

    private final CardLayout mCards = new CardLayout();
    private final JPanel mContent = new JPanel(mCards);
    private final List<Tab> mTabs = new ArrayList<>();
    private TabStrip mStrip;
    private int mSelected = 0;

    private final Timer mBeat;
    private final Runnable mChangeHook;
    private ChatEngine.Listener mChatHook;
    private final Runnable mLanguageHook;

    private JLabel mStatusText;
    private StatusDot mStatusDot;

    // Version pill: "v1.5.130", or an inverted "Update <version>" pill when the feed has a newer build.
    private final com.eurobuddha.maxima.desktop.DesktopUpdater mUpdater = com.eurobuddha.maxima.desktop.DesktopUpdater.shared();
    private final Runnable mUpdateHook = () -> SwingUtilities.invokeLater(this::updateChanged);
    private SettingsPanel mSettings;
    private DKit.RoundPanel mVerPill;

    public MaximaWindow(DesktopNode zNode, Theme zTheme) {
        mNode = zNode;
        t = zTheme;
        k = new DKit(zTheme);

        mFrame = new JFrame("Parlons!");
        applyAppIcon(mFrame);
        mFrame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        mFrame.setMinimumSize(new Dimension(360, 560));   // phone-narrow floor
        mFrame.setSize(Integer.getInteger("maxima.w", 1040), Integer.getInteger("maxima.h", 720));
        mFrame.setLocationRelativeTo(null);
        // -Dmaxima.x/-Dmaxima.y position the window (dev/QA convenience).
        Integer px = Integer.getInteger("maxima.x", null), py = Integer.getInteger("maxima.y", null);
        if (px != null && py != null) {
            mFrame.setLocation(px, py);
        }

        applyDockIcon();

        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(t.bg);

        ChatsPanel chats = new ChatsPanel(mNode, t);
        chats.setHost(this);          // so the chat can borrow the single wallet
        mTabs.add(chats);
        mTabs.add(new ContactsPanel(mNode, t, this));
        mTabs.add(new WalletPanel(mNode, t));
        mTabs.add(new NetworkPanel(mNode, t));
        mSettings = new SettingsPanel(mNode, t, this);
        mTabs.add(mSettings);

        for (int i = 0; i < mTabs.size(); i++) {
            mContent.add(mTabs.get(i).view(), String.valueOf(i));
        }
        mContent.setBackground(t.bg);

        // Header block: app bar + tab strip, both on the header color.
        JPanel header = new JPanel();
        header.setLayout(new BoxLayout(header, BoxLayout.Y_AXIS));
        header.setBackground(t.header);
        header.add(buildAppBar());
        // Phone parity: FOUR visible tabs (Chats/Contacts/Wallet/Network).
        // Settings is the last panel (index 4) and is reached via the ⋮ overflow,
        // never shown as a tab — so the strip carries every tab but the last.
        CharSequence[] labels = {Language.msg("nav.chats"), Language.msg("nav.contacts"),
                Language.msg("nav.wallet"), Language.msg("nav.network")};
        mStrip = new TabStrip(labels, t, this::select);
        header.add(mStrip);

        root.add(header, BorderLayout.NORTH);
        root.add(mContent, BorderLayout.CENTER);
        mFrame.setContentPane(root);
        DesktopTextShortcuts.install(mFrame.getRootPane(), percent -> {
            int previous = t.textPercent();
            t.resizeText(root, percent == 0 ? 100 : previous + percent);
            if (t.textPercent() == previous) return;
            java.util.prefs.Preferences.userRoot().node(DesktopNode.PREFS)
                    .putInt("textPercent", t.textPercent());
            chats.textSizeChanged((float) t.textPercent() / previous);
            pushWidth();
        });

        // Responsive: tell the visible panel the content width on resize.
        mContent.addComponentListener(new ComponentAdapter() {
            public void componentResized(ComponentEvent e) { pushWidth(); }
        });

        // -Dmaxima.tab=N opens a given tab first (dev/QA convenience; default Chats).
        int start = 0;
        try { start = Math.max(0, Math.min(mTabs.size() - 1, Integer.getInteger("maxima.tab", 0))); }
        catch (Exception ignored) { }
        select(start);

        mBeat = new Timer(2000, e -> {
            try { mTabs.get(mSelected).refresh(); } catch (Exception ignored) { }
            refreshStatus();
        });
        mBeat.start();

        mChangeHook = () -> SwingUtilities.invokeLater(() -> {
            try { mTabs.get(mSelected).refresh(); } catch (Exception ignored) { }
            refreshStatus();
        });
        mNode.addChangeListener(mChangeHook);

        // Inbound "pssssst!" chirp — phone parity. Fires only for a message from
        // someone else that is NOT in the conversation you're currently reading
        // (and not while that thread is focused on screen). Gated by the
        // Message-sound preference inside Chirp. Stored so switchTheme() (which
        // disposes this window and builds a new one) can REMOVE it — otherwise
        // each theme toggle leaves another live listener bound to a dead window,
        // multiplying chirps/tray-flashes and pinning the old frames in memory.
        mChatHook = new ChatEngine.Listener() {
            public void onMessage(ChatEngine.Entry e) {
                if (e.mine) {
                    return;
                }
                String conv = e.isGroup() ? e.groupId : e.peer;
                boolean reading = (mTabs.get(0) instanceof ChatsPanel)
                        && ((ChatsPanel) mTabs.get(0)).isViewing(conv)
                        && mFrame.isFocused();
                if (!reading) {
                    Chirp.play();
                    SwingUtilities.invokeLater(MaximaWindow.this::flashTray);
                }
            }
            public void onStateChanged(ChatEngine.Entry e) { }
            public void onGroupChanged(Group g) { }
        };
        mNode.addChatListener(mChatHook);

        mLanguageHook = () -> {
            for (Tab tab : mTabs) tab.languageChanged();
            Language.refresh(root);
            for (java.awt.Window child : mFrame.getOwnedWindows()) Language.refresh(child);
            refreshStatus();
            pushWidth();
        };
        Language.addListener(mLanguageHook);
        mUpdater.addListener(mUpdateHook);
        mUpdater.start();   // once per process: first check ~8 s after launch, then every 6 h
        updateChanged();
        mFrame.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosed(java.awt.event.WindowEvent e) {
                Language.removeListener(mLanguageHook);
                mUpdater.removeListener(mUpdateHook);
            }
        });

        // Tier-0 telephony: receive call signals and decline gracefully so a
        // phone caller gets an instant "unavailable" instead of ringing out.
        new DesktopCalls(mNode, mFrame, t).attach();
    }

    /** Optional visual half of a notification: nudge the tray tooltip if a tray
     *  icon exists (windowed mode may have none — then this is a no-op). */
    private void flashTray() {
        try {
            java.awt.SystemTray tray = java.awt.SystemTray.isSupported()
                    ? java.awt.SystemTray.getSystemTray() : null;
            if (tray != null && tray.getTrayIcons().length > 0) {
                tray.getTrayIcons()[0].displayMessage(
                        "Parlons!", Language.text("desktop.newMessage"), java.awt.TrayIcon.MessageType.NONE);
            }
        } catch (Exception ignored) { }
    }

    public void show() { mFrame.setVisible(true); }
    public JFrame frame() { return mFrame; }
    public DesktopNode node() { return mNode; }

    // Engine flip (built-in ↔ classic): DesktopMain wires the actual rebuild.
    private Runnable mEngineRestart;
    public void setEngineRestart(Runnable r) { mEngineRestart = r; }
    public void restartEngine() { if (mEngineRestart != null) mEngineRestart.run(); }

    /** The single wallet-owning panel, so the chat can send a payment through the
     *  one wallet instance (never a second one — WOTS key-reuse hazard). */
    public WalletPanel wallet() {
        for (Tab tab : mTabs) {
            if (tab instanceof WalletPanel) return (WalletPanel) tab;
        }
        return null;
    }

    /** Switch to the Chats tab and open a conversation with a contact (from Contacts). */
    public void openChat(String pubkey) {
        select(0);
        Tab chats = mTabs.get(0);
        if (chats instanceof ChatsPanel) {
            ((ChatsPanel) chats).openConversation(pubkey, false);
        }
    }

    /** Rebuild the whole window under a new palette, preserving geometry; no reconnect. */
    public void switchTheme(Theme.Mode m) {
        mBeat.stop();
        mNode.removeChangeListener(mChangeHook);
        mNode.removeChatListener(mChatHook);   // else the old window's chirp listener leaks
        MaximaWindow w = new MaximaWindow(mNode, new Theme(m));
        w.frame().setBounds(mFrame.getBounds());
        w.frame().setExtendedState(mFrame.getExtendedState());
        w.show();
        mFrame.dispose();
    }

    // ---- app bar ----

    private JComponent buildAppBar() {
        JPanel bar = new JPanel();
        bar.setLayout(new BoxLayout(bar, BoxLayout.X_AXIS));
        bar.setBackground(t.header);
        bar.setBorder(new EmptyBorder(10, 16, 10, 10));
        bar.setAlignmentX(Component.LEFT_ALIGNMENT);

        // Two-line brand block, exactly like the phone: "Parlons" + version on the
        // first line, "Powered by Maxima" tiny below. Feels intentional, not heavy.
        JPanel brandCol = new JPanel();
        brandCol.setOpaque(false);
        brandCol.setLayout(new BoxLayout(brandCol, BoxLayout.Y_AXIS));
        brandCol.setAlignmentY(Component.CENTER_ALIGNMENT);

        JPanel line1 = new JPanel();
        line1.setOpaque(false);
        line1.setLayout(new BoxLayout(line1, BoxLayout.X_AXIS));
        line1.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel brand = new JLabel("Parlons!");
        Language.font(brand, t.extrabold(21f));
        brand.setForeground(t.onHeader);
        line1.add(brand);
        line1.add(javax.swing.Box.createRigidArea(new Dimension(4, 0)));
        mVerPill = new DKit.RoundPanel(DKit.alpha(t.onHeader, 0), 999);
        mVerPill.setLayout(new BoxLayout(mVerPill, BoxLayout.X_AXIS));
        mVerPill.setBorder(new EmptyBorder(2, 6, 2, 6));
        mVerPill.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (!mUpdater.current().available) return;
                select(4);
                mSettings.revealUpdates();
            }
        });
        line1.add(mVerPill);
        brandCol.add(line1);

        JLabel tagline = Language.bind(new JLabel(), Language.msg("common.powered"));
        Language.font(tagline, t.font(9f));
        tagline.setForeground(DKit.alpha(t.onHeader, 110));
        tagline.setAlignmentX(Component.LEFT_ALIGNMENT);
        tagline.setBorder(new EmptyBorder(1, 1, 0, 0));
        brandCol.add(tagline);

        brandCol.setMaximumSize(brandCol.getPreferredSize());
        bar.add(brandCol);

        bar.add(javax.swing.Box.createHorizontalGlue());

        // Live status pill (dot + text), like the phone header_pill.
        DKit.RoundPanel statusPill = new DKit.RoundPanel(DKit.alpha(t.onHeader, 28), 999);
        statusPill.setLayout(new BoxLayout(statusPill, BoxLayout.X_AXIS));
        statusPill.setBorder(new EmptyBorder(5, 10, 5, 11));
        mStatusDot = new StatusDot();
        statusPill.add(mStatusDot);
        statusPill.add(javax.swing.Box.createRigidArea(new Dimension(6, 0)));
        mStatusText = Language.bind(new JLabel(), Language.msg("connection.starting"));
        Language.font(mStatusText, t.medium(11f));
        mStatusText.setForeground(t.onHeader);
        statusPill.add(mStatusText);
        statusPill.setMaximumSize(statusPill.getPreferredSize());
        bar.add(statusPill);

        bar.add(javax.swing.Box.createRigidArea(new Dimension(8, 0)));

        // The phone's three top-bar action buttons, same order: theme, search, more.
        // Theme toggle (sun/moon) — light↔dark, persisted.
        Icons.Btn theme = new Icons.Btn(t.mode == Theme.Mode.DARK ? Icons.SUN : Icons.MOON,
                t.onHeader, DKit.alpha(t.onHeader, 24), 38, 20, 1.6f);
        Language.tooltip(theme, Language.msg("common.theme"));
        theme.onClick(() -> {
            Theme.Mode next = t.mode == Theme.Mode.DARK ? Theme.Mode.LIGHT : Theme.Mode.DARK;
            java.util.prefs.Preferences.userRoot().node("com/eurobuddha/maxima/desktop")
                    .put("appearance", next == Theme.Mode.DARK ? "dark" : "light");
            switchTheme(next);
        });
        bar.add(theme);

        // Search (magnifying glass) → jump to Chats and focus its search (phone: showTab(0)).
        Icons.Btn search = new Icons.Btn(Icons.SEARCH, t.onHeader, DKit.alpha(t.onHeader, 24), 38, 19, 1.9f);
        Language.tooltip(search, Language.msg("common.search"));
        search.onClick(() -> {
            select(0);
            Tab chats = mTabs.get(0);
            if (chats instanceof ChatsPanel) ((ChatsPanel) chats).focusSearch();
        });
        bar.add(search);

        // Overflow (three dots) → Settings (phone: showTab(4)).
        Icons.Btn more = new Icons.Btn(Icons.MORE, t.onHeader, DKit.alpha(t.onHeader, 24), 36, 18, 1.6f);
        Language.tooltip(more, Language.msg("nav.settings"));
        more.onClick(() -> select(4));
        bar.add(more);
        return bar;
    }

    /** Repaint the version pill and the Settings update card from the updater's status. */
    private void updateChanged() {
        if (mVerPill == null) return;
        com.eurobuddha.maxima.desktop.DesktopUpdater.Status s = mUpdater.current();
        JLabel text = new JLabel();   // fresh each time, so no stale tooltip binding survives a language switch
        if (s.available) {
            Language.bind(text, Language.msg("update.pill", "version", s.version));
            Language.font(text, t.semibold(10.5f), text.getText());
            text.setForeground(t.header);   // inverted on the header bar, so it reads as a button in both themes
            Language.tooltip(text, Language.msg("update.pillTip"));
            mVerPill.setFill(t.onHeader);
            mVerPill.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        } else {
            Language.bind(text, "v" + mUpdater.running());
            Language.font(text, t.font(10.5f), text.getText());
            text.setForeground(DKit.alpha(t.onHeader, 150));
            mVerPill.setFill(DKit.alpha(t.onHeader, 0));
            mVerPill.setCursor(Cursor.getDefaultCursor());
        }
        mVerPill.removeAll();
        mVerPill.add(text);
        // The brand column's max size was pinned to its preferred size; "Update 1.5.130" is wider than "v1.5.129".
        Component line = mVerPill.getParent(), brand = line == null ? null : line.getParent();
        if (brand instanceof JComponent) {
            ((JComponent) brand).setMaximumSize(null);
            ((JComponent) brand).setMaximumSize(brand.getPreferredSize());
            ((JComponent) brand).revalidate();
        }
        mVerPill.repaint();
        mSettings.updateChanged();
    }

    void select(int i) {
        mSelected = i;
        mCards.show(mContent, String.valueOf(i));
        if (mStrip != null) mStrip.setSelected(i);
        try { mTabs.get(i).refresh(); } catch (Exception ignored) { }
        pushWidth();
    }

    private void pushWidth() {
        int w = mContent.getWidth();
        if (w <= 0) return;
        Tab vis = mTabs.get(mSelected);
        if (vis instanceof Responsive) {
            ((Responsive) vis).onWidth(w);
        }
    }

    private void refreshStatus() {
        if (mStatusText == null) return;
        int hosts = 0;
        try { hosts = mNode.connectedCount(); } catch (Exception ignored) { }
        boolean ok = hosts > 0;
        Language.bind(mStatusText, ok ? Language.msg("nativeShell.hosts", "count", hosts) : Language.msg("connection.offline"));
        Component pill = mStatusText.getParent();
        pill.setMaximumSize(pill.getPreferredSize());
        mStatusDot.setColor(ok ? t.success : t.error);
    }

    // ---- widgets ----

    private final class StatusDot extends JComponent {
        private Color c = t.pending;
        StatusDot() { setPreferredSize(new Dimension(8, 8)); setMaximumSize(new Dimension(8, 8)); }
        void setColor(Color zc) { c = zc; repaint(); }
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(c);
            g2.fillOval(0, 0, 8, 8);
            g2.dispose();
        }
    }

    /** A round-hover icon button for the app bar. */
    static final class IconButton extends JLabel {
        private boolean hover;
        private Runnable action;
        private final Theme theme;
        IconButton(String glyph, Theme t) {
            super(glyph, javax.swing.SwingConstants.CENTER);
            theme = t;
            Language.font(this, t.medium(17f));
            setForeground(t.onHeader);
            setPreferredSize(new Dimension(38, 38));
            setMaximumSize(new Dimension(38, 38));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                public void mouseExited(MouseEvent e) { hover = false; repaint(); }
                public void mouseClicked(MouseEvent e) { if (action != null) action.run(); }
            });
        }
        IconButton onClick(Runnable r) { action = r; return this; }
        protected void paintComponent(Graphics g) {
            if (hover) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(DKit.alpha(theme.onHeader, 24));
                g2.fillOval(3, 3, getWidth() - 6, getHeight() - 6);
                g2.dispose();
            }
            super.paintComponent(g);
        }
    }

    /** The 5-tab strip: fixed tabs, underline indicator (not full width), on the header color. */
    static final class TabStrip extends JComponent {
        private final CharSequence[] labels;
        private int selected;
        private int hover = -1;
        private final Theme theme;
        private final java.util.function.IntConsumer onPick;

        TabStrip(CharSequence[] zLabels, Theme t, java.util.function.IntConsumer zOnPick) {
            labels = zLabels;
            theme = t;
            onPick = zOnPick;
            setPreferredSize(new Dimension(400, 44));
            setMaximumSize(new Dimension(Integer.MAX_VALUE, 44));
            setAlignmentX(Component.LEFT_ALIGNMENT);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                public void mouseExited(MouseEvent e) { hover = -1; repaint(); }
                public void mouseClicked(MouseEvent e) {
                    int seg = segAt(e.getX());
                    if (seg >= 0 && onPick != null) onPick.accept(seg);
                }
            });
            addMouseMotionListener(new java.awt.event.MouseMotionAdapter() {
                public void mouseMoved(MouseEvent e) {
                    int s = segAt(e.getX());
                    if (s != hover) { hover = s; repaint(); }
                }
            });
        }

        private int segAt(int x) {
            int n = labels.length;
            if (n == 0 || getWidth() <= 0) return -1;
            int seg = x * n / getWidth();
            return Math.max(0, Math.min(n - 1, seg));
        }

        void setSelected(int i) { selected = i; repaint(); }

        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight(), n = labels.length;
            int segW = w / Math.max(1, n);
            for (int i = 0; i < n; i++) {
                boolean sel = i == selected;
                g2.setFont(Language.fontFor(sel ? theme.semibold(13f) : theme.medium(13f), labels[i].toString()));
                g2.setColor(sel ? theme.onHeader
                        : (i == hover ? DKit.alpha(theme.onHeader, 210) : DKit.alpha(theme.onHeader, 150)));
                java.awt.FontMetrics fm = g2.getFontMetrics();
                int lx = i * segW + (segW - fm.stringWidth(labels[i].toString())) / 2;
                int ly = (h + fm.getAscent()) / 2 - 4;
                g2.drawString(labels[i].toString(), lx, ly);
                if (sel) {
                    int iw = Math.min(segW - 24, fm.stringWidth(labels[i].toString()) + 14);
                    int ix = i * segW + (segW - iw) / 2;
                    g2.setColor(theme.onHeader);
                    g2.fillRoundRect(ix, h - 3, iw, 3, 3, 3);
                }
            }
            g2.dispose();
        }
    }
}
