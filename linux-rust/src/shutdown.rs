//! Coordinates the end of the process between the UI (main) thread and the
//! backend's shutdown handler.

use std::sync::{Condvar, Mutex, MutexGuard};
use std::time::{Duration, Instant};
use tokio::sync::Notify;

/// How long the UI thread waits for the backend's cleanup (which limits itself
/// to 6 s) before ending the process anyway.
const CLEANUP_WAIT: Duration = Duration::from_secs(8);

#[derive(Default)]
struct State {
    /// The user, the session or systemd asked us to quit.
    asked: bool,
    cleaned_up: bool,
}

pub struct Shutdown {
    state: Mutex<State>,
    cleaned_up: Condvar,
    ui_lost: Notify,
}

pub static SHUTDOWN: Shutdown = Shutdown::new();

impl Shutdown {
    const fn new() -> Self {
        Shutdown {
            state: Mutex::new(State {
                asked: false,
                cleaned_up: false,
            }),
            cleaned_up: Condvar::new(),
            ui_lost: Notify::const_new(),
        }
    }

    fn state(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Quitting was requested (tray, SIGTERM, SIGINT); cleanup is about to start.
    pub fn asked(&self) {
        self.state().asked = true;
    }

    /// Resolves when the UI ended although nobody asked to quit.
    pub async fn ui_lost(&self) {
        self.ui_lost.notified().await;
    }

    pub fn cleanup_done(&self) {
        self.state().cleaned_up = true;
        self.cleaned_up.notify_all();
    }

    /// The UI loop ended. Wait for the cleanup and return the exit status.
    ///
    /// iced also ends its loop, without an error, when the compositor goes away.
    /// Exiting with 0 then would look like the user quitting LibrePods, and
    /// systemd would not start it again when the desktop is back.
    pub fn after_ui_ended(&self) -> i32 {
        self.after_ui_ended_within(CLEANUP_WAIT)
    }

    fn after_ui_ended_within(&self, limit: Duration) -> i32 {
        let deadline = Instant::now() + limit;
        let mut state = self.state();
        let asked = state.asked;
        if !asked {
            log::warn!("The connection to the desktop was lost; cleaning up and exiting to be restarted");
            self.ui_lost.notify_one();
        }
        // The compositor may also go away while a requested cleanup is still
        // running (logout): don't cut it off.
        while !state.cleaned_up {
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                log::warn!("Gave up waiting for the shutdown cleanup");
                break;
            }
            state = self
                .cleaned_up
                .wait_timeout(state, left)
                .unwrap_or_else(|e| e.into_inner())
                .0;
        }
        if asked { 0 } else { 1 }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicBool, Ordering};

    /// Stands in for the backend: cleans up when asked to.
    fn backend(shutdown: Arc<Shutdown>, wait_for_ui: bool) -> Arc<AtomicBool> {
        let cleaned = Arc::new(AtomicBool::new(false));
        let done = cleaned.clone();
        std::thread::spawn(move || {
            if wait_for_ui {
                let rt = tokio::runtime::Builder::new_current_thread().build().unwrap();
                rt.block_on(shutdown.ui_lost());
            }
            std::thread::sleep(Duration::from_millis(50));
            done.store(true, Ordering::SeqCst);
            shutdown.cleanup_done();
        });
        cleaned
    }

    #[test]
    fn losing_the_desktop_cleans_up_and_exits_with_an_error() {
        let shutdown = Arc::new(Shutdown::new());
        let cleaned = backend(shutdown.clone(), true);
        assert_eq!(shutdown.after_ui_ended_within(Duration::from_secs(5)), 1);
        assert!(cleaned.load(Ordering::SeqCst));
    }

    #[test]
    fn a_requested_quit_waits_for_the_cleanup_and_succeeds() {
        let shutdown = Arc::new(Shutdown::new());
        shutdown.asked();
        let cleaned = backend(shutdown.clone(), false);
        assert_eq!(shutdown.after_ui_ended_within(Duration::from_secs(5)), 0);
        assert!(cleaned.load(Ordering::SeqCst));
    }

    #[test]
    fn a_stuck_cleanup_does_not_keep_the_process_alive() {
        let shutdown = Shutdown::new();
        assert_eq!(shutdown.after_ui_ended_within(Duration::from_millis(20)), 1);
    }
}
