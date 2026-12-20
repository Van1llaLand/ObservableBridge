package ru.moonlightproject.dev;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

final class ObservableWire {
    static final String IN = "observable:channel-c2s";
    static final String OUT = "observable:channel-s2c";
    private static final String C2S = "observable.net.C2SPacket$";
    private static final String S2C = "observable.net.S2CPacket$";
    private static final int PART_BYTES = 30_000;

    record Request(boolean availability, int seconds, boolean sample, Teleport teleport) {}
    record Teleport(String dimension, boolean isEntity, int entityId, int x, int y, int z) {}
    record Trace(String className, String methodName, List<Trace> children, int count) {
        static Trace empty() {
            return new Trace("", "", List.of(), 0);
        }
    }

    record Row(String world, int x, int y, int z, int entityId, String type, long nanos, int calls, Trace traces) {
        Row(String world, int x, int y, int z, int entityId, String type, long nanos, int calls) {
            this(world, x, y, z, entityId, type, nanos, calls, Trace.empty());
        }
    }

    record Diagnostics(String user, long start, long duration, String minecraftVersion, String modLoader,
                       String observableVersion, String systemReport, String mods) {}

    static Request request(byte[] packet) throws IOException {
        if (packet.length > 512) throw new IOException("Oversized Observable request");
        Reader envelope = unwrapByteArray(packet);
        int nameLength = envelope.length(100);
        String name = new String(envelope.bytes(nameLength), StandardCharsets.UTF_8);
        boolean availability = name.equals(C2S + "RequestAvailability");
        boolean profile = name.equals(C2S + "InitTPSProfile");
        boolean teleport = name.equals(C2S + "RequestTeleport");
        if (!availability && !profile && !teleport) {
            String safeName = name.replaceAll("[^A-Za-z0-9_.$]", "?");
            throw new IOException("Unknown Observable request type (remaining=" + envelope.remaining()
                + "): " + safeName);
        }
        byte[] compressed = envelope.bytes(envelope.length(512));
        if (envelope.remaining() != 0) throw new IOException("Trailing request bytes");
        byte[] payload;
        try (GZIPInputStream input = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            payload = input.readNBytes(teleport ? 513 : 65);
        }
        if (payload.length > (teleport ? 512 : 64)) throw new IOException("Oversized inflated request");
        if (availability) {
            if (payload.length != 0) throw new IOException("Unexpected availability body");
            return new Request(true, 0, false, null);
        }
        if (teleport) return new Request(false, 0, false, parseTeleport(payload));

        Reader reader = new Reader(payload);
        int seconds = 0;
        boolean sample = false;
        while (reader.remaining() > 0) {
            switch ((int) reader.varint()) {
                case 8 -> {
                    long duration = reader.varint();
                    if (duration < 1 || duration > 60) throw new IOException("Invalid profiling duration");
                    seconds = (int) duration;
                }
                case 16 -> sample = reader.varint() != 0;
                default -> throw new IOException("Unknown profiling field");
            }
        }
        if (seconds == 0) throw new IOException("Missing duration");
        return new Request(false, seconds, sample, null);
    }

    static boolean isTeleportRequest(byte[] packet) {
        try {
            Reader envelope = unwrapByteArray(packet);
            int nameLength = envelope.length(100);
            return new String(envelope.bytes(nameLength), StandardCharsets.UTF_8)
                .equals(C2S + "RequestTeleport");
        } catch (IOException malformed) {
            return false;
        }
    }

