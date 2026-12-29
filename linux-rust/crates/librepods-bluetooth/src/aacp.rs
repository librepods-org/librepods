use bluer::{
    Address, AddressType, Error, Result,
    l2cap::{SeqPacket, Socket, SocketAddr},
};
use librepods_core::models::{AirPodsInformation, DeviceData, DeviceInformation, DeviceType};
pub use librepods_core::protocol_types::*;
use librepods_core::settings::get_devices_path;
use log::{debug, error, info};
use serde_json;
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::{Mutex, mpsc};
use tokio::task::JoinSet;
use tokio::time::{Instant, sleep};

const PSM: u16 = 0x1001;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const POLL_INTERVAL: Duration = Duration::from_millis(200);
const HEADER_BYTES: [u8; 4] = [0x04, 0x00, 0x04, 0x00];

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
    #[allow(dead_code)]
    pub const SEND_CONNECTED_MAC: u8 = 0x14;
    #[allow(dead_code)]
    pub const HEADTRACKING: u8 = 0x17;
    #[allow(dead_code)]
    pub const TIPI_3: u8 = 0x0C;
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
}

impl AACPManager {
    pub fn new() -> Self {
        AACPManager {
            state: Arc::new(Mutex::new(AACPManagerState::new())),
            tasks: Arc::new(Mutex::new(JoinSet::new())),
        }
    }

