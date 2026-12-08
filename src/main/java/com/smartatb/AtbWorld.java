package com.smartatb;

import com.smartatb.AtbAutomation.*;
import com.smartatb.AtbCore.*;
import com.smartatb.AtbSchem.LayerPlanner;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.entity.Entity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.util.*;

public final class AtbWorld {

    private AtbWorld() {}

    public static final class BuildEngine {
        private enum State { IDLE, SELECT, WALKING, AIMING, SNEAKING, BREAKING, ACTING, VERIFYING }

        private final HumanDelay delay = new HumanDelay();
        private final LegitRotator rotator = new LegitRotator();
        private final EasyPlace easyPlace = new EasyPlace();
        private final LayerPlanner planner = new LayerPlanner();
        private final AtbPathfinder pathfinder = new AtbPathfinder();
        private final OrderRestock orderRestock = new OrderRestock();
        private final AutoSellBuckets sellBuckets = new AutoSellBuckets();
        private final AutoEat autoEat = new AutoEat();
        private final CoopSync coop;

        private State state = State.IDLE;
        private boolean running = false;
        private boolean userStoppedCurrentSig = false;
        private String lastLitematicaSig = "";
        private long nextLitematicaCheckMs = 0L;

        private LayerPlanner.Task task;
        private EasyPlace.PlacementPlan plan;
        private List<BlockPos> path = List.of();
        private int pathIdx = 0;
        private long verifyStartMs = 0L, sneakReleaseMs = 0L, lastMoveCheckMs = 0L;
        private double lastMoveX = 0, lastMoveZ = 0;
        private String status = "Idle";

        public BuildEngine(CoopSync coop) { this.coop = coop; }

        public boolean isRunning() { return running; }

        public boolean syncFromLitematicaNow(MinecraftClient client, boolean forceAutoStart) {
            Optional<LitematicaBridge.SyncedSchematic> synced = LitematicaBridge.readActiveSchematic(client);
            if (synced.isEmpty()) return false;
            LitematicaBridge.SyncedSchematic sc = synced.get();
            lastLitematicaSig = sc.signature();
            userStoppedCurrentSig = false;
            planner.load(sc.displayName(), sc.worldBlocks(), coop);
            if (client.player != null) {
                client.player.sendMessage(Text.literal("§a[SmartATB] Tu dong load Litematica: §f"
                    + sc.displayName() + " (" + sc.worldBlocks().size() + " blocks)"), false);
            }
            if (forceAutoStart || LitematicaBridge.autoStartOnLoad) {
                setRunningInternal(true, client);
            }
            return true;
        }

        public void setRunning(boolean run, MinecraftClient client) {
            if (!run) {
                userStoppedCurrentSig = true;
                setRunningInternal(false, client);
            } else {
                userStoppedCurrentSig = false;
                if (!planner.isLoaded() && LitematicaBridge.autoSyncEnabled) {
                    syncFromLitematicaNow(client, false);
                }
                setRunningInternal(true, client);
            }
        }

        private void setRunningInternal(boolean run, MinecraftClient client) {
            this.running = run;
            if (!run) {
                if (task != null) coop.releaseBlock(task.pos());
                task = null; plan = null;
                orderRestock.abort(client);
                sellBuckets.abort(client);
                autoEat.stopEating(client);
                stopMove(client);
                rotator.cancel();
                state = State.IDLE;
                status = "Paused";
            } else {
                state = State.SELECT;
                status = "Starting...";
            }
        }

