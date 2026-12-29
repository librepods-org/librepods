use crate::airpods::{
    AirPodsCallbacks, AirPodsView, RemoveFn, RenameFn, SendCmdFn, SendDebouncedFn,
};
use crate::components::{LinkedSelector, info_row, rail_button, short_device_label};
use crate::messages::BluetoothUIMessage;
use crate::nothing::NothingView;
use crate::style;
use crate::tray::MyTray;
use bluer::Address;
use gtk::gio;
use gtk::glib;
use gtk4 as gtk;
use ksni::Handle;
use libadwaita as adw;
use libadwaita::prelude::*;
use librepods_bluetooth::att::ATTHandles;
use librepods_bluetooth::managers::DeviceManagers;
use librepods_core::autostart::{is_autostart_enabled, set_autostart_enabled};
use librepods_core::models::{
    AirPodsState, DeviceData, DeviceState, DeviceType, NothingAncMode, NothingState,
};
use librepods_core::protocol_types::{AACPEvent, ControlCommandIdentifiers, ControlCommandStatus};
use librepods_core::settings::{AppSettings, MyTheme, load_devices_map, save_devices_map};
use log::{debug, error};
use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;
use tokio::sync::RwLock;
use tokio::sync::mpsc::UnboundedReceiver;

const SLIDER_DEBOUNCE_MS: u64 = 150;

#[derive(Clone, Debug, PartialEq, Eq)]
enum ActivePage {
    None,
    Device(String),
    Settings,
    AddDevice,
}

struct UiState {
    settings: AppSettings,
    stem_control: Arc<AtomicBool>,
    tray_handle: Option<Handle<MyTray>>,
    tokio_handle: tokio::runtime::Handle,
    device_managers: Arc<RwLock<HashMap<String, DeviceManagers>>>,
    connected_devices: Vec<String>,
    devices_list: HashMap<String, DeviceData>,
    device_states: HashMap<String, DeviceState>,
    airpods_views: HashMap<String, Rc<AirPodsView>>,
    nothing_views: HashMap<String, Rc<NothingView>>,
    active_page: ActivePage,
    debounce_timers: HashMap<(String, ControlCommandIdentifiers), glib::SourceId>,
    toast_overlay: adw::ToastOverlay,
    rail_devices_box: gtk::Box,
    rail_settings_holder: gtk::Box,
    content_stack: gtk::Stack,
    add_device_group: adw::PreferencesGroup,
    add_device_list: Option<gtk::ListBox>,
    _hold: gio::ApplicationHoldGuard,
}

impl UiState {
    fn spawn_airpods_cmd(&self, mac: String, id: ControlCommandIdentifiers, payload: Vec<u8>) {
        let managers = Arc::clone(&self.device_managers);
        let (tx, rx) = std::sync::mpsc::channel::<Result<(), String>>();
        self.tokio_handle.spawn(async move {
            let res = async {
                let guard = managers.read().await;
                let dev = guard
                    .get(&mac)
                    .ok_or_else(|| format!("Device {} is not available", mac))?;
                let aacp = dev
                    .get_aacp()
                    .ok_or_else(|| format!("AACP manager unavailable for {}", mac))?;
                drop(guard);
                aacp.send_control_command(id, &payload)
                    .await
                    .map_err(|e| format!("Failed to send {}: {}", id, e))
            }
            .await;
            let _ = tx.send(res);
        });
        let overlay = self.toast_overlay.clone();
        glib::timeout_add_local(Duration::from_millis(20), move || match rx.try_recv() {
            Ok(Err(err)) => {
                error!("{}", err);
                let toast = adw::Toast::new(&err);
                toast.set_timeout(4);
                overlay.add_toast(toast);
                glib::ControlFlow::Break
            }
            Ok(Ok(())) => glib::ControlFlow::Break,
            Err(std::sync::mpsc::TryRecvError::Disconnected) => glib::ControlFlow::Break,
            Err(std::sync::mpsc::TryRecvError::Empty) => glib::ControlFlow::Continue,
        });
    }

    fn select_page(rc_self: &Rc<RefCell<Self>>, page: ActivePage) {
        let stack_name = {
            let mut st = rc_self.borrow_mut();
            st.active_page = page.clone();
            match &page {
                ActivePage::None => "empty".to_string(),
                ActivePage::Settings => "settings".to_string(),
                ActivePage::AddDevice => "add-device".to_string(),
                ActivePage::Device(mac) => {
                    if st.connected_devices.contains(mac) {
                        format!("device:{}", mac)
                    } else {
                        "disconnected".to_string()
                    }
                }
            }
        };

        rc_self
            .borrow()
            .content_stack
            .set_visible_child_name(&stack_name);
        Self::rebuild_rail(rc_self);

        if matches!(page, ActivePage::AddDevice) {
            Self::refresh_paired_devices(rc_self);
        }
    }

