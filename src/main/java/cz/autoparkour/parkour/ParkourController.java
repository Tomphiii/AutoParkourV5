package cz.autoparkour.parkour;

import cz.autoparkour.config.ParkourConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;

/**
 * Plně autonomní HumanFlow AI řadič parkouru v5:
 *
 * - 2nd-order kriticky tlumená pružinová kamera na 240Hz (Entity#turn): plynulé zrychlení
 *   i dobrzdění pohybu myši bez trhání a přestřelení (přirozený lidský pohyb!).
 * - Plynulý let bez brzdění ve vzduchu + jemný gaze lookahead na přespříští blok N+2!
 * - Zero-allocation HUD string cache (formátuje max 10x/s mimo render vlákno -> 0 bajtů GC na 240 FPS!).
 */
public class ParkourController {

    public enum State {
        OFF("VYPNUTO", 0xFF7D8596),
        SCANNING("HLEDÁ BLOK...", 0xFF9EA8BC),
        SETTLING("STABILIZACE", 0xFFF472B6),
        WALK_TO_EDGE("PŘESUN", 0xFF38BDF8),
        ALIGNING("ROZBĚH POZICE", 0xFFF59E0B),
        SPRINTING("ROZBĚH", 0xFFFACC15),
        FLOW_CHAIN("PLYNNÝ FLOW!", 0xFF22D3EE),
        JUMP_TRIGGER("ODRAZ!", 0xFF4ADE80),
        AIR_FLOW("LET", 0xFF34D399),
        ANTI_VOID("ANTI-VOID!", 0xFFFB7185);

        private final String label;
        private final int color;

        State(String label, int color) {
            this.label = label;
            this.color = color;
        }

        public String label() { return label; }
        public int color() { return color; }
    }

    private final ParkourConfig config;
    private final LocalWorldCache worldCache = new LocalWorldCache();
    private final PhysicsEngine.PlayerParams playerParams = new PhysicsEngine.PlayerParams();
    private final PhysicsEngine.SimCursor scratchCursor = new PhysicsEngine.SimCursor();
    private final TrajectoryPlanner planner = new TrajectoryPlanner();
    private final WorldTracker tracker = new WorldTracker();

    private State state = State.OFF;
    private LandingScanner.JumpTarget activeTarget = null;
    private LandingScanner.LookaheadPreview lookahead = null;

    private enum GroundPhase { SETTLE, WALK_TO_EDGE, ALIGN, SPRINT }
    private GroundPhase groundPhase = GroundPhase.SETTLE;

    private boolean wasOnGround = true;
    private int airTicks = 0;
    private int alignTicks = 0;
    private int settleTicks = 0;
    private int sprintTicks = 0;
    private int jumpCooldownTicks = 0;
    private int antiVoidAborts = 0;
    private int hudRefreshCounter = 0;

    // 2nd-order kriticky tlumená 240Hz lidská kamera
    private boolean hasCameraGoal = false;
    private float goalYaw = 0.0f;
    private float goalPitch = 10.0f;
    private double yawVelDegPerSec = 0.0;
    private double pitchVelDegPerSec = 0.0;
    private long lastFrameNanos = 0L;

    // Telemetrie
    private double lastActualSpeed = 0.0;
    private double lastClearance = 0.0;
    private double lastTickComputeMs = 0.0;
    private int bestStreak = 0;
    private long sessionStartMs = 0L;
    private boolean hasPrevPos = false;
    private double prevX, prevZ;

    // Pre-formátované HUD řetězce (ZERO GC v 240 FPS ParkourHud#render!)
    private String hudStatsText = "#0  Rek:0  0/m";
    private String hudTargetText = "Cíl: čekám na blok...";
    private int hudTargetColor = 0xFF94A3B8;
    private String hudClearanceText = "Anti-Void záchran: 0";
    private int hudClearanceColor = 0xFF64748B;
    private String hudNextText = "";
    private String hudSpeedText = "0.00 m/s (0.000 b/t)";
    private String hudCpuText = "0.00 ms | AV:0";

