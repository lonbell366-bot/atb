package com.smartatb;

import com.smartatb.AtbCore.Config;
import com.smartatb.AtbCore.HumanDelay;
import com.smartatb.AtbCore.InvHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;

import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

public final class AtbAutomation {

    private AtbAutomation() {}

    // ===================== 1. AUTO /ORDER RESTOCK =====================
    public static final class OrderRestock {
        public enum State {
            IDLE, SEND_ORDER_CMD, WAIT_MAIN_ORDERS, WAIT_YOUR_ORDERS,
            WAIT_EDIT_ORDER, COLLECTING_ITEMS, CLOSING_FOR_NEXT
        }

        private State state = State.IDLE;
        private final Map<Item, Integer> neededForLayer = new LinkedHashMap<>();
        private final Map<Item, Long> cooldownUntil = new HashMap<>();
        private Item currentItem = null;
        private long stateEnteredMs = 0L;

        public boolean isActive() { return state != State.IDLE; }

        public String getStatusText() {
            if (state == State.IDLE) return "Idle";
            String name = currentItem != null ? currentItem.getName().getString() : "...";
            return "/order [" + state.name() + " | " + name + "]";
        }

        public boolean startRestockForLayer(Map<Item, Integer> missing) {
            long now = System.currentTimeMillis();
            neededForLayer.clear();
            for (Map.Entry<Item, Integer> e : missing.entrySet()) {
                if (e.getValue() > 0 && cooldownUntil.getOrDefault(e.getKey(), 0L) <= now) {
                    neededForLayer.put(e.getKey(), e.getValue());
                }
            }
            if (neededForLayer.isEmpty()) return false;
            currentItem = null;
            transition(State.SEND_ORDER_CMD);
            return true;
        }

        public void abort(MinecraftClient client) {
            if (client.player != null && client.currentScreen instanceof GenericContainerScreen) {
                client.player.closeHandledScreen();
            }
            neededForLayer.clear();
            currentItem = null;
            state = State.IDLE;
        }

