import CoreMedia
import CoreVideo
import Metal
import OSLog

struct WindowFrame: ~Copyable {
  let captureTime: CMTime
  let pixelFormat: OSType
  let texture: any MTLTexture
  let validRect: CGRect
}

protocol WindowFrameConsumer: Sendable {
  func consume(_ frame: borrowing WindowFrame)
}

struct FrameProbe: WindowFrameConsumer {
  private let log = Logger(subsystem: "window-capture", category: "frames")

  func consume(_ frame: borrowing WindowFrame) {
    let seconds = frame.captureTime.seconds
    let width = Int(frame.validRect.width)
    let height = Int(frame.validRect.height)
    log.debug("Window frame at \(seconds)s, \(width) × \(height) pixels")
  }
}
