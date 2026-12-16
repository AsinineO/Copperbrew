"""Stage 5 (patch 0005): when a profile-guided inlined call meets a receiver class it was not
compiled for, dispatch through the call site's inline cache instead of re-resolving the call in
the full slow path every time.

Before: the guard-miss block always called `invoke_slow`, which fills the site's `CallIc` and then
never reads it, so every later call with that class paid the full resolution (about 2 us here)
until a background Tier-2 recompile replaced the code. After: the miss block probes the same
`CallIc` (direct, PIC and megamorphic states, as `emit_invoke` does) and calls the cached compiled
target, falling back to `invoke_slow` only when the cache has no entry."""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

p = root / "ristretto_jit/src/fast/compiler/calls.rs"
s = p.read_text()

old = '''                // Cold miss fallback: dispatch via CallIc slow path (exact dynamic dispatch even if
                // a new 3rd subclass appears at runtime!).
                builder.switch_to_block(miss_block);
                let ic = emit.next_call_ic(builder, CallIc::UNRESOLVED, bci)?;
                let (raw_args, ref_args) = encode_fallback_args(builder);
                emit.shadow
                    .spill(builder, locals, &remaining_refs, &ref_args, bci)?;
                let miss_ret = emit_slow_invoke(emit, builder, bci, target, ic, &raw_args);
                builder
                    .ins()
                    .jump(inline_done_block, &[BlockArg::Value(miss_ret)]);
'''
assert old in s, "guarded miss block not found"
new = '''                // Cold miss fallback: exact dynamic dispatch through this site's own CallIc, which
                // the slow path fills on the first miss. A receiver class that arrives after
                // compilation then costs a cache probe, not a full slow-path resolution per call.
                builder.switch_to_block(miss_block);
                let ic = emit.next_call_ic(builder, CallIc::UNRESOLVED, bci)?;
                let (raw_args, ref_args) = encode_fallback_args(builder);
                emit.shadow
                    .spill(builder, locals, &remaining_refs, &ref_args, bci)?;
                let ic_hit_block = builder.create_block();
                builder.append_block_param(ic_hit_block, types::I64);
                let ic_slow_block = builder.create_block();
                builder.set_cold_block(ic_slow_block);
                emit_call_ic_probe(builder, ic, actual_tid, ic_hit_block, ic_slow_block);

                builder.switch_to_block(ic_hit_block);
                let cached_fn_ptr = builder.block_params(ic_hit_block)[0];
                let hit_ret = emit_direct_call_indirect(emit, builder, cached_fn_ptr, &raw_args)?;
                emit.emit_pending_exception_check(builder, bci);
                builder
                    .ins()
                    .jump(inline_done_block, &[BlockArg::Value(hit_ret)]);

                builder.switch_to_block(ic_slow_block);
                let miss_ret = emit_slow_invoke(emit, builder, bci, target, ic, &raw_args);
                builder
                    .ins()
                    .jump(inline_done_block, &[BlockArg::Value(miss_ret)]);
'''
s = s.replace(old, new, 1)

anchor = '''pub(super) fn emit_invoke(
    emit: &mut EmitCtx<'_>,'''
