use crate::devices::airpods::AirPodsInformation;
use crate::devices::enums::{DeviceData, DeviceInformation, DeviceType};
use crate::utils::get_devices_path;
use bluer::{
    Address, AddressType, Error, Result,
    l2cap::{SeqPacket, Socket, SocketAddr},
};
use log::{debug, error, info, warn};
use serde::{Deserialize, Serialize};
use serde_json;
use std::collections::HashMap;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;
use tokio::sync::{Mutex, Notify, mpsc, watch};
use tokio::task::JoinSet;
use tokio::time::{Instant, sleep};

const PSM: u16 = 0x1001;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const POLL_INTERVAL: Duration = Duration::from_millis(200);
const HEADER_BYTES: [u8; 4] = [0x04, 0x00, 0x04, 0x00];

/// L2CAP recv buffer. 0x58 hi-res audio SDUs can exceed 1 KB; SOCK_SEQPACKET
/// silently truncates an undersized buffer, so this must comfortably exceed the
/// largest SDU
const RECV_BUF_LEN: usize = 4096;

/// 0x58 microphone-stream control packets (include the 04 00 04 00 header).
const AACP_START_AUDIO: [u8; 19] = [
    0x04, 0x00, 0x04, 0x00, 0x58, 0x00, 0x00, 0x00, 0x09, 0x00, 0x00, 0x01, 0x82, 0x00, 0x00, 0x00,
    0x04, 0x96, 0x00,
];
const AACP_STOP_AUDIO: [u8; 12] = [
    0x04, 0x00, 0x04, 0x00, 0x58, 0x00, 0x00, 0x00, 0x02, 0x00, 0x03, 0x01,
];

/// Bound for the audio SDU forwarding channel. Realtime: if the decoder falls
/// behind we drop SDUs (a brief glitch) rather than back-pressure the L2CAP
/// recv loop, which would stall control traffic too.
const AUDIO_CHANNEL_CAP: usize = 256;

pub mod opcodes {
    pub const SET_FEATURE_FLAGS: u8 = 0x4D;
    pub const REQUEST_NOTIFICATIONS: u8 = 0x0F;
    pub const BATTERY_INFO: u8 = 0x04;
    pub const CONTROL_COMMAND: u8 = 0x09;
    pub const EAR_DETECTION: u8 = 0x06;
    pub const CONVERSATION_AWARENESS: u8 = 0x4B;
    pub const INFORMATION: u8 = 0x1D;
    pub const RENAME: u8 = 0x1A;
    pub const PROXIMITY_KEYS_REQ: u8 = 0x30;
    pub const PROXIMITY_KEYS_RSP: u8 = 0x31;
    pub const STEM_PRESS: u8 = 0x19;
    pub const EQ_DATA: u8 = 0x53;
    pub const CONNECTED_DEVICES: u8 = 0x2E;
    pub const AUDIO_SOURCE: u8 = 0x0E;
    pub const SMART_ROUTING: u8 = 0x10;
    pub const SMART_ROUTING_RESP: u8 = 0x11;
    pub const SEND_CONNECTED_MAC: u8 = 0x14;
    pub const HEADTRACKING: u8 = 0x17;
    pub const TIPI_3: u8 = 0x0C;
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct ControlCommandStatus {
    pub identifier: ControlCommandIdentifiers,
    pub value: Vec<u8>,
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ControlCommandIdentifiers {
    MicMode = 0x01,
    ButtonSendMode = 0x05,
    VoiceTrigger = 0x12,
    SingleClickMode = 0x14,
    DoubleClickMode = 0x15,
    ClickHoldMode = 0x16,
    DoubleClickInterval = 0x17,
    ClickHoldInterval = 0x18,
    ListeningModeConfigs = 0x1A,
    OneBudAncMode = 0x1B,
    CrownRotationDirection = 0x1C,
    ListeningMode = 0x0D,
    AutoAnswerMode = 0x1E,
    ChimeVolume = 0x1F,
    VolumeSwipeInterval = 0x23,
    CallManagementConfig = 0x24,
    VolumeSwipeMode = 0x25,
    AdaptiveVolumeConfig = 0x26,
    SoftwareMuteConfig = 0x27,
    ConversationDetectConfig = 0x28,
    Ssl = 0x29,
    HearingAid = 0x2C,
    AutoAncStrength = 0x2E,
    HpsGainSwipe = 0x2F,
    HrmState = 0x30,
    InCaseToneConfig = 0x31,
    SiriMultitoneConfig = 0x32,
    HearingAssistConfig = 0x33,
    AllowOffOption = 0x34,
    StemConfig = 0x39,
    SleepDetectionConfig = 0x35,
    AllowAutoConnect = 0x36,
    EarDetectionConfig = 0x0A,
    AutomaticConnectionConfig = 0x20,
    OwnsConnection = 0x06,
}

impl ControlCommandIdentifiers {
    fn from_u8(value: u8) -> Option<Self> {
        match value {
            0x01 => Some(Self::MicMode),
            0x05 => Some(Self::ButtonSendMode),
            0x12 => Some(Self::VoiceTrigger),
            0x14 => Some(Self::SingleClickMode),
            0x15 => Some(Self::DoubleClickMode),
            0x16 => Some(Self::ClickHoldMode),
            0x17 => Some(Self::DoubleClickInterval),
            0x18 => Some(Self::ClickHoldInterval),
            0x1A => Some(Self::ListeningModeConfigs),
            0x1B => Some(Self::OneBudAncMode),
            0x1C => Some(Self::CrownRotationDirection),
            0x0D => Some(Self::ListeningMode),
            0x1E => Some(Self::AutoAnswerMode),
            0x1F => Some(Self::ChimeVolume),
            0x23 => Some(Self::VolumeSwipeInterval),
            0x24 => Some(Self::CallManagementConfig),
            0x25 => Some(Self::VolumeSwipeMode),
            0x26 => Some(Self::AdaptiveVolumeConfig),
            0x27 => Some(Self::SoftwareMuteConfig),
            0x28 => Some(Self::ConversationDetectConfig),
            0x29 => Some(Self::Ssl),
            0x2C => Some(Self::HearingAid),
            0x2E => Some(Self::AutoAncStrength),
            0x2F => Some(Self::HpsGainSwipe),
            0x30 => Some(Self::HrmState),
            0x31 => Some(Self::InCaseToneConfig),
            0x32 => Some(Self::SiriMultitoneConfig),
            0x33 => Some(Self::HearingAssistConfig),
            0x34 => Some(Self::AllowOffOption),
            0x39 => Some(Self::StemConfig),
            0x35 => Some(Self::SleepDetectionConfig),
            0x36 => Some(Self::AllowAutoConnect),
            0x0A => Some(Self::EarDetectionConfig),
            0x20 => Some(Self::AutomaticConnectionConfig),
            0x06 => Some(Self::OwnsConnection),
            _ => None,
        }
    }
}

impl std::fmt::Display for ControlCommandIdentifiers {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let name = match self {
            ControlCommandIdentifiers::MicMode => "Mic Mode",
            ControlCommandIdentifiers::ButtonSendMode => "Button Send Mode",
            ControlCommandIdentifiers::VoiceTrigger => "Voice Trigger",
            ControlCommandIdentifiers::SingleClickMode => "Single Click Mode",
            ControlCommandIdentifiers::DoubleClickMode => "Double Click Mode",
            ControlCommandIdentifiers::ClickHoldMode => "Click Hold Mode",
            ControlCommandIdentifiers::DoubleClickInterval => "Double Click Interval",
            ControlCommandIdentifiers::ClickHoldInterval => "Click Hold Interval",
            ControlCommandIdentifiers::ListeningModeConfigs => "Listening Mode Configs",
            ControlCommandIdentifiers::OneBudAncMode => "One Bud ANC Mode",
            ControlCommandIdentifiers::CrownRotationDirection => "Crown Rotation Direction",
            ControlCommandIdentifiers::ListeningMode => "Listening Mode",
            ControlCommandIdentifiers::AutoAnswerMode => "Auto Answer Mode",
            ControlCommandIdentifiers::ChimeVolume => "Chime Volume",
            ControlCommandIdentifiers::VolumeSwipeInterval => "Volume Swipe Interval",
            ControlCommandIdentifiers::CallManagementConfig => "Call Management Config",
            ControlCommandIdentifiers::VolumeSwipeMode => "Volume Swipe Mode",
            ControlCommandIdentifiers::AdaptiveVolumeConfig => "Adaptive Volume Config",
            ControlCommandIdentifiers::SoftwareMuteConfig => "Software Mute Config",
            ControlCommandIdentifiers::ConversationDetectConfig => "Conversation Detect Config",
            ControlCommandIdentifiers::Ssl => "SSL",
            ControlCommandIdentifiers::HearingAid => "Hearing Aid",
            ControlCommandIdentifiers::AutoAncStrength => "Auto ANC Strength",
            ControlCommandIdentifiers::HpsGainSwipe => "HPS Gain Swipe",
            ControlCommandIdentifiers::HrmState => "HRM State",
            ControlCommandIdentifiers::InCaseToneConfig => "In Case Tone Config",
            ControlCommandIdentifiers::SiriMultitoneConfig => "Siri Multitone Config",
            ControlCommandIdentifiers::HearingAssistConfig => "Hearing Assist Config",
            ControlCommandIdentifiers::AllowOffOption => "Allow Off Option",
            ControlCommandIdentifiers::StemConfig => "Stem Config",
            ControlCommandIdentifiers::SleepDetectionConfig => "Sleep Detection Config",
            ControlCommandIdentifiers::AllowAutoConnect => "Allow Auto Connect",
            ControlCommandIdentifiers::EarDetectionConfig => "Ear Detection Config",
            ControlCommandIdentifiers::AutomaticConnectionConfig => "Automatic Connection Config",
            ControlCommandIdentifiers::OwnsConnection => "Owns Connection",
        };
        write!(f, "{}", name)
    }
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Hash)]
pub enum ProximityKeyType {
    Irk = 0x01,
    EncKey = 0x04,
}

