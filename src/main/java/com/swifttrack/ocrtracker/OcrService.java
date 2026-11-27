package com.swifttrack.ocrtracker;

import com.google.zxing.*;
import com.google.zxing.client.j2se.BufferedImageLuminanceSource;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;
import net.sourceforge.tess4j.ITesseract;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.TesseractException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.RescaleOp;
import java.io.File;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.*;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class OcrService {

    private static final Logger log = LoggerFactory.getLogger(OcrService.class);

    @Value("${tesseract.datapath:C:/Program Files/Tesseract-OCR/tessdata}")
    private String tesseractDatapath;

    private final ShipmentRepository shipmentRepository;
    private final OrderManifestRepository orderManifestRepository;

    private static final Pattern TRACKING_PATTERN_1 = Pattern.compile("\\b[A-Za-z]{1,4}\\d{8,13}\\b");
    private static final Pattern TRACKING_PATTERN_2 = Pattern.compile("(?:AWB|TRACKING)\\s*(?:NO)?[:\\s-]*([A-Za-z0-9]{8,15})", Pattern.CASE_INSENSITIVE);

    private static final Pattern SKU_PATTERN_1 = Pattern.compile("\\b[A-Z]{2,8}-[A-Z0-9]{2,8}-\\d{2,5}\\b");
    private static final Pattern SKU_PATTERN_2 = Pattern.compile("\\bSKU[:\\s-]*([A-Z0-9-]{4,20})\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern PINCODE_PATTERN = Pattern.compile("\\b[1-9][0-9]{5}\\b");

    private static final Pattern EKART_PATTERN = Pattern.compile("E[\\s-]*K[AE]RT", Pattern.CASE_INSENSITIVE);
    private static final Pattern COD_PATTERN = Pattern.compile("\\bCOD\\b|CASH\\s+ON\\s+DELIVERY", Pattern.CASE_INSENSITIVE);

    private static final String[] KNOWN_COURIERS = {"Delhivery", "BlueDart", "Xpressbees", "Shadowfax", "DTDC", "Amazon"};

    public OcrService(ShipmentRepository shipmentRepository, OrderManifestRepository orderManifestRepository) {
        this.shipmentRepository = shipmentRepository;
        this.orderManifestRepository = orderManifestRepository;
    }

    public Shipment processLabelImage(File imageFile) throws IOException, TesseractException {
        BufferedImage originalImage = ImageIO.read(imageFile);
        if (originalImage == null) {
            throw new IllegalArgumentException("Unable to decode image file: " + imageFile.getName());
        }

        // 1. Stage 1: Hybrid Barcode / QR Detection with ZXing (0°, 90°, 180°, 270°)
        String barcodeText = decodeBarcode(originalImage);
        if (barcodeText != null && !barcodeText.isBlank()) {
            log.info("Decoded barcode/QR payload: {}", barcodeText);

            if (isStructuredBarcode(barcodeText)) {
                Shipment structured = parseStructuredBarcode(barcodeText);
                if (structured != null && structured.getTrackingNumber() != null && !"UNKNOWN".equals(structured.getTrackingNumber())) {
                    enrichFromDatabaseAndManifest(structured);
                    return structured;
                }
            } else {
                // Standalone 1D barcode or tracking ID
                String trackingNumber = extractTrackingFromText(barcodeText, barcodeText);
                if ("UNKNOWN".equals(trackingNumber)) {
                    trackingNumber = barcodeText.trim().toUpperCase();
                }
                trackingNumber = normalizeTracking(trackingNumber);
                String courier = detectCourier(trackingNumber, barcodeText);

                Shipment standalone = new Shipment();
                standalone.setTrackingNumber(trackingNumber);
                standalone.setCourier(courier);
                standalone.setSkuCode("GENERAL");
                standalone.setPaymentMode("UNKNOWN");
                standalone.setPincode("UNKNOWN");
                standalone.setDestinationAddress("Address not available on label");
                standalone.setScannedAt(LocalDateTime.now());

                // Enrich from OrderManifest first, then from existing Shipment in DB
                enrichFromDatabaseAndManifest(standalone);

                // If address is still missing, attempt Stage 2 (Tess4J OCR) in case this is a full shipping label photo
                if (isMissingAddress(standalone.getDestinationAddress())) {
                    try {
                        Shipment ocrParsed = runTess4jOcr(originalImage);
                        if (ocrParsed != null && !isMissingAddress(ocrParsed.getDestinationAddress())) {
                            standalone.setDestinationAddress(formatCleanAddress(ocrParsed.getDestinationAddress()));
                            if (isMissing(standalone.getPincode()) && !isMissing(ocrParsed.getPincode())) {
                                standalone.setPincode(ocrParsed.getPincode());
                            }
                            if (isMissing(standalone.getPaymentMode()) && !isMissing(ocrParsed.getPaymentMode())) {
                                standalone.setPaymentMode(ocrParsed.getPaymentMode());
                            }
                            if (isMissingSku(standalone.getSkuCode()) && !isMissingSku(ocrParsed.getSkuCode())) {
                                standalone.setSkuCode(ocrParsed.getSkuCode());
                            }
                        }
                    } catch (Exception e) {
                        log.warn("Tess4J OCR fallback failed after barcode decoding: {}", e.getMessage());
                    }
                }

                return standalone;
            }
        }

        // 2. Stage 2: Barcode not detected -> Full-label Tess4J OCR (0°, 180°, 90°, 270°)
        Shipment ocrResult = runTess4jOcr(originalImage);
        enrichFromDatabaseAndManifest(ocrResult);
        return ocrResult;
    }

    /**
     * Enriches a shipment by checking OrderManifestRepository first, then ShipmentRepository.
     */
    public Shipment enrichFromDatabaseAndManifest(Shipment shipment) {
        if (shipment == null || shipment.getTrackingNumber() == null || "UNKNOWN".equals(shipment.getTrackingNumber())) {
            return shipment;
        }

        String tracking = shipment.getTrackingNumber().trim();

        // 1. Look up in OrderManifestRepository first
        Optional<OrderManifest> manifestOpt = orderManifestRepository.findByTrackingNumber(tracking);
        if (manifestOpt.isPresent()) {
            OrderManifest m = manifestOpt.get();
            log.info("Enriching tracking {} from OrderManifest", tracking);
            if (isMissingAddress(shipment.getDestinationAddress()) && !isMissingAddress(m.getDestinationAddress())) {
                shipment.setDestinationAddress(formatCleanAddress(m.getDestinationAddress()));
            }
            if (isMissing(shipment.getPincode()) && !isMissing(m.getPincode())) {
                shipment.setPincode(m.getPincode());
            }
            if (isMissingSku(shipment.getSkuCode()) && !isMissingSku(m.getSkuCode())) {
                shipment.setSkuCode(m.getSkuCode());
            }
            if (isMissing(shipment.getPaymentMode()) && !isMissing(m.getPaymentMode())) {
                shipment.setPaymentMode(m.getPaymentMode());
            }
            if (isMissing(shipment.getCourier()) && !isMissing(m.getCourier())) {
                shipment.setCourier(m.getCourier());
            }
        }

        // 2. Look up in ShipmentRepository second
        Optional<Shipment> existingOpt = shipmentRepository.findByTrackingNumber(tracking);
        if (existingOpt.isPresent()) {
            Shipment existing = existingOpt.get();
            log.info("Enriching tracking {} from existing Shipment in DB (ID: {})", tracking, existing.getId());
            if (shipment.getId() == null) {
                shipment.setId(existing.getId());
            }
            if (isMissingAddress(shipment.getDestinationAddress()) && !isMissingAddress(existing.getDestinationAddress())) {
                shipment.setDestinationAddress(formatCleanAddress(existing.getDestinationAddress()));
            }
            if (isMissing(shipment.getPincode()) && !isMissing(existing.getPincode())) {
                shipment.setPincode(existing.getPincode());
            }
            if (isMissingSku(shipment.getSkuCode()) && !isMissingSku(existing.getSkuCode())) {
                shipment.setSkuCode(existing.getSkuCode());
            }
            if (isMissing(shipment.getPaymentMode()) && !isMissing(existing.getPaymentMode())) {
                shipment.setPaymentMode(existing.getPaymentMode());
            }
            if (isMissing(shipment.getCourier()) && !isMissing(existing.getCourier())) {
                shipment.setCourier(existing.getCourier());
            }
        }

        // 3. Fallback courier detection for FMPC / FMPP -> EKart
        if (isMissing(shipment.getCourier()) || "UNKNOWN".equalsIgnoreCase(shipment.getCourier())) {
            String detected = detectCourier(tracking, tracking);
            if (!"UNKNOWN".equals(detected)) {
                shipment.setCourier(detected);
            }
        }

        // Final address formatting
        if (isMissingAddress(shipment.getDestinationAddress())) {
            shipment.setDestinationAddress("Address not available on label");
        } else {
            shipment.setDestinationAddress(formatCleanAddress(shipment.getDestinationAddress()));
        }

        return shipment;
    }

    private boolean isMissingAddress(String addr) {
        return addr == null || addr.isBlank() || "Address not available on label".equalsIgnoreCase(addr.trim())
                || "UNKNOWN".equalsIgnoreCase(addr.trim()) || addr.startsWith("Scanned via Barcode:");
    }

    private boolean isMissing(String val) {
        return val == null || val.isBlank() || "UNKNOWN".equalsIgnoreCase(val.trim());
    }

    private boolean isMissingSku(String sku) {
        return sku == null || sku.isBlank() || "GENERAL".equalsIgnoreCase(sku.trim()) || "UNKNOWN".equalsIgnoreCase(sku.trim());
    }

    public String decodeBarcode(BufferedImage image) {
        if (image == null) {
            return null;
        }

        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);

        BufferedImage preprocessed = preprocessImage(image);
        BufferedImage[] imageVariants = {image, preprocessed};
        int[] rotations = {0, 90, 180, 270};

        for (BufferedImage variant : imageVariants) {
            for (int angle : rotations) {
                BufferedImage rotated = rotateImage(variant, angle);
                String result = tryDecode(rotated, hints);
                if (result != null && !result.isBlank()) {
                    log.info("ZXing decoded barcode successfully at rotation {}°: {}", angle, result);
                    return result.trim();
                }
            }
        }
        return null;
    }

    private String tryDecode(BufferedImage img, Map<DecodeHintType, Object> hints) {
        try {
            LuminanceSource source = new BufferedImageLuminanceSource(img);
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
            Result result = new MultiFormatReader().decode(bitmap, hints);
            if (result != null && result.getText() != null && !result.getText().isBlank()) {
                return result.getText();
            }
        } catch (Exception ignored) {
        }

        try {
            LuminanceSource source = new BufferedImageLuminanceSource(img);
            BinaryBitmap bitmap = new BinaryBitmap(new GlobalHistogramBinarizer(source));
            Result result = new MultiFormatReader().decode(bitmap, hints);
            if (result != null && result.getText() != null && !result.getText().isBlank()) {
                return result.getText();
            }
        } catch (Exception ignored) {
        }

        return null;
    }

    public Shipment runTess4jOcr(BufferedImage originalImage) throws TesseractException {
        BufferedImage preprocessed = preprocessImage(originalImage);

        ITesseract tesseract = new Tesseract();
        tesseract.setDatapath(tesseractDatapath);
        tesseract.setLanguage("eng");

        int[] rotations = {0, 180, 90, 270};
        Shipment bestResult = null;

        for (int angle : rotations) {
            BufferedImage candidateImage = rotateImage(preprocessed, angle);
            String ocrText = tesseract.doOCR(candidateImage);

            Shipment parsed = parseShippingData(ocrText);
            bestResult = parsed;

            if (!"UNKNOWN".equals(parsed.getTrackingNumber()) || !"UNKNOWN".equals(parsed.getCourier())) {
                log.info("Recognized label at rotation angle {}°: tracking={}", angle, parsed.getTrackingNumber());
                break;
            }
        }

        return (bestResult != null) ? bestResult : new Shipment("UNKNOWN", "GENERAL", "UNKNOWN", "UNKNOWN", "UNKNOWN", "Address not available on label");
    }

    private boolean isStructuredBarcode(String barcodeText) {
        if (barcodeText == null || barcodeText.isBlank()) {
            return false;
        }
        String trimmed = barcodeText.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            return true;
        }
        boolean hasPincode = PINCODE_PATTERN.matcher(trimmed).find();
        boolean hasMultipleWords = trimmed.split("\\s+").length >= 3;
        String lower = trimmed.toLowerCase();
        boolean hasAddressKeywords = lower.contains("address") || lower.contains("to:") || lower.contains("ship to") || lower.contains("pincode");
        return hasPincode && (hasMultipleWords || hasAddressKeywords);
    }

    private Shipment parseStructuredBarcode(String barcodeText) {
        String trimmed = barcodeText.trim();
        Shipment s = new Shipment();

        String track = extractJsonOrKeyValue(trimmed, "tracking_number", "trackingNumber", "awb", "tracking_id", "trackingId", "id");
        if (track == null) {
            track = extractTrackingFromText(trimmed, trimmed);
        }
        if (track != null && !track.isBlank()) {
            s.setTrackingNumber(normalizeTracking(track));
        }

        String pin = extractJsonOrKeyValue(trimmed, "pincode", "pin", "postal_code", "postalCode", "zip");
        if (pin != null && PINCODE_PATTERN.matcher(pin).find()) {
            Matcher pm = PINCODE_PATTERN.matcher(pin);
            pm.find();
            s.setPincode(pm.group());
        } else {
            Matcher pm = PINCODE_PATTERN.matcher(trimmed);
            if (pm.find()) {
                s.setPincode(pm.group());
            }
        }

        String addr = extractJsonOrKeyValue(trimmed, "destination_address", "destinationAddress", "address", "ship_to", "shipTo", "deliver_to", "customer_address");
        if (addr != null && !addr.isBlank()) {
            s.setDestinationAddress(formatCleanAddress(addr.trim()));
        } else {
            s.setDestinationAddress(formatCleanAddress(extractDestinationAddress(trimmed)));
        }

        String cour = extractJsonOrKeyValue(trimmed, "courier", "courier_name", "carrier");
        if (cour != null && !cour.isBlank()) {
            s.setCourier(cour.trim());
        } else {
            s.setCourier(detectCourier(s.getTrackingNumber(), trimmed));
        }

        String pay = extractJsonOrKeyValue(trimmed, "payment_mode", "paymentMode", "payment");
        if (pay != null && !pay.isBlank()) {
            s.setPaymentMode(detectPaymentMode(pay));
        } else {
            s.setPaymentMode(detectPaymentMode(trimmed));
        }

        String sku = extractJsonOrKeyValue(trimmed, "sku_code", "skuCode", "sku");
        if (sku != null && !sku.isBlank()) {
            s.setSkuCode(sku.trim());
        } else {
            Matcher skuMatcher1 = SKU_PATTERN_1.matcher(trimmed.toUpperCase());
            if (skuMatcher1.find()) {
                s.setSkuCode(skuMatcher1.group());
            } else {
                s.setSkuCode("GENERAL");
            }
        }

        s.setScannedAt(LocalDateTime.now());
        return s;
    }

    private String extractJsonOrKeyValue(String text, String... keys) {
        for (String key : keys) {
            Pattern pQuoted = Pattern.compile("\"?" + Pattern.quote(key) + "\"?[\\s:=]+\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
            Matcher mQuoted = pQuoted.matcher(text);
            if (mQuoted.find()) {
                return mQuoted.group(1).trim();
            }
            Pattern pUnquoted = Pattern.compile("\"?" + Pattern.quote(key) + "\"?[\\s:=]+([^\\s,}\"]+)", Pattern.CASE_INSENSITIVE);
            Matcher mUnquoted = pUnquoted.matcher(text);
            if (mUnquoted.find()) {
                return mUnquoted.group(1).trim();
            }
        }
        return null;
    }

    public Shipment parseShippingData(String rawText) {
        if (rawText == null) {
            rawText = "";
        }

        String rawAddress = extractDestinationAddress(rawText);
        String destinationAddress = formatCleanAddress(rawAddress);

        String fullText = rawText.replaceAll("\\s+", " ").trim();
        String upperText = fullText.toUpperCase();

        // 1. Tracking / AWB ID
        String trackingNumber = extractTrackingFromText(fullText, rawText);
        trackingNumber = normalizeTracking(trackingNumber);

        // 2. Product SKU Code
        String skuCode = "GENERAL";
        Matcher skuMatcher1 = SKU_PATTERN_1.matcher(upperText);
        if (skuMatcher1.find()) {
            skuCode = skuMatcher1.group();
        } else {
            Matcher skuMatcher2 = SKU_PATTERN_2.matcher(upperText);
            if (skuMatcher2.find()) {
                String group1 = skuMatcher2.group(1);
                skuCode = (group1 != null ? group1 : skuMatcher2.group()).trim();
            }
        }

        // 3. Indian 6-digit Pincode
        String pincode = "UNKNOWN";
        Matcher pinMatcher = PINCODE_PATTERN.matcher(rawText);
        if (pinMatcher.find()) {
            pincode = pinMatcher.group();
        }

        // 4. Payment Mode
        String paymentMode = detectPaymentMode(upperText);

        // 5. Courier Detection (both FMPC and FMPP map to EKart)
        String courier = detectCourier(trackingNumber, fullText);

        Shipment shipment = new Shipment();
        shipment.setTrackingNumber(trackingNumber);
        shipment.setSkuCode(skuCode);
        shipment.setCourier(courier);
        shipment.setPaymentMode(paymentMode);
        shipment.setPincode(pincode);
        shipment.setDestinationAddress(destinationAddress);
        shipment.setScannedAt(LocalDateTime.now());

        return shipment;
    }

    /**
     * Standardizes and cleans raw OCR address text into a clean multi-line postal address.
     * Line 1: Recipient Name (if present, title-cased)
     * Line 2: House / Flat / Building / Hostel / Street
     * Line 3: Locality / Area / Landmark
     * Line 4: City, State - Pincode
     */
    public String formatCleanAddress(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Address not available on label";
        }

        String text = raw.trim();
        if ("Address not available on label".equalsIgnoreCase(text) || "UNKNOWN".equalsIgnoreCase(text)) {
            return "Address not available on label";
        }
        if (text.startsWith("Scanned via Barcode:")) {
            return "Address not available on label";
        }

        // 1. Unescape literal \n, \r, \r\n, \\n, \\r
        text = text.replace("\\r\\n", "\n")
                   .replace("\\n", "\n")
                   .replace("\\r", "\n")
                   .replace("\r\n", "\n")
                   .replace("\r", "\n");

        // 2. Strip everything before Ship To:, Deliver To:, Customer Address:, or To:
        Pattern headerMarker = Pattern.compile("(?i)(?:DELIVER\\s*TO|SHIP\\s*TO|CUSTOMER\\s*ADDRESS|\\bTO\\s*:)");
        Matcher hm = headerMarker.matcher(text);
        if (hm.find()) {
            text = text.substring(hm.end()).trim();
        }

        // Strip leading tracking/weight prefixes, dates, and internal tags
        text = text.replaceAll("(?i)^[\\s:=-]+", "")
                   .replaceAll("(?i)^(?:\\d+(?:\\.\\d+)?\\s*(?:kgs?|kg|gm|g)\\s+)", "")
                   .replaceAll("(?i)^(?:Ozel\\s+)", "")
                   .replaceAll("(?i)^(?:AWB\\s*[:\\s\\w]+\\s+)", "")
                   .replaceAll("(?i)^(?:PDD\\s*[:\\s\\d/-]+\\s+)", "")
                   .replaceAll("(?i)^(?:\\d{1,2}/\\d{1,2}\\s+(?:azonin|amazon|flipkart)\\s*)", "")
                   .replaceAll("(?i)^[\\s:=-]+", "")
                   .trim();

        // 3. Remove internal routing noise tokens (e.g. COD 8z001, PREPAID 8z001)
        text = text.replaceAll("(?i)\\b(?:COD|PREPAID)\\s+[A-Za-z0-9]+\\b", " ").trim();

        // 4. Cut off trailing footer text after pincode/state/landmark
        Pattern footerPattern = Pattern.compile("(?i)(?:BOX\\s*NDL|DELIVERY\\s*STATION|TAX\\s*INVOICE|SOLD\\s*BY|ORDER\\s*ID|ORDERED\\s*THROUGH|RETURN\\s*ADDRESS|SELLER\\s*:|INVOICE\\s*NO|GSTIN|VAT/TIN).*$");
        text = footerPattern.matcher(text).replaceAll("").trim();

        // 5. Gibberish / Barcode noise filter (if >42% tokens are 1-2 chars or contain noisy symbols)
        Matcher pinMatcher = PINCODE_PATTERN.matcher(text);
        boolean hasPincode = pinMatcher.find();
        String pincode = hasPincode ? pinMatcher.group() : null;

        boolean hasAddressWords = Pattern.compile("(?i)\\b(road|street|st|lane|flat|house|plot|building|bldg|hostel|pg|boys|girls|apartment|apartments|apt|nagar|colony|phase|sector|layout|cross|main|floor|block|tower|near|opp|opposite|behind|beside|landmark|hyderabad|bangalore|bengaluru|mumbai|delhi|chennai|kolkata|pune|secunderabad|ahmedabad|jaipur|lucknow|noida|gurgaon|gurugram|telangana|karnataka|maharashtra|tamil\\s*nadu|andhra\\s*pradesh|kphb|kukatpally|madhapur|gachibowli|hitec)\\b").matcher(text).find();

        if (!hasPincode && !hasAddressWords) {
            return "Address not available on label";
        }

        // Noise ratio check: count symbols and single-character / 2-character fragments
        String[] tokens = text.split("\\s+");
        if (tokens.length > 0) {
            int noisyTokens = 0;
            for (String t : tokens) {
                if (t.matches("^[=+*\"<>~^|%_{}\\[\\]\\-]+$") ||
                   (t.length() <= 2 && !t.matches("(?i)^(pg|st|no|rd|to|in|dr|ap|up|mp)$") && !t.matches("^\\d+$"))) {
                    noisyTokens++;
                }
            }
            double noiseRatio = (double) noisyTokens / tokens.length;
            if (noiseRatio > 0.42) {
                return "Address not available on label";
            }
        }

        // 6. Multi-Line Postal Formatting
        return formatPostalLines(text, pincode);
    }

    private String formatPostalLines(String text, String pincode) {
        // Detect Landmark if present
        String landmark = null;
        Pattern landmarkPattern = Pattern.compile("(?i)(?:Landmark\\s*[:\\s-]*|Near\\s+)([^,;\\n]+)");
        Matcher lm = landmarkPattern.matcher(text);
        if (lm.find()) {
            landmark = lm.group().trim().replaceAll("^[,\\s:=-]+", "").replaceAll("[,\\s:=-]+$", "");
            text = text.substring(0, lm.start()) + " " + text.substring(lm.end());
            text = text.trim();
        }

        // Detect State
        String state = null;
        String[] knownStates = {
            "Telangana", "Karnataka", "Maharashtra", "Tamil Nadu", "Andhra Pradesh",
            "Delhi", "Kerala", "Gujarat", "Rajasthan", "Uttar Pradesh", "Haryana",
            "West Bengal", "Madhya Pradesh", "Punjab", "Odisha"
        };
        for (String s : knownStates) {
            Pattern sp = Pattern.compile("(?i)\\b" + Pattern.quote(s) + "\\b");
            Matcher sm = sp.matcher(text);
            if (sm.find()) {
                state = s;
                text = sm.replaceAll(" ").trim();
                break;
            }
        }

        // Detect City
        String city = null;
        String[] knownCities = {
            "Hyderabad", "Secunderabad", "Bangalore", "Bengaluru", "Mumbai", "Chennai",
            "Delhi", "New Delhi", "Kolkata", "Pune", "Ahmedabad", "Jaipur", "Lucknow",
            "Noida", "Gurgaon", "Gurugram"
        };
        for (String c : knownCities) {
            Pattern cp = Pattern.compile("(?i)\\b" + Pattern.quote(c) + "\\b");
            Matcher cm = cp.matcher(text);
            if (cm.find()) {
                city = "Bengaluru".equalsIgnoreCase(c) ? "Bangalore" : c;
                text = cm.replaceAll(" ").trim();
                break;
            }
        }

        // Remove pincode from the remaining street/building text
        if (pincode != null) {
            text = text.replaceAll("\\b" + Pattern.quote(pincode) + "\\b", " ").trim();
        }

        // Infer City / State from pincode if not explicitly found
        if (pincode != null) {
            if (city == null) {
                if (pincode.startsWith("500") || pincode.startsWith("501")) city = "Hyderabad";
                else if (pincode.startsWith("560")) city = "Bangalore";
                else if (pincode.startsWith("400")) city = "Mumbai";
                else if (pincode.startsWith("600")) city = "Chennai";
                else if (pincode.startsWith("110")) city = "Delhi";
                else if (pincode.startsWith("411")) city = "Pune";
            }
            if (state == null) {
                if (pincode.startsWith("50")) state = "Telangana";
                else if (pincode.startsWith("56") || pincode.startsWith("57") || pincode.startsWith("58") || pincode.startsWith("59")) state = "Karnataka";
                else if (pincode.startsWith("40") || pincode.startsWith("41") || pincode.startsWith("42") || pincode.startsWith("43") || pincode.startsWith("44")) state = "Maharashtra";
                else if (pincode.startsWith("60") || pincode.startsWith("61") || pincode.startsWith("62") || pincode.startsWith("63") || pincode.startsWith("64")) state = "Tamil Nadu";
                else if (pincode.startsWith("11")) state = "Delhi";
                else if (pincode.startsWith("51") || pincode.startsWith("52") || pincode.startsWith("53")) state = "Andhra Pradesh";
            }
        }

        // Build City, State - Pincode line
        String cityStatePinLine;
        if (city != null && state != null && pincode != null) {
            cityStatePinLine = city + ", " + state + " - " + pincode;
        } else if (city != null && pincode != null) {
            cityStatePinLine = city + " - " + pincode;
        } else if (state != null && pincode != null) {
            cityStatePinLine = state + " - " + pincode;
        } else if (pincode != null) {
            cityStatePinLine = pincode;
        } else if (city != null && state != null) {
            cityStatePinLine = city + ", " + state;
        } else if (city != null) {
            cityStatePinLine = city;
        } else {
            cityStatePinLine = "";
        }

        // Clean text of extra spaces / punctuation
        text = text.replaceAll("[,\\s]+$", "").replaceAll("^[,\\s]+", "").replaceAll("\\s{2,}", " ");

        // If multi-line initially:
        if (text.contains("\n")) {
            String[] splitLines = text.split("\n");
            List<String> remainingLines = new ArrayList<>();
            for (String sl : splitLines) {
                String cl = sl.trim().replaceAll("^[\\s,:-]+", "").replaceAll("[\\s,:-]+$", "");
                if (!cl.isEmpty()) {
                    remainingLines.add(toTitleCase(cl));
                }
            }
            if (landmark != null && !landmark.isBlank()) {
                String cleanLm = toTitleCase(landmark);
                if (!cleanLm.toLowerCase().startsWith("landmark")) {
                    cleanLm = "Landmark: " + cleanLm;
                }
                if (!remainingLines.isEmpty()) {
                    int lastIdx = remainingLines.size() - 1;
                    remainingLines.set(lastIdx, remainingLines.get(lastIdx) + ", " + cleanLm);
                } else {
                    remainingLines.add(cleanLm);
                }
            }
            if (!cityStatePinLine.isEmpty()) {
                remainingLines.add(cityStatePinLine);
            }
            return String.join("\n", remainingLines);
        }

        // Single-line text segmentation:
        String recipientName = null;
        String buildingLine = null;
        String localityLine = null;

        // Building indicators
        Pattern buildingPat = Pattern.compile("(?i)\\b(flat|plot|house|h\\.?no|d\\.?no|door|vishu\\s+nivas|sea\\s+breeze|building|bldg|hostel|pg|boys|girls|apartment|apartments|apt|villa|tower|floor|room)\\b");
        Matcher bm = buildingPat.matcher(text);

        if (bm.find()) {
            int bStart = bm.start();
            if (bStart > 0) {
                String before = text.substring(0, bStart).trim().replaceAll("[,\\s]+$", "");
                String[] nameTokens = before.split("\\s+");
                if (nameTokens.length >= 1 && nameTokens.length <= 4 && before.matches("^[A-Za-z\\s.'-]+$")) {
                    recipientName = toTitleCase(before);
                    text = text.substring(bStart).trim();
                }
            }
        }

        // Locality / Street indicators
        Pattern localityPat = Pattern.compile("(?i)\\b(kphb|kukatpally|madhapur|gachibowli|hitec|indiranagar|koramangala|whitefield|banjara\\s+hills|bandra|pali\\s+hill|road|street|st|lane|gali|nagar|colony|phase|sector|layout|cross|main)\\b");
        Matcher lm2 = localityPat.matcher(text);

        if (lm2.find()) {
            int lStart = lm2.start();
            if (lStart > 0) {
                buildingLine = toTitleCase(text.substring(0, lStart).trim().replaceAll("[,\\s]+$", ""));
                localityLine = toTitleCase(text.substring(lStart).trim().replaceAll("^[\\s,]+", "").replaceAll("[,\\s]+$", ""));
            } else {
                buildingLine = toTitleCase(text.trim());
            }
        } else {
            buildingLine = toTitleCase(text.trim());
        }

        // Append Landmark to locality line if present
        if (landmark != null && !landmark.isBlank()) {
            String cleanLm = toTitleCase(landmark);
            if (!cleanLm.toLowerCase().startsWith("landmark")) {
                cleanLm = "Landmark: " + cleanLm;
            }
            if (localityLine != null && !localityLine.isBlank()) {
                localityLine = localityLine + ", " + cleanLm;
            } else if (buildingLine != null && !buildingLine.isBlank()) {
                localityLine = cleanLm;
            } else {
                localityLine = cleanLm;
            }
        }

        List<String> lines = new ArrayList<>();
        if (recipientName != null && !recipientName.isBlank()) {
            lines.add(recipientName);
        }
        if (buildingLine != null && !buildingLine.isBlank()) {
            lines.add(buildingLine);
        }
        if (localityLine != null && !localityLine.isBlank()) {
            lines.add(localityLine);
        }
        if (!cityStatePinLine.isEmpty()) {
            lines.add(cityStatePinLine);
        }

        if (lines.isEmpty()) {
            return "Address not available on label";
        }
        return String.join("\n", lines);
    }

    private String toTitleCase(String input) {
        if (input == null || input.isBlank()) return "";
        String[] words = input.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (w.isEmpty()) continue;
            String upper = w.toUpperCase();
            if (upper.equals("PG") || upper.equals("KPHB") || upper.equals("MG") || upper.equals("H.NO") || upper.equals("D.NO") || upper.equals("II") || upper.equals("III") || upper.equals("IV")) {
                sb.append(upper).append(" ");
            } else if (w.length() == 1) {
                sb.append(upper).append(" ");
            } else {
                sb.append(Character.toUpperCase(w.charAt(0)))
                  .append(w.substring(1).toLowerCase())
                  .append(" ");
            }
        }
        return sb.toString().trim();
    }

    public String extractDestinationAddress(String rawOcrText) {
        if (rawOcrText == null || rawOcrText.isBlank()) {
            return "";
        }

        String[] rawLines = rawOcrText.split("\\r?\\n");
        List<String> lines = new ArrayList<>();
        for (String line : rawLines) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                lines.add(trimmed);
            }
        }

        if (lines.isEmpty()) {
            return "";
        }

        Pattern headerPattern = Pattern.compile("(?i)(?:DELIVER\\s*TO|SHIP\\s*TO|CUSTOMER\\s*ADDRESS|\\bTO\\s*:)");
        Pattern pinPattern = PINCODE_PATTERN;

        int headerIdx = -1;
        String headerRemainder = "";

        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            Matcher hm = headerPattern.matcher(line);
            if (hm.find()) {
                headerIdx = i;
                String after = line.substring(hm.end()).trim();
                headerRemainder = after.replaceAll("^[\\s:=-]+", "").trim();
                break;
            }
        }

        if (headerIdx != -1) {
            int pinIdx = -1;
            for (int i = headerIdx; i < lines.size(); i++) {
                if (pinPattern.matcher(lines.get(i)).find()) {
                    pinIdx = i;
                    break;
                }
            }

            StringBuilder sb = new StringBuilder();
            if (!headerRemainder.isEmpty() && !isMetadataNoiseLine(headerRemainder)) {
                sb.append(headerRemainder);
            }

            int endIdx = (pinIdx != -1) ? pinIdx : Math.min(lines.size() - 1, headerIdx + 5);
            for (int i = headerIdx + 1; i <= endIdx; i++) {
                String line = lines.get(i);
                if (isMetadataNoiseLine(line)) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append(line);
            }

            String result = sb.toString().trim();
            if (!result.isEmpty()) {
                return truncateAddress(result, 500);
            }
        }

        // Fallback: Address block surrounding the 6-digit pincode
        int pinIdx = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (pinPattern.matcher(lines.get(i)).find()) {
                pinIdx = i;
                break;
            }
        }

        if (pinIdx != -1) {
            int start = Math.max(0, pinIdx - 3);
            int end = Math.min(lines.size() - 1, pinIdx + 1);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i <= end; i++) {
                String line = lines.get(i);
                if (isMetadataNoiseLine(line)) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append(line);
            }
            String result = sb.toString().trim();
            if (!result.isEmpty()) {
                return truncateAddress(result, 500);
            }
        }

        // General fallback: first lines up to 500 characters preserving line breaks
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            if (isMetadataNoiseLine(line)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("\n");
            }
            sb.append(line);
            if (sb.length() >= 500) {
                break;
            }
        }
        return truncateAddress(sb.toString().trim(), 500);
    }

    private boolean isMetadataNoiseLine(String line) {
        String upper = line.toUpperCase().trim();
        if (upper.startsWith("AWB:") || upper.startsWith("AWB NO") || upper.startsWith("TRACKING NO")) {
            return true;
        }
        return upper.equals("PREPAID") || upper.equals("COD") || upper.equals("CASH ON DELIVERY");
    }

    private String truncateAddress(String addr, int maxLen) {
        if (addr.length() <= maxLen) {
            return addr;
        }
        return addr.substring(0, maxLen).trim();
    }

    public String detectCourier(String trackingNumber, String fullText) {
        String upperTrack = (trackingNumber != null) ? trackingNumber.toUpperCase().trim() : "";
        String text = (fullText != null) ? fullText : "";

        // Both FMPC and FMPP prefixes map to EKart
        if (upperTrack.startsWith("FMPC") || upperTrack.startsWith("FMPP") || EKART_PATTERN.matcher(text).find()) {
            return "EKart";
        }
        for (String c : KNOWN_COURIERS) {
            if (Pattern.compile("\\b" + Pattern.quote(c) + "\\b", Pattern.CASE_INSENSITIVE).matcher(text).find() ||
                    text.toLowerCase().contains(c.toLowerCase())) {
                return c;
            }
        }
        return "UNKNOWN";
    }

    public String detectPaymentMode(String text) {
        if (text == null) {
            return "UNKNOWN";
        }
        String upper = text.toUpperCase();
        if (upper.contains("PREPAID")) {
            return "PREPAID";
        }
        if (COD_PATTERN.matcher(upper).find()) {
            return "COD";
        }
        return "UNKNOWN";
    }

    public String normalizeTracking(String tracking) {
        if (tracking == null) {
            return "UNKNOWN";
        }
        String t = tracking.trim().toUpperCase();
        if (t.startsWith("FHPC")) {
            t = "FMPC" + t.substring(4);
        }
        return t;
    }

    private String extractTrackingFromText(String singleLineText, String multiLineText) {
        Matcher tm1 = TRACKING_PATTERN_1.matcher(singleLineText);
        if (tm1.find()) {
            return tm1.group();
        }
        Matcher tm2 = TRACKING_PATTERN_2.matcher(singleLineText);
        if (tm2.find()) {
            String g = tm2.group(1);
            return (g != null ? g : tm2.group()).trim();
        }
        if (!singleLineText.equals(multiLineText)) {
            Matcher mtm1 = TRACKING_PATTERN_1.matcher(multiLineText);
            if (mtm1.find()) return mtm1.group();
            Matcher mtm2 = TRACKING_PATTERN_2.matcher(multiLineText);
            if (mtm2.find()) {
                String g = mtm2.group(1);
                return (g != null ? g : mtm2.group()).trim();
            }
        }
        return "UNKNOWN";
    }

    private BufferedImage preprocessImage(BufferedImage img) {
        int width = img.getWidth();
        int height = img.getHeight();

        int targetWidth = width;
        int targetHeight = height;

        if (width < 1000) {
            double scale = 1000.0 / width;
            targetWidth = 1000;
            targetHeight = (int) Math.round(height * scale);
        }

        BufferedImage grayImg = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g2d = grayImg.createGraphics();
        g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2d.drawImage(img, 0, 0, targetWidth, targetHeight, null);
        g2d.dispose();

        RescaleOp rescaleOp = new RescaleOp(1.35f, -20.0f, null);
        return rescaleOp.filter(grayImg, null);
    }

    private BufferedImage rotateImage(BufferedImage img, int angle) {
        if (angle == 0) {
            return img;
        }

        double radians = Math.toRadians(angle);
        double sin = Math.abs(Math.sin(radians));
        double cos = Math.abs(Math.cos(radians));

        int w = img.getWidth();
        int h = img.getHeight();
        int newW = (int) Math.floor(w * cos + h * sin);
        int newH = (int) Math.floor(h * cos + w * sin);

        BufferedImage rotated = new BufferedImage(newW, newH, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g2d = rotated.createGraphics();
        g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        g2d.translate((newW - w) / 2.0, (newH - h) / 2.0);
        g2d.rotate(radians, w / 2.0, h / 2.0);
        g2d.drawImage(img, 0, 0, null);
        g2d.dispose();

        return rotated;
    }
}
