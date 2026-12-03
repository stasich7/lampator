package ru.lampadl;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.AlertListener;
import org.libtorrent4j.ErrorCode;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.InfoHash;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.Sha1Hash;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;
import org.libtorrent4j.Vectors;
import org.libtorrent4j.alerts.Alert;
import org.libtorrent4j.alerts.AlertType;
import org.libtorrent4j.alerts.SaveResumeDataAlert;
import org.libtorrent4j.alerts.TorrentAlert;
import org.libtorrent4j.swig.add_torrent_params;
import org.libtorrent4j.swig.error_code;
import org.libtorrent4j.swig.libtorrent;
import org.libtorrent4j.swig.torrent_flags_t;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Торрент-движок (libtorrent) + реестр загрузок.
 * Отвечает на команды в стиле Transmission RPC, чтобы плагин Lampa работал без изменений.
 */
public class TorrentEngine {

    private static final String TAG = "LampaDL";

    private final SessionManager sm = new SessionManager();
    private volatile File saveDir;
    private final File legacyDir;
    private final File internalDir;
    private final File stateDir;
    private final File registryFile;
    private JSONObject registry;
    private final Object cacheLock = new Object();
    private final java.util.Map<String, Object[]> cache = new java.util.HashMap<>();
    private final java.util.Map<String, Object[]> inflight = new java.util.HashMap<>();
    private volatile long lastSlowLog;
    private final java.util.concurrent.ConcurrentHashMap<String, JSONObject> snap = new java.util.concurrent.ConcurrentHashMap<>();
    private final Object snapLock = new Object();
    private volatile Thread snapThread;
    private volatile long callStart;
    private final java.util.concurrent.ConcurrentHashMap<String, TorrentHandle> handles = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Boolean> pausedCache = new java.util.concurrent.ConcurrentHashMap<>();
    private int passes;
    private volatile long freeSpaceCache = -1;
    private final java.util.Set<String> hashNameLogged = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    public TorrentEngine(Context ctx) {
        legacyDir = legacyDir(ctx);
        internalDir = internalDir(ctx);
        saveDir = pickSaveDir(ctx);
        stateDir = new File(ctx.getFilesDir(), "state");
        //noinspection ResultOfMethodCallIgnored
        stateDir.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        saveDir.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        legacyDir.mkdirs();
        registryFile = new File(ctx.getFilesDir(), "registry.json");
        registry = loadRegistry();
    }

    public static File internalDir(Context ctx) {
        return new File(ctx.getFilesDir(), "LampaDL");
    }

    public static boolean useInternal(Context ctx) {
        return ctx.getSharedPreferences("lampadl", Context.MODE_PRIVATE).getBoolean("internal", false);
    }

    public static void setUseInternal(Context ctx, boolean v) {
        ctx.getSharedPreferences("lampadl", Context.MODE_PRIVATE).edit().putBoolean("internal", v).apply();
    }

    public static File pickSaveDir(Context ctx) {
        return useInternal(ctx) ? internalDir(ctx) : legacyDir(ctx);
    }

    public void setSaveDir(File d) {
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        saveDir = d;
        freeSpaceCache = -1;
        wakeSnapshots();
    }

    private File dirOf(JSONObject e) {
        String d = e == null ? "" : e.optString("dir", "");
        return d.isEmpty() ? legacyDir : new File(d);
    }

    private synchronized File dirFor(String hash) {
        return dirOf(registry.optJSONObject(hash));
    }

