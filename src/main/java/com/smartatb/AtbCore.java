package com.smartatb;

import net.minecraft.block.*;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.block.enums.SlabType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.SlotActionType;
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

import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

public final class AtbCore {

    private AtbCore() {}

    // ===================== 1. CONFIG =====================
    public static final class Config {
        private static final Config INSTANCE = new Config();

        public boolean sneakBeforePlace = true;
        public boolean safeWalk = true;
        public boolean verifyServerBlockState = true;
        public double maxPlaceReach = 4.25;
        public int buildHotbarSlot = 7;

        public boolean easyPlaceEnabled = true;
        public boolean easyPlaceAutoPullFromInventory = true;
        public boolean easyPlaceSwapBackAfterManual = true;
        public boolean easyPlaceAlignFacing = true;

        public boolean autoOrderRestockEnabled = true;
        public String orderCommand = "order";
        public int orderMinFreeSlotsToKeep = 2;

        public boolean autoSellBucketsEnabled = true;
        public String sellCommand = "sell";
        public int emptyBucketSellThreshold = 8;

        public boolean autoEatEnabled = true;
        public int autoEatHungerThreshold = 6; // 3 cai dui = 6/20
        public int autoEatStopThreshold = 18;
        public int foodHotbarSlot = 8;

        public boolean coopEnabled = false;
        public boolean coopIsHost = false;
        public String coopHostAddress = "127.0.0.1";
        public int coopPort = 25590;
        public int coopSectorIndex = 0;
        public int coopTotalWorkers = 1;

        public boolean showHud = true;

        private Config() {}
        public static Config get() { return INSTANCE; }
    }

    // ===================== 2. 100% RANDOM DELAY (GAUSSIAN) =====================
    public static final class HumanDelay {
        public enum ActionType {
            PLACE_BLOCK(125, 255, 178, 34),
            BREAK_WRONG_BLOCK(150, 320, 220, 44),
            SWITCH_HOTBAR(105, 235, 155, 30),
            INVENTORY_SWAP(165, 345, 240, 46),
            GUI_CLICK(175, 385, 265, 52),
            GUI_OPEN_WAIT(380, 760, 540, 95),
            GUI_CLOSE_WAIT(260, 560, 390, 75),
            CHAT_COMMAND(420, 880, 620, 110),
            ROTATE_RETARGET(75, 190, 122, 26),
            PATH_STEP_TURN(65, 165, 105, 22),
            SNEAK_TOGGLE(70, 165, 108, 22),
            JUMP_ACTION(120, 245, 172, 30),
            EAT_REACT(140, 290, 205, 38),
            COOP_SYNC_POLL(200, 390, 285, 42);

            final long minMs, maxMs;
            final double meanMs, stdDevMs;

            ActionType(long minMs, long maxMs, double meanMs, double stdDevMs) {
                this.minMs = minMs;
                this.maxMs = maxMs;
                this.meanMs = meanMs;
                this.stdDevMs = stdDevMs;
            }
        }

        private final Map<ActionType, Long> nextAllowedTime = new EnumMap<>(ActionType.class);
        private int actionsSincePause = 0;
        private int nextPauseThreshold = randomBetween(26, 54);
        private long globalPauseUntil = 0L;

        public boolean canAct(ActionType type) {
            long now = System.currentTimeMillis();
            if (now < globalPauseUntil) return false;
            return now >= nextAllowedTime.getOrDefault(type, 0L);
        }

        public void markActed(ActionType type) {
            long now = System.currentTimeMillis();
            long delay = sampleGaussian(type.minMs, type.maxMs, type.meanMs, type.stdDevMs);
            double jitter = 1.0 + ThreadLocalRandom.current().nextDouble(-0.08, 0.14);
            long finalDelay = Math.max(type.minMs, Math.round(delay * jitter));
            nextAllowedTime.put(type, now + finalDelay);

            if (type == ActionType.PLACE_BLOCK || type == ActionType.BREAK_WRONG_BLOCK || type == ActionType.GUI_CLICK) {
                actionsSincePause++;
                if (actionsSincePause >= nextPauseThreshold) {
                    actionsSincePause = 0;
                    nextPauseThreshold = randomBetween(26, 54);
                    long microPause = sampleGaussian(950, 2950, 1750, 480);
                    globalPauseUntil = Math.max(globalPauseUntil, now + microPause);
                }
            }
        }

        public boolean isInMicroPause() {
            return System.currentTimeMillis() < globalPauseUntil;
        }

