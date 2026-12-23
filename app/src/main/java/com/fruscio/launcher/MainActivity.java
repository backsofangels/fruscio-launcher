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
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * Home screen that starts Fruscio and keeps it up to date. With Fruscio installed it opens at once
 * and updates download behind it; the next HOME offers to install what is ready. The launcher
 * updates itself the same way.
 */
public class MainActivity extends Activity {
    private static final String TAG = "FruscioLauncher";
    private static final ComponentName FRUSCIO =
            new ComponentName(Updater.PACKAGE, Updater.PACKAGE + ".ui.MainActivity");
    private static final String ACTION_STATUS = "com.fruscio.launcher.INSTALL_STATUS";
    /** Sent by Fruscio's "launcher settings" row. */
    private static final String ACTION_SETTINGS = "com.fruscio.launcher.action.SETTINGS";
    private static final long CHECK_EVERY_MS = 6 * 60 * 60 * 1000L;
    private static final long RETRY_AFTER_MS = 15 * 60 * 1000L;
    private static final long SNOOZE_MS = 24 * 60 * 60 * 1000L;
    /** Waits between attempts: Wi-Fi is often not up yet when the home screen starts at boot. */
    private static final int[] BACKOFF_SECONDS = {10, 30, 60};

    /** Coming back this soon after starting Fruscio, this many times, means it keeps crashing. */
    private static final long QUICK_EXIT_MS = 15 * 1000L;
    private static final int MAX_QUICK_EXITS = 3;

    private Updater fruscio;
    private Updater self;
    /** What the session being installed updates. */
    private Updater target;
    /** When Fruscio was last started (elapsed time), or 0. */
    private long startedAt;
    private int quickExits;
    private boolean resumed;
    private boolean downloading;
    private long nextCheck;
    /** Showing the launcher's settings instead of going to Fruscio. */
    private boolean settings;
    /** A check asked for in the settings is running. */
    private boolean checking;
    /** Outcome of that check (a string id), or 0. */
    private int checkResult;

    /** Session being installed, or -1. */
    private int installing = -1;
    private boolean awaitingUser;
    /** Session progress when Android asked for confirmation: it only rises if the user accepts. */
    private float progressAtPrompt;
    private int waits;
    /** Why the last attempt failed (a string id), or 0. Cleared by the user's next action. */
    private int failure;

    private View content;
    private View settingsPage;
    private TextView status;
    private Button check;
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
                target.prefs.edit().putString("installedTag", target.readyTag())
                        .remove("readyId").remove("readyTag").remove("pendingTag").apply();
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
        fruscio = Updater.fruscio(this);
        self = Updater.self(this);
        fruscio.abandonLeftovers();
        settings = savedInstanceState == null && ACTION_SETTINGS.equals(getIntent().getAction());

