package com.registry.verg.core.storage;

import com.registry.verg.core.exception.CustomException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CloudStorageServiceTest {

    private CloudStorageService serviceWith(StorageProperties properties) {
        CloudStorageService service = new CloudStorageService();
        ReflectionTestUtils.setField(service, "storageProperties", properties);
        return service;
    }

    private StorageProperties properties(String authType, String key, String secret) {
        StorageProperties properties = new StorageProperties();
        properties.setType("AWS");
        properties.setAuthType(authType);
        properties.setRegion("us-west-1");
        properties.setContainer("test-bucket");
        properties.setStorageKey(key);
        properties.setStorageSecret(secret);
        return properties;
    }

    @Test
    void accessKeyWithoutKeysFailsWithAGenericStorageError() {
        CloudStorageService service = serviceWith(properties("ACCESS_KEY", "", ""));
        CustomException e = assertThrows(CustomException.class, () -> service.upload(new byte[]{1}, "k"));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, e.getHttpStatusCode());
        assertEquals("Failed to store file in cloud storage", e.getMessage());
    }

    @Test
    void unknownAuthTypeFailsWithAGenericStorageError() {
        CloudStorageService service = serviceWith(properties("PASSWORD", null, null));
        CustomException e = assertThrows(CustomException.class, () -> service.upload(new byte[]{1}, "k"));
        assertEquals("Failed to store file in cloud storage", e.getMessage());
    }

    @Test
    void missingBucketIsReported() {
        StorageProperties properties = properties("IAM", null, null);
        properties.setContainer(" ");
        CustomException e = assertThrows(CustomException.class,
                () -> serviceWith(properties).upload(new byte[]{1}, "k"));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, e.getHttpStatusCode());
    }

    @Test
    void defaultsToTheAwsDefaultCredentialsChain() {
        assertEquals("IAM", new StorageProperties().getAuthType());
    }
}
