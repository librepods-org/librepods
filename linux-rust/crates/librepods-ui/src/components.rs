use gtk4 as gtk;
use libadwaita as adw;
use libadwaita::prelude::*;
use librepods_core::protocol_types::{BatteryComponent, BatteryInfo, BatteryStatus};
use std::cell::Cell;
use std::rc::Rc;

pub fn status_pill(label: &str, online: bool) -> gtk::Label {
    let pill = gtk::Label::new(Some(label));
    pill.add_css_class("status-pill");
    if !online {
        pill.add_css_class("offline");
    }
    pill.set_valign(gtk::Align::Center);
    pill
}

pub fn switch_row(
    title: &str,
    subtitle: Option<&str>,
    initial: bool,
    syncing: Rc<Cell<bool>>,
    on_toggle: impl Fn(bool) + 'static,
) -> adw::SwitchRow {
    let row = adw::SwitchRow::builder()
        .title(title)
        .active(initial)
        .build();
    if let Some(sub) = subtitle {
        row.set_subtitle(sub);
    }
    row.connect_active_notify(move |r| {
        if syncing.get() {
            return;
        }
        on_toggle(r.is_active());
    });
    row
}

pub struct LinkedSelector<T: Copy + PartialEq + 'static> {
    pub widget: gtk::Box,
    buttons: Vec<(T, gtk::ToggleButton)>,
    syncing: Rc<Cell<bool>>,
}

impl<T: Copy + PartialEq + 'static> LinkedSelector<T> {
    pub fn new(
        options: &[T],
        selected: T,
        label_of: fn(T) -> &'static str,
        expand: bool,
        on_select: impl Fn(T) + 'static + Clone,
    ) -> Self {
        let container = gtk::Box::new(gtk::Orientation::Horizontal, 3);
        container.add_css_class("linked-pill");
        container.set_valign(gtk::Align::Center);
        if expand {
            container.set_hexpand(true);
            container.set_homogeneous(true);
        }

        let syncing = Rc::new(Cell::new(false));
        let mut buttons: Vec<(T, gtk::ToggleButton)> = Vec::with_capacity(options.len());
        let mut first_btn: Option<gtk::ToggleButton> = None;

        for &opt in options {
            let btn = gtk::ToggleButton::with_label(label_of(opt));
            if expand {
                btn.set_hexpand(true);
            }
            if let Some(ref group_head) = first_btn {
                btn.set_group(Some(group_head));
            } else {
                first_btn = Some(btn.clone());
            }
            btn.set_active(opt == selected);

            let syncing_cb = syncing.clone();
            let on_select_cb = on_select.clone();
            btn.connect_toggled(move |b| {
                if syncing_cb.get() || !b.is_active() {
                    return;
                }
                on_select_cb(opt);
            });

            container.append(&btn);
            buttons.push((opt, btn));
        }

        Self {
            widget: container,
            buttons,
            syncing,
        }
    }

    pub fn set_selected(&self, value: T) {
        self.syncing.set(true);
        for (opt, btn) in &self.buttons {
            btn.set_active(*opt == value);
        }
        self.syncing.set(false);
    }

    pub fn set_visible_options(&self, visible: &[T]) {
        for (opt, btn) in &self.buttons {
            btn.set_visible(visible.contains(opt));
        }
    }
}

pub struct SliderRow {
    pub row: gtk::Box,
    pub scale: gtk::Scale,
    value_label: gtk::Label,
    syncing: Rc<Cell<bool>>,
}