        public void onTick(MinecraftClient client) {
            if (client.player == null || client.world == null || client.interactionManager == null) return;
            rotator.tick(client);
            easyPlace.tickSwapBack(client, delay);

            long now = System.currentTimeMillis();
            if (LitematicaBridge.autoSyncEnabled && now >= nextLitematicaCheckMs) {
                nextLitematicaCheckMs = now + 1500L;
                String sig = LitematicaBridge.getActiveSignature();
                if (!sig.isEmpty() && !sig.equals(lastLitematicaSig)) {
                    syncFromLitematicaNow(client, LitematicaBridge.autoStartOnLoad);
                } else if (!sig.isEmpty() && !running && LitematicaBridge.autoStartOnLoad && !userStoppedCurrentSig && planner.isLoaded()) {
                    setRunningInternal(true, client);
                }
            }

            if (autoEat.isEating() || autoEat.shouldStartEating(client.player)) {
                stopMove(client);
                status = "AutoEat: Thit bo chin (<=3 dui)";
                autoEat.tick(client, delay);
                return;
            }

            if (!running || !planner.isLoaded()) return;
            ClientPlayerEntity player = client.player;

            if (coop.isEnabled() && delay.canAct(HumanDelay.ActionType.COOP_SYNC_POLL)) {
                coop.broadcastMyPosition(player.getBlockPos());
                delay.markActed(HumanDelay.ActionType.COOP_SYNC_POLL);
            }

            if (sellBuckets.isActive() || (!orderRestock.isActive() && sellBuckets.shouldTrigger(player))) {
                stopMove(client);
                if (!sellBuckets.isActive()) sellBuckets.start();
                status = "AutoSell: >= 8 xo rong";
                sellBuckets.tick(client, delay);
                return;
            }

            if (orderRestock.isActive()) {
                stopMove(client);
                status = orderRestock.getStatusText();
                orderRestock.tick(client, delay);
                return;
            }

            if (sneakReleaseMs > 0L && now >= sneakReleaseMs) {
                if (!keepSafeWalk(client)) client.options.sneakKey.setPressed(false);
                sneakReleaseMs = 0L;
            }

            if (delay.isInMicroPause()) {
                status = "Micro-pause (Anti-Ban)";
                return;
            }

            switch (state) {
                case SELECT -> {
                    Optional<LayerPlanner.Task> next = planner.selectNext(client.world, player.getBlockPos(), player.getInventory(), coop);
                    if (next.isEmpty()) {
                        if (Config.get().autoOrderRestockEnabled) {
                            Map<Item, Integer> missing = planner.computeMissingForCurrentLayer(client.world, player.getInventory(), coop);
                            if (!missing.isEmpty() && orderRestock.startRestockForLayer(missing)) {
                                status = "Thieu " + missing.size() + " loai -> /order";
                                return;
                            }
                        }
                        status = "Cho / Xong tang Y=" + planner.getCurrentY();
                        return;
                    }
                    LayerPlanner.Task t = next.get();
                    if (entityBlocking(client, t.pos())) { planner.defer(t.pos(), 3000L); return; }
                    if (coop.isEnabled() && !coop.claimBlock(t.pos())) return;

                    task = t; plan = null;
                    path = pathfinder.findPath(client.world, player.getBlockPos(), t.pos(), coop);
                    pathIdx = 0;
                    lastMoveCheckMs = now;
                    lastMoveX = player.getX();
                    lastMoveZ = player.getZ();
                    state = path.isEmpty() ? State.AIMING : State.WALKING;
                    status = "Y=" + planner.getCurrentY() + " | " + t.expected().getBlock().getName().getString();
                }

                case WALKING -> {
                    if (task == null) { state = State.SELECT; return; }
                    if (pathIdx >= path.size() || inReach(player, task.pos())) {
                        stopMove(client);
                        state = State.AIMING;
                        return;
                    }
                    if (now - lastMoveCheckMs > 1800L) {
                        double moved = Math.hypot(player.getX() - lastMoveX, player.getZ() - lastMoveZ);
                        lastMoveCheckMs = now;
                        lastMoveX = player.getX();
                        lastMoveZ = player.getZ();
                        if (moved < 0.18) {
                            if (player.isOnGround() && delay.canAct(HumanDelay.ActionType.JUMP_ACTION)) {
                                player.jump();
                                delay.markActed(HumanDelay.ActionType.JUMP_ACTION);
                            } else {
                                stopMove(client);
                                planner.defer(task.pos(), 2500L);
                                coop.releaseBlock(task.pos());
                                task = null;
                                state = State.SELECT;
                                return;
                            }
                        }
                    }
                    stepTo(client, path.get(pathIdx));
                    if (player.getBlockPos().isWithinDistance(path.get(pathIdx), 0.85)) pathIdx++;
                }

                case AIMING -> {
                    if (task == null) { state = State.SELECT; return; }
                    if (task.needsBreak()) {
                        BlockState actual = client.world.getBlockState(task.pos());
                        if (requiresSilkTouch(actual) && !hasSilkTouch(player.getMainHandStack())) {
                            planner.defer(task.pos(), 8000L);
                            coop.releaseBlock(task.pos());
                            task = null;
                            state = State.SELECT;
                            return;
                        }
                        if (!delay.canAct(HumanDelay.ActionType.ROTATE_RETARGET)) return;
                        rotator.aimAt(player, Vec3d.ofCenter(task.pos()), delay);
                        state = State.BREAKING;
                        return;
                    }

                    Item need = task.expected().getBlock().asItem();
                    if (!InvHelper.ensureItemInMainHand(client, need, Config.get().buildHotbarSlot, delay)) {
                        if (!InvHelper.hasItemAnywhere(player.getInventory(), need)) {
                            coop.releaseBlock(task.pos());
                            task = null;
                            state = State.SELECT;
                        }
                        return;
                    }
                    Optional<EasyPlace.PlacementPlan> solved = easyPlace.solvePlacement(client.world, task.pos(), task.expected(), rotator);
                    if (solved.isEmpty()) {
                        planner.defer(task.pos(), 2200L);
                        coop.releaseBlock(task.pos());
                        task = null;
                        state = State.SELECT;
                        return;
                    }
                    plan = solved.get();
                    if (!delay.canAct(HumanDelay.ActionType.ROTATE_RETARGET)) return;
                    rotator.aimAt(player, plan.hitPoint(), delay);
                    state = State.SNEAKING;
                }

                case BREAKING -> {
                    if (rotator.isRotating() || task == null) return;
                    BlockState actual = client.world.getBlockState(task.pos());
                    if (actual.isAir() || actual.isReplaceable()) {
                        client.interactionManager.cancelBlockBreaking();
                        delay.markActed(HumanDelay.ActionType.BREAK_WRONG_BLOCK);
                        state = State.AIMING;
                        return;
                    }
                    if (!delay.canAct(HumanDelay.ActionType.BREAK_WRONG_BLOCK)) return;
                    client.interactionManager.updateBlockBreakingProgress(task.pos(), Direction.UP);
                    player.swingHand(Hand.MAIN_HAND);
                }

                case SNEAKING -> {
                    if (rotator.isRotating()) return;
                    if (plan == null) { state = State.SELECT; return; }
                    if (plan.mustSneak()) {
                        if (!client.options.sneakKey.isPressed()) {
                            if (!delay.canAct(HumanDelay.ActionType.SNEAK_TOGGLE)) return;
                            client.options.sneakKey.setPressed(true);
                            delay.markActed(HumanDelay.ActionType.SNEAK_TOGGLE);
                            return;
                        }
                        if (!delay.canAct(HumanDelay.ActionType.SNEAK_TOGGLE)) return;
                    }
                    state = State.ACTING;
                }

                case ACTING -> {
                    if (rotator.isRotating() || task == null || plan == null) return;
                    if (!delay.canAct(HumanDelay.ActionType.PLACE_BLOCK)) return;

                    BlockHitResult hit = rotator.verifyLegitRaycast(client, plan.supportPos(), plan.supportFace(), Config.get().maxPlaceReach);
                    if (hit == null) {
                        planner.defer(task.pos(), 1600L);
                        coop.releaseBlock(task.pos());
                        task = null;
                        state = State.SELECT;
                        return;
                    }

                    ActionResult res = client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
                    if (res.isAccepted()) player.swingHand(Hand.MAIN_HAND);
                    delay.markActed(HumanDelay.ActionType.PLACE_BLOCK);
                    sneakReleaseMs = now + HumanDelay.sampleGaussian(60, 145, 98, 20);

                    if (Config.get().verifyServerBlockState) {
                        verifyStartMs = now;
                        state = State.VERIFYING;
                    } else {
                        coop.releaseBlock(task.pos());
                        task = null;
                        state = State.SELECT;
                    }
                }

                case VERIFYING -> {
                    if (task == null) { state = State.SELECT; return; }
                    if (LayerPlanner.isMatch(client.world.getBlockState(task.pos()), task.expected())) {
                        coop.releaseBlock(task.pos());
                        task = null;
                        state = State.SELECT;
                    } else if (now - verifyStartMs > 1150L) {
                        planner.recordFail(task.pos());
                        coop.releaseBlock(task.pos());
                        task = null;
                        state = State.SELECT;
                    }
                }

                case IDLE -> {}
            }
        }

