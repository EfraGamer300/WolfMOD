package dev.EfraGroup.wolfmod.client.TimeTrial;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.EfraGroup.wolfmod.client.ghost.GhostManagerClient;
import dev.EfraGroup.wolfmod.network.GhostUploadPayload;
import dev.EfraGroup.wolfmod.network.WolfConfigPayload;
import dev.EfraGroup.wolfmod.platform.WolfNetwork;
import dev.EfraGroup.wolfmod.platform.WolfResponder;
import java.util.Locale;
import net.minecraft.client.MinecraftClient;

public final class WolfTimingClient {
    public static final String CHANNEL = "wolfnetwork:settings";
    public static final int PROTOCOL_VERSION = 1;

    public static final String HELLO = "tt_v1_hello";
    public static final String CAPABILITIES = "tt_v1_capabilities";
    public static final String READY = "tt_v1_ready";
    public static final String GEOMETRY = "tt_v1_geometry";
    public static final String PING = "tt_v1_ping";
    public static final String PONG = "tt_v1_pong";
    public static final String RESULT = "tt_v1_result";
    public static final String DISARM = "tt_v1_disarm";
    public static final String REPORT = "tt_v1_report";
    public static final String TRACK = "tt_v1_track";
    public static final String GHOST_UPLOAD = "tt_v1_ghost_upload";
    /** Reference lap for the live HUD delta (checkpoint times and finish time). */
    public static final String COMPARE = "tt_v1_compare";
    /** The player left the track: unload geometry, ghost and any run in progress. */
    public static final String TRACK_REMOVE = "tt_v1_track_remove";

    private static final long PING_INTERVAL_NANOS = 5_000_000_000L;
    private static final long PING_TIMEOUT_NANOS = 2_000_000_000L;
    private static final int MAX_PING_RETRIES = 3;
    /**
     * Window after a circuit finish in which the server's disarm belongs to the lap that just
     * ended, not to the one the client already started on the same crossing.
     */
    private static final long LOOP_DISARM_GRACE_NANOS = 2_000_000_000L;

    /**
     * Frames per upload chunk. Each frame is 4 bytes of tick varint plus 4 floats, so 512
     * frames lands near 9 KB — comfortably inside the plugin message ceiling while still
     * keeping the number of packets for a full lap low.
     */
    private static final int UPLOAD_CHUNK_FRAMES = 512;

    /** Pending upload chunks, one flushed per tick to avoid frame spikes. */
    private final java.util.Queue<GhostUploadPayload> uploadQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final Gson GSON = new GsonBuilder().serializeNulls().create();

    private final SweptRegionDetector detector = new SweptRegionDetector();
    private WolfResponder sender;
    private boolean connected;
    private boolean helloSent;
    private boolean capabilitiesSent;
    private boolean clientReadySent;
    private boolean serverReady;
    private boolean geometryInstalled;
    private boolean ready;
    /**
     * True while a geometry is installed and the run has not been disarmed. The local
     * detector only needs the regions to work, so it does not wait for the full
     * handshake ({@link #ready}): a lost capabilities message must not leave the HUD and
     * the ghost dead on a server that already told us where the start line is.
     */
    private boolean armed;
    /**
     * Sticky proof that this server speaks the v1 timing protocol. Set as soon as a
     * valid {@code tt_v1_hello} (or any other v1 message carrying geometry/ready) is
     * received, and cleared only by a new connection.
     */
    private boolean v1TimingSeen;
    private String runId = "local";
    private long sequence;
    private long loopStartedAtNanos;
    private long pingId;
    private long pingSentAtNanos;
    private long nextPingAtNanos;
    private int pingRetries;
    private int pongDelayMillis = -1;
    /** EWMA-smoothed auto ghost offset in ms (from RTT/2), 0 = not calibrated yet. */
    private long ghostOffsetAutoMillis;
    private long localStartNanos;
    private String lastResultRunId;
    private Long lastResultDisplayMillis;
    private String currentTrackId;
    /**
     * Track of the lap promoted+queued at the last END crossing, awaiting the
     * server verdict. The promotion/upload happen BEFORE onResult arrives
     * (looped circuits need the new ghost immediately), so a rejection must
     * clear the queued chunks for this track — cancelRecording() alone can't,
     * the recording lists are already empty by then.
     */
    private String pendingPromotedTrackId;

    /** Reference lap: finish time and checkpoint times (millis since the start), in order. */
    private long compareLapMillis;
    private final java.util.List<Long> compareCheckpointMillis = new java.util.ArrayList<>();
    /** Checkpoint times of the lap being driven, in the same order as the reference. */
    private final java.util.List<Long> localCheckpointMillis = new java.util.ArrayList<>();
    private Long lastDeltaMillis;
    /** Finish time of the previous lap, used for the delta before the first checkpoint. */
    private long previousLapMillis;

