@preconcurrency import AVFoundation
import ExactAppModules

import struct ExactModules.CallContext

#if os(macOS)
  import AppKit
  private typealias Photo = NSImage
  private typealias Application = NSApplication
#else
  import UIKit
  private typealias Photo = UIImage
  private typealias Application = UIApplication
#endif

final class CameraModule: ExactModule {
  override class var views: [String: ExactNativeFactory] {
    [Feed.tag: Feed.factory { _, events in Feed(events: events) }]
  }

  func requestCamera(
    context call: CallContext, args: LocalCamera_RequestCameraArgs
  ) async throws -> Bool {
    try await context.request(.camera, for: call)
  }
}

private final class Surface: ExactNativeView {
  let preview = AVCaptureVideoPreviewLayer()
  #if os(macOS)
    let photo = NSImageView()
    let angle: CGFloat = 0

    override func layout() {
      super.layout()
      layoutPreview()
    }
  #else
    let photo = UIImageView()
    var angle: CGFloat {
      switch window?.windowScene?.interfaceOrientation {
      case .landscapeLeft: 180
      case .landscapeRight: 0
      case .portraitUpsideDown: 270
      default: 90
      }
    }

    override func layoutSubviews() {
      super.layoutSubviews()
      layoutPreview()
    }
  #endif

  func layoutPreview() {
    CATransaction.begin()
    CATransaction.setDisableActions(true)
    preview.frame = bounds
    preview.connection?.align(angle)
    photo.frame = bounds
    #if os(macOS)
      photo.imageScaling = .scaleProportionallyUpOrDown
    #else
      photo.contentMode = .scaleAspectFill
      photo.clipsToBounds = true
    #endif
    CATransaction.commit()
  }
}

private final class Feed: LocalCamera_CameraPreview {
  private let queue = DispatchQueue(label: "camera.preview")
  private let surface = Surface()
  private var capture: Capture?
  private var observers: [NSObjectProtocol] = []
  private var front: Bool?
  private var live = false
  override var view: ExactNativeView { surface }

  override init(events: ExactNativeEvents) {
    super.init(events: events)
    #if os(macOS)
      surface.wantsLayer = true
      surface.layer?.addSublayer(surface.preview)
    #else
      surface.layer.addSublayer(surface.preview)
    #endif
    surface.preview.videoGravity = .resizeAspectFill
    surface.addSubview(surface.photo)
    let center = NotificationCenter.default
    center.addObserver(
      self, selector: #selector(pause), name: Application.willResignActiveNotification, object: nil)
    center.addObserver(
      self, selector: #selector(resume), name: Application.didBecomeActiveNotification, object: nil)
  }

  private var active: Bool {
    #if os(macOS)
      NSApplication.shared.isActive
    #else
      UIApplication.shared.applicationState == .active
    #endif
  }

  override func update(_ props: Props) {
    guard front != props.front else { return }
    front = props.front
    pause()
    DispatchQueue.main.async { [weak self] in self?.resume() }
  }

  @objc private func pause() {
    for observer in observers { NotificationCenter.default.removeObserver(observer) }
    observers.removeAll()
    surface.isHidden = true
    capture?.stop()
    capture = nil
    surface.preview.session = nil
    live = false
  }

  @objc private func resume() {
    guard let front, active, capture == nil else { return }
    surface.isHidden = false
    if surface.photo.image != nil { return }
    guard AVCaptureDevice.authorizationStatus(for: .video) == .authorized else {
      try? emitUnavailable("Camera unavailable")
      return
    }
    try? emitPhase("starting")
    let camera = Capture(front: front, queue: queue)
    capture = camera
    for name in [
      AVCaptureSession.wasInterruptedNotification, AVCaptureSession.runtimeErrorNotification,
    ] {
      let observer = NotificationCenter.default.addObserver(
        forName: name, object: camera.session, queue: .main
      ) {
        [weak self, weak camera] _ in
        MainActor.assumeIsolated {
          guard let self, let camera, self.capture === camera else { return }
          self.pause()
          try? self.emitUnavailable("Camera unavailable")
        }
      }
      observers.append(observer)
    }
    surface.preview.session = camera.session
    camera.start { [weak self, weak camera] ok in
      guard let self, let camera, capture === camera else { return }
      guard ok else {
        pause()
        try? emitUnavailable("Camera unavailable")
        return
      }
      surface.layoutPreview()
      live = true
      try? emitPhase("live")
    }
  }

  override func perform(_ command: Command) throws {
    switch command {
    case .shutter:
      guard let camera = capture, live else { return }
      live = false
      camera.shoot(angle: surface.angle) { [weak self, weak camera] data in
        guard let self, let camera, capture === camera else { return }
        pause()
        guard let data, let image = Photo(data: data) else {
          try? emitUnavailable("Camera unavailable")
          return
        }
        surface.photo.image = image
        surface.isHidden = false
        try? emitPhase("review")
      }
    case .retake:
      surface.photo.image = nil
      resume()
    }
  }

  override func destroy() {
    NotificationCenter.default.removeObserver(self)
    front = nil
    pause()
    surface.photo.image = nil
  }
}
