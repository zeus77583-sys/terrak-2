package com.plasma;

import com.mojang.serialization.Codec;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.particle.v1.FabricParticleTypes;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.passive.IronGolemEntity;
import net.minecraft.entity.passive.WolfEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.projectile.ArrowEntity;
import net.minecraft.entity.projectile.PersistentProjectileEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemGroups;
import net.minecraft.item.ItemStack;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.particle.SimpleParticleType;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.tag.DamageTypeTags;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Tercer personaje: Oscuridad. */
public class Oscuridad {
    public static final AttachmentType<Boolean> ACTIVE = AttachmentRegistry.<Boolean>builder()
            .persistent(Codec.BOOL)
            .copyOnDeath()
            .initializer(() -> false)
            .buildAndRegister(Identifier.of(PlasmaMod.MOD_ID, "oscuridad"));

    public static final Map<OscuridadAbility, Item> ITEMS = new EnumMap<>(OscuridadAbility.class);
    /** Letras de la mesa de encantamiento (usa las texturas sga_*.png). */
    public static final SimpleParticleType LETRAS = FabricParticleTypes.simple();

    private static final float FIRE_MULTIPLIER = 2f; // el fuego le hace el doble de daño
    private static boolean FIRE_REAPPLY = false;

    private record Possess(UUID target, ServerWorld world, Vec3d origin, float yaw, float pitch,
                           GameMode prev, int endTick) {}
    private record Rain(UUID who, ServerWorld world, Vec3d center, int endTick) {}
    private record Summoned(LivingEntity mob, int endTick) {}

    private static final Map<UUID, Possess> POSSESS = new HashMap<>();
    private static final List<Rain> RAIN = new ArrayList<>();
    private static final List<Summoned> SUMMONED = new ArrayList<>();
    private static final Map<UUID, int[]> DASH = new HashMap<>(); // {usos, último tick}

    public static boolean isOscuridad(PlayerEntity p) {
        return p.getAttachedOrCreate(ACTIVE);
    }

    public static boolean isOscItem(ItemStack s) {
        for (Item it : ITEMS.values()) {
            if (s.isOf(it)) return true;
        }
        return false;
    }

