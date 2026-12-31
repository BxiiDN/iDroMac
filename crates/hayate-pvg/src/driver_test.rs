//! Whether a Vulkan driver draws what macOS needs, and how fast: the app runs it in a process of its own, once per
//! driver (GpuTest.java), since a bad driver may crash or never answer. The device is made exactly as a Mac's is; the
//! same few pictures are drawn, first small and compared with what they have to be, then as frames of the Mac's size, for a
//! few seconds, as WindowServer composes them: windows over each other, a backdrop's blur, blends that read what is
//! below, and the conversion for the tablet's screen.

use metal2vulkan::metal::{BlendFactor, PixelFormat, PrimitiveType, SamplerMinMagFilter, TextureUsage};
use metal2vulkan::pipeline::{ColorAttachmentDescriptor, RenderPipelineDescriptor, StageSource};
use metal2vulkan_runtime::{
    Buffer, ClearColor, CommandBuffer, CommandBufferStatus, CommandQueue, ComputePipelineState, Device, LoadAction, Origin,
    PipelineOptions, RenderPassDescriptor, RenderPipelineState, ResourceOptions, SamplerState, Size, StoreAction,
    Texture, TextureDescriptor,
};
use std::fmt::Write;
use std::time::{Duration, Instant};

type Res<T> = Result<T, String>;

/// Longer than this for one command buffer is a GPU that hangs.
const WAIT: Duration = Duration::from_secs(8);
/// How far a channel may be from what it has to be (of 255): rounding, and half floats.
const NEAR: u8 = 2;

fn say<E: std::fmt::Display>(what: &str) -> impl FnOnce(E) -> String + '_ {
    move |e| format!("{what}: {e}")
}

fn words(v: [f32; 4]) -> [u8; 16] {
    let mut b = [0; 16];
    for (o, f) in b.chunks_exact_mut(4).zip(v) {
        o.copy_from_slice(&f.to_le_bytes());
    }
    b
}

/// A rectangle of the target from the top left, all from 0 to 1, as the vertex function takes it (y up, -1 to 1).
fn rect(x: f32, y: f32, w: f32, h: f32) -> [f32; 4] {
    [x * 2.0 - 1.0, 1.0 - y * 2.0, w * 2.0, -h * 2.0]
}

fn finish(cb: &CommandBuffer) -> Res<()> {
    cb.wait_until_completed_for(WAIT).map_err(|_| "the GPU does not answer".to_string())?;
    match cb.status() {
        CommandBufferStatus::Completed => Ok(()),
        s => Err(format!("the GPU ended {s:?}: {:?}", cb.error())),
    }
}

/// The pipelines for one format of target.
struct Pipes {
    textured: RenderPipelineState,
    over: RenderPipelineState,
    blur: RenderPipelineState,
}

struct Test {
    device: Device,
    queue: CommandQueue,
    half: Pipes,
    bytes: Pipes,
    convert: ComputePipelineState,
    nearest: SamplerState,
    linear: SamplerState,
    compile_us: u64,
}

