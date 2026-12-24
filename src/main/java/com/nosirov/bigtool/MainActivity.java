package com.nosirov.bigtool;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.text.InputType;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebSettings;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.os.Build;
import android.os.Environment;
import android.content.ContentValues;
import android.database.Cursor;
import android.widget.EditText;
import android.widget.FrameLayout;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Collections;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FilterInputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;

/**
 * Generals Mod Editor: file transport between the WebView editor and Android storage.
 *
 * Archive I/O rules:
 *  - Nothing is read into RAM whole. Entries are streamed in 1 MB blocks, and the WebView
 *    receives an archive entry in bounded chunks instead of one large base64 string.
 *  - All heavy work runs on one background thread ("BIG-IO"). The UI never blocks, and two
 *    archive jobs never run at the same time. Jobs work on an immutable snapshot of the archive.
 *  - Saving: the new archive is built in private staging, verified (header, layout, names,
 *    sizes, CRC32), then exported and verified again. Storage Access Framework cannot rename
 *    files, so an in-place save rewrites the destination after a verified staged copy exists;
 *    if that rewrite fails, the verified copy is kept in app storage and its path is reported.
 *  - Extraction stages each entry in the app cache, checks it, then exports it via SAF.
 */
public class MainActivity extends Activity {

    // Persistent diagnostic log for BIG open/save operations.
    // On Android 10+ it is stored in the public Downloads folder:
    // Download/GeneralsModEditor/GeneralsModEditor_save.log
    private synchronized void saveLog(String message) {
        String line = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(new java.util.Date()) + " | " + message + "\n";
        try {
            Uri uri = null;
            android.content.SharedPreferences sp = getSharedPreferences("diagnostics", MODE_PRIVATE);
            String saved = sp.getString("log_uri", null);
            if (saved != null) uri = Uri.parse(saved);

            if (Build.VERSION.SDK_INT >= 29) {
                if (uri == null) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, "GeneralsModEditor_save.log");
                    values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GeneralsModEditor");
                    values.put(MediaStore.Downloads.IS_PENDING, 0);
                    uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri != null) sp.edit().putString("log_uri", uri.toString()).apply();
                }
                if (uri != null) {
                    OutputStream os = getContentResolver().openOutputStream(uri, "wa");
                    if (os != null) { os.write(line.getBytes("UTF-8")); os.close(); return; }
                }
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "GeneralsModEditor");
                if (!dir.exists()) dir.mkdirs();
                File log = new File(dir, "GeneralsModEditor_save.log");
                FileOutputStream fos = new FileOutputStream(log, true);
                fos.write(line.getBytes("UTF-8"));
                fos.close();
                return;
            }
        } catch (Exception ignored) {}

        // Fallback if public Downloads is temporarily unavailable.
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) dir = getFilesDir();
            FileOutputStream fos = new FileOutputStream(new File(dir, "GeneralsModEditor_save.log"), true);
            fos.write(line.getBytes("UTF-8"));
            fos.close();
        } catch (Exception ignored) {}
    }

    private void saveLogException(String prefix, Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        saveLog(prefix + "\n" + sw.toString());
    }

    /** Reads back the tail of the diagnostic log so a failure message can show the
     *  real cause immediately, without the user having to go find the log file. */
    private String readSaveLogTail(int maxChars) {
        try {
            String content = null;
            android.content.SharedPreferences sp = getSharedPreferences("diagnostics", MODE_PRIVATE);
            String saved = sp.getString("log_uri", null);
            if (saved != null) {
                try {
                    InputStream is = getContentResolver().openInputStream(Uri.parse(saved));
                    if (is != null) { content = readAllText(is); }
                } catch (Exception ignored) {}
            }
            if (content == null) {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "GeneralsModEditor");
                File log = new File(dir, "GeneralsModEditor_save.log");
                if (!log.exists()) {
                    File dir2 = getExternalFilesDir(null);
                    if (dir2 == null) dir2 = getFilesDir();
                    log = new File(dir2, "GeneralsModEditor_save.log");
                }
                if (log.exists()) { content = readAllText(new java.io.FileInputStream(log)); }
            }
            if (content == null || content.length() == 0) return "";
            return content.length() > maxChars ? content.substring(content.length() - maxChars) : content;
        } catch (Throwable e) { return ""; }
    }

    private String readAllText(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return new String(bos.toByteArray(), "UTF-8");
    }


    private static final int REQ_OPEN_BIG = 1;
    private static final int REQ_CREATE_BIG = 2;
    private static final int REQ_OPEN_TEXT = 3;
    private static final int REQ_CREATE_TEXT = 4;
    private static final int REQ_ADD_FILES = 5;
    private static final int REQ_ADD_FOLDER = 6;
    private static final int REQ_EXTRACT_ONE = 7;
    private static final int REQ_EXTRACT_ALL_DEST = 8;
    private static final int REQ_STORAGE_PERMISSION = 9;

    /** Block size for every stream copy. Never more than this is held in RAM for copying. */
    private static final int COPY_BUF = 1024 * 1024;
    /** Largest chunk the WebView bridge carries per call. */
    private static final int CHUNK_MAX = 8 * 1024 * 1024;
    /** Free space that must remain after staging an archive or an entry. */
    private static final long SPACE_RESERVE = 16L * 1024 * 1024;
    private static final String STAGE_DIR = "staging";
    /** Safety bound against runaway recursion only. Folders with many thousands of files are fine. */
    private static final int MAX_FOLDER_ENTRIES = 500000;
    /** Staged copies left behind by a failed export are removed after this age. */
    private static final long STAGE_KEEP_MS = 7L * 24 * 60 * 60 * 1000;

    /** Single background thread for all archive and file jobs. */
    private final ExecutorService ioPool = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "BIG-IO");
            t.setDaemon(true);
            return t;
        }
    });

    private WebView webView;
    /** Replaced as a whole after a successful open or save. Never mutated in place. */
    private volatile Uri currentBigUri;
    private volatile List<BigEntry> currentBigIndex = new ArrayList<>();
    private volatile String currentBigMagic = "BIGF";
    private volatile long currentBigTotal = 0;
    private volatile long currentBigDataStart = 16;

    private Uri currentTextUri;
    private String pendingTextKind = "";
    private byte[] pendingSaveBytes;
    private String pendingBigManifest;
    private Source pendingBigSource;
    private List<PendingItem> pendingExtractAll;
    /** Single-entry extraction waiting for a destination file (index -1 = none). */
    private int pendingExtractIndex = -1;
    private Source pendingExtractSource;
    /** Single-file extraction of an added file waiting for a destination (-1 = none). */
    private int pendingExtractAddId = -1;
    /** Files added from the picker: referenced by Uri, never read into memory when added. */
    private final List<AddedFile> addedFiles = Collections.synchronizedList(new ArrayList<AddedFile>());
    private boolean pageReady = false;

    private interface IoTask { void go() throws Exception; }

    private static class BigEntry {
        final String name; final long offset; final long size;
        BigEntry(String n, long o, long s) { name = n; offset = o; size = s; }
    }

    /** Immutable snapshot of the archive a job works on. Jobs never read the live fields. */
    private static final class Source {
        final Uri uri; final List<BigEntry> index; final String magic;
        Source(Uri u, List<BigEntry> i, String m) { uri = u; index = i; magic = m; }
    }

    private static final class ParsedIndex {
        String magic; long total; long dataStart; long indexEnd; List<BigEntry> entries;
    }

    private static class PendingItem {
        String relPath; byte[] data; int bigIndex = -1; int addId = -1;
        PendingItem(String p, byte[] d) { relPath = p; data = d; }
        PendingItem(String p, int idx) { relPath = p; bigIndex = idx; }
        static PendingItem added(String p, int id) { PendingItem it = new PendingItem(p, -1); it.addId = id; return it; }
    }

    /** A picked file: id is its index in addedFiles, the bytes stay in the source document. */
    private static final class AddedFile {
        final int id; final Uri uri; final String name; final long size;
        AddedFile(int id, Uri uri, String name, long size) { this.id = id; this.uri = uri; this.name = name; this.size = size; }
    }

    /** Writes a stream into a file. Lets the staging code work for archive entries and added files alike. */
    private interface StreamWriter { void write(OutputStream out) throws Exception; }

    /** Closes the ParcelFileDescriptor that owns the stream's file descriptor. */
    private static final class PfdInputStream extends FilterInputStream {
        private final ParcelFileDescriptor pfd;
        PfdInputStream(InputStream in, ParcelFileDescriptor pfd) { super(in); this.pfd = pfd; }
        @Override public void close() throws IOException {
            try { super.close(); } finally {
                try { pfd.close(); } catch (IOException ignored) { }
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        webView.addJavascriptInterface(new Bridge(), "Android");
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { result.confirm(); }
                    })
                    .setOnCancelListener(new DialogInterface.OnCancelListener() {
                        @Override public void onCancel(DialogInterface d) { result.confirm(); }
                    })
                    .setCancelable(false)
                    .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, final JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { result.confirm(); }
                    })
                    .setNegativeButton(android.R.string.cancel, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { result.cancel(); }
                    })
                    .setOnCancelListener(new DialogInterface.OnCancelListener() {
                        @Override public void onCancel(DialogInterface d) { result.cancel(); }
                    })
                    .setCancelable(false)
                    .show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, final JsPromptResult result) {
                final EditText input = new EditText(MainActivity.this);
                input.setInputType(InputType.TYPE_CLASS_TEXT);
                if (defaultValue != null) { input.setText(defaultValue); input.setSelection(defaultValue.length()); }
                FrameLayout container = new FrameLayout(MainActivity.this);
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
                int pad = (int) (20 * getResources().getDisplayMetrics().density);
                lp.setMargins(pad, pad / 2, pad, 0);
                input.setLayoutParams(lp);
                container.addView(input);
                new AlertDialog.Builder(MainActivity.this)
                    .setMessage(message)
                    .setView(container)
                    .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { result.confirm(input.getText().toString()); }
                    })
                    .setNegativeButton(android.R.string.cancel, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { result.cancel(); }
                    })
                    .setOnCancelListener(new DialogInterface.OnCancelListener() {
                        @Override public void onCancel(DialogInterface d) { result.cancel(); }
                    })
                    .setCancelable(false)
                    .show();
                return true;
            }
        });
        setContentView(webView);
        webView.setWebViewClient(new android.webkit.WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageReady = true;
                handleViewIntent(getIntent());
            }
        });
        webView.loadUrl("file:///android_asset/big_archive_tool.html");
    }

    private void run(final String js) {
        runOnUiThread(new Runnable() { @Override public void run() { webView.evaluateJavascript(js, null); } });
    }

    private static String jsString(String s) {
        if (s == null) s = "";
        StringBuilder b = new StringBuilder("'");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '\'') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("\\r");
            else b.append(c);
        }
        b.append('\'');
        return b.toString();
    }

    private static String jsonStr(String s) {
        if (s == null) s = "";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c < 0x20) continue;
            else b.append(c);
        }
        b.append('"');
        return b.toString();
    }

    private byte[] readAll(Uri uri) throws Exception {
        ContentResolver cr = getContentResolver();
        InputStream in = cr.openInputStream(uri);
        if (in == null) throw new Exception("openInputStream returned null");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    private void writeAll(Uri uri, byte[] data) throws Exception {
        ContentResolver cr = getContentResolver();
        OutputStream out = cr.openOutputStream(uri, "wt");
        if (out == null) throw new Exception("openOutputStream returned null");
        out.write(data);
        out.flush();
        out.close();
    }

    private String nameFromUri(Uri uri) {
        String name = uri.getLastPathSegment();
        try {
            Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx);
                c.close();
            }
        } catch (Exception ignored) { }
        return name != null ? name : "file";
    }

    private void recurseAdd(Uri treeUri, String docId, String relPath, List<AddedFile> out, int[] guard) throws Exception {
        if (guard[0] > MAX_FOLDER_ENTRIES) return;
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        Cursor c = getContentResolver().query(childrenUri, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        }, null, null, null);
        if (c == null) return;
        while (c.moveToNext()) {
            String childId = c.getString(0);
            String childName = c.getString(1);
            String mime = c.getString(2);
            String childRel = relPath.isEmpty() ? childName : relPath + "/" + childName;
            if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                guard[0]++;
                recurseAdd(treeUri, childId, childRel, out, guard);
            } else {
                Uri fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId);
                try {
                    out.add(registerAdded(fileUri, childRel));
                    guard[0]++;
                    if (out.size() % 50 == 0) run("window.onAddProgress&&window.onAddProgress(" + out.size() + ",0)");
                } catch (Throwable e) {
                    guard[1]++;   // skipped: counted and reported to the user
                    saveLogException("ADD SKIPPED " + childRel, e);
                }
            }
            if (guard[0] > MAX_FOLDER_ENTRIES) break;
        }
        c.close();
    }

    private String findOrCreateDir(Uri treeUri, String parentDocId, String name) throws Exception {
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        Cursor c = getContentResolver().query(childrenUri, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        }, null, null, null);
        if (c != null) {
            while (c.moveToNext()) {
                if (name.equals(c.getString(1)) && DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2))) {
                    String id = c.getString(0); c.close(); return id;
                }
            }
            c.close();
        }
        Uri created = DocumentsContract.createDocument(getContentResolver(),
                DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId),
                DocumentsContract.Document.MIME_TYPE_DIR, name);
        return DocumentsContract.getDocumentId(created);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE_PERMISSION) {
            boolean ok = grantResults.length > 0
                    && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            run("window.onFileAccessChanged&&window.onFileAccessChanged(" + ok + ")");
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (pageReady) handleViewIntent(intent);
    }

    private static int readU32BE(byte[] h, int p) {
        return ((h[p] & 255) << 24) | ((h[p + 1] & 255) << 16) | ((h[p + 2] & 255) << 8) | (h[p + 3] & 255);
    }

    private static int readU32LE(byte[] h, int p) {
        return (h[p] & 255) | ((h[p + 1] & 255) << 8) | ((h[p + 2] & 255) << 16) | ((h[p + 3] & 255) << 24);
    }

    private static void putU32BE(byte[] b, int p, long v) {
        b[p] = (byte) (v >>> 24); b[p + 1] = (byte) (v >>> 16); b[p + 2] = (byte) (v >>> 8); b[p + 3] = (byte) v;
    }

    private static void putU32LE(byte[] b, int p, long v) {
        b[p] = (byte) v; b[p + 1] = (byte) (v >>> 8); b[p + 2] = (byte) (v >>> 16); b[p + 3] = (byte) (v >>> 24);
    }

    private static byte[] readExactly(InputStream in, int len) throws IOException {
        byte[] b = new byte[len];
        int p = 0;
        while (p < len) {
            int n = in.read(b, p, len - p);
            if (n < 0) throw new IOException("Неожиданный конец файла");
            p += n;
        }
        return b;
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        long left = n;
        while (left > 0) {
            long k = in.skip(left);
            if (k > 0) { left -= k; continue; }
            if (in.read() < 0) throw new IOException("Не удалось перейти к данным BIG");
            left--;
        }
    }

    /** Parses the BIGF/BIG4 header and index. Pure: touches no fields, so it is safe on any thread. */
    private static ParsedIndex parseBigIndex(InputStream raw, long sizeHint) throws IOException {
        BufferedInputStream in = new BufferedInputStream(raw, 64 * 1024);
        byte[] h = readExactly(in, 16);
        String magic = new String(h, 0, 4, "US-ASCII");
        if (!"BIGF".equals(magic) && !"BIG4".equals(magic)) throw new IOException("Это не BIGF/BIG4 архив");
        // Archive size is little-endian; count and index offset are big-endian.
        long headerTotal = readU32LE(h, 4) & 0xffffffffL;
        long count = readU32BE(h, 8) & 0xffffffffL;
        long dataStart = readU32BE(h, 12) & 0xffffffffL;
        long total = sizeHint > 0 ? sizeHint : headerTotal;
        if (count > 200000 || dataStart < 16 || dataStart > total) throw new IOException("Повреждённый индекс BIG");

        List<BigEntry> list = new ArrayList<>();
        long pos = 16;
        for (long i = 0; i < count; i++) {
            byte[] eh = readExactly(in, 8);
            long off = readU32BE(eh, 0) & 0xffffffffL;
            long len = readU32BE(eh, 4) & 0xffffffffL;
            ByteArrayOutputStream nb = new ByteArrayOutputStream();
            int c;
            while ((c = in.read()) > 0) {
                nb.write(c);
                if (nb.size() > 4096) throw new IOException("Слишком длинное имя файла в BIG");
            }
            if (c < 0) throw new IOException("Повреждённое имя файла");
            String name = new String(nb.toByteArray(), "UTF-8").replace('\\', '/');
            if (name.isEmpty()) throw new IOException("Пустое имя файла в BIG");
            if (off < 0 || len < 0 || off > total || len > total - off) {
                throw new IOException("Данные файла выходят за пределы архива: " + name);
            }
            list.add(new BigEntry(name, off, len));
            pos += 8 + nb.size() + 1;
        }
        ParsedIndex p = new ParsedIndex();
        p.magic = magic;
        p.total = total;
        p.dataStart = dataStart;
        p.indexEnd = pos;
        p.entries = list;
        return p;
    }

    private long queryUriSize(Uri uri) {
        try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
            return pfd == null ? -1 : pfd.getStatSize();
        } catch (Throwable e) {
            return -1;
        }
    }

    private ParsedIndex readIndexFromUri(Uri uri) throws IOException {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("Не удалось открыть BIG");
        try {
            return parseBigIndex(in, queryUriSize(uri));
        } finally {
            in.close();
        }
    }

    /** Opens an archive and makes it the current one. Call on the background thread. */
    private List<BigEntry> readBigIndex(Uri uri) throws IOException {
        ParsedIndex p = readIndexFromUri(uri);
        currentBigIndex = p.entries;
        currentBigMagic = p.magic;
        currentBigTotal = p.total;
        currentBigDataStart = p.dataStart;
        return p.entries;
    }

    private String bigIndexJson(List<BigEntry> list) {
        StringBuilder j = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) j.append(',');
            BigEntry e = list.get(i);
            j.append("{\"name\":").append(jsonStr(e.name)).append(",\"offset\":").append(e.offset)
             .append(",\"size\":").append(e.size).append(",\"index\":").append(i).append('}');
        }
        return j.append(']').toString();
    }

    private Source currentSource() {
        return new Source(currentBigUri, currentBigIndex, currentBigMagic);
    }

    /** All-files access on Android 11+, read permission on older versions. */
    private boolean hasAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void takePermission(Uri uri, boolean readWrite) {
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                | (readWrite ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
        try { getContentResolver().takePersistableUriPermission(uri, flags); } catch (Exception ignored) { }
    }

    /**
     * Opens a stream positioned at {@code offset}. Seekable files use the channel directly.
     * Non-seekable providers are reopened and skipped forward instead.
     */
    private InputStream openBigRange(Uri sourceUri, long offset) throws IOException {
        ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(sourceUri, "r");
        if (pfd == null) throw new IOException("Не удалось открыть исходный BIG");
        FileInputStream fis = new FileInputStream(pfd.getFileDescriptor());
        try {
            fis.getChannel().position(offset);
            return new PfdInputStream(fis, pfd);
        } catch (IOException seekFail) {
            try { fis.close(); } catch (IOException ignored) { }
            try { pfd.close(); } catch (IOException ignored) { }
            ParcelFileDescriptor pfd2 = getContentResolver().openFileDescriptor(sourceUri, "r");
            if (pfd2 == null) throw new IOException("Не удалось открыть исходный BIG");
            InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd2);
            try {
                skipFully(in, offset);
            } catch (IOException e) {
                in.close();
                throw e;
            }
            return in;
        }
    }

    /** Reads one bounded chunk of an entry. The result never exceeds CHUNK_MAX bytes. */
    private byte[] readEntryRange(Source src, int index, int offset, int length) throws IOException {
        if (src.uri == null) throw new IOException("Архив не открыт");
        if (index < 0 || index >= src.index.size()) throw new IOException("Неверный индекс BIG");
        if (offset < 0 || length < 0 || length > CHUNK_MAX) throw new IOException("Неверный диапазон чтения");
        BigEntry e = src.index.get(index);
        if ((long) offset > e.size || (long) length > e.size - offset) throw new IOException("Диапазон выходит за пределы файла");
        InputStream in = openBigRange(src.uri, e.offset + offset);
        try {
            return readExactly(in, length);
        } finally {
            in.close();
        }
    }

    /** Streams one whole entry to {@code out} in COPY_BUF blocks. */
    private void copyBigEntry(OutputStream out, Source src, int index) throws IOException {
        if (index < 0 || index >= src.index.size()) throw new IOException("Неверный индекс BIG");
        BigEntry e = src.index.get(index);
        InputStream in = openBigRange(src.uri, e.offset);
        try {
            byte[] buf = new byte[COPY_BUF];
            long left = e.size;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) throw new IOException("Неожиданный конец BIG: " + e.name);
                out.write(buf, 0, n);
                left -= n;
            }
        } finally {
            in.close();
        }
    }

    private byte[] b64(String s) { return Base64.decode(s, Base64.DEFAULT); }

    /** True only when the manifest describes the archive exactly as it is on disk. */
    private boolean manifestMatchesOriginal(org.json.JSONArray arr, Source src) throws org.json.JSONException {
        if (src.uri == null || arr.length() != src.index.size()) return false;
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.getJSONObject(i);
            if (o.optBoolean("modified", false)) return false;
            if (o.optInt("index", -1) != i) return false;
            BigEntry old = src.index.get(i);
            if (!old.name.equals(o.getString("name"))) return false;
            if (old.size != o.getLong("size")) return false;
        }
        return true;
    }

    private static CheckedOutputStream newCrcOut(File f) throws IOException {
        return new CheckedOutputStream(new BufferedOutputStream(new FileOutputStream(f), COPY_BUF), new CRC32());
    }

    /** Copies a SAF document into a private file. Returns the CRC32 of the bytes written. */
    private long copyUriToFile(Uri sourceUri, File dst) throws IOException {
        InputStream in = getContentResolver().openInputStream(sourceUri);
        if (in == null) throw new IOException("Не удалось открыть исходный BIG");
        CheckedOutputStream out = newCrcOut(dst);
        try {
            byte[] buf = new byte[COPY_BUF];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            out.flush();
        } finally {
            out.close();
            in.close();
        }
        return out.getChecksum().getValue();
    }

    /** Streams a private file out to a SAF destination. Truncation happens when the stream opens. */
    private void copyFileToUri(File src, Uri outUri) throws IOException {
        OutputStream dest = getContentResolver().openOutputStream(outUri, "wt");
        if (dest == null) throw new IOException("Не удалось открыть файл для записи");
        try {
            InputStream in = new BufferedInputStream(new FileInputStream(src), COPY_BUF);
            try {
                byte[] buf = new byte[COPY_BUF];
                int n;
                while ((n = in.read(buf)) != -1) dest.write(buf, 0, n);
            } finally {
                in.close();
            }
            dest.flush();
        } finally {
            dest.close();
        }
    }

    private static long crcOfFile(File f) throws IOException {
        CRC32 crc = new CRC32();
        InputStream in = new BufferedInputStream(new FileInputStream(f), COPY_BUF);
        try {
            byte[] buf = new byte[COPY_BUF];
            int n;
            while ((n = in.read(buf)) != -1) crc.update(buf, 0, n);
        } finally {
            in.close();
        }
        return crc.getValue();
    }

    /** Returns {length, crc32} of a SAF document, read back in full. */
    private long[] lengthAndCrcOfUri(Uri uri) throws IOException {
        CRC32 crc = new CRC32();
        long n = 0;
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("Не удалось открыть файл для проверки");
        try {
            byte[] buf = new byte[COPY_BUF];
            int r;
            while ((r = in.read(buf)) != -1) {
                crc.update(buf, 0, r);
                n += r;
            }
        } finally {
            in.close();
        }
        return new long[] { n, crc.getValue() };
    }

    /** Checks the staged archive: header, index, names, sizes, layout (rebuilt only), and CRC32. */
    private void verifyStagedFile(File f, org.json.JSONArray arr, boolean rebuilt, long expectedCrc) throws Exception {
        long len = f.length();
        ParsedIndex p;
        InputStream in = new FileInputStream(f);
        try {
            p = parseBigIndex(in, len);
        } finally {
            in.close();
        }
        if (p.total != len) throw new IOException("Размер файла не совпадает с заголовком BIG");
        if (p.entries.size() != arr.length()) {
            throw new IOException("Число записей не совпадает: " + p.entries.size() + " из " + arr.length());
        }
        if (rebuilt && p.indexEnd != p.dataStart) throw new IOException("Неверная граница индекса BIG");
        long pos = p.dataStart;
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.getJSONObject(i);
            BigEntry e = p.entries.get(i);
            if (!e.name.equals(o.getString("name"))) throw new IOException("Имя записи " + i + " не совпадает");
            if (e.size != o.getLong("size")) throw new IOException("Размер записи не совпадает: " + e.name);
            if (rebuilt) {
                if (e.offset != pos) throw new IOException("Нарушена раскладка данных: " + e.name);
                pos += e.size;
            }
        }
        if (rebuilt && pos != len) throw new IOException("Лишние байты в конце архива");
        if (crcOfFile(f) != expectedCrc) {
            throw new IOException("Контрольная сумма не совпадает: данные повреждены при записи на диск");
        }
    }

    /** Checks the exported archive by reading it back: length, CRC32, then the index. */
    private ParsedIndex verifyDestination(Uri dest, long expectedLen, long expectedCrc) throws IOException {
        long[] got = lengthAndCrcOfUri(dest);
        if (got[0] != expectedLen) throw new IOException("Записано " + got[0] + " байт из " + expectedLen);
        if (got[1] != expectedCrc) throw new IOException("Контрольная сумма записанного файла не совпадает");
        return readIndexFromUri(dest);
    }

    /**
     * Builds a new archive into {@code tmp}, streaming unchanged entries from the source.
     * Returns the CRC32 of everything written.
     */
    private long buildBigTemp(File tmp, org.json.JSONArray arr, Source src) throws Exception {
        int count = arr.length();
        saveLog("BUILD START | entries=" + count + " | source=" + src.uri);
        byte[][] names = new byte[count][];
        long[] sizes = new long[count];
        long idx = 16;
        for (int i = 0; i < count; i++) {
            org.json.JSONObject o = arr.getJSONObject(i);
            names[i] = o.getString("name").replace('/', '\\').getBytes("UTF-8");
            sizes[i] = o.getLong("size");
            if (sizes[i] < 0 || sizes[i] > 0xffffffffL) throw new IOException("Недопустимый размер: " + o.getString("name"));
            idx += 8 + names[i].length + 1;
        }
        if (idx > 0xffffffffL) throw new IOException("Индекс BIG больше 4 ГБ");

        long total = idx;
        long[] offsets = new long[count];
        for (int i = 0; i < count; i++) {
            offsets[i] = total;
            total += sizes[i];
            if (total > 0xffffffffL) throw new IOException("BIG больше 4 ГБ не поддерживается форматом BIG");
        }

        CheckedOutputStream out = newCrcOut(tmp);
        try {
            byte[] h = new byte[16];
            String magic = (src.magic == null || src.magic.length() != 4) ? "BIGF" : src.magic;
            System.arraycopy(magic.getBytes("US-ASCII"), 0, h, 0, 4);
            putU32LE(h, 4, total);
            putU32BE(h, 8, count);
            putU32BE(h, 12, idx);
            out.write(h);

            for (int i = 0; i < count; i++) {
                putU32BE(h, 0, offsets[i]);
                putU32BE(h, 4, sizes[i]);
                out.write(h, 0, 8);
                out.write(names[i]);
                out.write(0);
            }

            long lastAt = 0;
            for (int i = 0; i < count; i++) {
                org.json.JSONObject o = arr.getJSONObject(i);
                boolean modified = o.optBoolean("modified", false);
                int oldIndex = o.optInt("index", -1);
                long now = System.currentTimeMillis();
                if (now - lastAt > 150 || i == count - 1) {
                    lastAt = now;
                    run("window.onSaveProgress&&window.onSaveProgress(" + (i + 1) + "," + count + ")");
                }
                if (o.has("addId")) {
                    AddedFile af = addedById(o.getInt("addId"));
                    if (af.size != sizes[i]) throw new IOException("Размер файла изменился: " + o.getString("name"));
                    copyAddedFile(out, af);
                } else if (modified || oldIndex < 0 || src.uri == null) {
                    byte[] d = b64(o.optString("b64", ""));
                    if (d.length != sizes[i]) {
                        throw new IOException("Размер изменённого файла не совпадает: " + o.getString("name")
                                + " (ожидалось " + sizes[i] + ", получено " + d.length + ")");
                    }
                    out.write(d);
                } else {
                    if (oldIndex >= src.index.size() || src.index.get(oldIndex).size != sizes[i]) {
                        throw new IOException("Запись исходного архива изменилась: " + o.getString("name"));
                    }
                    copyBigEntry(out, src, oldIndex);
                }
            }
            out.flush();
        } finally {
            out.close();
        }
        return out.getChecksum().getValue();
    }

    private static long estimateSize(org.json.JSONArray arr) throws org.json.JSONException {
        long n = 16;
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.getJSONObject(i);
            n += 9 + o.getString("name").length() * 2L + o.getLong("size");
        }
        return n;
    }

    /** Removes interrupted partial files and old verified copies from staging. */
    private void pruneStaging(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        long now = System.currentTimeMillis();
        for (File f : files) {
            if (f.getName().endsWith(".big.tmp") || now - f.lastModified() > STAGE_KEEP_MS) f.delete();
        }
    }

    /** Full save pipeline: build in staging -> verify -> publish -> export -> verify export -> finish. */
    private void startSave(final Source src, final org.json.JSONArray arr, final Uri outUri, final String okMessage) {
        ioPool.execute(() -> {
            File tmp = null;
            File ready = null;
            try {
                saveLog("SAVE START | destination=" + outUri + " | source=" + src.uri + " | entries=" + arr.length());
                File stageDir = new File(getFilesDir(), STAGE_DIR);
                if (!stageDir.isDirectory() && !stageDir.mkdirs()) throw new IOException("Не удалось создать временную папку");
                pruneStaging(stageDir);
                long need = estimateSize(arr) + SPACE_RESERVE;
                if (stageDir.getUsableSpace() < need) {
                    throw new IOException("Недостаточно места во внутренней памяти: нужно около " + (need / 1048576) + " МБ");
                }
                String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS", java.util.Locale.US)
                        .format(new java.util.Date());
                tmp = new File(stageDir, "save-" + stamp + ".big.tmp");
                ready = new File(stageDir, "save-" + stamp + ".big");

                boolean copyMode = manifestMatchesOriginal(arr, src);
                long crc;
                if (copyMode) {
                    saveLog("SAVE MODE | unchanged archive -> byte-for-byte copy");
                    crc = copyUriToFile(src.uri, tmp);
                } else {
                    saveLog("SAVE MODE | rebuild BIG");
                    crc = buildBigTemp(tmp, arr, src);
                }
                verifyStagedFile(tmp, arr, !copyMode, crc);
                saveLog("STAGE VERIFIED | bytes=" + tmp.length());
                if (!tmp.renameTo(ready)) throw new IOException("Не удалось подготовить файл для записи");
                tmp = null;

                long len = ready.length();
                run("window.toast&&window.toast('Запись в выбранное место...')");
                copyFileToUri(ready, outUri);
                ParsedIndex p = verifyDestination(outUri, len, crc);
                saveLog("DESTINATION VERIFIED | bytes=" + len);
                ready.delete();

                // The saved file is now the open archive. Its index must match its new layout.
                currentBigUri = outUri;
                currentBigIndex = p.entries;
                currentBigMagic = p.magic;
                currentBigTotal = p.total;
                currentBigDataStart = p.dataStart;
                run("window.onSaveResult&&window.onSaveResult(true," + jsString(okMessage) + ")");
                run("window.onBigSaved&&window.onBigSaved(" + bigIndexJson(p.entries) + "," + jsString(nameFromUri(outUri)) + ")");
                saveLog("SAVE COMPLETE");
            } catch (Throwable e) {
                saveLogException("SAVE FAILED", e);
                StringBuilder msg = new StringBuilder("Ошибка сохранения: ").append(errorText(e));
                if (ready != null && ready.exists()) {
                    msg.append("\nПроверенная копия сохранена здесь: ").append(ready.getAbsolutePath());
                    msg.append("\nЕсли исходный файл повреждён, эту копию можно вручную вернуть на место.");
                }
                String tail = readSaveLogTail(600);
                if (tail.length() > 0) msg.append("\n\n").append(tail);
                run("window.onSaveResult&&window.onSaveResult(false," + jsString(msg.toString()) + ")");
            } finally {
                if (tmp != null && tmp.exists()) tmp.delete();
            }
        });
    }

    /** Single entry: stage in cache, verify, export. Never holds the entry in RAM as a whole. */
    private void startEntryExport(final Uri outUri, final Source src, final int index) {
        ioPool.execute(() -> {
            try {
                if (src == null || src.uri == null) throw new IOException("Архив не открыт");
                copyEntryViaCache(outUri, src, index);
                run("window.onExtractResult&&window.onExtractResult(true,"
                        + jsString("Извлечено: " + nameFromUri(outUri)) + ")");
            } catch (Throwable e) {
                saveLogException("EXTRACT ENTRY FAILED", e);
                run("window.onExtractResult&&window.onExtractResult(false,"
                        + jsString("Ошибка извлечения: " + errorText(e)) + ")");
            }
        });
    }

    private void startExtractAll(final Uri treeUri, final List<PendingItem> items, final Source src) {
        ioPool.execute(() -> {
            int written = 0;
            int total = items.size();
            long lastAt = 0;
            try {
                String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
                for (int i = 0; i < total; i++) {
                    PendingItem it = items.get(i);
                    String[] parts = it.relPath.replace('\\', '/').split("/");
                    String parentDocId = rootDocId;
                    for (int p = 0; p < parts.length - 1; p++) {
                        parentDocId = findOrCreateDir(treeUri, parentDocId, parts[p]);
                    }
                    if (parts[parts.length - 1].equals(".folder")) {
                        // Empty folder marker: the directories above are created; no file is written.
                        continue;
                    }
                    Uri fileUri = DocumentsContract.createDocument(getContentResolver(),
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId),
                            "application/octet-stream", parts[parts.length - 1]);
                    if (fileUri == null) throw new IOException("Не удалось создать файл: " + it.relPath);
                    if (it.addId >= 0) {
                        final AddedFile af = addedById(it.addId);
                        exportViaCache(fileUri, af.size, af.name, os -> copyAddedFile(os, af));
                    } else if (it.data != null) {
                        writeAll(fileUri, it.data);
                    } else {
                        if (src.uri == null || it.bigIndex < 0 || it.bigIndex >= src.index.size()) {
                            throw new IOException("Неверный индекс BIG: " + it.relPath);
                        }
                        copyEntryViaCache(fileUri, src, it.bigIndex);
                    }
                    written++;
                    long now = System.currentTimeMillis();
                    if (now - lastAt > 150 || i == total - 1) {
                        lastAt = now;
                        run("window.onExtractProgress&&window.onExtractProgress(" + (i + 1) + "," + total + ")");
                    }
                }
                run("window.onExtractAllResult&&window.onExtractAllResult(true,"
                        + jsString("Извлечено файлов: " + written) + ")");
            } catch (Throwable e) {
                saveLogException("EXTRACT ALL FAILED", e);
                String tail = readSaveLogTail(600);
                String msg = "Ошибка извлечения (готово " + written + " из " + total + "): " + errorText(e)
                        + (tail.isEmpty() ? "" : "\n\n" + tail);
                run("window.onExtractAllResult&&window.onExtractAllResult(false," + jsString(msg) + ")");
            }
        });
    }

    /** Runs a short I/O task on the background thread. Errors are reported as a toast. */
    private void background(final String what, final IoTask task) {
        ioPool.execute(() -> {
            try {
                task.go();
            } catch (Throwable e) {
                saveLogException(what + " FAILED", e);
                run("window.gmeHideProgress&&window.gmeHideProgress()");
                run("window.toast&&window.toast(" + jsString("Ошибка: " + errorText(e)) + ")");
            }
        });
    }

    /** Handles the app being opened via "Open with..." on a .big/.csf/.str/.ini file. */
    private void handleViewIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return;
        final Uri uri = intent.getData();
        if (uri == null) return;
        background("OPEN", () -> {
            String name = nameFromUri(uri);
            String lower = name.toLowerCase();
            if (lower.endsWith(".big")) {
                takePermission(uri, true);
                List<BigEntry> ix = readBigIndex(uri);
                currentBigUri = uri;
                run("window.onBigIndexOpened&&window.onBigIndexOpened(" + bigIndexJson(ix) + "," + jsString(name) + ")");
            } else if (lower.endsWith(".csf") || lower.endsWith(".str")) {
                takePermission(uri, true);
                String b64 = Base64.encodeToString(readAll(uri), Base64.NO_WRAP);
                currentTextUri = uri;
                run("window.onTextOpened&&window.onTextOpened('" + b64 + "'," + jsString(name) + ",'csfstr')");
            } else if (lower.endsWith(".ini")) {
                takePermission(uri, true);
                String b64 = Base64.encodeToString(readAll(uri), Base64.NO_WRAP);
                currentTextUri = uri;
                run("window.onTextOpened&&window.onTextOpened('" + b64 + "'," + jsString(name) + ",'ini')");
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode == RESULT_OK && data == null && requestCode == REQ_ADD_FILES) {
            // Android delivered no file list: a selection that is too large for the system IPC limit
            // (about 1 MB) is dropped silently. Say so instead of doing nothing.
            saveLog("ADD FILES LOST | system returned RESULT_OK without data");
            run("window.gmeHideProgress&&window.gmeHideProgress()");
            run("window.toast&&window.toast(" + jsString("Система не передала список файлов. Слишком много файлов выбрано сразу: добавьте их папкой или пачками по 200.") + ")");
            return;
        }
        if (resultCode != RESULT_OK || data == null) {
            if (requestCode == REQ_CREATE_BIG) {
                pendingBigManifest = null;
                pendingBigSource = null;
                pendingSaveBytes = null;
            }
            if (requestCode == REQ_EXTRACT_ONE) {
                pendingExtractAddId = -1;
                pendingExtractIndex = -1;
                pendingExtractSource = null;
                pendingSaveBytes = null;
            }
            if (requestCode == REQ_CREATE_BIG || requestCode == REQ_CREATE_TEXT || requestCode == REQ_EXTRACT_ONE) {
                run("window.onSaveResult&&window.onSaveResult(false,'Отменено')");
            }
            return;
        }
        try {
            switch (requestCode) {
                case REQ_OPEN_BIG: {
                    final Uri uri = data.getData();
                    takePermission(uri, true);
                    background("OPEN BIG", () -> {
                        List<BigEntry> ix = readBigIndex(uri);
                        currentBigUri = uri;
                        run("window.onBigIndexOpened&&window.onBigIndexOpened(" + bigIndexJson(ix) + ","
                                + jsString(nameFromUri(uri)) + ")");
                    });
                    break;
                }
                case REQ_CREATE_BIG: {
                    final Uri uri = data.getData();
                    takePermission(uri, true);
                    if (pendingBigManifest != null) {
                        final Source src = pendingBigSource;
                        final org.json.JSONArray arr = new org.json.JSONArray(pendingBigManifest);
                        pendingBigManifest = null;
                        pendingBigSource = null;
                        startSave(src, arr, uri, "BIG сохранён: " + nameFromUri(uri));
                    } else {
                        final byte[] bytes = pendingSaveBytes;
                        pendingSaveBytes = null;
                        background("SAVE AS", () -> {
                            if (bytes == null) throw new IOException("Нет данных для сохранения");
                            writeAll(uri, bytes);
                            run("window.onSaveResult&&window.onSaveResult(true,'Сохранено')");
                        });
                    }
                    break;
                }
                case REQ_OPEN_TEXT: {
                    final Uri uri = data.getData();
                    takePermission(uri, true);
                    final String kind = pendingTextKind;
                    background("OPEN TEXT", () -> {
                        String b64 = Base64.encodeToString(readAll(uri), Base64.NO_WRAP);
                        currentTextUri = uri;
                        run("window.onTextOpened&&window.onTextOpened('" + b64 + "',"
                                + jsString(nameFromUri(uri)) + "," + jsString(kind) + ")");
                    });
                    break;
                }
                case REQ_CREATE_TEXT: {
                    final Uri uri = data.getData();
                    takePermission(uri, true);
                    final byte[] bytes = pendingSaveBytes;
                    pendingSaveBytes = null;
                    background("SAVE TEXT", () -> {
                        if (bytes == null) throw new IOException("Нет данных для сохранения");
                        writeAll(uri, bytes);
                        currentTextUri = uri;
                        run("window.onTextSaveResult&&window.onTextSaveResult(true,"
                                + jsString("Сохранено: " + nameFromUri(uri)) + ")");
                    });
                    break;
                }
                case REQ_ADD_FILES: {
                    background("ADD FILES", () -> {
                        List<Uri> uris = new ArrayList<>();
                        if (data.getClipData() != null) {
                            int n = data.getClipData().getItemCount();
                            for (int i = 0; i < n; i++) uris.add(data.getClipData().getItemAt(i).getUri());
                        } else if (data.getData() != null) {
                            uris.add(data.getData());
                        }
                        saveLog("ADD FILES RECEIVED | count=" + uris.size());
                        if (uris.isEmpty()) {
                            run("window.onFilesAdded&&window.onFilesAdded([],0)");
                            return;
                        }
                        run("window.onAddStart&&window.onAddStart(" + uris.size() + ")");
                        List<AddedFile> out = new ArrayList<>();
                        int skipped = 0;
                        long lastAt = 0;
                        for (int i = 0; i < uris.size(); i++) {
                            Uri u = uris.get(i);
                            try {
                                takePermission(u, false);
                                out.add(registerAdded(u, nameFromUri(u)));
                            } catch (Throwable e) {
                                skipped++;
                                saveLogException("ADD SKIPPED " + u, e);
                            }
                            long now = System.currentTimeMillis();
                            if (now - lastAt > 150 || i == uris.size() - 1) {
                                lastAt = now;
                                run("window.onAddProgress&&window.onAddProgress(" + (i + 1) + "," + uris.size() + ")");
                            }
                        }
                        saveLog("ADD FILES DONE | added=" + out.size() + " skipped=" + skipped);
                        run("window.onFilesAdded&&window.onFilesAdded(" + addedJson(out) + "," + skipped + ")");
                    });
                    break;
                }
                case REQ_ADD_FOLDER: {
                    final Uri treeUri = data.getData();
                    takePermission(treeUri, false);
                    background("ADD FOLDER", () -> {
                        saveLog("ADD FOLDER RECEIVED | " + treeUri);
                        run("window.onAddStart&&window.onAddStart(0)");
                        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
                        List<AddedFile> out = new ArrayList<>();
                        int[] guard = new int[]{0, 0};   // [0] entries seen, [1] skipped
                        recurseAdd(treeUri, rootDocId, "", out, guard);
                        saveLog("ADD FOLDER DONE | added=" + out.size() + " skipped=" + guard[1] + " seen=" + guard[0]);
                        run("window.onFolderAdded&&window.onFolderAdded(" + addedJson(out) + "," + guard[1] + ")");
                    });
                    break;
                }
                case REQ_EXTRACT_ONE: {
                    final Uri uri = data.getData();
                    takePermission(uri, true);
                    if (pendingExtractAddId >= 0) {
                        final int addId = pendingExtractAddId;
                        pendingExtractAddId = -1;
                        startAddedExport(uri, addId);
                        break;
                    }
                    if (pendingExtractIndex >= 0) {
                        final int entryIndex = pendingExtractIndex;
                        final Source entrySrc = pendingExtractSource;
                        pendingExtractIndex = -1;
                        pendingExtractSource = null;
                        startEntryExport(uri, entrySrc, entryIndex);
                        break;
                    }
                    final byte[] bytes = pendingSaveBytes;
                    pendingSaveBytes = null;
                    background("EXTRACT", () -> {
                        if (bytes == null) throw new IOException("Нет данных для извлечения");
                        writeAll(uri, bytes);
                        run("window.onExtractResult&&window.onExtractResult(true,"
                                + jsString("Извлечено: " + nameFromUri(uri)) + ")");
                    });
                    break;
                }
                case REQ_EXTRACT_ALL_DEST: {
                    final Uri treeUri = data.getData();
                    takePermission(treeUri, true);
                    final List<PendingItem> items = pendingExtractAll;
                    pendingExtractAll = null;
                    if (items == null) {
                        run("window.onExtractAllResult&&window.onExtractAllResult(false,'Нет файлов')");
                        break;
                    }
                    startExtractAll(treeUri, items, currentSource());
                    break;
                }
            }
        } catch (Throwable e) {
            String msg = "Ошибка: " + errorText(e);
            run("window.onSaveResult&&window.onSaveResult(false," + jsString(msg) + ");"
                    + "window.onTextSaveResult&&window.onTextSaveResult(false," + jsString(msg) + ");"
                    + "window.toast&&window.toast(" + jsString(msg) + ")");
        }
    }

    private String addedJson(List<AddedFile> list) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) json.append(',');
            AddedFile f = list.get(i);
            json.append("{\"name\":").append(jsonStr(f.name)).append(",\"size\":").append(f.size)
                .append(",\"addId\":").append(f.id).append('}');
        }
        return json.append(']').toString();
    }

    /** Short, user-facing text for an error. OutOfMemoryError gets an explanation instead of a blank failure. */
    private static String errorText(Throwable e) {
        if (e instanceof OutOfMemoryError) return "Недостаточно памяти. Добавляйте файлы меньшими порциями.";
        return String.valueOf(e.getMessage());
    }

    private long sizeOfUri(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{android.provider.OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) { }
        return queryUriSize(uri);
    }

    /** Registers a picked file by reference. Nothing is read here: the bytes are read when the archive is built. */
    private AddedFile registerAdded(Uri uri, String relPath) throws IOException {
        long size = sizeOfUri(uri);
        if (size < 0) throw new IOException("Не удалось определить размер файла: " + relPath);
        synchronized (addedFiles) {
            AddedFile f = new AddedFile(addedFiles.size(), uri, relPath, size);
            addedFiles.add(f);
            return f;
        }
    }

    private AddedFile addedById(int id) throws IOException {
        synchronized (addedFiles) {
            if (id < 0 || id >= addedFiles.size()) throw new IOException("Неизвестный файл для архива");
            return addedFiles.get(id);
        }
    }

    /** Streams an added file in COPY_BUF blocks. Fails if the file no longer has the size it had when added. */
    private void copyAddedFile(OutputStream out, AddedFile f) throws IOException {
        InputStream in = getContentResolver().openInputStream(f.uri);
        if (in == null) throw new IOException("Не удалось открыть файл: " + f.name);
        try {
            byte[] buf = new byte[COPY_BUF];
            long left = f.size;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) throw new IOException("Файл изменился или стал короче: " + f.name);
                out.write(buf, 0, n);
                left -= n;
            }
        } finally {
            in.close();
        }
    }

    private byte[] readAddedRange(int id, int offset, int length) throws IOException {
        AddedFile f = addedById(id);
        if (offset < 0 || length < 0 || length > CHUNK_MAX || (long) offset > f.size || (long) length > f.size - offset) {
            throw new IOException("Неверный диапазон чтения");
        }
        InputStream in = openBigRange(f.uri, offset);
        try {
            return readExactly(in, length);
        } finally {
            in.close();
        }
    }

    /**
     * Writes a file to staging through the streamed writer, checks the size, then exports it
     * via SAF and reads the result back to verify it. Used for archive entries and added files.
     */
    private void exportViaCache(Uri fileUri, long size, String name, StreamWriter writer) throws Exception {
        File cacheDir = new File(getCacheDir(), "extract");
        if (!cacheDir.isDirectory() && !cacheDir.mkdirs()) throw new IOException("Не удалось создать временную папку");
        if (cacheDir.getUsableSpace() < size + SPACE_RESERVE) {
            throw new IOException("Недостаточно места для файла " + name + " (нужно около " + (size / 1048576) + " МБ)");
        }
        File stage = new File(cacheDir, "entry-" + System.nanoTime() + ".part");
        try {
            OutputStream fos = new BufferedOutputStream(new FileOutputStream(stage), COPY_BUF);
            try {
                writer.write(fos);
            } finally {
                fos.close();
            }
            if (stage.length() != size) throw new IOException("Неполная запись в кэше: " + name);
            long crc = crcOfFile(stage);
            copyFileToUri(stage, fileUri);
            long[] back = lengthAndCrcOfUri(fileUri);
            if (back[0] != size || back[1] != crc) throw new IOException("Файл записан с ошибкой: " + name);
        } finally {
            stage.delete();
        }
    }

    /** Stages one archive entry in the app cache, checks it, then exports it via SAF. */
    private void copyEntryViaCache(Uri fileUri, Source src, int bigIndex) throws Exception {
        BigEntry e = src.index.get(bigIndex);
        exportViaCache(fileUri, e.size, e.name, os -> copyBigEntry(os, src, bigIndex));
    }

    private void startAddedExport(final Uri outUri, final int addId) {
        ioPool.execute(() -> {
            try {
                AddedFile f = addedById(addId);
                exportViaCache(outUri, f.size, f.name, os -> copyAddedFile(os, f));
                run("window.onExtractResult&&window.onExtractResult(true,"
                        + jsString("Извлечено: " + nameFromUri(outUri)) + ")");
            } catch (Throwable e) {
                saveLogException("EXTRACT ADDED FAILED", e);
                run("window.onExtractResult&&window.onExtractResult(false,"
                        + jsString("Ошибка извлечения: " + errorText(e)) + ")");
            }
        });
    }

    public class Bridge {

        @JavascriptInterface
        public String getSaveLogPath() {
            File dir = getExternalFilesDir(null);
            if (dir == null) dir = getFilesDir();
            return new File(dir, "GeneralsModEditor_save.log").getAbsolutePath();
        }

        /** One bounded chunk of an archive entry, base64. "__ERROR__" + base64(message) on failure. */
        @JavascriptInterface
        public String readBigEntryChunk(int index, int offset, int length) {
            try {
                return Base64.encodeToString(readEntryRange(currentSource(), index, offset, length), Base64.NO_WRAP);
            } catch (Throwable e) {
                return "__ERROR__" + Base64.encodeToString(
                        String.valueOf(errorText(e)).getBytes(java.nio.charset.StandardCharsets.UTF_8), Base64.NO_WRAP);
            }
        }

        @JavascriptInterface
        public void saveBigStreaming(String manifestJson, boolean saveAs, String suggestedName) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(manifestJson);
                Source src = currentSource();
                if (saveAs || src.uri == null) {
                    pendingBigManifest = manifestJson;
                    pendingBigSource = src;
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/octet-stream");
                    i.putExtra(Intent.EXTRA_TITLE, suggestedName);
                    startActivityForResult(i, REQ_CREATE_BIG);
                } else {
                    startSave(src, arr, src.uri, "BIG сохранён");
                }
            } catch (Throwable e) {
                run("window.onSaveResult&&window.onSaveResult(false," + jsString("Ошибка сохранения: " + errorText(e)) + ")");
            }
        }

        @JavascriptInterface
        public void openBig() {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(Intent.createChooser(i, "Открыть BIG"), REQ_OPEN_BIG);
        }

        @JavascriptInterface
        public void saveAs(String base64, String suggestedName) {
            pendingSaveBytes = Base64.decode(base64, Base64.DEFAULT);
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/octet-stream");
            i.putExtra(Intent.EXTRA_TITLE, suggestedName);
            startActivityForResult(i, REQ_CREATE_BIG);
        }

        @JavascriptInterface
        public void pickText(String kind) {
            pendingTextKind = kind;
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(Intent.createChooser(i, "Открыть файл"), REQ_OPEN_TEXT);
        }

        @JavascriptInterface
        public void saveText(String base64) {
            final byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
            if (currentTextUri == null) {
                pendingSaveBytes = bytes;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_TITLE, "file.txt");
                startActivityForResult(i, REQ_CREATE_TEXT);
                return;
            }
            final Uri uri = currentTextUri;
            background("SAVE TEXT", () -> {
                writeAll(uri, bytes);
                run("window.onTextSaveResult&&window.onTextSaveResult(true,'Сохранено в исходный файл')");
            });
        }

        @JavascriptInterface
        public void addFiles() {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(Intent.createChooser(i, "Добавить файлы"), REQ_ADD_FILES);
        }

        @JavascriptInterface
        public void addFolder() {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_ADD_FOLDER);
        }

        @JavascriptInterface
        public boolean hasFileAccess() {
            return hasAllFilesAccess();
        }

        /** Opens the system screen for all-files access (Android 11+) or asks for the read permission. */
        @JavascriptInterface
        public void requestFileAccess() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } else {
                    requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_STORAGE_PERMISSION);
                }
            });
        }

        /** Lists one folder for the in-app browser: {"path":..,"items":[{name,path,dir,size}]} or {"error":..}. */
        @JavascriptInterface
        public String listDir(String path) {
            try {
                if (!hasAllFilesAccess()) return "{\"error\":\"no-access\"}";
                File dir = new File(path == null || path.isEmpty() ? "/storage/emulated/0" : path);
                if (!dir.isDirectory()) return "{\"error\":\"not-a-folder\"}";
                File[] list = dir.listFiles();
                if (list == null) return "{\"error\":\"unreadable\"}";
                java.util.Arrays.sort(list, (a, b) -> {
                    if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                    return a.getName().compareToIgnoreCase(b.getName());
                });
                org.json.JSONArray items = new org.json.JSONArray();
                for (File f : list) {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("name", f.getName());
                    o.put("path", f.getAbsolutePath());
                    o.put("dir", f.isDirectory());
                    o.put("size", f.isFile() ? f.length() : 0L);
                    items.put(o);
                }
                return new org.json.JSONObject().put("path", dir.getAbsolutePath()).put("items", items).toString();
            } catch (Throwable e) {
                return "{\"error\":" + jsonStr(errorText(e)) + "}";
            }
        }

        /** Adds files chosen in the in-app browser. Only paths cross the bridge; nothing is read here. */
        @JavascriptInterface
        public void addFilePaths(final String json) {
            background("ADD PATHS", () -> {
                org.json.JSONArray arr = new org.json.JSONArray(json);
                int total = arr.length();
                saveLog("ADD PATHS RECEIVED | count=" + total);
                run("window.onAddStart&&window.onAddStart(" + total + ")");
                List<AddedFile> out = new ArrayList<>();
                int skipped = 0;
                long lastAt = 0;
                for (int i = 0; i < total; i++) {
                    String path = arr.getJSONObject(i).getString("path");
                    try {
                        File f = new File(path);
                        if (!f.isFile() || !f.canRead()) throw new IOException("Не файл или нет доступа: " + path);
                        out.add(registerAdded(Uri.fromFile(f), f.getName()));
                    } catch (Throwable e) {
                        skipped++;
                        saveLogException("ADD SKIPPED " + path, e);
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastAt > 150 || i == total - 1) {
                        lastAt = now;
                        run("window.onAddProgress&&window.onAddProgress(" + (i + 1) + "," + total + ")");
                    }
                }
                saveLog("ADD PATHS DONE | added=" + out.size() + " skipped=" + skipped);
                run("window.onFilesAdded&&window.onFilesAdded(" + addedJson(out) + "," + skipped + ")");
            });
        }

        /** One bounded chunk of an added file, base64. "__ERROR__" + base64(message) on failure. */
        @JavascriptInterface
        public String readAddedChunk(int addId, int offset, int length) {
            try {
                return Base64.encodeToString(readAddedRange(addId, offset, length), Base64.NO_WRAP);
            } catch (Throwable e) {
                return "__ERROR__" + Base64.encodeToString(
                        String.valueOf(errorText(e)).getBytes(java.nio.charset.StandardCharsets.UTF_8), Base64.NO_WRAP);
            }
        }

        /** Added file: streamed from its source to a destination the user picks. */
        @JavascriptInterface
        public void extractAddedById(int addId, String suggestedName) {
            try {
                addedById(addId);
                pendingExtractAddId = addId;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/octet-stream");
                i.putExtra(Intent.EXTRA_TITLE, suggestedName);
                startActivityForResult(i, REQ_EXTRACT_ONE);
            } catch (Throwable e) {
                run("window.onExtractResult&&window.onExtractResult(false," + jsString("Ошибка: " + errorText(e)) + ")");
            }
        }

        /** Single entry from the archive, streamed to a file the user picks. */
        @JavascriptInterface
        public void extractEntryByIndex(int index, String suggestedName) {
            try {
                Source src = currentSource();
                if (src.uri == null || index < 0 || index >= src.index.size()) {
                    throw new IOException("Неверный индекс BIG");
                }
                pendingExtractSource = src;
                pendingExtractIndex = index;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/octet-stream");
                i.putExtra(Intent.EXTRA_TITLE, suggestedName);
                startActivityForResult(i, REQ_EXTRACT_ONE);
            } catch (Throwable e) {
                run("window.onExtractResult&&window.onExtractResult(false," + jsString("Ошибка: " + errorText(e)) + ")");
            }
        }

        @JavascriptInterface
        public void extract(String base64, String suggestedName) {
            pendingSaveBytes = Base64.decode(base64, Base64.DEFAULT);
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/octet-stream");
            i.putExtra(Intent.EXTRA_TITLE, suggestedName);
            startActivityForResult(i, REQ_EXTRACT_ONE);
        }

        /**
         * payloadJson: [{"name":"Data/Foo.ini","b64":"..."}, {"name":"Data/Big.w3d","index":12}, ...]
         * An entry with "b64" is written from memory. An entry with "index" is streamed from the archive.
         */
        @JavascriptInterface
        public void extractAll(String payloadJson) {
            try {
                pendingExtractAll = new ArrayList<>();
                org.json.JSONArray arr = new org.json.JSONArray(payloadJson);
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.getJSONObject(i);
                    String name = o.getString("name");
                    if (o.has("addId")) {
                        pendingExtractAll.add(PendingItem.added(name, o.getInt("addId")));
                    } else if (o.has("b64")) {
                        pendingExtractAll.add(new PendingItem(name, Base64.decode(o.getString("b64"), Base64.DEFAULT)));
                    } else {
                        pendingExtractAll.add(new PendingItem(name, o.optInt("index", -1)));
                    }
                }
                startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_EXTRACT_ALL_DEST);
            } catch (Throwable e) {
                run("window.toast&&window.toast(" + jsString("Ошибка: " + errorText(e)) + ")");
            }
        }
    }
}
