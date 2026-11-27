package com.swifttrack.ocrtracker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@CrossOrigin(origins = "*")
public class ShipmentController {

    private static final Logger log = LoggerFactory.getLogger(ShipmentController.class);

    private final ShipmentRepository shipmentRepository;
    private final OcrService ocrService;

    public ShipmentController(ShipmentRepository shipmentRepository, OcrService ocrService) {
        this.shipmentRepository = shipmentRepository;
        this.ocrService = ocrService;
    }

    @PostMapping("/upload-label")
    public ResponseEntity<Map<String, Object>> uploadLabel(@RequestParam("file") MultipartFile file) {
        if (file.isEmpty()) {
            Map<String, Object> err = new HashMap<>();
            err.put("status", "error");
            err.put("message", "Uploaded file is empty");
            return ResponseEntity.badRequest().body(err);
        }

        File tempFile = null;
        try {
            tempFile = File.createTempFile("label_", "_" + file.getOriginalFilename());
            file.transferTo(tempFile);

            Shipment parsed = ocrService.processLabelImage(tempFile);
            parsed.setDestinationAddress(ocrService.formatCleanAddress(parsed.getDestinationAddress()));

            Map<String, Object> response = new HashMap<>();
            if ("UNKNOWN".equals(parsed.getTrackingNumber())) {
                response.put("status", "no_tracking_found");
                response.put("data", parsed);
            } else {
                Optional<Shipment> existingOpt = shipmentRepository.findByTrackingNumber(parsed.getTrackingNumber());
                if (existingOpt.isPresent()) {
                    Shipment existing = existingOpt.get();

                    String newAddr = parsed.getDestinationAddress();
                    String oldAddr = existing.getDestinationAddress();

                    if (newAddr != null && !newAddr.isBlank() && !"Address not available on label".equals(newAddr)) {
                        if (oldAddr == null || oldAddr.isBlank() || "Address not available on label".equals(oldAddr)
                                || (newAddr.length() > oldAddr.length() && !oldAddr.contains(newAddr))) {
                            existing.setDestinationAddress(newAddr);
                        }
                    }

                    if (("UNKNOWN".equals(existing.getPincode()) || existing.getPincode() == null) &&
                            parsed.getPincode() != null && !"UNKNOWN".equals(parsed.getPincode())) {
                        existing.setPincode(parsed.getPincode());
                    }
                    if (("UNKNOWN".equals(existing.getPaymentMode()) || existing.getPaymentMode() == null) &&
                            parsed.getPaymentMode() != null && !"UNKNOWN".equals(parsed.getPaymentMode())) {
                        existing.setPaymentMode(parsed.getPaymentMode());
                    }
                    if (("UNKNOWN".equals(existing.getCourier()) || existing.getCourier() == null) &&
                            parsed.getCourier() != null && !"UNKNOWN".equals(parsed.getCourier())) {
                        existing.setCourier(parsed.getCourier());
                    }
                    if (("GENERAL".equals(existing.getSkuCode()) || existing.getSkuCode() == null) &&
                            parsed.getSkuCode() != null && !"GENERAL".equals(parsed.getSkuCode())) {
                        existing.setSkuCode(parsed.getSkuCode());
                    }

                    // Run enrichment in case order_manifests has fuller details
                    ocrService.enrichFromDatabaseAndManifest(existing);
                    existing.setDestinationAddress(ocrService.formatCleanAddress(existing.getDestinationAddress()));

                    existing = shipmentRepository.save(existing);
                    log.info("Saved and enriched existing shipment {} (ID: {})", existing.getTrackingNumber(), existing.getId());

                    response.put("status", "success");
                    response.put("data", existing);
                } else {
                    Shipment saved = shipmentRepository.save(parsed);
                    response.put("status", "success");
                    response.put("data", saved);
                }
            }
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("Failed processing uploaded label", e);
            Map<String, Object> errorResp = new HashMap<>();
            errorResp.put("status", "error");
            errorResp.put("message", e.getMessage());
            return ResponseEntity.internalServerError().body(errorResp);
        } finally {
            if (tempFile != null && tempFile.exists()) {
                if (!tempFile.delete()) {
                    tempFile.deleteOnExit();
                }
            }
        }
    }

    @GetMapping("/shipments")
    public List<Shipment> getShipments() {
        List<Shipment> shipments = shipmentRepository.findTop20ByOrderByIdDesc();
        for (Shipment s : shipments) {
            if (s.getDestinationAddress() != null) {
                s.setDestinationAddress(ocrService.formatCleanAddress(s.getDestinationAddress()));
            }
        }
        return shipments;
    }

    @GetMapping(value = "/export-csv", produces = "text/csv")
    public ResponseEntity<String> exportCsv() {
        List<Shipment> shipments = shipmentRepository.findAllByOrderByIdDesc();
        StringBuilder sb = new StringBuilder();
        sb.append("ID,Tracking Number,SKU Code,Courier,Payment Mode,Pincode,Destination Address,Scanned At\n");

        for (Shipment s : shipments) {
            String cleanAddr = ocrService.formatCleanAddress(s.getDestinationAddress());
            sb.append(s.getId() != null ? s.getId() : "").append(",")
              .append(escapeCsv(s.getTrackingNumber())).append(",")
              .append(escapeCsv(s.getSkuCode())).append(",")
              .append(escapeCsv(s.getCourier())).append(",")
              .append(escapeCsv(s.getPaymentMode())).append(",")
              .append(escapeCsv(s.getPincode())).append(",")
              .append(escapeCsv(cleanAddr)).append(",")
              .append(s.getScannedAt() != null ? s.getScannedAt().toString() : "").append("\n");
        }

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"shipments_export.csv\"")
                .contentType(MediaType.parseMediaType("text/csv"))
                .body(sb.toString());
    }

    private String escapeCsv(String value) {
        if (value == null) {
            return "";
        }
        if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }
}