    pub async fn connect(&mut self, addr: Address) {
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
                return;
            }
        };

        let seq_packet =
            match tokio::time::timeout(CONNECT_TIMEOUT, socket.connect(target_sa)).await {
                Ok(Ok(s)) => Arc::new(s),
                Ok(Err(e)) => {
                    error!("L2CAP connect failed: {}", e);
                    return;
                }
                Err(_) => {
                    error!("L2CAP connect timed out");
                    return;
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
                        return;
                    }
                    error!("Error getting peer address: {}", e);
                }
            }
            if start.elapsed() >= CONNECT_TIMEOUT {
                error!("Timed out waiting for L2CAP connection to be fully established.");
                return;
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

        let mut tasks = self.tasks.lock().await;
        tasks.spawn(recv_thread(manager_clone, seq_packet.clone()));
        tasks.spawn(send_thread(rx, seq_packet));
    }

    async fn send_packet(&self, data: &[u8]) -> Result<()> {
        let state = self.state.lock().await;
        if let Some(sender) = &state.sender {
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
        // send initial value if available
        if let Some(status) = state
            .control_command_status_list
            .iter()
            .find(|s| s.identifier == identifier)
        {
            let _ = tx.send(status.value.clone());
        }
        state
            .control_command_subscribers
            .entry(identifier)
            .or_default()
            .push(tx);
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
                            0x00 => BatteryStatus::NotCharging,
                            0x01 => BatteryStatus::Charging,
                            0x02 => BatteryStatus::NotCharging,
                            0x04 => BatteryStatus::Disconnected,
                            0x05 => BatteryStatus::OptimizedCharging,
                            other => {
                                debug!(
                                    "Unknown battery status {:#04x}, treating as NotCharging",
                                    other
                                );
                                BatteryStatus::NotCharging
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
                    error!(
                        "Unknown Control Command identifier: {:#04x}",
                        identifier_byte
                    );
                }
            }
            opcodes::EAR_DETECTION => {
                if packet.len() < 8 {
                    error!("Ear Detection packet too short: {}", hex::encode(packet));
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
                if strings.is_empty() {
                    error!(
                        "Information packet contained no strings: {}",
                        hex::encode(payload)
                    );
                    return;
                }
                strings.remove(0);
                let info = AirPodsInformation {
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
                    le_keys: AirPodsLEKeys {
                        irk: "".to_string(),
                        enc_key: "".to_string(),
                    },
                };
                let mut state = self.state.lock().await;
                if let Some(mac) = state.airpods_mac {
                    let mac_str = mac.to_string();
                    let device_data = state.devices.entry(mac_str.clone()).or_insert(DeviceData {
                        name: info.name.clone(),
                        type_: DeviceType::AirPods,
                        information: None,
                    });
                    if !info.name.is_empty() {
                        device_data.name = info.name.clone();
                    }
                    device_data.information =
                        Some(DeviceInformation::AirPods(Box::new(info.clone())));
                }
                let json = match serde_json::to_string(&state.devices) {
                    Ok(j) => j,
                    Err(e) => {
                        error!("Failed to serialize devices: {}", e);
                        return;
                    }
                };
                if let Some(parent) = get_devices_path().parent()
                    && let Err(e) = tokio::fs::create_dir_all(&parent).await
                {
                    error!("Failed to create directory for devices: {}", e);
                    return;
                }
                if let Err(e) = tokio::fs::write(&get_devices_path(), json).await {
                    error!("Failed to save devices: {}", e);
                }
                if let Some(event_tx) = state.event_tx.clone() {
                    let _ = event_tx.send(AACPEvent::InformationUpdated);
                }
                info!("Received Information: {:?}", info);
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
                            "Proximity Keys Response packet too short while parsing keys: {}",
                            hex::encode(payload)
                        );
                        return;
                    }
                    let key_type = payload[offset];
                    let key_length = payload[offset + 2] as usize;
                    offset += 4;
                    if offset + key_length > payload.len() {
                        error!(
                            "Proximity Keys Response packet too short for key data: {}",
                            hex::encode(payload)
                        );
                        return;
                    }
                    let key_data = payload[offset..offset + key_length].to_vec();
                    keys.push((key_type, key_data));
                    offset += key_length;
                }
                info!(
                    "Received Proximity Keys Response: {:?}",
                    keys.iter()
                        .map(|(kt, kd)| (kt, hex::encode(kd)))
                        .collect::<Vec<_>>()
                );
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
                let json = match serde_json::to_string(&state.devices) {
                    Ok(j) => j,
                    Err(e) => {
                        error!("Failed to serialize devices: {}", e);
                        return;
                    }
                };
                if let Some(parent) = get_devices_path().parent()
                    && let Err(e) = tokio::fs::create_dir_all(&parent).await
                {
                    error!("Failed to create directory for devices: {}", e);
                    return;
                }
                if let Err(e) = tokio::fs::write(&get_devices_path(), json).await {
                    error!("Failed to save devices: {}", e);
                }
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
                if payload.len() < 3 + count * 8 {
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
                let packet_string = String::from_utf8_lossy(&payload[2..]);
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
        let data = vec![
            key_types.iter().fold(0u8, |acc, kt| acc | (*kt as u8)),
            0x00,
        ];
        let packet = [opcode.as_slice(), data.as_slice()].concat();
        self.send_data_packet(&packet).await
    }

    pub async fn send_rename_packet(&self, name: &str) -> Result<()> {
        let name_bytes = name.as_bytes();
        let size = u8::try_from(name_bytes.len()).map_err(|_| {
            Error::from(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                "Device name must be 255 bytes or fewer",
            ))
        })?;
        let mut packet = Vec::with_capacity(6 + name_bytes.len());
        packet.push(opcodes::RENAME);
        packet.push(0x00);
        packet.push(0x01);
        packet.push(size);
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
        let target_mac_bytes = parse_mac_reversed(target_mac_address)?;
        buffer.extend_from_slice(&target_mac_bytes);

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
        let target_mac_bytes = parse_mac_reversed(target_mac_address)?;
        buffer.extend_from_slice(&target_mac_bytes);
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
        let target_mac_bytes = parse_mac_reversed(target_mac_address)?;
        buffer.extend_from_slice(&target_mac_bytes);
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
        let target_mac_bytes = parse_mac_reversed(target_mac_address)?;
        buffer.extend_from_slice(&target_mac_bytes);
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

    #[allow(dead_code)]
    pub async fn send_hijack_reversed(&self, target_mac_address: &str) -> Result<()> {
        let opcode = [opcodes::SMART_ROUTING, 0x00];
        let mut buffer = Vec::with_capacity(97);
        let target_mac_bytes = parse_mac_reversed(target_mac_address)?;
        buffer.extend_from_slice(&target_mac_bytes);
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
        let target_mac_bytes = parse_mac_reversed(target_mac_address)?;
        buffer.extend_from_slice(&target_mac_bytes);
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

impl Default for AACPManager {
    fn default() -> Self {
        Self::new()
    }
}

fn parse_mac_reversed(mac: &str) -> Result<[u8; 6]> {
    let parts: Vec<&str> = mac.split(':').collect();
    if parts.len() != 6 {
        return Err(Error::from(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("Invalid MAC address: {}", mac),
        )));
    }
    let mut out = [0u8; 6];
    for (i, part) in parts.iter().rev().enumerate() {
        out[i] = u8::from_str_radix(part, 16).map_err(|e| {
            Error::from(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                format!("Invalid MAC byte '{}': {}", part, e),
            ))
        })?;
    }
    Ok(out)
}

