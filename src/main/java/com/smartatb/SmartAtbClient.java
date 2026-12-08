package com.smartatb;

import com.smartatb.AtbAutomation.CoopSync;
import com.smartatb.AtbCore.Config;
import com.smartatb.AtbCore.InvHelper;
import com.smartatb.AtbSchem.SchematicLoader;
import com.smartatb.AtbSchem.SchematicModel;
import com.smartatb.AtbWorld.BuildEngine;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.item.Items;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;

public final class SmartAtbClient implements ClientModInitializer {

    private static final KeyBinding.Category SMARTATB_CATEGORY =
        KeyBinding.Category.create(Identifier.of("smartatb", "main"));

    private BuildEngine engine;
    private SchematicModel loadedModel;
    private KeyBinding openMenuKey;
    private KeyBinding toggleBuildKey;
    private KeyBinding easyPlaceKey;

    @Override
    public void onInitializeClient() {
        CoopSync coop = new CoopSync("acc-" + UUID.randomUUID().toString().substring(0, 8));
        this.engine = new BuildEngine(coop);

        this.openMenuKey = KeyBindingHelper.registerKeyBinding(
            new KeyBinding("key.smartatb.menu", GLFW.GLFW_KEY_F8, SMARTATB_CATEGORY)
        );
        this.easyPlaceKey = KeyBindingHelper.registerKeyBinding(
            new KeyBinding("key.smartatb.easyplace", GLFW.GLFW_KEY_F9, SMARTATB_CATEGORY)
        );
        this.toggleBuildKey = KeyBindingHelper.registerKeyBinding(
            new KeyBinding("key.smartatb.toggle", GLFW.GLFW_KEY_F10, SMARTATB_CATEGORY)
        );

        ClientSendMessageEvents.ALLOW_CHAT.register(this::handleBbCommand);
        ClientTickEvents.END_CLIENT_TICK.register(this::onEndTick);
        HudElementRegistry.addLast(
            Identifier.of("smartatb", "progress_hud"),
            (drawContext, tickCounter) -> renderHud(drawContext)
        );
    }

    private void onEndTick(MinecraftClient client) {
        while (openMenuKey.wasPressed()) {
            client.setScreen(new ConfigScreen(engine));
        }

        while (toggleBuildKey.wasPressed()) {
            boolean next = !engine.isRunning();
            engine.setRunning(next, client);
            if (client.player != null) {
                client.player.sendMessage(Text.literal(next ? "§a[SmartATB] BAT" : "§e[SmartATB] TAT"), true);
            }
        }

        if (easyPlaceKey.isPressed() && Config.get().easyPlaceEnabled
            && client.player != null && client.world != null
            && client.crosshairTarget instanceof BlockHitResult bhr
            && bhr.getType() == HitResult.Type.BLOCK) {
            BlockPos targetPos = bhr.getBlockPos().offset(bhr.getSide());
            engine.getPlanner().getAt(targetPos).ifPresent(entry ->
                engine.getEasyPlace().tryAssistManualPlace(
                    client, entry.pos(), entry.state(), engine.getDelay(), engine.getRotator()
                )
            );
        }

        engine.onTick(client);
    }

    private boolean handleBbCommand(String raw) {
        if (!raw.startsWith(".bb")) return true;
        MinecraftClient client = MinecraftClient.getInstance();
        String[] args = raw.trim().split("\\s+");

        if (args.length == 1 || args[1].equalsIgnoreCase("help")) {
            chat(client, "§a[SmartATB] Lenh .bb:");
            chat(client, "§7.bb sync §f- Lay schem dang load trong Litematica & tu chay");
            chat(client, "§7.bb load <file> §f- Tai file tu .minecraft/schematics/");
            chat(client, "§7.bb origin §f- Dat goc schem ngay chan");
            chat(client, "§7.bb start / stop §f- Bat/tat AutoBuild");
            chat(client, "§7.bb coop host <so_acc> [port] §f- Mo phong xay chung");
            chat(client, "§7.bb coop join <ip> <port> <sector> <so_acc>");
            return false;
        }

        switch (args[1].toLowerCase(Locale.ROOT)) {
            case "sync" -> {
                if (!engine.syncFromLitematicaNow(client, true)) {
                    chat(client, "§cKhong thay schem nao dang bat trong Litematica.");
                }
            }
            case "load" -> {
                if (args.length < 3) { chat(client, "§cDung: .bb load <ten_file>"); return false; }
                Path path = client.runDirectory.toPath().resolve("schematics").resolve(args[2]);
                try {
                    loadedModel = SchematicLoader.load(path);
                    if (client.player != null) loadedModel.setOrigin(client.player.getBlockPos());
                    engine.getPlanner().load(loadedModel.getName(), loadedModel.toWorldBlocks(), engine.getCoop());
                    chat(client, "§aDa tai " + loadedModel.getName() + " (" + loadedModel.getTotalBlockCount() + " blocks)");
                    if (LitematicaBridge.autoStartOnLoad) engine.setRunning(true, client);
                } catch (Exception e) {
                    chat(client, "§cLoi tai file: " + e.getMessage());
                }
            }
            case "origin" -> {
                if (loadedModel == null || client.player == null) { chat(client, "§cChua tai schem."); return false; }
                BlockPos pos = client.player.getBlockPos();
                loadedModel.setOrigin(pos);
                engine.getPlanner().load(loadedModel.getName(), loadedModel.toWorldBlocks(), engine.getCoop());
                chat(client, "§aDat goc schem tai " + pos.toShortString());
            }
            case "start" -> { engine.setRunning(true, client); chat(client, "§aSmartATB: BAT"); }
            case "stop" -> { engine.setRunning(false, client); chat(client, "§eSmartATB: TAT"); }
            case "coop" -> handleCoop(client, args);
            default -> chat(client, "§cGo .bb help de xem lenh.");
        }
        return false;
    }

