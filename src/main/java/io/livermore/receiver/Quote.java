package io.livermore.receiver;

import java.math.BigDecimal;

/** Payment terms the receiver agent offers for a task (A2A). */
public record Quote(
        String quoteId,
        String merchantName,
        String payTo,
        BigDecimal amountUsd,
        String currency,
        String task,
        String validUntil) {}
