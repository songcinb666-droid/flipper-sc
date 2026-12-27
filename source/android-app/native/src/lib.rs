//! Android host for the dryflash STM32WB55 emulator.
//! The LCD bytes and button events come from the emulated firmware, not from a redrawn menu.

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use dryflash_core::board::fat32::{self, Volume};
use dryflash_core::board::sdcard::{BlockStore, SdCard, BLOCK_SIZE};
use dryflash_core::board::senses::Sense;
use dryflash_core::board::Button;
use dryflash_core::loader::dfu;
use dryflash_core::loader::package::{install_resources, Package};
use dryflash_core::machine::{Machine, RunExit};
use jni::objects::{JByteArray, JClass, JFloatArray, JString};
use jni::sys::{jboolean, jint, jlong};
use jni::JNIEnv;

const CARD_BLOCKS: u32 = 2_097_152;
const CARD_SERIAL: u32 = 0x4446_0001;
const RECORD: usize = 4 + BLOCK_SIZE;
const FRAME_LEN: usize = 128 * 64;

struct Emu {
    machine: Machine,
    card_path: PathBuf,
    files_dir: PathBuf,
    card_name: String,
    firmware: Vec<u8>,
    loaded: bool,
    last_stop: String,
    firmware_info: String,
}

static EMU: Mutex<Option<Emu>> = Mutex::new(None);

fn with_emu<T>(f: impl FnOnce(&mut Emu) -> T) -> Option<T> {
    let mut guard = EMU.lock().ok()?;
    guard.as_mut().map(f)
}

fn fresh_card() -> SdCard {
    let mut store = BlockStore::default();
    fat32::format(&mut store, CARD_BLOCKS, CARD_SERIAL);
    SdCard::new(CARD_BLOCKS, store)
}

fn restore_card(records: &[u8]) -> Result<SdCard, String> {
    if records.len() % RECORD != 0 {
        return Err("saved card image is truncated".into());
    }
    let mut store = BlockStore::default();
    for rec in records.chunks_exact(RECORD) {
        let lba = u32::from_le_bytes(rec[..4].try_into().unwrap());
        if lba >= CARD_BLOCKS {
            return Err(format!("saved card block {lba} is outside the card"));
        }
        store.write(lba, &rec[4..]);
    }
    store.take_dirty();
    if records.is_empty() {
        fat32::format(&mut store, CARD_BLOCKS, CARD_SERIAL);
    }
    Ok(SdCard::new(CARD_BLOCKS, store))
}

