// SPDX-License-Identifier: GPL-3.0-or-later
//! CPU2 behavioural model: a wireless stack the firmware can start, plus the FUS commands
//! that report it (mbox_def.h, shci.h, tl.h, firmware 1.5.1 ble_glue and gap).
//!
//! CPU2 itself is not executed. The model publishes stack version 1.17.0 BLE Full, answers
//! SHCI and the HCI/ACI commands Flipper's GAP and GATT startup use, and queues radio
//! actions for the host. The Android host performs those actions with the phone Bluetooth
//! adapter and feeds connection and GATT writes back as stack events.

use super::SystemBus;
use super::map::{SRAM1_BASE, SRAM1_SIZE, SRAM2A_BASE, SRAM2A_SIZE, SRAM2B_BASE, SRAM2B_SIZE};

/// PWR_CR4.C2BOOT (SVD: PWR.CR4 bit 15).
pub const PWR_CR4: u32 = 0x5800_040C;
const C2BOOT: u32 = 1 << 15;
const FLASH_IPCCBR: u32 = 0x5800_403C;

const CH_BLE_CMD: u32 = 0;
const CH_SYSTEM: u32 = 1;
const CH_MM_RELEASE: u32 = 3;
const CH_ACL: u32 = 5;

const TL_BLEEVT_PKT_TYPE: u8 = 0x04;
const TL_SYSRSP_PKT_TYPE: u8 = 0x11;
const TL_SYSEVT_PKT_TYPE: u8 = 0x12;
const TL_BLEEVT_CC_OPCODE: u8 = 0x0E;
const TL_BLEEVT_CS_OPCODE: u8 = 0x0F;
const SHCI_EVTCODE: u8 = 0xFF;
const SHCI_SUB_EVT_CODE_READY: u16 = 0x9200;
/// `WIRELESS_FW_RUNNING` (shci.h).
const WIRELESS_FW_RUNNING: u8 = 0x00;
const SHCI_OPCODE_C2_FUS_GET_STATE: u16 = (0x3F << 10) + 0x52;
const SHCI_OPCODE_C2_BLE_INIT: u16 = (0x3F << 10) + 0x66;
const SHCI_OPCODE_C2_SET_FLASH_ACTIVITY_CONTROL: u16 = (0x3F << 10) + 0x73;
const SHCI_OPCODE_C2_CONFIG: u16 = (0x3F << 10) + 0x75;
const FUS_STATE_VALUE_IDLE: u8 = 0x00;

/// BLE Full 1.17.0, release build. Firmware requires major >= 1 and minor >= 12.
const STACK_VERSION: u32 = (1 << 24) | (17 << 16) | 1;
const STACK_TYPE_BLE_FULL: u32 = 0x01;
const FUS_VERSION: u32 = 0x0102_0000;

/// Host actions produced by firmware BLE commands.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum BleHostOp {
    Advertise { name: String },
    AdvertiseStop,
    Notify { handle: u16, indicate: bool, data: Vec<u8> },
    Scan { enable: bool },
    Disconnect,
}

#[derive(Clone, Debug)]
struct GattChar {
    service: u16,
    decl: u16,
    value: u16,
    uuid: Vec<u8>,
    props: u8,
    data: Vec<u8>,
}

#[derive(Clone, Debug, Default)]
pub struct Cpu2 {
    booted: bool,
    spare_in_use: bool,
    seen: Vec<u16>,
    next_handle: u16,
    chars: Vec<GattChar>,
    services: Vec<(u16, Vec<u8>)>,
    adv_name: String,
    connected: bool,
    conn_handle: u16,
    peer: [u8; 6],
    host_ops: Vec<BleHostOp>,
    pending_events: Vec<Vec<u8>>,
    gatt_dirty: bool,
    /// After SHCI reinit, wait for the next C2BOOT write before posting ready.
    await_enable: bool,
    /// Virtual time when the phone connection should be reported as paired.
    pair_at: Option<u64>,
    paired: bool,
}

impl Cpu2 {
    pub fn reset(&mut self) {
        *self = Cpu2::default();
    }

