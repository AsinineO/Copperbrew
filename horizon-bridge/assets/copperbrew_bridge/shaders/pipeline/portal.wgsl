// A portal as a window: each line of sight goes on from the portal's far side through the blocks
// there, which src/see_through.rs writes into three buffers (its constants describe them).
const GRID: u32 = 256u;
const ENTRIES: u32 = 2304u;
const IMAGES: u32 = 133376u;
const SIZE: vec3<i32> = vec3<i32>(256, 128, 256);

fn word(at: u32) -> u32 { return bitcast<u32>(looks[at >> 2u][at & 3u]); }
fn index(cell: vec3<i32>) -> u32 {
    let section = vec3<u32>(cell >> vec3<u32>(4u));
    let within = vec3<u32>(cell & vec3<i32>(15));
    return ((section.y * 256u + section.z * 16u + section.x) << 12u) | (within.y << 8u) | (within.z << 4u) | within.x;
}
fn inside(cell: vec3<i32>) -> bool { return all(cell >= vec3<i32>(0)) && all(cell < SIZE); }
fn filled(cell: vec3<i32>) -> bool { return word(GRID + (index(cell) >> 12u)) != 0u; }
fn block(cell: vec3<i32>) -> u32 {
    if (!inside(cell) || !filled(cell)) { return 0u; }
    let i = index(cell);
    let at = i >> 1u;
    return (bitcast<u32>(blocks[at >> 2u][at & 3u]) >> ((i & 1u) * 16u)) & 0xffffu;
}
fn solid(cell: vec3<i32>) -> f32 { return f32(word(ENTRIES + block(cell) * 16u + 12u) & 1u); }
// The sky's light and the blocks', 0 to 1.
fn light(cell: vec3<i32>, sky: f32) -> vec2<f32> {
    if (!inside(cell) || !filled(cell)) { return vec2<f32>(sky, 0.0); }
    let i = index(cell);
    let at = i >> 2u;
    let both = (bitcast<u32>(lights[at >> 2u][at & 3u]) >> ((i & 3u) * 8u)) & 0xffu;
    return vec2<f32>(f32(both >> 4u), f32(both & 15u)) / 15.0;
}
// A picture's point: vanilla's colours, not linear light.
fn texel(image: u32, at: vec2<f32>) -> vec4<f32> {
    let p = vec2<u32>(clamp(at * 16.0, vec2<f32>(0.0), vec2<f32>(15.0)));
    return unpack4x8unorm(word(IMAGES + image * 256u + p.y * 16u + p.x));
}
fn curve(l: vec2<f32>) -> vec2<f32> { return l / (4.0 - 3.0 * l); }
// The light in the layer in front of a face, smooth between its cells and darker by solid ones.
fn lit(p: vec3<f32>, front: vec3<i32>, axis: u32, head: u32) -> vec3<f32> {
    let u = select(0u, 1u, axis == 0u);
    let v = select(2u, 1u, axis == 2u);
    let outside = looks[head + 11u].w;
    let corner = p - 0.5;
    let base = floor(corner);
    let part = corner - base;
    let own = light(front, outside);
    var l = vec2<f32>(0.0);
    var open = 0.0;
    for (var i = 0u; i < 4u; i += 1u) {
        var cell = front;
        cell[u] = i32(base[u]) + i32(i & 1u);
        cell[v] = i32(base[v]) + i32(i >> 1u);
        let weight = select(1.0 - part[u], part[u], (i & 1u) == 1u) * select(1.0 - part[v], part[v], (i >> 1u) == 1u);
        let wall = solid(cell);
        l += weight * mix(light(cell, outside), own, wall);
        open += weight * mix(1.0, 0.2, wall);
    }
    // As vanilla's lightmap, at the middle of its brightness setting.
    let c = curve(l);
    let near = 2.0 * l.y - 1.0;
    let warm = mix(looks[head + 12u].rgb, vec3<f32>(1.0), 0.9 * near * near);
    let sum = clamp(looks[head + 10u].rgb + looks[head + 11u].rgb * c.x + warm * c.y * 1.4, vec3<f32>(0.0), vec3<f32>(1.0));
    let most = max(max(sum.r, max(sum.g, sum.b)), 1e-6);
    let bright = sum * ((1.0 - pow(1.0 - most, 4.0)) / most);
    return mix(sum, bright, 0.5) * open;
}
fn shade(axis: u32, up: bool, head: u32) -> f32 {
    if (axis == 1u) { return select(select(0.5, 1.0, up), 0.9, looks[head + 10u].w > 0.5); }
    return select(0.8, 0.6, axis == 0u);
}
fn sky(d: vec3<f32>, head: u32) -> vec3<f32> {
    return mix(looks[head + 8u].rgb, looks[head + 9u].rgb, smoothstep(0.0, 0.5, d.y));
}

