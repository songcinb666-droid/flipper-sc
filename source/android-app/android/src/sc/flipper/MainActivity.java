package sc.flipper;

import android.app.Activity;
import android.Manifest;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.BatteryManager;
import android.provider.OpenableColumns;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.os.Build;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Calendar;

public class MainActivity extends Activity {
    static final String PREFS = "flipper-sc";
    static final String FW_OFFICIAL = "official";
    static final String FW_CN = "cn";
    static final String FW_SONGCI = "songci";
    static final String HAPTIC_CLICK = "haptic.click";
    static final String HAPTIC_INTENSITY = "haptic.intensity";
    static final String LAND_BG = "land.bg";
    static final int HAPTIC_INTENSITY_DEFAULT = 1;
    static final String SONGCI_MENU =
            "MenuAppList Version 1\n"
                    + "/ext/apps/Phone/phone_wifi.fap\n"
                    + "/ext/apps/Phone/phone_net.fap\n"
                    + "/ext/apps/Phone/phone_bt.fap\n"
                    + "/ext/apps/NFC/nfc.fap\n"
                    + "/ext/apps/Phone/phone_music.fap\n"
                    + "/ext/apps/Infrared/infrared.fap\n"
                    + "/ext/apps/Infrared/ir_remote.fap\n"
                    + "/ext/apps/Phone/phone_usb.fap\n"
                    + "/ext/apps/USB/mass_storage.fap\n"
                    + "/ext/apps/USB/u2f.fap\n"
                    + "/ext/apps/USB/f0_mtp.fap\n"
                    + "/ext/apps/Phone/phone_gps.fap\n"
                    + "/ext/apps/GPIO/GPS/gps_nmea.fap\n"
                    + "/ext/apps/Media/music_player.fap\n"
                    + "/ext/apps/Tools/calculator.fap\n"
                    + "/ext/apps/assets/passport.fap\n"
                    + "/ext/apps/assets/clock_settings.fap\n"
                    + "/ext/apps/assets/momentum_app.fap\n";

    private static MainActivity current;
    private static Thread loop;
    private static Speaker speaker;
    private static RadioBridge radio;
    private static volatile boolean running;
    private static volatile int session;
    private static volatile String bootError;

