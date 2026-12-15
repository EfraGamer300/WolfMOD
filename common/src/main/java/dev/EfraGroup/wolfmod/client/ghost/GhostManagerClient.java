package dev.EfraGroup.wolfmod.client.ghost;

import dev.EfraGroup.wolfmod.client.GhostConfig;
import dev.EfraGroup.wolfmod.client.ServerInfoManager;
import dev.EfraGroup.wolfmod.network.GhostDataPayload;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;

/**
 * Holds the personal best the mod is currently replaying and mirrors it to a local cache.
 *
 * <p>Local-first: the server sends a lap once and it is written to disk, so later visits to
 * the same track replay instantly with no download. The server remains authoritative — it
 * overwrites the entry whenever it has something newer, and {@link #loadCached(String)}
 * is only consulted when the player starts a run and no fresh copy has arrived yet.
 */
public final class GhostManagerClient {

    /** Cap on frames uploaded per lap, mirroring the server payload cap. */
    private static final int MAX_FRAMES = 2000;

    private static final GhostPlayback PLAYBACK = new GhostPlayback();
    private static volatile boolean enabled = true;

    private static GhostBoat boatEntity;
    private static ClientWorld boatWorld;
    private static GhostPlayer riderEntity;
    private static ClientWorld riderWorld;

    /** Track id of the lap currently held, used to key the local cache. */
    private static volatile String currentTrackId;

    /** Personal best lap time per track, in milliseconds, for local comparison on finish. */
    private static final Map<String, Long> LOCAL_BEST_MILLIS = Collections.synchronizedMap(new LinkedHashMap<>());

    /** Lap just driven on this track, uploaded to the server once the run completes. */
    private static final List<LocalFrame> pendingUpload = Collections.synchronizedList(new ArrayList<>());

    private static volatile String pendingUploadTrackId;

    private GhostManagerClient() {
    }

    /** A single recorded position of the player's boat, in the client's own clock. */
    public record LocalFrame(int tick, float x, float y, float z, float yaw) {
    }

    /**
     * One node of the in-progress lap recording, BoatLabs-style: pose plus the
     * {@code millisSinceLast} delta from the previous node (0 for the first).
     * Captured every client tick with a real monotonic delta, so playback and
     * upload reconstruct true timing even when frame rate or tick rate wobble.
     */
    public record RecordingNode(float x, float y, float z, float yaw, int millisSinceLast) {
    }

    /** Hard cap on nodes kept per lap before the final downsample (BoatLabs MAX_CAPACITY analogue). */
    private static final int MAX_RECORDING_NODES = 20000;
    private static volatile long lastNodeNanos;
    /** Lap-clock timestamp of the first node (diagnostics; deltas are what matter). */
    private static volatile long recordingStartNanos;
    /** Sub-ms remainder carried into the next node's delta (anti-drift). */
    private static volatile long nodeCarryNanos;
    private static final List<RecordingNode> recordingNodes = Collections.synchronizedList(new ArrayList<>());

/**
     * Position-only view of the current ghost, rebuilt when the ghost changes.
     *
     * <p>Cached because it is read every frame while rendering; rebuilding it each frame would
     * allocate an array per frame for no reason.
     */
private static volatile GhostLineRenderer.GhostLine currentLine;
/** World the current line was built in; the trail must not leak across dimensions. */
private static volatile ClientWorld currentLineWorld;

    /** Height above the recorded boat position for the PB ground line.
     *  1 block up keeps the trail readable over ice/water/terrain. */
    private static final double LINE_HEIGHT_OFFSET = 1.0;

    public static void loadGhost(GhostDataPayload payload) {
        if (!ServerInfoManager.isOnWolfNetwork()) return;
        GhostData data = new GhostData(
                payload.trackId(),
                payload.lapTimeMs(),
                payload.sampleIntervalTicks(),
                payload.frameCount(),
                payload.ticks(),
                payload.xs(),
                payload.ys(),
                payload.zs(),
                payload.yaws(),
                payload.pitches()
        );
        apply(data);
    }

    private static void apply(GhostData data) {
        PLAYBACK.setGhostData(data);
        currentTrackId = data.trackId();
        currentLine = GhostLineRenderer.GhostLine.from(
                data.xs(), data.ys(), data.zs(),
                GhostConfig.get().lineColor, LINE_HEIGHT_OFFSET);
        currentLineWorld = MinecraftClient.getInstance().world;
        if (data.trackId() != null && data.lapTimeMs() > 0L) {
            LOCAL_BEST_MILLIS.put(data.trackId(), data.lapTimeMs());
        }
        // Write-through: the server copy is cached locally so the next visit needs no download.
        LocalGhostStore.save(data.trackId(), data);
        if (enabled) {
            startPlayback();
        }
    }

