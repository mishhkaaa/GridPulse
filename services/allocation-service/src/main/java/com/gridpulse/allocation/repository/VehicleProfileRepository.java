package com.gridpulse.allocation.repository;

import com.gridpulse.allocation.domain.VehicleProfile;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface VehicleProfileRepository extends JpaRepository<VehicleProfile, UUID> {
}