impl Test {
    fn new(device: Device) -> Res<Test> {
        let t = Instant::now();
        let library = metal2vulkan::library::Library::from_air(include_bytes!("../kernels/driver_test.air")).map_err(say("shaders"))?;
        let library = device.new_library_with_compile_library(library);
        let quad = library.new_function_with_name("quad").map_err(say("quad"))?;
        let pipe = |name: &str, format: PixelFormat| -> Res<RenderPipelineState> {
            let f = library.new_function_with_name(name).map_err(say(name))?;
            let mut d = RenderPipelineDescriptor::new(StageSource::Function(quad.function_descriptor()));
            d.fragment = Some(StageSource::Function(f.function_descriptor()));
            let mut c = ColorAttachmentDescriptor::new(format);
            if name == "textured" {
                // Premultiplied colors over what is there, as every layer is.
                c.blending_enabled = true;
                c.destination_rgb_blend_factor = BlendFactor::OneMinusSourceAlpha;
                c.destination_alpha_blend_factor = BlendFactor::OneMinusSourceAlpha;
            }
            d.color_attachments[0] = Some(c);
            device.new_render_pipeline_state(&d, &PipelineOptions::default()).map_err(say(name))
        };
        let pipes = |f| -> Res<Pipes> { Ok(Pipes { textured: pipe("textured", f)?, over: pipe("over", f)?, blur: pipe("blur", f)? }) };
        let half = pipes(PixelFormat::RGBA16Float)?;
        let bytes = pipes(PixelFormat::BGRA8Unorm)?;
        let library = metal2vulkan::library::Library::from_air(include_bytes!("../kernels/to_rgba8.air")).map_err(say("shaders"))?;
        let f = device.new_library_with_compile_library(library).new_function_with_name("to_rgba8").map_err(say("to_rgba8"))?;
        let convert = device.new_compute_pipeline_state_with_function(&f, &PipelineOptions::default()).map_err(say("to_rgba8"))?;
        let mut s = metal2vulkan::bind::SamplerDescriptor::new();
        let nearest = device.new_sampler_state(&s).map_err(say("sampler"))?;
        s.min_filter = SamplerMinMagFilter::Linear;
        s.mag_filter = SamplerMinMagFilter::Linear;
        let linear = device.new_sampler_state(&s).map_err(say("sampler"))?;
        let queue = device.new_command_queue().map_err(say("queue"))?;
        Ok(Test { compile_us: t.elapsed().as_micros() as u64, device, queue, half, bytes, convert, nearest, linear })
    }

    fn texture(&self, format: PixelFormat, w: u64, h: u64) -> Res<Texture> {
        let mut d = TextureDescriptor::texture_2d(format, w, h, false);
        d.usage = TextureUsage::RENDER_TARGET.union(TextureUsage::SHADER_READ);
        d.resource_options = ResourceOptions::private();
        self.device.new_texture(&d).map_err(say("texture"))
    }

    /// A BGRA texture with these pixels, by way of a blit, as macOS's windows come.
    fn picture(&self, w: u64, h: u64, pixel: impl Fn(u64, u64) -> [u8; 4]) -> Res<(Texture, Buffer)> {
        let t = self.texture(PixelFormat::BGRA8Unorm, w, h)?;
        let bytes: Vec<u8> = (0..w * h).flat_map(|i| pixel(i % w, i / w)).collect();
        let b = self.device.new_buffer_with_bytes(&bytes, ResourceOptions::shared()).map_err(say("buffer"))?;
        let cb = self.commands()?;
        self.upload(&cb, &b, &t, w, h)?;
        cb.commit().map_err(say("commit"))?;
        finish(&cb)?;
        Ok((t, b))
    }

    fn commands(&self) -> Res<CommandBuffer> {
        self.queue.command_buffer().map_err(say("command buffer"))
    }

    fn upload(&self, cb: &CommandBuffer, b: &Buffer, t: &Texture, w: u64, h: u64) -> Res<()> {
        let mut e = cb.blit_command_encoder().map_err(say("blit"))?;
        e.copy_from_buffer_to_texture(b, 0, w * 4, w * h * 4, Size::new(w, h, 1), t, 0, 0, Origin::new(0, 0, 0), metal2vulkan_runtime::BlitOption::None)
            .map_err(say("blit"))?;
        e.end_encoding().map_err(say("blit"))
    }

    /// A pass into `target`, from `clear` or what is there: each draw a pipeline, a rectangle, a color, and what it samples.
    fn pass(&self, cb: &CommandBuffer, target: &Texture, clear: Option<[f64; 4]>, draws: &[Draw]) -> Res<()> {
        let mut d = RenderPassDescriptor::new();
        let c = &mut d.color_attachments[0];
        c.texture = Some(target.clone());
        c.store_action = StoreAction::Store;
        c.load_action = if clear.is_some() { LoadAction::Clear } else { LoadAction::Load };
        let [r, g, b, a] = clear.unwrap_or_default();
        c.clear_color = ClearColor::new(r, g, b, a);
        let go = || -> Result<(), metal2vulkan_runtime::Error> {
            let mut e = cb.render_command_encoder(&d)?;
            for d in draws {
                e.set_render_pipeline_state(d.pipe)?;
                e.set_vertex_bytes(&words(d.rect), 0)?;
                e.set_fragment_bytes(&words(d.color), 0)?;
                if let Some((t, s)) = d.from {
                    e.set_fragment_texture(Some(t), 0)?;
                    e.set_fragment_sampler_state(Some(s), 0)?;
                }
                e.draw_primitives(PrimitiveType::TriangleStrip, 0, 4, 1, 0)?;
            }
            e.end_encoding()
        };
        go().map_err(say("drawing"))
    }

