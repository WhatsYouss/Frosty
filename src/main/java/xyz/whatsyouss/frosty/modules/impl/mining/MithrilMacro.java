package xyz.whatsyouss.frosty.modules.impl.mining;

import meteordevelopment.orbit.EventHandler;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.ClipContext;
import xyz.whatsyouss.frosty.events.impl.PreUpdateEvent;
import xyz.whatsyouss.frosty.interfaces.IKeyMapping;
import xyz.whatsyouss.frosty.modules.Module;
import xyz.whatsyouss.frosty.settings.impl.ButtonSetting;
import xyz.whatsyouss.frosty.settings.impl.SelectSetting;
import xyz.whatsyouss.frosty.settings.impl.SliderSetting;
import xyz.whatsyouss.frosty.utility.BlockUtils;
import xyz.whatsyouss.frosty.utility.RotationUtils;
import xyz.whatsyouss.frosty.utility.Utils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

public class MithrilMacro extends Module {

    private static final long FAILED_TARGET_COOLDOWN_MS = 5_000L;
    private static final long AIM_BLOCKED_COOLDOWN_MS = 2_500L;
    private static final long AIM_BLOCKED_TIMEOUT_MS = 350L;
    private static final double MIN_FACE_MARGIN = 0.03;

    private final String[] mithrilTypes = new String[]{"Gray", "Prismarine", "Blue"};
    private final String[] CNmithrilTypes = new String[]{"灰色", "海晶石类", "蓝色"};

    public SelectSetting prioritize;
    public SliderSetting rotateSmoothing, maxBreaktime;
    public ButtonSetting titanium, smartRotation, aimCheck;

    private int toolSlot = -1;

    private long targetStartTime;
    private long aimBlockedSince;
    private int blockTransitions;
    private BlockPos targetPos;
    private Block lastTarget;
    private Vec3 targetHitVec;
    private Direction targetFace;
    private final Map<BlockPos, Long> skippedTargets = new HashMap<>();

    private boolean startPacketSent = false;
    private boolean holdingAttackKey = false;

    public MithrilMacro() {
        super("MithrilMacro", "秘银宏", category.Mining);

        this.registerSetting(prioritize = new SelectSetting("Prioritize", "优先", 0, mithrilTypes, CNmithrilTypes));
        this.registerSetting(rotateSmoothing = new SliderSetting("Rotate smoothing", 0, 0, 5, 1, "转向丝滑度"));
        this.registerSetting(smartRotation = new ButtonSetting("Smart Rotation", "转向优化", true));
        this.registerSetting(maxBreaktime = new SliderSetting("Max Breaktime", "s", 1, 0.5, 7, 0.1, "最大破坏时间"));
        this.registerSetting(titanium = new ButtonSetting("Titanium", "钛", true));
        this.registerSetting(aimCheck = new ButtonSetting("Aim check", "只在瞄准时破坏", true));
    }

    @Override
    public void onEnable() {
//        if (ModuleManager.commissionMacro.isEnabled() && CommissionMacro.state != MINING) {
//            ModuleManager.commissionMacro.disable();
//        }
        if (!Utils.nullCheck()) return;
        skippedTargets.clear();
        holdingAttackKey = false;
        toolSlot = -1;
        for (int i = 0; i < 9; i++) {
            var stack = mc.player.getInventory().getItem(i);
            if (stack.isEmpty()) continue;
            String name = Utils.getLiteral(stack.getCustomName() != null
                    ? stack.getCustomName().toString() : "").toLowerCase();
            if (name.contains("drill") || name.contains("pickaxe") || name.contains("2000")) {
                toolSlot = i;
                break;
            }
        }
        if (toolSlot == -1) {
            Utils.addChatMessage("Mining Tool not found!");
            this.disable();
        }
    }

    @Override
    public void onDisable() {
        resetTarget();
        skippedTargets.clear();
        if (mc.options != null && mc.options.keyAttack.isDown()) {
            IKeyMapping.get(mc.options.keyAttack).setDown(false);
        }
        holdingAttackKey = false;
    }

