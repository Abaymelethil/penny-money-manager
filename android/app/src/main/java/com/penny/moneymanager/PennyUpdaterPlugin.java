package com.penny.moneymanager;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.plugin.WebView;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@CapacitorPlugin(name = "PennyUpdater")
public class PennyUpdaterPlugin extends Plugin {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @PluginMethod
    public void saveFile(PluginCall call) {
        String rawName = call.getString("fileName", "penny-backup.json");
        String b64 = call.getString("base64", "");
        String mime = call.getString("mime", "application/json");
        String safeName = new File(rawName).getName().replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safeName.isEmpty()) safeName = "penny-backup.json";
        if (b64 == null || b64.isEmpty()) {
            call.reject("Missing file contents");
            return;
        }
        final String fileName = safeName;
        final String mimeType = mime != null && !mime.isEmpty() ? mime : "application/octet-stream";

        executor.execute(() -> {
            try {
                byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                Context ctx = getContext();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentResolver cr = ctx.getContentResolver();
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                    cv.put(MediaStore.Downloads.MIME_TYPE, mimeType);
                    cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Penny");
                    Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) throw new IOException("Could not create file in Downloads");
                    try (OutputStream os = cr.openOutputStream(uri)) {
                        if (os == null) throw new IOException("Unable to open Downloads output stream");
                        os.write(bytes);
                    }
                    JSObject ret = new JSObject();
                    ret.put("path", "Downloads/Penny/" + fileName);
                    call.resolve(ret);
                } else {
                    File dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) dir = ctx.getFilesDir();
                    if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                        dir.mkdirs();
                    File out = new File(dir, fileName);
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        fos.write(bytes);
                    }
                    JSObject ret = new JSObject();
                    ret.put("path", out.getAbsolutePath());
                    call.resolve(ret);
                }
            } catch (Exception e) {
                call.reject(e.getMessage() != null ? e.getMessage() : "Could not save file", e);
            }
        });
    }

    @PluginMethod
    public void getAppInfo(PluginCall call) {
        try {
            Context ctx = getContext();
            PackageManager pm = ctx.getPackageManager();
            PackageInfo info = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? pm.getPackageInfo(ctx.getPackageName(), PackageManager.PackageInfoFlags.of(0))
                : pm.getPackageInfo(ctx.getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ? info.getLongVersionCode()
                : info.versionCode;
            JSObject ret = new JSObject();
            ret.put("versionName", info.versionName != null ? info.versionName : "1.0.0");
            ret.put("versionCode", code);
            ret.put("serverPath", bridge.getServerBasePath());
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("Could not read app info", e);
        }
    }

    @PluginMethod
    public void installWebBundle(PluginCall call) {
        String rawUrl = call.getString("url");
        String rawVer = call.getString("version", "ota");
        if (rawUrl == null || rawUrl.isEmpty()) {
            call.reject("Missing update URL");
            return;
        }
        String ver = rawVer.replaceAll("[^a-zA-Z0-9._-]", "");
        if (ver.isEmpty()) ver = "ota";
        final String safeVer = ver;

        executor.execute(() -> {
            File zipFile = new File(getContext().getCacheDir(), "penny-web-" + safeVer + ".zip");
            try {
                downloadUrl(rawUrl, zipFile, false);
                File otaRoot = new File(getContext().getFilesDir(), "penny_ota");
                File targetDir = new File(otaRoot, safeVer);
                deleteRecursive(targetDir);
                if (!targetDir.mkdirs() && !targetDir.isDirectory()) {
                    throw new IOException("Unable to create OTA directory");
                }
                copyAssetDir(getContext().getAssets(), "public", targetDir);
                unzipSafe(zipFile, targetDir);

                File indexHtml = new File(targetDir, "index.html");
                if (!indexHtml.isFile() || indexHtml.length() == 0) {
                    throw new IOException("Update bundle missing index.html");
                }

                File[] children = otaRoot.listFiles();
                if (children != null) {
                    for (File child : children) {
                        if (!child.getName().equals(safeVer)) {
                            deleteRecursive(child);
                        }
                    }
                }
                //noinspection ResultOfMethodCallIgnored
                zipFile.delete();

                String basePath = targetDir.getAbsolutePath();
                Activity act = getActivity();
                if (act == null) {
                    call.reject("Activity unavailable");
                    return;
                }
                act.runOnUiThread(() -> {
                    SharedPreferences prefs = getContext().getSharedPreferences(WebView.WEBVIEW_PREFS_NAME, Activity.MODE_PRIVATE);
                    prefs.edit().putString(WebView.CAP_SERVER_PATH, basePath).apply();
                    bridge.setServerBasePath(basePath);
                    JSObject ret = new JSObject();
                    ret.put("path", basePath);
                    call.resolve(ret);
                });
            } catch (Exception e) {
                call.reject(e.getMessage() != null ? e.getMessage() : "Web update failed", e);
            }
        });
    }

    @PluginMethod
    public void downloadAndInstallApk(PluginCall call) {
        String rawUrl = call.getString("url");
        String rawVer = call.getString("version", "latest");
        if (rawUrl == null || rawUrl.isEmpty()) {
            call.reject("Missing APK URL");
            return;
        }
        String ver = rawVer.replaceAll("[^a-zA-Z0-9._-]", "");
        if (ver.isEmpty()) ver = "latest";
        final String fileName = "Penny-" + ver + ".apk";

        executor.execute(() -> {
            try {
                File dir = getContext().getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (dir == null) dir = getContext().getCacheDir();
                if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();

                File apkFile = new File(dir, fileName);
                if (!apkFile.isFile() || apkFile.length() < 100_000L) {
                    File tmpFile = new File(dir, fileName + ".part");
                    downloadUrl(rawUrl, tmpFile, true);
                    if (apkFile.exists()) //noinspection ResultOfMethodCallIgnored
                        apkFile.delete();
                    if (!tmpFile.renameTo(apkFile)) {
                        throw new IOException("Failed to finalize APK file");
                    }
                }

                Context ctx = getContext();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.getPackageManager().canRequestPackageInstalls()) {
                    Intent perm = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.getPackageName()));
                    perm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(perm);
                    JSObject ret = new JSObject();
                    ret.put("status", "permission");
                    call.resolve(ret);
                    return;
                }

                Uri apkUri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", apkFile);
                Intent install = new Intent(Intent.ACTION_VIEW);
                install.setDataAndType(apkUri, "application/vnd.android.package-archive");
                install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(install);

                JSObject ret = new JSObject();
                ret.put("status", "installing");
                call.resolve(ret);
            } catch (Exception e) {
                call.reject(e.getMessage() != null ? e.getMessage() : "APK download failed", e);
            }
        });
    }

    private boolean isAllowedUrl(URL u) {
        if (!"https".equalsIgnoreCase(u.getProtocol())) return false;
        String host = u.getHost() != null ? u.getHost().toLowerCase() : "";
        return host.equals("github.com")
            || host.endsWith(".github.com")
            || host.equals("githubusercontent.com")
            || host.endsWith(".githubusercontent.com");
    }

    private void downloadUrl(String urlStr, File dest, boolean emitProgress) throws IOException {
        URL cur = new URL(urlStr);
        HttpURLConnection conn = null;
        for (int hops = 0; hops < 6; hops++) {
            if (!isAllowedUrl(cur)) throw new IOException("Blocked untrusted host: " + cur.getHost());
            conn = (HttpURLConnection) cur.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "Penny-Android-Updater");
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null) throw new IOException("Redirect without location");
                cur = new URL(cur, loc);
                continue;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect();
                throw new IOException("Download failed (HTTP " + code + ")");
            }
            long total = conn.getContentLengthLong();
            long got = 0;
            int lastPct = -1;
            try (InputStream in = new BufferedInputStream(conn.getInputStream());
                 FileOutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    got += n;
                    if (emitProgress && total > 0) {
                        int pct = (int) Math.min(100, (got * 100L) / total);
                        if (pct >= lastPct + 4 || pct == 100) {
                            lastPct = pct;
                            JSObject ev = new JSObject();
                            ev.put("pct", pct);
                            notifyListeners("updProgress", ev);
                        }
                    }
                }
            } finally {
                conn.disconnect();
            }
            return;
        }
        throw new IOException("Too many redirects");
    }

    private void copyAssetDir(AssetManager am, String assetPath, File outDir) throws IOException {
        String[] list = am.list(assetPath);
        if (list == null || list.length == 0) {
            try (InputStream in = am.open(assetPath); FileOutputStream out = new FileOutputStream(outDir)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            return;
        }
        if (!outDir.exists() && !outDir.mkdirs()) throw new IOException("Cannot create dir " + outDir);
        for (String name : list) {
            copyAssetDir(am, assetPath + "/" + name, new File(outDir, name));
        }
    }

    private void unzipSafe(File zipFile, File targetDir) throws IOException {
        String canonBase = targetDir.getCanonicalPath() + File.separator;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (name.startsWith("www/")) name = name.substring(4);
                else if (name.startsWith("public/")) name = name.substring(7);
                if (name.isEmpty()) continue;

                File out = new File(targetDir, name);
                String canonOut = out.getCanonicalPath();
                if (!canonOut.startsWith(canonBase)) {
                    throw new IOException("Invalid zip entry path");
                }
                if (entry.isDirectory()) {
                    if (!out.exists() && !out.mkdirs()) throw new IOException("Cannot create directory");
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("Cannot create parent directory");
                }
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = zis.read(buf)) != -1) fos.write(buf, 0, n);
                }
                zis.closeEntry();
            }
        }
    }

    private void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
