package org.schabi.newpipe.player.cast;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;

public class CastMessageTest {

    private static CastMessage read(final byte[] frame) throws IOException {
        return CastMessage.readFrom(new DataInputStream(new ByteArrayInputStream(frame)));
    }

    @Test
    public void encodesAsProtocolBuffer() {
        final byte[] expected = {
            0, 0, 0, 16,
            0x08, 0, // protocol version
            0x12, 1, 's', // source
            0x1A, 1, 'd', // destination
            0x22, 1, 'n', // namespace
            0x28, 0, // payload type
            0x32, 1, 'p' // payload
        };
        assertArrayEquals(expected, new CastMessage("s", "d", "n", "p").toFrame());
    }

    @Test
    public void longUnicodePayloadSurvivesRoundTrip() throws IOException {
        final String payload = "äöü 🎬 ".repeat(5000);
        final CastMessage message = read(
                new CastMessage("sender-0", "receiver-0", "urn:x", payload).toFrame());
        assertEquals("sender-0", message.source);
        assertEquals("receiver-0", message.destination);
        assertEquals("urn:x", message.namespace);
        assertEquals(payload, message.payload);
    }

    @Test
    public void skipsUnknownFields() throws IOException {
        final byte[] frame = {
            0, 0, 0, 14,
            0x3A, 2, 1, 2, // binary payload
            0x40, (byte) 0x80, 1, // unknown varint
            0x4D, 1, 2, 3, 4, // unknown fixed32
            0x32, 0 // empty payload
        };
        assertEquals("", read(frame).payload);
    }

    @Test
    public void rejectsInvalidMessages() {
        assertThrows(IOException.class, () -> read(new byte[]{-1, -1, -1, -1}));
        assertThrows(IOException.class, () -> read(new byte[]{0x7F, 0, 0, 0}));
        assertThrows(IOException.class, () -> read(new byte[]{0, 0, 0, 2, 0x32, 100}));
        assertThrows(EOFException.class, () -> read(new byte[]{0, 0, 0, 5, 1}));
    }
}
