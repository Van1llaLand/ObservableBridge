package ru.moonlightproject.dev;

import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

final class ObservableClientFixture {
    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2 || args.length == 2 && !args[1].equals("--verify")) {
            throw new IllegalArgumentException("Expected a fixture directory and optional --verify");
        }
        Path directory = Path.of(args[0]);
        if (args.length > 1) {
            var availability = ObservableWire.request(Files.readAllBytes(directory.resolve("availability.req")));
            var init = ObservableWire.request(Files.readAllBytes(directory.resolve("init.req")));
            if (!availability.availability() || init.availability() || init.seconds() != 3 || !init.sample()) {
                throw new AssertionError("Client requests did not match server protocol");
            }
            System.out.println("PASS server decoded client availability and sampled start requests");
            return;
        }

        Files.createDirectories(directory);
        var rows = new ArrayList<ObservableWire.Row>();
        rows.add(new ObservableWire.Row("minecraft:overworld", -20, 64, 30, 7, "minecraft:villager", 900, 2));
        var random = new Random(421);
        for (int i = 0; i < 10_000; i++) {
            rows.add(new ObservableWire.Row("minecraft:the_nether", i, 1, -3, -1,
                "fixture:" + new UUID(random.nextLong(), random.nextLong()), 20, 1));
        }
        var traces = new ObservableWire.Trace("Fixture", "sample", List.of(new ObservableWire.Trace("Tick", "run", List.of(), 3)), 12);
        var frames = ObservableWire.result(rows, 60, "https://observable.tas.sh/profile/fixture", traces);
        if (frames.size() < 3) throw new AssertionError("Missing fragmented profile");
        try (var data = new DataOutputStream(Files.newOutputStream(directory.resolve("frames.bin")))) {
            var packets = new ArrayList<byte[]>();
            packets.addAll(ObservableWire.availability(true));
            packets.addAll(ObservableWire.availability(false));
            packets.addAll(ObservableWire.started(142_857));
            packets.addAll(ObservableWire.signal("ProfilingCompleted"));
            packets.addAll(ObservableWire.signal("ProfilerInactive"));
            packets.addAll(ObservableWire.result(List.of(), 2));
            packets.addAll(frames);
            for (byte[] packet : packets) {
                data.writeInt(packet.length);
                data.write(packet);
            }
        }
        System.out.println("Recorded " + frames.size() + " ordered report fragments");
    }
}
