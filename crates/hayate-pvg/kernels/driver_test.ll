; pvg-vk's own shaders (not Apple's) for the driver test (src/driver_test.rs): what CoreAnimation asks of a GPU,
; small. A rectangle whose corners come from buffer 0; a texture times a tint; a blend that reads the attachment
; itself; nine samples along a line, as a backdrop's blur takes them.
source_filename = "driver_test.metal"

define <{ <4 x float>, <2 x float> }> @quad(i32 noundef %vid, ptr addrspace(2) noalias readonly %rect) {
entry:
  %xb = and i32 %vid, 1
  %yb = lshr i32 %vid, 1
  %u = uitofp i32 %xb to float
  %v = uitofp i32 %yb to float
  %r = load <4 x float>, ptr addrspace(2) %rect, align 16
  %x0 = extractelement <4 x float> %r, i64 0
  %y0 = extractelement <4 x float> %r, i64 1
  %w = extractelement <4 x float> %r, i64 2
  %h = extractelement <4 x float> %r, i64 3
  %dx = fmul float %w, %u
  %dy = fmul float %h, %v
  %x = fadd float %x0, %dx
  %y = fadd float %y0, %dy
  %p0 = insertelement <4 x float> <float 0.000000e+00, float 0.000000e+00, float 0.000000e+00, float 1.000000e+00>, float %x, i64 0
  %p1 = insertelement <4 x float> %p0, float %y, i64 1
  %t0 = insertelement <2 x float> zeroinitializer, float %u, i64 0
  %t1 = insertelement <2 x float> %t0, float %v, i64 1
  %o0 = insertvalue <{ <4 x float>, <2 x float> }> undef, <4 x float> %p1, 0
  %o1 = insertvalue <{ <4 x float>, <2 x float> }> %o0, <2 x float> %t1, 1
  ret <{ <4 x float>, <2 x float> }> %o1
}

define <4 x float> @textured(<4 x float> %pos, <2 x float> %uv, ptr addrspace(2) noalias readonly %tint, ptr addrspace(1) %t, ptr addrspace(2) %s) {
entry:
  %c = load <4 x float>, ptr addrspace(2) %tint, align 16
  %r = tail call { <4 x float>, i8 } @air.sample_texture_2d.v4f32(ptr addrspace(1) %t, ptr addrspace(2) %s, <2 x float> %uv, i1 true, <2 x i32> zeroinitializer, i1 false, float 0.0, float 0.0, i32 0)
  %v = extractvalue { <4 x float>, i8 } %r, 0
  %o = fmul <4 x float> %v, %c
  ret <4 x float> %o
}

define <4 x float> @over(<4 x float> %pos, <2 x float> %uv, <4 x float> %under, ptr addrspace(2) noalias readonly %tint) {
entry:
  %c = load <4 x float>, ptr addrspace(2) %tint, align 16
  %a = extractelement <4 x float> %c, i64 3
  %na = fsub float 1.000000e+00, %a
  %n0 = insertelement <4 x float> poison, float %na, i64 0
  %n = shufflevector <4 x float> %n0, <4 x float> poison, <4 x i32> zeroinitializer
  %u = fmul <4 x float> %under, %n
  %o = fadd <4 x float> %c, %u
  ret <4 x float> %o
}

define <4 x float> @blur(<4 x float> %pos, <2 x float> %uv, ptr addrspace(2) noalias readonly %step, ptr addrspace(1) %t, ptr addrspace(2) %s) {
entry:
  %d4 = load <4 x float>, ptr addrspace(2) %step, align 16
  %d = shufflevector <4 x float> %d4, <4 x float> poison, <2 x i32> <i32 0, i32 1>
  br label %loop
loop:
  %i = phi i32 [ -4, %entry ], [ %i1, %loop ]
  %sum = phi <4 x float> [ zeroinitializer, %entry ], [ %sum1, %loop ]
  %f = sitofp i32 %i to float
  %f0 = insertelement <2 x float> poison, float %f, i64 0
  %f1 = shufflevector <2 x float> %f0, <2 x float> poison, <2 x i32> zeroinitializer
  %off = fmul <2 x float> %d, %f1
  %at = fadd <2 x float> %uv, %off
  %r = tail call { <4 x float>, i8 } @air.sample_texture_2d.v4f32(ptr addrspace(1) %t, ptr addrspace(2) %s, <2 x float> %at, i1 true, <2 x i32> zeroinitializer, i1 true, float 0.0, float 0.0, i32 0)
  %v = extractvalue { <4 x float>, i8 } %r, 0
  %sum1 = fadd <4 x float> %sum, %v
  %i1 = add nsw i32 %i, 1
  %more = icmp slt i32 %i1, 5
  br i1 %more, label %loop, label %done
done:
  %o = fmul <4 x float> %sum1, <float 0x3FBC71C720000000, float 0x3FBC71C720000000, float 0x3FBC71C720000000, float 0x3FBC71C720000000>
  ret <4 x float> %o
}

