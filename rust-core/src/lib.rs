//! Chromoly v1.0.0 native core.
//!
//! Provides a lock-free SPSC ring protocol backed by a JVM-owned `Arena.ofShared()`
//! region and a Rayon-parallelized batched raycast kernel.

use bytemuck::{Pod, Zeroable};
use rayon::prelude::*;
use std::mem::{align_of, offset_of, size_of};
use std::ptr;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

#[cfg(not(target_endian = "little"))]
compile_error!("Chromoly binary protocol requires a little-endian target.");

// ---------------------------------------------------------------------------
// Protocol constants
// ---------------------------------------------------------------------------

pub const MAGIC: u32 = 0x434D_4C59; // "CMLY"
pub const PROTOCOL_VERSION: u16 = 1;

pub const MSG_BATCH_RAYCAST: u16 = 1;
pub const MSG_BATCH_RAYCAST_ENTITIES: u16 = 2;
pub const MSG_RESULT: u16 = 100;
pub const MSG_SHUTDOWN_ACK: u16 = 254;
pub const MSG_SHUTDOWN: u16 = 255;

/// FrameHeader.flags bit selects the deterministic 512-entity multi-AABB slab scene.
pub const FLAG_SCENE_MULTI_AABB: u32 = 1;
/// Number of deterministic 3D entity AABBs tested per ray in multi-AABB mode.
pub const AABB_SCENE_COUNT: usize = 512;

pub const STATUS_OK: u32 = 0;
pub const STATUS_INVALID_HEADER: u32 = 1;
pub const STATUS_UNKNOWN_MSG_TYPE: u32 = 2;
pub const STATUS_SLAB_OUT_OF_BOUNDS: u32 = 3;
pub const STATUS_BAD_ALIGNMENT: u32 = 4;
pub const STATUS_OUTPUT_TOO_SMALL: u32 = 5;
pub const STATUS_RESIDENT_LIMIT_EXCEEDED: u32 = 6;

pub const DEFAULT_MAX_RESIDENT_BYTES: usize = 128 * 1024 * 1024; // 128 MiB

pub const FACE_NONE: u16 = 0;
pub const FACE_UP: u16 = 1;
pub const FACE_DOWN: u16 = 2;
pub const FACE_NORTH: u16 = 3;
pub const FACE_SOUTH: u16 = 4;
pub const FACE_EAST: u16 = 5;
pub const FACE_WEST: u16 = 6;

pub const CACHE_LINE_SIZE: usize = 64;
pub const RING_HEADER_SIZE: usize = 256;
pub const RING_HEAD_OFFSET: usize = 64;
pub const RING_TAIL_OFFSET: usize = 128;

pub const HEADER_SIZE: usize = 32;
pub const SLOT_SIZE: usize = 64;
pub const RAY_INPUT_SIZE: usize = 48;
pub const RAY_HIT_SIZE: usize = 48;
pub const ENTITY_AABB_SIZE: usize = 56;

// ---------------------------------------------------------------------------
// Wire-format structs (zero implicit padding, little-endian #[repr(C)])
// ---------------------------------------------------------------------------

/// 32-byte protocol frame header placed at the start of every ring slot.
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Pod, Zeroable)]
pub struct FrameHeader {
    pub magic: u32,
    pub version: u16,
    pub msg_type: u16,
    pub flags: u32,
    pub payload_len: u32,
    pub correlation_id: u64,
    pub epoch_gen: u64,
}

/// 64-byte cache-line-sized ring slot containing a `FrameHeader` plus slab descriptors.
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Pod, Zeroable)]
pub struct RingSlot {
    pub header: FrameHeader,
    pub slab_offset: u64,
    pub item_count: u32,
    pub status: u32,
    pub out_slab_offset: u64,
    pub out_capacity: u32,
    pub reserved: u32,
}

/// Flat raycast input written by the JVM into the shared off-heap payload slab.
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Pod, Zeroable)]
pub struct RayInput {
    pub origin_x: f64,
    pub origin_y: f64,
    pub origin_z: f64,
    pub dir_x: f32,
    pub dir_y: f32,
    pub dir_z: f32,
    pub max_distance: f32,
    pub ray_id: u32,
    pub mask: u32,
}

/// Flat raycast result written by Rust into the shared off-heap payload slab.
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Pod, Zeroable)]
pub struct RayHit {
    pub hit_x: f64,
    pub hit_y: f64,
    pub hit_z: f64,
    pub distance: f32,
    pub ray_id: u32,
    pub block_x: i32,
    pub block_y: i32,
    pub block_z: i32,
    pub face: u16,
    pub hit: u8,
    pub reserved: u8,
}

/// Flat moving-entity AABB snapshot written by the JVM into the shared off-heap slab.
#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Pod, Zeroable)]
pub struct EntityAabb {
    pub min_x: f64,
    pub min_y: f64,
    pub min_z: f64,
    pub max_x: f64,
    pub max_y: f64,
    pub max_z: f64,
    pub target_id: i32,
    pub active: u8,
    pub reserved: [u8; 3],
}

// Compile-time layout assertions to guard Kotlin/Rust ABI parity.
const _: () = {
    assert!(size_of::<FrameHeader>() == HEADER_SIZE);
    assert!(align_of::<FrameHeader>() == 8);
    assert!(offset_of!(FrameHeader, magic) == 0);
    assert!(offset_of!(FrameHeader, version) == 4);
    assert!(offset_of!(FrameHeader, msg_type) == 6);
    assert!(offset_of!(FrameHeader, flags) == 8);
    assert!(offset_of!(FrameHeader, payload_len) == 12);
    assert!(offset_of!(FrameHeader, correlation_id) == 16);
    assert!(offset_of!(FrameHeader, epoch_gen) == 24);

    assert!(size_of::<RingSlot>() == SLOT_SIZE);
    assert!(align_of::<RingSlot>() == 8);
    assert!(offset_of!(RingSlot, header) == 0);
    assert!(offset_of!(RingSlot, slab_offset) == 32);
    assert!(offset_of!(RingSlot, item_count) == 40);
    assert!(offset_of!(RingSlot, status) == 44);
    assert!(offset_of!(RingSlot, out_slab_offset) == 48);
    assert!(offset_of!(RingSlot, out_capacity) == 56);
    assert!(offset_of!(RingSlot, reserved) == 60);

    assert!(size_of::<RayInput>() == RAY_INPUT_SIZE);
    assert!(align_of::<RayInput>() == 8);
    assert!(offset_of!(RayInput, origin_x) == 0);
    assert!(offset_of!(RayInput, origin_y) == 8);
    assert!(offset_of!(RayInput, origin_z) == 16);
    assert!(offset_of!(RayInput, dir_x) == 24);
    assert!(offset_of!(RayInput, dir_y) == 28);
    assert!(offset_of!(RayInput, dir_z) == 32);
    assert!(offset_of!(RayInput, max_distance) == 36);
    assert!(offset_of!(RayInput, ray_id) == 40);
    assert!(offset_of!(RayInput, mask) == 44);

    assert!(size_of::<RayHit>() == RAY_HIT_SIZE);
    assert!(align_of::<RayHit>() == 8);
    assert!(offset_of!(RayHit, hit_x) == 0);
    assert!(offset_of!(RayHit, hit_y) == 8);
    assert!(offset_of!(RayHit, hit_z) == 16);
    assert!(offset_of!(RayHit, distance) == 24);
    assert!(offset_of!(RayHit, ray_id) == 28);
    assert!(offset_of!(RayHit, block_x) == 32);
    assert!(offset_of!(RayHit, block_y) == 36);
    assert!(offset_of!(RayHit, block_z) == 40);
    assert!(offset_of!(RayHit, face) == 44);
    assert!(offset_of!(RayHit, hit) == 46);
    assert!(offset_of!(RayHit, reserved) == 47);

    assert!(size_of::<EntityAabb>() == ENTITY_AABB_SIZE);
    assert!(align_of::<EntityAabb>() == 8);
    assert!(offset_of!(EntityAabb, min_x) == 0);
    assert!(offset_of!(EntityAabb, min_y) == 8);
    assert!(offset_of!(EntityAabb, min_z) == 16);
    assert!(offset_of!(EntityAabb, max_x) == 24);
    assert!(offset_of!(EntityAabb, max_y) == 32);
    assert!(offset_of!(EntityAabb, max_z) == 40);
    assert!(offset_of!(EntityAabb, target_id) == 48);
    assert!(offset_of!(EntityAabb, active) == 52);
    assert!(offset_of!(EntityAabb, reserved) == 53);

    // Ensure head and tail occupy separate 64-byte cache lines.
    assert!(RING_HEAD_OFFSET == CACHE_LINE_SIZE);
    assert!(RING_TAIL_OFFSET == CACHE_LINE_SIZE * 2);
    assert!(RING_HEADER_SIZE == CACHE_LINE_SIZE * 4);
};

