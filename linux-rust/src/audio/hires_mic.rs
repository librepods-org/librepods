//! Hi-res microphone lifecycle: a persistent virtual input device plus a monitor
//! that runs the AACP 0x58 capture only while an app is recording from it.

use std::sync::Arc;
use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use log::{debug, error, info, warn};
use tokio::sync::Notify;
use tokio::sync::mpsc;
use tokio::task::JoinHandle as TokioHandle;

use crate::audio::eld::{ELD_CHANNELS, ELD_FRAME_SAMPLES, ELD_SAMPLE_RATE, EldDecoder};
use crate::bluetooth::aacp_audio::TYPE58_STAMP_STEP;
use crate::audio::card::NOT_WORN_GRACE;
use crate::audio::output::{self, Adopted, Output, VirtualMic};
use crate::bluetooth::aacp::AACPManager;
use crate::bluetooth::aacp_audio;

/// Delay after sending 0x58 STOP before resetting the A2DP transport
const A2DP_RESET_DELAY: Duration = Duration::from_millis(800);
/// How often the monitor polls the virtual source for activity
const POLL_INTERVAL: Duration = Duration::from_millis(400);
/// If no audio SDUs arrive for this long while a capture is active, the stream
/// is considered stalled and the capture is torn down and restarted.
const STALL_TIMEOUT: Duration = Duration::from_millis(2000);
/// The same for a stream that was just started and hasn't delivered anything
/// yet: that normally takes a few hundred ms, but up to 4 s was seen.
const FIRST_AUDIO_TIMEOUT: Duration = Duration::from_secs(5);
/// How long the AirPods mic stream keeps running after the last app stopped
/// recording. Every STOP needs an A2DP reset (a short audible dip), and apps
/// close and reopen the mic often: push-to-talk dictation does it for every
/// sentence, voice chat apps when rejoining a call or changing settings.
/// Lingering turns a burst of open/close into one START and one STOP.
const RECORDER_GONE_GRACE: Duration = Duration::from_secs(60);
/// Upper bound for the delay between stall restarts that keep failing.
const MAX_RESTART_BACKOFF: Duration = Duration::from_secs(30);
/// After this many restarts in a row without audio (e.g. the remaining bud
/// doesn't stream its mic, or a phone holds the AirPods), only retry every
/// SLOW_RETRY, or at once when the ear state changes or another device lets go
/// of the AirPods. Never give up for good: the app would record silence until
/// a bud is taken out. When a restart comes due at this count, the headset
/// profile takes over the same virtual mic instead (see Fallback), so apps
/// keep their device; only when there is no headset profile to take over
/// does the slow retry of the AirPods stream run.
const MAX_FAILED_RESTARTS: u32 = 3;
const SLOW_RETRY: Duration = Duration::from_secs(60);
/// A restarted stream only counts as recovered (resetting the restart backoff
/// and the failure count) after delivering audio without a stall for this long.
/// A STOP + START makes the AirPods re-route their audio and often leaves the
/// mic silent for a couple of seconds; counting the first few frames as success
/// let a struggling link be restarted every 2 s for as long as an hour, the mic
/// choppy throughout, until the AirPods reconnected.
const HEALTHY_STREAM: Duration = Duration::from_secs(10);
/// Gaps between audio SDUs longer than this are counted in the periodic stats:
/// an audible hole (an AAC-ELD frame is 7.5 ms of audio).
const LATE_SDU_GAP: Duration = Duration::from_millis(100);
/// The headset profile costs playback quality, so it's left this soon after the
/// last recorder; the next recording tries the AirPods stream first again.
const FALLBACK_IDLE: Duration = Duration::from_secs(3);
/// How many polls between checks that WirePlumber's AirPods mic is still hidden
/// (a WirePlumber restart resets its runtime setting).
const WIREPLUMBER_RECHECK_POLLS: u32 = 25;
const LEVEL_RELEASE: f32 = 0.85;
/// After connecting, how long a parked mic waits for the first ear-detection
/// report before it is unparked anyway (ear detection may be switched off).
const EAR_REPORT_WAIT: Duration = Duration::from_secs(3);

#[derive(Debug, PartialEq, Eq)]
enum CaptureAction {
    /// An app started recording while a bud is in an ear: send 0x58 START.
    Start,
    /// Capturing and the device delivers audio: nothing to do.
    Keep,
    /// Capturing but no audio SDUs for STALL_TIMEOUT while worn: STOP + START.
    Restart,
    /// Capture must end (STOP, then an A2DP reset).
    Stop,
    /// Not capturing and nothing to start.
    Idle,
}

/// Decide what the hi-res monitor does this poll. The AirPods only deliver mic
/// audio while a bud is in an ear, so capture is tied to `worn` (which includes
/// the not-worn grace period); otherwise the stall watchdog would keep
/// restarting the stream while the buds are out.
fn capture_action(
    enabled: bool,
    recording: bool,
    worn: bool,
    capturing: bool,
    stalled: bool,
) -> CaptureAction {
    let want = enabled && recording && worn;
    match (want, capturing) {
        (true, false) => CaptureAction::Start,
        (true, true) if stalled => CaptureAction::Restart,
        (true, true) => CaptureAction::Keep,
        (false, true) => CaptureAction::Stop,
        (false, false) => CaptureAction::Idle,
    }
}

/// When to restart a stalled mic stream (see MAX_FAILED_RESTARTS).
struct RestartPolicy {
    failed: u32,
    backoff: Duration,
    next_at: Instant,
    /// AACPManager::retry_generation() when the last restart was tried.
    generation: u64,
}

impl RestartPolicy {
    fn new(now: Instant) -> Self {
        RestartPolicy {
            failed: 0,
            backoff: STALL_TIMEOUT,
            next_at: now,
            generation: 0,
        }
    }

    /// The stream is stalled: true if it is to be restarted now.
    fn restart_due(&mut self, now: Instant, generation: u64) -> bool {
        if self.failed >= MAX_FAILED_RESTARTS && generation != self.generation {
            // The situation changed: start over with quick retries.
            *self = Self::new(now);
        }
        if now < self.next_at {
            return false;
        }
        self.failed += 1;
        self.generation = generation;
        // Back off if the device keeps not delivering instead of restarting
        // every couple of seconds.
        let wait = if self.failed >= MAX_FAILED_RESTARTS {
            SLOW_RETRY
        } else {
            self.backoff
        };
        self.backoff = (self.backoff * 2).min(MAX_RESTART_BACKOFF);
        self.next_at = now + wait;
        true
    }
}

/// Process-wide "an app is recording from the hi-res mic right now" (there is
/// one AirPods connection at a time). Used to avoid disruptive actions such as a
/// WirePlumber restart in the middle of a call.
static ANY_CAPTURE_ACTIVE: AtomicBool = AtomicBool::new(false);

pub fn any_capture_active() -> bool {
    ANY_CAPTURE_ACTIVE.load(Ordering::Relaxed)
}

/// The card is on a headset profile because the AirPods stream failed and the
/// headset mic feeds the virtual mic. The media controller must not switch it
/// back to A2DP meanwhile.
static HEADSET_FALLBACK_ACTIVE: AtomicBool = AtomicBool::new(false);

pub fn headset_fallback_active() -> bool {
    HEADSET_FALLBACK_ACTIVE.load(Ordering::Relaxed)
}

/// Whether the hi-res mic feature is on: the saved setting, or forced on with
/// LIBREPODS_HIRES_MIC=1 (headless use).
pub fn enabled_by_config() -> bool {
    crate::utils::AppSettings::load().hires_mic_enabled
        || std::env::var("LIBREPODS_HIRES_MIC").is_ok()
}

#[derive(Clone, Default)]
pub struct MicStatus {
    level: Arc<AtomicU32>,
    active: Arc<AtomicBool>,
    app: Arc<Mutex<Option<String>>>,
    last_sdu: Arc<Mutex<Option<Instant>>>,
    link: Arc<Mutex<LinkStats>>,
}

/// Delivery stats of the 0x58 stream since the last report, to tell a link
/// that delivers late or not at all from audio LibrePods itself lost.
#[derive(Default)]
struct LinkStats {
    /// Previous real SDU arrival (not the stall timer's grace start). Set
    /// means audio arrived since the capture last (re)started, which is
    /// what the stall timeouts below key on.
    prev: Option<Instant>,
    max_gap: Duration,
    late: u32,
    /// SDUs dropped because the decode thread fell behind.
    dropped: u32,
    /// Stamp of the last AU that arrived.
    stamp: Option<u32>,
    /// AUs missing from the stamps: audio that never reached us, as opposed
    /// to `late` (it came, after a pause).
    skipped: u32,
}

