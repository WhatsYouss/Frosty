package xyz.whatsyouss.frosty.modules.impl.combat;

import com.mojang.blaze3d.platform.InputConstants;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.item.component.PiercingWeapon;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;
import xyz.whatsyouss.frosty.events.impl.MouseButtonEvent;
import xyz.whatsyouss.frosty.events.impl.PreUpdateEvent;
import xyz.whatsyouss.frosty.modules.Module;
import xyz.whatsyouss.frosty.modules.impl.other.AntiBot;
import xyz.whatsyouss.frosty.settings.impl.ButtonSetting;
import xyz.whatsyouss.frosty.settings.impl.SliderSetting;
import xyz.whatsyouss.frosty.utility.EntityUtils;
import xyz.whatsyouss.frosty.utility.KeyAction;
import xyz.whatsyouss.frosty.utility.MathUtils;
import xyz.whatsyouss.frosty.utility.RotationUtils;
import xyz.whatsyouss.frosty.utility.Rotations;
import xyz.whatsyouss.frosty.utility.Utils;

public class KillAura extends Module {

    private ButtonSetting player, requirePress;
    private SliderSetting aps, attackRange, swingRange, rotateSpeed;

    private boolean lcing;
    private boolean attackedThisTick;
    private int attackCooldown = 0;
    private Entity currentTarget = null;

    public KillAura() {
        super("KillAura", "杀戮光环", category.Combat);

        this.registerSetting(aps = new SliderSetting("APS", 14, 1, 20, 1, "每秒攻击"));
        this.registerSetting(swingRange = new SliderSetting("Swing range", 4.5, 3, 7, 0.1, "挥动距离"));
        this.registerSetting(attackRange = new SliderSetting("Attack range", 3.0, 3, 5, 0.1, "攻击距离"));
        this.registerSetting(rotateSpeed = new SliderSetting("Rotate speed", 60, 15, 180, 5, "转向速度"));
        this.registerSetting(player = new ButtonSetting("Player", "玩家", false));
        this.registerSetting(requirePress = new ButtonSetting("Require press", "按住攻击", false));
    }

    @Override
    public void onEnable() {
        attackCooldown = 0;
        currentTarget = null;
        lcing = false;
        attackedThisTick = false;
    }

    @Override
    public void onDisable() {
        clearTarget();
        lcing = false;
        attackedThisTick = false;
    }

    @EventHandler
    public void onMouseButton(MouseButtonEvent event) {
        if (event.button == InputConstants.MOUSE_BUTTON_LEFT) {
            if (event.action == KeyAction.Press) {
                lcing = true;
            } else if (event.action == KeyAction.Release) {
                lcing = false;
            }
            if (shouldSuppressVanillaAttack() && event.action == KeyAction.Press) {
                event.cancel();
            }
        }
    }

    @EventHandler
    public void onPreUpdate(PreUpdateEvent event) {
        attackedThisTick = false;

        if (!Utils.nullCheck()) {
            clearTarget();
            return;
        }

        if (attackCooldown > 0) {
            attackCooldown--;
        }

        if (mc.gui.screen() != null || mc.gui.overlay() != null || mc.player.isSpectator()) {
            clearTarget();
            return;
        }

        Entity closestEntity = findClosestTarget();

        if (closestEntity == null || !isValidTarget(closestEntity)) {
            clearTarget();
            return;
        }

        currentTarget = closestEntity;

        if (requirePress.isToggled() && !lcing) {
            Rotations.cancelRotate(this);
            return;
        }

        float[] targetAngles = RotationUtils.getYawPitchTo(mc.player.getEyePosition(), getAimPoint(currentTarget));
        float baseYaw = Rotations.rotating
                ? Rotations.serverYaw
                : (Rotations.hasRecordedServerRotation(mc.player.getId()) ? Rotations.lastServerYaw : mc.player.getYRot());
        float basePitch = Rotations.rotating
                ? Rotations.serverPitch
                : (Rotations.hasRecordedServerRotation(mc.player.getId()) ? Rotations.lastServerPitch : mc.player.getXRot());
        float maxStep = (float) rotateSpeed.getInput();

        float yawStep = Mth.clamp(Mth.wrapDegrees(targetAngles[0] - baseYaw), -maxStep, maxStep);
        float pitchStep = Mth.clamp(targetAngles[1] - basePitch, -maxStep, maxStep);
        float nextYaw = baseYaw + yawStep;
        float nextPitch = Mth.clamp(basePitch + pitchStep, -90.0F, 90.0F);

        Rotations.setRotate(this, nextYaw, nextPitch, 10, 0);
    }

    public boolean shouldSuppressVanillaAttack() {
        if (!isEnabled() || !Utils.nullCheck()) return false;
        if (mc.gui.screen() != null || mc.gui.overlay() != null || mc.player.isSpectator()) return false;
        if (requirePress.isToggled() && !lcing) return false;
        if (currentTarget == null || !isValidTarget(currentTarget)) return false;
        Vec3 eyePos = mc.player.getEyePosition();
        return eyePos.distanceTo(closestPointOnBox(eyePos, currentTarget.getBoundingBox())) <= attackRange.getInput();
    }

    public void markAttackedThisTick() {
        attackedThisTick = true;
    }

