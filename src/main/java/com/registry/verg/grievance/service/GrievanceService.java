package com.registry.verg.grievance.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.registry.verg.core.dto.CustomResponse;
import com.registry.verg.core.elasticsearch.dto.SearchCriteria;
import org.springframework.web.multipart.MultipartFile;


public interface GrievanceService {

    CustomResponse createGrievance(JsonNode grievanceEntity);

    /**
     * Creates a grievance; when {@code audio} is given it is checked, stored in cloud storage
     * and recorded on the grievance before anything else is persisted.
     */
    CustomResponse createGrievance(JsonNode grievanceEntity, MultipartFile audio);

    CustomResponse searchGrievance(SearchCriteria searchCriteria);

    CustomResponse assignGrievance(JsonNode grievanceEntity, String token);

    CustomResponse read(String id);

    CustomResponse delete(String id);
}