package dev.mcmcp.action;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Lightweight bounded 3D A* local pathfinder & 2D walkability ASCII map generator.
 * Pure Java with a GridAccess abstraction so it is 100% JUnit-testable without Minecraft JVM.
 */
public final class LocalPathfinder {
    public static final int MAX_RADIUS = 36;
    public static final int MAX_NODE_EXPANSIONS = 2000;

    public interface GridAccess {
        boolean isSolid(int x, int y, int z);
        boolean isHazard(int x, int y, int z);

        /** True for blocks taller than 1.0 (e.g., fences, walls, closed fence gates) that cannot be stepped/jumped over. */
        default boolean isTallBarrier(int x, int y, int z) {
            return false;
        }

        /** True for passable water/shallow liquid where movement is slower but non-lethal. */
        default boolean isLiquid(int x, int y, int z) {
            return false;
        }
    }

    public record NodePos(int x, int y, int z) {}

    public record PathResult(boolean found, List<NodePos> waypoints, int expandedNodes, String reason) {}

    private LocalPathfinder() {}

    public static boolean isStandable(GridAccess grid, int x, int y, int z) {
        if (!grid.isSolid(x, y - 1, z)) return false;
        if (grid.isHazard(x, y - 1, z)) return false;
        if (grid.isTallBarrier(x, y - 1, z)) return false;
        if (grid.isSolid(x, y, z) || grid.isHazard(x, y, z) || grid.isTallBarrier(x, y, z)) return false;
        if (grid.isSolid(x, y + 1, z) || grid.isHazard(x, y + 1, z)) return false;
        return true;
    }

    /**
     * True when the exact target coordinates cannot be occupied by a player's feet/head
     * (solid block, tall barrier, or hazard at feet or head).
     */
    public static boolean isGoalBlocked(GridAccess grid, NodePos goal) {
        if (grid == null || goal == null) return false;
        int x = goal.x();
        int y = goal.y();
        int z = goal.z();
        return grid.isSolid(x, y, z)
                || grid.isSolid(x, y + 1, z)
                || grid.isHazard(x, y, z)
                || grid.isHazard(x, y + 1, z)
                || grid.isTallBarrier(x, y, z);
    }

    /**
     * Rolling-horizon local A* planner: when finalGoal exceeds local radius, plans a bounded
     * intermediate segment (~segmentStep blocks) along the vector toward finalGoal.
     * Fails fast with reason "goal_blocked" when finalGoal is within local radius and occupied by solid/hazard.
     */
    public static PathResult findRollingSegment(GridAccess grid, NodePos start, NodePos finalGoal, int segmentStep, int maxRadius, int maxExpansions) {
        int rad = Math.max(4, Math.min(maxRadius, MAX_RADIUS));
        int dx = finalGoal.x() - start.x();
        int dz = finalGoal.z() - start.z();
        if (Math.abs(dx) <= rad && Math.abs(dz) <= rad) {
            if (isGoalBlocked(grid, finalGoal)) {
                return new PathResult(false, List.of(), 0, "goal_blocked");
            }
            return findPath(grid, start, finalGoal, rad, maxExpansions);
        }
        double dist = Math.hypot(dx, dz);
        double step = Math.max(8.0, Math.min(segmentStep, rad - 4));
        double ratio = step / Math.max(dist, 1.0);
        int sx = start.x() + (int) Math.round(dx * ratio);
        int sz = start.z() + (int) Math.round(dz * ratio);
        int sy = start.y();
        for (int dy : new int[]{0, 1, -1, 2, -2, 3, -3}) {
            if (isStandable(grid, sx, start.y() + dy, sz)) {
                sy = start.y() + dy;
                break;
            }
        }
        PathResult seg = findPath(grid, start, new NodePos(sx, sy, sz), rad, maxExpansions);
        if (!seg.waypoints().isEmpty()) {
            return new PathResult(seg.found(), seg.waypoints(), seg.expandedNodes(), "rolling_segment");
        }
        return seg;
    }

