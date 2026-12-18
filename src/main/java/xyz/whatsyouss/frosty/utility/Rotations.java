package xyz.whatsyouss.frosty.utility;

import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import xyz.whatsyouss.frosty.events.impl.*;
import xyz.whatsyouss.frosty.modules.Module;
import xyz.whatsyouss.frosty.modules.impl.other.MoveFix;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import static xyz.whatsyouss.frosty.Frosty.mc;

public class Rotations {

    public static float serverYaw;
    public static float serverPitch;
    public static float lastServerYaw;
    public static float lastServerPitch;
    public static int lastServerRotationEntityId = Integer.MIN_VALUE;
    public static float preYaw;
    public static float prePitch;

    public static boolean rotating, packetSent = false;

    private static Map<Module, RotationRequest> rotationRequests = new HashMap<>();
    private static Module currentRotationOwner = null;

    private static boolean smoothRotating = false;
    private static float targetYaw;
    private static float targetPitch;
    private static float smoothFactor;
    private static float smoothProgress;
    private static float smoothStartYaw;
    private static float smoothStartPitch;
    private static int lastRotationUpdateTick = -1;
    private static final DirectionalInput[] EIGHT_DIRECTIONS = new DirectionalInput[]{
            DirectionalInput.FORWARDS,
            DirectionalInput.FORWARDS_LEFT,
            DirectionalInput.LEFT,
            DirectionalInput.BACKWARDS_LEFT,
            DirectionalInput.BACKWARDS,
            DirectionalInput.BACKWARDS_RIGHT,
            DirectionalInput.RIGHT,
            DirectionalInput.FORWARDS_RIGHT
    };
    private static boolean silentAnchorValid;
    private static double silentAnchorX;
    private static double silentAnchorZ;
    private static double silentAnchorWishX;
    private static double silentAnchorWishZ;
    private static double silentLastPlayerX;
    private static double silentLastPlayerZ;
    private static int silentAnchorEntityId = Integer.MIN_VALUE;
    private static DirectionalInput lastSilentInput = DirectionalInput.NONE;

    private static class RotationRequest {
        public final float yaw;
        public final float pitch;
        public final int priority;
        public final boolean smooth;
        public final float smoothFactor;

        public RotationRequest(float yaw, float pitch, int priority, boolean smooth, float smoothFactor) {
            this.yaw = yaw;
            this.pitch = pitch;
            this.priority = priority;
            this.smooth = smooth;
            this.smoothFactor = smoothFactor;
        }
    }

    public Rotations() {
    }

    public static void setRotate(Module module, float yaw, float pitch, int priority, float smooth) {
        if (module == null || !module.isEnabled()) {
            return;
        }
        boolean useSmooth = smooth > 0f;
        RotationRequest previous = rotationRequests.get(module);
        rotationRequests.put(module, new RotationRequest(yaw, pitch, priority, useSmooth, smooth));
        updateRotation(previous == null || previous.priority != priority || !previous.smooth);
    }

    private static void updateRotation() {
        updateRotation(true);
    }

    private static void updateRotation(boolean resetSmooth) {
        if (rotationRequests.isEmpty()) {
            cancelRotate();
            return;
        }

        Module highestPriorityModule = null;
        RotationRequest highestPriorityRequest = null;

        for (Map.Entry<Module, RotationRequest> entry : rotationRequests.entrySet()) {
            if (highestPriorityRequest == null || entry.getValue().priority > highestPriorityRequest.priority) {
                highestPriorityModule = entry.getKey();
                highestPriorityRequest = entry.getValue();
            }
        }

        if (highestPriorityRequest != null) {
            boolean ownerChanged = currentRotationOwner != highestPriorityModule;
            boolean completedTargetChanged = smoothRotating
                    && smoothProgress >= 1.0f
                    && (Math.abs(Mth.wrapDegrees(highestPriorityRequest.yaw - targetYaw)) > 0.1f
                    || Math.abs(highestPriorityRequest.pitch - targetPitch) > 0.1f);
            currentRotationOwner = highestPriorityModule;

            if (highestPriorityRequest.smooth) {
                targetYaw = highestPriorityRequest.yaw;
                targetPitch = highestPriorityRequest.pitch;
                smoothFactor = Math.max(0.01f, highestPriorityRequest.smoothFactor);
                if (resetSmooth || !smoothRotating || ownerChanged || completedTargetChanged) {
                    boolean wasRotating = rotating;
                    smoothProgress = 0f;
                    smoothStartYaw = rotating ? serverYaw : mc.player.getYRot();
                    smoothStartPitch = rotating ? serverPitch : mc.player.getXRot();
                    if (!wasRotating) {
                        serverYaw = smoothStartYaw;
                        serverPitch = smoothStartPitch;
                    }
                }
                smoothRotating = true;
                rotating = true;
            } else {
                if (!rotating && mc.player != null) {
                    serverYaw = mc.player.getYRot();
                    serverPitch = mc.player.getXRot();
                }
                serverYaw = getServerGCDFixedRotation(highestPriorityRequest.yaw, serverYaw, true);
                serverPitch = Mth.clamp(getServerGCDFixedRotation(highestPriorityRequest.pitch, serverPitch, false), -90.0F, 90.0F);
                rotating = true;
                smoothRotating = false;

                if (!packetSent) {
                    packetSent = true;
                }
            }
        }
    }

