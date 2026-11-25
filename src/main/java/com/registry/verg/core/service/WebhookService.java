package com.registry.verg.core.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.util.Map;

/**
 * Fire-and-forget webhook calls, shared by all catalogues.
 *
 * Kept in its own bean so that {@code @Async} goes through the Spring proxy and the call
 * really runs on the task executor (an {@code @Async} method called from inside the same
 * class runs synchronously).
 */
@Service
@Slf4j
public class WebhookService {

    /** Name of the multipart part that carries the file. */
    public static final String FILE_PART = "file";

    @Autowired
    private OutboundRequestHandlerServiceImpl outboundRequestHandler;

    /**
     * POSTs {@code payload} as JSON to {@code url} with the given headers, off the request thread.
     * Failures are logged and never reach the caller.
     */
    @Async
    public void sendToWebhookAsync(String url, Map<String, Object> payload, Map<String, String> headers) {
        try {
            log.info("WebhookService::sendToWebhookAsync::sending data to webhook: {}", url);
            Object result = outboundRequestHandler.fetchResultUsingPost(url, payload, headers);
            log.info("WebhookService::sendToWebhookAsync::webhook response received: {}", result);
        } catch (Exception e) {
            log.error("WebhookService::sendToWebhookAsync::failed to send webhook: {}", e.getMessage(), e);
        }
    }

    /**
     * POSTs {@code fields} as multipart/form-data text parts to {@code url}, plus a {@code file}
     * part when {@code file} is given, off the request thread. Failures are logged and never
     * reach the caller.
     *
     * The file arrives as bytes rather than a {@code MultipartFile}: Spring removes an upload's
     * temporary file once the request ends, which can be before this method runs.
     */
    @Async
    public void sendMultipartToWebhookAsync(String url, Map<String, String> fields, byte[] file,
            String fileName, String contentType, Map<String, String> headers) {
        try {
            log.info("WebhookService::sendMultipartToWebhookAsync::sending data to webhook: {} (file: {})",
                    url, file != null ? fileName + ", " + file.length + " bytes" : "none");
            MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
            if (fields != null) {
                fields.forEach(body::add);
            }
            if (file != null) {
                HttpHeaders partHeaders = new HttpHeaders();
                partHeaders.setContentType(MediaType.parseMediaType(contentType));
                ByteArrayResource resource = new ByteArrayResource(file) {
                    @Override
                    public String getFilename() {
                        return fileName;
                    }
                };
                body.add(FILE_PART, new HttpEntity<>(resource, partHeaders));
            }
            Object result = outboundRequestHandler.fetchResultUsingMultipartPost(url, body, headers);
            log.info("WebhookService::sendMultipartToWebhookAsync::webhook response received: {}", result);
        } catch (Exception e) {
            log.error("WebhookService::sendMultipartToWebhookAsync::failed to send webhook: {}", e.getMessage(), e);
        }
    }
}
