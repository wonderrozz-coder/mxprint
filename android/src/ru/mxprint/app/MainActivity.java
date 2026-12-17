package ru.mxprint.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Экран MX Print: очередь PDF, предпросмотр, профили (масштаб, сдвиги,
 * подача, поворот) и печать на MX11 по Bluetooth LE.
 */
public final class MainActivity extends Activity implements Mx11Printer.Listener {

    private static final int REQ_PICK_PDF = 1001;
    private static final int REQ_PERMISSIONS = 1002;

    private static final int TONE_NORMAL = 0;
    private static final int TONE_SUCCESS = 1;
    private static final int TONE_WARNING = 2;
    private static final int TONE_ERROR = 3;

    private static final class Page {
        final int id;
        final String displayName;
        final int pageNumber;
        final File pdfFile;
        final String key;
        int rotation;

        Page(int id, String displayName, int pageNumber, File pdfFile, int rotation) {
            this.id = id;
            this.displayName = displayName;
            this.pageNumber = pageNumber;
            this.pdfFile = pdfFile;
            this.key = displayName + "#" + (pageNumber + 1);
            this.rotation = Profiles.normalizeAngle(rotation);
        }

        String title() {
            String angle = rotation != 0 ? "  ·  " + rotation + "°" : "";
            return displayName + "  ·  стр. " + (pageNumber + 1) + angle;
        }
    }

    private static final class ImportResult {
        final List<Page> pages = new ArrayList<>();
        final List<String> errors = new ArrayList<>();
    }

    private static final class PrintItem {
        final File pdfFile;
        final int pageNumber;
        final int rotation;
        final String title;

        PrintItem(File pdfFile, int pageNumber, int rotation, String title) {
            this.pdfFile = pdfFile;
            this.pageNumber = pageNumber;
            this.rotation = rotation;
            this.title = title;
        }
    }

    private static final class PrintSettings {
        final int scalePct;
        final double offsetX;
        final double offsetY;
        final double feed;

        PrintSettings(Profiles.Profile p) {
            this.scalePct = p.scalePct;
            this.offsetX = p.offsetX;
            this.offsetY = p.offsetY;
            this.feed = p.feed;
        }
    }

    // ---- состояние

    private Profiles profiles;
    private Mx11Printer printer;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger pageIds = new AtomicInteger(0);
    private final AtomicInteger docCounter = new AtomicInteger(0);

    private ExecutorService importExec;
    private ExecutorService previewExec;
    private ExecutorService printExec;

    private File workDir;
    private File importsDir;

    private final List<Page> pages = new ArrayList<>();
    private int selectedId = 0;

    private boolean loadingUi = true;
    private boolean importing = false;
    private boolean printing = false;
    private boolean pendingPrint = false;
    private volatile boolean destroyed = false;

    private int previewGen = 0;
    private Bitmap previewBitmap;
    private String statusTextValue = "";

    // ---- views

    private TextView connPill;
    private Button pickPdfButton;
    private Button rotateCcwButton;
    private Button rotateCwButton;
    private Button deleteButton;
    private Button clearButton;
    private TextView queueCount;
    private LinearLayout queueContainer;
    private ImageView previewImage;
    private TextView previewEmpty;
    private TextView previewInfo;
    private Spinner profileSpinner;
    private Button newProfileButton;
    private Button deleteProfileButton;
    private Stepper scaleStepper;
    private Stepper offsetXStepper;
    private Stepper offsetYStepper;
    private Stepper feedStepper;
    private Button printButton;
    private TextView statusText;
    private ArrayAdapter<String> profileAdapter;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        profiles = new Profiles(this);

        workDir = new File(getCacheDir(), "mxprint");
        deleteRecursive(workDir);
        importsDir = new File(workDir, "imports");
        //noinspection ResultOfMethodCallIgnored
        importsDir.mkdirs();

        importExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "mxprint-import");
            t.setDaemon(true);
            return t;
        });
        previewExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "mxprint-preview");
            t.setDaemon(true);
            return t;
        });
        printExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "mxprint-print");
            t.setDaemon(true);
            return t;
        });

        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        setContentView(R.layout.activity_main);
        applyEdgeToEdgeInsets();

        bindViews();
        configureSteppers();
        setupListeners();

        loadingUi = true;
        try {
            rebuildProfileSpinner();
            applyProfileValues(profiles.current());
        } finally {
            loadingUi = false;
        }
        printer = new Mx11Printer(this, this);
        updateConnPill();
        rebuildQueue();
        refreshPreview();
        updateControls();
        setStatus("Готово к работе. Добавьте PDF для печати.", TONE_NORMAL);

        if (!hasBtPermissions()) {
            setStatus("Нужны разрешения Bluetooth — подтвердите запрос, чтобы подключиться к MX11.",
                    TONE_WARNING);
            requestBtPermissions();
        } else {
            printer.connect();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (printer != null && !destroyed && !printing && hasBtPermissions()
                && "disconnected".equals(printer.getState())) {
            printer.connect();
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        previewGen++;
        cancelPendingImport();
        if (previewBitmap != null) {
            previewImage.setImageDrawable(null);
            previewBitmap.recycle();
            previewBitmap = null;
        }
        if (printer != null) {
            printer.release();
        }
        if (printExec != null) {
            printExec.shutdownNow();
        }
        if (previewExec != null) {
            previewExec.shutdownNow();
        }
        if (importExec != null) {
            importExec.shutdownNow();
        }
        main.removeCallbacksAndMessages(null);
        deleteRecursive(workDir);
        super.onDestroy();
    }

    private void applyEdgeToEdgeInsets() {
        final View root = findViewById(R.id.root);
        if (Build.VERSION.SDK_INT < 30) {
            return;
        }
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            v.setPadding(
                    bars.left,
                    bars.top,
                    bars.right,
                    Math.max(bars.bottom, ime.bottom));
            return insets;
        });
    }

    private void bindViews() {
        connPill = findViewById(R.id.connPill);
        pickPdfButton = findViewById(R.id.pickPdfButton);
        rotateCcwButton = findViewById(R.id.rotateCcwButton);
        rotateCwButton = findViewById(R.id.rotateCwButton);
        deleteButton = findViewById(R.id.deleteButton);
        clearButton = findViewById(R.id.clearButton);
        queueCount = findViewById(R.id.queueCount);
        queueContainer = findViewById(R.id.queueContainer);
        previewImage = findViewById(R.id.previewImage);
        previewEmpty = findViewById(R.id.previewEmpty);
        previewInfo = findViewById(R.id.previewInfo);
        profileSpinner = findViewById(R.id.profileSpinner);
        newProfileButton = findViewById(R.id.newProfileButton);
        deleteProfileButton = findViewById(R.id.deleteProfileButton);
        scaleStepper = findViewById(R.id.scaleStepper);
        offsetXStepper = findViewById(R.id.offsetXStepper);
        offsetYStepper = findViewById(R.id.offsetYStepper);
        feedStepper = findViewById(R.id.feedStepper);
        printButton = findViewById(R.id.printButton);
        statusText = findViewById(R.id.statusText);
    }

    private void configureSteppers() {
        scaleStepper.configure(
                Profiles.MIN_SCALE, Profiles.MAX_SCALE, 1, 0, "%",
                Profiles.DEFAULT_SCALE);
        offsetXStepper.configure(
                -Profiles.MAX_SHIFT_MM, Profiles.MAX_SHIFT_MM, 0.5, 1, "мм",
                Profiles.DEFAULT_OX);
        offsetYStepper.configure(
                -Profiles.MAX_SHIFT_MM, Profiles.MAX_SHIFT_MM, 0.5, 1, "мм",
                Profiles.DEFAULT_OY);
        feedStepper.configure(
                Profiles.MIN_FEED_MM, Profiles.MAX_FEED_MM, 0.2, 1, "мм",
                Profiles.DEFAULT_FEED);
    }

    private void setupListeners() {
        pickPdfButton.setOnClickListener(v -> pickPdf());
        connPill.setOnClickListener(v -> onConnPillClick());

        rotateCcwButton.setOnClickListener(v -> rotateSelected(90));
        rotateCwButton.setOnClickListener(v -> rotateSelected(-90));
        deleteButton.setOnClickListener(v -> deleteSelected());
        clearButton.setOnClickListener(v -> clearQueue());
        printButton.setOnClickListener(v -> onPrintClick());

        scaleStepper.setOnValueChangedListener(v -> onLayoutSettingChanged());
        offsetXStepper.setOnValueChangedListener(v -> onLayoutSettingChanged());
        offsetYStepper.setOnValueChangedListener(v -> onLayoutSettingChanged());
        feedStepper.setOnValueChangedListener(v -> onFeedSettingChanged());

        newProfileButton.setOnClickListener(v -> showNewProfileDialog());
        deleteProfileButton.setOnClickListener(v -> confirmDeleteProfile());

        profileSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view,
                                       int position, long id) {
                if (loadingUi || position < 0) {
                    return;
                }
                Object item = profileSpinner.getItemAtPosition(position);
                if (item != null) {
                    selectProfile(String.valueOf(item));
                }
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
            }
        });
    }

    // ------------------------------------------------------------------ helpers

    private float dp(float value) {
        return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    private int color(int res) {
        return getResources().getColor(res);
    }

    private void setStatus(String text, int tone) {
        statusTextValue = text == null ? "" : text;
        statusText.setText(statusTextValue);
        int c;
        if (tone == TONE_SUCCESS) {
            c = color(R.color.success);
        } else if (tone == TONE_ERROR) {
            c = color(R.color.danger);
        } else if (tone == TONE_WARNING) {
            c = color(R.color.warning);
        } else {
            c = color(R.color.muted);
        }
        statusText.setTextColor(c);
    }

    private Page selectedPage() {
        for (Page p : pages) {
            if (p.id == selectedId) {
                return p;
            }
        }
        return null;
    }

    private void cancelPendingImport() {
        // Незавершённые задачи импорта остановятся через shutdownNow()/destroyed;
        // временные PDF удалятся вместе с workDir.
    }

    // ------------------------------------------------------------------ профили

    private void rebuildProfileSpinner() {
        boolean prev = loadingUi;
        loadingUi = true;
        try {
            final List<String> names = new ArrayList<>(profiles.profiles.keySet());
            profileAdapter = new ArrayAdapter<String>(
                    this, R.layout.spinner_item, new ArrayList<>(names)) {
                @Override
                public View getView(int position, View convertView, ViewGroup parent) {
                    TextView tv = (TextView) super.getView(position, convertView, parent);
                    String name = getItem(position);
                    tv.setText((name == null ? "" : name) + "   ▾");
                    tv.setTextColor(color(R.color.text));
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                    tv.setSingleLine(true);
                    tv.setEllipsize(TextUtils.TruncateAt.END);
                    return tv;
                }

                @Override
                public View getDropDownView(int position, View convertView, ViewGroup parent) {
                    TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                    String name = getItem(position);
                    tv.setText(name == null ? "" : name);
                    tv.setTextColor(color(R.color.text));
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                    return tv;
                }
            };
            profileSpinner.setAdapter(profileAdapter);
            int index = Math.max(0, names.indexOf(profiles.selected));
            if (index < names.size()) {
                profileSpinner.setSelection(index, false);
            }
        } finally {
            loadingUi = prev;
        }
    }

    private void applyProfileValues(Profiles.Profile p) {
        boolean prev = loadingUi;
        loadingUi = true;
        try {
            scaleStepper.setValue(p.scalePct);
            offsetXStepper.setValue(p.offsetX);
            offsetYStepper.setValue(p.offsetY);
            feedStepper.setValue(p.feed);
            for (Page page : pages) {
                Integer perPage = p.rotations.get(page.key);
                page.rotation = Profiles.normalizeAngle(
                        perPage != null ? perPage : p.rotation);
            }
        } finally {
            loadingUi = prev;
        }
    }

    private void onLayoutSettingChanged() {
        if (loadingUi) {
            return;
        }
        Profiles.Profile p = profiles.current();
        p.scalePct = (int) Math.round(scaleStepper.getValue());
        p.offsetX = round2(offsetXStepper.getValue());
        p.offsetY = round2(offsetYStepper.getValue());
        profiles.save();
        refreshPreview();
    }

    private void onFeedSettingChanged() {
        if (loadingUi) {
            return;
        }
        Profiles.Profile p = profiles.current();
        p.feed = round2(feedStepper.getValue());
        profiles.save();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private void selectProfile(String name) {
        if (printing || importing || loadingUi) {
            return;
        }
        if (name == null || name.equals(profiles.selected) || !profiles.profiles.containsKey(name)) {
            return;
        }
        Profiles.Profile p = profiles.profiles.get(name);
        if (p == null) {
            return;
        }
        profiles.selected = name;
        profiles.save();
        applyProfileValues(p);
        rebuildQueue();
        refreshPreview();
        updateControls();
        setStatus("Выбран профиль «" + name + "».", TONE_NORMAL);
    }

    private String suggestedProfileName() {
        int n = profiles.profiles.size() + 1;
        String name = "Профиль " + n;
        while (profiles.profiles.containsKey(name)) {
            n++;
            name = "Профиль " + n;
        }
        return name;
    }

    private void showNewProfileDialog() {
        if (printing || importing) {
            return;
        }
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(suggestedProfileName());
        input.setSelectAllOnFocus(true);
        input.setTextColor(color(R.color.text));
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        input.setHintTextColor(color(R.color.muted));
        input.setBackgroundResource(R.drawable.bg_field);
        input.setPadding((int) dp(12), (int) dp(10), (int) dp(12), (int) dp(10));
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT);

        FrameLayout container = new FrameLayout(this);
        int pad = (int) dp(20);
        container.setPadding(pad, (int) dp(4), pad, 0);
        container.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Новый профиль")
                .setView(container)
                .setPositiveButton("Создать", (d, which) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) {
                        setStatus("Название профиля не может быть пустым.", TONE_ERROR);
                        return;
                    }
                    if (profiles.profiles.containsKey(name)) {
                        setStatus("Профиль «" + name + "» уже существует. Введите другое название.",
                                TONE_ERROR);
                        return;
                    }
                    createProfile(name);
                })
                .setNegativeButton("Отмена", null)
                .create();
        dialog.show();
        styleDialogButtons(dialog);
        input.requestFocus();
        input.postDelayed(() -> input.selectAll(), 100);
    }

    private void styleDialogButtons(AlertDialog dialog) {
        if (dialog == null) {
            return;
        }
        Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (positive != null) {
            positive.setAllCaps(false);
        }
        Button negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        if (negative != null) {
            negative.setAllCaps(false);
        }
    }

    private void createProfile(String name) {
        Profiles.Profile fresh = new Profiles.Profile();
        fresh.scalePct = (int) Math.round(scaleStepper.getValue());
        fresh.offsetX = round2(offsetXStepper.getValue());
        fresh.offsetY = round2(offsetYStepper.getValue());
        fresh.feed = round2(feedStepper.getValue());
        fresh.rotations.clear();
        for (Page page : pages) {
            fresh.rotations.put(page.key, page.rotation);
        }
        Page selected = selectedPage();
        if (selected != null) {
            fresh.rotation = selected.rotation;
        } else {
            Profiles.Profile current = profiles.current();
            fresh.rotation = Profiles.normalizeAngle(current.rotation);
        }
        profiles.profiles.put(name, fresh);
        profiles.selected = name;
        profiles.save();
        rebuildProfileSpinner();
        updateControls();
        setStatus("Создан профиль «" + name + "». Меняйте настройки — они сохранятся в него.",
                TONE_SUCCESS);
    }

    private void confirmDeleteProfile() {
        if (printing || importing) {
            return;
        }
        final String name = profiles.selected;
        if (profiles.profiles.size() <= 1) {
            setStatus("Это единственный профиль — его нужно оставить.", TONE_WARNING);
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Удалить профиль")
                .setMessage("Удалить профиль «" + name + "»?")
                .setPositiveButton("Удалить", (d, which) -> deleteCurrentProfile())
                .setNegativeButton("Отмена", null)
                .create();
        dialog.show();
        styleDialogButtons(dialog);
    }

    private void deleteCurrentProfile() {
        if (printing || importing || profiles.profiles.size() <= 1) {
            return;
        }
        String name = profiles.selected;
        profiles.profiles.remove(name);
        if (profiles.profiles.isEmpty()) {
            return;
        }
        String nextName = profiles.profiles.keySet().iterator().next();
        profiles.selected = nextName;
        profiles.save();
        applyProfileValues(profiles.profiles.get(nextName));
        rebuildProfileSpinner();
        rebuildQueue();
        refreshPreview();
        updateControls();
        setStatus("Профиль «" + name + "» удалён. Выбран профиль «" + nextName + "».",
                TONE_NORMAL);
    }

    // ------------------------------------------------------------------ очередь

    private void pickPdf() {
        if (printing || importing) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/pdf");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/pdf"});
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_PICK_PDF);
        } catch (Exception e) {
            setStatus("Не удалось открыть выбор файлов: " + shortMessage(e), TONE_ERROR);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_PDF || resultCode != RESULT_OK || data == null) {
            return;
        }
        final List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) {
                    uris.add(uri);
                }
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (!uris.isEmpty()) {
            importUris(uris);
        }
    }

    private void importUris(final List<Uri> uris) {
        if (importing || printing || destroyed) {
            return;
        }
        importing = true;
        updateControls();
        setStatus("Чтение PDF…", TONE_WARNING);

        final Profiles.Profile profile = profiles.current();
        final int defaultRotation = profile.rotation;
        final Map<String, Integer> rotationMap = new LinkedHashMap<>(profile.rotations);

        importExec.execute(() -> {
            final ImportResult result = importOnBackground(
                    uris, rotationMap, defaultRotation);
            main.post(() -> {
                if (destroyed) {
                    return;
                }
                importing = false;
                if (!result.pages.isEmpty()) {
                    pages.addAll(result.pages);
                    selectedId = result.pages.get(0).id;
                }
                rebuildQueue();
                refreshPreview();
                updateControls();
                int added = result.pages.size();
                if (!result.errors.isEmpty()) {
                    String msg = (added > 0
                            ? "Добавлено страниц: " + added + ". "
                            : "")
                            + "Ошибка: " + result.errors.get(0);
                    setStatus(msg, TONE_ERROR);
                } else if (added > 0) {
                    setStatus("Добавлено страниц: " + added + " из файлов: " + uris.size() + ".",
                            TONE_SUCCESS);
                } else {
                    setStatus("PDF не добавлен.", TONE_ERROR);
                }
            });
        });
    }

    private ImportResult importOnBackground(
            List<Uri> uris, Map<String, Integer> rotationMap, int defaultRotation) {
        ImportResult result = new ImportResult();
        for (Uri uri : uris) {
            if (destroyed || Thread.currentThread().isInterrupted()) {
                break;
            }
            String name = displayName(uri);
            File dest = new File(importsDir,
                    "doc-" + docCounter.incrementAndGet() + "-" + System.nanoTime() + ".pdf");
            try {
                copyUriToFile(uri, dest);
                int count = Renderer.pageCount(dest);
                if (count <= 0) {
                    throw new IOException("в PDF нет страниц");
                }
                for (int i = 0; i < count; i++) {
                    String key = name + "#" + (i + 1);
                    Integer perPage = rotationMap.get(key);
                    int rotation = perPage != null ? perPage : defaultRotation;
                    result.pages.add(new Page(
                            pageIds.incrementAndGet(), name, i, dest, rotation));
                }
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    break;
                }
                result.errors.add(name + ": " + importErrorMessage(e));
            }
        }
        return result;
    }

    private String displayName(Uri uri) {
        String name = null;
        android.database.Cursor cursor = null;
        try {
            cursor = getContentResolver().query(
                    uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    name = cursor.getString(idx);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        if (name == null || name.trim().isEmpty()) {
            name = uri.getLastPathSegment();
            if (name == null) {
                name = "document.pdf";
            } else {
                int slash = name.lastIndexOf('/');
                if (slash >= 0) {
                    name = name.substring(slash + 1);
                }
            }
        }
        return name.trim();
    }

    private void copyUriToFile(Uri uri, File dest) throws IOException, InterruptedException {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) {
            throw new IOException("не удалось открыть файл");
        }
        try (InputStream input = in; OutputStream out = new FileOutputStream(dest)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (destroyed || Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Отменено");
                }
                out.write(buffer, 0, read);
            }
        }
    }

    private static String importErrorMessage(Exception e) {
        String msg = e.getMessage();
        if (msg != null && !msg.trim().isEmpty()) {
            return msg;
        }
        return "не удалось прочитать файл";
    }

    private void rebuildQueue() {
        queueContainer.removeAllViews();
        if (pages.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("Очередь пуста. Нажмите «Выбрать PDF».");
            empty.setTextColor(color(R.color.muted));
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            empty.setPadding((int) dp(4), (int) dp(8), (int) dp(4), (int) dp(8));
            queueContainer.addView(empty, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            queueCount.setText("");
        } else {
            queueCount.setText(pages.size() + " стр.");
            for (final Page page : pages) {
                TextView row = new TextView(this);
                row.setText(page.title());
                row.setSingleLine(true);
                row.setEllipsize(TextUtils.TruncateAt.END);
                row.setTextColor(color(R.color.text));
                row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                row.setPadding((int) dp(12), (int) dp(10), (int) dp(12), (int) dp(10));
                row.setBackgroundResource(page.id == selectedId
                        ? R.drawable.bg_queue_selected : R.drawable.bg_queue_item);
                if (page.id == selectedId) {
                    row.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                }
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = (int) dp(6);
                row.setLayoutParams(lp);
                row.setOnClickListener(v -> {
                    if (printing || importing) {
                        return;
                    }
                    selectPage(page.id);
                });
                queueContainer.addView(row);
            }
        }
        updateControls();
    }

    private void selectPage(int id) {
        if (selectedId == id) {
            return;
        }
        selectedId = id;
        rebuildQueue();
        refreshPreview();
    }

    private void rotateSelected(int delta) {
        if (printing || importing) {
            return;
        }
        Page page = selectedPage();
        if (page == null) {
            return;
        }
        page.rotation = Profiles.normalizeAngle(page.rotation + delta);
        Profiles.Profile prof = profiles.current();
        prof.rotation = page.rotation;
        prof.rotations.put(page.key, page.rotation);
        profiles.save();
        rebuildQueue();
        refreshPreview();
        setStatus("Поворот " + page.rotation + "° сохранён в профиль «"
                + profiles.selected + "».", TONE_NORMAL);
    }

    private void deleteSelected() {
        if (printing || importing) {
            return;
        }
        Page page = selectedPage();
        if (page == null) {
            return;
        }
        int index = pages.indexOf(page);
        pages.remove(page);
        if (pages.isEmpty()) {
            selectedId = 0;
        } else {
            selectedId = pages.get(Math.min(index, pages.size() - 1)).id;
        }
        rebuildQueue();
        refreshPreview();
        setStatus("Страница удалена.", TONE_NORMAL);
    }

    private void clearQueue() {
        if (printing || importing || pages.isEmpty()) {
            return;
        }
        pages.clear();
        selectedId = 0;
        rebuildQueue();
        refreshPreview();
        setStatus("Очередь очищена. Добавьте PDF для печати.", TONE_NORMAL);
    }

    // ------------------------------------------------------------------ предпросмотр

    private void refreshPreview() {
        previewGen++;
        final int gen = previewGen;
        Page page = selectedPage();
        if (page == null) {
            clearPreview();
            previewInfo.setText("Нет страницы");
            return;
        }
        final Profiles.Profile prof = profiles.current();
        final int rotation = page.rotation;
        final int scalePct = prof.scalePct;
        final double ox = prof.offsetX;
        final double oy = prof.offsetY;
        previewInfo.setText("Подготовка предпросмотра…");
        final File file = page.pdfFile;
        final int pageIndex = page.pageNumber;

        previewExec.execute(() -> {
            try {
                final Renderer.Prepared prepared = Renderer.prepare(
                        file, pageIndex, rotation, scalePct, ox, oy);
                main.post(() -> {
                    if (destroyed || gen != previewGen) {
                        prepared.preview.recycle();
                        return;
                    }
                    setPreviewBitmap(prepared.preview);
                    previewInfo.setText(formatPreviewInfo(
                            prepared.height, scalePct, rotation));
                });
            } catch (final Exception e) {
                main.post(() -> {
                    if (destroyed || gen != previewGen) {
                        return;
                    }
                    clearPreview();
                    previewInfo.setText("Ошибка предпросмотра: " + shortMessage(e));
                });
            }
        });
    }

    private void setPreviewBitmap(Bitmap bitmap) {
        Bitmap old = previewBitmap;
        previewBitmap = bitmap;
        previewImage.setImageBitmap(bitmap);
        previewEmpty.setVisibility(View.GONE);
        if (old != null && old != bitmap) {
            old.recycle();
        }
    }

    private void clearPreview() {
        previewImage.setImageDrawable(null);
        if (previewBitmap != null) {
            previewBitmap.recycle();
            previewBitmap = null;
        }
        previewEmpty.setVisibility(View.VISIBLE);
        previewEmpty.setText("Здесь появится страница");
    }

    private String formatPreviewInfo(int heightPx, int scalePct, int rotation) {
        double lengthMm = heightPx / (double) Renderer.DOTS_PER_MM;
        return String.format(Locale.US,
                "Ширина головки 48 мм · %.0f мм длиной · %d %% · поворот %d°",
                lengthMm, scalePct, rotation);
    }

    // ------------------------------------------------------------------ управление

    private void updateControls() {
        if (loadingUi && pages.isEmpty() && previewInfo == null) {
            return;
        }
        boolean busy = printing || importing;
        Page selected = selectedPage();
        boolean hasSelected = selected != null;

        pickPdfButton.setEnabled(!busy);
        scaleStepper.setEnabled(!busy);
        offsetXStepper.setEnabled(!busy);
        offsetYStepper.setEnabled(!busy);
        feedStepper.setEnabled(!busy);
        profileSpinner.setEnabled(!busy);
        newProfileButton.setEnabled(!busy);
        deleteProfileButton.setEnabled(!busy && profiles.profiles.size() > 1);
        rotateCcwButton.setEnabled(!busy && hasSelected);
        rotateCwButton.setEnabled(!busy && hasSelected);
        deleteButton.setEnabled(!busy && hasSelected);
        clearButton.setEnabled(!busy && !pages.isEmpty());

        boolean canPrint = !busy && !pages.isEmpty();
        printButton.setEnabled(canPrint);
        if (printing) {
            printButton.setText("Печать…");
        } else if (pages.isEmpty()) {
            printButton.setText("Печать");
        } else {
            printButton.setText("Печать (" + pages.size() + ")");
        }

        if (connPill != null) {
            connPill.setAlpha(busy ? 0.6f : 1f);
        }
    }

    // ------------------------------------------------------------------ подключение MX11

    private boolean hasBtPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            // Подключение идёт напрямую по известному адресу MX11 — сканирование
            // не используется, поэтому требуется только BLUETOOTH_CONNECT.
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void requestBtPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT
            }, REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSIONS) {
            return;
        }
        if (hasBtPermissions()) {
            if (printer != null && !printing && !printer.isConnected()
                    && !"connecting".equals(printer.getState())) {
                printer.connect();
            }
        } else {
            pendingPrint = false;
            setStatus("Без разрешения Bluetooth принтер не найти. Нажмите на индикатор связи, чтобы запросить снова.",
                    TONE_ERROR);
        }
    }

    private void onConnPillClick() {
        if (printing || importing || printer == null) {
            return;
        }
        if (!hasBtPermissions()) {
            setStatus("Для связи с принтером нужны разрешения Bluetooth.", TONE_WARNING);
            requestBtPermissions();
            return;
        }
        String st = printer.getState();
        if ("connected".equals(st)) {
            setStatus("MX11 на связи — можно печатать.", TONE_NORMAL);
            return;
        }
        if ("connecting".equals(st)) {
            setStatus("Идёт поиск и подключение MX11…", TONE_NORMAL);
            return;
        }
        pendingPrint = false;
        setStatus("Проверка подключения MX11…", TONE_NORMAL);
        if (!printer.isAdapterEnabled()) {
            setStatus("Bluetooth выключен — включите его и нажмите на индикатор связи.",
                    TONE_ERROR);
            return;
        }
        printer.connect();
    }

    private void updateConnPill() {
        if (connPill == null || printer == null) {
            return;
        }
        String st = printer.getState();
        String text;
        int textColor;
        int fill;
        int stroke;
        int state;
        if (printing) {
            text = "●  Печать…";
            textColor = color(R.color.accent);
            fill = color(R.color.panel);
            stroke = color(R.color.border_accent);
        } else if ("connected".equals(st)) {
            text = "●  Подключено";
            textColor = color(R.color.success);
            fill = color(R.color.pill_ok_bg);
            stroke = color(R.color.pill_ok_border);
        } else if ("connecting".equals(st)) {
            text = "●  Подключение…";
            textColor = color(R.color.warning);
            fill = color(R.color.pill_wait_bg);
            stroke = color(R.color.pill_wait_border);
        } else {
            text = "●  Не подключено";
            textColor = color(R.color.danger);
            fill = color(R.color.panel);
            stroke = color(R.color.pill_err_border);
        }
        GradientDrawable pill = new GradientDrawable();
        pill.setShape(GradientDrawable.RECTANGLE);
        pill.setColor(fill);
        pill.setCornerRadius(dp(18));
        pill.setStroke((int) Math.max(1, dp(1)), stroke);
        connPill.setBackground(pill);
        connPill.setText(text);
        connPill.setTextColor(textColor);
        connPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        connPill.setPadding((int) dp(12), (int) dp(7), (int) dp(12), (int) dp(7));
        connPill.setContentDescription("Состояние связи MX11: " + text.replace("●", "").trim());
    }

    @Override
    public void onStateChanged(final String state, final String detail) {
        runOnUiThread(() -> {
            if (destroyed) {
                return;
            }
            updateConnPill();
            if ("connected".equals(state)) {
                if (pendingPrint && !printing && !importing) {
                    pendingPrint = false;
                    beginPrint();
                }
            } else if ("disconnected".equals(state)) {
                if (pendingPrint) {
                    pendingPrint = false;
                    String reason = detail == null || detail.isEmpty()
                            ? "Не удалось подключиться к MX11"
                            : detail;
                    setStatus(reason + ". Проверьте, что принтер включён и находится рядом, затем повторите печать.",
                            TONE_ERROR);
                } else if (!printing && detail != null && !detail.isEmpty()) {
                    setStatus(detail, TONE_WARNING);
                }
            }
        });
    }

    // ------------------------------------------------------------------ печать

    private void onPrintClick() {
        if (printing || importing || pages.isEmpty() || printer == null) {
            return;
        }
        if (!hasBtPermissions()) {
            pendingPrint = true;
            setStatus("Для печати нужны разрешения Bluetooth — подтвердите запрос.",
                    TONE_WARNING);
            requestBtPermissions();
            return;
        }
        if (printer.isConnected()) {
            beginPrint();
            return;
        }
        pendingPrint = true;
        setStatus("Подключение к MX11 — печать начнётся автоматически…", TONE_WARNING);
        if ("connecting".equals(printer.getState())) {
            updateConnPill();
            return;
        }
        if (!printer.isAdapterEnabled()) {
            pendingPrint = false;
            setStatus("Bluetooth выключен — включите его и повторите печать.", TONE_ERROR);
            return;
        }
        printer.connect();
    }

    private void beginPrint() {
        if (printing || importing || destroyed || printer == null || !printer.isConnected()) {
            return;
        }
        if (pages.isEmpty()) {
            return;
        }
        final PrintSettings settings = new PrintSettings(profiles.current());
        final List<PrintItem> items = new ArrayList<>();
        for (Page p : pages) {
            items.add(new PrintItem(p.pdfFile, p.pageNumber, p.rotation, p.title()));
        }
        final int feedLines = (int) Math.round(settings.feed * Renderer.DOTS_PER_MM);

        printing = true;
        pendingPrint = false;
        printer.setPrinting(true);
        updateControls();
        updateConnPill();
        setStatus("Печать: 0 из " + items.size() + "…", TONE_NORMAL);

        printExec.execute(() -> {
            int done = 0;
            try {
                for (int i = 0; i < items.size(); i++) {
                    if (destroyed) {
                        return;
                    }
                    final PrintItem item = items.get(i);
                    final int number = i + 1;
                    final int total = items.size();
                    main.post(() -> {
                        if (!destroyed) {
                            setStatus("Печать " + number + " из " + total + ": " + item.title,
                                    TONE_NORMAL);
                        }
                    });
                    if (!printer.isConnected()) {
                        throw new IOException("MX11 не подключён или связь потеряна");
                    }
                    Renderer.Prepared prepared = Renderer.prepare(
                            item.pdfFile, item.pageNumber, item.rotation,
                            settings.scalePct, settings.offsetX, settings.offsetY);
                    try {
                        if (!printer.isConnected()) {
                            throw new IOException("MX11 не подключён или связь потеряна");
                        }
                        printer.printRows(prepared.rows, feedLines);
                    } finally {
                        prepared.preview.recycle();
                    }
                    done++;
                    final int finished = done;
                    main.post(() -> {
                        if (!destroyed) {
                            setStatus("Готово " + finished + " из " + total + ": " + item.title,
                                    TONE_SUCCESS);
                        }
                    });
                }
                final int finished = done;
                main.post(() -> finishPrint(true, finished, items.size(), null));
            } catch (Exception e) {
                final int finished = done;
                final String message = friendlyPrintError(e);
                main.post(() -> finishPrint(false, finished, items.size(), message));
            }
        });
    }

    private void finishPrint(boolean ok, int done, int total, String error) {
        if (destroyed) {
            return;
        }
        printing = false;
        if (printer != null) {
            printer.setPrinting(false);
        }
        updateConnPill();
        updateControls();
        if (ok) {
            setStatus("Готово: отправлено на печать страниц — " + total + ".", TONE_SUCCESS);
        } else {
            String prefix = done > 0 ? " (готово " + done + " из " + total + ")" : "";
            setStatus("Ошибка печати" + prefix + ": " + error, TONE_ERROR);
        }
        if (printer != null && !printer.isConnected() && !printing
                && hasBtPermissions()) {
            printer.connect();
        }
    }

    private String friendlyPrintError(Exception e) {
        String msg = e.getMessage();
        if (msg == null) {
            msg = "";
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        if (lower.contains("связь") || lower.contains("не подключ")
                || lower.contains("not connected")) {
            return "MX11 не подключён или связь потеряна. Проверьте индикатор связи и повторите.";
        }
        if (lower.contains("не принимает") || lower.contains("not accepting")) {
            return "Принтер не принимает данные — выключите и включите MX11, затем повторите печать.";
        }
        if (lower.contains("не отвечает") || lower.contains("timeout")) {
            return "Принтер не отвечает. Проверьте, что он включён и рядом, затем повторите.";
        }
        if (e instanceof SecurityException) {
            return "Нет разрешения Bluetooth.";
        }
        if (msg.trim().isEmpty()) {
            return "не удалось отправить страницу на принтер";
        }
        return msg;
    }

    @Override
    public void onBackPressed() {
        if (printing) {
            Toast.makeText(this, "Идёт печать — дождитесь завершения.", Toast.LENGTH_SHORT).show();
            return;
        }
        super.onBackPressed();
    }

    private static String shortMessage(Exception e) {
        String msg = e.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            return e.getClass().getSimpleName();
        }
        return msg;
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