    @EventHandler
    public void onPreUpdate(PreUpdateEvent event) {
        if (!Utils.nullCheck()) {
            return;
        }

        boolean switchedSlot = false;
        if (toolSlot != -1 && mc.player.getInventory().getSelectedSlot() != toolSlot) {
            mc.player.getInventory().setSelectedSlot(toolSlot);
            switchedSlot = true;
        }

        if (!aimCheck.isToggled() && mc.gui.screen() == null) {
            if (!mc.mouseHandler.isMouseGrabbed()) {
                mc.mouseHandler.grabMouse();
            }
            if (!mc.options.keyAttack.isDown()) {
                IKeyMapping.get(mc.options.keyAttack).setDown(true);
            }
            holdingAttackKey = true;
        } else if (holdingAttackKey) {
            if (mc.options.keyAttack.isDown()) {
                IKeyMapping.get(mc.options.keyAttack).setDown(false);
            }
            holdingAttackKey = false;
        }

        if (targetPos != null) {
            if (!isValidTarget(targetPos)) {
                resetTarget();
            } else if (!canClipTarget(targetPos, targetHitVec)) {
                HitCandidate updated = findBestHit(targetPos);
                if (updated == null) {
                    resetTarget();
                } else {
                    targetHitVec = updated.hitVec();
                    targetFace = updated.face();
                    aimBlockedSince = 0L;
                }
            }
        }

        long maxBreakMs = (long) (maxBreaktime.getInput() * 1000.0);
        if (targetPos != null
                && System.currentTimeMillis() - targetStartTime > maxBreakMs) {
            skipTarget(targetPos, Math.max(FAILED_TARGET_COOLDOWN_MS, maxBreakMs * 2L));
            resetTarget();
        }

        if (targetPos == null) findBestTarget();

        if (targetPos != null && targetHitVec != null) {
            RotationUtils.aimByPos(targetHitVec, (float) rotateSmoothing.getInput() + 2);
            if (switchedSlot) {
                return;
            }

            float[] targetAngles = RotationUtils.getYawPitchTo(mc.player.getEyePosition(), targetHitVec);
            float yawErr = Math.abs(Mth.wrapDegrees(targetAngles[0] - mc.player.getYRot()));
            float pitchErr = Math.abs(targetAngles[1] - mc.player.getXRot());
            boolean aimed = yawErr < 1.5F && pitchErr < 1.5F;

            if (aimCheck.isToggled()) {
                if (isLookingAt(targetPos)) {
                    aimBlockedSince = 0L;
                    breakBlock(targetPos);
                } else if (aimed) {
                    if (aimBlockedSince == 0L) {
                        aimBlockedSince = System.currentTimeMillis();
                    } else if (System.currentTimeMillis() - aimBlockedSince > AIM_BLOCKED_TIMEOUT_MS) {
                        skipTarget(targetPos, AIM_BLOCKED_COOLDOWN_MS);
                        resetTarget();
                    }
                } else {
                    aimBlockedSince = 0L;
                }
            } else if (isLookingAt(targetPos) || aimed) {
                breakBlock(targetPos);
            }
        }
    }

    private void findBestTarget() {
        long now = System.currentTimeMillis();
        skippedTargets.entrySet().removeIf(entry -> now >= entry.getValue() || !isValidTarget(entry.getKey()));

        List<MithrilNode> nodes = new ArrayList<>();
        BlockPos playerPos = mc.player.blockPosition();

        for (int x = -4; x <= 4; x++) {
            for (int y = -3; y <= 4; y++) {
                for (int z = -4; z <= 4; z++) {
                    BlockPos pos = playerPos.offset(x, y, z);

                    if (isTemporarilySkipped(pos)) continue;

                    if (mc.level.getBlockState(pos).getShape(mc.level, pos).isEmpty())
                        continue;

                    int weight = getWeight(pos);
                    if (weight <= 0) continue;

                    HitCandidate hit = findBestHit(pos);
                    if (hit != null) nodes.add(new MithrilNode(pos, hit.hitVec(), hit.face(), weight));
                }
            }
        }

        MithrilNode best = selectBest(nodes);
        if (best != null) {
            targetPos        = best.pos;
            targetHitVec     = best.hitVec;
            targetFace       = best.face;
            targetStartTime  = System.currentTimeMillis();
            aimBlockedSince  = 0L;
            blockTransitions = 0;
            startPacketSent  = false;
        }
    }

