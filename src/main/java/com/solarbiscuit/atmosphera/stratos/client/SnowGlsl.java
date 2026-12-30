package com.solarbiscuit.atmosphera.stratos.client;

/**
 * The snow's shaders (0.8.0), drawn by {@link SnowPass}: the flakes of every style, and the veils of a blizzard. They come after
 * the lib's header, the column field, {@link PrecipitationMap#GLSL} and {@link SandGlsl#COMMON} (light, gust fronts); the haze is
 * the sandstorm's ({@link SoftLayer}) in white.
 */
final class SnowGlsl {
    private SnowGlsl() {
    }

    /** Style numbers in the shaders: {@link SnowStyle}'s order, then the ice crystals of a clear morning. */
    static final int DIAMOND_DUST = 5;

    private static final String PLACES = """
            uniform mat4 u_ViewProj;
            uniform vec4 u_Drift;  // xz: how far the wind has carried the snow, y: how far it has fallen (blocks, wrapped at
                                   // 3840), w: how much longer than wide a flake is drawn along its way
            uniform vec4 u_Cull;   // xy: clip units per block across and up the screen, z: opacity, w: clip units per pixel
            uniform vec4 u_Flake;  // x: size, y: sway, z: how strong the bursts are, w: lean (blocks sideways per block of fall)
            uint snow_hash(uint x) {
                x ^= x >> 16; x *= 0x7feb352du; x ^= x >> 15; x *= 0x846ca68bu; x ^= x >> 16;
                return x;
            }
            float snow_unit(uint h) {
                return float(h >> 8) / 16777216.0;
            }
            const vec4 SNOW_NOWHERE = vec4(2.0, 2.0, 2.0, 1.0);
            """;

