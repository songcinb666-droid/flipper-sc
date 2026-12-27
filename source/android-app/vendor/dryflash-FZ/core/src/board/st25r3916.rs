// SPDX-License-Identifier: GPL-3.0-or-later
//! ST ST25R3916 NFC front end on SPI1 (CS = PE4, IRQ = PA2; targets/f7/furi_hal, firmware 1.5.1).
//! Framing and registers follow lib/drivers/st25r3916_reg.c and st25r3916_reg.h.
//!
//! The chip answers the firmware's ISO14443A poller. A tag is not invented by the chip: the host
//! presents UID, ATQA, SAK and optional Type 2 memory read from a real tag through the phone NFC
//! reader. With no tag in the field, transmit ends and the no-response timer expires.

const FIFO_LOAD: u8 = 0x80;
const FIFO_READ: u8 = 0x9F;
const CMD_SET_DEFAULT: u8 = 0xC1;
const CMD_STOP: u8 = 0xC2;
const CMD_TX_CRC: u8 = 0xC4;
const CMD_TX_NOCRC: u8 = 0xC5;
const CMD_REQA: u8 = 0xC6;
const CMD_WUPA: u8 = 0xC7;
const CMD_CLEAR_FIFO: u8 = 0xDB;
const CMD_MEASURE_AMPLITUDE: u8 = 0xD3;
const CMD_ADJUST_REGULATORS: u8 = 0xD6;
const CMD_MEASURE_VDD: u8 = 0xDF;
const CMD_SPACE_B_ACCESS: u8 = 0xFB;
const CMD_TEST_ACCESS: u8 = 0xFC;

const OP_CONTROL: usize = 0x02;
const OP_CONTROL_EN: u8 = 1 << 7;
const AUX: usize = 0x0A;
const AUX_NO_CRC_RX: u8 = 1 << 7;
const IRQ_MASK_MAIN: usize = 0x16;
const IRQ_MAIN: usize = 0x1A;
const FIFO_STATUS1: usize = 0x1E;
const FIFO_STATUS2: usize = 0x1F;
const NUM_TX_BYTES1: usize = 0x22;
const NUM_TX_BYTES2: usize = 0x23;
const AD_RESULT: usize = 0x25;
const AMPLITUDE_RESULT: usize = 0x36;
const AUX_DISPLAY: usize = 0x31;
const AUX_DISPLAY_OSC_OK: u8 = 1 << 4;
const IC_IDENTITY: usize = 0x3F;
/// `ic_type_st25r3916` (5 << 3), revision 1 (st25r3916_reg.h).
const IDENTITY: u8 = (5 << 3) | 1;
/// furi_hal_nfc_init takes 23.4 mV per count; this is 3.3 V, the board's supply.
const VDD_COUNTS: u8 = 141;