// How far off the line of sight just followed met a block, 0 where it met none.
var<private> met: f32;

// What a line of sight from `o` along `d` meets, in the far side's own blocks.
fn march(o: vec3<f32>, direction: vec3<f32>, head: u32) -> vec3<f32> {
    let d = select(direction, vec3<f32>(1e-5), abs(direction) < vec3<f32>(1e-5));
    let step = vec3<i32>(sign(d));
    let each = abs(1.0 / d);
    var cell = vec3<i32>(floor(o + d * 1e-4));
    var next = (vec3<f32>(cell) + select(vec3<f32>(0.0), vec3<f32>(1.0), d > vec3<f32>(0.0)) - o) / d;
    var t = 0.0;
    var axis = 3u;
    var before = block(cell);
    var color = vec3<f32>(0.0);
    var through = 1.0;
    let back = sky(d, head);
    let fog = vec2<f32>(looks[head + 8u].w, looks[head + 9u].w);
    for (var i = 0; i < 420; i += 1) {
        if (!inside(cell) || t > 124.0) { break; }
        if (!filled(cell)) {
            let far = (vec3<f32>((cell >> vec3<u32>(4u)) * 16) + select(vec3<f32>(0.0), vec3<f32>(16.0), d > vec3<f32>(0.0)) - o) / d;
            t = min(far.x, min(far.y, far.z));
            axis = select(select(2u, 1u, far.y == t), 0u, far.x == t);
            let into = vec3<i32>(floor(o + d * (t + 1e-3)));
            let kept = cell;
            cell = into;
            cell[axis] = select(((kept[axis] >> 4u) << 4u) - 1, ((kept[axis] >> 4u) + 1) << 4u, d[axis] > 0.0);
            next = (vec3<f32>(cell) + select(vec3<f32>(0.0), vec3<f32>(1.0), d > vec3<f32>(0.0)) - o) / d;
            before = 0u;
            continue;
        }
        let here = block(cell);
        let out = min(next.x, min(next.y, next.z));
        if (here != 0u) {
            let entry = ENTRIES + here * 16u;
            let kind = word(entry + 12u);
            var found = vec4<f32>(0.0);
            var at = out;
            var face = axis;
            var flat = false;
            var flush = false;
            if ((kind & 6u) == 0u && (kind & 1u) == 1u) {
                if (axis < 3u) {
                    let p = o + d * t - vec3<f32>(cell);
                    let side = select(select(4u, 5u, step.x < 0), select(select(2u, 3u, step.z < 0), select(0u, 1u, step.y < 0), axis == 1u), axis != 0u);
                    let ab = select(select(p.xy, p.xz, axis == 1u), p.zy, axis == 0u);
                    found = texel((word(entry + side * 2u) & 0xffffu) - 1u, ab);
                    found.a = 1.0;
                    at = t;
                    flush = true;
                }
            } else if ((kind & 2u) != 0u) {
                // Two crossed planes, as a flower's.
                for (var k = 0; k < 2; k += 1) {
                    let turn = select(1.0, -1.0, k == 1);
                    let q = o - vec3<f32>(cell);
                    let away = -(q.x - 0.5 + turn * (q.z - 0.5)) / (d.x + turn * d.z);
                    let p = q + d * away;
                    if (away > t && away < at && all(p >= vec3<f32>(0.0)) && all(p <= vec3<f32>(1.0))) {
                        let c = texel(word(entry + 13u) - 1u, vec2<f32>(p.x, 1.0 - p.y));
                        if (c.a > 0.5) { found = vec4<f32>(c.rgb, 1.0); at = away; flat = true; }
                    }
                }
            } else if ((kind & 4u) == 0u || before != here) {
                for (var k = 0u; k < 12u; k += 1u) {
                    let plane = word(entry + k);
                    if (plane == 0u) { continue; }
                    let side = k >> 1u;
                    let a = select(select(0u, 2u, side < 4u), 1u, side < 2u);
                    let positive = (side & 1u) == 1u;
                    if ((d[a] < 0.0) != positive) { continue; }
                    let deep = f32(plane >> 16u) / 256.0;
                    let away = (f32(cell[a]) + select(deep, 1.0 - deep, positive) - o[a]) / d[a];
                    if (away < t - 1e-3 || away <= 1e-3 || away > at) { continue; }
                    let p = o + d * away - vec3<f32>(cell);
                    if (any(p < vec3<f32>(-1e-3)) || any(p > vec3<f32>(1.001))) { continue; }
                    let ab = select(select(p.xy, p.xz, a == 1u), p.zy, a == 0u);
                    let c = texel((plane & 0xffffu) - 1u, ab);
                    if (c.a > select(0.5, 0.0, (kind & 4u) != 0u)) {
                        found = vec4<f32>(c.rgb, select(1.0, c.a, (kind & 4u) != 0u));
                        at = away;
                        face = a;
                        flush = plane >> 16u == 0u;
                    }
                }
            }
            if (found.a > 0.0) {
                if (met == 0.0) { met = at; }
                let p = o + d * at;
                var front = cell;
                if (flush) { front[face] -= step[face]; }
                var c = found.rgb;
                if (flat) {
                    c *= lit(vec3<f32>(cell) + 0.5, cell, 1u, head);
                } else {
                    c *= lit(p, front, face, head) * shade(face, d.y < 0.0, head);
                    if ((kind & 8u) != 0u) { c = max(c, found.rgb * 0.9); }
                }
                let thick = max(smoothstep(92.0, 120.0, at), clamp((at - fog.x) / max(fog.y - fog.x, 0.01), 0.0, 1.0));
                c = mix(c, back, thick);
                color += through * found.a * c;
                through *= 1.0 - found.a;
                if (through < 0.05) { return color; }
            }
        }
        before = here;
        t = out;
        axis = select(select(2u, 1u, next.y == out), 0u, next.x == out);
        cell[axis] += step[axis];
        next[axis] += each[axis];
    }
    return color + through * back;
}

