package com.fruscio.launcher;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * Home screen that starts Fruscio and keeps it up to date. With Fruscio installed it opens at once
 * and updates download behind it; the next HOME offers to install what is ready.
 */
public class MainActivity extends Activity {
    private static final String TAG = "FruscioLauncher";
    private static final ComponentName FRUSCIO =
            new ComponentName(Updater.PACKAGE, Updater.PACKAGE + ".ui.MainActivity");
    private static final String ACTION_STATUS = "com.fruscio.launcher.INSTALL_STATUS";
    private static final long CHECK_EVERY_MS = 6 * 60 * 60 * 1000L;
    private static final long RETRY_AFTER_MS = 15 * 60 * 1000L;
    private static final long SNOOZE_MS = 24 * 60 * 60 * 1000L;
    /** Waits between attempts: Wi-Fi is often not up yet when the home screen starts at boot. */
    private static final int[] BACKOFF_SECONDS = {10, 30, 60};

    /** Coming back this soon after starting Fruscio, this many times, means it keeps crashing. */
    private static final long QUICK_EXIT_MS = 15 * 1000L;
    private static final int MAX_QUICK_EXITS = 3;

    private Updater updater;
    /** When Fruscio was last started (elapsed time), or 0. */
    private long startedAt;
    private int quickExits;
    private boolean resumed;
    private boolean downloading;
    private long nextCheck;

    /** Session being installed, or -1. */
    private int installing = -1;
    private boolean awaitingUser;
    /** Session progress when Android asked for confirmation: it only rises if the user accepts. */
    private float progressAtPrompt;
    private int waits;
    /** Why the last attempt failed (a string id), or 0. Cleared by the user's next action. */
    private int failure;

    private View content;
    private TextView title;
    private TextView detail;
    private ProgressBar progress;
    private Button primary;
    private Button secondary;

    private final Runnable giveUp = new Runnable() {
        @Override
        public void run() {
            PackageInstaller.SessionInfo info =
                    getPackageManager().getPackageInstaller().getSessionInfo(installing);
            boolean accepted = info == null || info.getProgress() > progressAtPrompt;
            // A slow tablet can take a while: wait up to 3 minutes for the result.
            if (accepted && ++waits < 60) {
                title.postDelayed(this, 3000);
                return;
            }
            // Dismissed with HOME: no result will ever come.
            installFailed(accepted ? PackageInstaller.STATUS_FAILURE
                    : PackageInstaller.STATUS_FAILURE_ABORTED);
        }
    };

