use crate::protocol_types::{
    AirPodsLEKeys, BatteryInfo, ControlCommandIdentifiers, ControlCommandStatus,
};
use serde::{Deserialize, Serialize};
use std::fmt::Display;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AirPodsInformation {
    pub name: String,
    pub model_number: String,
    pub manufacturer: String,
    pub serial_number: String,
    pub version1: String,
    pub version2: String,
    pub hardware_revision: String,
    pub updater_identifier: String,
    pub left_serial_number: String,
    pub right_serial_number: String,
    pub version3: String,
    pub le_keys: AirPodsLEKeys,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NothingInformation {
    pub serial_number: String,
    pub firmware_version: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub enum DeviceType {
    AirPods,
    Nothing,
}

impl Display for DeviceType {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            DeviceType::AirPods => write!(f, "AirPods"),
            DeviceType::Nothing => write!(f, "Nothing"),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "kind", content = "data")]
pub enum DeviceInformation {
    AirPods(Box<AirPodsInformation>),
    Nothing(NothingInformation),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceData {
    pub name: String,
    pub type_: DeviceType,
    pub information: Option<DeviceInformation>,
}

#[derive(Clone, Debug)]
pub enum DeviceState {
    AirPods(AirPodsState),
    Nothing(NothingState),
}

impl Display for DeviceState {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            DeviceState::AirPods(_) => write!(f, "AirPods State"),
            DeviceState::Nothing(_) => write!(f, "Nothing State"),
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AirPodsNoiseControlMode {
    Off,
    NoiseCancellation,
    Transparency,
    Adaptive,
}

impl Display for AirPodsNoiseControlMode {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Off => write!(f, "Off"),
            Self::NoiseCancellation => write!(f, "Noise Cancellation"),
            Self::Transparency => write!(f, "Transparency"),
            Self::Adaptive => write!(f, "Adaptive"),
        }
    }
}

impl AirPodsNoiseControlMode {
    pub const ALL_WITH_OFF: &'static [AirPodsNoiseControlMode] = &[
        Self::Off,
        Self::Transparency,
        Self::Adaptive,
        Self::NoiseCancellation,
    ];
    pub const ALL_NO_OFF: &'static [AirPodsNoiseControlMode] =
        &[Self::Transparency, Self::Adaptive, Self::NoiseCancellation];

    pub const fn short_label(self) -> &'static str {
        match self {
            Self::Off => "Off",
            Self::NoiseCancellation => "ANC",
            Self::Transparency => "Transparency",
            Self::Adaptive => "Adaptive",
        }
    }

    pub const fn config_bit(self) -> u8 {
        match self {
            Self::Off => 0x01,
            Self::NoiseCancellation => 0x02,
            Self::Transparency => 0x04,
            Self::Adaptive => 0x08,
        }
    }

    pub fn from_byte(value: &u8) -> Self {
        match value {
            0x01 => Self::Off,
            0x02 => Self::NoiseCancellation,
            0x03 => Self::Transparency,
            0x04 => Self::Adaptive,
            _ => Self::Off,
        }
    }

    pub const fn to_byte(self) -> u8 {
        match self {
            Self::Off => 0x01,
            Self::NoiseCancellation => 0x02,
            Self::Transparency => 0x03,
            Self::Adaptive => 0x04,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MicMode {
    Automatic,
    Right,
    Left,
}

impl MicMode {
    pub const ALL: &'static [MicMode] = &[Self::Automatic, Self::Left, Self::Right];

    pub const fn label(self) -> &'static str {
        match self {
            Self::Automatic => "Auto",
            Self::Left => "Left",
            Self::Right => "Right",
        }
    }

    pub fn from_byte(value: u8) -> Self {
        match value {
            0x01 => Self::Right,
            0x02 => Self::Left,
            _ => Self::Automatic,
        }
    }

    pub const fn to_byte(self) -> u8 {
        match self {
            Self::Automatic => 0x00,
            Self::Right => 0x01,
            Self::Left => 0x02,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum IntervalSpeed {
    Default,
    Slower,
    Slowest,
}

impl IntervalSpeed {
    pub const ALL: &'static [IntervalSpeed] = &[Self::Default, Self::Slower, Self::Slowest];

    pub const fn label(self) -> &'static str {
        match self {
            Self::Default => "Default",
            Self::Slower => "Slower",
            Self::Slowest => "Slowest",
        }
    }

    pub fn from_byte(value: u8) -> Self {
        match value {
            0x01 => Self::Slower,
            0x02 => Self::Slowest,
            _ => Self::Default,
        }
    }

    pub const fn to_byte(self) -> u8 {
        match self {
            Self::Default => 0x00,
            Self::Slower => 0x01,
            Self::Slowest => 0x02,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum VolumeSwipeSpeed {
    Default,
    Longer,
    Longest,
}

impl VolumeSwipeSpeed {
    pub const ALL: &'static [VolumeSwipeSpeed] = &[Self::Default, Self::Longer, Self::Longest];

    pub const fn label(self) -> &'static str {
        match self {
            Self::Default => "Default",
            Self::Longer => "Longer",
            Self::Longest => "Longest",
        }
    }

    /// Verified against Android `AccessibilitySettingsScreen.kt` (values 1, 2, 3).
    pub fn from_byte(value: u8) -> Self {
        match value {
            0x02 => Self::Longer,
            0x03 => Self::Longest,
            _ => Self::Default,
        }
    }

    pub const fn to_byte(self) -> u8 {
        match self {
            Self::Default => 0x01,
            Self::Longer => 0x02,
            Self::Longest => 0x03,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ClickHoldAction {
    NoiseControl,
    DigitalAssistant,
}

impl ClickHoldAction {
    pub const ALL: &'static [ClickHoldAction] = &[Self::NoiseControl, Self::DigitalAssistant];

    pub const fn label(self) -> &'static str {
        match self {
            Self::NoiseControl => "Listening Mode",
            Self::DigitalAssistant => "Assistant",
        }
    }

    pub fn from_byte(value: u8) -> Self {
        match value {
            0x05 => Self::DigitalAssistant,
            _ => Self::NoiseControl,
        }
    }

    pub const fn to_byte(self) -> u8 {
        match self {
            Self::NoiseControl => 0x01,
            Self::DigitalAssistant => 0x05,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CallControlMode {
    /// Mute = press once, Hang up = press twice (`[0x00, 0x03]`).
    MuteOnceHangUpTwice,
    /// Mute = press twice, Hang up = press once (`[0x00, 0x02]`).
    MuteTwiceHangUpOnce,
}

impl CallControlMode {
    pub const ALL: &'static [CallControlMode] =
        &[Self::MuteOnceHangUpTwice, Self::MuteTwiceHangUpOnce];

    pub const fn label(self) -> &'static str {
        match self {
            Self::MuteOnceHangUpTwice => "1x Mute / 2x End",
            Self::MuteTwiceHangUpOnce => "2x Mute / 1x End",
        }
    }

    pub fn from_bytes(value: &[u8]) -> Self {
        if value == [0x00, 0x02] {
            Self::MuteTwiceHangUpOnce
        } else {
            Self::MuteOnceHangUpTwice
        }
    }

    pub const fn to_bytes(self) -> [u8; 2] {
        match self {
            Self::MuteOnceHangUpTwice => [0x00, 0x03],
            Self::MuteTwiceHangUpOnce => [0x00, 0x02],
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AirPodsCapabilities {
    pub listening_mode: bool,
    pub conversation_awareness: bool,
    pub adaptive_audio: bool,
    pub adaptive_volume: bool,
    pub press_and_hold: bool,
    pub stem_controls: bool,
    pub swipe_for_volume: bool,
    pub sleep_detection: bool,
    pub case_speaker: bool,
    pub chime_volume: bool,
    pub hearing_aid: bool,
}

impl AirPodsCapabilities {
    pub const fn all() -> Self {
        Self {
            listening_mode: true,
            conversation_awareness: true,
            adaptive_audio: true,
            adaptive_volume: true,
            press_and_hold: true,
            stem_controls: true,
            swipe_for_volume: true,
            sleep_detection: true,
            case_speaker: true,
            chime_volume: true,
            hearing_aid: true,
        }
    }

    pub const fn has_audio_tab(self) -> bool {
        self.listening_mode
            || self.conversation_awareness
            || self.adaptive_audio
            || self.adaptive_volume
    }

    pub const fn has_accessibility_tab(self) -> bool {
        self.listening_mode || self.case_speaker || self.chime_volume || self.hearing_aid
    }

    /// Resolves supported features from the Apple model number (matched against
    /// `android/.../utils/AirPods.kt`). Empty/unknown model numbers fall back
    /// conservatively so unrecognized future hardware isn't locked out.
    pub fn for_model_number(model_number: &str) -> Self {
        match model_number {
            // AirPods 1 / 2
            "A1523" | "A1722" | "A2032" | "A2031" => Self {
                listening_mode: false,
                conversation_awareness: false,
                adaptive_audio: false,
                adaptive_volume: false,
                press_and_hold: false,
                stem_controls: false,
                swipe_for_volume: false,
                sleep_detection: false,
                case_speaker: false,
                chime_volume: false,
                hearing_aid: false,
            },
            // AirPods 3
            "A2565" | "A2564" => Self {
                listening_mode: false,
                conversation_awareness: false,
                adaptive_audio: false,
                adaptive_volume: false,
                press_and_hold: false,
                stem_controls: true,
                swipe_for_volume: false,
                sleep_detection: false,
                case_speaker: false,
                chime_volume: true,
                hearing_aid: false,
            },
            // AirPods 4 (non-ANC)
            "A3053" | "A3050" | "A3054" => Self {
                listening_mode: false,
                conversation_awareness: false,
                adaptive_audio: false,
                adaptive_volume: true,
                press_and_hold: false,
                stem_controls: true,
                swipe_for_volume: false,
                sleep_detection: true,
                case_speaker: false,
                chime_volume: true,
                hearing_aid: false,
            },
            // AirPods 4 (ANC)
            "A3056" | "A3055" | "A3057" => Self {
                listening_mode: true,
                conversation_awareness: true,
                adaptive_audio: true,
                adaptive_volume: true,
                press_and_hold: true,
                stem_controls: true,
                swipe_for_volume: false,
                sleep_detection: true,
                case_speaker: true,
                chime_volume: true,
                hearing_aid: false,
            },
            // AirPods 5
            "A3531" | "A3532" | "A3533" => Self {
                listening_mode: true,
                conversation_awareness: true,
                adaptive_audio: true,
                adaptive_volume: true,
                press_and_hold: true,
                stem_controls: true,
                swipe_for_volume: false,
                sleep_detection: true,
                case_speaker: true,
                chime_volume: true,
                hearing_aid: false,
            },
            // AirPods 5 with Wireless Charging Case
            "A3439" | "A3440" | "A3441" => Self {
                listening_mode: true,
                conversation_awareness: true,
                adaptive_audio: true,
                adaptive_volume: true,
                press_and_hold: true,
                stem_controls: true,
                swipe_for_volume: true,
                sleep_detection: true,
                case_speaker: true,
                chime_volume: true,
                hearing_aid: false,
            },
            // AirPods Pro 1
            "A2084" | "A2083" => Self {
                listening_mode: true,
                conversation_awareness: false,
                adaptive_audio: false,
                adaptive_volume: false,
                press_and_hold: true,
                stem_controls: true,
                swipe_for_volume: false,
                sleep_detection: false,
                case_speaker: false,
                chime_volume: true,
                hearing_aid: false,
            },
            // AirPods Pro 2 (Lightning & USB-C)
            "A2931" | "A2699" | "A2698" | "A3047" | "A3048" | "A3049" => Self {
                listening_mode: true,
                conversation_awareness: true,
                adaptive_audio: true,
                adaptive_volume: true,
                press_and_hold: true,
                stem_controls: true,
                swipe_for_volume: true,
                sleep_detection: true,
                case_speaker: true,
                chime_volume: true,
                hearing_aid: true,
            },
            // AirPods Pro 3
            "A3063" | "A3064" | "A3065" => Self::all(),
            // AirPods Max (Lightning & USB-C)
            "A2096" | "A3184" => Self {
                listening_mode: true,
                conversation_awareness: false,
                adaptive_audio: false,
                adaptive_volume: false,
                press_and_hold: false,
                stem_controls: false,
                swipe_for_volume: false,
                sleep_detection: false,
                case_speaker: false,
                chime_volume: true,
                hearing_aid: false,
            },
            // Empty or unknown future model: don't hide controls prematurely
            _ => Self::all(),
        }
    }
}

pub fn airpods_model_name(model_number: &str) -> Option<&'static str> {
    match model_number {
        "A1523" | "A1722" => Some("AirPods 1"),
        "A2032" | "A2031" => Some("AirPods 2"),
        "A2565" | "A2564" => Some("AirPods 3"),
        "A3053" | "A3050" | "A3054" => Some("AirPods 4"),
        "A3056" | "A3055" | "A3057" => Some("AirPods 4 (ANC)"),
        "A3531" | "A3532" | "A3533" => Some("AirPods 5"),
        "A3439" | "A3440" | "A3441" => Some("AirPods 5 (Wireless Charging Case)"),
        "A2084" | "A2083" => Some("AirPods Pro 1"),
        "A2931" | "A2699" | "A2698" => Some("AirPods Pro 2 (Lightning)"),
        "A3047" | "A3048" | "A3049" => Some("AirPods Pro 2 (USB-C)"),
        "A3063" | "A3064" | "A3065" => Some("AirPods Pro 3"),
        "A2096" => Some("AirPods Max (Lightning)"),
        "A3184" => Some("AirPods Max (USB-C)"),
        _ => None,
    }
}

#[derive(Clone, Debug)]
pub struct AirPodsState {
    pub device_name: String,
    pub rename_draft: String,
    pub noise_control_mode: AirPodsNoiseControlMode,
    pub allow_off_mode: bool,
    pub one_bud_anc: bool,
    /// Raw `AutoAncStrength` byte (0 = pass max noise, 100 = max noise reduction).
    /// UI displays `100 - auto_anc_strength` to match Android.
    pub auto_anc_strength: u8,
    pub conversation_awareness_enabled: bool,
    pub personalized_volume_enabled: bool,
    pub listening_mode_configs: u8,
    pub click_hold_right: ClickHoldAction,
    pub click_hold_left: ClickHoldAction,
    pub double_click_interval: IntervalSpeed,
    pub click_hold_interval: IntervalSpeed,
    pub volume_swipe_enabled: bool,
    pub volume_swipe_interval: VolumeSwipeSpeed,
    pub chime_volume: u8,
    pub mic_mode: MicMode,
    pub call_control_mode: CallControlMode,
    pub ear_detection_enabled: bool,
    pub auto_connect_enabled: bool,
    pub sleep_detection_enabled: bool,
    pub in_case_tone_enabled: bool,
    pub hearing_aid_enrolled: u8,
    pub hearing_aid_enabled: bool,
    pub hearing_assist_enabled: bool,
    pub battery: Vec<BatteryInfo>,
}

impl AirPodsState {
    pub fn from_control_commands(
        device_name: String,
        battery: Vec<BatteryInfo>,
        statuses: &[ControlCommandStatus],
    ) -> Self {
        let mut state = Self {
            rename_draft: device_name.clone(),
            device_name,
            noise_control_mode: AirPodsNoiseControlMode::Transparency,
            allow_off_mode: false,
            one_bud_anc: false,
            auto_anc_strength: 50,
            conversation_awareness_enabled: false,
            personalized_volume_enabled: false,
            listening_mode_configs: 0x06, // ANC + Transparency default
            click_hold_right: ClickHoldAction::NoiseControl,
            click_hold_left: ClickHoldAction::NoiseControl,
            double_click_interval: IntervalSpeed::Default,
            click_hold_interval: IntervalSpeed::Default,
            volume_swipe_enabled: false,
            volume_swipe_interval: VolumeSwipeSpeed::Default,
            chime_volume: 75,
            mic_mode: MicMode::Automatic,
            call_control_mode: CallControlMode::MuteOnceHangUpTwice,
            ear_detection_enabled: true,
            auto_connect_enabled: true,
            sleep_detection_enabled: false,
            in_case_tone_enabled: true,
            hearing_aid_enrolled: 0x02,
            hearing_aid_enabled: false,
            hearing_assist_enabled: false,
            battery,
        };

        for status in statuses {
            state.apply_control_command(status);
        }
        state
    }

    /// Returns `true` if the command was recognized and applied.
    pub fn apply_control_command(&mut self, status: &ControlCommandStatus) -> bool {
        let first = status.value.first().copied();
        match status.identifier {
            ControlCommandIdentifiers::ListeningMode => {
                if let Some(b) = first {
                    self.noise_control_mode = AirPodsNoiseControlMode::from_byte(&b);
                    return true;
                }
            }
            ControlCommandIdentifiers::AllowOffOption => {
                if let Some(b) = first {
                    self.allow_off_mode = b == 0x01;
                    if !self.allow_off_mode
                        && self.noise_control_mode == AirPodsNoiseControlMode::Off
                    {
                        self.noise_control_mode = AirPodsNoiseControlMode::Transparency;
                    }
                    return true;
                }
            }
            ControlCommandIdentifiers::OneBudAncMode => {
                if let Some(b) = first {
                    self.one_bud_anc = b == 0x01;
                    return true;
                }
            }
            ControlCommandIdentifiers::AutoAncStrength => {
                if let Some(b) = first {
                    self.auto_anc_strength = b.min(100);
                    return true;
                }
            }
            ControlCommandIdentifiers::ConversationDetectConfig => {
                if let Some(b) = first {
                    self.conversation_awareness_enabled = b == 0x01;
                    return true;
                }
            }
            ControlCommandIdentifiers::AdaptiveVolumeConfig => {
                if let Some(b) = first {
                    self.personalized_volume_enabled = b == 0x01;
                    return true;
                }
            }
            ControlCommandIdentifiers::ListeningModeConfigs => {
                if let Some(b) = first {
                    self.listening_mode_configs = b & 0x0F;
                    return true;
                }
            }
            ControlCommandIdentifiers::ClickHoldMode => {
                if let Some(&r) = status.value.first() {
                    self.click_hold_right = ClickHoldAction::from_byte(r);
                    if let Some(&l) = status.value.get(1) {
                        self.click_hold_left = ClickHoldAction::from_byte(l);
                    }
                    return true;
                }
            }
            ControlCommandIdentifiers::DoubleClickInterval => {
                if let Some(b) = first {
                    self.double_click_interval = IntervalSpeed::from_byte(b);
                    return true;
                }
            }
            ControlCommandIdentifiers::ClickHoldInterval => {
                if let Some(b) = first {
                    self.click_hold_interval = IntervalSpeed::from_byte(b);
                    return true;
                }
            }
            ControlCommandIdentifiers::VolumeSwipeMode => {
                if let Some(b) = first {
                    self.volume_swipe_enabled = b == 0x01;
                    return true;
                }
            }
            ControlCommandIdentifiers::VolumeSwipeInterval => {
                if let Some(b) = first {
                    self.volume_swipe_interval = VolumeSwipeSpeed::from_byte(b);
                    return true;
                }
            }
            ControlCommandIdentifiers::ChimeVolume => {
                if let Some(b) = first {
                    self.chime_volume = b.min(100);
                    return true;
                }
            }
            ControlCommandIdentifiers::MicMode => {
                if let Some(b) = first {
                    self.mic_mode = MicMode::from_byte(b);
                    return true;
                }
            }
            ControlCommandIdentifiers::CallManagementConfig => {
                if !status.value.is_empty() {
                    self.call_control_mode = CallControlMode::from_bytes(&status.value);
                    return true;
                }
            }
            ControlCommandIdentifiers::EarDetectionConfig => {
                if let Some(b) = first {
                    self.ear_detection_enabled = b == 0x01;
                    return true;
                }
            }
            ControlCommandIdentifiers::AutomaticConnectionConfig => {
                if let Some(b) = first {
                    self.auto_connect_enabled = b == 0x01;
                    return true;
                }
            }
            ControlCommandIdentifiers::SleepDetectionConfig => {
                if let Some(b) = first {
                    self.sleep_detection_enabled = b == 0x01;
                    return true;
                }
            }
            ControlCommandIdentifiers::InCaseToneConfig => {
                if let Some(b) = first {
                    self.in_case_tone_enabled = b == 0x01;
                    return true;
                }
            }
            ControlCommandIdentifiers::HearingAid => {
                if let Some(&enrolled) = status.value.first() {
                    self.hearing_aid_enrolled = enrolled;
                    if let Some(&enabled) = status.value.get(1) {
                        self.hearing_aid_enabled = enabled == 0x01;
                    }
                    return true;
                }
            }
            ControlCommandIdentifiers::HearingAssistConfig => {
                if let Some(b) = first {
                    self.hearing_assist_enabled = b == 0x01;
                    return true;
                }
            }
            _ => {}
        }
        false
    }

    pub fn available_listening_modes(&self) -> &'static [AirPodsNoiseControlMode] {
        if self.allow_off_mode {
            AirPodsNoiseControlMode::ALL_WITH_OFF
        } else {
            AirPodsNoiseControlMode::ALL_NO_OFF
        }
    }

    /// Computes a new `ListeningModeConfigs` bitmask when toggling a mode.
    /// Returns `None` if removing the mode would leave fewer than 2 visible modes active.
    pub fn toggled_listening_mode_config(&self, mode: AirPodsNoiseControlMode) -> Option<u8> {
        let bit = mode.config_bit();
        let current = self.listening_mode_configs & 0x0F;
        let visible_mask = if self.allow_off_mode { 0x0F } else { 0x0E };
        if (current & bit) != 0 {
            let next = current & !bit;
            if (next & visible_mask).count_ones() >= 2 {
                Some(next)
            } else {
                None
            }
        } else {
            Some(current | bit)
        }
    }

    pub fn hearing_aid_active(&self) -> bool {
        self.hearing_aid_enabled && self.hearing_assist_enabled
    }

    /// Adaptive audio slider value in UI space (`100 - raw`, higher = more cancellation).
    pub fn adaptive_ui_level(&self) -> u8 {
        100u8.saturating_sub(self.auto_anc_strength.min(100))
    }
}

#[derive(Clone, Debug)]
pub struct NothingState {
    pub anc_mode: NothingAncMode,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum NothingAncMode {
    Off,
    LowNoiseCancellation,
    MidNoiseCancellation,
    HighNoiseCancellation,
    AdaptiveNoiseCancellation,
    Transparency,
}

impl NothingAncMode {
    pub const ALL: &'static [NothingAncMode] = &[
        Self::Off,
        Self::Transparency,
        Self::AdaptiveNoiseCancellation,
        Self::LowNoiseCancellation,
        Self::MidNoiseCancellation,
        Self::HighNoiseCancellation,
    ];

    pub const fn short_label(self) -> &'static str {
        match self {
            Self::Off => "Off",
            Self::LowNoiseCancellation => "Low",
            Self::MidNoiseCancellation => "Mid",
            Self::HighNoiseCancellation => "High",
            Self::AdaptiveNoiseCancellation => "Adaptive",
            Self::Transparency => "Transparency",
        }
    }

    #[allow(dead_code)]
    pub fn from_byte(value: u8) -> Self {
        match value {
            0x03 => Self::LowNoiseCancellation,
            0x02 => Self::MidNoiseCancellation,
            0x01 => Self::HighNoiseCancellation,
            0x04 => Self::AdaptiveNoiseCancellation,
            0x07 => Self::Transparency,
            0x05 => Self::Off,
            _ => Self::Off,
        }
    }

    pub const fn to_byte(self) -> u8 {
        match self {
            Self::LowNoiseCancellation => 0x03,
            Self::MidNoiseCancellation => 0x02,
            Self::HighNoiseCancellation => 0x01,
            Self::AdaptiveNoiseCancellation => 0x04,
            Self::Transparency => 0x07,
            Self::Off => 0x05,
        }
    }
}

impl Display for NothingAncMode {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Off => write!(f, "Off"),
            Self::LowNoiseCancellation => write!(f, "Low Noise Cancellation"),
            Self::MidNoiseCancellation => write!(f, "Mid Noise Cancellation"),
            Self::HighNoiseCancellation => write!(f, "High Noise Cancellation"),
            Self::AdaptiveNoiseCancellation => write!(f, "Adaptive Noise Cancellation"),
            Self::Transparency => write!(f, "Transparency"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cmd(identifier: ControlCommandIdentifiers, value: Vec<u8>) -> ControlCommandStatus {
        ControlCommandStatus { identifier, value }
    }

    #[test]
    fn applies_all_airpods_control_commands() {
        let statuses = vec![
            cmd(ControlCommandIdentifiers::ListeningMode, vec![0x04]),
            cmd(ControlCommandIdentifiers::AllowOffOption, vec![0x01]),
            cmd(ControlCommandIdentifiers::OneBudAncMode, vec![0x01]),
            cmd(ControlCommandIdentifiers::AutoAncStrength, vec![35]),
            cmd(
                ControlCommandIdentifiers::ConversationDetectConfig,
                vec![0x01],
            ),
            cmd(ControlCommandIdentifiers::AdaptiveVolumeConfig, vec![0x01]),
            cmd(ControlCommandIdentifiers::ListeningModeConfigs, vec![0x0F]),
            cmd(ControlCommandIdentifiers::ClickHoldMode, vec![0x05, 0x01]),
            cmd(ControlCommandIdentifiers::DoubleClickInterval, vec![0x02]),
            cmd(ControlCommandIdentifiers::ClickHoldInterval, vec![0x01]),
            cmd(ControlCommandIdentifiers::VolumeSwipeMode, vec![0x01]),
            cmd(ControlCommandIdentifiers::VolumeSwipeInterval, vec![0x03]),
            cmd(ControlCommandIdentifiers::ChimeVolume, vec![80, 0x50]),
            cmd(ControlCommandIdentifiers::MicMode, vec![0x02]),
            cmd(
                ControlCommandIdentifiers::CallManagementConfig,
                vec![0x00, 0x02],
            ),
            cmd(ControlCommandIdentifiers::EarDetectionConfig, vec![0x02]),
            cmd(
                ControlCommandIdentifiers::AutomaticConnectionConfig,
                vec![0x02],
            ),
            cmd(ControlCommandIdentifiers::SleepDetectionConfig, vec![0x01]),
            cmd(ControlCommandIdentifiers::InCaseToneConfig, vec![0x02]),
            cmd(ControlCommandIdentifiers::HearingAid, vec![0x01, 0x01]),
            cmd(ControlCommandIdentifiers::HearingAssistConfig, vec![0x01]),
        ];

        let state = AirPodsState::from_control_commands("My AirPods".into(), vec![], &statuses);
        assert_eq!(state.noise_control_mode, AirPodsNoiseControlMode::Adaptive);
        assert!(state.allow_off_mode);
        assert!(state.one_bud_anc);
        assert_eq!(state.auto_anc_strength, 35);
        assert_eq!(state.adaptive_ui_level(), 65);
        assert!(state.conversation_awareness_enabled);
        assert!(state.personalized_volume_enabled);
        assert_eq!(state.listening_mode_configs, 0x0F);
        assert_eq!(state.click_hold_right, ClickHoldAction::DigitalAssistant);
        assert_eq!(state.click_hold_left, ClickHoldAction::NoiseControl);
        assert_eq!(state.double_click_interval, IntervalSpeed::Slowest);
        assert_eq!(state.click_hold_interval, IntervalSpeed::Slower);
        assert!(state.volume_swipe_enabled);
        assert_eq!(state.volume_swipe_interval, VolumeSwipeSpeed::Longest);
        assert_eq!(state.chime_volume, 80);
        assert_eq!(state.mic_mode, MicMode::Left);
        assert_eq!(
            state.call_control_mode,
            CallControlMode::MuteTwiceHangUpOnce
        );
        assert!(!state.ear_detection_enabled);
        assert!(!state.auto_connect_enabled);
        assert!(state.sleep_detection_enabled);
        assert!(!state.in_case_tone_enabled);
        assert_eq!(state.hearing_aid_enrolled, 0x01);
        assert!(state.hearing_aid_active());
    }

    #[test]
    fn listening_mode_configs_enforces_minimum_two_modes() {
        let mut state = AirPodsState::from_control_commands("Pods".into(), vec![], &[]);
        state.listening_mode_configs = 0x06; // ANC + Transparency
        assert_eq!(
            state.toggled_listening_mode_config(AirPodsNoiseControlMode::NoiseCancellation),
            None
        );
        assert_eq!(
            state.toggled_listening_mode_config(AirPodsNoiseControlMode::Adaptive),
            Some(0x0E)
        );
        state.listening_mode_configs = 0x0E;
        assert_eq!(
            state.toggled_listening_mode_config(AirPodsNoiseControlMode::NoiseCancellation),
            Some(0x0C)
        );
    }

    #[test]
    fn available_listening_modes_respects_allow_off() {
        let mut state = AirPodsState::from_control_commands("Pods".into(), vec![], &[]);
        assert!(
            !state
                .available_listening_modes()
                .contains(&AirPodsNoiseControlMode::Off)
        );
        state.allow_off_mode = true;
        assert_eq!(
            state.available_listening_modes()[0],
            AirPodsNoiseControlMode::Off
        );
    }

    #[test]
    fn volume_swipe_interval_matches_android_bytes() {
        assert_eq!(VolumeSwipeSpeed::Default.to_byte(), 0x01);
        assert_eq!(VolumeSwipeSpeed::Longer.to_byte(), 0x02);
        assert_eq!(VolumeSwipeSpeed::Longest.to_byte(), 0x03);
        assert_eq!(VolumeSwipeSpeed::from_byte(0x01), VolumeSwipeSpeed::Default);
        assert_eq!(VolumeSwipeSpeed::from_byte(0x02), VolumeSwipeSpeed::Longer);
        assert_eq!(VolumeSwipeSpeed::from_byte(0x03), VolumeSwipeSpeed::Longest);
    }

    #[test]
    fn nothing_anc_mode_round_trip() {
        for &mode in NothingAncMode::ALL {
            assert_eq!(NothingAncMode::from_byte(mode.to_byte()), mode);
        }
        assert_eq!(NothingAncMode::from_byte(0xFF), NothingAncMode::Off);
    }

    #[test]
    fn airpods_capabilities_match_model_hardware() {
        let ap3 = AirPodsCapabilities::for_model_number("A2564");
        assert!(!ap3.listening_mode);
        assert!(!ap3.conversation_awareness);
        assert!(!ap3.adaptive_audio);
        assert!(!ap3.adaptive_volume);
        assert!(!ap3.swipe_for_volume);
        assert!(!ap3.hearing_aid);
        assert!(!ap3.sleep_detection);
        assert!(!ap3.case_speaker);
        assert!(ap3.stem_controls);
        assert!(ap3.chime_volume);
        assert!(!ap3.has_audio_tab());
        assert!(ap3.has_accessibility_tab());
        assert_eq!(airpods_model_name("A2564"), Some("AirPods 3"));

        let pro2 = AirPodsCapabilities::for_model_number("A3048");
        assert!(pro2.listening_mode);
        assert!(pro2.conversation_awareness);
        assert!(pro2.adaptive_audio);
        assert!(pro2.swipe_for_volume);
        assert!(pro2.hearing_aid);
        assert!(pro2.case_speaker);
        assert!(pro2.has_audio_tab());

        let pro1 = AirPodsCapabilities::for_model_number("A2084");
        assert!(pro1.listening_mode);
        assert!(!pro1.conversation_awareness);
        assert!(!pro1.adaptive_audio);
        assert!(!pro1.hearing_aid);
        assert!(!pro1.case_speaker);

        let ap4 = AirPodsCapabilities::for_model_number("A3053");
        assert!(!ap4.listening_mode);
        assert!(ap4.adaptive_volume);
        assert!(ap4.sleep_detection);
        assert!(ap4.has_audio_tab());

        let ap5 = AirPodsCapabilities::for_model_number("A3531");
        assert!(ap5.listening_mode && ap5.adaptive_audio && !ap5.swipe_for_volume);
        assert_eq!(airpods_model_name("A3531"), Some("AirPods 5"));

        let ap5_wcc = AirPodsCapabilities::for_model_number("A3439");
        assert!(ap5_wcc.swipe_for_volume && !ap5_wcc.hearing_aid);

        let unknown = AirPodsCapabilities::for_model_number("A9999");
        assert_eq!(unknown, AirPodsCapabilities::all());
    }

    #[test]
    fn allow_off_false_resets_mode_and_excludes_hidden_bit_from_cycle_count() {
        let mut state = AirPodsState::from_control_commands(
            "Test".to_string(),
            vec![],
            &[
                cmd(ControlCommandIdentifiers::AllowOffOption, vec![0x01]),
                cmd(ControlCommandIdentifiers::ListeningMode, vec![0x01]),
                cmd(ControlCommandIdentifiers::ListeningModeConfigs, vec![0x07]),
            ],
        );
        assert_eq!(state.noise_control_mode, AirPodsNoiseControlMode::Off);
        state.apply_control_command(&cmd(ControlCommandIdentifiers::AllowOffOption, vec![0x02]));
        assert_eq!(
            state.noise_control_mode,
            AirPodsNoiseControlMode::Transparency
        );
        assert!(
            state
                .toggled_listening_mode_config(AirPodsNoiseControlMode::NoiseCancellation)
                .is_none()
        );
    }
}
