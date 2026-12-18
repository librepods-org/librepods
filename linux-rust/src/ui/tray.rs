// use ksni::TrayMethods; // provides the spawn method

use ab_glyph::{Font, ScaleFont};
use ksni::{Icon, ToolTip};
use tokio::sync::mpsc::UnboundedSender;

use crate::bluetooth::aacp::{BatteryStatus, ControlCommandIdentifiers};
use crate::ui::messages::BluetoothUIMessage;
use crate::utils::get_app_settings_path;

#[derive(Debug, Clone)]
pub struct MyTray {
    /// Name of the connected AirPods, as shown in the applet.
    pub device_name: Option<String>,
    /// Saved AirPods as (address, name), for the Connect menu.
    pub saved_airpods: Vec<(String, String)>,
    pub conversation_detect_enabled: Option<bool>,
    pub battery_headphone: Option<u8>,
    pub battery_headphone_status: Option<BatteryStatus>,
    pub battery_l: Option<u8>,
    pub battery_l_status: Option<BatteryStatus>,
    pub battery_r: Option<u8>,
    pub battery_r_status: Option<BatteryStatus>,
    pub battery_c: Option<u8>,
    pub battery_c_status: Option<BatteryStatus>,
    pub connected: bool,
    pub listening_mode: Option<u8>,
    pub allow_off_option: Option<u8>,
    pub command_tx: Option<UnboundedSender<(ControlCommandIdentifiers, Vec<u8>)>>,
    pub ui_tx: Option<UnboundedSender<BluetoothUIMessage>>,
}