// ---------------------------------------------------------------------------
// SPSC ring view over shared off-heap memory
// ---------------------------------------------------------------------------

/// Non-owning view over an off-heap SPSC ring region with 64-byte padded head/tail.
///
/// Layout:
/// - `[0..64)`: immutable metadata (`magic`, `version`, `slot_size`, `capacity`, `mask`)
/// - `[64..128)`: producer `head: AtomicU64` (offset 64)
/// - `[128..192)`: consumer `tail: AtomicU64` (offset 128)
/// - `[192..256)`: reserved
/// - `[256..)`: `capacity` contiguous 64-byte `RingSlot`s
struct SpscRingView {
    base: *mut u8,
    capacity: u64,
    mask: u64,
}

// SAFETY: Enforced by the SPSC protocol—only one producer touches `head` and
// written slots, and only one consumer touches `tail` and consumed slots. The
// underlying `Arena.ofShared()` memory remains valid until `chromoly_join` returns 0.
unsafe impl Send for SpscRingView {}

impl SpscRingView {
    /// Validates alignment, header metadata, capacity (power of two), and backing byte length.
    ///
    /// # Safety
    /// `base` must point to at least `len` bytes of live, writable shared memory
    /// that stays alive for the lifetime of this view.
    unsafe fn from_raw(base: *mut u8, len: usize) -> Option<Self> {
        if base.is_null() || len < RING_HEADER_SIZE {
            return None;
        }
        if (base as usize) % CACHE_LINE_SIZE != 0 {
            return None;
        }

        let magic = ptr::read_unaligned(base.add(0) as *const u32);
        let version = ptr::read_unaligned(base.add(4) as *const u16);
        let slot_size = ptr::read_unaligned(base.add(6) as *const u16) as usize;
        let capacity = ptr::read_unaligned(base.add(8) as *const u32) as usize;
        let mask = ptr::read_unaligned(base.add(12) as *const u32) as usize;

        if magic != MAGIC || version != PROTOCOL_VERSION || slot_size != SLOT_SIZE {
            return None;
        }
        if capacity == 0 || !capacity.is_power_of_two() || mask != capacity - 1 {
            return None;
        }

        let required = RING_HEADER_SIZE.checked_add(capacity.checked_mul(SLOT_SIZE)?)?;
        if len < required {
            return None;
        }

        Some(Self {
            base,
            capacity: capacity as u64,
            mask: mask as u64,
        })
    }

    #[inline]
    fn head_atomic(&self) -> &AtomicU64 {
        // SAFETY: `from_raw` verified 64-byte base alignment and length >= RING_HEADER_SIZE.
        // `RING_HEAD_OFFSET` (64) is 8-byte aligned and within the header.
        unsafe { AtomicU64::from_ptr(self.base.add(RING_HEAD_OFFSET) as *mut u64) }
    }

    #[inline]
    fn tail_atomic(&self) -> &AtomicU64 {
        // SAFETY: `from_raw` verified 64-byte base alignment and length >= RING_HEADER_SIZE.
        // `RING_TAIL_OFFSET` (128) is 8-byte aligned and within the header.
        unsafe { AtomicU64::from_ptr(self.base.add(RING_TAIL_OFFSET) as *mut u64) }
    }

    #[inline]
    fn slot_ptr(&self, index: u64) -> *mut RingSlot {
        let idx = (index & self.mask) as usize;
        // SAFETY: `idx < capacity` and `from_raw` verified total byte length.
        unsafe {
            self.base
                .add(RING_HEADER_SIZE + idx * SLOT_SIZE) as *mut RingSlot
        }
    }

    /// Attempts to push a slot (producer side only). Returns `false` if the ring is full.
    #[inline]
    fn try_push(&self, slot: &RingSlot) -> bool {
        let head = self.head_atomic().load(Ordering::Relaxed);
        let tail = self.tail_atomic().load(Ordering::Acquire);
        if head.wrapping_sub(tail) >= self.capacity {
            return false;
        }
        // SAFETY: Exclusive write to slot at `head` while consumer only reads indices < `head`.
        unsafe {
            ptr::write(self.slot_ptr(head), *slot);
        }
        self.head_atomic()
            .store(head.wrapping_add(1), Ordering::Release);
        true
    }

    /// Attempts to pop a slot (consumer side only). Returns `None` if the ring is empty.
    #[inline]
    fn try_pop(&self) -> Option<RingSlot> {
        let tail = self.tail_atomic().load(Ordering::Relaxed);
        let head = self.head_atomic().load(Ordering::Acquire);
        if tail == head {
            return None;
        }
        // SAFETY: Producer has released slot at `tail` before incrementing `head`.
        let slot = unsafe { ptr::read(self.slot_ptr(tail)) };
        self.tail_atomic()
            .store(tail.wrapping_add(1), Ordering::Release);
        Some(slot)
    }

    /// Pushes a slot, yielding until space becomes available.
    fn push_blocking(&self, slot: &RingSlot) {
        let mut spins = 0u32;
        while !self.try_push(slot) {
            spins = spins.saturating_add(1);
            if spins < 64 {
                std::hint::spin_loop();
            } else {
                thread::yield_now();
            }
        }
    }
}

/// Non-owning view over the shared off-heap payload slab.
struct SlabView {
    base: *mut u8,
    len: usize,
}

// SAFETY: Each in-flight command owns disjoint input/output byte ranges in the slab.
unsafe impl Send for SlabView {}

// ---------------------------------------------------------------------------
// Rayon batch raycasting kernel
// ---------------------------------------------------------------------------

