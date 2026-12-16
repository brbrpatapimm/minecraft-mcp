package dev.mcmcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.action.LocalPathfinder;
import dev.mcmcp.debug.PacketInspector;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NavigationAndCompactQueryTest {

    private static LocalPathfinder.GridAccess flatGridWithWall(int wallX) {
        return new LocalPathfinder.GridAccess() {
            @Override
            public boolean isSolid(int x, int y, int z) {
                if (y <= -37) return true;
                return wallX != Integer.MIN_VALUE && x >= wallX && y >= -36 && y <= -30;
            }

            @Override
            public boolean isHazard(int x, int y, int z) {
                return false;
            }
        };
    }

    @Test
    void rollingHorizonPlansLongRangeSegmentBeyondLocalRadius() {
        LocalPathfinder.GridAccess grid = flatGridWithWall(Integer.MIN_VALUE);
        LocalPathfinder.NodePos start = new LocalPathfinder.NodePos(0, -36, 0);
        LocalPathfinder.NodePos farGoal = new LocalPathfinder.NodePos(120, -36, 40);

        LocalPathfinder.PathResult res = LocalPathfinder.findRollingSegment(grid, start, farGoal, 24, 32, 2000);
        assertEquals("rolling_segment", res.reason());
        assertFalse(res.waypoints().isEmpty(), "Expected rolling segment waypoints toward far goal");
        LocalPathfinder.NodePos endWp = res.waypoints().get(res.waypoints().size() - 1);
        assertTrue(endWp.x() >= 18, "Rolling segment should advance meaningfully toward +X, got x=" + endWp.x());
    }

    @Test
    void goalBlockedFailsFastWhenTargetIsInsideSolidWall() {
        LocalPathfinder.GridAccess grid = flatGridWithWall(80);
        LocalPathfinder.NodePos start = new LocalPathfinder.NodePos(75, -36, 100);
        LocalPathfinder.NodePos blockedGoal = new LocalPathfinder.NodePos(100, -36, 100);

        assertTrue(LocalPathfinder.isGoalBlocked(grid, blockedGoal));
        LocalPathfinder.PathResult res = LocalPathfinder.findRollingSegment(grid, start, blockedGoal, 24, 32, 2000);
        assertFalse(res.found());
        assertEquals("goal_blocked", res.reason());
        assertEquals(0, res.expandedNodes(), "Fail-fast goal_blocked must not burn A* expansions");
        assertTrue(res.waypoints().isEmpty());
    }

    @Test
    void packetInspectorCompactModeDropsVerboseMetadata() {
        PacketInspector inspector = new PacketInspector(100, false);
        JsonObject fields = new JsonObject();
        fields.addProperty("amount", 5);
        inspector.recordRaw("S2C", "minecraft:bundle", "net.minecraft.class_8042", fields);

        JsonObject full = inspector.query("ALL", "", "", -1L, 10, true, null, false);
        JsonObject compact = inspector.query("ALL", "", "", -1L, 10, true, null, true);

        JsonArray fullArr = full.getAsJsonArray("packets");
        JsonArray compactArr = compact.getAsJsonArray("packets");
        assertEquals(1, fullArr.size());
        assertEquals(1, compactArr.size());

        JsonObject f0 = fullArr.get(0).getAsJsonObject();
        assertTrue(f0.has("timestampMs"));
        assertTrue(f0.has("className"));
        assertTrue(f0.has("fields"));

        JsonObject c0 = compactArr.get(0).getAsJsonObject();
        assertEquals(f0.get("id").getAsLong(), c0.get("id").getAsLong());
        assertEquals("S2C", c0.get("direction").getAsString());
        assertEquals("minecraft:bundle", c0.get("packetId").getAsString());
        assertFalse(c0.has("timestampMs"));
        assertFalse(c0.has("className"));
        assertFalse(c0.has("fields"));
    }
}