extension ExactSceneTransform {
  // AppKit cannot mirror a view.
  var factors: CGPoint {
    let mirrored = scale * scale_y < 0
    return CGPoint(
      x: CGFloat(mirrored ? abs(scale) : scale), y: CGFloat(mirrored ? abs(scale_y) : scale_y))
  }
}