    /**
     * Promotes the just-driven lap to the live PB (ghost + line + best time)
     * immediately when it beats the cached best, so the NEXT lap in a loop
     * already chases the new ghost. Previously the new lap only became the
     * ghost after leaving and re-entering the track (server reload / cache).
     * Called from WolfTimingClient when a lap beats the cached best; the
     * frames are the same list that gets uploaded to the server.
     */
    public static void promoteLocalLap(String trackId, long lapMillis, java.util.List<LocalFrame> frames) {
        if (trackId == null || frames == null || frames.size() < 2 || lapMillis <= 0L) {
            return;
        }
        int n = frames.size();
        int[] ticks = new int[n];
        float[] xs = new float[n];
        float[] ys = new float[n];
        float[] zs = new float[n];
        float[] yaws = new float[n];
        float[] pitches = new float[n];
        for (int i = 0; i < n; i++) {
            LocalFrame f = frames.get(i);
            ticks[i] = f.tick();
            xs[i] = f.x();
            ys[i] = f.y();
            zs[i] = f.z();
            yaws[i] = f.yaw();
            pitches[i] = 0.0f;
        }
        GhostData data = new GhostData(trackId, lapMillis, 2, n, ticks, xs, ys, zs, yaws, pitches);
        // Only replace the live PB if this lap is genuinely better (or same track fresh).
        Long prev = LOCAL_BEST_MILLIS.get(trackId);
        if (prev != null && prev > 0L && lapMillis >= prev && trackId.equals(currentTrackId)) {
            return;
        }
        apply(data);
    }

    /**
     * Replays the locally cached lap for {@code trackId} without contacting the server.
     * Returns false when nothing is cached, so the caller can wait for the server copy.
     */
    public static boolean loadCached(String trackId) {
        if (!ServerInfoManager.isOnWolfNetwork()) return false;
        GhostData cached = LocalGhostStore.load(trackId);
        if (cached == null) {
            return false;
        }
        PLAYBACK.setGhostData(cached);
        currentTrackId = trackId;
        currentLine = GhostLineRenderer.GhostLine.from(
                cached.xs(), cached.ys(), cached.zs(),
                GhostConfig.get().lineColor, LINE_HEIGHT_OFFSET);
        currentLineWorld = MinecraftClient.getInstance().world;
        if (cached.lapTimeMs() > 0L) {
            LOCAL_BEST_MILLIS.put(trackId, cached.lapTimeMs());
        }
        if (enabled) {
            // Route through startPlayback() so the effective offset
            // (auto+manual+trim) is applied — calling PLAYBACK.start()
            // directly replayed the cached ghost with the previous track's
            // leftover offset until the next START crossing.
            startPlayback();
        }
        return true;
    }

    /** Cached personal best lap time for {@code trackId} in millis, or 0 when unknown. */
    public static long cachedBestMillis(String trackId) {
        Long value = trackId == null ? null : LOCAL_BEST_MILLIS.get(trackId);
        return value == null ? 0L : value;
    }

    /**
     * Position-only view of the current ghost, for the ground trail. Scoped
     * to the world it was loaded in (same boatWorld/riderWorld guards the
     * entities have): after a dimension hop the previous track's trail must
     * not draw at old coordinates in the new world.
     */
    public static GhostLineRenderer.GhostLine currentLine() {
        if (currentLine == null) return null;
        ClientWorld world = MinecraftClient.getInstance().world;
        if (world == null) return null;
        if (currentLineWorld != null && currentLineWorld != world) {
            currentLine = null;
            currentLineWorld = null;
            return null;
        }
        return currentLine;
    }

    /**
     * Whether the ground trail is shown: the single line flag AND the ghost
     * toggle. There used to be two flags (renderLine for commands/keybind,
     * renderPersonalBestLine for YACL) ANDed together, so surfaces disagreed:
     * the toggle could report "ativada" while the YACL flag kept it hidden.
     * Now renderPersonalBestLine is the one flag; renderLine is kept in sync
     * as a mirror for any legacy readers.
     */
    public static boolean isLineVisible() {
        if (!enabled) return false;
        return GhostConfig.get().renderPersonalBestLine;
    }

