package org.noxfold.fixture.saf;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;

/** A single private synthetic tree. No external storage or network access. */
public final class TestDocuments extends DocumentsProvider {
    static final String APP = "org.noxfold.fixture.saf";
    static final String TARGET = "com.github.ywpc05.syncthingfork.debug";
    static final Uri TREE = DocumentsContract.buildTreeDocumentUri(APP + ".documents", "root");
    private static final String[] ROOT_COLUMNS = { Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID,
        Root.COLUMN_TITLE, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES };
    private static final String[] COLUMNS = { Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS };
    private File tree;

    @Override public boolean onCreate() {
        tree = new File(getContext().getFilesDir(), "tree");
        return !Files.isSymbolicLink(tree.toPath()) && (tree.mkdir() || tree.isDirectory());
    }

    private static FileNotFoundException unavailable() {
        return new FileNotFoundException("Fixture document unavailable");
    }

    private static File child(File parent, String name) throws FileNotFoundException {
        if (!parent.isDirectory() || name == null || name.isEmpty() || name.equals(".") ||
                name.equals("..") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 ||
                name.indexOf('\0') >= 0) throw unavailable();
        File file = new File(parent, name);
        if (Files.isSymbolicLink(file.toPath())) throw unavailable();
        return file;
    }

    private File resolve(String id) throws FileNotFoundException {
        if (id == null || Files.isSymbolicLink(tree.toPath()) || !tree.isDirectory()) throw unavailable();
        if (id.equals("root")) return tree;
        if (!id.startsWith("root/")) throw unavailable();
        File file = tree;
        for (String segment : id.substring(5).split("/", -1)) file = child(file, segment);
        if (!file.exists()) throw unavailable();
        return file;
    }

    private String id(File file) {
        return "root" + file.getPath().substring(tree.getPath().length());
    }

    @Override public boolean isChildDocument(String parent, String document) {
        // The platform may ask about an ID immediately after it was deleted.
        return parent != null && document != null && document.startsWith(parent + "/");
    }

    private boolean flag(String name) {
        return new File(getContext().getFilesDir(), name).isFile();
    }

    private void writable() throws FileNotFoundException {
        if (flag("deny-write")) throw unavailable();
    }

    private void changed() {
        if (!flag("silent")) getContext().getContentResolver().notifyChange(TREE, null, 0);
    }

    @Override public Cursor queryRoots(String[] projection) {
        String[] columns = projection == null ? ROOT_COLUMNS : projection;
        MatrixCursor cursor = new MatrixCursor(columns);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : columns) {
            switch (column) {
                case Root.COLUMN_ROOT_ID:
                case Root.COLUMN_DOCUMENT_ID: row.add("root"); break;
                case Root.COLUMN_TITLE: row.add("Noxfold synthetic test tree"); break;
                case Root.COLUMN_FLAGS: row.add(Root.FLAG_SUPPORTS_CREATE | Root.FLAG_LOCAL_ONLY); break;
                case Root.COLUMN_MIME_TYPES: row.add("*/*"); break;
                default: row.add(null);
            }
        }
        return cursor;
    }

    private MatrixCursor documents(String[] projection, File[] files) throws FileNotFoundException {
        String[] columns = projection == null ? COLUMNS : projection;
        MatrixCursor cursor = new MatrixCursor(columns);
        for (File file : files) {
            if (Files.isSymbolicLink(file.toPath())) throw unavailable();
            boolean dir = file.isDirectory();
            int flags = dir ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE;
            if (!file.equals(tree)) flags |= Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String column : columns) {
                switch (column) {
                    case Document.COLUMN_DOCUMENT_ID: row.add(id(file)); break;
                    case Document.COLUMN_DISPLAY_NAME: row.add(file.getName()); break;
                    case Document.COLUMN_MIME_TYPE: row.add(dir ? Document.MIME_TYPE_DIR : "application/octet-stream"); break;
                    case Document.COLUMN_SIZE: row.add(dir ? 0L : file.length()); break;
                    case Document.COLUMN_LAST_MODIFIED: row.add(file.lastModified()); break;
                    case Document.COLUMN_FLAGS: row.add(flags); break;
                    default: row.add(null);
                }
            }
        }
        cursor.setNotificationUri(getContext().getContentResolver(), TREE);
        return cursor;
    }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        return documents(projection, new File[]{resolve(id)});
    }

    @Override public Cursor queryChildDocuments(String parent, String[] projection, String order)
            throws FileNotFoundException {
        File folder = resolve(parent);
        if (flag("loading") || flag("error")) {
            MatrixCursor cursor = documents(projection, new File[0]);
            Bundle flags = new Bundle();
            if (flag("loading")) flags.putBoolean(DocumentsContract.EXTRA_LOADING, true);
            else flags.putString(DocumentsContract.EXTRA_ERROR, "Synthetic error");
            cursor.setExtras(flags);
            return cursor;
        }
        File[] entries = folder.listFiles();
        if (entries == null) throw unavailable();
        return documents(projection, entries);
    }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        if (signal != null) signal.throwIfCanceled();
        File file = resolve(id);
        if (!file.isFile()) throw unavailable();
        int flags = ParcelFileDescriptor.parseMode(mode);
        if (mode.equals("r")) return ParcelFileDescriptor.open(file, flags);
        writable();
        try {
            return ParcelFileDescriptor.open(file, flags, new Handler(Looper.getMainLooper()),
                    new ParcelFileDescriptor.OnCloseListener() {
                        @Override public void onClose(IOException error) { changed(); }
                    });
        } catch (IOException e) {
            throw unavailable();
        }
    }

    @Override public synchronized String createDocument(String parent, String mime, String name)
            throws FileNotFoundException {
        writable();
        File file = child(resolve(parent), name);
        try {
            if (!(Document.MIME_TYPE_DIR.equals(mime) ? file.mkdir() : file.createNewFile()))
                throw unavailable();
        } catch (IOException e) {
            throw unavailable();
        }
        changed();
        return id(file);
    }

    @Override public synchronized String renameDocument(String source, String name) throws FileNotFoundException {
        writable();
        File file = resolve(source);
        if (file.equals(tree)) throw unavailable();
        File to = child(file.getParentFile(), name);
        if (to.exists() || !file.renameTo(to)) throw unavailable();
        changed();
        return id(to);
    }

    @Override public synchronized void deleteDocument(String id) throws FileNotFoundException {
        writable();
        File file = resolve(id);
        // Only individual files and empty directories can be removed.
        if (file.equals(tree) || !file.delete()) throw unavailable();
        changed();
    }
}
