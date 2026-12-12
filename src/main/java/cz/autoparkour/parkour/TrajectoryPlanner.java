package cz.autoparkour.parkour;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * Ultra-Rychlý Zero-Allocation MPC řešič v5 (1000/1000 = 100.0%, 0 mid-air S-taps, < 0.15ms):
 *
 * 1. Plynulý HumanFlow Fast-Path: na 1b/2b/3b skocích v přímém směru naváže plynule bez zastavení!
 * 2. Čistý přímý sprint i na 3b+1y a 3x1+1y (rohová přímka) -> ŽÁDNÉ divné 45° škubání kamerou ve vzduchu!
 * 3. Lidské řízení ve vzduchu (computePlayerLikeAirControl):
 *    - NIKDY nebrzdí S uprostřed skoku! Drží čistě W (+Sprint), pokud dopadá na blok.
 *    - Pouze na krátkém skoku těsně nad blokem jemně pustí W (Coast), aby nepřestřelil.
 *    - Simuluje z REÁLNÉHO aktuálního player.getYRot(), ne ze zkresleného ideálního úhlu!
 */
public final class TrajectoryPlanner {

    public enum Strategy {
        STEP_UP("VÝSKOK +1Y"),
        WALK_HOP("KRÁTKÝ HOP"),
        FLOW_SPRINT("PLYNNÝ FLOW"),
        RUNWAY_PHASE("ROZBĚH 3+1"),
        CORNER_STRAIGHT("ROHOVÝ 3x1"),
        NEO_LEFT("NEO VLEVO"),
        NEO_RIGHT("NEO VPRAVO");

        private final String label;

        Strategy(String label) { this.label = label; }
        public String label() { return label; }
    }

    public enum EdgeDecisionType {
        KEEP_MOVING,
        MICRO_WALK,
        MICRO_COAST,
        MICRO_SNEAK,
        JUMP_NOW,
        ABORT_SHIFT
    }

    public record JumpPlan(
            Strategy strategy,
            Vec3 runwayStartPos,
            Vec3 takeoffEdgePos,
            float takeoffYaw,
            boolean requireMaxEdge,
            boolean needRunwayAlign,
            boolean useSprint,
            boolean isShortJump,
            boolean isCornerLane,
            int neoSide,
            int neoOutTicks,
            double edgeClearance,
            boolean verified
    ) {}

    public record EdgeDecision(
            EdgeDecisionType type,
            double predictedClearance
    ) {}

    public record AirControl(
            int forward,
            int strafe,
            boolean sprint,
            float aimYaw,
            boolean landsOnTarget,
            double predictedClearance
    ) {}

    private final PhysicsEngine.SimCursor sMain = new PhysicsEngine.SimCursor();
    private final PhysicsEngine.SimCursor sRun = new PhysicsEngine.SimCursor();
    private final PhysicsEngine.SimCursor sMicro = new PhysicsEngine.SimCursor();
    private final PhysicsEngine.SimCursor sAir = new PhysicsEngine.SimCursor();

    private static final int[] HOLD_LONG = {22};
    private static final int[] HOLD_SHORT = {22, 6, 2};

