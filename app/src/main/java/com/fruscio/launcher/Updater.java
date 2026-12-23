package com.fruscio.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;

/**
 * Downloads an app's latest GitHub release (Fruscio's, or the launcher's own) into an install session
 * without committing it, so that the install happens only when the user says so. The session is
 * remembered across restarts.
 */
final class Updater {
    static final String PACKAGE = "com.fruscio.reader";
    /** One preferences file per app: their ready sessions must all survive a cleanup. */
    private static final String FRUSCIO_PREFS = "update";
    private static final String SELF_PREFS = "self";

    /** One download at a time: the background one and a manual check share files and sessions. */
    private static final Object DOWNLOADING = new Object();

    private static final long SNOOZE_MS = 24 * 60 * 60 * 1000L;

    interface Progress {
        void at(String version, int percent);
    }

    private final Context context;
    private final String packageName;
    private final String latest;
    final SharedPreferences prefs;

    static Updater fruscio(Context context) {
        return new Updater(context, PACKAGE, "fruscio", FRUSCIO_PREFS);
    }

    static Updater self(Context context) {
        return new Updater(context, context.getPackageName(), "fruscio-launcher", SELF_PREFS);
    }

    private Updater(Context context, String packageName, String repo, String prefsName) {
        this.context = context;
        this.packageName = packageName;
        latest = "https://api.github.com/repos/backsofangels/" + repo + "/releases/latest";
        prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE);
        noteFinishedInstall();
    }

    /** Version of the installed app, or null. */
    String installedVersion() {
        try {
            return context.getPackageManager().getPackageInfo(packageName, 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    /**
     * Remembers what is about to be installed. Written at once: updating the launcher kills it
     * before any result arrives.
     */
    void installStarting() {
        prefs.edit().putString("pendingTag", readyTag())
                .putLong("pendingAt", System.currentTimeMillis()).commit();
    }

    /** An install that finished unseen: its tag must not be downloaded again. */
    private void noteFinishedInstall() {
        String pending = prefs.getString("pendingTag", null);
        if (pending == null) return;
        try {
            if (context.getPackageManager().getPackageInfo(packageName, 0).lastUpdateTime
                    >= prefs.getLong("pendingAt", 0)) {
                prefs.edit().putString("installedTag", pending).remove("pendingTag").apply();
            }
        } catch (PackageManager.NameNotFoundException ignored) {
            // Not installed: the install did not happen.
        }
    }

    private PackageInstaller installer() {
        return context.getPackageManager().getPackageInstaller();
    }

    /** Id of the downloaded, verified and not yet installed session, or -1. */
    int readySession() {
        int id = prefs.getInt("readyId", -1);
        if (id == -1) return -1;
        String installed = installedVersion();
        if (installer().getSessionInfo(id) == null
                || (installed != null && !Versions.isNewer(readyTag(), installed))) {
            forgetReady();
            return -1;
        }
        return id;
    }

    /** The user put the update off: neither offer it nor announce it. */
    boolean snoozed() {
        return System.currentTimeMillis() < prefs.getLong("snoozeUntil", 0);
    }

    void snooze() {
        prefs.edit().putLong("snoozeUntil", System.currentTimeMillis() + SNOOZE_MS).apply();
    }

    String readyTag() {
        return prefs.getString("readyTag", "");
    }

    /** Drops the remembered session and the APK it holds. */
    void forgetReady() {
        int id = prefs.getInt("readyId", -1);
        prefs.edit().remove("readyId").remove("readyTag").apply();
        if (id != -1) abandon(id);
    }

    /** Removes what an interrupted run left behind, keeping the ready downloads. */
    void abandonLeftovers() {
        int fruscio = readyId(FRUSCIO_PREFS);
        int self = readyId(SELF_PREFS);
        for (PackageInstaller.SessionInfo session : installer().getMySessions()) {
            // From 0.9 the user has accepted and Android is installing: leave it alone.
            int id = session.getSessionId();
            if (id != fruscio && id != self && session.getProgress() < 0.9f) {
                abandon(session.getSessionId());
            }
        }
    }

    private int readyId(String prefsName) {
        return context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).getInt("readyId", -1);
    }

    private void abandon(int id) {
        try {
            installer().abandonSession(id);
        } catch (SecurityException ignored) {
            // Already finished.
        }
    }

    /**
     * Downloads the latest release if it is wanted and none is waiting. Blocking: call it off the
     * main thread.
     */
    void download(Progress progress) throws Exception {
        synchronized (DOWNLOADING) {
            // Only under the lock: a session another thread is writing must not count as left over.
            abandonLeftovers();
            if (readySession() == -1) fetch(progress);
        }
    }

    private void fetch(Progress progress) throws Exception {
        JSONObject release;
        try (InputStream in = open(latest)) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            copy(in, body, null, 0, null, null);
            release = new JSONObject(body.toString("UTF-8"));
        }
        String tag = release.getString("tag_name");
        if (!Versions.wanted(tag, installedVersion(), prefs.getString("installedTag", null),
                prefs.getString("skipTag", null))) {
            return;
        }
        JSONArray assets = release.getJSONArray("assets");
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.getJSONObject(i);
            if (asset.getString("name").endsWith(".apk")) {
                stage(tag, asset, progress);
                return;
            }
        }
        throw new IOException("No APK in release " + tag);
    }

    /** Downloads the APK, checks it, moves it into an install session and deletes the file. */
    private void stage(String tag, JSONObject asset, Progress progress) throws Exception {
        File apk = new File(context.getCacheDir(), packageName + ".apk");
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            String version = tag.replaceFirst("^v", "");
            progress.at(version, 0);
            try (InputStream in = open(asset.getString("browser_download_url"));
                 OutputStream out = new FileOutputStream(apk)) {
                copy(in, out, sha, asset.getLong("size"), version, progress);
            }
            StringBuilder actual = new StringBuilder("sha256:");
            for (byte b : sha.digest()) actual.append(String.format("%02x", b));
            if (!actual.toString().equals(asset.getString("digest"))) {
                throw new IOException("Digest mismatch");
            }
            if (!matchesInstalled(apk)) {
                // Android would refuse it: remember, tell the user once, do not download it again.
                prefs.edit().putString("skipTag", tag).putBoolean("incompatible", true).apply();
                return;
            }
            commitToSession(tag, apk);
        } finally {
            apk.delete();
        }
    }

    /** Right package and, when the app is installed, signed with the same key. */
    @SuppressWarnings("deprecation") // signingInfo needs API 28
    private boolean matchesInstalled(File apk) throws IOException {
        PackageManager manager = context.getPackageManager();
        PackageInfo downloaded =
                manager.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
        if (downloaded == null) throw new IOException("Unreadable APK");
        if (!packageName.equals(downloaded.packageName)) return false;
        try {
            PackageInfo installed = manager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES);
            return new HashSet<>(Arrays.asList(installed.signatures))
                    .equals(new HashSet<>(Arrays.asList(downloaded.signatures)));
        } catch (PackageManager.NameNotFoundException e) {
            return true; // first install: nothing to match
        }
    }

    private void commitToSession(String tag, File apk) throws IOException {
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(packageName);
        int id = installer().createSession(params);
        try (PackageInstaller.Session session = installer().openSession(id)) {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
                copy(in, out, null, 0, null, null);
                session.fsync(out);
            }
            prefs.edit().putInt("readyId", id).putString("readyTag", tag).apply();
        } catch (IOException | RuntimeException e) {
            abandon(id);
            throw e;
        }
    }

    private static InputStream open(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(30000);
        connection.setRequestProperty("User-Agent", "fruscio-launcher");
        return connection.getInputStream();
    }

    private static void copy(InputStream in, OutputStream out, MessageDigest sha, long size,
            String version, Progress progress) throws IOException {
        byte[] buffer = new byte[65536];
        long total = 0;
        int shown = 0;
        for (int n; (n = in.read(buffer)) != -1; ) {
            out.write(buffer, 0, n);
            if (sha != null) sha.update(buffer, 0, n);
            total += n;
            int percent = size > 0 ? (int) (total * 100 / size) : 0;
            if (progress != null && percent != shown) progress.at(version, shown = percent);
        }
    }
}
