package dev.EfraGroup.wolfmod.client.ghost;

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
        // BoatLabs RecordingRenderer verbatim: one LINE_STRIP vertex per node,
        // normal = (pos - prevPos) with NO normalization, depth test untouched.
        // Every deviation from this (culling mid-strip, breaks, normalized
        // normals, per-segment pairs) reintroduces the shimmer/glitch.
        VertexConsumer consumer = consumers.getBuffer(RenderLayer.getLineStrip());
        if (consumer == null) {
            return;
        }
        // NOTE: do NOT push/translate here. WorldRenderEvents.AFTER_ENTITIES
        // already hands us a matrix stack translated to camera-space (the
        // "camera-relative" transform at line -cameraPos). Translating again
        // double-applies the offset and the line swims whenever the camera
        // moves. BoatLabs pushes/translates because it renders from a raw
        // context; inside AFTER_ENTITIES the stack is pre-translated, so we
        // emit vertices in camera-relative space via the peek Entry only.
        float prevX = 0.0f, prevY = 0.0f, prevZ = 0.0f;
        boolean first = true;
        // Read once per frame: GhostConfig.get() is synchronized and the loop
        // runs over up to 2000 vertices at 60+ fps.
        int lineColor = GhostConfig.get().lineColor;
        for (int i = 0; i < line.pointCount(); i++) {
            Vec3d point = line.pointAt(i);
            if (point == null) {
                continue;
            }
            float px = (float) (point.x - cameraPos.x);
            float py = (float) (point.y - cameraPos.y);
            float pz = (float) (point.z - cameraPos.z);
            if (first) {
                // Seed prev with the first point so vertex 0's normal is the
                // first segment direction, not the camera-relative position
                // (a garbage normal of magnitude up to thousands).
                prevX = px;
                prevY = py;
                prevZ = pz;
                first = false;
            }
            // .vertex(MatrixStack.Entry, ...) — NOT getPositionMatrix(). The
            // Entry overload applies BOTH position and normal matrices; passing
            // only the position matrix transformed the normal wrongly whenever
            // the camera rotated, which is exactly the "line shifts when I move
            // the camera" bug.
            consumer.vertex(matrices.peek(), px, py, pz)
                    .color(lineColor)
                    .normal(px - prevX, py - prevY, pz - prevZ);
            prevX = px;
            prevY = py;
            prevZ = pz;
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