impl LinkStats {
    fn note_stamp(&mut self, stamp: u32) {
        if let Some(prev) = self.stamp.replace(stamp) {
            let step = stamp.wrapping_sub(prev);
            // A step of half the range or more is the stamp going backwards.
            if step < u32::MAX / 2 {
                let missing = (step / TYPE58_STAMP_STEP).saturating_sub(1);
                self.skipped = self.skipped.saturating_add(missing);
            }
        }
    }
}

impl MicStatus {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn set_level(&self, level: f32) {
        self.level.store(level.to_bits(), Ordering::Relaxed);
    }

    pub fn level(&self) -> f32 {
        f32::from_bits(self.level.load(Ordering::Relaxed))
    }

    pub fn active(&self) -> bool {
        self.active.load(Ordering::Relaxed)
    }

    pub fn app(&self) -> Option<String> {
        self.app.lock().unwrap().clone()
    }

    fn set_capture(&self, app: Option<String>) {
        self.active.store(app.is_some(), Ordering::Relaxed);
        ANY_CAPTURE_ACTIVE.store(app.is_some(), Ordering::Relaxed);
        *self.app.lock().unwrap() = app;
    }

    fn reset(&self) {
        self.active.store(false, Ordering::Relaxed);
        ANY_CAPTURE_ACTIVE.store(false, Ordering::Relaxed);
        *self.app.lock().unwrap() = None;
        *self.last_sdu.lock().unwrap() = None;
        *self.link.lock().unwrap() = LinkStats::default();
        self.set_level(0.0);
    }

    /// Record that an audio SDU just arrived from the device.
    pub fn mark_sdu(&self, sdu: &[u8]) {
        let now = Instant::now();
        *self.last_sdu.lock().unwrap() = Some(now);
        let mut link = self.link.lock().unwrap();
        if let Some(prev) = link.prev.replace(now) {
            let gap = now - prev;
            link.max_gap = link.max_gap.max(gap);
            if gap > LATE_SDU_GAP {
                link.late += 1;
            }
        }
        // Checked on arrival, so SDUs that LibrePods drops later don't count.
        aacp_audio::demux_type58(sdu, |stamp, _| link.note_stamp(stamp));
    }

    /// Start the stall timer and fresh link stats for a new capture, so that
    /// neither the time since the previous capture nor what that one lost
    /// counts towards it.
    fn start_stall_timer(&self) {
        *self.last_sdu.lock().unwrap() = Some(Instant::now());
        *self.link.lock().unwrap() = LinkStats::default();
    }

    /// An audio SDU was dropped because the decode thread wasn't keeping up.
    pub fn note_dropped(&self) {
        self.link.lock().unwrap().dropped += 1;
    }

    /// Return the stats since the last call and start a new period.
    fn take_link_stats(&self) -> (Duration, u32, u32, u32) {
        let mut link = self.link.lock().unwrap();
        let out = (link.max_gap, link.late, link.dropped, link.skipped);
        link.max_gap = Duration::ZERO;
        link.late = 0;
        link.dropped = 0;
        link.skipped = 0;
        out
    }

    /// How long the running stream has been silent if that is too long: since
    /// its last audio SDU, or since its start if none has arrived yet.
    fn stalled_for(&self) -> Option<Duration> {
        let limit = if self.link.lock().unwrap().prev.is_some() {
            STALL_TIMEOUT
        } else {
            FIRST_AUDIO_TIMEOUT
        };
        let silent = self.last_sdu.lock().unwrap().map(|t| t.elapsed())?;
        (silent > limit).then_some(silent)
    }
}

pub struct HiResMic {
    stop: Arc<Notify>,
    monitor: Option<TokioHandle<()>>,
}

impl HiResMic {
    // Make the shared virtual input available (see SharedMic) and spawn the
    // activity monitor. When the monitor exits the input is kept (and parked
    // later), or unloaded if the hi-res mic was turned off.
    pub async fn start(aacp: &AACPManager, addr: String, status: MicStatus) -> HiResMic {
        // Name it after the AirPods exactly, like their output, so the desktop
        // shows one AirPods microphone.
        let device_name = aacp
            .state
            .lock()
            .await
            .devices
            .get(&addr)
            .map(|d| d.name.trim().to_string())
            .filter(|n| !n.is_empty() && n != &addr);
        let mic_name = match device_name {
            Some(name) => name,
            None => "AirPods".to_string(),
        };
        // If the mic can't be created right now (an app is recording, or the
        // sound server isn't up), the monitor creates it later.
        let acquired = {
            let name = mic_name.clone();
            blocking(move || acquire_mic(&name)).await
        };
        if acquired == Some(MicState::Ready { created: true }) {
            refresh_desktop_default_source(aacp.runtime());
        }
        blocking(output::hide_wireplumber_mic).await;
        let stop = Arc::new(Notify::new());
        let wake = aacp.hires_wake();
        output::watch_recorders(wake.clone());
        // Spawn on the backend runtime, not the caller's (the UI toggle uses a
        // throwaway runtime that would abort this task immediately).
        let monitor = aacp.runtime().spawn(monitor_loop(
            aacp.clone(),
            addr,
            status,
            stop.clone(),
            wake,
            mic_name,
        ));
        HiResMic {
            stop,
            monitor: Some(monitor),
        }
    }

    // Stop the monitor (tearing down any active capture) and unload the device.
    pub async fn stop(mut self) {
        self.stop.notify_one();
        if let Some(monitor) = self.monitor.take() {
            let _ = monitor.await;
        }
    }

    pub fn is_running(&self) -> bool {
        self.monitor.as_ref().is_some_and(|h| !h.is_finished())
    }
}

// A live capture session: the playback stream feeding the sink plus its decode
// thread, started when an app opens the mic.
struct Capture {
    decode_thread: Option<JoinHandle<()>>,
}

// The AirPods stream failed: the card is on its headset profile and parec
// copies that profile's mic into the virtual mic, so apps keep their device.
struct Fallback {
    /// The profile to go back to (the A2DP one that was active).
    previous_profile: Option<String>,
    feed: Option<std::process::Child>,
    idle_since: Option<Instant>,
}

fn card_name(addr: &str) -> String {
    format!("bluez_card.{}", addr.replace(':', "_"))
}

/// Blocking. None when there is no headset profile to take over (the
/// caller then keeps retrying the AirPods stream slowly instead).
fn enter_fallback(addr: &str) -> Option<Fallback> {
    let card = card_name(addr);
    let previous_profile = crate::audio::card::active_profile(crate::audio::card::CardRef::Name(&card));
    let Some(profile) = crate::audio::card::best_headset_profile(&card) else {
        error!("[hires] no headset profile to fall back to on {}", card);
        return None;
    };
    if !crate::audio::card::set_profile(crate::audio::card::CardRef::Name(&card), &profile) {
        error!("[hires] could not switch {} to {}", card, profile);
        return None;
    }
    HEADSET_FALLBACK_ACTIVE.store(true, Ordering::Relaxed);
    info!("[hires] AirPods stream unavailable; card on {} meanwhile", profile);
    Some(Fallback {
        previous_profile,
        feed: None,
        idle_since: None,
    })
}

/// Start copying the headset mic into the virtual mic. Blocking.
fn start_feed(addr: &str) -> Option<std::process::Child> {
    let source = output::headset_source(addr)?;
    let mut output = Output::open(ELD_SAMPLE_RATE, ELD_CHANNELS as u8)?;
    let mut child = std::process::Command::new("parec")
        .args([
            "-d",
            &source,
            "--raw",
            "--format=s16le",
            "--channels=1",
            &format!("--rate={ELD_SAMPLE_RATE}"),
            "--latency-msec=20",
            "--client-name=librepods-headset-feed",
        ])
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .spawn()
        .ok()?;
    let mut stdout = child.stdout.take()?;
    std::thread::Builder::new()
        .name("headset-feed".into())
        .spawn(move || {
            use std::io::Read;
            let mut buf = [0u8; 4096];
            let mut pcm: Vec<i16> = Vec::with_capacity(buf.len() / 2);
            while let Ok(n) = stdout.read(&mut buf) {
                if n < 2 {
                    break;
                }
                pcm.clear();
                pcm.extend(buf[..n - n % 2].chunks_exact(2).map(|b| i16::from_le_bytes([b[0], b[1]])));
                if output.write(&pcm).is_err() {
                    break;
                }
            }
        })
        .ok()?;
    info!("[hires] feeding the AirPods mic from {}", source);
    Some(child)
}

