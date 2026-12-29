# LibrePods for Linux (Rust + GTK4 / libadwaita)

Native Linux desktop application for controlling Apple AirPods (and experimental Nothing earbuds support) over Bluetooth using BlueZ, L2CAP/AACP, PulseAudio/MPRIS, and a system tray indicator.

## Features

- **Battery Monitoring:** Live left, right, and charging case battery levels in both the main window and the system tray icon (ring gauge or percentage text mode).
- **Model-Aware Feature Gating:** Displays only the controls supported by the connected AirPods model (for example, AirPods 3 shows stem controls and chime volume without unsupported ANC/Adaptive controls).
- **Noise Control Modes:** Switch between Off, Transparency, Adaptive, and Noise Cancellation on supported models, plus Adaptive Audio strength and Listening Mode cycle configuration.
- **Audio & Calls:** Conversational Awareness, Personalized Volume, Volume Swipe, Mic Mode, Call Management, Ear Detection, Automatic Connection, Sleep Detection, In-Case Tone, and Hearing Aid toggles (hardware/model dependent).
- **Media Integration:** Automatic pause/resume on ear detection, A2DP profile switching, Conversational Awareness volume ducking, and stem double/triple-press track controls via MPRIS/PulseAudio.
- **Desktop Integration:** Native GTK4 + `libadwaita` navigation-rail UI with Catppuccin Mocha (Dark) and Catppuccin Latte (Light) themes, device renaming, `ksni` StatusNotifierItem tray, and **Launch at Login** via XDG autostart (`$XDG_CONFIG_HOME/autostart/me.kavishdevar.librepods.desktop`).

## Workspace Architecture

`linux-rust/` is structured as a modular Cargo workspace (`edition = "2024"`, `resolver = "3"`):

| Crate / Path | Responsibility |
| --- | --- |
| `crates/librepods-core` | Pure domain types & persistence (no GTK/BlueZ deps): `models`, `protocol_types`, `settings`, `autostart`, `crypto` |
| `crates/librepods-bluetooth` | BlueZ L2CAP/AACP (`PSM 0x1001`), ATT, device discovery, BLE proximity monitor |
| `crates/librepods-media` | MPRIS & PulseAudio media controller (ear detection, A2DP switching, CA ducking, stem track controls) |
| `crates/librepods-ui` | Native GTK4/`libadwaita` UI, Catppuccin CSS (`style.rs`), reusable widgets, `ksni` tray icon |
| `.` (`src/`) | Root `librepods` binary wiring CLI flags, BlueZ D-Bus watcher, device lifecycles, tray, and UI |

Dependency flow:

```
librepods-core
  ├── librepods-bluetooth
  │     └── librepods-media
  └── librepods-ui (also depends on librepods-bluetooth)
        └── librepods (binary)
```

## Prerequisites

Runtime & build dependencies:
- **Rust toolchain:** current stable (`edition = "2024"`)
- **GTK4** (`>= 4.14`) and **libadwaita** (`>= 1.5`; `>= 1.6` recommended for full `:root` CSS theme variables)
- **BlueZ** (running `bluetoothd`)
- **D-Bus** development library (`dbus-1`)
- **PulseAudio** client library (`libpulse`; works with PipeWire via `pipewire-pulse`)
- **pkg-config**

### Arch Linux / EndeavourOS / CachyOS

```bash
sudo pacman -S rust gtk4 libadwaita dbus libpulse bluez pkgconf
```

### Debian / Ubuntu (24.04+)

```bash
sudo apt-get install pkg-config libdbus-1-dev libpulse-dev libgtk-4-dev libadwaita-1-dev bluez
```

### Fedora

```bash
sudo dnf install pkg-config dbus-devel pulseaudio-libs-devel gtk4-devel libadwaita-devel bluez
```

## Building, Running & Testing

Run from the repository root:

```bash
# Build
cargo build --workspace --manifest-path linux-rust/Cargo.toml

# Run with debug logging
cargo run --manifest-path linux-rust/Cargo.toml -- --debug

# Verification checks
cargo fmt --all --manifest-path linux-rust/Cargo.toml -- --check
cargo clippy --workspace --all-targets --manifest-path linux-rust/Cargo.toml -- -D warnings
cargo test --workspace --manifest-path linux-rust/Cargo.toml
```

### CLI Flags