    fn rebuild_rail(rc_self: &Rc<RefCell<Self>>) {
        let (devices_box, settings_holder, entries, active) = {
            let st = rc_self.borrow();
            let mut list: Vec<(String, DeviceData, bool)> = st
                .devices_list
                .iter()
                .map(|(mac, data)| {
                    (
                        mac.clone(),
                        data.clone(),
                        st.connected_devices.contains(mac),
                    )
                })
                .collect();
            list.sort_by(|a, b| b.2.cmp(&a.2).then_with(|| a.1.name.cmp(&b.1.name)));
            (
                st.rail_devices_box.clone(),
                st.rail_settings_holder.clone(),
                list,
                st.active_page.clone(),
            )
        };

        while let Some(child) = devices_box.first_child() {
            devices_box.remove(&child);
        }
        for (mac, data, connected) in entries {
            let selected = matches!(&active, ActivePage::Device(m) if m == &mac);
            let icon = match data.type_ {
                DeviceType::AirPods => "audio-headphones-symbolic",
                DeviceType::Nothing => "audio-headset-symbolic",
            };
            let btn = rail_button(
                icon,
                &short_device_label(&data.name),
                selected,
                Some(connected),
            );
            let rc_cb = rc_self.clone();
            btn.connect_clicked(move |_| {
                Self::select_page(&rc_cb, ActivePage::Device(mac.clone()));
            });
            devices_box.append(&btn);
        }

        while let Some(child) = settings_holder.first_child() {
            settings_holder.remove(&child);
        }
        let settings_btn = rail_button(
            "preferences-system-symbolic",
            "Settings",
            active == ActivePage::Settings,
            None,
        );
        let rc_cb = rc_self.clone();
        settings_btn.connect_clicked(move |_| {
            Self::select_page(&rc_cb, ActivePage::Settings);
        });
        settings_holder.append(&settings_btn);
    }

