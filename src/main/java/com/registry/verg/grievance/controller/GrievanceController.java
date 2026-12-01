package com.registry.verg.grievance.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.registry.verg.core.dto.CustomResponse;
import com.registry.verg.core.elasticsearch.dto.SearchCriteria;
import com.registry.verg.grievance.service.GrievanceService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

@RestController
@RequestMapping("/grievance")
public class GrievanceController {
    @Autowired
    private GrievanceService grievanceService;

    @Autowired
    private ObjectMapper objectMapper;

    @PostMapping(value = "/v1/create", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CustomResponse> create(@RequestBody JsonNode grievanceDetails) {
        CustomResponse response = grievanceService.createGrievance(grievanceDetails);
        return new ResponseEntity<>(response, response.getResponseCode());
    }

    /**
     * Same as the JSON create, sent as multipart/form-data: the grievance fields as text parts
     * plus an optional {@code file} part holding the call recording (.mp3 / .wav, up to 10 MB).
     */
    @PostMapping(value = "/v1/create", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<CustomResponse> createWithAudio(@RequestParam Map<String, String> fields,
            @RequestPart(value = "file", required = false) MultipartFile file) {
        ObjectNode grievanceDetails = objectMapper.createObjectNode();
        fields.forEach(grievanceDetails::put);
        CustomResponse response = grievanceService.createGrievance(grievanceDetails, file);
        return new ResponseEntity<>(response, response.getResponseCode());
    }

    @PostMapping("/v1/search")
    public ResponseEntity<?> search(@RequestBody SearchCriteria searchCriteria) {
        CustomResponse response = grievanceService.searchGrievance(searchCriteria);
        return new ResponseEntity<>(response, response.getResponseCode());
    }

    @GetMapping("/v1/read/{id}")
    public ResponseEntity<?> read(@PathVariable String id) {
        CustomResponse response = grievanceService.read(id);
        return new ResponseEntity<>(response, HttpStatus.OK);
    }

    @DeleteMapping("/v1/delete/{id}")
    public ResponseEntity<?> delete(@PathVariable String id) {
        CustomResponse response = grievanceService.delete(id);
        return new ResponseEntity<>(response, response.getResponseCode());
    }
}