/// Executes a single ray against the deterministic v1.0.0 baseline floor voxel plane (`y < 0`).
///
/// Rays pointing downward intersect `y = 0.0` with exact hit position, distance, block
/// coordinates `(floor(x), -1, floor(z))`, and `FACE_UP`. Degenerate, upward, horizontal,
/// or out-of-range rays return a miss.
#[inline]
pub fn raycast_single(input: &RayInput) -> RayHit {
    let miss = RayHit {
        hit_x: 0.0,
        hit_y: 0.0,
        hit_z: 0.0,
        distance: 0.0,
        ray_id: input.ray_id,
        block_x: 0,
        block_y: 0,
        block_z: 0,
        face: FACE_NONE,
        hit: 0,
        reserved: 0,
    };

    if !input.max_distance.is_finite() || input.max_distance <= 0.0 {
        return miss;
    }

    let dx = input.dir_x as f64;
    let dy = input.dir_y as f64;
    let dz = input.dir_z as f64;
    let len_sq = dx * dx + dy * dy + dz * dz;
    if !len_sq.is_finite() || len_sq <= f64::EPSILON {
        return miss;
    }

    let inv_len = 1.0 / len_sq.sqrt();
    let ndx = dx * inv_len;
    let ndy = dy * inv_len;
    let ndz = dz * inv_len;

    if !input.origin_x.is_finite() || !input.origin_y.is_finite() || !input.origin_z.is_finite() {
        return miss;
    }

    // Starting inside the solid floor (y < 0.0): immediate hit at origin.
    if input.origin_y < 0.0 {
        return RayHit {
            hit_x: input.origin_x,
            hit_y: input.origin_y,
            hit_z: input.origin_z,
            distance: 0.0,
            ray_id: input.ray_id,
            block_x: input.origin_x.floor() as i32,
            block_y: input.origin_y.floor() as i32,
            block_z: input.origin_z.floor() as i32,
            face: FACE_UP,
            hit: 1,
            reserved: 0,
        };
    }

    // Ray must travel downward to intersect y = 0.0.
    if ndy >= 0.0 {
        return miss;
    }

    let t = -input.origin_y / ndy;
    if !t.is_finite() || t < 0.0 || t > input.max_distance as f64 {
        return miss;
    }

    let hx = input.origin_x + ndx * t;
    let hy = 0.0;
    let hz = input.origin_z + ndz * t;

    RayHit {
        hit_x: hx,
        hit_y: hy,
        hit_z: hz,
        distance: t as f32,
        ray_id: input.ray_id,
        block_x: hx.floor() as i32,
        block_y: -1,
        block_z: hz.floor() as i32,
        face: FACE_UP,
        hit: 1,
        reserved: 0,
    }
}

/// Processes a batch of `RayInput` values in parallel with Rayon into `output`
/// using the deterministic floor plane (`y < 0`).
pub fn raycast_batch(inputs: &[RayInput], outputs: &mut [RayHit]) {
    inputs
        .par_iter()
        .zip(outputs.par_iter_mut())
        .for_each(|(input, out)| {
            *out = raycast_single(input);
        });
}

// ---------------------------------------------------------------------------
// Deterministic 512-entity multi-AABB slab raycasting kernel
// ---------------------------------------------------------------------------

/// Axis-aligned bounding box for the deterministic static entity hitbox scene.
#[derive(Clone, Copy, Debug)]
pub struct Aabb {
    pub target_id: i32,
    pub min_x: f64,
    pub min_y: f64,
    pub min_z: f64,
    pub max_x: f64,
    pub max_y: f64,
    pub max_z: f64,
}

/// Returns the deterministic static scene of 512 entity-sized AABBs.
///
/// Every coordinate is an exact dyadic rational (multiple of 0.125) so Kotlin and Rust
/// generate bit-for-bit identical boxes without floating-point rounding drift.
pub fn static_aabb_scene() -> &'static [Aabb; AABB_SCENE_COUNT] {
    static SCENE: OnceLock<[Aabb; AABB_SCENE_COUNT]> = OnceLock::new();
    SCENE.get_or_init(|| {
        std::array::from_fn(|id| {
            let gx = (id % 32) as f64;
            let gz = (id / 32) as f64;
            let cx = (gx - 16.0) * 2.5 + 0.5;
            let cz = gz * 2.5 + 4.0;
            let base_y = ((id * 3) % 8) as f64 * 0.5;
            Aabb {
                target_id: id as i32,
                min_x: cx - 0.375,
                max_x: cx + 0.375,
                min_y: base_y,
                max_y: base_y + 1.75,
                min_z: cz - 0.375,
                max_z: cz + 0.375,
            }
        })
    })
}

/// Tests a normalized ray against a single AABB using the slab method.
/// Returns `Some((t_hit, face))` for the nearest entry intersection at `t >= 0`.
#[inline]
fn intersect_aabb_slab(
    ox: f64,
    oy: f64,
    oz: f64,
    ndx: f64,
    ndy: f64,
    ndz: f64,
    aabb: &Aabb,
    max_t: f64,
) -> Option<(f64, u16)> {
    let mut t_min = 0.0f64;
    let mut t_max = max_t;
    let mut hit_face = FACE_NONE;

    // X slab
    if ndx == 0.0 {
        if ox < aabb.min_x || ox > aabb.max_x {
            return None;
        }
    } else {
        let inv = 1.0 / ndx;
        let t1 = (aabb.min_x - ox) * inv;
        let t2 = (aabb.max_x - ox) * inv;
        let (near, far, face) = if t1 <= t2 {
            (t1, t2, FACE_WEST)
        } else {
            (t2, t1, FACE_EAST)
        };
        if near > t_min {
            t_min = near;
            hit_face = face;
        }
        if far < t_max {
            t_max = far;
        }
        if t_min > t_max {
            return None;
        }
    }

    // Y slab
    if ndy == 0.0 {
        if oy < aabb.min_y || oy > aabb.max_y {
            return None;
        }
    } else {
        let inv = 1.0 / ndy;
        let t1 = (aabb.min_y - oy) * inv;
        let t2 = (aabb.max_y - oy) * inv;
        let (near, far, face) = if t1 <= t2 {
            (t1, t2, FACE_DOWN)
        } else {
            (t2, t1, FACE_UP)
        };
        if near > t_min {
            t_min = near;
            hit_face = face;
        }
        if far < t_max {
            t_max = far;
        }
        if t_min > t_max {
            return None;
        }
    }

    // Z slab
    if ndz == 0.0 {
        if oz < aabb.min_z || oz > aabb.max_z {
            return None;
        }
    } else {
        let inv = 1.0 / ndz;
        let t1 = (aabb.min_z - oz) * inv;
        let t2 = (aabb.max_z - oz) * inv;
        let (near, far, face) = if t1 <= t2 {
            (t1, t2, FACE_NORTH)
        } else {
            (t2, t1, FACE_SOUTH)
        };
        if near > t_min {
            t_min = near;
            hit_face = face;
        }
        if far < t_max {
            t_max = far;
        }
        if t_min > t_max {
            return None;
        }
    }

    if t_max >= 0.0 && t_min >= 0.0 && t_min <= max_t {
        Some((t_min, hit_face))
    } else {
        None
    }
}

