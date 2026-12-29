use ab_glyph::{Font, ScaleFont};
use ksni::{Icon, ToolTip};
use tokio::sync::mpsc::UnboundedSender;

use crate::messages::BluetoothUIMessage;
use librepods_core::protocol_types::{BatteryStatus, ControlCommandIdentifiers};

#[derive(Debug)]
pub struct MyTray {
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
    pub supports_listening_mode: bool,
    pub supports_conversation_awareness: bool,
    pub listening_mode: Option<u8>,
    pub allow_off_option: Option<u8>,
    pub text_mode: bool,
    pub command_tx: Option<UnboundedSender<(ControlCommandIdentifiers, Vec<u8>)>>,
    pub ui_tx: Option<UnboundedSender<BluetoothUIMessage>>,
}

impl MyTray {
    pub fn reset(&mut self) {
        self.connected = false;
        self.supports_listening_mode = false;
        self.supports_conversation_awareness = false;
        self.conversation_detect_enabled = None;
        self.battery_headphone = None;
        self.battery_headphone_status = None;
        self.battery_l = None;
        self.battery_l_status = None;
        self.battery_r = None;
        self.battery_r_status = None;
        self.battery_c = None;
        self.battery_c_status = None;
        self.listening_mode = None;
        self.allow_off_option = None;
        self.command_tx = None;
    }
}

impl ksni::Tray for MyTray {
    fn id(&self) -> String {
        "librepods".into()
    }
    fn title(&self) -> String {
        "LibrePods".into()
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
            }
            levels
                .iter()
                .min()
                .map(|b| b.to_string())
                .unwrap_or_else(|| "?".to_string())
        };
        let is_charging = |s: Option<BatteryStatus>| {
            matches!(
                s,
                Some(BatteryStatus::Charging | BatteryStatus::OptimizedCharging)
            )
        };
        let any_charging = is_charging(self.battery_headphone_status)
            || is_charging(self.battery_l_status)
            || is_charging(self.battery_r_status);
        vec![generate_icon(&text, self.text_mode, any_charging)]
    }
    fn tool_tip(&self) -> ToolTip {
        let format_component =
            |label: &str, level: Option<u8>, status: Option<BatteryStatus>| -> String {
                match status {
                    Some(BatteryStatus::Disconnected) => format!("{}: —", label),
                    _ => {
                        let pct = level
                            .map(|b| format!("{}%", b))
                            .unwrap_or_else(|| "?".to_string());
                        let suffix = if matches!(
                            status,
                            Some(BatteryStatus::Charging | BatteryStatus::OptimizedCharging)
                        ) {
                            "⚡"
                        } else {
                            ""
                        };
                        format!("{}: {}{}", label, pct, suffix)
                    }
                }
            };

        let description = if self.battery_headphone.is_some() {
            format_component("HP", self.battery_headphone, self.battery_headphone_status)
        } else {
            let l = format_component("L", self.battery_l, self.battery_l_status);
            let r = format_component("R", self.battery_r, self.battery_r_status);
            let c = format_component("C", self.battery_c, self.battery_c_status);
            format!("{}  {}  {}", l, r, c)
        };

        ToolTip {
            icon_name: "".to_string(),
            icon_pixmap: vec![],
            title: "LibrePods Battery".to_string(),
            description,
        }
    }
    fn menu(&self) -> Vec<ksni::MenuItem<Self>> {
        use ksni::menu::*;
        let mut items: Vec<ksni::MenuItem<Self>> = vec![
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
        ];

        if self.connected && self.supports_listening_mode {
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
            items.push(
                RadioGroup {
                    selected,
                    select: Box::new(move |this: &mut Self, current| {
                        if let Some(tx) = &this.command_tx {
                            let value = options_clone
                                .get(current)
                                .map(|&(_, val)| val)
                                .unwrap_or(0x02);
                            let _ =
                                tx.send((ControlCommandIdentifiers::ListeningMode, vec![value]));
                        }
                    }),
                    options: options
                        .into_iter()
                        .map(|(label, _)| RadioItem {
                            label: label.into(),
                            ..Default::default()
                        })
                        .collect(),
                }
                .into(),
            );
        }

        if self.connected && self.supports_conversation_awareness {
            items.push(MenuItem::Separator);
            items.push(
                CheckmarkItem {
                    label: "Conversation Awareness".into(),
                    checked: self.conversation_detect_enabled.unwrap_or(false),
                    enabled: self.conversation_detect_enabled.is_some(),
                    activate: Box::new(|this: &mut Self| {
                        if let Some(tx) = &this.command_tx
                            && let Some(is_enabled) = this.conversation_detect_enabled
                        {
                            let new_state = !is_enabled;
                            let value = if new_state { 0x01 } else { 0x02 };
                            if tx
                                .send((
                                    ControlCommandIdentifiers::ConversationDetectConfig,
                                    vec![value],
                                ))
                                .is_ok()
                            {
                                this.conversation_detect_enabled = Some(new_state);
                            }
                        }
                    }),
                    ..Default::default()
                }
                .into(),
            );
        }

        items.push(MenuItem::Separator);
        items.push(
            StandardItem {
                label: "Quit".into(),
                icon_name: "application-exit".into(),
                activate: Box::new(|this: &mut Self| {
                    if let Some(tx) = &this.ui_tx {
                        let _ = tx.send(BluetoothUIMessage::Quit);
                    } else {
                        log::warn!("Tray quit requested but UI channel is unavailable");
                    }
                }),
                ..Default::default()
            }
            .into(),
        );
        items
    }
}