    pub fn take_host_ops(&mut self) -> Vec<BleHostOp> {
        std::mem::take(&mut self.host_ops)
    }

    pub fn gatt_export(&self) -> Vec<u8> {
        // Version 2: services, then characteristics. UUID bytes stay little-endian.
        let mut out = Vec::new();
        out.push(2);
        out.push(self.services.len().min(255) as u8);
        for (handle, uuid) in self.services.iter().take(255) {
            out.extend_from_slice(&handle.to_le_bytes());
            out.push(uuid.len() as u8);
            out.extend_from_slice(uuid);
        }
        out.push(self.chars.len().min(255) as u8);
        for ch in self.chars.iter().take(255) {
            out.extend_from_slice(&ch.service.to_le_bytes());
            out.extend_from_slice(&ch.value.to_le_bytes());
            out.push(ch.props);
            out.push(ch.uuid.len() as u8);
            out.extend_from_slice(&ch.uuid);
        }
        out
    }

    pub fn char_value(&self, handle: u16) -> Vec<u8> {
        self.chars
            .iter()
            .find(|ch| ch.value == handle || ch.decl == handle)
            .map(|ch| ch.data.clone())
            .unwrap_or_default()
    }

    pub fn gatt_dirty(&mut self) -> bool {
        std::mem::take(&mut self.gatt_dirty)
    }

    pub fn booted_now(&self) -> bool {
        self.booted
    }
}

impl SystemBus {
    fn ram_slice(&mut self, addr: u32, len: u32) -> Option<&mut [u8]> {
        let regions: [(u32, u32, &mut Vec<u8>); 3] = [
            (SRAM1_BASE, SRAM1_SIZE, &mut self.sram1),
            (SRAM2A_BASE, SRAM2A_SIZE, &mut self.sram2a),
            (SRAM2B_BASE, SRAM2B_SIZE, &mut self.sram2b),
        ];
        for (base, size, mem) in regions {
            let off = addr.wrapping_sub(base);
            if off < size && off + len <= size {
                return Some(&mut mem[off as usize..(off + len) as usize]);
            }
        }
        None
    }

