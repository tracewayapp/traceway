use std::os::raw::c_char;
use std::panic::catch_unwind;

// Traceway Cloud's build looks for `oxc_parser` among the symbols of a finished server, to refuse
// one that lost this library.
#[path = "scopes.rs"]
mod oxc_parser;

const OXC_OK: i32 = 0;
const OXC_ERR_BAD_ARGS: i32 = 1;
const OXC_ERR_INVALID_UTF8: i32 = 2;
const OXC_ERR_PARSE: i32 = 3;
const OXC_ERR_PANIC: i32 = 4;

/// # Safety
/// `src` points to `len` readable bytes; `out` and `out_len` can be written.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn oxc_parse_scopes(
    src: *const c_char,
    len: usize,
    out: *mut *mut u32,
    out_len: *mut usize,
) -> i32 {
    if src.is_null() || out.is_null() || out_len.is_null() {
        return OXC_ERR_BAD_ARGS;
    }
    let bytes = unsafe { std::slice::from_raw_parts(src as *const u8, len) };
    let Ok(text) = std::str::from_utf8(bytes) else {
        return OXC_ERR_INVALID_UTF8;
    };
    match catch_unwind(|| oxc_parser::scan(text)) {
        Ok(Some(scopes)) => {
            let flat: Vec<u32> = scopes
                .iter()
                .flat_map(|s| [s.start, s.end, s.name])
                .collect();
            let mut boxed = flat.into_boxed_slice();
            unsafe {
                *out = boxed.as_mut_ptr();
                *out_len = boxed.len();
            }
            std::mem::forget(boxed);
            OXC_OK
        }
        Ok(None) => OXC_ERR_PARSE,
        Err(_) => OXC_ERR_PANIC,
    }
}

/// # Safety
/// `ptr` and `len` are what `oxc_parse_scopes` gave, or `ptr` is null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn oxc_free_scopes(ptr: *mut u32, len: usize) {
    if ptr.is_null() {
        return;
    }
    unsafe {
        drop(Vec::from_raw_parts(ptr, len, len));
    }
}
