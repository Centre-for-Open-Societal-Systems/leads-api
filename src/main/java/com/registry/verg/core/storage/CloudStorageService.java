package com.registry.verg.core.storage;

import com.registry.verg.core.exception.CustomException;
import com.registry.verg.core.util.Constants;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.sunbird.cloud.storage.IStorageService;
import org.sunbird.cloud.storage.StorageConfig;
import org.sunbird.cloud.storage.StorageServiceFactory;

/**
 * Writes objects to cloud storage through the Sunbird cloud storage SDK, shared by all catalogues.
 *
 * The SDK client is built on first use rather than at startup, so the application (and tests)
 * start without storage credentials; a missing or wrong setting surfaces on the first upload.
 */
@Service
@Slf4j
public class CloudStorageService {

    @Autowired
    private StorageProperties storageProperties;

    private volatile IStorageService storageService;

    /**
     * Uploads {@code content} to {@code objectKey} in the configured bucket.
     *
     * @return the object's URL as given by the SDK (for AWS: https://&lt;bucket&gt;.s3.amazonaws.com/&lt;key&gt;)
     */
    public String upload(byte[] content, String objectKey) {
        String container = storageProperties.getContainer();
        if (StringUtils.isBlank(container)) {
            throw new CustomException(Constants.ERROR,
                    "Cloud storage is not configured: set sunbird.storage.container",
                    HttpStatus.INTERNAL_SERVER_ERROR);
        }
        try {
            String url = getStorageService().put(container, content, objectKey);
            log.info("CloudStorageService::upload::stored {} bytes at {}", content.length, objectKey);
            return url;
        } catch (CustomException e) {
            throw e;
        } catch (Exception e) {
            log.error("CloudStorageService::upload::failed to store {}: {}", objectKey, e.getMessage(), e);
            throw new CustomException(Constants.ERROR, "Failed to store file in cloud storage",
                    HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    private IStorageService getStorageService() {
        IStorageService service = storageService;
        if (service == null) {
            synchronized (this) {
                service = storageService;
                if (service == null) {
                    service = StorageServiceFactory.getStorageService(buildConfig());
                    storageService = service;
                }
            }
        }
        return service;
    }

    /**
     * Builds the SDK config from {@code sunbird.storage.*}. Misconfiguration throws
     * {@link IllegalStateException}: {@link #upload} logs its message and the client only sees a
     * generic storage error.
     */
    private StorageConfig buildConfig() {
        StorageConfig.StorageType type;
        StorageConfig.AuthType authType;
        try {
            type = StorageConfig.StorageType.valueOf(storageProperties.getType().trim().toUpperCase());
            authType = StorageConfig.AuthType.valueOf(storageProperties.getAuthType().trim().toUpperCase());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalStateException("Invalid sunbird.storage.type '" + storageProperties.getType()
                    + "' or sunbird.storage.auth-type '" + storageProperties.getAuthType() + "'");
        }
        if (authType == StorageConfig.AuthType.ACCESS_KEY
                && (StringUtils.isBlank(storageProperties.getStorageKey())
                        || StringUtils.isBlank(storageProperties.getStorageSecret()))) {
            throw new IllegalStateException("sunbird.storage.auth-type is ACCESS_KEY but sunbird.storage.storage-key"
                    + " or storage-secret is empty: set both, or use auth-type IAM to use the AWS default"
                    + " credentials (AWS CLI login, AWS_* env vars, EC2/EKS role)");
        }
        StorageConfig.Builder builder = StorageConfig.builder(type).authType(authType);
        if (StringUtils.isNotBlank(storageProperties.getRegion())) {
            builder.region(storageProperties.getRegion().trim());
        }
        if (StringUtils.isNotBlank(storageProperties.getStorageKey())) {
            builder.storageKey(storageProperties.getStorageKey().trim());
        }
        if (StringUtils.isNotBlank(storageProperties.getStorageSecret())) {
            builder.storageSecret(storageProperties.getStorageSecret().trim());
        }
        if (StringUtils.isNotBlank(storageProperties.getEndpoint())) {
            builder.endPoint(storageProperties.getEndpoint().trim());
        }
        return builder.build();
    }

    @PreDestroy
    public void close() {
        IStorageService service = storageService;
        if (service != null) {
            try {
                service.close();
            } catch (Exception e) {
                log.warn("CloudStorageService::close::{}", e.getMessage());
            }
        }
    }
}
