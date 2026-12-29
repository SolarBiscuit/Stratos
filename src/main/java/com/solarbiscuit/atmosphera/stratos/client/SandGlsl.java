package com.solarbiscuit.atmosphera.stratos.client;

import com.solarbiscuit.atmosphera.stratos.Sandstorm;

/**
 * The sandstorm's shaders (0.7.0), drawn by {@link SandstormPass}: dust walls, the haze and the grains. The three share
 * {@link #COMMON}: one light, one set of gust fronts, one map of what blows where, so they always match. Each comes after the
 * lib's header; all but the haze also after the column field and {@link PrecipitationMap#GLSL} in their vertex stage.
 */
final class SandGlsl {
    private SandGlsl() {
    }

    static final String COMMON = """
            uniform vec4 u_Cam;    // xz: the camera's place in the 192-block wall tile, y: its world y, w: seconds (wraps hourly)
            uniform vec4 u_Wind;   // xy: the direction the wind blows towards, z: 1 = column field bound, w: pixels of the scene
                                   // for each one drawn, across and up (walls and haze: 2 in half size, 0.7.3)
            uniform vec4 u_Band;   // x: the gust fronts' phase at the camera, y: 1 / their spacing, z: how strong they are,
                                   // w: how much of the distance another mod's fog covers
            // One cycle an hour, in radians a second: every motion repeats a whole number of times an hour, so the hourly
            // wrap of u_Cam.w moves nothing.
            const float SAND_HOUR = 6.2831853 / 3600.0;

            // How deep in a gust front a camera-relative place is, 0 to 1 (SandMotion.band).
            float sand_front(float at) {
                float phase = mod(at, 64.0);
                float index = floor(phase);
                float x = phase - index;
                float depth = 0.25 + 0.25 * fract(index * 0.61803398875);
                float low = 0.5 - 0.5 * depth;
                float high = 0.5 + 0.5 * depth;
                return u_Band.z * smoothstep(low, low + 0.6 * depth, x) * (1.0 - smoothstep(high - 0.06, high, x));
            }
            float sand_band(vec2 rel) {
                return sand_front(u_Band.x + dot(rel, u_Wind.xy) * u_Band.y);
            }
            // The light on sand in the air: the day's, more of it towards the sun (forward scatter), little at night.
            // 0.7.3: in two parts, because the first is the same all over the screen. x-z: the day's color, w: how far up
            // the sun is.
            vec4 sand_day() {
                float day = clamp(atmos_SunDir.w, 0.0, 1.0);
                float up = smoothstep(-0.05, 0.12, atmos_SunDir.y);
                vec3 sun = mix(vec3(1.0), atmos_SunColor.rgb, 0.5 * atmos_SunColor.w * up);
                return vec4(min(0.1 + 1.05 * day, 1.0) * mix(vec3(1.0), sun, 0.6), up);
            }
            float sand_glow(vec3 dir, float up) {
                // 1.99 per steradian times 4 pi would be 10 looking into the sun; taken down to at most +45%.
                return 0.92 + 0.45 * min(atmos_henyeyGreenstein(dot(dir, atmos_SunDir.xyz), 0.6) * 1.6, 1.0) * up;
            }
            vec3 sand_light(vec3 dir) {
                vec4 day = sand_day();
                return day.rgb * sand_glow(dir, day.w);
            }
            """;

