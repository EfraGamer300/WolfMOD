package dev.EfraGroup.wolfmod.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.MinecraftClient;

/**
 * Client-side settings for the ghost visuals.
 *
 * <p>Kept separate from the radio settings: this is about how the personal best is drawn, and
 * a corrupt or missing file here must not stop the timing protocol from working.
 */
public final class GhostConfig {

    /** Default ARGB for the PB line: yellow. */
    private static final int DEFAULT_LINE_COLOR = 0xFFFFFF00;

    private static final Path CONFIG_PATH =
            Path.of("config", "wolfmod", "ghost.json");

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** Draw the personal best trajectory on the ground. */
    public boolean renderLine = true;

    /** ARGB colour of that trajectory. */
    public int lineColor = DEFAULT_LINE_COLOR;

    /** Boat shown for the ghost; other boat types are selectable from config. */
    public String ghostBoatType = "oak";

    /** Opacity of the ghost (boat + player), 0.0–1.0. */
    public float ghostOpacity = 0.5f;

    /** Render the ghost player model. */
    public boolean ghostPlayerVisible = true;

    /** Enable the Time Trial timer HUD. */
    public boolean useTimeTrialTimer = true;

    /** Y position of the timer HUD (0.0 = top, 1.0 = bottom). */
    public float timeTrialTimerYPosition = 0.85f;

    /** Scale of the timer HUD. */
    public float timeTrialTimerScale = 1.0f;

    /** Opacity of the timer HUD background (0.0–1.0). */
    public float timeTrialTimerBackgroundOpacity = 0.7f;

    /**
     * Manual offset in ticks (user-set in YACL). NEVER overwritten by the
     * auto-calibration: the effective playback offset is
     * {@code autoOffsetTicks + ghostPlaybackOffset}, computed by
     * {@link #effectivePlaybackOffsetTicks(int)}.
     */
    public int ghostPlaybackOffset = 0;

    /** Auto-calibrated offset in ticks (EWMA of RTT/2), persisted for reuse. */
    public int ghostAutoOffsetTicks = 0;

    /** Manual trim (ticks) applied ON TOP of the auto-calibrated offset. */
    public int ghostOffsetTrim = 0;

    /** Render the personal best ghost player. */
    public boolean renderPersonalBestGhost = true;

    /** Render the personal best ground line. */
    public boolean renderPersonalBestLine = true;

    private static GhostConfig instance;

    private GhostConfig() {
    }

    public static synchronized GhostConfig get() {
        if (instance == null) {
            instance = load();
        }
        return instance;
    }

    /** Re-reads the file, used by the config screen after an edit. */
    public static synchronized void reload() {
        instance = load();
    }

    private static GhostConfig load() {
        try {
            Path path = configPath();
            if (path != null && Files.isRegularFile(path)) {
                GhostConfig loaded = GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), GhostConfig.class);
                if (loaded != null) {
                    loaded.validate();
                    return loaded;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Fall through to defaults; a bad config must not break ghost rendering.
        }
        GhostConfig fallback = new GhostConfig();
        fallback.validate();
        return fallback;
    }

    private static final java.util.concurrent.ExecutorService WRITER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "wolfmod-ghost-config");
                t.setDaemon(true);
                return t;
            });

    /**
     * Writes the current values back to disk, asynchronously. The JSON
     * snapshot is taken NOW (under the lock, so no half-mutated state); only
     * the file I/O moves to the writer thread. Called from hot paths (every
     * pong) where a synchronous write hitched the client tick.
     */
    public synchronized void save() {
        Path path = configPath();
        if (path == null) {
            return;
        }
        String json = GSON.toJson(this);
        WRITER.execute(() -> {
            try {
                Files.createDirectories(path.getParent());
                Files.writeString(path, json, StandardCharsets.UTF_8);
            } catch (IOException | RuntimeException ignored) {
                // Non-fatal: the in-memory values still apply for this session.
            }
        });
    }

    public void validate() {
        // Single source of truth for the line flag: renderPersonalBestLine.
        // Old configs may carry a divergent legacy renderLine mirror.
        this.renderLine = this.renderPersonalBestLine;
        if (this.ghostBoatType == null || this.ghostBoatType.isBlank()) {
            this.ghostBoatType = "oak";
        }
        // Clamp, don't reset: a hand-edited 1.2 should become 1.0, not jump
        // back to the default and confuse the user.
        this.timeTrialTimerYPosition = Math.max(0.0f, Math.min(1.0f, this.timeTrialTimerYPosition));
        if (this.timeTrialTimerScale <= 0.0f || !Float.isFinite(this.timeTrialTimerScale)) {
            this.timeTrialTimerScale = 1.0f;
        } else {
            // Upper bound: an unbounded scale blew the HUD panel across the screen.
            this.timeTrialTimerScale = Math.min(4.0f, this.timeTrialTimerScale);
        }
        this.timeTrialTimerBackgroundOpacity =
                Math.max(0.0f, Math.min(1.0f, this.timeTrialTimerBackgroundOpacity));
        this.ghostPlaybackOffset = clampOffset(this.ghostPlaybackOffset);
        this.ghostAutoOffsetTicks = clampOffset(this.ghostAutoOffsetTicks);
        this.ghostOffsetTrim = clampOffset(this.ghostOffsetTrim);
        this.ghostOpacity = Math.max(0.0f, Math.min(1.0f, this.ghostOpacity));
    }

    /** Alpha channel (0x00–0xFF) for the ghost, derived from {@link #ghostOpacity}. */
    public int ghostOpacityAlpha() {
        return (int) (this.ghostOpacity * 255.0f) << 24;
    }

    /** Clamps a ghost offset in ticks to a sane range (auto calibration safety). */
    public static int clampOffset(int ticks) {
        return Math.max(-400, Math.min(400, ticks));
    }

    /**
     * Effective playback offset: manual (YACL) + trim on top of the
     * auto-calibrated part. The auto part is passed in because the live
     * EWMA lives in WolfTimingClient; {@code autoTicks <= 0} falls back to
     * the persisted {@link #ghostAutoOffsetTicks}.
     */
    public int effectivePlaybackOffsetTicks(int autoTicks) {
        int auto = autoTicks > 0 ? autoTicks : this.ghostAutoOffsetTicks;
        return clampOffset(auto + this.ghostPlaybackOffset + this.ghostOffsetTrim);
    }

    private static Path configPath() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.runDirectory == null) {
            return null;
        }
        return client.runDirectory.toPath().resolve(CONFIG_PATH);
    }
}