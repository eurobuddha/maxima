package com.eurobuddha.maxima.app.chat;

import android.graphics.Color;
import android.os.Bundle;
import com.eurobuddha.maxima.app.i18n.Language;
import com.eurobuddha.maxima.app.i18n.LanguageDialog;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.eurobuddha.maxima.app.LockGate;
import com.eurobuddha.maxima.app.MaximaService;
import com.eurobuddha.maxima.app.R;
import com.eurobuddha.maxima.core.MaximaNode;
import com.eurobuddha.maxima.core.chat.ChatEngine;
import com.eurobuddha.maxima.core.chat.Group;
import com.eurobuddha.maxima.core.chat.Receipt;
import com.eurobuddha.maxima.core.contacts.Contact;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One conversation: the messages, and a box to add to them.
 *
 * The tick beside each of our own messages is the whole reason the chat layer
 * exists on top of Maxima rather than beside it - classic can only ever say
 * "the relay took the bytes", and this screen distinguishes that from "they
 * actually have it".
 */
public final class ChatActivity extends AppCompatActivity implements ChatEngine.Listener {

    public static final String EXTRA_CONVERSATION = "conversation";
    /** Entry id to scroll to and briefly highlight - set by message search. */
    public static final String EXTRA_SCROLL_TO = "scroll_to";
    private String mScrollTo;

    private String mConversation = "";
    private RecyclerView mList;
    private EditText mInput;
    private TextView mSubtitle;
    private View mReplyComposer;
    private ChatEngine.Entry mReplyTo;
    private TextView mTitle;
    private TextView mAvatar;
    private View mScrollBottom;
    private TextView mEmpty;
    private Adapter mAdapter;
    /** Sending always scrolls to your own message, even from up the history. */
    private boolean mLastSendWasMine;
    /** The rendered rows: date separators interleaved with messages. */
    private final List<Row> mRows = new ArrayList<>();
    /** Message count last render, to detect real growth vs a state-only redraw. */
    private int mMsgCount;

    /** Cluster consecutive messages from one sender within this window. */
    private static final long CLUSTER_GAP_MS = 5 * 60 * 1000;

    private final android.os.Handler mHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    /** Coalesced, for the same reason as the list: one send, N receipts. */
    private final Runnable mRender = this::render;

    /** Poll, while the chat is open, for received payments whose funds have
     *  landed on-chain, flipping their bubble from Pending to Confirmed. */
    private final Runnable mPayWatch = new Runnable() {
        @Override
        public void run() {
            watchPayments();
            mHandler.postDelayed(this, 20_000);
        }
    };

    private void watchPayments() {
        if (mSender == null) {
            return;
        }
        ChatEngine chat = MaximaService.chat();
        if (chat == null) {
            return;
        }
        for (ChatEngine.Entry e : chat.conversation(mConversation)) {
            if (e.mine || !com.eurobuddha.maxima.core.chat.ChatPay.isPayment(e.body)) {
                continue;   // we only watch payments received BY us
            }
            final String tx = com.eurobuddha.maxima.core.chat.ChatPay.txid(e.body);
            if (tx.isEmpty() || isPayConfirmed(tx)) {
                continue;
            }
            // Verify by the EXACT txid, never by amount coincidence - an
            // unrelated coin of equal value must not confirm a payment, and a
            // fabricated payment claim must never confirm at all.
            mSender.verifyIncomingPayment(tx,
                    com.eurobuddha.maxima.core.chat.ChatPay.amount(e.body), arrived -> {
                        if (arrived) {
                            markPayConfirmed(tx);
                            runOnUiThread(ChatActivity.this::render);
                        }
                    });
        }
    }

    private boolean isPayConfirmed(String zTxid) {
        return getSharedPreferences("maxima_pay_confirmed", MODE_PRIVATE)
                .getBoolean(zTxid, false);
    }

    private void markPayConfirmed(String zTxid) {
        getSharedPreferences("maxima_pay_confirmed", MODE_PRIVATE)
                .edit().putBoolean(zTxid, true).apply();
    }

    private void renderSoon() {
        mHandler.removeCallbacks(mRender);
        mHandler.postDelayed(mRender, 80);
    }

