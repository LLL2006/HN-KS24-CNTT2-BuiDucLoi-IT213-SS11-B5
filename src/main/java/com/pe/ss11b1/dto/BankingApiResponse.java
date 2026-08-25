package com.pe.ss11b1.dto;

public record BankingApiResponse(
        TransactionDetails transaction,
        String traceId,
        long latencyMs,
        String cost,
        String modelUsed
) {}
