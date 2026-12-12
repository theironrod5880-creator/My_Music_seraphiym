package app.seraphiym.studio;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 6.13: minimal FileProvider-equivalent. The cached manual toolchain has no
 * AndroidX, so androidx.core.content.FileProvider cannot be linked without a
 * download. This provider keeps the same contract: only files under
 * filesDir/inbox, filesDir/shared and cacheDir/shared (see res/xml/file_paths.xml)
 * are reachable, as content://app.seraphiym.studio.fileprovider/<root>/<name>,
 * and only to apps we grant FLAG_GRANT_READ_URI_PERMISSION to.
 */
public class SeraphiymFileProvider extends ContentProvider {
    public static final String AUTHORITY = "app.seraphiym.studio.fileprovider";

    public static Uri uriFor(String root, String fileName) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY)
                .appendPath(root).appendPath(fileName).build();
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        if (getContext() == null) throw new FileNotFoundException("no context");
        java.util.List<String> seg = uri.getPathSegments();
        if (seg.size() != 2) throw new FileNotFoundException("bad path: " + uri);
        String root = seg.get(0);
        String name = seg.get(1);
        // One plain file name only: no traversal, no subdirectories.
        if (name.isEmpty() || name.contains("/") || name.contains("\\")
                || name.equals(".") || name.equals("..")) {
            throw new FileNotFoundException("bad name: " + name);
        }
        File base;
        if ("inbox".equals(root)) base = new File(getContext().getFilesDir(), "inbox");
        else if ("shared".equals(root)) base = new File(getContext().getFilesDir(), "shared");
        else if ("cache_shared".equals(root)) base = new File(getContext().getCacheDir(), "shared");
        else throw new FileNotFoundException("unknown root: " + root);
        File f = new File(base, name);
        try {
            String canonBase = base.getCanonicalPath();
            String canonFile = f.getCanonicalPath();
            if (!canonFile.startsWith(canonBase + File.separator)) {
                throw new FileNotFoundException("outside root: " + uri);
            }
        } catch (java.io.IOException e) {
            throw new FileNotFoundException(String.valueOf(e.getMessage()));
        }
        if (!f.isFile()) throw new FileNotFoundException("not found: " + uri);
        return f;
    }

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && !mode.equals("r")) throw new FileNotFoundException("read-only provider");
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) {
        try {
            String name = resolve(uri).getName();
            if (name.toLowerCase().endsWith(".apk")) return "application/vnd.android.package-archive";
            int dot = name.lastIndexOf('.');
            if (dot > 0) {
                String mime = MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase());
                if (mime != null) return mime;
            }
        } catch (Exception ignored) {}
        return "application/octet-stream";
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        MatrixCursor cursor = new MatrixCursor(
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        try {
            File f = resolve(uri);
            cursor.addRow(new Object[]{f.getName(), f.length()});
        } catch (Exception ignored) {}
        return cursor;
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException("read-only provider");
    }

    @Override public int delete(Uri uri, String selection, String[] args) {
        throw new UnsupportedOperationException("read-only provider");
    }
}
