package com.jonnathangarcia.conservationsync;

import java.io.IOException;
import java.net.URI;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/imports")
public class ProgramImportController {

    private final ProgramCsvParser csvParser;
    private final ProgramImportReceiptService receiptService;
    private final ProgramImportFailedAttemptService failedAttemptService;

    public ProgramImportController(
            ProgramCsvParser csvParser,
            ProgramImportReceiptService receiptService,
            ProgramImportFailedAttemptService failedAttemptService
    ) {
        this.csvParser = csvParser;
        this.receiptService = receiptService;
        this.failedAttemptService = failedAttemptService;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ImportResult> importPrograms(
            @RequestPart("file") MultipartFile file,
            @RequestParam(name = "retryOf", required = false) String retryOf
    ) throws IOException {

        UUID retryReceiptId = retryOf == null ? null : parseRetryId(retryOf);
        try (var input = file.getInputStream()) {
            var rows = csvParser.parse(input);
            var receipt = receiptService.importAndRecord(rows, retryReceiptId);
            return ResponseEntity.created(URI.create("/api/imports/" + receipt.id()))
                    .body(receipt.result());
        }
    }

    @GetMapping
    public ResponseEntity<?> history(@RequestParam(defaultValue = "0") int offset) {
        if (offset < 0) {
            return ResponseEntity.badRequest().body(new ImportError("INVALID_OFFSET", "Offset must be nonnegative."));
        }
        return ResponseEntity.ok(receiptService.history(offset));
    }

    @GetMapping("/failed-attempts")
    public ResponseEntity<?> failedAttempts(@RequestParam(defaultValue = "0") int offset) {
        if (offset < 0) {
            return ResponseEntity.badRequest().body(new ImportError("INVALID_OFFSET", "Offset must be nonnegative."));
        }
        return ResponseEntity.ok(failedAttemptService.history(offset));
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> findReceipt(@PathVariable UUID id) {
        var receipt = receiptService.findById(id);
        if (receipt.isEmpty()) {
            return receiptNotFound();
        }
        return ResponseEntity.ok(receipt.get());
    }

    @GetMapping("/{id}/rejections")
    public ResponseEntity<?> rejections(@PathVariable UUID id, @RequestParam(defaultValue = "0") long afterRow) {
        if (afterRow < 0) {
            return ResponseEntity.badRequest().body(new ImportError("INVALID_ROW_CURSOR", "Row cursor must be nonnegative."));
        }
        var page = receiptService.rejections(id, afterRow);
        return page.isPresent() ? ResponseEntity.ok(page.get()) : receiptNotFound();
    }

    @GetMapping("/{id}/retries")
    public ResponseEntity<?> retries(@PathVariable UUID id, @RequestParam(defaultValue = "0") int offset) {
        if (offset < 0) {
            return ResponseEntity.badRequest().body(new ImportError("INVALID_OFFSET", "Offset must be nonnegative."));
        }
        var page = receiptService.retries(id, offset);
        return page.isPresent() ? ResponseEntity.ok(page.get()) : receiptNotFound();
    }

    private UUID parseRetryId(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            // Return the same error for all noncanonical UUID strings.
        }
        throw new InvalidRetryReceiptException();
    }

    @ExceptionHandler(InvalidRetryReceiptException.class)
    public ResponseEntity<ImportError> invalidRetryReceipt() {
        return ResponseEntity.badRequest().body(new ImportError("INVALID_RETRY_RECEIPT", "retryOf must be a receipt UUID."));
    }

    @ExceptionHandler(ProgramImportReceiptService.RetryReceiptNotFoundException.class)
    public ResponseEntity<ImportError> retryReceiptNotFound() {
        return receiptNotFound();
    }

    @ExceptionHandler(ProgramImportReceiptService.RetryReceiptHasNoRejectionsException.class)
    public ResponseEntity<ImportError> retryReceiptHasNoRejections() {
        return ResponseEntity.badRequest().body(
                new ImportError("RETRY_RECEIPT_HAS_NO_REJECTIONS", "Select a receipt with rejected rows to retry."));
    }

    private static class InvalidRetryReceiptException extends RuntimeException { }

    private ResponseEntity<ImportError> receiptNotFound() {
        return ResponseEntity.status(404).body(
                new ImportError("IMPORT_RECEIPT_NOT_FOUND", "No completed import receipt exists for this ID."));
    }

    @ExceptionHandler(InvalidCsvHeadersException.class)
    public ResponseEntity<ImportError> invalidHeaders(InvalidCsvHeadersException exception) {
        failedAttemptService.recordInvalidHeaders();
        return ResponseEntity.badRequest().body(
                new ImportError("INVALID_CSV_HEADERS", exception.getMessage()));
    }

    public record ImportError(String code, String message) {
    }
}