    fn ensure_device_view(rc_self: &Rc<RefCell<Self>>, mac: &str) {
        let (device_type, data_opt, state_opt, toast_overlay) = {
            let st = rc_self.borrow();
            let data = st.devices_list.get(mac).cloned();
            let dtype = data.as_ref().map(|d| d.type_.clone());
            let dstate = st.device_states.get(mac).cloned();
            (dtype, data, dstate, st.toast_overlay.clone())
        };

        let rc_remove = rc_self.clone();
        let on_remove: RemoveFn = Rc::new(move |m| {
            Self::remove_device(&rc_remove, &m);
        });

        match (device_type, state_opt) {
            (Some(DeviceType::AirPods), Some(DeviceState::AirPods(ap_state))) => {
                let already = rc_self.borrow().airpods_views.get(mac).cloned();
                if let Some(view) = already {
                    view.apply_state(&ap_state);
                    if let Some(ref d) = data_opt {
                        view.update_info(d);
                    }
                    return;
                }

                let rc_send = rc_self.clone();
                let on_send: SendCmdFn = Rc::new(move |m, id, payload| {
                    let mut st = rc_send.borrow_mut();
                    let next_state =
                        if let Some(DeviceState::AirPods(s)) = st.device_states.get_mut(&m) {
                            s.apply_control_command(&ControlCommandStatus {
                                identifier: id,
                                value: payload.clone(),
                            });
                            Some(s.clone())
                        } else {
                            None
                        };
                    if let Some(next_state) = next_state
                        && let Some(view) = st.airpods_views.get(&m)
                    {
                        view.apply_state(&next_state);
                    }
                    st.spawn_airpods_cmd(m, id, payload);
                });

                let rc_deb = rc_self.clone();
                let on_debounced: SendDebouncedFn = Rc::new(move |m, id, payload| {
                    let mut st = rc_deb.borrow_mut();
                    if let Some(DeviceState::AirPods(s)) = st.device_states.get_mut(&m) {
                        s.apply_control_command(&ControlCommandStatus {
                            identifier: id,
                            value: payload.clone(),
                        });
                    }
                    let key = (m.clone(), id);
                    if let Some(old_id) = st.debounce_timers.remove(&key) {
                        old_id.remove();
                    }
                    let rc_fire = rc_deb.clone();
                    let m_fire = m.clone();
                    let payload_fire = payload.clone();
                    let source_id = glib::timeout_add_local_once(
                        Duration::from_millis(SLIDER_DEBOUNCE_MS),
                        move || {
                            let mut st = rc_fire.borrow_mut();
                            st.debounce_timers.remove(&(m_fire.clone(), id));
                            st.spawn_airpods_cmd(m_fire, id, payload_fire);
                        },
                    );
                    st.debounce_timers.insert(key, source_id);
                });

                let rc_ren = rc_self.clone();
                let on_rename: RenameFn = Rc::new(move |m, name| {
                    let managers = {
                        let mut st = rc_ren.borrow_mut();
                        let next_state =
                            if let Some(DeviceState::AirPods(s)) = st.device_states.get_mut(&m) {
                                s.device_name = name.clone();
                                s.rename_draft = name.clone();
                                Some(s.clone())
                            } else {
                                None
                            };
                        if let Some(next_state) = next_state
                            && let Some(view) = st.airpods_views.get(&m)
                        {
                            view.apply_state(&next_state);
                        }
                        if let Some(entry) = st.devices_list.get_mut(&m) {
                            entry.name = name.clone();
                            save_devices_map(&st.devices_list);
                        }
                        Arc::clone(&st.device_managers)
                    };
                    Self::rebuild_rail(&rc_ren);
                    let handle = rc_ren.borrow().tokio_handle.clone();
                    let overlay = rc_ren.borrow().toast_overlay.clone();
                    let (tx, rx) = std::sync::mpsc::channel::<Result<(), String>>();
                    handle.spawn(async move {
                        let res = async {
                            let guard = managers.read().await;
                            let dev = guard
                                .get(&m)
                                .ok_or_else(|| format!("Device {} is not available", m))?;
                            let aacp = dev
                                .get_aacp()
                                .ok_or_else(|| format!("AACP manager unavailable for {}", m))?;
                            drop(guard);
                            aacp.send_rename_packet(&name)
                                .await
                                .map_err(|e| format!("Failed to rename device: {}", e))
                        }
                        .await;
                        let _ = tx.send(res);
                    });
                    glib::timeout_add_local(Duration::from_millis(20), move || {
                        match rx.try_recv() {
                            Ok(Ok(())) => {
                                let toast = adw::Toast::new("Device renamed");
                                toast.set_timeout(2);
                                overlay.add_toast(toast);
                                glib::ControlFlow::Break
                            }
                            Ok(Err(err)) => {
                                let toast = adw::Toast::new(&err);
                                toast.set_timeout(4);
                                overlay.add_toast(toast);
                                glib::ControlFlow::Break
                            }
                            Err(std::sync::mpsc::TryRecvError::Disconnected) => {
                                glib::ControlFlow::Break
                            }
                            Err(std::sync::mpsc::TryRecvError::Empty) => {
                                glib::ControlFlow::Continue
                            }
                        }
                    });
                });

                let view = Rc::new(AirPodsView::new(
                    mac.to_string(),
                    data_opt.as_ref(),
                    &ap_state,
                    &toast_overlay,
                    AirPodsCallbacks {
                        on_send,
                        on_debounced,
                        on_rename,
                        on_remove,
                    },
                ));
                let mut st = rc_self.borrow_mut();
                st.content_stack
                    .add_named(&view.widget, Some(&format!("device:{}", mac)));
                st.airpods_views.insert(mac.to_string(), view);
            }
            (Some(DeviceType::Nothing), Some(DeviceState::Nothing(n_state))) => {
                let already = rc_self.borrow().nothing_views.get(mac).cloned();
                if let Some(view) = already {
                    view.apply_state(&n_state);
                    if let Some(ref d) = data_opt {
                        view.update_info(d);
                    }
                    return;
                }

                let rc_anc = rc_self.clone();
                let on_anc: Rc<dyn Fn(String, NothingAncMode)> = Rc::new(move |m, mode| {
                    let (managers, handle, overlay) = {
                        let mut st = rc_anc.borrow_mut();
                        if let Some(DeviceState::Nothing(s)) = st.device_states.get_mut(&m) {
                            s.anc_mode = mode;
                        }
                        (
                            Arc::clone(&st.device_managers),
                            st.tokio_handle.clone(),
                            st.toast_overlay.clone(),
                        )
                    };
                    let (tx, rx) = std::sync::mpsc::channel::<Result<(), String>>();
                    handle.spawn(async move {
                        let res = async {
                            let guard = managers.read().await;
                            let dev = guard
                                .get(&m)
                                .ok_or_else(|| format!("Device {} is not available", m))?;
                            let att = dev
                                .get_att()
                                .ok_or_else(|| format!("ATT manager unavailable for {}", m))?;
                            drop(guard);
                            att.write(
                                ATTHandles::NothingEverything,
                                &[
                                    0x55,
                                    0x60,
                                    0x01,
                                    0x0F,
                                    0xF0,
                                    0x03,
                                    0x00,
                                    0x00,
                                    0x01,
                                    mode.to_byte(),
                                    0x00,
                                    0x00,
                                    0x00,
                                ],
                            )
                            .await
                            .map_err(|e| format!("Failed to set Nothing ANC mode: {}", e))
                        }
                        .await;
                        let _ = tx.send(res);
                    });
                    glib::timeout_add_local(Duration::from_millis(20), move || {
                        match rx.try_recv() {
                            Ok(Err(err)) => {
                                let toast = adw::Toast::new(&err);
                                toast.set_timeout(4);
                                overlay.add_toast(toast);
                                glib::ControlFlow::Break
                            }
                            Ok(Ok(())) | Err(std::sync::mpsc::TryRecvError::Disconnected) => {
                                glib::ControlFlow::Break
                            }
                            Err(std::sync::mpsc::TryRecvError::Empty) => {
                                glib::ControlFlow::Continue
                            }
                        }
                    });
                });

                let view = Rc::new(NothingView::new(
                    mac.to_string(),
                    data_opt.as_ref(),
                    &n_state,
                    &toast_overlay,
                    on_anc,
                    on_remove,
                ));
                let mut st = rc_self.borrow_mut();
                st.content_stack
                    .add_named(&view.widget, Some(&format!("device:{}", mac)));
                st.nothing_views.insert(mac.to_string(), view);
            }
            _ => {}
        }
    }

