package com.smartatb;

import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.BlockView;

import java.lang.reflect.Method;
import java.util.*;

/**
 * Tu dong lay schematic ban dang load trong Litematica (dung Reflection, khong can them dependency khi build).
 */
public final class LitematicaBridge {

    public static boolean autoSyncEnabled = true;
    public static boolean autoStartOnLoad = true;

    public record SyncedSchematic(String signature, String displayName, Map<BlockPos, BlockState> worldBlocks) {}

    private static boolean checkedAvailable = false;
    private static boolean available = false;
    private static Method getSchematicWorldMethod;
    private static Method getPlacementManagerMethod;

    private LitematicaBridge() {}

    public static boolean isLitematicaInstalled() {
        if (!checkedAvailable) {
            checkedAvailable = true;
            try {
                Class<?> worldHandler = Class.forName("fi.dy.masa.litematica.world.SchematicWorldHandler");
                getSchematicWorldMethod = worldHandler.getMethod("getSchematicWorld");
                Class<?> dataManager = Class.forName("fi.dy.masa.litematica.data.DataManager");
                getPlacementManagerMethod = dataManager.getMethod("getSchematicPlacementManager");
                available = true;
            } catch (Throwable ignored) {
                available = false;
            }
        }
        return available;
    }

    public static String getActiveSignature() {
        if (!isLitematicaInstalled()) return "";
        try {
            Object schemWorld = getSchematicWorldMethod.invoke(null);
            if (!(schemWorld instanceof BlockView)) return "";
            Object manager = getPlacementManagerMethod.invoke(null);
            if (manager == null) return "";
            List<?> placements = invokeList(manager, "getAllSchematicsPlacements");
            if (placements == null || placements.isEmpty()) return "";

            StringBuilder sig = new StringBuilder();
            for (Object p : placements) {
                if (!invokeBool(p, "isEnabled", true)) continue;
                String name = invokeString(p, "getName", "Litematica");
                BlockPos origin = invokeBlockPos(p, "getOrigin");
                sig.append(name).append('@')
                   .append(origin != null ? origin.toShortString() : "0,0,0").append(';');
            }
            return sig.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static Optional<SyncedSchematic> readActiveSchematic(MinecraftClient client) {
        if (!isLitematicaInstalled() || client.player == null || client.world == null) return Optional.empty();
        try {
            Object rawWorld = getSchematicWorldMethod.invoke(null);
            if (!(rawWorld instanceof BlockView schemWorld)) return Optional.empty();
            Object manager = getPlacementManagerMethod.invoke(null);
            if (manager == null) return Optional.empty();
            List<?> placements = invokeList(manager, "getAllSchematicsPlacements");
            if (placements == null || placements.isEmpty()) return Optional.empty();

            Map<BlockPos, BlockState> blocks = new HashMap<>();
            StringBuilder sig = new StringBuilder();
            String firstName = null;
            List<BlockPos[]> boxes = new ArrayList<>();

            for (Object p : placements) {
                if (!invokeBool(p, "isEnabled", true)) continue;
                String name = invokeString(p, "getName", "Litematica");
                if (firstName == null) firstName = name;
                BlockPos origin = invokeBlockPos(p, "getOrigin");
                sig.append(name).append('@')
                   .append(origin != null ? origin.toShortString() : "0,0,0").append(';');
                extractPlacementBoxes(p, boxes);
            }
            if (sig.isEmpty()) return Optional.empty();

            BlockPos.Mutable mut = new BlockPos.Mutable();
            int scanned = 0;
            for (BlockPos[] box : boxes) {
                int minX = Math.min(box[0].getX(), box[1].getX());
                int minY = Math.min(box[0].getY(), box[1].getY());
                int minZ = Math.min(box[0].getZ(), box[1].getZ());
                int maxX = Math.max(box[0].getX(), box[1].getX());
                int maxY = Math.max(box[0].getY(), box[1].getY());
                int maxZ = Math.max(box[0].getZ(), box[1].getZ());
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        for (int x = minX; x <= maxX; x++) {
                            if (++scanned > 2_500_000) break;
                            mut.set(x, y, z);
                            BlockState st = schemWorld.getBlockState(mut);
                            if (st != null && !st.isAir()) blocks.put(mut.toImmutable(), st);
                        }
                    }
                }
            }

            // Du phong: neu khong doc duoc box thi quet truc tiep quanh nguoi choi ban kinh 48 block
            if (blocks.isEmpty()) {
                BlockPos c = client.player.getBlockPos();
                int r = 48;
                int minY = Math.max(client.world.getBottomY(), c.getY() - 32);
                int maxY = Math.min(client.world.getBottomY() + client.world.getHeight() - 1, c.getY() + 64);
                for (int y = minY; y <= maxY; y++) {
                    for (int z = c.getZ() - r; z <= c.getZ() + r; z++) {
                        for (int x = c.getX() - r; x <= c.getX() + r; x++) {
                            mut.set(x, y, z);
                            BlockState st = schemWorld.getBlockState(mut);
                            if (st != null && !st.isAir()) blocks.put(mut.toImmutable(), st);
                        }
                    }
                }
            }

            if (blocks.isEmpty()) return Optional.empty();
            return Optional.of(new SyncedSchematic(sig.toString(), firstName != null ? firstName : "Litematica", blocks));
        } catch (Throwable ignored) {
            return Optional.empty();
        }
    }

    private static void extractPlacementBoxes(Object placement, List<BlockPos[]> out) {
        for (String mName : new String[]{"getEclosingBox", "getEnclosingBox"}) {
            try {
                Object box = placement.getClass().getMethod(mName).invoke(placement);
                if (addBoxObject(box, out)) return;
            } catch (Throwable ignored) {}
        }
        try {
            Object res = placement.getClass().getMethod("getAllSubRegionBoxes").invoke(placement);
            if (res instanceof Collection<?> col) {
                for (Object b : col) addBoxObject(b, out);
            } else if (res instanceof Map<?, ?> map) {
                for (Object b : map.values()) addBoxObject(b, out);
            }
        } catch (Throwable ignored) {}
    }

    private static boolean addBoxObject(Object box, List<BlockPos[]> out) {
        if (box == null) return false;
        BlockPos p1 = invokeBlockPos(box, "getPos1");
        BlockPos p2 = invokeBlockPos(box, "getPos2");
        if (p1 != null && p2 != null) {
            out.add(new BlockPos[]{p1, p2});
            return true;
        }
        return false;
    }

    private static List<?> invokeList(Object obj, String name) {
        try {
            Object r = obj.getClass().getMethod(name).invoke(obj);
            if (r instanceof List<?> l) return l;
            if (r instanceof Collection<?> c) return new ArrayList<>(c);
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean invokeBool(Object obj, String name, boolean def) {
        try {
            Object r = obj.getClass().getMethod(name).invoke(obj);
            if (r instanceof Boolean b) return b;
        } catch (Throwable ignored) {}
        return def;
    }

    private static String invokeString(Object obj, String name, String def) {
        try {
            Object r = obj.getClass().getMethod(name).invoke(obj);
            if (r instanceof String s && !s.isBlank()) return s;
        } catch (Throwable ignored) {}
        return def;
    }

    private static BlockPos invokeBlockPos(Object obj, String name) {
        try {
            Object r = obj.getClass().getMethod(name).invoke(obj);
            if (r instanceof BlockPos p) return p;
        } catch (Throwable ignored) {}
        return null;
    }
                    }
