package com.smartatb;

import com.smartatb.AtbCore.Config;
import com.smartatb.AtbCore.HumanDelay;
import com.smartatb.AtbCore.InvHelper;
import com.smartatb.AtbCore.LegitRotator;
import net.minecraft.block.*;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.block.enums.SlabType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.state.property.Properties;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * EasyPlace doc lap (Standalone - KHONG CAN METEOR CLIENT):
 * - Quet tat ca mat tua xung quanh va chon mat co tia Raycast thong thoang tu mat player.
 * - Tu tinh huong block (Piston, Observer, Hopper, Stairs, Slab, Trapdoor, Chest, Log...).
 * - Tu keo block tu kho do (9..35) len hotbar khong can bat tui do.
 */
public final class AtbEasyPlace {

    public record PlacementPlan(
        BlockPos targetPos,
        BlockPos supportPos,
        Direction supportFace,
        Vec3d hitPoint,
        boolean mustSneak
    ) {}

    private int savedHotbarSlot = -1;
    private long swapBackAtMs = 0L;
    private boolean manualSneakHeld = false;

    public static Direction getRequiredPlayerLookDir(BlockState expected) {
        if (!Config.get().easyPlaceAlignFacing) return null;
        Block b = expected.getBlock();
        if (b instanceof HopperBlock) return null;

        if (expected.contains(Properties.FACING)) {
            Direction want = expected.get(Properties.FACING);
            if (b instanceof ObserverBlock) return want;
            return want.getOpposite();
        }
        if (expected.contains(Properties.HORIZONTAL_FACING)) {
            Direction want = expected.get(Properties.HORIZONTAL_FACING);
            if (b instanceof StairsBlock || b instanceof FenceGateBlock) return want;
            return want.getOpposite();
        }
        return null;
    }

    public Optional<PlacementPlan> solveVisiblePlacement(
        ClientWorld world, ClientPlayerEntity player, BlockPos targetPos, BlockState expected, double maxReach
    ) {
        Vec3d eye = player.getEyePos();
        Boolean upperHalf = resolveUpperHalf(expected);
        Direction prefDir = resolvePreferredSupportNeighbor(expected);

        List<Direction> dirs = new ArrayList<>(6);
        if (prefDir != null) dirs.add(prefDir);
        for (Direction d : new Direction[]{Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP}) {
            if (!dirs.contains(d)) dirs.add(d);
        }

        double[][] uvOffsets = (upperHalf == null)
            ? new double[][]{{0.50, 0.50}, {0.30, 0.30}, {0.70, 0.30}, {0.30, 0.70}, {0.70, 0.70}}
            : (upperHalf
                ? new double[][]{{0.50, 0.72}, {0.30, 0.75}, {0.70, 0.75}, {0.50, 0.85}}
                : new double[][]{{0.50, 0.28}, {0.30, 0.25}, {0.70, 0.25}, {0.50, 0.15}});

        ThreadLocalRandom rng = ThreadLocalRandom.current();
        boolean mustSneak = Config.get().sneakBeforePlace || touchesContainer(world, targetPos);

        for (Direction neighborDir : dirs) {
            BlockPos supportPos = targetPos.offset(neighborDir);
            if (!isSolidSupport(world, supportPos)) continue;
            Direction clickFace = neighborDir.getOpposite();

            if (upperHalf != null && (clickFace == Direction.UP || clickFace == Direction.DOWN)) {
                boolean matchesTop = (clickFace == Direction.DOWN && upperHalf) || (clickFace == Direction.UP && !upperHalf);
                if (!matchesTop && dirs.size() > 1) continue;
            }

            for (double[] uv : uvOffsets) {
                double u = MathHelper.clamp(uv[0] + rng.nextDouble(-0.06, 0.06), 0.12, 0.88);
                double v = MathHelper.clamp(uv[1] + rng.nextDouble(-0.06, 0.06), 0.12, 0.88);
                Vec3d pt = LegitRotator.facePoint(supportPos, clickFace, u, v);
                if (eye.squaredDistanceTo(pt) > maxReach * maxReach) continue;

                Vec3d rayEnd = eye.add(pt.subtract(eye).normalize().multiply(maxReach));
                BlockHitResult hit = world.raycast(new RaycastContext(
                    eye, rayEnd, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, player
                ));
                if (hit.getType() == HitResult.Type.BLOCK
                    && hit.getBlockPos().equals(supportPos)
                    && hit.getSide() == clickFace) {
                    return Optional.of(new PlacementPlan(targetPos, supportPos, clickFace, pt, mustSneak));
                }
            }
        }
        return Optional.empty();
    }