const IRQ_OSC: u8 = 0x80;
const IRQ_RXS: u8 = 0x20;
const IRQ_RXE: u8 = 0x10;
const IRQ_TXE: u8 = 0x08;
const IRQ_DCT: u8 = 0x80;
const IRQ_NRE: u8 = 0x40;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Frame {
    Command,
    Read(usize),
    Write(usize),
    FifoLoad,
    FifoRead,
    /// Passive-target memory and other FIFO-like ranges the poller does not read back.
    Other,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum TagState {
    Idle,
    Ready,
    Active,
    Halt,
}

/// An ISO14443A tag the host has read from the phone NFC reader.
#[derive(Clone, Debug)]
pub struct Iso14443aTag {
    pub uid: Vec<u8>,
    pub atqa: [u8; 2],
    pub sak: u8,
    pub memory: Vec<u8>,
}

#[derive(Clone, Debug)]
pub struct St25r3916 {
    space_a: [u8; 64],
    space_b: [u8; 64],
    frame: Frame,
    use_b: bool,
    use_test: bool,
    fifo: Vec<u8>,
    fifo_pos: usize,
    /// Valid bits in the last FIFO byte. 0 means the byte is complete.
    fifo_lb: u8,
    irq: [u8; 4],
    tag: Option<Iso14443aTag>,
    tag_state: TagState,
    /// Ultralight WRITE pages waiting for the phone tag, as page plus 4 data bytes.
    writes: Vec<(u8, [u8; 4])>,
    /// Successful tag responses since power-on, so a host test can see the poller got an answer.
    pub responses: u64,
    /// REQA/WUPA commands seen.
    pub shorts: u64,
    /// FIFO transmits seen.
    pub transmits: u64,
    /// Last FIFO transmit length and first bytes, for bring-up.
    pub last_tx: Vec<u8>,
    /// Direct commands seen, for bring-up.
    pub commands: Vec<u8>,
    /// Bytes transferred since power-on, so the machine can tell it was touched.
    pub accesses: u64,
}

impl Default for St25r3916 {
    fn default() -> Self {
        Self::new()
    }
}

impl St25r3916 {
    pub fn new() -> Self {
        let mut chip = St25r3916 {
            space_a: [0; 64],
            space_b: [0; 64],
            frame: Frame::Command,
            use_b: false,
            use_test: false,
            fifo: Vec::new(),
            fifo_pos: 0,
            fifo_lb: 0,
            irq: [0; 4],
            tag: None,
            tag_state: TagState::Idle,
            writes: Vec::new(),
            responses: 0,
            shorts: 0,
            transmits: 0,
            last_tx: Vec::new(),
            commands: Vec::new(),
            accesses: 0,
        };
        chip.mask_all();
        chip
    }

    pub fn reset(&mut self) {
        let tag = self.tag.clone();
        let responses = self.responses;
        let writes = std::mem::take(&mut self.writes);
        *self = Self::new();
        self.tag = tag;
        self.responses = responses;
        self.writes = writes;
        self.deselect();
    }

    /// CS went high.
    pub fn deselect(&mut self) {
        self.frame = Frame::Command;
        self.use_b = false;
        self.use_test = false;
    }

    /// Put a tag in the field. The firmware sees it on the next poll.
    pub fn present(&mut self, tag: Iso14443aTag) {
        self.tag = Some(tag);
        self.tag_state = TagState::Idle;
    }

    /// Take the tag out of the field.
    pub fn remove(&mut self) {
        self.tag = None;
        self.tag_state = TagState::Idle;
    }

    pub fn tag_present(&self) -> bool {
        self.tag.is_some()
    }

    /// IRQ pin PA2 is active high while an unmasked interrupt is pending.
    pub fn irq_asserted(&self) -> bool {
        for i in 0..4 {
            let mask = self.space_a[IRQ_MASK_MAIN + i];
            if self.irq[i] & !mask != 0 {
                return true;
            }
        }
        false
    }

    fn mask_all(&mut self) {
        self.space_a[IRQ_MASK_MAIN..IRQ_MASK_MAIN + 4].fill(0xFF);
    }

    fn read(&mut self, reg: usize) -> u8 {
        if self.use_test {
            return 0;
        }
        if self.use_b {
            return self.space_b[reg];
        }
        match reg {
            IC_IDENTITY => IDENTITY,
            AD_RESULT => VDD_COUNTS,
            AUX_DISPLAY if self.space_a[OP_CONTROL] & OP_CONTROL_EN != 0 => AUX_DISPLAY_OSC_OK,
            IRQ_MAIN..=0x1D => {
                let i = reg - IRQ_MAIN;
                let v = self.irq[i];
                self.irq[i] = 0;
                v
            }
            FIFO_STATUS1 => (self.fifo_left() & 0xFF) as u8,
            FIFO_STATUS2 => {
                ((((self.fifo_left() >> 8) as u8) & 0x03) << 6) | ((self.fifo_lb & 0x07) << 1)
            }
            r => self.space_a[r],
        }
    }

    fn write(&mut self, reg: usize, v: u8) {
        if self.use_test {
        } else if self.use_b {
            self.space_b[reg] = v;
        } else if !(IRQ_MAIN..=FIFO_STATUS2).contains(&reg) {
            let was_on = self.space_a[OP_CONTROL] & OP_CONTROL_EN != 0;
            self.space_a[reg] = v;
            if reg == OP_CONTROL && !was_on && v & OP_CONTROL_EN != 0 {
                self.irq[0] |= IRQ_OSC;
            }
        }
    }

    fn fifo_left(&self) -> usize {
        self.fifo.len().saturating_sub(self.fifo_pos)
    }

    fn clear_fifo(&mut self) {
        self.fifo.clear();
        self.fifo_pos = 0;
        self.fifo_lb = 0;
    }

    /// Pages the firmware wrote with Ultralight WRITE, for the phone tag.
    pub fn take_writes(&mut self) -> Vec<(u8, [u8; 4])> {
        std::mem::take(&mut self.writes)
    }

    fn tx_len(&self) -> usize {
        let hi = self.space_a[NUM_TX_BYTES1] as usize;
        let lo = self.space_a[NUM_TX_BYTES2] as usize;
        let full = (hi << 5) | (lo >> 3);
        let extra = lo & 7;
        if extra == 0 { full } else { full + 1 }
    }

    fn command(&mut self, cmd: u8) {
        match cmd {
            CMD_SPACE_B_ACCESS => self.use_b = true,
            CMD_TEST_ACCESS => self.use_test = true,
            CMD_SET_DEFAULT => {
                let tag = self.tag.clone();
                let responses = self.responses;
                let accesses = self.accesses;
                *self = Self::new();
                self.tag = tag;
                self.responses = responses;
                self.accesses = accesses;
            }
            CMD_STOP => {
                self.clear_fifo();
                self.irq = [0; 4];
            }
            CMD_CLEAR_FIFO => {
                self.clear_fifo();
                self.irq = [0; 4];
            }
            CMD_REQA => self.short_frame(false),
            CMD_WUPA => self.short_frame(true),
            CMD_TX_CRC | CMD_TX_NOCRC => self.transmit(),
            CMD_MEASURE_VDD | CMD_ADJUST_REGULATORS | CMD_MEASURE_AMPLITUDE => {
                if cmd == CMD_MEASURE_AMPLITUDE {
                    self.space_a[AMPLITUDE_RESULT] = 0x40;
                }
                self.irq[1] |= IRQ_DCT;
            }
            0xC0.. => self.irq[1] |= IRQ_DCT,
            _ => {}
        }
    }

    fn short_frame(&mut self, wake: bool) {
        self.shorts += 1;
        self.irq[0] |= IRQ_TXE;
        let answer = self.tag.as_ref().and_then(|tag| {
            let ready = match self.tag_state {
                TagState::Idle | TagState::Ready => true,
                TagState::Halt => wake,
                TagState::Active => wake,
            };
            ready.then_some(tag.atqa)
        });
        match answer {
            Some(atqa) => {
                self.tag_state = TagState::Ready;
                self.deliver(&atqa, false);
            }
            None => self.irq[1] |= IRQ_NRE,
        }
    }

    fn transmit(&mut self) {
        self.irq[0] |= IRQ_TXE;
        let n = self.tx_len().min(self.fifo.len());
        let mut frame = self.fifo[..n].to_vec();
        self.transmits += 1;
        self.last_tx = frame.clone();
        self.clear_fifo();
        if frame.len() >= 2 && self.crc_ok(&frame) && self.looks_like_crc_frame(&frame) {
            frame.truncate(frame.len() - 2);
        }
        match self.tag_reply(&frame) {
            Some((reply, with_crc)) => self.deliver(&reply, with_crc),
            None => self.irq[1] |= IRQ_NRE,
        }
    }

    fn looks_like_crc_frame(&self, frame: &[u8]) -> bool {
        // Anticollision SELECT and higher-layer commands carry CRC_A. The short anticollision
        // request 0x93 0x20 does not.
        !(frame.len() == 2 && frame[1] == 0x20)
    }

    fn crc_ok(&self, frame: &[u8]) -> bool {
        if frame.len() < 3 {
            return false;
        }
        let (body, crc) = frame.split_at(frame.len() - 2);
        crc_a(body) == crc
    }

    fn tag_reply(&mut self, frame: &[u8]) -> Option<(Vec<u8>, bool)> {
        let tag = self.tag.clone()?;
        if frame.is_empty() {
            return None;
        }
        // Cascade level 1 uses 0x93, level 2 uses 0x95 for a 7-byte UID.
        if frame.len() >= 2 && (frame[0] == 0x93 || frame[0] == 0x95) && frame[1] == 0x20 {
            if self.tag_state != TagState::Ready && self.tag_state != TagState::Active {
                return None;
            }
            let block = cascade_block(&tag, frame[0])?;
            return Some((block, false));
        }
        if frame.len() >= 7 && (frame[0] == 0x93 || frame[0] == 0x95) && frame[1] == 0x70 {
            let block = cascade_block(&tag, frame[0])?;
            if frame[2..7] != block {
                return None;
            }
            let sak = cascade_sak(&tag, frame[0]);
            if sak & 0x04 == 0 {
                self.tag_state = TagState::Active;
            } else {
                self.tag_state = TagState::Ready;
            }
            return Some((vec![sak], true));
        }
        if self.tag_state != TagState::Active {
            return None;
        }
        match frame[0] {
            0x30 if frame.len() >= 2 => {
                let page = frame[1] as usize;
                let mut data = vec![0u8; 16];
                for (i, slot) in data.iter_mut().enumerate() {
                    let addr = (page * 4 + i) % tag.memory.len().max(1);
                    if !tag.memory.is_empty() {
                        *slot = tag.memory[addr];
                    }
                }
                Some((data, true))
            }
            0x50 => {
                self.tag_state = TagState::Halt;
                None
            }
            // MIFARE Ultralight WRITE: 0xA2, page, 4 data bytes. The 4-bit ACK is 0xA.
            0xA2 if frame.len() >= 6 => {
                let page = frame[1];
                let mut data = [0u8; 4];
                data.copy_from_slice(&frame[2..6]);
                if let Some(tag) = self.tag.as_mut() {
                    let start = page as usize * 4;
                    if tag.memory.len() < start + 4 {
                        tag.memory.resize(start + 4, 0);
                    }
                    tag.memory[start..start + 4].copy_from_slice(&data);
                }
                self.writes.push((page, data));
                Some((vec![0x0A], false))
            }
            0x60 | 0x61 => Some((vec![0x00], false)),
            _ => None,
        }
    }

    fn deliver(&mut self, data: &[u8], with_crc: bool) {
        let mut bytes = data.to_vec();
        if with_crc {
            bytes.extend_from_slice(&crc_a(data));
        }
        if self.space_a[AUX] & AUX_NO_CRC_RX == 0 && with_crc && bytes.len() >= 2 {
            bytes.truncate(bytes.len() - 2);
        }
        // A lone Ultralight ACK/NAK is a 4-bit reply, not a full byte.
        self.fifo_lb = if !with_crc && bytes.as_slice() == [0x0A] {
            4
        } else {
            0
        };
        self.fifo = bytes;
        self.fifo_pos = 0;
        self.irq[0] |= IRQ_RXS | IRQ_RXE;
        self.responses += 1;
    }

    /// One byte on the bus.
    pub fn transfer(&mut self, mosi: u8) -> u8 {
        self.accesses += 1;
        match self.frame {
            Frame::Command => {
                match mosi {
                    FIFO_LOAD => self.frame = Frame::FifoLoad,
                    FIFO_READ => self.frame = Frame::FifoRead,
                    0xA0..=0xBF => self.frame = Frame::Other,
                    0x40..=0x7F => self.frame = Frame::Read((mosi & 0x3F) as usize),
                    0xC0.. => {
                if self.commands.len() < 64 {
                    self.commands.push(mosi);
                }
                self.command(mosi);
            }
                    _ => self.frame = Frame::Write((mosi & 0x3F) as usize),
                }
                0
            }
            Frame::Read(reg) => {
                self.frame = Frame::Read((reg + 1) % 64);
                self.read(reg)
            }
            Frame::Write(reg) => {
                self.write(reg, mosi);
                self.frame = Frame::Write((reg + 1) % 64);
                0
            }
            Frame::FifoLoad => {
                self.fifo.push(mosi);
                0
            }
            Frame::FifoRead => {
                if self.fifo_pos < self.fifo.len() {
                    let v = self.fifo[self.fifo_pos];
                    self.fifo_pos += 1;
                    v
                } else {
                    0
                }
            }
            Frame::Other => 0,
        }
    }
}

fn cascade_block(tag: &Iso14443aTag, sel: u8) -> Option<Vec<u8>> {
    if tag.uid.len() == 4 && sel == 0x93 {
        let mut block = tag.uid.clone();
        block.push(tag.uid.iter().fold(0, |a, b| a ^ b));
        return Some(block);
    }
    if tag.uid.len() == 7 {
        if sel == 0x93 {
            let mut block = vec![0x88, tag.uid[0], tag.uid[1], tag.uid[2]];
            let bcc = block.iter().fold(0, |a, b| a ^ b);
            block.push(bcc);
            return Some(block);
        }
        if sel == 0x95 {
            let mut block = tag.uid[3..7].to_vec();
            let bcc = block.iter().fold(0, |a, b| a ^ b);
            block.push(bcc);
            return Some(block);
        }
    }
    if tag.uid.len() == 10 {
        return None;
    }
    None
}

fn cascade_sak(tag: &Iso14443aTag, sel: u8) -> u8 {
    if tag.uid.len() == 7 && sel == 0x93 {
        0x04
    } else {
        tag.sak
    }
}

/// ISO14443-A CRC_A.
pub fn crc_a(data: &[u8]) -> [u8; 2] {
    let mut crc: u16 = 0x6363;
    for &b in data {
        let mut ch = b ^ (crc as u8);
        ch ^= ch << 4;
        crc = (crc >> 8) ^ ((ch as u16) << 8) ^ ((ch as u16) << 3) ^ ((ch as u16) >> 4);
    }
    crc.to_le_bytes()
}

/// Default Type 2 memory for a UID, used when the reader could not dump pages.
pub fn default_memory(uid: &[u8], sak: u8) -> Vec<u8> {
    let mut mem = vec![0u8; 64];
    if uid.len() == 4 {
        mem[0] = uid[0];
        mem[1] = uid[1];
        mem[2] = uid[2];
        mem[3] = 0x88 ^ uid[0] ^ uid[1] ^ uid[2];
        mem[4] = uid[3];
        mem[5] = uid.iter().fold(0, |a, b| a ^ b);
        mem[6] = sak;
    } else if uid.len() >= 7 {
        mem[..7].copy_from_slice(&uid[..7]);
        mem[7] = sak;
    }
    mem
}

#[cfg(test)]
mod tests {
    use super::*;

    fn read(c: &mut St25r3916, reg: u8) -> u8 {
        c.deselect();
        c.transfer(0x40 | reg);
        let v = c.transfer(0);
        c.deselect();
        v
    }

    fn cmd(c: &mut St25r3916, cmd: u8) {
        c.deselect();
        c.transfer(cmd);
        c.deselect();
    }

    fn irq(c: &mut St25r3916) -> [u8; 4] {
        c.deselect();
        c.transfer(0x40 | IRQ_MAIN as u8);
        let mut out = [0u8; 4];
        for slot in &mut out {
            *slot = c.transfer(0);
        }
        c.deselect();
        out
    }

    #[test]
    fn it_says_it_is_the_chip_the_firmware_checks_for() {
        let mut c = St25r3916::new();
        assert_eq!(read(&mut c, 0x3F) & (0x1F << 3), 5 << 3);
    }

    #[test]
    fn the_oscillator_is_ok_once_enabled() {
        let mut c = St25r3916::new();
        assert_eq!(read(&mut c, 0x31) & AUX_DISPLAY_OSC_OK, 0);
        c.transfer(OP_CONTROL as u8);
        c.transfer(OP_CONTROL_EN);
        assert_ne!(read(&mut c, 0x31) & AUX_DISPLAY_OSC_OK, 0);
        assert!(c.irq_asserted() || read(&mut c, 0x16) == 0xFF);
    }

    #[test]
    fn space_b_is_its_own_and_burst_writes_go_on() {
        let mut c = St25r3916::new();
        c.transfer(CMD_SPACE_B_ACCESS);
        c.transfer(0x05);
        c.transfer(0x11);
        c.transfer(0x22);
        c.deselect();
        assert_eq!(read(&mut c, 0x05), 0, "space A");
        c.transfer(CMD_SPACE_B_ACCESS);
        c.transfer(0x40 | 0x05);
        assert_eq!(c.transfer(0), 0x11);
        assert_eq!(c.transfer(0), 0x22);
    }

    #[test]
    fn reqa_returns_atqa_from_the_presented_tag() {
        let mut c = St25r3916::new();
        c.space_a[IRQ_MASK_MAIN] = 0;
        c.space_a[IRQ_MASK_MAIN + 1] = 0;
        c.present(Iso14443aTag {
            uid: vec![0x04, 0xA1, 0xB2, 0xC3],
            atqa: [0x44, 0x00],
            sak: 0x00,
            memory: default_memory(&[0x04, 0xA1, 0xB2, 0xC3], 0x00),
        });
        cmd(&mut c, CMD_REQA);
        let bits = irq(&mut c);
        assert_ne!(bits[0] & IRQ_RXE, 0);
        assert_eq!(read(&mut c, FIFO_STATUS1 as u8), 2);
        c.deselect();
        c.transfer(FIFO_READ);
        assert_eq!(c.transfer(0), 0x44);
        assert_eq!(c.transfer(0), 0x00);
    }

    #[test]
    fn reqa_without_a_tag_raises_no_response() {
        let mut c = St25r3916::new();
        c.space_a[IRQ_MASK_MAIN + 1] = 0;
        cmd(&mut c, CMD_REQA);
        let bits = irq(&mut c);
        assert_ne!(bits[1] & IRQ_NRE, 0);
        assert!(!c.irq_asserted());
    }

    #[test]
    fn ultralight_write_updates_memory_and_acks() {
        let mut c = St25r3916::new();
        c.space_a[IRQ_MASK_MAIN] = 0;
        c.space_a[IRQ_MASK_MAIN + 1] = 0;
        c.present(Iso14443aTag {
            uid: vec![0x04, 0xA1, 0xB2, 0xC3],
            atqa: [0x44, 0x00],
            sak: 0x00,
            memory: default_memory(&[0x04, 0xA1, 0xB2, 0xC3], 0x00),
        });
        c.tag_state = TagState::Active;
        let mut frame = vec![0xA2, 0x04, 0x11, 0x22, 0x33, 0x44];
        frame.extend_from_slice(&crc_a(&frame));
        c.fifo = frame;
        c.space_a[NUM_TX_BYTES1] = 0;
        c.space_a[NUM_TX_BYTES2] = (8 << 3) as u8;
        cmd(&mut c, CMD_TX_CRC);
        assert_eq!(c.take_writes(), vec![(0x04, [0x11, 0x22, 0x33, 0x44])]);
        assert_eq!(read(&mut c, FIFO_STATUS1 as u8), 1);
        assert_eq!((read(&mut c, FIFO_STATUS2 as u8) >> 1) & 0x07, 4);
        c.deselect();
        c.transfer(FIFO_READ);
        assert_eq!(c.transfer(0), 0x0A);
        let mut read_cmd = vec![0x30, 0x04];
        read_cmd.extend_from_slice(&crc_a(&read_cmd));
        c.fifo = read_cmd;
        c.space_a[NUM_TX_BYTES2] = (4 << 3) as u8;
        cmd(&mut c, CMD_TX_CRC);
        c.deselect();
        c.transfer(FIFO_READ);
        assert_eq!(c.transfer(0), 0x11);
        assert_eq!(c.transfer(0), 0x22);
        assert_eq!(c.transfer(0), 0x33);
        assert_eq!(c.transfer(0), 0x44);
    }
}
