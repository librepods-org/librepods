use crate::components::{
    LinkedSelector, SliderRow, battery_strip_update, info_row, status_pill, switch_row,
};
use gtk4 as gtk;
use libadwaita as adw;
use libadwaita::prelude::*;
use librepods_core::models::{
    AirPodsCapabilities, AirPodsNoiseControlMode, AirPodsState, CallControlMode, ClickHoldAction,
    DeviceData, DeviceInformation, IntervalSpeed, MicMode, VolumeSwipeSpeed, airpods_model_name,
};
use librepods_core::protocol_types::ControlCommandIdentifiers;
use std::cell::{Cell, RefCell};
use std::rc::Rc;

pub type SendCmdFn = Rc<dyn Fn(String, ControlCommandIdentifiers, Vec<u8>)>;
pub type SendDebouncedFn = Rc<dyn Fn(String, ControlCommandIdentifiers, Vec<u8>)>;
pub type RenameFn = Rc<dyn Fn(String, String)>;
pub type RemoveFn = Rc<dyn Fn(String)>;

pub struct AirPodsCallbacks {
    pub on_send: SendCmdFn,
    pub on_debounced: SendDebouncedFn,
    pub on_rename: RenameFn,
    pub on_remove: RemoveFn,
}

pub struct AirPodsView {
    pub widget: gtk::Box,
    syncing: Rc<Cell<bool>>,
    state: Rc<RefCell<AirPodsState>>,
    caps: Rc<Cell<AirPodsCapabilities>>,
    stack: adw::ViewStack,
    page_audio: adw::ViewStackPage,
    page_access: adw::ViewStackPage,
    name_label: gtk::Label,
    subtitle_label: gtk::Label,
    battery_box: gtk::Box,
    listening_group: adw::PreferencesGroup,
    listening_selector: LinkedSelector<AirPodsNoiseControlMode>,
    audio_toggles_group: adw::PreferencesGroup,
    ca_row: adw::SwitchRow,
    pv_row: adw::SwitchRow,
    allow_off_row: adw::SwitchRow,
    adaptive_slider: SliderRow,
    hold_group: adw::PreferencesGroup,
    left_hold_selector: LinkedSelector<ClickHoldAction>,
    right_hold_selector: LinkedSelector<ClickHoldAction>,
    cycle_chips: Vec<(AirPodsNoiseControlMode, gtk::ToggleButton)>,
    timing_group: adw::PreferencesGroup,
    press_speed_row: adw::ActionRow,
    hold_duration_row: adw::ActionRow,
    press_speed_selector: LinkedSelector<IntervalSpeed>,
    hold_duration_selector: LinkedSelector<IntervalSpeed>,
    volume_swipe_row: adw::SwitchRow,
    volume_swipe_speed_row: adw::ActionRow,
    volume_swipe_speed_selector: LinkedSelector<VolumeSwipeSpeed>,
    call_row: adw::ActionRow,
    mic_selector: LinkedSelector<MicMode>,
    call_selector: LinkedSelector<CallControlMode>,
    ear_detect_row: adw::SwitchRow,
    auto_connect_row: adw::SwitchRow,
    sleep_detect_row: adw::SwitchRow,
    access_group: adw::PreferencesGroup,
    one_bud_anc_row: adw::SwitchRow,
    in_case_tone_row: adw::SwitchRow,
    chime_group: adw::PreferencesGroup,
    chime_slider: SliderRow,
    hearing_aid_row: adw::SwitchRow,
    rename_entry: adw::EntryRow,
    model_label: gtk::Label,
    manufacturer_label: gtk::Label,
    serial_label: gtk::Label,
    left_serial_label: gtk::Label,
    right_serial_label: gtk::Label,
    hw_rev_label: gtk::Label,
    fw_label: gtk::Label,
    sw_label: gtk::Label,
}

