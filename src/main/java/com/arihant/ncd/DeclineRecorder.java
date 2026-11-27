package com.arihant.ncd;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class DeclineRecorder {
    private final JdbcTemplate db;
    public DeclineRecorder(JdbcTemplate db) { this.db = db; }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(UUID issueId, String reason) {
        String normalized = reason == null ? "unknown" : reason.split(":", 2)[0];
        db.update("insert into application_declines(issue_id, reason) values (?, ?)", issueId, normalized);
    }
}