    /**
     * Flakes from gl_InstanceID alone. Each has a fixed place in a box that repeats in all three directions, so it stays where it
     * is in the world when the camera walks, jumps or flies. Drift and fall share one factor per flake: they all fall along the
     * same slant, and no change of wind, pace or option moves a flake at once.
     */
    static final String FLAKE_VERTEX = PLACES + """
            uniform vec4 u_Ends;   // xy: the first flake of the second and third box, z: blocks kept clear round the eye,
                                   // w: 1 = lamps light the flakes
            uniform vec4 u_Style;  // x: style (0 Stratos, 1 Pixel, 2 Crystal, 3 Storybook, 4 Powder, 5 diamond dust),
                                   // y: 1 = eddies in the gusts, z: how far the part of the snow that is drawn is moved up, in
                                   // box heights (over the ground half of it would be in the ground); the flakes do not move
            out vec2 v_Uv;
            flat out vec4 v_Color;
            flat out vec4 v_Shape; // x: style, y: 0 to 1, different for each flake, z: 0 a point to 1 every detail

            // Width and height (Snowfall.BOXES), and how much larger the flakes of the outer boxes are.
            const vec3 SNOW_BOX[3] = vec3[3](vec3(24.0, 24.0, 1.0), vec3(48.0, 32.0, 1.25), vec3(96.0, 48.0, 1.8));

            void main() {
                uint id = uint(gl_InstanceID);
                vec3 box = SNOW_BOX[float(id) < u_Ends.x ? 0 : float(id) < u_Ends.y ? 1 : 2];
                bool dust = u_Style.x > 4.5;
                uint h = snow_hash(id * 2654435761u + 29u);
                vec3 p = vec3(snow_unit(h), snow_unit(snow_hash(h)), snow_unit(snow_hash(h + 1u))) * box.xyx;
                // 0.75 to 1.25 times the drift in steps of 1/8 (SandMotion.DRIFT_WRAP).
                float k = 0.75 + 0.125 * floor(snow_unit(snow_hash(h + 2u)) * 4.999);
                vec3 c = p + vec3(u_Drift.x, -u_Drift.y, u_Drift.z) * k - u_Cam.xyz;
                float lift = u_Style.z * box.y;
                c.y -= lift;
                c = mod(c + 0.5 * box.xyx, box.xyx) - 0.5 * box.xyx;

                v_Uv = vec2(float(gl_VertexID & 1), float((gl_VertexID >> 1) & 1)) * 2.0 - 1.0;
                v_Color = vec4(0.0);
                v_Shape = vec4(u_Style.x, snow_unit(snow_hash(h + 7u)), 0.0, 0.0);
                gl_Position = SNOW_NOWHERE;

                // The cheap reasons not to be drawn first: the box's edge, and flakes that rest between two gusts.
                float lively = (1.0 - smoothstep(0.7, 0.98, length(c.xz) * 2.0 / box.x))
                        * (1.0 - smoothstep(0.7, 0.98, abs(c.y) * 2.0 / box.y));
                c.y += lift;
                float front = dust ? 0.0 : sand_band(c.xz);
                float burst = front * u_Flake.z;
                lively *= clamp((1.06 - 0.3 * min(u_Flake.z, 1.0) * (1.0 - front) - snow_unit(snow_hash(h + 3u))) * 10.0, 0.0, 1.0);
                if (lively * u_Cull.z < 0.004) {
                    return;
                }

                // Flutter: two circles of different pace (0.4 to 1 and 1 to 1.9 radians a second, whole cycles an hour).
                float t = u_Cam.w;
                float a = float(h & 1023u) * 0.0061359;
                float w1 = (229.0 + floor(344.0 * snow_unit(snow_hash(h + 4u)))) * SAND_HOUR;
                float w2 = (573.0 + floor(516.0 * snow_unit(snow_hash(h + 5u)))) * SAND_HOUR;
                c.xz += (vec2(sin(t * w1 + a), cos(t * w1 + a * 1.3)) + 0.45 * vec2(cos(t * w2 + a * 2.1), sin(t * w2 + a)))
                        * (0.22 * u_Flake.y);
                // Bursts: in a gust front the flakes of a 12-block patch swirl round together, and the patch goes with the wind.
                if (u_Style.y > 0.5 && burst > 0.01) {
                    ivec2 cell = ivec2(floor(p.xz * (1.0 / 12.0)));
                    uint ch = snow_hash(uint(cell.x * 31 + cell.y * 131) + uint(box.x));
                    float cw = (430.0 + floor(400.0 * snow_unit(ch))) * SAND_HOUR;
                    float turn = t * ((ch & 1u) == 0u ? cw : -cw) + snow_unit(snow_hash(ch)) * 6.2831853 + a * 0.3;
                    c += vec3(cos(turn), 0.4 * sin(turn * 2.0), sin(turn)) * (burst * (0.3 + 1.1 * snow_unit(snow_hash(h + 6u))));
                }

                float dist = max(length(c), 1e-3);
                float alpha = lively * u_Cull.z * smoothstep(u_Ends.z, u_Ends.z + 1.5, dist);
                float grow = snow_unit(snow_hash(h + 8u));
                float radius = 0.045 * u_Flake.x * box.z * (0.6 + 0.9 * grow * grow) * (1.0 + 0.25 * burst);
                vec4 clip = u_ViewProj * vec4(c, 1.0);
                // Never smaller than a pixel and a half across: it is drawn fainter instead, so far snow does not flicker.
                float pixel = max(clip.w, 0.0) * u_Cull.w / u_Cull.y;
                float drawn = max(radius, 0.75 * pixel);
                alpha *= clamp(radius * radius / (drawn * drawn), 0.3, 1.0);
                float around = drawn * 3.0;
                if (alpha < 0.004 || abs(clip.x) > clip.w + around * (u_Cull.x + 1.0)
                        || abs(clip.y) > clip.w + around * (u_Cull.y + 1.0)) {
                    return;
                }
                // Snow, by the column's snow line. The lookup is shifted by up to 1.5 blocks per flake, so the map's 4-block
                // edge is not a line.
                if (!dust) {
                    vec2 shift = (vec2(snow_unit(snow_hash(h + 9u)), snow_unit(snow_hash(h + 10u))) - 0.5) * 3.0;
                    if (snow_unit(snow_hash(h + 11u)) >= stratos_snowShare(c.xz + shift, u_Cam.y + c.y)) {
                        return;
                    }
                }
                if (u_Wind.z > 0.5) {
                    float top = atmos_rainTop(c);
                    if (top > ATMOS_NO_COLUMN && c.y + u_Cam.y < top) {
                        return;
                    }
                }

                v_Shape.z = smoothstep(2.5, 7.0, drawn / max(pixel, 1e-5));
                vec3 view = c / dist;
                vec2 q = v_Uv;
                vec3 side;
                vec3 along;
                if (u_Drift.w > 0.01) {
                    vec3 way = normalize(vec3(u_Wind.x * u_Flake.w, -1.0, u_Wind.y * u_Flake.w));
                    vec3 cr = cross(view, way);
                    float across = length(cr);
                    side = across > 0.02 ? cr / across : normalize(cross(view, vec3(0.0, 0.0, 1.0)) + vec3(1e-4, 0.0, 0.0));
                    along = cross(side, view);
                    q.y *= 1.0 + u_Drift.w * across;
                } else {
                    side = normalize(cross(view, vec3(0.0, 1.0, 0.0)) + vec3(1e-4, 0.0, 0.0));
                    along = cross(side, view);
                    if (u_Style.x != 1.0) {
                        // Turns slowly, one way or the other.
                        float r = a * 3.0 + t * ((h & 1u) == 0u ? w1 : -w1);
                        q = mat2(cos(r), sin(r), -sin(r), cos(r)) * q;
                    }
                }

                vec4 day = sand_day();
                vec3 color = vec3(0.94, 0.97, 1.0) * day.rgb * sand_glow(view, day.w);
                if (u_Style.x == 2.0 || dust) {
                    // A crystal's face catches the sun for a moment now and then.
                    float sun = day.w * clamp(atmos_SunDir.w, 0.0, 1.0);
                    float glint = pow(max(sin(t * w2 + a * 7.0), 0.0), dust ? 7.0 : 24.0) * sun;
                    color += atmos_SunColor.rgb * glint * (dust ? 0.6 : 0.5);
                    alpha *= dust ? glint : 1.0;
                }
                if (u_Ends.w > 0.5 && !dust) {
                    float lamp = clamp(stratos_lampLight(c.xz), 0.0, 1.0);
                    color += vec3(1.0, 0.78, 0.52) * (lamp * lamp * 0.85);
                }
                v_Color = vec4(min(color, vec3(1.0)), alpha);
                gl_Position = u_ViewProj * vec4(c + (side * q.x + along * q.y) * drawn, 1.0);
            }
            """;