    public static boolean isTimingKey(String key) {
        return key != null && key.startsWith("tt_v1_");
    }

    public void handle(String key, String value, WolfResponder responseSender) {
        if (responseSender != null) {
            sender = responseSender;
        }
        if (!isTimingKey(key)) {
            return;
        }
        JsonObject object = parseObject(value);
        if (object == null) {
            return;
        }
        String messageKey = key.trim();
        if ("tt_v1_message".equals(messageKey)) {
            messageKey = inferKey(object);
        }
        if (messageKey == null) {
            return;
        }
        switch (messageKey) {
            case HELLO -> onHello(object);
            case CAPABILITIES -> onCapabilities(object);
            case READY -> onReady(object);
            case GEOMETRY -> onGeometry(object);
            case PING -> onPing(object);
            case PONG -> onPong(object);
            case REPORT -> {
            }
            case RESULT -> onResult(object);
            case DISARM -> onDisarm();
            case TRACK -> onTrack(object);
            case COMPARE -> onCompare(object);
            case TRACK_REMOVE -> onTrackRemove();
            default -> {
            }
        }
    }

    /**
     * Server named the track being timed. That id is what keys the local personal-best cache
     * and labels the lap recorded for upload, so it is stored before any recording starts.
     */
    private void onTrack(JsonObject object) {
        if (protocol(object) != PROTOCOL_VERSION) {
            return;
        }
        String track = text(object, "track");
        if (track != null && !track.isBlank()) {
            currentTrackId = track;
            // A new track invalidates the previous reference and the last lap.
            compareLapMillis = 0L;
            compareCheckpointMillis.clear();
            previousLapMillis = 0L;
            lastDeltaMillis = null;
            localCheckpointMillis.clear();
            // Replay the cached lap immediately: no wait for the server payload, which only
            // arrives once the track finishes loading.
            GhostManagerClient.loadCached(track);
        }
    }

    /**
     * The server says the player left the track. Unlike DISARM (which only ends the current
     * lap), this drops the geometry and the ghost so no local timer can start on a crossing
     * the server is not timing.
     */
    private void onTrackRemove() {
        detector.disarm();
        armed = false;
        geometryInstalled = false;
        ready = false;
        // Unsent chunks belong to the removed track — never flush them into
        // whatever server/session comes next.
        uploadQueue.clear();
        pendingPromotedTrackId = null;
        currentTrackId = null;
        localStartNanos = 0L;
        loopStartedAtNanos = 0L;
        localCheckpointMillis.clear();
        compareLapMillis = 0L;
        compareCheckpointMillis.clear();
        previousLapMillis = 0L;
        lastDeltaMillis = null;
        GhostManagerClient.stopPlayback();
        GhostManagerClient.clearGhost();
        GhostManagerClient.cancelRecording();
        Timer.reset();
    }

    /**
     * Reference lap the HUD compares against: finish time and checkpoint times, both in
     * millis since the start, plus the checkpoint ids that order them.
     */
    private void onCompare(JsonObject object) {
        if (protocol(object) != PROTOCOL_VERSION) {
            return;
        }
        compareLapMillis = longValue(object, "lapMillis", 0L);
        compareCheckpointMillis.clear();
        JsonElement checkpoints = object.get("checkpoints");
        if (checkpoints != null && checkpoints.isJsonArray()) {
            java.util.List<long[]> parsed = new java.util.ArrayList<>();
            for (JsonElement element : checkpoints.getAsJsonArray()) {
                if (element == null || !element.isJsonObject()) {
                    continue;
                }
                JsonObject checkpoint = element.getAsJsonObject();
                parsed.add(new long[]{
                        integer(checkpoint, "id", 0),
                        longValue(checkpoint, "millis", 0L)
                });
            }
            parsed.sort(java.util.Comparator.comparingLong(entry -> entry[0]));
            for (long[] entry : parsed) {
                compareCheckpointMillis.add(entry[1]);
            }
        }
        updateDelta();
    }

    /**
     * delta = reference - local: positive means the reference lap is slower at this point, so
     * the HUD shows it as "ahead" (minus), exactly like the BoatLabs HUD.
     */
    private void updateDelta() {
        int index = localCheckpointMillis.size() - 1;
        if (index < 0 || index >= compareCheckpointMillis.size()) {
            return;
        }
        lastDeltaMillis = compareCheckpointMillis.get(index) - localCheckpointMillis.get(index);
    }

    /** Whether the server sent a reference lap to compare against. */
    public boolean hasComparison() {
        return compareLapMillis > 0L || !compareCheckpointMillis.isEmpty();
    }

    /** Current delta in millis (reference - local), or {@code null} when unknown. */
    public Long currentDeltaMillis() {
        return lastDeltaMillis;
    }

