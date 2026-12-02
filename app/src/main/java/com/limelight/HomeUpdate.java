package com.limelight;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.HttpsURLConnection;

/** Home-screen update flow. DownloadManager owns the transfer across activity/process restarts. */
final class HomeUpdate {
    private static final String APK_TYPE = "application/vnd.android.package-archive";
    private final Activity home;
    private final Button button;
    private final DownloadManager downloads;
    private final SharedPreferences state;
    private final Handler main = new Handler(android.os.Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable poll = this::pollDownload;
    private String tag;
    private long id;
    private boolean active, closed, checking, verifying, verified, offerInstall;
    private long lastCheck;

    HomeUpdate(Activity home, Button button) {
        this.home = home;
        this.button = button;
        downloads = (DownloadManager) home.getSystemService(Context.DOWNLOAD_SERVICE);
        state = home.getSharedPreferences("release_update", Context.MODE_PRIVATE);
        tag = state.getString("tag", null);
        id = state.getLong("download", -1);
        if (id >= 0 && !ReleaseVersion.newer(tag, BuildConfig.VERSION_NAME)) {
            clearDownload();
            tag = null;
        }
        offerInstall = state.getBoolean("offer_install", false);
    }

    void resume() {
        active = true;
        if (state.getBoolean("awaiting_permission", false)) {
            state.edit().remove("awaiting_permission").apply();
            offerInstall = Build.VERSION.SDK_INT >= 26 && home.getPackageManager().canRequestPackageInstalls();
        }
        if (id >= 0) pollDownload();
        else if (lastCheck == 0 || android.os.SystemClock.elapsedRealtime() - lastCheck > 3600000) check();
        else if (tag != null) showRelease();
    }

    void pause() {
        active = false;
        main.removeCallbacks(poll);
    }

    void close() {
        closed = true;
        worker.shutdownNow();
    }

    private void show(int label, Runnable action) {
        button.setText(home.getString(label, tag));
        button.setVisibility(View.VISIBLE);
        button.setEnabled(action != null);
        button.setOnClickListener(action == null ? null : v -> action.run());
    }

    private void check() {
        if (checking) return;
        checking = true;
        button.setVisibility(View.GONE);
        worker.execute(() -> {
            try {
                String prefix = ReleaseVersion.RELEASES + "/tag/";
                HttpsURLConnection c = connect(ReleaseVersion.RELEASES + "/latest");
                String location;
                try {
                    c.setRequestMethod("HEAD");
                    c.setInstanceFollowRedirects(false);
                    int code = c.getResponseCode();
                    location = c.getHeaderField("Location");
                    if (code / 100 != 3 || location == null || !location.startsWith(prefix))
                        throw new IOException("Missing release redirect");
                } finally {
                    c.disconnect();
                }
                String latest = location.substring(prefix.length());
                main.post(() -> {
                    if (closed) return;
                    checking = false;
                    lastCheck = android.os.SystemClock.elapsedRealtime();
                    tag = ReleaseVersion.newer(latest, BuildConfig.VERSION_NAME) ? latest : null;
                    if (tag != null) showRelease();
                });
            } catch (IOException e) {
                main.post(() -> {
                    if (closed) return;
                    checking = false;
                    show(R.string.update_retry, this::check);
                });
            }
        });
    }

    private static HttpsURLConnection connect(String url) throws IOException {
        HttpsURLConnection c = (HttpsURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", "XR-3D-Viewer/" + BuildConfig.VERSION_NAME);
        return c;
    }

    private void showRelease() {
        if (!home.getString(R.string.update_package).equals(home.getPackageName())) {
            show(R.string.update_release, () -> launch(new Intent(Intent.ACTION_VIEW,
                    Uri.parse(ReleaseVersion.RELEASES + "/tag/" + tag))));
            return;
        }
        boolean automatic = android.preference.PreferenceManager.getDefaultSharedPreferences(home)
                .getBoolean("download_release_updates", true);
        if (active && automatic && !tag.equals(state.getString("attempted_release", null))) {
            download();
        } else {
            show(R.string.update_available, this::download);
        }
    }

    private void download() {
        state.edit().putString("attempted_release", tag).apply();
        try {
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(ReleaseVersion.downloadUrl(tag)));
            request.setTitle(ReleaseVersion.asset(tag));
            request.setMimeType(APK_TYPE);
            request.setDestinationInExternalFilesDir(home, null, ReleaseVersion.asset(tag));
            id = downloads.enqueue(request);
            verified = false;
            offerInstall = true;
            state.edit().putString("tag", tag).putLong("download", id).putBoolean("offer_install", true).apply();
            pollDownload();
        } catch (RuntimeException e) {
            downloadFailed();
        }
    }

    private void pollDownload() {
        main.removeCallbacks(poll);
        if (!active || verifying) return;
        try (Cursor cursor = downloads.query(new DownloadManager.Query().setFilterById(id))) {
            if (cursor == null || !cursor.moveToFirst()) {
                downloadFailed();
                return;
            }
            int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
            if (status == DownloadManager.STATUS_SUCCESSFUL) {
                if (verified) ready();
                else verify();
            } else if (status == DownloadManager.STATUS_FAILED) {
                downloadFailed();
            } else {
                show(R.string.update_downloading, null);
                main.postDelayed(poll, 1500);
            }
        } catch (RuntimeException e) {
            downloadFailed();
        }
    }

    private static String readChecksum(String version) throws IOException {
        HttpsURLConnection c = connect(ReleaseVersion.downloadUrl(version) + ".sha256");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
            String line = reader.readLine();
            if (line == null) throw new IOException("Missing checksum");
            String[] fields = line.trim().split("\\s+");
            if (fields.length != 2 || !fields[0].matches("[a-fA-F0-9]{64}")
                    || !fields[1].equals(ReleaseVersion.asset(version))) throw new IOException("Invalid checksum");
            return fields[0];
        } finally {
            c.disconnect();
        }
    }