    private MithrilNode selectBest(List<MithrilNode> nodes) {
        if (nodes.isEmpty()) return null;

        if (!smartRotation.isToggled()) {
            return nodes.stream()
                    .sorted(Comparator.comparingInt(MithrilNode::getWeight).reversed()
                            .thenComparingDouble(n -> mc.player.getEyePosition().distanceToSqr(n.hitVec)))
                    .findFirst().orElse(null);
        }

        Vec3 eyes = mc.player.getEyePosition();
        float curYaw = mc.player.getYRot();
        float curPitch = mc.player.getXRot();
        for (MithrilNode n : nodes) {
            float[] angles = RotationUtils.getYawPitchTo(eyes, n.hitVec);
            float yawDiff = Math.abs(Mth.wrapDegrees(angles[0] - curYaw));
            float pitchDiff = Math.abs(angles[1] - curPitch);
            n.angle = (float) Math.hypot(yawDiff, pitchDiff);
        }

        List<MithrilNode> hi = nodes.stream().filter(n -> n.weight >= 100).collect(Collectors.toList());
        List<MithrilNode> lo = nodes.stream().filter(n -> n.weight < 100).collect(Collectors.toList());

        Optional<MithrilNode> hiSmall = hi.stream()
                .filter(n -> n.angle < 90f)
                .min(Comparator.comparingDouble(n -> n.angle));
        if (hiSmall.isPresent()) return hiSmall.get();

        Optional<MithrilNode> hiMin = hi.stream().min(Comparator.comparingDouble(n -> n.angle));
        Optional<MithrilNode> loMin = lo.stream().min(Comparator.comparingDouble(n -> n.angle));

        if (loMin.isPresent() && hiMin.isPresent()
                && loMin.get().angle < hiMin.get().angle)
            return loMin.get();

        return hiMin.orElse(loMin.orElse(null));
    }

    private double getSafeReachSq() {
        double reach = mc.player != null ? mc.player.blockInteractionRange() : 4.5;
        double safeReach = Math.max(1.0, reach - 0.05);
        return safeReach * safeReach;
    }

    private HitCandidate findBestHit(BlockPos pos) {
        if (mc.player == null || mc.level == null) return null;

        Vec3 eyes = mc.player.getEyePosition();
        double reach = mc.player.blockInteractionRange();
        double maxReachSq = getSafeReachSq();
        Vec3 center = Vec3.atCenterOf(pos);

        if (eyes.distanceToSqr(center) > (reach + 1.0) * (reach + 1.0)) {
            return null;
        }

        List<Vec3> aimPoints = new ArrayList<>(4);
        aimPoints.add(center);
        for (Direction dir : Direction.values()) {
            double dot = (eyes.x - center.x) * dir.getStepX()
                    + (eyes.y - center.y) * dir.getStepY()
                    + (eyes.z - center.z) * dir.getStepZ();
            if (dot > 0.5) {
                aimPoints.add(center.add(dir.getStepX() * 0.45, dir.getStepY() * 0.45, dir.getStepZ() * 0.45));
            }
        }

        HitCandidate best = null;
        double bestMargin = -1.0;
        double bestDistSq = Double.MAX_VALUE;

        for (Vec3 aimPoint : aimPoints) {
            BlockHitResult result = mc.level.clip(new ClipContext(
                    eyes, aimPoint,
                    ClipContext.Block.OUTLINE,
                    ClipContext.Fluid.NONE,
                    mc.player));
            if (result == null || result.getType() != HitResult.Type.BLOCK || !result.getBlockPos().equals(pos)) {
                continue;
            }

            Vec3 hitVec = result.getLocation();
            double distSq = eyes.distanceToSqr(hitVec);
            if (distSq > maxReachSq) {
                continue;
            }

            double margin = getFaceMargin(pos, result.getDirection(), hitVec);
            if (margin < MIN_FACE_MARGIN) {
                continue;
            }

            if (margin > bestMargin + 1e-4 || (Math.abs(margin - bestMargin) <= 1e-4 && distSq < bestDistSq)) {
                bestMargin = margin;
                bestDistSq = distSq;
                best = new HitCandidate(hitVec, result.getDirection());
            }
        }

        return best;
    }

    private double getFaceMargin(BlockPos pos, Direction face, Vec3 hitVec) {
        double rx = hitVec.x - pos.getX();
        double ry = hitVec.y - pos.getY();
        double rz = hitVec.z - pos.getZ();
        return switch (face.getAxis()) {
            case X -> Math.min(Math.min(ry, 1.0 - ry), Math.min(rz, 1.0 - rz));
            case Y -> Math.min(Math.min(rx, 1.0 - rx), Math.min(rz, 1.0 - rz));
            case Z -> Math.min(Math.min(rx, 1.0 - rx), Math.min(ry, 1.0 - ry));
        };
    }

