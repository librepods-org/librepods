use crate::models::DeviceData;
use log::{debug, error};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::path::{Path, PathBuf};

pub fn get_devices_path() -> PathBuf {
    let data_dir = std::env::var("XDG_DATA_HOME")
        .unwrap_or_else(|_| format!("{}/.local/share", std::env::var("HOME").unwrap_or_default()));
    PathBuf::from(data_dir)
        .join("librepods")
        .join("devices.json")
}

pub fn get_preferences_path() -> PathBuf {
    let config_dir = std::env::var("XDG_CONFIG_HOME")
        .unwrap_or_else(|_| format!("{}/.config", std::env::var("HOME").unwrap_or_default()));
    PathBuf::from(config_dir)
        .join("librepods")
        .join("preferences.json")
}

pub fn get_app_settings_path() -> PathBuf {
    let home = std::env::var("HOME").unwrap_or_default();

    let config_dir =
        std::env::var("XDG_CONFIG_HOME").unwrap_or_else(|_| format!("{}/.config", home));
    let data_dir =
        std::env::var("XDG_DATA_HOME").unwrap_or_else(|_| format!("{}/.local/share", home));

    let new_path = PathBuf::from(&config_dir)
        .join("librepods")
        .join("app_settings.json");

    let old_path = PathBuf::from(&data_dir).join("app_settings.json");

    if old_path.exists() && !new_path.exists() {
        if let Some(parent) = new_path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        if std::fs::copy(&old_path, &new_path).is_ok() {
            let _ = std::fs::remove_file(&old_path);
        }
    }

    new_path
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct AppSettings {
    #[serde(deserialize_with = "deserialize_theme")]
    pub theme: MyTheme,
    pub tray_text_mode: bool,
    pub stem_control: bool,
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            theme: MyTheme::Dark,
            tray_text_mode: false,
            stem_control: false,
        }
    }
}

impl AppSettings {
    pub fn load() -> Self {
        Self::load_from(&get_app_settings_path())
    }

    pub fn load_from(path: &Path) -> Self {
        match std::fs::read_to_string(path) {
            Ok(raw) => serde_json::from_str(&raw).unwrap_or_else(|e| {
                error!("Failed to parse settings at {}: {}", path.display(), e);
                Self::default()
            }),
            Err(_) => Self::default(),
        }
    }

    pub fn save(&self) {
        self.save_to(&get_app_settings_path());
    }

    pub fn save_to(&self, path: &Path) {
        if let Some(parent) = path.parent()
            && let Err(e) = std::fs::create_dir_all(parent)
        {
            error!(
                "Failed to create settings directory {}: {}",
                parent.display(),
                e
            );
            return;
        }
        match serde_json::to_string_pretty(self) {
            Ok(json) => {
                debug!("Writing settings to {}", path.display());
                if let Err(e) = std::fs::write(path, json) {
                    error!("Failed to write settings to {}: {}", path.display(), e);
                }
            }
            Err(e) => error!("Failed to serialize settings: {}", e),
        }
    }
}

pub fn load_devices_map() -> HashMap<String, DeviceData> {
    let path = get_devices_path();
    let raw = match std::fs::read_to_string(&path) {
        Ok(s) => s,
        Err(e) => {
            if e.kind() != std::io::ErrorKind::NotFound {
                error!("Failed to read devices file {}: {}", path.display(), e);
            }
            return HashMap::new();
        }
    };
    serde_json::from_str(&raw).unwrap_or_else(|e| {
        error!("Failed to deserialize devices file: {}", e);
        HashMap::new()
    })
}

pub fn save_devices_map(devices: &HashMap<String, DeviceData>) {
    let path = get_devices_path();
    if let Some(parent) = path.parent()
        && let Err(e) = std::fs::create_dir_all(parent)
    {
        error!(
            "Failed to create devices directory {}: {}",
            parent.display(),
            e
        );
        return;
    }
    match serde_json::to_string_pretty(devices) {
        Ok(json) => {
            if let Err(e) = std::fs::write(&path, json) {
                error!("Failed to write devices file {}: {}", path.display(), e);
            }
        }
        Err(e) => error!("Failed to serialize devices file: {}", e),
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum MyTheme {
    Dark,
    Light,
}

impl MyTheme {
    pub const ALL: &'static [MyTheme] = &[Self::Dark, Self::Light];

    pub const fn label(self) -> &'static str {
        match self {
            Self::Dark => "Dark",
            Self::Light => "Light",
        }
    }

    pub const fn is_dark(self) -> bool {
        matches!(self, Self::Dark)
    }
}

fn deserialize_theme<'de, D>(deserializer: D) -> Result<MyTheme, D::Error>
where
    D: serde::Deserializer<'de>,
{
    let raw = String::deserialize(deserializer).unwrap_or_default();
    Ok(if raw.eq_ignore_ascii_case("light") {
        MyTheme::Light
    } else {
        MyTheme::Dark
    })
}

impl std::fmt::Display for MyTheme {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.label())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn app_settings_round_trip() {
        let dir = std::env::temp_dir().join(format!("librepods_test_{}", std::process::id()));
        let path = dir.join("app_settings.json");

        let original = AppSettings {
            theme: MyTheme::Light,
            tray_text_mode: true,
            stem_control: true,
        };
        original.save_to(&path);

        let loaded = AppSettings::load_from(&path);
        assert_eq!(loaded, original);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn app_settings_defaults_for_missing_fields() {
        let dir = std::env::temp_dir().join(format!("librepods_partial_{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("app_settings.json");
        std::fs::write(&path, r#"{"tray_text_mode": true}"#).unwrap();

        let loaded = AppSettings::load_from(&path);
        assert_eq!(loaded.theme, MyTheme::Dark);
        assert!(loaded.tray_text_mode);
        assert!(!loaded.stem_control);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn app_settings_migrates_removed_themes_to_dark() {
        let dir =
            std::env::temp_dir().join(format!("librepods_legacy_theme_{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("app_settings.json");
        std::fs::write(
            &path,
            r#"{"theme": "CatppuccinMocha", "tray_text_mode": true, "stem_control": true}"#,
        )
        .unwrap();

        let loaded = AppSettings::load_from(&path);
        assert_eq!(loaded.theme, MyTheme::Dark);
        assert!(loaded.tray_text_mode);
        assert!(loaded.stem_control);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