impl AirPodsView {
    pub fn new(
        mac: String,
        device_data: Option<&DeviceData>,
        initial: &AirPodsState,
        toast_overlay: &adw::ToastOverlay,
        callbacks: AirPodsCallbacks,
    ) -> Self {
        let AirPodsCallbacks {
            on_send,
            on_debounced,
            on_rename,
            on_remove,
        } = callbacks;
        let syncing = Rc::new(Cell::new(false));
        let state = Rc::new(RefCell::new(initial.clone()));
        let initial_model = device_data.and_then(|d| match &d.information {
            Some(DeviceInformation::AirPods(info)) => Some(info.model_number.as_str()),
            _ => None,
        });
        let initial_caps = initial_model
            .map(AirPodsCapabilities::for_model_number)
            .unwrap_or_else(AirPodsCapabilities::all);
        let caps = Rc::new(Cell::new(initial_caps));

        let root = gtk::Box::new(gtk::Orientation::Vertical, 0);
        root.set_vexpand(true);
        root.set_hexpand(true);

        // Hero header (fixed above tabs)
        let hero_wrap = gtk::Box::new(gtk::Orientation::Vertical, 12);
        hero_wrap.set_margin_top(18);
        hero_wrap.set_margin_bottom(10);
        hero_wrap.set_margin_start(24);
        hero_wrap.set_margin_end(24);

        let hero = gtk::Box::new(gtk::Orientation::Vertical, 14);
        hero.add_css_class("hero-card");

        let hero_top = gtk::Box::new(gtk::Orientation::Horizontal, 12);
        let icon_box = gtk::Box::new(gtk::Orientation::Horizontal, 0);
        icon_box.add_css_class("battery-tile");
        let hero_icon = gtk::Image::from_icon_name("audio-headphones-symbolic");
        hero_icon.set_pixel_size(26);
        icon_box.append(&hero_icon);

        let title_col = gtk::Box::new(gtk::Orientation::Vertical, 2);
        title_col.set_hexpand(true);
        title_col.set_valign(gtk::Align::Center);
        let name_label = gtk::Label::new(Some(if initial.device_name.is_empty() {
            "AirPods"
        } else {
            &initial.device_name
        }));
        name_label.add_css_class("title-2");
        name_label.set_halign(gtk::Align::Start);

        let subtitle_label = gtk::Label::new(Some(&mac));
        subtitle_label.add_css_class("mono-value");
        subtitle_label.set_halign(gtk::Align::Start);

        title_col.append(&name_label);
        title_col.append(&subtitle_label);

        hero_top.append(&icon_box);
        hero_top.append(&title_col);
        hero_top.append(&status_pill("Connected", true));

        let battery_box = gtk::Box::new(gtk::Orientation::Horizontal, 10);
        battery_box.set_homogeneous(true);
        battery_strip_update(&battery_box, &initial.battery);

        hero.append(&hero_top);
        hero.append(&battery_box);
        hero_wrap.append(&hero);

        // ViewStack + ViewSwitcher (Option A tabbed categories)
        let stack = adw::ViewStack::new();
        stack.set_vexpand(true);
        stack.set_hexpand(true);

        let switcher = adw::ViewSwitcher::builder()
            .stack(&stack)
            .policy(adw::ViewSwitcherPolicy::Wide)
            .halign(gtk::Align::Center)
            .build();
        switcher.set_margin_bottom(6);

        let sep = gtk::Separator::new(gtk::Orientation::Horizontal);

        // Helper for building a scrollable clamped tab page
        let wrap_page = |child: &gtk::Box| -> gtk::ScrolledWindow {
            child.set_margin_top(18);
            child.set_margin_bottom(24);
            child.set_margin_start(24);
            child.set_margin_end(24);
            let clamp = adw::Clamp::builder()
                .maximum_size(820)
                .tightening_threshold(600)
                .child(child)
                .build();
            gtk::ScrolledWindow::builder()
                .hscrollbar_policy(gtk::PolicyType::Never)
                .vexpand(true)
                .hexpand(true)
                .child(&clamp)
                .build()
        };

        // ── Tab 1: Audio ────────────────────────────────────────────
        let audio_page = gtk::Box::new(gtk::Orientation::Vertical, 18);
        let listening_group = adw::PreferencesGroup::builder()
            .title("Listening Mode")
            .description("Blend active noise cancellation and transparency dynamically.")
            .build();

        let mac_lm = mac.clone();
        let on_send_lm = on_send.clone();
        let state_lm = state.clone();
        let listening_selector = LinkedSelector::new(
            AirPodsNoiseControlMode::ALL_WITH_OFF,
            initial.noise_control_mode,
            AirPodsNoiseControlMode::short_label,
            true,
            move |mode| {
                state_lm.borrow_mut().noise_control_mode = mode;
                on_send_lm(
                    mac_lm.clone(),
                    ControlCommandIdentifiers::ListeningMode,
                    vec![mode.to_byte()],
                );
            },
        );
        listening_selector.set_visible_options(initial.available_listening_modes());

        let seg_card = gtk::Box::new(gtk::Orientation::Vertical, 0);
        seg_card.add_css_class("card");
        let seg_inner = gtk::Box::new(gtk::Orientation::Vertical, 10);
        seg_inner.set_margin_top(14);
        seg_inner.set_margin_bottom(14);
        seg_inner.set_margin_start(14);
        seg_inner.set_margin_end(14);
        seg_inner.append(&listening_selector.widget);

        let mac_anc = mac.clone();
        let on_deb_anc = on_debounced.clone();
        let state_anc = state.clone();
        let adaptive_slider = SliderRow::new(
            "Adaptive Audio Strength",
            "Control how much external noise is filtered in Adaptive mode.",
            initial.adaptive_ui_level(),
            "More Noise",
            "Less Noise",
            move |ui_val| {
                let raw = 100u8.saturating_sub(ui_val.min(100));
                state_anc.borrow_mut().auto_anc_strength = raw;
                on_deb_anc(
                    mac_anc.clone(),
                    ControlCommandIdentifiers::AutoAncStrength,
                    vec![raw],
                );
            },
        );
        adaptive_slider
            .row
            .set_visible(initial.noise_control_mode == AirPodsNoiseControlMode::Adaptive);
        seg_inner.append(&adaptive_slider.row);
        seg_card.append(&seg_inner);
        listening_group.add(&seg_card);

        let audio_toggles_group = adw::PreferencesGroup::builder()
            .title("Audio Features")
            .build();

        let make_toggle = |title: &str,
                           subtitle: &str,
                           init: bool,
                           id: ControlCommandIdentifiers|
         -> adw::SwitchRow {
            let mac_t = mac.clone();
            let on_send_t = on_send.clone();
            switch_row(title, Some(subtitle), init, syncing.clone(), move |on| {
                let val = if on { 0x01 } else { 0x02 };
                on_send_t(mac_t.clone(), id, vec![val]);
            })
        };

        let ca_row = make_toggle(
            "Conversation Awareness",
            "Lowers media volume when it detects that you are speaking.",
            initial.conversation_awareness_enabled,
            ControlCommandIdentifiers::ConversationDetectConfig,
        );
        let pv_row = make_toggle(
            "Personalized Volume",
            "Adjusts media volume in response to your surrounding environment.",
            initial.personalized_volume_enabled,
            ControlCommandIdentifiers::AdaptiveVolumeConfig,
        );
        let allow_off_row = make_toggle(
            "Off Listening Mode",
            "Includes Off in listening modes. Loud sounds are not reduced when Off.",
            initial.allow_off_mode,
            ControlCommandIdentifiers::AllowOffOption,
        );
        audio_toggles_group.add(&ca_row);
        audio_toggles_group.add(&pv_row);
        audio_toggles_group.add(&allow_off_row);

        audio_page.append(&listening_group);
        audio_page.append(&audio_toggles_group);
        let page_audio = stack.add_titled(&wrap_page(&audio_page), Some("audio"), "Audio");
        page_audio.set_icon_name(Some("audio-volume-high-symbolic"));

        // ── Tab 2: Controls ─────────────────────────────────────────
        let controls_page = gtk::Box::new(gtk::Orientation::Vertical, 18);
        let hold_group = adw::PreferencesGroup::builder()
            .title("Press &amp; Hold")
            .build();

        let mac_lh = mac.clone();
        let on_send_lh = on_send.clone();
        let state_lh = state.clone();
        let left_hold_selector = LinkedSelector::new(
            ClickHoldAction::ALL,
            initial.click_hold_left,
            ClickHoldAction::label,
            false,
            move |action| {
                let right = {
                    let mut st = state_lh.borrow_mut();
                    st.click_hold_left = action;
                    st.click_hold_right.to_byte()
                };
                on_send_lh(
                    mac_lh.clone(),
                    ControlCommandIdentifiers::ClickHoldMode,
                    vec![right, action.to_byte()],
                );
            },
        );
        let left_hold_row = adw::ActionRow::builder()
            .title("Left Press &amp; Hold")
            .subtitle("Action when holding the left stem.")
            .build();
        left_hold_row.add_suffix(&left_hold_selector.widget);

        let mac_rh = mac.clone();
        let on_send_rh = on_send.clone();
        let state_rh = state.clone();
        let right_hold_selector = LinkedSelector::new(
            ClickHoldAction::ALL,
            initial.click_hold_right,
            ClickHoldAction::label,
            false,
            move |action| {
                let left = {
                    let mut st = state_rh.borrow_mut();
                    st.click_hold_right = action;
                    st.click_hold_left.to_byte()
                };
                on_send_rh(
                    mac_rh.clone(),
                    ControlCommandIdentifiers::ClickHoldMode,
                    vec![action.to_byte(), left],
                );
            },
        );
        let right_hold_row = adw::ActionRow::builder()
            .title("Right Press &amp; Hold")
            .subtitle("Action when holding the right stem.")
            .build();
        right_hold_row.add_suffix(&right_hold_selector.widget);

        let cycle_row = adw::ActionRow::builder()
            .title("Press &amp; Hold Cycle Modes")
            .subtitle("Keep at least two modes active.")
            .build();
        let chips_box = gtk::Box::new(gtk::Orientation::Horizontal, 6);
        chips_box.set_valign(gtk::Align::Center);

        let mut cycle_chips = Vec::new();
        for &mode in AirPodsNoiseControlMode::ALL_WITH_OFF {
            let chip = gtk::ToggleButton::with_label(mode.short_label());
            chip.add_css_class("chip-toggle");
            chip.set_active((initial.listening_mode_configs & mode.config_bit()) != 0);
            if mode == AirPodsNoiseControlMode::Off {
                chip.set_visible(initial.allow_off_mode);
            }

            let mac_c = mac.clone();
            let on_send_c = on_send.clone();
            let state_c = state.clone();
            let syncing_c = syncing.clone();
            chip.connect_toggled(move |b| {
                if syncing_c.get() {
                    return;
                }
                let next_mask = {
                    let st = state_c.borrow();
                    st.toggled_listening_mode_config(mode)
                };
                if let Some(mask) = next_mask {
                    state_c.borrow_mut().listening_mode_configs = mask;
                    on_send_c(
                        mac_c.clone(),
                        ControlCommandIdentifiers::ListeningModeConfigs,
                        vec![mask],
                    );
                } else {
                    // Enforce minimum two modes enabled
                    syncing_c.set(true);
                    b.set_active(true);
                    syncing_c.set(false);
                }
            });

            chips_box.append(&chip);
            cycle_chips.push((mode, chip));
        }
        cycle_row.add_suffix(&chips_box);

        hold_group.add(&left_hold_row);
        hold_group.add(&right_hold_row);
        hold_group.add(&cycle_row);

        let timing_group = adw::PreferencesGroup::builder()
            .title("Timing &amp; Volume Swipe")
            .build();

        let mac_ps = mac.clone();
        let on_send_ps = on_send.clone();
        let press_speed_selector = LinkedSelector::new(
            IntervalSpeed::ALL,
            initial.double_click_interval,
            IntervalSpeed::label,
            false,
            move |speed| {
                on_send_ps(
                    mac_ps.clone(),
                    ControlCommandIdentifiers::DoubleClickInterval,
                    vec![speed.to_byte()],
                );
            },
        );
        let press_speed_row = adw::ActionRow::builder()
            .title("Press Speed")
            .subtitle("Adjust the double/triple press detection speed.")
            .build();
        press_speed_row.add_suffix(&press_speed_selector.widget);

        let mac_hd = mac.clone();
        let on_send_hd = on_send.clone();
        let hold_duration_selector = LinkedSelector::new(
            IntervalSpeed::ALL,
            initial.click_hold_interval,
            IntervalSpeed::label,
            false,
            move |speed| {
                on_send_hd(
                    mac_hd.clone(),
                    ControlCommandIdentifiers::ClickHoldInterval,
                    vec![speed.to_byte()],
                );
            },
        );
        let hold_duration_row = adw::ActionRow::builder()
            .title("Press &amp; Hold Duration")
            .subtitle("Adjust how long to hold the stem before triggering.")
            .build();
        hold_duration_row.add_suffix(&hold_duration_selector.widget);

        let volume_swipe_row = make_toggle(
            "Volume Swipe",
            "Swipe up or down on the stem to adjust volume.",
            initial.volume_swipe_enabled,
            ControlCommandIdentifiers::VolumeSwipeMode,
        );

        let mac_vs = mac.clone();
        let on_send_vs = on_send.clone();
        let volume_swipe_speed_selector = LinkedSelector::new(
            VolumeSwipeSpeed::ALL,
            initial.volume_swipe_interval,
            VolumeSwipeSpeed::label,
            false,
            move |speed| {
                on_send_vs(
                    mac_vs.clone(),
                    ControlCommandIdentifiers::VolumeSwipeInterval,
                    vec![speed.to_byte()],
                );
            },
        );
        let volume_swipe_speed_row = adw::ActionRow::builder()
            .title("Volume Swipe Speed")
            .subtitle("Delay between volume steps when swiping the stem.")
            .build();
        volume_swipe_speed_row.add_suffix(&volume_swipe_speed_selector.widget);

        timing_group.add(&press_speed_row);
        timing_group.add(&hold_duration_row);
        timing_group.add(&volume_swipe_row);
        timing_group.add(&volume_swipe_speed_row);

        controls_page.append(&hold_group);
        controls_page.append(&timing_group);
        let page_controls =
            stack.add_titled(&wrap_page(&controls_page), Some("controls"), "Controls");
        page_controls.set_icon_name(Some("input-touchpad-symbolic"));

        // ── Tab 3: Calls & Connection ───────────────────────────────
        let calls_page = gtk::Box::new(gtk::Orientation::Vertical, 18);
        let mic_group = adw::PreferencesGroup::builder()
            .title("Microphone &amp; Calls")
            .build();

        let mac_mic = mac.clone();
        let on_send_mic = on_send.clone();
        let mic_selector = LinkedSelector::new(
            MicMode::ALL,
            initial.mic_mode,
            MicMode::label,
            false,
            move |mode| {
                on_send_mic(
                    mac_mic.clone(),
                    ControlCommandIdentifiers::MicMode,
                    vec![mode.to_byte()],
                );
            },
        );
        let mic_row = adw::ActionRow::builder()
            .title("Microphone")
            .subtitle("Choose which AirPod microphone is used.")
            .build();
        mic_row.add_suffix(&mic_selector.widget);

        let mac_call = mac.clone();
        let on_send_call = on_send.clone();
        let call_selector = LinkedSelector::new(
            CallControlMode::ALL,
            initial.call_control_mode,
            CallControlMode::label,
            false,
            move |mode| {
                on_send_call(
                    mac_call.clone(),
                    ControlCommandIdentifiers::CallManagementConfig,
                    mode.to_bytes().to_vec(),
                );
            },
        );
        let call_row = adw::ActionRow::builder()
            .title("Call Controls")
            .subtitle("Stem press mapping for muting and ending calls.")
            .build();
        call_row.add_suffix(&call_selector.widget);

        mic_group.add(&mic_row);
        mic_group.add(&call_row);

        let conn_group = adw::PreferencesGroup::builder().title("Connection").build();
        let ear_detect_row = make_toggle(
            "Automatic Ear Detection",
            "Pause playback when removing an AirPod.",
            initial.ear_detection_enabled,
            ControlCommandIdentifiers::EarDetectionConfig,
        );
        let auto_connect_row = make_toggle(
            "Connect Automatically",
            "Allow AirPods to automatically connect to this device.",
            initial.auto_connect_enabled,
            ControlCommandIdentifiers::AutomaticConnectionConfig,
        );
        let sleep_detect_row = make_toggle(
            "Pause Media When Falling Asleep",
            "Requires AirPods firmware that supports sleep detection.",
            initial.sleep_detection_enabled,
            ControlCommandIdentifiers::SleepDetectionConfig,
        );
        conn_group.add(&ear_detect_row);
        conn_group.add(&auto_connect_row);
        conn_group.add(&sleep_detect_row);

        calls_page.append(&mic_group);
        calls_page.append(&conn_group);
        let page_calls = stack.add_titled(&wrap_page(&calls_page), Some("calls"), "Calls");
        page_calls.set_icon_name(Some("call-start-symbolic"));

        // ── Tab 4: Accessibility ────────────────────────────────────
        let access_page = gtk::Box::new(gtk::Orientation::Vertical, 18);
        let access_group = adw::PreferencesGroup::builder()
            .title("Accessibility &amp; Hearing")
            .build();

        let one_bud_anc_row = make_toggle(
            "Noise Cancellation with One AirPod",
            "Allow ANC when wearing only a single bud.",
            initial.one_bud_anc,
            ControlCommandIdentifiers::OneBudAncMode,
        );
        let in_case_tone_row = make_toggle(
            "Charging Case Sounds",
            "Play chimes from the charging case speaker.",
            initial.in_case_tone_enabled,
            ControlCommandIdentifiers::InCaseToneConfig,
        );

        let mac_ha = mac.clone();
        let on_send_ha = on_send.clone();
        let state_ha = state.clone();
        let hearing_aid_row = switch_row(
            "Hearing Aid",
            Some("Requires VendorID spoofing (004C) in BlueZ config to unlock on hardware."),
            initial.hearing_aid_active(),
            syncing.clone(),
            move |enabled| {
                let enrolled = state_ha.borrow().hearing_aid_enrolled;
                let b = if enabled { 0x01 } else { 0x02 };
                // Send HearingAssistConfig before HearingAid so hearing_aid_active() updates cleanly.
                on_send_ha(
                    mac_ha.clone(),
                    ControlCommandIdentifiers::HearingAssistConfig,
                    vec![b],
                );
                on_send_ha(
                    mac_ha.clone(),
                    ControlCommandIdentifiers::HearingAid,
                    vec![enrolled, b],
                );
            },
        );

        access_group.add(&one_bud_anc_row);
        access_group.add(&in_case_tone_row);
        access_group.add(&hearing_aid_row);

        let chime_group = adw::PreferencesGroup::builder()
            .title("Sound Effects")
            .build();
        let chime_card = gtk::Box::new(gtk::Orientation::Vertical, 0);
        chime_card.add_css_class("card");
        let mac_chime = mac.clone();
        let chime_slider = SliderRow::new(
            "Tone Volume",
            "Volume of sound effects played by your AirPods.",
            initial.chime_volume,
            "Quiet",
            "Loud",
            move |val| {
                on_debounced(
                    mac_chime.clone(),
                    ControlCommandIdentifiers::ChimeVolume,
                    vec![val.min(100), 0x50],
                );
            },
        );
        chime_card.append(&chime_slider.row);
        chime_group.add(&chime_card);

        access_page.append(&access_group);
        access_page.append(&chime_group);
        let page_access = stack.add_titled(
            &wrap_page(&access_page),
            Some("accessibility"),
            "Accessibility",
        );
        page_access.set_icon_name(Some("preferences-desktop-accessibility-symbolic"));

        // ── Tab 5: Device Info ──────────────────────────────────────
        let info_page = gtk::Box::new(gtk::Orientation::Vertical, 18);
        let rename_group = adw::PreferencesGroup::builder()
            .title("Device Name")
            .build();
        let rename_entry = adw::EntryRow::builder()
            .title("Name")
            .text(&initial.device_name)
            .show_apply_button(true)
            .build();
        let mac_rename = mac.clone();
        rename_entry.connect_apply(move |entry| {
            let trimmed = entry.text().trim().to_string();
            if !trimmed.is_empty() {
                on_rename(mac_rename.clone(), trimmed);
            }
        });
        rename_group.add(&rename_entry);

        let details_group = adw::PreferencesGroup::builder()
            .title("Device Information")
            .build();
        let (model_row, model_label) = info_row("Model Number", "", false, toast_overlay);
        let (mfg_row, manufacturer_label) = info_row("Manufacturer", "", false, toast_overlay);
        let (serial_row, serial_label) = info_row("Serial Number", "", true, toast_overlay);
        let (l_serial_row, left_serial_label) =
            info_row("Left Serial Number", "", true, toast_overlay);
        let (r_serial_row, right_serial_label) =
            info_row("Right Serial Number", "", true, toast_overlay);
        let (hw_row, hw_rev_label) = info_row("Hardware Revision", "", false, toast_overlay);
        let (fw_row, fw_label) = info_row("Firmware Version", "", false, toast_overlay);
        let (sw_row, sw_label) = info_row("Software Version", "", false, toast_overlay);

        details_group.add(&model_row);
        details_group.add(&mfg_row);
        details_group.add(&serial_row);
        details_group.add(&l_serial_row);
        details_group.add(&r_serial_row);
        details_group.add(&hw_row);
        details_group.add(&fw_row);
        details_group.add(&sw_row);

        let remove_group = adw::PreferencesGroup::new();
        let remove_row = adw::ActionRow::builder()
            .title("Remove Device")
            .subtitle("Forget this device from LibrePods.")
            .build();
        let remove_btn = gtk::Button::with_label("Remove");
        remove_btn.add_css_class("destructive-action");
        remove_btn.set_valign(gtk::Align::Center);
        let mac_remove = mac.clone();
        remove_btn.connect_clicked(move |_| {
            on_remove(mac_remove.clone());
        });
        remove_row.add_suffix(&remove_btn);
        remove_group.add(&remove_row);

        info_page.append(&rename_group);
        info_page.append(&details_group);
        info_page.append(&remove_group);
        let page_info = stack.add_titled(&wrap_page(&info_page), Some("info"), "Device Info");
        page_info.set_icon_name(Some("dialog-information-symbolic"));

        root.append(&hero_wrap);
        root.append(&switcher);
        root.append(&sep);
        root.append(&stack);

        let view = Self {
            widget: root,
            syncing,
            state,
            caps,
            stack,
            page_audio,
            page_access,
            name_label,
            subtitle_label,
            battery_box,
            listening_group,
            listening_selector,
            audio_toggles_group,
            ca_row,
            pv_row,
            allow_off_row,
            adaptive_slider,
            hold_group,
            left_hold_selector,
            right_hold_selector,
            cycle_chips,
            timing_group,
            press_speed_row,
            hold_duration_row,
            press_speed_selector,
            hold_duration_selector,
            volume_swipe_row,
            volume_swipe_speed_row,
            volume_swipe_speed_selector,
            call_row,
            mic_selector,
            call_selector,
            ear_detect_row,
            auto_connect_row,
            sleep_detect_row,
            access_group,
            one_bud_anc_row,
            in_case_tone_row,
            chime_group,
            chime_slider,
            hearing_aid_row,
            rename_entry,
            model_label,
            manufacturer_label,
            serial_label,
            left_serial_label,
            right_serial_label,
            hw_rev_label,
            fw_label,
            sw_label,
        };

        if let Some(d) = device_data {
            view.update_info(d);
        } else {
            view.apply_capabilities(initial_caps, &mac);
        }
        view
    }

