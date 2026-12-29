package com.example.fastprinter;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public class FastPrinter implements ClientModInitializer {
    private static final double MAX_REACH = 16;
    private static final int CREATIVE_SLOT = 8;   // 9th hotbar slot, gets overwritten in creative
    private static final int[] SPEEDS = {1, 2, 4, 8};   // blocks per tick (20 ticks = 1 second)
    private static final List<Property<?>> MUST_MATCH = List.of(
            BlockStateProperties.FACING, BlockStateProperties.HORIZONTAL_FACING,
            BlockStateProperties.AXIS, BlockStateProperties.SLAB_TYPE, BlockStateProperties.HALF);

    private boolean enabled = false;
    private int speed = 2;

    @Override
    public void onInitializeClient() {
        KeyMapping toggle = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.fastprinter.toggle", InputConstants.KEY_P, KeyMapping.Category.MISC));
        KeyMapping faster = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.fastprinter.speed", InputConstants.KEY_O, KeyMapping.Category.MISC));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.level == null) return;
            while (toggle.consumeClick()) {
                enabled = !enabled;
                say(client, "Printer " + (enabled ? "ON" : "OFF"));
            }
            while (faster.consumeClick()) {
                speed = (speed + 1) % SPEEDS.length;
                say(client, "Printer speed: " + SPEEDS[speed] + " blocks/tick");
            }
            if (enabled && client.gui.screen() == null) print(client);
        });
    }

    private static void say(Minecraft client, String text) {
        client.player.sendOverlayMessage(Component.literal(text));
    }

    /** Litematica is looked up at runtime, so it is not needed to compile. */
    private Level schematic(Minecraft client) {
        try {
            Class<?> handler = Class.forName("fi.dy.masa.litematica.world.SchematicWorldHandler");
            return (Level) handler.getMethod("getSchematicWorld").invoke(null);
        } catch (ReflectiveOperationException e) {
            enabled = false;
            say(client, "Printer can't read Litematica: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private void print(Minecraft client) {
        Level schematic = schematic(client);
        if (schematic == null) return;

        LocalPlayer player = client.player;
        Level world = client.level;
        Vec3 eyes = player.getEyePosition();
        BlockPos center = BlockPos.containing(eyes);
        // Follows your real reach, so the /attribute command makes the printer reach further.
        double reach = Math.min(player.blockInteractionRange() + 0.5, MAX_REACH);
        int r = (int) Math.ceil(reach);

        List<BlockPos> todo = new ArrayList<>();
        for (BlockPos p : BlockPos.betweenClosed(center.offset(-r, -r, -r), center.offset(r, r, r))) {
            if (eyes.distanceToSqr(Vec3.atCenterOf(p)) > reach * reach) continue;
            if (!world.getBlockState(p).canBeReplaced()) continue;
            BlockState wanted = schematic.getBlockState(p);
            if (wanted.isAir() || !wanted.getFluidState().isEmpty()) continue;
            todo.add(p.immutable());
        }
        // Bottom layers first, then nearest, so every block has support.
        todo.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY)
                .thenComparingDouble(p -> eyes.distanceToSqr(Vec3.atCenterOf(p))));

        int oldSlot = player.getInventory().getSelectedSlot();
        int placed = 0;
        for (BlockPos pos : todo) {
            if (placed >= SPEEDS[speed]) break;
            if (place(client, pos, schematic.getBlockState(pos))) placed++;
        }
        player.getInventory().setSelectedSlot(oldSlot);
    }

    private boolean place(Minecraft client, BlockPos pos, BlockState wanted) {
        LocalPlayer player = client.player;
        Level world = client.level;
        if (!wanted.canSurvive(world, pos)
                || !world.isUnobstructed(wanted, pos, CollisionContext.empty())) return false;

        boolean creative = player.getAbilities().instabuild;
        boolean inHotbar = false;
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getItem(i).getItem() instanceof BlockItem b
                    && b.getBlock() == wanted.getBlock()) inHotbar = true;
        }
        if (!inHotbar && creative && wanted.getBlock().asItem() instanceof BlockItem b
                && b.getBlock() == wanted.getBlock()) {
            ItemStack picked = new ItemStack(b);
            player.getInventory().setItem(CREATIVE_SLOT, picked);
            client.gameMode.handleCreativeModeItemAdd(picked, 36 + CREATIVE_SLOT);
        }

        for (int slot = 0; slot < 9; slot++) {
            ItemStack stack = player.getInventory().getItem(slot);
            if (!(stack.getItem() instanceof BlockItem item) || item.getBlock() != wanted.getBlock()) continue;

            for (Direction side : Direction.values()) {
                BlockPos neighbor = pos.relative(side);
                BlockState support = world.getBlockState(neighbor);
                // Don't click air, or blocks that open a menu.
                if (support.canBeReplaced() || support.hasBlockEntity()
                        || support.getMenuProvider(world, neighbor) != null) continue;

                Direction face = side.getOpposite();
                // Try the upper and lower half of the face, for slabs and stairs.
                for (double dy : new double[]{-0.25, 0.25}) {
                    Vec3 point = Vec3.atCenterOf(neighbor).add(
                            face.getStepX() * 0.5,
                            face.getStepY() != 0 ? face.getStepY() * 0.5 : dy,
                            face.getStepZ() * 0.5);
                    BlockHitResult hit = new BlockHitResult(point, face, neighbor, false);
                    BlockState result = item.getBlock().getStateForPlacement(
                            new BlockPlaceContext(player, InteractionHand.MAIN_HAND, stack, hit));
                    if (result == null || !matches(wanted, result)) continue;

                    player.getInventory().setSelectedSlot(slot);
                    return client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit).consumesAction();
                }
            }
            // Nothing to click against: place straight into the air.
            for (Direction face : Direction.values()) {
                for (double dy : new double[]{-0.25, 0.25}) {
                    Vec3 point = Vec3.atCenterOf(pos).add(0, dy, 0);
                    BlockHitResult hit = new BlockHitResult(point, face, pos, false);
                    BlockState result = item.getBlock().getStateForPlacement(
                            new BlockPlaceContext(player, InteractionHand.MAIN_HAND, stack, hit));
                    if (result == null || !matches(wanted, result)) continue;

                    player.getInventory().setSelectedSlot(slot);
                    return client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit).consumesAction();
                }
            }
            return false;
        }
        return false;
    }

    private static boolean matches(BlockState wanted, BlockState result) {
        for (Property<?> property : MUST_MATCH) {
            if (wanted.hasProperty(property) && (!result.hasProperty(property)
                    || !wanted.getValue(property).equals(result.getValue(property)))) return false;
        }
        return true;
    }
}
