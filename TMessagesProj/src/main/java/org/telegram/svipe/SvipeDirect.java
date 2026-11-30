package org.telegram.svipe;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.text.TextUtils;
import android.util.Base64;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.LaunchActivity;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Locale;

/**
 * "Send via Svipe" — 1:1 text messages that travel through OUR backend only ({@code /v1/direct}),
 * never through Telegram. Phase 1 of the Telegram-independent transport: no WebSocket, the client polls.
 *
 * <p><b>How a message lives on the device.</b> Rows sit in our own {@code svipe_direct_messages} table
 * (created lazily, so no Telegram DB-version step to collide with upstream). Each message is shown as a
 * Telegram <i>ephemeral</i> message: its id carries the ephemeral bits, so the chat sorts it by date
 * among real messages, never sends a read receipt for it, and draws the "*" hint row above it — which
 * {@code ChatMessageCell} relabels "via Svipe" for these. The id is derived from the sender's
 * {@code client_id}, so both participants (and every reinstall) give the same message the same id and
 * replies between Svipe messages resolve on both sides.
 *
 * <p><b>Trust.</b> The body is the sender's serialized message, but only text, entities and a reply to
 * another Svipe message are kept; sender, chat and date come from the server's columns.
 */
public class SvipeDirect {

    static final int STATE_PENDING = 0;
    static final int STATE_SENT = 1;
    static final int STATE_DELETED = 2;

    private static final String PREF_CURSOR = "svipe_direct_cursor";
    private static final String CHANNEL_ID = "svipe_direct";

    private static final long POLL_CHAT_MS = 4_000;        // the chat with this peer is on screen
    private static final long POLL_FOREGROUND_MS = 20_000; // app open, other screen
    private static final long POLL_BACKGROUND_MS = 60_000; // process alive in the background

    private static final boolean[] tableReady = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
    private static final boolean[] syncing = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
    private static final boolean[] syncAgain = new boolean[UserConfig.MAX_ACCOUNT_COUNT];

    private static volatile long openDialogId;
    private static volatile boolean appResumed;
    private static boolean loopStarted;

    // ---- pure helpers (JVM-testable) ----

    /** A fresh 128-bit idempotency key, 32 lowercase hex chars (the server's format). */
    static String newClientId() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(32);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    /** The 28-bit body of the ephemeral id both sides derive from the client id; never 0. */
    static int midBody(String clientId) {
        int v = (int) (Long.parseLong(clientId.substring(0, 7), 16) & 0x0FFFFFFFL);
        return v == 0 ? 1 : v;
    }

    static int localMid(String clientId) {
        return MessageObject.ephemeralMessageIdPack(midBody(clientId));
    }

    // ---- who can be written to ----

    /** Private chats with a real person (or Saved Messages): no bots, not service/deleted accounts. */
    public static boolean canSendTo(int account, long dialogId) {
        if (dialogId < 0) {
            // Groups (any) and channels where I can post. The audience is my view of the member list.
            TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
            if (chat == null || ChatObject.isNotInChat(chat) || ChatObject.isMonoForum(chat)) {
                return false;
            }
            return !ChatObject.isChannel(chat) || chat.megagroup || ChatObject.canPost(chat);
        }
        if (dialogId == 0) {
            return false;
        }
        TLRPC.User user = MessagesController.getInstance(account).getUser(dialogId);
        // Saved Messages (myself) included: the server keeps one row, from = to = me.
        return user != null && !user.bot && !UserObject.isDeleted(user)
                && !UserObject.isService(user.id);
    }

    /** Telegram's dialog id of a chat -> the Bot-API style id the server stores (-chat / -(1e12 + channel)). */
    static long botApiChatId(int account, long dialogId) {
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        return chat != null && !ChatObject.isChannel(chat) ? dialogId : -(1_000_000_000_000L - dialogId);
    }

    /** The reverse of {@link #botApiChatId}. */
    static long dialogFromBotApi(long chatId) {
        return chatId <= -1_000_000_000_000L ? -(-chatId - 1_000_000_000_000L) : chatId;
    }

    public static boolean isDirect(MessageObject m) {
        return m != null && m.messageOwner != null && m.messageOwner.svipeDirect;
    }

    // ---- sending ----

    /**
     * Send {@code text} to {@code dialogId} through Svipe. The message appears in the chat at once
     * (pending in the local outbox) and is delivered by the next sync tick, which retries until the
     * server answers — the server de-duplicates by client id.
     */
    public static void send(int account, long dialogId, CharSequence[] text, ArrayList<TLRPC.MessageEntity> entities,
                            MessageObject replyTo) {
        if (!canSendTo(account, dialogId) || text == null || text.length == 0 || TextUtils.isEmpty(text[0])) {
            return;
        }
        final String clientId = newClientId();
        final long me = UserConfig.getInstance(account).getClientUserId();
        int replyMid = replyTo != null && isDirect(replyTo) ? replyTo.getId() : 0;
        TLRPC.TL_message msg = build(account, localMid(clientId), me, dialogId, true,
                ConnectionsManager.getInstance(account).getCurrentTime(), text[0].toString(), entities, replyMid, null);
        msg.svipeDirectClientId = clientId;
        enqueue(account, dialogId, clientId, msg);
    }

