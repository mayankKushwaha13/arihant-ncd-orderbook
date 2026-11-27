CREATE TABLE clients (
    client_code VARCHAR(32) PRIMARY KEY,
    pan_hash CHAR(64) NOT NULL,
    category VARCHAR(2) NOT NULL CHECK (category IN ('I', 'II', 'III', 'IV')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_clients_pan_hash ON clients(pan_hash);

CREATE TABLE issues (
    id UUID PRIMARY KEY,
    name VARCHAR(120) NOT NULL UNIQUE,
    face_value_paise BIGINT NOT NULL CHECK (face_value_paise > 0),
    min_units INTEGER NOT NULL CHECK (min_units > 0),
    status VARCHAR(10) NOT NULL CHECK (status IN ('OPEN', 'CLOSED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    closed_at TIMESTAMPTZ
);

CREATE TABLE issue_categories (
    issue_id UUID NOT NULL REFERENCES issues(id),
    category VARCHAR(2) NOT NULL CHECK (category IN ('I', 'II', 'III', 'IV')),
    quota_units BIGINT NOT NULL CHECK (quota_units >= 0),
    accepted_units BIGINT NOT NULL DEFAULT 0 CHECK (accepted_units >= 0),
    per_pan_limit_paise BIGINT CHECK (per_pan_limit_paise IS NULL OR per_pan_limit_paise > 0),
    PRIMARY KEY (issue_id, category),
    CHECK (accepted_units <= quota_units)
);

CREATE TABLE issue_series (
    issue_id UUID NOT NULL REFERENCES issues(id),
    code VARCHAR(16) NOT NULL,
    tenor_months INTEGER NOT NULL CHECK (tenor_months > 0),
    coupon_bps INTEGER NOT NULL CHECK (coupon_bps >= 0),
    frequency VARCHAR(12) NOT NULL CHECK (frequency IN ('annual', 'monthly')),
    cap_units BIGINT NOT NULL CHECK (cap_units >= 0),
    accepted_units BIGINT NOT NULL DEFAULT 0 CHECK (accepted_units >= 0),
    PRIMARY KEY (issue_id, code),
    CHECK (accepted_units <= cap_units)
);

CREATE TABLE pan_allocations (
    issue_id UUID NOT NULL,
    pan_hash CHAR(64) NOT NULL,
    allocated_amount_paise BIGINT NOT NULL DEFAULT 0 CHECK (allocated_amount_paise >= 0),
    PRIMARY KEY (issue_id, pan_hash),
    FOREIGN KEY (issue_id) REFERENCES issues(id)
);

CREATE TABLE applications (
    id UUID PRIMARY KEY,
    issue_id UUID NOT NULL REFERENCES issues(id),
    client_code VARCHAR(32) NOT NULL REFERENCES clients(client_code),
    pan_hash CHAR(64) NOT NULL,
    category VARCHAR(2) NOT NULL CHECK (category IN ('I', 'II', 'III', 'IV')),
    sequence_no BIGINT NOT NULL,
    total_units BIGINT NOT NULL CHECK (total_units > 0),
    amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
    status VARCHAR(12) NOT NULL CHECK (status IN ('ACCEPTED', 'WITHDRAWN')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    withdrawn_at TIMESTAMPTZ,
    UNIQUE (issue_id, sequence_no),
    UNIQUE (id, issue_id)
);
CREATE INDEX idx_applications_issue_status ON applications(issue_id, status);
CREATE INDEX idx_applications_pan_issue ON applications(issue_id, pan_hash, status);
CREATE INDEX idx_applications_client_issue ON applications(client_code, issue_id);

CREATE TABLE application_lines (
    application_id UUID NOT NULL,
    issue_id UUID NOT NULL,
    series_code VARCHAR(16) NOT NULL,
    units BIGINT NOT NULL CHECK (units > 0),
    PRIMARY KEY (application_id, series_code),
    FOREIGN KEY (application_id, issue_id) REFERENCES applications(id, issue_id),
    FOREIGN KEY (issue_id, series_code) REFERENCES issue_series(issue_id, code)
);

CREATE TABLE idempotency_records (
    issue_id UUID NOT NULL REFERENCES issues(id),
    client_code VARCHAR(32) NOT NULL REFERENCES clients(client_code),
    idempotency_key VARCHAR(200) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    application_id UUID,
    response_body JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (issue_id, client_code, idempotency_key),
    FOREIGN KEY (application_id, issue_id) REFERENCES applications(id, issue_id)
);

CREATE TABLE issue_sequence_counters (
    issue_id UUID PRIMARY KEY REFERENCES issues(id),
    next_sequence_no BIGINT NOT NULL DEFAULT 1 CHECK (next_sequence_no > 0)
);