    /** Hashes and the colors of the three kinds, for the grains' and walls' vertex stages. */
    static final String PLACES = """
            uniform mat4 u_ViewProj;
            uniform vec4 u_Drift;  // xy: the drift along the wind so far (blocks, wrapped at 3840), z: blocks a second now,
                                   // w: layers (0 grains, 1 and grit and hopping sand, 2 and walls)
            uniform vec4 u_Cull;   // xy: clip units per block across and up the screen, z: opacity
            """ + colors() + """
            uint sand_hash(uint x) {
                x ^= x >> 16; x *= 0x7feb352du; x ^= x >> 15; x *= 0x846ca68bu; x ^= x >> 16;
                return x;
            }
            float sand_unit(uint h) {
                return float(h >> 8) / 16777216.0;
            }
            // Whether a ball of radius r around a camera-relative place is out of view (never false for one in view).
            bool sand_unseen(vec3 c, float r) {
                vec4 p = u_ViewProj * vec4(c, 1.0);
                return abs(p.x) > p.w + r * (u_Cull.x + 1.0) || abs(p.y) > p.w + r * (u_Cull.y + 1.0);
            }
            const vec4 SAND_NOWHERE = vec4(2.0, 2.0, 2.0, 1.0);
            // The lib's atmos_windTop for a column that was read already (0.7.3).
            float sand_windTop(vec4 raw) {
                float depth = floor(raw.a * (1.0 / 256.0)) + floor(mod(raw.a, 256.0) * 0.5);
                return raw.b > 0.5 ? atmos_columnY(max(raw.b - depth * 16.0, 1.0)) : ATMOS_NO_COLUMN;
            }
            """;

    private static String colors() {
        StringBuilder out = new StringBuilder("const vec3 SAND_COLORS[3] = vec3[3](");
        float[] c = new float[3];
        com.solarbiscuit.atmosphera.lib.world.SandRule.Kind[] kinds = {
                com.solarbiscuit.atmosphera.lib.world.SandRule.Kind.SAND,
                com.solarbiscuit.atmosphera.lib.world.SandRule.Kind.RED_SAND,
                com.solarbiscuit.atmosphera.lib.world.SandRule.Kind.DUST};
        for (int i = 0; i < kinds.length; i++) {
            Sandstorm.color(kinds[i], c);
            out.append(i == 0 ? "" : ", ").append(String.format(java.util.Locale.ROOT, "vec3(%.3f, %.3f, %.3f)", c[0], c[1], c[2]));
        }
        return out.append(");\n").toString();
    }

    // ---- grains -------------------------------------------------------------------------------------------------------