    /**
     * Per-checkpoint deltas for the slide bar: for each checkpoint passed this
     * lap, {@code referenceCp - localCp} (positive = ahead/green). Missing
     * reference entries come back as null.
     */
    public java.util.List<Long> checkpointDeltas() {
        java.util.List<Long> out = new java.util.ArrayList<>(localCheckpointMillis.size());
        for (int i = 0; i < localCheckpointMillis.size(); i++) {
            if (i < compareCheckpointMillis.size()) {
                out.add(compareCheckpointMillis.get(i) - localCheckpointMillis.get(i));
            } else {
                out.add(null);
            }
        }
        return out;
    }

    public int passedCheckpoints() {
        return detector.passedCheckpoints();
    }

    public int totalCheckpoints() {
        return detector.checkpointCount();
    }

    public void handle(WolfConfigPayload payload, WolfResponder responseSender) {
        if (payload != null) {
            handle(payload.key(), payload.value(), responseSender);
        }
    }

    public void onJoin(MinecraftClient client, WolfResponder packetSender) {
        if (packetSender != null) {
            sender = packetSender;
        }
        connected = true;
        resetNegotiation();
        sendHello();
        sendCapabilities();
    }

    public void onJoin(WolfResponder packetSender) {
        onJoin(MinecraftClient.getInstance(), packetSender);
    }

    public void onDisconnect() {
        connected = false;
        sender = null;
        resetNegotiation();
        detector.disarm();
        GhostManagerClient.cancelRecording();
        Timer.reset();
    }

    public void tick(MinecraftClient client) {
        if (
            client == null
                || !connected
                || client.world == null
                || client.player == null
                || client.getNetworkHandler() == null
        ) {
            return;
        }

        long now = System.nanoTime();
        if (client.isPaused()) {
            Timer.pauseAtNanos(now);
            detector.tick(client, now);
            return;
        }
        Timer.resumeAtNanos(now);

        if (!helloSent) {
            sendHello();
        }
        if (!capabilitiesSent) {
            sendCapabilities();
        }
        if (serverReady && !clientReadySent) {
            sendReady();
        }
        maybeSendPing(now);
        if (!armed) {
            detector.resetTracking();
            return;
        }

        SweptRegionDetector.TickResult result = detector.tick(client, now);
        handleDetectorStatus(result.status());
        for (SweptRegionDetector.Crossing crossing : result.crossings()) {
            handleLocalCrossing(crossing);
        }
        recordFrameIfRunning(client);
        flushUploadQueue();
        Timer.update();
    }

    /**
     * Samples the boat while a lap is in progress so the client holds its own copy of the run.
     *
     * <p>BoatLabs-style: one node per client tick carrying the real elapsed
     * milliseconds since the previous node ({@code millisSinceLast}). The
     * conversion to tick-stamped frames happens at {@code finishRecording}, so
     * playback timing is reconstructed from true elapsed time rather than an
     * assumed fixed interval.
     */
    private void recordFrameIfRunning(MinecraftClient client) {
        if (!Timer.isRunning() || currentTrackId == null) {
            return;
        }
        if (client.player == null || client.player.getVehicle() == null) {
            return;
        }
        net.minecraft.entity.Entity vehicle = client.player.getVehicle();
        net.minecraft.util.math.Vec3d position = vehicle.getPos();
        GhostManagerClient.recordNode((float) position.x, (float) position.y,
                (float) position.z, vehicle.getYaw(0.0F));
    }

    /**
     * Offers the just-driven lap to the server, which keeps it only if it has no usable
     * recording of its own. The server still owns lap times, so this is geometry, not a claim.
     *
     * <p>Sent as binary chunks rather than JSON: a real lap is thousands of frames, which as
     * JSON would blow past the plugin message limit. Chunks go out one per tick so a long
     * upload never stalls a frame.
     */
    private void uploadRecordedLap() {
        if (currentTrackId == null || !canSend()) {
            return;
        }
        java.util.List<GhostManagerClient.LocalFrame> frames = GhostManagerClient.finishRecording();
        if (frames.size() < 2) {
            return;
        }
        int total = frames.size();
        int chunkCount = (total + UPLOAD_CHUNK_FRAMES - 1) / UPLOAD_CHUNK_FRAMES;
        // Frames queued across ticks; each tick flushes one chunk when there is one pending.
        uploadQueue.clear();
        for (int chunk = 0; chunk < chunkCount; chunk++) {
            int from = chunk * UPLOAD_CHUNK_FRAMES;
            int to = Math.min(total, from + UPLOAD_CHUNK_FRAMES);
            int size = to - from;
            int[] ticks = new int[size];
            float[] xs = new float[size];
            float[] ys = new float[size];
            float[] zs = new float[size];
            float[] yaws = new float[size];
            for (int i = 0; i < size; i++) {
                GhostManagerClient.LocalFrame frame = frames.get(from + i);
                ticks[i] = frame.tick();
                xs[i] = frame.x();
                ys[i] = frame.y();
                zs[i] = frame.z();
                yaws[i] = frame.yaw();
            }
            uploadQueue.add(new GhostUploadPayload(
                    (byte) 1, currentTrackId, chunk, chunkCount, ticks, xs, ys, zs, yaws));
        }
    }

