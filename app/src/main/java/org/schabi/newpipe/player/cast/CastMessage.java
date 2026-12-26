package org.schabi.newpipe.player.cast;

import androidx.annotation.NonNull;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * A message of the Cast v2 protocol. On the wire it is a protocol buffer that is prefixed by its
 * length as a big endian 32 bit integer. The message only has a handful of fields, so it is
 * (de)serialized by hand, which avoids having to depend on Google's proprietary Cast SDK.
 *
 * @see <a href="https://chromium.googlesource.com/openscreen/+/HEAD/cast/common/channel/proto/">
 * the definition of the protocol buffer in Open Screen</a>
 */
final class CastMessage {
    /** Real messages are at most 64 KiB, anything much bigger means that we are out of sync. */
    private static final int MAX_LENGTH = 1024 * 1024;

    private static final int FIELD_PROTOCOL_VERSION = 1;
    private static final int FIELD_SOURCE = 2;
    private static final int FIELD_DESTINATION = 3;
    private static final int FIELD_NAMESPACE = 4;
    private static final int FIELD_PAYLOAD_TYPE = 5;
    private static final int FIELD_PAYLOAD_UTF8 = 6;

    private static final int WIRE_VARINT = 0;
    private static final int WIRE_FIXED64 = 1;
    private static final int WIRE_LENGTH_DELIMITED = 2;
    private static final int WIRE_FIXED32 = 5;

    @NonNull
    final String source;
    @NonNull
    final String destination;
    @NonNull
    final String namespace;
    @NonNull
    final String payload;

    CastMessage(@NonNull final String source,
                @NonNull final String destination,
                @NonNull final String namespace,
                @NonNull final String payload) {
        this.source = source;
        this.destination = destination;
        this.namespace = namespace;
        this.payload = payload;
    }

    /**
     * @return the message including its length prefix, ready to be sent
     */
    @NonNull
    byte[] toFrame() {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarintField(out, FIELD_PROTOCOL_VERSION, 0); // CASTV2_1_0
        writeStringField(out, FIELD_SOURCE, source);
        writeStringField(out, FIELD_DESTINATION, destination);
        writeStringField(out, FIELD_NAMESPACE, namespace);
        writeVarintField(out, FIELD_PAYLOAD_TYPE, 0); // STRING
        writeStringField(out, FIELD_PAYLOAD_UTF8, payload);

        final byte[] body = out.toByteArray();
        return ByteBuffer.allocate(Integer.BYTES + body.length)
                .putInt(body.length)
                .put(body)
                .array();
    }

    /**
     * Blocks until a whole message was received.
     *
     * @param in the stream to read from
     * @return the received message, with an empty payload if the payload was binary
     */
    @NonNull
    static CastMessage readFrom(@NonNull final DataInputStream in) throws IOException {
        final int length = in.readInt();
        if (length < 0 || length > MAX_LENGTH) {
            throw new IOException("Invalid Cast message length: " + length);
        }
        final byte[] body = new byte[length];
        in.readFully(body);
        return parse(ByteBuffer.wrap(body));
    }

    @NonNull
    private static CastMessage parse(@NonNull final ByteBuffer body) throws IOException {
        String source = "";
        String destination = "";
        String namespace = "";
        String payload = "";

        while (body.hasRemaining()) {
            final int tag = (int) readVarint(body);
            switch (tag & 7) {
                case WIRE_VARINT:
                    readVarint(body);
                    break;
                case WIRE_FIXED64:
                    readBytes(body, Long.BYTES);
                    break;
                case WIRE_FIXED32:
                    readBytes(body, Integer.BYTES);
                    break;
                case WIRE_LENGTH_DELIMITED:
                    final byte[] bytes = readBytes(body, readVarint(body));
                    final String value = new String(bytes, StandardCharsets.UTF_8);
                    switch (tag >>> 3) {
                        case FIELD_SOURCE:
                            source = value;
                            break;
                        case FIELD_DESTINATION:
                            destination = value;
                            break;
                        case FIELD_NAMESPACE:
                            namespace = value;
                            break;
                        case FIELD_PAYLOAD_UTF8:
                            payload = value;
                            break;
                        default:
                            break; // binary payloads and unknown fields are not needed
                    }
                    break;
                default:
                    throw new IOException("Invalid Cast message field: " + tag);
            }
        }
        return new CastMessage(source, destination, namespace, payload);
    }

    private static void writeVarintField(final ByteArrayOutputStream out,
                                         final int field,
                                         final int value) {
        writeVarint(out, field << 3 | WIRE_VARINT);
        writeVarint(out, value);
    }

    private static void writeStringField(final ByteArrayOutputStream out,
                                         final int field,
                                         final String value) {
        final byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeVarint(out, field << 3 | WIRE_LENGTH_DELIMITED);
        writeVarint(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeVarint(final ByteArrayOutputStream out, final int value) {
        int remaining = value;
        while ((remaining & ~0x7F) != 0) {
            out.write(remaining & 0x7F | 0x80);
            remaining >>>= 7;
        }
        out.write(remaining);
    }

    private static long readVarint(final ByteBuffer in) throws IOException {
        long result = 0;
        for (int shift = 0; shift < Long.SIZE; shift += 7) {
            final byte b = readBytes(in, 1)[0];
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
        }
        throw new IOException("Invalid varint in Cast message");
    }

    private static byte[] readBytes(final ByteBuffer in, final long count) throws IOException {
        if (count < 0 || count > in.remaining()) {
            throw new IOException("Truncated Cast message");
        }
        final byte[] bytes = new byte[(int) count];
        in.get(bytes);
        return bytes;
    }
}