/// Leave the headset profile. Blocking.
fn leave_fallback(mut fallback: Fallback, addr: &str, restore_profile: bool) {
    if let Some(mut feed) = fallback.feed.take() {
        let _ = feed.kill();
        let _ = feed.wait();
    }
    if restore_profile {
        let card = card_name(addr);
        let profile = fallback
            .previous_profile
            .filter(|p| p.starts_with("a2dp"))
            .unwrap_or_else(|| "a2dp-sink".to_string());
        crate::audio::card::set_profile(crate::audio::card::CardRef::Name(&card), &profile);
        info!("[hires] back on {}; the next recording tries the AirPods stream first", profile);
    }
    HEADSET_FALLBACK_ACTIVE.store(false, Ordering::Relaxed);
}

async fn monitor_loop(
    aacp: AACPManager,
    addr: String,
    status: MicStatus,
    stop: Arc<Notify>,
    wake: Arc<Notify>,
    mic_name: String,
) {
    // False while parked: with no bud worn (past the grace period) apps are sent
    // to another mic, like the output is. A mic that was parked before this
    // connection (disconnect, earlier run) stays parked until a bud is worn.
    let mut shown = !blocking(mic_is_parked).await.unwrap_or(false);
    let started = Instant::now();
    let mut capture: Option<Capture> = None;
    // Conversation detection value saved while we override it off for capture.
    let mut old_convo_state: Option<bool> = None;
    let mut restarts = RestartPolicy::new(Instant::now());
    // Earliest next START after one failed (don't retry on every poll).
    let mut next_start_at = Instant::now();
    // Since when the current capture has delivered audio without a stall.
    let mut healthy_since: Option<Instant> = None;
    let mut fallback: Option<Fallback> = None;
    let mut polls: u32 = 0;
    // When the recorder disappeared while capturing (stop grace period).
    let mut recorder_gone_since: Option<Instant> = None;
    let mut source_missing_polls: u32 = 0;
    // When the last bud left an ear (None while worn).
    let mut out_since: Option<Instant> = None;
    // A bud was reported in an ear on this connection. The not-worn grace only
    // applies after that: AirPods that connect from the open case were never
    // worn, so there is nothing to ride out.
    let mut seen_worn = false;
    // A STOP happened with the buds out and the card stayed on: the transport is
    // in the post-STOP state, so reset it once a bud is back (unless a START does).
    let mut reset_when_worn = false;
    // Creating / removing the virtual mic is waiting for apps to stop recording
    // (logged once).
    let mut creation_deferred = false;
    let mut removal_deferred = false;
    info!(
        "[hires] activity monitor started, watching '{}'",
        output::SOURCE_NAME
    );

    loop {
        tokio::select! {
            _ = stop.notified() => break,
            // The connection ended: nothing left to monitor, even if nobody
            // gets to stop us.
            _ = aacp.disconnected() => break,
            _ = wake.notified() => {}
            _ = tokio::time::sleep(POLL_INTERVAL) => {}
        }
        polls = polls.wrapping_add(1);
        if polls % WIREPLUMBER_RECHECK_POLLS == 0 {
            blocking(output::hide_wireplumber_mic).await;
        }

        // --- Wearing, with a grace period -----------------------------------
        // Taking both buds out briefly (adjusting them) must not stop the mic,
        // hide it or switch outputs.
        let worn_now = aacp.is_worn().await;
        // Right after connecting is_worn() is only a guess until the AirPods
        // report their ear state (they connect when the case opens, not yet
        // worn): wait for the report, or briefly in case ear detection is off.
        // The report also marks the end of the AACP handshake; a mic START sent
        // before that is ignored by the AirPods (the capture then stalls and has
        // to be restarted) and lands in the middle of A2DP setup.
        // With no packet at all the channel is dead: don't hand apps its mic.
        let ear_known = aacp.ear_status_reported().await
            || (started.elapsed() > EAR_REPORT_WAIT && aacp.heard_from());
        if worn_now {
            out_since = None;
            seen_worn |= ear_known;
        } else if out_since.is_none() {
            out_since = Some(Instant::now());
        }
        let worn = worn_now
            || (seen_worn && out_since.is_some_and(|t| t.elapsed() < NOT_WORN_GRACE));

        // Bring apps back to the virtual mic as soon as a bud is back.
        if worn_now && !shown && ear_known {
            info!("[hires] bud back in; unparking '{}'", output::SOURCE_NAME);
            blocking(unpark_mic).await;
            shown = true;
        }

        let usage = blocking(|| output::source_consumer(output::SOURCE_NAME))
            .await
            .unwrap_or(output::SourceUse::Present(None));
        let app = match usage {
            // Parked: whoever still records from it gets silence; don't start
            // the AirPods mic for them.
            output::SourceUse::Present(_) if !shown => {
                source_missing_polls = 0;
                None
            }
            output::SourceUse::Present(app) => {
                source_missing_polls = 0;
                app
            }
            output::SourceUse::Missing => {
                // pipewire-pulse restarted (or the module was unloaded): the
                // virtual mic is gone and would never come back until the AirPods
                // reconnect. Recreate it after two polls in a row.
                source_missing_polls = source_missing_polls.saturating_add(1);
                if source_missing_polls >= 2 && aacp.hires_mic_enabled() {
                    if source_missing_polls == 2 {
                        warn!("[hires] '{}' is missing; creating it", output::SOURCE_NAME);
                    }
                    if let Some(c) = capture.take() {
                        // It writes into the old, now orphaned FIFO.
                        stop_capture(c, &aacp).await;
                        schedule_a2dp_reset(&addr);
                        if let Some(prev) = old_convo_state.take() {
                            restore_conversation_detection(&aacp, prev).await;
                        }
                        status.reset();
                    }
                    let name = mic_name.clone();
                    match blocking(move || recreate_mic(&name))
                        .await
                        .unwrap_or(MicState::Failed)
                    {
                        MicState::Ready { .. } => {
                            if !shown {
                                blocking(park_mic).await;
                            } else if blocking(mic_is_parked).await.unwrap_or(false) {
                                // It took over the parked state of an earlier
                                // run (created late, because an app was
                                // recording): unpark it on the next poll.
                                shown = false;
                            }
                            refresh_desktop_default_source(&tokio::runtime::Handle::current());
                            source_missing_polls = 0;
                            creation_deferred = false;
                        }
                        MicState::Deferred => {
                            if !creation_deferred {
                                info!(
                                    "[hires] an app is recording; '{}' is created once it stops \
                                     (apps can crash when a microphone appears during a call)",
                                    output::SOURCE_NAME
                                );
                                creation_deferred = true;
                            }
                        }
                        MicState::Failed => {}
                    }
                }
                None
            }
        };
        let enabled = aacp.hires_mic_enabled();
        // Apps close and reopen their mic stream often (push-to-talk, rejoining
        // a call, changing audio settings). Keep capturing through the gap; see
        // RECORDER_GONE_GRACE.
        if app.is_some() {
            recorder_gone_since = None;
        } else if capture.is_some() && recorder_gone_since.is_none() {
            recorder_gone_since = Some(Instant::now());
        }
        let in_grace = capture.is_some()
            && recorder_gone_since.is_some_and(|t| t.elapsed() < RECORDER_GONE_GRACE);
        let recording = app.is_some() || in_grace;

        if let Some(fb) = fallback.as_mut() {
            if enabled && app.is_some() && worn {
                fb.idle_since = None;
                if fb.feed.as_mut().is_none_or(|c| c.try_wait().ok().flatten().is_some()) {
                    let feed_addr = addr.clone();
                    fb.feed = blocking(move || start_feed(&feed_addr)).await.flatten();
                }
            } else if fb.idle_since.is_none() {
                fb.idle_since = Some(Instant::now());
            } else if fb.idle_since.is_some_and(|t| t.elapsed() >= FALLBACK_IDLE) {
                let fb = fallback.take().unwrap();
                let leave_addr = addr.clone();
                blocking(move || leave_fallback(fb, &leave_addr, true)).await;
                if let Some(prev) = old_convo_state.take() {
                    restore_conversation_detection(&aacp, prev).await;
                }
                status.reset();
                restarts = RestartPolicy::new(Instant::now());
            }
            continue;
        }

        // A stall only counts while a bud is really in: during the not-worn
        // grace the AirPods simply don't send mic audio.
        let stalled_for = if worn_now && capture.is_some() {
            status.stalled_for()
        } else {
            None
        };
        let stalled = stalled_for.is_some();

        if stalled || capture.is_none() {
            healthy_since = None;
        }

        let action = capture_action(enabled, recording, worn, capture.is_some(), stalled);
        if worn_now && reset_when_worn && action != CaptureAction::Start {
            info!("[hires] bud back after a STOP with buds out; resetting A2DP");
            schedule_a2dp_reset(&addr);
        }
        if worn_now || action == CaptureAction::Start {
            reset_when_worn = false;
        }

        match action {
            CaptureAction::Start if !ear_known || Instant::now() < next_start_at => {}
            CaptureAction::Start => {
                info!("[hires] recorder detected ({:?}), starting capture", app);
                let new_capture = start_capture(&aacp, &addr, &status).await;
                if new_capture.is_none() {
                    warn!("[hires] could not start the capture; retrying shortly");
                    next_start_at = Instant::now() + STALL_TIMEOUT;
                }
                if let Some(c) = new_capture {
                    status.set_capture(app);
                    capture = Some(c);

                    // Only disable (and remember to restore) if it was on.
                    aacp.take_convo_user_changed();
                    if crate::utils::AppSettings::load().hires_mic_pause_convo
                        && aacp.conversation_detection_enabled().await
                    {
                        old_convo_state = Some(true);
                        // Noted before switching it off, so that the next
                        // connection restores it even if we crash meanwhile.
                        set_convo_restore_pending(true);
                        aacp.set_conversation_detection(false).await;
                    }
                }
            }
            CaptureAction::Keep => {
                if app.is_some() {
                    status.set_capture(app);
                }
                if worn_now {
                    let since = *healthy_since.get_or_insert_with(Instant::now);
                    if since.elapsed() >= HEALTHY_STREAM && restarts.failed > 0 {
                        info!("[hires] mic stream healthy again after {} restart(s)", restarts.failed);
                        restarts = RestartPolicy::new(Instant::now());
                    }
                }
            }
            CaptureAction::Restart => {
                if app.is_some() {
                    status.set_capture(app);
                }
                if restarts.restart_due(Instant::now(), aacp.retry_generation()) {
                    if restarts.failed >= MAX_FAILED_RESTARTS {
                        // The quick AACP tries are used up: put the card on
                        // its headset profile and feed the same virtual mic
                        // from there (see Fallback), so apps keep their
                        // device instead of recording silence through slow
                        // retries. With no headset profile to take over,
                        // fall through to the restart below and keep
                        // retrying the AirPods stream slowly.
                        let fb_addr = addr.clone();
                        if let Some(fb) =
                            blocking(move || enter_fallback(&fb_addr)).await.flatten()
                        {
                            // No A2DP reset: the card leaves A2DP right away.
                            stop_capture(capture.take().unwrap(), &aacp).await;
                            fallback = Some(fb);
                            continue;
                        }
                        warn!(
                            "[hires] no headset profile to fall back to; \
                             retrying the AirPods stream slowly"
                        );
                    }
                    let (_, late, dropped, skipped) = status.take_link_stats();
                    warn!(
                        "[hires] no audio from device for {}ms, restarting capture \
                         (attempt {}, next restart no sooner than {}s; {} late SDUs, \
                         {} skipped AUs, {} dropped by LibrePods since the last report)",
                        stalled_for.unwrap_or_default().as_millis(),
                        restarts.failed,
                        restarts.next_at.saturating_duration_since(Instant::now()).as_secs(),
                        late,
                        skipped,
                        dropped
                    );
                    stop_capture(capture.take().unwrap(), &aacp).await;
                    capture = start_capture(&aacp, &addr, &status).await;
                    if capture.is_none() {
                        warn!("[hires] capture restart failed; retrying shortly");
                        status.reset();
                        // The STOP went out without a START after it.
                        schedule_a2dp_reset(&addr);
                        next_start_at = Instant::now() + STALL_TIMEOUT;
                    }
                }
            }
            // Disabled, recorder gone, or no bud worn (past the grace): end the
            // 0x58 stream.
            CaptureAction::Stop => {
                info!(
                    "[hires] stopping capture (enabled={}, recording={}, worn={})",
                    enabled, recording, worn
                );
                stop_capture(capture.take().unwrap(), &aacp).await;
                if worn_now {
                    // After a STOP the AirPods keep playing from one earbud only
                    // until the A2DP transport is reset (e.g. after leaving a call).
                    schedule_a2dp_reset(&addr);
                } else if !crate::utils::AppSettings::load().audio_off_when_not_wearing {
                    // Buds out and the card stays on: reset once a bud is back.
                    // When the card is being switched off instead, there's nothing
                    // to do: switching it back on creates a fresh transport.
                    reset_when_worn = true;
                }
                if let Some(prev) = old_convo_state.take() {
                    restore_conversation_detection(&aacp, prev).await;
                }
                status.reset();
                restarts = RestartPolicy::new(Instant::now());
                recorder_gone_since = None;
            }
            CaptureAction::Idle => {
                recorder_gone_since = None;
            }
        }

        // No bud worn past the grace period: park the virtual mic so apps (and
        // the default source) switch to another mic, matching the output that
        // the media controller switches away at the same moment.
        if !worn
            && capture.is_none()
            && shown
            && crate::utils::AppSettings::load().audio_off_when_not_wearing
        {
            info!(
                "[hires] no bud in ear; parking '{}' so apps use another mic",
                output::SOURCE_NAME
            );
            blocking(park_mic).await;
            shown = false;
        }

        // Once disabled and nothing is recording from the source, unload it. But
        // not while any app records from any microphone: removing one can crash
        // apps in a call (Discord), so wait for them to finish.
        if !enabled && !recording {
            if blocking(output::any_recorder).await.unwrap_or(true) {
                if !removal_deferred {
                    info!(
                        "[hires] hi-res mic turned off; '{}' is removed once no app is recording",
                        output::SOURCE_NAME
                    );
                    removal_deferred = true;
                }
            } else {
                break;
            }
        } else {
            removal_deferred = false;
        }
    }

    // Also without a capture: a restart after a stall may have failed.
    if let Some(prev) = old_convo_state.take() {
        restore_conversation_detection(&aacp, prev).await;
    }
    if let Some(c) = capture.take() {
        stop_capture(c, &aacp).await;
        // The AirPods are still connected (LibrePods is exiting, or the monitor
        // is being replaced): the STOP needs its A2DP reset like any other, or
        // they keep playing from one earbud. Done here rather than scheduled,
        // since the process may exit before a scheduled one runs.
        if aacp.is_connected() {
            tokio::time::sleep(A2DP_RESET_DELAY).await;
            let reset_addr = addr.clone();
            blocking(move || output::reset_a2dp(&reset_addr)).await;
        }
    }
    if let Some(fb) = fallback.take() {
        let connected = aacp.is_connected();
        let leave_addr = addr.clone();
        blocking(move || leave_fallback(fb, &leave_addr, connected)).await;
        if let Some(prev) = old_convo_state.take() {
            restore_conversation_detection(&aacp, prev).await;
        }
    }
    status.reset();
    blocking(output::restore_wireplumber_mic).await;

    // Turned off: unload the virtual mic (if no app is recording). Otherwise
    // (disconnected, or LibrePods exiting) keep it, and park it if the AirPods
    // stay away.
    let remove = !aacp.hires_mic_enabled();
    if let Some(generation) = blocking(move || leave_mic(remove)).await.flatten() {
        schedule_park(&tokio::runtime::Handle::current(), generation);
    }
}