    public boolean tryAssistManualPlace(
        MinecraftClient client, BlockPos targetPos, BlockState expected, HumanDelay delay, LegitRotator rotator
    ) {
        if (!Config.get().easyPlaceEnabled || client.player == null || client.world == null || client.interactionManager == null) {
            return false;
        }
        if (!delay.canAct(HumanDelay.ActionType.PLACE_BLOCK)) return false;

        Item needed = expected.getBlock().asItem();
        if (needed == Items.AIR) return false;

        int currentSlot = InvHelper.getSelectedSlot(client.player.getInventory());
        if (Config.get().easyPlaceAutoPullFromInventory) {
            if (!InvHelper.ensureItemInMainHand(client, needed, Config.get().buildHotbarSlot, delay)) return false;
        } else if (!client.player.getMainHandStack().isOf(needed)) {
            return false;
        }

        boolean needSneak = Config.get().sneakBeforePlace || touchesContainer(client.world, targetPos);
        if (needSneak && !client.player.isSneaking()) {
            if (delay.canAct(HumanDelay.ActionType.SNEAK_TOGGLE)) {
                client.options.sneakKey.setPressed(true);
                manualSneakHeld = true;
                delay.markActed(HumanDelay.ActionType.SNEAK_TOGGLE);
            }
            return false;
        }

        Optional<PlacementPlan> opt = solveVisiblePlacement(
            client.world, client.player, targetPos, expected, Config.get().maxPlaceReach
        );
        if (opt.isEmpty()) return false;
        PlacementPlan plan = opt.get();

        BlockHitResult hit = rotator.verifyLegitRaycast(client, plan.supportPos(), plan.supportFace(), Config.get().maxPlaceReach);
        if (hit == null) {
            if (!rotator.isRotating() && delay.canAct(HumanDelay.ActionType.ROTATE_RETARGET)) {
                rotator.aimAt(client.player, plan.hitPoint(), delay);
            }
            return false;
        }

        ActionResult res = client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hit);
        if (res.isAccepted()) {
            client.player.swingHand(Hand.MAIN_HAND);
            delay.markActed(HumanDelay.ActionType.PLACE_BLOCK);
            if (Config.get().easyPlaceSwapBackAfterManual
                && currentSlot != InvHelper.getSelectedSlot(client.player.getInventory())) {
                savedHotbarSlot = currentSlot;
                swapBackAtMs = System.currentTimeMillis() + HumanDelay.sampleGaussian(110, 230, 160, 28);
            }
            return true;
        }
        return false;
    }

    public void releaseManualSneakIfHeld(MinecraftClient client) {
        if (manualSneakHeld && client != null && client.options != null) {
            client.options.sneakKey.setPressed(false);
            manualSneakHeld = false;
        }
    }

    public void tickSwapBack(MinecraftClient client, HumanDelay delay) {
        if (savedHotbarSlot == -1 || client.player == null) return;
        if (System.currentTimeMillis() >= swapBackAtMs && delay.canAct(HumanDelay.ActionType.SWITCH_HOTBAR)) {
            InvHelper.setSelectedSlot(client.player.getInventory(), savedHotbarSlot);
            delay.markActed(HumanDelay.ActionType.SWITCH_HOTBAR);
            savedHotbarSlot = -1;
        }
    }

    private Boolean resolveUpperHalf(BlockState s) {
        if (s.contains(Properties.SLAB_TYPE)) {
            SlabType t = s.get(Properties.SLAB_TYPE);
            if (t == SlabType.TOP) return true;
            if (t == SlabType.BOTTOM) return false;
        }
        if (s.contains(Properties.BLOCK_HALF)) return s.get(Properties.BLOCK_HALF) == BlockHalf.TOP;
        return null;
    }

    private Direction resolvePreferredSupportNeighbor(BlockState s) {
        Block b = s.getBlock();
        if (b instanceof HopperBlock && s.contains(HopperBlock.FACING)) return s.get(HopperBlock.FACING);
        if (s.contains(Properties.AXIS)) {
            return switch (s.get(Properties.AXIS)) {
                case X -> Direction.WEST;
                case Y -> Direction.DOWN;
                case Z -> Direction.NORTH;
            };
        }
        if (b instanceof WallTorchBlock && s.contains(Properties.HORIZONTAL_FACING)) {
            return s.get(Properties.HORIZONTAL_FACING).getOpposite();
        }
        return null;
    }

    private boolean isSolidSupport(ClientWorld world, BlockPos pos) {
        BlockState s = world.getBlockState(pos);
        return !s.isAir() && !s.isReplaceable();
    }

    private boolean touchesContainer(ClientWorld world, BlockPos pos) {
        for (Direction d : Direction.values()) {
            Block b = world.getBlockState(pos.offset(d)).getBlock();
            if (b instanceof ChestBlock || b instanceof HopperBlock || b instanceof BarrelBlock
                || b instanceof DispenserBlock || b instanceof FurnaceBlock || b instanceof CraftingTableBlock) {
                return true;
            }
        }
        return false;
    }
                          }