        public static long sampleGaussian(long min, long max, double mean, double stdDev) {
            double val = mean + ThreadLocalRandom.current().nextGaussian() * stdDev;
            return Math.max(min, Math.min(max, Math.round(val)));
        }

        public static int randomBetween(int min, int max) {
            return ThreadLocalRandom.current().nextInt(min, max + 1);
        }
    }

    // ===================== 3. LEGIT ROTATION (BEZIER + GCD) =====================
    public static final class LegitRotator {
        private float startYaw, startPitch, targetYaw, targetPitch, ctrlYaw, ctrlPitch;
        private long animStartMs = 0L, animDurationMs = 0L;
        private boolean active = false;

        public Vec3d computeFaceHitPoint(BlockPos supportPos, Direction face, Boolean upperHalf) {
            ThreadLocalRandom rng = ThreadLocalRandom.current();
            double u = rng.nextDouble(0.24, 0.76);
            double v = (upperHalf == null)
                ? rng.nextDouble(0.24, 0.76)
                : (upperHalf ? rng.nextDouble(0.58, 0.84) : rng.nextDouble(0.16, 0.42));

            double x = supportPos.getX() + 0.5;
            double y = supportPos.getY() + 0.5;
            double z = supportPos.getZ() + 0.5;

            switch (face) {
                case UP ->    { x = supportPos.getX() + u; y = supportPos.getY() + 1.0; z = supportPos.getZ() + v; }
                case DOWN ->  { x = supportPos.getX() + u; y = supportPos.getY();       z = supportPos.getZ() + v; }
                case NORTH -> { x = supportPos.getX() + u; y = supportPos.getY() + v;   z = supportPos.getZ(); }
                case SOUTH -> { x = supportPos.getX() + u; y = supportPos.getY() + v;   z = supportPos.getZ() + 1.0; }
                case WEST ->  { x = supportPos.getX();     y = supportPos.getY() + v;   z = supportPos.getZ() + u; }
                case EAST ->  { x = supportPos.getX() + 1.0; y = supportPos.getY() + v; z = supportPos.getZ() + u; }
            }
            return new Vec3d(x, y, z);
        }

        public void aimAt(ClientPlayerEntity player, Vec3d hitPoint, HumanDelay delayEngine) {
            Vec3d eye = player.getEyePos();
            double dx = hitPoint.x - eye.x;
            double dy = hitPoint.y - eye.y;
            double dz = hitPoint.z - eye.z;
            double horiz = Math.sqrt(dx * dx + dz * dz);

            float desiredYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
            float desiredPitch = (float) (-Math.toDegrees(Math.atan2(dy, horiz)));
            aimAngles(player, desiredYaw, desiredPitch, delayEngine);
        }

        public void aimAngles(ClientPlayerEntity player, float desiredYaw, float desiredPitch, HumanDelay delayEngine) {
            desiredPitch = MathHelper.clamp(desiredPitch, -89.2f, 89.2f);
            float deltaYaw = MathHelper.wrapDegrees(desiredYaw - player.getYaw());
            float deltaPitch = desiredPitch - player.getPitch();
            float angularDist = (float) Math.hypot(deltaYaw, deltaPitch);

            if (angularDist < 1.4f) {
                active = false;
                return;
            }

            this.startYaw = player.getYaw();
            this.startPitch = player.getPitch();
            this.targetYaw = this.startYaw + deltaYaw;
            this.targetPitch = desiredPitch;

            ThreadLocalRandom rng = ThreadLocalRandom.current();
            float curveBias = (float) rng.nextDouble(-0.20, 0.20) * angularDist;
            this.ctrlYaw = startYaw + deltaYaw * (float) rng.nextDouble(0.38, 0.62) + curveBias * 0.35f;
            this.ctrlPitch = MathHelper.clamp(
                startPitch + deltaPitch * (float) rng.nextDouble(0.35, 0.65) + curveBias * 0.20f,
                -89.2f, 89.2f
            );

            long baseMs = Math.round(135 + angularDist * rng.nextDouble(2.1, 3.5));
            this.animDurationMs = HumanDelay.sampleGaussian(
                Math.max(125, baseMs - 55),
                Math.min(720, baseMs + 115),
                baseMs,
                40.0
            );
            this.animStartMs = System.currentTimeMillis();
            this.active = true;
            delayEngine.markActed(HumanDelay.ActionType.ROTATE_RETARGET);
        }