    /**
     * Grains from gl_InstanceID alone. Most drift low over the ground on a slow swirl; within 6 blocks they are drawn as short
     * streaks along their motion (grit). A quarter hop over open ground in short arcs (saltation).
     */
    static final String GRAIN_VERTEX = """
            out vec2 v_Uv;
            flat out vec4 v_Color;

            // How much of the wind's sand reaches a place (0.7.2), 0 to 1. A block wall up to 5 blocks upwind keeps it off
            // near the ground, half a block less for each block of distance, so sand does not come out of a wall's back. Fences,
            // gates and bars let it through (atmos_windTop). One look a block, so that no wall is stepped over. 0.7.3: five
            // looks; the sixth, 5.3 blocks out, had no weight.
            float sand_reaches(vec3 c, vec2 wdir) {
                float reach = 1.0;
                for (int i = 0; i < 5 && reach > 0.0; i++) {
                    float d = 0.8 + 0.9 * float(i);
                    float top = atmos_windTop(c - vec3(wdir.x, 0.0, wdir.y) * d);
                    float over = c.y + u_Cam.y - (top - 0.5 * d);
                    reach = min(reach, max(smoothstep(0.0, 0.5, over), smoothstep(3.5, 5.3, d)));
                }
                return reach;
            }

            // What blows in a grain's column, 0 where this grain does not: a dust storm has a third of the grains and none that
            // hop. The lookup is shifted by up to 2 blocks per grain, so the map's edge is not a line.
            int grain_kind(uint h, vec2 at, bool rare) {
                vec2 shift = (vec2(sand_unit(sand_hash(h + 11u)), sand_unit(sand_hash(h + 12u))) - 0.5) * 4.0;
                int kind = stratos_falls(at + shift);
                return kind < FALLS_SAND || (kind == FALLS_DUST && rare) ? 0 : kind;
            }

            void main() {
                uint id = uint(gl_InstanceID);
                uint h = sand_hash(id * 2654435761u + 17u);
                vec2 p = vec2(sand_unit(h), sand_unit(sand_hash(h))) * 48.0;
                vec2 wdir = u_Wind.xy;
                vec2 perp = vec2(-wdir.y, wdir.x);
                float t = u_Cam.w;
                // 0.75 to 1.25 times the drift in steps of 1/8 (SandMotion.DRIFT_WRAP).
                float k = 0.75 + 0.125 * floor(sand_unit(sand_hash(h + 1u)) * 4.999);
                float pick = sand_unit(sand_hash(h + 7u));
                bool hop = u_Drift.w > 0.5 && pick < 0.25;
                // Swirl: a small circle across and along the wind (0.6-1.5 radians a second, whole cycles an hour).
                float sr = hop ? 0.0 : 0.25 + 0.6 * sand_unit(sand_hash(h + 3u));
                float sw = (344.0 + floor(516.0 * sand_unit(sand_hash(h + 4u)))) * SAND_HOUR;
                float sp = float(h & 1023u) * 0.0061;
                vec2 swirl = (wdir * cos(t * sw + sp) + perp * sin(t * sw + sp)) * sr;
                vec2 at = mod(p + u_Drift.xy * k + swirl - u_Cam.xz + 24.0, 48.0) - 24.0;
                float hy = sand_unit(sand_hash(h + 2u));
                vec3 c = vec3(at.x, -2.5 + 10.0 * hy * hy + 0.35 * sin(t * (630.0 * SAND_HOUR + sw) + sp * 1.7), at.y);
                vec3 vel = vec3(wdir.x, 0.0, wdir.y);
                float show = 1.0;

                v_Uv = vec2(float(gl_VertexID & 1), float((gl_VertexID >> 1) & 1));
                v_Color = vec4(0.0);
                gl_Position = SAND_NOWHERE;

                float flatDist = length(at);
                if (flatDist > 24.0) {
                    return;
                }
                // Between the fronts some grains rest; a front brings them out.
                float lively = (1.0 - smoothstep(18.0, 24.0, flatDist))
                        * clamp((mix(0.62, 1.05, sand_band(at)) - sand_unit(sand_hash(h + 10u))) * 8.0, 0.0, 1.0);
                if (lively * u_Cull.z < 0.004) {
                    return;
                }
                int kind = 0;
                float base = 0.0; // the ground a hop began on
                if (hop) {
                    if (u_Wind.z < 0.5) {
                        return;
                    }
                    // 0.7.3: the map before the ground, and each column once (it was read twice).
                    kind = grain_kind(h, at, true);
                    if (kind == 0) {
                        return;
                    }
                    // Up and down once in 0.5 to 0.9 s, from the ground where the hop began. The place it began is worked
                    // back from the grain's pace, so the ground under it does not change half way.
                    float cycles = 4000.0 + floor(3200.0 * sand_unit(sand_hash(h + 8u)));
                    float arc = fract(t * (cycles / 3600.0) + sand_unit(sand_hash(h + 9u)));
                    vec2 from = at - wdir * (u_Drift.z * k * arc * 3600.0 / cycles);
                    vec3 start = vec3(from.x, 0.0, from.y);
                    vec4 column = atmos_columnRaw(start);
                    float ground = sand_windTop(column);
                    // Not on water.
                    if (ground <= ATMOS_NO_COLUMN || atmos_columnY(column.g) > ground - 0.5) {
                        return;
                    }
                    float height = 0.2 + 1.0 * hy;
                    c.y = ground + 0.1 + height * 4.0 * arc * (1.0 - arc) - u_Cam.y;
                    vel = normalize(vec3(wdir.x, height * (4.0 - 8.0 * arc) * cycles / 3600.0 / max(u_Drift.z * k, 0.5), wdir.y));
                    show = smoothstep(0.0, 0.12, arc) * (1.0 - smoothstep(0.88, 1.0, arc));
                    base = ground;
                }
                float dist = max(length(c), 1e-3);
                float alpha = smoothstep(0.6, 2.0, dist) * lively * show * u_Cull.z;
                float size = max(0.012, 0.0035 * dist) * (0.6 + 0.8 * sand_unit(sand_hash(h + 5u))) * (hop ? 1.5 : 1.0);
                if (alpha < 0.004 || sand_unseen(c, size * 3.0)) {
                    return;
                }
                if (!hop) {
                    kind = grain_kind(h, at, pick < 0.67);
                    if (kind == 0) {
                        return;
                    }
                }
                if (u_Wind.z > 0.5) {
                    float top = atmos_windTop(c);
                    // Not where the ground steps up or down on a hop's way.
                    if (hop && abs(top - base) > 0.3) {
                        return;
                    }
                    // Under a roof or inside a wall; leaves (SR-9) and fences let it through.
                    if (top > ATMOS_NO_COLUMN && c.y + u_Cam.y < top) {
                        return;
                    }
                    alpha *= sand_reaches(c, wdir);
                    if (alpha < 0.004) {
                        return;
                    }
                }
                vec3 view = c / dist;
                vec3 cr = cross(view, vel);
                float across = length(cr);
                vec3 side = across > 0.02 ? cr / across : normalize(cross(view, vec3(0.0, 1.0, 0.0)) + vec3(1e-4, 0.0, 0.0));
                vec3 along = cross(side, view);
                // Grit: 1.5 to 3 times as long as wide close by, as long as it is seen from the side.
                float grit = u_Drift.w > 0.5 ? (0.5 + 1.5 * sand_unit(sand_hash(h + 13u))) * (1.0 - smoothstep(3.0, 6.0, dist)) : 0.0;
                vec3 pos = c + side * ((v_Uv.x - 0.5) * size) + along * ((v_Uv.y - 0.5) * size * (1.0 + grit * across));
                vec3 color = SAND_COLORS[kind - FALLS_SAND] * (0.75 + 0.4 * sand_unit(sand_hash(h + 6u)));
                v_Color = vec4(color * sand_light(view), alpha);
                gl_Position = u_ViewProj * vec4(pos, 1.0);
            }
            """;