    public static void cancelRotate(Module module) {
        rotationRequests.remove(module);

        if (rotationRequests.isEmpty()) {
            cancelRotate();
        } else {
            updateRotation(true);
        }
    }

    public static void cancelRotate() {
        rotationRequests.clear();
        currentRotationOwner = null;
        rotating = false;
        smoothRotating = false;
        smoothProgress = 0f;
        lastRotationUpdateTick = -1;
        resetSilentMoveFix();
        if (packetSent) {
            packetSent = false;
        }
    }

    @EventHandler
    public void onPreUpdate(PreUpdateEvent event) {
        if (rotationRequests.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<Module, RotationRequest>> iterator = rotationRequests.entrySet().iterator();

        while (iterator.hasNext()) {
            Map.Entry<Module, RotationRequest> entry = iterator.next();
            Module module = entry.getKey();

            if (!module.isEnabled()) {
                iterator.remove();
            }
        }
    }

    private static float getServerGCDFixedRotation(float targetRotation, float currentRotation, boolean wrap) {
        if (mc.options == null) return targetRotation;
        float sensitivity = mc.options.sensitivity().get().floatValue();
        float f = sensitivity * 0.6F + 0.2F;
        float gcd = f * f * f * 8.0F * 0.15F;
        if (gcd <= 0.0F) return targetRotation;

        float delta = wrap ? Mth.wrapDegrees(targetRotation - currentRotation) : (targetRotation - currentRotation);
        int pixels = Math.round(delta / gcd);
        return currentRotation + (pixels * gcd);
    }

    public static void recordServerRotation(int entityId, float yaw, float pitch) {
        lastServerRotationEntityId = entityId;
        lastServerYaw = yaw;
        lastServerPitch = pitch;
    }

    public static boolean hasRecordedServerRotation(int entityId) {
        return lastServerRotationEntityId == entityId;
    }

    public static void updateServerRotation() {
        if (!rotating || !smoothRotating || mc.player == null) {
            return;
        }

        int tick = mc.player.tickCount;
        if (lastRotationUpdateTick == tick) {
            return;
        }
        lastRotationUpdateTick = tick;

        float progressStep = 1.0f / Math.max(1.0f, smoothFactor);
        smoothProgress += progressStep;
        if (smoothProgress >= 1.0f) {
            smoothProgress = 1.0f;
            serverYaw = getServerGCDFixedRotation(targetYaw, serverYaw, true);
            serverPitch = Mth.clamp(getServerGCDFixedRotation(targetPitch, serverPitch, false), -90.0F, 90.0F);
            return;
        }

        float t = smoothProgress < 0.5f
                ? 2.0f * smoothProgress * smoothProgress
                : 1.0f - (float) Math.pow(-2.0f * smoothProgress + 2.0f, 2.0f) / 2.0f;

        float lerpYaw = smoothStartYaw + Mth.wrapDegrees(targetYaw - smoothStartYaw) * t;
        float lerpPitch = smoothStartPitch + (targetPitch - smoothStartPitch) * t;

        serverYaw = getServerGCDFixedRotation(lerpYaw, serverYaw, true);
        serverPitch = Mth.clamp(getServerGCDFixedRotation(lerpPitch, serverPitch, false), -90.0F, 90.0F);
    }

    @EventHandler
    public void onPreMotion(PreMotionEvent e) {
        if (!rotating) {
            return;
        }

        updateServerRotation();

        e.setYaw(serverYaw);
        e.setPitch(serverPitch);
    }
    @EventHandler
    public void onStrafe(StrafeEvent e) {
        if (MoveFix.shouldApply()) {
            updateServerRotation();
            e.setYaw(serverYaw);
        }
    }

    @EventHandler
    public void onJump(JumpEvent e) {
        if (MoveFix.shouldApply()) {
            updateServerRotation();
            e.setYaw(serverYaw);
        }
    }

    public static DirectionalInput calculateCorrectedInput(DirectionalInput originalInput, float originalYaw, float serverYaw) {
        return calculateCorrectedInput(originalInput, originalYaw, serverYaw, false);
    }

    public static DirectionalInput calculateCorrectedInput(DirectionalInput originalInput, float originalYaw, float serverYaw, boolean jumping) {
        if (!originalInput.isMoving()) {
            resetSilentMoveFix();
            return DirectionalInput.NONE;
        }

        Vec2 wishWorld = inputToWorldDirection(originalInput, originalYaw);
        if (wishWorld.lengthSquared() < 1.0E-6f) {
            resetSilentMoveFix();
            return DirectionalInput.NONE;
        }

        if (MoveFix.isSilent()) {
            return getSilentInputFromWorldDirection(wishWorld.x, wishWorld.y, serverYaw, jumping);
        }

        resetSilentMoveFix();
        return getStrictInputFromWorldDirection(wishWorld.x, wishWorld.y, serverYaw);
    }

    private static DirectionalInput getStrictInputFromWorldDirection(double wishX, double wishZ, float serverYaw) {
        DirectionalInput bestInput = DirectionalInput.NONE;
        double bestDot = -Double.MAX_VALUE;

        for (DirectionalInput candidate : EIGHT_DIRECTIONS) {
            Vec2 dir = inputToWorldDirection(candidate, serverYaw);
            double dot = dir.x * wishX + dir.y * wishZ;
            if (dot > bestDot) {
                bestDot = dot;
                bestInput = candidate;
            }
        }

        return bestInput;
    }

    private static DirectionalInput getSilentInputFromWorldDirection(double wishX, double wishZ, float serverYaw, boolean jumping) {
        if (mc.player == null) {
            return getStrictInputFromWorldDirection(wishX, wishZ, serverYaw);
        }

        double playerX = mc.player.getX();
        double playerZ = mc.player.getZ();
        int entityId = mc.player.getId();

        boolean movedTooFar = silentAnchorValid
                && ((playerX - silentLastPlayerX) * (playerX - silentLastPlayerX)
                + (playerZ - silentLastPlayerZ) * (playerZ - silentLastPlayerZ)) > 4.0;
        boolean directionChanged = silentAnchorValid
                && (wishX * silentAnchorWishX + wishZ * silentAnchorWishZ) < 0.999;

        if (!silentAnchorValid
                || silentAnchorEntityId != entityId
                || movedTooFar
                || directionChanged
                || mc.player.horizontalCollision
                || mc.player.hurtTime > 0) {
            silentAnchorValid = true;
            silentAnchorEntityId = entityId;
            silentAnchorX = playerX;
            silentAnchorZ = playerZ;
            silentAnchorWishX = wishX;
            silentAnchorWishZ = wishZ;
        }

        silentLastPlayerX = playerX;
        silentLastPlayerZ = playerZ;

        double nPerpX = -wishZ;
        double nPerpZ = wishX;

        double crossTrackPosError = (playerX - silentAnchorX) * nPerpX + (playerZ - silentAnchorZ) * nPerpZ;
        crossTrackPosError = Mth.clamp(crossTrackPosError, -0.25, 0.25);

        Vec3 velocity = mc.player.getDeltaMovement();
        double vPerp = velocity.x * nPerpX + velocity.z * nPerpZ;

        if (jumping && mc.player.onGround() && mc.player.isSprinting()) {
            float serverRad = serverYaw * ((float) Math.PI / 180.0F);
            double jumpBoostX = -Mth.sin(serverRad) * 0.2;
            double jumpBoostZ = Mth.cos(serverRad) * 0.2;
            vPerp += jumpBoostX * nPerpX + jumpBoostZ * nPerpZ;
        }

        float friction = 0.91f;
        double accel;
        if (mc.player.onGround()) {
            BlockPos belowPos = mc.player.getBlockPosBelowThatAffectsMyMovement();
            float blockFriction = mc.level != null
                    ? mc.level.getBlockState(belowPos).getBlock().getFriction()
                    : 0.6f;
            friction = blockFriction * 0.91f;
            float slipperinessFactor = 0.21600002f / (blockFriction * blockFriction * blockFriction);
            accel = mc.player.getSpeed() * slipperinessFactor;
        } else {
            accel = mc.player.isSprinting() ? 0.026 : 0.02;
        }
        if (mc.player.isCrouching()) {
            accel *= 0.3;
        }
        if (mc.player.isUsingItem() && !mc.player.isPassenger()) {
            accel *= 0.2;
        }
        accel = Math.max(0.01, accel);

        double tau = Mth.clamp(1.0 / Math.max(0.15, 1.0 - friction), 1.0, 3.0);

        DirectionalInput bestNeg = null;
        double bestNegAlong = -Double.MAX_VALUE;
        double bestNegCross = 0.0;

        DirectionalInput bestPos = null;
        double bestPosAlong = -Double.MAX_VALUE;
        double bestPosCross = 0.0;

        DirectionalInput closestOverall = DirectionalInput.NONE;
        double closestAlong = -Double.MAX_VALUE;

        for (DirectionalInput candidate : EIGHT_DIRECTIONS) {
            Vec2 dir = inputToWorldDirection(candidate, serverYaw);
            double along = dir.x * wishX + dir.y * wishZ;
            double cross = dir.x * nPerpX + dir.y * nPerpZ;

            if (along > closestAlong) {
                closestAlong = along;
                closestOverall = candidate;
            }
            if (cross <= 1.0E-6 && along > bestNegAlong) {
                bestNegAlong = along;
                bestNegCross = cross;
                bestNeg = candidate;
            }
            if (cross >= -1.0E-6 && along > bestPosAlong) {
                bestPosAlong = along;
                bestPosCross = cross;
                bestPos = candidate;
            }
        }

        if (closestAlong > 0.9999 && Math.abs(crossTrackPosError) < 0.015 && Math.abs(vPerp) < 0.015) {
            lastSilentInput = closestOverall;
            return closestOverall;
        }

        if (bestNeg == null) {
            lastSilentInput = bestPos != null ? bestPos : closestOverall;
            return lastSilentInput;
        }
        if (bestPos == null || bestNeg.equals(bestPos)) {
            lastSilentInput = bestNeg;
            return bestNeg;
        }

        double predNeg = Math.abs(crossTrackPosError + tau * (vPerp + accel * bestNegCross));
        double predPos = Math.abs(crossTrackPosError + tau * (vPerp + accel * bestPosCross));

        final double hysteresis = 0.005;
        if (bestNeg.equals(lastSilentInput) && predNeg <= predPos + hysteresis) {
            return bestNeg;
        }
        if (bestPos.equals(lastSilentInput) && predPos <= predNeg + hysteresis) {
            return bestPos;
        }

        DirectionalInput chosen;
        if (Math.abs(predNeg - predPos) <= 1.0E-6) {
            chosen = bestNegAlong >= bestPosAlong ? bestNeg : bestPos;
        } else {
            chosen = predNeg < predPos ? bestNeg : bestPos;
        }

        lastSilentInput = chosen;
        return chosen;
    }

    public static void resetSilentMoveFix() {
        silentAnchorValid = false;
        silentAnchorEntityId = Integer.MIN_VALUE;
        lastSilentInput = DirectionalInput.NONE;
    }

    private static Vec2 inputToWorldDirection(DirectionalInput input, float yaw) {
        float forward = (input.isForwards() ? 1.0f : 0.0f) - (input.isBackwards() ? 1.0f : 0.0f);
        float sideways = (input.isLeft() ? 1.0f : 0.0f) - (input.isRight() ? 1.0f : 0.0f);
        if (forward == 0.0f && sideways == 0.0f) {
            return Vec2.ZERO;
        }

        float invLen = (float) (1.0 / Math.hypot(sideways, forward));
        sideways *= invLen;
        forward *= invLen;

        float rad = yaw * ((float) Math.PI / 180.0F);
        float sin = Mth.sin(rad);
        float cos = Mth.cos(rad);

        return new Vec2(sideways * cos - forward * sin, forward * cos + sideways * sin);
    }

}