    private FlipperView view;
    private SharedPreferences prefs;
    private NfcAdapter nfcAdapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        current = this;
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        applyOrientationLock();
        applyFullscreen();
        migrateLegacyCard();
        restoreCards();
        if (speaker == null) {
            speaker = new Speaker((Vibrator) getSystemService(VIBRATOR_SERVICE));
        }
        speaker.setEnabled(prefs.getBoolean("sound", true));
        if (radio != null) {
            radio.setSound(prefs.getBoolean("sound", true));
        }
        if (radio == null) {
            radio = new RadioBridge(this);
        }
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        view = new FlipperView();
        setContentView(view);
        startKeepAlive();
        requestRadioPermissions();
    }

    private void startKeepAlive() {
        Intent intent = new Intent(this, EmuService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    private void requestRadioPermissions() {
        if (Build.VERSION.SDK_INT < 23) {
            return;
        }
        java.util.ArrayList<String> need = new java.util.ArrayList<String>();
        String[] wanted = Build.VERSION.SDK_INT >= 33
                ? new String[] {
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.POST_NOTIFICATIONS
                }
                : Build.VERSION.SDK_INT >= 31
                ? new String[] {
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.ACCESS_FINE_LOCATION
                }
                : new String[] {Manifest.permission.ACCESS_FINE_LOCATION};
        for (String permission : wanted) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                need.add(permission);
            }
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES)
                        != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        }
        if (Build.VERSION.SDK_INT <= 32
                && checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), 7);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        syncRadios();
        enableNfcReader();
    }

    @Override
    protected void onResume() {
        super.onResume();
        current = this;
        applyFullscreen();
        speaker.start();
        startEmulator();
        syncRadios();
        enableNfcReader();
    }

    @Override
    protected void onPause() {
        disableNfcReader();
        Emu.nativeSave();
        mirrorCards();
        // Firmware emulation stays in the foreground service after Home.
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (current == this) {
            current = null;
        }
        if (isFinishing()) {
            stopEmulator();
            if (speaker != null) {
                speaker.stop();
            }
            if (radio != null) {
                radio.close();
                radio = null;
            }
            stopService(new Intent(this, EmuService.class));
        }
        super.onDestroy();
    }

    boolean songciFirmware() {
        return FW_SONGCI.equals(prefs.getString("firmware", FW_SONGCI));
    }

    boolean bridgeEnabled(String key) {
        return prefs.getBoolean(key, songciFirmware());
    }

    void syncRadios() {
        if (radio == null) {
            return;
        }
        radio.setNfc(bridgeEnabled("pass.nfc"));
        radio.setBle(bridgeEnabled("pass.ble"));
        radio.setWifi(bridgeEnabled("pass.wifi"));
        radio.setIr(bridgeEnabled("pass.ir"));
        radio.setGps(bridgeEnabled("pass.gps"));
        radio.setUsb(prefs.getBoolean("pass.usb", true));
        radio.setSound(prefs.getBoolean("sound", true));
    }

    private void enableNfcReader() {
        if (nfcAdapter == null || !bridgeEnabled("pass.nfc")) {
            return;
        }
        nfcAdapter.enableReaderMode(
                this,
                new NfcAdapter.ReaderCallback() {
                    @Override
                    public void onTagDiscovered(Tag tag) {
                        radio.onNfcTag(tag);
                    }
                },
                NfcAdapter.FLAG_READER_NFC_A
                        | NfcAdapter.FLAG_READER_NFC_B
                        | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK,
                null);
    }

    private void disableNfcReader() {
        if (nfcAdapter != null) {
            try {
                nfcAdapter.disableReaderMode(this);
            } catch (Exception ignored) {
            }
        }
        if (radio != null) {
            radio.onNfcGone();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (view != null) {
            view.reloadLayout();
            view.invalidate();
        }
    }

    void applyOrientationLock() {
        String mode = prefs.getString("orientation", "landscape");
        if ("portrait".equals(mode)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        } else if ("landscape".equals(mode)) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        } else {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR);
        }
    }

    void applyFullscreen() {
        View decor = getWindow().getDecorView();
        if (prefs.getBoolean("fullscreen", false)) {
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        } else {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyFullscreen();
        }
    }

    boolean clickHapticEnabled() {
        return prefs.getBoolean(HAPTIC_CLICK, true);
    }

    int clickHapticIntensity() {
        int value = prefs.getInt(HAPTIC_INTENSITY, HAPTIC_INTENSITY_DEFAULT);
        if (value < 0) {
            return 0;
        }
        if (value > 2) {
            return 2;
        }
        return value;
    }

    String landscapeBackgroundId() {
        String id = prefs.getString(LAND_BG, "default");
        if ("white".equals(id) || "blue".equals(id) || "pink".equals(id)) {
            return id;
        }
        return "default";
    }

    int landscapeBackgroundColor() {
        String id = landscapeBackgroundId();
        if ("white".equals(id)) {
            return 0xFFFFFFFF;
        }
        if ("blue".equals(id)) {
            return 0xFFA9C9F0;
        }
        if ("pink".equals(id)) {
            return 0xFFF6C6D8;
        }
        return 0xFF120E0C;
    }

    boolean lightLandscapeBackground() {
        return !"default".equals(landscapeBackgroundId());
    }

    void performClickHaptic() {
        if (!clickHapticEnabled()) {
            return;
        }
        if (speaker != null && speaker.firmwareVibroActive()) {
            return;
        }
        Vibrator vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        if (vibrator == null || !vibrator.hasVibrator()) {
            return;
        }
        int intensity = clickHapticIntensity();
        long ms = intensity <= 0 ? 16L : (intensity >= 2 ? 36L : 24L);
        int amplitude = intensity <= 0 ? 48 : (intensity >= 2 ? 220 : 128);
        if (Build.VERSION.SDK_INT >= 26) {
            if (!vibrator.hasAmplitudeControl()) {
                amplitude = VibrationEffect.DEFAULT_AMPLITUDE;
                ms = intensity <= 0 ? 18L : (intensity >= 2 ? 42L : 28L);
            }
            vibrator.vibrate(VibrationEffect.createOneShot(ms, amplitude));
        } else {
            vibrator.vibrate(ms);
        }
    }

    void requestReload() {
        session++;
        bootError = null;
        if (view != null) {
            view.postInvalidate();
        }
    }

    boolean rooted() {
        String[] paths = {
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/vendor/bin/su",
            "/su/bin/su",
            "/data/local/su",
            "/data/local/bin/su",
            "/data/local/xbin/su"
        };
        for (String path : paths) {
            if (new File(path).exists()) {
                return true;
            }
        }
        return false;
    }

    boolean hasFeature(String feature) {
        return getPackageManager().hasSystemFeature(feature);
    }

    private void migrateLegacyCard() {
        File legacy = new File(getFilesDir(), "sd.records");
        File official = new File(getFilesDir(), "sd-official.records");
        if (legacy.exists() && !official.exists()) {
            legacy.renameTo(official);
        }
    }

    private void restoreCards() {
        File ext = getExternalFilesDir(null);
        if (ext == null) {
            return;
        }
        String[] names = {"sd-official.records", "sd-cn.records", "sd-songci.records"};
        for (String name : names) {
            File internal = new File(getFilesDir(), name);
            File backup = new File(ext, name);
            if (!internal.exists() && backup.exists()) {
                copyFile(backup, internal);
            }
        }
    }

    private void mirrorCards() {
        File ext = getExternalFilesDir(null);
        if (ext == null) {
            return;
        }
        String[] names = {"sd-official.records", "sd-cn.records", "sd-songci.records"};
        for (String name : names) {
            File internal = new File(getFilesDir(), name);
            if (internal.exists()) {
                copyFile(internal, new File(ext, name));
            }
        }
    }

    private void copyFile(File from, File to) {
        try {
            FileInputStream in = new FileInputStream(from);
            FileOutputStream out = new FileOutputStream(to);
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            in.close();
            out.close();
        } catch (Exception ignored) {
        }
    }

    private void syncPhoneState() {
        Calendar now = Calendar.getInstance();
        Emu.nativeSetClock(
                now.get(Calendar.YEAR),
                now.get(Calendar.MONTH) + 1,
                now.get(Calendar.DAY_OF_MONTH),
                now.get(Calendar.HOUR_OF_DAY),
                now.get(Calendar.MINUTE),
                now.get(Calendar.SECOND));
        Intent battery = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery == null) {
            return;
        }
        int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
        int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        int percent = scale > 0 && level >= 0 ? Math.round(level * 100f / scale) : 80;
        boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL
                || plugged != 0;
        Emu.nativeSetBattery(percent, charging);
    }

    void pickToolFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, 21);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != 21 || resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        try {
            String name = queryName(uri);
            if (name == null || name.isEmpty()) {
                name = "imported.bin";
            }
            name = name.replace('\\', '_').replace('/', '_').replace("..", "_");
            byte[] bytes = readUri(uri);
            if (bytes.length > 32 * 1024 * 1024) {
                throw new Exception("文件超过 32 MB");
            }
            String path = name.toLowerCase().endsWith(".fap")
                    ? "apps/Tools/" + name
                    : "imported/" + name;
            if (!Emu.nativeWriteSdFile(path, bytes)) {
                bootError = "导入失败";
            } else {
                Emu.nativeSave();
                mirrorCards();
                requestReload();
            }
        } catch (Exception e) {
            bootError = e.getMessage() == null ? "导入失败" : e.getMessage();
        }
        if (view != null) {
            view.invalidate();
        }
    }

    private String queryName(Uri uri) {
        Cursor cursor = getContentResolver().query(uri, null, null, null, null);
        if (cursor == null) {
            return null;
        }
        try {
            int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
            if (index >= 0 && cursor.moveToFirst()) {
                return cursor.getString(index);
            }
        } finally {
            cursor.close();
        }
        return null;
    }

    private byte[] readUri(Uri uri) throws Exception {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) {
            throw new Exception("无法读取所选文件");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        in.close();
        return out.toByteArray();
    }

    private void startEmulator() {
        if (running) {
            return;
        }
        running = true;
        loop = new Thread(this::runLoop, "flipper-firmware");
        loop.start();
    }

    private void stopEmulator() {
        running = false;
        session++;
        if (loop != null) {
            try {
                loop.join(2500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            loop = null;
        }
        Emu.nativeStop();
    }

    private void runLoop() {
        while (running) {
            int mine = session;
            bootError = null;
            try {
                String firmwareId = prefs.getString("firmware", FW_SONGCI);
                boolean songci = FW_SONGCI.equals(firmwareId);
                boolean chinese = FW_CN.equals(firmwareId) || songci;
                String asset = songci ? "firmware-songci.tgz" : (FW_CN.equals(firmwareId) ? "firmware-cn.tgz" : "firmware.tgz");
                byte[] firmware = readAsset(asset);
                String card = songci ? "sd-songci.records" : (FW_CN.equals(firmwareId) ? "sd-cn.records" : "sd-official.records");
                String err = Emu.nativeStart(firmware, getFilesDir().getAbsolutePath(), card);
                if (err != null) {
                    bootError = err;
                    MainActivity host = current;
                    if (host != null && host.view != null) {
                        host.view.postInvalidate();
                    }
                    return;
                }
                boolean toolsChanged = applyTools(chinese);
                if (songci) {
                    // Internal flash is rebuilt on every start, and migration deletes the SD copy.
                    toolsChanged |= Emu.nativeWriteSdFile(
                            ".config/mainmenu_apps.txt",
                            SONGCI_MENU.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    toolsChanged |= syncFile("apps/Phone/phone_usb.fap", true, "tools/phone_usb.fap", false);
                    toolsChanged |= syncFile("apps/Phone/phone_wifi.fap", true, "tools/phone_wifi_87.fap", false);
                    toolsChanged |= syncFile("apps/Phone/phone_net.fap", true, "tools/phone_net_87.fap", false);
                    toolsChanged |= syncFile("apps/Phone/phone_bt.fap", true, "tools/phone_bt_87.fap", false);
                    toolsChanged |= syncFile("apps/Phone/phone_gps.fap", true, "tools/phone_gps_87.fap", false);
                    toolsChanged |= syncFile("apps/Phone/phone_music.fap", true, "tools/phone_music_87.fap", false);
                }
                if (toolsChanged) {
                    String reboot = Emu.nativeReboot();
                    if (reboot != null) {
                        bootError = reboot;
                        MainActivity host = current;
                        if (host != null && host.view != null) {
                            host.view.postInvalidate();
                        }
                        return;
                    }
                }
            } catch (Exception e) {
                bootError = e.getMessage() == null ? e.toString() : e.getMessage();
                MainActivity host = current;
                if (host != null && host.view != null) {
                    host.view.postInvalidate();
                }
                return;
            }

            long saveAt = System.nanoTime();
            long syncAt = 0L;
            while (running && session == mine) {
                long started = System.nanoTime();
                int stop = Emu.nativeRun(64_000L * 16L);
                speaker.applySenses(Emu.nativeTakeSenses());
                RadioBridge bridge = radio;
                if (bridge != null) {
                    bridge.poll();
                }
                byte[] frame = Emu.nativeFrame();
                int backlight = Emu.nativeBacklight();
                String status = Emu.nativeStatus();
                MainActivity host = current;
                if (host != null && host.view != null) {
                    host.view.publish(frame, backlight, status);
                }
                if (stop != 0) {
                    bootError = status;
                    MainActivity stopped = current;
                    if (stopped != null && stopped.view != null) {
                        stopped.view.postInvalidate();
                    }
                    break;
                }
                if (System.nanoTime() - syncAt > 1_000_000_000L) {
                    syncPhoneState();
                    syncAt = System.nanoTime();
                }
                if (System.nanoTime() - saveAt > 3_000_000_000L) {
                    Emu.nativeSave();
                    mirrorCards();
                    saveAt = System.nanoTime();
                }
                long spent = System.nanoTime() - started;
                long budget = 16_000_000L;
                if (spent < budget) {
                    try {
                        Thread.sleep((budget - spent) / 1_000_000L, (int) ((budget - spent) % 1_000_000L));
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
            Emu.nativeStop();
        }
    }

    private boolean applyTools(boolean chinese) throws Exception {
        boolean changed = false;
        boolean force = prefs.getInt("tools.rev", 0) < 17;
        boolean songci = songciFirmware();
        boolean flipjump = prefs.getBoolean("tool.flipjump", false) && !chinese;
        boolean music = prefs.getBoolean("tool.music", false) && !chinese;
        boolean songs = prefs.getBoolean("tool.songs", false);
        boolean wifi = bridgeEnabled("pass.wifi");
        boolean ble = bridgeEnabled("pass.ble");
        boolean gps = bridgeEnabled("pass.gps");
        changed |= syncFile("apps/Games/flipjump.fap", flipjump, "tools/flipjump.fap", force);
        changed |= syncFile("apps/Media/music_player.fap", music, "tools/music_player.fap", force);
        changed |= syncFile("music_player/Amazing_Grace.fmf", songs, "tools/Amazing_Grace.fmf", force);
        changed |= syncFile("music_player/Silent_Night.fmf", songs, "tools/Silent_Night.fmf", force);
        changed |= syncFile("music_player/Haste_to_the_Wedding.fmf", songs, "tools/Haste_to_the_Wedding.fmf", force);
        changed |= syncFile("apps_data/music_player/Amazing_Grace.fmf", songs, "tools/Amazing_Grace.fmf", force);
        changed |= syncFile("apps_data/music_player/Silent_Night.fmf", songs, "tools/Silent_Night.fmf", force);
        changed |= syncFile("apps_data/music_player/Haste_to_the_Wedding.fmf", songs, "tools/Haste_to_the_Wedding.fmf", force);
        // songci1.0 keeps the phone tools in apps/Phone. Official and Chinese
        // firmware still receive the 1.5 copies under GPIO and Media.
        changed |= syncFile(
                "apps/GPIO/phone_net.fap",
                wifi && !songci,
                chinese ? "tools/phone_net_87.fap" : "tools/phone_net.fap",
                force);
        changed |= syncFile(
                "apps/GPIO/phone_wifi.fap",
                wifi && !songci,
                chinese ? "tools/phone_wifi_87.fap" : "tools/phone_wifi.fap",
                force);
        changed |= syncFile(
                "apps/GPIO/phone_bt.fap",
                ble && !songci,
                chinese ? "tools/phone_bt_87.fap" : "tools/phone_bt.fap",
                force);
        changed |= syncFile(
                "apps/GPIO/phone_gps.fap",
                gps && !songci,
                chinese ? "tools/phone_gps_87.fap" : "tools/phone_gps.fap",
                force);
        changed |= syncFile(
                "apps/Media/phone_music.fap",
                !songci,
                chinese ? "tools/phone_music_87.fap" : "tools/phone_music.fap",
                force);
        changed |= syncFile("music/flipper_sc_test.mp3", true, "tools/flipper_sc_test.mp3", force);
        changed |= syncFile("music/user-song.mp3", true, "tools/user-song.mp3", force);
        changed |= syncFile("music/README.txt", true, "tools/music_README.txt", force);
        changed |= syncFile("music_player/flipper_sc_test.fmf", true, "tools/flipper_sc_test.fmf", force);
        changed |= syncFile("apps_data/music_player/flipper_sc_test.fmf", true, "tools/flipper_sc_test.fmf", force);
        if (force) {
            prefs.edit().putInt("tools.rev", 17).apply();
        }
        if (chinese) {
            // API 88 builds must not replace the Chinese firmware's own apps.
            if (Emu.nativeFileExists("apps/Games/flipjump.fap")) {
                Emu.nativeRemoveSdFile("apps/Games/flipjump.fap");
                changed = true;
            }
        }
        return changed;
    }

    private boolean syncFile(String path, boolean want, String asset, boolean force) throws Exception {
        boolean exists = Emu.nativeFileExists(path);
        if (want && (!exists || force)) {
            return Emu.nativeWriteSdFile(path, readAsset(asset));
        }
        if (!want && exists && path.startsWith("apps/")) {
            return Emu.nativeRemoveSdFile(path);
        }
        if (!want && exists && (path.startsWith("music_player/") || path.startsWith("apps_data/music_player/"))) {
            return Emu.nativeRemoveSdFile(path);
        }
        return false;
    }

    byte[] readAsset(String name) throws Exception {
        InputStream in = getAssets().open(name);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        in.close();
        return out.toByteArray();
    }

    final class FlipperView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Bitmap lcd = Bitmap.createBitmap(128, 64, Bitmap.Config.ARGB_8888);
        private final int[] pixels = new int[128 * 64];
        private final RectF[] buttons = new RectF[6];
        private final float[] bx = new float[6];
        private final float[] by = new float[6];
        private final float[] bs = new float[6];
        private final String[] labels = {"上", "下", "左", "右", "OK", "返回"};
        private final int[] held = {-1, -1, -1, -1, -1, -1, -1, -1, -1, -1};
        private final RectF settingsBtn = new RectF();
        private final RectF doneBtn = new RectF();
        private final RectF panel = new RectF();
        private String status = "正在启动固件…";
        private int backlight = 255;
        private boolean settingsOpen;
        private boolean layoutEdit;
        private float settingsScroll;
        private float settingsContent;
        private float dragStartY;
        private float scrollStart;
        private boolean draggingScroll;
        private int dragButton = -1;
        private float dragOffX;
        private float dragOffY;
        private int settingsPointer = -1;

        FlipperView() {
            super(MainActivity.this);
            setBackgroundColor(0xFF120E0C);
            text.setTextAlign(Paint.Align.CENTER);
            paint.setFilterBitmap(false);
            for (int i = 0; i < buttons.length; i++) {
                buttons[i] = new RectF();
            }
        }

        void reloadLayout() {
            if (getWidth() > 0 && getHeight() > 0) {
                layoutButtons(getWidth(), getHeight());
            }
        }

        void publish(byte[] frame, int light, String line) {
            if (frame != null && frame.length >= pixels.length) {
                int on = light > 8 ? 0xFFFF8A1F : 0xFF6A3A12;
                int off = light > 8 ? 0xFF2A1608 : 0xFF140C08;
                for (int i = 0; i < pixels.length; i++) {
                    pixels[i] = frame[i] != 0 ? off : on;
                }
                lcd.setPixels(pixels, 0, 128, 0, 0, 128, 64);
            }
            backlight = light;
            if (line != null) {
                status = line;
            }
            postInvalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            layoutButtons(w, h);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            rowIds.clear();
            int w = getWidth();
            int h = getHeight();
            boolean landscape = w > h;
            canvas.drawColor(landscape ? landscapeBackgroundColor() : 0xFF120E0C);
            if (landscape) {
                drawDevice(canvas, w, h);
            }
            drawChrome(canvas, w, h, landscape);
            drawLcd(canvas, w, h, landscape);
            if (layoutEdit) {
                refreshButtonRects(w, h);
            } else {
                layoutButtons(w, h);
            }
            boolean customLand = prefs.getBoolean("layout.land", false);
            if (landscape && !layoutEdit && !customLand) {
                drawFlipperControls(canvas);
            } else {
                for (int i = 0; i < buttons.length; i++) {
                    drawPad(canvas, i);
                }
            }
            if (layoutEdit) {
                text.setColor(landscape && lightLandscapeBackground() ? 0xFF3A2208 : 0xFFFFE6C8);
                text.setTextSize(Math.max(22f, Math.min(w, h) / 32f));
                canvas.drawText("拖动按钮调整位置", w / 2f, h - 28f, text);
                paint.setColor(0xFFFF8A1F);
                canvas.drawRoundRect(doneBtn, 22f, 22f, paint);
                text.setColor(0xFF1A120C);
                canvas.drawText("完成", doneBtn.centerX(), doneBtn.centerY() + text.getTextSize() / 3f, text);
            } else if (!prefs.getBoolean("fullscreen", false)) {
                text.setColor(landscape && lightLandscapeBackground() ? 0xFF3A2A22 : 0xFFC9A27A);
                text.setTextSize(Math.max(18f, Math.min(w, h) / 42f));
                String firmwareId = prefs.getString("firmware", FW_SONGCI);
                String foot = FW_SONGCI.equals(firmwareId)
                        ? "屏幕由正在运行的 songci1.0 固件绘制"
                        : (FW_CN.equals(firmwareId)
                        ? "屏幕由正在运行的中文固件绘制"
                        : "屏幕由正在运行的官方固件绘制");
                canvas.drawText(foot, w / 2f, h - 16f, text);
            }
            if (settingsOpen) {
                drawSettings(canvas, w, h);
            }
        }

        private RectF deviceBody(int w, int h) {
            float marginX = Math.max(12f, w * 0.03f);
            float marginY = Math.max(10f, h * 0.04f);
            if (!prefs.getBoolean("fullscreen", false)) {
                marginY += dp(28f);
            }
            return new RectF(marginX, marginY, w - marginX, h - marginY);
        }

        private void drawDevice(Canvas canvas, int w, int h) {
            RectF body = deviceBody(w, h);
            float radius = Math.min(body.height() * 0.18f, 48f);
            paint.setColor(0xFF1A120C);
            canvas.drawRoundRect(
                    new RectF(body.left + 7f, body.top + 9f, body.right + 7f, body.bottom + 9f),
                    radius,
                    radius,
                    paint);
            paint.setShader(new LinearGradient(
                    body.left, body.top, body.left, body.bottom, 0xFFFFA43A, 0xFFE06A12, Shader.TileMode.CLAMP));
            canvas.drawRoundRect(body, radius, radius, paint);
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(5f);
            paint.setColor(0xFFB45309);
            canvas.drawRoundRect(body, radius, radius, paint);
            paint.setStyle(Paint.Style.FILL);

            // GPIO header along the top edge, matching the physical Flipper Zero.
            paint.setColor(0xFF2A1A10);
            float pinTop = body.top + body.height() * 0.035f;
            float pinH = Math.max(8f, body.height() * 0.045f);
            float pinW = Math.max(7f, body.width() * 0.012f);
            float pinGap = pinW * 0.55f;
            float pinsLeft = body.left + body.width() * 0.34f;
            for (int i = 0; i < 18; i++) {
                float x = pinsLeft + i * (pinW + pinGap);
                canvas.drawRoundRect(new RectF(x, pinTop, x + pinW, pinTop + pinH), 2f, 2f, paint);
            }

            drawDolphin(canvas, body.left + body.width() * 0.08f, body.top + body.height() * 0.78f, body.height() * 0.16f);
            text.setColor(0xFF3A2208);
            text.setTextAlign(Paint.Align.LEFT);
            text.setTextSize(Math.max(15f, body.height() * 0.055f));
            canvas.drawText("FLIPPER", body.left + body.width() * 0.07f, body.top + body.height() * 0.16f, text);
            text.setTextAlign(Paint.Align.CENTER);

            paint.setColor(0xFF8A3E0A);
            float gx = body.left + body.width() * 0.70f;
            float gy = body.top + body.height() * 0.84f;
            float hole = Math.max(2.2f, body.height() * 0.008f);
            for (int row = 0; row < 3; row++) {
                for (int col = 0; col < 7; col++) {
                    canvas.drawCircle(gx + col * hole * 3.2f, gy + row * hole * 3.2f, hole, paint);
                }
            }
        }

        private void drawDolphin(Canvas canvas, float x, float y, float size) {
            Path dolphin = new Path();
            dolphin.moveTo(x, y);
            dolphin.cubicTo(x + size * 0.2f, y - size * 0.7f, x + size * 0.9f, y - size * 0.85f, x + size * 1.15f, y - size * 0.25f);
            dolphin.cubicTo(x + size * 1.35f, y + size * 0.05f, x + size * 0.7f, y + size * 0.15f, x + size * 0.45f, y - size * 0.05f);
            dolphin.cubicTo(x + size * 0.7f, y + size * 0.35f, x + size * 0.25f, y + size * 0.28f, x, y);
            paint.setColor(0xFF3A2208);
            canvas.drawPath(dolphin, paint);
        }

        private void drawFlipperControls(Canvas canvas) {
            float cx = bx[4];
            float cy = by[4];
            float r = bs[4] * 1.55f;
            paint.setColor(0x66000000);
            canvas.drawCircle(cx, cy + 7f, r, paint);
            paint.setShader(new LinearGradient(cx, cy - r, cx, cy + r, 0xFF4A382C, 0xFF241810, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, r, paint);
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(4f);
            paint.setColor(0xFF1A120C);
            canvas.drawCircle(cx, cy, r - 2f, paint);
            paint.setStyle(Paint.Style.FILL);

            paint.setColor(0xFFFFE6C8);
            float arm = r * 0.62f;
            drawChevron(canvas, cx, cy - arm, 0);
            drawChevron(canvas, cx, cy + arm, 2);
            drawChevron(canvas, cx - arm, cy, 3);
            drawChevron(canvas, cx + arm, cy, 1);

            float ok = bs[4] * 0.48f;
            boolean okDown = false;
            for (int id : held) {
                if (id == 4) {
                    okDown = true;
                }
            }
            paint.setShader(new LinearGradient(
                    cx, cy - ok, cx, cy + ok, okDown ? 0xFFFF8A1F : 0xFFFFB15A, okDown ? 0xFFC45A10 : 0xFFE06A12, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy + (okDown ? 2f : 0f), ok, paint);
            paint.setShader(null);

            float bxBack = bx[5];
            float byBack = by[5];
            float br = bs[5] * 0.48f;
            boolean backDown = false;
            for (int id : held) {
                if (id == 5) {
                    backDown = true;
                }
            }
            paint.setColor(0x66000000);
            canvas.drawCircle(bxBack, byBack + 5f, br, paint);
            paint.setShader(new LinearGradient(
                    bxBack, byBack - br, bxBack, byBack + br,
                    backDown ? 0xFFFF8A1F : 0xFF5A4336,
                    backDown ? 0xFFC46A28 : 0xFF2A1E18,
                    Shader.TileMode.CLAMP));
            canvas.drawCircle(bxBack, byBack + (backDown ? 2f : 0f), br, paint);
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3f);
            paint.setColor(0xFFFFE6C8);
            canvas.drawCircle(bxBack - br * 0.08f, byBack, br * 0.28f, paint);
            canvas.drawLine(bxBack + br * 0.05f, byBack, bxBack + br * 0.38f, byBack, paint);
            paint.setStyle(Paint.Style.FILL);
        }

        private void drawChevron(Canvas canvas, float x, float y, int dir) {
            Path p = new Path();
            float s = Math.max(8f, bs[4] * 0.16f);
            if (dir == 0) {
                p.moveTo(x, y - s);
                p.lineTo(x - s, y + s * 0.6f);
                p.lineTo(x + s, y + s * 0.6f);
            } else if (dir == 2) {
                p.moveTo(x, y + s);
                p.lineTo(x - s, y - s * 0.6f);
                p.lineTo(x + s, y - s * 0.6f);
            } else if (dir == 3) {
                p.moveTo(x - s, y);
                p.lineTo(x + s * 0.6f, y - s);
                p.lineTo(x + s * 0.6f, y + s);
            } else {
                p.moveTo(x + s, y);
                p.lineTo(x - s * 0.6f, y - s);
                p.lineTo(x - s * 0.6f, y + s);
            }
            p.close();
            canvas.drawPath(p, paint);
        }

        private float dp(float value) {
            return value * getResources().getDisplayMetrics().density;
        }

        private void drawChrome(Canvas canvas, int w, int h, boolean landscape) {
            if (prefs.getBoolean("fullscreen", false) && landscape) {
                float btn = dp(44f);
                settingsBtn.set(w - btn - dp(10f), dp(8f), w - dp(10f), dp(8f) + btn);
                paint.setColor(0xCC3A2A22);
                canvas.drawRoundRect(settingsBtn, dp(12f), dp(12f), paint);
                text.setColor(0xFFFFE6C8);
                text.setTextAlign(Paint.Align.CENTER);
                text.setTextSize(dp(14f));
                canvas.drawText("设置", settingsBtn.centerX(), settingsBtn.centerY() + text.getTextSize() / 3f, text);
                return;
            }
            float bar = dp(landscape ? 64f : 76f);
            paint.setShader(new LinearGradient(0, 0, 0, bar, 0xFF2A1C14, 0xFF120E0C, Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, w, bar, paint);
            paint.setShader(null);
            text.setColor(0xFFFFE6C8);
            text.setTextAlign(Paint.Align.LEFT);
            text.setTextSize(dp(landscape ? 18f : 20f));
            canvas.drawText("flipper sc", dp(16f), bar * 0.64f, text);
            text.setTextAlign(Paint.Align.CENTER);
            float btnW = Math.max(dp(112f), Math.min(dp(168f), w * 0.38f));
            float btnH = Math.max(dp(48f), bar - dp(16f));
            settingsBtn.set(w - btnW - dp(12f), (bar - btnH) / 2f, w - dp(12f), (bar + btnH) / 2f);
            paint.setColor(0xFF3A2A22);
            canvas.drawRoundRect(settingsBtn, dp(16f), dp(16f), paint);
            text.setColor(0xFFFFE6C8);
            text.setTextSize(dp(20f));
            canvas.drawText("设置", settingsBtn.centerX(), settingsBtn.centerY() + text.getTextSize() / 3f, text);

            text.setTextSize(dp(13f));
            text.setColor(landscape && lightLandscapeBackground() ? 0xFF3A2A22 : 0xFFC9A27A);
            String line = bootError != null ? bootError : status;
            canvas.drawText(line, w / 2f, bar + dp(18f), text);
        }

        private void drawLcd(Canvas canvas, int w, int h, boolean landscape) {
            RectF screen = lcdRect(w, h, landscape);
            paint.setColor(0xFF0A0705);
            canvas.drawRoundRect(new RectF(screen.left - 14, screen.top - 14, screen.right + 14, screen.bottom + 14), 28f, 28f, paint);
            paint.setColor(backlight > 8 ? 0xFFFF8A1F : 0xFF3A2414);
            canvas.drawRoundRect(screen, 16f, 16f, paint);
            canvas.drawBitmap(lcd, null, screen, paint);
        }

        private RectF lcdRect(int w, int h, boolean landscape) {
            if (landscape) {
                RectF body = deviceBody(w, h);
                float maxW = body.width() * 0.42f;
                float maxH = body.height() * 0.52f;
                float lcdW = Math.min(maxW, maxH * 128f / 64f);
                float lcdH = lcdW * 64f / 128f;
                float left = body.left + body.width() * 0.08f;
                float top = body.top + (body.height() - lcdH) * 0.46f;
                return new RectF(left, top, left + lcdW, top + lcdH);
            }
            float top = dp(76f) + dp(28f);
            float lcdW = w * 0.90f;
            float lcdH = lcdW * 64f / 128f;
            float left = (w - lcdW) / 2f;
            return new RectF(left, top, left + lcdW, top + lcdH);
        }

        private void layoutButtons(int w, int h) {
            boolean landscape = w > h;
            String prefix = landscape ? "land" : "port";
            boolean custom = prefs.getBoolean("layout." + prefix, false);
            if (custom) {
                for (int i = 0; i < 6; i++) {
                    bs[i] = prefs.getFloat("layout." + prefix + "." + i + ".s", Math.min(w, h) / 7.2f);
                    bx[i] = prefs.getFloat("layout." + prefix + "." + i + ".x", w / 2f);
                    by[i] = prefs.getFloat("layout." + prefix + "." + i + ".y", h / 2f);
                }
            } else if (landscape) {
                RectF body = deviceBody(w, h);
                RectF screen = lcdRect(w, h, true);
                float size = Math.min(body.height() * 0.15f, (body.right - screen.right) * 0.20f);
                float cx = body.left + body.width() * 0.73f;
                float cy = body.top + body.height() * 0.48f;
                setBtn(0, cx, cy - size * 1.45f, size);
                setBtn(1, cx, cy + size * 1.45f, size);
                setBtn(2, cx - size * 1.45f, cy, size);
                setBtn(3, cx + size * 1.45f, cy, size);
                setBtn(4, cx, cy, size * 1.05f);
                setBtn(5, body.left + body.width() * 0.90f, body.top + body.height() * 0.70f, size * 0.72f);
            } else {
                RectF screen = lcdRect(w, h, false);
                float padTop = screen.bottom + 28f;
                float size = Math.min(w / 5.4f, (h - padTop - 56f) / 4.3f);
                float cx = w / 2f;
                float cy = padTop + size * 1.7f;
                setBtn(0, cx, cy - size * 1.28f, size);
                setBtn(1, cx, cy + size * 1.28f, size);
                setBtn(2, cx - size * 1.28f, cy, size);
                setBtn(3, cx + size * 1.28f, cy, size);
                setBtn(4, cx, cy, size);
                setBtn(5, w - size * 0.85f, h - size * 1.05f, size * 0.92f);
            }
            for (int i = 0; i < 6; i++) {
                buttons[i].set(bx[i] - bs[i] / 2f, by[i] - bs[i] / 2f, bx[i] + bs[i] / 2f, by[i] + bs[i] / 2f);
            }
            doneBtn.set(w / 2f - 90f, h - 78f, w / 2f + 90f, h - 28f);
        }

        private void refreshButtonRects(int w, int h) {
            for (int i = 0; i < 6; i++) {
                buttons[i].set(bx[i] - bs[i] / 2f, by[i] - bs[i] / 2f, bx[i] + bs[i] / 2f, by[i] + bs[i] / 2f);
            }
            doneBtn.set(w / 2f - 90f, h - 78f, w / 2f + 90f, h - 28f);
        }

        private void setBtn(int i, float x, float y, float size) {
            bx[i] = x;
            by[i] = y;
            bs[i] = size;
        }

        private void drawPad(Canvas canvas, int i) {
            boolean down = false;
            for (int id : held) {
                if (id == i) {
                    down = true;
                }
            }
            float cx = buttons[i].centerX();
            float cy = buttons[i].centerY() + (down ? 3f : 0f);
            float r = bs[i] / 2f;
            paint.setColor(0x66000000);
            canvas.drawCircle(cx, cy + 6f, r, paint);
            int top = i == 4 ? 0xFFFFB15A : 0xFF5A4336;
            int bot = i == 4 ? 0xFFE06A12 : 0xFF2A1E18;
            if (down) {
                top = i == 4 ? 0xFFFF8A1F : 0xFFFF8A1F;
                bot = i == 4 ? 0xFFC45A10 : 0xFFC46A28;
            }
            paint.setShader(new LinearGradient(cx, cy - r, cx, cy + r, top, bot, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, r, paint);
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3f);
            paint.setColor(0x66FFE6C8);
            canvas.drawCircle(cx, cy, r - 3f, paint);
            paint.setStyle(Paint.Style.FILL);
            text.setColor(down || i == 4 ? 0xFF1A120C : 0xFFFFE6C8);
            text.setTextSize(bs[i] * 0.28f);
            canvas.drawText(labels[i], cx, cy + text.getTextSize() / 3f, text);
        }

        private void drawSettings(Canvas canvas, int w, int h) {
            paint.setColor(0xCC000000);
            canvas.drawRect(0, 0, w, h, paint);
            float left = dp(6f);
            float top = dp(6f);
            panel.set(left, top, w - left, h - top);
            paint.setColor(0xFF1C1410);
            canvas.drawRoundRect(panel, dp(18f), dp(18f), paint);

            canvas.save();
            canvas.clipRect(panel.left + dp(8f), panel.top + dp(64f), panel.right - dp(8f), panel.bottom - dp(12f));
            float y = panel.top + dp(84f) - settingsScroll;
            float x = panel.left + dp(18f);
            float right = panel.right - dp(18f);
            text.setTextAlign(Paint.Align.LEFT);

            y = section(canvas, x, y, "flipper sc 设置");
            y = note(canvas, x, y, right, "这是应用自己的菜单，不是固件界面。屏幕内容仍由正在运行的 Flipper 固件绘制。");

            y = section(canvas, x, y, "固件");
            String firmwareId = prefs.getString("firmware", FW_SONGCI);
            boolean chinese = FW_CN.equals(firmwareId) || FW_SONGCI.equals(firmwareId);
            y = note(canvas, x, y, right, firmwareLabel(firmwareId));
            y = actionRow(canvas, x, y, right, "切换到 songci1.0", 1);
            y = actionRow(canvas, x, y, right, "切换到官方固件 1.5.1", 15);
            y = actionRow(canvas, x, y, right, "切换到中文固件 v1.1.6", 16);

            y = section(canvas, x, y, "硬件穿透");
            y = note(canvas, x, y, right, "打开后，固件使用手机自己的无线电或网络。不需要 Root。");
            y = toggleRow(canvas, x, y, right, "WiFi", bridgeEnabled("pass.wifi"), 9);
            y = note(canvas, x, y, right, "songci1.0 默认打开这些手机能力，官方固件和中文固件默认关闭。打开后写入 Phone Net 和 Phone WiFi。在 Phone WiFi 里扫描，选中网络后按右键，输入密码再按右键连接。Android 10 及以上会再弹出系统确认框，需要在手机上点连接。Flipper 没有自己的 Wi-Fi 芯片。");
            y = toggleRow(canvas, x, y, right, "蓝牙", bridgeEnabled("pass.ble"), 10);
            y = note(canvas, x, y, right, "打开后，固件广播由手机发出。Phone BT 可扫描、配对和连接。配对若要求 PIN，固件里可以输入。系统配对框仍可能同时出现，需要在手机上确认。原厂固件自己不能扫描。");
            y = toggleRow(canvas, x, y, right, "NFC", bridgeEnabled("pass.nfc"), 11);
            y = note(canvas, x, y, right, "打开后把贴近手机的标签交给固件。可读 Ultralight，固件写入的页会写回这张标签。固件的卡片模拟不能接到手机 NFC：Android 只允许应用做 ISO-DEP 主机卡模拟，读卡模式还会关掉卡模拟。");
            y = toggleRow(canvas, x, y, right, "红外", bridgeEnabled("pass.ir"), 12);
            y = note(canvas, x, y, right, "打开后，固件红外发射会调用手机红外发射器。魅族 21 有红外发射，没有红外接收。");
            y = toggleRow(canvas, x, y, right, "GPS", bridgeEnabled("pass.gps"), 13);
            y = note(canvas, x, y, right, "打开后写入 Phone GPS，并把手机坐标以 NMEA 送到 USART，供 GPS 应用读取。");
            y = toggleRow(canvas, x, y, right, "USB 主机", prefs.getBoolean("pass.usb", true), 17);
            y = note(canvas, x, y, right, "打开后，Phone USB 列出并打开插在手机上的 USB 设备。若设备是串口，可以读取和发送文字。普通应用不能把手机变成 Flipper 的 USB 键盘、U 盘或 U2F 钥匙。");

            y = section(canvas, x, y, "声音与屏幕");
            y = toggleRow(canvas, x, y, right, "声音", prefs.getBoolean("sound", true), 2);
            y = note(canvas, x, y, right, "打开后，固件扬声器模型的音调会从手机扬声器播出。");
            y = toggleRow(canvas, x, y, right, "按键震动", clickHapticEnabled(), 19);
            y = note(canvas, x, y, right, "打开后，点按模拟按键时手机会短震一下。这和固件自己的振动马达效果分开。");
            y = actionRow(canvas, x, y, right, "震动强度：" + hapticIntensityLabel(), 20);
            y = note(canvas, x, y, right, "点一下在弱、中、强之间切换。默认是中。关闭按键震动后，这项仍会保存。");
            String orient = prefs.getString("orientation", "landscape");
            y = actionRow(canvas, x, y, right, "屏幕方向：" + orientLabel(orient), 3);
            y = actionRow(canvas, x, y, right, "横屏背景：" + landscapeBackgroundLabel(), 21);
            y = note(canvas, x, y, right, "点一下在默认、白色、蓝色、粉色之间切换。默认保持原来的深色背景。");
            y = toggleRow(canvas, x, y, right, "全屏", prefs.getBoolean("fullscreen", false), 18);
            y = note(canvas, x, y, right, "打开后隐藏系统状态栏和导航栏，横屏时只留下机身、屏幕和按键。");

            y = section(canvas, x, y, "按钮布局");
            y = actionRow(canvas, x, y, right, "调整当前方向的按钮位置", 4);
            y = actionRow(canvas, x, y, right, "恢复默认按钮布局", 5);

            y = section(canvas, x, y, "工具栏 / 附件");
            y = note(canvas, x, y, right, "打开后写入虚拟 SD 卡，并重启固件。来源和许可证见应用说明。");
            if (chinese) {
                y = note(canvas, x, y, right, "中文固件已自带音乐播放器。FlipJump 与官方音乐播放器是 API 88 构建，不能装进这份 API 87 固件。");
            } else {
                y = toggleRow(canvas, x, y, right, "FlipJump 游戏", prefs.getBoolean("tool.flipjump", false), 6);
                y = toggleRow(canvas, x, y, right, "Music Player 音乐播放器", prefs.getBoolean("tool.music", false), 7);
            }
            y = toggleRow(canvas, x, y, right, "三首 FMF 示例曲", prefs.getBoolean("tool.songs", false), 8);
            y = note(canvas, x, y, right, "官方固件请同时打开 Music Player，再到应用列表或文件浏览中打开。");
            y = actionRow(canvas, x, y, right, "导入工具文件", 14);
            y = note(canvas, x, y, right, "选择已下载的 .fap 或其他文件，写入当前固件的虚拟 SD 卡。应用自己不会下载攻击工具。");
            y += 24f;
            canvas.restore();

            settingsContent = y + settingsScroll - (panel.top + dp(84f));
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(0xFFFFE6C8);
            text.setTextSize(dp(22f));
            canvas.drawText("关闭", panel.centerX(), panel.top + dp(40f), text);
        }

        private String firmwareLabel(String firmwareId) {
            if (FW_SONGCI.equals(firmwareId)) {
                return "当前：songci1.0，由 Momentum 中文固件改出的默认固件";
            }
            if (FW_CN.equals(firmwareId)) {
                return "当前：Momentum 中文固件 v1.1.6（kalicyh/Momentum-Firmware-CN，GPL-3.0）";
            }
            return "当前：官方 Flipper Zero 固件 1.5.1";
        }

        private String hapticIntensityLabel() {
            int value = clickHapticIntensity();
            if (value <= 0) {
                return "弱";
            }
            if (value >= 2) {
                return "强";
            }
            return "中";
        }

        private String landscapeBackgroundLabel() {
            String id = landscapeBackgroundId();
            if ("white".equals(id)) {
                return "白色";
            }
            if ("blue".equals(id)) {
                return "蓝色";
            }
            if ("pink".equals(id)) {
                return "粉色";
            }
            return "默认";
        }

        private String orientLabel(String orient) {
            if ("portrait".equals(orient)) {
                return "锁定竖屏";
            }
            if ("landscape".equals(orient)) {
                return "锁定横屏";
            }
            return "跟随手机旋转";
        }

        private float section(Canvas canvas, float x, float y, String title) {
            text.setColor(0xFFFF8A1F);
            text.setTextSize(dp(20f));
            canvas.drawText(title, x, y, text);
            return y + dp(32f);
        }

        private float note(Canvas canvas, float x, float y, float right, String body) {
            text.setColor(0xFFC9A27A);
            text.setTextSize(dp(15f));
            y = drawWrapped(canvas, body, x, y, right - x, dp(22f));
            return y + dp(10f);
        }

        private float actionRow(Canvas canvas, float x, float y, float right, String label, int id) {
            RectF row = new RectF(x, y, right, y + dp(56f));
            paint.setColor(0xFF3A2A22);
            canvas.drawRoundRect(row, dp(14f), dp(14f), paint);
            text.setColor(0xFFFFE6C8);
            text.setTextSize(dp(18f));
            text.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(label, row.centerX(), row.centerY() + text.getTextSize() / 3f, text);
            text.setTextAlign(Paint.Align.LEFT);
            rowIds.add(new Hit(id, new RectF(row)));
            return y + dp(66f);
        }

        private float toggleRow(Canvas canvas, float x, float y, float right, String label, boolean on, int id) {
            RectF row = new RectF(x, y, right, y + dp(56f));
            paint.setColor(0xFF2A1E18);
            canvas.drawRoundRect(row, dp(14f), dp(14f), paint);
            text.setColor(0xFFFFE6C8);
            text.setTextSize(dp(18f));
            canvas.drawText(label, x + dp(14f), row.centerY() + text.getTextSize() / 3f, text);
            drawSwitch(canvas, right - dp(72f), row.centerY(), on, true);
            rowIds.add(new Hit(id, new RectF(row)));
            return y + dp(66f);
        }

        private float unavailableSwitch(Canvas canvas, float x, float y, float right, String label, boolean phoneHas, String why) {
            text.setColor(0xFFFFE6C8);
            text.setTextSize(24f);
            canvas.drawText(label, x, y + 28f, text);
            drawSwitch(canvas, right - 92f, y + 20f, false, false);
            text.setColor(0xFFC9A27A);
            text.setTextSize(20f);
            canvas.drawText(phoneHas ? "手机有此硬件，但穿透不可用" : "这台手机未报告此硬件，穿透也不可用", x, y + 58f, text);
            y = drawWrapped(canvas, why, x, y + 86f, right - x, 26f);
            return y + 18f;
        }

        private void drawSwitch(Canvas canvas, float x, float cy, boolean on, boolean enabled) {
            RectF track = new RectF(x, cy - dp(16f), x + dp(64f), cy + dp(16f));
            paint.setColor(!enabled ? 0xFF3A332E : (on ? 0xFFFF8A1F : 0xFF3A2A22));
            canvas.drawRoundRect(track, dp(16f), dp(16f), paint);
            paint.setColor(enabled ? 0xFFFFE6C8 : 0xFF8A7A6C);
            float cx = on ? track.right - dp(16f) : track.left + dp(16f);
            canvas.drawCircle(cx, cy, dp(12f), paint);
        }

        private float drawWrapped(Canvas canvas, String body, float x, float y, float width, float lineH) {
            text.setTextAlign(Paint.Align.LEFT);
            int start = 0;
            while (start < body.length()) {
                int count = text.breakText(body, start, body.length(), true, width, null);
                if (count <= 0) {
                    break;
                }
                canvas.drawText(body, start, start + count, x, y, text);
                start += count;
                y += lineH;
            }
            return y;
        }

        private final java.util.ArrayList<Hit> rowIds = new java.util.ArrayList<Hit>();

        private final class Hit {
            final int id;
            final RectF rect;

            Hit(int id, RectF rect) {
                this.id = id;
                this.rect = rect;
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            int index = event.getActionIndex();
            float x = event.getX(index);
            float y = event.getY(index);
            if (settingsOpen) {
                return touchSettings(event, action, x, y);
            }
            if (layoutEdit) {
                return touchLayout(event, action, x, y);
            }
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                if (settingsBtn.contains(x, y) && action == MotionEvent.ACTION_DOWN) {
                    settingsOpen = true;
                    settingsScroll = 0;
                    invalidate();
                    return true;
                }
                pressPointer(event.getPointerId(index), x, y);
            } else if (action == MotionEvent.ACTION_MOVE) {
                for (int i = 0; i < event.getPointerCount(); i++) {
                    pressPointer(event.getPointerId(i), event.getX(i), event.getY(i));
                }
            } else if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_POINTER_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                if (action == MotionEvent.ACTION_CANCEL) {
                    releaseAll();
                } else {
                    releasePointer(event.getPointerId(index));
                }
            }
            invalidate();
            return true;
        }

        private boolean touchSettings(MotionEvent event, int action, float x, float y) {
            if (action == MotionEvent.ACTION_DOWN) {
                settingsPointer = event.getPointerId(0);
                dragStartY = y;
                scrollStart = settingsScroll;
                draggingScroll = false;
                if (y < panel.top + 80f && panel.contains(x, y)) {
                    settingsOpen = false;
                    invalidate();
                    return true;
                }
            } else if (action == MotionEvent.ACTION_MOVE && event.getPointerId(event.getActionIndex()) == settingsPointer) {
                float dy = y - dragStartY;
                if (Math.abs(dy) > 12f) {
                    draggingScroll = true;
                }
                if (draggingScroll) {
                    float max = Math.max(0f, settingsContent - (panel.height() - 100f));
                    settingsScroll = Math.max(0f, Math.min(max, scrollStart - dy));
                    invalidate();
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (!draggingScroll && action == MotionEvent.ACTION_UP) {
                    tapSettings(x, y);
                }
                settingsPointer = -1;
                invalidate();
            }
            return true;
        }

        private void tapSettings(float x, float y) {
            for (int i = rowIds.size() - 1; i >= 0; i--) {
                Hit hit = rowIds.get(i);
                if (y >= panel.top + dp(64f) && y <= panel.bottom - dp(12f)
                        && x >= hit.rect.left && x <= hit.rect.right
                        && y >= hit.rect.top && y <= hit.rect.bottom) {
                    handleSetting(hit.id);
                    return;
                }
            }
        }

        private void handleSetting(int id) {
            SharedPreferences.Editor edit = prefs.edit();
            if (id == 1) {
                edit.putString("firmware", FW_SONGCI).apply();
                settingsOpen = false;
                syncRadios();
                requestReload();
            } else if (id == 15) {
                edit.putString("firmware", FW_OFFICIAL).apply();
                settingsOpen = false;
                syncRadios();
                requestReload();
            } else if (id == 16) {
                edit.putString("firmware", FW_CN).apply();
                settingsOpen = false;
                syncRadios();
                requestReload();
            } else if (id == 17) {
                edit.putBoolean("pass.usb", !prefs.getBoolean("pass.usb", true)).apply();
                syncRadios();
            } else if (id == 18) {
                edit.putBoolean("fullscreen", !prefs.getBoolean("fullscreen", false)).apply();
                applyFullscreen();
            } else if (id == 2) {
                boolean sound = !prefs.getBoolean("sound", true);
                edit.putBoolean("sound", sound).apply();
                speaker.setEnabled(sound);
                if (radio != null) {
                    radio.setSound(sound);
                }
            } else if (id == 3) {
                String orient = prefs.getString("orientation", "landscape");
                String next = "sensor".equals(orient) ? "landscape" : ("landscape".equals(orient) ? "portrait" : "sensor");
                edit.putString("orientation", next).apply();
                applyOrientationLock();
            } else if (id == 4) {
                settingsOpen = false;
                layoutButtons(getWidth(), getHeight());
                layoutEdit = true;
            } else if (id == 5) {
                String prefix = getWidth() > getHeight() ? "land" : "port";
                edit.putBoolean("layout." + prefix, false).apply();
                layoutButtons(getWidth(), getHeight());
            } else if (id == 6) {
                edit.putBoolean("tool.flipjump", !prefs.getBoolean("tool.flipjump", false)).apply();
                requestReload();
            } else if (id == 7) {
                edit.putBoolean("tool.music", !prefs.getBoolean("tool.music", false)).apply();
                requestReload();
            } else if (id == 8) {
                edit.putBoolean("tool.songs", !prefs.getBoolean("tool.songs", false)).apply();
                requestReload();
            } else if (id == 9) {
                edit.putBoolean("pass.wifi", !bridgeEnabled("pass.wifi")).apply();
                syncRadios();
                requestReload();
            } else if (id == 10) {
                edit.putBoolean("pass.ble", !bridgeEnabled("pass.ble")).apply();
                syncRadios();
                requestReload();
            } else if (id == 11) {
                edit.putBoolean("pass.nfc", !bridgeEnabled("pass.nfc")).apply();
                syncRadios();
                if (bridgeEnabled("pass.nfc")) {
                    enableNfcReader();
                } else {
                    disableNfcReader();
                }
            } else if (id == 12) {
                edit.putBoolean("pass.ir", !bridgeEnabled("pass.ir")).apply();
                syncRadios();
            } else if (id == 13) {
                edit.putBoolean("pass.gps", !bridgeEnabled("pass.gps")).apply();
                syncRadios();
                requestReload();
            } else if (id == 14) {
                pickToolFile();
            } else if (id == 19) {
                edit.putBoolean(HAPTIC_CLICK, !clickHapticEnabled()).apply();
            } else if (id == 20) {
                int next = clickHapticIntensity() >= 2 ? 0 : clickHapticIntensity() + 1;
                edit.putInt(HAPTIC_INTENSITY, next).apply();
                performClickHaptic();
            } else if (id == 21) {
                String current = landscapeBackgroundId();
                String next = "default".equals(current)
                        ? "white"
                        : ("white".equals(current) ? "blue" : ("blue".equals(current) ? "pink" : "default"));
                edit.putString(LAND_BG, next).apply();
            }
            invalidate();
        }

        private boolean touchLayout(MotionEvent event, int action, float x, float y) {
            if (action == MotionEvent.ACTION_DOWN) {
                if (doneBtn.contains(x, y)) {
                    saveLayout();
                    layoutEdit = false;
                    invalidate();
                    return true;
                }
                dragButton = hit(x, y);
                if (dragButton >= 0) {
                    dragOffX = x - bx[dragButton];
                    dragOffY = y - by[dragButton];
                }
            } else if (action == MotionEvent.ACTION_MOVE && dragButton >= 0) {
                bx[dragButton] = clamp(x - dragOffX, bs[dragButton] / 2f, getWidth() - bs[dragButton] / 2f);
                by[dragButton] = clamp(y - dragOffY, bs[dragButton] / 2f + 70f, getHeight() - bs[dragButton] / 2f);
                buttons[dragButton].set(
                        bx[dragButton] - bs[dragButton] / 2f,
                        by[dragButton] - bs[dragButton] / 2f,
                        bx[dragButton] + bs[dragButton] / 2f,
                        by[dragButton] + bs[dragButton] / 2f);
                invalidate();
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (dragButton >= 0) {
                    saveLayout();
                }
                dragButton = -1;
            }
            return true;
        }

        private void saveLayout() {
            String prefix = getWidth() > getHeight() ? "land" : "port";
            SharedPreferences.Editor edit = prefs.edit();
            edit.putBoolean("layout." + prefix, true);
            for (int i = 0; i < 6; i++) {
                edit.putFloat("layout." + prefix + "." + i + ".x", bx[i]);
                edit.putFloat("layout." + prefix + "." + i + ".y", by[i]);
                edit.putFloat("layout." + prefix + "." + i + ".s", bs[i]);
            }
            edit.apply();
        }

        private float clamp(float v, float min, float max) {
            return Math.max(min, Math.min(max, v));
        }

        private void pressPointer(int pointerId, float x, float y) {
            if (pointerId < 0 || pointerId >= held.length) {
                return;
            }
            int button = hit(x, y);
            if (held[pointerId] == button) {
                return;
            }
            if (held[pointerId] >= 0) {
                Emu.nativeButton(held[pointerId], false);
            }
            held[pointerId] = button;
            if (button >= 0) {
                Emu.nativeButton(button, true);
                performClickHaptic();
            }
        }

        private void releasePointer(int pointerId) {
            if (pointerId < 0 || pointerId >= held.length) {
                return;
            }
            if (held[pointerId] >= 0) {
                Emu.nativeButton(held[pointerId], false);
                held[pointerId] = -1;
            }
        }

        private void releaseAll() {
            for (int i = 0; i < held.length; i++) {
                releasePointer(i);
            }
        }

        private int hit(float x, float y) {
            for (int i = 0; i < buttons.length; i++) {
                float dx = x - buttons[i].centerX();
                float dy = y - buttons[i].centerY();
                float r = bs[i] / 2f;
                if (layoutEdit) {
                    r += dp(8f);
                }
                if (dx * dx + dy * dy <= r * r) {
                    return i;
                }
            }
            return -1;
        }
    }
}
