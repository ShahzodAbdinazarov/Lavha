package org.telegram.svipe;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;

/**
 * Who a group/channel Svipe message is fanned out to. The server cannot see Telegram membership, so the
 * sender's own view of the member list IS the audience: a basic group's participants, a supergroup's
 * (and, for an admin, a channel's) members paged through {@code channels.getParticipants}. Cached per
 * chat in memory and refreshed after {@link #TTL_MS}; members who do not use Svipe simply never see it.
 */
final class SvipeDirectMembers {

    private SvipeDirectMembers() {}

    static final int MAX = 20000;
    private static final int PAGE = 200;
    private static final long TTL_MS = 30 * 60_000L;

    private static final class Entry {
        long[] ids;
        long at;
    }

    private static final HashMap<String, Entry> cache = new HashMap<>();
    private static final HashMap<String, ArrayList<Runnable>> loading = new HashMap<>();

    private static String key(int account, long dialogId) {
        return account + ":" + dialogId;
    }

    /** UI thread. The cached audience, or null when it has to be loaded first ({@link #load}). */
    static long[] cached(int account, long dialogId) {
        Entry e = cache.get(key(account, dialogId));
        return e != null && System.currentTimeMillis() - e.at < (e.at == 0 ? 0 : TTL_MS) ? e.ids : null;
    }

    /** UI thread. Whatever was loaded last, stale or empty (after {@link #load} found nobody). */
    static long[] peek(int account, long dialogId) {
        Entry e = cache.get(key(account, dialogId));
        return e != null ? e.ids : null;
    }

    /** UI thread. Load (or refresh) the audience; {@code done} runs on the UI thread either way. */
    static void load(int account, long dialogId, Runnable done) {
        final String k = key(account, dialogId);
        ArrayList<Runnable> waiters = loading.get(k);
        if (waiters != null) {
            waiters.add(done);
            return;
        }
        waiters = new ArrayList<>();
        waiters.add(done);
        loading.put(k, waiters);
        final MessagesController mc = MessagesController.getInstance(account);
        final TLRPC.Chat chat = mc.getChat(-dialogId);
        final LinkedHashSet<Long> out = new LinkedHashSet<>();
        if (chat == null) {
            finish(account, dialogId, out);
        } else if (ChatObject.isChannel(chat)) {
            page(account, dialogId, chat, 0, out);
        } else {
            TLRPC.TL_messages_getFullChat req = new TLRPC.TL_messages_getFullChat();
            req.chat_id = chat.id;
            ConnectionsManager.getInstance(account).sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {
                if (res instanceof TLRPC.TL_messages_chatFull) {
                    TLRPC.TL_messages_chatFull full = (TLRPC.TL_messages_chatFull) res;
                    HashSet<Long> bots = bots(full.users);
                    if (full.full_chat != null && full.full_chat.participants != null) {
                        for (TLRPC.ChatParticipant p : full.full_chat.participants.participants) {
                            if (!bots.contains(p.user_id)) {
                                out.add(p.user_id);
                            }
                        }
                    }
                }
                finish(account, dialogId, out);
            }));
        }
    }

    private static void page(int account, long dialogId, TLRPC.Chat chat, int offset, LinkedHashSet<Long> out) {
        TLRPC.TL_channels_getParticipants req = new TLRPC.TL_channels_getParticipants();
        req.channel = MessagesController.getInstance(account).getInputChannel(chat);
        req.filter = new TLRPC.TL_channelParticipantsRecent();
        req.offset = offset;
        req.limit = PAGE;
        ConnectionsManager.getInstance(account).sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(res instanceof TLRPC.TL_channels_channelParticipants)) {
                if (err != null) {
                    FileLog.d("svipe-direct: members of " + dialogId + ": " + err.text);
                }
                finish(account, dialogId, out);
                return;
            }
            TLRPC.TL_channels_channelParticipants r = (TLRPC.TL_channels_channelParticipants) res;
            HashSet<Long> bots = bots(r.users);
            for (TLRPC.ChannelParticipant p : r.participants) {
                long id = p.peer != null ? MessageObject.getPeerId(p.peer) : 0;
                if (id > 0 && !bots.contains(id)) {
                    out.add(id);
                }
            }
            int next = offset + r.participants.size();
            if (r.participants.size() < PAGE || next >= r.count || out.size() >= MAX) {
                finish(account, dialogId, out);
            } else {
                AndroidUtilities.runOnUIThread(() -> page(account, dialogId, chat, next, out), 300);
            }
        }));
    }

    private static HashSet<Long> bots(ArrayList<TLRPC.User> users) {
        HashSet<Long> b = new HashSet<>();
        if (users != null) {
            for (TLRPC.User u : users) {
                if (u != null && u.bot) {
                    b.add(u.id);
                }
            }
        }
        return b;
    }

    private static void finish(int account, long dialogId, LinkedHashSet<Long> ids) {
        final String k = key(account, dialogId);
        long me = UserConfig.getInstance(account).getClientUserId();
        ids.remove(me);
        long[] arr = new long[Math.min(ids.size(), MAX)];
        int i = 0;
        for (Long id : ids) {
            if (i >= arr.length) {
                break;
            }
            arr[i++] = id;
        }
        Entry e = new Entry();
        e.ids = arr;
        e.at = arr.length > 0 ? System.currentTimeMillis() : 0; // an empty answer (flood, no rights) is re-asked
        cache.put(k, e);
        ArrayList<Runnable> waiters = loading.remove(k);
        if (waiters != null) {
            for (Runnable r : waiters) {
                r.run();
            }
        }
    }
}