assert anchor in s
helper = '''/// Probes a virtual or interface call site's `CallIc` for a non-null receiver whose `type_id` is
/// `actual_tid`: jumps to `hit_block` with the cached compiled target, or to `miss_block` when the
/// cache holds no entry for that type. Follows the same states as the dispatch in `emit_invoke`
/// (`DIRECT_FAST`, `POLYMORPHIC_FAST`, `MEGAMORPHIC`).
fn emit_call_ic_probe(
    builder: &mut FunctionBuilder<'_>,
    ic_ptr: Value,
    actual_tid: Value,
    hit_block: Block,
    miss_block: Block,
) {
    let state = builder
        .ins()
        .atomic_load(types::I32, MemFlagsData::trusted(), ic_ptr);

    // Single devirtualized target.
    let direct_block = builder.create_block();
    let check_poly = builder.create_block();
    let is_direct = builder
        .ins()
        .icmp_imm_s(IntCC::Equal, state, i64::from(CallIc::DIRECT_FAST));
    builder
        .ins()
        .brif(is_direct, direct_block, &[], check_poly, &[]);
    builder.switch_to_block(direct_block);
    let fn_addr = builder
        .ins()
        .iadd_imm_s(ic_ptr, i64::from(CallIc::FN_PTR_OFFSET));
    let fn_ptr = builder
        .ins()
        .atomic_load(types::I64, MemFlagsData::trusted(), fn_addr);
    builder.ins().jump(hit_block, &[BlockArg::Value(fn_ptr)]);

    // A `type_id` of 0 never matches a cache entry (empty slots hold 0).
    builder.switch_to_block(check_poly);
    let poly_block = builder.create_block();
    let check_mega = builder.create_block();
    let is_poly =
        builder
            .ins()
            .icmp_imm_s(IntCC::Equal, state, i64::from(CallIc::POLYMORPHIC_FAST));
    builder
        .ins()
        .brif(is_poly, poly_block, &[], check_mega, &[]);

    // Polymorphic inline cache: up to `PIC_ENTRIES` immutable (type_id, fn) pairs.
    builder.switch_to_block(poly_block);
    let pic_ptr_addr = builder
        .ins()
        .iadd_imm_s(ic_ptr, i64::from(CallIc::PIC_PTR_OFFSET));
    let pic_ptr = builder
        .ins()
        .atomic_load(types::I64, MemFlagsData::trusted(), pic_ptr_addr);
    let pic_valid = builder.create_block();
    builder.ins().brif(pic_ptr, pic_valid, &[], miss_block, &[]);
    builder.switch_to_block(pic_valid);
    let probe_entry = builder.create_block();
    builder
        .ins()
        .brif(actual_tid, probe_entry, &[], miss_block, &[]);
    let mut cur_probe = probe_entry;
    for slot in 0..PIC_ENTRIES {
        builder.switch_to_block(cur_probe);
        let cached_tid = builder.ins().load(
            types::I32,
            MemFlagsData::trusted().with_readonly(true),
            pic_ptr,
            CallIcPic::tid_offset(slot),
        );
        let tid_match = builder.ins().icmp(IntCC::Equal, actual_tid, cached_tid);
        let hit_load_block = builder.create_block();
        let next_block = builder.create_block();
        builder
            .ins()
            .brif(tid_match, hit_load_block, &[], next_block, &[]);
        builder.switch_to_block(hit_load_block);
        let pic_fn = builder.ins().load(
            types::I64,
            MemFlagsData::trusted().with_readonly(true),
            pic_ptr,
            CallIcPic::fn_offset(slot),
        );
        builder.ins().jump(hit_block, &[BlockArg::Value(pic_fn)]);
        builder.switch_to_block(next_block);
        if slot + 1 < PIC_ENTRIES {
            let next_probe = builder.create_block();
            builder
                .ins()
                .brif(cached_tid, next_probe, &[], miss_block, &[]);
            cur_probe = next_probe;
        } else {
            builder.ins().jump(miss_block, &[]);
        }
    }

    // Megamorphic open-addressed table: two read-only probes.
    builder.switch_to_block(check_mega);
    let mega_block = builder.create_block();
    let is_mega = builder
        .ins()
        .icmp_imm_s(IntCC::Equal, state, i64::from(CallIc::MEGAMORPHIC));
    builder
        .ins()
        .brif(is_mega, mega_block, &[], miss_block, &[]);
    builder.switch_to_block(mega_block);
    let mega_ptr_addr = builder
        .ins()
        .iadd_imm_s(ic_ptr, i64::from(CallIc::MEGA_PTR_OFFSET));
    let mega_ptr = builder
        .ins()
        .atomic_load(types::I64, MemFlagsData::trusted(), mega_ptr_addr);
    let mega_valid = builder.create_block();
    builder
        .ins()
        .brif(mega_ptr, mega_valid, &[], miss_block, &[]);
    builder.switch_to_block(mega_valid);
    let mega_probe0 = builder.create_block();
    builder
        .ins()
        .brif(actual_tid, mega_probe0, &[], miss_block, &[]);
    builder.switch_to_block(mega_probe0);
    let mask32 = builder.ins().load(
        types::I32,
        MemFlagsData::trusted().with_readonly(true),
        mega_ptr,
        CallIcMega::MASK_OFFSET,
    );
    let entries_ptr = builder.ins().load(
        types::I64,
        MemFlagsData::trusted().with_readonly(true),
        mega_ptr,
        CallIcMega::ENTRIES_PTR_OFFSET,
    );
    let idx0 = builder.ins().band(actual_tid, mask32);
    let idx0_64 = builder.ins().uextend(types::I64, idx0);
    let off0 = builder.ins().ishl_imm_s(idx0_64, 4);
    let slot0 = builder.ins().iadd(entries_ptr, off0);
    let slot0_tid = builder.ins().load(
        types::I32,
        MemFlagsData::trusted().with_readonly(true),
        slot0,
        CallIcMegaEntry::TID_OFFSET,
    );
    let hit0 = builder.ins().icmp(IntCC::Equal, actual_tid, slot0_tid);
    let mega_hit0 = builder.create_block();
    let mega_miss0 = builder.create_block();
    builder.ins().brif(hit0, mega_hit0, &[], mega_miss0, &[]);
    builder.switch_to_block(mega_hit0);
    let fn0 = builder.ins().load(
        types::I64,
        MemFlagsData::trusted().with_readonly(true),
        slot0,
        CallIcMegaEntry::FN_PTR_OFFSET,
    );
    builder.ins().jump(hit_block, &[BlockArg::Value(fn0)]);
    builder.switch_to_block(mega_miss0);
    let mega_probe1 = builder.create_block();
    builder
        .ins()
        .brif(slot0_tid, mega_probe1, &[], miss_block, &[]);
    builder.switch_to_block(mega_probe1);
    let idx1_raw = builder.ins().iadd_imm_s(idx0, 1);
    let idx1 = builder.ins().band(idx1_raw, mask32);
    let idx1_64 = builder.ins().uextend(types::I64, idx1);
    let off1 = builder.ins().ishl_imm_s(idx1_64, 4);
    let slot1 = builder.ins().iadd(entries_ptr, off1);
    let slot1_tid = builder.ins().load(
        types::I32,
        MemFlagsData::trusted().with_readonly(true),
        slot1,
        CallIcMegaEntry::TID_OFFSET,
    );
    let hit1 = builder.ins().icmp(IntCC::Equal, actual_tid, slot1_tid);
    let mega_hit1 = builder.create_block();
    builder.ins().brif(hit1, mega_hit1, &[], miss_block, &[]);
    builder.switch_to_block(mega_hit1);
    let fn1 = builder.ins().load(
        types::I64,
        MemFlagsData::trusted().with_readonly(true),
        slot1,
        CallIcMegaEntry::FN_PTR_OFFSET,
    );
    builder.ins().jump(hit_block, &[BlockArg::Value(fn1)]);
}

'''
s = s.replace(anchor, helper + anchor, 1)
p.write_text(s)
print("stage 5 applied")
