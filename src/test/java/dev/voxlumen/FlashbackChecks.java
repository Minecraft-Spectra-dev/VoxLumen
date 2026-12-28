package dev.voxlumen;

/** Exercise the optional API shape without loading a replay server or graphics device. */
final class FlashbackChecks {
    public static final class Host {
        static Server replay;
        public static Export EXPORT_JOB;
        public static Server getReplayServer() { return replay; }
        public static boolean isExporting() { return EXPORT_JOB != null && EXPORT_JOB.running; }
    }

    public static final class Server {
        double tick;
        public boolean replayPaused;
        public double getPartialReplayTick() { return tick; }
    }

    public record Settings(double framerate) {}

    public static final class Export {
        boolean running;
        double tick;
        public double getCurrentTickDouble() { return tick; }
        public Settings getSettings() { return new Settings(60); }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    static void run() throws Exception {
        var clock = new Flashback(Host.class);
        check(!clock.beginFrame() && !clock.directPresentation() && clock.frameMillis() == 0,
                "Recording must preserve normal presentation and timing");
        var server = Host.replay = new Server();
        check(clock.beginFrame(), "Entering replay must invalidate history");
        server.tick = .5;
        check(!clock.beginFrame(), "Continuous playback should keep history");
        server.replayPaused = true;
        check(!clock.beginFrame() && !clock.beginFrame(), "Paused replay should converge");
        server.tick++;
        check(clock.beginFrame(), "A one-tick paused seek must invalidate history");
        server.replayPaused = false;
        server.tick--;
        check(clock.beginFrame(), "Rewind must discard future frames");
        server.tick += 40;
        check(clock.beginFrame(), "A forward jump must invalidate history");

        var job = Host.EXPORT_JOB = new Export();
        check(!clock.beginFrame() && !clock.directPresentation(), "A queued export should not change playback");
        job.running = true;
        check(clock.beginFrame() && clock.directPresentation(), "Offscreen export must bypass frame generation");
        check(Math.abs(clock.frameMillis() - 1000f / 60) < 1e-4, "Upscaler must use output FPS");
        for (int i = 0; i < 60; i++) {
            check(!clock.beginFrame() && clock.outputNanos() == 0, "Warmup must not advance exposure");
        }
        for (int i = 1; i <= 60; i++) {
            job.tick += i < 30 ? .25 : 20;
            check(!clock.beginFrame() && clock.outputNanos() == Math.round(i * 1e9 / 60),
                    "Export frame spacing must be independent of playback speed");
        }
        var next = Host.EXPORT_JOB = new Export();
        next.running = true;
        next.tick = job.tick;
        check(clock.beginFrame() && clock.outputNanos() == 0, "Queued exports must start with fresh history");
        Host.EXPORT_JOB = null;
        check(clock.beginFrame() && !clock.directPresentation() && clock.frameMillis() == 0,
                "Leaving export must restore presentation and real-time upscaling");
        Host.replay = null;
        check(clock.beginFrame() && !clock.beginFrame(), "Leaving replay must flush history once");
    }
}
