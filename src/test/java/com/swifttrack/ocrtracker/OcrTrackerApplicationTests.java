package com.swifttrack.ocrtracker;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.common.BitMatrix;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.File;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class OcrTrackerApplicationTests {

    @Autowired
    private OcrService ocrService;

    @Autowired
    private ShipmentRepository shipmentRepository;

    @Autowired
    private OrderManifestRepository orderManifestRepository;

    @Test
    void testBarcodeLookupFromOrderManifest() throws Exception {
        // 1. Generate a 1D Code 128 barcode for FMPP4423413897 (which is seeded in order_manifests)
        String trackingId = "FMPP4423413897";
        BitMatrix bitMatrix1D = new MultiFormatWriter().encode(trackingId, BarcodeFormat.CODE_128, 400, 120);
        File barcode1DFile = new File("target/test_fmpp_manifest_barcode.png");
        barcode1DFile.getParentFile().mkdirs();
        MatrixToImageWriter.writeToPath(bitMatrix1D, "PNG", barcode1DFile.toPath());

        // 2. Process via ocrService
        Shipment result = ocrService.processLabelImage(barcode1DFile);
        assertNotNull(result);
        assertEquals(trackingId, result.getTrackingNumber());
        assertEquals("EKart", result.getCourier());
        assertEquals("BRASS-WALL-04", result.getSkuCode());
        assertEquals("PREPAID", result.getPaymentMode());
        assertEquals("500034", result.getPincode());
        assertNotNull(result.getDestinationAddress());
        assertTrue(result.getDestinationAddress().contains("Rohan Sharma"));
        assertTrue(result.getDestinationAddress().contains("Banjara Hills"));
        assertTrue(result.getDestinationAddress().contains("500034"));
    }

    @Test
    void testBarcodeGenerationAndDecoding() throws Exception {
        // 1. Generate a 1D Code 128 barcode image
        String trackingId = "375342064684";
        BitMatrix bitMatrix1D = new MultiFormatWriter().encode(trackingId, BarcodeFormat.CODE_128, 400, 120);
        File barcode1DFile = new File("target/test_barcode_1d.png");
        barcode1DFile.getParentFile().mkdirs();
        MatrixToImageWriter.writeToPath(bitMatrix1D, "PNG", barcode1DFile.toPath());

        // Process via ocrService
        Shipment result1D = ocrService.processLabelImage(barcode1DFile);
        assertNotNull(result1D);
        assertEquals(trackingId, result1D.getTrackingNumber());
        assertEquals("Amazon", result1D.getCourier());
        assertNotNull(result1D.getDestinationAddress());
        assertTrue(result1D.getDestinationAddress().contains("Hyderabad") || result1D.getDestinationAddress().contains("Vishu") || result1D.getDestinationAddress().contains("HYDERABAD"));

        // 2. Generate a 2D QR Code image with structured JSON
        String qrPayload = "{\"tracking_number\":\"FMPC9911223344\",\"courier\":\"EKart\",\"sku_code\":\"PHONE-CASE-01\",\"payment_mode\":\"PREPAID\",\"pincode\":\"560001\",\"destination_address\":\"Flat 402, Sunshine Apartments\\nMG Road, Bangalore\\nKarnataka - 560001\"}";
        BitMatrix bitMatrixQR = new MultiFormatWriter().encode(qrPayload, BarcodeFormat.QR_CODE, 300, 300);
        File qrFile = new File("target/test_qr_code.png");
        MatrixToImageWriter.writeToPath(bitMatrixQR, "PNG", qrFile.toPath());

        Shipment resultQR = ocrService.processLabelImage(qrFile);
        assertNotNull(resultQR);
        assertEquals("FMPC9911223344", resultQR.getTrackingNumber());
        assertEquals("EKart", resultQR.getCourier());
        assertEquals("560001", resultQR.getPincode());
        assertEquals("PREPAID", resultQR.getPaymentMode());
        assertTrue(resultQR.getDestinationAddress().contains("Sunshine Apartments"));
    }

    @Test
    void testFormatCleanAddress() {
        // 1. Literal \n escapes
        String literalEscapes = "Flat 402, Sunshine Apartments\\nMG Road, Bangalore\\nKarnataka - 560001";
        String cleaned1 = ocrService.formatCleanAddress(literalEscapes);
        assertFalse(cleaned1.contains("\\n"), "Must not contain literal \\n");
        assertTrue(cleaned1.contains("Flat 402, Sunshine Apartments"));
        assertTrue(cleaned1.contains("560001"));

        // 2. Unstructured OCR label with header, COD noise, and trailing footer
        String rawAmazon = "020 kgs Ozel AWB 375342064684 PDD 17/11 Ship To: 17/11 azonin BORAPUREDDI CHAITANYA KUMAR Vishu Nivas Executive Pg Boys Hostel Kphb COD 8z001 Phase 1, Road HYDERABAD 500072 TELANGANA Landmark: Near exide batteries shop BOX NDL: NONE DELIVERY StaTION ";
        String cleaned2 = ocrService.formatCleanAddress(rawAmazon);
        assertFalse(cleaned2.contains("020 kgs"));
        assertFalse(cleaned2.contains("AWB"));
        assertFalse(cleaned2.contains("BOX NDL"));
        assertFalse(cleaned2.contains("COD 8z001"));
        assertTrue(cleaned2.contains("Borapureddi Chaitanya Kumar"));
        assertTrue(cleaned2.contains("Vishu Nivas Executive PG Boys Hostel"));
        assertTrue(cleaned2.contains("KPHB Phase 1"));
        assertTrue(cleaned2.contains("Hyderabad, Telangana - 500072"));

        // 3. Barcode noise / gibberish (tokens > 42% noisy symbols / short fragments)
        String gibberish = "12a 2S SS a + OO ime...";
        String cleaned3 = ocrService.formatCleanAddress(gibberish);
        assertEquals("Address not available on label", cleaned3);

        // 4. Hub / Tracking text without postal address
        String hubText = "HUB-BLR-01";
        String cleaned4 = ocrService.formatCleanAddress(hubText);
        assertEquals("Address not available on label", cleaned4);

        // 5. Null or empty
        assertEquals("Address not available on label", ocrService.formatCleanAddress(null));
        assertEquals("Address not available on label", ocrService.formatCleanAddress("   "));
    }
}