        public void tick(MinecraftClient client, HumanDelay delay) {
            if (state == State.IDLE || client.player == null || client.interactionManager == null) return;
            if (delay.isInMicroPause()) return;

            ClientPlayerEntity player = client.player;
            if (System.currentTimeMillis() - stateEnteredMs > 6500L && state != State.COLLECTING_ITEMS) {
                abort(client);
                return;
            }

            if (player.currentScreenHandler != null && !player.currentScreenHandler.getCursorStack().isEmpty()) {
                if (delay.canAct(HumanDelay.ActionType.GUI_CLICK)) {
                    putCursorBack(client);
                    delay.markActed(HumanDelay.ActionType.GUI_CLICK);
                }
                return;
            }

            switch (state) {
                case SEND_ORDER_CMD -> {
                    if (InvHelper.countEmptySlots(player.getInventory()) <= Config.get().orderMinFreeSlotsToKeep) {
                        abort(client);
                        return;
                    }
                    if (!delay.canAct(HumanDelay.ActionType.CHAT_COMMAND)) return;
                    if (player.networkHandler != null) {
                        player.networkHandler.sendChatCommand(Config.get().orderCommand);
                    }
                    delay.markActed(HumanDelay.ActionType.CHAT_COMMAND);
                    transition(State.WAIT_MAIN_ORDERS);
                }

                case WAIT_MAIN_ORDERS -> {
                    if (!(client.currentScreen instanceof GenericContainerScreen screen)) return;
                    String title = screen.getTitle().getString();
                    if (title.contains("Your Orders")) {
                        transition(State.WAIT_YOUR_ORDERS);
                        return;
                    }
                    if (!title.contains("Orders") || !delay.canAct(HumanDelay.ActionType.GUI_OPEN_WAIT)) return;

                    GenericContainerScreenHandler h = screen.getScreenHandler();
                    int slot = findSlotByName(h, "Your Orders", 51);
                    if (slot != -1) {
                        click(client, h.syncId, slot, 0, SlotActionType.PICKUP);
                        delay.markActed(HumanDelay.ActionType.GUI_CLICK);
                        delay.markActed(HumanDelay.ActionType.GUI_OPEN_WAIT);
                        transition(State.WAIT_YOUR_ORDERS);
                    }
                }

                case WAIT_YOUR_ORDERS -> {
                    if (!(client.currentScreen instanceof GenericContainerScreen screen)) return;
                    if (!screen.getTitle().getString().contains("Your Orders")) return;
                    if (!delay.canAct(HumanDelay.ActionType.GUI_OPEN_WAIT)) return;

                    GenericContainerScreenHandler h = screen.getScreenHandler();
                    int limit = Math.max(0, (h.getRows() - 1) * 9);
                    int matchedSlot = -1;
                    Item matchedItem = null;

                    for (int i = 0; i < limit; i++) {
                        ItemStack s = h.getSlot(i).getStack();
                        if (s.isEmpty() || isDecorative(s)) continue;
                        if (neededForLayer.getOrDefault(s.getItem(), 0) > 0) {
                            matchedSlot = i;
                            matchedItem = s.getItem();
                            break;
                        }
                    }

                    if (matchedSlot == -1) {
                        long cd = System.currentTimeMillis() + 60_000L;
                        for (Item item : neededForLayer.keySet()) cooldownUntil.put(item, cd);
                        player.closeHandledScreen();
                        delay.markActed(HumanDelay.ActionType.GUI_CLOSE_WAIT);
                        state = State.IDLE;
                        return;
                    }

                    currentItem = matchedItem;
                    click(client, h.syncId, matchedSlot, 0, SlotActionType.PICKUP);
                    delay.markActed(HumanDelay.ActionType.GUI_CLICK);
                    delay.markActed(HumanDelay.ActionType.GUI_OPEN_WAIT);
                    transition(State.WAIT_EDIT_ORDER);
                }

                case WAIT_EDIT_ORDER -> {
                    if (!(client.currentScreen instanceof GenericContainerScreen screen)) return;
                    if (!screen.getTitle().getString().contains("Edit Order")) return;
                    if (!delay.canAct(HumanDelay.ActionType.GUI_OPEN_WAIT)) return;

                    GenericContainerScreenHandler h = screen.getScreenHandler();
                    int collectSlot = findSlotByName(h, "Collect", 13);
                    if (collectSlot != -1) {
                        click(client, h.syncId, collectSlot, 0, SlotActionType.PICKUP);
                        delay.markActed(HumanDelay.ActionType.GUI_CLICK);
                        delay.markActed(HumanDelay.ActionType.GUI_OPEN_WAIT);
                        transition(State.COLLECTING_ITEMS);
                    } else {
                        if (currentItem != null) {
                            cooldownUntil.put(currentItem, System.currentTimeMillis() + 45_000L);
                            neededForLayer.remove(currentItem);
                        }
                        closeAndNext(client, delay);
                    }
                }

                case COLLECTING_ITEMS -> {
                    if (!(client.currentScreen instanceof GenericContainerScreen screen)) {
                        state = State.IDLE;
                        return;
                    }
                    if (!screen.getTitle().getString().contains("Collect Items")) return;
                    if (!delay.canAct(HumanDelay.ActionType.GUI_CLICK)) return;

                    if (currentItem == null || InvHelper.countEmptySlots(player.getInventory()) <= Config.get().orderMinFreeSlotsToKeep) {
                        player.closeHandledScreen();
                        delay.markActed(HumanDelay.ActionType.GUI_CLOSE_WAIT);
                        state = State.IDLE;
                        return;
                    }

                    int stillNeed = neededForLayer.getOrDefault(currentItem, 0);
                    if (stillNeed <= 0) {
                        neededForLayer.remove(currentItem);
                        closeAndNext(client, delay);
                        return;
                    }

                    GenericContainerScreenHandler h = screen.getScreenHandler();
                    int size = h.getRows() * 9;
                    int slot = -1;
                    ItemStack stack = ItemStack.EMPTY;
                    for (int i = 0; i < size; i++) {
                        ItemStack s = h.getSlot(i).getStack();
                        if (!s.isEmpty() && s.isOf(currentItem)) {
                            slot = i;
                            stack = s;
                            break;
                        }
                    }

                    if (slot == -1) {
                        cooldownUntil.put(currentItem, System.currentTimeMillis() + 45_000L);
                        neededForLayer.remove(currentItem);
                        closeAndNext(client, delay);
                        return;
                    }

                    int cnt = stack.getCount();
                    if (stillNeed >= cnt || cnt <= 16) {
                        click(client, h.syncId, slot, 0, SlotActionType.QUICK_MOVE);
                        neededForLayer.put(currentItem, Math.max(0, stillNeed - cnt));
                    } else {
                        int half = (cnt + 1) / 2;
                        click(client, h.syncId, slot, 1, SlotActionType.PICKUP);
                        neededForLayer.put(currentItem, Math.max(0, stillNeed - half));
                    }
                    delay.markActed(HumanDelay.ActionType.GUI_CLICK);
                    stateEnteredMs = System.currentTimeMillis();
                }

                case CLOSING_FOR_NEXT -> {
                    if (!delay.canAct(HumanDelay.ActionType.GUI_CLOSE_WAIT)) return;
                    if (!neededForLayer.isEmpty()
                        && InvHelper.countEmptySlots(player.getInventory()) > Config.get().orderMinFreeSlotsToKeep) {
                        transition(State.SEND_ORDER_CMD);
                    } else {
                        state = State.IDLE;
                    }
                }

                case IDLE -> {}
            }
        }