    fn ram_r32(&mut self, addr: u32) -> Option<u32> {
        self.ram_slice(addr, 4)
            .map(|s| u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
    }

    fn ram_bytes(&mut self, addr: u32, len: u32) -> Option<Vec<u8>> {
        self.ram_slice(addr, len).map(|s| s.to_vec())
    }

    pub(super) fn ram_write(&mut self, addr: u32, bytes: &[u8]) -> bool {
        match self.ram_slice(addr, bytes.len() as u32) {
            Some(s) => {
                s.copy_from_slice(bytes);
                true
            }
            None => false,
        }
    }

    fn cpu2_event(&mut self, what: String) {
        let now = self.now;
        self.digest.event(now, format!("CPU2 (BLE stack): {what}"));
    }

    fn ref_table(&mut self) -> u32 {
        let ipccdba = self.periphs.peek(FLASH_IPCCBR).unwrap_or(0) & 0x3FFF;
        SRAM2A_BASE + (ipccdba << 2)
    }

    pub(super) fn cpu2_service(&mut self) {
        let boot = self.periphs.peek(PWR_CR4).unwrap_or(0) & C2BOOT != 0;
        if !boot {
            // furi_hal_bt_reinit drops C2BOOT and starts Core2 again.
            if self.cpu2.booted {
                let await_enable = self.cpu2.await_enable;
                self.cpu2.reset();
                self.cpu2.await_enable = await_enable;
            }
            return;
        }
        if !self.cpu2.booted {
            self.cpu2.await_enable = false;
            self.cpu2_boot();
            return;
        }
        let occupied = self.periphs.ipcc.cpu1_to_cpu2_occupied();
        if occupied & (1 << CH_SYSTEM) != 0 {
            self.cpu2_system_command();
        }
        if occupied & (1 << CH_MM_RELEASE) != 0 {
            self.cpu2_release_buffers();
        }
        if occupied & (1 << CH_BLE_CMD) != 0 {
            self.cpu2_ble_command();
        }
        if occupied & (1 << CH_ACL) != 0 {
            self.periphs.ipcc.cpu2_clear(CH_ACL);
        }
        self.cpu2_flush_events();
        self.periphs.refresh_irqs();
    }

    /// Posts events the host queued while the firmware was not touching IPCC.
    pub(super) fn cpu2_poll(&mut self) {
        let boot = self.periphs.peek(PWR_CR4).unwrap_or(0) & C2BOOT != 0;
        if boot && !self.cpu2.booted && !self.cpu2.await_enable {
            self.cpu2_boot();
        }
        if self.cpu2.booted && !self.cpu2.pending_events.is_empty() {
            self.cpu2_flush_events();
            self.periphs.refresh_irqs();
        }
        if let Some(at) = self.cpu2.pair_at {
            if self.now >= at {
                self.cpu2.pair_at = None;
                self.ble_host_paired();
            }
        }
    }

    fn cpu2_boot(&mut self) {
        self.cpu2.booted = true;
        self.cpu2.next_handle = 1;
        let rt = self.ref_table();
        let (Some(dev_info), Some(_sys_table), Some(_mm_table)) =
            (self.ram_r32(rt), self.ram_r32(rt + 12), self.ram_r32(rt + 16))
        else {
            self.cpu2_event(format!("C2BOOT with reference table at 0x{rt:08X} outside RAM"));
            return;
        };
        // MB_DeviceInfoTable_t: SafeBoot, FUS, Wireless. No FUS keyword, so the firmware
        // reads the wireless stack fields (shci.c SHCI_GetWirelessFwInfo).
        let mut t = Vec::with_capacity(32);
        t.extend_from_slice(&0u32.to_le_bytes());
        t.extend_from_slice(&FUS_VERSION.to_le_bytes());
        t.extend_from_slice(&0u32.to_le_bytes());
        t.extend_from_slice(&0u32.to_le_bytes());
        t.extend_from_slice(&STACK_VERSION.to_le_bytes());
        t.extend_from_slice(&0u32.to_le_bytes());
        t.extend_from_slice(&STACK_TYPE_BLE_FULL.to_le_bytes());
        t.extend_from_slice(&0u32.to_le_bytes());
        if !self.ram_write(dev_info, &t) {
            self.cpu2_event(format!("device info table at 0x{dev_info:08X} outside RAM"));
        }
        self.cpu2_ready();
        self.cpu2_event("booted, BLE Full 1.17.0 running; ready event posted".into());
    }

    /// Posts `SHCI_SUB_EVT_CODE_READY` with the wireless stack running.
    pub(super) fn cpu2_ready(&mut self) {
        let rt = self.ref_table();
        let (Some(sys_table), Some(mm_table)) = (self.ram_r32(rt + 12), self.ram_r32(rt + 16)) else {
            return;
        };
        let (Some(spare), Some(queue)) = (self.ram_r32(mm_table + 4), self.ram_r32(sys_table + 4)) else {
            return;
        };
        let sub = SHCI_SUB_EVT_CODE_READY.to_le_bytes();
        let evt = [TL_SYSEVT_PKT_TYPE, SHCI_EVTCODE, 3, sub[0], sub[1], WIRELESS_FW_RUNNING];
        self.ram_write(spare + 8, &evt);
        self.list_insert_tail(queue, spare);
        self.cpu2.spare_in_use = true;
        self.periphs.ipcc.cpu2_set(CH_SYSTEM);
        self.periphs.refresh_irqs();
    }

    fn list_insert_tail(&mut self, head: u32, node: u32) {
        let Some(last) = self.ram_r32(head + 4) else { return };
        self.ram_write(node, &head.to_le_bytes());
        self.ram_write(node + 4, &last.to_le_bytes());
        self.ram_write(head + 4, &node.to_le_bytes());
        self.ram_write(last, &node.to_le_bytes());
    }

    fn list_remove_head(&mut self, head: u32) -> Option<u32> {
        let first = self.ram_r32(head)?;
        if first == 0 || first == head {
            return None;
        }
        let next = self.ram_r32(first)?;
        self.ram_write(head, &next.to_le_bytes());
        self.ram_write(next + 4, &head.to_le_bytes());
        Some(first)
    }

    fn cpu2_system_command(&mut self) {
        let rt = self.ref_table();
        let Some(buf) = self.ram_r32(rt + 12).and_then(|st| self.ram_r32(st)) else {
            return;
        };
        let Some(hdr) = self.ram_bytes(buf + 8, 4) else {
            return;
        };
        let opcode = u16::from_le_bytes([hdr[1], hdr[2]]);
        let ret: &[u8] = match opcode {
            SHCI_OPCODE_C2_FUS_GET_STATE => &[FUS_STATE_VALUE_IDLE, 0],
            SHCI_OPCODE_C2_BLE_INIT
            | SHCI_OPCODE_C2_SET_FLASH_ACTIVITY_CONTROL
            | SHCI_OPCODE_C2_CONFIG
            | 0xFC6F => &[0], // SHCI_C2_Reinit
            _ => &[0],
        };
        if !self.cpu2.seen.contains(&opcode) {
            self.cpu2.seen.push(opcode);
            self.cpu2_event(format!("SHCI 0x{opcode:04X} → status 0x{:02X}", ret[0]));
        }
        let op = opcode.to_le_bytes();
        let mut rsp = vec![
            TL_SYSRSP_PKT_TYPE,
            TL_BLEEVT_CC_OPCODE,
            3 + ret.len() as u8,
            1,
            op[0],
            op[1],
        ];
        rsp.extend_from_slice(ret);
        self.ram_write(buf, &rsp);
        self.periphs.ipcc.cpu2_clear(CH_SYSTEM);
        // SHCI_C2_Reinit restarts Core2 and the firmware waits for another ready event.
        if opcode == 0xFC6F {
            // The next TL_Enable posts a fresh ready event. Booting here would deliver
            // that event to the callback that reinit is about to tear down.
            self.cpu2.reset();
            self.cpu2.await_enable = true;
        }
    }

    fn cpu2_release_buffers(&mut self) {
        // CPU1 has already moved finished event buffers onto the free queue. Leave them
        // there so the next BLE event can reuse them.
        self.cpu2.spare_in_use = false;
        self.periphs.ipcc.cpu2_clear(CH_MM_RELEASE);
    }

    fn cpu2_ble_command(&mut self) {
        let rt = self.ref_table();
        let Some(buf) = self.ram_r32(rt + 4).and_then(|ble| self.ram_r32(ble)) else {
            self.periphs.ipcc.cpu2_clear(CH_BLE_CMD);
            return;
        };
        let Some(hdr) = self.ram_bytes(buf + 8, 4) else {
            self.periphs.ipcc.cpu2_clear(CH_BLE_CMD);
            return;
        };
        let opcode = u16::from_le_bytes([hdr[1], hdr[2]]);
        let plen = hdr[3] as u32;
        let payload = self.ram_bytes(buf + 12, plen).unwrap_or_default();
        self.cpu2_event(format!("BLE cmd 0x{opcode:04X} len {plen}"));
        let (status_event, ret) = self.ble_handle(opcode, &payload);
        if status_event {
            self.ble_post_status(opcode, ret.first().copied().unwrap_or(0));
        } else {
            self.ble_post_complete(opcode, &ret);
        }
        self.periphs.ipcc.cpu2_clear(CH_BLE_CMD);
        self.cpu2_flush_events();
    }

    fn ble_handle(&mut self, opcode: u16, payload: &[u8]) -> (bool, Vec<u8>) {
        let ogf = opcode >> 10;
        let ocf = opcode & 0x3FF;
        let mut status_event = false;
        let ret = match (ogf, ocf) {
            (0x03, 0x003) => vec![0], // hci_reset
            (0x08, 0x009) => vec![0], // scan response
            (0x08, 0x00C) => {
                let enable = payload.first().copied().unwrap_or(0) != 0;
                self.cpu2.host_ops.push(BleHostOp::Scan { enable });
                vec![0]
            }
            (0x08, 0x030) => {
                // hci_le_read_phy: status, handle, tx, rx
                let mut r = vec![0];
                r.extend_from_slice(&self.cpu2.conn_handle.to_le_bytes());
                r.extend_from_slice(&[1, 1]);
                r
            }
            (0x08, 0x031) => vec![0],
            (0x3F, 0x00C) | (0x3F, 0x00F) | (0x3F, 0x085) | (0x3F, 0x086) | (0x3F, 0x092)
            | (0x3F, 0x094) | (0x3F, 0x101) | (0x3F, 0x10A) => vec![0],
            (0x3F, 0x08A) => self.gap_init(),
            (0x3F, 0x083) => {
                self.cpu2.adv_name = adv_name(payload);
                let name = self.cpu2.adv_name.clone();
                self.cpu2.host_ops.push(BleHostOp::Advertise { name });
                vec![0]
            }
            (0x3F, 0x081) => {
                self.cpu2.host_ops.push(BleHostOp::AdvertiseStop);
                vec![0]
            }
            (0x3F, 0x102) => self.gatt_add_service(payload),
            (0x3F, 0x104) => self.gatt_add_char(payload),
            (0x3F, 0x105) => self.gatt_add_desc(),
            (0x3F, 0x106) => {
                self.gatt_update(payload, false);
                vec![0]
            }
            (0x3F, 0x12C) => {
                self.gatt_update_ext(payload);
                vec![0]
            }
            (0x3F, 0x08D) => {
                // Command status only. Pairing finishes when the phone completes it.
                status_event = true;
                vec![0]
            }
            (0x3F, 0x093) => {
                status_event = true;
                self.queue_disconnect(0x16);
                self.cpu2.host_ops.push(BleHostOp::Disconnect);
                vec![0]
            }
            (0x01, 0x006) => {
                status_event = true;
                self.queue_disconnect(0x16);
                self.cpu2.host_ops.push(BleHostOp::Disconnect);
                vec![0]
            }
            (0x3F, ocf) if matches!(ocf, 0x082 | 0x096 | 0x097 | 0x09C | 0x09E | 0x0A2) => {
                status_event = true;
                vec![0]
            }
            (0x08, ocf) if matches!(ocf, 0x00D | 0x013 | 0x032) => {
                status_event = true;
                vec![0]
            }
            _ => {
                // Unknown commands still complete, so firmware startup does not stall.
                let mut r = vec![0];
                r.resize(16, 0);
                r
            }
        };
        (status_event, ret)
    }

    fn gap_init(&mut self) -> Vec<u8> {
        let svc = self.alloc_handles(1);
        let name = self.alloc_handles(3);
        let appearance = self.alloc_handles(3);
        let mut r = vec![0];
        r.extend_from_slice(&svc.to_le_bytes());
        r.extend_from_slice(&name.to_le_bytes());
        r.extend_from_slice(&appearance.to_le_bytes());
        r
    }

    fn gatt_add_service(&mut self, payload: &[u8]) -> Vec<u8> {
        let uuid_type = payload.first().copied().unwrap_or(1);
        let uuid_len = if uuid_type == 2 { 16 } else { 2 };
        let uuid = payload.get(1..1 + uuid_len).unwrap_or(&[]).to_vec();
        let handle = self.alloc_handles(1);
        self.cpu2.services.push((handle, uuid));
        self.cpu2.gatt_dirty = true;
        let mut r = vec![0];
        r.extend_from_slice(&handle.to_le_bytes());
        r
    }

    fn gatt_add_char(&mut self, payload: &[u8]) -> Vec<u8> {
        let service = u16_at(payload, 0);
        let uuid_type = payload.get(2).copied().unwrap_or(1);
        let uuid_len = if uuid_type == 2 { 16 } else { 2 };
        let uuid = payload.get(3..3 + uuid_len).unwrap_or(&[]).to_vec();
        let props = payload.get(3 + uuid_len + 2).copied().unwrap_or(0);
        let decl = self.alloc_handles(3);
        self.cpu2.chars.push(GattChar {
            service,
            decl,
            value: decl + 1,
            uuid,
            props,
            data: Vec::new(),
        });
        self.cpu2.gatt_dirty = true;
        let mut r = vec![0];
        r.extend_from_slice(&decl.to_le_bytes());
        r
    }

    fn gatt_add_desc(&mut self) -> Vec<u8> {
        let handle = self.alloc_handles(1);
        let mut r = vec![0];
        r.extend_from_slice(&handle.to_le_bytes());
        r
    }

    fn gatt_update(&mut self, payload: &[u8], _ext: bool) {
        let handle = u16_at(payload, 2);
        let len = payload.get(5).copied().unwrap_or(0) as usize;
        let data = payload.get(6..6 + len).unwrap_or(&[]).to_vec();
        self.store_and_notify(handle, data, true);
    }

    fn gatt_update_ext(&mut self, payload: &[u8]) {
        // Conn, Service, Char, Update_Type, Char_Length, Value_Offset, Value_Length, Value
        let handle = u16_at(payload, 4);
        let update = payload.get(6).copied().unwrap_or(0);
        let len = payload.get(11).copied().unwrap_or(0) as usize;
        let data = payload.get(12..12 + len).unwrap_or(&[]).to_vec();
        let indicate = update & 0x02 != 0 || update == 0x02;
        self.store_and_notify(handle, data, indicate || update != 0);
        if indicate {
            self.queue_server_confirmation();
        }
    }

    fn store_and_notify(&mut self, handle: u16, data: Vec<u8>, notify: bool) {
        if let Some(ch) = self.cpu2.chars.iter_mut().find(|c| c.decl == handle || c.value == handle) {
            ch.data = data.clone();
            let value = ch.value;
            let indicate = ch.props & 0x20 != 0;
            if notify && self.cpu2.connected {
                self.cpu2.host_ops.push(BleHostOp::Notify {
                    handle: value,
                    indicate,
                    data,
                });
            }
        }
    }

    fn alloc_handles(&mut self, n: u16) -> u16 {
        let h = self.cpu2.next_handle.max(1);
        self.cpu2.next_handle = h + n;
        h
    }

    fn ble_post_complete(&mut self, opcode: u16, ret: &[u8]) {
        let op = opcode.to_le_bytes();
        let mut payload = vec![1, op[0], op[1]];
        payload.extend_from_slice(ret);
        self.queue_hci_event(TL_BLEEVT_CC_OPCODE, &payload);
    }

    fn ble_post_status(&mut self, opcode: u16, status: u8) {
        let op = opcode.to_le_bytes();
        self.queue_hci_event(TL_BLEEVT_CS_OPCODE, &[status, 1, op[0], op[1]]);
    }

    fn queue_hci_event(&mut self, evtcode: u8, payload: &[u8]) {
        let mut evt = vec![TL_BLEEVT_PKT_TYPE, evtcode, payload.len() as u8];
        evt.extend_from_slice(payload);
        self.cpu2.pending_events.push(evt);
    }

    fn queue_pairing_complete(&mut self) {
        // ACI_GAP_PAIRING_COMPLETE_EVENT: handle, status, reason.
        let mut data = self.cpu2.conn_handle.to_le_bytes().to_vec();
        data.push(0); // SMP_PAIRING_STATUS_SUCCESS
        data.push(0); // reason is unused on success
        self.queue_vendor(0x0401, &data);
    }

    fn queue_server_confirmation(&mut self) {
        let data = self.cpu2.conn_handle.to_le_bytes();
        self.queue_vendor(0x0C17, &data);
    }

    fn queue_vendor(&mut self, ecode: u16, data: &[u8]) {
        let mut payload = ecode.to_le_bytes().to_vec();
        payload.extend_from_slice(data);
        self.queue_hci_event(0xFF, &payload);
    }

    fn queue_disconnect(&mut self, reason: u8) {
        if !self.cpu2.connected {
            return;
        }
        self.cpu2.connected = false;
        let mut payload = vec![0];
        payload.extend_from_slice(&self.cpu2.conn_handle.to_le_bytes());
        payload.push(reason);
        self.queue_hci_event(0x05, &payload);
    }

    fn cpu2_flush_events(&mut self) {
        while let Some(evt) = self.cpu2.pending_events.first().cloned() {
            if !self.ble_post_raw(&evt) {
                break;
            }
            self.cpu2.pending_events.remove(0);
        }
    }

    fn ble_post_raw(&mut self, evt: &[u8]) -> bool {
        let rt = self.ref_table();
        let Some(mm) = self.ram_r32(rt + 16) else { return false };
        let Some(ble) = self.ram_r32(rt + 4) else { return false };
        let Some(queue) = self.ram_r32(ble + 8) else { return false };
        let Some(free_q) = self.ram_r32(mm + 16) else { return false };
        let buf = if let Some(node) = self.list_remove_head(free_q) {
            node
        } else if let Some(spare) = self.ram_r32(mm) {
            spare
        } else {
            return false;
        };
        if !self.ram_write(buf + 8, evt) {
            return false;
        }
        self.list_insert_tail(queue, buf);
        self.periphs.ipcc.cpu2_set(CH_BLE_CMD);
        true
    }

    /// A central connected through the phone Bluetooth adapter.
    pub fn ble_host_connected(&mut self, peer: [u8; 6]) {
        self.cpu2.connected = true;
        self.cpu2.conn_handle = 1;
        self.cpu2.peer = peer;
        self.cpu2.paired = false;
        // Firmware must see the connection and send its security request before
        // the pairing-complete event. 800 ms of virtual time matched the host test.
        self.cpu2.pair_at = Some(self.now.saturating_add(800 * 64_000));
        let mut meta = vec![0x01, 0x00]; // subevent, status
        meta.extend_from_slice(&1u16.to_le_bytes());
        meta.push(0x01); // peripheral
        meta.push(0x00); // public
        meta.extend_from_slice(&peer);
        meta.extend_from_slice(&0x0018u16.to_le_bytes());
        meta.extend_from_slice(&0u16.to_le_bytes());
        meta.extend_from_slice(&0x01F4u16.to_le_bytes());
        meta.push(0x00);
        self.queue_hci_event(0x3E, &meta);
        self.cpu2_flush_events();
        self.periphs.refresh_irqs();
    }

    pub fn ble_host_disconnected(&mut self) {
        self.cpu2.pair_at = None;
        self.cpu2.paired = false;
        self.queue_disconnect(0x13);
        self.cpu2_flush_events();
        self.periphs.refresh_irqs();
    }

    /// The phone Bluetooth stack finished pairing for the current connection.
    /// Firmware GAP waits for this event before it treats the link as connected.
    pub fn ble_host_paired(&mut self) {
        if !self.cpu2.connected || self.cpu2.paired {
            return;
        }
        self.cpu2.paired = true;
        self.cpu2.pair_at = None;
        self.queue_pairing_complete();
        self.cpu2_flush_events();
        self.periphs.refresh_irqs();
    }

    /// Client wrote a characteristic value on the phone GATT server.
    pub fn ble_host_write(&mut self, value_handle: u16, data: &[u8]) {
        let mut payload = self.cpu2.conn_handle.to_le_bytes().to_vec();
        payload.extend_from_slice(&value_handle.to_le_bytes());
        payload.extend_from_slice(&0u16.to_le_bytes());
        payload.extend_from_slice(&(data.len() as u16).to_le_bytes());
        payload.extend_from_slice(data);
        self.queue_vendor(0x0C01, &payload);
        self.cpu2_flush_events();
        self.periphs.refresh_irqs();
    }

    pub fn ble_take_host_ops(&mut self) -> Vec<BleHostOp> {
        self.cpu2.take_host_ops()
    }

    pub fn ble_gatt_export(&mut self) -> Vec<u8> {
        self.cpu2.gatt_export()
    }

    pub fn ble_char_value(&mut self, handle: u16) -> Vec<u8> {
        self.cpu2.char_value(handle)
    }
}

fn u16_at(payload: &[u8], off: usize) -> u16 {
    let lo = payload.get(off).copied().unwrap_or(0);
    let hi = payload.get(off + 1).copied().unwrap_or(0);
    u16::from_le_bytes([lo, hi])
}

fn adv_name(payload: &[u8]) -> String {
    // discoverable: type, interval min/max, own addr, filter, name len, name
    let len = payload.get(7).copied().unwrap_or(0) as usize;
    let mut bytes = payload.get(8..8 + len).unwrap_or(&[]);
    // Flipper stores the advertising name with a leading AD type byte.
    if bytes.first().copied().unwrap_or(0x20) < 0x20 {
        bytes = &bytes[1..];
    }
    String::from_utf8_lossy(bytes).trim_matches('\0').to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::cpu::{Bus, Size};

    const IPCC: u32 = 0x5800_0C00;
    const C1SCR: u32 = IPCC + crate::periph::svd::IPCC.offset_of("C1SCR");
    const C1TOC2SR: u32 = IPCC + crate::periph::svd::IPCC.offset_of("C1TO2SR");
    const C2TOC1SR: u32 = IPCC + crate::periph::svd::IPCC.offset_of("C2TOC1SR");

    fn tables(bus: &mut SystemBus) -> (u32, u32, u32, u32, u32) {
        let w = |bus: &mut SystemBus, a: u32, v: u32| bus.write(a, v, Size::Word).unwrap();
        let (rt, dev, sys, mm) = (0x2003_0000, 0x2003_01C4, 0x2003_018C, 0x2003_0170);
        let (queue, free_q, spare, cmd) = (0x2003_0134, 0x2003_014C, 0x2003_02F0, 0x2003_03FC);
        w(bus, rt, dev);
        w(bus, rt + 12, sys);
        w(bus, rt + 16, mm);
        w(bus, sys, cmd);
        w(bus, sys + 4, queue);
        w(bus, mm + 4, spare);
        w(bus, mm + 16, free_q);
        for head in [queue, free_q] {
            w(bus, head, head);
            w(bus, head + 4, head);
        }
        (dev, queue, free_q, spare, cmd)
    }

    #[test]
    fn boots_with_ble_stack_and_answers_system_commands() {
        let mut bus = SystemBus::new();
        let (dev, queue, free_q, spare, cmd) = tables(&mut bus);
        let r = |bus: &mut SystemBus, a: u32| bus.read(a, Size::Word).unwrap();
        bus.write(PWR_CR4, C2BOOT, Size::Word).unwrap();

        assert_eq!(r(&mut bus, dev + 16), STACK_VERSION);
        assert_eq!(r(&mut bus, dev + 24), STACK_TYPE_BLE_FULL);
        assert_eq!((r(&mut bus, queue), r(&mut bus, queue + 4)), (spare, spare));
        assert_eq!(r(&mut bus, C2TOC1SR) & 2, 2);

        bus.write(cmd + 8, 0x00FC_5210, Size::Word).unwrap();
        bus.write(C1SCR, 1 << 17, Size::Word).unwrap();
        assert_eq!(r(&mut bus, C1TOC2SR) & 2, 0);
        let rsp: Vec<u8> = (0..8).map(|i| bus.read(cmd + i, Size::Byte).unwrap() as u8).collect();
        assert_eq!(rsp, [0x11, 0x0E, 5, 1, 0x52, 0xFC, 0x00, 0x00]);

        // BLE_INIT succeeds now that the stack is present.
        bus.write(cmd + 8, 0x00FC_6610, Size::Word).unwrap();
        bus.write(C1SCR, 1 << 17, Size::Word).unwrap();
        assert_eq!(bus.read(cmd + 6, Size::Byte).unwrap(), 0x00);

        bus.write(C1SCR, 1 << 19, Size::Word).unwrap();
        assert_eq!(r(&mut bus, C1TOC2SR) & 8, 0);
        let _ = free_q;
    }

    #[test]
    fn without_c2boot_cpu2_stays_silent() {
        let mut bus = SystemBus::new();
        let (dev, ..) = tables(&mut bus);
        bus.write(C1SCR, 1 << 17, Size::Word).unwrap();
        assert_eq!(bus.read(C1TOC2SR, Size::Word).unwrap() & 2, 2);
        assert_eq!(bus.read(dev, Size::Word).unwrap(), 0);
    }

    #[test]
    fn power_on_presets_legacy_sleep() {
        let mut bus = SystemBus::new();
        bus.reset_peripherals(crate::periph::ResetKind::PowerOn);
        assert_eq!(bus.periphs.rtc.backup(0), 0x10F1);
        assert_eq!(bus.periphs.rtc.backup(1), 0x2000);
    }
}