    private static Teleport parseTeleport(byte[] payload) throws IOException {
        Reader reader = new Reader(payload);
        String dimension = null;
        Boolean isEntity = null;
        int entityId = 0;
        int x = 0;
        int y = 0;
        int z = 0;
        boolean hasEntityId = false;
        boolean hasX = false;
        boolean hasY = false;
        boolean hasZ = false;
        while (reader.remaining() > 0) {
            long tag = reader.varint();
            if (tag == 0) throw new IOException("Invalid teleport field");
            int field = (int) (tag >>> 3);
            int wireType = (int) (tag & 7);
            switch (field) {
                case 1 -> {
                    if (wireType != 2 || dimension != null) throw new IOException("Invalid duplicate teleport dimension field");
                    dimension = new String(reader.bytes(reader.length(100)), StandardCharsets.UTF_8);
                }
                case 2 -> {
                    if (wireType != 0 || isEntity != null) throw new IOException("Invalid duplicate teleport target field");
                    long value = reader.varint();
                    if (value != 0 && value != 1) throw new IOException("Invalid teleport target kind");
                    isEntity = value != 0;
                }
                case 3, 4, 5, 6 -> {
                    if (wireType != 0) throw new IOException("Invalid teleport coordinate field");
                    if ((field == 3 && hasEntityId) || (field == 4 && hasX) || (field == 5 && hasY) || (field == 6 && hasZ)) {
                        throw new IOException("Duplicate teleport coordinate field");
                    }
                    long value = reader.varint();
                    if (value < -30_000_000L || value > 30_000_000L) throw new IOException("Teleport target out of range");
                    if (field == 3) { entityId = (int) value; hasEntityId = true; }
                    if (field == 4) { x = (int) value; hasX = true; }
                    if (field == 5) { y = (int) value; hasY = true; }
                    if (field == 6) { z = (int) value; hasZ = true; }
                }
                default -> reader.skip(wireType);
            }
        }
        if (dimension == null || dimension.isBlank() || isEntity == null || !dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) {
            throw new IOException("Missing or invalid teleport target");
        }
        // Protobuf omits scalar fields whose value is zero; absent coordinates therefore mean zero.
        if (isEntity && (!hasEntityId || entityId <= 0)) throw new IOException("Invalid entity id");
        if (!isEntity && hasEntityId && entityId != 0) throw new IOException("Block teleport cannot include an entity id");
        return new Teleport(dimension, isEntity, entityId, x, y, z);
    }

    private static Reader unwrapByteArray(byte[] packet) throws IOException {
        Reader outer = new Reader(packet);
        long length = outer.varint();
        if (length >= 0 && length == outer.remaining()) {
            return new Reader(outer.bytes((int) length));
        }
        return new Reader(packet);
    }

    static List<byte[]> availability(boolean allowed) throws IOException {
        Writer body = new Writer();
        // A top-level kotlinx.serialization ProtoBuf enum is its bare ordinal.
        body.varint(allowed ? 0 : 1);
        return frame("Availability", body);
    }

    static List<byte[]> started(long endMillis) throws IOException {
        Writer body = new Writer();
        body.number(1, endMillis);
        return frame("ProfilingStarted", body);
    }

    static List<byte[]> signal(String type) throws IOException {
        return frame(type, new Writer());
    }

    static List<byte[]> result(List<Row> rows, int ticks) throws IOException {
        return result(rows, ticks, null, Trace.empty());
    }

    static List<byte[]> result(List<Row> rows, int ticks, String link, Trace traces) throws IOException {
        Writer result = new Writer();
        Writer data = new Writer();
        writeGroups(data, 1, rows, true);
        writeGroups(data, 2, rows, false);
        if (traces.count() > 0) data.message(3, writeTrace(traces));
        data.number(4, ticks);
        result.message(1, data);
        if (link != null && !link.isBlank()) result.string(2, link);
        return frame("ProfilingResult", result);
    }