    /** A soft round grain. The depth test is the hardware's. */
    static final String GRAIN_FRAGMENT = """
            #version 330 core
            in vec2 v_Uv;
            flat in vec4 v_Color;
            out vec4 fragColor;
            void main() {
                vec2 g = v_Uv * 2.0 - 1.0;
                fragColor = vec4(v_Color.rgb, v_Color.a * smoothstep(1.0, 0.35, dot(g, g)));
            }
            """;

    // ---- dust walls --------------------------------------------------------------------------------------------------

    /** Soft sheets standing on the land 24 to 96 blocks out, slower than the grains, so the storm has depth. */
    static final String WALL_VERTEX = """
            out vec2 v_Uv;
            out vec3 v_Rel;
            flat out vec4 v_Color;
            flat out vec2 v_Churn;

            // The land's height (world y), smoothed over a 16-block grid so that a sheet glides over steps.
            float wall_ground(vec2 rel) {
                vec2 w = rel + atmos_CameraPos.xz;
                vec2 cell = floor(w / 16.0);
                vec2 f = smoothstep(0.0, 1.0, w / 16.0 - cell);
                float g[4];
                for (int i = 0; i < 4; i++) {
                    vec2 corner = (cell + vec2(float(i & 1), float(i >> 1))) * 16.0 + 0.5 - atmos_CameraPos.xz;
                    float y = atmos_windTop(vec3(corner.x, 0.0, corner.y));
                    g[i] = y > ATMOS_NO_COLUMN ? y : u_Cam.y - 2.0;
                }
                return mix(mix(g[0], g[1], f.x), mix(g[2], g[3], f.x), f.y);
            }

            void main() {
                uint h = sand_hash(uint(gl_InstanceID) * 2654435761u + 91u);
                vec2 p = vec2(sand_unit(h), sand_unit(sand_hash(h))) * 192.0;
                vec2 at = mod(p + u_Drift.xy * 0.65 - u_Cam.xz + 96.0, 192.0) - 96.0;
                float dist = length(at);
                v_Uv = vec2(float(gl_VertexID & 1), float((gl_VertexID >> 1) & 1));
                v_Rel = vec3(0.0);
                v_Color = vec4(0.0);
                vec2 seed = vec2(sand_unit(sand_hash(h + 1u)), sand_unit(sand_hash(h + 2u))) * 64.0;
                // Churning: the pattern circles slowly (whole cycles an hour). 0.7.3: worked out here, not in every pixel.
                v_Churn = seed + 0.5 * vec2(sin(u_Cam.w * 180.0 * SAND_HOUR + seed.y), cos(u_Cam.w * 143.0 * SAND_HOUR + seed.x));
                gl_Position = SAND_NOWHERE;
                float alpha = u_Cull.z * smoothstep(16.0, 34.0, dist) * (1.0 - smoothstep(76.0, 94.0, dist))
                        * mix(0.45, 1.0, sand_band(at));
                float width = 30.0 + 22.0 * sand_unit(sand_hash(h + 3u));
                float height = 13.0 + 15.0 * sand_unit(sand_hash(h + 4u));
                if (alpha < 0.003) {
                    return;
                }
                float ground = u_Wind.z > 0.5 ? wall_ground(at) : u_Cam.y - 2.0;
                vec3 foot = vec3(at.x, ground - 2.0 - u_Cam.y, at.y);
                if (sand_unseen(foot + vec3(0.0, height * 0.5, 0.0), length(vec2(width, height)) * 0.5)) {
                    return;
                }
                // The share of the land around it where sand blows: a wall thins out at a desert's edge. Dust storms have none.
                float share = 0.0;
                int kind = FALLS_SAND;
                for (int i = 0; i < 5; i++) {
                    vec2 o = i == 0 ? vec2(0.0) : vec2(float((i & 1) * 2 - 1), float((i >> 1 & 1) * 2 - 1)) * 10.0;
                    int k = stratos_falls(at + o);
                    if (k == FALLS_SAND || k == FALLS_RED_SAND) {
                        // 0.7.3: the color of its center, or else of the first corner with sand. It was the last corner's, so
                        // a wall over a border of desert and badlands flickered between the two.
                        kind = share == 0.0 ? k : kind;
                        share += 0.2;
                    }
                }
                alpha *= share;
                if (alpha < 0.003) {
                    return;
                }
                vec2 side = vec2(-at.y, at.x) / max(dist, 1.0);
                v_Rel = foot + vec3(side.x, 0.0, side.y) * ((v_Uv.x - 0.5) * width) + vec3(0.0, v_Uv.y * height, 0.0);
                v_Color = vec4(SAND_COLORS[kind - FALLS_SAND] * sand_light(vec3(at.x, 0.0, at.y) / max(dist, 1.0)), alpha);
                gl_Position = u_ViewProj * vec4(v_Rel, 1.0);
            }
            """;

