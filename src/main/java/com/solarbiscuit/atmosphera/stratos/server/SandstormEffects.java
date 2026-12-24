package com.solarbiscuit.atmosphera.stratos.server;

import com.solarbiscuit.atmosphera.lib.util.AtmosMath;
import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import com.solarbiscuit.atmosphera.lib.world.SandRule;
import com.solarbiscuit.atmosphera.lib.world.Weather;
import com.solarbiscuit.atmosphera.stratos.Blizzard;
import com.solarbiscuit.atmosphera.stratos.Sandstorm;
import com.solarbiscuit.atmosphera.stratos.Stratos;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * Sandstorm effects (0.4.0, server setting {@code weather.sandstorm_effects}, on by default): while a rain spell is a
 * sandstorm where a player stands (dry sandy land under open sky, {@link SandRule}), walking into the wind slows
 * them a little (up to 12% at a full storm, a transient movement-speed modifier), and hostile mobs within 64 blocks of
 * them lose part of their follow range (up to 40%), so they find players later in the blowing sand. 0.7.0: dust storms do
 * half of it, both grow with the wind, and the strength rises over about 5 s as the client's does. No damage, no
 * blindness; nothing is saved (transient modifiers), and everything comes off when the storm ends, the player leaves
 * it, or the setting is turned off. Checked every 10 ticks.
 * <p>
 * 0.8.0: with {@code weather.blizzard_effects} (off by default) walking into the wind of a blizzard is slowed the same way, where
 * it snows on a player under open sky. Only the slowdown: mobs keep their range.
 * <p>
 * Server thread only: the static working sets below are reused by each level's tick in turn.
 */
public final class SandstormEffects {
    private static final UUID SLOW = UUID.fromString("6f3c1d2e-8a4b-4c5d-9e7f-0a1b2c3d4e5f");
    private static final UUID SENSE = UUID.fromString("7a4d2e3f-9b5c-4d6e-8f70-1b2c3d4e5f60");
    private static final String NAME = "Stratos sandstorm";
    /** Seconds the strength takes to rise and to settle (the client's, {@code SandstormPass}), and between two checks. */
    private static final float RISE = 5f;
    private static final float SETTLE = 2f;
    private static final float CHECK = 0.5f;

    /** What is kept of a level between checks (0.7.0: in one place, and dropped when the level unloads, AP-S5). */
    private static final class Storm {
        /**
         * Each player's position at the last check (0.4.2: per level; one map for all was pruned by the Nether's and the
         * End's ticks to their own players, so the slowdown never applied).
         */
        final Map<UUID, Vec3> last = new HashMap<>();
        final Set<LivingEntity> affected = Collections.newSetFromMap(new WeakHashMap<>());
        /** 0.7.0 (D8): eased; it jumped to the kind's full strength when a spell began. */
        float strength;
        /** 0.8.0: the blizzard's, eased the same way; 0 while its setting is off. */
        float blizzard;
        boolean logged;
        boolean blizzardLogged;
        /**
         * 0.5.5: whether the last check could have set a modifier. A level with no storm and none set is not walked; after
         * a storm, one more check takes everything off.
         */
        boolean active;
    }

    private static final Map<ResourceKey<Level>, Storm> STORMS = new HashMap<>();
    private static final Set<LivingEntity> KEEP = new HashSet<>();
    private static final Set<UUID> SEEN = new HashSet<>();
    private static final WindVector WIND = new WindVector();
    /** 0.5.2 (PF-STR-4): the storm players' 64-block boxes this pass; merged into one query per group of players. */
    private static final java.util.List<net.minecraft.world.phys.AABB> BOXES = new java.util.ArrayList<>();
    private static int[] group = new int[8];
    /** Each box's share of follow range lost, from its player's storm and wind. */
    private static double[] loss = new double[8];

    private SandstormEffects() {
    }

