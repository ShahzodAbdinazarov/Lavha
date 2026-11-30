package org.telegram.svipe;

import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.BulletinFactory;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;

/**
 * "APK files only via Svipe" (default ON): an Android package never travels through Telegram — Telegram
 * has banned accounts for sending them. Enforced at {@code SendMessagesHelper}'s choke points (every new
 * message, every forward, every retry, every media edit), not at the UI entry points, so no path slips by.
 *
 * <ul>
 *   <li>Private chat with a person: the file goes via {@link SvipeDirect} instead, automatically. A
 *       Telegram APK being forwarded is downloaded from Telegram first if this device lacks it.</li>
 *   <li>Anywhere Svipe cannot deliver (groups, channels, bots, secret chats, Saved Messages): the send is
 *       refused with a bulletin saying why — never silently dropped.</li>
 * </ul>
 */
public final class SvipeApkPolicy {

    private SvipeApkPolicy() {}

    private static final String PREF = "svipe_apk_only_via_svipe";

    public static boolean isEnabled() {
        return MessagesController.getGlobalMainSettings().getBoolean(PREF, true);
    }

    public static void setEnabled(boolean on) {
        MessagesController.getGlobalMainSettings().edit().putBoolean(PREF, on).apply();
    }

    public static boolean isApkName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String n = name.trim().toLowerCase(Locale.ROOT);
        return n.endsWith(".apk") || n.endsWith(".apks") || n.endsWith(".xapk") || n.endsWith(".apkm");
    }

    public static boolean isApk(TLRPC.Document d) {
        if (d == null) {
            return false;
        }
        return "application/vnd.android.package-archive".equalsIgnoreCase(d.mime_type)
                || isApkName(FileLoader.getDocumentFileName(d));
    }

    private static boolean isApkMessage(MessageObject m) {
        if (m == null || m.messageOwner == null || SvipeDirect.isDirect(m)) {
            return false;
        }
        TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        return media != null && isApk(media.document);
    }

    /** True when {@code peer} is a chat the policy may route through Svipe. */
    private static boolean canRoute(int account, long peer) {
        return SvipeDirect.canSendTo(account, peer);
    }

    // ---- new messages (SendMessagesHelper.sendMessage) ----

    public static final int PASS = 0;     // not an APK (or policy off): Telegram as usual
    public static final int ROUTED = 1;   // sent via Svipe instead
    public static final int BLOCKED = 2;  // refused; a bulletin was shown

    /**
     * A message with a document is about to be sent through Telegram. Any thread.
     *
     * @param path the local file being sent (may be null for an already-uploaded Telegram document)
     */
    public static int checkSend(int account, long peer, TLRPC.Document doc, String path, String caption,
                                ArrayList<TLRPC.MessageEntity> entities, boolean quickReply, Object parentObject) {
        if (!isEnabled() || doc == null || SvipeDirectFiles.isSvipeDocument(doc)) {
            return PASS;
        }
        if (!isApk(doc) && !isApkName(path)) {
            return PASS;
        }
        if (quickReply || !canRoute(account, peer)) {
            showBlocked();
            return BLOCKED;
        }
        String name = FileLoader.getDocumentFileName(doc);
        if (TextUtils.isEmpty(name) && path != null) {
            name = new File(path).getName();
        }
        File local = localFile(account, doc, path);
        routeOrDownload(account, peer, doc, local, name, caption, entities, null, parentObject);
        return ROUTED;
    }

    /** A media edit that would put an APK into a Telegram message: always refused (Svipe cannot edit Telegram messages). */
    public static boolean blocksEdit(TLRPC.Document doc, String path) {
        if (!isEnabled() || doc == null && path == null) {
            return false;
        }
        if (isApk(doc) || isApkName(path)) {
            showBlocked();
            return true;
        }
        return false;
    }

    // ---- forwards (SendMessagesHelper.sendMessage(ArrayList<MessageObject>, ...)) ----

    public static boolean hasApk(ArrayList<MessageObject> messages) {
        if (!isEnabled() || messages == null) {
            return false;
        }
        for (int i = 0; i < messages.size(); i++) {
            if (isApkMessage(messages.get(i))) {
                return true;
            }
        }
        return false;
    }

    /** Send the APK messages of a forward via Svipe (or refuse them) and return the rest for Telegram. */
    public static ArrayList<MessageObject> splitForward(int account, long peer, ArrayList<MessageObject> messages,
                                                        boolean forwardFromMyName) {
        final ArrayList<MessageObject> rest = new ArrayList<>();
        final ArrayList<MessageObject> apks = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            MessageObject m = messages.get(i);
            (isApkMessage(m) ? apks : rest).add(m);
        }
        if (apks.isEmpty()) {
            return rest;
        }
        if (!canRoute(account, peer)) {
            showBlocked();
            return rest;
        }
        for (MessageObject src : apks) {
            TLRPC.Document doc = MessageObject.getMedia(src.messageOwner).document;
            TLRPC.MessageFwdHeader fwd = null;
            if (!forwardFromMyName) {
                if (src.messageOwner.fwd_from != null) {
                    fwd = SvipeDirect.sanitizeFwd(src.messageOwner.fwd_from);
                } else {
                    long from = src.getFromChatId();
                    TLRPC.TL_messageFwdHeader h = new TLRPC.TL_messageFwdHeader();
                    if (from > 0) {
                        h.from_id = new TLRPC.TL_peerUser();
                        h.from_id.user_id = from;
                    } else if (from < 0) {
                        h.from_id = new TLRPC.TL_peerChannel();
                        h.from_id.channel_id = -from;
                    }
                    if (h.from_id != null) {
                        h.flags |= TLObject.FLAG_0;
                        h.date = src.messageOwner.date;
                        fwd = h;
                    }
                }
            }
            File local = localFile(account, doc, src.messageOwner.attachPath);
            routeOrDownload(account, peer, doc, local, FileLoader.getDocumentFileName(doc),
                    src.messageOwner.message, src.messageOwner.entities, fwd, src);
        }
        return rest;
    }

    // ---- shared ----

    private static File localFile(int account, TLRPC.Document doc, String path) {
        if (!TextUtils.isEmpty(path)) {
            File f = new File(path);
            if (f.isFile() && f.length() > 0) {
                return f;
            }
        }
        if (doc != null) {
            FileLoader fl = FileLoader.getInstance(account);
            File f = fl.getPathToAttach(doc, null, false, true);
            if (f != null && f.isFile() && f.length() > 0) {
                return f;
            }
            f = fl.getPathToAttach(doc, null, true, true);
            if (f != null && f.isFile() && f.length() > 0) {
                return f;
            }
        }
        return null;
    }

    private static final class Waiting {
        int account;
        long peer;
        String name;
        String caption;
        ArrayList<TLRPC.MessageEntity> entities;
        TLRPC.MessageFwdHeader fwd;
    }

    /** attach file name -> sends waiting for Telegram to finish downloading that document. */
    private static final HashMap<String, ArrayList<Waiting>> waiting = new HashMap<>();
    private static final boolean[] observing = new boolean[UserConfig.MAX_ACCOUNT_COUNT];

    private static void routeOrDownload(int account, long peer, TLRPC.Document doc, File local, String name, String caption,
                                        ArrayList<TLRPC.MessageEntity> entities, TLRPC.MessageFwdHeader fwd, Object parentObject) {
        AndroidUtilities.runOnUIThread(() -> {
            if (local != null) {
                send(account, peer, local, name, caption, entities, fwd);
                return;
            }
            // Receiving an APK from Telegram is fine; only sending it there is not. Fetch, then upload via Svipe.
            Waiting w = new Waiting();
            w.account = account;
            w.peer = peer;
            w.name = name;
            w.caption = caption;
            w.entities = entities;
            w.fwd = fwd;
            String key = FileLoader.getAttachFileName(doc);
            ArrayList<Waiting> list = waiting.get(key);
            if (list == null) {
                waiting.put(key, list = new ArrayList<>());
            }
            list.add(w);
            observe(account);
            FileLoader.getInstance(account).loadFile(doc, parentObject, FileLoader.PRIORITY_HIGH, 0);
            BulletinFactory.global().createSimpleBulletin(R.raw.ic_download,
                    LocaleController.getString(R.string.SvipeApkDownloadingForSvipe)).show();
        });
    }

    private static void send(int account, long peer, File file, String name, String caption,
                             ArrayList<TLRPC.MessageEntity> entities, TLRPC.MessageFwdHeader fwd) {
        ArrayList<SvipeDirectFiles.Source> one = new ArrayList<>();
        SvipeDirectFiles.Source s = SvipeDirectFiles.Source.of(file.getAbsolutePath(), null);
        s.name = name;
        one.add(s);
        SvipeDirect.sendSources(account, peer, one, caption == null ? "" : caption, entities, 0, fwd);
        BulletinFactory.global().createSimpleBulletin(R.raw.forward,
                LocaleController.getString(R.string.SvipeApkSentViaSvipe)).show();
    }

    private static void observe(int account) {
        if (observing[account]) {
            return;
        }
        observing[account] = true;
        NotificationCenter.NotificationCenterDelegate d = (id, acc, args) -> {
            String key = (String) args[0];
            ArrayList<Waiting> list = waiting.remove(key);
            if (list == null) {
                return;
            }
            if (id == NotificationCenter.fileLoaded && args.length > 1 && args[1] instanceof File) {
                File f = (File) args[1];
                for (Waiting w : list) {
                    send(w.account, w.peer, f, w.name, w.caption, w.entities, w.fwd);
                }
            } else {
                SvipeDirectFiles.toast(R.string.SvipeApkDownloadFailed);
            }
        };
        NotificationCenter.getInstance(account).addObserver(d, NotificationCenter.fileLoaded);
        NotificationCenter.getInstance(account).addObserver(d, NotificationCenter.fileLoadFailed);
    }

    private static void showBlocked() {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                BulletinFactory.global().createSimpleBulletin(R.raw.error,
                        LocaleController.getString(R.string.SvipeApkOnlyViaSvipeBlocked)).show();
            } catch (Exception e) {
                FileLog.e(e);
                SvipeDirectFiles.toast(R.string.SvipeApkOnlyViaSvipeBlocked);
            }
        });
    }
}