    /**
     * Value noise for the folds of walls and veils. 0.8.4: own hash, and the four corners of a cell share its products: the next cell's is one
     * constant more. Changing it: tools/common/hash (how random, how fast).
     */
    static final String WALL_NOISE = """
            float wall_noise(vec2 p) {
                vec2 i = floor(p);
                vec2 f = p - i;
                f = f * f * (3.0 - 2.0 * f);
                uvec2 a = uvec2(ivec2(i)) * uvec2(0xb5d22443u, 0x9074fd09u);
                uvec2 b = a + uvec2(0xb5d22443u, 0x9074fd09u);
                uvec4 n = uvec4(a.x, b.x, a.x, b.x) ^ uvec4(a.y, a.y, b.y, b.y);
                n *= n + 0xefa75a07u;
                vec4 v = vec4(n >> 8u) / 16777216.0;
                v.xy = mix(v.xz, v.yw, f.x);
                return mix(v.x, v.y, f.y);
            }
            """;

    static final String WALL_FRAGMENT = """
            uniform sampler2D u_Depth;
            uniform vec4 u_Lens;   // xy: this projection's untilted depth terms (FrameUniforms.depthM22, depthM32),
                                   // zw: half the size of what is drawn to, in pixels
            in vec2 v_Uv;
            in vec3 v_Rel;
            flat in vec4 v_Color;
            flat in vec2 v_Churn;
            out vec4 fragColor;

            """ + WALL_NOISE + """

            // 0.7.3: the cheap tests first (shape, depth, roof), the noise last. It came first, so every pixel of a sheet paid
            // for it, also behind hills and at the sheet's empty edges. The picture is the same.
            void main() {
                float body = smoothstep(0.0, 0.38, v_Uv.x) * (1.0 - smoothstep(0.62, 1.0, v_Uv.x))
                        * smoothstep(0.0, 0.2, v_Uv.y) * (1.0 - smoothstep(0.25, 1.0, v_Uv.y));
                // Clear the middle of the view, so that what the player looks at stays readable.
                float off = length(gl_FragCoord.xy - u_Lens.zw) / (2.0 * u_Lens.w);
                float a = v_Color.a * body * mix(0.3, 1.0, smoothstep(0.12, 0.42, off));
                if (a < 0.002) {
                    discard;
                }
                float scene = texelFetch(u_Depth, ivec2(gl_FragCoord.xy) * int(u_Wind.w), 0).r;
                float behind = scene >= 1.0 ? 1e4 : u_Lens.y / (scene * 2.0 - 1.0 + u_Lens.x);
                float here = u_Lens.y / (gl_FragCoord.z * 2.0 - 1.0 + u_Lens.x);
                a *= clamp((behind - here) * 0.2, 0.0, 1.0);
                // 0.7.2: not under a roof, so no wall of dust stands in a hall or a cave.
                if (a < 0.002 || u_Wind.z > 0.5 && v_Rel.y + u_Cam.y < atmos_windTop(v_Rel)) {
                    discard;
                }
                vec2 q = v_Uv * vec2(5.0, 3.0) + v_Churn;
                float n = 0.65 * wall_noise(q) + 0.35 * wall_noise(q * 2.3 + 11.0);
                a *= smoothstep(0.1, 0.75, n + 0.25 * body);
                if (a < 0.002) {
                    discard;
                }
                // 0.7.1: dark at the foot and in the folds, light at the crest. One flat color, as in 0.7.0, was the fog's own
                // color, so the walls could not be seen against it.
                float lit = clamp(0.1 + 0.7 * v_Uv.y + 1.3 * (n - 0.5), 0.0, 1.0);
                fragColor = vec4(v_Color.rgb * mix(vec3(0.6, 0.55, 0.48), vec3(1.1, 1.1, 1.08), lit), a);
            }
            """;

