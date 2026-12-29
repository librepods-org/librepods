# AGENTS.md — LibrePods (`linux/rust`)

Guidance for AI coding agents working in this repository.

## Development Branch & Scope

- **Active branch:** `linux/rust` (tracks `origin/linux/rust`), intended to be merged back into `main` once Linux overhaul work is ready.
- **Primary target:** `linux-rust/` (Rust + GTK4 + `libadwaita` + Tokio + BlueZ/`bluer` + PulseAudio + `ksni` system tray).
- **Do not modify** `android/` or the legacy Qt6/QML port in `linux/` unless explicitly asked. Treat `android/`, `docs/`, and `AAP Definitions.md` as read-only protocol and feature references.

## Repository Map

| Path | Purpose |
| --- | --- |
| `linux-rust/Cargo.toml` | Cargo workspace root (`resolver = "3"`, `edition = "2024"`) and `librepods` binary package |
| `linux-rust/src/main.rs` | CLI flags (`--debug`, `--no-tray`, `--start-minimized`, `--le-debug`, `--version`), BlueZ D-Bus watcher, tray spawn, runtime startup |
| `linux-rust/src/devices/airpods.rs` | `AirPodsDevice` lifecycle, handshake, tray/media/UI event routing |
| `linux-rust/src/devices/nothing.rs` | `NothingDevice` lifecycle |
| `linux-rust/crates/librepods-core/` | Pure domain types & persistence: `autostart.rs` (XDG `.desktop` autostart), `crypto.rs` (BLE `ah()` helper), `models.rs` (device metadata, typed enums, capabilities, state), `protocol_types.rs` (AACP opcodes, battery, control types, `LeBatteryUpdate`), `settings.rs` (XDG paths, `AppSettings`, `MyTheme`) |
| `linux-rust/crates/librepods-bluetooth/` | BlueZ/L2CAP/ATT/LE backend: `aacp.rs` (L2CAP PSM `0x1001`, `AACPManager`), `att.rs` (`ATTManager`), `discovery.rs`, `le.rs` (BLE proximity monitor), `managers.rs` (`DeviceManagers`) |
| `linux-rust/crates/librepods-media/` | MPRIS / PulseAudio integration: `controller.rs` (`MediaController`: ear detection pause/resume, CA ducking, stem track controls) |
| `linux-rust/crates/librepods-ui/` | Native GTK4 + `libadwaita` UI & tray: `window.rs` (`adw::Application`, rail, Settings w/ Launch at Login, Add Device), `style.rs` (Catppuccin Mocha Dark & Latte Light CSS), `components.rs`, `airpods.rs`, `nothing.rs`, `tray.rs` (`ksni`), `messages.rs` (`BluetoothUIMessage`) |
| `linux-rust/Justfile` | AppImage packaging and vendored source tarball creation |
| `linux-rust/flatpak/` | Flatpak manifest and metainfo |
| `linux-rust/arch/PKGBUILD` | Arch Linux package build script (`librepods-git`) |
| `linux-rust/README.md` | Linux (Rust + GTK4/`libadwaita`) setup, packaging, and troubleshooting guide |
| `flake.nix`, `default.nix`, `shell.nix` | Nix build and dev shell definitions |
| `.github/workflows/ci-linux-rust.yml` | CI workflow for `linux/rust` and `linux-v*` tags |
| `docs/control_commands.md`, `AAP Definitions.md` | Protocol documentation |

## Build, Test & Lint Commands

Run from repository root (Rust `edition = "2024"` requires a current stable toolchain):

```bash
cargo check --workspace --manifest-path linux-rust/Cargo.toml
cargo build --workspace --manifest-path linux-rust/Cargo.toml
cargo test --workspace --manifest-path linux-rust/Cargo.toml
cargo clippy --workspace --all-targets --manifest-path linux-rust/Cargo.toml
cargo fmt --all --manifest-path linux-rust/Cargo.toml -- --check
```

If working offline (e.g. sandboxed environment), add `--offline` after dependencies are fetched.

System development libraries required: `gtk4`, `libadwaita-1`, `dbus-1` (`libdbus-1-dev`), `libpulse` (`libpulse-dev`). For AppImage packaging, `just`, `linuxdeploy`, and `appimagetool` are used (see `linux-rust/Justfile`).

## Architecture & Coding Conventions

