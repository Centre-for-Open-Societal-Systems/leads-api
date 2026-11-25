package com.registry.verg.grievance.repository;

import com.registry.verg.grievance.entity.GrievanceEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface GrievanceRepository extends JpaRepository<GrievanceEntity, String> {

}