    public void onHandleKeybinds() {
        if (attackedThisTick || !Utils.nullCheck()) {
            return;
        }
        handleAttack();
    }

    private void clearTarget() {
        currentTarget = null;
        Rotations.cancelRotate(this);
    }

    private Entity findClosestTarget() {
        Entity closestEntity = null;
        double closestDistance = Double.MAX_VALUE;
        Vec3 eyePos = mc.player.getEyePosition();

        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!isValidTarget(entity)) continue;

            double distance = eyePos.distanceTo(closestPointOnBox(eyePos, entity.getBoundingBox()));
            if (distance <= swingRange.getInput() && distance < closestDistance) {
                closestDistance = distance;
                closestEntity = entity;
            }
        }

        return closestEntity;
    }

    private Vec3 getAimPoint(Entity target) {
        AABB box = target.getBoundingBox();
        double padX = Math.min(0.12, box.getXsize() * 0.25);
        double padY = Math.min(0.15, box.getYsize() * 0.2);
        double padZ = Math.min(0.12, box.getZsize() * 0.25);
        AABB inner = new AABB(
                box.minX + padX, box.minY + padY, box.minZ + padZ,
                box.maxX - padX, box.maxY - padY, box.maxZ - padZ
        );
        return closestPointOnBox(mc.player.getEyePosition(), inner);
    }

    private static Vec3 closestPointOnBox(Vec3 point, AABB box) {
        return new Vec3(
                Mth.clamp(point.x, box.minX, box.maxX),
                Mth.clamp(point.y, box.minY, box.maxY),
                Mth.clamp(point.z, box.minZ, box.maxZ)
        );
    }

    private boolean isValidTarget(Entity entity) {
        if (entity == null || entity == mc.player) return false;
        if (entity instanceof EntityUtils) return false;
        if (!entity.isAlive() || entity.isRemoved()) return false;
        if (entity instanceof LivingEntity living && (living.isDeadOrDying() || living.getHealth() <= 0.0F)) return false;
        if (!entity.isAttackable() || !entity.isPickable() || entity.skipAttackInteraction(mc.player)) return false;
        if (entity.getBoundingBox().getSize() <= 0.0) return false;
        if (entity instanceof Mob) return true;
        if (player.isToggled() && entity instanceof Player p && !AntiBot.isBot(p)) return true;
        return false;
    }

    private void handleAttack() {
        if (currentTarget == null || !isValidTarget(currentTarget)) return;
        if (mc.gui.screen() != null || mc.gui.overlay() != null || mc.gameMode == null || mc.gameMode.isSpectator() || mc.gameMode.isDestroying()) return;
        if (mc.player.isHandsBusy() || mc.player.isUsingItem()) return;
        if (requirePress.isToggled() && !lcing) return;
        if (attackCooldown > 0) return;

        ItemStack mainHand = mc.player.getItemInHand(InteractionHand.MAIN_HAND);
        if (!mainHand.isItemEnabled(mc.level.enabledFeatures()) || mc.player.cannotAttackWithItem(mainHand, 0)) {
            return;
        }

        double maxReach = attackRange.getInput();
        float[] serverRotations = Rotations.hasRecordedServerRotation(mc.player.getId())
                ? new float[]{Rotations.lastServerYaw, Rotations.lastServerPitch}
                : new float[]{mc.player.getYRot(), mc.player.getXRot()};

        EntityHitResult hit = RotationUtils.raycastEntity(currentTarget, maxReach, serverRotations);
        if (hit == null) return;

        Vec3 eyePos = mc.player.getEyePosition();
        Vec3 hitPos = hit.getLocation();
        if (eyePos.distanceTo(hitPos) > maxReach) return;

        AttackRange itemAttackRange = mainHand.get(DataComponents.ATTACK_RANGE);
        if (itemAttackRange != null && !itemAttackRange.isInRange(mc.player, hitPos)) {
            return;
        }

        PiercingWeapon piercingWeapon = mainHand.get(DataComponents.PIERCING_WEAPON);
        if (piercingWeapon != null) {
            mc.gameMode.piercingAttack(mainHand.getAttackAnimation(), piercingWeapon);
        } else {
            mc.gameMode.attack(mc.player, currentTarget);
            mc.player.swing(InteractionHand.MAIN_HAND, mainHand.getAttackAnimation(), false);
            mc.player.connection.send(ServerboundPunchPacket.INSTANCE);
        }

        attackedThisTick = true;
        attackCooldown = computeAttackCooldownTicks();
    }

    private int computeAttackCooldownTicks() {
        double targetAps = Mth.clamp(aps.getInput(), 1.0, 20.0);
        if (targetAps >= 20.0) {
            return 1;
        }
        double meanTicks = 20.0 / targetAps;
        double jitteredTicks = meanTicks * MathUtils.randomizeDouble(0.75, 1.25);
        int floor = (int) Math.floor(jitteredTicks);
        double fraction = jitteredTicks - floor;
        int ticks = floor + (MathUtils.rand.nextDouble() < fraction ? 1 : 0);
        return Math.max(1, ticks);
    }

    public Entity getCurrentTarget() {
        return currentTarget;
    }

    public void setCurrentTarget(Entity target) {
        this.currentTarget = target;
    }

    public Mob getCurrentTargetAsMob() {
        return currentTarget instanceof Mob m ? m : null;
    }
}