    fn converted(&self, cb: &CommandBuffer, t: &Texture, out: &Buffer, w: u64, h: u64) -> Res<()> {
        let go = || -> Result<(), metal2vulkan_runtime::Error> {
            let mut e = cb.compute_command_encoder()?;
            e.set_compute_pipeline_state(&self.convert)?;
            e.set_texture(Some(t), 0)?;
            e.set_buffer(Some(out), 0, 0)?;
            e.dispatch_threads(Size::new(w, h, 1), Size::new(16, 16, 1))?;
            e.end_encoding()
        };
        go().map_err(say("conversion"))
    }

    /// The known picture into both formats: how many of its pixels are not what they have to be.
    fn wrong(&self) -> Res<usize> {
        const N: u64 = 64;
        // Four colors, one per quarter (BGRA).
        let quarters = [[0u8, 0, 255, 255], [0, 255, 0, 255], [255, 0, 0, 255], [64, 128, 192, 255]];
        let (four, _keep) = self.picture(8, 8, |x, y| quarters[(x / 4 + y / 4 * 2) as usize])?;
        let glass = [0.25, 0.0, 0.25, 0.5f32]; // premultiplied
        let clear = [0.25f64, 0.5, 0.75, 1.0];
        let mut wrong = 0;
        for (format, p) in [(PixelFormat::RGBA16Float, &self.half), (PixelFormat::BGRA8Unorm, &self.bytes)] {
            let t = self.texture(format, N, N)?;
            let blurred = self.texture(format, N, N)?;
            let outs = [N * N * 4; 2].map(|n| self.device.new_buffer(n, ResourceOptions::shared()));
            let [a, b] = outs;
            let (a, b) = (a.map_err(say("buffer"))?, b.map_err(say("buffer"))?);
            let cb = self.commands()?;
            let white = [1.0f32; 4];
            self.pass(&cb, &t, Some(clear), &[
                Draw { pipe: &p.textured, rect: rect(0.0, 0.0, 0.5, 1.0), color: white, from: Some((&four, &self.nearest)) },
                Draw { pipe: &p.textured, rect: rect(0.0, 0.0, 1.0, 0.25), color: [0.5; 4], from: Some((&four, &self.nearest)) },
                Draw { pipe: &p.over, rect: rect(0.5, 0.5, 0.5, 0.5), color: glass, from: None },
                Draw { pipe: &p.over, rect: rect(0.5, 0.75, 0.5, 0.25), color: glass, from: None },
            ])?;
            // Its own colors, nine times the same one: the blur of a line across which nothing changes.
            self.pass(&cb, &blurred, Some([0.0; 4]), &[
                Draw { pipe: &p.blur, rect: rect(0.0, 0.0, 1.0, 1.0), color: [0.0; 4], from: Some((&t, &self.linear)) },
            ])?;
            self.converted(&cb, &t, &a, N, N)?;
            self.converted(&cb, &blurred, &b, N, N)?;
            cb.commit().map_err(say("commit"))?;
            finish(&cb)?;
            for out in [&a, &b] {
                let got = bytes(out)?;
                for (i, px) in got.chunks_exact(4).enumerate() {
                    let (x, y) = (i as u64 % N, i as u64 / N);
                    let bgra = |q: [u8; 4]| [q[2], q[1], q[0]].map(|v| v as f64 / 255.0);
                    let mut c = [clear[0], clear[1], clear[2]];
                    if x < N / 2 {
                        c = bgra(quarters[(x * 2 / (N / 2) + y * 2 / N * 2) as usize]);
                    }
                    if y < N / 4 {
                        let q = bgra(quarters[(x * 2 / N + y * 8 / N * 2) as usize]);
                        c = std::array::from_fn(|k| q[k] * 0.5 + c[k] * 0.5);
                    }
                    if x >= N / 2 {
                        for _ in 0..(y >= N / 2) as u32 + (y >= N * 3 / 4) as u32 {
                            c = std::array::from_fn(|k| glass[k] as f64 + c[k] * 0.5);
                        }
                    }
                    let ok = (0..3).all(|k| ((c[k] * 255.0).round() as i32 - px[k] as i32).abs() <= NEAR as i32) && px[3] == 255;
                    wrong += !ok as usize;
                }
            }
        }
        Ok(wrong)
    }
}

