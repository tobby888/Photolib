// Bound active pixel work independently of the caller's thread pool.
// Units approximate working sets, not an RSS guarantee. Callers own RGB
// buffers after return. Never wait for another permit while holding one.
use std::sync::{Condvar, Mutex};

// On the M5 panel a four-unit ceiling stalled the JPEG pipeline while
// the RAW file mutex was busy. Permit four large or eight light jobs.
const CAPACITY: u32 = 8;

struct Queue {
    next: u64,
    head: u64,
    free: u32,
}

static QUEUE: Mutex<Queue> = Mutex::new(Queue {
    next: 0,
    head: 0,
    free: CAPACITY,
});
static CHANGED: Condvar = Condvar::new();

pub struct Permit(u32);
impl Drop for Permit {
    fn drop(&mut self) {
        rr_release(self.0);
    }
}

pub fn enter(units: u32) -> Permit {
    rr_acquire(units);
    Permit(units)
}

// FIFO prevents a large image from starving behind a stream of small ones.
#[no_mangle]
extern "C" fn rr_acquire(units: u32) {
    let mut q = QUEUE.lock().unwrap_or_else(|e| e.into_inner());
    let ticket = q.next;
    q.next = q.next.wrapping_add(1);
    while ticket != q.head || units > q.free {
        q = CHANGED.wait(q).unwrap_or_else(|e| e.into_inner());
    }
    q.head = q.head.wrapping_add(1);
    q.free -= units;
    CHANGED.notify_all();
}

#[no_mangle]
extern "C" fn rr_release(units: u32) {
    let mut q = QUEUE.lock().unwrap_or_else(|e| e.into_inner());
    q.free += units;
    CHANGED.notify_all();
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        sync::atomic::{AtomicU32, Ordering::SeqCst},
        thread,
    };
    #[test]
    fn mixed_weights_never_overbook_and_return_all_permits() {
        let active = AtomicU32::new(0);
        thread::scope(|scope| {
            for units in [1, 3, 2, 1, 8, 1, 2, 2] {
                let active = &active;
                scope.spawn(move || {
                    for _ in 0..50 {
                        let _guard = enter(units);
                        assert!(active.fetch_add(units, SeqCst) + units <= CAPACITY);
                        thread::yield_now();
                        active.fetch_sub(units, SeqCst);
                    }
                });
            }
        });
        assert_eq!(QUEUE.lock().unwrap().free, CAPACITY);
    }
}
