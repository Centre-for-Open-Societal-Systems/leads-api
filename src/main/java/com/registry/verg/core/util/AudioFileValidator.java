package com.registry.verg.core.util;

import com.registry.verg.core.exception.CustomException;
import org.apache.commons.lang3.StringUtils;
import org.apache.tika.Tika;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Checks an uploaded audio file before anything is stored: an .mp3 or .wav of at most 10 MB
 * whose bytes really are MP3 or WAV audio (sniffed with Tika, not trusted from the client).
 * Shared by all catalogues.
 */
@Component
public class AudioFileValidator {

    /** Matches spring.servlet.multipart.max-file-size and the grievance service's IVR endpoint limit. */
    public static final long MAX_SIZE_BYTES = 10L * 1024 * 1024;

    public static final String MP3 = "mp3";
    public static final String WAV = "wav";

    /** Content type sent on to cloud storage and webhooks, per extension. */
    private static final Map<String, String> CONTENT_TYPES = Map.of(
            MP3, "audio/mpeg",
            WAV, "audio/wav");

    /** Types Tika may report for the bytes of each extension. */
    private static final Map<String, Set<String>> DETECTED_TYPES = Map.of(
            MP3, Set.of("audio/mpeg", "audio/mp3"),
            WAV, Set.of("audio/vnd.wave", "audio/wav", "audio/x-wav", "audio/wave"));

    private final Tika tika = new Tika();

    /**
     * Validates {@code file} and reads its bytes.
     *
     * @throws CustomException with 400 when the file is missing, empty, too large, not .mp3/.wav,
     *                         or its content does not match its extension
     */
    public ValidatedAudio validate(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw badRequest("Audio file is empty");
        }
        if (file.getSize() > MAX_SIZE_BYTES) {
            throw badRequest("Audio file is larger than 10 MB");
        }
        String fileName = sanitizeFileName(file.getOriginalFilename());
        String extension = StringUtils.lowerCase(StringUtils.substringAfterLast(fileName, "."), Locale.ROOT);
        if (!CONTENT_TYPES.containsKey(extension)) {
            throw badRequest("Audio file must be an .mp3 or .wav");
        }
        byte[] content;
        try {
            content = file.getBytes();
        } catch (IOException e) {
            throw badRequest("Audio file could not be read");
        }
        return validate(content, fileName, extension);
    }

    /** Checks already-read bytes against the extension; exposed for tests. */
    ValidatedAudio validate(byte[] content, String fileName, String extension) {
        String detected = tika.detect(content);
        if (!DETECTED_TYPES.get(extension).contains(detected)) {
            throw badRequest("Audio file content is not a valid ." + extension + " file");
        }
        return new ValidatedAudio(content, fileName, extension, CONTENT_TYPES.get(extension));
    }

    /** Keeps only the base name and replaces characters that are unsafe in keys and headers. */
    static String sanitizeFileName(String originalFileName) {
        String name = StringUtils.defaultString(originalFileName).trim();
        name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private CustomException badRequest(String message) {
        return new CustomException(Constants.ERROR, message, HttpStatus.BAD_REQUEST);
    }

    /**
     * An audio file that passed validation.
     *
     * @param content     the file bytes
     * @param fileName    sanitized original file name
     * @param extension   "mp3" or "wav"
     * @param contentType content type to send with the file
     */
    public record ValidatedAudio(byte[] content, String fileName, String extension, String contentType) {
    }
}
