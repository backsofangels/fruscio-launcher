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
 * Downloads the latest Fruscio release into an install session without committing it, so that the
 * install happens only when the user says so. The session is remembered across restarts.
 */
final class Updater {
    static final String PACKAGE = "com.fruscio.reader";
    private static final String LATEST =
            "https://api.github.com/repos/backsofangels/fruscio/releases/latest";

    interface Progress {
        void at(String version, int percent);
    }

    private final Context context;
    final SharedPreferences prefs;

    Updater(Context context) {
        this.context = context;
        prefs = context.getSharedPreferences("update", Context.MODE_PRIVATE);
    }

    /** Version of the installed Fruscio, or null. */
    String installedVersion() {
        try {
            return context.getPackageManager().getPackageInfo(PACKAGE, 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return null;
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

    String readyTag() {
        return prefs.getString("readyTag", "");
    }

    /** Drops the remembered session and the APK it holds. */
    void forgetReady() {
        int id = prefs.getInt("readyId", -1);
        prefs.edit().remove("readyId").remove("readyTag").apply();
        if (id != -1) abandon(id);
    }

    /** Removes what an interrupted run left behind, keeping the ready download. */
    void abandonLeftovers() {
        int ready = prefs.getInt("readyId", -1);
        for (PackageInstaller.SessionInfo session : installer().getMySessions()) {
            // From 0.9 the user has accepted and Android is installing: leave it alone.
            if (session.getSessionId() != ready && session.getProgress() < 0.9f) {
                abandon(session.getSessionId());
            }
        }
    }

    private void abandon(int id) {
        try {
            installer().abandonSession(id);
        } catch (SecurityException ignored) {
            // Already finished.
        }
    }

    /** Downloads the latest release if it is wanted. Blocking: call it off the main thread. */
    void download(Progress progress) throws Exception {
        JSONObject release;
        try (InputStream in = open(LATEST)) {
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
        File apk = new File(context.getCacheDir(), "fruscio.apk");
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
            if (!matchesFruscio(apk)) {
                // Android would refuse it: remember, tell the user once, do not download it again.
                prefs.edit().putString("skipTag", tag).putBoolean("incompatible", true).apply();
                return;
            }
            commitToSession(tag, apk);
        } finally {
            apk.delete();
        }
    }

    /** Right package and, when Fruscio is installed, signed with the same key. */
    @SuppressWarnings("deprecation") // signingInfo needs API 28
    private boolean matchesFruscio(File apk) throws IOException {
        PackageManager manager = context.getPackageManager();
        PackageInfo downloaded =
                manager.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
        if (downloaded == null) throw new IOException("Unreadable APK");
        if (!PACKAGE.equals(downloaded.packageName)) return false;
        try {
            PackageInfo installed = manager.getPackageInfo(PACKAGE, PackageManager.GET_SIGNATURES);
            return new HashSet<>(Arrays.asList(installed.signatures))
                    .equals(new HashSet<>(Arrays.asList(downloaded.signatures)));
        } catch (PackageManager.NameNotFoundException e) {
            return true; // first install: nothing to match
        }
    }

    private void commitToSession(String tag, File apk) throws IOException {
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(PACKAGE);
        abandonLeftovers();
        int id = installer().createSession(params);
        try (PackageInstaller.Session session = installer().openSession(id)) {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("fruscio.apk", 0, apk.length())) {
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
