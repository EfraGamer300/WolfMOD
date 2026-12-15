package dev.EfraGroup.wolfmod.client.ghost;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityDimensions;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.vehicle.BoatEntity;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

public final class GhostBoat extends BoatEntity {
    private final GhostBoatType boatType;

    public GhostBoat(World world) {
        this(world, GhostBoatType.fromId(
                dev.EfraGroup.wolfmod.client.GhostConfig.get().ghostBoatType));
    }

    public GhostBoat(World world, GhostBoatType boatType) {
        // Resolve null BEFORE super(...): the old code dereferenced boatType
        // in the super call, so the null fallback below could never run.
        super((boatType != null ? boatType : GhostBoatType.OAK).entityType, world,
                () -> (boatType != null ? boatType : GhostBoatType.OAK).item.asItem());
        this.boatType = boatType != null ? boatType : GhostBoatType.OAK;
        // Ghost is purely visual: ignore blocks too (noClip skips the whole
        // collision adjustment, so it never snags on terrain it replays over).
        this.noClip = true;
    }

    public GhostBoatType getBoatType() {
        return boatType;
    }

    @Override
    public boolean isPaddleMoving(int paddle) {
        // BoatLabs: remos sempre animados, mesmo sem passageiro.
        return true;
    }

    @Override
    public float lerpPaddlePhase(int paddle, float tickProgress) {
        // Vanilla AbstractBoatEntity.lerpPaddlePhase interpolates the
        // paddlePhases[] fields that its own tick() advanced from the tracked
        // LEFT/RIGHT_PADDLE_MOVING flags. We mark a ghost via
        // setPaddlesMoving(true,true) every tick, so the vanilla phase is
        // already correct — delegating to super (instead of a world-time
        // formula) is what BoatLabs effectively gets. The previous
        // world-time override made both oars sweep in lockstep at a fixed
        // rate regardless of speed ("slides forward without rowing").
        return super.lerpPaddlePhase(paddle, tickProgress);
    }

    @Override
    public ActionResult interact(PlayerEntity player, Hand hand) {
        return ActionResult.PASS;
    }

    /**
     * O ghost nunca colide: nao empurra nem e empurrado, nem bloqueia o jogador.
     * Era configuravel, mas o modo solido so atrapalhava (dava para travar em cima
     * do barco fantasma).
     */
    @Override
    public boolean isPushable() {
        return false;
    }

    @Override
    public boolean collidesWith(Entity entity) {
        return false;
    }

    /** Full no-collision: the player also passes through the ghost (the
     *  vanilla entity-collision pass asks isCollidable(), not collidesWith()). */
    @Override
    public boolean isCollidable() {
        return false;
    }

    /**
     * BoatLabs parity: the boat's OWN tick drives the paddle animation from the
     * tracked LEFT/RIGHT_PADDLE_MOVING flags (setPaddlesMoving). Because we
     * force the position externally and never give the rider real input, the
     * vanilla tick sees a stationary boat and would idle the paddles — so we
     * re-assert "rowing" here every tick, letting updatePaddles() sweep them.
     */
    @Override
    public void tick() {
        super.tick();
        if (!getPassengerList().isEmpty()) {
            setPaddlesMoving(true, true);
        }
    }

    public void syncPassenger(Entity passenger) {
        EntityDimensions dimensions = passenger.getDimensions(passenger.getPose());
        Vec3d attachment = getPassengerAttachmentPos(passenger, dimensions, 1.0f);
        double passengerX = getX() + attachment.x;
        double passengerY = getY() + attachment.y;
        double passengerZ = getZ() + attachment.z;

        // BoatLabs parity: plain setPosition only. Copying into prev/lastRender
        // here froze the render interpolation at the same spot every frame,
        // which is what made the rider teleport between points.
        passenger.setPosition(passengerX, passengerY, passengerZ);
        passenger.setBodyYaw(getYaw());
        passenger.setHeadYaw(getYaw());
        passenger.setYaw(MathHelper.wrapDegrees(getYaw()));
    }
}
