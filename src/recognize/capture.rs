//! What is playing, as it plays: mono samples. Windows: WASAPI loopback, which cpal opens
//! for an output device's input. macOS 14.6 on: a Core Audio tap, likewise through cpal.
//! Linux: the default output's monitor, from `parec`. Android can't tap another app's
//! output, so it listens through the microphone instead, a few seconds at a time through
//! the Java bridge.

use std::sync::atomic::AtomicBool;
#[cfg(any(windows, target_os = "macos", target_os = "linux", target_os = "android", test))]
use std::sync::atomic::Ordering;
#[cfg(not(target_os = "android"))]
use std::time::Duration;

use super::Problem;

pub enum Event {
    /// The samples' rate, and how many channels the device had before they were folded to
    /// mono, before any.
    Rate(u32, usize),
    Audio(Vec<f32>),
    Failed(Problem),
}

pub type Tx = tokio::sync::mpsc::UnboundedSender<Event>;

/// Records until `stop`. Blocks: run it on a thread of its own.
pub fn record(stop: &AtomicBool, tx: &Tx) {
    if let Err(p) = run(stop, tx) {
        let _ = tx.send(Event::Failed(p));
    }
}

/// How often it looks at `stop`.
#[cfg(any(windows, target_os = "macos", target_os = "linux"))]
const TICK: Duration = Duration::from_millis(50);

#[cfg(any(windows, target_os = "macos"))]
fn run(stop: &AtomicBool, tx: &Tx) -> Result<(), Problem> {
    use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
    use cpal::{FromSample, SampleFormat, SizedSample};

    let device = cpal::default_host().default_output_device().ok_or(Problem::NoDevice)?;
    // cpal taps an output only when it has no input of its own (a headset's would be its
    // microphone), and its loopback needs macOS 14.6 (CoreAudio's tap, from 14.2, is linked
    // weakly for before).
    #[cfg(target_os = "macos")]
    if !macos_at_least(14, 6) {
        return Err(Problem::Unsupported);
    }
    #[cfg(target_os = "macos")]
    if device.supports_input() {
        return Err(Problem::HeadsetOutput);
    }
    let config = device.default_output_config().map_err(|e| failed(e, Problem::NoDevice))?;
    // Canceled while the device took its time to answer.
    if stop.load(Ordering::Relaxed) {
        return Ok(());
    }
    let channels = config.channels() as usize;
    log::info!("recognize: capturing {} Hz, {channels} channels, {}", config.sample_rate(), config.sample_format());
    let _ = tx.send(Event::Rate(config.sample_rate(), channels));

    fn build<T: SizedSample>(device: &cpal::Device, config: cpal::StreamConfig, channels: usize, tx: &Tx) -> Result<cpal::Stream, cpal::Error>
    where
        f32: FromSample<T>,
    {
        let (tx, lost) = (tx.clone(), tx.clone());
        let audio = move |data: &[T], _: &_| {
            let _ = tx.send(Event::Audio(mono(data, channels)));
        };
        // The device went away or changed format: this recording is over. Not a glitch, nor
        // the stream following a new default output.
        let err = move |e: cpal::Error| {
            use cpal::ErrorKind::{DeviceChanged, RealtimeDenied, Xrun};
            if !matches!(e.kind(), Xrun | RealtimeDenied | DeviceChanged) {
                log::warn!("recognize: capture: {e}");
                let _ = lost.send(Event::Failed(Problem::DeviceChanged));
            }
        };
        device.build_input_stream(config, audio, err, None)
    }
    let c = config.config();
    let stream = match config.sample_format() {
        SampleFormat::F32 => build::<f32>(&device, c, channels, tx),
        SampleFormat::I16 => build::<i16>(&device, c, channels, tx),
        SampleFormat::I32 => build::<i32>(&device, c, channels, tx),
        f => {
            log::warn!("recognize: can't record {f}");
            return Err(Problem::Unsupported);
        }
    }
    // No permission to record what plays, on macOS.
    .map_err(|e| failed(e, Problem::Unsupported))?;
    stream.play().map_err(|e| failed(e, Problem::Unsupported))?;
    while !stop.load(Ordering::Relaxed) {
        std::thread::sleep(TICK);
    }
    Ok(())
}

