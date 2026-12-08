package com.smartatb;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

public final class AtbCore {

    private AtbCore() {}

    // ===================== 1. CONFIG =====================
    public static final class Config {
        private static final Config INSTANCE = new Config();

        public boolean sneakBeforePlace = true;
        public boolean safeWalk = true;
        public boolean verifyServerBlockState = true;
        public double maxPlaceReach = 4.35;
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
            PLACE_BLOCK(115, 235, 162, 30),
            BREAK_WRONG_BLOCK(140, 290, 200, 38),
            SWITCH_HOTBAR(90, 205, 138, 26),
            INVENTORY_SWAP(145, 310, 215, 42),
            GUI_CLICK(170, 365, 250, 48),
            GUI_OPEN_WAIT(360, 720, 510, 90),
            GUI_CLOSE_WAIT(240, 520, 360, 70),
            CHAT_COMMAND(400, 840, 590, 105),
            ROTATE_RETARGET(55, 145, 92, 20),
            PATH_STEP_TURN(55, 135, 88, 18),
            SNEAK_TOGGLE(55, 135, 88, 18),
            JUMP_ACTION(115, 235, 165, 28),
            EAT_REACT(135, 275, 195, 35),
            COOP_SYNC_POLL(200, 380, 280, 40);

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
        private int nextPauseThreshold = randomBetween(34, 68);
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
                    nextPauseThreshold = randomBetween(34, 68);
                    long microPause = sampleGaussian(750, 2100, 1300, 340);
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

        public static Vec3d facePoint(BlockPos supportPos, Direction face, double u, double v) {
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

            if (angularDist < 1.2f) {
                active = false;
                return;
            }

            this.startYaw = player.getYaw();
            this.startPitch = player.getPitch();
            this.targetYaw = this.startYaw + deltaYaw;
            this.targetPitch = desiredPitch;

            ThreadLocalRandom rng = ThreadLocalRandom.current();
            float curveBias = (float) rng.nextDouble(-0.18, 0.18) * angularDist;
            this.ctrlYaw = startYaw + deltaYaw * (float) rng.nextDouble(0.40, 0.60) + curveBias * 0.30f;
            this.ctrlPitch = MathHelper.clamp(
                startPitch + deltaPitch * (float) rng.nextDouble(0.38, 0.62) + curveBias * 0.18f,
                -89.2f, 89.2f
            );

            long baseMs = Math.round(95 + angularDist * rng.nextDouble(1.6, 2.7));
            this.animDurationMs = HumanDelay.sampleGaussian(
                Math.max(85, baseMs - 40),
                Math.min(540, baseMs + 90),
                baseMs,
                32.0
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

    // ===================== 4. INVENTORY HELPER =====================
    public static final class InvHelper {
        public static int getSelectedSlot(PlayerInventory inv) { return inv.getSelectedSlot(); }
        public static void setSelectedSlot(PlayerInventory inv, int slot) { inv.setSelectedSlot(slot); }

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
                if (inv.getStack(i).isOf(target)) { mainIdx = i; break; }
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
            for (int i = 8; i >= 0; i--) if (inv.getStack(i).isEmpty()) return i;
            for (int i = 8; i >= 0; i--) if (isSafeSlot(inv.getStack(i), incoming)) return i;
            return clamped;
        }

        private static boolean isSafeSlot(ItemStack s, Item incoming) {
            if (s.isEmpty() || s.isOf(incoming)) return true;
            if (s.isOf(Items.COOKED_BEEF) || s.isOf(Items.TOTEM_OF_UNDYING)) return false;
            return s.getMaxDamage() == 0;
        }
    }
}