struct Draw<'a> {
    pipe: &'a RenderPipelineState,
    rect: [f32; 4],
    color: [f32; 4],
    from: Option<(&'a Texture, &'a SamplerState)>,
}

/// A shared buffer's bytes, once no command writes it.
fn bytes(b: &Buffer) -> Res<&[u8]> {
    let p = b.contents().ok_or("the buffer has no memory")?;
    Ok(unsafe { std::slice::from_raw_parts(p.as_ptr(), b.length() as usize) })
}

/// What this process has used of the CPUs so far, the driver's own threads too.
fn cpu() -> Duration {
    let mut t = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    unsafe { libc::clock_gettime(libc::CLOCK_PROCESS_CPUTIME_ID, &mut t) };
    Duration::new(t.tv_sec as u64, t.tv_nsec as u32)
}

/// A desktop, over and over: what a frame took (sorted, microseconds), the CPU time of one, and how many of the pixels
/// were others in the last frame than in the first, of the same commands.
fn frames(t: &Test, w: u64, h: u64, time: Duration) -> Res<(Vec<u64>, u64, usize)> {
    let (wall, _a) = t.picture(1024, 640, |x, y| [(x / 4) as u8, (y / 3) as u8, 160, 255])?;
    let (window, upload) = t.picture(800, 600, |x, y| if (x / 9 + y / 14) % 5 == 0 { [40, 40, 40, 255] } else { [240, 240, 244, 255] })?;
    let (icon, _b) = t.picture(128, 128, |x, y| {
        let a = if (x as i64 - 64).pow(2) + (y as i64 - 64).pow(2) < 3600 { 255 } else { 0u8 };
        [a, a / 2, a / 4, a]
    })?;
    let screen = t.texture(PixelFormat::RGBA16Float, w, h)?;
    let (small_w, small_h) = ((w / 4).max(1), (h / 4).max(1));
    let small = [t.texture(PixelFormat::RGBA16Float, small_w, small_h)?, t.texture(PixelFormat::RGBA16Float, small_w, small_h)?];
    let out = t.device.new_buffer(w * h * 4, ResourceOptions::shared()).map_err(say("buffer"))?;
    let p = &t.half;
    let white = [1.0f32; 4];
    let mut layers = vec![Draw { pipe: &p.textured, rect: rect(0.0, 0.0, 1.0, 1.0), color: white, from: Some((&wall, &t.linear)) }];
    for i in 0..5 {
        let at = 0.05 + i as f32 * 0.07;
        layers.push(Draw { pipe: &p.over, rect: rect(at - 0.01, at - 0.01, 0.52, 0.57), color: [0.0, 0.0, 0.0, 0.25], from: None });
        layers.push(Draw { pipe: &p.textured, rect: rect(at, at, 0.5, 0.55), color: white, from: Some((&window, &t.linear)) });
    }
    // The menu bar and the Dock: the blurred picture below them, glass, then icons and words.
    let mut glass = Vec::new();
    for bar in [rect(0.0, 0.0, 1.0, 0.04), rect(0.2, 0.86, 0.6, 0.12)] {
        glass.push(Draw { pipe: &p.textured, rect: bar, color: white, from: Some((&small[1], &t.linear)) });
        glass.push(Draw { pipe: &p.over, rect: bar, color: [0.3, 0.3, 0.3, 0.4], from: None });
    }
    for i in 0..60 {
        let r = if i < 20 { rect(0.21 + i as f32 * 0.029, 0.88, 0.026, 0.08) } else { rect(0.02 + i as f32 * 0.016, 0.01, 0.012, 0.02) };
        glass.push(Draw { pipe: &p.textured, rect: r, color: white, from: Some((&icon, &t.linear)) });
    }
    let whole = rect(0.0, 0.0, 1.0, 1.0);
    let across = [1.0 / small_w as f32, 0.0, 0.0, 0.0];
    let down = [0.0, 1.0 / small_h as f32, 0.0, 0.0];
    let one = || -> Res<()> {
        let a = t.commands()?;
        t.upload(&a, &upload, &window, 800, 600)?; // a window whose program drew
        t.pass(&a, &screen, Some([0.0, 0.0, 0.0, 1.0]), &layers)?;
        a.commit().map_err(say("commit"))?;
        let b = t.commands()?;
        t.pass(&b, &small[0], Some([0.0; 4]), &[Draw { pipe: &p.blur, rect: whole, color: across, from: Some((&screen, &t.linear)) }])?;
        t.pass(&b, &small[1], Some([0.0; 4]), &[Draw { pipe: &p.blur, rect: whole, color: down, from: Some((&small[0], &t.linear)) }])?;
        t.pass(&b, &screen, None, &glass)?;
        b.commit().map_err(say("commit"))?;
        let c = t.commands()?;
        t.converted(&c, &screen, &out, w, h)?;
        c.commit().map_err(say("commit"))?;
        finish(&a)?;
        finish(&b)?;
        finish(&c)
    };
    // The first ones make what the later ones have.
    for _ in 0..4 {
        one()?;
    }
    let first = bytes(&out)?.to_vec();
    let (start, used) = (Instant::now(), cpu());
    let mut took = Vec::new();
    while took.len() < 30 || start.elapsed() < time && took.len() < 5000 {
        if start.elapsed() > time * 6 {
            break; // so slow that there is no need to know better
        }
        let s = Instant::now();
        one()?;
        took.push(s.elapsed().as_micros() as u64);
    }
    let each = (cpu() - used).as_micros() as u64 / took.len().max(1) as u64;
    let unlike = first.chunks_exact(4).zip(bytes(&out)?.chunks_exact(4)).filter(|(a, b)| (0..4).any(|k| a[k].abs_diff(b[k]) > NEAR)).count();
    took.sort_unstable();
    Ok((took, each, unlike))
}

