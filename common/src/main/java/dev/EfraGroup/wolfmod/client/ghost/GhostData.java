package dev.EfraGroup.wolfmod.client.ghost;

public record GhostData(
        String trackId,
        long lapTimeMs,
        int sampleIntervalTicks,
        int frameCount,
        int[] ticks,
        float[] xs,
        float[] ys,
        float[] zs,
        float[] yaws,
        float[] pitches
) {
    /**
     * Fail fast on malformed trajectories: every array must exist and cover
     * frameCount. Playback indexes all arrays by frameIndex without checks,
     * so a payload/cache whose arrays are shorter than frameCount would
     * crash the client tick instead of degrading to "no ghost".
     */
    public GhostData {
        if (frameCount < 0
                || ticks == null || xs == null || ys == null || zs == null
                || yaws == null || pitches == null
                || ticks.length < frameCount || xs.length < frameCount
                || ys.length < frameCount || zs.length < frameCount
                || yaws.length < frameCount || pitches.length < frameCount) {
            throw new IllegalArgumentException(
                    "GhostData malformed: frameCount=" + frameCount
                            + " arrays="
                            + (ticks == null ? "null" : ticks.length) + "/"
                            + (xs == null ? "null" : xs.length) + "/"
                            + (ys == null ? "null" : ys.length) + "/"
                            + (zs == null ? "null" : zs.length) + "/"
                            + (yaws == null ? "null" : yaws.length) + "/"
                            + (pitches == null ? "null" : pitches.length));
        }
    }
}
