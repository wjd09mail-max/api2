package com.stockalert;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Environment;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import com.stockalert.core.AppCore;

/** 앱 화면: 내장 웹서버(127.0.0.1)의 감시 화면을 WebView 로 표시 */
public class MainActivity extends Activity {
    private WebView web;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int waitCount = 0;

    private static final String LOADING = "<html><body style='background:#0e131d;color:#8592ad;font-family:sans-serif;"
            + "display:flex;align-items:center;justify-content:center;height:90vh'>불러오는 중…</body></html>";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        com.stockalert.core.Mkt.US = getPackageName().endsWith(".us");
        boolean light = com.stockalert.core.Mkt.US;        // 미국 앱은 흰 화면
        getWindow().setStatusBarColor(light ? 0xFFFFFFFF : 0xFF0E131D);
        getWindow().setNavigationBarColor(light ? 0xFFFFFFFF : 0xFF121A28);
        if (light) getWindow().getDecorView().setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | (Build.VERSION.SDK_INT >= 26 ? android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0));
        web = new WebView(this);
        web.setBackgroundColor(light ? 0xFFF4F6FA : 0xFF0E131D);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);   // 업데이트 후 이전 화면이 남지 않게
        web.clearCache(true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleUrl(request.getUrl());
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) handler.postDelayed(MainActivity.this::loadApp, 1000);
            }
        });
        web.setWebChromeClient(new WebChromeClient() {   // JS 확인창(confirm/alert) + 파일 고르기(조건식 가져오기)
            @Override
            public boolean onShowFileChooser(WebView v, android.webkit.ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                try {
                    startActivityForResult(p.createIntent(), REQ_FILE);
                } catch (Exception e) {
                    fileCb = null;
                    Toast.makeText(MainActivity.this, "파일 선택 화면을 열 수 없습니다", Toast.LENGTH_SHORT).show();
                    return false;
                }
                return true;
            }
        });
        web.loadDataWithBaseURL(null, LOADING, "text/html", "utf-8", null);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        AlertService.start(this);
        loadApp();
        handler.postDelayed(this::askBatteryOnce, 2500);
    }

    private void loadApp() {
        AppCore c = AlertService.core();
        if (c == null || !c.isServing()) {
            if (++waitCount == 40) Toast.makeText(this, "시작이 지연되고 있습니다. 잠시 후 다시 열어 주세요.", Toast.LENGTH_LONG).show();
            if (waitCount < 200) handler.postDelayed(this::loadApp, 300);
            return;
        }
        web.loadUrl(c.appUrl());
    }

    private static final int REQ_FILE = 7701;
    private android.webkit.ValueCallback<Uri[]> fileCb;

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE && fileCb != null) {
            fileCb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            fileCb = null;
        }
    }

    private boolean handleUrl(Uri u) {
        String scheme = u.getScheme() == null ? "" : u.getScheme();
        String host = u.getHost() == null ? "" : u.getHost();
        if ("app".equals(scheme)) {
            if ("battery".equals(host)) {
                requestBatteryExemption(true);
            } else if ("save".equals(host)) {
                saveReport(u.getQueryParameter("kind"), u.getQueryParameter("act"));
            } else if ("exit".equals(host)) {
                Intent stop = new Intent(this, AlertService.class);
                stop.setAction(AlertService.ACTION_STOP);
                startService(stop);
                finishAndRemoveTask();
            }
            return true;
        }
        boolean local = "127.0.0.1".equals(host) || "localhost".equals(host);
        if (local && "/kakao/login".equals(u.getPath())) {
            // 카카오 로그인은 휴대폰 기본 브라우저에서 (카카오톡 앱 로그인 연동)
            openExternal(u);
            return true;
        }
        if (local) return false;
        if ("http".equals(scheme) || "https".equals(scheme)) {
            openExternal(u);
            return true;
        }
        return true;
    }

    /** 엑셀 리포트 → 휴대폰 '다운로드/StockAlert' 폴더에 저장 후 열기 또는 공유 */
    private void saveReport(String kind, String act) {
        AppCore c = AlertService.core();
        if (c == null) return;
        Toast.makeText(this, "파일을 만드는 중… (엑셀은 종목이 많으면 최대 1분)", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            Object[] r = c.report(kind);
            if (!(Boolean) r[0]) {
                handler.post(() -> Toast.makeText(this, String.valueOf(r[1]), Toast.LENGTH_LONG).show());
                return;
            }
            byte[] data = (byte[]) r[2];
            String name = (String) r[3];
            final String mime = r.length > 4 && r[4] != null ? (String) r[4] : AppCore.XLSX_MIME;
            Uri uri = null;
            String where;
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + (com.stockalert.core.Mkt.US ? "/StockAlertUS" : "/StockAlert"));
                    uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) throw new Exception("저장 위치를 만들 수 없습니다");
                    try (java.io.OutputStream o = getContentResolver().openOutputStream(uri)) {
                        o.write(data);
                    }
                    where = (com.stockalert.core.Mkt.US ? "다운로드/StockAlertUS/" : "다운로드/StockAlert/") + name;
                } else {
                    java.io.File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    java.io.File f = new java.io.File(dir, name);
                    try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) {
                        o.write(data);
                    }
                    where = f.getPath();
                }
            } catch (Exception e) {
                handler.post(() -> Toast.makeText(this, "저장 실패: " + e.getMessage(), Toast.LENGTH_LONG).show());
                return;
            }
            final Uri fu = uri;
            final String fw = where;
            handler.post(() -> {
                Toast.makeText(this, "💾 저장됨: " + fw, Toast.LENGTH_LONG).show();
                if (fu == null) return;
                try {
                    Intent i;
                    if ("share".equals(act)) {
                        i = new Intent(Intent.ACTION_SEND);
                        i.setType(mime);
                        i.putExtra(Intent.EXTRA_STREAM, fu);
                        i.putExtra(Intent.EXTRA_SUBJECT, name);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(i, "엑셀 파일 공유"));
                    } else {
                        i = new Intent(Intent.ACTION_VIEW);
                        i.setDataAndType(fu, mime);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(i);
                    }
                } catch (Exception e) {
                    Toast.makeText(this, "엑셀을 열 앱이 없습니다. 파일은 다운로드 폴더에 저장되었습니다.", Toast.LENGTH_LONG).show();
                }
            });
        }).start();
    }

    private void openExternal(Uri u) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, u));
        } catch (Exception e) {
            Toast.makeText(this, "브라우저를 열 수 없습니다", Toast.LENGTH_SHORT).show();
        }
    }

    private void requestBatteryExemption(boolean userAsked) {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
            if (userAsked) Toast.makeText(this, "이미 배터리 최적화에서 제외되어 있습니다 ✅", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    private void askBatteryOnce() {
        SharedPreferences sp = getSharedPreferences("app", MODE_PRIVATE);
        if (!sp.getBoolean("battery_asked", false)) {
            sp.edit().putBoolean("battery_asked", true).apply();
            requestBatteryExemption(false);
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            moveTaskToBack(true);   // 뒤로가기로 앱이 꺼지지 않게 (감시는 계속)
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
