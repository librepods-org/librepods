use std::io;
use std::path::{Path, PathBuf};

const DESKTOP_FILENAME: &str = "me.kavishdevar.librepods.desktop";

pub fn get_autostart_path() -> PathBuf {
    let config_dir = std::env::var("XDG_CONFIG_HOME")
        .unwrap_or_else(|_| format!("{}/.config", std::env::var("HOME").unwrap_or_default()));
    PathBuf::from(config_dir)
        .join("autostart")
        .join(DESKTOP_FILENAME)
}

pub fn resolve_exec_path() -> io::Result<PathBuf> {
    if let Ok(appimage) = std::env::var("APPIMAGE")
        && !appimage.is_empty()
    {
        return Ok(PathBuf::from(appimage));
    }
    std::env::current_exe()
}

pub fn build_autostart_desktop_entry(exec_path: &Path) -> String {
    let exec_str = exec_path.to_string_lossy();
    let quoted_exec = if exec_str.contains(' ') {
        format!("\"{}\"", exec_str)
    } else {
        exec_str.into_owned()
    };
    format!(
        "[Desktop Entry]\n\
         Type=Application\n\
         Name=LibrePods\n\
         Comment=Control your AirPods on Linux\n\
         Exec={quoted_exec} --start-minimized\n\
         Icon=me.kavishdevar.librepods\n\
         Terminal=false\n\
         Categories=Utility;AudioVideo;\n\
         X-GNOME-Autostart-enabled=true\n"
    )
}

pub fn is_autostart_enabled() -> bool {
    is_autostart_enabled_at(&get_autostart_path())
}

pub fn is_autostart_enabled_at(path: &Path) -> bool {
    path.exists()
}

pub fn set_autostart_enabled(enabled: bool) -> io::Result<()> {
    let exec_path = resolve_exec_path()?;
    set_autostart_enabled_at(&get_autostart_path(), &exec_path, enabled)
}

pub fn set_autostart_enabled_at(path: &Path, exec_path: &Path, enabled: bool) -> io::Result<()> {
    if enabled {
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let content = build_autostart_desktop_entry(exec_path);
        std::fs::write(path, content)
    } else if path.exists() {
        std::fs::remove_file(path)
    } else {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn autostart_desktop_entry_format() {
        let entry = build_autostart_desktop_entry(Path::new("/usr/bin/librepods"));
        assert!(entry.contains("Type=Application\n"));
        assert!(entry.contains("Exec=/usr/bin/librepods --start-minimized\n"));
        assert!(entry.contains("X-GNOME-Autostart-enabled=true\n"));

        let spaced = build_autostart_desktop_entry(Path::new("/opt/My Apps/librepods"));
        assert!(spaced.contains("Exec=\"/opt/My Apps/librepods\" --start-minimized\n"));
    }

    #[test]
    fn autostart_toggle_round_trip() {
        let dir = std::env::temp_dir().join(format!("librepods_autostart_{}", std::process::id()));
        let path = dir.join("autostart").join(DESKTOP_FILENAME);
        let exec = Path::new("/usr/local/bin/librepods");

        assert!(!is_autostart_enabled_at(&path));
        set_autostart_enabled_at(&path, exec, true).unwrap();
        assert!(is_autostart_enabled_at(&path));
        let written = std::fs::read_to_string(&path).unwrap();
        assert!(written.contains("Exec=/usr/local/bin/librepods --start-minimized"));

        set_autostart_enabled_at(&path, exec, false).unwrap();
        assert!(!is_autostart_enabled_at(&path));
        // Idempotent disable
        set_autostart_enabled_at(&path, exec, false).unwrap();

        let _ = std::fs::remove_dir_all(&dir);
    }
}