        private void closeAndNext(MinecraftClient client, HumanDelay delay) {
            if (client.player != null) client.player.closeHandledScreen();
            delay.markActed(HumanDelay.ActionType.GUI_CLOSE_WAIT);
            currentItem = null;
            if (!neededForLayer.isEmpty()) transition(State.CLOSING_FOR_NEXT);
            else state = State.IDLE;
        }

        private int findSlotByName(GenericContainerScreenHandler h, String keyword, int fallback) {
            int size = h.getRows() * 9;
            String kw = keyword.toLowerCase(Locale.ROOT);
            for (int i = 0; i < size; i++) {
                ItemStack s = h.getSlot(i).getStack();
                if (!s.isEmpty() && s.getName().getString().toLowerCase(Locale.ROOT).contains(kw)) return i;
            }
            if (fallback >= 0 && fallback < size && !h.getSlot(fallback).getStack().isEmpty()) return fallback;
            return -1;
        }

        private void putCursorBack(MinecraftClient client) {
            if (!(client.currentScreen instanceof GenericContainerScreen screen)) return;
            GenericContainerScreenHandler h = screen.getScreenHandler();
            int size = h.getRows() * 9;
            for (int i = size; i < h.slots.size(); i++) {
                if (h.getSlot(i).getStack().isEmpty()) {
                    click(client, h.syncId, i, 0, SlotActionType.PICKUP);
                    return;
                }
            }
        }

        private void click(MinecraftClient c, int syncId, int slot, int btn, SlotActionType type) {
            if (c.interactionManager != null && c.player != null) {
                c.interactionManager.clickSlot(syncId, slot, btn, type, c.player);
            }
        }

        private boolean isDecorative(ItemStack s) {
            String id = s.getItem().toString().toLowerCase(Locale.ROOT);
            return id.contains("glass_pane") || s.isOf(Items.BARRIER);
        }

        private void transition(State next) {
            this.state = next;
            this.stateEnteredMs = System.currentTimeMillis();
        }
    }

    // ===================== 2. AUTO /SELL >= 8 XO RONG =====================
    public static final class AutoSellBuckets {
        private enum State { IDLE, SEND_SELL, WAIT_GUI, MOVING, CLOSING }

        private State state = State.IDLE;
        private long stateEnteredMs = 0L;
        private long lastFinishedMs = 0L;

        public boolean isActive() { return state != State.IDLE; }

        public boolean shouldTrigger(ClientPlayerEntity player) {
            if (!Config.get().autoSellBucketsEnabled || state != State.IDLE) return false;
            if (System.currentTimeMillis() - lastFinishedMs < 4000L) return false;
            return InvHelper.countItem(player.getInventory(), Items.BUCKET) >= Config.get().emptyBucketSellThreshold;
        }