/// The virtual mic was just created: make desktop volume controls pick up the
/// default source again (see card::refresh_default). That briefly switches the
/// default to another mic and back, which moves every app recording from the
/// default along with it, so it's skipped while anything records.
fn refresh_desktop_default_source(runtime: &tokio::runtime::Handle) {
    runtime.spawn(async {
        tokio::time::sleep(Duration::from_millis(1500)).await;
        let _ = tokio::task::spawn_blocking(|| {
            if output::any_recorder() {
                debug!("[hires] an app is recording; not refreshing the default source");
                return;
            }
            crate::audio::card::refresh_default(
                crate::audio::card::DefaultKind::Source,
                output::SOURCE_NAME,
            );
        })
        .await;
    });
}

// --- The virtual mic, shared by every AirPods connection --------------------
//
// Some apps crash when a microphone is added or removed while they record:
// Discord's voice engine aborts (in libpulse, from its mic volume control) on
// any source appearing or disappearing, even one it doesn't use. So the
// virtual mic is created once and then kept: across disconnects, with no bud
// worn, and across LibrePods restarts (a new run adopts the loaded module). It
// is only unloaded when the hi-res mic is turned off.
//
// While the AirPods can't deliver mic audio the mic is "parked": another mic
// becomes the default and apps pinned to ours are moved to it, then both are
// undone when the AirPods are back. Apps see an ordinary device switch.