    public static void register() {
        MinecraftForge.EVENT_BUS.addListener((TickEvent.LevelTickEvent e) -> {
            if (e.phase == TickEvent.Phase.END && e.side.isServer() && e.level instanceof ServerLevel level
                    && level.getGameTime() % 10L == 0L) {
                try {
                    tick(level);
                } finally {
                    // 0.7.3: also when the check fails half way: the lists hold mobs, and through them their level.
                    KEEP.clear();
                    SEEN.clear();
                    BOXES.clear();
                }
            }
        });
        // 0.5.5: a player who leaves a storm through a portal loses its slowdown (the new level may never check them).
        MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.entity.player.PlayerEvent.PlayerChangedDimensionEvent e) -> {
            if (e.getEntity() instanceof ServerPlayer player) {
                apply(player, Attributes.MOVEMENT_SPEED, SLOW, 0.0);
            }
        });
        // 0.4.2: nothing carries over to the next world started in the same game (singleplayer), 0.7.0: nor stays for a
        // dimension that a mod unloads.
        MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.server.ServerStoppedEvent e) -> STORMS.clear());
        MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.level.LevelEvent.Unload e) -> {
            if (e.getLevel() instanceof ServerLevel level) {
                STORMS.remove(level.dimension());
            }
        });
    }

    private static void tick(ServerLevel level) {
        boolean on = StratosServerConfig.loaded() && StratosServerConfig.sandstormEffects.get();
        boolean snowOn = StratosServerConfig.loaded() && StratosServerConfig.blizzardEffects.get();
        Storm storm = STORMS.get(level.dimension());
        float target = 0f;
        float snowTarget = 0f;
        if ((on || snowOn) && level.isRaining() && level.dimensionType().hasSkyLight()) {
            Weather.State state = Weather.published(level.dimension());
            float rain = Math.min(1f, level.getRainLevel(1f));
            target = on ? (state != null ? Sandstorm.strength(state.type()) : 0.75f) * rain : 0f;
            // Without the weather model a thunderstorm is a blizzard.
            snowTarget = snowOn ? (state != null ? Blizzard.strength(state.type()) : level.getThunderLevel(1f)) * rain : 0f;
        }
        if (storm == null) {
            if (target <= 0.01f && snowTarget <= 0.01f) {
                return;
            }
            storm = new Storm();
            STORMS.put(level.dimension(), storm);
        }
        storm.strength = on ? AtmosMath.approach(storm.strength, target, CHECK, target > storm.strength ? RISE : SETTLE) : 0f;
        storm.blizzard = snowOn
                ? AtmosMath.approach(storm.blizzard, snowTarget, CHECK, snowTarget > storm.blizzard ? RISE : SETTLE) : 0f;
        float strength = storm.strength;
        float blizzard = storm.blizzard;
        if (strength <= 0.01f && blizzard <= 0.01f) {
            if (!storm.active) {
                return;
            }
            storm.active = false;
            // the clean-up check: no player is in a storm, so every modifier comes off below
        } else if (!storm.active) {
            storm.active = true;
            // positions from before the storm would make a first step of any length
            storm.last.clear();
        }
        Set<LivingEntity> keep = KEEP;
        Set<UUID> seen = SEEN;
        boolean any = false;
        boolean anySnow = false;
        for (ServerPlayer player : level.players()) {
            seen.add(player.getUUID());
            BlockPos pos = player.blockPosition();
            boolean outside = !player.isSpectator() && level.canSeeSky(pos.above());
            float effect = strength > 0.01f && outside ? strength * Sandstorm.effect(SandRule.sandAt(level, pos)) : 0f;
            // Sand and snow never fall in the same place: sand needs a biome without precipitation.
            float snow = blizzard > 0.01f && outside && effect == 0f
                    && level.getBiome(pos).value().getPrecipitationAt(pos) == Biome.Precipitation.SNOW ? blizzard : 0f;
            Vec3 now = player.position();
            Vec3 last = storm.last.put(player.getUUID(), now);
            double slow = 0.0;
            if (effect > 0f || snow > 0f) {
                any |= effect > 0f;
                anySnow |= snow > 0f;
                Wind.sample(level, now.x, now.y, now.z, 1f, WIND);
                if (last != null) {
                    double dx = now.x - last.x;
                    double dz = now.z - last.z;
                    double len = Math.sqrt(dx * dx + dz * dz);
                    if (len > 0.05) {
                        // Into the wind: the walk's direction against the direction the wind blows towards.
                        double into = -(dx * WIND.dirX + dz * WIND.dirZ) / len;
                        slow = Sandstorm.slowdown(Math.max(effect, snow), into, WIND.strength);
                    }
                }
            }
            if (effect > 0f) {
                if (loss.length == BOXES.size()) {
                    loss = java.util.Arrays.copyOf(loss, loss.length * 2);
                }
                loss[BOXES.size()] = Sandstorm.senseLoss(effect, WIND.strength);
                BOXES.add(player.getBoundingBox().inflate(64.0));
            }
            apply(player, Attributes.MOVEMENT_SPEED, SLOW, slow);
        }
        senseMonsters(level, keep);
        storm.last.keySet().retainAll(seen);
        Set<LivingEntity> previous = storm.affected;
        for (LivingEntity entity : previous) {
            if (!keep.contains(entity)) {
                apply(entity, Attributes.FOLLOW_RANGE, SENSE, 0.0);
            }
        }
        previous.clear();
        previous.addAll(keep);
        if (any != storm.logged) {
            storm.logged = any;
            Stratos.LOGGER.info("[sandstorm] {}: effects {} (strength {})", level.dimension().location(), any ? "on" : "off",
                    String.format(java.util.Locale.ROOT, "%.2f", strength));
        }
        if (anySnow != storm.blizzardLogged) {
            storm.blizzardLogged = anySnow;
            Stratos.LOGGER.info("[blizzard] {}: effects {} (strength {})", level.dimension().location(), anySnow ? "on" : "off",
                    String.format(java.util.Locale.ROOT, "%.2f", blizzard));
        }
    }

    /**
     * Monsters within 64 blocks of a storm player lose sense range. 0.5.2 (PF-STR-4): players whose boxes overlap share
     * one entity query over the union of their boxes (was one query a player, so a group of players searched the same
     * sections again and again); a monster counts only if it is inside one of the players' own boxes, as before.
     * 0.7.0: near several players it takes the strongest storm among them.
     */
    private static void senseMonsters(ServerLevel level, Set<LivingEntity> keep) {
        int n = BOXES.size();
        if (n == 0) {
            return;
        }
        if (group.length < n) {
            group = new int[n];
        }
        java.util.Arrays.fill(group, 0, n, -1);
        for (int i = 0; i < n; i++) {
            if (group[i] >= 0) {
                continue;
            }
            group[i] = i;
            net.minecraft.world.phys.AABB union = BOXES.get(i);
            boolean grew = true;
            while (grew) {
                grew = false;
                for (int j = i + 1; j < n; j++) {
                    if (group[j] < 0 && union.intersects(BOXES.get(j))) {
                        group[j] = i;
                        union = union.minmax(BOXES.get(j));
                        grew = true;
                    }
                }
            }
            for (Monster monster : level.getEntitiesOfClass(Monster.class, union)) {
                double most = strongest(monster.getBoundingBox(), i, n);
                // 0.4.2: a mob near two players is set once.
                if (most < 0.0 && keep.add(monster)) {
                    apply(monster, Attributes.FOLLOW_RANGE, SENSE, most);
                }
            }
        }
    }

    /** The greatest loss among a group's players whose box holds this one, 0 when none does. */
    private static double strongest(net.minecraft.world.phys.AABB box, int g, int n) {
        double most = 0.0;
        for (int j = g; j < n; j++) {
            if (group[j] == g && loss[j] < most && BOXES.get(j).intersects(box)) {
                most = loss[j];
            }
        }
        return most;
    }

    /** Sets (or removes, for 0) this mod's transient modifier on an attribute, touching it only when it changes. */
    private static void apply(LivingEntity entity, Attribute attribute, UUID id, double amount) {
        AttributeInstance instance = entity.getAttribute(attribute);
        if (instance == null) {
            return;
        }
        AttributeModifier current = instance.getModifier(id);
        if (Math.abs(amount) < 1e-3) {
            if (current != null) {
                instance.removeModifier(id);
            }
            return;
        }
        if (current != null && Math.abs(current.getAmount() - amount) < 1e-3) {
            return;
        }
        if (current != null) {
            instance.removeModifier(id);
        }
        instance.addTransientModifier(new AttributeModifier(id, NAME, amount, AttributeModifier.Operation.MULTIPLY_TOTAL));
    }
}
