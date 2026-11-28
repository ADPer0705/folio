//! LocalFiles native Rust algorithms core.
//!
//! Designed with zero external crate dependencies so it compiles cleanly offline
//! and links cleanly into `arm64-v8a` Android binaries with 16 KB ELF page alignment.

pub mod atomic_swap;
pub mod doc_scanner;
pub mod face_cluster;
pub mod geo;
pub mod jpeg_inspect;
pub mod media_metrics;
pub mod rrf;
pub mod vector_slab;

/// C-ABI probe returning the binary layout version of the VSLB vector slab format.
#[no_mangle]
pub extern "C" fn localfiles_vslb_format_version() -> u16 {
    vector_slab::VSLB_VERSION
}

/// C-ABI probe for 64-bit dHash computation over an 8-bit grayscale 9x8 buffer.
#[no_mangle]
pub unsafe extern "C" fn localfiles_dhash64_9x8(ptr: *const u8, len: usize) -> u64 {
    if ptr.is_null() || len < 72 {
        return 0;
    }
    let slice = unsafe { std::slice::from_raw_parts(ptr, 72) };
    media_metrics::dhash64_from_9x8(slice)
}