        public void start() { transition(State.SEND_SELL); }

        public void abort(MinecraftClient client) {
            if (client.player != null && client.currentScreen instanceof GenericContainerScreen) {
                client.player.closeHandledScreen();
            }
            state = State.IDLE;
        }

        public void tick(MinecraftClient client, HumanDelay delay) {
            if (state == State.IDLE || client.player == null || client.interactionManager == null) return;
            if (delay.isInMicroPause()) return;
            if (System.currentTimeMillis() - stateEnteredMs > 6000L) { abort(client); return; }

            ClientPlayerEntity player = client.player;
            switch (state) {
                case SEND_SELL -> {
                    if (!delay.canAct(HumanDelay.ActionType.CHAT_COMMAND)) return;
                    if (player.networkHandler != null) player.networkHandler.sendChatCommand(Config.get().sellCommand);
                    delay.markActed(HumanDelay.ActionType.CHAT_COMMAND);
                    transition(State.WAIT_GUI);
                }
                case WAIT_GUI -> {
                    if (!(client.currentScreen instanceof GenericContainerScreen)) return;
                    if (!delay.canAct(HumanDelay.ActionType.GUI_OPEN_WAIT)) return;
                    delay.markActed(HumanDelay.ActionType.GUI_OPEN_WAIT);
                    transition(State.MOVING);
                }
                case MOVING -> {
                    if (!(client.currentScreen instanceof GenericContainerScreen screen)) {
                        lastFinishedMs = System.currentTimeMillis();
                        state = State.IDLE;
                        return;
                    }
                    if (!delay.canAct(HumanDelay.ActionType.GUI_CLICK)) return;

                    GenericContainerScreenHandler h = screen.getScreenHandler();
                    int size = h.getRows() * 9;
                    boolean hasSpace = false;
                    for (int i = 0; i < size; i++) {
                        if (h.getSlot(i).getStack().isEmpty()) { hasSpace = true; break; }
                    }
                    if (!hasSpace) { transition(State.CLOSING); return; }

                    int bucketSlot = -1;
                    for (int i = size; i < h.slots.size(); i++) {
                        if (h.getSlot(i).getStack().isOf(Items.BUCKET)) { bucketSlot = i; break; }
                    }
                    if (bucketSlot == -1) { transition(State.CLOSING); return; }

                    client.interactionManager.clickSlot(h.syncId, bucketSlot, 0, SlotActionType.QUICK_MOVE, player);
                    delay.markActed(HumanDelay.ActionType.GUI_CLICK);
                    stateEnteredMs = System.currentTimeMillis();
                }
                case CLOSING -> {
                    if (!delay.canAct(HumanDelay.ActionType.GUI_CLOSE_WAIT)) return;
                    player.closeHandledScreen();
                    delay.markActed(HumanDelay.ActionType.GUI_CLOSE_WAIT);
                    lastFinishedMs = System.currentTimeMillis();
                    state = State.IDLE;
                }
                case IDLE -> {}
            }
        }

        private void transition(State next) {
            this.state = next;
            this.stateEnteredMs = System.currentTimeMillis();
        }
    }

    // ===================== 3. AUTO EAT (CHI AN THIT BO CHIN <= 3 DUI) =====================
    public static final class AutoEat {
        private boolean eating = false;
        private int previousSlot = -1;
        private long releaseAfterMs = 0L;

        public boolean isEating() { return eating; }

        public boolean shouldStartEating(ClientPlayerEntity player) {
            if (!Config.get().autoEatEnabled || player.isCreative() || player.isSpectator()) return false;
            if (player.getHungerManager().getFoodLevel() > Config.get().autoEatHungerThreshold) return false;
            return InvHelper.hasItemAnywhere(player.getInventory(), Items.COOKED_BEEF);
        }