    private void handleCoop(MinecraftClient client, String[] args) {
        Config cfg = Config.get();
        try {
            if (args.length >= 4 && args[2].equalsIgnoreCase("host")) {
                cfg.coopEnabled = true;
                cfg.coopIsHost = true;
                cfg.coopSectorIndex = 0;
                cfg.coopTotalWorkers = Integer.parseInt(args[3]);
                cfg.coopPort = args.length >= 5 ? Integer.parseInt(args[4]) : 25590;
                engine.getCoop().startNetwork();
                chat(client, "§aCo-op HOST port " + cfg.coopPort + " (" + cfg.coopTotalWorkers + " acc)");
            } else if (args.length >= 7 && args[2].equalsIgnoreCase("join")) {
                cfg.coopEnabled = true;
                cfg.coopIsHost = false;
                cfg.coopHostAddress = args[3];
                cfg.coopPort = Integer.parseInt(args[4]);
                cfg.coopSectorIndex = Integer.parseInt(args[5]);
                cfg.coopTotalWorkers = Integer.parseInt(args[6]);
                engine.getCoop().startNetwork();
                chat(client, "§aCo-op WORKER sector " + cfg.coopSectorIndex + "/" + cfg.coopTotalWorkers);
            } else {
                chat(client, "§cDung: .bb coop host <so_acc> [port] | .bb coop join <ip> <port> <sector> <so_acc>");
            }
        } catch (NumberFormatException e) {
            chat(client, "§cSai dinh dang so.");
        }
    }

    private void chat(MinecraftClient client, String msg) {
        if (client.player != null) client.player.sendMessage(Text.literal(msg), false);
    }

    private void renderHud(DrawContext ctx) {
        if (!Config.get().showHud) return;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.world == null || client.options.hudHidden) return;

        int x = 10, y = 10, w = 245, h = 80;
        ctx.fill(x, y, x + w, y + h, 0xAA141821);
        ctx.fill(x, y, x + w, y + 2, engine.isRunning() ? 0xFF38D39F : 0xFF6B7280);

        String title = "SmartATB [" + (engine.isRunning() ? "ON" : "OFF") + "] " + engine.getPlanner().getLoadedName();
        ctx.drawText(client.textRenderer, title, x + 7, y + 6, 0xFFFFFFFF, true);

        double pct = engine.getPlanner().getProgressPercent(client.world);
        String layer = String.format(Locale.US, "Tang Y: %d/%d | %.1f%%",
            engine.getPlanner().getCurrentY(), engine.getPlanner().getMaxY(), pct);
        ctx.drawText(client.textRenderer, layer, x + 7, y + 19, 0xFFE5E7EB, true);

        int buckets = InvHelper.countItem(client.player.getInventory(), Items.BUCKET);
        int beef = InvHelper.countItem(client.player.getInventory(), Items.COOKED_BEEF);
        String info = "Xo: " + buckets + "/" + Config.get().emptyBucketSellThreshold
            + " | Bo: " + beef + " | EP: " + (Config.get().easyPlaceEnabled ? "ON" : "OFF");
        ctx.drawText(client.textRenderer, info, x + 7, y + 32, 0xFF93C5FD, true);
        ctx.drawText(client.textRenderer, "AutoSync: " + (LitematicaBridge.autoSyncEnabled ? "ON" : "OFF")
            + " | AutoRun: " + (LitematicaBridge.autoStartOnLoad ? "ON" : "OFF"), x + 7, y + 45, 0xFFA7F3D0, true);
        ctx.drawText(client.textRenderer, "TT: " + engine.getStatus(), x + 7, y + 58, 0xFFFDE68A, true);

