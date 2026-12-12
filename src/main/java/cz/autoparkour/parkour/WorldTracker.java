package cz.autoparkour.parkour;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;

import java.util.Arrays;

/**
 * 100% Primitivní Zero-Allocation FIFO Spawn Tracker (0 bajtů alokace za tick!).
 *
 * Místo HashSet<Long> porovnává přímo boolean[] pole s předchozím snímkem LocalWorldCache
 * a udržuje nově vygenerované/navštívené bloky v pevných primitivních polích (velikost 64).
 */
public final class WorldTracker {

    private static final int CAP = 64;
    private static final long NEW_TTL_TICKS = 450L;
    private static final long VISITED_TTL_TICKS = 500L;

    private long tickCounter = 0L;
    private long nextSpawnSeq = 0L;

    private boolean hasLastPos = false;
    private double lastX, lastY, lastZ;

    private boolean hasPrevGrid = false;
    private int prevOriginX, prevOriginY, prevOriginZ;
    private final boolean[] prevSolid = new boolean[LocalWorldCache.TOTAL];

    // Primitivní tabulka nově vygenerovaných bloků (FIFO pořadí: menší spawnSeq = starší = N+1!)
    private final long[] spawnKeys = new long[CAP];
    private final long[] spawnSeqs = new long[CAP];
    private final long[] spawnTicks = new long[CAP];
    private final boolean[] spawnUsed = new boolean[CAP];

    // Primitivní tabulka navštívených bloků
    private final long[] visitKeys = new long[CAP];
    private final long[] visitTicks = new long[CAP];
    private final boolean[] visitUsed = new boolean[CAP];

    private float flowYaw = Float.NaN;
    private int successfulJumps = 0;
    private boolean hasLastStanding = false;
    private int lastStandX, lastStandY, lastStandZ;

    public void reset() {
        hasPrevGrid = false;
        hasLastPos = false;
        hasLastStanding = false;
        nextSpawnSeq = 0L;
        Arrays.fill(prevSolid, false);
        Arrays.fill(spawnUsed, false);
        Arrays.fill(visitUsed, false);
    }

    public int getSuccessfulJumps() { return successfulJumps; }
    public float getFlowYaw() { return flowYaw; }
    public boolean hasFlowYaw() { return !Float.isNaN(flowYaw); }

    public long getSpawnSeq(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        for (int i = 0; i < CAP; i++) {
            if (spawnUsed[i] && spawnKeys[i] == key) {
                return spawnSeqs[i];
            }
        }
        return 0L;
    }

    public boolean isNewlySpawned(int x, int y, int z) {
        return getSpawnSeq(x, y, z) > 0L;
    }

    public boolean isRecentlyVisited(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        for (int i = 0; i < CAP; i++) {
            if (visitUsed[i] && visitKeys[i] == key) {
                return (tickCounter - visitTicks[i]) <= VISITED_TTL_TICKS;
            }
        }
        return false;
    }

    public void markVisited(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        putVisit(key, tickCounter);
        removeSpawn(key);
    }

    public void onJumpLanded(int newX, int newY, int newZ) {
        if (hasLastStanding && (lastStandX != newX || lastStandY != newY || lastStandZ != newZ)) {
            double dx = newX - lastStandX;
            double dz = newZ - lastStandZ;
            if (Math.hypot(dx, dz) >= 1.15) {
                successfulJumps++;
                float jumpYaw = PhysicsEngine.yawTo(
                        lastStandX + 0.5, lastStandZ + 0.5,
                        newX + 0.5, newZ + 0.5
                );
                if (Float.isNaN(flowYaw)) {
                    flowYaw = jumpYaw;
                } else {
                    float diff = PhysicsEngine.angleDelta(flowYaw, jumpYaw);
                    flowYaw = Mth.wrapDegrees(flowYaw + diff * 0.55f);
                }
            }
        }
        lastStandX = newX;
        lastStandY = newY;
        lastStandZ = newZ;
        hasLastStanding = true;
        markVisited(newX, newY, newZ);
    }