fn save_card(emu: &Emu) -> Result<(), String> {
    let Some(card) = emu.machine.bus.periphs.sd.as_ref() else {
        return Ok(());
    };
    let blocks = card.store.stored_blocks();
    let mut out = Vec::with_capacity(blocks.len() * RECORD);
    for (lba, data) in blocks {
        out.extend_from_slice(&lba.to_le_bytes());
        out.extend_from_slice(&data);
    }
    if let Some(parent) = emu.card_path.parent() {
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let tmp = emu.card_path.with_extension("tmp");
    fs::write(&tmp, out).map_err(|e| e.to_string())?;
    fs::rename(&tmp, &emu.card_path).map_err(|e| e.to_string())?;
    Ok(())
}

fn safe_card_name(name: &str) -> Result<String, String> {
    if name.is_empty()
        || name.len() > 64
        || !name
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-' || c == '_')
        || name.contains("..")
    {
        return Err("card name is not a plain file name".into());
    }
    Ok(name.to_string())
}

fn safe_sd_path(path: &str) -> Result<String, String> {
    let trimmed = path.trim().trim_matches('/');
    if trimmed.is_empty() || trimmed.len() > 180 {
        return Err("empty or too long card path".into());
    }
    if trimmed.contains("..") || trimmed.contains('\\') || trimmed.contains('\0') {
        return Err("card path is not allowed".into());
    }
    if trimmed.chars().any(|c| c.is_control() || c == ':') {
        return Err("card path has unsupported characters".into());
    }
    Ok(trimmed.to_string())
}

fn boot(tgz: &[u8], files_dir: &Path, card_name: &str) -> Result<Emu, String> {
    let pkg = Package::parse(tgz).map_err(|e| format!("firmware package: {e}"))?;
    if pkg.manifest.target != 7 {
        return Err(format!(
            "package target {} is not Flipper Zero f7",
            pkg.manifest.target
        ));
    }
    let image = dfu::parse(pkg.firmware()).map_err(|e| format!("firmware.dfu: {e}"))?;
    let card_name = safe_card_name(card_name)?;
    let card_path = files_dir.join(&card_name);
    let mut machine = Machine::new();
    let restored = fs::read(&card_path).ok().filter(|b| !b.is_empty());
    let card = match restored.as_deref() {
        Some(records) => restore_card(records)?,
        None => fresh_card(),
    };
    machine.bus.periphs.insert_sd(card);
    machine
        .load_dfu(&image, pkg.manifest.radio_address)
        .map_err(|e| e.to_string())?;
    if restored.is_none() {
        let entries = pkg.resources().map_err(|e| e.to_string())?;
        let store = &mut machine
            .bus
            .periphs
            .sd
            .as_mut()
            .ok_or("no card")?
            .store;
        install_resources(&entries, store).map_err(|e| e.to_string())?;
    }
    machine.power_on();
    let mut emu = Emu {
        machine,
        card_path,
        files_dir: files_dir.to_path_buf(),
        card_name,
        firmware: tgz.to_vec(),
        loaded: true,
        last_stop: String::new(),
        firmware_info: pkg.manifest.info.clone(),
    };
    let _ = save_card(&emu);
    if let Some(card) = emu.machine.bus.periphs.sd.as_mut() {
        card.store.take_dirty();
    }
    Ok(emu)
}

fn with_volume<T>(emu: &mut Emu, f: impl FnOnce(&mut Volume<'_>) -> Result<T, String>) -> Result<T, String> {
    let store = &mut emu
        .machine
        .bus
        .periphs
        .sd
        .as_mut()
        .ok_or("no card")?
        .store;
    let mut volume = Volume::open(store).map_err(|e| format!("card volume: {e:?}"))?;
    let result = f(&mut volume)?;
    volume.sync();
    Ok(result)
}

fn jstring(env: &mut JNIEnv, text: &str) -> jni::sys::jstring {
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn jerror(env: &mut JNIEnv, result: Result<(), String>) -> jni::sys::jstring {
    match result {
        Ok(()) => std::ptr::null_mut(),
        Err(err) => jstring(env, &err),
    }
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeStart<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    firmware: JByteArray<'local>,
    files_dir: JString<'local>,
    card_name: JString<'local>,
) -> jni::sys::jstring {
    let result = (|| {
        let bytes = env
            .convert_byte_array(&firmware)
            .map_err(|e| format!("firmware bytes: {e}"))?;
        let dir: String = env
            .get_string(&files_dir)
            .map_err(|e| format!("files dir: {e}"))?
            .into();
        let card: String = env
            .get_string(&card_name)
            .map_err(|e| format!("card name: {e}"))?
            .into();
        let emu = boot(&bytes, Path::new(&dir), &card)?;
        *EMU.lock().map_err(|e| e.to_string())? = Some(emu);
        Ok::<(), String>(())
    })();
    jerror(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeReboot<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jstring {
    let result = (|| {
        let (firmware, files_dir, card_name) = {
            let mut guard = EMU.lock().map_err(|e| e.to_string())?;
            let emu = guard.as_mut().ok_or("emulator not started")?;
            save_card(emu)?;
            (
                emu.firmware.clone(),
                emu.files_dir.clone(),
                emu.card_name.clone(),
            )
        };
        let emu = boot(&firmware, &files_dir, &card_name)?;
        *EMU.lock().map_err(|e| e.to_string())? = Some(emu);
        Ok::<(), String>(())
    })();
    jerror(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeRun<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    cycles: jlong,
) -> jint {
    with_emu(|emu| {
        if !emu.loaded {
            return 1;
        }
        match emu.machine.run(cycles.max(0) as u64) {
            RunExit::Budget => 0,
            other => {
                emu.last_stop = format!("{other:?}");
                1
            }
        }
    })
    .unwrap_or(1)
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeFrame<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jbyteArray {
    let frame = with_emu(|emu| emu.machine.display_frame()).unwrap_or_else(|| vec![0; FRAME_LEN]);
    let mut signed = vec![0i8; FRAME_LEN];
    for (dst, src) in signed.iter_mut().zip(frame.iter()) {
        *dst = if *src != 0 { 1 } else { 0 };
    }
    match env.byte_array_from_slice(unsafe {
        std::slice::from_raw_parts(signed.as_ptr() as *const u8, signed.len())
    }) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeButton<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    button: jint,
    pressed: jboolean,
) {
    with_emu(|emu| {
        if let Some(&b) = Button::ALL.get(button as usize) {
            emu.machine.set_button(b, pressed != 0);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeBacklight<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jint {
    with_emu(|emu| emu.machine.lights().white as jint).unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeTakeSenses<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jfloatArray {
    let packed = with_emu(|emu| {
        let mut out = Vec::new();
        for event in emu.machine.take_senses() {
            let (kind, hz, duty) = match event.sense {
                Sense::Speaker(None) => (0.0, 0.0, 0.0),
                Sense::Speaker(Some(tone)) => (1.0, tone.hz, tone.duty),
                Sense::Vibro(false) => (2.0, 0.0, 0.0),
                Sense::Vibro(true) => (3.0, 0.0, 0.0),
            };
            out.push((event.at_ns as f64 / 1e6) as f32);
            out.push(kind);
            out.push(hz);
            out.push(duty);
        }
        out
    })
    .unwrap_or_default();
    let array: JFloatArray = match env.new_float_array(packed.len() as i32) {
        Ok(array) => array,
        Err(_) => return std::ptr::null_mut(),
    };
    if env
        .set_float_array_region(&array, 0, &packed)
        .is_err()
    {
        return std::ptr::null_mut();
    }
    array.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeStatus<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jstring {
    let text = with_emu(|emu| {
        let ms = emu.machine.cpu.cycles / 64_000;
        let log = String::from_utf8_lossy(&emu.machine.bus.periphs.usart[0].tx);
        let version = log
            .lines()
            .find(|l| l.contains("Firmware version:"))
            .map(|l| {
                l.split("Firmware version:")
                    .nth(1)
                    .unwrap_or("")
                    .trim()
                    .to_string()
            })
            .unwrap_or_else(|| emu.firmware_info.clone());
        let startup = if log.contains("Startup complete") {
            "startup complete"
        } else {
            "booting"
        };
        let stop = if emu.last_stop.is_empty() {
            "running".to_string()
        } else {
            emu.last_stop.clone()
        };
        format!(
            "firmware {version} · {startup} · {ms} ms · resets {} · {stop}",
            emu.machine.resets
        )
    })
    .unwrap_or_else(|| "emulator not started".into());
    jstring(&mut env, &text)
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeWriteSdFile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    data: JByteArray<'local>,
) -> jboolean {
    let result = (|| {
        let path: String = env
            .get_string(&path)
            .map_err(|e| format!("path: {e}"))?
            .into();
        let path = safe_sd_path(&path)?;
        let bytes = env
            .convert_byte_array(&data)
            .map_err(|e| format!("file bytes: {e}"))?;
        with_emu(|emu| {
            with_volume(emu, |volume| {
                volume
                    .write_file(&path, &bytes)
                    .map_err(|e| format!("write {path}: {e:?}"))
            })?;
            save_card(emu)
        })
        .unwrap_or(Err("emulator not started".into()))
    })();
    if result.is_ok() { 1 } else { 0 }
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeRemoveSdFile<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jboolean {
    let result = (|| {
        let path: String = env
            .get_string(&path)
            .map_err(|e| format!("path: {e}"))?
            .into();
        let path = safe_sd_path(&path)?;
        with_emu(|emu| {
            let removed = with_volume(emu, |volume| match volume.lookup(&path) {
                Ok(None) => Ok(()),
                Ok(Some(_)) => volume
                    .remove(&path)
                    .map_err(|e| format!("remove {path}: {e:?}")),
                Err(e) => Err(format!("lookup {path}: {e:?}")),
            });
            removed?;
            save_card(emu)
        })
        .unwrap_or(Err("emulator not started".into()))
    })();
    if result.is_ok() { 1 } else { 0 }
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeFileExists<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jboolean {
    let exists = (|| {
        let path: String = env
            .get_string(&path)
            .map_err(|e| format!("path: {e}"))?
            .into();
        let path = safe_sd_path(&path)?;
        with_emu(|emu| {
            with_volume(emu, |volume| {
                volume
                    .lookup(&path)
                    .map(|entry| entry.is_some())
                    .map_err(|e| format!("lookup {path}: {e:?}"))
            })
        })
        .unwrap_or(Ok(false))
    })();
    if exists.unwrap_or(false) { 1 } else { 0 }
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeSave<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jstring {
    let result = with_emu(|emu| save_card(emu)).unwrap_or(Ok(()));
    jerror(&mut env, result)
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeNfcPresent<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    uid: JByteArray<'local>,
    atqa0: jint,
    atqa1: jint,
    sak: jint,
    memory: JByteArray<'local>,
) {
    let uid = env.convert_byte_array(&uid).unwrap_or_default();
    let memory = env.convert_byte_array(&memory).unwrap_or_default();
    with_emu(|emu| {
        emu.machine.nfc_present(
            &uid,
            [atqa0 as u8, atqa1 as u8],
            sak as u8,
            &memory,
        );
    });
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeNfcRemove<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    with_emu(|emu| emu.machine.nfc_remove());
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeBleTakeOps<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jbyteArray {
    let ops = with_emu(|emu| emu.machine.ble_take_host_ops()).unwrap_or_default();
    let mut out = Vec::new();
    for op in ops {
        match op {
            dryflash_core::bus::cpu2::BleHostOp::Advertise { name } => {
                let bytes = name.as_bytes();
                out.push(1);
                out.push(bytes.len().min(255) as u8);
                out.extend_from_slice(&bytes[..bytes.len().min(255)]);
            }
            dryflash_core::bus::cpu2::BleHostOp::AdvertiseStop => out.push(2),
            dryflash_core::bus::cpu2::BleHostOp::Notify {
                handle,
                indicate,
                data,
            } => {
                out.push(3);
                out.extend_from_slice(&handle.to_le_bytes());
                out.push(indicate as u8);
                out.extend_from_slice(&(data.len() as u16).to_le_bytes());
                out.extend_from_slice(&data);
            }
            dryflash_core::bus::cpu2::BleHostOp::Scan { enable } => {
                out.push(4);
                out.push(enable as u8);
            }
            dryflash_core::bus::cpu2::BleHostOp::Disconnect => out.push(5),
        }
    }
    env.byte_array_from_slice(&out)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeBleGatt<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jbyteArray {
    let table = with_emu(|emu| emu.machine.ble_gatt_export()).unwrap_or_default();
    env.byte_array_from_slice(&table)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeBleRead<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jint,
) -> jni::sys::jbyteArray {
    let value = with_emu(|emu| emu.machine.ble_char_value(handle as u16)).unwrap_or_default();
    env.byte_array_from_slice(&value)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeBleConnected<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    addr: JByteArray<'local>,
) {
    let bytes = env.convert_byte_array(&addr).unwrap_or_default();
    let mut peer = [0u8; 6];
    for (dst, src) in peer.iter_mut().zip(bytes.iter()) {
        *dst = *src;
    }
    with_emu(|emu| emu.machine.ble_host_connected(peer));
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeBleDisconnected<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    with_emu(|emu| emu.machine.ble_host_disconnected());
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeBlePaired<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    with_emu(|emu| emu.machine.ble_host_paired());
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeBleWrite<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jint,
    data: JByteArray<'local>,
) {
    let bytes = env.convert_byte_array(&data).unwrap_or_default();
    with_emu(|emu| emu.machine.ble_host_write(handle as u16, &bytes));
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeLpuartTakeTx<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jbyteArray {
    let bytes = with_emu(|emu| emu.machine.lpuart_take_tx()).unwrap_or_default();
    env.byte_array_from_slice(&bytes)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeLpuartPushRx<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    data: JByteArray<'local>,
) {
    let bytes = env.convert_byte_array(&data).unwrap_or_default();
    with_emu(|emu| emu.machine.lpuart_push_rx(&bytes));
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeUsartPushRx<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    data: JByteArray<'local>,
) {
    let bytes = env.convert_byte_array(&data).unwrap_or_default();
    with_emu(|emu| emu.machine.usart_push_rx(&bytes));
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeTakeIr<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jbyteArray {
    let packed = with_emu(|emu| {
        let signals = emu.machine.take_ir();
        let mut out = Vec::new();
        out.extend_from_slice(&(signals.len() as u16).to_le_bytes());
        for signal in signals {
            let hz = signal.hz.round().clamp(0.0, u32::MAX as f32) as u32;
            out.extend_from_slice(&hz.to_le_bytes());
            let n = signal.timings_us.len().min(u16::MAX as usize);
            out.extend_from_slice(&(n as u16).to_le_bytes());
            for timing in signal.timings_us.into_iter().take(n) {
                out.extend_from_slice(&timing.to_le_bytes());
            }
        }
        out
    })
    .unwrap_or_else(|| 0u16.to_le_bytes().to_vec());
    env.byte_array_from_slice(&packed)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeNfcTakeWrites<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jbyteArray {
    let packed = with_emu(|emu| {
        let writes = emu.machine.nfc_take_writes();
        let mut out = Vec::with_capacity(1 + writes.len() * 5);
        out.push(writes.len().min(255) as u8);
        for (page, data) in writes.into_iter().take(255) {
            out.push(page);
            out.extend_from_slice(&data);
        }
        out
    })
    .unwrap_or_else(|| vec![0]);
    env.byte_array_from_slice(&packed)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeSetClock<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    year: jint,
    month: jint,
    day: jint,
    hour: jint,
    minute: jint,
    second: jint,
) {
    with_emu(|emu| {
        emu.machine.set_clock(
            year.max(0) as u32,
            month.max(0) as u32,
            day.max(0) as u32,
            hour.max(0) as u32,
            minute.max(0) as u32,
            second.max(0) as u32,
        );
    });
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeSetBattery<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    percent: jint,
    charging: jboolean,
) {
    with_emu(|emu| {
        emu.machine
            .set_battery(percent.clamp(0, 100) as u8, charging != 0);
    });
}

#[no_mangle]
pub extern "system" fn Java_sc_flipper_Emu_nativeStop<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    if let Ok(mut guard) = EMU.lock() {
        if let Some(emu) = guard.as_mut() {
            let _ = save_card(emu);
        }
        *guard = None;
    }
}
