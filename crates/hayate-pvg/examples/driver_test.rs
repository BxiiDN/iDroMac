//! The driver test (src/driver_test.rs) on this computer's Vulkan driver: `cargo run --release --example driver_test [W H MS]`.

extern "C" fn tell(_: *mut std::ffi::c_void, line: *const std::ffi::c_char) {
    println!("{}", unsafe { std::ffi::CStr::from_ptr(line) }.to_string_lossy());
}

fn main() {
    let n: Vec<u32> = std::env::args().skip(1).filter_map(|a| a.parse().ok()).collect();
    let [w, h, ms] = n[..] else { return unsafe { pvg_vk::hv_pvg_driver_test(1280, 800, 3000, tell, std::ptr::null_mut()) } };
    unsafe { pvg_vk::hv_pvg_driver_test(w, h, ms, tell, std::ptr::null_mut()) }
}