    static byte[] reportJson(List<Row> rows, int ticks, Trace traces, Diagnostics diagnostics) {
        int initialCapacity = (int) Math.min(1_048_576L, Math.max(256L, (long) rows.size() * 128L));
        StringBuilder json = new StringBuilder(initialCapacity);
        json.append("{\"data\":{\"entities\":");
        appendGroupsJson(json, rows, true);
        json.append(",\"blocks\":");
        appendGroupsJson(json, rows, false);
        json.append(",\"traces\":");
        appendTraceJson(json, traces);
        json.append(",\"ticks\":").append(ticks).append("},\"diagnostics\":{");
        json.append("\"user\":");
        if (diagnostics.user() == null) json.append("null");
        else appendJsonString(json, diagnostics.user());
        json.append(",\"start\":").append(diagnostics.start())
            .append(",\"duration\":").append(diagnostics.duration())
            .append(",\"minecraftVersion\":");
        appendJsonString(json, diagnostics.minecraftVersion());
        json.append(",\"modLoader\":");
        appendJsonString(json, diagnostics.modLoader());
        json.append(",\"observableVersion\":");
        appendJsonString(json, diagnostics.observableVersion());
        json.append(",\"additionalDiagnostics\":{\"System Report\":");
        appendJsonString(json, diagnostics.systemReport());
        json.append(",\"Mods\":");
        appendJsonString(json, diagnostics.mods());
        json.append("}}}");
        return json.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void writeGroups(Writer data, int field, List<Row> rows, boolean entities) {
        Map<String, Writer> worlds = new LinkedHashMap<>();
        for (Row row : rows) {
            if ((row.entityId() >= 0) != entities) continue;
            Writer value = worlds.computeIfAbsent(row.world(), world -> {
                Writer mapEntry = new Writer();
                mapEntry.string(1, world);
                return mapEntry;
            });
            Writer entry = new Writer();
            if (entities) entry.number(1, row.entityId());
            Writer position = new Writer();
            position.number(1, row.x());
            position.number(2, row.y());
            position.number(3, row.z());
            entry.message(2, position);
            entry.string(3, row.type());
            entry.fixedDouble(4, row.nanos() / (double) row.calls());
            entry.number(5, row.calls());
            entry.message(6, writeTrace(row.traces()));
            value.message(2, entry);
        }
        for (Writer world : worlds.values()) {
            data.message(field, world);
        }
    }

    private static Writer writeTrace(Trace trace) {
        Writer encoded = new Writer();
        encoded.string(1, trace.className());
        encoded.string(2, trace.methodName());
        for (Trace child : trace.children()) encoded.message(3, writeTrace(child));
        encoded.number(4, trace.count());
        return encoded;
    }

    private static void appendGroupsJson(StringBuilder json, List<Row> rows, boolean entities) {
        Set<String> worlds = new LinkedHashSet<>();
        for (Row row : rows) {
            if ((row.entityId() >= 0) == entities) worlds.add(row.world());
        }
        json.append('{');
        boolean firstWorld = true;
        for (String world : worlds) {
            if (!firstWorld) json.append(',');
            firstWorld = false;
            appendJsonString(json, world);
            json.append(":[");
            boolean firstRow = true;
            for (Row row : rows) {
                if ((row.entityId() >= 0) != entities || !row.world().equals(world)) continue;
                if (!firstRow) json.append(',');
                firstRow = false;
                json.append('{');
                if (entities) json.append("\"entityId\":").append(row.entityId()).append(',');
                json.append("\"position\":{\"x\":").append(row.x())
                    .append(",\"y\":").append(row.y())
                    .append(",\"z\":").append(row.z()).append("},\"type\":");
                appendJsonString(json, row.type());
                json.append(",\"rate\":").append(row.nanos() / (double) row.calls())
                    .append(",\"ticks\":").append(row.calls()).append(",\"traces\":");
                appendTraceJson(json, row.traces());
                json.append('}');
            }
            json.append(']');
        }
        json.append('}');
    }

    private static void appendTraceJson(StringBuilder json, Trace trace) {
        json.append("{\"className\":");
        appendJsonString(json, trace.className());
        json.append(",\"methodName\":");
        appendJsonString(json, trace.methodName());
        json.append(",\"children\":[");
        for (int i = 0; i < trace.children().size(); i++) {
            if (i > 0) json.append(',');
            appendTraceJson(json, trace.children().get(i));
        }
        json.append("],\"count\":").append(trace.count()).append('}');
    }

    private static void appendJsonString(StringBuilder json, String value) {
        json.append('"');
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            switch (character) {
                case '"' -> json.append("\\\"");
                case '\\' -> json.append("\\\\");
                case '\b' -> json.append("\\b");
                case '\f' -> json.append("\\f");
                case '\n' -> json.append("\\n");
                case '\r' -> json.append("\\r");
                case '\t' -> json.append("\\t");
                default -> {
                    if (character < 0x20) {
                        json.append("\\u");
                        String hex = Integer.toHexString(character);
                        json.append("0".repeat(4 - hex.length())).append(hex);
                    } else {
                        json.append(character);
                    }
                }
            }
        }
        json.append('"');
    }