    /** Flips the ground trail (single flag) and persists. Returns EFFECTIVE visibility. */
    public static boolean toggleLine() {
        GhostConfig config = GhostConfig.get();
        config.renderPersonalBestLine = !config.renderPersonalBestLine;
        config.renderLine = config.renderPersonalBestLine;
        config.save();
        return isLineVisible();
    }

    /** Begins capturing the current lap for later upload to the server. */
    public static void beginRecording(String trackId) {
        if (trackId == null || trackId.isBlank()) return;
        pendingUploadTrackId = trackId;
        pendingUpload.clear();
        recordingNodes.clear();
        lastNodeNanos = 0L;
        recordingStartNanos = 0L;
        nodeCarryNanos = 0L;
    }

    /**
     * Appends one node of the in-progress lap, BoatLabs-style: the pose plus the
     * real elapsed milliseconds since the previous node. Called every client
     * tick while the timer runs; bounded by {@link #MAX_RECORDING_NODES}.
     *
     * <p>The delta is taken from the pause-aware lap clock
     * ({@code Timer.getElapsedNanos()}) rather than wall-clock nanoTime, and
     * carried with sub-ms precision: the per-node value stays an integer ms
     * for the RecordingNode shape, but the fractional remainder is kept in
     * {@code nodeCarryNanos} and folded into the NEXT node so the cumulative
     * stamp can't drift (the old floor-per-node lost up to ~1s per 60s lap),
     * and pausing mid-lap no longer injects the pause duration into the
     * recording (the old wall delta did).
     */
    public static void recordNode(float x, float y, float z, float yaw) {
        if (pendingUploadTrackId == null) return;
        if (recordingNodes.size() >= MAX_RECORDING_NODES) return;
        long now = dev.EfraGroup.wolfmod.client.TimeTrial.Timer.getElapsedNanos();
        if (recordingNodes.isEmpty()) {
            recordingStartNanos = now;
            nodeCarryNanos = 0L;
            lastNodeNanos = now;
            recordingNodes.add(new RecordingNode(x, y, z, yaw, 0));
            return;
        }
        long elapsed = now - lastNodeNanos + nodeCarryNanos;
        if (elapsed < 0L) elapsed = 0L;
        long millis = elapsed / 1_000_000L;
        nodeCarryNanos = elapsed - millis * 1_000_000L;
        lastNodeNanos = now;
        recordingNodes.add(new RecordingNode(x, y, z, yaw, (int) millis));
    }

    /** Appends one frame of the in-progress lap, keeping the list bounded. */
    public static void recordFrame(int tick, float x, float y, float z, float yaw) {
        if (pendingUploadTrackId == null) return;
        if (pendingUpload.size() >= MAX_FRAMES) return;
        pendingUpload.add(new LocalFrame(tick, x, y, z, yaw));
    }

    /** Discards the in-progress lap, used when a run is aborted or reset. */
    public static void cancelRecording() {
        pendingUploadTrackId = null;
        pendingUpload.clear();
        recordingNodes.clear();
    }

    /**
     * Snapshot of the in-progress recording WITHOUT consuming it (for local
     * PB promotion). Downsampled to {@link #MAX_FRAMES} like finishRecording —
     * promoting the raw node list (up to 20000 frames) bypassed the cap and
     * wrote a multi-MB JSON on the client thread at lap end.
     */
    public static java.util.List<LocalFrame> peekPendingUpload() {
        java.util.List<LocalFrame> fromNodes = nodesToFrames();
        java.util.List<LocalFrame> frames;
        if (!fromNodes.isEmpty()) {
            frames = fromNodes;
        } else {
            synchronized (pendingUpload) {
                frames = new ArrayList<>(pendingUpload);
            }
        }
        if (frames.size() > MAX_FRAMES) {
            frames = downsample(frames, MAX_FRAMES);
        }
        return frames;
    }

    /**
     * Converts the BoatLabs-style nodes (pose + millisSinceLast) into the legacy
     * tick-stamped frames the upload/playback path already understands:
     * {@code tick = cumulativeMillis / 50}. Falls back to the tick frames when no
     * nodes were captured.
     */
    private static java.util.List<LocalFrame> nodesToFrames() {
        java.util.List<RecordingNode> nodes;
        synchronized (recordingNodes) {
            if (recordingNodes.isEmpty()) return List.of();
            nodes = new ArrayList<>(recordingNodes);
        }
        java.util.List<LocalFrame> frames = new ArrayList<>(nodes.size());
        long cumulative = 0L;
        for (RecordingNode node : nodes) {
            cumulative += node.millisSinceLast();
            int tick = (int) (cumulative / 50L);
            frames.add(new LocalFrame(tick, node.x(), node.y(), node.z(), node.yaw()));
        }
        return frames;
    }