        private void stepTo(MinecraftClient client, BlockPos node) {
            ClientPlayerEntity p = client.player;
            if (p == null) return;
            if (!rotator.isRotating() && delay.canAct(HumanDelay.ActionType.PATH_STEP_TURN)) {
                rotator.aimAt(p, Vec3d.ofBottomCenter(node).add(0, 1.4, 0), delay);
                delay.markActed(HumanDelay.ActionType.PATH_STEP_TURN);
            }
            client.options.forwardKey.setPressed(true);
            if (Config.get().safeWalk) client.options.sneakKey.setPressed(keepSafeWalk(client));
            if (node.getY() > p.getBlockPos().getY() && p.isOnGround() && delay.canAct(HumanDelay.ActionType.JUMP_ACTION)) {
                p.jump();
                delay.markActed(HumanDelay.ActionType.JUMP_ACTION);
            }
        }

        private boolean keepSafeWalk(MinecraftClient c) {
            if (!Config.get().safeWalk || c.player == null || c.world == null) return false;
            BlockPos below = c.player.getBlockPos().down();
            return c.world.getBlockState(below).getCollisionShape(c.world, below).isEmpty();
        }

        private void stopMove(MinecraftClient c) {
            if (c == null || c.options == null) return;
            c.options.forwardKey.setPressed(false);
            if (!keepSafeWalk(c)) c.options.sneakKey.setPressed(false);
        }