    /**
     * Sends at most one queued chunk per tick, keeping the frame budget intact.
     * Gated on the ghost-upload channel itself (not the generic config
     * channel): on a server that accepts config but not ghost_upload, send()
     * would throw — guard it and never let it kill the client tick.
     */
    private void flushUploadQueue() {
        if (uploadQueue.isEmpty() || !WolfNetwork.canSendGhostUpload()) {
            return;
        }
        GhostUploadPayload chunk = uploadQueue.poll();
        if (chunk != null) {
            try {
                WolfNetwork.sendGhostUpload(chunk);
            } catch (RuntimeException ignored) {
                // Channel went away mid-flush; drop the chunk rather than
                // crashing the tick. The server simply never reassembles it.
            }
        }
    }

    /**
     * Whether the v1 timing protocol owns the HUD clock on this connection.
     *
     * <p>Sticky by design. The plugin's legacy {@code "2"}/{@code "3"} keys (sent by
     * {@code /tt} and {@code /ttr} while loading the ghost) used to start the timer
     * whenever {@link #ready} happened to be false — and it is false for at least one
     * tick after every geometry install, because the client has to re-acknowledge the
     * new geometry. That race started the timer on the command instead of on the start
     * line. Once the server has spoken v1, only region crossings may move the timer; a
     * server without the v1 protocol never says hello, so the legacy path still works.
     */
    public boolean ownsTimer() {
        return v1TimingSeen || armed || ready;
    }

    /** Whether a geometry is installed and the run is not disarmed. */
    public boolean isArmed() {
        return armed;
    }

    /** Whether this server has spoken the v1 timing protocol at least once. */
    public boolean hasSeenV1() {
        return v1TimingSeen;
    }

    public void resetAfterLegacyTimer(boolean running) {
        if (ready) {
            detector.invalidateRun();
            localStartNanos = 0L;
        }
        if (running) {
            Timer.start();
        } else {
            Timer.stop();
        }
    }

    public SweptRegionDetector detector() {
        return detector;
    }

    public boolean isConnected() {
        return connected;
    }

    public boolean isReady() {
        return ready;
    }

    public boolean hasTimingGeometry() {
        return geometryInstalled;
    }

    public String currentTrackId() {
        return currentTrackId;
    }

    public String runId() {
        return runId;
    }

    public long sequence() {
        return sequence;
    }

    public int pongDelayMillis() {
        return pongDelayMillis;
    }

    public String lastResultRunId() {
        return lastResultRunId;
    }

    public Long lastResultDisplayMillis() {
        return lastResultDisplayMillis;
    }

    private void resetNegotiation() {
        helloSent = false;
        capabilitiesSent = false;
        clientReadySent = false;
        serverReady = false;
        geometryInstalled = false;
        armed = false;
        ready = false;
        v1TimingSeen = false;
        loopStartedAtNanos = 0L;
        // Chunks queued for the old server must not leak into the next session.
        uploadQueue.clear();
        pendingPromotedTrackId = null;
        localCheckpointMillis.clear();
        compareLapMillis = 0L;
        compareCheckpointMillis.clear();
        previousLapMillis = 0L;
        lastDeltaMillis = null;
        detector.disarm();
        sequence = 0L;
        runId = "local";
        localStartNanos = 0L;
        lastResultRunId = null;
        lastResultDisplayMillis = null;
        pongDelayMillis = -1;
        pingSentAtNanos = 0L;
        nextPingAtNanos = 0L;
        pingRetries = 0;
        pingId = 0L;
    }

    private void onHello(JsonObject object) {
        if (protocol(object) != PROTOCOL_VERSION) {
            return;
        }
        v1TimingSeen = true;
        capabilitiesSent = false;
        clientReadySent = false;
        serverReady = false;
        geometryInstalled = false;
        armed = false;
        ready = false;
        detector.disarm();
        Timer.reset();
        sendCapabilities();
    }

    private void onCapabilities(JsonObject object) {
        if (protocol(object) != PROTOCOL_VERSION) {
            return;
        }
        if (object.has("rttMillis") || object.has("pingMillis")) {
            pongDelayMillis = integer(object, "rttMillis", integer(object, "pingMillis", pongDelayMillis));
        }
        updateReady();
    }

    private void onReady(JsonObject object) {
        if (protocol(object) != PROTOCOL_VERSION) {
            return;
        }
        v1TimingSeen = true;
        if (
            !booleanValue(object, "enabled", true)
                || !booleanValue(object, "accepted", true)
                || !booleanValue(object, "ready", true)
        ) {
            onDisarm();
            return;
        }
        serverReady = true;
        String embeddedGeometry = text(object, "geometry");
        if (embeddedGeometry != null) {
            installGeometry(embeddedGeometry);
        }
        updateReady();
    }