        int bx = x + 7, by = y + 71, bw = w - 14;
        ctx.fill(bx, by, bx + bw, by + 4, 0xFF374151);
        int fw = (int) Math.round(bw * Math.max(0.0, Math.min(100.0, pct)) / 100.0);
        ctx.fill(bx, by, bx + fw, by + 4, 0xFF38D39F);
    }

    private static final class ConfigScreen extends Screen {
        private final BuildEngine engine;

        ConfigScreen(BuildEngine engine) {
            super(Text.literal("SmartATB 1.21.11 Settings"));
            this.engine = engine;
        }

        @Override
        protected void init() {
            Config cfg = Config.get();
            int cx = this.width / 2, y = 28, bw = 240, bh = 18, gap = 21;

            addBtn(cx, y, bw, bh, "AutoBuild: " + onOff(engine.isRunning()), b -> {
                engine.setRunning(!engine.isRunning(), MinecraftClient.getInstance());
                b.setMessage(Text.literal("AutoBuild: " + onOff(engine.isRunning())));
            }); y += gap;

            addBtn(cx, y, bw, bh, "Auto Load Litematica: " + onOff(LitematicaBridge.autoSyncEnabled), b -> {
                LitematicaBridge.autoSyncEnabled = !LitematicaBridge.autoSyncEnabled;
                b.setMessage(Text.literal("Auto Load Litematica: " + onOff(LitematicaBridge.autoSyncEnabled)));
            }); y += gap;

            addBtn(cx, y, bw, bh, "Tu dong xay khi load schem: " + onOff(LitematicaBridge.autoStartOnLoad), b -> {
                LitematicaBridge.autoStartOnLoad = !LitematicaBridge.autoStartOnLoad;
                b.setMessage(Text.literal("Tu dong xay khi load schem: " + onOff(LitematicaBridge.autoStartOnLoad)));
            }); y += gap;

            addBtn(cx, y, bw, bh, "Sync Litematica ngay & Chay", b -> {
                engine.syncFromLitematicaNow(MinecraftClient.getInstance(), true);
                this.close();
            }); y += gap;

            addBtn(cx, y, bw, bh, "Ngoi Sneak khi dat: " + onOff(cfg.sneakBeforePlace), b -> {
                cfg.sneakBeforePlace = !cfg.sneakBeforePlace;
                b.setMessage(Text.literal("Ngoi Sneak khi dat: " + onOff(cfg.sneakBeforePlace)));
            }); y += gap;

            addBtn(cx, y, bw, bh, "EasyPlace (No Meteor): " + onOff(cfg.easyPlaceEnabled), b -> {
                cfg.easyPlaceEnabled = !cfg.easyPlaceEnabled;
                b.setMessage(Text.literal("EasyPlace (No Meteor): " + onOff(cfg.easyPlaceEnabled)));
            }); y += gap;

            addBtn(cx, y, bw, bh, "Auto /order ca tang Y: " + onOff(cfg.autoOrderRestockEnabled), b -> {
                cfg.autoOrderRestockEnabled = !cfg.autoOrderRestockEnabled;
                b.setMessage(Text.literal("Auto /order ca tang Y: " + onOff(cfg.autoOrderRestockEnabled)));
            }); y += gap;

            addBtn(cx, y, bw, bh, "Auto /sell 8 xo rong: " + onOff(cfg.autoSellBucketsEnabled), b -> {
                cfg.autoSellBucketsEnabled = !cfg.autoSellBucketsEnabled;
                b.setMessage(Text.literal("Auto /sell 8 xo rong: " + onOff(cfg.autoSellBucketsEnabled)));
            }); y += gap;

            addBtn(cx, y, bw, bh, "AutoEat Thit Bo (<=3 dui): " + onOff(cfg.autoEatEnabled), b -> {
                cfg.autoEatEnabled = !cfg.autoEatEnabled;
                b.setMessage(Text.literal("AutoEat Thit Bo (<=3 dui): " + onOff(cfg.autoEatEnabled)));
            }); y += gap;

            addBtn(cx, y, bw, bh, "Co-op (" + cfg.coopTotalWorkers + " acc): " + onOff(cfg.coopEnabled), b -> {
                cfg.coopEnabled = !cfg.coopEnabled;
                if (cfg.coopEnabled) engine.getCoop().startNetwork();
                else engine.getCoop().stopNetwork();
                b.setMessage(Text.literal("Co-op (" + cfg.coopTotalWorkers + " acc): " + onOff(cfg.coopEnabled)));
            }); y += gap + 4;

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Dong"), b -> this.close())
                .dimensions(cx - 60, y, 120, bh).build());
        }

        private void addBtn(int cx, int y, int bw, int bh, String label, ButtonWidget.PressAction action) {
            this.addDrawableChild(ButtonWidget.builder(Text.literal(label), action)
                .dimensions(cx - bw / 2, y, bw, bh).build());
        }

        private String onOff(boolean v) { return v ? "ON" : "OFF"; }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            super.render(context, mouseX, mouseY, delta);
            context.drawCenteredTextWithShadow(this.textRenderer, this.title, this.width / 2, 10, 0xFFFFFFFF);
        }
    }
                                          }