/// The whole test, a line per fact ("name=value"); the last is `done=1`, or `error=` and what went wrong.
pub fn run(options: &metal2vulkan_runtime::DeviceOptions, w: u64, h: u64, time: Duration, tell: &mut dyn FnMut(&str)) {
    let mut go = || -> Res<()> {
        let device = Device::system_default_with(options).map_err(say("no Vulkan device"))?;
        let d = &device.properties().description;
        tell(&format!("device={}\ndriver={:?} {}\napi={}.{}", device.name(), d.driver_id, d.driver_version, d.api_version.major, d.api_version.minor));
        let handles = unsafe { device.raw() };
        let shows = unsafe { handles.instance.enumerate_device_extension_properties(handles.physical_device) }
            .is_ok_and(|l| l.iter().any(|e| e.extension_name_as_c_str() == Ok(ash::khr::swapchain::NAME)));
        tell(&format!("swapchain={}", shows as u32));
        let t = Test::new(device.clone())?;
        tell(&format!("compile_us={}", t.compile_us));
        let before = t.wrong()?;
        tell(&format!("wrong={before}"));
        if before > 0 {
            return Err(format!("{before} pixels are wrong"));
        }
        let (took, cpu, unlike) = frames(&t, w, h, time)?;
        let at = |of: usize| took[(took.len() * of / 100).min(took.len() - 1)];
        let mut s = String::new();
        let _ = write!(s, "frames={}\nmedian_us={}\np95_us={}\nworst_us={}\ncpu_us={cpu}\nunlike={unlike}", took.len(), at(50), at(95), took[took.len() - 1]);
        tell(&s);
        let after = t.wrong()?;
        tell(&format!("wrong={after}"));
        if after > 0 || unlike as u64 > w * h / 500 {
            return Err(format!("the picture changes by itself ({after}, {unlike} pixels)"));
        }
        Ok(())
    };
    match go() {
        Ok(()) => tell("done=1"),
        Err(e) => tell(&format!("error={}", e.replace('\n', " "))),
    }
}
