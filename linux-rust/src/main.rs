mod devices;

use bluer::{Address, InternalErrorKind};
use clap::Parser;
use dbus::arg::{RefArg, Variant};
use dbus::blocking::Connection;
use dbus::blocking::stdintf::org_freedesktop_dbus::Properties;
use dbus::message::MatchRule;
use devices::airpods::AirPodsDevice;
use ksni::TrayMethods;
use librepods_bluetooth::discovery::{find_connected_airpods, find_other_managed_devices};
use librepods_bluetooth::le::start_le_monitor;
use librepods_bluetooth::managers::DeviceManagers;
use librepods_core::models::{DeviceData, DeviceType};
use librepods_core::protocol_types::LeBatteryUpdate;
use librepods_core::settings::{AppSettings, load_devices_map};
use librepods_ui::messages::BluetoothUIMessage;
use librepods_ui::tray::MyTray;
use log::{info, warn};
use std::collections::HashMap;
use std::env;
use std::sync::Arc;
use std::sync::atomic::AtomicBool;
use tokio::sync::RwLock;
use tokio::sync::mpsc::unbounded_channel;

#[derive(Parser)]
struct Args {
    #[arg(long, short = 'd', help = "Enable debug logging")]
    debug: bool,
    #[arg(
        long,
        help = "Disable system tray, useful if your environment doesn't support AppIndicator or StatusNotifier"
    )]
    no_tray: bool,
    #[arg(long, help = "Start the application minimized to tray")]
    start_minimized: bool,
    #[arg(
        long,
        help = "Enable Bluetooth LE debug logging. Only use when absolutely necessary; this produces a lot of logs."
    )]
    le_debug: bool,
    #[arg(long, short = 'v', help = "Show application version and exit")]
    version: bool,
}

fn main() {
    let args = Args::parse();

    if args.version {
        println!(
            "You are running LibrePods version {}",
            env!("CARGO_PKG_VERSION")
        );
        return;
    }

    let log_level = if args.debug { "debug" } else { "info" };
    if env::var("RUST_LOG").is_err() {
        unsafe {
            env::set_var(
                "RUST_LOG",
                log_level.to_owned()
                    + &format!(
                        ",zbus=warn,librepods_bluetooth::le={}",
                        if args.le_debug { "debug" } else { "info" }
                    ),
            )
        };
    }
    env_logger::init();

    let app_settings = AppSettings::load();
    let stem_control = Arc::new(AtomicBool::new(app_settings.stem_control));

    let (ui_tx, ui_rx) = unbounded_channel::<BluetoothUIMessage>();
    let (tray_tx, tray_rx) = tokio::sync::oneshot::channel::<Option<ksni::Handle<MyTray>>>();
    let (handle_tx, handle_rx) = tokio::sync::oneshot::channel::<tokio::runtime::Handle>();

    let device_managers: Arc<RwLock<HashMap<String, DeviceManagers>>> =
        Arc::new(RwLock::new(HashMap::new()));

    if args.no_tray {
        info!("Running in headless mode (no GUI)");
        let rt = tokio::runtime::Runtime::new().unwrap();
        let _ = handle_tx.send(rt.handle().clone());
        if let Err(e) = rt.block_on(async_main(
            ui_tx,
            device_managers,
            app_settings,
            stem_control,
            Some(tray_tx),
        )) {
            log::error!("Backend error: {}", e);
        }
    } else {
        let device_managers_clone = device_managers.clone();
        let stem_control_clone = stem_control.clone();
        let initial_settings = app_settings.clone();
        std::thread::spawn(move || {
            let rt = tokio::runtime::Runtime::new().unwrap();
            let _ = handle_tx.send(rt.handle().clone());
            if let Err(e) = rt.block_on(async_main(
                ui_tx,
                device_managers_clone,
                initial_settings,
                stem_control_clone,
                Some(tray_tx),
            )) {
                log::error!("Backend error: {}", e);
            }
        });

        let tokio_handle = handle_rx
            .blocking_recv()
            .expect("Backend Tokio runtime handle unavailable");
        let tray_handle = tray_rx.blocking_recv().ok().flatten();

        librepods_ui::window::start_ui(
            ui_rx,
            args.start_minimized,
            device_managers,
            app_settings,
            stem_control,
            tray_handle,
            tokio_handle,
        );
    }
}

