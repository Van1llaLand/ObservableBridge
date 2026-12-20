package ru.moonlightproject.dev;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class ObservableWireTest {
    // Observable 5.4.4 RequestAvailability, wrapped as observed at the Bukkit listener.
    private static final String CLIENT_AVAILABILITY_HEX =
        "422c6f627365727661626c652e6e65742e4332535061636b65742452657175657374417661696c6162696c697479"
            + "141f8b08000000000000ff03000000000000000000";

    public static void main(String[] args) throws Exception {
        byte[] clientAvailability = ObservableClientEmulator.encodeRequest(
            "observable.net.C2SPacket$RequestAvailability", new byte[0]);
        check(clientAvailability.length == 66, "Observable codec envelope must be 66 bytes");
        byte[] pluginMessage = ObservableClientEmulator.withLengthPrefix(clientAvailability);
        check(pluginMessage.length == 67, "availability packet must be 67 bytes at the plugin listener");
        check(Arrays.equals(pluginMessage, HexFormat.of().parseHex(CLIENT_AVAILABILITY_HEX)),
            "client availability packet hex differs");

        ObservableWire.Request request = ObservableWire.request(pluginMessage);
        check(request.availability() && request.seconds() == 0 && !request.sample(),
            "availability request was not decoded");
        check(ObservableWire.request(clientAvailability).availability(),
            "unwrapped client codec payload was not decoded");

        byte[] profileBody = new byte[] { 8, 30, 16, 1 };
        byte[] clientProfile = ObservableClientEmulator.withLengthPrefix(
            ObservableClientEmulator.encodeRequest("observable.net.C2SPacket$InitTPSProfile", profileBody));
        ObservableWire.Request profile = ObservableWire.request(clientProfile);
        check(!profile.availability() && profile.seconds() == 30 && profile.sample(),
            "profile request was not decoded");

        byte[] teleportBody = new byte[] { 10, 19,
            'm', 'i', 'n', 'e', 'c', 'r', 'a', 'f', 't', ':', 'o', 'v', 'e', 'r', 'w', 'o', 'r', 'l', 'd',
            16, 0, 24, 0, 32, 34, 40, 64, 48, 99 };
        byte[] clientTeleport = ObservableClientEmulator.withLengthPrefix(
            ObservableClientEmulator.encodeRequest("observable.net.C2SPacket$RequestTeleport", teleportBody));
        ObservableWire.Teleport teleport = ObservableWire.request(clientTeleport).teleport();
        check(teleport != null && !teleport.isEntity() && teleport.dimension().equals("minecraft:overworld")
                && teleport.x() == 34 && teleport.y() == 64 && teleport.z() == 99,
            "profile teleport request was not decoded");
        byte[] originBody = new byte[] { 10, 19,
            'm', 'i', 'n', 'e', 'c', 'r', 'a', 'f', 't', ':', 'o', 'v', 'e', 'r', 'w', 'o', 'r', 'l', 'd',
            16, 0 };
        ObservableWire.Teleport origin = ObservableWire.request(ObservableClientEmulator.withLengthPrefix(
            ObservableClientEmulator.encodeRequest("observable.net.C2SPacket$RequestTeleport", originBody))).teleport();
        check(origin != null && origin.x() == 0 && origin.y() == 0 && origin.z() == 0,
            "omitted protobuf zero coordinates were not decoded as the origin");
        byte[] entityTeleportBody = new byte[] { 10, 19,
            'm', 'i', 'n', 'e', 'c', 'r', 'a', 'f', 't', ':', 'o', 'v', 'e', 'r', 'w', 'o', 'r', 'l', 'd',
            16, 1, 24, 42, 32, 34, 40, 64, 48, 99 };
        ObservableWire.Teleport entityTeleport = ObservableWire.request(ObservableClientEmulator.withLengthPrefix(
            ObservableClientEmulator.encodeRequest("observable.net.C2SPacket$RequestTeleport", entityTeleportBody))).teleport();
        check(entityTeleport != null && entityTeleport.isEntity() && entityTeleport.entityId() == 42,
            "entity Visit target was not decoded");
        byte[] duplicateDimension = Arrays.copyOf(teleportBody, teleportBody.length + 2);
        duplicateDimension[teleportBody.length] = 10;
        duplicateDimension[teleportBody.length + 1] = 0;
        expectInvalidTeleport(duplicateDimension);

        List<byte[]> availabilityReply = ObservableWire.availability(true);
        ObservableClientEmulator.Payload reply = ObservableClientEmulator.decodeServerPackets(availabilityReply);
        check(reply.type().equals("observable.net.S2CPacket$Availability"),
            "availability response type differs from Observable");
        check(Arrays.equals(reply.data(), new byte[] { 0 }),
            "availability enum ordinal differs from Observable");

        List<ObservableWire.Row> rows = new ArrayList<>();
        Random random = new Random(0x4f42534552564142L);
        for (int i = 0; i < 1_000; i++) {
            byte[] worldId = new byte[16];
            byte[] typeId = new byte[16];
            random.nextBytes(worldId);
            random.nextBytes(typeId);
            rows.add(new ObservableWire.Row(
                "world_" + HexFormat.of().formatHex(worldId),
                i, i % 256, -i, i,
                "entity_" + HexFormat.of().formatHex(typeId),
                1_000L + i, 1
            ));
        }
        ObservableWire.Trace traces = new ObservableWire.Trace("net.minecraft.server.level.ServerLevel", "tick",
            List.of(new ObservableWire.Trace("net.minecraft.world.level.block.Block", "randomTick", List.of(), 3)), 3);
        rows.set(0, new ObservableWire.Row(rows.get(0).world(), rows.get(0).x(), rows.get(0).y(),
            rows.get(0).z(), rows.get(0).entityId(), rows.get(0).type(), rows.get(0).nanos(),
            rows.get(0).calls(), traces));
        String link = "https://observable.tas.sh/profile/test-id";
        List<byte[]> resultPackets = ObservableWire.result(rows, 20, link, traces);
        check(resultPackets.size() > 1, "large profile result must use Architectury split framing");
        ObservableClientEmulator.Payload result =
            ObservableClientEmulator.decodeServerPackets(resultPackets);
        check(result.type().equals("observable.net.S2CPacket$ProfilingResult"),
            "profile result type differs from Observable");
        check(result.data().length > 30_000 && (result.data()[0] & 255) == 10,
            "profile result protobuf was not reconstructed");
        ProtoReader resultProto = new ProtoReader(result.data());
        byte[] profileData = resultProto.readBytesField(1);
        check(resultProto.readStringField(2).equals(link), "uploaded profile link was not encoded");
        check(new ProtoReader(profileData).readBytesField(3).length > 0,
            "server stack samples were not included in the Observable result");

        byte[] json = ObservableWire.reportJson(rows.subList(0, 1), 20, traces,
            new ObservableWire.Diagnostics("00000000-0000-0000-0000-000000000001", 123L, 1_000L,
                "1.21.1", "Paper/ExoLeaf", "ObservableBridge test", "Java: test", "ExoLeaf"));
        check(new String(json, StandardCharsets.UTF_8).contains("\"entities\":{"),
            "upload JSON is missing Observable entity data");
        check(new String(json, StandardCharsets.UTF_8).contains("\"additionalDiagnostics\""),
            "upload JSON is missing diagnostics");
        testUpload(json, link);

        System.out.println("Observable wire compatibility tests passed.");
    }

    private static void expectInvalidTeleport(byte[] body) throws Exception {
        byte[] packet = ObservableClientEmulator.withLengthPrefix(
            ObservableClientEmulator.encodeRequest("observable.net.C2SPacket$RequestTeleport", body));
        try {
            ObservableWire.request(packet);
            throw new AssertionError("malformed teleport target must be rejected");
        } catch (IOException expected) {
            // The parser must reject duplicate or malformed target fields.
        }
    }

    private static void testUpload(byte[] expectedJson, String expectedLink) throws Exception {
        AtomicReference<Throwable> serverFailure = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5_000);
            Thread mockSite = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5_000);
                    InputStream input = socket.getInputStream();
                    StringBuilder header = new StringBuilder();
                    while (!header.toString().endsWith("\r\n\r\n")) {
                        int next = input.read();
                        if (next < 0) throw new IOException("Truncated HTTP request headers");
                        header.append((char) next);
                        if (header.length() > 16_384) throw new IOException("HTTP request headers too large");
                    }
                    String headers = header.toString();
                    check(headers.startsWith("POST /upload "), "upload did not use POST");
                    check(headers.toLowerCase().contains("content-encoding: gzip"),
                        "upload body was not marked gzip");
                    check(headers.toLowerCase().contains("content-type: application/json"),
                        "upload body was not marked JSON");
                    int bodyLength = -1;
                    for (String line : headers.split("\r\n")) {
                        if (line.toLowerCase().startsWith("content-length:")) {
                            bodyLength = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                        }
                    }
                    if (bodyLength < 0 || bodyLength > 1_000_000) throw new IOException("Invalid upload length");
                    byte[] compressed = input.readNBytes(bodyLength);
                    if (compressed.length != bodyLength) throw new IOException("Truncated upload body");
                    try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                        check(Arrays.equals(gzip.readAllBytes(), expectedJson), "uploaded gzip JSON did not round-trip");
                    }
                    byte[] response = expectedLink.getBytes(StandardCharsets.UTF_8);
                    OutputStream output = socket.getOutputStream();
                    output.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: "
                        + response.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    output.write(response);
                    output.flush();
                } catch (Throwable failure) {
                    serverFailure.set(failure);
                }
            }, "ObservableUploadTest");
            mockSite.start();
            String returned = ProfileUploader.upload("http://127.0.0.1:" + server.getLocalPort() + "/upload",
                expectedJson);
            mockSite.join(5_000L);
            check(!mockSite.isAlive(), "mock upload server did not finish");
            if (serverFailure.get() != null) throw new AssertionError("mock upload failed", serverFailure.get());
            check(returned.equals(expectedLink), "upload response link did not round-trip");
        }
    }

    private static final class ProtoReader {
        private final byte[] data;
        private int offset;

        private ProtoReader(byte[] data) {
            this.data = data;
        }

        private int varint() throws IOException {
            int result = 0;
            for (int shift = 0; shift < 32 && this.offset < this.data.length; shift += 7) {
                int next = this.data[this.offset++] & 255;
                result |= (next & 127) << shift;
                if (next < 128) return result;
            }
            throw new IOException("Invalid protobuf varint");
        }

        private byte[] readBytesField(int wanted) throws IOException {
            while (this.offset < this.data.length) {
                int tag = this.varint();
                int field = tag >>> 3;
                int wireType = tag & 7;
                if (wireType == 2) {
                    int length = this.varint();
                    if (length < 0 || length > this.data.length - this.offset) throw new IOException("Invalid field length");
                    byte[] value = Arrays.copyOfRange(this.data, this.offset, this.offset + length);
                    this.offset += length;
                    if (field == wanted) return value;
                } else if (wireType == 0) {
                    this.varint();
                } else if (wireType == 1) {
                    this.offset += 8;
                } else if (wireType == 5) {
                    this.offset += 4;
                } else {
                    throw new IOException("Unsupported protobuf wire type");
                }
            }
            throw new IOException("Missing protobuf field " + wanted);
        }

        private String readStringField(int wanted) throws IOException {
            return new String(this.readBytesField(wanted), StandardCharsets.UTF_8);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class ObservableClientEmulator {
        private record Payload(String type, byte[] data) {}

        private static byte[] encodeRequest(String type, byte[] protobuf) throws IOException {
            ByteArrayOutputStream compressed = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
                gzip.write(protobuf);
            }

            ByteArrayOutputStream packet = new ByteArrayOutputStream();
            writeUtf(packet, type);
            writeByteArray(packet, compressed.toByteArray());
            return packet.toByteArray();
        }

        private static byte[] withLengthPrefix(byte[] packet) {
            ByteArrayOutputStream framed = new ByteArrayOutputStream();
            writeByteArray(framed, packet);
            return framed.toByteArray();
        }

        private static Payload decodeServerPackets(List<byte[]> packets) throws IOException {
            ByteArrayOutputStream envelopeBytes = new ByteArrayOutputStream();
            int expectedParts = -1;
            for (int i = 0; i < packets.size(); i++) {
                Reader transport = new Reader(packets.get(i));
                byte[] architecturyPacket = transport.readByteArray();
                if (transport.remaining() != 0) throw new IOException("Trailing transport bytes");

                Reader frame = new Reader(architecturyPacket);
                int marker = frame.readUnsignedByte();
                if (packets.size() == 1 && marker == 3) {
                    envelopeBytes.writeBytes(frame.readBytes(frame.remaining()));
                } else if (i == 0 && marker == 0) {
                    expectedParts = frame.readInt();
                    if (expectedParts != packets.size() || expectedParts < 2) {
                        throw new IOException("Invalid Architectury split count");
                    }
                    envelopeBytes.writeBytes(frame.readBytes(frame.remaining()));
                } else {
                    int expectedMarker = i == packets.size() - 1 ? 2 : 1;
                    if (expectedParts != packets.size() || marker != expectedMarker) {
                        throw new IOException("Invalid Architectury split sequence");
                    }
                    envelopeBytes.writeBytes(frame.readBytes(frame.remaining()));
                }
            }

            Reader reader = new Reader(envelopeBytes.toByteArray());
            String type = reader.readUtf();
            byte[] compressed = reader.readByteArray();
            if (reader.remaining() != 0) throw new IOException("Trailing server payload bytes");
            try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                return new Payload(type, gzip.readAllBytes());
            }
        }

        private static void writeUtf(ByteArrayOutputStream output, String value) {
            writeByteArray(output, value.getBytes(StandardCharsets.UTF_8));
        }

        private static void writeByteArray(ByteArrayOutputStream output, byte[] value) {
            writeVarint(output, value.length);
            output.writeBytes(value);
        }

        private static void writeVarint(ByteArrayOutputStream output, int value) {
            while ((value & ~127) != 0) {
                output.write(value & 127 | 128);
                value >>>= 7;
            }
            output.write(value);
        }

        private static final class Reader {
            private final byte[] data;
            private int offset;

            private Reader(byte[] data) {
                this.data = data;
            }

            private int remaining() {
                return this.data.length - this.offset;
            }

            private int readUnsignedByte() throws IOException {
                if (this.remaining() == 0) throw new IOException("Truncated packet");
                return this.data[this.offset++] & 255;
            }

            private int readLength() throws IOException {
                int value = 0;
                for (int shift = 0; shift < 35; shift += 7) {
                    if (this.remaining() == 0) throw new IOException("Truncated VarInt");
                    int next = this.data[this.offset++] & 255;
                    value |= (next & 127) << shift;
                    if ((next & 128) == 0) return value;
                }
                throw new IOException("Invalid VarInt");
            }

            private int readInt() throws IOException {
                if (this.remaining() < 4) throw new IOException("Truncated packet");
                int value = 0;
                for (int i = 0; i < 4; i++) value = (value << 8) | (this.data[this.offset++] & 255);
                return value;
            }

            private byte[] readBytes(int length) throws IOException {
                if (length < 0 || length > this.remaining()) throw new IOException("Invalid payload length");
                byte[] result = Arrays.copyOfRange(this.data, this.offset, this.offset + length);
                this.offset += length;
                return result;
            }

            private byte[] readByteArray() throws IOException {
                int length = this.readLength();
                return this.readBytes(length);
            }

            private String readUtf() throws IOException {
                return new String(this.readByteArray(), StandardCharsets.UTF_8);
            }
        }
    }
}