impl ksni::Tray for MyTray {
    fn id(&self) -> String {
        env!("CARGO_PKG_NAME").into()
    }
    /// Left click opens the window, as users expect on KDE/COSMIC (upstream #636).
    fn activate(&mut self, _x: i32, _y: i32) {
        if let Some(tx) = &self.ui_tx {
            let _ = tx.send(BluetoothUIMessage::OpenWindow);
        }
    }
    fn title(&self) -> String {
        "AirPods".into()
    }
    fn icon_pixmap(&self) -> Vec<Icon> {
        let text = {
            let mut levels: Vec<u8> = Vec::new();
            if let Some(h) = self.battery_headphone {
                if self.battery_headphone_status != Some(BatteryStatus::Disconnected) {
                    levels.push(h);
                }
            } else {
                if let Some(l) = self.battery_l
                    && self.battery_l_status != Some(BatteryStatus::Disconnected)
                {
                    levels.push(l);
                }
                if let Some(r) = self.battery_r
                    && self.battery_r_status != Some(BatteryStatus::Disconnected)
                {
                    levels.push(r);
                }
                // if let Some(c) = self.battery_c {
                //     if self.battery_c_status != Some(BatteryStatus::Disconnected) {
                //         levels.push(c);
                //     }
                // }
            }
            let min_battery = levels.iter().min().copied();
            if let Some(b) = min_battery {
                format!("{}", b)
            } else {
                "?".to_string()
            }
        };
        let any_bud_charging = matches!(self.battery_l_status, Some(BatteryStatus::Charging))
            || matches!(self.battery_r_status, Some(BatteryStatus::Charging));
        let app_settings_path = get_app_settings_path();
        let settings = std::fs::read_to_string(&app_settings_path)
            .ok()
            .and_then(|s| serde_json::from_str::<serde_json::Value>(&s).ok());
        let text_mode = settings
            .clone()
            .and_then(|v| v.get("tray_text_mode").cloned())
            .and_then(|ttm| serde_json::from_value(ttm).ok())
            .unwrap_or(false);
        let icon = generate_icon(&text, text_mode, any_bud_charging);
        vec![icon]
    }
    fn tool_tip(&self) -> ToolTip {
        let format_component =
            |label: &str, level: Option<u8>, status: Option<BatteryStatus>| -> String {
                match (level, status) {
                    (None, _) => format!("{}: -", label),
                    // A bud reporting Disconnected with a level is sitting in the case.
                    (Some(l), Some(BatteryStatus::Disconnected)) if label != "C" => {
                        format!("{}: {}% (in case)", label, l)
                    }
                    _ => {
                        let pct = level.map(|b| format!("{}%", b)).unwrap_or("?".to_string());
                        let suffix = if status == Some(BatteryStatus::Charging) {
                            "⚡"
                        } else {
                            ""
                        };
                        format!("{}: {}{}", label, pct, suffix)
                    }
                }
            };

        let l = format_component("L", self.battery_l, self.battery_l_status);
        let r = format_component("R", self.battery_r, self.battery_r_status);
        let c = format_component("C", self.battery_c, self.battery_c_status);

        ToolTip {
            icon_name: "".to_string(),
            icon_pixmap: vec![],
            title: "Battery Status".to_string(),
            description: format!("{} {} {}", l, r, c),
        }
    }
    fn menu(&self) -> Vec<ksni::MenuItem<Self>> {
        use ksni::menu::*;
        let allow_off = self.allow_off_option == Some(0x01);
        let options = if allow_off {
            vec![
                ("Off", 0x01),
                ("Noise Cancellation", 0x02),
                ("Transparency", 0x03),
                ("Adaptive", 0x04),
            ]
        } else {
            vec![
                ("Noise Cancellation", 0x02),
                ("Transparency", 0x03),
                ("Adaptive", 0x04),
            ]
        };
        let selected = self
            .listening_mode
            .and_then(|mode| options.iter().position(|&(_, val)| val == mode))
            .unwrap_or(0);
        let options_clone = options.clone();
        let mut items: Vec<ksni::MenuItem<Self>> = vec![];
        if !self.connected {
            // One "Connect" item per saved pair of AirPods.
            for (mac, name) in self.saved_airpods.clone() {
                let label = if self.saved_airpods.len() == 1 {
                    "Connect AirPods".to_string()
                } else {
                    format!("Connect {name}")
                };
                items.push(
                    StandardItem {
                        label,
                        icon_name: "bluetooth-active".into(),
                        activate: Box::new(move |_: &mut Self| {
                            if let Ok(addr) = mac.parse() {
                                tokio::spawn(async move {
                                    if let Err(e) = crate::bluetooth::discovery::connect_device(addr).await {
                                        log::warn!("Connect from tray failed: {}", e);
                                    }
                                });
                            }
                        }),
                        ..Default::default()
                    }
                    .into(),
                );
            }
        }
        if self.connected {
            items.push(
                StandardItem {
                    label: "Disconnect AirPods".into(),
                    icon_name: "bluetooth-disabled".into(),
                    activate: Box::new(|_: &mut Self| {
                        tokio::spawn(async move {
                            if let Some(addr) = crate::bluetooth::discovery::connected_airpods_address().await
                                && let Err(e) = crate::bluetooth::discovery::disconnect_device(addr).await
                            {
                                log::warn!("Disconnect from tray failed: {}", e);
                            }
                        });
                    }),
                    ..Default::default()
                }
                .into(),
            );
        }
        items.extend(vec![
            StandardItem {
                label: "Open Window".into(),
                icon_name: "window-new".into(),
                activate: Box::new(|this: &mut Self| {
                    if let Some(tx) = &this.ui_tx {
                        let _ = tx.send(BluetoothUIMessage::OpenWindow);
                    }
                }),
                ..Default::default()
            }
            .into(),
            RadioGroup {
                selected,
                select: Box::new(move |this: &mut Self, current| {
                    if let Some(tx) = &this.command_tx {
                        let value = options_clone
                            .get(current)
                            .map(|&(_, val)| val)
                            .unwrap_or(0x02);
                        if tx
                            .send((ControlCommandIdentifiers::ListeningMode, vec![value]))
                            .is_ok()
                        {
                            // Update right away so the menu never shows two checked
                            // items while waiting for the AirPods to confirm (#635).
                            this.listening_mode = Some(value);
                        }
                    }
                }),
                options: options
                    .into_iter()
                    .map(|(label, _)| RadioItem {
                        label: label.into(),
                        ..Default::default()
                    })
                    .collect(),
                ..Default::default()
            }
            .into(),
            MenuItem::Separator,
            CheckmarkItem {
                label: "Conversation Detection".into(),
                checked: self.conversation_detect_enabled.unwrap_or(false),
                enabled: self.conversation_detect_enabled.is_some(),
                activate: Box::new(|this: &mut Self| {
                    if let Some(tx) = &this.command_tx
                        && let Some(is_enabled) = this.conversation_detect_enabled
                    {
                        let new_state = !is_enabled;
                        let value = if !new_state { 0x02 } else { 0x01 };
                        let _ = tx.send((
                            ControlCommandIdentifiers::ConversationDetectConfig,
                            vec![value],
                        ));
                        this.conversation_detect_enabled = Some(new_state);
                    }
                }),
                ..Default::default()
            }
            .into(),
            StandardItem {
                label: "Exit".into(),
                icon_name: "application-exit".into(),
                activate: Box::new(|_| std::process::exit(0)),
                ..Default::default()
            }
            .into(),
        ]);
        items
    }
}

/// Draws text with a dark outline so the tray icon stays readable on both light
/// and dark panels (COSMIC lets the panel theme differ from the app theme).
fn draw_outlined_text(
    img: &mut image::RgbaImage,
    color: image::Rgba<u8>,
    x: i32,
    y: i32,
    scale: ab_glyph::PxScale,
    font: &ab_glyph::FontRef,
    text: &str,
) {
    use imageproc::drawing::draw_text_mut;
    let outline = image::Rgba([0u8, 0u8, 0u8, 255u8]);
    const R: i32 = 3;
    for dy in -R..=R {
        for dx in -R..=R {
            if (dx != 0 || dy != 0) && dx * dx + dy * dy <= R * R {
                draw_text_mut(img, outline, x + dx, y + dy, scale, font, text);
            }
        }
    }
    draw_text_mut(img, color, x, y, scale, font, text);
}