    // ---- the haze ----------------------------------------------------------------------------------------------------

    static final String HAZE_VERTEX = """
            uniform mat4 u_InvViewProj;
            out vec3 v_Far;
            flat out vec4 v_Day;   // sand_day: the same for every pixel (0.7.3)
            void main() {
                vec2 f = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2)) * 2.0 - 1.0;
                vec4 end = u_InvViewProj * vec4(f, 1.0, 1.0);
                v_Far = end.xyz / end.w;
                v_Day = sand_day();
                gl_Position = vec4(f, 0.0, 1.0);
            }
            """;

    /**
     * The veil: up to 30% in the distance and the sky at full storm (before the option), 1.4 times that where the view runs
     * through a gust front. Where another mod's fog carries the distance, only its first 32 blocks.
     */
    static final String HAZE_FRAGMENT = """
            uniform sampler2D u_Depth;
            uniform vec4 u_Lens;   // xy: this projection's untilted depth terms
            uniform vec4 u_Haze;   // rgb: the color of what blows here, w: the most it covers
            uniform vec4 u_Reach;  // x: 1 / reach in blocks
            in vec3 v_Far;
            flat in vec4 v_Day;
            out vec4 fragColor;
            void main() {
                float scene = texelFetch(u_Depth, ivec2(gl_FragCoord.xy) * int(u_Wind.w), 0).r;
                float dist = scene >= 1.0 ? 1e4 : max(u_Lens.y / (scene * 2.0 - 1.0 + u_Lens.x), 0.0);
                vec3 dir = normalize(v_Far);
                // How fast the view runs through the fronts, worked out once for the three looks (0.7.3).
                float along = dot(dir.xz, u_Wind.xy) * u_Band.y;
                float band = (sand_front(u_Band.x + along * min(dist, 5.0)) + sand_front(u_Band.x + along * min(dist, 20.0))
                        + sand_front(u_Band.x + along * min(dist, 48.0))) * (1.0 / 3.0);
                float depth = min(dist, mix(1e4, 32.0, u_Band.w));
                float a = u_Haze.w * (1.0 + 0.4 * band) * (1.0 - exp(-depth * u_Reach.x));
                // Half a step of noise, so that so thin a veil shows no bands of 8-bit color. In half size SPREAD adds it.
                a = min(a + (u_Wind.w > 1.5 ? 0.0 : (atmos_ign(gl_FragCoord.xy) - 0.5) * (1.0 / 255.0)), 0.9);
                if (a < 0.003) {
                    discard;
                }
                vec3 color = u_Haze.rgb * v_Day.rgb * sand_glow(dir, v_Day.w);
                fragColor = vec4(mix(color, atmos_FogColor.rgb, 0.5 * u_Band.w), a);
            }
            """;