fn pipeline_fragment(input: PipelineInput) -> PipelineSurface {
    let head = u32(input.uv.x) * 16u;
    let eye = looks[head].xyz + frame.eye;
    let sight = normalize(input.position - frame.eye);
    let normal = looks[head + 3u].xyz;
    let against = dot(sight, normal);
    let along = -dot(eye, normal) / against;
    var off = eye + sight * along;
    // Not nearer than the quad, which the camera's near edge does not cut.
    let quad = distance(input.position, frame.eye);
    var shown = max(along, quad);
    if (looks[head].w > 0.0) {
        off = eye;
        shown = quad;
    } else if (against >= 0.0 || along < 0.0 || abs(dot(off, looks[head + 1u].xyz)) > 1.0 || abs(dot(off, looks[head + 2u].xyz)) > 1.0) {
        discard;
    }
    let turn = mat3x3<f32>(looks[head + 4u].xyz, looks[head + 5u].xyz, looks[head + 6u].xyz);
    let color = march(turn * off + looks[head + 7u].xyz, normalize(turn * sight), head);
    if (looks[head + 1u].w > 0.0) {
        // The world just walked into: only where its own blocks are not drawn yet.
        if (met == 0.0) { discard; }
        shown = max(quad, met * 1.005 + 0.1);
    }
    return PipelineSurface(vec4<f32>(pow(max(color, vec3<f32>(0.0)), vec3<f32>(2.2)), select(1.0, looks[head].w, looks[head].w > 0.0)), frame.eye + sight * shown);
}