    /** One flake. The depth test is the hardware's. */
    static final String FLAKE_FRAGMENT = """
            #version 330 core
            uniform sampler2D u_Sprites; // 8 shapes of 16x16 (SnowSprites)
            in vec2 v_Uv;
            flat in vec4 v_Color;
            flat in vec4 v_Shape;
            out vec4 fragColor;

            // The angle of a point; GLSL leaves atan(0, 0) open (0.8.5). A flake's middle looks the same at every angle.
            float snow_angle(vec2 p) {
                return p == vec2(0.0) ? 0.0 : atan(p.y, p.x);
            }

            // How far a point is from the arm of a crystal, both folded into one of its twelve halves.
            float snow_arm(vec2 p, float at, float reach) {
                // A side branch leaves the arm at 60 degrees.
                vec2 d = p - vec2(at, 0.0);
                float l = clamp(dot(d, vec2(0.5, 0.8660254)), 0.0, reach);
                return length(d - vec2(0.5, 0.8660254) * l);
            }

            void main() {
                float r = length(v_Uv);
                float detail = v_Shape.z;
                float seed = v_Shape.y;
                int style = int(v_Shape.x + 0.5);
                float a;
                if (style == 1) {
                    vec2 m = abs(v_Uv);
                    a = max(m.x, m.y) < 0.6 ? 0.85 : 0.0;
                    if (detail > 0.3) {
                        ivec2 t = ivec2(clamp((v_Uv * 0.5 + 0.5) * 16.0, 0.0, 15.0));
                        a = texelFetch(u_Sprites, ivec2(int(seed * 7.999) * 16 + t.x, t.y), 0).r;
                    }
                } else if (style == 2) {
                    a = smoothstep(0.75, 0.1, r);
                    if (detail > 0.0) {
                        float sector = 1.0471976;
                        float at = abs(mod(snow_angle(v_Uv) + 0.5 * sector, sector) - 0.5 * sector);
                        vec2 p = r * vec2(cos(at), sin(at));
                        float d = max(p.y, p.x - 0.95);
                        d = min(d, snow_arm(p, 0.4 + 0.12 * seed, 0.26));
                        d = min(d, snow_arm(p, 0.68, 0.17));
                        d = min(d, max(p.x - (0.16 + 0.12 * seed), 0.0));
                        a = mix(a, smoothstep(0.1, 0.035, d), detail);
                    }
                } else if (style == 3) {
                    // Round and woolly: two waves that do not add up to a star.
                    float at = snow_angle(v_Uv);
                    float lumps = detail * (0.06 * sin(at * 3.0 + seed * 6.2831853) + 0.04 * sin(at * 8.0 - seed * 23.0));
                    a = smoothstep(0.95, 0.35, r * (1.05 + lumps));
                } else {
                    float lumps = 0.0;
                    if (style == 0 && detail > 0.0) {
                        float at = snow_angle(v_Uv);
                        lumps = detail * (0.12 * sin(at * 3.0 + seed * 6.2831853) + 0.08 * sin(at * 5.0 - seed * 17.0));
                    }
                    a = smoothstep(1.0, 0.25, r * (1.0 + lumps));
                }
                a *= v_Color.a;
                if (a < 0.004) {
                    discard;
                }
                fragColor = vec4(v_Color.rgb, a);
            }
            """;

