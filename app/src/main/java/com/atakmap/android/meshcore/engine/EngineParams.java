// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.engine;

/**
 * Runtime constants and timers of docs/payload-spec.md §12 (and the sections it indexes),
 * shared by all engine components so three implementers cannot drift apart. Wire-format
 * constants stay in {@link com.atakmap.android.meshcore.mctak.Mctak}; everything here is
 * behavior — TTLs, limits, jitter bounds, governor numbers.
 *
 * Where the spec gives a constant, the value here IS the spec's constant; do not tune.
 */
public final class EngineParams {

    // ---- §9 dedup ----
    public static final int SEEN_CACHE_MAX = 512;
    public static final long SEEN_CACHE_TTL_MS = 600 * 1000L;
    public static final int CONTENT_DEDUP_MAX = 512;          // chat and receipt tables, each
    public static final long CONTENT_DEDUP_TTL_MS = 600 * 1000L;

    // ---- §5.1 PLI seq window ----
    public static final int SEQ_WINDOW_HALF = 32768;          // drop if (seq − last) mod 2^16 ≥ this
    public static final int SEQ_WINDOW_RESYNC_DROPS = 3;      // consecutive drops → reset to received seq
    public static final long SEQ_WINDOW_FORGET_MS = 3600 * 1000L;

    // ---- §5.4 IDENT ----
    public static final long IDENT_PERIOD_MS = 1800 * 1000L;
    public static final int IDENT_CACHE_MAX = 256;
    public static final long IDENT_CACHE_TTL_MS = 2 * IDENT_PERIOD_MS; // since sender's last traffic
    public static final long IDENT_REPLY_MIN_SPACING_MS = 60 * 1000L;  // min between WHO-replies / recent-IDENT suppress

    // ---- §5.5 WHO ----
    public static final long WHO_PER_TARGET_MS = 120 * 1000L;
    public static final long WHO_AGGREGATE_MS = 30 * 1000L;
    public static final long WHO_BROADCAST_MS = 600 * 1000L;
    public static final int WHO_LIMITER_MAX = 128;            // per-target limiter LRU
    public static final int WHO_UNKNOWN_SENDER_MIN_DATAGRAMS = 2; // 2nd datagram (or valid IDENT) establishes a sender
    public static final long WHO_REPLY_JITTER_TARGETED_MS = 5 * 1000L;      // U(0, this)
    public static final long WHO_REPLY_JITTER_BCAST_MIN_MS = 30 * 1000L;    // U(0, max(this, PER_PEER × peers))
    public static final long WHO_REPLY_JITTER_BCAST_PER_PEER_MS = 2 * 1000L;
    public static final int WHO_REPLY_DEFER_OVERHEARD = 3;    // ≥ this many overheard IDENTs during jitter → defer
    public static final long WHO_REPLY_DEFER_MS = 120 * 1000L; // further U(0, this)

    // ---- §6.2 / §6.4 sender FSM ----
    public static final long T_ROUND_MS = 20 * 1000L;         // after last round symbol accepted by radio
    public static final int SEND_BATCH_FLOOR = 5;             // §6.4 step 4 (upper bound wins; batch of 0 legal)
    public static final double ASSUMED_LOSS_ON_SILENCE = 0.5; // §6.4 step 5
    public static final double PHAT_CLAMP_MAX = 0.9;          // §6.4 step 4 p̂ clamp
    public static final long TRANSFER_ID_REUSE_WINDOW_MS = 1800 * 1000L;
    public static final int STARVATION_ETA_MULTIPLE = 2;      // abort at 2 × displayed start ETA
    public static final long POST_ABORT_COMPLETE_WINDOW_MS = 600 * 1000L; // late COMPLETE flips UX

    // ---- §6.5 receiver feedback ----
    public static final long COMPLETE_JITTER_MS = 3 * 1000L;  // U(0, this); 1st copy overhear-suppressible
    public static final long COMPLETE_SECOND_COPY_MS = 3 * 1000L; // never suppressed
    public static final long TOMBSTONE_REANSWER_MIN_MS = 10 * 1000L;
    public static final double PROGRESS_COVERAGE_1 = 0.5;     // schedule STATUS at ⌈0.5·m*⌉ received
    public static final double PROGRESS_COVERAGE_2 = 0.9;     // and at ⌈0.9·m*⌉
    public static final long PROGRESS_JITTER_MS = 5 * 1000L;  // U(0, this), overhear-suppressed
    public static final long PROGRESS_MIN_SPACING_MS = 60 * 1000L;
    public static final int PROGRESS_MAX_PER_TRANSFER = 3;
    public static final long T_STALL_MIN_MS = 30 * 1000L;     // T_STALL = max(this, 8 × EWMA gap)
    public static final int T_STALL_GAP_MULTIPLE = 8;
    public static final double T_STALL_EWMA_ALPHA = 0.25;

