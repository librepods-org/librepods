use librepods_core::protocol_types::AACPEvent;

#[derive(Debug, Clone)]
pub enum BluetoothUIMessage {
    OpenWindow,
    Quit,
    DevicesUpdated,
    DeviceConnected(String),    // mac
    DeviceDisconnected(String), // mac
    AACPUIEvent(String, AACPEvent),
    #[allow(dead_code)]
    ATTNotification(String, u16, Vec<u8>), // mac, handle, data
}