declare { <4 x float>, i8 } @air.sample_texture_2d.v4f32(ptr addrspace(1), ptr addrspace(2), <2 x float>, i1, <2 x i32>, i1, float, float, i32)

!air.vertex = !{!0}
!air.fragment = !{!10, !20, !30}
!air.version = !{!40}
!air.language_version = !{!41}
!0 = !{ptr @quad, !1, !4}
!1 = !{!2, !3}
!2 = !{!"air.position", !"air.arg_type_name", !"float4", !"air.arg_name", !"position"}
!3 = !{!"air.vertex_output", !"generated(2uvDv2_f)", !"air.arg_type_name", !"float2", !"air.arg_name", !"uv"}
!4 = !{!5, !6}
!5 = !{i32 0, !"air.vertex_id", !"air.arg_type_name", !"uint", !"air.arg_name", !"vid"}
!6 = !{i32 1, !"air.buffer", !"air.buffer_size", i32 16, !"air.location_index", i32 0, i32 1, !"air.read", !"air.address_space", i32 2, !"air.arg_type_size", i32 16, !"air.arg_type_align_size", i32 16, !"air.arg_type_name", !"float4", !"air.arg_name", !"rect"}
!10 = !{ptr @textured, !11, !13}
!11 = !{!12}
!12 = !{!"air.render_target", i32 0, i32 0, !"air.arg_type_name", !"float4"}
!13 = !{!14, !15, !16, !17, !18}
!14 = !{i32 0, !"air.position", !"air.center", !"air.no_perspective", !"air.arg_type_name", !"float4", !"air.arg_name", !"pos"}
!15 = !{i32 1, !"air.fragment_input", !"generated(2uvDv2_f)", !"air.center", !"air.perspective", !"air.arg_type_name", !"float2", !"air.arg_name", !"uv"}
!16 = !{i32 2, !"air.buffer", !"air.buffer_size", i32 16, !"air.location_index", i32 0, i32 1, !"air.read", !"air.address_space", i32 2, !"air.arg_type_size", i32 16, !"air.arg_type_align_size", i32 16, !"air.arg_type_name", !"float4", !"air.arg_name", !"tint"}
!17 = !{i32 3, !"air.texture", !"air.location_index", i32 0, i32 1, !"air.sample", !"air.arg_type_name", !"texture2d<float, sample>", !"air.arg_name", !"t"}
!18 = !{i32 4, !"air.sampler", !"air.location_index", i32 0, i32 1, !"air.arg_type_name", !"sampler", !"air.arg_name", !"s"}
!20 = !{ptr @over, !11, !21}
!21 = !{!14, !15, !22, !23}
!22 = !{i32 2, !"air.render_target", i32 0, !"air.arg_type_name", !"float4", !"air.arg_name", !"under"}
!23 = !{i32 3, !"air.buffer", !"air.buffer_size", i32 16, !"air.location_index", i32 0, i32 1, !"air.read", !"air.address_space", i32 2, !"air.arg_type_size", i32 16, !"air.arg_type_align_size", i32 16, !"air.arg_type_name", !"float4", !"air.arg_name", !"tint"}
!30 = !{ptr @blur, !11, !13}
!40 = !{i32 2, i32 8, i32 0}
!41 = !{!"Metal", i32 4, i32 0, i32 0}