/// The macOS version is `major.minor` or later.
#[cfg(target_os = "macos")]
fn macos_at_least(major: u32, minor: u32) -> bool {
    let out = std::process::Command::new("sw_vers").arg("-productVersion").output().ok();
    let v = out.map(|o| String::from_utf8_lossy(&o.stdout).trim().to_owned()).unwrap_or_default();
    let mut parts = v.split('.').map(|p| p.parse::<u32>().unwrap_or(0));
    (parts.next().unwrap_or(0), parts.next().unwrap_or(0)) >= (major, minor)
}

/// `parec`, PulseAudio's, which PipeWire's Pulse server answers too: no library linked,
/// so the app starts without either. It mixes down and resamples: the audio comes as the
/// fingerprint wants it.
#[cfg(target_os = "linux")]
fn run(stop: &AtomicBool, tx: &Tx) -> Result<(), Problem> {
    use std::io::Read;
    use std::process::{Command, Stdio};

    let rate = super::signature::SAMPLE_RATE;
    // Not installed (pulseaudio-utils; libpulse on Arch).
    let mut child = Command::new("parec")
        .args(["--device=@DEFAULT_MONITOR@", "--raw", "--format=float32le", "--channels=1", "--latency-msec=50", "--client-name=Aeri"])
        .arg(format!("--rate={rate}"))
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| failed(format!("parec: {e}"), Problem::Unsupported))?;
    let mut out = child.stdout.take().ok_or(Problem::Unsupported)?;
    log::info!("recognize: capturing {rate} Hz, 1 channel, f32");
    let _ = tx.send(Event::Rate(rate, 1));
    let audio = tx.clone();
    // Reads until parec is gone: 50 ms at a time.
    let reader = std::thread::spawn(move || {
        let mut buf = vec![0u8; rate as usize / 20 * 4];
        while out.read_exact(&mut buf).is_ok() {
            let _ = audio.send(Event::Audio(buf.as_chunks::<4>().0.iter().map(|b| f32::from_le_bytes(*b)).collect()));
        }
    });
    let done = loop {
        if stop.load(Ordering::Relaxed) {
            break Ok(());
        }
        // No sound server, or no output to listen to.
        if let Ok(Some(status)) = child.try_wait() {
            let mut why = String::new();
            let _ = child.stderr.take().map(|mut e| e.read_to_string(&mut why));
            break Err(failed(format!("parec {status}: {}", why.trim()), Problem::NoDevice));
        }
        std::thread::sleep(TICK);
    };
    let _ = child.kill();
    let _ = child.wait();
    let _ = reader.join();
    done
}
/// The microphone, through the Java bridge: one blocking sample per ask the recognizer
/// makes (4, 8 and 12 s), so each answer can come as early as it does elsewhere. The
/// bridge records 16 kHz mono 16-bit WAV, which is what the fingerprint wants, so nothing
/// is resampled. A sample can't be cut short: canceling waits out the one being recorded
/// (at most `CHUNK` seconds), and its audio is then dropped.
#[cfg(target_os = "android")]
fn run(stop: &AtomicBool, tx: &Tx) -> Result<(), Problem> {
    /// One bridge sample, matching the recognizer's first ask.
    const CHUNK: u32 = 4;
    /// The start of the first sample is our own pause fading out and the microphone
    /// settling; not worth fingerprinting.
    const SETTLE: usize = 8_000; // 0.5 s at 16 kHz
    let mut first = true;
    while !stop.load(Ordering::Relaxed) {
        // Blocking, on this recording thread as the bridge requires. Its errors are
        // strings ("permission-denied", "busy", "record-init", ...): logged as they
        // are, shown as the one microphone problem.
        let path = match crate::android_bridge::request_mic_sample(CHUNK) {
            Ok(path) => path,
            Err(e) => return Err(failed(format!("microphone: {e}"), Problem::Microphone)),
        };
        let heard = std::fs::read(&path).map_err(|e| failed(format!("microphone sample: {e}"), Problem::Microphone)).and_then(|wav| wav_mono(&wav));
        let _ = std::fs::remove_file(&path);
        let (rate, channels, mut audio) = heard?;
        if stop.load(Ordering::Relaxed) {
            return Ok(());
        }
        if first {
            log::info!("recognize: capturing {rate} Hz, {channels} channels, microphone");
            let _ = tx.send(Event::Rate(rate, channels));
            audio.drain(..SETTLE.min(audio.len()));
            first = false;
        }
        let _ = tx.send(Event::Audio(audio));
    }
    Ok(())
}

