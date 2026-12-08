package com.smartatb;

import com.smartatb.AtbAutomation.*;
import com.smartatb.AtbCore.*;
import net.minecraft.block.*;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.nbt.*;
import net.minecraft.registry.Registries;
import net.minecraft.state.property.Property;
import net.minecraft.state.property.Properties;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public final class AtbWorld {

    private AtbWorld() {}

    // ===================== 1. SCHEMATIC MODEL & LOADER =====================
    public static final class SchematicModel {
        private final String name;
        private final Map<BlockPos, BlockState> relativeBlocks;
        private BlockPos origin = BlockPos.ORIGIN;

        public SchematicModel(String name, Map<BlockPos, BlockState> relativeBlocks) {
            this.name = name;
            this.relativeBlocks = new HashMap<>(relativeBlocks);
        }

        public String getName() { return name; }
        public void setOrigin(BlockPos origin) { this.origin = origin; }
        public int getTotalBlockCount() { return relativeBlocks.size(); }

        public Map<BlockPos, BlockState> toWorldBlocks() {
            Map<BlockPos, BlockState> out = new HashMap<>(relativeBlocks.size());
            for (Map.Entry<BlockPos, BlockState> e : relativeBlocks.entrySet()) {
                out.put(e.getKey().add(origin), e.getValue());
            }
            return out;
        }
    }

    public static final class SchematicLoader {
        public static SchematicModel load(Path file) throws IOException {
            String lower = file.getFileName().toString().toLowerCase(Locale.ROOT);
            try (InputStream in = Files.newInputStream(file)) {
                NbtCompound root = NbtIo.readCompressed(in, NbtSizeTracker.ofUnlimitedBytes());
                if (lower.endsWith(".litematic")) return parseLitematic(file.getFileName().toString(), root);
                if (lower.endsWith(".schem")) return parseSponge(file.getFileName().toString(), root);
                if (lower.endsWith(".nbt")) return parseVanilla(file.getFileName().toString(), root);
                throw new IOException("Chi ho tro .litematic, .schem, .nbt");
            }
        }

        private static SchematicModel parseLitematic(String name, NbtCompound root) {
            Map<BlockPos, BlockState> blocks = new HashMap<>();
            NbtCompound regions = root.getCompoundOrEmpty("Regions");
            for (String rName : regions.getKeys()) {
                NbtCompound reg = regions.getCompoundOrEmpty(rName);
                NbtCompound pos = reg.getCompoundOrEmpty("Position");
                NbtCompound size = reg.getCompoundOrEmpty("Size");

                int ox = pos.getInt("x", 0), oy = pos.getInt("y", 0), oz = pos.getInt("z", 0);
                int sx = size.getInt("x", 0), sy = size.getInt("y", 0), sz = size.getInt("z", 0);
                int ax = Math.abs(sx), ay = Math.abs(sy), az = Math.abs(sz);
                if (ax == 0 || ay == 0 || az == 0) continue;

                int minX = sx < 0 ? ox + sx + 1 : ox;
                int minY = sy < 0 ? oy + sy + 1 : oy;
                int minZ = sz < 0 ? oz + sz + 1 : oz;

                NbtList pList = reg.getListOrEmpty("BlockStatePalette");
                List<BlockState> palette = new ArrayList<>(pList.size());
                for (int i = 0; i < pList.size(); i++) palette.add(parseStateNbt(pList.getCompoundOrEmpty(i)));
                if (palette.isEmpty()) continue;

                long[] data = reg.getLongArray("BlockStates").orElse(new long[0]);
                int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(Math.max(1, palette.size() - 1)));
                long mask = (1L << bits) - 1L;
                long total = (long) ax * ay * az;

                for (long idx = 0; idx < total; idx++) {
                    long bitIdx = idx * bits;
                    int sl = (int) (bitIdx >>> 6), sb = (int) (bitIdx & 63L);
                    if (sl >= data.length) break;
                    long val = (data[sl] >>> sb) & mask;
                    if (sb + bits > 64 && sl + 1 < data.length) val |= (data[sl + 1] << (64 - sb)) & mask;
                    int pid = (int) val;
                    if (pid < 0 || pid >= palette.size()) continue;
                    BlockState st = palette.get(pid);
                    if (st.isAir()) continue;

                    int x = (int) (idx % ax);
                    int z = (int) ((idx / ax) % az);
                    int y = (int) (idx / ((long) ax * az));
                    blocks.put(new BlockPos(minX + x, minY + y, minZ + z), st);
                }
            }
            return new SchematicModel(name, blocks);
        }

        private static SchematicModel parseSponge(String name, NbtCompound root) {
            Map<BlockPos, BlockState> blocks = new HashMap<>();
            NbtCompound sc = root.contains("Schematic") ? root.getCompoundOrEmpty("Schematic") : root;
            int w = sc.getShort("Width", (short) 0) & 0xFFFF;
            int l = sc.getShort("Length", (short) 0) & 0xFFFF;
            NbtCompound bc = sc.contains("Blocks") ? sc.getCompoundOrEmpty("Blocks") : sc;
            NbtCompound pTag = bc.getCompoundOrEmpty("Palette");
            byte[] data = bc.contains("Data")
                ? bc.getByteArray("Data").orElse(new byte[0])
                : sc.getByteArray("BlockData").orElse(new byte[0]);

            Map<Integer, BlockState> map = new HashMap<>();
            for (String k : pTag.getKeys()) {
                int id = pTag.getInt(k, -1);
                if (id >= 0) map.put(id, parseStateString(k));
            }
            int i = 0, index = 0;
            while (i < data.length) {
                int val = 0, shift = 0;
                while (i < data.length) {
                    byte b = data[i++];
                    val |= (b & 0x7F) << shift;
                    if ((b & 0x80) == 0) break;
                    shift += 7;
                }
                BlockState st = map.getOrDefault(val, Blocks.AIR.getDefaultState());
                if (!st.isAir() && w > 0 && l > 0) {
                    int y = index / (w * l), rem = index % (w * l);
                    blocks.put(new BlockPos(rem % w, y, rem / w), st);
                }
                index++;
            }
            return new SchematicModel(name, blocks);
        }

        private static SchematicModel parseVanilla(String name, NbtCompound root) {
            Map<BlockPos, BlockState> blocks = new HashMap<>();
            NbtList pList = root.getListOrEmpty("palette");
            List<BlockState> pal = new ArrayList<>(pList.size());
            for (int i = 0; i < pList.size(); i++) pal.add(parseStateNbt(pList.getCompoundOrEmpty(i)));

            NbtList bList = root.getListOrEmpty("blocks");
            for (int i = 0; i < bList.size(); i++) {
                NbtCompound e = bList.getCompoundOrEmpty(i);
                int idx = e.getInt("state", -1);
                if (idx < 0 || idx >= pal.size()) continue;
                BlockState st = pal.get(idx);
                if (st.isAir()) continue;
                NbtList p = e.getListOrEmpty("pos");
                if (p.size() >= 3) blocks.put(new BlockPos(p.getInt(0, 0), p.getInt(1, 0), p.getInt(2, 0)), st);
            }
            return new SchematicModel(name, blocks);
        }

        private static BlockState parseStateNbt(NbtCompound tag) {
            Identifier id = Identifier.tryParse(tag.getString("Name", "minecraft:air"));
            Block b = id != null ? Registries.BLOCK.get(id) : Blocks.AIR;
            BlockState s = b.getDefaultState();
            NbtCompound props = tag.getCompoundOrEmpty("Properties");
            for (String k : props.getKeys()) {
                Property<?> p = b.getStateManager().getProperty(k);
                if (p != null) s = applyProp(s, p, props.getString(k, ""));
            }
            return s;
        }

        private static BlockState parseStateString(String raw) {
            int br = raw.indexOf('[');
            Identifier id = Identifier.tryParse(br >= 0 ? raw.substring(0, br) : raw);
            Block b = id != null ? Registries.BLOCK.get(id) : Blocks.AIR;
            BlockState s = b.getDefaultState();
            if (br >= 0 && raw.endsWith("]")) {
                for (String pair : raw.substring(br + 1, raw.length() - 1).split(",")) {
                    String[] kv = pair.split("=", 2);
                    if (kv.length != 2) continue;
                    Property<?> p = b.getStateManager().getProperty(kv[0].trim());
                    if (p != null) s = applyProp(s, p, kv[1].trim());
                }
            }
            return s;
        }

        private static <T extends Comparable<T>> BlockState applyProp(BlockState s, Property<T> p, String v) {
            return p.parse(v).map(val -> s.with(p, val)).orElse(s);
        }
    }

    // ===================== 2. LAYER BUILD PLANNER =====================
    public static final class LayerPlanner {
        public enum Phase { SOLID(0), DIRECTIONAL(1), FRAGILE(2), FLUID(3); final int prio; Phase(int p) { prio = p; } }
        public record Task(BlockPos pos, BlockState expected, Phase phase, boolean needsBreak) {}
        public record Entry(BlockPos pos, BlockState state) {}

        private final Map<Integer, List<BlockPos>> layers = new TreeMap<>();
        private final Map<BlockPos, BlockState> map = new HashMap<>();
        private final Map<BlockPos, Integer> fails = new HashMap<>();
        private final Map<BlockPos, Long> deferred = new HashMap<>();
        private int currentY = 0, maxY = 0;

        public void load(Map<BlockPos, BlockState> blocks, CoopSync coop) {
            layers.clear(); map.clear(); fails.clear(); deferred.clear();
            map.putAll(blocks);
            int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
            for (BlockPos p : blocks.keySet()) {
                layers.computeIfAbsent(p.getY(), k -> new ArrayList<>()).add(p);
                if (p.getZ() < minZ) minZ = p.getZ();
                if (p.getZ() > maxZ) maxZ = p.getZ();
            }
            for (List<BlockPos> layer : layers.values()) {
                layer.sort((a, b) -> {
                    int z = Integer.compare(a.getZ(), b.getZ());
                    if (z != 0) return z;
                    return (a.getZ() % 2 == 0) ? Integer.compare(a.getX(), b.getX()) : Integer.compare(b.getX(), a.getX());
                });
            }
            if (!layers.isEmpty()) {
                currentY = layers.keySet().iterator().next();
                maxY = ((TreeMap<Integer, List<BlockPos>>) layers).lastKey();
                if (coop != null) coop.configureBounds(minZ, maxZ);
            }
        }

        public boolean isLoaded() { return !map.isEmpty(); }
        public Optional<Entry> getAt(BlockPos pos) {
            BlockState s = map.get(pos);
            return s != null ? Optional.of(new Entry(pos, s)) : Optional.empty();
        }

        public Map<Item, Integer> computeMissingForCurrentLayer(ClientWorld world, PlayerInventory inv, CoopSync coop) {
            Map<Item, Integer> req = new LinkedHashMap<>();
            for (BlockPos pos : layers.getOrDefault(currentY, List.of())) {
                if (coop != null && coop.isEnabled() && !coop.isInMySector(pos)) continue;
                BlockState exp = map.get(pos);
                if (isMatch(world.getBlockState(pos), exp)) continue;
                Item item = exp.getBlock().asItem();
                if (item != Items.AIR) req.merge(item, 1, Integer::sum);
            }
            Map<Item, Integer> missing = new LinkedHashMap<>();
            for (Map.Entry<Item, Integer> e : req.entrySet()) {
                int need = e.getValue() - InvHelper.countItem(inv, e.getKey());
                if (need > 0) missing.put(e.getKey(), need);
            }
            return missing;
        }

        public Optional<Task> selectNext(ClientWorld world, BlockPos playerPos, PlayerInventory inv, CoopSync coop) {
            long now = System.currentTimeMillis();
            while (currentY <= maxY) {
                List<Task> cand = new ArrayList<>();
                boolean unfinished = false;
                for (BlockPos pos : layers.getOrDefault(currentY, List.of())) {
                    BlockState exp = map.get(pos), act = world.getBlockState(pos);
                    if (isMatch(act, exp)) continue;
                    unfinished = true;
                    if (fails.getOrDefault(pos, 0) >= 3 || deferred.getOrDefault(pos, 0L) > now) continue;
                    if (coop != null && coop.isEnabled() && !coop.canWorkOn(pos)) continue;

                    boolean needsBreak = !act.isAir() && !act.isReplaceable();
                    Item item = exp.getBlock().asItem();
                    if (!needsBreak && item != Items.AIR && !InvHelper.hasItemAnywhere(inv, item)) continue;
                    cand.add(new Task(pos, exp, classify(exp), needsBreak));
                }
                if (!unfinished) {
                    if (coop != null && coop.isEnabled() && !coop.tryAdvanceLayer(currentY)) return Optional.empty();
                    currentY++;
                    continue;
                }
                if (cand.isEmpty()) return Optional.empty();
                int minP = cand.stream().mapToInt(t -> t.phase.prio).min().orElse(0);
                return cand.stream().filter(t -> t.phase.prio == minP).min(Comparator.comparingDouble(t -> {
                    double d = Math.sqrt(t.pos.getSquaredDistance(playerPos));
                    double secPen = (coop != null && coop.isEnabled() && !coop.isInMySector(t.pos)) ? 20.0 : 0.0;
                    return d + secPen;
                }));
            }
            return Optional.empty();
        }

        public static Phase classify(BlockState s) {
            Block b = s.getBlock();
            if (b instanceof FluidBlock || (s.contains(Properties.WATERLOGGED) && s.get(Properties.WATERLOGGED))) return Phase.FLUID;
            if (b instanceof RedstoneWireBlock || b instanceof TorchBlock || b instanceof AbstractRailBlock
                || b instanceof CarpetBlock || b instanceof SugarCaneBlock || b instanceof LeverBlock
                || b instanceof ButtonBlock || b instanceof RepeaterBlock || b instanceof ComparatorBlock) return Phase.FRAGILE;
            if (s.contains(Properties.HORIZONTAL_FACING) || s.contains(Properties.FACING)
                || b instanceof HopperBlock || b instanceof ChestBlock || b instanceof SlabBlock
                || b instanceof StairsBlock || b instanceof TrapdoorBlock) return Phase.DIRECTIONAL;
            return Phase.SOLID;
        }

        public static boolean isMatch(BlockState a, BlockState e) {
            if (a.getBlock() != e.getBlock()) return false;
            if (e.contains(Properties.FACING) && a.contains(Properties.FACING) && a.get(Properties.FACING) != e.get(Properties.FACING)) return false;
            if (e.contains(Properties.HORIZONTAL_FACING) && a.contains(Properties.HORIZONTAL_FACING) && a.get(Properties.HORIZONTAL_FACING) != e.get(Properties.HORIZONTAL_FACING)) return false;
            if (e.contains(Properties.SLAB_TYPE) && a.contains(Properties.SLAB_TYPE) && a.get(Properties.SLAB_TYPE) != e.get(Properties.SLAB_TYPE)) return false;
            if (e.contains(Properties.BLOCK_HALF) && a.contains(Properties.BLOCK_HALF) && a.get(Properties.BLOCK_HALF) != e.get(Properties.BLOCK_HALF)) return false;
            if (e.contains(Properties.AXIS) && a.contains(Properties.AXIS) && a.get(Properties.AXIS) != e.get(Properties.AXIS)) return false;
            return true;
        }

        public void defer(BlockPos pos, long ms) { deferred.put(pos, System.currentTimeMillis() + ms); }
        public void recordFail(BlockPos pos) { fails.merge(pos, 1, Integer::sum); defer(pos, 3800L); }
        public int getCurrentY() { return currentY; }
        public int getMaxY() { return maxY; }

        public double getProgressPercent(ClientWorld world) {
            if (map.isEmpty() || world == null) return 0.0;
            int done = 0;
            for (Map.Entry<BlockPos, BlockState> e : map.entrySet()) {
                if (isMatch(world.getBlockState(e.getKey()), e.getValue())) done++;
            }
            return (done * 100.0) / map.size();
        }
    }

    // ===================== 3. STANDALONE A* PATHFINDER =====================
    public static final class Pathfinder {
        private record Node(BlockPos pos, double g, double f, Node parent) {}

        public List<BlockPos> findPath(ClientWorld world, BlockPos start, BlockPos target, CoopSync coop) {
            PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::f));
            Map<BlockPos, Double> bestG = new HashMap<>();
            open.add(new Node(start, 0.0, Math.sqrt(start.getSquaredDistance(target)), null));
            bestG.put(start, 0.0);

            int steps = 0;
            while (!open.isEmpty() && steps++ < 1200) {
                Node cur = open.poll();
                double d2 = cur.pos.getSquaredDistance(target);
                if (d2 >= 2.25 && d2 <= 14.5 && !cur.pos.equals(target) && !cur.pos.up().equals(target)) {
                    LinkedList<BlockPos> path = new LinkedList<>();
                    for (Node n = cur; n != null; n = n.parent) path.addFirst(n.pos);
                    return path;
                }
                for (BlockPos nxt : neighbors(world, cur.pos)) {
                    double cost = Math.sqrt(cur.pos.getSquaredDistance(nxt));
                    if (coop != null && coop.isEnabled()) cost += coop.getAvoidancePenalty(nxt);
                    if (!isSolid(world, nxt.down())) cost += 6.0;
                    double ng = cur.g + cost;
                    if (ng < bestG.getOrDefault(nxt, Double.MAX_VALUE)) {
                        bestG.put(nxt, ng);
                        open.add(new Node(nxt, ng, ng + Math.sqrt(nxt.getSquaredDistance(target)), cur));
                    }
                }
            }
            return List.of();
        }

        private List<BlockPos> neighbors(ClientWorld w, BlockPos p) {
            List<BlockPos> list = new ArrayList<>(12);
            int[][] dirs = {{1,0},{-1,0},{0,1},{0,-1},{1,1},{1,-1},{-1,1},{-1,-1}};
            for (int[] d : dirs) {
                int dx = d[0], dz = d[1];
                if (dx != 0 && dz != 0 && (!isPassable(w, p.add(dx, 0, 0)) || !isPassable(w, p.add(0, 0, dz)))) continue;
                BlockPos flat = p.add(dx, 0, dz);
                if (canStand(w, flat)) { list.add(flat); continue; }
                BlockPos up = p.add(dx, 1, dz);
                if (isPassable(w, p.up(2)) && canStand(w, up)) { list.add(up); continue; }
                for (int drop = 1; drop <= 2; drop++) {
                    BlockPos dn = p.add(dx, -drop, dz);
                    if (canStand(w, dn)) { list.add(dn); break; }
                }
            }
            return list;
        }

        private boolean canStand(ClientWorld w, BlockPos feet) {
            if (!isSolid(w, feet.down()) || !isPassable(w, feet) || !isPassable(w, feet.up())) return false;
            BlockState fl = w.getBlockState(feet.down());
      