    private void onGeometry(JsonObject object) {
        if (protocol(object) != PROTOCOL_VERSION) {
            return;
        }
        v1TimingSeen = true;
        String geometryJson = text(object, "geometry");
        if (geometryJson == null) {
            geometryJson = text(object, "json");
        }
        if (geometryJson == null) {
            geometryJson = GSON.toJson(object);
        }
        installGeometry(geometryJson);
        if (booleanValue(object, "ready", false)) {
            serverReady = true;
        }
        updateReady();
    }

    private void onPing(JsonObject object) {
        if (protocol(object) != PROTOCOL_VERSION) {
            return;
        }
        long sequence = longValue(object, "sequence", longValue(object, "pingId", -1L));
        if (sequence < 0L) {
            return;
        }
        JsonObject pong = baseObject();
        pong.addProperty("sequence", sequence);
        send(PONG, pong);
    }

    private void onPong(JsonObject object) {
        if (pingSentAtNanos == 0L) {
            return;
        }
        long sequence = longValue(object, "sequence", longValue(object, "pingId", -1L));
        if (sequence != pingId) {
            return;
        }
        long delay = Math.max(0L, System.nanoTime() - pingSentAtNanos);
        pongDelayMillis = (int) Math.min(Integer.MAX_VALUE, delay / 1_000_000L);
        // Auto-calibrate the ghost playback offset from the measured RTT: a
        // report generated on the client lands on the server ~RTT/2 later, so
        // the ghost (anchored to the client lap clock) is shifted by that
        // half-RTT to line up with the server's view. EWMA-smoothed; the manual
        // trim in the config still applies on top of the automatic part.
        if (object.has("serverNanos")) {
            long rttMillis = delay / 1_000_000L;
            long autoOffsetMillis = Math.max(0L, rttMillis / 2L);
            if (autoOffsetMillis > 0L) {
                long smoothed = this.ghostOffsetAutoMillis == 0L
                    ? autoOffsetMillis
                    : Math.round(this.ghostOffsetAutoMillis * 0.75 + autoOffsetMillis * 0.25);
                this.ghostOffsetAutoMillis = smoothed;
                int autoTicks = (int) Math.round(smoothed / 50.0);
                dev.EfraGroup.wolfmod.client.GhostConfig cfg = dev.EfraGroup.wolfmod.client.GhostConfig.get();
                // Persist ONLY the auto part. The manual offset (ghostPlaybackOffset)
                // and trim are the user's and must never be overwritten here;
                // the effective offset is auto + manual + trim. Save only when
                // the value actually changed (whole ghost.json write per pong
                // was a recurring hitch).
                int newAuto = dev.EfraGroup.wolfmod.client.GhostConfig.clampOffset(autoTicks);
                if (newAuto != cfg.ghostAutoOffsetTicks) {
                    cfg.ghostAutoOffsetTicks = newAuto;
                    cfg.save();
                }
                GhostManagerClient.applyPlaybackOffset(cfg.effectivePlaybackOffsetTicks(autoTicks));
            }
        }
        pingSentAtNanos = 0L;
        pingRetries = 0;
        nextPingAtNanos = System.nanoTime() + PING_INTERVAL_NANOS;
    }

    private void onResult(JsonObject object) {
        if (protocol(object) != PROTOCOL_VERSION) {
            return;
        }
        String resultRunId = nonBlank(text(object, "runId"), runId);
        // Ignore stale results from a previous attempt.
        if (!resultRunId.equals(runId)) {
            return;
        }
        lastResultRunId = resultRunId;
        long display = longValue(object, "displayMillis", longValue(object, "finalMillis", -1L));
        boolean accepted = object.has("accepted") && object.get("accepted").getAsBoolean();
        if (display >= 0L) {
            lastResultDisplayMillis = display;
        }
        if (!accepted) {
            // Server rejected the client proposal: adopt the server's official
            // time as the lap reference and drop the ghost upload for this lap
            // (the server only stores a lap whose time it validated). The
            // promotion at END already queued the chunks, so they must be
            // removed from uploadQueue here — cancelRecording() only clears
            // the (already empty) recording lists. The locally promoted
            // ghost stays until the server sends a correcting ghost_data or
            // the player beats it again; the upload is what must not leak.
            if (pendingPromotedTrackId != null) {
                String rejectedTrack = pendingPromotedTrackId;
                uploadQueue.removeIf(chunk -> rejectedTrack.equals(chunk.trackId()));
                pendingPromotedTrackId = null;
            }
            GhostManagerClient.cancelRecording();
            if (display > 0L) {
                previousLapMillis = display;
            }
        } else {
            pendingPromotedTrackId = null;
        }
    }

