package com.scenic.ticketing.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "stock_ledger")
public class StockLedgerEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    @Column(name = "order_no", length = 40)
    private String orderNo;

    @Column(name = "reservation_token", nullable = false, length = 64)
    private String reservationToken;

    @Column(name = "change_type", nullable = false, length = 24)
    private String changeType;

    @Column(name = "delta_available", nullable = false)
    private Integer deltaAvailable;

    @Column(name = "delta_reserved", nullable = false)
    private Integer deltaReserved;

    @Column(name = "delta_sold", nullable = false)
    private Integer deltaSold;

    @Column(name = "after_available", nullable = false)
    private Integer afterAvailable;

    @Column(name = "after_reserved", nullable = false)
    private Integer afterReserved;

    @Column(name = "after_sold", nullable = false)
    private Integer afterSold;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    public Long getId() { return id; }
    public Long getSessionId() { return sessionId; }
    public void setSessionId(Long sessionId) { this.sessionId = sessionId; }
    public String getOrderNo() { return orderNo; }
    public void setOrderNo(String orderNo) { this.orderNo = orderNo; }
    public String getReservationToken() { return reservationToken; }
    public void setReservationToken(String reservationToken) { this.reservationToken = reservationToken; }
    public String getChangeType() { return changeType; }
    public void setChangeType(String changeType) { this.changeType = changeType; }
    public Integer getDeltaAvailable() { return deltaAvailable; }
    public void setDeltaAvailable(Integer deltaAvailable) { this.deltaAvailable = deltaAvailable; }
    public Integer getDeltaReserved() { return deltaReserved; }
    public void setDeltaReserved(Integer deltaReserved) { this.deltaReserved = deltaReserved; }
    public Integer getDeltaSold() { return deltaSold; }
    public void setDeltaSold(Integer deltaSold) { this.deltaSold = deltaSold; }
    public Integer getAfterAvailable() { return afterAvailable; }
    public void setAfterAvailable(Integer afterAvailable) { this.afterAvailable = afterAvailable; }
    public Integer getAfterReserved() { return afterReserved; }
    public void setAfterReserved(Integer afterReserved) { this.afterReserved = afterReserved; }
    public Integer getAfterSold() { return afterSold; }
    public void setAfterSold(Integer afterSold) { this.afterSold = afterSold; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