    public static void init() {
        for (OscuridadAbility a : OscuridadAbility.values()) {
            ITEMS.put(a, Registry.register(Registries.ITEM, Identifier.of(PlasmaMod.MOD_ID, a.id),
                    new OscuridadItem(new Item.Settings().maxCount(1), a)));
        }
        Registry.register(Registries.PARTICLE_TYPE, Identifier.of(PlasmaMod.MOD_ID, "letras"), LETRAS);
        ItemGroupEvents.modifyEntriesEvent(ItemGroups.COMBAT).register(e -> ITEMS.values().forEach(e::add));

        // /oscuridad (alterna) · /oscuridad on · /oscuridad off
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) ->
                dispatcher.register(CommandManager.literal("oscuridad")
                        .requires(src -> true)
                        .executes(ctx -> runCommand(ctx.getSource(), 0))
                        .then(CommandManager.literal("on").executes(ctx -> runCommand(ctx.getSource(), 1)))
                        .then(CommandManager.literal("off").executes(ctx -> runCommand(ctx.getSource(), 2)))));

        // El fuego le hace más daño (el doble)
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (FIRE_REAPPLY) return true;
            if (amount > 0 && entity instanceof ServerPlayerEntity p && isOscuridad(p)
                    && source.isIn(DamageTypeTags.IS_FIRE)) {
                FIRE_REAPPLY = true;
                try {
                    p.damage(source, amount * FIRE_MULTIPLIER);
                } finally {
                    FIRE_REAPPLY = false;
                }
                return false;
            }
            return true;
        });

        // los ítems no se caen al morir: se devuelven al reaparecer
        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            if (entity instanceof ServerPlayerEntity p && isOscuridad(p)) {
                endPossession(p);
                p.getInventory().remove(Oscuridad::isOscItem, Integer.MAX_VALUE, p.getInventory());
            }
            return true;
        });
        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> {
            DASH.remove(newPlayer.getUuid());
            if (isOscuridad(newPlayer)) giveKit(newPlayer);
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayerEntity p = handler.getPlayer();
            endPossession(p);
            DASH.remove(p.getUuid());
        });

        ServerTickEvents.END_SERVER_TICK.register(Oscuridad::tick);
    }

    // ---------- activar / desactivar ----------

    private static int runCommand(ServerCommandSource src, int mode) {
        ServerPlayerEntity p = src.getPlayer();
        if (p == null) {
            src.sendError(Text.literal("Solo un jugador puede usar /oscuridad"));
            return 0;
        }
        try {
            boolean on = isOscuridad(p);
            if (mode == 1 && on) { p.sendMessage(Text.literal("§5Ya eres Oscuridad")); return 1; }
            if (mode == 2 && !on) { p.sendMessage(Text.literal("§7No eres Oscuridad")); return 1; }
            if (on) {
                deactivate(p);
                p.sendMessage(Text.literal("§7Ya no eres Oscuridad"));
            } else {
                Terrak.deactivate(p);
                if (PlasmaMod.isPlasma(p)) PlasmaMod.deactivatePlasma(p);
                p.setAttached(ACTIVE, true);
                giveKit(p);
                p.sendMessage(Text.literal("§5¡Ahora eres Oscuridad!"));
            }
            return 1;
        } catch (Throwable t) {
            PlasmaMod.LOGGER.error("[Plasma] error en /oscuridad", t);
            src.sendError(Text.literal("Error en /oscuridad: " + t));
            return 0;
        }
    }

    public static void deactivate(ServerPlayerEntity p) {
        if (!isOscuridad(p)) return;
        endPossession(p);
        DASH.remove(p.getUuid());
        p.setAttached(ACTIVE, false);
        p.getInventory().remove(Oscuridad::isOscItem, Integer.MAX_VALUE, p.getInventory());
    }

    private static void giveKit(ServerPlayerEntity p) {
        for (Item it : ITEMS.values()) {
            if (!p.getInventory().contains(new ItemStack(it))) p.giveItemStack(new ItemStack(it));
        }
    }

    // ---------- tick ----------

    private static void tick(MinecraftServer server) {
        int now = server.getTicks();

        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            if (!isOscuridad(p)) continue;
            if (now % 20 == 0) {
                int[] st = DASH.get(p.getUuid());
                int left = 2 - ((st == null || now - st[1] >= 60) ? 0 : st[0]);
                p.sendMessage(Text.literal("§5Oscuridad §7| §fDash " + Math.max(left, 0) + "/2"), true);
            }
        }

        // tomar el cuerpo: termina a los 15 s o si el objetivo desaparece
        for (UUID id : new ArrayList<>(POSSESS.keySet())) {
            Possess ps = POSSESS.get(id);
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(id);
            ServerPlayerEntity target = server.getPlayerManager().getPlayer(ps.target());
            if (p == null) { POSSESS.remove(id); continue; }
            if (now >= ps.endTick() || target == null || !target.isAlive()) {
                endPossession(p);
                p.sendMessage(Text.literal("§5Volviste a tu cuerpo"), true);
            }
        }

        // lluvia de flechas
        RAIN.removeIf(r -> {
            if (now >= r.endTick()) return true;
            if (now % 2 != 0) return false;
            ServerPlayerEntity owner = server.getPlayerManager().getPlayer(r.who());
            for (int i = 0; i < 3; i++) {
                double rx = (Math.random() - 0.5) * 8;
                double rz = (Math.random() - 0.5) * 8;
                ArrowEntity a = new ArrowEntity(EntityType.ARROW, r.world());
                a.setPosition(r.center().x + rx, r.center().y + 20, r.center().z + rz);
                a.setOwner(owner);
                a.pickupType = PersistentProjectileEntity.PickupPermission.DISALLOWED;
                a.setVelocity((Math.random() - 0.5) * 0.1, -2.2, (Math.random() - 0.5) * 0.1);
                r.world().spawnEntity(a);
            }
            return false;
        });

        // aliados invocados: desaparecen a los 30 s
        SUMMONED.removeIf(s -> {
            if (s.mob().isRemoved() || !s.mob().isAlive()) return true;
            if (now >= s.endTick()) {
                s.mob().discard();
                return true;
            }
            return false;
        });
    }

    // ---------- efecto de letras de la mesa de encantamiento ----------

    private static void letters(ServerPlayerEntity p) {
        ServerWorld w = p.getServerWorld();
        for (int i = 0; i < 26; i++) {
            double a = Math.random() * Math.PI * 2;
            double r = 1.0 + Math.random() * 1.2;
            double ox = Math.cos(a) * r;
            double oz = Math.sin(a) * r;
            double oy = (Math.random() - 0.2) * 1.6;
            // count = 0: el último trío es el desplazamiento de la letra; vuela hacia el jugador
            w.spawnParticles(LETRAS, p.getX(), p.getY() + 1.0, p.getZ(), 0, ox, oy, oz, 1.0);
        }
        w.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.BLOCK_ENCHANTMENT_TABLE_USE,
                SoundCategory.PLAYERS, 0.8f, 0.8f);
    }

    // ---------- habilidades ----------

    public static boolean run(OscuridadAbility a, ServerPlayerEntity p, Hand hand) {
        boolean ok = switch (a) {
            case SHADOW -> shadow(p);
            case REGEN -> regen(p);
            case POSSESS -> possess(p);
            case POISON -> poison(p);
            case ENCHANT -> enchant(p, hand);
            case ARROWS -> arrows(p);
            case SUMMON -> summon(p);
        };
        if (ok) letters(p);
        return ok;
    }

    private static boolean isEnemy(ServerPlayerEntity p, LivingEntity x) {
        if (x == p || !x.isAlive()) return false;
        if (x instanceof PlayerEntity o) return !o.isSpectator();
        return x instanceof Monster;
    }

    /** El enemigo al que miras (si ninguno, null). */
    private static LivingEntity lookedEnemy(ServerPlayerEntity p, double range) {
        Vec3d eye = p.getEyePos();
        Vec3d look = p.getRotationVec(1f);
        LivingEntity best = null;
        double bestDot = 0.93;
        for (LivingEntity t : p.getServerWorld().getEntitiesByClass(LivingEntity.class,
                p.getBoundingBox().expand(range), x -> isEnemy(p, x))) {
            Vec3d to = t.getEyePos().subtract(eye);
            double d = to.length();
            if (d < 0.5 || d > range) continue;
            double dot = look.dotProduct(to.multiply(1.0 / d));
            if (dot > bestDot) { bestDot = dot; best = t; }
        }
        return best;
    }

    private static LivingEntity nearestEnemy(ServerPlayerEntity p, double range) {
        LivingEntity best = null;
        double bd = Double.MAX_VALUE;
        for (LivingEntity t : p.getServerWorld().getEntitiesByClass(LivingEntity.class,
                p.getBoundingBox().expand(range), x -> isEnemy(p, x))) {
            double d = t.squaredDistanceTo(p);
            if (d < bd) { bd = d; best = t; }
        }
        return best;
    }

    // 1. Moverse entre las sombras: paso por las sombras (te vuelves invisible y avanzas)
    private static boolean shadow(ServerPlayerEntity p) {
        ServerWorld w = p.getServerWorld();
        Vec3d look = p.getRotationVec(1f);
        Vec3d dir = new Vec3d(look.x, 0, look.z);
        if (dir.lengthSquared() < 1e-4) dir = new Vec3d(0, 0, 1);
        dir = dir.normalize();
        Vec3d dest = null;
        for (int d = 12; d >= 2; d--) {
            double cx = p.getX() + dir.x * d;
            double cz = p.getZ() + dir.z * d;
            Box box = p.getBoundingBox().offset(cx - p.getX(), 0, cz - p.getZ());
            if (w.isSpaceEmpty(p, box)) { dest = new Vec3d(cx, p.getY(), cz); break; }
        }
        w.spawnParticles(ParticleTypes.LARGE_SMOKE, p.getX(), p.getY() + 1, p.getZ(), 25, 0.4, 0.7, 0.4, 0.02);
        if (dest != null) {
            p.requestTeleport(dest.x, dest.y, dest.z);
            p.fallDistance = 0;
            w.spawnParticles(ParticleTypes.LARGE_SMOKE, dest.x, dest.y + 1, dest.z, 25, 0.4, 0.7, 0.4, 0.02);
        }
        p.addStatusEffect(new StatusEffectInstance(StatusEffects.INVISIBILITY, 120, 0, false, false, false));
        p.addStatusEffect(new StatusEffectInstance(StatusEffects.SPEED, 120, 1, false, false, false));
        w.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_ENDERMAN_TELEPORT,
                SoundCategory.PLAYERS, 1f, 0.6f);
        return true;
    }

    // 2. Regenerar vida
    private static boolean regen(ServerPlayerEntity p) {
        p.addStatusEffect(new StatusEffectInstance(StatusEffects.REGENERATION, 200, 2, false, true, true));
        p.heal(4f);
        p.getServerWorld().spawnParticles(ParticleTypes.HEART, p.getX(), p.getY() + 1.2, p.getZ(), 8, 0.4, 0.5, 0.4, 0.02);
        return true;
    }

    // 3. Tomar el cuerpo de otro jugador por 15 s (ves y sigues al jugador mientras tu cuerpo espera)
    private static boolean possess(ServerPlayerEntity p) {
        if (POSSESS.containsKey(p.getUuid())) return false;
        Vec3d eye = p.getEyePos();
        Vec3d look = p.getRotationVec(1f);
        ServerPlayerEntity best = null;
        double bestDot = 0.85;
        for (ServerPlayerEntity o : p.getServerWorld().getPlayers()) {
            if (o == p || o.isSpectator() || !o.isAlive()) continue;
            Vec3d to = o.getEyePos().subtract(eye);
            double d = to.length();
            if (d < 0.5 || d > 60) continue;
            double dot = look.dotProduct(to.multiply(1.0 / d));
            if (dot > bestDot) { bestDot = dot; best = o; }
        }
        if (best == null) {
            p.sendMessage(Text.literal("No estás mirando a ningún jugador"), true);
            return false;
        }
        GameMode prev = p.interactionManager.getGameMode();
        POSSESS.put(p.getUuid(), new Possess(best.getUuid(), p.getServerWorld(), p.getPos(),
                p.getYaw(), p.getPitch(), prev, p.getServer().getTicks() + 300));
        p.changeGameMode(GameMode.SPECTATOR);
        p.setCameraEntity(best);
        best.sendMessage(Text.literal("§5Oscuridad tomó tu cuerpo..."), true);
        p.sendMessage(Text.literal("§5Tomaste el cuerpo de " + best.getName().getString() + " (15 s)"), true);
        return true;
    }

    private static void endPossession(ServerPlayerEntity p) {
        Possess ps = POSSESS.remove(p.getUuid());
        if (ps == null) return;
        p.setCameraEntity(p);
        p.changeGameMode(ps.prev());
        p.teleport(ps.world(), ps.origin().x, ps.origin().y, ps.origin().z, ps.yaw(), ps.pitch());
    }

    // 4. Envenenar al enemigo más cercano
    private static boolean poison(ServerPlayerEntity p) {
        LivingEntity t = nearestEnemy(p, 25);
        if (t == null) {
            p.sendMessage(Text.literal("No hay enemigos cerca"), true);
            return false;
        }
        t.addStatusEffect(new StatusEffectInstance(StatusEffects.POISON, 240, 1));
        p.getServerWorld().spawnParticles(ParticleTypes.ITEM_SLIME, t.getX(), t.getY() + 1, t.getZ(), 20, 0.4, 0.6, 0.4, 0.02);
        return true;
    }

    // 5. Encantar el objeto de la otra mano con un encantamiento al azar
    private static boolean enchant(ServerPlayerEntity p, Hand used) {
        ItemStack target = used == Hand.MAIN_HAND ? p.getOffHandStack() : p.getMainHandStack();
        if (target.isEmpty() || isOscItem(target)) {
            p.sendMessage(Text.literal("Sostén el objeto a encantar en la otra mano"), true);
            return false;
        }
        var reg = p.getServerWorld().getRegistryManager().get(RegistryKeys.ENCHANTMENT);
        List<RegistryEntry<Enchantment>> cands = new ArrayList<>();
        reg.streamEntries().forEach(e -> {
            String path = e.getKey().map(k -> k.getValue().getPath()).orElse("");
            if (path.contains("curse")) return;
            if (e.value().isAcceptableItem(target) && EnchantmentHelper.getLevel(e, target) == 0) cands.add(e);
        });
        if (cands.isEmpty()) {
            p.sendMessage(Text.literal("Ese objeto no admite más encantamientos"), true);
            return false;
        }
        RegistryEntry<Enchantment> pick = cands.get(p.getRandom().nextInt(cands.size()));
        int level = 1 + p.getRandom().nextInt(Math.max(1, pick.value().getMaxLevel()));
        target.addEnchantment(pick, level);
        p.sendMessage(Text.literal("§5Encantado: §f").append(Enchantment.getName(pick, level)), true);
        return true;
    }

    // 7. Lluvia de flechas sobre el punto que miras
    private static boolean arrows(ServerPlayerEntity p) {
        HitResult hit = p.raycast(50.0, 1.0f, false);
        Vec3d center = hit.getPos();
        RAIN.add(new Rain(p.getUuid(), p.getServerWorld(), center, p.getServer().getTicks() + 40));
        p.getServerWorld().spawnParticles(ParticleTypes.SMOKE, center.x, center.y + 0.5, center.z, 30, 2.0, 0.2, 2.0, 0.01);
        return true;
    }

    // 8. Invocar aliado: perro (75%) o golem de hierro (25%) que ataca al objetivo que miras
    private static boolean summon(ServerPlayerEntity p) {
        LivingEntity target = lookedEnemy(p, 40);
        if (target == null) target = nearestEnemy(p, 30);
        if (target == null) {
            p.sendMessage(Text.literal("No hay un objetivo para tu aliado"), true);
            return false;
        }
        ServerWorld w = p.getServerWorld();
        Vec3d look = p.getRotationVec(1f);
        double x = p.getX() + look.x * 1.5;
        double z = p.getZ() + look.z * 1.5;
        int end = p.getServer().getTicks() + 600;
        if (p.getRandom().nextFloat() < 0.75f) {
            WolfEntity wolf = new WolfEntity(EntityType.WOLF, w);
            wolf.refreshPositionAndAngles(x, p.getY(), z, p.getYaw(), 0);
            wolf.setTamed(true, true);
            wolf.setOwner(p);
            wolf.setTarget(target);
            w.spawnEntity(wolf);
            SUMMONED.add(new Summoned(wolf, end));
            p.sendMessage(Text.literal("§5Invocaste un perro"), true);
        } else {
            IronGolemEntity golem = new IronGolemEntity(EntityType.IRON_GOLEM, w);
            golem.refreshPositionAndAngles(x, p.getY(), z, p.getYaw(), 0);
            golem.setPlayerCreated(true);
            golem.setTarget(target);
            w.spawnEntity(golem);
            SUMMONED.add(new Summoned(golem, end));
            p.sendMessage(Text.literal("§5Invocaste un golem de hierro"), true);
        }
        w.spawnParticles(ParticleTypes.LARGE_SMOKE, x, p.getY() + 0.5, z, 20, 0.4, 0.5, 0.4, 0.02);
        return true;
    }

    // 6. Doble dash, solo hacia adelante (tecla de dash)
    public static void dash(ServerPlayerEntity p, int nowTick) {
        int[] st = DASH.computeIfAbsent(p.getUuid(), k -> new int[]{0, -1000});
        if (nowTick - st[1] >= 60) st[0] = 0;   // se recarga 3 s después del último dash
        if (st[0] >= 2 || nowTick - st[1] < 8) return;
        st[0]++;
        st[1] = nowTick;
        double yaw = Math.toRadians(p.getYaw());
        double dx = -Math.sin(yaw);
        double dz = Math.cos(yaw);
        p.setVelocity(dx * 1.7, 0.15, dz * 1.7);
        p.velocityModified = true;
        p.fallDistance = 0;
        p.getServerWorld().spawnParticles(ParticleTypes.LARGE_SMOKE, p.getX(), p.getY() + 0.6, p.getZ(), 12, 0.3, 0.3, 0.3, 0.02);
        letters(p);
    }
}