    fn apply_capabilities(&self, c: AirPodsCapabilities, subtitle: &str) {
        self.caps.set(c);
        self.subtitle_label.set_text(subtitle);

        // Tabs
        self.page_audio.set_visible(c.has_audio_tab());
        self.page_access.set_visible(c.has_accessibility_tab());

        let visible_name = self.stack.visible_child_name();
        if (visible_name.as_deref() == Some("audio") && !c.has_audio_tab())
            || (visible_name.as_deref() == Some("accessibility") && !c.has_accessibility_tab())
        {
            self.stack.set_visible_child_name("controls");
        }

        // Audio tab
        self.listening_group
            .set_visible(c.listening_mode || c.adaptive_audio);
        self.listening_selector.widget.set_visible(c.listening_mode);
        let cur_mode = self.state.borrow().noise_control_mode;
        self.adaptive_slider
            .row
            .set_visible(c.adaptive_audio && cur_mode == AirPodsNoiseControlMode::Adaptive);

        self.audio_toggles_group
            .set_visible(c.conversation_awareness || c.adaptive_volume || c.listening_mode);
        self.ca_row.set_visible(c.conversation_awareness);
        self.pv_row.set_visible(c.adaptive_volume);
        self.allow_off_row.set_visible(c.listening_mode);

        // Controls tab
        self.hold_group.set_visible(c.press_and_hold);
        let has_press_speed = c.press_and_hold || c.stem_controls;
        self.press_speed_row.set_visible(has_press_speed);
        self.hold_duration_row.set_visible(c.press_and_hold);
        self.volume_swipe_row.set_visible(c.swipe_for_volume);
        self.volume_swipe_speed_row.set_visible(c.swipe_for_volume);
        self.timing_group
            .set_visible(has_press_speed || c.swipe_for_volume);

        // Calls & Connection tab
        self.call_row.set_visible(c.stem_controls);
        self.sleep_detect_row.set_visible(c.sleep_detection);

        // Accessibility tab
        self.access_group
            .set_visible(c.listening_mode || c.case_speaker || c.hearing_aid);
        self.one_bud_anc_row.set_visible(c.listening_mode);
        self.in_case_tone_row.set_visible(c.case_speaker);
        self.hearing_aid_row.set_visible(c.hearing_aid);
        self.chime_group.set_visible(c.chime_volume);
    }