    private boolean modUp = false;
    private boolean modDown = false;
    private boolean modLeft = false;
    private boolean modRight = false;
    private boolean modJump = false;
    private boolean modShift = false;
    private boolean modSprint = false;

    public ParkourController(ParkourConfig config) {
        this.config = config;
    }

    public State getState() { return state; }
    public double getLastActualSpeed() { return lastActualSpeed; }
    public String getHudStatsText() { return hudStatsText; }
    public String getHudTargetText() { return hudTargetText; }
    public int getHudTargetColor() { return hudTargetColor; }
    public String getHudClearanceText() { return hudClearanceText; }
    public int getHudClearanceColor() { return hudClearanceColor; }
    public String getHudNextText() { return hudNextText; }
    public String getHudSpeedText() { return hudSpeedText; }
    public String getHudCpuText() { return hudCpuText; }

    public boolean isModUp() { return modUp; }
    public boolean isModDown() { return modDown; }
    public boolean isModLeft() { return modLeft; }
    public boolean isModRight() { return modRight; }
    public boolean isModJump() { return modJump; }
    public boolean isModShift() { return modShift; }
    public boolean isModSprint() { return modSprint; }

    public void onToggle(Minecraft mc, boolean enabled) {
        if (!enabled) {
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            yawVelDegPerSec = 0.0;
            pitchVelDegPerSec = 0.0;
            state = State.OFF;
            activeTarget = null;
            lookahead = null;
            groundPhase = GroundPhase.SETTLE;
        } else {
            tracker.reset();
            sessionStartMs = System.currentTimeMillis();
            antiVoidAborts = 0;
            activeTarget = null;
            lookahead = null;
            hasCameraGoal = false;
            yawVelDegPerSec = 0.0;
            pitchVelDegPerSec = 0.0;
            groundPhase = GroundPhase.SETTLE;
            alignTicks = 0;
            settleTicks = 0;
            sprintTicks = 0;
            state = State.SCANNING;
        }
        rebuildHudStrings();
    }

    /**
     * 240Hz kriticky tlumená 2nd-order pružinová kamera přes nativní Entity#turn().
     * Žádné alokace (0 bajtů/snímek), hladký lidský náběh i dojezd bez škubání!
     */
    public void onRenderFrame(Minecraft mc) {
        long now = System.nanoTime();
        if (lastFrameNanos == 0L) {
            lastFrameNanos = now;
            return;
        }
        double dt = (now - lastFrameNanos) * 1e-9;
        lastFrameNanos = now;
        if (dt <= 0.0 || dt > 0.05) dt = 0.00416;

        LocalPlayer player = mc.player;
        if (!config.enabled || config.mode != ParkourConfig.Mode.AUTO_PILOT
                || !hasCameraGoal || player == null || mc.gui.screen() != null) {
            yawVelDegPerSec = 0.0;
            pitchVelDegPerSec = 0.0;
            return;
        }

        double omega = config.cameraSpringOmega;
        double maxVel = config.maxCameraDegPerSec;

        double diffYaw = PhysicsEngine.angleDelta(player.getYRot(), goalYaw);
        double accYaw = (omega * omega) * diffYaw - (2.0 * omega) * yawVelDegPerSec;
        yawVelDegPerSec += accYaw * dt;
        yawVelDegPerSec = Mth.clamp(yawVelDegPerSec, -maxVel, maxVel);
        double stepYaw = yawVelDegPerSec * dt;
        if (Math.abs(diffYaw) < 0.025 && Math.abs(yawVelDegPerSec) < 1.0) {
            stepYaw = 0.0;
            yawVelDegPerSec = 0.0;
        }

        double stepPitch = 0.0;
        if (config.autoPitch) {
            double pOmega = omega * 0.8;
            double diffPitch = goalPitch - player.getXRot();
            double accPitch = (pOmega * pOmega) * diffPitch - (2.0 * pOmega) * pitchVelDegPerSec;
            pitchVelDegPerSec += accPitch * dt;
            pitchVelDegPerSec = Mth.clamp(pitchVelDegPerSec, -maxVel * 0.6, maxVel * 0.6);
            stepPitch = pitchVelDegPerSec * dt;
            if (Math.abs(diffPitch) < 0.025 && Math.abs(pitchVelDegPerSec) < 1.0) {
                stepPitch = 0.0;
                pitchVelDegPerSec = 0.0;
            }
        }

        if (stepYaw != 0.0 || stepPitch != 0.0) {
            player.turn(stepYaw / 0.15, stepPitch / 0.15);
        }
    }