/// Tests a single ray against all 512 AABBs in [static_aabb_scene] and returns the closest hit.
/// Encodes `target_id` in `RayHit.block_x` (`-1` on miss) and hit normal in `RayHit.face`.
#[inline]
pub fn raycast_multi_aabb_single(input: &RayInput, scene: &[Aabb; AABB_SCENE_COUNT]) -> RayHit {
    let miss = RayHit {
        hit_x: 0.0,
        hit_y: 0.0,
        hit_z: 0.0,
        distance: 0.0,
        ray_id: input.ray_id,
        block_x: -1,
        block_y: 0,
        block_z: 0,
        face: FACE_NONE,
        hit: 0,
        reserved: 0,
    };

    if !input.max_distance.is_finite() || input.max_distance <= 0.0 {
        return miss;
    }
    if !input.origin_x.is_finite() || !input.origin_y.is_finite() || !input.origin_z.is_finite() {
        return miss;
    }

    let dx = input.dir_x as f64;
    let dy = input.dir_y as f64;
    let dz = input.dir_z as f64;
    let len_sq = dx * dx + dy * dy + dz * dz;
    if !len_sq.is_finite() || len_sq <= f64::EPSILON {
        return miss;
    }

    let inv_len = 1.0 / len_sq.sqrt();
    let ndx = dx * inv_len;
    let ndy = dy * inv_len;
    let ndz = dz * inv_len;

    let mut best_t = input.max_distance as f64;
    let mut best_target = -1i32;
    let mut best_face = FACE_NONE;

    for aabb in scene.iter() {
        if let Some((t, face)) = intersect_aabb_slab(
            input.origin_x,
            input.origin_y,
            input.origin_z,
            ndx,
            ndy,
            ndz,
            aabb,
            best_t,
        ) {
            if best_target == -1 || t < best_t {
                best_t = t;
                best_target = aabb.target_id;
                best_face = face;
            }
        }
    }

    if best_target < 0 {
        return miss;
    }

    RayHit {
        hit_x: input.origin_x + ndx * best_t,
        hit_y: input.origin_y + ndy * best_t,
        hit_z: input.origin_z + ndz * best_t,
        distance: best_t as f32,
        ray_id: input.ray_id,
        block_x: best_target,
        block_y: 0,
        block_z: 0,
        face: best_face,
        hit: 1,
        reserved: 0,
    }
}

/// Processes a batch of `RayInput` values in parallel with Rayon against all 512 static AABBs.
pub fn raycast_multi_aabb_batch(inputs: &[RayInput], outputs: &mut [RayHit]) {
    let scene = static_aabb_scene();
    inputs
        .par_iter()
        .zip(outputs.par_iter_mut())
        .for_each(|(input, out)| {
            *out = raycast_multi_aabb_single(input, scene);
        });
}

/// Tests a single ray against a dynamic slice of flat `EntityAabb` snapshots (skipping inactive boxes).
#[inline]
pub fn raycast_dynamic_entities_single(input: &RayInput, entities: &[EntityAabb]) -> RayHit {
    let miss = RayHit {
        hit_x: 0.0,
        hit_y: 0.0,
        hit_z: 0.0,
        distance: 0.0,
        ray_id: input.ray_id,
        block_x: -1,
        block_y: 0,
        block_z: 0,
        face: FACE_NONE,
        hit: 0,
        reserved: 0,
    };

    if !input.max_distance.is_finite() || input.max_distance <= 0.0 {
        return miss;
    }
    if !input.origin_x.is_finite() || !input.origin_y.is_finite() || !input.origin_z.is_finite() {
        return miss;
    }

    let dx = input.dir_x as f64;
    let dy = input.dir_y as f64;
    let dz = input.dir_z as f64;
    let len_sq = dx * dx + dy * dy + dz * dz;
    if !len_sq.is_finite() || len_sq <= f64::EPSILON {
        return miss;
    }

    let inv_len = 1.0 / len_sq.sqrt();
    let ndx = dx * inv_len;
    let ndy = dy * inv_len;
    let ndz = dz * inv_len;

    let mut best_t = input.max_distance as f64;
    let mut best_target = -1i32;
    let mut best_face = FACE_NONE;

    for e in entities.iter() {
        if e.active == 0 {
            continue;
        }
        let aabb = Aabb {
            target_id: e.target_id,
            min_x: e.min_x,
            min_y: e.min_y,
            min_z: e.min_z,
            max_x: e.max_x,
            max_y: e.max_y,
            max_z: e.max_z,
        };
        if let Some((t, face)) = intersect_aabb_slab(
            input.origin_x,
            input.origin_y,
            input.origin_z,
            ndx,
            ndy,
            ndz,
            &aabb,
            best_t,
        ) {
            if best_target == -1 || t < best_t {
                best_t = t;
                best_target = e.target_id;
                best_face = face;
            }
        }
    }

    if best_target < 0 {
        return miss;
    }

    RayHit {
        hit_x: input.origin_x + ndx * best_t,
        hit_y: input.origin_y + ndy * best_t,
        hit_z: input.origin_z + ndz * best_t,
        distance: best_t as f32,
        ray_id: input.ray_id,
        block_x: best_target,
        block_y: 0,
        block_z: 0,
        face: best_face,
        hit: 1,
        reserved: 0,
    }
}

/// Processes a batch of `RayInput` values in parallel with Rayon against a dynamic `EntityAabb` snapshot.
pub fn raycast_dynamic_entities_batch(
    inputs: &[RayInput],
    entities: &[EntityAabb],
    outputs: &mut [RayHit],
) {
    inputs
        .par_iter()
        .zip(outputs.par_iter_mut())
        .for_each(|(input, out)| {
            *out = raycast_dynamic_entities_single(input, entities);
        });
}

// ---------------------------------------------------------------------------
// Auto-scaled resident Rust state with configurable hard memory ceiling
// ---------------------------------------------------------------------------

/// Shared atomic counters exposing resident Rust memory usage to the JVM.
pub struct ResidentMemoryStats {
    pub used_bytes: AtomicU64,
    pub peak_bytes: AtomicU64,
    pub rejected_allocs: AtomicU64,
    pub cap_bytes: u64,
}

impl ResidentMemoryStats {
    pub fn new(cap_bytes: usize) -> Self {
        Self {
            used_bytes: AtomicU64::new(0),
            peak_bytes: AtomicU64::new(0),
            rejected_allocs: AtomicU64::new(0),
            cap_bytes: cap_bytes as u64,
        }
    }

    /// Updates accounted bytes atomically and refreshes the high-water peak.
    pub fn set_used(&self, bytes: usize) {
        let b = bytes as u64;
        self.used_bytes.store(b, Ordering::Release);
        let mut prev = self.peak_bytes.load(Ordering::Relaxed);
        while b > prev {
            match self
                .peak_bytes
                .compare_exchange_weak(prev, b, Ordering::AcqRel, Ordering::Relaxed)
            {
                Ok(_) => break,
                Err(actual) => prev = actual,
            }
        }
    }

    #[inline]
    pub fn record_rejection(&self) {
        self.rejected_allocs.fetch_add(1, Ordering::Relaxed);
    }
}

/// Dynamically grown resident Rust state (entity/rewind slots & reusable caches)
/// strictly bounded by `max_bytes`.
pub struct ResidentStatePool {
    max_bytes: usize,
    base_bytes: usize,
    /// Reusable entity AABB cache scaled dynamically up to `max_bytes`.
    pub entity_cache: Vec<EntityAabb>,
    stats: Arc<ResidentMemoryStats>,
}

impl ResidentStatePool {
    pub fn new(max_bytes: usize, stats: Arc<ResidentMemoryStats>) -> Self {
        // Account for the deterministic static 512-AABB scene once loaded.
        let base_bytes = AABB_SCENE_COUNT * size_of::<Aabb>();
        let clamped_base = base_bytes.min(max_bytes);
        stats.set_used(clamped_base);
        Self {
            max_bytes,
            base_bytes: clamped_base,
            entity_cache: Vec::new(),
            stats,
        }
    }

    #[inline]
    pub fn current_bytes(&self) -> usize {
        self.base_bytes
            .saturating_add(self.entity_cache.capacity().saturating_mul(size_of::<EntityAabb>()))
    }

