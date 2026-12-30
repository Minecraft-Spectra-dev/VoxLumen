package dev.voxlumen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;

/** A private integrated world's tick manager already exempts players and their mounts. */
final class OfflineWorld implements AutoCloseable {
    private Freeze freeze;

    private static final class Freeze {
        final IntegratedServer server;
        volatile boolean ready;
        volatile boolean localOnly;
        boolean observed; // client thread only
        private boolean owned; // server thread only

        Freeze(IntegratedServer server) {
            this.server = server;
        }

        void start() {
            var ticks = server.tickRateManager();
            if (server.isPublished() || ticks.isSprinting() || ticks.isSteppingForward()) {
                localOnly = true;
            } else if (!ticks.isFrozen()) {
                ticks.setFrozen(true);
                owned = true;
            }
            ready = true;
        }

        void stop() {
            var ticks = server.tickRateManager();
            if (owned && !localOnly && ticks.isFrozen()) ticks.setFrozen(false);
            owned = false;
        }
    }

    boolean update(Minecraft mc, boolean enabled) {
        var server = enabled ? mc.getSingleplayerServer() : null;
        if (server != null && (server.isPublished() || !server.isRunning())) server = null;
        if (freeze != null && server != freeze.server) close();
        if (server == null) return true;
        if (freeze == null) {
            freeze = new Freeze(server);
            server.execute(freeze::start);
        }
        if (!freeze.ready) return false;
        if (freeze.localOnly) return true;
        // Distinguish a packet still in flight from a later, deliberate /tick unfreeze.
        if (mc.level.tickRateManager().isFrozen()) {
            freeze.observed = true;
            return true;
        }
        if (freeze.observed) freeze.localOnly = true;
        return false;
    }

    boolean localOnly() {
        return freeze == null || freeze.localOnly;
    }

    @Override public void close() {
        var held = freeze;
        freeze = null;
        if (held != null && !held.server.isStopped()) held.server.execute(held::stop);
    }
}
