package com.alhatami.romarchiver;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity implements ArchiveState.UiListener {

    private static final int REQ_PICK_FILE = 4001;
    private static final int REQ_PICK_FOLDER = 4002;
    private static final int IO_BUFFER_SIZE = 1024 * 1024;

    private Button btnPickFile;
    private Button btnPickFolder;
    private Button btnStartArchive;
    private Spinner spinnerFormat;
    private Spinner spinnerMode;
    private CheckBox cbConvertSparse;
    private CheckBox cbSkipUserdata;
    private EditText etOutputDir;
    private TextView tvSelectionInfo;
    private TextView tvProgressPercent;
    private TextView tvElapsedRemaining;
    private TextView tvSpeedInfo;
    private TextView tvSizeStats;
    private TextView tvStatus;
    private TextView tvLog;
    private ProgressBar progressBar;

    private File selectedTargetPath = null;
    private boolean isFolderMode = false;
    private CharSequence startLabel = "";
    private int shownLogVersion = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        btnPickFile = findViewById(R.id.btnPickFile);
        btnPickFolder = findViewById(R.id.btnPickFolder);
        btnStartArchive = findViewById(R.id.btnStartArchive);
        spinnerFormat = findViewById(R.id.spinnerFormat);
        spinnerMode = findViewById(R.id.spinnerMode);
        cbConvertSparse = findViewById(R.id.cbConvertSparse);
        cbSkipUserdata = findViewById(R.id.cbSkipUserdata);
        etOutputDir = findViewById(R.id.etOutputDir);
        tvSelectionInfo = findViewById(R.id.tvSelectionInfo);
        tvProgressPercent = findViewById(R.id.tvProgressPercent);
        tvElapsedRemaining = findViewById(R.id.tvElapsedRemaining);
        tvSpeedInfo = findViewById(R.id.tvSpeedInfo);
        tvSizeStats = findViewById(R.id.tvSizeStats);
        tvStatus = findViewById(R.id.tvStatus);
        tvLog = findViewById(R.id.tvLog);
        progressBar = findViewById(R.id.progressBar);
        startLabel = btnStartArchive.getText();

        setupSpinners();

        File defaultOut = new File(Environment.getExternalStorageDirectory(), "أرشيف_الروم_المضغوط");
        etOutputDir.setText(defaultOut.getAbsolutePath());
        cbConvertSparse.setChecked(true);
        cbSkipUserdata.setChecked(true);

        requestStoragePermissionsIfNeeded();

        btnPickFile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (ArchiveState.running) return;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                startActivityForResult(intent, REQ_PICK_FILE);
            }
        });

        btnPickFolder.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (ArchiveState.running) return;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                startActivityForResult(intent, REQ_PICK_FOLDER);
            }
        });

        btnStartArchive.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (ArchiveState.running) {
                    // أثناء العمل يتحول الزر إلى زر إيقاف
                    startService(new Intent(MainActivity.this, ArchiveService.class).setAction(ArchiveService.ACTION_STOP));
                    ArchiveState.appendLog("جاري إيقاف العملية...");
                    refreshFromState();
                    return;
                }
                if (selectedTargetPath == null || !selectedTargetPath.exists()) {
                    Toast.makeText(MainActivity.this, "يرجى اختيار ملف روم أو مجلد روم أولاً!", Toast.LENGTH_LONG).show();
                    return;
                }
                startBackgroundArchiving();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        ArchiveState.ui = this;
        shownLogVersion = -1;
        refreshFromState();
    }

    @Override
    protected void onPause() {
        if (ArchiveState.ui == this) ArchiveState.ui = null;
        super.onPause();
    }

    @Override
    public void onStateChanged() {
        refreshFromState();
    }

    private void refreshFromState() {
        boolean running = ArchiveState.running;
        progressBar.setMax(1000);
        progressBar.setProgress(ArchiveState.permille);
        if (ArchiveState.percentText != null) tvProgressPercent.setText(ArchiveState.percentText);
        if (ArchiveState.elapsedText != null) tvElapsedRemaining.setText(ArchiveState.elapsedText);
        if (ArchiveState.speedText != null) tvSpeedInfo.setText(ArchiveState.speedText);
        if (ArchiveState.statusText != null) tvStatus.setText(ArchiveState.statusText);
        if (ArchiveState.sizeStats != null) tvSizeStats.setText(ArchiveState.sizeStats);

        int v = ArchiveState.logVersion;
        if (v != shownLogVersion) {
            shownLogVersion = v;
            tvLog.setText(ArchiveState.logText());
        }

        btnPickFile.setEnabled(!running);
        btnPickFolder.setEnabled(!running);
        spinnerFormat.setEnabled(!running);
        spinnerMode.setEnabled(!running);
        cbConvertSparse.setEnabled(!running);
        cbSkipUserdata.setEnabled(!running);
        etOutputDir.setEnabled(!running);
        btnStartArchive.setEnabled(true);
        btnStartArchive.setText(running ? "إيقاف العملية" : startLabel);
    }

    private void startBackgroundArchiving() {
        String outDirStr = etOutputDir.getText().toString().trim();
        if (TextUtils.isEmpty(outDirStr)) {
            Toast.makeText(this, "يرجى تحديد مجلد حفظ الأرشيف", Toast.LENGTH_SHORT).show();
            return;
        }

        ArchiveState.begin();
        shownLogVersion = -1;
        ArchiveState.appendLog("بدء عملية الضغط الاحترافي السريع في الخلفية...");

        Intent svc = new Intent(this, ArchiveService.class);
        svc.setAction(ArchiveService.ACTION_START);
        svc.putExtra(ArchiveService.EXTRA_TARGET, selectedTargetPath.getAbsolutePath());
        svc.putExtra(ArchiveService.EXTRA_FOLDER, isFolderMode);
        svc.putExtra(ArchiveService.EXTRA_OUT, outDirStr);
        svc.putExtra(ArchiveService.EXTRA_FORMAT, spinnerFormat.getSelectedItemPosition());
        svc.putExtra(ArchiveService.EXTRA_MODE, spinnerMode.getSelectedItemPosition());
        svc.putExtra(ArchiveService.EXTRA_SPARSE, cbConvertSparse.isChecked());
        svc.putExtra(ArchiveService.EXTRA_SKIP, cbSkipUserdata.isChecked());

        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Exception e) {
            ArchiveState.running = false;
            ArchiveState.appendLog("تعذر تشغيل خدمة الخلفية: " + e.getMessage());
            refreshFromState();
            return;
        }
        refreshFromState();
        askIgnoreBatteryOptimizationsOnce();
    }

    private void askIgnoreBatteryOptimizationsOnce() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    SharedPreferences sp = getSharedPreferences("prefs", MODE_PRIVATE);
                    if (!sp.getBoolean("asked_battery", false)) {
                        sp.edit().putBoolean("asked_battery", true).apply();
                        Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                        i.setData(Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void setupSpinners() {
        String[] formats = new String[]{
                "صيغة 7z (أقوى تقليص للحجم - LZMA2)",
                "صيغة TAR.XZ (ضغط صلب فائق الكفاءة)",
                "صيغة ZIP (سريع ومتوافق مع جميع الأجهزة)"
        };
        ArrayAdapter<String> formatAdapter = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, formats);
        formatAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinnerFormat.setAdapter(formatAdapter);

        String[] modes = new String[]{
                "متوازن ذكي (سريع مع تقليص ممتاز للحجم)",
                "أقصى تقليص لأقل حجم ممكن (ضغط فائق Ultra)",
                "سرعة قصوى فورية (Fast Turbo)",
                "صاروخي: تخزين بدون ضغط (بأقصى سرعة قرص)"
        };
        ArrayAdapter<String> modeAdapter = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, modes);
        modeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinnerMode.setAdapter(modeAdapter);
        spinnerMode.setSelection(2); // الافتراضي: سرعة قصوى
    }

    private void requestStoragePermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 23) {
            List<String> needed = new ArrayList<String>();
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(android.Manifest.permission.READ_EXTERNAL_STORAGE);
            }
            if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                needed.add("android.permission.POST_NOTIFICATIONS"); // لإظهار إشعار التقدم
            }
            if (!needed.isEmpty()) {
                requestPermissions(needed.toArray(new String[0]), 2026);
            }
        }
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;

        final Uri uri = data.getData();
        if (requestCode == REQ_PICK_FILE) {
            File resolved = resolveFileFromUri(uri);
            if (resolved != null && resolved.exists()) {
                selectedTargetPath = resolved;
                isFolderMode = false;
                long size = resolved.length();
                tvSelectionInfo.setText("الملف المحدد: " + resolved.getName()
                        + "\nالمسار: " + resolved.getAbsolutePath()
                        + "\nالحجم الأصلي: " + ArchiveEngine.formatBytes(size));
                logUi("تم تحديد الملف: " + resolved.getName() + " (" + ArchiveEngine.formatBytes(size) + ")");
            } else {
                // نسخ الملف إلى منطقة مؤقتة في خيط خلفي حتى لا تتجمد الواجهة
                tvSelectionInfo.setText("جاري تجهيز الملف...");
                Toast.makeText(this, "جاري نسخ الملف، يُفضّل منح إذن الوصول لجميع الملفات لتفادي النسخ.", Toast.LENGTH_LONG).show();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final File fallback = copyUriToStaging(uri);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (fallback != null && fallback.exists()) {
                                    selectedTargetPath = fallback;
                                    isFolderMode = false;
                                    tvSelectionInfo.setText("الملف المحدد: " + fallback.getName()
                                            + "\nالحجم الأصلي: " + ArchiveEngine.formatBytes(fallback.length()));
                                    logUi("تم تجهيز الملف: " + fallback.getName());
                                } else {
                                    tvSelectionInfo.setText("");
                                    Toast.makeText(MainActivity.this, "يرجى منح إذن الوصول لجميع الملفات للوصول المباشر.", Toast.LENGTH_LONG).show();
                                }
                            }
                        });
                    }
                }).start();
            }
        } else if (requestCode == REQ_PICK_FOLDER) {
            final File resolvedDir = resolveTreeDirFromUri(uri);
            if (resolvedDir != null && resolvedDir.exists() && resolvedDir.isDirectory()) {
                selectedTargetPath = resolvedDir;
                isFolderMode = true;
                tvSelectionInfo.setText("مجلد الروم المحدد: " + resolvedDir.getName()
                        + "\nالمسار: " + resolvedDir.getAbsolutePath()
                        + "\nجاري حساب الحجم...");
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final long dirSize = ArchiveEngine.folderSize(resolvedDir);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                tvSelectionInfo.setText("مجلد الروم المحدد: " + resolvedDir.getName()
                                        + "\nالمسار: " + resolvedDir.getAbsolutePath()
                                        + "\nالحجم الإجمالي: " + ArchiveEngine.formatBytes(dirSize));
                                logUi("تم تحديد مجلد الروم: " + resolvedDir.getName() + " (" + ArchiveEngine.formatBytes(dirSize) + ")");
                            }
                        });
                    }
                }).start();
            } else {
                Toast.makeText(this, "تعذر قراءة المجلد، اختر مجلداً من الذاكرة الداخلية.", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void logUi(String s) {
        ArchiveState.appendLog(s);
        refreshFromState();
    }

    private File resolveFileFromUri(Uri uri) {
        try {
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                return new File(uri.getPath());
            }
            String docId = DocumentsContract.getDocumentId(uri);
            if (docId != null && docId.contains(":")) {
                String[] split = docId.split(":", 2);
                String type = split[0];
                String relPath = split[1];
                if ("primary".equalsIgnoreCase(type)) {
                    return new File(Environment.getExternalStorageDirectory(), relPath);
                } else {
                    File ext = new File("/storage/" + type + "/" + relPath);
                    if (ext.exists()) return ext;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private File resolveTreeDirFromUri(Uri treeUri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            if (docId != null && docId.contains(":")) {
                String[] split = docId.split(":", 2);
                String type = split[0];
                String relPath = split[1];
                if ("primary".equalsIgnoreCase(type)) {
                    return new File(Environment.getExternalStorageDirectory(), relPath);
                } else {
                    File ext = new File("/storage/" + type + "/" + relPath);
                    if (ext.exists()) return ext;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private File copyUriToStaging(Uri uri) {
        String name = "ملف_الروم.img";
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx != -1) name = c.getString(idx);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        File stageDir = new File(getCacheDir(), "input_stage");
        stageDir.mkdirs();
        File out = new File(stageDir, name);
        InputStream is = null;
        FileOutputStream fos = null;
        try {
            is = getContentResolver().openInputStream(uri);
            if (is == null) return null;
            fos = new FileOutputStream(out);
            byte[] buf = new byte[IO_BUFFER_SIZE];
            int r;
            while ((r = is.read(buf)) != -1) {
                fos.write(buf, 0, r);
            }
            fos.flush();
            return out;
        } catch (Exception e) {
            return null;
        } finally {
            if (is != null) try { is.close(); } catch (IOException ignored) {}
            if (fos != null) try { fos.close(); } catch (IOException ignored) {}
        }
    }
}