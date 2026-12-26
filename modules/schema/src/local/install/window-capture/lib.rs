//! Video from one window chosen by the person using the app.
use super::api;

#[cfg(windows)]
#[path = "session.rs"]
mod session;
#[cfg(windows)]
pub use session::Provider;

// A host without its own native folder also selects rust/ for streams.
#[cfg(not(windows))]
#[derive(Default)]
pub struct Provider;

#[cfg(not(windows))]
impl api::Operations for Provider {
    fn window_capture(
        &mut self,
        _: &api::Context,
        _: api::WindowCaptureArgs,
        sender: api::Sender<api::WindowCaptureState>,
    ) -> Result<(), String> {
        sender.send(api::WindowCaptureState {
            state: "ended".into(),
            reason: "unsupported".into(),
            skipped: 0.0,
        })
    }
}
