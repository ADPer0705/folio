//! Modern-JPEG container inspector to keep `.jxl` Cold Archive 100% safe.
//!
//! Detects Android Ultra HDR gain maps (`hdrgm:` / `GainMap` XMP or MPF APP2) and
//! Pixel/Samsung Motion Photo MP4 trailers (`MotionPhoto` XMP or trailing `ftyp` after EOI).

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum JpegContainerSafety {
    SafeBaselineOrStandard,
    SkipUltraHdrGainMap,
    SkipMotionPhotoTrailer,
    InvalidOrNotJpeg,
}

/// Inspects raw JPEG bytes for Ultra HDR gain maps or Motion Photo trailers.
pub fn inspect_jpeg_container(bytes: &[u8]) -> JpegContainerSafety {
    if bytes.len() < 4 || bytes[0] != 0xFF || bytes[1] != 0xD8 {
        return JpegContainerSafety::InvalidOrNotJpeg;
    }

    if contains_subslice(bytes, b"hdrgm:")
        || contains_subslice(bytes, b"GainMap")
        || contains_subslice(bytes, b"MPF\0")
    {
        return JpegContainerSafety::SkipUltraHdrGainMap;
    }

    if contains_subslice(bytes, b"MotionPhoto")
        || contains_subslice(bytes, b"GCamera:MicroVideo")
        || has_trailing_mp4_after_eoi(bytes)
    {
        return JpegContainerSafety::SkipMotionPhotoTrailer;
    }

    JpegContainerSafety::SafeBaselineOrStandard
}

fn has_trailing_mp4_after_eoi(bytes: &[u8]) -> bool {
    if let Some(eoi_pos) = find_eoi(bytes) {
        let tail = &bytes[eoi_pos..];
        if tail.len() >= 12 && contains_subslice(tail, b"ftyp") {
            return true;
        }
    }
    false
}

fn find_eoi(bytes: &[u8]) -> Option<usize> {
    bytes.windows(2).position(|w| w == [0xFF, 0xD9]).map(|p| p + 2)
}

fn contains_subslice(haystack: &[u8], needle: &[u8]) -> bool {
    if needle.is_empty() || haystack.len() < needle.len() {
        return false;
    }
    haystack.windows(needle.len()).any(|w| w == needle)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_ultra_hdr_motion_photo_and_standard_jpeg() {
        let standard = [0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0xFF, 0xD9];
        assert_eq!(inspect_jpeg_container(&standard), JpegContainerSafety::SafeBaselineOrStandard);

        let mut ultra_hdr = vec![0xFF, 0xD8, 0xFF, 0xE1];
        ultra_hdr.extend_from_slice(b"http://ns.adobe.com/hdrgm/1.0/ hdrgm:GainMapMin");
        ultra_hdr.extend_from_slice(&[0xFF, 0xD9]);
        assert_eq!(inspect_jpeg_container(&ultra_hdr), JpegContainerSafety::SkipUltraHdrGainMap);

        let mut motion = vec![0xFF, 0xD8, 0xFF, 0xD9, 0x00, 0x00, 0x00, 0x18];
        motion.extend_from_slice(b"ftypmp42isom");
        assert_eq!(inspect_jpeg_container(&motion), JpegContainerSafety::SkipMotionPhotoTrailer);
    }
}