        private boolean entityBlocking(MinecraftClient c, BlockPos pos) {
            Box box = new Box(pos);
            for (Entity e : c.world.getOtherEntities(null, box)) {
                if (e.isAlive() && !e.isSpectator()) return true;
            }
            return false;
        }

        private boolean inReach(ClientPlayerEntity p, BlockPos pos) {
            double r = Config.get().maxPlaceReach;
            return !p.getBoundingBox().intersects(new Box(pos))
                && p.getEyePos().squaredDistanceTo(Vec3d.ofCenter(pos)) <= r * r;
        }

        private boolean requiresSilkTouch(BlockState s) {
            String path = Registries.BLOCK.getId(s.getBlock()).getPath();
            return path.contains("ice") || path.contains("glass");
        }

        private boolean hasSilkTouch(ItemStack stack) {
            return stack.getEnchantments().getEnchantments().stream()
                .anyMatch(e -> e.matchesKey(Enchantments.SILK_TOUCH));
        }

        public LayerPlanner getPlanner() { return planner; }
        public EasyPlace getEasyPlace() { return easyPlace; }
        public HumanDelay getDelay() { return delay; }
        public LegitRotator getRotator() { return rotator; }
        public CoopSync getCoop() { return coop; }
        public String getStatus() { return status; }
    }
                        }
                        