    /**
     * Veils: soft sheets of snow 14 to 48 blocks out that go with the wind, 96 blocks from repeating. Only where it snows, and
     * strongest in the gust fronts.
     */
    static final String VEIL_VERTEX = PLACES + """
            out vec2 v_Uv;
            out vec3 v_Rel;
            flat out vec4 v_Color;
            flat out vec3 v_Churn;
            flat out float v_Roof;

            void main() {
                uint h = snow_hash(uint(gl_InstanceID) * 2654435761u + 133u);
                vec3 p = vec3(snow_unit(h), snow_unit(snow_hash(h)), snow_unit(snow_hash(h + 1u))) * vec3(96.0, 1.0, 96.0);
                vec2 at = mod(p.xz + u_Drift.xz - u_Cam.xz + 48.0, 96.0) - 48.0;
                float dist = length(at);
                v_Uv = vec2(float(gl_VertexID & 1), float((gl_VertexID >> 1) & 1));
                v_Rel = vec3(0.0);
                v_Roof = ATMOS_NO_COLUMN;
                v_Color = vec4(0.0);
                float seed = snow_unit(snow_hash(h + 2u));
                // The snow in a veil falls: its pattern runs down. It does not repeat, so it has a count of its own (here
                // u_Flake.y) that wraps only after many hours.
                v_Churn = vec3(seed * 64.0, u_Flake.y * 0.15, u_Flake.w * sign(dot(vec2(-at.y, at.x), u_Wind.xy)));
                gl_Position = SNOW_NOWHERE;
                float alpha = u_Cull.z * smoothstep(12.0, 24.0, dist) * (1.0 - smoothstep(38.0, 47.0, dist))
                        * mix(0.4, 1.0, sand_band(at));
                if (alpha < 0.003) {
                    return;
                }
                float width = 20.0 + 14.0 * seed;
                float height = 14.0 + 10.0 * p.y;
                vec3 foot = vec3(at.x, -0.45 * height + 4.0 * (p.y - 0.5), at.y);
                vec4 clip = u_ViewProj * vec4(foot + vec3(0.0, 0.5 * height, 0.0), 1.0);
                float around = 0.5 * length(vec2(width, height));
                if (abs(clip.x) > clip.w + around * (u_Cull.x + 1.0) || abs(clip.y) > clip.w + around * (u_Cull.y + 1.0)) {
                    return;
                }
                alpha *= max(stratos_snowShare(at, u_Cam.y), 0.0);
                if (alpha < 0.003) {
                    return;
                }
                vec2 side = vec2(-at.y, at.x) / max(dist, 1.0);
                v_Rel = foot + vec3(side.x, 0.0, side.y) * ((v_Uv.x - 0.5) * width) + vec3(0.0, v_Uv.y * height, 0.0);
                // 0.8.1: the highest roof along the sheet, read every 2 blocks: above it no pixel has to look for one.
                if (u_Wind.z > 0.5) {
                    for (int i = 0; i <= 16; i++) {
                        v_Roof = max(v_Roof, atmos_windTop(foot + vec3(side.x, 0.0, side.y) * ((float(i) / 16.0 - 0.5) * width)));
                    }
                }
                v_Color = vec4(vec3(0.9, 0.93, 0.97) * sand_light(vec3(at.x, 0.0, at.y) / max(dist, 1.0)), alpha);
                gl_Position = u_ViewProj * vec4(v_Rel, 1.0);
            }
            """;

