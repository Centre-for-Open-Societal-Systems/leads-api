package com.registry.verg.core.util;

import com.registry.verg.core.exception.CustomException;
import com.registry.verg.core.util.AudioFileValidator.ValidatedAudio;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AudioFileValidatorTest {

    private final AudioFileValidator validator = new AudioFileValidator();

    /** ID3v2 tag header followed by an MPEG-1 Layer III frame header. */
    private static final byte[] MP3 = concat(
            new byte[]{'I', 'D', '3', 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00},
            new byte[]{(byte) 0xFF, (byte) 0xFB, (byte) 0x90, 0x64},
            new byte[64]);

    /** RIFF/WAVE header with a PCM fmt chunk and an empty data chunk. */
    private static final byte[] WAV = concat(
            "RIFF".getBytes(StandardCharsets.US_ASCII), new byte[]{36, 0, 0, 0},
            "WAVEfmt ".getBytes(StandardCharsets.US_ASCII),
            new byte[]{16, 0, 0, 0, 1, 0, 1, 0, 0x40, 0x1F, 0, 0, (byte) 0x80, 0x3E, 0, 0, 2, 0, 16, 0},
            "data".getBytes(StandardCharsets.US_ASCII), new byte[]{0, 0, 0, 0});

    @Test
    void acceptsMp3() {
        ValidatedAudio audio = validator.validate(file("call.mp3", MP3));
        assertEquals("mp3", audio.extension());
        assertEquals("audio/mpeg", audio.contentType());
        assertEquals("call.mp3", audio.fileName());
        assertArrayEquals(MP3, audio.content());
    }

    @Test
    void acceptsWavWithUpperCaseExtension() {
        ValidatedAudio audio = validator.validate(file("CALL.WAV", WAV));
        assertEquals("wav", audio.extension());
        assertEquals("audio/wav", audio.contentType());
    }

    @Test
    void rejectsOtherExtensions() {
        assertBadRequest(file("call.ogg", MP3));
        assertBadRequest(file("call", MP3));
    }

    @Test
    void rejectsContentThatDoesNotMatchTheExtension() {
        assertBadRequest(file("notes.mp3", "just some text".getBytes(StandardCharsets.UTF_8)));
        assertBadRequest(file("call.mp3", WAV));
        assertBadRequest(file("call.wav", MP3));
    }

    @Test
    void rejectsEmptyAndOversizedFiles() {
        assertBadRequest(file("call.mp3", new byte[0]));
        byte[] tooLarge = Arrays.copyOf(MP3, (int) AudioFileValidator.MAX_SIZE_BYTES + 1);
        assertBadRequest(file("call.mp3", tooLarge));
    }

    @Test
    void stripsPathsAndUnsafeCharactersFromTheFileName() {
        assertEquals("my_call__1_.mp3", AudioFileValidator.sanitizeFileName("C:\\tmp\\my call (1).mp3"));
        assertEquals("call.wav", AudioFileValidator.sanitizeFileName("../../call.wav"));
        assertEquals("", AudioFileValidator.sanitizeFileName(null));
    }

    private static MockMultipartFile file(String name, byte[] content) {
        return new MockMultipartFile("file", name, "application/octet-stream", content);
    }

    private void assertBadRequest(MockMultipartFile file) {
        CustomException e = assertThrows(CustomException.class, () -> validator.validate(file));
        assertEquals(HttpStatus.BAD_REQUEST, e.getHttpStatusCode());
    }

    private static byte[] concat(byte[]... parts) {
        int length = Arrays.stream(parts).mapToInt(p -> p.length).sum();
        byte[] out = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, offset, part.length);
            offset += part.length;
        }
        return out;
    }
}
