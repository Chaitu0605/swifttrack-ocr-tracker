# SwiftTrack — Smart OCR & Barcode Shipment Tracker

**SwiftTrack** is an enterprise-grade logistics and dispatch tracking web platform built with **Java 17**, **Spring Boot**, **PostgreSQL**, **Google ZXing**, and **Tess4J (Tesseract OCR)**. It processes smartphone camera captures and uploaded label or barcode images into structured database records with automated address enrichment, noise filtering, and CSV export.

---

## Key Features

- **Dual-Stage Computer Vision & Decoding Pipeline:**
  - **Stage 1 (ZXing Barcode & QR Engine):** Evaluates `MultiFormatReader` with `TRY_HARDER = Boolean.TRUE` across 4 rotational angles (`0°`, `90°`, `180°`, `270°`) on original and grayscale-contrasted image variants to decode 1D barcodes (`Code 128`, `Code 39`, `EAN-13`) and 2D QR payloads.
  - **Stage 2 (Tess4J OCR Fallback):** Preprocesses full label images with bicubic upscaling and contrast enhancement (`RescaleOp`), rotating across orientations (`0°`, `180°`, `90°`, `270°`) to extract tracking numbers, couriers, SKU codes, payment modes, Indian pincodes, and postal addresses.
- **Relational Barcode-to-Address Enrichment (`order_manifests`):**
  - When scanning standalone barcode crops (such as EKart `FMPP...` / `FMPC...` or Amazon tracking numbers), SwiftTrack queries the `order_manifests` relational table and pre-existing `shipments` records to automatically populate customer destination addresses, SKUs, and payment modes.
- **Intelligent Address Cleaning & Postal Formatting:**
  - Unescapes literal `\n` characters.
  - Strips leading label metadata (`Ship To:`, `AWB`, `020 kgs`, `PDD 17/11`, internal warehouse routing tags).
  - Filters out barcode stripe OCR noise and fragments (>42% symbols/short tokens).
  - Structures validated addresses into clean 4-line postal blocks:
    1. Recipient Name
    2. House / Flat / Building / Street
    3. Locality / Area / Landmark
    4. City, State - Pincode
- **Real-Time Dispatch Portal & Reporting:**
  - Interactive web dashboard with real-time KPI status metrics (**Active Parcels**, **Prepaid Verified**, **COD Dispatches**).
  - Instant live filter by tracking number, courier, SKU, or pincode.
  - One-click tracking ID clipboard copy.
  - Duplicate-safe database upserts.
  - RFC 4180-compliant CSV dispatch report export (`/export-csv`).

---

## Tech Stack

| Layer | Technology |
|---|---|
| **Language & Runtime** | Java 17 |
| **Framework** | Spring Boot 4 / Spring Framework 7 |
| **Data Persistence** | Spring Data JPA / Hibernate ORM |
| **Database** | PostgreSQL (`logistics_db`) |
| **Barcode Processing** | Google ZXing (`core` & `javase` 3.5.3) |
| **OCR Engine** | Tess4J (Tesseract OCR 5.12.0) |
| **Frontend** | Responsive Vanilla HTML5, CSS3, JavaScript (MediaDevices Camera API) |
| **Build & Packaging** | Apache Maven Wrapper (`mvnw`) |

---

## Architecture Flow

```text
Image / Camera Upload (POST /upload-label)
   │
   ├──► Stage 1: ZXing Barcode Decoder (0°, 90°, 180°, 270°)
   │       └──► Decodes 1D Tracking ID or 2D QR Payload
   │
   ├──► Stage 2: Tess4J Optical Character Recognition (0°, 180°, 90°, 270°)
   │       └──► Extracts Tracking ID, Courier, SKU, Payment, Pincode & Address
   │
   ├──► Relational Manifest Enrichment (order_manifests + shipments)
   │       └──► Cross-references tracking ID to resolve missing address & SKU
   │
   ├──► Address Postal Formatter & Noise Filter
   │       └──► Strips OCR artifacts, unescapes newlines, structures 4 postal lines
   │
   └──► Live Dispatch Portal (GET /shipments & GET /export-csv)
```

---

## Database Schema

SwiftTrack connects to PostgreSQL (`logistics_db`) with two primary tables:

1. **`shipments`**:
   - `id`: Primary Key (`BIGSERIAL`)
   - `tracking_number`: Unique tracking identifier (`VARCHAR(50)`)
   - `sku_code`: Product SKU code (`VARCHAR(50)`)
   - `courier`: Delivery carrier (`VARCHAR(50)`)
   - `payment_mode`: `PREPAID`, `COD`, or `UNKNOWN` (`VARCHAR(20)`)
   - `pincode`: 6-digit postal code (`VARCHAR(10)`)
   - `destination_address`: Clean multi-line recipient address (`TEXT`)
   - `scanned_at`: Dispatch scan timestamp (`TIMESTAMP`)

2. **`order_manifests`**:
   - `id`: Primary Key (`BIGSERIAL`)
   - `tracking_number`: Unique manifest tracking identifier (`VARCHAR(50)`)
   - `sku_code`: Manifest product code (`VARCHAR(50)`)
   - `courier`: Carrier partner (`VARCHAR(50)`)
   - `payment_mode`: Payment classification (`VARCHAR(20)`)
   - `pincode`: Destination postal code (`VARCHAR(10)`)
   - `destination_address`: Master destination postal address (`TEXT`)

---

## Getting Started

### Prerequisites

- **Java Development Kit (JDK):** Version 17 or higher
- **PostgreSQL:** Version 12 or higher running locally on port `5432` with database `logistics_db`
- **Tesseract-OCR:** Installed at `C:/Program Files/Tesseract-OCR/` (or configured via `tesseract.datapath`)

### Environment Configuration

SwiftTrack secures database credentials using environment variables. Configure `DB_PASSWORD` before running:

**Windows (PowerShell):**
```powershell
$env:DB_PASSWORD = "your_postgres_password"
```

**Windows (CMD / Persistent):**
```cmd
setx DB_PASSWORD "your_postgres_password"
```

**Linux / macOS:**
```bash
export DB_PASSWORD="your_postgres_password"
```

In `src/main/resources/application.properties`:
```properties
spring.datasource.url=jdbc:postgresql://localhost:5432/logistics_db
spring.datasource.username=postgres
spring.datasource.password=${DB_PASSWORD:postgres}
```

### Build & Run

1. **Compile the project:**
   ```powershell
   .\mvnw.cmd clean compile
   ```

2. **Run tests:**
   ```powershell
   .\mvnw.cmd test
   ```

3. **Start the application:**
   ```powershell
   .\mvnw.cmd spring-boot:run
   ```

4. **Access the web portal:**
   Open [http://localhost:8080](http://localhost:8080) in any modern web browser.

---

## API Endpoints

| Method | Endpoint | Description |
|---|---|---|
| `POST` | `/upload-label` | Multipart form upload (`file`) accepting shipping labels or cropped barcodes. Decodes, enriches, and stores the shipment. |
| `GET` | `/shipments` | Returns JSON list of recent dispatches with formatted addresses. |
| `GET` | `/export-csv` | Streams RFC 4180-compliant CSV dispatch report with multi-line destination addresses. |
| `GET` | `/` | Serves the SwiftTrack web portal. |

---

## License

This project is licensed under the Apache License 2.0.
