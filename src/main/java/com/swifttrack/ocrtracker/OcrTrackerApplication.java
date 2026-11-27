package com.swifttrack.ocrtracker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import java.util.List;
import java.util.Optional;

@SpringBootApplication
public class OcrTrackerApplication {

    private static final Logger log = LoggerFactory.getLogger(OcrTrackerApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(OcrTrackerApplication.class, args);
    }

    @Bean
    public CommandLineRunner seedOrderManifests(OrderManifestRepository manifestRepo, ShipmentRepository shipmentRepo, OcrService ocrService) {
        return args -> {
            log.info("Seeding sample manifests into order_manifests and normalizing shipments...");

            // 1. Upsert sample manifest rows
            upsertManifest(manifestRepo, "FMPP4423413897",
                    "Rohan Sharma\nPlot 42, Banjara Hills Road No. 12\nHyderabad, Telangana - 500034",
                    "BRASS-WALL-04", "EKart", "PREPAID", "500034");

            upsertManifest(manifestRepo, "FMPC6741835163",
                    "Ananya Verma\n14th Main, Indiranagar 2nd Stage\nBangalore, Karnataka - 560038",
                    "CHANDELIER-02", "EKart", "COD", "560038");

            upsertManifest(manifestRepo, "FMPC6429248524",
                    "Vikram Mehta\nSea Breeze Apt, Pali Hill, Bandra West\nMumbai, Maharashtra - 400050",
                    "PENDANT-GLD-09", "EKart", "PREPAID", "400050");

            // Also seed variants present in earlier DB testing to ensure complete enrichment
            upsertManifest(manifestRepo, "FMPC6741035163",
                    "Ananya Verma\n14th Main, Indiranagar 2nd Stage\nBangalore, Karnataka - 560038",
                    "CHANDELIER-02", "EKart", "COD", "560038");

            upsertManifest(manifestRepo, "FMPC6429240524",
                    "Vikram Mehta\nSea Breeze Apt, Pali Hill, Bandra West\nMumbai, Maharashtra - 400050",
                    "PENDANT-GLD-09", "EKart", "PREPAID", "400050");

            // 2. Normalize and enrich all existing rows in shipments
            List<Shipment> shipments = shipmentRepo.findAll();
            int updatedCount = 0;
            for (Shipment s : shipments) {
                boolean changed = false;

                // Enrich from order_manifests if destinationAddress is missing or "Address not available on label"
                String curAddr = s.getDestinationAddress();
                if (curAddr == null || curAddr.isBlank() || "Address not available on label".equalsIgnoreCase(curAddr.trim()) || curAddr.startsWith("Scanned via Barcode:")) {
                    Optional<OrderManifest> mOpt = manifestRepo.findByTrackingNumber(s.getTrackingNumber());
                    if (mOpt.isPresent()) {
                        OrderManifest m = mOpt.get();
                        s.setDestinationAddress(ocrService.formatCleanAddress(m.getDestinationAddress()));
                        if (m.getPincode() != null && !"UNKNOWN".equalsIgnoreCase(m.getPincode())) {
                            s.setPincode(m.getPincode());
                        }
                        if (m.getSkuCode() != null && !"GENERAL".equalsIgnoreCase(m.getSkuCode())) {
                            s.setSkuCode(m.getSkuCode());
                        }
                        if (m.getPaymentMode() != null && !"UNKNOWN".equalsIgnoreCase(m.getPaymentMode())) {
                            s.setPaymentMode(m.getPaymentMode());
                        }
                        if (m.getCourier() != null && !"UNKNOWN".equalsIgnoreCase(m.getCourier())) {
                            s.setCourier(m.getCourier());
                        }
                        changed = true;
                    }
                }

                // Format clean address
                String cleanedAddress = ocrService.formatCleanAddress(s.getDestinationAddress());
                if (s.getDestinationAddress() == null || !s.getDestinationAddress().equals(cleanedAddress)) {
                    s.setDestinationAddress(cleanedAddress);
                    changed = true;
                }

                if (changed) {
                    shipmentRepo.save(s);
                    updatedCount++;
                    log.info("Updated and normalized shipment ID {}: tracking={}", s.getId(), s.getTrackingNumber());
                }
            }
            log.info("Finished manifest seeding and database normalization: {} of {} shipments updated.", updatedCount, shipments.size());
        };
    }

    private void upsertManifest(OrderManifestRepository repo, String trackingNumber, String address, String sku, String courier, String payment, String pin) {
        Optional<OrderManifest> opt = repo.findByTrackingNumber(trackingNumber);
        OrderManifest manifest = opt.orElseGet(OrderManifest::new);
        manifest.setTrackingNumber(trackingNumber);
        manifest.setDestinationAddress(address);
        manifest.setSkuCode(sku);
        manifest.setCourier(courier);
        manifest.setPaymentMode(payment);
        manifest.setPincode(pin);
        repo.save(manifest);
        log.info("Upserted order_manifest record for tracking: {}", trackingNumber);
    }
}