    /// Copies `entities` into the reusable resident `Vec`, growing dynamically only if
    /// doing so stays within `max_bytes`. Returns `false` if the hard ceiling would be exceeded.
    pub fn stage_entities(&mut self, entities: &[EntityAabb]) -> bool {
        let needed = entities.len();
        if needed > self.entity_cache.capacity() {
            let growth_items = needed.next_power_of_two().max(needed);
            let target_bytes = match growth_items.checked_mul(size_of::<EntityAabb>()) {
                Some(b) => match self.base_bytes.checked_add(b) {
                    Some(total) => total,
                    None => {
                        self.stats.record_rejection();
                        return false;
                    }
                },
                None => {
                    self.stats.record_rejection();
                    return false;
                }
            };

            let effective_cap = if target_bytes <= self.max_bytes {
                growth_items
            } else {
                // Fall back to exact count if power-of-two rounding exceeded the ceiling.
                let exact_bytes = match needed
                    .checked_mul(size_of::<EntityAabb>())
                    .and_then(|b| self.base_bytes.checked_add(b))
                {
                    Some(total) if total <= self.max_bytes => total,
                    _ => {
                        self.stats.record_rejection();
                        return false;
                    }
                };
                let _ = exact_bytes;
                needed
            };

            let additional = effective_cap.saturating_sub(self.entity_cache.len());
            if self.entity_cache.try_reserve_exact(additional).is_err() {
                self.stats.record_rejection();
                return false;
            }
        }

        self.entity_cache.clear();
        self.entity_cache.extend_from_slice(entities);
        self.stats.set_used(self.current_bytes());
        true
    }
}

// ---------------------------------------------------------------------------
// Worker loop & runtime lifecycle
// ---------------------------------------------------------------------------

struct ExitState {
    done: Mutex<bool>,
    cond: Condvar,
}

impl ExitState {
    fn new() -> Self {
        Self {
            done: Mutex::new(false),
            cond: Condvar::new(),
        }
    }

    fn mark_done(&self) {
        if let Ok(mut guard) = self.done.lock() {
            *guard = true;
            self.cond.notify_all();
        }
    }

    fn wait_timeout(&self, timeout: Duration) -> bool {
        let deadline = Instant::now() + timeout;
        let Ok(mut guard) = self.done.lock() else {
            return false;
        };
        while !*guard {
            let now = Instant::now();
            if now >= deadline {
                return false;
            }
            let remaining = deadline - now;
            let (next, _) = match self.cond.wait_timeout(guard, remaining) {
                Ok(pair) => pair,
                Err(_) => return false,
            };
            guard = next;
        }
        true
    }
}

pub struct ChromolyRuntime {
    stop_hint: Arc<AtomicBool>,
    exit_state: Arc<ExitState>,
    resident_stats: Arc<ResidentMemoryStats>,
    worker: Option<JoinHandle<()>>,
}

fn build_result_slot(req: &RingSlot, msg_type: u16, status: u32, payload_len: u32, item_count: u32) -> RingSlot {
    RingSlot {
        header: FrameHeader {
            magic: MAGIC,
            version: PROTOCOL_VERSION,
            msg_type,
            flags: 0,
            payload_len,
            correlation_id: req.header.correlation_id,
            epoch_gen: req.header.epoch_gen,
        },
        slab_offset: req.out_slab_offset,
        item_count,
        status,
        out_slab_offset: 0,
        out_capacity: 0,
        reserved: 0,
    }
}

fn handle_batch_raycast(req: &RingSlot, slab: &SlabView) -> RingSlot {
    let count = req.item_count as usize;
    let expected_in_bytes = match count.checked_mul(RAY_INPUT_SIZE) {
        Some(v) => v,
        None => return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0),
    };
    let expected_out_bytes = match count.checked_mul(RAY_HIT_SIZE) {
        Some(v) => v,
        None => return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0),
    };

    if req.header.payload_len as usize != expected_in_bytes {
        return build_result_slot(req, MSG_RESULT, STATUS_INVALID_HEADER, 0, 0);
    }
    if (req.out_capacity as usize) < expected_out_bytes {
        return build_result_slot(req, MSG_RESULT, STATUS_OUTPUT_TOO_SMALL, 0, 0);
    }

    let in_off = req.slab_offset as usize;
    let out_off = req.out_slab_offset as usize;

    let Some(in_end) = in_off.checked_add(expected_in_bytes) else {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    };
    let Some(out_end) = out_off.checked_add(expected_out_bytes) else {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    };
    if in_end > slab.len || out_end > slab.len {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    }
    // Reject overlapping input and output slices.
    if in_off < out_end && out_off < in_end {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    }
    if (in_off % align_of::<RayInput>()) != 0 || (out_off % align_of::<RayHit>()) != 0 {
        return build_result_slot(req, MSG_RESULT, STATUS_BAD_ALIGNMENT, 0, 0);
    }

    if count == 0 {
        return build_result_slot(req, MSG_RESULT, STATUS_OK, 0, 0);
    }

    // SAFETY: Ranges are non-overlapping, bounds-checked against `slab.len`, and properly aligned.
    // The JVM producer does not mutate `in` or read `out` until `MSG_RESULT` is drained.
    let (in_bytes, out_bytes) = unsafe {
        (
            std::slice::from_raw_parts(slab.base.add(in_off), expected_in_bytes),
            std::slice::from_raw_parts_mut(slab.base.add(out_off), expected_out_bytes),
        )
    };

    let Ok(inputs) = bytemuck::try_cast_slice::<u8, RayInput>(in_bytes) else {
        return build_result_slot(req, MSG_RESULT, STATUS_BAD_ALIGNMENT, 0, 0);
    };
    let Ok(outputs) = bytemuck::try_cast_slice_mut::<u8, RayHit>(out_bytes) else {
        return build_result_slot(req, MSG_RESULT, STATUS_BAD_ALIGNMENT, 0, 0);
    };

    if (req.header.flags & FLAG_SCENE_MULTI_AABB) != 0 {
        raycast_multi_aabb_batch(inputs, outputs);
    } else {
        raycast_batch(inputs, outputs);
    }

    build_result_slot(
        req,
        MSG_RESULT,
        STATUS_OK,
        expected_out_bytes as u32,
        req.item_count,
    )
}