    private void onDisarm() {
        // The disarm that closes a finished lap arrives right after the finish crossing, where
        // the client already looped into the next lap on a circuit. Do not kill that run.
        if (loopStartedAtNanos != 0L
                && System.nanoTime() - loopStartedAtNanos < LOOP_DISARM_GRACE_NANOS) {
            return;
        }
        loopStartedAtNanos = 0L;
        localCheckpointMillis.clear();
        // Only the run is over, not the session. The geometry stays valid for the next lap
        // and the server arms a fresh attempt as soon as the player crosses the start line
        // again — dropping `armed` here made the client miss that crossing, leaving only the
        // server-side timer until the player switched tracks and came back. The negotiation
        // flags stay as they are because the server does not send READY again.
        detector.resetRun();
        sequence = 0L;
        localStartNanos = 0L;
        // Disarm means the run is abandoned, so the in-progress recording must not be
        // offered to the server later.
        GhostManagerClient.cancelRecording();
        Timer.reset();
    }

    private void handleDetectorStatus(SweptRegionDetector.Status status) {
        switch (status) {
            case NOT_DRIVING, WORLD_CHANGED, TELEPORT, DISCONNECTED -> {
                detector.invalidateRun();
                localStartNanos = 0L;
                // The run is dead: cancel the in-progress recording too, or
                // its orphan nodes merge into the next lap recorded via the
                // local timer (/wolfmod start) which never calls
                // beginRecording. Also drop stale checkpoint deltas.
                GhostManagerClient.cancelRecording();
                localCheckpointMillis.clear();
                lastDeltaMillis = null;
                Timer.reset();
            }
            default -> {
            }
        }
    }

    private void updateReady() {
        ready = serverReady && capabilitiesSent && clientReadySent && geometryInstalled;
    }

    private void installGeometry(String json) {
        try {
            TimingGeometry geometry = TimingGeometry.fromJson(unwrapJsonString(json));
            String nextRunId = geometry.geometryId();
            if (nextRunId == null || nextRunId.isBlank()) {
                return;
            }
            // Every new attempt ships the same regions under a fresh runId. Installing them
            // again would clear the detector mid-lap (it arms as the player crosses the line),
            // so only swap the geometry when the regions really changed. Compare as sets: the
            // region query has no ORDER BY, so the same track can come back in another order.
            TimingGeometry current = detector.geometry();
            boolean regionsChanged = current == null
                    || !new java.util.HashSet<>(current.regions())
                            .equals(new java.util.HashSet<>(geometry.regions()));
            runId = nextRunId;
            sequence = 0L;
            if (regionsChanged) {
                localStartNanos = 0L;
                detector.setGeometry(geometry);
            } else if (Timer.isRunning() && localStartNanos > 0L) {
                // The server armed a fresh attempt for a lap that is already running (looped
                // circuit). Re-announce the client start under the new runId so the finish can
                // still use the client-side timing.
                sendReport(TimingRegion.Role.START, localStartNanos, localStartNanos, 0L, "rebind");
            }
            geometryInstalled = true;
            armed = true;
            clientReadySent = false;
        } catch (RuntimeException ignored) {
            geometryInstalled = false;
            armed = false;
        }
        updateReady();
    }