    /**
     * The frames captured since {@link #beginRecording}, thinned evenly to
     * {@link #MAX_FRAMES} while keeping the first and last. Returns an empty list when
     * nothing usable was captured.
     */
    public static List<LocalFrame> finishRecording() {
        String trackId = pendingUploadTrackId;
        List<LocalFrame> frames = nodesToFrames();
        if (frames.isEmpty()) {
            synchronized (pendingUpload) {
                frames = new ArrayList<>(pendingUpload);
            }
        }
        pendingUploadTrackId = null;
        pendingUpload.clear();
        recordingNodes.clear();
        if (trackId == null || frames.size() < 2) {
            return List.of();
        }
        if (frames.size() > MAX_FRAMES) {
            frames = downsample(frames, MAX_FRAMES);
        }
        return frames;
    }

    public static void startPlayback() {
        if (!enabled) return;
        // Effective offset = auto (persisted) + manual + trim. Reading only
        // the manual field here made YACL edits apply only after a pong.
        PLAYBACK.setPlaybackOffset(GhostConfig.get().effectivePlaybackOffsetTicks(0));
        PLAYBACK.start();
    }

    /** Applies a (possibly auto-calibrated) offset to the live playback. */
    public static void applyPlaybackOffset(int ticks) {
        PLAYBACK.setPlaybackOffset(ticks);
    }

    public static void stopPlayback() {
        PLAYBACK.stop();
        discardBoat();
        discardRider();
    }

    public static void clearGhost() {
        PLAYBACK.clear();
        discardBoat();
        discardRider();
        currentTrackId = null;
        currentLine = null;
        currentLineWorld = null;
    }

