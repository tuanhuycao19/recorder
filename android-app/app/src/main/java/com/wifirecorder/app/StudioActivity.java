package com.wifirecorder.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.ToggleButton;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Phòng thu trên điện thoại: ghi nhiều track, nhập nhạc, dịch track khớp nhịp, xuất mix / từng track. */
public class StudioActivity extends Activity implements StudioEngine.Listener, TimelineView.Listener {
    private static final int REQ_IMPORT = 10;
    private static final int REQ_MIC = 11;
    private static final int REQ_STORAGE = 12;
    private static final String P_LAST = "studio_last";
    private static final String P_LATENCY = "studio_latency_ms";
    private static final String P_STEP = "studio_step";
    private static final String P_OVERDUB = "studio_overdub";
    private static final String P_MODE = "studio_mode";
    private static final String P_CHAN = "studio_channels";

    private static final int[] STEPS_MS = {1, 5, 10, 20, 50, 100, 500, 1000};
    private static final String[] MODE_LABELS = {"Tự động", "Micro thường", "Micro quay phim",
            "Giọng nói (ít xử lý)", "Không xử lý (thô)"};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private StudioEngine engine;
    private StudioProject project;
    private TimelineView timeline;
    private TextView timeText, emptyHint, trackName, gainText, offsetText;
    private Button projectBtn, playBtn, recBtn, rememberBtn;
    private ProgressBar levelBar;
    private View trackPanel;
    private ToggleButton muteBtn, soloBtn;
    private SeekBar gainBar;
    private Spinner deviceSpinner, modeSpinner, chanSpinner, stepSpinner;
    private CheckBox overdubCheck;
    private final List<AudioDeviceInfo> devices = new ArrayList<>();
    private AudioDeviceCallback deviceCallback;
    private Runnable pendingAfterPermission;
    private AlertDialog busyDialog;
    private boolean updatingUi;
    // ---- lời bài hát
    private View lyricsPanel;
    private ScrollView lyricsScroll;
    private TextView lyricsText;
    private Spinner lyricsScrollSpinner;
    private Lyrics lyrics = Lyrics.parse("");
    private String lyricsRaw = "";
    private int lyricsLine = -2;
    private float lyricsScrollAcc;
    private static final String P_LYR_SIZE = "studio_lyrics_size";
    private static final String P_LYR_SPEED = "studio_lyrics_speed";
    private static final float[] LYR_SPEEDS = {0f, 14f, 28f, 50f};   // dp mỗi giây
    private TextView busyText;

