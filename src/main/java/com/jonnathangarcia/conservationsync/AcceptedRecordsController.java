package com.jonnathangarcia.conservationsync;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/records")
public class AcceptedRecordsController {
    private final AcceptedRecordsService records;

    public AcceptedRecordsController(AcceptedRecordsService records) {
        this.records = records;
    }

    @GetMapping
    public ResponseEntity<?> list(@RequestParam(defaultValue = "0") int offset,
                                  @RequestParam(required = false) String sourceId) {
        if (offset < 0) {
            return ResponseEntity.badRequest().body(new RecordListError("INVALID_OFFSET", "Offset must be nonnegative."));
        }
        String exactId = sourceId == null ? "" : sourceId.strip();
        if (exactId.codePointCount(0, exactId.length()) > 100) {
            return ResponseEntity.badRequest().body(new RecordListError("INVALID_SOURCE_ID", "Source ID must be at most 100 characters."));
        }
        return ResponseEntity.ok(records.list(offset, exactId));
    }

    public record RecordListError(String code, String message) { }
}
