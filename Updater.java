package com.booyaharena;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.core.content.pm.PackageInfoCompat;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

public final class Updater {
    // Change USER/REPO. The repository holding the releases must be public.
    private static final String VERSION_URL =
            "https://github.com/USER/REPO/releases/latest/download/version.json";

    private static File pendingApk;
    private static boolean busy;

    private Updater() {}

    public static void check(Activity activity) {
        if (busy) return;
        new Thread(() -> {
            try {
                JSONObject info = new JSONObject(readText(VERSION_URL));
                long latest = info.getLong("versionCode");
                if (latest <= installedVersion(activity)) return;
                String url = info.getString("apkUrl");
                String sha256 = info.getString("sha256");
                String notes = info.optString("notes", "");
                if (!url.startsWith("https://")) return;
                ui(activity, () -> new AlertDialog.Builder(activity)
                        .setTitle("New update available")
                        .setMessage(notes)
                        .setCancelable(false)
                        .setPositiveButton("Download", (d, w) -> download(activity, url, sha256))
                        .setNegativeButton("Later", null)
                        .show());
            } catch (Exception e) {
                android.util.Log.w("Updater", "check failed", e);
            }
        }).start();
    }

    /** Continues the install after the user returns from the permission screen. */
    public static void onResume(Activity activity) {
        if (pendingApk == null || !canInstall(activity)) return;
        File apk = pendingApk;
        pendingApk = null;
        install(activity, apk);
    }

    private static void download(Activity activity, String url, String sha256) {
        busy = true;
        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setPadding(48, 32, 48, 32);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("Downloading...")
                .setView(bar)
                .setCancelable(false)
                .show();

        new Thread(() -> {
            File apk = new File(activity.getCacheDir(), "update.apk");
            try {
                HttpURLConnection c = open(url);
                long total = c.getContentLength();
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (InputStream in = c.getInputStream();
                     OutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[64 * 1024];
                    long done = 0;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        digest.update(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int percent = (int) (done * 100 / total);
                            ui(activity, () -> bar.setProgress(percent));
                        }
                    }
                } finally {
                    c.disconnect();
                }
                StringBuilder hex = new StringBuilder();
                for (byte b : digest.digest()) hex.append(String.format("%02x", b & 0xff));
                if (!hex.toString().equalsIgnoreCase(sha256)) throw new IOException("SHA-256 mismatch");

                PackageInfo p = activity.getPackageManager()
                        .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
                if (p == null || !p.packageName.equals(activity.getPackageName()))
                    throw new IOException("wrong package");

                ui(activity, () -> {
                    dialog.dismiss();
                    install(activity, apk);
                });
            } catch (Exception e) {
                android.util.Log.e("Updater", "download failed", e);
                apk.delete();
                ui(activity, () -> {
                    dialog.dismiss();
                    Toast.makeText(activity, "Update failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            } finally {
                busy = false;
            }
        }).start();
    }

    private static boolean canInstall(Activity activity) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || activity.getPackageManager().canRequestPackageInstalls();
    }

    private static void install(Activity activity, File apk) {
        try {
            if (!canInstall(activity)) {
                pendingApk = apk;
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())));
                return;
            }
            // Android 6 installers cannot read content:// URIs.
            Uri uri;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                uri = FileProvider.getUriForFile(activity,
                        activity.getPackageName() + ".updates", apk);
            } else {
                apk.setReadable(true, false);
                uri = Uri.fromFile(apk);
            }
            activity.startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (Exception e) {
            Toast.makeText(activity, "Install failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static long installedVersion(Activity activity) throws Exception {
        return PackageInfoCompat.getLongVersionCode(activity.getPackageManager()
                .getPackageInfo(activity.getPackageName(), 0));
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setUseCaches(false);
        if (c.getResponseCode() != 200) {
            int code = c.getResponseCode();
            c.disconnect();
            throw new IOException("HTTP " + code);
        }
        return c;
    }

    private static String readText(String url) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > 65536) throw new IOException("version.json too large");
            }
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static void ui(Activity activity, Runnable r) {
        activity.runOnUiThread(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed()) r.run();
        });
    }
}