        public void tick(MinecraftClient client, HumanDelay delay) {
            ClientPlayerEntity player = client.player;
            if (player == null || client.interactionManager == null) { stopEating(client); return; }

            if (!eating) {
                if (!shouldStartEating(player) || !delay.canAct(HumanDelay.ActionType.EAT_REACT)) return;
                previousSlot = InvHelper.getSelectedSlot(player.getInventory());
                if (!InvHelper.ensureItemInMainHand(client, Items.COOKED_BEEF, Config.get().foodHotbarSlot, delay)) return;

                eating = true;
                delay.markActed(HumanDelay.ActionType.EAT_REACT);
                client.options.useKey.setPressed(true);
                client.interactionManager.interactItem(player, Hand.MAIN_HAND);
                return;
            }

            boolean fullEnough = player.getHungerManager().getFoodLevel() >= Config.get().autoEatStopThreshold;
            boolean stillBeef = player.getMainHandStack().isOf(Items.COOKED_BEEF);

            if (fullEnough || !stillBeef) {
                if (releaseAfterMs == 0L) {
                    releaseAfterMs = System.currentTimeMillis() + HumanDelay.sampleGaussian(90, 210, 145, 30);
                    return;
                }
                if (System.currentTimeMillis() >= releaseAfterMs) {
                    stopEating(client);
                    if (previousSlot >= 0 && previousSlot < 9 && delay.canAct(HumanDelay.ActionType.SWITCH_HOTBAR)) {
                        InvHelper.setSelectedSlot(player.getInventory(), previousSlot);
                        delay.markActed(HumanDelay.ActionType.SWITCH_HOTBAR);
                    }
                    previousSlot = -1;
                                        releaseAfterMs = 0L;
                }
                return;
            }

            if (!player.isUsingItem() && delay.canAct(HumanDelay.ActionType.EAT_REACT)) {
                client.options.useKey.setPressed(true);
                client.interactionManager.interactItem(player, Hand.MAIN_HAND);
                delay.markActed(HumanDelay.ActionType.EAT_REACT);
            }
        }

        public void stopEating(MinecraftClient client) {
            if (eating && client != null && client.options != null) {
                client.options.useKey.setPressed(false);
            }
            eating = false;
            releaseAfterMs = 0L;
        }
    }

    // ===================== 4. XAY CHUNG CO-OP (5+ ACC) =====================
    public static final class CoopSync {
        private record Claim(String workerId, long expiresAtMs) {}

        private final String myWorkerId;
        private int minZ = 0, maxZ = 0;
        private final Map<BlockPos, Claim> claims = new ConcurrentHashMap<>();
        private final Map<String, BlockPos> teammatePos = new ConcurrentHashMap<>();
        private final Map<String, Integer> completedLayer = new ConcurrentHashMap<>();

        private ServerSocket serverSocket;
        private Socket clientSocket;
        private PrintWriter clientOut;
        private final List<PrintWriter> hostClients = new CopyOnWriteArrayList<>();
        private final ExecutorService pool = Executors.newCachedThreadPool();

        public CoopSync(String myWorkerId) { this.myWorkerId = myWorkerId; }

        public void configureBounds(int minZ, int maxZ) { this.minZ = minZ; this.maxZ = maxZ; }

        public void startNetwork() {
            stopNetwork();
            Config cfg = Config.get();
            if (!cfg.coopEnabled) return;

            if (cfg.coopIsHost) {
                pool.submit(() -> {
                    try {
                        serverSocket = new ServerSocket(cfg.coopPort);
                        while (!serverSocket.isClosed()) {
                            Socket s = serverSocket.accept();
                            PrintWriter out = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true);
                            hostClients.add(out);
                            pool.submit(() -> readLoop(s, out));
                        }
                    } catch (IOException ignored) {}
                });
            } else {
                pool.submit(() -> {
                    try {
                        clientSocket = new Socket(cfg.coopHostAddress, cfg.coopPort);
                        clientOut = new PrintWriter(new OutputStreamWriter(clientSocket.getOutputStream(), StandardCharsets.UTF_8), true);
                        readLoop(clientSocket, null);
                    } catch (IOException ignored) {}
                });
            }
        }

        public void stopNetwork() {
            try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
            try { if (clientSocket != null) clientSocket.close(); } catch (IOException ignored) {}
            hostClients.clear();
            clientOut = null;
        }