    // ================================================================== vòng đời
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_studio);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        engine = new StudioEngine(this);
        timeline = findViewById(R.id.timeline);
        timeText = findViewById(R.id.timeText);
        emptyHint = findViewById(R.id.emptyHint);
        projectBtn = findViewById(R.id.projectBtn);
        playBtn = findViewById(R.id.playBtn);
        recBtn = findViewById(R.id.recBtn);
        levelBar = findViewById(R.id.levelBar);
        trackPanel = findViewById(R.id.trackPanel);
        trackName = findViewById(R.id.trackName);
        muteBtn = findViewById(R.id.muteBtn);
        soloBtn = findViewById(R.id.soloBtn);
        gainBar = findViewById(R.id.gainBar);
        gainText = findViewById(R.id.gainText);
        offsetText = findViewById(R.id.offsetText);
        rememberBtn = findViewById(R.id.rememberBtn);
        deviceSpinner = findViewById(R.id.deviceSpinner);
        modeSpinner = findViewById(R.id.modeSpinner);
        chanSpinner = findViewById(R.id.chanSpinner);
        stepSpinner = findViewById(R.id.stepSpinner);
        overdubCheck = findViewById(R.id.overdubCheck);

        SharedPreferences p = prefs();
        modeSpinner.setAdapter(adapter(MODE_LABELS));
        modeSpinner.setSelection(p.getInt(P_MODE, 0));
        modeSpinner.setOnItemSelectedListener(onSelect(i -> prefs().edit().putInt(P_MODE, i).apply()));
        chanSpinner.setAdapter(adapter(new String[]{"Mono", "Stereo"}));
        chanSpinner.setSelection(p.getInt(P_CHAN, 1) == 2 ? 1 : 0);
        chanSpinner.setOnItemSelectedListener(onSelect(i -> prefs().edit().putInt(P_CHAN, i + 1).apply()));
        String[] stepLabels = new String[STEPS_MS.length];
        int stepSel = 2;
        for (int i = 0; i < STEPS_MS.length; i++) {
            stepLabels[i] = "Bước " + STEPS_MS[i] + " ms";
            if (STEPS_MS[i] == p.getInt(P_STEP, 10)) stepSel = i;
        }
        stepSpinner.setAdapter(adapter(stepLabels));
        stepSpinner.setSelection(stepSel);
        stepSpinner.setOnItemSelectedListener(onSelect(i -> prefs().edit().putInt(P_STEP, STEPS_MS[i]).apply()));
        overdubCheck.setChecked(p.getBoolean(P_OVERDUB, true));
        overdubCheck.setOnCheckedChangeListener((b, v) -> prefs().edit().putBoolean(P_OVERDUB, v).apply());
        refreshDevices();

        projectBtn.setOnClickListener(this::showProjectMenu);
        findViewById(R.id.importBtn).setOnClickListener(v -> startImport());
        findViewById(R.id.exportBtn).setOnClickListener(v -> showExportDialog(null));
        findViewById(R.id.settingsBtn).setOnClickListener(v -> showLatencyDialog());
        findViewById(R.id.homeBtn).setOnClickListener(v -> {
            timeline.cursor = 0;
            timeline.x0 = 0;
            onCursorChanged(0);
            timeline.invalidate();
        });
        playBtn.setOnClickListener(v -> togglePlay());
        recBtn.setOnClickListener(v -> toggleRecord());
        findViewById(R.id.zoomInBtn).setOnClickListener(v -> timeline.zoomAround(1.6f, timeline.getWidth() / 2f));
        findViewById(R.id.zoomOutBtn).setOnClickListener(v -> timeline.zoomAround(1 / 1.6f, timeline.getWidth() / 2f));

        muteBtn.setOnCheckedChangeListener((b, v) -> changeSelected(t -> t.mute = v, b));
        soloBtn.setOnCheckedChangeListener((b, v) -> changeSelected(t -> t.solo = v, b));
        gainBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                float db = progress / 10f - 24f;
                gainText.setText(String.format(Locale.US, "Âm lượng %+.1f dB", db));
                if (fromUser && timeline.selected != null) {
                    timeline.selected.gainDb = db;
                    timeline.invalidate();
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                saveProject();
            }
        });
        setupRepeat(findViewById(R.id.nudgeLeftBtn), -1);
        setupRepeat(findViewById(R.id.nudgeRightBtn), +1);
        rememberBtn.setOnClickListener(v -> rememberLatency());
        findViewById(R.id.trackMenuBtn).setOnClickListener(this::showTrackMenu);
        trackName.setOnClickListener(v -> renameTrack());
        setupLyrics();

        openLastOrCreate();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(ticker);
        AudioManager am = getSystemService(AudioManager.class);
        deviceCallback = new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                refreshDevices();
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                refreshDevices();
            }
        };
        am.registerAudioDeviceCallback(deviceCallback, handler);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        if (deviceCallback != null) getSystemService(AudioManager.class).unregisterAudioDeviceCallback(deviceCallback);
        super.onPause();
    }

    @Override
    protected void onStop() {
        // Android không cho app nền dùng micro: dừng ghi/phát khi rời màn hình
        if (engine.isRecording()) {
            engine.stopRecording();
            Toast.makeText(this, "Đã dừng ghi vì app bị ẩn", Toast.LENGTH_LONG).show();
        } else if (engine.isPlaying()) {
            engine.stopPlayback();
            updateTransport();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        engine.stopAll();
        if (project != null) project.close();
        super.onDestroy();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(RecorderService.PREFS, MODE_PRIVATE);
    }

    private ArrayAdapter<String> adapter(String[] items) {
        ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return a;
    }

    private interface IntCb {
        void call(int v);
    }

    private static AdapterView.OnItemSelectedListener onSelect(IntCb cb) {
        return new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                cb.call(position);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        };
    }

    // ================================================================== dự án
    private void openLastOrCreate() {
        File root = StudioProject.rootDir(this);
        String last = prefs().getString(P_LAST, null);
        try {
            if (last != null && new File(last, StudioProject.META).exists()) {
                setProject(StudioProject.load(new File(last)));
                return;
            }
            List<File> all = StudioProject.list(root);
            if (!all.isEmpty()) {
                setProject(StudioProject.load(all.get(0)));
                return;
            }
            setProject(StudioProject.create(root, "Bài hát 1"));
        } catch (Exception e) {
            toast("Lỗi mở dự án: " + e.getMessage());
            try {
                setProject(StudioProject.create(root, "Bài hát mới"));
            } catch (Exception e2) {
                toast("Không tạo được dự án: " + e2.getMessage());
            }
        }
    }

    private void setProject(StudioProject p) {
        engine.stopAll();
        if (project != null && project != p) project.close();
        project = p;
        engine.setProject(p);
        timeline.bind(p, engine, this);
        prefs().edit().putString(P_LAST, p.dir.getAbsolutePath()).apply();
        projectBtn.setText("📁 " + p.name);
        computePeaksAsync(p.snapshot());
        loadLyrics();
        onTrackSelected(null);
        timeline.post(timeline::zoomFit);
        refreshEmpty();
        updateTransport();
    }

    private void computePeaksAsync(List<StudioTrack> ts) {
        new Thread(() -> {
            for (StudioTrack t : ts) {
                t.computePeaks();
                timeline.postInvalidate();
            }
        }, "peaks").start();
    }

    private void saveProject() {
        try {
            project.save();
        } catch (Exception e) {
            toast("Lỗi lưu dự án: " + e.getMessage());
        }
    }

    private void refreshEmpty() {
        emptyHint.setVisibility(project.snapshot().isEmpty() && !engine.isRecording() ? View.VISIBLE : View.GONE);
    }

    private void showProjectMenu(View anchor) {
        if (busy()) return;
        PopupMenu m = new PopupMenu(this, anchor);
        m.getMenu().add("Dự án mới");
        m.getMenu().add("Mở dự án khác...");
        m.getMenu().add("Đổi tên dự án");
        m.getMenu().add("Xoá dự án này");
        m.setOnMenuItemClickListener(item -> {
            String t = item.getTitle().toString();
            if (t.startsWith("Dự án mới")) {
                askText("Dự án mới", "Bài hát " + (StudioProject.list(StudioProject.rootDir(this)).size() + 1), name -> {
                    try {
                        setProject(StudioProject.create(StudioProject.rootDir(this), name));
                    } catch (Exception e) {
                        toast(e.getMessage());
                    }
                });
            } else if (t.startsWith("Mở")) {
                openProjectDialog();
            } else if (t.startsWith("Đổi tên")) {
                askText("Đổi tên dự án", project.name, name -> {
                    project.name = name;
                    saveProject();
                    projectBtn.setText("📁 " + name);
                });
            } else {
                new AlertDialog.Builder(this).setTitle("Xoá dự án \"" + project.name + "\"?")
                        .setMessage("Mọi track của dự án sẽ bị xoá khỏi điện thoại (file đã xuất vẫn giữ).")
                        .setPositiveButton("Xoá", (d, w) -> {
                            engine.stopAll();
                            project.deleteAll();
                            prefs().edit().remove(P_LAST).apply();
                            project = null;
                            openLastOrCreate();
                        }).setNegativeButton("Huỷ", null).show();
            }
            return true;
        });
        m.show();
    }

    private void openProjectDialog() {
        List<File> dirs = StudioProject.list(StudioProject.rootDir(this));
        String[] names = new String[dirs.size()];
        for (int i = 0; i < names.length; i++) names[i] = StudioProject.readName(dirs.get(i));
        new AlertDialog.Builder(this).setTitle("Mở dự án").setItems(names, (d, i) -> {
            try {
                setProject(StudioProject.load(dirs.get(i)));
            } catch (Exception e) {
                toast("Lỗi mở dự án: " + e.getMessage());
            }
        }).setNegativeButton("Huỷ", null).show();
    }

    // ================================================================== phát / ghi
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (project != null) {
                int rate = project.sampleRate;
                long pos;
                if (engine.isRecording()) {
                    pos = engine.liveStart + engine.recordedFrames();
                    timeline.ensureVisible(pos);
                } else if (engine.isPlaying() && engine.playPosition() >= 0) {
                    pos = engine.playPosition();
                    timeline.ensureVisible(pos);
                } else {
                    pos = timeline.cursor;
                }
                timeText.setText(StudioMath.formatTime(pos, rate, true));
                levelBar.setProgress(engine.isRecording() ? (int) (engine.level * 1000) : 0);
                engine.level *= 0.9f;
                if (engine.isPlaying() || engine.isRecording()) timeline.invalidate();
                updateLyrics(pos * 1000L / rate);
            }
            handler.postDelayed(this, 33);
        }
    };

    private void togglePlay() {
        if (engine.isRecording()) return;
        if (engine.isPlaying()) {
            engine.stopPlayback();
        } else if (!engine.play(timeline.cursor, project.snapshot())) {
            toast(project.snapshot().isEmpty() ? "Chưa có track nào" : "Con trỏ đang ở sau điểm cuối — bấm ⏮");
        }
        updateTransport();
    }

    private void updateTransport() {
        boolean rec = engine.isRecording();
        playBtn.setText(engine.isPlaying() && !rec ? "⏸" : "▶");
        recBtn.setText(rec ? "■ Dừng" : "●");
        playBtn.setEnabled(!rec);
        deviceSpinner.setEnabled(!rec);
        modeSpinner.setEnabled(!rec);
        chanSpinner.setEnabled(!rec);
        overdubCheck.setEnabled(!rec);
        trackPanel.setAlpha(rec ? 0.5f : 1f);
    }

    private void toggleRecord() {
        if (engine.isRecording()) {
            engine.stopRecording();
            recBtn.setEnabled(false);   // bật lại khi xử lý xong file
            return;
        }
        RecorderService svc = RecorderService.get();
        if (svc != null && svc.recording) {
            toast("Micro đang được dùng cho chế độ ghi qua WiFi");
            return;
        }
        withPermission(Manifest.permission.RECORD_AUDIO, REQ_MIC, this::startRecording);
    }

    private void startRecording() {
        StudioEngine.RecordConfig cfg = new StudioEngine.RecordConfig();
        cfg.source = micSource(modeSpinner.getSelectedItemPosition());
        int di = deviceSpinner.getSelectedItemPosition();
        cfg.device = di > 0 && di - 1 < devices.size() ? devices.get(di - 1) : null;
        cfg.channels = chanSpinner.getSelectedItemPosition() == 1 ? 2 : 1;
        cfg.latencyMs = prefs().getFloat(P_LATENCY, 0f);
        cfg.overdub = overdubCheck.isChecked();
        if (engine.startRecording(cfg, timeline.cursor, project.snapshot())) {
            emptyHint.setVisibility(View.GONE);
            if (cfg.overdub && !project.snapshot().isEmpty()) {
                toast("Đang ghi kèm nhạc — nên đeo tai nghe có dây");
            }
        }
        updateTransport();
    }

    private int micSource(int mode) {
        switch (mode) {
            case 1:
                return MediaRecorder.AudioSource.MIC;
            case 2:
                return MediaRecorder.AudioSource.CAMCORDER;
            case 3:
                return MediaRecorder.AudioSource.VOICE_RECOGNITION;
            case 4:
                return MediaRecorder.AudioSource.UNPROCESSED;
            default:
                String unp = getSystemService(AudioManager.class)
                        .getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED);
                return "true".equals(unp) ? MediaRecorder.AudioSource.UNPROCESSED : MediaRecorder.AudioSource.MIC;
        }
    }

    private void refreshDevices() {
        AudioManager am = getSystemService(AudioManager.class);
        String prev = deviceSpinner.getSelectedItem() == null ? null : deviceSpinner.getSelectedItem().toString();
        devices.clear();
        List<String> labels = new ArrayList<>();
        labels.add("Micro mặc định");
        int builtin = 0;
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            String name;
            switch (d.getType()) {
                case AudioDeviceInfo.TYPE_BUILTIN_MIC:
                    name = "Micro trong máy " + (++builtin);
                    break;
                case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                    name = "Micro tai nghe có dây";
                    break;
                case AudioDeviceInfo.TYPE_USB_DEVICE:
                case AudioDeviceInfo.TYPE_USB_HEADSET:
                case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                    name = "Micro USB: " + d.getProductName();
                    break;
                case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                    name = "Bluetooth: " + d.getProductName() + " (chất lượng thấp)";
                    break;
                default:
                    continue;   // bỏ thiết bị thoại / nội bộ
            }
            devices.add(d);
            labels.add(name);
        }
        deviceSpinner.setAdapter(adapter(labels.toArray(new String[0])));
        int idx = prev == null ? -1 : labels.indexOf(prev);
        deviceSpinner.setSelection(Math.max(0, idx));
    }

    // ---- callback của engine
    @Override
    public void onPlaybackEnded() {
        updateTransport();
        timeline.invalidate();
    }

    @Override
    public void onRecordingDone(File wav, long offset, boolean timed, String note) {
        recBtn.setEnabled(true);
        try {
            int n = project.snapshot().size() + 1;
            StudioTrack t = project.addTrack(wav, "Ghi âm " + n, offset);
            t.recOffset = offset;
            saveProject();
            computePeaksAsync(Collections.singletonList(t));
            timeline.selected = t;
            onTrackSelected(t);
            if (!note.isEmpty()) toast(note);
            else if (timed) toast("Đã ghi xong — tự căn theo nhạc. Lệch thì chỉnh bằng ◀ ▶");
        } catch (Exception e) {
            toast("Lỗi lưu bản ghi: " + e.getMessage());
        }
        refreshEmpty();
        updateTransport();
        timeline.invalidate();
    }

    @Override
    public void onError(String message) {
        recBtn.setEnabled(true);
        toast(message);
        updateTransport();
        refreshEmpty();
    }

    // ================================================================== track đang chọn
    @Override
    public void onCursorChanged(long frame) {
        if (engine.isPlaying()) {   // chạm khi đang phát → phát từ vị trí mới
            engine.play(frame, project.snapshot());
        }
    }

    @Override
    public void onTrackSelected(StudioTrack t) {
        timeline.selected = t;
        trackPanel.setVisibility(t == null ? View.GONE : View.VISIBLE);
        if (t == null) return;
        trackName.setText("✎ " + t.name);
        updatingUi = true;
        muteBtn.setChecked(t.mute);
        soloBtn.setChecked(t.solo);
        gainBar.setProgress(Math.round((t.gainDb + 24f) * 10));
        updatingUi = false;
        gainText.setText(String.format(Locale.US, "Âm lượng %+.1f dB", t.gainDb));
        updateOffsetText();
    }

    private interface TrackChange {
        void apply(StudioTrack t);
    }

    private void changeSelected(TrackChange c, @SuppressWarnings("unused") CompoundButton source) {
        StudioTrack t = timeline.selected;
        if (t == null || updatingUi) return;   // bỏ qua thay đổi do code gây ra
        c.apply(t);
        saveProject();
        timeline.invalidate();
        if (engine.isPlaying()) engine.play(engine.playPosition(), project.snapshot());
    }

    private void updateOffsetText() {
        StudioTrack t = timeline.selected;
        if (t == null) return;
        int rate = project.sampleRate;
        String pos = (t.offset < 0 ? "-" : "") + StudioMath.formatTime(Math.abs(t.offset), rate, true).substring(3);
        String moved = "";
        boolean changed = t.recOffset != Long.MIN_VALUE && t.offset != t.recOffset;
        if (changed) moved = String.format(Locale.US, "  (đã dịch %+.0f ms)", StudioMath.framesToMs(t.offset - t.recOffset, rate));
        offsetText.setText("Vị trí " + pos + moved);
        rememberBtn.setVisibility(changed ? View.VISIBLE : View.GONE);
    }

    private void nudge(int dir) {
        StudioTrack t = timeline.selected;
        if (t == null || engine.isRecording()) return;
        int ms = STEPS_MS[Math.max(0, stepSpinner.getSelectedItemPosition())];
        t.offset += dir * StudioMath.msToFrames(ms, project.sampleRate);
        updateOffsetText();
        timeline.invalidate();
    }

    /** Nút ◀ ▶: bấm = 1 bước, giữ = lặp liên tục. */
    private void setupRepeat(View btn, int dir) {
        final Runnable[] rep = new Runnable[1];
        rep[0] = () -> {
            nudge(dir);
            handler.postDelayed(rep[0], 90);
        };
        btn.setOnTouchListener((v, ev) -> {
            switch (ev.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    v.setPressed(true);
                    nudge(dir);
                    handler.postDelayed(rep[0], 450);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.setPressed(false);
                    handler.removeCallbacks(rep[0]);
                    saveProject();
                    if (engine.isPlaying()) engine.play(engine.playPosition(), project.snapshot());
                    return true;
                default:
                    return true;
            }
        });
    }

    private void rememberLatency() {
        StudioTrack t = timeline.selected;
        if (t == null || t.recOffset == Long.MIN_VALUE) return;
        double delta = StudioMath.framesToMs(t.recOffset - t.offset, project.sampleRate);   // dịch sớm → tăng bù trễ
        float now = (float) (prefs().getFloat(P_LATENCY, 0f) + delta);
        prefs().edit().putFloat(P_LATENCY, now).apply();
        t.recOffset = t.offset;
        saveProject();
        updateOffsetText();
        timeline.invalidate();
        toast(String.format(Locale.US, "Đã lưu bù trễ: %.0f ms — các lần ghi sau sẽ tự khớp", now));
    }

    private void showTrackMenu(View anchor) {
        StudioTrack t = timeline.selected;
        if (t == null || busy()) return;
        PopupMenu m = new PopupMenu(this, anchor);
        m.getMenu().add("Đổi tên");
        m.getMenu().add("Đặt track tại con trỏ");
        m.getMenu().add("Đưa track về 0:00");
        m.getMenu().add("Xuất track này...");
        m.getMenu().add("Xoá track");
        m.setOnMenuItemClickListener(item -> {
            String s = item.getTitle().toString();
            if (s.startsWith("Đổi tên")) renameTrack();
            else if (s.startsWith("Đặt")) moveTrackTo(t, timeline.cursor);
            else if (s.startsWith("Đưa")) moveTrackTo(t, 0);
            else if (s.startsWith("Xuất")) showExportDialog(t);
            else {
                new AlertDialog.Builder(this).setTitle("Xoá \"" + t.name + "\"?")
                        .setPositiveButton("Xoá", (d, w) -> {
                            engine.stopPlayback();
                            try {
                                project.removeTrack(t);
                            } catch (Exception e) {
                                toast(e.getMessage());
                            }
                            onTrackSelected(null);
                            refreshEmpty();
                            updateTransport();
                            timeline.invalidate();
                        }).setNegativeButton("Huỷ", null).show();
            }
            return true;
        });
        m.show();
    }

    private void moveTrackTo(StudioTrack t, long frame) {
        t.offset = frame;
        saveProject();
        updateOffsetText();
        timeline.invalidate();
    }

    private void renameTrack() {
        StudioTrack t = timeline.selected;
        if (t == null) return;
        askText("Đổi tên track", t.name, name -> {
            t.name = name;
            saveProject();
            onTrackSelected(t);
            timeline.invalidate();
        });
    }

    // ================================================================== lời bài hát
    private void setupLyrics() {
        lyricsPanel = findViewById(R.id.lyricsPanel);
        lyricsScroll = findViewById(R.id.lyricsScroll);
        lyricsText = findViewById(R.id.lyricsText);
        lyricsScrollSpinner = findViewById(R.id.lyricsScrollSpinner);
        lyricsText.setTextSize(prefs().getFloat(P_LYR_SIZE, 24f));
        lyricsScrollSpinner.setAdapter(adapter(new String[]{"Tự cuộn: tắt", "Tự cuộn: chậm", "Tự cuộn: vừa",
                "Tự cuộn: nhanh"}));
        lyricsScrollSpinner.setSelection(prefs().getInt(P_LYR_SPEED, 0));
        lyricsScrollSpinner.setOnItemSelectedListener(onSelect(i -> prefs().edit().putInt(P_LYR_SPEED, i).apply()));
        findViewById(R.id.lyricsBtn).setOnClickListener(v -> {
            if (lyricsPanel.getVisibility() == View.VISIBLE) {
                lyricsPanel.setVisibility(View.GONE);
            } else {
                lyricsPanel.setVisibility(View.VISIBLE);
                if (lyricsRaw.trim().isEmpty()) editLyrics();
            }
        });
        findViewById(R.id.lyricsCloseBtn).setOnClickListener(v -> lyricsPanel.setVisibility(View.GONE));
        findViewById(R.id.lyricsEditBtn).setOnClickListener(v -> editLyrics());
        findViewById(R.id.lyricsSmallerBtn).setOnClickListener(v -> changeLyricsSize(-2));
        findViewById(R.id.lyricsBiggerBtn).setOnClickListener(v -> changeLyricsSize(+2));
        // chạm vào một câu (lời có mốc thời gian) → đặt con trỏ tới câu đó
        lyricsText.setOnTouchListener((v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_UP && lyrics.timed && !engine.isRecording()
                    && lyricsText.getLayout() != null) {
                int line = lyricsText.getLayout().getLineForVertical((int) ev.getY() - lyricsText.getTotalPaddingTop());
                int off = lyricsText.getLayout().getLineStart(line);
                for (Lyrics.Line l : lyrics.lines) {
                    if (off >= l.start && off <= l.end) {
                        long f = StudioMath.msToFrames(l.timeMs, project.sampleRate);
                        timeline.cursor = f;
                        timeline.ensureVisible(f);
                        onCursorChanged(f);
                        timeline.invalidate();
                        break;
                    }
                }
            }
            return false;
        });
    }

    private File lyricsFile() {
        return new File(project.dir, "lyrics.txt");
    }

    private void loadLyrics() {
        try {
            File f = lyricsFile();
            lyricsRaw = f.exists() ? StudioProject.readText(f) : "";
        } catch (Exception e) {
            lyricsRaw = "";
        }
        renderLyrics();
    }

    private void renderLyrics() {
        lyrics = Lyrics.parse(lyricsRaw);
        lyricsLine = -2;
        lyricsScrollSpinner.setVisibility(lyrics.timed ? View.GONE : View.VISIBLE);
        if (lyrics.display.trim().isEmpty()) {
            lyricsText.setText("Chưa có lời — bấm ✎ Sửa lời để dán lời bài hát");
        } else {
            lyricsText.setText(lyrics.display);
        }
        lyricsScroll.scrollTo(0, 0);
    }

    private void editLyrics() {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        e.setMinLines(8);
        e.setMaxLines(14);
        e.setGravity(android.view.Gravity.TOP);
        e.setText(lyricsRaw);
        e.setHint("Dán lời bài hát vào đây.\n\nMẹo: dùng định dạng LRC, ví dụ\n[00:12.50] Câu hát đầu tiên\n"
                + "để dòng đang hát tự sáng lên theo nhạc.");
        new AlertDialog.Builder(this).setTitle("Lời bài hát").setView(e)
                .setPositiveButton("Lưu", (d, w) -> saveLyrics(e.getText().toString()))
                .setNeutralButton("Xoá hết", (d, w) -> saveLyrics(""))
                .setNegativeButton("Huỷ", null).show();
    }

    private void saveLyrics(String text) {
        lyricsRaw = text;
        try (java.io.OutputStream os = new java.io.FileOutputStream(lyricsFile())) {
            os.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ex) {
            toast("Không lưu được lời: " + ex.getMessage());
        }
        renderLyrics();
        if (lyrics.timed) toast("Lời có mốc thời gian — dòng đang hát sẽ tự sáng và cuộn theo nhạc");
    }

    private void changeLyricsSize(int delta) {
        float sp = Math.max(14f, Math.min(48f, prefs().getFloat(P_LYR_SIZE, 24f) + delta));
        prefs().edit().putFloat(P_LYR_SIZE, sp).apply();
        lyricsText.setTextSize(sp);
        lyricsLine = -2;
    }

    /** Gọi mỗi khung hình: tô sáng câu đang hát (LRC) hoặc tự cuộn (lời thường). */
    private void updateLyrics(long ms) {
        if (lyricsPanel == null || lyricsPanel.getVisibility() != View.VISIBLE) return;
        boolean running = engine.isPlaying() || engine.isRecording();
        if (lyrics.timed) {
            int idx = lyrics.indexAt(ms);
            if (idx == lyricsLine) return;
            lyricsLine = idx;
            android.text.SpannableString sp = new android.text.SpannableString(lyrics.display);
            sp.setSpan(new android.text.style.ForegroundColorSpan(0xFF8A8D95), 0, sp.length(), 0);
            if (idx >= 0) {
                Lyrics.Line l = lyrics.lines.get(idx);
                sp.setSpan(new android.text.style.ForegroundColorSpan(0xFFFFD54F), l.start, l.end, 0);
                sp.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), l.start, l.end, 0);
                sp.setSpan(new android.text.style.RelativeSizeSpan(1.12f), l.start, l.end, 0);
            }
            lyricsText.setText(sp);
            if (idx >= 0) {
                final int start = lyrics.lines.get(idx).start;
                lyricsText.post(() -> {
                    android.text.Layout lay = lyricsText.getLayout();
                    if (lay == null) return;
                    int y = lay.getLineTop(lay.getLineForOffset(start)) + lyricsText.getTotalPaddingTop()
                            - lyricsScroll.getHeight() / 3;
                    lyricsScroll.smoothScrollTo(0, Math.max(0, y));
                });
            }
        } else if (running) {
            int sel = Math.max(0, lyricsScrollSpinner.getSelectedItemPosition());
            lyricsScrollAcc += LYR_SPEEDS[sel] * getResources().getDisplayMetrics().density * 0.033f;
            int dy = (int) lyricsScrollAcc;
            if (dy != 0) {
                lyricsScroll.scrollBy(0, dy);
                lyricsScrollAcc -= dy;
            }
        }
    }

    // ================================================================== bù trễ
    private void showLatencyDialog() {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED);
        e.setText(String.format(Locale.US, "%.0f", prefs().getFloat(P_LATENCY, 0f)));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        TextView tv = new TextView(this);
        tv.setText("Khi ghi kèm nhạc, app tự căn bản ghi theo mốc thời gian của loa và micro. "
                + "Nếu bản ghi vẫn trễ (tiếng nghe muộn hơn nhạc), tăng số này.\n\n"
                + "Cách nhanh: sau khi ghi, dùng ◀ ▶ dịch track cho khớp rồi bấm "
                + "\"Ghi nhớ độ lệch này\" — app tự cộng vào đây.\n\nBù trễ (ms):");
        box.addView(tv);
        box.addView(e);
        new AlertDialog.Builder(this).setTitle("Bù trễ khi ghi").setView(box)
                .setPositiveButton("Lưu", (d, w) -> {
                    try {
                        prefs().edit().putFloat(P_LATENCY, Float.parseFloat(e.getText().toString().trim())).apply();
                    } catch (NumberFormatException ex) {
                        toast("Số không hợp lệ");
                    }
                })
                .setNeutralButton("Đặt về 0", (d, w) -> prefs().edit().putFloat(P_LATENCY, 0f).apply())
                .setNegativeButton("Huỷ", null).show();
    }

    // ================================================================== nhập nhạc
    private void startImport() {
        if (busy()) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/*"});
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_IMPORT);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        if (!uris.isEmpty()) importUris(uris);
    }

    private void importUris(List<Uri> uris) {
        engine.stopPlayback();
        updateTransport();
        showBusy("Đang nhập nhạc...");
        final StudioProject p = project;
        new Thread(() -> {
            List<String> errors = new ArrayList<>();
            List<StudioTrack> added = new ArrayList<>();
            for (int k = 0; k < uris.size(); k++) {
                Uri u = uris.get(k);
                String name = displayName(u);
                final int idx = k;
                File out = p.newTrackFile();
                try {
                    int target = p.snapshot().isEmpty() ? 0 : p.sampleRate;
                    AudioDecoder.Result r = AudioDecoder.decodeToWav(this, u, out, target, f ->
                            runOnUiThread(() -> setBusyText(String.format(Locale.US, "Đang nhập %d/%d: %s\n%d%%",
                                    idx + 1, uris.size(), name, Math.round(f * 100)))));
                    if (target == 0) p.sampleRate = r.sampleRate;   // dự án trống → theo tần số của file
                    String trackName = name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : name;
                    StudioTrack t = p.addTrack(out, trackName, 0);
                    t.computePeaks();
                    added.add(t);
                } catch (Exception e) {
                    //noinspection ResultOfMethodCallIgnored
                    out.delete();
                    errors.add(name + ": " + e.getMessage());
                }
            }
            runOnUiThread(() -> {
                hideBusy();
                if (p != project) return;
                if (!added.isEmpty()) {
                    timeline.selected = added.get(0);
                    onTrackSelected(added.get(0));
                    timeline.zoomFit();
                }
                refreshEmpty();
                if (!errors.isEmpty()) {
                    new AlertDialog.Builder(this).setTitle("Không nhập được")
                            .setMessage(String.join("\n", errors)).setPositiveButton("OK", null).show();
                }
            });
        }, "import").start();
    }

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
        }
        String s = u.getLastPathSegment();
        return s == null ? "Nhạc" : s;
    }

    // ================================================================== xuất
    private void showExportDialog(StudioTrack only) {
        if (busy()) return;
        List<StudioTrack> ts = project.snapshot();
        if (ts.isEmpty()) {
            toast("Chưa có track nào để xuất");
            return;
        }
        float d = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int) (20 * d), (int) (8 * d), (int) (20 * d), 0);

        RadioGroup mode = new RadioGroup(this);
        RadioButton mAll = radio("Bản mix (tất cả track đang bật)", 1);
        RadioButton mEach = radio("Từng track đã chọn (mỗi track 1 file)", 2);
        RadioButton mSel = radio("Mix các track đã chọn thành 1 file", 3);
        mode.addView(mAll);
        mode.addView(mEach);
        mode.addView(mSel);
        mode.check(only != null ? 2 : 1);
        box.addView(label("Xuất gì", d));
        box.addView(mode);

        box.addView(label("Chọn track", d));
        List<CheckBox> checks = new ArrayList<>();
        for (StudioTrack t : ts) {
            CheckBox cb = new CheckBox(this);
            cb.setText(t.name + (t.mute ? " (đang tắt tiếng)" : ""));
            cb.setChecked(only == null ? t == timeline.selected || timeline.selected == null : t == only);
            checks.add(cb);
            box.addView(cb);
        }
        CheckBox aligned = new CheckBox(this);
        aligned.setText("Giữ căn chỉnh từ 0:00 (ghép lại được trong phần mềm khác)");
        aligned.setChecked(true);
        box.addView(aligned);

        box.addView(label("Định dạng", d));
        RadioGroup fmt = new RadioGroup(this);
        RadioButton fWav = radio("WAV — không nén, chất lượng gốc", 10);
        RadioButton fM4a = radio("M4A (AAC 256 kbps) — nhỏ gọn, nghe mọi nơi", 11);
        fmt.addView(fWav);
        fmt.addView(fM4a);
        fmt.check(prefs().getBoolean("studio_m4a", false) ? 11 : 10);
        box.addView(fmt);

        Runnable sync = () -> {
            boolean useChecks = mode.getCheckedRadioButtonId() != 1;
            for (CheckBox cb : checks) cb.setEnabled(useChecks);
            aligned.setEnabled(mode.getCheckedRadioButtonId() == 2);
        };
        mode.setOnCheckedChangeListener((g, id) -> sync.run());
        sync.run();

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        new AlertDialog.Builder(this).setTitle("Xuất file").setView(sv)
                .setPositiveButton("Xuất", (dlg, w) -> {
                    int m = mode.getCheckedRadioButtonId();
                    List<StudioTrack> chosen = new ArrayList<>();
                    for (int i = 0; i < ts.size(); i++) if (checks.get(i).isChecked()) chosen.add(ts.get(i));
                    if (m != 1 && chosen.isEmpty()) {
                        toast("Hãy chọn ít nhất 1 track");
                        return;
                    }
                    boolean m4a = fmt.getCheckedRadioButtonId() == 11;
                    prefs().edit().putBoolean("studio_m4a", m4a).apply();
                    Runnable job = () -> runExport(m, m == 1 ? ts : chosen, m4a, aligned.isChecked());
                    if (Build.VERSION.SDK_INT < 29) withPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE, REQ_STORAGE, job);
                    else job.run();
                })
                .setNegativeButton("Huỷ", null).show();
    }

    private RadioButton radio(String text, int id) {
        RadioButton r = new RadioButton(this);
        r.setText(text);
        r.setId(id);
        return r;
    }

    private TextView label(String s, float d) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setPadding(0, (int) (12 * d), 0, (int) (2 * d));
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        return t;
    }

    private void runExport(int mode, List<StudioTrack> src, boolean m4a, boolean aligned) {
        engine.stopPlayback();
        updateTransport();
        showBusy("Đang xuất...");
        final StudioProject p = project;
        new Thread(() -> {
            File dir = ExportProvider.exportDir(this);
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) //noinspection ResultOfMethodCallIgnored
                f.delete();
            List<AudioExporter.Rendered> done = new ArrayList<>();
            List<String> saved = new ArrayList<>();
            String error = null;
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new java.util.Date());
            String base = AudioExporter.safeName(p.name) + "_" + stamp;
            try {
                List<List<StudioTrack>> jobs = new ArrayList<>();
                List<String> names = new ArrayList<>();
                if (mode == 2) {
                    for (StudioTrack t : src) {
                        jobs.add(Collections.singletonList(t));
                        names.add(base + "_" + AudioExporter.safeName(t.name));
                    }
                } else {
                    jobs.add(src);
                    names.add(base + (mode == 1 ? "_mix" : "_mix_chon"));
                }
                for (int j = 0; j < jobs.size(); j++) {
                    List<StudioTrack> job = jobs.get(j);
                    long start = 0, end = 0;
                    for (StudioTrack t : job) end = Math.max(end, t.end());
                    if (mode == 2 && !aligned) start = Math.max(0, job.get(0).offset);
                    if (end <= start) continue;
                    final int jj = j, total = jobs.size();
                    final String nm = names.get(j);
                    AudioExporter.Rendered r = AudioExporter.render(job, start, end, p.sampleRate, m4a, dir, nm,
                            f -> runOnUiThread(() -> setBusyText(String.format(Locale.US, "Đang xuất %d/%d\n%s\n%d%%",
                                    jj + 1, total, nm, Math.round(f * 100)))));
                    saved.add(AudioExporter.saveToMusic(this, r));
                    done.add(r);
                }
            } catch (Exception e) {
                error = e.getMessage();
            }
            final String err = error;
            runOnUiThread(() -> {
                hideBusy();
                if (err != null) {
                    new AlertDialog.Builder(this).setTitle("Lỗi xuất file").setMessage(err)
                            .setPositiveButton("OK", null).show();
                    return;
                }
                showExportResult(done, saved);
            });
        }, "export").start();
    }

    private void showExportResult(List<AudioExporter.Rendered> done, List<String> saved) {
        if (done.isEmpty()) {
            toast("Không có gì để xuất");
            return;
        }
        StringBuilder sb = new StringBuilder("Đã lưu vào thư mục Nhạc (Music/" + AudioExporter.FOLDER + "):\n\n");
        boolean clipped = false;
        for (int i = 0; i < done.size(); i++) {
            sb.append("• ").append(done.get(i).displayName).append('\n');
            clipped |= done.get(i).peak > 1.0f;
        }
        if (clipped) sb.append("\n⚠ Có file bị vỡ tiếng (quá to) — hãy giảm âm lượng track rồi xuất lại.");
        new AlertDialog.Builder(this).setTitle("Xuất xong").setMessage(sb.toString())
                .setPositiveButton("Chia sẻ", (d, w) -> share(done))
                .setNegativeButton("Đóng", null).show();
    }

    private void share(List<AudioExporter.Rendered> done) {
        ArrayList<Uri> uris = new ArrayList<>();
        for (AudioExporter.Rendered r : done) uris.add(ExportProvider.uriFor(r.file));
        Intent i;
        if (uris.size() == 1) {
            i = new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.get(0));
            i.setClipData(ClipData.newRawUri("", uris.get(0)));
        } else {
            i = new Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            ClipData cd = ClipData.newRawUri("", uris.get(0));
            for (int k = 1; k < uris.size(); k++) cd.addItem(new ClipData.Item(uris.get(k)));
            i.setClipData(cd);
        }
        i.setType("audio/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, "Chia sẻ bản ghi"));
    }

    // ================================================================== tiện ích
    private interface TextCb {
        void call(String s);
    }

    private void askText(String title, String initial, TextCb cb) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setText(initial);
        e.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this).setTitle(title).setView(e)
                .setPositiveButton("OK", (d, w) -> {
                    String s = e.getText().toString().trim();
                    if (!s.isEmpty()) cb.call(s);
                }).setNegativeButton("Huỷ", null).show();
    }

    private boolean busy() {
        if (engine.isRecording()) {
            toast("Đang ghi âm");
            return true;
        }
        return false;
    }

    private void showBusy(String msg) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, pad);
        ProgressBar pb = new ProgressBar(this);
        busyText = new TextView(this);
        busyText.setText(msg);
        busyText.setPadding(pad, 0, 0, 0);
        box.addView(pb);
        box.addView(busyText);
        busyDialog = new AlertDialog.Builder(this).setView(box).setCancelable(false).show();
    }

    private void setBusyText(String s) {
        if (busyText != null) busyText.setText(s);
    }

    private void hideBusy() {
        if (busyDialog != null) busyDialog.dismiss();
        busyDialog = null;
        busyText = null;
    }

    private void withPermission(String perm, int req, Runnable then) {
        if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) {
            then.run();
        } else {
            pendingAfterPermission = then;
            requestPermissions(new String[]{perm}, req);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        Runnable r = pendingAfterPermission;
        pendingAfterPermission = null;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (r != null) r.run();
        } else {
            toast(requestCode == REQ_MIC ? "Cần quyền ghi âm để thu" : "Cần quyền lưu file để xuất");
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
