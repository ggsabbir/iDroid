// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Bridges user-installed Android apps into iOS's Home Screen and App Library.
 *
 * Each synced Android app is installed into iOS as a lightweight stub .app bundle
 * (sharing one ad-hoc signed arm64 binary from assets/android-bridge/AndroidBridge)
 * with its real display name, icon, and AndroidPackageName in Info.plist.
 * When tapped in iOS, the stub writes its package name to the .android-launch FIFO
 * in iDroidInbox, and this listener launches the real Android app.
 */
final class AndroidAppBridge {
    private static final String TAG = "iDroid";
    private static final String ASSET_BIN = "android-bridge/AndroidBridge";
    private static final String FIFO_NAME = ".android-launch";
    private static final String ACTION_HOME_SETTINGS = "android.settings.HOME_SETTINGS";
    private static final String ACTION_ANDROID_SETTINGS = "android.settings.SETTINGS";

    private static final ExecutorService syncWorker = Executors.newSingleThreadExecutor();
    private static volatile Thread listenerThread;

    private AndroidAppBridge() { }

    private static File inboxDir(File home) {
        return new File(home, "root/private/var/mobile/Media/iDroidInbox");
    }

    /** Starts the background FIFO listener that launches Android apps requested from iOS. */
    static synchronized void start(Context context, File home) {
        if (listenerThread != null && listenerThread.isAlive()) return;
        Context app = context.getApplicationContext();
        File inbox = inboxDir(home);
        listenerThread = new Thread(() -> listenLoop(app, inbox), "android-app-bridge");
        listenerThread.setDaemon(true);
        listenerThread.start();
    }