    private void handleLocalCrossing(SweptRegionDetector.Crossing crossing) {
        TimingRegion.Role role = crossing.region().role();
        long atNanos = crossing.atNanos();
        if (role == TimingRegion.Role.START) {
            localStartNanos = atNanos;
            loopStartedAtNanos = 0L;
            localCheckpointMillis.clear();
            // Before the first checkpoint there is no split to compare yet: use the previous
            // lap's finish against the reference (BoatLabs keeps the last lap for this).
            lastDeltaMillis = previousLapMillis > 0L && compareLapMillis > 0L
                    ? compareLapMillis - previousLapMillis
                    : null;
            Timer.startAtNanos(atNanos);
            // Playback was started when the track loaded, but its frames are stamped in lap
            // ticks and only advance while the timer runs. Rebase it on the lap clock, or the
            // ghost starts already past its last frame (which is why it stopped showing).
            GhostManagerClient.startPlayback();
            // Begin this client's own copy of the lap (node deltas are relative,
            // so no counter reset is needed).
            GhostManagerClient.beginRecording(currentTrackId);
            sendReport(role, atNanos, atNanos, 0L, crossing.region().id());
        } else if (role == TimingRegion.Role.CHECKPOINT) {
            long startNanos = localStartNanos > 0L ? localStartNanos : Timer.getStartAtNanos();
            if (startNanos <= 0L) {
                return;
            }
            long cpMillis = Math.max(0L, atNanos - startNanos) / 1_000_000L;
            localCheckpointMillis.add(cpMillis);
            // BoatLabs-style proposal: send the checkpoint with its server index
            // so the server can validate it against its own observed crossing.
            sendReport(role, startNanos, atNanos, cpMillis, crossing.region().id(), crossing.region().index(), crossing.fraction());
            updateDelta();
        } else if (role == TimingRegion.Role.END) {
            long startNanos = localStartNanos > 0L ? localStartNanos : Timer.getStartAtNanos();
            Timer.stopAtNanos(atNanos);
            long displayMillis = startNanos > 0L
                ? Math.max(0L, atNanos - startNanos) / 1_000_000L
                : Timer.getElapsedMillis();
            // Final delta against the reference lap (same sign convention as the checkpoints).
            previousLapMillis = displayMillis;
            if (compareLapMillis > 0L && displayMillis > 0L) {
                lastDeltaMillis = compareLapMillis - displayMillis;
            }
            sendReport(role, startNanos, atNanos, displayMillis, crossing.region().id(), crossing.region().index(), crossing.fraction());
            // Only a lap that actually beat the cached best is worth offering to the server.
            // Promote it locally FIRST so the very next lap (looped circuit) already
            // chases the new ghost/line instead of waiting for a track re-entry.
            // NOTE: cachedBestMillis returns 0 when there is NO best yet (first lap
            // on the track) — "displayMillis < 0" would then be false and the first
            // lap would never promote/upload. Treat 0 as "no best": always promote.
            long cachedBest = GhostManagerClient.cachedBestMillis(currentTrackId);
            boolean beatBest = currentTrackId != null && displayMillis > 0L
                    && (cachedBest <= 0L || displayMillis < cachedBest);
            if (beatBest) {
                GhostManagerClient.promoteLocalLap(
                    currentTrackId, displayMillis, GhostManagerClient.peekPendingUpload());
                uploadRecordedLap();
                // Await the server verdict (onResult): if rejected, the queued
                // chunks for this track are dropped there.
                pendingPromotedTrackId = currentTrackId;
                // Re-anchor playback for the new lap if this is a looped circuit:
                // promoteLocalLap -> apply() already restarted playback, and the
                // circular block below restarts it again at the crossing — harmless.
            } else {
                GhostManagerClient.cancelRecording();
            }
            detector.resetRun();
            // Circuits (START == END) are looped by the server at this exact crossing: it
            // starts the next lap right away instead of waiting for a new entry. Starting the
            // client lap on the same instant is what keeps the HUD and the ghost alive on the
            // second lap; otherwise they only come back on the next crossing.
            TimingGeometry geometry = detector.geometry();
            if (geometry != null && geometry.isCircularStartFinish()) {
                loopStartedAtNanos = System.nanoTime();
                detector.markRunStarted(atNanos);
                localStartNanos = atNanos;
                localCheckpointMillis.clear();
                Timer.startAtNanos(atNanos);
                GhostManagerClient.startPlayback();
                GhostManagerClient.beginRecording(currentTrackId);
            }
        }
    }

    private void sendHello() {
        if (!canSend() || helloSent) {
            return;
        }
        JsonObject hello = baseObject();
        hello.addProperty("client", "wolfmod");
        hello.addProperty("version", PROTOCOL_VERSION);
        if (send(HELLO, hello)) {
            helloSent = true;
        }
    }

    private void sendCapabilities() {
        if (!canSend() || capabilitiesSent) {
            return;
        }
        JsonObject capabilities = baseObject();
        capabilities.addProperty("client", "wolfmod");
        capabilities.addProperty("subtick", true);
        capabilities.addProperty("aabb", true);
        capabilities.addProperty("poly", true);
        capabilities.addProperty("json", true);
        capabilities.addProperty("vehicle", "AbstractBoatEntity");
        com.google.gson.JsonArray clientCapabilities = new com.google.gson.JsonArray();
        clientCapabilities.add("TT_CLIENT_REPORT_V1");
        clientCapabilities.add("TT_SWEPT_DETECT_V1");
        capabilities.add("clientCapabilities", clientCapabilities);
        if (send(CAPABILITIES, capabilities)) {
            capabilitiesSent = true;
        }
    }

    private void sendReady() {
        if (!canSend() || clientReadySent) {
            return;
        }
        JsonObject message = baseObject();
        message.addProperty("client", "wolfmod");
        message.addProperty("subtick", true);
        message.addProperty("runId", runId);
        if (send(READY, message)) {
            clientReadySent = true;
        }
        updateReady();
    }

    private void maybeSendPing(long now) {
        if (pingSentAtNanos != 0L && now - pingSentAtNanos >= PING_TIMEOUT_NANOS) {
            pingSentAtNanos = 0L;
            pingRetries++;
        }
        if (!canSend() || pingSentAtNanos != 0L || now < nextPingAtNanos || pingRetries >= MAX_PING_RETRIES) {
            return;
        }
        pingId++;
        pingSentAtNanos = now;
        pingRetries++;
        JsonObject ping = baseObject();
        ping.addProperty("sequence", pingId);
        ping.addProperty("clientTimeNanos", now);
        if (!send(PING, ping)) {
            pingSentAtNanos = 0L;
            pingRetries--;
        }
    }