    public void onStartClientTick(Minecraft mc) {
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;

        if (!config.enabled || player == null || level == null || mc.gui.screen() != null) {
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            state = config.enabled ? State.SCANNING : State.OFF;
            activeTarget = null;
            lookahead = null;
            hasPrevPos = false;
            return;
        }

        if (player.isInWater() || player.isInLava() || player.onClimbable()
                || player.isFallFlying() || player.getAbilities().flying || player.isPassenger()) {
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            state = State.SCANNING;
            activeTarget = null;
            lookahead = null;
            hasPrevPos = false;
            return;
        }

        long t0 = System.nanoTime();

        worldCache.capture(level, player);
        playerParams.capture(player);

        double curX = player.getX();
        double curZ = player.getZ();
        if (hasPrevPos) {
            lastActualSpeed = Math.hypot(curX - prevX, curZ - prevZ);
        } else {
            lastActualSpeed = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);
        }
        prevX = curX;
        prevZ = curZ;
        hasPrevPos = true;

        boolean teleported = tracker.updateFromCache(worldCache, player);
        if (teleported) {
            releaseAllModKeys(mc);
            activeTarget = null;
            lookahead = null;
            groundPhase = GroundPhase.SETTLE;
            yawVelDegPerSec = 0.0;
            pitchVelDegPerSec = 0.0;
            sessionStartMs = System.currentTimeMillis();
        }

        if (tracker.getSuccessfulJumps() > bestStreak) {
            bestStreak = tracker.getSuccessfulJumps();
        }
        if (tracker.getSuccessfulJumps() == 0 && sessionStartMs == 0L) {
            sessionStartMs = System.currentTimeMillis();
        }

        if (jumpCooldownTicks > 0) jumpCooldownTicks--;
        setKeyJump(mc, false);

        boolean onGround = player.onGround();

        if (onGround && !wasOnGround) {
            airTicks = 0;
            alignTicks = 0;
            settleTicks = 0;
            sprintTicks = 0;

            BlockPos landedOn = tracker.findSupportingBlock(worldCache, player);
            if (landedOn != null) {
                tracker.onJumpLanded(landedOn.getX(), landedOn.getY(), landedOn.getZ());
                if (tracker.getSuccessfulJumps() > bestStreak) {
                    bestStreak = tracker.getSuccessfulJumps();
                }
            }

            activeTarget = null;
            lookahead = null;
            groundPhase = GroundPhase.SETTLE;
        }

        wasOnGround = onGround;

        if (config.mode == ParkourConfig.Mode.EDGE_ASSIST) {
            hasCameraGoal = false;
            handleEdgeAssist(mc, player, onGround);
        } else {
            handleAutoPilot(mc, player, onGround);
        }

        lastTickComputeMs = (System.nanoTime() - t0) * 1e-6;