    pub fn apply_state(&self, next: &AirPodsState) {
        self.syncing.set(true);
        *self.state.borrow_mut() = next.clone();

        self.name_label.set_text(if next.device_name.is_empty() {
            "AirPods"
        } else {
            &next.device_name
        });
        battery_strip_update(&self.battery_box, &next.battery);
        self.listening_selector
            .set_visible_options(next.available_listening_modes());
        self.listening_selector
            .set_selected(next.noise_control_mode);
        self.ca_row.set_active(next.conversation_awareness_enabled);
        self.pv_row.set_active(next.personalized_volume_enabled);
        self.allow_off_row.set_active(next.allow_off_mode);
        let c = self.caps.get();
        self.adaptive_slider.row.set_visible(
            c.adaptive_audio && next.noise_control_mode == AirPodsNoiseControlMode::Adaptive,
        );
        self.adaptive_slider.set_value(next.adaptive_ui_level());

        self.left_hold_selector.set_selected(next.click_hold_left);
        self.right_hold_selector.set_selected(next.click_hold_right);
        for (mode, chip) in &self.cycle_chips {
            chip.set_active((next.listening_mode_configs & mode.config_bit()) != 0);
            if *mode == AirPodsNoiseControlMode::Off {
                chip.set_visible(next.allow_off_mode);
            }
        }
        self.press_speed_selector
            .set_selected(next.double_click_interval);
        self.hold_duration_selector
            .set_selected(next.click_hold_interval);
        self.volume_swipe_row.set_active(next.volume_swipe_enabled);
        self.volume_swipe_speed_selector
            .set_selected(next.volume_swipe_interval);

        self.mic_selector.set_selected(next.mic_mode);
        self.call_selector.set_selected(next.call_control_mode);
        self.ear_detect_row.set_active(next.ear_detection_enabled);
        self.auto_connect_row.set_active(next.auto_connect_enabled);
        self.sleep_detect_row
            .set_active(next.sleep_detection_enabled);

        self.one_bud_anc_row.set_active(next.one_bud_anc);
        self.in_case_tone_row.set_active(next.in_case_tone_enabled);
        self.chime_slider.set_value(next.chime_volume);
        self.hearing_aid_row.set_active(next.hearing_aid_active());

        self.syncing.set(false);
    }

