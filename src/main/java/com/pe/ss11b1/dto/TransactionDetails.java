package com.pe.ss11b1.dto;

import java.math.BigDecimal;

public record TransactionDetails(
        String sender,
        String receiver,
        String bankCode,
        BigDecimal amount,
        String description,
        String status
) {}
