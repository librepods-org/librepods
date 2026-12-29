use gtk::gdk::Display;
use gtk4 as gtk;
use libadwaita as adw;
use librepods_core::settings::MyTheme;
use std::cell::RefCell;

const CATPPUCCIN_MOCHA_CSS: &str = r#"
:root {
    --window-bg-color: #1e1e2e;
    --window-fg-color: #cdd6f4;
    --view-bg-color: #1e1e2e;
    --view-fg-color: #cdd6f4;
    --headerbar-bg-color: #181825;
    --headerbar-fg-color: #cdd6f4;
    --headerbar-border-color: #313244;
    --headerbar-backdrop-color: #181825;
    --headerbar-shade-color: rgba(0, 0, 0, 0.36);
    --sidebar-bg-color: #181825;
    --sidebar-fg-color: #cdd6f4;
    --sidebar-border-color: #313244;
    --card-bg-color: #272839;
    --card-fg-color: #cdd6f4;
    --card-shade-color: rgba(0, 0, 0, 0.32);
    --dialog-bg-color: #272839;
    --dialog-fg-color: #cdd6f4;
    --popover-bg-color: #313244;
    --popover-fg-color: #cdd6f4;
    --accent-bg-color: #89b4fa;
    --accent-fg-color: #1e1e2e;
    --accent-color: #89b4fa;
    --success-bg-color: #3d4d70;
    --success-fg-color: #b4befe;
    --success-color: #89b4fa;
    --warning-bg-color: #fab387;
    --warning-fg-color: #1e1e2e;
    --warning-color: #fab387;
    --destructive-bg-color: #f38ba8;
    --destructive-fg-color: #1e1e2e;
    --destructive-color: #f38ba8;
    --border-color: rgba(108, 112, 134, 0.25);
    --shade-color: rgba(0, 0, 0, 0.36);
}

window, .background {
    background-color: #1e1e2e;
    color: #cdd6f4;
}

headerbar {
    background-color: #181825;
    color: #cdd6f4;
    border-bottom: 1px solid #313244;
}

.card, list.boxed-list {
    background-color: #272839;
    color: #cdd6f4;
    border: 1px solid #3e4054;
}

list.boxed-list > row {
    color: #cdd6f4;
    border-color: #313244;
}

viewswitcher button {
    color: #a6adc8;
}

viewswitcher button:checked {
    color: #cdd6f4;
    background-color: #313244;
}

.nav-rail {
    background-color: #181825;
    border-right: 1px solid #313244;
}

.nav-rail-fab {
    background-color: #3d4d70;
    color: #b4befe;
    border-radius: 16px;
    min-width: 48px;
    min-height: 48px;
    padding: 0;
    border: none;
}

.nav-rail-fab:hover {
    background-color: #495c85;
}

.nav-rail-item {
    background: transparent;
    border: none;
    box-shadow: none;
    padding: 4px 2px;
    border-radius: 12px;
}

.nav-rail-item .rail-pill {
    border-radius: 99px;
    min-width: 56px;
    min-height: 32px;
    color: #a6adc8;
    background: transparent;
}

.nav-rail-item:hover .rail-pill {
    background-color: rgba(137, 180, 250, 0.12);
}

.nav-rail-item.active .rail-pill {
    background-color: #3d4d70;
    color: #cdd6f4;
}

.nav-rail-item .rail-label {
    font-size: 11px;
    color: #a6adc8;
    font-weight: 500;
}

.nav-rail-item.active .rail-label {
    color: #cdd6f4;
    font-weight: 600;
}

.status-dot {
    min-width: 7px;
    min-height: 7px;
    border-radius: 99px;
    background-color: #6c7086;
}

.status-dot.connected {
    background-color: #89b4fa;
}

.hero-card {
    background-color: #272839;
    border: 1px solid #3e4054;
    border-radius: 18px;
    padding: 20px;
}

.battery-tile {
    background-color: #313244;
    border: 1px solid #45475a;
    border-radius: 12px;
    padding: 10px 14px;
    color: #cdd6f4;
}

.battery-bar trough {
    background-color: #45475a;
    min-height: 4px;
    border-radius: 99px;
}

.battery-bar progress {
    background-color: #89b4fa;
    min-height: 4px;
    border-radius: 99px;
}

.battery-bar.warning progress {
    background-color: #fab387;
}

.battery-bar.low progress {
    background-color: #f38ba8;
}

.status-pill {
    background-color: #3d4d70;
    color: #b4befe;
    border-radius: 99px;
    padding: 3px 10px;
    font-size: 12px;
    font-weight: 600;
}