fn generate_icon(text: &str, text_mode: bool, charging: bool) -> Icon {
    use ab_glyph::{FontRef, PxScale};
    use image::{ImageBuffer, Rgba};
    use imageproc::drawing::draw_text_mut;

    let width = 64;
    let height = 64;

    let mut img = ImageBuffer::from_fn(width, height, |_, _| Rgba([0u8, 0u8, 0u8, 0u8]));

    let font_data = include_bytes!("../../../assets/font/DejaVuSans.ttf");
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

        for y in 0..height {
            for x in 0..width {
                let dx = x as f32 - center_x;
                let dy = y as f32 - center_y;
                let dist = (dx * dx + dy * dy).sqrt();
                if dist > inner_radius && dist <= outer_radius {
                    let angle = dy.atan2(dx);
                    let angle_from_top =
                        (angle + std::f32::consts::PI / 2.0).rem_euclid(2.0 * std::f32::consts::PI);
                    let color = if angle_from_top <= percentage * 2.0 * std::f32::consts::PI {
                        if percentage <= 0.2 && !charging {
                            Rgba([243u8, 139u8, 168u8, 255u8]) // Mocha Red #f38ba8
                        } else {
                            Rgba([137u8, 180u8, 250u8, 255u8]) // Mocha Blue #89b4fa
                        }
                    } else {
                        Rgba([108u8, 112u8, 134u8, 180u8]) // Mocha Overlay 0 #6c7086
                    };
                    img.put_pixel(x, y, color);
                }
            }
        }
        if charging {
            let symbol = "⚡";
            let scale = PxScale::from(40.0);
            let color = Rgba([137u8, 180u8, 250u8, 255u8]); // Mocha Blue #89b4fa
            let scaled_font = font.as_scaled(scale);
            let symbol_width: f32 = symbol
                .chars()
                .map(|c| scaled_font.h_advance(font.glyph_id(c)))
                .sum();
            let x = ((width as f32 - symbol_width) / 2.0).max(0.0) as i32;
            let y = ((height as f32 - scale.y) / 2.0).max(0.0) as i32;
            draw_text_mut(&mut img, color, x, y, scale, &font, symbol);
        }
    } else {
        let scale = PxScale::from(46.0);
        let color = if charging {
            Rgba([137u8, 180u8, 250u8, 255u8]) // Mocha Blue #89b4fa
        } else {
            Rgba([205u8, 214u8, 244u8, 255u8]) // Mocha Text #cdd6f4
        };

        let scaled_font = font.as_scaled(scale);
        let text_width: f32 = text
            .chars()
            .map(|c| scaled_font.h_advance(font.glyph_id(c)))
            .sum();
        let x = ((width as f32 - text_width) / 2.0).max(0.0) as i32;
        let y = ((height as f32 - scale.y) / 2.0).max(0.0) as i32;

        draw_text_mut(&mut img, color, x, y, scale, &font, text);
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