    private static List<byte[]> frame(String type, Writer message) throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            message.bytes.writeTo(gzip);
        }
        Writer envelope = new Writer();
        envelope.fieldBytes((S2C + type).getBytes(StandardCharsets.UTF_8));
        envelope.fieldBytes(compressed.toByteArray());
        byte[] payload = envelope.bytes.toByteArray();
        List<byte[]> packets = new ArrayList<>();
        int count = (payload.length + PART_BYTES - 1) / PART_BYTES;
        for (int part = 0; part < count; part++) {
            ByteArrayOutputStream packet = new ByteArrayOutputStream();
            if (count == 1) packet.write(3);
            else if (part == 0) {
                packet.write(0);
                for (int shift = 24; shift >= 0; shift -= 8) packet.write(count >>> shift);
            } else packet.write(part == count - 1 ? 2 : 1);
            int start = part * PART_BYTES;
            packet.write(payload, start, Math.min(PART_BYTES, payload.length - start));
            Writer transport = new Writer();
            // Bukkit's sendPluginMessage bypasses Architectury's BYTE_ARRAY codec.
            transport.fieldBytes(packet.toByteArray());
            packets.add(transport.bytes.toByteArray());
        }
        return packets;
    }

    private static final class Writer {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        void varint(long value) {
            while ((value & ~127L) != 0) {
                this.bytes.write((int) value & 127 | 128);
                value >>>= 7;
            }
            this.bytes.write((int) value);
        }

        void number(int field, long value) {
            this.varint(field << 3);
            this.varint(value);
        }

        void fieldBytes(byte[] value) {
            this.varint(value.length);
            this.bytes.writeBytes(value);
        }

        void string(int field, String value) {
            this.varint(field << 3 | 2);
            this.fieldBytes(value.getBytes(StandardCharsets.UTF_8));
        }

        void message(int field, Writer value) {
            this.varint(field << 3 | 2);
            this.fieldBytes(value.bytes.toByteArray());
        }

        void fixedDouble(int field, double value) {
            this.varint(field << 3 | 1);
            long bits = Double.doubleToRawLongBits(value);
            for (int shift = 0; shift < 64; shift += 8) this.bytes.write((int) (bits >>> shift));
        }
    }

    private static final class Reader {
        final byte[] data;
        int offset;

        Reader(byte[] data) {
            this.data = data;
        }

        int remaining() {
            return this.data.length - this.offset;
        }

        long varint() throws IOException {
            long result = 0;
            for (int shift = 0; shift < 64 && this.remaining() > 0; shift += 7) {
                int next = this.data[this.offset++] & 255;
                if (shift == 63 && next > 1) break;
                result |= (long) (next & 127) << shift;
                if (next < 128) return result;
            }
            throw new IOException("Invalid varint");
        }

        int length(int max) throws IOException {
            long length = this.varint();
            if (length < 0 || length > max || length > this.remaining()) throw new IOException("Invalid payload length");
            return (int) length;
        }

        void skip(int wireType) throws IOException {
            int count = switch (wireType) {
                case 0 -> { this.varint(); yield 0; }
                case 1 -> 8;
                case 2 -> this.length(this.remaining());
                case 5 -> 4;
                default -> throw new IOException("Invalid protobuf wire type");
            };
            if (count > this.remaining()) throw new IOException("Truncated protobuf field");
            this.offset += count;
        }

        byte[] bytes(int size) {
            byte[] result = java.util.Arrays.copyOfRange(this.data, this.offset, this.offset + size);
            this.offset += size;
            return result;
        }
    }
}
