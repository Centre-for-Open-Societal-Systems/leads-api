package com.registry.verg.grievance.service.impl;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.datastax.oss.driver.api.core.uuid.Uuids;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.registry.verg.core.cache.CacheService;
import com.registry.verg.core.dto.CustomResponse;
import com.registry.verg.core.dto.RespParam;
import com.registry.verg.core.elasticsearch.dto.SearchCriteria;
import com.registry.verg.core.elasticsearch.dto.SearchResult;
import com.registry.verg.core.elasticsearch.service.ESUtilService;
import com.registry.verg.core.exception.CustomException;
import com.registry.verg.core.service.WebhookService;
import com.registry.verg.core.storage.CloudStorageService;
import com.registry.verg.core.util.Constants;
import com.registry.verg.core.util.PayloadValidation;
import com.registry.verg.core.util.VergProperties;
import com.registry.verg.core.util.PrimaryKeyUtil;
import com.registry.verg.grievance.entity.GrievanceEntity;
import com.registry.verg.grievance.repository.GrievanceRepository;
import com.registry.verg.grievance.service.GrievanceService;
import com.registry.verg.core.util.AudioFileValidator;
import com.registry.verg.core.util.AudioFileValidator.ValidatedAudio;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.sql.Timestamp;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;


@Service
@Slf4j
public class GrievanceServiceImpl implements GrievanceService {
    @Autowired
    private PayloadValidation payloadValidation;

    @Autowired
    private PrimaryKeyUtil primaryKeyUtil;

    @Autowired
    private GrievanceRepository grievanceRepository;

    @Autowired
    private ESUtilService esUtilService;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private CacheService cacheService;

    @Autowired
    private RedisTemplate<String, SearchResult> redisTemplate;

    @Autowired
    private VergProperties vergProperties;

    /** Catalogue name, appended to the search cache key so catalogues don't share cached results. */
    private static final String CATALOGUE_NAME = "grievance";

    private Logger logger = LoggerFactory.getLogger(GrievanceServiceImpl.class);

    @Value("${search.result.redis.ttl:3600}")
    private long searchResultRedisTtl;

    @Value("${grievance.webhook.enabled:false}")
    private boolean grievanceWebhookEnabled;

    @Value("${grievance.webhook.url:}")
    private String grievanceWebhookUrl;

    @Value("${grievance.webhook.gateway-key:}")
    private String grievanceWebhookGatewayKey;

    @Value("${grievance.audio.folder:grievance-audio}")
    private String grievanceAudioFolder;

    @Autowired
    private AudioFileValidator audioFileValidator;

    @Autowired
    private CloudStorageService cloudStorageService;

    @Autowired
    private WebhookService webhookService;

    @Override
    public CustomResponse createGrievance(JsonNode grievanceEntity) {
        return createGrievance(grievanceEntity, null);
    }

