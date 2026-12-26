//! A native video occupies the same box as a picture. Record it even before
//! the first picture arrives, when the decoder only knows its source.
use super::{Clip, Radii, Rect};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct VideoBox {
    pub node: u32,
    pub rect: Rect,
    pub clip: Clip,
    pub radii: Radii,
    pub alpha: u32,
    pub fit: u32,
    pub covered: bool,
}

impl VideoBox {
    pub(super) fn cover(&mut self, drawn: Rect) {
        self.covered |= !self.clip.rect.intersect(drawn).is_empty();
    }

    pub fn destination(self, (w, h): (u32, u32)) -> Rect {
        super::destination(self.rect, self.fit, w.into(), h.into())
    }
}