fn handle_batch_raycast_entities(
    req: &RingSlot,
    slab: &SlabView,
    resident: &mut ResidentStatePool,
) -> RingSlot {
    let ray_count = req.item_count as usize;
    let entity_count = req.reserved as usize;

    let Some(ray_in_bytes) = ray_count.checked_mul(RAY_INPUT_SIZE) else {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    };
    let Some(entity_bytes) = entity_count.checked_mul(ENTITY_AABB_SIZE) else {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    };
    let Some(expected_in_bytes) = ray_in_bytes.checked_add(entity_bytes) else {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    };
    let Some(expected_out_bytes) = ray_count.checked_mul(RAY_HIT_SIZE) else {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    };

    if req.header.payload_len as usize != expected_in_bytes {
        return build_result_slot(req, MSG_RESULT, STATUS_INVALID_HEADER, 0, 0);
    }
    if (req.out_capacity as usize) < expected_out_bytes {
        return build_result_slot(req, MSG_RESULT, STATUS_OUTPUT_TOO_SMALL, 0, 0);
    }

    let in_off = req.slab_offset as usize;
    let out_off = req.out_slab_offset as usize;
    let Some(in_end) = in_off.checked_add(expected_in_bytes) else {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    };
    let Some(out_end) = out_off.checked_add(expected_out_bytes) else {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    };
    if in_end > slab.len || out_end > slab.len {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    }
    if in_off < out_end && out_off < in_end {
        return build_result_slot(req, MSG_RESULT, STATUS_SLAB_OUT_OF_BOUNDS, 0, 0);
    }
    if (in_off % align_of::<RayInput>()) != 0
        || ((in_off + ray_in_bytes) % align_of::<EntityAabb>()) != 0
        || (out_off % align_of::<RayHit>()) != 0
    {
        return build_result_slot(req, MSG_RESULT, STATUS_BAD_ALIGNMENT, 0, 0);
    }

    if ray_count == 0 {
        return build_result_slot(req, MSG_RESULT, STATUS_OK, 0, 0);
    }

    // SAFETY: Ranges are non-overlapping, bounds-checked against `slab.len`, and properly aligned.
    let (ray_bytes, ent_bytes, out_bytes) = unsafe {
        (
            std::slice::from_raw_parts(slab.base.add(in_off), ray_in_bytes),
            std::slice::from_raw_parts(slab.base.add(in_off + ray_in_bytes), entity_bytes),
            std::slice::from_raw_parts_mut(slab.base.add(out_off), expected_out_bytes),
        )
    };

    let Ok(inputs) = bytemuck::try_cast_slice::<u8, RayInput>(ray_bytes) else {
        return build_result_slot(req, MSG_RESULT, STATUS_BAD_ALIGNMENT, 0, 0);
    };
    let Ok(entities) = bytemuck::try_cast_slice::<u8, EntityAabb>(ent_bytes) else {
        return build_result_slot(req, MSG_RESULT, STATUS_BAD_ALIGNMENT, 0, 0);
    };
    let Ok(outputs) = bytemuck::try_cast_slice_mut::<u8, RayHit>(out_bytes) else {
        return build_result_slot(req, MSG_RESULT, STATUS_BAD_ALIGNMENT, 0, 0);
    };

    if !resident.stage_entities(entities) {
        return build_result_slot(req, MSG_RESULT, STATUS_RESIDENT_LIMIT_EXCEEDED, 0, 0);
    }

    raycast_dynamic_entities_batch(inputs, &resident.entity_cache, outputs);

    build_result_slot(
        req,
        MSG_RESULT,
        STATUS_OK,
        expected_out_bytes as u32,
        req.item_count,
    )
}

fn worker_loop(
    cmd_ring: SpscRingView,
    cpl_ring: SpscRingView,
    slab: SlabView,
    mut resident: ResidentStatePool,
    exit_state: Arc<ExitState>,
) {
    let mut idle_iters = 0u32;

    loop {
        match cmd_ring.try_pop() {
            Some(slot) => {
                idle_iters = 0;

                if slot.header.magic != MAGIC || slot.header.version != PROTOCOL_VERSION {
                    let err = build_result_slot(&slot, MSG_RESULT, STATUS_INVALID_HEADER, 0, 0);
                    cpl_ring.push_blocking(&err);
                    continue;
                }

                match slot.header.msg_type {
                    MSG_BATCH_RAYCAST => {
                        let result = handle_batch_raycast(&slot, &slab);
                        cpl_ring.push_blocking(&result);
                    }
                    MSG_BATCH_RAYCAST_ENTITIES => {
                        let result = handle_batch_raycast_entities(&slot, &slab, &mut resident);
                        cpl_ring.push_blocking(&result);
                    }
                    MSG_SHUTDOWN => {
                        let ack = build_result_slot(&slot, MSG_SHUTDOWN_ACK, STATUS_OK, 0, 0);
                        cpl_ring.push_blocking(&ack);
                        break;
                    }
                    _ => {
                        let err =
                            build_result_slot(&slot, MSG_RESULT, STATUS_UNKNOWN_MSG_TYPE, 0, 0);
                        cpl_ring.push_blocking(&err);
                    }
                }
            }
            None => {
                idle_iters = idle_iters.saturating_add(1);
                if idle_iters < 64 {
                    std::hint::spin_loop();
                } else if idle_iters < 256 {
                    thread::yield_now();
                } else {
                    thread::park_timeout(Duration::from_micros(200));
                }
            }
        }
    }

    exit_state.mark_done();
}

// ---------------------------------------------------------------------------
// C ABI exports for Kotlin FFM (`Linker.nativeLinker()`)
// ---------------------------------------------------------------------------

/// Returns the native ABI protocol version (`1`).
#[no_mangle]
pub extern "C" fn chromoly_abi_version() -> u32 {
    PROTOCOL_VERSION as u32
}

/// Writes the exact Rust `size_of` values for ABI parity verification at startup.
/// Returns `0` on success or `-1` if any output pointer is null.
#[no_mangle]
pub unsafe extern "C" fn chromoly_struct_sizes(
    out_header: *mut u32,
    out_slot: *mut u32,
    out_ray_input: *mut u32,
    out_ray_hit: *mut u32,
) -> i32 {
    if out_header.is_null()
        || out_slot.is_null()
        || out_ray_input.is_null()
        || out_ray_hit.is_null()
    {
        return -1;
    }
    ptr::write(out_header, size_of::<FrameHeader>() as u32);
    ptr::write(out_slot, size_of::<RingSlot>() as u32);
    ptr::write(out_ray_input, size_of::<RayInput>() as u32);
    ptr::write(out_ray_hit, size_of::<RayHit>() as u32);
    0
}

/// Starts the single Chromoly Rust worker thread attached to the shared FFM memory regions,
/// using [DEFAULT_MAX_RESIDENT_BYTES] (128 MiB) as the hard cap for dynamic Rust state.
///
/// # Safety
/// `cmd_ring`, `cpl_ring`, and `slab` must point to live, 64-byte-aligned off-heap memory
/// regions backed by a shared `Arena` that stays open until `chromoly_join` returns `0`.
#[no_mangle]
pub unsafe extern "C" fn chromoly_start(
    cmd_ring: *mut u8,
    cmd_ring_len: usize,
    cpl_ring: *mut u8,
    cpl_ring_len: usize,
    slab: *mut u8,
    slab_len: usize,
) -> *mut ChromolyRuntime {
    chromoly_start_with_config(
        cmd_ring,
        cmd_ring_len,
        cpl_ring,
        cpl_ring_len,
        slab,
        slab_len,
        DEFAULT_MAX_RESIDENT_BYTES as u64,
    )
}

/// Starts the Chromoly Rust worker thread with an explicit hard cap (in bytes) on
/// dynamically grown resident Rust state (entity caches, rewind slots, etc.).
///
/// # Safety
/// `cmd_ring`, `cpl_ring`, and `slab` must point to live, 64-byte-aligned off-heap memory
/// regions backed by a shared `Arena` that stays open until `chromoly_join` returns `0`.
#[no_mangle]
pub unsafe extern "C" fn chromoly_start_with_config(
    cmd_ring: *mut u8,
    cmd_ring_len: usize,
    cpl_ring: *mut u8,
    cpl_ring_len: usize,
    slab: *mut u8,
    slab_len: usize,
    max_resident_bytes: u64,
) -> *mut ChromolyRuntime {
    if slab.is_null() || (slab as usize) % CACHE_LINE_SIZE != 0 {
        return ptr::null_mut();
    }

    let Some(cmd_view) = SpscRingView::from_raw(cmd_ring, cmd_ring_len) else {
        return ptr::null_mut();
    };
    let Some(cpl_view) = SpscRingView::from_raw(cpl_ring, cpl_ring_len) else {
        return ptr::null_mut();
    };

    let slab_view = SlabView {
        base: slab,
        len: slab_len,
    };

    let cap = if max_resident_bytes == 0 {
        DEFAULT_MAX_RESIDENT_BYTES
    } else {
        max_resident_bytes as usize
    };
    let resident_stats = Arc::new(ResidentMemoryStats::new(cap));
    let resident_pool = ResidentStatePool::new(cap, Arc::clone(&resident_stats));

    let exit_state = Arc::new(ExitState::new());
    let exit_for_thread = Arc::clone(&exit_state);
    let stop_hint = Arc::new(AtomicBool::new(false));

    let spawned = thread::Builder::new()
        .name("chromoly-rust-worker".to_string())
        .spawn(move || {
            worker_loop(cmd_view, cpl_view, slab_view, resident_pool, exit_for_thread);
        });

    let Ok(worker) = spawned else {
        return ptr::null_mut();
    };

    Box::into_raw(Box::new(ChromolyRuntime {
        stop_hint,
        exit_state,
        resident_stats,
        worker: Some(worker),
    }))
}

