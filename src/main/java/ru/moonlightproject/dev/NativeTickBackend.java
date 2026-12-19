package ru.moonlightproject.dev;

import java.util.UUID;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import ru.moonlightproject.dev.exoleaf.profiler.TickKind;
import ru.moonlightproject.dev.exoleaf.profiler.TickProfiler;
import ru.moonlightproject.dev.exoleaf.profiler.TickProfilers;

final class NativeTickBackend implements TickBackend {
    private final TickProfilers profilers;
    private final Plugin plugin;

    static TickBackend find(Plugin plugin) {
        return TickProfilers.find().<TickBackend>map(profilers -> new NativeTickBackend(profilers, plugin)).orElse(null);
    }

    private NativeTickBackend(TickProfilers profilers, Plugin plugin) {
        this.profilers = profilers;
        this.plugin = plugin;
    }

    @Override
    public Runnable register(Measurements measurements) {
        var registration = this.profilers.register(this.plugin, new TickProfiler() {
            @Override
            public void onTickStart(TickKind kind, World world, int x, int y, int z, String type, int id, UUID uuid) {
                if (kind != TickKind.CHUNK) measurements.onTickStart(world, x, y, z, type, id, uuid);
            }

            @Override
            public void onTickEnd(TickKind kind, World world, int x, int y, int z, String type, int id, UUID uuid,
                                  long elapsed) {
                if (kind != TickKind.CHUNK) measurements.onTickEnd(world, x, y, z, type, id, uuid, elapsed);
            }
        });
        return registration::close;
    }
}
