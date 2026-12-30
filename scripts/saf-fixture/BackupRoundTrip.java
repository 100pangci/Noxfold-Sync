package org.noxfold.fixture.saf;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.system.Os;
import android.util.Base64;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.JSONObject;

/**
 * Same-signed disposable Debug install only. Never starts a native process or changes
 * force state. The only injected failure is a Java exception inside the import journal.
 * The original export stays available for recovery if any subsequent check fails.
 */
final class BackupRoundTrip implements ServiceConnection {
    private static final String TARGET = TestDocuments.TARGET;
    private static final String PACKAGE = "com.nutomic.syncthingandroid.service.";
    private static final String DESTINATION = "Android/data/" + TARGET + "/files/pr11.zip";
    private static final String FORCE = "btnStateForceStartStop";
    private static final String EPOCH = "localPauseConfigEpoch";
    private static final String PROBE = "pr11_roundtrip_probe";
    // ImportJournal slot order. The last slot replaces the entire database directory.
    private static final String[] SLOTS = {
        "config.xml", "key.pem", "cert.pem", "https-cert.pem", "https-key.pem", "index-v2"
    };
    private final CountDownLatch bound = new CountDownLatch(1);
    private IBinder binder;
    private Context app;
    private SharedPreferences prefs;
    private File files, archive, mirror;
    private Object service, manager;
    private String archiveDigest;
    private long archiveInode;
    String phase = "target";

    private static void check(boolean condition) {
        if (!condition) throw new IllegalStateException();
    }

    @SuppressWarnings("deprecation") // GET_SIGNATURES also works on API 26.
    private static PackageInfo apk(Context context, String name) {
        check(name.equals(context.getPackageName()));
        PackageInfo info = context.getPackageManager().getPackageArchiveInfo(
                context.getPackageCodePath(), PackageManager.GET_SIGNATURES);
        check(info != null && name.equals(info.packageName) && info.signatures.length == 1 &&
                (info.applicationInfo.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0);
        return info;
    }

    private static boolean absent(File file) {
        return Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean regular(File file) {
        return Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS);
    }

    private void stopped() {
        check(prefs.getInt(FORCE, -1) == 2 && prefs.getBoolean("smart_enabled", false));
        check(!prefs.getBoolean("run_as_root", false) && !prefs.getBoolean("last_core_run_as_root", false));
        check(DESTINATION.equals(prefs.getString("backup_rel_path_to_zip", null)) &&
                prefs.getString("backup_password", "").isEmpty());
        check(absent(new File(files, "syncthing.lock")) && absent(new File(files, "https-cert-pending")));
        String[] names = files.list();
        check(names != null);
        for (String name : names) check(!name.startsWith(".config-import-"));
    }

    /** Reuse the app's read-only XML reader, never the loader which can migrate a file. */
    private void folders() throws Exception {
        File xml = new File(files, "config.xml");
        check(regular(xml));
        Class<?> reader = Class.forName(PACKAGE + "BackupConfig", true, app.getClassLoader());
        Iterable<?> rows = (Iterable<?>) reader.getMethod("read", File.class, boolean.class)
                .invoke(reader.getField("INSTANCE").get(null), xml, true);
        Set<String> ids = new HashSet<>();
        JSONObject mappings = new JSONObject(prefs.getString("saf_bridge_mappings", "{}"));
        for (Object row : rows) {
            String id = (String) call(row, "getId");
            String path = (String) call(row, "getPath");
            check(ids.add(id) && ".stfolder".equals(call(row, "getMarker")));
            File folder = new File(path);
            if ("smart-fixture".equals(id)) {
                check(folder.equals(new File(files, "pr11")));
            } else {
                check("saf-fixture".equals(id) && new File(files, "saf-bridge").equals(folder.getParentFile()));
                check(folder.getName().matches("[0-9a-f]{12}") &&
                        TestDocuments.TREE.toString().equals(mappings.getString(path)));
                mirror = folder;
            }
            // Android may canonicalize the app data prefix to /data/data. Anchor
            // at the framework-provided files directory and reject links below it.
            File base = files.getCanonicalFile();
            File parent = folder.equals(mirror) ? new File(base, "saf-bridge") : base;
            check(folder.getCanonicalFile().equals(new File(parent, folder.getName())));
            check(Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS));
            check(Files.isDirectory(new File(folder, ".stfolder").toPath(), LinkOption.NOFOLLOW_LINKS));
        }
        boolean saf = ids.contains("saf-fixture");
        check(ids.contains("smart-fixture") && mappings.length() == (saf ? 1 : 0));
        boolean granted = false;
        for (UriPermission p : app.getContentResolver().getPersistedUriPermissions()) {
            check(TestDocuments.TREE.equals(p.getUri()));
            granted = p.isReadPermission() && p.isWritePermission();
        }
        check(!saf || granted);
    }