impl SliderRow {
    pub fn new(
        title: &str,
        subtitle: &str,
        initial: u8,
        min_label: &str,
        max_label: &str,
        on_change: impl Fn(u8) + 'static,
    ) -> Self {
        let outer = gtk::Box::new(gtk::Orientation::Vertical, 6);
        outer.set_margin_top(12);
        outer.set_margin_bottom(12);
        outer.set_margin_start(16);
        outer.set_margin_end(16);

        let header = gtk::Box::new(gtk::Orientation::Horizontal, 8);
        let title_col = gtk::Box::new(gtk::Orientation::Vertical, 2);
        title_col.set_hexpand(true);

        let title_lbl = gtk::Label::new(Some(title));
        title_lbl.set_halign(gtk::Align::Start);
        let sub_lbl = gtk::Label::new(Some(subtitle));
        sub_lbl.set_halign(gtk::Align::Start);
        sub_lbl.add_css_class("dim-caption");
        sub_lbl.set_wrap(true);

        title_col.append(&title_lbl);
        title_col.append(&sub_lbl);

        let value_label = gtk::Label::new(Some(&format!("{}%", initial)));
        value_label.add_css_class("percent-badge");
        value_label.set_valign(gtk::Align::Center);

        header.append(&title_col);
        header.append(&value_label);

        let scale = gtk::Scale::with_range(gtk::Orientation::Horizontal, 0.0, 100.0, 1.0);
        scale.set_value(f64::from(initial));
        scale.set_draw_value(false);
        scale.set_hexpand(true);

        let syncing = Rc::new(Cell::new(false));
        let syncing_cb = syncing.clone();
        let val_lbl_cb = value_label.clone();
        scale.connect_value_changed(move |s| {
            let v = s.value().round().clamp(0.0, 100.0) as u8;
            val_lbl_cb.set_text(&format!("{}%", v));
            if syncing_cb.get() {
                return;
            }
            on_change(v);
        });

        let labels_row = gtk::Box::new(gtk::Orientation::Horizontal, 8);
        let min_lbl = gtk::Label::new(Some(min_label));
        min_lbl.add_css_class("dim-caption");
        min_lbl.set_halign(gtk::Align::Start);
        min_lbl.set_hexpand(true);
        let max_lbl = gtk::Label::new(Some(max_label));
        max_lbl.add_css_class("dim-caption");
        max_lbl.set_halign(gtk::Align::End);
        labels_row.append(&min_lbl);
        labels_row.append(&max_lbl);

        outer.append(&header);
        outer.append(&scale);
        outer.append(&labels_row);

        Self {
            row: outer,
            scale,
            value_label,
            syncing,
        }
    }

    pub fn set_value(&self, val: u8) {
        self.syncing.set(true);
        let clamped = val.min(100);
        self.scale.set_value(f64::from(clamped));
        self.value_label.set_text(&format!("{}%", clamped));
        self.syncing.set(false);
    }
}

pub fn info_row(
    title: &str,
    value: &str,
    copyable: bool,
    toast_overlay: &adw::ToastOverlay,
) -> (adw::ActionRow, gtk::Label) {
    let row = adw::ActionRow::builder().title(title).build();
    let val_lbl = gtk::Label::new(Some(if value.is_empty() { "—" } else { value }));
    val_lbl.add_css_class("mono-value");
    val_lbl.set_selectable(true);
    val_lbl.set_valign(gtk::Align::Center);
    row.add_suffix(&val_lbl);

    if copyable {
        let copy_btn = gtk::Button::from_icon_name("edit-copy-symbolic");
        copy_btn.add_css_class("flat");
        copy_btn.set_valign(gtk::Align::Center);
        copy_btn.set_tooltip_text(Some("Copy to clipboard"));

        let toast_overlay_cb = toast_overlay.clone();
        let val_lbl_cb = val_lbl.clone();
        let title_owned = title.to_string();
        copy_btn.connect_clicked(move |btn| {
            let text = val_lbl_cb.text();
            if text.is_empty() || text == "—" {
                return;
            }
            btn.clipboard().set_text(&text);
            let toast = adw::Toast::new(&format!("Copied {}", title_owned));
            toast.set_timeout(2);
            toast_overlay_cb.add_toast(toast);
        });
        row.add_suffix(&copy_btn);
    }

    (row, val_lbl)
}

pub fn battery_strip_update(container: &gtk::Box, battery: &[BatteryInfo]) {
    while let Some(child) = container.first_child() {
        container.remove(&child);
    }

    if battery.is_empty() {
        let waiting = gtk::Label::new(Some("Waiting for battery data…"));
        waiting.add_css_class("dim-caption");
        waiting.set_halign(gtk::Align::Start);
        container.append(&waiting);
        return;
    }

    let ordered = [
        (BatteryComponent::Headphone, "Headphones"),
        (BatteryComponent::Left, "Left"),
        (BatteryComponent::Right, "Right"),
        (BatteryComponent::Case, "Case"),
    ];

    for (component, label) in ordered {
        if let Some(info) = battery.iter().find(|b| b.component == component) {
            container.append(&battery_tile(label, info.level, info.status));
        }
    }
}