.status-pill.offline {
    background-color: #45475a;
    color: #a6adc8;
}

.linked-pill {
    background-color: #313244;
    border: 1px solid #45475a;
    border-radius: 99px;
    padding: 3px;
}

.linked-pill button {
    background: transparent;
    border: none;
    box-shadow: none;
    border-radius: 99px;
    color: #a6adc8;
    font-size: 12px;
    font-weight: 600;
    padding: 6px 14px;
    min-height: 28px;
}

.linked-pill button:hover {
    background-color: #45475a;
    color: #cdd6f4;
}

.linked-pill button:checked {
    background-color: #3d4d70;
    color: #b4befe;
}

.chip-toggle {
    background: transparent;
    border: 1px solid #45475a;
    border-radius: 8px;
    color: #a6adc8;
    font-size: 12px;
    font-weight: 600;
    padding: 5px 12px;
    min-height: 28px;
}

.chip-toggle:hover {
    background-color: #313244;
    color: #cdd6f4;
}

.chip-toggle:checked {
    background-color: #3d4d70;
    border-color: #89b4fa;
    color: #b4befe;
}

.percent-badge {
    color: #89b4fa;
    font-weight: 700;
    font-size: 13px;
}

.dim-caption {
    color: #a6adc8;
    font-size: 11px;
}

.mono-value {
    font-family: monospace;
    color: #a6adc8;
    font-size: 12px;
}
"#;

const CATPPUCCIN_LATTE_CSS: &str = r#"
:root {
    --window-bg-color: #eff1f5;
    --window-fg-color: #4c4f69;
    --view-bg-color: #eff1f5;
    --view-fg-color: #4c4f69;
    --headerbar-bg-color: #e6e9ef;
    --headerbar-fg-color: #4c4f69;
    --headerbar-border-color: #ccd0da;
    --headerbar-backdrop-color: #e6e9ef;
    --headerbar-shade-color: rgba(76, 79, 105, 0.14);
    --sidebar-bg-color: #e6e9ef;
    --sidebar-fg-color: #4c4f69;
    --sidebar-border-color: #ccd0da;
    --card-bg-color: #ffffff;
    --card-fg-color: #4c4f69;
    --card-shade-color: rgba(76, 79, 105, 0.08);
    --dialog-bg-color: #ffffff;
    --dialog-fg-color: #4c4f69;
    --popover-bg-color: #ffffff;
    --popover-fg-color: #4c4f69;
    --accent-bg-color: #1e66f5;
    --accent-fg-color: #ffffff;
    --accent-color: #1e66f5;
    --success-bg-color: #dce6fd;
    --success-fg-color: #1e66f5;
    --success-color: #1e66f5;
    --warning-bg-color: #df8e1d;
    --warning-fg-color: #ffffff;
    --warning-color: #df8e1d;
    --destructive-bg-color: #d20f39;
    --destructive-fg-color: #ffffff;
    --destructive-color: #d20f39;
    --border-color: rgba(156, 160, 176, 0.35);
    --shade-color: rgba(76, 79, 105, 0.10);
}

window, .background {
    background-color: #eff1f5;
    color: #4c4f69;
}

headerbar {
    background-color: #e6e9ef;
    color: #4c4f69;
    border-bottom: 1px solid #ccd0da;
}

.card, list.boxed-list {
    background-color: #ffffff;
    color: #4c4f69;
    border: 1px solid #ccd0da;
}

list.boxed-list > row {
    color: #4c4f69;
    border-color: #e6e9ef;
}

list.boxed-list > row .subtitle {
    color: #6c6f85;
}

preferencesgroup > box > label.heading {
    color: #4c4f69;
}

preferencesgroup > box > label.dim-label {
    color: #6c6f85;
}

viewswitcher button {
    color: #6c6f85;
}

viewswitcher button:checked {
    color: #1e66f5;
    background-color: #dce6fd;
}

switch {
    background-color: #ccd0da;
    color: #4c4f69;
}

switch:checked {
    background-color: #1e66f5;
    color: #ffffff;
}

switch slider {
    background-color: #ffffff;
}

scale trough {
    background-color: #ccd0da;
}

scale highlight {
    background-color: #1e66f5;
}

.nav-rail {
    background-color: #e6e9ef;
    border-right: 1px solid #ccd0da;
}

.nav-rail-fab {
    background-color: #dce6fd;
    color: #1e66f5;
    border-radius: 16px;
    min-width: 48px;
    min-height: 48px;
    padding: 0;
    border: none;
}

