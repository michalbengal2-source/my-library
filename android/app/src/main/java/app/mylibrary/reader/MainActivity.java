package app.mylibrary.reader;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.content.SharedPreferences;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.graphics.Rect;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewFeature;

import com.google.android.play.core.appupdate.AppUpdateManager;
import com.google.android.play.core.appupdate.AppUpdateManagerFactory;
import com.google.android.play.core.appupdate.AppUpdateOptions;
import com.google.android.play.core.install.InstallStateUpdatedListener;
import com.google.android.play.core.install.model.AppUpdateType;
import com.google.android.play.core.install.model.InstallStatus;
import com.google.android.play.core.install.model.UpdateAvailability;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The library app (index.html and its files, in assets/) shown full screen in a web view.
 * The page runs at https://appassets.androidplatform.net/assets/ - an address that exists only inside this app,
 * so its encrypted library stays in the app's own private storage.
 * The "Native" object lets the page do what a web page can't: hide Android's bars, save files and receive shared files.
 */
public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final int PICK = 1, SAVE = 2, FOLDER = 3;
    static final String BACKUP_PREFIX = "My Archive backup";

    WebView web;
    FrameLayout root;
    WindowInsetsControllerCompat bars;
    boolean immersive, loaded;
    ValueCallback<Uri[]> fileCallback;

    /** Files shared to the app, waiting for the page to import them (after the library is unlocked). */
    final List<Uri> shared = new ArrayList<>();
    final List<String> sharedNames = new ArrayList<>();

    /** Files the page is saving: written in pieces to a temporary file, then copied where the user chooses. */
    static class Job { File file; String name, mime; }
    final Map<String, Job> saving = new ConcurrentHashMap<>();
    final ArrayDeque<Job> toSave = new ArrayDeque<>();
    boolean choosing;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#990000"));
        web = new WebView(this) {   // selecting words: "Highlight" is added to the phone's own menu (Copy, Select all...)
            @Override public ActionMode startActionMode(ActionMode.Callback cb, int type) { return super.startActionMode(withHighlight(cb), type); }
            @Override public ActionMode startActionMode(ActionMode.Callback cb) { return super.startActionMode(withHighlight(cb)); }
        };
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        bars = WindowCompat.getInsetsController(getWindow(), root);
        bars.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        bars.setAppearanceLightStatusBars(false);
        bars.setAppearanceLightNavigationBars(false);
        // Keep the page clear of Android's bars, the camera cut-out and the keyboard
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets i = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .addPathHandler("/shared/", this::sharedFile)
                .addPathHandler("/autobackup/", p -> latestBackup())
                .build();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setTextZoom(100);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING))
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(s, false);
        web.addJavascriptInterface(new Bridge(), "Native");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (ActivityNotFoundException ignored) { }
                return true;   // links to other sites (like AO3) open in the browser
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                loaded = true;
            }

            /** Android may stop the page while the app is in the background (to free memory).
             *  Instead of closing with an error, the app simply starts again; the page reopens where you were. */
            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
                root.removeView(web);
                web.destroy();
                recreate();
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                String type = "*/*";
                String[] accept = params.getAcceptTypes();
                if (accept != null && accept.length > 0 && accept[0] != null && accept[0].startsWith("image/")) type = "image/*";
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType(type);
                if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(i, PICK);
                } catch (ActivityNotFoundException e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        // Back: Android 13+ (and required from Android 16) uses a back callback; older phones call onBackPressed
        if (Build.VERSION.SDK_INT >= 33)
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);

        web.loadUrl("https://" + HOST + "/assets/index.html");   // the page itself remembers the screen and spot
        receive(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        receive(intent);
    }

    /** A file shared to the app or opened with it: kept until the page imports it. */
    void receive(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        List<Uri> got = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) got.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) got.addAll(list);
        } else if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            got.add(intent.getData());
        }
        if (got.isEmpty()) return;
        synchronized (shared) {
            for (Uri u : got) { shared.add(u); sharedNames.add(nameOf(u)); }
        }
        intent.setAction(Intent.ACTION_MAIN);   // so it isn't imported again after the screen turns
        if (loaded) web.evaluateJavascript("typeof importShared === 'function' && importShared()", null);
    }

    String nameOf(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) { String n = c.getString(0); if (n != null) return n; }
        } catch (Exception ignored) { }
        String last = u.getLastPathSegment();
        return last != null ? last : "shared file";
    }

    /** Serves shared file number N at https://appassets.androidplatform.net/shared/N */
    WebResourceResponse sharedFile(String path) {
        try {
            Uri u;
            synchronized (shared) { u = shared.get(Integer.parseInt(path)); }
            InputStream in = getContentResolver().openInputStream(u);
            return new WebResourceResponse("application/octet-stream", null, in);
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not found", null, null);
        }
    }

    /* ---------- Automatic backup: a folder on this phone, chosen once (the app gets access to that folder only) ---------- */
    SharedPreferences prefs() { return getSharedPreferences("backup", MODE_PRIVATE); }

    Uri backupTree() {
        String t = prefs().getString("tree", null);
        if (t == null) return null;
        Uri u = Uri.parse(t);
        for (android.content.UriPermission p : getContentResolver().getPersistedUriPermissions())
            if (p.getUri().equals(u) && p.isWritePermission()) return u;
        return null;   // the permission is gone (folder deleted, or a new phone)
    }

    Uri treeDoc(Uri tree) { return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)); }

    String folderName() {
        Uri tree = backupTree();
        if (tree == null) return "";
        try (Cursor c = getContentResolver().query(treeDoc(tree), new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        return "Chosen folder";
    }

    /** The backup files in the folder, newest last (their names hold the date and time). */
    List<String[]> backupFiles(Uri tree) {
        List<String[]> out = new ArrayList<>();
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        try (Cursor c = getContentResolver().query(kids, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            while (c != null && c.moveToNext()) {
                String name = c.getString(1);
                if (name != null && name.startsWith(BACKUP_PREFIX) && name.endsWith(".json")) out.add(new String[]{c.getString(0), name});
            }
        } catch (Exception ignored) { }
        out.sort((a, b) -> a[1].compareTo(b[1]));
        return out;
    }

    /** Serves the newest backup in the folder at /autobackup/latest (used when restoring on a new phone) */
    WebResourceResponse latestBackup() {
        try {
            Uri tree = backupTree();
            List<String[]> files = backupFiles(tree);
            String[] last = files.get(files.size() - 1);
            InputStream in = getContentResolver().openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, last[0]));
            return new WebResourceResponse("application/json", "utf-8", in);
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not found", null, null);
        }
    }

    void writeAutoBackup(Job job) {
        boolean ok = false;
        try {
            Uri tree = backupTree();
            Uri doc = DocumentsContract.createDocument(getContentResolver(), treeDoc(tree), "application/json", job.name);
            try (InputStream in = new FileInputStream(job.file); OutputStream out = getContentResolver().openOutputStream(doc)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            ok = true;
            List<String[]> files = backupFiles(tree);   // keep the 3 newest
            for (int i = 0; i < files.size() - 3; i++)
                DocumentsContract.deleteDocument(getContentResolver(), DocumentsContract.buildDocumentUriUsingTree(tree, files.get(i)[0]));
        } catch (Exception ignored) { }
        job.file.delete();
        final boolean done = ok;
        runOnUiThread(() -> web.evaluateJavascript("window.onAutoBackupDone && onAutoBackupDone(" + done + ")", null));
    }

    void setBarsHidden(boolean on) {
        immersive = on;
        if (on) bars.hide(WindowInsetsCompat.Type.systemBars());
        else bars.show(WindowInsetsCompat.Type.systemBars());
    }

    /** Back inside the app: leaves full screen first (like a second double tap). Inside a fic the page decides
     *  (first Back = start of the fic); otherwise it goes to the previous screen, and closes the app when there's none. */
    void goBack() {
        if (immersive) {
            web.evaluateJavascript("document.body.classList.contains('full') && actions.full()", null);
            setBarsHidden(false);
            return;
        }
        web.evaluateJavascript("typeof appBack === 'function' && appBack()", r -> {
            if ("true".equals(r)) return;
            if (web.canGoBack()) web.goBack(); else finish();
        });
    }

    /* A new version on Google Play: the Play Store app is asked (this app itself never goes online).
       Once a launch, the reader gets Google's "Update?" window; when the download is done the page offers a restart. */
    AppUpdateManager updates;
    boolean askedUpdate;
    final InstallStateUpdatedListener updateListener = st -> { if (st.installStatus() == InstallStatus.DOWNLOADED) updateReady(); };
    void checkUpdate() {
        try {
            if (updates == null) { updates = AppUpdateManagerFactory.create(this); updates.registerListener(updateListener); }
            updates.getAppUpdateInfo().addOnSuccessListener(info -> {
                if (info.installStatus() == InstallStatus.DOWNLOADED) { updateReady(); return; }
                if (askedUpdate || info.updateAvailability() != UpdateAvailability.UPDATE_AVAILABLE || !info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)) return;
                askedUpdate = true;
                try { updates.startUpdateFlowForResult(info, this, AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build(), 7); } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }   // installed outside Google Play: nothing to do
    }
    void updateReady() { runOnUiThread(() -> { if (loaded) web.evaluateJavascript("window.onUpdateReady && onUpdateReady()", null); }); }


    static final int HIGHLIGHT = 0x48494c;

    /** The web view's own selection menu, plus "Highlight". It is added each time the menu is (re)built,
     *  since the web view rebuilds it whenever the selection changes; the page is told about the selection too. */
    ActionMode.Callback withHighlight(ActionMode.Callback cb) {
        return new ActionMode.Callback2() {
            @Override public boolean onCreateActionMode(ActionMode m, Menu menu) { return cb.onCreateActionMode(m, menu); }
            @Override public boolean onPrepareActionMode(ActionMode m, Menu menu) {
                boolean changed = cb.onPrepareActionMode(m, menu);
                if (!loaded) return changed;
                if (menu.findItem(HIGHLIGHT) == null) menu.add(Menu.NONE, HIGHLIGHT, 0, "Highlight");
                web.evaluateJavascript("typeof soonSel === 'function' && soonSel()", null);
                return true;
            }
            @Override public boolean onActionItemClicked(ActionMode m, MenuItem item) {
                if (item.getItemId() != HIGHLIGHT) return cb.onActionItemClicked(m, item);
                web.evaluateJavascript("typeof hlNative === 'function' && hlNative()", r -> m.finish());
                return true;
            }
            @Override public void onDestroyActionMode(ActionMode m) { cb.onDestroyActionMode(m); }
            @Override public void onGetContentRect(ActionMode m, View v, Rect out) {   // where the floating menu goes: as the web view says
                if (cb instanceof ActionMode.Callback2) ((ActionMode.Callback2) cb).onGetContentRect(m, v, out);
                else super.onGetContentRect(m, v, out);
            }
        };
    }

    @Override
    protected void onResume() {
        super.onResume();
        checkUpdate();
    }

    @Override
    protected void onDestroy() {
        if (updates != null) updates.unregisterListener(updateListener);
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        goBack();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK) {
            Uri[] picked = null;
            if (result == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null) {
                    picked = new Uri[clip.getItemCount()];
                    for (int i = 0; i < picked.length; i++) picked[i] = clip.getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    picked = new Uri[]{data.getData()};
                }
            }
            if (fileCallback != null) fileCallback.onReceiveValue(picked);
            fileCallback = null;
        } else if (request == FOLDER) {
            Uri tree = result == RESULT_OK && data != null ? data.getData() : null;
            if (tree != null) {
                try {
                    getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    String old = prefs().getString("tree", null);
                    if (old != null && !old.equals(tree.toString()))
                        try { getContentResolver().releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION); } catch (Exception ignored) { }
                    prefs().edit().putString("tree", tree.toString()).apply();
                } catch (Exception e) { tree = null; }
            }
            String name = tree == null ? "" : folderName().replace("\\", "").replace("'", "\\'");
            web.evaluateJavascript("window.onBackupFolder && onBackupFolder('" + name + "')", null);
        } else if (request == SAVE) {
            Job job = toSave.poll();
            choosing = false;
            if (job != null) {
                Uri target = result == RESULT_OK && data != null ? data.getData() : null;
                new Thread(() -> {
                    boolean ok = false;
                    if (target != null) {
                        try (InputStream in = new FileInputStream(job.file); OutputStream out = getContentResolver().openOutputStream(target)) {
                            byte[] buf = new byte[1 << 16];
                            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                            ok = true;
                        } catch (Exception ignored) { }
                    }
                    job.file.delete();
                    String msg = ok ? "Saved: " + job.name : target == null ? "Not saved" : "Couldn't save " + job.name;
                    runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
                }).start();
            }
            nextSave();
        }
    }

    void nextSave() {
        if (choosing || toSave.isEmpty()) return;
        Job job = toSave.peek();
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(job.mime);
        i.putExtra(Intent.EXTRA_TITLE, job.name);
        try {
            choosing = true;
            startActivityForResult(i, SAVE);
        } catch (ActivityNotFoundException e) {
            choosing = false;
            toSave.poll();
            job.file.delete();
            Toast.makeText(this, "No app to save files with", Toast.LENGTH_LONG).show();
        }
    }

    /** What the page can ask of the app (window.Native) */
    class Bridge {
        @JavascriptInterface
        public void completeUpdate() { runOnUiThread(() -> { if (updates != null) updates.completeUpdate(); }); }

        @JavascriptInterface
        public void setImmersive(boolean on) { runOnUiThread(() -> setBarsHidden(on)); }

        @JavascriptInterface
        public void setBarColor(String color) {
            runOnUiThread(() -> {
                try {
                    int c = Color.parseColor(color);
                    boolean light = Color.red(c) + Color.green(c) + Color.blue(c) > 600;
                    root.setBackgroundColor(c);
                    getWindow().setStatusBarColor(c);       // older Android paints its bars itself: give them the same colour
                    getWindow().setNavigationBarColor(c);
                    bars.setAppearanceLightStatusBars(light);
                    bars.setAppearanceLightNavigationBars(light);
                } catch (Exception ignored) { }
            });
        }

        @JavascriptInterface
        public int sharedCount() { synchronized (shared) { return shared.size(); } }

        @JavascriptInterface
        public String sharedName(int i) { synchronized (shared) { return i < sharedNames.size() ? sharedNames.get(i) : "shared file"; } }

        @JavascriptInterface
        public void sharedClear() { synchronized (shared) { shared.clear(); sharedNames.clear(); } }

        @JavascriptInterface
        public String saveBegin(String name, String mime) {
            Job job = new Job();
            job.file = new File(getCacheDir(), "save-" + UUID.randomUUID());
            job.name = name;
            job.mime = mime == null || mime.isEmpty() ? "application/octet-stream" : mime;
            String id = UUID.randomUUID().toString();
            saving.put(id, job);
            return id;
        }

        @JavascriptInterface
        public void saveChunk(String id, String base64) {
            Job job = saving.get(id);
            if (job == null) return;
            try (FileOutputStream out = new FileOutputStream(job.file, true)) {
                out.write(Base64.decode(base64, Base64.DEFAULT));
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public String backupFolder() { return folderName(); }

        @JavascriptInterface
        public void pickBackupFolder() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                if (Build.VERSION.SDK_INT >= 26)   // start in Documents
                    i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Documents"));
                try { startActivityForResult(i, FOLDER); }
                catch (ActivityNotFoundException e) { web.evaluateJavascript("window.onBackupFolder && onBackupFolder('')", null); }
            });
        }

        @JavascriptInterface
        public void autoSaveEnd(String id) {   // writes a finished backup into the folder, by itself
            Job job = saving.remove(id);
            if (job == null) return;
            new Thread(() -> writeAutoBackup(job)).start();
        }

        @JavascriptInterface
        public void saveEnd(String id) {
            Job job = saving.remove(id);
            if (job == null) return;
            runOnUiThread(() -> { toSave.add(job); nextSave(); });
        }
    }
}