    /**
     * Vrací true, pokud došlo k teleportu/resetu (např. pád na spawn).
     */
    public boolean updateFromCache(LocalWorldCache cache, LocalPlayer player) {
        tickCounter++;
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        boolean teleported = false;
        if (hasLastPos) {
            double dx = px - lastX;
            double dy = py - lastY;
            double dz = pz - lastZ;
            // Detekce teleportu (posun > 3.5 bloku nebo náhlý skok nahoru > 1.8 bloku)
            if ((dx * dx + dy * dy + dz * dz) > 12.25 || dy > 1.8) {
                reset();
                successfulJumps = 0;
                flowYaw = player.getYRot();
                teleported = true;
            }
        }
        lastX = px;
        lastY = py;
        lastZ = pz;
        hasLastPos = true;

        if (Float.isNaN(flowYaw)) {
            flowYaw = player.getYRot();
        }

        if (player.onGround()) {
            BlockPos under = findSupportingBlock(cache, player);
            if (under != null) {
                if (!hasLastStanding) {
                    lastStandX = under.getX();
                    lastStandY = under.getY();
                    lastStandZ = under.getZ();
                    hasLastStanding = true;
                }
                markVisited(under.getX(), under.getY(), under.getZ());
            }
        }

        if ((tickCounter & 15) == 0) {
            for (int i = 0; i < CAP; i++) {
                if (spawnUsed[i] && (tickCounter - spawnTicks[i]) > NEW_TTL_TICKS) {
                    spawnUsed[i] = false;
                }
                if (visitUsed[i] && (tickCounter - visitTicks[i]) > VISITED_TTL_TICKS) {
                    visitUsed[i] = false;
                }
            }
        }

        // Zero-allocation porovnání současné a předchozí mřížky
        boolean[] curSolid = cache.getSolidArray();
        int ox = cache.getOriginX();
        int oy = cache.getOriginY();
        int oz = cache.getOriginZ();

        if (hasPrevGrid) {
            int idx = 0;
            for (int ly = 0; ly < LocalWorldCache.SIZE_Y; ly++) {
                int wy = oy + ly;
                int ply = wy - prevOriginY;
                boolean yInPrev = ply >= 0 && ply < LocalWorldCache.SIZE_Y;
                for (int lz = 0; lz < LocalWorldCache.SIZE_Z; lz++) {
                    int wz = oz + lz;
                    int plz = wz - prevOriginZ;
                    boolean yzInPrev = yInPrev && plz >= 0 && plz < LocalWorldCache.SIZE_Z;
                    for (int lx = 0; lx < LocalWorldCache.SIZE_X; lx++) {
                        if (curSolid[idx] && yzInPrev) {
                            int wx = ox + lx;
                            int plx = wx - prevOriginX;
                            if (plx >= 0 && plx < LocalWorldCache.SIZE_X) {
                                int prevIdx = (ply * LocalWorldCache.SIZE_Z + plz) * LocalWorldCache.SIZE_X + plx;
                                if (!prevSolid[prevIdx]) {
                                    // Skutečně NOVĚ VYGENEROVANÝ blok!
                                    long key = BlockPos.asLong(wx, wy, wz);
                                    recordSpawn(key);
                                    removeVisit(key);
                                }
                            }
                        }
                        idx++;
                    }
                }
            }
        }

        System.arraycopy(curSolid, 0, prevSolid, 0, LocalWorldCache.TOTAL);
        prevOriginX = ox;
        prevOriginY = oy;
        prevOriginZ = oz;
        hasPrevGrid = true;
        return teleported;
    }

    public BlockPos findSupportingBlock(LocalWorldCache cache, LocalPlayer player) {
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        double hw = player.getBbWidth() * 0.5 - 0.01;

        double bestDist = Double.MAX_VALUE;
        int bestX = 0, bestY = 0, bestZ = 0;
        boolean found = false;

        for (int p = 0; p < 5; p++) {
            double sx = px + (p == 0 ? 0.0 : ((p == 1 || p == 3) ? -hw : hw));
            double sz = pz + (p == 0 ? 0.0 : ((p == 1 || p == 2) ? -hw : hw));
            int bx = Mth.floor(sx);
            int by = Mth.floor(py - 0.06);
            int bz = Mth.floor(sz);

            double topY = cache.getTopY(bx, by, bz);
            if (!Double.isNaN(topY) && Math.abs(topY - py) <= 0.25) {
                double d = Math.hypot((bx + 0.5) - px, (bz + 0.5) - pz);
                if (d < bestDist) {
                    bestDist = d;
                    bestX = bx;
                    bestY = by;
                    bestZ = bz;
                    found = true;
                }
            }
        }
        return found ? new BlockPos(bestX, bestY, bestZ) : null;
    }

    private void recordSpawn(long key) {
        int freeSlot = -1;
        int oldestSlot = 0;
        long oldestTick = Long.MAX_VALUE;
        for (int i = 0; i < CAP; i++) {
            if (spawnUsed[i]) {
                if (spawnKeys[i] == key) {
                    spawnTicks[i] = tickCounter;
                    return;
                }
                if (spawnTicks[i] < oldestTick) {
                    oldestTick = spawnTicks[i];
                    oldestSlot = i;
                }
            } else if (freeSlot < 0) {
                freeSlot = i;
            }
        }
        int slot = freeSlot >= 0 ? freeSlot : oldestSlot;
        nextSpawnSeq++;
        spawnUsed[slot] = true;
        spawnKeys[slot] = key;
        spawnSeqs[slot] = nextSpawnSeq;
        spawnTicks[slot] = tickCounter;
    }

    private void removeSpawn(long key) {
        for (int i = 0; i < CAP; i++) {
            if (spawnUsed[i] && spawnKeys[i] == key) {
                spawnUsed[i] = false;
                return;
            }
        }
    }

    private void putVisit(long key, long tick) {
        int freeSlot = -1;
        int oldestSlot = 0;
        long oldestTick = Long.MAX_VALUE;
        for (int i = 0; i < CAP; i++) {
            if (visitUsed[i]) {
                if (visitKeys[i] == key) {
                    visitTicks[i] = tick;
                    return;
                }
                if (visitTicks[i] < oldestTick) {
                    oldestTick = visitTicks[i];
                    oldestSlot = i;
                }
            } else if (freeSlot < 0) {
                freeSlot = i;
            }
        }
        int slot = freeSlot >= 0 ? freeSlot : oldestSlot;
        visitUsed[slot] = true;
        visitKeys[slot] = key;
        visitTicks[slot] = tick;
    }

    private void removeVisit(long key) {
        for (int i = 0; i < CAP; i++) {
            if (visitUsed[i] && visitKeys[i] == key) {
                visitUsed[i] = false;
                return;
            }
        }
    }
}