        public void tick(MinecraftClient client) {
            if (!active || client.player == null) return;
            long elapsed = System.currentTimeMillis() - animStartMs;
            float t = MathHelper.clamp((float) elapsed / (float) Math.max(1L, animDurationMs), 0f, 1f);
            float e = t * t * (3f - 2f * t);
            float inv = 1f - e;

            float desiredYaw = inv * inv * startYaw + 2f * inv * e * ctrlYaw + e * e * targetYaw;
            float desiredPitch = inv * inv * startPitch + 2f * inv * e * ctrlPitch + e * e * targetPitch;

            double sens = client.options.getMouseSensitivity().getValue();
            double f = sens * 0.6 + 0.2;
            double gcd = f * f * f * 1.2;

            float snappedYaw = (float) (Math.round((desiredYaw - client.player.getYaw()) / gcd) * gcd);
            float snappedPitch = (float) (Math.round((desiredPitch - client.player.getPitch()) / gcd) * gcd);

            client.player.setYaw(client.player.getYaw() + snappedYaw);
            client.player.setPitch(MathHelper.clamp(client.player.getPitch() + snappedPitch, -90.0f, 90.0f));

            if (t >= 1.0f) active = false;
        }

        public BlockHitResult verifyLegitRaycast(MinecraftClient client, BlockPos supportPos, Direction expectedFace, double maxReach) {
            if (client.player == null || client.world == null) return null;
            Vec3d start = client.player.getEyePos();
            Vec3d end = start.add(client.player.getRotationVec(1.0f).multiply(maxReach));

            BlockHitResult hit = client.world.raycast(new RaycastContext(
                start, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, client.player
            ));
            if (hit.getType() == HitResult.Type.BLOCK
                && hit.getBlockPos().equals(supportPos)
                && hit.getSide() == expectedFace) {
                return hit;
            }
            return null;
        }

        public boolean isRotating() { return active; }
        public void cancel() { active = false; }
    }

    // ===================== 4. INVENTORY HELPER (KHONG CAN BAT KHO DO) =====================
    public static final class InvHelper {
        public static int getSelectedSlot(PlayerInventory inv) {
            return inv.getSelectedSlot();
        }

        public static void setSelectedSlot(PlayerInventory inv, int slot) {
            inv.setSelectedSlot(slot);
        }

        public static int countItem(PlayerInventory inv, Item target) {
            int total = 0;
            for (int i = 0; i < 36; i++) {
                ItemStack s = inv.getStack(i);
                if (!s.isEmpty() && s.isOf(target)) total += s.getCount();
            }
            return total;
        }

        public static int countEmptySlots(PlayerInventory inv) {
            int empty = 0;
            for (int i = 0; i < 36; i++) {
                if (inv.getStack(i).isEmpty()) empty++;
            }
            return empty;
        }

        public static boolean hasItemAnywhere(PlayerInventory inv, Item target) {
            return countItem(inv, target) > 0;
        }

        public static boolean ensureItemInMainHand(MinecraftClient client, Item target, int preferredHotbarSlot, HumanDelay delay) {
            ClientPlayerEntity player = client.player;
            if (player == null || client.interactionManager == null) return false;
            if (player.getMainHandStack().isOf(target)) return true;

            PlayerInventory inv = player.getInventory();
            for (int i = 0; i < 9; i++) {
                if (inv.getStack(i).isOf(target)) {
                    if (!delay.canAct(HumanDelay.ActionType.SWITCH_HOTBAR)) return false;
                    setSelectedSlot(inv, i);
                    delay.markActed(HumanDelay.ActionType.SWITCH_HOTBAR);
                    return true;
                }
            }

            int mainIdx = -1;
            for (int i = 9; i < 36; i++) {
                if (inv.getStack(i).isOf(target)) {
                    mainIdx = i;
                    break;
                }
            }
            if (mainIdx == -1 || !delay.canAct(HumanDelay.ActionType.INVENTORY_SWAP)) return false;

            int dest = pickSafeHotbarSlot(inv, preferredHotbarSlot, target);
            client.interactionManager.clickSlot(
                player.playerScreenHandler.syncId, mainIdx, dest, SlotActionType.SWAP, player
            );
            delay.markActed(HumanDelay.ActionType.INVENTORY_SWAP);
            if (getSelectedSlot(inv) != dest) setSelectedSlot(inv, dest);
            return player.getMainHandStack().isOf(target);
        }

        private static int pickSafeHotbarSlot(PlayerInventory inv, int preferred, Item incoming) {
            int clamped = Math.max(0, Math.min(8, preferred));
            if (isSafeSlot(inv.getStack(clamped), incoming)) return clamped;
            for (int i = 8; i >= 0; i--) {
                if (inv.getStack(i).isEmpty()) return i;
            }
            for (int i = 8; i >= 0; i--) {
                if (isSafeSlot(inv.getStack(i), incoming)) return i;
            }
            return clamped;
        }