    // ---- §6.7 receiver reassembly state ----
    public static final int REASSEMBLY_COMMIT_SYMBOLS = 2;    // buffers committed after 2 distinct symbols
    public static final long REASSEMBLY_IDLE_TTL_MS = 600 * 1000L;
    public static final long REASSEMBLY_ABS_CAP_MIN_MS = 1800 * 1000L; // cap = max(this, 4·R3·T_FRAG/duty)
    public static final int REASSEMBLY_ABS_CAP_R3_MULTIPLE = 4;
    public static final int REASSEMBLY_MAX_PER_SENDER = 2;
    public static final int REASSEMBLY_MAX_GLOBAL = 8;
    public static final int CRC_FAIL_PURGE_COUNT = 3;         // §6.3
    public static final int PARAM_MISMATCH_REUSE_COUNT = 3;   // §6.2
    public static final int TOMBSTONE_MAX = 64;
    public static final long TOMBSTONE_TTL_MS = 1800 * 1000L;
    public static final int DELIVERED_SET_MAX = 64;
    public static final long DELIVERED_SET_TTL_MS = 24 * 3600 * 1000L;

    // ---- §8 governor ----
    public static final int MESH_OVERHEAD_BYTES = 13;         // §8.1 GRP_DATA framing allowance
    public static final int LORA_N_PRE = 8;                   // §8.1 preamble symbols
    public static final double DUTY_EU_G3 = 0.10;             // 869.4–869.65 MHz
    public static final long EU_G3_LOW_KHZ = 869400;
    public static final long EU_G3_HIGH_KHZ = 869650;
    public static final double DUTY_EU_868 = 0.01;            // other 868–870 MHz
    public static final long EU_868_LOW_KHZ = 868000;
    public static final long EU_868_HIGH_KHZ = 870000;
    public static final double DUTY_US_915_SELF_CAP = 0.10;   // no legal limit; mesh courtesy
    public static final long US_915_LOW_KHZ = 902000;
    public static final long US_915_HIGH_KHZ = 928000;
    public static final double DUTY_DEFAULT = 0.01;
    public static final long BUCKET_CAPACITY_FACTOR_MS = 600 * 1000L; // C = clamp(600·r s, 5 s, 60 s)
    public static final long BUCKET_CAPACITY_MIN_MS = 5 * 1000L;
    public static final long BUCKET_CAPACITY_MAX_MS = 60 * 1000L;
    public static final double TRANSFER_REFILL_FLOOR = 0.20;  // §8.3 active-transfer refill share
    public static final double P4_START_MIN_BUCKET = 0.5;     // §8.3 P4 start gate

    // ---- §8.3 queues ----
    public static final int QUEUE_DEPTH_P0 = 8;
    public static final long QUEUE_LIFETIME_P0_MS = 30 * 1000L;
    public static final int QUEUE_DEPTH_P1 = 8;
    public static final long QUEUE_LIFETIME_P1_MS = 60 * 1000L;
    public static final int QUEUE_DEPTH_IDENT_WHO = 1;        // each; newer replaces queued
    public static final long QUEUE_LIFETIME_IDENT_WHO_MS = 60 * 1000L;

    // ---- §6.1 sender-side object policy ----
    public static final int COT_OBJECT_CAP_DEFAULT_BYTES = 4096;  // pref default
    public static final int OBJECT_WARN_BYTES = 8192;             // UX warns above this

    // ---- engine-local (not spec-numbered; documented decisions) ----
    /** Inflate output cap for hostile compressed objects: 8 × OBJ_MAX = 256 KiB. */
    public static final int INFLATE_MAX_BYTES = 8 * 32768;
    /**
     * §5.1 PLI window table LRU bound. The spec bounds the window only by its 3600-s idle
     * TTL; a fabricated-sender PLI flood would still grow it without a cap (§11.1 "no
     * per-sender table is unbounded"), so it gets the same 512 cap as the §9 dedup sets.
     */
    public static final int PLI_WINDOW_MAX = 512;

    private EngineParams() {
    }
}
