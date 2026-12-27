package sc.flipper;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.ConsumerIrManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.MediaPlayer;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.app.PendingIntent;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.nfc.Tag;
import android.nfc.tech.MifareUltralight;
import android.nfc.tech.NfcA;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Bridges the phone NFC reader, Bluetooth adapter, and network into the emulator. */
final class RadioBridge {
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Context context;
    private final Context host;
    private static final String ACTION_USB_PERMISSION = "sc.flipper.USB_PERMISSION";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService wifiWorker = Executors.newSingleThreadExecutor();
    private final ByteArrayOutputStream uart = new ByteArrayOutputStream();
    private final HashMap<UUID, Integer> handleByUuid = new HashMap<UUID, Integer>();
    private final HashMap<Integer, BluetoothGattCharacteristic> charByHandle =
            new HashMap<Integer, BluetoothGattCharacteristic>();

    private boolean nfcOn;
    private boolean bleOn;
    private boolean wifiOn;
    private boolean irOn;
    private boolean gpsOn;
    private boolean usbOn = true;
    private boolean soundOn = true;
    private final ArrayList<UsbDevice> usbDevices = new ArrayList<UsbDevice>();
    private UsbDeviceConnection usbConnection;
    private UsbInterface usbClaimed;
    private UsbEndpoint usbIn;
    private UsbEndpoint usbOut;
    private int usbOpenIndex = -1;
    private boolean usbReceiverRegistered;
    private boolean wifiBusy;
    private BluetoothGattServer gattServer;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothDevice central;
    private Tag nfcTag;
    private MifareUltralight ultralight;
    private MediaPlayer music;
    private BluetoothDevice pairingDevice;
    private int pairingVariant = -1;
    private ConnectivityManager.NetworkCallback wifiCallback;
    private Location lastLocation;
    private long lastNmeaMs;
    private final LinkedHashMap<String, String> btFound = new LinkedHashMap<String, String>();
    private BluetoothGatt clientGatt;
    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            lastLocation = location;
        }

        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {}

        @Override
        public void onProviderEnabled(String provider) {}

        @Override
        public void onProviderDisabled(String provider) {}
    };

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {};

    private final BluetoothGattServerCallback gattCallback = new BluetoothGattServerCallback() {
        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                central = device;
                Emu.nativeBleConnected(hciAddress(device.getAddress()));
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (central != null && central.equals(device)) {
                    central = null;
                }
                Emu.nativeBleDisconnected();
            }
        }

        @Override
        public void onCharacteristicReadRequest(
                BluetoothDevice device,
                int requestId,
                int offset,
                BluetoothGattCharacteristic characteristic) {
            int handle = handleOf(characteristic.getUuid());
            byte[] value = handle == 0 ? new byte[0] : Emu.nativeBleRead(handle);
            if (value == null) {
                value = new byte[0];
            }
            if (offset > value.length) {
                offset = value.length;
            }
            byte[] slice = new byte[value.length - offset];
            System.arraycopy(value, offset, slice, 0, slice.length);
            if (gattServer != null) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice);
            }
        }

        @Override
        public void onCharacteristicWriteRequest(
                BluetoothDevice device,
                int requestId,
                BluetoothGattCharacteristic characteristic,
                boolean preparedWrite,
                boolean responseNeeded,
                int offset,
                byte[] value) {
            int handle = handleOf(characteristic.getUuid());
            if (handle != 0 && value != null) {
                Emu.nativeBleWrite(handle, value);
            }
            if (responseNeeded && gattServer != null) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
        }

        @Override
        public void onDescriptorWriteRequest(
                BluetoothDevice device,
                int requestId,
                BluetoothGattDescriptor descriptor,
                boolean preparedWrite,
                boolean responseNeeded,
                int offset,
                byte[] value) {
            if (responseNeeded && gattServer != null) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
        }
    };

    RadioBridge(Context context) {
        this.host = context;
        this.context = context.getApplicationContext();
        registerPairingReceiver();
        registerUsbReceiver();
    }

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (!ACTION_USB_PERMISSION.equals(intent.getAction())) {
                return;
            }
            boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            pushUart(granted ? "USBPERM OK" : "USBPERM DENY");
        }
    };

    private void registerUsbReceiver() {
        try {
            registerCompat(usbReceiver, new IntentFilter(ACTION_USB_PERMISSION));
            usbReceiverRegistered = true;
        } catch (Exception ignored) {
        }
    }

    private void registerPairingReceiver() {
        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST);
        filter.setPriority(IntentFilter.SYSTEM_HIGH_PRIORITY);
        try {
            registerCompat(pairingReceiver, filter);
        } catch (Exception ignored) {
        }
    }

    private final BroadcastReceiver pairingReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (!BluetoothDevice.ACTION_PAIRING_REQUEST.equals(intent.getAction())) {
                return;
            }
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            int variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, BluetoothDevice.ERROR);
            int key = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_KEY, BluetoothDevice.ERROR);
            pairingDevice = device;
            pairingVariant = variant;
            if (variant == BluetoothDevice.PAIRING_VARIANT_PIN) {
                pushUart("PINREQ PIN");
            } else if (variant == BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION) {
                pushUart("PINREQ CONFIRM " + key);
            } else if (key != BluetoothDevice.ERROR && key >= 0) {
                pushUart("PINREQ SHOW " + key);
            } else {
                pushUart("PINREQ CONFIRM");
            }
        }
    };

    private void pushUart(String line) {
        Emu.nativeLpuartPushRx((line + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private void registerCompat(BroadcastReceiver receiver, IntentFilter filter) {
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(receiver, filter);
        }
    }

    void setNfc(boolean on) {
        nfcOn = on;
        if (!on) {
            Emu.nativeNfcRemove();
        }
    }

    void setBle(boolean on) {
        bleOn = on;
        if (!on) {
            main.post(this::stopAdvertise);
        }
    }

    void setWifi(boolean on) {
        wifiOn = on;
        uart.reset();
    }

    void setIr(boolean on) {
        irOn = on;
        if (!on) {
            Emu.nativeTakeIr();
        }
    }

    void setUsb(boolean on) {
        usbOn = on;
        if (!on) {
            closeUsb();
        }
    }

    @SuppressLint("MissingPermission")
    void setGps(boolean on) {
        gpsOn = on;
        LocationManager locations = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (locations == null) {
            return;
        }
        if (on) {
            try {
                locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locationListener, Looper.getMainLooper());
            } catch (Exception ignored) {
            }
            try {
                locations.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 0f, locationListener, Looper.getMainLooper());
            } catch (Exception ignored) {
            }
            Location gps = null;
            Location net = null;
            try {
                gps = locations.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                net = locations.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            } catch (Exception ignored) {
            }
            lastLocation = gps != null ? gps : net;
        } else {
            try {
                locations.removeUpdates(locationListener);
            } catch (Exception ignored) {
            }
        }
    }

    void setSound(boolean on) {
        soundOn = on;
        if (!on) {
            stopMusic();
        }
    }

    @SuppressLint("MissingPermission")
    void onNfcTag(Tag tag) {
        if (!nfcOn || tag == null) {
            return;
        }
        byte[] uid = tag.getId();
        int atqa0 = 0x44;
        int atqa1 = 0x00;
        int sak = 0x00;
        NfcA nfca = NfcA.get(tag);
        if (nfca != null) {
            byte[] atqa = nfca.getAtqa();
            if (atqa != null && atqa.length >= 2) {
                atqa0 = atqa[0] & 0xFF;
                atqa1 = atqa[1] & 0xFF;
            }
            sak = nfca.getSak() & 0xFF;
        }
        closeUltralight();
        nfcTag = tag;
        byte[] memory = readUltralight(tag);
        Emu.nativeNfcPresent(uid, atqa0, atqa1, sak, memory);
    }

    void onNfcGone() {
        closeUltralight();
        nfcTag = null;
        if (nfcOn) {
            Emu.nativeNfcRemove();
        }
    }

    private byte[] readUltralight(Tag tag) {
        MifareUltralight ultra = MifareUltralight.get(tag);
        if (ultra == null) {
            return new byte[0];
        }
        try {
            ultra.connect();
            ultralight = ultra;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int page = 0; page < 42; page += 4) {
                byte[] chunk = ultra.readPages(page);
                if (chunk == null) {
                    break;
                }
                out.write(chunk);
            }
            return out.toByteArray();
        } catch (Exception e) {
            closeUltralight();
            return new byte[0];
        }
    }

    private void closeUltralight() {
        if (ultralight != null) {
            try {
                ultralight.close();
            } catch (Exception ignored) {
            }
            ultralight = null;
        }
    }

    private void applyNfcWrites() {
        byte[] packed = Emu.nativeNfcTakeWrites();
        if (!nfcOn || packed == null || packed.length < 1) {
            return;
        }
        int count = packed[0] & 0xFF;
        int offset = 1;
        for (int i = 0; i < count && offset + 5 <= packed.length; i++) {
            int page = packed[offset] & 0xFF;
            byte[] data = new byte[4];
            System.arraycopy(packed, offset + 1, data, 0, 4);
            offset += 5;
            if (ultralight == null) {
                continue;
            }
            try {
                if (!ultralight.isConnected()) {
                    ultralight.connect();
                }
                ultralight.writePage(page, data);
            } catch (Exception ignored) {
            }
        }
    }

    /** Called from the emulator thread. Bluetooth and HTTP work is handed off. */
    void poll() {
        if (bleOn) {
            final byte[] ops = Emu.nativeBleTakeOps();
            if (ops != null && ops.length > 0) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        handleBleOps(ops);
                    }
                });
            }
        } else {
            Emu.nativeBleTakeOps();
        }
        pollUart();
        applyNfcWrites();
        pollIr();
        pollGps();
    }

    private void handleBleOps(byte[] ops) {
        int i = 0;
        while (i < ops.length) {
            int type = ops[i++] & 0xFF;
            if (type == 1 && i < ops.length) {
                int len = ops[i++] & 0xFF;
                String name = new String(ops, i, Math.min(len, ops.length - i), StandardCharsets.UTF_8);
                i += len;
                startAdvertise(name);
            } else if (type == 2) {
                stopAdvertise();
            } else if (type == 3 && i + 5 <= ops.length) {
                int handle = (ops[i] & 0xFF) | ((ops[i + 1] & 0xFF) << 8);
                boolean indicate = ops[i + 2] != 0;
                int len = (ops[i + 3] & 0xFF) | ((ops[i + 4] & 0xFF) << 8);
                i += 5;
                byte[] data = new byte[Math.max(0, Math.min(len, ops.length - i))];
                System.arraycopy(ops, i, data, 0, data.length);
                i += len;
                notifyCentral(handle, indicate, data);
            } else if (type == 4 && i < ops.length) {
                boolean enable = ops[i++] != 0;
                if (enable) {
                    wifiWorker.execute(new Runnable() {
                        @Override
                        public void run() {
                            scanBluetooth();
                        }
                    });
                }
            } else if (type == 5) {
                if (gattServer != null && central != null) {
                    gattServer.cancelConnection(central);
                }
            } else {
                break;
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void startAdvertise(String name) {
        BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            return;
        }
        rebuildGatt(manager);
        advertiser = adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) {
            return;
        }
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .setTimeout(0)
                .build();
        AdvertiseData.Builder data = new AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .setIncludeTxPowerLevel(true);
        UUID serial = serialServiceUuid();
        if (serial != null) {
            data.addServiceUuid(new ParcelUuid(serial));
        }
        AdvertiseData scanResponse = new AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build();
        try {
            if (name != null && !name.isEmpty()) {
                adapter.setName(trimAdName(name));
            }
            advertiser.startAdvertising(settings, data.build(), scanResponse, advertiseCallback);
        } catch (SecurityException ignored) {
        }
    }

    private UUID serialServiceUuid() {
        byte[] table = Emu.nativeBleGatt();
        if (table == null || table.length < 2 || table[0] != 2) {
            return uuidFromLe(serialUuidBytes());
        }
        int i = 2;
        int services = table[1] & 0xFF;
        UUID fallback = null;
        for (int n = 0; n < services && i + 3 <= table.length; n++) {
            i += 2;
            int uuidLen = table[i++] & 0xFF;
            if (i + uuidLen > table.length) {
                break;
            }
            byte[] uuidBytes = new byte[uuidLen];
            System.arraycopy(table, i, uuidBytes, 0, uuidLen);
            i += uuidLen;
            UUID uuid = uuidLen == 16 ? uuidFromLe(uuidBytes) : uuid16(uuidBytes);
            if (uuidLen == 16 && (uuidBytes[2] & 0xFF) == 0xFE && (uuidBytes[3] & 0xFF) == 0x60) {
                return uuid;
            }
            if (fallback == null && uuidLen == 16) {
                fallback = uuid;
            }
        }
        return fallback != null ? fallback : uuidFromLe(serialUuidBytes());
    }

    private String trimAdName(String name) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= 32 && c < 127) {
                out.append(c);
            }
        }
        return out.length() == 0 ? "Flipper" : out.toString();
    }

    @SuppressLint("MissingPermission")
    private void rebuildGatt(BluetoothManager manager) {
        if (gattServer != null) {
            gattServer.close();
        }
        handleByUuid.clear();
        charByHandle.clear();
        gattServer = manager.openGattServer(context, gattCallback);
        if (gattServer == null) {
            return;
        }
        byte[] table = Emu.nativeBleGatt();
        if (table == null || table.length < 2 || table[0] != 2) {
            return;
        }
        int i = 2;
        int serviceCount = table[1] & 0xFF;
        HashMap<Integer, BluetoothGattService> services = new HashMap<Integer, BluetoothGattService>();
        ArrayList<BluetoothGattService> ordered = new ArrayList<BluetoothGattService>();
        for (int n = 0; n < serviceCount && i + 3 <= table.length; n++) {
            int handle = (table[i] & 0xFF) | ((table[i + 1] & 0xFF) << 8);
            i += 2;
            int uuidLen = table[i++] & 0xFF;
            if (i + uuidLen > table.length) {
                return;
            }
            byte[] uuidBytes = new byte[uuidLen];
            System.arraycopy(table, i, uuidBytes, 0, uuidLen);
            i += uuidLen;
            UUID uuid = uuidLen == 16 ? uuidFromLe(uuidBytes) : uuid16(uuidBytes);
            BluetoothGattService service = new BluetoothGattService(uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            services.put(handle, service);
            ordered.add(service);
        }
        if (i >= table.length) {
            return;
        }
        int charCount = table[i++] & 0xFF;
        for (int n = 0; n < charCount && i + 6 <= table.length; n++) {
            int serviceHandle = (table[i] & 0xFF) | ((table[i + 1] & 0xFF) << 8);
            i += 2;
            int value = (table[i] & 0xFF) | ((table[i + 1] & 0xFF) << 8);
            i += 2;
            int props = table[i++] & 0xFF;
            int uuidLen = table[i++] & 0xFF;
            if (i + uuidLen > table.length) {
                break;
            }
            byte[] uuidBytes = new byte[uuidLen];
            System.arraycopy(table, i, uuidBytes, 0, uuidLen);
            i += uuidLen;
            UUID uuid = uuidLen == 16 ? uuidFromLe(uuidBytes) : uuid16(uuidBytes);
            BluetoothGattService service = services.get(serviceHandle);
            if (service == null) {
                continue;
            }
            int androidProps = 0;
            if ((props & 0x02) != 0) androidProps |= BluetoothGattCharacteristic.PROPERTY_READ;
            if ((props & 0x04) != 0) androidProps |= BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE;
            if ((props & 0x08) != 0) androidProps |= BluetoothGattCharacteristic.PROPERTY_WRITE;
            if ((props & 0x10) != 0) androidProps |= BluetoothGattCharacteristic.PROPERTY_NOTIFY;
            if ((props & 0x20) != 0) androidProps |= BluetoothGattCharacteristic.PROPERTY_INDICATE;
            BluetoothGattCharacteristic ch = new BluetoothGattCharacteristic(
                    uuid,
                    androidProps == 0 ? BluetoothGattCharacteristic.PROPERTY_READ : androidProps,
                    BluetoothGattCharacteristic.PERMISSION_READ | BluetoothGattCharacteristic.PERMISSION_WRITE);
            ch.setValue(new byte[] {0});
            if ((props & 0x30) != 0) {
                BluetoothGattDescriptor cccd = new BluetoothGattDescriptor(
                        CCCD,
                        BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE);
                cccd.setValue(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE);
                ch.addDescriptor(cccd);
            }
            service.addCharacteristic(ch);
            handleByUuid.put(uuid, value);
            charByHandle.put(value, ch);
        }
        for (BluetoothGattService service : ordered) {
            gattServer.addService(service);
        }
    }

    private int handleOf(UUID uuid) {
        Integer handle = handleByUuid.get(uuid);
        return handle == null ? 0 : handle;
    }

    @SuppressLint("MissingPermission")
    private void notifyCentral(int handle, boolean indicate, byte[] data) {
        if (gattServer == null || central == null) {
            return;
        }
        BluetoothGattCharacteristic ch = charByHandle.get(handle);
        if (ch == null) {
            return;
        }
        ch.setValue(data);
        gattServer.notifyCharacteristicChanged(central, ch, indicate);
    }

    @SuppressLint("MissingPermission")
    private void stopAdvertise() {
        if (advertiser != null) {
            try {
                advertiser.stopAdvertising(advertiseCallback);
            } catch (SecurityException ignored) {
            }
        }
        if (gattServer != null && central != null) {
            gattServer.cancelConnection(central);
        }
    }

    private final ArrayList<String> uartLines = new ArrayList<String>();

    private void pollUart() {
        byte[] tx = Emu.nativeLpuartTakeTx();
        if (tx != null) {
            for (byte b : tx) {
                if (b == '\n') {
                    String line = new String(uart.toByteArray(), StandardCharsets.UTF_8).trim();
                    uart.reset();
                    if (line.length() > 0 && uartLines.size() < 16) {
                        uartLines.add(line);
                    }
                } else if (uart.size() < 512) {
                    uart.write(b & 0xFF);
                }
            }
        }
        if (wifiBusy || uartLines.isEmpty()) {
            return;
        }
        final String line = uartLines.remove(0);
        wifiBusy = true;
        wifiWorker.execute(new Runnable() {
            @Override
            public void run() {
                String reply = answer(line);
                Emu.nativeLpuartPushRx((reply + "\n").getBytes(StandardCharsets.UTF_8));
                wifiBusy = false;
            }
        });
    }

    private String answer(String line) {
        if ("WIFI?".equals(line)) {
            return "WIFI " + wifiStatus();
        }
        if (line.startsWith("GET ")) {
            return httpGet(line.substring(4).trim());
        }
        if ("SCAN".equals(line)) {
            return wifiOn ? wifiScan() : "ERR wifi off";
        }
        if (line.startsWith("WIFICONN")) {
            return wifiOn ? wifiConnect(line) : "ERR wifi off";
        }
        if ("BTSCAN".equals(line)) {
            return bleOn ? scanBluetooth() : "ERR bluetooth off";
        }
        if (line.startsWith("BTPAIR ")) {
            if (!bleOn) {
                return "ERR bluetooth off";
            }
            startPairBluetooth(line.substring(7).trim());
            return "PAIR WAIT";
        }
        if (line.startsWith("BTPIN ")) {
            return bleOn ? submitPin(line.substring(6).trim()) : "ERR bluetooth off";
        }
        if (line.startsWith("BTCONN ")) {
            return bleOn ? connectBluetooth(line.substring(7).trim()) : "ERR bluetooth off";
        }
        if ("GPS?".equals(line)) {
            return gpsOn ? gpsLine() : "ERR gps off";
        }
        if ("PLAY".equals(line)) {
            return playMusic("flipper_sc_test.mp3");
        }
        if (line.startsWith("PLAY ")) {
            return playMusic(line.substring(5).trim());
        }
        if ("STOP".equals(line)) {
            stopMusic();
            return "STOP OK";
        }
        if ("USBHOST".equals(line)) {
            return usbOn ? usbHostList() : "ERR usb off";
        }
        if (line.startsWith("USBINFO ")) {
            return usbOn ? usbHostInfo(line.substring(8).trim()) : "ERR usb off";
        }
        if (line.startsWith("USBREAD ")) {
            return usbOn ? usbSerialRead(line.substring(8).trim()) : "ERR usb off";
        }
        if (line.startsWith("USBWRITE ")) {
            return usbOn ? usbSerialWrite(line.substring(9)) : "ERR usb off";
        }
        if (line.startsWith("USBDISK ")) {
            return usbOn ? usbDiskInfo(line.substring(8).trim()) : "ERR usb off";
        }
        return "ERR unknown";
    }

    private String usbHostList() {
        UsbManager usb = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        usbDevices.clear();
        StringBuilder out = new StringBuilder("USBBEGIN");
        if (usb == null) {
            return "USBBEGIN\nUSBEND";
        }
        for (UsbDevice device : usb.getDeviceList().values()) {
            if (usbDevices.size() >= 8) {
                break;
            }
            usbDevices.add(device);
            String name = device.getProductName();
            if (name == null || name.length() == 0) {
                name = String.format(Locale.US, "%04X:%04X", device.getVendorId(), device.getProductId());
            }
            if (name.length() > 18) {
                name = name.substring(0, 18);
            }
            out.append('\n').append("USB|").append(name.replace('\n', ' '));
        }
        out.append('\n').append("USBEND");
        return out.toString();
    }

    private String usbHostInfo(String indexText) {
        int index;
        try {
            index = Integer.parseInt(indexText);
        } catch (NumberFormatException e) {
            return "ERR usb index";
        }
        if (index < 0 || index >= usbDevices.size()) {
            return "ERR usb index";
        }
        UsbManager usb = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (usb == null) {
            return "ERR usb";
        }
        UsbDevice device = usbDevices.get(index);
        if (!usb.hasPermission(device)) {
            requestUsbPermission(usb, device);
            return "USBINFO ALLOW phone";
        }
        closeUsb();
        UsbDeviceConnection connection = usb.openDevice(device);
        if (connection == null) {
            return "USBINFO OPEN FAIL";
        }
        usbConnection = connection;
        usbOpenIndex = index;
        findSerial(device, connection);
        String maker = safeUsb(device.getManufacturerName());
        String product = safeUsb(device.getProductName());
        String serial = "";
        try {
            serial = safeUsb(connection.getSerial());
        } catch (SecurityException ignored) {
        }
        String kind = usbIn != null && usbOut != null ? "serial" : "open";
        return String.format(
                Locale.US,
                "USBINFO %04X:%04X c%d i%d %s %s %s %s",
                device.getVendorId(),
                device.getProductId(),
                device.getDeviceClass(),
                device.getInterfaceCount(),
                kind,
                maker,
                product,
                serial);
    }

    private void requestUsbPermission(UsbManager usb, UsbDevice device) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        Intent intent = new Intent(ACTION_USB_PERMISSION);
        intent.setPackage(context.getPackageName());
        PendingIntent pending = PendingIntent.getBroadcast(host, 0, intent, flags);
        usb.requestPermission(device, pending);
    }

    private void findSerial(UsbDevice device, UsbDeviceConnection connection) {
        usbIn = null;
        usbOut = null;
        usbClaimed = null;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface intf = device.getInterface(i);
            int cls = intf.getInterfaceClass();
            if (cls == UsbConstants.USB_CLASS_MASS_STORAGE || cls == UsbConstants.USB_CLASS_HID) {
                continue;
            }
            boolean serial = cls == UsbConstants.USB_CLASS_CDC_DATA
                    || cls == UsbConstants.USB_CLASS_COMM
                    || cls == UsbConstants.USB_CLASS_VENDOR_SPEC;
            if (!serial) {
                continue;
            }
            UsbEndpoint in = null;
            UsbEndpoint out = null;
            for (int e = 0; e < intf.getEndpointCount(); e++) {
                UsbEndpoint ep = intf.getEndpoint(e);
                if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    continue;
                }
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                    in = ep;
                } else if (ep.getDirection() == UsbConstants.USB_DIR_OUT) {
                    out = ep;
                }
            }
            if (in != null && out != null && connection.claimInterface(intf, true)) {
                usbClaimed = intf;
                usbIn = in;
                usbOut = out;
                configureCdc(device, connection);
                return;
            }
        }
        // Some USB serial chips expose bulk endpoints on a vendor interface only.
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface intf = device.getInterface(i);
            int cls = intf.getInterfaceClass();
            if (cls == UsbConstants.USB_CLASS_MASS_STORAGE || cls == UsbConstants.USB_CLASS_HID) {
                continue;
            }
            UsbEndpoint in = null;
            UsbEndpoint out = null;
            for (int e = 0; e < intf.getEndpointCount(); e++) {
                UsbEndpoint ep = intf.getEndpoint(e);
                if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    continue;
                }
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                    in = ep;
                } else if (ep.getDirection() == UsbConstants.USB_DIR_OUT) {
                    out = ep;
                }
            }
            if (in != null && out != null && connection.claimInterface(intf, true)) {
                usbClaimed = intf;
                usbIn = in;
                usbOut = out;
                return;
            }
        }
    }

    private void configureCdc(UsbDevice device, UsbDeviceConnection connection) {
        int control = -1;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            if (device.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_COMM) {
                control = device.getInterface(i).getId();
                break;
            }
        }
        if (control < 0) {
            return;
        }
        byte[] coding = new byte[] {
            0x00, (byte) 0xC2, 0x01, 0x00, // 115200 little endian
            0x00, // 1 stop bit
            0x00, // no parity
            0x08 // 8 data bits
        };
        connection.controlTransfer(0x21, 0x20, 0, control, coding, coding.length, 500);
        connection.controlTransfer(0x21, 0x22, 0x03, control, null, 0, 500);
    }

    private String usbDiskInfo(String indexText) {
        if (!usbReady(indexText)) {
            String opened = usbHostInfo(indexText);
            if (opened.startsWith("USBINFO ALLOW")) {
                return "USBDISK ALLOW phone";
            }
            if (!usbReady(indexText)) {
                return opened.startsWith("USBINFO") ? "USBDISK no device" : opened;
            }
        }
        UsbDevice device = usbDevices.get(usbOpenIndex);
        UsbInterface disk = null;
        UsbEndpoint in = null;
        UsbEndpoint out = null;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf.getInterfaceClass() != UsbConstants.USB_CLASS_MASS_STORAGE) {
                continue;
            }
            for (int e = 0; e < intf.getEndpointCount(); e++) {
                UsbEndpoint ep = intf.getEndpoint(e);
                if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    continue;
                }
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                    in = ep;
                } else {
                    out = ep;
                }
            }
            if (in != null && out != null) {
                disk = intf;
                break;
            }
        }
        if (disk == null || usbConnection == null) {
            return "USBDISK not storage";
        }
        if (usbClaimed != disk && !usbConnection.claimInterface(disk, true)) {
            return "USBDISK claim fail";
        }
        usbClaimed = disk;
        byte[] inquiry = scsi(out, in, new byte[] {0x12, 0, 0, 0, 36, 0}, 36);
        byte[] capacity = scsi(out, in, new byte[] {0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0}, 8);
        if (capacity == null || capacity.length < 8) {
            return "USBDISK read fail";
        }
        long blocks = ((capacity[0] & 0xFFL) << 24)
                | ((capacity[1] & 0xFFL) << 16)
                | ((capacity[2] & 0xFFL) << 8)
                | (capacity[3] & 0xFFL);
        int blockSize = ((capacity[4] & 0xFF) << 24)
                | ((capacity[5] & 0xFF) << 16)
                | ((capacity[6] & 0xFF) << 8)
                | (capacity[7] & 0xFF);
        String vendor = inquiry == null ? "-" : ascii(inquiry, 8, 8);
        String product = inquiry == null ? "-" : ascii(inquiry, 16, 16);
        long megabytes = blockSize > 0 ? ((blocks + 1) * (long) blockSize) / (1024L * 1024L) : 0;
        return String.format(Locale.US, "USBDISK %s %s %dMB", vendor, product, megabytes);
    }

    private byte[] scsi(UsbEndpoint out, UsbEndpoint in, byte[] command, int dataLength) {
        byte[] cbw = new byte[31];
        cbw[0] = 0x55;
        cbw[1] = 0x53;
        cbw[2] = 0x42;
        cbw[3] = 0x43;
        cbw[4] = 1;
        cbw[8] = (byte) (dataLength & 0xFF);
        cbw[9] = (byte) ((dataLength >> 8) & 0xFF);
        cbw[12] = (byte) 0x80;
        cbw[14] = (byte) command.length;
        System.arraycopy(command, 0, cbw, 15, command.length);
        if (usbConnection.bulkTransfer(out, cbw, cbw.length, 800) != cbw.length) {
            return null;
        }
        byte[] data = new byte[dataLength];
        int got = usbConnection.bulkTransfer(in, data, data.length, 800);
        byte[] csw = new byte[13];
        usbConnection.bulkTransfer(in, csw, csw.length, 800);
        if (got <= 0) {
            return null;
        }
        if (got < data.length) {
            byte[] shortData = new byte[got];
            System.arraycopy(data, 0, shortData, 0, got);
            return shortData;
        }
        return data;
    }

    private static String ascii(byte[] data, int offset, int length) {
        if (data.length < offset + length) {
            return "-";
        }
        String text = new String(data, offset, length, StandardCharsets.US_ASCII).trim();
        return text.length() == 0 ? "-" : text.replace(' ', '_');
    }

    private String usbSerialRead(String indexText) {
        if (!usbReady(indexText)) {
            String opened = usbHostInfo(indexText);
            if (opened.startsWith("USBINFO ALLOW")) {
                return "USBREAD ALLOW phone";
            }
            if (!usbReady(indexText)) {
                return opened.startsWith("USBINFO") ? "USBREAD no serial" : opened;
            }
        }
        if (usbIn == null || usbConnection == null) {
            return "USBREAD no serial";
        }
        byte[] buf = new byte[48];
        int n = usbConnection.bulkTransfer(usbIn, buf, buf.length, 400);
        if (n <= 0) {
            return "USBREAD empty";
        }
        String text = new String(buf, 0, n, StandardCharsets.US_ASCII).replace('\n', ' ').replace('\r', ' ').trim();
        if (text.length() == 0) {
            return "USBREAD " + n + " bytes";
        }
        if (text.length() > 40) {
            text = text.substring(0, 40);
        }
        return "USBREAD " + text;
    }

    private String usbSerialWrite(String rest) {
        String indexText = rest.trim();
        String payload = "ping";
        int space = indexText.indexOf(' ');
        if (space > 0) {
            payload = indexText.substring(space + 1);
            indexText = indexText.substring(0, space);
        }
        if (!usbReady(indexText)) {
            return "ERR usb serial";
        }
        if (usbOut == null || usbConnection == null) {
            return "USBWRITE no serial";
        }
        byte[] data = (payload + "\n").getBytes(StandardCharsets.US_ASCII);
        int n = usbConnection.bulkTransfer(usbOut, data, data.length, 400);
        return n > 0 ? "USBWRITE OK" : "USBWRITE FAIL";
    }

    private boolean usbReady(String indexText) {
        int index;
        try {
            index = Integer.parseInt(indexText.trim());
        } catch (NumberFormatException e) {
            return false;
        }
        return usbConnection != null && usbOpenIndex == index;
    }

    private static String safeUsb(String value) {
        if (value == null || value.length() == 0) {
            return "-";
        }
        String cleaned = value.replace('\n', ' ').replace('\r', ' ').trim();
        if (cleaned.length() > 16) {
            cleaned = cleaned.substring(0, 16);
        }
        return cleaned.length() == 0 ? "-" : cleaned;
    }

    private void closeUsb() {
        if (usbConnection != null && usbClaimed != null) {
            try {
                usbConnection.releaseInterface(usbClaimed);
            } catch (Exception ignored) {
            }
        }
        if (usbConnection != null) {
            try {
                usbConnection.close();
            } catch (Exception ignored) {
            }
        }
        usbConnection = null;
        usbClaimed = null;
        usbIn = null;
        usbOut = null;
        usbOpenIndex = -1;
    }

    @SuppressLint("MissingPermission")
    private String wifiStatus() {
        WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        String ssid = "none";
        String ip = "0.0.0.0";
        if (wifi != null) {
            WifiInfo info = wifi.getConnectionInfo();
            if (info != null && info.getSSID() != null) {
                ssid = info.getSSID().replace("\"", "");
            }
            int addr = info == null ? 0 : info.getIpAddress();
            ip = String.format(
                    "%d.%d.%d.%d",
                    addr & 0xFF,
                    (addr >> 8) & 0xFF,
                    (addr >> 16) & 0xFF,
                    (addr >> 24) & 0xFF);
        }
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        boolean online = false;
        if (cm != null) {
            Network network = cm.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
            online = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        }
        return ssid + " " + ip + (online ? " online" : " offline");
    }

    private String httpGet(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String body = "";
            if (in != null) {
                byte[] buf = new byte[80];
                int n = in.read(buf);
                if (n > 0) {
                    body = new String(buf, 0, n, StandardCharsets.UTF_8).replace('\n', ' ').replace('\r', ' ');
                }
                in.close();
            }
            return "HTTP " + code + " " + body;
        } catch (Exception e) {
            String message = e.getMessage() == null ? "request failed" : e.getMessage();
            return "HTTP 0 " + message.replace('\n', ' ');
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    @SuppressLint("MissingPermission")
    private String wifiScan() {
        WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wifi == null) {
            return "ERR no wifi";
        }
        try {
            wifi.startScan();
        } catch (Exception ignored) {
        }
        try {
            Thread.sleep(2800);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        List<android.net.wifi.ScanResult> results;
        try {
            results = wifi.getScanResults();
        } catch (SecurityException e) {
            return "ERR location permission";
        }
        StringBuilder out = new StringBuilder("SCANBEGIN");
        int shown = 0;
        if (results != null) {
            for (android.net.wifi.ScanResult result : results) {
                if (shown >= 12) {
                    break;
                }
                String ssid = result.SSID == null || result.SSID.isEmpty() ? "(hidden)" : result.SSID;
                ssid = ssid.replace('|', '/').replace('\n', ' ').replace('\t', ' ');
                String caps = result.capabilities == null ? "" : result.capabilities;
                String sec = "open";
                if (caps.contains("WPA") || caps.contains("SAE") || caps.contains("PSK")) {
                    sec = "wpa";
                } else if (caps.contains("WEP")) {
                    sec = "wep";
                }
                out.append('\n').append("AP|").append(ssid).append('|').append(result.level).append('|').append(sec);
                shown++;
            }
        }
        out.append('\n').append("SCANEND");
        return out.toString();
    }

    private String wifiConnect(String line) {
        String body = line.startsWith("WIFICONN\t") ? line.substring(9) : line.substring("WIFICONN".length()).trim();
        String ssid;
        String password;
        int tab = body.indexOf('\t');
        if (tab >= 0) {
            ssid = body.substring(0, tab);
            password = body.substring(tab + 1);
        } else {
            ssid = body;
            password = "";
        }
        if (ssid.isEmpty() || "(hidden)".equals(ssid)) {
            return "WIFI FAIL ssid";
        }
        if (Build.VERSION.SDK_INT >= 29) {
            return wifiConnectSpecifier(ssid, password);
        }
        return wifiConnectLegacy(ssid, password);
    }

    private String wifiConnectSpecifier(final String ssid, String password) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return "WIFI FAIL service";
        }
        WifiNetworkSpecifier.Builder spec = new WifiNetworkSpecifier.Builder().setSsid(ssid);
        if (password != null && !password.isEmpty()) {
            spec.setWpa2Passphrase(password);
        }
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec.build())
                .build();
        final CountDownLatch done = new CountDownLatch(1);
        final boolean[] ok = {false};
        if (wifiCallback != null) {
            try {
                cm.unregisterNetworkCallback(wifiCallback);
            } catch (Exception ignored) {
            }
        }
        wifiCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                ok[0] = true;
                done.countDown();
            }

            @Override
            public void onUnavailable() {
                done.countDown();
            }
        };
        try {
            cm.requestNetwork(request, wifiCallback, main);
            done.await(60, TimeUnit.SECONDS);
        } catch (SecurityException e) {
            return "WIFI FAIL permission";
        } catch (Exception e) {
            return "WIFI FAIL";
        }
        return ok[0] ? "WIFI OK " + ssid : "WIFI FAIL";
    }

    @SuppressLint("MissingPermission")
    private String wifiConnectLegacy(String ssid, String password) {
        WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wifi == null) {
            return "WIFI FAIL service";
        }
        try {
            WifiConfiguration conf = new WifiConfiguration();
            conf.SSID = "\"" + ssid + "\"";
            if (password == null || password.isEmpty()) {
                conf.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
            } else {
                conf.preSharedKey = "\"" + password + "\"";
            }
            int id = wifi.addNetwork(conf);
            if (id < 0) {
                return "WIFI FAIL add";
            }
            wifi.disconnect();
            boolean enabled = wifi.enableNetwork(id, true);
            wifi.reconnect();
            return enabled ? "WIFI OK " + ssid : "WIFI FAIL";
        } catch (Exception e) {
            return "WIFI FAIL";
        }
    }

    private void startPairBluetooth(final String address) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                pushUart(pairBluetooth(address));
            }
        }, "bt-pair").start();
    }

    @SuppressLint("MissingPermission")
    private String submitPin(String pin) {
        BluetoothDevice device = pairingDevice;
        if (device == null) {
            return "PIN FAIL none";
        }
        try {
            if ("CANCEL".equals(pin) || "NO".equals(pin)) {
                device.setPairingConfirmation(false);
                pairingDevice = null;
                return "PIN cancel";
            }
            if ("YES".equals(pin)) {
                device.setPairingConfirmation(true);
                return "PIN OK";
            }
            boolean accepted = device.setPin(pin.getBytes(StandardCharsets.UTF_8));
            return accepted ? "PIN OK" : "PIN FAIL system";
        } catch (Exception e) {
            return "PIN FAIL system";
        }
    }

    @SuppressLint("MissingPermission")
    private String scanBluetooth() {
        BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            return "ERR bluetooth off";
        }
        synchronized (btFound) {
            btFound.clear();
        }
        final CountDownLatch done = new CountDownLatch(1);
        final BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        final ScanCallback callback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, android.bluetooth.le.ScanResult result) {
                BluetoothDevice device = result.getDevice();
                if (device == null || device.getAddress() == null) {
                    return;
                }
                String name = null;
                try {
                    name = device.getName();
                } catch (SecurityException ignored) {
                }
                if (name == null || name.isEmpty()) {
                    name = "BLE";
                }
                name = name.replace('|', '/');
                if (name.length() > 16) {
                    name = name.substring(0, 16);
                }
                synchronized (btFound) {
                    btFound.put(device.getAddress(), name + "|" + device.getAddress());
                }
            }
        };
        BroadcastReceiver classic = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (!BluetoothDevice.ACTION_FOUND.equals(intent.getAction())) {
                    return;
                }
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (device == null || device.getAddress() == null) {
                    return;
                }
                String name = null;
                try {
                    name = device.getName();
                } catch (SecurityException ignored) {
                }
                if (name == null || name.isEmpty()) {
                    name = "BT";
                }
                name = name.replace('|', '/');
                if (name.length() > 16) {
                    name = name.substring(0, 16);
                }
                synchronized (btFound) {
                    btFound.put(device.getAddress(), name + "|" + device.getAddress());
                }
            }
        };
        try {
            registerCompat(classic, new IntentFilter(BluetoothDevice.ACTION_FOUND));
            if (scanner != null) {
                scanner.startScan(callback);
            }
            adapter.startDiscovery();
            done.await(4, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        } finally {
            try {
                if (scanner != null) {
                    scanner.stopScan(callback);
                }
            } catch (Exception ignored) {
            }
            try {
                adapter.cancelDiscovery();
            } catch (Exception ignored) {
            }
            try {
                context.unregisterReceiver(classic);
            } catch (Exception ignored) {
            }
        }
        StringBuilder out = new StringBuilder("BTBEGIN");
        synchronized (btFound) {
            int shown = 0;
            for (String row : btFound.values()) {
                if (shown >= 10) {
                    break;
                }
                out.append('\n').append("DEV|").append(row);
                shown++;
            }
        }
        out.append('\n').append("BTEND");
        return out.toString();
    }

    @SuppressLint("MissingPermission")
    private String pairBluetooth(final String address) {
        BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            return "PAIR FAIL off";
        }
        final BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(address);
        } catch (Exception e) {
            return "PAIR FAIL addr";
        }
        try {
            if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
                return "PAIR OK";
            }
        } catch (SecurityException e) {
            return "PAIR FAIL permission";
        }
        final CountDownLatch done = new CountDownLatch(1);
        BroadcastReceiver bonds = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())) {
                    return;
                }
                BluetoothDevice changed = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (changed == null || !address.equals(changed.getAddress())) {
                    return;
                }
                int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE);
                if (state == BluetoothDevice.BOND_BONDED || state == BluetoothDevice.BOND_NONE) {
                    done.countDown();
                }
            }
        };
        try {
            registerCompat(bonds, new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED));
            if (!device.createBond()) {
                return "PAIR FAIL start";
            }
            done.await(60, TimeUnit.SECONDS);
            return device.getBondState() == BluetoothDevice.BOND_BONDED ? "PAIR OK" : "PAIR FAIL";
        } catch (Exception e) {
            return "PAIR FAIL";
        } finally {
            try {
                context.unregisterReceiver(bonds);
            } catch (Exception ignored) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private String connectBluetooth(final String address) {
        BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            return "CONN FAIL off";
        }
        final BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(address);
        } catch (Exception e) {
            return "CONN FAIL addr";
        }
        final CountDownLatch done = new CountDownLatch(1);
        final boolean[] ok = {false};
        main.post(new Runnable() {
            @Override
            public void run() {
                if (clientGatt != null) {
                    clientGatt.close();
                    clientGatt = null;
                }
                clientGatt = device.connectGatt(context, false, new BluetoothGattCallback() {
                    @Override
                    public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                        if (newState == BluetoothProfile.STATE_CONNECTED) {
                            ok[0] = true;
                            done.countDown();
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            done.countDown();
                        }
                    }
                });
            }
        });
        try {
            done.await(12, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ok[0] ? "CONN OK" : "CONN FAIL";
    }

    private String gpsLine() {
        Location location = lastLocation;
        if (location == null) {
            return "GPS none none no-fix";
        }
        return String.format(
                Locale.US,
                "GPS %.6f %.6f %.0fm",
                location.getLatitude(),
                location.getLongitude(),
                location.hasAltitude() ? location.getAltitude() : 0d);
    }

    private void pollGps() {
        if (!gpsOn) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastNmeaMs < 1000L) {
            return;
        }
        lastNmeaMs = now;
        Location location = lastLocation;
        if (location == null) {
            return;
        }
        String nmea = nmeaSentences(location);
        Emu.nativeUsartPushRx(nmea.getBytes(StandardCharsets.US_ASCII));
    }

    private static String nmeaSentences(Location location) {
        double lat = location.getLatitude();
        double lon = location.getLongitude();
        String ns = lat >= 0 ? "N" : "S";
        String ew = lon >= 0 ? "E" : "W";
        String latNmea = nmeaCoord(Math.abs(lat), true);
        String lonNmea = nmeaCoord(Math.abs(lon), false);
        java.util.Calendar utc = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"));
        String time = String.format(
                Locale.US,
                "%02d%02d%02d.00",
                utc.get(java.util.Calendar.HOUR_OF_DAY),
                utc.get(java.util.Calendar.MINUTE),
                utc.get(java.util.Calendar.SECOND));
        String date = String.format(
                Locale.US,
                "%02d%02d%02d",
                utc.get(java.util.Calendar.DAY_OF_MONTH),
                utc.get(java.util.Calendar.MONTH) + 1,
                utc.get(java.util.Calendar.YEAR) % 100);
        double alt = location.hasAltitude() ? location.getAltitude() : 0d;
        String gga = "GPGGA," + time + "," + latNmea + "," + ns + "," + lonNmea + "," + ew + ",1,08,1.0,"
                + String.format(Locale.US, "%.1f", alt) + ",M,0.0,M,,";
        String rmc = "GPRMC," + time + ",A," + latNmea + "," + ns + "," + lonNmea + "," + ew
                + ",0.0,0.0," + date + ",,,A";
        return "$" + gga + "*" + nmeaChecksum(gga) + "\r\n$" + rmc + "*" + nmeaChecksum(rmc) + "\r\n";
    }

    private static String nmeaCoord(double value, boolean latitude) {
        int degrees = (int) value;
        double minutes = (value - degrees) * 60d;
        return latitude
                ? String.format(Locale.US, "%02d%07.4f", degrees, minutes)
                : String.format(Locale.US, "%03d%07.4f", degrees, minutes);
    }

    private static String nmeaChecksum(String body) {
        int crc = 0;
        for (int i = 0; i < body.length(); i++) {
            crc ^= body.charAt(i);
        }
        return String.format(Locale.US, "%02X", crc);
    }

    private void pollIr() {
        byte[] packed = Emu.nativeTakeIr();
        if (!irOn || packed == null || packed.length < 2) {
            return;
        }
        if (context.checkSelfPermission(Manifest.permission.TRANSMIT_IR)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        ConsumerIrManager ir = (ConsumerIrManager) context.getSystemService(Context.CONSUMER_IR_SERVICE);
        if (ir == null || !ir.hasIrEmitter()) {
            return;
        }
        int offset = 0;
        int count = (packed[0] & 0xFF) | ((packed[1] & 0xFF) << 8);
        offset = 2;
        for (int s = 0; s < count && offset + 6 <= packed.length; s++) {
            int hz = (packed[offset] & 0xFF)
                    | ((packed[offset + 1] & 0xFF) << 8)
                    | ((packed[offset + 2] & 0xFF) << 16)
                    | ((packed[offset + 3] & 0xFF) << 24);
            offset += 4;
            int n = (packed[offset] & 0xFF) | ((packed[offset + 1] & 0xFF) << 8);
            offset += 2;
            if (n <= 0 || offset + n * 4 > packed.length) {
                break;
            }
            int[] pattern = new int[n];
            long total = 0;
            for (int i = 0; i < n; i++) {
                int us = (packed[offset] & 0xFF)
                        | ((packed[offset + 1] & 0xFF) << 8)
                        | ((packed[offset + 2] & 0xFF) << 16)
                        | ((packed[offset + 3] & 0xFF) << 24);
                offset += 4;
                if (us < 1) {
                    us = 1;
                }
                pattern[i] = us;
                total += us;
            }
            if (hz < 20000) {
                hz = 38000;
            }
            if (total > 0 && total < 2_000_000L) {
                try {
                    ir.transmit(hz, pattern);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private String playMusic(String name) {
        if (!soundOn) {
            return "PLAY sound off";
        }
        if (!"flipper_sc_test.mp3".equals(name) && !"user-song.mp3".equals(name)) {
            return "PLAY FAIL name";
        }
        stopMusic();
        try {
            java.io.File out = new java.io.File(context.getCacheDir(), name);
            InputStream in = context.getAssets().open("tools/" + name);
            java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            fos.close();
            in.close();
            music = new MediaPlayer();
            music.setDataSource(out.getAbsolutePath());
            music.prepare();
            music.start();
            return "PLAY OK";
        } catch (Exception e) {
            stopMusic();
            return "PLAY FAIL";
        }
    }

    private void stopMusic() {
        if (music != null) {
            try {
                music.stop();
            } catch (Exception ignored) {
            }
            try {
                music.release();
            } catch (Exception ignored) {
            }
            music = null;
        }
    }

    private static byte[] serialUuidBytes() {
        return new byte[] {
            0x00, 0x00, (byte) 0xFE, 0x60, (byte) 0xCC, 0x7A, 0x48, 0x2A,
            (byte) 0x98, 0x4A, 0x7F, 0x2E, (byte) 0xD5, (byte) 0xB3, (byte) 0xE5, (byte) 0x8F
        };
    }

    private static UUID uuidFromLe(byte[] le) {
        byte[] be = new byte[16];
        for (int i = 0; i < 16; i++) {
            be[i] = le[15 - i];
        }
        long msb = 0;
        long lsb = 0;
        for (int i = 0; i < 8; i++) {
            msb = (msb << 8) | (be[i] & 0xFF);
        }
        for (int i = 8; i < 16; i++) {
            lsb = (lsb << 8) | (be[i] & 0xFF);
        }
        return new UUID(msb, lsb);
    }

    private static UUID uuid16(byte[] le) {
        int v = (le[0] & 0xFF) | ((le.length > 1 ? le[1] & 0xFF : 0) << 8);
        return UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", v));
    }

    /** Android shows the address most-significant byte first. HCI wants it reversed. */
    private static byte[] hciAddress(String addr) {
        String[] parts = addr.split(":");
        byte[] out = new byte[6];
        for (int i = 0; i < 6 && i < parts.length; i++) {
            out[5 - i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return out;
    }

    void close() {
        try {
            context.unregisterReceiver(pairingReceiver);
        } catch (Exception ignored) {
        }
        if (usbReceiverRegistered) {
            try {
                context.unregisterReceiver(usbReceiver);
            } catch (Exception ignored) {
            }
            usbReceiverRegistered = false;
        }
        closeUsb();
        if (wifiCallback != null) {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                try {
                    cm.unregisterNetworkCallback(wifiCallback);
                } catch (Exception ignored) {
                }
            }
            wifiCallback = null;
        }
        stopAdvertise();
        stopMusic();
        closeUltralight();
        setGps(false);
        if (clientGatt != null) {
            clientGatt.close();
            clientGatt = null;
        }
        wifiWorker.shutdownNow();
        if (gattServer != null) {
            gattServer.close();
            gattServer = null;
        }
    }
}
