# metal2vulkan in iDroMac

This folder is a modified copy of [metal2vulkan](https://github.com/steelbrain/metal2vulkan) by steelbrain and contributors: it
translates macOS's Metal shaders to Vulkan. It was taken from ushiushim0's
[`hamachi` branch](https://github.com/ushiushim0/metal2vulkan/tree/hamachi) at commit `fb3f4ca5e33980b768064fba774a78e3b453a721`. BxiiDN changed it on
26–31 December 2026: older Metal functions and intrinsics that macOS 13 uses, in `crates/metal2vulkan-air`, and a test in
`crates/metal2vulkan`. The validation and conformance crates, with 1.7 GB of recordings, are left out.

Licence, unchanged: GPL-2.0-or-later OR LGPL-3.0-or-later ([LICENSE](LICENSE)). The [README](README.md) is the original's.