        // Obnov texty HUDu max 10x za sekundu (místo 240x za sekundu v renderu!)
        hudRefreshCounter++;
        if (hudRefreshCounter >= 2) {
            hudRefreshCounter = 0;
            rebuildHudStrings();
        }
    }

    // =========================================================================
    //  HUMANFLOW ZERO-VOID AUTO-PILOT AI v5
    // =========================================================================

    private void handleAutoPilot(Minecraft mc, LocalPlayer player, boolean onGround) {
        // 1. VE VZDUCHU -> Lidské plynulé řízení letu (NIKDY se nezastavuje uprostřed skoku!)
        if (!onGround) {
            airTicks++;
            state = State.AIR_FLOW;
            setKeyShift(mc, false);

            if (activeTarget != null) {
                if (airTicks == 2) {
                    lookahead = LandingScanner.findLookaheadFrom(worldCache, playerParams, config, tracker, activeTarget).orElse(null);
                }

                TrajectoryPlanner.AirControl ctrl = planner.computePlayerLikeAirControl(
                        worldCache, playerParams, player,
                        activeTarget.blockPos(),
                        activeTarget.landingCenter(),
                        activeTarget.plan(),
                        airTicks
                );

                if (ctrl.landsOnTarget()) {
                    lastClearance = ctrl.predictedClearance();
                }

                // Lidský předvídavý pohled na přespříští blok N+2 v závěru skoku!
                float camGoalYaw = ctrl.aimYaw();
                Vec3 camLookPt = activeTarget.landingCenter();
                if (airTicks >= 7 && lookahead != null) {
                    float turnToN2 = PhysicsEngine.angleDelta(ctrl.aimYaw(), lookahead.yawFromCurrentTarget());
                    if (Math.abs(turnToN2) <= 48.0f) {
                        camGoalYaw = Mth.wrapDegrees(ctrl.aimYaw() + turnToN2 * 0.35f);
                        camLookPt = lookahead.landingCenter();
                    }
                }

                setCameraGoal(player, camGoalYaw, camLookPt);
                applyMoveKeys(mc, player, ctrl.forward(), ctrl.strafe(), ctrl.sprint(), false);
            } else {
                applyMoveKeys(mc, player, 1, 0, config.autoSprint, false);
            }
            return;
        }

        // 2. NA ZEMI: Validace zamčeného cíle
        if (activeTarget != null && !isTargetStillValid(activeTarget)) {
            activeTarget = null;
            lookahead = null;
            groundPhase = GroundPhase.SETTLE;
        }

        if (activeTarget == null) {
            Optional<LandingScanner.JumpTarget> found = LandingScanner.findBestTarget(
                    worldCache, playerParams, planner, player, config, tracker
            );
            if (found.isPresent()) {
                activeTarget = found.get();
                lastClearance = activeTarget.plan().edgeClearance();
                lookahead = LandingScanner.findLookaheadFrom(worldCache, playerParams, config, tracker, activeTarget).orElse(null);

                TrajectoryPlanner.JumpPlan p = activeTarget.plan();
                float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), p.takeoffYaw()));

                // HUMANFLOW: pokud je to plynulý přímý skok (bez nutnosti couvat) a koukáme skoro na něj,
                // vůbec nebrzdíme do nuly a plynule navážeme!
                if (!p.needRunwayAlign() && yawErr <= 28.0f) {
                    groundPhase = GroundPhase.SPRINT;
                    sprintTicks = 0;
                } else {
                    groundPhase = GroundPhase.SETTLE;
                    settleTicks = 0;
                }
            } else {
                state = State.SCANNING;
                hasCameraGoal = false;
                Vec3 v = player.getDeltaMovement();
                if (Math.hypot(v.x, v.z) > 0.02) {
                    applySafeBrake(mc, player);
                } else {
                    releaseAllModKeys(mc);
                }
                return;
            }
        }

        TrajectoryPlanner.JumpPlan plan = activeTarget.plan();

        // 3. FÁZE SETTLE: Klidná stabilizace na bloku (jen když je potřeba otočka nebo přesný rozběh)
        if (groundPhase == GroundPhase.SETTLE) {
            settleTicks++;
            state = State.SETTLING;
            setCameraGoal(player, plan.takeoffYaw(), activeTarget.landingCenter());

            Vec3 v = player.getDeltaMovement();
            double spd = Math.hypot(v.x, v.z);

            if (!config.airBrake || spd <= 0.025 || settleTicks >= 5) {
                double distToEdge = Math.hypot(
                        player.getX() - activeTarget.takeoffEdge().x,
                        player.getZ() - activeTarget.takeoffEdge().z
                );
                double distToStart = Math.hypot(
                        player.getX() - plan.runwayStartPos().x,
                        player.getZ() - plan.runwayStartPos().z
                );

                if (distToEdge > 1.85 && distToStart > 1.55) {
                    groundPhase = GroundPhase.WALK_TO_EDGE;
                } else if (plan.needRunwayAlign()) {
                    groundPhase = GroundPhase.ALIGN;
                    alignTicks = 0;
                } else {
                    groundPhase = GroundPhase.SPRINT;
                    sprintTicks = 0;
                }
            } else {
                applySafeBrake(mc, player);
                return;
            }
        }

        // 4. FÁZE WALK_TO_EDGE (větší startovní platformy)
        if (groundPhase == GroundPhase.WALK_TO_EDGE) {
            state = State.WALK_TO_EDGE;
            Vec3 wp = plan.needRunwayAlign() ? plan.runwayStartPos() : activeTarget.takeoffEdge();
            double distWp = Math.hypot(wp.x - player.getX(), wp.z - player.getZ());
            if (distWp <= 1.25) {
                groundPhase = plan.needRunwayAlign() ? GroundPhase.ALIGN : GroundPhase.SPRINT;
                alignTicks = 0;
                sprintTicks = 0;
            } else {
                float walkYaw = PhysicsEngine.yawTo(player.getX(), player.getZ(), wp.x, wp.z);
                setCameraGoal(player, walkYaw, activeTarget.landingCenter());

                scratchCursor.setFromPlayer(player);
                PhysicsEngine.stepInPlace(worldCache, playerParams, scratchCursor, 1, 0, false, true, false, walkYaw);
                if (!scratchCursor.onGround) {
                    groundPhase = GroundPhase.SETTLE;
                    settleTicks = 0;
                    applySafeBrake(mc, player);
                    return;
                }
                float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), walkYaw));
                applyMoveKeys(mc, player, yawErr < 35.0f ? 1 : 0, 0, distWp > 2.2 && yawErr < 20.0f, false);
                return;
            }
        }

        // 5. FÁZE ALIGN: Plynulé postavení na start rozběhu (s deadzone proti cukání)
        if (groundPhase == GroundPhase.ALIGN) {
            alignTicks++;
            state = State.ALIGNING;
            setCameraGoal(player, plan.takeoffYaw(), activeTarget.landingCenter());

            Vec3 start = plan.runwayStartPos();
            double dx = start.x - player.getX();
            double dz = start.z - player.getZ();
            double err = Math.hypot(dx, dz);
            float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), plan.takeoffYaw()));
            double spd = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);

            double tol = (alignTicks < 16) ? 0.075 : 0.14;

            if ((err <= tol && yawErr <= 3.0f && spd <= 0.032) || (alignTicks >= 22 && yawErr <= 5.0f)) {
                groundPhase = GroundPhase.SPRINT;
                sprintTicks = 0;
            } else if (err <= tol) {
                applyMoveKeys(mc, player, 0, 0, false, true);
                return;
            } else {
                double rad = Math.toRadians(player.getYRot());
                double fwdX = -Math.sin(rad);
                double fwdZ = Math.cos(rad);
                double leftX = Math.cos(rad);
                double leftZ = Math.sin(rad);

                double localFwd = dx * fwdX + dz * fwdZ;
                double localLeft = dx * leftX + dz * leftZ;

                int cf = localFwd > 0.03 ? 1 : (localFwd < -0.03 ? -1 : 0);
                int cs = localLeft > 0.03 ? 1 : (localLeft < -0.03 ? -1 : 0);

                scratchCursor.setFromPlayer(player);
                PhysicsEngine.stepInPlace(worldCache, playerParams, scratchCursor, cf, cs, false, false, false, player.getYRot());
                boolean needSneak = !scratchCursor.onGround || err < 0.25;
                applyMoveKeys(mc, player, cf, cs, false, needSneak);
                return;
            }
        }

        // 6. FÁZE SPRINT: Rozběh + LIVE ANTI-VOID GUARD na skutečném úhlu kamery!
        executeGuardedSprint(mc, player, activeTarget);
    }

    private void executeGuardedSprint(
            Minecraft mc,
            LocalPlayer player,
            LandingScanner.JumpTarget target
    ) {
        TrajectoryPlanner.JumpPlan plan = target.plan();
        float aimYaw = (plan.neoSide() != 0 || plan.isCornerLane())
                ? plan.takeoffYaw()
                : PhysicsEngine.yawTo(player.getX(), player.getZ(), target.landingCenter().x, target.landingCenter().z);

        setCameraGoal(player, aimYaw, target.landingCenter());
        float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), aimYaw));

        // Pokud teprve vyrážíme a kamera ještě nedotočila, krátce vyčkej (žádný šikmý pád!)
        if (yawErr > 8.5f && sprintTicks == 0 && lastActualSpeed < 0.06) {
            state = State.ALIGNING;
            applySafeBrake(mc, player);
            return;
        }

        if (plan.strategy() == TrajectoryPlanner.Strategy.STEP_UP) {
            applyMoveKeys(mc, player, 1, 0, false, false);
            if (jumpCooldownTicks == 0) {
                triggerJump(mc, player, false);
            }
            return;
        }

        boolean useSprint = plan.useSprint() && config.autoSprint && playerParams.canSprint;
        sprintTicks++;

        TrajectoryPlanner.EdgeDecision decision = planner.evaluateLiveSprintTick(
                worldCache, playerParams, player,
                target.blockPos(), target.landingCenter(),
                plan, player.getYRot()
        );

        switch (decision.type()) {
            case KEEP_MOVING -> {
                state = (plan.strategy() == TrajectoryPlanner.Strategy.FLOW_SPRINT)
                        ? State.FLOW_CHAIN
                        : State.SPRINTING;
                applyMoveKeys(mc, player, 1, 0, useSprint, false);
            }
            case MICRO_WALK -> {
                state = State.SPRINTING;
                lastClearance = decision.predictedClearance();
                applyMoveKeys(mc, player, 1, 0, false, false);
            }
            case MICRO_COAST -> {
                state = State.SPRINTING;
                lastClearance = decision.predictedClearance();
                applyMoveKeys(mc, player, 0, 0, false, false);
            }
            case MICRO_SNEAK -> {
                state = State.SPRINTING;
                lastClearance = decision.predictedClearance();
                applyMoveKeys(mc, player, 1, 0, false, true);
            }
            case JUMP_NOW -> {
                lastClearance = decision.predictedClearance();
                applyMoveKeys(mc, player, 1, 0, useSprint, false);
                if (jumpCooldownTicks == 0) {
                    triggerJump(mc, player, useSprint);
                    sprintTicks = 0;
                }
            }
            case ABORT_SHIFT -> {
                antiVoidAborts++;
                state = State.ANTI_VOID;
                sprintTicks = 0;
                // Přepočítej čistý fázový rozběh z aktuálního bloku
                replanLockedTarget(player);
                groundPhase = GroundPhase.SETTLE;
                settleTicks = 0;
                applyMoveKeys(mc, player, -1, 0, false, true);
            }
        }
    }

    private void replanLockedTarget(LocalPlayer player) {
        if (activeTarget == null) return;
        BlockPos startBlk = tracker.findSupportingBlock(worldCache, player);
        if (startBlk == null) {
            startBlk = BlockPos.containing(player.getX(), player.getY() - 0.1, player.getZ());
        }
        TrajectoryPlanner.JumpPlan fresh = planner.planJump(
                worldCache, playerParams, player,
                startBlk, activeTarget.blockPos(), activeTarget.landingCenter(), activeTarget.takeoffEdge(),
                config.neoJumps, config.runwayOptimizer
        );
        if (fresh != null && fresh.verified()) {
            activeTarget = new LandingScanner.JumpTarget(
                    activeTarget.blockPos(), activeTarget.landingCenter(),
                    startBlk, fresh.takeoffEdgePos(),
                    activeTarget.centerDistance(), activeTarget.estimatedGap(),
                    activeTarget.deltaY(), fresh.takeoffYaw(),
                    activeTarget.isHardJump(), activeTarget.isolatedPillar(),
                    activeTarget.newlySpawned(), activeTarget.spawnSeq(),
                    fresh, activeTarget.score()
            );
            lastClearance = fresh.edgeClearance();
        } else {
            activeTarget = null;
        }
    }

    private void handleEdgeAssist(Minecraft mc, LocalPlayer player, boolean onGround) {
        setKeyUp(mc, false);
        setKeyDown(mc, false);
        setKeyLeft(mc, false);
        setKeyRight(mc, false);

        if (!onGround) {
            airTicks++;
            state = State.AIR_FLOW;
            setKeyShift(mc, false);
            return;
        }

        if (settleTicks > 0) {
            settleTicks--;
            state = State.SETTLING;
            setKeySprint(mc, false);
            setKeyShift(mc, true);
            if (settleTicks == 0) setKeyShift(mc, false);
            return;
        } else {
            setKeyShift(mc, false);
        }

        boolean movingForward = mc.options.keyUp.isDown() && !mc.options.keyShift.isDown();
        if (!movingForward) {
            setKeySprint(mc, false);
            state = State.SCANNING;
            return;
        }

        boolean sprint = config.autoSprint && playerParams.canSprint;
        if (sprint) {
            player.setSprinting(true);
            setKeySprint(mc, true);
        }

        scratchCursor.setFromPlayer(player);
        PhysicsEngine.stepInPlace(worldCache, playerParams, scratchCursor, 1, 0, false, sprint, false, player.getYRot());
        if ((!scratchCursor.onGround || scratchCursor.hitWall) && jumpCooldownTicks == 0) {
            triggerJump(mc, player, sprint);
            return;
        }

        state = State.SPRINTING;
    }

    private void rebuildHudStrings() {
        int jumps = tracker.getSuccessfulJumps();
        double jpm = 0.0;
        if (jumps > 0 && sessionStartMs > 0L) {
            double mins = Math.max(0.05, (System.currentTimeMillis() - sessionStartMs) / 60000.0);
            jpm = jumps / mins;
        }
        hudStatsText = "#" + jumps + "  Rek:" + bestStreak + "  " + Math.round(jpm) + "/m";

        if (activeTarget != null) {
            String fifoTag = activeTarget.newlySpawned() ? " FIFO" : "";
            hudTargetText = activeTarget.shortLabel() + " [" + activeTarget.plan().strategy().label() + "]" + fifoTag;
            hudTargetColor = activeTarget.newlySpawned()
                    ? 0xFF38BDF8
                    : (activeTarget.isHardJump() ? 0xFFFACC15 : 0xFF4ADE80);

            long cm = Math.round(Math.max(0.0, lastClearance) * 100.0);
            hudClearanceText = "Rezerva: +" + cm + " cm";
            hudClearanceColor = cm >= 20 ? 0xFF4ADE80 : (cm >= 6 ? 0xFFFACC15 : 0xFFFB923C);
        } else {
            hudTargetText = "Cíl: čekám na blok...";
            hudTargetColor = 0xFF94A3B8;
            hudClearanceText = "Anti-Void záchran: " + antiVoidAborts;
            hudClearanceColor = 0xFF64748B;
        }

        hudNextText = (lookahead != null) ? ("N+2: " + lookahead.shortLabel()) : "";

        double mps = lastActualSpeed * 20.0;
        hudSpeedText = String.format("%.2f m/s (%.3f b/t)", mps, lastActualSpeed);
        hudCpuText = String.format("%.2f ms | AV:%d", lastTickComputeMs, antiVoidAborts);
    }

    private boolean isTargetStillValid(LandingScanner.JumpTarget target) {
        BlockPos p = target.blockPos();
        if (!worldCache.isSolidAt(p.getX(), p.getY(), p.getZ())) return false;
        return !tracker.isRecentlyVisited(p.getX(), p.getY(), p.getZ())
                || tracker.isNewlySpawned(p.getX(), p.getY(), p.getZ());
    }

    private void applySafeBrake(Minecraft mc, LocalPlayer player) {
        Vec3 v = player.getDeltaMovement();
        double speed = Math.hypot(v.x, v.z);
        int cmdFwd = 0;
        int cmdStr = 0;
        if (speed > 0.04) {
            double rad = Math.toRadians(player.getYRot());
            double fwdX = -Math.sin(rad);
            double fwdZ = Math.cos(rad);
            double leftX = Math.cos(rad);
            double leftZ = Math.sin(rad);
            double velFwd = v.x * fwdX + v.z * fwdZ;
            double velLeft = v.x * leftX + v.z * leftZ;
            if (velFwd > 0.03) cmdFwd = -1;
            else if (velFwd < -0.03) cmdFwd = 1;
            if (velLeft > 0.03) cmdStr = -1;
            else if (velLeft < -0.03) cmdStr = 1;
        }
        applyMoveKeys(mc, player, cmdFwd, cmdStr, false, true);
    }

    private void triggerJump(Minecraft mc, LocalPlayer player, boolean sprint) {
        if (sprint && playerParams.canSprint) {
            player.setSprinting(true);
            setKeySprint(mc, true);
        }
        setKeyShift(mc, false);
        setKeyJump(mc, true);
        jumpCooldownTicks = 3;
        state = State.JUMP_TRIGGER;
    }

    private void setCameraGoal(LocalPlayer player, float targetYaw, Vec3 lookTarget) {
        this.goalYaw = targetYaw;
        if (config.autoPitch && lookTarget != null) {
            float desired = PhysicsEngine.pitchTo(
                    player.getX(), player.getY() + 1.62, player.getZ(),
                    lookTarget.x, lookTarget.y, lookTarget.z
            );
            this.goalPitch = Mth.clamp(desired, -14.0f, 32.0f);
        } else {
            this.goalPitch = player.getXRot();
        }
        this.hasCameraGoal = true;
    }

    private void applyMoveKeys(
            Minecraft mc,
            LocalPlayer player,
            int forward,
            int strafe,
            boolean sprint,
            boolean sneak
    ) {
        setKeyUp(mc, forward > 0);
        setKeyDown(mc, forward < 0);
        setKeyLeft(mc, strafe > 0);
        setKeyRight(mc, strafe < 0);
        setKeyShift(mc, sneak);

        boolean wantSprint = sprint && forward > 0 && !sneak && playerParams.canSprint;
        setKeySprint(mc, wantSprint);
        if (wantSprint) {
            player.setSprinting(true);
        }
    }

    private void setKeyUp(Minecraft mc, boolean down) {
        if (down) { mc.options.keyUp.setDown(true); modUp = true; }
        else if (modUp) { mc.options.keyUp.setDown(false); modUp = false; }
    }

    private void setKeyDown(Minecraft mc, boolean down) {
        if (down) { mc.options.keyDown.setDown(true); modDown = true; }
        else if (modDown) { mc.options.keyDown.setDown(false); modDown = false; }
    }

    private void setKeyLeft(Minecraft mc, boolean down) {
        if (down) { mc.options.keyLeft.setDown(true); modLeft = true; }
        else if (modLeft) { mc.options.keyLeft.setDown(false); modLeft = false; }
    }

    private void setKeyRight(Minecraft mc, boolean down) {
        if (down) { mc.options.keyRight.setDown(true); modRight = true; }
        else if (modRight) { mc.options.keyRight.setDown(false); modRight = false; }
    }

    private void setKeyJump(Minecraft mc, boolean down) {
        if (down) { mc.options.keyJump.setDown(true); modJump = true; }
        else if (modJump) { mc.options.keyJump.setDown(false); modJump = false; }
    }

    private void setKeyShift(Minecraft mc, boolean down) {
        if (down) { mc.options.keyShift.setDown(true); modShift = true; }
        else if (modShift) { mc.options.keyShift.setDown(false); modShift = false; }
    }

    private void setKeySprint(Minecraft mc, boolean down) {
        if (down) { mc.options.keySprint.setDown(true); modSprint = true; }
        else if (modSprint) { mc.options.keySprint.setDown(false); modSprint = false; }
    }

    public void releaseAllModKeys(Minecraft mc) {
        setKeyUp(mc, false);
        setKeyDown(mc, false);
        setKeyLeft(mc, false);
        setKeyRight(mc, false);
        setKeyJump(mc, false);
        setKeyShift(mc, false);
        setKeySprint(mc, false);
        settleTicks = 0;
        alignTicks = 0;
        sprintTicks = 0;
    }
}