    static final String VEIL_FRAGMENT = """
            uniform sampler2D u_Depth;
            uniform vec4 u_Lens;   // xy: this projection's untilted depth terms, zw: half the size of what is drawn to
            in vec2 v_Uv;
            in vec3 v_Rel;
            flat in vec4 v_Color;
            flat in vec3 v_Churn;  // x: seed, y: how far the pattern has fallen, z: its lean across the sheet
            flat in float v_Roof;  // the highest roof along the sheet (world height)
            out vec4 fragColor;

            """ + SandGlsl.WALL_NOISE + """

            void main() {
                float body = smoothstep(0.0, 0.35, v_Uv.x) * (1.0 - smoothstep(0.65, 1.0, v_Uv.x))
                        * smoothstep(0.0, 0.3, v_Uv.y) * (1.0 - smoothstep(0.6, 1.0, v_Uv.y));
                // Clear the middle of the view, so that what the player looks at stays readable.
                float off = length(gl_FragCoord.xy - u_Lens.zw) / (2.0 * u_Lens.w);
                float a = v_Color.a * body * mix(0.25, 1.0, smoothstep(0.1, 0.42, off));
                // 0.8.1: under 0.01 a veil changes no color by a whole step of 255.
                if (a < 0.01) {
                    discard;
                }
                float scene = texelFetch(u_Depth, ivec2(gl_FragCoord.xy) * int(u_Wind.w), 0).r;
                float behind = scene >= 1.0 ? 1e4 : u_Lens.y / (scene * 2.0 - 1.0 + u_Lens.x);
                float here = u_Lens.y / (gl_FragCoord.z * 2.0 - 1.0 + u_Lens.x);
                a *= clamp((behind - here) * 0.25, 0.0, 1.0);
                float y = v_Rel.y + u_Cam.y;
                if (a < 0.008 || y < v_Roof && y < atmos_windTop(v_Rel)) {
                    discard;
                }
                // Streaks along the fall: the pattern is four times as long as wide and leans as the flakes do.
                vec2 q = v_Uv * vec2(26.0, 18.0);
                q = vec2((q.x + v_Churn.z * q.y) * 0.55, q.y * 0.14 + v_Churn.y) + v_Churn.x;
                // 0.8.1: one noise, a little finer; the second cost as much as the first and hardly showed in a sheet this thin.
                fragColor = vec4(v_Color.rgb, a * smoothstep(0.15, 0.9, wall_noise(q * vec2(1.6, 1.4))));
            }
            """;
}