/// After a disconnect, how long the mic stays as it is before it is parked. A
/// short drop (the AirPods reconnect right away) then changes nothing at all.
const DISCONNECT_PARK_DELAY: Duration = Duration::from_secs(15);
/// After switching the default mic, time for the session manager to move the
/// streams that follow the default before we look for the ones left behind.
const DEFAULT_SWITCH_SETTLE: Duration = Duration::from_millis(400);

struct SharedMic {
    /// None until the mic exists (feature off, or creation is waiting for apps
    /// to stop recording).
    vmic: Option<VirtualMic>,
    /// Some while parked.
    parked: Option<Parked>,
    /// The mic we tried to make the default when parking although ours stayed
    /// the default.
    refused: Option<String>,
    /// AirPods connection monitors using it (normally 0 or 1; briefly 2 while a
    /// reconnect replaces a stale connection).
    users: u32,
    /// Since when no AirPods connection uses it (None while one does, or if
    /// none ever did).
    idle_since: Option<Instant>,
    /// Bumped on every acquire, so a delayed park only acts on the release it
    /// was scheduled for.
    generation: u64,
}

/// Result of trying to make the virtual mic exist.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MicState {
    /// It exists; `created` if a new device was just added.
    Ready { created: bool },
    /// Not created because an app is recording right now, or may be (the sound
    /// server doesn't answer): a microphone appearing mid-call crashes some
    /// apps. Try again later.
    Deferred,
    /// The sound server refused or is unreachable.
    Failed,
}

/// What parking changed, to undo it when the AirPods are back.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
struct Parked {
    /// The mic made default while parked (only if ours was the default).
    default_set: Option<String>,
    /// Recorders still on our mic after the default switch (apps pinned to it)
    /// that were moved to the other mic.
    moved: Vec<output::Recorder>,
}

impl Parked {
    fn serialize(&self) -> String {
        let mut s = String::new();
        if let Some(d) = &self.default_set {
            s.push_str(&format!("default\t{d}\n"));
        }
        for r in &self.moved {
            s.push_str(&format!("moved\t{}\t{}\n", r.index, r.app.as_deref().unwrap_or("")));
        }
        s
    }

    fn parse(text: &str) -> Parked {
        let mut p = Parked::default();
        for line in text.lines() {
            let mut fields = line.splitn(3, '\t');
            match (fields.next(), fields.next(), fields.next()) {
                (Some("default"), Some(name), None) if !name.is_empty() => {
                    p.default_set = Some(name.to_string());
                }
                (Some("moved"), Some(index), app) => {
                    if let Ok(index) = index.parse() {
                        p.moved.push(output::Recorder {
                            index,
                            app: app.filter(|a| !a.is_empty()).map(str::to_string),
                        });
                    }
                }
                _ => {}
            }
        }
        p
    }
}

static SHARED_MIC: Mutex<SharedMic> = Mutex::new(SharedMic {
    vmic: None,
    parked: None,
    refused: None,
    users: 0,
    idle_since: None,
    generation: 0,
});

/// Parked state, kept on disk so it can still be undone by a later run. It is
/// in the state directory rather than next to the FIFO because it must outlive
/// the session: parking at shutdown makes another mic the default, and the
/// session manager remembers that default across a reboot. Without this file
/// the AirPods mic would then never become the default again by itself.
fn parked_path() -> String {
    let dir = std::env::var("XDG_STATE_HOME").unwrap_or_else(|_| {
        format!("{}/.local/state", std::env::var("HOME").unwrap_or_default())
    });
    format!("{dir}/librepods/hires-mic.parked")
}

/// Parked state saved by an earlier run or before the sound server restarted,
/// for a virtual mic that was created anew since. The default-mic switch can
/// still be undone. The moved recorders can't: their stream indices belong to
/// the old sound server and may now name other apps' streams.
fn carried_over(parked: Option<Parked>) -> Option<Parked> {
    let default_set = parked?.default_set?;
    Some(Parked {
        default_set: Some(default_set),
        moved: Vec::new(),
    })
}

fn load_parked() -> Option<Parked> {
    std::fs::read_to_string(parked_path())
        .ok()
        .map(|t| Parked::parse(&t))
}

fn save_parked(parked: Option<&Parked>) {
    match parked {
        Some(p) => {
            if let Err(e) = crate::utils::write_atomic(
                std::path::Path::new(&parked_path()),
                p.serialize().as_bytes(),
            ) {
                warn!("[hires] could not save the parked mic state: {}", e);
            }
        }
        None => {
            let _ = std::fs::remove_file(parked_path());
        }
    }
}

fn shared_mic() -> std::sync::MutexGuard<'static, SharedMic> {
    SHARED_MIC.lock().unwrap_or_else(|e| e.into_inner())
}

/// Send apps to another mic (see the section comment). Blocking.
fn park() -> Parked {
    let mut parked = Parked::default();
    let Some(fallback) = output::fallback_source(output::SOURCE_NAME) else {
        info!("[hires] no other microphone to switch apps to; leaving them on '{}'", output::SOURCE_NAME);
        return parked;
    };
    if output::default_source().as_deref() == Some(output::SOURCE_NAME) {
        parked.default_set = Some(fallback.clone());
        // Note it before switching: if we are killed right after the switch
        // (logout), the next run must know that it is to be undone.
        save_parked(Some(&parked));
        if output::set_default_source(&fallback) {
            info!("[hires] AirPods mic unavailable; default microphone is now {}", fallback);
            std::thread::sleep(DEFAULT_SWITCH_SETTLE);
        } else {
            warn!("[hires] could not make {} the default microphone", fallback);
            parked.default_set = None;
        }
    }
    let left = output::recorders_on(output::SOURCE_NAME);
    parked.moved = output::move_recorders(&left, &fallback);
    parked
}

/// Whether the mic still has to be parked. A parked state may be left from an
/// earlier run, and the default can come back to us behind our back: the
/// session manager picks another one when the mic chosen while parking is
/// unplugged, or isn't there yet at login. So a parked state only counts while
/// our mic isn't the default.
fn needs_parking(parked: bool, default_source: Option<&str>) -> bool {
    !parked || default_source == Some(output::SOURCE_NAME)
}

/// Whether to park again after our mic became the default once more. Not without
/// another mic to use, nor with the one the session manager refused last time:
/// this is checked every few seconds, and would go on for ever.
fn worth_parking_again(fallback: Option<&str>, refused: Option<&str>) -> bool {
    fallback.is_some() && fallback != refused
}

/// What to do with the default mic when unparking.
#[derive(Debug, PartialEq, Eq)]
enum DefaultOnUnpark {
    Restore,
    AlreadyOurs,
    /// The user picked another one meanwhile.
    Leave,
}

/// `fallback` is the mic made default by parking. If it was unplugged since, the
/// session manager chose the current default, not the user: restore ours then too.
fn default_on_unpark(
    current: Option<&str>,
    fallback: &str,
    fallback_missing: impl FnOnce() -> bool,
) -> DefaultOnUnpark {
    match current {
        Some(output::SOURCE_NAME) => DefaultOnUnpark::AlreadyOurs,
        Some(name) if name == fallback => DefaultOnUnpark::Restore,
        Some(_) if fallback_missing() => DefaultOnUnpark::Restore,
        _ => DefaultOnUnpark::Leave,
    }
}

/// Undo park(): restore our mic as the default (unless the user picked another
/// one meanwhile) and move the apps that were moved back. Blocking.
fn unpark(parked: &Parked) {
    if let Some(fallback) = &parked.default_set {
        let current = output::default_source();
        match default_on_unpark(current.as_deref(), fallback, || output::source_missing(fallback)) {
            DefaultOnUnpark::Restore => {
                if output::set_default_source(output::SOURCE_NAME) {
                    info!("[hires] AirPods mic back; it's the default microphone again");
                }
            }
            DefaultOnUnpark::AlreadyOurs => {}
            DefaultOnUnpark::Leave => {
                info!("[hires] default microphone was changed meanwhile; leaving it");
            }
        }
    }
    if !parked.moved.is_empty() {
        output::move_recorders(&parked.moved, output::SOURCE_NAME);
    }
}