impl ProximityKeyType {
    fn from_u8(value: u8) -> Option<Self> {
        match value {
            0x01 => Some(Self::Irk),
            0x04 => Some(Self::EncKey),
            _ => None,
        }
    }
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StemPressType {
    SinglePress = 0x05,
    DoublePress = 0x06,
    TriplePress = 0x07,
    LongPress = 0x08,
}

impl StemPressType {
    fn from_u8(value: u8) -> Option<Self> {
        match value {
            0x05 => Some(Self::SinglePress),
            0x06 => Some(Self::DoublePress),
            0x07 => Some(Self::TriplePress),
            0x08 => Some(Self::LongPress),
            _ => None,
        }
    }
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StemPressBudType {
    Left = 0x01,
    Right = 0x02,
}

impl StemPressBudType {
    fn from_u8(value: u8) -> Option<Self> {
        match value {
            0x01 => Some(Self::Left),
            0x02 => Some(Self::Right),
            _ => None,
        }
    }
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AudioSourceType {
    None = 0x00,
    Call = 0x01,
    Media = 0x02,
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BatteryComponent {
    Headphone = 1,
    Left = 4,
    Right = 2,
    Case = 8,
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BatteryStatus {
    Charging = 1,
    NotCharging = 2,
    Disconnected = 4,
}

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EarDetectionStatus {
    InEar = 0x00,
    OutOfEar = 0x01,
    InCase = 0x02,
    Disconnected = 0x03,
}

impl AudioSourceType {
    fn from_u8(value: u8) -> Option<Self> {
        match value {
            0x00 => Some(Self::None),
            0x01 => Some(Self::Call),
            0x02 => Some(Self::Media),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AudioSource {
    pub mac: String,
    pub r#type: AudioSourceType,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BatteryInfo {
    pub component: BatteryComponent,
    pub level: u8,
    pub status: BatteryStatus,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConnectedDevice {
    pub mac: String,
    pub info1: u8,
    pub info2: u8,
    pub r#type: Option<String>,
}

#[derive(Debug, Clone)]
pub enum AACPEvent {
    BatteryInfo(Vec<BatteryInfo>),
    ControlCommand(ControlCommandStatus),
    EarDetection(Vec<EarDetectionStatus>, Vec<EarDetectionStatus>),
    ConversationalAwareness(u8),
    ProximityKeys(Vec<(u8, Vec<u8>)>),
    AudioSource(AudioSource),
    ConnectedDevices(Vec<ConnectedDevice>, Vec<ConnectedDevice>),
    OwnershipToFalseRequest,
    StemPress(StemPressType, StemPressBudType),
}

#[derive(Clone, Default, Serialize, Deserialize)]
pub struct AirPodsLEKeys {
    pub irk: String,
    pub enc_key: String,
}

/// Never print the keys: with them anyone can recognise and track these
/// AirPods, and logs get pasted into bug reports.
impl std::fmt::Debug for AirPodsLEKeys {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let known = |key: &str| if key.is_empty() { "none" } else { "<hidden>" };
        f.debug_struct("AirPodsLEKeys")
            .field("irk", &known(&self.irk))
            .field("enc_key", &known(&self.enc_key))
            .finish()
    }
}

pub struct AACPManagerState {
    pub sender: Option<mpsc::Sender<Vec<u8>>>,
    pub control_command_status_list: Vec<ControlCommandStatus>,
    pub control_command_subscribers:
        HashMap<ControlCommandIdentifiers, Vec<mpsc::UnboundedSender<Vec<u8>>>>,
    pub owns: bool,
    pub old_connected_devices: Vec<ConnectedDevice>,
    pub connected_devices: Vec<ConnectedDevice>,
    pub audio_source: Option<AudioSource>,
    pub battery_info: Vec<BatteryInfo>,
    pub conversational_awareness_status: u8,
    pub old_ear_detection_status: Vec<EarDetectionStatus>,
    pub ear_detection_status: Vec<EarDetectionStatus>,
    event_tx: Option<mpsc::UnboundedSender<AACPEvent>>,
    pub devices: HashMap<String, DeviceData>,
    pub airpods_mac: Option<Address>,
}

impl AACPManagerState {
    fn new() -> Self {
        let devices: HashMap<String, DeviceData> = std::fs::read_to_string(get_devices_path())
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        AACPManagerState {
            sender: None,
            control_command_status_list: Vec::new(),
            control_command_subscribers: HashMap::new(),
            owns: false,
            old_connected_devices: Vec::new(),
            connected_devices: Vec::new(),
            audio_source: None,
            battery_info: Vec::new(),
            conversational_awareness_status: 0,
            old_ear_detection_status: Vec::new(),
            ear_detection_status: Vec::new(),
            event_tx: None,
            devices,
            airpods_mac: None,
        }
    }
}

#[derive(Clone)]
pub struct AACPManager {
    pub state: Arc<Mutex<AACPManagerState>>,
    tasks: Arc<Mutex<JoinSet<()>>>,
    hires_enabled: Arc<AtomicBool>,
    hires_mic: Arc<Mutex<Option<crate::audio::hires_mic::HiResMic>>>,
    /// Wakes the hi-res monitor so it re-polls promptly when the feature is
    /// toggled, instead of waiting out the poll interval.
    hires_wake: Arc<Notify>,
    mic_status: crate::audio::hires_mic::MicStatus,
    /// Handle to the long-lived backend runtime, so the hi-res monitor task
    /// survives even when armed from a throwaway runtime (the UI toggle thread).
    runtime: tokio::runtime::Handle,
    /// true while the L2CAP control channel is up. Per-connection tasks (playback
    /// listener, command/subscriber loops) watch this and exit when it drops, so
    /// they don't pile up across reconnects.
    connected: Arc<watch::Sender<bool>>,
    /// Incremented on every ear-detection report.
    retry_generation: Arc<AtomicU64>,
    /// The AirPods have sent something on this connection.
    heard_from: Arc<AtomicBool>,
    /// The user changed conversation awareness while a capture had it
    /// overridden; the capture then must not restore its saved value.
    convo_user_changed: Arc<AtomicBool>,
    /// When set, recv_thread forwards raw 0x58 audio SDUs here (hi-res mic).
    /// Not in `state`: that async lock is shared with the UI and every control
    /// packet, and taking it per audio SDU (~130 a second) let a busy lock
    /// holder delay the audio path.
    audio_tx: Arc<std::sync::Mutex<Option<mpsc::Sender<Vec<u8>>>>>,
}

impl AACPManager {
    pub fn new() -> Self {
        AACPManager {
            state: Arc::new(Mutex::new(AACPManagerState::new())),
            tasks: Arc::new(Mutex::new(JoinSet::new())),
            hires_enabled: Arc::new(AtomicBool::new(
                crate::audio::hires_mic::enabled_by_config(),
            )),
            hires_mic: Arc::new(Mutex::new(None)),
            hires_wake: Arc::new(Notify::new()),
            mic_status: crate::audio::hires_mic::MicStatus::new(),
            runtime: tokio::runtime::Handle::current(),
            connected: Arc::new(watch::channel(false).0),
            retry_generation: Arc::new(AtomicU64::new(0)),
            heard_from: Arc::new(AtomicBool::new(false)),
            convo_user_changed: Arc::new(AtomicBool::new(false)),
            audio_tx: Arc::new(std::sync::Mutex::new(None)),
        }
    }

    pub fn is_connected(&self) -> bool {
        *self.connected.borrow()
    }

    /// Tear this connection down from outside: used when BlueZ reports the
    /// AirPods connected again while our old L2CAP link hasn't noticed yet that it
    /// died (otherwise two device stacks would run side by side until the old
    /// socket errors out).
    pub async fn close(&self) {
        self.tasks.lock().await.abort_all();
        {
            let mut state = self.state.lock().await;
            state.sender = None;
            state.owns = false;
            state.connected_devices.clear();
            state.ear_detection_status.clear();
            state.old_ear_detection_status.clear();
        }
        *self.audio_tx.lock().unwrap() = None;
        self.connected.send_replace(false);
        self.disarm_hires_mic().await;
    }

    /// Conversation awareness changed from the UI.
    pub async fn set_conversation_detection_by_user(&self, enabled: bool) -> bool {
        self.convo_user_changed.store(true, Ordering::Relaxed);
        self.set_conversation_detection(enabled).await
    }

    /// Whether the user changed conversation awareness since the last call (and
    /// clear the flag).
    pub fn take_convo_user_changed(&self) -> bool {
        self.convo_user_changed.swap(false, Ordering::Relaxed)
    }

    /// True if a device other than this computer is currently playing media or
    /// in a call on the AirPods (per their audio-source report).
    pub async fn other_device_using_audio(&self, local_mac: &str) -> bool {
        let state = self.state.lock().await;
        state.audio_source.as_ref().is_some_and(|source| {
            source.r#type != AudioSourceType::None
                && source.mac != "00:00:00:00:00:00"
                && !source.mac.eq_ignore_ascii_case(local_mac)
        })
    }

    /// Changes whenever a mic stream that stopped delivering is worth another
    /// try: on every ear report, and when another device lets go of the AirPods.
    pub fn retry_generation(&self) -> u64 {
        self.retry_generation.load(Ordering::Relaxed)
    }

    /// Another device stopped using the AirPods: have the hi-res monitor retry a
    /// stalled mic stream now.
    pub fn retry_mic_stream(&self) {
        self.retry_generation.fetch_add(1, Ordering::Relaxed);
        self.hires_wake.notify_one();
    }

    /// Resolves once this connection has ended (immediately if it never came up).
    pub async fn disconnected(&self) {
        let mut rx = self.connected.subscribe();
        let _ = rx.wait_for(|up| !*up).await;
    }

    /// True if at least one bud is in an ear. An empty status (not reported yet,
    /// or ear detection off on the AirPods) counts as wearing so it never blocks.
    pub async fn is_worn(&self) -> bool {
        let state = self.state.lock().await;
        state.ear_detection_status.is_empty()
            || state.ear_detection_status.contains(&EarDetectionStatus::InEar)
    }

    /// True once the AirPods have sent anything on this connection. The channel
    /// can open without them ever answering.
    pub fn heard_from(&self) -> bool {
        self.heard_from.load(Ordering::Relaxed)
    }

    /// True once the AirPods have reported an ear-detection state on this
    /// connection (is_worn() is only a guess before that).
    pub async fn ear_status_reported(&self) -> bool {
        !self.state.lock().await.ear_detection_status.is_empty()
    }

    pub async fn conversation_detection_enabled(&self) -> bool {
        self.state
            .lock()
            .await
            .control_command_status_list
            .iter()
            .find(|s| s.identifier == ControlCommandIdentifiers::ConversationDetectConfig)
            .is_some_and(|s| s.value.first() == Some(&0x01))
    }

    /// Returns false if the command couldn't be sent (e.g. not connected).
    pub async fn set_conversation_detection(&self, enabled: bool) -> bool {
        let value = if enabled { 0x01 } else { 0x02 };
        info!("[aacp] setting conversation detection to {}", enabled);
        if let Err(e) = self
            .send_control_command(
                ControlCommandIdentifiers::ConversationDetectConfig,
                &[value],
            )
            .await
        {
            warn!("[hires] failed to set conversation detection: {}", e);
            return false;
        }
        // AirPods don't echo this back, so record it in our own status list
        // (the source of truth for conversation_detection_enabled) and push it
        // to the UI ourselves.
        let mut state = self.state.lock().await;
        if let Some(existing) = state
            .control_command_status_list
            .iter_mut()
            .find(|s| s.identifier == ControlCommandIdentifiers::ConversationDetectConfig)
        {
            existing.value = vec![value];
        } else {
            state
                .control_command_status_list
                .push(ControlCommandStatus {
                    identifier: ControlCommandIdentifiers::ConversationDetectConfig,
                    value: vec![value],
                });
        }
        if let Some(ref tx) = state.event_tx {
            let _ = tx.send(AACPEvent::ControlCommand(ControlCommandStatus {
                identifier: ControlCommandIdentifiers::ConversationDetectConfig,
                value: vec![value],
            }));
        }
        true
    }

    pub fn mic_level(&self) -> f32 {
        self.mic_status.level()
    }

    pub fn mic_active(&self) -> bool {
        self.mic_status.active()
    }

    pub fn mic_app(&self) -> Option<String> {
        self.mic_status.app()
    }

    pub fn runtime(&self) -> &tokio::runtime::Handle {
        &self.runtime
    }

    pub fn hires_mic_enabled(&self) -> bool {
        self.hires_enabled.load(Ordering::Relaxed)
    }

    pub fn hires_wake(&self) -> Arc<Notify> {
        self.hires_wake.clone()
    }

    pub async fn set_hires_mic_enabled(&self, enabled: bool) {
        // Saved before the mic is removed: look_after_idle_mic goes by the
        // setting and would create it again.
        let _ = tokio::task::spawn_blocking(move || {
            crate::utils::AppSettings::update(|s| s.hires_mic_enabled = enabled)
        })
        .await;
        self.hires_enabled.store(enabled, Ordering::Relaxed);
        self.hires_wake.notify_one();
        if self.is_connected() {
            if enabled {
                self.arm_hires_mic().await;
            }
            // Disabling: the monitor sees the flag and removes the mic itself.
        } else if enabled {
            // No connection to run a monitor for: just have the mic ready
            // (parked) for the next one.
            crate::audio::hires_mic::prepare_idle_mic(&self.runtime).await;
        } else {
            crate::audio::hires_mic::remove_idle_mic().await;
        }
    }

    // Create the virtual device + monitor if the feature is enabled, AirPods are
    // connected, and it is not already armed. Called on enable and on connect.
    pub async fn arm_hires_mic(&self) {
        if !self.hires_enabled.load(Ordering::Relaxed) {
            return;
        }
        let mut guard = self.hires_mic.lock().await;
        // Checked under the lock: a disconnect's disarm either ran before (and
        // we stop here) or waits for the lock and stops what is started below.
        if !self.is_connected() {
            return;
        }
        if guard.as_ref().is_some_and(|m| m.is_running()) {
            return;
        }
        let addr = self.state.lock().await.airpods_mac.map(|a| a.to_string());
        let Some(addr) = addr else {
            return;
        };
        *guard = Some(
            crate::audio::hires_mic::HiResMic::start(self, addr, self.mic_status.clone()).await,
        );
    }

    // Tear down the virtual device + monitor without clearing the enabled flag,
    // so a later reconnect re-arms. Called on disable and on disconnect.
    pub async fn disarm_hires_mic(&self) {
        let mic = self.hires_mic.lock().await.take();
        if let Some(mic) = mic {
            mic.stop().await;
        }
    }

    /// Open the AACP control channel, retrying a few times: right after the
    /// AirPods connect the L2CAP channel can be refused or time out, and giving up
    /// after one attempt would leave the device half-initialised until the next
    /// reconnect.
    /// Returns false if the channel could not be opened.
    pub async fn connect(&mut self, addr: Address) -> bool {
        const BACKOFF_SECS: [u64; 4] = [1, 2, 4, 8];
        for attempt in 0..=BACKOFF_SECS.len() {
            // An L2CAP connect to AirPods that left meanwhile would page them
            // (and could pull them back from the device they switched to).
            if attempt > 0
                && crate::bluetooth::discovery::device_connected(&addr.to_string()).await
                    == Some(false)
            {
                warn!("{} is no longer connected; not retrying the AACP channel", addr);
                return false;
            }
            if self.try_connect(addr).await {
                return true;
            }
            if let Some(backoff) = BACKOFF_SECS.get(attempt) {
                warn!("AACP connect attempt {} failed; retrying in {}s", attempt + 1, backoff);
                sleep(Duration::from_secs(*backoff)).await;
            }
        }
        error!("Could not open the AACP channel to {}", addr);
        false
    }

    async fn try_connect(&mut self, addr: Address) -> bool {
        info!("AACPManager connecting to {} on PSM {:#06X}...", addr, PSM);
        let target_sa = SocketAddr::new(addr, AddressType::BrEdr, PSM);

        {
            let mut state = self.state.lock().await;
            state.airpods_mac = Some(addr);
        }

        let socket = match Socket::new_seq_packet() {
            Ok(s) => s,
            Err(e) => {
                error!("Failed to create L2CAP socket: {}", e);
                return false;
            }
        };

        let seq_packet =
            match tokio::time::timeout(CONNECT_TIMEOUT, socket.connect(target_sa)).await {
                Ok(Ok(s)) => Arc::new(s),
                Ok(Err(e)) => {
                    error!("L2CAP connect failed: {}", e);
                    return false;
                }
                Err(_) => {
                    error!("L2CAP connect timed out");
                    return false;
                }
            };

        // Wait for connection to be fully established
        let start = Instant::now();
        loop {
            match seq_packet.peer_addr() {
                Ok(peer) if peer.cid != 0 => break,
                Ok(_) => { /* still waiting */ }
                Err(e) => {
                    if e.raw_os_error() == Some(107) {
                        // ENOTCONN
                        error!("Peer has disconnected during connection setup.");
                        return false;
                    }
                    error!("Error getting peer address: {}", e);
                }
            }
            if start.elapsed() >= CONNECT_TIMEOUT {
                error!("Timed out waiting for L2CAP connection to be fully established.");
                return false;
            }
            sleep(POLL_INTERVAL).await;
        }

        info!("L2CAP connection established with {}", addr);

        let (tx, rx) = mpsc::channel(128);

        let manager_clone = self.clone();
        {
            let mut state = self.state.lock().await;
            state.sender = Some(tx);
        }

        self.connected.send_replace(true);
        let mut tasks = self.tasks.lock().await;
        let send_failed = Arc::new(Notify::new());
        tasks.spawn(recv_thread(manager_clone, seq_packet.clone(), send_failed.clone()));
        tasks.spawn(send_thread(rx, seq_packet, send_failed));
        true
    }

    async fn send_packet(&self, data: &[u8]) -> Result<()> {
        // Clone the sender and release the state lock before the (bounded,
        // possibly waiting) send: every incoming packet and the UI need that
        // lock, and a stalled socket would otherwise freeze them all.
        let sender = self.state.lock().await.sender.clone();
        if let Some(sender) = sender {
            sender.send(data.to_vec()).await.map_err(|e| {
                error!("Failed to send packet to channel: {}", e);
                Error::from(std::io::Error::new(
                    std::io::ErrorKind::NotConnected,
                    "L2CAP send channel closed",
                ))
            })
        } else {
            error!("Cannot send packet, sender is not available.");
            Err(Error::from(std::io::Error::new(
                std::io::ErrorKind::NotConnected,
                "L2CAP stream not connected",
            )))
        }
    }

    async fn send_data_packet(&self, data: &[u8]) -> Result<()> {
        let packet = [HEADER_BYTES.as_slice(), data].concat();
        self.send_packet(&packet).await
    }

    pub async fn set_event_channel(&self, tx: mpsc::UnboundedSender<AACPEvent>) {
        let mut state = self.state.lock().await;
        state.event_tx = Some(tx);
    }

    pub async fn subscribe_to_control_command(
        &self,
        identifier: ControlCommandIdentifiers,
        tx: mpsc::UnboundedSender<Vec<u8>>,
    ) {
        let mut state = self.state.lock().await;
        state
            .control_command_subscribers
            .entry(identifier)
            .or_default()
            .push(tx);
        // send initial value if available
        if let Some(status) = state
            .control_command_status_list
            .iter()
            .find(|s| s.identifier == identifier)
        {
            let _ = state
                .control_command_subscribers
                .get(&identifier)
                .unwrap()
                .last()
                .unwrap()
                .send(status.value.clone());
        }
    }

    pub async fn receive_packet(&self, packet: &[u8]) {
        if !packet.starts_with(&HEADER_BYTES) {
            debug!(
                "Received packet does not start with expected header: {}",
                hex::encode(packet)
            );
            return;
        }
        if packet.len() < 5 {
            debug!("Received packet too short: {}", hex::encode(packet));
            return;
        }

        let opcode = packet[4];
        let payload = &packet[4..];

        match opcode {
            opcodes::BATTERY_INFO => {
                if payload.len() < 3 {
                    error!("Battery Info packet too short: {}", hex::encode(payload));
                    return;
                }
                let count = payload[2] as usize;
                if payload.len() < 3 + count * 5 {
                    error!(
                        "Battery Info packet length mismatch: {}",
                        hex::encode(payload)
                    );
                    return;
                }
                let mut batteries = Vec::with_capacity(count);
                for i in 0..count {
                    let base_index = 3 + i * 5;
                    batteries.push(BatteryInfo {
                        component: match payload[base_index] {
                            0x01 => BatteryComponent::Headphone,
                            0x02 => BatteryComponent::Right,
                            0x04 => BatteryComponent::Left,
                            0x08 => BatteryComponent::Case,
                            _ => {
                                error!("Unknown battery component: {:#04x}", payload[base_index]);
                                continue;
                            }
                        },
                        level: payload[base_index + 2],
                        status: match payload[base_index + 3] {
                            0x01 => BatteryStatus::Charging,
                            0x02 => BatteryStatus::NotCharging,
                            0x04 => BatteryStatus::Disconnected,
                            _ => {
                                error!("Unknown battery status: {:#04x}", payload[base_index + 3]);
                                continue;
                            }
                        },
                    });
                }
                let mut state = self.state.lock().await;
                state.battery_info = batteries.clone();
                if let Some(ref tx) = state.event_tx {
                    let _ = tx.send(AACPEvent::BatteryInfo(batteries));
                }
                info!("Received Battery Info: {:?}", state.battery_info);
            }
            opcodes::CONTROL_COMMAND => {
                if payload.len() < 7 {
                    error!("Control Command packet too short: {}", hex::encode(payload));
                    return;
                }
                let identifier_byte = payload[2];
                let value_bytes = &payload[3..7];

                let last_non_zero = value_bytes.iter().rposition(|&b| b != 0);
                let value = match last_non_zero {
                    Some(i) => value_bytes[..=i].to_vec(),
                    None => vec![0],
                };

                if let Some(identifier) = ControlCommandIdentifiers::from_u8(identifier_byte) {
                    let status = ControlCommandStatus {
                        identifier,
                        value: value.clone(),
                    };
                    let mut state = self.state.lock().await;
                    if let Some(existing) = state
                        .control_command_status_list
                        .iter_mut()
                        .find(|s| s.identifier == identifier)
                    {
                        existing.value = value.clone();
                    } else {
                        state.control_command_status_list.push(status.clone());
                    }
                    if identifier == ControlCommandIdentifiers::OwnsConnection {
                        state.owns = value_bytes[0] != 0;
                    }
                    if let Some(subscribers) = state.control_command_subscribers.get(&identifier) {
                        for sub in subscribers {
                            let _ = sub.send(value.clone());
                        }
                    }
                    if let Some(ref tx) = state.event_tx {
                        let _ = tx.send(AACPEvent::ControlCommand(status));
                    }
                    info!(
                        "Received Control Command: {:?}, value: {}",
                        identifier,
                        hex::encode(&value)
                    );
                } else {
                    debug!(
                        "Unknown Control Command identifier: {:#04x}",
                        identifier_byte
                    );
                }
            }
            opcodes::EAR_DETECTION => {
                if packet.len() < 8 {
                    error!("Ear detection packet too short: {}", hex::encode(packet));
                    return;
                }
                let primary_status = packet[6];
                let secondary_status = packet[7];
                let mut statuses = Vec::new();
                statuses.push(match primary_status {
                    0x00 => EarDetectionStatus::InEar,
                    0x01 => EarDetectionStatus::OutOfEar,
                    0x02 => EarDetectionStatus::InCase,
                    0x03 => EarDetectionStatus::Disconnected,
                    _ => {
                        error!("Unknown ear detection status: {:#04x}", primary_status);
                        EarDetectionStatus::OutOfEar
                    }
                });
                statuses.push(match secondary_status {
                    0x00 => EarDetectionStatus::InEar,
                    0x01 => EarDetectionStatus::OutOfEar,
                    0x02 => EarDetectionStatus::InCase,
                    0x03 => EarDetectionStatus::Disconnected,
                    _ => {
                        error!("Unknown ear detection status: {:#04x}", secondary_status);
                        EarDetectionStatus::OutOfEar
                    }
                });
                let mut state = self.state.lock().await;
                state.old_ear_detection_status = state.ear_detection_status.clone();
                state.ear_detection_status = statuses.clone();

                if let Some(ref tx) = state.event_tx {
                    debug!(
                        "Sending Ear Detection event: old: {:?}, new: {:?}",
                        state.old_ear_detection_status, statuses
                    );
                    let _ = tx.send(AACPEvent::EarDetection(
                        state.old_ear_detection_status.clone(),
                        statuses,
                    ));
                }
                info!(
                    "Received Ear Detection Status: {:?}",
                    state.ear_detection_status
                );
                drop(state);
                self.retry_generation.fetch_add(1, Ordering::Relaxed);
                // The hi-res monitor ties capture to "a bud is in an ear"; re-check now.
                self.hires_wake.notify_one();
            }
            opcodes::CONVERSATION_AWARENESS => {
                if packet.len() == 10 {
                    let status = packet[9];
                    let mut state = self.state.lock().await;
                    state.conversational_awareness_status = status;
                    if let Some(ref tx) = state.event_tx {
                        let _ = tx.send(AACPEvent::ConversationalAwareness(status));
                    }
                    info!("Received Conversation Awareness: {}", status);
                } else {
                    info!(
                        "Received Conversation Awareness packet with unexpected length: {}",
                        packet.len()
                    );
                }
            }
            opcodes::INFORMATION => {
                if payload.len() < 6 {
                    error!("Information packet too short: {}", hex::encode(payload));
                    return;
                }
                let data = &payload[4..];
                let mut index = 0;
                while index < data.len() && data[index] != 0x00 {
                    index += 1;
                }
                let mut strings = Vec::new();
                while index < data.len() {
                    while index < data.len() && data[index] == 0x00 {
                        index += 1;
                    }
                    if index >= data.len() {
                        break;
                    }
                    let start = index;
                    while index < data.len() && data[index] != 0x00 {
                        index += 1;
                    }
                    let str_bytes = &data[start..index];
                    if let Ok(s) = std::str::from_utf8(str_bytes) {
                        strings.push(s.to_string());
                    }
                }
                if !strings.is_empty() {
                    strings.remove(0);
                }
                let mut info = AirPodsInformation {
                    name: strings.first().cloned().unwrap_or_default(),
                    model_number: strings.get(1).cloned().unwrap_or_default(),
                    manufacturer: strings.get(2).cloned().unwrap_or_default(),
                    serial_number: strings.get(3).cloned().unwrap_or_default(),
                    version1: strings.get(4).cloned().unwrap_or_default(),
                    version2: strings.get(5).cloned().unwrap_or_default(),
                    hardware_revision: strings.get(6).cloned().unwrap_or_default(),
                    updater_identifier: strings.get(7).cloned().unwrap_or_default(),
                    left_serial_number: strings.get(8).cloned().unwrap_or_default(),
                    right_serial_number: strings.get(9).cloned().unwrap_or_default(),
                    version3: strings.get(10).cloned().unwrap_or_default(),
                    le_keys: AirPodsLEKeys::default(),
                };
                let mut state = self.state.lock().await;
                if let Some(mac) = state.airpods_mac
                    && let Some(device_data) = state.devices.get_mut(&mac.to_string())
                {
                    // The keys come in a packet of their own; keep the known ones.
                    if let Some(DeviceInformation::AirPods(old)) = &device_data.information {
                        info.le_keys = old.le_keys.clone();
                    }
                    device_data.name = info.name.clone();
                    device_data.information = Some(DeviceInformation::AirPods(info.clone()));
                }
                let json = serde_json::to_string(&state.devices);
                // Don't hold the AACP state lock across disk I/O: every incoming
                // packet needs it.
                drop(state);
                save_devices_json(json).await;
                // Without the serial numbers.
                info!(
                    "Received Information: model {}, firmware {}, hardware {}",
                    info.model_number, info.version1, info.hardware_revision
                );
            }

            opcodes::PROXIMITY_KEYS_RSP => {
                if payload.len() < 4 {
                    error!(
                        "Proximity Keys Response packet too short: {}",
                        hex::encode(payload)
                    );
                    return;
                }
                let key_count = payload[2] as usize;
                debug!("Proximity Keys Response contains {} keys.", key_count);
                let mut offset = 3;
                let mut keys = Vec::new();
                for _ in 0..key_count {
                    if offset + 3 >= payload.len() {
                        error!(
                            "Proximity Keys Response packet too short while parsing keys: {} bytes",
                            payload.len()
                        );
                        return;
                    }
                    let key_type = payload[offset];
                    let key_length = payload[offset + 2] as usize;
                    offset += 4;
                    if offset + key_length > payload.len() {
                        error!(
                            "Proximity Keys Response packet too short for key data: {} bytes",
                            payload.len()
                        );
                        return;
                    }
                    let key_data = payload[offset..offset + key_length].to_vec();
                    keys.push((key_type, key_data));
                    offset += key_length;
                }
                info!("Received {} proximity key(s)", keys.len());
                let mut state = self.state.lock().await;
                for (key_type, key_data) in &keys {
                    if let Some(kt) = ProximityKeyType::from_u8(*key_type)
                        && let Some(mac) = state.airpods_mac
                    {
                        let mac_str = mac.to_string();
                        let device_data =
                            state.devices.entry(mac_str.clone()).or_insert(DeviceData {
                                name: mac_str.clone(),
                                type_: DeviceType::AirPods,
                                information: None,
                            });
                        match kt {
                            ProximityKeyType::Irk => match device_data.information.as_mut() {
                                Some(DeviceInformation::AirPods(info)) => {
                                    info.le_keys.irk = hex::encode(key_data);
                                }
                                _ => {
                                    error!("Device information is not AirPods for adding LE IRK.");
                                }
                            },
                            ProximityKeyType::EncKey => match device_data.information.as_mut() {
                                Some(DeviceInformation::AirPods(info)) => {
                                    info.le_keys.enc_key = hex::encode(key_data);
                                }
                                _ => {
                                    error!(
                                        "Device information is not AirPods for adding LE encryption key."
                                    );
                                }
                            },
                        }
                    }
                }
                let json = serde_json::to_string(&state.devices);
                // Don't hold the AACP state lock across disk I/O: every incoming
                // packet needs it.
                drop(state);
                save_devices_json(json).await;
            }
            opcodes::STEM_PRESS => {
                if payload.len() < 4 {
                    error!("Stem Press packet too short: {}", hex::encode(payload));
                    return;
                }
                let press_type = StemPressType::from_u8(payload[2]);
                let bud_type = StemPressBudType::from_u8(payload[3]);
                if let (Some(press), Some(bud)) = (press_type, bud_type) {
                    info!("Received Stem Press: {:?} on {:?}", press, bud);
                    let state = self.state.lock().await;
                    if let Some(ref tx) = state.event_tx {
                        let _ = tx.send(AACPEvent::StemPress(press, bud));
                    }
                } else {
                    error!(
                        "Invalid Stem Press packet - type: {:?}, bud: {:?}",
                        press_type, bud_type
                    );
                }
            }
            opcodes::AUDIO_SOURCE => {
                if payload.len() < 9 {
                    error!("Audio Source packet too short: {}", hex::encode(payload));
                    return;
                }
                let mac = format!(
                    "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
                    payload[7], payload[6], payload[5], payload[4], payload[3], payload[2]
                );
                let typ = AudioSourceType::from_u8(payload[8]).unwrap_or(AudioSourceType::None);
                let audio_source = AudioSource { mac, r#type: typ };
                let mut state = self.state.lock().await;
                state.audio_source = Some(audio_source.clone());
                if let Some(ref tx) = state.event_tx {
                    let _ = tx.send(AACPEvent::AudioSource(audio_source));
                }
                info!("Received Audio Source: {:?}", state.audio_source);
            }
            opcodes::CONNECTED_DEVICES => {
                if payload.len() < 3 {
                    error!(
                        "Connected Devices packet too short: {}",
                        hex::encode(payload)
                    );
                    return;
                }
                let count = payload[2] as usize;
                if payload.len() < 5 + count * 8 {
                    error!(
                        "Connected Devices packet length mismatch: {}",
                        hex::encode(payload)
                    );
                    return;
                }
                let mut devices = Vec::with_capacity(count);
                for i in 0..count {
                    let base = 5 + i * 8;
                    let mac = format!(
                        "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
                        payload[base],
                        payload[base + 1],
                        payload[base + 2],
                        payload[base + 3],
                        payload[base + 4],
                        payload[base + 5]
                    );
                    let info1 = payload[base + 6];
                    let info2 = payload[base + 7];
                    devices.push(ConnectedDevice {
                        mac,
                        info1,
                        info2,
                        r#type: None,
                    });
                }
                let mut state = self.state.lock().await;
                state.old_connected_devices = state.connected_devices.clone();
                state.connected_devices = devices.clone();
                if let Some(ref tx) = state.event_tx {
                    let _ = tx.send(AACPEvent::ConnectedDevices(
                        state.old_connected_devices.clone(),
                        devices,
                    ));
                }
                info!("Received Connected Devices: {:?}", state.connected_devices);
            }
            opcodes::SMART_ROUTING_RESP => {
                let packet_string = String::from_utf8_lossy(payload.get(2..).unwrap_or(&[]));
                info!("Received Smart Routing Response: {}", packet_string);
                if packet_string.contains("SetOwnershipToFalse") {
                    info!("Received OwnershipToFalse request");
                    if let Some(ref tx) = self.state.lock().await.event_tx {
                        let _ = tx.send(AACPEvent::OwnershipToFalseRequest);
                    }
                }
            }
            opcodes::EQ_DATA => {
                debug!("Received EQ Data");
            }
            _ => debug!("Received unknown packet with opcode {:#04x}", opcode),
        }
    }

    /// Create the channel that recv_thread forwards 0x58 audio SDUs to, and
    /// return the receiving half for the hi-res decode task. Replaces any
    /// previously installed channel.
    pub async fn take_audio_channel(&self) -> mpsc::Receiver<Vec<u8>> {
        let (tx, rx) = mpsc::channel(AUDIO_CHANNEL_CAP);
        *self.audio_tx.lock().unwrap() = Some(tx);
        rx
    }

    /// Stop forwarding audio SDUs
    pub async fn clear_audio_channel(&self) {
        *self.audio_tx.lock().unwrap() = None;
    }

    /// Start the proprietary hi-res microphone stream (0x58 START).
    pub async fn send_start_audio(&self) -> Result<()> {
        self.send_packet(&AACP_START_AUDIO).await
    }

    /// Stop the proprietary hi-res microphone stream (0x58 STOP).
    pub async fn send_stop_audio(&self) -> Result<()> {
        self.send_packet(&AACP_STOP_AUDIO).await
    }

    pub async fn send_notification_request(&self) -> Result<()> {
        let opcode = [opcodes::REQUEST_NOTIFICATIONS, 0x00];
        let data = [0xFF, 0xFF, 0xFF, 0xFF];
        let packet = [opcode.as_slice(), data.as_slice()].concat();
        self.send_data_packet(&packet).await
    }

    pub async fn send_set_feature_flags_packet(&self) -> Result<()> {
        let opcode = [opcodes::SET_FEATURE_FLAGS, 0x00];
        // let data = [0xD7, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00];
        let data = [0xFF, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00]; // adaptive volume is actually useful, seeing if it works
        let packet = [opcode.as_slice(), data.as_slice()].concat();
        self.send_data_packet(&packet).await
    }

    pub async fn send_handshake(&self) -> Result<()> {
        let packet = [
            0x00, 0x00, 0x04, 0x00, 0x01, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x00,
        ];
        self.send_packet(&packet).await
    }

    pub async fn send_proximity_keys_request(
        &self,
        key_types: Vec<ProximityKeyType>,
    ) -> Result<()> {
        let opcode = [opcodes::PROXIMITY_KEYS_REQ, 0x00];
        let mut data = Vec::with_capacity(2);
        data.push(key_types.iter().fold(0u8, |acc, kt| acc | (*kt as u8)));
        data.push(0x00);
        let packet = [opcode.as_slice(), data.as_slice()].concat();
        self.send_data_packet(&packet).await
    }

    pub async fn send_rename_packet(&self, name: &str) -> Result<()> {
        let name_bytes = name.as_bytes();
        let size = name_bytes.len();
        let mut packet = Vec::with_capacity(6 + size);
        packet.push(opcodes::RENAME);
        packet.push(0x00);
        packet.push(0x01);
        packet.push(size as u8);
        packet.push(0x00);
        packet.extend_from_slice(name_bytes);
        self.send_data_packet(&packet).await
    }

    pub async fn send_control_command(
        &self,
        identifier: ControlCommandIdentifiers,
        value: &[u8],
    ) -> Result<()> {
        let opcode = [opcodes::CONTROL_COMMAND, 0x00];
        let mut data = vec![identifier as u8];
        for i in 0..4 {
            data.push(value.get(i).copied().unwrap_or(0));
        }
        let packet = [opcode.as_slice(), data.as_slice()].concat();
        self.send_data_packet(&packet).await
    }

    pub async fn send_media_information_new_device(
        &self,
        self_mac_address: &str,
        target_mac_address: &str,
    ) -> Result<()> {
        let opcode = [opcodes::SMART_ROUTING, 0x00];
        let mut buffer = Vec::with_capacity(112);
        let target_mac_bytes: Vec<u8> = target_mac_address
            .split(':')
            .map(|s| u8::from_str_radix(s, 16).unwrap())
            .collect();
        buffer.extend_from_slice(&target_mac_bytes.iter().rev().cloned().collect::<Vec<u8>>());

        buffer.extend_from_slice(&[0x68, 0x00]);
        buffer.extend_from_slice(&[0x01, 0xE5, 0x4A]);
        buffer.extend_from_slice(b"playingApp");
        buffer.push(0x42);
        buffer.extend_from_slice(b"NA");
        buffer.push(0x52);
        buffer.extend_from_slice(b"hostStreamingState");
        buffer.push(0x42);
        buffer.extend_from_slice(b"NO");
        buffer.push(0x49);
        buffer.extend_from_slice(b"btAddress");
        buffer.push(0x51);
        buffer.extend_from_slice(self_mac_address.as_bytes());
        buffer.push(0x46);
        buffer.extend_from_slice(b"btName");
        buffer.push(0x43);
        buffer.extend_from_slice(b"Mac");
        buffer.push(0x58);
        buffer.extend_from_slice(b"otherDevice");
        buffer.extend_from_slice(b"AudioCategory");
        buffer.extend_from_slice(&[0x30, 0x64]);

        let packet = [opcode.as_slice(), buffer.as_slice()].concat();
        self.send_data_packet(&packet).await
    }

    pub async fn send_hijack_request(&self, target_mac_address: &str) -> Result<()> {
        let opcode = [opcodes::SMART_ROUTING, 0x00];
        let mut buffer = Vec::with_capacity(106);
        let target_mac_bytes: Vec<u8> = target_mac_address
            .split(':')
            .map(|s| u8::from_str_radix(s, 16).unwrap())
            .collect();
        buffer.extend_from_slice(&target_mac_bytes.iter().rev().cloned().collect::<Vec<u8>>());
        buffer.extend_from_slice(&[0x62, 0x00]);
        buffer.extend_from_slice(&[0x01, 0xE5]);
        buffer.push(0x4A);
        buffer.extend_from_slice(b"localscore");
        buffer.extend_from_slice(&[0x30, 0x64]);
        buffer.push(0x46);
        buffer.extend_from_slice(b"reason");
        buffer.push(0x48);
        buffer.extend_from_slice(b"Hijackv2");
        buffer.push(0x51);
        buffer.extend_from_slice(b"audioRoutingScore");
        buffer.extend_from_slice(&[0x31, 0x2D, 0x01, 0x5F]);
        buffer.extend_from_slice(b"audioRoutingSetOwnershipToFalse");
        buffer.push(0x01);
        buffer.push(0x4B);
        buffer.extend_from_slice(b"remotescore");
        buffer.push(0xA5);

        while buffer.len() < 106 {
            buffer.push(0x00);
        }

        let packet = [opcode.as_slice(), buffer.as_slice()].concat();
        self.send_data_packet(&packet).await
    }

    pub async fn send_media_information(
        &self,
        self_mac_address: &str,
        target_mac_address: &str,
        streaming_state: bool,
    ) -> Result<()> {
        let opcode = [opcodes::SMART_ROUTING, 0x00];
        let mut buffer = Vec::with_capacity(138);
        let target_mac_bytes: Vec<u8> = target_mac_address
            .split(':')
            .map(|s| u8::from_str_radix(s, 16).unwrap())
            .collect();
        buffer.extend_from_slice(&target_mac_bytes.iter().rev().cloned().collect::<Vec<u8>>());
        buffer.extend_from_slice(&[0x82, 0x00]);
        buffer.extend_from_slice(&[0x01, 0xE5, 0x4A]);
        buffer.extend_from_slice(b"PlayingApp");
        buffer.push(0x56);
        buffer.extend_from_slice(b"com.google.ios.youtube");
        buffer.push(0x52);
        buffer.extend_from_slice(b"HostStreamingState");
        buffer.push(0x42);
        buffer.extend_from_slice(if streaming_state { b"YES" } else { b"NO" });
        buffer.push(0x49);
        buffer.extend_from_slice(b"btAddress");
        buffer.push(0x51);
        buffer.extend_from_slice(self_mac_address.as_bytes());
        buffer.extend_from_slice(b"btName");
        buffer.push(0x43);
        buffer.extend_from_slice(b"Mac");
        buffer.push(0x58);
        buffer.extend_from_slice(b"otherDevice");
        buffer.extend_from_slice(b"AudioCategory");
        buffer.extend_from_slice(&[0x31, 0x2D, 0x01]);

        while buffer.len() < 138 {
            buffer.push(0x00);
        }
        let packet = [opcode.as_slice(), buffer.as_slice()].concat();
        self.send_data_packet(&packet).await
    }

    pub async fn send_smart_routing_show_ui(&self, target_mac_address: &str) -> Result<()> {
        let opcode = [opcodes::SMART_ROUTING, 0x00];
        let mut buffer = Vec::with_capacity(134);
        let target_mac_bytes: Vec<u8> = target_mac_address
            .split(':')
            .map(|s| u8::from_str_radix(s, 16).unwrap())
            .collect();
        buffer.extend_from_slice(&target_mac_bytes.iter().rev().cloned().collect::<Vec<u8>>());
        buffer.extend_from_slice(&[0x7E, 0x00]);
        buffer.extend_from_slice(&[0x01, 0xE6, 0x5B]);
        buffer.extend_from_slice(b"SmartRoutingKeyShowNearbyUI");
        buffer.push(0x01);
        buffer.push(0x4A);
        buffer.extend_from_slice(b"localscore");
        buffer.extend_from_slice(&[0x31, 0x2D]);
        buffer.push(0x01);
        buffer.push(0x46);
        buffer.extend_from_slice(b"reasonHhijackv2");
        buffer.push(0x51);
        buffer.extend_from_slice(b"audioRoutingScore");
        buffer.push(0xA2);
        buffer.push(0x5F);
        buffer.extend_from_slice(b"audioRoutingSetOwnershipToFalse");
        buffer.push(0x01);
        buffer.push(0x4B);
        buffer.extend_from_slice(b"remotescore");
        buffer.push(0xA2);

        while buffer.len() < 134 {
            buffer.push(0x00);
        }

        let packet = [opcode.as_slice(), buffer.as_slice()].concat();
        self.send_data_packet(&packet).await
    }

    pub async fn send_hijack_reversed(&self, target_mac_address: &str) -> Result<()> {
        let opcode = [opcodes::SMART_ROUTING, 0x00];
        let mut buffer = Vec::with_capacity(97);
        let target_mac_bytes: Vec<u8> = target_mac_address
            .split(':')
            .map(|s| u8::from_str_radix(s, 16).unwrap())
            .collect();
        buffer.extend_from_slice(&target_mac_bytes.iter().rev().cloned().collect::<Vec<u8>>());
        buffer.extend_from_slice(&[0x59, 0x00]);
        buffer.extend_from_slice(&[0x01, 0xE3]);
        buffer.push(0x5F);
        buffer.extend_from_slice(b"audioRoutingSetOwnershipToFalse");
        buffer.push(0x01);
        buffer.push(0x59);
        buffer.extend_from_slice(b"audioRoutingShowReverseUI");
        buffer.push(0x01);
        buffer.push(0x46);
        buffer.extend_from_slice(b"reason");
        buffer.push(0x53);
        buffer.extend_from_slice(b"ReverseBannerTapped");

        while buffer.len() < 97 {
            buffer.push(0x00);
        }

        let packet = [opcode.as_slice(), buffer.as_slice()].concat();
        self.send_data_packet(&packet).await
    }

    pub async fn send_add_tipi_device(
        &self,
        self_mac_address: &str,
        target_mac_address: &str,
    ) -> Result<()> {
        let opcode = [opcodes::SMART_ROUTING, 0x00];
        let mut buffer = Vec::with_capacity(86);
        let target_mac_bytes: Vec<u8> = target_mac_address
            .split(':')
            .map(|s| u8::from_str_radix(s, 16).unwrap())
            .collect();
        buffer.extend_from_slice(&target_mac_bytes.iter().rev().cloned().collect::<Vec<u8>>());
        buffer.extend_from_slice(&[0x4E, 0x00]);
        buffer.extend_from_slice(&[0x01, 0xE5]);
        buffer.extend_from_slice(&[0x48, 0x69]);
        buffer.extend_from_slice(b"idleTime");
        buffer.extend_from_slice(&[0x08, 0x47]);
        buffer.extend_from_slice(b"newTipi");
        buffer.extend_from_slice(&[0x01, 0x49]);
        buffer.extend_from_slice(b"btAddress");
        buffer.push(0x51);
        buffer.extend_from_slice(self_mac_address.as_bytes());
        buffer.push(0x46);
        buffer.extend_from_slice(b"btName");
        buffer.push(0x43);
        buffer.extend_from_slice(b"Mac");
        buffer.push(0x50);
        buffer.extend_from_slice(b"nearbyAudioScore");
        buffer.push(0x0E);

        let packet = [opcode.as_slice(), buffer.as_slice()].concat();
        self.send_data_packet(&packet).await
    }

    pub async fn send_some_packet(&self) -> Result<()> {
        self.send_data_packet(&[0x29, 0x00, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF])
            .await
    }
}

/// Persist the devices file (atomically, off the async runtime).
async fn save_devices_json(json: serde_json::Result<String>) {
    let json = match json {
        Ok(j) => j,
        Err(e) => {
            error!("Failed to serialize devices: {}", e);
            return;
        }
    };
    let result = tokio::task::spawn_blocking(move || {
        crate::utils::write_atomic(&get_devices_path(), json.as_bytes())
    })
    .await;
    match result {
        Ok(Ok(())) => {}
        Ok(Err(e)) => error!("Failed to save devices: {}", e),
        Err(e) => error!("Failed to save devices: {}", e),
    }
}

/// Healthy AirPods answer the handshake within 2 s. A channel that opens but
/// stays silent (seen once in 168 connections, for 13 minutes) never recovers by
/// itself: close it, so that it's opened again (see supervise_airpods).
const FIRST_PACKET_TIMEOUT: Duration = Duration::from_secs(8);

enum Next {
    Received(std::io::Result<usize>),
    /// Nothing arrived before the deadline for the first packet.
    Silent,
    /// The send task ended: commands can't reach the AirPods any more.
    SendFailed,
}

async fn next_packet(
    recv: impl Future<Output = std::io::Result<usize>>,
    first_packet_by: Option<Instant>,
    send_failed: &Notify,
) -> Next {
    let silent = async {
        match first_packet_by {
            Some(deadline) => tokio::time::sleep_until(deadline).await,
            None => std::future::pending().await,
        }
    };
    tokio::select! {
        biased;
        result = recv => Next::Received(result),
        _ = send_failed.notified() => Next::SendFailed,
        _ = silent => Next::Silent,
    }
}

async fn recv_thread(manager: AACPManager, sp: Arc<SeqPacket>, send_failed: Arc<Notify>) {
    let mut buf = vec![0u8; RECV_BUF_LEN];
    // Not awaited here: setting the mic up talks to the sound server, which can
    // take seconds, and the AirPods' handshake replies must be read meanwhile.
    // (Its own task, so aborting this one can't interrupt it half-way.)
    {
        let manager = manager.clone();
        tokio::spawn(async move { manager.arm_hires_mic().await });
    }
    // For the disconnect log line: how long the link lasted and what came last.
    let started = Instant::now();
    let mut packets: u64 = 0;
    let mut last_opcode: Option<u8> = None;
    loop {
        let first_packet_by = (packets == 0).then(|| started + FIRST_PACKET_TIMEOUT);
        let received = match next_packet(sp.recv(&mut buf), first_packet_by, &send_failed).await {
            Next::Received(result) => result,
            Next::Silent => {
                warn!(
                    "The AirPods sent nothing for {}s after the AACP channel opened; closing it",
                    FIRST_PACKET_TIMEOUT.as_secs()
                );
                break;
            }
            Next::SendFailed => {
                warn!(
                    "Sending on the AACP channel failed after {}s; closing it",
                    started.elapsed().as_secs()
                );
                break;
            }
        };
        match received {
            Ok(0) => {
                info!(
                    "AACP link closed by the AirPods after {}s ({} packets, last opcode {})",
                    started.elapsed().as_secs(),
                    packets,
                    fmt_opcode(last_opcode)
                );
                break;
            }
            Ok(n) => {
                let data = &buf[..n];
                packets += 1;
                if packets == 1 {
                    manager.heard_from.store(true, Ordering::Relaxed);
                }

                // Forward audio SDUs to the audio thread, leaving control SDUs for the control thread.
                if crate::bluetooth::aacp_audio::is_audio(data) {
                    // Device-level liveness for the hi-res stall watchdog.
                    manager.mic_status.mark_sdu(data);
                    let audio_tx = manager.audio_tx.lock().unwrap().clone();
                    if let Some(tx) = audio_tx {
                        if let Err(mpsc::error::TrySendError::Full(_)) = tx.try_send(data.to_vec()) {
                            manager.mic_status.note_dropped();
                        }
                    }
                    continue;
                }

                last_opcode = data.get(4).copied();
                debug!("Received {} bytes: {}", n, hex::encode(data));
                manager.receive_packet(data).await;
            }
            Err(e) => {
                // The error tells a radio drop (timed out) from the AirPods
                // leaving on purpose (reset by peer) or the adapter going away.
                info!(
                    "AACP link lost after {}s: {} (kind {:?}; {} packets, last opcode {})",
                    started.elapsed().as_secs(),
                    e,
                    e.kind(),
                    packets,
                    fmt_opcode(last_opcode)
                );
                break;
            }
        }
    }
    {
        let mut state = manager.state.lock().await;
        state.owns = false;
        state.connected_devices.clear();
        state.control_command_status_list.clear();
        state.sender = None;
        // Stale "InEar" would otherwise drive takeover / mic decisions later.
        state.ear_detection_status.clear();
        state.old_ear_detection_status.clear();
    }
    manager.connected.send_replace(false);
    manager.disarm_hires_mic().await;
}

fn fmt_opcode(opcode: Option<u8>) -> String {
    match opcode {
        Some(o) => format!("{:#04x}", o),
        None => "none".to_string(),
    }
}

async fn send_thread(
    mut rx: mpsc::Receiver<Vec<u8>>,
    sp: Arc<SeqPacket>,
    send_failed: Arc<Notify>,
) {
    while let Some(data) = rx.recv().await {
        let mut attempts = 0;
        loop {
            match sp.send(&data).await {
                Ok(_) => {
                    debug!("Sent {} bytes: {}", data.len(), hex::encode(&data));
                    break;
                }
                Err(e) if e.raw_os_error() == Some(107) && attempts < 10 => {
                    attempts += 1;
                    sleep(Duration::from_millis(100)).await;
                }
                Err(e) => {
                    error!("Failed to send data: {}", e);
                    // Without this the channel would look connected while every
                    // later command is lost.
                    send_failed.notify_one();
                    return;
                }
            }
        }
    }
    info!("Send thread finished.");
}

#[cfg(test)]
mod tests {
    use super::{AACPManager, HEADER_BYTES, opcodes};

    /// Some packets make the manager save the devices file: keep the tests
    /// away from the user's real one.
    fn isolate_data_dir() {
        static ONCE: std::sync::Once = std::sync::Once::new();
        ONCE.call_once(|| {
            let dir = std::env::temp_dir().join(format!("librepods-test-{}", std::process::id()));
            let _ = std::fs::create_dir_all(&dir);
            // SAFETY: set once, before any test reads it.
            unsafe { std::env::set_var("XDG_DATA_HOME", &dir) };
        });
    }

    fn packet(opcode: u8, body: &[u8]) -> Vec<u8> {
        let mut p = HEADER_BYTES.to_vec();
        p.extend_from_slice(&[opcode, 0x00]);
        p.extend_from_slice(body);
        p
    }

    /// One well-formed packet per opcode the parser handles.
    fn valid_packets() -> Vec<Vec<u8>> {
        vec![
            // two batteries: (component, ?, level, status, ?)
            packet(opcodes::BATTERY_INFO, &[2, 0x02, 1, 90, 0x02, 1, 0x04, 1, 80, 0x01, 1]),
            packet(opcodes::CONTROL_COMMAND, &[0x0D, 0x02, 0, 0, 0]),
            packet(opcodes::EAR_DETECTION, &[0x00, 0x01]),
            packet(opcodes::CONVERSATION_AWARENESS, &[0x02, 0x00, 0x01, 0x01]),
            packet(opcodes::INFORMATION, b"\x01\x02\x00\x00AirPods\x00A3063\x00Apple Inc.\x00SERIAL\x00"),
            // one key: type, ?, length, ?, data
            packet(opcodes::PROXIMITY_KEYS_RSP, &[1, 0x01, 0, 4, 0, 0xAA, 0xBB, 0xCC, 0xDD]),
            packet(opcodes::STEM_PRESS, &[0x06, 0x01]),
            packet(opcodes::AUDIO_SOURCE, &[1, 2, 3, 4, 5, 6, 0x02]),
            packet(opcodes::CONNECTED_DEVICES, &[1, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8]),
            packet(opcodes::SMART_ROUTING_RESP, b"SetOwnershipToFalse"),
            packet(opcodes::EQ_DATA, &[1, 2, 3]),
            packet(0xEE, &[1, 2, 3]),
        ]
    }

    /// The AirPods (or radio noise) can send anything: every truncation of
    /// every packet must be handled without panicking (a panic aborts the
    /// whole app in release builds).
    #[tokio::test]
    async fn truncated_packets_do_not_panic() {
        isolate_data_dir();
        let manager = AACPManager::new();
        for full in valid_packets() {
            for len in 0..=full.len() {
                manager.receive_packet(&full[..len]).await;
            }
        }
    }

    /// The keys arrive in their own packet: an Information packet must not wipe
    /// the stored ones. And they must not show up in logs.
    #[tokio::test]
    async fn keys_survive_information_packets_and_are_not_printed() {
        use crate::devices::enums::{DeviceData, DeviceInformation, DeviceType};
        isolate_data_dir();
        let manager = AACPManager::new();
        let mac: bluer::Address = "00:11:22:33:44:55".parse().unwrap();
        {
            let mut state = manager.state.lock().await;
            state.airpods_mac = Some(mac);
            state.devices.insert(
                mac.to_string(),
                DeviceData { name: "x".into(), type_: DeviceType::AirPods, information: None },
            );
        }
        let information =
            packet(opcodes::INFORMATION, b"\x01\x02\x00\x00AirPods\x00Pods\x00A3063\x00Apple Inc.\x00SERIAL\x00");
        manager.receive_packet(&information).await;
        manager
            .receive_packet(&packet(opcodes::PROXIMITY_KEYS_RSP, &[1, 0x01, 0, 4, 0, 0xAA, 0xBB, 0xCC, 0xDD]))
            .await;
        manager.receive_packet(&information).await;
        let state = manager.state.lock().await;
        let Some(DeviceInformation::AirPods(info)) = &state.devices[&mac.to_string()].information else {
            panic!("no AirPods information stored");
        };
        assert_eq!(info.le_keys.irk, "aabbccdd");
        let printed = format!("{info:?}");
        assert!(!printed.contains("aabbccdd") && printed.contains("<hidden>"), "{printed}");
    }

    #[tokio::test]
    async fn a_silent_or_broken_channel_is_noticed() {
        use super::{Next, next_packet};
        use std::time::Duration;
        use tokio::time::Instant;
        let ok = tokio::sync::Notify::new();
        let soon = || Some(Instant::now() + Duration::from_millis(30));

        // Opened, but nothing ever arrives.
        let never = std::future::pending::<std::io::Result<usize>>();
        assert!(matches!(next_packet(never, soon(), &ok).await, Next::Silent));
        // A slow first packet still counts.
        let slow = async {
            tokio::time::sleep(Duration::from_millis(5)).await;
            Ok(7)
        };
        assert!(matches!(next_packet(slow, soon(), &ok).await, Next::Received(Ok(7))));
        // After the first packet, silence is normal.
        let quiet = async {
            tokio::time::sleep(Duration::from_millis(60)).await;
            Ok(7)
        };
        assert!(matches!(next_packet(quiet, None, &ok).await, Next::Received(Ok(7))));
        // The sender died.
        let failed = tokio::sync::Notify::new();
        failed.notify_one();
        let never = std::future::pending::<std::io::Result<usize>>();
        assert!(matches!(next_packet(never, None, &failed).await, Next::SendFailed));
    }

    /// Counts announced in a packet must not be trusted beyond its length.
    #[tokio::test]
    async fn oversized_counts_are_rejected() {
        isolate_data_dir();
        let manager = AACPManager::new();
        manager.receive_packet(&packet(opcodes::BATTERY_INFO, &[0xFF, 1, 1, 50, 2, 1])).await;
        assert!(manager.state.lock().await.battery_info.is_empty());
        manager
            .receive_packet(&packet(opcodes::PROXIMITY_KEYS_RSP, &[0xFF, 0x01, 0, 0xFF, 0, 1, 2]))
            .await;
        manager.receive_packet(&packet(opcodes::CONNECTED_DEVICES, &[0xFF, 0, 0, 1, 2])).await;
        assert!(manager.state.lock().await.connected_devices.is_empty());
    }

    /// Random bytes after a valid header, for every opcode value.
    #[tokio::test]
    async fn random_packets_do_not_panic() {
        isolate_data_dir();
        let manager = AACPManager::new();
        let mut seed: u32 = 0x2545_F491;
        let mut next = move || {
            seed ^= seed << 13;
            seed ^= seed >> 17;
            seed ^= seed << 5;
            seed
        };
        for round in 0..4000u32 {
            let len = (next() % 48) as usize;
            let body: Vec<u8> = (0..len).map(|_| next() as u8).collect();
            manager.receive_packet(&packet(round as u8, &body)).await;
        }
    }

    #[test]
    fn audio_demux_stops_at_bad_lengths() {
        use crate::bluetooth::aacp_audio::{demux_type58, is_audio};
        let mut sdu = vec![0x04, 0x00, 0x04, 0x00, 0x58, 0x00, 0x01, 0x00];
        assert!(is_audio(&sdu));
        assert!(!is_audio(&sdu[..7]));
        sdu.resize(22, 0);
        // two complete AUs, then one announcing more than is left
        sdu.extend_from_slice(&[0, 0, 0, 0, 2, 0xAA, 0xBB]);
        sdu.extend_from_slice(&[0, 0, 0, 0, 1, 0xCC]);
        sdu.extend_from_slice(&[0, 0, 0, 0, 200, 0xDD]);
        let mut aus = Vec::new();
        assert_eq!(demux_type58(&sdu, |_, au| aus.push(au.to_vec())), 2);
        assert_eq!(aus, vec![vec![0xAA, 0xBB], vec![0xCC]]);
        for len in 0..sdu.len() {
            demux_type58(&sdu[..len], |_, _| {});
        }
    }

    /// A connected-devices packet that announces more entries than it carries
    /// must be rejected, not read past its end.
    #[tokio::test]
    async fn short_connected_devices_packet_is_rejected() {
        isolate_data_dir();
        let manager = AACPManager::new();
        for extra in 0..2 {
            // opcode, 0x00, count = 1, then 8 + `extra` bytes: one or two
            // short of the 10 the entry needs (it starts at offset 5).
            let mut packet = HEADER_BYTES.to_vec();
            packet.extend_from_slice(&[opcodes::CONNECTED_DEVICES, 0x00, 0x01]);
            packet.extend(std::iter::repeat_n(0xAA, 8 + extra));
            manager.receive_packet(&packet).await;
            assert!(manager.state.lock().await.connected_devices.is_empty());
        }
        // A complete one is still accepted.
        let mut packet = HEADER_BYTES.to_vec();
        packet.extend_from_slice(&[opcodes::CONNECTED_DEVICES, 0x00, 0x01]);
        packet.extend(std::iter::repeat_n(0xAA, 10));
        manager.receive_packet(&packet).await;
        assert_eq!(manager.state.lock().await.connected_devices.len(), 1);
    }
}
