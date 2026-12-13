package com.shopflow.ledger.domain;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

/**
 * A ledger account, identified by a stable business {@code code} (e.g. "CUSTOMER_WALLET:cust-123",
 * "CASH", "FEES_REVENUE"). Accounts are created on first use; a balance is never stored here — it
 * is derived by summing this account's postings.
 */
@Entity
@Table(name = "account")
public class Account {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String code;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private AccountType type;

    @Column(nullable = false, length = 3)
    private String currency;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected Account() {
    }

    public Account(String code, AccountType type, String currency) {
        this.code = code;
        this.type = type;
        // Same guard as Money/FxRate (Walk 201): an account's currency is read straight back into
        // Money in LedgerService.balanceOf, so a non-uppercase code here would surface as a 500 on
        // balance read and never .equals() a valid entry currency. Self-guard the domain object, so
        // a non-HTTP caller can't bypass the controller's @Pattern either.
        this.currency = Money.requireCurrencyCode(currency);
    }

    @PrePersist
    void onCreate() {
        createdAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public String getCode() {
        return code;
    }

    public AccountType getType() {
        return type;
    }

    public String getCurrency() {
        return currency;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