async fn recv_thread(manager: AACPManager, sp: Arc<SeqPacket>) {
    let mut buf = vec![0u8; 1024];
    loop {
        match sp.recv(&mut buf).await {
            Ok(0) => {
                info!("Remote closed the connection.");
                break;
            }
            Ok(n) => {
                let data = &buf[..n];
                debug!("Received {} bytes: {}", n, hex::encode(data));
                manager.receive_packet(data).await;
            }
            Err(e) => {
                debug!("Read error: {}", e);
                info!(
                    "We have probably disconnected, clearing state variables (owns=false, connected_devices=empty, control_command_status_list=empty)."
                );
                let mut state = manager.state.lock().await;
                state.owns = false;
                state.connected_devices.clear();
                state.control_command_status_list.clear();
                break;
            }
        }
    }
    let mut state = manager.state.lock().await;
    state.sender = None;
}

async fn send_thread(mut rx: mpsc::Receiver<Vec<u8>>, sp: Arc<SeqPacket>) {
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
                    return;
                }
            }
        }
    }
    info!("Send thread finished.");
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(opcode: u8, body: &[u8]) -> Vec<u8> {
        let mut buf = Vec::with_capacity(5 + body.len());
        buf.extend_from_slice(&HEADER_BYTES);
        buf.push(opcode);
        buf.extend_from_slice(body);
        buf
    }

    #[tokio::test]
    async fn ignores_bad_header_and_truncated_packets() {
        let manager = AACPManager::new();
        let (tx, mut rx) = mpsc::unbounded_channel();
        manager.set_event_channel(tx).await;

        manager
            .receive_packet(&[0x01, 0x02, 0x03, 0x04, 0x04])
            .await;
        manager.receive_packet(&HEADER_BYTES).await;
        // Truncated EAR_DETECTION, BATTERY_INFO, CONTROL_COMMAND, STEM_PRESS, INFORMATION
        manager
            .receive_packet(&packet(opcodes::EAR_DETECTION, &[0x00, 0x00]))
            .await;
        manager
            .receive_packet(&packet(opcodes::BATTERY_INFO, &[0x00, 0x01]))
            .await;
        manager
            .receive_packet(&packet(opcodes::CONTROL_COMMAND, &[0x00, 0x0D, 0x02]))
            .await;
        manager
            .receive_packet(&packet(opcodes::STEM_PRESS, &[0x00, 0x06]))
            .await;
        manager
            .receive_packet(&packet(
                opcodes::INFORMATION,
                &[0x00, 0x00, 0x00, 0x00, 0x00, 0x00],
            ))
            .await;

        assert!(rx.try_recv().is_err());
    }

    #[tokio::test]
    async fn parses_battery_info_packet() {
        let manager = AACPManager::new();
        let (tx, mut rx) = mpsc::unbounded_channel();
        manager.set_event_channel(tx).await;

        let pkt = packet(
            opcodes::BATTERY_INFO,
            &[
                0x00, 0x03, // count = 3
                0x04, 0x01, 80, 0x02, 0x00, // Left: 80%, NotCharging
                0x02, 0x01, 75, 0x01, 0x00, // Right: 75%, Charging
                0x08, 0x01, 0, 0x04, 0x00, // Case: 0%, Disconnected
            ],
        );
        manager.receive_packet(&pkt).await;

        match rx.try_recv().unwrap() {
            AACPEvent::BatteryInfo(info) => {
                assert_eq!(info.len(), 3);
                assert_eq!(info[0].component, BatteryComponent::Left);
                assert_eq!(info[0].level, 80);
                assert_eq!(info[0].status, BatteryStatus::NotCharging);
                assert_eq!(info[1].component, BatteryComponent::Right);
                assert_eq!(info[1].level, 75);
                assert_eq!(info[1].status, BatteryStatus::Charging);
                assert_eq!(info[2].component, BatteryComponent::Case);
                assert_eq!(info[2].status, BatteryStatus::Disconnected);
            }
            other => panic!("Unexpected event: {other:?}"),
        }
    }

    #[tokio::test]
    async fn parses_control_command_and_notifies_subscriber() {
        let manager = AACPManager::new();
        let (event_tx, mut event_rx) = mpsc::unbounded_channel();
        let (sub_tx, mut sub_rx) = mpsc::unbounded_channel();
        manager.set_event_channel(event_tx).await;
        manager
            .subscribe_to_control_command(ControlCommandIdentifiers::ListeningMode, sub_tx)
            .await;

        let pkt = packet(
            opcodes::CONTROL_COMMAND,
            &[
                0x00,
                ControlCommandIdentifiers::ListeningMode as u8,
                0x02,
                0x00,
                0x00,
                0x00,
            ],
        );
        manager.receive_packet(&pkt).await;
        assert_eq!(sub_rx.try_recv().unwrap(), vec![0x02]);
        assert!(matches!(
            event_rx.try_recv().unwrap(),
            AACPEvent::ControlCommand(ControlCommandStatus {
                identifier: ControlCommandIdentifiers::ListeningMode,
                ..
            })
        ));

        // Late subscriber receives cached value immediately
        let (late_tx, mut late_rx) = mpsc::unbounded_channel();
        manager
            .subscribe_to_control_command(ControlCommandIdentifiers::ListeningMode, late_tx)
            .await;
        assert_eq!(late_rx.try_recv().unwrap(), vec![0x02]);

        // OwnsConnection updates state flag
        let owns_pkt = packet(
            opcodes::CONTROL_COMMAND,
            &[
                0x00,
                ControlCommandIdentifiers::OwnsConnection as u8,
                0x01,
                0x00,
                0x00,
                0x00,
            ],
        );
        manager.receive_packet(&owns_pkt).await;
        assert!(manager.state.lock().await.owns);
    }

    #[tokio::test]
    async fn parses_ear_detection_and_conversation_awareness() {
        let manager = AACPManager::new();
        let (tx, mut rx) = mpsc::unbounded_channel();
        manager.set_event_channel(tx).await;

        manager
            .receive_packet(&packet(opcodes::EAR_DETECTION, &[0x00, 0x00, 0x01]))
            .await;
        match rx.try_recv().unwrap() {
            AACPEvent::EarDetection(old, new) => {
                assert!(old.is_empty());
                assert_eq!(
                    new,
                    vec![EarDetectionStatus::InEar, EarDetectionStatus::OutOfEar]
                );
            }
            other => panic!("Unexpected event: {other:?}"),
        }

        manager
            .receive_packet(&packet(
                opcodes::CONVERSATION_AWARENESS,
                &[0x00, 0x00, 0x00, 0x00, 0x02],
            ))
            .await;
        assert!(matches!(
            rx.try_recv().unwrap(),
            AACPEvent::ConversationalAwareness(2)
        ));
    }

    #[tokio::test]
    async fn parses_stem_press_and_audio_source() {
        let manager = AACPManager::new();
        let (tx, mut rx) = mpsc::unbounded_channel();
        manager.set_event_channel(tx).await;

        manager
            .receive_packet(&packet(opcodes::STEM_PRESS, &[0x00, 0x06, 0x01]))
            .await;
        assert!(matches!(
            rx.try_recv().unwrap(),
            AACPEvent::StemPress(StemPressType::DoublePress, StemPressBudType::Left)
        ));

        manager
            .receive_packet(&packet(
                opcodes::AUDIO_SOURCE,
                &[0x00, 0x84, 0x01, 0xD8, 0x7E, 0x57, 0xD0, 0x01],
            ))
            .await;
        match rx.try_recv().unwrap() {
            AACPEvent::AudioSource(src) => {
                assert_eq!(src.mac, "D0:57:7E:D8:01:84");
                assert_eq!(src.r#type, AudioSourceType::Call);
            }
            other => panic!("Unexpected event: {other:?}"),
        }
    }

    #[tokio::test]
    async fn parses_connected_devices_packet() {
        let manager = AACPManager::new();
        let (tx, mut rx) = mpsc::unbounded_channel();
        manager.set_event_channel(tx).await;

        let pkt = packet(
            opcodes::CONNECTED_DEVICES,
            &[
                0x00, 0x01, // count = 1
                0x00, 0x00, // padding before MAC
                0xD0, 0x57, 0x7E, 0xD8, 0x01, 0x84, 0x02, 0x07, // info1, info2
            ],
        );
        manager.receive_packet(&pkt).await;

        match rx.try_recv().unwrap() {
            AACPEvent::ConnectedDevices(_, devs) => {
                assert_eq!(devs.len(), 1);
                assert_eq!(devs[0].mac, "D0:57:7E:D8:01:84");
                assert_eq!(devs[0].info1, 2);
                assert_eq!(devs[0].info2, 7);
            }
            other => panic!("Unexpected event: {other:?}"),
        }
    }

    #[tokio::test]
    async fn parses_battery_status_zero_and_optimized_charging() {
        let manager = AACPManager::new();
        let (tx, mut rx) = mpsc::unbounded_channel();
        manager.set_event_channel(tx).await;

        let pkt = packet(
            opcodes::BATTERY_INFO,
            &[
                0x00, 0x03, // count = 3
                0x02, 0x01, 100, 0x00, 0x01, // Right: 100%, status 0x00 (AirPods 3 idle)
                0x04, 0x01, 90, 0x05, 0x01, // Left: 90%, OptimizedCharging
                0x08, 0x01, 0, 0x04, 0x01, // Case: Disconnected
            ],
        );
        manager.receive_packet(&pkt).await;

        match rx.try_recv().unwrap() {
            AACPEvent::BatteryInfo(info) => {
                assert_eq!(info.len(), 3);
                assert_eq!(info[0].level, 100);
                assert_eq!(info[0].status, BatteryStatus::NotCharging);
                assert_eq!(info[1].level, 90);
                assert_eq!(info[1].status, BatteryStatus::OptimizedCharging);
                assert_eq!(info[2].status, BatteryStatus::Disconnected);
            }
            other => panic!("Unexpected event: {other:?}"),
        }
    }

    #[tokio::test]
    async fn rejects_oversized_rename_and_invalid_mac() {
        let manager = AACPManager::new();
        let long_name = "a".repeat(256);
        assert!(manager.send_rename_packet(&long_name).await.is_err());
        assert!(parse_mac_reversed("not-a-mac").is_err());
        assert_eq!(
            parse_mac_reversed("D0:57:7E:D8:01:84").unwrap(),
            [0x84, 0x01, 0xD8, 0x7E, 0x57, 0xD0]
        );
    }
}
