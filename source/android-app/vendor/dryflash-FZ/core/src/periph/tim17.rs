// SPDX-License-Identifier: GPL-3.0-or-later
//! TIM17, the NFC block-transmit timer (targets/f7/furi_hal/furi_hal_nfc_timer.c, firmware 1.5.1).
//!
//! The NFC HAL generates an update with EGR.UG and spins until SR.UIF is set, then starts a
//! one-pulse count and waits for the TIM1_TRG_COM_TIM17 update interrupt. A register file alone
//! never sets UIF, so that spin does not end.

use super::regfile::{PeriphDesc, RegFile};
use super::svd;

const CR1: u32 = svd::TIM17.offset_of("CR1");
const DIER: u32 = svd::TIM17.offset_of("DIER");
const SR: u32 = svd::TIM17.offset_of("SR");
const EGR: u32 = svd::TIM17.offset_of("EGR");
const PSC: u32 = svd::TIM17.offset_of("PSC");
const ARR: u32 = svd::TIM17.offset_of("ARR");

const CR1_CEN: u32 = 1 << 0;
const CR1_OPM: u32 = 1 << 3;
const SR_UIF: u32 = 1 << 0;
const EGR_UG: u32 = 1 << 0;
const DIER_UIE: u32 = 1 << 0;
const NS: u128 = 1_000_000_000;

#[derive(Clone, Debug)]
pub struct Tim17 {
    pub regs: RegFile,
    pub clock_hz: u32,
    psc: u32,
    arr: u32,
    start_ns: u128,
    next_ticks: u64,
    running: bool,
}

impl Tim17 {
    pub fn new(desc: &'static PeriphDesc) -> Self {
        Tim17 {
            regs: RegFile::new(desc),
            clock_hz: 0,
            psc: 0,
            arr: 0xFFFF,
            start_ns: 0,
            next_ticks: 0,
            running: false,
        }
    }

    pub fn reset(&mut self) {
        let clock_hz = self.clock_hz;
        *self = Self::new(self.regs.desc);
        self.clock_hz = clock_hz;
    }

    pub fn read(&mut self, off: u32) -> Option<u32> {
        self.regs.read(off)
    }

    pub fn write(&mut self, off: u32, v: u32, now_ns: u128) -> bool {
        match off {
            SR => {
                let sr = self.regs.get(SR);
                self.regs.set(SR, sr & v);
                true
            }
            EGR => {
                if v & EGR_UG != 0 {
                    self.update(now_ns);
                }
                true
            }
            CR1 => {
                let was = self.regs.get(CR1) & CR1_CEN != 0;
                let h = self.regs.write(off, v);
                let on = self.regs.get(CR1) & CR1_CEN != 0;
                if on && !was {
                    self.start(now_ns);
                } else if !on {
                    self.running = false;
                }
                h
            }
            _ => self.regs.write(off, v),
        }
    }

    fn period_ticks(&self) -> u64 {
        (self.psc as u64 + 1) * (self.arr as u64 + 1)
    }

    fn start(&mut self, now_ns: u128) {
        self.running = self.clock_hz > 0;
        self.start_ns = now_ns;
        self.next_ticks = self.period_ticks().max(1);
    }

    fn update(&mut self, now_ns: u128) {
        self.psc = self.regs.get(PSC) & 0xFFFF;
        self.arr = self.regs.get(ARR) & 0xFFFF;
        self.regs.set_bits(SR, SR_UIF, true);
        if self.regs.get(CR1) & CR1_OPM != 0 {
            self.regs.set_bits(CR1, CR1_CEN, false);
            self.running = false;
        } else if self.running {
            self.start(now_ns);
        }
    }

    pub fn irq(&self) -> bool {
        self.regs.get(SR) & SR_UIF != 0 && self.regs.get(DIER) & DIER_UIE != 0
    }

    pub fn next_event_ns(&self) -> Option<u128> {
        self.running.then(|| {
            self.start_ns + (self.next_ticks as u128 * NS).div_ceil(self.clock_hz.max(1) as u128)
        })
    }

    pub fn step(&mut self, now_ns: u128) -> Option<u128> {
        let t = self.next_event_ns().filter(|&t| t <= now_ns)?;
        self.update(t);
        Some(t)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn update_generation_sets_the_flag_the_nfc_hal_waits_for() {
        let mut t = Tim17::new(&svd::TIM17);
        t.clock_hz = 64_000_000;
        t.write(EGR, EGR_UG, 0);
        assert_ne!(t.regs.get(SR) & SR_UIF, 0);
        t.write(SR, !SR_UIF, 0);
        assert_eq!(t.regs.get(SR) & SR_UIF, 0);
    }
}