    @Override
    public CustomResponse createGrievance(JsonNode grievanceEntity, MultipartFile audio) {
        log.info("GrievanceServiceImpl::createGrievance:entered the method: {}, audio: {}", grievanceEntity,
                audio != null ? audio.getOriginalFilename() : "none");
        CustomResponse response = new CustomResponse();
        payloadValidation.validatePayload(Constants.GRIEVANCE_VALIDATION_FILE_JSON, grievanceEntity);
        if (!grievanceEntity.isObject()) {
            throw new CustomException("Validation Error", "Grievance payload must be a JSON object",
                    HttpStatus.BAD_REQUEST);
        }
        ObjectNode payload = (ObjectNode) grievanceEntity;
        // The audio_* fields are set by the server only, never taken from the caller
        payload.remove(Constants.AUDIO_FIELDS);

        // Check the recording before anything is stored, so a bad file creates nothing
        ValidatedAudio validatedAudio = audio != null ? audioFileValidator.validate(audio) : null;

        log.debug("GrievanceServiceImpl::createGrievance:validated the payload");
        try {
            log.info("GrievanceServiceImpl::createGrievance:creating grievance");
            GrievanceEntity grievanceEntity1 = new GrievanceEntity();
            // Generate Primary Key
            String primaryID = primaryKeyUtil.generateKey(Constants.GRIEVANCE_VALIDATION_FILE_JSON);
            grievanceEntity1.setGrievanceId(primaryID);

            // Store the recording first; if that fails nothing is persisted
            if (validatedAudio != null) {
                String objectKey = grievanceAudioFolder + "/" + primaryID + "/" + primaryID + "."
                        + validatedAudio.extension();
                String url = cloudStorageService.upload(validatedAudio.content(), objectKey);
                payload.put(Constants.AUDIO_FILE_NAME, validatedAudio.fileName());
                payload.put(Constants.AUDIO_CONTENT_TYPE, validatedAudio.contentType());
                payload.put(Constants.AUDIO_SIZE, validatedAudio.content().length);
                payload.put(Constants.AUDIO_OBJECT_KEY, objectKey);
                payload.put(Constants.AUDIO_URL, url);
                log.info("GrievanceServiceImpl::createGrievance::stored recording at {}", objectKey);
            }

            // Create Parameters like createdDate / updateDate / Data and Status
            Timestamp currentTime = new Timestamp(System.currentTimeMillis());
            grievanceEntity1.setCreatedOn(currentTime);
            grievanceEntity1.setUpdatedOn(currentTime);
            grievanceEntity1.setStatus(Constants.ACTIVE);
            grievanceEntity1.setData(payload);

            grievanceRepository.save(grievanceEntity1);

            log.info("GrievanceServiceImpl::createGrievance::persisted grievance in postgres");
            // Same projection as read(): payload + status + createdOn/updatedOn, so ES and Redis match
            ObjectNode jsonNode = buildDocument(payload, Constants.ACTIVE, currentTime, currentTime);
            Map<String, Object> map = objectMapper.convertValue(jsonNode, Map.class);
            // addDocument trims the map to the ES fields, so give it a copy
            esUtilService.addDocument(Constants.GRIEVANCE_INDEX_NAME, Constants.INDEX_TYPE,
                    String.valueOf(primaryID), new HashMap<>(map), vergProperties.getElasticGrievanceJsonPath());
            cacheService.putCache(primaryID, jsonNode);
            response.setMessage(Constants.SUCCESSFULLY_CREATED);
            map.put(Constants.GRIEVANCE_ID_RQST, primaryID);
            response.setResult(map);
            response.setResponseCode(HttpStatus.OK);
            log.info("GrievanceServiceImpl::createGrievance::persisted grievance in Verg");

            // Send the fields and the recording to the grievance service once everything is persisted
            if (grievanceWebhookEnabled) {
                if (StringUtils.isNotEmpty(grievanceWebhookUrl)) {
                    webhookService.sendMultipartToWebhookAsync(grievanceWebhookUrl,
                            buildWebhookFields(payload, primaryID),
                            validatedAudio != null ? validatedAudio.content() : null,
                            validatedAudio != null ? validatedAudio.fileName() : null,
                            validatedAudio != null ? validatedAudio.contentType() : null,
                            grievanceWebhookHeaders());
                }
            }
            return response;

        } catch (CustomException e) {
            throw e;
        } catch (Exception e) {
            throw new CustomException("error while processing", e.getMessage(),
                    HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * Form fields for the grievance service: the payload's top-level fields (objects and arrays as
     * JSON text) without the stored-file details, and our grievance id as {@code external_ref_id}.
     */
    private Map<String, String> buildWebhookFields(ObjectNode payload, String grievanceId) {
        Map<String, String> fields = new LinkedHashMap<>();
        payload.fields().forEachRemaining(field -> {
            JsonNode value = field.getValue();
            if (Constants.AUDIO_FIELDS.contains(field.getKey()) || value == null || value.isNull()) {
                return;
            }
            fields.put(field.getKey(), value.isValueNode() ? value.asText() : value.toString());
        });
        fields.put("external_ref_id", grievanceId);
        return fields;
    }

    private Map<String, String> grievanceWebhookHeaders() {
        Map<String, String> headers = new HashMap<>();

        if (StringUtils.isNotEmpty(grievanceWebhookGatewayKey)) {
            headers.put("apikey", grievanceWebhookGatewayKey);
        }
        return headers;
    }

    @Override
    public CustomResponse searchGrievance(SearchCriteria searchCriteria) {
        log.info("GrievanceServiceImpl::searchGrievance");
        CustomResponse response = new CustomResponse();
        SearchResult searchResult = redisTemplate.opsForValue()
                .get(generateRedisJwtTokenKey(searchCriteria));
        if (searchResult != null && !Boolean.TRUE.equals(searchCriteria.getOverrideCache())) {
            log.info("GrievanceServiceImpl::searchGrievance: grievance search result fetched from redis");
            response.getResult().put(Constants.RESULT, searchResult);
            createSuccessResponse(response);
            return response;
        }
        String searchString = searchCriteria.getSearchString();
        if (searchString != null && searchString.length() < 2) {
            createErrorResponse(response, "Minimum 3 characters are required to search",
                    HttpStatus.BAD_REQUEST,
                    Constants.FAILED_CONST);
            return response;
        }
        try {
            log.info("GrievanceServiceImpl::searchGrievance: grievance search result fetched from ES");
            searchResult =
                    esUtilService.searchDocuments(Constants.GRIEVANCE_INDEX_NAME, searchCriteria);
            response.getResult().put(Constants.RESULT, searchResult);
            createSuccessResponse(response);
            redisTemplate.opsForValue()
                    .set(generateRedisJwtTokenKey(searchCriteria), searchResult, searchResultRedisTtl,
                            TimeUnit.SECONDS);
            return response;
        } catch (Exception e) {
            createErrorResponse(response, e.getMessage(), HttpStatus.INTERNAL_SERVER_ERROR,
                    Constants.FAILED_CONST);
            return response;
        }
    }

    @Override
    public CustomResponse assignGrievance(JsonNode grievanceEntity, String token) {
        return null;
    }

    @Override
    public CustomResponse read(String id) {
        log.info("GrievanceServiceImpl::read:inside the method");
        CustomResponse response = new CustomResponse();
        if (StringUtils.isEmpty(id)) {
            response.setResponseCode(HttpStatus.INTERNAL_SERVER_ERROR);
            response.setMessage(Constants.ID_NOT_FOUND);
            return response;
        }
        primaryKeyUtil.validateKey(Constants.GRIEVANCE_VALIDATION_FILE_JSON, id);
        try {
            String cachedJson = cacheService.getCache(id);
            if (StringUtils.isNotEmpty(cachedJson)) {
                log.info("GrievanceServiceImpl::read:Record coming from redis cache");
                response.setMessage(Constants.SUCCESSFULLY_READING);
                response
                        .getResult()
                        .put(Constants.RESULT, objectMapper.readValue(cachedJson, new TypeReference<Object>() {
                        }));
            } else {
                Optional<GrievanceEntity> entityOptional = grievanceRepository.findById(id);
                if (entityOptional.isPresent()) {
                    GrievanceEntity grievanceEntity = entityOptional.get();
                    ObjectNode jsonNode = buildDocument(grievanceEntity.getData(),
                            grievanceEntity.getStatus(), grievanceEntity.getCreatedOn(),
                            grievanceEntity.getUpdatedOn());
                    cacheService.putCache(id, jsonNode);
                    log.info("GrievanceServiceImpl::read:Record coming from postgres db");
                    response.setMessage(Constants.SUCCESSFULLY_READING);
                    response
                            .getResult()
                            .put(Constants.RESULT,
                                    objectMapper.convertValue(
                                            jsonNode, new TypeReference<Object>() {
                                            }));
                } else {
                    response.setResponseCode(HttpStatus.NOT_FOUND);
                    response.setMessage(Constants.INVALID_ID);
                }
            }
        } catch (Exception e) {
            throw new CustomException(Constants.ERROR, "error while processing",
                    HttpStatus.INTERNAL_SERVER_ERROR);
        }
        return response;
    }

    @Override
    public CustomResponse delete(String id) {
        log.info("GrievanceServiceImpl::delete:inside the method with id: {}", id);
        CustomResponse response = new CustomResponse();

        // Validate that the ID is not null or empty
        if (StringUtils.isEmpty(id)) {
            log.warn("GrievanceServiceImpl::delete:id is null or empty");
            response.setResponseCode(HttpStatus.BAD_REQUEST);
            response.setMessage(Constants.ID_NOT_FOUND);
            return response;
        }

        try {
            // Check if the entity exists in the database
            Optional<GrievanceEntity> entityOptional = grievanceRepository.findById(id);
            if (entityOptional.isEmpty()) {
                log.warn("GrievanceServiceImpl::delete:no record found for id: {}", id);
                response.setResponseCode(HttpStatus.NOT_FOUND);
                response.setMessage(Constants.INVALID_ID);
                return response;
            }

            GrievanceEntity grievanceEntity = entityOptional.get();

            // Check if the entity is already deleted
            if (Constants.DELETED.equals(grievanceEntity.getStatus())) {
                log.warn("GrievanceServiceImpl::delete:record already deleted for id: {}", id);
                response.setResponseCode(HttpStatus.BAD_REQUEST);
                response.setMessage("Record is already deleted");
                return response;
            }

            // Soft delete: mark the status DELETED and set updatedOn timestamp
            grievanceEntity.setStatus(Constants.DELETED);
            grievanceEntity.setUpdatedOn(new Timestamp(System.currentTimeMillis()));
            grievanceRepository.save(grievanceEntity);
            log.info("GrievanceServiceImpl::delete:soft deleted record in postgres for id: {}", id);

            // Remove document from Elasticsearch
            esUtilService.deleteDocument(id, Constants.GRIEVANCE_INDEX_NAME);
            log.info("GrievanceServiceImpl::delete:deleted document from elasticsearch for id: {}", id);

            // Remove from Redis cache
            cacheService.deleteCache(id);
            log.info("GrievanceServiceImpl::delete:evicted cache for id: {}", id);

            response.setMessage(Constants.SUCCESSFULLY_DELETED);
            response.setResponseCode(HttpStatus.OK);
            return response;

        } catch (Exception e) {
            log.error("GrievanceServiceImpl::delete:error while deleting record for id: {}", id, e);
            throw new CustomException(Constants.ERROR, "error while deleting record",
                    HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    /**
     * Builds the projection stored in Redis (and returned by read): the payload plus the
     * status and the Postgres createdOn/updatedOn timestamps (ISO-8601).
     */
    private ObjectNode buildDocument(JsonNode data, String status, Timestamp createdOn, Timestamp updatedOn) {
        ObjectNode node = objectMapper.createObjectNode();
        if (data != null && data.isObject()) {
            node.setAll((ObjectNode) data);
        }
        node.put(Constants.STATUS, status);
        if (createdOn != null) {
            node.put(Constants.CREATED_ON, createdOn.toInstant().toString());
        }
        if (updatedOn != null) {
            node.put(Constants.UPDATED_ON, updatedOn.toInstant().toString());
        }
        return node;
    }

    public void createSuccessResponse(CustomResponse response) {
        response.setParams(new RespParam());
        response.getParams().setStatus(Constants.SUCCESS);
        response.setResponseCode(HttpStatus.OK);
    }

    public String generateRedisJwtTokenKey(Object requestPayload) {
        if (requestPayload != null) {
            try {
                String reqJsonString = objectMapper.writeValueAsString(requestPayload) + CATALOGUE_NAME;
                return JWT.create()
                        .withClaim(Constants.REQUEST_PAYLOAD, reqJsonString)
                        .sign(Algorithm.HMAC256(Constants.JWT_SECRET_KEY));
            } catch (JsonProcessingException e) {
                // logger.error("Error occurred while converting json object to json string", e);
            }
        }
        return "";
    }

    public void createErrorResponse(
            CustomResponse response, String errorMessage, HttpStatus httpStatus, String status) {
        response.setParams(new RespParam());
        response.getParams().setStatus(status);
        response.setResponseCode(httpStatus);
    }
}