    public static PathResult findPath(GridAccess grid, NodePos start, NodePos goal, int maxRadius, int maxExpansions) {
        int rad = Math.max(4, Math.min(maxRadius, MAX_RADIUS));
        int budget = Math.max(100, Math.min(maxExpansions, MAX_NODE_EXPANSIONS));

        if (Math.abs(goal.x() - start.x()) > rad || Math.abs(goal.z() - start.z()) > rad) {
            return new PathResult(false, List.of(), 0, "Goal exceeds local A* radius (" + rad + " blocks)");
        }

        record OpenNode(NodePos pos, double f) {}

        PriorityQueue<OpenNode> open = new PriorityQueue<>(Comparator.comparingDouble(OpenNode::f));
        Map<NodePos, Double> gScore = new HashMap<>();
        Map<NodePos, NodePos> cameFrom = new HashMap<>();
        Set<NodePos> closed = new HashSet<>();

        gScore.put(start, 0.0);
        open.add(new OpenNode(start, heuristic(start, goal)));

        // 8-directional movement: 4 cardinal + 4 diagonal (diagonal enforces strict corner clearance)
        int[][] dirs = {
                {1, 0}, {-1, 0}, {0, 1}, {0, -1},
                {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
        };
        int expanded = 0;
        NodePos bestClosest = start;
        double bestDistSq = distSq(start, goal);

        while (!open.isEmpty() && expanded < budget) {
            NodePos cur = open.poll().pos();
            if (!closed.add(cur)) continue;
            expanded++;

            double curDistSq = distSq(cur, goal);
            if (curDistSq < bestDistSq) {
                bestDistSq = curDistSq;
                bestClosest = cur;
            }
            if (curDistSq <= 1.5) {
                return new PathResult(true, simplify(reconstruct(cameFrom, cur)), expanded, "ok");
            }

            double curG = gScore.getOrDefault(cur, Double.POSITIVE_INFINITY);
            for (int[] d : dirs) {
                int dx = d[0];
                int dz = d[1];
                boolean diagonal = (dx != 0 && dz != 0);
                int nx = cur.x() + dx;
                int nz = cur.z() + dz;
                if (Math.abs(nx - start.x()) > rad || Math.abs(nz - start.z()) > rad) continue;

                // Try same level, step-up +1, drop-down -1 or -2
                for (int dy : new int[]{0, 1, -1, -2}) {
                    int ny = cur.y() + dy;
                    if (!isStandable(grid, nx, ny, nz)) continue;

                    // Prevent corner-cutting on diagonals (both adjacent shoulder columns must be clear)
                    if (diagonal) {
                        int checkY = Math.max(cur.y(), ny);
                        if (!isPassableBody(grid, cur.x() + dx, checkY, cur.z())
                                || !isPassableBody(grid, cur.x(), checkY, cur.z() + dz)) {
                            continue;
                        }
                    }
                    // For step-up, ensure headroom above current position and no tall fence/wall blocking jump
                    if (dy == 1) {
                        if (grid.isSolid(cur.x(), cur.y() + 2, cur.z())) continue;
                        if (grid.isTallBarrier(nx, cur.y(), nz)) continue;
                    }
                    // For drop-down, ensure landing column above target isn't blocked
                    if (dy < 0) {
                        boolean blockedDrop = false;
                        for (int hy = ny + 1; hy <= cur.y() + 1; hy++) {
                            if (grid.isSolid(nx, hy, nz) || grid.isHazard(nx, hy, nz)) {
                                blockedDrop = true;
                                break;
                            }
                        }
                        if (blockedDrop) continue;
                    }

                    NodePos next = new NodePos(nx, ny, nz);
                    if (closed.contains(next)) break;

                    double baseCost = diagonal ? 1.4142 : 1.0;
                    double verticalCost = (dy == 1 ? 0.35 : (dy < 0 ? 0.2 * Math.abs(dy) : 0.0));
                    double liquidPenalty = grid.isLiquid(nx, ny, nz) ? 0.8 : 0.0;
                    double tentativeG = curG + baseCost + verticalCost + liquidPenalty;
                    if (tentativeG < gScore.getOrDefault(next, Double.POSITIVE_INFINITY)) {
                        cameFrom.put(next, cur);
                        gScore.put(next, tentativeG);
                        open.add(new OpenNode(next, tentativeG + heuristic(next, goal)));
                    }
                    break; // Use the highest valid standable Y for this column
                }
            }
        }

        if (!bestClosest.equals(start) && bestDistSq < distSq(start, goal)) {
            return new PathResult(false, simplify(reconstruct(cameFrom, bestClosest)), expanded, "partial_closest_reached");
        }
        return new PathResult(false, List.of(), expanded, "no_path_within_budget");
    }

    /**
     * Generates a compact 2D ASCII walkability map centered on (cx, cy, cz).
     * Legend: P=player, .=walkable, ^=step-up(+1), v=drop(-1/-2), !=hazard, #=blocked.
     */
    public static JsonObject buildLocalMap(GridAccess grid, int cx, int cy, int cz, int radius) {
        int r = Math.max(3, Math.min(radius, 16));
        JsonArray rows = new JsonArray();
        int walkableCount = 0;
        int hazardCount = 0;
        for (int dz = -r; dz <= r; dz++) {
            StringBuilder sb = new StringBuilder(2 * r + 1);
            for (int dx = -r; dx <= r; dx++) {
                if (dx == 0 && dz == 0) {
                    sb.append('P');
                    walkableCount++;
                    continue;
                }
                int x = cx + dx;
                int z = cz + dz;
                char ch;
                if (grid.isHazard(x, cy, z) || grid.isHazard(x, cy - 1, z)) {
                    ch = '!';
                    hazardCount++;
                } else if (isStandable(grid, x, cy, z)) {
                    ch = '.';
                    walkableCount++;
                } else if (isStandable(grid, x, cy + 1, z)) {
                    ch = '^';
                    walkableCount++;
                } else if (isStandable(grid, x, cy - 1, z) || isStandable(grid, x, cy - 2, z)) {
                    ch = 'v';
                    walkableCount++;
                } else {
                    ch = '#';
                }
                sb.append(ch);
            }
            rows.add(sb.toString());
        }

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("radius", r);
        res.addProperty("centerX", cx);
        res.addProperty("centerY", cy);
        res.addProperty("centerZ", cz);
        res.addProperty("orientation", "north=-Z (top), south=+Z (bottom), west=-X (left), east=+X (right)");
        res.addProperty("legend", "P=player .=walkable ^=stepUp(+1) v=drop(-1/-2) !=hazard #=blocked");
        res.addProperty("walkableCells", walkableCount);
        res.addProperty("hazardCells", hazardCount);
        res.add("grid", rows);
        return res;
    }

    private static List<NodePos> reconstruct(Map<NodePos, NodePos> cameFrom, NodePos end) {
        List<NodePos> path = new ArrayList<>();
        NodePos cur = end;
        while (cur != null) {
            path.add(cur);
            cur = cameFrom.get(cur);
        }
        Collections.reverse(path);
        return path;
    }

    /**
     * Compresses collinear horizontal segments into corner waypoints while preserving Y changes.
     */
    private static List<NodePos> simplify(List<NodePos> raw) {
        if (raw.size() <= 2) return raw;
        List<NodePos> out = new ArrayList<>();
        out.add(raw.get(0));
        for (int i = 1; i < raw.size() - 1; i++) {
            NodePos prev = raw.get(i - 1);
            NodePos cur = raw.get(i);
            NodePos next = raw.get(i + 1);
            int dx1 = cur.x() - prev.x(), dy1 = cur.y() - prev.y(), dz1 = cur.z() - prev.z();
            int dx2 = next.x() - cur.x(), dy2 = next.y() - cur.y(), dz2 = next.z() - cur.z();
            if (dx1 != dx2 || dy1 != dy2 || dz1 != dz2) {
                out.add(cur);
            }
        }
        out.add(raw.get(raw.size() - 1));
        return out;
    }

    private static boolean isPassableBody(GridAccess grid, int x, int y, int z) {
        return !grid.isSolid(x, y, z) && !grid.isHazard(x, y, z) && !grid.isTallBarrier(x, y, z)
                && !grid.isSolid(x, y + 1, z) && !grid.isHazard(x, y + 1, z);
    }

    private static double heuristic(NodePos a, NodePos b) {
        // Octile distance for admissible 8-directional A* + vertical penalty
        int dx = Math.abs(a.x() - b.x());
        int dz = Math.abs(a.z() - b.z());
        int minD = Math.min(dx, dz);
        int maxD = Math.max(dx, dz);
        return (maxD - minD) + 1.4142 * minD + Math.abs(a.y() - b.y()) * 1.25;
    }

    private static double distSq(NodePos a, NodePos b) {
        double dx = a.x() - b.x();
        double dy = a.y() - b.y();
        double dz = a.z() - b.z();
        return dx * dx + dy * dy + dz * dz;
    }
}