/// A WAV file as mono samples in -1..1, with its rate and the channels it had. PCM 16-bit
/// is what the bridge writes; float and 8/24/32-bit PCM are read too, so a bridge change
/// doesn't silently break this.
#[cfg(any(target_os = "android", test))]
fn wav_mono(wav: &[u8]) -> Result<(u32, usize, Vec<f32>), Problem> {
    let bad = |why: &str| {
        log::warn!("recognize: microphone sample: {why}");
        Problem::Microphone
    };
    if wav.len() < 44 || &wav[0..4] != b"RIFF" || &wav[8..12] != b"WAVE" {
        return Err(bad("not a WAV file"));
    }
    let (mut format, mut channels, mut rate, mut bits) = (0u16, 0usize, 0u32, 0u16);
    let mut data: &[u8] = &[];
    let mut at = 12;
    while at + 8 <= wav.len() {
        let size = u32::from_le_bytes(wav[at + 4..at + 8].try_into().unwrap()) as usize;
        let body = wav.get(at + 8..(at + 8 + size).min(wav.len())).ok_or_else(|| bad("a cut-off chunk"))?;
        match &wav[at..at + 4] {
            b"fmt " if body.len() >= 16 => {
                format = u16::from_le_bytes(body[0..2].try_into().unwrap());
                channels = u16::from_le_bytes(body[2..4].try_into().unwrap()) as usize;
                rate = u32::from_le_bytes(body[4..8].try_into().unwrap());
                bits = u16::from_le_bytes(body[14..16].try_into().unwrap());
            }
            b"data" => data = body,
            _ => {}
        }
        at += 8 + size + (size & 1);
    }
    if channels == 0 || rate == 0 || data.is_empty() {
        return Err(bad("no audio in it"));
    }
    let sample = |b: &[u8]| -> Option<f32> {
        Some(match (format, bits) {
            (1, 8) => (b[0] as f32 - 128.0) / 128.0,
            (1, 16) => i16::from_le_bytes(b[..2].try_into().ok()?) as f32 / 32768.0,
            (1, 24) => i32::from_le_bytes([0, b[0], b[1], b[2]]) as f32 / 2_147_483_648.0,
            (1, 32) => i32::from_le_bytes(b[..4].try_into().ok()?) as f32 / 2_147_483_648.0,
            (3, 32) => f32::from_le_bytes(b[..4].try_into().ok()?),
            _ => return None,
        })
    };
    let width = (bits as usize).div_ceil(8);
    if width == 0 || sample(&vec![0u8; width]).is_none() {
        return Err(bad("a format it can't read"));
    }
    // The front pair, as elsewhere; one channel is itself.
    let frame = width * channels;
    let audio = data
        .chunks_exact(frame)
        .map(|f| {
            let l = sample(&f[..width]).unwrap_or(0.0);
            if channels == 1 { l } else { (l + sample(&f[width..2 * width]).unwrap_or(0.0)) / 2.0 }
        })
        .collect();
    Ok((rate, channels, audio))
}

#[cfg(not(any(windows, target_os = "macos", target_os = "linux", target_os = "android")))]
fn run(_stop: &AtomicBool, _tx: &Tx) -> Result<(), Problem> {
    Err(Problem::Unsupported)
}

#[cfg(any(windows, target_os = "macos", target_os = "linux", target_os = "android"))]
fn failed(e: impl std::fmt::Display, p: Problem) -> Problem {
    log::warn!("recognize: capture: {e}");
    p
}