    fn remove_device(rc_self: &Rc<RefCell<Self>>, mac: &str) {
        let (removed_name, next_page, overlay) = {
            let mut st = rc_self.borrow_mut();
            let name = st
                .devices_list
                .remove(mac)
                .map(|d| d.name)
                .unwrap_or_else(|| mac.to_string());
            save_devices_map(&st.devices_list);
            st.device_states.remove(mac);
            if let Some(view) = st.airpods_views.remove(mac) {
                st.content_stack.remove(&view.widget);
            }
            if let Some(view) = st.nothing_views.remove(mac) {
                st.content_stack.remove(&view.widget);
            }
            let next = if matches!(&st.active_page, ActivePage::Device(m) if m == mac) {
                st.connected_devices
                    .first()
                    .cloned()
                    .map(ActivePage::Device)
                    .or(Some(ActivePage::None))
            } else {
                None
            };
            (name, next, st.toast_overlay.clone())
        };
        let toast = adw::Toast::new(&format!("Removed {}", removed_name));
        toast.set_timeout(2);
        overlay.add_toast(toast);
        if let Some(p) = next_page {
            Self::select_page(rc_self, p);
        } else {
            Self::rebuild_rail(rc_self);
        }
    }

    fn handle_bt_message(
        rc_self: &Rc<RefCell<Self>>,
        app: &adw::Application,
        window: &adw::ApplicationWindow,
        msg: BluetoothUIMessage,
    ) {
        match msg {
            BluetoothUIMessage::Quit => app.quit(),
            BluetoothUIMessage::OpenWindow => window.present(),
            BluetoothUIMessage::DevicesUpdated => {
                let updated = load_devices_map();
                {
                    let mut st = rc_self.borrow_mut();
                    for (mac, data) in &updated {
                        if let Some(DeviceState::AirPods(s)) = st.device_states.get_mut(mac)
                            && !data.name.is_empty()
                        {
                            s.device_name = data.name.clone();
                            s.rename_draft = data.name.clone();
                        }
                        if let Some(view) = st.airpods_views.get(mac) {
                            view.update_info(data);
                        }
                        if let Some(view) = st.nothing_views.get(mac) {
                            view.update_info(data);
                        }
                    }
                    st.devices_list = updated;
                }
                Self::rebuild_rail(rc_self);
            }
            BluetoothUIMessage::DeviceConnected(mac) => {
                debug!("Device connected: {}", mac);
                let auto_select = {
                    let mut st = rc_self.borrow_mut();
                    if !st.connected_devices.contains(&mac) {
                        st.connected_devices.push(mac.clone());
                    }
                    st.devices_list = load_devices_map();
                    let device_type = st.devices_list.get(&mac).map(|d| d.type_.clone());
                    match device_type {
                        Some(DeviceType::AirPods) => {
                            let name = st
                                .devices_list
                                .get(&mac)
                                .map(|d| d.name.clone())
                                .unwrap_or_else(|| "AirPods".to_string());
                            let ap_state = if let Ok(managers) = st.device_managers.try_read()
                                && let Some(dev) = managers.get(&mac)
                                && let Some(aacp) = dev.get_aacp()
                                && let Ok(state) = aacp.state.try_lock()
                            {
                                AirPodsState::from_control_commands(
                                    name,
                                    state.battery_info.clone(),
                                    &state.control_command_status_list,
                                )
                            } else {
                                AirPodsState::from_control_commands(name, vec![], &[])
                            };
                            st.device_states
                                .insert(mac.clone(), DeviceState::AirPods(ap_state));
                        }
                        Some(DeviceType::Nothing) => {
                            st.device_states.insert(
                                mac.clone(),
                                DeviceState::Nothing(NothingState {
                                    anc_mode: NothingAncMode::Off,
                                }),
                            );
                        }
                        None => {}
                    }
                    st.active_page == ActivePage::None
                };

                Self::ensure_device_view(rc_self, &mac);
                if auto_select {
                    Self::select_page(rc_self, ActivePage::Device(mac));
                } else {
                    Self::rebuild_rail(rc_self);
                }
            }
            BluetoothUIMessage::DeviceDisconnected(mac) => {
                debug!("Device disconnected: {}", mac);
                let (next_page, no_airpods_left, tray_handle, tokio_h) = {
                    let mut st = rc_self.borrow_mut();
                    st.connected_devices.retain(|d| d != &mac);
                    st.device_states.remove(&mac);
                    if let Some(view) = st.airpods_views.remove(&mac) {
                        st.content_stack.remove(&view.widget);
                    }
                    if let Some(view) = st.nothing_views.remove(&mac) {
                        st.content_stack.remove(&view.widget);
                    }
                    let has_airpods = st
                        .connected_devices
                        .iter()
                        .any(|m| matches!(st.device_states.get(m), Some(DeviceState::AirPods(_))));
                    let next = if matches!(&st.active_page, ActivePage::Device(m) if m == &mac) {
                        st.connected_devices
                            .first()
                            .cloned()
                            .map(ActivePage::Device)
                            .or(Some(ActivePage::None))
                    } else {
                        None
                    };
                    (
                        next,
                        !has_airpods,
                        st.tray_handle.clone(),
                        st.tokio_handle.clone(),
                    )
                };
                if no_airpods_left && let Some(handle) = tray_handle {
                    tokio_h.spawn(async move {
                        handle
                            .update(|tray: &mut MyTray| {
                                tray.reset();
                            })
                            .await;
                    });
                }
                if let Some(p) = next_page {
                    Self::select_page(rc_self, p);
                } else {
                    Self::rebuild_rail(rc_self);
                }
            }
            BluetoothUIMessage::AACPUIEvent(mac, event) => {
                let mut st = rc_self.borrow_mut();
                let next_state =
                    if let Some(DeviceState::AirPods(ap_state)) = st.device_states.get_mut(&mac) {
                        let changed = match event {
                            AACPEvent::ControlCommand(status) => {
                                ap_state.apply_control_command(&status)
                            }
                            AACPEvent::BatteryInfo(info) => {
                                ap_state.battery = info;
                                true
                            }
                            _ => false,
                        };
                        changed.then(|| ap_state.clone())
                    } else {
                        None
                    };
                if let Some(next_state) = next_state
                    && let Some(view) = st.airpods_views.get(&mac)
                {
                    view.apply_state(&next_state);
                }
            }
            BluetoothUIMessage::ATTNotification(mac, handle, value) => {
                debug!(
                    "ATT Notification for {}: handle=0x{:04X}, value={:?}",
                    mac, handle, value
                );
            }
        }
    }