/// Reads resident Rust memory usage counters (`used`, `peak`, `cap`, `rejected_allocs`).
/// Returns `0` on success or `-1` if `handle` or any output pointer is null.
///
/// # Safety
/// `handle` must be a valid live pointer returned by `chromoly_start` / `chromoly_start_with_config`.
#[no_mangle]
pub unsafe extern "C" fn chromoly_resident_stats(
    handle: *const ChromolyRuntime,
    out_used: *mut u64,
    out_peak: *mut u64,
    out_cap: *mut u64,
    out_rejected: *mut u64,
) -> i32 {
    if handle.is_null()
        || out_used.is_null()
        || out_peak.is_null()
        || out_cap.is_null()
        || out_rejected.is_null()
    {
        return -1;
    }
    let stats = &(*handle).resident_stats;
    ptr::write(out_used, stats.used_bytes.load(Ordering::Acquire));
    ptr::write(out_peak, stats.peak_bytes.load(Ordering::Acquire));
    ptr::write(out_cap, stats.cap_bytes);
    ptr::write(out_rejected, stats.rejected_allocs.load(Ordering::Acquire));
    0
}

/// Waits up to `timeout_ms` for the worker thread to exit after `MSG_SHUTDOWN`,
/// joins it, and frees `handle`.
///
/// Return codes:
/// - `0`: worker cleanly exited and joined; `handle` is freed and must not be reused.
/// - `1`: timed out waiting for worker exit; `handle` remains valid and the Arena MUST NOT be closed yet.
/// - `-1`: null handle or join panic.
///
/// # Safety
/// `handle` must be a valid pointer returned by `chromoly_start` (or null).
#[no_mangle]
pub unsafe extern "C" fn chromoly_join(handle: *mut ChromolyRuntime, timeout_ms: u64) -> i32 {
    if handle.is_null() {
        return -1;
    }

    let runtime_ref = &mut *handle;
    runtime_ref.stop_hint.store(true, Ordering::Release);

    if let Some(worker) = runtime_ref.worker.as_ref() {
        worker.thread().unpark();
    }

    if !runtime_ref
        .exit_state
        .wait_timeout(Duration::from_millis(timeout_ms))
    {
        return 1;
    }

    let mut runtime = Box::from_raw(handle);
    match runtime.worker.take() {
        Some(join_handle) => match join_handle.join() {
            Ok(()) => 0,
            Err(_) => -1,
        },
        None => 0,
    }
}

