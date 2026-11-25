package com.registry.verg.core.storage;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Settings for the Sunbird cloud storage SDK ({@code sunbird.storage.*}).
 *
 * {@code type} and {@code authType} take the names of the SDK's
 * {@code StorageConfig.StorageType} and {@code StorageConfig.AuthType} enums.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "sunbird.storage")
public class StorageProperties {

    /** AWS | AZURE | GCLOUD | OCI | CEPHS3. Only the AWS provider module is on the classpath. */
    private String type = "AWS";

    /**
     * IAM | INSTANCE_PROFILE | OIDC | IAM_ROLE use the AWS default credentials chain (CLI login,
     * AWS_* env vars, EC2/EKS role); ACCESS_KEY needs {@code storageKey} and {@code storageSecret}.
     */
    private String authType = "IAM";

    private String region;

    private String storageKey;

    private String storageSecret;

    /** Custom endpoint, only for S3-compatible stores (CEPHS3, MinIO). */
    private String endpoint;

    /** Bucket that objects are written to. */
    private String container;
}