/// Make sure the virtual mic exists: keep the current one, adopt one left
/// loaded by an earlier run, or create it. Never creates it while an app is
/// recording. Blocking; call with the lock held.
fn ensure_mic(mic: &mut SharedMic, description: &str) -> MicState {
    if mic.vmic.is_some() {
        // If it's parked it stays parked: the monitor unparks it once a bud
        // is worn (see monitor_loop).
        return MicState::Ready { created: false };
    }
    match VirtualMic::adopt(description) {
        Adopted::Mic(vmic) => {
            // An earlier run may have parked the mic; keep that state so the
            // monitor can undo it once a bud is worn.
            mic.vmic = Some(vmic);
            mic.parked = load_parked();
            return MicState::Ready { created: false };
        }
        Adopted::Nothing => {}
        Adopted::NotNow => return MicState::Deferred,
    }
    if output::any_recorder() {
        return MicState::Deferred;
    }
    let Some(vmic) = VirtualMic::open(ELD_SAMPLE_RATE, ELD_CHANNELS as u8, description) else {
        return MicState::Failed;
    };
    // For a freshly created mic (after a reboot or logout) only the default-mic
    // switch of an earlier park is left to undo.
    mic.vmic = Some(vmic);
    mic.parked = carried_over(load_parked());
    save_parked(mic.parked.as_ref());
    MicState::Ready { created: true }
}

/// Register an AirPods connection as a user of the virtual mic and make sure
/// the mic exists (see ensure_mic). Blocking.
fn acquire_mic(description: &str) -> MicState {
    let mut mic = shared_mic();
    mic.users += 1;
    mic.idle_since = None;
    mic.generation += 1;
    let state = ensure_mic(&mut mic, description);
    if state == MicState::Deferred {
        info!(
            "[hires] an app is recording; '{}' is created once it stops \
             (apps can crash when a microphone appears during a call)",
            output::SOURCE_NAME
        );
    }
    state
}

/// True if the mic exists and is parked. Blocking.
fn mic_is_parked() -> bool {
    let mic = shared_mic();
    mic.vmic.is_some() && mic.parked.is_some()
}

/// Park the mic now (no bud worn, or LibrePods exiting). Blocking.
fn park_mic() {
    park_shared(&mut shared_mic());
}

/// Park the mic unless it is parked already. Returns whether it had to be.
/// Blocking; call with the lock held.
fn park_shared(mic: &mut SharedMic) -> bool {
    if mic.vmic.is_none() {
        return false;
    }
    if !needs_parking(mic.parked.is_some(), output::default_source().as_deref()) {
        mic.refused = None;
        return false;
    }
    if mic.parked.is_some()
        && !worth_parking_again(
            output::fallback_source(output::SOURCE_NAME).as_deref(),
            mic.refused.as_deref(),
        )
    {
        return false;
    }
    let mut parked = park();
    mic.refused = None;
    if let Some(chosen) = &parked.default_set
        && output::default_source().as_deref() == Some(output::SOURCE_NAME)
    {
        warn!("[hires] the system didn't accept {} as the default microphone", chosen);
        mic.refused = Some(chosen.clone());
    }
    if let Some(earlier) = mic.parked.take() {
        parked.default_set = parked.default_set.or(earlier.default_set);
        for recorder in earlier.moved {
            if !parked.moved.contains(&recorder) {
                parked.moved.push(recorder);
            }
        }
    }
    save_parked(Some(&parked));
    mic.parked = Some(parked);
    true
}

/// Unpark the mic (a bud is back in). Blocking.
fn unpark_mic() {
    let mut mic = shared_mic();
    if let Some(parked) = mic.parked.take() {
        unpark(&parked);
        save_parked(None);
    }
}

/// An AirPods connection's monitor is done with the mic. With `remove` (the
/// hi-res mic was turned off) the mic is unloaded, unless an app is recording
/// from any microphone: removing one mid-call crashes some apps, so it is kept
/// (and removed by a later run or toggle). Returns the generation to schedule
/// a park for if the mic was kept. Blocking.
fn leave_mic(remove: bool) -> Option<u64> {
    let mut mic = shared_mic();
    mic.users = mic.users.saturating_sub(1);
    if mic.users == 0 {
        mic.idle_since = Some(Instant::now());
    }
    if remove && mic.users == 0 {
        if !output::any_recorder() {
            remove_mic(&mut mic);
            return None;
        }
        info!(
            "[hires] an app is recording; keeping '{}' loaded for now",
            output::SOURCE_NAME
        );
    }
    mic.vmic.is_some().then_some(mic.generation)
}

/// Park the mic after DISCONNECT_PARK_DELAY unless an AirPods connection took
/// it meanwhile (the AirPods are gone, or never showed up after startup).
fn schedule_park(runtime: &tokio::runtime::Handle, generation: u64) {
    runtime.spawn(async move {
        tokio::time::sleep(DISCONNECT_PARK_DELAY).await;
        let _ = tokio::task::spawn_blocking(move || {
            let mut mic = shared_mic();
            if mic.users > 0 || mic.generation != generation {
                return;
            }
            if park_shared(&mut mic) {
                info!("[hires] no AirPods connected; apps use another microphone");
            }
        })
        .await;
    });
}

/// Unload the virtual mic. Blocking; call with the lock held.
fn remove_mic(mic: &mut SharedMic) {
    info!("[hires] hi-res mic turned off; removing '{}'", output::SOURCE_NAME);
    drop(mic.vmic.take());
    // A module left by an earlier run that was never adopted.
    output::unload_leftover_modules();
    mic.parked = None;
    save_parked(None);
}

/// The source is missing: pipewire-pulse restarted and dropped it, or it was
/// never created (apps were recording). Create a new one, unless an app is
/// recording now. An old module index belongs to the dead server (and may now
/// name someone else's module), so it's forgotten rather than unloaded.
/// Blocking.
fn recreate_mic(description: &str) -> MicState {
    recreate_shared(&mut shared_mic(), description)
}

/// See recreate_mic. Blocking; call with the lock held.
fn recreate_shared(mic: &mut SharedMic, description: &str) -> MicState {
    if output::any_recorder() {
        return MicState::Deferred;
    }
    let Some(fresh) = VirtualMic::open(ELD_SAMPLE_RATE, ELD_CHANNELS as u8, description) else {
        return MicState::Failed;
    };
    // If it was parked it still is: the default mic is the one parking chose,
    // and that is to be undone once a bud is worn.
    let old_parked = match mic.vmic.replace(fresh) {
        Some(stale) => {
            std::mem::forget(stale);
            mic.parked.take()
        }
        None => load_parked(),
    };
    mic.parked = carried_over(old_parked);
    save_parked(mic.parked.as_ref());
    MicState::Ready { created: true }
}

/// The hi-res mic is enabled but no AirPods are connected (LibrePods just
/// started, or the feature was just switched on): have the virtual mic ready
/// now rather than at the first connection, which may well happen in the
/// middle of a call. Also takes care of a mic left unparked by a run that
/// crashed: if no AirPods show up, it is parked so apps don't record silence.
/// False if the mic doesn't exist yet (an app is recording, or the sound
/// server isn't reachable).
pub async fn prepare_idle_mic(runtime: &tokio::runtime::Handle) -> bool {
    let checked = blocking(|| {
        let mut mic = shared_mic();
        if mic.users > 0 {
            return None; // a connection's monitor looks after it
        }
        let description = idle_mic_description();
        // The sound server may have restarted and dropped it.
        let state = if mic.vmic.is_some() && output::source_missing(output::SOURCE_NAME) {
            recreate_shared(&mut mic, &description)
        } else {
            ensure_mic(&mut mic, &description)
        };
        // Its first DISCONNECT_PARK_DELAY is left to the AirPods to (re)connect.
        let idle_for = mic.idle_since.get_or_insert_with(Instant::now).elapsed();
        if matches!(state, MicState::Ready { .. })
            && idle_for >= DISCONNECT_PARK_DELAY
            && park_shared(&mut mic)
        {
            info!("[hires] no AirPods connected; apps use another microphone");
        }
        Some(state)
    })
    .await
    .flatten();
    match checked {
        None => true,
        Some(MicState::Ready { created }) => {
            if created {
                refresh_desktop_default_source(runtime);
            }
            true
        }
        Some(MicState::Deferred | MicState::Failed) => false,
    }
}

/// Look after the virtual mic for as long as LibrePods runs, whenever no AirPods
/// connection does. It is created as early as possible, again after the sound
/// server dropped it, and it never stays the default while nothing feeds it.
pub async fn look_after_idle_mic() {
    /// While the mic exists there is little to do.
    const CHECK_INTERVAL: Duration = Duration::from_secs(5);
    /// Waiting for an app to stop recording or for the sound server.
    const RETRY_INTERVAL: Duration = Duration::from_secs(2);

    let runtime = tokio::runtime::Handle::current();
    if !enabled_by_config() {
        remove_idle_mic().await;
    }
    let mut waiting_logged = false;
    loop {
        let ready = !enabled_by_config() || prepare_idle_mic(&runtime).await;
        if ready {
            waiting_logged = false;
        } else if !waiting_logged {
            info!(
                "[hires] can't create the microphone yet (an app is recording, or the \
                 sound server isn't ready); retrying until it works"
            );
            waiting_logged = true;
        }
        tokio::time::sleep(if ready { CHECK_INTERVAL } else { RETRY_INTERVAL }).await;
    }
}

