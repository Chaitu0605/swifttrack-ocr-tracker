package com.swifttrack.ocrtracker;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.*;

@Entity
@Table(name = "order_manifests")
public class OrderManifest {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tracking_number", unique = true, nullable = false, length = 50)
    @JsonProperty("tracking_number")
    private String trackingNumber;

    @Column(name = "sku_code", length = 50)
    @JsonProperty("sku_code")
    private String skuCode = "GENERAL";

    @Column(name = "courier", length = 50)
    private String courier = "UNKNOWN";

    @Column(name = "payment_mode", length = 20)
    @JsonProperty("payment_mode")
    private String paymentMode = "UNKNOWN";

    @Column(name = "pincode", length = 10)
    private String pincode = "UNKNOWN";

    @Column(name = "destination_address", columnDefinition = "TEXT")
    @JsonProperty("destination_address")
    private String destinationAddress;

    public OrderManifest() {
    }

    public OrderManifest(String trackingNumber, String skuCode, String courier, String paymentMode, String pincode, String destinationAddress) {
        this.trackingNumber = trackingNumber;
        this.skuCode = (skuCode != null && !skuCode.isBlank()) ? skuCode : "GENERAL";
        this.courier = (courier != null && !courier.isBlank()) ? courier : "UNKNOWN";
        this.paymentMode = (paymentMode != null && !paymentMode.isBlank()) ? paymentMode : "UNKNOWN";
        this.pincode = (pincode != null && !pincode.isBlank()) ? pincode : "UNKNOWN";
        this.destinationAddress = destinationAddress;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getTrackingNumber() {
        return trackingNumber;
    }

    public void setTrackingNumber(String trackingNumber) {
        this.trackingNumber = trackingNumber;
    }

    public String getSkuCode() {
        return skuCode;
    }

    public void setSkuCode(String skuCode) {
        this.skuCode = skuCode;
    }

    public String getCourier() {
        return courier;
    }

    public void setCourier(String courier) {
        this.courier = courier;
    }

    public String getPaymentMode() {
        return paymentMode;
    }

    public void setPaymentMode(String paymentMode) {
        this.paymentMode = paymentMode;
    }

    public String getPincode() {
        return pincode;
    }

    public void setPincode(String pincode) {
        this.pincode = pincode;
    }

    public String getDestinationAddress() {
        return destinationAddress;
    }

    public void setDestinationAddress(String destinationAddress) {
        this.destinationAddress = destinationAddress;
    }
}