    private void sendReport(TimingRegion.Role role, long startNanos, long atNanos, long displayMillis, String regionId) {
        sendReport(role, startNanos, atNanos, displayMillis, regionId, -1, -1.0);
    }

    private void sendReport(TimingRegion.Role role, long startNanos, long atNanos, long displayMillis, String regionId, int index, double fraction) {
        if (!canSend() || startNanos <= 0L || atNanos <= 0L) {
            return;
        }
        JsonObject report = baseObject();
        report.addProperty("runId", runId);
        report.addProperty("role", role.name());
        report.addProperty("sequence", sequence);
        report.addProperty("startNanos", startNanos);
        report.addProperty("atNanos", atNanos);
        report.addProperty("displayMillis", Math.max(0L, displayMillis));
        report.addProperty("regionId", regionId == null ? "" : regionId);
        report.addProperty("proposal", true);
        if (index >= 0) {
            report.addProperty("index", index);
        }
        // Sub-tick refinement (BoatLabs-style): fraction of the tick at which the
        // crossing happened, from the swept detector's bisection. The server only
        // honours it inside the window it observed for this crossing.
        if (fraction >= 0.0) {
            report.addProperty("tickDeltaMillis", Math.round(fraction * 50.0));
        }
        if (send(REPORT, report)) {
            sequence++;
        }
    }

    private boolean send(String key, JsonObject value) {
        if (!canSend()) {
            return false;
        }
        try {
            sender.sendConfig(new WolfConfigPayload(key, GSON.toJson(value)));
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean canSend() {
        if (!connected || sender == null) {
            return false;
        }
        try {
            return WolfNetwork.canSendConfig();
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            return false;
        }
    }

    private static JsonObject baseObject() {
        JsonObject object = new JsonObject();
        object.addProperty("protocol", PROTOCOL_VERSION);
        return object;
    }

    private static JsonObject parseObject(String value) {
        if (value == null || value.isBlank() || value.length() > 32767) {
            return null;
        }
        try {
            JsonElement parsed = JsonParser.parseString(value);
            if (!parsed.isJsonObject()) {
                return null;
            }
            JsonObject object = parsed.getAsJsonObject();
            return object.has("protocol") && integer(object, "protocol", -1) == PROTOCOL_VERSION
                ? object
                : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String unwrapJsonString(String value) {
        if (value == null || value.isBlank()) {
            return value;
        }
        try {
            JsonElement parsed = JsonParser.parseString(value);
            if (parsed.isJsonPrimitive() && parsed.getAsJsonPrimitive().isString()) {
                return parsed.getAsString();
            }
        } catch (RuntimeException ignored) {
        }
        return value;
    }

    private static int protocol(JsonObject object) {
        return integer(object, "protocol", -1);
    }

    private static String inferKey(JsonObject object) {
        if (object.has("geometry") || object.has("regions")) {
            return GEOMETRY;
        }
        if (object.has("serverTimeNanos")) {
            return PING;
        }
        if (object.has("clientTimeNanos") || object.has("rttMillis")) {
            return PONG;
        }
        if (object.has("runId") && (object.has("displayMillis") || object.has("officialMillis"))) {
            return RESULT;
        }
        if (object.has("accepted") || object.has("enabled") || object.has("ready")) {
            return READY;
        }
        if (object.has("disarm") || object.has("disarmed")) {
            return DISARM;
        }
        return null;
    }

    private static String text(JsonObject object, String field) {
        JsonElement value = object.get(field);
        return value == null || value.isJsonNull() || !value.isJsonPrimitive() ? null : value.getAsString();
    }

    private static int integer(JsonObject object, String field, int fallback) {
        try {
            JsonElement value = object.get(field);
            return value == null || value.isJsonNull() || !value.isJsonPrimitive() ? fallback : value.getAsInt();
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static long longValue(JsonObject object, String field, long fallback) {
        try {
            JsonElement value = object.get(field);
            return value == null || value.isJsonNull() || !value.isJsonPrimitive() ? fallback : value.getAsLong();
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static boolean booleanValue(JsonObject object, String field, boolean fallback) {
        try {
            JsonElement value = object.get(field);
            if (value == null || value.isJsonNull() || !value.isJsonPrimitive()) {
                return fallback;
            }
            if (value.getAsJsonPrimitive().isBoolean()) {
                return value.getAsBoolean();
            }
            String valueText = value.getAsString().trim().toLowerCase(Locale.ROOT);
            return "true".equals(valueText) || "1".equals(valueText) || "yes".equals(valueText);
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