// ---------------------------------------------------------------------------
// Unit tests
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;

    #[repr(C, align(64))]
    struct AlignedBuf([u8; 4096]);

    fn init_ring_buffer(buf: &mut [u8], capacity: u32) {
        buf.fill(0);
        buf[0..4].copy_from_slice(&MAGIC.to_le_bytes());
        buf[4..6].copy_from_slice(&PROTOCOL_VERSION.to_le_bytes());
        buf[6..8].copy_from_slice(&(SLOT_SIZE as u16).to_le_bytes());
        buf[8..12].copy_from_slice(&capacity.to_le_bytes());
        buf[12..16].copy_from_slice(&(capacity - 1).to_le_bytes());
    }

    #[test]
    fn resident_pool_grows_dynamically_and_enforces_hard_cap() {
        let base_bytes = AABB_SCENE_COUNT * size_of::<Aabb>();
        // Allow room for exactly 2 EntityAabb structs above the static scene base.
        let cap = base_bytes + 2 * size_of::<EntityAabb>();
        let stats = Arc::new(ResidentMemoryStats::new(cap));
        let mut pool = ResidentStatePool::new(cap, Arc::clone(&stats));

        let e = EntityAabb {
            min_x: 0.0,
            min_y: 0.0,
            min_z: 0.0,
            max_x: 1.0,
            max_y: 1.0,
            max_z: 1.0,
            target_id: 1,
            active: 1,
            reserved: [0; 3],
        };

        assert!(pool.stage_entities(&[e, e]));
        assert!(stats.used_bytes.load(Ordering::Acquire) <= cap as u64);
        assert_eq!(stats.rejected_allocs.load(Ordering::Acquire), 0);

        // Exceeding hard cap rejects cleanly without panicking or growing past cap.
        assert!(!pool.stage_entities(&[e, e, e]));
        assert_eq!(stats.rejected_allocs.load(Ordering::Acquire), 1);
        assert!(stats.peak_bytes.load(Ordering::Acquire) <= cap as u64);
    }

    #[test]
    fn dynamic_entities_skip_inactive_and_pick_closest_active() {
        let entities = [
            EntityAabb {
                min_x: -0.5,
                min_y: 0.0,
                min_z: 3.0,
                max_x: 0.5,
                max_y: 2.0,
                max_z: 4.0,
                target_id: 10,
                active: 0, // inactive — must be skipped
                reserved: [0; 3],
            },
            EntityAabb {
                min_x: -0.5,
                min_y: 0.0,
                min_z: 6.0,
                max_x: 0.5,
                max_y: 2.0,
                max_z: 7.0,
                target_id: 22,
                active: 1,
                reserved: [0; 3],
            },
        ];

        let ray = RayInput {
            origin_x: 0.0,
            origin_y: 1.0,
            origin_z: 0.0,
            dir_x: 0.0,
            dir_y: 0.0,
            dir_z: 1.0,
            max_distance: 32.0,
            ray_id: 3,
            mask: 0,
        };
        let hit = raycast_dynamic_entities_single(&ray, &entities);
        assert_eq!(hit.hit, 1);
        assert_eq!(hit.block_x, 22);
        assert_eq!(hit.face, FACE_NORTH);
        assert!((hit.distance - 6.0).abs() < 1e-4);
    }

    #[test]
    fn struct_sizes_and_offsets_match_contract() {
        assert_eq!(size_of::<FrameHeader>(), 32);
        assert_eq!(size_of::<RingSlot>(), 64);
        assert_eq!(size_of::<RayInput>(), 48);
        assert_eq!(size_of::<RayHit>(), 48);
        assert_eq!(size_of::<EntityAabb>(), 56);
        assert_eq!(RING_HEAD_OFFSET, 64);
        assert_eq!(RING_TAIL_OFFSET, 128);
    }

    #[test]
    fn spsc_wrap_around_including_u64_max_boundary() {
        let mut backing = AlignedBuf([0u8; 4096]);
        let cap: u32 = 4;
        init_ring_buffer(&mut backing.0, cap);

        let view = unsafe { SpscRingView::from_raw(backing.0.as_mut_ptr(), backing.0.len()) }
            .expect("valid ring view");

        // Seed head and tail near u64::MAX to verify wrap-around math.
        let start = u64::MAX - 2;
        view.head_atomic().store(start, Ordering::Relaxed);
        view.tail_atomic().store(start, Ordering::Relaxed);

        for i in 0u64..20 {
            let slot = RingSlot {
                header: FrameHeader {
                    magic: MAGIC,
                    version: PROTOCOL_VERSION,
                    msg_type: MSG_BATCH_RAYCAST,
                    flags: 0,
                    payload_len: 0,
                    correlation_id: i,
                    epoch_gen: 7,
                },
                ..Default::default()
            };
            assert!(view.try_push(&slot), "push failed at iteration {i}");

            if i >= 2 {
                let popped = view.try_pop().expect("expected slot");
                assert_eq!(popped.header.correlation_id, i - 2);
                assert_eq!(popped.header.epoch_gen, 7);
            }
        }

        // Drain the remaining 2 slots.
        let a = view.try_pop().expect("slot a");
        let b = view.try_pop().expect("slot b");
        assert_eq!(a.header.correlation_id, 18);
        assert_eq!(b.header.correlation_id, 19);
        assert!(view.try_pop().is_none());
    }

    #[test]
    fn raycast_batch_hits_floor_and_rejects_invalid_rays() {
        let inputs = vec![
            RayInput {
                origin_x: 2.5,
                origin_y: 10.0,
                origin_z: -3.25,
                dir_x: 0.0,
                dir_y: -1.0,
                dir_z: 0.0,
                max_distance: 20.0,
                ray_id: 1,
                mask: 0,
            },
            RayInput {
                origin_x: 0.0,
                origin_y: 5.0,
                origin_z: 0.0,
                dir_x: 0.0,
                dir_y: 1.0,
                dir_z: 0.0,
                max_distance: 50.0,
                ray_id: 2,
                mask: 0,
            },
            RayInput {
                origin_x: 0.0,
                origin_y: 5.0,
                origin_z: 0.0,
                dir_x: 0.0,
                dir_y: 0.0,
                dir_z: 0.0,
                max_distance: 50.0,
                ray_id: 3,
                mask: 0,
            },
        ];

        let mut hits = vec![RayHit::default(); inputs.len()];
        raycast_batch(&inputs, &mut hits);

        assert_eq!(hits[0].hit, 1);
        assert_eq!(hits[0].ray_id, 1);
        assert_eq!(hits[0].face, FACE_UP);
        assert!((hits[0].distance - 10.0).abs() < 1e-4);
        assert_eq!(hits[0].block_x, 2);
        assert_eq!(hits[0].block_y, -1);
        assert_eq!(hits[0].block_z, -4);

        assert_eq!(hits[1].hit, 0);
        assert_eq!(hits[1].ray_id, 2);

        assert_eq!(hits[2].hit, 0);
        assert_eq!(hits[2].ray_id, 3);
    }

    #[test]
    fn multi_aabb_scene_returns_closest_hit_and_normal() {
        let scene = static_aabb_scene();
        assert_eq!(scene.len(), AABB_SCENE_COUNT);

        // Box 16 sits at cx = (16 - 16)*2.5 + 0.5 = 0.5, cz = 4.0, base_y = 0.0, max_y = 1.75
        // x in [0.125, 0.875], y in [0.0, 1.75], z in [3.625, 4.375]
        let ray = RayInput {
            origin_x: 0.5,
            origin_y: 0.875,
            origin_z: 0.0,
            dir_x: 0.0,
            dir_y: 0.0,
            dir_z: 1.0,
            max_distance: 64.0,
            ray_id: 7,
            mask: 0,
        };
        let hit = raycast_multi_aabb_single(&ray, scene);
        assert_eq!(hit.hit, 1);
        assert_eq!(hit.ray_id, 7);
        assert_eq!(hit.block_x, 16); // closest target_id along +Z line
        assert_eq!(hit.face, FACE_NORTH); // -Z entry face normal
        assert!((hit.distance - 3.625).abs() < 1e-4);

        // Ray firing away from the grid misses all 512 boxes.
        let miss_ray = RayInput {
            dir_z: -1.0,
            ..ray
        };
        let miss = raycast_multi_aabb_single(&miss_ray, scene);
        assert_eq!(miss.hit, 0);
        assert_eq!(miss.block_x, -1);
    }

    #[test]
    fn worker_processes_batch_and_shuts_down_cleanly() {
        let mut cmd_buf = AlignedBuf([0u8; 4096]);
        let mut cpl_buf = AlignedBuf([0u8; 4096]);
        let mut slab_buf = AlignedBuf([0u8; 4096]);
        init_ring_buffer(&mut cmd_buf.0, 8);
        init_ring_buffer(&mut cpl_buf.0, 8);

        let ray = RayInput {
            origin_x: 1.5,
            origin_y: 4.0,
            origin_z: 2.5,
            dir_x: 0.0,
            dir_y: -1.0,
            dir_z: 0.0,
            max_distance: 10.0,
            ray_id: 42,
            mask: 0,
        };
        slab_buf.0[0..RAY_INPUT_SIZE].copy_from_slice(bytemuck::bytes_of(&ray));

        let handle = unsafe {
            chromoly_start(
                cmd_buf.0.as_mut_ptr(),
                cmd_buf.0.len(),
                cpl_buf.0.as_mut_ptr(),
                cpl_buf.0.len(),
                slab_buf.0.as_mut_ptr(),
                slab_buf.0.len(),
            )
        };
        assert!(!handle.is_null());

        let cmd = unsafe { SpscRingView::from_raw(cmd_buf.0.as_mut_ptr(), cmd_buf.0.len()) }.unwrap();
        let cpl = unsafe { SpscRingView::from_raw(cpl_buf.0.as_mut_ptr(), cpl_buf.0.len()) }.unwrap();

        let batch_slot = RingSlot {
            header: FrameHeader {
                magic: MAGIC,
                version: PROTOCOL_VERSION,
                msg_type: MSG_BATCH_RAYCAST,
                flags: 0,
                payload_len: RAY_INPUT_SIZE as u32,
                correlation_id: 99,
                epoch_gen: 3,
            },
            slab_offset: 0,
            item_count: 1,
            status: STATUS_OK,
            out_slab_offset: 512,
            out_capacity: RAY_HIT_SIZE as u32,
            reserved: 0,
        };
        assert!(cmd.try_push(&batch_slot));

        let deadline = Instant::now() + Duration::from_secs(2);
        let result = loop {
            if let Some(s) = cpl.try_pop() {
                break s;
            }
            assert!(Instant::now() < deadline, "timed out waiting for MSG_RESULT");
            thread::yield_now();
        };
        assert_eq!(result.header.msg_type, MSG_RESULT);
        assert_eq!(result.header.correlation_id, 99);
        assert_eq!(result.header.epoch_gen, 3);
        assert_eq!(result.status, STATUS_OK);

        let hit: RayHit = *bytemuck::from_bytes(&slab_buf.0[512..512 + RAY_HIT_SIZE]);
        assert_eq!(hit.hit, 1);
        assert_eq!(hit.ray_id, 42);
        assert!((hit.distance - 4.0).abs() < 1e-4);

        let shutdown_slot = RingSlot {
            header: FrameHeader {
                magic: MAGIC,
                version: PROTOCOL_VERSION,
                msg_type: MSG_SHUTDOWN,
                flags: 0,
                payload_len: 0,
                correlation_id: 100,
                epoch_gen: 4,
            },
            ..Default::default()
        };
        assert!(cmd.try_push(&shutdown_slot));

        let ack = loop {
            if let Some(s) = cpl.try_pop() {
                break s;
            }
            assert!(Instant::now() < deadline, "timed out waiting for MSG_SHUTDOWN_ACK");
            thread::yield_now();
        };
        assert_eq!(ack.header.msg_type, MSG_SHUTDOWN_ACK);
        assert_eq!(ack.header.correlation_id, 100);

        let rc = unsafe { chromoly_join(handle, 2000) };
        assert_eq!(rc, 0);
    }
}
