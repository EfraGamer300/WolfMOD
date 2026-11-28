package dev.EfraGroup.wolfmod.client.ghost;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.EfraGroup.wolfmod.client.GhostConfig;
import dev.EfraGroup.wolfmod.client.ServerInfoManager;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.Vec3d;

/**
 * Draws the personal best trajectory as a line on the ground.
 *
 * <p>Complements {@link GhostRenderer}: the boat and rider show where the lap was at this
 * instant, this shows the whole path taken. Rendered with {@link RenderLayer#getLines()} so it
 * reads as a thin trail rather than a solid tube.
 *
 * <p>Drawn in world space relative to the camera, and skipped when the lap would fall behind
 * the live run so the finished portion does not clutter the track.
 */
public final class GhostLineRenderer {

    /**
     * Distance from the camera beyond which points are skipped. Keeps vertex count sane on
     * long laps and stops the trail of the previous run sitting across half the world.
     */
    private static final double MAX_RENDER_DISTANCE_SQUARED = 96.0 * 96.0;

    private GhostLineRenderer() {
    }

    public static void render(MatrixStack matrices, VertexConsumerProvider consumers, Camera camera) {
        if (!ServerInfoManager.isOnWolfNetwork()) return;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null || client.player == null || matrices == null
                || consumers == null || camera == null) {
            return;
        }
        if (!GhostManagerClient.isLineVisible()) {
            return;
        }

        GhostLine line = GhostManagerClient.currentLine();
        if (line == null || line.pointCount() < 2) {
            return;
        }

        Vec3d cameraPos = camera.getPos();
        matrices.push();
        matrices.translate(-cameraPos.x, -cameraPos.y, -cameraPos.z);

        // Depth test off: the trail is a guide that has to stay readable even when the boat
        // drove through ice, water or terrain. It is drawn on top rather than occluded,
        // which matches how the server-side heart particles already read.
        RenderSystem.disableDepthTest();
        try {
            VertexConsumer consumer = consumers.getBuffer(RenderLayer.getLines());
            if (consumer == null) {
                return;
            }
            Vec3d previous = null;
            for (int i = 0; i < line.pointCount(); i++) {
                Vec3d point = line.pointAt(i);
                if (point == null) {
                    continue;
                }
                // Cull points that are too far from the camera, as documented, instead of
                // (incorrectly) treating the inter-point distance as a camera distance.
                if (cameraPos.squaredDistanceTo(point) > MAX_RENDER_DISTANCE_SQUARED) {
                    previous = null;
                    continue;
                }
                if (previous != null && previous.squaredDistanceTo(point) > MAX_RENDER_DISTANCE_SQUARED) {
                    // Break the strip instead of bridging across the gap, but keep this point
                    // as the start of the next strip instead of dropping it.
                    previous = point;
                    continue;
                }
                if (previous != null) {
                    Vec3d prevNormal = cameraPos.subtract(previous);
                    double prevLen = prevNormal.length();
                    if (prevLen <= 0.0) prevNormal = new Vec3d(0.0, 1.0, 0.0);
                    else prevNormal = prevNormal.multiply(1.0 / prevLen);
                    Vec3d pointNormal = cameraPos.subtract(point);
                    double pointLen = pointNormal.length();
                    if (pointLen <= 0.0) pointNormal = new Vec3d(0.0, 1.0, 0.0);
                    else pointNormal = pointNormal.multiply(1.0 / pointLen);
                    consumer.vertex(matrices.peek().getPositionMatrix(),
                                    (float) previous.x, (float) previous.y, (float) previous.z)
                            .color(GhostConfig.get().lineColor)
                            .normal((float) prevNormal.x, (float) prevNormal.y, (float) prevNormal.z);
                    consumer.vertex(matrices.peek().getPositionMatrix(),
                                    (float) point.x, (float) point.y, (float) point.z)
                            .color(GhostConfig.get().lineColor)
                            .normal((float) pointNormal.x, (float) pointNormal.y, (float) pointNormal.z);
                }
                previous = point;
            }
        } finally {
            // Restore whatever the rest of the frame expects.
            RenderSystem.enableDepthTest();
            matrices.pop();
        }
    }

    /**
     * Position-only view of a recorded lap, used for drawing the trail.
     *
     * <p>Deliberately decoupled from {@link GhostData} so the renderer does not depend on
     * timing arrays it never reads.
     */
    public record GhostLine(Vec3d[] points, int color) {

        public int pointCount() {
            return points == null ? 0 : points.length;
        }

        public Vec3d pointAt(int index) {
            return points == null || index < 0 || index >= points.length ? null : points[index];
        }

        /** Builds a line from a ghost payload's position arrays, applying {@code heightOffset}. */
        public static GhostLine from(float[] xs, float[] ys, float[] zs, int color, double heightOffset) {
            if (xs == null || ys == null || zs == null) {
                return null;
            }
            int count = Math.min(xs.length, Math.min(ys.length, zs.length));
            if (count < 2) {
                return null;
            }
            Vec3d[] points = new Vec3d[count];
            for (int i = 0; i < count; i++) {
                points[i] = new Vec3d(xs[i], ys[i] + heightOffset, zs[i]);
            }
            return new GhostLine(points, color);
        }
    }
}