        private void readLoop(Socket socket, PrintWriter senderIfHost) {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    handle(line);
                    if (senderIfHost != null) broadcastFromHost(line, senderIfHost);
                }
            } catch (IOException ignored) {
            } finally {
                if (senderIfHost != null) hostClients.remove(senderIfHost);
            }
        }

        private void send(String msg) {
            if (!isEnabled()) return;
            if (Config.get().coopIsHost) broadcastFromHost(msg, null);
            else if (clientOut != null) clientOut.println(msg);
        }

        private void broadcastFromHost(String msg, PrintWriter exclude) {
            for (PrintWriter out : hostClients) {
                if (out != exclude) out.println(msg);
            }
        }

        private void handle(String line) {
            String[] p = line.split("\\|");
            if (p.length < 5 || p[1].equals(myWorkerId)) return;
            try {
                BlockPos pos = new BlockPos(Integer.parseInt(p[2]), Integer.parseInt(p[3]), Integer.parseInt(p[4]));
                switch (p[0]) {
                    case "CLAIM" -> claims.put(pos, new Claim(p[1], System.currentTimeMillis() + 8000L));
                    case "RELEASE" -> claims.remove(pos);
                    case "POS" -> teammatePos.put(p[1], pos);
                    case "LAYER_DONE" -> completedLayer.put(p[1], pos.getY());
                }
            } catch (NumberFormatException ignored) {}
        }

        public boolean isEnabled() { return Config.get().coopEnabled && Config.get().coopTotalWorkers > 1; }

        public boolean canWorkOn(BlockPos pos) {
            cleanup();
            Claim c = claims.get(pos);
            return c == null || c.workerId.equals(myWorkerId);
        }

        public synchronized boolean claimBlock(BlockPos pos) {
            cleanup();
            Claim c = claims.get(pos);
            if (c != null && !c.workerId.equals(myWorkerId)) return false;
            claims.put(pos, new Claim(myWorkerId, System.currentTimeMillis() + 8000L));
            send("CLAIM|" + myWorkerId + "|" + pos.getX() + "|" + pos.getY() + "|" + pos.getZ());
            return true;
        }

        public synchronized void releaseBlock(BlockPos pos) {
            Claim c = claims.get(pos);
            if (c != null && c.workerId.equals(myWorkerId)) {
                claims.remove(pos);
                send("RELEASE|" + myWorkerId + "|" + pos.getX() + "|" + pos.getY() + "|" + pos.getZ());
            }
        }

        public void broadcastMyPosition(BlockPos pos) {
            if (isEnabled()) send("POS|" + myWorkerId + "|" + pos.getX() + "|" + pos.getY() + "|" + pos.getZ());
        }

        public boolean isInMySector(BlockPos pos) {
            if (!isEnabled()) return true;
            int total = Math.max(1, Config.get().coopTotalWorkers);
            int idx = Math.max(0, Math.min(total - 1, Config.get().coopSectorIndex));
            int band = Math.max(1, (int) Math.ceil((double) Math.max(1, maxZ - minZ + 1) / total));
            int startZ = minZ + idx * band;
            return pos.getZ() >= startZ && pos.getZ() <= startZ + band - 1;
        }

        public double getAvoidancePenalty(BlockPos node) {
            double pen = 0.0;
            for (BlockPos p : teammatePos.values()) {
                double d2 = node.getSquaredDistance(p);
                if (d2 <= 2.25) pen += 65.0;
                else if (d2 <= 6.25) pen += 22.0;
            }
            return pen;
        }

        public boolean tryAdvanceLayer(int y) {
            completedLayer.put(myWorkerId, y);
            send("LAYER_DONE|" + myWorkerId + "|0|" + y + "|0");
            if (!isEnabled()) return true;
            if (completedLayer.size() < Config.get().coopTotalWorkers) return false;
            return completedLayer.values().stream().allMatch(v -> v >= y);
        }

        private void cleanup() {
            long now = System.currentTimeMillis();
            claims.entrySet().removeIf(e -> e.getValue().expiresAtMs < now);
        }
    }
}