fn generate_icon(text: &str, text_mode: bool, charging: bool) -> Icon {
    use ab_glyph::{FontRef, PxScale};
    use image::{ImageBuffer, Rgba};

    let width = 64;
    let height = 64;

    let mut img = ImageBuffer::from_fn(width, height, |_, _| Rgba([0u8, 0u8, 0u8, 0u8]));

    let font_data = include_bytes!("../../assets/font/DejaVuSans.ttf");
    let font = match FontRef::try_from_slice(font_data) {
        Ok(f) => f,
        Err(_) => {
            return Icon {
                width: width as i32,
                height: height as i32,
                data: vec![0u8; (width * height * 4) as usize],
            };
        }
    };
    if !text_mode {
        let percentage = text.parse::<f32>().unwrap_or(0.0) / 100.0;

        let center_x = width as f32 / 2.0;
        let center_y = height as f32 / 2.0;
        let inner_radius = 22.0;
        let outer_radius = 28.0;

        // ring background
        for y in 0..height {
            for x in 0..width {
                let dx = x as f32 - center_x;
                let dy = y as f32 - center_y;
                let dist = (dx * dx + dy * dy).sqrt();
                if dist > inner_radius && dist <= outer_radius {
                    img.put_pixel(x, y, Rgba([128u8, 128u8, 128u8, 255u8]));
                }
            }
        }

        // ring
        for y in 0..height {
            for x in 0..width {
                let dx = x as f32 - center_x;
                let dy = y as f32 - center_y;
                let dist = (dx * dx + dy * dy).sqrt();
                if dist > inner_radius && dist <= outer_radius {
                    let angle = dy.atan2(dx);
                    let angle_from_top =
                        (angle + std::f32::consts::PI / 2.0).rem_euclid(2.0 * std::f32::consts::PI);
                    if angle_from_top <= percentage * 2.0 * std::f32::consts::PI {
                        img.put_pixel(x, y, Rgba([0u8, 255u8, 0u8, 255u8]));
                    }
                }
            }
        }
        if charging {
            let emoji = "⚡";
            let scale = PxScale::from(48.0);
            let color = Rgba([0u8, 255u8, 0u8, 255u8]);
            let scaled_font = font.as_scaled(scale);
            let mut emoji_width = 0.0;
            for c in emoji.chars() {
                let glyph_id = font.glyph_id(c);
                emoji_width += scaled_font.h_advance(glyph_id);
            }
            let x = ((width as f32 - emoji_width) / 2.0).max(0.0) as i32;
            let y = ((height as f32 - scale.y) / 2.0).max(0.0) as i32;
            draw_outlined_text(&mut img, color, x, y, scale, &font, emoji);
        }
    } else {
        // battery text
        let scale = PxScale::from(48.0);
        // Always white (with the dark outline): green text was hard to read on the
        // panel. Charging is shown in the tooltip and the window.
        let _ = charging;
        let color = Rgba([255u8, 255u8, 255u8, 255u8]);

        let measure = |scale: PxScale| -> f32 {
            let scaled_font = font.as_scaled(scale);
            text.chars()
                .map(|c| scaled_font.h_advance(font.glyph_id(c)))
                .sum()
        };
        let mut scale = scale;
        let mut text_width = measure(scale);
        // Leave room for the outline; shrink e.g. "100" so it isn't clipped.
        let max_width = width as f32 - 8.0;
        if text_width > max_width {
            scale = PxScale::from(scale.y * max_width / text_width);
            text_width = measure(scale);
        }
        let x = ((width as f32 - text_width) / 2.0).max(0.0) as i32;
        let y = ((height as f32 - scale.y) / 2.0).max(0.0) as i32;

        draw_outlined_text(&mut img, color, x, y, scale, &font, text);
    }

    let mut data = Vec::with_capacity((width * height * 4) as usize);
    for pixel in img.pixels() {
        data.push(pixel[3]);
        data.push(pixel[0]);
        data.push(pixel[1]);
        data.push(pixel[2]);
    }

    Icon {
        width: width as i32,
        height: height as i32,
        data,
    }
}


#[cfg(test)]
mod tests {
    #[test]
    fn icons_render_with_visible_pixels() {
        for (text, text_mode, charging) in [("100", true, false), ("42", true, true), ("70", false, true)] {
            let icon = super::generate_icon(text, text_mode, charging);
            assert_eq!(icon.data.len(), 64 * 64 * 4);
            // ARGB: count pixels with non-zero alpha.
            let opaque = icon.data.chunks(4).filter(|p| p[0] > 0).count();
            assert!(opaque > 100, "{text}: only {opaque} visible pixels");
        }
    }
}