    private final BroadcastReceiver installStatus = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            // Sessions we abandoned also report back: only the current one counts.
            if (installing == -1 || intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != installing) {
                return;
            }
            int code = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                    PackageInstaller.STATUS_FAILURE);
            if (code == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                awaitingUser = true;
                waits = 0;
                progressAtPrompt = getPackageManager().getPackageInstaller()
                        .getSessionInfo(installing).getProgress();
                startActivity((Intent) intent.getParcelableExtra(Intent.EXTRA_INTENT));
            } else if (code == PackageInstaller.STATUS_SUCCESS) {
                title.removeCallbacks(giveUp);
                installing = -1;
                awaitingUser = false;
                updater.prefs.edit().putString("installedTag", updater.readyTag())
                        .remove("readyId").remove("readyTag").apply();
                if (resumed) route();
            } else {
                Log.w(TAG, "Install failed: " + code + " "
                        + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
                installFailed(code);
            }
        }
    };

    // Below API 33 there is no export flag: the signature permission protects the receiver instead.
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        updater = new Updater(this);
        updater.abandonLeftovers();

        setContentView(R.layout.activity_main);
        content = findViewById(R.id.content);
        title = findViewById(R.id.title);
        detail = findViewById(R.id.detail);
        progress = findViewById(R.id.progress);
        primary = findViewById(R.id.primary);
        secondary = findViewById(R.id.secondary);
        // Fruscio's title face. Loaded from assets because font resources need Android 8.
        title.setTypeface(Typeface.createFromAsset(getAssets(), "fonts/literata_regular.ttf"));

        IntentFilter filter = new IntentFilter(ACTION_STATUS);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(installStatus, filter, ACTION_STATUS, null, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(installStatus, filter, ACTION_STATUS, null);
        }
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(installStatus);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (installing == -1) {
            route();
        } else if (awaitingUser) {
            // Back from the install dialog: the result may be on its way, or never come.
            title.postDelayed(giveUp, 3000);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // HOME was pressed: the user left Fruscio on purpose. A crash brings no new intent.
        startedAt = 0;
        quickExits = 0;
    }

    @Override
    protected void onPause() {
        resumed = false;
        title.removeCallbacks(giveUp);
        super.onPause();
    }

    @SuppressLint({"MissingSuperCall", "GestureBackNavigation"}) // no back to handle on a home screen
    @Override
    public void onBackPressed() {
        // This is the home screen: there is nothing to go back to.
    }

    /** Decides what HOME shows. */
    private void route() {
        boolean installed = updater.installedVersion() != null;
        boolean ready = updater.readySession() != -1;
        if (startedAt != 0) {
            quickExits = SystemClock.elapsedRealtime() - startedAt < QUICK_EXIT_MS ? quickExits + 1 : 0;
            startedAt = 0;
        }
        if (installed) {
            if (updater.prefs.getBoolean("incompatible", false)) {
                updater.prefs.edit().remove("incompatible").apply();
                failure = R.string.incompatible;
            }
            if (quickExits >= MAX_QUICK_EXITS) {
                showCrashing();
            } else if (failure != 0) {
                show(R.string.failed_title, getString(failure));
                button(primary, R.string.open, () -> {
                    failure = 0;
                    route();
                });
            } else if (ready && System.currentTimeMillis() >= updater.prefs.getLong("snoozeUntil", 0)) {
                offer(true);
            } else {
                openFruscio();
                if (!ready && SystemClock.elapsedRealtime() >= nextCheck) download();
            }
        } else if (failure != 0) {
            showMissing(failure);
        } else if (ready) {
            offer(false);
        } else {
            show(R.string.installing_title, getString(R.string.checking));
            download();
        }
    }

    private void openFruscio() {
        content.setVisibility(View.INVISIBLE); // plain paper: nothing flashes on the way in
        startedAt = SystemClock.elapsedRealtime();
        try {
            startActivity(new Intent(Intent.ACTION_MAIN).setComponent(FRUSCIO)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot start Fruscio", e);
            startedAt = 0;
            showCrashing();
        }
    }

    /** Downloads in a thread. Its progress is on screen only when there is no Fruscio to open. */
    private void download() {
        if (downloading) return;
        downloading = true;
        boolean missing = updater.installedVersion() == null;
        new Thread(() -> {
            boolean ok = false;
            for (int attempt = 0; !ok; attempt++) {
                try {
                    updater.download((version, percent) -> runOnUiThread(() -> {
                        if (missing) showProgress(version, percent);
                    }));
                    ok = true;
                } catch (Exception e) {
                    Log.w(TAG, "Download failed", e);
                    // With nothing to read, say so at once: the user has a retry button.
                    if (missing || attempt == BACKOFF_SECONDS.length) break;
                    SystemClock.sleep(BACKOFF_SECONDS[attempt] * 1000L);
                }
            }
            boolean succeeded = ok;
            runOnUiThread(() -> {
                downloading = false;
                nextCheck = SystemClock.elapsedRealtime() + (succeeded ? CHECK_EVERY_MS : RETRY_AFTER_MS);
                // With Fruscio installed the offer waits for the next HOME. Checked again: it may
                // have been uninstalled meanwhile.
                if (updater.installedVersion() != null) return;
                if (!succeeded) failure = R.string.offline;
                else if (updater.readySession() == -1) failure = R.string.failed;
                if (resumed) route();
            });
        }).start();
    }

    /** A verified download is waiting: ask before Android does. */
    private void offer(boolean update) {
        String version = updater.readyTag().replaceFirst("^v", "");
        show(update ? R.string.ready_update_title : R.string.ready_install_title,
                getString(R.string.ready, version));
        button(primary, update ? R.string.update : R.string.install, this::install);
        if (update) {
            button(secondary, R.string.later, () -> {
                snooze();
                route();
            });
        }
    }

    private void install() {
        if (!installsAllowed()) {
            show(R.string.blocked_title, getString(R.string.blocked));
            button(primary, R.string.open_settings, this::openInstallSettings);
            button(secondary, R.string.back, this::route);
            return;
        }
        int id = updater.readySession();
        if (id == -1) {
            route();
            return;
        }
        boolean update = updater.installedVersion() != null;
        show(update ? R.string.updating_title : R.string.installing_title,
                getString(R.string.installing));
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        try (PackageInstaller.Session session =
                     getPackageManager().getPackageInstaller().openSession(id)) {
            installing = id;
            session.commit(PendingIntent.getBroadcast(this, id,
                    new Intent(ACTION_STATUS).setPackage(getPackageName()), flags).getIntentSender());
        } catch (Exception e) {
            Log.w(TAG, "Cannot install the download", e);
            installing = -1;
            updater.forgetReady();
            route(); // downloads it again
        }
    }

    private void installFailed(int code) {
        title.removeCallbacks(giveUp);
        String tag = updater.readyTag();
        installing = -1;
        awaitingUser = false;
        updater.forgetReady(); // a session cannot be committed twice
        snooze();
        // Android will refuse this release every time: do not download it again.
        boolean refused = code == PackageInstaller.STATUS_FAILURE_CONFLICT
                || code == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE
                || code == PackageInstaller.STATUS_FAILURE_INVALID;
        if (refused) {
            updater.prefs.edit().putString("skipTag", tag).apply();
        }
        boolean cancelled = code == PackageInstaller.STATUS_FAILURE_ABORTED;
        boolean installed = updater.installedVersion() != null;
        // Cancelling an update is a choice, not an error: go back to reading.
        failure = cancelled && installed ? 0 : cancelled ? R.string.cancelled
                : refused ? R.string.incompatible : R.string.failed;
        nextCheck = SystemClock.elapsedRealtime() + CHECK_EVERY_MS;
        if (resumed) route();
    }

    private void snooze() {
        updater.prefs.edit().putLong("snoozeUntil", System.currentTimeMillis() + SNOOZE_MS).apply();
    }

    private boolean installsAllowed() {
        if (Build.VERSION.SDK_INT >= 26) return getPackageManager().canRequestPackageInstalls();
        return Settings.Secure.getInt(getContentResolver(),
                Settings.Secure.INSTALL_NON_MARKET_APPS, 0) == 1;
    }

    private void openInstallSettings() {
        startActivity(Build.VERSION.SDK_INT >= 26
                ? new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()))
                : new Intent(Settings.ACTION_SECURITY_SETTINGS));
    }

    private void showCrashing() {
        boolean ready = updater.readySession() != -1;
        show(R.string.crashing_title, getString(R.string.crashing));
        button(primary, R.string.retry, () -> {
            quickExits = 0;
            route();
        });
        button(secondary, R.string.settings,
                () -> startActivity(new Intent(Settings.ACTION_SETTINGS)));
        // An update may be the fix: offer it instead of retrying the same version.
        if (ready) button(primary, R.string.update, this::install);
        else if (SystemClock.elapsedRealtime() >= nextCheck) download();
    }

    private void showMissing(int reason) {
        show(R.string.missing_title, getString(reason));
        button(primary, R.string.retry, () -> {
            failure = 0;
            route();
        });
        button(secondary, R.string.settings,
                () -> startActivity(new Intent(Settings.ACTION_SETTINGS)));
    }

    private void showProgress(String version, int percent) {
        show(R.string.installing_title, getString(R.string.downloading, version, percent));
        progress.setProgress(percent);
        progress.setVisibility(View.VISIBLE);
    }

    /** Title and text, with no bar and no buttons. Hidden parts keep their space so nothing jumps. */
    private void show(int titleText, CharSequence detailText) {
        content.setVisibility(View.VISIBLE);
        title.setText(titleText);
        detail.setText(detailText);
        progress.setVisibility(View.INVISIBLE);
        primary.setVisibility(View.INVISIBLE);
        secondary.setVisibility(View.INVISIBLE);
    }

    private void button(Button button, int label, Runnable action) {
        button.setText(label);
        button.setOnClickListener(v -> action.run());
        button.setVisibility(View.VISIBLE);
    }
}