    private boolean canClipTarget(BlockPos pos, Vec3 hitVec) {
        if (mc.player == null || mc.level == null || pos == null || hitVec == null) return false;
        Vec3 eyes = mc.player.getEyePosition();
        if (eyes.distanceToSqr(hitVec) > getSafeReachSq()) return false;
        Vec3 rayDir = hitVec.subtract(eyes);
        double len = rayDir.length();
        if (len < 1e-6) return true;
        Vec3 end = hitVec.add(rayDir.scale(0.05 / len));
        BlockHitResult result = mc.level.clip(new ClipContext(
                eyes, end,
                ClipContext.Block.OUTLINE,
                ClipContext.Fluid.NONE,
                mc.player));
        return result != null && result.getType() == HitResult.Type.BLOCK && result.getBlockPos().equals(pos);
    }

    private int getWeight(BlockPos pos) {
        String name = mc.level.getBlockState(pos).getBlock().getDescriptionId();
        int mode = (int) prioritize.getValue();
//        int mode = ModuleManager.commissionMacro.isEnabled() ? 0 : (int) prioritize.getValue();

        if (name.contains("gray_wool") || name.contains("cyan_terracotta"))
            return (mode == 0) ? 100 : 10;
        if (name.contains("prismarine") || name.contains("dark_prismarine"))
            return (mode == 1) ? 100 : 10;
        if (name.contains("light_blue_wool"))
            return (mode == 2) ? 100 : 10;
        if (name.contains("polished_diorite"))
//            return (ModuleManager.commissionMacro.isEnabled() || titanium.isToggled()) ? 100 : 0;
            return (titanium.isToggled()) ? 100 : 0;
        return 0;
    }

    private boolean isLookingAt(BlockPos pos) {
        return mc.hitResult instanceof BlockHitResult bhr && bhr.getBlockPos().equals(pos);
    }

    private boolean isValidTarget(BlockPos pos) {
        return !mc.level.getBlockState(pos).getShape(mc.level, pos).isEmpty() && getWeight(pos) > 0;
    }

    private void skipTarget(BlockPos pos, long durationMs) {
        if (pos == null) return;
        skippedTargets.put(pos.immutable(), System.currentTimeMillis() + durationMs);
    }

    private boolean isTemporarilySkipped(BlockPos pos) {
        Long until = skippedTargets.get(pos);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until || !isValidTarget(pos)) {
            skippedTargets.remove(pos);
            return false;
        }
        return true;
    }

    private void breakBlock(BlockPos pos) {
        Block currentBlock = mc.level.getBlockState(pos).getBlock();

        if (lastTarget != null && lastTarget != currentBlock) {
            sendAction(ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, pos);
            lastTarget      = currentBlock;
            startPacketSent = false;
            if (blockTransitions < 2) {
                targetStartTime = System.currentTimeMillis();
                blockTransitions++;
            }
            return;
        }

        if (!startPacketSent) {
            sendAction(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, pos);
            startPacketSent = true;
        }

        lastTarget = currentBlock;
        mc.player.swing(InteractionHand.MAIN_HAND, mc.player.getItemInHand(InteractionHand.MAIN_HAND).getAttackAnimation(), true);
    }

    private Direction getActionDirection(BlockPos pos) {
        if (mc.hitResult instanceof BlockHitResult bhr && bhr.getBlockPos().equals(pos)) {
            return bhr.getDirection();
        }
        if (targetFace != null) {
            return targetFace;
        }
        return BlockUtils.getDirection(pos);
    }

    private void sendAction(ServerboundPlayerActionPacket.Action action, BlockPos pos) {
        mc.player.connection.send(
                new ServerboundPlayerActionPacket(action, pos, getActionDirection(pos)));
    }

    private void resetTarget() {
        if (targetPos != null && startPacketSent) {
            sendAction(ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, targetPos);
        }
        targetPos        = null;
        targetHitVec     = null;
        targetFace       = null;
        targetStartTime  = 0;
        aimBlockedSince  = 0L;
        blockTransitions = 0;
        lastTarget       = null;
        startPacketSent  = false;
    }

    private record HitCandidate(Vec3 hitVec, Direction face) {}

    private static class MithrilNode {
        final BlockPos pos;
        final Vec3 hitVec;
        final Direction face;
        final int      weight;
        float angle = 0f;

        MithrilNode(BlockPos pos, Vec3 hitVec, Direction face, int weight) {
            this.pos    = pos;
            this.hitVec = hitVec;
            this.face   = face;
            this.weight = weight;
        }
        int getWeight() { return weight; }
    }
}