    private ChatShareIntake mSharedFiles;
    private final LockGate mLock = new LockGate(this);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_chat);
        mLock.onCreate();

        if (!adopt(getIntent())) {
            finish();
            return;
        }

        mSharedFiles = sharedFiles(savedInstanceState);
        View root = findViewById(R.id.chat_root);
        final View appbar = findViewById(R.id.chat_appbar);
        final View composer = findViewById(R.id.chat_composer);
        final int barTop = appbar.getPaddingTop();          // XML base
        final int compBottom = composer.getPaddingBottom();  // XML base
        // Extend the dark app bar UP into the status bar, and keep the composer
        // above the nav bar / keyboard - so the header colour fills the top like
        // WhatsApp, not a pale strip above it.
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            v.setPadding(bars.left, 0, bars.right, 0);
            appbar.setPadding(appbar.getPaddingLeft(), barTop + bars.top,
                    appbar.getPaddingRight(), appbar.getPaddingBottom());
            composer.setPadding(composer.getPaddingLeft(), composer.getPaddingTop(),
                    composer.getPaddingRight(), compBottom + Math.max(bars.bottom, ime.bottom));
            return WindowInsetsCompat.CONSUMED;
        });
        getWindow().setStatusBarColor(getColor(R.color.ux_header));
        androidx.core.view.WindowInsetsControllerCompat wic =
                androidx.core.view.WindowCompat.getInsetsController(getWindow(), root);
        if (wic != null) {
            wic.setAppearanceLightStatusBars(false);   // dark header → light status icons
        }

        mList = findViewById(R.id.messages);
        mInput = findViewById(R.id.chat_input);
        mReplyComposer = ChatReplyView.composer(composer);
        mSubtitle = findViewById(R.id.chat_subtitle);
        mTitle = findViewById(R.id.chat_title);
        mAvatar = findViewById(R.id.chat_avatar);
        findViewById(R.id.btn_chat_back).setOnClickListener(v -> finish());
        LinearLayoutManager lm = new LinearLayoutManager(this);
        lm.setStackFromEnd(true);   // a short thread sits at the bottom, like a chat
        mList.setLayoutManager(lm);
        mAdapter = new Adapter();
        mList.setAdapter(mAdapter);
        ChatReplyView.swipeToReply(mList, position -> {
            Row row = position < mRows.size() ? mRows.get(position) : null;
            return row == null || row.type != Row.MSG ? null : () -> setReply(row.entry);
        });
        ((androidx.recyclerview.widget.SimpleItemAnimator) mList.getItemAnimator())
                .setSupportsChangeAnimations(false);   // don't flash a bubble on a tick change

        mScrollBottom = findViewById(R.id.btn_scroll_bottom);
        mEmpty = findViewById(R.id.chat_empty);
        mScrollBottom.setOnClickListener(v -> {
            if (!mRows.isEmpty()) {
                mList.smoothScrollToPosition(mRows.size() - 1);
            }
        });
        mList.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(RecyclerView rv, int dx, int dy) {
                updateScrollFab();
            }
        });

        final android.widget.ImageButton send = findViewById(R.id.btn_chat_send);
        send.setOnClickListener(v -> {
            if (mInput.getText().toString().trim().length() > 0) {
                send();
            } else {
                // Empty field: the FAB shows a mic - it records a voice note.
                startVoiceNote();
            }
        });
        findViewById(R.id.btn_chat_info).setOnClickListener(v -> showInfo());
        android.widget.ImageButton themeBtn = findViewById(R.id.btn_chat_theme);
        themeBtn.setImageResource(com.eurobuddha.maxima.app.ChatPrefs.appearanceIcon(this));
        themeBtn.setOnClickListener(v -> {
            com.eurobuddha.maxima.app.ChatPrefs.cycleAppearance(this);
            String mode = com.eurobuddha.maxima.app.ChatPrefs.appearance(this);
            toast(tr(R.string.l10n_native_shell_theme, tr("dark".equals(mode) ? R.string.l10n_theme_dark : "light".equals(mode) ? R.string.l10n_theme_light : R.string.l10n_theme_system)));
            androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
                    com.eurobuddha.maxima.app.ChatPrefs.nightMode(this));
        });
        findViewById(R.id.btn_chat_attach).setOnClickListener(v -> attachSheet());
        findViewById(R.id.btn_chat_camera).setOnClickListener(v -> takePhoto());
        findViewById(R.id.btn_chat_video).setOnClickListener(v -> startCall(true));
        findViewById(R.id.btn_chat_call).setOnClickListener(v -> startCall(false));
        findViewById(R.id.btn_chat_emoji).setOnClickListener(v -> showEmojiPanel());

        // The FAB shows a mic when the field is empty and the send plane once
        // there's text (WhatsApp), swapping with a small punch.
        wireSendReveal(send);

        initPayments();
    }

    /** For a 1:1 chat, warm the wallet and share our receive address so the
     *  contact can pay us without pasting anything (mirrors FreezePeach). */
    private void initPayments() {
        ChatEngine chat = MaximaService.chat();
        if (chat == null || chat.group(mConversation) != null) {
            return;   // payments are one-to-one for now
        }
        mSender = new com.eurobuddha.maxima.app.wallet.PaymentSender(this);
        mSender.whenReady(() -> {
            String my = mSender.myAddress();
            ChatEngine c = MaximaService.chat();
            com.eurobuddha.maxima.core.ChatPort node = MaximaService.port();
            if (my == null || c == null || node == null) {
                return;
            }
            Contact contact = node.contact(mConversation);
            if (contact != null) {
                c.shareWalletAddress(contact, my);   // off-main (whenReady runs on a worker)
            }
        });
    }

    /** Swap the FAB glyph: mic when the field is empty, send plane when there's
     *  text - with a small scale-punch on the change (WhatsApp). */
    private void wireSendReveal(final android.widget.ImageButton zSend) {
        boolean startText = mInput.getText().toString().trim().length() > 0;
        zSend.setImageResource(startText ? R.drawable.ic_send : R.drawable.ic_mic);
        Language.description(zSend, Language.msg(startText ? R.string.l10n_chat_send : R.string.l10n_desktop_chat_voice_note));
        mInput.addTextChangedListener(new android.text.TextWatcher() {
            boolean hasText = startText;

            @Override
            public void afterTextChanged(android.text.Editable s) {
                boolean has = s.toString().trim().length() > 0;
                if (has == hasText) {
                    return;
                }
                hasText = has;
                zSend.setImageResource(has ? R.drawable.ic_send : R.drawable.ic_mic);
                Language.description(zSend, Language.msg(has ? R.string.l10n_chat_send : R.string.l10n_desktop_chat_voice_note));
                zSend.animate().scaleX(1.18f).scaleY(1.18f).setDuration(90)
                        .withEndAction(() -> zSend.animate().scaleX(1f).scaleY(1f)
                                .setDuration(130).setInterpolator(
                                        new android.view.animation.OvershootInterpolator(2.2f))
                                .start()).start();
            }

            @Override
            public void beforeTextChanged(CharSequence c, int a, int b, int d) {
            }

            @Override
            public void onTextChanged(CharSequence c, int a, int b, int d) {
            }
        });
    }

    private ChatShareIntake sharedFiles(Bundle saved) {
        mFileUi=PrivateFileUi.restore(this,mConversation);
        com.eurobuddha.maxima.core.ChatPort port = MaximaService.port();
        Contact contact = port == null ? null : port.contact(mConversation);
        Group group = MaximaService.chat() == null ? null : MaximaService.chat().group(mConversation);
        String recipient = group != null ? group.name : contact != null ? contact.name : mConversation;
        return new ChatShareIntake(this, saved, recipient,
            () -> MaximaService.chat()!=null && MaximaService.port()!=null,
            uri -> readScaledJpeg(uri,600), this::sendPhoto, uri -> fileUi().upload(uri));
    }

    private static final int PICK_PHOTO = 71;
    private static final int TAKE_PHOTO = 72;
    private android.net.Uri mCaptureUri;
    private static final int REQ_RECORD_AUDIO = 73;

    // ---- voice notes: one player at a time, ticker refreshes the playing row ----
    private android.media.MediaPlayer mAudioPlayer;
    private String mAudioPlayingId;
    private final android.os.Handler mAudioTicker =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private com.eurobuddha.maxima.app.wallet.PaymentSender mSender;

    /** Decoded chat images, by message id. LruCache bounded to a fraction of
     *  the heap and holding DOWNSAMPLED bitmaps - an unbounded full-res cache
     *  OOM-crashed photo-heavy threads. */
    private final android.util.LruCache<String, android.graphics.Bitmap> mImageCache =
            new android.util.LruCache<String, android.graphics.Bitmap>(
                    (int) Math.min(Integer.MAX_VALUE,
                            Runtime.getRuntime().maxMemory() / 8)) {
                @Override
                protected int sizeOf(String k, android.graphics.Bitmap b) {
                    return b.getByteCount();
                }
            };
    private final java.util.Set<String> mImageFetching =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private final java.util.Set<String> mImageFailed =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /** Decode within a ~1280px bound so one photo can't blow the heap - big
     *  enough for the full-screen viewer on a phone, small enough to cache. */
    private static android.graphics.Bitmap decodeBounded(byte[] zRaw) {
        if (zRaw == null || zRaw.length == 0) {
            return null;
        }
        android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(zRaw, 0, zRaw.length, o);
        int sample = 1;
        int max = Math.max(o.outWidth, o.outHeight);
        while (max / sample > 1280) {
            sample *= 2;
        }
        android.graphics.BitmapFactory.Options d = new android.graphics.BitmapFactory.Options();
        d.inSampleSize = sample;
        return android.graphics.BitmapFactory.decodeByteArray(zRaw, 0, zRaw.length, d);
    }

    /** Same encrypted media path for thumbnails and the full-screen gallery; runs off-main. */
    private byte[] fetchMediaBytes(String ref) throws Exception {
        if (ref.startsWith("data:")) {
            int comma = ref.indexOf(',');
            if (comma < 0) throw new IllegalArgumentException("Invalid photo");
            return android.util.Base64.decode(ref.substring(comma + 1), android.util.Base64.DEFAULT);
        }
        com.eurobuddha.maxima.core.media.MediaService media = MaximaService.media();
        if (media == null || !ref.startsWith("mx1:")) throw new IllegalStateException("Media unavailable");
        com.eurobuddha.maxima.core.media.MediaManifest mf =
                com.eurobuddha.maxima.core.media.MediaManifest.decode(new String(
                        android.util.Base64.decode(ref.substring(4), android.util.Base64.URL_SAFE),
                        java.nio.charset.StandardCharsets.UTF_8));
        return media.fetch(mf);
    }

    /** Show the image for a media bubble: cache hit, else fetch+decode off-main. */
    private void bindImage(android.widget.ImageView view, String body, String id) {
        android.graphics.Bitmap cached = mImageCache.get(id);
        if (cached != null) {
            view.setImageBitmap(cached);
            view.setOnClickListener(v -> openImage(id));
            return;
        }
        view.setImageResource(R.drawable.ic_photo);
        // Recycled holder: clear any previous message's click target so a tap
        // on this still-loading bubble can't open a DIFFERENT (cached) photo.
        view.setOnClickListener(null);
        if (mImageFailed.contains(id)) {
            return;   // decode already failed once - don't retry-storm
        }
        if (!mImageFetching.add(id)) {
            return;   // already fetching
        }
        final String ref = com.eurobuddha.maxima.core.chat.ChatMedia.ref(body);
        new Thread(() -> {
            try {
                android.graphics.Bitmap bmp = decodeBounded(fetchMediaBytes(ref));
                if (bmp != null) {
                    mImageCache.put(id, bmp);
                    runOnUiThread(this::render);
                    return;
                }
                // Decode returned null: mark failed so a redraw doesn't
                // spawn a fresh decode thread every tick forever.
                mImageFailed.add(id);
            } catch (Exception e) {
                mImageFailed.add(id);
            } finally {
                mImageFetching.remove(id);
            }
        }, "chat-image").start();
    }

    /** Hand the photo to any other app via the existing payloads FileProvider. */
    private void shareImage(String id) { shareImage(mImageCache.get(id)); }

    private void shareImage(final android.graphics.Bitmap b) {
        if (b == null) {
            return;
        }
        new Thread(() -> {
            try {
                java.io.File dir = new java.io.File(getCacheDir(), "maximapayloads");
                dir.mkdirs();
                java.io.File f = new java.io.File(dir, "share.jpg");
                try (java.io.FileOutputStream os = new java.io.FileOutputStream(f)) {
                    b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, os);
                }
                final android.net.Uri uri =
                        androidx.core.content.FileProvider.getUriForFile(
                                this, "com.eurobuddha.maxima.app.payloads", f);
                runOnUiThread(() -> {
                    android.content.Intent i =
                            new android.content.Intent(android.content.Intent.ACTION_SEND);
                    i.setType("image/jpeg");
                    i.putExtra(android.content.Intent.EXTRA_STREAM, uri);
                    i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(android.content.Intent.createChooser(i, tr(R.string.l10n_android_chat_share_photo)));
                });
            } catch (Exception e) {
                runOnUiThread(() -> toast(tr(R.string.l10n_android_chat_share_failed)));
            }
        }, "chat-share-image").start();
    }

    private void saveImage(String id) { saveImage(mImageCache.get(id)); }

    private void saveImage(final android.graphics.Bitmap b) {
        if (b == null) {
            return;
        }
        // MediaStore insert + JPEG compress + stream write is disk I/O - off the
        // main thread, or a big photo can ANR.
        new Thread(() -> {
            try {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME,
                        "maxima-" + System.currentTimeMillis() + ".jpg");
                cv.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                android.net.Uri uri = getContentResolver().insert(
                        android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                try (java.io.OutputStream os = getContentResolver().openOutputStream(uri)) {
                    b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, os);
                }
                runOnUiThread(() -> toast(tr(R.string.l10n_android_chat_saved)));
            } catch (Exception e) {
                runOnUiThread(() -> toast(tr(R.string.l10n_android_chat_save_failed)));
            }
        }, "chat-save-image").start();
    }

    /** Photo snapshot of this conversation, including images outside the thumbnail cache. */
    private com.eurobuddha.maxima.app.chat.ChatImageViewer mPhotoViewer;
    private void openImage(String id) {
        java.util.List<com.eurobuddha.maxima.core.chat.ChatImages.Photo> photos = new java.util.ArrayList<>();
        ChatEngine chat = MaximaService.chat();
        if (chat == null) return;
        for (ChatEngine.Entry e : chat.conversation(mConversation)) {
            photos.add(new com.eurobuddha.maxima.core.chat.ChatImages.Photo(e.id, e.body, e.time));
        }
        com.eurobuddha.maxima.core.chat.ChatImages gallery =
                new com.eurobuddha.maxima.core.chat.ChatImages(photos, id);
        if (gallery.current() == null) return;
        if (mPhotoViewer != null) mPhotoViewer.dismiss();
        mPhotoViewer = new com.eurobuddha.maxima.app.chat.ChatImageViewer(this, gallery,
                mImageCache, photo -> decodeBounded(fetchMediaBytes(
                        com.eurobuddha.maxima.core.chat.ChatMedia.ref(photo.body))),
                this::saveImage, this::shareImage);
        mPhotoViewer.show();
    }

    /** Send Minima to this contact from inside the chat. */
    private void payContact() {
        final ChatEngine chat = MaximaService.chat();
        final com.eurobuddha.maxima.core.ChatPort node = MaximaService.port();
        if (chat == null || node == null) {
            toast(tr(R.string.l10n_native_chat_transport_stopped));
            return;
        }
        if (chat.group(mConversation) != null) {
            toast(tr(R.string.l10n_android_chat_payment_direct));
            return;
        }
        final Contact contact = node.contact(mConversation);
        if (contact == null) {
            toast(tr(R.string.l10n_desktop_chat_not_contact));
            return;
        }
        final String to = chat.walletAddress(mConversation);
        if (to == null || to.isEmpty()) {
            toast(tr(R.string.l10n_android_chat_wallet_address));
            return;
        }
        if (mSender == null) {
            mSender = new com.eurobuddha.maxima.app.wallet.PaymentSender(this);
        }

        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        // Currency: Minima or MxUSD (the Minima dollar-pegged token). The wire and every
        // renderer always carried the token; the send path was the only Minima-only part.
        final com.eurobuddha.maxima.app.chat.PaymentCurrency currency = new com.eurobuddha.maxima.app.chat.PaymentCurrency(this);
        currency.minima.setTextColor(getColor(R.color.ux_text));currency.usd.setTextColor(getColor(R.color.ux_text));
        box.addView(currency);
        final EditText amt = new EditText(this);
        Language.hint(amt, Language.msg(R.string.l10n_android_chat_amount));
        currency.setOnCheckedChangeListener((g, id) -> Language.hint(amt, Language.msg(
                currency.isUsd() ? R.string.l10n_android_chat_amount_mxusd : R.string.l10n_android_chat_amount)));
        amt.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        amt.setTextColor(getColor(R.color.ux_text));
        amt.setHintTextColor(getColor(R.color.ux_subtext));
        box.addView(amt);
        final EditText memo = new EditText(this);
        Language.hint(memo, Language.msg(R.string.l10n_android_chat_note));
        memo.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        memo.setTextColor(getColor(R.color.ux_text));
        memo.setHintTextColor(getColor(R.color.ux_subtext));
        box.addView(memo);

        new LanguageDialog(this)
                .setTitle(Language.msg(R.string.l10n_android_chat_pay_name, Names.of(node, chat, mConversation)))
                .setView(box)
                .setNegativeButton(Language.msg(R.string.l10n_common_cancel), null)
                .setPositiveButton(Language.msg(R.string.l10n_chat_send), (d, w) -> {
                    String amtStr = amt.getText().toString().trim();
                    final String note = memo.getText().toString().trim();
                    final org.minima.objects.base.MiniNumber amount;
                    try {
                        amount = new org.minima.objects.base.MiniNumber(amtStr);
                    } catch (Exception e) {
                        toast(tr(R.string.l10n_desktop_chat_bad_amount));
                        return;
                    }
                    if (!amount.isMore(org.minima.objects.base.MiniNumber.ZERO)) {
                        toast(tr(R.string.l10n_desktop_chat_positive_amount));
                        return;
                    }

                    confirmPay(chat, contact, to, amount, note,
                            currency.tokenId(),
                            currency.tokenName());
                })
                .show();
    }

    private void confirmPay(final ChatEngine chat, final Contact contact, final String to,
                            final org.minima.objects.base.MiniNumber amount, final String note,
                            final String tokenId, final String tokenName) {
        new LanguageDialog(this)
                .setTitle(Language.msg(R.string.l10n_android_chat_send_amount_token, amount.toString(), tokenName))
                .setMessage(Language.msg(R.string.l10n_android_chat_confirm_payment, contact.name))
                .setNegativeButton(Language.msg(R.string.l10n_common_cancel), null)
                .setPositiveButton(Language.msg(R.string.l10n_android_chat_confirm), (d, w) -> {
                    toast(tr(R.string.l10n_android_chat_signing));
                    final ChatEngine.Entry[] pending = new ChatEngine.Entry[1];
                    mSender.send(to, amount, tokenId, tokenName, new com.eurobuddha.maxima.app.wallet.PaymentSender.Cb() {
                        @Override
                        public void onProgress(String zStep) {
                            runOnUiThread(() -> toast(zStep));
                        }

                        @Override
                        public void onBuilt(String zTxid) {
                            // Signed - show the sender a pending bubble at once,
                            // before the broadcast round-trip. Not sent to the
                            // peer yet.
                            pending[0] = chat.beginPayment(contact, amount.toString(),
                                    tokenName, note, zTxid);
                            mLastSendWasMine = true;
                            // Signing just burned one key-use; surface it so the
                            // count is visible even from the chat.
                            final String uses = mSender.usesLine();
                            runOnUiThread(() -> {
                                render();
                                if (!uses.isEmpty()) {
                                    toast(uses);
                                }
                            });
                        }

                        @Override
                        public void onSent(String zTxid) {
                            // Broadcast accepted - now tell the peer (worker
                            // thread: a network deliver), then refresh.
                            if (pending[0] != null) {
                                chat.completePayment(contact, pending[0]);
                            }
                            com.eurobuddha.maxima.app.wallet.WalletLedger.add(
                                    ChatActivity.this, true, amount.toString(), tokenName,
                                    contact.name, zTxid, tokenId);
                            runOnUiThread(() -> {
                                render();
                                toast(tr(R.string.l10n_android_chat_payment_sent));
                            });
                        }

                        @Override
                        public void onError(String zMessage) {
                            if (pending[0] != null) {
                                chat.failPayment(pending[0]);
                            }
                            runOnUiThread(() -> {
                                render();
                                toast(zMessage);
                            });
                        }
                    });
                })
                .show();
    }

    /** The attach "+" sheet: gallery, and (1:1 only) a payment - the camera has
     *  its own button in the bar now, WhatsApp-style. */
    private PrivateFileUi mFileUi;
    private PrivateFileUi fileUi() {
        if (mFileUi == null) {
            mFileUi = PrivateFileUi.obtain(this, params -> {
                final com.eurobuddha.maxima.files.FileCommands commands = MaximaService.files();
                if (commands == null) throw new java.io.IOException("Private files require the Parlons engine");
                return commands.call(params);
            }, mConversation, MaximaService.chat() != null && MaximaService.chat().group(mConversation) != null);
        }
        return mFileUi;
    }
    private void attachSheet() {
        ChatEngine chat = MaximaService.chat();
        com.eurobuddha.maxima.core.ChatPort node = MaximaService.port();
        boolean canPay = chat != null && node != null
                && chat.group(mConversation) == null
                && node.contact(mConversation) != null;
        final List<Integer> items = new ArrayList<>();
        items.add(R.string.l10n_android_chat_photo_library);
        items.add(R.string.l10n_files_private);
        items.add(R.string.l10n_files_title);
        items.add(R.string.l10n_desktop_chat_voice_note);
        if (canPay) {
            items.add(R.string.l10n_desktop_chat_send_payment);
        }
        new LanguageDialog(this)
                .actions(items, (d, which) -> {
                    int c = items.get(which);
                    if (R.string.l10n_files_private == c) {
                        fileUi().pick();
                    } else if (R.string.l10n_files_title == c) {
                        fileUi().transfers();
                    } else if (R.string.l10n_desktop_chat_send_payment == c) {
                        payContact();
                    } else if (R.string.l10n_desktop_chat_voice_note == c) {
                        startVoiceNote();
                    } else {
                        pickPhoto();
                    }
                })
                .show();
    }

    private void pickPhoto() {
        android.content.Intent i = new android.content.Intent(
                android.content.Intent.ACTION_GET_CONTENT);
        i.setType("image/*");
        startActivityForResult(android.content.Intent.createChooser(i, tr(R.string.l10n_android_chat_send_photo)), PICK_PHOTO);
    }

    /** Capture straight from the camera into our own cache, via the existing
     *  FileProvider, then caption + send it like any other photo. */
    private void takePhoto() {
        try {
            java.io.File dir = new java.io.File(getCacheDir(), "maximapayloads");
            dir.mkdirs();
            java.io.File f = new java.io.File(dir, "capture.jpg");
            mCaptureUri = androidx.core.content.FileProvider.getUriForFile(
                    this, "com.eurobuddha.maxima.app.payloads", f);
            android.content.Intent i = new android.content.Intent(
                    android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(android.provider.MediaStore.EXTRA_OUTPUT, mCaptureUri);
            // FLAG_GRANT_WRITE only covers the intent's DATA uri, not one passed
            // in an extra - so the output uri must be granted to the camera app
            // explicitly, or OEM camera apps that don't self-grant get a
            // SecurityException and the capture silently returns nothing.
            i.addFlags(android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            for (android.content.pm.ResolveInfo ri : getPackageManager()
                    .queryIntentActivities(i,
                            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)) {
                grantUriPermission(ri.activityInfo.packageName, mCaptureUri,
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            }
            startActivityForResult(i, TAKE_PHOTO);
        } catch (Exception e) {
            toast(tr(R.string.l10n_android_chat_no_camera));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (mFileUi != null && mFileUi.result(req, res, data)) return;
        if (req == TAKE_PHOTO && res == RESULT_OK && mCaptureUri != null) {
            promptCaption(mCaptureUri);
            return;
        }
        if (req != PICK_PHOTO || res != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        promptCaption(data.getData());
    }

    /** Preview the picked photo and let the sender add a caption before it goes.
     *  The data layer already carries captions - this is just the UI for one. */
    private void promptCaption(final android.net.Uri uri) {
        new Thread(() -> {
            android.graphics.Bitmap preview = null;
            try {
                byte[] jpeg = readScaledJpeg(uri, 600);
                preview = android.graphics.BitmapFactory
                        .decodeByteArray(jpeg, 0, jpeg.length);
            } catch (Exception ignored) {
                // no preview - still let them caption and send
            }
            final android.graphics.Bitmap thumb = preview;
            runOnUiThread(() -> showCaptionDialog(uri, thumb));
        }, "chat-preview").start();
    }

    private void showCaptionDialog(final android.net.Uri uri, android.graphics.Bitmap thumb) {
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(14), dp(18), 0);
        if (thumb != null) {
            android.widget.ImageView iv = new android.widget.ImageView(this);
            iv.setImageBitmap(thumb);
            iv.setAdjustViewBounds(true);
            iv.setMaxHeight(dp(240));
            iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
            android.widget.LinearLayout.LayoutParams lp =
                    new android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(12);
            iv.setLayoutParams(lp);
            box.addView(iv);
        }
        final EditText cap = new EditText(this);
        Language.hint(cap, Language.msg(R.string.l10n_android_chat_caption));
        cap.setHintTextColor(getResources().getColor(R.color.ux_subtext));
        cap.setTextColor(getResources().getColor(R.color.ux_text));
        cap.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        cap.setMaxLines(4);
        box.addView(cap);
        new LanguageDialog(this)
                .setTitle(Language.msg(R.string.l10n_android_chat_send_photo))
                .setView(box)
                .setPositiveButton(Language.msg(R.string.l10n_chat_send),
                        (d, w) -> sendPhoto(uri, cap.getText().toString().trim()))
                .setNegativeButton(Language.msg(R.string.l10n_common_cancel), null)
                .show();
    }

    private void sendPhoto(final android.net.Uri uri, final String caption) {
        final ChatEngine chat = MaximaService.chat();
        final com.eurobuddha.maxima.core.ChatPort node = MaximaService.port();
        if (chat == null || node == null) {
            toast(tr(R.string.l10n_native_chat_transport_stopped));
            return;
        }
        final Group g = chat.group(mConversation);
        final Contact c = g == null ? node.contact(mConversation) : null;
        if (g == null && c == null) {
            return;
        }
        toast(tr(R.string.l10n_android_chat_sending_photo));
        mLastSendWasMine = true;
        new Thread(() -> {
            try {
                byte[] jpeg = readScaledJpeg(uri, 1400);
                // Downscale to the inline cap ONLY when the image must ride inline:
                // we are the jar sender (embeds media in the message), or the peer
                // is classic (stock MaxSolo, maxsolo wire). A built-in->built-in
                // send keeps the full-res JPEG so the media-mesh blob path carries
                // HD. (A photo to a Parlons-on-classic peer arrives blank - accepted
                // edge case for that rare hidden-toggle transport.)
                if (MaximaService.jar() != null
                        || (g == null && c != null && c.isClassic())) {
                    jpeg = fitClassicInline(jpeg);
                }
                if (g != null) {
                    chat.sendGroupMedia(g.id, jpeg, "image/jpeg", caption);
                } else {
                    chat.sendMedia(c, jpeg, "image/jpeg", caption);
                }
            } catch (Exception e) {
                runOnUiThread(() -> toast(tr(R.string.l10n_android_chat_photo_failed, e.getMessage())));
            }
            runOnUiThread(this::render);
        }, "chat-media").start();
    }

    /** Voice call: 1:1, Parlons-capable peers only, mic permission required. */
    private void startCall() {
        startCall(false);
    }

    private boolean mCallWantsVideo;

    private void startCall(boolean zVideo) {
        mCallWantsVideo = zVideo;
        startCallInner();
    }

    private void startCallInner() {
        ChatEngine chat = MaximaService.chat();
        com.eurobuddha.maxima.core.ChatPort node = MaximaService.port();
        if (chat == null || node == null) {
            toast(tr(R.string.l10n_native_chat_transport_stopped));
            return;
        }
        if (chat.group(mConversation) != null) {
            toast(tr(R.string.l10n_android_chat_group_calls));
            return;
        }
        Contact c = node.contact(mConversation);
        if (c == null) {
            return;
        }
        if (c.isClassic()) {
            toast(tr(R.string.l10n_android_chat_calls_parlons));
            return;
        }
        java.util.List<String> need = new java.util.ArrayList<>();
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.RECORD_AUDIO);
        }
        if (mCallWantsVideo && checkSelfPermission(android.Manifest.permission.CAMERA)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.CAMERA);
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_CALL_AUDIO);
            return;
        }
        android.content.Intent i = new android.content.Intent(this,
                com.eurobuddha.maxima.app.call.CallActivity.class);
        i.putExtra(com.eurobuddha.maxima.app.call.CallActivity.EXTRA_PEER, mConversation);
        i.putExtra(com.eurobuddha.maxima.app.call.CallActivity.EXTRA_OUTGOING, true);
        i.putExtra(com.eurobuddha.maxima.app.call.CallActivity.EXTRA_VIDEO, mCallWantsVideo);
        startActivity(i);
    }

    private static final int REQ_CALL_AUDIO = 74;

    // ------------------------------------------------------------------
    // Emoji panel
    // ------------------------------------------------------------------

    private static final String[][] EMOJI = {
            {"Smileys", "\ud83d\ude00 \ud83d\ude02 \ud83e\udd23 \ud83d\ude0a \ud83d\ude07 \ud83d\ude09 \ud83d\ude0d \ud83e\udd70 \ud83d\ude18 \ud83d\ude1c \ud83e\udd2a \ud83e\udd14 \ud83e\udd10 \ud83d\ude10 \ud83d\ude44 \ud83d\ude2c \ud83d\ude34 \ud83e\udd75 \ud83e\udd76 \ud83e\udd2f \ud83d\ude33 \ud83e\udd7a \ud83d\ude22 \ud83d\ude2d \ud83d\ude21 \ud83e\udd2c \ud83e\udd22 \ud83e\udd73 \ud83d\ude0e \ud83e\udd13 \ud83d\ude48 \ud83d\ude49 \ud83d\ude4a \ud83d\udc80 \ud83e\udd21 \ud83d\udca9"},
            {"Gestures", "\ud83d\udc4d \ud83d\udc4e \ud83d\udc4c \u270c\ufe0f \ud83e\udd1e \ud83e\udd1f \ud83e\udd18 \ud83d\udc4a \u270a \ud83d\udc4f \ud83d\ude4c \ud83d\udc50 \ud83e\udd32 \ud83e\udd1d \ud83d\ude4f \ud83d\udcaa \u261d\ufe0f \ud83d\udc46 \ud83d\udc47 \ud83d\udc48 \ud83d\udc49 \ud83d\udd90\ufe0f \ud83e\udd19 \ud83d\udc4b"},
            {"Hearts", "\u2764\ufe0f \ud83e\udde1 \ud83d\udc9b \ud83d\udc9a \ud83d\udc99 \ud83d\udc9c \ud83d\udda4 \ud83e\udd0d \ud83e\udd0e \ud83d\udc94 \u2763\ufe0f \ud83d\udc95 \ud83d\udc9e \ud83d\udc93 \ud83d\udc97 \ud83d\udc96 \ud83d\udc98 \ud83d\udc9d \ud83d\udc8b \ud83d\udc8c"},
            {"Animals & nature", "\ud83d\udc36 \ud83d\udc31 \ud83d\udc2d \ud83d\udc30 \ud83e\udd8a \ud83d\udc3b \ud83d\udc3c \ud83d\udc28 \ud83d\udc2f \ud83e\udd81 \ud83d\udc2e \ud83d\udc37 \ud83d\udc35 \ud83d\udc14 \ud83d\udc27 \ud83e\udd86 \ud83e\udd85 \ud83e\udd89 \ud83e\udd8b \ud83d\udc1d \ud83d\udc22 \ud83d\udc19 \ud83d\udc33 \ud83d\udc2c \ud83c\udf35 \ud83c\udf32 \ud83c\udf3b \ud83c\udf39 \ud83c\udf42 \u2600\ufe0f \ud83c\udf19 \u2b50 \ud83c\udf08 \u26a1 \ud83d\udd25 \u2744\ufe0f \ud83c\udf0a"},
            {"Food & drink", "\ud83c\udf4e \ud83c\udf4c \ud83c\udf47 \ud83c\udf53 \ud83c\udf4b \ud83e\udd51 \ud83c\udf55 \ud83c\udf54 \ud83c\udf5f \ud83c\udf2d \ud83c\udf2e \ud83c\udf5c \ud83c\udf63 \ud83c\udf66 \ud83c\udf70 \ud83c\udf6b \ud83c\udf7f \u2615 \ud83c\udf7a \ud83c\udf77 \ud83e\udd42 \ud83c\udf75"},
            {"Objects & symbols", "\ud83c\udf89 \ud83c\udf81 \ud83c\udf88 \u26bd \ud83c\udfc0 \ud83c\udfb8 \ud83c\udfae \ud83c\udfb2 \ud83d\ude97 \u2708\ufe0f \ud83d\ude80 \u26f5 \ud83c\udfe0 \ud83d\udca1 \ud83d\udd11 \ud83d\udcb0 \ud83d\udc8e \u23f0 \ud83d\udcf1 \ud83d\udcbb \ud83c\udfa7 \ud83d\udcf7 \u2705 \u274c \u2757 \u2753 \ud83d\udcaf \ud83c\udf96\ufe0f \ud83c\udfc6 \ud83d\udea9"},
    };

    /** Bottom-sheet emoji grid: tap inserts at the cursor, panel stays open. */
    private static int emojiLabel(String category) {
        switch (category) {
            case "Smileys": return R.string.l10n_emoji_smileys;
            case "Gestures": return R.string.l10n_emoji_gestures;
            case "Hearts": return R.string.l10n_emoji_hearts;
            case "Animals & nature": return R.string.l10n_emoji_nature;
            case "Food & drink": return R.string.l10n_emoji_food;
            case "Objects & symbols": return R.string.l10n_emoji_objects;
            default: throw new IllegalArgumentException("Unknown emoji category");
        }
    }

    private void showEmojiPanel() {
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(dp(10), dp(8), dp(10), dp(12));
        scroll.addView(box);

        final android.app.Dialog dlg = new android.app.Dialog(this);
        for (String[] cat : EMOJI) {
            TextView label = new TextView(this);
            Language.setText(label, Language.upper(Language.msg(emojiLabel(cat[0]))));
            label.setTextSize(11);
            label.setTypeface(null, android.graphics.Typeface.BOLD);
            label.setTextColor(getResources().getColor(R.color.ux_subtext));
            label.setPadding(dp(8), dp(10), 0, dp(2));
            box.addView(label);

            android.widget.GridLayout grid = new android.widget.GridLayout(this);
            grid.setColumnCount(8);
            for (String e : cat[1].split(" ")) {
                TextView cell = new TextView(this);
                cell.setText(e);
                cell.setTextSize(26);
                cell.setGravity(Gravity.CENTER);
                cell.setPadding(dp(6), dp(6), dp(6), dp(6));
                cell.setOnClickListener(v -> {
                    int at = Math.max(0, mInput.getSelectionStart());
                    mInput.getText().insert(at, e);
                });
                grid.addView(cell);
            }
            box.addView(grid);
        }
        dlg.setContentView(scroll);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(340));
            w.setBackgroundDrawableResource(R.color.ux_bg);
        }
        dlg.show();
    }

    // ------------------------------------------------------------------
    // Voice notes
    // ------------------------------------------------------------------

    private void startVoiceNote() {
        ChatEngine chat = MaximaService.chat();
        com.eurobuddha.maxima.core.ChatPort node = MaximaService.port();
        if (chat == null || node == null) {
            toast(tr(R.string.l10n_native_chat_transport_stopped));
            return;
        }
        if (chat.group(mConversation) == null) {
            Contact c = node.contact(mConversation);
            if (c != null && c.isClassic()) {
                toast(tr(R.string.l10n_android_chat_voice_parlons));
                return;
            }
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},
                    REQ_RECORD_AUDIO);
            return;
        }
        recordVoiceDialog();
    }

    @Override
    public void onRequestPermissionsResult(int zReq, String[] zPerms, int[] zGrants) {
        super.onRequestPermissionsResult(zReq, zPerms, zGrants);
        if (zReq == REQ_RECORD_AUDIO && zGrants.length > 0
                && zGrants[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            recordVoiceDialog();
        }
        if (zReq == REQ_CALL_AUDIO && zGrants.length > 0
                && zGrants[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            startCallInner();
        }
    }

    private VoiceNote mActiveRecorder;

    private void recordVoiceDialog() {
        final VoiceNote rec = new VoiceNote(this);
        mActiveRecorder = rec;
        try {
            rec.start();
        } catch (Exception e) {
            toast(tr(R.string.l10n_android_chat_no_microphone));
            return;
        }
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(18), dp(22), dp(6));
        final WaveformView wave = new WaveformView(this);
        wave.setInk(getColor(R.color.ux_accent));
        android.widget.LinearLayout.LayoutParams wlp =
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        wlp.bottomMargin = dp(10);
        box.addView(wave, wlp);
        android.widget.LinearLayout rowBox = new android.widget.LinearLayout(this);
        rowBox.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        rowBox.setGravity(Gravity.CENTER_VERTICAL);
        box.addView(rowBox);
        final java.util.List<Integer> samples = new java.util.ArrayList<>();
        final TextView dot = new TextView(this);
        dot.setText("\u25cf");
        dot.setTextColor(0xFFE0524D);
        dot.setTextSize(16);
        final TextView timer = new TextView(this);
        timer.setTextSize(28);
        timer.setTypeface(android.graphics.Typeface.MONOSPACE);
        timer.setTextColor(getColor(R.color.ux_text));
        timer.setPadding(dp(14), 0, 0, 0);
        timer.setText("0:00");
        rowBox.addView(dot);
        rowBox.addView(timer);

        final AlertDialog dlg = new LanguageDialog(this)
                .setTitle(Language.msg(R.string.l10n_desktop_chat_voice_note))
                .setView(box)
                .setPositiveButton(Language.msg(R.string.l10n_chat_send), null)
                .setNegativeButton(Language.msg(R.string.l10n_common_cancel), null)
                .create();
        dlg.setCanceledOnTouchOutside(false);
        dlg.show();

        final android.os.Handler h =
                new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable sampler = new Runnable() {
            @Override
            public void run() {
                int a = rec.amplitude();
                samples.add(a);
                wave.append(a);
                if (rec.elapsedSeconds() < VoiceNote.MAX_SECONDS) {
                    h.postDelayed(this, 100);
                }
            }
        };
        h.post(sampler);
        final Runnable tick = new Runnable() {
            @Override
            public void run() {
                int sSec = rec.elapsedSeconds();
                dot.setAlpha(dot.getAlpha() > 0.5f ? 0.25f : 1f);
                if (sSec >= VoiceNote.MAX_SECONDS) {
                    Language.setText(timer, Language.msg(R.string.l10n_android_chat_max_duration, fmtSecs(VoiceNote.MAX_SECONDS)));
                    rec.stopQuiet();   // recorder hard-caps too (setMaxDuration)
                } else {
                    timer.setText(fmtSecs(sSec));
                    h.postDelayed(this, 500);
                }
            }
        };
        h.post(tick);

        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            h.removeCallbacksAndMessages(null);
            rec.stopQuiet();
            byte[] bytes;
            int secs = rec.recordedSeconds();
            try {
                bytes = rec.bytes();
            } catch (Exception e) {
                toast(tr(R.string.l10n_android_chat_record_failed));
                dlg.dismiss();
                return;
            }
            dlg.dismiss();
            if (bytes == null || bytes.length == 0 || secs < 1) {
                toast(tr(R.string.l10n_android_chat_record_short));
                return;
            }
            sendVoice(bytes, rec.mime(), secs,
                    WaveformView.encode(WaveformView.summarise(samples)));
        });
        dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
            h.removeCallbacksAndMessages(null);
            rec.cancel();
            dlg.dismiss();
        });
        dlg.setOnDismissListener(d -> {
            h.removeCallbacksAndMessages(null);
            rec.stopQuiet();
            if (mActiveRecorder == rec) {
                mActiveRecorder = null;
            }
        });
    }

    private void sendVoice(final byte[] zBytes, final String zMime, final int zSecs,
            final String zWave) {
        final ChatEngine chat = MaximaService.chat();
        final com.eurobuddha.maxima.core.ChatPort node = MaximaService.port();
        if (chat == null || node == null) {
            toast(tr(R.string.l10n_native_chat_transport_stopped));
            return;
        }
        final Group g = chat.group(mConversation);
        final Contact c = g == null ? node.contact(mConversation) : null;
        if (g == null && c == null) {
            return;
        }
        toast(tr(R.string.l10n_android_chat_sending_voice));
        mLastSendWasMine = true;
        new Thread(() -> {
            try {
                // Caption slot carries "duration|waveformhex" - the bubble
                // draws the real shape without decoding the audio, and
                // previews show only the duration.
                String cap = fmtSecs(zSecs)
                        + (zWave == null || zWave.isEmpty() ? "" : "|" + zWave);
                if (g != null) {
                    chat.sendGroupMedia(g.id, zBytes, zMime, cap);
                } else {
                    chat.sendMedia(c, zBytes, zMime, cap);
                }
            } catch (Exception e) {
                runOnUiThread(() -> toast(tr(R.string.l10n_android_chat_voice_failed, e.getMessage())));
            }
            runOnUiThread(this::render);
        }, "chat-voice").start();
    }

    private void bindAudio(MsgVH h, ChatEngine.Entry e) {
        boolean playing = e.id.equals(mAudioPlayingId) && mAudioPlayer != null;
        int ink = getColor(e.mine ? R.color.ux_bubble_out_text : R.color.ux_bubble_in_text);
        h.audioBtn.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        Language.description(h.audioBtn, Language.msg(playing ? R.string.l10n_desktop_chat_stop : R.string.l10n_media_play));
        h.audioBtn.setColorFilter(ink);
        h.audioTime.setTextColor(ink);
        String cap = com.eurobuddha.maxima.core.chat.ChatMedia.caption(e.body);
        String total = cap;
        int[] bars = null;
        int sep = cap.indexOf('|');
        if (sep >= 0) {
            total = cap.substring(0, sep);
            bars = WaveformView.decode(cap.substring(sep + 1));
        }
        if (bars == null) {
            bars = new int[WaveformView.BAR_COUNT];
            java.util.Arrays.fill(bars, 4);   // pre-waveform notes: flat bars
        }
        h.audioBar.setInk(ink);
        h.audioBar.setBars(bars);
        if (playing) {
            int pos = mAudioPlayer.getCurrentPosition();
            int dur = Math.max(1, mAudioPlayer.getDuration());
            h.audioTime.setText(fmtSecs(pos / 1000) + " / " + fmtSecs(dur / 1000));
            h.audioBar.setProgress(pos / (float) dur);
        } else {
            h.audioTime.setText(total.isEmpty() ? tr(R.string.l10n_desktop_chat_voice_note) : total);
            h.audioBar.setProgress(0f);
        }
        h.audio.setOnClickListener(v -> toggleAudio(e));
    }

    private volatile int mAudioToken;

    private void toggleAudio(final ChatEngine.Entry e) {
        if (e.id.equals(mAudioPlayingId)) {
            stopAudio();
            return;
        }
        stopAudio();
        final int token = ++mAudioToken;
        new Thread(() -> {
            final java.io.File f = audioCacheFile(e.id, e.body);
            runOnUiThread(() -> {
                // A newer tap (or leaving the screen) invalidated this decode:
                // do not create a second player or play on a stopped activity.
                if (token != mAudioToken || isFinishing() || isDestroyed()) {
                    return;
                }
                if (f == null) {
                    toast(tr(R.string.l10n_android_chat_decode_voice));
                    return;
                }
                try {
                    mAudioPlayer = new android.media.MediaPlayer();
                    mAudioPlayer.setAudioAttributes(
                            new android.media.AudioAttributes.Builder()
                                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                    .setContentType(android.media.AudioAttributes
                                            .CONTENT_TYPE_SPEECH)
                                    .build());
                    mAudioPlayer.setDataSource(f.getAbsolutePath());
                    mAudioPlayer.prepare();
                    mAudioPlayer.setOnCompletionListener(mp -> stopAudio());
                    mAudioPlayer.start();
                    mAudioPlayingId = e.id;
                    audioTick();
                    int i = rowIndexOf(e.id);
                    if (i >= 0) {
                        mAdapter.notifyItemChanged(i);
                    }
                } catch (Exception ex) {
                    toast(tr(R.string.l10n_android_chat_playback_failed));
                    stopAudio();
                }
            });
        }, "chat-audio").start();
    }

    private void stopAudio() {
        mAudioToken++;   // invalidate any in-flight decode runnable
        mAudioTicker.removeCallbacksAndMessages(null);
        if (mAudioPlayer != null) {
            try {
                mAudioPlayer.stop();
            } catch (Exception ignored) {
            }
            try {
                mAudioPlayer.release();
            } catch (Exception ignored) {
            }
            mAudioPlayer = null;
        }
        String was = mAudioPlayingId;
        mAudioPlayingId = null;
        if (was != null) {
            int i = rowIndexOf(was);
            if (i >= 0) {
                mAdapter.notifyItemChanged(i);
            } else {
                mAdapter.notifyDataSetChanged();
            }
        }
    }

    private void audioTick() {
        mAudioTicker.removeCallbacksAndMessages(null);
        mAudioTicker.postDelayed(() -> {
            if (mAudioPlayer == null || mAudioPlayingId == null) {
                return;
            }
            int i = rowIndexOf(mAudioPlayingId);
            if (i >= 0) {
                mAdapter.notifyItemChanged(i);
            }
            audioTick();
        }, 300);
    }

    private int rowIndexOf(String zId) {
        for (int i = 0; i < mRows.size(); i++) {
            Row r = mRows.get(i);
            if (r.entry != null && zId.equals(r.entry.id)) {
                return i;
            }
        }
        return -1;
    }

    /** Decode a voice-note ref (data: or mx1 manifest) into a playable cache
     *  file, once per message id - MediaPlayer cannot open data: URIs. */
    private java.io.File audioCacheFile(String zId, String zBody) {
        try {
            String ref = com.eurobuddha.maxima.core.chat.ChatMedia.ref(zBody);
            java.io.File dir = new java.io.File(getCacheDir(), "maximavoice");
            dir.mkdirs();
            java.io.File f = new java.io.File(dir,
                    "vn_" + zId.replaceAll("[^A-Za-z0-9_-]", "_"));
            if (f.exists() && f.length() > 0) {
                return f;
            }
            byte[] raw;
            if (ref.startsWith("data:")) {
                raw = android.util.Base64.decode(
                        ref.substring(ref.indexOf(',') + 1), android.util.Base64.DEFAULT);
            } else {
                com.eurobuddha.maxima.core.media.MediaService media = MaximaService.media();
                com.eurobuddha.maxima.core.media.MediaManifest mf =
                        com.eurobuddha.maxima.core.media.MediaManifest.decode(
                                new String(android.util.Base64.decode(
                                        ref.substring("mx1:".length()),
                                        android.util.Base64.URL_SAFE),
                                        java.nio.charset.StandardCharsets.UTF_8));
                raw = media.fetch(mf);
            }
            try (java.io.FileOutputStream os = new java.io.FileOutputStream(f)) {
                os.write(raw);
            }
            return f;
        } catch (Exception e) {
            return null;
        }
    }

    private static String fmtSecs(int zSecs) {
        return (zSecs / 60) + ":" + String.format(Locale.UK, "%02d", zSecs % 60);
    }

    /** Shrink a JPEG until it fits the classic inline cap
     *  ({@link com.eurobuddha.maxima.core.chat.ClassicChat#MAX_INLINE_IMAGE_BYTES}):
     *  first bound the long edge to 900px, then step quality down. Returns the
     *  original on any decode failure - the send then falls back as before. */
    private static byte[] fitClassicInline(byte[] zJpeg) {
        final int cap = com.eurobuddha.maxima.core.chat.ClassicChat.MAX_INLINE_IMAGE_BYTES
                - 10_000;   // headroom for the JSON wrapper
        byte[] out = zJpeg;
        int quality = 72;
        while (out.length > cap && quality >= 30) {
            android.graphics.Bitmap b =
                    android.graphics.BitmapFactory.decodeByteArray(out, 0, out.length);
            if (b == null) {
                return zJpeg;
            }
            int w = b.getWidth();
            int h = b.getHeight();
            int big = Math.max(w, h);
            if (big > 900) {
                float s = 900f / big;
                b = android.graphics.Bitmap.createScaledBitmap(
                        b, Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)), true);
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            b.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, bos);
            out = bos.toByteArray();
            quality -= 12;
        }
        return out;
    }

    /** Decode + downscale + re-encode a picked image to a modest JPEG. */
    private byte[] readScaledJpeg(android.net.Uri uri, int maxPx) throws Exception {
        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
            android.graphics.BitmapFactory.Options bounds =
                    new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            byte[] all = readAll(in);
            android.graphics.BitmapFactory.decodeByteArray(all, 0, all.length, bounds);
            int sample = 1;
            int big = Math.max(bounds.outWidth, bounds.outHeight);
            while (big / sample > maxPx * 2) {
                sample *= 2;
            }
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inSampleSize = sample;
            android.graphics.Bitmap bmp =
                    android.graphics.BitmapFactory.decodeByteArray(all, 0, all.length, o);
            if (bmp == null) {
                throw new Exception("could not read image");
            }
            // Rotate the pixels to match the source's EXIF orientation, then
            // re-encode - otherwise the tag is lost and the photo ships sideways.
            bmp = applyExifOrientation(bmp, all);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, bos);
            return bos.toByteArray();
        }
    }

    /** Apply the JPEG's EXIF orientation to the decoded bitmap so it is upright.
     *  Best-effort: on any failure the original bitmap is returned unchanged. */
    private static android.graphics.Bitmap applyExifOrientation(
            android.graphics.Bitmap zBmp, byte[] zJpeg) {
        try {
            androidx.exifinterface.media.ExifInterface exif =
                    new androidx.exifinterface.media.ExifInterface(
                            new java.io.ByteArrayInputStream(zJpeg));
            int o = exif.getAttributeInt(
                    androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL);
            android.graphics.Matrix m = new android.graphics.Matrix();
            switch (o) {
                case androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90:
                    m.postRotate(90);
                    break;
                case androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180:
                    m.postRotate(180);
                    break;
                case androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270:
                    m.postRotate(270);
                    break;
                case androidx.exifinterface.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                    m.postScale(-1f, 1f);
                    break;
                case androidx.exifinterface.media.ExifInterface.ORIENTATION_FLIP_VERTICAL:
                    m.postScale(1f, -1f);
                    break;
                case androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSPOSE:
                    m.postRotate(90);
                    m.postScale(-1f, 1f);
                    break;
                case androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSVERSE:
                    m.postRotate(270);
                    m.postScale(-1f, 1f);
                    break;
                default:
                    return zBmp;   // normal / undefined - nothing to do
            }
            android.graphics.Bitmap rotated = android.graphics.Bitmap.createBitmap(
                    zBmp, 0, 0, zBmp.getWidth(), zBmp.getHeight(), m, true);
            if (rotated != zBmp) {
                zBmp.recycle();
            }
            return rotated;
        } catch (Exception e) {
            return zBmp;
        }
    }

    private static byte[] readAll(java.io.InputStream in) throws Exception {
        return com.eurobuddha.maxima.app.chat.PhotoInput.read(in);
    }

    /**
     * We are singleTop, so tapping a notification for a DIFFERENT conversation
     * while this screen is open delivers a new intent instead of a new
     * activity. Without this the old thread stays on screen under the new
     * notification's name - you tap Bob and get Alice, and the message you type
     * next goes to Alice.
     */
    @Override
    protected void onNewIntent(android.content.Intent zIntent) {
        super.onNewIntent(zIntent);
        if (mSharedFiles != null) mSharedFiles.close();
        if (mFileUi != null) { mFileUi.detach(); mFileUi = null; }
        setIntent(zIntent);
        String previous = mConversation;
        if (!adopt(zIntent)) {
            return;
        }
        mSharedFiles = sharedFiles(null);
        if (!previous.equals(mConversation)) {
            setReply(null);
            ChatEngine chat = MaximaService.chat();
            if (chat != null) {
                chat.markRead(previous);
            }
            // New conversation: drop the old thread's decoded bitmaps (they
            // accumulated across every notification-opened chat) and stop any
            // voice note still playing from the previous thread.
            mImageCache.evictAll();
            mImageFetching.clear();
            stopAudio();
            mRows.clear();
            mMsgCount = 0;
            mAdapter.notifyDataSetChanged();
        }
        ChatHub.setForeground(mConversation);
        ChatNotifier.clear(this, mConversation);
        if (chatOrNull() != null) {
            chatOrNull().markRead(mConversation);
        }
        render();
    }

    private ChatEngine chatOrNull() {
        return MaximaService.chat();
    }

    /** Read the conversation out of an intent. False if there is not one. */
    private boolean adopt(android.content.Intent zIntent) {
        String c = zIntent == null ? null : zIntent.getStringExtra(EXTRA_CONVERSATION);
        if (zIntent != null && zIntent.hasExtra(EXTRA_SCROLL_TO)) {
            mScrollTo = zIntent.getStringExtra(EXTRA_SCROLL_TO);
        }
        if (c == null || c.trim().isEmpty()) {
            return false;
        }
        mConversation = c.trim();
        return true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        ChatHub.setForeground(mConversation);
        ChatHub.register(this);
        ChatNotifier.clear(this, mConversation);

        ChatEngine chat = MaximaService.chat();
        if (chat != null) {
            // Reading it IS marking it read. Whether the other side is told is
            // their setting, not this screen's business.
            chat.markRead(mConversation);
        }
        render();
        applyScrollTo();
        mHandler.postDelayed(mPayWatch, 3_000);
        mLock.onResume();
    }

    @Override
    protected void onStop() {
        stopAudio();
        super.onStop();
        mLock.onStop();
    }

    @Override
    protected void onPause() {
        super.onPause();
        ChatHub.setForeground("");
        ChatHub.unregister(this);
        mHandler.removeCallbacks(mRender);
        mHandler.removeCallbacks(mPayWatch);
        final ChatEngine chat = MaximaService.chat();
        if (chat != null) {
            chat.markRead(mConversation);
            // flushState() rewrites+fsyncs the whole messages file (with
            // embedded media) once per dirty entry - NEVER on the main thread,
            // or back-navigation freezes/ANRs. Off-thread; the heartbeat also
            // flushes, so a missed one here is harmless.
            new Thread(() -> {
                try {
                    chat.flushState();
                } catch (Exception ignored) {
                }
            }, "chat-flush").start();
        }
    }

    @Override
    protected void onSaveInstanceState(android.os.Bundle zOut) {
        super.onSaveInstanceState(zOut);
        if (mSharedFiles != null) mSharedFiles.save(zOut);
        if (mCaptureUri != null) {
            zOut.putString("capture_uri", mCaptureUri.toString());
        }
    }

    @Override
    protected void onRestoreInstanceState(android.os.Bundle zIn) {
        super.onRestoreInstanceState(zIn);
        String u = zIn.getString("capture_uri");
        if (u != null) {
            mCaptureUri = android.net.Uri.parse(u);
        }
    }

    @Override
    protected void onDestroy() {
        if (mFileUi != null) mFileUi.detach();
        if (mPhotoViewer != null) mPhotoViewer.dismiss();
        super.onDestroy();
        // Rotation/OS-kill of the record dialog would otherwise leak the
        // MediaRecorder + mic; close it defensively.
        VoiceNote rec = mActiveRecorder;
        if (rec != null) {
            rec.cancel();
            mActiveRecorder = null;
        }
        stopAudio();
        if (mSender != null) {
            mSender.close();
            mSender = null;
        }
    }

    // ---------------------------------------------------------------

    /** Search handed us a message id: jump there once, with a brief pulse. */
    private void applyScrollTo() {
        if (mScrollTo == null) {
            return;
        }
        final String target = mScrollTo;
        mScrollTo = null;
        mList.post(() -> {
            int i = rowIndexOf(target);
            if (i < 0) {
                return;
            }
            mList.scrollToPosition(i);
            mList.postDelayed(() -> {
                androidx.recyclerview.widget.RecyclerView.ViewHolder vh =
                        mList.findViewHolderForAdapterPosition(rowIndexOf(target));
                if (vh != null) {
                    View v = vh.itemView;
                    v.setAlpha(0.25f);
                    v.animate().alpha(1f).setDuration(650).start();
                }
            }, 120);
        });
    }

    private void render() {
        com.eurobuddha.maxima.core.ChatPort node = MaximaService.port();
        ChatEngine chat = MaximaService.chat();
        if (node == null || chat == null) {
            return;
        }
        String name = Names.of(node, chat, mConversation);
        mTitle.setText(name);
        com.eurobuddha.maxima.app.ui.Avatars.apply(mAvatar, mConversation, name);

        Group g = chat.group(mConversation);
        if (g != null) {
            String members = Language.quantity(this, R.plurals.l10n_chat_members, g.size(), g.size());
            mSubtitle.setText(g.isAdmin(node.publicKeyHex()) ? tr(R.string.l10n_android_chat_members_admin, members) : members);
            mSubtitle.setTextColor(getColor(R.color.ux_subtext));
        } else {
            Contact c = node.contact(mConversation);
            String presence = c == null || c.lastSeen <= 0 ? "" : com.eurobuddha.maxima.app.ui.Presence.online(c.lastSeen)
                    ? tr(R.string.l10n_presence_online) : tr(R.string.l10n_presence_last_seen, Language.ago(System.currentTimeMillis() - c.lastSeen));
            if (c == null) {
                mSubtitle.setText(tr(R.string.l10n_contacts_not_added));
                mSubtitle.setTextColor(getColor(R.color.ux_subtext));
            } else if (!presence.isEmpty()) {
                mSubtitle.setText(presence);
                mSubtitle.setTextColor(getColor(
                        com.eurobuddha.maxima.app.ui.Presence.online(c.lastSeen)
                                ? R.color.ux_success : R.color.ux_subtext));
            } else {
                mSubtitle.setText(c.primaryAddress() == null
                        ? tr(R.string.l10n_contacts_no_address) : tr(R.string.l10n_contacts_unreached));
                mSubtitle.setTextColor(getColor(R.color.ux_subtext));
            }
        }

        List<ChatEngine.Entry> conv = chat.conversation(mConversation);
        conv.sort((a, b) -> Long.compare(a.time, b.time));

        // Only follow the bottom if we were ALREADY at the bottom. Jumping to
        // the newest message on every receipt drags the user out of the history
        // they are scrolled back reading, which a burst of group ticks would do
        // several times a second.
        LinearLayoutManager lm = (LinearLayoutManager) mList.getLayoutManager();
        boolean atBottom = mRows.isEmpty()
                || (lm != null && lm.findLastVisibleItemPosition() >= mRows.size() - 1);
        boolean grew = conv.size() > mMsgCount;

        // Rebuild the row list: a date separator whenever the day changes, and
        // per-message cluster flags (a run from one sender within CLUSTER_GAP_MS
        // is drawn as one group - tail + timestamp only on the last of the run).
        mRows.clear();
        long lastDay = Long.MIN_VALUE;
        for (int i = 0; i < conv.size(); i++) {
            ChatEngine.Entry e = conv.get(i);
            long day = dayStart(e.time);
            if (day != lastDay) {
                mRows.add(Row.date(dayLabel(e.time)));
                lastDay = day;
            }
            ChatEngine.Entry prev = i > 0 ? conv.get(i - 1) : null;
            ChatEngine.Entry next = i < conv.size() - 1 ? conv.get(i + 1) : null;
            Row r = Row.msg(e);
            r.firstInCluster = !sameCluster(prev, e);
            r.lastInCluster = !sameCluster(e, next);
            mRows.add(r);
        }
        mMsgCount = conv.size();
        if (conv.isEmpty()) {
            mEmpty.setText(g != null
                    ? tr(R.string.l10n_android_chat_empty_group, name)
                    : tr(R.string.l10n_android_chat_empty_chat, name));
            mEmpty.setVisibility(View.VISIBLE);
        } else {
            mEmpty.setVisibility(View.GONE);
        }
        mAdapter.notifyDataSetChanged();
        if (!mRows.isEmpty() && (atBottom || (grew && mLastSendWasMine))) {
            mList.scrollToPosition(mRows.size() - 1);
        }
        mLastSendWasMine = false;
        mList.post(this::updateScrollFab);
    }

    /** Show the jump-to-latest button only while scrolled up the history. */
    private void updateScrollFab() {
        LinearLayoutManager lm = (LinearLayoutManager) mList.getLayoutManager();
        if (lm == null || mScrollBottom == null) {
            return;
        }
        boolean atBottom = mRows.isEmpty()
                || lm.findLastVisibleItemPosition() >= mRows.size() - 1;
        mScrollBottom.setVisibility(atBottom ? View.GONE : View.VISIBLE);
    }

    /** Two messages cluster if the same sender sent them close in time on the
     *  same day (a date separator between them already breaks the day). */
    private static boolean sameCluster(ChatEngine.Entry a, ChatEngine.Entry b) {
        if (a == null || b == null) {
            return false;
        }
        return a.mine == b.mine
                && a.sender.equals(b.sender)
                && dayStart(a.time) == dayStart(b.time)
                && b.time - a.time < CLUSTER_GAP_MS;
    }

    private static long dayStart(long zMillis) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(zMillis);
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    /** Selected-language relative day, weekday within a week, or full date. */
    private String dayLabel(long zMillis) {
        return Language.dayLabel(this, zMillis, true);
    }

    private int dp(int zDp) {
        return Math.round(zDp * getResources().getDisplayMetrics().density);
    }

    private void send() {
        String text = mInput.getText().toString().trim();
        if (text.isEmpty()) {
            return;
        }
        com.eurobuddha.maxima.core.ChatPort node = MaximaService.port();
        ChatEngine chat = MaximaService.chat();
        if (node == null || chat == null) {
            toast(tr(R.string.l10n_native_chat_transport_stopped));
            return;
        }
        final Group g = chat.group(mConversation);
        final Contact c = g == null ? node.contact(mConversation) : null;
        if (g == null && c == null) {
            toast(tr(R.string.l10n_desktop_chat_not_contact));
            return;
        }
        final ChatEngine.Entry reply = mReplyTo;
        final String parent = reply == null ? "" : reply.id;
        final String conversation = mConversation;
        mInput.setText("");
        setReply(null);
        mLastSendWasMine = true;
        // Sending opens sockets - one per member for a group.
        new Thread(() -> {
            try {
                if (g != null) {
                    chat.sendGroup(g.id, text, parent);
                } else {
                    chat.send(c, text, parent);
                }
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (conversation.equals(mConversation) && mInput.length() == 0 && mReplyTo == null) {
                        mInput.setText(text);
                        setReply(reply);
                    }
                    toast(tr(R.string.l10n_wallet_send_failed, e.getMessage()));
                });
            }
            runOnUiThread(this::render);
        }, "chat-send").start();
        render();
    }

    /** Group roster, or the contact's addresses. */
    private void showInfo() {
        com.eurobuddha.maxima.core.ChatPort node = MaximaService.port();
        ChatEngine chat = MaximaService.chat();
        if (node == null || chat == null) {
            return;
        }
        Group g = chat.group(mConversation);
        Language.TextBuilder sb = new Language.TextBuilder();
        if (g != null) {
            sb.append(Language.msg(R.string.l10n_desktop_chat_members)).append("\n");
            for (String m : g.members()) {
                sb.append("  ").append(Names.contact(node, m));
                if (g.isAdmin(m)) {
                    sb.append("   (").append(Language.msg(R.string.l10n_chat_admin)).append(")");
                }
                sb.append('\n');
            }
            sb.append("\n").append(Language.msg(R.string.l10n_desktop_chat_group_help));
        } else {
            Contact c = node.contact(mConversation);
            if (c == null) {
                sb.append(Language.msg(R.string.l10n_desktop_chat_not_contact));
            } else {
                sb.append(c.name).append('\n').append(c.publicKey).append("\n\n").append(Language.msg(R.string.l10n_native_contacts_addresses)).append("\n");
                for (String a : c.addresses) {
                    sb.append("  ").append(a).append('\n');
                }
            }
        }
        AlertDialog.Builder b = new LanguageDialog(this)
                .setTitle(Names.of(node, chat, mConversation))
                .setMessage(sb.build())
                .setPositiveButton(Language.msg(R.string.l10n_language_close), null)
                .setNegativeButton(Language.msg(R.string.l10n_android_chat_ticks_help), (d, w) ->
                        com.eurobuddha.maxima.app.ui.Explain.show(this, "ticks"));
        if (g != null && g.isAdmin(node.publicKeyHex())) {
            b.setNeutralButton(Language.msg(R.string.l10n_desktop_chat_edit_members), (d, w) -> editMembers(g));
        }
        b.show();
    }

    /** Only an admin gets here, and only an admin is obeyed at the other end. */
    private void editMembers(Group zGroup) {
        com.eurobuddha.maxima.core.ChatPort node = MaximaService.port();
        List<Contact> contacts = node.contacts();
        String[] labels = new String[contacts.size()];
        boolean[] checked = new boolean[contacts.size()];
        for (int i = 0; i < contacts.size(); i++) {
            labels[i] = contacts.get(i).name + "  " + Names.shorten(contacts.get(i).publicKey);
            checked[i] = zGroup.isMember(contacts.get(i).publicKey);
        }
        new LanguageDialog(this)
                .setTitle(Language.msg(R.string.l10n_desktop_chat_members))
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) ->
                        checked[which] = isChecked)
                .setNegativeButton(Language.msg(R.string.l10n_common_cancel), null)
                .setPositiveButton(Language.msg(R.string.l10n_common_save), (d, w) -> {
                    int picked = 0;
                    for (boolean b : checked) if (b) picked++;
                    if (picked + 1 > com.eurobuddha.maxima.core.chat.Group.MAX_MEMBERS) {
                        toast(Language.count(R.plurals.l10n_android_chat_group_limit, com.eurobuddha.maxima.core.chat.Group.MAX_MEMBERS).toString());
                        return;
                    }
                    for (int i = 0; i < contacts.size(); i++) {
                        if (checked[i]) {
                            zGroup.addMember(contacts.get(i).publicKey);
                        } else {
                            zGroup.removeMember(contacts.get(i).publicKey);
                        }
                    }
                    // We must stay in our own group, and stay its admin.
                    zGroup.addAdmin(node.publicKeyHex());
                    new Thread(() -> {
                        try {
                            MaximaService.chat().updateGroup(zGroup);
                        } catch (Exception e) {
                            runOnUiThread(() -> toast(tr(R.string.l10n_native_chat_operation_failed, e.getMessage())));
                        }
                        runOnUiThread(this::render);
                    }, "update-group").start();
                })
                .show();
    }

    private String replyName(ChatEngine.Entry entry) {
        return entry.mine ? tr(R.string.l10n_notification_you) : Names.contact(MaximaService.port(), entry.sender);
    }

    private void setReply(ChatEngine.Entry entry) {
        mReplyTo = entry;
        ChatReplyView.compose(mReplyComposer, entry == null ? null : replyName(entry),
                entry == null ? null : entry.body, () -> setReply(null));
        if (entry != null) mInput.requestFocus();
    }

    /** Long-press a message to reply, copy, or see its details. */
    private void showMessageMenu(ChatEngine.Entry e) {
        boolean media = com.eurobuddha.maxima.core.chat.ChatMedia.isMedia(e.body);
        final String copyText = media
                ? (com.eurobuddha.maxima.core.chat.ChatMedia.mime(e.body).startsWith("audio/") ? ""
                        : com.eurobuddha.maxima.core.chat.ChatMedia.caption(e.body))
                : com.eurobuddha.maxima.core.chat.ChatContact.isCard(e.body)
                        ? com.eurobuddha.maxima.core.chat.ChatContact.address(e.body)
                : com.eurobuddha.maxima.core.chat.ChatPay.isPayment(e.body)
                        ? com.eurobuddha.maxima.core.chat.ChatPay.preview(e.body) : e.body;
        final int copyLabel = media ? R.string.l10n_chat_copy_caption : com.eurobuddha.maxima.core.chat.ChatContact.isCard(e.body)
                ? R.string.l10n_chat_copy_contact : R.string.l10n_chat_copy_message;
        final boolean haveImage = media && mImageCache.get(e.id) != null;
        final String txid = com.eurobuddha.maxima.core.chat.ChatPay.isPayment(e.body)
                ? com.eurobuddha.maxima.core.chat.ChatPay.txid(e.body) : "";
        final List<Integer> items = new ArrayList<>();
        items.add(R.string.l10n_board_reply);
        if (copyText != null && !copyText.isEmpty()) {
            items.add(copyLabel);
        }
        if (!txid.isEmpty()) {
            items.add(R.string.l10n_desktop_chat_copy_tx);
        }
        if (haveImage) {
            items.add(R.string.l10n_android_chat_save_photo);
            items.add(R.string.l10n_android_chat_share_photo);
        }
        items.add(R.string.l10n_desktop_chat_info);
        new LanguageDialog(this)
                .actions(items, (d, which) -> {
                    int choice = items.get(which);
                    if (choice == R.string.l10n_board_reply) {
                        setReply(e);
                    } else if (copyLabel == choice) {
                        android.content.ClipboardManager cm =
                                getSystemService(android.content.ClipboardManager.class);
                        cm.setPrimaryClip(
                                android.content.ClipData.newPlainText("message", copyText));
                        toast(tr(R.string.l10n_common_copied));
                    } else if (R.string.l10n_desktop_chat_copy_tx == choice) {
                        // The FULL txid - it exists to be pasted into an explorer.
                        android.content.ClipboardManager cm =
                                getSystemService(android.content.ClipboardManager.class);
                        cm.setPrimaryClip(
                                android.content.ClipData.newPlainText("txid", txid));
                        toast(tr(R.string.l10n_android_chat_tx_copied));
                    } else if (R.string.l10n_android_chat_save_photo == choice) {
                        saveImage(e.id);
                    } else if (R.string.l10n_android_chat_share_photo == choice) {
                        shareImage(e.id);
                    } else {
                        showMessageInfo(e);
                    }
                })
                .show();
    }

    private void showMessageInfo(ChatEngine.Entry e) {
        Language.TextBuilder sb = new Language.TextBuilder();
        sb.append(e.mine ? Language.msg(R.string.l10n_notification_you) : Names.contact(MaximaService.port(), e.sender)).append('\n');
        sb.append(Language.stamp(e.time, "yMMMdHm"));
        if (e.mine) {
            sb.append("\n\n").append(Language.msg(R.string.l10n_desktop_chat_status, stateWord(e.state)));
        }
        // A payment carries a transaction id - show it IN FULL (it is the only
        // way to look the payment up on-chain), never shortened.
        final String txid = com.eurobuddha.maxima.core.chat.ChatPay.isPayment(e.body)
                ? com.eurobuddha.maxima.core.chat.ChatPay.txid(e.body) : "";
        if (!txid.isEmpty()) {
            sb.append("\n\n").append(Language.msg(R.string.l10n_desktop_chat_transaction, txid));
        }
        AlertDialog.Builder b = new LanguageDialog(this)
                .setTitle(Language.msg(R.string.l10n_chat_message))
                .setMessage(sb.build())
                .setPositiveButton(Language.msg(R.string.l10n_language_close), null);
        if (!txid.isEmpty()) {
            b.setNeutralButton(Language.msg(R.string.l10n_android_chat_copy_tx), (d, w) -> {
                android.content.ClipboardManager cm =
                        getSystemService(android.content.ClipboardManager.class);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("txid", txid));
                toast(tr(R.string.l10n_android_chat_tx_copied));
            });
        }
        b.show();
    }

    private CharSequence stateWord(String zState) {
        if (Receipt.FAILED.equals(zState)) {
            return Language.msg(R.string.l10n_android_chat_failed_send);
        }
        if (Receipt.READ.equals(zState)) {
            return Language.msg(R.string.l10n_android_chat_read);
        }
        if (Receipt.DELIVERED.equals(zState)) {
            return Language.msg(R.string.l10n_android_chat_delivered);
        }
        if (Receipt.SENT.equals(zState)) {
            return Language.msg(R.string.l10n_android_chat_sent_relay);
        }
        return Language.msg(R.string.l10n_android_chat_sending);
    }

    /** A shared contact card: who, their full address (RULE 1: never shortened), and the hint. */
    private CharSequence contactCardText(ChatEngine.Entry e) {
        String name = com.eurobuddha.maxima.core.chat.ChatContact.name(e.body);
        String addr = com.eurobuddha.maxima.core.chat.ChatContact.address(e.body);
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
        String head = "👤 " + (name.isEmpty() ? tr(R.string.l10n_contacts_unnamed) : name) + "\n" + tr(R.string.l10n_contacts_shared);
        sb.append(head);
        sb.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 2, head.indexOf('\n'),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append("\n\n").append(addr);
        int a0 = sb.length() - addr.length();
        sb.setSpan(new android.text.style.RelativeSizeSpan(0.8f), a0, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new android.text.style.TypefaceSpan("monospace"), a0, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append("\n\n").append(tr(R.string.l10n_android_chat_add_hint));
        return sb;
    }

    private void offerAddContact(ChatEngine.Entry e) {
        final String name = com.eurobuddha.maxima.core.chat.ChatContact.name(e.body);
        final String addr = com.eurobuddha.maxima.core.chat.ChatContact.address(e.body);
        if (addr.isEmpty()) {
            toast(tr(R.string.l10n_android_chat_card_address));
            return;
        }
        new LanguageDialog(this)
                .setTitle(name.isEmpty() ? Language.msg(R.string.l10n_android_chat_add_unnamed) : Language.msg(R.string.l10n_android_chat_add_name, name))
                .setMessage(addr)
                .setPositiveButton(Language.msg(R.string.l10n_contacts_add), (dlg, w) -> new Thread(() -> {
                    com.eurobuddha.maxima.core.MaximaNode node = MaximaService.node();
                    boolean ok = false;
                    try { if (node != null) { node.introduce(addr, true); ok = true; } } catch (Exception ignored) { }
                    final boolean fok = ok;
                    runOnUiThread(() -> toast(fok ? tr(R.string.l10n_android_chat_intro_sent) : tr(R.string.l10n_android_chat_could_not_add)));
                }).start())
                .setNeutralButton(Language.msg(R.string.l10n_contacts_copy_address), (dlg, w) -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) { cm.setPrimaryClip(android.content.ClipData.newPlainText("Parlons address", addr)); toast(tr(R.string.l10n_native_contacts_address_copied)); }
                })
                .setNegativeButton(Language.msg(R.string.l10n_common_cancel), null)
                .show();
    }

    private String tr(int resource, Object... arguments) { return Language.text(this, resource, arguments); }

    private void toast(CharSequence zMsg) {
        Toast.makeText(this, zMsg, Toast.LENGTH_SHORT).show();
    }

    // ---- listener ----

    @Override
    public void onMessage(ChatEngine.Entry zEntry) {
        renderSoon();
        ChatEngine chat = MaximaService.chat();
        // A message arriving in the thread you are looking at is already read.
        if (chat != null && !zEntry.mine
                && mConversation.equals(zEntry.isGroup() ? zEntry.groupId : zEntry.peer)) {
            chat.markRead(mConversation);
        }
    }

    @Override
    public void onStateChanged(ChatEngine.Entry zEntry) {
        renderSoon();
    }

    @Override
    public void onGroupChanged(Group zGroup) {
        renderSoon();
    }

    // ---------------------------------------------------------------

    /**
     * Ticks, in the order the state machine can reach them.
     *
     * SENT is one tick and means only that a relay accepted the bytes - exactly
     * what classic Maxima can tell you. DELIVERED is two, and requires the
     * recipient's own reply.
     */
    private static String ticks(String zState) {
        if (Receipt.FAILED.equals(zState)) {
            return "✗";
        }
        if (Receipt.READ.equals(zState)) {
            return "✓✓";
        }
        if (Receipt.DELIVERED.equals(zState)) {
            return "✓✓";
        }
        if (Receipt.SENT.equals(zState)) {
            return "✓";
        }
        return "⋯";
    }

    private int tickColour(String zState) {
        if (Receipt.FAILED.equals(zState)) {
            return getColor(R.color.ux_error);
        }
        if (Receipt.READ.equals(zState)) {
            return getColor(R.color.ux_tick_read);
        }
        return getColor(R.color.ux_subtext);
    }

    /** Meta colour for a SENT bubble - it sits ON the green fill, so it must be
     *  dark ink to stay readable (blue read-ticks are invisible on green). The
     *  read/delivered/failed state is carried by the tick GLYPH itself
     *  (✓ / ✓✓ / ✗), not by colour. */
    /** Timestamp+ticks on a normal SENT bubble. The bubble is dark charcoal in
     *  both modes, so the meta must be LIGHT — the old hardcoded "dark ink"
     *  (written for the payment card) was near-invisible on it. */
    private int sentMetaColour(String zState) {
        if (Receipt.FAILED.equals(zState)) {
            return getColor(R.color.ux_error);
        }
        return getColor(R.color.ux_bubble_out_sub);
    }

    /** Timestamp on the PAYMENT card: the card is the accent colour (charcoal in
     *  light mode, near-white in night), so derive from ux_on_accent — the ink
     *  that is guaranteed readable on it — at slight transparency. A hardcoded
     *  dark ink was illegible on the light-mode charcoal card. */
    private int payMetaColour() {
        return (getColor(R.color.ux_on_accent) & 0x00FFFFFF) | 0xCC000000;
    }

    /** The two-line payment card text: a small direction line, then a big bold
     *  amount, then an optional memo. */
    private CharSequence paymentText(ChatEngine.Entry e) {
        String amt = com.eurobuddha.maxima.core.chat.ChatPay.amount(e.body);
        String tok = com.eurobuddha.maxima.core.chat.ChatPay.tokenName(e.body);
        String memo = com.eurobuddha.maxima.core.chat.ChatPay.memo(e.body);
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
        int hs = sb.length();
        sb.append(e.mine ? tr(R.string.l10n_desktop_chat_sent_payment) : tr(R.string.l10n_desktop_chat_received_payment));
        sb.setSpan(new android.text.style.RelativeSizeSpan(0.82f), hs, sb.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append('\n');
        int bs = sb.length();
        sb.append(amt).append(' ').append(tok);
        sb.setSpan(new android.text.style.RelativeSizeSpan(1.35f), bs, sb.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                bs, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (memo != null && !memo.isEmpty()) {
            sb.append('\n').append(memo);
        }
        // For a received payment, a live on-chain status: Pending until a coin
        // of this amount lands at our wallet, then Confirmed.
        if (!e.mine) {
            String tx = com.eurobuddha.maxima.core.chat.ChatPay.txid(e.body);
            boolean confirmed = !tx.isEmpty() && isPayConfirmed(tx);
            int st = sb.length();
            sb.append('\n').append(confirmed ? tr(R.string.l10n_android_chat_confirmed) : tr(R.string.l10n_android_chat_pending));
            sb.setSpan(new android.text.style.RelativeSizeSpan(0.82f), st, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    /** A rendered row: a date separator, or a message. */
    private static final class Row {
        static final int DATE = 0, MSG = 1;
        final int type;
        final ChatEngine.Entry entry;
        final String date;
        boolean firstInCluster, lastInCluster;

        private Row(int t, ChatEngine.Entry e, String d) {
            type = t;
            entry = e;
            date = d;
        }
        static Row date(String d) { return new Row(DATE, null, d); }
        static Row msg(ChatEngine.Entry e) { return new Row(MSG, e, null); }
    }

    private static final class DateVH extends RecyclerView.ViewHolder {
        final TextView pill;
        DateVH(View v, TextView p) { super(v); pill = p; }
    }

    private static final class MsgVH extends RecyclerView.ViewHolder {
        final LinearLayout row, bubble;
        final TextView who, body, meta;
        final View quote;
        final android.widget.ImageView image;
        final LinearLayout audio;
        final android.widget.ImageView audioBtn;
        final TextView audioTime;
        final WaveformView audioBar;
        MsgVH(View v) {
            super(v);
            row = v.findViewById(R.id.bubble_row);
            bubble = v.findViewById(R.id.bubble);
            quote = ChatReplyView.quote(bubble);
            who = v.findViewById(R.id.bubble_sender);
            body = v.findViewById(R.id.bubble_body);
            meta = v.findViewById(R.id.bubble_meta);
            image = v.findViewById(R.id.bubble_image);
            audio = v.findViewById(R.id.bubble_audio);
            audioBtn = v.findViewById(R.id.bubble_audio_btn);
            audioTime = v.findViewById(R.id.bubble_audio_time);
            audioBar = v.findViewById(R.id.bubble_audio_bar);
        }
    }

    private void bindMessage(MsgVH h, Row r) {
        ChatEngine.Entry e = r.entry;
        ChatEngine chat = MaximaService.chat();
        ChatEngine.Entry parent = chat == null ? null : chat.replyTarget(mConversation, e.replyTo);
        ChatReplyView.show(h.quote, e.replyTo, parent == null ? null : replyName(parent),
                parent == null ? null : parent.body,
                getColor(e.mine ? R.color.ux_bubble_out_text : R.color.ux_bubble_in_text), () -> {
                    ChatReplyView.jumpTo(mList, rowIndexOf(e.replyTo));
                });
        h.body.setOnClickListener(null);
        ChatLinkText.reset(h.body);
        h.body.setTextIsSelectable(!com.eurobuddha.maxima.core.chat.ChatFile.isFile(e.body));
        h.body.setClickable(false);
        h.bubble.setOnLongClickListener(v -> {
            showMessageMenu(e);
            return true;
        });
        // A shared contact is the one bubble a tap acts on: offer to add them.
        h.bubble.setOnClickListener(com.eurobuddha.maxima.core.chat.ChatContact.isCard(e.body)
                ? v -> offerAddContact(e) : null);
        h.bubble.setClickable(com.eurobuddha.maxima.core.chat.ChatContact.isCard(e.body) || h.bubble.isLongClickable());
        h.row.setGravity(e.mine ? Gravity.END : Gravity.START);
        // Tight within a cluster; a clear gap starting each new run.
        h.row.setPadding(dp(12), r.firstInCluster ? dp(7) : dp(1), dp(12), dp(1));
        // Tail on the LAST bubble of a run (nearest the timestamp, WhatsApp-
        // style); the rest fully rounded so a run reads as one group.
        boolean pay = com.eurobuddha.maxima.core.chat.ChatPay.isPayment(e.body);
        if (pay) {
            // A payment reads as its own accent card - money is not chat.
            h.bubble.setBackgroundResource(R.drawable.bubble_pay);
            h.who.setVisibility(View.GONE);
            h.image.setVisibility(View.GONE);
            h.image.setImageDrawable(null);
            h.audio.setVisibility(View.GONE);
            h.body.setVisibility(View.VISIBLE);
            com.eurobuddha.maxima.app.i18n.Language.setText(h.body, paymentText(e));
            h.body.setTextColor(getColor(R.color.ux_on_accent));
            h.body.setTextIsSelectable(false);
        } else {
            // WhatsApp tails the FIRST bubble of a run on its top-outer corner.
            int bg = e.mine
                    ? (r.firstInCluster ? R.drawable.bubble_out : R.drawable.bubble_out_mid)
                    : (r.firstInCluster ? R.drawable.bubble_in : R.drawable.bubble_in_mid);
            h.bubble.setBackgroundResource(bg);
            // Light ink on the charcoal sent bubble; theme text on the received one.
            h.body.setTextColor(getColor(
                    e.mine ? R.color.ux_bubble_out_text : R.color.ux_bubble_in_text));

            // In a group, name the sender once at the top of their run.
            if (!e.mine && e.isGroup() && r.firstInCluster) {
                h.who.setVisibility(View.VISIBLE);
                h.who.setText(Names.contact(MaximaService.port(), e.sender));
            } else {
                h.who.setVisibility(View.GONE);
            }

            if (com.eurobuddha.maxima.core.chat.ChatFile.isFile(e.body)) {
                h.audio.setVisibility(View.GONE); h.image.setVisibility(View.GONE); h.image.setImageDrawable(null);
                h.body.setVisibility(View.VISIBLE); com.eurobuddha.maxima.app.i18n.Language.setText(h.body, PrivateFileUi.label(e.body));
                h.body.setOnClickListener(v -> fileUi().showBody(e.body));
                h.bubble.setOnClickListener(v -> fileUi().showBody(e.body));
            } else if (com.eurobuddha.maxima.core.chat.ChatContact.isCard(e.body)) {
                h.audio.setVisibility(View.GONE);
                h.image.setVisibility(View.GONE);
                h.image.setImageDrawable(null);
                h.body.setVisibility(View.VISIBLE);
                com.eurobuddha.maxima.app.i18n.Language.setText(h.body, contactCardText(e));
            } else if (com.eurobuddha.maxima.core.chat.ChatMedia.isMedia(e.body)) {
                String mime = com.eurobuddha.maxima.core.chat.ChatMedia.mime(e.body);
                if (mime.startsWith("audio")) {
                    h.image.setVisibility(View.GONE);
                    h.image.setImageDrawable(null);
                    h.body.setVisibility(View.GONE);
                    h.audio.setVisibility(View.VISIBLE);
                    bindAudio(h, e);
                } else {
                    h.audio.setVisibility(View.GONE);
                    String cap = com.eurobuddha.maxima.core.chat.ChatMedia.caption(e.body);
                    com.eurobuddha.maxima.app.i18n.Language.setText(h.body, cap);
                    h.body.setVisibility(cap.isEmpty() ? View.GONE : View.VISIBLE);
                    h.image.setVisibility(View.VISIBLE);
                    bindImage(h.image, e.body, e.id);
                }
            } else {
                h.audio.setVisibility(View.GONE);
                h.image.setVisibility(View.GONE);
                h.image.setImageDrawable(null);
                h.body.setVisibility(View.VISIBLE);
                com.eurobuddha.maxima.app.i18n.Language.setText(h.body, e.body);
            }
        }

        if (!pay && !com.eurobuddha.maxima.core.chat.ChatFile.isFile(e.body)
                && !com.eurobuddha.maxima.core.chat.ChatContact.isCard(e.body)
                && h.body.getVisibility() == View.VISIBLE) {
            ChatLinkText.bind(h.body, h.body.getText().toString(), () -> showMessageMenu(e));
        }

        // Timestamp + ticks only on the last of a run (iMessage-style).
        if (r.lastInCluster) {
            h.meta.setVisibility(View.VISIBLE);
            String stamp = Language.date(e.time, "Hm");
            if (e.mine) {
                h.meta.setText(stamp + "  " + ticks(e.state));
                h.meta.setTextColor(pay ? payMetaColour() : sentMetaColour(e.state));
            } else {
                // A message that took its time shows BOTH clocks - the sender's
                // send time (what the thread sorts by) and when it actually
                // reached this device. Same-minute deliveries stay a single
                // stamp; the second clock appears only when it tells you
                // something ("sent 13:56 · arrived 14:02").
                if (e.arrived > 0 && e.arrived - e.time >= 60_000) {
                    h.meta.setText(tr(R.string.l10n_desktop_chat_late_delivery, stamp, Language.date(e.arrived, "Hm")));
                } else {
                    h.meta.setText(stamp);
                }
                // On the accent payment card, grey is unreadable - use its ink.
                h.meta.setTextColor(pay ? payMetaColour() : getColor(R.color.ux_subtext));
            }
        } else {
            h.meta.setVisibility(View.GONE);
        }
    }

    private final class Adapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        @Override
        public int getItemViewType(int position) {
            return mRows.get(position).type;
        }

        @Override
        public int getItemCount() {
            return mRows.size();
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            if (viewType == Row.DATE) {
                LinearLayout wrap = new LinearLayout(ChatActivity.this);
                wrap.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                wrap.setGravity(Gravity.CENTER_HORIZONTAL);
                wrap.setPadding(0, dp(10), 0, dp(6));
                TextView pill = new TextView(ChatActivity.this);
                pill.setBackgroundResource(R.drawable.pill);
                pill.setPadding(dp(12), dp(3), dp(12), dp(3));
                pill.setTextSize(11);
                pill.setTextColor(getColor(R.color.ux_subtext));
                wrap.addView(pill);
                return new DateVH(wrap, pill);
            }
            View v = LayoutInflater.from(ChatActivity.this)
                    .inflate(R.layout.item_message, parent, false);
            return new MsgVH(v);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            Row r = mRows.get(position);
            if (r.type == Row.DATE) {
                ((DateVH) holder).pill.setText(r.date);
            } else {
                bindMessage((MsgVH) holder, r);
            }
        }
    }
    @Override
    public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        Language.configurationChanged(this);
        if (mAdapter != null) render();
    }

}
