package com.termux.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import android.app.AlertDialog;
import androidx.core.content.FileProvider;

import com.termux.BuildConfig;
import com.termux.R;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sistem update NEXORA lewat GitHub Releases.
 *
 * Alur: cek rilis di repo (BuildConfig.NEXORA_REPO) -> bandingkan nomor build di tag
 * (mis. "nexora-build-12") dengan build yang terpasang -> tampilkan dialog -> unduh .apk
 * -> buka installer sistem. Rilis harus publik dan memiliki aset berekstensi .apk.
 */
public final class NexoraUpdater {

    private static final String PREFS = "nexora_update";
    private static final String KEY_LAST_CHECK = "last_check";
    private static final long AUTO_INTERVAL_MS = 60L * 60L * 1000L; // cek otomatis maks. 1x per jam
    private static final Pattern BUILD_PATTERN = Pattern.compile("(\\d+)\\s*$");
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile boolean sChecking = false;
    private static volatile boolean sDownloading = false;
    private static volatile boolean sDialogShowing = false;

    private NexoraUpdater() { }

    private static final class Release {
        int build;
        String name;
        String apkUrl;
        long size;
    }

    private static final class CheckResult {
        Release release;
        String error;
    }

    // ------------------------------------------------------------------ public API

    /** Dipanggil otomatis saat aplikasi dibuka; dibatasi 1x per jam dan diam kalau tidak ada update. */
    public static void autoCheck(Activity a) {
        try {
            if (a == null || BuildConfig.NEXORA_REPO.isEmpty()) return;
            SharedPreferences sp = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long last = sp.getLong(KEY_LAST_CHECK, 0L);
            if (System.currentTimeMillis() - last < AUTO_INTERVAL_MS) return;
            check(a, false);
        } catch (Throwable t) {
            // Cek otomatis tidak boleh menjatuhkan aplikasi.
        }
    }

    /** @param manual true = beri tahu pengguna hasilnya walau tidak ada update / gagal. */
    public static void check(final Activity a, final boolean manual) {
        try {
            checkInternal(a, manual);
        } catch (Throwable t) {
            sChecking = false;
            if (manual && a != null) toast(a, "Cek update gagal: " + t);
        }
    }

    private static void checkInternal(final Activity a, final boolean manual) {
        if (a == null) return;
        if (sChecking || sDownloading) {
            if (manual) toast(a, "Update sedang diproses…");
            return;
        }
        if (BuildConfig.NEXORA_REPO.isEmpty()) {
            if (manual) toast(a, "Repo GitHub belum diatur. Isi nexoraRepo di gradle.properties (owner/repo) lalu build ulang.");
            return;
        }
        sChecking = true;
        if (manual) toast(a, "Memeriksa update…");

        new Thread(() -> {
            final CheckResult res = new CheckResult();
            try {
                res.release = fetchLatest();
            } catch (Throwable e) {
                res.error = (e instanceof IOException)
                    ? "Gagal terhubung ke GitHub. Cek koneksi internet."
                    : "Cek update gagal: " + e;
            }
            MAIN.post(() -> {
                sChecking = false;
                if (a.isFinishing() || a.isDestroyed()) return;
                try {
                if (res.error != null) {
                    if (manual) toast(a, res.error);
                    return;
                }
                a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();
                if (res.release == null || res.release.build <= BuildConfig.NEXORA_BUILD) {
                    if (manual) {
                        toast(a, "NEXORA sudah versi terbaru"
                            + (BuildConfig.NEXORA_BUILD > 0 ? " (build " + BuildConfig.NEXORA_BUILD + ")" : ""));
                    }
                    return;
                }
                showUpdateDialog(a, res.release);
                } catch (Throwable t) {
                    if (manual) toast(a, "Update gagal ditampilkan: " + t);
                }
            });
        }, "nexora-update-check").start();
    }

    // ------------------------------------------------------------------ GitHub