fn battery_tile(label: &str, level: u8, status: BatteryStatus) -> gtk::Box {
    let disconnected = status == BatteryStatus::Disconnected;
    let charging = matches!(
        status,
        BatteryStatus::Charging | BatteryStatus::OptimizedCharging
    );

    let tile = gtk::Box::new(gtk::Orientation::Vertical, 6);
    tile.add_css_class("battery-tile");
    tile.set_hexpand(true);

    let top = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    let sub = match status {
        BatteryStatus::Disconnected => format!("{} · Offline", label),
        BatteryStatus::Charging => format!("{} · Charging", label),
        BatteryStatus::OptimizedCharging => format!("{} · Optimized", label),
        BatteryStatus::NotCharging => label.to_string(),
    };
    let name_lbl = gtk::Label::new(Some(&sub));
    name_lbl.add_css_class("dim-caption");
    name_lbl.set_halign(gtk::Align::Start);
    name_lbl.set_hexpand(true);

    let pct_text = if disconnected {
        "—".to_string()
    } else {
        format!("{}%", level)
    };
    let pct_lbl = gtk::Label::new(Some(&pct_text));
    pct_lbl.add_css_class("heading");
    top.append(&name_lbl);
    top.append(&pct_lbl);

    let bar = gtk::ProgressBar::new();
    bar.add_css_class("battery-bar");
    if disconnected {
        bar.set_fraction(0.0);
    } else {
        bar.set_fraction(f64::from(level.min(100)) / 100.0);
        if !charging {
            if level <= 15 {
                bar.add_css_class("low");
            } else if level <= 25 {
                bar.add_css_class("warning");
            }
        }
    }

    tile.append(&top);
    tile.append(&bar);
    tile
}

pub fn rail_button(
    icon_name: &str,
    label: &str,
    selected: bool,
    connected_dot: Option<bool>,
) -> gtk::Button {
    let btn = gtk::Button::new();
    btn.add_css_class("nav-rail-item");
    btn.set_halign(gtk::Align::Center);
    if selected {
        btn.add_css_class("active");
    }

    let outer = gtk::Box::new(gtk::Orientation::Vertical, 4);
    outer.set_halign(gtk::Align::Center);

    let pill = gtk::CenterBox::new();
    pill.add_css_class("rail-pill");
    pill.set_halign(gtk::Align::Center);
    pill.set_valign(gtk::Align::Center);

    let content = gtk::Box::new(gtk::Orientation::Horizontal, 4);
    content.set_halign(gtk::Align::Center);
    content.set_valign(gtk::Align::Center);

    let icon = gtk::Image::from_icon_name(icon_name);
    icon.set_pixel_size(18);
    icon.set_halign(gtk::Align::Center);
    icon.set_valign(gtk::Align::Center);
    content.append(&icon);

    if let Some(conn) = connected_dot {
        let dot = gtk::Box::new(gtk::Orientation::Horizontal, 0);
        dot.add_css_class("status-dot");
        if conn {
            dot.add_css_class("connected");
        }
        dot.set_halign(gtk::Align::Center);
        dot.set_valign(gtk::Align::Center);
        content.append(&dot);
    }

    pill.set_center_widget(Some(&content));

    let text = gtk::Label::new(Some(label));
    text.add_css_class("rail-label");
    text.set_halign(gtk::Align::Center);

    outer.append(&pill);
    outer.append(&text);
    btn.set_child(Some(&outer));
    btn
}

pub fn short_device_label(name: &str) -> String {
    let first = name.split_whitespace().next().unwrap_or(name);
    let mut chars = first.chars();
    let truncated: String = chars.by_ref().take(9).collect();
    if chars.next().is_some() {
        format!("{}…", truncated)
    } else {
        truncated
    }
}
