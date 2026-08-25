package com.pe.ss11b1.controller;

import com.pe.ss11b1.dto.BankingApiResponse;
import com.pe.ss11b1.dto.BankingTransferRequest;
import com.pe.ss11b1.service.BankingAgentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/banking")
public class BankingAgentController {

    private static final Logger log = LoggerFactory.getLogger(BankingAgentController.class);
    private final BankingAgentService bankingAgentService;

    public BankingAgentController(BankingAgentService bankingAgentService) {
        this.bankingAgentService = bankingAgentService;
    }

    @PostMapping("/process")
    public ResponseEntity<BankingApiResponse> processBankingMessage(@RequestBody BankingTransferRequest request) {
        log.info("[Controller] Received natural language transfer request from user {}: '{}'", request.userId(), request.message());
        BankingApiResponse response = bankingAgentService.processTransfer(request);
        log.info("[Controller] Finished processing transaction with status={}", response.transaction().status());
        return ResponseEntity.ok(response);
    }
}
