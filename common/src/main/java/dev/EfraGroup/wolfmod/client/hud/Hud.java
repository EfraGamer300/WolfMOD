package dev.EfraGroup.wolfmod.client.hud;

import dev.EfraGroup.wolfmod.client.GhostConfig;
import dev.EfraGroup.wolfmod.client.ServerInfoManager;
import dev.EfraGroup.wolfmod.client.TimeTrial.Timer;
import dev.EfraGroup.wolfmod.client.ghost.GhostManagerClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;

public class Hud {
    private static String displayTime = "00.000";

    private static final int BG = 0xE6121220;
    private static final int BORDER = 0xFF2E2847;
    private static final int TOP_SHINE = 0x24FFFFFF;
    private static final int ACCENT = 0xFFA020F0;
    private static final int ACCENT_DARK = 0xFF5B0BA6;
    private static final int TEXT_WHITE = 0xFFFFFFFF;
    private static final int TEXT_LABEL = 0xFF9A93B8;
    private static final int TEXT_MILLIS = 0xFFC084FC;
    private static final int LIVE_ON = 0xFFFF3B3B;
    private static final int LIVE_OFF = 0xFF5A1A1A;
    private static final int SWEEP = 0x66A020F0;
    private static final int SHADOW = 0x50000000;

    private static final String LABEL = "TEMPO DE VOLTA";
    private static final int PAD_X = 10;
    private static final int PAD_TOP = 7;
    private static final int PAD_BOTTOM = 8;
    private static final int ROW_GAP = 3;
    private static final int ACCENT_W = 3;
    private static final int SLIDE_H = 5;
    private static final int SEG_GAP = 2;
    private static final int DOT = 5;

    public static void updateTime(String time) {
        if (time.startsWith("00:")) {
            displayTime = time.substring(3);
        } else {
            displayTime = time;
        }
    }