        private static boolean isSafeSlot(ItemStack s, Item incoming) {
            if (s.isEmpty() || s.isOf(incoming)) return true;
            if (s.isOf(Items.COOKED_BEEF) || s.isOf(Items.TOTEM_OF_UNDYING)) return false;
            return s.getMaxDamage() == 0;
        }
    }

    // ===================== 5. STANDALONE EASYPLACE (NO METEOR) =====================
    public static final class EasyPlace {
        public record PlacementPlan(
            BlockPos targetPos,
            BlockPos supportPos,
            Direction supportFace,
            Boolean upperHalfClick,
            Vec3d hitPoint,
            boolean mustSneak
        ) {}

        private int savedHotbarSlot = -1;
        private long swapBackAtMs = 0L;

        public Optional<PlacementPlan> solvePlacement(
            ClientWorld world, BlockPos targetPos, BlockState expected, LegitRotator rotator
        ) {
            Boolean upperHalf = resolveUpperHalf(expected);
            Direction prefDir = resolvePreferredSupportNeighbor(expected);

            Direction chosen = null;
            if (prefDir != null && isSolidSupport(world, targetPos.offset(prefDir))) {
                chosen = prefDir;
            } else {
                Direction[] order = {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP};
                for (Direction d : order) {
                    if (isSolidSupport(world, targetPos.offset(d))) {
                        chosen = d;
                        break;
                    }
                }
            }
            if (chosen == null) return Optional.empty();

            BlockPos supportPos = targetPos.offset(chosen);
            Direction clickFace = chosen.getOpposite();
            Vec3d hitPoint = rotator.computeFaceHitPoint(supportPos, clickFace, upperHalf);
            boolean mustSneak = Config.get().sneakBeforePlace || touchesContainer(world, targetPos);

            return Optional.of(new PlacementPlan(targetPos, supportPos, clickFace, upperHalf, hitPoint, mustSneak));
        }

        public boolean tryAssistManualPlace(
            MinecraftClient client, BlockPos targetPos, BlockState expected, HumanDelay delay, LegitRotator rotator
        ) {
            if (!Config.get().easyPlaceEnabled || client.player == null || client.world == null || client.interactionManager == null) {
                return false;
            }
            if (!delay.canAct(HumanDelay.ActionType.PLACE_BLOCK)) return false;

            Item needed = expected.getBlock().asItem();
            int currentSlot = InvHelper.getSelectedSlot(client.player.getInventory());
            if (Config.get().easyPlaceAutoPullFromInventory) {
                if (!InvHelper.ensureItemInMainHand(client, needed, Config.get().buildHotbarSlot, delay)) return false;
            } else if (!client.player.getMainHandStack().isOf(needed)) {
                return false;
            }

            Optional<PlacementPlan> opt = solvePlacement(client.world, targetPos, expected, rotator);
            if (opt.isEmpty()) return false;
            PlacementPlan plan = opt.get();

            BlockHitResult hit = rotator.verifyLegitRaycast(client, plan.supportPos(), plan.supportFace(), Config.get().maxPlaceReach);
            if (hit == null) {
                if (!rotator.isRotating() && delay.canAct(HumanDelay.ActionType.ROTATE_RETARGET)) {
                    rotator.aimAt(client.player, plan.hitPoint(), delay);
                }
                return false;
            }

            if (plan.mustSneak() && !client.player.isSneaking()) {
                if (delay.canAct(HumanDelay.ActionType.SNEAK_TOGGLE)) {
                    client.options.sneakKey.setPressed(true);
                    delay.markActed(HumanDelay.ActionType.SNEAK_TOGGLE);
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
                    swapBackAtMs = System.currentTimeMillis() + HumanDelay.sampleGaussian(110, 240, 165, 30);
                }
                return true;
            }
            return false;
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
                                if (t == SlabType.BOTTOM) return false;
            }
            if (s.contains(Properties.BLOCK_HALF)) return s.get(Properties.BLOCK_HALF) == BlockHalf.TOP;
            return null;
        }

        private Direction resolvePreferredSupportNeighbor(BlockState s) {
            Block b = s.getBlock();
            if (b instanceof HopperBlock && s.contains(HopperBlock.FACING)) {
                return s.get(HopperBlock.FACING);
            }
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
}