    fn refresh_paired_devices(rc_self: &Rc<RefCell<Self>>) {
        let handle = rc_self.borrow().tokio_handle.clone();
        let (tx, rx) = std::sync::mpsc::channel::<Vec<(Address, String)>>();
        handle.spawn(async move {
            let list = load_paired_devices().await;
            let _ = tx.send(list);
        });
        let rc_cb = rc_self.clone();
        glib::timeout_add_local(Duration::from_millis(25), move || match rx.try_recv() {
            Ok(paired) => {
                let (existing, group, old_list) = {
                    let mut st = rc_cb.borrow_mut();
                    (
                        st.devices_list.clone(),
                        st.add_device_group.clone(),
                        st.add_device_list.take(),
                    )
                };
                if let Some(prev) = old_list {
                    group.remove(&prev);
                }

                let mut added_any = false;
                let list_box = gtk::ListBox::new();
                list_box.add_css_class("boxed-list");
                list_box.set_selection_mode(gtk::SelectionMode::None);

                for (addr, name) in paired {
                    let mac = addr.to_string();
                    if existing.contains_key(&mac) {
                        continue;
                    }
                    added_any = true;
                    let row = adw::ActionRow::builder()
                        .title(glib::markup_escape_text(&name))
                        .subtitle(&mac)
                        .build();
                    let add_btn = gtk::Button::with_label("Add");
                    add_btn.add_css_class("suggested-action");
                    add_btn.set_valign(gtk::Align::Center);
                    let rc_add = rc_cb.clone();
                    let mac_add = mac.clone();
                    let name_add = name.clone();
                    add_btn.connect_clicked(move |_| {
                        {
                            let mut st = rc_add.borrow_mut();
                            st.devices_list.insert(
                                mac_add.clone(),
                                DeviceData {
                                    name: name_add.clone(),
                                    type_: DeviceType::Nothing,
                                    information: None,
                                },
                            );
                            save_devices_map(&st.devices_list);
                        }
                        Self::rebuild_rail(&rc_add);
                        let toast = adw::Toast::new(&format!("Added {}", name_add));
                        toast.set_timeout(2);
                        rc_add.borrow().toast_overlay.add_toast(toast);
                        Self::select_page(&rc_add, ActivePage::Device(mac_add.clone()));
                    });
                    row.add_suffix(&add_btn);
                    list_box.append(&row);
                }

                if !added_any {
                    let empty = adw::ActionRow::builder()
                        .title("No new paired devices found")
                        .subtitle("Pair your earbuds in Bluetooth settings first.")
                        .build();
                    list_box.append(&empty);
                }

                group.add(&list_box);
                rc_cb.borrow_mut().add_device_list = Some(list_box);
                glib::ControlFlow::Break
            }
            Err(std::sync::mpsc::TryRecvError::Disconnected) => glib::ControlFlow::Break,
            Err(std::sync::mpsc::TryRecvError::Empty) => glib::ControlFlow::Continue,
        });
    }
}

