use crate::components::{LinkedSelector, info_row, status_pill};
use gtk4 as gtk;
use libadwaita as adw;
use libadwaita::prelude::*;
use librepods_core::models::{DeviceData, DeviceInformation, NothingAncMode, NothingState};
use std::rc::Rc;

pub struct NothingView {
    pub widget: gtk::ScrolledWindow,
    anc_selector: LinkedSelector<NothingAncMode>,
    name_label: gtk::Label,
    serial_label: gtk::Label,
    fw_label: gtk::Label,
}

impl NothingView {
    pub fn new(
        mac: String,
        device_data: Option<&DeviceData>,
        state: &NothingState,
        toast_overlay: &adw::ToastOverlay,
        on_anc: Rc<dyn Fn(String, NothingAncMode)>,
        on_remove: Rc<dyn Fn(String)>,
    ) -> Self {
        let content = gtk::Box::new(gtk::Orientation::Vertical, 18);
        content.set_margin_top(24);
        content.set_margin_bottom(24);
        content.set_margin_start(24);
        content.set_margin_end(24);

        // Hero card
        let hero = gtk::Box::new(gtk::Orientation::Horizontal, 12);
        hero.add_css_class("hero-card");

        let icon_box = gtk::Box::new(gtk::Orientation::Horizontal, 0);
        icon_box.add_css_class("battery-tile");
        let icon = gtk::Image::from_icon_name("audio-headphones-symbolic");
        icon.set_pixel_size(28);
        icon_box.append(&icon);

        let title_col = gtk::Box::new(gtk::Orientation::Vertical, 2);
        title_col.set_hexpand(true);
        title_col.set_valign(gtk::Align::Center);
        let initial_name = device_data
            .map(|d| d.name.as_str())
            .unwrap_or("Nothing Earbuds");
        let name_label = gtk::Label::new(Some(initial_name));
        name_label.add_css_class("title-2");
        name_label.set_halign(gtk::Align::Start);
        let mac_label = gtk::Label::new(Some(&mac));
        mac_label.add_css_class("mono-value");
        mac_label.set_halign(gtk::Align::Start);
        title_col.append(&name_label);
        title_col.append(&mac_label);

        hero.append(&icon_box);
        hero.append(&title_col);
        hero.append(&status_pill("Connected", true));

        // Noise control group
        let anc_group = adw::PreferencesGroup::builder()
            .title("Noise Control")
            .build();
        let mac_cb = mac.clone();
        let anc_selector = LinkedSelector::new(
            NothingAncMode::ALL,
            state.anc_mode,
            NothingAncMode::short_label,
            true,
            move |mode| {
                on_anc(mac_cb.clone(), mode);
            },
        );
        let anc_box = gtk::Box::new(gtk::Orientation::Vertical, 0);
        anc_box.add_css_class("card");
        anc_box.set_margin_top(4);
        let anc_inner = gtk::Box::new(gtk::Orientation::Vertical, 0);
        anc_inner.set_margin_top(12);
        anc_inner.set_margin_bottom(12);
        anc_inner.set_margin_start(12);
        anc_inner.set_margin_end(12);
        anc_inner.append(&anc_selector.widget);
        anc_box.append(&anc_inner);
        anc_group.add(&anc_box);

        // Device info group
        let info_group = adw::PreferencesGroup::builder()
            .title("Device Information")
            .build();
        let (serial_row, serial_label) = info_row("Serial Number", "", true, toast_overlay);
        let (fw_row, fw_label) = info_row("Firmware Version", "", false, toast_overlay);
        info_group.add(&serial_row);
        info_group.add(&fw_row);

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

        content.append(&hero);
        content.append(&anc_group);
        content.append(&info_group);
        content.append(&remove_group);

        let clamp = adw::Clamp::builder()
            .maximum_size(820)
            .tightening_threshold(600)
            .child(&content)
            .build();

        let scroller = gtk::ScrolledWindow::builder()
            .hscrollbar_policy(gtk::PolicyType::Never)
            .vexpand(true)
            .hexpand(true)
            .child(&clamp)
            .build();

        let view = Self {
            widget: scroller,
            anc_selector,
            name_label,
            serial_label,
            fw_label,
        };
        if let Some(d) = device_data {
            view.update_info(d);
        }
        view
    }

    pub fn apply_state(&self, state: &NothingState) {
        self.anc_selector.set_selected(state.anc_mode);
    }

    pub fn update_info(&self, data: &DeviceData) {
        self.name_label.set_text(&data.name);
        if let Some(DeviceInformation::Nothing(ref info)) = data.information {
            self.serial_label.set_text(&info.serial_number);
            self.fw_label.set_text(&info.firmware_version);
        }
    }
}
