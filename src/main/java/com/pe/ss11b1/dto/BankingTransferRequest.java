package com.pe.ss11b1.dto;

public record BankingTransferRequest(
        String message,
        String userId,
        String department
) {}
