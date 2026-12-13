package com.shopflow.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class AccountTest {

    @Test
    void acceptsUppercaseIso4217Currency() {
        Account a = new Account("CASH", AccountType.ASSET, "INR");
        assertThat(a.getCurrency()).isEqualTo("INR");
    }

    @Test
    void rejectsLowercaseOrMalformedCurrency() {
        // Walk 201: an account's currency is read straight back into Money by balanceOf, so a
        // non-uppercase code must be rejected at construction (not stored then 500 on balance read).
        assertThatThrownBy(() -> new Account("CASH", AccountType.ASSET, "jpy"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Account("CASH", AccountType.ASSET, "US"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Account("CASH", AccountType.ASSET, "usd"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Account("CASH", AccountType.ASSET, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
