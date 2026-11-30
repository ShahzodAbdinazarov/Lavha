package org.telegram.svipe;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.webkit.MimeTypeMap;
import android.widget.Toast;

import org.json.JSONObject;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Files for "Send via Svipe" ({@link SvipeDirect}): the bytes go to OUR server only, never to Telegram.
 *
 * <p><b>Sending.</b> The file is hashed (a shared/content Uri is first copied into the documents folder,
 * so a killed app can still resume), shown at once as an outgoing document message, and kept in the
 * {@code svipe_direct_files} outbox. The uploader reserves a slot ({@code POST /v1/direct/files}),
 * streams the bytes to the signed URL, and only then lets {@link SvipeDirect}'s outbox send the message
 * whose JSON body carries {@code "file":{id,name,size,mime,sha256}}.
 *
 * <p><b>Receiving.</b> The message is shown as an ordinary document whose {@link TLRPC.Document} is a
 * local stand-in: its {@code dc_id} is {@link #FILE_DC}, which {@code FileLoader} recognises and hands
 * to {@link #requestDownload} instead of asking Telegram for it. The file is downloaded to exactly the
 * path Telegram would have used for that document, verified (size + sha256), and announced with the
 * usual {@code fileLoaded} notification — so the bubble, "open", the APK install flow and
 * {@link SvipeApkGuard} all treat it as a downloaded Telegram document.
 */
public final class SvipeDirectFiles {

    private SvipeDirectFiles() {}

    /** The stand-in documents' dc: never a real Telegram DC, so nothing is ever fetched from Telegram. */
    public static final int FILE_DC = 1489;

    static final long MAX_BYTES = 2L * 1024 * 1024 * 1024;

    static final int F_UPLOAD = 0;     // mine, bytes not on the server yet
    static final int F_UPLOADED = 1;   // mine, on the server: the message can be sent
    static final int F_DOWNLOAD = 2;   // to be fetched (auto-download)
    static final int F_DONE = 3;       // fetched and verified
    static final int F_FAILED = 4;     // given up (bad hash, gone, message deleted); a tap retries

    /** One file's metadata, as it travels in the message body. */
    static final class Meta {
        String id;
        String name;
        long size;
        String mime;
        String sha256;
    }

    private static final class Row {
        int account;
        long uid;
        String clientId;
        String fileId;
        long size;
        String sha;
        String path;
        boolean out;
        long docId;
        String name;
        String mime;
    }

    private static final ExecutorService PREP = Executors.newSingleThreadExecutor(r -> daemon(r, "svipe-direct-prep"));
    private static final ExecutorService UP = Executors.newSingleThreadExecutor(r -> daemon(r, "svipe-direct-up"));
    private static final ExecutorService DOWN = Executors.newFixedThreadPool(2, r -> daemon(r, "svipe-direct-down"));

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    /** client_ids of my messages whose file is not on the server yet (the bubble shows upload progress). */
    private static final Set<String> uploadPending = Collections.newSetFromMap(new ConcurrentHashMap<>());
    /** Attach file names (FileLoader's key) of downloads in flight. */
    private static final Set<String> downloading = Collections.newSetFromMap(new ConcurrentHashMap<>());
    /** Ids (file or client) whose transfer was cancelled; the running loop checks it between chunks. */
    private static final Set<String> cancelled = Collections.newSetFromMap(new ConcurrentHashMap<>());
    /** file_id -> earliest next automatic attempt (ms), after a transient failure. */
    private static final HashMap<String, Long> backoff = new HashMap<>();
    private static volatile String uploadingClientId;

    // ---- pure helpers ----

    /** The stand-in document id for a file id: its first 60 bits, never 0. */
    static long docId(String fileId) {
        long v = Long.parseLong(fileId.substring(0, 15), 16);
        return v == 0 ? 1 : v;
    }

    /** Only a name, never a path; never empty. */
    static String safeName(String name) {
        if (name == null) {
            name = "";
        }
        int i = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (i >= 0) {
            name = name.substring(i + 1);
        }
        name = name.replace('\0', '_').trim();
        if (name.length() > 200) {
            name = name.substring(name.length() - 200);
        }
        return name.isEmpty() || name.equals(".") || name.equals("..") ? "file" : name;
    }

    static String guessMime(String name) {
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
            if (m != null) {
                return m;
            }
            if (name.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                return "application/vnd.android.package-archive";
            }
        }
        return "application/octet-stream";
    }

    /**
     * The mime the stand-in document carries. Media mimes are flattened so the chat draws a plain file
     * bubble (no GIF/video/music player that would try to stream it); opening it still goes by extension.
     */
    static String displayMime(String mime) {
        String m = mime == null ? "" : mime.toLowerCase(Locale.ROOT);
        if (m.isEmpty() || m.startsWith("image/") || m.startsWith("video/") || m.startsWith("audio/")) {
            return "application/octet-stream";
        }
        return m;
    }

    static TLRPC.TL_document makeDocument(Meta f, int date) {
        TLRPC.TL_document d = new TLRPC.TL_document();
        d.id = docId(f.id);
        d.access_hash = 0;
        d.file_reference = new byte[0];
        d.date = date;
        d.mime_type = displayMime(f.mime);
        d.size = f.size;
        d.dc_id = FILE_DC;
        TLRPC.TL_documentAttributeFilename a = new TLRPC.TL_documentAttributeFilename();
        a.file_name = f.name;
        d.attributes.add(a);
        return d;
    }

    static void attach(TLRPC.TL_message m, Meta f) {
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.document = makeDocument(f, m.date);
        media.flags |= 1;
        m.media = media;
        m.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
    }

    public static boolean isSvipeDocument(TLRPC.Document d) {
        return d != null && d.dc_id == FILE_DC && d.access_hash == 0;
    }

    /** ChatMessageCell: draw this outgoing Svipe file as "uploading". */
    public static boolean isUploading(MessageObject m) {
        return m != null && m.messageOwner != null && m.messageOwner.svipeDirect && m.isOut()
                && m.messageOwner.svipeDirectClientId != null && uploadPending.contains(m.messageOwner.svipeDirectClientId);
    }

    /** FileLoader.isLoadingFile: our downloads count as loading. */
    public static boolean isDownloading(String attachFileName) {
        return attachFileName != null && downloading.contains(attachFileName);
    }

    static void markUploadPending(String clientId) {
        uploadPending.add(clientId);
    }

    // ---- sending ----

    /** A file to send: a readable path, or a content Uri (copied first). */
    public static final class Source {
        public String path;
        public Uri uri;
        /** Display name to send instead of the file's own (a forwarded download sits under Telegram's cache name). */
        public String name;

        public static Source of(String path, Uri uri) {
            Source s = new Source();
            s.path = path;
            s.uri = uri;
            return s;
        }
    }

    interface Prepared {
        void run(Meta meta, File file);
    }

    /**
     * Off the UI thread: make sure the bytes sit in a file this app can read later, and hash them.
     * {@code done} runs on the UI thread, once per usable source, in order.
     */
    static void prepare(ArrayList<Source> sources, Prepared done) {
        PREP.execute(() -> {
            for (Source s : sources) {
                try {
                    prepareOne(s, done);
                } catch (Throwable e) {
                    FileLog.e(e);
                    toast(R.string.SvipeDirectFileMissing);
                }
            }
        });
    }

    private static void prepareOne(Source s, Prepared done) throws Exception {
        final String fileId = SvipeDirect.newClientId();
        File file = s.path != null ? new File(s.path) : null;
        String name;
        String sha;
        if (file != null && file.isFile() && file.canRead()) {
            name = safeName(TextUtils.isEmpty(s.name) ? file.getName() : s.name);
            sha = sha256(file);
        } else if (s.uri != null) {
            ContentResolver cr = ApplicationLoader.applicationContext.getContentResolver();
            name = null;
            try (Cursor c = cr.query(s.uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    name = c.getString(0);
                }
            } catch (Exception ignore) {
            }
            if (name == null) {
                name = s.uri.getLastPathSegment();
            }
            name = safeName(name);
            File dir = FileLoader.getDirectory(FileLoader.MEDIA_DIR_DOCUMENT);
            file = new File(dir, "svipe_" + fileId.substring(0, 8) + "_" + name);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = cr.openInputStream(s.uri); OutputStream out = new FileOutputStream(file)) {
                if (in == null) {
                    throw new java.io.FileNotFoundException(String.valueOf(s.uri));
                }
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            sha = hex(md.digest());
        } else {
            toast(R.string.SvipeDirectFileMissing);
            return;
        }
        long size = file.length();
        if (size <= 0) {
            toast(R.string.SvipeDirectFileMissing);
            return;
        }
        if (size > MAX_BYTES) {
            toast(R.string.SvipeDirectFileTooBig);
            return;
        }
        final Meta m = new Meta();
        m.id = fileId;
        m.name = name;
        m.size = size;
        m.mime = guessMime(name);
        m.sha256 = sha;
        final File f = file;
        AndroidUtilities.runOnUIThread(() -> done.run(m, f));
    }

    static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        return hex(md.digest());
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    // ---- the files table (storage thread) ----

    static void ensureTable(SQLiteDatabase db) throws Exception {
        db.executeFast("CREATE TABLE IF NOT EXISTS svipe_direct_files(uid INTEGER, client_id TEXT, file_id TEXT, doc_id INTEGER, out INTEGER, name TEXT, size INTEGER, mime TEXT, sha256 TEXT, path TEXT, state INTEGER, PRIMARY KEY(uid, client_id));").stepThis().dispose();
        db.executeFast("CREATE INDEX IF NOT EXISTS svipe_direct_files_doc_idx ON svipe_direct_files(doc_id);").stepThis().dispose();
        db.executeFast("CREATE INDEX IF NOT EXISTS svipe_direct_files_state_idx ON svipe_direct_files(state);").stepThis().dispose();
    }

    static void insert(SQLiteDatabase db, long uid, String clientId, boolean out, Meta f, String path, int state) throws Exception {
        SQLitePreparedStatement st = db.executeFast("REPLACE INTO svipe_direct_files(uid, client_id, file_id, doc_id, out, name, size, mime, sha256, path, state) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
        st.requery();
        st.bindLong(1, uid);
        st.bindString(2, clientId);
        st.bindString(3, f.id);
        st.bindLong(4, docId(f.id));
        st.bindInteger(5, out ? 1 : 0);
        st.bindString(6, f.name);
        st.bindLong(7, f.size);
        st.bindString(8, f.mime == null ? "" : f.mime);
        st.bindString(9, f.sha256 == null ? "" : f.sha256);
        if (path != null) {
            st.bindString(10, path);
        } else {
            st.bindNull(10);
        }
        st.bindInteger(11, state);
        st.step();
        st.dispose();
    }

    private static void setFileState(int account, long uid, String clientId, int state, String path) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                SQLitePreparedStatement st = storage.getDatabase().executeFast(path != null
                        ? "UPDATE svipe_direct_files SET state = ?, path = ? WHERE uid = ? AND client_id = ?"
                        : "UPDATE svipe_direct_files SET state = ? WHERE uid = ? AND client_id = ?");
                st.requery();
                int i = 1;
                st.bindInteger(i++, state);
                if (path != null) {
                    st.bindString(i++, path);
                }
                st.bindLong(i++, uid);
                st.bindString(i, clientId);
                st.step();
                st.dispose();
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }

    /** A Svipe message went away (deleted here or withdrawn by the sender): stop its transfer. */
    static void onMessageGone(int account, long uid, String clientId) {
        if (clientId == null) {
            return;
        }
        cancelled.add(clientId);
        uploadPending.remove(clientId);
        setFileState(account, uid, clientId, F_FAILED, null);
    }

    // ---- driving transfers ----

    /** Called on every sync tick (UI thread): start the next upload and any due auto-downloads. */
    static void kick(int account) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            final ArrayList<Row> up = new ArrayList<>();
            final ArrayList<Row> down = new ArrayList<>();
            try {
                SQLiteDatabase db = storage.getDatabase();
                SvipeDirect.ensureTables(account, db);
                SQLiteCursor c = db.queryFinalized(String.format(Locale.US,
                        "SELECT f.uid, f.client_id, f.file_id, f.size, f.sha256, f.path, f.out, f.state, f.doc_id, f.name, f.mime FROM svipe_direct_files f " +
                        "JOIN svipe_direct_messages m ON m.uid = f.uid AND m.client_id = f.client_id " +
                        "WHERE f.state IN (%d, %d) AND m.state != %d LIMIT 50", F_UPLOAD, F_DOWNLOAD, SvipeDirect.STATE_DELETED));
                while (c.next()) {
                    Row r = readRow(account, c);
                    (c.intValue(7) == F_UPLOAD ? up : down).add(r);
                }
                c.dispose();
            } catch (Exception e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(() -> {
                for (Row r : up) {
                    uploadPending.add(r.clientId);
                }
                if (!up.isEmpty() && uploadingClientId == null) {
                    startUpload(up.get(0));
                }
                long now = System.currentTimeMillis();
                for (Row r : down) {
                    Long next = backoff.get(r.fileId);
                    if (next == null || next <= now) {
                        startDownload(r);
                    }
                }
            });
        });
    }

    private static Row readRow(int account, SQLiteCursor c) throws Exception {
        Row r = new Row();
        r.account = account;
        r.uid = c.longValue(0);
        r.clientId = c.stringValue(1);
        r.fileId = c.stringValue(2);
        r.size = c.longValue(3);
        r.sha = c.stringValue(4);
        r.path = c.isNull(5) ? null : c.stringValue(5);
        r.out = c.intValue(6) == 1;
        r.docId = c.longValue(8);
        r.name = c.stringValue(9);
        r.mime = c.stringValue(10);
        return r;
    }

    private static void noteFailure(String fileId) {
        Long prev = backoff.get(fileId);
        long now = System.currentTimeMillis();
        long wait = prev == null ? 5_000 : Math.min(10 * 60_000, Math.max(5_000, (prev - now) * 2));
        backoff.put(fileId, now + Math.max(wait, 5_000));
    }

    // ---- upload ----

    private static void startUpload(Row r) {
        uploadingClientId = r.clientId;
        cancelled.remove(r.clientId);
        final File file = r.path != null ? new File(r.path) : null;
        if (file == null || !file.isFile() || file.length() != r.size) {
            failUpload(r, R.string.SvipeDirectFileMissing);
            return;
        }
        Long next = backoff.get(r.fileId);
        if (next != null && next > System.currentTimeMillis()) {
            uploadingClientId = null;
            return;
        }
        SvipeAuth.ensureToken(r.account, token -> AndroidUtilities.runOnUIThread(() -> {
            if (token == null) {
                uploadingClientId = null;
                return;
            }
            try {
                JSONObject body = new JSONObject();
                if (r.uid < 0) {
                    body.put("chat_id", SvipeDirect.botApiChatId(r.account, r.uid)); // readable by that chat's recipients
                } else {
                    body.put("peer_tg_id", r.uid);
                }
                body.put("file_id", r.fileId);
                body.put("size", r.size);
                SvipeApi.post("/v1/direct/files", body, token, (res, code, err) -> {
                    if (code == 200 && res != null && !TextUtils.isEmpty(res.optString("url"))) {
                        final String url = res.optString("url");
                        UP.execute(() -> put(r, file, url));
                    } else if (code == 413) {
                        failUpload(r, R.string.SvipeDirectFileTooBig);
                    } else if (code == 429) {
                        failUpload(r, R.string.SvipeDirectFileQuota);
                    } else if (code == 400 || code == 409) {
                        failUpload(r, R.string.SvipeDirectFileFailed);
                    } else {
                        if (code == 401) {
                            SvipeAuth.invalidateAccessToken(r.account);
                        }
                        retryUploadLater(r);
                    }
                });
            } catch (Exception e) {
                FileLog.e(e);
                retryUploadLater(r);
            }
        }));
    }

    /** Upload thread: stream the bytes to the signed URL (no auth header: the signature is the auth). */
    private static void put(Row r, File file, String url) {
        HttpURLConnection conn = null;
        final String key = r.path;
        int code = 0;
        boolean wasCancelled = false;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("PUT");
            conn.setConnectTimeout(20_000);
            conn.setReadTimeout(120_000);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(r.size);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            long sent = 0;
            long lastPost = 0;
            try (InputStream in = new FileInputStream(file); OutputStream out = conn.getOutputStream()) {
                byte[] buf = new byte[65536];
                int n;
                while (sent < r.size && (n = in.read(buf, 0, (int) Math.min(buf.length, r.size - sent))) != -1) {
                    if (cancelled.contains(r.clientId)) {
                        wasCancelled = true;
                        break;
                    }
                    out.write(buf, 0, n);
                    sent += n;
                    long now = System.currentTimeMillis();
                    if (now - lastPost > 150 || sent == r.size) {
                        lastPost = now;
                        postUploadProgress(r.account, key, sent, r.size);
                    }
                }
                out.flush();
            }
            if (!wasCancelled) {
                code = conn.getResponseCode();
            }
        } catch (Exception e) {
            FileLog.e(e);
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignore) {
                }
            }
        }
        final int fcode = code;
        final boolean fcancelled = wasCancelled;
        AndroidUtilities.runOnUIThread(() -> {
            ImageLoader.getInstance().setSvipeFileProgress(key, null);
            if (fcancelled) {
                uploadingClientId = null;
                kick(r.account);
            } else if (fcode >= 200 && fcode < 300) {
                uploadingClientId = null;
                backoff.remove(r.fileId);
                uploadPending.remove(r.clientId);
                setFileState(r.account, r.uid, r.clientId, F_UPLOADED, null);
                NotificationCenter.getInstance(r.account).postNotificationName(NotificationCenter.fileLoaded, key, file);
                // The bytes are there: let the outbox send the message itself (after the row update).
                MessagesStorage.getInstance(r.account).getStorageQueue().postRunnable(() ->
                        AndroidUtilities.runOnUIThread(() -> SvipeDirect.syncNow(r.account)));
            } else if (fcode == 400 || fcode == 413) {
                failUpload(r, R.string.SvipeDirectFileFailed);
            } else {
                retryUploadLater(r);
            }
        });
    }

    private static void postUploadProgress(int account, String key, long done, long total) {
        ImageLoader.getInstance().setSvipeFileProgress(key, new long[]{done, total});
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(account)
                .postNotificationName(NotificationCenter.fileUploadProgressChanged, key, done, total, false));
    }

    private static void retryUploadLater(Row r) {
        noteFailure(r.fileId);
        uploadingClientId = null;
        if (r.path != null) {
            ImageLoader.getInstance().setSvipeFileProgress(r.path, null);
        }
    }

    /** The server will never take this file: the message is removed here and the user is told why. */
    private static void failUpload(Row r, int reason) {
        uploadingClientId = null;
        uploadPending.remove(r.clientId);
        toast(reason);
        SvipeDirect.dropLocal(r.account, r.uid, r.clientId);
        setFileState(r.account, r.uid, r.clientId, F_FAILED, null);
        AndroidUtilities.runOnUIThread(() -> kick(r.account), 300);
    }

    // ---- download ----

    /**
     * FileLoader asked for one of our stand-in documents (a tap on the download button, or Telegram's
     * own auto-download). Any thread.
     */
    public static void requestDownload(int account, TLRPC.Document doc) {
        if (doc == null) {
            return;
        }
        final long id = doc.id;
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            Row r = null;
            try {
                SQLiteDatabase db = storage.getDatabase();
                SvipeDirect.ensureTables(account, db);
                SQLiteCursor c = db.queryFinalized(String.format(Locale.US,
                        "SELECT uid, client_id, file_id, size, sha256, path, out, state, doc_id, name, mime FROM svipe_direct_files WHERE doc_id = %d LIMIT 1", id));
                if (c.next()) {
                    r = readRow(account, c);
                }
                c.dispose();
            } catch (Exception e) {
                FileLog.e(e);
            }
            if (r == null) {
                return;
            }
            final Row row = r;
            AndroidUtilities.runOnUIThread(() -> {
                backoff.remove(row.fileId); // the user asked: no waiting
                startDownload(row);
            });
        });
    }

    public static void cancelDownload(TLRPC.Document doc) {
        if (doc == null) {
            return;
        }
        String name = FileLoader.getAttachFileName(doc);
        if (downloading.contains(name)) {
            cancelled.add(name);
        }
    }

    private static void startDownload(Row r) {
        Meta m = new Meta();
        m.id = r.fileId;
        m.name = r.name;
        m.size = r.size;
        m.mime = r.mime;
        TLRPC.TL_document made = makeDocument(m, 0);
        final String attachName = FileLoader.getAttachFileName(made);
        final File dest = FileLoader.getInstance(r.account).getPathToAttach(made, null, false, true);
        if (dest.isFile() && dest.length() == r.size) {
            setFileState(r.account, r.uid, r.clientId, F_DONE, dest.getAbsolutePath());
            return;
        }
        if (!downloading.add(attachName)) {
            return;
        }
        cancelled.remove(attachName);
        SvipeAuth.ensureToken(r.account, token -> AndroidUtilities.runOnUIThread(() -> {
            if (token == null) {
                endDownload(r, attachName, null, false, true);
                return;
            }
            SvipeApi.get("/v1/direct/files/" + r.fileId, token, (res, code, err) -> {
                if (code == 200 && res != null && !TextUtils.isEmpty(res.optString("url"))) {
                    final String url = res.optString("url");
                    DOWN.execute(() -> fetch(r, made, attachName, dest, url));
                } else {
                    if (code == 401) {
                        SvipeAuth.invalidateAccessToken(r.account);
                    }
                    // 404 "not_uploaded" is normal for a moment after the message lands: retry later.
                    endDownload(r, attachName, null, false, code != 400 && code != 403);
                }
            });
        }));
    }

    /** Download thread: stream to a temp file, verify size + sha256, then move it into place. */
    private static void fetch(Row r, TLRPC.Document doc, String attachName, File dest, String url) {
        HttpURLConnection conn = null;
        File tmp = new File(dest.getAbsolutePath() + ".svipe.tmp");
        boolean ok = false;
        boolean transient_ = true;
        try {
            File parent = dest.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(20_000);
            conn.setReadTimeout(120_000);
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                long got = 0;
                long lastPost = 0;
                boolean stopped = false;
                try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (cancelled.contains(attachName)) {
                            stopped = true;
                            break;
                        }
                        got += n;
                        if (got > r.size) {
                            break;
                        }
                        md.update(buf, 0, n);
                        out.write(buf, 0, n);
                        long now = System.currentTimeMillis();
                        if (now - lastPost > 150) {
                            lastPost = now;
                            final long g = got;
                            ImageLoader.getInstance().setSvipeFileProgress(attachName, new long[]{g, r.size});
                            AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(r.account)
                                    .postNotificationName(NotificationCenter.fileLoadProgressChanged, attachName, g, r.size));
                        }
                    }
                }
                if (stopped) {
                    transient_ = false;
                } else if (got == r.size && (TextUtils.isEmpty(r.sha) || hex(md.digest()).equals(r.sha))) {
                    if (dest.exists()) {
                        dest.delete();
                    }
                    ok = tmp.renameTo(dest);
                } else {
                    FileLog.e("svipe-direct: file " + r.fileId + " failed verification (" + got + "/" + r.size + ")");
                    transient_ = false;
                }
            } else {
                transient_ = code != 403 && code != 400;
            }
        } catch (Exception e) {
            FileLog.e(e);
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignore) {
                }
            }
            if (!ok) {
                tmp.delete();
            }
        }
        final boolean fok = ok;
        final boolean ftransient = transient_;
        AndroidUtilities.runOnUIThread(() -> endDownload(r, attachName, fok ? dest : null, fok, ftransient));
        if (ok && SvipeApkGuard.isApk(doc)) {
            // Same check a Telegram APK gets after download: hash + manifest -> /v1/apk/report -> verdict.
            SvipeApkGuard.onFileLoaded(r.account, doc, dest, null);
        }
    }

    private static void endDownload(Row r, String attachName, File file, boolean ok, boolean retry) {
        downloading.remove(attachName);
        ImageLoader.getInstance().setSvipeFileProgress(attachName, null);
        NotificationCenter nc = NotificationCenter.getInstance(r.account);
        boolean wasCancelled = cancelled.remove(attachName);
        if (ok) {
            backoff.remove(r.fileId);
            setFileState(r.account, r.uid, r.clientId, F_DONE, file.getAbsolutePath());
            nc.postNotificationName(NotificationCenter.fileLoaded, attachName, file);
        } else {
            if (wasCancelled) {
                setFileState(r.account, r.uid, r.clientId, F_FAILED, null); // no more auto-retries; a tap restarts
            } else if (retry) {
                noteFailure(r.fileId);
            } else {
                setFileState(r.account, r.uid, r.clientId, F_FAILED, null);
            }
            nc.postNotificationName(NotificationCenter.fileLoadFailed, attachName, wasCancelled ? 1 : 0);
        }
    }

    /** The local bytes of a Svipe file message, or null if this device does not have them (yet). */
    static File localFile(int account, MessageObject m) {
        TLRPC.Message o = m.messageOwner;
        if (!TextUtils.isEmpty(o.attachPath)) {
            File f = new File(o.attachPath);
            if (f.isFile()) {
                return f;
            }
        }
        File f = FileLoader.getInstance(account).getPathToMessage(o);
        return f != null && f.isFile() ? f : null;
    }

    static void toast(int res) {
        AndroidUtilities.runOnUIThread(() -> Toast.makeText(ApplicationLoader.applicationContext,
                LocaleController.getString(res), Toast.LENGTH_LONG).show());
    }
}
