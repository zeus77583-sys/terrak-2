package com.plasma;

import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.world.World;

public class OscuridadItem extends Item {
    private final OscuridadAbility ability;

    public OscuridadItem(Settings settings, OscuridadAbility ability) {
        super(settings);
        this.ability = ability;
    }

    @Override
    public TypedActionResult<ItemStack> use(World world, PlayerEntity user, Hand hand) {
        ItemStack stack = user.getStackInHand(hand);
        if (world.isClient) return TypedActionResult.pass(stack);

        if (!Oscuridad.isOscuridad(user)) {
            user.sendMessage(Text.literal("Solo Oscuridad puede usar esto"), true);
            return TypedActionResult.fail(stack);
        }
        boolean ok = Oscuridad.run(ability, (ServerPlayerEntity) user, hand);
        if (ok) user.getItemCooldownManager().set(this, ability.cooldown);
        return ok ? TypedActionResult.success(stack) : TypedActionResult.fail(stack);
    }
}