    private static Release fetchLatest() throws Exception {
        URL url = new URL("https://api.github.com/repos/" + BuildConfig.NEXORA_REPO + "/releases?per_page=20");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "NEXORA-Updater");
        try {
            int code = c.getResponseCode();
            if (code == 404) throw new Exception("Repo/rilis tidak ditemukan. Pastikan repo GitHub publik.");
            if (code == 403 || code == 429) throw new Exception("Batas akses GitHub tercapai, coba lagi nanti.");
            if (code != 200) throw new Exception("GitHub membalas HTTP " + code);

            JSONArray arr = new JSONArray(readAll(c.getInputStream()));
            Release best = null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (o.optBoolean("draft")) continue;

                Matcher m = BUILD_PATTERN.matcher(o.optString("tag_name"));
                if (!m.find()) continue;
                int build;
                try {
                    build = Integer.parseInt(m.group(1));
                } catch (NumberFormatException e) {
                    continue;
                }

                JSONArray assets = o.optJSONArray("assets");
                if (assets == null) continue;
                String apkUrl = null;
                long size = 0;
                for (int j = 0; j < assets.length(); j++) {
                    JSONObject as = assets.getJSONObject(j);
                    if (as.optString("name").toLowerCase(Locale.ROOT).endsWith(".apk")) {
                        apkUrl = as.optString("browser_download_url");
                        size = as.optLong("size", 0);
                        break;
                    }
                }
                if (apkUrl == null || apkUrl.isEmpty()) continue;

                if (best == null || build > best.build) {
                    best = new Release();
                    best.build = build;
                    String name = o.optString("name");
                    best.name = name.isEmpty() ? o.optString("tag_name") : name;
                    best.apkUrl = apkUrl;
                    best.size = size;
                }
            }
            return best;
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream is = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        }
    }

    // ------------------------------------------------------------------ UI

    private static void showUpdateDialog(final Activity a, final Release r) {
        if (sDialogShowing) return;
        sDialogShowing = true;
        String msg = "Versi baru: " + r.name
            + "\nBuild " + r.build + " (terpasang: "
            + (BuildConfig.NEXORA_BUILD > 0 ? "build " + BuildConfig.NEXORA_BUILD : "build lokal") + ")"
            + (r.size > 0 ? "\nUkuran: " + fmtSize(r.size) : "");
        new AlertDialog.Builder(a, R.style.TermuxAlertDialogStyle)
            .setTitle("[!] UPDATE NEXORA TERSEDIA")
            .setMessage(msg)
            .setPositiveButton("Update sekarang", (d, w) -> startDownload(a, r))
            .setNegativeButton("Nanti", null)
            .setOnDismissListener(d -> sDialogShowing = false)
            .show();
    }

    private static void startDownload(final Activity a, final Release r) {
        try {
            startDownloadInternal(a, r);
        } catch (Throwable t) {
            sDownloading = false;
            toast(a, "Gagal memulai unduhan: " + t);
        }
    }

    private static void startDownloadInternal(final Activity a, final Release r) {
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
            // Setelah izin diberikan & kembali ke app, cek otomatis berikutnya langsung menawarkan update lagi.
            a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_LAST_CHECK, 0L).apply();
            new AlertDialog.Builder(a, R.style.TermuxAlertDialogStyle)
                .setTitle("[!] IZIN PEMASANGAN")
                .setMessage("Izinkan NEXORA memasang aplikasi dari sumber ini, lalu kembali ke NEXORA untuk melanjutkan update.")
                .setPositiveButton("Buka pengaturan", (d, w) -> {
                    try {
                        a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + a.getPackageName())));
                    } catch (Exception e) {
                        toast(a, "Buka Pengaturan > Aplikasi > NEXORA > Pasang aplikasi tidak dikenal");
                    }
                })
                .setNegativeButton("Batal", null)
                .show();
            return;
        }

        final boolean[] cancelled = {false};
        final float d = a.getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * d);
        box.setPadding(pad, pad, pad, Math.round(8 * d));
        final TextView label = new TextView(a);
        label.setTextColor(0xFF00FF9C);
        label.setTypeface(android.graphics.Typeface.MONOSPACE);
        label.setText("Mengunduh… 0%");
        final ProgressBar bar = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        box.addView(label);
        box.addView(bar, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        final AlertDialog dlg = new AlertDialog.Builder(a, R.style.TermuxAlertDialogStyle)
            .setTitle("DOWNLOAD PAYLOAD :: build " + r.build)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Batal", (dd, w) -> cancelled[0] = true)
            .create();
        dlg.show();
        sDownloading = true;

        new Thread(() -> {
            File out = null;
            String error = null;
            try {
                File dir = new File(a.getCacheDir(), "updates");
                dir.mkdirs();
                File[] old = dir.listFiles();
                if (old != null) {
                    for (File f : old) f.delete();
                }
                out = new File(dir, "NEXORA-build-" + r.build + ".apk");

                HttpURLConnection c = (HttpURLConnection) new URL(r.apkUrl).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(20000);
                c.setRequestProperty("User-Agent", "NEXORA-Updater");
                try {
                    int code = c.getResponseCode();
                    if (code != 200) throw new Exception("Unduhan gagal (HTTP " + code + ")");
                    long total = c.getContentLengthLong();
                    if (total <= 0) total = r.size;

                    long done = 0;
                    int lastPct = -1;
                    try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(out)) {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (cancelled[0]) break;
                            os.write(buf, 0, n);
                            done += n;
                            if (total > 0) {
                                final int pct = (int) (done * 100 / total);
                                if (pct != lastPct) {
                                    lastPct = pct;
                                    MAIN.post(() -> {
                                        bar.setProgress(pct);
                                        label.setText("Mengunduh… " + pct + "%");
                                    });
                                }
                            }
                        }
                    }
                    if (!cancelled[0] && total > 0 && done != total) {
                        throw new Exception("Unduhan tidak lengkap, coba lagi.");
                    }
                } finally {
                    c.disconnect();
                }
            } catch (Throwable e) {
                error = (e instanceof IOException)
                    ? "Unduhan terputus. Cek koneksi internet lalu coba lagi."
                    : "Unduhan gagal: " + e;
            }

            final File apk = out;
            final String err = error;
            MAIN.post(() -> {
                sDownloading = false;
                try { dlg.dismiss(); } catch (Exception ignored) { }
                if (cancelled[0] || err != null) {
                    if (apk != null) apk.delete();
                    if (err != null && !a.isFinishing()) toast(a, err);
                    return;
                }
                if (a.isFinishing() || a.isDestroyed()) return;
                install(a, apk);
            });
        }, "nexora-update-download").start();
    }

    private static void install(Activity a, File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(a, a.getPackageName() + ".updates", apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(i);
        } catch (Throwable e) {
            toast(a, "Gagal membuka installer: " + e);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static String fmtSize(long bytes) {
        return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    private static void toast(Activity a, String msg) {
        Toast.makeText(a, msg, Toast.LENGTH_LONG).show();
    }
}