    /**
     * Send files to {@code dialogId} through Svipe (never Telegram). Each file becomes its own message;
     * {@code caption} goes on the first one. The messages appear once the file is hashed (a Uri is copied
     * first), then upload in the background and are delivered when their bytes are on the server.
     */
    public static void sendFiles(int account, long dialogId, ArrayList<String> paths, ArrayList<android.net.Uri> uris,
                                 CharSequence caption, ArrayList<TLRPC.MessageEntity> entities, MessageObject replyTo) {
        ArrayList<SvipeDirectFiles.Source> sources = new ArrayList<>();
        if (paths != null) {
            for (String p : paths) {
                if (!TextUtils.isEmpty(p)) {
                    sources.add(SvipeDirectFiles.Source.of(p, null));
                }
            }
        }
        if (uris != null) {
            for (android.net.Uri u : uris) {
                if (u != null) {
                    sources.add(SvipeDirectFiles.Source.of(null, u));
                }
            }
        }
        int replyMid = replyTo != null && isDirect(replyTo) ? replyTo.getId() : 0;
        sendSources(account, dialogId, sources, caption == null ? "" : caption.toString(), entities, replyMid, null);
    }

    static void sendSources(int account, long dialogId, ArrayList<SvipeDirectFiles.Source> sources, String caption,
                            ArrayList<TLRPC.MessageEntity> entities, int replyMid, TLRPC.MessageFwdHeader fwd) {
        if (!canSendTo(account, dialogId) || sources.isEmpty()) {
            return;
        }
        final boolean[] first = {true};
        SvipeDirectFiles.prepare(sources, (meta, file) -> {
            final String clientId = newClientId();
            final long me = UserConfig.getInstance(account).getClientUserId();
            String text = first[0] ? caption : "";
            ArrayList<TLRPC.MessageEntity> ents = first[0] ? entities : null;
            first[0] = false;
            TLRPC.TL_message msg = build(account, localMid(clientId), me, dialogId, true,
                    ConnectionsManager.getInstance(account).getCurrentTime(), text, ents, replyMid, fwd);
            msg.svipeDirectClientId = clientId;
            SvipeDirectFiles.attach(msg, meta);
            msg.attachPath = file.getAbsolutePath();
            SvipeDirectFiles.markUploadPending(clientId);
            enqueue(account, dialogId, clientId, msg, meta, file.getAbsolutePath());
            if (SvipeApkGuard.isApk(msg.media.document)) {
                SvipeApkGuard.onFileLoaded(account, msg.media.document, file, null);
            }
        });
    }

