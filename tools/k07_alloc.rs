// Linked only in the disposable K-07B Linux Release profiling checkout.
use std::alloc::{GlobalAlloc, Layout, System};

extern "C" {
    fn k07_add(p: *mut u8, size: usize);
    fn k07_remove(p: *mut u8, size: usize);
}

struct Observed;
#[global_allocator]
static ALLOCATOR: Observed = Observed;

// SAFETY: forward the original layout unchanged. Hooks use C storage and
// never call the Rust allocator. Remove before releasing an address for reuse.
unsafe impl GlobalAlloc for Observed {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        let p = System.alloc(layout);
        k07_add(p, layout.size());
        p
    }
    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        let p = System.alloc_zeroed(layout);
        k07_add(p, layout.size());
        p
    }
    unsafe fn dealloc(&self, p: *mut u8, layout: Layout) {
        k07_remove(p, layout.size());
        System.dealloc(p, layout)
    }
    unsafe fn realloc(&self, p: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        k07_remove(p, layout.size());
        let q = System.realloc(p, layout, size);
        if q.is_null() {
            k07_add(p, layout.size());
        } else {
            k07_add(q, size);
        }
        q
    }
}