    private static void listenLoop(Context app, File inbox) {
        inbox.mkdirs();
        File fifo = new File(inbox, FIFO_NAME);
        try {
            if (!fifo.exists()) {
                Os.mkfifo(fifo.getPath(), 0666);
            }
            Os.chmod(fifo.getPath(), 0666);
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.EEXIST) {
                Log.w(TAG, "Cannot create Android bridge FIFO: " + e.getMessage());
                return;
            }
        }
        // Open read-write so read() blocks waiting for writers instead of spinning on EOF.
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(fifo, "rw");
             FileInputStream fis = new FileInputStream(raf.getFD());
             BufferedReader reader = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String target = line.trim();
                if (!target.isEmpty()) {
                    launchTarget(app, target);
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "Android bridge listener stopped", e);
        }
    }

    private static void launchTarget(Context app, String target) {
        Intent intent;
        if (ACTION_HOME_SETTINGS.equals(target)) {
            intent = new Intent(Settings.ACTION_HOME_SETTINGS);
        } else if (ACTION_ANDROID_SETTINGS.equals(target)) {
            intent = new Intent(Settings.ACTION_SETTINGS);
        } else {
            intent = app.getPackageManager().getLaunchIntentForPackage(target);
        }
        if (intent == null) {
            toast(app, "App not found: " + target);
            return;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            app.startActivity(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot launch Android target " + target, e);
            toast(app, "Cannot open " + target);
        }
    }

    /** Syncs user-installed Android apps (+ Android Settings & Switch Launcher) into iOS. */
    static void syncToIos(Context context) {
        Context app = context.getApplicationContext();
        Device device = Device.current(app);
        if (!device.ios()) {
            toast(app, "Android app sync is only available on iOS.");
            return;
        }
        File home = device.home(app);
        toast(app, "Syncing Android apps to iOS App Library…");
        syncWorker.execute(() -> {
            try {
                byte[] stubBinary = readAsset(app, ASSET_BIN);
                if (stubBinary == null) {
                    toast(app, "Bridge binary missing (build with macOS/GitHub Actions).");
                    return;
                }
                List<AppEntry> entries = collectApps(app);
                File inbox = inboxDir(home);
                inbox.mkdirs();
                int count = 0;
                for (AppEntry entry : entries) {
                    try {
                        stageStubApp(inbox, stubBinary, entry);
                        count++;
                    } catch (IOException e) {
                        Log.w(TAG, "Failed to stage stub for " + entry.pkg, e);
                    }
                }
                wakeInstaller(inbox);
                toast(app, "Queued " + count + " Android apps for iOS App Library.");
            } catch (RuntimeException e) {
                Log.e(TAG, "Android app sync failed", e);
                toast(app, "Sync failed: " + e.getMessage());
            }
        });
    }

    private static final class AppEntry {
        final String pkg;
        final String label;
        final Drawable icon;

        AppEntry(String pkg, String label, Drawable icon) {
            this.pkg = pkg;
            this.label = label;
            this.icon = icon;
        }
    }

    private static List<AppEntry> collectApps(Context app) {
        PackageManager pm = app.getPackageManager();
        Intent query = new Intent(Intent.ACTION_MAIN);
        query.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = pm.queryIntentActivities(query, 0);
        List<AppEntry> list = new ArrayList<>();
        String selfPkg = app.getPackageName();

        for (ResolveInfo ri : resolved) {
            if (ri.activityInfo == null || ri.activityInfo.applicationInfo == null) continue;
            ApplicationInfo ai = ri.activityInfo.applicationInfo;
            if (selfPkg.equals(ai.packageName)) continue;
            // Only user-installed apps (non-system) to keep the iOS App Library clean.
            if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue;
            String label = ri.loadLabel(pm).toString().trim();
            if (label.isEmpty()) label = ai.packageName;
            list.add(new AppEntry(ai.packageName, label, ri.loadIcon(pm)));
        }

        // Always include Android Settings and Switch Launcher escape hatches.
        Drawable fallbackIcon = app.getApplicationInfo().loadIcon(pm);
        list.add(new AppEntry(ACTION_ANDROID_SETTINGS, "Android Settings", fallbackIcon));
        list.add(new AppEntry(ACTION_HOME_SETTINGS, "Switch Launcher", fallbackIcon));
        return list;
    }

    private static void stageStubApp(File inbox, byte[] stubBinary, AppEntry entry) throws IOException {
        String safeId = entry.pkg.replaceAll("[^A-Za-z0-9._-]", "_");
        String jobName = "android-" + safeId;
        File part = new File(inbox, jobName + ".part");
        File dest = new File(inbox, jobName);
        deleteRecursive(part);
        deleteRecursive(dest);

        File appDir = new File(part, "Payload/" + safeId + ".app");
        if (!appDir.mkdirs()) throw new IOException("mkdirs failed: " + appDir);

        File bin = new File(appDir, "AndroidBridge");
        try (FileOutputStream fos = new FileOutputStream(bin)) {
            fos.write(stubBinary);
        }
        bin.setExecutable(true, false);

        File iconFile = new File(appDir, "Icon.png");
        writeIconPng(entry.icon, iconFile);

        File plist = new File(appDir, "Info.plist");
        String xml = buildInfoPlist(entry.label, "dev.idroid.android." + safeId, entry.pkg);
        try (FileOutputStream fos = new FileOutputStream(plist)) {
            fos.write(xml.getBytes(StandardCharsets.UTF_8));
        }

        if (!part.renameTo(dest)) {
            throw new IOException("rename failed: " + part + " -> " + dest);
        }
    }

    private static String buildInfoPlist(String displayName, String bundleId, String androidPkg) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                + "<plist version=\"1.0\">\n"
                + "<dict>\n"
                + "\t<key>CFBundleDisplayName</key>\n"
                + "\t<string>" + xmlEscape(displayName) + "</string>\n"
                + "\t<key>CFBundleExecutable</key>\n"
                + "\t<string>AndroidBridge</string>\n"
                + "\t<key>CFBundleIconFile</key>\n"
                + "\t<string>Icon.png</string>\n"
                + "\t<key>CFBundleIdentifier</key>\n"
                + "\t<string>" + xmlEscape(bundleId) + "</string>\n"
                + "\t<key>CFBundleInfoDictionaryVersion</key>\n"
                + "\t<string>6.0</string>\n"
                + "\t<key>CFBundleName</key>\n"
                + "\t<string>" + xmlEscape(displayName) + "</string>\n"
                + "\t<key>CFBundlePackageType</key>\n"
                + "\t<string>APPL</string>\n"
                + "\t<key>CFBundleShortVersionString</key>\n"
                + "\t<string>1.0</string>\n"
                + "\t<key>CFBundleSupportedPlatforms</key>\n"
                + "\t<array><string>iPhoneOS</string></array>\n"
                + "\t<key>CFBundleVersion</key>\n"
                + "\t<string>1</string>\n"
                + "\t<key>LSRequiresIPhoneOS</key>\n"
                + "\t<true/>\n"
                + "\t<key>MinimumOSVersion</key>\n"
                + "\t<string>15.0</string>\n"
                + "\t<key>UIDeviceFamily</key>\n"
                + "\t<array><integer>1</integer></array>\n"
                + "\t<key>UILaunchScreen</key>\n"
                + "\t<dict/>\n"
                + "\t<key>AndroidPackageName</key>\n"
                + "\t<string>" + xmlEscape(androidPkg) + "</string>\n"
                + "</dict>\n"
                + "</plist>\n";
    }

    private static String xmlEscape(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    private static void writeIconPng(Drawable drawable, File out) throws IOException {
        Bitmap bmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        if (drawable != null) {
            drawable.setBounds(0, 0, 120, 120);
            drawable.draw(canvas);
        }
        try (FileOutputStream fos = new FileOutputStream(out)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
        } finally {
            bmp.recycle();
        }
    }

    private static void wakeInstaller(File inbox) {
        File wake = new File(inbox, ".wake");
        if (!wake.exists()) return;
        try {
            java.io.FileDescriptor fd = Os.open(wake.getPath(), OsConstants.O_WRONLY | OsConstants.O_NONBLOCK, 0);
            try {
                Os.write(fd, new byte[] {1}, 0, 1);
            } finally {
                Os.close(fd);
            }
        } catch (ErrnoException | java.io.InterruptedIOException ignored) {
            // Installer daemon not running yet; it will scan the inbox on next boot.
        }
    }

    private static byte[] readAsset(Context app, String path) {
        try (InputStream is = app.getAssets().open(path)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private static void deleteRecursive(File f) {
        if (!f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }

    private static void toast(Context app, String msg) {
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(app, msg, Toast.LENGTH_SHORT).show());
    }
}
