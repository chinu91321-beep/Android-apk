package com.example.minipdf;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.text.InputType;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int REQ_OPEN = 1;
    private static final int MAX_RENDER_WIDTH = 2400;

    private final Object lock = new Object();
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    private PdfRenderer renderer;
    private ParcelFileDescriptor pfd;
    private int docId = 0;

    private int pageCount = 0;
    private float[] aspect = new float[0]; // height / width per page

    private ListView list;
    private HorizontalScrollView hscroll;
    private TextView pageInfo;
    private PageAdapter adapter;
    private LruCache<String, Bitmap> cache;

    private float zoom = 1f;
    private float pendingScale = 1f;
    private int pageWidth;

    private ScaleGestureDetector scaleDetector;
    private GestureDetector tapDetector;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        int cacheBytes = (int) Math.min(Integer.MAX_VALUE, Runtime.getRuntime().maxMemory() / 6);
        cache = new LruCache<String, Bitmap>(cacheBytes) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount();
            }
        };

        buildUi();

        scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector d) {
                pendingScale = 1f;
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector d) {
                pendingScale *= d.getScaleFactor();
                return true;
            }

            @Override
            public void onScaleEnd(ScaleGestureDetector d) {
                setZoom(zoom * pendingScale);
            }
        });

        tapDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                setZoom(zoom > 1.05f ? 1f : 2.5f);
                return true;
            }
        });

        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            openUri(intent.getData());
        }
    }

    private int screenWidth() {
        return getResources().getDisplayMetrics().widthPixels;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#444444"));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#EEEEEE"));

        Button openBtn = new Button(this);
        openBtn.setText("Open");
        openBtn.setOnClickListener(v -> pickFile());

        pageInfo = new TextView(this);
        pageInfo.setText("Tap Open to choose a PDF");
        pageInfo.setGravity(Gravity.CENTER);
        pageInfo.setTextColor(Color.BLACK);

        Button goBtn = new Button(this);
        goBtn.setText("Go to");
        goBtn.setOnClickListener(v -> askPage());

        bar.addView(openBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bar.addView(pageInfo, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(goBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        hscroll = new HorizontalScrollView(this);
        hscroll.setHorizontalScrollBarEnabled(false);

        list = new ListView(this);
        list.setDivider(new ColorDrawable(Color.parseColor("#444444")));
        list.setDividerHeight(8);
        list.setCacheColorHint(Color.TRANSPARENT);
        adapter = new PageAdapter();
        list.setAdapter(adapter);
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int scrollState) { }

            @Override
            public void onScroll(AbsListView view, int first, int visible, int total) {
                if (pageCount > 0) {
                    pageInfo.setText((first + 1) + " / " + pageCount);
                }
            }
        });

        pageWidth = screenWidth();
        hscroll.addView(list, new FrameLayout.LayoutParams(pageWidth, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(hscroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        scaleDetector.onTouchEvent(ev);
        tapDetector.onTouchEvent(ev);
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyZoom();
    }

    // ---------- zoom ----------

    private void setZoom(float z) {
        z = Math.max(1f, Math.min(4f, z));
        if (Math.abs(z - zoom) < 0.01f) return;
        int vw = hscroll.getWidth();
        float centerRatio = pageWidth > 0 ? (hscroll.getScrollX() + vw / 2f) / pageWidth : 0.5f;
        zoom = z;
        applyZoom();
        final float cr = centerRatio;
        hscroll.post(() -> hscroll.scrollTo(Math.max(0, Math.round(cr * pageWidth - hscroll.getWidth() / 2f)), 0));
    }

    private void applyZoom() {
        pageWidth = Math.round(screenWidth() * zoom);
        list.setLayoutParams(new FrameLayout.LayoutParams(pageWidth, ViewGroup.LayoutParams.MATCH_PARENT));
        adapter.notifyDataSetChanged();
    }

    // ---------- opening files ----------

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/pdf");
        startActivityForResult(i, REQ_OPEN);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_OPEN && resultCode == RESULT_OK && data != null && data.getData() != null) {
            openUri(data.getData());
        }
    }

    private void openUri(final Uri uri) {
        pageInfo.setText("Opening...");
        exec.execute(() -> {
            ParcelFileDescriptor p = null;
            try {
                p = getContentResolver().openFileDescriptor(uri, "r");
                if (p == null) throw new Exception("Cannot open file");
                PdfRenderer r = new PdfRenderer(p);
                final int n = r.getPageCount();
                final float[] a = new float[n];
                for (int i = 0; i < n; i++) {
                    PdfRenderer.Page pg = r.openPage(i);
                    a[i] = (float) pg.getHeight() / Math.max(1, pg.getWidth());
                    pg.close();
                }
                synchronized (lock) {
                    closeRendererLocked();
                    pfd = p;
                    renderer = r;
                    docId++;
                }
                runOnUiThread(() -> showDoc(n, a));
            } catch (final Exception e) {
                try { if (p != null) p.close(); } catch (Exception ignored) { }
                final String msg = (e instanceof SecurityException)
                        ? "Password-protected PDFs are not supported"
                        : "Could not open this PDF";
                runOnUiThread(() -> {
                    Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                    pageInfo.setText(pageCount > 0 ? "1 / " + pageCount : "Tap Open to choose a PDF");
                });
            }
        });
    }

    private void closeRendererLocked() {
        try { if (renderer != null) renderer.close(); } catch (Exception ignored) { }
        try { if (pfd != null) pfd.close(); } catch (Exception ignored) { }
        renderer = null;
        pfd = null;
    }

    private void showDoc(int n, float[] a) {
        cache.evictAll();
        pageCount = n;
        aspect = a;
        zoom = 1f;
        applyZoom();
        list.setSelection(0);
        hscroll.scrollTo(0, 0);
        pageInfo.setText(n > 0 ? "1 / " + n : "Empty PDF");
    }

    private void askPage() {
        if (pageCount == 0) return;
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        new AlertDialog.Builder(this)
                .setTitle("Go to page (1-" + pageCount + ")")
                .setView(et)
                .setPositiveButton("Go", (d, w) -> {
                    try {
                        int p = Integer.parseInt(et.getText().toString().trim());
                        if (p >= 1 && p <= pageCount) list.setSelection(p - 1);
                    } catch (NumberFormatException ignored) { }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------- rendering ----------

    private void load(final ImageView iv, final int pos) {
        final int renderW = Math.min(pageWidth, MAX_RENDER_WIDTH);
        final int myDoc = docId;
        final String key = myDoc + ":" + pos + ":" + renderW;

        Bitmap cached = cache.get(key);
        if (cached != null) {
            iv.setTag(key);
            iv.setImageBitmap(cached);
            return;
        }
        iv.setImageBitmap(null);
        iv.setTag(key);

        exec.execute(() -> {
            if (!key.equals(iv.getTag())) return; // view was recycled, skip work
            final Bitmap bm = renderPage(myDoc, pos, renderW);
            if (bm == null) return;
            cache.put(key, bm);
            runOnUiThread(() -> {
                if (key.equals(iv.getTag())) iv.setImageBitmap(bm);
            });
        });
    }

    private Bitmap renderPage(int forDoc, int pos, int w) {
        synchronized (lock) {
            if (renderer == null || forDoc != docId) return null;
            PdfRenderer.Page page = null;
            try {
                page = renderer.openPage(pos);
                int h = Math.max(1, Math.round(w * (float) page.getHeight() / Math.max(1, page.getWidth())));
                Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                bm.eraseColor(Color.WHITE);
                page.render(bm, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return bm;
            } catch (Throwable t) {
                return null;
            } finally {
                if (page != null) page.close();
            }
        }
    }

    private class PageAdapter extends BaseAdapter {
        @Override public int getCount() { return pageCount; }
        @Override public Object getItem(int i) { return null; }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            ImageView iv = (convertView instanceof ImageView) ? (ImageView) convertView : new ImageView(MainActivity.this);
            iv.setScaleType(ImageView.ScaleType.FIT_XY);
            iv.setBackgroundColor(Color.WHITE);
            int h = Math.max(1, Math.round(pageWidth * aspect[pos]));
            iv.setLayoutParams(new AbsListView.LayoutParams(pageWidth, h));
            load(iv, pos);
            return iv;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
        synchronized (lock) {
            closeRendererLocked();
        }
    }
}
