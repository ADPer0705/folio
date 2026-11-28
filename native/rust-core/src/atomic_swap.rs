//! Crash-safe Atomic Swap Protocol for background file mutations.
//!
//! Guarantees write-to-tmp -> verify round-trip -> fsync -> atomic rename -> unlink source.
//! If interrupted or verification fails, the original file remains completely intact.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::Path;

pub fn atomic_replace_with_verification<F>(
    source: &Path,
    target: &Path,
    transformed_bytes: &[u8],
    verify_roundtrip: F,
) -> io::Result<()>
where
    F: FnOnce(&[u8], &[u8]) -> bool,
{
    let original_bytes = fs::read(source)?;
    let tmp_path = target.with_extension("localfiles.tmp");

    {
        let mut tmp_file = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(&tmp_path)?;
        tmp_file.write_all(transformed_bytes)?;
        tmp_file.sync_all()?;
    }

    let written = fs::read(&tmp_path)?;
    if !verify_roundtrip(&original_bytes, &written) {
        let _ = fs::remove_file(&tmp_path);
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Round-trip verification failed; aborted without touching source",
        ));
    }

    fs::rename(&tmp_path, target)?;
    if target != source && source.exists() {
        fs::remove_file(source)?;
    }

    if let Some(parent) = target.parent() {
        if let Ok(dir_handle) = File::open(parent) {
            let _ = dir_handle.sync_all();
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn failed_verification_preserves_source_and_cleans_tmp() {
        let dir = std::env::temp_dir().join("localfiles_atomic_swap_test");
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let src = dir.join("photo.jpg");
        let dst = dir.join("photo.jxl");
        fs::write(&src, b"ORIGINAL_JPEG_BYTES").unwrap();

        let err = atomic_replace_with_verification(&src, &dst, b"BAD_PAYLOAD", |_, _| false);
        assert!(err.is_err());
        assert_eq!(fs::read(&src).unwrap(), b"ORIGINAL_JPEG_BYTES");
        assert!(!dst.exists());
        assert!(!dst.with_extension("localfiles.tmp").exists());

        atomic_replace_with_verification(&src, &dst, b"GOOD_JXL", |orig, written| {
            orig == b"ORIGINAL_JPEG_BYTES" && written == b"GOOD_JXL"
        })
        .unwrap();
        assert!(!src.exists());
        assert_eq!(fs::read(&dst).unwrap(), b"GOOD_JXL");

        let _ = fs::remove_dir_all(&dir);
    }
}