    // ---- half size -----------------------------------------------------------------------------------------------------

    static final String SPREAD_VERTEX = """
            #version 330 core
            void main() {
                gl_Position = vec4(vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2)) * 2.0 - 1.0, 0.0, 1.0);
            }
            """;

    /**
     * Puts walls and haze, drawn in half size, over the scene (0.7.3). They are soft everywhere but at the outlines of what
     * stands before them, so each pixel takes the ones of its four neighbors that lie about as deep as it does.
     */
    static final String SPREAD_FRAGMENT = """
            uniform sampler2D u_Low;    // color times cover, cover
            uniform sampler2D u_Depth;
            uniform vec2 u_Lens;        // this projection's untilted depth terms
            out vec4 fragColor;
            void main() {
                ivec2 size = textureSize(u_Low, 0);
                vec2 at = gl_FragCoord.xy * 0.5 - 0.5;
                ivec2 q = ivec2(floor(at));
                ivec2 a = max(q, ivec2(0));
                ivec2 b = min(q + 1, size - 1);
                // Nearness, 1 at the eye to 0 far away, half at 24 blocks: a step in it is a step in how much haze shows.
                // The four pixels are the ones whose depth walls and haze read (u_Wind.w).
                vec4 z = vec4(texelFetch(u_Depth, a * 2, 0).r, texelFetch(u_Depth, ivec2(b.x, a.y) * 2, 0).r,
                        texelFetch(u_Depth, ivec2(a.x, b.y) * 2, 0).r, texelFetch(u_Depth, b * 2, 0).r) * 2.0 - 1.0 + u_Lens.x;
                float own = texelFetch(u_Depth, ivec2(gl_FragCoord.xy), 0).r * 2.0 - 1.0 + u_Lens.x;
                float k = u_Lens.y * (1.0 / 24.0);
                vec4 off = abs(z / (z + k) - own / (own + k));
                vec4 c;
                if (max(max(off.x, off.y), max(off.z, off.w)) < 0.02) {
                    // All as deep as this pixel, as nearly everywhere: one filtered read.
                    c = textureLod(u_Low, gl_FragCoord.xy * 0.5 / vec2(size), 0.0);
                } else {
                    vec2 f = at - vec2(q);
                    vec4 w = vec4((1.0 - f.x) * (1.0 - f.y), f.x * (1.0 - f.y), (1.0 - f.x) * f.y, f.x * f.y) * max(1.0 - 16.0 * off, 0.0);
                    float sum = dot(w, vec4(1.0));
                    if (sum < 0.02) {
                        // None as deep as this pixel (a post, a leaf): the nearest to it.
                        float best = min(min(off.x, off.y), min(off.z, off.w));
                        w = vec4(lessThanEqual(off, vec4(best)));
                        sum = dot(w, vec4(1.0));
                    }
                    c = (texelFetch(u_Low, a, 0) * w.x + texelFetch(u_Low, ivec2(b.x, a.y), 0) * w.y
                            + texelFetch(u_Low, ivec2(a.x, b.y), 0) * w.z + texelFetch(u_Low, b, 0) * w.w) / sum;
                }
                // Half a step of noise against bands of 8-bit color, as the haze has in full size.
                fragColor = c.a > 0.0 ? c + vec4(vec3((atmos_ign(gl_FragCoord.xy) - 0.5) * (1.0 / 255.0)), 0.0) : vec4(0.0);
            }
            """;
}
