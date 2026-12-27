package sc.flipper;

final class Emu {
    static {
        System.loadLibrary("flipper_emu");
    }

    private Emu() {}

    static native String nativeStart(byte[] firmware, String filesDir, String cardName);

    static native String nativeReboot();

    static native int nativeRun(long cycles);

    static native byte[] nativeFrame();

    static native void nativeButton(int button, boolean pressed);

    static native int nativeBacklight();

    static native float[] nativeTakeSenses();

    static native String nativeStatus();

    static native boolean nativeWriteSdFile(String path, byte[] data);

    static native boolean nativeRemoveSdFile(String path);

    static native boolean nativeFileExists(String path);

    static native String nativeSave();

    static native void nativeStop();

    static native void nativeNfcPresent(byte[] uid, int atqa0, int atqa1, int sak, byte[] memory);

    static native void nativeNfcRemove();

    static native byte[] nativeBleTakeOps();

    static native byte[] nativeBleGatt();

    static native byte[] nativeBleRead(int handle);

    static native void nativeBleConnected(byte[] addr);

    static native void nativeBleDisconnected();

    static native void nativeBlePaired();

    static native void nativeBleWrite(int handle, byte[] data);

    static native byte[] nativeLpuartTakeTx();

    static native void nativeLpuartPushRx(byte[] data);

    static native void nativeUsartPushRx(byte[] data);

    static native byte[] nativeTakeIr();

    static native byte[] nativeNfcTakeWrites();

    static native void nativeSetClock(int year, int month, int day, int hour, int minute, int second);

    static native void nativeSetBattery(int percent, boolean charging);
}