- **Workspace dependency DAG:** `librepods-core` (no internal deps) → `librepods-bluetooth` → `librepods-media`; `librepods-ui` → `librepods-core`, `librepods-bluetooth`; root `librepods` binary wires all four together. Keep pure protocol types, models, settings, crypto, and autostart in `librepods-core` so they stay unit-testable without GTK or BlueZ.
- **Formatting (`.editorconfig`):** UTF-8, LF line endings, trailing newline, 4-space indentation for `.rs` (and `.md`, `.cpp`, `.qml`, `.kt`, `.py`), 2-space default.
- **UI styling:** Define all GTK4/`libadwaita` CSS styles (including `:root` custom properties for Catppuccin Mocha Dark and Latte Light) in `crates/librepods-ui/src/style.rs` and reusable widgets in `crates/librepods-ui/src/components.rs`. Escape literal `&` as `&amp;` in Adwaita row titles using Pango markup.
- **Fonts & icons:** Use the bundled open-source `DejaVuSans.ttf` (`DejaVu Sans`) in the tray renderer and GTK/Adwaita symbolic icons rather than proprietary `sf_pro.otf` or Apple private-use SF Symbols glyphs.
- **Async boundary:** Do not spawn a new OS thread + `tokio::runtime::Runtime::new()` per UI action. Dispatch async Bluetooth writes from UI handlers onto the shared Tokio runtime handle and report failures via logging/UI feedback.
- **No panics in UI/event paths:** Avoid `.unwrap()` / `.expect()` when reading locks, maps, or sending Bluetooth commands from UI handlers. Handle missing devices/managers gracefully.
- **Settings & disk I/O:** Use the typed `AppSettings` struct in `crates/librepods-core/src/settings.rs` (XDG config `~/.config/librepods/app_settings.json`, with legacy migration from `$XDG_DATA_HOME/librepods/app_settings.json`), `load_devices_map()` / `save_devices_map()` for `devices.json`, and `crates/librepods-core/src/autostart.rs` (`$XDG_CONFIG_HOME/autostart/me.kavishdevar.librepods.desktop` with `--start-minimized` and `$APPIMAGE` support). Cache `devices.json` in UI state rather than reading from disk inside render paths or `MyTray::icon_pixmap()`.
- **Tray shutdown:** Emit `BluetoothUIMessage::Quit` from the tray menu so the GTK application shuts down cleanly, rather than calling `std::process::exit(0)` directly.
- **Tests:** Keep state parsing, control-command encoding/decoding, autostart desktop generation, and settings round-trip logic pure and unit-tested (`#[cfg(test)] mod tests`).

## Verified AirPods Control Command Byte Values

Reference `android/app/src/main/java/me/kavishdevar/librepods/` alongside `docs/control_commands.md` before changing packet formats:

- `ListeningMode` (`0x0D`): `0x01` Off, `0x02` Noise Cancellation, `0x03` Transparency, `0x04` Adaptive.
- `AllowOffOption` (`0x34`): `0x01` enabled, `0x02` disabled.
- `ConversationDetectConfig` (`0x28`): `0x01` enabled, `0x02` disabled.
- `AdaptiveVolumeConfig` (`0x26`): `0x01` enabled, `0x02` disabled.
- `AutoAncStrength` (`0x2E`): single byte `0..=100` (note: Android slider displays `100 - value` so higher = more noise cancellation; raw byte `0` passes max noise, `100` filters more).
- `OneBudAncMode` (`0x1B`): `0x01` enabled, `0x02` disabled.
- `VolumeSwipeMode` (`0x25`): `0x01` enabled, `0x02` disabled.
- `VolumeSwipeInterval` (`0x23`): `0x01` Default, `0x02` Longer, `0x03` Longest *(verified from Android `AccessibilitySettingsScreen.kt`; differs from `0/1/2` in `docs/control_commands.md`)*.
- `DoubleClickInterval` (`0x17`): `0x00` Default, `0x01` Slower, `0x02` Slowest.
- `ClickHoldInterval` (`0x18`): `0x00` Default, `0x01` Slower, `0x02` Slowest.
- `ClickHoldMode` (`0x16`): `[right_bud, left_bud]`, `0x01` Noise Control, `0x05` Digital Assistant/Siri.
- `ListeningModeConfigs` (`0x1A`): bitmask — `0x01` Off, `0x02` ANC, `0x04` Transparency, `0x08` Adaptive. Keep at least 2 modes enabled.
- `ChimeVolume` (`0x1F`): `[level (0..=100), 0x50]`.
- `MicMode` (`0x01`): `0x00` Automatic, `0x01` Always Right, `0x02` Always Left.
- `CallManagementConfig` (`0x24`): `[0x00, 0x03]` (Mute: single press, Hang Up: double press) or `[0x00, 0x02]` (flipped).
- `EarDetectionConfig` (`0x0A`): `0x01` enabled, `0x02` disabled.
- `AutomaticConnectionConfig` (`0x20`): `0x01` enabled, `0x02` disabled.
- `SleepDetectionConfig` (`0x35`): `0x01` enabled, `0x02` disabled.
- `InCaseToneConfig` (`0x31`): `0x01` enabled, `0x02` disabled.
- `HearingAid` (`0x2C`): `[enrolled, enabled]` (`0x01` yes/enabled, `0x02` no/disabled). Preserve the `enrolled` byte when toggling `enabled`.
- `HearingAssistConfig` (`0x33`): `0x01` enabled, `0x02` disabled.

Note: Several features (Hearing Aid, Transparency Customization, Loud Sound Reduction) require BlueZ `DeviceID = bluetooth:004C:0000:0000` in `/etc/bluetooth/main.conf` to unlock on hardware.

## Verification Checklist

Before finishing any change to `linux-rust/`:
1. Run `cargo check --workspace --manifest-path linux-rust/Cargo.toml`
2. Run `cargo test --workspace --manifest-path linux-rust/Cargo.toml`
3. Run `cargo clippy --workspace --all-targets --manifest-path linux-rust/Cargo.toml` (fix any new warnings you introduce)
4. Report any checks you could not run (e.g., live Bluetooth hardware testing).