    private void verify() {
        verifying = true;
        show(R.string.update_verifying, null);
        final long downloadId = id;
        final String version = tag;
        worker.execute(() -> {
            try {
                String expected;
                try {
                    expected = readChecksum(version);
                } catch (IOException e) {
                    // Keep the completed APK if GitHub is temporarily unreachable.
                    main.post(() -> {
                        if (closed) return;
                        verifying = false;
                        show(R.string.update_retry, this::verify);
                    });
                    return;
                }
                Uri uri = downloads.getUriForDownloadedFile(downloadId);
                if (uri == null) throw new IOException("Missing APK");
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (InputStream input = home.getContentResolver().openInputStream(uri)) {
                    if (input == null) throw new IOException("Missing APK");
                    byte[] buf = new byte[131072];
                    int size;
                    while ((size = input.read(buf)) != -1) {
                        if (Thread.currentThread().isInterrupted()) return;
                        digest.update(buf, 0, size);
                    }
                }
                StringBuilder hex = new StringBuilder(64);
                for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
                File apk = new File(home.getExternalFilesDir(null), ReleaseVersion.asset(version));
                PackageInfo info = home.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
                if (!expected.equalsIgnoreCase(hex.toString()) || info == null
                        || !home.getPackageName().equals(info.packageName)
                        || info.versionCode <= BuildConfig.VERSION_CODE) throw new IOException("Invalid update APK");
                main.post(() -> {
                    if (closed) return;
                    verified = true;
                    verifying = false;
                    if (active) ready();
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (closed) return;
                    verifying = false;
                    downloadFailed();
                });
            }
        });
    }

    private void ready() {
        show(R.string.update_install, this::install);
        if (offerInstall) install();
    }

    private void install() {
        offerInstall = false;
        state.edit().putBoolean("offer_install", false).apply();
        if (Build.VERSION.SDK_INT >= 26 && !home.getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(home, R.string.update_permission, Toast.LENGTH_LONG).show();
            state.edit().putBoolean("awaiting_permission", true).apply();
            launch(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + home.getPackageName())));
            return;
        }
        Uri uri = downloads.getUriForDownloadedFile(id);
        if (uri == null) {
            downloadFailed();
            return;
        }
        launch(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_TYPE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    private void launch(Intent intent) {
        try {
            home.startActivity(intent);
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            Toast.makeText(home, R.string.update_installer_error, Toast.LENGTH_LONG).show();
        }
    }

    private void clearDownload() {
        if (id >= 0) downloads.remove(id);
        id = -1;
        verified = false;
        state.edit().remove("tag").remove("download").remove("offer_install")
                .remove("awaiting_permission").apply();
    }

    private void downloadFailed() {
        clearDownload();
        show(R.string.update_retry, this::download);
    }
}