/// The hi-res mic is disabled and no AirPods are connected: unload the virtual
/// mic (also one left loaded by an earlier run), unless an app is recording.
pub async fn remove_idle_mic() {
    blocking(|| {
        let mut mic = shared_mic();
        if mic.users > 0 {
            return; // the connection's monitor removes it
        }
        if mic.vmic.is_none() && !output::leftover_module_loaded() {
            return;
        }
        if output::any_recorder() {
            info!(
                "[hires] an app is recording; keeping '{}' loaded for now",
                output::SOURCE_NAME
            );
            return;
        }
        remove_mic(&mut mic);
    })
    .await;
}

/// Name for a mic created before any AirPods connected: after the first known
/// AirPods, like HiResMic::start does for a connection.
fn idle_mic_description() -> String {
    use crate::devices::enums::{DeviceData, DeviceType};
    let devices: std::collections::HashMap<String, DeviceData> =
        std::fs::read_to_string(crate::utils::get_devices_path())
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
    devices
        .iter()
        .filter(|(mac, d)| d.type_ == DeviceType::AirPods && !d.name.trim().is_empty() && d.name != **mac)
        .map(|(_, d)| d.name.trim().to_string())
        .min() // deterministic if there are several
        .unwrap_or_else(|| "AirPods".to_string())
}

/// LibrePods is exiting: keep the virtual mic loaded (the next run adopts it)
/// but send apps to another mic, since nothing will feed this one.
pub fn park_on_exit() {
    park_mic();
    output::restore_wireplumber_mic();
}

async fn blocking<T: Send + 'static>(f: impl FnOnce() -> T + Send + 'static) -> Option<T> {
    tokio::task::spawn_blocking(f).await.ok()
}

/// Turn conversation awareness back on after a capture. If the AirPods are
/// already gone (disconnected mid-capture), remember it so the next connection
/// restores it; the setting lives on the AirPods and would otherwise stay off.
async fn restore_conversation_detection(aacp: &AACPManager, enabled: bool) {
    if aacp.take_convo_user_changed() {
        info!("[hires] conversation awareness was changed by the user; not restoring it");
        set_convo_restore_pending(false);
        return;
    }
    let restored = aacp.set_conversation_detection(enabled).await;
    if !restored && enabled {
        info!("[hires] AirPods gone; will restore conversation awareness on next connect");
    }
    set_convo_restore_pending(!restored && enabled);
}

fn set_convo_restore_pending(pending: bool) {
    if crate::utils::AppSettings::load().convo_restore_pending != pending {
        crate::utils::AppSettings::update(|s| s.convo_restore_pending = pending);
    }
}

async fn start_capture(aacp: &AACPManager, addr: &str, status: &MicStatus) -> Option<Capture> {
    let decoder = EldDecoder::new()?;
    let output = Output::open(ELD_SAMPLE_RATE, ELD_CHANNELS as u8)?;

    let rx = aacp.take_audio_channel().await;
    // Start the stall grace period now; the device should deliver SDUs (which
    // refresh this) well within STALL_TIMEOUT.
    status.start_stall_timer();
    let decode_thread = spawn_decode_thread(rx, decoder, output, status.clone());

    if let Err(e) = aacp.send_start_audio().await {
        error!("failed to send 0x58 START: {}", e);
        aacp.clear_audio_channel().await;
        return None;
    }
    info!("[aacp] microphone stream started");

    // No A2DP reset after START: playback keeps working in both buds when the
    // mic stream starts (tested with AirPods Pro, model A3063). Only STOP needs
    // one.
    let _ = addr;

    Some(Capture {
        decode_thread: Some(decode_thread),
    })
}

// Reset the A2DP transport shortly after a 0x58 STOP: afterwards the AirPods
// play from one earbud only until the transport is reset (see
// output::reset_a2dp).
//
// Coalesced: requests close together run one reset, after the last of them.
fn schedule_a2dp_reset(addr: &str) {
    let now = Instant::now();
    {
        let mut pending = RESET_AT.lock().unwrap_or_else(|e| e.into_inner());
        let already_pending = pending.is_some();
        // (deadline, time of the latest START/STOP that asked for it)
        *pending = Some((now + A2DP_RESET_DELAY, now));
        if already_pending {
            debug!("[hires] A2DP reset already pending; pushed back");
            return;
        }
    }
    let reset_addr = addr.to_string();
    tokio::spawn(async move {
        let requested_at = loop {
            let pending = *RESET_AT.lock().unwrap_or_else(|e| e.into_inner());
            let Some((deadline, requested_at)) = pending else { return };
            let now = Instant::now();
            if now >= deadline {
                *RESET_AT.lock().unwrap_or_else(|e| e.into_inner()) = None;
                break requested_at;
            }
            tokio::time::sleep(deadline - now).await;
        };
        // The card was switched back on after the request (a bud went back in):
        // that already created a fresh transport, so no reset is needed.
        if crate::audio::card::activated_since(requested_at) {
            info!("[hires] A2DP was just re-activated; no reset needed");
            return;
        }
        let _ = tokio::task::spawn_blocking(move || output::reset_a2dp(&reset_addr)).await;
    });
}

/// Pending A2DP reset: (when to run it, when it was last requested).
static RESET_AT: Mutex<Option<(Instant, Instant)>> = Mutex::new(None);

async fn stop_capture(mut capture: Capture, aacp: &AACPManager) {
    if let Err(e) = aacp.send_stop_audio().await {
        warn!("failed to send 0x58 STOP: {}", e);
    }
    aacp.clear_audio_channel().await;

    if let Some(handle) = capture.decode_thread.take() {
        let _ = tokio::task::spawn_blocking(move || handle.join()).await;
    }
    // The A2DP reset after a STOP is scheduled by the caller (monitor_loop): a
    // stall restart (STOP immediately followed by START) doesn't need one.
}

fn spawn_decode_thread(
    mut rx: mpsc::Receiver<Vec<u8>>,
    mut decoder: EldDecoder,
    mut output: Output,
    status: MicStatus,
) -> JoinHandle<()> {
    std::thread::Builder::new()
        .name("hires-decode".into())
        .spawn(move || {
            let mut frames: u64 = 0;
            let mut errors: u64 = 0;
            let mut env: f32 = 0.0;
            let mut pcm: Vec<i16> = Vec::with_capacity(4096);
            let started = Instant::now();
            let mut report_at: Option<Instant> = Some(started);
            let mut got_audio = false;

            while let Some(sdu) = rx.blocking_recv() {
                if !got_audio {
                    got_audio = true;
                    info!(
                        "[audio] first mic audio {}ms after START",
                        started.elapsed().as_millis()
                    );
                }
                pcm.clear();
                aacp_audio::demux_type58(&sdu, |_, au| match decoder.decode(au, &mut pcm) {
                    Some(_) => frames += 1,
                    None => {
                        // insert a silent frame
                        errors += 1;
                        pcm.resize(pcm.len() + ELD_FRAME_SAMPLES * ELD_CHANNELS as usize, 0);
                    }
                });

                let peak = if pcm.is_empty() {
                    0.0
                } else {
                    match output.write(&pcm) {
                        Ok(peak) => peak,
                        Err(()) => {
                            warn!("hi-res output broke; stopping decode loop");
                            break;
                        }
                    }
                };

                env = if peak >= env {
                    peak
                } else {
                    env * LEVEL_RELEASE
                };
                status.set_level(env);

                if frames > 0 && frames % 400 == 0 {
                    let secs = frames as f64 * ELD_FRAME_SAMPLES as f64 / ELD_SAMPLE_RATE as f64;
                    // Real time it took to receive the last 400 frames: well
                    // above their audio length means the link is losing audio.
                    let now = Instant::now();
                    let wall = report_at.map(|t| now - t);
                    report_at = Some(now);
                    let (max_gap, late, dropped, skipped) = status.take_link_stats();
                    info!(
                        "[audio] {} frames ({:.0}s), {} errors, level {:.2}; last 400 in {}, \
                         max SDU gap {}ms, {} late, {} dropped, \
                         {} skipped AUs",
                        frames,
                        secs,
                        errors,
                        env,
                        wall.map_or("-".to_string(), |w| format!("{:.1}s", w.as_secs_f64())),
                        max_gap.as_millis(),
                        late,
                        dropped,
                        skipped
                    );
                }
            }
            status.set_level(0.0);
            // What came after the last report, before the next capture resets it.
            let (max_gap, late, dropped, skipped) = status.take_link_stats();
            info!(
                "[audio] hi-res decode loop ended ({} frames, {} errors); since the last \
                 report: max SDU gap {}ms, {} late, {} dropped, {} skipped AUs",
                frames,
                errors,
                max_gap.as_millis(),
                late,
                dropped,
                skipped
            );
        })
        .expect("failed to spawn hires-decode thread")
}