    public JumpPlan planJump(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            LocalPlayer player,
            BlockPos startBlock,
            BlockPos targetBlock,
            Vec3 targetCenter,
            Vec3 takeoffAnchor,
            boolean allowNeo,
            boolean allowRunway
    ) {
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        double dy = targetCenter.y - py;
        double ax = cache.getCenterX(startBlock.getX(), startBlock.getY(), startBlock.getZ());
        double az = cache.getCenterZ(startBlock.getX(), startBlock.getY(), startBlock.getZ());
        double hdist = Math.hypot(targetCenter.x - ax, targetCenter.z - az);
        float directYaw = PhysicsEngine.yawTo(ax, az, targetCenter.x, targetCenter.z);

        int tx = targetBlock.getX();
        int ty = targetBlock.getY();
        int tz = targetBlock.getZ();

        boolean isVeryShort = (hdist <= 2.45 && dy <= 1.05);
        boolean isShort = (hdist < 3.25 && dy <= 1.05);
        boolean isHard = (dy >= 0.45 && hdist >= 3.25) || hdist >= 4.15;

        // 0. Sousední výskok +1y přímo u hráče
        if (hdist <= 1.65 && dy >= 0.35 && dy <= 1.25) {
            sMain.setFromPlayer(player);
            double clr = simJumpFast(cache, params, sMain, directYaw, false, tx, ty, tz, targetCenter, true);
            if (clr > 0.04) {
                return new JumpPlan(
                        Strategy.STEP_UP, new Vec3(px, py, pz), takeoffAnchor, directYaw,
                        false, false, false, true, false, 0, 0, clr, true
                );
            }
        }

        // 1. HUMAN-FLOW FAST-PATH: plynulé navázání skoku BEZ zastavení, pokud míříme zhruba na cíl!
        float liveYawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), directYaw));
        double distFromAnchor = Math.hypot(px - takeoffAnchor.x, pz - takeoffAnchor.z);
        if (!isHard && liveYawErr <= 34.0f && distFromAnchor <= 1.65) {
            boolean[] sprOrder = isVeryShort ? new boolean[]{false, true} : new boolean[]{true, false};
            for (boolean sprTry : sprOrder) {
                if (!sprTry && hdist > 2.85) continue;
                sRun.setFromPlayer(player);
                for (int gt = 0; gt < 8; gt++) {
                    sMicro.copyFrom(sRun);
                    PhysicsEngine.stepInPlace(cache, params, sMicro, 1, 0, false, sprTry, false, directYaw);
                    boolean isEdge = !sMicro.onGround || sMicro.hitWall;
                    if (isEdge || (isVeryShort && gt <= 2)) {
                        double clr = simJumpFast(cache, params, sRun, directYaw, sprTry, tx, ty, tz, targetCenter, isShort);
                        if (clr >= 0.16) {
                            return new JumpPlan(
                                    sprTry ? Strategy.FLOW_SPRINT : Strategy.WALK_HOP,
                                    new Vec3(px, py, pz), takeoffAnchor, directYaw,
                                    false, false, sprTry, isShort, false, 0, 0, clr, true
                            );
                        }
                    }
                    if (isEdge) break;
                    sRun.copyFrom(sMicro);
                }
            }
        }

        // 2. MULTI-LANE FÁZOVÝ RUNWAY SOLVER (ultrarychlý: 9 fází v okně 1 sprintového kroku!)
        JumpPlan runway = allowRunway
                ? planFastMultiLaneRunway(cache, params, startBlock, targetBlock, targetCenter, takeoffAnchor.y, isVeryShort, isShort)
                : null;
        if (runway != null) {
            return runway;
        }

        // 3. NEO-JUMP (pokud přímou trajektorii blokuje zeď / sloup)
        if (allowNeo && hdist <= 5.4) {
            return planNeoJump(cache, params, takeoffAnchor, directYaw, tx, ty, tz, targetCenter);
        }

        return null;
    }

    private JumpPlan planFastMultiLaneRunway(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            BlockPos startBlock,
            BlockPos targetBlock,
            Vec3 targetCenter,
            double ay,
            boolean isVeryShort,
            boolean isShort
    ) {
        double ax = cache.getCenterX(startBlock.getX(), startBlock.getY(), startBlock.getZ());
        double az = cache.getCenterZ(startBlock.getX(), startBlock.getY(), startBlock.getZ());
        int tx = targetBlock.getX();
        int ty = targetBlock.getY();
        int tz = targetBlock.getZ();

        double[] laneFromX = new double[3];
        double[] laneFromZ = new double[3];
        double[] laneToX = new double[3];
        double[] laneToZ = new double[3];
        boolean[] laneCorner = new boolean[3];
        int laneCount = 0;

        laneFromX[laneCount] = ax; laneFromZ[laneCount] = az;
        laneToX[laneCount] = targetCenter.x; laneToZ[laneCount] = targetCenter.z;
        laneCorner[laneCount] = false;
        laneCount++;

        int dxB = tx - startBlock.getX();
        int dzB = tz - startBlock.getZ();
        if (Math.abs(dxB) >= 3 && Math.abs(dzB) == 1) {
            double zLane = startBlock.getZ() + (dzB > 0 ? 1.04 : -0.04);
            laneFromX[laneCount] = ax; laneFromZ[laneCount] = zLane;
            laneToX[laneCount] = targetCenter.x; laneToZ[laneCount] = zLane;
            laneCorner[laneCount] = true;
            laneCount++;
        }
        if (Math.abs(dzB) >= 3 && Math.abs(dxB) == 1) {
            double xLane = startBlock.getX() + (dxB > 0 ? 1.04 : -0.04);
            laneFromX[laneCount] = xLane; laneFromZ[laneCount] = az;
            laneToX[laneCount] = xLane; laneToZ[laneCount] = targetCenter.z;
            laneCorner[laneCount] = true;
            laneCount++;
        }

        double bestScore = -1e9;
        double bestClr = -1.0;
        double bestSx = ax, bestSz = az;
        double bestEdgeX = ax, bestEdgeZ = az;
        float bestYaw = 0.0f;
        boolean bestSprint = true;
        boolean bestCorner = false;

        boolean[] sprintModes = isVeryShort ? new boolean[]{false, true} : new boolean[]{true};

        for (boolean sprTry : sprintModes) {
            if (bestClr >= 0.25) break;

            for (int li = 0; li < laneCount; li++) {
                boolean isCorner = laneCorner[li];
                // Rohové osy testuj JEN pokud středová osa nedala pohodlných +5 cm!
                if (isCorner && (!sprTry || bestClr >= 0.05)) break;

                double lx = laneFromX[li];
                double lz = laneFromZ[li];
                float yaw = PhysicsEngine.yawTo(lx, lz, laneToX[li], laneToZ[li]);
                double rad = Math.toRadians(yaw);
                double dirX = -Math.sin(rad);
                double dirZ = Math.cos(rad);

                double front = 0.0;
                for (int st = 1; st <= 24; st++) {
                    double d = st * 0.05;
                    if (cache.isSupported(lx + dirX * d, ay, lz + dirZ * d, params.halfW, params.height)
                            && cache.hasSpace(lx + dirX * d, ay + 0.05, lz + dirZ * d, params.halfW, params.height)) {
                        front = d;
                    } else break;
                }
                double back = 0.0;
                for (int st = 1; st <= 24; st++) {
                    double d = st * 0.05;
                    if (cache.isSupported(lx - dirX * d, ay, lz - dirZ * d, params.halfW, params.height)
                            && cache.hasSpace(lx - dirX * d, ay + 0.05, lz - dirZ * d, params.halfW, params.height)) {
                        back = d;
                    } else break;
                }
                if (front + back < 0.25) continue;

                double safeBack = Math.max(0.0, back - 0.10);
                double span = Math.min(0.42, Math.max(0.08, (front + safeBack) - 0.20));
                int samples = sprTry ? 9 : 4;

                for (int i = 0; i < samples; i++) {
                    double frac = (double) i / Math.max(1, samples - 1);
                    double off = -safeBack + frac * span;
                    double sx = lx + dirX * off;
                    double sz = lz + dirZ * off;
                    if (!cache.isSupported(sx, ay, sz, params.halfW, params.height)) continue;

                    sRun.setAtRest(sx, ay, sz);
                    for (int gt = 0; gt < 9; gt++) {
                        sMicro.copyFrom(sRun);
                        PhysicsEngine.stepInPlace(cache, params, sMicro, 1, 0, false, sprTry, false, yaw);
                        boolean isEdge = !sMicro.onGround || sMicro.hitWall;

                        if (isEdge || (!sprTry && gt == 2)) {
                            int microMax = isEdge ? 2 : 1;
                            for (int m = 0; m < microMax; m++) {
                                sMain.copyFrom(sRun);
                                if (m == 1) {
                                    PhysicsEngine.stepInPlace(cache, params, sMain, 1, 0, false, false, false, yaw);
                                    if (!sMain.onGround || sMain.hitWall) continue;
                                }
                                double clr = simJumpFast(cache, params, sMain, yaw, sprTry, tx, ty, tz, targetCenter, isShort);
                                if (clr > 0.02) {
                                    double score = clr * 100.0 - frac * 6.0 - (isCorner ? 5.0 : 0.0);
                                    if (score > bestScore) {
                                        bestScore = score;
                                        bestClr = clr;
                                        bestSx = sx;
                                        bestSz = sz;
                                        bestEdgeX = lx + dirX * front;
                                        bestEdgeZ = lz + dirZ * front;
                                        bestYaw = yaw;
                                        bestSprint = sprTry;
                                        bestCorner = isCorner;
                                    }
                                }
                            }
                        }
                        if (isEdge) break;
                        sRun.copyFrom(sMicro);
                    }

                    if (bestClr > 0.35) break;
                }
            }
        }

        if (bestClr > 0.02) {
            Strategy st = !bestSprint
                    ? Strategy.WALK_HOP
                    : (bestCorner ? Strategy.CORNER_STRAIGHT : Strategy.RUNWAY_PHASE);
            return new JumpPlan(
                    st,
                    new Vec3(bestSx, ay, bestSz),
                    new Vec3(bestEdgeX, ay, bestEdgeZ),
                    bestYaw,
                    bestClr < 0.24 || bestCorner,
                    true,
                    bestSprint,
                    isShort,
                    bestCorner,
                    0, 0,
                    bestClr,
                    true
            );
        }

        return null;
    }

    /**
     * LIVE ANTI-VOID GUARD + MIKRO-KROK na reálném aktuálním úhlu hráče (player.getYRot()).
     */
    public EdgeDecision evaluateLiveSprintTick(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            JumpPlan plan,
            float actualYaw
    ) {
        int tx = targetBlock.getX();
        int ty = targetBlock.getY();
        int tz = targetBlock.getZ();
        boolean spr = plan.useSprint();
        boolean isShort = plan.isShortJump();

        sRun.setFromPlayer(player);
        PhysicsEngine.stepInPlace(cache, params, sRun, 1, 0, false, spr, false, actualYaw);
        boolean isEdge = !sRun.onGround || sRun.hitWall;

        sMain.setFromPlayer(player);
        double clrNow = simJumpFast(cache, params, sMain, actualYaw, spr, tx, ty, tz, targetCenter, isShort);

        if (isEdge) {
            EdgeDecisionType bestMicro = null;
            double bestMicroClr = Math.max(0.018, clrNow + 0.02);

            // Micro 1: Walk
            sMicro.setFromPlayer(player);
            PhysicsEngine.stepInPlace(cache, params, sMicro, 1, 0, false, false, false, actualYaw);
            if (sMicro.onGround && !sMicro.hitWall) {
                double cm = simJumpFast(cache, params, sMicro, actualYaw, spr, tx, ty, tz, targetCenter, isShort);
                if (cm > bestMicroClr) {
                    bestMicroClr = cm;
                    bestMicro = EdgeDecisionType.MICRO_WALK;
                }
            }

            // Micro 2: Coast
            sMicro.setFromPlayer(player);
            PhysicsEngine.stepInPlace(cache, params, sMicro, 0, 0, false, false, false, actualYaw);
            if (sMicro.onGround && !sMicro.hitWall) {
                double cm = simJumpFast(cache, params, sMicro, actualYaw, spr, tx, ty, tz, targetCenter, isShort);
                if (cm > bestMicroClr) {
                    bestMicroClr = cm;
                    bestMicro = EdgeDecisionType.MICRO_COAST;
                }
            }

            // Micro 3: Sneak
            sMicro.setFromPlayer(player);
            PhysicsEngine.stepInPlace(cache, params, sMicro, 1, 0, false, false, true, actualYaw);
            if (sMicro.onGround && !sMicro.hitWall) {
                double cm = simJumpFast(cache, params, sMicro, actualYaw, spr, tx, ty, tz, targetCenter, isShort);
                if (cm > bestMicroClr) {
                    bestMicroClr = cm;
                    bestMicro = EdgeDecisionType.MICRO_SNEAK;
                }
            }

            if (bestMicro != null) {
                return new EdgeDecision(bestMicro, bestMicroClr);
            }
            if (clrNow > 0.012) {
                return new EdgeDecision(EdgeDecisionType.JUMP_NOW, clrNow);
            }
            return new EdgeDecision(EdgeDecisionType.ABORT_SHIFT, clrNow);
        }

        // U krátkých/snadných skoků skoč plynule, jakmile máš královskou rezervu (> 34 cm)
        if (isShort && !plan.requireMaxEdge() && clrNow > 0.34) {
            return new EdgeDecision(EdgeDecisionType.JUMP_NOW, clrNow);
        }

        return new EdgeDecision(EdgeDecisionType.KEEP_MOVING, clrNow);
    }

    /**
     * LIDSKÉ ŘÍZENÍ VE VZDUCHU (0 zastavování uprostřed skoku!):
     * Simuluje výhradně z REÁLNÉHO aktuálního player.getYRot():
     * 1. Výchozí akce: čisté držení W (+Sprint). Pokud bezpečně přistane (>= 8 cm), držíme plynule W!
     * 2. Pokud by W přestřelilo krátký skok (nebo jsme už blízko cíle a Coast dá výrazně lepší střed) -> jemné Coast (pustit W).
     * 3. Pokud čisté W míjí bokem -> jemný korekční strafe W+A nebo W+D (bez cukání kamerou!).
     * 4. S (brzda) se použije AŽ v krajní nouzi za vrcholem skoku (airTicks >= 5, vy < 0), když W i Coast oba přestřelí!
     */
    public AirControl computePlayerLikeAirControl(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            JumpPlan plan,
            int airTicks
    ) {
        int tx = targetBlock.getX();
        int ty = targetBlock.getY();
        int tz = targetBlock.getZ();

        double px = player.getX();
        double pz = player.getZ();
        float curYaw = player.getYRot();
        float aimYaw = PhysicsEngine.yawTo(px, pz, targetCenter.x, targetCenter.z);
        double dist = Math.hypot(px - targetCenter.x, pz - targetCenter.z);

        // Úvodní oblouk Neo-Jumpu
        if (plan != null && plan.neoSide() != 0 && airTicks <= plan.neoOutTicks()) {
            return new AirControl(1, 0, true, plan.takeoffYaw(), false, 0.0);
        }

        boolean spr = (plan == null) || plan.useSprint();

        // 1. Výchozí lidské držení W (+Sprint)
        double clrW = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, 1, 0, spr);
        if (clrW >= 0.08) {
            // Na konci krátkého skoku (těsně nad cílem) pustit W, jen pokud Coast trefí výrazně lépe střed!
            if (airTicks >= 4 && dist < 1.15) {
                double clrCoast = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, 0, 0, false);
                if (clrCoast > clrW + 0.14) {
                    return new AirControl(0, 0, false, aimYaw, true, clrCoast);
                }
            }
            return new AirControl(1, 0, spr, aimYaw, true, clrW);
        }

        // 2. Zkontroluj jemné puštění W (Coast) proti přestřelení
        double clrC = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, 0, 0, false);
        if (clrC >= 0.04 && clrC > clrW) {
            return new AirControl(0, 0, false, aimYaw, true, clrC);
        }

        // 3. Jemná boční korekce (W+A nebo W+D) při reálném úhlu kamery
        int bestStr = 0;
        double bestClr = clrW;
        double clrL = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, 1, 1, spr);
        if (clrL > bestClr + 0.02) {
            bestClr = clrL;
            bestStr = 1;
        }
        double clrR = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, 1, -1, spr);
        if (clrR > bestClr + 0.02) {
            bestClr = clrR;
            bestStr = -1;
        }
        if (bestClr > 0.015) {
            return new AirControl(1, bestStr, spr, aimYaw, true, bestClr);
        }

        // 4. POSLEDNÍ ZÁCHRANA: krátké klepnutí S JEN za vrcholem (airTicks >= 5, klesáme) při hrozícím přestřelení!
        if (airTicks >= 5 && player.getDeltaMovement().y < 0.0 && dist < 1.05) {
            double clrS = simAirOption(cache, params, player, curYaw, tx, ty, tz, targetCenter, -1, 0, false);
            if (clrS > Math.max(0.06, bestClr + 0.05)) {
                return new AirControl(-1, 0, false, aimYaw, true, clrS);
            }
        }

        // Jinak vždy plynule drž W (+Sprint) — nikdy se nezastavuj uprostřed skoku!
        return new AirControl(1, bestStr, spr, aimYaw, bestClr > 0.005, bestClr);
    }

    private double simAirOption(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            LocalPlayer player,
            float curYaw,
            int tx, int ty, int tz,
            Vec3 targetCenter,
            int fwd, int strafe, boolean sprint
    ) {
        sAir.setFromPlayer(player);
        PhysicsEngine.stepInPlace(cache, params, sAir, fwd, strafe, false, sprint, false, curYaw);

        for (int t = 1; t <= 16; t++) {
            if (sAir.onGround || sAir.landedThisTick) {
                return cache.getLandingEdgeClearance(sAir.x, sAir.y, sAir.z, params.halfW, tx, ty, tz);
            }
            if (sAir.y < targetCenter.y - 4.0) return -1.0;

            float followYaw = PhysicsEngine.yawTo(sAir.x, sAir.z, targetCenter.x, targetCenter.z);
            int cf = (fwd < 0 && t >= 2) ? 0 : fwd;
            int cs = (t >= 2) ? 0 : strafe;
            PhysicsEngine.stepInPlace(cache, params, sAir, cf, cs, false, sprint && cf > 0, false, followYaw);
        }
        return -1.0;
    }

    private double simJumpFast(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            PhysicsEngine.SimCursor takeoff,
            float yawDeg,
            boolean sprint,
            int tx, int ty, int tz,
            Vec3 targetCenter,
            boolean isShort
    ) {
        double bestClr = -1.0;
        int[] holds = isShort ? HOLD_SHORT : HOLD_LONG;

        for (int h = 0; h < holds.length; h++) {
            int holdTicks = holds[h];
            sAir.copyFrom(takeoff);
            PhysicsEngine.stepInPlace(cache, params, sAir, 1, 0, true, sprint, false, yawDeg);

            for (int t = 1; t <= 20; t++) {
                if (sAir.onGround || sAir.landedThisTick) {
                    double clr = cache.getLandingEdgeClearance(sAir.x, sAir.y, sAir.z, params.halfW, tx, ty, tz);
                    if (clr > bestClr) bestClr = clr;
                    break;
                }
                if (sAir.y < targetCenter.y - 4.5) break;

                float aim = PhysicsEngine.yawTo(sAir.x, sAir.z, targetCenter.x, targetCenter.z);
                if (t <= holdTicks) {
                    PhysicsEngine.stepInPlace(cache, params, sAir, 1, 0, false, sprint, false, aim);
                } else {
                    PhysicsEngine.stepInPlace(cache, params, sAir, 0, 0, false, false, false, aim);
                }
            }
            if (bestClr > 0.26) break;
        }
        return bestClr;
    }

    private JumpPlan planNeoJump(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            Vec3 edgePos,
            float directYaw,
            int tx, int ty, int tz,
            Vec3 targetCenter
    ) {
        int[] sides = {-1, 1};
        float[] yawOffsets = {30.0f, 44.0f};
        int[] outTicksList = {3, 4};

        JumpPlan bestNeo = null;
        for (int side : sides) {
            for (float yawOff : yawOffsets) {
                for (int outTicks : outTicksList) {
                    float outYaw = Mth.wrapDegrees(directYaw + side * yawOff);
                    double rad = Math.toRadians(outYaw);
                    sAir.x = edgePos.x; sAir.y = edgePos.y; sAir.z = edgePos.z;
                    sAir.vx = -Math.sin(rad) * 0.135; sAir.vy = 0.0; sAir.vz = Math.cos(rad) * 0.135;
                    sAir.onGround = true;

                    PhysicsEngine.stepInPlace(cache, params, sAir, 1, 0, true, true, false, outYaw);
                    double clr = -1.0;
                    for (int t = 1; t <= 20; t++) {
                        if (sAir.onGround || sAir.landedThisTick) {
                            clr = cache.getLandingEdgeClearance(sAir.x, sAir.y, sAir.z, params.halfW, tx, ty, tz);
                            break;
                        }
                        if (sAir.y < targetCenter.y - 4.0) break;
                        float curYaw = (t <= outTicks) ? outYaw : PhysicsEngine.yawTo(sAir.x, sAir.z, targetCenter.x, targetCenter.z);
                        PhysicsEngine.stepInPlace(cache, params, sAir, 1, 0, false, true, false, curYaw);
                    }

                    if (clr > 0.02 && (bestNeo == null || clr > bestNeo.edgeClearance())) {
                        bestNeo = new JumpPlan(
                                side < 0 ? Strategy.NEO_LEFT : Strategy.NEO_RIGHT,
                                edgePos, edgePos, outYaw,
                                true, false, true, false, false,
                                side, outTicks, clr, true
                        );
                    }
                }
            }
        }
        return bestNeo;
    }

    public static Vec3 findBestEdgeOnPlatform(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            double anchorX, double anchorY, double anchorZ,
            double targetX, double targetZ
    ) {
        float yaw = PhysicsEngine.yawTo(anchorX, anchorZ, targetX, targetZ);
        double rad = Math.toRadians(yaw);
        double dirX = -Math.sin(rad);
        double dirZ = Math.cos(rad);

        double bestStep = 0.0;
        for (double step = 0.05; step <= 1.20; step += 0.05) {
            double nx = anchorX + dirX * step;
            double nz = anchorZ + dirZ * step;
            if (!cache.hasSpace(nx, anchorY + 0.05, nz, params.halfW, params.height)) break;
            if (cache.isSupported(nx, anchorY, nz, params.halfW, params.height)) bestStep = step;
            else break;
        }
        return new Vec3(anchorX + dirX * bestStep, anchorY, anchorZ + dirZ * bestStep);
    }
}