async fn async_main(
    ui_tx: tokio::sync::mpsc::UnboundedSender<BluetoothUIMessage>,
    device_managers: Arc<RwLock<HashMap<String, DeviceManagers>>>,
    app_settings: AppSettings,
    stem_control: Arc<AtomicBool>,
    tray_ready_tx: Option<tokio::sync::oneshot::Sender<Option<ksni::Handle<MyTray>>>>,
) -> bluer::Result<()> {
    let args = Args::parse();

    let devices_list: HashMap<String, DeviceData> = load_devices_map();
    let managed_devices_mac: Vec<String> = devices_list
        .iter()
        .filter(|(_, d)| d.type_ == DeviceType::Nothing)
        .map(|(mac, _)| mac.clone())
        .collect();

    let tray_handle = if args.no_tray {
        None
    } else {
        let tray = MyTray {
            conversation_detect_enabled: None,
            battery_headphone: None,
            battery_headphone_status: None,
            battery_l: None,
            battery_l_status: None,
            battery_r: None,
            battery_r_status: None,
            battery_c: None,
            battery_c_status: None,
            connected: false,
            supports_listening_mode: false,
            supports_conversation_awareness: false,
            listening_mode: None,
            allow_off_option: None,
            text_mode: app_settings.tray_text_mode,
            command_tx: None,
            ui_tx: Some(ui_tx.clone()),
        };
        match tray.spawn().await {
            Ok(handle) => Some(handle),
            Err(e) => {
                log::error!("Failed to spawn system tray: {}", e);
                None
            }
        }
    };

    if let Some(tx) = tray_ready_tx {
        let _ = tx.send(tray_handle.clone());
    }

    let session = bluer::Session::new().await?;
    let adapter = session.default_adapter().await?;
    adapter.set_powered(true).await?;

    // Bridge LE battery updates from librepods-bluetooth into the tray without coupling crates
    let (le_batt_tx, mut le_batt_rx) = unbounded_channel::<LeBatteryUpdate>();
    if let Some(tray_for_le) = tray_handle.clone() {
        tokio::spawn(async move {
            while let Some(update) = le_batt_rx.recv().await {
                tray_for_le
                    .update(|tray: &mut MyTray| {
                        tray.battery_l = update.battery_l;
                        tray.battery_l_status = update.battery_l_status;
                        tray.battery_r = update.battery_r;
                        tray.battery_r_status = update.battery_r_status;
                        tray.battery_c = update.battery_c;
                        tray.battery_c_status = update.battery_c_status;
                    })
                    .await;
            }
        });
    }

    tokio::spawn(async move {
        info!("Starting LE monitor...");
        if let Err(e) = start_le_monitor(Some(le_batt_tx)).await {
            log::error!("LE monitor error: {}", e);
        }
    });

    info!("Listening for new connections.");
    info!("Checking for connected devices...");
    match find_connected_airpods(&adapter).await {
        Ok(device) => {
            let name = device
                .name()
                .await?
                .unwrap_or_else(|| "Unknown".to_string());
            info!("Found connected AirPods: {}, initializing.", name);
            let airpods_device = AirPodsDevice::new(
                device.address(),
                tray_handle.clone(),
                ui_tx.clone(),
                stem_control.clone(),
            )
            .await;

            let mut managers = device_managers.write().await;
            let dev_managers = DeviceManagers::with_aacp(airpods_device.aacp_manager.clone());
            managers
                .entry(device.address().to_string())
                .or_insert(dev_managers)
                .set_aacp(airpods_device.aacp_manager);
            drop(managers);
            if let Err(e) = ui_tx.send(BluetoothUIMessage::DeviceConnected(
                device.address().to_string(),
            )) {
                warn!("Failed to send DeviceConnected UI message: {:?}", e);
            }
        }
        Err(_) => {
            info!("No connected AirPods found.");
        }
    }

    match find_other_managed_devices(&adapter, managed_devices_mac.clone()).await {
        Ok(devices) => {
            for device in devices {
                let addr_str = device.address().to_string();
                info!(
                    "Found connected managed device: {}, initializing.",
                    addr_str
                );
                let Some(entry) = devices_list.get(&addr_str) else {
                    continue;
                };
                let type_ = entry.type_.clone();
                let ui_tx_clone = ui_tx.clone();
                let device_managers = device_managers.clone();
                tokio::spawn(async move {
                    let mut managers = device_managers.write().await;
                    if type_ == DeviceType::Nothing {
                        match devices::nothing::NothingDevice::new(
                            device.address(),
                            ui_tx_clone.clone(),
                        )
                        .await
                        {
                            Ok(dev) => {
                                let dev_managers =
                                    DeviceManagers::with_att(dev.att_manager.clone());
                                managers
                                    .entry(addr_str.clone())
                                    .or_insert(dev_managers)
                                    .set_att(dev.att_manager);
                                if let Err(e) =
                                    ui_tx_clone.send(BluetoothUIMessage::DeviceConnected(addr_str))
                                {
                                    warn!("Failed to send DeviceConnected UI message: {:?}", e);
                                }
                            }
                            Err(e) => {
                                log::error!(
                                    "Failed to initialize Nothing device {}: {}",
                                    addr_str,
                                    e
                                );
                            }
                        }
                    }
                    drop(managers)
                });
            }
        }
        Err(e) => {
            log::debug!("type of error: {:?}", e.kind);
            if e.kind
                != bluer::ErrorKind::Internal(InternalErrorKind::Io(std::io::ErrorKind::NotFound))
            {
                log::error!("Error finding other managed devices: {}", e);
            } else {
                info!("No other managed devices found.");
            }
        }
    }

    let conn = Connection::new_system()?;
    let rule = MatchRule::new_signal("org.freedesktop.DBus.Properties", "PropertiesChanged");
    conn.add_match(rule, move |_: (), conn, msg| {
        let Some(path) = msg.path() else {
            return true;
        };
        if !path.contains("/org/bluez/hci") || !path.contains("/dev_") {
            return true;
        }
        let Ok((iface, changed, _)) =
            msg.read3::<String, HashMap<String, Variant<Box<dyn RefArg>>>, Vec<String>>()
        else {
            return true;
        };
        if iface != "org.bluez.Device1" {
            return true;
        }
        let Some(connected_var) = changed.get("Connected") else {
            return true;
        };
        let Some(is_connected) = connected_var.0.as_ref().as_u64() else {
            return true;
        };
        let proxy = conn.with_proxy("org.bluez", path, std::time::Duration::from_millis(5000));
        let Ok(uuids) = proxy.get::<Vec<String>>("org.bluez.Device1", "UUIDs") else {
            return true;
        };
        let target_uuid = "74ec2172-0bad-4d01-8f77-997b2be0722a";

        let Ok(addr_str) = proxy.get::<String>("org.bluez.Device1", "Address") else {
            return true;
        };
        let Ok(addr) = addr_str.parse::<Address>() else {
            return true;
        };
        if is_connected == 0 {
            if let Err(e) = ui_tx.send(BluetoothUIMessage::DeviceDisconnected(addr_str.clone())) {
                warn!("Failed to send DeviceDisconnected UI message: {:?}", e);
            }
            return true;
        }
        if managed_devices_mac.contains(&addr_str) {
            info!("Managed device connected: {}, initializing", addr_str);
            let Some(entry) = devices_list.get(&addr_str) else {
                return true;
            };
            if entry.type_ == DeviceType::Nothing {
                let ui_tx_clone = ui_tx.clone();
                let device_managers = device_managers.clone();
                tokio::spawn(async move {
                    match devices::nothing::NothingDevice::new(addr, ui_tx_clone.clone()).await {
                        Ok(dev) => {
                            let mut managers = device_managers.write().await;
                            let dev_managers = DeviceManagers::with_att(dev.att_manager.clone());
                            managers
                                .entry(addr_str.clone())
                                .or_insert(dev_managers)
                                .set_att(dev.att_manager);
                            drop(managers);
                            if let Err(e) = ui_tx_clone
                                .send(BluetoothUIMessage::DeviceConnected(addr_str.clone()))
                            {
                                warn!("Failed to send DeviceConnected UI message: {:?}", e);
                            }
                        }
                        Err(e) => {
                            log::error!("Failed to initialize Nothing device {}: {}", addr_str, e);
                        }
                    }
                });
            }
            return true;
        }

        if !uuids.iter().any(|u| u.to_lowercase() == target_uuid) {
            return true;
        }
        let name = proxy
            .get::<String>("org.bluez.Device1", "Name")
            .unwrap_or_else(|_| "Unknown".to_string());
        info!("AirPods connected: {}, initializing", name);
        let handle_clone = tray_handle.clone();
        let ui_tx_clone = ui_tx.clone();
        let device_managers = device_managers.clone();
        let stem_control_clone = stem_control.clone();
        tokio::spawn(async move {
            let airpods_device =
                AirPodsDevice::new(addr, handle_clone, ui_tx_clone.clone(), stem_control_clone)
                    .await;
            let mut managers = device_managers.write().await;
            let dev_managers = DeviceManagers::with_aacp(airpods_device.aacp_manager.clone());
            managers
                .entry(addr_str.clone())
                .or_insert(dev_managers)
                .set_aacp(airpods_device.aacp_manager);
            drop(managers);
            if let Err(e) = ui_tx_clone.send(BluetoothUIMessage::DeviceConnected(addr_str.clone()))
            {
                warn!("Failed to send DeviceConnected UI message: {:?}", e);
            }
        });
        true
    })?;

    info!("Listening for Bluetooth connections via D-Bus...");
    loop {
        conn.process(std::time::Duration::from_millis(1000))?;
    }
}