#[cfg(test)]
mod tests {
    use super::{
        FIRST_AUDIO_TIMEOUT, MAX_FAILED_RESTARTS, MicStatus, RestartPolicy, SLOW_RETRY,
        STALL_TIMEOUT, CaptureAction, DefaultOnUnpark, Parked, capture_action, carried_over, default_on_unpark,
        needs_parking, worth_parking_again,
    };
    use crate::audio::output::SOURCE_NAME;
    use crate::audio::output::Recorder;

    #[test]
    fn parked_state_round_trips() {
        let parked = Parked {
            default_set: Some("alsa_input.usb-mic.mono-fallback".into()),
            moved: vec![
                Recorder { index: 117144, app: Some("WEBRTC VoiceEngine".into()) },
                Recorder { index: 7, app: None },
            ],
        };
        assert_eq!(Parked::parse(&parked.serialize()), parked);
        assert_eq!(Parked::parse(""), Parked::default());
        assert_eq!(Parked::parse("garbage\nmoved\tx\tapp\n"), Parked::default());
    }

    #[test]
    fn only_the_default_switch_survives_a_new_mic() {
        let parked = Parked {
            default_set: Some("alsa_input.usb-mic.mono-fallback".into()),
            moved: vec![Recorder { index: 7, app: Some("app".into()) }],
        };
        let kept = carried_over(Some(parked)).expect("default switch is kept");
        assert_eq!(kept.default_set.as_deref(), Some("alsa_input.usb-mic.mono-fallback"));
        assert!(kept.moved.is_empty());
        // Nothing to undo: not parked any more.
        let moved_only = Parked {
            default_set: None,
            moved: vec![Recorder { index: 7, app: None }],
        };
        assert_eq!(carried_over(Some(moved_only)), None);
        assert_eq!(carried_over(None), None);
    }

    #[test]
    fn an_old_parked_state_is_not_trusted_over_the_real_default() {
        // Normal: nothing parked yet.
        assert!(needs_parking(false, Some(SOURCE_NAME)));
        assert!(needs_parking(false, Some("webcam")));
        // Parked and apps really are on another mic: nothing to do.
        assert!(!needs_parking(true, Some("webcam")));
        // 2026-12-23: parked by the run before, but the webcam wasn't there yet
        // at login and our silent mic became the default.
        assert!(needs_parking(true, Some(SOURCE_NAME)));
        // Can't tell: leave it alone.
        assert!(!needs_parking(true, None));

        // But not over and over with a mic the system doesn't accept.
        assert!(worth_parking_again(Some("webcam"), None));
        assert!(!worth_parking_again(Some("jack"), Some("jack")));
        assert!(worth_parking_again(Some("webcam"), Some("jack")));
        assert!(!worth_parking_again(None, None));
    }

    #[test]
    fn unparking_restores_the_default_unless_the_user_changed_it() {
        use DefaultOnUnpark::*;
        assert_eq!(default_on_unpark(Some("webcam"), "webcam", || false), Restore);
        assert_eq!(default_on_unpark(Some(SOURCE_NAME), "webcam", || false), AlreadyOurs);
        // Another mic was picked while the webcam was still there.
        assert_eq!(default_on_unpark(Some("headset"), "webcam", || false), Leave);
        // The webcam was unplugged: the session manager picked the headset.
        assert_eq!(default_on_unpark(Some("headset"), "webcam", || true), Restore);
        assert_eq!(default_on_unpark(None, "webcam", || true), Leave);
    }

    #[test]
    fn starts_only_when_enabled_recording_and_worn() {
        assert_eq!(capture_action(true, true, true, false, false), CaptureAction::Start);
        assert_eq!(capture_action(false, true, true, false, false), CaptureAction::Idle);
        assert_eq!(capture_action(true, false, true, false, false), CaptureAction::Idle);
        // Both buds out: an app holding the mic must not start the 0x58 stream.
        assert_eq!(capture_action(true, true, false, false, false), CaptureAction::Idle);
    }

    #[test]
    fn buds_out_stops_and_never_restarts() {
        assert_eq!(capture_action(true, true, false, true, true), CaptureAction::Stop);
        assert_eq!(capture_action(true, true, false, true, false), CaptureAction::Stop);
    }

    #[test]
    fn app_closing_mic_or_disabling_stops() {
        // Leaving a call: recorder gone, buds still in.
        assert_eq!(capture_action(true, false, true, true, false), CaptureAction::Stop);
        // Feature disabled mid-capture.
        assert_eq!(capture_action(false, true, true, true, false), CaptureAction::Stop);
    }

    #[test]
    fn a_stalled_stream_is_retried_slowly_but_for_ever() {
        use std::time::{Duration, Instant};
        let start = Instant::now();
        let mut policy = RestartPolicy::new(start);
        // Stalled for an hour, checked every 100 ms.
        let tried: Vec<Duration> = (0..36_000)
            .map(|i| Duration::from_millis(100 * i))
            .filter(|t| policy.restart_due(start + *t, 1))
            .collect();
        assert_eq!(tried[0], Duration::ZERO);
        assert!(tried[MAX_FAILED_RESTARTS as usize - 1] <= Duration::from_secs(10));
        let gaps: Vec<Duration> = tried.windows(2).map(|w| w[1] - w[0]).collect();
        assert!(gaps[MAX_FAILED_RESTARTS as usize - 1..].iter().all(|g| *g == SLOW_RETRY));
        assert!(tried.len() > 55, "gave up after {} tries", tried.len());
    }

    #[test]
    fn a_change_ends_the_slow_retries() {
        use std::time::{Duration, Instant};
        let start = Instant::now();
        let at = |s| start + Duration::from_secs(s);
        let mut policy = RestartPolicy::new(start);
        for s in [0, 5, 10] {
            assert!(policy.restart_due(at(s), 1));
        }
        assert!(!policy.restart_due(at(20), 1));
        // The phone let go of the AirPods, or a bud was moved.
        assert!(policy.restart_due(at(21), 2));
        assert_eq!(policy.failed, 1);
    }

    #[test]
    fn missing_stamps_count_as_skipped_units() {
        // One SDU: 22-byte header, then an empty AU for each stamp.
        let sdu = |stamps: &[u32]| {
            let mut sdu = vec![0; 22];
            for stamp in stamps {
                sdu.extend_from_slice(&stamp.to_le_bytes());
                sdu.push(0);
            }
            sdu
        };
        let status = MicStatus::new();
        status.mark_sdu(&sdu(&[u32::MAX - 179, 0, 180]));
        assert_eq!(status.take_link_stats().3, 0, "contiguous across the wrap");
        status.mark_sdu(&sdu(&[180 * 4, 180 * 5]));
        assert_eq!(status.take_link_stats().3, 2, "gap between SDUs");
        status.mark_sdu(&sdu(&[0, 180]));
        assert_eq!(status.take_link_stats().3, 0, "going backwards");
        status.start_stall_timer();
        status.mark_sdu(&sdu(&[180 * 100]));
        assert_eq!(status.take_link_stats().3, 0, "a new capture");
        status.mark_sdu(&sdu(&[180 * 105]));
        status.start_stall_timer();
        status.mark_sdu(&sdu(&[180 * 200]));
        assert_eq!(status.take_link_stats().3, 0, "left over from the previous capture");
    }

    #[test]
    fn a_new_stream_gets_longer_to_deliver_its_first_audio() {
        use std::time::Instant;
        let status = MicStatus::new();
        assert_eq!(status.stalled_for(), None);
        status.start_stall_timer();
        let ago = Instant::now() - (STALL_TIMEOUT + FIRST_AUDIO_TIMEOUT) / 2;
        *status.last_sdu.lock().unwrap() = Some(ago);
        assert_eq!(status.stalled_for(), None);
        // The same silence after audio had been arriving is a stall.
        status.mark_sdu(&[]);
        *status.last_sdu.lock().unwrap() = Some(ago);
        assert!(status.stalled_for().is_some());
    }

    #[test]
    fn stall_restarts_only_while_capturing_and_worn() {
        assert_eq!(capture_action(true, true, true, true, true), CaptureAction::Restart);
        assert_eq!(capture_action(true, true, true, true, false), CaptureAction::Keep);
    }
}