    pub fn update_info(&self, data: &DeviceData) {
        if !data.name.is_empty() {
            self.name_label.set_text(&data.name);
            if !self.rename_entry.has_focus() {
                self.rename_entry.set_text(&data.name);
            }
        }
        if let Some(DeviceInformation::AirPods(ref info)) = data.information {
            let model_caps = AirPodsCapabilities::for_model_number(&info.model_number);
            let sub = if let Some(friendly) = airpods_model_name(&info.model_number) {
                format!("{} · {}", friendly, info.model_number)
            } else if !info.model_number.is_empty() {
                info.model_number.clone()
            } else {
                self.subtitle_label.text().to_string()
            };
            self.apply_capabilities(model_caps, &sub);

            self.model_label.set_text(&fallback(&info.model_number));
            self.manufacturer_label
                .set_text(&fallback(&info.manufacturer));
            self.serial_label.set_text(&fallback(&info.serial_number));
            self.left_serial_label
                .set_text(&fallback(&info.left_serial_number));
            self.right_serial_label
                .set_text(&fallback(&info.right_serial_number));
            self.hw_rev_label
                .set_text(&fallback(&info.hardware_revision));
            self.fw_label.set_text(&fallback(&info.version1));
            self.sw_label.set_text(&fallback(&info.version3));
        }
    }
}

fn fallback(s: &str) -> String {
    if s.is_empty() {
        "—".to_string()
    } else {
        s.to_string()
    }
}