    /** Remove a message of mine the server will never take (file refused): this device only. */
    static void dropLocal(int account, long dialogId, String clientId) {
        final ArrayList<Integer> ids = new ArrayList<>();
        ids.add(localMid(clientId));
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account)
                .postNotificationName(NotificationCenter.messagesDeleted, ids, 0L, false, false, false, 0));
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                storage.getDatabase().executeFast(String.format(Locale.US,
                        "UPDATE svipe_direct_messages SET state = %d, data = NULL WHERE uid = %d AND client_id = '%s'",
                        STATE_DELETED, dialogId, clientId)).stepThis().dispose();
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }

    /** True if any of {@code messages} travelled via Svipe — a forward of it must not reach Telegram. */
    public static boolean hasDirect(ArrayList<MessageObject> messages) {
        if (messages != null) {
            for (int i = 0; i < messages.size(); i++) {
                if (isDirect(messages.get(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Forward the Svipe messages among {@code messages} to {@code dialogId} through Svipe as well, and return
     * the rest (the ordinary Telegram ones) for the normal forward. A target Svipe cannot reach yet (group,
     * bot, secret chat) gets nothing: the user is told, and the text never goes to Telegram.
     */
    public static ArrayList<MessageObject> forwardDirect(int account, long dialogId, ArrayList<MessageObject> messages,
                                                         boolean forwardFromMyName) {
        final ArrayList<MessageObject> rest = new ArrayList<>();
        final ArrayList<MessageObject> direct = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            MessageObject m = messages.get(i);
            (isDirect(m) ? direct : rest).add(m);
        }
        if (direct.isEmpty()) {
            return rest;
        }
        if (!canSendTo(account, dialogId)) {
            AndroidUtilities.runOnUIThread(() -> android.widget.Toast.makeText(ApplicationLoader.applicationContext,
                    LocaleController.getString(R.string.SvipeDirectForwardOnlyPrivate), android.widget.Toast.LENGTH_LONG).show());
            return rest;
        }
        final long me = UserConfig.getInstance(account).getClientUserId();
        final int now = ConnectionsManager.getInstance(account).getCurrentTime();
        for (MessageObject src : direct) {
            TLRPC.Message o = src.messageOwner;
            boolean hasFile = o.media != null && SvipeDirectFiles.isSvipeDocument(o.media.document);
            if (TextUtils.isEmpty(o.message) && !hasFile) {
                continue;
            }
            TLRPC.MessageFwdHeader fwd = null;
            if (!forwardFromMyName) {
                if (o.fwd_from != null) {
                    fwd = sanitizeFwd(o.fwd_from); // forward of a forward keeps the original author
                } else {
                    fwd = new TLRPC.TL_messageFwdHeader();
                    fwd.from_id = new TLRPC.TL_peerUser();
                    fwd.from_id.user_id = src.getFromChatId();
                    fwd.flags |= TLObject.FLAG_0;
                    fwd.date = o.date;
                }
            }
            if (hasFile) {
                // The server lets only the two original participants fetch a file: re-upload our copy.
                java.io.File local = SvipeDirectFiles.localFile(account, src);
                if (local == null) {
                    SvipeDirectFiles.toast(R.string.SvipeDirectFileNotReady);
                    continue;
                }
                ArrayList<SvipeDirectFiles.Source> one = new ArrayList<>();
                SvipeDirectFiles.Source source = SvipeDirectFiles.Source.of(local.getAbsolutePath(), null);
                source.name = org.telegram.messenger.FileLoader.getDocumentFileName(o.media.document);
                one.add(source);
                sendSources(account, dialogId, one, o.message == null ? "" : o.message, o.entities, 0, fwd);
                continue;
            }
            String clientId = newClientId();
            TLRPC.TL_message msg = build(account, localMid(clientId), me, dialogId, true, now, o.message, o.entities, 0, fwd);
            msg.svipeDirectClientId = clientId;
            enqueue(account, dialogId, clientId, msg);
        }
        return rest;
    }

    /** Keep only who/when of a forward header — nothing that would make the client ask Telegram for more. */
    static TLRPC.MessageFwdHeader sanitizeFwd(TLRPC.MessageFwdHeader in) {
        if (in == null || (in.from_id == null && TextUtils.isEmpty(in.from_name))) {
            return null;
        }
        TLRPC.TL_messageFwdHeader h = new TLRPC.TL_messageFwdHeader();
        if (in.from_id instanceof TLRPC.TL_peerUser) {
            h.from_id = new TLRPC.TL_peerUser();
            h.from_id.user_id = in.from_id.user_id;
            h.flags |= TLObject.FLAG_0;
        } else if (in.from_id instanceof TLRPC.TL_peerChannel) {
            h.from_id = new TLRPC.TL_peerChannel();
            h.from_id.channel_id = in.from_id.channel_id;
            h.flags |= TLObject.FLAG_0;
        }
        if (!TextUtils.isEmpty(in.from_name)) {
            h.from_name = in.from_name;
            h.flags |= TLObject.FLAG_5;
        }
        if (h.flags == 0) {
            return null;
        }
        h.date = in.date;
        return h;
    }

    private static void enqueue(int account, long dialogId, String clientId, TLRPC.TL_message msg) {
        enqueue(account, dialogId, clientId, msg, null, null);
    }

    private static void enqueue(int account, long dialogId, String clientId, TLRPC.TL_message msg,
                                SvipeDirectFiles.Meta file, String path) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                ensureTable(account, storage.getDatabase());
                if (file != null) {
                    SvipeDirectFiles.insert(storage.getDatabase(), dialogId, clientId, true, file, path, SvipeDirectFiles.F_UPLOAD);
                }
                upsert(storage.getDatabase(), dialogId, clientId, msg, STATE_PENDING);
            } catch (Exception e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(() -> {
                ArrayList<MessageObject> objs = new ArrayList<>();
                objs.add(new MessageObject(account, msg, true, true));
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.didReceiveNewMessages, dialogId, objs, false, 0);
                syncNow(account);
            });
        });
    }

    /**
     * Delete a Svipe message. My own: withdrawn for both sides on the server (the peer's next poll removes
     * it). The peer's: removed from this device only.
     */
    public static void delete(int account, long dialogId, MessageObject m) {
        final String clientId = m.messageOwner.svipeDirectClientId;
        final ArrayList<Integer> ids = new ArrayList<>();
        ids.add(m.getId());
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.messagesDeleted, ids, 0L, false, false, false, 0);
        if (clientId == null) {
            return;
        }
        SvipeDirectFiles.onMessageGone(account, dialogId, clientId);
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                ensureTable(account, storage.getDatabase());
                storage.getDatabase().executeFast(String.format(Locale.US,
                        "UPDATE svipe_direct_messages SET state = %d, data = NULL WHERE uid = %d AND client_id = '%s'",
                        STATE_DELETED, dialogId, clientId)).stepThis().dispose();
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
        if (m.isOut()) {
            SvipeAuth.ensureToken(account, token -> {
                if (token != null) {
                    SvipeApi.delete("/v1/direct/messages/" + clientId, token, (r, code, err) -> {});
                }
            });
        }
    }

    // ---- showing in the chat (called from MessagesStorage.getMessagesInternal, storage thread) ----

    /**
     * Add this chat's Svipe messages to a page loaded from the local cache: those dated inside the page,
     * plus the newer ones when the page is the newest one (and all of them when the chat has no cached
     * Telegram message at all). Best-effort: any failure leaves the page as it was.
     */
    public static int mergeInto(int account, SQLiteDatabase db, long dialogId, ArrayList<TLRPC.Message> page) {
        if (dialogId == 0 || org.telegram.messenger.DialogObject.isEncryptedDialog(dialogId)) {
            return 0;
        }
        try {
            ensureTable(account, db);
            int minDate = Integer.MAX_VALUE, maxDate = 0, maxMid = 0;
            for (int a = 0; a < page.size(); a++) {
                TLRPC.Message m = page.get(a);
                if (m.id > 0 && !MessageObject.isEphemeralMessageId(m.id)) {
                    minDate = Math.min(minDate, m.date);
                    maxDate = Math.max(maxDate, m.date);
                    maxMid = Math.max(maxMid, m.id);
                }
            }
            String where;
            if (maxMid == 0) {
                where = "";
            } else {
                boolean newest;
                SQLiteCursor c = db.queryFinalized(String.format(Locale.US,
                        "SELECT 1 FROM messages_v2 WHERE uid = %d AND mid > %d LIMIT 1", dialogId, maxMid));
                newest = !c.next();
                c.dispose();
                where = newest
                        ? String.format(Locale.US, " AND date >= %d", minDate)
                        : String.format(Locale.US, " AND date >= %d AND date <= %d", minDate, maxDate);
            }
            int added = 0;
            SQLiteCursor c = db.queryFinalized(String.format(Locale.US,
                    "SELECT m.data, m.client_id, f.path, f.state, f.out FROM svipe_direct_messages m " +
                    "LEFT JOIN svipe_direct_files f ON f.uid = m.uid AND f.client_id = m.client_id " +
                    "WHERE m.uid = %d AND m.state != %d%s ORDER BY m.date DESC LIMIT 500",
                    dialogId, STATE_DELETED, where.replace("date", "m.date")));
            while (c.next()) {
                TLRPC.Message m = c.tlObjectValue(0, TLRPC.Message::TLdeserialize, false);
                if (m != null) {
                    m.svipeDirect = true;
                    m.svipeDirectClientId = c.stringValue(1);
                    m.dialog_id = dialogId;
                    if (!c.isNull(2) && c.intValue(4) == 1) {
                        m.attachPath = c.stringValue(2); // my own file: shown (and opened) from where it was sent
                    }
                    if (!c.isNull(3) && c.intValue(3) == SvipeDirectFiles.F_UPLOAD) {
                        SvipeDirectFiles.markUploadPending(m.svipeDirectClientId);
                    }
                    page.add(m);
                    added++;
                }
            }
            c.dispose();
            return added;
        } catch (Exception e) {
            FileLog.e(e);
            return 0;
        }
    }

    // ---- polling ----

    /** LaunchActivity resumed/paused: switches the poll cadence (and starts the loop once). */
    public static void setAppResumed(boolean resumed) {
        appResumed = resumed;
        if (resumed) {
            startLoop();
            syncNow(UserConfig.selectedAccount);
        }
    }

    /** A chat became visible ({@code dialogId}) or went away (0): poll fast while it is on screen. */
    public static void setOpenChat(int account, long dialogId) {
        openDialogId = dialogId;
        if (openDialogId != 0) {
            syncNow(account);
        }
    }

    public static void clearOpenChat(long dialogId) {
        if (openDialogId == dialogId) {
            openDialogId = 0;
        }
    }

    private static void startLoop() {
        if (loopStarted) {
            return;
        }
        loopStarted = true;
        AndroidUtilities.runOnUIThread(SvipeDirect::tick, POLL_FOREGROUND_MS);
    }

    private static void tick() {
        syncNow(UserConfig.selectedAccount);
        long delay = !appResumed ? POLL_BACKGROUND_MS : openDialogId != 0 ? POLL_CHAT_MS : POLL_FOREGROUND_MS;
        AndroidUtilities.runOnUIThread(SvipeDirect::tick, delay);
    }

    /** Flush the outbox, then fetch updates until caught up. Single-flight per account. */
    public static void syncNow(int account) {
        if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT || !UserConfig.getInstance(account).isClientActivated()) {
            return;
        }
        synchronized (syncing) {
            if (syncing[account]) {
                syncAgain[account] = true;
                return;
            }
            syncing[account] = true;
            syncAgain[account] = false;
        }
        SvipeAuth.ensureToken(account, token -> {
            if (token == null) {
                finishSync(account);
                return;
            }
            registerPushToken(account, token);
            AndroidUtilities.runOnUIThread(() -> SvipeDirectFiles.kick(account));
            flushOutbox(account, token, () -> fetchUpdates(account, token));
        });
    }

    private static final String PREF_PUSH_TOKEN = "svipe_direct_push_token";

    /** Tell the backend this install's FCM token (once per token change), so a Svipe message wakes it. */
    private static void registerPushToken(int account, String bearer) {
        final String fcm = org.telegram.messenger.SharedConfig.pushString;
        if (TextUtils.isEmpty(fcm) || org.telegram.messenger.SharedConfig.pushType != org.telegram.messenger.PushListenerController.PUSH_TYPE_FIREBASE) {
            return;
        }
        final SharedPreferences prefs = MessagesController.getMainSettings(account);
        if (fcm.equals(prefs.getString(PREF_PUSH_TOKEN, null))) {
            return;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("token", fcm);
            SvipeApi.put("/v1/direct/push-token", body, bearer, (r, code, err) -> {
                if (code == 200) {
                    prefs.edit().putString(PREF_PUSH_TOKEN, fcm).apply();
                }
            });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** FCM "new Svipe message" for Telegram user {@code toTgId}: fetch it now (the notification follows). */
    public static void onPush(String toTgId) {
        AndroidUtilities.runOnUIThread(() -> {
            ApplicationLoader.postInitApplication();
            long to;
            try {
                to = Long.parseLong(toTgId);
            } catch (Exception e) {
                return;
            }
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                UserConfig uc = UserConfig.getInstance(a);
                if (uc.isClientActivated() && uc.getClientUserId() == to) {
                    syncNow(a);
                }
            }
        });
    }

    private static void finishSync(int account) {
        boolean again;
        synchronized (syncing) {
            syncing[account] = false;
            again = syncAgain[account];
            syncAgain[account] = false;
        }
        if (again) {
            AndroidUtilities.runOnUIThread(() -> syncNow(account), 500);
        }
    }

    private static final class Pending {
        long dialogId;
        long chatId; // Bot-API id for a group/channel message, 0 for 1:1
        boolean membersAsked;
        String clientId;
        byte[] body;
    }

    private static void flushOutbox(int account, String token, Runnable next) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            final ArrayList<Pending> pending = new ArrayList<>();
            try {
                ensureTable(account, storage.getDatabase());
                SQLiteCursor c = storage.getDatabase().queryFinalized(String.format(Locale.US,
                        "SELECT m.uid, m.client_id, m.data, f.file_id, f.name, f.size, f.mime, f.sha256, f.state FROM svipe_direct_messages m " +
                        "LEFT JOIN svipe_direct_files f ON f.uid = m.uid AND f.client_id = m.client_id " +
                        "WHERE m.state = %d ORDER BY m.date LIMIT 50", STATE_PENDING));
                while (c.next()) {
                    Pending p = new Pending();
                    p.dialogId = c.longValue(0);
                    p.clientId = c.stringValue(1);
                    TLRPC.Message m = c.tlObjectValue(2, TLRPC.Message::TLdeserialize, false);
                    if (m == null) {
                        continue;
                    }
                    SvipeDirectFiles.Meta file = null;
                    if (!c.isNull(3)) {
                        if (c.intValue(8) != SvipeDirectFiles.F_UPLOADED) {
                            continue; // the uploader sends it once the bytes are on the server
                        }
                        file = new SvipeDirectFiles.Meta();
                        file.id = c.stringValue(3);
                        file.name = c.stringValue(4);
                        file.size = c.longValue(5);
                        file.mime = c.stringValue(6);
                        file.sha256 = c.stringValue(7);
                    }
                    String replyCid = null;
                    if (m.reply_to != null && m.reply_to.reply_to_msg_id != 0) {
                        SQLiteCursor rc = storage.getDatabase().queryFinalized(String.format(Locale.US,
                                "SELECT client_id FROM svipe_direct_messages WHERE uid = %d AND mid = %d LIMIT 1",
                                p.dialogId, m.reply_to.reply_to_msg_id));
                        if (rc.next()) {
                            replyCid = rc.stringValue(0);
                        }
                        rc.dispose();
                    }
                    p.chatId = p.dialogId < 0 ? botApiChatId(account, p.dialogId) : 0;
                    p.body = encodeBody(m, replyCid, file).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    pending.add(p);
                }
                c.dispose();
            } catch (Exception e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(() -> sendNext(account, token, pending, 0, next));
        });
    }

    private static void sendNext(int account, String token, ArrayList<Pending> pending, int i, Runnable next) {
        if (i >= pending.size()) {
            next.run();
            return;
        }
        Pending p = pending.get(i);
        long[] audience = null;
        if (p.chatId != 0) {
            audience = SvipeDirectMembers.cached(account, p.dialogId);
            if (audience == null && !p.membersAsked) {
                p.membersAsked = true;
                SvipeDirectMembers.load(account, p.dialogId, () -> sendNext(account, token, pending, i, next));
                return;
            }
            if (audience == null) {
                audience = SvipeDirectMembers.peek(account, p.dialogId);
            }
        }
        try {
            JSONObject body = new JSONObject();
            if (p.chatId != 0) {
                body.put("chat_id", p.chatId);
                JSONArray rc = new JSONArray();
                if (audience != null) {
                    for (long id : audience) {
                        rc.put(id);
                    }
                }
                body.put("recipients", rc);
            } else {
                body.put("peer_tg_id", p.dialogId);
            }
            body.put("client_id", p.clientId);
            body.put("body_b64", Base64.encodeToString(p.body, Base64.NO_WRAP));
            SvipeApi.post("/v1/direct/send", body, token, (r, code, err) -> {
                if (code == 200) {
                    setState(account, p.dialogId, p.clientId, STATE_SENT);
                } else if (code == 400 || code == 413) {
                    // The server will never take it: stop retrying, keep it visible on this device only.
                    FileLog.d("svipe-direct: dropped from outbox, http " + code);
                    setState(account, p.dialogId, p.clientId, STATE_SENT);
                } else {
                    next.run(); // offline / 429 / 5xx: keep the order, retry the rest next tick
                    return;
                }
                sendNext(account, token, pending, i + 1, next);
            });
        } catch (Exception e) {
            FileLog.e(e);
            sendNext(account, token, pending, i + 1, next);
        }
    }

    private static void setState(int account, long dialogId, String clientId, int state) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                storage.getDatabase().executeFast(String.format(Locale.US,
                        "UPDATE svipe_direct_messages SET state = %d WHERE uid = %d AND client_id = '%s' AND state != %d",
                        state, dialogId, clientId, STATE_DELETED)).stepThis().dispose();
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }

    private static void fetchUpdates(int account, String token) {
        final SharedPreferences prefs = MessagesController.getMainSettings(account);
        final long after = prefs.getLong(PREF_CURSOR, 0);
        SvipeApi.get("/v1/direct/updates?after=" + after + "&limit=200", token, (r, code, err) -> {
            if (code != 200 || r == null) {
                finishSync(account);
                return;
            }
            final JSONArray items = r.optJSONArray("items");
            final long nextCursor = r.optLong("next", after);
            final boolean more = r.optBoolean("more", false);
            final MessagesStorage storage = MessagesStorage.getInstance(account);
            storage.getStorageQueue().postRunnable(() -> {
                applyUpdates(account, storage, items);
                AndroidUtilities.runOnUIThread(() -> {
                    if (nextCursor > after) {
                        prefs.edit().putLong(PREF_CURSOR, nextCursor).apply();
                    }
                    if (more) {
                        fetchUpdates(account, token);
                    } else {
                        finishSync(account);
                    }
                });
            });
        });
    }

    /** Storage thread. Stores new messages, confirms my sent ones, removes withdrawn ones; then tells the UI. */
    private static void applyUpdates(int account, MessagesStorage storage, JSONArray items) {
        if (items == null || items.length() == 0) {
            return;
        }
        final long me = UserConfig.getInstance(account).getClientUserId();
        final ArrayList<TLRPC.Message> added = new ArrayList<>();
        final ArrayList<Integer> removed = new ArrayList<>();
        try {
            SQLiteDatabase db = storage.getDatabase();
            ensureTable(account, db);
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                String clientId = it.optString("client_id", "");
                long from = it.optLong("from"), to = it.optLong("to");
                if (!clientId.matches("^[0-9a-f]{32}$") || (from != me && to != me)) {
                    continue;
                }
                boolean out = from == me;
                long dialogId = out ? to : from;
                if (!it.isNull("chat_id") && it.optLong("chat_id", 0) < 0) {
                    dialogId = dialogFromBotApi(it.optLong("chat_id")); // a group/channel message: my copy of it
                }
                int existing = -1;
                SQLiteCursor c = db.queryFinalized(String.format(Locale.US,
                        "SELECT state FROM svipe_direct_messages WHERE uid = %d AND client_id = '%s'", dialogId, clientId));
                if (c.next()) {
                    existing = c.intValue(0);
                }
                c.dispose();

                if (it.optBoolean("deleted", false)) {
                    if (existing != STATE_DELETED) {
                        db.executeFast(String.format(Locale.US,
                                "REPLACE INTO svipe_direct_messages(uid, client_id, mid, date, out, state, data) VALUES(%d, '%s', %d, %d, %d, %d, NULL)",
                                dialogId, clientId, localMid(clientId), it.optInt("date"), out ? 1 : 0, STATE_DELETED)).stepThis().dispose();
                        if (existing >= 0) {
                            removed.add(localMid(clientId));
                        }
                        SvipeDirectFiles.onMessageGone(account, dialogId, clientId);
                    }
                    continue;
                }
                if (existing == STATE_PENDING) {
                    db.executeFast(String.format(Locale.US,
                            "UPDATE svipe_direct_messages SET state = %d WHERE uid = %d AND client_id = '%s'",
                            STATE_SENT, dialogId, clientId)).stepThis().dispose();
                    continue;
                }
                if (existing >= 0) {
                    continue; // already have it (or I deleted it here)
                }
                Body parsed = decodeBody(it.optString("body_b64", ""));
                if (parsed == null || TextUtils.isEmpty(parsed.text) && parsed.file == null) {
                    continue;
                }
                int replyMid = parsed.replyClientId != null ? localMid(parsed.replyClientId) : 0;
                TLRPC.TL_message msg = build(account, localMid(clientId), from, dialogId, out, it.optInt("date"),
                        parsed.text, parsed.entities, replyMid, parsed.fwd);
                msg.svipeDirectClientId = clientId;
                if (parsed.file != null) {
                    SvipeDirectFiles.attach(msg, parsed.file);
                    SvipeDirectFiles.insert(db, dialogId, clientId, out, parsed.file, null, SvipeDirectFiles.F_DOWNLOAD);
                }
                upsert(db, dialogId, clientId, msg, STATE_SENT);
                added.add(msg);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        if (added.isEmpty() && removed.isEmpty()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            NotificationCenter nc = NotificationCenter.getInstance(account);
            if (!removed.isEmpty()) {
                nc.postNotificationName(NotificationCenter.messagesDeleted, removed, 0L, false, false, false, 0);
            }
            for (TLRPC.Message m : added) {
                ArrayList<MessageObject> objs = new ArrayList<>();
                MessageObject mo = new MessageObject(account, m, true, true);
                objs.add(mo);
                nc.postNotificationName(NotificationCenter.didReceiveNewMessages, m.dialog_id, objs, false, 0);
                if (!m.out && !(appResumed && openDialogId == m.dialog_id)) {
                    notifyIncoming(account, m);
                }
            }
            SvipeDirectFiles.kick(account); // auto-download what just arrived
        });
    }

    // ---- message construction / storage ----

    static TLRPC.TL_message build(int account, int mid, long fromId, long dialogId, boolean out, int date, String text,
                                  ArrayList<TLRPC.MessageEntity> entities, int replyMid, TLRPC.MessageFwdHeader fwd) {
        TLRPC.TL_message m = new TLRPC.TL_message();
        m.id = mid;
        m.out = out;
        m.unread = false;
        m.date = date;
        m.message = text;
        m.dialog_id = dialogId;
        m.from_id = new TLRPC.TL_peerUser();
        m.from_id.user_id = fromId;
        if (dialogId > 0) {
            m.peer_id = new TLRPC.TL_peerUser();
            m.peer_id.user_id = dialogId;
        } else {
            TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
            if (chat != null && !ChatObject.isChannel(chat)) {
                m.peer_id = new TLRPC.TL_peerChat();
                m.peer_id.chat_id = -dialogId;
            } else {
                m.peer_id = new TLRPC.TL_peerChannel();
                m.peer_id.channel_id = -dialogId;
                if (chat != null && !chat.megagroup) {
                    // A channel: the message is a post of the channel itself, like any other there.
                    m.post = true;
                    m.from_id = new TLRPC.TL_peerChannel();
                    m.from_id.channel_id = -dialogId;
                }
            }
        }
        m.flags |= TLObject.FLAG_8;
        if (entities != null && !entities.isEmpty()) {
            m.entities = new ArrayList<>(entities);
            m.flags |= TLObject.FLAG_7;
        }
        if (replyMid != 0) {
            TLRPC.TL_messageReplyHeader r = new TLRPC.TL_messageReplyHeader();
            r.flags |= 16;
            r.reply_to_msg_id = replyMid;
            m.reply_to = r;
            m.flags |= TLObject.FLAG_3;
        }
        if (fwd != null) {
            m.fwd_from = fwd;
            m.flags |= TLObject.FLAG_2;
        }
        m.svipeDirect = true;
        return m;
    }

    // ---- wire format (shared with Svipe Desktop: app-neutral JSON, NOT Telegram TL) ----
    //
    // {"v":1, "text":"...", "entities":[{"t":"bold","o":0,"l":4}, ...],
    //  "reply_to":"<client_id of a Svipe message>", "fwd":{"user":id | "channel":id, "name":"...", "date":n}}
    // TL bytes would tie the format to one client's API layer; Android and Desktop sit on different ones.

    static final class Body {
        String text;
        ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
        String replyClientId;
        TLRPC.MessageFwdHeader fwd;
        SvipeDirectFiles.Meta file;
    }

    static String encodeBody(TLRPC.Message m, String replyClientId) throws Exception {
        return encodeBody(m, replyClientId, null);
    }

    static String encodeBody(TLRPC.Message m, String replyClientId, SvipeDirectFiles.Meta file) throws Exception {
        JSONObject o = new JSONObject();
        o.put("v", 1);
        o.put("text", m.message == null ? "" : m.message);
        JSONArray ents = new JSONArray();
        if (m.entities != null) {
            for (TLRPC.MessageEntity e : m.entities) {
                JSONObject j = encodeEntity(e);
                if (j != null) {
                    ents.put(j);
                }
            }
        }
        if (ents.length() > 0) {
            o.put("entities", ents);
        }
        if (replyClientId != null) {
            o.put("reply_to", replyClientId);
        }
        if (m.fwd_from != null) {
            JSONObject f = new JSONObject();
            if (m.fwd_from.from_id instanceof TLRPC.TL_peerUser) {
                f.put("user", m.fwd_from.from_id.user_id);
            } else if (m.fwd_from.from_id instanceof TLRPC.TL_peerChannel) {
                f.put("channel", m.fwd_from.from_id.channel_id);
            }
            if (!TextUtils.isEmpty(m.fwd_from.from_name)) {
                f.put("name", m.fwd_from.from_name);
            }
            f.put("date", m.fwd_from.date);
            o.put("fwd", f);
        }
        if (file != null) {
            JSONObject f = new JSONObject();
            f.put("id", file.id);
            f.put("name", file.name);
            f.put("size", file.size);
            f.put("mime", file.mime == null ? "application/octet-stream" : file.mime);
            f.put("sha256", file.sha256 == null ? "" : file.sha256);
            o.put("file", f);
        }
        return o.toString();
    }

    private static JSONObject encodeEntity(TLRPC.MessageEntity e) throws Exception {
        String t;
        JSONObject j = new JSONObject();
        if (e instanceof TLRPC.TL_messageEntityBold) t = "bold";
        else if (e instanceof TLRPC.TL_messageEntityItalic) t = "italic";
        else if (e instanceof TLRPC.TL_messageEntityUnderline) t = "underline";
        else if (e instanceof TLRPC.TL_messageEntityStrike) t = "strike";
        else if (e instanceof TLRPC.TL_messageEntitySpoiler) t = "spoiler";
        else if (e instanceof TLRPC.TL_messageEntityCode) t = "code";
        else if (e instanceof TLRPC.TL_messageEntityPre) { t = "pre"; if (!TextUtils.isEmpty(e.language)) j.put("lang", e.language); }
        else if (e instanceof TLRPC.TL_messageEntityTextUrl) { t = "text_url"; j.put("url", e.url); }
        else if (e instanceof TLRPC.TL_messageEntityBlockquote) { t = "blockquote"; if (e.collapsed) j.put("collapsed", true); }
        else if (e instanceof TLRPC.TL_messageEntityCustomEmoji) { t = "custom_emoji"; j.put("doc", Long.toString(((TLRPC.TL_messageEntityCustomEmoji) e).document_id)); /* string: a JSON double loses 64-bit ids */ }
        else if (e instanceof TLRPC.TL_messageEntityMentionName) { t = "mention_name"; j.put("user", ((TLRPC.TL_messageEntityMentionName) e).user_id); }
        else if (e instanceof TLRPC.TL_inputMessageEntityMentionName) {
            TLRPC.InputUser u = ((TLRPC.TL_inputMessageEntityMentionName) e).user_id;
            if (u == null) return null;
            t = "mention_name"; j.put("user", u.user_id);
        }
        else if (e instanceof TLRPC.TL_messageEntityUrl) t = "url";
        else if (e instanceof TLRPC.TL_messageEntityEmail) t = "email";
        else if (e instanceof TLRPC.TL_messageEntityMention) t = "mention";
        else if (e instanceof TLRPC.TL_messageEntityHashtag) t = "hashtag";
        else if (e instanceof TLRPC.TL_messageEntityCashtag) t = "cashtag";
        else if (e instanceof TLRPC.TL_messageEntityBotCommand) t = "bot_command";
        else if (e instanceof TLRPC.TL_messageEntityPhone) t = "phone";
        else return null;
        j.put("t", t);
        j.put("o", e.offset);
        j.put("l", e.length);
        return j;
    }

    static Body decodeBody(String b64) {
        try {
            String json = new String(Base64.decode(b64, Base64.DEFAULT), java.nio.charset.StandardCharsets.UTF_8);
            JSONObject o = new JSONObject(json);
            Body b = new Body();
            b.text = o.optString("text", "");
            JSONArray ents = o.optJSONArray("entities");
            if (ents != null) {
                for (int i = 0; i < ents.length(); i++) {
                    TLRPC.MessageEntity e = decodeEntity(ents.optJSONObject(i));
                    if (e != null && e.offset >= 0 && e.length > 0 && e.offset + e.length <= b.text.length()) {
                        b.entities.add(e);
                    }
                }
            }
            String reply = o.optString("reply_to", "");
            if (reply.matches("^[0-9a-f]{32}$")) {
                b.replyClientId = reply;
            }
            JSONObject f = o.optJSONObject("fwd");
            if (f != null) {
                TLRPC.TL_messageFwdHeader h = new TLRPC.TL_messageFwdHeader();
                if (f.has("user")) {
                    h.from_id = new TLRPC.TL_peerUser();
                    h.from_id.user_id = f.optLong("user");
                    h.flags |= TLObject.FLAG_0;
                } else if (f.has("channel")) {
                    h.from_id = new TLRPC.TL_peerChannel();
                    h.from_id.channel_id = f.optLong("channel");
                    h.flags |= TLObject.FLAG_0;
                }
                String name = f.optString("name", "");
                if (!name.isEmpty()) {
                    h.from_name = name;
                    h.flags |= TLObject.FLAG_5;
                }
                h.date = f.optInt("date");
                b.fwd = h.flags != 0 ? h : null;
            }
            JSONObject file = o.optJSONObject("file");
            if (file != null) {
                SvipeDirectFiles.Meta m = new SvipeDirectFiles.Meta();
                m.id = file.optString("id", "");
                m.name = SvipeDirectFiles.safeName(file.optString("name", ""));
                m.size = file.optLong("size", 0);
                m.mime = file.optString("mime", "");
                String sha = file.optString("sha256", "").toLowerCase(Locale.ROOT);
                m.sha256 = sha.matches("^[0-9a-f]{64}$") ? sha : "";
                if (m.id.matches("^[0-9a-f]{32}$") && m.size > 0 && m.size <= SvipeDirectFiles.MAX_BYTES) {
                    b.file = m;
                }
            }
            return b;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    private static TLRPC.MessageEntity decodeEntity(JSONObject j) {
        if (j == null) {
            return null;
        }
        TLRPC.MessageEntity e;
        switch (j.optString("t", "")) {
            case "bold": e = new TLRPC.TL_messageEntityBold(); break;
            case "italic": e = new TLRPC.TL_messageEntityItalic(); break;
            case "underline": e = new TLRPC.TL_messageEntityUnderline(); break;
            case "strike": e = new TLRPC.TL_messageEntityStrike(); break;
            case "spoiler": e = new TLRPC.TL_messageEntitySpoiler(); break;
            case "code": e = new TLRPC.TL_messageEntityCode(); break;
            case "pre": e = new TLRPC.TL_messageEntityPre(); e.language = j.optString("lang", ""); break;
            case "text_url": e = new TLRPC.TL_messageEntityTextUrl(); e.url = j.optString("url", ""); break;
            case "blockquote": e = new TLRPC.TL_messageEntityBlockquote(); e.collapsed = j.optBoolean("collapsed", false); break;
            case "custom_emoji": {
                TLRPC.TL_messageEntityCustomEmoji ce = new TLRPC.TL_messageEntityCustomEmoji();
                try { ce.document_id = Long.parseLong(j.optString("doc", "0")); } catch (NumberFormatException ignore) { return null; }
                e = ce;
                break;
            }
            case "mention_name": {
                TLRPC.TL_messageEntityMentionName mn = new TLRPC.TL_messageEntityMentionName();
                mn.user_id = j.optLong("user");
                e = mn;
                break;
            }
            case "url": e = new TLRPC.TL_messageEntityUrl(); break;
            case "email": e = new TLRPC.TL_messageEntityEmail(); break;
            case "mention": e = new TLRPC.TL_messageEntityMention(); break;
            case "hashtag": e = new TLRPC.TL_messageEntityHashtag(); break;
            case "cashtag": e = new TLRPC.TL_messageEntityCashtag(); break;
            case "bot_command": e = new TLRPC.TL_messageEntityBotCommand(); break;
            case "phone": e = new TLRPC.TL_messageEntityPhone(); break;
            default: return null;
        }
        e.offset = j.optInt("o", -1);
        e.length = j.optInt("l", 0);
        return e;
    }

    private static void upsert(SQLiteDatabase db, long dialogId, String clientId, TLRPC.Message msg, int state) throws Exception {
        SQLitePreparedStatement st = db.executeFast("REPLACE INTO svipe_direct_messages(uid, client_id, mid, date, out, state, data) VALUES(?, ?, ?, ?, ?, ?, ?)");
        st.requery();
        st.bindLong(1, dialogId);
        st.bindString(2, clientId);
        st.bindInteger(3, msg.id);
        st.bindInteger(4, msg.date);
        st.bindInteger(5, msg.out ? 1 : 0);
        st.bindInteger(6, state);
        st.bindTlObject(7, msg);
        st.step();
        st.dispose();
    }

    static void ensureTables(int account, SQLiteDatabase db) throws Exception {
        ensureTable(account, db);
    }

    private static void ensureTable(int account, SQLiteDatabase db) throws Exception {
        if (tableReady[account]) {
            return;
        }
        SvipeDirectFiles.ensureTable(db);
        db.executeFast("CREATE TABLE IF NOT EXISTS svipe_direct_messages(uid INTEGER, client_id TEXT, mid INTEGER, date INTEGER, out INTEGER, state INTEGER, data BLOB, PRIMARY KEY(uid, client_id));").stepThis().dispose();
        db.executeFast("CREATE INDEX IF NOT EXISTS svipe_direct_messages_uid_date_idx ON svipe_direct_messages(uid, date);").stepThis().dispose();
        db.executeFast("CREATE INDEX IF NOT EXISTS svipe_direct_messages_state_idx ON svipe_direct_messages(state);").stepThis().dispose();
        tableReady[account] = true;
    }

    // ---- notification (the chat is not on screen) ----

    private static void notifyIncoming(int account, TLRPC.Message m) {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
                            LocaleController.getString(R.string.SvipeDirectChannel), NotificationManager.IMPORTANCE_HIGH));
                }
            }
            TLRPC.User user = MessagesController.getInstance(account).getUser(m.dialog_id);
            String title = user != null ? UserObject.getUserName(user) : "Svipe";
            if (m.dialog_id < 0) {
                TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-m.dialog_id);
                title = chat != null ? chat.title : "Svipe";
            }
            String text = m.message;
            if (TextUtils.isEmpty(text) && m.media != null && m.media.document != null) {
                text = org.telegram.messenger.FileLoader.getDocumentFileName(m.media.document);
            }
            if (m.dialog_id < 0 && !m.post && m.from_id != null) {
                TLRPC.User sender = MessagesController.getInstance(account).getUser(m.from_id.user_id);
                if (sender != null) {
                    text = UserObject.getFirstName(sender) + ": " + text;
                }
            }
            Intent intent = new Intent(ctx, LaunchActivity.class);
            intent.setAction("com.tmessages.openchat" + Math.random() + Integer.MAX_VALUE);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (m.dialog_id < 0) {
                intent.putExtra("chatId", -m.dialog_id);
            } else {
                intent.putExtra("userId", m.dialog_id);
            }
            intent.putExtra("currentAccount", account);
            PendingIntent pi = PendingIntent.getActivity(ctx, (int) m.dialog_id, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CHANNEL_ID)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSubText(LocaleController.getString(R.string.SvipeDirectHint))
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setContentIntent(pi);
            NotificationManagerCompat.from(ctx).notify("svipe_direct", (int) m.dialog_id, b.build());
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