        setContentView(R.layout.activity_main);
        content = findViewById(R.id.content);
        title = findViewById(R.id.title);
        detail = findViewById(R.id.detail);
        progress = findViewById(R.id.progress);
        primary = findViewById(R.id.primary);
        secondary = findViewById(R.id.secondary);
        settingsPage = findViewById(R.id.settings);
        status = findViewById(R.id.status);
        check = findViewById(R.id.check);
        check.setOnClickListener(v -> check());
        findViewById(R.id.back).setOnClickListener(v -> leaveSettings());
        // Fruscio's title face. Loaded from assets because font resources need Android 8.
        Typeface literata = Typeface.createFromAsset(getAssets(), "fonts/literata_regular.ttf");
        title.setTypeface(literata);
        ((TextView) findViewById(R.id.settings_title)).setTypeface(literata);
        for (int row : new int[] {R.id.row_fruscio, R.id.row_self, R.id.row_other}) {
            ((TextView) findViewById(row).findViewById(R.id.name)).setTypeface(literata);
        }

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
        if (settings) failure = 0; // it was shown there
        settings = ACTION_SETTINGS.equals(intent.getAction());
        checkResult = 0;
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
        // This is the home screen: only the settings have somewhere to go back to.
        if (settings && installing == -1) leaveSettings();
    }

    /** Decides what HOME shows. */
    private void route() {
        boolean installed = fruscio.installedVersion() != null;
        boolean ready = fruscio.readySession() != -1;
        if (startedAt != 0) {
            quickExits = SystemClock.elapsedRealtime() - startedAt < QUICK_EXIT_MS ? quickExits + 1 : 0;
            startedAt = 0;
        }
        if (settings && installed) {
            showSettings();
        // The launcher comes first: its update may be what fixes the rest.
        } else if (failure == 0 && self.readySession() != -1 && !snoozed(self)) {
            offerSelf();
        } else if (installed) {
            if (fruscio.prefs.getBoolean("incompatible", false)) {
                fruscio.prefs.edit().remove("incompatible").apply();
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
            } else if (ready && !snoozed(fruscio)) {
                offer(true);
            } else {
                openFruscio();
                if (SystemClock.elapsedRealtime() >= nextCheck) download();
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

    private void showSettings() {
        content.setVisibility(View.GONE);
        settingsPage.setVisibility(View.VISIBLE);
        row(R.id.row_fruscio, "Fruscio", fruscio);
        row(R.id.row_self, "Launcher", self);
        row(R.id.row_other, getString(R.string.other_app), null);
        status.setText(checking ? getString(R.string.checking)
                : failure != 0 ? getString(failure)
                : checkResult != 0 ? getString(checkResult) : "");
        check.setEnabled(!checking);
        check.setAlpha(checking ? 0.4f : 1f);
    }

    /** One app in the settings. A null updater is an app that does not exist yet. */
    private void row(int id, String name, Updater updater) {
        View row = findViewById(id);
        ImageView icon = row.findViewById(R.id.icon);
        TextView version = row.findViewById(R.id.version);
        Button action = row.findViewById(R.id.action);
        ((TextView) row.findViewById(R.id.name)).setText(name);
        if (!checking) row.findViewById(R.id.bar).setVisibility(View.INVISIBLE);
        if (updater == null) {
            icon.setImageResource(android.R.drawable.sym_def_app_icon);
            icon.setAlpha(0.3f);
            version.setText(R.string.coming_soon);
            return;
        }
        // Both apps carry the same icon: the launcher's own is the one that is surely there.
        icon.setImageResource(R.mipmap.ic_launcher);
        boolean ready = !checking && updater.readySession() != -1;
        version.setText(ready
                ? getString(R.string.row_ready, updater.readyTag().replaceFirst("^v", ""))
                : getString(R.string.row_version, updater.installedVersion()));
        action.setText(R.string.update);
        action.setVisibility(ready ? View.VISIBLE : View.GONE);
        action.setOnClickListener(v -> {
            failure = 0;
            install(updater);
        });
    }

    private void leaveSettings() {
        settings = false;
        failure = 0;
        openFruscio();
    }

    /** A check the user asked for: it also brings back what was put off or refused. */
    private void check() {
        checking = true;
        checkResult = 0;
        failure = 0; // an old error must not hide what this check finds
        for (Updater updater : new Updater[] {fruscio, self}) {
            updater.prefs.edit().remove("snoozeUntil").remove("skipTag").apply();
        }
        route();
        new Thread(() -> {
            boolean failed = false;
            // Each on its own: an error on one must not hide an update of the other.
            for (Updater updater : new Updater[] {fruscio, self}) {
                try {
                    ProgressBar bar = findViewById(updater == self ? R.id.row_self
                            : R.id.row_fruscio).findViewById(R.id.bar);
                    updater.download((version, percent) -> runOnUiThread(() -> {
                        bar.setProgress(percent);
                        bar.setVisibility(View.VISIBLE);
                    }));
                } catch (Exception e) {
                    Log.w(TAG, "Update check failed", e);
                    failed = true;
                }
            }
            boolean offline = failed;
            runOnUiThread(() -> {
                checking = false;
                boolean incompatible = false;
                for (Updater updater : new Updater[] {fruscio, self}) {
                    incompatible |= updater.prefs.getBoolean("incompatible", false);
                    updater.prefs.edit().remove("incompatible").apply();
                }
                // What is ready shows in its row.
                boolean found = fruscio.readySession() != -1 || self.readySession() != -1;
                checkResult = incompatible ? R.string.incompatible
                        : offline ? R.string.offline : found ? 0 : R.string.up_to_date;
                if (resumed && installing == -1) route();
            });
        }).start();
    }

    private void openFruscio() {
        settingsPage.setVisibility(View.GONE);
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
        boolean missing = fruscio.installedVersion() == null;
        new Thread(() -> {
            boolean ok = false;
            for (int attempt = 0; !ok; attempt++) {
                try {
                    fruscio.download((version, percent) -> runOnUiThread(() -> {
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
                nextCheck = SystemClock.elapsedRealtime() + (succeeded ? CHECK_EVERY_MS : RETRY_AFTER_MS);
                // With Fruscio installed the offer waits for the next HOME. Checked again: it may
                // have been uninstalled meanwhile.
                if (fruscio.installedVersion() != null) return;
                if (!succeeded) failure = R.string.offline;
                else if (fruscio.readySession() == -1) failure = R.string.failed;
                if (resumed) route();
            });
            // After Fruscio, and on its own: a problem here must not get in the way of reading.
            try {
                self.download((version, percent) -> { });
            } catch (Exception e) {
                Log.w(TAG, "Launcher update check failed", e);
            }
            runOnUiThread(() -> {
                downloading = false;
                // A retry tapped during that check found the download busy: start it now.
                if (resumed && installing == -1 && failure == 0 && fruscio.installedVersion() == null
                        && fruscio.readySession() == -1) {
                    route();
                }
            });
        }).start();
    }

    /** A verified download is waiting: ask before Android does. */
    private void offer(boolean update) {
        String version = fruscio.readyTag().replaceFirst("^v", "");
        show(update ? R.string.ready_update_title : R.string.ready_install_title,
                getString(R.string.ready, version));
        button(primary, update ? R.string.update : R.string.install, () -> install(fruscio));
        if (update) later(fruscio);
    }

    private void offerSelf() {
        String version = self.readyTag().replaceFirst("^v", "");
        show(R.string.ready_self_title, getString(R.string.ready, version));
        button(primary, R.string.update, () -> install(self));
        later(self);
    }

    private void later(Updater updater) {
        button(secondary, R.string.later, () -> {
            snooze(updater);
            route();
        });
    }

    private void install(Updater updater) {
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
        int heading = updater == self ? R.string.updating_self_title
                : updater.installedVersion() != null ? R.string.updating_title
                : R.string.installing_title;
        show(heading, getString(R.string.installing));
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        try (PackageInstaller.Session session =
                     getPackageManager().getPackageInstaller().openSession(id)) {
            installing = id;
            target = updater;
            updater.installStarting();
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
        String tag = target.readyTag();
        installing = -1;
        awaitingUser = false;
        target.forgetReady(); // a session cannot be committed twice
        target.prefs.edit().remove("pendingTag").apply();
        snooze(target);
        // Android will refuse this release every time: do not download it again.
        boolean refused = code == PackageInstaller.STATUS_FAILURE_CONFLICT
                || code == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE
                || code == PackageInstaller.STATUS_FAILURE_INVALID;
        if (refused) {
            target.prefs.edit().putString("skipTag", tag).apply();
        }
        boolean cancelled = code == PackageInstaller.STATUS_FAILURE_ABORTED;
        boolean installed = fruscio.installedVersion() != null;
        // Cancelling an update is a choice, not an error: go back to reading.
        // In the settings the row loses its button, so say why.
        failure = cancelled && installed && !settings ? 0 : cancelled ? R.string.cancelled
                : refused ? R.string.incompatible : R.string.failed;
        nextCheck = SystemClock.elapsedRealtime() + CHECK_EVERY_MS;
        if (resumed) route();
    }

    private boolean snoozed(Updater updater) {
        return System.currentTimeMillis() < updater.prefs.getLong("snoozeUntil", 0);
    }

    private void snooze(Updater updater) {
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
        boolean ready = fruscio.readySession() != -1;
        show(R.string.crashing_title, getString(R.string.crashing));
        button(primary, R.string.retry, () -> {
            quickExits = 0;
            route();
        });
        button(secondary, R.string.settings,
                () -> startActivity(new Intent(Settings.ACTION_SETTINGS)));
        // An update may be the fix: offer it instead of retrying the same version.
        if (ready) button(primary, R.string.update, () -> install(fruscio));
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
        settingsPage.setVisibility(View.GONE);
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