    private static Object call(Object target, String name) throws Exception {
        return target.getClass().getMethod(name).invoke(target);
    }

    private static Field field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Object value(Object target, String name) throws Exception {
        return field(target, name).get(target);
    }

    @Override public void onServiceConnected(ComponentName name, IBinder local) {
        binder = local;
        bound.countDown();
    }

    @Override public void onServiceDisconnected(ComponentName name) {
        binder = null;
    }

    private void idle() throws Exception {
        // The service releases maintenance asynchronously on Main after each operation.
        CountDownLatch fence = new CountDownLatch(1);
        check(new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() { fence.countDown(); }
        }));
        check(fence.await(10, TimeUnit.SECONDS) && binder != null);
        stopped();
        check("DISABLED".equals(((Enum<?>) call(service, "getCurrentState")).name()));
        for (String key : new String[]{"startup", "shutdownJob", "syncthingRunnable",
                "syncthingRunnableJob", "runConditionMonitor", "api"}) check(value(service, key) == null);
        for (String key : new String[]{"maintenanceInProgress", "lastDeterminedShouldRun",
                "binaryKillPending", "webVisible"}) check(Boolean.FALSE.equals(value(service, key)));
        check(Boolean.TRUE.equals(value(manager, "safeToResume")) &&
                Boolean.FALSE.equals(value(manager, "unsafeImport")));
    }

    private static String digest(InputStream input) throws Exception {
        try (InputStream stream = input) {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[32768];
            int size;
            while ((size = stream.read(buffer)) != -1) hash.update(buffer, 0, size);
            return Base64.encodeToString(hash.digest(), Base64.NO_WRAP);
        }
    }

    private void collect(File path, Map<String, String> output) throws Exception {
        check(!Files.isSymbolicLink(path.toPath()));
        if (path.isDirectory()) {
            File[] children = path.listFiles();
            check(children != null);
            for (File child : children) collect(child, output);
        } else {
            check(regular(path));
            output.put(files.toPath().relativize(path.toPath()).toString(), digest(new FileInputStream(path)));
        }
    }

    private Map<String, String> snapshot(boolean shares) throws Exception {
        Map<String, String> result = new HashMap<>();
        if (shares) {
            collect(new File(files, "pr11"), result);
            if (mirror != null) collect(mirror, result);
        } else {
            for (String name : SLOTS) collect(new File(files, name), result);
            check(result.containsKey("index-v2/main.db"));
        }
        return result;
    }

    private long[] inodes() throws Exception {
        long[] result = new long[SLOTS.length];
        for (int i = 0; i < result.length; i++) result[i] = Os.stat(new File(files, SLOTS[i]).getPath()).st_ino;
        return result;
    }

    private void verifyExport(Map<String, String> original) throws Exception {
        check(regular(archive));
        archiveInode = Os.stat(archive.getPath()).st_ino;
        archiveDigest = digest(new FileInputStream(archive));
        Map<String, String> remaining = new HashMap<>(original);
        boolean settings = false;
        try (ZipFile zip = new ZipFile(archive)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                if ("sharedpreferences.dat".equals(entry.getName())) {
                    check(!settings && entry.getSize() > 0);
                    settings = true;
                } else {
                    check(digest(zip.getInputStream(entry)).equals(remaining.remove(entry.getName())));
                }
            }
        }
        check(settings && remaining.isEmpty());
    }

    private void unchangedArchive() throws Exception {
        check(regular(archive) && archiveInode == Os.stat(archive.getPath()).st_ino &&
                archiveDigest.equals(digest(new FileInputStream(archive))));
    }

    // First interrupt after the certificate swap. Then interrupt after committing preferences
    // and the database. Require all six rollback callbacks and the original inodes both times.
    private void interrupt(boolean afterPrefs) throws Exception {
        Field hook = field(manager, "checkpoint");
        Object original = hook.get(manager);
        class Fault {
            boolean injected;
            int rolledBack;
            void at(String stage, int slot) {
                if ("rollback".equals(stage)) rolledBack |= 1 << slot;
                if (afterPrefs ? "preferences".equals(stage) : "installed".equals(stage) && slot == 2) {
                    check(!injected && prefs.contains(PROBE) != afterPrefs && prefs.getInt(FORCE, -1) == 2);
                    injected = true;
                    throw new IllegalStateException();
                }
            }
        }
        Fault fault = new Fault();
        Object replacement = Proxy.newProxyInstance(hook.getType().getClassLoader(),
                new Class<?>[]{hook.getType()}, new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        if ("invoke".equals(method.getName())) fault.at((String) args[0], (Integer) args[1]);
                        return method.invoke(original, args);
                    }
                });
        hook.set(manager, replacement);
        try {
            check(Boolean.FALSE.equals(call(service, "importConfig")));
        } finally {
            hook.set(manager, original);
        }
        check(fault.injected && fault.rolledBack == (1 << SLOTS.length) - 1);
    }

    private void exercise() throws Exception {
        phase = "idle";
        idle();
        Map<String, String> before = snapshot(false);
        Map<String, String> shares = snapshot(true);
        long[] old = inodes();
        Map<String, Object> settings = new HashMap<>(prefs.getAll());
        phase = "export";
        check(absent(archive) && Boolean.TRUE.equals(call(service, "exportConfig")));
        idle();
        phase = "archive";
        verifyExport(before);
        // A post-export preference proves that a successful import actually replaced the settings.
        String token = UUID.randomUUID().toString();
        try {
            check(prefs.edit().putString(PROBE, token).commit());
            Map<String, ?> rollback = prefs.getAll();
            for (boolean afterPrefs : new boolean[]{false, true}) {
                phase = afterPrefs ? "interrupt-preferences" : "interrupt-install";
                unchangedArchive();
                idle();
                interrupt(afterPrefs);
                phase = afterPrefs ? "rollback-preferences" : "rollback-install";
                idle();
                check(rollback.equals(prefs.getAll()) && Arrays.equals(old, inodes()));
                check(before.equals(snapshot(false)) && shares.equals(snapshot(true)));
            }
            phase = "import";
            unchangedArchive();
            idle();
            check(Boolean.TRUE.equals(call(service, "importConfig")));
            idle();
            phase = "verify-files";
            long[] installed = inodes();
            for (int i = 0; i < old.length; i++) check(old[i] != installed[i]);
            check(before.equals(snapshot(false)) && shares.equals(snapshot(true)));
            folders();
            phase = "verify-preferences";
            // Only device caches are omitted. The local STOP and SAF snapshot must survive.
            for (String key : new String[]{"app_start_counter", "debug_facilities_available", "last_sync_id",
                    "lastBinaryVersion", "localDeviceID", "last_run_time", "last_core_run_as_root"}) {
                settings.remove(key);
            }
            settings.put("backup_password", "");
            String epoch = prefs.getString(EPOCH, "");
            check(!epoch.isEmpty() && !epoch.equals(settings.put(EPOCH, epoch)));
            check(settings.equals(prefs.getAll()));
        } finally {
            if (token.equals(prefs.getString(PROBE, null)) && absent(new File(files, ".config-import-pending"))) {
                check(prefs.edit().remove(PROBE).commit());
            }
        }
        phase = "cleanup";
        unchangedArchive();
        check(archive.delete() && absent(archive));
    }

    void run(Context fixture, Context target) throws Exception {
        PackageInfo test = apk(fixture, TestDocuments.APP);
        PackageInfo debug = apk(target, TARGET);
        check((test.applicationInfo.flags & ApplicationInfo.FLAG_TEST_ONLY) != 0 &&
                Arrays.equals(test.signatures, debug.signatures));
        app = target.getApplicationContext();
        files = app.getFilesDir();
        phase = "markers";
        File consent = new File(files, "allow-pr11-roundtrip");
        check(regular(new File(files, "pr11-lab")) && regular(consent) && consent.length() == 0);
        phase = "policy";
        prefs = app.getSharedPreferences(TARGET + "_preferences", Context.MODE_PRIVATE);
        stopped();
        check(!prefs.contains(PROBE));
        phase = "scope";
        folders();
        phase = "destination";
        archive = new File(Environment.getExternalStorageDirectory(), DESTINATION);
        File external = app.getExternalFilesDir(null);
        check(external != null && external.equals(archive.getParentFile()) && external.isDirectory() &&
                external.equals(external.getCanonicalFile()) && absent(archive));
        phase = "bind";
        check(consent.delete());
        Intent intent = new Intent().setClassName(TARGET, PACKAGE + "SyncthingService");
        check(app.bindService(intent, this, Context.BIND_AUTO_CREATE));
        try {
            check(bound.await(15, TimeUnit.SECONDS) && binder != null);
            service = call(binder, "getService");
            manager = value(service, "configBackupManager");
            exercise();
        } finally {
            app.unbindService(this);
        }
    }
}
