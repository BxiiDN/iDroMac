//! Hayate's guest memory: stage-1 walks of the guest's tables, guest RAM,
//! and guest VAs through host-MMU windows.
pub mod fxhash;
pub mod walk;
#[cfg(unix)]
pub mod window;