    /** Папка по умолчанию: флешка (папка приложения на ней), иначе общая память. */
    public static File legacyDir(Context ctx) {
        File[] dirs = ctx.getExternalFilesDirs(null);
        if (dirs != null) {
            for (File d : dirs) {
                if (d == null) continue;
                try {
                    if (Environment.isExternalStorageRemovable(d)
                            && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(d))) {
                        return new File(d, "LampaDL");
                    }
                } catch (Exception ignored) {
                }
            }
        }
        File ext = ctx.getExternalFilesDir(null);
        return new File(ext != null ? ext : ctx.getFilesDir(), "LampaDL");
    }

    public File getSaveDir() {
        return saveDir;
    }

    /* ---------------- запуск ---------------- */

    public void start() {
        sm.addListener(new AlertListener() {
            @Override
            public int[] types() {
                return new int[]{
                        AlertType.ADD_TORRENT.swig(),
                        AlertType.METADATA_RECEIVED.swig(),
                        AlertType.TORRENT_FINISHED.swig(),
                        AlertType.SAVE_RESUME_DATA.swig()
                };
            }

            @Override
            public void alert(Alert<?> alert) {
                try {
                    onAlert(alert);
                } catch (Throwable e) {
                    AppLog.error(TAG, "alert", e);
                }
            }
        });
        Thread cur = Thread.currentThread();
        String curName = cur.getName();
        cur.setName("ltsess");
        try {
            sm.start();
        } finally {
            cur.setName(curName);
        }
        limitActiveDownloads(2);
        restore();
        startSnapshots();
    }

    private void limitActiveDownloads(int n) {
        try {
            SettingsPack sp = new SettingsPack();
            boolean ok = false;
            for (String name : new String[]{"setActiveDownloads", "activeDownloads"}) {
                try {
                    sp.getClass().getMethod(name, int.class).invoke(sp, n);
                    ok = true;
                    break;
                } catch (Throwable ignored) {
                }
            }
            if (ok) {
                sm.applySettings(sp);
                AppLog.warn(TAG, "active downloads limit = " + n);
            } else {
                AppLog.warn(TAG, "active downloads limit: setter not found");
            }
        } catch (Throwable e) {
            AppLog.error(TAG, "limitActiveDownloads", e);
        }
    }

    private void startWatchdog() {
        Thread wd = new Thread(() -> {
            long lastDump = 0;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    return;
                }
                long cs = callStart;
                long now = System.currentTimeMillis();
                if (cs != 0 && now - cs > 2500 && now - lastDump > 60000) {
                    lastDump = now;
                    AppLog.warn(TAG, "snapshot call stuck " + (now - cs) + " ms\n" + AppLog.dumpThreads() + AppLog.nativeThreads());
                }
            }
        }, "lampadl-watchdog");
        wd.setDaemon(true);
        wd.start();
    }

    private void startSnapshots() {
        startWatchdog();
        Thread th = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                long t0 = System.currentTimeMillis();
                passes++;
                if (passes % 20 == 0) pausedCache.clear();
                try {
                    callStart = t0;
                    try {
                        freeSpaceCache = saveDir.getUsableSpace();
                    } catch (Throwable ignored) {
                    }
                    List<String> hashes = keys();
                    for (String h : hashes) {
                        if (Thread.currentThread().isInterrupted()) return;
                        try {
                            JSONObject e;
                            synchronized (this) {
                                JSONObject r = registry.optJSONObject(h);
                                if (r == null) continue;
                                e = new JSONObject(r.toString());
                            }
                            callStart = System.currentTimeMillis();
                            snap.put(h, describe(h, e, false));
                        } catch (Throwable ex) {
                            AppLog.error(TAG, "snapshot " + h, ex);
                        }
                    }
                    snap.keySet().retainAll(new java.util.HashSet<>(hashes));
                } catch (Throwable ex) {
                    AppLog.error(TAG, "snapshot pass", ex);
                }
                callStart = 0;
                long took = System.currentTimeMillis() - t0;
                if (took > 3000) slow("slow snapshot pass: " + took + " ms");
                synchronized (snapLock) {
                    try {
                        snapLock.wait(1500);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
        }, "lampadl-snapshot");
        th.setDaemon(true);
        snapThread = th;
        th.start();
    }

    private void wakeSnapshots() {
        synchronized (snapLock) {
            snapLock.notifyAll();
        }
    }

    public void stop() {
        Thread st = snapThread;
        if (st != null) st.interrupt();
        try {
            saveAllResume();
            Thread.sleep(500);
        } catch (Throwable ignored) {
        }
        sm.stop();
    }

    private void onAlert(Alert<?> alert) {
        AlertType t = alert.type();
        if (t == AlertType.SAVE_RESUME_DATA) {
            SaveResumeDataAlert a = (SaveResumeDataAlert) alert;
            String hash = keyFor(a.handle());
            if (hash == null) return; // уже удалён
            byte[] data = AddTorrentParams.writeResumeDataBuf(a.params());
            writeFile(new File(stateDir, hash + ".resume"), data);
            return;
        }
        TorrentHandle th = ((TorrentAlert<?>) alert).handle();
        if (th == null || !th.isValid()) return;
        if (t == AlertType.ADD_TORRENT) {
            String key = keyFor(th);
            if (key != null) {
                handles.remove(key);
                try {
                    TorrentHandle own = sm.find(Sha1Hash.parseHex(key));
                    if (own != null) handles.put(key, own);
                } catch (Throwable ignored) {
                }
                pausedCache.remove(key);
            }
            boolean flagged;
            synchronized (this) {
                JSONObject e = key != null ? registry.optJSONObject(key) : null;
                flagged = e != null && e.has("nospace");
            }
            if (flagged) {
                th.unsetFlags(TorrentFlags.AUTO_MANAGED);
                th.pause();
            }
        }
        if (t == AlertType.METADATA_RECEIVED) {
            checkSpace(th);
        }
        if (t == AlertType.TORRENT_FINISHED) {
            // скачали — останавливаем раздачу, чтобы не грузить приставку
            th.unsetFlags(TorrentFlags.AUTO_MANAGED);
            th.pause();
            String doneKey = keyFor(th);
            if (doneKey != null) pausedCache.remove(doneKey);
            synchronized (this) {
                JSONObject e = doneKey != null ? registry.optJSONObject(doneKey) : null;
                if (e != null) {
                    try {
                        e.put("done", true);
                    } catch (Exception ignored) {
                    }
                    saveRegistry();
                }
            }
        }
        th.saveResumeData(TorrentHandle.SAVE_INFO_DICT);
    }

    /** Возвращает загрузки после перезапуска приложения. */
    private void restore() {
        for (String hash : keys()) {
            JSONObject e;
            synchronized (this) {
                e = registry.optJSONObject(hash);
            }
            try {
                File resume = new File(stateDir, hash + ".resume");
                if (resume.exists()) {
                    error_code ec = new error_code();
                    add_torrent_params p = libtorrent.read_resume_data_ex(
                            Vectors.bytes2byte_vector(Files.readAllBytes(resume.toPath())), ec);
                    if (ec.value() == 0) {
                        p.setSave_path(dirOf(e).getAbsolutePath());
                        sm.swig().async_add_torrent(p);
                        continue;
                    }
                }
                File tf = new File(stateDir, hash + ".torrent");
                if (tf.exists()) {
                    sm.download(new TorrentInfo(tf), dirOf(e));
                } else if (e != null && e.optString("magnet").length() > 0) {
                    sm.download(e.optString("magnet"), dirOf(e), new torrent_flags_t());
                }
            } catch (Throwable ex) {
                AppLog.error(TAG, "restore " + hash, ex);
            }
        }
    }

    public void saveAllResume() {
        for (String key : keys()) {
            TorrentHandle th = find(key);
            if (th != null && th.needSaveResumeData()) th.saveResumeData(TorrentHandle.SAVE_INFO_DICT);
        }
    }

    /* ---------------- RPC ---------------- */

    public JSONObject rpc(JSONObject req) {
        JSONObject res = new JSONObject();
        try {
            String method = req.optString("method");
            JSONObject args = req.optJSONObject("arguments");
            if (args == null) args = new JSONObject();
            JSONObject out;
            if (!method.equals("torrent-get") && !method.equals("session-get")) {
                invalidate();
                wakeSnapshots();
            }
            switch (method) {
                case "torrent-add":
                    out = add(args.optString("filename"), args.optString("name"));
                    break;
                case "torrent-get":
                    out = getShared(args.optJSONArray("ids"), wantFiles(args));
                    break;
                case "torrent-remove":
                    out = remove(args.optJSONArray("ids"), args.optBoolean("delete-local-data", false));
                    break;
                case "torrent-start":
                    out = startStop(args.optJSONArray("ids"), true);
                    break;
                case "torrent-stop":
                    out = startStop(args.optJSONArray("ids"), false);
                    break;
                case "session-get":
                    out = new JSONObject()
                            .put("download-dir", saveDir.getAbsolutePath())
                            .put("version", "LampaDL 1.1");
                    if (freeSpaceCache >= 0) out.put("download-dir-free-space", freeSpaceCache);
                    break;
                default:
                    throw new IllegalArgumentException("unknown method " + method);
            }
            res.put("result", "success");
            res.put("arguments", out);
        } catch (Throwable e) {
            AppLog.error(TAG, "rpc " + req.optString("method"), e);
            try {
                res.put("result", e.getMessage() != null ? e.getMessage() : e.toString());
            } catch (Exception ignored) {
            }
        }
        return res;
    }

    private JSONObject add(String link, String title) throws Exception {
        if (link == null || link.isEmpty()) throw new IllegalArgumentException("пустая ссылка");

        if (!link.toLowerCase(Locale.US).startsWith("magnet:")) {
            Object got = fetch(link, 0);
            if (got instanceof String) return add((String) got, title); // редирект на magnet
            byte[] data = (byte[]) got;
            TorrentInfo ti = new TorrentInfo(data);
            String hash = keyOf(ti.infoHashes());
            boolean dup;
            synchronized (this) {
                dup = registry.has(hash);
                if (!dup) {
                    writeFile(new File(stateDir, hash + ".torrent"), data);
                    JSONObject entry = new JSONObject()
                            .put("name", ti.name())
                            .put("added", System.currentTimeMillis());
                    if (title != null && !title.isEmpty()) entry.put("title", title);
                    File target = saveDir;
                    entry.put("dir", target.getAbsolutePath());
                    //noinspection ResultOfMethodCallIgnored
                    target.mkdirs();
                    if (ti.totalSize() + SPACE_MARGIN > target.getUsableSpace()) entry.put("nospace", true);
                    registry.put(hash, entry);
                    saveRegistry();
                }
            }
            AppLog.warn(TAG, "add torrent-file: hash=" + hash + " dup=" + dup + " torrentName='" + ti.name() + "' title='" + title + "'");
            if (dup) setTitle(hash, title);
            if (!dup || find(hash) == null) sm.download(ti, dirFor(hash));
            return added(hash, ti.name(), dup);
        }

        AddTorrentParams p = AddTorrentParams.parseMagnetUri(link);
        String hash = keyOf(p.getInfoHashes());
        String name = p.getName();
        if (name == null || name.isEmpty()) name = hash;
        boolean dup;
        synchronized (this) {
            dup = registry.has(hash);
            if (!dup) {
                JSONObject entry = new JSONObject()
                        .put("name", name)
                        .put("magnet", link)
                        .put("added", System.currentTimeMillis());
                if (title != null && !title.isEmpty()) entry.put("title", title);
                File target = saveDir;
                entry.put("dir", target.getAbsolutePath());
                //noinspection ResultOfMethodCallIgnored
                target.mkdirs();
                registry.put(hash, entry);
                saveRegistry();
            }
        }
        AppLog.warn(TAG, "add magnet: hash=" + hash + " dup=" + dup + " dn='" + p.getName() + "' title='" + title + "'");
        if (dup) setTitle(hash, title);
        if (!dup || find(hash) == null) sm.download(link, dirFor(hash), new torrent_flags_t());
        return added(hash, name, dup);
    }

    private static String keyOf(InfoHash ih) {
        return (ih.hasV1() ? ih.getV1() : ih.getBest()).toHex();
    }

    private static JSONObject added(String hash, String name, boolean dup) throws Exception {
        JSONObject t = new JSONObject().put("id", hash).put("hashString", hash).put("name", name);
        return new JSONObject().put(dup ? "torrent-duplicate" : "torrent-added", t);
    }

    /** Скачивает .torrent по ссылке. Возвращает byte[] или String с magnet-ссылкой. */
    private Object fetch(String link, int depth) throws Exception {
        if (depth > 5) throw new IllegalStateException("слишком много перенаправлений");
        HttpURLConnection c = (HttpURLConnection) new URL(link).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "LampaDL/1.0");
        int code = c.getResponseCode();
        if (code >= 300 && code < 400) {
            String loc = c.getHeaderField("Location");
            c.disconnect();
            if (loc == null) throw new IllegalStateException("пустое перенаправление");
            if (loc.toLowerCase(Locale.US).startsWith("magnet:")) return loc;
            return fetch(new URL(new URL(link), loc).toString(), depth + 1);
        }
        if (code != 200) throw new IllegalStateException("не удалось скачать .torrent: HTTP " + code);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 20 * 1024 * 1024) throw new IllegalStateException(".torrent слишком большой");
            }
            return bos.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private static boolean wantFiles(JSONObject args) {
        JSONArray f = args.optJSONArray("fields");
        if (f == null) return true;
        for (int i = 0; i < f.length(); i++) {
            if ("files".equals(f.optString(i))) return true;
        }
        return false;
    }

    private synchronized List<String> keys() {
        List<String> list = new ArrayList<>();
        Iterator<String> it = registry.keys();
        while (it.hasNext()) list.add(it.next());
        return list;
    }

    private synchronized void setTitle(String hash, String title) {
        if (title == null || title.isEmpty()) return;
        JSONObject r = registry.optJSONObject(hash);
        if (r == null || r.optString("title").length() > 0) return;
        try {
            r.put("title", title);
        } catch (Exception ignored) {
        }
        saveRegistry();
    }

    private synchronized void rememberName(String hash, String name) {
        JSONObject r = registry.optJSONObject(hash);
        if (r == null || name.equals(r.optString("name"))) return;
        try {
            r.put("name", name);
        } catch (Exception ignored) {
        }
        saveRegistry();
    }

    private void slow(String msg) {
        long now = System.currentTimeMillis();
        if (now - lastSlowLog < 5000) return;
        lastSlowLog = now;
        AppLog.warn(TAG, msg);
    }

    private void invalidate() {
        synchronized (cacheLock) {
            cache.clear();
        }
    }

    @SuppressWarnings("unchecked")
    private JSONObject getShared(JSONArray ids, boolean files) throws Exception {
        String key = (files ? "F|" : "L|") + (ids == null ? "*" : ids.toString());
        java.util.concurrent.FutureTask<JSONObject> task;
        boolean owner = false;
        synchronized (cacheLock) {
            long now = System.currentTimeMillis();
            Object[] c = cache.get(key);
            if (c != null && now - (Long) c[0] < 1000) return (JSONObject) c[1];
            Object[] f = inflight.get(key);
            if (f != null && now - (Long) f[0] > 15000) f = null;
            if (f != null) {
                if (c != null && now - (Long) c[0] < 30000) return (JSONObject) c[1];
                task = (java.util.concurrent.FutureTask<JSONObject>) f[1];
            } else {
                final JSONArray fids = ids;
                final boolean ffiles = files;
                task = new java.util.concurrent.FutureTask<>(() -> get(fids, ffiles));
                inflight.put(key, new Object[]{now, task});
                owner = true;
            }
        }
        if (owner) {
            task.run();
            synchronized (cacheLock) {
                Object[] f = inflight.get(key);
                if (f != null && f[1] == task) inflight.remove(key);
                try {
                    cache.put(key, new Object[]{System.currentTimeMillis(), task.get()});
                } catch (Exception ignored) {
                }
            }
        }
        try {
            return task.get(9, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        }
    }

    private JSONObject get(JSONArray ids, boolean files) throws Exception {
        long t0 = System.currentTimeMillis();
        List<String> hashes = new ArrayList<>();
        List<JSONObject> entries = new ArrayList<>();
        synchronized (this) {
            Iterator<String> it = registry.keys();
            while (it.hasNext()) {
                String hash = it.next();
                if (ids != null && !contains(ids, hash)) continue;
                hashes.add(hash);
                entries.add(new JSONObject(registry.getJSONObject(hash).toString()));
            }
        }
        JSONArray list = new JSONArray();
        for (int i = 0; i < hashes.size(); i++) {
            try {
                if (!files) {
                    JSONObject d = snap.get(hashes.get(i));
                    list.put(d != null ? d : placeholderOf(hashes.get(i), entries.get(i)));
                    continue;
                }
                list.put(describe(hashes.get(i), entries.get(i), files));
            } catch (Throwable ex) {
                AppLog.error(TAG, "describe " + hashes.get(i), ex);
            }
        }
        long took = System.currentTimeMillis() - t0;
        if (took > 500) slow("slow torrent-get: " + took + " ms, torrents=" + hashes.size() + ", files=" + files);
        return new JSONObject().put("torrents", list);
    }

    private JSONObject placeholderOf(String hash, JSONObject e) throws Exception {
        String fallback = e.optBoolean("done") || e.optString("title").isEmpty()
                ? e.optString("name", hash) : e.optString("title");
        return new JSONObject()
                .put("id", hash)
                .put("hashString", hash)
                .put("addedDate", e.optLong("added") / 1000)
                .put("error", 0)
                .put("errorString", "")
                .put("name", fallback)
                .put("percentDone", e.optBoolean("done") ? 1 : 0)
                .put("status", 2)
                .put("rateDownload", 0)
                .put("eta", -1)
                .put("sizeWhenDone", 0)
                .put("downloadedEver", 0)
                .put("rateUpload", 0)
                .put("peersConnected", 0)
                .put("peersSendingToUs", 0)
                .put("seedsTotal", -1)
                .put("peersTotal", -1)
                .put("files", new JSONArray());
    }

    private JSONObject describe(String hash, JSONObject e, boolean wantFiles) throws Exception {
        JSONObject t = new JSONObject()
                .put("id", hash)
                .put("hashString", hash)
                .put("addedDate", e.optLong("added") / 1000)
                .put("error", 0)
                .put("errorString", "");

        TorrentHandle th = find(hash);
        if (th == null) return placeholderOf(hash, e);

        long ts0 = System.currentTimeMillis();
        TorrentStatus st = th.status();
        long tsMs = System.currentTimeMillis() - ts0;
        if (tsMs > 500) slow("slow th.status(): " + tsMs + " ms, hash=" + hash);
        boolean meta = st.hasMetadata();
        String stName = st.name();
        boolean stEmpty = stName == null || stName.isEmpty();
        String name = stEmpty ? e.optString("name", hash) : stName;
        if (meta && stEmpty && name.matches("(?i)[0-9a-f]{32,64}")) {
            TorrentInfo ti0 = th.torrentFile();
            if (ti0 != null && ti0.isValid() && ti0.name() != null && !ti0.name().isEmpty()) name = ti0.name();
        }
        if (meta && !name.equals(e.optString("name"))) rememberName(hash, name);
        if (name.matches("(?i)[0-9a-f]{32,64}") && hashNameLogged.add(hash)) {
            AppLog.warn(TAG, "hash-like name: hash=" + hash + " meta=" + meta + " st.name='" + st.name() + "' regName='" + e.optString("name") + "' title='" + e.optString("title") + "'");
        }
        String title = e.optString("title", "");
        if (!meta && title.length() > 0) name = title;

        long wanted = st.totalWanted();
        long done = st.totalWantedDone();
        boolean finished = st.isFinished() || st.isSeeding();
        double pct = finished ? 1.0 : (wanted > 0 ? (double) done / wanted : 0);
        if (!finished && pct >= 1.0) pct = 0.999;
        int rate = st.downloadPayloadRate();

        boolean paused = isPaused(hash, th);
        int status;
        switch (st.state()) {
            case CHECKING_FILES:
            case CHECKING_RESUME_DATA:
                status = 2;
                break;
            case FINISHED:
            case SEEDING:
                status = 6;
                break;
            default:
                status = 4;
        }
        if (!meta) status = 2;
        if (paused) status = 0;

        t.put("name", name)
                .put("percentDone", pct)
                .put("status", status)
                .put("rateDownload", rate)
                .put("eta", rate > 0 ? (wanted - done) / rate : -1)
                .put("sizeWhenDone", wanted)
                .put("downloadedEver", done)
                .put("rateUpload", st.uploadPayloadRate())
                // подключено к нам: всего пиров и из них сидов
                .put("peersConnected", st.numPeers())
                .put("peersSendingToUs", st.numSeeds())
                // известно в рое (по трекеру/DHT): сидов и личеров
                .put("seedsTotal", st.numComplete() >= 0 ? st.numComplete() : st.listSeeds())
                .put("peersTotal", st.numIncomplete() >= 0 ? st.numIncomplete() : Math.max(0, st.listPeers() - st.listSeeds()));

        ErrorCode ec = st.errorCode();
        if (ec != null && ec.isError()) {
            t.put("error", 3).put("errorString", ec.getMessage());
        }
        if (e.has("nospace") && paused) {
            t.put("error", 3).put("errorString", "Не хватает места: нужно ещё "
                    + Fmt.size(Math.max(0, wanted - done)) + ", свободно " + Fmt.size(Math.max(0, freeSpaceCache)));
        }

        if (wantFiles) {
        JSONArray files = new JSONArray();
        TorrentInfo ti = th.torrentFile();
        if (ti != null && ti.isValid()) {
            FileStorage fs = ti.files();
            long[] prog = th.fileProgress(TorrentHandle.PIECE_GRANULARITY);
            for (int i = 0; i < fs.numFiles(); i++) {
                files.put(new JSONObject()
                        .put("name", fs.filePath(i))
                        .put("length", fs.fileSize(i))
                        .put("bytesCompleted", prog != null && i < prog.length ? prog[i] : 0));
            }
        }
        t.put("files", files);
        }
        return t;
    }

    private JSONObject remove(JSONArray ids, boolean deleteData) throws Exception {
        if (ids == null) return new JSONObject();
        for (int i = 0; i < ids.length(); i++) {
            String hash = ids.optString(i).toLowerCase(Locale.US);
            String name;
            File dir;
            pausedCache.remove(hash);
            synchronized (this) {
                JSONObject e = registry.optJSONObject(hash);
                name = e != null ? e.optString("name") : "";
                dir = dirOf(e);
                registry.remove(hash);
                saveRegistry();
            }
            new File(stateDir, hash + ".resume").delete();
            new File(stateDir, hash + ".torrent").delete();

            TorrentHandle th = find(hash);
            handles.remove(hash);
            if (th != null) {
                if (deleteData) sm.remove(th, SessionHandle.DELETE_FILES);
                else sm.remove(th);
            } else if (deleteData && name.length() > 0 && !name.contains("..") && !name.contains("/")) {
                deleteRecursive(new File(dir, name));
            }
        }
        return new JSONObject();
    }

    private JSONObject startStop(JSONArray ids, boolean start) {
        if (ids == null) return new JSONObject();
        for (int i = 0; i < ids.length(); i++) {
            TorrentHandle th = find(ids.optString(i));
            if (th == null) continue;
            pausedCache.remove(ids.optString(i).toLowerCase(Locale.US));
            if (start) {
                synchronized (this) {
                    JSONObject e = registry.optJSONObject(ids.optString(i).toLowerCase(Locale.US));
                    if (e != null) e.remove("nospace");
                }
                th.setFlags(TorrentFlags.AUTO_MANAGED);
                th.resume();
                checkSpace(th);
            } else {
                th.unsetFlags(TorrentFlags.AUTO_MANAGED);
                th.pause();
            }
            th.saveResumeData(TorrentHandle.SAVE_INFO_DICT);
        }
        return new JSONObject();
    }

    /** Короткая сводка для уведомления: «Качается 2 · 45% · 3.2 МБ/с». */
    public String summary() {
        try {
            JSONArray ts = getShared(null, false).getJSONArray("torrents");
            int active = 0, done = 0;
            long wanted = 0, have = 0, rate = 0;
            for (int i = 0; i < ts.length(); i++) {
                JSONObject t = ts.getJSONObject(i);
                if (t.optDouble("percentDone") >= 1) {
                    done++;
                    continue;
                }
                if (t.optInt("status") == 0) continue;
                active++;
                wanted += t.optLong("sizeWhenDone");
                have += t.optLong("downloadedEver");
                rate += t.optLong("rateDownload");
            }
            if (active == 0) return done > 0 ? "Скачано: " + done + ". Активных загрузок нет" : "Загрузок нет";
            int pct = wanted > 0 ? (int) (have * 100 / wanted) : 0;
            return "Качается: " + active + " · " + pct + "% · " + Fmt.size(rate) + "/с";
        } catch (Throwable e) {
            return "Загрузки: нет данных";
        }
    }

    private static final long SPACE_MARGIN = 200L * 1024 * 1024;

    /** Если для докачки не хватает места — ставим на паузу и помечаем, чтобы Lampa это показала. */
    private void checkSpace(TorrentHandle th) {
        try {
            TorrentStatus st = th.status();
            if (!st.hasMetadata() || st.isFinished() || st.isSeeding()) return;
            if (st.state() == TorrentStatus.State.CHECKING_FILES
                    || st.state() == TorrentStatus.State.CHECKING_RESUME_DATA) return;
            long need = st.totalWanted() - st.totalWantedDone();
            String dk = keyFor(th);
            long free = (dk != null ? dirFor(dk) : saveDir).getUsableSpace();
            if (need + SPACE_MARGIN <= free) return;
            th.unsetFlags(TorrentFlags.AUTO_MANAGED);
            th.pause();
            String key = keyFor(th);
            if (key == null) return;
            pausedCache.remove(key);
            synchronized (this) {
                JSONObject e = registry.optJSONObject(key);
                if (e != null) {
                    e.put("nospace", true);
                    saveRegistry();
                }
            }
            Log.w(TAG, "no space: need " + need + ", free " + free);
        } catch (Throwable e) {
            AppLog.error(TAG, "checkSpace", e);
        }
    }

    /* ---------------- файлы ---------------- */

    /** Безопасно превращает путь из URL в файл внутри папки загрузок. */
    public File resolveFile(String relative) {
        File[] roots = new File[]{legacyDir, internalDir, saveDir};
        for (File base : roots) {
            try {
                File f = new File(base, relative).getCanonicalFile();
                String root = base.getCanonicalPath() + File.separator;
                if (f.getPath().startsWith(root) && f.isFile()) return f;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /* ---------------- служебное ---------------- */

    /** Ключ реестра для торрента (v1-хэш или «лучший» хэш, как его записали при добавлении). */
    private String keyFor(TorrentHandle th) {
        try {
            InfoHash ih = new InfoHash(th.swig().info_hashes());
            String v1 = ih.getV1().toHex();
            String best = ih.getBest().toHex();
            synchronized (this) {
                if (registry.has(v1)) return v1;
                if (registry.has(best)) return best;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private boolean isPaused(String hash, TorrentHandle th) {
        Boolean c = pausedCache.get(hash);
        if (c != null) return c;
        boolean p = th.getFlags().and_(TorrentFlags.PAUSED).non_zero();
        pausedCache.put(hash, p);
        return p;
    }

    private TorrentHandle find(String hash) {
        String key = hash.toLowerCase(Locale.US);
        try {
            TorrentHandle cached = handles.get(key);
            if (cached != null) {
                if (cached.isValid()) return cached;
                handles.remove(key);
            }
            TorrentHandle th = sm.find(Sha1Hash.parseHex(key));
            if (th != null) handles.put(key, th);
            return th;
        } catch (Throwable e) {
            return null;
        }
    }

    private static boolean contains(JSONArray arr, String hash) {
        for (int i = 0; i < arr.length(); i++) {
            if (hash.equalsIgnoreCase(arr.optString(i))) return true;
        }
        return false;
    }

    private JSONObject loadRegistry() {
        try {
            if (registryFile.exists()) {
                return new JSONObject(new String(Files.readAllBytes(registryFile.toPath()), "UTF-8"));
            }
        } catch (Exception e) {
            AppLog.error(TAG, "registry", e);
        }
        return new JSONObject();
    }

    private synchronized void saveRegistry() {
        try {
            writeFile(registryFile, registry.toString().getBytes("UTF-8"));
        } catch (Exception e) {
            AppLog.error(TAG, "save registry", e);
        }
    }

    private static void writeFile(File f, byte[] data) {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
        } catch (Exception e) {
            AppLog.error(TAG, "write " + f, e);
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(f);
    }

    private static void deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
