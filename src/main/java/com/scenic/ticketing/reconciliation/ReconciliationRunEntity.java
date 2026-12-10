package com.scenic.ticketing.reconciliation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "reconciliation_runs")
public class ReconciliationRunEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "run_no", nullable = false, unique = true, length = 40)
    private String runNo;

    @Column(name = "trigger_type", nullable = false, length = 24)
    private String triggerType;

    @Column(nullable = false, length = 24)
    private String status;

    @Column(name = "sessions_checked", nullable = false)
    private Integer sessionsChecked = 0;

    @Column(name = "orders_checked", nullable = false)
    private Long ordersChecked = 0L;

    @Column(name = "issues_found", nullable = false)
    private Integer issuesFound = 0;

    @Column(name = "issues_repaired", nullable = false)
    private Integer issuesRepaired = 0;

    @Column(name = "summary_json", columnDefinition = "TEXT")
    private String summaryJson;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    public Long getId() { return id; }
    public String getRunNo() { return runNo; }
    public void setRunNo(String runNo) { this.runNo = runNo; }
    public String getTriggerType() { return triggerType; }
    public void setTriggerType(String triggerType) { this.triggerType = triggerType; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Integer getSessionsChecked() { return sessionsChecked; }
    public void setSessionsChecked(Integer sessionsChecked) { this.sessionsChecked = sessionsChecked; }
    public Long getOrdersChecked() { return ordersChecked; }
    public void setOrdersChecked(Long ordersChecked) { this.ordersChecked = ordersChecked; }
    public Integer getIssuesFound() { return issuesFound; }
    public void setIssuesFound(Integer issuesFound) { this.issuesFound = issuesFound; }
    public Integer getIssuesRepaired() { return issuesRepaired; }
    public void setIssuesRepaired(Integer issuesRepaired) { this.issuesRepaired = issuesRepaired; }
    public String getSummaryJson() { return summaryJson; }
    public void setSummaryJson(String summaryJson) { this.summaryJson = summaryJson; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }
}