    public static boolean toggleEnabled() {
        enabled = !enabled;
        if (!enabled) {
            PLAYBACK.stop();
            discardBoat();
            discardRider();
        } else {
            // Re-enabling must actually restart playback, otherwise the ghost
            // (and, via the line being tied to playback, the PB line) stays
            // dead until the next track load — the "toggle off/on and nothing
            // shows" bug.
            startPlayback();
        }
        return enabled;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    /** Whether a ghost trajectory is loaded (server payload or local cache). */
    public static boolean hasGhostData() {
        return PLAYBACK.hasData();
    }

    /** Whether the ghost is currently advancing through the loaded trajectory. */
    public static boolean isPlaybackActive() {
        return PLAYBACK.isActive();
    }

    public static int ghostFrameCount() {
        return PLAYBACK.frameCount();
    }

    public static String currentTrackId() {
        return currentTrackId;
    }

    /** Chamado no fim do client tick: posiciona o barco a partir do playback. */
    public static void tickGhost(MinecraftClient client) {
        if (!enabled || client.world == null) {
            return;
        }
        // [DEBUG] reason for no pose — remove after diagnosing missing ghost.
        if (!PLAYBACK.hasData()) {
            dev.EfraGroup.wolfmod.client.WolfClient.logDebugOnce("ghost-nodata", "[WolfMod][Ghost] sem dados (hasData=false) track=" + currentTrackId + " enabled=" + enabled);
        } else if (!PLAYBACK.isActive()) {
            dev.EfraGroup.wolfmod.client.WolfClient.logDebugOnce("ghost-inactive", "[WolfMod][Ghost] playback inativo finished=" + PLAYBACK.isFinished());
        }
        // Interpolate between recorded frames with the render tickDelta
        // (samplePose): frames are 2 ticks apart, so this is what actually
        // smooths the motion. The entity interpolation alone can't go between
        // frames that only arrive every 2 ticks — hence the "laggy" steps.
        // We still setPos once per tick (for physics/paddles), but the pose
        // itself is sub-tick lerped. prev/lastRender are NOT touched, so there
        // is exactly ONE interpolation (this one), not two.
        // NOTE: no mid-lap loop restart. When the PB is faster than the live
        // run, samplePose deactivates at the last frame; restarting here
        // teleported the ghost back to the start line and drove a second,
        // concurrent lap past the player. The next START crossing restarts
        // playback via startPlayback().
        GhostPose interp = PLAYBACK.samplePose(client.getRenderTickCounter().getTickDelta(false));
        GhostPose pose = interp != null ? interp : PLAYBACK.samplePoseTick();
        if (pose == null) {
            // Timer stopped/idle (lap finished or aborted): hide instead of
            // leaving the boat+rider frozen at the last pose indefinitely
            // (they used to sit parked at the finish line until the next lap).
            discardBoat();
            discardRider();
            return;
        }
        if (!GhostConfig.get().renderPersonalBestGhost) {
            // "Mostrar ghost" off hides the WHOLE ghost, not just the rider.
            discardBoat();
            discardRider();
            return;
        }
        // Recreate when the configured boat type changed in YACL — otherwise
        // the cached entity kept the old type until the next discard, making
        // the setting look broken.
        GhostBoatType wantedType = GhostBoatType.fromId(GhostConfig.get().ghostBoatType);
        if (boatEntity == null || boatWorld != client.world || boatEntity.getBoatType() != wantedType) {
            discardBoat();
            boatWorld = client.world;
            boatEntity = new GhostBoat(client.world, wantedType);
            boatEntity.setNoGravity(true);
            boatEntity.noClip = true;
            boatEntity.setSilent(true);
            client.world.addEntity(boatEntity);
        }
        // BoatLabs-style: reposition the entity ONCE per tick and let the game
        // de-interpolate between (setPosition + prev = old spot). Copying the
        // pose into prevX/prevY/prevZ here made the renderer draw it snapped at
        // the previous position every frame → visible teleporting. The lerp
        // between ticks is the vanilla entity render interpolation.
        // NOTE: setPosition() ALONE leaves prevX/prevY/prevZ untouched, so the
        // render interpolation runs from the PREVIOUS pose to this one — but our
        // frames are sampled every RECORD_INTERVAL_TICKS (2 ticks), so the boat
        // only advances every other tick and the interpolation between those
        // jumps is what reads as "choppy/laggy". The tick advance itself is
        // correct (BoatLabs records every tick, millisSinceLastTick=50); to
        // match that smoothness we ALSO set the velocity from the frame delta
        // so the entity's own motion carries it between frames.
        boatEntity.setPosition(pose.x(), pose.y(), pose.z());
        boatEntity.setYaw(pose.yaw());
        boatEntity.setPitch(pose.pitch());
        // BoatLabs: paddles animate because the rider is mounted and the boat
        // ticks its own paddle animation. isPaddleMoving(true) on GhostBoat
        // covers the "no real input" case; also drive the left/right phases so
        // the oars actually sweep instead of freezing.
        boatEntity.setPaddlesMoving(true, true);
        tickRider(client, pose);
    }

    /**
     * Piloto falso como entidade real (espelha o BoatLabs): anda montado no
     * barco para os remos animarem, mas a posicao e forcada por tick no
     * assento (barco - altura) com yaw/pitch da gravacao.
     */
    private static void tickRider(MinecraftClient client, GhostPose pose) {
        if (boatEntity == null || client.world == null) {
            return;
        }
        if (!GhostConfig.get().renderPersonalBestGhost || !GhostConfig.get().ghostPlayerVisible) {
            discardRider();
            return;
        }
        if (riderEntity == null || riderWorld != client.world) {
            discardRider();
            riderWorld = client.world;
            riderEntity = new GhostPlayer(client.world);
            riderEntity.setNoGravity(true);
            riderEntity.noClip = true;
            riderEntity.setSilent(true);
            client.world.addEntity(riderEntity);
            riderEntity.startRiding(boatEntity, true);
        }
        riderEntity.setPosition(pose.x(), pose.y() - boatEntity.getHeight(), pose.z());
        riderEntity.setYaw(pose.yaw());
        riderEntity.setPitch(pose.pitch());
    }

    private static void discardBoat() {
        if (boatEntity != null) {
            boatEntity.discard();
            boatEntity = null;
        }
        boatWorld = null;
    }

    private static void discardRider() {
        if (riderEntity != null) {
            riderEntity.discard();
            riderEntity = null;
        }
        riderWorld = null;
    }

    private static List<LocalFrame> downsample(List<LocalFrame> frames, int maxFrames) {
        int size = frames.size();
        List<LocalFrame> sampled = new ArrayList<>(maxFrames);
        double step = (size - 1.0D) / (maxFrames - 1.0D);
        int lastIndex = -1;
        for (int i = 0; i < maxFrames; i++) {
            int index = (i == maxFrames - 1) ? size - 1 : (int) Math.round(i * step);
            if (index == lastIndex) {
                continue;
            }
            lastIndex = index;
            sampled.add(frames.get(index));
        }
        return sampled;
    }
}