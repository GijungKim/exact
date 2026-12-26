//! Use numbered frames and a clock we can advance without a window.
#[path = "../install/window-capture/queue.rs"]
mod queue;

use queue::{Next, Queue};
use std::time::{Duration, Instant};

#[test]
fn seeded_a_slow_consumer_gets_the_newest_frame_until_the_window_closes() {
    let now = Instant::now();
    let size = (1920, 1080);
    let mut queue = Queue::default();
    queue.start(size, now);
    queue.offer(1, size, now);
    assert!(matches!(queue.next(now), Next::Frame(1)));
    for n in 2..=31 {
        queue.offer(n, size, now);
    }
    assert!(matches!(queue.next(now), Next::Frame(31)));
    assert_eq!(queue.skipped, 29);

    let later = now + Duration::from_secs(1);
    assert!(matches!(queue.next(later), Next::Pause));
    assert!(matches!(queue.next(later), Next::Wait(left) if left == Duration::from_secs(1)));
    let later = later + Duration::from_secs(1);
    assert!(matches!(queue.next(later), Next::Pause));
    assert_eq!(queue.skipped, 29);
    queue.offer(32, size, later);
    queue.offer(33, (0, 0), later);
    assert!(matches!(queue.next(later), Next::Pause));
    assert_eq!(queue.skipped, 30, "going blank dropped frame 32");

    queue.offer(34, size, later);
    queue.stop("window-closed");
    queue.offer(35, size, later);
    queue.stop("stopped");
    assert_eq!(queue.ended(), Some("window-closed"));
    assert!(matches!(queue.next(later), Next::End));
}

#[test]
fn seeded_only_the_settled_window_size_replaces_the_pool() {
    let start = Instant::now();
    let at = |ms| start + Duration::from_millis(ms);
    let mut queue = Queue::default();
    queue.start((800, 600), start);
    for n in 1..=9 {
        queue.offer(n, (800 + n, 600), at(10 * n as u64));
        assert!(matches!(queue.next(at(10 * n as u64)), Next::Frame(i) if i == n));
    }
    queue.offer(10, (809, 600), at(150));
    assert!(matches!(queue.next(at(150)), Next::Frame(10)));
    assert!(matches!(queue.next(at(189)), Next::Wait(left) if left == Duration::from_millis(1)));
    assert!(matches!(queue.next(at(190)), Next::Resize((809, 600))));
    queue.offer(11, (900, 700), at(200));
    queue.offer(12, (809, 600), at(201));
    assert!(matches!(queue.next(at(301)), Next::Frame(12)));
    assert_eq!(queue.skipped, 1);
}