| Flag | Description |
| --- | --- |
| `-d`, `--debug` | Enable debug logging |
| `--no-tray` | Disable the system tray icon |
| `--start-minimized` | Start minimized to the tray (used by Launch at Login) |
| `--le-debug` | Enable verbose Bluetooth LE monitor debug logging |
| `-v`, `--version` | Print application version and exit |

### Configuration & Data Paths

- Settings: `$XDG_CONFIG_HOME/librepods/app_settings.json` (defaults to `~/.config/librepods/app_settings.json`, automatically migrates legacy `$XDG_DATA_HOME/librepods/app_settings.json`)
- Cached devices: `$XDG_DATA_HOME/librepods/devices.json`
- Launch at Login entry: `$XDG_CONFIG_HOME/autostart/me.kavishdevar.librepods.desktop` (uses `$APPIMAGE` when running from an AppImage)

## Packaging

### Arch Linux (`PKGBUILD`)

A ready-to-use `PKGBUILD` is provided at [`arch/PKGBUILD`](arch/PKGBUILD):

```bash
cd linux-rust/arch
makepkg -si
```

> [!NOTE]
> The `PKGBUILD` tracks the `linux/rust` branch on upstream GitHub. Edit `source=` if building from a fork or specific release tag.

### Flatpak

Manifest and AppStream metadata live in [`flatpak/`](flatpak/). It uses `org.gnome.Platform` / `org.gnome.Sdk` `48` with `org.freedesktop.Sdk.Extension.rust-stable`.

To build from a local vendored source tarball:

```bash
cd linux-rust
just tarball local
```

Then uncomment the local `path:` source in `flatpak/me.kavishdevar.librepods.yaml` (commenting out the remote `url:`/`sha256:`) and run:

```bash
flatpak-builder --user --install --force-clean build-dir flatpak/me.kavishdevar.librepods.yaml
```

> [!NOTE]
> Inside a Flatpak sandbox, **Launch at Login** cannot directly write a host `.desktop` path pointing to `/app/bin/librepods`. Configure autostart via your desktop environment or Flatpak portal settings if running as a Flatpak.

### AppImage

Requires `just`, `linuxdeploy`, `appimagetool`, and optionally `linuxdeploy-plugin-gtk.sh` for bundling GTK4/`libadwaita` schemas and modules:

```bash
cd linux-rust
just build-appimage
```

Output is written to `linux-rust/dist/LibrePods-<arch>.AppImage`.

To install directly to a prefix instead of building an AppImage:

```bash
cd linux-rust
just install PREFIX=/usr/local DESTDIR=""
```

### Nix (Flake & Classic)

From the repository root:

```bash
# Run directly
nix run

# Build package
nix build

# Enter dev shell (includes GTK4, libadwaita, BlueZ, PulseAudio, D-Bus, rust-analyzer, just)
nix develop

# Run checks (build + tests + clippy)
nix flake check
```

Classic `nix-build` and `nix-shell` are also supported via `default.nix` and `shell.nix` (`flake-compat`).

## Hardware Setup & Troubleshooting

### Unlocking Apple-Only Features (VendorID Spoofing)

Several AirPods features (Hearing Aid, Transparency Customization, Loud Sound Reduction) only unlock when the host Bluetooth adapter reports Apple's vendor ID. Add this line under `[General]` in `/etc/bluetooth/main.conf`:

```ini
DeviceID = bluetooth:004C:0000:0000
```

Then restart BlueZ and re-pair your AirPods if the info was cached:

```bash
sudo systemctl restart bluetooth
```

### Media Controls (Play / Pause / Skip) Not Working

- **PipeWire / WirePlumber (recommended):** create `~/.config/wireplumber/wireplumber.conf.d/51-bluez-avrcp.conf`:

  ```conf
  monitor.bluez.properties = {
    bluez5.dummy-avrcp-player = true
  }
  ```

  Then run `systemctl --user restart wireplumber`. Do not run `mpris-proxy` alongside WirePlumber.

- **PulseAudio:** enable `mpris-proxy`:

  ```bash
  systemctl --user enable --now mpris-proxy
  ```

### BLE Monitor `UnknownMethod` Error

If logs show `org.freedesktop.DBus.Error.UnknownMethod` on `org.bluez.AdvertisementMonitorManager1.RegisterMonitor`, BlueZ experimental features are disabled. Classic Bluetooth / AACP features (battery, ear detection, noise control, renaming, settings) still work normally.
