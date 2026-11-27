package com.swifttrack.ocrtracker;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface OrderManifestRepository extends JpaRepository<OrderManifest, Long> {

    Optional<OrderManifest> findByTrackingNumber(String trackingNumber);
}
