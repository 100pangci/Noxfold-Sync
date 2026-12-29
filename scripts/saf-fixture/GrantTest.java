package org.noxfold.fixture.saf;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Targets only the same-signed debug package and only the fixture authority. */
public final class GrantTest extends Instrumentation {
    private String op;

    @Override public void onCreate(Bundle args) {
        op = args == null ? null : args.getString("op");
        start();
    }

    private void signal(String action) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        Intent request = new Intent(action).setClassName(TestDocuments.APP, Signal.class.getName())
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
        getTargetContext().sendOrderedBroadcast(request, null, new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (getResultCode() == Activity.RESULT_OK) done.countDown();
            }
        }, new Handler(Looper.getMainLooper()), Activity.RESULT_CANCELED, null, null);
        if (!done.await(10, TimeUnit.SECONDS)) throw new IllegalStateException();
    }

    private boolean persisted(ContentResolver resolver) {
        for (UriPermission p : resolver.getPersistedUriPermissions()) {
            if (TestDocuments.TREE.equals(p.getUri()) && p.isReadPermission() && p.isWritePermission())
                return true;
        }
        return false;
    }

    private void verify(ContentResolver resolver) throws Exception {
        Uri root = DocumentsContract.buildDocumentUriUsingTree(TestDocuments.TREE, "root");
        // The app's SAF bridge excludes Syncthing metadata. Never touch existing documents.
        String name = ".syncthing.fixture-" + UUID.randomUUID();
        Uri dir = DocumentsContract.createDocument(resolver, root, Document.MIME_TYPE_DIR, name);
        if (dir == null) throw new IllegalStateException();
        try {
            Uri doc = DocumentsContract.createDocument(resolver, dir, "application/octet-stream", "probe.bin");
            if (doc == null) throw new IllegalStateException();
            try {
                try (OutputStream stream = resolver.openOutputStream(doc, "wt")) {
                    stream.write(new byte[]{17, 42, 11});
                }
                Uri renamed = DocumentsContract.renameDocument(resolver, doc, "moved.bin");
                if (renamed == null) throw new IllegalStateException();
                doc = renamed;
                try (InputStream in = resolver.openInputStream(doc)) {
                    if (in.read() != 17 || in.read() != 42 || in.read() != 11 || in.read() != -1)
                        throw new IllegalStateException();
                }
                Uri list = DocumentsContract.buildChildDocumentsUriUsingTree(TestDocuments.TREE,
                        DocumentsContract.getDocumentId(dir));
                try (Cursor rows = resolver.query(list, new String[]{Document.COLUMN_DISPLAY_NAME},
                        null, null, null)) {
                    if (rows == null || rows.getCount() != 1 || !rows.moveToFirst() ||
                            !"moved.bin".equals(rows.getString(0))) throw new IllegalStateException();
                }
            } finally {
                if (!DocumentsContract.deleteDocument(resolver, doc)) throw new IllegalStateException();
            }
        } finally {
            if (!DocumentsContract.deleteDocument(resolver, dir)) throw new IllegalStateException();
        }
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        if ("roundtrip".equals(op)) {
            BackupRoundTrip test = new BackupRoundTrip();
            try {
                test.run(getContext(), getTargetContext());
                result.putString("fixture", "export-install-rollback-prefs-rollback-import-ok");
                finish(Activity.RESULT_OK, result);
            } catch (Exception | LinkageError failure) {
                // Reflection/IO errors may contain configuration or filesystem data.
                result.putString("fixture", "failed-" + test.phase);
                finish(Activity.RESULT_CANCELED, result);
            }
            return;
        }
        String phase = "target";
        int status = Activity.RESULT_CANCELED;
        try {
            if (!TestDocuments.TARGET.equals(getTargetContext().getPackageName())) throw new SecurityException();
            ContentResolver resolver = getTargetContext().getContentResolver();
            if ("grant".equals(op)) {
                phase = "grant";
                signal("grant");
                phase = "take";
                resolver.takePersistableUriPermission(TestDocuments.TREE, Signal.RW);
            } else if ("revoke".equals(op)) {
                phase = "release";
                if (persisted(resolver)) resolver.releasePersistableUriPermission(TestDocuments.TREE, Signal.RW);
                phase = "revoke";
                signal("revoke");
            } else if (!"check".equals(op)) {
                throw new IllegalArgumentException();
            }
            phase = "persistence";
            if (persisted(resolver) == "revoke".equals(op)) throw new IllegalStateException();
            if (!"revoke".equals(op)) {
                phase = "crud";
                verify(resolver);
            }
            result.putString("fixture", "revoke".equals(op) ? "released" : "persisted-rw-crud-ok");
            status = Activity.RESULT_OK;
        } catch (Exception failure) {
            result.putString("fixture", "failed-" + phase + "-" + failure.getClass().getSimpleName());
        }
        finish(status, result);
    }
}
