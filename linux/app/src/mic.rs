//! The microphone. It is asked for through PulseAudio's own library, which PipeWire answers too:
//! it follows the microphone that is chosen in the desktop, and hands out the sound the way the
//! server wants it.

use std::time::Duration;

use hearth_core::dictation::Mic;
use psimple::Simple;
use pulse::def::BufferAttr;
use pulse::sample::{Format, Spec};
use pulse::stream::Direction;

/// A tenth of a second: 16 kHz, one channel, 16 bit.
const PIECE: usize = 3_200;

pub struct Computer;

impl Mic for Computer {
    fn listen(&self, heard: &mut dyn FnMut(&[u8]) -> bool) -> Result<(), String> {
        let spec = Spec { format: Format::S16le, channels: 1, rate: 16_000 };
        // Without a size of our own the pieces come two seconds late.
        let buffer = BufferAttr { maxlength: u32::MAX, tlength: u32::MAX, prebuf: u32::MAX, minreq: u32::MAX, fragsize: PIECE as u32 };
        let from = Simple::new(None, "Hearth", Direction::Record, None, "Dictation", &spec, None, Some(&buffer)).map_err(|e| e.to_string().unwrap_or_default())?;
        let mut piece = [0u8; PIECE];
        loop {
            from.read(&mut piece).map_err(|e| e.to_string().unwrap_or_default())?;
            if !heard(&piece) {
                return Ok(());
            }
        }
    }
}

/// A quiet tone, for the pretend server: no test ever listens to a room.
pub struct Tone;

impl Mic for Tone {
    fn listen(&self, heard: &mut dyn FnMut(&[u8]) -> bool) -> Result<(), String> {
        let piece: Vec<u8> = (0..PIECE / 2).map(|i| ((f64::from(i as u32) * 0.17).sin() * 4_000.0) as i16).flat_map(i16::to_le_bytes).collect();
        loop {
            std::thread::sleep(Duration::from_millis(60));
            if !heard(&piece) {
                return Ok(());
            }
        }
    }
}