.nav-rail-fab:hover {
    background-color: #c9d9fb;
}

.nav-rail-item {
    background: transparent;
    border: none;
    box-shadow: none;
    padding: 4px 2px;
    border-radius: 12px;
}

.nav-rail-item .rail-pill {
    border-radius: 99px;
    min-width: 56px;
    min-height: 32px;
    color: #6c6f85;
    background: transparent;
}

.nav-rail-item:hover .rail-pill {
    background-color: rgba(30, 102, 245, 0.10);
}

.nav-rail-item.active .rail-pill {
    background-color: #dce6fd;
    color: #1e66f5;
}

.nav-rail-item .rail-label {
    font-size: 11px;
    color: #6c6f85;
    font-weight: 500;
}

.nav-rail-item.active .rail-label {
    color: #4c4f69;
    font-weight: 600;
}

.status-dot {
    min-width: 7px;
    min-height: 7px;
    border-radius: 99px;
    background-color: #9ca0b0;
}

.status-dot.connected {
    background-color: #1e66f5;
}

.hero-card {
    background-color: #ffffff;
    border: 1px solid #ccd0da;
    border-radius: 18px;
    padding: 20px;
    color: #4c4f69;
}

.battery-tile {
    background-color: #eff1f5;
    border: 1px solid #ccd0da;
    border-radius: 12px;
    padding: 10px 14px;
    color: #4c4f69;
}

.battery-bar trough {
    background-color: #ccd0da;
    min-height: 4px;
    border-radius: 99px;
}

.battery-bar progress {
    background-color: #1e66f5;
    min-height: 4px;
    border-radius: 99px;
}

.battery-bar.warning progress {
    background-color: #df8e1d;
}

.battery-bar.low progress {
    background-color: #d20f39;
}

.status-pill {
    background-color: #dce6fd;
    color: #1e66f5;
    border-radius: 99px;
    padding: 3px 10px;
    font-size: 12px;
    font-weight: 600;
}

.status-pill.offline {
    background-color: #ccd0da;
    color: #6c6f85;
}

.linked-pill {
    background-color: #eff1f5;
    border: 1px solid #ccd0da;
    border-radius: 99px;
    padding: 3px;
}

.linked-pill button {
    background: transparent;
    border: none;
    box-shadow: none;
    border-radius: 99px;
    color: #6c6f85;
    font-size: 12px;
    font-weight: 600;
    padding: 6px 14px;
    min-height: 28px;
}

.linked-pill button:hover {
    background-color: #dce0e8;
    color: #4c4f69;
}

.linked-pill button:checked {
    background-color: #dce6fd;
    color: #1e66f5;
}

.chip-toggle {
    background: transparent;
    border: 1px solid #bcc0cc;
    border-radius: 8px;
    color: #6c6f85;
    font-size: 12px;
    font-weight: 600;
    padding: 5px 12px;
    min-height: 28px;
}

.chip-toggle:hover {
    background-color: #e6e9ef;
    color: #4c4f69;
}

.chip-toggle:checked {
    background-color: #dce6fd;
    border-color: #1e66f5;
    color: #1e66f5;
}

.percent-badge {
    color: #1e66f5;
    font-weight: 700;
    font-size: 13px;
}

.dim-caption {
    color: #6c6f85;
    font-size: 11px;
}

.mono-value {
    font-family: monospace;
    color: #6c6f85;
    font-size: 12px;
}
"#;

thread_local! {
    static ACTIVE_PROVIDER: RefCell<Option<gtk::CssProvider>> = const { RefCell::new(None) };
}

pub fn apply_theme(theme: MyTheme) {
    let style_manager = adw::StyleManager::default();
    if theme.is_dark() {
        style_manager.set_color_scheme(adw::ColorScheme::ForceDark);
    } else {
        style_manager.set_color_scheme(adw::ColorScheme::ForceLight);
    }

    let Some(display) = Display::default() else {
        return;
    };

    ACTIVE_PROVIDER.with(|slot| {
        if let Some(old) = slot.borrow_mut().take() {
            gtk::style_context_remove_provider_for_display(&display, &old);
        }
        let provider = gtk::CssProvider::new();
        let css = if theme.is_dark() {
            CATPPUCCIN_MOCHA_CSS
        } else {
            CATPPUCCIN_LATTE_CSS
        };
        provider.load_from_string(css);
        gtk::style_context_add_provider_for_display(
            &display,
            &provider,
            gtk::STYLE_PROVIDER_PRIORITY_APPLICATION,
        );
        *slot.borrow_mut() = Some(provider);
    });
}