    public static void render(DrawContext context, float tickDelta) {
        MinecraftClient client = MinecraftClient.getInstance();

        GhostConfig cfg = GhostConfig.get();
        if (!cfg.useTimeTrialTimer) {
            return;
        }
        if (client.player == null || client.options.hudHidden || !Timer.isRunning()
                || !ServerInfoManager.isOnWolfNetwork()) {
            return;
        }

        TextRenderer renderer = client.textRenderer;
        int fontHeight = renderer.fontHeight;

        // Live delta vs the reference lap (server checkpoint times), falling back to the
        // cached personal best while the comparison has not arrived.
        Long deltaMs = computeDeltaMillis();

        int dot = displayTime.lastIndexOf('.');
        String main = dot >= 0 ? displayTime.substring(0, dot) : displayTime;
        String millis = dot >= 0 ? displayTime.substring(dot) : "";

        int mainW = renderer.getWidth(main) + 1;
        int millisW = renderer.getWidth(millis);
        int timeW = mainW + millisW;

        int labelW = renderer.getWidth(LABEL);
        int labelRowW = DOT + 4 + labelW;

        // Delta slide bar (below the delta text): one segment per passed
        // checkpoint, coloured green (ahead) / red (behind) / yellow (tie).
        // Built purely from the local recording + reference checkpoint times,
        // so it needs no extra server data.
        java.util.List<Long> cpDeltas = java.util.Collections.emptyList();
        int totalCps = 0;
        try {
            dev.EfraGroup.wolfmod.client.TimeTrial.WolfTimingClient timing =
                    dev.EfraGroup.wolfmod.client.WolfClient.timing();
            if (timing != null) {
                cpDeltas = timing.checkpointDeltas();
                totalCps = timing.totalCheckpoints();
            }
        } catch (RuntimeException ignored) {
        }
        boolean showSlideBar = !cpDeltas.isEmpty();

        int contentW = Math.max(labelRowW, timeW);
        int extras = 1 + ACCENT_W + 1 + PAD_X + PAD_X + 1;
        int w = contentW + extras;
        int h = 1 + PAD_TOP + fontHeight + ROW_GAP + fontHeight
                + (deltaMs != null ? ROW_GAP + fontHeight : 0)
                + (showSlideBar ? ROW_GAP + SLIDE_H + 2 : 0)
                + PAD_BOTTOM + 1;

        int screenWidth = client.getWindow().getScaledWidth();
        int screenHeight = client.getWindow().getScaledHeight();

        int x = (screenWidth / 2) - (w / 2);
        int y = (int) (screenHeight * cfg.timeTrialTimerYPosition) - (h / 2);
        if (y < 0) y = 0;
        if (y + h > screenHeight) y = screenHeight - h;

        float scale = cfg.timeTrialTimerScale;
        int cx = x + w / 2;
        int cy = y + h / 2;
        context.getMatrices().push();
        context.getMatrices().translate(cx, cy, 0);
        context.getMatrices().scale(scale, scale, 1.0f);
        context.getMatrices().translate(-cx, -cy, 0);

        int bgAlpha = (int) (cfg.timeTrialTimerBackgroundOpacity * 255.0f);
        if (bgAlpha < 0) bgAlpha = 0;
        if (bgAlpha > 255) bgAlpha = 255;
        int bgColor = (bgAlpha << 24) | 0x121220;

        context.fill(x - 2, y - 2, x + w + 2, y + h + 2, SHADOW);
        context.fill(x, y, x + w, y + h, bgColor);

        context.fill(x, y, x + w, y + 1, BORDER);
        context.fill(x, y + h - 1, x + w, y + h, BORDER);
        context.fill(x, y, x + 1, y + h, BORDER);
        context.fill(x + w - 1, y, x + w, y + h, BORDER);

        context.fill(x + 1, y + 1, x + w - 1, y + 2, TOP_SHINE);

        int accentX = x + 1;
        int accentTop = y + 1;
        int accentBottom = y + h - 1;
        int accentMid = accentTop + (accentBottom - accentTop) / 2;
        context.fill(accentX, accentTop, accentX + ACCENT_W, accentMid, ACCENT);
        context.fill(accentX, accentMid, accentX + ACCENT_W, accentBottom, ACCENT_DARK);

        // A animação é visual; o tempo do cronômetro continua monotônico no Timer.
        long now = System.nanoTime() / 1_000_000L;
        int sweepLen = 14;
        int sweepRange = Math.max(1, w - 2 - sweepLen);
        int sweepX = x + 1 + (int) ((now / 6) % sweepRange);
        context.fill(sweepX, y + h - 3, sweepX + sweepLen, y + h - 2, SWEEP);

        int contentX = x + 1 + ACCENT_W + 1 + PAD_X;

        boolean live = (now / 500) % 2 == 0;
        int labelY = y + 1 + PAD_TOP;
        int dotY = labelY + (fontHeight - DOT) / 2;
        context.fill(contentX, dotY, contentX + DOT, dotY + DOT, live ? LIVE_ON : LIVE_OFF);
        context.drawText(renderer, LABEL, contentX + DOT + 4, labelY, TEXT_LABEL, true);

        int timeY = labelY + fontHeight + ROW_GAP;
        int timeX = contentX + (contentW - timeW) / 2;

        context.drawText(renderer, main, timeX, timeY, TEXT_WHITE, true);
        context.drawText(renderer, main, timeX + 1, timeY, TEXT_WHITE, false);
        if (!millis.isEmpty()) {
            context.drawText(renderer, millis, timeX + mainW, timeY, TEXT_MILLIS, true);
        }

        // Delta vs the reference lap: "-" when ahead (green), "+" when behind (red), "=" ties.
        if (deltaMs != null) {
            String deltaText;
            int deltaColor;
            if (deltaMs > 0L) {
                deltaText = "-" + formatMillis(deltaMs);
                deltaColor = 0xFF00FF00;
            } else if (deltaMs < 0L) {
                deltaText = "+" + formatMillis(-deltaMs);
                deltaColor = 0xFFFF4040;
            } else {
                deltaText = "=" + formatMillis(0L);
                deltaColor = 0xFFFFFF00;
            }
            int deltaW = renderer.getWidth(deltaText);
            int deltaY = timeY + fontHeight + ROW_GAP;
            context.drawText(renderer, deltaText, contentX + (contentW - deltaW) / 2, deltaY, deltaColor, true);
        }

        // Delta slide bar: segments for each passed checkpoint (of totalCps),
        // plus a dim slot for the finish. Green = ahead, red = behind, yellow = tie.
        if (showSlideBar) {
            int barY = (deltaMs != null ? timeY + fontHeight + ROW_GAP + fontHeight : timeY + fontHeight) + ROW_GAP + 1;
            // Fixed slot count (checkpoints + finish) so segment widths don't
            // reflow mid-lap when the last checkpoint lands.
            int slots = totalCps > 0 ? totalCps + 1 : cpDeltas.size() + 1;
            int barX = contentX;
            int segW = Math.max(6, (contentW - (slots - 1) * SEG_GAP) / Math.max(1, slots));
            for (int i = 0; i < slots; i++) {
                int sx = barX + i * (segW + SEG_GAP);
                int color;
                Long d = i < cpDeltas.size() ? cpDeltas.get(i) : null;
                if (d == null) {
                    color = 0xFF3A3550; // not passed yet / no reference
                } else if (d > 0L) {
                    color = 0xFF00E676;
                } else if (d < 0L) {
                    color = 0xFFFF5252;
                } else {
                    color = 0xFFFFEB3B;
                }
                context.fill(sx, barY, sx + segW, barY + SLIDE_H, color);
            }
        }

        context.getMatrices().pop();
    }

    /** Delta in millis (reference - local) for the lap in progress, or {@code null}. */
    private static Long computeDeltaMillis() {
        try {
            dev.EfraGroup.wolfmod.client.TimeTrial.WolfTimingClient timing =
                    dev.EfraGroup.wolfmod.client.WolfClient.timing();
            if (timing != null) {
                Long delta = timing.currentDeltaMillis();
                if (delta != null) {
                    return delta;
                }
            }
        } catch (RuntimeException ignored) {
        }
        // Fallback: the cached personal best, while the server reference has not arrived.
        try {
            String trackId = dev.EfraGroup.wolfmod.client.WolfClient.timing().currentTrackId();
            long best = GhostManagerClient.cachedBestMillis(trackId);
            if (best > 0L) {
                return best - Timer.getElapsedMillis();
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    private static String formatMillis(long ms) {
        long minutes = ms / 60_000L;
        long seconds = (ms % 60_000L) / 1_000L;
        long millis = ms % 1_000L;
        if (minutes > 0) {
            return String.format(java.util.Locale.ROOT, "%d:%02d.%03d", minutes, seconds, millis);
        }
        return String.format(java.util.Locale.ROOT, "%02d.%03d", seconds, millis);
    }
}
