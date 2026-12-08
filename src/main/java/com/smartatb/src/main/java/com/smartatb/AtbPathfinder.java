package com.smartatb;

import com.smartatb.AtbAutomation.CoopSync;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;

import java.util.*;

/**
 * Bo tim duong A* doc lap (khong Baritone):
 * - Di duoc tren kinh, slab, hopper, chest, bang, cau thang (kiem tra collision shape).
 * - Neu dung xa farm, tu dong di tung chang den diem gan muc tieu nhat.
 */
public final class AtbPathfinder {

    private record Node(BlockPos pos, double g, double f, Node parent) {}

    public List<BlockPos> findPath(ClientWorld world, BlockPos start, BlockPos target, CoopSync coop) {
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::f));
        Map<BlockPos, Double> bestG = new HashMap<>();
        Node startNode = new Node(start, 0.0, Math.sqrt(start.getSquaredDistance(target)), null);
        open.add(startNode);
        bestG.put(start, 0.0);

        Node closest = startNode;
        double closestDist = start.getSquaredDistance(target);

        int steps = 0;
        while (!open.isEmpty() && steps++ < 2200) {
            Node cur = open.poll();
            double d2 = cur.pos.getSquaredDistance(target);
            if (d2 < closestDist && !cur.pos.equals(target) && !cur.pos.up().equals(target)) {
                closestDist = d2;
                closest = cur;
            }
            if (d2 >= 2.25 && d2 <= 14.5 && !cur.pos.equals(target) && !cur.pos.up().equals(target)) {
                return rebuild(cur);
            }
            for (BlockPos nxt : neighbors(world, cur.pos)) {
                double cost = Math.sqrt(cur.pos.getSquaredDistance(nxt));
                if (coop != null && coop.isEnabled()) cost += coop.getAvoidancePenalty(nxt);
                if (!hasFloor(world, nxt.down())) cost += 6.0;
                double ng = cur.g + cost;
                if (ng < bestG.getOrDefault(nxt, Double.MAX_VALUE)) {
                    bestG.put(nxt, ng);
                    open.add(new Node(nxt, ng, ng + Math.sqrt(nxt.getSquaredDistance(target)), cur));
                }
            }
        }
        return closest != startNode ? rebuild(closest) : List.of();
    }

    private List<BlockPos> rebuild(Node end) {
        LinkedList<BlockPos> path = new LinkedList<>();
        for (Node n = end; n != null; n = n.parent) path.addFirst(n.pos);
        return path;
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
        if (!hasFloor(w, feet.down()) || !isPassable(w, feet) || !isPassable(w, feet.up())) return false;
        BlockState fl = w.getBlockState(feet.down());
        return !fl.isOf(Blocks.LAVA) && !fl.isOf(Blocks.MAGMA_BLOCK) && !fl.isOf(Blocks.CACTUS) && !fl.isOf(Blocks.CAMPFIRE);
    }

    private boolean hasFloor(ClientWorld w, BlockPos p) {
        BlockState s = w.getBlockState(p);
        return !s.isAir() && !s.getCollisionShape(w, p).isEmpty();
    }

    private boolean isPassable(ClientWorld w, BlockPos p) {
        BlockState s = w.getBlockState(p);
        return s.getCollisionShape(w, p).isEmpty() && !s.isOf(Blocks.LAVA);
    }
}