pub fn start_ui(
    ui_rx: UnboundedReceiver<BluetoothUIMessage>,
    start_minimized: bool,
    device_managers: Arc<RwLock<HashMap<String, DeviceManagers>>>,
    app_settings: AppSettings,
    stem_control: Arc<AtomicBool>,
    tray_handle: Option<Handle<MyTray>>,
    tokio_handle: tokio::runtime::Handle,
) {
    let app = adw::Application::builder()
        .application_id("me.kavishdevar.librepods")
        .flags(gio::ApplicationFlags::NON_UNIQUE)
        .build();

    let rx_slot = Rc::new(RefCell::new(Some(ui_rx)));
    let app_settings = Rc::new(app_settings);

    app.connect_activate(move |app| {
        let hold_guard = app.hold();
        style::apply_theme(app_settings.theme);

        let toast_overlay = adw::ToastOverlay::new();
        let root = gtk::Box::new(gtk::Orientation::Horizontal, 0);
        root.set_vexpand(true);
        root.set_hexpand(true);

        // ── Left 76px Navigation Rail ───────────────────────────────
        let rail = gtk::Box::new(gtk::Orientation::Vertical, 8);
        rail.add_css_class("nav-rail");
        rail.set_size_request(76, -1);
        rail.set_hexpand(false);
        rail.set_margin_top(0);
        rail.set_margin_bottom(0);

        let rail_inner = gtk::Box::new(gtk::Orientation::Vertical, 8);
        rail_inner.set_margin_top(12);
        rail_inner.set_margin_bottom(12);
        rail_inner.set_margin_start(4);
        rail_inner.set_margin_end(4);
        rail_inner.set_vexpand(true);
        rail_inner.set_hexpand(false);
        rail_inner.set_halign(gtk::Align::Fill);

        let add_fab = gtk::Button::from_icon_name("list-add-symbolic");
        add_fab.add_css_class("nav-rail-fab");
        add_fab.set_halign(gtk::Align::Center);
        add_fab.set_tooltip_text(Some("Add Device"));

        let rail_devices_box = gtk::Box::new(gtk::Orientation::Vertical, 8);
        rail_devices_box.set_vexpand(true);
        rail_devices_box.set_halign(gtk::Align::Center);
        let rail_scroll = gtk::ScrolledWindow::builder()
            .hscrollbar_policy(gtk::PolicyType::Never)
            .vexpand(true)
            .child(&rail_devices_box)
            .build();

        let rail_sep = gtk::Separator::new(gtk::Orientation::Horizontal);
        rail_sep.set_margin_start(8);
        rail_sep.set_margin_end(8);
        let rail_settings_holder = gtk::Box::new(gtk::Orientation::Vertical, 0);
        rail_settings_holder.set_halign(gtk::Align::Center);

        rail_inner.append(&add_fab);
        rail_inner.append(&rail_scroll);
        rail_inner.append(&rail_sep);
        rail_inner.append(&rail_settings_holder);
        rail.append(&rail_inner);

        // ── Right Pane: HeaderBar + Content Stack ───────────────────
        let right = gtk::Box::new(gtk::Orientation::Vertical, 0);
        right.set_hexpand(true);
        right.set_vexpand(true);

        let header = adw::HeaderBar::new();
        let title_lbl = gtk::Label::new(Some("LibrePods"));
        title_lbl.add_css_class("title-4");
        header.set_title_widget(Some(&title_lbl));

        let content_stack = gtk::Stack::new();
        content_stack.set_vexpand(true);
        content_stack.set_hexpand(true);
        content_stack.set_transition_type(gtk::StackTransitionType::Crossfade);
        content_stack.set_transition_duration(140);

        let empty_page = adw::StatusPage::builder()
            .icon_name("audio-headphones-symbolic")
            .title("No device selected")
            .description("Connect your AirPods or click + in the rail to add a device.")
            .build();
        content_stack.add_named(&empty_page, Some("empty"));

        let disconnected_remove_btn = gtk::Button::with_label("Remove Device");
        disconnected_remove_btn.add_css_class("destructive-action");
        disconnected_remove_btn.add_css_class("pill");
        disconnected_remove_btn.set_halign(gtk::Align::Center);
        let disconnected_page = adw::StatusPage::builder()
            .icon_name("bluetooth-disabled-symbolic")
            .title("Device Disconnected")
            .description("This device is currently offline.")
            .child(&disconnected_remove_btn)
            .build();
        content_stack.add_named(&disconnected_page, Some("disconnected"));

        // ── Settings Page (AdwPreferencesPage) ──────────────────────
        let settings_page = adw::PreferencesPage::new();
        let appearance_group = adw::PreferencesGroup::builder()
            .title("Appearance &amp; Tray")
            .build();

        let theme_row = adw::ActionRow::builder()
            .title("Theme")
            .subtitle("Switch between Catppuccin Mocha (Dark) and Latte (Light).")
            .build();
        let tray_row = adw::SwitchRow::builder()
            .title("Show Battery Percentage in Tray")
            .subtitle("Display numeric text in the tray icon instead of a ring gauge.")
            .active(app_settings.tray_text_mode)
            .build();
        let autostart_sync = Rc::new(Cell::new(false));
        let autostart_row = adw::SwitchRow::builder()
            .title("Launch at Login")
            .subtitle("Automatically start LibrePods minimized to the tray when you sign in.")
            .active(is_autostart_enabled())
            .build();
        let stem_row = adw::SwitchRow::builder()
            .title("Stem Press Track Control")
            .subtitle("Double press = next track, triple press = previous track.")
            .active(app_settings.stem_control)
            .build();

        let controls_group = adw::PreferencesGroup::builder()
            .title("Input &amp; Media")
            .build();
        controls_group.add(&stem_row);

        let about_group = adw::PreferencesGroup::builder().title("About").build();
        let (ver_row, _) = info_row("Version", env!("CARGO_PKG_VERSION"), false, &toast_overlay);
        let (plat_row, _) = info_row(
            "Platform",
            "Linux (Rust / GTK4 / libadwaita / BlueZ)",
            false,
            &toast_overlay,
        );
        let (vid_row, _) = info_row(
            "VendorID Spoofing",
            "DeviceID = bluetooth:004C:0000:0000",
            true,
            &toast_overlay,
        );
        about_group.add(&ver_row);
        about_group.add(&plat_row);
        about_group.add(&vid_row);

        appearance_group.add(&theme_row);
        appearance_group.add(&tray_row);
        appearance_group.add(&autostart_row);
        settings_page.add(&appearance_group);
        settings_page.add(&controls_group);
        settings_page.add(&about_group);
        content_stack.add_named(&settings_page, Some("settings"));

        // ── Add Device Page ─────────────────────────────────────────
        let add_page = adw::PreferencesPage::new();
        let add_device_group = adw::PreferencesGroup::builder()
            .title("Add Device")
            .description("Select a paired Bluetooth device to manage in LibrePods.")
            .build();
        add_page.add(&add_device_group);
        content_stack.add_named(&add_page, Some("add-device"));

        right.append(&header);
        right.append(&content_stack);

        root.append(&rail);
        root.append(&right);
        toast_overlay.set_child(Some(&root));

        let window = adw::ApplicationWindow::builder()
            .application(app)
            .title("LibrePods")
            .default_width(960)
            .default_height(720)
            .width_request(640)
            .height_request(460)
            .hide_on_close(true)
            .content(&toast_overlay)
            .build();

        let ui_state = Rc::new(RefCell::new(UiState {
            settings: (*app_settings).clone(),
            stem_control: Arc::clone(&stem_control),
            tray_handle: tray_handle.clone(),
            tokio_handle: tokio_handle.clone(),
            device_managers: Arc::clone(&device_managers),
            connected_devices: Vec::new(),
            devices_list: load_devices_map(),
            device_states: HashMap::new(),
            airpods_views: HashMap::new(),
            nothing_views: HashMap::new(),
            active_page: ActivePage::None,
            debounce_timers: HashMap::new(),
            toast_overlay: toast_overlay.clone(),
            rail_devices_box,
            rail_settings_holder,
            content_stack,
            add_device_group,
            add_device_list: None,
            _hold: hold_guard,
        }));

        // Wire Theme segmented control
        let rc_theme = ui_state.clone();
        let theme_selector = LinkedSelector::new(
            MyTheme::ALL,
            app_settings.theme,
            MyTheme::label,
            false,
            move |theme| {
                style::apply_theme(theme);
                let mut st = rc_theme.borrow_mut();
                st.settings.theme = theme;
                st.settings.save();
            },
        );
        theme_row.add_suffix(&theme_selector.widget);

        // Wire tray text mode toggle
        let rc_tray = ui_state.clone();
        tray_row.connect_active_notify(move |r| {
            let enabled = r.is_active();
            let (handle_opt, tokio_h) = {
                let mut st = rc_tray.borrow_mut();
                st.settings.tray_text_mode = enabled;
                st.settings.save();
                (st.tray_handle.clone(), st.tokio_handle.clone())
            };
            if let Some(handle) = handle_opt {
                tokio_h.spawn(async move {
                    handle
                        .update(|tray: &mut MyTray| {
                            tray.text_mode = enabled;
                        })
                        .await;
                });
            }
        });

        // Wire Launch at Login toggle (XDG autostart)
        let overlay_auto = toast_overlay.clone();
        let sync_auto = autostart_sync.clone();
        autostart_row.connect_active_notify(move |r| {
            if sync_auto.get() {
                return;
            }
            let enabled = r.is_active();
            if let Err(e) = set_autostart_enabled(enabled) {
                error!("Failed to update autostart setting: {}", e);
                sync_auto.set(true);
                r.set_active(!enabled);
                sync_auto.set(false);
                let toast = adw::Toast::new(&format!("Failed to update startup setting: {}", e));
                toast.set_timeout(4);
                overlay_auto.add_toast(toast);
            } else {
                let msg = if enabled {
                    "LibrePods will launch at login"
                } else {
                    "Removed LibrePods from login startup"
                };
                let toast = adw::Toast::new(msg);
                toast.set_timeout(2);
                overlay_auto.add_toast(toast);
            }
        });

        // Wire stem control toggle
        let rc_stem = ui_state.clone();
        stem_row.connect_active_notify(move |r| {
            let enabled = r.is_active();
            let mut st = rc_stem.borrow_mut();
            st.settings.stem_control = enabled;
            st.settings.save();
            st.stem_control.store(enabled, Ordering::Relaxed);
            let bitmask = if enabled { 0x06 } else { 0x00 };
            let targets: Vec<String> = st
                .connected_devices
                .iter()
                .filter(|mac| matches!(st.device_states.get(*mac), Some(DeviceState::AirPods(_))))
                .cloned()
                .collect();
            for mac in targets {
                st.spawn_airpods_cmd(mac, ControlCommandIdentifiers::StemConfig, vec![bitmask]);
            }
        });

        // Wire Remove Device button on disconnected page
        let rc_disc_rm = ui_state.clone();
        disconnected_remove_btn.connect_clicked(move |_| {
            let mac_opt = match &rc_disc_rm.borrow().active_page {
                ActivePage::Device(m) => Some(m.clone()),
                _ => None,
            };
            if let Some(mac) = mac_opt {
                UiState::remove_device(&rc_disc_rm, &mac);
            }
        });

        // Wire + FAB
        let rc_fab = ui_state.clone();
        add_fab.connect_clicked(move |_| {
            UiState::select_page(&rc_fab, ActivePage::AddDevice);
        });

        UiState::rebuild_rail(&ui_state);
        ui_state
            .borrow()
            .content_stack
            .set_visible_child_name("empty");

        // Drain BluetoothUIMessage channel on GTK main loop
        if let Some(mut rx) = rx_slot.borrow_mut().take() {
            let rc_bt = ui_state.clone();
            let app_cb = app.clone();
            let win_cb = window.clone();
            glib::timeout_add_local(Duration::from_millis(25), move || {
                while let Ok(msg) = rx.try_recv() {
                    UiState::handle_bt_message(&rc_bt, &app_cb, &win_cb, msg);
                }
                glib::ControlFlow::Continue
            });
        }

        if !start_minimized {
            window.present();
        }
    });

    app.run_with_args::<&str>(&[]);
}

async fn load_paired_devices() -> Vec<(Address, String)> {
    let mut devices = Vec::new();
    let Ok(session) = bluer::Session::new().await else {
        error!("Failed to open BlueZ session while listing paired devices");
        return devices;
    };
    let Ok(adapter) = session.default_adapter().await else {
        error!("Failed to get default Bluetooth adapter");
        return devices;
    };
    let Ok(addresses) = adapter.device_addresses().await else {
        error!("Failed to list Bluetooth device addresses");
        return devices;
    };
    for addr in addresses {
        let Ok(device) = adapter.device(addr) else {
            continue;
        };
        if matches!(device.is_paired().await, Ok(true)) {
            let name = device
                .name()
                .await
                .ok()
                .flatten()
                .unwrap_or_else(|| "Unknown".to_string());
            devices.push((addr, name));
        }
    }
    devices.sort_by(|a, b| a.1.cmp(&b.1).then_with(|| a.0.cmp(&b.0)));
    devices
}