/// Interleaved frames as mono: the front left and right, which is where stereo music plays
/// on a surround output too (rodio's mono would keep the left alone).
#[cfg(any(windows, target_os = "macos"))]
fn mono<T: Copy>(data: &[T], channels: usize) -> Vec<f32>
where
    f32: cpal::FromSample<T>,
{
    use cpal::FromSample;
    match channels {
        0 => Vec::new(),
        1 => data.iter().map(|&s| f32::from_sample_(s)).collect(),
        n => data.chunks_exact(n).map(|f| (f32::from_sample_(f[0]) + f32::from_sample_(f[1])) / 2.0).collect(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Records a second of what plays (silence will do, but not on Windows, where WASAPI
    /// sends nothing for it), and stops when asked. Run alone:
    /// `cargo test --bin ytm-rs -- --ignored recognize::capture::tests::records --nocapture`
    #[test]
    #[ignore]
    fn records() {
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
        let stop = std::sync::Arc::new(AtomicBool::new(false));
        let recording = stop.clone();
        let t = std::thread::spawn(move || record(&recording, &tx));
        std::thread::sleep(Duration::from_secs(1));
        stop.store(true, Ordering::Relaxed);
        t.join().unwrap();
        let (mut rate, mut channels, mut samples) = (0, 0, 0);
        while let Ok(e) = rx.try_recv() {
            match e {
                Event::Rate(r, c) => (rate, channels) = (r, c),
                Event::Audio(a) => samples += a.len(),
                Event::Failed(p) => panic!("{p:?}"),
            }
        }
        println!("{samples} samples at {rate} Hz from {channels} channels");
        assert!(rate > 0 && samples as u32 > rate / 2, "{samples} samples at {rate} Hz");
    }

    #[test]
    fn a_wav_sample_is_read_as_mono() {
        let wav = |channels: u16, rate: u32, samples: &[i16]| {
            let data: Vec<u8> = samples.iter().flat_map(|s| s.to_le_bytes()).collect();
            let mut w = Vec::new();
            w.extend_from_slice(b"RIFF");
            w.extend_from_slice(&(36 + data.len() as u32).to_le_bytes());
            w.extend_from_slice(b"WAVEfmt ");
            w.extend_from_slice(&16u32.to_le_bytes());
            w.extend_from_slice(&1u16.to_le_bytes());
            w.extend_from_slice(&channels.to_le_bytes());
            w.extend_from_slice(&rate.to_le_bytes());
            w.extend_from_slice(&(rate * channels as u32 * 2).to_le_bytes());
            w.extend_from_slice(&(channels * 2).to_le_bytes());
            w.extend_from_slice(&16u16.to_le_bytes());
            w.extend_from_slice(b"data");
            w.extend_from_slice(&(data.len() as u32).to_le_bytes());
            w.extend_from_slice(&data);
            w
        };
        let (rate, channels, audio) = wav_mono(&wav(1, 16_000, &[0, 16_384, -32_768])).unwrap();
        assert_eq!((rate, channels), (16_000, 1));
        assert_eq!(audio, vec![0.0, 0.5, -1.0]);
        let (_, channels, audio) = wav_mono(&wav(2, 44_100, &[16_384, -16_384, 32_767, 32_767])).unwrap();
        assert_eq!(channels, 2);
        assert_eq!(audio[0], 0.0);
        assert!((audio[1] - 1.0).abs() < 1e-4);
        assert!(wav_mono(b"not a wav").is_err());
        assert!(wav_mono(&wav(1, 16_000, &[])).is_err());
    }

    #[cfg(any(windows, target_os = "macos"))]
    #[test]
    fn mono_is_the_front_pair() {
        // 5.1: front left, front right, center, LFE, back left, back right.
        let frames = [0.2f32, 0.4, 0.9, 0.9, 0.9, 0.9, -0.2, 0.0, 0.0, 0.0, 0.0, 0.0];
        let m = mono(&frames, 6);
        assert_eq!(m.len(), 2);
        assert!((m[0] - 0.3).abs() < 1e-6 && (m[1] + 0.1).abs() < 1e-6);
        assert_eq!(mono(&[0.5f32, -0.5], 1), vec![0.5, -0.5]);
        assert!((mono(&[i16::MIN, i16::MIN], 2)[0] + 1.0).abs() < 1e-6);
    }
}
